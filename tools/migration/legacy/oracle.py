"""Fixed-time, read-only export of the old side for the M5-A fixture.

The reducer-derived views (snapshot, sampled histories) run through the REAL
legacy code with the clock frozen at NOW and `settings.DB` pointed at
`backup.sqlite` (restored afterwards; the export only opens read transactions).
Everything else — tree order, visibility, counts, jobs, version recompute,
stored-row spot checks — is an INDEPENDENT read over the backup file through a
`mode=ro` URI connection, so the oracle never trusts its own producer.

Synthetic data only.
"""

import functools
import json
import sqlite3
from contextlib import closing
from pathlib import Path

import env
import events as fx

SAMPLED_NODES = [
    fx.SESSION_ENRICH,            # tool evidence + source ref + pending job meta
    fx.SESSION_ALPHA_WORK,        # plain newest-first rows
    fx.SESSION_TURN_THEN_FAILED,  # failed outcome merged with a rate_limit diagnostic
    fx.SESSION_CLOCK_TIE,         # same-time tie: equal t ordered by id DESC
    fx.CANVAS_BETA,               # hidden canvas -> refusal ([]), not an error
    fx.SESSION_BETA_WORK,         # descendant of a hidden canvas -> []
]


def _ro_connection(backup_path):
    return sqlite3.connect(f"file:{Path(backup_path)}?mode=ro", uri=True)


def export(backup_path, now, settings, snapshot_mod, history_mod):
    """Reducer-derived projection at the frozen time, over the backup file."""
    original_db = settings.DB
    settings.DB = str(backup_path)
    try:
        with env.frozen_time(now):
            snap = snapshot_mod.snapshot()
            histories = {node: history_mod.history(node) for node in SAMPLED_NODES}
    finally:
        settings.DB = original_db
    return {"snapshot": snap, "sampled_histories": histories}


def ui_priority_rank(n):
    """Mirror of forest.js priorityRank with filters.js outcome + state.js health.

    failed (badge 'confirmed error') = 0, warning badge (stale / possibly hung)
    = 1, waiting/paused outcome = 2, running = 3, everything else = 4.
    """
    outcome = "failed" if n.get("badge") == "confirmed error" else n.get("state") or "unknown"
    if outcome == "failed":
        return 0
    if n.get("badge") in ("stale", "possibly hung"):
        return 1
    if outcome in ("waiting", "paused"):
        return 2
    if outcome == "running":
        return 3
    return 4


def ui_dfs_order(snapshot_nodes):
    """TRUE visible legacy UI render order (pre-order DFS over forest.js rules).

    Mirrors forest.js: severity ranks propagate to ancestors (a branch shows
    the highest severity among its descendants); compareBranches puts canvases
    first (born DESC — newest root first — then id ASC) and non-canvas nodes by
    priority rank ASC, born ASC, id ASC; roots are visible nodes whose parent
    is not visible. Plain codepoint ordering stands in for JS localeCompare;
    the pinned fixture ids are ASCII where the two agree.
    """
    nodes = {n["id"]: n for n in snapshot_nodes}
    children = {}
    for n in snapshot_nodes:
        parent = n.get("parent")
        if parent is not None:
            children.setdefault(parent, []).append(n)
    priority = {}
    for n in snapshot_nodes:
        rank = ui_priority_rank(n)
        current, seen = n, set()
        while current is not None and current["id"] not in seen:
            seen.add(current["id"])
            if priority.get(current["id"]) is None or rank < priority[current["id"]]:
                priority[current["id"]] = rank
            current = nodes.get(current.get("parent"))

    def compare(a, b):
        a_canvas = a["id"].split(":", 1)[0] == "canvas"
        b_canvas = b["id"].split(":", 1)[0] == "canvas"
        if a_canvas != b_canvas:
            return -1 if a_canvas else 1
        if a_canvas:
            return ((b["born"] > a["born"]) - (b["born"] < a["born"])
                    or (a["id"] > b["id"]) - (a["id"] < b["id"]))
        return ((priority[a["id"]] > priority[b["id"]])
                - (priority[a["id"]] < priority[b["id"]])
                or (a["born"] > b["born"]) - (a["born"] < b["born"])
                or (a["id"] > b["id"]) - (a["id"] < b["id"]))

    order = []

    def place(n):
        order.append(n["id"])
        for child in sorted(children.get(n["id"], []), key=functools.cmp_to_key(compare)):
            place(child)

    roots = [n for n in snapshot_nodes if nodes.get(n.get("parent")) is None]
    for root in sorted(roots, key=functools.cmp_to_key(compare)):
        place(root)
    return order


