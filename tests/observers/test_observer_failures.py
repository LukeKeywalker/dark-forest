import json
import os
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from darkforest.observers.acp_tap import Tap
from darkforest.observers.observe import canvas, transcript
from darkforest.observers.reporter import Reporter, event_id


class FailureObserverTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        key = self.root / "key"
        key.write_text("test" * 10)
        self.rep = Reporter(self.root / "queue", "unused", key)
        self.addCleanup(self.rep.db.close)
        self.convo = self.root / "conversations" / "12345678-1234-1234-1234-123456789abc"
        (self.convo / "events").mkdir(parents=True)
        (self.convo / "meta.json").write_text(json.dumps({
            "created_at": "2026-12-02T18:00:00Z", "workspace": {"working_dir": "/example"}
        }))

    def append(self, index, kind="ConversationStateUpdateEvent", **data):
        event = {"id": str(index), "kind": kind, "timestamp": f"2026-12-02T18:00:{index:02}Z", **data}
        (self.convo / "events" / f"event-{index:04}.json").write_text(json.dumps(event))

    def drain(self):
        result = [json.loads(raw) for (raw,) in self.rep.db.execute("SELECT payload FROM queue")]
        with self.rep.db:
            self.rep.db.execute("DELETE FROM queue")
        return result

    def poll(self):
        canvas(self.rep, self.convo.parent, 0)
        return self.drain()

    def test_exact_outcome_link_survives_backfill_session_switch_and_resume(self):
        self.append(1, key="agent_state", value={"acp_session_id": "first"})
        self.append(2, key="execution_status", value="running")
        self.append(3, "ConversationErrorEvent", code="ACPPromptError",
                    detail="[-32603] Internal error: You've hit your 5-hour limit · resets 8:10pm (UTC): "
                           '{"errorKind":"rate_limit"}')
        self.append(4, key="execution_status", value="error")
        with patch("darkforest.observers.observe.track_canvas_failure"):
            original = self.poll()
        with self.rep.db:
            size, state = self.rep.checkpoint(self.convo)
            state.pop("linked_failures_v1")
            self.rep.save(self.convo, size, state)
        added = self.poll()
        self.assertEqual(len(added), 2)
        outcomes = {r["node"]: r["id"] for r in original if r["kind"] == "outcome"}
        for r in added:
            self.assertEqual(r["data"]["outcome_id"], outcomes[r["node"]])
            self.assertEqual(r["data"]["failure_code"], "five_hour_limit")
            self.assertEqual(r["data"]["reset_at"], 1796242200)
        self.assertEqual(self.poll(), [])

        self.append(5, key="execution_status", value="running")
        self.append(6, "ConversationErrorEvent", code="LLMTimeoutError")
        self.append(7, key="agent_state", value={"acp_session_id": "second"})
        self.append(8, key="execution_status", value="error")
        self.assertFalse(any("outcome_id" in r["data"] for r in self.poll()))
        # A terminal event can arrive before its diagnostic in a separate poll.
        directory = self.convo / "events"
        previous_mtime = directory.stat().st_mtime_ns
        self.append(9, "ConversationErrorEvent", code="MaxIterationsReached")
        # Two event writes can share a directory timestamp on some filesystems.
        os.utime(directory, ns=(previous_mtime, previous_mtime))
        late = self.poll()
        self.assertEqual({r["node"] for r in late}, {"canvas:" + self.convo.name, "session:second"})
        for r in late:
            self.assertEqual(r["data"]["outcome_id"], event_id(r["node"], "outcome", "8"))
            self.assertEqual(r["data"]["failure_code"], "iteration_limit")
        self.append(10, key="execution_status", value="running")
        self.append(11, "ConversationErrorEvent", code="LLMTimeoutError")
        self.append(12, key="execution_status", value="finished")
        self.append(13, key="execution_status", value="running")
        self.append(14, key="execution_status", value="error")
        self.assertFalse(any("outcome_id" in r["data"] for r in self.poll()))

    def test_acp_errors_and_mid_prompt_exit_reference_the_failed_session_only(self):
        tap = Tap(self.rep, SimpleNamespace(poll=lambda: None))
        for sid, key in [("a", 1), ("b", 2)]:
            tap.signal(True, {"id": key, "method": "session/prompt", "params": {"sessionId": sid}})
        tap.signal(False, {"id": 1, "error": {"code": -32603, "data": {"errorKind": "rate_limit"}}})
        tap.signal(False, {"id": 2, "result": {"stopReason": "end_turn"}})
        tap.outcome("c", True, exit_code=-15)
        tap.outcome("d", True, exit_code=1)
        batch = self.drain()
        outcomes = {r["node"]: r["id"] for r in batch if r["kind"] == "outcome"}
        details = {r["node"]: r["data"] for r in batch if r["kind"] == "diagnostic"}
        self.assertEqual({node: d["failure_code"] for node, d in details.items()}, {
            "session:a": "rate_limit", "session:c": "process_terminated", "session:d": "process_exit",
        })
        for node, d in details.items():
            self.assertEqual(d["outcome_id"], outcomes[node])

    def test_historical_and_live_child_failure_use_the_original_line_offset(self):
        path = self.root / "demo.jsonl"
        def append(status):
            with path.open("ab") as stream:
                stream.write(json.dumps({"type": "user", "timestamp": "2026-12-02T18:00:00Z",
                    "toolUseResult": {"agentId": "child", "status": status, "error": {"code": "ETIMEDOUT"}}
                }).encode() + b"\n")
        def poll():
            transcript(self.rep, path, "demo", "session:demo", None, self.root)
            return self.drain()
        append("completed")
        append("failed")
        original = poll()
        failure = next(r for r in original if r["kind"] == "outcome" and r["data"]["state"] == "failed")
        diagnostic = next(r for r in original if r["kind"] == "diagnostic")
        self.assertEqual(diagnostic["data"]["outcome_id"], failure["id"])
        self.assertEqual(diagnostic["data"]["failure_code"], "timeout")
        with self.rep.db:
            size, state = self.rep.checkpoint(path)
            state.pop("linked_failures_v1")
            self.rep.save(path, size, state)
        self.assertEqual(poll(), [diagnostic])
        self.assertEqual(poll(), [])


if __name__ == "__main__":
    unittest.main()
