"""M5-H negative controls for the B importer + guarded stage controls.

Usage (repo root; stdlib only; runs under `env -i PATH=/usr/bin:/bin`):

    env -i PATH=/usr/bin:/bin python3 -B tools/migration/harness/negative_controls.py \
        --control NAME --verification-dir DIR --container-id CID --token TOKEN \
        --tag TAG [--backup PATH] [--oracle PATH] [--nested-parent DIR] --out OUT_JSON

Each control provisions its OWN fresh dedicated run dir (only a COPY of the
synthetic backup travels with an import; the evidence backup is never
altered), runs the REAL B importer CLI as a bounded child with a stripped
environment (PATH only — no inherited service env), asserts the expected
CLOSED refusal code, and proves the stage is untouched. Importer stdout/
stderr are captured into the private return buffer and NEVER echoed; only the
closed code token (errors.CODES vocabulary) is parsed and reported.

Controls (importer.md §9 minus the docker-unsafe ones):
  changed-source        byte-flipped backup copy + the ORIGINAL sha pin
                        -> source-sha256-mismatch; stage EMPTY; no outputs
  malformed-source      scratch copy with one invalid event kind, pinned by
                        the COPY's own sha -> event-invalid; stage EMPTY
  oracle-present        run dir carrying oracle.json -> oracle-present refusal
                        BEFORE any guard/source check; stage EMPTY
  nested-run-dir        run dir not directly under target/verification
                        -> run-dir-invalid; stage EMPTY
  constraint-rollback   guarded psql transaction with an intentional PRIMARY
                        KEY violation on forests (no sequence touched): the
                        second insert runs in a DO block whose handler re-raises
                        with SQLSTATE embedded, so the control proves SQLSTATE
                        23505 on the EXACT insert (not an arbitrary rc);
                        ON_ERROR_STOP aborts -> transaction rolls back; stage
                        EMPTY, no m5_rehearsal schema, no leftover row
  nonempty-refusal      (post-write control) import into the WRITTEN darkforest
                        stage -> target-not-empty; stage counts UNCHANGED by
                        the refused attempt; head >= 1 (writes happened)

No unsafe Docker tests: controls only ever use the tracked run-owned
container through the guarded local-trust psql shape; nothing here starts,
stops, creates or removes a container, and nothing is deleted afterwards.
Output: sanitized JSON per control (closed codes + bounded numbers only),
fresh-only 0600. Exit 0 when the control confirmed, 1 otherwise.
"""

import argparse
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pg import (  # noqa: E402
    HarnessError, bind_owned_container, core_tables_empty, psql_query, psql_script_capture,
    rehearsal_schema_present, require_ok, sha256_file, stage_counts, write_fresh_private,
)

REPO_ROOT = Path(__file__).resolve().parents[3]
IMPORTER = str(REPO_ROOT / "tools" / "migration" / "importer" / "__main__.py")
CLOSED_CODE_RE = re.compile(rb"^importer FAILED \[([a-z0-9-]+)\]", re.MULTILINE)
CONTROL_TIMEOUT_S = 120
NEGATIVE_RUN_ID = "__m5_neg__"
# The control's OWN closed SQLSTATE proof token: the DO block re-raises the
# caught unique_violation with SQLSTATE embedded, so the bounded stderr carries
# the literal token and the control proves the EXACT intended failure
# (SQLSTATE 23505 = unique_violation on forests' primary key) — never an
# arbitrary nonzero rc.
SQLSTATE_PROOF_TOKEN = b"m5-control-sqlstate-23505"

CONTROLS = ("changed-source", "malformed-source", "oracle-present", "nested-run-dir",
            "constraint-rollback", "nonempty-refusal")

EXPECTED_CODES = {
    "changed-source": "source-sha256-mismatch",
    "malformed-source": "event-invalid",
    "oracle-present": "oracle-present",
    "nested-run-dir": "run-dir-invalid",
}


