"""M9 root-discovery feed: scoped discovery + metadata-only mirroring of
the authorized roots of ONE separate M9 workspace deployment, with a
durable independent queue/cursor.

Scope model (contract.md):

* M9 is a SEPARATE workspace deployment. Its scope is a FRESH canonical
  UUID ``forestroot`` scope MARKER shared by its roots — NOT another
  conversation, and never the M8 anchor (the M9 CLI never fetches M8).
  The scope is ``RootFeed(path, scope, workspace)``: the scope marker
  UUID plus the exact workspace string. There is NO anchor witness.
* Scoped discovery arrives as the EXACT authorized roots response
  ``{"scope": <uuid>, "roots": [uuid, ...], "pending": [uuid, ...]}``
  (``poll_roots``): the complete authorized list for that ONE workspace,
  ``pending`` a subset of ``roots``, served by the operator-provisioned
  scope-restricted observer Bearer. The library never lists and never
  reads messages; the generic ``poll(discover, fetch, pending)`` seam
  stays available for other integrations.
* Every root is independently authorized by its own metadata GET
  (``tags.forestroot`` EQUALS the scope marker + exact ``workspace.working_dir``)
  — the discovery payload alone never authorizes. Out-of-scope roots are
  counted and skipped; scope-bound violations fail closed and are never
  silently skipped over.
* Roots are mirrored whole (create with the real parent edge, exact
  workspace, lifecycle metadata, mapped execution state) with the same
  bounded/fail-closed traversal discipline as the M8 Mirror.

Pinned properties:

* METADATA ONLY — lifecycle facts only. Never bodies, transcripts, titles,
  profiles, placeholders, credentials or ownership. The feed NEVER creates
  conversations and NEVER assigns ownership from feed data (the store is
  the claim authority).
* NO DUPLICATE ROOTS — candidates are a SET (deduped, deterministically
  ordered, reordering-tolerant); an already-mirrored root is re-polled, not
  re-created; a candidate overlapping an existing mirrored tree fails
  closed (``root_overlap``).
* INDEPENDENT QUEUE/CURSOR — its own private SQLite store (schema
  ``events/nodes/meta/config``), its own config binding
  (version/scope/workspace), its own cursor. The M8 queue,
  bearer, dataset and observer are never contacted. M9 event sources live
  in their OWN namespace (``m9feed:...``) so M9 event ids can never
  collide with M8's for the same node.
* AT-LEAST-ONCE DELIVERY — pending rows are deleted only after the
  injected ``send`` reports HTTP 204; anything else stays pending for the
  next drain (retry/partial results: confirmed batches are gone, the rest
  retry; payloads replay byte-identically).
* HONEST PENDING CREATION — a discovered candidate whose fetch is
  incomplete or authoritatively absent is NEVER confirmed and NEVER
  archived; when an optional pending-creation ledger (store reservations)
  is injected, such candidates are counted ``pending_unconfirmed`` instead
  of being guessed as disappeared or unconfirmed noise.
* BOUNDED — depth 64 per root walk, 4096 nodes per poll (the hard PG cap,
  aggregated across roots), 64 discovery candidates, 100 per batch.
  Overflow, cycles and exact-id/edge violations fail closed.
* STRICT IDENTIFIERS — canonical lowercase UUIDs or rejected (never
  relabelled); malformed archive/explanation flags rejected, never guessed
  active; the constructor workspace is an exact absolute path.
* RECONCILIATION (complete polls only) — previously present nodes the
  discovery/tree no longer lists are archived (``m9feed:<seq>:unlisted``);
  incomplete discovery or an incomplete fetch NEVER reconciles.

Stdlib only. ``darkforest.observers`` / ``darkforest.events`` are never
imported, edited, run or redirected.
"""

from __future__ import annotations

import datetime
import hashlib
import json
import os
import re
import sqlite3
import stat
import time
from pathlib import Path

# --------------------------------------------------------------------- pins

STATE_VERSION = 1
MAX_DEPTH = 64
# Hard PG cap for the whole poll, aggregated across all mirrored roots;
# any source sample stays separate from this bound.
MAX_CONVERSATIONS = 4096
# Candidates per discovery call. Milestone handoffs create few roots per
# poll; the pin keeps a runaway discovery provider from bounding the feed.
DISCOVERY_LIMIT = 64
BATCH_LIMIT = 100
# Strict per-node time advance for change events (seconds).
TIME_STEP = 0.001
# M9 source namespace: M9 event ids NEVER collide with M8's for the same
# node/kind (independent feeds, independent id namespaces).
SOURCE_PREFIX = "m9feed"

# Closed vocabularies pinned by core/ingest/Validate.scala and
# darkforest/web/ingestion.py (states/activities).
STATES = frozenset({"running", "waiting", "finished", "failed", "idle", "paused"})
ACTIVITIES = frozenset(
    {"thinking", "tool", "writing", "reading", "web search", "waiting", "idle"}
)

