package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.syntax.all.*
import cats.syntax.all.*
import darkforest.core.{Creation, CreationConfig, CreationUuidInvalid, CreationPhase, CreationStore, ForestId, OutboxJob, SettleOutcome, SettleReply}

import scala.concurrent.duration.*

/**
 * M3 bounded creation outbox worker (server/m3-outbox.md). ONE Resource-scoped cats-effect
 * fiber over the [[CreationStore]], wired in production `Main` ONLY (test fixtures never
 * acquire it). Strictly sequential:
 *
 *   recovery tick (bounded, READ-ONLY `abandoned`) → `takeWork(forest, 1, now)` → the remote
 *   effect is ATTEMPTED AT MOST ONCE per dispatch (outside every store transaction and every
 *   db permit) → CAS-guarded `settle` — with bounded idle poll/backoff between jobs.
 *
 * EXACTLY-ONCE SEMANTICS (deliberately precise): the worker guarantees ONE dispatch attempt
 * per job and NEVER re-creates or retries a mutation. It does NOT claim remote exactly-once —
 * a timed-out/malformed/failed dispatch may have taken effect remotely; such outcomes are
 * reconciled by the read-only SAME-uuid lookup and, when the outcome cannot be established,
 * stay terminal `Uncertain` (never claimable, visible for explicit review). The store's
 * attempt CAS makes the LOCAL state transition (and therefore any confirmed effect) happen
 * exactly once.
 *
 * Guarantees (contract §1/§2/§4):
 *   - every store call runs on the SAME bounded `dbPermits` semaphore via `IO.blocking`; the
 *     permit is released BEFORE any adapter/network call — a hung adapter never holds a
 *     database permit;
 *   - definite vs uncertain failures per the CLOSED bounded reason-code set; ambiguous
 *     outcomes are reconciled by a READ-ONLY lookup of the SAME uuid — never a second create;
 *   - recovery (`abandoned`) runs at startup and on a periodic deadline ONLY — a settle-store
 *     failure merely marks the periodic deadline as due (at most ONE bounded pass per
 *     interval; recovery-path settles never re-trigger it: no recursion, no hammering);
 *   - a crashed dispatch (take without settle) stays `dispatched`+`Pending` and is reconciled
 *     by the recovery tick — including the remote-success-before-local-ack case (lookup finds
 *     it, CAS settle confirms exactly once). Recovery NEVER settles a binding verdict: if a
 *     job's local binding drifted (registration changed after dispatch) a prior remote success
 *     is still possible, so recovery is lookup-only and settles `Uncertain` when it cannot
 *     establish the outcome.
 *   - cancellation interrupts cleanly at any await/sleep point; anything mid-dispatch falls
 *     back to the abandoned-dispatch recovery path on the next startup.
 *
 * Logging is bounded and payload-free (contract §1.3): dispatch COUNTS, phase names, closed
 * reason codes and exception CLASS names only — never uuids/identifiers, request bodies,
 * nonces, credentials or user data.
 */
