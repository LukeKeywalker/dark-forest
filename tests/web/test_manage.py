from contextlib import closing
import io
import ipaddress
import sqlite3
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from .support import KEY, settings
from darkforest.web.database import setup
from darkforest.web.ingestion import ingest
from darkforest.web.server import Handler
from darkforest.web.snapshot import snapshot
from darkforest.web.management import manage, hidden_history
from darkforest.web.history_explanations import owning_canvas
from darkforest.web import management


class ManageTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.enter_patch(patch.object(settings, "DB", str(Path(directory.name) / "dashboard.db")))
        setup()
        self.a, self.b = ["00000000-0000-0000-0000-00000000000" + n for n in "12"]
        self.ca, self.cb = ["canvas:" + cid for cid in (self.a, self.b)]
        self.create(self.ca, conversation=self.a)
        self.create("session:owner", parent=self.ca)
        self.create(self.cb, conversation=self.b, parent="session:owner")
        self.create("agent:child", parent=self.cb)
        self.create("session:independent")
        self.call = self.enter_patch(patch.object(management, "dispatch", return_value=True))

    def enter_patch(self, mock):
        value = mock.start()
        self.addCleanup(mock.stop)
        return value

    def create(self, node, **data):
        ingest([dict(id=node + "-create", node=node, kind="create", t=1, data=data)])

    def test_bulk_partial_failure_and_replay(self):
        self.call.side_effect = [True, False]
        body = {"action": "delete", "conversations": [self.a, self.a, self.b]}
        self.assertEqual(manage(body), {"succeeded": [self.a], "failed": [self.b]})
        self.assertEqual(self.call.call_count, 1)
        setup()
        self.create("agent:late", parent="session:owner")
        view = {n["id"]: n for n in snapshot()["nodes"]}
        self.assertEqual(set(view), {self.cb, "agent:child", "session:independent"})
        self.assertNotIn("parent", view[self.cb])
        self.assertTrue(view[self.cb]["topLevelCanvas"])
        self.assertEqual(view["agent:child"]["parent"], self.cb)
        with closing(sqlite3.connect(settings.DB)) as db:
            self.assertTrue(hidden_history(db, "agent:late"))
            self.assertFalse(hidden_history(db, "agent:child"))
        self.assertEqual(manage(dict(action="delete", conversations=[self.a]))["succeeded"], [self.a])
        self.assertEqual(self.call.call_count, 1)

        self.call.side_effect = None
        self.assertEqual(manage(dict(action="delete", conversations=[self.b]))["succeeded"], [self.b])
        self.call.assert_called_with("delete", self.b)

    def test_native_archive_restore_and_delayed_metadata(self):
        from darkforest.observers.observe import canvas
        from darkforest.observers.reporter import Reporter

        data = Path(settings.DB).parent
        conversations = data / "conversations"
        convo = conversations / self.a
        convo.mkdir(parents=True)
        meta = convo / "meta.json"
        rep = Reporter(data / "queue", "unused", KEY)
        self.addCleanup(rep.db.close)

        def observe_archive(t, tags):
            meta.write_text(json.dumps({"created_at": "2026-01-01T00:00:00Z", "tags": tags}))
            os.utime(meta, (t, t))
            canvas(rep, conversations, 0)
            rows = rep.db.execute("SELECT payload FROM queue ORDER BY rowid").fetchall()
            ingest([json.loads(payload) for (payload,) in rows])
            with rep.db:
                rep.db.execute("DELETE FROM queue")

        observe_archive(90, {})
        with patch("time.time", return_value=100):
            manage(dict(action="archive", conversations=[self.a]))
        observe_archive(99, {})
        self.assertNotIn(self.ca, [n["id"] for n in snapshot()["nodes"]])
        observe_archive(101, {})
        self.assertIn(self.ca, [n["id"] for n in snapshot()["nodes"]])
        observe_archive(104, {"archived": "true", "other": "keep"})
        self.assertNotIn(self.ca, [n["id"] for n in snapshot()["nodes"]])
        observe_archive(102, {})
        self.assertNotIn(self.ca, [n["id"] for n in snapshot()["nodes"]])
        observe_archive(105, {})
        self.assertIn(self.ca, [n["id"] for n in snapshot()["nodes"]])
        with patch("time.time", return_value=106):
            manage(dict(action="delete", conversations=[self.a]))
        observe_archive(107, {})
        self.assertNotIn(self.ca, [n["id"] for n in snapshot()["nodes"]])

    def test_cycle_without_canvas_has_no_owner(self):
        self.assertIsNone(owning_canvas("session:a", {"session:a": "agent:b", "agent:b": "session:a"}.get))

    def test_invalid_requests_do_not_dispatch(self):
        for body in [
            {"action": "purge", "conversations": [self.a]},
            {"action": "archive", "conversations": [self.a, 7]},
            {"action": "archive", "conversations": [self.a, "bad"]},
            {"action": "delete", "conversations": []},
        ]:
            with self.assertRaises(ValueError):
                manage(body)
        missing = "00000000-0000-0000-0000-000000000003"
        self.assertEqual(manage(dict(action="archive", conversations=[missing]))["failed"], [missing])
        self.call.assert_not_called()

    def test_origin_reader_and_media_type_checks(self):
        payload = json.dumps(dict(action="archive", conversations=[self.a])).encode()
        def request(origin, host, client="127.0.0.1", media="application/json", headers=None):
            r = Handler.__new__(Handler)
            r.path = "/manage"
            r.client_address = (client, 42)
            r.headers = {"Origin": origin, "Host": host, "Content-Type": media, "Content-Length": str(len(payload))}
            r.headers.update(headers or {})
            r.rfile = io.BytesIO(payload)
            r.send = lambda status, *args: status
            r.send_error = lambda status: status
            return r.do_POST()
        host = "127.0.0.1:8123"
        origin = "http://" + host
        public = "https://forest.example"
        forwarded = {"X-Forwarded-Proto": "https"}
        self.assertEqual(request(origin, host), 404)
        self.enter_patch(patch.object(settings, "READ_CLIENTS", (ipaddress.ip_network("192.0.2.1/32"),)))
        self.enter_patch(patch.object(settings, "MANAGE_SOCKET", "/test/socket"))
        self.enter_patch(patch.object(settings, "PUBLIC_ORIGIN", public))
        self.assertEqual(request("https://external.test", host), 403)
        self.assertEqual(request("", host), 403)
        self.assertEqual(request(origin, "external.test"), 403)
        self.assertEqual(request(origin, host, "192.0.2.9"), 403)
        self.assertEqual(request(origin, host, media="text/plain"), 415)
        self.assertEqual(request(origin, host, headers=forwarded), 403)
        self.assertEqual(request(public, "forest.example", "192.0.2.9", headers=forwarded), 403)
        self.call.assert_not_called()
        self.assertEqual(request(public, "forest.example", "192.0.2.1", headers=forwarded), 200)
        self.call.assert_called_once_with("archive", self.a)
        self.assertEqual(request(origin, host), 200)
        self.call.assert_called_once_with("archive", self.a)