# execution_status -> (RunState wire, RunActivity wire), mirroring the
# canvas-mode mapping in darkforest/observers/observe.py. Unknown statuses
# emit no state event (counted), never a guessed one.
STATUS_TABLE = {
    "idle": ("idle", "idle"),
    "running": ("running", "thinking"),
    "waiting_for_confirmation": ("waiting", "waiting"),
    "paused": ("paused", "idle"),
    "finished": ("finished", "idle"),
    "error": ("failed", "idle"),
    "stuck": ("paused", "idle"),
}

_WORKSPACE = re.compile(r"[^\x00-\x1f\x7f]{1,4096}\Z")

# The exact tables this feed owns; anything else in an existing schema is
# an unrelated database and is rejected before any write. (M8 owns
# 'conversations'; this feed owns 'nodes' — the stores can never be
# confused for one another.)
_OWNED_TABLES = frozenset({"events", "nodes", "meta", "config"})


class FeedError(Exception):
    """Fail-closed refusal. ``code`` is from the closed vocabulary below."""

    CLOSED_CODES = frozenset({
        "invalid_scope",
        "invalid_workspace",
        "invalid_ingest_url",
        "not_private",
        "unrelated_schema",
        "storage",
        "config_mismatch",
        "closed",
        "scope_mismatch",
        "bad_metadata",
        "edge_mismatch",
        "cycle",
        "depth",
        "overflow",
        "root_overlap",
        "delivery_unconfirmed",
        "bad_send_result",
    })

    def __init__(self, code):
        if code not in FeedError.CLOSED_CODES:
            code = "bad_metadata"
        super().__init__(code)
        self.code = code


def event_id(node, kind, source):
    """Byte-identical to ``darkforest.observers.reporter.event_id`` shapes:
    sha256 hexdigest over ``node + NUL + kind + NUL + source``. Replicated
    (not imported) to keep this library standalone; pinned by tests."""
    return hashlib.sha256((node + "\0" + kind + "\0" + source).encode()).hexdigest()


_CANONICAL_UUID = re.compile(
    r"[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\Z"
)


def canonical_conversation_id(value):
    """Canonical lowercase UUID string, or None.

    STRICT: uppercase, braces, URN prefixes and every other variant are
    REJECTED, never relabelled — an id is either already canonical or it
    is not a conversation id.
    """
    if isinstance(value, str) and _CANONICAL_UUID.fullmatch(value):
        return value
    return None


def parse_timestamp(value):
    """Epoch seconds for a timezone-aware ISO-8601 string, else None."""
    if not isinstance(value, str) or not value or len(value) > 64:
        return None
    try:
        parsed = datetime.datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    if parsed.tzinfo is None:
        return None
    seconds = parsed.timestamp()
    return seconds if 0 < seconds < 253402300800.0 else None


def _node(cid):
    return "canvas:" + cid


def _check_root_id(value, code):
    cid = canonical_conversation_id(value)
    if cid is None and isinstance(value, str) and value.startswith("canvas:"):
        cid = canonical_conversation_id(value[len("canvas:"):])
    if cid is None:
        raise FeedError(code)
    return cid


def _check_workspace(value):
    # Server parity (PrivateMain contract): exact nonempty ABSOLUTE path,
    # no whitespace anywhere, no empty/"."/".." segments.
    if (not isinstance(value, str) or not value.startswith("/")
            or len(value) > 4096
            or any(char.isspace() or ord(char) < 0x20 or ord(char) == 0x7f
                   for char in value)):
        raise FeedError("invalid_workspace")
    if any(segment in ("", ".", "..") for segment in value.split("/")[1:]):
        raise FeedError("invalid_workspace")
    return value


