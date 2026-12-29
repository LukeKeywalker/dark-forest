# M9 root-discovery feed — contract & integration notes (correction 2)

**Status: DRAFT, static-only.** Delivered under `tools/m9/feed/` (NEW
files only; no shared file edited; `tools/m9/native/` and every other
lane's files untouched; the M8 anchor, M8 feed/queue/bearer/dataset and
the original observer are NEVER contacted). Nothing here was executed,
built or verified; the M9 coordinator owns all gates after freeze.
Inspected without editing: `tools/m8/feed/` (contract + mirror — parity
reference only), `darkforest/observers/` (reporter/observe parity),
`darkforest/host/canvas.py` (origin discipline reference),
`darkforest/web/ingestion.py` + `core/ingest/Validate.scala` (closed
vocabularies, 204 ingest), `server/.../PrivateCanvasAdapter.scala`
(closed operation set).

## Correction 2 (scope model)

M9 is a **SEPARATE workspace deployment**. Its scope is a **FRESH
canonical UUID forestroot scope MARKER shared by its roots — NOT another
conversation**. There is NO anchor witness and NO M8 contact: the
previous mandatory anchor GET is dropped entirely. The CLI never fetches
M8. Scope checks now live in two places: the roots response `scope`
field must EQUAL the configured marker (`scope_mismatch`), and every
root's own metadata must carry `tags.forestroot` equal to the marker
plus the exact workspace (otherwise counted `out_of_scope`, never
mirrored). Failures never reconcile as disappearance; bounds are never
silently skipped over (overflow fails closed).

## Owned surface (NEW files only)

- `tools/m9/feed/__init__.py` — package exports.
- `tools/m9/feed/feed.py` — the `RootFeed` library (stdlib only).
- `tools/m9/feed/cli.py` — thin opt-in operator CLI (one poll + one
  drain per invocation), bound to the real M9 observer/ingest contract.
- `tools/m9/feed/tests/test_feed.py` — library unit tests, synthetic.
- `tools/m9/feed/tests/test_cli.py` — CLI + end-to-end integration
  synthetic tests, injected fakes only.
- `tools/m9/feed/contract.md` — this document.

The library never imports `darkforest.observers` / `darkforest.events`.
The CLI is stdlib-only (urllib/http.client discipline); no M8 module is
imported or contacted.

## Minimal metadata shape (REPORT — the exact feed requirement)

`GET /api/df-m9/metadata/{uuid}` → HTTP 200 with EXACTLY this JSON
object (no events, no content, no messages, no titles/profiles/
transcripts; extra fields are ignored by the feed but the server should
send only these):

```json
{
  "id": "<canonical lowercase uuid, equal to {uuid}>",
  "parent_conversation_id": "<canonical uuid> | null",
  "tags": {
    "forestroot": "<scope marker uuid>",
    "archived": "true" | "false",
    "forestexplanation": "true" | "false"
  },
  "workspace": {"working_dir": "<exact absolute workspace>"},
  "created_at": "<timezone-aware ISO-8601, e.g. 2024-01-01T00:00:00Z>",
  "execution_status": "<non-empty string>",
  "sub_conversation_ids": ["<canonical uuid>", "..."]
}
```

Status semantics:

- **200** + valid object above → metadata (mirrored/authorized per scope).
- **404 (valid)** → authoritative absence (library `None`).
- **Any other status / malformed / partial body** → INCOMPLETE: the
  library treats it as an unresolved branch — never evidence of
  disappearance, never archived, never reconciled.
- `tags.archived` / `tags.forestexplanation` are the STRINGS
  `"true"`/`"false"` (observer parity); absent ⇒ false; any other
  present value is rejected (`bad_metadata`), never guessed.
- `sub_conversation_ids` must be a present list of canonical UUIDs
  without repeats; naive timestamps and noncanonical ids are rejected.

`GET /api/df-m9/roots` → HTTP 200 with EXACTLY:

```json
{"scope": "<scope marker uuid>", "roots": ["<uuid>", "..."],
 "pending": ["<uuid>", "..."]}
```

The COMPLETE authorized list for that ONE workspace; `pending` is a
SUBSET of `roots` (reserved-but-unconfirmed). Both endpoints require the
SEPARATE operator-provisioned scope-restricted observer Bearer — never
a user credential. No broad listing exists anywhere in this contract.

## Exact library API

