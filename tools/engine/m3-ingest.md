# DarkForest M3 — RunIngest domain contract (PUBLISHED by executor A, M3 ingest)

> **Status: PUBLISHED (authored, NOT yet compiled/run — static-only slot).**
> Owner: M3 executor A. Owned paths: `core/src/main/scala/darkforest/core/ingest/**`,
> `core/src/test/scala/darkforest/core/ingest/**`, this file.
> The public API below is the exact surface of the new `darkforest.core.ingest` package
> (cross-built JVM+JS, pure Scala-runtime only, **no new dependencies, no JSON library in core**).
> Everything here is **additive** to M1/M2: no existing `darkforest.core` signature, seed, test or
> semantic changed. Reuses the existing `darkforest.core.NodeId` (Reads.scala) and
> `darkforest.core.ConversationId` (Ids.scala) by import only.

Coordinate with `tools/engine/contract.md` (M1 engine) and `tools/engine/m2-reads.md` (M2 reads).
Behavior source of truth: `darkforest/web/ingestion.py`, `darkforest/web/management.py`,
`darkforest/events/{source,event_replay,failure_details,tool_details,history_detail}.py` and the
source-only synthetic fixtures in `characterization/fixtures/` + `tests/web/test_replay.py`.
**No real data was used.** Parsing (wire/JSON), HTTP (`POST /ingest`), PostgreSQL/memory stores,
discipline/laws wiring and UI are assigned separately and are NOT in this package.

---

## 1. Boundaries and guarantees

`RunIngest` is the pure reducer behind the rewrite plan §3 `RunIngest` algebra
(`Accept(batch)`): authenticate/authorize is the caller's job (server); this domain validates the
**full event set first**, then applies it **atomically or not at all**, preserving event IDs,
per-field clocks, replay enrichment, first-seen labels, birth times, archive precedence with
terminal delete tombstones, parent-cycle prevention and the structured coordination/tool/wait/
diagnostic rules of the Python dashboard.

Hard guarantees:

- **Batch size 1..500** (`RunIngest.MinBatchSize`/`MaxBatchSize`), mirroring the producer contract.
  An empty batch is a rejection here (the Python `ingest([])` is a silent no-op; see §7).
- **No effects before the entire batch passes.** Phase 1 validates every event; phase 2 applies
  sequentially. Any failure at any point returns a `Left(IngestError)` and the result carries NO
  partial changes. The caller (store transaction) simply must not write on `Left`.
- **Bounded-state lookups only.** The interpreter supplies `IngestReads` callbacks returning
  `Option` for single indexed keys: one event by ID, one node by ID (plus its parent-chain field),
  one managed record by conversation. The reducer NEVER asks for a full forest/event dump; an
  internal immutable overlay (per-batch) shadows the delegate so in-batch state is visible to
  later events of the same batch without re-querying.
- **Changed records + affected keys out.** The `Right(IngestResult)` contains the full changed
  records (inserted/enriched events, final per-node records with birth, final per-conversation
  managed records) and the deterministic first-touch key lists for journaling/patching.
- **No secret contents in errors or results metadata.** Errors carry batch index + a closed
  reason code + IDs only. Event payloads are validated for shape/bounds but the domain never
  logs, echoes or re-exports transcript/tool text beyond the typed records the caller supplied.
  Raw tool inputs/outputs never enter the node field model at all (history-only rules, §4.6).

## 2. Public API (`darkforest.core.ingest`)

### 2.1 Typed event model

```scala
final case class EventId(value: String)                 // 1..256 code points

enum EventKind:                                         // the 14 producer kinds
  case Step, Create, Turn, Outcome, Activity, Coordination, WaitTiming, Heartbeat,
       Usage, ToolError, ToolDiagnostic, Link, Metadata, Diagnostic

final case class IngestEvent(
    id: EventId, node: NodeId, t: Double,               // t > 0, finite (Unix seconds)
    kind: EventKind,
    data: EventData,
    source: Option[SourceRef] = None,
    transcript: Option[Transcript] = None)              // only valid on ToolError
```

`EventData` is a closed enum mirroring the Python per-kind data shapes:

