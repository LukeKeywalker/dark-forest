package darkforest.server

import cats.effect.IO
import cats.syntax.all.*
import darkforest.core.ForestStore
import darkforest.postgres.{PgStore, Seed}

/**
 * The ONE place the server touches A's `postgres` module (server/contract.md §7 gap G1).
 *
 * Reconciled against the actual `darkforest.postgres` sources (M1 build phase):
 *  - `PgStore.create(url, user, password)` constructs the store and applies migrations
 *    idempotently (`ensureSchema`); calling it again on an existing DB is a no-op refresh.
 *  - `Seed.seed(conn)` fully resets mutable state to the deterministic [[darkforest.core.SyntheticSeed]]
 *    baseline. That is correct for tests/laws ("every test/run starts from the same fixture")
 *    but destructive for a running server: re-seeding on every start would wipe claims and
 *    receipts across restarts. The server therefore seeds ONLY when the forest is empty
 *    (first start against a fresh disposable DB). On restart against an existing DB the seed
 *    is skipped, so claims/receipts survive — and migrations stay idempotent either way.
 *    The e2e harness gets a fresh fixture by creating a fresh disposable PG (A's
 *    `pg-lifecycle.sh`), not by re-seeding a live database.
 */
object PgIntegration:

  def bootstrap(pool: JdbcPool, config: ServerConfig): IO[ForestStore] =
    for
      store <- IO.blocking(PgStore.create(config.pgUrl, config.pgUser, config.pgPassword))
      empty <- forestEmpty(pool, config.forestId)
      _ <-
        if empty then
          pool.use(connection => IO.blocking(Seed.seed(connection)))
            .flatTap(_ => IO(Console.err.println("[darkforest] seeded synthetic fixture (empty forest)")))
        else
          IO(Console.err.println("[darkforest] existing forest data kept across restart (no re-seed)"))
    yield store

  private def forestEmpty(pool: JdbcPool, forestId: String): IO[Boolean] =
    pool.use { connection =>
      IO.blocking {
        val statement = connection.prepareStatement("SELECT count(*) FROM forests WHERE forest_id = ?")
        try
          statement.setString(1, forestId)
          val result = statement.executeQuery()
          try
            val count = if result.next() then result.getLong(1) else 0L
            count == 0L
          finally result.close()
        finally statement.close()
      }
    }

  def sessionStore(pool: JdbcPool): IO[SessionStore] =
    val store = new JdbcSessionStore(pool)
    store.init.as(store)
