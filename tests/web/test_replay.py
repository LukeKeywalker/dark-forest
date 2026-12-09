import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from darkforest.observers.reporter import Reporter
from darkforest.web import management, settings
from darkforest.web.database import setup
from darkforest.web.ingestion import ingest
from darkforest.web.snapshot import snapshot


class ReplayTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.key = self.root / "key"
        self.key.write_text("test" * 10)
        change = patch.object(settings, "DB", str(self.root / "dashboard"))
        change.start()
        self.addCleanup(change.stop)
        setup()

    def reporter(self, queue):
        rep = Reporter(self.root / queue, "unused", self.key)
        self.addCleanup(rep.db.close)
        return rep

    @staticmethod
    def deliver(rep):
        with rep.db:
            events = [json.loads(row[0]) for row in rep.db.execute("SELECT payload FROM queue ORDER BY rowid")]
            ingest(events)
            rep.db.execute("DELETE FROM queue")

    def test_enrichment_survives_both_delayed_delivery_and_outbox_restart(self):
        call = "a" * 64
        ref = {"scope": "tool", "call_key": call}
        evidence = dict(call_key=call, input="", output="exit 2", tool="", findings=[], is_command=False)
        complete = dict(evidence, input="example", tool="Bash", is_command=True)
        for online in (False, True):
            with self.subTest(online=online):
                node = "session:" + str(online)
                queue = "queue-" + str(online)
                rep = self.reporter(queue)
                with rep.db:
                    rep.emit(node, 1, "tool error", "original", progress=1, activity_summary="first", transcript=evidence)
                if online:
                    self.deliver(rep)
                rep.db.close()
                rep = self.reporter(queue)
                with rep.db, rep.source(ref):
                    rep.emit(node, 1, "tool error", "original", progress=1, activity_summary="second",
                             tool_label="Bash", transcript=complete)
                self.deliver(rep)
                with closing(sqlite3.connect(settings.DB)) as db:
                    data, stored_ref, transcript = db.execute("""
                        SELECT e.data,s.ref,f.evidence FROM events e JOIN event_sources s ON s.event=e.id
                        JOIN transcript_failures f ON f.event=e.id WHERE e.node=?""", (node,)).fetchone()
                self.assertEqual(json.loads(data), {"progress": 1, "activity_summary": "first", "tool_label": "Bash"})
                self.assertEqual(json.loads(stored_ref), ref)
                self.assertEqual(json.loads(transcript), complete)

    def test_conflicting_replay_preserves_first_event_and_rolls_back_server_batch(self):
        rep = self.reporter("queue")
        node = "session:test"
        with rep.db:
            rep.emit(node, 1, "activity", "original", activity="reading")
            rep.emit(node, 1, "activity", "original", activity="writing", tool_label="Write")
        self.deliver(rep)
        with closing(sqlite3.connect(settings.DB)) as db:
            data, = db.execute("SELECT data FROM events").fetchone()
            self.assertEqual(json.loads(data), {"activity": "reading"})
        conflict, status = rep.db.execute("SELECT payload,status FROM rejected").fetchone()
        self.assertEqual(status, 400)
        another = dict(id="another", node=node, t=2, kind="activity", data={"activity": "tool"})
        with self.assertRaisesRegex(ValueError, "conflicting replay"):
            ingest([another, json.loads(conflict)])
        self.assertEqual(snapshot()["version"], 1)

    def test_conflicting_source_or_clock_cannot_enrich_an_event(self):
        rep = self.reporter("queue")
        node = "session:test"
        ref = {"scope": "tool", "call_key": "a" * 64}
        with rep.db, rep.source(ref):
            rep.emit(node, 1, "activity", "original", activity="reading")
        for stamp, source in ((1, {**ref, "call_key": "b" * 64}), (2, ref)):
            with self.subTest(stamp=stamp), rep.db, rep.source(source):
                rep.emit(node, stamp, "activity", "original", activity="reading", tool_label="Read")
                rejected, = rep.db.execute("SELECT payload FROM rejected").fetchone()
                stored, = rep.db.execute("SELECT payload FROM queue").fetchone()
                ingest([json.loads(stored)])
                with self.assertRaises(ValueError):
                    ingest([json.loads(rejected)])
        self.assertEqual(snapshot()["version"], 1)

    @staticmethod
    def archive_event(cid, key, archived, t=2):
        return dict(node="canvas:" + cid, id=key, t=t, kind="metadata", data={"archived": archived})

    def test_equal_source_clocks_use_id_and_local_archive_wins_a_tie(self):
        for index, order in enumerate(("az", "za")):
            cid = f"00000000-0000-0000-0000-{index:012d}"
            events = [self.archive_event(cid, k + cid, k == "z") for k in order]
            ingest(events)
            with closing(sqlite3.connect(settings.DB)) as db, db:
                self.assertTrue(management.hidden_history(db, "canvas:" + cid))
                self.assertEqual(db.execute("SELECT event_id FROM managed WHERE conversation=?", (cid,)).fetchone()[0],
                                 "z" + cid)
                management.record_action(db, cid, "archive", 3)
            ingest([self.archive_event(cid, "restore" + cid, False, t=3)])
            with closing(sqlite3.connect(settings.DB)) as db:
                self.assertTrue(management.hidden_history(db, "canvas:" + cid))
            ingest([self.archive_event(cid, "later" + cid, False, t=4)])
            with closing(sqlite3.connect(settings.DB)) as db:
                self.assertFalse(management.hidden_history(db, "canvas:" + cid))

    def test_existing_database_repairs_tied_native_rows_and_preserves_local_actions(self):
        cids = [f"00000000-0000-0000-0000-{i:012d}" for i in range(3)]
        for cid in cids:
            ingest([self.archive_event(cid, "a" + cid, False), self.archive_event(cid, "z" + cid, True)])
        with closing(sqlite3.connect(settings.DB)) as db, db:
            db.execute("DROP TABLE managed")
            db.execute("CREATE TABLE managed(conversation TEXT PRIMARY KEY,action TEXT NOT NULL,changed REAL NOT NULL)")
            db.executemany("INSERT INTO managed VALUES (?,?,?)",
                           [(cids[0], "active", 2), (cids[1], "archive", 3), (cids[2], "delete", 1)])
        setup()
        setup()
        with closing(sqlite3.connect(settings.DB)) as db:
            rows = db.execute("SELECT conversation,action,changed,event_id FROM managed ORDER BY conversation").fetchall()
            self.assertEqual(rows, [(cids[0], "archive", 2, "z" + cids[0]),
                                    (cids[1], "archive", 3, None), (cids[2], "delete", 1, None)])
        ingest([self.archive_event(cids[1], "tied-local", False, t=3),
                       self.archive_event(cids[2], "late-native", False, t=5)])
        self.assertEqual(snapshot()["nodes"], [])

    def test_existing_four_column_database_accepts_exact_producer_replays(self):
        cid = "10000000-0000-0000-0000-000000000033"
        node = "canvas:" + cid
        # The producer's stable ID and JSON wire shape match the serialized outbox format.
        archived = dict(id="063e31d77871710978fc8010e9fedfa9d91915f3b18a7c22ef98a09ae3c4e726", node=node, t=10, kind="metadata",
                        data={"archived": True})
        diagnostic = dict(id="b615d4e9e083b1ab8b911961b3e30e8982de4bd1795021b7c34dc05ad6709c39", node="session:example", t=11, kind="tool error",
                          data={"progress": 11, "tool_label": "Bash"},
                          source_ref={"scope": "tool", "call_key": "a" * 64},
                          transcript={"call_key": "a" * 64, "input": "example", "output": "exit 2",
                                      "tool": "Bash", "findings": [], "is_command": True})
        queued = json.dumps([archived, diagnostic])
        ingest(json.loads(queued))

        def contents():
            with closing(sqlite3.connect(settings.DB)) as db:
                return list(db.iterdump())

        original = contents()
        setup()
        ingest(json.loads(queued))
        self.assertEqual(contents(), original)
        ingest([self.archive_event(cid, "delayed-restore", False, t=9)])
        with closing(sqlite3.connect(settings.DB)) as db:
            row = db.execute("SELECT action,changed,event_id FROM managed WHERE conversation=?", (cid,)).fetchone()
            self.assertEqual(row, ("archive", 10, archived["id"]))