```scala
enum EventData:
  case Step(step: StepKind, labels: HistoryLabels)                       // exactly {step} + labels
  case WaitTiming(call: String, related: String, start: Boolean,
                  timeoutMs: Option[Long])                               // timeout only when start
  case Coordination(operation: CoordOperation, target: String,
                    phase: CoordPhase)
  case ToolDiagnostic(toolEventId: String, toolName: String,
                      toolReason: Option[String], exitCode: Option[Int])
  case DiagnosticFailureOnly(reason: String)                             // {failure_reason} only
  case DiagnosticDetail(code: FailureCode, reason: String,
                        outcomeId: String, resetAt: Option[Double])
  case Fields(fields: FieldsData, labels: HistoryLabels)                 // create/turn/outcome/
                                                                          // activity/heartbeat/
                                                                          // usage/tool error/link/
                                                                          // metadata
```

`FieldsData` carries the typed common fields: `parent: Option[NodeId]`,
`conversation: Option[String]` (canonical UUID), `archived: Option[Boolean]`,
`state: Option[RunState]`, `activity: Option[RunActivity]`, `profile`/`assignment: Option[String]`,
numeric `input/output/used/capacity/progress/contact/readSeconds/tokensPerSecond: Option[Double]`,
and `metadata: Map[MetadataField, String]` (model, workspace, branch, worktree, revision,
git_observed_at, summary). `HistoryLabels` = `activity_summary`/`tool_label` (first-seen-wins,
validated 1..240 code points, only meaningful on Step/Activity/Turn/ToolError).

Sources and transcripts:

```scala
enum SourceRef:
  case Canvas(eventId: String, inputEventId: Option[String], outputEventId: Option[String],
              callKey: Option[String], conversationId: Option[String])
  case Call(scope: CallScope, callKey: String, helperKey: Option[String])   // tool | helper
final case class Transcript(callKey: String, tool: String, input: String, output: String,
                            findings: List[TranscriptFinding], isCommand: Boolean)
final case class TranscriptFinding(label: String, where: TranscriptWhere)  // [a-z_]{1,32}; input|output
```

Node state written by the reducer:

```scala
enum FieldValue:                       // NodeRef | Text | Flag | Amount
final case class FieldClock(t: Double, clockKey: String, value: FieldValue)
final case class NodeRecord(born: Double, fields: Map[FieldKey, FieldClock])
enum ManagedAction: case Archive, Active, Delete
final case class ManagedRecord(conversation: ConversationId, action: ManagedAction,
                               changed: Double, eventId: Option[EventId])
```

`FieldKey` is the closed 24-case field vocabulary (the 22 producer data fields plus the internal
`FailedMarker`/`TurnMarker`). `clockKey` is the tie-break key: the event ID, except coordination
events which use `"z:" + event id` (Python: structured coordination beats the original tool
activity on an exact time tie).

### 2.2 The reducer

```scala
trait IngestReads:                       // implemented by the store; ONE indexed key per call
  def event(id: EventId): Option[IngestEvent]        // stored event row (merged labels/source/transcript)
  def node(node: NodeId): Option[NodeRecord]         // born + field clocks (parent chain readable)
  def managed(conversation: ConversationId): Option[ManagedRecord]

object RunIngest:
  val MinBatchSize: Int = 1
  val MaxBatchSize: Int = 500
  def apply(reads: IngestReads, batch: List[IngestEvent]): Either[IngestError, IngestResult]
```

`IngestEvent` is also the stored-event shape (Python stores exactly
`{id,node,t,kind,data[,source_ref][,transcript]}`), so `IngestReads.event` returns the same type.

