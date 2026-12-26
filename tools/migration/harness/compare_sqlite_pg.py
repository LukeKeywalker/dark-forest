"""M5-H independent comparison: actual PostgreSQL rows vs the SQLite backup.

Usage (repo root; stdlib only; read-only on BOTH sides):

    env -i PATH=/usr/bin:/bin python3 -B tools/migration/harness/compare_sqlite_pg.py \
        --backup RUN_DIR/legacy/backup.sqlite \
        --container-id <cid> --database darkforest --out OUT_JSON

This is worker H's INDEPENDENT old/new comparison (rewrite §7 rehearsal;
e2e.md migration section). It does NOT reuse the B importer's transform code
and does NOT read oracle.json: it re-derives every expectation from the
raw SQLite backup (read-only) and the actual imported PostgreSQL rows
(guarded read-only psql over the run-owned container), and compares them.
Worker C's shadow phase owns the real-runtime (Scala deserialization +
projection) old/new comparison; this collector owns the SQL-rows-vs-SQLite
surface and proves the stage was migrated 1:1 from the committed backup.

Pinned comparison surface (all bounded; synthetic fixture pins):
  c01 arrival order   m5_rehearsal.legacy_order == events.rowid order (34)
  c02 events          34 ingest_events rows: node/kind/source_time (full
                      precision Double) and payload data semantically equal
                      to events.data (ProducerJson encoding boundary rules)
  c03 source refs     the 3 event_sources rows surface as payload.source_ref
                      (canvas/call branch rules); no other event carries one
  c04 transcript      the 1 transcript_failures row surfaces as payload
                      .transcript (findings rendered, is_command as flag
                      string); no other event carries one
  c05 nodes           18 ingest_nodes rows: born + EVERY winning field clock
                      ([t, event_id, value] vs {clock,t,value} with the
                      {kind,value} encoding) + denormalized parent_id
  c06 managed         3 ingest_managed rows: beta archive (native event),
                      gamma delete tombstone (terminal, event_id NULL),
                      delta local tie-win active (event_id NULL)
  c07 quarantine      the 1 explanations row (pending, revision 2 queued
                      retry) with full provenance (run uuid, created,
                      next_check, warning_count) and dispatch 'forbidden'
  c08 counts/head     forests 1 row head 0 (NEW watermark), journal EMPTY,
                      conversations 5, nodes 18, node_events 34, ingest_meta
                      source_revision 2, workspaces 2, membership_grants 12,
                      legacy_order 34, import_audit 1 row with the ACTUAL
                      backup sha256 and 34/18/3 source counts
  c09 no effects      receipts/audit/journal/creations/managed_state/
                      manage_*/explanation_*/node_graves/V1-events ALL zero
                      (no fabricated claims, receipts or journal)
  c10 visibility      beta+gamma archived+hidden; alpha/delta/epsilon
                      visible; every conversation owner_id NULL, claim_rev 0

Encoding-boundary equality rules (documented; ProducerJson contract):
  * integral doubles render as integer form in the canonical payload
    (1767225150.0 == 1767225150 via float equality; non-finite refused);
  * flag values render as "true"/"false" strings;
  * text/node values render as JSON-quoted strings;
  * amount values render as canonical numbers;
  * transcript findings render as the bracketed pair string, is_command as a
    flag string.
Everything else is exact: strings, key sets, list lengths, ordering.

Output: sanitized JSON (closed check ids + bounded numbers only — never row
content, never event bodies, never environment values), fresh-only 0600.
Exit 0 when every comparison passes, 1 otherwise.
"""

import argparse
import json
import math
import os
import sqlite3
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pg import (  # noqa: E402
    NULL_SENTINEL, HarnessError, NO_EFFECT_TABLES, bind_owned_container, require_ok,
    sha256_file, psql_query, write_fresh_private,
)

CID_ALPHA = "00000000-0000-0000-0000-000000000065"
CID_BETA = "00000000-0000-0000-0000-000000000066"
CID_GAMMA = "00000000-0000-0000-0000-000000000067"
CID_DELTA = "00000000-0000-0000-0000-000000000068"
CID_EPSILON = "00000000-0000-0000-0000-000000000069"


# ------------------------------------------------------------------ semantic equality

def _is_num(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool)


