package darkforest.server

import cats.effect.IO
import cats.effect.kernel.Outcome
import cats.effect.syntax.all.*
import cats.syntax.all.*
import darkforest.core.{ForestStore, ManageConfig}
import darkforest.core.management.ExplanationConfig
import darkforest.postgres.{PgStore, Seed}

/**
 * The ONE place the server touches A's `postgres` module (server/contract.md §7 gap G1).
 *
 * Reconciled against the actual `darkforest.postgres` sources (M1 build phase):
 *  - The server constructs the store via A's OPT-IN `PgStore.createForServer` factory
 *    (m2-C-livewindow-1835), which migrates EXACTLY as `PgStore.create` does (idempotent
 *    `ensureSchema`; calling it again on an existing DB is a no-op refresh) and adds dedicated,
 *    non-waiting, fixed per-store read-only lanes used EXCLUSIVELY by the existing
 *    `windowWithCoverage` live reads. `liveWindowLanes` = `config.dbConcurrency` (validated 1..16
 *    by ServerConfig). NO new default behavior; commands/watcher/baselines/probes/grants unchanged.
 *    The M4 feature configs are relayed BY NAME through the 6-arg overload (m4-pg.md §3):
 *    `PgIntegration` maps `config.m4ManageEnabled` / `config.m4ExplainEnabled` onto
 *    `ManageConfig.Synthetic|Disabled` and `ExplanationConfig.Synthetic|Disabled` (server/
 *    m4-contract.md §2) — the store boundary and the session boundary share ONE config source.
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
    // A's OPT-IN server factory (m2-C-livewindow-1835): `liveWindowLanes` = config.dbConcurrency
    // (validated 1..16 by ServerConfig, matching createForServer's lane bound). The factory
    // migrates EXACTLY as `create` does and adds dedicated, non-waiting, fixed per-store
    // read-only lanes used EXCLUSIVELY by the existing windowWithCoverage live reads — NO new
    // default behavior and NO effect on commands/watcher/baselines/probes/grants. The seed step runs
    // under guaranteeCase: on a NON-SUCCESS outcome (error or cancellation) the store is closed before
    // the outcome propagates, so a failed/canceled bootstrap releases the store rather than stranding
    // it. On success the store is returned and Main's Resource.make finalizer closes it exactly once
    // (no duplicate close). (Acquisition itself is under Main's Resource.make.)
    // The M4 feature configs (m4-pg.md §3) are relayed BY NAME through the SAME factory
    // overload the M4 build slot added: the store-side ManageConfig/ExplanationConfig switches
    // are the EXPLICIT ServerConfig states (absent = the fail-closed Disabled default), NEVER
    // a grant source (the grant is the ACTUAL same-workspace Read+Manage membership, §5).
    val created: IO[PgStore] =
      IO.blocking(PgStore.createForServer(
        config.pgUrl, config.pgUser, config.pgPassword, config.dbConcurrency,
        manageConfig =
          if config.m4ManageEnabled then ManageConfig.Synthetic else ManageConfig.Disabled,
        explanationConfig =
          if config.m4ExplainEnabled then ExplanationConfig.Synthetic
          else ExplanationConfig.Disabled,
      ))
    created.flatMap { store =>
      val seedStep: IO[Unit] =
        forestEmpty(pool, config.forestId).flatMap {
          case true =>
            pool.use(connection => IO.blocking(Seed.seed(connection)))
              .flatTap(_ => IO(Console.err.println("[darkforest] seeded synthetic fixture (empty forest)")))
          case false =>
            IO(Console.err.println("[darkforest] existing forest data kept across restart (no re-seed)"))
        }
      seedStep
        .guaranteeCase { outcome =>
          outcome match
            case Outcome.Succeeded(_) => IO.unit
            // Errored OR Canceled: release the store on a failed/canceled bootstrap.
            case _                    => IO.blocking(store.close())
        }
        .as(store)
    }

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

  /**
   * M5 PRIVATE-RUNTIME bootstrap (server/m5-private.md §1/§6) — additive; [[bootstrap]] above
   * is UNCHANGED. The SAME OPT-IN server factory (`PgStore.createForServer`: the identical
   * migrations via `ensureSchema`, the identical bounded live-window lanes) with the M4 feature
   * configs pinned to the fail-closed `Disabled` default — the private runtime exposes NO
   * management/explanation surface at all — and NO seed step of any kind:
   *
   *  - "Apply real migrations, no seed" (rewrite plan §7): the forest `main` row and its data
   *    come ONLY from the authorized rehearsal/production import, never from this process. On a
   *    fresh imported database the read paths simply serve the imported state; an EMPTY forest
   *    (no `main` row yet) reads as watermark 0 / no nodes and ingest answers the retryable 503
   *    (`UnavailableScope`) until the import lands — fail-closed, never a silent seed.
   *  - Failure semantics: `createForServer` either returns a fully migrated store or throws;
   *    its migration connection is opened/closed per operation, so a failed bootstrap retains
   *    NO resources (nothing to guarantee-close here, unlike the seeding [[bootstrap]]). The
   *    caller (PrivateMain) wraps the success value in its own `Resource.make` finalizer.
   *  - NO log line is emitted on any branch (the M1–M4 seed/restart notices belong to the
   *    synthetic stacks only; the private runtime logs nothing at bootstrap).
   *  - M5-D2: the private runtime NEVER wires [[sessionStore]]/`JdbcSessionStore` — the
   *    synthetic `df_server_test_sessions` table is not consulted in a private deployment,
   *    not even incidentally. Sessions resolve ONLY from the external gateway table
   *    (`PrivateGatewaySessions`, read-only digests) via `PrivateGatewaySessionResolver`.
   */
  def bootstrapPrivate(config: ServerConfig): IO[PgStore] =
    IO.blocking(PgStore.createForServer(
      config.pgUrl, config.pgUser, config.pgPassword, config.dbConcurrency,
      manageConfig = ManageConfig.Disabled,
      explanationConfig = ExplanationConfig.Disabled,
    ))

  def sessionStore(pool: JdbcPool): IO[SessionStore] =
    val store = new JdbcSessionStore(pool)
    store.init.as(store)
