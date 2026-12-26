# DarkForest M2 — Progressive-forest read API (PUBLISHED, executor A)

> **Status: PUBLISHED 2026-12-23** by direct executor A (M2 Progressive forest) for the
> server / wire / browser / e2e workers. This is the exact public API of the M2 read algebra
> in `darkforest.core` (package `darkforest.core`, cross-built JVM+JS, no wire dependency).
> Everything here is **additive** to M1: no M1 signature, seed value, test or semantic changed.
> Claims authority remains the M1 `conversations` row; M2 reads project it, never duplicate it.

Coordinate with `tools/engine/contract.md` (M1) and `docs/dark-forest-rewrite.md` §3–§5.

---

## A0. AMENDMENT (2026-12-23, post-publication hardening — supersedes conflicting claims below)

This amendment is authoritative wherever it differs from the original sections. It records the
production-read hardening: genuine bounded **indexed keyset seeks** on PostgreSQL (replacing the
JDBC N+1 / full-span-mapping window path), the new published interfaces for the server worker,
the V3 schema, the bulk-seed harness contract for the D/E workers, and the re-measured evidence.

### A0.1 New published interfaces (additive; server/wire/browser can code against these now)

```scala
// Reads.scala — every window row now pins its owning conversation explicitly:
final case class WindowNode(
  ...
  /** Root: its own conversation. Run: the nearest Root ancestor's conversation. */
  conversationId: ConversationId,
  ...
)

// Reads.scala — every window page carries the visibility-only top root:
final case class WindowPage(
  ...
  /** Newest NON-HIDDEN, grant-readable root of the request's workspace scope (None when the
   *  scope grants nothing readable). Visibility-only: folds/predicates never change it. */
  topRoot: Option[NodeId],
)

// Reads.scala — journal coverage by COMMIT POSITION (not sequence-as-watermark):
def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean
// True iff every committed head in (afterHead, throughHead] is present in the journal AND
// throughHead <= current head. `head` stays the watermark; each journal row records the head
// it was committed under in `commit_head` (unique per forest), so an exact count proves no
// pruned row, no missing commit and no gap. Pre-V3 rows (commit_head NULL) never cover.

// Reads.scala — JournalEntry gained the commit position:
final case class JournalEntry(..., commitHead: Long = 0L)
```

Semantics that MUST hold for both interpreters (laws-proven, `laws/ReadConformance*`):

- **`detail = Aggregate`** returns **ROOTS ONLY** — never child rows — each with its REAL
  authorized `descendantCount` / `latestActivity`. Those two are **structural** aggregates:
  hidden-aware and grant-authorized, but NOT per-view fold/predicate filtered (identical across
  every view of the fixture). A run anchor in Aggregate mode maps to its root row.
- **History is NEWEST-FIRST**: pages come back ordered by `(source_time, seq) DESC`. The cursor
  is a scoped, validated string of at most **512 chars** carrying BOTH key values; scope drift
  raises `CursorScopeMismatch`, oversized input raises `ReadRequestError`. Grammar:
  `scopeTag|sourceTime|seq` (the decoder splits on the TWO LAST `|` separators, so the scope tag
  may itself contain `|`).
- **Exact root rank under filters**: an anchored window's neighbor/rank behavior is computed
  from the true structural order, not from a pre-filtered candidate list (the old
  `spansBeforeSiblings` root-rank bug class is gone from both engines).
- **Cross-scope refusal**: a node whose conversation workspace differs from its own workspace
  (or whose parent lives in another workspace) is refused by the topology hooks — never stored.
- **No hidden/unauthorized leaks**: aggregates, counts, rows, ancestors and neighbors exclude
  hidden chains and non-granted workspaces on every path (laws `propNoLeak`).

### A0.2 V3 migration (additive + idempotent; `schema_migrations` now has V1, V2, V3)

`postgres/src/main/resources/migrations/V3__projection_and_commit_head.sql`:

```sql
ALTER TABLE journal ADD COLUMN IF NOT EXISTS commit_head BIGINT;
CREATE UNIQUE INDEX IF NOT EXISTS idx_journal_commit_head
    ON journal (forest_id, commit_head);   -- NULLs (pre-V3) are distinct; never used for coverage

CREATE TABLE IF NOT EXISTS node_flat (
    forest_id        TEXT NOT NULL,
    node_id          TEXT NOT NULL,
    root_id          TEXT NOT NULL,
    root_sort_key    BIGINT NOT NULL,      -- -root birth: ASC sort key == birth DESC
    workspace_id     TEXT NOT NULL,
    conversation_id  TEXT NOT NULL,
    kind             TEXT NOT NULL,
    parent_id        TEXT,
    depth            INT NOT NULL,
    sibling_rank     INT NOT NULL,
    path             TEXT NOT NULL,        -- zero-padded DFS path segments, '.'-joined
    path_ids         TEXT NOT NULL,        // ancestor ids, '/'-joined (context rows)
    hidden           BOOLEAN NOT NULL DEFAULT FALSE,
    chain_hidden     BOOLEAN NOT NULL DEFAULT FALSE,
    birth            BIGINT NOT NULL,
    severity         BIGINT NOT NULL,
    status           TEXT NOT NULL,
    archived         BOOLEAN NOT NULL DEFAULT FALSE,
    vdc              INT NOT NULL DEFAULT 0,        -- authorized descendant count
    latest_activity  BIGINT NOT NULL DEFAULT 0,     -- max source time over VISIBLE subtree
    PRIMARY KEY (forest_id, node_id)
);
CREATE INDEX IF NOT EXISTS idx_node_flat_window
    ON node_flat (forest_id, root_sort_key, root_id, path);
CREATE INDEX IF NOT EXISTS idx_node_flat_parent
    ON node_flat (forest_id, parent_id, severity DESC, birth, node_id);
CREATE INDEX IF NOT EXISTS idx_node_flat_conv
    ON node_flat (forest_id, conversation_id);
-- Root enumeration: (forest, kind, root sort key, root id) so the aggregate page's
-- ORDER BY root_sort_key, root_id is index-ordered (bounded LIMIT scan, no sort).
CREATE INDEX IF NOT EXISTS idx_node_flat_root
    ON node_flat (forest_id, kind, root_sort_key, root_id);
CREATE INDEX IF NOT EXISTS idx_node_events_history
    ON node_events (node_id, source_time DESC, seq DESC);
```

Root status/archived/hidden are mirrored into `node_flat` at build/refresh time, but reads join
`conversations` LIVE for those fields — the M1 claim row stays the single authority.

### A0.3 The exact window keyset SQL (what PgStore runs — and why row-value form)

DFS window order is `(root_sort_key ASC, root_id ASC, path ASC)`; backward pages reverse all
three (`DESC` on EVERY key column — a single trailing `DESC` only reverses the last column and
was a real bug found by the laws). The keyset predicate is a **ROW-VALUE comparison**:

```sql
-- forward page (bounded keyset seek):
SELECT ... FROM node_flat n
LEFT JOIN conversations c ON c.forest_id = n.forest_id AND c.conversation_id = n.conversation_id
WHERE <eligibility> AND (n.root_sort_key, n.root_id, n.path) > ($rk, $rid, $path)
ORDER BY n.root_sort_key, n.root_id, n.path
LIMIT $n;

-- backward page: same shape with `<` and `DESC` on all three order columns.
-- aggregate root page: (n.root_sort_key, n.root_id) > ($rk, $rid)  AND n.kind = 'Root'.
```

Measured on PG 16 (scale fixture, deep anchor, forward page):

```
Limit -> Nested Loop -> Index Scan using idx_node_flat_window on node_flat n
  Index Cond: ((forest_id = 'scale') AND
               (ROW(root_sort_key, root_id, path) > ROW('-100000', 'n-scale-root-0', '000000008...')))
  Buffers: shared hit=51   Execution Time: 0.315 ms   rows=6
```

The OR-expanded form `(rk > ? OR (rk = ? AND (rid > ? OR ...)))` is logically equivalent but is
NOT planned as one index range — it degrades to nested-loop + top-N sort over the whole forest
(measured: 2,092 rows scanned for a 6-row page). It is deliberately not used. Row-value
comparisons drive the btree directly (`Index Cond: ROW(...) > ROW(...)`), which is what makes
the seek genuinely bounded.

Removed-anchor pages seek with a **virtual grave key**: the parent's own key with path
`<parent path>.<zero-padded surviving-child-count>.:` — the `":."` marker sorts after any real
rank at that slot and before the next one (child paths never contain `:`), mirroring
`WindowEngine.graveRank` slot semantics exactly. NOTE: for a ROOT parent the virtual path has
NO leading dot (`000000001.:`, not `.000000001.:`) — a leading-dot variant was a real bug found
by the laws (it flips sibling ordering because `'.' < '0'`).

### A0.4 Bulk-seed harness contract (D/E workers: 100k/1M measurement)

The projection is maintained **incrementally for topology changes (affected tree only)** and
built **once per bulk import**. The harness entry points (both on `PgStore`):

```scala
def rebuildProjection(forestId: ForestId): Unit
// ONE full build after all rows exist (bulk-import harness). BFS paths/ranks/depths, then
// reverse-order hidden-aware aggregates. Never called per read, never per mutation.

def refreshEventActivity(forestId: ForestId, nodeIds: List[NodeId]): Unit
// ONE set-based recursive-CTE UPDATE: affected nodes + ancestor chain get max source_time over
// their visible subtree. For event batches (50/s ingest etc.).
```

Bulk-seed sequence for the big fixtures (exact SQL shape; isolated lifecycle only):

```sql
-- 1. forest/workspace/grants/conversations first (same columns as Seed.scala), then nodes and
--    node_events in ONE transaction (generate_series-style inserts; seq need not be reset —
--    node_events.seq is BIGSERIAL, assert on payload not seq).
-- 2. ONE projection build (Scala harness; ProjectionOps.rebuild is the implementation):
--    store.rebuildProjection(forestId)
-- 3. Planner statistics, exactly as after any bulk load (no index hints/settings anywhere):
ANALYZE node_flat;
ANALYZE conversations;
ANALYZE membership_grants;
```

Incremental-change SQL the hooks run (affected tree only — never a full rebuild per mutation):

```sql
-- new root (addNode, parentHint = None): upsert the root row only; root order is by birth so
--   no sibling re-ranking exists at this level.
INSERT INTO node_flat (... all 20 columns ...) VALUES (...)
ON CONFLICT (forest_id, node_id) DO UPDATE SET ... ;

-- severity change / new child (refreshAfterTopology, parentHint = Some(parent)):
WITH RECURSIVE subtree AS ( ... the parent + descendants from `nodes` ... )
DELETE FROM node_flat WHERE forest_id = $f AND node_id = ANY($subtreeIds);
-- then re-INSERT the recomputed subtree rows (paths/ranks/aggregates re-derived), then walk the
-- ancestor chain updating vdc/latest_activity for each ancestor.

-- removed anchor/subtree (removeNode): delete the subtree flat rows (they drop out of `nodes`
-- in the same txn) + re-rank surviving siblings + re-aggregate ancestors; graves are recorded
-- in node_graves so removed-anchor windows resolve deterministically.

-- event batch (refreshEventActivity): ONE statement —
WITH RECURSIVE affected AS (
    SELECT node_id FROM unnest($ids::text[]) AS t(node_id)
    UNION
    SELECT n.parent_id FROM node_flat n JOIN affected a ON n.node_id = a.node_id
    WHERE n.forest_id = $f AND n.parent_id IS NOT NULL
  ),
  desc_of AS (
    SELECT a.node_id AS anc, a.node_id AS node_id
    FROM affected a JOIN node_flat n ON n.node_id = a.node_id
    WHERE n.forest_id = $f AND NOT n.hidden
    UNION ALL
    SELECT d.anc, c.node_id
    FROM node_flat c JOIN desc_of d ON c.parent_id = d.node_id
    WHERE c.forest_id = $f AND NOT c.hidden
  )
UPDATE node_flat nf
SET latest_activity = COALESCE(x.m, 0)
FROM (SELECT d.anc, MAX(e.source_time) AS m
      FROM desc_of d JOIN node_events e ON e.node_id = d.node_id GROUP BY d.anc) x
WHERE nf.forest_id = $f AND nf.node_id = x.anc;

-- journal + head + wake (every topology hook, same txn, head row locked FIRST):
UPDATE forests SET head = head + 1 WHERE forest_id = $f RETURNING head;   -- -> $newHead
INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after,
                     commit_head)
VALUES ($f, $conv, $op, $rev, $rev, $owner, $newHead);   -- commit position, NEVER a sequence
SELECT pg_notify('darkforest_journal', $f);
```

`covers` is verified by exact count under `idx_journal_commit_head` uniqueness:

```sql
SELECT count(*) FROM journal
WHERE forest_id = $f AND commit_head > $afterHead AND commit_head <= $throughHead;
-- == ($throughHead - $afterHead)  proves full coverage; a pruned/missing commit fails the count.
```

### A0.5 Re-measured evidence (this amendment's run; shared 2-CPU machine)

Counts: **memory 33/33, postgres 37/37, laws 41/41** — M1 claim laws unchanged (4 properties x30,
seed 20250101); M2 read laws **6 properties x30 runs per interpreter, 0 discards** (seed
20250102). `coreJVM/compile` + `coreJS/compile` green; `coreJVM/test`/`coreJS/test` still blocked
by the screen worker's `M2ScreenSpec.scala:279` (`ForestLayout.rowWorldY(9.0)` Double-vs-Int) —
unchanged from the original coordination note.

Scale fixture (~2,150 nodes: 200 roots x 8 runs, 40-deep branch, 300-wide branch, 5 failed
roots), warm windows n=40 across deep/initial/dense/dense-wide/sparse:

```
overall p95 = 26–31 ms (max 33 ms)   vs   500 ms budget
per-case p95: deep 20–42 ms, dense 19–47 ms, dense-wide 20–43 ms, initial 16–38 ms, sparse 17–31 ms
deep-anchor cold window: 11 rows, ~38 ms
EXPLAIN: Index Scan using idx_node_flat_window / idx_node_flat_root, Index Cond ROW(...) > ROW(...),
         Buffers present, no Seq Scan on node_flat for anchored windows.
```

(The original §6 numbers — 1260–1343 ms deep windows under a 5000 ms budget — describe the
SUPERSEDED pre-projection JDBC path and are void. The 500 ms gate is the coordinator's; the
fixture-scale measurements above clear it with >15x margin. 100k/1M measurement is E's via the
bigger lifecycle + A0.4 bulk-seed contract.)

### A0.6 Superseded / corrected claims in the original document

1. §2.2 "Harness SQL examples": the `nodes`-table keyset EXPLAIN example and the trailing
   "production seek uses `birth < ? OR (...)`" paragraph describe the pre-projection design —
   void; A0.3 is the exact production SQL.
2. §3 "Storage (V2 migration...)": V2 remains accurate for `nodes`/`node_events`; the read
   algebra now runs on the V3 projection (A0.2). `schema_migrations` gains V2 AND V3.
3. §5 "Known limits" item (1) (O(rank) cold-cache walk): superseded for PostgreSQL — anchored
   windows are bounded keyset seeks (A0.3); the memory engine still maps structural spans
   in-process (no index; bounded by page budget).
4. §6 window timings and the 5000 ms budget: void — see A0.5.
5. History paging: original §1.5 described seq-ascending pages; the published contract is now
   NEWEST-FIRST `(source_time, seq) DESC` with the 512-char scoped cursor (A0.1).

### A0.7 Known limits (honest, post-amendment)

1. **Predicate/sparse start pages**: with no predicate index, a selective-predicate window with
   NO anchor takes a filtered pass over the eligible forest at fixture scale (measured: single
   pass, ~1 ms at 2,150 nodes; laws-gated correctness). The per-view predicate index remains the
   documented follow-up for 100k/1M; anchored keyset pages are always bounded regardless.
2. **Aggregate root pages** scan roots between anchor and the next eligible root when a fold
   hides intervening roots (bounded by root density; roots are few by construction).
3. **`covers` count proof** relies on `idx_journal_commit_head` uniqueness; pre-V3 rows
   (commit_head NULL) never cover — a resumed pre-V3 journal must be re-committed or reset.
4. Memory interpreter parity: same algebra, same laws, in-process spans instead of SQL seeks.

---

## A1. SECURITY REVIEW — ROUND 1 (2026-12-23, static analysis + fail-closed tests; NO production edits yet)

Round 1 is **static**: the findings below were verified by reading the concrete interpreter code
(`PgStore`, `MemoryStore`, `WindowEngine`, `ProjectionOps`), and the new test specs pin the
EXPECTED fail-closed behavior on both interpreters. They intentionally fail until the round-2
production patch lands (coordinator grant). No production/core/storage file was edited this round.