def sem_eq(a, b):
    """Equality across the ProducerJson encoding boundary (rules above)."""
    if isinstance(a, bool) or isinstance(b, bool):
        if isinstance(a, bool) and isinstance(b, bool):
            return a == b
        if isinstance(a, bool):
            return isinstance(b, str) and b == ("true" if a else "false")
        return isinstance(a, str) and a == ("true" if b else "false")
    if _is_num(a) and _is_num(b):
        return math.isfinite(float(a)) and math.isfinite(float(b)) and float(a) == float(b)
    if isinstance(a, str) and isinstance(b, str):
        return a == b
    if isinstance(a, list) and isinstance(b, list):
        return len(a) == len(b) and all(sem_eq(x, y) for x, y in zip(a, b))
    if isinstance(a, dict) and isinstance(b, dict):
        return set(a) == set(b) and all(sem_eq(a[k], b[k]) for k in a)
    return False


def _f(x):
    """Strict finite float parse (PG text or SQLite REAL)."""
    v = float(x)
    require_ok(math.isfinite(v), "compare-nonfinite", "non-finite clock value refused")
    return v


def _esc(s):
    return json.dumps(s, ensure_ascii=False)


def expected_source_ref(stored):
    """The canonical source_ref the importer must have embedded (branch rules)."""
    if "conversation_id" in stored:
        keys = ("event_id", "input_event_id", "output_event_id", "call_key", "conversation_id")
        return {k: stored[k] for k in keys if k in stored}
    out = {"call_key": stored["call_key"], "scope": stored["scope"]}
    if "helper_key" in stored:
        out["helper_key"] = stored["helper_key"]
    return out


def expected_transcript(stored):
    """The canonical transcript the importer must have embedded. B renders the
    transcript via dumps_sorted_pairs with PRE-ENCODED values inserted RAW:
    findings becomes a real JSON array of [label, where] pairs (never a
    bracket-rendered STRING), is_command becomes a JSON boolean (the pre-encoded
    "true"/"false" string is unquoted on render — sem_eq bridges the boundary
    either way). Everything else is the parsed legacy structure."""
    return {
        "call_key": stored["call_key"],
        "findings": stored["findings"],
        "input": stored["input"],
        "is_command": "true" if stored["is_command"] else "false",
        "output": stored["output"],
        "tool": stored["tool"],
    }


def decode_clock_value(kind, encoded):
    """Decode an ALREADY-RECORD-PARSED {kind,value} clock value to a comparable
    Python value. `encoded` is post-json.loads-of-the-record (a decoded Python
    value), NOT a wire-encoded string: flag -> 'true'/'false' strings; node/text
    -> plain strings (the record WIRE renders them as quoted JSON strings, but
    the record parse already decoded them — re-decoding here would double-decode
    and crash on plain words); amount -> numbers (or numeric strings)."""
    if kind == "flag":
        # B renders flag values PRE-ENCODED and inserted RAW: the wire carries a
        # JSON boolean (true/false), so after the record parse `encoded` is a
        # Python bool; the "true"/"false" string form is still accepted (sem_eq
        # bridges the boundary) for robustness.
        if isinstance(encoded, bool):
            return encoded
        require_ok(encoded in ("true", "false"), "compare-clock-kind", "bad flag encoding")
        return encoded == "true"
    if kind in ("node", "text"):
        require_ok(isinstance(encoded, str), "compare-clock-kind",
                   "text/node value is not a string after record decode")
        return encoded
    if kind == "amount":
        if isinstance(encoded, bool):
            raise HarnessError("compare-clock-kind", "amount is boolean")
        if isinstance(encoded, (int, float)):
            return float(encoded)
        require_ok(isinstance(encoded, str), "compare-clock-kind", "amount encoding not numeric")
        try:
            return float(encoded)
        except ValueError:
            raise HarnessError("compare-clock-kind", "amount encoding not numeric") from None
    raise HarnessError("compare-clock-kind", "unknown value kind")


# ------------------------------------------------------------------ SQLite side

