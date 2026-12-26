package darkforest.server

import cats.effect.IO
import cats.syntax.all.*
import darkforest.core.{ActorId, ForestId, WorkspaceId}
import darkforest.wire.{ClaimBadge, Counter, NodeRecord}

/**
 * Server-side authorized reads needed by the M1 screen that the `ForestStore` algebra
 * (`tools/engine/contract.md` §3) does not expose: the authorized workspace list, the grant
 * vocabulary for `welcome`, and the bounded authorized window snapshot.
 *
 * This interface is the seam to move into core later if A adds the reads to the store algebra
 * (server/contract.md §7 gap G2). Implementations:
 *  - [[JdbcForestReads]] — production: parameterized, indexed queries against A's V1 schema
 *    (assumed column names recorded in server/contract.md §7 gap G2), one atomic read
 *    transaction per snapshot (head + nodes together);
 *  - the test harness uses an in-memory implementation (see `server/src/test`).
 */
final case class WindowSnapshot(watermark: Long, nodes: List[NodeRecord])

trait ForestReads:
  /** Workspace names the actor is a member of, deterministic order. */
  def workspacesFor(actor: ActorId): IO[List[String]]

  /** Grant vocabulary for the actor across the forest: subset of Read/Claim/Plant. */
  def grantsFor(actor: ActorId): IO[List[String]]

  /**
   * The authorized window: forest head watermark plus bounded node rows (hidden rows never
   * appear), read atomically in one transaction. `rowLimit` is clamped by the implementation.
   */
  def snapshot(actor: ActorId, rowLimit: Int): IO[WindowSnapshot]

  /**
   * M4 manage-access probe (server/m4-contract.md §5): the EXACT SET of workspaces in which
   * the actor holds an ACTUAL `Read` AND `Manage` grant pair on the SAME `(actor,
   * workspaceId)` membership in this forest — NEVER a global union across different
   * workspaces. Used for the capability announcement AND announced-set tracking: losing ANY
   * announced workspace (even while OTHER Read+Manage workspaces remain) is a detectable
   * Manage-axis loss — a Boolean ANY-workspace probe could NOT see it (stale scoped results).
   * DEFAULT: the EMPTY set (fail-closed) — only the production JDBC implementation queries
   * SQL; every existing M1/M2/M3 harness implementation keeps compiling untouched and stays
   * fail-closed (they never negotiate `m2:m3:m4:` anyway).
   */
  def manageWorkspacesFor(actor: ActorId): IO[Set[String]] = IO.pure(Set.empty)

  /**
   * M4 post-store PER-TARGET re-authorization (server/m4-contract.md §3/§5): true iff EVERY
   * listed conversation currently resolves to a workspace inside the actor's exact
   * same-workspace Read+Manage set ([[manageWorkspacesFor]]). A conversation that cannot be
   * resolved (missing/unauthorized row) is NEVER authorizable. This is the receipt/job and
   * batch disclosure guard: the post-store probe re-authorizes the SAME targets (not a
   * blanket any-workspace check), so a grant lost mid-flight can never emit a stale scoped
   * result for a newly unauthorized target. DEFAULT: `false` (fail-closed).
   */
  def manageTargetsAuthorized(actor: ActorId, conversationIds: List[String]): IO[Boolean] =
    IO.pure(false)

/** Grant vocabulary wire order (browser/contract.md §4: seed-aligned, no invented grants). */
object GrantVocabulary:
  val Ordered: List[String] = List("Read", "Claim", "Plant")

  def canonical(raw: String): Option[String] =
    Ordered.find(_.equalsIgnoreCase(raw.trim))

