"""Manage Canvas conversations and resolve which histories remain visible."""

import json
import socket
import sqlite3
import threading
import time
from contextlib import closing
from uuid import UUID

from . import settings
from .history_explanations import canvas_owner

manage_lock = threading.Lock()


def hidden_history(db, node):
    canvas = canvas_owner(db, node)
    return canvas and db.execute(
        "SELECT 1 FROM managed WHERE conversation=? AND action != 'active'", (canvas[7:],)
    ).fetchone()


def visible_owner(db, node):
    return None if hidden_history(db, node) else canvas_owner(db, node)


def dispatch(action, conversation):
    message = json.dumps({"action": action, "conversation": conversation}).encode() + b"\n"
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
            client.settimeout(25)
            client.connect(settings.MANAGE_SOCKET)
            client.sendall(message)
            with client.makefile("rb") as stream:
                return json.loads(stream.readline(2048)).get("ok") is True
    except (OSError, ValueError, AttributeError):
        return False


def record_action(db, cid, action, changed, event_id=None):
    # Native ties use the node field clock. A confirmed local action wins an
    # exact timestamp tie, and a confirmed deletion is terminal.
    db.execute(
        """INSERT INTO managed(conversation,action,changed,event_id) VALUES (?,?,?,?)
           ON CONFLICT(conversation) DO UPDATE SET action=excluded.action, changed=excluded.changed, event_id=excluded.event_id
           WHERE managed.action!='delete' AND (excluded.action='delete' OR excluded.changed>managed.changed
              OR (excluded.changed=managed.changed AND (excluded.event_id IS NULL OR excluded.event_id>managed.event_id)))""",
        (cid, action, changed, event_id),
    )


def manage(payload):
    if not isinstance(payload, dict) or set(payload) != {"action", "conversations"}:
        raise ValueError()
    action, ids = payload["action"], payload["conversations"]
    if action not in ("archive", "delete") or not isinstance(ids, list) or not 1 <= len(ids) <= 1000:
        raise ValueError()
    if any(not isinstance(cid, str) or str(UUID(cid)) != cid for cid in ids):
        raise ValueError()
    result = {"succeeded": [], "failed": []}
    with closing(sqlite3.connect(settings.DB, timeout=20)) as db:
        # Resolve the original selection before any parent in this batch disappears.
        eligible = set()
        for cid in set(ids):
            row = db.execute(
                "SELECT json_extract(fields,'$.parent[2]') FROM nodes WHERE node=? AND json_extract(fields,'$.conversation[2]')=?",
                ("canvas:" + cid, cid),
            ).fetchone()
            if row and (not row[0] or hidden_history(db, row[0])):
                eligible.add(cid)
        for cid in dict.fromkeys(ids):
            # Serialize conflicting requests without holding a SQLite write lock across IPC.
            with manage_lock:
                prior = db.execute("SELECT action FROM managed WHERE conversation=?", (cid,)).fetchone()
                if prior and prior[0] != "active":
                    ok = prior[0] == action
                else:
                    started = time.time()
                    ok = cid in eligible and dispatch(action, cid)
                    if ok:
                        with db:
                            record_action(db, cid, action, started)
                result["succeeded" if ok else "failed"].append(cid)
    return result
