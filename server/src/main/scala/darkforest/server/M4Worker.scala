package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.syntax.all.*
import cats.syntax.all.*
import darkforest.core.{
  ForestId,
  ManageJob,
  ManageSettleOutcome,
  ManageSettleReply,
  ManagementStore,
}
import darkforest.core.management.{
  DiagnosticKind,
  ExplanationEvidence,
  ExplanationJob,
  ExplanationReport,
  ExplanationSettleOutcome,
  ExplanationSettleReply,
  ExplanationStore,
}

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/**
 * M4 bounded synthetic worker driver (LIVE — server/m4-contract.md; mirrors
 * [[CreationWorker]]'s discipline). APP-SCOPED
 * (one Resource-scoped fiber per family, wired in production `Main` ONLY — test fixtures
 * drive [[loop]] or the `private[server]` dispatch phases directly), strictly sequential:
 *
 *   recovery tick (bounded, READ-ONLY `manageAbandoned` / `explanationAbandoned`) →
 *   `takeManageWork(forest, 1, now)` / `takeExplanationWork(forest, 1, now)` → the SYNTHETIC
 *   effect is attempted AT MOST ONCE per dispatch (OUTSIDE every store transaction and every
 *   db permit) → CAS-guarded `settleManage` / `settleExplanation`.
 *
 * SYNTHETIC ONLY: the adapters below are INJECTED deterministic fakes — no network, no real
 * external action, no inference, no credentials, ever. The explanation adapter is fed ONLY
 * the safe closed [[darkforest.core.management.ExplanationDiagnostic]] (the store's public
 * projection) — NEVER raw producer data, user data or event payloads.
 *
 * EXACTLY-ONCE SEMANTICS (deliberately precise, mirrors [[CreationWorker]]): the worker
 * guarantees ONE dispatch attempt per job and NEVER re-creates or retries a mutation. It does
 * NOT claim remote exactly-once — an ambiguous/timed-out/malformed management dispatch may
 * have taken effect; such outcomes are reconciled by the READ-ONLY same-conversation lookup
 * and, when the outcome cannot be established, stay terminal `Uncertain` (never claimable,
 * visible for explicit review). The store's attempt CAS (forest+actor+commandId+
 * conversation+attempt, monotonic, absorbing terminal states) makes the LOCAL state
 * transition happen exactly once — a duplicate/delayed settle answers `Stale` (logged,
 * never retried). A `Rejected` settle cancels the job: a corrected attempt is ALWAYS a NEW
 * explicit command — there is NO retry channel and NO scheduler exists.
 *
 * Recovery (`manageAbandoned` / `explanationAbandoned`) runs at startup and on a periodic
 * deadline ONLY, between jobs (the loop is sequential — it can never race an in-flight
 * dispatch); each pass RESETS the deadline (at most ONE bounded pass per interval — a
 * settle-store failure merely marks the deadline as due; recovery-path settles never
 * re-trigger it: no recursion, no hammering). MANAGEMENT recovery is LOOKUP-ONLY (a prior
 * remote success may exist even if local guards drifted — never a definite verdict, never a
 * re-dispatch). EXPLANATION recovery re-runs the DETERMINISTIC synthetic adapter — safe by
 * construction: an explanation has NO external side effect, and the CAS admits exactly one
 * settle per dispatch.
 *
 * GUARD CANCELLATION: the stores re-check every guard immediately before handing out work
 * (`takeManageWork` / `takeExplanationWork`); a job whose guards no longer hold is CANCELLED
 * in the dequeue transaction and NEVER returned — so a revoked job never reaches an adapter
 * here (the fake effect count stays zero; see the test inventory).
 *
 * TEST EVIDENCE WITHOUT ENDPOINTS: [[M4WorkerEvidence]] exposes bounded NUMERIC counters
 * (dispatch/effect/settle/recovery counts per family) — no ids, no payloads. Job state and
 * audit rows are exposed through the EXISTING store algebras (`ForestStore.audit`, the
 * requester-only receipt lookups); this worker adds NO endpoints of any kind.
 *
 * Logging is bounded and payload-free (mirrors server/m3-outbox.md §1.3): family names,
 * dispatch COUNTS, closed state/reason vocabularies and exception CLASS names only — never
 * conversation ids, actor ids, command ids, diagnostic contents or user data.
 */
