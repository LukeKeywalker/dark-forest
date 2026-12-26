package darkforest.core

/**
 * The Management algebra (rewrite plan §3: "Management — `Archive(targets)`, `Delete(targets)`:
 * Preserve top-level eligibility and per-target results. The actor must own each target and
 * supply its observed claim revision. Check the action grant before accepting a job.").
 *
 * Pure domain vocabulary shared by BOTH production interpreters (`darkforest.memory.MemoryStore`
 * and `darkforest.postgres.PgStore`) and by the WS/worker dispatch path. Normative spec +
 * boundary review card: `tools/engine/m4-management.md` (M4-A2 finalized). The companion
 * explanation algebra (configured, request-only failure explanations) lives in
 * `darkforest.core.management.Explanation`.
 *
 * JVM+JS-safe: only Scala-runtime constructs (no `java.*`, no third-party deps), like the rest
 * of `core`. NOT part of the Stainless-verified surface (same standing as `Policy.scala` /
 * `Creation.scala`); it uses `Option` where it aids clarity.
 *
 * Key invariants (enforced by the interpreters, pinned here in the vocabulary):
 *   - EVERY target is an independent decision: the actor must OWN the target conversation and
 *     pin the revision they observed (`ManageTarget.observedRev`); a stale pin is a
 *     [[ManageOutcome.Conflict]] carrying a FRESH authorized revision — never a silent refresh
 *     and never a retry with a refreshed revision.
 *   - Acceptance is guarded TWICE: once when the job is accepted (`submitManage`) and again
 *     immediately before the effect is dispatched (`takeManageWork`). A guard failure at
 *     dispatch cancels the job in the dequeue transaction; cancelled work never reaches the
 *     external adapter.
 *   - Transfers are BLOCKED while a target's job is dispatched or uncertain
 *     ([[ManageFacts.inFlight]] ⇒ the claim family answers `Blocked` via
 *     `Eligibility.PendingProtectedAction`); queued (not yet dispatched) work does not block.
 *   - Management NEVER auto-releases and NEVER advances `claim_rev`: effects are
 *     [[ManageEffect.Archive]] / [[ManageEffect.Delete]] only. Terminal tombstones
 *     ([[ManageState.Deleted]]) PRESERVE owner and revision at the storage layer; they are
 *     NEVER disclosed through `myClaims` (owner-visible claims are active + archived only,
 *     with Read access, no hidden live entries).
 *   - Settle CAS keys include actor + commandId + conversation + attempt, and attempts are
 *     MONOTONIC per job with terminal states absorbing (no re-queue, no reset): an old
 *     settle token can never re-match a newer dispatch (no ABA).
 *   - Command IDs are globally unique per `(forest, actor)` across ALL command families
 *     (claims, creations, management, explanations and refusal receipts share the receipt key
 *     space; violations are [[CommandIdReuse]]).
 *   - Grants: management requires ACTUAL `Read` + `Manage` grants on the SAME actor+workspace
 *     membership (`StoreGrant.Manage`, additive M4-A2). The [[ManageConfig]] feature switch is
 *     INDEPENDENT and is enforced at the server/worker boundary, never as a grant source.
 *   - Synthetic only: no real external actions are ever performed by the store itself.
 */

/** The two management actions. Wire keys: archive / delete. */
enum ManageAction:
  case Archive
  case Delete

object ManageAction:
  def wireKey(action: ManageAction): String = action match
    case Archive => "archive"
    case Delete  => "delete"

  def fromWireKey(key: String): ManageAction = key match
    case "archive" => Archive
    case "delete"  => Delete
    case other     => throw IllegalArgumentException(s"unknown manage action: $other")

/**
 * One pinned target: the conversation AND the exact claim revision the person observed when
 * they chose it. The viewport, filter and pagination state are NEVER part of a target
 * (plan §3: "The viewport, filter and pagination cursor never become write preconditions").
 */
final case class ManageTarget(conversationId: ConversationId, observedRev: Long)