def load_sqlite(backup):
    if os.path.islink(backup) or not os.path.isfile(backup):
        raise HarnessError("compare-source-invalid", "backup missing or not a regular file")
    db = sqlite3.connect("file:%s?mode=ro" % backup, uri=True)
    try:
        require_ok(db.execute("PRAGMA integrity_check").fetchone()[0] == "ok",
                   "compare-source-integrity", "backup integrity_check failed")
        events = [
            {"rowid": r[0], "id": r[1], "node": r[2], "t": r[3], "kind": r[4], "data": r[5]}
            for r in db.execute("SELECT rowid, id, node, t, kind, data FROM events ORDER BY rowid")
        ]
        nodes = [{"node": r[0], "born": r[1], "fields": json.loads(r[2])}
                 for r in db.execute("SELECT node, born, fields FROM nodes")]
        managed = [(r[0], r[1], r[2], r[3])
                   for r in db.execute("SELECT conversation, action, changed, event_id FROM managed")]
        sources = {r[0]: json.loads(r[1])
                   for r in db.execute("SELECT event, ref FROM event_sources")}
        transcripts = {r[0]: json.loads(r[1])
                       for r in db.execute("SELECT event, evidence FROM transcript_failures")}
        explanations = [
            {"event": r[0], "node": r[1], "conversation": r[2], "run": r[3], "status": r[4],
             "revision": r[5], "created": r[6], "next_check": r[7], "warning_count": r[8]}
            for r in db.execute(
                "SELECT event, node, conversation, run, status, revision, created,"
                " next_check, warning_count FROM explanations")
        ]
        src_rev = db.execute("SELECT version FROM source_revision WHERE id=1").fetchone()[0]
    finally:
        db.close()
    return {
        "events": events, "nodes": nodes, "managed": managed, "sources": sources,
        "transcripts": transcripts, "explanations": explanations, "src_rev": src_rev,
    }


# ------------------------------------------------------------------ comparison

