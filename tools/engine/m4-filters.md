# DarkForest M4-I1 — forest-wide authenticated search & filters (worker I1, STATIC)

> **STATUS (HISTORICAL slot note — M4-I1, preserved as authored):** STATIC ONLY — authored,
> NOT executed. No build/sbt/test/check script, no services, no containers ran in this slot;
> every test below is WRITTEN, not run (the I2 section further down records the EXECUTED
> correction rounds; for later verification consult `docs/milestones/m4.md` — NO acceptance
> is implied by this card). Synthetic fixtures only; no real data, credentials, services or
> deployments touched. Owned paths:
> `core/.../ReadPolicy.scala`, `core/.../WindowEngine.scala`, NEW `core/.../ViewFilter.scala`,
> NEW `core/src/test/.../ViewFilterSpec.scala`, `memory/.../MemoryStore.scala` (WINDOW FILTER
> methods only), `postgres/.../PgStore.scala` (WINDOW FILTER methods only), NEW
> `memory/src/test/.../MemoryViewFilterSpec.scala`, NEW `postgres/src/test/.../
> PgViewFilterSpec.scala`, this card. G history (rich history/enrichment triggers), C/D jobs,
> the pure client `M4Filters` State API and every frozen M1–M3 surface are PRESERVED
> untouched. `M4Filters.scala` itself is UNCHANGED (State API preserved; it stays the
> browser-local reference semantics).

---

## 1. The API (additive; fixed names)

Reads already carried the seam (M4-G2, `tools/engine/m4-history.md` §6 — frozen, reused):

```scala
final case class WindowRequest(...,
  view: Option[darkforest.screen.m4.M4Filters.State] = None,   // the caller's filter view
  nowSeconds: Option[Double] = None)                           // TRUSTED injected clock
```

- `view` is OPTIONAL and view-private: never a write or window precondition (rewrite plan
  §3), never a client clock source (the wire layer must not map a frame field onto
  `nowSeconds` — F contract §8.1).
- `nowSeconds`: the trusted injected "now" (Unix seconds) of ONE projection sweep — a fixed
  test clock when the caller is a harness, otherwise the reader's own fresh reading. Both
  stores resolve it ONCE per sweep and share it between the filter time predicate and the
  M4-G2 `info` enrichment (one clock per snapshot).
- NEW shared core source `darkforest.core.ViewFilter` (the dedicated filter source):
  `labelsOf`, `needleOf`, `haystack`, `matches`, `typeLabel`, `statusLabel`,
  `rootBirthSeconds`, `scopeKey`, plus `Labels`/`Facts`. Pure, cross-built, no clock reads
  of its own, no I/O.
- NEW `ReadPolicy.scopedPlanHash(forestId, request)`: the structural plan hash suffixed with
  `ViewFilter.scopeKey(view)` (EMPTY suffix when the view is absent/default — the frozen M2
  fast-path hash is byte-identical). Every plan-identity consumer on a request carrying a
  view uses it (engine `planHead`, memory cache key, PG page `planHash`).

## 2. Semantics (both interpreters identical; the SQL is a mirror, not a second opinion)

A row passes iff it passes EVERY active predicate (AND; empty view hides nothing):

- **SEARCH** — the needle is trimmed + lowercased ONCE; the haystack is CLOSED over the
  stable public labels: node id (covers the producer prefix), the canonical OWNING
  conversation, the registered workspace, the type label (`canvas` for a Root, `run` for a
  Run — the legacy `type(n)` vocabulary) and the lower-case status label
  (`ViewFilter.haystack`; the SQL mirror is five `ILIKE` terms over the same public columns
  with BOTH wildcards — infix `%needle%`). Assignment, summary, profiles, metadata paths,
  digests, transcripts and raw producer ids are UNREPRESENTABLE in the haystack — they can
  never be searched, counted, ordered, folded around or disclosed by a filter read (no
  private fields ride the full-scope read). Hidden rows stay hidden: search is an eligibility
  term, never a disclosure channel (no counts/order/parents leak either — the row simply is
  not in the authorized set). The pure client reference `darkforest.screen.m4.M4Filters`
  (browser-local fallback / UiState serialization boundary) deliberately keeps the LEGACY
  multi-field rule (id, conversation, assignment, state, badge, derived workspace) — that
  haystack is REFERENCE-ONLY: the full-scope server read (ViewFilter + PgStore +
  WindowEngine) is the closed public-label haystack above, and assignment/raw producer
  fields are never searched server-side.
