# DarkForest M4-G1 — RunInfo + RichHistory static projection contract (worker G, STATIC DRAFT)

> **STATUS: STATIC DRAFT ONLY — synthetic-only. NOT accepted. NO builds/tests executed in
> this slot (no sbt, no compile, no test run, no services, no containers). These files live
> in the ISOLATED draft tree `target/verification/m4-G-draft/` mirroring their future repo
> paths; promotion into the live `core/` tree happens ONLY in a later coordinator-granted
> slot (C holds the exclusive live-slot ownership). No source copies were made; no existing
> file was edited.**
>
> Owned (draft) paths:
> - `target/verification/m4-G-draft/core/src/main/scala/darkforest/core/RunInfo.scala`
> - `target/verification/m4-G-draft/core/src/main/scala/darkforest/core/ingest/RichHistory.scala`
> - `target/verification/m4-G-draft/core/src/test/scala/darkforest/core/M4RunInfoSpec.scala`
> - `target/verification/m4-G-draft/core/src/test/scala/darkforest/core/ingest/RichHistorySpec.scala`
> - `target/verification/m4-G-draft/tools/engine/m4-history.md` (this file; future live path
>   `tools/engine/m4-history.md`)
>
> Behavior sources read for semantics ONLY (synthetic data only): `darkforest/web/snapshot.py`,
> `darkforest/web/history.py`, `darkforest/web/settings.py` (STALE=60s, STALL=300s),
> `darkforest/events/tool_details.py`. Consumer for later stages: THIS worker (G) integrating
> both stores (PG + memory) — §5 is the integration spec.

---

## 1. Boundaries and guarantees (both files)

- **PURE, cross-built (JVM+JS), zero dependencies, NO JSON library in core.** All JSON is the
  existing hand-rolled deterministic writer (`IngestProjection.publicEventData`) plus the
  small closed-vocabulary splice in `RichHistory.extend`.
- **No clock reads.** `nowSeconds` is an explicit injected input; both projections are
  deterministic functions of their inputs (frozen-clock tests pin this).
- **No store access, no I/O, no effects.** Each call folds bounded inputs only.
- **Public surface only.** Raw producer event ids, transcripts, source evidence, call/target/
  related/conversation digests, paths, assignment/profile/metadata details and free text are
  UNREPRESENTABLE in the output types or the emitted JSON.
- **Additive.** Nothing existing is changed; `RunInfo` imports `darkforest.core.ingest` model
  types by name; `RichHistory` reuses `IngestProjection.publicEventData` / `wireKind` and the
  typed `Model` vocabulary. `RichHistory` carries a PRIVATE mirror of the closed failure-code
  wire table (no existing file edited; pinned by spec; a later integration may factor it out
  without behavior change).
- **Fails closed** with `RichHistory.RichHistoryError` (interpreter-bug class, closed message,
  no payloads) on: invalid bridge seq, non-positive/non-finite source time, or a page over
  `MaxInputRows` (1000).

## 2. `darkforest.core.RunInfo` — bounded public node summary row

```scala
final case class RunInfo(
    workspace: String,
    state: String,               // wire state string; defaults to "idle"
    activity: Option[String],    // wire activity string
    badge: String,               // "" | "stale" | "possibly hung" | "confirmed error"
    used: Option[Double],
    capacity: Option[Double],
    input: Option[Double],
    output: Option[Double],
    runSeconds: Option[Double],  // canvas nodes only (pre-aggregated); None otherwise
    waitUntil: Option[Double])   // pre-aggregated wait clock; None when no wait timing
```

These ten fields are the WHOLE public surface. Construction (all in `object RunInfo`):

```scala
final case class RunClockFacts(
    nowSeconds: Double,          // explicit shared "now" of one projection sweep
    waitUntil: Option[Double],   // pre-aggregated wait_clock fold (interpreter-computed)
    runSecondsTotal: Option[Double]) // pre-aggregated canvas run intervals

val StaleSeconds: Double = 60.0   // settings.STALE_SECONDS default
val HungSeconds: Double = 300.0   // settings.STALL_SECONDS default

def build(record: NodeRecord, facts: RunClockFacts): RunInfo
```

Rules (exact snapshot.py parity):

1. **Field reads** — workspace/state/activity from the winning field clocks; state defaults
   to `"idle"`; workspace falls back to the closed `RunInfo.DefaultWorkspace` (`""`) — the
   deterministic fallback for bare synthetic `NodeRecord`s (a record with NO field clocks
   projects to the default row and never throws).
