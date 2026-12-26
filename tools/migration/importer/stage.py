"""Stage orchestration: preflight, the atomic import, post-import verification and the
deterministic digest report (the replay-equality surface worker C consumes).

Ordering contract (NO side effects on error):
  1. preflight (read-only): guard token + tracked-pg.run container verification, backup
     integrity/schema, migrations V1..V9, core tables empty, oracle.json ABSENT, run-dir
     path pattern, optional source sha256 binding;
  2. extract + validate the backup; RE-VERIFY the source sha256 pin (the backup must be
     the exact pinned snapshot) BEFORE any database write;
  3. build every row set deterministically (bridge, projection, ingest, arrival order,
     quarantine, audit) and the atomic script IN MEMORY;
  4. guard.verify_before_write() (full container re-verification + raw-token re-check);
  5. ONE psql transaction: DDL (m5_rehearsal, fresh-only) -> LOCK TABLE ACCESS EXCLUSIVE
     -> in-transaction empty checks -> COPY blocks -> integrity checks (no source event
     loss) -> COMMIT. Any error rolls everything back;
  6. ONLY AFTER COMMIT: write import.sql / quarantine.json / the report — fresh-only
     (O_EXCL; never overwrite, never follow a symlink). A failed import leaves NO files.

The authoritative empty-stage enforcement is IN the transaction (after ACCESS EXCLUSIVE
locks), so no concurrent writer can slip a row in between check and write; the preflight
check is a fast early refusal. Occupied target => refusal; never destructive replacement.
"""

import hashlib
import json
import os
import re

from errors import ImporterError
from guard import Guard
from legacy_source import check_schema, extract, open_backup
from quarantine import build_durable_rows, build_manifest, write_manifest
from sql_emit import build_script, write_new_private

# Repository root (this file lives at <root>/tools/migration/importer/stage.py).
_ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", ".."))
_VERIFICATION_DIR = os.path.join(_ROOT, "target", "verification")
RUN_DIR_RE = re.compile(r"^m5-[A-Za-z0-9][A-Za-z0-9._-]*$")

EXPECTED_MIGRATIONS = [
    "V1__initial", "V2__reads", "V3__projection_and_commit_head", "V4__grave_trust",
    "V5__conversation_visibility_trust", "V6__routing_stamp", "V7__creation",
    "V8__ingest", "V9__management",
]

# Core tables whose emptiness a fresh stage requires (the m5_rehearsal schema is created
# by the import itself and checked inside the transaction after its DDL).
EMPTY_REQUIRED = [
    "forests", "workspaces", "membership_grants", "conversations", "nodes", "node_events",
    "node_flat", "node_graves", "ingest_events", "ingest_nodes", "ingest_managed",
    "ingest_meta", "receipts", "audit", "journal", "creations", "creation_refusals",
    "managed_state", "manage_jobs", "manage_receipts", "manage_receipt_results",
    "explanation_jobs", "explanation_report_items", "explanation_refusals", "events",
]

M5_TABLES = ["m5_rehearsal.legacy_order", "m5_rehearsal.quarantine", "m5_rehearsal.import_audit"]

# Digest table specs: (table, order-by columns). row_to_json-based digests distinguish
# NULL from empty string (json null vs json "").
DIGEST_TABLES = [
    ("forests", "forest_id"),
    ("workspaces", "forest_id, workspace_id"),
    ("membership_grants", "forest_id, actor_id, workspace_id, permission"),
    ("conversations", "conversation_id"),
    ("nodes", "node_id"),
    ("node_events", "seq"),
    ("node_flat", "node_id"),
    ("ingest_meta", "forest_id"),
    ("ingest_events", "event_id"),
    ("ingest_nodes", "node_id"),
    ("ingest_managed", "conversation_id"),
    ("m5_rehearsal.legacy_order", "legacy_rowid"),
    ("m5_rehearsal.quarantine", "event_id"),
    ("m5_rehearsal.import_audit", "forest_id"),
    ("routing_stamp", "id"),
]


def source_sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def validate_run_dir(run_dir: str) -> str:
    """The rehearsal run dir must be a FRESH m5-* directory directly under the checkout's
    target/verification (the fixture's own rule; C provisions one per import). Refuses
    symlinks, outside paths, foreign names, and any dir that already carries oracle.json
    (imports run from dedicated copies holding ONLY backup.sqlite + known synthetic
    inputs — the oracle is the independent comparison surface, never an import input)."""
    if os.path.islink(run_dir):
        raise ImporterError("run-dir-invalid", "run dir is a symlink; refusing")
    real = os.path.realpath(run_dir)
    expected_parent = os.path.realpath(_VERIFICATION_DIR)
    if os.path.dirname(real) != expected_parent:
        raise ImporterError("run-dir-invalid",
                            "run dir must live directly under target/verification")
    if not RUN_DIR_RE.fullmatch(os.path.basename(real)):
        raise ImporterError("run-dir-invalid", "run dir name must match the m5-* pattern")
    if not os.path.isdir(real):
        raise ImporterError("run-dir-invalid", "run dir does not exist or is not a directory")
    if os.path.exists(os.path.join(real, "oracle.json")):
        raise ImporterError("oracle-present",
                            "run dir carries oracle.json; imports use dedicated copies without it")
    return real


