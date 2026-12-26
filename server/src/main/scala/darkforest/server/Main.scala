package darkforest.server

import cats.effect.{ExitCode, IO, IOApp, Ref, Resource}
import cats.effect.std.Semaphore
import cats.syntax.all.*
import darkforest.core.{CreationConfig, ForestId}
import fs2.concurrent.SignallingRef

/**
 * M1 server entry point (server/contract.md §1).
 *
 * Startup: parse/validate env → bounded JDBC pool → migrations + seed-if-empty via A's
 * postgres module → PG-backed sessions → JDBC reads → bind the single loopback Ember
 * listener → print the banner (no secrets) → await shutdown. On SIGINT/SIGTERM the IOApp
 * cancels the resource scope, so every socket is closed and the store/pool are released.
 */
object Main extends IOApp:

  def run(args: List[String]): IO[ExitCode] =
    ServerConfig.fromEnv(sys.env.toMap) match
      case Left(message) =>
        IO(Console.err.println(s"[darkforest] configuration error: $message")) *>
          IO.pure(ExitCode.Error)
      case Right(config) =>
        allResources(config).use { case (port, store) =>
          IO(println(banner(config, port, store))) *> IO.never.as(ExitCode.Success)
        }

  private def allResources(config: ServerConfig): Resource[IO, (Int, darkforest.core.ForestStore)] =
    for
      pool <- JdbcPool.make(config.dbConcurrency, config.pgUrl, config.pgUser, config.pgPassword)
      // Resource.make binds the release to the ACQUISITION itself: the finalizer is registered the
      // moment bootstrap succeeds, so there is NO window between a separate Resource.eval and a
      // later Resource.make in which a cancelled fiber could strand an acquired store. createForServer's
      // close DRAINS the in-flight live-window lane reads (blocking), so it runs on the blocking
      // dispatcher (IO.blocking) — never the compute pool. Registered right after bootstrap => reverse
      // order releases it LAST, after ServerApp has released the watcher fibers and stopped sockets.
      store <- Resource.make(PgIntegration.bootstrap(pool, config))(s => IO.blocking(s.close()))
      sessions <- Resource.eval(PgIntegration.sessionStore(pool))
      reads = JdbcForestReads(pool, ForestId(config.forestId))
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](config.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      // M5 ISOLATED DEMO (server/m5-demo.md §1): the in-memory binding registry exists
      // ONLY under the explicit `DF_DEMO_MODE=synthetic` mode (absent = disabled;
      // unknown values already refused by ServerConfig). Synthetic tickets are IN MEMORY
      // ONLY — no PG table, no cookie, no log. The private entry point never wires this.
      demoBindings <- Resource.eval(
        if config.demoModeEnabled then IO.some(new DemoBindingRegistry()) else IO.pure(None))
      deps = ServerDeps(store, reads, sessions, config, dbPermits, changeSignal, ready, hub, peerBuckets,
        demoBindings = demoBindings)
      port <- ServerApp.start(deps, hub)
      // M3 outbox worker (server/m3-outbox.md): the Canvas adapter + ONE Resource-scoped
      // worker fiber over the CreationStore, started AFTER bootstrap and released FIRST on
      // shutdown (reverse acquisition order: worker cancelled -> adapter closed -> Ember
      // stopped -> ... -> store/pool closed). TEST-ONLY ServerApp fixtures NEVER acquire it.
      // Only bootstrapped stores that are CreationStores get a worker (PgStore is one).
      canvas <- CanvasAdapter.resource(config)
      _ <- store match
        case creation: darkforest.core.CreationStore =>
          CreationWorker.resource(CreationWorker.WorkerContext(
            forestId = ForestId(config.forestId),
            store = creation,
            adapter = canvas,
            dbPermits = dbPermits,
            pollMs = config.m3OutboxPollMs,
            backoffMaxMs = config.m3OutboxBackoffMaxMs,
            recoverMs = config.m3OutboxRecoverMs,
            callTimeoutMs = config.m3CanvasTimeoutMs,
            plantConfig = CreationConfig.Synthetic,
          ))
        case _ => Resource.pure(())
      // M4 synthetic worker (server/m4-contract.md §4/§6): ONE Resource-scoped fiber over
      // the ManagementStore + ExplanationStore algebras with the DETERMINISTIC SYNTHETIC
      // adapters (no network, no real action, no implicit explanations — request-only).
      // Started AFTER bootstrap, released with the M3 worker (reverse acquisition order).
      // The family switches (DF_M4_MANAGE / DF_M4_EXPLAIN, absent = disabled fail-closed)
      // gate the PULLS inside the worker independently of the store config: a disabled
      // family is never taken, so a disabled config has ZERO worker effects. Only
      // bootstrapped stores implementing BOTH algebras get the worker (PgStore is one).
      _ <- (store, store) match
        case (mg: darkforest.core.ManagementStore,
              es: darkforest.core.management.ExplanationStore) =>
          M4Worker.resource(M4Worker.WorkerContext(
            forestId = ForestId(config.forestId),
            manageStore = mg,
            explainStore = es,
            manageAdapter = new M4Worker.SyntheticAdapters.DeterministicManageAdapter,
            explainAdapter = new M4Worker.SyntheticAdapters.DeterministicExplanationAdapter,
            dbPermits = dbPermits,
            // Bounded poll/backoff/recover reuse the M3 outbox bounds (same class of work:
            // bounded dequeue + synthetic effect + CAS settle; server/m4-contract.md §6).
            pollMs = config.m3OutboxPollMs,
            backoffMaxMs = config.m3OutboxBackoffMaxMs,
            recoverMs = config.m3OutboxRecoverMs,
            callTimeoutMs = config.m3CanvasTimeoutMs,
            manageEnabled = config.m4ManageEnabled,
            explainEnabled = config.m4ExplainEnabled,
          ))
        case _ => Resource.pure(())
    yield (port, store)

  private def banner(config: ServerConfig, port: Int, store: darkforest.core.ForestStore): String =
    val assets = config.assetRoot.map(_.toString).getOrElse("<unset: asset routes disabled>")
    val m2Status =
      if store.isInstanceOf[darkforest.core.ForestReadStore] then "enabled (progressive forest)"
      else "disabled (store is not a ForestReadStore)"
    val outboxStatus =
      if store.isInstanceOf[darkforest.core.CreationStore] then "enabled"
      else "disabled (store is not a CreationStore)"
    // Synthetic-only adapter status: the loopback PORT is safe to print; the per-run NONCE
    // is NEVER rendered (server/m3-outbox.md §1.3/§5).
    val canvasStatus = config.m3FakeCanvasPort match
      case Some(port) => s"isolated loopback fake 127.0.0.1:$port (synthetic-only handshake)"
      case None => "in-process synthetic fake"
    // M4 status (server/m4-contract.md §2): the switch VALUES are the synthetic-injection
    // state only — no ids, no secrets, no effect details.
    val m4Status =
      (store.isInstanceOf[darkforest.core.ManagementStore],
       store.isInstanceOf[darkforest.core.management.ExplanationStore]) match
        case (true, true) =>
          s"manage ${if config.m4ManageEnabled then "synthetic" else "disabled"}, " +
            s"explain ${if config.m4ExplainEnabled then "synthetic" else "disabled"} " +
            "(DF_M4_MANAGE / DF_M4_EXPLAIN; absent = disabled)"
        case _ => "disabled (store lacks the M4 algebras)"
    // M5 isolated demo status (server/m5-demo.md §1): the switch VALUE is the synthetic
    // state only — no binding values, no account data, no tickets.
    val demoStatus =
      if config.demoModeEnabled then
        "isolated demo account picker ENABLED at /dark-forest/demo/ " +
          "(DF_DEMO_MODE=synthetic; NOT authentication; in-memory synthetic bindings only)"
      else "disabled (DF_DEMO_MODE absent; fail-closed default)"
    s"""[darkforest] M1 server listening on http://${config.bindHost}:$port
       |  mount:        /dark-forest/  (assets: $assets)
       |  postgres:     loopback via DF_PG_URL (migrations idempotent; seed only when empty)
       |  sessions:     synthetic test-cookie policy, TTL ${config.sessionTtlSeconds}s
       |  window poll:  ${config.windowPollMs}ms + change wakeups
       |  m2 stream:    $m2Status; payload budget ${config.m2PayloadBudgetBytes}B, revalidate ${config.m2RevalidateMs}ms
       |  db bound:     ${config.dbConcurrency}
       |  m3 outbox:    worker $outboxStatus; canvas $canvasStatus; poll ${config.m3OutboxPollMs}ms, recover ${config.m3OutboxRecoverMs}ms
       |  m4 family:    $m4Status
       |  demo mode:    $demoStatus
       |  forest:       ${config.forestId}
       |  shutdown:     SIGINT/SIGTERM closes sockets and releases the pool""".stripMargin
