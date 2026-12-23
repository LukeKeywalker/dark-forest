#!/usr/bin/env python3
"""M0 characterization: capture the current dashboard's behavior on synthetic fixtures.

Runs the *existing* Python reducer/snapshot/history code against invented events in a
throwaway state directory and writes observed outputs to characterization/fixtures/.
These fixtures are the behavioral baseline the Scala rewrite must reproduce (docs/dark-forest-rewrite.md
milestone 0). No production data, services or credentials are touched.
"""

import argparse
import json
import os
import sys
import tempfile
from contextlib import closing
from pathlib import Path
from unittest.mock import patch
import sqlite3
import uuid

# Isolate every settings path before importing the dashboard package.
_ISOLATION = tempfile.TemporaryDirectory(prefix="darkforest-m0-")
os.environ["DARKFOREST_STATE_DIR"] = _ISOLATION.name
os.environ["DARKFOREST_DB"] = os.path.join(_ISOLATION.name, "dashboard.sqlite")
os.environ["DARKFOREST_KEY_FILE"] = os.path.join(_ISOLATION.name, "ingest.key")
os.environ.pop("CANVAS_ORIGIN", None)

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from darkforest.events.event_replay import merge_replay  # noqa: E402
from darkforest.web import settings  # noqa: E402
from darkforest.web.database import setup  # noqa: E402
from darkforest.web.ingestion import ingest  # noqa: E402
from darkforest.web.snapshot import snapshot  # noqa: E402
from darkforest.web.history import history  # noqa: E402

FIXTURES = Path(__file__).resolve().parent / "fixtures"


