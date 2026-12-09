"""Event provenance and durable, on-demand explanation jobs in the Forest database."""

import json
import socket
import sqlite3
import time
from contextlib import closing
from uuid import uuid4

SCHEMA = """
CREATE TABLE IF NOT EXISTS source_revision(id INTEGER PRIMARY KEY, version INTEGER NOT NULL);
INSERT OR IGNORE INTO source_revision VALUES(1,0);
CREATE TABLE IF NOT EXISTS event_sources(
    event TEXT PRIMARY KEY, conversation TEXT, call_key TEXT, helper_key TEXT,
    scope TEXT NOT NULL, ref TEXT NOT NULL, t REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS canvas_call_source ON event_sources(conversation,call_key,t);
CREATE TABLE IF NOT EXISTS transcript_failures(event TEXT PRIMARY KEY, node TEXT NOT NULL, call_key TEXT NOT NULL, evidence TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS transcript_failure_call ON transcript_failures(call_key);
CREATE INDEX IF NOT EXISTS reporter_call_source ON event_sources(call_key) WHERE call_key IS NOT NULL;
CREATE TABLE IF NOT EXISTS explanations(
    event TEXT PRIMARY KEY, node TEXT NOT NULL, conversation TEXT NOT NULL, ref TEXT NOT NULL,
    run TEXT NOT NULL, status TEXT NOT NULL, report TEXT, warning_count INTEGER NOT NULL DEFAULT 0,
    created REAL NOT NULL, next_check REAL NOT NULL, revision INTEGER NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS explained_node ON explanations(node);
CREATE INDEX IF NOT EXISTS explanation_queue ON explanations(status,next_check);
"""


def owning_canvas(node, parent):
    seen = set()
    while node and not node.startswith("canvas:"):
        if node in seen:
            return None
        seen.add(node)
        node = parent(node)
    return node


def canvas_owner(db, node):
    def parent(key):
        row = db.execute(
            "SELECT json_extract(fields,'$.parent[2]') FROM nodes WHERE node=?", (key,)
        ).fetchone()
        return row[0] if row else None

    return owning_canvas(node, parent)


def record_transcript(db, event):
    data = event.get("transcript")
    if not data:
        return False
    return db.execute("""INSERT INTO transcript_failures VALUES(?,?,?,?)
                         ON CONFLICT(event) DO UPDATE SET evidence=excluded.evidence
                         WHERE node=excluded.node AND call_key=excluded.call_key
                           AND json_extract(evidence,'$.input')=''
                           AND json_extract(excluded.evidence,'$.input')!=''""",
                      (event["id"], event["node"], data["call_key"], json.dumps(data))).rowcount


def transcript_for(db, event, call, owner):
    # Some tools occur only inside the helper. Match an exact failed invocation in the same Canvas.
    rows = db.execute("SELECT event,node FROM transcript_failures WHERE event=? OR call_key=?", (event, call))
    matches = [eid for eid, node in rows if canvas_owner(db, node) == owner]
    if event in matches:
        return event
    return matches[0] if len(matches) == 1 else None


def record_source(db, event):
    ref = event.get("source_ref")
    if ref is None:
        return
    raw = json.dumps(ref, sort_keys=True)
    if not db.execute("INSERT OR IGNORE INTO event_sources VALUES(?,?,?,?,?,?,?)", (
        event["id"], ref.get("conversation_id"), ref.get("call_key"), ref.get("helper_key"),
        ref.get("scope", "event"), raw, event["t"],
    )).rowcount:
        if db.execute("SELECT ref FROM event_sources WHERE event=?", (event["id"],)).fetchone()[0] != raw:
            raise ValueError("conflicting source")
        return False
    return True


def resolve(db, event, owner):
    if not owner:
        return
    cid = owner[7:]
    row = db.execute("SELECT conversation,call_key,helper_key,scope,ref FROM event_sources WHERE event=?",
                     (event,)).fetchone()
    direct, call, helper, scope, raw = row or (None, None, None, None, None)
    transcript = transcript_for(db, event, None if scope == "helper" else call, owner)
    fallback = {"scope": "transcript", "conversation_id": cid, "event_id": transcript,
                "transcript_event": transcript} if transcript else None
    if not row:
        return fallback
    if direct:
        if direct != cid:
            return
    else:
        for key, label in ((call, scope), (helper, "helper")):
            if not key:
                continue
            match = db.execute("""SELECT ref FROM event_sources WHERE conversation=? AND call_key=?
                                  ORDER BY t DESC,event DESC LIMIT 1""", (cid, key)).fetchone()
            if match:
                if label == "helper" and fallback:
                    return fallback
                raw, scope = match[0], label
                break
        else:
            return fallback
    ref = json.loads(raw)
    ref.pop("call_key", None)
    if transcript:
        ref["transcript_event"] = transcript
    return {**ref, "scope": scope}


def linked_tool_name(db, event, owner):
    if not owner:
        return None
    matches = db.execute("""SELECT DISTINCT e.node,json_extract(e.data,'$.tool_label')
                            FROM event_sources selected
                            JOIN event_sources other ON other.call_key=selected.call_key
                            JOIN events e ON e.id=other.event
                            WHERE selected.event=? AND selected.scope!='helper' AND other.scope!='helper'
                              AND json_extract(e.data,'$.tool_label') IS NOT NULL""", (event,))
    names = {name for node, name in matches if canvas_owner(db, node) == owner}
    return next(iter(names)) if len(names) == 1 else None