def _fresh_run_dir(verification_dir, name):
    path = os.path.join(verification_dir, name)
    if os.path.exists(path) or os.path.islink(path):
        raise HarnessError("control-rundir-exists", "dedicated run dir must be fresh")
    os.makedirs(path, mode=0o700)
    os.chmod(path, 0o700)
    return path


def _copy_backup(backup, run_dir):
    dest = os.path.join(run_dir, "backup.sqlite")
    if os.path.exists(dest) or os.path.islink(dest):
        raise HarnessError("control-copy-exists", "backup copy target exists")
    shutil.copyfile(backup, dest)
    os.chmod(dest, 0o600)
    return dest


def _run_importer(run_dir, cid, token, backup_sha, db="darkforest"):
    """Bounded importer child with a STRIPPED env; returns (rc, closed_code).

    stdout/stderr are captured and never echoed; only the closed code token
    from the importer's own failure vocabulary is parsed.
    """
    args = [sys.executable, "-B", IMPORTER, "import",
            "--run-dir", run_dir,
            "--guard-token", token,
            "--pg-container-id", cid,
            "--database", db,
            "--expect-source-sha256", backup_sha,
            "--timeout-seconds", str(CONTROL_TIMEOUT_S)]
    try:
        proc = subprocess.run(
            args,
            env={"PATH": "/usr/bin:/bin"},
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=CONTROL_TIMEOUT_S + 30,
        )
    except subprocess.TimeoutExpired:
        raise HarnessError("control-timeout", "importer child exceeded the bounded timeout") from None
    except OSError:
        raise HarnessError("control-importer-missing", "importer child could not start") from None
    m = CLOSED_CODE_RE.search(proc.stderr)
    code = m.group(1).decode("ascii") if m else ""
    return proc.returncode, code


def _outputs_present(run_dir):
    return [n for n in ("import.sql", "quarantine.json", "import-report.json")
            if os.path.exists(os.path.join(run_dir, n)) or os.path.islink(os.path.join(run_dir, n))]


