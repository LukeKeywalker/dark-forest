"""Validate and ingest reported events into the dashboard database."""

import json
import math
import re
import sqlite3
from contextlib import closing
from uuid import UUID

from darkforest.events.event_replay import HISTORY_DETAILS, merge_replay
from darkforest.events.failure_details import REASONS
from darkforest.events.source import validate_source, validate_transcript
from darkforest.events.tool_details import TOOL_NAMES, TOOL_REASONS

from . import history_explanations as explanations
from . import settings
from .management import record_action

activities = {"thinking", "tool", "writing", "reading", "web search", "waiting", "idle"}
states = {"running", "waiting", "finished", "failed", "idle", "paused"}
failure_reasons = {
    "The agent connection closed before the turn finished.",
    "The agent reported an error while processing the prompt.",
}
metadata_fields = {
    "model",
    "workspace",
    "branch",
    "worktree",
    "revision",
    "git_observed_at",
    "summary",
}
fields = metadata_fields | {
    "parent",
    "profile",
    "assignment",
    "state",
    "activity",
    "contact",
    "progress",
    "conversation",
    "archived",
    "input",
    "output",
    "used",
    "capacity",
    "read_seconds",
    "tokens_per_second",
}
NODE_ID = re.compile(r"(canvas|session|agent):[a-zA-Z0-9._:-]{1,180}\Z")


def validate(e):
    if not isinstance(e, dict) or e.keys() - {"source_ref", "transcript"} != {"id", "node", "t", "kind", "data"}:
        raise ValueError()
    if (
        not isinstance(e["id"], str)
        or not 1 <= len(e["id"]) <= 256
        or not NODE_ID.fullmatch(e["node"])
    ):
        raise ValueError()
    if "transcript" in e:
        validate_transcript(e)
    if "source_ref" in e:
        validate_source(e["source_ref"], e["node"])
    if e["kind"] not in {
        "step",
        "create",
        "turn",
        "outcome",
        "activity",
        "coordination",
        "wait timing",
        "heartbeat",
        "usage",
        "tool error",
        "tool diagnostic",
        "link",
        "metadata",
        "diagnostic",
    }:
        raise ValueError()
    if not isinstance(e["t"], (int, float)) or not math.isfinite(e["t"]) or e["t"] <= 0:
        raise ValueError()
    d = e["data"]
    if isinstance(d, dict) and e["kind"] in {"activity", "step", "turn", "tool error"}:
        for field in HISTORY_DETAILS:
            if field in d and (not isinstance(d[field], str) or not 0 < len(d[field]) <= 240):
                raise ValueError()
        d = {k: v for k, v in d.items() if k not in HISTORY_DETAILS}
    if e["kind"] == "step":
        if (not isinstance(d, dict) or set(d) != {"step"} or
                d["step"] not in ("user message","agent response","tool action","tool result") or "source_ref" not in e):
            raise ValueError()
        return
    if e["kind"] == "wait timing":
        if (not isinstance(d, dict) or set(d) not in ({"call","related","start"}, {"call","related","start","timeout_ms"})
                or type(d["start"]) is not bool
                or any(not isinstance(d[k], str) or not re.fullmatch(r"[a-f0-9]{64}", d[k]) for k in ("call","related"))
                or ("timeout_ms" in d and (not d["start"] or type(d["timeout_ms"]) is not int
                                           or not 0 <= d["timeout_ms"] <= 2**53-1))):
            raise ValueError()
        return
    if e["kind"] == "coordination":
        if (not isinstance(d, dict) or set(d) != {"operation", "target", "phase"}
                or d["operation"] not in ("wait", "started", "interacted")
                or d["phase"] not in ("in_progress", "completed", "failed")
                or not isinstance(d["target"], str)
                or not re.fullmatch(r"[a-zA-Z0-9/., _:–-]{1,1040}", d["target"])):
            raise ValueError()
        return
    if e["kind"] == "tool diagnostic":
        if (not isinstance(d, dict) or not {"tool_event_id", "tool_name"} <= d.keys()
                or not d.keys() <= {"tool_event_id", "tool_name", "tool_reason", "exit_code"}
                or not isinstance(d["tool_event_id"], str) or not re.fullmatch(r"[a-f0-9]{64}", d["tool_event_id"])
                or not isinstance(d["tool_name"], str) or d["tool_name"] not in TOOL_NAMES):
            raise ValueError()
        if "tool_reason" in d and (not isinstance(d["tool_reason"], str) or d["tool_reason"] not in TOOL_REASONS):
            raise ValueError()
        if "exit_code" in d and (type(d["exit_code"]) is not int or not -255 <= d["exit_code"] <= 255):
            raise ValueError()
        return
    if e["kind"] == "diagnostic":
        if not isinstance(d, dict):
            raise ValueError()
        if d.keys() == {"failure_reason"}:
            if (not e["node"].startswith(("canvas:", "session:"))
                    or not isinstance(d["failure_reason"], str) or d["failure_reason"] not in failure_reasons):
                raise ValueError()
            return
        required = {"failure_code", "failure_reason", "outcome_id"}
        if (d.keys() not in (required, required | {"reset_at"})
                or not isinstance(d["failure_code"], str) or d["failure_code"] not in REASONS
                or d["failure_reason"] != REASONS[d["failure_code"]]
                or not isinstance(d["outcome_id"], str) or not re.fullmatch(r"[a-f0-9]{64}", d["outcome_id"])):
            raise ValueError()
        if "reset_at" in d and (type(d["reset_at"]) not in (int, float)
                                or not 0 < d["reset_at"] < 253402300800):
            raise ValueError()
        return
    if not isinstance(d, dict) or not d.keys() <= fields:
        raise ValueError()
    for k, v in d.items():
        if k == "parent":
            if not NODE_ID.fullmatch(v) or v == e["node"]:
                raise ValueError()
        elif k == "conversation":
            if e["node"] != "canvas:" + str(UUID(v)):
                raise ValueError()
        elif k == "archived":
            if e["kind"] != "metadata" or not e["node"].startswith("canvas:") or type(v) is not bool:
                raise ValueError()
        elif k in metadata_fields:
            if not isinstance(v, str) or not 0 < len(v) <= 4096:
                raise ValueError()
        elif k in {"assignment", "profile"}:
            if not isinstance(v, str) or len(v) > 500:
                raise ValueError()
        elif k == "state":
            if v not in states:
                raise ValueError()
        elif k == "activity":
            if v not in activities:
                raise ValueError()
        elif not isinstance(v, (int, float)) or not math.isfinite(v) or v < 0:
            raise ValueError()