```scala
final case class IngestResult(
    insertedEvents: List[IngestEvent],     // new event rows, in batch order
    enrichedEvents: List[EventEnrichment], // replay enrichments (id, merged record, per-part flags)
    changedNodes: List[NodeChange],        // final NodeRecord per touched node (first-touch order)
    changedManaged: List[ManagedChange],   // final ManagedRecord per touched conversation
    touchedEventIds: List[EventId],
    touchedNodeIds: List[NodeId],
    touchedConversationIds: List[ConversationId])

final case class EventEnrichment(id: EventId, merged: IngestEvent,
    labelsChanged: Boolean, sourceChanged: Boolean, transcriptChanged: Boolean)
final case class NodeChange(node: NodeId, born: Double, record: NodeRecord)
final case class ManagedChange(conversation: ConversationId, record: ManagedRecord)

enum IngestError:
  case EmptyBatch
  case OversizedBatch(size: Int)
  case Invalid(index: Int, reason: InvalidReason)   // phase 1 validation failure
  case ReplayConflict(index: Int, id: EventId)      // "conflicting replay"
  case SourceConflict(index: Int, id: EventId)      // "conflicting source"
  case ParentCycle(index: Int, id: EventId, node: NodeId)
  case UnavailableScope   // fail-closed scope mapping (see IngestStore); the pure reducer
                           // never produces it — it operates inside one already-scoped forest

// Internal storage API for BOTH later interpreters (memory + PostgreSQL). NOT public
// endpoints: the HTTP POST /ingest path (server) parses, authenticates and bounds the batch
// before calling accept. Scope rules: every operation is scoped to exactly one forestId; a
// cross-forest or unserviceable scope returns UnavailableScope (accept) / None (read hooks).
// Managed keys are conversation UUIDs WITHOUT the "canvas:" node prefix (node.drop(7)).
trait IngestStore:
  def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult]
  def ingestEvent(forestId: ForestId, id: EventId): Option[IngestEvent]
  def ingestNode(forestId: ForestId, node: NodeId): Option[NodeRecord]
  def ingestManaged(forestId: ForestId, conversation: ConversationId): Option[ManagedRecord]

enum InvalidReason:   // closed codes; NEVER event content
  case IdLength, NodeShape, TimeRange, LabelLength, LabelKind, StepShape, WaitTimingShape,
       CoordinationShape, ToolDiagnosticShape, DiagnosticShape, ParentShape, ConversationShape,
       ArchivedShape, MetadataLength, StringLength, NumericRange,
       SourceShape, TranscriptShape, TranscriptNodeShape, SourceEventIdShape, DataKindMismatch
```

## 3. Phase 1 — validation (full set, fail-closed)

Every event is checked before anything is applied. The checks mirror
`darkforest/web/ingestion.py::validate` + `darkforest/events/source.py` exactly:

| Rule | Constraint |
|---|---|
| id | 1..256 **code points** (Python `len`), any characters |
| node | `(canvas\|session\|agent):` + `[a-zA-Z0-9._:-]{1,180}` fullmatch |
| t | finite, `> 0` |
| history labels | `activity_summary`/`tool_label` only on Step/Activity/Turn/ToolError; 1..240 code points |
| step | data exactly `{step}` (+labels); `source_ref` REQUIRED; step in user message / agent response / tool action / tool result |
| wait timing | keys exactly `{call,related,start}` or `+{timeout_ms}`; call/related 64 lowercase hex; `start` boolean; `timeout_ms` only when `start`, int 0..2^53-1 |
| coordination | exactly `{operation,target,phase}`; wait/started/interacted; in_progress/completed/failed; target `[a-zA-Z0-9/., _:–-]{1,1040}` (incl. U+2013) |
| tool diagnostic | keys ⊆ {tool_event_id,tool_name,tool_reason,exit_code}, ⊇ {tool_event_id,tool_name}; digest id; name in `ToolNames`; reason in `ToolReasons`; exit code -255..255 |
| diagnostic | `{failure_reason}`-only: node canvas:/session: + one of the two exact strings; or `{failure_code,failure_reason,outcome_id[,reset_at]}`: code in `FailureCode`, reason == its exact text, digest outcome id, reset_at 0 < x < 253402300800 |
| fields | parent: node shape, ≠ own node; conversation: node must be `canvas:<uuid>` and value canonical lowercase UUID (8-4-4-4-12 hex, hyphens at positions 8/13/18/23 — every position checked); archived: kind metadata + canvas: node + boolean; metadata strings 1..4096; profile/assignment ≤ 500 (0 allowed); state/activity closed enums; contact/progress/input/output/used/capacity/read_seconds/tokens_per_second finite ≥ 0. `Fields` data is valid on create/turn/outcome/activity/heartbeat/usage/**tool error**/link/metadata (kind↔shape consistency is enforced; a mismatch is `DataKindMismatch`) |
| transcript | kind must be ToolError; node session:/agent:; keys exactly the six; call_key digest; tool ≤ 100, input/output ≤ 1800 code points; is_command boolean; findings ≤ 32 pairs, label `[a-z_]{1,32}`, where input/output |
| source | Canvas branch (taken only when the conversation_id KEY is present, and required there): canonical lowercase UUID conversation_id (a canvas node must equal `canvas:`+cid), `event_id` required, source-id charset for event/input/output ids, digest call_key; Call branch: exact key sets, scope tool/helper, node NOT canvas:, digest keys |

