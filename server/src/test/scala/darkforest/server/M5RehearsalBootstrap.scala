package darkforest.server

import darkforest.postgres.Migrations
import darkforest.server.M5Rehearsal.*
import M5RehearsalSupport.*
import java.sql.Connection

/**
 * M5 rehearsal phase `bootstrap` (DIRECT EXECUTOR C; tools/migration/runtime.md §4).
 *
 * H has created the run-owned pg-lifecycle PG16 fixture and the EMPTY `m5_shadow` database
 * beside `darkforest` (H owns ALL container/DB lifecycle — this phase NEVER creates, drops
 * or removes a database or a container). This phase:
 *
 *   1. verifies the fixture is PG16 on BOTH databases;
 *   2. applies the REAL versioned migrations (Migrations.migrate, idempotent, V1..V9,
 *      NO seeds) to BOTH `darkforest` and `m5_shadow` and verifies the applied inventory
 *      is EXACTLY Migrations.Versions;
 *   3. verifies every core public table is EMPTY on both databases (a fresh watermark —
 *      the importer has NOT run yet) and that the `m5_rehearsal` schema is ABSENT
 *      (the import creates it fresh-only).
 *
 * Read/write discipline: this is the ONLY phase that writes before the import (migration
 * DDL + schema_migrations rows). No worker, no effects, no network.
 */
object M5RehearsalBootstrap:

  def execute(ctx: PhaseContext): Unit =
    val checks = ctx.checks
    checks.add("b01-env-gate", true, "switch=1")

    // --- darkforest -----------------------------------------------------------
    withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
      verifyPg16(conn, "b02", ctx)
      migrateExact(conn, "b03", ctx)
      verifyCoreEmpty(conn, "b04", ctx)
      verifyRehearsalSchemaAbsent(conn, "b05", ctx)
    }
    checks.count("migrations_applied_darkforest", Migrations.Versions.length.toLong)

    // --- m5_shadow (H created it EMPTY; this phase never creates a database) ---
    withConn(ctx.env.url, ctx.env.user, ctx.env.password) { conn =>
      if !databaseExists(conn, ShadowDb) then
        throw new M5Failure("shadow-db-missing") // H must create m5_shadow beside darkforest
      checks.add("b06-shadow-db-exists", true, "database=m5_shadow")
    }
    withConn(ctx.env.shadowUrl, ctx.env.user, ctx.env.password) { conn =>
      verifyPg16(conn, "b07", ctx)
      migrateExact(conn, "b08", ctx)
      verifyCoreEmpty(conn, "b09", ctx)
      verifyRehearsalSchemaAbsent(conn, "b10", ctx)
    }
    checks.count("migrations_applied_shadow", Migrations.Versions.length.toLong)
    checks.count("databases_verified", 2L)

  // ------------------------------------------------------------------ bounded helpers

  private def verifyPg16(conn: Connection, idPrefix: String, ctx: PhaseContext): Unit =
    val versionNum = pgServerVersionNum(conn)
    val major = versionNum / 10000
    ctx.checks.add(s"$idPrefix-pg-major-16", major == 16, s"major=$major")
    if major != 16 then throw new M5Failure("pg-major-not-16")

  /** Apply the REAL migrations (idempotent) and require the applied inventory to be
   *  EXACTLY Migrations.Versions — no missing, no extra. */
  private def migrateExact(conn: Connection, idPrefix: String, ctx: PhaseContext): Unit =
    conn.setAutoCommit(false)
    Migrations.migrate(conn)
    conn.commit()
    conn.setAutoCommit(true)
    val applied = Migrations.applied(conn)
    val expected = Migrations.Versions.toSet
    val ok = applied == expected
    ctx.checks.add(s"$idPrefix-migrations-exact", ok, s"count=${applied.size}")
    if !ok then throw new M5Failure("migration-drift")

  /** Every core public table must be EMPTY (no seeds; the import has not run) — except the
   *  V6 `routing_stamp` singleton, which the migration ITSELF seeds (exactly ONE row).
   *  `schema_migrations` is excluded — it legitimately carries the migration inventory. */
  private def verifyCoreEmpty(conn: Connection, idPrefix: String, ctx: PhaseContext): Unit =
    var checked = 0
    var nonEmpty = 0
    DigestTables.foreach { (table, _) =>
      if !table.startsWith("m5_rehearsal.") && table != "schema_migrations" then
        checked += 1
        val expected = if table == "routing_stamp" then 1L else 0L
        if tableCount(conn, table) != expected then nonEmpty += 1
    }
    ctx.checks.count(s"$idPrefix-empty-tables-checked", checked.toLong)
    // NAMED check (harness inventory floor): the empty-tables inventory itself was
    // non-empty — a corrupt/empty allowlist fails closed here.
    ctx.checks.add(s"$idPrefix-empty-tables-checked", checked > 0, s"checked=$checked")
    ctx.checks.add(s"$idPrefix-core-tables-empty", nonEmpty == 0, s"nonempty=$nonEmpty")
    if nonEmpty != 0 then throw new M5Failure("core-not-empty")

  /** The m5_rehearsal schema/tables must be ABSENT before any import (fresh-only creator). */
  private def verifyRehearsalSchemaAbsent(conn: Connection, idPrefix: String, ctx: PhaseContext): Unit =
    val tables = rehearsalTables(conn)
    ctx.checks.add(s"$idPrefix-rehearsal-schema-absent", tables.isEmpty, s"tables=${tables.length}")
    if tables.nonEmpty then throw new M5Failure("rehearsal-schema-present")

  private def databaseExists(conn: Connection, db: String): Boolean =
    val safe = safeIdentifier(db)
    queryOne(conn, "SELECT 1 FROM pg_database WHERE datname = ?") { ps =>
      ps.setString(1, safe)
    }(_ => ()).isDefined

end M5RehearsalBootstrap