/**
 * A batch management request bound to a unique `(forest, actor, commandId)` receipt key.
 * Targets are evaluated INDEPENDENTLY and in request order; one refusal never sinks the batch.
 *
 * Batch bounds: the CORE bound is [[ManageRequest.MaxBatchTargets]] (1000, the legacy
 * 1..1000 shape). The WIRE bound is [[Management.MaxWireBatchTargets]] (32): the WS layer must
 * refuse larger batches at the frame boundary so one frame can never carry an oversized
 * mutation payload; a legal core batch above the wire bound is only reachable server-side.
 */
final case class ManageRequest(
    forestId: ForestId,
    actor: ActorId,
    commandId: CommandId,
    action: ManageAction,
    targets: List[ManageTarget],
)

object ManageRequest:
  /** Core upper bound on one batch (mirrors the legacy 1..1000 bound,
   *  `darkforest/web/management.py`). */
  val MaxBatchTargets: Int = 1000

  /** Validate batch shape. Out-of-range input is a caller error ([[ManageRequestError]]),
   *  thrown BEFORE anything is reserved; duplicates of the SAME conversation are refused
   *  (same id twice — even with the same revision — is ambiguous batch input). */
  def validate(request: ManageRequest): Unit =
    if request.targets.isEmpty then
      throw ManageRequestError("manage batch is empty")
    if request.targets.length > MaxBatchTargets then
      throw ManageRequestError(s"manage batch above $MaxBatchTargets targets: ${request.targets.length}")
    request.targets.foreach { t =>
      if t.observedRev < 0 then
        throw ManageRequestError(s"negative observed revision for ${t.conversationId.value}: ${t.observedRev}")
    }
    val seen = scala.collection.mutable.Set.empty[String]
    request.targets.foreach { t =>
      if !seen.add(t.conversationId.value) then
        throw ManageRequestError(s"duplicate target in manage batch: ${t.conversationId.value}")
    }

  /**
   * Collision-free fingerprint of the manage input (length-prefixed segments, the
   * [[Plant.inputFingerprint]] discipline): action, target count, then per-target
   * `idLength:id|rev|`. The `manage|` prefix keeps it disjoint from the `plant|` /
   * `explain|` families; interpreters ALSO compare the EXACT stored fields on replay — the
   * fingerprint is only the durable recorded form.
   */
  def inputFingerprint(request: ManageRequest): String =
    val sb = new StringBuilder
    sb.append("manage|").append(ManageAction.wireKey(request.action))
    sb.append('|').append(request.targets.length).append('|')
    request.targets.foreach { t =>
      sb.append(t.conversationId.value.length).append(':')
      sb.append(t.conversationId.value).append('|')
      sb.append(t.observedRev).append('|')
    }
    sb.toString

  /** Exact-input equality for idempotency: same action AND the identical ordered target list
   *  (ids and revisions). Order is part of the input: a reordered batch under the same command
   *  ID is a reuse violation, never a silent re-ordering. */
  def matches(request: ManageRequest, action: ManageAction, targets: List[ManageTarget]): Boolean =
    request.action == action && request.targets == targets

/** Durable management state of one conversation. Wire keys: live / archived / deleted.
 *  `Deleted` is TERMINAL; the tombstone PRESERVES owner and claim_rev at the storage layer
 *  (plan §3.3) but is never disclosed through `myClaims`. */
enum ManageState:
  case Live
  case Archived
  case Deleted

object ManageState:
  def wireKey(state: ManageState): String = state match
    case Live     => "live"
    case Archived => "archived"
    case Deleted  => "deleted"

  def fromWireKey(key: String): ManageState = key match
    case "live"     => Live
    case "archived" => Archived
    case "deleted"  => Deleted
    case other      => throw IllegalArgumentException(s"unknown manage state: $other")

/**
 * Facts the interpreter computes about the target row and its neighbourhood BEFORE calling
 * [[ManageDecision.decide]] (same discipline as the claim family's [[Eligibility]] fold —
 * the pure decision consumes facts instead of re-deriving them, keeping it total):
 *   - `manageState`  — current durable [[ManageState]] of the conversation.
 *   - `topLevel`     — the target is a TOP-LEVEL conversation (its root node has no visible
 *                      parent, or every ancestor resolves only through hidden conversations —
 *                      the legacy eligibility rule: hidden history never leaks and never
 *                      blocks).
 *   - `cascadeClean` — no descendant resolves to ANOTHER owner's conversation, so the effect
 *                      cannot cascade across owners (plan §3: "Reject cascades affecting
 *                      another owner's conversation").
 *   - `inFlight`     — a management job for this conversation is currently DISPATCHED or
 *                      UNCERTAIN. Transfers (claim/release) are blocked while this holds;
 *                      QUEUED work does not set it.
 */