def _connect_private(path, expected_config):
    """Open the private store with the M8-pinned privacy guards:

    * ':memory:' stays the guarded ephemeral audit mode (library only).
    * The file path must be absolute; NO ancestor of the containing
      directory may be a symlink; the directory must exist, be a
      non-symlink directory with mode exactly 0700 and owned by us.
    * No symlink file; no sidecar (-wal/-shm/-journal) — lexists, so a
      BROKEN sidecar symlink also rejects; no hard link (nlink must
      be 1); no group/world permission bits; owned regular file only.
    * An existing database is inspected READ-ONLY BEFORE any
      create/insert: any view or trigger rejects; the table set must be
      a subset of this feed's tables; any existing schema WITHOUT a
      config proof is foreign and rejects; every existing config key must
      match the expected value. Unreadable/non-SQLite files -> 'storage'.
      An empty new file is permitted.
    """
    if path == ":memory:":
        return sqlite3.connect(":memory:")
    target = Path(path)
    if not target.is_absolute():
        raise FeedError("not_private")
    directory = target.parent
    for ancestor in [directory] + list(directory.parents):
        if ancestor.is_symlink():
            raise FeedError("not_private")
    if not directory.is_dir():
        raise FeedError("not_private")
    directory_stat = os.stat(str(directory))
    if (not stat.S_ISDIR(directory_stat.st_mode)
            or stat.S_IMODE(directory_stat.st_mode) != 0o700
            or directory_stat.st_uid != os.getuid()):
        raise FeedError("not_private")
    if target.is_symlink():
        raise FeedError("not_private")
    for suffix in ("-wal", "-shm", "-journal"):
        if os.path.lexists(str(target.with_name(target.name + suffix))):
            raise FeedError("not_private")
    if target.exists():
        file_stat = os.stat(str(target))
        if (not stat.S_ISREG(file_stat.st_mode)
                or stat.S_IMODE(file_stat.st_mode) & 0o077
                or file_stat.st_nlink != 1
                or file_stat.st_uid != os.getuid()):
            raise FeedError("not_private")
        # Schema gate BEFORE any create/insert: read-only inspection only.
        try:
            probe = sqlite3.connect(target.as_uri() + "?mode=ro", uri=True)
            try:
                rows = probe.execute(
                    "SELECT type, name FROM sqlite_master").fetchall()
                if any(kind in ("view", "trigger") for kind, _ in rows):
                    raise FeedError("unrelated_schema")
                names = {name for kind, name in rows if kind == "table"}
                if not names <= _OWNED_TABLES:
                    raise FeedError("unrelated_schema")
                if names and "config" not in names:
                    # Existing schema without the feed's config proof is
                    # foreign (even when it owns an 'events' table).
                    raise FeedError("unrelated_schema")
                if "config" in names:
                    for key, value in probe.execute(
                            "SELECT key, value FROM config"):
                        if expected_config.get(key) != value:
                            raise FeedError("config_mismatch")
            finally:
                probe.close()
        except sqlite3.Error:
            raise FeedError("storage")
    else:
        try:
            descriptor = os.open(str(target),
                                 os.O_CREAT | os.O_EXCL | os.O_RDWR, 0o600)
            os.close(descriptor)
        except OSError:
            raise FeedError("not_private")
    try:
        connection = sqlite3.connect(str(target))
    except sqlite3.Error:
        raise FeedError("storage")
    return connection


def _parse_conversation(cid, info):
    """Validate one fetched conversation dict; fail closed on anything that
    is not exactly the pinned metadata schema. Returns normalized fields.
    Malformed archive/explanation flags (present but not "true"/"false")
    are rejected, never guessed as active; repeated child ids are
    rejected."""
    if not isinstance(info, dict):
        raise FeedError("bad_metadata")
    if canonical_conversation_id(info.get("id")) != cid:
        raise FeedError("bad_metadata")
    tags = info.get("tags")
    if not isinstance(tags, dict):
        raise FeedError("bad_metadata")

    def flag(key):
        value = tags.get(key)
        if value is None:
            return False
        if value not in ("true", "false"):
            raise FeedError("bad_metadata")
        return value == "true"

    workspace = info.get("workspace")
    working_dir = workspace.get("working_dir") if isinstance(workspace, dict) else None
    if not isinstance(working_dir, str) or not _WORKSPACE.fullmatch(working_dir):
        raise FeedError("bad_metadata")
    created = parse_timestamp(info.get("created_at"))
    if created is None:
        raise FeedError("bad_metadata")
    status = info.get("execution_status")
    if not isinstance(status, str) or not status:
        raise FeedError("bad_metadata")
    children = info.get("sub_conversation_ids")
    if not isinstance(children, list) or any(
            canonical_conversation_id(child) != child for child in children):
        raise FeedError("bad_metadata")
    if len(set(children)) != len(children):
        raise FeedError("bad_metadata")
    parent = info.get("parent_conversation_id")
    if parent is not None and canonical_conversation_id(parent) != parent:
        raise FeedError("bad_metadata")
    return {
        "cid": cid,
        "forestroot": tags.get("forestroot"),
        "archived": flag("archived"),
        "explanation": flag("forestexplanation"),
        "working_dir": working_dir,
        "created": created,
        "status": status,
        "children": [canonical_conversation_id(child) for child in children],
        "parent": parent,
    }


def _decode_snapshot(raw):
    try:
        data = json.loads(raw)
    except ValueError:
        raise FeedError("bad_metadata")
    if (not isinstance(data, dict)
            or not isinstance(data.get("present"), bool)
            or not isinstance(data.get("archived"), bool)
            or not isinstance(data.get("seq"), int)
            or isinstance(data.get("seq"), bool)
            or not isinstance(data.get("last_t"), (int, float))):
        raise FeedError("bad_metadata")
    return data