Lengths count **code points** (Python `len` parity, §7): measured with `codePointAt` and a
2-unit advance for supplementary planes — never `String.length`, and never
`Character.charCount(char)` on a raw `char` (the char overload always returns 1, silently
counting UTF-16 units; verified on the pinned JDK 21).

## 4. Phase 2 — atomic application (Python `ingest` order, per event)

### 4.1 Duplicate id → replay enrichment, never a node effect

Lookup order: in-batch overlay, then `reads.event(id)`. **First-seen events enter the overlay
immediately**, so a later same-batch duplicate merges against the first-seen (and possibly
already enriched) record — never a second insert; further duplicates in the same batch merge
against the final record. A known id merges via
`Replay.merge` (Python `merge_replay`):

- immutable fields (`id`, `node`, `t`, `kind`) must be equal, else `ReplayConflict`
  (Python: "conflicting replay"; `t` compares numerically — 1 vs 1.0 equal);
- non-label data must be equal, else `ReplayConflict`;
- merged labels are **first-seen-wins** (stored label kept; incoming fills only missing labels);
- source: incoming fills a missing source; differing source → `SourceConflict`
  ("conflicting source");
- transcript: replaced only when the stored transcript is absent, or when call keys match AND the
  stored input is empty AND the incoming input is non-empty; otherwise the stored one is kept.

A merge with no change at all is a silent no-op (fixture `exact_duplicate_is_noop`). Enriched
records are reported as `EventEnrichment` with per-part flags so the store can update
`events.data`, `event_sources` and `transcript_failures` and bump its source-revision counter.
Duplicate events within the SAME batch see the in-batch (possibly enriched) record — the overlay
is updated after every merge.

### 4.2 History-only kinds

`step`, `diagnostic`, `tool diagnostic`, `wait timing` are stored (and replay-mergeable) but
never create or change a node row and never produce managed records.

### 4.3 Node update (all other kinds)

- `born = min(existing born, t)` — an older birth always survives late events
  (fixture `field_clocks.json: born = 10.0`).
- **Parent**: a parent claim wins when the node has no parent yet or
  `ClockOrder.beats(t, eventId, existing)` (§4.5). Only a WINNING parent claim triggers the
  cycle walk (Python: "cycle prevention only winning changes"): follow the parent chain through
  overlay+delegate node lookups; reaching the event's own node → `ParentCycle` → whole batch
  fails. An unknown ancestor ends the walk cleanly. **Fail-closed on a corrupt repeated-ancestor
  chain**: the walk tracks visited nodes, so a pre-existing cycle that does not contain the
  event's node is refused as `ParentCycle` instead of looping unboundedly (Python would hang).
- **archived** (validated: metadata kind, canvas node): produce a managed record for
  `conversation = node.drop(7)` with `changed = t`, `eventId = Some(id)` — subject to §4.4.
- **Markers**: if the current `State` clock value is `failed` and `FailedMarker` is absent, the
  marker is set to a COPY of the state clock (Python: `props["_failed"] = props["state"]`).
  An `outcome` event with `state=failed` contributes `FailedMarker -> Flag(true)` as a clock
  candidate; a `turn` event with `state=running` contributes `TurnMarker -> Flag(true)`.
- **Field clocks**: every present data field becomes a candidate `(FieldKey, t, eventId, value)`,
  EXCEPT `used` when the event also carries `input` (Python skip rule). A candidate wins when the
  field is absent or `ClockOrder.beats` (time first, then key). History labels never become clocks.
- **Coordination** replaces the whole clock set: `activity` = `subagent wait` (wait +
  in_progress) / `thinking` (wait, other phase) / `tool` (started/interacted), `progress = t`,
  both under clock key `"z:" + eventId`.

### 4.4 Managed archive precedence (Python `management.record_action` ON CONFLICT clause)

Given existing record `m` and incoming native record `n`:

1. `m.action == Delete` → never overwritten (terminal tombstone; delete is produced only by the
   separately-assigned management path, but ingest must respect it).
