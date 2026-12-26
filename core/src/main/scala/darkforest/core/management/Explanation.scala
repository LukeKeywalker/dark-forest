package darkforest.core.management

import darkforest.core.{
  ActorId,
  CommandId,
  ConversationId,
  ForestId,
  Membership,
  NodeId,
  ReadRequestError,
  StoreGrant,
}
import darkforest.core.ingest.{EventId, EventKind}

/**
 * The Explanation algebra (rewrite plan §3/§6: "configured management and explanation
 * capabilities"; legacy behaviour source: `darkforest/web/history_explanations.py`, read for
 * semantics only). Pure domain vocabulary shared by BOTH production interpreters
 * (`darkforest.memory.MemoryStore` and `darkforest.postgres.PgStore`) and the WS/worker
 * dispatch path. Normative spec + boundary review card: `tools/engine/m4-management.md` §7
 * (M4-A2 finalized).
 *
 * Deliberate design constraints (assignment M4-A1/A2):
 *   - CONFIGURED: explanations exist only when the injected [[ExplanationConfig]] enables
 *     them; the DEFAULT configuration is DISABLED (fail-closed) and `ExplanationConfig.
 *     Synthetic` is the explicit synthetic injection. A disabled configuration refuses every
 *     request with a private refusal receipt.
 *   - REQUEST-ONLY: a job is created ONLY by an explicit [[ExplanationRequest]]. There is NO
 *     retry channel and nothing schedules, polls or auto-retries — a corrected attempt is
 *     ALWAYS a new explicit command (a new command ID), which is always allowed. The worker
 *     driver (a later milestone) pulls bounded work via `takeExplanationWork` and settles it
 *     via `settleExplanation`.
 *   - SYNTHETIC ONLY: no real external action is ever performed by the store; the worker
 *     calls a fake/synthetic adapter in tests and development. No inference, no network from
 *     the store. The dispatch job carries only SAFE CLOSED PUBLIC diagnostic detail
 *     ([[ExplanationDiagnostic]]) — never raw producer data, user data or credentials.
 *   - EVENT IDENTITY: the API event key is an [[EventId]] wrapping the OPAQUE DECIMAL
 *     `node_events.seq` string — NEVER a raw producer event id and never evidence text.
 *     Because the memory interpreter's seq is per-node, the request/fingerprint/job ALSO
 *     carry the `nodeId` that disambiguates the row.
 *   - BOUNDED, VISIBLE EVIDENCE: a ready report carries a summary, a bounded warning list and
 *     a bounded evidence list; per-warning chars, total report text and every evidence bound
 *     are enforced by the pure [[ExplanationReport.check]] and re-enforced at
 *     `settleExplanation` (an over-bounded report is recorded as a bounded failure, never
 *     truncated silently and never stored whole).
 *   - GUARDS: request-time guards (config, Read membership, conversation visible, event
 *     exists in the conversation and is a failure signal — a failed outcome or a tool error)
 *     are rechecked immediately before dispatch; a revoked job is cancelled in the dequeue
 *     transaction and never dispatched. Requester-only status lookup (`explanationStatus`,
 *     keyed by actor+forest+COMMAND ID) re-authorises per call.
 *   - Settle CAS keys include actor + commandId + attempt, attempts are MONOTONIC per job and
 *     terminal states absorb: an old settle token can never re-match a newer dispatch
 *     (no ABA).
 *   - Command IDs share the GLOBAL `(forest, actor, commandId)` receipt key space of the
 *     claim/creation/management families (`darkforest.core.CommandIdReuse` on violation).
 *
 * JVM+JS-safe: only Scala-runtime constructs (no `java.*`, no third-party deps). NOT part of
 * the Stainless-verified surface.
 */

/** Hard ceilings for [[ExplanationConfig]] bounds (constructor-injected values must stay
 *  within these; the config itself is validated at construction). */