def history_info(db, event, owner):
    ref = resolve(db, event, owner)
    if ref:
        job = db.execute("""SELECT status, warning_count, ref, conversation,
                                json_extract(report,'$.command_review.verdict')
                                FROM explanations WHERE event=?""", (event,)).fetchone()
        if job and job[3] != ref["conversation_id"]:
            return None
        return dict(id=event, source_ref=ref, status=job[0] if job else "available",
                    warning_count=job[1] if job else 0, command_risk=bool(job and job[4] == "potentially_malicious"))


def request_job(db, node, event, owner, start=False, retry=False):
    if not db.execute("SELECT 1 FROM events WHERE id=? AND node=?", (event, node)).fetchone():
        return None
    ref = resolve(db, event, owner)
    if not ref:
        return None
    prior = db.execute("SELECT conversation,ref FROM explanations WHERE event=?", (event,)).fetchone()
    if prior and prior[0] != ref["conversation_id"]:
        return None
    upgraded = bool(prior and ref.get("transcript_event") and
                    json.loads(prior[1]).get("transcript_event") != ref["transcript_event"])
    now = time.time()
    if start and upgraded:
        db.execute("""UPDATE explanations SET ref=?,run=?,status='pending',report=NULL,warning_count=0,
                      created=?,next_check=?,revision=revision+1 WHERE event=?""",
                   (json.dumps(ref), str(uuid4()), now, now, event))
    if start:
        db.execute("""INSERT OR IGNORE INTO explanations(event,node,conversation,ref,run,status,created,next_check)
                      VALUES(?,?,?,?,?,'pending',?,?)""",
                   (event, node, ref["conversation_id"], json.dumps(ref), str(uuid4()), now, now))
        # Refresh a previously cached explanation once when someone next opens it.
        db.execute("""UPDATE explanations SET status='pending',run=?,created=?,next_check=?,revision=revision+1
                      WHERE event=? AND status='ready' AND json_type(report,'$.command_review') IS NULL""",
                   (str(uuid4()), now, now, event))
        if retry:
            db.execute("""UPDATE explanations SET status='pending',run=?,created=?,next_check=?,revision=revision+1
                          WHERE event=? AND status='failed'""", (str(uuid4()), now, now, event))
    row = db.execute("SELECT status,report,run FROM explanations WHERE event=?", (event,)).fetchone()
    if not row:
        return {"status": "available"}
    result = {"status": row[0], "conversation_id": row[2]}
    if row[1]:
        result["report"] = json.loads(row[1])
        if row[0] == "ready" and (upgraded or "command_review" not in result["report"]):
            result["needs_review"] = True
    return result


def quote_request(db, node, event, owner):
    if not owner:
        return None
    row = db.execute("""SELECT ref, json_extract(report,'$.command_review.digest')
                        FROM explanations WHERE node=? AND event=? AND conversation=? AND status='ready'
                        AND json_extract(report,'$.command_review.format') IN ('shell','argv')""",
                     (node, event, owner[7:])).fetchone()
    if row and row[1]:
        return dict(action="command_quote", ref=json.loads(row[0]), digest=row[1])


def exchange(path, payload):
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
        client.settimeout(50)
        client.connect(path)
        client.sendall(json.dumps(payload).encode() + b"\n")
        with client.makefile("rb") as stream:
            # A quoted command can be longer than a model report. The host writes one JSON reply and closes.
            return json.load(stream)


def process_one(path, socket_path, visible_owner):
    with closing(sqlite3.connect(path, timeout=20)) as db:
        now = time.time()
        row = db.execute("""SELECT event,node,run,ref,created FROM explanations
                            WHERE status='pending' AND next_check<=? ORDER BY next_check LIMIT 1""", (now,)).fetchone()
        if not row:
            return False
        event, node, run, raw, created = row
        ref = json.loads(raw)
        if now - created > 600 or visible_owner(db, node) != "canvas:" + ref["conversation_id"]:
            result = {"status": "failed"}
        else:
            kind, data = db.execute("SELECT kind,data FROM events WHERE id=?", (event,)).fetchone()
            # Give the model the selected Forest signal (never the whole node record).
            fields = json.loads(data)
            step = {"kind": kind, **{k: fields[k] for k in ("activity","state","step","operation","phase") if k in fields}}
            try:
                request = dict(action="explain", run=run, ref=ref, step=step)
                if ref.get("transcript_event"):
                    evidence = db.execute("SELECT node,evidence FROM transcript_failures WHERE event=?",
                                          (ref["transcript_event"],)).fetchone()
                    if evidence and visible_owner(db, evidence[0]) == "canvas:" + ref["conversation_id"]:
                        request["transcript"] = json.loads(evidence[1])
                result = exchange(socket_path, request)
            except (OSError, ValueError):
                result = {"status": "pending"}
        status = result.get("status", "failed")
        report = result.get("report") if status == "ready" else None
        if status not in {"pending", "ready", "failed"} or (status == "ready" and not isinstance(report, dict)):
            status, report = "failed", None
        with db:
            db.execute("""UPDATE explanations SET status=?,report=COALESCE(?,report),warning_count=COALESCE(?,warning_count),next_check=?,
                          revision=revision+? WHERE event=? AND run=?""",
                       (status, json.dumps(report) if report else None, len(report["warnings"]) if report else None,
                        time.time() + 2, int(status != "pending"), event, run))
        return True


def worker(path, socket_path, visible_owner):
    while True:
        try:
            if process_one(path, socket_path, visible_owner):
                continue
        except (sqlite3.Error, OSError, ValueError):
            pass
        time.sleep(1)
