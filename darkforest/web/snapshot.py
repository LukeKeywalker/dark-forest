"""Build the current forest from reported events and managed conversations."""

import json
import sqlite3
import time
from contextlib import closing

from . import settings
from .history_explanations import owning_canvas


def wait_clock(db, node, turn):
    # Each call releases its own deadline. A completion may arrive before its start on replay.
    row = db.execute("""
        SELECT MAX(COALESCE(ended, deadline)) FROM (
            SELECT MAX(CASE WHEN json_extract(data,'$.start') THEN
                   t + COALESCE(json_extract(data,'$.timeout_ms'),0)/1000.0 END) AS deadline,
                   MAX(CASE WHEN NOT json_extract(data,'$.start') THEN t END) AS ended
            FROM events WHERE node=? AND kind='wait timing' AND t>=?
            GROUP BY json_extract(data,'$.call')
        )""", (node, turn)).fetchone()
    return row[0] or 0


def canvas_run_times(db, now):
    totals = {}
    starts = {}
    for node, t, state in db.execute("""
        SELECT node,t,json_extract(data,'$.state') FROM events
        WHERE node GLOB 'canvas:*' AND json_extract(data,'$.state') IS NOT NULL
        ORDER BY node,t,id
    """):
        if state in {"running", "waiting"}:
            starts.setdefault(node, t)
        elif node in starts:
            totals[node] = totals.get(node, 0) + t - starts.pop(node)
    for node, start in starts.items():
        totals[node] = totals.get(node, 0) + max(0, now - start)
    return totals


def snapshot():
    now = time.time()
    with closing(sqlite3.connect(settings.DB)) as db:
        db.execute("BEGIN")
        version = db.execute("SELECT IFNULL(MAX(rowid),0) FROM events").fetchone()[0]
        hidden = {f"canvas:{cid}" for (cid,) in db.execute("SELECT conversation FROM managed WHERE action != 'active'")}
        version += len(hidden) + db.execute("""SELECT (SELECT version FROM source_revision WHERE id=1) +
                    (SELECT COALESCE(SUM(revision),0) FROM explanations)""").fetchone()[0]
        nodes = []
        run_times = canvas_run_times(db, now)
        for node, born, raw in db.execute("SELECT * FROM nodes ORDER BY born,node"):
            props = json.loads(raw)
            d = {k: v[2] for k, v in props.items() if not k.startswith("_")}
            if (
                "_failed" in props
                and props["_failed"][:2] >= props.get("_turn", [0, ""])[:2]
            ):
                d.update(state="failed", activity="idle")
            if (
                "used" in props
                and "input" in props
                and props["used"][:2] == props["input"][:2]
            ):
                d.pop("used", None)
            state = d.get("state", "idle")
            active = state in {"running", "waiting"}
            last = max(d.get("contact", born), props.get("state", [born])[0])
            if active:
                last = max(last, wait_clock(db, node, props.get("_turn", [born])[0]))
            badge = "confirmed error" if state == "failed" else ""
            if active and now - last >= settings.STALE:
                badge = "stale"
            elif (
                state == "running"
                and d.get("activity") not in {"idle", "waiting", "subagent wait"}
                and now - d.get("progress", born) >= settings.STALL
            ):
                badge = "possibly hung"
            if node.startswith("canvas:"):
                d["run_seconds"] = run_times.get(node, 0)
            d.update(id=node, born=born, badge=badge)
            if "conversation" in d:
                d["topLevelCanvas"] = node.startswith("canvas:") and not d.get("parent")
                if settings.ORIGIN:
                    d["url"] = settings.ORIGIN + "/conversations/" + d["conversation"]
            nodes.append(d)
    if hidden:
        parents = {n["id"]: n.get("parent") for n in nodes}
        invisible = {n["id"] for n in nodes if owning_canvas(n["id"], parents.get) in hidden}
        nodes = [n for n in nodes if n["id"] not in invisible]
        for n in nodes:
            if n.get("parent") in invisible:
                n.pop("parent")
                if n.get("conversation") and n["id"].startswith("canvas:"):
                    n["topLevelCanvas"] = True
    return dict(nodes=nodes, version=version, time=now, capabilities=settings.capabilities(),
                canvas_origin=settings.ORIGIN)