object ExplanationBounds:
  val MaxSummaryChars: Int = 4096
  val MaxWarnings: Int = 256
  val MaxWarningChars: Int = 4096
  val MaxEvidenceItems: Int = 64
  val MaxEvidenceChars: Int = 65536
  val MaxTotalChars: Int = 65536

/**
 * The injected explanation configuration. `enabled` gates the whole capability (the DEFAULT
 * is disabled — fail-closed; `ExplanationConfig.Synthetic` is the explicit synthetic
 * injection). The bound fields cap the visible evidence of a ready report; per-warning chars,
 * total report text (summary + warnings + evidence excerpts) and every evidence bound are
 * enforced by [[ExplanationReport.check]].
 */
final case class ExplanationConfig(
    enabled: Boolean = false,
    maxSummaryChars: Int = 1024,
    maxWarnings: Int = 32,
    maxWarningChars: Int = 512,
    maxEvidenceItems: Int = 8,
    maxEvidenceChars: Int = 2048,
    maxTotalChars: Int = 4096,
)

object ExplanationConfig:
  /** The explicitly injected synthetic configuration (spec m4-management.md §7): enabled,
   *  bounded summary 1024 / warnings 32×512 / evidence 8×2048 / total 4096 chars. */
  val Synthetic: ExplanationConfig = ExplanationConfig(
    enabled = true,
    maxSummaryChars = 1024,
    maxWarnings = 32,
    maxWarningChars = 512,
    maxEvidenceItems = 8,
    maxEvidenceChars = 2048,
    maxTotalChars = 4096,
  )

  /** The fail-closed DEFAULT: every request refuses with [[ExplanationRefusal.Disabled]]. */
  val Disabled: ExplanationConfig = ExplanationConfig()

  /** Validate the injected bounds: positive and within [[ExplanationBounds]]. Violations are
   *  caller errors ([[ExplanationConfigError]]), thrown before anything is reserved. */
  def validate(config: ExplanationConfig): Unit =
    def positive(name: String, value: Int, hardMax: Int): Unit =
      if value < 1 || value > hardMax then
        throw ExplanationConfigError(s"$name out of 1..$hardMax: $value")
    positive("maxSummaryChars", config.maxSummaryChars, ExplanationBounds.MaxSummaryChars)
    positive("maxWarnings", config.maxWarnings, ExplanationBounds.MaxWarnings)
    positive("maxWarningChars", config.maxWarningChars, ExplanationBounds.MaxWarningChars)
    positive("maxEvidenceItems", config.maxEvidenceItems, ExplanationBounds.MaxEvidenceItems)
    positive("maxEvidenceChars", config.maxEvidenceChars, ExplanationBounds.MaxEvidenceChars)
    positive("maxTotalChars", config.maxTotalChars, ExplanationBounds.MaxTotalChars)

/** Canonical shape of the opaque decimal `node_events.seq` string the explanation API keys
 *  on: digits only, 1..18 characters, NO leading zeros (so "0", "01" and "+1" are invalid;
 *  the value stays OPAQUE to the core — it is never parsed or interpreted here). */
object ExplanationEventSeq:
  val MaxLength: Int = 18

  def isValid(value: String): Boolean =
    value.nonEmpty && value.length <= MaxLength &&
      value.forall(c => c >= '0' && c <= '9') &&
      value.head != '0'

/** An explicit request for ONE bounded failure explanation. `commandId` binds it to the
 *  shared receipt key space; the event is identified by `(nodeId, eventSeq)` where `eventSeq`
 *  wraps the opaque decimal `node_events.seq` string — NEVER a raw producer event id. */
final case class ExplanationRequest(
    forestId: ForestId,
    actor: ActorId,
    commandId: CommandId,
    conversationId: ConversationId,
    nodeId: NodeId,
    eventSeq: EventId,
)

