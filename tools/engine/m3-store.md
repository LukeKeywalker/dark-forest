# DarkForest M3 — ingest store integration + M2 materialization (executor F)

> **Status: WRITTEN (static-only slot — NOTHING compiled or run; build/tests await the
> coordinator's explicit followup grant).**
> Owner: M3 executor F (Pi-Base-Local High). Owned paths:
> `memory/**`, `postgres/**` (V8 migration + store wiring; B released the stores),
> NEW `core/src/{main,test}/scala/darkforest/core/ingest/*Projection*.scala`, this file.
> Consumed contracts (read-only): `tools/engine/m3-ingest.md` (A — reducer),
> `tools/engine/m3-creation.md` §5/§6 (B — V7 lock/reservation/confirm),
> `server/m3-ingest.md` (C — ProducerJson + HTTP boundary), `e2e/m3-ingest.md` §6 (E —
> planned storage surface), `docs/milestones/m2.md` §A.19–20, `docs/milestones/m3.md`.
> Synthetic-only. No live dashboard/Canvas/services/state/data touched.
>
> **TARGETED DEFAULT UPDATE (M5, K1): [M5-DEMO-CREATOR-20261224-0859] decision 2 — the
> confirm path's durable record is now the decision-2 auto-claim (owner = the persisted
> ORIGINAL requester, rev 1; ONE `confirmed` audit 0→1; single `create` journal 0→1
> owner_after = creator; see m3-creation.md §2.5). §1 item 4, §3 (telemetry invariance),
> §4 (materialized-row baseline) and §6 (confirm hook) carry the updated defaults; the
> ingest reducer, storage schema, lock order and telemetry invariance are UNCHANGED.**

---

## 1. What lands here

1. **`IngestStore` implemented by BOTH interpreters** — `darkforest.memory.MemoryStore` and
   `darkforest.postgres.PgStore` each extend `darkforest.core.ingest.IngestStore`:
   `accept(forestId, batch)` (validate + apply A's pure `RunIngest` atomically, persist nothing
   on `Left`) plus the three scoped single-key read hooks `ingestEvent` / `ingestNode` /
   `ingestManaged`.
2. **V8 migration** `postgres/src/main/resources/migrations/V8__ingest.sql` — the three agreed
   ingest tables (e2e §6 column names) + a per-forest source-revision counter + a nullable
   `node_events.ingest_event_id` dedup column. Registered in `Migrations.Versions`; the
   `PgReadsSpec` exact migration list is extended additively; `Seed`'s reset list clears the new
   tables (test baseline only — no seeded ingest rows).
3. **M2 materialization bridge** — an accepted batch whose canvas nodes carry a valid canonical
   `canvas:<uuid>` + a matching `conversation` clock + an explicitly mapped registered workspace
   creates the legacy `conversations` / `nodes` / `node_flat` rows with the SAME canonical id;
   session/agent runs project under their nearest resolvable Canvas root; managed
   archive/delete hides the subtree; reactivation preserves owner/rev. All projection work is
   bounded to the AFFECTED trees (new `ProjectionOps.refreshAfterIngest` — no full-forest
   refresh per ingest).
4. **V7 confirm hook** (both interpreters, at the existing `[M3-INGEST-HOOK]` markers): at
   confirmation, early observer data staged in the ingest tables is projected into the creation's
   conversation (fields, history incl. children, full-precision clocks) WITHOUT a second
   journal/head, canonical same id, V7 workspace authoritative, audit + the decision-2 rev-1
   auto-claim preserved (the hook NEVER touches owner/claim_rev), no duplicates.
5. **NEW pure core file** `core/src/main/scala/darkforest/core/ingest/IngestProjection.scala`
   (cross-built, no deps): the shared materialization decision helpers (wire kinds, millis
   conversion, canvas-uuid extraction, explicit synthetic workspace alias mapping, state→status
   mapping, bounded nearest-canvas walk, bounded-safe public `node_events` JSON writer).
   Tests: `core/src/test/scala/darkforest/core/ingest/IngestProjectionSpec.scala`.