object JdbcForestReads:
  def apply(pool: JdbcPool, forestId: ForestId): JdbcForestReads = new JdbcForestReads(pool, forestId)

  /**
   * Reconciled against A's actual `postgres/src/main/resources/migrations/V1__initial.sql`
   * (server/contract.md §7 gap G2 — resolved):
   *
   *  forests(forest_id, head)
   *  workspaces(forest_id, workspace_id)
   *  membership_grants(forest_id, actor_id, workspace_id, permission)  -- `permission`, not `grant`
   *  conversations(conversation_id, forest_id, workspace_id, status, archived, hidden,
   *                owner_id, claim_rev)  -- no `born` column in V1
   *
   * Window membership requires a `Read` permission (same rule as `PgStore`/`Policy.eligibility`):
   * a workspace without Read is useless, so it never appears in the welcome or the window.
   * `status`/`permission` are stored as the enum names (`ConversationStatus.valueOf`,
   * `StoreGrant.valueOf` in PgStore), so they map 1:1 to the wire vocabulary.
   */
  private val WorkspacesSql =
    """SELECT DISTINCT workspace_id
      |FROM membership_grants
      |WHERE forest_id = ? AND actor_id = ? AND permission = 'Read'
      |ORDER BY workspace_id""".stripMargin

  private val GrantsSql =
    """SELECT DISTINCT permission
      |FROM membership_grants
      |WHERE forest_id = ? AND actor_id = ?""".stripMargin

  private val HeadSql = "SELECT head FROM forests WHERE forest_id = ?"

  /**
   * M4 same-workspace Read+Manage workspace set (server/m4-contract.md §5): the join key
   * includes `workspace_id` BY CONSTRUCTION — a `Read` in one workspace plus a `Manage` in
   * ANOTHER is NOT access (no global union). Requires the `Manage` permission CHECK widened
   * by the V9 migration (additive; tools/engine/m4-management.md §5).
   */
  private val ManageWorkspacesSql =
    """SELECT DISTINCT g.workspace_id
      |FROM membership_grants g
      |JOIN membership_grants m
      |  ON  m.forest_id    = g.forest_id
      |  AND m.actor_id     = g.actor_id
      |  AND m.workspace_id = g.workspace_id
      |WHERE g.forest_id = ? AND g.actor_id = ?
      |  AND g.permission = 'Read'
      |  AND m.permission = 'Manage'""".stripMargin

  /**
   * M4 per-target post-store re-authorization: counts the listed conversations whose
   * `workspace_id` is inside the actor's exact same-workspace Read+Manage set. The caller
   * compares the count with the requested id count (a missing/unresolvable conversation is
   * NEVER authorizable — it lowers the count). Parameterized; the placeholder list is built
   * from the batch bound (≤ 32 wire targets; the core bound 1000 is the server-side ceiling).
   */
  private def manageTargetCheckSql(placeholders: String): String =
    s"""SELECT count(*)
       |FROM conversations c
       |WHERE c.forest_id = ? AND c.conversation_id IN ($placeholders)
       |  AND EXISTS (
       |    SELECT 1
       |    FROM membership_grants g
       |    JOIN membership_grants m
       |      ON  m.forest_id    = g.forest_id
       |      AND m.actor_id     = g.actor_id
       |      AND m.workspace_id = g.workspace_id
       |    WHERE g.forest_id = c.forest_id AND g.actor_id = ?
       |      AND g.workspace_id = c.workspace_id
       |      AND g.permission = 'Read'
       |      AND m.permission = 'Manage'
       |  )""".stripMargin

  private val WindowSql =
    """SELECT c.conversation_id, c.status, c.owner_id, c.claim_rev
      |FROM conversations c
      |WHERE c.forest_id = ?
      |  AND c.workspace_id IN (
      |    SELECT g.workspace_id FROM membership_grants g
      |    WHERE g.forest_id = ? AND g.actor_id = ? AND g.permission = 'Read')
      |  AND c.hidden = FALSE
      |ORDER BY c.conversation_id ASC
      |LIMIT ?""".stripMargin