def independent_views(backup_path, explanations):
    """Independent SQL reads over backup.sqlite (read-only URI connection)."""
    with closing(_ro_connection(backup_path)) as db:
        tree_order = [row[0] for row in
                      db.execute("SELECT node FROM nodes ORDER BY born, node")]
        node_rows = list(db.execute("SELECT node, fields FROM nodes"))
        counts = {
            "events": db.execute("SELECT COUNT(*) FROM events").fetchone()[0],
            "nodes": len(node_rows),
            "managed": db.execute("SELECT COUNT(*) FROM managed").fetchone()[0],
            "event_sources": db.execute("SELECT COUNT(*) FROM event_sources").fetchone()[0],
            "transcript_failures": db.execute("SELECT COUNT(*) FROM transcript_failures").fetchone()[0],
            "explanations": db.execute("SELECT COUNT(*) FROM explanations").fetchone()[0],
            "source_revision_version": db.execute(
                "SELECT version FROM source_revision WHERE id=1").fetchone()[0],
        }
        hidden_canvases = sorted(
            "canvas:" + row[0]
            for row in db.execute(
                "SELECT conversation FROM managed WHERE action != 'active'"))
        managed_rows = [
            {"conversation": r[0], "action": r[1], "changed": r[2], "event_id": r[3]}
            for r in db.execute(
                "SELECT conversation, action, changed, event_id FROM managed ORDER BY conversation")]
        jobs = [
            {"event": r[0], "node": r[1], "conversation": r[2], "status": r[3],
             "run": r[4], "next_check": r[5], "revision": r[6], "warning_count": r[7]}
            for r in db.execute(
                "SELECT event, node, conversation, status, run, next_check, revision,"
                " warning_count FROM explanations ORDER BY event")]
        max_event_rowid = db.execute(
            "SELECT COALESCE(MAX(rowid), 0) FROM events").fetchone()[0]
        explanation_revision_sum = db.execute(
            "SELECT COALESCE(SUM(revision), 0) FROM explanations").fetchone()[0]
        node_clocks = {}
        for node in (fx.SESSION_CLOCKS, fx.SESSION_CLOCK_TIE, fx.SESSION_LATE,
                     fx.SESSION_FAILED_THEN_TURN, fx.SESSION_TURN_THEN_FAILED):
            raw = db.execute("SELECT fields FROM nodes WHERE node=?", (node,)).fetchone()[0]
            props = json.loads(raw)
            node_clocks[node] = {k: props[k] for k in ("state", "summary", "activity",
                                                       "_turn", "_failed") if k in props}
        canvas_meta = {}
        for node in (fx.CANVAS_ALPHA, fx.CANVAS_BETA, fx.CANVAS_GAMMA,
                     fx.CANVAS_DELTA, fx.CANVAS_EPSILON):
            raw = db.execute("SELECT fields FROM nodes WHERE node=?", (node,)).fetchone()[0]
            props = json.loads(raw)
            # Field values live at [2] of the [t, event_id, value] clock triple.
            canvas_meta[node] = {
                "workspace": props["workspace"][2] if "workspace" in props else None,
                "conversation": props["conversation"][2] if "conversation" in props else None,
            }
        unparented_sessions = db.execute(
            "SELECT COUNT(*) FROM nodes WHERE node GLOB 'session:*'"
            " AND json_extract(fields,'$.parent') IS NULL").fetchone()[0]
        enrich_row = db.execute("SELECT data FROM events WHERE id='en-1'").fetchone()
        dup_row = db.execute("SELECT id, node, t, kind, data FROM events WHERE id='dup-1'").fetchone()
        queued_fresh_committed = db.execute(
            "SELECT COUNT(*) FROM events WHERE id=?", (fx.QUEUED_FRESH_ID,)).fetchone()[0]
        sources = [
            {"event": r[0], "conversation": r[1], "call_key": r[2], "scope": r[3],
             "ref": json.loads(r[4])}
            for r in db.execute(
                "SELECT event, conversation, call_key, scope, ref FROM event_sources ORDER BY event")]
        transcript = db.execute(
            "SELECT node, evidence FROM transcript_failures WHERE event='en-1'").fetchone()
    parents = {node: json.loads(fields).get("parent", [None, None, None])[2]
               for node, fields in node_rows}
    hidden_set = set(hidden_canvases)
    hidden_node_ids = sorted(
        node for node in parents
        if explanations.owning_canvas(node, parents.get) in hidden_set)
    version_recompute = (max_event_rowid + len(hidden_canvases)
                         + counts["source_revision_version"] + explanation_revision_sum)
    return {
        "tree_order": tree_order,
        "visibility": {
            "hidden_canvases": hidden_canvases,
            "hidden_node_ids": hidden_node_ids,
            "managed_rows": managed_rows,
            "counts": {
                "node_rows": counts["nodes"],
                "visible_nodes": counts["nodes"] - len(hidden_node_ids),
                "hidden_nodes": len(hidden_node_ids),
                "managed_rows": counts["managed"],
                "hidden_managed_rows": len(hidden_canvases),
            },
        },
        "counts": {key: counts[key] for key in fx.EXPECTED_COUNTS},
        "jobs": jobs,
        "version_recompute": version_recompute,
        "node_clocks": node_clocks,
        "canvas_meta": canvas_meta,
        "unparented_sessions": unparented_sessions,
        "queued_fresh_committed": queued_fresh_committed,
        "stored": {
            "enrich_data": json.loads(enrich_row[0]) if enrich_row else None,
            "dup_committed": ({"id": dup_row[0], "node": dup_row[1], "t": dup_row[2],
                               "kind": dup_row[3], "data": json.loads(dup_row[4])}
                              if dup_row else None),
            "event_sources": sources,
            "transcript_failure": ({"node": transcript[0], "evidence": json.loads(transcript[1])}
                                   if transcript else None),
        },
    }
