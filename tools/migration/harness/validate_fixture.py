"""M5-H fixture validator (A-fixture evidence gate; run-twice byte identity).

Usage (repo root; stdlib only; no network, no docker):

    env -i PATH=/usr/bin:/bin python3 -B tools/migration/harness/validate_fixture.py \
        --run A_DIR --run B_DIR --out OUT_JSON

Validates TWO fresh A-fixture run directories (tools/migration/legacy/fixture.py
outputs) against the pinned contract in tools/migration/legacy.md, and proves
run-twice determinism:

  per run:
    * selfcheck.json: passed == true, EXACTLY 51 checks, every check passed
      (51/51; a missing/skipped/failed check fails closed);
    * oracle.json wal_proof: main-file-only carries the schema but 0 committed
      event rows (main_only_events_rows == 0) while the backup-API snapshot saw
      all 34 committed events (backup_events_rows == committed_events == 34,
      max_event_rowid == 34, integrity ok, writer open, WAL live, normalized
      backup journal 'delete');
    * oracle.json counts: events 34 / nodes 18 / managed 3 / event_sources 3 /
      transcript_failures 1 / explanations 1 / source_revision_version 2;
      version_recompute == 40; unparented_sessions == 0;
      queued_fresh_committed == 0;
    * queued.json: exactly 3 producer events, ids [dup-1, en-1, queued-fresh-1];
    * retries.json final step: status pending, revision 2 (queued retry provenance);
    * backup.sqlite: present, regular nonsymlink, PRAGMA integrity_check ok,
      34 events / 18 nodes / 3 managed rows (read-only open).
  across runs (byte identity, meta.json EXCLUDED — wall-clock metadata only):
    * sha256 equality of backup.sqlite, oracle.json, expectations.json,
      retries.json, queued.json, selfcheck.json, wal-proof/main-only.sqlite.

Output: a sanitized JSON summary (closed check ids + bounded numbers only — no
event bodies, no row content, no environment values) at --out (fresh-only,
0600). Exit 0 when every check passes, 1 otherwise.
"""

import argparse
import json
import os
import sqlite3
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pg import HarnessError, sha256_file, write_fresh_private  # noqa: E402

EXPECTED_CHECKS = 51
EXPECTED_WAL = {
    "journal_mode_live": "wal",
    "backup_journal_normalized": "delete",
    "autocheckpoint": 0,
    "committed_events": 34,
    "max_event_rowid": 34,
    "main_only_events_table_present": True,
    "main_only_events_rows": 0,
    "main_only_integrity": "ok",
    "backup_events_rows": 34,
    "backup_integrity": "ok",
    "writer_was_open": True,
}
EXPECTED_COUNTS = {
    "events": 34, "nodes": 18, "managed": 3, "event_sources": 3,
    "transcript_failures": 1, "explanations": 1, "source_revision_version": 2,
}
EXPECTED_VERSION = 40
EXPECTED_QUEUED_IDS = ["dup-1", "en-1", "queued-fresh-1"]
# C2: every sampled node gets a named s11-node-history check; the sampled set is
# a pinned fixture constant (oracle.json sampled_histories). validate_fixture
# enforces the frozen key set HERE so the shadow-phase check inventory cannot
# silently drift (byte-identity across runs + this key-set pin = stable).
FROZEN_SAMPLED_HISTORIES = [
    "canvas:00000000-0000-0000-0000-000000000066",
    "session:alpha-work",
    "session:beta-work",
    "session:clock-tie",
    "session:enrich",
    "session:turn-then-failed",
]
BYTE_IDENTITY_FILES = [
    "backup.sqlite", "oracle.json", "expectations.json", "retries.json",
    "queued.json", "selfcheck.json", os.path.join("wal-proof", "main-only.sqlite"),
]


def _read_json(run_dir, name):
    path = os.path.join(run_dir, name)
    if os.path.islink(path) or not os.path.isfile(path):
        raise HarnessError("fixture-artifact-invalid", "%s missing or not a regular file" % name)
    with open(path, "r", encoding="utf-8") as fh:
        return json.load(fh)


