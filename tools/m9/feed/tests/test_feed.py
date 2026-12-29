"""Unit tests for the M9 root-discovery feed (tools/m9/feed).

Synthetic fixtures only — every conversation id, tag, workspace and status
below is invented. The tests never touch a real Canvas, the M8 anchor,
the M8 feed/queue/dataset, the live observer, the network, any credential
or any shared file; ``discover``, ``fetch``, the pending ledger and
``send`` are injected fakes.

Fixture scope model: M9 is a SEPARATE workspace deployment. The scope is
a FRESH canonical UUID forestroot marker (``SCOPE``) shared by its roots —
NOT an anchor conversation. Roots carry ``tags.forestroot`` equal to the
scope and the exact workspace. The generic ``poll`` seam and the exact
``poll_roots`` payload seam are both covered.

Run from the repository root:

    python3 -m unittest discover -s tools/m9/feed/tests -t .
"""

import hashlib
import json
import os
import sqlite3
import stat
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[4]))

from tools.m9.feed import (  # noqa: E402
    BATCH_LIMIT,
    DISCOVERY_LIMIT,
    MAX_CONVERSATIONS,
    MAX_DEPTH,
    SOURCE_PREFIX,
    STATES,
    STATUS_TABLE,
    FeedError,
    RootFeed,
    canonical_conversation_id,
    event_id,
)

# The FRESH canonical forestroot scope marker shared by the M9 roots
# (synthetic; never an M8 conversation).
SCOPE = "f9999999-9999-4999-8999-999999999999"
WORKSPACE = "/synthetic/workspace"
CREATED = "2024-01-01T00:00:00Z"

# M9 roots of this workspace (top-level; parents may exist outside the
# mirror and are reported as-is).
ROOT_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
ROOT_B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
CHILD = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
GRANDCHILD = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
OTHER = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"

EMITTED_KEYS = {"id", "node", "t", "kind", "data"}
EMITTED_DATA_KEYS = {"conversation", "parent", "archived", "state", "activity",
                     "workspace", "progress"}