### A1.1 Confirmed findings (code-verified)

- **F1 — `resolve` skips hidden INTERMEDIATE ancestors (BOTH interpreters).**
  `PgStore.resolve`: `loadNodeRow` returns hidden nodes (eff_hidden is a column, not a filter) and
  `toRoot` recurses through every existing parent regardless of hidden; only the FINAL root's
  `hidden` is checked. `MemoryStore.resolve`: identical shape (`toRoot` walks `nodes.contains(p)`
  without hidden checks; `rootView` merges conversation-hidden only for the final root).
  => A visible leaf under a hidden run under a visible root resolves to the root conversation
  (owner/rev/status leak). Expected: Unavailable.
- **F2 — missing/inaccessible parent silently becomes "root" (BOTH).**
  `toRoot` stops when the parent lookup returns None — which covers BOTH a missing parent row AND
  a grant-inaccessible parent (`readGrantExists` is inside `nodeByIdSql`). The node is then treated
  as a root and resolved through its own `conversation_id` (for a Run that is the denormalized
  root conversation, so cross-conversation runs resolve through the WRONG conversation). Expected
  fail-closed: Unavailable — never guess a root. (Reachable on PG via raw-SQL anomalous topology;
  the write hooks validate parents, so this is a read-side hardening.)
- **F3 — `resolve`'s final conversation query is unscoped (PG).**
  `SELECT conversation_id, status, owner_id, claim_rev FROM conversations WHERE conversation_id = ?`
  — no forest scope, no hidden recheck, no grant recheck. Partially mitigated upstream (start +
  every ancestor pass `loadNodeRow` with forest+grant+eff_hidden), but F2's early stop bypasses
  the root-side checks, and the query is not forest-scoped. Memory: the root conversation's
  workspace grant is never rechecked (only the start node's `canRead`).
- **F4 — window anchor position oracle: hidden / foreign / conversation-hidden anchors (BOTH,
  different mechanisms).**
  Memory/`WindowEngine.planRegular`: `source.nodeById` filters forest+canRead but NOT hidden, and
  `ReadSource.path`/`nodeById` use RAW TreeNodes (no `rootView` conversation merge), so a hidden
  anchor (or a descendant of a conversation-hidden root) gets its true `rankNode` — rows around
  the true slot, `anchorNeighbor` = the adjacent visible row, `hasMore*` flags reflect the true
  position. A never-was anchor instead gets rank 0 / window start — the DIFFERENCE is an oracle.
  PG: `anchorRaw` is a raw flat-row fetch (no hidden/grant check), so foreign-workspace anchors
  (same forest) and hidden anchors also key real positions. (Foreign anchors happen to be
  unknown-equivalent in memory only because `canRead` rejects them; PG leaks.)
  Expected contract: an UNTRUSTED anchor (hidden chain / foreign or inaccessible workspace /
  conversation-hidden / row missing without grave) must be shape-identical to a never-was anchor
  (window-start rows, `anchorHit=false`, `anchorNeighbor=None`, identical flags, identical topRoot).
  Authorized-but-not-row anchors (folded / predicate-filtered) and removed (grave) anchors KEEP
  their structural-neighbor semantics (existing laws pin that; round 1 preserves it).
- **F5 — aggregate anchors (BOTH).** `planAggregate`/`aggregateWindow` map ANY anchor through
  `nodeById`/`anchorRaw` to its root: a hidden descendant anchor yields the root's true rank +
  `anchorHit=true` when the root lands in the page — disclosing which root the hidden node hangs
  under. Foreign/hidden descendants must be unknown-equivalent (`startAggregate`: neighbor None,
  start-position flags); a VISIBLE root anchor stays normal (control).
- **F6 — conversation-hidden is a PG snapshot-only concept: live hides leak until refresh, and
  Run-level conversation hides leak even after rebuild.**
  `node_flat.hidden/chain_hidden` is built by `ProjectionOps.resolvedHidden(n) = n.hidden ||
  (n.kind == Root && convHidden.contains(n.conversationId))` — conversation-hidden merges ONLY for
  Root rows and ONLY at build/refresh time. `eligibility` checks `NOT n.chain_hidden` (snapshot)
  with NO live `conversations.hidden` check (`flatFrom` joins conversations for Root rows only,
  and only for status/archived/owner). `topRootQuery` checks `NOT n.hidden` (snapshot) without
  even joining conversations. => `UPDATE conversations SET hidden = TRUE` leaves window rows and
  topRoot readable until a projection refresh, and there is NO hook that refreshes on a
  conversation-hidden change (the M1 claim path never hides). Additionally, a Run whose
  `conversation_id` differs from its root's (writable: the write hooks check WORKSPACE identity,
  not conversation identity) keeps `chain_hidden=false` even after a rebuild, so hiding that
  conversation never hides the run's rows or its history (`rootConversationReadable` checks the
  ROOT conversation only). Memory side: `rootView` merges conversation-hidden live for roots
  (rows/topRoot/resolve fail closed there) — the divergence is PG-specific; memory's residual
  exposure is the F4 anchor oracle (raw `path()`).
- **F7 — history checks the ROOT conversation only (PG + memory).** A run's OWN conversation
  hidden flag is never consulted (`readHistory` authorization: node + `chainVisible` + root
  conversation readable), so the cross-conversation case in F6 also leaks events.
- **F8 — write-side invariants and purge: implemented, now pinned by tests.** Both interpreters
  refuse (ReadRequestError, never stored): conversation workspace != node workspace; parent
  workspace != node workspace; missing conversation/parent; Root with a parent; Run without a
  parent; duplicate id. `removeNode` purges node events + rows + projection rows and records
  graves. NOTE (documented, not a defect): the topology hooks take NO actor — they are
  harness-only writers; real authorization belongs to M3 ingest.
- **F9 — `NodeGrave` carries no `hidden` field (schema gap).** A removed anchor whose node was
  hidden still gets grave-position neighbors — the grave cannot distinguish "removed while
  visible" from "removed while hidden". Round 2 needs a graves.hidden column (or equivalent) to
  make removed-HIDDEN anchors unknown-equivalent while preserving removed-VISIBLE neighbor
  semantics.
- **F10 — memory `ReadSource.path`/`nodeById` use raw TreeNodes (no `rootView` merge).** The
  chain-visible computation and anchor ranking see unmerged hidden flags for root ancestors;
  harmless for rows (hidden-conversation subtrees are unreachable via span-0 roots) but it is the
  mechanism behind the F4 oracle and must be merged in round 2.

### A1.2 Remaining production patch plan (ROUND 2 — requires coordinator grant; NOT done in round 1)

1. **resolve (both)**: walk the ancestor chain checking visibility at EVERY hop — any hidden
   intermediate (node or conversation, merged) => Unavailable; a missing OR inaccessible parent =>
   Unavailable (never treat a non-root as root). Final conversation lookup: forest-scoped +
   `NOT hidden` + grant recheck (PG); memory: recheck the root conversation's workspace grant.
2. **window anchor trust (both + shared engine)**: compute `anchorTrusted` before using an anchor
   position — node exists, whole chain visible (conversation-merged), workspace grant holds,
   conversation (own + root) not hidden LIVE. Untrusted => identical response to never-was
   (start window / startAggregate, neighbor None, flags per start). Folded/filtered/removed
   ANCHOR trust is unaffected (their neighbor semantics are preserved by existing laws).