def enrich_replay(db, event):
    row = db.execute("""SELECT e.node,e.t,e.kind,e.data,s.ref,f.evidence FROM events e
                        LEFT JOIN event_sources s ON s.event=e.id
                        LEFT JOIN transcript_failures f ON f.event=e.id WHERE e.id=?""",
                     (event["id"],)).fetchone()
    node, t, kind, data, source, transcript = row
    stored = dict(id=event["id"], node=node, t=t, kind=kind, data=json.loads(data))
    if source is not None:
        stored["source_ref"] = json.loads(source)
    if transcript is not None:
        stored["transcript"] = json.loads(transcript)
    merged = merge_replay(stored, event)
    if merged == stored:
        return
    if merged["data"] != stored["data"]:
        db.execute("UPDATE events SET data=? WHERE id=?", (json.dumps(merged["data"]), event["id"]))
    if merged.get("source_ref") != stored.get("source_ref"):
        explanations.record_source(db, merged)
    if merged.get("transcript") != stored.get("transcript"):
        explanations.record_transcript(db, merged)
    db.execute("UPDATE source_revision SET version=version+1 WHERE id=1")


def ingest(events):
    for e in events:
        validate(e)
    with closing(sqlite3.connect(settings.DB, timeout=20)) as db, db:
        for e in events:
            key, node, t, kind, d = (e[k] for k in ("id", "node", "t", "kind", "data"))
            raw = json.dumps(d, sort_keys=True)
            if not db.execute(
                "INSERT OR IGNORE INTO events VALUES(?,?,?,?,?)",
                (key, node, t, kind, raw),
            ).rowcount:
                enrich_replay(db, e)
                continue
            explanations.record_source(db, e)
            explanations.record_transcript(db, e)
            if kind in {"step", "diagnostic", "tool diagnostic", "wait timing"}:
                continue
            row = db.execute(
                "SELECT born,fields FROM nodes WHERE node=?", (node,)
            ).fetchone()
            born, props = (min(t, row[0]), json.loads(row[1])) if row else (t, {})
            if "parent" in d and (
                "parent" not in props or [t, key] > props["parent"][:2]
            ):
                ancestor = d["parent"]
                while ancestor:
                    if ancestor == node:
                        raise ValueError("parent cycle")
                    current = db.execute(
                        "SELECT fields FROM nodes WHERE node=?", (ancestor,)
                    ).fetchone()
                    ancestor = (
                        json.loads(current[0]).get("parent", [None, None, None])[2]
                        if current
                        else None
                    )
            if "archived" in d:
                record_action(db, node[7:], "archive" if d["archived"] else "active", t, key)
            clocks = {k:v for k,v in d.items() if k not in HISTORY_DETAILS}
            if kind == "coordination":
                waiting = d["operation"] == "wait" and d["phase"] == "in_progress"
                current = "subagent wait" if waiting else "thinking" if d["operation"] == "wait" else "tool"
                clocks = {"activity": current, "progress": t}
                # Prefer the structured event over the original tool activity on replay.
                key = "z:" + key
            if (
                props.get("state", [0, "", None])[2] == "failed"
                and "_failed" not in props
            ):
                props["_failed"] = props["state"]
            if kind == "outcome" and d.get("state") == "failed":
                clocks["_failed"] = True
            if kind == "turn" and d.get("state") == "running":
                clocks["_turn"] = True
            for k, v in clocks.items():
                if k == "used" and "input" in d:
                    continue
                if k not in props or [t, key] > props[k][:2]:
                    props[k] = [t, key, v]
            db.execute(
                "INSERT OR REPLACE INTO nodes VALUES(?,?,?)",
                (node, born, json.dumps(props)),
            )
