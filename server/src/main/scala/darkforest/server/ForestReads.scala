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