def validate_run(run_dir):
    """Validate one fixture run dir; returns (checks, measurements)."""
    checks = []

    def ok(check_id, passed, measured):
        checks.append({"id": check_id, "ok": bool(passed), "measured": measured})

    selfcheck = _read_json(run_dir, "selfcheck.json")
    sc_list = selfcheck.get("checks")
    ok("selfcheck-present", isinstance(sc_list, list),
       "checks=%s" % (len(sc_list) if isinstance(sc_list, list) else -1))
    ok("selfcheck-51", isinstance(sc_list, list) and len(sc_list) == EXPECTED_CHECKS,
       "n=%s" % (len(sc_list) if isinstance(sc_list, list) else -1))
    ok("selfcheck-all-passed",
       selfcheck.get("passed") is True and isinstance(sc_list, list)
       and all(c.get("passed") is True for c in sc_list),
       "passed=%s" % selfcheck.get("passed"))

    oracle = _read_json(run_dir, "oracle.json")
    wal = oracle.get("wal_proof", {})
    for key, expected in EXPECTED_WAL.items():
        ok("wal.%s" % key, wal.get(key) == expected, "got=%r" % (wal.get(key),))
    counts = oracle.get("counts", {})
    for key, expected in EXPECTED_COUNTS.items():
        ok("counts.%s" % key, counts.get(key) == expected, "got=%r" % (counts.get(key),))
    ok("version-recompute-40", oracle.get("version_recompute") == EXPECTED_VERSION,
       "got=%r" % (oracle.get("version_recompute"),))
    ok("unparented-sessions-0", oracle.get("unparented_sessions") == 0,
       "got=%r" % (oracle.get("unparented_sessions"),))
    ok("queued-fresh-not-committed", oracle.get("queued_fresh_committed") == 0,
       "got=%r" % (oracle.get("queued_fresh_committed"),))
    sampled = oracle.get("sampled_histories")
    ok("oracle-sampled-histories-frozen",
       isinstance(sampled, dict)
       and sorted(sampled.keys()) == sorted(FROZEN_SAMPLED_HISTORIES),
       "keys=%d" % (len(sampled) if isinstance(sampled, dict) else -1))

    queued = _read_json(run_dir, "queued.json")
    ok("queued-shape",
       isinstance(queued, list) and len(queued) == 3
       and [e.get("id") for e in queued] == EXPECTED_QUEUED_IDS,
       "ids=%r" % ([e.get("id") for e in queued] if isinstance(queued, list) else []))

    retries = _read_json(run_dir, "retries.json")
    final = retries.get("final", {})
    ok("retries-final-pending-rev2",
       final.get("status") == "pending" and final.get("revision") == 2,
       "status=%r revision=%r" % (final.get("status"), final.get("revision")))

    backup = os.path.join(run_dir, "backup.sqlite")
    if os.path.islink(backup) or not os.path.isfile(backup):
        raise HarnessError("fixture-artifact-invalid", "backup.sqlite missing or not regular")
    db = sqlite3.connect("file:%s?mode=ro" % backup, uri=True)
    try:
        integrity = db.execute("PRAGMA integrity_check").fetchone()[0]
        n_events = db.execute("SELECT count(*) FROM events").fetchone()[0]
        n_nodes = db.execute("SELECT count(*) FROM nodes").fetchone()[0]
        n_managed = db.execute("SELECT count(*) FROM managed").fetchone()[0]
    finally:
        db.close()
    ok("backup-integrity", integrity == "ok", "got=%r" % (integrity,))
    ok("backup-events-34", n_events == 34, "got=%r" % (n_events,))
    ok("backup-nodes-18", n_nodes == 18, "got=%r" % (n_nodes,))
    ok("backup-managed-3", n_managed == 3, "got=%r" % (n_managed,))

    measurements = {
        "selfcheck_total": EXPECTED_CHECKS,
        "wal_main_only_events": wal.get("main_only_events_rows"),
        "wal_backup_events": wal.get("backup_events_rows"),
        "wal_committed_events": wal.get("committed_events"),
        "counts": counts,
        "version_recompute": oracle.get("version_recompute"),
    }
    return checks, measurements


def main(argv=None):
    parser = argparse.ArgumentParser(prog="validate-fixture")
    parser.add_argument("--run", action="append", required=True,
                        help="fixture run dir (repeat exactly twice)")
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    if len(args.run) != 2:
        print("validate-fixture FAILED [bad-args]: exactly two --run dirs required", file=sys.stderr)
        return 2
    try:
        checks_a, meas_a = validate_run(args.run[0])
        checks_b, meas_b = validate_run(args.run[1])
        # Run-twice byte identity (meta.json excluded: wall-clock metadata only).
        identity = {}
        for name in BYTE_IDENTITY_FILES:
            pa = os.path.join(args.run[0], name)
            pb = os.path.join(args.run[1], name)
            for p in (pa, pb):
                if os.path.islink(p) or not os.path.isfile(p):
                    raise HarnessError("fixture-artifact-invalid",
                                       "byte-identity artifact missing or not regular")
            identity[name] = sha256_file(pa) == sha256_file(pb)
        byte_identical = all(identity.values())
        summary = {
            "schema_version": 1,
            "ok": all(c["ok"] for c in checks_a + checks_b) and byte_identical,
            "byte_identical": byte_identical,
            "byte_identity": identity,
            "checks": checks_a + [
                {"id": "byte-identity." + k, "ok": v, "measured": ""}
                for k, v in identity.items()
            ] + checks_b,
            "measurements": {
                "selfcheck_total": meas_a["selfcheck_total"],
                "wal_main_only_events": meas_a["wal_main_only_events"],
                "wal_backup_events": meas_a["wal_backup_events"],
                "wal_committed_events": meas_a["wal_committed_events"],
                "counts": meas_a["counts"],
                "version_recompute": meas_a["version_recompute"],
                "backup_sha256": sha256_file(os.path.join(args.run[0], "backup.sqlite")),
            },
        }
        write_fresh_private(args.out, json.dumps(summary, indent=2, sort_keys=True) + "\n")
    except HarnessError as exc:
        print("validate-fixture FAILED [%s]: %s" % (exc.code, exc.detail), file=sys.stderr)
        return 1
    except (OSError, ValueError, sqlite3.Error) as exc:
        # Closed: exception class name only (house logging rule); no content.
        print("validate-fixture FAILED [harness-%s]" % type(exc).__name__, file=sys.stderr)
        return 1
    print("validate-fixture: ok=%s byte_identical=%s checks=%d"
          % (summary["ok"], byte_identical, len(summary["checks"])))
    return 0 if summary["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
