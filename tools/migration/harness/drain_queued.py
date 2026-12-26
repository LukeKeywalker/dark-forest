"""M5-H pre-write rollback rehearsal: restore the disposable backup, drain queued
input through the REAL Python legacy reducer TWICE in an isolated synthetic env.

Usage (repo root; stdlib only; runs under `env -i PATH=/usr/bin:/bin`):

    env -i PATH=/usr/bin:/bin python3 -B tools/migration/harness/drain_queued.py \
        --backup RUN_DIR/legacy/backup.sqlite \
        --queued RUN_DIR/legacy/queued.json \
        --work  RUN_DIR/rollback-drain \
        --out   RUN_DIR/drain-summary.json

This simulates the rewrite §7 pre-write rollback path ("Before new writes,
rollback can restore the old route and drain queued input") on a DISPOSABLE
copy of the synthetic backup — never on the evidence backup, never on any live
database, never against any network/Canvas/legacy service:

  1. copy backup.sqlite -> WORK/dashboard.sqlite (fresh dir only);
  2. PRAGMA integrity_check on the restored copy must be ok;
  3. isolate the legacy settings (DARKFOREST_STATE_DIR/DB/KEY_FILE pinned
     inside WORK; service env removed) BEFORE importing darkforest;
  4. drain queued.json (the valid producer-event array from legacy.md §4.5)
     through darkforest.web.ingestion.ingest — DRAIN 1;
  5. drain the SAME array again — DRAIN 2;
  6. prove: exactly ONE fresh event (queued-fresh-1) committed exactly once
     across both drains; the committed duplicates (dup-1 exact replay, en-1
     plain replay) are suppressed (rows byte-identical to the backup, no
     source_revision bump); max rowid stays 35; integrity ok throughout.

The legacy reducer is the REAL one (darkforest/web/ingestion.py); this harness
never edits it. Output: sanitized JSON (bounded numbers/flags only — no event
bodies), fresh-only 0600. Exit 0 on a clean proof, 1 otherwise.
"""

import argparse
import json
import os
import shutil
import sqlite3
import sys
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pg import HarnessError, require_ok, write_fresh_private  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[3]
FRESH_ID = "queued-fresh-1"
DUPE_IDS = ("dup-1", "en-1")


def _rows(db, event_id):
    return db.execute(
        "SELECT id, node, t, kind, data FROM events WHERE id=?", (event_id,)).fetchone()


def _counts(db):
    n = db.execute("SELECT count(*) FROM events").fetchone()[0]
    mx = db.execute("SELECT max(rowid) FROM events").fetchone()[0]
    fresh = db.execute("SELECT count(*) FROM events WHERE id=?", (FRESH_ID,)).fetchone()[0]
    rev = db.execute("SELECT version FROM source_revision WHERE id=1").fetchone()[0]
    integrity = db.execute("PRAGMA integrity_check").fetchone()[0]
    return {"events": n, "max_rowid": mx, "fresh": fresh, "rev": rev, "integrity": integrity}


