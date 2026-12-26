#!/usr/bin/env python3
"""M5-A legacy migration fixture: synthetic-only, deterministic, bounded.

Usage (exact contract, see tools/migration/legacy.md):

    python3 -B tools/migration/legacy/fixture.py RUN_DIR

RUN_DIR must NOT exist (fresh-slug rule; never overwrites evidence). The tool
drives the REAL legacy Python stack (darkforest.web.database/ingestion/
snapshot/history/history_explanations/management) against invented events in
an isolated state directory, keeps committed content WAL-only at proof time,
captures a consistent backup through the SQLite backup API with a writer open,
and exports the fixed-time old-side oracle plus hand-authored expectations and
bounded self-checks. Exit codes: 0 success, 1 self-check/invariant failure,
2 bad invocation. No network, no sockets, no Canvas, no production data.
"""

import json
import os
import platform
import sqlite3
import sys
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import env  # noqa: E402
import events as fx  # noqa: E402
import expect as expect_mod  # noqa: E402
import oracle as oracle_mod  # noqa: E402
import wal  # noqa: E402


def _usage():
    print("usage: python3 -B tools/migration/legacy/fixture.py RUN_DIR", file=sys.stderr)


def _write_json(path, payload):
    path.write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n")


def secure_run_dir(arg, repo_root):
    """Create the evidence directory: fresh m5-* under target/verification only.

    No '..' traversal, no symlinked path components, no reuse of an existing
    directory; created 0700 private. Exits 2 on any violation (fail closed).
    """
    if not arg or ".." in Path(arg).parts:
        print("RUN_DIR must be a fresh m5-* path without '..'", file=sys.stderr)
        sys.exit(2)
    base = repo_root / "target" / "verification"
    if not base.is_dir():
        print("target/verification is missing from the repository", file=sys.stderr)
        sys.exit(2)
    candidate = Path(os.path.abspath(arg))
    if candidate.resolve() != candidate:
        print("RUN_DIR path must not traverse symlinks", file=sys.stderr)
        sys.exit(2)
    try:
        candidate.relative_to(base.resolve())
    except ValueError:
        print("RUN_DIR must live under target/verification", file=sys.stderr)
        sys.exit(2)
    if not candidate.name.startswith("m5-"):
        print("RUN_DIR name must start with 'm5-'", file=sys.stderr)
        sys.exit(2)
    if candidate.exists() or candidate.is_symlink():
        print(f"refusing to reuse existing RUN_DIR: {candidate}", file=sys.stderr)
        sys.exit(2)
    candidate.mkdir(mode=0o700)
    os.chmod(candidate, 0o700)
    return candidate


def _harden(run_dir):
    """Directories 0700, files 0600, everywhere under the evidence directory."""
    for path in sorted(run_dir.rglob("*")):
        if path.is_symlink():
            continue
        os.chmod(path, 0o700 if path.is_dir() else 0o600)


