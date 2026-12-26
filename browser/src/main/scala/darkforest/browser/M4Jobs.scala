package darkforest.browser

import darkforest.core.{ManageAction, ManageJobState, ManageOutcome}
import darkforest.core.management.{ExplanationRefusal, ExplanationState}
import darkforest.screen.m4.M4JobsScreen
import darkforest.wire.*
import scala.scalajs.js.timers.{clearInterval, setInterval, SetIntervalHandle}

/**
 * M4 management / explanation / my-claims driver (browser/m4-jobs.md, M4-K1).
 *
 * The thin side that owns the socket sends, the ONE bounded poll timer and
 * the published state — the same M3Plant/M2Stream split. ALL closed
 * vocabularies are REUSED from core/wire (never copied); all display bounds
 * come from [[darkforest.screen.m4.M4JobsScreen]].
 *
 * Session discipline (M4-K1 assignment):
 *  - management submits ONLY via an explicit confirmed review
 *    ([[submitManage]]); a corrected attempt is ALWAYS a new explicit
 *    command — there is NO retry channel and NO mutation replay anywhere;
 *  - the ONE poll timer exists ONLY while a tracked command is non-terminal
 *    (bounded cadence AND bounded per-command poll count); every tick is a
 *    bounded `manageStatus` / `explainStatus` LOOKUP, never a resend;
 *  - disconnect: LOOKUP ONLY — the tracked command ids survive; on the next
 *    capability announcement the driver issues the lookups instead of
 *    resending anything (the M1 `lookupReceipt` discipline, M4 family);
 *  - scoped purge: full scope loss (M2 purge / access revoked) clears EVERY
 *    axis including my-claims; a manage-axis loss (grant/switch false)
 *    clears jobs + explanation but my-claims rides the Read axis; an actor
 *    change clears everything (no prior id leaks across a re-auth); a
 *    selection change clears the selection-bound explanation record only;
 *  - stale/late results never resurface: a frame whose command id /
 *    correlation is no longer tracked is DROPPED (never applied, never
 *    re-added).
 */