- **WORKSPACE exclusion** — the TRUE registered workspace (`n.workspace_id`), never a
  derived label.
- **OUTCOME / ACTIVITY** — `ViewFilter.labelsOf`:
  1. an ingest record present: the `RunInfo` failure-marker precedence — `_failed` with
     `(t, clockKey) >=` `_turn` (missing `_turn` always loses; TIES go to `_failed`) forces
     outcome `failed` + activity `idle`; otherwise the winning `state` clock text (closed
     default `idle`) and the winning `activity` clock text (None ⇒ `unknown` at match time);
  2. NO ingest record: a Root mirrors its public lifecycle — `Failed` ⇒ `failed`,
     `Settled` ⇒ `finished` (the bijective half of `IngestProjection.statusForState`);
     `Growing` is ambiguous upstream and a Run carries no state, so both fall back to the
     closed `unknown` label.
  Exclusion sets hide a row iff its label is IN the set (unknown values allowed as entries —
  the frozen M4-B2 rule). `failedOnly` keeps ONLY `failed` outcomes — the marker rule is
  included, so a `_failed >= _turn` canvas is failed even when its state clock says otherwise.
- **UNCLAIMED-ONLY** — the OWNING conversation holds no live claim owner: the ROOT owner for
  every row (a run under a claimed conversation is NOT unclaimed — the legacy `isUnclaimed`
  parent-chain rule), never the Run itself.
- **TIME** — `Last(d)`/`Custom(from, to)` run over the OWNING canvas/root START: the Root
  node's birth (M2 BIGINT millis) converted to Unix SECONDS (`ViewFilter.rootBirthSeconds`),
  mirroring the legacy `matchesCanvasTime` owner-born rule. `Last(d)`: start within
  `[now − d, now]` — bounded ABOVE by the sweep clock too (M4-I2: a root born in the FUTURE
  of the injected clock is outside every rolling window); `Custom`: start within
  `[from, to]`. Both bounds are INCLUSIVE and exact — ties pinned (`start == now − d` and
  `start == now` pass; both stores and the SQL mirror pin the same closed bounds). The row's
  OWN birth never matters.
- **CONTEXT ANCESTORS (M4-I2: REAL ROWS, not `ancestorIds`-only)** — the wire record carries
  NO ancestor ids (`M2NodeRecord` never sends them), so ancestor context CANNOT ride
  `ancestorIds`: a filtered Aggregate would lose every child hit whose root does not itself
  match. Instead a node is a ROW of the filtered window iff it is structurally eligible
  (visible/granted/in-depth/not-folded) AND (it matches the view OR some node in its subtree
  matches): the engine computes that membership with one memoized bottom-up pass
  (`WindowEngine.hasHitDescendant`); PostgreSQL mirrors it with a set-based INDEX-RANGE
  subtree `EXISTS` over `node_flat.path` (§4). Rows so admitted drop out of
  `ancestorIds`/`edgeClipped` automatically (they ARE rows); `ancestorIds` keeps only the
  visible ancestors that are NOT rows. Aggregate detail displays ROOTS ONLY (far-zoom
  bands): the SAME membership rule applies to roots — a structurally eligible root is
  included as a row when the root itself matches OR a descendant matches (`hasHitDescendant`
  covers roots; a root with no matching subtree and no match of its own is filtered out).
- **FOLDS / DEPTH / budgets / keyset order** — unchanged eligibility concerns upstream of
  the filter: a folded subtree's rows never match; depth range and row budgets apply AFTER
  filter membership (a page is `maxRows` FILTERED rows — the filter never silently narrows a
  viewport: it widens the scan, it does not clip the result); DFS keyset order, anchors,
  `topRoot` and neighbor rules are untouched.