```python
from tools.m9.feed import RootFeed, FeedError, event_id, STATUS_TABLE, ...

feed = RootFeed(path, scope, workspace)
# scope:     FRESH canonical UUID forestroot marker shared by the M9
#            roots (canvas: prefix normalized; never an M8 conversation).
# workspace: exact absolute working directory string; never stat'ed.
report = feed.poll_roots(payload, fetch)   # EXACT roots response + fetch
report = feed.poll(discover, fetch)        # generic seam
report = feed.poll(discover, fetch, pending)  # + pending ledger callable
sent = feed.drain(send)                    # send(list[dict]) -> int status
feed.pending_count(); feed.close()         # also a context manager
```

`path`: `":memory:"` (guarded live audit, LIBRARY ONLY — the CLI
refuses it) or an explicit private SQLite file (created 0600; existing
file must be this feed's own schema with matching config — version /
scope / workspace; mismatch fails closed `config_mismatch`).

`poll_roots(payload, fetch)`: validates the EXACT key set
`{scope, roots, pending}`; `scope` must equal the configured marker
(`scope_mismatch`); `roots`/`pending` must be lists of canonical UUIDs
(duplicates collapse; `> DISCOVERY_LIMIT` fails closed `overflow` —
never silently truncated); `pending <= roots` (else `bad_metadata`).
Then runs the shared traversal core.

`poll(discover, fetch, pending=None)`: generic seam kept for other
integrations; `discover()` exception = incomplete discovery; a returned
list/tuple = complete. `pending` (optional callable) is cross-checked
for honest pending reconciliation only, never trusted for mirroring.

`fetch(cid)`: injected GET-only metadata callable (the CLI binds it to
`/api/df-m9/metadata/{cid}`); dict = metadata, `None` = valid 404
(absence), any exception = incomplete branch.

## Traversal rules (bounded, exact, fail closed — M8 Mirror parity)

- Descent only through `sub_conversation_ids`; a node joins the mirror
  only when its `forestroot` equals the scope marker AND its
  `working_dir` equals the configured workspace; otherwise excluded
  (no events, no descent). Roots failing the scope check are counted
  `out_of_scope` and skipped — never mirrored, never descended into.
- Children processed in SORTED order (reordering-tolerant, deterministic
  wire order); per-node event identity is order-independent.
- Exact id and edge: every fetched dict's `id` must equal the requested
  cid; every non-root listing must match the child's real
  `parent_conversation_id` (`bad_metadata` / `edge_mismatch`). A root's
  own parent edge may point OUTSIDE the mirror and is reported as-is.
- Pins: `MAX_DEPTH = 64` per root walk, `MAX_CONVERSATIONS = 4096` per
  poll AGGREGATED across roots (the hard PG cap), `DISCOVERY_LIMIT = 64`
  roots, `BATCH_LIMIT = 100`. Cycle → `cycle`; depth → `depth`;
  overflow → `overflow`. Bounds are NEVER silently skipped over.
- STRICT identifiers: canonical lowercase UUIDs or rejected (never
  relabelled); malformed flags rejected (`bad_metadata`), never guessed.
- `forestexplanation == "true"` conversations are hidden WHOLE (observer
  parity): no emission AND no descent; a previously mirrored node that
  becomes an explanation run is archived (`:hidden`) with its subtree
  skipped.
- Incomplete vs authoritative: fetch exception → `incomplete_fetches`,
  `complete: False`, NO archive, no descent, NO reconciliation. Valid
  404 while previously held → archive (`:removed`).
- RECONCILIATION (complete passes only): previously present nodes the
  roots list no longer carries are archived (`m9feed:<seq>:unlisted`) —
  delisted children AND roots that a COMPLETE roots response no longer
  lists. Incomplete discovery/fetch NEVER reconciles. With a COMPLETE
  roots response only listed roots are re-polled; with incomplete
  discovery every known root is re-polled but NOTHING is reconciled.
- Hidden-forever rule: reappearance of an already-archived node stays
  hidden while `tags.archived == "true"`; only an unarchived reappearance
  emits the single `archived: false` recovery plus change events.
- Explicit parent change (while still listed) emits a NEWER `link`
  event; create NEVER carries a duplicate separate link.

### No duplicate roots, no ownership from the feed

- Roots are a SET: deduped, deterministically ordered; re-listing of an
  existing root is deduplicated (`duplicate_roots`) and re-polled, never
  re-created.