2. `n.action == Delete` → always applied over a non-delete.
3. `n.changed > m.changed` → applied.
4. tie on `changed` → applied only when `n.eventId` is `None` (a confirmed LOCAL management
   action beats any native event on an exact tie) or `n.eventId > m.eventId` by **code-point**
   string order (a native local record with `eventId == None` therefore also wins ties, because
   the native comparison is false).

Ingest events always carry `eventId`; ties between two native events are decided by the ID
(fixture `test_equal_source_clocks_use_id_and_local_archive_wins_a_tie`: ids `"az…"` vs `"za…"`
at equal t → the `"za…"` archive wins). A REFUSED record emits neither a changed record nor a
touched conversation key (Python parity: the row is simply not updated), so no spurious
journal/patch entry is produced.

### 4.5 Clock order (Unicode tie + time precision)

`ClockOrder.beats(t, key, prevT, prevKey)` = `t != prevT` ? `t > prevT` : code-point compare of
the keys. Python compares `[t, key]` lists: numeric time first (int/float equality — `1 == 1.0`),
then string comparison **by code point**. Java/Scala.js `String.compareTo` is UTF-16-unit order,
which diverges from code-point order for astral characters (e.g. U+FFFF vs U+10000), so the
domain implements an explicit code-point comparison; a pinned test covers the divergence case.

### 4.6 What never reaches the node model

Raw tool inputs/outputs, transcript text, failure envelopes and diagnostic bodies are not part of
`FieldKey`/`FieldValue`; only the bounded public vocabulary (tool names/reasons, failure codes
with their fixed texts, metadata strings within limits) is representable. `history_detail.py`
scrubbing/excerpting happens at the producer/wire boundary, not here.

## 5. Boundary review card (M1 `contract.md` §7a template)

"NoChange" = no event/node/managed record produced and no key touched. Every row is exercised by
the named check in `core/src/test/scala/darkforest/core/ingest/`.

| # | Boundary condition (arbitrary batch unless noted) | Expected result | Effect | Verified by |
|---|---|---|---|---|
| 1 | Empty batch | `Left(EmptyBatch)` | NoChange | RunIngestSpec |
| 2 | 501-event batch | `Left(OversizedBatch(501))` | NoChange | RunIngestSpec |
| 3 | Any invalid event anywhere in the batch (mixed with valid ones) | `Left(Invalid(i, reason))`, earliest index | NoChange — phase 1 precedes ALL application | RunIngestSpec `invalid mix` |
| 4 | Exact duplicate (same batch and across batches) | inserted once; second is silent no-op | NoChange on repeat | ReplaySpec/RunIngestSpec (fixture `exact_duplicate_is_noop`) |
| 5 | Same-batch duplicate with new source + completed transcript | insert once + one enrichment (source filled, transcript filled, first labels kept) | event row updated, NO node double-count | RunIngestSpec `enrichment` (pins tests/web/test_replay.py scenario) |
| 6 | Replay with differing immutable field / non-label data | `Left(ReplayConflict)` | NoChange for the WHOLE batch (atomic rollback parity) | ReplaySpec (fixture `conflicting_*`) |
| 7 | Replay with differing source | `Left(SourceConflict)` | NoChange | ReplaySpec (fixture `conflicting_source`) |
| 8 | Replay transcript: missing-input fill vs first-non-empty-kept vs different call_key | fill / keep / keep (no error) | event row only | ReplaySpec |
| 9 | Older `t` event arrives late | birth = min survives; losing clocks never displace | node birth/clocks unchanged on loss | ClockSpec (fixture `late_older_t`) |
| 10 | Equal-time field clocks | decided by event ID **code point** order (astral vs BMP pinned) | winner's clock recorded | ClockSpec |
| 11 | Losing parent claim (older t, or tie with lower id) | no parent update AND no cycle walk | node row may still be rewritten with `born = min(t, existing)` (Python parity); chain never inspected | RunIngestSpec `losing parent` |
| 12 | Winning parent claim closing a cycle (own node, direct or via chain, incl. in-batch chain) | `Left(ParentCycle)` | NoChange | RunIngestSpec `cycles` |
| 13 | Parent field equal to own node | `Left(Invalid(_, ParentShape))` | NoChange | ValidateSpec |
| 14 | Archive at equal t vs higher id; local (eventId None) record vs native tie | higher id wins; local wins tie | managed record updated | ManagedSpec (pins fixture) |
| 15 | Native archive/active over existing Delete tombstone | refused (tombstone terminal) | NoChange on the managed row | ManagedSpec |
| 16 | Older native archive vs newer record | refused (changed compare) | NoChange | ManagedSpec |
| 17 | History-only kind (step/diagnostic/tool diagnostic/wait timing) | stored/mergeable, never a node row | No node change | RunIngestSpec `history-only` |
| 18 | Coordination wait/in_progress vs wait/completed vs started | activity subagent wait / thinking / tool, progress=t, `z:` key beats plain-id tie | node clocks derived | RunIngestSpec `coordination` |
| 19 | `used` alongside `input` | `used` skipped | no Used clock | RunIngestSpec |
| 20 | Outcome failed / turn running / state-failed marker copy | `_failed`/`_turn` markers per Python | node clocks | RunIngestSpec `markers` |
| 21 | Transcript on non-ToolError kind or wrong node prefix | `Left(Invalid(...))` | NoChange | ValidateSpec |
| 22 | Source conversation_id vs canvas node mismatch; call source on canvas node | `Left(Invalid(...))` | NoChange | ValidateSpec |
| 23 | Batch of 500 valid events | accepted | full result | RunIngestSpec `bounds` |
| 24 | Any error path | error carries index + closed code + IDs only; no payload content | — | RunIngestSpec (structural assertion) |
| 25 | Same-batch duplicate chain (insert, then source fill, then label fill) | ONE insert; merges apply to the final record; node applied once | event row enriched in place | ReplaySpec `duplicate chain` |
| 26 | Corrupt repeated-ancestor chain not containing the event node | `Left(ParentCycle)`, bounded visited-set walk | NoChange | RunIngestSpec `corrupt repeated-ancestor` |
| 27 | Cross-forest / unserviceable scope via `IngestStore` | `Left(UnavailableScope)` / `None` reads | NoChange; no foreign data | RunIngestSpec `IngestStore trait shape` |