## 2. Storage schema (V8 — additive only)

Agreed with `e2e/m3-ingest.md` §6 (real column names; values checked there via safe predicates):

```sql
ingest_events (
  forest_id   TEXT NOT NULL,
  event_id    TEXT NOT NULL,          -- producer id, 1..256 cp, ANY characters
  node_id     TEXT NOT NULL,
  source_time DOUBLE PRECISION NOT NULL,  -- full-precision producer clock (Unix seconds, Double)
  kind        TEXT NOT NULL,             -- the 14 producer kind strings
  payload     TEXT NOT NULL,             -- canonical ProducerJson.encodeEvent JSON
  PRIMARY KEY (forest_id, event_id)      -- unique forest/event
);
CREATE INDEX idx_ingest_events_node_time
  ON ingest_events (forest_id, node_id, source_time, event_id);

ingest_nodes (
  forest_id TEXT NOT NULL,
  node_id   TEXT NOT NULL,
  parent_id TEXT,                        -- derived from the record's Parent clock (indexed)
  record    TEXT NOT NULL,               -- canonical ProducerJson.encodeNode JSON
  PRIMARY KEY (forest_id, node_id)
);
CREATE INDEX idx_ingest_nodes_parent ON ingest_nodes (forest_id, parent_id);

ingest_managed (
  forest_id       TEXT NOT NULL,
  conversation_id TEXT NOT NULL,         -- UUID WITHOUT the 'canvas:' prefix (node.drop(7))
  action          TEXT NOT NULL CHECK (action IN ('archive', 'active', 'delete')),
  changed         DOUBLE PRECISION NOT NULL,
  event_id        TEXT,                  -- NULL = confirmed LOCAL action (wins exact ties)
  PRIMARY KEY (forest_id, conversation_id)
);

ingest_meta (forest_id TEXT PRIMARY KEY, source_revision BIGINT NOT NULL DEFAULT 0);

ALTER TABLE node_events ADD COLUMN IF NOT EXISTS ingest_event_id TEXT;
CREATE UNIQUE INDEX IF NOT EXISTS idx_node_events_ingest
  ON node_events (node_id, ingest_event_id) WHERE ingest_event_id IS NOT NULL;
```

Decisions:

- **No Java serialization anywhere.** PG event rows persist `ProducerJson.encodeEvent` text and
  node rows `ProducerJson.encodeNode` text (C §3.5/§4); reads decode with `decodeEvent` /
  `decodeNode` and REJECT malformed stored text fail-closed (treated as "not found" by the read
  hooks; the reducer path never re-decodes its own writes). The memory interpreter stores the
  typed model directly (no JSON needed — it is the same pure core types).
- **`source_revision`** is the store-side counter C §7.8 assigns to the store: bumped by
  `enrichedEvents.length` once per accepted batch, in the same transaction, inside
  `ingest_meta`. It is internal bookkeeping (not in the `IngestStore` trait — A's surface is
  frozen for this task); it makes enrichment durable and observable for parity checks.
- **`node_events.ingest_event_id`** (nullable, additive) dedups bridge history rows per event and
  lets a replay enrichment UPDATE the already-written public row instead of duplicating it
  ("no duplicate on enrichment"). Pre-V8 rows carry NULL and are untouched by this index.
- Action strings are lowercase (`archive`/`active`/`delete`); `changed` is the Double producer
  clock; ties keep the reducer's precedence (A §4.4) — the store only persists what
  `RunIngest` emitted (refused records are never emitted, so never written).

## 3. `accept` protocol (both interpreters; one transaction / one lock hold)

Lock order (m3-creation.md §5.1 honored exactly):

1. **`lockTopology(conn, forestId)` FIRST** (PG advisory `darkforest-topology` namespace — the
   SAME lock plant/settle/addNode/removeNode/updateSeverity take; memory: the single store
   lock). This serializes ingest with creation and every other topology mutation.