final class JdbcForestReads(pool: JdbcPool, forestId: ForestId) extends ForestReads:

  private val fid = forestId.value

  def workspacesFor(actor: ActorId): IO[List[String]] =
    queryRows(JdbcForestReads.WorkspacesSql, actor, rs => Some(rs.getString(1)))

  def grantsFor(actor: ActorId): IO[List[String]] =
    queryRows(JdbcForestReads.GrantsSql, actor,
      rs => GrantVocabulary.canonical(rs.getString(1)))
      .map(_.distinct.sortBy(GrantVocabulary.Ordered.indexOf(_)))

  override def manageWorkspacesFor(actor: ActorId): IO[Set[String]] =
    queryRows(JdbcForestReads.ManageWorkspacesSql, actor, rs => Some(rs.getString(1)))
      .map(_.toSet)

  override def manageTargetsAuthorized(actor: ActorId, conversationIds: List[String]): IO[Boolean] =
    conversationIds match
      case Nil => IO.pure(true) // nothing to re-authorize
      case ids =>
        val placeholders = ids.map(_ => "?").mkString(", ")
        pool.use { connection =>
          IO.blocking {
            val statement = connection.prepareStatement(
              JdbcForestReads.manageTargetCheckSql(placeholders))
            try
              statement.setString(1, fid)
              ids.zipWithIndex.foreach { case (id, i) => statement.setString(2 + i, id) }
              // The ACTOR whose Read+Manage pair must cover the target's workspace (the
              // placeholder order matches the SQL: forest, the conversation ids, actor).
              statement.setString(2 + ids.length, actor.value)
              val result = statement.executeQuery()
              try
                if result.next() then result.getLong(1) == ids.length.toLong
                else false
              finally result.close()
            finally statement.close()
          }
        }

  def snapshot(actor: ActorId, rowLimit: Int): IO[WindowSnapshot] =
    val limit = math.max(1, math.min(rowLimit, 500))
    pool.inTransaction { connection =>
      IO.blocking {
        val headStatement = connection.prepareStatement(JdbcForestReads.HeadSql)
        val watermark =
          try
            headStatement.setString(1, fid)
            val result = headStatement.executeQuery()
            try if result.next() then result.getLong(1) else 0L
            finally result.close()
          finally headStatement.close()

        val nodes = scala.collection.mutable.ListBuffer.empty[NodeRecord]
        val windowStatement = connection.prepareStatement(JdbcForestReads.WindowSql)
        try
          windowStatement.setString(1, fid)
          windowStatement.setString(2, fid)
          windowStatement.setString(3, actor.value)
          windowStatement.setInt(4, limit)
          val result = windowStatement.executeQuery()
          try
            while result.next() do
              val id = result.getString(1)
              val state = result.getString(2)
              val owner = Option(result.getString(3)).filter(_.nonEmpty)
              val claimRev = result.getLong(4)
              nodes += NodeRecord(
                id = id,
                born = 0.0, // V1 has no born column; M1 window orders by conversation_id
                state = state,
                parent = None,
                conversation = Some(id),
                assignment = None,
                badge = "",
                topLevelCanvas = None,
                claim = Some(ClaimBadge(
                  owner = owner,
                  claimRev = Counter.of(claimRev.toString).getOrElse(Counter.of("0").get),
                )),
              )
          finally result.close()
        finally windowStatement.close()

        WindowSnapshot(watermark, nodes.toList)
      }
    }

  private def queryRows[A](
      sql: String,
      actor: ActorId,
      extract: java.sql.ResultSet => Option[A],
  ): IO[List[A]] =
    pool.use { connection =>
      IO.blocking {
        val statement = connection.prepareStatement(sql)
        val out = scala.collection.mutable.ListBuffer.empty[A]
        try
          statement.setString(1, fid)
          statement.setString(2, actor.value)
          val result = statement.executeQuery()
          try
            while result.next() do extract(result).foreach(out += _)
          finally result.close()
        finally statement.close()
        out.toList
      }
    }