Serialization/ordering notes (for the store task): the reducer is single-threaded per batch and
deterministic for a fixed batch order; the store must still serialize topology writes (plan §7:
"Serialize tree topology changes so concurrent parent updates cannot introduce a cycle") — the
pure cycle check is against the state the `IngestReads` callbacks observe at call time.

## 6. Integration points (for the later server/store/wire tasks)

- **Wire parser** constructs `IngestEvent` from JSON; it owns charset/JSON shape errors and maps
  them to HTTP 400. Core re-checks §3 sanity constraints and never trusts parsed values.
  uPickle codecs live in `wire`, not here (no JSON lib in core).
- **Server `POST /ingest`**: authenticate producer, bound the body (1 MiB) and count (1..500),
  parse, then `RunIngest(reads, batch)`; on `Right` persist `insertedEvents` (event rows),
  `enrichedEvents` (data/source/transcript updates + source-revision bump), `changedNodes`
  (`INSERT OR REPLACE` node rows) and `changedManaged` (managed rows) in ONE transaction; on
  `Left` map `Invalid/ReplayConflict/SourceConflict/ParentCycle` (and the interpreter's
  `UnavailableScope`) to the existing 400 + rejected
  queue behavior (Python parity: the whole batch is quarantined, nothing applied).
- **PG/memory stores** implement the internal `IngestStore` trait (§2.2) — `accept` plus the
  verified single-key read hooks `ingestEvent`/`ingestNode`/`ingestManaged` (managed keys are
  conversation UUIDs sans the `canvas:` prefix) — backed by indexed single-key queries only
  (`events.id`, `nodes.node`, `managed.conversation`); the parent-chain walk is repeated single
  `node` lookups, bounded by chain length (plus the visited-set fail-closed bound). Cross-forest
  or unserviceable scopes return `UnavailableScope`/`None` — never partial or foreign data.
  These hooks are NOT public endpoints; interpreter work is scheduled after this review.
- **M2 reads / projections** consume `touchedEventIds`/`touchedNodeIds`/`touchedConversationIds`
  for journal/patch invalidation. Claim revisions are untouched: ingest never writes
  `conversations` ownership (plan: "Run telemetry never increments the claim revision").