final case class ManageFacts(
    manageState: ManageState,
    topLevel: Boolean,
    cascadeClean: Boolean,
    inFlight: Boolean,
)

object ManageFacts:
  /** The neutral baseline: a live, top-level, cascade-clean conversation with no job. */
  val Baseline: ManageFacts =
    ManageFacts(ManageState.Live, topLevel = true, cascadeClean = true, inFlight = false)

/**
 * The closed per-target reply vocabulary. Wire keys: accepted / noop / unavailable /
 * notOwner / conflict / blocked / ineligible.
 *   - `Accepted(rev)`            — job queued; the effect applies when the worker settles it.
 *   - `Noop(rev)`                — already in the target state; accepted WITHOUT a dispatch
 *                                  job (idempotent repeat, the legacy "prior action == action"
 *                                  success), no effect ever.
 *   - `Unavailable`              — missing, hidden or unauthorized; NEVER identifies an owner
 *                                  or a job.
 *   - `NotOwner(rev)`            — someone else owns it; no owner identity is disclosed.
 *   - `Conflict(rev)`            — the pinned revision is stale; `rev` is the FRESH observed
 *                                  revision (an explicit re-pin is required; never auto-retry).
 *   - `Blocked`                  — a job is dispatched/uncertain; carries no revision.
 *   - `Ineligible(rev)`          — lifecycle, top-level or cross-owner-cascade refusal.
 */
enum ManageOutcome:
  case Accepted(rev: Long)
  case Noop(rev: Long)
  case Unavailable
  case NotOwner(rev: Long)
  case Conflict(rev: Long)
  case Blocked
  case Ineligible(rev: Long)

object ManageOutcome:
  def wireKey(outcome: ManageOutcome): String = outcome match
    case Accepted(_)          => "accepted"
    case Noop(_)              => "noop"
    case Unavailable          => "unavailable"
    case NotOwner(_)          => "notOwner"
    case Conflict(_)          => "conflict"
    case Blocked              => "blocked"
    case Ineligible(_)        => "ineligible"

  /** The revision an outcome carries, if any (receipt/audit durable form; -1 when none). */
  def revision(outcome: ManageOutcome): Long = outcome match
    case Accepted(rev)       => rev
    case Noop(rev)           => rev
    case NotOwner(rev)       => rev
    case Conflict(rev)       => rev
    case Ineligible(rev)     => rev
    case Unavailable | Blocked => -1L

  /** True when the outcome queues a dispatch job (the only mutating replies). */
  def isAccepted(outcome: ManageOutcome): Boolean = outcome match
    case Accepted(_) => true
    case _           => false

/**
 * One per-target result, in request order. `jobState` is the CURRENT job state of the target,
 * re-authorised per target: `submitManage` fills it for the batch it just decided
 * (`Accepted` ⇒ `Some(Queued)`, everything else `None`); `manageReceipt` lookups refill it
 * from the durable job table under the same per-target access re-check, defaulting to `None`
 * when the target is inaccessible or holds no job. It never discloses a job the actor may not
 * see.
 */
final case class ManageResult(
    target: ManageTarget,
    outcome: ManageOutcome,
    jobState: Option[ManageJobState] = None,
)

/** The reply to a [[ManageRequest]] (also the durable replayable receipt form).
 *  `results` is ALWAYS in the request's target order — one result per unique target. */
final case class ManageReply(
    commandId: CommandId,
    action: ManageAction,
    replayed: Boolean,
    results: List[ManageResult],
)

/** The pure persistence effect of a management decision. Management NEVER changes ownership
 *  and NEVER advances `claim_rev` (no auto-release, tombstones preserve owner/rev). */
enum ManageEffect:
  case NoChange
  case Archive
  case Delete

