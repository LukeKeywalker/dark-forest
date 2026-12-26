# DarkForest M4 — Management + Explanation algebras (worker M4-A1/A2, STATIC)

> **STATUS: STATIC ONLY — synthetic-only. NOT accepted. No builds/tests executed in these
> slots (no sbt, no services, no containers). M4-A2 FINALIZES the API for the implementations:
> the memory/PgStore interpreters, wire codecs, server WS handlers and worker driver are
> SPLIT SEPARATELY (later assignments); this card is their specification plus the pure
> vocabulary they fold. A2 corrections applied: family-prefixed store method names (collision
> resolution with `CreationStore.takeWork`/`abandoned`), CAS keys with actor+commandId (no
> ABA), ACTUAL Read+Manage grant fold, paginated minimal My-claims, 32-target wire bound,
> opaque decimal event seq + nodeId, safe closed diagnostic detail, default-disabled
> explanation config, no retry channel.**

Scope (coordinator assignment): the `Management` algebra (`Archive(targets)`,
`Delete(targets)` — rewrite plan §3) and the configured, request-only failure-explanation
capability (rewrite plan §6 "configured management and explanation capabilities"; legacy
behaviour sources read for semantics only: `darkforest/web/management.py`,
`darkforest/web/history_explanations.py`, `darkforest/host/manage_canvas.py`,
`darkforest/host/explain_canvas.py`). Out of scope here (contract only, NOT implemented):
the store interpreters, the wire frames, the server WS handlers, the worker driver, the
migration SQL. The ONLY existing file edited is `core/.../Policy.scala`, additively:
`case Manage` joined `StoreGrant` (no M1 policy logic changed).

---

## 1. Public vocabulary (`darkforest.core.Management`, pure, JVM+JS-safe)

All types are pure Scala-runtime constructs (no `java.*`, no third-party deps) so `core`
stays cross-built. NOT part of the Stainless-verified surface (same standing as
`Policy.scala`/`Creation.scala`); `Option` is used where it aids clarity.