object ExplanationRequest:
  def validate(request: ExplanationRequest): Unit =
    if request.nodeId.value.isEmpty then
      throw ExplanationRequestError("explanation node id is empty")
    if !ExplanationEventSeq.isValid(request.eventSeq.value) then
      throw ExplanationRequestError(
        s"explanation event seq must be an opaque decimal node_events.seq string " +
          s"(digits, 1..${ExplanationEventSeq.MaxLength}, no leading zeros): '${request.eventSeq.value}'")
    if request.conversationId.value.isEmpty then
      throw ExplanationRequestError("explanation conversation id is empty")

  /** Collision-free fingerprint (length-prefixed segments): conversation, node, event seq.
   *  The `explain|` prefix keeps it disjoint from the manage/plant/claim families. */
  def inputFingerprint(request: ExplanationRequest): String =
    s"explain|${request.conversationId.value.length}:${request.conversationId.value}|" +
      s"${request.nodeId.value.length}:${request.nodeId.value}|" +
      s"${request.eventSeq.value.length}:${request.eventSeq.value}"

  /** Exact-input equality for idempotency (conversation + node + event seq). */
  def matches(
      request: ExplanationRequest,
      conversationId: ConversationId,
      nodeId: NodeId,
      eventSeq: EventId,
  ): Boolean =
    request.conversationId == conversationId &&
      request.nodeId == nodeId && request.eventSeq == eventSeq

/**
 * Facts the interpreter computes about the request target BEFORE calling
 * [[ExplanationGuards.decide]]:
 *   - `conversationExists` / `conversationVisible` — the conversation row exists and the
 *     actor's Read view is not blocked (hidden conversations and deleted tombstones are
 *     never explainable — no hidden leak).
 *   - `eventExists` / `eventInConversation` — the `(nodeId, eventSeq)` row exists and belongs
 *     to THIS conversation (no cross-conversation evidence leak).
 *   - `eventIsFailure` — the event carries a FAILURE SIGNAL: a failed outcome or a tool
 *     error ([[ExplanationGuards.diagnosticKind]] maps the ingest kinds; the interpreter
 *     refines `Outcome` to an actual failure).
 */
final case class ExplanationFacts(
    conversationExists: Boolean,
    conversationVisible: Boolean,
    eventExists: Boolean,
    eventInConversation: Boolean,
    eventIsFailure: Boolean,
)

/** The closed refusal vocabulary. Wire keys: disabled / unauthorized / conversationUnavailable /
 *  eventNotFound / eventMismatch / notAFailure. Refusals are reserved as PRIVATE refusal
 *  receipts (no job, no disclosure): the same input after a grant never silently becomes a
 *  job, and the command ID is not reusable with different input. */
enum ExplanationRefusal:
  case Disabled
  case Unauthorized
  case ConversationUnavailable
  case EventNotFound
  case EventMismatch
  case NotAFailure

object ExplanationRefusal:
  def wireKey(refusal: ExplanationRefusal): String = refusal match
    case Disabled                => "disabled"
    case Unauthorized            => "unauthorized"
    case ConversationUnavailable => "conversationUnavailable"
    case EventNotFound           => "eventNotFound"
    case EventMismatch           => "eventMismatch"
    case NotAFailure             => "notAFailure"

  def fromWireKey(key: String): ExplanationRefusal = key match
    case "disabled"                => Disabled
    case "unauthorized"            => Unauthorized
    case "conversationUnavailable" => ConversationUnavailable
    case "eventNotFound"           => EventNotFound
    case "eventMismatch"           => EventMismatch
    case "notAFailure"             => NotAFailure
    case other                     => throw IllegalArgumentException(s"unknown refusal: $other")

/** Job lifecycle. Wire keys: pending / dispatched / ready / failed. `Ready` and `Failed` are
 *  terminal (absorbing — attempts are monotonic, so no ABA re-match is possible). */
enum ExplanationState:
  case Pending
  case Dispatched
  case Ready
  case Failed

