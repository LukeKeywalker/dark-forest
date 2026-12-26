"""M5-H summary builder: the stable named minimum inventory + measurements for F.

Usage (repo root; stdlib only):

    env -i PATH=/usr/bin:/bin python3 -B tools/migration/harness/summary.py \
        --evid EVID_DIR --phases EVID_DIR/phases.rc \
        --gate-rc N --start UTC --end UTC --out EVID_DIR/summary.json

Reads the gate's append-only phase ledger (one "<phase-id> <rc|skip>" line per
phase) plus every sanitized harness artifact in the evidence dir, and emits
summary.json:

  * inventory — the FIXED, stable, named minimum phase inventory (PHASE_ORDER
    below), in order, each with ran/rc. A phase that is MISSING, DUPLICATED,
    SKIPPED or ERRORED makes the summary fail closed (ok=false); the gate's
    own exit status then fails with it.
  * measurements — the bounded numbers F aggregates (fixture self-checks and
    WAL proof, byte identity, import counts, comparison checks, drain proof,
    negative-control outcomes, phase check inventories, head transitions).
    Numbers/flags/closed ids only — never row content, event bodies, log text,
    environment values or credentials.

COUNT VALIDATION (not just failure==0): every collected artifact is validated
against its frozen minimum — fixture 51/51 + WAL 0-vs-34 + counts 34/18/3 +
byte identity; B3 transform 10/10; offline_check enforced via rc (its 26
checks exit 1 on ANY failure); C phases re-validated against the frozen
check_phase inventory (missing/duplicate/non-ok/malformed ALL fail) plus
bootstrap 9+9 migrations / 2 databases; H SQL comparison exactly c01-c10 all
ok with 34/18/3 compared; drain 9 named checks + one-fresh/35-events proof;
digest compare ok with >=1 table; every negative control ok with its closed
code/proof fields; imports pinned at 34/18/3 with the SAME backup sha.

Exit 0 when the inventory is complete and every collected artifact validates,
1 otherwise. Fresh-only 0600 output; existing evidence is never touched.
"""

import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pg import HarnessError, write_fresh_private  # noqa: E402
from check_phase import validate_report  # noqa: E402  (frozen C inventory)

# The FIXED minimum inventory (stable names; F may rely on this order).
PHASE_ORDER = [
    "fixture_r1",
    "fixture_r2",
    "fixture_validate",
    "offline_check",
    "offline_transform",
    "sbt_classpath",
    "extract_classpath",
    "create_shadow_db",
    "bootstrap",
    "neg_changed_source",
    "neg_malformed_source",
    "neg_oracle_present",
    "neg_nested_run_dir",
    "neg_constraint_rollback",
    "preflight_darkforest",
    "import_darkforest",
    "preflight_m5_shadow",
    "import_m5_shadow",
    "assert_equality",
    "compare_sqlite_pg",
    "digest_pre",
    "shadow",
    "digest_post",
    "digest_compare",
    "drain_rollback",
    "write",
    "nonempty_refusal",
    "digest_shadow_postwrite",
    "equality_shadow_postwrite",
    "restore_create",
    "restore_pipe",
    "recover",
]

# Sanitized artifacts aggregated into measurements (name -> extractor kind).
ARTIFACTS = {
    "fixture-validate.json": "fixture",
    "bootstrap.json": "c_phase_raw",
    "shadow.json": "c_phase_raw",
    "write.json": "c_phase_raw",
    "recover.json": "c_phase_raw",
    "check-bootstrap.json": "phase_checks",
    "check-shadow.json": "phase_checks",
    "check-write.json": "phase_checks",
    "check-recover.json": "phase_checks",
    "import-report-darkforest.json": "import_counts",
    "import-report-m5_shadow.json": "import_counts",
    "offline-transform-report.json": "b3",
    "compare-sqlite-pg.json": "compare",
    "digest-compare.json": "digest",
    "drain-summary.json": "drain",
    "neg-changed-source.json": "control",
    "neg-malformed-source.json": "control",
    "neg-oracle-present.json": "control",
    "neg-nested-run-dir.json": "control",
    "neg-constraint-rollback.json": "control",
    "neg-nonempty-refusal.json": "control",
}

