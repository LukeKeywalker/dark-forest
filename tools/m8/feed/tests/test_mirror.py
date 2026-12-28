"""Unit tests for the M8 lane-A Mirror feed (A3-corrected).

Synthetic fixtures only — every conversation id, tag, workspace and status
below is invented. The tests never touch a real Canvas, the live observer,
the network or any credential; ``fetch`` and ``send`` are injected fakes.

Fixture rules pinned by A3: the root's ``tags.forestroot`` EQUALS the root
conversation UUID, the root has ``parent_conversation_id=None``, and every
child carries the same forestroot plus the exact workspace.

Run from the repository root:

    python3 -m unittest discover -s tools/m8/feed/tests -t .
"""

import hashlib
import json
import os
import sqlite3
import stat
import sys
import tempfile
import unittest
from contextlib import redirect_stderr
from io import StringIO
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[4]))

from tools.m8.feed import (  # noqa: E402
    BATCH_LIMIT,
    MAX_CONVERSATIONS,
    MAX_DEPTH,
    STATES,
    STATUS_TABLE,
    Mirror,
    MirrorError,
    canonical_conversation_id,
    event_id,
)

ROOT = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
CHILD = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
GRANDCHILD = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
OTHER = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
# A3: the root's forestroot tag equals the explicit root UUID.
FOREST = ROOT
WORKSPACE = "/synthetic/workspace"
CREATED = "2024-01-01T00:00:00Z"

EMITTED_KEYS = {"id", "node", "t", "kind", "data"}
EMITTED_DATA_KEYS = {"conversation", "parent", "archived", "state", "activity",
                     "workspace", "progress"}


def conversation(cid, parent=None, *, forestroot=FOREST, workspace=WORKSPACE,
                 archived=False, status="idle", children=(), explanation=False,
                 created=CREATED):
    tags = {"forestroot": forestroot}
    if archived:
        tags["archived"] = "true"
    if explanation:
        tags["forestexplanation"] = "true"
    return {
        "id": cid,
        "parent_conversation_id": parent,
        "tags": tags,
        "workspace": {"working_dir": workspace},
        "created_at": created,
        "execution_status": status,
        "sub_conversation_ids": list(children),
    }


def chain_ids(count):
    return ["%08d-0000-4000-8000-000000000000" % index
            for index in range(1, count + 1)]


class FakeFetch:
    """Injected GET-only fetch: dict of cid -> info/None/'raise'."""

    def __init__(self, tree):
        self.tree = dict(tree)
        self.calls = []

    def __call__(self, cid):
        self.calls.append(cid)
        if cid not in self.tree:
            raise AssertionError("unauthorized fetch of a listed-but-unexpected id")
        value = self.tree[cid]
        if value == "raise":
            raise OSError("synthetic transport failure")
        return value


class FakeSend:
    def __init__(self, result=204):
        self.result = result
        self.batches = []

    def __call__(self, batch):
        self.batches.append(batch)
        return self.result


class MirrorFixture(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="m8-mirror-test-")
        self.addCleanup(self._tmp.cleanup)
        self.state_path = os.path.join(self._tmp.name, "feed.sqlite")

    def make_mirror(self, path=None, root=ROOT, workspace=WORKSPACE):
        return Mirror(path if path is not None else self.state_path, root, workspace)

    def payloads(self, mirror, send=None):
        send = send or FakeSend()
        mirror.drain(send)
        return [payload for batch in send.batches for payload in batch]

    def snapshot(self, mirror, cid):
        row = mirror.db.execute(
            "SELECT snapshot FROM conversations WHERE cid=?", (cid,)
        ).fetchone()
        return json.loads(row[0]) if row else None


