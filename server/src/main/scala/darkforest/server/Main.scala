package darkforest.server

import cats.effect.{ExitCode, IO, IOApp, Ref, Resource}
import cats.effect.std.Semaphore
import cats.syntax.all.*
import darkforest.core.ForestId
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
        allResources(config).use { port =>
          IO(println(banner(config, port))) *> IO.never.as(ExitCode.Success)
        }

  private def allResources(config: ServerConfig): Resource[IO, Int] =
    for
      pool <- JdbcPool.make(config.dbConcurrency, config.pgUrl, config.pgUser, config.pgPassword)
      store <- Resource.eval(PgIntegration.bootstrap(pool, config))
      // Released after the server stops (reverse acquisition order): sockets first, store last.
      _ <- Resource.make(IO.unit)(_ => IO(store.close()))
      sessions <- Resource.eval(PgIntegration.sessionStore(pool))
      reads = JdbcForestReads(pool, ForestId(config.forestId))
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](config.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      deps = ServerDeps(store, reads, sessions, config, dbPermits, changeSignal, ready, hub, peerBuckets)
      port <- ServerApp.start(deps, hub)
    yield port

  private def banner(config: ServerConfig, port: Int): String =
    val assets = config.assetRoot.map(_.toString).getOrElse("<unset: asset routes disabled>")
    s"""[darkforest] M1 server listening on http://${config.bindHost}:$port
       |  mount:        /dark-forest/  (assets: $assets)
       |  postgres:     loopback via DF_PG_URL (migrations idempotent; seed only when empty)
       |  sessions:     synthetic test-cookie policy, TTL ${config.sessionTtlSeconds}s
       |  window poll:  ${config.windowPollMs}ms + change wakeups
       |  db bound:     ${config.dbConcurrency}
       |  forest:       ${config.forestId}
       |  shutdown:     SIGINT/SIGTERM closes sockets and releases the pool""".stripMargin
