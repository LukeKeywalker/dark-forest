# M8 lane-A feed — Mirror contract & integration notes (A2 replacement, A3/A5-corrected)

**Status: DRAFT, static-only.** Replaces the earlier disconnected on-disk
adapter (deleted: `adapter.py`, `test_feed_adapter.py`) with the actual M8
feed per the A2 integration decision, corrected per A3. Delivered under
`tools/m8/feed/`. Nothing here was executed, built or verified; the M8
coordinator owns all gates after freeze. No existing file outside
`tools/m8/feed/` was touched.

## Owned surface (NEW files only)

- `tools/m8/feed/__init__.py` — package exports (importable as
  `tools.m8.feed` from the repo root via namespace packages; no
  `__init__.py` required outside this directory).
- `tools/m8/feed/mirror.py` — the `Mirror` library (stdlib only).
- `tools/m8/feed/cli.py` — thin opt-in operator CLI (one poll per invocation).
- `tools/m8/feed/tests/test_mirror.py` — unit tests, synthetic fixtures.
- `tools/m8/feed/contract.md` — this document.

The library never imports `darkforest.observers` / `darkforest.events`.
The CLI imports only `darkforest.host.canvas` (`CanvasAPI`, `CanvasError`),
GET-only; the observer is never edited, run or redirected.

## Exact library API

```python
from tools.m8.feed import Mirror, MirrorError, event_id, STATUS_TABLE, ...

mirror = Mirror(path, root_id, workspace)
# path:        ":memory:" (guarded live audit, ephemeral) or an explicit
#              private SQLite file (created 0600; existing file must have
#              no group/world bits; symlinks and missing parents refused;
#              no directories are ever created by the library).
# root_id:     canonical conversation UUID, or "canvas:<uuid>" (normalized
#              to the bare canonical UUID; stored in `config` and checked
#              on every reopen — mismatch fails closed `config_mismatch`).
# workspace:   exact absolute working directory string; no control chars,
#              <= 4096 code points. Never stat'ed, never read.

report = mirror.poll(fetch)   # fetch(cid) -> dict | None, GET only
sent = mirror.drain(send)     # send(list[dict]) -> int HTTP status
mirror.pending_count()
mirror.close()                # also a context manager
```

### `fetch(cid)` contract (injected by the caller; the library never reads Canvas itself)

- Returns the conversation dict exactly: `id`, `parent_conversation_id`,
  `tags.forestroot`, `tags.archived`, `tags.forestexplanation`,
  `workspace.working_dir`, `created_at`, `execution_status`,
  `sub_conversation_ids`.
- `None` = authoritative absence (e.g. CanvasAPI `missing_ok` 404).
- Any exception = incomplete branch.
- The CLI binds `fetch` to `CanvasAPI.request("GET",
  "/api/conversations/<uuid>", missing_ok=True)` — the same GET shape
  `darkforest/host/manage_canvas.py` uses.

### Traversal rules (bounded, exact, fail closed)

- One EXPLICIT rewrite root, fetched EXACTLY ONCE per poll (the pre-fetched
  dict seeds the traversal). Root authorization, all fail closed:
  `root.tags.forestroot` EQUALS the explicit root UUID
  (`root_not_forestroot`), `root.parent_conversation_id` is None
  (`root_parent_unexpected`), and `root.workspace.working_dir` equals the
  constructor workspace exactly (`workspace_mismatch`). Root absence →
  `root_missing`.
- Descent only through `sub_conversation_ids` of visited in-forest nodes.
  A child joins the mirror only when its `forestroot` equals the root's
  AND its `working_dir` equals the constructor workspace; otherwise it is
  excluded (no events, no descent).
- Exact id and edge: every fetched dict's `id` must equal the requested
  cid; every non-root listing must match the child's real
  `parent_conversation_id` (`bad_metadata` / `edge_mismatch`).
- Pins: `MAX_DEPTH = 64`, `MAX_CONVERSATIONS = 4096` (the hard PG cap for
  whole projects; any source sample stays SEPARATE from this bound),
  `BATCH_LIMIT = 100`. Cycle → `cycle`; depth exceeded → `depth`;
  overflow → `overflow`.
- STRICT identifiers (A5): conversation ids are canonical lowercase
  UUIDs or rejected — uppercase, braces, URN prefixes and every other
  variant are NEVER relabelled. The constructor workspace must be an
  exact absolute path with no whitespace and no empty/`.`/`..` segments
  (server parity). A malformed `tags.archived` / `tags.forestexplanation`
  value present but not `"true"`/`"false"` is rejected (`bad_metadata`),
  never guessed as active. Repeated child ids in
  `sub_conversation_ids` are rejected.