/**
 * The independent MANAGEMENT FEATURE SWITCH, enforced at the server/worker boundary (a
 * disabled feature refuses every request with `Unavailable` before any reservation). It is
 * NOT a grant source: the grant itself is the ACTUAL `Read` + `Manage` membership
 * ([[ManageDecision.manageAuthorized]]). Default is disabled (fail-closed); the synthetic
 * injection enables it explicitly.
 */
final case class ManageConfig(enabled: Boolean = false)

object ManageConfig:
  /** The explicitly injected synthetic switch (spec m4-management.md). */
  val Synthetic: ManageConfig = ManageConfig(enabled = true)

  /** The fail-closed default: the feature is off for everyone. */
  val Disabled: ManageConfig = ManageConfig(enabled = false)

/** The actor's minimal "My claims" entry: ONLY their own ACTIVE or ARCHIVED conversations —
 *  deleted tombstones are never disclosed, hidden live entries never appear, and Read access
 *  is required. Archived entries stay readable minimally (history stays hidden); the ONLY
 *  follow-up action on an archived row is an explicit owner Release through the claim family
 *  (the claim policy already allows an owner to release while archived). Never carries
 *  history, evidence, other actors or workspace internals. */
final case class MyClaim(
    conversationId: ConversationId,
    workspaceId: WorkspaceId,
    owner: ActorId,
    claimRev: Long,
    state: MyClaimState,
)

/** Wire keys: active / archived. Deleted tombstones are NOT a claim state here (no
 *  disclosure); they exist only as durable storage facts. */
enum MyClaimState:
  case Active
  case Archived

object MyClaimState:
  def wireKey(state: MyClaimState): String = state match
    case Active   => "active"
    case Archived => "archived"

  def fromWireKey(key: String): MyClaimState = key match
    case "active"   => Active
    case "archived" => Archived
    case other      => throw IllegalArgumentException(s"unknown my-claim state: $other")

/** One dequeued unit of worker dispatch (the external management effect happens OUTSIDE the
 *  store transaction, like [[OutboxJob]] for creations). `attempt` is the CAS token for
 *  [[ManagementStore.settleManage]]; the settle key is
 *  `(forestId, actor, commandId, conversationId, attempt)` and attempts are monotonic per job
 *  (terminal states absorb — no re-queue, no reset — so no ABA re-match is possible). */
final case class ManageJob(
    forestId: ForestId,
    conversationId: ConversationId,
    /** The command owner — the ONLY actor whose guards were checked at acceptance. */
    actor: ActorId,
    action: ManageAction,
    commandId: CommandId,
    observedRev: Long,
    state: ManageJobState,
    /** The attempt number of the CURRENT dispatch — 0 while queued; monotonic per job. */
    attempt: Long,
    queuedAt: Long,
    dispatchedAt: Option[Long],
    /** Cancellation / settle reason, when terminal. */
    reason: Option[String],
)

/** Job lifecycle. Wire keys: queued / dispatched / uncertain / applied / cancelled.
 *  `Dispatched` and `Uncertain` BLOCK transfers of the target conversation; `Applied` and
 *  `Cancelled` are terminal (absorbing). */
enum ManageJobState:
  case Queued
  case Dispatched
  case Uncertain
  case Applied
  case Cancelled

object ManageJobState:
  def wireKey(state: ManageJobState): String = state match
    case Queued     => "queued"
    case Dispatched => "dispatched"
    case Uncertain  => "uncertain"
    case Applied    => "applied"
    case Cancelled  => "cancelled"

  def fromWireKey(key: String): ManageJobState = key match
    case "queued"     => Queued
    case "dispatched" => Dispatched
    case "uncertain"  => Uncertain
    case "applied"    => Applied
    case "cancelled"  => Cancelled
    case other        => throw IllegalArgumentException(s"unknown manage job state: $other")

  /** True while the target's transfer (claim/release) must stay blocked. */
  def blocksTransfer(state: ManageJobState): Boolean = state match
    case Dispatched | Uncertain => true
    case _                      => false

  def isTerminal(state: ManageJobState): Boolean = state match
    case Applied | Cancelled => true
    case _                   => false

/** The remote-effect outcome a worker reports after calling the management adapter. */
enum ManageSettleOutcome:
  case Applied
  case Rejected(reason: String)
  case Uncertain(reason: String)