```scala
enum ManageAction: case Archive; case Delete            // wire: archive / delete

final case class ManageTarget(conversationId: ConversationId, observedRev: Long)
// The pin: the conversation AND the exact claim revision the person observed. The viewport,
// filter and pagination state are NEVER part of a target (plan §3).

final case class ManageRequest(
    forestId: ForestId, actor: ActorId, commandId: CommandId,
    action: ManageAction, targets: List[ManageTarget])
object ManageRequest:
  val MaxBatchTargets: Int = 1000          // CORE bound (legacy 1..1000 shape)
  def validate(request: ManageRequest): Unit   // ManageRequestError before any reservation:
  //   empty batch; > 1000 targets; negative observedRev; ANY repeated conversation id
  //   (even an identical pin — a repeated id is ambiguous batch input).
  def inputFingerprint(request: ManageRequest): String
  //   length-prefixed: "manage|<action>|<count>|(<idLen>:<id>|<rev>|)*" — collision-free
  //   (Plant.inputFingerprint discipline); the `manage|` prefix is disjoint from `plant|`,
  //   `explain|` and claim fingerprints. Replays compare EXACT stored fields.
  def matches(request: ManageRequest, action: ManageAction, targets: List[ManageTarget]): Boolean
  //   order-sensitive: a reordered batch under the same command ID is a reuse violation.

// WIRE bound: Management.MaxWireBatchTargets = 32 — the WS frame boundary refuses larger
// batches so one frame can never carry an oversized mutation payload. The CORE bound stays
// 1000 for server-side/internal callers.

enum ManageState: case Live; case Archived; case Deleted   // wire: live / archived / deleted
// Deleted is TERMINAL; the tombstone PRESERVES owner and claim_rev at the storage layer
// (plan §3.3) but is NEVER disclosed through myClaims.

final case class ManageFacts(
    manageState: ManageState,
    topLevel: Boolean,      // root node has no visible parent, or every ancestor resolves
                            // only through hidden conversations (legacy eligibility rule)
    cascadeClean: Boolean,  // no descendant resolves to ANOTHER owner's conversation
    inFlight: Boolean)      // a job for this conversation is DISPATCHED or UNCERTAIN
object ManageFacts: val Baseline: ManageFacts   // Live, top-level, clean, idle

enum ManageOutcome:
  case Accepted(rev: Long)   // job queued; effect applies at settle
  case Noop(rev: Long)       // already in the target state: accepted WITHOUT a job (legacy
                             // "prior action == action" success), no effect ever
  case Unavailable           // missing / hidden / unauthorized; never identifies owner or job
  case NotOwner(rev: Long)   // foreign owner; NO owner identity disclosed
  case Conflict(rev: Long)   // stale pin; rev is the FRESH observed revision (explicit re-pin)
  case Blocked               // dispatched/uncertain job in flight; carries no revision
  case Ineligible(rev: Long) // lifecycle / top-level / cross-owner-cascade refusal
// wire keys: accepted / noop / unavailable / notOwner / conflict / blocked / ineligible
object ManageOutcome: def wireKey; def revision: Long (-1 when none); def isAccepted: Boolean

final case class ManageResult(
    target: ManageTarget, outcome: ManageOutcome,
    jobState: Option[ManageJobState] = None)
// jobState = the CURRENT job state, RE-AUTHORISED per target: submitManage fills it for the
// batch it just decided (Accepted ⇒ Some(Queued), everything else None); manageReceipt
// lookups refill it from the durable job table under the same per-target access re-check,
// defaulting to None when the target is inaccessible or holds no job.

final case class ManageReply(
    commandId: CommandId, action: ManageAction, replayed: Boolean,
    results: List[ManageResult])   // ALWAYS one result per unique target, request order

enum ManageEffect: case NoChange; case Archive; case Delete
// Management NEVER changes ownership and NEVER advances claim_rev (no auto-release).

final case class ManageConfig(enabled: Boolean = false)   // INDEPENDENT feature switch
object ManageConfig: val Synthetic = enabled true; val Disabled = enabled false
// NOT a grant source: the grant is the ACTUAL Read+Manage membership (§2.0). The server/
// worker enforce the switch: a disabled feature refuses every request with `Unavailable`
// before any reservation. Fail-closed default.

enum MyClaimState: case Active; case Archived   // wire: active / archived
// NO deleted case: tombstones are never disclosed through myClaims.
final case class MyClaim(
    conversationId: ConversationId, workspaceId: WorkspaceId,
    owner: ActorId, claimRev: Long, state: MyClaimState)
// The MINIMAL "My claims" entry: own conversations only, ACTIVE + ARCHIVED, with Read
// access; no hidden live entries, no deleted disclosures, no history/evidence/others.

enum ManageJobState: case Queued; case Dispatched; case Uncertain; case Applied; case Cancelled
object ManageJobState:
  def blocksTransfer(state): Boolean   // true EXACTLY for Dispatched | Uncertain
  def isTerminal(state): Boolean       // true EXACTLY for Applied | Cancelled (absorbing)

final case class ManageJob(
    forestId: ForestId, conversationId: ConversationId, actor: ActorId,
    action: ManageAction, commandId: CommandId, observedRev: Long,
    state: ManageJobState, attempt: Long, queuedAt: Long,
    dispatchedAt: Option[Long], reason: Option[String])
// Settle CAS key: (forestId, actor, commandId, conversationId, attempt). Attempts are
// MONOTONIC per job; terminal states absorb; no re-queue and no reset — an old settle token
// can never re-match a newer dispatch (no ABA).

enum ManageSettleOutcome: case Applied; case Rejected(reason: String); case Uncertain(reason: String)
enum ManageSettleReply: case Applied(action: ManageAction); case Stale; case Unknown

object ManageDecision:
  def manageAuthorized(membership: Option[Membership], actor: ActorId,
                       workspaceId: WorkspaceId): Boolean
  //   ACTUAL Read + Manage grants on the SAME (actor, workspaceId) membership. NO injected
  //   grant source; the ManageConfig switch is independent and server/worker-enforced.
  def decide(state: ConversationState, actor: ActorId, action: ManageAction,
             target: ManageTarget, authorized: Boolean, facts: ManageFacts): ManageOutcome
  def effect(action: ManageAction, prior: ManageState, outcome: ManageOutcome): ManageEffect
  def myClaim(actor: ActorId, state: ConversationState,
              manageState: ManageState): Option[MyClaim]
  //   None for: foreign ownership, hidden rows, deleted tombstones. Active+archived only.
  def myClaimsPage(claims: List[MyClaim], afterConversationId: Option[ConversationId],
                   limit: Int): List[MyClaim]
  //   keyset pagination: order by conversation id ASC, strictly AFTER the cursor id.
  def validateMyClaimsLimit(limit: Int): Int    // 1..Management.MaxMyClaimsPage (100)
  def validateTakeLimit(limit: Int): Int        // 1..Management.MaxTakeBatch (128)

object Management:
  val MaxTakeBatch: Int = 128
  val MaxMyClaimsPage: Int = 100
  val MaxWireBatchTargets: Int = 32

trait ManagementStore extends AutoCloseable:
  def submitManage(request: ManageRequest, nowMillis: Long): ManageReply
  def manageReceipt(actor: ActorId, forestId: ForestId, commandId: CommandId): Option[ManageReply]
  def myClaims(actor: ActorId, forestId: ForestId,
               afterConversationId: Option[ConversationId], limit: Int): List[MyClaim]
  def takeManageWork(forestId: ForestId, limit: Int, nowMillis: Long): List[ManageJob]
  def manageAbandoned(forestId: ForestId, dispatchedThroughMillis: Long,
                      limit: Int): List[ManageJob]
  def settleManage(forestId: ForestId, actor: ActorId, commandId: CommandId,
                   conversationId: ConversationId, expectedAttempt: Long,
                   outcome: ManageSettleOutcome, nowMillis: Long): ManageSettleReply
  def close(): Unit
```

Method names are family-prefixed (`submitManage`/`manageReceipt`/`takeManageWork`/
`manageAbandoned`/`settleManage`) to resolve the review collision with
`CreationStore.{takeWork, abandoned}` when both algebras are mixed into one server
implementation.

## 2. Management semantics (normative; mirrored byte-for-byte by both interpreters)

### 2.0 Grants and the feature switch

- The grant is the ACTUAL membership: `ManageDecision.manageAuthorized` requires a
  membership row for the SAME `(actor, workspaceId)` carrying BOTH `StoreGrant.Read` and
  `StoreGrant.Manage` (additive M4-A2 `StoreGrant` case; `Policy.eligibility` untouched).