- `tags.forestexplanation == "true"` conversations are hidden WHOLE
  (observer parity): no emission AND no descent into the subtree. A
  previously mirrored conversation that becomes an explanation run is
  archived (hidden) with its subtree skipped.
- Incomplete vs authoritative: fetch exception → branch counted in
  `incomplete_fetches`, `complete: False`, NO archive emitted, no descent.
  Fetch `None` while previously held → archive event emitted.
- RECONCILIATION (complete polls only): previously present conversations
  the tree no longer lists (delisted) are archived with source
  `mirror:<seq>:unlisted` and their persisted seq/last_t advance —
  otherwise a revoked/removed child would stay visible forever.
  Incomplete polls NEVER reconcile.
- Hidden-forever rule: a reappearance of an already-archived conversation
  (snapshot present=False) stays hidden while `tags.archived == "true"`
  (no intermediate active event; `hidden` counter); only an unarchived
  reappearance emits the single `archived: false` recovery plus change
  events.
- Explicit parent change (while still listed) emits a NEWER `link` event
  (source `mirror:<seq>:link`). Create NEVER carries a duplicate separate
  link: the real parent edge lives in the create data.

### Strictly advancing times and ids

Every change event uses `t = max(now, last_t + TIME_STEP)` with
`TIME_STEP = 0.001`, so per-node event times are always strictly greater
than the node's previous event time (no ties, no repeats). Change-event
sources carry the per-conversation sequence (`mirror:<seq>:<field>`), so
event ids never repeat or collide across repeated changes.

### Emitted events (metadata only; actual canvas-observer payload shape)

Payloads are exactly `{id, node, t, kind, data}` (never `source_ref` /
`transcript`); `id` is `reporter.event_id` shape:
`sha256(node + "\0" + kind + "\0" + source)` hexdigest (replicated, not
imported; pinned by tests). Nodes are `canvas:<canonical-uuid>`; data
`conversation` values are bare canonical UUIDs.

Per conversation:

- NEW: `create` (data: `conversation`, `state: "idle"`, `activity:
  "idle"`, plus real `parent` node when `parent_conversation_id` exists
  and differs). NO separate link event on create (no duplicate). No
  profile, no title, no assignment, no placeholders — nothing is
  invented.
- Workspace: `metadata` event with the EXACT `workspace.working_dir`
  string on first sighting and on every change.
- Archived: `metadata` event `{"archived": true|false}` driven strictly
  by `tags.archived == "true"`; removal/revocation/delisting/
  explanation-hidden emissions carry `archived: true` (sources
  `mirror:<seq>:removed|revoked|unlisted|hidden`); recovery emits
  `archived: false` (`:recovered`).
- State: `execution_status` mapped through the closed `STATUS_TABLE`
  (observe.py parity; RunState/RunActivity wires per `Validate.scala` /
  `ingestion.py`): running → `turn` (state running, activity thinking);
  any other known status → `outcome`; unknown status → counted
  (`unknown_status`), never guessed. `progress` equals the event `t`.
- Change events carry a per-conversation sequence in the source
  (`mirror:<seq>:<field>`), so repeated changes never collide (strictly
  advancing) and a committed poll is never re-emitted (stable replay).

### Transaction & delivery guarantees

- ONE SQLite commit per poll: all new/changed events + per-conversation
  snapshots + `last_poll` cursor. Any fail-closed error rolls the whole
  poll back (nothing partial is ever stored).
- `send(batch)`: batches of at most `BATCH_LIMIT` (100) payloads in
  insertion order; **HTTP 204 is PINNED** — rows are deleted only when
  the status is exactly `204` (deletion is guarded by `id AND payload`
  equality). Any other status → `delivery_unconfirmed`; a non-int/bool
  result → `bad_send_result`; exceptions propagate with all rows still
  pending. `drain` returns the count of confirmed events.
- Restart: pending rows survive; the next `drain` replays them
  byte-identically (stored payload strings are the wire bytes).

### Private storage guards (A3 + A5)

- `:memory:` stays the guarded ephemeral audit mode — LIBRARY ONLY; the
  CLI refuses it (an operator run always persists to a private file).
- File paths must be ABSOLUTE. NO ancestor of the containing directory
  may be a symlink; the directory must exist, be a non-symlink directory
  with mode exactly `0700`, owned by the current uid. The library never
  creates directories.