/** Result of [[ManagementStore.settleManage]]: committed exactly once (carrying the applied
 *  action), stale (CAS guard), or unknown job. */
enum ManageSettleReply:
  case Applied(action: ManageAction)
  case Stale
  case Unknown

/** Thrown when a manage batch fails shape validation (empty, oversized, negative revision,
 *  duplicate target) — before anything is reserved. */
final class ManageRequestError(message: String)
    extends RuntimeException(s"invalid manage request: $message")

/** Shared management decision + policy helpers, defined ONCE for both interpreters. */
object ManageDecision:

  /**
   * Shared manage authorization (BOTH interpreters): the actor must hold an ACTUAL membership
   * in the conversation's workspace — the SAME `(actor, workspaceId)` pair — carrying BOTH the
   * `Read` AND the `Manage` grant. There is NO injected grant source: the [[ManageConfig]]
   * feature switch is independent and enforced at the server/worker boundary (a disabled
   * feature refuses everything with `Unavailable` before any reservation).
   */
  def manageAuthorized(
      membership: Option[Membership],
      actor: ActorId,
      workspaceId: WorkspaceId,
  ): Boolean =
    membership.exists { m =>
      m.actor == actor && m.workspaceId == workspaceId &&
        m.grants.contains(StoreGrant.Read) && m.grants.contains(StoreGrant.Manage)
    }

  /**
   * The pure per-target decision — "first applicable condition wins", mirroring the claim
   * family's order discipline:
   *   1. unauthorized (no membership / no Read / no Manage) -> Unavailable
   *   2. hidden conversation                                -> Unavailable (no leak)
   *   3. Archive of a DELETED conversation                  -> Ineligible (terminal)
   *   4. not owned by the actor                             -> NotOwner(fresh rev)
   *   5. pinned revision stale                              -> Conflict(fresh rev)
   *   6. job dispatched/uncertain in flight                 -> Blocked (no rev)
   *   7. not top-level, or cascade would cross owners       -> Ineligible(fresh rev)
   *   8. already in the target state                        -> Noop (no job, no effect)
   *   9. otherwise                                          -> Accepted (job queued)
   *
   * Total: every combination yields a [[ManageOutcome]]; [[ManageEffect]] gives the pure
   * persistence effect of an accepted decision.
   */
  def decide(
      state: ConversationState,
      actor: ActorId,
      action: ManageAction,
      target: ManageTarget,
      authorized: Boolean,
      facts: ManageFacts,
  ): ManageOutcome =
    if !authorized then ManageOutcome.Unavailable
    else if state.hidden then ManageOutcome.Unavailable
    else if action == ManageAction.Archive && facts.manageState == ManageState.Deleted then
      ManageOutcome.Ineligible(state.claimRev)
    else if state.ownership != Ownership.Owned(actor) then
      ManageOutcome.NotOwner(state.claimRev)
    else if target.observedRev != state.claimRev then
      // Stale pin: refuse with a FRESH authorized observation; never silently refresh.
      ManageOutcome.Conflict(state.claimRev)
    else if facts.inFlight then ManageOutcome.Blocked
    else if !facts.topLevel || !facts.cascadeClean then ManageOutcome.Ineligible(state.claimRev)
    else if action == ManageAction.Archive && facts.manageState == ManageState.Archived then
      ManageOutcome.Noop(state.claimRev)
    else if action == ManageAction.Delete && facts.manageState == ManageState.Deleted then
      ManageOutcome.Noop(state.claimRev)
    else ManageOutcome.Accepted(state.claimRev)

  /** The pure persistence effect of a decided outcome. Only [[ManageOutcome.Accepted]] ever
   *  changes state, and it never touches ownership or `claim_rev`. */
  def effect(action: ManageAction, prior: ManageState, outcome: ManageOutcome): ManageEffect =
    if !ManageOutcome.isAccepted(outcome) then ManageEffect.NoChange
    else action match
      case ManageAction.Archive =>
        if prior == ManageState.Live then ManageEffect.Archive else ManageEffect.NoChange
      case ManageAction.Delete =>
        if prior == ManageState.Live || prior == ManageState.Archived then
          ManageEffect.Delete
        else ManageEffect.NoChange

  /**
   * The actor's minimal "My claims" entry, or `None` when the row must NOT be disclosed:
   * another actor's conversation, a HIDDEN live entry, or a DELETED tombstone (no deleted
   * disclosures — owner/rev survive at the storage layer only). Active + archived rows of the
   * owner are the only visible claims.
   */
  def myClaim(
      actor: ActorId,
      state: ConversationState,
      manageState: ManageState,
  ): Option[MyClaim] =
    if state.hidden || manageState == ManageState.Deleted then None
    else state.ownership match
      case Ownership.Owned(by) if by == actor =>
        val claimState = manageState match
          case ManageState.Live     => MyClaimState.Active
          case ManageState.Archived => MyClaimState.Archived
          case ManageState.Deleted  => throw IllegalArgumentException("unreachable: deleted excluded above")
        Some(MyClaim(state.id, state.workspaceId, actor, state.claimRev, claimState))
      case _ => None

  /**
   * Deterministic keyset pagination for [[ManagementStore.myClaims]]: order by conversation id
   * ASCENDING, strictly AFTER `afterConversationId` (keyset semantics — the cursor is the last
   * delivered id, never an offset), capped at `limit`. Shared by both interpreters.
   */
  def myClaimsPage(
      claims: List[MyClaim],
      afterConversationId: Option[ConversationId],
      limit: Int,
  ): List[MyClaim] =
    val sorted = claims.sortBy(_.conversationId.value)
    val after = afterConversationId.map(_.value)
    sorted.filter(c => after.forall(id => c.conversationId.value > id)).take(limit)

  /** Validate a `myClaims` page limit; out-of-range is a caller error. */
  def validateMyClaimsLimit(limit: Int): Int =
    if limit < 1 || limit > Management.MaxMyClaimsPage then
      throw ReadRequestError(s"myClaims limit out of 1..${Management.MaxMyClaimsPage}: $limit")
    limit

  /** Validate a [[ManagementStore.takeManageWork]] / [[ManagementStore.manageAbandoned]]
   *  limit; out-of-range is a caller error (same bound discipline as
   *  [[Creation.validateTakeLimit]]). */
  def validateTakeLimit(limit: Int): Int =
    if limit < 1 || limit > Management.MaxTakeBatch then
      throw ReadRequestError(s"manage take limit out of 1..${Management.MaxTakeBatch}: $limit")
    limit