- `ManageConfig` is an INDEPENDENT feature switch enforced at the server/worker boundary
  (default disabled, fail-closed; synthetic injection enabled). A disabled feature refuses
  every request with `Unavailable` before any reservation. It is never a grant source.

### 2.1 `submitManage(request, now)` — validate, reserve, decide per target, queue jobs

One transaction (PG lock order §3; memory: the single store lock):

1. `ManageRequest.validate` FIRST — `ManageRequestError` before anything is reserved. The
   WIRE layer additionally refuses batches above `Management.MaxWireBatchTargets` (32) at
   the frame boundary.
2. Serialize on the shared command key `(forest, actor, commandId)` — the SAME key space as
   claims, creations and explanations (§3). A claim/creation/explanation receipt or a
   management receipt with different input (different action, different target list, or a
   different ORDER) is `CommandIdReuse`, no state change. A management receipt with
   IDENTICAL input replays the recorded reply after per-target access re-check (§2.4);
   nothing mutates.
3. For each target, in request order: lock the conversation row (`SELECT … FOR UPDATE`),
   compute the `ManageFacts` (durable `ManageState`; top-level eligibility from the node
   tree — hidden ancestors never block and never leak; cascade cleanliness — no descendant
   resolves to another owner's conversation; `inFlight` — a job in `Dispatched`/`Uncertain`
   for this conversation), recheck grants under the same transaction, then run
   `ManageDecision.decide`.
4. Persist together: queued jobs (one per `Accepted` target; `Noop` queues NOTHING),
   audit rows and the receipt. `submitManage` itself writes NO journal row and advances NO
   head: the public projection changes only when the worker settles the job (same
   discipline as pending creations).

### 2.2 The per-target decision order (first applicable condition wins)

| # | Condition | Reply | Effect |
|---|---|---|---|
| 1 | no membership / no Read / no Manage | `Unavailable` | none — never identifies owner or job |
| 2 | conversation hidden | `Unavailable` | none — no hidden leak |
| 3 | Archive of a `Deleted` conversation | `Ineligible(rev)` | none — tombstone is terminal |
| 4 | not owned by the actor | `NotOwner(rev)` | none — no owner identity disclosed |
| 5 | pinned `observedRev` ≠ current `claim_rev` | `Conflict(freshRev)` | none — explicit re-pin required; never a silent refresh, never an auto-retry |
| 6 | a job is `Dispatched`/`Uncertain` on this conversation | `Blocked` | none — no revision disclosed |
| 7 | not top-level, or cascade would cross owners | `Ineligible(rev)` | none |
| 8 | already in the target state (`Archived`+Archive, `Deleted`+Delete) | `Noop(rev)` | none — idempotent repeat, no job |
| 9 | otherwise | `Accepted(rev)` | job queued; effect at settle |

Ownership and revision are decided BEFORE the in-flight block: a non-owner never learns
that a job is in flight on someone else's conversation (pinned in `ManagementSpec`).

### 2.3 Effects, tombstones, and the no-auto-release rule

- `ManageEffect.Archive`: `archived = true`, history hidden (legacy `hidden_history`:
  any non-active managed action hides the history), `ManageState = Archived`. Ownership and
  `claim_rev` are PRESERVED.
