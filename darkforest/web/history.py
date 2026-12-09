"""Read a node's event history and combine related diagnostics."""

import json
import sqlite3
from contextlib import closing

from darkforest.events.tool_details import EXIT, UNKNOWN

from . import history_explanations as explanations
from . import settings
from .history_explanations import canvas_owner
from .management import hidden_history


def history_rows(rows, info=None, tool_name=None):
    history = []
    reasons = {}
    tool_details = {}
    wait_durations = {}
    for event_id, t, kind, raw in rows:
        data = json.loads(raw)
        if kind == "diagnostic" and "outcome_id" in data:
            target = data.pop("outcome_id")
            # Rows are newest first. An explicit provider reason outranks a
            # generic prompt error, even if the wrapper reported the latter later.
            rank = (data["failure_code"] not in {"unknown", "prompt_error"}, "reset_at" in data)
            if target not in reasons or rank > reasons[target][0]:
                reasons[target] = (rank, data)
        elif kind == "wait timing":
            if "timeout_ms" in data:
                wait_durations[data["related"]] = data["timeout_ms"]
        elif kind == "tool diagnostic":
            target = data.pop("tool_event_id")
            # A wrapper and the tool's own result can describe the same call.
            # Preserve the specific explanation as well as a reported exit code.
            detail = tool_details.setdefault(target, {"tool_name": UNKNOWN})
            if detail["tool_name"] == UNKNOWN:
                detail["tool_name"] = data["tool_name"]
            if "tool_reason" in data and detail.get("tool_reason") in {None, EXIT}:
                detail["tool_reason"] = data["tool_reason"]
            if "exit_code" in data:
                detail.setdefault("exit_code", data["exit_code"])
        else:
            history.append((event_id, t, kind, data))
    for event_id, t, kind, data in history:
        if kind == "outcome" and data.get("state") == "failed" and event_id in reasons:
            data.update(reasons[event_id][1])
        elif kind == "tool error" and event_id in tool_details:
            data.update(tool_details[event_id])
        if kind == "coordination" and event_id in wait_durations:
            data["timeout_ms"] = wait_durations[event_id]
        if tool_name and not data.get("tool_label") and (
                kind == "activity" and data.get("activity") == "tool"
                or kind == "tool error" and data.get("tool_name") in (None, UNKNOWN)):
            name = tool_name(event_id)
            if name:
                data["tool_label"] = name
        meta = info(event_id) if info else None
        yield [t, kind, data, meta] if meta else [t, kind, data]


def history(node):
    with closing(sqlite3.connect(settings.DB)) as db:
        db.execute("BEGIN")
        if hidden_history(db, node):
            return []
        rows = list(
            db.execute(
                """WITH failure AS (
                    SELECT json_extract(fields, '$._failed[0]') AS t,
                           json_extract(fields, '$._failed[1]') AS id,
                           json_extract(fields, '$._turn[1]') AS turn_id
                    FROM nodes WHERE node=?
                   )
                   SELECT id,t,kind,data FROM events WHERE node=? AND kind != 'usage' AND
                   (kind IN ('tool error', 'diagnostic', 'tool diagnostic', 'coordination', 'wait timing')
                   OR (kind='outcome' AND json_extract(data, '$.state')='failed')
                   OR id IN (SELECT event FROM explanations WHERE node=?)
                   OR rowid IN
                   (SELECT rowid FROM events WHERE node=? AND kind NOT IN ('usage','heartbeat','tool diagnostic','wait timing')
                    ORDER BY t DESC,id DESC LIMIT 100)
                   OR id IN (
                    SELECT turn_id FROM failure
                    UNION ALL
                    SELECT id FROM failure
                   )
                   OR id = (
                    SELECT id FROM events
                    WHERE node=? AND kind='outcome'
                      AND json_extract(data, '$.state') IN ('idle','finished','failed')
                      AND (t,id) < (SELECT t,id FROM failure)
                    ORDER BY t DESC,id DESC LIMIT 1
                   )
                   OR id = (
                    SELECT id FROM events
                    WHERE node=? AND kind='outcome'
                      AND json_extract(data, '$.state') IN ('idle','finished','failed')
                    ORDER BY t DESC,id DESC LIMIT 1
                   ))
                   ORDER BY t DESC,id DESC""",
                (node, node, node, node, node, node),
            )
        )
        owner = canvas_owner(db, node)
        return list(history_rows(
            rows,
            lambda event: explanations.history_info(db, event, owner),
            lambda event: explanations.linked_tool_name(db, event, owner),
        ))