/** Shared management constants and entry-point validation. */
object Management:
  /** Core upper bound on one [[ManagementStore.takeManageWork]] /
   *  [[ManagementStore.manageAbandoned]] batch (same bound as the creation family). */
  val MaxTakeBatch: Int = 128

  /** Upper bound on one `myClaims` keyset page. */
  val MaxMyClaimsPage: Int = 100

  /**
   * WIRE-layer upper bound on one manage batch (32). The WS frame boundary must refuse larger
   * batches so one frame can never carry an oversized mutation payload; the CORE bound stays
   * [[ManageRequest.MaxBatchTargets]] (1000) for server-side/internal callers.
   */
  val MaxWireBatchTargets: Int = 32

/**
 * The management store algebra, implemented by BOTH production interpreters with identical
 * atomic semantics (spec `tools/engine/m4-management.md` M4-A2). Synchronous/blocking like
 * [[ForestStore]]; the server wraps it on its blocking executor. The worker driver (a later
 * milestone) calls `takeManageWork`, performs the external management effect OUTSIDE any
 * transaction, and reports back through `settleManage`.
 *
 * Method names are family-prefixed to avoid collisions with the creation family
 * (`CreationStore.takeWork` / `abandoned`) when both algebras are mixed into one server
 * implementation.
 *
 * Receipt discipline: `submitManage`, claim `submit`, `plant` and explanation
 * `requestExplanation` share the `(forest, actor, commandId)` key space; a reused ID with
 * different input, or by another family, is [[CommandIdReuse]]. Refusals are ALSO reserved as
 * private refusal receipts, so the same input after a grant never silently becomes a manage
 * batch. A corrected attempt is ALWAYS a new explicit command — there is no retry channel.
 */