## 3. Cache, clock and scoping rules (no stale anything)

- An ACTIVE view read is NEVER served from, or written into, the memory store's shared
  span/eligibility cache (`readsCache`): the rolling time predicate depends on the sweep's
  `now`, and membership is view-private — a memo keyed by (plan, head) would pin a stale
  clock or leak one view's membership into another's. The unfiltered fast path keeps the
  unchanged cache behaviour.
- `ReadPolicy.scopedPlanHash` keeps every active view's plan identity distinct (sorted-set
  scope key; needle normalized the same way the matcher normalizes it). Grant loss and
  re-grant take effect on the UNCHANGED watermark: nothing caches auth.
- ONE trusted clock per sweep: engine `nowSeconds` (single resolution per engine) and the
  G enrichment share the same value; PostgreSQL resolves `now` once inside
  `windowInSnapshot` and passes it to `eligibility` (filter) AND `enrichWindowInfosPG` —
  page, stamp, head, filter and info all read in the SAME repeatable-read snapshot.

## 4. PostgreSQL implementation (parameterized, indexed, bounded)

`PgStore.viewFilterFragments` appends the AND-combined fragment to the SHARED `eligibility`
fragment, so every window statement (regular keyset both directions, offset rank windows,
aggregate root pages, start pages, counts) and `explainWindow` carry the identical filter:

