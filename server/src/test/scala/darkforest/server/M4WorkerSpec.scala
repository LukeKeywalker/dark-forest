package darkforest.server

import cats.effect.{Fiber, IO}
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import darkforest.core.{ManageAction, ManageSettleOutcome, ManageSettleReply}
import darkforest.core.management.{
  ExplanationSettleOutcome,
  ExplanationSettleReply,
  ExplanationState,
}
import M4TestSupport.*

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*

/**
 * M4 DRAFT synthetic-worker tests (server/m4-contract.md §8) around the REAL [[M4Worker]]
 * loop and its `private[server]` dispatch phases: one-take/one-effect-at-most semantics,
 * CAS settle with STALE-attempt absorption (logged + counted, never retried), ambiguous
 * reconciliation via the READ-ONLY lookup (never a second effect), guard-revocation
 * cancellation at take time (the adapter is NEVER reached), explanation dispatched with ONLY
 * the safe closed diagnostic, bounded read-only recovery passes, disabled switches never
 * pulled, and the numeric fake-effect evidence (no endpoints).
 *
 * Synthetic-only and bounded: every wait is a bounded poll; loop fibers are cancelled and
 * joined explicitly. No test name uses a gate word; nothing is environment-dependent.
 */
class M4WorkerSpec extends munit.FunSuite:

  private val PollMs = 2L
  private val RecoverMs = 10L

  private def permits: Semaphore[IO] = Semaphore[IO](1).unsafeRunSync()

  private def context(
      manageStore: FakeManagementStore,
      explainStore: FakeExplanationStore,
      manageAdapter: ScriptedManageAdapter,
      explainAdapter: ScriptedExplanationAdapter,
      manageEnabled: Boolean = true,
      explainEnabled: Boolean = true,
  ): M4Worker.WorkerContext =
    M4Worker.WorkerContext(
      forestId = Forest,
      manageStore = manageStore,
      explainStore = explainStore,
      manageAdapter = manageAdapter,
      explainAdapter = explainAdapter,
      dbPermits = permits,
      pollMs = PollMs,
      backoffMaxMs = PollMs * 4,
      recoverMs = RecoverMs,
      callTimeoutMs = 200,
      manageEnabled = manageEnabled,
      explainEnabled = explainEnabled,
    )

  private def startLoop(ctx: M4Worker.WorkerContext): Fiber[IO, Throwable, Unit] =
    M4Worker.loop(ctx).start.unsafeRunSync()

  private def stopLoop(fiber: Fiber[IO, Throwable, Unit]): Unit =
    fiber.cancel.unsafeRunSync()
    fiber.join.void.unsafeRunSync()

  // ------------------------------------------------------------------ manage dispatch

  test("one take, one effect at most, one CAS settle — counted by the evidence"):
    val manageStore = FakeManagementStore()
    manageStore.takeBatch = List(manageJob())
    manageStore.settleReply = ManageSettleReply.Applied(ManageAction.Archive)
    val adapter = ScriptedManageAdapter(
      scriptedQueue(List[M4Worker.SyntheticManageEffectReply](
        M4Worker.SyntheticManageEffectReply.Applied)))
    val ctx = context(manageStore, FakeExplanationStore(), adapter,
      ScriptedExplanationAdapter(new ConcurrentLinkedQueue()))
    M4Worker.dispatchManageJob(ctx, manageJob(), IO.unit).unsafeRunSync()
    val snap = ctx.evidence.snapshot
    assertEquals(snap.manageDispatches, 1)
    assertEquals(snap.manageEffects, 1)
    assertEquals(snap.manageSettledApplied, 1)
    assertEquals(adapter.effectCalls.get(), 1)
    assertEquals(manageStore.settleCount.get(), 1)
    assertEquals(manageStore.lastSettleAttempt.get(), Some(1L))

  test("a STALE settle attempt is absorbed by the CAS guard and never retried"):
    val manageStore = FakeManagementStore()
    manageStore.settleReply = ManageSettleReply.Stale
    val adapter = ScriptedManageAdapter(new ConcurrentLinkedQueue())
    val ctx = context(manageStore, FakeExplanationStore(), adapter,
      ScriptedExplanationAdapter(new ConcurrentLinkedQueue()))
    M4Worker.dispatchManageJob(ctx, manageJob(attempt = 3L), IO.unit).unsafeRunSync()
    M4Worker.dispatchManageJob(ctx, manageJob(attempt = 3L), IO.unit).unsafeRunSync()
    val snap = ctx.evidence.snapshot
    assertEquals(snap.manageSettleStale, 2) // both settles stale — logged + counted only
    assertEquals(adapter.effectCalls.get(), 2) // one effect per dispatch; NO retry of either
    assertEquals(manageStore.lastSettleAttempt.get(), Some(3L))

  test("an AMBIGUOUS effect reconciles via the READ-ONLY lookup, never a second effect"):
    val manageStore = FakeManagementStore()
    val adapter = ScriptedManageAdapter(
      scriptedQueue(List[M4Worker.SyntheticManageEffectReply](
        M4Worker.SyntheticManageEffectReply.Ambiguous)),
      lookupReply = M4Worker.SyntheticManageLookup.Found)
    val ctx = context(manageStore, FakeExplanationStore(), adapter,
      ScriptedExplanationAdapter(new ConcurrentLinkedQueue()))
    M4Worker.dispatchManageJob(ctx, manageJob(), IO.unit).unsafeRunSync()
    assertEquals(adapter.effectCalls.get(), 1) // NEVER re-run
    assertEquals(adapter.lookupCalls.get(), 1)
    assertEquals(manageStore.lastSettleOutcome.get(), Some(ManageSettleOutcome.Applied))

  test("an UNRESOLVABLE lookup stays terminal Uncertain (no definite verdict, no retry)"):
    val manageStore = FakeManagementStore()
    manageStore.settleReply = ManageSettleReply.Applied(ManageAction.Archive)
    val adapter = ScriptedManageAdapter(
      scriptedQueue(List[M4Worker.SyntheticManageEffectReply](
        M4Worker.SyntheticManageEffectReply.Ambiguous)),
      lookupReply = M4Worker.SyntheticManageLookup.NotFound)
    val ctx = context(manageStore, FakeExplanationStore(), adapter,
      ScriptedExplanationAdapter(new ConcurrentLinkedQueue()))
    M4Worker.dispatchManageJob(ctx, manageJob(), IO.unit).unsafeRunSync()
    assertEquals(adapter.effectCalls.get(), 1)
    assertEquals(manageStore.lastSettleOutcome.get(),
      Some(ManageSettleOutcome.Uncertain(M4Worker.ManageSettleReasons.LookupUnresolved)))
    assertEquals(ctx.evidence.snapshot.manageSettledApplied, 1)

  test("a DEFINITE adapter refusal settles Rejected with a whitelisted reason only"):
    val manageStore = FakeManagementStore()
    val adapter = ScriptedManageAdapter(scriptedQueue(
      List[M4Worker.SyntheticManageEffectReply](
        M4Worker.SyntheticManageEffectReply.Rejected("raw-adapter-text"))))
    val ctx = context(manageStore, FakeExplanationStore(), adapter,
      ScriptedExplanationAdapter(new ConcurrentLinkedQueue()))
    M4Worker.dispatchManageJob(ctx, manageJob(), IO.unit).unsafeRunSync()
    assertEquals(manageStore.lastSettleOutcome.get(),
      Some(ManageSettleOutcome.Rejected(M4Worker.ManageSettleReasons.Rejected)))
    assertEquals(adapter.lookupCalls.get(), 0) // definite: no lookup, no second effect

  // ------------------------------------------------------------------ take-time cancellation

  test("guard-revoked work is cancelled at TAKE time — the adapter is NEVER reached"):
    val manageStore = FakeManagementStore()
    manageStore.takeBatch = Nil // the store cancelled the job in the dequeue transaction
    val explainStore = FakeExplanationStore()
    explainStore.takeBatch = Nil
    val adapter = ScriptedManageAdapter(new ConcurrentLinkedQueue())
    val explainAdapter = ScriptedExplanationAdapter(new ConcurrentLinkedQueue())
    val ctx = context(manageStore, explainStore, adapter, explainAdapter)
    runLoop(ctx, 60L)
    assertEquals(adapter.effectCalls.get(), 0)
    assertEquals(explainAdapter.effectCalls.get(), 0)
    assert(manageStore.takeCount.get() > 0) // the worker DID poll (take ran, returned empty)

  test("a disabled switch is NEVER pulled, even with dispatchable work queued"):
    val manageStore = FakeManagementStore()
    manageStore.takeBatch = List(manageJob())
    val explainStore = FakeExplanationStore()
    explainStore.takeBatch = List(explanationJob())
    val adapter = ScriptedManageAdapter(new ConcurrentLinkedQueue())
    val explainAdapter = ScriptedExplanationAdapter(new ConcurrentLinkedQueue())
    val ctx = context(manageStore, explainStore, adapter, explainAdapter,
      manageEnabled = false, explainEnabled = false)
    runLoop(ctx, 60L)
    assertEquals(manageStore.takeCount.get(), 0)
    assertEquals(explainStore.takeCount.get(), 0)
    assertEquals(adapter.effectCalls.get(), 0)
    assertEquals(explainAdapter.effectCalls.get(), 0)

  // ------------------------------------------------------------------ explanation dispatch

  test("explanation dispatch feeds ONLY the safe closed diagnostic and settles once"):
    val explainStore = FakeExplanationStore()
    explainStore.takeBatch = List(explanationJob())
    explainStore.settleReply = ExplanationSettleReply.Settled(ExplanationState.Ready)
    val adapter = ScriptedExplanationAdapter(
      scriptedQueue(List(readyReport())))
    val ctx = context(FakeManagementStore(), explainStore,
      ScriptedManageAdapter(new ConcurrentLinkedQueue()), adapter)
    val job = explanationJob()
    M4Worker.dispatchExplainJob(ctx, job, IO.unit).unsafeRunSync()
    val snap = ctx.evidence.snapshot
    assertEquals(snap.explainDispatches, 1)
    assertEquals(snap.explainEffects, 1)
    assertEquals(snap.explainSettledReady, 1)
    assertEquals(adapter.effectCalls.get(), 1)
    // The adapter received the job carrying the SAFE CLOSED diagnostic (never raw data).
    assertEquals(adapter.lastJob.get().map(_.diagnostic), Some(job.diagnostic))
    assertEquals(explainStore.lastSettleOutcome.get(), Some(readyReport()))

  test("a failing explanation adapter settles a bounded terminal Failed"):
    val explainStore = FakeExplanationStore()
    // The REAL store settles a Failed outcome to the terminal Failed state (the fake echoes
    // the scripted settle reply); the worker's evidence counts the STORE-CONFIRMED state.
    explainStore.settleReply = ExplanationSettleReply.Settled(ExplanationState.Failed)
    val adapter = ScriptedExplanationAdapter(new ConcurrentLinkedQueue())
    adapter.failWith = Some(new RuntimeException("synthetic adapter failure"))
    val ctx = context(FakeManagementStore(), explainStore,
      ScriptedManageAdapter(new ConcurrentLinkedQueue()), adapter)
    M4Worker.dispatchExplainJob(ctx, explanationJob(), IO.unit).unsafeRunSync()
    assertEquals(explainStore.lastSettleOutcome.get(),
      Some(ExplanationSettleOutcome.Failed(M4Worker.ExplainSettleReasons.AdapterError)))
    assertEquals(ctx.evidence.snapshot.explainSettledFailed, 1)

  test("a stale explanation settle is absorbed and never retried"):
    val explainStore = FakeExplanationStore()
    explainStore.settleReply = ExplanationSettleReply.Stale
    val adapter = ScriptedExplanationAdapter(new ConcurrentLinkedQueue())
    val ctx = context(FakeManagementStore(), explainStore,
      ScriptedManageAdapter(new ConcurrentLinkedQueue()), adapter)
    M4Worker.dispatchExplainJob(ctx, explanationJob(attempt = 5L), IO.unit).unsafeRunSync()
    assertEquals(ctx.evidence.snapshot.explainSettleStale, 1)
    assertEquals(adapter.effectCalls.get(), 1)

  // ------------------------------------------------------------------ recovery

  test("management recovery is LOOKUP-ONLY — it never re-dispatches the effect"):
    val manageStore = FakeManagementStore()
    manageStore.abandonedBatch = List(manageJob())
    val adapter = ScriptedManageAdapter(new ConcurrentLinkedQueue())
    val ctx = context(manageStore, FakeExplanationStore(), adapter,
      ScriptedExplanationAdapter(new ConcurrentLinkedQueue()))
    runLoop(ctx, 80L) // startup recovery deadline (due == 0) fires the pass
    assertEquals(adapter.effectCalls.get(), 0) // NEVER a re-dispatch
    assert(adapter.lookupCalls.get() >= 1) // read-only lookup(s) settled it
    assert(ctx.evidence.snapshot.manageRecovered >= 1)
    assert(manageStore.settleCount.get() >= 1)

  // ------------------------------------------------------------------ loop smoke (bounded)

  private def runLoop(ctx: M4Worker.WorkerContext, ms: Long): Unit =
    val fiber = startLoop(ctx)
    IO.sleep(ms.millis).unsafeRunSync()
    stopLoop(fiber)
