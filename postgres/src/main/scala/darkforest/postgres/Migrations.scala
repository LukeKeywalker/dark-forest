package darkforest.postgres

import java.sql.Connection
import scala.io.Source

/**
 * Versioned migration runner (rewrite plan §7: "Use versioned migrations"). Migrations live in
 * `postgres/src/main/resources/migrations/V<n>__<name>.sql`, are applied in version order, and are
 * recorded in `schema_migrations` so each runs at most once. The V1 DDL is additionally written
 * with `IF NOT EXISTS` so a partially-applied database converges.
 */
object Migrations:

  /** Migration versions in apply order. V2 = M2 reads; V3 = M2-A projection + commit_head;
   *  V4 = M2-A security: grave trust metadata (additive; see m2-reads.md A1.4); V5 = M2-A security:
   *  conversation-hidden aggregate maintenance trigger + storage-boundary id delimiter guards
   *  (additive; see m2-reads.md A1.7); V6 = M2 routing stamp (additive; m2-reads.md A3);
   *  V7 = M3 ConversationCreation durable receipts + outbox + pre-reservation collision guard
   *  (additive; see tools/engine/m3-creation.md); V8 = M3 ingest storage (additive; see
   *  tools/engine/m3-store.md); V9 = M4 management + explanation durable state (additive; see
   *  tools/engine/m4-management.md §5.4 + tools/engine/m4-pg.md). */
  val Versions: List[String] =
    List("V1__initial", "V2__reads", "V3__projection_and_commit_head", "V4__grave_trust",
      "V5__conversation_visibility_trust", "V6__routing_stamp", "V7__creation", "V8__ingest",
      "V9__management")

  /** M9 live-create ([DF-M9-LIVE-CREATE]) additions: applied ONLY by the OPT-IN M9
   *  live-create store ([[darkforest.postgres.PgStore]] with `verifiedBindings = true` /
   *  [[darkforest.postgres.PgStore.createForLiveCreate]]), via [[migrate]] with this list.
   *
   *  DELIBERATELY NOT part of [[Versions]]: the M8 private runtime readiness probe and the
   *  M8 mirror DB pin the recorded schema to EXACTLY V1–V9 (docs/m8-live-read-only-forest.md
   *  §3 "No V10; uses V1–V9"; PrivateMain `privateReadiness` is EXACT-set equality — a missing
   *  OR extra version is not ready). Appending V10 to [[Versions]] would change M8 read-only
   *  behavior (readiness 503 on the mirror DB / drift detection), so the M9 addition is a
   *  SEPARATE opt-in list and the default schema stays byte-identical. */
  val M9LiveVersions: List[String] = Versions :+ "V10__creation_binding"

  private def resourceStream(name: String) =
    Option(getClass.getResourceAsStream(s"/migrations/$name.sql"))

  def ensureTable(conn: Connection): Unit =
    val sql =
      """CREATE TABLE IF NOT EXISTS schema_migrations (
        |  version    TEXT PRIMARY KEY,
        |  applied_at TIMESTAMPTZ NOT NULL DEFAULT now()
        |)""".stripMargin
    using(conn.createStatement())(_.execute(sql))

  def applied(conn: Connection): Set[String] =
    using(conn.createStatement()) { st =>
      val rs = st.executeQuery("SELECT version FROM schema_migrations")
      val b = Set.newBuilder[String]
      while rs.next() do b += rs.getString(1)
      val out = b.result()
      rs.close()
      out
    }

  /** Apply any pending migrations in order (the default [[Versions]] — V1–V9). Idempotent:
   *  safe to call on every connect. */
  def migrate(conn: Connection): Unit = migrate(conn, Versions)

  /** Apply any pending migrations from an EXPLICIT version list in order (the M9 live-create
   *  store passes [[M9LiveVersions]]; every other route keeps the default [[Versions]]).
   *  Idempotent: safe to call on every connect. */
  def migrate(conn: Connection, versions: List[String]): Unit =
    ensureTable(conn)
    val done = applied(conn)
    for version <- versions if !done.contains(version) do
      val stream = resourceStream(version)
        .getOrElse(throw new IllegalStateException(s"missing migration resource: $version"))
      val sql =
        try Source.fromInputStream(stream, "UTF-8").mkString
        finally stream.close()
      using(conn.createStatement())(_.execute(sql))
      using(conn.prepareStatement("INSERT INTO schema_migrations (version) VALUES (?)")) { ps =>
        ps.setString(1, version)
        ps.executeUpdate()
      }
      conn.commit()

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case c: AutoCloseable => c.close()
      case _                => ()