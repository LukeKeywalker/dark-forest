package darkforest.server

import cats.effect.syntax.all.*
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.effect.{Deferred, Fiber, IO, Ref}
import cats.syntax.all.*
import darkforest.core.*

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable
import scala.concurrent.duration.*

/**
 * M3 outbox-worker unit tests around the REAL [[CreationWorker]] loop (server/m3-outbox.md
 * §7). Synthetic-only, bounded (no test may hang), frozen command fixtures with canonical
 * lowercase UUIDs.
 *
 * STORE: the `server` module does NOT depend on `memory` (build wiring is executor B's grant),
 * so these tests drive the real worker against [[WorkerTestCreationStore]] — a faithful
 * minimal [[CreationStore]] fixture mirroring the spec semantics the worker relies on
 * (ordered bounded dequeue with grant recheck + `accessRevoked` cancellation, READ-ONLY
 * `abandoned` recovery, guarded attempt CAS settle). A coordinator-approved `memory % Test`
 * wiring would allow re-running the SAME scenarios against the real interpreters (flagged in
 * server/m3-outbox.md §9; NOT done here).
 *
 * ADAPTER: a scripted test adapter (call counts + injected definite/ambiguous failures) plus
 * the default [[FakeCanvasAdapter]] where deterministic behaviour suffices.
 */
class CreationWorkerSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben

  // Canonical lowercase UUID fixtures (8-4-4-4-12 hex).
  private val U1 = "6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9f"
  private val U2 = "1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081"

  private val WaitMs = 5000L
  private val PollMs = 5L

  // ------------------------------------------------------------------ fixture store

  /**
   * Faithful minimal [[CreationStore]] fixture for worker tests (see class doc). Single
   * forest; grants live in a small map with revocation seams mirroring the real stores'
   * dispatch-time recheck semantics.
   */
  private final class WorkerTestCreationStore(
      config: CreationConfig = CreationConfig.Synthetic,
  ) extends CreationStore:

    private val lock = new ReentrantLock()

    private final case class Row(
        uuid: String,
        forestId: ForestId,
        actor: ActorId,
        commandId: CommandId,
        workspaceId: WorkspaceId,
        profile: String,
        plantedAt: Long,
        phase: CreationPhase,
        settledAt: Option[Long],
        reason: Option[String],
        dispatchState: String, // queued | dispatched | settled
        attempts: Long,
        dispatchedAt: Option[Long],
    )

    private val rows = mutable.Map.empty[String, Row]
    private val grants = mutable.Map.empty[(ActorId, WorkspaceId), Set[StoreGrant]]
    grants((ana, oak)) = Set(StoreGrant.Read, StoreGrant.Claim, StoreGrant.Plant)
    grants((ben, oak)) = Set(StoreGrant.Read, StoreGrant.Claim, StoreGrant.Plant)

    /** One-shot settle fault injection (test thread only; contract §4.3). */
    private val settleFailures = mutable.Set.empty[String]
    /** Persistent settle fault injection (every attempt fails; test thread only). */
    private val persistentSettleFailures = mutable.Set.empty[String]
    /** Per-uuid settle ATTEMPT counter (bounded-test evidence; test thread only). */
    private val settleAttempts = mutable.Map.empty[String, Int]

    // ---- test seams ----
    def revoke(actor: ActorId, workspaceId: WorkspaceId, grant: StoreGrant): Boolean =
      lock.lock()
      try
        grants.get((actor, workspaceId)) match
          case Some(set) if set.contains(grant) =>
            val remaining = set - grant
            if remaining.isEmpty then grants.remove((actor, workspaceId))
            else grants((actor, workspaceId)) = remaining
            true
          case _ => false
      finally lock.unlock()

    def failNextSettle(uuid: String): Unit =
      settleFailures.synchronized { settleFailures += uuid }

    def failSettlesPersistent(uuid: String): Unit =
      persistentSettleFailures.synchronized { persistentSettleFailures += uuid }

    def settleCallsForTest(uuid: String): Int =
      settleAttempts.synchronized(settleAttempts.getOrElse(uuid, 0))

    // ---- CreationStore ----

    private def membershipFor(
        forestId: ForestId,
        actor: ActorId,
        workspaceId: WorkspaceId,
    ): Option[Membership] =
      grants.get((actor, workspaceId)).map(gs => Membership(forestId, actor, workspaceId, gs))

    def plant(p: Plant, uuid: String, nowMillis: Long): PlantOutcome =
      lock.lock()
      try
        Creation.validateUuid(uuid)
        val existing = rows.values.find(r =>
          r.forestId == p.forestId && r.actor == p.actor && r.commandId == p.commandId)
        existing match
          case Some(row) =>
            if !Plant.matches(p, row.workspaceId, row.profile) then
              throw new CommandIdReuse(p.commandId)
            PlantOutcome(Some(rowView(row)), replayed = true)
          case None =>
            if !Creation.plantAllowed(config, membershipFor(p.forestId, p.actor, p.workspaceId),
                p.actor, p.workspaceId, p.profile) then
              PlantOutcome.Unavailable
            else
              val row = Row(uuid, p.forestId, p.actor, p.commandId, p.workspaceId, p.profile,
                nowMillis, CreationPhase.Pending, None, None, "queued", 0L, None)
              rows(uuid) = row
              PlantOutcome(Some(rowView(row)), replayed = false)
      finally lock.unlock()

    def status(actor: ActorId, forestId: ForestId, commandId: CommandId): Option[CreationView] =
      lock.lock()
      try
        rows.values.find(r =>
            r.forestId == forestId && r.actor == actor && r.commandId == commandId)
          .filter(_ => Creation.statusAllowed(membershipFor(forestId, actor,
            rows.values.find(x => x.forestId == forestId && x.actor == actor &&
              x.commandId == commandId).get.workspaceId)))
          .map(rowView)
      finally lock.unlock()

    def reconcile(forestId: ForestId, uuid: String): Option[CreationView] =
      lock.lock()
      try rows.get(uuid).filter(_.forestId == forestId).map(rowView)
      finally lock.unlock()

    def takeWork(forestId: ForestId, limit: Int, nowMillis: Long): List[OutboxJob] =
      lock.lock()
      try
        val bounded = Creation.validateTakeLimit(limit)
        val candidates = rows.values
          .filter(r => r.forestId == forestId && r.dispatchState == "queued")
          .toList
          .sortBy(r => (r.plantedAt, r.uuid))
          .take(bounded)
        val jobs = List.newBuilder[OutboxJob]
        candidates.foreach { row =>
          if Creation.plantAllowed(config, membershipFor(forestId, row.actor, row.workspaceId),
              row.actor, row.workspaceId, row.profile) then
            val attempt = row.attempts + 1L
            rows(row.uuid) = row.copy(dispatchState = "dispatched", attempts = attempt,
              dispatchedAt = Some(nowMillis))
            jobs += OutboxJob(row.forestId, row.uuid, Creation.canonicalId(row.uuid),
              row.workspaceId, row.profile, row.plantedAt, attempt)
          else
            // Dispatch-time cancellation (spec §2.4): terminal Failed, audited-equivalent,
            // never dispatched, never claimable.
            rows(row.uuid) = row.copy(phase = CreationPhase.Failed,
              settledAt = Some(nowMillis), reason = Some("accessRevoked"),
              dispatchState = "settled")
        }
        jobs.result()
      finally lock.unlock()

    def abandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int): List[OutboxJob] =
      lock.lock()
      try
        val bounded = Creation.validateTakeLimit(limit)
        rows.values
          .filter(r =>
            r.forestId == forestId && r.dispatchState == "dispatched" &&
              r.phase == CreationPhase.Pending &&
              r.dispatchedAt.exists(_ <= dispatchedThroughMillis))
          .toList
          .sortBy(r => (r.dispatchedAt.getOrElse(Long.MaxValue), r.uuid))
          .take(bounded)
          .map(r => OutboxJob(r.forestId, r.uuid, Creation.canonicalId(r.uuid),
            r.workspaceId, r.profile, r.plantedAt, r.attempts))
      finally lock.unlock()

    def plantChoices(actor: ActorId, forestId: ForestId): List[(WorkspaceId, String)] =
      lock.lock()
      try
        val memberships = grants.toList.collect {
          case ((a, ws), gs) if a == actor => Membership(forestId, a, ws, gs)
        }
        Creation.plantChoices(config, memberships)
      finally lock.unlock()

    def settle(
        forestId: ForestId,
        uuid: String,
        expectedAttempt: Long,
        outcome: SettleOutcome,
        nowMillis: Long,
    ): SettleReply =
      lock.lock()
      try
        settleAttempts.synchronized {
          settleAttempts(uuid) = settleAttempts.getOrElse(uuid, 0) + 1
        }
        // One-shot fault injection (test thread only).
        val shouldFail = settleFailures.synchronized(settleFailures.contains(uuid))
        val shouldFailPersistent =
          persistentSettleFailures.synchronized(persistentSettleFailures.contains(uuid))
        if shouldFail then
          settleFailures.synchronized { settleFailures -= uuid }
          throw new RuntimeException("injected settle failure")
        else if shouldFailPersistent then
          throw new RuntimeException("injected persistent settle failure")
        rows.get(uuid).filter(_.forestId == forestId) match
          case None => SettleReply.Unknown
          case Some(row) =>
            if row.dispatchState != "dispatched" || row.attempts != expectedAttempt then
              SettleReply.Stale
            else if row.phase != CreationPhase.Pending then SettleReply.Stale
            else
              outcome match
                case SettleOutcome.Confirmed =>
                  rows(uuid) = row.copy(phase = CreationPhase.Confirmed,
                    settledAt = Some(nowMillis), dispatchState = "settled")
                  SettleReply.Settled(CreationPhase.Confirmed)
                case SettleOutcome.Failed(reason) =>
                  rows(uuid) = row.copy(phase = CreationPhase.Failed,
                    settledAt = Some(nowMillis), reason = Some(reason),
                    dispatchState = "settled")
                  SettleReply.Settled(CreationPhase.Failed)
                case SettleOutcome.Uncertain(reason) =>
                  rows(uuid) = row.copy(phase = CreationPhase.Uncertain,
                    settledAt = Some(nowMillis), reason = Some(reason),
                    dispatchState = "settled")
                  SettleReply.Settled(CreationPhase.Uncertain)
      finally lock.unlock()

    override def close(): Unit = ()

    private def rowView(row: Row): CreationView =
      CreationView(row.forestId, row.commandId, row.uuid, Creation.canonicalId(row.uuid),
        row.workspaceId, row.profile, row.plantedAt, row.phase, row.settledAt, row.reason)

  // ------------------------------------------------------------------ scripted adapter

  private final class ScriptedCanvasAdapter(
      createFn: CanvasCreateRequest => IO[CanvasCreateReply],
      lookupFn: (String, String, String) => IO[CanvasLookupReply],
  ) extends CanvasAdapter:
    val createCalls = new AtomicInteger(0)
    val lookupCalls = new AtomicInteger(0)
    val createRequests = new ConcurrentLinkedQueue[CanvasCreateRequest]()

    def create(request: CanvasCreateRequest): IO[CanvasCreateReply] =
      createCalls.incrementAndGet()
      createRequests.add(request)
      createFn(request)

    def lookup(uuid: String, workspaceId: String, profile: String): IO[CanvasLookupReply] =
      lookupCalls.incrementAndGet()
      lookupFn(uuid, workspaceId, profile)

    override def close(): Unit = ()

  // ------------------------------------------------------------------ harness

  private def newPermits(n: Int): Semaphore[IO] = Semaphore[IO](n).unsafeRunSync()

  private def context(
      store: CreationStore,
      adapter: CanvasAdapter,
      permits: Semaphore[IO] = newPermits(2),
      pollMs: Long = PollMs,
      callTimeoutMs: Long = 60000L,
      recoverMs: Long = 1000000L,
  ): CreationWorker.WorkerContext =
    CreationWorker.WorkerContext(
      forestId = forest,
      store = store,
      adapter = adapter,
      dbPermits = permits,
      pollMs = pollMs,
      backoffMaxMs = pollMs * 2,
      recoverMs = recoverMs,
      callTimeoutMs = callTimeoutMs,
      plantConfig = CreationConfig.Synthetic,
    )

  private def startWorker(ctx: CreationWorker.WorkerContext): Fiber[IO, Throwable, Unit] =
    CreationWorker.loop(ctx).start.unsafeRunSync()

  private def stop(fiber: Fiber[IO, Throwable, Unit]): Unit =
    fiber.cancel.unsafeRunSync()
    fiber.join.void.unsafeRunSync() // never fails; bounded by cancel completion

  private def plantOne(
      store: WorkerTestCreationStore,
      uuid: String = U1,
      commandId: String = "plant-1",
      actor: ActorId = ana,
      workspace: WorkspaceId = oak,
      profile: String = "scout",
      now: Long = 1000L,
  ): Unit =
    store.plant(Plant(forest, actor, CommandId(commandId), workspace, profile), uuid, now)
    ()

  private def awaitPhase(
      store: WorkerTestCreationStore,
      uuid: String,
      phase: CreationPhase,
  ): Boolean =
    val deadline = System.nanoTime() + WaitMs * 1000000L
    var done = false
    while !done && System.nanoTime() < deadline do
      done = store.reconcile(forest, uuid).exists(_.phase == phase)
      if !done then Thread.sleep(PollMs)
    done

  private def awaitCalls(counter: AtomicInteger, expected: Int): Boolean =
    val deadline = System.nanoTime() + WaitMs * 1000000L
    var done = false
    while !done && System.nanoTime() < deadline do
      done = counter.get() >= expected
      if !done then Thread.sleep(PollMs)
    done

  private def alwaysAccept: CanvasCreateRequest => IO[CanvasCreateReply] =
    _ => IO.pure(CanvasCreateReply.Accepted)

  private def alwaysFound: (String, String, String) => IO[CanvasLookupReply] =
    (_, _, _) => IO.pure(CanvasLookupReply.Found)

  private def recoveryRef: Ref[IO, Long] = Ref.of[IO, Long](0L).unsafeRunSync()

  // ------------------------------------------------------------------ tests

  test("definite accepted reply settles Confirmed; effect exactly once; no re-dispatch") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    val adapter = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val fiber = startWorker(context(store, adapter))
    try
      assert(awaitPhase(store, U1, CreationPhase.Confirmed), "creation never confirmed")
      assertEquals(adapter.createCalls.get(), 1)
      assertEquals(adapter.createRequests.peek().uuid, U1)
      // After confirmation the job is settled: a later takeWork finds nothing and the
      // effect is never repeated.
      stop(fiber)
      assertEquals(store.takeWork(forest, 1, System.currentTimeMillis()), Nil)
      assertEquals(adapter.createCalls.get(), 1)
    finally stop(fiber)
  }

  test("definite adapter refusal settles Failed with the closed code; NO lookup, no second create") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    val adapter = new ScriptedCanvasAdapter(
      _ => IO.pure(CanvasCreateReply.Refused("unknownProfile")),
      (_, _, _) => IO.pure(CanvasLookupReply.NotFound))
    val fiber = startWorker(context(store, adapter))
    try
      assert(awaitPhase(store, U1, CreationPhase.Failed), "refusal never settled")
      assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("unknownProfile"))
      assertEquals(adapter.lookupCalls.get(), 0)
      assertEquals(adapter.createCalls.get(), 1)
    finally stop(fiber)
  }

  test("refusal codes outside the closed set collapse to the generic definite 'refused'") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    val adapter = new ScriptedCanvasAdapter(
      _ => IO.pure(CanvasCreateReply.Refused("weird-peer-code")),
      alwaysFound)
    val fiber = startWorker(context(store, adapter))
    try
      assert(awaitPhase(store, U1, CreationPhase.Failed))
      assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("refused"))
    finally stop(fiber)
  }

  test("connect failure is DEFINITE Failed(unreachable); handshake failure Failed(handshakeFailed)") {
    val store = new WorkerTestCreationStore()
    plantOne(store, U1, "plant-connect")
    val connectAdapter = new ScriptedCanvasAdapter(
      _ => IO.raiseError(new CanvasConnectError("down")), alwaysFound)
    val fiber1 = startWorker(context(store, connectAdapter))
    try
      assert(awaitPhase(store, U1, CreationPhase.Failed))
      assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("unreachable"))
      assertEquals(connectAdapter.lookupCalls.get(), 0)
    finally stop(fiber1)

    plantOne(store, U2, "plant-handshake")
    val handshakeAdapter = new ScriptedCanvasAdapter(
      _ => IO.raiseError(new CanvasHandshakeError("bad peer")), alwaysFound)
    val fiber2 = startWorker(context(store, handshakeAdapter))
    try
      assert(awaitPhase(store, U2, CreationPhase.Failed))
      assertEquals(store.reconcile(forest, U2).flatMap(_.reason), Some("handshakeFailed"))
      assertEquals(handshakeAdapter.lookupCalls.get(), 0)
    finally stop(fiber2)
  }

  test("ambiguous create error → read-only SAME-uuid lookup; found settles Confirmed; NO second create") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    val adapter = new ScriptedCanvasAdapter(
      _ => IO.raiseError(new CanvasIoError("reply timed out")),
      (uuid, _, _) => IO.pure(if uuid == U1 then CanvasLookupReply.Found else CanvasLookupReply.NotFound))
    val fiber = startWorker(context(store, adapter))
    try
      assert(awaitPhase(store, U1, CreationPhase.Confirmed), "ambiguous create never resolved")
      assertEquals(adapter.createCalls.get(), 1) // never re-created
      assertEquals(adapter.lookupCalls.get(), 1)
    finally stop(fiber)
  }

  test("ambiguous create error with unresolved lookup → terminal Uncertain(lookupUnresolved)") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    val adapter = new ScriptedCanvasAdapter(
      _ => IO.raiseError(new CanvasIoError("malformed")),
      (_, _, _) => IO.pure(CanvasLookupReply.NotFound))
    val fiber = startWorker(context(store, adapter))
    try
      assert(awaitPhase(store, U1, CreationPhase.Uncertain))
      assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("lookupUnresolved"))
      assertEquals(adapter.createCalls.get(), 1)
    finally stop(fiber)
  }

  test("ambiguous create error with FAILING lookup also settles Uncertain (never re-created)") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    val adapter = new ScriptedCanvasAdapter(
      _ => IO.raiseError(new CanvasIoError("transport")),
      (_, _, _) => IO.raiseError(new CanvasIoError("lookup down")))
    val fiber = startWorker(context(store, adapter))
    try
      assert(awaitPhase(store, U1, CreationPhase.Uncertain))
      assertEquals(adapter.createCalls.get(), 1)
      assertEquals(adapter.lookupCalls.get(), 1)
    finally stop(fiber)
  }

  test("worker backstop timeout on a hung create is AMBIGUOUS (lookup resolves; no second create)") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    val adapter = new ScriptedCanvasAdapter(
      _ => IO.sleep(2000.millis).as(CanvasCreateReply.Accepted), // hangs past the backstop
      alwaysFound)
    // callTimeoutMs 30 → backstop 120ms « 2000ms hang.
    val fiber = startWorker(context(store, adapter, callTimeoutMs = 30L))
    try
      assert(awaitPhase(store, U1, CreationPhase.Confirmed), "timed-out create never resolved")
      assertEquals(adapter.createCalls.get(), 1)
    finally stop(fiber)
  }

  test("crash after take (before settle) + restart-take: recovery confirms via lookup, never re-creates") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    // First "process": the adapter RECORDS the create, then hangs forever (simulating a
    // remote success whose response/ack never lands). Cancelling the worker fiber then is
    // the crash: the job stays dispatched+Pending (abandoned-dispatch state).
    val gate = Deferred[IO, Unit].unsafeRunSync()
    val crashed = new ScriptedCanvasAdapter(_ => gate.get.as(CanvasCreateReply.Accepted), alwaysFound)
    val fiber1 = startWorker(context(store, crashed))
    assert(awaitCalls(crashed.createCalls, 1), "crashed worker never dispatched")
    stop(fiber1) // CRASH: cancelled mid-effect; no settle happened.
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Pending))

    // Second "process": startup recovery must rediscover the abandoned dispatch (READ-ONLY),
    // look it up by the SAME uuid and settle — with ZERO creates on the new adapter.
    val restarted = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val fiber2 = startWorker(context(store, restarted))
    try
      assert(awaitPhase(store, U1, CreationPhase.Confirmed), "restart recovery never confirmed")
      assertEquals(restarted.createCalls.get(), 0) // never re-created after a crash
      assertEquals(restarted.lookupCalls.get(), 1)
    finally stop(fiber2)
  }

  test("revocation: takeWork cancels the job (accessRevoked); the adapter is NEVER called") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    assert(store.revoke(ana, oak, StoreGrant.Plant))
    val adapter = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val fiber = startWorker(context(store, adapter))
    try
      assert(awaitPhase(store, U1, CreationPhase.Failed), "revoked job was never cancelled")
      assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("accessRevoked"))
      assertEquals(adapter.createCalls.get(), 0)
    finally stop(fiber)
  }

  test("CAS guard: wrong attempt / duplicate settle are Stale; a confirmed creation never re-dispatches") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    // Manual dispatch + settle through the REAL store CAS semantics.
    val job = store.takeWork(forest, 1, 2000L).head
    assertEquals(store.settle(forest, U1, job.attempt + 5L, SettleOutcome.Confirmed, 3000L),
      SettleReply.Stale)
    assertEquals(store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 3000L),
      SettleReply.Settled(CreationPhase.Confirmed))
    // Duplicate/delayed settle: Stale, no state change.
    assertEquals(store.settle(forest, U1, job.attempt, SettleOutcome.Failed("late"), 4000L),
      SettleReply.Stale)
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Confirmed))
    // A worker run finds NOTHING to dispatch (the job is settled).
    val adapter = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val fiber = startWorker(context(store, adapter))
    try
      Thread.sleep(50)
      assertEquals(adapter.createCalls.get(), 0)
    finally stop(fiber)
  }

  test("binding violation settles Failed(bindingInvalid) BEFORE any adapter call") {
    val store = new WorkerTestCreationStore()
    val adapter = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val ctx = context(store, adapter)
    // Craft a mismatched job (conversationId does not match the canonical uuid) — the real
    // store would never hand this out; the worker must refuse it locally and definitely.
    val corrupted = OutboxJob(forest, U1, ConversationId("canvas:not-the-uuid"), oak, "scout",
      1000L, 1L)
    assertEquals(CreationWorker.validateBinding(ctx, corrupted), Some("bindingInvalid"))
    val nonCanonical = corrupted.copy(uuid = "uuid-0001")
    assertEquals(CreationWorker.validateBinding(ctx, nonCanonical), Some("bindingInvalid"))
    // The dispatch path with a bad binding never touches the adapter (settle answers Unknown
    // because the store never reserved this job — logged, never retried).
    CreationWorker.dispatchJob(ctx, corrupted, recoveryRef).unsafeRunSync()
    assertEquals(adapter.createCalls.get(), 0)
    assertEquals(adapter.lookupCalls.get(), 0)
    // Workspace outside the injected config is a binding violation too.
    val foreignWorkspace = corrupted.copy(
      conversationId = Creation.canonicalId(U1),
      workspaceId = SyntheticSeed.maple)
    assertEquals(CreationWorker.validateBinding(ctx, foreignWorkspace), Some("bindingInvalid"))
  }

  test("dispatch binding: a job from another forest is bindingInvalid, never dispatched") {
    val store = new WorkerTestCreationStore()
    val adapter = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val ctx = context(store, adapter)
    val foreignForest = OutboxJob(ForestId("other-forest"), U1,
      Creation.canonicalId(U1), oak, "scout", 1000L, 1L)
    assertEquals(CreationWorker.validateBinding(ctx, foreignForest), Some("bindingInvalid"))
    CreationWorker.dispatchJob(ctx, foreignForest, recoveryRef).unsafeRunSync()
    assertEquals(adapter.createCalls.get(), 0)
    assertEquals(adapter.lookupCalls.get(), 0)
  }

  test("recovery NEVER settles a binding verdict: drifted registration stays Uncertain") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    // Dispatch manually (the store hands the job out), then simulate the worker crash:
    // the job stays dispatched+Pending.
    val job = store.takeWork(forest, 1, 2000L).head
    assert(job.attempt == 1L)
    // Registration DRIFTS between dispatch and recovery: oak is no longer registered in the
    // recovery context's config. A prior remote success is still possible, so recovery must
    // NOT settle the definite Failed the dispatch-path binding check would have produced.
    val drifted = CreationConfig.Synthetic.copy(registeredWorkspaces = Set.empty)
    val adapter = new ScriptedCanvasAdapter(
      alwaysAccept,
      (_, _, _) => IO.pure(CanvasLookupReply.NotFound))
    val fiber = startWorker(context(store, adapter).copy(plantConfig = drifted))
    try
      assert(awaitPhase(store, U1, CreationPhase.Uncertain),
        "drifted recovery never settled")
      assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("lookupUnresolved"))
      assertEquals(adapter.createCalls.get(), 0) // recovery NEVER creates
    finally stop(fiber)
  }

  test("recovery of a DRIFTED job that the remote DID establish settles Confirmed") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    store.takeWork(forest, 1, 2000L).head // dispatch + crash (no settle)
    val drifted = CreationConfig.Synthetic.copy(registeredWorkspaces = Set.empty)
    val adapter = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val fiber = startWorker(context(store, adapter).copy(plantConfig = drifted))
    try
      // Found positively establishes the remote effect regardless of local drift.
      assert(awaitPhase(store, U1, CreationPhase.Confirmed))
      assertEquals(adapter.createCalls.get(), 0)
    finally stop(fiber)
  }

  test("permits are NOT held during the network phase (all acquirable while the adapter blocks)") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    val permits = newPermits(2)
    val started = Deferred[IO, Unit].unsafeRunSync()
    val gate = Deferred[IO, Unit].unsafeRunSync()
    val adapter = new ScriptedCanvasAdapter(
      _ => started.complete(()) *> gate.get.as(CanvasCreateReply.Accepted),
      alwaysFound)
    val fiber = startWorker(context(store, adapter, permits = permits))
    try
      // Bounded: the worker must reach the adapter call.
      started.get.timeout(5.seconds).attempt.unsafeRunSync() match
        case Right(_) => ()
        case Left(error) => fail(s"worker never reached the adapter: $error")
      // The adapter is now BLOCKED inside create: BOTH db permits must be acquirable —
      // the worker released them before the network call (contract §1.1).
      val acquireAll =
        permits.permit.use(_ => permits.permit.use(_ => IO.unit)).timeout(2.seconds).attempt
      acquireAll.unsafeRunSync() match
        case Right(_) => ()
        case Left(error) => fail(s"permits were held during the network phase: $error")
      gate.complete(()).unsafeRunSync() // let the create finish → Confirmed
      assert(awaitPhase(store, U1, CreationPhase.Confirmed))
    finally
      gate.complete(()).unsafeRunSync()
      stop(fiber)
  }

  test("settle-store failure schedules the periodic recovery; the job still settles via lookup") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    store.failNextSettle(U1) // the Confirmed settle fails once (injected)
    val adapter = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val fiber = startWorker(context(store, adapter))
    try
      // The dispatch-path settle failure marks the recovery deadline as due; ONE bounded
      // pass rediscovers the dispatched-pending job and settles it via the SAME-uuid lookup.
      // Recovery-path settles never re-trigger (no recursion, no hammering, no re-create).
      assert(awaitPhase(store, U1, CreationPhase.Confirmed), "settle-failure recovery never landed")
      assertEquals(adapter.createCalls.get(), 1) // still exactly one create attempt
      assertEquals(adapter.lookupCalls.get() >= 1, true)
    finally stop(fiber)
  }

  test("repeated settle failures never recurse: recovery is deadline-gated and bounded") {
    val store = new WorkerTestCreationStore()
    plantOne(store)
    // Fail EVERY settle attempt: the dispatch settle fails, the recovery pass's settle fails
    // too — but recovery-path settles do NOT schedule further passes, so the loop stays
    // bounded (no recursion, no hammering) and never re-creates.
    store.failSettlesPersistent(U1) // EVERY settle attempt fails
    var settleAttempts = 0
    val adapter = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val fiber = startWorker(context(store, adapter, recoverMs = 30L))
    try
      Thread.sleep(120)
      settleAttempts = store.settleCallsForTest(U1)
      // Bounded: dispatch + the deadline-gated passes — a handful, NOT a loop (recovery-path
      // settles never re-schedule; the periodic deadline alone retries).
      assert(settleAttempts >= 1 && settleAttempts <= 8,
        s"settle attempts escaped the bounded budget: $settleAttempts")
      assertEquals(adapter.createCalls.get(), 1) // never re-created
      // The row is still dispatched+Pending (no settle ever committed): recoverable later.
      assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Pending))
    finally stop(fiber)
  }

  test("idle worker backs off without spinning and keeps permits free") {
    val store = new WorkerTestCreationStore() // nothing planted: the loop only idles
    val adapter = new ScriptedCanvasAdapter(alwaysAccept, alwaysFound)
    val permits = newPermits(1)
    val fiber = startWorker(context(store, adapter, permits = permits, pollMs = 5L))
    try
      Thread.sleep(60)
      // Both the adapter (never called — nothing queued) and the permits (released after
      // every takeWork) stay free while the worker idles with backoff.
      assertEquals(adapter.createCalls.get(), 0)
      permits.permit.use(_ => IO.unit).timeout(2.seconds).unsafeRunSync()
      ()
    finally stop(fiber)
  }