2. Scope gate: forest must exist (PG `forests` row; memory: a forest known to the instance —
   seeded from the initial memberships). Unserviceable scope ⇒ `Left(IngestError.UnavailableScope)`
   with NOTHING written; the read hooks answer `None`. Never partial or foreign data.
3. Build the `IngestReads` delegate over the store's committed state (PG: indexed single-key
   SELECTs — `ingest_events` PK, `ingest_nodes` PK, `ingest_managed` PK; the parent-chain cycle
   walk is repeated single-node lookups exactly as A §6 specifies). Run A's
   `RunIngest(reads, batch)`.
4. **`Left` ⇒ persist NOTHING** (the transaction simply commits empty; no advisory-lock leak —
   xact-scoped). `Right(result)` ⇒ persist in this order:
   1. `insertedEvents` rows (INSERT), then `enrichedEvents` (payload UPDATE + `source_revision`
      bump) — inserts BEFORE ordered enrichments;
   2. `changedNodes` upserts into `ingest_nodes` (record text + derived `parent_id`);
   3. `changedManaged` upserts into `ingest_managed`;
   4. **M2 materialization** (§4) writing `conversations` / `nodes` / `node_events`;
   5. projection maintenance for the AFFECTED trees only (§5);
   6. IF the result carries any change (`insertedEvents`/`enrichedEvents`/`changedNodes`/
      `changedManaged` all empty — the exact-duplicate case — advances NOTHING): advance the
      forest head ONCE, journal ONE row `op = 'ingest'` with `commit_head` = the new head,
      `notifyJournal`, all atomically. The V6 stamp triggers stage the view epoch automatically
      for the `nodes`/`conversations` writes in the same transaction (conservative refresh —
      the journal alone can never prove an ingest batch).
5. Deterministic row-lock discipline: existing `conversations` rows touched by materialization
   are updated in code-point id order (one statement each, `FOR UPDATE`-equivalent via the
   UPDATE itself); the topology lock already serializes concurrent ingest writers.

Journal `conversation_id` for the `op = 'ingest'` row: the code-point-smallest canvas
conversation touched by the batch (materialized/updated roots first, then managed canvas ids),
else the empty sentinel `""`. Deliberate: the row is a CONSERVATIVE full-refresh marker (the
batch may touch several conversations); it never authorizes a read and exposes no nonpublic
detail. Readers re-read state on any `ingest` op (fail-safe, M2 routing contract).

Telemetry invariance (M1 rule, plan §3): ingest NEVER writes `owner_id`/`claim_rev`, never
inserts a receipts row, never audits a command. A materialized LEGACY root (no creation
reservation) is inserted at `owner NULL, claim_rev 0`; a V7-CONFIRMED creation row carries
the decision-2 auto-claim (`owner_id = the persisted ORIGINAL requester, claim_rev 1` —
m3-creation.md §2.5) and is only ever updated in `status`/`archived`/`hidden` — ownership
and revision are untouched by every ingest path, before and after confirmation.

## 4. M2 materialization rules (shared decisions in `IngestProjection`)

Canvas node `canvas:<u>` is materializable iff:

- `<u>` is a canonical lowercase UUID (`Validate.isCanonicalUuid` — the same validator B's
  plant entry reuses; non-canonical `canvas:` ids are stored but never materialized);
- the node record carries a `conversation` clock whose Text value EQUALS `<u>` (the create
  event's own conversation field must match the node id — no prefix-only trust);
- a workspace resolves: the record's `workspace` metadata string maps through the EXPLICIT
  synthetic mapping only (`"oak"`/`"maple"` pass through; `/synthetic/oak`→oak,
  `/synthetic/maple`→maple are the only path aliases; anything else ⇒ None — no default grant),
  AND the workspace is registered for the forest (PG: `workspaces` row; memory: the seeded
  synthetic workspace set). Unregistered/unmapped ⇒ stored safely, NOT claimable, NOT publicly
  exposed, until resolvable by a later batch.
- **V7 precedence**: if a `creations` row exists for `<u>`:
  - phase `pending`/`failed`/`uncertain` ⇒ the conversation is NEVER created (the V7
    pre-reservation trigger is the storage backstop; the writer simply never attempts the
    insert — "reject pre-reservation collision even with hidden/unprojected observer state").
    Events stay staged in the ingest tables only.
  - phase `confirmed` ⇒ the conversation already exists (confirm is the ONLY creator); the
    workspace is AUTHORITATIVELY the creation's (telemetry metadata never overwrites grant
    scope); the batch merges normally (status/visibility sync; never owner/rev).