- **Management path** (separately assigned) owns `Delete` production and local (eventId None)
  records; ingest respects them via §4.4.

## 7. Deliberate fail-closed differences from the Python original

1. **Booleans are never numbers.** Python `isinstance(True, int)` lets `true` pass numeric field
   checks (as 1) in `data`; the typed model makes that unrepresentable — wire must reject.
2. **Empty batch is rejected** (`EmptyBatch`) instead of silently succeeding, matching the
   1..500 producer contract.
3. **Code-point string order everywhere** Python uses `len`/string comparison (ids, labels,
   lengths, archive ties, clock ties). Java's UTF-16 `compareTo` is NOT used for those decisions.
4. **Time precision**: `t` and numeric fields are `Double`. Values beyond 2^53 lose integer
   precision (Python integers are unbounded). Unix-second producer clocks are far inside the
   safe range; `timeout_ms` is explicitly bounded 0..2^53-1 (Python parity) and `reset_at`
   0 < x < 253402300800 (Python parity). NaN/Infinity are rejected for `t` and numeric fields.
5. **Unknown enum members are unrepresentable.** Python rejects unknown `state`/`activity`/
   `tool_name`/`failure_code` strings at runtime; the typed enums make such values impossible to
   construct — the wire parser must reject them at decode time (fail-closed, same outcome).
6. **Extra/missing JSON keys are unrepresentable** (Python's exact-key-set checks become type
   checks); the wire parser enforces the wire shape.
7. **Errors never echo event content** (Python raises bare `ValueError`s; the rejected-queue
   stores the raw payload — that is the SERVER's quarantine decision, not this domain's output).
8. **No side channels**: the domain performs no clock reads, no I/O, no explanation-job writes;
   `enrichedEvents` flags tell the server what to record (Python `record_source`/
   `record_transcript` equivalents) and the source-revision bump is the store's job.
9. **Atomicity is total**: Python relies on one SQLite transaction; here the `Either` result plus
   "no partial result on Left" gives the same guarantee to any store, including ones that apply
   changes row-by-row after the fact.

## 8. Tests (executed in build slot M3-A-core-20261223-2023; see rounds r6/r7 evidence)

Executed 2026-12-23 (UTC ~20:27): `coreJVM/test` and `coreJS/test` (unfiltered). All four ingest
specs are GREEN on BOTH platforms (71 tests: 8 clock + 12 replay + 28 run + 23 validate). The
overall gate was blocked solely by the separately-owned frozen `CreationSpec` (evidence returned
to the coordinator, not edited here).

`core/src/test/scala/darkforest/core/ingest/`:

- `IngestValidateSpec` — §3 rules per kind, closed reason codes, length/charset/digest/UUID
  (every hyphen/hex position, lowercase canonical)/numeric bounds, code-point length astral
  boundary (240/241), transcript/source rules incl. ToolError label/transcript/source
  combinations, kind↔shape consistency.
- `IngestReplaySpec` — pins `characterization/fixtures/replay.json` expectations: exact duplicate
  no-op, first-seen labels win, same-batch duplicate chain (no double insert, merges apply to
  the final record), conflicting time/kind/immutable-field/data, source fill-in,
  conflicting source, transcript fills missing input, transcript keeps first non-empty.
- `IngestClockSpec` — pins `field_clocks.json`: born=min, outcome@20 beats outcome@10,
  activity@30 beats thinking@10, metadata tie by id, late older-t never displaces; Unicode
  astral-vs-BMP tie divergence; time equality across int/float shapes.
- `IngestRunSpec` — batch bounds, atomicity of invalid mixes, same-batch duplicate/conflict/
  enrichment, older births, losing parent, cycles (direct, chain, in-batch, winning-only),
  corrupt repeated-ancestor fail-closed walk, bounded single-key chain lookups, tool-error node
  effects, archive precedence + tombstones + local ties, coordination derivation + `z:` key,
  history-only kinds, markers, used/input skip, 500-event bound, `IngestStore` trait smoke
  (scoped accept/reads, `UnavailableScope`), error-content-free assertion.

Build-slot note: the unfiltered root gate must still pass (including the separately-owned
specs) before any project-wide green claim; per-suite ingest results above are pinned by the
r6 (JVM) / r7 (JS) XML reports under `target/verification/m3-A-core-2023/`.