def main(argv):
    if len(argv) != 2:
        _usage()
        return 2
    run_dir = secure_run_dir(argv[1], env.REPO_ROOT)
    (run_dir / "wal-proof").mkdir(mode=0o700)

    state_dir = env.isolate(run_dir)
    os.chmod(state_dir, 0o700)
    db_path = state_dir / "dashboard.sqlite"

    # Isolation is in place; NOW importing the legacy stack.
    from darkforest.web import history as history_mod
    from darkforest.web import history_explanations as explanations
    from darkforest.web import ingestion
    from darkforest.web import settings
    from darkforest.web import snapshot as snapshot_mod
    from darkforest.web.database import setup
    from darkforest.web.management import record_action

    # 1. setup() FIRST: it initializes the database file and engages WAL. The
    #    guard connection is opened only AFTER the file exists — a connection
    #    opened against a missing file is not registered by SQLite, and the
    #    next close would checkpoint everything into the main file.
    setup()
    writer = wal.open_writer(db_path)

    # 2. Committed synthetic batches through the real reducer.
    for name, batch in fx.BATCHES:
        ingestion.ingest(batch)
        print(f"ingested batch {name} ({len(batch)} events)")

    # 3. Replays: exact duplicate, late enrichment with source + transcript.
    for name, replay in fx.REPLAYS:
        ingestion.ingest(replay)
        print(f"ingested replay {name}")

    # 4. Direct management-reducer steps (archive precedence, tie, tombstone).
    with writer:
        for cid, action, offset, event_id in fx.DIRECT_ACTIONS:
            record_action(writer, cid, action, fx.t(offset), event_id)
    print("applied direct record_action steps")

    # 5. Explanation jobs: pending, simulated prior failure, queued retry.
    explanations.uuid4 = env.DeterministicUuid4()
    with env.frozen_time(fx.NOW), writer:
        first = explanations.request_job(writer, fx.SESSION_ENRICH, "en-1",
                                         fx.CANVAS_ALPHA, start=True)
    job_created = _job_row(writer, "en-1")
    with writer:
        writer.execute("UPDATE explanations SET status='failed', next_check=?"
                       " WHERE event='en-1'", (fx.NOW - 10,))
    job_failed = _job_row(writer, "en-1")
    with env.frozen_time(fx.NOW), writer:
        second = explanations.request_job(writer, fx.SESSION_ENRICH, "en-1",
                                          fx.CANVAS_ALPHA, start=True, retry=True)
    job_final = _job_row(writer, "en-1")
    print(f"job created={first['status']} requeued={second['status']}")

    # 6. WAL proof: main-only copy misses the committed events; the backup API
    #    with the guard still open sees everything.
    live = wal.live_counts(db_path)
    proof = wal.main_only_proof(db_path, run_dir / "wal-proof" / "main-only.sqlite")
    backup_path = run_dir / "backup.sqlite"
    backup = wal.take_backup(writer, backup_path)
    backup_journal = wal.normalize_backup_journal(backup_path)
    writer.close()  # last connection: checkpoint folds the WAL back; WAL removed.
    post_close = wal.live_counts(db_path)

    wal_proof = {
        "journal_mode_live": live["journal_mode"],
        "backup_journal_normalized": backup_journal,
        "autocheckpoint": 0,
        "committed_events": live["events"],
        "max_event_rowid": live["max_event_rowid"],
        **proof,
        "backup_events_rows": backup["backup_counts"]["events"],
        "backup_integrity": backup["backup_integrity"],
        "writer_was_open": backup["writer_was_open"],
    }
    print(f"wal proof: live={live['events']} main-only-table={proof['main_only_events_table_present']}"
          f" backup={backup['backup_counts']['events']} integrity={backup['backup_integrity']}")

    # 7. Negative checks on a SEPARATE throwaway database (atomicity proofs).
    negatives = expect_mod.run_negative_checks(
        settings, setup, ingestion.ingest, str(state_dir / "negative.sqlite"))
    for check in negatives:
        print(f"negative {check['name']}: {'PASS' if check['passed'] else 'FAIL'} ({check['detail']})")

    # 8. Fixed-time read-only export over the backup + independent views.
    export = oracle_mod.export(backup_path, fx.NOW, settings, snapshot_mod, history_mod)
    indep = oracle_mod.independent_views(backup_path, explanations)
    oracle_doc = {
        "schema_version": 1,
        "frozen_now": fx.NOW,
        **export,
        "tree_order": indep["tree_order"],
        "ui_dfs_order": oracle_mod.ui_dfs_order(export["snapshot"]["nodes"]),
        "visibility": indep["visibility"],
        "counts": indep["counts"],
        "jobs": indep["jobs"],
        "version_recompute": indep["version_recompute"],
        "node_clocks": indep["node_clocks"],
        "canvas_meta": indep["canvas_meta"],
        "unparented_sessions": indep["unparented_sessions"],
        "queued_fresh_committed": indep["queued_fresh_committed"],
        "stored": indep["stored"],
        "wal_proof": wal_proof,
    }

    # 9. Bounded self-verification against the hand-authored expectations.
    checks = expect_mod.selfcheck(oracle_doc, wal_proof, negatives, post_close,
                                  ingestion.validate)
    oracle_doc["selfcheck_passed"] = all(c["passed"] for c in checks)

    # 10. Artifacts.
    retries_doc = {
        "schema_version": 1,
        "steps": [
            {"step": "create", "event": "en-1", "status": job_created["status"],
             "revision": job_created["revision"], "run": job_created["run"],
             "note": "request_job(start=True) at the frozen clock; deterministic uuid4"},
            {"step": "simulate_prior_failure", "event": "en-1",
             "status": job_failed["status"],
             "note": "row forced to status='failed', next_check=NOW-10 by direct SQL on the"
                     " real schema; the legacy worker socket is never contacted"},
            {"step": "queued_retry", "event": "en-1", "status": job_final["status"],
             "revision": job_final["revision"], "run": job_final["run"],
             "note": "request_job(start=True, retry=True) re-queued the failed job"},
        ],
        "final": job_final,
    }
    meta_doc = {
        "schema_version": 1,
        "utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "argv": list(argv),
        "python": platform.python_version(),
        "sqlite": sqlite3.sqlite_version,
        "platform": platform.platform(),
        "now": fx.NOW,
        "stale": 60.0,
        "stall": 300.0,
        "notes": "fixture content is frozen-clock deterministic; this wall-clock"
                 " metadata is excluded from run-twice byte comparisons",
    }
    _write_json(run_dir / "oracle.json", oracle_doc)
    _write_json(run_dir / "expectations.json", expect_mod.expectations_document())
    _write_json(run_dir / "retries.json", retries_doc)
    _write_json(run_dir / "queued.json", fx.QUEUED_EVENTS)
    _write_json(run_dir / "selfcheck.json",
                {"schema_version": 1, "passed": oracle_doc["selfcheck_passed"],
                 "checks": checks})
    _write_json(run_dir / "meta.json", meta_doc)
    _harden(run_dir)

    failed = [c for c in checks if not c["passed"]]
    print(f"self-checks: {len(checks) - len(failed)}/{len(checks)} passed")
    for check in failed:
        print(f"FAILED {check['name']}: {check['detail']}", file=sys.stderr)
    return 0 if oracle_doc["selfcheck_passed"] else 1


def _job_row(writer, event_id):
    row = writer.execute(
        "SELECT event, node, conversation, status, run, created, next_check,"
        " revision, warning_count FROM explanations WHERE event=?", (event_id,)).fetchone()
    return {"event": row[0], "node": row[1], "conversation": row[2], "status": row[3],
            "run": row[4], "created": row[5], "next_check": row[6], "revision": row[7],
            "warning_count": row[8]}


if __name__ == "__main__":
    sys.exit(main(sys.argv))