Materialized conversation row: `id = canvas:<uuid>` (SAME canonical id everywhere —
`conversations`/`nodes`/`node_flat`), `status` mapped from the record's `state` clock
(`failed`→Failed, `finished`→Settled, else Growing), `archived`/`hidden` from the managed
precedence (current record Archive/Delete ⇒ archived+hidden; Active/none ⇒ visible),
owner NULL, rev 0 — this baseline applies to LEGACY materialization ONLY (no creation
reservation): a reserved creation's conversation row is written by `settle Confirmed` and is
born EXCLUSIVELY owned by its original requester at rev 1 (decision 2, m3-creation.md §2.5;
V7 precedence — confirm is the ONLY creator of a reserved `canvas:<uuid>` row). Root `nodes`
row: kind Root, NO parent (a nested canonical canvas root is
an INDEPENDENT projection — its full source parent clock is retained in `ingest_nodes`,
never in the projection), birth = `millisOf(record.born)`.

**Fail-closed hiding (winning facts broken).** If a canvas root WAS materialized but its
winning facts now fail validation — the `workspace` clock changed away to an unmapped /
unregistered value, the `conversation` clock no longer matches the id, or a foreign creation
reservation exists — the root is HIDDEN (root + runs via the conversation) until matching
registered facts are restored. The OLD workspace is PRESERVED on the conversation row (no
overwrite), owner/rev are untouched, and V7 authority is NEVER downgraded (a confirmed
creation canvas keeps its creation workspace/visibility no matter what telemetry says).

**Authoritative workspace change (R2).** The existing conversation workspace is read ONCE and
compared EXPLICITLY with the newly resolved one. A change to a DIFFERENT registered workspace
(e.g. oak → maple, both mapped) does NOT silently switch scope: the OLD scope is HIDDEN (old
workspace row + owner/claim rev preserved) until matching registered facts return. While
hidden, the conversation leaks neither history (window/resolve/history deny) nor claimability
(mismatched registration is never claimable); `lookup` is hidden-filtered by M2 design, so
preservation is observable only after restore. Managed records are keyed by the BARE uuid
(the reducer's conversation key) — never the `canvas:` node string (an R2 defect: a
`canvas:`-keyed managed lookup could never match, so archive/delete tombstones never hid).

**Root outcome is three-state (R2).** `ensureRoot` returns `Foreign` (the conversation or
nodes row is owned by another forest: write NOTHING for the root or its descendants — the run
pass skips them entirely), `Unmaterializable` (never materializable, e.g. a pending V7
reservation: only OUR OWN stale descendant rows may be unprojected), or
`Ready(workspace, hidden)` (project/hide descendants root down).

Session/agent runs project iff their parent chain (repeated `ingest_nodes` Parent-clock
lookups, bounded + visited-set) terminates at a materializable canvas node. The chain is
`[child, ..., root]`; projection goes ROOT DOWN: the root projects with NO parent and every
other member's parent is the element CLOSER TO THE ROOT (an earlier writer that skipped the
chain head or pointed parents toward children was the R1 defect — the tests pin the direction).

