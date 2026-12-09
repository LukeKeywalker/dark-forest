import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from .support import KEY, settings
from darkforest.web.database import setup
from darkforest.web.ingestion import ingest
from darkforest.web.server import Handler
from darkforest.web.snapshot import snapshot
from darkforest.observers.observe import canvas
from darkforest.observers.reporter import Reporter


class DashboardTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        database = patch.object(settings, "DB", self.temp.name + "/state.sqlite")
        database.start()
        self.addCleanup(database.stop)
        setup()
        self.node = "session:example"

    def event(self, key, t, kind, **data):
        return {"id": key, "node": self.node, "t": t, "kind": kind, "data": data}

    def view(self, now):
        with patch("time.time", return_value=now):
            return snapshot()["nodes"][0]

    def history(self, node):
        response = []
        request = Handler.__new__(Handler)
        request.path = "/history?node=" + node
        request.client_address = ("127.0.0.1", 0)
        request.headers = {"Host": "localhost"}
        request.send = lambda status, data, mime: response.append((status, data))
        request.do_GET()
        self.assertEqual(response[0][0], 200)
        return json.loads(response[0][1])

    def test_reported_wait_deadlines_and_replayed_completions(self):
        def timing(call, t, start, **duration):
            return self.event(call + str(t), t, "wait timing", call=call * 64,
                              related="f" * 64, start=start, **duration)
        ingest([self.event("turn", 100, "turn", state="running"),
                       timing("a", 220, True, timeout_ms=120000)])
        self.assertEqual(self.view(399)["badge"], "")
        self.assertEqual(self.view(400)["badge"], "stale")
        ingest([timing("b", 290, False), timing("b", 230, True, timeout_ms=600000)])
        self.assertEqual(self.view(400)["badge"], "stale")
        ingest([timing("a", 250, False)])
        self.assertEqual(self.view(349)["badge"], "")
        self.assertEqual(self.view(350)["badge"], "stale")
        ingest([timing("c", 360, True)])
        self.assertNotEqual(self.view(419)["badge"], "stale")
        self.assertEqual(self.view(420)["badge"], "stale")
        ingest([timing("d", 430, True, timeout_ms=600000),
                       self.event("next", 440, "turn", state="running")])
        self.assertEqual(self.view(500)["badge"], "stale")

    def test_diagnostics_are_scoped_to_history_and_keep_turn_boundaries(self):
        reason = "The agent connection closed before the turn finished."
        diagnostic = self.event("diagnostic", 101, "diagnostic", failure_reason=reason)
        ingest([diagnostic])
        self.assertEqual(snapshot()["nodes"], [])
        for invalid in (
            self.event("private", 101, "diagnostic", failure_reason="private command"),
            self.event("mixed", 101, "diagnostic", failure_reason=reason, state="failed"),
            self.event("outcome", 101, "outcome", failure_reason=reason, state="failed"),
            {**diagnostic, "node": "agent:child"},
        ):
            with self.assertRaises(ValueError):
                ingest([invalid])
        events = [
            self.event("begin", 100, "turn", state="running"),
            self.event("exit", 102, "outcome", state="failed"),
            *(
                self.event(str(t), t, "activity", activity="reading")
                for t in range(103, 210)
            ),
        ]
        ingest(events)
        history = self.history(self.node)
        self.assertIn([101, "diagnostic", {"failure_reason": reason}], history)
        self.assertIn([100, "turn", {"state": "running"}], history)
        self.assertIn([102, "outcome", {"state": "failed"}], history)
        self.assertEqual(self.history("session:unrelated"), [])
        self.assertNotIn("failure_reason", self.view(209))
        ingest(
            [
                self.event("retry", 210, "turn", state="running"),
                self.event("retry-failure", 211, "outcome", state="failed"),
                self.event("late-summary", 212, "outcome", state="finished"),
                *(
                    self.event(str(t), t, "activity", activity="reading")
                    for t in range(213, 320)
                ),
            ]
        )
        history = self.history(self.node)
        self.assertLess(
            history.index([210, "turn", {"state": "running"}]),
            history.index([101, "diagnostic", {"failure_reason": reason}]),
        )
        self.assertIn([211, "outcome", {"state": "failed"}], history)
        self.assertIn([102, "outcome", {"state": "failed"}], history)
        self.assertIn([212, "outcome", {"state": "finished"}], history)
        self.assertNotIn([100, "turn", {"state": "running"}], history)

    def test_canvas_diagnostic_backfill_and_live_session_linkage(self):
        root_dir = Path(self.temp.name)
        conversations = root_dir / "conversations"
        convo = conversations / "10000000-0000-0000-0000-000000000001"
        events = convo / "events"
        events.mkdir(parents=True)
        (convo / "meta.json").write_text(
            json.dumps({
                "created_at": "2026-01-01T00:00:00Z",
                "workspace": {"working_dir": "/test/example"},
            })
        )
        rep = Reporter(root_dir / "queue", "unused", KEY)
        self.addCleanup(rep.db.close)
        diag = {
            "kind": "ConversationErrorEvent",
            "code": "ACPPromptError",
            "detail": "Connection closed",
            "private": "do not publish this value",
        }

        def append(n, kind="ConversationStateUpdateEvent", **event):
            (events / f"event-{n:05}.json").write_text(
                json.dumps({
                    "id": str(n),
                    "timestamp": f"2026-01-01T00:00:{n:02}Z",
                    "kind": kind,
                    **event,
                })
            )

        def queued():
            return [
                json.loads(raw) for (raw,) in rep.db.execute(
                    "SELECT payload FROM queue ORDER BY rowid"
                )
            ]

        def drain():
            result = queued()
            ingest(result)
            with rep.db:
                rep.db.execute("DELETE FROM queue")
            return result

        append(1, key="agent_state", value={"acp_session_id": "first"})
        append(2, key="execution_status", value="running")
        append(3, **diag)
        append(4, key="execution_status", value="error")
        append(5, key="agent_state", value={"acp_session_id": "second"})
        append(6, key="execution_status", value="running")
        append(7, **{**diag, "detail": "Connection closed and a private command"})
        append(8, key="execution_status", value="finished")
        append(9, **{**diag, "code": "AnUnknownErrorCode"})
        with patch("darkforest.observers.observe.canvas_diagnostic"):
            canvas(rep, conversations, 0)
        regular = drain()
        with rep.db:
            old, state = rep.checkpoint(convo)
            state.pop("diagnostics_checked")
            rep.save(convo, old, state)
        canvas(rep, conversations, old / 1e9 + 1)
        self.assertEqual(queued(), [])
        canvas(rep, conversations, 0)
        backfill = drain()
        self.assertEqual(rep.checkpoint(convo)[0], old)
        self.assertEqual(rep.checkpoint(convo)[1]["last"], state["last"])
        self.assertEqual(
            [e["node"] for e in backfill],
            ["canvas:" + convo.name, "session:first",
             "canvas:" + convo.name, "session:second"],
        )
        self.assertTrue(all(e["kind"] == "diagnostic" for e in backfill))
        self.assertEqual(
            backfill[-1]["data"],
            {"failure_reason": "The agent reported an error while processing the prompt."},
        )
        canvas(rep, conversations, 0)
        self.assertEqual(queued(), [])
        append(10, key="execution_status", value="running")
        append(11, **{**diag, "detail": "  The CONNECTION   was CLOSED.  "})
        canvas(rep, conversations, 0)
        live = drain()
        diagnostic_nodes = [e["node"] for e in live if e["kind"] == "diagnostic"]
        self.assertEqual(diagnostic_nodes, ["canvas:" + convo.name, "session:second"])
        self.assertEqual(
            live[-1]["data"],
            {"failure_reason": "The agent connection closed before the turn finished."},
        )
        nodes = {e["id"]: e for e in snapshot()["nodes"]}
        self.assertEqual(nodes["session:second"]["state"], "running")
        self.assertEqual(nodes["session:first"]["state"], "failed")
        ingest(regular + backfill + live)
        self.assertEqual(snapshot()["version"], len(regular + backfill + live))

    def test_disconnect_stall_wait_and_failure(self):
        ingest(
            [
                self.event("begin", 100, "turn", progress=100, state="running"),
                self.event("beat", 115, "heartbeat", contact=115),
            ]
        )
        self.assertEqual(self.view(176)["badge"], "stale")
        ingest([self.event("newbeat", 400, "heartbeat", contact=400)])
        self.assertEqual(self.view(401)["badge"], "possibly hung")
        ingest(
            [
                self.event(
                    "permission", 402, "activity", state="waiting", progress=402
                ),
                self.event("beat2", 703, "heartbeat", contact=703),
            ]
        )
        self.assertEqual(self.view(704)["badge"], "")
        ingest(
            [self.event("exit", 705, "outcome", state="failed", activity="idle")]
        )
        self.assertEqual(self.view(900)["badge"], "confirmed error")

    def test_restart_replay_and_recovery(self):
        start = self.event("begin", 100, "turn", state="running", progress=100)
        end = self.event("end", 110, "outcome", state="finished", progress=110)
        err = self.event("tool", 104, "tool error", progress=104)
        ingest([end, err, start])
        setup()
        ingest([start, err, end])
        self.assertEqual(snapshot()["version"], 3)
        self.assertEqual(self.view(500)["state"], "finished")
        self.assertEqual(self.view(500)["progress"], 110)
        self.assertEqual(self.view(500)["badge"], "")
        ingest(
            [self.event("resumed", 600, "turn", state="running", progress=600)]
        )
        self.assertEqual(len(snapshot()["nodes"]), 1)
        self.assertEqual(self.view(600)["state"], "running")

    def test_confirmed_exit_survives_late_summary_until_resume(self):
        ingest(
            [
                self.event("turn", 100, "turn", state="running"),
                self.event("exit", 110, "outcome", state="failed"),
                self.event("summary", 111, "outcome", state="finished"),
            ]
        )
        self.assertEqual(self.view(200)["badge"], "confirmed error")
        ingest([self.event("next", 300, "turn", state="running", progress=300)])
        self.assertEqual(self.view(301)["badge"], "")

    def test_outbox_survives_process_loss(self):
        path = Path(self.temp.name) / "queue"
        rep = Reporter(path, "unused", KEY)
        with rep.db:
            rep.emit(self.node, 123, "turn", "original", state="running")
        rep.db.close()
        rep = Reporter(path, "unused", KEY)
        with rep.db:
            rep.emit(self.node, 123, "turn", "original", state="running")
        rows = rep.db.execute("SELECT payload FROM queue").fetchall()
        self.assertEqual(len(rows), 1)
        import json

        self.assertEqual(json.loads(rows[0][0])["t"], 123)
        rep.db.close()


if __name__ == "__main__":
    unittest.main()
