"""SQL script emission: one atomic script per import, rows via COPY ... FROM STDIN (CSV).

Safety rules:
  * the script is a single explicit transaction: BEGIN; DDL; LOCK TABLE; empty-check;
    COPY blocks; integrity-check; COMMIT; (ON_ERROR_STOP=1 aborts on the first error; a
    failure rolls everything back — the stage is never partially written and there are
    NO file side effects on error: every run-dir file is written only AFTER COMMIT);
  * every CSV field value is VALIDATED first: control characters (C0 incl. newline/CR/NUL,
    and DEL) are REFUSED (closed `csv-field-invalid`) — no field can ever carry a line
    break, so the `\.` COPY terminator and the psql line protocol cannot be injected.
    Every non-NULL value is ALWAYS quoted, so the CSV delimiter (comma) inside a quoted
    field is unambiguous to the COPY parser (JSON payloads legitimately contain commas;
    refusing them would make the canonical payload unrepresentable — quoting is the
    protocol-safe mechanism and the control-character ban removes the line-protocol risk);
  * the COPY statement line carries its terminating semicolon (`COPY ... FROM STDIN
    WITH (FORMAT csv);`) — the standard server-side COPY form psql expects before the
    data follows and `\.` terminates;
  * NULL is an empty UNQUOTED field; Python bools normalize to true/false literals;
  * no emitted table is single-column, so a data row can never equal the `\.` terminator
    (every row contains at least one comma; quoted fields start with a quote);
  * the script is held in memory and piped to psql via `docker exec -i` stdin — never a
    container-visible host path; the run-private audit copy is written ONLY after a
    successful commit, with O_EXCL (never overwrite, never follow a symlink).
"""

import os

from errors import ImporterError

MAX_SCRIPT_BYTES = 256 * 1024 * 1024  # bounded emission cap (fail closed, never truncate)

# (table, columns) in FIXED emission order; deterministic row order is the caller's job.
INGEST_TABLES = [
    ("ingest_meta", ["forest_id", "source_revision"]),
    ("ingest_events", ["forest_id", "event_id", "node_id", "source_time", "kind", "payload"]),
    ("ingest_nodes", ["forest_id", "node_id", "parent_id", "record"]),
    ("ingest_managed", ["forest_id", "conversation_id", "action", "changed", "event_id"]),
    ("forests", ["forest_id", "head"]),
    ("workspaces", ["forest_id", "workspace_id"]),
    ("membership_grants", ["forest_id", "actor_id", "workspace_id", "permission"]),
    ("conversations", ["conversation_id", "forest_id", "workspace_id", "status",
                       "archived", "hidden", "owner_id", "claim_rev"]),
    ("nodes", ["node_id", "forest_id", "workspace_id", "conversation_id", "kind",
               "parent_id", "status", "archived", "hidden", "birth", "severity"]),
    ("node_events", ["node_id", "source_time", "kind", "data", "ingest_event_id"]),
    ("node_flat", ["forest_id", "node_id", "root_id", "root_sort_key", "workspace_id",
                   "conversation_id", "kind", "parent_id", "depth", "sibling_rank", "path",
                   "path_ids", "hidden", "chain_hidden", "birth", "severity", "status",
                   "archived", "vdc", "latest_activity"]),
    ("m5_rehearsal.legacy_order", ["forest_id", "event_id", "legacy_rowid"]),
    ("m5_rehearsal.quarantine", ["forest_id", "event_id", "node_id", "conversation_id",
                                 "run", "status", "revision", "created", "next_check",
                                 "warning_count", "dispatch"]),
    ("m5_rehearsal.import_audit", ["forest_id", "backup_sha256", "source_events",
                                   "source_nodes", "source_managed"]),
]

# Tables locked ACCESS EXCLUSIVE inside the import transaction (the empty-stage checks run
# in the SAME transaction, so no concurrent writer can slip a row in between check and write).
LOCK_TABLES = [
    "forests", "workspaces", "membership_grants", "conversations", "nodes", "node_events",
    "node_flat", "node_graves", "ingest_events", "ingest_nodes", "ingest_managed",
    "ingest_meta", "receipts", "audit", "journal", "creations", "creation_refusals",
    "managed_state", "manage_jobs", "manage_receipts", "manage_receipt_results",
    "explanation_jobs", "explanation_report_items", "explanation_refusals", "events",
    "m5_rehearsal.legacy_order", "m5_rehearsal.quarantine", "m5_rehearsal.import_audit",
]