def preflight(guard: Guard, backup_path: str, run_dir: str, expect_sha256=None) -> dict:
    if expect_sha256 is not None:
        if not re.fullmatch(r"[0-9a-f]{64}", expect_sha256):
            raise ImporterError("source-sha256-unexpected", "--expect-source-sha256 is not 64-hex")
    guard.inspect_container()
    guard.wait_ready()
    db = open_backup(backup_path)
    try:
        check_schema(db)
    finally:
        db.close()
    sha = source_sha256(backup_path)
    if expect_sha256 is not None and sha != expect_sha256:
        raise ImporterError("source-sha256-mismatch", "backup snapshot differs from the expected sha256")
    # Target migrations: exactly the nine registered versions.
    rows = guard.psql_query("SELECT version FROM schema_migrations ORDER BY version")
    versions = sorted(r[0] for r in rows)
    if versions != sorted(EXPECTED_MIGRATIONS):
        raise ImporterError("target-migrations-incomplete",
                            "schema_migrations is not exactly V1..V9 (got {} entries)".format(len(versions)))
    # Fast early empty-stage refusal (the authoritative check is inside the transaction).
    for table in EMPTY_REQUIRED:
        row = guard.psql_query("SELECT count(*) FROM {}".format(table))
        if row and row[0][0] != "0":
            raise ImporterError("target-not-empty",
                                "stage is not empty: {} has rows (no destructive replacement)".format(table))
    # m5_rehearsal tables may not exist yet (the import creates them); if they do, they
    # must be empty (fresh-only).
    for table in M5_TABLES:
        exists = guard.psql_query("SELECT to_regclass('{}') IS NOT NULL".format(table))
        if exists and exists[0][0] == "t":
            row = guard.psql_query("SELECT count(*) FROM {}".format(table))
            if row and row[0][0] != "0":
                raise ImporterError("target-not-empty",
                                    "stage is not empty: {} has rows (fresh-only)".format(table))
    return {"source_sha256": sha, "run_slug": guard.run_slug}


def _empty_check_sql() -> str:
    """Static in-transaction empty check (closed message; runs after ACCESS EXCLUSIVE
    locks over every checked table)."""
    conditions = " OR ".join(
        "EXISTS (SELECT 1 FROM {})".format(t) for t in (EMPTY_REQUIRED + M5_TABLES))
    return ("DO $df_empty$ BEGIN\n"
            "  IF {} THEN\n"
            "    RAISE EXCEPTION 'stage-not-empty';\n"
            "  END IF;\n"
            "END $df_empty$;").format(conditions)


def _integrity_check_sql() -> str:
    """Static in-transaction integrity checks (no source event loss; arrival order
    completeness). Closed messages only."""
    return ("DO $df_integrity$ BEGIN\n"
            "  IF (SELECT count(*) FROM m5_rehearsal.legacy_order)\n"
            "     <> (SELECT count(*) FROM ingest_events) THEN\n"
            "    RAISE EXCEPTION 'legacy-order-count-mismatch';\n"
            "  END IF;\n"
            "  IF EXISTS (\n"
            "       SELECT 1 FROM m5_rehearsal.legacy_order o\n"
            "        WHERE NOT EXISTS (\n"
            "          SELECT 1 FROM ingest_events e WHERE e.event_id = o.event_id)) THEN\n"
            "    RAISE EXCEPTION 'legacy-order-orphan-event';\n"
            "  END IF;\n"
            "  IF (SELECT count(DISTINCT legacy_rowid) FROM m5_rehearsal.legacy_order)\n"
            "     <> (SELECT count(*) FROM m5_rehearsal.legacy_order) THEN\n"
            "    RAISE EXCEPTION 'legacy-order-rowid-duplicate';\n"
            "  END IF;\n"
            "END $df_integrity$;")