final class M4Jobs(
    send: M4ClientFrame => Unit,
    onState: M4Jobs.State => Unit,
    onAnnounce: (String, String) => Unit,
    commandIdFactory: () => String,
):
  import M4Jobs.*

  private var state: State = State.empty
  private var actor: Option[String] = None
  private var caps: Option[M4Capabilities] = None
  private var pollTimer: SetIntervalHandle = null
  private var disposed = false
  /** Socket loss observed: the NEXT capability announcement triggers the
   *  reconnect LOOKUP path (lookups only — never a mutation resend). */
  private var disconnected = false
  /** The correlation id of the in-flight `m4.myClaims` request (a page
   *  answer with any other correlation is stale and dropped). */
  private var claimsCorrelation: Option[String] = None

  def now(): State = state

  def manageAvailable: Boolean = caps.exists(c => c.manageEnabled && c.manageGranted)
  def explainAvailable: Boolean = caps.exists(_.explainEnabled)

  private def publish(): Unit = onState(state)

  // ------------------------------------------------------------------ lifecycle

  /** The ONE `m4.capabilities` announcement per negotiated connection:
   *  refresh the guards; a false manage axis purges the manage side
   *  (my-claims rides Read and survives); after a disconnect the tracked
   *  commands get their LOOKUPS (never a resend). */
  def setCapabilities(c: M4Capabilities): Unit =
    if !disposed then
      caps = Some(c)
      if !c.manageGranted then purgeManageAxis()
      if disconnected then
        disconnected = false
        lookupOutstanding()
      publish()

  /** `welcome`: re-bind the actor — a DIFFERENT actor purges EVERYTHING
   *  (no prior command id, job or claim page leaks across a re-auth). */
  def onWelcome(newActor: String): Unit =
    if !disposed then
      actor match
        case Some(previous) if previous != newActor =>
          purgeAll()
          actor = Some(newActor)
        case _ =>
          actor = Some(newActor)
      publish()

  /** Full scope loss (M2 purge / access revoked): EVERY axis clears —
   *  jobs, claims and explanation. The poll timer stops. */
  def onScopePurged(): Unit =
    if !disposed then
      purgeAll()
      publish()

  /** Selection change: the selection-bound explanation record clears (a
   *  late result for the previous selection must never resurface).
   *  Submitted management jobs are command-bound, not selection-bound, and
   *  keep tracking; claims are owner-bound and survive. */
  def onSelectionChanged(): Unit =
    if !disposed && state.explain.isDefined then
      state = state.copy(explain = None)
      syncTimer()
      publish()

  /** Socket loss / refusal / reconnecting: stop the poll timer and fold the
   *  loading flag. Tracked command ids SURVIVE for the reconnect lookup. */
  def onConnectionLost(): Unit =
    if !disposed then
      disconnected = true
      stopPolling()
      if state.claims.loading then
        state = state.copy(claims = state.claims.copy(loading = false))
        publish()

  def dispose(): Unit =
    if !disposed then
      stopPolling()
      disposed = true

  // ------------------------------------------------------------------ management

  /** Submit ONE confirmed management batch. Guards: the manage axis is
   *  available, 1..[[M4JobsScreen.MaxActiveJobs]] batches may be outstanding,
   *  1..32 unique targets with parseable canonical revisions. The captured
   *  displayed revision rides EXACTLY as reviewed — never refreshed here.
   *  Returns false (nothing sent, nothing reserved) when any guard fails. */
  def submitManage(action: ManageAction, targets: List[ManageTargetView]): Boolean =
    if disposed || !manageAvailable then
      onAnnounce("manage", "Management is not available for this session.")
      false
    else if activeJobs >= M4JobsScreen.MaxActiveJobs then
      onAnnounce("manage",
        s"At most ${M4JobsScreen.MaxActiveJobs} management batches are outstanding; wait for them to settle.")
      false
    else
      val clean = targets
        .filter(t => t.conversationId.nonEmpty && Counter.of(t.observedRev).isDefined)
      // Wire batch bound: core `Management.MaxWireBatchTargets` (32).
      val unique = clean.distinctBy(_.conversationId).take(M4Protocol.Limits.MaxTargets)
      if unique.isEmpty then
        onAnnounce("manage", "No eligible management targets in the current selection.")
        false
      else
        val commandId = commandIdFactory()
        val record = JobRecord(
          commandId = commandId,
          action = action,
          replayed = false,
          results = unique.map(t =>
            TargetRecord(t.conversationId, Some(t.observedRev), None, None, None)),
          polls = 0,
          refusedCode = None,
        )
        state = state.copy(jobs = boundedJobs(state.jobs :+ record))
        send(M4ClientFrame.Manage(commandId, action, unique.map(t =>
          M4Target(t.conversationId, Counter.of(t.observedRev).get))))
        syncTimer()
        publish()
        onAnnounce("manage",
          s"${ManageAction.wireKey(action)} submitted for ${unique.length} target(s).")
        true

  /** The number of unsettled management batches (bounded by
   *  [[M4JobsScreen.MaxActiveJobs]]). */
  private def activeJobs: Int = state.jobs.count(j => !j.settled)

  /** Reconnect path: bounded status LOOKUPS for every tracked unsettled
   *  command — never a mutation resend. */
  private def lookupOutstanding(): Unit =
    state.jobs.foreach { j =>
      if !j.settled then send(M4ClientFrame.ManageStatus(j.commandId))
    }
    state.explain.foreach { e =>
      if !e.terminal then send(M4ClientFrame.ExplainStatus(e.commandId))
    }
    syncTimer()

  // ------------------------------------------------------------------ my claims

  /** First page (fresh keyset: no cursor). Self-only, active + archived —
   *  the server enforces; the client never asks for anything else. */
  def loadClaims(): Unit =
    if !disposed then
      claimsCorrelation = Some(commandIdFactory())
      state = state.copy(claims = state.claims.copy(loading = true))
      send(M4ClientFrame.MyClaims(None, M4JobsScreen.ClaimPageLimit, claimsCorrelation))
      publish()

  /** Next keyset page: cursor = the LAST delivered conversation id of the
   *  current page (never an offset). */
  def moreClaims(): Unit =
    if !disposed then
      currentPage.flatMap(_.rows.lastOption).foreach { last =>
        claimsCorrelation = Some(commandIdFactory())
        state = state.copy(claims = state.claims.copy(loading = true))
        send(M4ClientFrame.MyClaims(Some(last.conversationId),
          M4JobsScreen.ClaimPageLimit, claimsCorrelation))
        publish()
      }

  /** Back one page through the BOUNDED received page stack (keyset pages
   *  are never re-requested backwards). */
  def prevClaims(): Unit =
    if !disposed && state.claims.pos > 0 then
      state = state.copy(claims = state.claims.copy(pos = state.claims.pos - 1))
      publish()

  private def currentPage: Option[ClaimsPage] =
    state.claims.pages.drop(state.claims.pos).headOption

  // ------------------------------------------------------------------ explanation

  /** Request ONE bounded failure explanation for the explicit row triple.
   *  Gated ONLY by `explainEnabled` (unconfigured = hidden, never sent);
   *  a new explicit request ALWAYS replaces the tracked record (the old
   *  command id is abandoned — its late answer is dropped). */
  def requestExplain(conversationId: String, nodeId: String, eventSeq: String): Unit =
    if disposed then ()
    else if !explainAvailable then
      onAnnounce("explain", "Explanations are not configured for this session.")
    else
      val commandId = commandIdFactory()
      state = state.copy(explain = Some(ExplainRecord(
        commandId = commandId,
        conversationId = conversationId,
        nodeId = nodeId,
        eventSeq = eventSeq,
        polls = 0,
        outcome = None,
        state = None,
        refusal = None,
        report = None,
        replayed = false,
      )))
      send(M4ClientFrame.Explain(commandId, conversationId, nodeId, eventSeq))
      syncTimer()
      publish()
      onAnnounce("explain", "Explanation requested for the selected row.")

  // ------------------------------------------------------------------ frames

  /** One decoded M4 server frame (the socket routes `m4.*` here). Frames
   *  whose command id / correlation is no longer tracked are DROPPED —
   *  stale and late results never resurface. */
  def handleFrame(frame: M4ServerFrame): Unit =
    if !disposed then frame match
      case M4ServerFrame.Capabilities(_) => ()
      // Capabilities are INTERCEPTED by ForestApp before routing (the
      // driver consumes the announcement via setCapabilities); the
      // defensive no-op keeps the match exhaustive over the closed
      // vocabulary — a routed-but-unconsumed frame is never a violation.

      case M4ServerFrame.ManageResult(commandId, action, replayed, results) =>
        state.jobs.indexWhere(_.commandId == commandId) match
          case -1 => () // untracked (purged / superseded): dropped, never applied
          case idx =>
            val job = state.jobs(idx)
            val byId = results.map(r => r.conversationId -> r).toMap
            val updated = job.copy(
              replayed = job.replayed || replayed,
              results = job.results.map { t =>
                byId.get(t.conversationId) match
                  case Some(r) =>
                    t.copy(
                      outcome = Some(r.outcome),
                      revision = revisionOf(r.outcome),
                      jobState = r.jobState,
                    )
                  case None => t
              },
            )
            state = state.copy(jobs = state.jobs.updated(idx, updated))
            if action == job.action && !updated.settled then
              onAnnounce("jobs", s"Management batch ${shortId(commandId)} updated.")
            else if updated.settled then
              onAnnounce("jobs", s"Management batch ${shortId(commandId)} settled.")
            syncTimer()
            publish()

      case M4ServerFrame.Claims(correlation, rows) =>
        if claimsCorrelation.isDefined && claimsCorrelation == correlation &&
            state.claims.loading then
          val page = ClaimsPage(
            after = claimsAfterOf(state.claims),
            rows = rows.take(M4JobsScreen.ClaimPageLimit),
          )
          val stack = (state.claims.pages.drop(state.claims.pos) :+ page)
            .takeRight(M4JobsScreen.MaxClaimsPages)
          claimsCorrelation = None
          state = state.copy(claims = ClaimsState(
            loading = false,
            pages = stack,
            pos = stack.length - 1,
            hasMore = rows.length >= M4JobsScreen.ClaimPageLimit,
          ))
          onAnnounce("claims", s"${page.rows.length} claim row(s) delivered.")
          publish()
        // Any other correlation (or no in-flight request) is stale: dropped.

      case M4ServerFrame.ExplainResult(commandId, outcome, replayed,
          resultState, refusal, report) =>
        state.explain match
          case Some(e) if e.commandId == commandId =>
            val updated = e.copy(
              outcome = Some(outcome),
              state = resultState,
              refusal = refusal,
              report = report,
              replayed = e.replayed || replayed,
            )
            state = state.copy(explain = Some(updated))
            onAnnounce("explain", explainStatusText(updated))
            syncTimer()
            publish()
          case _ => () // untracked / superseded: dropped

      case M4ServerFrame.Refused(commandId, code) =>
        state.jobs.indexWhere(_.commandId == commandId) match
          case -1 =>
            state.explain match
              case Some(e) if e.commandId == commandId =>
                // A closed refusal for the tracked explanation: the generic
                // unavailable status — carries NOTHING else, ever.
                state = state.copy(explain = Some(e.copy(
                  outcome = Some(M4ExplainOutcome.Unavailable))))
                onAnnounce("explain", "The explanation command is not available.")
                syncTimer()
                publish()
              case _ => ()
          case idx =>
            val job = state.jobs(idx)
            state = state.copy(jobs = state.jobs.updated(idx,
              job.copy(refusedCode = Some(code))))
            onAnnounce("jobs",
              s"Management batch ${shortId(commandId)} was refused (${rejectionLabel(code)}).")
            syncTimer()
            publish()

  // ------------------------------------------------------------------ polling

  /** The ONE poll timer: exists ONLY while a tracked command is
   *  non-terminal AND below its bounded poll count. Every tick is a bounded
   *  status LOOKUP — never a mutation resend, never a lease. */
  private def syncTimer(): Unit =
    if anyPolling then startPolling() else stopPolling()

  private def anyPolling: Boolean =
    state.jobs.exists(j => !j.settled && j.refusedCode.isEmpty && j.polls < M4JobsScreen.MaxStatusPolls) ||
      state.explain.exists(e => !e.terminal && e.polls < M4JobsScreen.MaxStatusPolls)

  private def startPolling(): Unit =
    if pollTimer == null && !disposed then
      pollTimer = setInterval(M4JobsScreen.StatusPollMillis) {
        // Bounded cadence; the pure state is re-read each tick and a
        // settle / refusal / purge / connection loss stops the timer before
        // the next tick can fire.
        state.jobs.foreach { j =>
          if !j.settled && j.refusedCode.isEmpty && j.polls < M4JobsScreen.MaxStatusPolls then
            send(M4ClientFrame.ManageStatus(j.commandId))
            state = state.copy(jobs = state.jobs.map { x =>
              if x.commandId == j.commandId then x.copy(polls = x.polls + 1) else x
            })
        }
        state.explain.foreach { e =>
          if !e.terminal && e.polls < M4JobsScreen.MaxStatusPolls then
            send(M4ClientFrame.ExplainStatus(e.commandId))
            state = state.copy(explain = Some(e.copy(polls = e.polls + 1)))
        }
        syncTimer()
        publish()
      }

  private def stopPolling(): Unit =
    if pollTimer != null then
      clearInterval(pollTimer)
      pollTimer = null

  // ------------------------------------------------------------------ purge internals

  private def purgeAll(): Unit =
    stopPolling()
    state = State.empty
    claimsCorrelation = None

  private def purgeManageAxis(): Unit =
    stopPolling()
    // Manage-axis loss clears the manage AND explanation axes; my-claims
    // rides the Read axis and stays.
    state = state.copy(jobs = Nil, explain = None)
    syncTimer()

  // ------------------------------------------------------------------ helpers

  private def boundedJobs(jobs: List[JobRecord]): List[JobRecord] =
    if jobs.length <= M4JobsScreen.MaxJobsShown then jobs
    else jobs.takeRight(M4JobsScreen.MaxJobsShown)

  /** The cursor for the NEXT page: the last delivered conversation id of
   *  the page currently shown (keyset — never an offset). */
  private def claimsAfterOf(c: ClaimsState): Option[String] =
    c.pages.drop(c.pos).lastOption.flatMap(_.rows.lastOption).map(_.conversationId)

  private def revisionOf(outcome: ManageOutcome): Option[Counter] =
    val v = ManageOutcome.revision(outcome)
    if v >= 0L then Counter.of(v.toString) else None

  /** Bounded display fragment of a command id (never the full id twice). */
  private def shortId(commandId: String): String =
    if commandId.length <= 24 then commandId else commandId.take(24) + "…"

  private def rejectionLabel(code: M4RejectionCode): String = code match
    case M4RejectionCode.Unavailable    => "unavailable"
    case M4RejectionCode.CommandIdReuse => "commandIdReuse"
    case M4RejectionCode.Disabled       => "disabled"

  private def explainStatusText(e: ExplainRecord): String = e match
    case _ if e.outcome.contains(M4ExplainOutcome.Unavailable) =>
      "The explanation command is not available."
    case _ if e.refusal.isDefined => "The explanation request was refused."
    case _ => e.state match
      case Some(ExplanationState.Ready) => "Explanation is ready."
      case Some(ExplanationState.Failed) => "Explanation could not be produced."
      case Some(ExplanationState.Pending) => "Explanation is pending."
      case Some(ExplanationState.Dispatched) => "Explanation is in progress."
      case _ => "Explanation status updated."