# --- frozen expected numbers (derived from the A fixture pins + runtime.md) -----
FIXTURE_TOTAL = 51
WAL_MAIN_ONLY = 0
WAL_BACKUP_EVENTS = 34
COUNTS_EVENTS = 34
COUNTS_NODES = 18
COUNTS_MANAGED = 3
VERSION_RECOMPUTE = 40
B3_PASS = 10
C_COMPARE_IDS = [
    "c01-arrival-order", "c02-events", "c03-source-refs", "c04-transcript",
    "c05-nodes-clocks", "c06-managed", "c07-quarantine", "c08-counts-head",
    "c09-no-fabricated-effects", "c10-visibility-claims",
]
DRAIN_IDS = [
    "restore-integrity", "restore-events-34", "dupes-present-pre",
    "drain1-integrity", "drain1-one-fresh", "drain1-dupes-suppressed",
    "drain2-integrity", "drain2-still-one-fresh", "drain2-dupes-suppressed",
]
CONTROL_CODES = {
    "changed-source": "source-sha256-mismatch",
    "malformed-source": "event-invalid",
    "oracle-present": "oracle-present",
    "nested-run-dir": "run-dir-invalid",
    "nonempty-refusal": "target-not-empty",
}


def _load_json(evid, name):
    path = os.path.join(evid, name)
    if os.path.islink(path) or not os.path.isfile(path):
        return None
    with open(path, "r", encoding="utf-8") as fh:
        return json.load(fh)


def _int_eq(value, expected):
    return isinstance(value, int) and not isinstance(value, bool) and value == expected