def import_snapshot(guard: Guard, backup_path: str, forest_id: str, workspaces: list,
                    grants: list, run_dir: str, expect_sha256: str,
                    report_out: str) -> dict:
    """Full import. Writes NO file before COMMIT; returns the report dict (written here
    fresh-only after a successful commit)."""
    # 0. Fresh-only output paths checked BEFORE any write (no post-commit failure mode).
    output_paths = [os.path.join(run_dir, "import.sql"),
                    os.path.join(run_dir, "quarantine.json"),
                    report_out]
    for path in output_paths:
        if os.path.islink(path):
            raise ImporterError("output-exists", "output path is a symlink; refusing")
        if os.path.exists(path):
            raise ImporterError("output-exists", "output path already exists; refusing to overwrite")

    # 1. Source pin re-verified BEFORE any database write.
    sha = source_sha256(backup_path)
    if sha != expect_sha256:
        raise ImporterError("source-sha256-mismatch", "backup snapshot differs from the pinned sha256")

    # 2. Extract + validate.
    db = open_backup(backup_path)
    try:
        legacy = extract(db)
    finally:
        db.close()

    # 3. Deterministic row sets.
    from bridge import Bridge
    from ingest_rows import build_ingest_rows
    from projection import event_max_from, rebuild_flat

    registered = set(workspaces)
    bridge = Bridge(forest_id, legacy, registered).run()
    conv_hidden = {conv for (conv, _f, _w, _s, _a, hidden, _o, _r) in bridge.conversations if hidden}
    flat = rebuild_flat(forest_id, bridge.nodes, conv_hidden, event_max_from(bridge.node_events))

    forests_rows = [(forest_id, 0)]  # NEW consistent watermark: fresh head 0, empty journal.
    workspace_rows = [(forest_id, ws) for ws in sorted(registered)]
    grant_rows = [(forest_id, actor, ws, permission)
                  for (actor, permission) in sorted(grants)
                  for ws in sorted(registered)]
    ingest = build_ingest_rows(forest_id, legacy)
    quarantine_rows = build_durable_rows(legacy, forest_id)
    audit_rows = [(forest_id, sha, len(legacy["events"]), len(legacy["nodes"]),
                   len(legacy["managed"]))]

    tables = {
        "forests": forests_rows,
        "workspaces": workspace_rows,
        "membership_grants": grant_rows,
        "conversations": bridge.conversations,
        "nodes": bridge.nodes,
        "node_events": bridge.node_events,
        "node_flat": flat,
        "m5_rehearsal.legacy_order": ingest.pop("legacy_order"),
        "m5_rehearsal.quarantine": quarantine_rows,
        "m5_rehearsal.import_audit": audit_rows,
    }
    tables.update(ingest)

    script = build_script(tables, forest_id,
                          pre_check=_empty_check_sql(),
                          post_check=_integrity_check_sql())

    # 4. Re-verify the guard + container immediately before the write.
    guard.verify_before_write()

    # 5. The ONE transaction. On failure: nothing is written anywhere (files come after).
    guard.psql(script.encode("utf-8"))

    # 6. AFTER COMMIT only: fresh-only run-private outputs.
    manifest = build_manifest(legacy, forest_id, run_dir)
    write_new_private(os.path.join(run_dir, "import.sql"), script)
    quarantine_path = write_manifest(manifest, run_dir)

    report = {
        "version": 2,
        "run_slug": guard.run_slug,
        "forest_id": forest_id,
        "database": guard.database,
        "source_sha256": sha,
        "counts": {
            "ingest_events": len(ingest["ingest_events"]),
            "ingest_nodes": len(ingest["ingest_nodes"]),
            "ingest_managed": len(ingest["ingest_managed"]),
            "legacy_order": len(tables["m5_rehearsal.legacy_order"]),
            "conversations": len(bridge.conversations),
            "nodes": len(bridge.nodes),
            "node_events": len(bridge.node_events),
            "node_flat": len(flat),
            "quarantine_rows": len(quarantine_rows),
            "quarantined_in_flight": manifest["counts"]["in_flight"],
        },
        # Post-import read-only digests (replay-equality surface for worker C).
        "digests": digest_stage(guard),
    }
    write_report(report, report_out)
    return report


def digest_stage(guard: Guard) -> dict:
    """Read-only post-import digests: row_to_json-based per-table ordered scans. The json
    rendering distinguishes NULL (json null) from empty string (json \"\") and escapes
    control characters, so each row is one deterministic line."""
    digests = {}
    for table, order in DIGEST_TABLES:
        rows = guard.psql_query(
            "SELECT row_to_json(t)::text FROM {} t ORDER BY {}".format(table, order))
        h = hashlib.sha256()
        count = 0
        for row in rows:
            h.update((row[0] + "\n").encode("utf-8"))
            count += 1
        digests[table] = {"count": count, "sha256": h.hexdigest()}
    return digests


def assert_equality(report_a: dict, report_b: dict) -> None:
    """Replay equality: identical per-table digests. forest_id is compared when BOTH
    reports carry it (the `import` report does; the standalone `digest` report need not).
    Same snapshot is required and checked separately by the caller via source_sha256."""
    fa, fb = report_a.get("forest_id"), report_b.get("forest_id")
    if fa is not None and fb is not None and fa != fb:
        raise ImporterError("equality-mismatch", "forest ids differ between runs")
    da, db_ = report_a["digests"], report_b["digests"]
    if set(da) != set(db_):
        raise ImporterError("equality-mismatch", "digest table sets differ")
    for table in sorted(da):
        if da[table] != db_[table]:
            raise ImporterError("equality-mismatch",
                                "digest mismatch for table {} ({} vs {})".format(
                                    table, da[table]["sha256"][:12], db_[table]["sha256"][:12]))


def write_report(report: dict, path: str) -> None:
    write_new_private(path, json.dumps(report, sort_keys=True, indent=1) + "\n")
