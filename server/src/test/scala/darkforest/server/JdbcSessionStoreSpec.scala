package darkforest.server

import cats.effect.IO
import darkforest.postgres.PgTestEnv
import munit.FunSuite
import scala.concurrent.duration.*

/**
 * Regression gate for [[JdbcSessionStore]] against a REAL PostgreSQL (e2e/diagnosis-500.md).
 *
 * pgjdbc 42.7.7's `PreparedStatement.setObject` has no `java.time.Instant` branch, so every
 * timestamp bound by the store must be wrapped as `java.sql.Timestamp` at the JDBC boundary —
 * otherwise `POST /dark-forest/test-session` (and every cookie resolution / health probe) fails
 * with HTTP 500. The in-memory suite cannot catch this class of bug because it never touches JDBC;
 * this spec exercises the real driver against the real SQL.
 *
 * Follows the repository PostgreSQL-test convention ([[darkforest.postgres.PgTestEnv]]): connection
 * settings come from `DF_PG_URL`/`DF_PG_USER`/`DF_PG_PASSWORD` or the gitignored
 * `target/verification/pg.env` written by `tools/engine/pg-lifecycle.sh start`. Like the postgres
 * and laws suites, it fails loudly when no database is configured — it never silently skips.
 *
 * Only the server-owned `df_server_test_sessions` table is touched, and it is truncated before and
 * after each test, so the synthetic fixture is never polluted across runs.
 */
class JdbcSessionStoreSpec extends FunSuite:

  private val cfg = PgTestEnv.get

  /** A fresh pool over the isolated fixture, an initialized (idempotent) and emptied store. */
  private def withStore[A](f: JdbcSessionStore => IO[A]): A =
    ServerTestSupport.runIO(
      JdbcPool
        .make(2, cfg.url, cfg.user, cfg.password)
        .use { pool =>
          val store = JdbcSessionStore(pool)
          for
            _ <- store.init
            _ <- truncate(pool)
            result <- f(store)
            _ <- truncate(pool)
          yield result
        }
    )

  private def truncate(pool: JdbcPool): IO[Unit] =
    pool.use { connection =>
      IO.blocking {
        val statement = connection.createStatement()
        try statement.execute("DELETE FROM df_server_test_sessions")
        finally statement.close()
      }
    }

  test("issue binds timestamps as java.sql.Timestamp and resolve authenticates the raw token") {
    withStore { store =>
      for
        session <- store.issue("ana", 1.hour)
        resolved <- store.resolve(session.rawToken)
        unknown <- store.resolve("not-a-real-token")
        empty <- store.resolve("")
        count <- store.liveCount
      yield
        // The old raw-Instant binding threw here against real PG ("Can't infer the SQL type").
        assertEquals(resolved, Some("ana"))
        assertEquals(unknown, None)
        assertEquals(empty, None)
        assert(session.expiresAt.isAfter(java.time.Instant.now()), "TTL expiry must be in the future")
        assertEquals(count, 1)
    }
  }

  test("an already-expired session neither authenticates nor counts as live") {
    withStore { store =>
      for
        // A negative TTL deterministically produces an already-past expiry (no sleep, no race).
        expired <- store.issue("ben", -1.seconds)
        resolved <- store.resolve(expired.rawToken)
        count <- store.liveCount
      yield
        assertEquals(resolved, None)
        assertEquals(count, 0)
    }
  }

  test("liveCount tracks every issued session across the JDBC boundary; each authenticates") {
    withStore { store =>
      for
        ana <- store.issue("ana", 1.hour)
        ben <- store.issue("ben", 1.hour)
        rae <- store.issue("rae", 1.hour)
        anaResolved <- store.resolve(ana.rawToken)
        benResolved <- store.resolve(ben.rawToken)
        raeResolved <- store.resolve(rae.rawToken)
        count <- store.liveCount
      yield
        assertEquals(List(anaResolved, benResolved, raeResolved), List(Some("ana"), Some("ben"), Some("rae")))
        assertEquals(count, 3)
    }
  }
