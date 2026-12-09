import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch
from uuid import uuid4

from .support import settings
from darkforest.host import explain_canvas as adapter
from darkforest.web import history_explanations as jobs
from darkforest.observers.observe import canvas_reference, transcript_reference
from darkforest.observers.reporter import tool_call_key
from darkforest.web.database import setup
from darkforest.web.ingestion import ingest
from darkforest.web.server import Handler
from darkforest.web.management import visible_owner, record_action


class ExplanationTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        db = patch.object(settings, "DB", str(Path(temp.name) / "forest.db"))
        db.start()
        self.addCleanup(db.stop)
        setup()
        self.cid = str(uuid4())
        self.node = "canvas:" + self.cid
        self.ref = dict(conversation_id=self.cid, event_id=str(uuid4()))
        self.helper = "agent:sid:helper"
        self.post("root", self.node, "create", {"conversation": self.cid})
        self.post("helper", self.helper, "create", {"parent": self.node})

    def post(self, key, node, kind, data, ref=None):
        event = dict(id=key, node=node, t=1, kind=kind, data=data)
        if ref is not None:
            event["source_ref"] = ref
        ingest([event])

    def test_history_enrichment_survives_replay_and_token_statistics(self):
        base = {"activity": "reading"}
        detail = {**base, "activity_summary": "report.py", "tool_label": "Read"}
        for data in (base, detail, base):
            self.post("read", self.helper, "activity", data)
        ingest([dict(id=f"usage-{i}", node=self.helper, t=2+i, kind="usage",
                            data={"input":i, "output":i}) for i in range(120)])
        request = Handler.__new__(Handler)
        request.path = "/history?node=" + self.helper
        request.client_address = ("127.0.0.1", 0)
        request.headers = {"Host": "localhost"}
        rows = []
        request.send = lambda status, data, mime: rows.extend(json.loads(data))
        request.do_GET()
        self.assertEqual({row[1] for row in rows}, {"activity", "create"})
        self.assertEqual(next(row[2] for row in rows if row[1] == "activity"), detail)
        with closing(sqlite3.connect(settings.DB)) as db:
            fields = json.loads(db.execute("SELECT fields FROM nodes WHERE node=?", (self.helper,)).fetchone()[0])
            self.assertEqual(fields["output"][2], 119)
            self.assertNotIn("activity_summary", fields)

    def test_failure_fallback_is_bound_to_call_and_owner(self):
        key = tool_call_key("session:sid", "tool-7")
        ref = {"scope":"tool", "call_key":key}
        evidence = {"call_key":key, "tool":"Bash", "input":"pytest", "output":"Exit code 1",
                    "findings":[], "is_command":True}
        eid = "e"*64
        sample = dict(id=eid, node=self.helper, t=2, kind="tool error", data={"progress":2},
                      source_ref=ref, transcript=evidence)
        ingest([sample, sample])
        with closing(sqlite3.connect(settings.DB)) as db:
            bound = jobs.resolve(db, eid, self.node)
            self.assertEqual(bound["scope"], "transcript")
            self.assertIsNone(jobs.resolve(db, eid, "canvas:" + str(uuid4())))
            packet, _, tags = adapter.source_packet(None, bound, {"kind":"tool error"}, evidence)
            self.assertEqual(packet["output"]["claude_transcript_excerpt"], "Exit code 1")
            self.assertEqual(tags["commandformat"], "excerpt")
            self.post("acp", self.helper, "tool error", {"progress":1}, ref)
            self.assertEqual(jobs.resolve(db, "acp", self.node), bound)
            self.post("other", self.helper, "tool error", {"progress":1},
                      {"scope":"tool","call_key":tool_call_key("session:sid","other")})
            self.assertIsNone(jobs.resolve(db, "other", self.node))
            self.post("canvas-call", self.node, "activity", {"activity":"tool","tool_label":"Bash"}, {**self.ref,"call_key":key})
            self.assertEqual(jobs.linked_tool_name(db, "acp", self.node), "Bash")
            self.assertIsNone(jobs.linked_tool_name(db, "acp", "canvas:" + str(uuid4())))
            linked = jobs.resolve(db, "acp", self.node)
            self.assertEqual(linked["event_id"], self.ref["event_id"])
            self.assertEqual(linked["transcript_event"], eid)
            # A legacy call ID reused in two failure rows can still identify its own row.
            ingest([{**sample, "id":"a"*64}])
            self.assertEqual(jobs.resolve(db, eid, self.node)["transcript_event"], eid)
            self.assertNotIn("transcript_event", jobs.resolve(db, "acp", self.node))

    def test_ingest_replay_scoped_helper_lookup_and_durable_job(self):
        key = tool_call_key("session:sid", "call-abc")
        self.post("child", self.helper, "activity", {"activity":"reading"}, {"scope":"helper","call_key":key})
        with closing(sqlite3.connect(settings.DB)) as db:
            self.assertIsNone(jobs.resolve(db, "child", self.node))
            self.post("tool", self.node, "activity", {"activity":"tool"})
            for _ in range(2):
                self.post("tool", self.node, "activity", {"activity":"tool"}, {**self.ref,"call_key":key})
            self.assertEqual(jobs.resolve(db, "child", self.node), {**self.ref, "scope":"helper"})
            self.assertIsNone(jobs.resolve(db, "child", "canvas:" + str(uuid4())))
            with self.assertRaises(ValueError):
                self.post("tool", self.node, "activity", {"activity":"tool"}, {**self.ref,"event_id":"other"})
            with db:
                first = jobs.request_job(db, self.helper, "child", self.node, start=True)
                self.assertEqual(jobs.request_job(db, self.helper, "child", self.node, start=True), first)
                self.assertIsNone(jobs.request_job(db, self.node, "child", self.node, start=True))
            report = {"summary":"Read a record.", "input":"A record ID.", "output":"One field.",
                      "warnings":[{"kind":"email_address","location":"output"}]}
            with patch.object(jobs, "exchange", return_value={"status":"ready","report":report}) as host:
                jobs.process_one(settings.DB, "socket", visible_owner)
                self.assertEqual(host.call_args.args[1]["run"], first["conversation_id"])
            setup()
            meta = jobs.history_info(db, "child", self.node)
            self.assertEqual((meta["status"], meta["warning_count"]), ("ready", 1))
            self.assertEqual(jobs.request_job(db, self.helper, "child", self.node)["report"], report)
            ingest([dict(id=f"later-{i}", node=self.helper, t=2+i, kind="activity",
                                data={"activity":"writing"}) for i in range(110)])
            request = Handler.__new__(Handler)
            request.path = "/history?node=" + self.helper
            request.client_address = ("127.0.0.1", 0)
            request.headers = {"Host": "localhost"}
            rows = []
            request.send = lambda status, data, mime: rows.extend(json.loads(data))
            request.do_GET()
            self.assertTrue(any(len(row) > 3 and row[3]["warning_count"] == 1 for row in rows))
            with db:
                record_action(db, self.cid, "archive", 2)
            self.assertIsNone(jobs.request_job(db, self.helper, "child", visible_owner(db, self.helper)))

    def test_turn_boundaries_and_tool_correlation(self):
        turn, calls = {}, {}
        def ref(kind, event_id, **kwargs):
            return canvas_reference(self.node, "session:sid", dict(kind=kind, id=event_id, **kwargs), turn, calls)
        ref("MessageEvent", "prompt1", source="user")
        ref("MessageEvent", "answer1", source="agent")
        final = ref("ConversationStateUpdateEvent", "done1", key="execution_status", value="finished")
        self.assertEqual([final["input_event_id"],final["output_event_id"]], ["prompt1","answer1"])
        ref("MessageEvent", "prompt2", source="user")
        self.assertNotIn("output_event_id", ref("ConversationStateUpdateEvent", "start2", key="execution_status"))
        ref("ACPToolCallEvent","tool1",tool_call_id="call1",raw_input={"path":"/tmp/test"})
        result = ref("ACPToolCallEvent","tool2",tool_call_id="call1",status="completed")
        self.assertEqual(result["input_event_id"], "tool1")
        nested = transcript_reference({"message":{"content":[{"type":"tool_use","id":"call1"}]}}, "sid", "parent")
        self.assertEqual(nested["call_key"], result["call_key"])
        self.assertEqual(nested["helper_key"], tool_call_key("session:sid", "parent"))
        self.assertIsNone(transcript_reference({}, "sid", None))

    def test_source_validation(self):
        for bad in [{**self.ref, "event_id":"../events"}, {**self.ref, "conversation_id":str(uuid4())},
                    {**self.ref, "url":"https://example.invalid"}, {"scope":"helper", "call_key":"secret"}]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                self.post("bad", self.node, "activity", {"activity":"tool"}, bad)

    @patch.dict("os.environ", {"DARKFOREST_ENABLE_EXPLANATIONS": "1", "DARKFOREST_EXPLAINER_MODEL": "test-model",
                               "DARKFOREST_EXPLAINER_PROFILE": "review-agent", "DARKFOREST_EXPLAINER_WORKSPACE": "/fixtures/review"})
    def test_openhands_request_only_contains_redacted_selected_evidence(self):
        calls = []
        cid, event_id = self.cid, self.ref["event_id"]
        raw_key = "synthetic_value_for_test"
        run = str(uuid4())
        source = {"id":event_id, "kind":"ACPToolCallEvent", "status":"completed",
                  "raw_input":{"api_key":raw_key}, "raw_output":"sent to test@example.invalid"}
        class API:
            info = None
            def profile(self, name):
                self.name = name
                return {"id":"profile-id", **adapter.profile_config("test-model")}
            def request(self, method, path, data=None, **kw):
                calls.append((method,path,data))
                if path == "/api/conversations/" + run:
                    return self.info
                if path.endswith("/events/" + event_id):
                    return source
                if path == "/api/conversations":
                    self.info = {"execution_status":"finished","tags":data["tags"]}
                    return {"id":run}
                if path.endswith("/agent_final_response"):
                    return {"response":json.dumps({"summary":"Sent a notice.", "input":"A redacted credential.",
                                                   "output":"A confirmation.","warnings":[]})}
                raise AssertionError(path)
        api = API()
        req = {"ref":{**self.ref,"scope":"event"}, "step":{"kind":"tool result"}, "run":run}
        self.assertEqual(adapter.explain(api, req)["status"], "pending")
        created = calls[-1][2]
        self.assertEqual(api.name, "review-agent")
        self.assertEqual(created["agent_profile_id"], "profile-id")
        self.assertEqual(created["workspace"]["working_dir"], "/fixtures/review")
        self.assertEqual(created["conversation_id"], run)
        self.assertNotIn(raw_key, json.dumps(created))
        self.assertNotIn("test@example.invalid", json.dumps(created))
        report = adapter.explain(api, req)["report"]
        self.assertEqual({(w["kind"], w["location"]) for w in report["warnings"]},
                         {("api_key","input"),("email_address","output")})
        self.assertEqual(sum(m == "POST" for m,_,_ in calls), 1)
        api.info["tags"]["sourceevent"] = "different"
        with self.assertRaises(ValueError):
            adapter.explain(api, req)

    def test_malformed_report_is_never_a_clean_scan(self):
        for text in ["not JSON", '{"summary":"done","input":"a","output":"b"}',
                     '{"summary":"s","input":"i","output":"o","warnings":[{"kind":"raw value","location":"input"}]}']:
            with self.assertRaises(ValueError):
                adapter.parse_report(text, set())

    def test_exact_terminal_quote_and_separate_risk_assessment(self):
        from unittest.mock import Mock
        ref = {**self.ref, "scope":"event"}
        command = "  printf '%s\\n'  'operator@example.invalid'\n\tpwd\n"
        source = {"id":ref["event_id"], "kind":"ACPToolCallEvent", "tool_kind":"execute",
                  "title":"Pretty title", "status":"completed", "raw_input":{"command":command}}
        api = Mock()
        api.request.return_value = source
        packet, found, tags = adapter.source_packet(api, ref, {"kind":"activity"})
        self.assertIn(("email_address","input"), found)
        self.assertNotIn("operator@example.invalid", json.dumps(packet))
        model = {"summary":"Ran a command.", "input":"Two shell operations.", "output":"A path.",
                 "warnings":[], "command_review":{"verdict":"potentially_malicious",
                 "reason":"The operation could expose private data."}}
        report = adapter.parse_report(json.dumps(model), found, tags)
        self.assertEqual(report["command_review"]["verdict"], "potentially_malicious")
        self.assertNotIn(command, json.dumps(report))
        request = {"ref":ref, "digest":report["command_review"]["digest"]}
        self.assertEqual(adapter.command_quote(api, request), {"status":"ready","format":"shell","value":command})
        source["raw_input"]["command"] += " "
        self.assertEqual(adapter.command_quote(api, request)["status"], "unavailable")

    def test_linked_native_action_and_acp_arguments(self):
        from unittest.mock import Mock
        args = ["printf", "%s", "space and 'quotes'", ""]
        action = {"id":"act", "kind":"ActionEvent","tool_name":"terminal",
                  "tool_call":{"function":{"arguments":json.dumps({"cmd":args})}}}
        obs = {"id":"result","kind":"ObservationEvent","tool_name":"terminal","action_id":"act"}
        api = Mock()
        self.assertEqual(adapter.terminal_command(api, self.ref, obs, {"input":action}), ("argv",args))
        obs["action_id"] = "another"
        self.assertEqual(adapter.terminal_command(api, self.ref, obs, {"input":action}), ("unavailable",None))
        acp = {"kind":"ACPToolCallEvent","tool_kind":"execute","tool_call_id":"exact"}
        api.request.side_effect = [
            {"items":[{**acp,"tool_call_id":"different","raw_input":{"command":"unrelated"}}], "next_page_id":"two"},
            {"items":[{**acp,"raw_input":{"command":"  pwd\n"}}]},
        ]
        self.assertEqual(adapter.terminal_command(api,self.ref,acp,{}), ("shell","  pwd\n"))
        self.assertIn("page_id=two", api.request.call_args.args[1])
        for event in [{"kind":"MessageEvent","raw_input":{"command":"pwd"}},
                      {"kind":"ActionEvent","tool_name":"file_editor","action":{"command":"view"}}]:
            self.assertIsNone(adapter.terminal_command(api,self.ref,event,{}))

    def test_risk_is_inconclusive_for_unavailable_or_partial_evidence(self):
        base = {"summary":"An invocation.", "input":"A command.", "output":"None.", "warnings":[]}
        tags = {"reviewversion":"2","commandformat":"shell","commanddigest":"d"*64}
        for proposed in [None, {"verdict":[],"reason":"invalid"}]:
            obj = adapter.parse_report(json.dumps({**base,"command_review":proposed}), set(), tags)
            self.assertEqual(obj["command_review"]["verdict"], "inconclusive")
        text = json.dumps({**base,"command_review":{"verdict":"no_indicators","reason":"Only reads metadata."}})
        for partial in [{"commandclipped":"true"},{"commandformat":"unavailable"}]:
            self.assertEqual(adapter.parse_report(text,set(),{**tags,**partial})["command_review"]["verdict"],
                             "inconclusive")
        self.assertEqual(adapter.parse_report(text,set(),tags)["command_review"]["verdict"], "no_indicators")
        self.assertIsNone(adapter.parse_report(text,set(),{"reviewversion":"2"})["command_review"])

    def test_legacy_report_refresh_and_authorized_quote(self):
        self.post("terminal",self.node,"activity",{"activity":"tool"},self.ref)
        with closing(sqlite3.connect(settings.DB)) as db, db:
            args = (db,self.node,"terminal",self.node)
            old_run = jobs.request_job(*args,start=True)["conversation_id"]
            db.execute("UPDATE explanations SET status='ready',report=?", (json.dumps({"warnings":[]}),))
            self.assertTrue(jobs.request_job(*args)["needs_review"])
            started = jobs.request_job(*args,start=True)
            self.assertNotEqual(started["conversation_id"], old_run)
            self.assertEqual(started, jobs.request_job(*args,start=True))
            self.assertIsNone(jobs.quote_request(*args))
            report = {"warnings":[], "command_review":{"verdict":"potentially_malicious","format":"shell","digest":"f"*64}}
            db.execute("UPDATE explanations SET status='ready',report=?", (json.dumps(report),))
            self.assertEqual(jobs.quote_request(*args)["digest"], "f"*64)
            self.assertIsNone(jobs.quote_request(db,self.helper,"terminal",self.node))
            self.assertIsNone(jobs.quote_request(db,self.node,"terminal",None))
            meta = jobs.history_info(db,"terminal",self.node)
            self.assertTrue(meta["command_risk"])
            self.assertEqual(meta["warning_count"],0)