# Static DDL for the SEPARATE m5_rehearsal audit schema — created atomically by the import
# itself (fresh-only: the in-transaction empty check refuses any occupied target). This is
# deliberately NOT a public migration (V1..V9 stay untouched; no shared-infrastructure
# change). Deterministic content only: no wall-clock, no run identity (replay equality).
M5_REHEARSAL_DDL = [
    "CREATE SCHEMA IF NOT EXISTS m5_rehearsal;",
    """CREATE TABLE IF NOT EXISTS m5_rehearsal.legacy_order (
    forest_id    TEXT NOT NULL,
    event_id     TEXT NOT NULL,
    legacy_rowid BIGINT NOT NULL,
    PRIMARY KEY (forest_id, event_id));""",
    """CREATE TABLE IF NOT EXISTS m5_rehearsal.quarantine (
    forest_id       TEXT NOT NULL,
    event_id        TEXT NOT NULL,
    node_id         TEXT NOT NULL,
    conversation_id TEXT NOT NULL,
    run             TEXT NOT NULL,
    status          TEXT NOT NULL,
    revision        BIGINT NOT NULL,
    created         DOUBLE PRECISION NOT NULL,
    next_check      DOUBLE PRECISION NOT NULL,
    warning_count   INTEGER NOT NULL,
    dispatch        TEXT NOT NULL,
    PRIMARY KEY (forest_id, event_id),
    CONSTRAINT m5_rehearsal_quarantine_dispatch
      CHECK (dispatch IN ('forbidden', 'terminal-cached')));""",
    """CREATE TABLE IF NOT EXISTS m5_rehearsal.import_audit (
    forest_id     TEXT NOT NULL PRIMARY KEY,
    backup_sha256 TEXT NOT NULL,
    source_events BIGINT NOT NULL,
    source_nodes  BIGINT NOT NULL,
    source_managed BIGINT NOT NULL);""",
]

# Every DDL statement above ends with its own semicolon: build_script joins statements
# with newlines, and psql requires the ';' terminator (ON_ERROR_STOP aborts otherwise).


def _reject_control(text: str) -> str:
    """REFUSE any control character (C0 incl. \\n \\r \\t NUL, and DEL) in a CSV field.
    Closed code only — the offending value is never echoed."""
    for ch in text:
        code = ord(ch)
        if code < 0x20 or code == 0x7F:
            raise ImporterError("csv-field-invalid", "control character in CSV field value")
    return text


def _csv_field(value) -> str:
    """One CSV field. NULL (None) is an EMPTY UNQUOTED field (COPY csv null semantics);
    every other value is control-checked and ALWAYS quoted (safe against the delimiter,
    embedded quotes and the '\\.' terminator; PostgreSQL parses quoted numerics/booleans
    fine). Python bools normalize to lowercase true/false (PostgreSQL literals)."""
    if value is None:
        return ""
    if isinstance(value, bool):
        value = "true" if value else "false"
    text = value if isinstance(value, str) else str(value)
    _reject_control(text)
    return '"' + text.replace('"', '""') + '"'


def _csv_line(values) -> str:
    return ",".join(_csv_field(v) for v in values)


def csv_block(table: str, columns: list, rows: list) -> str:
    col_sql = ", ".join(columns)
    out = ["COPY {} ({}) FROM STDIN WITH (FORMAT csv);".format(table, col_sql)]
    for row in rows:
        out.append(_csv_line(row))
    out.append("\\.")
    return "\n".join(out) + "\n"


def build_script(tables: dict, forest_id: str, pre_check: str = None,
                 post_check: str = None) -> str:
    """tables: {table_name: rows}. Emits ONE atomic script. Fixed order inside the
    transaction (DDL -> locks -> empty checks -> COPY -> integrity checks) so the
    V5/V6/V7 triggers and checks always see a consistent state; row order per table is
    the caller's deterministic order. pre_check/post_check are STATIC closed-message SQL
    blocks supplied by the caller (no data interpolation)."""
    if not forest_id or not isinstance(forest_id, str):
        raise ImporterError("transform-error", "empty forest id")
    parts = ["-- darkforest M5 legacy rehearsal import (generated; synthetic only)",
             "BEGIN;"]
    parts.extend(M5_REHEARSAL_DDL)
    parts.append("LOCK TABLE {} IN ACCESS EXCLUSIVE MODE;".format(", ".join(LOCK_TABLES)))
    if pre_check:
        parts.append(pre_check)
    for table, columns in INGEST_TABLES:
        rows = tables.get(table, [])
        parts.append(csv_block(table, columns, rows))
    if post_check:
        parts.append(post_check)
    parts.append("COMMIT;")
    script = "\n".join(parts)
    if len(script.encode("utf-8")) > MAX_SCRIPT_BYTES:
        raise ImporterError("row-limit-exceeded", "emitted script exceeds the bounded cap")
    return script


def write_new_private(path: str, content: str) -> None:
    """Write a run-private file FRESH-ONLY: refuses symlinks and any pre-existing path
    (O_EXCL — never overwrite evidence; mode 0600)."""
    if os.path.islink(path):
        raise ImporterError("output-exists", "output path is a symlink; refusing")
    if os.path.exists(path):
        raise ImporterError("output-exists", "output path already exists; refusing to overwrite")
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    except FileExistsError:
        raise ImporterError("output-exists", "output path already exists; refusing to overwrite") from None
    except OSError:
        raise ImporterError("report-write-failed", "output file not writable") from None
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(content)
    except OSError:
        raise ImporterError("report-write-failed", "output file not writable") from None