def conversation(cid, parent=None, *, forestroot=SCOPE, workspace=WORKSPACE,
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


def roots_payload(roots, pending=(), scope=SCOPE):
    """The EXACT /api/df-m9/roots response shape."""
    return {"scope": scope, "roots": list(roots), "pending": list(pending)}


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
            raise AssertionError("unauthorized fetch of an unexpected id")
        value = self.tree[cid]
        if value == "raise":
            raise OSError("synthetic transport failure")
        return value


class FakeDiscover:
    """Injected scoped discovery: list of candidate ids or 'raise'."""

    def __init__(self, result):
        self.result = result
        self.calls = 0

    def __call__(self):
        self.calls += 1
        if self.result == "raise":
            raise OSError("synthetic discovery failure")
        return list(self.result)


class FakeSend:
    def __init__(self, result=204):
        self.result = result
        self.batches = []

    def __call__(self, batch):
        self.batches.append(batch)
        return self.result


class FeedFixture(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="m9-feed-test-")
        self.addCleanup(self._tmp.cleanup)
        self.state_path = os.path.join(self._tmp.name, "m9feed.sqlite")

    def make_feed(self, path=None, scope=SCOPE, workspace=WORKSPACE):
        return RootFeed(path if path is not None else self.state_path,
                        scope, workspace)

    def payloads(self, feed, send=None):
        send = send or FakeSend()
        feed.drain(send)
        return [payload for batch in send.batches for payload in batch]

    def snapshot(self, feed, cid):
        row = feed.db.execute(
            "SELECT snapshot FROM nodes WHERE cid=?", (cid,)
        ).fetchone()
        return json.loads(row[0]) if row else None


class ScopeTests(FeedFixture):
    def base_tree(self):
        return {
            ROOT_A: conversation(ROOT_A, children=[CHILD]),
            ROOT_B: conversation(ROOT_B, parent=OTHER),
            CHILD: conversation(CHILD, parent=ROOT_A),
        }

    def test_constructor_guards(self):
        with self.assertRaises(FeedError) as caught:
            RootFeed(self.state_path, "not-a-uuid", WORKSPACE)
        self.assertEqual(caught.exception.code, "invalid_scope")
        for bad in (SCOPE.upper(), "{" + SCOPE + "}", "urn:uuid:" + SCOPE):
            with self.assertRaises(FeedError) as caught:
                RootFeed(self.state_path, bad, WORKSPACE)
            self.assertEqual(caught.exception.code, "invalid_scope", bad)
        for bad in ("relative/path", WORKSPACE + "\x00", "/work/./x",
                    "/work//x", "/work/", "/work/../x", "/work/x y",
                    "/work/x\ty"):
            with self.assertRaises(FeedError) as caught:
                RootFeed(self.state_path, SCOPE, bad)
            self.assertEqual(caught.exception.code, "invalid_workspace", bad)

    def test_canvas_prefixed_scope_is_canonicalized(self):
        feed = RootFeed(self.state_path, "canvas:" + SCOPE, WORKSPACE)
        self.assertEqual(feed.forestroot, SCOPE)
        feed.close()

    def test_scope_marker_is_not_an_anchor_conversation(self):
        # The feed never fetches anything before the roots pass: the scope
        # is a marker UUID, so there is NO anchor GET at all.
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        report = feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.assertTrue(report["complete"])
        self.assertNotIn(SCOPE, fetch.calls)  # the marker is never fetched
        self.assertEqual(fetch.calls, [ROOT_A, CHILD])
        feed.close()

    def test_root_workspace_drift_is_out_of_scope(self):
        tree = self.base_tree()
        tree[ROOT_A] = conversation(ROOT_A, workspace="/somewhere/else",
                                    children=[CHILD])
        fetch = FakeFetch(tree)
        feed = self.make_feed()
        report = feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.assertEqual(report["out_of_scope"], 1)
        self.assertEqual(report["created"], 0)
        self.assertNotIn(CHILD, fetch.calls)
        feed.close()

    def test_root_forestroot_drift_is_out_of_scope(self):
        tree = self.base_tree()
        tree[ROOT_A] = conversation(ROOT_A, forestroot="elsewhere",
                                    children=[CHILD])
        fetch = FakeFetch(tree)
        feed = self.make_feed()
        report = feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.assertEqual(report["out_of_scope"], 1)
        self.assertEqual(report["created"], 0)
        self.assertNotIn(CHILD, fetch.calls)
        feed.close()


class PollRootsTests(FeedFixture):
    def base_tree(self):
        return {
            ROOT_A: conversation(ROOT_A, children=[CHILD]),
            ROOT_B: conversation(ROOT_B),
            CHILD: conversation(CHILD, parent=ROOT_A),
        }

    def test_exact_response_shape_required(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        for bad in ([], {"scope": SCOPE, "roots": []},
                    {"scope": SCOPE, "roots": [], "pending": [],
                     "extra": 1}, "not-a-dict"):
            feed2 = self.make_feed(path=os.path.join(
                self._tmp.name, "shape-%d.sqlite" % len(str(bad))))
            with self.assertRaises(FeedError) as caught:
                feed2.poll_roots(bad, fetch)
            self.assertEqual(caught.exception.code, "bad_metadata")
            feed2.close()
        feed.close()

    def test_roots_and_pending_must_be_lists(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        for bad in ({"scope": SCOPE, "roots": ROOT_A, "pending": []},
                    {"scope": SCOPE, "roots": [], "pending": ROOT_A}):
            with self.assertRaises(FeedError) as caught:
                feed.poll_roots(bad, fetch)
            self.assertEqual(caught.exception.code, "bad_metadata")
        feed.close()

    def test_scope_mismatch_fails_closed(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([ROOT_A], scope=OTHER), fetch)
        self.assertEqual(caught.exception.code, "scope_mismatch")
        self.assertEqual(feed.pending_count(), 0)
        self.assertEqual(feed.db.execute(
            "SELECT COUNT(*) FROM nodes").fetchone()[0], 0)
        feed.close()

    def test_noncanonical_ids_rejected(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([ROOT_A.upper()]), fetch)
        self.assertEqual(caught.exception.code, "bad_metadata")
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([ROOT_A], pending=[CHILD.upper()]),
                            fetch)
        self.assertEqual(caught.exception.code, "bad_metadata")
        feed.close()

    def test_pending_must_be_subset_of_roots(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        # CHILD is not in roots: the contract pins pending as a subset.
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([ROOT_A], pending=[CHILD]), fetch)
        self.assertEqual(caught.exception.code, "bad_metadata")
        feed.close()

    def test_roots_overflow_fails_closed_never_truncated(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        candidates = chain_ids(DISCOVERY_LIMIT + 1)
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload(candidates), fetch)
        self.assertEqual(caught.exception.code, "overflow")
        feed.close()

    def test_roots_mirrored_whole_with_real_metadata(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        report = feed.poll_roots(roots_payload([ROOT_A, ROOT_B]), fetch)
        payloads = self.payloads(feed)
        self.assertTrue(report["complete"])
        self.assertEqual(report["created"], 3)  # ROOT_A + ROOT_B + CHILD
        creates = {p["node"]: p for p in payloads if p["kind"] == "create"}
        self.assertEqual(creates["canvas:" + ROOT_A]["data"], {
            "conversation": ROOT_A, "state": "idle", "activity": "idle",
        })
        self.assertEqual(creates["canvas:" + CHILD]["data"], {
            "conversation": CHILD, "state": "idle", "activity": "idle",
            "parent": "canvas:" + ROOT_A,
        })
        self.assertEqual([p for p in payloads if p["kind"] == "link"], [])
        for payload in payloads:
            self.assertEqual(set(payload), EMITTED_KEYS)
            self.assertLessEqual(set(payload["data"]), EMITTED_DATA_KEYS)
            self.assertRegex(payload["id"], r"[a-f0-9]{64}")
            self.assertGreater(payload["t"], 0)
            for forbidden in ("title", "profile", "assignment"):
                self.assertNotIn(forbidden, payload["data"])
        feed.close()

    def test_reordering_and_duplicates_collapse(self):
        tree = self.base_tree()
        feed1 = self.make_feed(path=os.path.join(self._tmp.name, "a.sqlite"))
        feed1.poll_roots(roots_payload([ROOT_B, ROOT_A, ROOT_A]),
                         FakeFetch(tree))
        payloads1 = self.payloads(feed1)
        feed1.close()
        feed2 = self.make_feed(path=os.path.join(self._tmp.name, "b.sqlite"))
        feed2.poll_roots(roots_payload([ROOT_A, ROOT_B]), FakeFetch(tree))
        payloads2 = self.payloads(feed2)
        feed2.close()
        self.assertEqual(sorted(p["id"] for p in payloads1),
                         sorted(p["id"] for p in payloads2))

    def test_rediscovered_root_is_deduplicated_and_repollled(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.payloads(feed)
        report = feed.poll_roots(roots_payload([ROOT_A]),
                                 FakeFetch(self.base_tree()))
        self.assertEqual(report["duplicate_roots"], 1)
        self.assertEqual(report["created"], 0)
        # The root was re-polled: its status change is still detected.
        tree = dict(self.base_tree())
        tree[ROOT_A] = conversation(ROOT_A, children=[CHILD], status="running")
        report = feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))
        self.assertEqual(report["updated"], 1)
        turns = [p for p in self.payloads(feed) if p["kind"] == "turn"]
        self.assertEqual(len(turns), 1)
        feed.close()

    def test_pending_subset_cross_check(self):
        # ROOT_A is reserved-but-unconfirmed (pending) and authoritatively
        # absent: honest pending, never confirmed, never archived.
        fetch = FakeFetch({ROOT_A: None})
        feed = self.make_feed()
        report = feed.poll_roots(roots_payload([ROOT_A], pending=[ROOT_A]),
                                 fetch)
        self.assertTrue(report["complete"])
        self.assertEqual(report["pending_unconfirmed"], 1)
        self.assertEqual(report["unconfirmed_candidates"], 0)
        self.assertEqual(report["created"], 0)
        self.assertEqual(report["archived"], 0)
        self.assertEqual(self.payloads(feed), [])
        feed.close()

    def test_pending_root_incomplete_is_not_disappearance(self):
        fetch = FakeFetch({ROOT_A: "raise"})
        feed = self.make_feed()
        report = feed.poll_roots(roots_payload([ROOT_A], pending=[ROOT_A]),
                                 fetch)
        self.assertFalse(report["complete"])
        self.assertEqual(report["incomplete_fetches"], 1)
        self.assertEqual(report["pending_unconfirmed"], 1)
        self.assertEqual(report["created"], 0)
        self.assertEqual(self.payloads(feed), [])
        feed.close()

    def test_absent_root_without_pending_is_noise(self):
        fetch = FakeFetch({ROOT_A: None})
        feed = self.make_feed()
        report = feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.assertEqual(report["unconfirmed_candidates"], 1)
        self.assertEqual(report["pending_unconfirmed"], 0)
        self.assertEqual(self.payloads(feed), [])
        feed.close()

    def test_candidate_under_existing_root_fails_closed(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        feed.close()
        # CHILD is a node under ROOT_A, not a root of this workspace.
        feed = self.make_feed()
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([CHILD]), FakeFetch(self.base_tree()))
        self.assertEqual(caught.exception.code, "root_overlap")
        feed.close()

    def test_existing_root_inside_another_root_walk_fails_closed(self):
        tree = self.base_tree()
        tree[ROOT_B] = conversation(ROOT_B, children=[ROOT_A])
        feed = self.make_feed()
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([ROOT_A, ROOT_B]), FakeFetch(tree))
        self.assertEqual(caught.exception.code, "root_overlap")
        feed.close()

    def test_empty_roots_archives_unlisted_roots(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.payloads(feed)
        report = feed.poll_roots(roots_payload([]), FakeFetch(self.base_tree()))
        self.assertTrue(report["complete"])
        self.assertEqual(report["archived"], 2)  # ROOT_A + CHILD unlisted
        snapshot = self.snapshot(feed, ROOT_A)
        self.assertFalse(snapshot["present"])
        feed.close()


class GenericDiscoveryTests(FeedFixture):
    """The generic poll(discover, fetch, pending) seam stays available."""

    def base_tree(self):
        return {ROOT_A: conversation(ROOT_A, children=[CHILD]),
                CHILD: conversation(CHILD, parent=ROOT_A)}

    def test_incomplete_discovery_never_reconciles(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        feed.poll(FakeDiscover([ROOT_A]), fetch)
        self.payloads(feed)
        report = feed.poll(FakeDiscover("raise"), FakeFetch(self.base_tree()))
        self.assertFalse(report["complete"])
        self.assertEqual(report["discovery_incomplete"], 1)
        snapshot = self.snapshot(feed, ROOT_A)
        self.assertTrue(snapshot["present"])
        feed.close()

    def test_ledger_exception_fails_closed(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()

        def exploding():
            raise OSError("synthetic store failure")

        with self.assertRaises(OSError):
            feed.poll(FakeDiscover([]), fetch, pending=exploding)
        feed.close()

    def test_malformed_ledger_rejected(self):
        fetch = FakeFetch(self.base_tree())
        feed = self.make_feed()
        for bad in ([ROOT_A.upper()], "not-a-list", {1: 2}):
            feed2 = self.make_feed(path=os.path.join(
                self._tmp.name, "ledger-%s.sqlite" % id(bad)))
            with self.assertRaises(FeedError) as caught:
                feed2.poll(FakeDiscover([]), fetch, pending=lambda: bad)
            self.assertEqual(caught.exception.code, "bad_metadata")
            feed2.close()
        feed.close()


class RootLifecycleTests(FeedFixture):
    def setUp(self):
        super().setUp()
        self.tree = {
            ROOT_A: conversation(ROOT_A, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT_A),
        }

    def poll(self, feed, tree):
        return feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))

    def test_replay_is_stable(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        pending = feed.pending_count()
        self.assertEqual(pending, 4)  # root create+workspace, child create+workspace
        report = self.poll(feed, self.tree)
        self.assertEqual(report["created"], 0)
        self.assertEqual(report["updated"], 0)
        self.assertEqual(feed.pending_count(), pending)
        self.assertEqual(len(self.payloads(feed)), pending)
        feed.close()

    def test_status_changes_emit_strictly_advancing_ids(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        tree = dict(self.tree)
        tree[ROOT_A] = conversation(ROOT_A, children=[CHILD], status="running")
        self.poll(feed, tree)
        tree[ROOT_A] = conversation(ROOT_A, children=[CHILD],
                                    status="finished")
        self.poll(feed, tree)
        outcomes = [p for p in self.payloads(feed) if p["kind"] == "outcome"]
        self.assertEqual(len(outcomes), 1)
        self.assertEqual(outcomes[0]["data"]["state"], "finished")
        feed.close()

    def test_repeated_change_back_does_not_collide(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.assertEqual(len(self.payloads(feed)), 4)
        tree = dict(self.tree)
        tree[ROOT_A] = conversation(ROOT_A, children=[CHILD], status="running")
        report = self.poll(feed, tree)
        self.assertEqual(report["updated"], 1)
        tree[ROOT_A] = conversation(ROOT_A, children=[CHILD], status="idle")
        report = self.poll(feed, tree)
        self.assertEqual(report["updated"], 1)
        ids = [p["id"] for p in self.payloads(feed) if "state" in p["data"]]
        self.assertEqual(len(ids), 2)
        self.assertEqual(len(set(ids)), 2)
        feed.close()

    def test_root_parent_change_emits_newer_link(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.payloads(feed)
        # ROOT_A moves under a different (unmirrored) parent while still
        # listed: the edge is reported as-is, never validated against
        # mirrored nodes.
        tree = dict(self.tree)
        tree[ROOT_A] = conversation(ROOT_A, parent=OTHER, children=[CHILD])
        report = self.poll(feed, tree)
        payloads = self.payloads(feed)
        links = [p for p in payloads if p["kind"] == "link"]
        self.assertEqual(len(links), 1)
        self.assertEqual(links[0]["node"], "canvas:" + ROOT_A)
        self.assertEqual(links[0]["data"], {"parent": "canvas:" + OTHER})
        self.assertEqual(report["archived"], 0)
        feed.close()

    def test_root_archive_then_unarchive(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        tree = dict(self.tree)
        tree[ROOT_A] = conversation(ROOT_A, archived=True, children=[CHILD])
        self.poll(feed, tree)
        archived = [p for p in self.payloads(feed)
                    if p["data"].get("archived") is True]
        self.assertEqual(len(archived), 1)
        tree[ROOT_A] = conversation(ROOT_A, archived=False, children=[CHILD])
        self.poll(feed, tree)
        active = [p for p in self.payloads(feed)
                  if p["data"].get("archived") is False]
        self.assertEqual(len(active), 1)
        feed.close()

    def test_root_removed_emits_archive_and_children_unlisted(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.payloads(feed)
        tree = dict(self.tree)
        tree[ROOT_A] = None  # valid 404: authoritative absence
        report = self.poll(feed, tree)
        payloads = self.payloads(feed)
        self.assertTrue(report["complete"])
        self.assertEqual(report["archived"], 2)  # root removed + child unlisted
        archived = [p for p in payloads if p["data"].get("archived") is True]
        self.assertEqual(len(archived), 2)
        feed.close()

    def test_root_error_is_not_disappearance(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.assertEqual(len(self.payloads(feed)), 4)
        tree = dict(self.tree)
        tree[ROOT_A] = "raise"  # error/partial: NEVER evidence of disappearance
        report = self.poll(feed, tree)
        self.assertFalse(report["complete"])
        self.assertEqual(report["incomplete_fetches"], 1)
        self.assertEqual(report["archived"], 0)
        self.assertEqual(report["updated"], 0)
        snapshot = self.snapshot(feed, ROOT_A)
        self.assertTrue(snapshot["present"])
        feed.close()

    def test_root_revocation_archives_and_stops_descent(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.payloads(feed)
        tree = dict(self.tree)
        tree[ROOT_A] = conversation(ROOT_A, forestroot="elsewhere",
                                    children=[CHILD])
        fetch2 = FakeFetch(tree)
        report = feed.poll_roots(roots_payload([ROOT_A]), fetch2)
        payloads = self.payloads(feed)
        self.assertEqual(report["excluded"], 1)
        # Root revoked + its delisted child reconciled as unlisted.
        self.assertEqual(report["archived"], 2)
        # The revoked root's subtree is NOT descended into.
        self.assertNotIn(CHILD, fetch2.calls)
        archived = [p for p in payloads if p["data"].get("archived") is True]
        self.assertEqual(len(archived), 2)
        feed.close()

    def test_root_explanation_transition_hides_subtree(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.payloads(feed)
        tree = dict(self.tree)
        tree[ROOT_A] = conversation(ROOT_A, explanation=True,
                                    children=[CHILD])
        fetch2 = FakeFetch(tree)
        report = feed.poll_roots(roots_payload([ROOT_A]), fetch2)
        self.assertEqual(report["explanation_skipped"], 1)
        # Root hidden + its delisted child reconciled as unlisted.
        self.assertEqual(report["archived"], 2)
        self.assertNotIn(CHILD, fetch2.calls)  # subtree skipped
        feed.close()

    def test_new_explanation_root_never_mirrored(self):
        tree = {ROOT_A: conversation(ROOT_A, explanation=True,
                                     children=[CHILD]),
                CHILD: conversation(CHILD, parent=ROOT_A)}
        fetch = FakeFetch(tree)
        feed = self.make_feed()
        report = feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.assertEqual(report["explanation_skipped"], 1)
        self.assertEqual(report["created"], 0)
        # ROOT_A fetched once to learn its tag; its subtree never read.
        self.assertEqual(fetch.calls, [ROOT_A])
        feed.close()

    def test_reappearance_while_archived_stays_hidden(self):
        fetch = FakeFetch(self.tree)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), fetch)
        self.payloads(feed)
        tree = dict(self.tree)
        tree[ROOT_A] = None
        self.poll(feed, tree)
        self.payloads(feed)
        # Re-listed but STILL archived: hidden, no intermediate event.
        tree[ROOT_A] = conversation(ROOT_A, archived=True, status="running",
                                    children=[])
        report = self.poll(feed, tree)
        payloads = self.payloads(feed)
        self.assertEqual(report["hidden"], 1)
        self.assertEqual(payloads, [])
        # Unarchived: exactly one recovery, then the state event.
        tree[ROOT_A] = conversation(ROOT_A, archived=False, status="running",
                                    children=[])
        report = self.poll(feed, tree)
        payloads = self.payloads(feed)
        self.assertEqual(report["recovered"], 1)
        self.assertEqual(len([p for p in payloads
                              if p["data"].get("archived") is False]), 1)
        self.assertEqual(len([p for p in payloads if p["kind"] == "turn"]), 1)
        feed.close()


class TraversalParityTests(FeedFixture):
    """Subtree traversal keeps the M8 Mirror's bounded/fail-closed parity."""

    def tree_with_child(self, **overrides):
        child = conversation(CHILD, parent=ROOT_A)
        child.update(overrides)
        return {
            ROOT_A: conversation(ROOT_A, children=[CHILD]),
            CHILD: child,
        }

    def assert_poll_rejected(self, tree, code, discover=None):
        feed = self.make_feed(path=os.path.join(
            self._tmp.name, "reject-%s.sqlite" % code))
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))
        self.assertEqual(caught.exception.code, code)
        self.assertEqual(feed.pending_count(), 0)
        self.assertEqual(feed.db.execute(
            "SELECT COUNT(*) FROM nodes").fetchone()[0], 0)
        feed.close()

    def test_edge_mismatch(self):
        self.assert_poll_rejected(
            self.tree_with_child(parent_conversation_id=OTHER),
            "edge_mismatch")

    def test_id_mismatch(self):
        tree = self.tree_with_child()
        tree[CHILD]["id"] = OTHER
        self.assert_poll_rejected(tree, "bad_metadata")

    def test_bad_created_at(self):
        self.assert_poll_rejected(
            self.tree_with_child(created_at="not-a-timestamp"),
            "bad_metadata")

    def test_naive_timestamp_rejected(self):
        self.assert_poll_rejected(
            self.tree_with_child(created_at="2024-01-01T00:00:00"),
            "bad_metadata")

    def test_bad_children_list(self):
        self.assert_poll_rejected(
            self.tree_with_child(sub_conversation_ids=[OTHER, "nope"]),
            "bad_metadata")

    def test_repeated_child_ids_rejected(self):
        self.assert_poll_rejected(
            {ROOT_A: conversation(ROOT_A, children=[CHILD, CHILD]),
             CHILD: conversation(CHILD, parent=ROOT_A)},
            "bad_metadata")

    def test_malformed_archive_flag_never_guessed_active(self):
        child = conversation(CHILD, parent=ROOT_A)
        child["tags"]["archived"] = "yes"
        self.assert_poll_rejected(
            {ROOT_A: conversation(ROOT_A, children=[CHILD]), CHILD: child},
            "bad_metadata")

    def test_noncanonical_ids_never_relabeled(self):
        upper = ROOT_A.upper()
        tree = {upper: conversation(upper),
                ROOT_A: conversation(ROOT_A, children=[upper])}
        # The candidate itself is rejected before any fetch.
        feed = self.make_feed()
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([upper]), FakeFetch(tree))
        self.assertEqual(caught.exception.code, "bad_metadata")
        feed.close()
        # A non-canonical CHILD id in a listing is rejected too.
        tree2 = {ROOT_A: conversation(ROOT_A, children=[upper]),
                 upper: conversation(upper, parent=ROOT_A)}
        self.assert_poll_rejected(tree2, "bad_metadata")

    def test_cycle(self):
        # A cycle BELOW a root (a root appearing inside its own subtree is
        # refused earlier as root_overlap by design).
        tree = {
            ROOT_A: conversation(ROOT_A, children=[CHILD]),
            CHILD: conversation(CHILD, parent=ROOT_A, children=[GRANDCHILD]),
            GRANDCHILD: conversation(GRANDCHILD, parent=CHILD,
                                     children=[CHILD]),
        }
        self.assert_poll_rejected(tree, "cycle")

    def test_depth_overflow_beyond_pin(self):
        descendants = chain_ids(MAX_DEPTH + 1)
        tree = {}
        chain = [ROOT_A] + descendants
        for index, cid in enumerate(chain):
            parent = chain[index - 1] if index else None
            tree[cid] = conversation(cid, parent=parent,
                                     children=chain[index + 1:index + 2])
        self.assert_poll_rejected(tree, "depth")

    def test_strict_deep_tree_within_pin(self):
        descendants = chain_ids(MAX_DEPTH)  # depths 1..MAX_DEPTH, all allowed
        tree = {}
        chain = [ROOT_A] + descendants
        for index, cid in enumerate(chain):
            parent = chain[index - 1] if index else None
            tree[cid] = conversation(cid, parent=parent,
                                     children=chain[index + 1:index + 2])
        feed = self.make_feed()
        report = feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))
        self.assertTrue(report["complete"])
        self.assertEqual(report["created"], MAX_DEPTH + 1)
        # root create+workspace; each descendant create+workspace.
        self.assertEqual(feed.pending_count(), 2 + 2 * MAX_DEPTH)
        feed.close()

    def test_overflow_aggregated_across_roots(self):
        # The 4096 cap is per poll, aggregated across all mirrored roots.
        children_a = chain_ids(MAX_CONVERSATIONS // 2 + 1)
        children_b = ["%08d-0001-4000-8000-000000000000" % index
                      for index in range(MAX_CONVERSATIONS // 2 + 2,
                                         MAX_CONVERSATIONS + 3)]
        tree = {ROOT_A: conversation(ROOT_A, children=children_a),
                ROOT_B: conversation(ROOT_B, children=children_b)}
        for child in children_a:
            tree[child] = conversation(child, parent=ROOT_A)
        for child in children_b:
            tree[child] = conversation(child, parent=ROOT_B)
        feed = self.make_feed()
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([ROOT_A, ROOT_B]), FakeFetch(tree))
        self.assertEqual(caught.exception.code, "overflow")
        feed.close()

    def test_child_delisting_reconciles_on_complete_poll(self):
        tree = {ROOT_A: conversation(ROOT_A, children=[CHILD]),
                CHILD: conversation(CHILD, parent=ROOT_A)}
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))
        self.payloads(feed)
        tree[ROOT_A] = conversation(ROOT_A, children=[])
        report = feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))
        payloads = self.payloads(feed)
        self.assertTrue(report["complete"])
        self.assertEqual(report["archived"], 1)
        archived = [p for p in payloads if p["data"].get("archived") is True]
        self.assertEqual([p["data"]["archived"] for p in archived], [True])
        snapshot = self.snapshot(feed, CHILD)
        self.assertFalse(snapshot["present"])
        feed.close()

    def test_incomplete_branch_never_reconciles_delisting(self):
        tree = {ROOT_A: conversation(ROOT_A, children=[CHILD]),
                CHILD: conversation(CHILD, parent=ROOT_A),
                ROOT_B: conversation(ROOT_B, children=[GRANDCHILD]),
                GRANDCHILD: conversation(GRANDCHILD, parent=ROOT_B)}
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A, ROOT_B]), FakeFetch(tree))
        self.payloads(feed)
        tree[ROOT_A] = conversation(ROOT_A, children=[])
        tree[GRANDCHILD] = "raise"  # an unresolved branch elsewhere
        report = feed.poll_roots(roots_payload([ROOT_A, ROOT_B]),
                                 FakeFetch(tree))
        self.assertFalse(report["complete"])
        self.assertEqual(report["archived"], 0)
        snapshot = self.snapshot(feed, CHILD)
        self.assertTrue(snapshot["present"])
        feed.close()

    def test_children_processed_in_deterministic_order(self):
        # Reordering the source listing never changes per-node event
        # identity; wire order stays reproducible.
        children = [CHILD, GRANDCHILD, OTHER]
        tree = {ROOT_A: conversation(ROOT_A, children=children)}
        for child in children:
            tree[child] = conversation(child, parent=ROOT_A)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))
        forward = [p["id"] for p in self.payloads(feed)
                   if p["kind"] == "create"]
        feed.close()
        tree[ROOT_A] = conversation(ROOT_A, children=list(reversed(children)))
        feed = self.make_feed(path=os.path.join(self._tmp.name,
                                                "reorder.sqlite"))
        feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))
        reversed_ids = [p["id"] for p in self.payloads(feed)
                        if p["kind"] == "create"]
        feed.close()
        self.assertEqual(forward, reversed_ids)  # sorted-child determinism


