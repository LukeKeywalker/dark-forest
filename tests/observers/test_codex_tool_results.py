import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from uuid import uuid4

from darkforest.observers.codex_tool_results import CodexToolResults


class CodexToolResultsTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        self.sid = str(uuid4())
        self.call = {"tool_call_id": "exec-" + str(uuid4())}
        self.lookup = CodexToolResults(self.home)
        self.rollout = self.home / "sessions/2026/12/03" / ("rollout-start-" + self.sid + ".jsonl")
        self.rollout.parent.mkdir(parents=True)

    def row(self, sid=None, code=2, status="failed"):
        return json.dumps({"type": "event_msg", "payload": {"type": "item_completed",
            "thread_id": sid or self.sid, "item": {"type": "CommandExecution",
            "id": self.call["tool_call_id"], "status": status, "exit_code": code,
            "aggregated_output": "private output"}}}).encode()

    def test_partial_append_and_rotation(self):
        self.rollout.touch()
        self.assertIsNone(self.lookup.lookup(self.sid, self.call))
        with self.rollout.open("ab") as stream:
            stream.write(self.row(str(uuid4())) + b"\n" + self.row(status="completed") + b"\n" + self.row()[:20])
        self.assertIsNone(self.lookup.lookup(self.sid, self.call))
        with self.rollout.open("ab") as stream:
            stream.write(self.row()[20:] + b"\n")
        self.assertEqual(self.lookup.lookup(self.sid,self.call), {"tool_name": "Terminal", "exit_code": 2})
        replacement = self.home / "replacement"
        replacement.write_bytes(self.row(code=4) + b"\n")
        os.replace(replacement,self.rollout)
        self.assertEqual(self.lookup.lookup(self.sid,self.call)["exit_code"], 4)

    def test_native_wait_duration_joins_by_call_id(self):
        row = {"type": "response_item", "payload": {"type": "function_call",
               "name": "wait_agent", "arguments": '{"timeout_ms":120000}', "call_id": "call_one"}}
        self.rollout.write_text(json.dumps(row) + "\n")
        self.assertEqual(self.lookup.wait_arguments(self.sid, "call_one"), {"timeout_ms": 120000})
        self.assertIsNone(self.lookup.wait_arguments(self.sid, "call_two"))

    def test_missing_files_and_archived_rollouts(self):
        with patch("darkforest.observers.codex_tool_results.time.monotonic", return_value=0):
            self.assertIsNone(self.lookup.lookup(self.sid,self.call))
        archive = self.home / "archived_sessions"
        archive.mkdir()
        (archive/self.rollout.name).write_bytes(self.row() + b"\n")
        with patch("darkforest.observers.codex_tool_results.time.monotonic", return_value=11):
            self.assertEqual(self.lookup.lookup(self.sid,self.call)["exit_code"], 2)
        self.assertIsNone(self.lookup.lookup("../../sessions",self.call))
        self.assertIsNone(self.lookup.lookup(self.sid,{"tool_call_id":"unknown"}))
