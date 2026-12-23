package darkforest.postgres

import darkforest.core.*
import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet, Types}
import java.util.Properties

/**
 * The production PostgreSQL interpreter (rewrite plan §1/§3). Implements [[ForestStore]] over
 * JDBC, calling the same shared [[Policy.eligibility]] and [[Decision.decide]] as the memory
 * interpreter.
 *
 * `submit` runs ONE transaction with a strict lock order that prevents both duplicate execution
 * and deadlocks:
 *   1. advisory xact lock on (forest, actor, commandId) — serialises same-command submissions
 *      BEFORE the receipt check, so a retrying client is idempotent under concurrency;
 *   2. `SELECT … FOR UPDATE` on the target conversation row, scoped to the command's forest;
 *   3. `SELECT … FOR UPDATE` on the membership grant rows, so grants cannot be revoked mid-flight;
 * then the shared decision runs and the state change, audit entry, receipt, journal batch and
 * `forest_head` increment commit together (commit-order journal via the transactional head).
 *
 * Blocking JDBC is the caller's (server's) concern to schedule; this class is synchronous and
 * connection-per-operation so concurrent sessions (e.g. the real lock overlap test) interleave.
 * No leases, no clocks: ownership persists until an explicit release. Refusals never leak a
 * hidden or inaccessible conversation's revision.
 */
