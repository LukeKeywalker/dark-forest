import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from darkforest.observers.acp_tap import Tap
from darkforest.observers.codex_tool_results import CodexToolResults
from darkforest.observers.observe import canvas, transcript
from darkforest.observers.reporter import Reporter
from darkforest.events.tool_details import NO_GLOB_MATCH


class ToolObserverTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.key = self.root / "key"
        self.key.write_text("test" * 10)
        self.rep = Reporter(self.root / "outbox", "unused", self.key)
        self.addCleanup(lambda: self.rep.db.close())
        self.sid = "00000000-0000-4000-8000-000000000001"
        self.convo = self.root / "conversations" / "12345678-1234-1234-1234-123456789abc"
        (self.convo / "events").mkdir(parents=True)
        (self.convo / "meta.json").write_text(json.dumps({
            "created_at": "2026-12-02T18:00:00Z", "workspace": {"working_dir": "/example"}
        }))

    def append(self, index, kind, **data):
        event = {"id": str(index), "kind": kind, "timestamp": f"2026-12-02T18:00:{index:02}Z", **data}
        (self.convo / "events" / f"event-{index:04}.json").write_text(json.dumps(event))

    def drain(self):
        rows = [json.loads(raw) for (raw,) in self.rep.db.execute("SELECT payload FROM queue")]
        with self.rep.db:
            self.rep.db.execute("DELETE FROM queue")
        return rows

    def poll(self, cutoff=0):
        canvas(self.rep, self.convo.parent, cutoff)
        return self.drain()

    def test_public_activity_subjects_and_canvas_replay(self):
        tap = Tap(self.rep, SimpleNamespace(poll=lambda: None))
        tap.signal(True, {"id": 1, "method": "session/prompt", "params": {"sessionId": self.sid,
                   "prompt": [{"type": "text", "text": "Audit the import"}]}})
        def update(update_type, **fields):
            tap.signal(False, {"method": "session/update", "params": {"sessionId": self.sid,
                       "update": {"sessionUpdate": update_type, **fields}}})
        with patch.dict("os.environ", {"PROGRESS_SECONDS": "0"}):
            update("agent_thought_chunk", content={"text": "private reasoning"})
            update("agent_message_chunk", content={"text": "Found the duplicate rows. More text."})
            update("tool_call", toolCallId="t", kind="execute", rawInput={"command": "pytest -q"})
        data = [r["data"] for r in self.drain() if r["kind"] == "activity"]
        self.assertEqual([d["activity_summary"] for d in data],
                         ["Audit the import", "Found the duplicate rows.", "Command: pytest"])
        self.assertEqual(data[-1]["tool_label"], "Terminal")
        self.append(1, "ACPToolCallEvent", tool_name="Read", raw_input={"file_path":"imports.py", "offset":12})
        self.append(2, "ActionEvent", tool_name="Edit", action={"path":"imports.py", "old_string":"a", "new_string":"b"})
        first = [r for r in self.poll() if r["kind"] in {"step", "activity"}]
        self.assertEqual([(r["data"]["tool_label"], r["data"]["activity_summary"]) for r in first],
                         [("Read", "imports.py · from line 12"), ("Edit", "imports.py · replacing 1 line with 1")])
        with self.rep.db:
            size, state = self.rep.checkpoint(self.convo)
            state.pop("canvas_sources_v2")
            self.rep.save(self.convo, size, state)
        self.assertEqual(first, [r for r in self.poll() if r["kind"] in {"step", "activity"}])

    def test_transcript_activity_details_survive_checkpoint_backfill(self):
        path = self.root / "transcript.jsonl"
        events = [
            ("user", "Review the parser"),
            ("assistant", [{"type":"thinking", "thinking":"internal text"}]),
            ("assistant", [{"type":"text", "text":"The parser handles empty rows. Next sentence."}]),
            ("assistant", [{"type":"tool_use", "name":"Read", "input":{"file_path":"parser.py"}}]),
            ("assistant", [{"type":"tool_use", "name":"Edit",
                            "input":{"file_path":"parser.py", "old_string":"a", "new_string":"b"}}]),
            ("assistant", [{"type":"tool_use", "name":"Write",
                            "input":{"file_path":"notes.md", "content":"# Parser report\nDone."}}]),
        ]
        path.write_text("".join(json.dumps({"type":kind, "timestamp":f"2026-12-02T18:00:{i:02}Z",
                                           "message":{"content":blocks}}) + "\n"
                                for i, (kind, blocks) in enumerate(events)))
        def activities():
            transcript(self.rep, path, self.sid, "session:" + self.sid, None, self.root)
            return [r for r in self.drain() if r["kind"] == "activity"]
        rows = activities()
        self.assertEqual([r["data"]["activity_summary"] for r in rows],
                         ["Review the parser", "The parser handles empty rows.", "parser.py",
                          "parser.py · replacing 1 line with 1", "notes.md · 2 lines · Parser report"])
        with self.rep.db:
            size, state = self.rep.checkpoint(path)
            state.pop("activity_details_v1")
            self.rep.save(path, size, state)
        self.assertEqual(activities(), rows)
        self.assertEqual(activities(), [])

    def test_terminal_backfill_and_late_rollout_after_reporter_restart(self):
        self.append(1, "ConversationStateUpdateEvent", key="agent_state", value={"acp_session_id": self.sid})
        for i in [2, 3]:
            self.append(i, "ACPToolCallEvent", tool_kind="execute", tool_call_id=f"exec-{i}",
                        is_error=True, status="failed", content=[{"type": "terminal", "terminalId": f"exec-{i}"}])
        self.append(4, "ConversationStateUpdateEvent", key="execution_status", value="finished")
        with patch("darkforest.observers.observe.track_canvas_tool"):
            initial = self.poll()
        original_ids = [r["id"] for r in initial if r["kind"] == "tool error"]
        self.assertEqual(len(original_ids), 2)
        with self.rep.db:
            size, state = self.rep.checkpoint(self.convo)
            state.pop("tool_details_v1")
            self.rep.save(self.convo, size, state)
        untracked = self.convo.parent / "12345678-1234-1234-1234-123456789abd"
        untracked.mkdir()
        (untracked / "meta.json").write_bytes((self.convo / "meta.json").read_bytes())
        rollout = self.root / "sessions/2026/12/02" / ("rollout-example-" + self.sid + ".jsonl")
        rollout.parent.mkdir(parents=True)

        def result(i, code, output):
            with rollout.open("a") as out:
                print(json.dumps({"type": "event_msg", "payload": {"type": "item_completed",
                    "thread_id": self.sid, "item": {"type": "CommandExecution", "status": "failed",
                        "id": f"exec-{i}", "exit_code": code, "aggregated_output": output}}}), file=out)

        result(2, 1, "zsh:1: no matches found: PRIVATE_TOKEN*.sh")
        with patch("darkforest.observers.observe.codex_results", CodexToolResults(self.root)):
            early = self.poll(float("inf"))
        self.assertTrue(all(r["kind"] == "tool diagnostic" for r in early))
        self.assertEqual({r["data"]["tool_event_id"] for r in early}, set(original_ids))
        detailed = [r for r in early if "exit_code" in r["data"]]
        self.assertEqual(len(detailed), 1)
        self.assertEqual(detailed[0]["data"], {"tool_event_id": original_ids[0], "tool_name": "Terminal",
            "exit_code": 1, "tool_reason": NO_GLOB_MATCH})
        self.assertNotIn("PRIVATE_TOKEN", json.dumps(early))
        self.assertEqual(self.rep.checkpoint(untracked), (0, {}))
        self.assertEqual(self.rep.db.execute("SELECT count(*) FROM pending_tool_results").fetchone()[0], 1)
        self.rep.db.close()
        self.rep = Reporter(self.root / "outbox", "unused", self.key)
        with self.rep.db:
            self.rep.db.execute("UPDATE pending_tool_results SET next_attempt=0")
        result(3, 2, "arbitrary private output")
        with patch("darkforest.observers.observe.codex_results", CodexToolResults(self.root)):
            late = self.poll(float("inf"))
            self.assertEqual(self.poll(float("inf")), [])
        self.assertEqual(len(late), 1)
        self.assertEqual(late[0]["data"], {"tool_event_id": original_ids[1], "tool_name": "Terminal", "exit_code": 2})
        self.assertEqual(self.rep.db.execute("SELECT count(*) FROM pending_tool_results").fetchone()[0], 0)

    def test_transcript_replay_preserves_offsets_and_separates_parallel_tools(self):
        file = self.root / "demo.jsonl"
        def record(kind, blocks):
            with file.open("a") as out:
                print(json.dumps({"type": kind, "timestamp": "2026-12-02T18:00:00Z",
                                  "message": {"content": blocks}}), file=out)
        def poll():
            transcript(self.rep, file, "demo", "session:demo", None, self.root)
            return self.drain()
        record("assistant", [{"type": "tool_use", "name": name, "id": i} for name, i in [("Read", "1"), ("Bash", "2")]])
        poll()
        record("user", [{"type": "tool_result", "tool_use_id": "2", "is_error": True, "content": "Exit code 8"}])
        record("user", [{"type": "tool_result", "tool_use_id": "1", "is_error": False}])
        new = poll()
        target = next(r["id"] for r in new if r["kind"] == "tool error")
        failure = next(r for r in new if r["kind"] == "tool error")
        self.assertEqual(failure["transcript"]["output"], "Exit code 8")
        self.assertEqual(failure["source_ref"]["call_key"], failure["transcript"]["call_key"])
        detail = next(r for r in new if r["kind"] == "tool diagnostic")
        self.assertEqual(detail["data"]["tool_name"], "Bash")
        self.assertEqual(detail["data"]["tool_event_id"], target)
        self.assertEqual(detail["data"]["exit_code"], 8)
        with self.rep.db:
            offset, state = self.rep.checkpoint(file)
            state.pop("tool_details_v1")
            self.rep.save(file, offset, state)
        self.assertEqual(poll(), [detail])
        record("user", [{"type": "tool_result", "tool_use_id": str(i), "is_error": True,
                         "content": "Exit code " + str(i)} for i in (3, 4)])
        separate = [r for r in poll() if r["kind"] == "tool error"]
        self.assertEqual(len(separate), 2)
        self.assertEqual(len({r["source_ref"]["call_key"] for r in separate}), 2)
        self.assertEqual({r["transcript"]["output"] for r in separate}, {"Exit code 3", "Exit code 4"})

    def test_acp_sparse_failure_keeps_programmatic_name_and_source(self):
        tap = Tap(self.rep, SimpleNamespace(poll=lambda: None))
        tap.signal(True, {"id":1, "method":"session/prompt", "params":{"sessionId":self.sid}})
        def send(**update):
            tap.signal(False, {"method":"session/update", "params":{"sessionId":self.sid, "update":update}})
        send(sessionUpdate="tool_call", toolCallId="a", name="custom_tool")
        send(sessionUpdate="tool_call", toolCallId="b", name="other_tool")
        send(sessionUpdate="tool_call_update", toolCallId="a", status="failed")
        rows = [r for r in self.drain() if r["kind"] in {"activity","tool error"}]
        self.assertEqual(rows[-1]["source_ref"], rows[0]["source_ref"])
        self.assertNotEqual(rows[1]["source_ref"], rows[0]["source_ref"])
        error = next(r for r in rows if r["kind"] == "tool error")
        self.assertEqual(error["data"]["tool_label"], "custom_tool")
        self.assertEqual(error["source_ref"], rows[0]["source_ref"])

    def test_tap_tracks_call_name_only_on_its_session(self):
        tap = Tap(self.rep, SimpleNamespace(poll=lambda: None))
        def send(sid, update):
            tap.signal(False, {"method": "session/update", "params": {"sessionId": sid, "update": update}})
        for key, name in [(1, "Read"), (2, "Bash")]:
            sid = str(key)
            tap.signal(True, {"id": key, "method": "session/prompt", "params": {"sessionId": sid}})
            send(sid, {"sessionUpdate": "tool_call", "toolCallId": "same", "status": "pending", "title": name})
        send("1", {"sessionUpdate": "tool_call_update", "toolCallId": "same", "status": "completed"})
        send("2", {"sessionUpdate": "tool_call_update", "toolCallId": "same", "status": "failed",
                   "rawOutput": {"exit_code": 17}})
        rows = self.drain()
        error = next(r for r in rows if r["kind"] == "tool error")
        details = [r for r in rows if r["kind"] == "tool diagnostic"]
        self.assertEqual(len(details), 1)
        self.assertEqual(details[0]["node"], "session:2")
        self.assertEqual(details[0]["data"], {"tool_event_id": error["id"], "tool_name": "Bash", "exit_code": 17})
        self.assertFalse(any(r["kind"] == "outcome" for r in rows))
