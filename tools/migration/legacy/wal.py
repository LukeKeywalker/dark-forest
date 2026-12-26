"""WAL-mode setup, the main-only committed-content proof and backup-API capture.

Connection pattern (discovered empirically in the M5-A2 slot): a connection
opened against a NOT-YET-EXISTING database file is not registered by SQLite as
an open connection, so the next writer's close is treated as "last connection"
and checkpoints everything into the main file. The fixture therefore runs the
legacy `setup()` FIRST (initializing the database and engaging WAL), and only
then opens the persistent guard connection with `wal_autocheckpoint=0`.
With the guard open, committed content (schema aside) lives only in the `-wal`
file at proof time:

* copying ONLY the main database file and opening it elsewhere sees the
  checkpointed schema but ZERO committed events (setup's own close folded the
  schema-only WAL back into main);
* the SQLite backup API taken THROUGH the still-open guard connection sees
  everything and produces a consistent, integrity-clean `backup.sqlite`;
* after the backup, the backup file's journal mode is normalized to `delete`
  (it inherits the WAL header otherwise), keeping the evidence directory free
  of stray -shm/-wal siblings and the contract exact.

Synthetic data only; no live database is ever opened by this module.
"""

import shutil
import sqlite3
from contextlib import closing

TABLES = ("events", "nodes", "managed", "event_sources", "transcript_failures",
          "explanations")


def open_writer(db_path):
    """Persistent guard connection; keeps committed content in the WAL file.

    Must be called AFTER the database file exists and is initialized (legacy
    `setup()`), otherwise SQLite does not register this connection as open and
    the next connection close checkpoints everything into the main file.
    """
    db = sqlite3.connect(db_path, timeout=20)
    db.execute("PRAGMA journal_mode=WAL")
    db.execute("PRAGMA wal_autocheckpoint=0")
    return db


def live_counts(db_path):
    """Committed counts through a second (reader) connection; sees the WAL."""
    with closing(sqlite3.connect(db_path, timeout=20)) as db:
        counts = {table: db.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
                  for table in TABLES}
        counts["source_revision_version"] = db.execute(
            "SELECT version FROM source_revision WHERE id=1").fetchone()[0]
        counts["max_event_rowid"] = db.execute(
            "SELECT COALESCE(MAX(rowid),0) FROM events").fetchone()[0]
        counts["journal_mode"] = db.execute("PRAGMA journal_mode").fetchone()[0]
    return counts


def main_only_proof(db_path, proof_path):
    """Byte-copy ONLY the main database file (no -wal/-shm) and read it fresh.

    A WAL-mode main file without its -wal sibling starts from an empty WAL, so
    committed-but-uncheckpointed events are invisible: the checkpointed schema
    may be present, but the events table holds zero rows. The copy is opened
    normally (read-write) in the proof directory; sqlite may create -shm/-wal
    next to the copy, which stays inside the evidence directory.
    """
    shutil.copyfile(db_path, proof_path)
    with closing(sqlite3.connect(proof_path, timeout=20)) as db:
        table_present = db.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='events'"
        ).fetchone() is not None
        rows = db.execute("SELECT COUNT(*) FROM events").fetchone()[0] if table_present else None
        integrity = db.execute("PRAGMA integrity_check").fetchone()[0]
    return {
        "main_only_events_table_present": table_present,
        "main_only_events_rows": rows,
        "main_only_integrity": integrity,
    }


def take_backup(writer, backup_path):
    """Consistent full backup through the SQLite backup API with the guard OPEN.

    The backup reads through the source connection, so it observes committed
    WAL content that a main-file-only read misses.
    """
    target = sqlite3.connect(backup_path)
    try:
        writer.backup(target)
        integrity = target.execute("PRAGMA integrity_check").fetchone()[0]
        counts = {table: target.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
                  for table in TABLES}
    finally:
        target.close()
    return {
        "backup_integrity": integrity,
        "backup_counts": counts,
        "writer_was_open": True,
    }


def normalize_backup_journal(backup_path):
    """Switch the backup file to journal mode 'delete'.

    The backup inherits the source WAL header; normalizing keeps the evidence
    directory free of stray -shm/-wal siblings when later readers open it and
    makes the documented contract (backup journal mode = delete) exact.
    """
    with closing(sqlite3.connect(backup_path, timeout=20)) as db:
        mode = db.execute("PRAGMA journal_mode=delete").fetchone()[0]
    return mode