object M4Worker:

  /** Bounded recovery batch per pass (< [[darkforest.core.Management.MaxTakeBatch]]). */
  val RecoveryBatch: Int = 32

  /** ONE-at-a-time dispatch per family per step. */
  val DispatchTakeLimit: Int = 1

  /** Closed whitelist of management settle reasons this worker may record. Any other
   *  adapter-supplied reason degrades to [[ManageSettleReasons.Rejected]] — arbitrary text
   *  never rides a durable job row (the wire NEVER forwards job reasons anyway). */
  object ManageSettleReasons:
    val Rejected: String = "refused"
    val LookupUnresolved: String = "lookupUnresolved"
    val AdapterError: String = "adapterError"
    val Whitelist: Set[String] = Set(Rejected, LookupUnresolved, AdapterError)

    def sanitize(reason: String): String = if Whitelist.contains(reason) then reason else Rejected

  /** Closed settle reason for a failing synthetic explanation adapter call. */
  object ExplainSettleReasons:
    val AdapterError: String = "adapterError"

  // ------------------------------------------------------------------ synthetic adapters

  /** The remote-effect outcome of ONE synthetic management effect (DETERMINISTIC fake
   *  vocabulary — no network, no real action). */
  enum SyntheticManageEffectReply:
    /** The effect took hold (the store settle applies it exactly once). */
    case Applied
    /** A DEFINITE refusal — the adapter ANSWERED; no lookup, no second effect. */
    case Rejected(reason: String)
    /** AMBIGUOUS (timeout / malformed / post-send error): the worker reconciles via the
     *  READ-ONLY lookup — it NEVER re-runs the effect. */
    case Ambiguous

  /** The read-only recovery verdict for one conversation. */
  enum SyntheticManageLookup:
    case Found, NotFound

  /** The injected SYNTHETIC management adapter (deterministic fakes in tests; production
   *  wiring is a LATER grant — no real action exists anywhere in this draft). */
  trait SyntheticManageAdapter:
    def applyEffect(job: ManageJob): IO[SyntheticManageEffectReply]
    /** READ-ONLY same-conversation lookup (recovery + ambiguous reconciliation ONLY). */
    def lookup(conversationId: String): IO[SyntheticManageLookup]

  /** The injected SYNTHETIC explanation adapter: fed ONLY the safe closed
   *  [[darkforest.core.management.ExplanationDiagnostic]]; DETERMINISTIC and side-effect
   *  free by construction, so recovery may safely re-run it. */
  trait SyntheticExplanationAdapter:
    def explain(job: ExplanationJob): IO[ExplanationSettleOutcome]

  // ------------------------------------------------------------------ test evidence

  /** Bounded NUMERIC evidence of worker behaviour (no ids, no payloads — test evidence
   *  WITHOUT endpoints). */
  final class M4WorkerEvidence:
    private val manageDispatches = AtomicInteger(0)
    private val manageEffects = AtomicInteger(0)
    private val manageSettledApplied = AtomicInteger(0)
    private val manageSettledRejected = AtomicInteger(0)
    private val manageSettledUncertain = AtomicInteger(0)
    private val manageSettleStale = AtomicInteger(0)
    private val manageRecovered = AtomicInteger(0)
    private val explainDispatches = AtomicInteger(0)
    private val explainEffects = AtomicInteger(0)
    private val explainSettledReady = AtomicInteger(0)
    private val explainSettledFailed = AtomicInteger(0)
    private val explainSettleStale = AtomicInteger(0)
    private val explainRecovered = AtomicInteger(0)

    def recordManageDispatch(): Unit = manageDispatches.incrementAndGet()
    def recordManageEffect(): Unit = manageEffects.incrementAndGet()
    def recordManageSettleApplied(): Unit = manageSettledApplied.incrementAndGet()
    def recordManageSettleRejected(): Unit = manageSettledRejected.incrementAndGet()
    def recordManageSettleUncertain(): Unit = manageSettledUncertain.incrementAndGet()
    def recordManageSettleStale(): Unit = manageSettleStale.incrementAndGet()
    def recordManageRecovered(): Unit = manageRecovered.incrementAndGet()
    def recordExplainDispatch(): Unit = explainDispatches.incrementAndGet()
    def recordExplainEffect(): Unit = explainEffects.incrementAndGet()
    def recordExplainSettleReady(): Unit = explainSettledReady.incrementAndGet()
    def recordExplainSettleFailed(): Unit = explainSettledFailed.incrementAndGet()
    def recordExplainSettleStale(): Unit = explainSettleStale.incrementAndGet()
    def recordExplainRecovered(): Unit = explainRecovered.incrementAndGet()

    def snapshot: M4WorkerSnapshot = M4WorkerSnapshot(
      manageDispatches.get(),
      manageEffects.get(),
      manageSettledApplied.get(),
      manageSettledRejected.get(),
      manageSettledUncertain.get(),
      manageSettleStale.get(),
      manageRecovered.get(),
      explainDispatches.get(),
      explainEffects.get(),
      explainSettledReady.get(),
      explainSettledFailed.get(),
      explainSettleStale.get(),
      explainRecovered.get(),
    )

  final case class M4WorkerSnapshot(
      manageDispatches: Int,
      manageEffects: Int,
      manageSettledApplied: Int,
      manageSettledRejected: Int,
      manageSettledUncertain: Int,
      manageSettleStale: Int,
      manageRecovered: Int,
      explainDispatches: Int,
      explainEffects: Int,
      explainSettledReady: Int,
      explainSettledFailed: Int,
      explainSettleStale: Int,
      explainRecovered: Int,
  )

  // ------------------------------------------------------------------ worker context

  /** Everything the loop needs; constructed by Main (production) or a spec (test). Both
   *  feature switches are the INJECTED config states (disabled = fail-closed default): a
   *  disabled family is NEVER pulled (no job can exist anyway — requests refuse before any
   *  reservation — but the worker fails closed independently of that). */
  final case class WorkerContext(
      forestId: ForestId,
      manageStore: ManagementStore,
      explainStore: ExplanationStore,
      manageAdapter: SyntheticManageAdapter,
      explainAdapter: SyntheticExplanationAdapter,
      dbPermits: Semaphore[IO],
      pollMs: Long,
      backoffMaxMs: Long,
      recoverMs: Long,
      callTimeoutMs: Long,
      manageEnabled: Boolean,
      explainEnabled: Boolean,
      evidence: M4WorkerEvidence = new M4WorkerEvidence,
  ):
    /** Worker-level backstop for ONE adapter call (mirrors [[CreationWorker.callBackstop]]:
     *  the REAL bound is the adapter's own deadline; this guards the cancellable remainder). */
    def callBackstop: FiniteDuration = FiniteDuration(callTimeoutMs * 4L, MILLISECONDS)

  /** The production resource: acquires the loop fiber, CANCELS it on scope release.
   *  Registered in Main AFTER bootstrap; released BEFORE the store/pool. */
  def resource(context: WorkerContext): Resource[IO, Unit] =
    loop(context).background.void

  /**
   * The worker loop itself (public for the unit specs: the REAL worker, driven against a
   * fixture store). Every phase is attempt-guarded so the fiber never dies except on
   * cancellation; a guard failure logs and backs off — it is never re-issued in a loop.
   */
  def loop(context: WorkerContext): IO[Unit] =
    for
      backoff <- Ref.of[IO, Long](context.pollMs)
      // Recovery is DUE IMMEDIATELY at startup (startup reconciliation, both families).
      nextManageRecovery <- Ref.of[IO, Long](0L)
      nextExplainRecovery <- Ref.of[IO, Long](0L)
      _ <- safeStep(context, backoff, nextManageRecovery, nextExplainRecovery).foreverM
    yield ()

  private def safeStep(
      context: WorkerContext,
      backoff: Ref[IO, Long],
      nextManageRecovery: Ref[IO, Long],
      nextExplainRecovery: Ref[IO, Long],
  ): IO[Unit] =
    step(context, backoff, nextManageRecovery, nextExplainRecovery).attempt.flatMap {
      case Right(_) => IO.unit
      case Left(error) =>
        log(s"worker step failed: ${error.getClass.getSimpleName}; backing off") *>
          IO.sleep(context.pollMs.millis)
    }

  private def step(
      context: WorkerContext,
      backoff: Ref[IO, Long],
      nextManageRecovery: Ref[IO, Long],
      nextExplainRecovery: Ref[IO, Long],
  ): IO[Unit] =
    for
      now <- IO.realTime.map(_.toMillis)
      manageDue <- nextManageRecovery.get
      explainDue <- nextExplainRecovery.get
      // Recovery ticks: startup (due == 0) + every recoverMs; only BETWEEN jobs (the loop is
      // sequential), so they can never race an in-flight dispatch. Each pass RESETS its own
      // deadline: at most ONE bounded pass per interval per family.
      _ <-
        if context.manageEnabled && now >= manageDue then
          recoverManagePass(context, now) *> nextManageRecovery.set(now + context.recoverMs)
        else IO.unit
      _ <-
        if context.explainEnabled && now >= explainDue then
          recoverExplainPass(context, now) *> nextExplainRecovery.set(now + context.recoverMs)
        else IO.unit
      manageJobs <- takeManageOne(context, now)
      _ <- manageJobs match
        case job :: _ =>
          backoff.set(context.pollMs) *>
            dispatchManageJob(context, job, nextManageRecovery.set(0L))
        case Nil => IO.unit
      explainJobs <- takeExplainOne(context, now)
      _ <- explainJobs match
        case job :: _ =>
          backoff.set(context.pollMs) *>
            dispatchExplainJob(context, job, nextExplainRecovery.set(0L))
        case Nil => IO.unit
      _ <-
        if manageJobs.isEmpty && explainJobs.isEmpty then
          for
            current <- backoff.get
            _ <- IO.sleep(current.millis)
            _ <- backoff.update(current => math.min(current * 2L, context.backoffMaxMs))
          yield ()
        else IO.unit
    yield ()

  /** ONE bounded takeManageWork; a store failure logs + yields an empty batch. A DISABLED
   *  family is never pulled (fail-closed at the worker boundary, independent of the store). */
  private def takeManageOne(context: WorkerContext, nowMillis: Long): IO[List[ManageJob]] =
    if !context.manageEnabled then IO.pure(Nil)
    else
      withDb(context, context.manageStore.takeManageWork(context.forestId, DispatchTakeLimit, nowMillis))
        .attempt
        .flatMap {
          case Right(jobs) => IO.pure(jobs)
          case Left(error) =>
            log(s"takeManageWork failed: ${error.getClass.getSimpleName}") *> IO.pure(Nil)
        }

  private def takeExplainOne(context: WorkerContext, nowMillis: Long): IO[List[ExplanationJob]] =
    if !context.explainEnabled then IO.pure(Nil)
    else
      withDb(context, context.explainStore.takeExplanationWork(context.forestId, DispatchTakeLimit, nowMillis))
        .attempt
        .flatMap {
          case Right(jobs) => IO.pure(jobs)
          case Left(error) =>
            log(s"takeExplanationWork failed: ${error.getClass.getSimpleName}") *> IO.pure(Nil)
        }

  /**
   * READ-ONLY management recovery: rediscover dispatched/uncertain jobs (age-ordered,
   * bounded) and settle each via the LOOKUP-ONLY path — NEVER a re-dispatch, NEVER a definite
   * binding verdict. Idempotent and CAS-safe by construction; safe to run repeatedly. A
   * settle failure inside a recovery pass does NOT schedule another pass (the periodic
   * deadline retries; no recursion, no hammering).
   */
  private def recoverManagePass(context: WorkerContext, nowMillis: Long): IO[Unit] =
    withDb(context, context.manageStore.manageAbandoned(context.forestId, nowMillis, RecoveryBatch))
      .attempt
      .flatMap {
        case Right(jobs) if jobs.nonEmpty =>
          log(s"manage recovery pass: ${jobs.size} abandoned dispatch(es)") *>
            jobs.traverse_(job =>
              IO(context.evidence.recordManageRecovered()) *> recoverManageJob(context, job))
        case _ => IO.unit // empty batch, or a store failure (logged by the take/backoff path)
      }

  /** READ-ONLY explanation recovery: re-runs the DETERMINISTIC synthetic adapter (safe by
   *  construction — no external side effect; the CAS admits exactly one settle per dispatch). */
  private def recoverExplainPass(context: WorkerContext, nowMillis: Long): IO[Unit] =
    withDb(context, context.explainStore.explanationAbandoned(context.forestId, nowMillis, RecoveryBatch))
      .attempt
      .flatMap {
        case Right(jobs) if jobs.nonEmpty =>
          log(s"explanation recovery pass: ${jobs.size} abandoned dispatch(es)") *>
            jobs.traverse_(job =>
              IO(context.evidence.recordExplainRecovered()) *>
                // Recovery settles NEVER re-trigger the periodic deadline (pure no-op hook).
                dispatchExplainJob(context, job, IO.unit))
        case _ => IO.unit
      }

  /**
   * Recovery of ONE rediscovered management job: lookup-only, ALWAYS. No binding verdict is
   * possible here (a remote success may exist even if local guards drifted): `Found`
   * establishes it (settle Applied); anything else stays terminal Uncertain (never a definite
   * Failed, never a re-dispatch).
   */
  private def recoverManageJob(context: WorkerContext, job: ManageJob): IO[Unit] =
    if job.forestId != context.forestId then
      // Cannot establish anything about a foreign-forest job: stay uncertain, never re-create.
      settleManageOnce(context, job, ManageSettleOutcome.Uncertain(ManageSettleReasons.LookupUnresolved),
        IO.unit)
    else lookupManageOnly(context, job, IO.unit)

  /**
   * Dispatch ONE management job: the synthetic effect is ATTEMPTED AT MOST ONCE → reply
   * mapping. Definite refusals settle Rejected without a lookup; EVERY ambiguous outcome
   * goes through the read-only same-conversation lookup — the worker NEVER re-runs the
   * effect. A dispatch-path settle-store failure marks the periodic recovery deadline as due
   * (ONE bounded pass per interval; the pass's own settles never re-trigger it).
   */
  private[server] def dispatchManageJob(
      context: WorkerContext,
      job: ManageJob,
      onSettleFailure: IO[Unit],
  ): IO[Unit] =
    // A dispatch-path settle failure schedules the NEXT periodic recovery pass (deadline 0);
    // the pass itself is bounded and its settles never re-trigger — no recursion.
    val scheduleRecovery: IO[Unit] = onSettleFailure
    if job.forestId != context.forestId then
      // Foreign-forest job: never dispatch, never settle a verdict — stay recoverable.
      settleManageOnce(context, job, ManageSettleOutcome.Uncertain(ManageSettleReasons.LookupUnresolved),
        scheduleRecovery)
    else
      context.evidence.recordManageDispatch()
      context.manageAdapter
        .applyEffect(job)
        .timeout(context.callBackstop)
        .attempt
        .flatMap {
          case Right(reply) =>
            // The SYNTHETIC effect ran and the adapter ANSWERED (applied / definite refusal /
            // ambiguous): ONE counted effect attempt — mirroring the explain path's evidence.
            context.evidence.recordManageEffect()
            reply match
              case SyntheticManageEffectReply.Applied =>
                settleManageOnce(context, job,
                  ManageSettleOutcome.Applied, onFailure = scheduleRecovery)
              case SyntheticManageEffectReply.Rejected(reason) =>
                // DEFINITE: the adapter ANSWERED; no lookup, no second effect.
                settleManageOnce(context, job,
                  ManageSettleOutcome.Rejected(ManageSettleReasons.sanitize(reason)),
                  onFailure = scheduleRecovery)
              case SyntheticManageEffectReply.Ambiguous =>
                log("ambiguous manage effect: looking up (read-only)") *>
                  lookupManageOnly(context, job, onFailure = scheduleRecovery)
          case Left(error) =>
            // AMBIGUOUS (timeout / malformed / adapter error): read-only lookup; NEVER a
            // repeat effect.
            log(s"ambiguous manage dispatch: ${error.getClass.getSimpleName}; looking up") *>
              lookupManageOnly(context, job, onFailure = scheduleRecovery)
        }

  /**
   * The read-only recovery lookup of the SAME conversation (ambiguous dispatch + management
   * recovery ONLY — never a re-dispatch). `Found` positively establishes the remote effect
   * (settle Applied — the store CAS makes the local transition exactly-once); anything else
   * (not-found / timeout / malformed / error) is terminal `Uncertain(lookupUnresolved)`.
   */
  private def lookupManageOnly(
      context: WorkerContext,
      job: ManageJob,
      onFailure: IO[Unit],
  ): IO[Unit] =
    context.manageAdapter
      .lookup(job.conversationId.value)
      .timeout(context.callBackstop)
      .attempt
      .flatMap {
        case Right(SyntheticManageLookup.Found) =>
          settleManageOnce(context, job, ManageSettleOutcome.Applied, onFailure = onFailure)
        case _ =>
          settleManageOnce(context, job,
            ManageSettleOutcome.Uncertain(ManageSettleReasons.LookupUnresolved),
            onFailure = onFailure)
      }

  /**
   * Dispatch ONE explanation job: the DETERMINISTIC synthetic adapter (fed ONLY the safe
   * closed diagnostic — never raw producer data) runs OUTSIDE every permit/transaction and
   * settles via the CAS. An adapter error settles a bounded `Failed` (terminal — an
   * explanation has NO external side effect, so this is never a lost-effect ambiguity;
   * recovery may safely re-run it).
   */
  private[server] def dispatchExplainJob(
      context: WorkerContext,
      job: ExplanationJob,
      onSettleFailure: IO[Unit],
  ): IO[Unit] =
    val scheduleRecovery: IO[Unit] = onSettleFailure
    if job.forestId != context.forestId then
      settleExplainOnce(context, job,
        ExplanationSettleOutcome.Failed(ExplainSettleReasons.AdapterError), scheduleRecovery)
    else
      context.evidence.recordExplainDispatch()
      context.explainAdapter
        .explain(job)
        .timeout(context.callBackstop)
        .attempt
        .flatMap {
          case Right(outcome) =>
            context.evidence.recordExplainEffect()
            settleExplainOnce(context, job, outcome, onFailure = scheduleRecovery)
          case Left(error) =>
            log(s"explain adapter failed: ${error.getClass.getSimpleName}")
            settleExplainOnce(context, job,
              ExplanationSettleOutcome.Failed(ExplainSettleReasons.AdapterError),
              onFailure = scheduleRecovery)
        }

  /**
   * Guarded CAS settle of one dispatched management job under the bounded permits. `Stale`
   * is the CAS guard answering a duplicate/delayed/stale-attempt settle — logged and
   * COUNTED, never an error, never a retry. A SETTLE STORE FAILURE runs the caller-provided
   * `onFailure` (dispatch path: mark the periodic recovery deadline as due — at most ONE
   * bounded pass per interval; recovery path: nothing, so recovery can never recurse). No
   * mutation is ever retried in a loop.
   */
  private def settleManageOnce(
      context: WorkerContext,
      job: ManageJob,
      outcome: ManageSettleOutcome,
      onFailure: IO[Unit],
  ): IO[Unit] =
    IO.realTime.map(_.toMillis).flatMap { nowMillis =>
      withDb(context, context.manageStore.settleManage(
        context.forestId, job.actor, job.commandId, job.conversationId, job.attempt, outcome, nowMillis))
        .attempt
        .flatMap {
          case Right(ManageSettleReply.Applied(_)) =>
            context.evidence.recordManageSettleApplied()
            log("manage settled: applied")
          case Right(ManageSettleReply.Stale) =>
            context.evidence.recordManageSettleStale()
            log("manage settle stale (CAS guard: duplicate/delayed/stale attempt)")
          case Right(ManageSettleReply.Unknown) =>
            log("manage settle: unknown job")
          case Left(error) =>
            log(s"manage settle failed: ${error.getClass.getSimpleName}") *> onFailure
        }
    }

  private def settleExplainOnce(
      context: WorkerContext,
      job: ExplanationJob,
      outcome: ExplanationSettleOutcome,
      onFailure: IO[Unit],
  ): IO[Unit] =
    IO.realTime.map(_.toMillis).flatMap { nowMillis =>
      withDb(context, context.explainStore.settleExplanation(
        context.forestId, job.requestedBy, job.commandId, job.attempt, outcome, nowMillis))
        .attempt
        .flatMap {
          case Right(ExplanationSettleReply.Settled(state)) =>
            state match
              case darkforest.core.management.ExplanationState.Ready =>
                context.evidence.recordExplainSettleReady()
              case _ => context.evidence.recordExplainSettleFailed()
            log(s"explanation settled: ${darkforest.core.management.ExplanationState.wireKey(state)}")
          case Right(ExplanationSettleReply.Stale) =>
            context.evidence.recordExplainSettleStale()
            log("explanation settle stale (CAS guard)")
          case Right(ExplanationSettleReply.Unknown) =>
            log("explanation settle: unknown job")
          case Left(error) =>
            log(s"explanation settle failed: ${error.getClass.getSimpleName}") *> onFailure
        }
    }

  /**
   * §1.1 discipline: the SAME bounded dbPermits, released the MOMENT the store call returns —
   * the adapter call ALWAYS happens outside the permit and outside every store transaction.
   * A hung adapter can never hold a database permit.
   */
  private def withDb[A](context: WorkerContext, call: => A): IO[A] =
    context.dbPermits.permit.use(_ => IO.blocking(call))

  /** Bounded, payload-free, identifier-free stderr log (mirrors server/m3-outbox.md §1.3). */
  private def log(message: String): IO[Unit] =
    IO(Console.err.println(s"[darkforest] m4 worker: $message"))

  // ------------------------------------------------------------------ production synthetic adapters

  /**
   * The PRODUCTION-injected SYNTHETIC adapters (server/m4-contract.md §4): deterministic,
   * side-effect-free, network-free by construction — there is NO external system behind
   * M4, so these adapters model the synthetic effect vocabulary ONLY. The durable effect
   * (archive hides history / delete writes the terminal tombstone) is applied by the STORE
   * at `settleManage`, never here. `Main` wires these; the unit specs inject the scripted
   * fakes from [[M4TestSupport]] instead.
   */
  object SyntheticAdapters:

    /** Deterministic management adapter: ALWAYS reports `Applied` (never ambiguous, never
     *  refused — the synthetic effect cannot fail or hang). The read-only lookup positively
     *  establishes the same-conversation effect (recovery is then CAS-exactly-once). */
    final class DeterministicManageAdapter extends SyntheticManageAdapter:
      def applyEffect(job: ManageJob): IO[SyntheticManageEffectReply] =
        IO.pure(SyntheticManageEffectReply.Applied)

      def lookup(conversationId: String): IO[SyntheticManageLookup] =
        IO.pure(SyntheticManageLookup.Found)

    /** Deterministic explanation adapter: derives a BOUNDED report from the safe closed
     *  [[darkforest.core.management.ExplanationDiagnostic]] ONLY (every diagnostic field is
     *  ≤ [[darkforest.core.management.ExplanationDiagnostic.MaxFieldChars]] by construction,
     *  so the derived report stays far inside the injected config caps). NEVER raw producer
     *  data, NEVER user data, NEVER credentials; side-effect-free, so recovery may safely
     *  re-run it. Explanations are REQUEST-ONLY — nothing here ever schedules one. */
    final class DeterministicExplanationAdapter extends SyntheticExplanationAdapter:
      def explain(job: ExplanationJob): IO[ExplanationSettleOutcome] = IO {
        val d = job.diagnostic
        val kind = DiagnosticKind.wireKey(d.kind)
        val step = d.step.getOrElse("unknown-step")
        ExplanationSettleOutcome.Ready(ExplanationReport(
          summary = s"synthetic explanation: $kind at $step",
          warnings = List("synthetic diagnostic only; no external action was performed"),
          evidence = List(ExplanationEvidence(job.eventSeq, s"diagnostic kind $kind")),
        ))
      }