class _PollState:
    """Per-poll accumulator: bounded, exact-edge, fail closed.

    One instance per ``RootFeed.poll`` call; all emitted payloads and
    snapshot writes are collected here and committed by the caller in a
    single transaction. ``existing`` (loaded at poll start) drives
    duplicate-root detection and reconciliation; ``snapshots``/``root_of``
    carry this poll's updates.
    """

    def __init__(self, db, now, scope):
        self.db = db
        self.now = now
        self.scope = scope
        self.payloads = []
        self.snapshots = {}      # cid -> updated snapshot dict
        self.root_of = {}        # cid -> root_cid attribution
        self.visited = set()
        self.infos = {}
        self.visits = 0
        self.existing = {}       # cid -> (root_cid, snapshot) at poll start
        self.existing_roots = [] # sorted root cids at poll start
        self.new_roots = set()   # roots mirrored as candidates THIS poll
        self.candidate_roots = set()  # new-root candidates of THIS poll
        self.discovered = None   # set of candidate ids, or None (incomplete)
        self.pending_ids = None  # frozenset of ledger ids, or None
        self.report = {
            "complete": True,
            "created": 0,
            "updated": 0,
            "archived": 0,
            "recovered": 0,
            "hidden": 0,
            "excluded": 0,
            "out_of_scope": 0,
            "explanation_skipped": 0,
            "unknown_status": 0,
            "incomplete_fetches": 0,
            "discovery_incomplete": 0,
            "duplicate_roots": 0,
            "pending_unconfirmed": 0,  # honest pending-creation count
            "unconfirmed_candidates": 0,
        }

    # -- load -----------------------------------------------------------------

    def load_existing(self):
        rows = self.db.execute(
            "SELECT cid, root_cid, snapshot FROM nodes").fetchall()
        for cid, root_cid, raw in rows:
            self.existing[cid] = (root_cid, _decode_snapshot(raw))
            self.root_of[cid] = root_cid
        self.existing_roots = sorted(
            cid for cid, (root_cid, _) in self.existing.items()
            if cid == root_cid)

    # -- emit helpers ---------------------------------------------------------

    def record(self, node, kind, source, t, data):
        self.payloads.append({
            "id": event_id(node, kind, source),
            "node": node,
            "t": t,
            "kind": kind,
            "data": data,
        })

    def source(self, seq, field):
        return "%s:%d:%s" % (SOURCE_PREFIX, seq, field)

    def next_t(self, last_t):
        """Strictly advancing per-node time: never a tie, never a repeat."""
        return max(self.now, last_t + TIME_STEP)

    def archive(self, node, previous, reason):
        """Emit an archive event and the updated snapshot for a node going
        hidden (removed, revoked, unlisted, explanation-hidden)."""
        seq = previous["seq"] + 1
        t = self.next_t(previous["last_t"])
        self.record(node, "metadata", self.source(seq, reason), t,
                    {"archived": True})
        self.report["archived"] += 1
        return {**previous, "present": False, "archived": True,
                "seq": seq, "last_t": t}

    def _load(self, cid):
        if cid in self.snapshots:
            return self.snapshots[cid]
        entry = self.existing.get(cid)
        return entry[1] if entry else None

    # -- scope checks ----------------------------------------------------------

    def in_scope(self, parsed):
        return (parsed["forestroot"] == self.scope["forestroot"]
                and parsed["working_dir"] == self.scope["workspace"])

    # -- fetch discipline ------------------------------------------------------

    def fetch_branch(self, cid, fetch):
        """One authorized metadata GET. An exception is an INCOMPLETE branch:
        unresolved, NOT an authoritative disappearance. Returns the info
        dict, None (authoritative absence) or raises FeedError."""
        try:
            return fetch(cid)
        except FeedError:
            raise
        except Exception:
            self.report["incomplete_fetches"] += 1
            self.report["complete"] = False
            return "incomplete"

    # -- new root candidate ----------------------------------------------------

    def handle_new_root(self, cid, fetch):
        """Authorize and mirror ONE discovered new root (an existing node
        under another root and any overlap are rejected by the caller)."""
        info = self.fetch_branch(cid, fetch)
        if info == "incomplete":
            # Honest pending creation: the branch could not be resolved. If
            # the store still holds a pending reservation for this id, count
            # it as pending (creation may still complete); never archive,
            # never confirm, never guess.
            if self.pending_ids is not None and cid in self.pending_ids:
                self.report["pending_unconfirmed"] += 1
            return
        if info is None:
            # Authoritative absence of a never-mirrored candidate: pending
            # reservation (honest — creation may still complete) or plain
            # discovery noise. Nothing is emitted either way.
            if self.pending_ids is not None and cid in self.pending_ids:
                self.report["pending_unconfirmed"] += 1
            else:
                self.report["unconfirmed_candidates"] += 1
            return
        parsed = _parse_conversation(cid, info)
        self.infos[cid] = parsed
        if not self.in_scope(parsed):
            # Unauthorized candidate: the discovery provider's scope leaked.
            # Counted and skipped — NEVER mirrored, never descended into.
            self.report["out_of_scope"] += 1
            return
        if parsed["explanation"]:
            # Observer parity: explanation runs are hidden WHOLE — no
            # emission and no descent into the subtree.
            self.report["explanation_skipped"] += 1
            return
        node = _node(cid)
        self.root_of[cid] = cid
        self.new_roots.add(cid)
        self.snapshots[cid] = self._mirror_node(node, cid, parsed, None)
        self.report["created"] += 1
        self.visited.add(cid)
        self._descend(parsed, cid, 0, frozenset(), fetch, cid)

    # -- existing root re-poll ---------------------------------------------------

    def handle_existing_root(self, cid, fetch):
        """Re-poll ONE already-mirrored root: scope drift and absence are
        permission loss / authoritative removal; everything else mirrors."""
        info = self.fetch_branch(cid, fetch)
        previous = self._load(cid)
        if info == "incomplete":
            return
        if info is None:
            if previous is not None and previous["present"]:
                self.snapshots[cid] = self.archive(_node(cid), previous,
                                                   "removed")
            elif self.pending_ids is not None and cid in self.pending_ids:
                self.report["pending_unconfirmed"] += 1
            return
        parsed = _parse_conversation(cid, info)
        self.infos[cid] = parsed
        if not self.in_scope(parsed):
            # Revocation: the root moved away from the authorized scope.
            self.report["excluded"] += 1
            if previous is not None and previous["present"]:
                self.snapshots[cid] = self.archive(_node(cid), previous,
                                                   "revoked")
            elif previous is not None:
                self.snapshots[cid] = {**previous, "present": False}
            return
        if parsed["explanation"]:
            self.report["explanation_skipped"] += 1
            if previous is not None and previous["present"]:
                self.snapshots[cid] = self.archive(_node(cid), previous,
                                                   "hidden")
            return
        node = _node(cid)
        self.root_of[cid] = cid
        before = len(self.payloads)
        self.snapshots[cid] = self._mirror_node(node, cid, parsed, previous)
        if previous is None:
            self.report["created"] += 1
        elif len(self.payloads) > before:
            self.report["updated"] += 1
        self.visited.add(cid)
        self._descend(parsed, cid, 0, frozenset(), fetch, cid)

    # -- subtree traversal (M8 Mirror parity) ------------------------------------

    def handle_child(self, cid, listing_parent, depth, path, fetch, root_cid):
        existing_root = self.existing.get(cid)
        if ((existing_root is not None and existing_root[0] == cid)
                or cid in self.new_roots):
            # A mirrored root can never be a node of ANOTHER root's tree:
            # that is overlapping scope, not a new root beyond it.
            raise FeedError("root_overlap")
        if cid in path:
            raise FeedError("cycle")
        if cid in self.candidate_roots:
            # A candidate new root can never be a node of ANOTHER root's
            # tree — regardless of processing order, that is overlapping
            # scope. Refuse BEFORE any fetch of it (fetch-exactly-once).
            raise FeedError("root_overlap")
        # Exact edge: every listing of an already-fetched conversation must
        # match its real parent_conversation_id.
        if listing_parent is not None and cid in self.infos:
            if self.infos[cid]["parent"] != listing_parent:
                raise FeedError("edge_mismatch")
        if cid in self.visited:
            return
        self.visited.add(cid)
        self.visits += 1
        if self.visits > MAX_CONVERSATIONS:
            raise FeedError("overflow")
        node = _node(cid)
        info = self.fetch_branch(cid, fetch)
        if info == "incomplete":
            return
        previous = self._load(cid)
        if info is None:
            # Authoritative disappearance: emit archive only if this feed
            # previously held the conversation.
            if previous is not None and previous["present"]:
                self.snapshots[cid] = self.archive(node, previous, "removed")
            return
        parsed = _parse_conversation(cid, info)
        self.infos[cid] = parsed
        self.root_of[cid] = root_cid
        if listing_parent is not None and parsed["parent"] != listing_parent:
            raise FeedError("edge_mismatch")
        if not self.in_scope(parsed):
            # Revocation: the tree no longer carries this conversation
            # (forestroot or workspace moved away from the scope).
            self.report["excluded"] += 1
            if previous is not None and previous["present"]:
                self.snapshots[cid] = self.archive(node, previous, "revoked")
            elif previous is not None:
                self.snapshots[cid] = {**previous, "present": False}
            return
        if parsed["explanation"] and listing_parent is not None:
            # Observer parity: explanation runs are hidden WHOLE — no
            # emission and no descent into the subtree. A previously mirrored
            # conversation that becomes an explanation run is archived
            # (hidden) with its subtree skipped.
            self.report["explanation_skipped"] += 1
            if previous is not None and previous["present"]:
                self.snapshots[cid] = self.archive(node, previous, "hidden")
            return
        before = len(self.payloads)
        self.snapshots[cid] = self._mirror_node(node, cid, parsed, previous)
        if previous is None:
            self.report["created"] += 1
        elif len(self.payloads) > before:
            self.report["updated"] += 1
        self._descend(parsed, cid, depth, path, fetch, root_cid)

    def _descend(self, parsed, cid, depth, path, fetch, root_cid):
        # Deterministic child order: reordering of the source listing never
        # changes per-node event identity (seq-based) and keeps wire order
        # reproducible for identical states.
        for child in sorted(parsed["children"]):
            if depth + 1 > MAX_DEPTH:
                raise FeedError("depth")
            self.handle_child(child, cid, depth + 1, path | {cid}, fetch,
                              root_cid)

    # -- reconciliation (complete polls only) ------------------------------------

    def reconcile(self):
        """Archive previously present conversations the discovery/tree no
        longer lists (delisting, unlisted roots). Incomplete polls never
        reach this method."""
        for cid, (_root_cid, previous) in self.existing.items():
            if cid in self.visited or cid in self.snapshots:
                continue
            if previous["present"]:
                self.snapshots[cid] = self.archive(
                    _node(cid), previous, "unlisted")

    # -- per-node emission (M8 Mirror parity, M9 source namespace) ---------------

    def _mirror_node(self, node, cid, parsed, previous):
        seq = previous["seq"] if previous else 0
        last_t = previous["last_t"] if previous else parsed["created"]

        if previous is None:
            # NEW conversation: create carries the real parent edge in its
            # data (no duplicate separate link event on create). The parent
            # may be outside this feed's mirror — the edge is reported
            # as-is, never validated against mirrored nodes.
            born = parsed["created"]
            data = {"conversation": cid, "state": "idle", "activity": "idle"}
            parent = parsed["parent"]
            if parent is not None and parent != cid:
                data["parent"] = _node(parent)
            self.record(node, "create", SOURCE_PREFIX + ":meta", born, data)
            last_t = max(last_t, born)
            baseline = {"present": False, "archived": False, "status": None,
                        "workspace": None, "parent": parent,
                        "seq": seq, "last_t": last_t}
        elif not previous["present"]:
            if parsed["archived"]:
                # Already-archived reappearance: stays HIDDEN. No
                # intermediate active event, no resurrection of any kind.
                self.report["hidden"] += 1
                return {**previous, "present": False, "archived": True}
            # Recovery: archived gone and the tag says active — emit the
            # single active event, then change detection against held values.
            seq += 1
            last_t = self.next_t(last_t)
            self.record(node, "metadata", self.source(seq, "recovered"),
                        last_t, {"archived": False})
            self.report["recovered"] += 1
            baseline = {**previous, "archived": False}
        else:
            baseline = previous

        # Exact workspace in metadata (first sighting and every change).
        if baseline.get("workspace") != parsed["working_dir"]:
            seq += 1
            last_t = self.next_t(last_t)
            self.record(node, "metadata", self.source(seq, "workspace"),
                        last_t, {"workspace": parsed["working_dir"]})

        # Archived flag: tag truth drives archive/active exactly.
        if baseline.get("archived") != parsed["archived"]:
            seq += 1
            last_t = self.next_t(last_t)
            self.record(node, "metadata", self.source(seq, "archived"),
                        last_t, {"archived": parsed["archived"]})

        # Explicit parent change: a NEWER link event (the create-time edge
        # lives only in create data; never a duplicate link on create).
        new_parent = parsed["parent"]
        old_parent = baseline.get("parent")
        if (previous is not None and new_parent != old_parent
                and new_parent is not None and new_parent != cid):
            seq += 1
            last_t = self.next_t(last_t)
            self.record(node, "link", self.source(seq, "link"), last_t,
                        {"parent": _node(new_parent)})

        # Mapped execution state per Validate (turn when running, otherwise
        # outcome); never a guessed state.
        mapped = STATUS_TABLE.get(parsed["status"])
        previous_status = baseline.get("status")
        previous_mapped = STATUS_TABLE.get(previous_status) \
            if isinstance(previous_status, str) else None
        if mapped is None:
            self.report["unknown_status"] += 1
        elif mapped != previous_mapped and not (
                previous is None and mapped == ("idle", "idle")):
            kind = "turn" if mapped[0] == "running" else "outcome"
            seq += 1
            last_t = self.next_t(last_t)
            self.record(node, kind, self.source(seq, "status"), last_t,
                        {"state": mapped[0], "activity": mapped[1],
                         "progress": last_t})

        return {
            "present": True,
            "archived": parsed["archived"],
            "status": parsed["status"],
            "workspace": parsed["working_dir"],
            "parent": parsed["parent"],
            "forestroot": parsed["forestroot"],
            "seq": seq,
            "last_t": last_t,
        }