- The file must be regular, single-link (`st_nlink == 1` — hard links /
  shared databases rejected), owned by the current uid, with no
  group/world permission bits. No symlink files; no `-wal` / `-shm` /
  `-journal` sidecars — checked with `lexists`, so a BROKEN sidecar
  symlink also rejects.
- Read-only schema precheck runs BEFORE any create/insert:
  * any view or trigger present → `unrelated_schema`;
  * the table set must be a subset of the mirror's four tables;
  * any existing schema WITHOUT the mirror's `config` proof (e.g. a
    foreign database that merely owns an `events` table) →
    `unrelated_schema` — such databases are NEVER modified;
  * every existing config key must match the expected value
    (`config_mismatch`);
  * an empty new file is permitted.
- Unreadable/non-SQLite files → `storage`.
- All `sqlite3.Error` outcomes are wrapped as `MirrorError("storage")`;
  the CLI prints only closed codes — never exception text (which can
  carry paths or driver internals).

### Closed error vocabulary (`MirrorError.code`)

`invalid_root_id`, `invalid_workspace`, `invalid_ingest_url`,
`not_private`, `unrelated_schema`, `storage`, `config_mismatch`,
`closed`, `root_missing`, `root_not_forestroot`,
`root_parent_unexpected`, `workspace_mismatch`, `bad_metadata`,
`edge_mismatch`, `cycle`, `depth`, `overflow`, `delivery_unconfirmed`,
`bad_send_result`. Unknown codes are normalized to `bad_metadata`;
values are never echoed.

## Operator CLI

`python3 -m tools.m8.feed.cli` with ALL of: `--mirror` (absolute private
SQLite path; `:memory:` refused), `--root`, `--workspace`,
`--canvas-origin`, `--canvas-key-file`, `--ingest-url`,
`--ingest-key-file`. One poll + one drain per invocation; no environment
discovery; no redirects (`NoRedirect`), no proxies (`ProxyHandler({})`);
ingest URL must be https without userinfo/query/fragment; no payload or
credential printing — exit codes only (0 complete, 3 incomplete poll,
1 fail-closed with a single closed code on stderr).

## Wire assumptions flagged for the coordinator

1. `tags.forestroot` is a string that MUST equal the root conversation's
   own UUID (A3); it is compared for equality against the root's value
   (never a boolean).
2. `tags.archived` / `tags.forestexplanation` are compared as the
   strings `"true"` / `"false"` (observer parity); any other present
   value is rejected, never guessed (A5). Absent ⇒ active (False).
3. `created_at` must be timezone-aware ISO-8601 (naive rejected);
   `execution_status` must be a non-empty string.
4. Event `t` for create equals `created_at` epoch seconds; change events
   use `max(poll_now, last_t + TIME_STEP)` (strictly advancing per node).
5. `send` is interpreted as returning an HTTP status int; **204 is the
   pinned success** (A5). If the coordinator's mirror endpoint returns a
   count instead, the interpretation must be pinned before integration.
6. The library performs NO filesystem reads/writes besides its own
   SQLite store; all Canvas access is delegated to the injected fetch.

## Proposed checks for the coordinator (NOT run here)

1. `python3 -m unittest discover -s tools/m8/feed/tests -t .`
2. Optional static compile: `python3 -m compileall tools/m8/feed`.
3. Grep guard: no `tools/m8/feed/` import of `darkforest.observers` /
   `darkforest.events` (the CLI's `darkforest.host.canvas` import is
   intentional and GET-only).

## Risks / honest limitations

- Diamond listings (one child under two parents) fail closed on the
  second listing's edge check; canvas trees are expected to be strict
  trees, but this is an assumption.
- A conversation removed and re-created with a new id while its old id
  stays absent yields archive(old) + create(new) — correct by design,
  but visually two nodes; no tombstone reconciliation exists.
- Reconciliation archives delisted children on COMPLETE polls only; a
  persistently incomplete branch delays archiving indefinitely (fail
  closed, never guessed).
- `TIME_STEP = 0.001` guarantees strict per-node ordering but two
distinct nodes may still share an identical `t`; ordering across nodes
  is not guaranteed (per-node strictness is what Validate requires).
- `:memory:` mode is audit-only: pending events vanish at `close()`
  (drain still works within the run; nothing persists by definition).
- Poll `now` is sampled once per poll; the strict-advance helper keeps
  per-node times ordered even when `now` lags behind stored times.
- The CLI prints exactly one closed code to stderr on failure; if the
  coordinator requires zero output, the stderr line is the single place
  to change.
- No concurrency guard: two Mirror instances on one file would race;
  single-owner per state file is assumed (documented, not enforced).