object ExplanationState:
  def wireKey(state: ExplanationState): String = state match
    case Pending    => "pending"
    case Dispatched => "dispatched"
    case Ready      => "ready"
    case Failed     => "failed"

  def fromWireKey(key: String): ExplanationState = key match
    case "pending"    => Pending
    case "dispatched" => Dispatched
    case "ready"      => Ready
    case "failed"     => Failed
    case other        => throw IllegalArgumentException(s"unknown explanation state: $other")

  def isTerminal(state: ExplanationState): Boolean = state match
    case Ready | Failed => true
    case _              => false

/** One bounded, visible piece of evidence for a ready report. `excerpt` is bounded by
 *  [[ExplanationConfig.maxEvidenceChars]] (enforced by [[ExplanationReport.check]]). It is
 *  derived evidence only — NEVER raw producer ids or credentials. */
final case class ExplanationEvidence(eventId: EventId, excerpt: String)

/** A ready explanation report: bounded summary + bounded warnings + bounded evidence, with
 *  the TOTAL text also capped ([[ExplanationConfig.maxTotalChars]]). */
final case class ExplanationReport(
    summary: String,
    warnings: List[String],
    evidence: List[ExplanationEvidence],
)

object ExplanationReport:
  /** The total report text (summary + every warning + every evidence excerpt). */
  def totalChars(report: ExplanationReport): Int =
    report.summary.length +
      report.warnings.map(_.length).sum +
      report.evidence.map(_.excerpt.length).sum

  /** Enforce every bound. An over-bounded report is a caller error
   *  ([[ExplanationBoundError]]); the store's `settleExplanation` converts it into a bounded
   *  [[ExplanationState.Failed]] record (reason `reportBoundsExceeded`) — never a silent
   *  truncation and never an unbounded store. */
  def check(report: ExplanationReport, config: ExplanationConfig): Unit =
    if report.summary.length > config.maxSummaryChars then
      throw ExplanationBoundError(
        s"explanation summary above ${config.maxSummaryChars} chars: ${report.summary.length}")
    if report.warnings.length > config.maxWarnings then
      throw ExplanationBoundError(
        s"explanation warnings above ${config.maxWarnings}: ${report.warnings.length}")
    report.warnings.foreach { w =>
      if w.length > config.maxWarningChars then
        throw ExplanationBoundError(
          s"explanation warning above ${config.maxWarningChars} chars: ${w.length}")
    }
    if report.evidence.length > config.maxEvidenceItems then
      throw ExplanationBoundError(
        s"explanation evidence items above ${config.maxEvidenceItems}: ${report.evidence.length}")
    report.evidence.foreach { e =>
      if e.excerpt.length > config.maxEvidenceChars then
        throw ExplanationBoundError(
          s"explanation evidence excerpt above ${config.maxEvidenceChars} chars: ${e.excerpt.length}")
    }
    if totalChars(report) > config.maxTotalChars then
      throw ExplanationBoundError(
        s"explanation total text above ${config.maxTotalChars} chars: ${totalChars(report)}")

/** The closed diagnostic kinds a failure explanation can carry (failed outcome, tool error,
 *  tool diagnostic — the M4-A2 "failed outcome + tool error" support). */
enum DiagnosticKind:
  case ToolError
  case ToolDiagnostic
  case FailedOutcome

object DiagnosticKind:
  def wireKey(kind: DiagnosticKind): String = kind match
    case ToolError     => "toolError"
    case ToolDiagnostic => "toolDiagnostic"
    case FailedOutcome => "failedOutcome"

  def fromWireKey(key: String): DiagnosticKind = key match
    case "toolError"      => ToolError
    case "toolDiagnostic" => ToolDiagnostic
    case "failedOutcome"  => FailedOutcome
    case other            => throw IllegalArgumentException(s"unknown diagnostic kind: $other")