def main(argv=None):
    parser = argparse.ArgumentParser(prog="summary")
    parser.add_argument("--evid", required=True)
    parser.add_argument("--phases", required=True)
    parser.add_argument("--gate-rc", required=True, type=int)
    parser.add_argument("--start", required=True)
    parser.add_argument("--end", required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    try:
        # --- phase ledger (append-only "<id> <rc|skip>" lines) ------------------
        entries = {}
        duplicates = []
        if os.path.islink(args.phases) or not os.path.isfile(args.phases):
            raise HarnessError("summary-phases-missing", "phase ledger missing")
        with open(args.phases, "r", encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if not line:
                    continue
                parts = line.split()
                if len(parts) != 2:
                    raise HarnessError("summary-phases-malformed", "phase ledger line malformed")
                pid, rc = parts
                if pid in entries:
                    duplicates.append(pid)
                entries[pid] = None if rc == "skip" else int(rc)
        unknown = sorted(set(entries) - set(PHASE_ORDER))
        missing = [p for p in PHASE_ORDER if p not in entries]
        inventory = []
        for pid in PHASE_ORDER:
            rc = entries.get(pid, "absent")
            ran = rc != "skip" and rc != "absent"
            inventory.append({"id": pid, "ran": ran, "rc": None if ran is False else rc})
        inventory_ok = (not missing and not duplicates and not unknown
                        and all(e["ran"] and e["rc"] == 0 for e in inventory))
        failed_phases = [e["id"] for e in inventory if not (e["ran"] and e["rc"] == 0)]

        # --- artifact aggregation + COUNT validation ----------------------------
        measurements = {}
        artifact_ok = {}
        validation_notes = {}

        def note(name, key, ok_):
            validation_notes.setdefault(name, {})[key] = bool(ok_)

        for name, kind in sorted(ARTIFACTS.items()):
            doc = _load_json(args.evid, name)
            if doc is None or not isinstance(doc, dict):
                artifact_ok[name] = False
                continue
            if kind == "fixture":
                m = doc.get("measurements", {})
                counts = m.get("counts", {}) if isinstance(m.get("counts"), dict) else {}
                ok_ = (doc.get("ok") is True
                       and doc.get("byte_identical") is True
                       and _int_eq(m.get("selfcheck_total"), FIXTURE_TOTAL)
                       and _int_eq(m.get("wal_main_only_events"), WAL_MAIN_ONLY)
                       and _int_eq(m.get("wal_backup_events"), WAL_BACKUP_EVENTS)
                       and _int_eq(counts.get("events"), COUNTS_EVENTS)
                       and _int_eq(counts.get("nodes"), COUNTS_NODES)
                       and _int_eq(counts.get("managed"), COUNTS_MANAGED)
                       and _int_eq(m.get("version_recompute"), VERSION_RECOMPUTE))
                measurements["fixture"] = {
                    "selfcheck_total": m.get("selfcheck_total"),
                    "wal_main_only_events": m.get("wal_main_only_events"),
                    "wal_backup_events": m.get("wal_backup_events"),
                    "wal_committed_events": m.get("wal_committed_events"),
                    "counts": counts,
                    "version_recompute": m.get("version_recompute"),
                    "backup_sha256": m.get("backup_sha256"),
                    "byte_identical": doc.get("byte_identical"),
                }
                note(name, "51/51 + wal 0-vs-34 + counts 34/18/3 + byte identity", ok_)
                artifact_ok[name] = ok_
            elif kind == "c_phase_raw":
                # INDEPENDENT re-validation of the raw C phase report against the
                # frozen minimum named inventory (same rules as check_phase.py).
                phase = name[:-len(".json")]
                clean, info = validate_report(doc, phase)
                measurements.setdefault("phases", {})[phase] = {
                    "ok": info["ok"],
                    "checks_total": info["checks_total"],
                    "failures": info["failures"],
                    "missing_required": info["missing_required"],
                    "duplicate_required": info["duplicate_required"],
                    "bad_checks": info["bad_checks"],
                    "counts_ok": info["counts_ok"],
                }
                note(name, "frozen inventory + counts", clean)
                artifact_ok[name] = clean
            elif kind == "phase_checks":
                phase = name[len("check-"):-len(".json")]
                ok_ = (doc.get("ok") is True
                       and doc.get("missing_required") == []
                       and doc.get("duplicate_required") == []
                       and doc.get("bad_checks") == 0
                       and doc.get("counts_ok") is True)
                note(name, "gate-side phase check clean", ok_)
                artifact_ok[name] = ok_
            elif kind == "import_counts":
                db = name[len("import-report-"):-len(".json")]
                c = doc.get("counts", {}) if isinstance(doc.get("counts"), dict) else {}
                ok_ = (_int_eq(c.get("ingest_events"), COUNTS_EVENTS)
                       and _int_eq(c.get("ingest_nodes"), COUNTS_NODES)
                       and _int_eq(c.get("ingest_managed"), COUNTS_MANAGED)
                       and _int_eq(c.get("legacy_order"), COUNTS_EVENTS)
                       and _int_eq(c.get("nodes"), COUNTS_NODES))
                measurements.setdefault("imports", {})[db] = {
                    "counts": c,
                    "source_sha256": doc.get("source_sha256"),
                    "digest_tables": len(doc.get("digests", {})) if isinstance(doc.get("digests"), dict) else 0,
                    "counts_validated": ok_,
                }
                note(name, "counts 34/18/3/34/18", ok_)
                artifact_ok[name] = ok_
            elif kind == "b3":
                checks = doc.get("checks", {}) if isinstance(doc.get("checks"), dict) else {}
                ok_ = _int_eq(checks.get("pass"), B3_PASS) and _int_eq(checks.get("fail"), 0)
                measurements["offline_transform"] = {
                    "pass": checks.get("pass"),
                    "fail": checks.get("fail"),
                    "counts": doc.get("counts"),
                    "source_sha256": doc.get("source_sha256"),
                }
                note(name, "B3 transform 10/10", ok_)
                artifact_ok[name] = ok_
            elif kind == "compare":
                checks = doc.get("checks", []) if isinstance(doc.get("checks"), list) else []
                ids = [c.get("id") for c in checks if isinstance(c, dict)]
                all_ok = bool(checks) and all(
                    isinstance(c, dict) and c.get("ok") is True for c in checks)
                exact_inventory = sorted(ids) == sorted(C_COMPARE_IDS) and len(ids) == len(C_COMPARE_IDS)
                m = doc.get("measurements", {}) if isinstance(doc.get("measurements"), dict) else {}
                nums_ok = (_int_eq(m.get("events_compared"), COUNTS_EVENTS)
                           and _int_eq(m.get("nodes_compared"), COUNTS_NODES)
                           and _int_eq(m.get("managed_compared"), COUNTS_MANAGED))
                ok_ = doc.get("ok") is True and all_ok and exact_inventory and nums_ok
                measurements["compare"] = {
                    "ok": doc.get("ok"),
                    "checks": [i for i in ids if i],
                    "inventory_exact": exact_inventory,
                    "measurements": m,
                }
                note(name, "c01-c10 exact + 34/18/3 compared", ok_)
                artifact_ok[name] = ok_
            elif kind == "digest":
                ok_ = (doc.get("ok") is True
                       and isinstance(doc.get("tables_compared"), int)
                       and doc.get("tables_compared") >= 1
                       and doc.get("digest_mismatches") == [])
                measurements["digest_compare"] = {
                    "ok": doc.get("ok"),
                    "tables_compared": doc.get("tables_compared"),
                    "mismatches": len(doc.get("digest_mismatches", [])),
                }
                note(name, "digest equality, >=1 table, 0 mismatches", ok_)
                artifact_ok[name] = ok_
            elif kind == "drain":
                checks = doc.get("checks", []) if isinstance(doc.get("checks"), list) else []
                ids = [c.get("id") for c in checks if isinstance(c, dict)]
                all_ok = bool(checks) and all(
                    isinstance(c, dict) and c.get("ok") is True for c in checks)
                exact_inventory = sorted(ids) == sorted(DRAIN_IDS) and len(ids) == len(DRAIN_IDS)
                m = doc.get("measurements", {}) if isinstance(doc.get("measurements"), dict) else {}
                nums_ok = (_int_eq(m.get("events_before"), COUNTS_EVENTS)
                           and _int_eq(m.get("events_after_drain1"), COUNTS_EVENTS + 1)
                           and _int_eq(m.get("events_after_drain2"), COUNTS_EVENTS + 1)
                           and _int_eq(m.get("fresh_committed"), 1))
                ok_ = doc.get("ok") is True and all_ok and exact_inventory and nums_ok
                measurements["drain"] = {
                    "ok": doc.get("ok"),
                    "checks_validated": exact_inventory and all_ok,
                    "measurements": m,
                }
                note(name, "9 named checks + one-fresh/35-events", ok_)
                artifact_ok[name] = ok_
            elif kind == "control":
                cname = name[len("neg-"):-len(".json")]
                m = doc.get("measurements", {}) if isinstance(doc.get("measurements"), dict) else {}
                checks = doc.get("checks", []) if isinstance(doc.get("checks"), list) else []
                all_ok = bool(checks) and all(
                    isinstance(c, dict) and c.get("ok") is True for c in checks)
                if cname == "constraint-rollback":
                    ok_ = (doc.get("ok") is True and all_ok
                           and m.get("sqlstate_proven") is True
                           and _int_eq(m.get("sentinel_rows"), 0)
                           and m.get("stage_empty") is True)
                elif cname == "nonempty-refusal":
                    head_after = m.get("head_after")
                    ok_ = (doc.get("ok") is True and all_ok
                           and m.get("importer_code") == CONTROL_CODES["nonempty-refusal"]
                           and m.get("counts_unchanged") is True
                           and isinstance(head_after, int) and not isinstance(head_after, bool)
                           and head_after >= 1)
                else:
                    ok_ = (doc.get("ok") is True and all_ok
                           and m.get("importer_code") == CONTROL_CODES.get(cname)
                           and m.get("stage_empty") is True)
                measurements.setdefault("controls", {})[cname] = {
                    "ok": doc.get("ok"),
                    "measurements": m,
                }
                note(name, "control confirmed (closed code / SQLSTATE proof)", ok_)
                artifact_ok[name] = ok_

        # offline_check is enforced via its rc (26 checks; ANY failure exits 1);
        # record the enforcement basis explicitly for F.
        note("offline_check", "rc-enforced (26 checks; any failure exits 1)",
             entries.get("offline_check") == 0)

        # Cross-artifact: both imports + B3 must carry the SAME backup sha as the
        # fixture evidence backup.
        fixture_sha = (measurements.get("fixture", {}) or {}).get("backup_sha256")
        if isinstance(fixture_sha, str) and fixture_sha:
            for db, imp in measurements.get("imports", {}).items():
                same = imp.get("source_sha256") == fixture_sha
                note("import-%s" % db, "same backup sha as evidence", same)
                artifact_ok["import-report-%s.json" % db] = \
                    artifact_ok.get("import-report-%s.json" % db, False) and same
            b3 = measurements.get("offline_transform", {}) or {}
            same = b3.get("source_sha256") == fixture_sha
            note("offline_transform", "same backup sha as evidence", same)
            artifact_ok["offline-transform-report.json"] = \
                artifact_ok.get("offline-transform-report.json", False) and same

        all_artifacts_ok = all(artifact_ok.values())
        ok = inventory_ok and all_artifacts_ok and args.gate_rc == 0
        summary = {
            "schema_version": 1,
            "run_id": os.path.basename(args.evid),
            "start_utc": args.start,
            "end_utc": args.end,
            "gate_rc": args.gate_rc,
            "ok": bool(ok),
            "inventory_ok": inventory_ok,
            "inventory": inventory,
            "missing_phases": missing,
            "duplicate_phases": duplicates,
            "unknown_phases": unknown,
            "failed_phases": failed_phases,
            "artifacts_missing": sorted(n for n, v in artifact_ok.items() if not v),
            "validation_notes": validation_notes,
            "measurements": measurements,
        }
        write_fresh_private(args.out, json.dumps(summary, indent=2, sort_keys=True) + "\n")
    except HarnessError as exc:
        print("summary FAILED [%s]: %s" % (exc.code, exc.detail), file=sys.stderr)
        return 1
    except (OSError, ValueError) as exc:
        print("summary FAILED [harness-%s]" % type(exc).__name__, file=sys.stderr)
        return 1
    print("summary: ok=%s inventory_ok=%s phases=%d artifacts_ok=%s"
          % (summary["ok"], inventory_ok, len(inventory), all_artifacts_ok))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())