2. **Failed-marker precedence** — a `FailedMarker` clock with `(t, clockKey) >=` the
   `TurnMarker` clock `(t, clockKey)` (comparison via `ClockOrder`; a missing `_turn` always
   loses; TIES go to `_failed`, mirroring Python `>=`) forces `state = "failed"` and
   `activity = Some("idle")`.
3. **Used/input rule** — when the `Used` and `Input` clocks share the IDENTICAL
   `(t, clockKey)` pair, `used` is dropped (`None`).
4. **Badge ladder** (precedence order):
   - `state == "failed"` → `"confirmed error"`;
   - else active (`running`/`waiting`) and `nowSeconds - last >= 60` → `"stale"`, where
     `last = max(born, state-clock t, contact t, waitUntil when active)`;
   - else `state == "running"`, activity NOT in `{idle, waiting, subagent wait}` and
     `nowSeconds - progress >= 300` (progress defaults to `born`) → `"possibly hung"`;
   - else `""`. **STALE WINS over possibly hung** (the legacy elif ladder).
5. `runSeconds` / `waitUntil` pass through `RunClockFacts` verbatim — this fold NEVER walks
   events; the per-call deadline fold (completions may precede starts on replay) and the
   canvas interval totals are the interpreter's set-based queries (§5).

## 3. `darkforest.core.ingest.RichHistory` — bounded public rich history

```scala
final case class HistoryEvent(          // public row (nested: RichHistory.HistoryEvent)
    eventSeq: String,                   // opaque positive decimal bridge seq — NEVER a raw id
    sourceTime: Double,                 // producer source seconds
    kind: String,                       // wire kind string (IngestProjection.wireKind)
    data: String)                       // bounded safe public JSON (fixed key order)

final case class SourceRow(eventSeq: String, event: IngestEvent) // interpreter input

object HistoryEventSeq:                 // digits, 1..18, no leading zeros ("0"/"01"/"+1" bad)
  def isValid(value: String): Boolean

val MaxPageRows: Int = 100              // legacy window LIMIT 100
val MaxInputRows: Int = 1000            // hard core bound incl. join material

def project(
    page: List[SourceRow],
    toolLabelOf: EventId => Option[String] = _ => None): List[HistoryEvent]
```

Projection semantics (exact history.py `history_rows` parity):

1. **Order** — output is newest first by `(source time DESC, producer event id DESC)`; the
   raw id is an INTERNAL tie-break only and never surfaces. Input page order is irrelevant
   (the fold normalizes).
2. **Never emitted** — `heartbeat`, `usage`, `diagnostic`, `tool diagnostic`, `wait timing`
   rows (join material / non-public kinds).