class ShapeTests(MirrorFixture):
    def test_event_id_matches_reporter_shape(self):
        node, kind, source = "canvas:" + ROOT, "create", "meta"
        expected = hashlib.sha256(
            (node + "\0" + kind + "\0" + source).encode()).hexdigest()
        self.assertEqual(event_id(node, kind, source), expected)
        self.assertRegex(expected, r"[a-f0-9]{64}")

    def test_create_carries_real_ids_and_no_duplicate_link(self):
        fetch = FakeFetch({
            ROOT: conversation(ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT),
        })
        mirror = self.make_mirror()
        report = mirror.poll(fetch)
        payloads = self.payloads(mirror)
        self.assertTrue(report["complete"])
        self.assertEqual(report["created"], 2)
        # The root is fetched exactly once per poll.
        self.assertEqual(fetch.calls.count(ROOT), 1)
        creates = [p for p in payloads if p["kind"] == "create"]
        self.assertEqual(len(creates), 2)
        by_node = {p["node"]: p for p in creates}
        child_create = by_node["canvas:" + CHILD]
        self.assertEqual(child_create["data"], {
            "conversation": CHILD,
            "state": "idle",
            "activity": "idle",
            "parent": "canvas:" + ROOT,
        })
        # No separate link event on create: the edge lives in create data.
        self.assertEqual([p for p in payloads if p["kind"] == "link"], [])
        for payload in payloads:
            self.assertEqual(set(payload), EMITTED_KEYS)
            self.assertLessEqual(set(payload["data"]), EMITTED_DATA_KEYS)
            self.assertRegex(payload["id"], r"[a-f0-9]{64}")
            self.assertGreater(payload["t"], 0)
            for forbidden in ("title", "profile", "assignment"):
                self.assertNotIn(forbidden, payload["data"])
        mirror.close()

    def test_workspace_metadata_is_exact(self):
        fetch = FakeFetch({ROOT: conversation(ROOT)})
        mirror = self.make_mirror()
        mirror.poll(fetch)
        workspace_events = [p for p in self.payloads(mirror)
                            if p["kind"] == "metadata" and "workspace" in p["data"]]
        self.assertEqual(len(workspace_events), 1)
        self.assertEqual(workspace_events[0]["data"]["workspace"], WORKSPACE)
        mirror.close()

    def test_status_mapping_per_validate(self):
        fetch = FakeFetch({
            ROOT: conversation(ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT, status="running"),
        })
        mirror = self.make_mirror()
        mirror.poll(fetch)
        turns = [p for p in self.payloads(mirror) if p["kind"] == "turn"]
        self.assertEqual(len(turns), 1)
        self.assertEqual(turns[0]["data"]["state"], "running")
        self.assertEqual(turns[0]["data"]["activity"], "thinking")
        self.assertEqual(turns[0]["data"]["progress"], turns[0]["t"])
        self.assertIn(turns[0]["data"]["state"], STATES)
        mirror.close()

    def test_unknown_status_never_guesses(self):
        fetch = FakeFetch({ROOT: conversation(ROOT, status="mystery")})
        mirror = self.make_mirror()
        report = mirror.poll(fetch)
        payloads = self.payloads(mirror)
        self.assertEqual(report["unknown_status"], 1)
        self.assertFalse([p for p in payloads if p["kind"] in {"turn", "outcome"}])
        mirror.close()


class ChangeTests(MirrorFixture):
    def setUp(self):
        super().setUp()
        self.tree = {
            ROOT: conversation(ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT),
        }

    def test_replay_is_stable(self):
        fetch = FakeFetch(self.tree)
        mirror = self.make_mirror()
        mirror.poll(fetch)
        pending = mirror.pending_count()
        self.assertEqual(pending, 4)  # root create+workspace, child create+workspace
        report = mirror.poll(FakeFetch(self.tree))
        self.assertEqual(report["created"], 0)
        self.assertEqual(report["updated"], 0)
        self.assertEqual(mirror.pending_count(), pending)  # nothing new
        self.assertEqual(len(self.payloads(mirror)), pending)
        mirror.close()

    def test_status_changes_emit_strictly_advancing_ids(self):
        fetch = FakeFetch(self.tree)
        mirror = self.make_mirror()
        mirror.poll(fetch)
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, status="running")
        mirror.poll(FakeFetch(self.tree))
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, status="finished")
        mirror.poll(FakeFetch(self.tree))
        outcomes = [p for p in self.payloads(mirror) if p["kind"] == "outcome"]
        self.assertEqual(len(outcomes), 1)
        self.assertEqual(outcomes[0]["data"]["state"], "finished")
        mirror.close()

    def test_repeated_change_back_does_not_collide(self):
        fetch = FakeFetch(self.tree)
        mirror = self.make_mirror()
        mirror.poll(fetch)
        # Drain the initial expected batch first: root create+workspace,
        # child create+workspace.
        initial = self.payloads(mirror)
        self.assertEqual(len(initial), 4)
        self.assertEqual([p["kind"] for p in initial].count("create"), 2)
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, status="running")
        report = mirror.poll(FakeFetch(self.tree))
        self.assertEqual(report["updated"], 1)  # the changed child only
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, status="idle")
        report = mirror.poll(FakeFetch(self.tree))
        self.assertEqual(report["updated"], 1)
        ids = [p["id"] for p in self.payloads(mirror) if "state" in p["data"]]
        self.assertEqual(len(ids), 2)
        self.assertEqual(len(set(ids)), 2)
        mirror.close()

    def test_multiple_changes_have_strictly_increasing_times(self):
        fetch = FakeFetch(self.tree)
        mirror = self.make_mirror()
        mirror.poll(fetch)
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, status="running",
                                        archived=True)
        mirror.poll(FakeFetch(self.tree))
        child_payloads = [p for p in self.payloads(mirror)
                          if p["node"] == "canvas:" + CHILD]
        times = [p["t"] for p in child_payloads]
        self.assertGreater(len(times), 1)
        self.assertEqual(times, sorted(times))
        self.assertTrue(all(later > earlier
                            for earlier, later in zip(times, times[1:])))
        ids = [p["id"] for p in child_payloads]
        self.assertEqual(len(ids), len(set(ids)))
        mirror.close()

    def test_parent_change_emits_newer_link(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(self.tree))
        # The child is delisted from the root and relisted under OTHER.
        self.tree = {
            ROOT: conversation(ROOT, children=[OTHER]),
            OTHER: conversation(OTHER, parent=ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=OTHER),
        }
        report = mirror.poll(FakeFetch(self.tree))
        payloads = self.payloads(mirror)
        links = [p for p in payloads if p["kind"] == "link"]
        self.assertEqual(len(links), 1)
        self.assertEqual(links[0]["node"], "canvas:" + CHILD)
        self.assertEqual(links[0]["data"], {"parent": "canvas:" + OTHER})
        self.assertEqual(report["archived"], 0)  # still listed, just moved
        mirror.close()

    def test_archive_then_unarchive(self):
        fetch = FakeFetch(self.tree)
        mirror = self.make_mirror()
        mirror.poll(fetch)
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, archived=True)
        mirror.poll(FakeFetch(self.tree))
        archived = [p for p in self.payloads(mirror)
                    if p["data"].get("archived") is True]
        self.assertEqual(len(archived), 1)
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, archived=False)
        mirror.poll(FakeFetch(self.tree))
        active = [p for p in self.payloads(mirror)
                  if p["data"].get("archived") is False]
        self.assertEqual(len(active), 1)
        mirror.close()