3. **live conversation-hidden in PG reads**: `flatFrom` joins `conversations` for ALL kinds (the
   run's `conversation_id` is its owning conversation) and eligibility adds
   `AND NOT COALESCE(c.hidden, FALSE)`; `topRootQuery` joins conversations and checks hidden live.
   `ProjectionOps.resolvedHidden` merges conversation-hidden for ALL kinds (rebuild parity).
4. **history own-conversation check (both)**: authorize the node's OWN conversation hidden/grants
   in addition to the root conversation (closes F7).
5. **graves.hidden (schema, PG)**: add `hidden BOOLEAN` to `node_graves` (+ V4 migration, additive),
   record it in `removeNode`, and treat a removed anchor whose grave is hidden as untrusted (F9).
6. **memory `ReadSource`**: apply the `rootView` merge in `path`/`nodeById` (F10) so engine chain
   visibility and anchor ranking see conversation-merged flags.
7. Re-run the round-1 specs + the full laws (both interpreters) — the pinned tests must go green
   WITHOUT weakening any existing expectation.

### A1.3 Round-1 test inventory (WRITTEN; fail-closed pins expected red until the round-2 patch lands)

All three artifacts now exist on disk. **Red pin** = must FAIL today and must turn GREEN only
via the round-2 production patch (never by weakening the test). **Control** = must pass today
and must stay green (preservation / no-vacuity).

**`memory/src/test/scala/darkforest/memory/MemoryReadSecuritySpec.scala`** (11 tests):

| test | class |
|---|---|
| resolve: visible leaf under a hidden run is Unavailable (A1.F1) | RED (F1) |
| resolve: node under a hidden root is Unavailable; visible-root children resolve | control |
| window: hidden-run + leaf-under-hidden anchors unknown-equivalent (A1.F4) | RED (F4) |
| window: foreign-workspace anchor unknown-equivalent; hidden-root anchor same contract | RED (F4, secret anchor) |
| window: folded anchor keeps structural neighbor (A1.3 preservation) | control |
| window: removed VISIBLE anchor keeps neighbor; removed HIDDEN anchor unknown-equivalent (A1.F9) | RED (F9) |
| aggregates: hidden grandchild events/counts excluded; visible sibling included | control |
| write: cross-workspace conversation/parent topology refused, never stored (A1.F8) | control |
| window: conversation-hidden root subtree invisible; anchor unknown-equivalent (A1.F4/F10) | RED (F4/F10) |
| direct checks: untrusted ids denied everywhere; aggregate anchors + visible controls | RED (F5, secret aggregate anchor) |
| ben (separately authorized) sees the same denials | RED (F4) |

**`postgres/src/test/scala/darkforest/postgres/PgReadSecuritySpec.scala`** (14 tests) — mirrors
the memory pins and adds the PG-only live-mutation cases (test-only DB mutation via raw JDBC,
reusing the `PgReadsSpec` `execRaw` convention; every mutation is restored or covered by the
next `freshStore()` re-seed):

| test | class |
|---|---|
| resolve: visible leaf under a hidden run is Unavailable (A1.F1) | RED (F1) |
| resolve: orphan + inaccessible (foreign-ws) parents must NOT become roots (A1.F2) | RED (F2) |
| resolve: node under a hidden root is Unavailable | control |
| window: hidden-run + leaf-under-hidden anchors unknown-equivalent (A1.F4) | RED (F4) |
| window: foreign-ws + hidden-root + missing anchors unknown-equivalent (A1.F4) | RED (F4) |
| window: removed VISIBLE anchor keeps structural neighbor | control |
| window: removed HIDDEN anchor unknown-equivalent (A1.F9 — graves need hidden) | RED (F9) |
| aggregate: hidden descendant anchor unknown-equivalent; visible root anchor works (A1.F5) | RED (F5) |
| aggregates: hidden grandchild events/counts excluded; visible sibling included | control |
| write: cross-workspace topology refused, never stored (A1.F8) | control |
| window: conversation hidden AFTER projection build goes dark WITHOUT refresh (A1.F6) | RED (F6) |
| window/history: run under another conversation goes dark when its OWN conversation is hidden (A1.F6/F7) | RED (F6/F7) |
| grants: live Read-revocation darkens every read; restore brings it back | control |
| direct checks: untrusted ids denied everywhere; ben sees the same denials | RED (F4) |

Raw-topology INSERTs used by the PG-only cases are schema-legal (no FK on `nodes.parent_id`;
`nodes_run_has_parent` satisfied; `node_events` seeded for the cross-conversation case).

**`laws/src/test/scala/darkforest/laws/ReadConformance.scala`**: three new properties added to
`ruleSet` — `propResolveUntrusted`, `propUntrustedAnchorEqualsUnknown` (Full),
`propUntrustedAnchorAggregateEqualsUnknown` (Aggregate) — each interpreter, >= 30 runs, 0
discards (unchanged parameters: fixedSeed 20250102, maxSize 20, maxDiscardRatio 10f). The
anchor property compares the FULL page shape `(ids, anchorHit, anchorNeighbor, hasMoreBefore,
hasMoreAfter, topRoot)` of an untrusted anchor (secret / maple / n-never-was) against the
never-was anchor under the same request; a refusal (`ReadRequestError`) also counts as
fail-closed. `propResolveUntrusted` denies the trio and requires the visible control `a` to
still resolve (no vacuity). These laws stay red until the patch lands and must NOT be weakened
or removed (comment in `ruleSet` says so explicitly).

Every negative case carries a VISIBLE CONTROL (the same read succeeds when the hiding/grant
condition is absent) so no test can pass vacuously. Preserved-semantics controls: folded/
filtered/removed-authorized anchors keep neighbor semantics; visible root anchors work in
aggregate mode; removed-VISIBLE graves keep structural neighbors; un-hiding a conversation
restores visibility (proves causation, snapshot untouched).

---

## A1.4 SECURITY CORRECTIONS — ROUND 3 (2026-12-23, prepared in private scratch; NOT yet integrated)

**Status**: prepared by executor A in `target/verification/m2-A-auth-YTQC1be4/` (mirrored
relative paths only; originals untouched, sha256 recorded in `ORIGINAL_SHA256.txt`). NO builds,
tests, PG runs, or integration happened in this round — measured integration follows the
coordinator grant once C/B release the build slot. The round-2 memory corrections (see A1.2/
A1.3 and the round-2 report) are the baseline this round builds on; this round adds the PG +
parity fixes that complete the A1 plan.

### A1.4.1 Scope of the round-3 patch (per file)

| File (mirrored in scratch) | Change |
|---|---|
| `postgres/.../PgStore.scala` | F1–F10 read-side corrections: full-chain visibility CTEs for resolve/history/anchor-trust; LIVE own+root conversation checks in eligibility/topRoot/aggregate; grave trust (hidden + grant + scope conversations); removed-anchor degrade to window-start; removeNode retains ONLY structurally-trusted graves with V4 scope metadata; addNode drops stale graves. |
| `postgres/.../ProjectionOps.scala` | `resolvedHidden` merged for ALL kinds (own conversation), not Roots only — the `node_flat` cache can no longer surface a conversation-hidden Run from a stale snapshot (chain_hidden propagation unchanged). |
| `postgres/.../Migrations.scala` | `V4__grave_trust` appended to `Versions` (additive; V1–V3 untouched). |
| `postgres/.../resources/migrations/V4__grave_trust.sql` | NEW: `node_graves.hidden BOOLEAN NOT NULL DEFAULT FALSE`, `own_conversation_id TEXT`, `root_conversation_id TEXT` (nullable). Idempotent (`IF NOT EXISTS`). |
| `postgres/.../PgReadSecuritySpec.scala` | Arithmetic fix: controlled-aggregate `descendantCount(a)` 3 → **4** (a2 + a1 + a11 + visibleChild; hidden run + its leaf excluded) — the vacuity guard at 4 was already correct, so the defect was the expectation, not the check. NEW: grave-scope redaction test (hide a removed-visible grave's conversation post-removal → unknown-equivalent; restore → neighbor back). NEW: re-add/double-removal stale-grave test. |
| `memory/.../MemoryStore.scala` | Parity hygiene: `addNode` drops a stale grave for the re-added id (the round-2 `anchorTrusted` already shadows graves with the node branch; this closes the remove→add(hidden)→remove double-removal gap). |
| `memory/.../MemoryReadSecuritySpec.scala` | NEW: re-add/double-removal stale-grave test (mirror of the PG pin). |
| `laws/.../ReadConformance.scala` | NEW law `propRemovedHiddenAnchorEqualsUnknown`: a removed HIDDEN anchor is shape-identical to never-was (graves never retain hidden nodes). Removed-VISIBLE neighbor semantics stay pinned by the concrete specs (preservation requirement), NOT weakened here. |

No `core/` edits were needed: `NodeGrave` keeps its API (PG grave trust is a SQL-level filter over
V4 columns; memory keeps its internal scope map); `WindowEngine` is untouched (PG degrades the
anchor in `PgStore.window` before the window algebra; memory degrades in `MemoryStore.window`).

### A1.4.2 The trust model, end to end (what "fail closed on broken chains" means now)

Every authorized read path runs the SAME chain predicate — `nodeVisibleChain` / `nodeChainStatus`
(one PK fetch + one depth-bounded recursive CTE, PK joins only): the node and every ancestor must
exist, live in the requested forest and the SAME workspace, be unhidden, belong to a still-visible
conversation (checked LIVE per hop), and be grant-readable (one check suffices: a continuous chain
shares one workspace); a Root must have no parent, a Run must have one, and a missing parent is
never treated as a root. Coverage:

- **resolve**: chain predicate + root conversation read LIVE + root-conversation workspace grant
  re-checked against current membership (F1/F2/F3/F6). Replaces the per-row `toRoot` walk.
- **readHistory**: chain predicate + root-conversation grant check (F2/F6/F7). `chainVisible`
  (hidden-only) removed; own-conversation check now included.
- **window / aggregate**: `anchorTrusted` before the algebra — node anchors trusted only through
  the node branch (the node SHADOWS any grave — parity with memory); removed anchors trusted only
  while their grave passes current authorization. Untrusted ⇒ `request.copy(anchor = None)` ⇒
  window-start shape ⇒ unknown-equivalence by construction (F4/F5). `planHash` excludes the
  anchor, so the degrade is cache-safe. Legitimately folded/predicate-filtered anchors are NOT
  degraded (trust-based, not eligibility-based) — their neighbor semantics are preserved.
- **topRoot / eligibility / aggregate rows**: LIVE own-conversation (`oc`) and root-conversation
  (`rc`) checks in every window query via `flatFrom` joins + `eligibility` conditions; topRoot
  skips conversation-hidden roots live (F6). Fail-closed on a missing conversation row.
- **removed graves**: retained only when the FULL chain was structurally trusted at removal time
  (one batched `unnest` CTE in `removeNode` — no per-row roundtrips); untrusted graves are NOT
  retained; trusted graves record V4 scope (own + root conversation) and are re-checked at every
  read (`grave()` filters forest + hidden + grant + scope conversations) (F9). A re-added node
  never inherits positional memory (addNode drops stale graves; node branch shadows graves).

### A1.4.3 V4 migration + e2e coordination (REQUIRED before integration ships)

`V4__grave_trust.sql` is additive and idempotent; it is appended to `Migrations.Versions`
after V1/V2/V3 (no prior version is rewritten), so a fresh container applies V1–V4 in order and
an existing container applies V4 on next connect (`schema_migrations` gains the row). Existing
`node_graves` rows (and graves injected by harness scripts) land with `hidden = FALSE` and NULL
scope columns.

**DENY-BY-DEFAULT (round-4 grant — this SUPERSEDES the round-3 "NULL = unconstrained" note):**
the read-side trust filter treats UNKNOWN (NULL) grave scope as **DENY**. A grave whose scope was
never recorded is REDACTED (removed anchor degrades to the window-start shape), never served as
"unconstrained". Consequence: **`e2e/harness/m2.mjs` `removeNodeScript` (legacy 7-column grave
INSERT) NO LONGER WORKS UNCHANGED** — its injected graves carry NULL scope and are now redacted.
Coordination items:

1. **D (e2e/harness SQL) — REQUIRED change to `removeNodeScript`:** the grave INSERT must record
   explicit scope, e.g.
   `INSERT INTO node_graves (node_id, forest_id, workspace_id, parent_id, kind, birth, severity, hidden, own_conversation_id, root_conversation_id) SELECT node_id, '<forest>', workspace_id, parent_id, kind, birth, severity, <hidden-flag>, '<own-conv>', '<root-conv>' FROM rm_rows ...`
   where `own-conv` is the removed subtree root's conversation and `root-conv` the same for a
   single-root subtree (or the true root conversation), and `hidden-flag` mirrors `nodes.hidden`
   (the script should carry it through `rm_rows`). Without this, removed-anchor e2e checks will
   see the fail-closed window-start shape instead of the grave neighbor.
2. Any e2e/script path that removes a HIDDEN node must set `hidden = TRUE` on the injected grave
   (or not inject) — the store-level `removeNode` never has this problem (untrusted graves are not
   retained), but a raw script bypassing `removeNode` must be explicit.
3. `PgTestEnv` does not recreate the database. `PgReadsSpec`/`PgReadsScaleSpec` do not assert on
   grave column lists and inject no graves (the scale spec only `DELETE`s them), so they are
   unaffected by the additive columns and the deny default.

### A1.4.4 Latency contract (huge fixture; no forest-wide scans, no per-row roundtrips)

- Window pages remain pure keyset seeks on `idx_node_flat_window`. The LIVE conversation check is
  a per-candidate-row `NOT EXISTS (unnest(string_to_array(n.path_ids,'/')) → nodes → conversations)
  filter — PK lookups bounded by the row's depth, evaluated under the index-driven range scan.
  The driving access path and the `Index Cond: (forest_id=... AND ROW(...))` shape are unchanged
  — **the E worker must re-run `explainWindow` evidence on the 100k/1M fixtures after integration**
  (the `PgReadsScaleSpec` EXPLAIN assertions check `idx_node_flat_window` / `idx_node_flat_root`
  presence and the ABSENCE of `Seq Scan on node_flat`; the walk joins `nodes`/`conversations` by
  PK, so those assertions should hold, but the plan gains a subplan and p95 must be re-measured).
- `offset != 0` windows (`countEligible`/`countEligibleRoots`) also carry the walk: still one
  index-assisted count per request, but re-measure on the huge fixture; the materialization cap
  (65536) and honest hasMore truncation are unchanged.
- resolve/history/anchor-trust: one PK fetch + one depth-bounded recursive CTE per call — O(depth),
  never O(forest). `removeNode` grave verdicts: one batched CTE over the removed ids — O(subtree ×
  depth) rows in ONE query (harness write path; fixtures are bounded).
- No new per-row roundtrips were introduced anywhere; the old `resolve` per-ancestor walk was
  REPLACED by the CTE. The round-3 `oc`/`rn`/`rc` per-row joins were REMOVED in round 4 in favour
  of the single `path_ids` walk (which subsumes own + root + intermediate and is depth-bounded).

### A1.4.5 Synthetic-seed invariant verification (static; no runs this round)

Verified against `SyntheticSeed`/`SyntheticForest` + `Seed.scala` + `ProjectionOps`: every seeded
node's conversation exists in the forest; every Run has a parent in the same forest/workspace;
Roots have no parent; seeded conversation `hidden` flags leave all fixture rows visible except
`secret` (hidden) and `maple` (foreign workspace) — the all-kinds `resolvedHidden` merge changes
no fixture row's visibility (no seeded Run has a hidden own-conversation distinct from its root's).
The `node_flat` cache cannot surface hidden rows from a stale snapshot twice over: ProjectionOps
merges conversation-hidden for ALL kinds at build/refresh time, and reads additionally walk the
FULL ancestry LIVE via the `path_ids` eligibility filter (own + every intermediate + root —
A1.4.2/A1.5), so a conversation hidden after the last refresh goes dark without one.

### A1.4.6 Known limits (honest)

1. **Intermediate conversation divergence — ROWS FIXED (round 4), aggregate COUNTS residual:**
   a Run whose own conversation differs from its root's (reachable only via raw SQL — the write
   path forbids cross-workspace, not cross-conversation) is now checked LIVE for EVERY hop by the
   `path_ids` eligibility walk, so a newly-hidden INTERMEDIATE conversation cannot leak its
   subtree ROWS (descendants / aggregate-mode rows / window rows) or a stale `node_flat` snapshot.
   **Residual:** the stored aggregate FIELDS on a visible ancestor (`descendantCount` = `vdc`,
   `latestActivity`) are build-maintained; after a post-build conversation hide they still count /
   timestamp the hidden subtree until the next projection rebuild/refresh. Live exact recomputation
   is O(subtree) per row — incompatible with "no heavy scans" — and no store API mutates
   conversations to trigger a refresh, so this is documented, not silently ignored. Memory is
   live-correct here (in-memory `pathOf` eligibility + hidden-aware aggregate walks); the residual
   is PG-only and only for the raw-SQL post-build scenario.
2. **Grave re-check depth**: a trusted grave's scope covers own + root conversations; an
   intermediate ancestor conversation hidden post-removal does not redact the grave (memory's
   `graveTrusted` has the same scope semantics — parity holds).
3. Round-3/4 changes are UNCOMPILED and UNRUN (builds prohibited in the prep/integrate rounds):
   red/green state after integration is unverified; the build plan below is the integration gate.

### A1.4.7 Next build plan (measured integration — requires the coordinator's build grant)

1. Sync scratch → checkout (only the 8 files in A1.4.1; originals' sha256 in `ORIGINAL_SHA256.txt`
   detect races — re-hash before syncing; abort if any original changed since this round).
2. `tools/engine/pg-lifecycle.sh start`; wait for ready.
3. Compile: `flock -w 600 "$PWD/project/build.properties" sbt "postgres/compile" "memory/compile"`
   (Java 21, `SBT_OPTS='-Xmx1536m -XX:ActiveProcessorCount=2'`).
4. Tests, in order: `memory/test` (33 M1/M2 + 12 security), `laws/test` (41 + 1 new law × 2
   interpreters), `postgres/test` (37 + 17 security + scale). Expected: ALL green — the round-2
   memory pins turn green with the round-2 patch; the PG red pins (F1/F2/F4/F5/F6/F7/F9) turn
   green with THIS patch; no existing expectation weakened (the one arithmetic fix 3→4 strengthens
   the controlled aggregate).
5. Re-run `explainWindow` evidence on the scale fixture (A1.4.4) and record p95 vs the 500 ms
   budget; update §6 if numbers move.
6. e2e: run `e2e/harness/m2.mjs` remove-node + grave scripts against the migrated DB (A1.4.3
   coordination); confirm removed-anchor neighbor behavior end to end.
7. Cleanup: stop PG containers, remove DB fixtures, release the build slot.

---

## A1.5 SECURITY CORRECTIONS — ROUND 4 (INTEGRATION + grave deny-by-default + live ancestry walk)

**Status**: integrated by executor A after the mandatory hash gate (checkout originals verified
against `ORIGINAL_SHA256.txt` — no race with C/B; scratch verified against `CORRECTED_SHA256.txt`).
Ownership honoured: only `postgres/src/**`, `memory/src/**`, `laws/src/test/**`,
`tools/engine/m2-reads.md` touched; NO core change, no build/sbt/Java/PG/test execution this round.

### A1.5.1 What round 4 changed on top of the round-3 preparation

| Area | Change |
|---|---|
| **Grave scope (A1.F9)** | UNKNOWN (NULL) scope now **DEFAULTS TO DENY** (round-4 grant) — supersedes the round-3 "NULL = unconstrained" note. `grave()` requires `own_conversation_id IS NOT NULL AND root_conversation_id IS NOT NULL` plus both conversations still visible; a pre-V4 or scope-less injected grave is REDACTED (anchor degrades to window-start), never served. `V4__grave_trust.sql` comments updated. |
| **Live ancestry walk (A1.F6/F7)** | The per-row `oc`/`rn`/`rc` joins were REPLACED by one bounded `NOT EXISTS (unnest(string_to_array(n.path_ids,'/')) → nodes → conversations → hidden)` eligibility filter. It checks the node's OWN, EVERY INTERMEDIATE ancestor's, and the ROOT conversation LIVE per hop, so a conversation hidden after the last projection refresh goes dark WITHOUT a refresh — intermediate ancestors included — and the stale `node_flat` cache can no longer surface a hidden subtree. Depth-bounded PK lookups under the index-driven keyset scan; NOT a forest-wide scan. Memory already had this property (`engineView` + `pathOf(n).forall(p => !p.hidden)` eligibility); PG now matches. |
| **PG security spec** | +3 tests: NULL-scope grave DENY (with scoped-grave control); LIVE newly-hidden INTERMEDIATE conversation cannot leak its subtree (r1/r2/r3 chain, r3 is the stale-snapshot victim; r1 visible control; restore proves causation); REVOKED-grave anchor degrades to never-seen in BOTH regular and aggregate branches. The round-3 arithmetic fix (`descendantCount(a)` 3→4) stands. No existing expectation weakened. |
| **Memory** | No new change needed: grave trust is already deny-by-default (`graveScopes.get(id).exists` — a missing scope entry is untrusted) and intermediate conversations are already handled live (`pathOf` eligibility). The round-3 `addNode` stale-grave hygiene stands. |
| **Laws** | No new law — the ten names below are the final inventory. Laws cannot construct a live conversation hide (no store API mutates conversations), so that surface is pinned by the concrete PG spec instead. |

### A1.5.2 Exact D/E changes required (compatibility beyond deliberate grave metadata)

- **D (e2e/harness SQL) — REQUIRED:** `e2e/harness/m2.mjs` `removeNodeScript` injects graves with
  only the legacy seven columns. Under deny-by-default those graves are redacted, so removed-anchor
  e2e checks would see the window-start shape instead of the grave neighbor. D must extend the
  INSERT to carry `hidden`, `own_conversation_id`, `root_conversation_id` (carry `nodes.hidden`
  through `rm_rows`; use the subtree-root conversation for own/root on single-root removals).
  D should also align `rebuildSql`'s hidden resolution with the ALL-kinds `resolvedHidden` merge
  (the fixture's only hidden node is childless `n-oak-secret`, so behaviour is unchanged today,
  but the comment/logic should not drift from `ProjectionOps`).
- **E (scale/measurement) — RE-MEASURE:** the eligibility walk adds a per-candidate-row subplan.
  Re-run `explainWindow` on the 100k/1M fixtures; confirm `idx_node_flat_window` / `idx_node_flat_root`
  are still used and no `Seq Scan on node_flat` appears (the `PgReadsScaleSpec` assertions), and
  record p95 against the 500 ms budget. The scale seed/hooks are otherwise compatible (the scale
  spec injects no graves; it only `DELETE`s them).
- **Seed/hooks:** `Seed.scala` and the M1 seed values are unchanged; no seeded node/conversation
  link violates the invariants (A1.4.5), so no seed change is required.

### A1.5.3 F1–F10 re-review (post round-4 code state)

| Finding | Remedy (current state) |
|---|---|
| F1 resolve skips hidden intermediate ancestors | `nodeVisibleChain` per-hop `NOT hidden` + conversation check; leaf-under-hidden resolve is Unavailable (PG + memory specs). |
| F2 orphan / inaccessible parent becomes root | chain CTE requires parent existence + workspace/forest continuity; broken chains fail closed (PG F2 spec; memory `ancestryChain`). |
| F3 root-conversation grant not re-checked | resolve re-reads the root conversation LIVE and re-checks its workspace grant against current membership. |
| F4 hidden anchor position oracle (regular) | `anchorTrusted` degrade → `anchor = None` → window-start shape; unknown-equivalence pinned (PG + memory + laws). |
| F5 hidden anchor aggregate oracle | same degrade feeds the aggregate branch (`startAggregate`); laws `propUntrustedAnchorAggregateEqualsUnknown` + PG spec. |
| F6 conversation hidden after build (root AND Run AND intermediate) | LIVE `path_ids` walk (own + intermediate + root) + live topRoot skip + ALL-kinds `resolvedHidden` at build; PG intermediate test pins the stale-cache case. |
| F7 history own-conversation check | `readHistory` runs `nodeVisibleChain` (per-hop conversation) + root-conversation grant. |
| F8 cross-workspace write | `addNode` refuses mismatched conversation/parent workspace, never stores (PG + memory specs). |
| F9 grave trust / hidden graves | removeNode retains only structurally-trusted graves with V4 scope; `grave()` re-checks forest + hidden + grant + scope conversations LIVE; UNKNOWN scope DENIES; re-add drops stale graves; node branch shadows graves. |
| F10 conversation-hidden root anchor | live root-conversation check + degrade; memory F10 + PG specs. |

### A1.5.4 Final law inventory (10 names — `ReadConformance.ruleSet`)

1. `propWindowShape` — unique ids, clipped-edge/ancestor context, anchorHit soundness.
2. `propNoLeak` — no hidden/foreign row or aggregate leaks.
3. `propOverlap` — adjacent windows agree on overlap.
4. `propPatchEquivalence` — incremental patches equal a fresh authorized projection.
5. `propResolve` — resolve invariants (+ visible control).
6. `propHistoryPaging` — newest-first keyset paging + cursor round-trip.
7. `propResolveUntrusted` — round-1: secret/maple/never-was Unavailable + visible control.
8. `propUntrustedAnchorEqualsUnknown` — round-1: untrusted anchor shape-equals never-was (Full).
9. `propUntrustedAnchorAggregateEqualsUnknown` — round-1: same, Aggregate detail.
10. `propRemovedHiddenAnchorEqualsUnknown` — round-3: removed HIDDEN anchor shape-equals never-was.

Laws run against BOTH the memory reference and real PostgreSQL via the store factory. Removed-
VISIBLE neighbour semantics are a PRESERVATION requirement pinned by the concrete interpreter
specs, deliberately not weakened into the laws.

### A1.5.5 Hypotheses for the measured integration gate (to be confirmed, not assumed)

- Compile: scratch is statically reviewed but UNCOMPILED — expect possible minor Scala 3 nits
  (indentation/`unnest` binder) on first `postgres/compile`.
- `memory/test` 33 + 12 security; `laws/test` 41 + 1 new law × 2 stores; `postgres/test` 37 + 20
  security (15 round-1 + 2 round-3 + 3 round-4) + scale — expected ALL green.
- Scale EXPLAIN: index access preserved; p95 re-measure pending (A1.5.2).
- e2e remove-node/grave scripts: green ONLY after D's explicit-scope change (A1.5.2); until then
  removed-anchor e2e sees the fail-closed window-start shape (deliberate).

## A1.6 MEASURED INTEGRATION GATE — ROUND 5 (build grant: green verification + latent-bug fixes + residual assessments)

Round 5 ran the coordinator's limited build grant against the integrated round-4 state
(checkout ≡ scratch ≡ `CORRECTED_SHA256.txt`). Scope held: only `postgres/src/**`,
`memory/src/**`, `laws/src/test/**`, `tools/engine/m2-reads.md`. **No `core/` change.** Isolated
lifecycle PG (`tools/engine/pg-lifecycle.sh`, default tmpfs profile) only; the run id + exact
container were validated on entry and re-validated for cleanup on exit. No background jobs.

### A1.6.1 Measured result (unfiltered suites)

| scope | result | notes |
|---|---|---|
| `memory/test` | **45 / 45** | incl. the 12 `MemoryReadSecuritySpec` tests |
| `postgres/test` | **57 / 57** | incl. the 20 `PgReadSecuritySpec` tests; scale EXPLAIN + p95 below |
| `laws/test` | **41 / 41** | `ReadConformance[memory]` and `[postgres]`: `seed=20250102 properties=10 succeeded=10 discarded=0` |

Law workload matches the grant exactly: the 10 named properties (§A1.5.4) × 30 iterations ×
2 interpreters, fixed seed `20250102`, **zero discards**; cross-suite counts independent.

Scale evidence (`PgReadsScaleSpec`, ~2.1k-node fixture): real `EXPLAIN` shows the window keyset
statements on `idx_node_flat_window` / `idx_node_flat_root` with **no `Seq Scan on node_flat`**;
warm window **p95 = 146 ms** (max 158 ms) vs the 500 ms budget — the round-4 bounded `path_ids`
eligibility walk did **not** regress the access path. Migrations are additive + idempotent
(`ensureSchema` converges on re-apply; `schema_migrations` = V1…V4, no prior version rewritten).

### A1.6.2 Latent defects fixed (first-ever compile of the round-2/3/4 edits)

Rounds 2–4 were statically reviewed only (no build). The first compile surfaced two latent
defects, both fixed in scope:

1. `MemoryStore` grave-scope recording called `.conversationId` on the `NodeId` returned by
   `trueRootId` (`value conversationId is not a member of NodeId`). Fixed to resolve the
   conversation via `nodes.get(top).map(_.conversationId)`.
2. `PgStore.removeNode` grave insert bound `rc.value` where `rc` is the raw JDBC `String`
   (`root_conv`) — `java.lang.String.value` is inaccessible. Fixed to bind `rc` directly.

### A1.6.3 Test alignments (intent preserved; no weakening)

- `MemoryReadsSpec` "unknown anchor …" pinned the **pre-security** rank-0 first-row neighbor
  (`Some(b)`). The accepted A1.F4/F5 contract (rounds 1–4, woven into the law + both security
  specs + PG) degrades an untrusted/never-seen anchor to the window-start shape — identical to
  `anchor = None`, **no neighbor**. Two never-seen ids (`n-never`, `neverWas`) cannot behave
  differently, so the single obsolete literal was aligned to the contract (compared against the
  `anchor = None` page). Full shape-equivalence stays pinned by `MemoryReadSecuritySpec` and the
  `ReadConformance` untrusted-anchor laws. **This is the one M2 assertion whose literal
  expectation changed — flagged for coordinator sign-off.**
- `PgReadsSpec` migration test: expected version list extended `+ V4__grave_trust` (additive),
  and the fixture-count assertions now `Seed.seed` first so they are deterministic regardless of
  which spec ran earlier on the shared lifecycle DB (cross-suite isolation). Counts/intent
  unchanged.
- `ReadConformanceSpec`: raised only the munit per-test timeout **ceiling** (30s → 300s). The PG
  interpreter builds a freshly seeded store per iteration (10 props × 30), which legitimately
  exceeds 30s on a shared machine. Workload/seed/iteration counts/assertions unchanged; production
  query performance is measured by `PgReadsScaleSpec`, not this harness.

### A1.6.4 Residual assessment 1 — stored aggregates go stale on a post-build conversation hide

**State (honest).** Row visibility is live-correct: the round-4 bounded `path_ids` eligibility
walk excludes a node whose OWN, every INTERMEDIATE, or ROOT conversation is hidden (pinned by the
`PgReadSecuritySpec` LIVE-intermediate test incl. its restore control); `resolve`/`readHistory`
fail closed per hop. **However** `node_flat.vdc` (`descendantCount`) and `latest_activity` are
build-maintained stored columns read verbatim. A conversation hidden by **raw SQL after the last
projection refresh** leaves those two aggregates on a visible ancestor counting/timestamping the
hidden subtree until the next rebuild. The round-4 LIVE test asserts rows/resolve/history —
**not** the aggregate fields.

**Reachability (bounded).** No store or wire API mutates `conversations.hidden` (the only
`UPDATE conversations` is the M1 claim: `owner_id`/`claim_rev`). Store mutations (add/removeNode,
severity) keep aggregates current via the incremental projection path. The staleness is therefore
reachable **only** by direct SQL against the database — not through the authorized read/write
surface. Defense-in-depth, not an open production oracle.

**Proposed bounded fix (NOT implemented this round — A1.6.6).** A narrow trigger on
`UPDATE OF hidden ON conversations` guarded by `OLD.hidden IS DISTINCT FROM NEW.hidden` that
(a) flips `chain_hidden` over the affected subtree and (b) re-aggregates `vdc`/`latest_activity`
up the ancestor chain from stored child aggregates — O(depth × branching) per hide, **not**
O(forest), zero per-read cost. Requires a **V5** migration (V4 is already applied to any live
container; rewriting V4 would not re-apply) + hide/restore tests on a hidden **intermediate** and
**root** conversation + aggregate assertions + a plan-bound check.

### A1.6.5 Residual assessment 2 — `path_ids` `/` delimiter vs ids containing a slash

**State.** `node_flat.path_ids` is root-first, `/`-joined, self-inclusive (`ProjectionOps`:
`parentPathIds + "/" + id.value`). The round-4 eligibility walk reconstructs the chain with
`unnest(string_to_array(path_ids, '/'))`. A node id containing `/` would split into bogus segments
matching no `nodes.node_id`, so the walk could silently skip a hidden ancestor — a potential
reveal of an arbitrary missing chain.

**Mitigation already present.** Ids are "opaque at the boundary": the **wire layer validates
their shape** (`darkforest.wire.Validate`) before ids reach the store, and every accepted/seeded
id (`n-oak-a`, `conv-oak-target`, …) contains no `/`. The risk materializes only if a slash-bearing
id bypasses the wire layer (direct DB insert, or a future wire gap).

**Recommendation (defense-in-depth, NOT implemented this round).** Upstream id validation is the
primary control; additionally pin it at the storage boundary — a `CHECK (node_id NOT LIKE '%/%')`
(and likewise `conversation_id`) in a V5 migration (additive; existing clean ids unaffected), or
store-level refusal in `addNode`. Pair with a regression test. No M3 ingest required.

### A1.6.6 Why the two residuals are reported, not patched, in this round

The build grant caps unfiltered suite runs and bounds compute on a shared machine; the gate was
consumed bringing the integrated state to green (each unfiltered run surfaced a successive
first-failure — memory anchor contract, then the V4 version list, then cross-suite seed
isolation, then the law-suite timeout ceiling). Both residuals need a **new migration +
trigger/validation SQL + new tests + a verification run**, and an unverified trigger would violate
"do not claim guarantees not present". They are therefore specified concretely above (A1.6.4 /
A1.6.5) for a scoped follow-up grant rather than landed unmeasured. Neither affects the green M2
state: rows, resolve, history and anchors are live-correct; the aggregate fields are current for
every store-driven mutation, and the delimiter risk is closed upstream by wire validation.

## A1.7 V5 SECURITY CORRECTIONS — ROUNDS 6–7 (integrated; build VERIFIED green — see A1.8)

Round 6 prepared the minimum credible fixes for the two round-5 residuals (A1.6.4 stored
aggregates / chain-hidden staleness, A1.6.5 path delimiter) in a private scratch
(`target/verification/m2-A-v5-991W3dqS`; mirrors only `postgres/src/**`, `memory/src/**`,
`tools/engine/m2-reads.md`; originals hashed in `ORIGINAL_SHA256.txt`). Round 7 verified the hash
gate (checkout ≡ originals, scratch ≡ `CORRECTED_SHA256.txt`), integrated V5 into the checkout, and
applied the review corrections: the delimiter guard is **node_id only**, **scoped locking** precedes
the aggregate reads, and **top-down `chain_hidden` maintenance** lets an ancestor hidden at build
time be un-hidden and its subtree restored WITHOUT a rebuild. The build below verifies this.

### A1.7.1 A1.6.4 — transactional aggregate maintenance (V5 trigger)

`node_flat.vdc` / `latest_activity` / `chain_hidden` are build-maintained snapshots. A raw-SQL
conversation hide left ancestors counting/timestamping the hidden subtree until a full rebuild;
symmetrically, a conversation **hidden WHEN THE FLAT WAS BUILT** and later un-hidden left
`chain_hidden` stuck TRUE, blocking the subtree from ever returning without a rebuild. **V5**
(`V5__conversation_visibility_trust.sql`, additive; registered after V4 in `Migrations.Versions`)
adds `darkforest_conversations_hidden_trg` — an `AFTER UPDATE OF hidden ON conversations` row
trigger guarded by `OLD.hidden IS DISTINCT FROM NEW.hidden` (real transitions only; idempotent under
re-fires). On a flip, inside the firing transaction:

1. **scoped lock** — compute the affected region (the conversation's rows + ancestors + descendants)
   and lock it `FOR UPDATE` in deterministic `node_id` order BEFORE any aggregate / chain read, so
   concurrent flips touching overlapping regions serialise (the consistent ascending order rules out
   deadlock);
2. mirror the transition onto `node_flat.hidden` for the conversation's OWN rows
   (`node flag OR conversation flag`);
3. recompute `chain_hidden` **top-down** over the affected subtree — the topmost seeds take their
   parent's CURRENT `chain_hidden` (parents outside the region are unaffected by this flip) and the
   recursion propagates the recomputed value downward, so un-hiding an intermediate also clears its
   descendants;
4. recompute `vdc` / `latest_activity` **bottom-up** over the conversation's rows + ancestor chain —
   deeper rows first, so each parent reads fresh child aggregates. `resolvedHidden` is read LIVE
   (`nodes.hidden OR conversations.hidden`); the formulas match `ProjectionOps.computeAll` exactly
   (`v = Σ(1 + child.vdc)`, `act = max(own-term, max visible child act)` over non-hidden children);
   `eventMax` comes from `node_events`.

**Cost/limits.** Per-update, NOT per-read: window reads pay nothing. Every recompute is bounded by
the affected region (depth × branching); the untouched forest is never scanned and NO rebuild is
needed before rows AND aggregates are correct. A root-conversation hide/un-hide is inherently
O(forest) — the whole visibility changed — but still once-per-write, never per window. **The round-4
live `path_ids` eligibility walk is RETAINED** (critical authorization). Because the trigger now
maintains `chain_hidden` correctly the walk is no longer load-bearing for conversation-hidden
correctness, but it is kept as defense-in-depth; removing it would need a tested-equivalence run
(the grant permits removal only if tested equivalent).

### A1.7.2 A1.6.5 — `/` delimiter safety at both stores + the storage boundary

`path_ids` joins ancestor NODE ids with `/`; a slash-bearing id would split into bogus segments that
match no `nodes.node_id` and could silently shorten the eligibility walk. Wire validation is the
primary control but cannot be assumed for every writer, so the shape is refused at three layers:

- **PG store** (`PgStore.addNode`): `node.id.value.contains('/')` → `ReadRequestError` (fail-fast,
  before any DB roundtrip).
- **Memory store** (`MemoryStore.addNode`): the same refusal (parity + defense-in-depth; memory
  models ancestry as a parent linked-list, but ids cross the store/wire boundary).
- **Storage boundary** (V5): `CHECK (node_id NOT LIKE '%/%')` on `nodes` **only** (additive
  `DROP CONSTRAINT IF EXISTS` + `ADD CONSTRAINT`; existing clean ids validate cleanly; a stray slash
  fails the migration loudly rather than corrupting interpretation). `conversation_id` is
  deliberately NOT constrained: it is not a `path_ids` component, so a CHECK on it would be
  superfluous for path safety and risks a plan-incompatible constraint (round-7 review).

Ids remain opaque elsewhere; no byte-format change is required from any role.

### A1.7.3 Tests added (scratch; unrun)

- `PgReadSecuritySpec`: (a) A1.6.4 intermediate — a dedicated conversation hidden live drops the run
  from the visible root's stored count (4→3) and activity (999999→3000) BEFORE any rebuild, with a
  restore control; (b) A1.6.4 root — a root conversation hidden live darkens its subtree, leaks no
  aggregate, does not over-refuse sibling roots, restore control; (c) **round-7 chain_hidden** — a
  conversation hidden WHEN THE FLAT WAS BUILT and un-hidden live restores the intermediate +
  descendant subtree (no stale blocker) with the root count/activity correct (3→5, 3000→8800) BEFORE
  any rebuild; (d) A1.6.5 — slash **node** ids refused at the store boundary and the storage
  boundary (loud `SQLException`), slash-free control accepted.
- `MemoryReadSecuritySpec`: A1.6.5 — slash node id refused at the store boundary, slash-free control.
- `PgReadsSpec`: version list extended with `V5__conversation_visibility_trust` (additive).

Memory needs NO A1.6.4 fix: it computes aggregates LIVE per read (`latestActivity` walk checks
`conversationVisible`; `descendantCount` via `WindowEngine.authorizedDescendants` over `engineView`,
which mirrors conversation-hidden into `hidden`), so there is no rebuild-staleness window.

### A1.7.4 Verification pending (no build this round)

The round-7 grant sequence: hash gate (PASSED — checkout ≡ originals, scratch ≡ `CORRECTED`),
integrate, targeted `postgres/testOnly darkforest.postgres.PgReadSecuritySpec` with the fixture,
then UNFILTERED `memory/test postgres/test laws/test` (max two runs) under the default pg-lifecycle
temp profile. Measured results (time, plans, errors) are recorded in A1.8 below as they land.

### A1.7.5 D / E implications

- **D (e2e):** any harness **node** id containing `/` is now refused loudly (store `ReadRequestError`
  / storage `SQLException`); accepted fixture ids are slash-free, so no change is expected.
  (`conversation_id` is NOT constrained — it is not a path component.) If D hides OR un-hides
  conversations via raw SQL, rows AND stored aggregates are now repaired transactionally (no rebuild
  needed). `schema_migrations` now includes V5.
- **E (scale/explain):** window-read plans and p95 are unaffected (the trigger is write-side only;
  the scoped lock is per conversation flip). The `path_ids` eligibility subplan is RETAINED, so
  `explainWindow` keeps its current shape.

## A1.8 ROUND-7 BUILD VERIFICATION — MEASURED RESULTS (slot released)

The round-7 build ran under the exclusive limited slot. Everything below is MEASURED, not promised.

**Hash gate (PASSED).** `ORIGINAL_SHA256.txt` verified all 7 checkout files against the pre-round-6
originals; `CORRECTED_SHA256.txt` verified all 8 scratch files. Integration proceeded only after both
gates matched. (Post-integration the V5 SQL was rewritten per the round-7 review items, so its
checkout hash intentionally differs from the round-6 `CORRECTED` value; a pre-integration backup of
the 7 originals is at `target/verification/m2-A-round7-pre-integration.tar.gz`.)

**Review corrections applied before the build.** (1) delimiter guard on `nodes.node_id` ONLY — no
`conversation_id` CHECK (it is not a path component; avoids a superfluous plan-incompatible
constraint); (2) no existing constraint dropped — all V5 DDL is `DROP CONSTRAINT IF EXISTS` /
`CREATE OR REPLACE` / `DROP TRIGGER IF EXISTS` guarded (additive + idempotent); (3) scoped locking —
the trigger locks the affected region `FOR UPDATE` in deterministic `node_id` order (a plpgsql
FOR-over-cursor, used instead of `PERFORM … FOR UPDATE` for unambiguous portability) BEFORE any
aggregate / chain read; (4) top-down `chain_hidden` maintenance so a conversation hidden WHEN THE
FLAT WAS BUILT and later un-hidden restores its subtree (no stale blocker) with correct aggregates
BEFORE any rebuild.

**Targeted spec (first, with fixture).** `postgres/testOnly darkforest.postgres.PgReadSecuritySpec`
— **24/24 passed** (20 round-5 + 3 round-6 + the round-7 chain_hidden pin). One compile defect found
and fixed in scope: an inline `…toMap(a)` in the root test is a Scala-3 explicit-`using`-argument
misparse; changed to `…toMap.apply(a)` (identical semantics; no assertion weakened). The round-7
chain_hidden test is a true red pin — without the V5 `chain_hidden` recompute the un-hid subtree
stays blocked and the aggregates stay stale.

**UNFILTERED run (1 of the 2 allowed — no second run needed).** Each suite ran under the mandated
`flock`/`timeout 570s sbt -batch` wrapper (separate invocations only to respect the per-call cap;
together they are ONE unfiltered execution of the full suite):
- `memory/test` — **46/46 passed** (45 round-5 + 1 round-6), ~2 s.
- `postgres/test` — **61/61 passed** (57 round-5 + 3 round-6 + 1 round-7), ~15 s.
- `laws/test` — **41/41 passed**, ~63 s; `ReadConformance[memory]` and `ReadConformance[postgres]`
  both `properties=10 succeeded=10 discarded=0` (seed=20250102) — all ten laws hold against BOTH
  interpreters.

**Migration / schema state (measured via the lifecycle psql).** `schema_migrations` = V1__initial,
V2__reads, V3__projection_and_commit_head, V4__grave_trust, V5__conversation_visibility_trust — V5
applied, no prior version rewritten. `darkforest_conversations_hidden_trg` and
`nodes_node_id_no_delimiter` both present; no `conversation_id` constraint.

**No performance regression (measured).** `PgReadsScaleSpec` green: "REAL window keyset statements
use idx_node_flat_window, never a seq scan" and "warm p95 under 500ms across deep/initial/dense/
sparse cases (measured)". The emitted EXPLAIN ANALYZE reaches `node_flat` via `idx_node_flat_window`
(Index Scan / Index Scan Backward), window-query execution ~2.4 ms / ~20 ms; the only Seq Scans are
on `nodes` / `conversations` / `membership_grants` inside the RETAINED path_ids eligibility walk +
grant check — unchanged from round 5. The V5 trigger is write-side only and the CHECK constraint
validates once at migration time, so read plans and p95 are untouched.

**Cleanup (verified).** PG stopped via `pg-lifecycle.sh stop` (exact three-label + run-id ownership
verification); status back to "not running"; `pg.run` / `pg.env` removed; zero leftover lifecycle pg
containers; the pre-existing `darkforest-dashboard` container untouched. No background jobs, no
dev/verify/server/browser, no core edits. Build slot released.

---

## A2. JOURNAL-CHANGE DEPENDENCY (`journalRange`) + OP CONSTRAINTS + INVALIDATION ROUTING

**Status:** INTEGRATED (round `m2-A-invalidation-1212`; review corrections applied + real
integration under an exclusive offline build slot). Integrated surface:
`core/Reads.scala` (`journalRange` trait default), `core/JournalRangeProof.scala` (NEW — the
validator), `memory/MemoryStore.scala` + `postgres/PgStore.scala` (implementations; PG also
carries the round-12 Stage-1 watcher same-connection coverage), focused specs
(`MemoryJournalRangeSpec`, `PgJournalRangeSpec`, `PgStoreWatcherSameConnSpec`) + the
WindowEngine rank-parity regressions in `MemoryReadsSpec`/`PgReadsSpec`. Scratch mirror +
originals pinned in `target/verification/m2-A-invalidation-1212/` (`ORIGINAL-SHA256.txt`,
`backup/`). The C-shape adapter types (`JournalEffect`/`ClassifiedJournalEntry`/`JournalProof`/
`JournalRoutingAdapter`) remain a SCRATCH PROPOSAL ONLY (NOT integrated) — C owns the static
route using ONLY `ForestReadStore.journalRange` raw validated rows (A2.3).

### A2.1 The dependency: cheap, bounded, head-indexed atomic proof

`ForestReadStore.journalRange(forestId, afterHead, throughHead): Option[List[JournalEntry]]`
(trait default `None` = unknown) is the EXACT-contiguity proof over `(afterHead, throughHead]`:

- **EXACTLY ONE row per committed head** in the range, ordered by `commit_head` — validated by
  the pure core validator `JournalRangeProof.prove` (the single source of truth; both stores
  delegate). `Some(rows)` = positive proof; the range is EMPTY only when
  `throughHead == afterHead` (yields `Some(Nil)`).
- **REQUIRES `throughHead <= committed forest head` in the SAME snapshot** (PG: a `head_ok` CTE
  cross-joined into the ONE statement; memory: the heads map under the store lock). A stray row
  ahead of the committed head can never cover.
- **`None` = UNKNOWN, always safe-fallback**: inverted (`throughHead < afterHead`), negative
  `afterHead` (caller error), range wider than `JournalRangeProof.MaxRange` = **256** (overflow
  guarded for every `Long` head pair), beyond the committed head, gap, pruned/legacy row,
  foreign/invalid data, duplicate/out-of-order rows — anything unprovable. There is NO fuzzy or
  partial coverage: `None` means "no proof exists", and callers MUST re-read.
- **HEAD-INDEXED, never seq-as-head**: the range is keyed on `commit_head` (the per-forest
  journal position filled under the head lock at commit — V3 `idx_journal_commit_head`); `seq`
  is never a head. The existing unique index makes the read a bounded index scan; NULL
  `commit_head` (pre-V3 legacy) rows can never satisfy `commit_head > ?` and can never cover
  (same rule as `covers`).
- **ATOMIC by construction**: ONE query = ONE consistent snapshot (PG: single `inRead`
  statement; memory: store-lock scan). No cross-query time-of-check/time-of-use window.
- **Internal dependency API** (server-side refresh routing): NEVER serialized to the wire, and
  it never authorizes a read by itself — policy/eligibility remain the only read gates.

### A2.2 Op constraints — ACTUAL op strings (verified by reading every writer)

Journal writers today, and their EXACT op strings:

| op | writer | semantics |
|----|--------|-----------|
| `claim` | PgStore submit (`Effect.TakeOwnership`), MemoryStore submit | ownership + rev change on ONE conversation |
| `release` | same (`Effect.ReleaseOwnership`) | same, released |
| `node-upsert` | PgStore `addNode`, MemoryStore `addNode` | tree membership change (node + subtree under it) |
| `node-remove` | PgStore `removeNode`, MemoryStore `removeNode` | removal (grave path) |
| `severity` | PgStore `updateSeverity`, MemoryStore `updateSeverity` | ordering change within a run |
| `activity` | scale-harness ingest ONLY (`tools/scale/harness/load.mjs buildBatchSql`) | EXCLUSIVE source-time (`latest_activity`) change for the batch's conversation family — see below |
| `none` | — | `Effect.NoChange` is NEVER journaled (submit journals only when effect ≠ NoChange) |

**`activity` constraints** (from `load.mjs buildBatchSql`, read this round): one atomic batch =
head increment + journal row (`op='activity'`, `rev_before = rev_after = claim_rev`,
`owner_after` = current owner, `commit_head` = new head) + `node_events` inserts +
`latest_activity = GREATEST(existing, max batch source_time)` over the event nodes AND **every
ancestor** (recursive walk, non-hidden only) + `pg_notify` + COMMIT. Activity affects ONLY
source time: it does NOT affect Full/Compact wire stages (rendered only in Aggregate), and the
Aggregate stage renders the SUBTREE MAX — so an activity change moves N **and all ancestors**.
Without a subtree proof (there is none — the journal carries no node ids, A2.3) activity
entries must DEFER (REFRESH). This is the "matching family" rule: source-time changes apply to
the event nodes' ancestor family within the same forest, non-hidden only.

**NOT journaled anywhere today:** visibility (hidden flips — the V5 trigger does NOT journal),
grants, structural changes beyond the node ops above, clock/expiry, root hints. Such changes do
NOT advance head (writers journal+head atomically), so no forward interval exists for them;
the clock projection tick (never skip-routed) bounds their staleness. They are ALWAYS a safe
re-read — never a skip basis.

**Cross-ancestor caveat (do not assume child-conversation immutability):** a journal entry's
`conversationId` is the conversation of the CHANGED node — which may be ANY node in the tree,
not only a root. Its effects can move ancestor data (latest_activity subtree max,
descendantCount, boundary/overscan). Relevance decisions MUST check cross-ancestor data (C's
dependency closure); the dependency never claims node/ancestor scope — every such decision
stays REFRESH until M3-ingest journals scope.

### A2.3 Routing consumer contract (C owns the static route; journalRange ONLY)

C owns the server-side static refresh route and consumes ONLY
`ForestReadStore.journalRange(forestId, afterHead, throughHead): Option[List[JournalEntry]]`
(default `None` = unknown) — the RAW validated rows. There is NO integrated classification
layer: the `JournalEffect`/`ClassifiedJournalEntry`/`JournalProof`/`JournalRoutingAdapter`
shapes from `m2-C-invalidation-1212/ROUTING.md` §5 remain a SCRATCH PROPOSAL ONLY (kept in
`target/verification/m2-A-invalidation-1212/mirror/core/JournalDependency.scala` for reference;
NOT integrated). Consumer rules (conservative by construction):

- `Some(rows)` = positive exact-contiguity proof for the requested interval (one row per head,
  ordered, forest-scoped, within the committed head); `None` = unknown ⇒ safe re-read. NEVER
  optimistic; no fuzzy/partial coverage.
- USAGE: call `journalRange` ONCE per head change (shared — no per-socket journal queries) with
  the caller's retention floor as `afterHead`; the 256 bound means a floor older than 256 heads
  yields `None` ⇒ covers/REFRESH fallback (conservative by design).
- Op semantics for relevance decisions come from A2.2 (ACTUAL op strings): claim/release are
  skippable ONLY outside the authorized full retained root set (never a filtered membership
  change); `activity` is source-time-only with an ancestor `GREATEST` walk — DEFER (REFRESH)
  without a subtree proof; ANY unknown op string / unknown writer ⇒ REFRESH. Visibility
  (hidden/grants), structure beyond the node ops, time and root-hint changes are NOT journaled
  ⇒ they never advance head ⇒ ALWAYS a safe re-read (the clock tick bounds their staleness).
- Cross-ancestor caveat (A2.2): relevance MUST check cross-ancestor data — a journal entry's
  conversation may be ANY node, not only a root.
- `journalRange` is INTERNAL dependency API: never serialized to the wire, never authorizes a
  read by itself. No journal+head atomicity change; no new schema (the existing V3 unique
  index is the proof's access path). Existing `covers` is untouched.

## A3. TRANSACTIONAL ROUTING STAMP — conservative invalidation

### A3.1 Why a complete journalRange ALONE cannot prove a skip

`journalRange` (A2) proves WHICH journal rows exist in a head suffix. It does NOT prove that
view-affecting state OUTSIDE the journal is unchanged. An unjournaled membership grant, a
conversation hide, a node/topology edit, a grave, or a claim drift that coincides with an
activity-head advance leaves a server-side skip silently stale: the head moved (activity), the
journal suffix is complete and contiguous, yet an invisible change altered what the window must
show. The stamp below closes that hole AT THE STORAGE BOUNDARY, conservatively.

### A3.2 Agreed API surface (core `Reads.scala`)

- `final case class RoutingStamp(viewEpoch: Long, claimWrites: Long)`.
- `WindowPage.routingStamp: Option[RoutingStamp] = None` — TRAILING field with a default, read in
  the SAME consistent snapshot as `head`/`nodes`. NEVER sent on the wire: the wire layer encodes
  its OWN explicitly-enumerated frame type (`M2ServerFrame.Ready`), so a trailing core field is
  structurally excluded from serialization.
- `ForestReadStore.routingSample(forestId): (Long, Long, Option[RoutingStamp])` — default
  `(head(forestId), journalCoverage(forestId), None)`. `None` = UNKNOWN ⇒ a consumer must NEVER
  skip on an unknown stamp (fail-safe refresh). `journalRange` is UNCHANGED.

### A3.3 PostgreSQL implementation (V6 migration; single consistent snapshot)

- `PgStore.routingSample` override: ONE statement on ONE connection returns head, coverage
  (`MAX(seq)` or 0, riding `idx_journal_forest`) and the stamp — the watcher's single-snapshot
  sample. A missing stamp row ⇒ `None` stamp ⇒ never skip.
- `PgStore.window` reads the stamp via `routingStampInSnapshot(conn)` INSIDE the existing
  `inRepeatableRead` block — the SAME connection / snapshot as `head` and the page; missing row
  ⇒ `None`.
- Migration `V6__routing_stamp.sql` (ADDITIVE; registered after V5 in `Migrations.Versions`) creates:
  - ONE tiny singleton row `routing_stamp(id=1, view_epoch BIGINT >= 0, claim_writes BIGINT >= 0)` —
    a plain transactional COUNTER, deliberately NOT the journal `seq` (seq is a per-row identity,
    not a state epoch); both columns CHECK-ed non-negative.
  - ONE per-transaction dirty QUEUE `routing_stamp_queue(txid PRIMARY KEY, view_dirty, claim_count)`.
    Bump triggers only STAGE here (a row PRIVATE to the transaction — unique `txid_current()` key,
    so no cross-transaction contention and NO singleton lock mid-transaction). View-dirty is a
    statement-level flag; claim is a ROW-level counter; both coalesce into ONE queue row per tx.
  - A `DEFERRABLE INITIALLY DEFERRED` AFTER-INSERT CONSTRAINT TRIGGER on the queue that FLUSHES at
    PRECOMMIT: it DELETEs the queue row `RETURNING` the accumulated deltas and bumps the singleton
    ONCE. The singleton lock is therefore taken ONLY at commit — after every user-table lock and
    before any commit — so no lock inversion is possible (see A3.6). Rollback is atomic (the stage
    and the bump both vanish). The queue holds ZERO committed rows.

### A3.4 Stage triggers (AFTER STATEMENT ⇒ once per statement, bulk-safe; NEVER a bulk row trigger)

`viewEpoch` is staged for every view-affecting change the journal alone cannot prove:
- `membership_grants`, `workspaces`, `nodes`, `node_graves`: INSERT / UPDATE / DELETE / TRUNCATE.
- `conversations`: INSERT / DELETE / TRUNCATE + UPDATE OF every NON-CLAIM column
  (`conversation_id, forest_id, workspace_id, status, archived, hidden`).
- `node_flat`: INSERT / DELETE / TRUNCATE + UPDATE OF every column EXCEPT `latest_activity`.
- `journal`: DELETE / UPDATE / TRUNCATE (a PRUNE invalidates any stale proof; appends are proven
  by `journalRange` and deliberately do NOT stage).

`claimWrites` is staged by a SEPARATE `AFTER UPDATE OF owner_id, claim_rev` ROW trigger on
`conversations` — the only row-level trigger here (claims are per-conversation user actions, never
a bulk/activity path) — counting the REAL number of affected rows.

EXCLUDED from `viewEpoch` (so the 1M-scale activity hot path NEVER touches these counters):
`node_events` inserts, `node_flat latest_activity`-only updates, journal appends, and
conversations not touched by an activity batch. Activity head-advance is therefore skippable when
the entries are irrelevant AND the stamp is otherwise unchanged. NO data re-scan of grants/forest:
each stage is a single-row queue upsert; the flush is a single-row singleton bump.

### A3.5 Skip protocol (consumer rules; conservative by construction)

A skip requires ALL of:
1. `journalRange(afterHead, head)` proves the suffix (A2) AND every entry is irrelevant;
2. `viewEpoch` UNCHANGED over the proven suffix (no unjournaled view-affecting drift);
3. `claimWrites` delta == the EXACT journaled claim+release count over the proven suffix;
4. all retained filters / auth constraints unchanged.
Otherwise REFRESH. An unknown (`None`) stamp ⇒ NEVER skip.

Protocol assumption ENFORCED by the delta check: each authorized journaled claim/release writer
updates EXACTLY ONE row. A writer that updates a different number of rows makes the delta != the
journaled count ⇒ the consumer treats it as NO-SKIP (fail-safe). HAZARD: if a future legitimate
MULTI-ROW claim writer is added, the protocol accounting must be updated to match, or every such
claim will (conservatively) force a refresh.

TRUST ASSUMPTIONS (documented boundary, NOT a proof): only TRUSTED claim/release journal writers
are assumed to update exactly one correct row per journaled claim/release. This stamp is NOT a
proof against a FORGED journal row, nor against DIRECT alteration of the internal `routing_stamp`
/ `routing_stamp_queue` counters (e.g. raw SQL UPDATE on the singleton or queue). Those are
trusted-internal tables; the stamp raises the bar for UNJOURNALED application-level drift; it does
NOT defend against an actor who can already run arbitrary DDL/DML on the internal counters.

### A3.6 Lock-safety, contention and deadlock analysis

WHY NOT bump the singleton directly in a trigger: an AFTER-statement trigger that UPDATEd
`routing_stamp(1)` would take the singleton row lock at an arbitrary point, and later statements in
the SAME transaction would then hold the singleton while acquiring other locks. That order inverts
between concurrent writers — e.g. `addNode` (DELETE `node_graves` → INSERT `nodes` → `node_flat`
projection write) takes the stamp BEFORE the `node_flat` rows, while a V5 visibility flip locks the
`node_flat` region BEFORE the stamp, and a claim updates conversations BEFORE the forest head —
a direct inversion ⇒ deadlock. The queue + deferred flush REMOVES the stamp from the
mid-transaction lock picture: the singleton lock is acquired ONLY at the precommit flush, strictly
after every user-table lock has been taken WITHIN the transaction, so the stamp can never invert
with a user lock taken earlier in the SAME transaction. This is NOT a claim of overall
deadlock-freedom: user-table lock ordering remains M1's responsibility (advisory → conversations →
grants → forest head), and concurrent transactions that invert THOSE locks can still deadlock
exactly as before — the stamp simply adds no new mid-transaction lock participant.

The queue row is PRIVATE to each transaction (unique `txid` key), so two transactions never
contend on the queue; the only shared lock is the singleton, taken at commit. The singleton is a
GLOBAL conservative invalidation: it OVER-invalidates across forests (safe; a lower skip rate only
in multi-forest deployments — single-forest deployments are unaffected). It does NOT contend with
the activity hot path (events / latest_activity-only / journal appends never stage). Counter
overflow is NOT claimed impossible: a BIGINT add that overflows raises PostgreSQL "bigint out of
range", failing the precommit flush and aborting the commit (fail closed) rather than wrapping.
UNSUPPORTED MODE: the flush constraint trigger is INITIALLY DEFERRED; production code MUST NOT
issue `SET CONSTRAINTS` (an IMMEDIATE setting would fire the flush per row mid-transaction and
reintroduce the inversion). No production path sets it.

### A3.7 Safer equivalent (reported option, not taken)

A per-forest stamp row (`routing_stamp(forest_id, ...)`) would partition the singleton contention
per forest and stop cross-forest over-invalidation. It was NOT taken: the grant specifies a GLOBAL
conservative invalidation, the global singleton is strictly safer (over-invalidation is fail-safe)
simpler, and this deployment is single-forest (`main`). Revisit only if multi-forest skip rate
matters or singleton contention is ever measured.

### A3.8 MemoryStore rationale (default `None`)

`MemoryStore` keeps the trait default `routingSample = (head, coverage, None)`. It has NO separate
transactional stamp authority: modelling conservative invalidation would mean hooking EVERY
mutation path (grants, hidden flips, node/topology, graves, node_flat, journal pruning) — a large,
error-prone surface — and the in-memory interpreter is single-threaded (no real concurrency drift
to detect). Over-claiming a partial stamp would be UNSAFE (a consumer could skip on a stamp that
missed a mutation class). `None` = honest unknown ⇒ never skip ⇒ always safe.

### A3.9 `awaitJournalChange` return-semantics fix

The watcher loop previously set `done = true` on BOTH "coverage advanced" and "deadline elapsed"
and returned `done` — so a TIMEOUT with NO advancement returned `true`, contradicting the trait
contract ("true if the coverage condition was met, false on timeout"). Fixed: `advanced` is set
ONLY when `coverageOn(...) > atLeastSeq`; the loop returns `advanced` (timeout ⇒ `false`). Bounds
and the no-swallowed-failures contract are unchanged (InterruptedException ⇒ false; query/coverage
failures propagate). Semantic negative pinned in `PgStoreWatcherSameConnSpec`
("SEMANTIC NEGATIVE: deadline exit returns FALSE when coverage never advanced"). The server
watcher loop discards the Boolean and re-samples regardless, so the fix is behaviour-safe for the
server; real integration still needs a build slot.

### A3.10 Tests

- `PgRoutingStampSpec` (12): V6 artifacts (singleton + queue tables, non-negative CHECKs, all nine
  triggers incl. the deferred flush CONSTRAINT trigger) + idempotent re-apply; viewEpoch bumps on
  unjournaled hidden/grant(`'Read'`)/topology/prune with node_events never bumping; claimWrites
  counts journaled claim/release and claims never bump viewEpoch; MULTI-ROW unjournaled claim
  writes counted per affected row; activity-ingest exclusion (latest_activity-only + events) with a
  structural control; bulk visibility update staging ONCE per transaction; rollback leaving stamp
  AND queue unchanged with a committed control; the bump DEFERRED to commit (singleton unchanged
  mid-tx ON THE STAGING CONNECTION, queue staged); missing singleton ⇒ `None` read + writes FAIL
  CLOSED with a re-insert control and a prior-value restore in `finally`; page stamp ==
  routingSample stamp (quiescent, after claim, after unjournaled hide); ZERO residual queue rows
  after commits; a bounded concurrent-writer smoke check (3 writers commit; the stamp advances by
  exactly 3). Every negative carries a VISIBLE CONTROL.
- `PgStoreWatcherSameConnSpec`: deadline test converted to the semantic negative (timeout ⇒ false).
- `PgReadsSpec`: the exact migration-version pin extended to include `V6__routing_stamp`.
- The authoritative synthetic test adapter for the stamp is owned separately; these specs are the
  storage boundary contract, not the adapter.

### A3.11 Integration

The stamp surface spans core `Reads.scala`, `PgStore.scala`, `Migrations.scala`,
`V6__routing_stamp.sql`, the specs, and this doc. The focused stamp specs use small fixtures and
run under the DEFAULT PostgreSQL lifecycle (not the scale profile); the SCALE profile remains
reserved for million-scale load verification.

### A3.12 ATOMIC routing update (`routingUpdate`) — the bracket successor (post-quick2 latency fix)

**Motivating evidence (quick2, 143227Z — relayed by the coordinator).** Both holds completed with
gaps 0, but subscription p95 was 707/646 ms and badge 1341/1440 ms: only 182/3940 and 408/4083
routing decisions skipped, 307/319 watcher proof attempts chased 613 heads EACH, and ~950 s of
aggregate permit wait accrued per hold. The structural waste is source-verified: the refresh route
BRACKETS a `journalRange` proof between two SEPARATE `routingSample` calls — THREE fresh physical
connections whose snapshots MAY DISAGREE under write churn. Whether that bracket CAUSED the quick2
skip-rate collapse is a HYPOTHESIS — the cause was NOT measured. There is NO general pool (that
remains REJECTED); the fix makes the routing input ATOMIC.

**Agreed API (core `Reads.scala`).**
- `final case class RoutingUpdate(head: Long, coverage: Long, stamp: Option[RoutingStamp],
  proof: Option[List[JournalEntry]])` — top-level; NEVER serialized to the wire (the wire frame is
  a separate explicitly-enumerated type).
- `ForestReadStore.routingUpdate(forestId, previousHead, suffixHeads): Option[RoutingUpdate]`
  (trait default `None` = unsupported; C retains the bracket fallback for stores that do not
  override). `MemoryStore` keeps the default — no transactional stamp authority, same rationale as
  A3.8. `routingSample` / `journalRange` / `window` are UNCHANGED.

**PostgreSQL implementation (`PgStore.routingUpdate`).** ONE connection, ONE read-only consistent
statement — NO second snapshot, NO bracket:
- A `meta` CTE captures the committed `head` (forest watermark), `coverage` (`MAX(seq)` or 0,
  riding `idx_journal_forest`), and the transactional `RoutingStamp` (missing singleton ⇒ `None`),
  plus `forest_known` to distinguish an unknown forest.
- A `suffix` CTE reads the journal rows of EXACTLY `(max(0, head - suffixHeads), head]` — committed
  only, ordered by `commit_head`, forest-scoped; the unique `(forest_id, commit_head)` index makes
  it a bounded index scan (≤ `suffixHeads` rows, and `suffixHeads ≤ JournalRangeProof.MaxRange`).
  It is gated IN SQL on an advancing head (`head > previousHead`): a non-advancing head returns NO
  suffix rows at all (the metadata row is unaffected; the LEFT JOIN shape is preserved).
- The two are combined with a `LEFT JOIN ... ON true` so the head/coverage/stamp METADATA is
  preserved EVEN IF the suffix is EMPTY (the all-NULL suffix row is gated on `commit_head`).
- `JournalRangeProof.prove` is the single source of truth for exactness and runs INSIDE the
  connection (single snapshot): `proof` is `Some(rows)` ONLY on an authoritative COMPLETE proof over
  the exact interval. The JVM advance gate (`head > previousHead`) is defence in depth on top of
  the SQL gate.

**Fail-closed contract (never confer trust).**
- Outer `None` — UNSUPPORTED or INVALID INPUT ONLY: `suffixHeads` outside
  `1..JournalRangeProof.MaxRange`, negative `previousHead`, unknown forest, near-overflow head (the
  SAME bound `JournalRangeProof` applies). Input bounds are validated BEFORE any connection opens.
- Missing stamp — the ATOMIC metadata is PRESERVED: `Some(RoutingUpdate(head, coverage, None,
  None))`; `stamp`/`proof` `None` together mean NEVER skip.
- `proof = None` — no advance / unprovable suffix (gap / prune / legacy-NULL / duplicate / foreign /
  malformed; a stray row AHEAD of the committed head is excluded by `commit_head <= head`) — safe
  re-read; NEVER a fuzzy/partial coverage claim, NEVER a skip on a `None` proof.

**Relationship to the skip protocol (A3.5).** `routingUpdate` is the ATOMIC input for the SAME
conservative skip decision: the proven suffix + `viewEpoch` unchanged + `claimWrites` delta == the
exact journaled claim/release count + unchanged retained filters/auth constraints. It replaces the
three-connection bracket with ONE atomic snapshot; it does NOT change the skip RULES, the lock order,
or any existing API, and it requires NO trigger or migration change (the stamp remains the V6
singleton — `routingUpdate` only reads it atomically).

### A3.13 COMBINED COVERAGE — `windowWithCoverage` + `WindowCoverage` (design agreed with C)

**API (core `Reads.scala`).**
- `final case class WindowCoverage(forestId: ForestId, afterHead: Long, throughHead: Long,
  covered: Boolean)` — a typed, same-snapshot verdict over `(afterHead, throughHead]`.
- `WindowPage.coverageProof: Option[WindowCoverage] = None` — TRAILING field, INTERNAL ONLY, NEVER
  serialized (the same structural-exclusion rationale as `routingStamp`).
- `ForestReadStore.windowWithCoverage(actor, forestId, request, afterHead): WindowPage` — default
  delegates to `window` (verdict stays `None` = unknown). Existing `window` and non-overriding
  stores are UNCHANGED (field `None`).

**PG implementation (`PgStore.windowWithCoverage`).** ONE implementation: the page is built by the
SAME private `windowInSnapshot` as `window()` (same validation, authorization, keyset, budgets —
the page is byte-identical), and the covers count runs INSIDE the IDENTICAL repeatable-read
transaction (same connection, same snapshot) via the shared private `coversInSnapshot` (public
`covers()` semantics unchanged) — no separate connection, no cache. Typed verdict: negative
`afterHead` or a REGRESSED interval (`afterHead > page.head`) is an explicit `false` (never a
fabricated empty/regressed proof); the equal case is trivially covered (same semantics as
`covers`); otherwise the EXACT forward `count(*)` over `(afterHead, page.head]` on
`journal.commit_head`, bounded to the committed head of that SAME snapshot (unique
`(forest_id, commit_head)` index). NO gate/policy/schema relaxation.

**C contract.** The singleflight key INCLUDES `lastThrough` (passed as `afterHead`); the caller
CANNOT know `page.head` before the read, so equal/regressed classification happens AFTER the
read and BEFORE the verdict is used — the typed verdict already reports it (equal => trivially
covered; regressed => explicit `false`). A `None`/unknown verdict falls back to a separate
`covers` call. Skip rules, authorization and budgets are untouched.

### A3.14 PRIVATE routing-watch handle (`RoutingWatch` / `openRoutingWatch`) — sampler-connection churn removal

**Motivating evidence (quick3 both-120s holds — relayed, NO causal inference).** Subscription
p95 80ms on both holds, skips ~98%, but six host SEND→claim/release/legacy p95 failures remain
(276–288ms vs the 250ms budget); send→command-result 65–120ms; matching remote-patch receipt
190–288ms. Source-verified churn: PgStore opens a FRESH connection for every watcher wait AND
again for every standalone `routingUpdate`. This section removes ONLY that per-call churn — no
pool, no cache, no wire/memory change, and NO speculative performance claim.

**API (core `Reads.scala`).** `trait RoutingWatch extends AutoCloseable` with
`routingUpdate(previousHead, suffixHeads)`, `awaitJournalChange(atLeastSeq, timeoutMillis)` and
`close()`. `ForestReadStore.openRoutingWatch(forestId): RoutingWatch` DEFAULTS to a fresh
lightweight FORWARDING wrapper over THIS exact store+forest's virtual routingUpdate /
awaitJournalChange (unsupported `None` stays `None`; test overrides stay in effect; `close` is a
no-op). Used ONLY by the server-side ONE sampler fiber for its runtime lifetime. No wire/memory
changes (the default is inherited; nothing is serialized).

**PG implementation (`PgStore.openRoutingWatch` → `RoutingWatchHandle`).** A FRESH, lazy,
serialized, forest-bound PRIVATE handle with AT MOST ONE owned autoCommit READ COMMITTED LISTEN
connection across update/wait calls — opened via the existing `openWatchConn` TEST SEAM, LISTEN
registered ONCE per connection BEFORE any sampled statement, a FRESH SNAPSHOT PER STATEMENT
(unchanged heads, stamp-only bumps and pruning all seen fresh; NO hold transaction across
waits). NO sharing to commands/other sessions/other handles/app pools; NO stored stamps or
decision cache; all hints advisory (coverage is the authority). The atomic routing SQL is
FACTORED ONCE (`routingUpdateOn`) and ridden IDENTICALLY by the standalone `routingUpdate` and
the handle — no new query on advancing or idle heads. Wait loop (review-pinned): STRICT
absolute MONOTONIC (nanoTime) deadline with SATURATING ms→ns conversion; remaining time
RECOMPUTED AFTER EVERY coverage SELECT; STRICTLY POSITIVE slice 1..25ms; the NATIVE pgjdbc
connection drains via `getNotifications(slice)` (hints DISCARDED null-safe; driver errors
PROPAGATE) then IMMEDIATELY rechecks coverage — NO redundant SELECT 1, NO sleep there;
non-native connections sleep the slice; the wall-clock handoff to the existing coverage query
caps the remaining at 5s (no overflow). BOUND STRUCTURE (honest; no response-time guarantee):
the overall wait is bounded by the strict monotonic budget; each statement (coverage SELECT,
LISTEN, atomic routing) carries its own 1..5s query timeout; the driver/connection has its own
limits (not set here). SOFT POLLING BOUND: the native path is paced by the per-iteration
coverage SELECT + drain; the non-native path by the 1..25ms slice.

**Failure/close contract.** Fail-closed input gates run BEFORE any open (standalone semantics
unchanged: unsupported `None` stays `None`; invalid inputs open NOTHING). A failure invalidates
the handle (`owned := null` — no separate poison flag) and closes the owned connection EXACTLY
ONCE (including partial acquisition); a FAILED close is RECORDED STICKY and attached as
suppressed to the ORIGINAL (self-suppression guarded; unchecked exceptions included) — the
ORIGINAL still propagates; NO invisible retry; while ownership is uncertain the handle NEVER
reopens — later operations REPORT the failure (no spin). An interrupted atomic read NEVER
returns `None` (that would route consumers to the legacy bracket): it invalidates, restores the
flag, and throws a nonfatal SQLException with the cause; an interrupted WAIT keeps `false` +
flag (not a connection failure — the connection stays owned). `close()` is terminal,
synchronized and idempotent: afterwards operations fail closed (`None`/`false`) and NEVER
reconnect.

**Compatibility.** Standalone `routingUpdate`/`awaitJournalChange` APIs and all previously
passing behavior are preserved; the trait default keeps non-overriding stores (MemoryStore, test
overrides) working via forwarding. Tests: REAL-PG handle regressions in `PgRoutingStampSpec`
(equivalence, advance + stamp-only at the same head with `previousHead == advanced.head`,
bounded timeout, gap + exact seq+payload+head restore control, terminal idempotent close in
`finally`, and a TEST-LOCAL named PgStore subclass instrumenting the protected `openWatchConn`
proving REAL one-connection behavior across committed changes with `isClosed` verified) and
FAKE-driver handle regressions in `PgStoreWatcherSameConnSpec` (one owned connection across
repeated updates + MULTIPLE waits with setup/isolation/LISTEN-order/timeout assertions and
`openWatchConn` instrumented; DISTINCT reopen connections with independent close tracking;
failure propagation + invalidation + reopen on the NEXT call ONLY; LISTEN partial-acquisition
close; failed first open acquires nothing; sticky close-failure reporting; invalid inputs open
nothing; interrupted wait keeps false + flag and reuses the connection; failed update;
race-safe terminal close via FutureTask + bounded checked latches).

### A3.15 OPT-IN SERVER LIVE-WINDOW LANES (`createForServer`) — per-call connection churn on live reads

**Motivating evidence (full unchanged scale run 2026-12-23T18:08:18Z — relayed, NO causal inference).
** Both 600s holds completed; rc1 75/79. Claims visible263/274 and legacy263/273 >250, release
250/225. Physical windows 2040/2045 mean 56.2/65.0ms; average permit wait 11.2/13.8ms; 5/26 visible
claims >250 with matching host patch receipts 259–274ms. This section removes ONLY the repeated
connection initialization in the REAL live/forced `windowWithCoverage` reads — no general pool, no
watcher change, no auth/coverage/plan/limits/default-connections change, and NO acceleration or
latency claim. C works disjoint on the consumers.

**API (`PgStore.createForServer`, pg-internal).** `PgStore.createForServer(url, user, password,
liveWindowLanes: Int): PgStore` — validates `liveWindowLanes` in 1..16 (`IllegalArgumentException`
otherwise) and migrates EXACTLY as `create` (`ensureSchema`), then allocates a FIXED set of that many
private lanes dedicated EXCLUSIVELY to `windowWithCoverage`. Existing `create` and callers,
`MemoryStore`, the M2 signature and standalone behaviour are UNCHANGED. The caller owns the
lifecycle: bootstrap constructs via this factory with `dbConcurrency`; shutdown calls
`IO.blocking(store.close())` (drains the lanes). This is NOT a general connection pool and NOT the
rejected read-lease pool (m2-A-readpool-1051): lanes are package-private, a JDBC handle is NEVER
returned or transferred, there is no shared queue/waiter, NO new threads, and nothing is exposed
beyond `postgres`.

**PG implementation (`PgStore` + private `LiveWindowLanes`/`LiveWindowLane` helpers).** EACH lane owns
AT MOST ONE lazy connection for its lifetime, initialised EXACTLY ONCE: JDBC `setReadOnly(true)`
BEFORE the transaction (the lane is read-only BY USE: SELECT-only page SQL), THEN `autoCommit=false`,
THEN `REPEATABLE READ` pinned once (on a FRESH connection with no active transaction this cannot
trigger an implicit commit / unintentional transaction), opened via the protected
`openLiveWindowConn` TEST SEAM with DEDICATED per-connection pgjdbc `Properties`:
`prepareThreshold=0` (no generic plan/parameter carryover on the lane) AND `options=-c
statement_timeout=10000` (a SERVER-SIDE per-statement liveness bound of 10 seconds -- NOT a
response-time target nor a hard wall-clock promise; the pinned pgjdbc 42.7.7 has NO `queryTimeout`
PGProperty), and NO global props. ADMISSION (a
short dedicated monitor) serializes LANE SELECTION only: from a rolling index it examines up to
`count` lanes and NONBLOCKING `tryLock`s the FIRST healthy free lane, skipping busy / poisoned / closed
lanes; the body then executes EXACTLY ONCE OUTSIDE the monitor and the claim is released in a finally.
Saturation is declared ONLY when NO lane could be claimed: a visible `SQLException` (SQLSTATE 55000)
with NO retry and NO extra connection open (the lane budget is hard); the monitor is NEVER held during
SQL / driver work or any blocking wait. The request is validated BEFORE the
lease. The read is SEMANTICALLY UNCHANGED: the lane route and the standalone route share the EXACT
SAME `windowInSnapshot` + factored `coverageVerdict` (=> `coversInSnapshot`); each successful call
ends a FRESH transaction with `commit` AFTER page+coverage (never held over waits), no validity query,
no stale-result caching, no autocommit reset, with the `commit` living in the SINGLE lane-use wrapper
after the body succeeds. There is NO `ThreadLocal` and NO change to the shared query helpers: the
statement bound is the per-connection pgjdbc `options=-c statement_timeout=10000` property above. An `InterruptedException`
is translated at the PgStore boundary (after restoring the interrupt flag) into a `SQLException`,
mirroring the watcher (the M2 blocking-pool run catches `NonFatal`, NOT `InterruptedException`).

**Failure/close contract.** Any acquisition/configure/body/commit fault invalidates the lane and
closes the owned connection EXACTLY ONCE (rollback first if appropriate), PRESERVES the original
throwable (restoring the interrupt flag for `InterruptedException`), attaches secondary cleanup errors
as SUPPRESSED (self-suppression guarded), and sticks POISON only when the close is UNCERTAIN. No
immediate retry; a safely-closed lane may be reopened by a LATER independent operation, a poisoned
lane refuses to reopen (reports, no spin). Reentrant/same-thread overlap is rejected under the admission
BEFORE any open, WITHOUT invalidating the shared connection. A reentrant `shutdown` (the calling thread already HOLDS a lane) is REJECTED under the admission guard
BEFORE marking terminal -- it must NOT drain its own active read. Terminal shutdown (`close`) marks
terminal UNDER the admission guard (no new claim can start) BEFORE draining; the idempotent finalizer
then drains EVERY lane under its OWN exclusive lock via a SEPARATE synchronization (never the
admission monitor), using a blocking acquire so a held read is waited for, never stranded. EVERY lane
is drained even if one fails; the FIRST cleanup error is SURFACED with the secondary errors suppressed;
an uncertain close sticks poison and the owned handle is nulled so the lane is NEVER re-closed; there
is NO gratuitous idle rollback (the transaction already ended and PostgreSQL rolls back on close).
Post-shutdown reads are rejected immediately. NO busy waits, NO OS hooks; the owned lane executes ONLY
internal page SQL (no external callback work).

**Compatibility.** The default `create` store keeps every route on fresh connections (`liveWindows =
None`); `window`, `routingSample`, `journalRange`, `covers`, `routingUpdate`, the watcher, commands,
history and receipts are UNCHANGED; the exact counters are preserved. Tests: `PgLiveWindowSpec` —
FAKE-driver lane-machinery regressions (read-only/autoCommit/isolation init order + single reuse;
open/configure/body/commit/rollback/close/interrupt faults; original preservation + suppressed
cleanup; sticky poison vs safe reopen; admission wrap SKIPPING a busy lane; genuine saturation WITHOUT
an extra open; reentrant rejection; idempotent terminal drain with a SURFACED close error;
deterministic held-read vs shutdown barrier; 1..16 validation + round-robin) and REAL `PgTestEnv`
regressions (REAL one-connection proof + read-only evidence + actual close; FULL-page lane==standalone
parity on a REAL forward/equal/regressed/negative interval and deep/filter/fold/aggregate/scope;
multi-actor + security grant denied->granted->revoked + hide parity; same-head stamp stability +
unjournaled-hide sensitivity; a real journal GAP with an EXACT captured-row restore control;
cross-forest isolation on the SAME reused lane; validate-before-lease; per-call commit with no held
transaction), plus a small PREDECLARED NON-ACCEPTANCE paired diagnostic (16 interleaved
standalone-vs-lane samples with actual per-route `System.nanoTime` medians/worst reported, single-lane
dedicated opens EXACTLY 1, all compares EXACT, NO timing threshold or acceleration claim).

---

## 1. New core types (`core/src/main/scala/darkforest/core/`)

New files: `Reads.scala` (domain + request/response + `ForestReadStore` trait + error types),
`ReadPolicy.scala` (shared ordering/validation/predicate/cursor/plan-hash rules),
`WindowEngine.scala` (the one shared bounded window implementation),
`SyntheticForest.scala` (M2 synthetic fixture), `Projection.scala` (keyed patch diff/apply).

### 1.1 Tree domain

```scala
final case class NodeId(value: String)

enum NodeKind:
  case Root          // top-level conversation node; 1:1 with a conversations row
  case Run           // child node; belongs to its nearest Root ancestor's conversation

final case class TreeNode(
  id: NodeId,
  forestId: ForestId,
  workspaceId: WorkspaceId,
  conversationId: ConversationId,  // owning conversation (== own id's conversation for Root)
  kind: NodeKind,
  parentId: Option[NodeId],        // None iff kind == Root
  status: ConversationStatus,      // Root: mirrored live from the conversations row
  archived: Boolean,               // Root: mirrored live from the conversations row
  hidden: Boolean,
  birth: Long,                     // source-time ordering key (roots: newest first)
  severity: Long,                  // branch severity ordering key (children: higher first)
)
```

**Root truth rule:** for a Root node, `status`, `archived` and the claim
(`owner`/`claim_rev`) are ALWAYS read live from the `conversations` row (PG: join; memory:
reference). `nodes` storage carries only static shape (ids, parent, workspace, kind, hidden,
birth, severity). A Root whose conversation row is `hidden` is invisible with its whole subtree.
M1 claim semantics are untouched: claim changes are immediately visible to M2 reads and never
advance via telemetry.

### 1.2 Window request (plan §4: bounded, stable-ID, bidirectional)

```scala
enum WindowDirection: case Before, After
enum WindowLayout:    case Indented, Compact
enum WindowDetail:    case Aggregate, Compact, Full     // semantic-zoom levels (advisory payload selector)
enum ReadPredicate:   case Failed, Unclaimed, Growing, Settled, Archived

final case class WindowRequest(
  anchor: Option[NodeId],          // None => window starts at the newest root (deterministic)
  anchorOffset: Int = 0,           // relative row offset from the anchor (pixel-offset analogue)
  direction: WindowDirection = WindowDirection.After,  // primary expansion side under budget pressure
  before: Int = 0,                 // row budget before the anchor (rows in DFS order)
  after: Int = 0,                  // row budget after the anchor
  minDepth: Int = 0,               // depth range of eligible rows (Root depth = 0)
  maxDepth: Option[Int] = None,    // None = unbounded
  layout: WindowLayout = WindowLayout.Indented,
  detail: WindowDetail = WindowDetail.Full,
  workspaceScope: Option[WorkspaceId] = None,   // None = all workspaces the actor can read
  predicates: Set[ReadPredicate] = Set.empty,   // AND-combined; empty = all visible nodes
  folds: Set[NodeId] = Set.empty,  // per-view folds: a folded node stays visible, its subtree is hidden
  maxRows: Int = 100,              // hard cap, validated 1..500
)
```

Semantics (shared by both interpreters via the core `WindowEngine`):

- **Order.** Roots: `birth DESC, node_id ASC` (newest Canvas conversation first). Children of a
  parent: `severity DESC, birth ASC, node_id ASC` (branch severity, then birth, then ID). Ties
  always break on `node_id`, so the order is total and deterministic.
- **Rows.** A node is a row iff: visible (see authorization), depth within
  `[minDepth, maxDepth]`, passes every predicate (AND), and is not hidden by a fold of an
  ancestor. With no predicates, every visible node in range is a row.
- **Predicate examples.** `Set(Failed, Unclaimed)` = "failed and unclaimed" (the plan's
  `needsOwner` expansion): Root rows with `status == Failed` and conversation `Unowned`.
  A matching child of a non-matching parent is still a row; its ancestors are reported as
  `ancestorIds` context, never as extra rows.
- **Folds.** Per-view (caller state, re-sent per request). A folded node hides its subtree;
  the folded node itself remains a row. Folds never change authorization.
- **Authorization.** The actor needs a `Read` grant in the node's workspace (M1 `Membership`).
  Nodes in foreign/hidden workspaces, hidden nodes and nodes under a hidden root are invisible
  **before** counting, severity, ordering or edge computation — no hidden node/ancestor data
  (ids, counts, edges, labels, revisions) ever appears in a response.
- **Anchor.** The window is a contiguous slice of the DFS row order around the anchor
  (`anchorOffset` shifts it). `before`/`after` budgets apply on both sides; if the total exceeds
  `maxRows`, the non-`direction` side shrinks first (deterministic).
- **Removed anchors.** If the anchor id is missing/invisible/filtered out, the response carries
  `anchorHit = false` and `anchorNeighbor` = the deterministic nearest visible row in DFS order
  (preceding row preferred, then following). Callers compensate the retained camera offset or
  announce the fallback.
- **Plan.** `planHash` is a stable FNV-1a hash of the scope (forest, workspace scope, predicates,
  folds, depth range, layout, detail). It is revalidated on use by history cursors and patch
  bases; a mismatch raises `CursorScopeMismatch` / `StalePlanError` (server maps to reset).

### 1.3 Window response

```scala
final case class WindowNode(
  id: NodeId,
  depth: Int,
  parentId: Option[NodeId],
  kind: NodeKind,
  status: ConversationStatus,
  archived: Boolean,
  birth: Long,
  severity: Long,
  owner: Ownership,        // Root: live claim owner; Run: Unowned
  claimRev: Long,          // Root: live claim_rev; Run: 0 (telemetry never advances it)
  ancestorIds: List[NodeId], // visible ancestors OUTSIDE the row set, nearest first (context)
  edgeClipped: Boolean,    // true iff the node has a parent that lies outside the window
  descendantCount: Int,    // aggregate: visible descendant rows under current folds (zoom bands)
  latestActivity: Long,    // aggregate: max source time over the node's subtree events
)

final case class WindowPage(
  forestId: ForestId,
  planHash: String,
  nodes: List[WindowNode],       // deterministic DFS order, no duplicates, no blank seams
  anchorHit: Boolean,
  anchorNeighbor: Option[NodeId],// nearest visible neighbor when the anchor is gone
  hasMoreBefore: Boolean,
  hasMoreAfter: Boolean,
  head: Long,                    // committed head watermark captured in the SAME snapshot
)
```

`head` is the M1 `forest_head` counter (number of committed ownership/topology changes) —
**not** a sequence number: PG journal `BIGSERIAL` seq is never used as a watermark. The window
read and the head read happen in one short REPEATABLE READ transaction (PG) / one lock hold
(memory), so `nodes` and `head` are consistent.

### 1.4 Independent authorized Resolve

```scala
enum ResolveResult:
  case Unavailable   // missing, hidden or unauthorized — never identifies the owner
  case Resolved(conversationId: ConversationId, claimRev: Long, owner: Ownership,
                status: ConversationStatus)
```

`resolve` maps ANY node (session, run, root) to its **nearest owning conversation** and the
pinned claim revision observed at resolve time. A Run resolves to its nearest Root ancestor's
conversation; there is no implicit claim on a nested conversation. Unauthorized/hidden =>
`Unavailable` with no revision leak.

### 1.5 Bounded paged History with scoped stable cursor

> **AMENDED (A0.1):** pages are NEWEST-FIRST `(source_time, seq) DESC`; the cursor is a ≤512-char
> scoped string carrying both key values (grammar `scopeTag|sourceTime|seq`).

```scala
final case class HistoryCursor(value: String)   // opaque; scope-bound, revalidated on use
final case class HistoryPage(
  events: List[HistoryEvent],   // M1 HistoryEvent, ordered by seq ASC
  nextCursor: Option[HistoryCursor],
  hasMore: Boolean,
  head: Long,                   // same-snapshot watermark
)
```

`readHistory(actor, forestId, nodeId, cursor: Option[HistoryCursor], limit: Int)`:

- Authorizes independently of any visible window (plan §3): the node must be visible to the
  actor and its owning conversation readable. Denial => `HistoryPage(Nil, None, false, head)`.
- `limit` validated `1..500` (`ReadRequestError` outside).
- Cursor is a keyset on `(node_id, seq)`: the next page seeks strictly after the cursor seq.
  The cursor string embeds the scope (`forestId|nodeId|limit|planHash-independent request scope`)
  and is **revalidated on use**: a cursor from a different node/forest/limit raises
  `CursorScopeMismatch` (server: treat as stale base, resnapshot). A DB cursor never lives for
  the lifetime of a socket; cursors are plain values.

### 1.6 Journal coverage / latest / wake contract (plan §4 "close the snapshot race")

```scala
def journalCoverage(forestId: ForestId): Long
// Highest committed journal seq for the forest (0 when empty). Tells a projection whether the
// journal still COVERS its last-seen seq. NOT a watermark: head remains the watermark.

def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry]
// Journal rows with seq > afterSeq, in seq order, bounded by limit (validated 1..5000).

def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean
// Blocks until journalCoverage(forestId) > atLeastSeq or timeout. PG: LISTEN
// 'darkforest_journal' wake-up + bounded polling fallback; memory: condition notify.
// Contract: the wake is a HINT only — the reader must re-read coverage/head in a fresh
// consistent snapshot before trusting anything. Never use a sequence as a watermark.
```

Journal `op` values: M1 `claim` / `release` (unchanged); M2 adds `node-upsert` /
`node-remove` / `severity` written by the topology hooks (§3). Every M2 topology mutation
advances `head` and appends exactly one journal row in the SAME transaction (head row locked
first, so journal seq order follows head order — same rule as M1 claims).

### 1.7 The read store trait (additive to M1 `ForestStore`)

```scala
trait ForestReadStore extends ForestStore:
  def window(actor: ActorId, forestId: ForestId, request: WindowRequest): WindowPage
  def resolve(actor: ActorId, forestId: ForestId, nodeId: NodeId): ResolveResult
  def readHistory(actor: ActorId, forestId: ForestId, nodeId: NodeId,
                  cursor: Option[HistoryCursor], limit: Int): HistoryPage
  def journalCoverage(forestId: ForestId): Long
  def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry]
  def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean
  def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean  // AMENDED (A0.1)
```

Implementations: `darkforest.memory.MemoryStore` (now also a `ForestReadStore`) and
`darkforest.postgres.PgStore` (now also a `ForestReadStore`). Both are synchronous/blocking;
the server calls them on its blocking executor. `PgStore.window`/`readHistory` run one short
REPEATABLE READ transaction each (head + projection together), then close.

**Error types** (server maps to protocol resets, never partial data):

```scala
class ReadRequestError(message: String)          // invalid budget/limit/depth
class CursorScopeMismatch(cursor: HistoryCursor) // cursor scope revalidation failed
class StalePlanError(planHash: String)           // patch base plan no longer valid
```

### 1.8 Topology hooks (synthetic-fixture / harness support, M2-scoped)

Additive, synchronous, journaled + head-advanced atomically (M3 ingest replaces these with the
real reducer path; they exist so harnesses and demos can drive the window):

```scala
def addNode(node: TreeNode, events: List[HistoryEvent] = Nil): Unit
// Inserts one node (and its readable node events). Journals op=node-upsert, head +1.

def removeNode(nodeId: NodeId): Int
// Removes the node AND its subtree; returns the number of removed nodes.
// Journals op=node-remove, head +1.

def updateSeverity(nodeId: NodeId, severity: Long): Unit
// Branch-severity reorder of one node; journals op=severity, head +1.
// Throws ReadRequestError for a missing node or a Root node (roots order by birth, not severity).
```

### 1.9 Keyed projection patch (core `Projection.scala`)

```scala
enum PatchOp:
  case Upsert(entry: WindowNode)
  case Remove(id: NodeId)
  case Move(id: NodeId, beforeId: Option[NodeId]) // reposition directly after beforeId (None = front)

final case class KeyedPatch(planHash: String, baseHead: Long, ops: List[PatchOp])

object Projection:
  def apply(base: List[WindowNode], patch: KeyedPatch, basePlanHash: String)
      : Either[StalePlanError, List[WindowNode]]
  def diff(before: WindowPage, after: WindowPage): Option[KeyedPatch]  // keyed by NodeId; None when plans differ
```

`apply` validates `patch.planHash == base plan's planHash` (else `StalePlanError`) and produces
the new keyed row list. The laws prove: for any observed change, `apply(oldWindow, diff(old,
fresh)) == fresh` (**patch equivalence**), and adjacent windows agree on overlap.

---

## 2. Fixture shapes and order (harness-owned synthetic inserts)

`darkforest.core.SyntheticForest` defines the M2 fixture on top of the M1 seed (M1 seed values
are byte-identical; the M2 fixture only ADDS conversations/workspaces/nodes/events). Actors and
grants are the M1 ones: ana/ben workers (Read+Claim+Plant), rae reader (Read) in `oak`; nobody
has `maple` membership.

Extra conversations (added by the fixture, inserted by `Seed.seed` and MemoryStore defaults):

| conversation | workspace | status | archived | hidden | claimRev |
|---|---|---|---|---|---|
| `conv-oak-secret` | oak | Growing | false | **true** | 0 |
| `conv-oak-old` | oak | Settled | **true** | false | 0 |

Nodes (`nodes` table / memory map), forest `main`. Root order is `birth DESC, id ASC`; child
order is `severity DESC, birth ASC, id ASC`:

```
n-oak-secret   Root conv-oak-secret  birth=300 hidden=TRUE        -> invisible (hidden conv+node)
n-oak-b        Root conv-oak-other   birth=200                    -> row 1 (newest visible root)
  n-oak-b-1    Run  parent=n-oak-b   birth=210 severity=0         -> row 2
n-oak-a        Root conv-oak-target  birth=100 (Failed, free@7)   -> row 3
  n-oak-a-2    Run  parent=n-oak-a   birth=115 severity=9         -> row 4 (severity 9 first)
  n-oak-a-1    Run  parent=n-oak-a   birth=110 severity=5         -> row 5
    n-oak-a-1-1 Run parent=n-oak-a-1 birth=120 severity=1         -> row 6
n-oak-old      Root conv-oak-old     birth=50  archived=TRUE      -> row 7
n-maple-1      Root conv-maple-1     birth=250                    -> invisible (no maple grant)
```

So for ana/ben/rae with no predicates, the full DFS order is exactly
`[n-oak-b, n-oak-b-1, n-oak-a, n-oak-a-2, n-oak-a-1, n-oak-a-1-1, n-oak-old]`.
`Set(Failed, Unclaimed)` yields exactly `[n-oak-a]` (the only Failed+Unowned visible root).
`Set(Archived)` yields `[n-oak-old]`. Folding `n-oak-a` yields
`[n-oak-b, n-oak-b-1, n-oak-a, n-oak-old]`.

Node events (readable history, `node_events` table / memory map):

| node | seq (per node) | sourceTime | kind | data |
|---|---|---|---|---|
| n-oak-a | 1..3 | 1000/2000/3000 | observer | planted / run r1 / failed r1 |
| n-oak-b | 1..2 | 4000/4100 | observer | planted / run b1 |
| n-oak-b-1 | 1 | 4200 | observer | tool call |

Scale fixtures for performance tests are generated deterministically by the test harness
(`PgReadsScaleSpec`, `MemoryReadsScaleSpec`): R roots x C children per root with pseudo-random
but reproducible birth/severity — never committed as data files.

### Harness SQL examples (synthetic inserts/updates, isolated lifecycle only)

The `Seed` object and the store hooks are the supported writers; raw SQL below is the exact
shape the harness/e2e workers may use against the isolated loopback fixture (same columns,
same order) for journal/EXPLAIN observations:

```sql
-- insert a new root (newest-first ordering)
INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
                   status, archived, hidden, birth, severity)
VALUES ('n-oak-new', 'main', 'oak', 'conv-oak-other', 'Root', NULL,
        'Growing', FALSE, FALSE, 500, 0);

-- severity reorder of a branch
UPDATE nodes SET severity = 12 WHERE node_id = 'n-oak-a-1';

-- readable history for a run node
INSERT INTO node_events (node_id, source_time, kind, data)
VALUES ('n-oak-b-1', 4300, 'observer', '{"event":"tool","tool":"grep"}');

-- journal coverage / latest (NOT a watermark: head stays the watermark)
SELECT max(seq) FROM journal WHERE forest_id = 'main';
SELECT seq, conversation_id, op, rev_before, rev_after FROM journal
WHERE forest_id = 'main' ORDER BY seq DESC LIMIT 10;

-- measured plan for the root keyset seek (capture with ANALYZE, BUFFERS on the scale fixture)
EXPLAIN (ANALYZE, BUFFERS)
SELECT node_id FROM nodes
WHERE forest_id = 'main' AND kind = 'Root'
  AND (birth, node_id) < ($anchorBirth, $anchorId)   -- keyset predicate, see PgStore
ORDER BY birth DESC, node_id ASC
LIMIT 50;
```

The production seek in `PgStore` uses the equivalent form
`birth < ? OR (birth = ? AND node_id > ?)` for forward keyset pages (row-comparison form is
kept in docs for readability; both plans use `idx_nodes_roots`).

> **SUPERSEDED (A0.3):** the production window read no longer queries `nodes` per row — it is a
> bounded ROW-VALUE keyset seek on the V3 `node_flat` projection (`idx_node_flat_window`); the
> OR-expanded form above is not used (it degrades to sort-over-scan). See A0.3/A0.4 for the
> exact SQL and the bulk-seed harness contract.

---

## 3. Storage (V2 migration, additive + idempotent)

> **AMENDED (A0.2):** the read algebra runs on the **V3** projection (`node_flat` +
> `journal.commit_head` + the index set below); `schema_migrations` gains `V2__reads` AND
> `V3__projection_and_commit_head`. The V2 `nodes`/`node_events` tables remain the source of
> truth the projection is built from.

`postgres/src/main/resources/migrations/V2__reads.sql` (applied after V1 by the existing
versioned runner; `IF NOT EXISTS` everywhere, safe to re-run):

- `nodes` — M2 tree shape only (no claim columns; claims stay in `conversations`).
- Indexes:
  - `idx_nodes_roots ON nodes (forest_id, workspace_id, birth DESC, node_id) WHERE kind='Root'`
    — scoped newest-root index and keyset seek;
  - `idx_nodes_roots_forest ON nodes (forest_id, birth DESC, node_id) WHERE kind='Root'` —
    unscoped forest enumeration served entirely by index order (no sort, no seq scan);
  - `idx_nodes_children ON nodes (forest_id, parent_id, severity DESC, birth, node_id)` —
    ordered child seek;
  - `idx_nodes_conversation ON nodes (forest_id, conversation_id)` — resolve mapping;
  - `idx_node_events_node ON node_events (node_id, seq)` — paged history keyset.
- `node_events` — readable per-node history (seq BIGSERIAL, source_time, kind, data).
- `schema_migrations` gains exactly one row `V2__reads`.

Measured `EXPLAIN (ANALYZE, BUFFERS)` evidence on the scale fixture lives in the
`postgres` module test output (`PgReadsScaleSpec`) and is summarized in the review card §5.

---

## 4. Integration notes for server / wire / browser / e2e

- The server owns the blocking executor; every method here is synchronous.
- `WindowPage.head` + `JournalEntry` seq are independent axes: `head` = watermark, journal seq =
  coverage. Reconnect flow: capture `head`, page windows, tail `journalSince` up to coverage,
  re-check `head`; if the journal no longer covers the cursor, reset (resnapshot).
- Wire DTO mapping is the wire worker's contract; this module has NO wire dependency and all
  ids/values are plain strings/longs/enums.
- Browser retains anchors by `NodeId`; on `anchorHit=false` use `anchorNeighbor` for the
  deterministic fallback and announce the change (plan §4.5).
- Denials: `Unavailable` / `ResolveResult.Unavailable` / empty `HistoryPage` never carry an
  owner, revision or existence detail.

## 5. Review card (boundary: ForestRead)

- **Success:** authorized window slice with stable IDs, deterministic order, clipped edges,
  context ancestors, aggregates; resolve pins the nearest conversation revision; paged history
  with scoped cursors; head consistent with the projection snapshot.
- **Refusal:** foreign workspace / hidden node / missing Read grant => invisible (no id, count,
  edge or revision leak); stale cursor => `CursorScopeMismatch`; invalid budgets =>
  `ReadRequestError`; missing anchor => `anchorHit=false` + deterministic neighbor, never an
  error.
- **Surprising sequence:** claim between window read and patch apply — `baseHead` mismatch forces
  `StalePlanError`/reset; fold of an anchor's parent hides the anchor, neighbor fallback fires;
  severity reorder moves retained rows across the window boundary (diff emits Move).
- **Writers:** only the M1 claim path (`submit`), the M3 ingest (future) and the §1.8 topology
  hooks mutate state; all journal+head together, head locked first.
- **Adapter facts trusted:** workspace grants (M1 membership), conversation lifecycle/hidden
  flags, node births/severities from the fixture/ingest. The read algebra re-derives nothing
  from the client.
- **Promise checks:** shared `WindowEngine` + `ReadPolicy` in core (one ordering/predicate
  implementation); memory and PG both conform to the same laws (`laws/ReadConformance*`)
  against hand-authored expected IDs; patch equivalence proved per change class; EXPLAIN
  evidence in `PgReadsScaleSpec` output.
- **Known limits (honest):** (1) span/rank caching is per-store and keyed by
  (planHash, head) — a deep anchor far from both window edges still costs an O(rank) walk on a
  cold cache (bounded, index-backed per level); *(AMENDED A0.6.3: superseded for PostgreSQL —
  anchored windows are bounded ROW-VALUE keyset seeks on `node_flat`; this now describes only
  the memory engine's in-process span mapping);* (2) predicate filtering is applied after the
  indexed candidate fetch, so a highly selective predicate on a huge forest scans candidate rows
  within scope — a maintained per-view index is the documented follow-up, never a silent
  narrowing; (3) `detail` selects payload richness in the shared engine but zoom thresholds are
  server/browser policy; (4) time-driven staleness (rolling time filters, stale badges, waits)
  is a server/projection concern per plan §4 — the store carries no clock; the head/journal
  contract above is what a timer-driven projection re-reads without a database write.

## 6. Measured evidence (M2 run, 2026-12-23, shared 2-CPU machine)

> **SUPERSEDED (A0.5/A0.6.4):** the window timings and the 5000 ms budget below describe the
> pre-projection JDBC path and are void. The amendment's re-measured evidence (warm p95 26–31 ms
> vs the coordinator's 500 ms gate; memory 33/33, postgres 37/37, laws 41/41 with 6x30 read-law
> runs and 0 discards) is in A0.5.

Exact commands: §7. Counts: **memory 28/28, postgres 29/29, laws 41/41** (M1 claim laws still
pass unchanged: 4 properties x30, seed 20250101; new M2 read laws: 6 properties x20 per store,
seed 20250102, 0 discards; M1 core/wire/server/browser scopes were NOT run by this executor —
see the coordination note below).

Scale fixture (harness-owned synthetic inserts, `PgReadsScaleSpec`): 200 roots x 8 runs + a
40-deep branch + a 300-wide root + 5 failed roots (~2,150 nodes), one transaction, removed again
in `afterAll`. Measured `EXPLAIN (ANALYZE, BUFFERS)` plans:

```
child-seek:        Index Only Scan using idx_nodes_children on nodes n   (no Seq Scan)
root-enumeration:  Index Only Scan using idx_nodes_roots_forest on nodes n  rows=200 (no sort)
root-keyset-seek:  Limit -> Index Only Scan using idx_nodes_roots_forest  rows=50
```

Window timings (warm, generous budgets for a shared machine): deep-anchor (depth 40,
before/after 5): **1260–1343 ms, 11 rows**; wide-root (300 children, before/after 10): **21
rows**; sparse predicate (Failed+Unclaimed over 200 roots): **1061–1115 ms, 5 rows**; warm-window
p50/max under the 5000 ms budget (printed by the spec). Memory scale reference (300 roots x 6
runs + depth-60 branch + 200-wide root) passes the same bounded-window invariants.

**Coordination note (not a weakening):** `coreJVM/test` and `coreJS/test` could not be run by
this executor because `core/src/test/scala/screen/m2/M2ScreenSpec.scala:279` (screen worker's
file, out of M2-A scope) calls `ForestLayout.rowWorldY(9.0)` with a `Double` against an `Int`
parameter and blocks test compilation. `coreJVM/compile` and `coreJS/compile` are green, and the
M1 core test (`DecisionSpec`) exercises only unchanged M1 sources. The screen worker or
cordinator should re-run the core test scopes after that file is fixed.

## 7. Exact build/test commands (M2, affected scopes only)

```
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH=$JAVA_HOME/bin:$HOME/.nvm/versions/node/v24.22.3/bin:$HOME/.sdkman/candidates/sbt/current/bin:$PATH
export SBT_OPTS='-Xmx1536m -XX:ActiveProcessorCount=2'
tools/engine/pg-lifecycle.sh start        # isolated loopback fixture; EXIT-trap stop
flock -w 600 "$PWD/project/build.properties" sbt \
  "coreJVM/test" "memory/test" "postgres/test" "laws/test"
tools/engine/pg-lifecycle.sh stop
```