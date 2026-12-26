package darkforest.server

import cats.effect.{IO, Resource}
import cats.effect.syntax.all.*
import darkforest.core.{
  ManageAction,
  ManageOutcome,
  ManageRequest,
  ManageTarget,
  SyntheticSeed,
}
import darkforest.postgres.{PgStore, PgTestEnv}
import java.sql.DriverManager
import munit.FunSuite

/**
 * Focused REAL-PG integration for the M4 feature-config wiring (server/m4-contract.md §2/§9):
 * [[PgIntegration.bootstrap]] relays the EXPLICIT [[ServerConfig]] M4 switches BY NAME through
 * the 6-arg `PgStore.createForServer` overload (m4-pg.md §3) — the store-side
 * [[ManageConfig]]/[[ExplanationConfig]] states are the config states (absent = the fail-closed
 * `Disabled` default), NEVER a grant source (the grant is the ACTUAL same-workspace Read+Manage
 * membership, §5). Synthetic fixture only ([[PgTestEnv]] — loopback disposable PG; fails LOUDLY,
 * never silently skips).
 *
 * ISOLATION: the SAME discipline as [[PgLiveWindowIntegrationSpec]] — a FRESH run-owned isolated
 * schema PER TEST (generated safe lower-case name, `CREATE SCHEMA` WITHOUT `IF NOT EXISTS` so a
 * collision fails loudly), scoped via `?currentSchema=...` and asserted ACTIVE BEFORE bootstrap;
 * NO `DROP`/reset (the disposable container reclaims it); URL/credentials are never printed.
 *
 * PINS (functional evidence only — NO endpoints, NO new side effects):
 *  1. DISABLED bootstrap: the store still implements BOTH M4 algebras, but EVERY manage request
 *     is refused with per-target `Unavailable` BEFORE any reservation — and the command key
 *     stays FREE (an identical second submit is NOT a replay: nothing was reserved).
 *  2. ENABLED bootstrap: the SAME request reserves for real (ana holds the ACTUAL
 *     Read+Claim+Plant+Manage membership on `oak`): the batch is NOT blanket-`Unavailable`, and
 *     an identical second submit REPLAYS the recorded reply (replayed = true, EXACT same
 *     ordered results) through real SQL.
 *  3. §5 same-workspace SQL: `JdbcForestReads.manageWorkspacesFor` answers the EXACT authorized
 *     set (ana/ben = {oak}; rae = {} — Read-only is NOT manage access), `manageTargetsAuthorized`
 *     is true for ana's target and false for a Read-only actor, and NO cross-workspace union
 *     exists (nobody has a `maple` membership).
 */