class AbsenceTests(MirrorFixture):
    def setUp(self):
        super().setUp()
        self.tree = {
            ROOT: conversation(ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT),
        }

    def test_authoritative_disappearance_emits_archive(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(self.tree))
        self.tree[CHILD] = None  # 404: authoritative absence
        report = mirror.poll(FakeFetch(self.tree))
        payloads = self.payloads(mirror)
        self.assertTrue(report["complete"])
        self.assertEqual(report["archived"], 1)
        archived = [p for p in payloads if "archived" in p["data"]]
        self.assertEqual([p["data"]["archived"] for p in archived], [True])
        mirror.close()

    def test_incomplete_branch_is_not_disappearance(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(self.tree))
        # Drain the initial expected batch: root create+workspace,
        # child create+workspace.
        initial = self.payloads(mirror)
        self.assertEqual(len(initial), 4)
        self.tree[CHILD] = "raise"
        report = mirror.poll(FakeFetch(self.tree))
        payloads = self.payloads(mirror)
        self.assertFalse(report["complete"])
        self.assertEqual(report["incomplete_fetches"], 1)
        self.assertEqual(report["updated"], 0)  # nothing changed, nothing guessed
        self.assertEqual(payloads, [])  # nothing emitted, nothing guessed
        mirror.close()

    def test_recovery_after_removal_emits_active(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(self.tree))
        self.tree[CHILD] = None
        mirror.poll(FakeFetch(self.tree))
        del self.tree[CHILD]
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, status="running")
        report = mirror.poll(FakeFetch(self.tree))
        payloads = self.payloads(mirror)
        self.assertEqual(report["recovered"], 1)
        recovered = [p for p in payloads if p["data"].get("archived") is False]
        self.assertEqual(len(recovered), 1)
        turns = [p for p in payloads if p["kind"] == "turn"]
        self.assertEqual(len(turns), 1)
        mirror.close()

    def test_revocation_emits_archive_and_stops_reads(self):
        fetch = FakeFetch({
            ROOT: conversation(ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT),
        })
        mirror = self.make_mirror()
        mirror.poll(fetch)
        # The child moves away from the root's forest/workspace.
        revoked = {
            ROOT: conversation(ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT, forestroot="elsewhere"),
        }
        report = mirror.poll(FakeFetch(revoked))
        payloads = self.payloads(mirror)
        self.assertEqual(report["excluded"], 1)
        self.assertEqual(report["archived"], 1)
        archived = [p for p in payloads if "archived" in p["data"]]
        self.assertEqual([p["data"]["archived"] for p in archived], [True])
        mirror.close()

    def test_exclusion_prevents_further_reads(self):
        tree = {
            ROOT: conversation(ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT, forestroot="elsewhere",
                                children=[GRANDCHILD]),
            GRANDCHILD: conversation(GRANDCHILD, parent=CHILD),
        }
        fetch = FakeFetch(tree)
        mirror = self.make_mirror()
        mirror.poll(fetch)
        self.assertNotIn(GRANDCHILD, fetch.calls)
        mirror.close()

    def test_disappearance_by_delisting_reconciles(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(self.tree))
        # The child is still fetchable but the tree no longer lists it.
        self.tree[ROOT] = conversation(ROOT, children=[])
        report = mirror.poll(FakeFetch(self.tree))
        payloads = self.payloads(mirror)
        self.assertTrue(report["complete"])
        self.assertEqual(report["archived"], 1)
        archived = [p for p in payloads if "archived" in p["data"]]
        self.assertEqual([p["data"]["archived"] for p in archived], [True])
        # The persisted snapshot advanced (seq/last_t) and went hidden.
        snapshot = self.snapshot(mirror, CHILD)
        self.assertFalse(snapshot["present"])
        self.assertTrue(snapshot["archived"])
        mirror.close()

    def test_incomplete_poll_never_reconciles_delisting(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(self.tree))
        # Drain the initial expected batch: root create+workspace,
        # child create+workspace.
        initial = self.payloads(mirror)
        self.assertEqual(len(initial), 4)
        self.tree[ROOT] = conversation(ROOT, children=[OTHER])
        self.tree[OTHER] = "raise"  # an unresolved branch elsewhere
        report = mirror.poll(FakeFetch(self.tree))
        payloads = self.payloads(mirror)
        self.assertFalse(report["complete"])
        self.assertEqual(report["archived"], 0)  # no archive for the delisted child
        self.assertEqual(payloads, [])  # no archive for the delisted child
        snapshot = self.snapshot(mirror, CHILD)
        self.assertTrue(snapshot["present"])
        mirror.close()

    def test_no_stale_resurrection_after_delisting(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(self.tree))
        self.tree[ROOT] = conversation(ROOT, children=[])
        mirror.poll(FakeFetch(self.tree))
        self.payloads(mirror)  # the delisting archive
        # Repeated polls with the same tree emit nothing more.
        for _ in range(2):
            mirror.poll(FakeFetch(self.tree))
            self.assertEqual(self.payloads(mirror), [])
        mirror.close()

    def test_reappearance_while_archived_stays_hidden(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(self.tree))
        self.tree[ROOT] = conversation(ROOT, children=[])
        mirror.poll(FakeFetch(self.tree))
        self.payloads(mirror)  # the delisting archive
        # Relisted but STILL archived: hidden, no intermediate active event.
        self.tree[ROOT] = conversation(ROOT, children=[CHILD])
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, archived=True,
                                        status="running")
        report = mirror.poll(FakeFetch(self.tree))
        payloads = self.payloads(mirror)
        self.assertEqual(report["hidden"], 1)
        self.assertEqual(payloads, [])
        # Now unarchived: exactly one active recovery, then the state event.
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, archived=False,
                                        status="running")
        report = mirror.poll(FakeFetch(self.tree))
        payloads = self.payloads(mirror)
        self.assertEqual(report["recovered"], 1)
        self.assertEqual(report["hidden"], 0)
        self.assertEqual(len([p for p in payloads
                              if p["data"].get("archived") is False]), 1)
        self.assertEqual(len([p for p in payloads if p["kind"] == "turn"]), 1)
        mirror.close()

    def test_explanation_subtree_hidden_whole(self):
        tree = {
            ROOT: conversation(ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT, explanation=True,
                                children=[GRANDCHILD]),
            GRANDCHILD: conversation(GRANDCHILD, parent=CHILD),
        }
        fetch = FakeFetch(tree)
        mirror = self.make_mirror()
        report = mirror.poll(fetch)
        payloads = self.payloads(mirror)
        self.assertEqual(report["explanation_skipped"], 1)
        self.assertNotIn(GRANDCHILD, fetch.calls)  # subtree never read
        self.assertEqual([p for p in payloads
                          if p["node"] in {"canvas:" + CHILD,
                                           "canvas:" + GRANDCHILD}], [])
        mirror.close()

    def test_explanation_transition_hides_mirrored_subtree(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(self.tree))
        self.payloads(mirror)
        self.tree[CHILD] = conversation(CHILD, parent=ROOT, explanation=True,
                                        children=[GRANDCHILD])
        self.tree[GRANDCHILD] = conversation(GRANDCHILD, parent=CHILD)
        fetch = FakeFetch(self.tree)
        report = mirror.poll(fetch)
        payloads = self.payloads(mirror)
        self.assertEqual(report["explanation_skipped"], 1)
        self.assertEqual(report["archived"], 1)  # hidden transition
        self.assertNotIn(GRANDCHILD, fetch.calls)  # subtree skipped
        archived = [p for p in payloads if "archived" in p["data"]]
        self.assertEqual([p["data"]["archived"] for p in archived], [True])
        snapshot = self.snapshot(mirror, CHILD)
        self.assertFalse(snapshot["present"])
        mirror.close()


