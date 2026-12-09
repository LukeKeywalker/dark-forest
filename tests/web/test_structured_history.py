import json
import tempfile
import unittest
from unittest.mock import patch

from .support import settings
from darkforest.web.database import setup
from darkforest.web.ingestion import ingest
from darkforest.web.server import Handler
from darkforest.web.snapshot import snapshot
from darkforest.events.failure_details import REASONS


class StructuredHistoryTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        db = patch.object(settings, "DB", temp.name + "/dashboard.sqlite")
        db.start()
        self.addCleanup(db.stop)
        setup()
        self.node = "agent:child"

    def history(self, node):
        result = []
        request = Handler.__new__(Handler)
        request.path = "/history?node=" + node
        request.client_address = ("127.0.0.1", 0)
        request.headers = {"Host": "localhost"}
        request.send = lambda status, data, mime: result.append((status, json.loads(data)))
        request.do_GET()
        self.assertEqual(result[0][0], 200)
        return result[0][1]

    def event(self, event_id, timestamp, kind, **data):
        return dict(id=event_id, node=self.node, t=timestamp, kind=kind, data=data)

    def test_exact_outcome_link_survives_backfill_retry_and_reordering(self):
        first_id, retry_id = "1" * 64, "2" * 64
        reason = dict(failure_code="five_hour_limit", failure_reason=REASONS["five_hour_limit"],
                      reset_at=1796254300)
        diagnostic = self.event("specific", 200, "diagnostic", outcome_id=first_id, **reason)
        generic = self.event("generic", 250, "diagnostic", outcome_id=first_id,
                             failure_code="prompt_error", failure_reason=REASONS["prompt_error"])
        first = self.event(first_id, 100, "outcome", state="failed")
        retry = self.event(retry_id, 105, "outcome", state="failed")
        ingest([diagnostic, generic])
        self.assertEqual(self.history(self.node), [])
        wrong_node = dict(diagnostic, id="other-node", node="session:other",
                          data=dict(diagnostic["data"], outcome_id=retry_id))
        ingest([retry, wrong_node, first])
        ingest([first, generic, diagnostic])
        self.assertEqual(self.history(self.node), [
            [105, "outcome", {"state": "failed"}], [100, "outcome", {"state": "failed", **reason}],
        ])
        self.assertEqual(self.history("session:other"), [])
        self.assertNotIn("failure_reason", snapshot()["nodes"][0])
        for i in range(120):
            ingest([self.event(str(i), 400 + i, "activity", activity="reading")])
        self.assertIn([100, "outcome", {"state": "failed", **reason}], self.history(self.node))

    def test_invalid_diagnostic_data_is_rejected(self):
        data = dict(outcome_id="f" * 64, failure_code="timeout", failure_reason=REASONS["timeout"])
        for change in (
            {"failure_code": []}, {"failure_code": "other"}, {"failure_reason": "private text"},
            {"outcome_id": "an arbitrary id"}, {"reset_at": -1}, {"reset_at": float("inf")},
            {"reset_at": True}, {"reset_at": 253402300800}, {"raw": "private stack"},
        ):
            with self.subTest(change=change), self.assertRaises(ValueError):
                ingest([self.event("invalid", 100, "diagnostic", **(data | change))])