class PgStore(val url: String, val user: String, val password: String) extends ForestStore:

  private val props: Properties =
    val p = new Properties()
    p.setProperty("user", user)
    p.setProperty("password", password)
    p

  /** Apply migrations (idempotent). Called by [[PgStore.create]]; safe to call again. */
  def ensureSchema(): Unit =
    val conn = open()
    try
      conn.setAutoCommit(false)
      Migrations.migrate(conn)
      conn.commit()
    catch
      case e =>
        try conn.rollback() catch case _: Exception => ()
        throw e
    finally conn.close()

  // ---- connection helpers ----------------------------------------------------

  private def open(): Connection = DriverManager.getConnection(url, props)

  private def inTransaction[A](f: Connection => A): A =
    val conn = open()
    try
      conn.setAutoCommit(false)
      val result = f(conn)
      conn.commit()
      result
    catch
      case e =>
        try conn.rollback() catch case _: Exception => ()
        throw e
    finally conn.close()

  private def inRead[A](f: Connection => A): A =
    val conn = open()
    try
      conn.setAutoCommit(true)
      f(conn)
    finally conn.close()

  // ---- row mappers -----------------------------------------------------------

  private def statusOf(s: String): ConversationStatus = ConversationStatus.valueOf(s)

  private def ownershipOf(ownerId: String): Ownership =
    if ownerId == null then Ownership.Unowned else Ownership.Owned(ActorId(ownerId))

  private def rowToState(rs: ResultSet): ConversationState =
    ConversationState(
      id = ConversationId(rs.getString("conversation_id")),
      workspaceId = WorkspaceId(rs.getString("workspace_id")),
      status = statusOf(rs.getString("status")),
      archived = rs.getBoolean("archived"),
      hidden = rs.getBoolean("hidden"),
      ownership = ownershipOf(rs.getString("owner_id")),
      claimRev = rs.getLong("claim_rev"),
    )

  private val stateColumns = "conversation_id, workspace_id, status, archived, hidden, owner_id, claim_rev"

  /** forest_id + workspace_id + hidden for a conversation, for access decisions. */
  private def loadConversationScope(conn: Connection, conversationId: ConversationId)
      : Option[(ForestId, WorkspaceId, Boolean)] =
    queryOption(conn, "SELECT forest_id, workspace_id, hidden FROM conversations WHERE conversation_id = ?",
      st => st.setString(1, conversationId.value)) { rs =>
      (ForestId(rs.getString("forest_id")), WorkspaceId(rs.getString("workspace_id")), rs.getBoolean("hidden"))
    }

  // ---- reads -----------------------------------------------------------------

  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState] =
    inRead { conn =>
      queryOption(conn, s"SELECT $stateColumns FROM conversations WHERE conversation_id = ?",
        st => st.setString(1, conversationId.value)) { rs => rowToState(rs) }
        .filter { state =>
          !state.hidden && hasReadGrant(conn, actor, state)
        }
    }

  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt] =
    // An independent receipt lookup is scoped to the requesting actor and RE-AUTHORISED against
    // CURRENT access: the stored target must still be readable by this actor (same forest, not
    // hidden, Read grant present). If access was lost the recorded outcome (owner/revision) is
    // never surfaced — the lookup yields None instead.
    inRead { conn =>
      queryOption(conn,
        "SELECT command_id, input_hash, outcome_kind, observed_owner, observed_rev, forest_id, conversation_id FROM receipts WHERE actor_id = ? AND command_id = ?",
        st => { st.setString(1, actor.value); st.setString(2, commandId.value) }) { rs =>
        (rowToReceipt(rs), ForestId(rs.getString("forest_id")), ConversationId(rs.getString("conversation_id")))
      }.filter { case (_, receiptForest, target) =>
        loadConversationScope(conn, target).exists { case (forestId, workspaceId, hidden) =>
          forestId == receiptForest && !hidden &&
          loadMembership(conn, forestId, actor, workspaceId).exists(_.grants.contains(StoreGrant.Read))
        }
      }.map { case (r, _, _) => r }
    }

  def audit(forestId: ForestId): List[AuditEntry] =
    inRead { conn =>
      queryList(conn, "SELECT seq, forest_id, actor_id, conversation_id, command_id, outcome_kind, rev_before, rev_after FROM audit WHERE forest_id = ? ORDER BY seq",
        st => st.setString(1, forestId.value)) { rs =>
        AuditEntry(
          seq = rs.getLong("seq"), forestId = ForestId(rs.getString("forest_id")),
          actor = ActorId(rs.getString("actor_id")),
          conversationId = ConversationId(rs.getString("conversation_id")),
          commandId = CommandId(rs.getString("command_id")),
          outcomeKind = rs.getString("outcome_kind"),
          revBefore = rs.getLong("rev_before"), revAfter = rs.getLong("rev_after"),
        )
      }
    }

  def journal(forestId: ForestId): List[JournalEntry] =
    inRead { conn =>
      queryList(conn, "SELECT seq, forest_id, conversation_id, op, rev_before, rev_after, owner_after FROM journal WHERE forest_id = ? ORDER BY seq",
        st => st.setString(1, forestId.value)) { rs =>
        JournalEntry(
          seq = rs.getLong("seq"), forestId = ForestId(rs.getString("forest_id")),
          conversationId = ConversationId(rs.getString("conversation_id")),
          op = rs.getString("op"), revBefore = rs.getLong("rev_before"),
          revAfter = rs.getLong("rev_after"),
          ownerAfter = Option(rs.getString("owner_after")).map(ActorId.apply),
        )
      }
    }

  def head(forestId: ForestId): Long =
    inRead { conn =>
      queryOption(conn, "SELECT head FROM forests WHERE forest_id = ?", st => st.setString(1, forestId.value))(_.getLong(1)).getOrElse(0L)
    }

  def history(actor: ActorId, conversationId: ConversationId, limit: Int): Option[List[HistoryEvent]] =
    inRead { conn =>
      val bounded = if limit < 1 then 1 else limit
      // Authorise independently of any visible window: the conversation must be readable by this
      // actor in ITS OWN forest. A hidden or foreign conversation yields None (no revision leak).
      val readable =
        loadConversationScope(conn, conversationId).exists { case (forestId, workspaceId, hidden) =>
          !hidden && loadMembership(conn, forestId, actor, workspaceId)
            .exists(_.grants.contains(StoreGrant.Read))
        }
      if !readable then None
      else
        Some(
          queryList(conn,
            "SELECT seq, conversation_id, source_time, kind, data FROM events WHERE conversation_id = ? ORDER BY seq LIMIT ?",
            st => { st.setString(1, conversationId.value); st.setInt(2, bounded) }) { rs =>
            HistoryEvent(
              seq = rs.getLong("seq"),
              conversationId = ConversationId(rs.getString("conversation_id")),
              sourceTime = rs.getLong("source_time"),
              kind = rs.getString("kind"),
              data = rs.getString("data"),
            )
          }
        )
    }

  def close(): Unit = ()

  // ---- submit ----------------------------------------------------------------

  def submit(command: Command): CommandOutcome =
    inTransaction { conn =>
      // (1) Serialise same-command submissions BEFORE the receipt check. The advisory xact lock is
      //     held until commit/rollback, so a concurrent retry blocks instead of double-executing.
      lockCommandKey(conn, command)

      val fingerprint = Command.inputFingerprint(command)
      readReceipt(conn, command) match
        case Some(existing) =>
          if existing.inputHash != fingerprint then throw new CommandIdReuse(command.commandId)
          // Re-authorise the replay against CURRENT access; never leak a hidden/inaccessible target.
          if !hasCurrentReadAccess(conn, command) then
            CommandOutcome(Reply.Unavailable, command.commandId, replayed = true, revision = -1L)
          else
            CommandOutcome(Receipt.toReply(existing), command.commandId, replayed = true,
              revision = existing.observedRev)
        case None =>
          // (2) Lock the target row, scoped to the command's forest, and recheck under that lock.
          loadConversationForUpdate(conn, command.forestId, command.conversationId) match
            case None =>
              insertReceipt(conn, command, fingerprint, Reply.Unavailable)
              CommandOutcome(Reply.Unavailable, command.commandId, replayed = false, revision = -1L)
            case Some(before) =>
              // (3) Lock the grant rows so they cannot be revoked between decision and commit.
              val membership = loadMembershipForUpdate(conn, command.forestId, command.actor, before.workspaceId)
              val eligibility = Policy.eligibility(before, membership, command.intent)
              val reply = Decision.decide(before, command.actor, eligibility, command.intent)
              val effect = Decision.effect(reply)
              val revAfter = effect match
                case Effect.NoChange             => before.claimRev
                case Effect.TakeOwnership(rev)   => rev
                case Effect.ReleaseOwnership(rev) => rev
              effect match
                case Effect.NoChange => ()
                case Effect.TakeOwnership(rev) =>
                  updateOwner(conn, command.conversationId, Some(command.actor.value), rev)
                case Effect.ReleaseOwnership(rev) =>
                  updateOwner(conn, command.conversationId, None, rev)
              insertAudit(conn, command, reply, before.claimRev, revAfter)
              if effect != Effect.NoChange then
                val op = effect match
                  case Effect.TakeOwnership(_)    => "claim"
                  case Effect.ReleaseOwnership(_) => "release"
                  case Effect.NoChange           => "none"
                val ownerAfter = effect match
                  case Effect.TakeOwnership(_) => Some(command.actor.value)
                  case _                       => None
                // Advance the transactional head FIRST: its forests-row lock serialises concurrent
                // changers, and the journal BIGSERIAL seq is then assigned while that lock is held,
                // so journal seq order always follows head order (no reverse-commit interleaving).
                updateHead(conn, command.forestId)
                insertJournal(conn, command, op, before.claimRev, revAfter, ownerAfter)
              insertReceipt(conn, command, fingerprint, reply)
              // Mirror the memory interpreter: an Unavailable reply discloses no revision (sentinel -1);
              // the internal audit/journal above still record the real revisions.
              val outcomeRev = if reply == Reply.Unavailable then -1L else revAfter
              CommandOutcome(reply, command.commandId, replayed = false, revision = outcomeRev)
    }

  // ---- submit helpers --------------------------------------------------------

  private def lockCommandKey(conn: Connection, command: Command): Unit =
    using(conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?), hashtext(?))")) { ps =>
      ps.setString(1, s"${command.forestId.value}|${command.actor.value}")
      ps.setString(2, command.commandId.value)
      val rs = ps.executeQuery()
      rs.close()
      ()
    }

  private def readReceipt(conn: Connection, command: Command): Option[Receipt] =
    queryOption(conn,
      "SELECT command_id, input_hash, outcome_kind, observed_owner, observed_rev FROM receipts WHERE forest_id = ? AND actor_id = ? AND command_id = ?",
      st => { st.setString(1, command.forestId.value); st.setString(2, command.actor.value); st.setString(3, command.commandId.value) }) { rs =>
      rowToReceipt(rs)
    }

  private def rowToReceipt(rs: ResultSet): Receipt =
    Receipt(
      commandId = CommandId(rs.getString("command_id")),
      inputHash = rs.getString("input_hash"),
      outcomeKind = rs.getString("outcome_kind"),
      observedOwner = Option(rs.getString("observed_owner")).map(ActorId.apply),
      observedRev = rs.getLong("observed_rev"),
    )

  private def hasCurrentReadAccess(conn: Connection, command: Command): Boolean =
    loadConversationScope(conn, command.conversationId).exists { case (forestId, workspaceId, hidden) =>
      forestId == command.forestId && !hidden &&
      loadMembership(conn, forestId, command.actor, workspaceId)
        .exists(_.grants.contains(StoreGrant.Read))
    }

  private def hasReadGrant(conn: Connection, actor: ActorId, state: ConversationState): Boolean =
    loadConversationScope(conn, state.id).exists { case (forestId, workspaceId, _) =>
      loadMembership(conn, forestId, actor, workspaceId).exists(_.grants.contains(StoreGrant.Read))
    }

  private def loadConversationForUpdate(conn: Connection, forestId: ForestId, conversationId: ConversationId)
      : Option[ConversationState] =
    queryOption(conn, s"SELECT $stateColumns FROM conversations WHERE conversation_id = ? AND forest_id = ? FOR UPDATE",
      st => { st.setString(1, conversationId.value); st.setString(2, forestId.value) }) { rs => rowToState(rs) }

  private def loadMembership(conn: Connection, forestId: ForestId, actor: ActorId, workspaceId: WorkspaceId): Option[Membership] =
    val grants = queryList(conn,
      "SELECT permission FROM membership_grants WHERE forest_id = ? AND actor_id = ? AND workspace_id = ?",
      st => { st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, workspaceId.value) })(
      rs => StoreGrant.valueOf(rs.getString("permission")))
    if grants.isEmpty then None
    else Some(Membership(forestId, actor, workspaceId, grants.toSet))

  /** Same as [[loadMembership]] but locks the grant rows against concurrent revocation. */
  private def loadMembershipForUpdate(conn: Connection, forestId: ForestId, actor: ActorId, workspaceId: WorkspaceId): Option[Membership] =
    val grants = queryList(conn,
      "SELECT permission FROM membership_grants WHERE forest_id = ? AND actor_id = ? AND workspace_id = ? FOR UPDATE",
      st => { st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, workspaceId.value) })(
      rs => StoreGrant.valueOf(rs.getString("permission")))
    if grants.isEmpty then None
    else Some(Membership(forestId, actor, workspaceId, grants.toSet))

  private def updateOwner(conn: Connection, conversationId: ConversationId, owner: Option[String], rev: Long): Unit =
    using(conn.prepareStatement("UPDATE conversations SET owner_id = ?, claim_rev = ? WHERE conversation_id = ?")) { ps =>
      owner match
        case Some(o) => ps.setString(1, o)
        case None    => ps.setNull(1, Types.VARCHAR)
      ps.setLong(2, rev)
      ps.setString(3, conversationId.value)
      ps.executeUpdate()
      ()
    }

  private def insertAudit(conn: Connection, command: Command, reply: Reply, revBefore: Long, revAfter: Long): Unit =
    using(conn.prepareStatement(
      "INSERT INTO audit (forest_id, actor_id, conversation_id, command_id, outcome_kind, rev_before, rev_after) VALUES (?, ?, ?, ?, ?, ?, ?)")) { ps =>
      ps.setString(1, command.forestId.value)
      ps.setString(2, command.actor.value)
      ps.setString(3, command.conversationId.value)
      ps.setString(4, command.commandId.value)
      ps.setString(5, ReplyKind.of(reply))
      ps.setLong(6, revBefore)
      ps.setLong(7, revAfter)
      ps.executeUpdate()
      ()
    }

  private def insertJournal(conn: Connection, command: Command, op: String, revBefore: Long, revAfter: Long, ownerAfter: Option[String]): Unit =
    using(conn.prepareStatement(
      "INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after) VALUES (?, ?, ?, ?, ?, ?)")) { ps =>
      ps.setString(1, command.forestId.value)
      ps.setString(2, command.conversationId.value)
      ps.setString(3, op)
      ps.setLong(4, revBefore)
      ps.setLong(5, revAfter)
      ownerAfter match
        case Some(o) => ps.setString(6, o)
        case None    => ps.setNull(6, Types.VARCHAR)
      ps.executeUpdate()
      ()
    }

  private def updateHead(conn: Connection, forestId: ForestId): Unit =
    using(conn.prepareStatement("UPDATE forests SET head = head + 1 WHERE forest_id = ?")) { ps =>
      ps.setString(1, forestId.value)
      val n = ps.executeUpdate()
      if n != 1 then throw new IllegalStateException(s"forest head row missing: ${forestId.value}")
      ()
    }

  private def insertReceipt(conn: Connection, command: Command, fingerprint: String, reply: Reply): Unit =
    val receipt = Receipt.from(command.commandId, fingerprint, reply)
    using(conn.prepareStatement(
      "INSERT INTO receipts (forest_id, actor_id, command_id, conversation_id, input_hash, outcome_kind, observed_owner, observed_rev) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) { ps =>
      ps.setString(1, command.forestId.value)
      ps.setString(2, command.actor.value)
      ps.setString(3, command.commandId.value)
      ps.setString(4, command.conversationId.value)
      ps.setString(5, receipt.inputHash)
      ps.setString(6, receipt.outcomeKind)
      receipt.observedOwner match
        case Some(o) => ps.setString(7, o.value)
        case None    => ps.setNull(7, Types.VARCHAR)
      ps.setLong(8, receipt.observedRev)
      ps.executeUpdate()
      ()
    }

  // ---- generic query helpers -------------------------------------------------

  private def queryOption[A](conn: Connection, sql: String, bind: PreparedStatement => Unit)(map: ResultSet => A): Option[A] =
    using(conn.prepareStatement(sql)) { ps =>
      bind(ps)
      val rs = ps.executeQuery()
      val result = if rs.next() then Some(map(rs)) else None
      rs.close()
      result
    }

  private def queryList[A](conn: Connection, sql: String, bind: PreparedStatement => Unit)(map: ResultSet => A): List[A] =
    using(conn.prepareStatement(sql)) { ps =>
      bind(ps)
      val rs = ps.executeQuery()
      val b = List.newBuilder[A]
      while rs.next() do b += map(rs)
      val out = b.result()
      rs.close()
      out
    }

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case c: AutoCloseable => c.close()
      case _                => ()

object PgStore:
  /** Open a store and apply migrations (idempotent). Seeding is explicit via [[Seed.seed]]. */
  def create(url: String, user: String, password: String): PgStore =
    val store = new PgStore(url, user, password)
    store.ensureSchema()
    store