class FailClosedTests(MirrorFixture):
    def make_tree_with_bad_child(self, **overrides):
        child = conversation(CHILD, parent=ROOT)
        child.update(overrides)
        return {ROOT: conversation(ROOT, children=[CHILD]), CHILD: child}

    def assert_poll_rejected(self, tree, code):
        mirror = self.make_mirror()
        with self.assertRaises(MirrorError) as caught:
            mirror.poll(FakeFetch(tree))
        self.assertEqual(caught.exception.code, code)
        self.assertEqual(mirror.pending_count(), 0)
        self.assertEqual(mirror.db.execute(
            "SELECT COUNT(*) FROM conversations").fetchone()[0], 0)
        mirror.close()

    def test_edge_mismatch(self):
        self.assert_poll_rejected(
            self.make_tree_with_bad_child(parent_conversation_id=OTHER),
            "edge_mismatch")

    def test_id_mismatch(self):
        tree = self.make_tree_with_bad_child()
        tree[CHILD]["id"] = OTHER
        self.assert_poll_rejected(tree, "bad_metadata")

    def test_bad_created_at(self):
        self.assert_poll_rejected(
            self.make_tree_with_bad_child(created_at="not-a-timestamp"),
            "bad_metadata")

    def test_naive_timestamp_rejected(self):
        self.assert_poll_rejected(
            self.make_tree_with_bad_child(created_at="2024-01-01T00:00:00"),
            "bad_metadata")

    def test_bad_children_list(self):
        self.assert_poll_rejected(
            self.make_tree_with_bad_child(sub_conversation_ids=[OTHER, "nope"]),
            "bad_metadata")

    def test_repeated_child_ids_rejected(self):
        self.assert_poll_rejected(
            {ROOT: conversation(ROOT, children=[CHILD, CHILD]),
             CHILD: conversation(CHILD, parent=ROOT)},
            "bad_metadata")

    def test_malformed_archive_flag_never_guessed_active(self):
        child = conversation(CHILD, parent=ROOT)
        child["tags"]["archived"] = "yes"
        self.assert_poll_rejected({ROOT: conversation(ROOT, children=[CHILD]),
                                   CHILD: child}, "bad_metadata")

    def test_malformed_explanation_flag_never_guessed_active(self):
        child = conversation(CHILD, parent=ROOT)
        child["tags"]["forestexplanation"] = "1"
        self.assert_poll_rejected({ROOT: conversation(ROOT, children=[CHILD]),
                                   CHILD: child}, "bad_metadata")

    def test_noncanonical_ids_never_relabeled(self):
        # Uppercase and brace variants are rejected, never normalized.
        upper = ROOT.upper()
        tree = {ROOT: conversation(ROOT, children=[upper]),
                upper: conversation(upper, parent=ROOT)}
        self.assert_poll_rejected(tree, "bad_metadata")
        braced = "{" + ROOT + "}"
        tree = {ROOT: conversation(ROOT, children=[braced]),
                braced: conversation(braced, parent=ROOT)}
        self.assert_poll_rejected(tree, "bad_metadata")

    def test_cycle(self):
        tree = {
            ROOT: conversation(ROOT, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT, children=[ROOT]),
        }
        self.assert_poll_rejected(tree, "cycle")

    def test_depth_overflow_beyond_pin(self):
        descendants = chain_ids(MAX_DEPTH + 1)
        tree = {}
        chain = [ROOT] + descendants
        for index, cid in enumerate(chain):
            parent = chain[index - 1] if index else None
            tree[cid] = conversation(cid, parent=parent,
                                     children=chain[index + 1:index + 2])
        self.assert_poll_rejected(tree, "depth")

    def test_strict_deep_tree_within_pin(self):
        descendants = chain_ids(MAX_DEPTH)  # depths 1..MAX_DEPTH, all allowed
        tree = {}
        chain = [ROOT] + descendants
        for index, cid in enumerate(chain):
            parent = chain[index - 1] if index else None
            tree[cid] = conversation(cid, parent=parent,
                                     children=chain[index + 1:index + 2])
        mirror = self.make_mirror()
        report = mirror.poll(FakeFetch(tree))
        self.assertTrue(report["complete"])
        self.assertEqual(report["created"], MAX_DEPTH + 1)
        # root create+workspace; each descendant create+workspace.
        self.assertEqual(mirror.pending_count(), 2 + 2 * MAX_DEPTH)
        mirror.close()

    def test_overflow(self):
        children = chain_ids(MAX_CONVERSATIONS + 2)
        tree = {ROOT: conversation(ROOT, children=children)}
        for child in children:
            tree[child] = conversation(child, parent=ROOT)
        self.assert_poll_rejected(tree, "overflow")

    def test_root_guards(self):
        mirror = self.make_mirror()
        with self.assertRaises(MirrorError) as caught:
            mirror.poll(FakeFetch({ROOT: None}))
        self.assertEqual(caught.exception.code, "root_missing")
        mirror.close()

        mirror = self.make_mirror()
        with self.assertRaises(MirrorError) as caught:
            mirror.poll(FakeFetch({ROOT: conversation(ROOT, forestroot="")}))
        self.assertEqual(caught.exception.code, "root_not_forestroot")
        mirror.close()

        mirror = self.make_mirror()
        with self.assertRaises(MirrorError) as caught:
            mirror.poll(FakeFetch({ROOT: conversation(ROOT, forestroot=OTHER)}))
        self.assertEqual(caught.exception.code, "root_not_forestroot")
        mirror.close()

        mirror = self.make_mirror()
        with self.assertRaises(MirrorError) as caught:
            mirror.poll(FakeFetch({ROOT: conversation(ROOT, parent=OTHER)}))
        self.assertEqual(caught.exception.code, "root_parent_unexpected")
        mirror.close()

        mirror = self.make_mirror()
        with self.assertRaises(MirrorError) as caught:
            mirror.poll(FakeFetch(
                {ROOT: conversation(ROOT, workspace="/somewhere/else")}))
        self.assertEqual(caught.exception.code, "workspace_mismatch")
        mirror.close()

    def test_closed_mirror_refuses(self):
        mirror = self.make_mirror()
        mirror.close()
        with self.assertRaises(MirrorError) as caught:
            mirror.poll(FakeFetch({ROOT: conversation(ROOT)}))
        self.assertEqual(caught.exception.code, "closed")

    def test_constructor_guards(self):
        with self.assertRaises(MirrorError) as caught:
            Mirror(self.state_path, "not-a-uuid", WORKSPACE)
        self.assertEqual(caught.exception.code, "invalid_root_id")
        for bad in ("relative/path", WORKSPACE + "\x00", "/work/./x",
                    "/work//x", "/work/", "/work/../x", "/work/x y",
                    "/work/x\ty"):
            with self.assertRaises(MirrorError) as caught:
                Mirror(self.state_path, ROOT, bad)
            self.assertEqual(caught.exception.code, "invalid_workspace", bad)

    def test_root_id_rejects_noncanonical_forms(self):
        for bad in (ROOT.upper(), "{" + ROOT + "}", "canvas:" + ROOT.upper()):
            with self.assertRaises(MirrorError) as caught:
                Mirror(self.state_path, bad, WORKSPACE)
            self.assertEqual(caught.exception.code, "invalid_root_id")

    def test_canvas_prefixed_root_id_is_canonicalized(self):
        mirror = Mirror(self.state_path, "canvas:" + ROOT, WORKSPACE)
        self.assertEqual(mirror.root_cid, ROOT)
        mirror.close()