**Affected descendant closure.** `touchedNodeIds` alone is not enough: a child staged BEFORE
its parent link, and descendants of a reparented/detached run, are re-evaluated through a
fixpoint closure over staged `(forest_id, parent_id)` edges (PG: `WITH RECURSIVE`; memory:
the staged parent index), STOPPING at nested Canvas nodes (they are independent roots). The
closure is seeded from ALL touched nodes — **including Canvas roots** (an R2 defect: a run-only
seed skipped children when the ROOT arrived late ALONE or reactivated); a Canvas seed is never
itself "affected" but still pulls its non-Canvas children in. The walk is depth-bounded
(`IngestProjection.MaxClosureDepth` = 512 — deep chains fail closed, they never run away). The
confirm hook's closure seeds from an EXPLICIT root constant (`SELECT ?::text`), never from the
root's `ingest_nodes` row (a parent-only link must be reachable even when the root has no
record of its own). Every affected run re-resolves its full chain and projects root down;
affected OLD and NEW membership both get projection maintenance (reparents seed the OLD root
before the move; `ensureRoot` results are memoized per root per pass — no duplicated shape
checks for runs sharing a root).

**Unprojection + recovery.** A run whose chain is unresolved (missing/orphan/corrupt — no
canvas ancestor) is UNPROJECTED safely: its `nodes` row, its `node_flat` rows and its BRIDGE
`node_events` rows (only rows the pipeline itself bridged) are removed — foreign rows are never
touched, unrelated rows are preserved, staged ingest rows remain. A run under an
`Unmaterializable` root is unprojected the same way (our own stale rows only); a run under a
`Foreign` root is SKIPPED entirely (no write of any kind for it or its descendants). When a
valid parent arrives later, the run (and its staged descendants) restore WITH history
backfill from the stored events.

Run rows inherit the root's conversation + workspace;
`status` from the run's own state clock; severity stays 0 (the separate `updateSeverity` path
owns it). Unattached runs (no parent field), runs under a missing/unresolvable parent, and
runs whose chain leaves the forest stay STORED ONLY until resolvable.