trait ManagementStore extends AutoCloseable:

  /**
   * Validate the batch shape (throws [[ManageRequestError]] before anything is reserved), then,
   * atomically under the shared command key: reserve the receipt (or replay it after re-checking
   * access per target), lock each target row in deterministic order (conversation id), recheck
   * grants (ACTUAL Read+Manage membership) + ownership + revision + lifecycle + top-level +
   * cascade facts under the same transaction, run [[ManageDecision.decide]] per target, and
   * persist queued jobs, audit rows, receipts and results together. Per-target results come
   * back in request order with the current `jobState`; one refusal never sinks the batch.
   */
  def submitManage(request: ManageRequest, nowMillis: Long): ManageReply

  /**
   * Requester-only receipt lookup: the recorded reply for `(actor, forestId, commandId)`,
   * re-authorised PER TARGET (grants + current job state): a target whose workspace access was
   * lost answers [[ManageOutcome.Unavailable]] with `jobState = None` in the replayed reply —
   * never a leak. Accessible targets carry their RE-AUTHORISED current job state; targets with
   * no job default to `None`. `None` when no receipt exists or the actor may not see any of it.
   */
  def manageReceipt(
      actor: ActorId,
      forestId: ForestId,
      commandId: CommandId,
  ): Option[ManageReply]

  /**
   * The actor's minimal "My claims" entries: owned conversations only, ACTIVE + ARCHIVED (no
   * deleted disclosures, no hidden live entries), requires Read access, bounded keyset
   * pagination ordered by conversation id ASCENDING (`afterConversationId` is the last
   * delivered id; `None` starts from the beginning). Never history, evidence or other actors.
   */
  def myClaims(
      actor: ActorId,
      forestId: ForestId,
      afterConversationId: Option[ConversationId],
      limit: Int,
  ): List[MyClaim]

  /**
   * Bounded ordered dequeue of dispatchable jobs (`ORDER BY queuedAt, conversationId`),
   * marking them dispatched and returning the attempt CAS tokens. EVERY guard is rechecked
   * JUST BEFORE the effect is handed out (grants, ownership, pinned revision, lifecycle,
   * top-level, cascade, hidden): a job whose guards no longer hold is CANCELLED in the same
   * transaction and NOT returned. Cancelled work never reaches the adapter.
   */
  def takeManageWork(forestId: ForestId, limit: Int, nowMillis: Long): List[ManageJob]

  /**
   * Bounded, indexed, READ-ONLY recovery lookup: jobs DISPATCHED or UNCERTAIN at or before
   * `dispatchedThroughMillis`, ordered by dispatch age (`dispatchedAt`), then conversation
   * id. Returns the ALREADY-ASSIGNED attempt tokens; the worker re-queries the adapter by
   * conversation id and settles the real outcome. Safe to call repeatedly/concurrently: it
   * changes no state, and `settleManage`'s CAS (forest+actor+commandId+conversation+attempt,
   * monotonic attempts, absorbing terminal states) admits exactly one effect per dispatch —
   * no ABA re-match. Transfers of the target stay BLOCKED while these jobs are unresolved.
   */
  def manageAbandoned(
      forestId: ForestId,
      dispatchedThroughMillis: Long,
      limit: Int,
  ): List[ManageJob]

  /**
   * Guarded CAS settle of one dispatched job, keyed
   * `(forestId, actor, commandId, conversationId, expectedAttempt)`: applies the outcome
   * EXACTLY once (a duplicate or stale settle answers [[ManageSettleReply.Stale]] with no
   * state change). `Applied` persists the [[ManageEffect]] (archive hides history; delete
   * writes the terminal tombstone preserving owner/rev) + audit + journal + head + wake-up in
   * one transaction. `Rejected` cancels the job (no effect; a corrected attempt is a NEW
   * explicit command). `Uncertain` keeps the job uncertain: transfers stay blocked and the
   * outcome is recoverable via `manageAbandoned` + adapter lookup + guarded re-settle.
   */
  def settleManage(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      conversationId: ConversationId,
      expectedAttempt: Long,
      outcome: ManageSettleOutcome,
      nowMillis: Long,
  ): ManageSettleReply

  override def close(): Unit