class PgM4IntegrationSpec extends FunSuite:

  private val env = PgTestEnv.get
  private val forest = SyntheticSeed.forestId // ForestId("main")
  private val standardDbConcurrency = 4

  // ---- fresh run-owned ISOLATED schema PER TEST (same discipline as PgLiveWindowIntegrationSpec)
  private def generateSafeSchemaName(): String =
    "m4pg_" + java.util.UUID.randomUUID().toString.replace("-", "").take(16)

  private def createIsolatedSchema(schema: String): Unit =
    val conn = DriverManager.getConnection(env.url, env.user, env.password)
    try
      val stmt = conn.createStatement()
      try stmt.execute(s"CREATE SCHEMA $schema") // safe generated lower-case name; collision => loud failure
      finally stmt.close()
    finally conn.close()

  private def scopedUrl(schema: String): String =
    val sep = if env.url.contains("?") then "&" else "?" // handle an existing query delimiter
    s"${env.url}${sep}currentSchema=$schema"

  private def currentSchema(pool: JdbcPool): IO[String] =
    pool.use { conn =>
      IO.blocking {
        val stmt = conn.createStatement()
        try
          val rs = stmt.executeQuery("SELECT current_schema()")
          try
            if rs.next() then rs.getString(1) else ""
          finally rs.close()
        finally stmt.close()
      }
    }

  /**
   * Real [[JdbcPool]] + [[PgIntegration.bootstrap]] under `Resource.make` (release == close,
   * mirroring Main) with the EXPLICIT M4 switch states. A FRESH isolated schema is generated +
   * created + scoped PER TEST; the private schema is asserted ACTIVE BEFORE bootstrap. The
   * bootstrapped store is ALWAYS released afterwards.
   */
  private def withBootstrappedM4[A](
      manageEnabled: Boolean,
      explainEnabled: Boolean,
  )(f: (PgStore, JdbcPool) => IO[A]): A =
    val schema = generateSafeSchemaName() // FRESH per test (order-independent)
    createIsolatedSchema(schema)
    val url = scopedUrl(schema) // scoped ONCE per test
    val config = ServerConfig(
      bindHost = "127.0.0.1",
      port = 0,
      pgUrl = url,
      pgUser = env.user,
      pgPassword = env.password,
      assetRoot = None,
      sessionTtlSeconds = 3600L,
      dbConcurrency = standardDbConcurrency,
      windowPollMs = 250L,
      ingestToken = None,
      allowedHosts = Set.empty,
      forestId = SyntheticSeed.forestId.value,
      m4ManageEnabled = manageEnabled,
      m4ExplainEnabled = explainEnabled,
    )
    ServerTestSupport.runIO(
      JdbcPool.make(standardDbConcurrency, url, env.user, env.password).use { pool =>
        for
          active <- currentSchema(pool)
          _ <- IO(assert(active == schema, "the scoped JDBC URL must activate the generated private schema"))
          result <- Resource
            .make(PgIntegration.bootstrap(pool, config))(s => IO.blocking(s.close()))
            .use {
              case store: PgStore => f(store, pool)
              case other =>
                IO.raiseError(new IllegalStateException(
                  s"bootstrap did not yield a PgStore: ${other.getClass.getName}"))
            }
        yield result
      }
    )

  private def manageRequest(commandId: String): ManageRequest =
    ManageRequest(
      forestId = forest,
      actor = SyntheticSeed.ana,
      commandId = darkforest.core.CommandId(commandId),
      action = ManageAction.Archive,
      targets = List(ManageTarget(SyntheticSeed.targetConv, 7L)), // the seeded revision
    )

  test("DISABLED bootstrap: every manage request is refused BEFORE any reservation (key stays free)") {
    withBootstrappedM4(manageEnabled = false, explainEnabled = false) { (store, _) =>
      IO {
        // The store STILL implements both algebras (the switch gates BEHAVIOR, not the type).
        assert(store.isInstanceOf[darkforest.core.ManagementStore])
        assert(store.isInstanceOf[darkforest.core.management.ExplanationStore])
        val mg = store.asInstanceOf[darkforest.core.ManagementStore]

        val first = mg.submitManage(manageRequest("cmd-m4-pg-disabled-1"), System.currentTimeMillis())
        assertEquals(first.replayed, false)
        assertEquals(first.results.map(_.outcome).toSet, Set[ManageOutcome](ManageOutcome.Unavailable),
          "DISABLED refuses EVERY target with Unavailable BEFORE any reservation")

        // The command key stays FREE: an identical second submit is NOT a replay (nothing was
        // reserved — the same ID stays available for a corrected attempt under an enabled config).
        val second = mg.submitManage(manageRequest("cmd-m4-pg-disabled-1"), System.currentTimeMillis())
        assertEquals(second.replayed, false, "DISABLED reserves NOTHING: the key was never claimed")
        assertEquals(second.results.map(_.outcome).toSet, Set[ManageOutcome](ManageOutcome.Unavailable))
      }
    }
  }

  test("ENABLED bootstrap: the SAME request reserves for real and an identical submit REPLAYS") {
    withBootstrappedM4(manageEnabled = true, explainEnabled = true) { (store, _) =>
      IO {
        val mg = store.asInstanceOf[darkforest.core.ManagementStore]
        val request = manageRequest("cmd-m4-pg-enabled-1")

        val first = mg.submitManage(request, System.currentTimeMillis())
        assertEquals(first.replayed, false)
        // ana holds the ACTUAL Read+Claim+Plant+Manage membership on oak: the batch is NOT
        // blanket-Unavailable (the switch is ON; the per-target decision is the store's).
        assert(first.results.exists {
            case darkforest.core.ManageResult(_, ManageOutcome.Unavailable, _) => false
            case _ => true
          },
          s"ENABLED must decide per target against the ACTUAL grant, not blanket-refuse: $first")

        // An identical second submit REPLAYS the recorded reply (EXACT same ordered results)
        // through real SQL — the reservation + receipt are durable.
        val second = mg.submitManage(request, System.currentTimeMillis())
        assertEquals(second.replayed, true, "the recorded receipt must replay for identical input")
        assertEquals(second.results.map(_.outcome), first.results.map(_.outcome),
          "the replay must carry the EXACT recorded ordered outcomes")
      }
    }
  }

  test("ENABLED bootstrap: the §5 same-workspace SQL answers the EXACT authorized set") {
    withBootstrappedM4(manageEnabled = true, explainEnabled = true) { (store, pool) =>
      val reads = JdbcForestReads(pool, forest)
      for
        anaWorkspaces <- reads.manageWorkspacesFor(SyntheticSeed.ana)
        benWorkspaces <- reads.manageWorkspacesFor(SyntheticSeed.ben)
        raeWorkspaces <- reads.manageWorkspacesFor(SyntheticSeed.rae)
        anaTarget <- reads.manageTargetsAuthorized(
          SyntheticSeed.ana, List(SyntheticSeed.targetConv.value))
        raeTarget <- reads.manageTargetsAuthorized(
          SyntheticSeed.rae, List(SyntheticSeed.targetConv.value))
      yield
        // The EXACT set: ana/ben hold the ACTUAL Read+Manage pair on oak; NOTHING else.
        assertEquals(anaWorkspaces, Set("oak"))
        assertEquals(benWorkspaces, Set("oak"))
        // Read-only is NOT manage access (rae): no global union, no ANY-workspace broadening.
        assertEquals(raeWorkspaces, Set.empty[String])
        // Per-target re-authorization: true for the actual owner-with-Manage, false for Read-only.
        assertEquals(anaTarget, true)
        assertEquals(raeTarget, false)
    }
  }