/**
 * SAFE CLOSED PUBLIC diagnostic detail attached to a dispatch job so the deterministic
 * SYNTHETIC explanation worker has the Forest signal it needs (legacy discipline: "the
 * selected Forest signal, never the whole node record" — the same five optional fields the
 * legacy step projection used). Every field is bounded and derived from public event
 * projections ONLY: NO raw user data, NO producer payloads, NO credentials, ever.
 */
final case class ExplanationDiagnostic(
    kind: DiagnosticKind,
    activity: Option[String],
    state: Option[String],
    step: Option[String],
    operation: Option[String],
    phase: Option[String],
)

object ExplanationDiagnostic:
  /** Hard bound on ONE diagnostic field (the whole record stays tiny and closed). */
  val MaxFieldChars: Int = 256

  /** Validate the closed record: every present field within [[MaxFieldChars]]. Violations
   *  are caller errors ([[ExplanationBoundError]]). */
  def validate(diagnostic: ExplanationDiagnostic): Unit =
    val fields = List(
      diagnostic.activity, diagnostic.state, diagnostic.step,
      diagnostic.operation, diagnostic.phase,
    )
    fields.foreach {
      case Some(v) if v.length > MaxFieldChars =>
        throw ExplanationBoundError(
          s"explanation diagnostic field above $MaxFieldChars chars: ${v.length}")
      case _ => ()
    }

/** What the requester sees for their own explanation job (never public; re-authorised per
 *  lookup by actor+forest+COMMAND ID). `report` is present only in
 *  [[ExplanationState.Ready]] and was bound-checked at settle time. */
final case class ExplanationView(
    forestId: ForestId,
    commandId: CommandId,
    conversationId: ConversationId,
    nodeId: NodeId,
    eventSeq: EventId,
    requestedBy: ActorId,
    state: ExplanationState,
    createdAt: Long,
    updatedAt: Long,
    attempt: Long,
    reason: Option[String],
    report: Option[ExplanationReport],
)

/** One dequeued unit of worker dispatch (the synthetic adapter effect happens OUTSIDE the
 *  store transaction). Keyed by `(forestId, actor, commandId)` — the job carries the
 *  requester and the command; `attempt` is the CAS token for `settleExplanation`
 *  (monotonic, absorbing terminal states — no ABA). `diagnostic` is the safe closed public
 *  signal for the deterministic synthetic explanation. */
final case class ExplanationJob(
    forestId: ForestId,
    commandId: CommandId,
    conversationId: ConversationId,
    nodeId: NodeId,
    eventSeq: EventId,
    /** The requester — the ONLY actor whose guards were checked at acceptance; the settle
     *  CAS key `(forestId, actor, commandId, attempt)` uses it as `actor`. */
    requestedBy: ActorId,
    attempt: Long,
    createdAt: Long,
    dispatchedAt: Option[Long],
    diagnostic: ExplanationDiagnostic,
)

/** The remote-effect outcome a worker reports after calling the synthetic adapter. */
enum ExplanationSettleOutcome:
  case Ready(report: ExplanationReport)
  case Failed(reason: String)

/** Result of [[ExplanationStore.settleExplanation]]: committed exactly once (carrying the
 *  state), stale (CAS guard), or unknown job. */
enum ExplanationSettleReply:
  case Settled(state: ExplanationState)
  case Stale
  case Unknown

/** Thrown when an explanation request fails shape validation — before anything is reserved. */
final class ExplanationRequestError(message: String)
    extends RuntimeException(s"invalid explanation request: $message")

/** Thrown when an injected [[ExplanationConfig]] violates [[ExplanationBounds]]. */
final class ExplanationConfigError(message: String)
    extends RuntimeException(s"invalid explanation config: $message")

/** Thrown when a settled report or a diagnostic record violates its bounds. */
final class ExplanationBoundError(message: String)
    extends RuntimeException(s"explanation bound violated: $message")