def out_dir() -> Path:
    """Destination for captured fixtures; the tracked directory by default."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=FIXTURES,
                        help="write fixtures here instead of characterization/fixtures")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    return args.out


def event(key, node, t, kind, **data):
    return {"id": key, "node": node, "t": t, "kind": kind, "data": data}


_KEEPALIVE = []


def fresh_db():
    """Point settings at a new throwaway database so captures never share state."""
    temp = tempfile.TemporaryDirectory(prefix="darkforest-m0-db-")
    _KEEPALIVE.append(temp)  # keep the directory alive for the whole run
    settings.DB = os.path.join(temp.name, "dashboard.sqlite")
    setup()
    return temp


def write(name, payload):
    path = FIXTURES / name
    path.write_text(json.dumps(payload, indent=2, sort_keys=False) + "\n")
    try:
        shown = path.relative_to(ROOT)
    except ValueError:
        shown = path
    print(f"wrote {shown}")


def capture_replay():
    """merge_replay: first-seen wins, exact replays are no-ops, conflicts raise."""
    base = {"id": "e1", "node": "session:s1", "t": 10, "kind": "tool error",
            "data": {"activity_summary": "first", "state": "failed"}}
    results = {}

    identical = merge_replay(base, json.loads(json.dumps(base)))
    results["exact_duplicate_is_noop"] = identical == base

    refined = merge_replay(base, {"id": "e1", "node": "session:s1", "t": 10, "kind": "tool error",
                                  "data": {"activity_summary": "second", "state": "failed"}})
    results["first_seen_label_wins"] = refined["data"]["activity_summary"] == "first"

    for label, incoming in [
        ("conflicting_time", {"id": "e1", "node": "session:s1", "t": 11, "kind": "tool error", "data": {}}),
        ("conflicting_kind", {"id": "e1", "node": "session:s1", "t": 10, "kind": "outcome", "data": {}}),
        ("conflicting_immutable_field", {"id": "e1", "node": "session:s2", "t": 10, "kind": "tool error", "data": {}}),
    ]:
        try:
            merge_replay(base, incoming)
            results[label] = "no error"
        except ValueError as exc:
            results[label] = str(exc)

    with_source = {"id": "e1", "node": "session:s1", "t": 10, "kind": "tool error",
                   "data": {"activity_summary": "first", "state": "failed"},
                   "source_ref": {"scope": "tool", "call_key": "a" * 64}}
    results["source_fill_in"] = merge_replay(base, with_source)["source_ref"]["scope"]
    try:
        merge_replay({**base, "source_ref": {"scope": "tool", "call_key": "b" * 64}}, with_source)
        results["conflicting_source"] = "no error"
    except ValueError as exc:
        results["conflicting_source"] = str(exc)

    empty = {"call_key": "a" * 64, "input": "", "output": "", "tool": "", "findings": [], "is_command": False}
    full = {"call_key": "a" * 64, "input": "ls", "output": "ok", "tool": "Bash", "findings": [], "is_command": True}
    stored_t = {**base, "transcript": empty}
    results["transcript_fills_missing_input"] = merge_replay(stored_t, {**base, "transcript": full})["transcript"]["input"] == "ls"
    results["transcript_keeps_first_nonempty"] = merge_replay(
        {**base, "transcript": full}, {**base, "transcript": empty})["transcript"]["input"] == "ls"
    write("replay.json", results)


def capture_field_clocks():
    """Per-field clocks: newest (t, id) wins per field; birth is the minimum t."""
    fresh_db()
    node = "session:clocks"
    ingest([
        event("b", node, 20, "outcome", state="finished"),
        event("a", node, 10, "outcome", state="running", activity="thinking"),
        event("a2", node, 10, "metadata", summary="id-a2"),  # same t as a3, smaller id
        event("a3", node, 10, "metadata", summary="id-a3"),  # same t, larger id wins
        event("d", node, 30, "activity", activity="tool", progress=30),
    ])
    with closing(sqlite3.connect(settings.DB)) as db:
        born, fields = db.execute("SELECT born, fields FROM nodes WHERE node=?", (node,)).fetchone()
    props = json.loads(fields)
    write("field_clocks.json", {
        "born": born,
        "state": props["state"],
        "activity": props["activity"],
        "summary": props["summary"],
        "notes": {
            "state": "outcome@20 beats outcome@10 even though it arrived first in the batch",
            "activity": "activity@30 (tool) beats thinking@10",
            "summary": "metadata@10 id a3 beats metadata@10 id a2 on the id tie-break; t decides first",
        },
    })

    # A late event with an older t never displaces a newer field clock.
    node2 = "session:late"
    ingest([
        event("x1", node2, 100, "outcome", state="running"),
        event("x0", node2, 50, "outcome", state="finished"),
    ])
    with closing(sqlite3.connect(settings.DB)) as db:
        _, fields2 = db.execute("SELECT born, fields FROM nodes WHERE node=?", (node2,)).fetchone()
    with open(FIXTURES / "field_clocks.json") as handle:
        doc = json.load(handle)
    doc["late_older_t"] = json.loads(fields2)["state"]
    doc["notes"]["late_older_t"] = "finished@50 does not overwrite running@100"
    write("field_clocks.json", doc)


def capture_frozen_snapshot():
    """Frozen-clock snapshot: badges, run_seconds accumulation and the version counter."""
    fresh_db()
    cid = str(uuid.UUID(int=1))
    canvas = "canvas:" + cid
    session = "session:child"
    with patch.object(settings, "STALE", 60), patch.object(settings, "STALL", 300):
        ingest([
            event("s1", canvas, 100, "outcome", state="running", conversation=cid, activity="tool", progress=100),
            event("s2", session, 110, "outcome", state="running", parent=canvas, activity="tool", progress=110),
            event("s3", "session:stalled", 400, "outcome", state="running", activity="tool", progress=50),
            event("s4", "session:done", 100, "outcome", state="finished"),
            event("s5", canvas, 200, "outcome", state="finished"),
        ])
        # Freeze the application clock: now = 500, so the stalled run (progress 50)
        # crosses the 300s stall budget while the tool-activity canvas does not.
        with patch("time.time", return_value=500):
            first = snapshot()
        with patch("time.time", return_value=500):
            second = snapshot()
    nodes = {n["id"]: n for n in first["nodes"]}
    write("frozen_snapshot.json", {
        "version_is_stable_across_identical_reads": first["version"] == second["version"],
        "nodes": first["nodes"],
        "capabilities": first["capabilities"],
        "canvas_origin": first["canvas_origin"],
        "time": first["time"],
        "expectations": {
            "session:stalled": "stale wins first: last contact is born=400, so now-last = 500-400 = 100 >= STALE 60, before the STALL 300 check",
            "session:child": "stale (running, last contact 110, now 500: 500-110 = 390 >= 60)",
            "canvas run_seconds": "100 (running 100..200)",
            "topLevelCanvas": "true for the canvas node, absent/false for the child",
            "version": "equals max(event rowid) plus explanation/source counters; stable for identical reads",
        },
    })


def capture_ordering_and_hidden():
    """Ordering rules and archive visibility: hidden conversations vanish with descendants."""
    fresh_db()
    cid_a = str(uuid.UUID(int=10))
    cid_b = str(uuid.UUID(int=11))
    ingest([
        event("o1", "canvas:" + cid_a, 100, "outcome", state="finished", conversation=cid_a),
        event("o2", "canvas:" + cid_b, 90, "outcome", state="finished", conversation=cid_b),
        event("o3", "session:under-a", 120, "outcome", state="finished", parent="canvas:" + cid_a),
        event("o4", "session:under-b", 95, "outcome", state="finished", parent="canvas:" + cid_b),
        event("o5", "canvas:" + cid_b, 130, "metadata", archived=True),
    ])
    with patch("time.time", return_value=200):
        visible = snapshot()
    order = [n["id"] for n in visible["nodes"]]

    # history() must refuse the hidden conversation and its descendants.
    hidden_history = history("canvas:" + cid_b)
    hidden_child_history = history("session:under-b")
    shown_history = history("canvas:" + cid_a)

    write("ordering_hidden.json", {
        "visible_node_order": order,
        "hidden_history_empty": hidden_history == [] and hidden_child_history == [],
        "visible_history_nonempty": len(shown_history) > 0,
        "expectations": {
            "order": "ORDER BY born: canvas-a(100) then session-under-a(120); archived canvas-b(90) and its child session-under-b(95) are removed entirely",
            "descendants": "descendants of a hidden canvas are hidden with it; history() refuses both",
            "version": "includes one per hidden conversation",
        },
    })


def capture_history_selection():
    """history(): newest-first selection window with merged diagnostics and wait timings."""
    fresh_db()
    outcome = "f" * 64
    call = "a" * 64
    related = "b" * 64
    node = "session:hist"
    # Diagnostic kinds merge into the event whose id matches outcome_id/tool_event_id/related.
    ingest([
        event("h1", node, 10, "outcome", state="finished"),
        event("h2", node, 20, "activity", activity="tool", progress=20),
        event("h3", node, 30, "wait timing", call=call, related=related, start=True, timeout_ms=5000),
        event(related, node, 40, "coordination", operation="wait", target="worker", phase="in_progress"),
        event(outcome, node, 50, "outcome", state="failed"),
        event("h6", node, 55, "diagnostic", failure_code="rate_limit",
              failure_reason="The provider rate-limited the request.", outcome_id=outcome),
        event("h7", node, 60, "tool diagnostic", tool_event_id=call, tool_name="Bash", exit_code=2),
        event(call, node, 65, "tool error", progress=65),
    ])
    rows = history(node)
    write("history_selection.json", {
        "rows": rows,
        "expectations": {
            "ordering": "rows are newest first (t DESC, id DESC)",
            "failed outcome": "the failed outcome row (id ffff...) carries the merged rate_limit diagnostic fields",
            "tool error": "the tool error row (id aaaa...) carries the merged Bash tool detail with exit code 2",
            "coordination": "the coordination row (id bbbb...) carries timeout_ms 5000 from the related wait timing event",
            "selection": "usage/heartbeat kinds excluded; bounded 100-row window plus failure/diagnostic anchors; diagnostic-only kinds never render as rows",
        },
    })


def main():
    global FIXTURES
    FIXTURES = out_dir()
    setup()
    capture_replay()
    capture_field_clocks()
    capture_frozen_snapshot()
    capture_ordering_and_hidden()
    capture_history_selection()
    print("all fixtures captured")


if __name__ == "__main__":
    main()