- search: five `ILIKE ? ESCAPE '\'` terms over the public columns (node id, owning
  conversation, workspace, type CASE, lower-cased status; needle wildcards escaped; BOTH
  wildcards — infix `%needle%`, M4-I2: a missing trailing `%` silently turned infix search
  into a prefix search); workspace/outcome/activity exclusions as `ANY(?::text[])` parameter
  arrays; time bounds as double parameters (`Last(d)` bounded ABOVE by the sweep clock too —
  M4-I2 parity); unclaimed as a PK-indexed `NOT EXISTS` over the ROOT's conversation
  (`node_flat.root_id → nodes → conversations`; a missing row fails open to unclaimed exactly
  like memory's `claimOf`);
- context membership (M4-I2): a candidate row is an ancestor CONTEXT ROW iff some STRICT
  DESCENDANT is a hit — a set-based `EXISTS` over the descendant's INDEX RANGE
  (`d.path > n.path || '.' AND d.path < n.path || ':'` inside the
  `(forest_id, root_sort_key, root_id, path)` window index; the inner predicate is the FULL
  hit eligibility over `d`/`cd` with NO context term — hits are matches, never context, so
  the recursion terminates); one bounded, early-terminating index-range scan per candidate,
  never a per-row round trip and never a whole-forest load;
- outcome/activity derivation over the ACTUAL `ingest_nodes.record` encoding
  (`ProducerJson.encodeNode`: `{born, fields:{key:{clock,t,value:{kind,value}}}}` — inspected
  before deriving SQL): scalar `jsonb` `#>>` extractions through PK-indexed
  `(forest_id, node_id)` subqueries. The failure-marker comparison mirrors `ClockOrder`
  (I2-corrected form): `failed.t > turn.t OR (times equal AND failed clock key >= turn clock
  key)` — a STRICT `>` on time with a `>=` CODE-POINT clock-key tie (ties go to `_failed`;
  an equal-time turn with a LARGER clock key wins) — never `>=` on time alone, which
  short-circuits the OR and defeats the tie-break; clock keys compare via
  `convert_to(..., 'UTF8')` byte order — never the collation-dependent text `>`;
- the root start is `(-root_sort_key)::double precision / 1000.0` arithmetic
  (`root_sort_key = -root birth millis`, ProjectionOps) — no join;
- BIND DISCIPLINE: JDBC binds are positional — every expression builder calls its subquery
  defs in exactly the order the placeholders appear in its text, embedded at most once per
  predicate term.
- The `node_flat` keyset index remains the driving access; every fragment term is a bounded
  per-candidate-row filter (the established conversation-liveness-walk pattern), never a
  whole-forest load into the JVM or browser. EXPLAIN (ANALYZE, BUFFERS) evidence:
  `PgViewFilterSpec` asserts `idx_node_flat_window` (dense anchored), no `Seq Scan on
  node_flat`, `Buffers:` present, and `idx_node_flat_root` (aggregate) on the synthetic
  ~510-node `vf-scale` fixture; the sparse path (a rolling window matching nothing) follows
  the M2 scale-spec precedent — real statement shape + BUFFERS evidence, no structural
  claim at fixture scale.

## 5. Memory implementation

`MemoryStore.window` (WINDOW FILTER methods only): the engine is constructed with the
store-supplied `viewLabels` closure (staged ingest record ⇒ `ViewFilter.labelsOf`; absent
record ⇒ public-lifecycle fallback) and the sweep's injected `now`; eligibility gains the
`ViewFilter.matches` term inside `WindowEngine.eligible`, so spans/ranks/neighbors stay
consistent under the filter. G enrichment and `readRichHistory`/history paths are untouched.

## 6. Tests (WRITTEN — NOT run in this static slot; no ignored/skipped names)

- `core/.../ViewFilterSpec` (18 tests): label derivation matrix (no-record lifecycle mirror;
  marker >= turn incl. ties and missing turn; turn-beats-marker; idle default; the I2
  equal-time newer-turn pin); millis ⇒ seconds; the CLOSED haystack (public labels match;
  assignment/summary/digest needles refuse); workspace exclusion; outcome/activity AND
  composition incl. the frozen failedOnly interactions; root-owner unclaimed; Last/Custom
  boundary pins; scopeKey determinism (empty fast path, set-order/needle normalization, time
  kinds, toggles).
- `memory/.../MemoryViewFilterSpec` (16 tests): unchanged fast path (ids + plan hash);
  deep-run search with context ancestors + clipped edge; hidden non-disclosure by own id;
  RARE OFF-WINDOW hit (66th row found with after=10; plain window must not contain it);
  workspace exclusion; time over root starts; failed+unclaimed incl. a live claim removing
  the row; the ingest marker rule + activity exclusions + G info cross-check on the same
  rows; grant loss on the unchanged watermark (scoped re-auth, ben unaffected, re-grant
  restores, no poisoned cache); FRESH clock on the unchanged watermark; folds/anchor;
  aggregate roots; AND composition (61-row pin, one-predicate-fails-alone).
- `postgres/.../PgViewFilterSpec` (17 tests): the same hand-pinned matrix over real
  PostgreSQL (fresh `Seed.seed` baseline per test; willow fixture workspace; bulk ~510-node
  `vf-scale` dense fixture + `rebuildProjection` for the EXPLAIN evidence test).

All expected row sets are hand-authored from the fixture shape (never read back from the
implementation); every time case uses the injected frozen clock.

## 7. Integration points for other workers

- **Server (H/other)**: route `M2ClientFrame.Watch.view` (F wire, decoded) onto
  `WindowRequest.view` for server-wide authorized filter reads; `rich` stays gated on
  `readRichHistory`. Do NOT map any client field onto `nowSeconds`.
- **Browser (B)**: NO browser re-filtering — server-filtered pages arrive as ordinary
  `WindowPage`s whose rows ARE the filtered window: hits AND context ancestors as REAL
  ROWS (the wire record carries no ancestor ids; §2). The local `M4Filters` projection is
  only the RETAINED-WINDOW fallback (shapes without a server window), never a re-filter of
  server pages. No new frame. `planHash` differs from the unfiltered plan by the scoped
  suffix (by design).
- **Wire (F)**: frozen; the view wire shape (§8.2) is the exact serialization boundary of
  `M4Filters.State`.

## 8. Limitations / documented follow-ups (no blockers)

1. **No V10 migration was needed** — the filter derives from existing V8 `ingest_nodes`
   JSON + V3 `node_flat` columns; the coverage inventory (`verification/CoverageInventorySpec`)
   pins the M1 reply vocabulary, which this change does not touch.
2. Outcome/activity SQL re-evaluates the PK-indexed record subquery per predicate term per
   candidate row (correct, bounded, indexed). A materialized label column set (or a
   per-view predicate index — the documented m2-reads.md amendment §6 follow-up) is the
   FUTURE scale-out path for 100k/1M fixtures; the EXPLAIN evidence test is its gate.
   **No timing claim is made anywhere in this card for million-row M4 arbitrary-substring
   reads:** the EXPLAIN evidence is the synthetic ~510-node `vf-scale` fixture, and the
   dense/sparse assertions above are STRUCTURAL (index access paths + BUFFERS shape) at
   fixture scale only.
3. Leading-wildcard `ILIKE` cannot use a btree index: the search term is a bounded
   per-candidate-row filter under the index-driven keyset scan (the established pattern),
   not an index seek. A trigram/GIN index is a later opt-in.
4. SUPERSEDED (M4-N9): the EXPLAIN assertions and every test in §6 no longer await a build
   slot — they were EXECUTED under the granted slots (worker Q1, rounds `Q1-r1`..`Q1-r5`;
   final `Q1-r5` rc=0, all four suites green — see the I2 section below and
   `docs/milestones/m4.md`). The PG spec still requires the isolated lifecycle
   (`PgTestEnv`) via the slot helpers.

---

# M4-I2 corrections + execution (worker Q1, EXECUTED under grant 2026-12-24)

> **STATUS: EXECUTED — the M4 filter section is now GREEN on the granted build slots.
> Runs `Q1-r1`..`Q1-r5` via `tools/engine/m4-slot.sh` (helper-owned pre/post pin,
> tracking, pg-idle, flock, manifest, fresh-XML, rc+teardown; raw logs private).
> FINAL round `Q1-r5` (start 2026-12-24T02:36:08Z, end 02:36:50Z): sbt rc=0,
> aux_failed=0, postlude ok, PG fixture stopped (teardown_failed=0), build lock confirmed
> FREE after release. Fresh XML (sanitized summary in
> `target/verification/m4-Q1-r5/xml-summary.txt`): `core.ViewFilterSpec` tests=18
> errors=0 failures=0 skipped=0; `memory.MemoryViewFilterSpec` tests=16 errors=0
> failures=0 skipped=0; `postgres.PgViewFilterSpec` tests=17 errors=0 failures=0
> skipped=0; `postgres.PgRichHistorySpec` tests=9 errors=0 failures=0 skipped=0 —
> real PostgreSQL (`PgTestEnv` isolated lifecycle) + coreJVM + memory. Frozen M1–M3
> fast paths unchanged (absent/default view ⇒ byte-identical eligibility, plan hash and
> cache behaviour); no other paths touched; synthetic-only.**

## Corrections applied in this section (no weakening anywhere)

1. **`PgStore.failedWins` tie-break (the review's must-fix):** the SQL form was
   `f2 >= t2 OR (f3 = t3 AND key >=)` — the `>=`-on-time-only first clause short-circuits
   the OR and DEFEATS the tie-break (an equal-time turn with a LARGER clock key must win).
   Corrected to `f2 > t2 OR (f3 = t3 AND convert_to(fk,'UTF8') >= convert_to(tk,'UTF8'))`,
   mirroring `ClockOrder.beats` / RunInfo rule 2 (`failedWins = failed defined AND NOT
   beats(turn, failed)`; ties on both (t, key) go to `_failed`; clock keys compare by code
   point via UTF-8 byte order). The EQUAL-TIME NEWER-TURN pin was added to BOTH store specs
   (canvas(92): `_failed` (T+5, "vf-fail-c") vs `_turn` (T+5, "vf-turn-c") — the turn wins
   the clock-key tie ⇒ outcome `running`, excluded by `failedOnly`; the G enrichment fold
   cross-checks `state == "running"` on the same rows) and to core `ViewFilterSpec`
   (the `newerTurn` assertion).
2. **`outcomeExpr` positional-bind order:** the subquery defs were called (fw, st, hr) while
   the CASE text places their placeholders (fw, hr, st) — harmless only by coincidence
   (hr/st both bind the forest id). Defs are now called in EXACT text order; the
   positional-bind discipline is stated in the comment (JDBC binds are positional).
3. **Unclaimed resolves the ROOT owner for EVERY row (memory/PG parity):** the PG fragment
   checked the row's OWN conversation; §2 and the memory interpreter (`WindowEngine`
   `claimOf(root)`) resolve the ROOT owner — a run under a claimed conversation is NOT
   unclaimed (the legacy parent-chain rule). Corrected to a bounded PK-indexed
   `nodes root_id → conversations` lookup (a Root's own root_id is itself; a missing
   conversation row fails open to unclaimed exactly like memory's `claimOf`).
4. **Spec-fixture corrections surfaced by the live runs (each pinned by precedent, none
   weakened):**
   - core `ViewFilterSpec` "at-or-after the turn marker wins": the fixture's turn key
     `"e-t"` is code-point GREATER than the failed key `"e-f"` — it contradicted its own
     comment and the frozen semantics (the turn legitimately won ⇒ `running`). Fixed to a
     correctly ordered tie (`"e-b"`); the original keys are repurposed as the explicit
     equal-time newer-turn pin (item 1).
   - both store specs' claim assertion: a FRESH claim at seed rev 7 succeeds at rev 8
     (the `MemoryStoreSpec` fresh-claim precedent) — `Reply.Claimed(targetRev + 1)`.
   - `PgRichHistorySpec`: heartbeat-noise `flatMap` over single events ⇒ `map`; `pureNoise`
     String ⇒ `NodeId` (memory parity). `PgViewFilterSpec`: `byId(canvas(..))` ⇒
     `byId.get(canvas(..))` on the four enrichment cross-checks.
   - `PgStore.enrichWindowInfosPG` run-totals row mapper: one stray `)` — the file had
     NEVER compiled (PG was blocked on the wire module until the F-line fixes landed, so
     the syntax error was never exercised); the paren/brace/bracket balance now verifies 0
     across the whole file.

## Verification facts (slot-helper-owned; nothing checked manually)

- Round history: `Q1-r1` core fixture failure (item 4.1) — rc=1; `Q1-r2` memory claim-rev
  failure (item 4.2) — rc=1; `Q1-r3` PgStore syntax error (item 4.4, cascading E006s) —
  rc=1; `Q1-r4` PG spec compile errors (item 4.3) — rc=1; `Q1-r5` **rc=0, all four suites
  green**. Every round: pin/tracking/pg-idle verified pre- AND post- by the helper; lock
  confirmed free after release; failures preserved (no retries of the same slug).
- The EXPLAIN (ANALYZE, BUFFERS) evidence test PASSED on the synthetic ~510-node `vf-scale`
  fixture: `idx_node_flat_window` drives the dense anchored view window (no `Seq Scan on
  node_flat`), `idx_node_flat_root` drives the aggregate view page, `Buffers:` present on
  all three statements; the sparse rolling window follows the M2 scale-spec precedent
  (real statement shape + BUFFERS evidence, no structural claim at fixture scale).
- G-rich parity confirmed on real PG: `PgRichHistorySpec` 9/9 mirrors the corrected
  `MemoryRichHistorySpec` (joined-event ids are 64-hex digests — the G4-r11 correction —;
  exact public JSON on the joined outcome/coordination rows; cross-page diagnostic link;
  noise-free emitted window; seed fallback; denial parity; frozen-clock badges).
- §6 test counts corrected above (15⇒18, 13⇒16, 14⇒17) to the ACTUAL spec contents;
  no test name in any touched spec contains a forbidden word (grep-verified at authoring;
  skipped=0 in every fresh XML).
- **Scope of this section (M4-N8 clarification):** `Q1-r1`..`Q1-r5` are FILTER-SPEC slot
  rounds (`tools/engine/m4-slot.sh`), NOT a full gate run. The unfiltered `./verify laws`
  gate (V3-r1, 106 suites/1814 tests green incl. verification) and the full `./verify e2e`
  suite (W2-r1, 11/11 cases, 200/200 ids incl. legacy 24 + guarded 20) are recorded in
  `docs/milestones/m4.md` — consult there for later verification. **NO acceptance is
  implied** by this card or by the rounds above.