class DeliveryTests(FeedFixture):
    def base_tree(self):
        return {ROOT_A: conversation(ROOT_A)}

    def roots_for(self, feed_tree):
        return roots_payload(list(feed_tree))

    def test_many_roots_batched(self):
        children = chain_ids(150)
        tree = {ROOT_A: conversation(ROOT_A, children=children)}
        for child in children:
            tree[child] = conversation(child, parent=ROOT_A)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))
        send = FakeSend()
        feed.drain(send)
        # root: create + workspace; each child: create + workspace.
        self.assertEqual(sum(len(batch) for batch in send.batches), 2 + 150 * 2)
        self.assertTrue(all(len(batch) <= BATCH_LIMIT for batch in send.batches))
        feed.close()

    def test_no_delete_without_204(self):
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(self.base_tree()))
        pending = feed.pending_count()
        with self.assertRaises(FeedError) as caught:
            feed.drain(FakeSend(result=500))
        self.assertEqual(caught.exception.code, "delivery_unconfirmed")
        self.assertEqual(feed.pending_count(), pending)
        with self.assertRaises(FeedError) as caught:
            feed.drain(FakeSend(result=True))  # booleans are not statuses
        self.assertEqual(caught.exception.code, "bad_send_result")
        self.assertEqual(feed.pending_count(), pending)
        sent = feed.drain(FakeSend(result=204))
        self.assertEqual(sent, pending)
        self.assertEqual(feed.pending_count(), 0)
        feed.close()

    def test_send_exception_keeps_rows(self):
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(self.base_tree()))
        pending = feed.pending_count()

        def exploding(batch):
            raise OSError("synthetic")

        with self.assertRaises(OSError):
            feed.drain(exploding)
        self.assertEqual(feed.pending_count(), pending)
        feed.close()

    def test_partial_results_retry_only_the_remainder(self):
        # Two batches: the first confirms (204), the second fails (500).
        # The confirmed batch stays gone; the remainder retries next drain.
        children = chain_ids(BATCH_LIMIT + 10)
        tree = {ROOT_A: conversation(ROOT_A, children=children)}
        for child in children:
            tree[child] = conversation(child, parent=ROOT_A)
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(tree))
        total = feed.pending_count()
        self.assertGreater(total, BATCH_LIMIT)

        results = iter([204, 500])
        with self.assertRaises(FeedError):
            feed.drain(lambda batch: next(results))
        remaining = feed.pending_count()
        self.assertGreater(remaining, 0)
        self.assertLess(remaining, total)
        # The retry delivers exactly the remainder.
        sent = feed.drain(FakeSend(result=204))
        self.assertEqual(sent, remaining)
        self.assertEqual(feed.pending_count(), 0)
        feed.close()

    def test_replay_after_restart_is_byte_identical(self):
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(self.base_tree()))
        pending = feed.pending_count()
        stored = [row[1] for row in feed.db.execute(
            "SELECT id, payload FROM events ORDER BY rowid")]
        feed.close()
        feed = self.make_feed()
        self.assertEqual(feed.pending_count(), pending)
        seen = []
        feed.drain(lambda batch: (seen.extend(batch), 204)[1])
        feed.close()
        # Stored payload strings are the wire bytes: identical shape.
        self.assertEqual([json.dumps(p, sort_keys=True) for p in seen], stored)

    def test_payload_shape_on_the_wire(self):
        feed = self.make_feed()
        feed.poll_roots(roots_payload([ROOT_A]), FakeFetch(self.base_tree()))
        seen = []
        feed.drain(lambda batch: (seen.append(batch), 204)[1])
        self.assertEqual(len(seen), 1)
        for payload in seen[0]:
            self.assertEqual(set(payload), EMITTED_KEYS)
            self.assertIsInstance(payload["t"], float)
        feed.close()