- `ManageEffect.Delete`: terminal tombstone — `hidden = true`, `ManageState = Deleted`.
  The tombstone PRESERVES `owner_id` and `claim_rev` exactly (plan §3.3). Delete of an
  `Archived` conversation is a real transition; Archive of a `Deleted` one is refused
  (§2.2 #3).
- Management NEVER auto-releases and NEVER advances `claim_rev`: the pure effect enum has
  no ownership/revision variant. The owner releases explicitly through the claim family;
  an archived row stays releasable by its owner (the existing claim policy allows owner
  release while archived).
- Journal/head at settle: `op = "archive"` / `op = "delete"`, `revBefore = revAfter =` the
  preserved revision, `ownerAfter` = the preserved owner, committed together with the
  `forest_head` increment and the wake-up (the M1/M2 atomic contract, same lock order).

### 2.4 Receipt replay and lookup re-authorisation

`manageReceipt(actor, forestId, commandId)` and an identical-input `submitManage` replay
both re-authorise PER TARGET (grants + current job state): a target whose workspace access
(Read+Manage membership) was lost answers `Unavailable` with `jobState = None` in the
replayed reply — the recorded outcome of a revoked target is never disclosed. Accessible
targets carry their RE-AUTHORISED current `jobState`; targets with no job default to
`None`. Everything else replays verbatim with `replayed = true`. A historical receipt can
settle a pending command but never overwrites a newer owner badge (M1 rule, unchanged).

A HIDDEN row is re-disclosed ONLY via two SCOPED exceptions (M4-C3; both interpreters
identical — `MemoryStore.replayManageReceipt` / `PgStore.receiptHiddenExceptionPG`):

1. **Owner-archive (M4-D2/S1)**: the requester's OWN conversation archived by a TRUSTED
   Archive record (store-level `Archived` or the observer ingest record) keeps the accepted
   command — incl. the applied job state — visible to the owner's CURRENT Read+Manage. Never
   after an owner release (the owner check fails once ownership is gone), never for a generic
   hidden row, never for a foreign owner.
2. **Applied-delete (integration)**: the requester may learn their OWN applied delete ONLY
   via the EXACT original accepted Delete receipt — matching requester command+target+
   revision, a terminal `Applied` manage job at the same revision, and the same preserved
   owner revision on the trusted `Deleted` tombstone (current Read+Manage still required) —
   so the UI never reports hidden after confirmation without the applied job status. The
   tombstone itself is NEVER disclosed (no MyClaims/read/label/history), fresh submissions
   for a hidden deleted target answer `Unavailable` for EITHER action, and unknown/foreign
   ids plus generic hidden targets stay strictly opaque.

Receipt lookups and replays are READ-ONLY: they never increase job counts, audit rows,
journal entries or the head, and never create effects.

### 2.5 Worker protocol — guard at acceptance AND again immediately before dispatch

- `takeManageWork(forestId, limit, now)`: bounded `1..128`, `ORDER BY queuedAt,
  conversationId`; PG `FOR UPDATE SKIP LOCKED`. **Every guard is rechecked just before the
  effect is handed out** (grants, ownership, pinned revision, lifecycle, top-level,
  cascade, hidden), serialized against committed revokes (locked grant reads, M3 §2.4
  discipline). A job whose guards no longer hold is CANCELLED in this transaction (state
  `Cancelled`, reason `accessRevoked`, audited) and NOT returned. Cancelled work never
  reaches the adapter. Returned jobs are marked `Dispatched`, `attempt + 1`,
  `dispatchedAt = now`; the attempt number is the CAS token for `settleManage`. The
  external effect happens OUTSIDE the store transaction.
- **Transfer blocking**: while a target's job is `Dispatched` or `Uncertain`, the claim
  family must answer `Blocked` for that conversation — interpreters fold
  `Eligibility.PendingProtectedAction` into `Policy.eligibility` from the job table
  (PROPOSED integration change §5.3; the enum case and the `Decision.decide` mapping
  already exist). Queued work does not block.
- `manageAbandoned(forestId, dispatchedThroughMillis, limit)`: bounded, indexed,
  READ-ONLY recovery of `Dispatched`/`Uncertain` jobs at/before the threshold, ordered by
  dispatch age then conversation id, returning the ALREADY-ASSIGNED attempt tokens (the M3
  `abandoned` discipline). The worker re-queries the adapter by conversation id and settles
  the real outcome. **Transfers of the target stay BLOCKED while these jobs are
  unresolved** — an abandoned dispatch is never silently retried and never silently dropped.
- `settleManage(forestId, actor, commandId, conversationId, expectedAttempt, outcome,
  now)`:
  - CAS key `(forestId, actor, commandId, conversationId, expectedAttempt)`; attempts are
    monotonic per job and terminal states absorb (`Applied`/`Cancelled`), with no re-queue
    and no attempt reset — an old token can never re-match a newer dispatch (no ABA).
  - `Unknown` when no job matches the key in this forest.
  - `Stale` (no state change) when the job is not `Dispatched` with the exact attempt token,
    or it is already terminal (a delayed/duplicate settle can never overwrite a newer
    outcome — the M1 stale-receipt rule).
  - `Applied`: CAS the job `Dispatched → Applied`, then in the SAME transaction persist the
    `ManageEffect` (§2.3), audit, journal + head + wake-up. Exactly once.
  - `Rejected(reason)`: job terminal `Cancelled` with the reason; no effect, no journal.
    There is NO retry channel — a corrected attempt is a NEW explicit command, always
    allowed.
  - `Uncertain(reason)`: job state `Uncertain` — transfers stay blocked; the outcome is
    recoverable via `manageAbandoned` + adapter lookup + a guarded re-settle (the same
    attempt CAS). Never invent a second effect.

### 2.6 `myClaims(actor, forestId, afterConversationId, limit)` — minimal, paginated

Returns `MyClaim` entries for conversations the actor OWNS: ACTIVE + ARCHIVED only (no
deleted disclosures — tombstones exist as storage facts only; no hidden live entries),
requires Read access, bounded keyset pagination (`Management.MaxMyClaimsPage` = 100)
ordered by conversation id ASCENDING, strictly AFTER `afterConversationId` (the last
delivered id; `None` starts from the beginning; never an offset). The entry carries NO
history, evidence or workspace internals. The only offered follow-up action on an archived
row is an explicit owner Release through the claim family.

## 3. Shared command-key discipline (unchanged from M3 §3, extended)

`receipts` (claims), `creations`/`creation_refusals` (M3), the management receipts and the
explanation receipts share the `(forest_id, actor_id, command_id)` key space: any family
rejects another family's receipt under the same key with `CommandIdReuse` (no state change),
and every family refuses a different input under its own key with `CommandIdReuse`.
Uniqueness is GLOBAL per actor+forest across ALL command families, enforced by the database
(PG: explicit in-transaction checks under the advisory command lock; memory: the single
store lock). Fingerprint prefixes (`manage|`, `explain|`, `plant|`, claim shape) keep the
durable recorded forms disjoint; replays compare EXACT stored fields.

**Proposed PG lock order for management transactions** (mirrors M3 §2.7, card §5):
advisory command lock `(forest|actor, commandId)` → forest TOPOLOGY lock (`lockTopology`,
because eligibility reads the node tree) → conversation rows `FOR UPDATE` in conversation-id
order → membership grant rows `FOR UPDATE` → forest head LAST. Memory: everything under the
single store lock. The claim fast path stays UNCHANGED (no topology lock on `submit`).

## 4. Explanation algebra (`darkforest.core.management.Explanation`, pure, JVM+JS-safe)

The configured, request-only failure-explanation capability. Legacy behaviour source read
for semantics only (`history_explanations.py`: on-demand jobs, pending/ready/failed,
transcript evidence, external socket); the rewrite makes it **intentionally configured,
request-only, bounded and synthetic** — no automatic external action anywhere.

```scala
object ExplanationBounds:   // hard ceilings every injected config must respect
  val MaxSummaryChars = 4096; val MaxWarnings = 256; val MaxWarningChars = 4096
  val MaxEvidenceItems = 64; val MaxEvidenceChars = 65536; val MaxTotalChars = 65536

final case class ExplanationConfig(
    enabled: Boolean = false,          // DEFAULT DISABLED (fail-closed)
    maxSummaryChars: Int = 1024, maxWarnings: Int = 32, maxWarningChars: Int = 512,
    maxEvidenceItems: Int = 8, maxEvidenceChars: Int = 2048, maxTotalChars: Int = 4096)
object ExplanationConfig:
  val Synthetic   // the EXPLICIT injected synthetic switch: enabled, bounds above
  val Disabled    // = ExplanationConfig() — the default
  def validate(config): Unit   // ExplanationConfigError outside 1..hard ceiling

object ExplanationEventSeq:
  val MaxLength = 18
  def isValid(value: String): Boolean
  //   the OPAQUE DECIMAL node_events.seq shape: digits only, 1..18 chars, no leading zeros.
  //   NEVER a raw producer event id; the value stays opaque to the core (never parsed).

final case class ExplanationRequest(
    forestId: ForestId, actor: ActorId, commandId: CommandId,
    conversationId: ConversationId, nodeId: NodeId, eventSeq: EventId)
// eventSeq WRAPS the opaque decimal seq; nodeId disambiguates it (the memory interpreter's
// seq is per-node). validate: ExplanationRequestError on empty node/conversation ids or a
// non-canonical seq. Fingerprint: "explain|<len>:<conv>|<len>:<node>|<len>:<seq>".

final case class ExplanationFacts(
    conversationExists: Boolean, conversationVisible: Boolean,
    eventExists: Boolean, eventInConversation: Boolean, eventIsFailure: Boolean)
// eventIsFailure: a FAILED OUTCOME or a TOOL ERROR (ExplanationGuards.diagnosticKind maps
// the ingest kinds — ToolError / ToolDiagnostic / Outcome — the interpreter refines Outcome
// to an actual failure).

enum ExplanationRefusal:  // wire: disabled / unauthorized / conversationUnavailable /
  case Disabled; case Unauthorized; case ConversationUnavailable   // eventNotFound /
  case EventNotFound; case EventMismatch; case NotAFailure         // eventMismatch / notAFailure

enum ExplanationState: case Pending; case Dispatched; case Ready; case Failed
object ExplanationState: def isTerminal   // Ready | Failed exactly (absorbing; no ABA)

final case class ExplanationEvidence(eventId: EventId, excerpt: String)
final case class ExplanationReport(summary: String, warnings: List[String],
                                   evidence: List[ExplanationEvidence])
object ExplanationReport:
  def totalChars(report): Int   // summary + warnings + evidence excerpts
  def check(report, config): Unit   // ExplanationBoundError over ANY bound — summary, warning
  //   count, PER-WARNING chars, evidence item count, per-excerpt chars, TOTAL text — never
  //   truncated, never stored whole; settle records a bounded Failed.

enum DiagnosticKind: case ToolError; case ToolDiagnostic; case FailedOutcome
// wire: toolError / toolDiagnostic / failedOutcome
final case class ExplanationDiagnostic(
    kind: DiagnosticKind,
    activity: Option[String], state: Option[String], step: Option[String],
    operation: Option[String], phase: Option[String])
// SAFE CLOSED PUBLIC diagnostic detail on the dispatch job (legacy discipline: "the selected
// Forest signal, never the whole node record" — the same five optional fields). Every field
// bounded (ExplanationDiagnostic.MaxFieldChars = 256, validate()); NO raw user data, NO
// producer payloads, NO credentials, ever. Feeds the deterministic SYNTHETIC explanation.

final case class ExplanationView(
    forestId: ForestId, commandId: CommandId, conversationId: ConversationId,
    nodeId: NodeId, eventSeq: EventId, requestedBy: ActorId, state: ExplanationState,
    createdAt: Long, updatedAt: Long, attempt: Long,
    reason: Option[String], report: Option[ExplanationReport])

final case class ExplanationJob(
    forestId: ForestId, commandId: CommandId, conversationId: ConversationId,
    nodeId: NodeId, eventSeq: EventId, requestedBy: ActorId, attempt: Long,
    createdAt: Long, dispatchedAt: Option[Long], diagnostic: ExplanationDiagnostic)
// Jobs carry the commandId + requester; settle CAS key (forestId, actor, commandId,
// attempt) — monotonic attempts, absorbing terminal states (no ABA).

enum ExplanationSettleOutcome: case Ready(report: ExplanationReport); case Failed(reason: String)
enum ExplanationSettleReply: case Settled(state: ExplanationState); case Stale; case Unknown

object ExplanationGuards:
  def diagnosticKind(kind: EventKind): Option[DiagnosticKind]
  //   ToolError→ToolError, ToolDiagnostic→ToolDiagnostic, Outcome→FailedOutcome, else None
  def failureSignalKind(kind: EventKind): Boolean
  def decide(config, membership, facts): Option[ExplanationRefusal]
  //   first applicable: disabled → unauthorized (Read membership) → conversationUnavailable
  //   (missing OR not visible) → eventNotFound → eventMismatch → notAFailure → None
  def validateTakeLimit(limit: Int): Int   // 1..Explanation.MaxTakeBatch (128)

object Explanation:
  val MaxTakeBatch = 128
  val BoundsExceededReason = "reportBoundsExceeded"
  val AccessRevokedReason = "accessRevoked"

enum ExplanationViewOrRefusal:
  case Job(view: ExplanationView)
  case Refused(refusal: ExplanationRefusal, replayed: Boolean)

trait ExplanationStore extends AutoCloseable:
  def requestExplanation(request: ExplanationRequest, nowMillis: Long): ExplanationViewOrRefusal
  def explanationStatus(actor: ActorId, forestId: ForestId,
                        commandId: CommandId): Option[ExplanationView]
  def takeExplanationWork(forestId: ForestId, limit: Int, nowMillis: Long): List[ExplanationJob]
  def explanationAbandoned(forestId: ForestId, dispatchedThroughMillis: Long,
                           limit: Int): List[ExplanationJob]
  def settleExplanation(forestId: ForestId, actor: ActorId, commandId: CommandId,
                        expectedAttempt: Long, outcome: ExplanationSettleOutcome,
                        nowMillis: Long): ExplanationSettleReply
  def close(): Unit
```

Semantics (normative):

1. **Configured**: the DEFAULT config is disabled (fail-closed); `ExplanationConfig.
   Synthetic` is the explicit synthetic injection. A disabled config refuses EVERY request
   with a private refusal receipt (idempotent, re-authorised on replay) — disabled wins
   over every other guard.
2. **Request-only**: a job exists ONLY after an explicit `requestExplanation`. There is NO
   retry method and nothing schedules, polls or auto-retries — a corrected attempt is
   ALWAYS a new explicit command (new command ID), which is always allowed. The worker
   driver pulls bounded work via `takeExplanationWork` and settles via `settleExplanation`;
   the store performs NO external action itself and there is NO inference, network or model
   download anywhere in this algebra — synthetic adapters only.
3. **Guards at acceptance AND dispatch**: `ExplanationGuards.decide` runs at
   `requestExplanation` (conversation must exist and be VISIBLE — hidden conversations and
   deleted tombstones are never explainable: no hidden leak; the `(nodeId, eventSeq)` event
   must exist, belong to THIS conversation — no cross-conversation evidence leak — and
   carry a failure signal: failed outcome or tool error) and is RE-RUN immediately before
   dispatch in `takeExplanationWork`; a job whose guards no longer hold is cancelled
   (`Failed`, reason `accessRevoked`, audited) and never dispatched. `explanationStatus`
   (actor+forest+COMMAND ID) re-authorises per call; `None` never leaks a state, report or
   revision.
4. **Bounded visible evidence**: `Ready` reports are bound-checked at `settleExplanation`
   against the injected config (summary, warning count, per-warning chars, evidence item
   count, per-excerpt chars, TOTAL text); an over-bounded report is recorded as a bounded
   `Failed` (reason `reportBoundsExceeded`) — never silently truncated, never stored whole.
5. **CAS discipline**: `Stale` on wrong attempt or terminal job, `Unknown` on missing
   job; `explanationAbandoned` is read-only recovery of dispatched jobs with the
   already-assigned attempt tokens; exactly one effect per dispatch; monotonic attempts and
   absorbing terminal states rule out ABA re-matches.
6. Receipts share the global `(forest, actor, commandId)` key space (§3); refusals are
   reserved as PRIVATE refusal receipts, so the same input after a grant never silently
   becomes a job.

## 5. Proposed integration changes (NOT made here beyond the additive StoreGrant case)

1. **`StoreGrant.Manage`** — DONE (additive, this assignment): `Policy.scala` enum extended
   `case Read, Claim, Plant, Manage`. NO M1 policy logic changed (`Policy.eligibility`
   untouched); the screen-side `WorkspaceV1.Grant` mapping and membership-grant wire/persistence
   for the new case are separate later integrations (PgStore `StoreGrant.valueOf` already
   round-trips by name; the DB permission CHECK constraint must be widened by the migration).
2. **Wire frames** (`wire/`, owned elsewhere): management outcome keys
   (`accepted/noop/unavailable/notOwner/conflict/blocked/ineligible`), manage-action/state/
   job-state keys, `ManageResult.jobState`, explanation refusal/state/diagnostic keys, the
   minimal `MyClaim` entry. Encode 64-bit revisions losslessly; validate untrusted values
   with the core constructors above; enforce `Management.MaxWireBatchTargets` (32) at the
   frame boundary.
3. **Claim-family in-flight folding** (`Policy.eligibility` interpreters): pass
   `Eligibility.PendingProtectedAction` when a management job for the target is
   `Dispatched`/`Uncertain` (the enum case and the `Decision.decide` mapping already exist;
   no Stainless surface change).
4. **Migration** (postgres, owned elsewhere): a proposed new version (e.g.
   `V9__management`, number pending the migration owner) adding `managed_state`
   (`conversation_id` PK, `action`, `state ∈ {live,archived,deleted}`, audit columns),
   `manage_jobs` (unique `(forest_id, actor_id, command_id, conversation_id)`,
   state/dispatch CHECKs, `attempts >= 0`, indexes `(forest_id, state, queued_at)` and
   `(forest_id, state, dispatched_at)`), `manage_receipts`/`manage_refusals` and the
   explanation tables (`explanation_jobs` unique `(forest_id, actor_id, command_id)`,
   `explanation_refusals`, same key-space checks as M3 §6). Widen the membership permission
   CHECK to include `Manage`. Additive only; seed reset list extended.
5. **Journal ops**: `"archive"` / `"delete"` join the existing op vocabulary; the M1/M2
   head+journal+wake-up contract is unchanged.
6. **Server/worker driver** (`server/`, later milestone): WS command/result frames mapping
   `ManageRequest`/`ManageReply` and the explanation request/status; the worker pulls
   `takeManageWork`/`takeExplanationWork`, calls the synthetic management adapter and the
   synthetic explanation adapter (fed the safe closed `ExplanationDiagnostic`) OUTSIDE
   transactions, and settles. No leases anywhere.

## 6. Boundary review card (research template; rewrite plan §3)

Success path: owner pins `(conversation, rev)` → `submitManage` accepts per target (guarded) →
worker `takeManageWork` (guards RECHECKED, serialized against revokes) → external effect
outside the transaction → `settleManage Applied` → archive hides history / delete writes the
terminal tombstone (owner+rev preserved), audited, journalled, head advanced, wake-up sent —
all atomically. Transfer of the target was blocked while the job was dispatched/uncertain.

| # | Boundary condition | Expected reply / effect | Verified by (future run) |
|---|---|---|---|
| 1 | Owner, fresh pin, live top-level target, archive | `Accepted(rev)` + `jobState = Some(Queued)`; NO journal/head yet | MemoryManageSpec; PgManageSpec |
| 2 | Same, delete of an archived row | `Accepted(rev)`; settle applies the Delete effect | both specs |
| 3 | Reader (no Manage) / no membership / hidden target / feature switch disabled | `Unavailable`; no owner, job or revision detail | both specs |
| 4 | Non-owner (or unowned target) with a valid pin | `NotOwner(rev)`; no owner identity disclosed | both specs |
| 5 | Stale pin by the owner | `Conflict(freshRev)`; explicit re-pin required; never auto-retried | both specs + core spec |
| 6 | Job dispatched/uncertain in flight; claim/release attempted | claim family answers `Blocked` (PendingProtectedAction folding) | PgManageSpec race; claim specs |
| 7 | Same, but the actor is a non-owner | `NotOwner` decided BEFORE the block (no job disclosure) | core ManagementSpec (order pinned) |
| 8 | Non-top-level target / cascade crossing another owner | `Ineligible(rev)`; no cross-owner effect | both specs |
| 9 | Repeat archive of an archived row | `Noop(rev)`; NO job, NO effect (legacy success shape) | both specs |
| 10 | Archive of a deleted tombstone | `Ineligible(rev)`; terminal | both specs |
| 11 | Empty / >1000 / negative-rev / duplicate-id batch | `ManageRequestError` before any reservation; >32 refused at the WIRE frame boundary | both specs + core spec |
| 12 | Command ID reused with different input or another family | `CommandIdReuse`; nothing changes | both specs |
| 13 | Identical-input replay after a per-target grant revoke | recorded reply with `Unavailable` + `jobState = None` for the revoked target; `replayed = true` | both specs |
| 14 | `takeManageWork` after guards revoked (serialized against committed revokes) | job CANCELLED (`accessRevoked`), never dispatched | both specs; PG revoke-race test |
| 15 | Two workers `takeManageWork` concurrently | each job handed out exactly once | PgManageSpec race |
| 16 | Abandoned dispatch (take, no settle), then recovery | `manageAbandoned` rediscovery (read-only); duplicate settle `Stale`; transfers stay blocked until resolved; no ABA re-match (monotonic attempts, absorbing terminal states) | both specs |
| 17 | `settleManage` wrong attempt / terminal / unknown key | `Stale` / `Stale` / `Unknown`; no state change | both specs |
| 18 | `settleManage Applied` twice (duplicate delivery) | first commits effect+audit+journal+head+notify; second `Stale` — exactly once | both specs |
| 19 | `settleManage Rejected` | job terminal cancelled; NO effect, NO journal; corrected attempt needs a NEW explicit command | both specs |
| 20 | `settleManage Uncertain` | job uncertain; transfers blocked; recoverable by lookup + guarded re-settle | both specs |
| 21 | Archive effect | history hidden; owner/rev preserved; MyClaims shows `Archived`; explicit owner Release still works via the claim family | both specs |
| 22 | Delete effect | terminal tombstone; owner/rev PRESERVED in storage; MyClaims shows NOTHING (no deleted disclosures) | both specs |
| 23 | `myClaims` | own active+archived only, keyset-paginated by conversation id, bounded; never history/evidence/other actors/hidden/deleted | both specs + core spec |
| 24 | Explanation request with the default (disabled) config | `Refused(Disabled, …)` + private refusal receipt; disabled wins over every other guard | both specs + core spec |
| 25 | Explanation request: unauthorized / hidden conversation / missing event / wrong conversation / non-failure event | the matching typed refusal; private receipt; no job | both specs |
| 26 | Explanation request with a raw producer id or a leading-zero seq as eventSeq | `ExplanationRequestError` (opaque decimal seq only) | core spec + both specs |
| 27 | Explanation dispatch after guards revoked | job cancelled (`accessRevoked`), never dispatched | both specs |
| 28 | Explanation settle with an over-bounded report (any bound incl. TOTAL) | bounded `Failed` (`reportBoundsExceeded`); never truncated, never stored whole | both specs + core spec |
| 29 | Explanation `explanationStatus` after access loss / for another actor's command | `None` — no state, report or revision leak | both specs |
| 30 | A second explicit command for the same event after a failure | allowed (new command ID, new job); NO retry channel exists | both specs |
| 31 | No automatic external action anywhere (management or explanation) | the store performs no network/inference; workers pull explicitly; no scheduler exists | both specs (call inventories) |

Surprising sequences pinned by the pure specs: ownership decided before the in-flight block;
`EventNotFound` before `EventMismatch`; disabled before unauthorized; delete-of-archived is
a real transition while delete-of-deleted is a Noop; reordered batches are reuse violations;
individually-bounded report pieces can still overflow the TOTAL cap; hidden and deleted rows
never appear in My-claims.

All writers: `submitManage` (jobs+receipts+audit), `takeManageWork` (dispatch marks +
cancellations), `settleManage` (effects + journal + head), `requestExplanation`/
`takeExplanationWork`/`settleExplanation` (explanations), the claim family (unchanged —
management never writes ownership/rev), the ingest writer (unchanged — run telemetry never
touches `claim_rev`, M1 rule). Facts trusted from adapters: the settle outcome of the
external effect (recovered via `manageAbandoned`/`explanationAbandoned` + lookup when
uncertain). Promise checks: per-target decision order and effect mapping are pure and
shared; CAS keys with monotonic attempts admit exactly one effect per dispatch (no ABA);
receipts are re-authorised per target/command.

## 7. Test inventory (written; NOT executed in these static slots)

Shared pure specs (run under `coreJVM/test` and `coreJS/test` once a build slot is granted;
the gate-compatible entry point is the unfiltered root test via `./verify laws`):

- `core/src/test/scala/darkforest/core/ManagementSpec.scala` — 22 tests:
  batch validation (size/revision/duplicates), wire-vs-core bounds (32/1000), fingerprint
  collision-freedom and family-disjointness, replay matching (order-sensitive), the ACTUAL
  Read+Manage same-membership grant fold, the independent feature switch (default disabled),
  the full per-target decision order (13 pinned cases incl. the order pins), the effect
  mapping (no rev/ownership effect ever), My-claims minimality (active+archived only; no
  hidden/deleted disclosures), keyset pagination (order, cursor, bound), job-state
  transfer-blocking exactness, wire-key round-trips, take/myClaims limit bounds, reply
  ordering with `jobState` defaulting.
- `core/src/test/scala/darkforest/core/management/ExplanationSpec.scala` — 16 tests:
  default-disabled config + explicit synthetic injection, config bound validation, the
  opaque decimal seq shape (raw producer ids and leading zeros refused), node-disambiguated
  collision-free fingerprint, the guard fold (allowed path, disabled-wins, access,
  conversation visibility, event ordering pins), the failure-signal kind map (failed
  outcome + tool errors; healthy kinds carry none), the safe closed diagnostic record
  (bounds, wire keys), report bound enforcement (every cap incl. per-warning chars and the
  TOTAL; exact-boundary pass), state/refusal/diagnostic wire round-trips and terminality,
  take-limit bounds, view/job shapes.

Gate compliance: no test description uses the forbidden gate words (checked by grep over
all new files in the writing slots); no test is conditional or environment-dependent.

Interpreter specs (`MemoryManageSpec`, `PgManageSpec`, explanation equivalents) belong to
the split store assignments and must mirror the §6 table; the PG lifecycle tests
(`tools/engine/pg-lifecycle.sh`) gate the postgres interpreter runs.

## 8. Risks / open items (recorded, not blockers)

- `StoreGrant.Manage` is added to the enum, but the membership-grant PERSISTENCE/WIRE and
  the screen Grant mapping do not carry it yet; until the migration (§5.4) widens the
  permission CHECK, no row can hold `Manage` in PG. The pure fold is ready either way.
- Top-level and cascade facts require node-tree queries the store owns; the algebra keeps
  them as interpreter-computed facts (the `Eligibility` precedent) so the pure decision
  stays total and testable.
- `Blocked` disclosure: a Manage-granted non-owner can learn that SOME job is in flight on
  a conversation (no revision, no owner). Accepted as within the manage role's scope; the
  ownership-before-block order keeps it from leaking across owners.
- Legacy parity deviations (deliberate, typed): duplicate target ids in one batch are
  refused instead of silently deduped; explanations are configured/request-only/bounded
  instead of auto-scheduled with external sockets; no retry channel anywhere; event
  identity is the opaque internal seq, never the producer id.
- No leases, no time-based expiry, no automatic release anywhere (plan §3 confirmed rule).
- Build status: both slots were STATIC ONLY (no sbt/test/compile). A future build slot must
  run the shared specs above before the store interpreters are accepted; results are
  recorded per the contract's unfiltered-root-test rule.