**Scope rule (no foreign writes).** `node_id` and `conversation_id` are GLOBALLY keyed primary
keys. EVERY row check in the materialization path is forest-scoped (PG: `forest_id` predicates
on nodes/conversations reads and writes); a FOREIGN or conflicting row is never overwritten,
deleted, exposed or borrowed for scope, and missing grant/workspace facts never expose a row
or history. Global-id collisions across forests fail closed (the store never writes them;
PG's PK would abort the transaction — the pre-checks keep it fail-closed before that).

**Trusted materialized-legacy eligibility (`submit`).** `Policy.eligibility` is UNCHANGED
(M1 was Failed-only). The interpreter's `confirmedCanvas` fact is extended for canvas ids:
(a) a `creations` row is AUTHORITATIVE — confirmed ⇒ eligible, pending/failed/uncertain and
FOREIGN reservations ⇒ never eligible (no legacy fallback over V7); (b) with NO creation row,
a materialized legacy canvas is eligible INDEPENDENT of telemetry status once its SOURCE
validates: canonical uuid + matching `conversation` clock + explicitly mapped REGISTERED
workspace EQUAL to the row's workspace + forest match + active managed state. No prefix-only
trust; every broken fact fails closed (hidden ⇒ Unauthorized anyway).

**Plant collision (V7 uuid uniqueness).** Before any reservation, `plant` also checks the
ingest tables for the uuid: `ingest_nodes` (node record), `ingest_managed` (conversation id)
and `ingest_events` (ANY event on `canvas:<uuid>` — HISTORY-ONLY included, e.g. a
pre-reservation diagnostic/step event). A hit ⇒ `CreationUuidConflict`, rejected BEFORE
reservation; grants/owner/receipts are untouched.

Visibility: hiding is `conversations.hidden` (archive/delete precedence) — existing M2 guards
then hide the node, its descendants and its history from window/history/resolve with NO
weakening of any read guard (memory: `rootView`/`ancestryChain` live mirror; PG: V5 trigger +
live eligibility joins + `node_flat` maintenance). Reactivation (managed Active with a winning
clock — the reducer already decided it) flips back to visible preserving owner/rev. No
cross-workspace leak: run projection requires the SAME forest; grants decide reads as always.

`node_events` bridge rows: one per event on a PROJECTED node IN THIS FOREST (history-only
kinds included — they are history, they never create node rows; an event on an UNATTACHED/
unprojected node never creates a row), `kind` = the lowercase producer
wire kind (all 14, incl. `tool error`/`metadata`), `source_time` = `millisOf(e.t)` (M2 uses millis; the
FULL-precision clock lives in `ingest_events.source_time` + the event payload), `data` =
bounded safe JSON of the PUBLIC surface ONLY (`IngestProjection.publicEventData`, m3-store.md
§4.6): closed enum vocabularies (step kind, state, activity, coordination operation/phase,
failure code, closed tool name/reason), validated numbers/booleans, and the two explicitly
public bounded history labels (`activity_summary`/`tool_label`). NEVER emitted: parent/
target/related/conversation identifiers, assignment, profile, ALL metadata path details
(workspace/branch/worktree/revision/git/summary/model), tool/outcome/event digests, wait-timing
call/related digests, transcript text, `source_ref` evidence, raw tool bodies, and raw reasons
unless closed-sanitized (a failure code's exact text, one of the two bare-reason strings, a
closed `ToolReasons` entry). The hand-rolled JSON writer stays valid in every case (no leading
comma — the toolLabel-only put is threaded through the `first` flag; nonASCII passes as valid
UTF-8; control chars escaped; integral doubles in integer form). Enrichment UPDATES the
existing row by `ingest_event_id` (no duplicate, dedup per event, stable `(source_time,
event_id)` order). A node that becomes projected late backfills history from its stored
events. History-only events on projected nodes additionally drive `latest_activity`
maintenance for the node AND its ancestors (PG: `refreshEventActivity`; memory: live walk) —
no new node is ever created for them.

### 4.6 Public history surface (decision)

The `data` JSON above is deliberately NARROW: anything that could link a pending/private/
foreign/hidden node (parent/target/related/conversation ids, digests that resolve to nodes),
disclose a path (metadata, profile, assignment) or carry unbounded free text (transcripts,
summaries, reasons outside the closed vocabulary) is UNREPRESENTABLE in the projection. The
ingest tables keep the full producer payload; only the M2-facing bridge row is stripped.
Consumers that need richer data read the ingest tables through the server (authorized), never
`node_events`.

## 5. Projection maintenance (bounded to affected trees)

`ProjectionOps.refreshAfterIngest(conn, forestId, seedIds)`: resolves each seed's root by a
bounded parent-chain walk, then for each DISTINCT root loads ONLY that tree (recursive CTE over
`nodes`), computes the same structural model as `computeAll` for that single root, deletes the
subtree's `node_flat` rows and re-inserts them, so paths/ranks/depths/vdc/latest_activity and
chain_hidden are correct for the affected trees AND their ancestors (the root is inside the
loaded tree; ancestor aggregates are recomputed within it). Reparented runs additionally seed
the OLD root (membership moved away ⇒ old tree's aggregates change). Unprojected runs' flat
rows are deleted explicitly (the tree refresh cannot cover removed rows). Every statement and
result set in the maintenance path is closed (`loadSubtreeModel` included — R1 fix).

History-only batches (no structural seed) still maintain `latest_activity`: the batch's
event nodes that are projected IN THIS FOREST are passed to `refreshEventActivity` (one
set-based statement over the ancestor chains). Memory has no `node_flat`; its live child
index + hidden-aware activity walks already aggregate correctly after `rebuildChildIndex()`.
`refreshAfterTopology` / `rebuild` are NOT called per ingest (no full-forest reload).

## 6. V7 confirm hook (both interpreters; `[M3-INGEST-HOOK]` markers)

At `settle Confirmed` (B's exactly-once path), AFTER the canonical conversations/nodes/
node_flat/journal/head/audit writes and INSIDE the same transaction/lock hold:

- TARGETED closure (R1 fix — NO repeated forest-wide scan of staged rows): the confirmed root
  + its staged descendants via `(forest_id, parent_id)` edges (PG: `WITH RECURSIVE`; memory:
  the staged parent index), stopping at nested Canvas nodes;
- project them: root row already exists (skip — no duplicate; confirm is the only creator);
  descendant rows inserted/synced with the CREATION's conversation id + workspace (V7
  workspace authoritative); parents from the staged edges; status/hidden synced from staged
  records + managed precedence; foreign/conflicting rows never touched;
- backfill `node_events` history for the root + every affected descendant (public data only,
  dedup per event, stable order);
- PG: `ProjectionOps.refreshAfterIngest` runs for the root + descendants BEFORE the head
  advances (children, status, activity, hidden correct in `node_flat` when the batch commits);
  memory: `rebuildChildIndex()`;
- clocks: full-precision records stay in `ingest_nodes` (untouched by projection);
- NO second journal row, NO second head advance, NO extra audit row; the decision-2 auto-claim
  record stands untouched (owner = the persisted ORIGINAL requester, rev 1 — the single
  `confirmed` audit 0→1 and the single `create` journal 0→1 owner_after = creator are already
  written by the confirm path, m3-creation.md §2.5); the hook syncs status/visibility only.

A late observer batch AFTER confirmation then produces the IDENTICAL outcome by the ordinary
accept path (same ids, same fields, same history) and can never overwrite the creation's
workspace/grant scope. Pending/failed/uncertain creations keep every observation unclaimable
and author-only: no conversations row, no public materialization, ever.

## 7. Deliberate scope / limits (honest)

1. **Nothing compiled or run in this slot.** All tests below are authored, NOT executed; the
   first live run belongs to the authorized build slot.
2. `millisOf` rounds `t * 1000` to the nearest Long — M2 birth/activity are millis by design;
   full precision is preserved in `ingest_events`/payloads (the M2 window only needs stable
   ordering; integer-second producers are exact).
3. Memory's "registered workspace" parity set is the synthetic seed's (`oak`, `maple` — the
   same pair PG's `workspaces` table carries); real identity/registration integration is a
   later milestone (plan §7 open decisions).
4. The confirm-hook descendant closure is indexed (parent-edge recursion), bounded by the
   reservation's blast radius; the memory closure builds one staged parent index per call
   (in-process, bounded by the staged set).
5. Journal `op='ingest'` is a conservative full-refresh marker (one row per batch); the hint
   is the smallest conversation MATERIALIZED/SYNCED/HIDDEN by the batch — NEVER a pending
   reservation's canvas id. Per-conversation patch refinement is a later server task (M2
   routing already fails safe).
6. `source_revision` is internal store bookkeeping; it is not part of A's frozen trait.
7. Existing `nodes.birth` is set at insert only; later telemetry never rewrites an existing
   root's birth (the full-precision `born = min` contract lives in `ingest_nodes`).
8. Unprojection removes only BRIDGE-owned history rows (`ingest_event_id IS NOT NULL` / the
   pipeline's own seq tracking) — pre-existing M2 history for a node id is never deleted.
9. Memory conversations are instance-scoped (the M1 single-forest conversations rule): the
   foreign-row fail-closed case is fully expressible in PG (global ids + forest column) and
   is covered there; memory nodes carry `forestId` and are forest-checked the same way.
10. A global-id collision ACROSS forests fails closed by design (PG PK aborts; the
    forest-scoped pre-checks keep the writer from ever attempting the overwrite).

## 8. Tests (core + memory RAN GREEN in slot `m3-F-memory-2113`; PG still static)

- `core/src/test/scala/darkforest/core/ingest/IngestProjectionSpec.scala` — wire kinds (14,
  lowercase incl. `tool error`/`wait timing`), millis conversion (integral + fractional +
  bound), canvas-uuid extraction (canonical vs opaque), explicit workspace aliases (only the
  mapped ones; no default), state→status mapping, bounded nearest-canvas walk (visited set,
  depth bound, missing parent), `publicEventData` safety (no transcript/source/linkable ids —
  parent/target/related/conversation/assignment/profile/metadata/digests never emitted, closed
  vocabularies only, reason sanitization, escaping, parseable JSON, JSON validity incl. the
  toolLabel-only leading-comma case and nonASCII).
- `memory/src/test/scala/darkforest/memory/MemoryIngestSpec.scala` — accept basics + scoped
  reads + `UnavailableScope`; invalid atomic batch (nothing persisted, no head); exact
  duplicate inert (no head/rev move); replay + late enrichment (source_revision bump, single
  history row); out-of-order child/parent (late arrival projects under resolved root);
  archive hide → window/history/resolve denial → reactivate preserves owner/rev; reparent
  (old+new membership); claims and telemetry invariant (rev/owner/audit/receipts untouched);
  pending-creation collision (staged, unclaimable, unprojected; journal hint excludes the
  pending canvas id); confirm hook (staged fields + history projected, no second head);
  unrelated rows/projection/head untouched; PLUS (R1): trusted legacy eligibility (Growing
  claimable; broken source fails closed; prefix-only never eligible), plant collision over
  staged ingest state (history-only included; rejected pre-reservation; grants preserved),
  descendant closure (children staged BEFORE parent/root + late root only), deep reparent
  between roots + detach + recovery (unproject/backfill), winning-workspace-change fail-closed
  hide (old workspace preserved), nested-canvas independence, history-only events (no new
  node; enrichment dedup); PLUS (R2): a LATE ROOT arriving ALONE pulls its pre-staged children
  into the closure, FOREIGN canvas root writes NOTHING for root/descendants (two batches),
  authoritative workspace change oak→maple→oak hides the OLD scope (descendants hide too;
  owner/rev/workspace preserved and observable after restore — `lookup` is hidden-filtered).
  Ran 21/21 green (plus the whole memory suite: 107/107).
- `postgres/src/test/scala/darkforest/postgres/PgIngestSpec.scala` — the same matrix over real
  PG (isolated lifecycle), PLUS a concurrent cycle attempt across two sessions (topology lock
  serializes; the cycle is refused with total rollback), Seed reset covering the new tables,
  `PgReadsSpec` migration list carrying V8; PLUS (R1): legacy eligibility + fail-closed hide,
  plant collision over ingest tables, descendant closure with `nodes`/`node_flat`/history
  assertions, deep reparent + detach + recovery (flat/bridge rows removed, staged rows kept),
  V7 never downgraded by telemetry, nested-canvas independence (source clock stays staged),
  corrupt stored payload THROWS fail closed (generic message, nothing persisted),
  history-only `latest_activity` maintenance (run + ancestors), foreign-forest rows never
  overwritten/deleted/exposed; PLUS (R2, static — NOT yet run): a LATE ROOT arriving ALONE,
  foreign-root descendant skip (the run under a foreign root is never projected), and the
  oak→maple→oak scope-change cycle with hidden descendants + SQL-level preservation checks.

Build slots: `coreJVM/test` (139/139) and `memory/test` (107/107) ran UNFILTERED green in
`target/verification/m3-F-memory-2113/` (7 rounds: 4 compile/escape/arity fixes, 2 test
assertion corrections against the hidden-filtered `lookup` contract, final green). Remaining:
`postgres/test` (isolated lifecycle per grant — G's wire must compile first) and the
unfiltered gates.

## 9. Integration points / handoff

- **A** (`RunIngest`, `IngestStore`, `Validate`, `Replay`): consumed as-is; NO edits to A's
  files (the only new core files are `*Projection*`).
- **B** (V7): `lockTopology` reused FIRST; the pre-reservation trigger stays the backstop;
  confirm hook lands at B's `[M3-INGEST-HOOK]` markers; V7 phase/workspace authority intact.
- **C** (`ProducerJson`): `encodeEvent/decodeEvent/encodeNode/decodeNode` are the ONLY storage
  encodings (postgres already depends on wireJVM — B's M3-B-pin wiring); no Java serialization.
- **E** (e2e §6): the exact column names/predicates the `ingest` case consumes; the bridge
  creates the legacy root through the producer path only; `node_events` kinds are the closed
  14-kind vocabulary; head/journal/notify convergence is live for the mounted UI.
- **Server**: `deps.store` already matches `IngestStore` once PgStore extends it (C §5.3 —
  the 501 fallback disappears for production stacks).