def main(argv=None):
    parser = argparse.ArgumentParser(prog="compare-sqlite-pg")
    parser.add_argument("--backup", required=True)
    parser.add_argument("--container-id", required=True)
    parser.add_argument("--run-id", required=True,
                        help="the guard-recorded run id (ownership proof via labels)")
    parser.add_argument("--verification-dir", required=True,
                        help="target/verification (pg.run tracking cross-check)")
    parser.add_argument("--database", default="darkforest")
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    require_ok(args.database in ("darkforest", "m5_shadow"),
               "compare-database-invalid", "database must be darkforest or m5_shadow")
    checks = []
    summary = None

    def ok(check_id, passed, measured=""):
        checks.append({"id": check_id, "ok": bool(passed), "measured": measured})

    def pg(sql):
        return psql_query(args.container_id, args.database, sql)

    try:
        bind_owned_container(args.container_id, args.run_id, args.verification_dir)
        db = args.database
        sq = load_sqlite(args.backup)
        backup_sha = sha256_file(args.backup)

        # c01 — arrival order (SQLite rowid == committed reducer INSERT order).
        pg_order = [(r[0], int(r[1])) for r in pg(
            "SELECT event_id, legacy_rowid FROM m5_rehearsal.legacy_order"
            " ORDER BY legacy_rowid")]
        sq_order = [(e["id"], e["rowid"]) for e in sq["events"]]
        ok("c01-arrival-order", pg_order == sq_order and len(sq_order) == 34,
           "rows=%d" % len(sq_order))

        # ingest_events read ONCE (c02/c03/c04 share the bounded result).
        event_rows = pg("SELECT event_id, node_id, source_time, kind, payload"
                        " FROM ingest_events ORDER BY event_id")
        pg_events = {r[0]: r for r in event_rows}

        # c02 — ingest_events vs events (node/kind/source_time/data).
        c02 = len(pg_events) == 34 and len(sq["events"]) == 34
        detail02 = "pg=%d sqlite=%d" % (len(pg_events), len(sq["events"]))
        for e in sq["events"]:
            row = pg_events.get(e["id"])
            if row is None:
                c02 = False
                continue
            _, node_id, source_time, kind, payload_json = row
            payload = json.loads(payload_json)
            if node_id != e["node"] or kind != e["kind"]:
                c02 = False
                continue
            if _f(source_time) != _f(e["t"]):
                c02 = False
                continue
            if payload.get("id") != e["id"] or payload.get("node") != e["node"] \
                    or payload.get("kind") != e["kind"] or _f(payload.get("t")) != _f(e["t"]):
                c02 = False
                continue
            if not sem_eq(payload.get("data"), json.loads(e["data"])):
                c02 = False
        ok("c02-events", c02, detail02)

        # c03 — source refs (3 event_sources rows; others carry none).
        pg_src = {}
        pg_tr = {}
        for event_id, row in pg_events.items():
            payload = json.loads(row[4])
            if "source_ref" in payload:
                pg_src[event_id] = payload["source_ref"]
            if "transcript" in payload:
                pg_tr[event_id] = payload["transcript"]
        c03 = set(pg_src) == set(sq["sources"]) and len(pg_src) == 3
        for event_id, stored in sq["sources"].items():
            got = pg_src.get(event_id)
            if got is None or not sem_eq(got, expected_source_ref(stored)):
                c03 = False
        ok("c03-source-refs", c03, "refs=%d" % len(pg_src))

        # c04 — transcript (1 transcript_failures row; others carry none).
        c04 = set(pg_tr) == set(sq["transcripts"]) and len(pg_tr) == 1
        for event_id, stored in sq["transcripts"].items():
            got = pg_tr.get(event_id)
            if got is None or not sem_eq(got, expected_transcript(stored)):
                c04 = False
        ok("c04-transcript", c04, "transcripts=%d" % len(pg_tr))

        # c05 — nodes: born + EVERY winning clock + denormalized parent_id.
        pg_nodes = {r[0]: r for r in pg(
            "SELECT node_id, COALESCE(parent_id, '%s'), record"
            " FROM ingest_nodes ORDER BY node_id" % NULL_SENTINEL)}
        c05 = len(pg_nodes) == 18 and len(sq["nodes"]) == 18
        detail05 = "pg=%d sqlite=%d" % (len(pg_nodes), len(sq["nodes"]))
        for n in sq["nodes"]:
            row = pg_nodes.get(n["node"])
            if row is None:
                c05 = False
                continue
            _, parent_id, record_json = row
            record = json.loads(record_json)
            if _f(record.get("born")) != _f(n["born"]):
                c05 = False
                continue
            rec_fields = record.get("fields", {})
            if set(rec_fields) != set(n["fields"]):
                c05 = False
                continue
            clocks_ok = True
            for key, clock in n["fields"].items():
                # legacy clock: [t, event_id, value]; record: {clock,t,value:{kind,value}}
                rc = rec_fields[key]
                if rc.get("clock") != clock[1] or _f(rc.get("t")) != _f(clock[0]):
                    clocks_ok = False
                    break
                try:
                    decoded = decode_clock_value(rc.get("value", {}).get("kind"),
                                                 rc.get("value", {}).get("value"))
                except HarnessError:
                    clocks_ok = False
                    break
                legacy_val = clock[2]
                if _is_num(legacy_val) and _is_num(decoded):
                    if _f(legacy_val) != _f(decoded):
                        clocks_ok = False
                        break
                elif not sem_eq(legacy_val, decoded):
                    clocks_ok = False
                    break
            if not clocks_ok:
                c05 = False
                continue
            expected_parent = NULL_SENTINEL
            if "parent" in n["fields"]:
                expected_parent = n["fields"]["parent"][2]
            if parent_id != expected_parent:
                c05 = False
        ok("c05-nodes-clocks", c05, detail05)

        # c06 — managed: archive / terminal delete tombstone / local tie-win.
        pg_managed = sorted(
            (r[0], r[1], _f(r[2]), r[3]) for r in pg(
                "SELECT conversation_id, action, changed,"
                " COALESCE(event_id, '%s') FROM ingest_managed" % NULL_SENTINEL))
        sq_managed = sorted(
            (c, a, _f(ch), ev if ev is not None else NULL_SENTINEL)
            for (c, a, ch, ev) in sq["managed"])
        actions = sorted(m[1] for m in pg_managed)
        c06 = pg_managed == sq_managed and len(pg_managed) == 3 \
            and actions == ["active", "archive", "delete"]
        # local precedence/deletion pins: delete tombstone + local active carry
        # NULL event_id; the native archive carries its event id.
        for _, action, _, ev in pg_managed:
            if action in ("delete", "active") and ev != NULL_SENTINEL:
                c06 = False
            if action == "archive" and ev == NULL_SENTINEL:
                c06 = False
        ok("c06-managed", c06, "rows=%d" % len(pg_managed))

        # c07 — quarantine provenance (pending queued retry, dispatch forbidden).
        pg_q = pg("SELECT event_id, node_id, conversation_id, run, status, revision,"
                  " created, next_check, warning_count, dispatch FROM m5_rehearsal.quarantine")
        c07 = len(pg_q) == 1 and len(sq["explanations"]) == 1
        if c07:
            r = pg_q[0]
            exp = sq["explanations"][0]
            c07 = (r[0] == exp["event"] and r[1] == exp["node"]
                   and r[2] == exp["conversation"] and r[3] == exp["run"]
                   and r[4] == "pending" and int(r[5]) == exp["revision"] == 2
                   and _f(r[6]) == _f(exp["created"]) and _f(r[7]) == _f(exp["next_check"])
                   and int(r[8]) == exp["warning_count"] and r[9] == "forbidden")
        ok("c07-quarantine", c07, "rows=%d" % len(pg_q))

        # c08 — counts, NEW head (0) + EMPTY journal, audit sha pin.
        head_rows = pg("SELECT forest_id, head FROM forests")
        counts = {
            "forests": len(head_rows),
            "head": int(head_rows[0][1]) if len(head_rows) == 1 else -1,
            "journal": int(pg("SELECT count(*) FROM journal")[0][0]),
            "conversations": int(pg("SELECT count(*) FROM conversations")[0][0]),
            "nodes": int(pg("SELECT count(*) FROM nodes")[0][0]),
            "node_events": int(pg("SELECT count(*) FROM node_events")[0][0]),
            "source_revision": int(pg("SELECT source_revision FROM ingest_meta")[0][0]),
            "workspaces": int(pg("SELECT count(*) FROM workspaces")[0][0]),
            "grants": int(pg("SELECT count(*) FROM membership_grants")[0][0]),
            "legacy_order": int(pg("SELECT count(*) FROM m5_rehearsal.legacy_order")[0][0]),
        }
        audit = pg("SELECT backup_sha256, source_events, source_nodes, source_managed"
                   " FROM m5_rehearsal.import_audit")
        c08 = (counts["forests"] == 1 and head_rows[0][0] == "main" and counts["head"] == 0
               and counts["journal"] == 0 and counts["conversations"] == 5
               and counts["nodes"] == 18 and counts["node_events"] == 34
               and counts["source_revision"] == sq["src_rev"] == 2
               and counts["workspaces"] == 2 and counts["grants"] == 12
               and counts["legacy_order"] == 34
               and len(audit) == 1 and audit[0][0] == backup_sha
               and int(audit[0][1]) == 34 and int(audit[0][2]) == 18
               and int(audit[0][3]) == 3)
        ok("c08-counts-head", c08, json.dumps(counts, sort_keys=True))

        # c09 — no fabricated effects anywhere.
        zero = {t: int(pg("SELECT count(*) FROM %s" % t)[0][0]) for t in NO_EFFECT_TABLES}
        ok("c09-no-fabricated-effects", all(v == 0 for v in zero.values()),
           "nonzero=%d" % sum(1 for v in zero.values() if v != 0))

        # c10 — nearest-Canvas visibility + auth untouched.
        conv_rows = pg(
            "SELECT conversation_id, archived, hidden, COALESCE(owner_id, '%s'), claim_rev"
            " FROM conversations ORDER BY conversation_id" % NULL_SENTINEL)
        by_conv = {r[0]: r for r in conv_rows}
        c10 = len(conv_rows) == 5
        for conv in (CID_ALPHA, CID_DELTA, CID_EPSILON):
            r = by_conv.get("canvas:" + conv)
            if r is None or r[1] != "f" or r[2] != "f":
                c10 = False
        for conv in (CID_BETA, CID_GAMMA):
            r = by_conv.get("canvas:" + conv)
            if r is None or r[1] != "t" or r[2] != "t":
                c10 = False
        for r in conv_rows:
            if r[3] != NULL_SENTINEL or int(r[4]) != 0:
                c10 = False
        ok("c10-visibility-claims", c10, "rows=%d" % len(conv_rows))

        summary = {
            "schema_version": 1,
            "ok": all(c["ok"] for c in checks),
            "database": db,
            "checks": checks,
            "measurements": {
                "events_compared": len(sq["events"]),
                "nodes_compared": len(sq["nodes"]),
                "managed_compared": len(sq["managed"]),
                "source_refs": len(sq["sources"]),
                "transcripts": len(sq["transcripts"]),
                "quarantine_rows": len(sq["explanations"]),
                "backup_sha256": backup_sha,
            },
        }
        write_fresh_private(args.out, json.dumps(summary, indent=2, sort_keys=True) + "\n")
    except HarnessError as exc:
        print("compare-sqlite-pg FAILED [%s]: %s" % (exc.code, exc.detail), file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError, IndexError, TypeError, sqlite3.Error) as exc:
        print("compare-sqlite-pg FAILED [harness-%s]" % type(exc).__name__, file=sys.stderr)
        return 1
    print("compare-sqlite-pg: ok=%s checks=%d (database=%s)"
          % (summary["ok"], len(summary["checks"]), db))
    return 0 if summary["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