3. **Failure-reason join** — a `DiagnosticDetail` targets its `outcomeId`; rank =
   `(code not in {unknown, prompt_error}, reset_at present)`; STRICT replace, so an equal
   rank keeps the NEWER row (rows fold newest-first). Merged onto the failed-outcome row:
   `failure_code` (closed wire string), `failure_reason` (ONLY the code's exact closed text),
   `reset_at`.
4. **Wait-timeout join** — `WaitTiming.timeout_ms` keyed by its `related` digest joins onto
   the coordination row with that event id as `timeout_ms`.
5. **Tool-detail join** — `ToolDiagnostic` rows fold per tool event digest: first NON-unknown
   `tool_name` wins; a concrete `tool_reason` replaces an absent one or the generic
   exit-code reason; FIRST (newest) `exit_code` is kept. Merged onto the tool-error row.
6. **Public tool-label fallback** — activity rows with activity `tool`, and tool-error rows
   without a resolved name, take `toolLabelOf(eventId)` as `tool_label`; an existing public
   label is never overwritten.
7. **Safe extension** — joined keys are spliced into `IngestProjection.publicEventData`'s
   deterministic object string. Every spliced value comes ONLY from closed enum wire tables
   or validated numbers; no free text can enter.

## 4. Tests (written, NOT run — no build in this slot)

- `M4RunInfoSpec` (11 tests): frozen clocks `T0 = 1000.0`, `NOW = 1100.0`; bare-record
  default row; clock field reads; stale boundary (exactly 60s vs 59.9s); wait clock extending
  `last`; possibly-hung boundary (exactly 300s, 299.9s, activity vocabulary, born-default
  progress); stale-over-hung precedence; confirmed error; failed/turn marker ties, later
  clocks and missing turn; used/input same-clock drop; fact passthrough.
- `RichHistorySpec` (13 tests): bridge-seq shape accept/refuse; join-only kinds never emit;
  `(t DESC, id DESC)` normalization from arbitrary page order; reason ranking (specific
  beats generic reported later; equal-rank newer wins; reset_at tie-break); empty-state
  failed outcome; wait-timeout join (+digest non-disclosure); tool-detail join (unknown-name
  set-aside, reason replace, newest exit code); tool-label fallback matrix; private-text /
  raw-id / source / transcript non-disclosure; bounded valid merged JSON (no dangling commas);
  oversized-page refusal; closed failure-code wire mirror coverage.
- Characterization fixtures are FROZEN constants inside the spec files (no shared fixture
  file added; nothing outside owned paths). **Gate: no test name contains "ignored" or
  "skipped"** — verified over both spec files.

## 5. Integration spec for the later store/browser stages (assigned to worker G)

**PG (set-based, indexed — no per-row materialization):**

- `RunInfo` inputs: per node, one indexed row read of the node field clocks plus
  `wait_clock` as a GROUP-BY over `wait timing` rows `(node, t >= turn_t)` computing
  `MAX(per-call max(start_t + timeout_ms/1000, end_t))` IN SQL, and `canvas_run_times` as a
  window/aggregate over state transitions — both bounded by `(forest, node, t)` indexes;
  one explicit `now` per sweep. Never fetch the full event history for a badge.
- `RichHistory.project` input page: ONE set-based SQL statement — the legacy window
  (`kind NOT IN ('usage','heartbeat','tool diagnostic','wait timing') ORDER BY t DESC, id
  DESC LIMIT 100`) UNION ALL the targeted join material for the node's failed/turn anchor
  ids (diagnostics, tool diagnostics, wait timings, coordination) — with `node_events.seq`
  as `eventSeq` and the row order left to the fold. Join material stays bounded because it
  is anchored to the page's failed/turn/tool ids, not the whole forest.
- `eventSeq` MUST be the materialized `node_events.seq` BIGINT rendered as a decimal string
  (canonical `HistoryEventSeq` shape); the raw producer id never leaves the store.

**Memory interpreter:** same two entry points over the in-memory node/event maps, reusing
`Fixtures`-style bounded lookups; identical outputs are the conformance target (the pure
folds are already shared).

**Browser:** `RunInfo` is the card summary row (badge → existing stale/hung/error visual
vocabulary; `waitUntil`/`runSeconds` drive the live timers with the sweep's `nowSeconds`);
`RichHistory.HistoryEvent` rows render newest-first under the selected run, keyed by
`eventSeq` (stable, opaque), with `data` parsed as the bounded safe object.

**Remaining blockers / follow-ups (for the coordinator):**

1. Draft promotion needs a granted build slot (C owns the live slot); the two source files
   import only existing M3 ingest types — expected compile surface is small.
2. `RichHistory` duplicates the failure-code wire table privately until an integration may
   factor it out of `IngestProjection` (needs an additive edit to an existing file — NOT
   allowed in this slot).
3. The wire/browser codecs for `RunInfo`/`HistoryEvent` and the PG/memory interpreters are
   separate assignments (§5 is their contract).
---

# M4-G2 — store integration (worker G, STATIC: authored, NOT executed)

> **STATUS: STATIC ONLY — synthetic-only fixtures; NO build/sbt/test run in this slot.**
> The five G1 draft files were promoted VERBATIM to their live paths (drafts kept under
> `target/verification/m4-G-draft/`). Owned live paths now: `core/.../Reads.scala`
> (additive trailing fields + default delegate), `core/.../RunInfo.scala`,
> `core/.../ingest/RichHistory.scala`, `memory/.../MemoryStore.scala`,
> `postgres/.../PgStore.scala`, the two new core spec files, the two new store specs and
> this card. No existing behavior was altered: `readHistory`, the M2 window engine, plan
> hashes, caches and wire frames are untouched.

## 6. Exact additive API (field names FIXED)

```scala
// core/src/main/scala/darkforest/core/Reads.scala — TRAILING fields only:
final case class WindowRequest(..., maxRows: Int = 100,
    view: Option[darkforest.screen.m4.M4Filters.State] = None,   // enrichment trigger
    nowSeconds: Option[Double] = None)                           // TRUSTED injected clock

final case class WindowNode(..., latestActivity: Long,
    info: Option[RunInfo] = None)                                // filled row summary

trait ForestReadStore:
  def readRichHistory(actor: ActorId, forestId: ForestId, nodeId: NodeId,
      cursor: Option[HistoryCursor], limit: Int): HistoryPage =
    readHistory(actor, forestId, nodeId, cursor, limit)  // DEFAULT delegate: mocks survive
```

- `view` gating: enrichment runs ONLY when `view.isDefined` AND `detail != Aggregate`, on
  BOTH `window` and `windowWithCoverage`, in the SAME snapshot (PG: inside
  `windowInSnapshot`; memory: inside the same lock hold). **Filtering itself is NOT
  implemented** — the later task consumes `view` for forest-wide filter membership.
- `nowSeconds`: a trusted injected fixed clock when present (test harness); otherwise the
  reader takes a FRESH system reading at sweep start. NEVER client-supplied (the wire layer
  must not map a frame field onto it).
- Additive pure core helpers (same files, no new core files): `RunInfo.waitClock(events,
  turnFromSeconds)`, `RunInfo.runIntervalTotal(events, nowSeconds)` (cap
  `RunInfo.MaxRunIntervalEvents = 5000`, fail-closed `None`),
  `RichHistory.BridgeRow(seq, sourceTime, producerEventId)` and
  `RichHistory.toHistoryPage(...)` (shared HistoryPage mapping for both stores).

## 7. `readRichHistory` semantics (both stores, identical)

- **Authorization first, detection second, ONE snapshot**: the readHistory-identical
  checks (PG: `loadNodeRow` + `nodeVisibleChain` + `rootConversationReadable` +
  `managedStateOfPG == Live`; memory: forest + `historyHidden` + `visibleRoot`). An
  unauthorized caller can never probe ingest existence.
- **Ingest detection**: PG probes `node_events.ingest_event_id IS NOT NULL` (partial index);
  memory checks `ingestHistorySeqs` for the node. **No ingest state → the UNCHANGED plain
  `readHistory` page** (M1/M2 seeds, `addNode` fixtures) — in its own transaction (PG), or
  via the reentrant lock (memory). `readHistory` itself was NOT modified.
- **Rows**: the derived OPAQUE bridge `seq` (`node_events.seq` BIGSERIAL, positive decimal),
  `sourceTime` in MILLIS (`IngestProjection.millisOf`), wire `kind`, and the bounded safe
  public JSON from `RichHistory.project` (joined closed-vocabulary keys only; NO raw
  producer ids, digests, transcripts, sources, paths or free text).
- **Order + keyset**: newest first by `(source_time DESC, seq DESC)` on the BRIDGE rows
  (millis; seq is the deterministic tie-break). The cursor is the standard scoped
  `HistoryCursor` (forest|node|limit) carrying the LAST DELIVERED window row — a silent
  (join-only) delivered row still advances the strict keyset (no rescan loop) and the
  limit+1 lookahead row is NEVER skipped (no gaps). Pages are `limit + 1` lookahead;
  `limit` validated 1..500 (`ReadPolicy`).
- **Bounded joins**: candidate page rows come from the bridge window; join material is
  node-scoped (`kind IN diagnostic/tool diagnostic/wait timing/heartbeat/usage`), newest
  first, hard-capped at `RichHistory.MaxInputRows` (1000). NEVER a full-history scan.

## 8. Window enrichment query plans (PG, all inside the window snapshot)

1. `ingest_nodes` — ONE `node_id = ANY(?::text[])` set read for the page ids (PK
   `(forest_id, node_id)`). **Fast path**: a seed id with no ingest row is simply ABSENT
   from the result; no per-row V8 lookup ever runs for non-ingest ids.
2. `ingest_events` wait timing — ONE query for the ACTIVE page nodes only
   (`idx_ingest_events_node_time`, `kind='wait timing'`, `source_time >=` min turn start),
   folded per node by `RunInfo.waitClock` since each node's `_turn` marker/birth.
3. `ingest_events` state transitions — ONE query for the CANVAS page nodes only
   (`kind IN ('create','turn','outcome')`), folded by `RunInfo.runIntervalTotal`.
4. `conversations` — ONE `conversation_id = ANY(...)` read for the no-ingest rows' ACTUAL
   registered workspace.
No V10 migration is required (V8's `node_events.ingest_event_id` + partial index and the
V3 history keyset index already carry every access path); no `Migrations`/`PgReadsSpec`
change was needed.

## 9. No-ingest rows and M2Session accounting

- Nodes WITHOUT ingest state get the deterministic row: `workspace` = the node's ACTUAL
  registered workspace (TreeNode/conversations), `state = "idle"`, `badge = ""`, no
  activity/amounts/aggregates. Never a fabricated state; `info = None` stays "enrichment
  did not run" (aggregate/no-view) — never a default row.
- **M2Session**: `toWindowRequest` keeps its named-argument construction (trailing defaults
  are source-compatible); `extendedParams` overscan budgets, paging and trimming are
  UNAFFECTED — enrichment multiplies nothing (one bounded row per page node, `maxRows`
  ≤ 500) and reads no extra journal/head state, so session budgets, gap recovery and
  window trimming semantics are unchanged. When the server later maps `info` to wire, the
  frame stays explicitly enumerated (the trailing `info` field is core-internal like
  `routingStamp`/`coverageProof`).

## 10. Tests (authored, NOT run) and parity

- `MemoryRichHistorySpec` (7 tests) + `PgRichHistorySpec` (7 tests) — the SAME synthetic
  fixture (canvas root + session run: turn/activity/failed-outcome/rate-limit diagnostic/
  wait timing/coordination + heartbeat/usage) over BOTH stores: safe rows + joins +
  join-only suppression, keyset paging (no dup/gap, scope mismatch), seed fallback
  equality with `readHistory`, denial parity, enrichment gating (view/detail/coverage),
  workspace/states incl. no-ingest roots, frozen-clock badge determinism.
- Core additive tests: `M4RunInfoSpec` (+2: waitClock fold, runIntervalTotal fold),
  `RichHistorySpec` (+1: toHistoryPage bridge-order/cursor rules). Gate: no test name in
  any touched spec contains the forbidden words (verified by grep).

## 11. Remaining blockers (for the coordinator)

1. Everything above is UNCOMPILED/UNRUN in this slot — promotion into a granted build slot
   is the first follow-up (`coreJVM/compile coreJS/compile memory/compile postgres/compile`,
   then the four specs; PG specs need the isolated PgTestEnv lifecycle).
2. The server wire mapping of `WindowNode.info` and a `readRichHistory` WS/HTTP endpoint are
   separate assignments (§6 fixes the field names they must use).
3. Forest-wide filter membership consuming `view` is the NEXT separate task (explicitly NOT
   implemented here).

---

# M4-G3 — review corrections (worker G, STATIC: authored, NOT executed)

> **STATUS: STATIC ONLY — synthetic-only; NO build/sbt/test run in this slot.** Scope: G-owned
> helpers (`RunInfo.scala`, `RichHistory.scala`, the enrichment/`readRichHistory` helpers in
> BOTH stores) + G tests + this card ONLY. ALL I1/I2 changes (ViewFilter, WindowEngine view
> predicate, `viewFilterFragments`, M4Session/M4Worker, server/m4-reads.md) are PRESERVED
> untouched. Public API field names (`WindowRequest.view/nowSeconds`, `WindowNode.info`) are
> unchanged; `RunInfo.build` gained ONE additive trailing parameter.

## 12. Corrections applied

### 12.1 Workspace: authorized registered value only (safety)

- `RunInfo.build(record, facts, workspace = DefaultWorkspace)` — the record's raw producer
  workspace metadata is NO LONGER read anywhere in the projection (raw path-ish strings are
  UNREPRESENTABLE in output). EVERY row — ingest roots, ingest RUN CHILDREN and no-ingest
  seeds — carries the ACTUAL authorized registered workspace (`conversations.workspace_id`
  of the owning conversation; memory: the TreeNode/conversations row). PG enrichment reads
  the conversations table for ALL page rows in ONE `ANY(...)` query (no longer only the
  no-record subset). Tests pin the raw alias `/synthetic/oak` on the wire fixture and assert
  the registered `oak` in output.
- Profile/assignment/metadata path details remain unrepresentable (unchanged from G1/G2).

### 12.2 Accurate no-ingest row status (was: blanket idle)

- No-ingest rows derive from the row's OWN M2 facts: **Root** — `Failed` → `failed` +
  `confirmed error`, `Settled` → `finished`, else `idle`; **Run** — `idle` (a Run's status is
  an M2 mirror, never an outcome label — I2 `outcomeExpr` parity). Both stores identical.
- **REAL-round historical discrepancy notice (M6 REAL-3, 2026-12-25 — recorded
  by worker D from the coordinator record; STATIC, no code touched):** the
  accurate record-less status is now **REAL** — **unknown** for a Growing
  root or a missing Run that matches ViewFilter; **Settled → `finished`**,
  **Failed → `failed`**; **no clock in the actual ingested record —
  unchanged**. The M4-G3 mapping above is preserved as the historical record.

### 12.3 Bounded wait/run pre-aggregation (no unbounded payload materialization)

- PG wait clock: ONE set-based narrow SQL aggregate — the per-call deadline/completion fold
  runs IN SQL over `jsonb`-extracted closed fields (`{data,start}`, `{data,timeout_ms}`,
  `{data,call}`), per-node turn scoping via a bounded VALUES list, forest-scoped WHERE; the
  JVM receives ONE `(node_id, wait_until)` double per active node (no payloads, no raw
  strings for timings). `RunInfo.waitClock` stays the shared reference fold (memory uses it
  over node-scoped typed events).
- PG canvas run totals: ONE narrow query over the PROPER kinds (`create`/`turn`/`outcome`)
  selecting only `(node_id, source_time, event_id, state-wire)` with
  `state IS NOT NULL`, hard-capped `RunInfo.MaxRunIntervalEvents + 1` — over cap fails
  closed to `None` for the canvas rows (never a partial total). New shared pure fold
  `RunInfo.runIntervalTotalOf((t, eventId, stateWire)*)` keeps both stores byte-identical.
- Memory keeps its node-scoped typed-event slices (reference interpreter; map-filtered per
  page node, never a forest scan).

### 12.4 Targeted rich-history joins (was: 1000 most-recent of any join kind)

- **Emitted-candidate window**: BOTH stores' bridge windows now exclude
  `heartbeat/usage/diagnostic/tool diagnostic/wait timing` in the query itself (PG:
  `kind NOT IN (...)`; memory: `NoiseKinds` filter) — noise never consumes a page slot, a
  noise-heavy node pages its emitted rows whole, and a pure-noise node yields a correct
  EMPTY page (rich path or fallback), never an error or noise rows.
- **Targeted matching**: join material is fetched ONLY per selected page anchor —
  diagnostics whose `outcome_id` is a page FAILED OUTCOME (PG: `payload::jsonb #>>
  '{data,outcome_id}' = ANY(...)`), tool diagnostics whose `tool_event_id` is a page tool
  error, wait timings whose `related` is a page coordination event. Buckets are capped at
  `RichHistory.MaxJoinRows` (200, new core constant) and the COMBINED material is trimmed
  so `candidates ++ joins` never exceeds `MaxInputRows` (budgets respected). Unrelated
  heartbeat/usage rows are never join material.
- **Pagination + anchors**: links are position-independent — the anchor row keeps its join
  on whichever page it lands on (cross-page diagnostic test). Old emitted rows (including
  failure anchors) are reached by ordinary keyset paging because noise no longer displaces
  them. Ordering/cursor semantics UNCHANGED: `(source_time DESC, seq DESC)` on bridge rows
  (millis; derived opaque `seq` tie-break), cursor = LAST DELIVERED window row — strict
  keyset, so silent rows never loop and the lookahead row is never skipped — scoped
  `HistoryCursor` — server/M2Session relay (`server/m4-reads.md` §3: the eventSeq relay on
  tool-error/failed-outcome rows uses `HistoryEvent.seq`; NOTHING eventSeq-related is added
  to `data` by core).

### 12.5 Tests (authored, NOT run)

- `M4RunInfoSpec` (14): workspace injection vs raw metadata; + `runIntervalTotalOf` parity.
- `RichHistorySpec` (14): + exact JSON key/order assertion for the joined tool-error row.
- `MemoryRichHistorySpec` / `PgRichHistorySpec` (9 each, mirrored): raw-alias workspace
  fixture; run-child + seed registered workspace; accurate seed status (Failed→failed +
  confirmed error, Settled→finished); heartbeat-heavy node (150 noise rows, 3 emitted rows
  whole); pure-noise empty page; cross-page diagnostic/wait-timeout links with EXACT
  expected public JSON; cursor scope + denial parity unchanged. Gate: no forbidden words in
  any touched spec name (grep-verified).

## 13. Remaining blockers

1. Uncompiled/unrun in this slot — first follow-up is the granted build slot
   (`coreJVM/coreJS/memory/postgres compile` + the four specs; PG specs need PgTestEnv).
2. The PG wait-clock SQL uses `payload::jsonb` casts — corrupt stored payloads fail LOUD
   (the established §5498 stance: the bridge only ever writes validated JSON).
3. Legacy's explicit failure/turn anchor UNION (history.py) is intentionally NOT replicated
   as extra out-of-keyset rows (that would break cursor integrity); anchors are preserved by
   the noise-free emitted window + targeted joins instead — flagged for review sign-off.