/** Shared explanation guard decision, defined ONCE for both interpreters. */
object ExplanationGuards:

  /**
   * The closed map from ingest event kinds to failure-signal diagnostic kinds: a FAILED
   * OUTCOME or a TOOL ERROR (plus tool diagnostics). `Outcome` maps to
   * [[DiagnosticKind.FailedOutcome]] here; the interpreter refines it to an ACTUAL failure
   * before setting `eventIsFailure`. Every other kind carries no failure signal.
   */
  def diagnosticKind(kind: EventKind): Option[DiagnosticKind] = kind match
    case EventKind.ToolError      => Some(DiagnosticKind.ToolError)
    case EventKind.ToolDiagnostic => Some(DiagnosticKind.ToolDiagnostic)
    case EventKind.Outcome        => Some(DiagnosticKind.FailedOutcome)
    case _                        => None

  /** True when the ingest kind can carry a failure signal (failed outcome or tool error). */
  def failureSignalKind(kind: EventKind): Boolean = diagnosticKind(kind).isDefined

  /**
   * The pure request-time guard fold — "first applicable condition wins":
   *   1. config disabled                          -> Disabled
   *   2. no membership or no Read grant           -> Unauthorized
   *   3. conversation missing or not visible      -> ConversationUnavailable
   *   4. event does not exist                     -> EventNotFound
   *   5. event belongs to another conversation    -> EventMismatch
   *   6. event carries no failure signal          -> NotAFailure
   *   7. otherwise                                -> no refusal (job may be reserved)
   *
   * The SAME fold is re-run immediately before dispatch (takeExplanationWork): a job whose
   * guards no longer hold (Read revoked, conversation hidden/deleted, event gone) is
   * CANCELLED in the dequeue transaction and never dispatched.
   */
  def decide(
      config: ExplanationConfig,
      membership: Option[Membership],
      facts: ExplanationFacts,
  ): Option[ExplanationRefusal] =
    if !config.enabled then Some(ExplanationRefusal.Disabled)
    else if !membership.exists(_.grants.contains(StoreGrant.Read)) then
      Some(ExplanationRefusal.Unauthorized)
    else if !facts.conversationExists || !facts.conversationVisible then
      Some(ExplanationRefusal.ConversationUnavailable)
    else if !facts.eventExists then Some(ExplanationRefusal.EventNotFound)
    else if !facts.eventInConversation then Some(ExplanationRefusal.EventMismatch)
    else if !facts.eventIsFailure then Some(ExplanationRefusal.NotAFailure)
    else None

  /** Validate an [[ExplanationStore.takeExplanationWork]] /
   *  [[ExplanationStore.explanationAbandoned]] limit. */
  def validateTakeLimit(limit: Int): Int =
    if limit < 1 || limit > Explanation.MaxTakeBatch then
      throw ReadRequestError(s"explanation take limit out of 1..${Explanation.MaxTakeBatch}: $limit")
    limit

/** Shared explanation constants. */
object Explanation:
  /** Upper bound on one [[ExplanationStore.takeExplanationWork]] /
   *  [[ExplanationStore.explanationAbandoned]] batch. */
  val MaxTakeBatch: Int = 128

  /** The stable settle reason recorded when a report violates its bounds. */
  val BoundsExceededReason: String = "reportBoundsExceeded"

  /** The stable cancellation reason recorded when dispatch-time guards no longer hold. */
  val AccessRevokedReason: String = "accessRevoked"

/** Result of [[ExplanationStore.requestExplanation]]: either the reserved job view
 *  (requester-only) or a private refusal (no job, no disclosure — the refusal itself is
 *  reserved for idempotency and re-authorised on replay). */
enum ExplanationViewOrRefusal:
  case Job(view: ExplanationView)
  case Refused(refusal: ExplanationRefusal, replayed: Boolean)