def main(argv=None):
    parser = argparse.ArgumentParser(prog="drain-queued")
    parser.add_argument("--backup", required=True)
    parser.add_argument("--queued", required=True)
    parser.add_argument("--work", required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    checks = []
    summary = None

    def ok(check_id, passed, measured=""):
        checks.append({"id": check_id, "ok": bool(passed), "measured": measured})

    try:
        for p in (args.backup, args.queued):
            if os.path.islink(p) or not os.path.isfile(p):
                raise HarnessError("drain-input-invalid", "input missing or not a regular file")
        work = args.work
        if os.path.exists(work) or os.path.islink(work):
            raise HarnessError("drain-work-exists", "work dir must be fresh (never overwrite)")
        os.makedirs(work, mode=0o700)
        os.chmod(work, 0o700)

        restored = os.path.join(work, "dashboard.sqlite")
        shutil.copyfile(args.backup, restored)
        os.chmod(restored, 0o600)

        # --- pre-drain state over the restored copy -----------------------------
        db = sqlite3.connect(restored)
        try:
            pre = _counts(db)
            ok("restore-integrity", pre["integrity"] == "ok", "integrity=%s" % pre["integrity"])
            ok("restore-events-34", pre["events"] == 34, "events=%d" % pre["events"])
            dupe_before = {i: _rows(db, i) for i in DUPE_IDS}
            ok("dupes-present-pre", all(dupe_before.values()), "present=%d" % sum(1 for v in dupe_before.values() if v))
        finally:
            db.close()

        with open(args.queued, "r", encoding="utf-8") as fh:
            queued = json.load(fh)
        require_ok(isinstance(queued, list) and len(queued) == 3
                   and [e.get("id") for e in queued] == [DUPE_IDS[0], DUPE_IDS[1], FRESH_ID],
                   "drain-queued-shape", "queued recipe shape unexpected")

        # --- isolate BEFORE importing darkforest (settings read env at import) ---
        os.environ["DARKFOREST_STATE_DIR"] = work
        os.environ["DARKFOREST_DB"] = restored
        os.environ["DARKFOREST_KEY_FILE"] = os.path.join(work, "ingest.key")
        os.environ["STALE_SECONDS"] = "60"
        os.environ["STALL_SECONDS"] = "300"
        for name in ("CANVAS_ORIGIN", "DARKFOREST_MANAGE_SOCKET", "DARKFOREST_ENABLE_PLANT",
                     "DARKFOREST_ENABLE_EXPLANATIONS", "DARKFOREST_HOST", "DARKFOREST_PORT",
                     "DARKFOREST_READ_CLIENTS", "DARKFOREST_PUBLIC_ORIGIN", "XDG_STATE_HOME"):
            os.environ.pop(name, None)
        root = str(REPO_ROOT)
        if root not in sys.path:
            sys.path.insert(0, root)
        from darkforest.web import ingestion  # real legacy reducer (read-only import)

        # --- DRAIN 1 ------------------------------------------------------------
        ingestion.ingest(queued)
        db = sqlite3.connect(restored)
        try:
            d1 = _counts(db)
            dupes_unchanged_1 = all(_rows(db, i) == dupe_before[i] for i in DUPE_IDS)
        finally:
            db.close()
        ok("drain1-integrity", d1["integrity"] == "ok", "integrity=%s" % d1["integrity"])
        ok("drain1-one-fresh", d1["events"] == 35 and d1["fresh"] == 1,
           "events=%d fresh=%d" % (d1["events"], d1["fresh"]))
        ok("drain1-dupes-suppressed", dupes_unchanged_1 and d1["rev"] == pre["rev"],
           "unchanged=%s rev=%d" % (dupes_unchanged_1, d1["rev"]))

        # --- DRAIN 2 (the same queued array delivered again) --------------------
        ingestion.ingest(queued)
        db = sqlite3.connect(restored)
        try:
            d2 = _counts(db)
            dupes_unchanged_2 = all(_rows(db, i) == dupe_before[i] for i in DUPE_IDS)
        finally:
            db.close()
        ok("drain2-integrity", d2["integrity"] == "ok", "integrity=%s" % d2["integrity"])
        ok("drain2-still-one-fresh", d2["events"] == 35 and d2["fresh"] == 1
           and d2["max_rowid"] == 35,
           "events=%d fresh=%d max_rowid=%d" % (d2["events"], d2["fresh"], d2["max_rowid"]))
        ok("drain2-dupes-suppressed", dupes_unchanged_2 and d2["rev"] == pre["rev"],
           "unchanged=%s rev=%d" % (dupes_unchanged_2, d2["rev"]))

        summary = {
            "schema_version": 1,
            "ok": all(c["ok"] for c in checks),
            "checks": checks,
            "measurements": {
                "events_before": pre["events"],
                "events_after_drain1": d1["events"],
                "events_after_drain2": d2["events"],
                "fresh_committed": d2["fresh"],
                "max_rowid_after": d2["max_rowid"],
                "source_revision_after": d2["rev"],
            },
        }
        write_fresh_private(args.out, json.dumps(summary, indent=2, sort_keys=True) + "\n")
    except HarnessError as exc:
        print("drain-queued FAILED [%s]: %s" % (exc.code, exc.detail), file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError, IndexError, sqlite3.Error) as exc:
        print("drain-queued FAILED [harness-%s]" % type(exc).__name__, file=sys.stderr)
        return 1
    print("drain-queued: ok=%s checks=%d (fresh=%d)"
          % (summary["ok"], len(summary["checks"]), summary["measurements"]["fresh_committed"]))
    return 0 if summary["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
