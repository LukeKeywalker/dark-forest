"""M8 lane-A Mirror: transactional Canvas conversation-metadata feed.

A3-corrected. Mirrors ONE explicit rewrite-root conversation tree through an
injected GET-only ``fetch(cid)`` and stores NEW/changed events plus
cursor/snapshot in ONE private SQLite commit.

Root authorization (all fail closed):

* ``root.tags.forestroot`` must EQUAL the explicit root conversation UUID.
* ``root.parent_conversation_id`` must be None (the root is the anchor).
* ``root.workspace.working_dir`` must equal the constructor workspace
  exactly (absolute, no control characters).
* The root is fetched EXACTLY ONCE per poll (the pre-fetched dict seeds the
  traversal; no second GET).

Pinned properties:

* METADATA ONLY — conversation lifecycle facts only (id, parent edge,
  archived flag, mapped execution state, exact workspace). Never event
  bodies, messages, transcripts, evidence paths, titles or placeholders.
* TRANSACTIONAL — every poll commits events + snapshot + cursor together;
  a failed poll leaves the database exactly as it was.
* AT-LEAST-ONCE DELIVERY — pending rows are deleted only after the
  injected ``send`` reports HTTP 204; anything else fails closed.
* BOUNDED — depth (64), conversation count (4096, the hard PG cap; the
  source sample stays separate) and batch size (100) are hard pins;
  overflow, cycles and exact-id/edge violations fail closed.
* STRICT IDENTIFIERS — conversation ids are canonical lowercase UUIDs or
  rejected (uppercase/brace variants are NEVER relabelled); workspaces
  are absolute with no dot/empty segments and no whitespace (server
  parity); malformed archive/explanation flags are rejected, never
  guessed as active; repeated child ids are rejected.
* RECONCILIATION — on a COMPLETE poll, previously present conversations no
  longer listed by the tree are archived (delisted/unlisted) and their
  persisted seq/last_t advance; incomplete polls never reconcile.
* STRICTLY ADVANCING — per-node event times are always strictly greater
  than the node's previous event time (``max(now, last_t + 0.001)``);
  change-event sources carry a per-conversation sequence so ids never
  repeat or collide.
* HIDDEN FOREVER WHILE ARCHIVED — a reappearance of an already-archived
  conversation stays hidden (no intermediate active event); an
  explanation-tagged subtree is hidden whole (no emission, no descent).
* PRIVATE STORAGE — the SQLite file must live in a 0700 non-symlink
  owned directory (no symlinked ancestors), be a regular private
  single-link owned file, and any existing schema must already be this
  mirror's: a read-only precheck verifies the exact owned table set,
  matching config keys, and the absence of views/triggers BEFORE any
  create/insert, so unrelated databases (even ones with an 'events'
  table) are rejected and never modified. No symlink files, no
  sidecars (lexists, including broken ones). Empty new files are
  permitted.

Stdlib only. The live observer (``darkforest.observers``) is never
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
# Hard PG cap for whole-project traversal; any source sample is kept
# separate from this bound.
MAX_CONVERSATIONS = 4096
BATCH_LIMIT = 100
# Strict per-node time advance for change events (seconds).
TIME_STEP = 0.001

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

# The exact tables this mirror owns; anything else in an existing schema is
# an unrelated database and is rejected before any write.
_OWNED_TABLES = frozenset({"events", "conversations", "meta", "config"})


class MirrorError(Exception):
    """Fail-closed refusal. ``code`` is from the closed vocabulary below."""

    CLOSED_CODES = frozenset({
        "invalid_root_id",
        "invalid_workspace",
        "invalid_ingest_url",
        "not_private",
        "unrelated_schema",
        "storage",
        "config_mismatch",
        "closed",
        "root_missing",
        "root_not_forestroot",
        "root_parent_unexpected",
        "workspace_mismatch",
        "bad_metadata",
        "edge_mismatch",
        "cycle",
        "depth",
        "overflow",
        "delivery_unconfirmed",
        "bad_send_result",
    })

    def __init__(self, code):
        if code not in MirrorError.CLOSED_CODES:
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


def _check_root_id(value):
    cid = canonical_conversation_id(value)
    if cid is None and isinstance(value, str) and value.startswith("canvas:"):
        cid = canonical_conversation_id(value[len("canvas:"):])
    if cid is None:
        raise MirrorError("invalid_root_id")
    return cid


def _check_workspace(value):
    # Server parity (PrivateMain contract): exact nonempty ABSOLUTE path,
    # no whitespace anywhere, no empty/"."/".." segments.
    if (not isinstance(value, str) or not value.startswith("/")
            or len(value) > 4096
            or any(char.isspace() or ord(char) < 0x20 or ord(char) == 0x7f
                   for char in value)):
        raise MirrorError("invalid_workspace")
    if any(segment in ("", ".", "..") for segment in value.split("/")[1:]):
        raise MirrorError("invalid_workspace")
    return value


def _connect_private(path, expected_config):
    """Open the private store with every A5 privacy guard:

    * ':memory:' stays the guarded ephemeral audit mode (library only).
    * The file path must be absolute; NO ancestor of the containing
      directory may be a symlink; the directory must exist, be a
      non-symlink directory with mode exactly 0700 and owned by us.
    * No symlink file; no sidecar (-wal/-shm/-journal) — lexists, so a
      BROKEN sidecar symlink also rejects; no hard link (nlink must
      be 1); no group/world permission bits; owned regular file only.
    * An existing database is inspected READ-ONLY BEFORE any
      create/insert: any view or trigger rejects; the table set must be
      a subset of this mirror's tables; any existing schema WITHOUT a
      config proof (e.g. a foreign database that merely owns an
      'events' table) rejects; every existing config key must match the
      expected value. Unreadable/non-SQLite files -> 'storage'. An empty
      new file is permitted.
    """
    if path == ":memory:":
        return sqlite3.connect(":memory:")
    target = Path(path)
    if not target.is_absolute():
        raise MirrorError("not_private")
    directory = target.parent
    for ancestor in [directory] + list(directory.parents):
        if ancestor.is_symlink():
            raise MirrorError("not_private")
    if not directory.is_dir():
        raise MirrorError("not_private")
    directory_stat = os.stat(str(directory))
    if (not stat.S_ISDIR(directory_stat.st_mode)
            or stat.S_IMODE(directory_stat.st_mode) != 0o700
            or directory_stat.st_uid != os.getuid()):
        raise MirrorError("not_private")
    if target.is_symlink():
        raise MirrorError("not_private")
    for suffix in ("-wal", "-shm", "-journal"):
        if os.path.lexists(str(target.with_name(target.name + suffix))):
            raise MirrorError("not_private")
    if target.exists():
        file_stat = os.stat(str(target))
        if (not stat.S_ISREG(file_stat.st_mode)
                or stat.S_IMODE(file_stat.st_mode) & 0o077
                or file_stat.st_nlink != 1
                or file_stat.st_uid != os.getuid()):
            raise MirrorError("not_private")
        # Schema gate BEFORE any create/insert: read-only inspection only.
        try:
            probe = sqlite3.connect(target.as_uri() + "?mode=ro", uri=True)
            try:
                rows = probe.execute(
                    "SELECT type, name FROM sqlite_master").fetchall()
                if any(kind in ("view", "trigger") for kind, _ in rows):
                    raise MirrorError("unrelated_schema")
                names = {name for kind, name in rows if kind == "table"}
                if not names <= _OWNED_TABLES:
                    raise MirrorError("unrelated_schema")
                if names and "config" not in names:
                    # Existing schema without the mirror's config proof is
                    # foreign (even when it owns an 'events' table).
                    raise MirrorError("unrelated_schema")
                if "config" in names:
                    for key, value in probe.execute(
                            "SELECT key, value FROM config"):
                        if expected_config.get(key) != value:
                            raise MirrorError("config_mismatch")
            finally:
                probe.close()
        except sqlite3.Error:
            raise MirrorError("storage")
    else:
        try:
            descriptor = os.open(str(target),
                                 os.O_CREAT | os.O_EXCL | os.O_RDWR, 0o600)
            os.close(descriptor)
        except OSError:
            raise MirrorError("not_private")
    try:
        connection = sqlite3.connect(str(target))
    except sqlite3.Error:
        raise MirrorError("storage")
    return connection


def _parse_conversation(cid, info):
    """Validate one fetched conversation dict; fail closed on anything that
    is not exactly the pinned metadata schema. Returns normalized fields.
    Malformed archive/explanation flags (present but not "true"/"false")
    are rejected, never guessed as active; repeated child ids are
    rejected."""
    if not isinstance(info, dict):
        raise MirrorError("bad_metadata")
    if canonical_conversation_id(info.get("id")) != cid:
        raise MirrorError("bad_metadata")
    tags = info.get("tags")
    if not isinstance(tags, dict):
        raise MirrorError("bad_metadata")

    def flag(key):
        value = tags.get(key)
        if value is None:
            return False
        if value not in ("true", "false"):
            raise MirrorError("bad_metadata")
        return value == "true"

    workspace = info.get("workspace")
    working_dir = workspace.get("working_dir") if isinstance(workspace, dict) else None
    if not isinstance(working_dir, str) or not _WORKSPACE.fullmatch(working_dir):
        raise MirrorError("bad_metadata")
    created = parse_timestamp(info.get("created_at"))
    if created is None:
        raise MirrorError("bad_metadata")
    status = info.get("execution_status")
    if not isinstance(status, str) or not status:
        raise MirrorError("bad_metadata")
    children = info.get("sub_conversation_ids")
    if not isinstance(children, list) or any(
            canonical_conversation_id(child) != child for child in children):
        raise MirrorError("bad_metadata")
    if len(set(children)) != len(children):
        raise MirrorError("bad_metadata")
    parent = info.get("parent_conversation_id")
    if parent is not None and canonical_conversation_id(parent) != parent:
        raise MirrorError("bad_metadata")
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
        raise MirrorError("bad_metadata")
    if (not isinstance(data, dict)
            or not isinstance(data.get("present"), bool)
            or not isinstance(data.get("archived"), bool)
            or not isinstance(data.get("seq"), int)
            or isinstance(data.get("seq"), bool)
            or not isinstance(data.get("last_t"), (int, float))):
        raise MirrorError("bad_metadata")
    return data


class _PollState:
    """Per-poll traversal accumulator: bounded, exact-edge, fail closed.

    One instance per ``Mirror.poll`` call; all emitted payloads and
    snapshot writes are collected here and committed by the caller in a
    single transaction.
    """

    def __init__(self, db, now, root, workspace):
        self.db = db
        self.now = now
        self.root = root
        self.workspace = workspace
        self.payloads = []
        self.snapshots = {}
        self.visited = set()
        self.infos = {}
        self.visits = 0
        self.report = {
            "complete": True,
            "created": 0,
            "updated": 0,
            "archived": 0,
            "recovered": 0,
            "hidden": 0,
            "excluded": 0,
            "explanation_skipped": 0,
            "unknown_status": 0,
            "incomplete_fetches": 0,
        }

    # -- emit helpers -------------------------------------------------------

    def record(self, node, kind, source, t, data):
        self.payloads.append({
            "id": event_id(node, kind, source),
            "node": node,
            "t": t,
            "kind": kind,
            "data": data,
        })

    def next_t(self, last_t):
        """Strictly advancing per-node time: never a tie, never a repeat."""
        return max(self.now, last_t + TIME_STEP)

    def archive(self, node, previous, reason):
        """Emit an archive event and the updated snapshot for a node going
        hidden (removed, revoked, unlisted, explanation-hidden)."""
        seq = previous["seq"] + 1
        t = self.next_t(previous["last_t"])
        self.record(node, "metadata", "mirror:%d:%s" % (seq, reason), t,
                    {"archived": True})
        self.report["archived"] += 1
        return {**previous, "present": False, "archived": True,
                "seq": seq, "last_t": t}

    # -- traversal -----------------------------------------------------------

    def handle(self, cid, listing_parent, depth, path, fetch, info=None):
        if cid in path:
            raise MirrorError("cycle")
        # Exact edge: every listing of an already-fetched conversation must
        # match its real parent_conversation_id (the root is the exception —
        # it is the explicit authorization anchor).
        if listing_parent is not None and cid in self.infos:
            if self.infos[cid]["parent"] != listing_parent:
                raise MirrorError("edge_mismatch")
        if cid in self.visited:
            return
        self.visited.add(cid)
        self.visits += 1
        if self.visits > MAX_CONVERSATIONS:
            raise MirrorError("overflow")
        node = _node(cid)
        if info is None:
            # The root passes its single pre-fetched dict here; every other
            # conversation is fetched exactly once per poll.
            try:
                info = fetch(cid)
            except MirrorError:
                raise
            except Exception:
                # Incomplete branch: unresolved, NOT an authoritative
                # disappearance. No archive, no descent, nothing committed
                # for this branch, and reconciliation is skipped.
                self.report["incomplete_fetches"] += 1
                self.report["complete"] = False
                return
        previous = self._load(cid)
        if info is None:
            # Authoritative disappearance: emit archive only if this mirror
            # previously held the conversation.
            if previous is not None and previous["present"]:
                self.snapshots[cid] = self.archive(node, previous, "removed")
            return
        parsed = _parse_conversation(cid, info)
        self.infos[cid] = parsed
        if listing_parent is not None and parsed["parent"] != listing_parent:
            raise MirrorError("edge_mismatch")
        in_forest = (parsed["forestroot"] == self.root["forestroot"]
                     and parsed["working_dir"] == self.workspace)
        if not in_forest:
            # Revocation: the tree no longer carries this conversation
            # (forestroot or workspace moved away from the root).
            self.report["excluded"] += 1
            if previous is not None and previous["present"]:
                self.snapshots[cid] = self.archive(node, previous, "revoked")
            elif previous is not None:
                self.snapshots[cid] = {**previous, "present": False}
            return
        if parsed["explanation"] and listing_parent is not None:
            # Observer parity: explanation runs are hidden WHOLE — no
            # emission and no descent into the subtree. A previously
            # mirrored conversation that becomes an explanation run is
            # archived (hidden) with its subtree skipped.
            self.report["explanation_skipped"] += 1
            if previous is not None and previous["present"]:
                self.snapshots[cid] = self.archive(node, previous, "hidden")
            return
        before = len(self.payloads)
        self.snapshots[cid] = self._mirror_conversation(node, cid, parsed, previous)
        if previous is None:
            # First create for this node (archive/recovery counters are
            # incremented where they are emitted).
            self.report["created"] += 1
        elif len(self.payloads) > before:
            # An existing node whose metadata/state actually changed.
            self.report["updated"] += 1
        self._descend(parsed, cid, depth, path, fetch)

    def _load(self, cid):
        row = self.db.execute(
            "SELECT snapshot FROM conversations WHERE cid=?", (cid,)
        ).fetchone()
        return _decode_snapshot(row[0]) if row is not None else None

    def _descend(self, parsed, cid, depth, path, fetch):
        for child in parsed["children"]:
            if depth + 1 > MAX_DEPTH:
                raise MirrorError("depth")
            self.handle(child, cid, depth + 1, path | {cid}, fetch)

    # -- reconciliation (complete polls only) ----------------------------------

    def reconcile(self):
        """Archive previously present conversations the tree no longer
        lists (delisting). Incomplete polls never reach this method."""
        for cid, raw in self.db.execute(
                "SELECT cid, snapshot FROM conversations").fetchall():
            if cid in self.visited:
                continue
            previous = _decode_snapshot(raw)
            if previous["present"]:
                self.snapshots[cid] = self.archive(
                    _node(cid), previous, "unlisted")

    # -- per-conversation emission --------------------------------------------

    def _mirror_conversation(self, node, cid, parsed, previous):
        seq = previous["seq"] if previous else 0
        last_t = previous["last_t"] if previous else parsed["created"]

        if previous is None:
            # NEW conversation: create carries the real parent edge in its
            # data (no duplicate separate link event on create).
            born = parsed["created"]
            data = {"conversation": cid, "state": "idle", "activity": "idle"}
            parent = parsed["parent"]
            if parent is not None and parent != cid:
                data["parent"] = _node(parent)
            self.record(node, "create", "meta", born, data)
            last_t = max(last_t, born)
            baseline = {"present": False, "archived": False, "status": None,
                        "workspace": None, "parent": parent,
                        "seq": seq, "last_t": last_t}
        elif not previous["present"]:
            if parsed["archived"]:
                # Already-archived reappearance: stays HIDDEN. No
                # intermediate active event, no subtree change, no
                # resurrection of any kind.
                self.report["hidden"] += 1
                return {**previous, "present": False, "archived": True}
            # Recovery: archived gone and the tag says active — emit the
            # single active event, then change detection against held values.
            seq += 1
            last_t = self.next_t(last_t)
            self.record(node, "metadata", "mirror:%d:recovered" % seq, last_t,
                        {"archived": False})
            self.report["recovered"] += 1
            baseline = {**previous, "archived": False}
        else:
            baseline = previous

        # Exact workspace in metadata (first sighting and every change).
        if baseline.get("workspace") != parsed["working_dir"]:
            seq += 1
            last_t = self.next_t(last_t)
            self.record(node, "metadata", "mirror:%d:workspace" % seq, last_t,
                        {"workspace": parsed["working_dir"]})

        # Archived flag: tag truth drives archive/active exactly.
        if baseline.get("archived") != parsed["archived"]:
            seq += 1
            last_t = self.next_t(last_t)
            self.record(node, "metadata", "mirror:%d:archived" % seq, last_t,
                        {"archived": parsed["archived"]})

        # Explicit parent change: a NEWER link event (the create-time edge
        # lives only in create data; never a duplicate link on create).
        new_parent = parsed["parent"]
        old_parent = baseline.get("parent")
        if (previous is not None and new_parent != old_parent
                and new_parent is not None and new_parent != cid):
            seq += 1
            last_t = self.next_t(last_t)
            self.record(node, "link", "mirror:%d:link" % seq, last_t,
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
            self.record(node, kind, "mirror:%d:status" % seq, last_t,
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


class Mirror:
    """Transactional Canvas metadata mirror for one explicit rewrite root.

    Usage::

        mirror = Mirror(path, root_id, workspace)
        report = mirror.poll(fetch)      # fetch(cid) -> dict | None, GET only
        sent = mirror.drain(send)        # send(list[dict]) -> int (HTTP status)
        mirror.close()
    """

    def __init__(self, path, root_id, workspace):
        self.root_cid = _check_root_id(root_id)
        self.workspace = _check_workspace(workspace)
        self.root_node = _node(self.root_cid)
        expected_config = {
            "version": str(STATE_VERSION),
            "root": self.root_cid,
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
                   CREATE TABLE IF NOT EXISTS conversations(
                       cid TEXT PRIMARY KEY, snapshot TEXT NOT NULL);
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
            raise MirrorError("storage")
        except MirrorError:
            self.close()
            raise

    # ---------------------------------------------------------------- guards

    def _require_open(self):
        if self._closed:
            raise MirrorError("closed")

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
            raise MirrorError("storage")

    # ------------------------------------------------------------------ poll

    def poll(self, fetch):
        """One bounded traversal of the explicit rewrite root.

        ``fetch(cid)`` performs ONLY the authorized metadata GET and returns
        the conversation dict, or None when the conversation is
        authoritatively absent, or raises when the branch could not be
        resolved (an incomplete branch: never treated as disappearance, and
        never reconciled). The root is fetched exactly once. Events,
        snapshots and the poll cursor commit in ONE transaction; any
        fail-closed error rolls the whole poll back. Returns a sanitized
        report (closed counters only).
        """
        self._require_open()
        if not callable(fetch):
            raise MirrorError("bad_metadata")

        root_info = fetch(self.root_cid)  # the ONE root fetch
        if root_info is None:
            raise MirrorError("root_missing")
        root = _parse_conversation(self.root_cid, root_info)
        if root["forestroot"] != self.root_cid:
            raise MirrorError("root_not_forestroot")
        if root["parent"] is not None:
            raise MirrorError("root_parent_unexpected")
        if root["working_dir"] != self.workspace:
            raise MirrorError("workspace_mismatch")

        now = time.time()
        try:
            state = _PollState(self.db, now, root, self.workspace)
            state.handle(self.root_cid, None, 0, frozenset(), fetch,
                         info=root_info)
            if state.report["complete"]:
                state.reconcile()
            payloads, snapshots = state.payloads, state.snapshots

            # ONE transaction: events + snapshots + cursor together, or
            # nothing.
            with self.db:
                for payload in payloads:
                    self.db.execute(
                        "INSERT OR IGNORE INTO events(id, payload) VALUES(?, ?)",
                        (payload["id"], json.dumps(payload, sort_keys=True)),
                    )
                for cid, snapshot in snapshots.items():
                    self.db.execute(
                        "INSERT OR REPLACE INTO conversations(cid, snapshot)"
                        " VALUES(?, ?)",
                        (cid, json.dumps(snapshot, sort_keys=True)),
                    )
                self.db.execute(
                    "INSERT OR REPLACE INTO meta(key, value)"
                    " VALUES('last_poll', ?)",
                    (repr(now),),
                )
        except sqlite3.Error:
            raise MirrorError("storage")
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
        next drain. Returns the number of events confirmed sent.
        """
        self._require_open()
        if not callable(send):
            raise MirrorError("bad_metadata")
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
                    raise MirrorError("bad_send_result")
                if result != 204:
                    raise MirrorError("delivery_unconfirmed")
                with self.db:
                    self.db.executemany(
                        "DELETE FROM events WHERE id=? AND payload=?", rows
                    )
                sent += len(rows)
        except sqlite3.Error:
            raise MirrorError("storage")