def main(argv=None):
    parser = argparse.ArgumentParser(prog="negative-controls")
    parser.add_argument("--control", required=True, choices=CONTROLS)
    parser.add_argument("--verification-dir", required=True)
    parser.add_argument("--container-id", required=True)
    parser.add_argument("--run-id", required=True,
                        help="the guard-recorded run id (ownership proof via labels)")
    parser.add_argument("--token", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--backup", default=None)
    parser.add_argument("--oracle", default=None)
    parser.add_argument("--nested-parent", default=None)
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)

    control = args.control
    cid = args.container_id
    token = args.token
    summary = {"schema_version": 1, "control": control}

    try:
        bind_owned_container(cid, args.run_id, args.verification_dir)
        if control in ("changed-source", "malformed-source", "oracle-present",
                       "nested-run-dir", "nonempty-refusal"):
            require_ok(args.backup and os.path.isfile(args.backup) and not os.path.islink(args.backup),
                       "control-input-invalid", "a regular --backup is required")
        if control == "oracle-present":
            require_ok(args.oracle and os.path.isfile(args.oracle) and not os.path.islink(args.oracle),
                       "control-input-invalid", "--oracle is required for oracle-present")
        if control == "nested-run-dir":
            require_ok(args.nested_parent and os.path.isdir(args.nested_parent),
                       "control-input-invalid", "--nested-parent is required")

        if control == "constraint-rollback":
            # Intentional PRIMARY KEY violation inside ONE transaction; no
            # sequence is touched (forests carries a TEXT primary key). The
            # first insert seeds the sentinel id; the second insert runs inside
            # a DO block whose EXCEPTION handler catches unique_violation and
            # RE-RAISES with SQLSTATE embedded ("m5-control-sqlstate-<state>"),
            # so the bounded psql stderr carries the literal proof token.
            # ON_ERROR_STOP aborts the script -> the open transaction (including
            # the first insert) rolls back on disconnect. The control proves:
            #   (a) the intended failure — SQLSTATE 23505 on the exact insert,
            #       not an arbitrary nonzero rc;
            #   (b) rollback left NO writes (stage EMPTY, zero sentinel rows);
            #   (c) the stage is still healthy (no m5_rehearsal schema).
            script = (
                "BEGIN;\n"
                "INSERT INTO forests (forest_id, head) VALUES ('%s', 0);\n"
                "DO $blk$\n"
                "BEGIN\n"
                "  INSERT INTO forests (forest_id, head) VALUES ('%s', 0);\n"
                "EXCEPTION WHEN unique_violation THEN\n"
                "  RAISE EXCEPTION 'm5-control-sqlstate-%%s', SQLSTATE;\n"
                "END\n"
                "$blk$;\n"
                "COMMIT;\n" % (NEGATIVE_RUN_ID, NEGATIVE_RUN_ID)
            ).encode("utf-8")
            rc, stderr = psql_script_capture(cid, "darkforest", script,
                                             timeout=CONTROL_TIMEOUT_S)
            sqlstate_proven = SQLSTATE_PROOF_TOKEN in stderr
            require_ok(rc != 0 and sqlstate_proven,
                       "control-rollback-unproven",
                       "constraint failure was not the intended SQLSTATE 23505 violation")
            empty, counts = core_tables_empty(cid, "darkforest")
            absent = not rehearsal_schema_present(cid, "darkforest")
            sentinel_rows = int(psql_query(
                cid, "darkforest",
                "SELECT count(*) FROM forests WHERE forest_id='%s'" % NEGATIVE_RUN_ID)[0][0])
            ok_ = empty and absent and sentinel_rows == 0
            summary["ok"] = ok_
            summary["measurements"] = {
                "psql_rc": rc, "sqlstate_proven": sqlstate_proven,
                "stage_empty": empty,
                "rehearsal_schema_absent": absent,
                "sentinel_rows": sentinel_rows,
                "forests_rows": counts.get("forests", -1),
            }
            summary["checks"] = [
                {"id": "constraint-transaction-failed", "ok": rc != 0, "measured": "rc=%d" % rc},
                {"id": "sqlstate-23505-proven", "ok": sqlstate_proven,
                 "measured": "token=%s" % SQLSTATE_PROOF_TOKEN.decode("ascii")},
                {"id": "stage-empty-after-rollback", "ok": empty, "measured": "empty=%s" % empty},
                {"id": "rehearsal-schema-absent", "ok": absent, "measured": "absent=%s" % absent},
                {"id": "no-sentinel-row-left", "ok": sentinel_rows == 0,
                 "measured": "rows=%d" % sentinel_rows},
            ]
        else:
            run_dir_name = "m5-neg-%s-%s" % (control, args.tag)
            if control == "nested-run-dir":
                run_dir = os.path.join(args.nested_parent, run_dir_name)
                if os.path.exists(run_dir) or os.path.islink(run_dir):
                    raise HarnessError("control-rundir-exists", "nested probe dir must be fresh")
                os.makedirs(run_dir, mode=0o700)
                os.chmod(run_dir, 0o700)
            else:
                run_dir = _fresh_run_dir(args.verification_dir, run_dir_name)

            backup_sha = None
            if control == "changed-source":
                dest = _copy_backup(args.backup, run_dir)
                # Flip ONE byte inside a cell payload string (structure-preserving:
                # integrity_check + schema stay valid, so the preflight reaches the
                # sha pin and fails closed with source-sha256-mismatch — the
                # intended "changed source" control, importer.md N8).
                with open(dest, "rb") as fh:
                    data = bytearray(fh.read())
                marker = b'"activity"'
                pos = data.find(marker)
                require_ok(pos >= 0, "control-input-invalid",
                           "fixture marker not found; cannot place a structure-preserving flip")
                off = pos + 5  # inside the marker's string literal
                data[off] ^= 0xFF
                with open(dest, "r+b") as fh:
                    fh.seek(off)
                    fh.write(bytes([data[off]]))
                backup_sha = sha256_file(args.backup)  # the ORIGINAL pin vs changed copy
            elif control == "malformed-source":
                dest = _copy_backup(args.backup, run_dir)
                db = sqlite3.connect(dest)
                try:
                    db.execute("UPDATE events SET kind='m5-bogus-kind' WHERE id='dup-1'")
                    db.commit()
                finally:
                    db.close()
                backup_sha = sha256_file(dest)  # pin the COPY so validation reaches the row
            elif control == "oracle-present":
                dest = _copy_backup(args.backup, run_dir)
                shutil.copyfile(args.oracle, os.path.join(run_dir, "oracle.json"))
                os.chmod(os.path.join(run_dir, "oracle.json"), 0o600)
                backup_sha = sha256_file(dest)
            elif control == "nested-run-dir":
                # No source copy travels with the probe; the refusal happens in
                # validate_run_dir BEFORE any source/guard read. The sha pin is
                # still carried (argparse requires it) from the evidence backup.
                backup_sha = sha256_file(args.backup)
            elif control == "nonempty-refusal":
                dest = _copy_backup(args.backup, run_dir)
                backup_sha = sha256_file(dest)

            counts_before = stage_counts(cid, "darkforest") if control == "nonempty-refusal" else None
            head_before = None
            if control == "nonempty-refusal":
                head_before = int(psql_query(cid, "darkforest",
                                             "SELECT head FROM forests WHERE forest_id='main'")[0][0])

            rc, code = _run_importer(run_dir, cid, token, backup_sha)
            outputs = _outputs_present(run_dir)
            empty, _ = core_tables_empty(cid, "darkforest")

            if control == "nonempty-refusal":
                counts_after = stage_counts(cid, "darkforest")
                head_after = int(psql_query(cid, "darkforest",
                                            "SELECT head FROM forests WHERE forest_id='main'")[0][0])
                refused = rc == 1 and code == "target-not-empty"
                unchanged = counts_after == counts_before
                wrote = head_after >= 1 and head_before >= 0
                ok_ = refused and unchanged and wrote and not empty
                summary["ok"] = ok_
                summary["measurements"] = {
                    "importer_rc": rc, "importer_code": code,
                    "head_before": head_before, "head_after": head_after,
                    "counts_unchanged": unchanged, "stage_nonempty": not empty,
                    "outputs_absent": not outputs,
                }
                summary["checks"] = [
                    {"id": "nonempty-refused", "ok": refused, "measured": "rc=%d code=%s" % (rc, code)},
                    {"id": "stage-unchanged-by-refusal", "ok": unchanged, "measured": "unchanged=%s" % unchanged},
                    {"id": "writes-happened", "ok": wrote, "measured": "head=%d" % head_after},
                ]
            else:
                expected_code = EXPECTED_CODES[control]
                refused = rc == 1 and code == expected_code
                ok_ = refused and empty and not outputs
                summary["ok"] = ok_
                summary["measurements"] = {
                    "importer_rc": rc, "importer_code": code,
                    "expected_code": expected_code,
                    "stage_empty": empty, "outputs_absent": not outputs,
                }
                summary["checks"] = [
                    {"id": "%s-refused" % control, "ok": refused,
                     "measured": "rc=%d code=%s" % (rc, code)},
                    {"id": "stage-empty", "ok": empty, "measured": "empty=%s" % empty},
                    {"id": "no-output-files", "ok": not outputs, "measured": "outputs=%d" % len(outputs)},
                ]
        write_fresh_private(args.out, json.dumps(summary, indent=2, sort_keys=True) + "\n")
    except HarnessError as exc:
        print("negative-controls FAILED [%s]: %s" % (exc.code, exc.detail), file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError, IndexError, sqlite3.Error) as exc:
        print("negative-controls FAILED [harness-%s]" % type(exc).__name__, file=sys.stderr)
        return 1
    print("negative-controls: control=%s ok=%s" % (control, summary["ok"]))
    return 0 if summary["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
