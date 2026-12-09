import unittest

from . import test_structured_history
from darkforest.web.ingestion import ingest
from darkforest.web.snapshot import snapshot


class ToolHistoryTests(unittest.TestCase):
    setUp = test_structured_history.StructuredHistoryTests.setUp
    history = test_structured_history.StructuredHistoryTests.history
    event = test_structured_history.StructuredHistoryTests.event

    def test_only_the_exact_tool_event_is_enriched_in_history(self):
        tool_id, other_id, outcome_id = "1" * 64, "2" * 64, "3" * 64
        details = dict(tool_name="Bash", tool_reason="Permission denied.", exit_code=126)
        diagnostic = self.event("diagnostic", 101, "tool diagnostic", tool_event_id=tool_id,
                                tool_name="Bash", tool_reason="Permission denied.")
        ingest([diagnostic])
        self.assertEqual(self.history(self.node), [])
        self.assertEqual(snapshot()["nodes"], [])
        failed_tool = self.event(tool_id, 99, "tool error", activity="tool")
        ordinary_error = self.event(other_id, 99, "tool error", activity="reading")
        run = self.event(outcome_id, 100, "outcome", state="finished")
        wrong_kind = self.event("wrong-kind", 100, "tool diagnostic", tool_event_id=outcome_id, **details)
        wrong_node = dict(self.event("wrong-node", 100, "tool diagnostic", tool_event_id=other_id, **details),
                          node="session:other")
        wrapper = self.event("wrapper", 102, "tool diagnostic", tool_event_id=tool_id,
                             tool_name="Unknown tool", tool_reason="The command returned a nonzero exit code.",
                             exit_code=126)
        ingest([run, wrong_node, failed_tool, ordinary_error, wrong_kind, wrapper])
        ingest([diagnostic, failed_tool])
        ingest([self.event(str(i), 200 + i, "activity", activity="reading") for i in range(120)])
        history = self.history(self.node)
        self.assertIn([99, "tool error", {"activity": "tool", **details}], history)
        self.assertIn([99, "tool error", {"activity": "reading"}], history)
        self.assertIn([100, "outcome", {"state": "finished"}], history)
        self.assertNotIn("tool diagnostic", [row[1] for row in history])
        self.assertEqual(self.history("session:other"), [])
        nodes = snapshot()["nodes"]
        self.assertEqual(len(nodes), 1)
        self.assertEqual(nodes[0]["state"], "finished")
        self.assertNotIn("tool_reason", nodes[0])

    def test_rejects_private_or_malformed_tool_details(self):
        data = {"tool_name": "Bash", "tool_event_id": "f" * 64}
        for change in (
            {"tool_name": "arbitrary private command"}, {"tool_name": []}, {"tool_reason": "raw stderr"},
            {"tool_event_id": "z" * 64}, {"exit_code": True}, {"exit_code": 256}, {"exit_code": -256},
            {"exit_code": "1"}, {"path": "/private/file"}, {"state": "failed"},
        ):
            with self.subTest(change=change), self.assertRaises(ValueError):
                ingest([self.event("invalid", 100, "tool diagnostic", **(data | change))])
        with self.assertRaises(ValueError):
            ingest([self.event("wrong-kind", 102, "tool error", **data)])