- An existing non-root node presented as a root, or ANY overlap between
  mirrored roots (a root inside another root's subtree, in either
  processing order), fails closed (`root_overlap`) BEFORE the offending
  fetch — fetch-exactly-once is preserved.
- The feed NEVER creates conversations (GET-only) and NEVER assigns
  ownership from feed data. The store is the claim authority.

### Honest reconciliation with pending creation

`pending` (roots response subset, or generic ledger callable) marks
reserved-but-unconfirmed roots:

- fetch raises (incomplete): `incomplete_fetches` (+ `pending_unconfirmed`
  when listed in pending); no create, no archive.
- valid 404 of a never-mirrored root: `pending_unconfirmed` when listed
  in pending (creation may still complete), otherwise
  `unconfirmed_candidates` (discovery noise). Nothing emitted either way.
- valid metadata + in scope: mirrored exactly once (snapshot guard).
- Previously mirrored root authoritatively absent: archive (`:removed`);
  its children delist and reconcile on complete passes.
- The ledger never overrides authorization.

### Strictly advancing times and ids; M9 namespace

Change events use `t = max(now, last_t + TIME_STEP)` (`TIME_STEP =
0.001`) — per-node times strictly advance; sources carry the
per-conversation sequence (`m9feed:<seq>:<field>`), so ids never repeat
or collide. M9 sources live in their OWN namespace (`m9feed:...`,
create source `m9feed:meta`) so M9 event ids can NEVER collide with
M8's; M8/M9 scope disjointness remains a coordinator decision.

### Emitted events (metadata only; actual canvas-observer payload shape)

Payloads are exactly `{id, node, t, kind, data}` (never `source_ref` /
`transcript`); `id` = `sha256(node + "\0" + kind + "\0" + source)`
hexdigest (reporter shape, replicated not imported; pinned by tests).
Nodes are `canvas:<canonical-uuid>`; data `conversation` values are bare
canonical UUIDs. Per conversation: `create` (conversation/state/activity
+ real parent node when present), `metadata` (exact workspace on first
sighting and every change; `archived: true|false` driven strictly by
`tags.archived`; removal/revocation/delisting/explanation-hidden carry
`archived: true`; recovery `archived: false`), `link` (parent change),
`turn`/`outcome` via the closed `STATUS_TABLE` (observe.py parity;
RunState/RunActivity wires per `Validate.scala` / `ingestion.py`;
`progress` equals the event `t`; unknown status counted, never guessed).
No profile, title, assignment, placeholders, ownership or grants —
nothing invented.

### Transaction & delivery guarantees

- ONE SQLite commit per pass: events + node snapshots (with root
  attribution) + `last_poll` cursor. Any fail-closed error rolls the
  whole pass back.
- `drain(send)`: batches ≤ 100 in insertion order; rows deleted ONLY on
  exact HTTP 204 (deletion guarded by `id AND payload` equality). Any
  other status → `delivery_unconfirmed`; non-int/bool result →
  `bad_send_result`; exceptions propagate with rows still pending.
  Retry/partial results: confirmed batches stay confirmed; the remainder
  retries; restart replays pending rows byte-identically (stored payload
  strings are the wire bytes).

### Private storage guards (M8 parity)

- `:memory:` stays the guarded ephemeral audit mode — LIBRARY ONLY.
- File paths ABSOLUTE; no symlinked ancestors; containing directory
  must exist, be non-symlink, mode exactly 0700, owned by current uid;
  the library never creates directories. File: regular, single-link,
  owned, no group/world bits; no symlink files; no `-wal`/`-shm`/
  `-journal` sidecars (lexists, broken symlinks included).
- Read-only schema precheck BEFORE any create/insert: views/triggers →
  `unrelated_schema`; table set must be a subset of
  `{events, nodes, meta, config}`; schema without this feed's `config`
  proof → `unrelated_schema` (an M8-shaped store is rejected and left
  untouched); every existing config key must match (`config_mismatch`).
  Unreadable/non-SQLite → `storage`. All `sqlite3.Error` outcomes wrapped
  as `FeedError("storage")`; values never echoed.

### Closed error vocabulary (`FeedError.code`)