object M4Jobs:

  /** One reviewed management target (EXACT captured display revision). */
  final case class ManageTargetView(conversationId: String, observedRev: String)

  /** One per-target result row of a tracked batch: the CAPTURED displayed
   *  revision (never refreshed) plus the settled outcome/revision/job state. */
  final case class TargetRecord(
      conversationId: String,
      observedRev: Option[String],
      outcome: Option[ManageOutcome],
      revision: Option[Counter],
      jobState: Option[ManageJobState],
  )

  /** One tracked management batch. `settled`: no result pending anymore —
   *  every target carries a terminal decision (non-accepted outcomes are
   *  terminal; accepted targets track their job state to a terminal value). */
  final case class JobRecord(
      commandId: String,
      action: ManageAction,
      replayed: Boolean,
      results: List[TargetRecord],
      polls: Int,
      refusedCode: Option[M4RejectionCode],
  ):
    def settled: Boolean =
      refusedCode.isDefined || results.forall { t =>
        t.outcome match
          case None => false // no result for this target yet
          case Some(o) =>
            if ManageOutcome.isAccepted(o) then t.jobState.exists(isTerminal)
            else true
      }

    /** True when ANY target came back Conflict (stale revision) — the
     *  explicit re-review control is offered; a corrected attempt is ALWAYS
     *  a new explicit command (never an automatic retry). */
    def hasConflict: Boolean = results.exists(_.outcome.exists {
      case ManageOutcome.Conflict(_) => true
      case _                         => false
    })

  /** A terminal management job state (the poll stops there). */
  private def isTerminal(s: ManageJobState): Boolean = s match
    case ManageJobState.Applied | ManageJobState.Cancelled | ManageJobState.Uncertain => true
    case ManageJobState.Queued | ManageJobState.Dispatched => false

  /** One received keyset claim page (bounded stack entry). */
  final case class ClaimsPage(after: Option[String], rows: List[M4ClaimRow])

  /** Bounded claim navigation state: the received page stack + position. */
  final case class ClaimsState(
      loading: Boolean,
      pages: List[ClaimsPage],
      pos: Int,
      hasMore: Boolean,
  )

  /** One tracked explanation request (selection-bound). */
  final case class ExplainRecord(
      commandId: String,
      conversationId: String,
      nodeId: String,
      eventSeq: String,
      polls: Int,
      outcome: Option[M4ExplainOutcome],
      state: Option[ExplanationState],
      refusal: Option[ExplanationRefusal],
      report: Option[M4ExplainReport],
      replayed: Boolean,
  ):
    def terminal: Boolean = outcome match
      case Some(M4ExplainOutcome.Refused | M4ExplainOutcome.Unavailable) => true
      case _ => state match
        case Some(ExplanationState.Ready | ExplanationState.Failed) => true
        case _ => false

  /** Published driver state (the panel binds reactively to it). */
  final case class State(
      jobs: List[JobRecord],
      claims: ClaimsState,
      explain: Option[ExplainRecord],
  )

  object State:
    val empty: State = State(Nil, ClaimsState(false, Nil, 0, false), None)