object CreationWorker:

  /** Bounded recovery batch per pass (contract §1.1; < Creation.MaxTakeBatch). */
  val RecoveryBatch: Int = 32

  /** ONE-at-a-time dispatch (contract §1.2). */
  val DispatchTakeLimit: Int = 1

  /** Everything the loop needs; constructed by Main (production) or a spec (test). */
  final case class WorkerContext(
      forestId: ForestId,
      store: CreationStore,
      adapter: CanvasAdapter,
      dbPermits: Semaphore[IO],
      pollMs: Long,
      backoffMaxMs: Long,
      recoverMs: Long,
      callTimeoutMs: Long,
      plantConfig: CreationConfig = CreationConfig.Synthetic,
  ):
    /** Worker-level backstop for ONE adapter call. NOTE: the blocking socket phase is NOT
     *  cancellable, so the REAL bound is the adapter's own per-phase wall-clock deadline
     *  (contract §6); this backstop only guards the cancellable remainder. */
    def callBackstop: FiniteDuration = FiniteDuration(callTimeoutMs * 4L, MILLISECONDS)

  /**
   * The production resource: acquires the loop fiber, CANCELS it on scope release (contract
   * §1). Registered in Main AFTER bootstrap; released BEFORE the store/pool.
   */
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
      // Recovery is DUE IMMEDIATELY at startup (contract §1.1: startup reconciliation).
      nextRecovery <- Ref.of[IO, Long](0L)
      _ <- safeStep(context, backoff, nextRecovery).foreverM
    yield ()

  private def safeStep(
      context: WorkerContext,
      backoff: Ref[IO, Long],
      nextRecovery: Ref[IO, Long],
  ): IO[Unit] =
    step(context, backoff, nextRecovery).attempt.flatMap {
      case Right(_) => IO.unit
      case Left(error) =>
        log(s"worker step failed: ${error.getClass.getSimpleName}; backing off") *>
          IO.sleep(context.pollMs.millis)
    }

  private def step(
      context: WorkerContext,
      backoff: Ref[IO, Long],
      nextRecovery: Ref[IO, Long],
  ): IO[Unit] =
    for
      now <- IO.realTime.map(_.toMillis)
      due <- nextRecovery.get
      // Recovery tick: startup (due == 0) + every recoverMs; only BETWEEN jobs (the loop is
      // sequential), so it can never race an in-flight dispatch. Each pass RESETS the
      // deadline, so at most ONE bounded pass runs per interval — a dispatch-path settle
      // failure only marks the deadline as due (settleOnce below) and can never cascade.
      _ <-
        if now >= due then
          recoverPass(context, now) *> nextRecovery.set(now + context.recoverMs)
        else IO.unit
      jobs <- takeOne(context, now)
      _ <- jobs match
        case Nil =>
          for
            current <- backoff.get
            _ <- IO.sleep(current.millis)
            _ <- backoff.update(current => math.min(current * 2L, context.backoffMaxMs))
          yield ()
        case job :: _ =>
          backoff.set(context.pollMs) *> dispatchJob(context, job, nextRecovery)
    yield ()

  /** ONE bounded takeWork; a store failure logs + yields an empty batch (backoff applies). */
  private def takeOne(context: WorkerContext, nowMillis: Long): IO[List[OutboxJob]] =
    withDb(context, context.store.takeWork(context.forestId, DispatchTakeLimit, nowMillis))
      .attempt
      .flatMap {
        case Right(jobs) => IO.pure(jobs)
        case Left(error) =>
          log(s"takeWork failed: ${error.getClass.getSimpleName}") *> IO.pure(Nil)
      }

  /**
   * READ-ONLY recovery of abandoned dispatches (contract §1.1/§4): rediscover dispatched-
   * pending jobs (age-ordered, bounded) and settle each via the SAME-uuid lookup-only path —
   * NEVER a create, NEVER a binding verdict. Idempotent and CAS-safe by construction; safe
   * to run repeatedly. A settle failure inside a recovery pass does NOT schedule another
   * pass (the periodic deadline retries; no recursion, no hammering).
   */
  private def recoverPass(context: WorkerContext, nowMillis: Long): IO[Unit] =
    withDb(context, context.store.abandoned(context.forestId, nowMillis, RecoveryBatch))
      .attempt
      .flatMap {
        case Right(jobs) if jobs.nonEmpty =>
          log(s"recovery pass: ${jobs.size} abandoned dispatch(es)") *>
            jobs.traverse_(job => recoverJob(context, job))
        case _ => IO.unit // empty batch, or a store failure (logged by the take/backoff path)
      }

  /**
   * Recovery of ONE rediscovered job: lookup-only, ALWAYS. No binding verdict is possible
   * here: the job was dispatched earlier, so a remote success may exist even if the LOCAL
   * registration/binding drifted since — `Found` establishes it (settle Confirmed); anything
   * else stays terminal `Uncertain(lookupUnresolved)` (never a definite Failed).
   */
  private def recoverJob(context: WorkerContext, job: OutboxJob): IO[Unit] =
    if job.forestId != context.forestId then
      // Cannot establish anything about a foreign-forest job: stay uncertain, never re-create.
      settleOnce(context, job, SettleOutcome.Uncertain(CanvasReasons.LookupUnresolved), IO.unit)
    else
      lookupOnly(context, job, onFailure = IO.unit)

  /**
   * Dispatch ONE job: binding check → remote effect ATTEMPTED AT MOST ONCE → reply mapping
   * (§4). Definite failures settle Failed without a lookup; EVERY ambiguous outcome goes
   * through the read-only SAME-uuid lookup — the worker NEVER re-creates. A dispatch-path
   * settle-store failure marks the periodic recovery deadline as due (ONE bounded pass per
   * interval; the pass's own settles never re-trigger).
   */
  private[server] def dispatchJob(
      context: WorkerContext,
      job: OutboxJob,
      nextRecovery: Ref[IO, Long],
  ): IO[Unit] =
    // A dispatch-path settle failure schedules the NEXT periodic recovery pass (deadline 0);
    // the pass itself is bounded and its settles never re-trigger — no recursion.
    val scheduleRecovery: IO[Unit] = nextRecovery.set(0L)
    validateBinding(context, job) match
      case Some(code) =>
        // DEFINITE, local: no effect was attempted (contract §2 bindingInvalid).
        settleOnce(context, job, SettleOutcome.Failed(code), onFailure = IO.unit)
      case None =>
        val request = CanvasCreateRequest(
          forestId = job.forestId.value,
          uuid = job.uuid,
          conversationId = job.conversationId.value,
          workspaceId = job.workspaceId.value,
          profile = job.profile,
        )
        context.adapter.create(request).timeout(context.callBackstop).attempt.flatMap {
          case Right(CanvasCreateReply.Accepted) =>
            settleOnce(context, job, SettleOutcome.Confirmed, onFailure = scheduleRecovery)
          case Right(CanvasCreateReply.Refused(code)) =>
            // DEFINITE: the adapter ANSWERED the create; no lookup, no second create.
            // (If this definite settle itself fails, recovery later degrades the row to
            // Uncertain via lookup — terminal, never claimable, safe.)
            settleOnce(context, job,
              SettleOutcome.Failed(CanvasReasons.refusalCode(code)),
              onFailure = scheduleRecovery)
          case Left(error) =>
            error match
              case _: CanvasConnectError =>
                // DEFINITE: nothing was sent.
                settleOnce(context, job, SettleOutcome.Failed(CanvasReasons.Unreachable),
                  onFailure = scheduleRecovery)
              case _: CanvasHandshakeError =>
                // DEFINITE: the handshake gated the action; no create was sent.
                settleOnce(context, job, SettleOutcome.Failed(CanvasReasons.HandshakeFailed),
                  onFailure = scheduleRecovery)
              case _ =>
                // AMBIGUOUS (timeout / malformed / mismatched / post-send error):
                // read-only lookup of the SAME uuid; never a repeat create.
                log(s"ambiguous create: ${error.getClass.getSimpleName}; looking up") *>
                  lookupOnly(context, job, onFailure = scheduleRecovery)
        }

  /**
   * §4.1: the read-only recovery lookup of the SAME uuid (the adapter also validates the
   * reply's uuid/workspace/profile binding against the job; a mismatch raises ⇒ uncertain).
   * `found` positively establishes the remote effect (settle Confirmed — the store CAS makes
   * the local transition exactly-once); anything else (not-found / timeout / malformed /
   * error / binding mismatch) is terminal `Uncertain(lookupUnresolved)`.
   */
  private def lookupOnly(context: WorkerContext, job: OutboxJob, onFailure: IO[Unit]): IO[Unit] =
    context.adapter
      .lookup(job.uuid, job.workspaceId.value, job.profile)
      .timeout(context.callBackstop)
      .attempt
      .flatMap {
        case Right(CanvasLookupReply.Found) =>
          settleOnce(context, job, SettleOutcome.Confirmed, onFailure = onFailure)
        case _ =>
          settleOnce(context, job,
            SettleOutcome.Uncertain(CanvasReasons.LookupUnresolved),
            onFailure = onFailure)
      }

  /**
   * §4.2/§4.3: guarded CAS settle under the bounded permits. `Stale` is the CAS guard
   * answering a duplicate/delayed settle — logged, never an error, never a retry. A SETTLE
   * STORE FAILURE runs the caller-provided `onFailure` (dispatch path: mark the periodic
   * recovery deadline as due — at most ONE bounded pass per interval; recovery path: nothing,
   * so recovery can never recurse). No mutation is ever retried in a loop.
   */
  private def settleOnce(
      context: WorkerContext,
      job: OutboxJob,
      outcome: SettleOutcome,
      onFailure: IO[Unit],
  ): IO[Unit] =
    IO.realTime.map(_.toMillis).flatMap { nowMillis =>
      withDb(context, context.store.settle(
        context.forestId, job.uuid, job.attempt, outcome, nowMillis))
        .attempt
        .flatMap {
          case Right(SettleReply.Settled(phase)) =>
            log(s"settled: ${CreationPhase.wireKey(phase)}")
          case Right(SettleReply.Stale) =>
            log("settle stale (CAS guard)")
          case Right(SettleReply.Unknown) =>
            log("settle: unknown reservation")
          case Left(error) =>
            log(s"settle failed: ${error.getClass.getSimpleName}; scheduling recovery") *>
              onFailure
        }
    }

  /**
   * Local binding check BEFORE any effect (§2 `bindingInvalid`), dispatch path ONLY: the job
   * must belong to THIS worker's forest, carry a canonical uuid whose conversation id is
   * exactly `canvas:<uuid>`, and have workspace/profile inside the injected [[CreationConfig]].
   * Returns Some(reason) on violation. NEVER used for recovery verdicts (a drift after a
   * potential remote success must stay `Uncertain`, see [[recoverJob]]).
   */
  private[server] def validateBinding(
      context: WorkerContext,
      job: OutboxJob,
  ): Option[String] =
    try
      Creation.validateUuid(job.uuid)
      if job.forestId != context.forestId then Some(CanvasReasons.BindingInvalid)
      else if job.conversationId != Creation.canonicalId(job.uuid) then
        Some(CanvasReasons.BindingInvalid)
      else if !context.plantConfig.registeredWorkspaces.contains(job.workspaceId) then
        Some(CanvasReasons.BindingInvalid)
      else if !context.plantConfig.registeredProfiles.contains(job.profile) then
        Some(CanvasReasons.BindingInvalid)
      else None
    catch case _: CreationUuidInvalid => Some(CanvasReasons.BindingInvalid)

  /**
   * §1.1: the SAME bounded dbPermits, released the MOMENT the store call returns — the
   * adapter/network call ALWAYS happens outside the permit and outside every store
   * transaction. A hung adapter can never hold a database permit.
   */
  private def withDb[A](context: WorkerContext, call: => A): IO[A] =
    context.dbPermits.permit.use(_ => IO.blocking(call))

  /** Bounded, payload-free, identifier-free stderr log (contract §1.3). */
  private def log(message: String): IO[Unit] =
    IO(Console.err.println(s"[darkforest] outbox: $message"))