/**
 * The explanation store algebra, implemented by BOTH production interpreters with identical
 * atomic semantics (spec `tools/engine/m4-management.md` §7, M4-A2). Synchronous/blocking
 * like [[darkforest.core.ForestStore]]; the worker driver (a later milestone) pulls bounded
 * work with `takeExplanationWork`, calls the synthetic adapter OUTSIDE any transaction, and
 * settles via `settleExplanation`. The store NEVER performs an external action and NEVER
 * schedules anything by itself: request-only, synthetic-only, bounded. There is NO retry
 * method — a corrected attempt is always a NEW explicit command, which is always allowed.
 *
 * Method names are family-prefixed to avoid collisions with the creation family
 * (`CreationStore.takeWork` / `abandoned`) when both algebras are mixed into one server
 * implementation.
 */
trait ExplanationStore extends AutoCloseable:

  /**
   * Validate the request shape (throws [[ExplanationRequestError]] before anything is
   * reserved), then atomically under the shared command key: reserve the receipt, run
   * [[ExplanationGuards.decide]] on the injected facts; a refusal is reserved as a PRIVATE
   * refusal receipt (+ audit) with no job and no disclosure; an allowed request reserves ONE
   * job (state `Pending`, carrying the requester, the command and the safe closed
   * [[ExplanationDiagnostic]]) + receipt + audit and returns the requester-only view. A
   * replay of identical input re-checks access and returns the recorded view; different input
   * under the same ID (or another family's receipt) is `CommandIdReuse`.
   */
  def requestExplanation(request: ExplanationRequest, nowMillis: Long): ExplanationViewOrRefusal

  /**
   * Requester-only status lookup keyed by `(actor, forestId, commandId)`: the recorded view
   * iff a job exists for that command AND the actor STILL passes the Read guard AND the
   * conversation is still visible. `None` never leaks a state, report or revision.
   */
  def explanationStatus(
      actor: ActorId,
      forestId: ForestId,
      commandId: CommandId,
  ): Option[ExplanationView]

  /**
   * Bounded ordered dequeue of dispatchable jobs (`ORDER BY createdAt, conversationId,
   * eventSeq`), marking them dispatched and returning the attempt CAS tokens. Guards are
   * RECHECKED just before the effect is handed out (Read + conversation visibility + the
   * failure signal still holds); a job whose guards no longer hold is CANCELLED (state
   * `Failed`, reason `accessRevoked`, audited) in the same transaction and NOT returned.
   */
  def takeExplanationWork(forestId: ForestId, limit: Int, nowMillis: Long): List[ExplanationJob]

  /**
   * Bounded, indexed, READ-ONLY recovery lookup: jobs DISPATCHED at or before
   * `dispatchedThroughMillis`, ordered by dispatch age (`dispatchedAt`), then
   * `(conversationId, eventSeq)`. Returns the ALREADY-ASSIGNED attempt tokens. Safe to call
   * repeatedly/concurrently: it changes no state, and `settleExplanation`'s CAS
   * (forest+actor+commandId+attempt, monotonic attempts, absorbing terminal states) admits
   * exactly one effect per dispatch — no ABA re-match.
   */
  def explanationAbandoned(
      forestId: ForestId,
      dispatchedThroughMillis: Long,
      limit: Int,
  ): List[ExplanationJob]

  /**
   * Guarded CAS settle of one dispatched job, keyed
   * `(forestId, actor, commandId, expectedAttempt)`: applies the outcome EXACTLY once (a
   * duplicate or stale settle answers [[ExplanationSettleReply.Stale]] with no state
   * change). `Ready(report)` bound-checks the report against the injected config — an
   * over-bounded report is recorded as a bounded `Failed` (reason `reportBoundsExceeded`),
   * never stored whole and never truncated silently. `Failed(reason)` is terminal.
   */
  def settleExplanation(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      expectedAttempt: Long,
      outcome: ExplanationSettleOutcome,
      nowMillis: Long,
  ): ExplanationSettleReply

  override def close(): Unit