class RootFeed:
    """Scoped discovery + metadata-only mirror of the authorized roots of
    ONE separate M9 workspace deployment, with a durable independent
    queue/cursor. The scope is a fresh canonical UUID forestroot marker
    shared by the M9 roots — NOT an anchor conversation; M8 is never
    contacted.

    Usage::

        feed = RootFeed(path, scope, workspace)
        report = feed.poll_roots(payload, fetch)  # EXACT roots response
        report = feed.poll(discover, fetch)       # generic seam;
        report = feed.poll(discover, fetch, pending)  # + pending ledger
        sent = feed.drain(send)                   # send(list[dict]) -> int
        feed.close()
    """

    def __init__(self, path, scope, workspace):
        # The scope marker: a FRESH canonical UUID (forestroot tag value)
        # shared by this workspace's roots. Never an M8 conversation.
        self.forestroot = _check_root_id(scope, "invalid_scope")
        self.workspace = _check_workspace(workspace)
        self.scope = {
            "forestroot": self.forestroot,
            "workspace": self.workspace,
        }
        expected_config = {
            "version": str(STATE_VERSION),
            "scope": self.forestroot,
            "workspace": self.workspace,
        }
        # The read-only precheck (exact owned table set, matching config
        # keys, no views/triggers) runs INSIDE _connect_private, BEFORE
        # any create/insert touches the file.
        self.db = _connect_private(path, expected_config)
        self._closed = False
        try:
            self.db.executescript(
                """CREATE TABLE IF NOT EXISTS events(
                       id TEXT PRIMARY KEY, payload TEXT NOT NULL);
                   CREATE TABLE IF NOT EXISTS nodes(
                       cid TEXT PRIMARY KEY, root_cid TEXT NOT NULL,
                       snapshot TEXT NOT NULL);
                   CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
                   CREATE TABLE IF NOT EXISTS config(key TEXT PRIMARY KEY, value TEXT NOT NULL);"""
            )
            with self.db:
                self.db.executemany(
                    "INSERT OR IGNORE INTO config(key, value) VALUES(?, ?)",
                    sorted(expected_config.items()),
                )
        except sqlite3.Error:
            self.close()
            raise FeedError("storage")
        except FeedError:
            self.close()
            raise

    # ---------------------------------------------------------------- guards

    def _require_open(self):
        if self._closed:
            raise FeedError("closed")

    def close(self):
        if not self._closed:
            self.db.close()
            self._closed = True

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()
        return False

    def pending_count(self):
        self._require_open()
        try:
            return self.db.execute("SELECT COUNT(*) FROM events").fetchone()[0]
        except sqlite3.Error:
            raise FeedError("storage")

    # ------------------------------------------------------------------ poll

    def poll(self, discover, fetch, pending=None):
        """One scoped discovery + bounded mirror pass (generic seam).

        ``discover()`` returns the candidate root ids the CALLER's scope
        authorizes; it is called once per poll. A returned list/tuple is
        COMPLETE within the provider's scope (reconciliation may run); an
        exception is incomplete discovery (nothing is reconciled). The
        library never lists.

        ``fetch(cid)`` performs ONLY the authorized metadata GET and returns
        the metadata dict, or None when authoritatively absent (valid 404),
        or raises for an incomplete branch — an error or partial result is
        NEVER evidence of disappearance and is never reconciled.

        ``pending`` (optional) is the pending-creation ledger: a callable
        returning an iterable of canonical UUID strings still reserved but
        unconfirmed. Cross-checked for honest pending reconciliation only;
        never trusted for mirroring.

        Events, node snapshots and the poll cursor commit in ONE
        transaction; any fail-closed error rolls the whole poll back.
        Returns a sanitized report (closed counters only).
        """
        self._require_open()
        if not callable(discover) or not callable(fetch):
            raise FeedError("bad_metadata")

        # Pending-creation ledger: validate the shape; a ledger failure is
        # a real failure (fail closed), not a branch incompleteness.
        pending_ids = None
        if pending is not None:
            if not callable(pending):
                raise FeedError("bad_metadata")
            raw = pending()
            if not isinstance(raw, (list, tuple, set, frozenset)):
                raise FeedError("bad_metadata")
            for value in raw:
                if canonical_conversation_id(value) is None:
                    raise FeedError("bad_metadata")
            pending_ids = frozenset(raw)

        # Scoped discovery: complete (a returned list/tuple) or incomplete
        # (exception). Shape is strict; duplicates collapse (set semantics —
        # reordering-tolerant); the bound is hard and is NEVER silently
        # skipped over.
        discovered = None
        try:
            raw = discover()
        except FeedError:
            raise
        except Exception:
            raw = None
            incomplete_discovery = True
        else:
            incomplete_discovery = False
        if not incomplete_discovery:
            if not isinstance(raw, (list, tuple)):
                raise FeedError("bad_metadata")
            discovered = self._canonical_id_set(raw)
            if len(discovered) > DISCOVERY_LIMIT:
                raise FeedError("overflow")
        return self._run(fetch, discovered, pending_ids)

    def poll_roots(self, payload, fetch):
        """One pass over the EXACT authorized roots response.

        ``payload`` is the parsed JSON object of ``GET /api/df-m9/roots``
        with EXACTLY the keys ``scope``, ``roots`` and ``pending``:

        * ``scope``: the canonical UUID scope marker; it must EQUAL the
          configured scope (``scope_mismatch`` fails closed).
        * ``roots``: the COMPLETE authorized root id list for this ONE
          workspace (duplicates collapse; > DISCOVERY_LIMIT fails closed —
          never silently truncated).
        * ``pending``: the reserved-but-unconfirmed subset of ``roots``;
          a non-subset is a contract violation (``bad_metadata``).

        ``fetch(cid)`` is the minimal-metadata GET (valid 404 = missing;
        errors/partial are incomplete, never disappearance). Same single
        transaction and report semantics as ``poll``.
        """
        self._require_open()
        if not callable(fetch):
            raise FeedError("bad_metadata")
        if (not isinstance(payload, dict)
                or set(payload) != {"scope", "roots", "pending"}):
            raise FeedError("bad_metadata")
        if canonical_conversation_id(payload["scope"]) != self.forestroot:
            raise FeedError("scope_mismatch")
        roots_raw, pending_raw = payload["roots"], payload["pending"]
        if (not isinstance(roots_raw, (list, tuple))
                or not isinstance(pending_raw, (list, tuple))):
            raise FeedError("bad_metadata")
        roots = self._canonical_id_set(roots_raw)
        if len(roots) > DISCOVERY_LIMIT:
            raise FeedError("overflow")
        pending = self._canonical_id_set(pending_raw)
        if not pending <= roots:
            # The contract pins pending as a subset of roots.
            raise FeedError("bad_metadata")
        return self._run(fetch, roots, pending)

    @staticmethod
    def _canonical_id_set(values):
        ids = set()
        for value in values:
            cid = canonical_conversation_id(value)
            if cid is None:
                raise FeedError("bad_metadata")
            ids.add(cid)
        return ids

    def _run(self, fetch, discovered, pending_ids):
        """Shared traversal/commit core: ``discovered`` is the candidate id
        set, or None when discovery is incomplete (nothing reconciled)."""
        now = time.time()
        try:
            state = _PollState(self.db, now, self.scope)
            state.load_existing()
            state.pending_ids = pending_ids
            if discovered is None:
                state.report["discovery_incomplete"] = 1
                state.report["complete"] = False
            else:
                state.discovered = discovered

            # Candidate pass: new roots only. An existing node under another
            # root fails closed; an existing root is deduplicated (the root
            # pass re-polls it).
            if state.discovered is not None:
                state.candidate_roots = {
                    cid for cid in state.discovered
                    if cid not in state.existing}
                for cid in sorted(state.discovered):
                    if cid in state.existing:
                        root_cid = state.existing[cid][0]
                        if root_cid != cid:
                            raise FeedError("root_overlap")
                        state.report["duplicate_roots"] += 1
                        continue
                    state.handle_new_root(cid, fetch)

            # Root pass: re-poll mirrored roots. With COMPLETE discovery only
            # discovered roots are re-polled (an undiscovered root is delisted
            # and reconciled below); with incomplete discovery every known
            # root is re-polled but NOTHING is reconciled.
            if state.discovered is None:
                roots_to_repoll = state.existing_roots
            else:
                roots_to_repoll = [root for root in state.existing_roots
                                   if root in state.discovered]
            for cid in roots_to_repoll:
                if cid in state.visited:
                    continue
                state.handle_existing_root(cid, fetch)

            if state.report["complete"]:
                state.reconcile()
            payloads, snapshots = state.payloads, state.snapshots

            # ONE transaction: events + node snapshots + cursor together, or
            # nothing.
            with self.db:
                for payload in payloads:
                    self.db.execute(
                        "INSERT OR IGNORE INTO events(id, payload) VALUES(?, ?)",
                        (payload["id"], json.dumps(payload, sort_keys=True)),
                    )
                for cid, snapshot in snapshots.items():
                    self.db.execute(
                        "INSERT OR REPLACE INTO nodes(cid, root_cid, snapshot)"
                        " VALUES(?, ?, ?)",
                        (cid, state.root_of.get(cid, cid),
                         json.dumps(snapshot, sort_keys=True)),
                    )
                self.db.execute(
                    "INSERT OR REPLACE INTO meta(key, value)"
                    " VALUES('last_poll', ?)",
                    (repr(now),),
                )
        except sqlite3.Error:
            raise FeedError("storage")
        report = state.report
        report["pending_after"] = self.pending_count()
        return report

    # ----------------------------------------------------------------- drain

    def drain(self, send):
        """Deliver pending events in stable order; delete ONLY on HTTP 204.

        ``send(batch)`` receives a list of actual canvas-observer payload
        dicts ``{id, node, t, kind, data}`` (at most ``BATCH_LIMIT`` per
        call, insertion order) and returns an int HTTP status. Any other
        result, or any exception, fails closed: rows stay pending for the
        next drain (retry); already-confirmed batches stay confirmed
        (partial results). Returns the number of events confirmed sent.
        """
        self._require_open()
        if not callable(send):
            raise FeedError("bad_metadata")
        sent = 0
        try:
            while True:
                rows = self.db.execute(
                    "SELECT id, payload FROM events ORDER BY rowid LIMIT ?",
                    (BATCH_LIMIT,),
                ).fetchall()
                if not rows:
                    return sent
                batch = [json.loads(payload) for _, payload in rows]
                result = send(batch)
                if not isinstance(result, int) or isinstance(result, bool):
                    raise FeedError("bad_send_result")
                if result != 204:
                    raise FeedError("delivery_unconfirmed")
                with self.db:
                    self.db.executemany(
                        "DELETE FROM events WHERE id=? AND payload=?", rows
                    )
                sent += len(rows)
        except sqlite3.Error:
            raise FeedError("storage")