`invalid_scope`, `invalid_workspace`, `invalid_ingest_url`,
`not_private`, `unrelated_schema`, `storage`, `config_mismatch`,
`closed`, `scope_mismatch`, `bad_metadata`, `edge_mismatch`, `cycle`,
`depth`, `overflow`, `root_overlap`, `delivery_unconfirmed`,
`bad_send_result`. Unknown codes normalize to `bad_metadata`; values are
never echoed. CLI-level codes (never payload/credential content):
`configuration` (setup failure), `unavailable` (transport failure).

### Report counters (closed)

`complete`, `created`, `updated`, `archived`, `recovered`, `hidden`,
`excluded`, `out_of_scope`, `explanation_skipped`, `unknown_status`,
`incomplete_fetches`, `discovery_incomplete`, `duplicate_roots`,
`pending_unconfirmed`, `unconfirmed_candidates`, `pending_after`.

## Operator CLI (bound)

```
python3 -m tools.m9.feed.cli \
    --store /private/path/m9feed.sqlite \
    --scope <fresh-canonical-scope-uuid> --workspace /absolute/workspace \
    --observer-origin https://canvas.example.invalid \
    --observer-key-file /private/path/observer.key \
    --ingest-url https://m9-ingest.example.invalid/dark-forest/ingest \
    --ingest-key-file /private/path/ingest.key
```

- Every input explicit; NO environment discovery; NO secrets in argv or
  env — both Bearer keys come from operator-provisioned key files
  (nonempty printable ASCII), and the observer key is SEPARATE from the
  ingest key (distinct M9 bearer).
- Observer origin: HTTPS or loopback HTTP (CanvasAPI discipline); bare
  origin only. Ingest URL: HTTPS ONLY, path pinned to
  `/dark-forest/ingest` (exact safe path); no userinfo/query/fragment.
- No redirects (`NoRedirect`), no proxies (`ProxyHandler({})`), explicit
  timeouts. GET-only observer access (`/api/df-m9/roots`,
  `/api/df-m9/metadata/{uuid}`); POST-only ingest.
- One roots poll + one drain per invocation; exit codes: 0 complete,
  3 incomplete poll (nothing guessed, nothing reconciled as
  disappearance), 1 fail-closed with a SINGLE closed code on stderr
  (`configuration` / `unavailable` / a `FeedError` code).
- A roots-endpoint transport failure is a HARD failure (exit 1,
  `unavailable`): no poll runs, nothing is reconciled, nothing is
  guessed. Metadata errors inside a poll are incomplete branches
  (exit 3) — never disappearance.
- `:memory:` refused (persisted private file mandatory); `--scope` must
  be canonical; workspace shape validated; store path must be absolute.

## Proposed checks for the coordinator (NOT run here)

1. `python3 -m unittest discover -s tools/m9/feed/tests -t .`
2. Optional static compile: `python3 -m compileall tools/m9/feed`.
3. Grep guard: no `tools/m9/feed/` import of `darkforest.observers` /
   `darkforest.events` (pinned by `IndependenceTests` too).

## Risks / honest limitations

- Roots completeness is TRUSTED per the injected contract: a provider
  that returns an empty/partial list with HTTP 200 instead of erroring
  will drive reconciliation (archiving of unlisted roots). The contract
  requires complete-or-error; the feed cannot detect a lying provider.
- Ancestry is NOT verified and the scope marker is NOT a conversation:
  the feed cannot detect a root that is actually inside another
  deployment's tree; the observer scope restriction must guarantee
  one-workspace scoping. Overlap between MIRRORED roots fails closed.
- Diamond listings (one child under two parents within one tree) fail
  closed on the second listing's edge check (M8 parity).
- A conversation removed and re-created with a NEW id while its old id
  stays absent yields archive(old) + create(new) — correct by design,
  but visually two nodes; no tombstone reconciliation exists.
- A persistently incomplete branch delays archiving indefinitely (fail
  closed, never guessed).
- `TIME_STEP` guarantees strict PER-NODE ordering; two distinct nodes
  may still share an identical `t`.
- `:memory:` mode is audit-only: pending events vanish at `close()`.
- No concurrency guard: two RootFeed instances on one file would race;
  single-owner per state file is assumed (documented, not enforced).
- The feed reports NO grants/ownership visibility: permission loss is
  observable only as scope drift, valid 404, or fetch failure. Grant
  enforcement remains the store/guard lanes' authority.
- Loopback HTTP is allowed for the observer origin (CanvasAPI parity);
  if the coordinator requires HTTPS-only for the observer endpoints,
  flip `allow_loopback_http` in `cli.build_observer` (one call site).