class PrivacyTests(MirrorFixture):
    def test_file_is_private_and_reopenable(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch({ROOT: conversation(ROOT)}))
        pending = mirror.pending_count()
        mirror.close()
        mode = stat.S_IMODE(os.stat(self.state_path).st_mode)
        self.assertEqual(mode & 0o077, 0)
        # Restart: pending events replay byte-identically.
        mirror2 = self.make_mirror()
        self.assertEqual(mirror2.pending_count(), pending)
        captured = []
        mirror2.drain(lambda batch: (captured.extend(batch), 204)[1])
        self.assertEqual(len(captured), pending)
        mirror2.close()

    def test_non_private_file_rejected(self):
        Path(self.state_path).write_text("")
        os.chmod(self.state_path, 0o644)
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror()
        self.assertEqual(caught.exception.code, "not_private")

    def test_symlink_file_rejected(self):
        target = Path(self._tmp.name) / "target.sqlite"
        target.write_text("")
        os.chmod(target, 0o600)
        os.symlink(target, self.state_path)
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror()
        self.assertEqual(caught.exception.code, "not_private")

    def test_non_private_directory_rejected(self):
        public = Path(self._tmp.name) / "public"
        public.mkdir()
        os.chmod(public, 0o755)
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror(path=str(public / "feed.sqlite"))
        self.assertEqual(caught.exception.code, "not_private")
        os.chmod(public, 0o700)

    def test_relative_path_rejected_without_touching_filesystem(self):
        with self.assertRaises(MirrorError) as caught:
            Mirror("relative-feed.sqlite", ROOT, WORKSPACE)
        self.assertEqual(caught.exception.code, "not_private")
        self.assertFalse(Path("relative-feed.sqlite").exists())

    def test_hardlinked_file_rejected(self):
        Path(self.state_path).write_text("")
        os.chmod(self.state_path, 0o600)
        twin = Path(self._tmp.name) / "twin"
        os.link(self.state_path, twin)
        try:
            with self.assertRaises(MirrorError) as caught:
                self.make_mirror()
            self.assertEqual(caught.exception.code, "not_private")
        finally:
            twin.unlink()

    def test_sidecar_files_rejected(self):
        Path(self.state_path).write_text("")
        os.chmod(self.state_path, 0o600)
        Path(self.state_path + "-wal").write_text("")
        try:
            with self.assertRaises(MirrorError) as caught:
                self.make_mirror()
            self.assertEqual(caught.exception.code, "not_private")
        finally:
            Path(self.state_path + "-wal").unlink()

    def test_broken_sidecar_symlink_rejected(self):
        # lexists: even a BROKEN sidecar symlink rejects the path.
        Path(self.state_path).write_text("")
        os.chmod(self.state_path, 0o600)
        os.symlink("/nonexistent/synthetic-target",
                   self.state_path + "-wal")
        try:
            with self.assertRaises(MirrorError) as caught:
                self.make_mirror()
            self.assertEqual(caught.exception.code, "not_private")
        finally:
            os.unlink(self.state_path + "-wal")

    def test_symlinked_ancestor_directory_rejected(self):
        real = Path(self._tmp.name) / "real"
        real.mkdir(mode=0o700)
        link = Path(self._tmp.name) / "link"
        os.symlink(real, link)
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror(path=str(link / "feed.sqlite"))
        self.assertEqual(caught.exception.code, "not_private")

    def test_unrelated_events_table_only_rejected_unmodified(self):
        # A foreign database that merely owns an 'events' table must be
        # rejected BEFORE any write and left byte-identical in shape.
        foreign = sqlite3.connect(self.state_path)
        foreign.execute("CREATE TABLE events(id INTEGER PRIMARY KEY)")
        foreign.commit()
        foreign.close()
        os.chmod(self.state_path, 0o600)
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror()
        self.assertEqual(caught.exception.code, "unrelated_schema")
        probe = sqlite3.connect(self.state_path)
        try:
            names = {row[0] for row in probe.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            self.assertEqual(names, {"events"})  # no mirror tables added
        finally:
            probe.close()

    def test_views_and_triggers_reject_even_owned_schema(self):
        mirror = self.make_mirror()
        mirror.close()
        foreign = sqlite3.connect(self.state_path)
        foreign.execute(
            "CREATE VIEW synthetic_view AS SELECT id FROM events")
        foreign.commit()
        foreign.close()
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror()
        self.assertEqual(caught.exception.code, "unrelated_schema")

    def test_unrelated_sqlite_schema_rejected_before_any_write(self):
        foreign = sqlite3.connect(self.state_path)
        foreign.execute("CREATE TABLE unrelated_secrets(x INTEGER)")
        foreign.execute("INSERT INTO unrelated_secrets VALUES (1)")
        foreign.commit()
        foreign.close()
        os.chmod(self.state_path, 0o600)
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror()
        self.assertEqual(caught.exception.code, "unrelated_schema")
        # The unrelated database is untouched: no mirror tables, data intact.
        probe = sqlite3.connect(self.state_path)
        try:
            names = {row[0] for row in probe.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            self.assertEqual(names, {"unrelated_secrets"})
            self.assertEqual(probe.execute(
                "SELECT COUNT(*) FROM unrelated_secrets").fetchone()[0], 1)
        finally:
            probe.close()

    def test_non_sqlite_file_reports_storage(self):
        Path(self.state_path).write_bytes(b"this is not a database at all")
        os.chmod(self.state_path, 0o600)
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror()
        self.assertEqual(caught.exception.code, "storage")

    def test_memory_store_works(self):
        mirror = Mirror(":memory:", ROOT, WORKSPACE)
        mirror.poll(FakeFetch({ROOT: conversation(ROOT)}))
        # create + exact-workspace metadata; idle status emits nothing.
        self.assertEqual(mirror.pending_count(), 2)
        mirror.close()

    def test_config_mismatch_on_reopen(self):
        mirror = self.make_mirror()
        mirror.close()
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror(workspace="/other/workspace")
        self.assertEqual(caught.exception.code, "config_mismatch")

    def test_missing_parent_directory_rejected(self):
        with self.assertRaises(MirrorError) as caught:
            self.make_mirror(path=os.path.join(self._tmp.name, "no", "dir", "x.sqlite"))
        self.assertEqual(caught.exception.code, "not_private")


class DrainTests(MirrorFixture):
    def test_many_children(self):
        children = chain_ids(150)
        tree = {ROOT: conversation(ROOT, children=children)}
        for child in children:
            tree[child] = conversation(child, parent=ROOT)
        mirror = self.make_mirror()
        mirror.poll(FakeFetch(tree))
        send = FakeSend()
        mirror.drain(send)
        # root: create + workspace; each child: create + workspace (no
        # duplicate link on create).
        self.assertEqual(sum(len(batch) for batch in send.batches), 2 + 150 * 2)
        self.assertTrue(all(len(batch) <= BATCH_LIMIT for batch in send.batches))
        self.assertEqual(len(send.batches[-1]), 2)
        mirror.close()

    def test_no_delete_without_204(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch({ROOT: conversation(ROOT)}))
        pending = mirror.pending_count()
        with self.assertRaises(MirrorError) as caught:
            mirror.drain(FakeSend(result=500))
        self.assertEqual(caught.exception.code, "delivery_unconfirmed")
        self.assertEqual(mirror.pending_count(), pending)
        with self.assertRaises(MirrorError) as caught:
            mirror.drain(FakeSend(result=True))  # booleans are not statuses
        self.assertEqual(caught.exception.code, "bad_send_result")
        self.assertEqual(mirror.pending_count(), pending)
        sent = mirror.drain(FakeSend(result=204))
        self.assertEqual(sent, pending)
        self.assertEqual(mirror.pending_count(), 0)
        mirror.close()

    def test_send_exception_keeps_rows(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch({ROOT: conversation(ROOT)}))
        pending = mirror.pending_count()

        def exploding(batch):
            raise OSError("synthetic")

        with self.assertRaises(OSError):
            mirror.drain(exploding)
        self.assertEqual(mirror.pending_count(), pending)
        mirror.close()

    def test_payload_shape_on_the_wire(self):
        mirror = self.make_mirror()
        mirror.poll(FakeFetch({ROOT: conversation(ROOT)}))
        seen = []
        mirror.drain(lambda batch: (seen.append(batch), 204)[1])
        self.assertEqual(len(seen), 1)
        for payload in seen[0]:
            self.assertEqual(set(payload), EMITTED_KEYS)
            self.assertIsInstance(payload["t"], float)
        mirror.close()


class HelperTests(unittest.TestCase):
    def test_canonical_conversation_id(self):
        self.assertEqual(canonical_conversation_id(ROOT), ROOT)
        self.assertIsNone(canonical_conversation_id("nope"))
        self.assertIsNone(canonical_conversation_id(None))

    def test_status_table_covers_validate_vocabularies(self):
        from tools.m8.feed import ACTIVITIES
        for state, activity in STATUS_TABLE.values():
            self.assertIn(state, STATES)
            self.assertIn(activity, ACTIVITIES)

    def test_depth_pin_is_64(self):
        self.assertEqual(MAX_DEPTH, 64)

    def test_conversation_cap_is_the_hard_pg_cap(self):
        self.assertEqual(MAX_CONVERSATIONS, 4096)

    def test_canonical_id_rejects_every_variant(self):
        self.assertIsNone(canonical_conversation_id(ROOT.upper()))
        self.assertIsNone(canonical_conversation_id("{" + ROOT + "}"))
        self.assertIsNone(canonical_conversation_id("urn:uuid:" + ROOT))
        self.assertEqual(canonical_conversation_id(ROOT), ROOT)


class CliTests(unittest.TestCase):
    def test_https_only_ingest_urls(self):
        from tools.m8.feed.cli import _https_only
        self.assertTrue(_https_only("https://mirror.example.invalid/ingest"))
        self.assertFalse(_https_only("http://mirror.example.invalid/ingest"))
        self.assertFalse(_https_only("https://user:pass@mirror.example.invalid"))
        self.assertFalse(_https_only("https://mirror.example.invalid?q=1"))

    def test_build_send_rejects_non_https(self):
        from tools.m8.feed.cli import build_send
        with tempfile.TemporaryDirectory() as directory:
            key = Path(directory) / "key"
            key.write_text("synthetic-key")
            with self.assertRaises(MirrorError) as caught:
                build_send("http://mirror.example.invalid/ingest", str(key))
            self.assertEqual(caught.exception.code, "invalid_ingest_url")

    def test_main_rejects_bad_root_without_any_io(self):
        from tools.m8.feed import cli
        stderr = StringIO()
        with redirect_stderr(stderr):
            code = cli.main([
                "--mirror", ":memory:", "--root", "not-a-uuid",
                "--workspace", "/synthetic",
                "--canvas-origin", "https://canvas.example.invalid",
                "--canvas-key-file", "/nonexistent/key",
                "--ingest-url", "https://mirror.example.invalid/ingest",
                "--ingest-key-file", "/nonexistent/key2",
            ])
        self.assertEqual(code, 1)
        self.assertEqual(stderr.getvalue().strip(), "invalid_root_id")

    def test_main_requires_all_explicit_arguments(self):
        from tools.m8.feed import cli
        with self.assertRaises(SystemExit) as caught:
            cli.main([])
        self.assertEqual(caught.exception.code, 2)

    def test_cli_refuses_memory_mode(self):
        # ':memory:' is an audit-library mode only; the CLI needs a
        # persisted private file. No Canvas/ingest I/O happens first.
        from tools.m8.feed import cli
        stderr = StringIO()
        with redirect_stderr(stderr):
            code = cli.main([
                "--mirror", ":memory:", "--root", ROOT,
                "--workspace", "/synthetic",
                "--canvas-origin", "https://canvas.example.invalid",
                "--canvas-key-file", "/nonexistent/key",
                "--ingest-url", "https://mirror.example.invalid/ingest",
                "--ingest-key-file", "/nonexistent/key2",
            ])
        self.assertEqual(code, 1)
        self.assertEqual(stderr.getvalue().strip(), "not_private")


if __name__ == "__main__":
    unittest.main()
