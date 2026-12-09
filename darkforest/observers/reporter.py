"""Local transactional outbox with independent network delivery and heartbeats."""

from contextlib import contextmanager
import hashlib
import json
import os
import sqlite3
import threading
import time
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, Request, build_opener


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # The ingest key belongs only to the configured endpoint.


def state_dir():
    state_home = Path(os.getenv("XDG_STATE_HOME") or Path.home() / ".local/state")
    return Path(os.getenv("DARKFOREST_STATE_DIR") or state_home / "dark-forest").expanduser()


def ingest_url():
    return os.environ.get("DARKFOREST_INGEST_URL") or "http://127.0.0.1:8765/ingest"


def event_id(node, kind, source):
    return hashlib.sha256((node + "\0" + kind + "\0" + source).encode()).hexdigest()


def tool_call_key(node, call_id):
    if node and isinstance(call_id, str) and 0 < len(call_id) <= 512:
        return event_id(node, "tool call", call_id)
    return None


class Reporter:
    def __init__(self, path, endpoint, key):
        self.key = Path(key).expanduser().read_text().strip()
        self.opener = build_opener(NoRedirect())
        self.db = sqlite3.connect(path, timeout=20, check_same_thread=False)
        self.lock = threading.RLock()
        self.db.executescript("""PRAGMA journal_mode=WAL;
            CREATE TABLE IF NOT EXISTS queue(id TEXT PRIMARY KEY, payload TEXT);
            CREATE TABLE IF NOT EXISTS rejected(id TEXT PRIMARY KEY, payload TEXT, status INTEGER);
            CREATE TABLE IF NOT EXISTS offsets(path TEXT PRIMARY KEY, size INTEGER, state TEXT);
            CREATE TABLE IF NOT EXISTS pending_tool_results(
                path TEXT PRIMARY KEY, root TEXT NOT NULL, node TEXT NOT NULL, sid TEXT NOT NULL,
                next_attempt REAL NOT NULL, delay INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS tool_retry ON pending_tool_results(root, next_attempt);
        """)
        self.endpoint = endpoint
        self.live = {}
        self._source = threading.local()
        self.interval = float(os.environ.get("HEARTBEAT_SECONDS", "15"))

    @contextmanager
    def source(self, reference):
        prior = getattr(self._source, "reference", None)
        self._source.reference = reference
        try:
            yield
        finally:
            self._source.reference = prior

    def emit(self, node, t, kind, source, *, transcript=None, **data):
        eid = event_id(node, kind, source)
        payload = dict(id=eid, node=node, t=t, kind=kind, data=data)
        if transcript:
            payload["transcript"] = transcript
        reference = getattr(self._source, "reference", None)
        if reference and kind not in {"heartbeat", "tool diagnostic", "wait timing"} and "outcome_id" not in data:
            payload["source_ref"] = reference
        self.db.execute(
            """INSERT INTO queue VALUES(?,?) ON CONFLICT(id) DO UPDATE SET payload=json_patch(queue.payload,excluded.payload)
               WHERE (json_type(queue.payload,'$.transcript') IS NULL AND json_type(excluded.payload,'$.transcript')='object')
                  OR (json_type(queue.payload,'$.source_ref') IS NULL
                 AND json_type(excluded.payload,'$.source_ref')='object')
                  OR (json_type(queue.payload,'$.data.activity_summary') IS NULL
                      AND json_type(excluded.payload,'$.data.activity_summary')='text')
                  OR (json_type(queue.payload,'$.data.tool_label') IS NULL
                      AND json_type(excluded.payload,'$.data.tool_label')='text')""", (eid, json.dumps(payload))
        )

    def failure(self, node, t, outcome_source, evidence_source, details):
        outcome = event_id(node, "outcome", outcome_source)
        self.emit(node, t, "diagnostic", "failure-v1:" + outcome + ":" + evidence_source,
                  outcome_id=outcome, **details)

    def tool_diagnostic(self, node, t, source, details, origin="direct"):
        target = event_id(node, "tool error", source)
        self.emit(node, t, "tool diagnostic", "tool-v1:" + origin + ":" + target,
                  tool_event_id=target, **details)

    def start(self):
        for target in [self.delivery, self.beats]:
            threading.Thread(target=target, daemon=True).start()

    def delivery(self):
        delay = 1
        batch_size = 100
        while True:
            with self.lock:
                rows = list(
                    self.db.execute(
                        "SELECT id,payload FROM queue ORDER BY rowid LIMIT ?",
                        (batch_size,),
                    )
                )
            if not rows:
                time.sleep(0.5)
                continue
            try:
                req = Request(
                    self.endpoint,
                    data=("[" + ",".join(r[1] for r in rows) + "]").encode(),
                    headers={
                        "Authorization": "Bearer " + self.key,
                        "Content-Type": "application/json",
                    },
                )
                with self.opener.open(req, timeout=5) as response:
                    if response.status != 204:
                        raise ValueError()
                with self.lock, self.db:
                    self.db.executemany(
                        "DELETE FROM queue WHERE id=? AND payload=?", rows
                    )
                delay = 1
                batch_size = 100
            except HTTPError as exc:
                if exc.code in {400, 413}:
                    if len(rows) > 1:
                        batch_size = max(1, len(rows) // 2)
                    else:
                        with self.lock, self.db:
                            self.db.execute(
                                "INSERT OR REPLACE INTO rejected VALUES(?,?,?)",
                                (*rows[0], exc.code),
                            )
                            self.db.execute(
                                "DELETE FROM queue WHERE id=?", (rows[0][0],)
                            )
                        batch_size = 100
                    continue
                time.sleep(delay)
                delay = min(30, delay * 2)
            except (OSError, ValueError):
                time.sleep(delay)
                delay = min(30, delay * 2)

    def beats(self):
        while True:
            with self.lock:
                items = list(self.live.items())
            for node, probe in items:
                try:
                    if probe():
                        t = time.time()
                        with self.lock, self.db:
                            self.emit(node, t, "heartbeat", str(t), contact=t)
                except (ValueError, OSError, KeyError):
                    pass
            time.sleep(self.interval)

    def checkpoint(self, path):
        row = self.db.execute(
            "SELECT size,state FROM offsets WHERE path=?", (str(path),)
        ).fetchone()
        return (row[0], json.loads(row[1])) if row else (0, {})

    def save(self, path, size, state):
        self.db.execute(
            "INSERT OR REPLACE INTO offsets VALUES(?,?,?)",
            (str(path), size, json.dumps(state)),
        )