class StorageTests(FeedFixture):
    def test_file_is_private_and_reopenable(self):
        feed = self.make_feed()
        feed.poll_roots(roots_payload([]), FakeFetch({}))
        mode = stat.S_IMODE(os.stat(self.state_path).st_mode)
        self.assertEqual(mode & 0o077, 0)
        feed.close()
        feed2 = self.make_feed()
        feed2.close()

    def test_config_binding_on_reopen(self):
        feed = self.make_feed()
        feed.close()
        for kwargs in ({"workspace": "/other/workspace"},
                       {"scope": OTHER}):
            with self.assertRaises(FeedError) as caught:
                self.make_feed(**kwargs)
            self.assertEqual(caught.exception.code, "config_mismatch")

    def test_non_private_file_rejected(self):
        Path(self.state_path).write_text("")
        os.chmod(self.state_path, 0o644)
        with self.assertRaises(FeedError) as caught:
            self.make_feed()
        self.assertEqual(caught.exception.code, "not_private")

    def test_symlink_file_rejected(self):
        target = Path(self._tmp.name) / "target.sqlite"
        target.write_text("")
        os.chmod(target, 0o600)
        os.symlink(target, self.state_path)
        with self.assertRaises(FeedError) as caught:
            self.make_feed()
        self.assertEqual(caught.exception.code, "not_private")

    def test_non_private_directory_rejected(self):
        public = Path(self._tmp.name) / "public"
        public.mkdir()
        os.chmod(public, 0o755)
        with self.assertRaises(FeedError) as caught:
            self.make_feed(path=str(public / "m9feed.sqlite"))
        self.assertEqual(caught.exception.code, "not_private")
        os.chmod(public, 0o700)

    def test_relative_path_rejected_without_touching_filesystem(self):
        with self.assertRaises(FeedError) as caught:
            RootFeed("relative-m9feed.sqlite", SCOPE, WORKSPACE)
        self.assertEqual(caught.exception.code, "not_private")
        self.assertFalse(Path("relative-m9feed.sqlite").exists())

    def test_hardlinked_file_rejected(self):
        Path(self.state_path).write_text("")
        os.chmod(self.state_path, 0o600)
        twin = Path(self._tmp.name) / "twin"
        os.link(self.state_path, twin)
        try:
            with self.assertRaises(FeedError) as caught:
                self.make_feed()
            self.assertEqual(caught.exception.code, "not_private")
        finally:
            twin.unlink()

    def test_sidecar_files_rejected(self):
        Path(self.state_path).write_text("")
        os.chmod(self.state_path, 0o600)
        Path(self.state_path + "-wal").write_text("")
        try:
            with self.assertRaises(FeedError) as caught:
                self.make_feed()
            self.assertEqual(caught.exception.code, "not_private")
        finally:
            Path(self.state_path + "-wal").unlink()

    def test_unrelated_sqlite_schema_rejected_before_any_write(self):
        foreign = sqlite3.connect(self.state_path)
        foreign.execute("CREATE TABLE unrelated_secrets(x INTEGER)")
        foreign.commit()
        foreign.close()
        os.chmod(self.state_path, 0o600)
        with self.assertRaises(FeedError) as caught:
            self.make_feed()
        self.assertEqual(caught.exception.code, "unrelated_schema")
        probe = sqlite3.connect(self.state_path)
        try:
            names = {row[0] for row in probe.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            self.assertEqual(names, {"unrelated_secrets"})
        finally:
            probe.close()

    def test_m8_style_store_rejected_as_unrelated(self):
        # Independence: an M8-shaped store (events/conversations/meta/config)
        # is NOT this feed's schema and is rejected untouched.
        m8_store = sqlite3.connect(self.state_path)
        m8_store.executescript(
            "CREATE TABLE events(id TEXT PRIMARY KEY, payload TEXT NOT NULL);"
            "CREATE TABLE conversations(cid TEXT PRIMARY KEY, snapshot TEXT NOT NULL);"
            "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);"
            "CREATE TABLE config(key TEXT PRIMARY KEY, value TEXT NOT NULL);"
            "INSERT INTO config VALUES('version','1');")
        m8_store.commit()
        m8_store.close()
        os.chmod(self.state_path, 0o600)
        with self.assertRaises(FeedError) as caught:
            self.make_feed()
        self.assertEqual(caught.exception.code, "unrelated_schema")
        probe = sqlite3.connect(self.state_path)
        try:
            names = {row[0] for row in probe.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            self.assertEqual(names, {"events", "conversations", "meta", "config"})
        finally:
            probe.close()

    def test_views_and_triggers_reject_even_owned_schema(self):
        feed = self.make_feed()
        feed.close()
        foreign = sqlite3.connect(self.state_path)
        foreign.execute(
            "CREATE VIEW synthetic_view AS SELECT id FROM events")
        foreign.commit()
        foreign.close()
        with self.assertRaises(FeedError) as caught:
            self.make_feed()
        self.assertEqual(caught.exception.code, "unrelated_schema")

    def test_non_sqlite_file_reports_storage(self):
        Path(self.state_path).write_bytes(b"this is not a database at all")
        os.chmod(self.state_path, 0o600)
        with self.assertRaises(FeedError) as caught:
            self.make_feed()
        self.assertEqual(caught.exception.code, "storage")

    def test_memory_store_works(self):
        feed = RootFeed(":memory:", SCOPE, WORKSPACE)
        feed.poll_roots(roots_payload([ROOT_A]),
                        FakeFetch({ROOT_A: conversation(ROOT_A)}))
        # root create + exact-workspace metadata; idle status emits nothing.
        self.assertEqual(feed.pending_count(), 2)
        feed.close()

    def test_closed_feed_refuses(self):
        feed = self.make_feed()
        feed.close()
        with self.assertRaises(FeedError) as caught:
            feed.poll_roots(roots_payload([]), FakeFetch({}))
        self.assertEqual(caught.exception.code, "closed")

    def test_missing_parent_directory_rejected(self):
        with self.assertRaises(FeedError) as caught:
            self.make_feed(path=os.path.join(self._tmp.name, "no", "dir",
                                             "x.sqlite"))
        self.assertEqual(caught.exception.code, "not_private")


class IndependenceTests(FeedFixture):
    def test_event_id_matches_reporter_shape(self):
        node, kind, source = "canvas:" + ROOT_A, "create", SOURCE_PREFIX + ":meta"
        expected = hashlib.sha256(
            (node + "\0" + kind + "\0" + source).encode()).hexdigest()
        self.assertEqual(event_id(node, kind, source), expected)
        self.assertRegex(expected, r"[a-f0-9]{64}")

    def test_m9_namespace_never_collides_with_m8_shape(self):
        # The same node/kind under the M8 source namespace ('meta') and the
        # M9 namespace ('m9feed:meta') produce DIFFERENT ids: the feeds are
        # independent and can never collide on one another's events.
        node = "canvas:" + ROOT_A
        m8_id = event_id(node, "create", "meta")
        m9_id = event_id(node, "create", SOURCE_PREFIX + ":meta")
        self.assertNotEqual(m8_id, m9_id)

    def test_no_observer_or_events_imports(self):
        # Static guard: the feed library never imports the live observer or
        # the events package (stdlib only). Prose mentions in docstrings are
        # fine; import statements are not.
        import re
        import tools.m9.feed.feed as feed_module
        source = Path(feed_module.__file__).read_text()
        imported = re.findall(r"^\s*(?:from|import)\s+([A-Za-z0-9_.]+)",
                              source, re.M)
        self.assertTrue(imported)
        for name in imported:
            self.assertNotEqual(name.split(".")[0], "darkforest")


class HelperTests(unittest.TestCase):
    def test_canonical_conversation_id(self):
        self.assertEqual(canonical_conversation_id(ROOT_A), ROOT_A)
        self.assertIsNone(canonical_conversation_id("nope"))
        self.assertIsNone(canonical_conversation_id(None))
        self.assertIsNone(canonical_conversation_id(ROOT_A.upper()))
        self.assertIsNone(canonical_conversation_id("{" + ROOT_A + "}"))
        self.assertIsNone(canonical_conversation_id("urn:uuid:" + ROOT_A))

    def test_status_table_covers_validate_vocabularies(self):
        from tools.m9.feed import ACTIVITIES
        for state, activity in STATUS_TABLE.values():
            self.assertIn(state, STATES)
            self.assertIn(activity, ACTIVITIES)

    def test_pins(self):
        from tools.m9.feed import TIME_STEP, STATE_VERSION
        self.assertEqual(MAX_DEPTH, 64)
        self.assertEqual(MAX_CONVERSATIONS, 4096)
        self.assertEqual(DISCOVERY_LIMIT, 64)
        self.assertEqual(BATCH_LIMIT, 100)
        self.assertEqual(TIME_STEP, 0.001)
        self.assertEqual(STATE_VERSION, 1)
        self.assertEqual(SOURCE_PREFIX, "m9feed")


if __name__ == "__main__":
    unittest.main()
