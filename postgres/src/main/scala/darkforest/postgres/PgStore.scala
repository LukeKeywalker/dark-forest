package darkforest.postgres

import darkforest.core.*
import darkforest.core.ingest.{EventId, EventKind, EventData, FieldKey, FieldValue, IngestError,
  IngestEvent, IngestProjection, IngestReads, IngestResult, ManagedAction, ManagedRecord,
  NodeRecord, RichHistory, RunIngest, RunState}
import darkforest.core.management.{
  DiagnosticKind, Explanation, ExplanationBoundError, ExplanationConfig, ExplanationDiagnostic,
  ExplanationEvidence, ExplanationFacts, ExplanationGuards, ExplanationJob, ExplanationReport,
  ExplanationRequest, ExplanationRequestError, ExplanationRefusal, ExplanationSettleOutcome,
  ExplanationSettleReply, ExplanationState, ExplanationStore, ExplanationView, ExplanationViewOrRefusal,
}
import darkforest.wire.ingest.ProducerJson
import darkforest.screen.m4.M4Filters
import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet, SQLException, Types}
import java.util.Properties
import scala.collection.mutable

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
 *
 * M2 (tools/engine/m2-reads.md): also implements [[ForestReadStore]]. Window/history reads run
 * one short REPEATABLE READ transaction that captures the `forest_head` watermark together with
 * the projection (never a sequence as watermark); journal writes NOTIFY `darkforest_journal` as
 * a wake-up hint inside the committing transaction.
 */
class PgStore(val url: String, val user: String, val password: String,
    liveWindowLanes: Int = 0,
    val plantConfig: CreationConfig = CreationConfig.Synthetic,
    val manageConfig: ManageConfig = ManageConfig.Disabled,
    val explanationConfig: ExplanationConfig = ExplanationConfig.Disabled,
    val mirrorWorkspace: Option[String] = None,
    val verifiedBindings: Boolean = false)
    extends ForestReadStore with CreationStore with darkforest.core.ingest.IngestStore
    with ManagementStore with darkforest.core.management.ExplanationStore with CreationBindingStore:

  // Constructor lane-budget guard (m2-A-livewindow-1835): 0 => standalone (no lanes; every route
  // keeps its fresh-connection behaviour); 1..16 => dedicated live-window lanes. A NEGATIVE or >16
  // count is rejected DIRECTLY here (createForServer also validates before it constructs).
  if liveWindowLanes < 0 || liveWindowLanes > LiveWindowLanes.MaxLanes then
    throw new IllegalArgumentException(
      s"liveWindowLanes must be 0 (standalone) or in 1..${LiveWindowLanes.MaxLanes}, got $liveWindowLanes")

  // M4 feature configuration (m4-management.md §2.0/§4; m4-pg.md): the injected explanation
  // config is validated at CONSTRUCTION (bounds outside ExplanationBounds are a caller error,
  // [[ExplanationConfigError]], thrown before anything is reserved); the management feature
  // switch is a plain boolean needing no validation. BOTH default to DISABLED (fail-closed):
  // the synthetic injection is explicit ([[ManageConfig.Synthetic]] / [[ExplanationConfig.Synthetic]]).
  ExplanationConfig.validate(explanationConfig)

  // [M8-LIVE-READ-ONLY-FOREST] lane C: the OPT-IN private mirror mode. `None` (the default) is
  // byte-identical legacy behaviour everywhere. `Some(configuredAbsolutePath)` switches ONLY the
  // ingest materialization path to the private mirror contract: the raw producer workspace must
  // EQUAL the configured absolute path exactly (no oak/maple fallback, no path-as-alias), the
  // mapped workspace id is the fixed [[PgStore.MirrorWorkspaceId]] and its `workspaces` row must
  // be REGISTERED for the forest (fail closed without it); the mapping is NEVER an authorization
  // (reads still require a separate membership_grants Read on the mirror workspace); M2 nodes and
  // node_flat ACTUALLY NEST via the bounded post-pass + full rebuild in [[persistIngestPG]]
  // (mirror-only; the default incremental refresh is untouched). No seed: seeding stays the
  // explicit [[Seed.seed]] operation.

  private val props: Properties =
    val p = new Properties()
    p.setProperty("user", user)
    p.setProperty("password", password)
    p

  // ---- opt-in server live-window lanes (m2-A-livewindow-1835; m2-reads.md A3.15) -------------
  //
  // `createForServer` may allocate a FIXED set of 1..16 private connections dedicated EXCLUSIVELY
  // to windowWithCoverage (NOT plain window()/probes/baselines, the watcher, commands, history or
  // receipts). This is NOT a general pool and NOT the rejected read-lease pool: lanes are private,
  // never handed out, and selection runs under a short ADMISSION monitor that claims the FIRST
  // healthy free lane nonblockingly; a saturated set rejects VISIBLY WITHOUT retry and WITHOUT
  // opening another connection. `None`/0 => the default store is UNCHANGED (every route keeps its
  // fresh-connection behaviour). The lane statement bound is a per-connection pgjdbc `options`
  // (server-side statement_timeout) -- NOT a ThreadLocal and NOT a generic-query-helper change.
  private val liveWindows: Option[LiveWindowLanes] =
    if liveWindowLanes > 0 then Some(new LiveWindowLanes(liveWindowLanes, () => openLiveWindowConn()))
    else None

  /** Open ONE dedicated lane connection with DEDICATED pgjdbc properties: prepareThreshold=0 (no
   *  generic plan/parameter carryover on the lane) and `options=-c statement_timeout=10000` (a
   *  SERVER-SIDE per-statement LIVENESS soft bound of 10 seconds, NOT a response-time target nor a
   *  hard wall-clock promise; pgjdbc 42.7.7 has NO `queryTimeout` PGProperty). These apply to THIS new
   *  connection ONLY -- no global props, no ThreadLocal, no generic-query-helper change. The
   *  read-only / autoCommit / isolation pins are applied by the lane itself (in that order).
   *  This is also the TEST SEAM (a test-local subclass may instrument it). */
  protected def openLiveWindowConn(): Connection =
    val p = new Properties()
    p.setProperty("user", user)
    p.setProperty("password", password)
    p.setProperty("prepareThreshold", "0")
    p.setProperty("options", "-c statement_timeout=10000")
    DriverManager.getConnection(url, p)

  // [M9-LIVE-CREATE] lane store-reconcile: the OPT-IN verified-binding enforcement. `false`
  // (the default) is byte-identical legacy behaviour everywhere (the M8 mirror store, the
  // default store, the memory interpreter and every existing route). `true` turns ON the M9
  // live-create contract: the V10 `creation_bindings` addition is applied (via
  // Migrations.M9LiveVersions — the default schema list STAYS exactly V1–V9), the dequeue
  // gate holds any queued job without a persisted verified actor binding, and the confirmation
  // gate refuses to confirm without a binding matching the persisted original requester.
  // Constructed via [[PgStore.createForLiveCreate]] for the M9 live path; NEVER silently on.

  /** Apply migrations (idempotent). Called by [[PgStore.create]]; safe to call again.
   *  The M9 live-create store (`verifiedBindings = true`) applies [[Migrations.M9LiveVersions]]
   *  (V1–V9 + V10 creation bindings); every other route applies the DEFAULT list — EXACTLY
   *  V1–V9, byte-identical (the M8 readiness/mirror pin). */
  def ensureSchema(): Unit =
    val conn = open()
    try
      conn.setAutoCommit(false)
      Migrations.migrate(conn,
        if verifiedBindings then Migrations.M9LiveVersions else Migrations.Versions)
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

  /**
   * One short REPEATABLE READ transaction (plan §4 "close the snapshot race"): the head
   * watermark and the bounded projection are read in the SAME consistent snapshot, then closed.
   */
  private def inRepeatableRead[A](f: Connection => A): A =
    val conn = open()
    try
      conn.setAutoCommit(false)
      conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
      val result = f(conn)
      conn.commit()
      result
    catch
      case e =>
        try conn.rollback() catch case _: Exception => ()
        throw e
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
      queryList(conn, "SELECT seq, forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head FROM journal WHERE forest_id = ? ORDER BY seq",
        st => st.setString(1, forestId.value)) { rs =>
        JournalEntry(
          seq = rs.getLong("seq"), forestId = ForestId(rs.getString("forest_id")),
          conversationId = ConversationId(rs.getString("conversation_id")),
          op = rs.getString("op"), revBefore = rs.getLong("rev_before"),
          revAfter = rs.getLong("rev_after"),
          ownerAfter = Option(rs.getString("owner_after")).map(ActorId.apply),
          commitHead = rs.getLong("commit_head"),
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
      // M4 history visibility (m4-management.md §2.3; legacy `hidden_history`: any non-active
      // managed action hides the history): an M4-archived conversation HIDES the row (M4-D2)
      // AND its history is HIDDEN for everyone — the owner keeps only the SCOPED MyClaims /
      // explicit Release / manage exceptions; deleted tombstones never expose history either.
      val historyVisible =
        readable && managedStateOfPG(conn, conversationId) == ManageState.Live
      if !historyVisible then None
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

  def close(): Unit =
    // default store: nothing persistent to close (UNCHANGED no-op). opt-in server lanes:
    // TERMINAL shutdown -- mark closed, then drain each lane under its own lock (m2-A-livewindow-1835).
    liveWindows.foreach(_.shutdown())

  // ---- M2 read algebra (projection-backed bounded keyset reads; m2-reads.md amendment) ----
  //
  // Window reads NEVER traverse the tree per row: every page is a bounded indexed keyset seek
  // over the `node_flat` projection (root sort key, sibling path) with the claim status joined
  // live from `conversations`. One short REPEATABLE READ transaction captures the head watermark
  // together with the page — no sequence-as-watermark, no N+1, no full-forest walk, no cache
  // invalidation on head change (the projection IS the read model; head is captured per snapshot).

  private def currentHead(conn: Connection, forestId: ForestId): Long =
    queryOption(conn, "SELECT head FROM forests WHERE forest_id = ?",
      st => st.setString(1, forestId.value))(_.getLong(1)).getOrElse(0L)

  /** Unified node row (resolve path): Root status/archived/hidden are MIRRORED LIVE from conversations. */
  private val nodeColumns =
    """n.node_id, n.forest_id, n.workspace_id, n.conversation_id, n.kind, n.parent_id,
      |       n.birth, n.severity""".stripMargin

  private def rowToTreeNode(rs: ResultSet): TreeNode =
    TreeNode(
      id = NodeId(rs.getString("node_id")),
      forestId = ForestId(rs.getString("forest_id")),
      workspaceId = WorkspaceId(rs.getString("workspace_id")),
      conversationId = ConversationId(rs.getString("conversation_id")),
      kind = NodeKind.valueOf(rs.getString("kind")),
      parentId = Option(rs.getString("parent_id")).map(NodeId.apply),
      status = ConversationStatus.valueOf(rs.getString("eff_status")),
      archived = rs.getBoolean("eff_archived"),
      hidden = rs.getBoolean("eff_hidden"),
      birth = rs.getLong("birth"),
      severity = rs.getLong("severity"),
    )

  private def readGrantExistsSql(alias: String): String =
    s"""EXISTS (SELECT 1 FROM membership_grants mg
        | WHERE mg.forest_id = $alias.forest_id AND mg.actor_id = ?
        |   AND mg.workspace_id = $alias.workspace_id AND mg.permission = 'Read')""".stripMargin

  private val readGrantExists: String = readGrantExistsSql("n")

  /** Unified single-node select (Root status mirrored live from its conversation row). */
  private def nodeByIdSql: String =
    s"""SELECT $nodeColumns,
              |       COALESCE(c.status, n.status) AS eff_status,
              |       COALESCE(c.archived, n.archived) AS eff_archived,
              |       (n.hidden OR COALESCE(c.hidden, FALSE)) AS eff_hidden
              |FROM nodes n
              |LEFT JOIN conversations c ON c.conversation_id = n.conversation_id
              |WHERE n.node_id = ? AND n.forest_id = ? AND $readGrantExists""".stripMargin

  private def loadNodeRow(conn: Connection, actor: ActorId, forestId: ForestId, nodeId: NodeId)
      : Option[TreeNode] =
    queryOption(conn, nodeByIdSql, st => {
      st.setString(1, nodeId.value)
      st.setString(2, forestId.value)
      st.setString(3, actor.value)
    })(rowToTreeNode)

  // ---- projection window plumbing --------------------------------------------

  /** One `node_flat` row with the live claim join applied (Root status is the conversation's). */
  private final case class FlatRow(
      nodeId: NodeId,
      kind: NodeKind,
      depth: Int,
      parentId: Option[NodeId],
      birth: Long,
      severity: Long,
      status: String,
      archived: Boolean,
      workspaceId: String,
      conversationId: ConversationId,
      pathIds: String,
      vdc: Int,
      latestActivity: Long,
      rootSortKey: Long,
      rootId: NodeId,
      path: String,
      hidden: Boolean,
      chainHidden: Boolean,
      effStatus: ConversationStatus,
      effArchived: Boolean,
      effOwner: Ownership,
      effClaimRev: Long,
  )

  private val flatCols =
    """n.node_id, n.kind, n.depth, n.parent_id, n.birth, n.severity, n.status, n.archived,
      |       n.workspace_id, n.conversation_id, n.path_ids, n.vdc, n.latest_activity,
      |       n.root_sort_key, n.root_id, n.path, n.hidden, n.chain_hidden,
      |       COALESCE(c.status, n.status) AS eff_status,
      |       COALESCE(c.archived, n.archived) AS eff_archived,
      |       c.owner_id AS eff_owner, c.claim_rev AS eff_claim_rev""".stripMargin

  // Root status/archived/hidden are read LIVE from conversations via `c` (the Root status mirror).
  // Conversation visibility — OWN, ROOT, and every INTERMEDIATE ancestor conversation — is checked
  // LIVE per row by the `eligibility` path_ids walk (A1.F6/F7), NOT by per-row
  // joins here, so a conversation hidden after the projection was built goes dark WITHOUT a
  // refresh (intermediate ancestors included). The node_flat keyset seek remains the driving
  // index access; the walk is a bounded per-candidate-row filter, never a forest-wide scan.
  // [M9-LIVE-CREATE] M9 live-create mode: verified-binding enforcement AND mirror workspace
  // (the server lane wires BOTH). Every NESTED-Canvas correction below is gated on this flag so
  // the M8 mirror store and every legacy store keep byte-identical SQL and behavior.
  private def m9Live: Boolean = verifiedBindings && mirrorWorkspace.isDefined

  // A node row that IS a nested Canvas conversation: kind='Run' but carrying its OWN
  // conversation id (node_id = conversation_id = canvas:<canonical-uuid>). Only the M9 mirror
  // reconcile produces this shape (a planted reservation is ALWAYS a parentless Root); the
  // predicate is never true for M8/legacy stores, and the m9Live gate keeps that invariant
  // enforceable even though the shape cannot occur there.
  private def nestedConvSql(alias: String): String =
    s"($alias.kind = 'Run' AND $alias.node_id = $alias.conversation_id " +
      s"AND $alias.conversation_id LIKE 'canvas:%')"

  private val flatFrom: String =
    if m9Live then
      // [M9] NESTED Canvas conversations join their OWN conversation row (own status/owner/
      // claim revision) — the join condition extends past kind='Root' to the nested shape.
      s"""FROM node_flat n
         |LEFT JOIN conversations c ON c.conversation_id = n.conversation_id
         |  AND (n.kind = 'Root' OR ${nestedConvSql("n")})""".stripMargin
    else
      """FROM node_flat n
        |LEFT JOIN conversations c ON c.conversation_id = n.conversation_id AND n.kind = 'Root'""".stripMargin

  private def flatRow(rs: ResultSet): FlatRow =
    FlatRow(
      nodeId = NodeId(rs.getString("node_id")),
      kind = NodeKind.valueOf(rs.getString("kind")),
      depth = rs.getInt("depth"),
      parentId = Option(rs.getString("parent_id")).map(NodeId.apply),
      birth = rs.getLong("birth"),
      severity = rs.getLong("severity"),
      status = rs.getString("status"),
      archived = rs.getBoolean("archived"),
      workspaceId = rs.getString("workspace_id"),
      conversationId = ConversationId(rs.getString("conversation_id")),
      pathIds = rs.getString("path_ids"),
      vdc = rs.getInt("vdc"),
      latestActivity = rs.getLong("latest_activity"),
      rootSortKey = rs.getLong("root_sort_key"),
      rootId = NodeId(rs.getString("root_id")),
      path = rs.getString("path"),
      hidden = rs.getBoolean("hidden"),
      chainHidden = rs.getBoolean("chain_hidden"),
      effStatus = statusOf(rs.getString("eff_status")),
      effArchived = rs.getBoolean("eff_archived"),
      effOwner = ownershipOf(rs.getString("eff_owner")),
      effClaimRev = rs.getLong("eff_claim_rev"),
    )

  /** The shared eligibility fragment (one implementation for every window statement). */
  private final case class Elig(sql: String, binds: List[Any])

  private def bindAll(ps: PreparedStatement, binds: List[Any]): Unit =
    var i = 1
    binds.foreach {
      case s: String => ps.setString(i, s); i += 1
      case n: Int => ps.setInt(i, n); i += 1
      case l: Long => ps.setLong(i, l); i += 1
      // M4-I2: the view-filter time bounds are Doubles (root start seconds).
      case d: Double => ps.setDouble(i, d); i += 1
      case a: Array[String] =>
        ps.setArray(i, ps.getConnection.createArrayOf("text", a.asInstanceOf[Array[Object]])); i += 1
      case other => throw new IllegalArgumentException(s"unsupported bind: $other")
    }

  private def predicateSql(p: ReadPredicate, n: String = "n", c: String = "c"): String =
    // [M9] A NESTED Canvas conversation row (kind='Run' but its OWN conversation) is filtered
    // by its OWN conversation's live facts (like a Root) — never by the root ancestor's, never
    // by telemetry node status alone. Plain Run nodes keep the legacy node-status rule exactly.
    def rootOrNested: String = s"($n.kind = 'Root' OR ${nestedConvSql(n)})"
    def plainRun: String = s"($n.kind = 'Run' AND NOT ${nestedConvSql(n)})"
    p match
      case ReadPredicate.Failed =>
        if m9Live then
          s"""(($rootOrNested AND $c.status = 'Failed') OR ($plainRun AND $n.status = 'Failed'))"""
        else
          s"""(($n.kind = 'Root' AND $c.status = 'Failed') OR ($n.kind = 'Run' AND $n.status = 'Failed'))"""
      case ReadPredicate.Growing =>
        if m9Live then
          s"""(($rootOrNested AND $c.status = 'Growing') OR ($plainRun AND $n.status = 'Growing'))"""
        else
          s"""(($n.kind = 'Root' AND $c.status = 'Growing') OR ($n.kind = 'Run' AND $n.status = 'Growing'))"""
      case ReadPredicate.Settled =>
        if m9Live then
          s"""(($rootOrNested AND $c.status = 'Settled') OR ($plainRun AND $n.status = 'Settled'))"""
        else
          s"""(($n.kind = 'Root' AND $c.status = 'Settled') OR ($n.kind = 'Run' AND $n.status = 'Settled'))"""
      case ReadPredicate.Archived =>
        if m9Live then
          s"""(($rootOrNested AND $c.archived) OR ($plainRun AND $n.archived))"""
        else
          s"""(($n.kind = 'Root' AND $c.archived) OR ($n.kind = 'Run' AND $n.archived))"""
      // A Run has no claim of its own; "unclaimed" is trivially true for it (ReadPolicy parity).
      // [M9] a NESTED Canvas conversation row is claimed by its OWN conversation: "unclaimed"
      // means ITS owner is NULL (like a Root) — never trivially true for it.
      case ReadPredicate.Unclaimed =>
        if m9Live then
          s"""(($rootOrNested AND $c.owner_id IS NULL) OR $plainRun)"""
        else
          s"""($n.kind = 'Run' OR $c.owner_id IS NULL)"""

  /** Fold positions of the requested folds that exist in the projection (missing ids fold nothing). */
  private def foldPaths(conn: Connection, forestId: ForestId, folds: Set[NodeId]): List[(String, String)] =
    if folds.isEmpty then Nil
    else
      queryList(conn,
        "SELECT node_id, root_id, path FROM node_flat WHERE forest_id = ? AND node_id = ANY(?)",
        ps => {
          ps.setString(1, forestId.value)
          ps.setArray(2, ps.getConnection.createArrayOf("text", folds.toList.map(_.value).toArray.asInstanceOf[Array[Object]]))
        })(rs => (rs.getString("root_id"), rs.getString("path")))

  private def eligibility(
      forestId: ForestId,
      actor: ActorId,
      request: WindowRequest,
      foldPairs: List[(String, String)],
      nowSeconds: Double,
      alias: String = "n",
      convAlias: String = "c",
      withContext: Boolean = true,
  ): Elig =
    val sb = new StringBuilder
    val binds = List.newBuilder[Any]
    sb.append(s"$alias.forest_id = ?")
    binds += forestId.value
    // Chain visibility: self or any ancestor hidden excludes the row (maintained in node_flat;
    // ProjectionOps merges conversation-hidden for ALL kinds at build/refresh time).
    sb.append(s" AND NOT $alias.chain_hidden")
    // LIVE conversation walk over the FULL ancestry (A1.F6/F7): a row is excluded
    // when ANY node on its path — self, EVERY intermediate ancestor, or the Root — belongs to a
    // conversation that is hidden RIGHT NOW. `chain_hidden` is build-maintained and goes stale when
    // a conversation is hidden after the last projection refresh; this re-reads conversation.hidden
    // LIVE per hop, so a newly-hidden INTERMEDIATE conversation cannot leak its subtree through
    // descendants / aggregates / window rows, nor via a stale node_flat snapshot. The walk is per
    // candidate row over path_ids (PK joins under the index-driven keyset scan — bounded, NOT a
    // forest-wide scan) and subsumes the own-conversation and root-conversation checks. Fail-closed:
    // a missing conversation row yields no `pc` row, so a corrupt path cannot pass as visible.
    sb.append(
      s""" AND NOT EXISTS (SELECT 1
                          | FROM unnest(string_to_array($alias.path_ids, '/')) AS p(pid)
                          | JOIN nodes pn ON pn.node_id = p.pid
                          | JOIN conversations pc ON pc.conversation_id = pn.conversation_id
                          | WHERE pc.hidden)""".stripMargin)
    sb.append(s" AND ${readGrantExistsSql(alias)}")
    binds += actor.value
    request.workspaceScope.foreach { ws =>
      sb.append(s" AND $alias.workspace_id = ?")
      binds += ws.value
    }
    sb.append(s" AND $alias.depth >= ?")
    binds += request.minDepth
    request.maxDepth.foreach { max =>
      sb.append(s" AND $alias.depth <= ?")
      binds += max
    }
    request.predicates.toList.sortBy(_.toString).foreach { p =>
      sb.append(" AND ").append(predicateSql(p, alias, convAlias))
    }
    if foldPairs.nonEmpty then
      // A row is fold-hidden iff a STRICT ancestor (or the Root itself, for depth > 0 rows) is
      // folded. The folded node's own row stays visible (ReadPolicy.foldedOut parity).
      sb.append(
        s""" AND NOT EXISTS (SELECT 1 FROM unnest(?::text[], ?::text[]) AS f(fid, fpath)
                           | WHERE f.fid = $alias.root_id
                           |   AND ((f.fpath = '' AND $alias.depth > 0)
                           |        OR (f.fpath <> '' AND $alias.path LIKE f.fpath || '.%')))""".stripMargin)
      binds += foldPairs.map(_._1).toArray
      binds += foldPairs.map(_._2).toArray
    // M4-I1/I2 (tools/engine/m4-filters.md §4): the ACTIVE view-filter fragment — the SQL
    // mirror of the shared ViewFilter semantics. Empty when the view is absent/default
    // (frozen fast path: the eligibility is byte-identical to the frozen M2 fragment).
    if viewActive(request) then
      val (viewSql, viewBinds) =
        viewFilterFragments(forestId, request, nowSeconds, alias, convAlias)
      if withContext then
        // M4-I2 row membership: a row is a VIEW HIT or a CONTEXT ANCESTOR of one — the wire
        // record carries no ancestor ids, so ancestor context rides the row set itself.
        val body = if viewSql.isEmpty then "true" else viewSql.stripPrefix(" AND ")
        val (ctxSql, ctxBinds) =
          contextExists(forestId, actor, request, foldPairs, nowSeconds, alias)
        sb.append(s" AND ($body OR $ctxSql)")
        viewBinds.foreach(b => binds += b)
        ctxBinds.foreach(b => binds += b)
      else
        sb.append(viewSql)
        viewBinds.foreach(b => binds += b)
    Elig(sb.toString, binds.result())

  /** M4-I1/I2: an ACTIVE view — present and not default. Every filter/context branch hangs off
   *  this; the absent/default path is byte-identical to the frozen M2 fast path. */
  private def viewActive(request: WindowRequest): Boolean =
    request.view.exists(v => !v.isDefault)

  /**
   * M4-I2 context membership (tools/engine/m4-filters.md §4): the candidate row is a CONTEXT
   * ANCESTOR ROW iff some STRICT DESCENDANT is a hit — a set-based `EXISTS` over the
   * descendant's INDEX RANGE, never a per-row round trip and never a whole-forest load.
   *
   * A descendant `d` of `n` inherits `n`'s `root_sort_key`/`root_id` at projection time and its
   * `path` extends `n.path` with `.` + a 9-digit rank, so the subtree is EXACTLY the btree
   * range `path > n.path || '.' AND path < n.path || ':'` inside the
   * (forest_id, root_sort_key, root_id, path) window index — a genuine index range scan per
   * candidate, early-terminating at the first hit. The boundary comparison is '.' vs ':' (both
   * punctuation): '.' sorts before ':' under C, glibc and ICU collations alike, and later
   * siblings differ at a DIGIT position (excluded by the same range). The inner predicate is
   * the FULL hit eligibility over alias `d`/`cd` with NO context term of its own — hits are
   * matches, never context (withContext = false breaks the recursion).
   */
  private def contextExists(
      forestId: ForestId,
      actor: ActorId,
      request: WindowRequest,
      foldPairs: List[(String, String)],
      nowSeconds: Double,
      outerAlias: String,
  ): (String, List[Any]) =
    val inner = eligibility(forestId, actor, request, foldPairs, nowSeconds,
      alias = "d", convAlias = "cd", withContext = false)
    // [M9] the context-descendant join extends to nested Canvas conversations (own conversation
    // row), mirroring flatFrom; non-M9 stores keep the kind='Root'-only join byte-identically.
    val dConvJoin =
      if m9Live then
        s"LEFT JOIN conversations cd ON cd.conversation_id = d.conversation_id " +
          s"AND (d.kind = 'Root' OR ${nestedConvSql("d")})"
      else
        "LEFT JOIN conversations cd ON cd.conversation_id = d.conversation_id AND d.kind = 'Root'"
    val sql =
      s"""EXISTS (SELECT 1 FROM node_flat d
         |$dConvJoin
         |WHERE d.forest_id = $outerAlias.forest_id
         |  AND d.root_sort_key = $outerAlias.root_sort_key
         |  AND d.root_id = $outerAlias.root_id
         |  AND d.path > $outerAlias.path || '.'
         |  AND d.path < $outerAlias.path || ':'
         |  AND ${inner.sql})""".stripMargin
    (sql, inner.binds)

  /**
   * M4-I1/I2 view-filter fragment (tools/engine/m4-filters.md §4): the AND-combined server-side
   * filter predicates over each candidate row's PUBLIC labels — the SQL mirror of the shared
   * [[ViewFilter]] semantics (same derivation rules, same closed haystack, same root-born time
   * and root-owner unclaimed rules). Empty when the view is absent/default. `alias`/`convAlias`
   * parameterize the row/conversation aliases so the I2 CONTEXT membership can embed this same
   * fragment over an inner `d`/`cd` scope (the subtree-hit EXISTS).
   *
   * BOUNDED per candidate row, never a whole-forest load: the ingest record is a PK-indexed
   * `ingest_nodes` scalar subquery over the canonical `ProducerJson.encodeNode` JSON
   * (`{born, fields:{key:{clock,t,value:{kind,value}}}}` — inspected encoding, m3-store.md
   * §4/§7.2), the ROOT-owner claim a PK-indexed root row + its conversation lookup, the root
   * start is `root_sort_key` arithmetic (root_sort_key = -root birth millis; ProjectionOps).
   * The keyset index on node_flat remains the driving access; every fragment term is a bounded
   * per-row filter. Every value crosses as a parameter (needle patterns, exclusion arrays,
   * clock bounds).
   *
   * Parity notes (M4-I2 corrected): the failure-marker comparison mirrors `ClockOrder.beats` —
   * failedWins = failed defined AND NOT beats(turn, failed) = (turn undefined OR failed.t >
   * turn.t OR (times equal AND failed clock key >= turn clock key)): a STRICT `>` on time with
   * a `>=` clock-key tie (ties go to `_failed`) — NEVER `>=` on time alone, which short-circuits
   * the OR and defeats the tie-break (an equal-time turn with a LARGER clock key must win).
   * Text clock keys compare by CODE POINT via `convert_to(..., 'UTF8')` byte ordering (never
   * the collation-dependent text `>`); the outcome/activity defaults mirror `RunInfo` (`idle` /
   * `unknown`); a no-record ROOT mirrors its public lifecycle (Failed => failed, Settled =>
   * finished; Growing is ambiguous upstream => unknown) while a no-record RUN always falls back
   * to the closed `unknown` label (a Run's status is an M2 mirror, never an outcome label —
   * `ViewFilter.labelsOf` agrees); the search pattern carries BOTH wildcards (`%needle%` —
   * infix, never prefix-only); the `hasRecord` guard is a BOOLEAN scalar subquery (CASE WHEN
   * takes a boolean, never an integer); and `Last(d)` is bounded ABOVE by the sweep clock too
   * (a future-born root is outside every rolling window).
   */
  private def viewFilterFragments(
      forestId: ForestId,
      request: WindowRequest,
      nowSeconds: Double,
      alias: String = "n",
      convAlias: String = "c",
  ): (String, List[Any]) =
    request.view match
      case Some(v) if !v.isDefault =>
        val sb = new StringBuilder
        val binds = List.newBuilder[Any]
        // The LIKE escape character is a literal backslash, spelled as a normal string so the
        // interpolated SQL below never processes a backslash-quote as a Scala escape (the I2
        // stray-quote fix).
        val esc = "'\\'"

        // -- search: the CLOSED public haystack (id / owning conversation / workspace / type /
        //    status). Needle trimmed + lowercased once; LIKE wildcards escaped. Assignment,
        //    summary, profiles, digests and raw producer ids are UNREPRESENTABLE here.
        ViewFilter.needleOf(v.search).foreach { needle =>
          val escaped = new StringBuilder
          needle.foreach { c =>
            if c == '%' || c == '_' || c == '\\' then escaped.append('\\')
            escaped.append(c)
          }
          // BOTH wildcards (I2): the missing trailing '%' silently turned infix search into a
          // prefix search.
          val pattern = "%" + escaped.toString + "%"
          sb.append(
            s""" AND ($alias.node_id ILIKE ? ESCAPE $esc
               |   OR $alias.conversation_id ILIKE ? ESCAPE $esc
               |   OR $alias.workspace_id ILIKE ? ESCAPE $esc
               |   OR (CASE WHEN $alias.kind = 'Root' THEN 'canvas' ELSE 'run' END) ILIKE ? ESCAPE $esc
               |   OR lower(COALESCE($convAlias.status, $alias.status)) ILIKE ? ESCAPE $esc)""".stripMargin)
          List.fill(5)(pattern).foreach(binds += _)
        }

        // -- true workspace exclusion (the registered workspace, never a derived label).
        if v.excludedWorkspaces.nonEmpty then
          sb.append(s" AND NOT ($alias.workspace_id = ANY(?::text[]))")
          binds += v.excludedWorkspaces.toList.toArray

        // -- ingest-record scalar subqueries (one PK-indexed lookup per occurrence). Bind
        //    discipline: JDBC binds are POSITIONAL — every expression builder below calls its
        //    subquery defs IN EXACTLY THE ORDER THE PLACEHOLDERS APPEAR IN ITS TEXT, and is
        //    embedded at most once per predicate term, so the appended bind list always
        //    matches the placeholder order of the final fragment.
        def recSub(body: String): String =
          binds += forestId.value
          s"(SELECT $body FROM ingest_nodes r WHERE r.forest_id = ? AND r.node_id = $alias.node_id)"
        def failedT: String = recSub("(r.record::jsonb #>> '{fields,_failed,t}')::double precision")
        def failedK: String = recSub("r.record::jsonb #>> '{fields,_failed,clock}'")
        def turnT: String = recSub("(r.record::jsonb #>> '{fields,_turn,t}')::double precision")
        def turnK: String = recSub("r.record::jsonb #>> '{fields,_turn,clock}'")
        def stateText: String = recSub(
          "CASE WHEN r.record::jsonb #>> '{fields,state,value,kind}' = 'text' " +
            "THEN r.record::jsonb #>> '{fields,state,value,value}' END")
        def activityText: String = recSub(
          "CASE WHEN r.record::jsonb #>> '{fields,activity,value,kind}' = 'text' " +
            "THEN r.record::jsonb #>> '{fields,activity,value,value}' END")
        // I2: a BOOLEAN scalar subquery — `WHEN <integer>` is not valid SQL.
        def hasRecord: String = recSub("true")

        /** RunInfo rule 2 parity (I2 corrected — `>`/`>=`): failedWins = failed defined AND
         *  NOT beats(turn, failed) = (turn time undefined OR failed.t > turn.t OR (times equal
         *  AND failed clock key >= turn clock key)). Missing `_turn` always loses; TIES on both
         *  (t, key) go to `_failed`; an equal-time turn with a LARGER clock key WINS the
         *  tie-break — the earlier `>=`-on-time-only form short-circuited exactly that case
         *  (pinned by the equal-time newer-turn test in both store specs). Clock keys compare
         *  by code point via UTF-8 byte order. Placeholder order in the text == the def-call
         *  order below (positional binds). */
        def failedWins: String =
          val f0 = failedT // "f0 IS NOT NULL"
          val t1 = turnT   // "t1 IS NULL"
          val f2 = failedT // "f2 > t2"
          val t2 = turnT
          val f3 = failedT // "f3 = t3"
          val t3 = turnT
          val fk = failedK // convert_to(fk) >=
          val tk = turnK   //   convert_to(tk)
          s"""($f0 IS NOT NULL AND ($t1 IS NULL OR $f2 > $t2 OR ($f3 = $t3 AND convert_to($fk, 'UTF8') >= convert_to($tk, 'UTF8'))))"""

        def outcomeExpr: String =
          // I2 bind-order fix: the subquery defs are called in EXACTLY the order their
          // placeholders appear in the text below (fw, hr, st) — JDBC binds are positional;
          // never rely on two defs coincidentally binding the same value.
          val fw = failedWins
          val hr = hasRecord
          val st = stateText
          // I2: the lifecycle mirror is ROOT-ONLY — a Run's TreeNode.status is an M2 mirror,
          // never an outcome label; Settled roots mirror `finished` (labelsOf parity).
          s"""(CASE
              | WHEN $fw THEN 'failed'
              | WHEN $hr THEN COALESCE($st, 'idle')
              | WHEN $alias.kind = 'Root' AND COALESCE($convAlias.status, $alias.status) = 'Failed' THEN 'failed'
              | WHEN $alias.kind = 'Root' AND COALESCE($convAlias.status, $alias.status) = 'Settled' THEN 'finished'
              | ELSE 'unknown' END)""".stripMargin

        def activityExpr: String =
          val fw = failedWins
          val at = activityText
          s"""(CASE WHEN $fw THEN 'idle' ELSE COALESCE($at, 'unknown') END)""".stripMargin

        // -- outcome / activity exclusion + failed-only (failed INCLUDES the failure marker).
        if v.excludedOutcomes.nonEmpty then
          sb.append(s" AND NOT (${outcomeExpr} = ANY(?::text[]))")
          binds += v.excludedOutcomes.toList.toArray
        if v.excludedActions.nonEmpty then
          sb.append(s" AND NOT (${activityExpr} = ANY(?::text[]))")
          binds += v.excludedActions.toList.toArray
        if v.failedOnly then
          sb.append(s" AND ${outcomeExpr} = 'failed'")

        // -- unclaimed: the OWNING conversation holds no live claim owner — the ROOT owner
        //    for EVERY row (I2 parity fix with WindowEngine's claimOf(root)): the root is
        //    resolved through node_flat.root_id (a Root's own root_id is itself), NEVER the
        //    row's OWN conversation — a run under a claimed conversation is NOT unclaimed
        //    (the legacy isUnclaimed parent-chain rule). Bounded: one PK-indexed nodes row
        //    + its conversation row per candidate; a missing conversation row fails open to
        //    unclaimed EXACTLY like the memory interpreter's claimOf (no row => Unowned).
        if v.unclaimedOnly then
          // [M9] a NESTED Canvas conversation row is claimed by its OWN conversation: the owner
          // lookup resolves the row ITSELF (never the root ancestor). Root and plain Run rows
          // keep the root-owner rule byte-identically.
          val ownerNode =
            if m9Live then
              s"CASE WHEN ${nestedConvSql(alias)} THEN $alias.node_id ELSE $alias.root_id END"
            else s"$alias.root_id"
          sb.append(
            s""" AND NOT EXISTS (SELECT 1
               | FROM nodes rn
               | JOIN conversations cr ON cr.conversation_id = rn.conversation_id
               | WHERE rn.node_id = $ownerNode AND rn.forest_id = $alias.forest_id
               |   AND cr.owner_id IS NOT NULL)""".stripMargin)

        // -- time over the OWNING canvas/root start (root_sort_key = -birth millis => seconds).
        val rootStart = s"((-$alias.root_sort_key)::double precision / 1000.0)"
        v.time match
          case M4Filters.TimeRange.All => ()
          case M4Filters.TimeRange.Last(durationSeconds) =>
            // I2: bounded ABOVE by the sweep clock too — a future-born root is outside every
            // rolling window (ViewFilter.matchesTime parity; ties inclusive on both ends).
            sb.append(s" AND $rootStart >= ? AND $rootStart <= ?")
            binds += (nowSeconds - durationSeconds.toDouble)
            binds += nowSeconds
          case M4Filters.TimeRange.Custom(from, to) =>
            sb.append(s" AND $rootStart >= ? AND $rootStart <= ?")
            binds += from
            binds += to

        (sb.toString, binds.result())
      case _ => ("", Nil)

  /** DFS keyset comparison as a ROW-VALUE comparison: on PG 16 the planner drives the btree index
   *  on (forest_id, root_sort_key, root_id, path) with a genuine bounded range scan
   *  (`Index Cond: (ROW(a, b, c) > ROW(...))` — measured, see m2-reads.md amendment §5). The OR-
   *  expanded form is logically equivalent but is NOT planned as one index range (it degrades to
   *  nested-loop + top-N sort), so it is deliberately not used here. Callers bind (rk, rid, path)
   *  once each, in order. */
  private def keyCmp(op: String): String =
    s"(n.root_sort_key, n.root_id, n.path) $op (?, ?, ?)"

  private def rootKeyCmp(op: String): String =
    s"(n.root_sort_key, n.root_id) $op (?, ?)"

  private def keysetPage(
      conn: Connection,
      elig: Elig,
      key: (Long, String, String),
      backward: Boolean,
      limit: Int,
  ): List[FlatRow] =
    val (rk, rid, path) = key
    val op = if backward then "<" else ">"
    val cmp = keyCmp(op)
    val dir = if backward then "DESC" else "ASC"
    val sql =
      s"SELECT $flatCols $flatFrom WHERE ${elig.sql} AND $cmp ORDER BY n.root_sort_key $dir, n.root_id $dir, n.path $dir LIMIT ?"
    val keyBinds = List[Any](rk, rid, path)
    queryList(conn, sql, ps => bindAll(ps, elig.binds ++ keyBinds ++ List(limit)))(flatRow)

  private def startPage(conn: Connection, elig: Elig, limit: Int): List[FlatRow] =
    val sql =
      s"SELECT $flatCols $flatFrom WHERE ${elig.sql} ORDER BY n.root_sort_key, n.root_id, n.path ASC LIMIT ?"
    queryList(conn, sql, ps => bindAll(ps, elig.binds ++ List(limit)))(flatRow)

  private def rootKeysetPage(
      conn: Connection,
      elig: Elig,
      key: (Long, String),
      backward: Boolean,
      limit: Int,
  ): List[FlatRow] =
    val (rk, rid) = key
    val op = if backward then "<" else ">"
    val dir = if backward then "DESC" else "ASC"
    val sql = s"SELECT $flatCols $flatFrom WHERE ${elig.sql} AND n.kind = 'Root' AND ${rootKeyCmp(op)} ORDER BY n.root_sort_key $dir, n.root_id $dir LIMIT ?"
    val keyBinds = List[Any](rk, rid)
    queryList(conn, sql, ps => bindAll(ps, elig.binds ++ keyBinds ++ List(limit)))(flatRow)

  private def anchorRaw(conn: Connection, forestId: ForestId, nodeId: NodeId): Option[FlatRow] =
    queryOption(conn,
      s"SELECT $flatCols $flatFrom WHERE n.forest_id = ? AND n.node_id = ?",
      st => { st.setString(1, forestId.value); st.setString(2, nodeId.value) })(flatRow)

  private def anchorEligibleRow(conn: Connection, elig: Elig, nodeId: NodeId): Option[FlatRow] =
    queryOption(conn,
      s"SELECT $flatCols $flatFrom WHERE ${elig.sql} AND n.node_id = ?",
      ps => bindAll(ps, elig.binds ++ List(nodeId.value)))(flatRow)

  private def topRootQuery(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      scope: Option[WorkspaceId],
      request: WindowRequest,
      elig: Elig,
  ): Option[NodeId] =
    if viewActive(request) then
      // M4-I2: under an ACTIVE view topRoot is the newest root that is a ROW of the FILTERED
      // set — the SAME eligibility fragment as the page (grants/hidden/depth/predicates/folds
      // + view hit OR context ancestor): a filter read never points at a root the view
      // excluded, and hidden roots stay excluded (chain + live conversation walk inside the
      // fragment). No hidden counts ride topRoot on any path.
      val sql =
        s"""SELECT n.node_id FROM node_flat n
           |LEFT JOIN conversations c ON c.conversation_id = n.conversation_id
           |WHERE n.kind = 'Root' AND ${elig.sql}
           |ORDER BY n.root_sort_key, n.root_id LIMIT 1""".stripMargin
      queryOption(conn, sql, ps => bindAll(ps, elig.binds))(rs => NodeId(rs.getString(1)))
    else
      val wsClause = scope.map(_ => " AND n.workspace_id = ?").getOrElse("")
      // A1.F6: topRoot must skip a conversation-hidden root LIVE (the snapshot `hidden` flag alone
      // is stale after a post-build conversation mutation). For a Root, own == root conversation.
      val sql =
        s"""SELECT n.node_id FROM node_flat n
           |LEFT JOIN conversations c ON c.conversation_id = n.conversation_id
           |WHERE n.forest_id = ? AND n.kind = 'Root' AND NOT n.hidden AND NOT COALESCE(c.hidden, TRUE)
           |  AND $readGrantExists $wsClause
           |ORDER BY n.root_sort_key, n.root_id LIMIT 1""".stripMargin
      queryOption(conn, sql, ps => bindAll(ps, List(forestId.value, actor.value) ++ scope.map(_.value)))(
        rs => NodeId(rs.getString(1)))

  private def countEligible(conn: Connection, elig: Elig, key: Option[(Long, String, String)]): Long =
    val (cmp, binds) = key match
      case Some((rk, rid, path)) => (s" AND ${keyCmp("<")}", List[Any](rk, rid, path))
      case None => ("", Nil)
    val sql = s"SELECT count(*) $flatFrom WHERE ${elig.sql}$cmp"
    queryOption(conn, sql, ps => bindAll(ps, elig.binds ++ binds))(_.getLong(1)).getOrElse(0L)

  /**
   * Positional memory of a removed node, served ONLY while the actor's CURRENT authorization
   * still trusts it (A1.F9). Requirements, all fail-closed: the grave's forest
   * must match; its workspace must be grant-readable; it must not be hidden; and its V4 scope
   * metadata (own + root conversation) must be PRESENT and both conversations still visible.
   * UNKNOWN (NULL) scope DEFAULTS TO DENY: a grave whose scope was never recorded
   * — a pre-V4 row, or an e2e/harness grave injected without explicit scope — is REDACTED
   * (treated as untrusted), never served as "unconstrained". Existing rows therefore go dark until
   * D coordinates explicit-scope grave metadata (see m2-reads.md A1.4).
   */
  private def grave(conn: Connection, forestId: ForestId, actor: ActorId, nodeId: NodeId): Option[NodeGrave] =
    queryOption(conn,
      """SELECT g.node_id, g.forest_id, g.workspace_id, g.parent_id, g.kind, g.birth, g.severity
         |FROM node_graves g
         |LEFT JOIN conversations oc ON oc.conversation_id = g.own_conversation_id
         |LEFT JOIN conversations rc ON rc.conversation_id = g.root_conversation_id
         |WHERE g.node_id = ? AND g.forest_id = ? AND NOT g.hidden
         |  AND EXISTS (SELECT 1 FROM membership_grants mg
         |              WHERE mg.forest_id = g.forest_id AND mg.actor_id = ?
         |                AND mg.workspace_id = g.workspace_id AND mg.permission = 'Read')
         |  AND g.own_conversation_id IS NOT NULL
         |  AND g.root_conversation_id IS NOT NULL
         |  AND NOT COALESCE(oc.hidden, TRUE)
         |  AND NOT COALESCE(rc.hidden, TRUE)""".stripMargin,
      st => {
        st.setString(1, nodeId.value)
        st.setString(2, forestId.value)
        st.setString(3, actor.value)
      }) { rs =>
      NodeGrave(
        id = NodeId(rs.getString("node_id")),
        forestId = ForestId(rs.getString("forest_id")),
        workspaceId = WorkspaceId(rs.getString("workspace_id")),
        parentId = Option(rs.getString("parent_id")).map(NodeId.apply),
        kind = NodeKind.valueOf(rs.getString("kind")),
        birth = rs.getLong("birth"),
        severity = rs.getLong("severity"),
      )
    }

  private def padRank(rank: Int): String = f"$rank%09d"

  /**
   * Structural key of a REMOVED anchor, reconstructed from graves (deterministic
   * nearest-neighbor fallback; never an error). A run grave positions among its parent's
   * surviving children by child key; the virtual path sorts strictly between the preceding
   * sibling's subtree and the following sibling (the ":." marker beats every digit, so it can
   * never collide with a real rank). Mirrors WindowEngine.graveRank's slot semantics.
   */
  private def graveKey(conn: Connection, forestId: ForestId, actor: ActorId, id: NodeId): Option[(Long, String, String)] =
    grave(conn, forestId, actor, id).flatMap { g =>
      if g.kind == NodeKind.Root then Some((-g.birth, g.id.value, ""))
      else
        g.parentId match
          case None => Some((-g.birth, g.id.value, ""))
          case Some(p) =>
            anchorRaw(conn, forestId, p) match
              case Some(pr) =>
                val before = countChildrenBefore(conn, forestId, p, g)
                // Virtual child-slot key: the grave occupies slot `before` among the parent's
                // surviving children; the ":." marker sorts after any real rank at that slot
                // and before the next real rank (child paths never contain ":").
                val virtPath =
                  if pr.path.isEmpty then padRank(before) else s"${pr.path}.${padRank(before)}"
                Some((pr.rootSortKey, pr.rootId.value, virtPath + ".:"))
              case None =>
                // Parent also removed: recurse; if it vanished without a TRUSTED grave record,
                // degrade deterministically to a root-level key (WindowEngine.graveRank parity).
                graveKey(conn, forestId, actor, p).orElse(Some((-g.birth, g.id.value, "")))
    }

  /** Aggregate-mode anchor mapping for a removed anchor (graves only; defensive own-id fallback,
   *  mirroring WindowEngine.planAggregate). */
  private def graveRootKey(conn: Connection, forestId: ForestId, actor: ActorId, id: NodeId): Option[(Long, String)] =
    grave(conn, forestId, actor, id).flatMap { g =>
      if g.kind == NodeKind.Root then Some((-g.birth, g.id.value))
      else
        g.parentId.flatMap(pid => grave(conn, forestId, actor, pid)) match
          case Some(pg) => graveRootKey(conn, forestId, actor, pg.id)
          case None     => Some((-g.birth, g.id.value))
    }

  /** Surviving children of `parentId` that sort strictly BEFORE the grave's child key. */
  private def countChildrenBefore(conn: Connection, forestId: ForestId, parentId: NodeId, g: NodeGrave): Int =
    queryOption(conn,
      """SELECT count(*) FROM nodes c
        |WHERE c.forest_id = ? AND c.parent_id = ?
        |  AND (c.severity > ? OR (c.severity = ? AND (c.birth < ? OR (c.birth = ? AND c.node_id < ?))))""".stripMargin,
      st => {
        st.setString(1, forestId.value)
        st.setString(2, parentId.value)
        st.setLong(3, g.severity)
        st.setLong(4, g.severity)
        st.setLong(5, g.birth)
        st.setLong(6, g.birth)
        st.setString(7, g.id.value)
      })(_.getInt(1)).getOrElse(0)

  // [M9] the row-level mirror of nestedConvSql: a Run node carrying its OWN canvas conversation
  // (gated on m9Live so non-M9 stores are byte-identical).
  private def nestedOwnConv(r: FlatRow): Boolean =
    m9Live && r.kind == NodeKind.Run &&
      r.nodeId.value == r.conversationId.value &&
      r.conversationId.value.startsWith(Creation.CanonicalPrefix)

  private def toWindowNode(r: FlatRow, rowIds: Set[NodeId]): WindowNode =
    // pathIds carries the node itself last; ancestors are everything before it, nearest first.
    val ancestors = r.pathIds.split('/').toList.dropRight(1).reverse.filterNot(id => rowIds.contains(NodeId(id)))
    WindowNode(
      id = r.nodeId,
      conversationId = r.conversationId,
      depth = r.depth,
      parentId = r.parentId,
      kind = r.kind,
      status = r.effStatus,
      archived = r.effArchived,
      birth = r.birth,
      severity = r.severity,
      // [M9] a NESTED Canvas conversation row carries its OWN owner/claim revision (joined via
      // the extended flatFrom); a plain Run node stays Unowned/0 (telemetry never claims).
      owner = if r.kind == NodeKind.Root || nestedOwnConv(r) then r.effOwner else Ownership.Unowned,
      claimRev = if r.kind == NodeKind.Root || nestedOwnConv(r) then r.effClaimRev else 0L,
      ancestorIds = ancestors.map(NodeId.apply),
      edgeClipped = r.parentId.exists(id => !rowIds.contains(id)),
      descendantCount = r.vdc,
      latestActivity = r.latestActivity,
    )

  private type PageParts = (List[WindowNode], Boolean, Option[NodeId], Boolean, Boolean)

  private def assemble(
      rows: List[FlatRow],
      anchorHit: Boolean,
      neighbor: Option[NodeId],
      hasMoreBefore: Boolean,
      hasMoreAfter: Boolean,
  ): PageParts =
    val rowIds = rows.map(_.nodeId).toSet
    (rows.map(r => toWindowNode(r, rowIds)), anchorHit, neighbor, hasMoreBefore, hasMoreAfter)

  /** Current Read grant for one workspace in one forest (uniform across a continuous chain). */
  private def canReadWorkspace(conn: Connection, forestId: ForestId, actor: ActorId, workspaceId: WorkspaceId): Boolean =
    queryOption(conn,
      """SELECT 1 FROM membership_grants
        |WHERE forest_id = ? AND actor_id = ? AND workspace_id = ? AND permission = 'Read'""".stripMargin,
      st => { st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, workspaceId.value) })(
      _.getInt(1)).isDefined

  /**
   * Full structural + conversational + grant visibility of ONE node for an actor (A1.F1/F2/F4):
   * the node and every ancestor must exist, live in this forest and the SAME
   * workspace, be unhidden, belong to a still-visible conversation, and be grant-readable; a Root
   * must have no parent and a Run must have one. Two bounded indexed queries (one PK fetch + one
   * recursive CTE, depth-bounded with PK joins — no per-row roundtrips, no forest-wide scan).
   * Fail-closed: a missing parent, a missing conversation row, or any broken chain is never
   * trusted. Grants are checked once: a continuous chain shares one workspace.
   */
  private def nodeVisibleChain(conn: Connection, forestId: ForestId, actor: ActorId, nodeId: NodeId): Boolean =
    nodeChainStatus(conn, forestId, actor, nodeId).getOrElse(false)

  /** Like nodeVisibleChain, but None when the node does not exist at all (caller decides). */
  private def nodeChainStatus(conn: Connection, forestId: ForestId, actor: ActorId, nodeId: NodeId): Option[Boolean] =
    queryOption(conn,
      "SELECT forest_id, workspace_id FROM nodes WHERE node_id = ?",
      st => st.setString(1, nodeId.value)) { rs =>
      (ForestId(rs.getString(1)), WorkspaceId(rs.getString(2)))
    } match
      case None => None
      case Some((nf, nws)) =>
        if nf != forestId || !canReadWorkspace(conn, forestId, actor, nws) then Some(false)
        else
          Some(queryOption(conn,
            """WITH RECURSIVE chain AS (
              |  SELECT n.node_id, n.parent_id, n.kind, n.conversation_id, n.hidden, n.forest_id, n.workspace_id
              |  FROM nodes n WHERE n.node_id = ?
              |  UNION ALL
              |  SELECT p.node_id, p.parent_id, p.kind, p.conversation_id, p.hidden, p.forest_id, p.workspace_id
              |  FROM nodes p JOIN chain c ON p.node_id = c.parent_id
              |)
              |SELECT bool_and(forest_id = ? AND workspace_id = ? AND NOT hidden
              |                AND ((kind = 'Root' AND parent_id IS NULL) OR (kind = 'Run' AND parent_id IS NOT NULL))
              |                AND (parent_id IS NULL OR EXISTS (SELECT 1 FROM nodes p2 WHERE p2.node_id = chain.parent_id))
              |                AND EXISTS (SELECT 1 FROM conversations cv WHERE cv.conversation_id = chain.conversation_id AND NOT cv.hidden)
              |       ) AS ok
              |FROM chain""".stripMargin,
            st => { st.setString(1, nodeId.value); st.setString(2, forestId.value); st.setString(3, nws.value) })(
            _.getBoolean(1)).getOrElse(false))

  /**
   * May this actor anchor a window at `id`? (A1.F4/F5.) A NODE anchor is trusted
   * only through the node's own full-chain visibility — while a node with this id exists, the
   * node branch SHADOWS any grave (memory parity): a stale grave from an earlier removal can
   * never lend positional memory to a hidden or unauthorized node. A REMOVED anchor (node absent)
   * is trusted only while its grave still passes current authorization (grave()). Untrusted =>
   * window() degrades the request to window-start shape, which is unknown-equivalence by
   * construction — parity with MemoryStore.anchorTrusted.
   */
  private def anchorTrusted(conn: Connection, forestId: ForestId, actor: ActorId, id: NodeId): Boolean =
    nodeChainStatus(conn, forestId, actor, id) match
      case Some(trusted) => trusted
      case None => grave(conn, forestId, actor, id).isDefined

  def window(actor: ActorId, forestId: ForestId, request: WindowRequest): WindowPage =
    ReadPolicy.validateWindow(request)
    inRepeatableRead(conn => windowInSnapshot(conn, actor, forestId, request))

  override def windowWithCoverage(actor: ActorId, forestId: ForestId, request: WindowRequest,
      afterHead: Long): WindowPage =
    // ONE internal page+coverage read (readWindowWithCoverage) is shared by BOTH routes; only the
    // connection lifecycle differs. Validate BEFORE any lease (identical on both routes).
    // m2-A-livewindow-1835: the opt-in server lane route reuses the EXACT SAME read; the commit
    // lives in the SINGLE lane-use wrapper. An interrupt is translated at THIS PgStore boundary
    // (M2BlockingPool.run catches NonFatal, NOT InterruptedException).
    ReadPolicy.validateWindow(request)
    try
      windowWithCoverageOnRoute(actor, forestId, request, afterHead)
    catch
      case e: InterruptedException =>
        Thread.currentThread().interrupt() // restore the flag (idempotent if the lane already did)
        throw new java.sql.SQLException("live-window read interrupted", e)

  /** Route dispatch: standalone fresh-connection REPEATABLE READ vs the opt-in dedicated lane.
   *  Factored out so the interrupt translation above sits at ONE PgStore boundary. */
  private def windowWithCoverageOnRoute(actor: ActorId, forestId: ForestId, request: WindowRequest,
      afterHead: Long): WindowPage =
    liveWindows match
      case None =>
        // default store: UNCHANGED fresh-connection path (inRepeatableRead commits its own txn).
        inRepeatableRead(conn => readWindowWithCoverage(conn, actor, forestId, request, afterHead))
      case Some(lanes) =>
        // opt-in lane route: SAME read semantics; a FRESH transaction per call committed AFTER
        // page+coverage in THIS SINGLE wrapper (never held over waits); no validity query, no
        // stale caching, no autocommit reset.
        lanes.use { conn =>
          val page = readWindowWithCoverage(conn, actor, forestId, request, afterHead)
          conn.commit() // end the fresh transaction AFTER page+coverage -- the ONE commit site
          page
        }

  /** The ONE internal page+coverage read shared by the standalone AND lane routes: windowInSnapshot
   *  + coverageVerdict (=> coversInSnapshot) on the SAME connection / snapshot. Does NOT commit
   *  (the caller's transaction wrapper does). Preserves the EXACT SQL of the original read. */
  private def readWindowWithCoverage(conn: Connection, actor: ActorId, forestId: ForestId,
      request: WindowRequest, afterHead: Long): WindowPage =
    val page = windowInSnapshot(conn, actor, forestId, request)
    val covered = coverageVerdict(conn, forestId, afterHead, page.head)
    page.copy(coverageProof = Some(WindowCoverage(forestId, afterHead, page.head, covered)))

  /** The typed coverage verdict, factored so BOTH the standalone and the lane route of
   *  windowWithCoverage share the EXACT SAME logic (negative => false; equal => trivially true;
   *  regressed => false; otherwise the exact bounded forward count via coversInSnapshot). */
  private def coverageVerdict(conn: Connection, forestId: ForestId, afterHead: Long,
      pageHead: Long): Boolean =
    if afterHead < 0L then false
    else if afterHead == pageHead then true
    else if afterHead > pageHead then false
    else coversInSnapshot(conn, forestId, afterHead, pageHead)

  /** The window body on an EXISTING connection (head/stamp/page in ONE snapshot); ONE shared
   *  implementation behind BOTH window() and windowWithCoverage(). */
  private def windowInSnapshot(conn: Connection, actor: ActorId, forestId: ForestId,
      request: WindowRequest): WindowPage =
      val h = currentHead(conn, forestId)
      // Conservative routing stamp read in the SAME repeatable-read snapshot as head/page (same
      // conn); None = unknown => never skip. NEVER serialized to the wire.
      val stamp = routingStampInSnapshot(conn)
      // M4-I1: the SCOPED plan hash — an active view's membership is part of the plan identity
      // (empty suffix on the frozen unfiltered fast path).
      val planHash = ReadPolicy.scopedPlanHash(forestId, request)
      // M4-I1: ONE trusted clock for the whole sweep — the view-filter time predicate (inside
      // `eligibility`) and the M4-G2 enrichment below read the SAME `now`.
      val now = request.nowSeconds.getOrElse(System.currentTimeMillis() / 1000.0)
      val foldPairs = foldPaths(conn, forestId, request.folds)
      val elig = eligibility(forestId, actor, request, foldPairs, now)
      val topRoot = topRootQuery(conn, forestId, actor, request.workspaceScope, request, elig)
      val (before, after) = ReadPolicy.windowBudgets(request)
      // UNTRUSTED ANCHOR => window-start shape (A1.F4/F5; parity with the memory interpreter):
      // an anchor the reader may not see, or that exists nowhere trusted (hidden node, removed
      // hidden grave, never-was id), must not disclose a position — the page is served as if no
      // anchor were requested. The degrade is TRUST-based, not eligibility-based: legitimately
      // folded/predicate-filtered anchors keep their neighbor semantics. planHash EXCLUDES the
      // anchor (ReadPolicy), so the degrade is cache-safe.
      val effective =
        if request.anchor.exists(id => !anchorTrusted(conn, forestId, actor, id)) then request.copy(anchor = None)
        else request
      val (nodes, anchorHit, neighbor, hasMoreBefore, hasMoreAfter) =
        if effective.detail == WindowDetail.Aggregate then
          aggregateWindow(conn, forestId, actor, effective, elig, before, after)
        else regularWindow(conn, forestId, actor, effective, elig, before, after)
      val base = WindowPage(
        forestId = forestId,
        planHash = planHash,
        nodes = nodes,
        anchorHit = anchorHit,
        anchorNeighbor = neighbor,
        hasMoreBefore = hasMoreBefore,
        hasMoreAfter = hasMoreAfter,
        head = h,
        topRoot = topRoot,
        routingStamp = stamp,
      )
      // M4-G2 enrichment (tools/engine/m4-history.md §6): ONLY when the request carries a
      // view and the detail is non-Aggregate, and ALWAYS inside THIS repeatable-read
      // snapshot — so `window` and `windowWithCoverage` (which shares windowInSnapshot) fill
      // `info` from the exact same snapshot as head/stamp/page. The trusted clock is the
      // request's injected `nowSeconds` when present (test harness), else a fresh reading
      // taken HERE in the reader (never client-supplied).
      if request.view.isDefined && request.detail != WindowDetail.Aggregate then
        base.copy(nodes = enrichWindowInfosPG(conn, forestId, actor, base.nodes, now))
      else base

  /** Normal (non-aggregate) detail: two bounded keyset seeks around the anchor's structural key. */
  private def regularWindow(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      request: WindowRequest,
      elig: Elig,
      before: Int,
      after: Int,
  ): PageParts =
    request.anchor match
      case Some(anchorId) =>
        anchorRaw(conn, forestId, anchorId) match
          case Some(ar) =>
            val key = (ar.rootSortKey, ar.rootId.value, ar.path)
            val anchorElig = anchorEligibleRow(conn, elig, anchorId).isDefined
            if request.anchorOffset == 0 then
              val preRaw = keysetPage(conn, elig, key, backward = true, limit = before + 1)
              val hasMoreBefore = preRaw.length > before
              val pre = preRaw.take(before).reverse // nearest-first -> DFS order
              // Row anchor: page = before preceding + anchor + after following; lookahead = after+1.
              // Nonrow (filtered/folded) anchor: WindowEngine planRegular centres the slice at the
              // anchor's DFS slot and FILLS that slot with the first eligible FOLLOWING row
              // (hi = center+after+1). So the page carries `before` preceding rows + the slot-filler
              // + `after` more following rows, and needs ONE extra lookahead row to decide
              // hasMoreAfter honestly.
              val postLimit = if anchorElig then after + 1 else after + 2
              val postRaw = keysetPage(conn, elig, key, backward = false, limit = postLimit)
              val hasMoreAfter =
                if anchorElig then postRaw.length > after else postRaw.length > after + 1
              val post = if anchorElig then postRaw.take(after) else postRaw.take(after + 1)
              val rows = pre ++ (if anchorElig then List(ar) else Nil) ++ post
              val neighbor =
                if anchorElig then None
                // Slot-adjacent from the RAW indexed lookahead (preRaw is nearest-first, postRaw
                // forward), NOT the take(before/after)-clipped slice: at before=0/after=0 the
                // clipped lists are empty and would wrongly yield None. WindowEngine planRegular
                // uses rowAt(rank-1)/rowAt(rank) (preceding preferred), which the raw lookahead
                // mirrors exactly (preRaw.head = rowAt(rank-1), postRaw.head = rowAt(rank)).
                else preRaw.headOption.orElse(postRaw.headOption).map(_.nodeId)
              assemble(rows, anchorElig, neighbor, hasMoreBefore, hasMoreAfter)
            else offsetRegular(conn, forestId, request, elig, Some(key), anchorElig, before, after)
          case None =>
            // Removed anchor: grave position (only while the grave still passes current
            // authorization); never-seen/untrusted anchor: deterministic window start.
            graveKey(conn, forestId, actor, anchorId) match
              case Some(vkey) =>
                if request.anchorOffset != 0 then
                  // Grave at a NONZERO offset: exact rank window around the grave's virtual slot.
                  // offsetRegular counts the eligible rank of the virtual key, then slices around
                  // rank+offset; its nonrow neighbor is slot-adjacent preceding-first (WindowEngine
                  // planRegular parity). The zero-offset keyset path cannot express the offset.
                  offsetRegular(conn, forestId, request, elig, Some(vkey), anchorElig = false, before, after)
                else
                  val preRaw = keysetPage(conn, elig, vkey, backward = true, limit = before + 1)
                  val hasMoreBefore = preRaw.length > before
                  val pre = preRaw.take(before).reverse
                  // Grave (nonrow) anchor: WindowEngine planRegular fills the grave's DFS slot with
                  // the first eligible FOLLOWING row (hi = center+after+1), so the page carries
                  // `before` preceding + slot-filler + `after` following rows; +1 lookahead row.
                  val postRaw = keysetPage(conn, elig, vkey, backward = false, limit = after + 2)
                  val hasMoreAfter = postRaw.length > after + 1
                  // Slot-adjacent neighbor from the RAW lookahead (see the anchor branch above).
                  val neighbor = preRaw.headOption.orElse(postRaw.headOption).map(_.nodeId)
                  assemble(pre ++ postRaw.take(after + 1), anchorHit = false, neighbor, hasMoreBefore, hasMoreAfter)
              case None => startWindow(conn, forestId, request, elig, before, after)
      case None => startWindow(conn, forestId, request, elig, before, after)

  /** Anchor absent: the window starts at the first eligible row (WindowEngine rank-0 parity). */
  private def startWindow(
      conn: Connection,
      forestId: ForestId,
      request: WindowRequest,
      elig: Elig,
      before: Int,
      after: Int,
  ): PageParts =
    if request.anchorOffset == 0 then
      val postRaw = startPage(conn, elig, limit = after + 2)
      val hasMoreAfter = postRaw.length > after + 1
      val rows = postRaw.take(after + 1)
      assemble(rows, anchorHit = false, neighbor = None, hasMoreBefore = false, hasMoreAfter = hasMoreAfter)
    else
      // rank 0 + offset: materialize the rank window [offset-before, offset+after+1).
      val total = countEligible(conn, elig, None)
      val center = request.anchorOffset.toLong
      val lo = math.max(0L, center - before.toLong)
      val hi = math.min(total, center + after.toLong + 1L)
      val k = math.min(65536, math.abs(request.anchorOffset).toLong + before + after + 16).toInt
      val postRaw = startPage(conn, elig, limit = k)
      val rows = postRaw.drop(lo.toInt).take((hi - lo).toInt.max(0))
      assemble(rows, anchorHit = false, neighbor = None, hasMoreBefore = lo > 0, hasMoreAfter = hi < total)

  /**
   * offset != 0 fallback: the exact rank window needs the eligible-row rank of the anchor
   * (one index-assisted count), then a bounded materialization around it. Production windows
   * use offset = 0 (pure keyset). A rank window beyond the materialization cap truncates with
   * honest hasMore flags — documented in m2-reads.md.
   */
  private def offsetRegular(
      conn: Connection,
      forestId: ForestId,
      request: WindowRequest,
      elig: Elig,
      anchorKey: Option[(Long, String, String)],
      anchorElig: Boolean,
      before: Int,
      after: Int,
  ): PageParts =
    val rankBefore = anchorKey.map(k => countEligible(conn, elig, Some(k))).getOrElse(0L)
    val total = countEligible(conn, elig, None)
    val center = rankBefore + request.anchorOffset.toLong
    val lo = math.max(0L, center - before.toLong)
    val hi = math.min(total, center + after.toLong + 1L)
    val k = math.min(65536, math.abs(request.anchorOffset).toLong + before + after + 16).toInt
    val preRaw = anchorKey.map(key => keysetPage(conn, elig, key, backward = true, limit = k)).getOrElse(Nil)
    val postRaw = anchorKey
      .map(key => keysetPage(conn, elig, key, backward = false, limit = k))
      .getOrElse(startPage(conn, elig, limit = k))
    // Global eligible-row indices: pre[i] (nearest-first) = rankBefore-1-i; anchor = rankBefore;
    // post[i] = rankBefore + (anchorElig ? 1 : 0) + i.
    val base = rankBefore + (if anchorElig then 1 else 0)
    val indexed = List.newBuilder[(Long, FlatRow)]
    preRaw.zipWithIndex.foreach { case (r, i) => indexed += ((rankBefore - 1 - i.toLong, r)) }
    if anchorElig then
      // The anchor row itself sits at index rankBefore; refetch it for the row payload.
      anchorRaw(conn, forestId, request.anchor.get).foreach(r => indexed += ((rankBefore, r)))
    postRaw.zipWithIndex.foreach { case (r, i) => indexed += ((base + i.toLong, r)) }
    val all = indexed.result().sortBy(_._1)
    val rows = all.collect { case (idx, r) if idx >= lo && idx < hi => r }
    val anchorHit = anchorElig && rankBefore >= lo && rankBefore < hi
    // Neighbor (WindowEngine parity): eligible-but-outside -> nearest slice edge;
    // not a row -> slot-adjacent (preceding first).
    val neighbor: Option[NodeId] =
      if anchorHit || request.anchor.isEmpty then None
      else if anchorElig then
        if rankBefore < lo then all.find(_._1 == lo - 1).map(_._2.nodeId)
        else all.find(_._1 == hi).map(_._2.nodeId).orElse(all.find(_._1 == hi - 1).map(_._2.nodeId))
      else all.find(_._1 == rankBefore - 1).map(_._2.nodeId).orElse(all.find(_._1 == rankBefore).map(_._2.nodeId))
    assemble(rows, anchorHit, neighbor, hasMoreBefore = lo > 0, hasMoreAfter = hi < total)

  /** Aggregate (far-zoom) detail: ROOTS ONLY with real authorized aggregates, no child rows. */
  private def aggregateWindow(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      request: WindowRequest,
      elig: Elig,
      before: Int,
      after: Int,
  ): PageParts =
    request.anchor match
      case Some(anchorId) =>
        val anchorRootKey: Option[(Long, String)] =
          anchorRaw(conn, forestId, anchorId).map(r => (r.rootSortKey, r.rootId.value))
            .orElse(graveRootKey(conn, forestId, actor, anchorId))
        anchorRootKey match
          case Some(rk) =>
            if request.anchorOffset == 0 then
              // The anchor's root row (eligible or not) — the window center when eligible.
              val anchorRootRow = anchorRaw(conn, forestId, anchorId)
                .flatMap(r => rootEligibleRow(conn, elig, r.rootId))
              val anchorRootElig = anchorRootRow.isDefined
              val preRaw = rootKeysetPage(conn, elig, rk, backward = true, limit = before + 1)
              val hasMoreBefore = preRaw.length > before
              val pre = preRaw.take(before).reverse
              // Eligible root anchor: page = before + anchor root + after following. Nonrow (grave/
              // hidden/filtered) root anchor: WindowEngine planAggregate fills the anchor's slot with
              // the first eligible FOLLOWING root (hi = center+after+1); +1 lookahead row for the
              // honest hasMoreAfter.
              val postLimit = if anchorRootElig then after + 1 else after + 2
              val postRaw = rootKeysetPage(conn, elig, rk, backward = false, limit = postLimit)
              val hasMoreAfter =
                if anchorRootElig then postRaw.length > after else postRaw.length > after + 1
              val post = if anchorRootElig then postRaw.take(after) else postRaw.take(after + 1)
              val rows = pre ++ anchorRootRow.toList ++ post
              val neighbor =
                if anchorRootElig then None
                // Slot-adjacent from the RAW root lookahead, not the clipped slice (0/0 fix;
                // WindowEngine planAggregate uses eligibleRoots(rank-1)/eligibleRoots(rank)).
                else preRaw.headOption.orElse(postRaw.headOption).map(_.nodeId)
              assemble(rows, anchorRootElig, neighbor, hasMoreBefore, hasMoreAfter)
            else offsetAggregate(conn, forestId, request, elig, rk, before, after)
          case None => startAggregate(conn, forestId, request, elig, before, after)
      case None => startAggregate(conn, forestId, request, elig, before, after)

  private def rootEligibleRow(conn: Connection, elig: Elig, rootId: NodeId): Option[FlatRow] =
    queryOption(conn,
      s"SELECT $flatCols $flatFrom WHERE ${elig.sql} AND n.kind = 'Root' AND n.root_id = ?",
      ps => bindAll(ps, elig.binds ++ List(rootId.value)))(flatRow)

  private def startAggregate(
      conn: Connection,
      forestId: ForestId,
      request: WindowRequest,
      elig: Elig,
      before: Int,
      after: Int,
  ): PageParts =
    if request.anchorOffset == 0 then
      val postRaw = rootStartPage(conn, elig, limit = after + 2)
      val hasMoreAfter = postRaw.length > after + 1
      val rows = postRaw.take(after + 1)
      assemble(rows, anchorHit = false, neighbor = None, hasMoreBefore = false, hasMoreAfter = hasMoreAfter)
    else
      val total = countEligibleRoots(conn, elig)
      val center = request.anchorOffset.toLong
      val lo = math.max(0L, center - before.toLong)
      val hi = math.min(total, center + after.toLong + 1L)
      val k = math.min(65536, math.abs(request.anchorOffset).toLong + before + after + 16).toInt
      val postRaw = rootStartPage(conn, elig, limit = k)
      val rows = postRaw.drop(lo.toInt).take((hi - lo).toInt.max(0))
      assemble(rows, anchorHit = false, neighbor = None, hasMoreBefore = lo > 0, hasMoreAfter = hi < total)

  private def rootStartPage(conn: Connection, elig: Elig, limit: Int): List[FlatRow] =
    val sql =
      s"SELECT $flatCols $flatFrom WHERE ${elig.sql} AND n.kind = 'Root' ORDER BY n.root_sort_key, n.root_id ASC LIMIT ?"
    queryList(conn, sql, ps => bindAll(ps, elig.binds ++ List(limit)))(flatRow)

  private def countEligibleRoots(conn: Connection, elig: Elig): Long =
    val sql = s"SELECT count(*) $flatFrom WHERE ${elig.sql} AND n.kind = 'Root'"
    queryOption(conn, sql, ps => bindAll(ps, elig.binds))(_.getLong(1)).getOrElse(0L)

  private def offsetAggregate(
      conn: Connection,
      forestId: ForestId,
      request: WindowRequest,
      elig: Elig,
      anchorRootKey: (Long, String),
      before: Int,
      after: Int,
  ): PageParts =
    // Root-space rank window (roots are few; the count is an index-assisted range count).
    val rankBefore = countRootsBefore(conn, elig, anchorRootKey)
    val total = countEligibleRoots(conn, elig)
    val center = rankBefore + request.anchorOffset.toLong
    val lo = math.max(0L, center - before.toLong)
    val hi = math.min(total, center + after.toLong + 1L)
    val k = math.min(65536, math.abs(request.anchorOffset).toLong + before + after + 16).toInt
    val preRaw = rootKeysetPage(conn, elig, anchorRootKey, backward = true, limit = k)
    val postRaw = rootKeysetPage(conn, elig, anchorRootKey, backward = false, limit = k)
    val indexed = List.newBuilder[(Long, FlatRow)]
    preRaw.zipWithIndex.foreach { case (r, i) => indexed += ((rankBefore - 1 - i.toLong, r)) }
    // The anchor root itself sits at index rankBefore when eligible (pre/post are strict).
    val anchorRootRow = anchorRaw(conn, forestId, request.anchor.get)
      .flatMap(r => rootEligibleRow(conn, elig, r.rootId))
    anchorRootRow.foreach(r => indexed += ((rankBefore, r)))
    postRaw.zipWithIndex.foreach { case (r, i) => indexed += ((rankBefore + (if anchorRootRow.isDefined then 1 else 0) + i.toLong, r)) }
    val all = indexed.result().sortBy(_._1)
    val rows = all.collect { case (idx, r) if idx >= lo && idx < hi => r }
    val anchorHit = anchorRootRow.isDefined && rankBefore >= lo && rankBefore < hi
    // WindowEngine planAggregate parity: an eligible-but-outside anchor root uses the nearest
    // slice edge; a MISSING/INELIGIBLE anchor root (removed grave, or hidden/unauthorized) is a
    // nonrow and must use the SLOT-ADJACENT preceding preference (rank-1, then rank), NOT a slice
    // edge. anchorRootRow.isDefined is exactly the "anchor root is an eligible row" test.
    val anchorRootElig = anchorRootRow.isDefined
    val neighbor: Option[NodeId] =
      if anchorHit then None
      else if anchorRootElig then
        if rankBefore < lo then all.find(_._1 == lo - 1).map(_._2.nodeId)
        else all.find(_._1 == hi).map(_._2.nodeId).orElse(all.find(_._1 == hi - 1).map(_._2.nodeId))
      else all.find(_._1 == rankBefore - 1).map(_._2.nodeId).orElse(all.find(_._1 == rankBefore).map(_._2.nodeId))
    assemble(rows, anchorHit, neighbor, hasMoreBefore = lo > 0, hasMoreAfter = hi < total)

  private def countRootsBefore(conn: Connection, elig: Elig, key: (Long, String)): Long =
    val (rk, rid) = key
    val sql =
      s"SELECT count(*) $flatFrom WHERE ${elig.sql} AND n.kind = 'Root' AND ${rootKeyCmp("<")}"
    queryOption(conn, sql, ps => bindAll(ps, elig.binds ++ List(rk, rid)))(_.getLong(1)).getOrElse(0L)

  /** Journal coverage verification: every committed head in (afterHead, throughHead] present. */
  def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean =
    inRead(conn => coversInSnapshot(conn, forestId, afterHead, throughHead))

  /** The covers count on an EXISTING connection (ONE shared implementation): the public covers()
   *  semantics are unchanged, and windowWithCoverage() runs this INSIDE the window's own
   *  repeatable-read transaction (same snapshot, no separate connection, no cache). */
  private def coversInSnapshot(conn: Connection, forestId: ForestId, afterHead: Long,
      throughHead: Long): Boolean =
    if throughHead <= afterHead then true // empty range
    else
      val h = currentHead(conn, forestId)
      if throughHead > h then false // beyond the committed head: never covered
      else
        // Commit positions are unique per forest (idx_journal_commit_head), so an exact count
        // proves no pruned row, no missing commit and no gap. NULL (pre-V3) never covers.
        queryOption(conn,
          "SELECT count(*) FROM journal WHERE forest_id = ? AND commit_head > ? AND commit_head <= ?",
          st => { st.setString(1, forestId.value); st.setLong(2, afterHead); st.setLong(3, throughHead) })
          (_.getLong(1)).getOrElse(0L) == (throughHead - afterHead)

  override def journalRange(forestId: ForestId, afterHead: Long, throughHead: Long)
      : Option[List[JournalEntry]] =
    // Cheap, bounded, HEAD-INDEXED exact-contiguity proof (m2-reads.md A2). Bounds fail CLOSED
    // (None = unknown => callers re-read). Heads are non-negative by construction; a negative
    // afterHead is a caller error => unknown, never a proof.
    if afterHead < 0L then None
    else if throughHead < afterHead then None // inverted: unknown
    else if throughHead == afterHead then Some(Nil) // the ONLY empty case
    else if throughHead - afterHead > JournalRangeProof.MaxRange.toLong then None // oversize
    else
      // ONE statement = ONE consistent snapshot (atomic by construction): the head_ok CTE
      // REQUIREs throughHead <= the committed forest head IN THE SAME SNAPSHOT (a stray row
      // ahead of the committed head can never cover — head_ok empty => no rows => the validator
      // yields None). The unique (forest_id, commit_head) index makes the range read a bounded
      // index scan; NULL commit_head (legacy, pre-V3) rows can never satisfy `commit_head > ?`.
      // The core validator is the single source of truth for exactness (one row per head,
      // ordered, forest-scoped) and runs INSIDE the connection (single snapshot).
      inRead { conn =>
        val rows = queryList(conn,
          "WITH head_ok AS (SELECT 1 FROM forests WHERE forest_id = ? AND head >= ?) " +
            "SELECT j.seq, j.forest_id, j.conversation_id, j.op, j.rev_before, j.rev_after, j.owner_after, j.commit_head " +
            "FROM journal j, head_ok " +
            "WHERE j.forest_id = ? AND j.commit_head > ? AND j.commit_head <= ? " +
            "ORDER BY j.commit_head ASC",
          st =>
            { st.setString(1, forestId.value); st.setLong(2, throughHead)
              st.setString(3, forestId.value); st.setLong(4, afterHead); st.setLong(5, throughHead) }) { rs =>
            JournalEntry(
              seq = rs.getLong("seq"), forestId = ForestId(rs.getString("forest_id")),
              conversationId = ConversationId(rs.getString("conversation_id")), op = rs.getString("op"),
              revBefore = rs.getLong("rev_before"), revAfter = rs.getLong("rev_after"),
              ownerAfter = Option(rs.getString("owner_after")).map(ActorId.apply),
              commitHead = rs.getLong("commit_head"),
            )
          }
        JournalRangeProof.prove(rows, forestId, afterHead, throughHead)
      }

  def resolve(actor: ActorId, forestId: ForestId, nodeId: NodeId): ResolveResult =
    inRepeatableRead { conn =>
      // A1.F1/F2/F3/F6: the FULL chain must be visible to this actor NOW — a missing or
      // unreadable parent is never treated as the root (broken chains fail closed). One batched
      // recursive CTE (bounded depth, PK joins — no per-row roundtrips, no forest-wide scan)
      // plus the ROOT conversation read LIVE with its workspace grant re-checked.
      if !nodeVisibleChain(conn, forestId, actor, nodeId) then ResolveResult.Unavailable
      else if m9Live then
        // [M9] A NESTED Canvas conversation resolves to its OWN conversation — own id, own
        // owner/claim revision, own status: NEVER the root ancestor's (no parent inheritance).
        // The node's OWN conversation workspace grant is re-checked against CURRENT membership
        // (A1.F3 parity). A nested-shaped node whose conversation row is missing fails closed
        // (Unavailable) — it never degrades into the root walk.
        queryOption(conn,
          s"""SELECT cv.conversation_id, cv.status, cv.owner_id, cv.claim_rev, cv.workspace_id
             |FROM nodes n
             |LEFT JOIN conversations cv ON cv.conversation_id = n.conversation_id
             |WHERE n.forest_id = ? AND n.node_id = ? AND ${nestedConvSql("n")}""".stripMargin,
          st => { st.setString(1, forestId.value); st.setString(2, nodeId.value) }) { rs =>
          (Option(rs.getString("conversation_id")), rs.getString("status"),
            rs.getString("owner_id"), rs.getLong("claim_rev"), rs.getString("workspace_id"))
        } match
          case Some((None, _, _, _, _)) => ResolveResult.Unavailable
          case Some((Some(convId), status, owner, rev, convWs)) =>
            if canReadWorkspace(conn, forestId, actor, WorkspaceId(convWs)) then
              ResolveResult.Resolved(ConversationId(convId), rev, ownershipOf(owner), statusOf(status))
            else ResolveResult.Unavailable
          case None => rootWalkResolve(conn, forestId, actor, nodeId)
      else rootWalkResolve(conn, forestId, actor, nodeId)
    }

  /** The root resolution: walk the chain to the PARENTLESS root and resolve the ROOT
   *  conversation (workspace grant re-checked). Extracted verbatim from [[resolve]] so the M9
   *  nested branch can fall through to it; non-M9 stores take this path unconditionally. */
  private def rootWalkResolve(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      nodeId: NodeId,
  ): ResolveResult =
    queryOption(conn,
      """WITH RECURSIVE chain AS (
        |  SELECT node_id, parent_id FROM nodes WHERE node_id = ?
        |  UNION ALL
        |  SELECT p.node_id, p.parent_id FROM nodes p JOIN chain c ON p.node_id = c.parent_id
        |)
        |SELECT cv.conversation_id, cv.status, cv.owner_id, cv.claim_rev, cv.workspace_id
        |FROM chain c
        |JOIN nodes n ON n.node_id = c.node_id
        |JOIN conversations cv ON cv.conversation_id = n.conversation_id
        |WHERE c.parent_id IS NULL
        |LIMIT 1""".stripMargin,
      st => st.setString(1, nodeId.value)) { rs =>
      (ConversationId(rs.getString("conversation_id")), statusOf(rs.getString("status")),
        ownershipOf(rs.getString("owner_id")), rs.getLong("claim_rev"),
        WorkspaceId(rs.getString("workspace_id")))
    } match
      case Some((convId, status, owner, rev, convWs)) =>
        // The root conversation's workspace grant is re-checked against CURRENT membership
        // (A1.F3: a grant revoked after the chain was built must refuse).
        if canReadWorkspace(conn, forestId, actor, convWs) then
          ResolveResult.Resolved(convId, rev, owner, status)
        else ResolveResult.Unavailable
      case None => ResolveResult.Unavailable

  def readHistory(
      actor: ActorId,
      forestId: ForestId,
      nodeId: NodeId,
      cursor: Option[HistoryCursor],
      limit: Int,
  ): HistoryPage =
    val bounded = ReadPolicy.validateLimit(limit, ReadPolicy.MaxPageLimit)
    inRepeatableRead { conn =>
      val h = currentHead(conn, forestId)
      val scope = ReadPolicy.historyScope(forestId, nodeId, bounded)
      // NEWEST-FIRST keyset paging by (source_time, seq) DESC (M0/wire contract).
      val (cursorSourceTime, cursorSeq) = cursor match
        case Some(c) => ReadPolicy.decodeHistoryCursor(c, scope)
        case None    => (Long.MaxValue, Long.MaxValue)
      // Authorize independently of any visible window: the FULL chain must be visible to this
      // actor NOW (A1.F2/F6/F7: the node's OWN conversation and every ancestor conversation live,
      // grants, workspace continuity, sound kind/parent shape — broken chains fail closed) plus
      // the ROOT conversation's workspace grant re-checked live. One CTE + one grant check.
      val nodeConv = loadNodeRow(conn, actor, forestId, nodeId).map(_.conversationId)
      val readable =
        nodeConv.isDefined &&
        nodeVisibleChain(conn, forestId, actor, nodeId) &&
        rootConversationReadable(conn, forestId, actor, nodeId)
      // M4 history visibility (m4-management.md §2.3; legacy `hidden_history`): the history of
      // a node whose OWNING conversation is managed-archived (or deleted) is HIDDEN for everyone
      // — the owner's scoped exceptions (My claims / explicit Release / manage) never re-open
      // the event history.
      val managedLive =
        nodeConv.exists(cid => managedStateOfPG(conn, cid) == ManageState.Live)
      if !readable || !managedLive then HistoryPage(Nil, None, hasMore = false, head = h)
      else
        val conversationId = nodeConv.get
        val keyset =
          if cursor.isDefined then " AND (source_time < ? OR (source_time = ? AND seq < ?))" else ""
        val events = queryList(conn,
          s"""SELECT seq, source_time, kind, data FROM node_events
             |WHERE node_id = ?$keyset
             |ORDER BY source_time DESC, seq DESC LIMIT ?""".stripMargin,
          st => {
            st.setString(1, nodeId.value)
            if cursor.isDefined then
              // (source_time < ? OR (source_time = ? AND seq < ?)): the keyset carries BOTH values.
              st.setLong(2, cursorSourceTime)
              st.setLong(3, cursorSourceTime)
              st.setLong(4, cursorSeq)
              st.setInt(5, bounded + 1)
            else st.setInt(2, bounded + 1)
          }) { rs =>
          HistoryEvent(
            seq = rs.getLong("seq"),
            conversationId = conversationId,
            sourceTime = rs.getLong("source_time"),
            kind = rs.getString("kind"),
            data = rs.getString("data"),
          )
        }
        val hasMore = events.length > bounded
        val page = events.take(bounded)
        HistoryPage(
          events = page,
          nextCursor =
            if hasMore && page.nonEmpty then
              Some(ReadPolicy.encodeHistoryCursor(scope, page.last.sourceTime, page.last.seq))
            else None,
          hasMore = hasMore,
          head = h,
        )
    }

  /** One recursive CTE: the root conversation must be unhidden and grant-readable.
   *  Only called after nodeVisibleChain succeeded, so the up-walk reaches the TRUE root
   *  (a broken chain never gets here — readHistory fails closed before this check). */
  private def rootConversationReadable(conn: Connection, forestId: ForestId, actor: ActorId, nodeId: NodeId): Boolean =
    queryOption(conn,
      """WITH RECURSIVE up AS (
        |  SELECT node_id, parent_id FROM nodes WHERE node_id = ?
        |  UNION ALL
        |  SELECT n.node_id, n.parent_id FROM nodes n JOIN up u ON n.node_id = u.parent_id
        |)
        |SELECT 1 FROM nodes n
        |JOIN conversations c ON c.conversation_id = n.conversation_id
        |WHERE n.node_id = (SELECT node_id FROM up WHERE parent_id IS NULL LIMIT 1)
        |  AND NOT c.hidden
        |  AND EXISTS (SELECT 1 FROM membership_grants mg
        |              WHERE mg.forest_id = ? AND mg.actor_id = ?
        |                AND mg.workspace_id = c.workspace_id AND mg.permission = 'Read')""".stripMargin,
      st => {
        st.setString(1, nodeId.value)
        st.setString(2, forestId.value)
        st.setString(3, actor.value)
      })(_.getInt(1)).isDefined

  // ---- M4-G2 rich history + window RunInfo enrichment (tools/engine/m4-history.md §6) ----

  /** Bind a bounded text array parameter (the established `createArrayOf` pattern). */
  private def setTextArray(
      conn: Connection,
      st: PreparedStatement,
      idx: Int,
      values: List[String],
  ): Unit =
    st.setArray(idx, conn.createArrayOf("text", values.toArray.asInstanceOf[Array[Object]]))

  /** QUIET payload decode for READ paths only (a corrupt stored payload drops THAT row;
   *  the throwing decode stays exclusive to the reducer/materialization paths). */
  private def decodeIngestEventQuietPG(text: String): Option[IngestEvent] =
    ProducerJson.decodeEvent(text).toOption

  /**
   * M4-G2/G3 + M6 REAL-1: fill each visible page row's trailing `info` with the bounded
   * public [[RunInfo]] AND `displayTitle` with the resolved public title
   * ([[darkforest.core.WindowTitle]]), set-based and bounded by the PAGE (never the forest):
   *  1. ONE indexed read of the staged records for the page ids (a seed id with no ingest
   *     row is simply ABSENT — the fast path skips every per-row V8 lookup for non-ingest
   *     ids; PK on `ingest_nodes (forest_id, node_id)`);
   *  2. M4-G3 ONE bounded SET-BASED narrow SQL aggregate for the wait clock of the ACTIVE
   *     page nodes — the per-call deadline/completion fold happens IN SQL over
   *     `jsonb`-extracted closed fields (NO payload materialization in the JVM, no raw
   *     strings for timings), scoped per node by a bounded VALUES list of turn starts;
   *  3. M4-G3 ONE bounded NARROW query for the canvas run-interval totals: only
   *     `(node_id, source_time, state-wire)` triples of the proper event kinds
   *     (`create`/`turn`/`outcome`), hard-capped at [[RunInfo.MaxRunIntervalEvents]] + 1 —
   *     over cap fails closed to `None` for the canvas rows, never a partial total;
   *  4. ONE conversation read for the ACTUAL authorized registered workspace of EVERY row
   *     (M4-G3: `conversations.workspace_id` — the raw producer workspace metadata is NEVER
   *     projected);
   *  5. M6 REAL-1: ONE bounded SET-BASED visibility read for the NEAREST OWNING CANVAS of
   *     every page row — even when the canvas lies OUTSIDE the page. The authorized canonical
   *     canvas root id is `NodeId(n.conversationId.value)` on the producer path (a canvas
   *     root's conversation id IS its own node id). The candidate set is page-bounded (the
   *     distinct conversation ids of the page) — never per-row (no N+1), never an all-forest
   *     scan. The query verifies the candidate is an ACTUAL visible root BEFORE its ingest
   *     record may contribute a title: same forest, `Root` kind, the producer-path
   *     relationship (`conversation_id = node_id`), node AND conversation not hidden (LIVE
   *     flags), and the actor's CURRENT Read grant on the root's workspace (the established
   *     `readGrantExistsSql` fragment). A hidden, foreign, ungranted or non-root candidate
   *     yields NO record — its assignment text can never leak through a descendant's title.
   * No full-history or all-forest materialization anywhere.
   */
  private def enrichWindowInfosPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      pageNodes: List[WindowNode],
      nowSeconds: Double,
  ): List[WindowNode] =
    if pageNodes.isEmpty then Nil
    else
      // M6 REAL-1: the nearest owning canvas candidates (page-bounded, distinct) + their
      // ACTUAL visibility verification (ONE indexed ANY()-array read — see item 5 above).
      val canvasCandidates = pageNodes.map(n => NodeId(n.conversationId.value)).distinct
      val visibleCanvasIds: Set[NodeId] =
        queryList(conn,
          s"""SELECT n.node_id
              |FROM nodes n
              |JOIN conversations c ON c.conversation_id = n.conversation_id
              | AND c.forest_id = n.forest_id
              |WHERE n.forest_id = ? AND n.node_id = ANY(?::text[])
              |  AND n.kind = 'Root'
              |  AND n.conversation_id = n.node_id
              |  AND NOT n.hidden AND NOT c.hidden
              |  AND ${readGrantExistsSql("n")}""".stripMargin,
          st => {
            st.setString(1, forestId.value)
            setTextArray(conn, st, 2, canvasCandidates.map(_.value))
            st.setString(3, actor.value)
          })(rs => NodeId(rs.getString(1))).toSet

      // The staged-record read covers the page ids PLUS the VISIBLE canvas root ids (one
      // query; the extra keys are inert for every page-keyed fold below and feed only the
      // title resolution of rows whose canvas passed the visibility check above).
      val ids = (pageNodes.map(_.id) ++ canvasCandidates.filter(visibleCanvasIds.contains)).distinct
      val records: Map[NodeId, NodeRecord] =
        queryList(conn,
          "SELECT node_id, record FROM ingest_nodes WHERE forest_id = ? AND node_id = ANY(?::text[])",
          st => { st.setString(1, forestId.value); setTextArray(conn, st, 2, ids.map(_.value)) })(
          rs => (NodeId(rs.getString(1)), ProducerJson.decodeNode(rs.getString(2)).toOption))
          .collect { case (n, Some(rec)) => n -> rec }.toMap

      def turnFromOf(rec: NodeRecord): Double =
        rec.fields.get(FieldKey.TurnMarker).map(_.t).getOrElse(rec.born)

      val isCanvas = (n: NodeId) => n.value.startsWith(IngestProjection.CanvasPrefix)

      // M4-G3: the ACTUAL authorized REGISTERED workspace for EVERY page row (owning
      // conversation row — never the raw producer workspace metadata path).
      val convWs: Map[ConversationId, String] =
        queryList(conn,
          "SELECT conversation_id, workspace_id FROM conversations WHERE conversation_id = ANY(?::text[])",
          st => setTextArray(conn, st, 1, pageNodes.map(_.conversationId).map(_.value).distinct))( 
          rs => (ConversationId(rs.getString(1)), rs.getString(2))).toMap
      def registeredWorkspaceOf(n: WindowNode): String =
        convWs.get(n.conversationId).getOrElse(RunInfo.DefaultWorkspace)

      // M4-G3/M6 REAL-1: the accurate no-ingest row — derived from the row's OWN M2 facts,
      // never a blanket "idle": Failed roots are `failed` (+ confirmed error), Settled roots
      // are `finished`; a Growing root's lifecycle is AMBIGUOUS upstream (the M2 status is a
      // mirror, never an outcome label) and a record-less Run carries no lifecycle of its own
      // — both are the closed "unknown" label ([[darkforest.core.ViewFilter.labelsOf]]
      // recordless parity), never a fabricated "idle".
      def noIngestInfo(n: WindowNode): RunInfo =
        val state =
          if n.kind == NodeKind.Root then n.status match
            case ConversationStatus.Failed  => RunInfo.StateFailed
            case ConversationStatus.Settled => "finished"
            case _                          => "unknown"
          else "unknown"
        val badge =
          if state == RunInfo.StateFailed then RunInfo.BadgeConfirmedError else RunInfo.BadgeNone
        RunInfo(registeredWorkspaceOf(n), state, None, badge,
          None, None, None, None, None, None)

      // Provisional rows (no facts yet) decide WHO needs the wait/canvas aggregates.
      val provisional: Map[NodeId, RunInfo] =
        pageNodes.flatMap(n => records.get(n.id).map(rec =>
          n.id -> RunInfo.build(rec, RunInfo.RunClockFacts(nowSeconds, None, None),
            registeredWorkspaceOf(n)))).toMap

      val waitNodes = pageNodes.map(_.id).filter(id =>
        provisional.get(id).exists(i =>
          i.state == RunInfo.StateRunning || i.state == RunInfo.StateWaiting))

      // M4-G3: the wait clock as ONE bounded set-based narrow aggregate. Per call: the MAX
      // start deadline (`t + timeout_ms/1000`) and the MAX completion `t`; the call clock is
      // their GREATEST (RunInfo.waitClock parity, NULL-safe via the -1.0 sentinels); the node
      // clock is the MAX over calls. Per-node turn scoping rides a bounded VALUES list.
      val waitClocks: Map[NodeId, Double] =
        if waitNodes.isEmpty then Map.empty
        else
          val bounds = waitNodes.map(id => (id.value, turnFromOf(records(id))))
          val valueRows = bounds.indices.map(_ => "((?)::text, (?)::double precision)")
            .mkString(", ")
          queryList(conn,
            s"""WITH bounds(node_id, turn_from) AS (VALUES $valueRows)
               |SELECT pc.node_id, MAX(GREATEST(COALESCE(pc.ended, -1.0), COALESCE(pc.start_deadline, -1.0)))
               |  FROM (
               |    SELECT e.node_id,
               |           MAX(CASE WHEN (e.payload::jsonb #>> '{data,start}')::boolean
               |                    THEN e.source_time
               |                         + COALESCE((e.payload::jsonb #>> '{data,timeout_ms}')::double precision, 0.0) / 1000.0
               |                    ELSE NULL END) AS start_deadline,
               |           MAX(CASE WHEN (e.payload::jsonb #>> '{data,start}')::boolean
               |                    THEN NULL ELSE e.source_time END) AS ended
               |    FROM ingest_events e JOIN bounds b
               |      ON b.node_id = e.node_id AND e.source_time >= b.turn_from
               |    WHERE e.forest_id = ? AND e.kind = 'wait timing'
               |    GROUP BY e.node_id, e.payload::jsonb #>> '{data,call}'
               |  ) pc
               | GROUP BY pc.node_id""".stripMargin,
            st => {
              // Placeholder order: one (node id, turn start) pair per bounds row, then the
              // forest id of the WHERE clause.
              var p = 1
              bounds.foreach { (nodeId, turnFrom) =>
                st.setString(p, nodeId)
                st.setDouble(p + 1, turnFrom)
                p += 2
              }
              st.setString(p, forestId.value)
            })(rs => (NodeId(rs.getString(1)), rs.getDouble(2)))
            .filter(_._2 > 0.0)
            .toMap

      // M4-G3: canvas run-interval totals over bounded NARROW triples (no payload text).
      val canvasPageNodes = pageNodes.map(_.id).filter(isCanvas).filter(records.contains)
      val runTotals: Map[NodeId, Option[Double]] =
        if canvasPageNodes.isEmpty then Map.empty
        else
          val rows = queryList(conn,
            """SELECT node_id, source_time, event_id, payload::jsonb #>> '{data,state}' AS state
              | FROM ingest_events
              | WHERE forest_id = ? AND node_id = ANY(?::text[])
              |   AND kind IN ('create','turn','outcome')
              |   AND payload::jsonb #>> '{data,state}' IS NOT NULL
              | ORDER BY node_id, source_time, event_id
              | LIMIT ?""".stripMargin,
            st => {
              st.setString(1, forestId.value)
              setTextArray(conn, st, 2, canvasPageNodes.map(_.value))
              st.setInt(3, RunInfo.MaxRunIntervalEvents + 1)
            })(rs => (NodeId(rs.getString(1)), rs.getDouble(2), rs.getString(3),
              Option(rs.getString(4))))
          if rows.length > RunInfo.MaxRunIntervalEvents then
            // Over cap: fail closed for EVERY canvas row (never a partial total).
            canvasPageNodes.map(_ -> None).toMap
          else
            rows.groupBy(_._1).map { (node, triples) =>
              node -> RunInfo.runIntervalTotalOf(
                triples.map { (n, t, id, state) => (t, id, state) }, nowSeconds)
            }.toMap

      pageNodes.map { n =>
        val ws = registeredWorkspaceOf(n)
        val own = records.get(n.id)
        val info = own match
          case Some(rec) =>
            val prov = provisional(n.id)
            val waitUntil =
              if prov.state == RunInfo.StateRunning || prov.state == RunInfo.StateWaiting then
                waitClocks.get(n.id)
              else None
            val runSeconds =
              if isCanvas(n.id) then runTotals.get(n.id).flatten else None
            RunInfo.build(rec, RunInfo.RunClockFacts(nowSeconds, waitUntil, runSeconds), ws)
          case None =>
            noIngestInfo(n)
        // M6 REAL-1: the resolved public display title — [[darkforest.core.WindowTitle]]'s
        // PURE precedence (own summary > agent assignment > nearest canvas assignment; a
        // canvas row's own assignment IS its title) over the row's OWN record and the
        // NEAREST AUTHORIZED VISIBLE canvas record (None when the canvas is hidden, foreign,
        // ungranted, non-root or absent — never a leak, never a fabricated title). Typed
        // validated clock fields only (Text summary/assignment clocks); no transcript, no
        // private history. Same snapshot, page-bounded set (no N+1, no all-forest scan).
        val canvasRootId = NodeId(n.conversationId.value)
        val canvas =
          if visibleCanvasIds.contains(canvasRootId) then records.get(canvasRootId) else None
        n.copy(info = Some(info), displayTitle = WindowTitle.resolve(n.id, own, canvas))
      }

  /**
   * M4-G2/G3: the RICH public history page for one MATERIALIZED INGEST node — the derived
   * opaque bridge `seq` keyset over EMITTED-CANDIDATE `node_events` rows (newest first by
   * `(source_time DESC, seq DESC)`, millis) joined, per bounded page, to the typed producer
   * payloads in `ingest_events` plus M4-G3 TARGETED join buckets (page-anchored diagnostics,
   * tool diagnostics and wait timings), folded by [[RichHistory.project]].
   * Runs INSIDE the caller's snapshot on `conn`.
   */
  private def richHistoryPagePG(
      conn: Connection,
      forestId: ForestId,
      nodeId: NodeId,
      conversationId: ConversationId,
      bounded: Int,
      cursor: Option[HistoryCursor],
      head: Long,
  ): HistoryPage =
    val scope = ReadPolicy.historyScope(forestId, nodeId, bounded)
    val (cursorSourceTime, cursorSeq) = cursor match
      case Some(c) => ReadPolicy.decodeHistoryCursor(c, scope)
      case None    => (Long.MaxValue, Long.MaxValue)
    val keyset =
      if cursor.isDefined then " AND (source_time < ? OR (source_time = ? AND seq < ?))" else ""
    // M4-G3: the window pages EMITTED CANDIDATES ONLY — join material and non-public kinds
    // (heartbeat/usage/diagnostic/tool diagnostic/wait timing) never consume a page slot, so
    // a noise-heavy node cannot starve its rows or yield a pure-noise empty page, and old
    // emitted rows (including failure anchors) are reached by ordinary keyset paging.
    val noiseKinds = " AND kind NOT IN ('heartbeat','usage','diagnostic','tool diagnostic','wait timing')"
    val bridgeWindow = queryList(conn,
      s"""SELECT seq, source_time, ingest_event_id FROM node_events
         |WHERE node_id = ? AND ingest_event_id IS NOT NULL$noiseKinds$keyset
         |ORDER BY source_time DESC, seq DESC LIMIT ?""".stripMargin,
      st => {
        st.setString(1, nodeId.value)
        if cursor.isDefined then
          st.setLong(2, cursorSourceTime)
          st.setLong(3, cursorSourceTime)
          st.setLong(4, cursorSeq)
          st.setInt(5, bounded + 1)
        else st.setInt(2, bounded + 1)
      }) { rs =>
      RichHistory.BridgeRow(
        rs.getLong("seq"), rs.getLong("source_time"), rs.getString("ingest_event_id"))
    }
    if bridgeWindow.isEmpty then HistoryPage(Nil, None, hasMore = false, head = head)
    else
      val producerIds = bridgeWindow.map(_.producerEventId)
      val typedById: Map[String, IngestEvent] =
        queryList(conn,
          "SELECT event_id, payload FROM ingest_events WHERE forest_id = ? AND event_id = ANY(?::text[])",
          st => { st.setString(1, forestId.value); setTextArray(conn, st, 2, producerIds) })(
          rs => (rs.getString(1), decodeIngestEventQuietPG(rs.getString(2))))
          .collect { case (id, Some(e)) => id -> e }.toMap
      val candidates = bridgeWindow.flatMap(b =>
        typedById.get(b.producerEventId).map(e => RichHistory.SourceRow(b.seq.toString, e)))
      // M4-G3 TARGETED joins: only rows that TARGET a selected page row — diagnostics whose
      // `outcome_id` is a page FAILED OUTCOME, tool diagnostics whose `tool_event_id` is a
      // page tool error, wait timings whose `related` is a page coordination event. The
      // match is position-independent (jsonb-extracted in SQL, bounded per bucket), so a
      // link survives pagination: the anchor row keeps its join on whichever page it lands
      // on, and unrelated heartbeat/usage rows are never join material.
      val pageEvents = candidates.map(_.event)
      val failedOutcomeIds = pageEvents.flatMap { e =>
        if e.kind == EventKind.Outcome then e.data match
          case EventData.Fields(f, _) if f.state.contains(RunState.Failed) => List(e.id.value)
          case _ => Nil
        else Nil
      }.toSet
      val toolErrorIds = pageEvents.collect {
        case e if e.kind == EventKind.ToolError => e.id.value
      }.toSet
      val coordinationIds = pageEvents.collect {
        case e if e.kind == EventKind.Coordination => e.id.value
      }.toSet

      // Three targeted buckets (each node-scoped, jsonb-matched in SQL, newest first, capped
      // at RichHistory.MaxJoinRows); the combined material is trimmed so candidates ++ joins
      // never exceed the core page bound. Deterministic bucket order: outcomes, tool errors,
      // coordination.
      val joinBudget = (RichHistory.MaxInputRows - candidates.size).max(0)
      val diagEvents = targetedJoinPG(conn, forestId, nodeId, "diagnostic",
        "{data,outcome_id}", failedOutcomeIds)
      val toolDiagEvents = targetedJoinPG(conn, forestId, nodeId, "tool diagnostic",
        "{data,tool_event_id}", toolErrorIds)
      val waitTimingEvents = targetedJoinPG(conn, forestId, nodeId, "wait timing",
        "{data,related}", coordinationIds)
      val joinEvents = (diagEvents ++ toolDiagEvents ++ waitTimingEvents).take(joinBudget)
      val joinIds = joinEvents.map(_.id.value)
      val joinSeqs: Map[String, Long] =
        if joinIds.isEmpty then Map.empty
        else
          queryList(conn,
            "SELECT ingest_event_id, seq FROM node_events WHERE node_id = ? AND ingest_event_id = ANY(?::text[])",
            st => { st.setString(1, nodeId.value); setTextArray(conn, st, 2, joinIds) })(
            rs => (rs.getString(1), rs.getLong("seq"))).toMap
      val joinRows = joinEvents.flatMap(e =>
        joinSeqs.get(e.id.value).map(seq => RichHistory.SourceRow(seq.toString, e)))
      val projected = RichHistory.project(candidates ++ joinRows)
      RichHistory.toHistoryPage(conversationId, head, scope, bounded, bridgeWindow, projected)

  /**
   * M4-G3: ONE targeted join bucket — node-scoped, `jsonb`-matched in SQL (the path literal
   * is one of the three FIXED producer-data keys supplied by the caller, never user input),
   * newest first by `(source_time DESC, event_id DESC)`, capped at [[RichHistory.MaxJoinRows]]
   * so no bucket can materialize an unbounded slice. Quiet decode: a corrupt stored payload
   * drops THAT row (fail closed by omission, never by leak).
   */
  private def targetedJoinPG(
      conn: Connection,
      forestId: ForestId,
      nodeId: NodeId,
      kindWire: String,
      dataPath: String,
      targets: Set[String],
  ): List[IngestEvent] =
    if targets.isEmpty then Nil
    else
      queryList(conn,
        s"""SELECT event_id, payload FROM ingest_events
           | WHERE forest_id = ? AND node_id = ? AND kind = ?
           |   AND payload::jsonb #>> '$dataPath' = ANY(?::text[])
           | ORDER BY source_time DESC, event_id DESC
           | LIMIT ?""".stripMargin,
        st => {
          st.setString(1, forestId.value)
          st.setString(2, nodeId.value)
          st.setString(3, kindWire)
          setTextArray(conn, st, 4, targets.toList.sorted)
          st.setInt(5, RichHistory.MaxJoinRows)
        })(rs => decodeIngestEventQuietPG(rs.getString(2)))
          .collect { case Some(e) => e }

  override def readRichHistory(
      actor: ActorId,
      forestId: ForestId,
      nodeId: NodeId,
      cursor: Option[HistoryCursor],
      limit: Int,
  ): HistoryPage =
    val bounded = ReadPolicy.validateLimit(limit, ReadPolicy.MaxPageLimit)
    // Authorize AND detect in ONE repeatable-read snapshot (the detection probe runs only
    // AFTER the readHistory-identical authorization — no existence oracle for unauthorized
    // readers). A non-ingest node falls back to the UNCHANGED readHistory in its OWN
    // transaction (never nested inside this one).
    val decided = inRepeatableRead { conn =>
      val h = currentHead(conn, forestId)
      // Cursor decode BEFORE the authorization branch — EXACT readHistory ordering: a
      // scope-violating cursor throws for ANY requested node (foreign id, drifted limit),
      // while an in-scope cursor over an unreadable node still yields the empty page.
      cursor.foreach(c =>
        ReadPolicy.decodeHistoryCursor(c, ReadPolicy.historyScope(forestId, nodeId, bounded)))
      val nodeConv = loadNodeRow(conn, actor, forestId, nodeId).map(_.conversationId)
      val readable =
        nodeConv.isDefined &&
        nodeVisibleChain(conn, forestId, actor, nodeId) &&
        rootConversationReadable(conn, forestId, actor, nodeId)
      val managedLive =
        nodeConv.exists(cid => managedStateOfPG(conn, cid) == ManageState.Live)
      if !readable || !managedLive then Some(HistoryPage(Nil, None, hasMore = false, head = h))
      else
        val bridged = queryOption(conn,
          "SELECT 1 FROM node_events WHERE node_id = ? AND ingest_event_id IS NOT NULL LIMIT 1",
          st => st.setString(1, nodeId.value))(_.getInt(1))
        if bridged.isEmpty then None // non-ingest node: the plain page, unchanged
        else
          nodeConv.map(cid =>
            richHistoryPagePG(conn, forestId, nodeId, cid, bounded, cursor, h))
    }
    decided.getOrElse(readHistory(actor, forestId, nodeId, cursor, limit))

  def journalCoverage(forestId: ForestId): Long =
    inRead { conn =>
      queryOption(conn, "SELECT COALESCE(MAX(seq), 0) FROM journal WHERE forest_id = ?",
        st => st.setString(1, forestId.value))(_.getLong(1)).getOrElse(0L)
    }

  override def routingSample(forestId: ForestId): (Long, Long, Option[RoutingStamp]) =
    // ONE consistent statement on ONE connection = ONE snapshot: forest head, journal coverage
    // (MAX(seq) or 0), and the routing stamp -- the watcher's single-connection sample. The derived
    // table always yields exactly one row (head 0 when the forest row is absent); a missing stamp
    // row => None stamp => never skip. MAX(seq) uses idx_journal_forest (forest_id, seq).
    inRead { conn =>
      queryOption(conn,
        """SELECT COALESCE(f.head, 0) AS head,
                  COALESCE((SELECT MAX(seq) FROM journal WHERE forest_id = fid.forest_id), 0) AS max_seq,
                  s.view_epoch        AS view_epoch,
                  s.claim_writes      AS claim_writes
             FROM (SELECT ?::text AS forest_id) fid
             LEFT JOIN forests f ON f.forest_id = fid.forest_id
             LEFT JOIN routing_stamp s ON s.id = 1""", // MAX(seq) rides idx_journal_forest
        st => st.setString(1, forestId.value)) { rs =>
        val head = rs.getLong("head")
        val maxSeq = rs.getLong("max_seq")
        val ve = rs.getLong("view_epoch")
        val veNull = rs.wasNull
        val cw = rs.getLong("claim_writes")
        val cwNull = rs.wasNull
        val stamp = if !veNull && !cwNull then Some(RoutingStamp(ve, cw)) else None
        (head, maxSeq, stamp)
      }.getOrElse((0L, 0L, None))
    }

  override def routingUpdate(forestId: ForestId, previousHead: Long, suffixHeads: Int)
      : Option[RoutingUpdate] =
    // ATOMIC refresh-routing UPDATE (successor to bracketing SEPARATE routingSample + journalRange
    // + routingSample calls, which pay THREE fresh physical connections whose snapshots MAY
    // DISAGREE under write churn -- a plausible cause of the quick2 skip-rate collapse; hypothesis,
    // NOT measured). ONE connection, ONE read-only consistent statement: current head + coverage
    // (MAX(seq)) + transactional stamp + the applicable journal suffix, ALL in the SAME snapshot
    // (no second snapshot, no bracket) -- so the head/stamp/coverage a caller compares against and
    // the proof rows it validates can NEVER disagree. Fail-closed contract: outer None = INVALID
    // INPUT / unknown forest / near-overflow ONLY; a MISSING stamp still preserves the ATOMIC
    // metadata with stamp=None + proof=None (NEVER skip). Input validation is fail-closed BEFORE
    // any connection is opened.
    if suffixHeads < 1 || suffixHeads > JournalRangeProof.MaxRange then None // out-of-range width
    else if previousHead < 0L then None // negative watermark is a caller error
    else
      inRead(conn => routingUpdateOn(conn, forestId, previousHead, suffixHeads))

  /** The ONE factored atomic routing statement: the standalone [[routingUpdate]] AND the watch
   *  handle ([[openRoutingWatch]]) ride the IDENTICAL SQL + mapping — no new query on advancing
   *  or idle heads; metadata is preserved even when the suffix is empty. Input validation stays
   *  at the PUBLIC entry points (fail closed BEFORE any connection opens); this helper assumes
   *  VALIDATED inputs and runs on the CALLER'S connection (one fresh snapshot per statement).
   *  The body keeps its original inRead-lambda indentation so the factor diff stays minimal. */
  private def routingUpdateOn(conn: Connection, forestId: ForestId, previousHead: Long,
      suffixHeads: Int): Option[RoutingUpdate] =
        val rows = queryList(conn,
          "WITH meta AS (" +
            "  SELECT (f.forest_id IS NOT NULL) AS forest_known," +
            "         COALESCE(f.head, 0) AS head," +
            "         COALESCE((SELECT MAX(seq) FROM journal WHERE forest_id = fid.forest_id), 0) AS coverage," +
            "         s.view_epoch AS view_epoch," +
            "         s.claim_writes AS claim_writes" +
            "    FROM (SELECT ?::text AS forest_id) fid" +
            "    LEFT JOIN forests f ON f.forest_id = fid.forest_id" +
            "    LEFT JOIN routing_stamp s ON s.id = 1" +
            " )," +
            " suffix AS (" +
            "  SELECT j.seq, j.forest_id, j.conversation_id, j.op," +
            "         j.rev_before, j.rev_after, j.owner_after, j.commit_head" +
            "    FROM journal j" +
            "   WHERE j.forest_id = ?" +
            // SQL-level ADVANCE gate: a non-advancing head returns NO suffix rows at all (the
            // metadata row is unaffected; the LEFT JOIN shape is preserved).
            "     AND (SELECT head FROM meta) > ?" +
            "     AND j.commit_head >  GREATEST(0, (SELECT head FROM meta) - ?)" +
            "     AND j.commit_head <= (SELECT head FROM meta)" +
            " )" +
            " SELECT m.forest_known, m.head, m.coverage, m.view_epoch, m.claim_writes," +
            "        s.seq, s.forest_id, s.conversation_id, s.op," +
            "        s.rev_before, s.rev_after, s.owner_after, s.commit_head" +
            "   FROM meta m" +
            "   LEFT JOIN suffix s ON true" +
            "   ORDER BY s.commit_head ASC",
          st =>
            { st.setQueryTimeout(5) // BOUNDED statement timeout (watch band 1..5s) applied
              // IDENTICALLY to the standalone and handle paths
              st.setString(1, forestId.value); st.setString(2, forestId.value)
              st.setLong(3, previousHead); st.setLong(4, suffixHeads.toLong) }) { rs =>
            val forestKnown = rs.getBoolean("forest_known")
            val head = rs.getLong("head")
            val coverage = rs.getLong("coverage")
            val ve = rs.getLong("view_epoch"); val veNull = rs.wasNull
            val cw = rs.getLong("claim_writes"); val cwNull = rs.wasNull
            val commitHead = rs.getLong("commit_head"); val commitNull = rs.wasNull
            // A present suffix row carries every journal column; the LEFT JOIN's empty-suffix row
            // has them all NULL (commit_head gates). forest_id is read FROM THE ROW so the proof's
            // forest check is a REAL guard, not a tautology.
            val entry: Option[JournalEntry] =
              if commitNull then None
              else Some(JournalEntry(
                seq = rs.getLong("seq"), forestId = ForestId(rs.getString("forest_id")),
                conversationId = ConversationId(rs.getString("conversation_id")), op = rs.getString("op"),
                revBefore = rs.getLong("rev_before"), revAfter = rs.getLong("rev_after"),
                ownerAfter = Option(rs.getString("owner_after")).map(ActorId.apply),
                commitHead = commitHead,
              ))
            (forestKnown, head, coverage,
              if !veNull then Some(ve) else None,
              if !cwNull then Some(cw) else None,
              entry)
          }
        // meta is constant across rows (single-row CTE); entries are the non-null suffix rows.
        // Metadata is preserved EVEN IF the suffix is EMPTY (the LEFT JOIN yields one row with an
        // all-NULL suffix), and the suffix rows are ALREADY SQL-gated on an advancing head. The
        // interval is EXACTLY (max(0, head - suffixHeads), head] and the core validator is the
        // single source of truth for exactness (one row per head, ordered, forest-scoped, no
        // gap/prune/legacy/duplicate/foreign row), running INSIDE the connection (single snapshot).
        rows.headOption.flatMap { row =>
          val (forestKnown, head, coverage, veOpt, cwOpt, _) = row
          if !forestKnown then None // unknown forest: nothing to trust => outer None (invalid input)
          else if head < 0L then None // defensive: head is non-negative by construction
          else if head > Long.MaxValue - JournalRangeProof.MaxRange.toLong then None // near overflow: fail closed (the SAME bound JournalRangeProof applies)
          else
            // MISSING stamp: the ATOMIC metadata is still preserved (same snapshot), but
            // stamp=None + proof=None together mean the consumer can NEVER skip (fail-safe refresh).
            val stamp =
              if veOpt.isDefined && cwOpt.isDefined then Some(RoutingStamp(veOpt.get, cwOpt.get))
              else None
            // The JVM advance gate is defence in depth: the SQL already returns no suffix rows
            // for a non-advancing head.
            val proof =
              if stamp.isDefined && head > previousHead then
                val afterHead = math.max(0L, head - suffixHeads.toLong)
                JournalRangeProof.prove(rows.flatMap(_._6), forestId, afterHead, head)
              else None // no stamp or no advance => no proof
            Some(RoutingUpdate(head, coverage, stamp, proof))
        }

  /** The routing stamp read on an EXISTING connection (same snapshot); missing row => None.
   *  queryOption ALREADY wraps in Option, so the mapper returns a bare RoutingStamp (the columns
   *  are NOT NULL DEFAULT 0, so a present row always yields both values); a missing singleton row
   *  => no row => None => never skip. (Returning Option[RoutingStamp] from the mapper here would
   *  have produced Option[Option[RoutingStamp]].) */
  private def routingStampInSnapshot(conn: Connection): Option[RoutingStamp] =
    queryOption(conn, "SELECT view_epoch, claim_writes FROM routing_stamp WHERE id = 1",
      st => ())(rs => RoutingStamp(rs.getLong("view_epoch"), rs.getLong("claim_writes")))

  override def openRoutingWatch(forestId: ForestId): RoutingWatch =
    // PRIVATE, FRESH per call: the sampler fiber owns it for its runtime lifetime. Never
    // shared, never cached, never on the wire; the handle owns its connection exclusively.
    new RoutingWatchHandle(forestId)

  /** PRIVATE, forest-bound routing-watch handle (m2-reads.md A3.14): at most ONE owned
   *  autoCommit READ COMMITTED LISTEN connection across update/wait calls. LAZY (first use
   *  opens via the [[openWatchConn]] test seam), SERIALIZED (every operation synchronized on
   *  this handle), fail-closed. NO sharing to commands/other sessions/other handles/app pools;
   *  NO stored stamps or decision cache; all hints advisory (coverage is the authority). One
   *  LISTEN registration per connection BEFORE any sampled statement; a FRESH SNAPSHOT PER
   *  STATEMENT (autoCommit READ COMMITTED — unchanged heads, stamp-only bumps and pruning are
   *  all seen fresh; NO hold transaction across waits). Failure semantics: any failure
   *  invalidates the handle and closes the owned connection EXACTLY ONCE (including partial
   *  acquisition), propagates the ORIGINAL failure (a failed close is attached as suppressed —
   *  never masked), and NEVER retries invisibly; the NEXT sampler operation MAY reopen after
   *  server backoff. Terminal [[close]] is synchronized + idempotent: afterwards operations
   *  fail closed (None/false) and NEVER reconnect. */
  private class RoutingWatchHandle(boundForestId: ForestId) extends RoutingWatch:
    /** The ONE owned connection: `null` == NO valid connection (the invalid marker — after a
     *  failure the handle reopens on the NEXT operation ONLY; no separate poison flag). */
    private var owned: Connection = null
    /** Terminal close() called: operations fail closed; NEVER reconnect. */
    private var terminalClosed: Boolean = false
    /** STICKY close-failed: the owned connection's close THREW => ownership is UNCERTAIN (the
     *  connection may still be live server-side) => NO reopen, ever: later operations REPORT
     *  the failure (SQLException carrying the stored cause) instead of touching the DB. */
    private var closeFailed: Boolean = false
    private var closeFailure: Throwable = null

    /** Close during a FAILED init/invalidation: EXACTLY ONCE (the caller nulls `owned` FIRST —
     *  one close per connection). A failed close is RECORDED sticky (=> no reopen on uncertain
     *  ownership) and attached as suppressed to the ORIGINAL failure — never masked; UNCHECKED
     *  exceptions included; self-suppression guarded (a close never suppresses itself). */
    private def closeOwnedOnce(c: Connection, original: Throwable): Unit =
      try c.close()
      catch
        case ce: Throwable =>
          closeFailed = true
          if closeFailure == null then closeFailure = ce
          if !(ce eq original) then original.addSuppressed(ce)

    /** Acquire/reuse the ONE owned connection: lazy open via the TEST SEAM (fake-driver stubs
     *  intercept openWatchConn), autoCommit + READ COMMITTED, then LISTEN registration (BOUNDED
     *  query timeout) BEFORE any sampled statement. PARTIAL acquisition closes what was opened
     *  EXACTLY ONCE (a failed close is recorded sticky) and propagates the ORIGINAL failure;
     *  `owned == null` => the NEXT operation may reopen (never within the failed call). */
    private def ensureConnLocked(): Connection =
      if owned == null then
        var c: Connection = null
        try
          c = openWatchConn()
          c.setAutoCommit(true)
          c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED)
          using(c.createStatement()) { st =>
            st.setQueryTimeout(5) // bounded LISTEN registration (watch band 1..5s)
            st.execute("LISTEN darkforest_journal")
          }
          owned = c
        catch
          case e: Throwable =>
            if c != null then closeOwnedOnce(c, e) // partial acquisition: close EXACTLY ONCE
            throw e // the ORIGINAL propagates; owned stays null => NEXT operation may reopen
      owned

    /** Later operations on an ownership-uncertain handle REPORT the sticky close failure —
     *  no reopen, no DB touch, no spin. */
    private def failIfOwnershipUncertainLocked(): Unit =
      if closeFailed then
        throw new java.sql.SQLException(
          "routing watch: owned-connection close failed; ownership uncertain; refusing to reopen",
          closeFailure)

    /** Invalidate after a failure: close the owned connection EXACTLY ONCE (`owned` nulled
     *  FIRST — one close per connection). A failed close is RECORDED sticky + attached as
     *  suppressed to the ORIGINAL (self-suppression guarded). The ORIGINAL still propagates;
     *  NEVER retried within the failed call; NO post-failure spin (later operations report the
     *  sticky failure immediately). */
    private def invalidateOwnedLocked(original: Throwable): Unit =
      val c = owned
      owned = null
      if c != null then closeOwnedOnce(c, original)

    /** The wait loop on the OWNED connection (NOT closed here — the handle owns it across
     *  calls). Shape pinned by review:
     *   - STRICT absolute MONOTONIC (nanoTime) budget; the ms->ns conversion uses
     *     TimeUnit.MILLISECONDS.toNanos (SATURATING — no multiply overflow); remaining is the
     *     saturation-safe elapsed form timeoutNanos - (nanoTime - startNanos), clamped at 0.
     *   - remaining time RECOMPUTED AFTER EVERY coverage SELECT against monotonic elapsed.
     *   - STRICTLY POSITIVE slice 1..25ms.
     *   - NATIVE pgjdbc connection (42.7.x): drain via getNotifications(slice) — hint values
     *     DISCARDED (null-safe), driver errors PROPAGATE (never swallowed) — then IMMEDIATELY
     *     recheck coverage at the loop top. NO redundant SELECT 1, NO sleep on this path.
     *   - NON-native connection (no driver hint support): Thread.sleep(slice).
     *   - the wall-clock handoff to the EXISTING coverageOn caps the remaining at 5s
     *     (currentTimeMillis + min(5000, remaining)) so the addition CANNOT overflow.
     *  BOUND STRUCTURE (honest; NO response-time guarantee): the OVERALL wait is bounded by
     *  the strict monotonic budget above; EACH STATEMENT (coverage SELECT, LISTEN, atomic
     *  routing) carries its own 1..5s query timeout; the driver/connection has its own limits
     *  (not set here). SOFT POLLING BOUND: on the native path the loop is paced by the
     *  per-iteration coverage SELECT + notification drain; on the non-native path by the
     *  1..25ms sleep slice. Coverage is the authority; notifications are advisory hints only;
     *  failures PROPAGATE — never a silent false. */
    private def watchWaitLocked(c: Connection, atLeastSeq: Long, timeoutMillis: Long): Boolean =
      val startNanos = System.nanoTime()
      val timeoutNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(math.max(0L, timeoutMillis))
      var advanced = false
      var done = false
      while !done do
        val remainingMs0 = remainingWatchMillisLocked(startNanos, timeoutNanos)
        if coverageOn(c, boundForestId,
            System.currentTimeMillis() + math.min(5000L, remainingMs0)) > atLeastSeq then
          advanced = true
          done = true
        else
          val remainingMs = remainingWatchMillisLocked(startNanos, timeoutNanos) // RECOMPUTED after the SELECT
          if remainingMs <= 0 then done = true // timeout WITHOUT verified advancement => false
          else
            val slice = math.max(1L, math.min(25L, remainingMs)) // STRICTLY POSITIVE 1..25ms
            c match
              case pg: org.postgresql.PGConnection =>
                val _ = pg.getNotifications(slice.toInt) // DISCARD hint (null-safe); errors PROPAGATE
                // then IMMEDIATELY recheck coverage (loop top): no SELECT 1, no sleep here
              case _ => Thread.sleep(slice)
      advanced

    /** Saturation-safe MONOTONIC remaining: timeoutNanos - (nanoTime - startNanos), clamped at
     *  0 (a monotonic clock never goes backwards; the subtraction cannot wrap for any
     *  realistic in-wait elapsed; timeoutNanos is itself saturating). */
    private def remainingWatchMillisLocked(startNanos: Long, timeoutNanos: Long): Long =
      val remaining = timeoutNanos - (System.nanoTime() - startNanos)
      if remaining <= 0L then 0L else remaining / 1000000L

    def routingUpdate(previousHead: Long, suffixHeads: Int): Option[RoutingUpdate] = synchronized {
      if terminalClosed then None // fail closed; NEVER reconnect after terminal close
      else
        failIfOwnershipUncertainLocked() // sticky close failure => REPORT (no reopen, no spin)
        if suffixHeads < 1 || suffixHeads > JournalRangeProof.MaxRange then None // gate BEFORE open
        else if previousHead < 0L then None
        else
          try routingUpdateOn(ensureConnLocked(), boundForestId, previousHead, suffixHeads)
          catch
            case ie: InterruptedException =>
              // NEVER None here: that would route the consumer to the legacy multi-call
              // bracket. Invalidate (close EXACTLY ONCE), restore the flag, and throw a
              // NONFATAL SQLException carrying the cause.
              invalidateOwnedLocked(ie)
              Thread.currentThread().interrupt()
              throw new java.sql.SQLException(
                "routing watch: interrupted during the atomic routing read", ie)
            case e: Throwable =>
              invalidateOwnedLocked(e)
              throw e
    }

    def awaitJournalChange(atLeastSeq: Long, timeoutMillis: Long): Boolean = synchronized {
      if terminalClosed then false // fail closed; NEVER reconnect after terminal close
      else
        failIfOwnershipUncertainLocked() // sticky close failure => REPORT (no reopen, no spin)
        try watchWaitLocked(ensureConnLocked(), atLeastSeq, timeoutMillis)
        catch
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            false // flag restored + false (standalone semantics kept); NOT a connection failure
          case e: Throwable =>
            invalidateOwnedLocked(e)
            throw e
    }

    def close(): Unit = synchronized {
      if !terminalClosed then
        terminalClosed = true // set FIRST: idempotent, and no operation can ever reconnect
        val c = owned
        owned = null
        if c != null then
          try c.close()
          catch
            case ce: Throwable =>
              closeFailed = true // sticky: ownership UNCERTAIN => later operations REPORT failure
              if closeFailure == null then closeFailure = ce
              throw ce // explicit: a failed close PROPAGATES (never swallowed)
    }

  def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry] =
    inRead { conn =>
      val bounded = ReadPolicy.validateLimit(limit, ReadPolicy.MaxJournalLimit)
      queryList(conn,
        "SELECT seq, forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head FROM journal WHERE forest_id = ? AND seq > ? ORDER BY seq ASC LIMIT ?",
        st => { st.setString(1, forestId.value); st.setLong(2, afterSeq); st.setInt(3, bounded) }) { rs =>
        JournalEntry(
          seq = rs.getLong("seq"), forestId = ForestId(rs.getString("forest_id")),
          conversationId = ConversationId(rs.getString("conversation_id")), op = rs.getString("op"),
          revBefore = rs.getLong("rev_before"), revAfter = rs.getLong("rev_after"),
          ownerAfter = Option(rs.getString("owner_after")).map(ActorId.apply),
          commitHead = rs.getLong("commit_head"),
        )
      }
    }

  def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean =
    // LISTEN wake-up plus bounded polling (plan §4). The wake is a hint: coverage/head are the
    // authority and are re-read in a fresh snapshot. CHURN FIX: the coverage SELECT
    // runs ON THIS dedicated LISTEN connection (fresh autocommit snapshot per statement — the
    // SAME SQL as journalCoverage), instead of opening a NEW connection per 25ms poll: ONE
    // connection per await call. The wake remains a hint, never the authority — and the loop no
    // longer DEPENDS on notification delivery (a non-pgjdbc connection simply has no hints;
    // coverage stays authoritative). Per-statement query timeouts bound a hung query.
    val conn = openWatchConn()
    try
      conn.setAutoCommit(true)
      using(conn.createStatement())(_.execute("LISTEN darkforest_journal"))
      // Defensive: hint consumption is best-effort; coverage is the authority regardless.
      val drainNotifications: () => Int =
        try
          val pg = conn.unwrap(classOf[org.postgresql.PGConnection])
          () => pg.getNotifications.length
        catch case _: Exception => () => 0
      val deadline = System.currentTimeMillis() + math.max(0L, timeoutMillis)
      // SEMANTIC FIX: the return value reports VERIFIED coverage advancement only.
      // The old loop set `done = true` on BOTH "coverage advanced" and "deadline elapsed", then
      // returned `done` -- so a TIMEOUT with NO advancement returned `true`, contradicting the
      // trait contract ("true if the coverage condition was met, false on timeout; caller re-checks
      // coverage in a fresh snapshot"). `advanced` is now set ONLY when coverageOn(...) >
      // atLeastSeq; a timeout leaves it false. Bounds and the no-swallowed-failures contract are
      // unchanged (the InterruptedException path still returns false; query/coverage failures still
      // propagate).
      var advanced = false
      var done = false
      while !done do
        if coverageOn(conn, forestId, deadline) > atLeastSeq then
          advanced = true
          done = true
        else
          val remaining = deadline - System.currentTimeMillis()
          if remaining <= 0 then done = true // timeout WITHOUT advancement => advanced stays false
          else
            // Drive the connection so pending notifications are delivered; retrieving the list
            // consumes them (the wake is a hint, never the authority).
            using(conn.createStatement()) { st =>
              st.setQueryTimeout(watchQueryTimeoutSecs(remaining))
              val rs = st.executeQuery("SELECT 1"); rs.close(); ()
            }
            val _ = drainNotifications()
            Thread.sleep(math.min(remaining, 25L))
      advanced
    catch case _: InterruptedException =>
      Thread.currentThread().interrupt()
      false
    finally conn.close()

  /** Coverage SELECT on the CALLER'S dedicated watcher connection — the SAME SQL and the same
   *  fresh autocommit snapshot per statement as [[journalCoverage]]; bounded per-statement
   *  timeout. Failures PROPAGATE (the watcher backs off and reopens) — never a silent false. */
  private def coverageOn(conn: Connection, forestId: ForestId, deadlineMs: Long): Long =
    val remaining = math.max(1L, deadlineMs - System.currentTimeMillis())
    using(conn.prepareStatement("SELECT COALESCE(MAX(seq), 0) FROM journal WHERE forest_id = ?")) { ps =>
      ps.setQueryTimeout(watchQueryTimeoutSecs(remaining))
      ps.setString(1, forestId.value)
      val rs = ps.executeQuery()
      val v = if rs.next() then rs.getLong(1) else 0L
      rs.close()
      v
    }

  private def watchQueryTimeoutSecs(remainingMs: Long): Int =
    math.max(1, math.min(5, (remainingMs / 1000L).toInt))

  /** Test seam (additive, default behavior identical): the watcher connection factory. */
  protected def openWatchConn(): Connection = open()

  // ---- M2 projection maintenance / diagnostics hooks --------------------------

  /** Harness: rebuild the ENTIRE forest projection once after a bulk import (m2-reads.md §2.2). */
  def rebuildProjection(forestId: ForestId): Unit =
    inTransaction(conn => ProjectionOps.rebuild(conn, forestId.value))

  /** Harness/tests: recompute latest_activity for an event batch's ancestor chain. */
  def refreshEventActivity(forestId: ForestId, nodeIds: List[NodeId]): Unit =
    inTransaction(conn => ProjectionOps.refreshEventActivity(conn, forestId.value, nodeIds))

  /**
   * Diagnostics: EXPLAIN (ANALYZE, BUFFERS) of the REAL window keyset statements (both
   * directions) for this request — the evidence E measures against, never an unrelated sample.
   */
  def explainWindow(actor: ActorId, forestId: ForestId, request: WindowRequest): String =
    ReadPolicy.validateWindow(request)
    inRepeatableRead { conn =>
      val foldPairs = foldPaths(conn, forestId, request.folds)
      // M4-I1: the SAME eligibility fragment the real window runs (view filter included); the
      // diagnostic clock is the injected one when present, else a fresh reading here.
      val elig = eligibility(forestId, actor, request, foldPairs,
        request.nowSeconds.getOrElse(System.currentTimeMillis() / 1000.0))
      val (before, after) = ReadPolicy.windowBudgets(request)
      val anchorKey: Option[(Long, String, String)] =
        request.anchor.flatMap(id => anchorRaw(conn, forestId, id))
          .map(r => (r.rootSortKey, r.rootId.value, r.path))
      val parts = List.newBuilder[String]
      def explain(label: String, sql: String, binds: List[Any]): Unit =
        parts += s"== $label =="
        parts += queryList(conn, "EXPLAIN (ANALYZE, BUFFERS) " + sql,
          ps => bindAll(ps, binds))(rs => rs.getString(1)).mkString("\n")
      anchorKey match
        case Some((rk, rid, path)) =>
          explain("window forward keyset",
            s"SELECT $flatCols $flatFrom WHERE ${elig.sql} AND ${keyCmp(">")} ORDER BY n.root_sort_key, n.root_id, n.path ASC LIMIT ?",
            elig.binds ++ List(rk, rid, path, after + 1))
          explain("window backward keyset",
            s"SELECT $flatCols $flatFrom WHERE ${elig.sql} AND ${keyCmp("<")} ORDER BY n.root_sort_key DESC, n.root_id DESC, n.path DESC LIMIT ?",
            elig.binds ++ List(rk, rid, path, before + 1))
        case None =>
          explain("window start page",
            s"SELECT $flatCols $flatFrom WHERE ${elig.sql} ORDER BY n.root_sort_key, n.root_id, n.path ASC LIMIT ?",
            elig.binds ++ List(after + 2))
      if request.detail == WindowDetail.Aggregate then
        explain("aggregate roots page",
          s"SELECT $flatCols $flatFrom WHERE ${elig.sql} AND n.kind = 'Root' ORDER BY n.root_sort_key, n.root_id ASC LIMIT ?",
          elig.binds ++ List(after + 2))
      if viewActive(request) then
        // M4-I2: the SAME filtered top-root statement the real window runs (the page's own
        // eligibility fragment — hit OR context ancestor over roots).
        explain("top root",
          s"""SELECT n.node_id FROM node_flat n
             |LEFT JOIN conversations c ON c.conversation_id = n.conversation_id
             |WHERE n.kind = 'Root' AND ${elig.sql}
             |ORDER BY n.root_sort_key, n.root_id LIMIT 1""".stripMargin,
          elig.binds)
      else
        explain("top root",
          s"""SELECT n.node_id FROM node_flat n
             |LEFT JOIN conversations c ON c.conversation_id = n.conversation_id
             |WHERE n.forest_id = ? AND n.kind = 'Root' AND NOT n.hidden AND NOT COALESCE(c.hidden, TRUE) AND $readGrantExists
             |ORDER BY n.root_sort_key, n.root_id LIMIT 1""".stripMargin,
          List(forestId.value, actor.value))
      parts.result().mkString("\n")
    }  // ---- M2 topology hooks (synthetic-fixture support; M3 ingest replaces the write path) ----
  //
  // Every hook: (1) validates cross-scope invariants (a node's conversation and parent live in
  // the SAME workspace as the node — mismatches are refused, never stored), (2) applies the state
  // change, (3) maintains the projection for the AFFECTED TREE ONLY (ProjectionOps — never a full
  // rebuild per mutation, never per read), (4) journals with the head advance under the head lock.

  def addNode(node: TreeNode, events: List[HistoryEvent] = Nil): Unit =
    // A1.6.5: '/' is the node_flat.path_ids ancestor delimiter (ancestor ids joined root-first).
    // A slash-bearing node id would split into bogus segments that match no nodes row, silently
    // shortening the live eligibility ancestry walk and potentially exposing a row whose true
    // ancestor is hidden. Refuse it at the store boundary (the V5 CHECK constraint on
    // nodes.node_id is the storage-boundary backstop for any other writer). Ids are otherwise
    // opaque; all accepted/seeded ids are slash-free, so this rejects only the corrupt shape.
    if node.id.value.contains('/') then
      throw ReadRequestError(s"node id must not contain '/': ${node.id.value}")
    inTransaction { conn =>
      // Topology lock (spec m3-creation.md §2.7): serialises topology mutations and creation
      // confirmation against each other BEFORE any row lock. NOT on the claim fast path.
      lockTopology(conn, node.forestId)
      queryOption(conn, "SELECT 1 FROM nodes WHERE node_id = ?",
        st => st.setString(1, node.id.value))(_.getInt(1))
      .foreach(_ => throw ReadRequestError(s"node already exists: ${node.id.value}"))
      // Hygiene: a re-added node must not inherit positional memory from an earlier removal —
      // a stale grave would otherwise pass the grave-trust check for a node that is hidden now.
      using(conn.prepareStatement("DELETE FROM node_graves WHERE node_id = ?")) { ps =>
        ps.setString(1, node.id.value)
        ps.executeUpdate()
        ()
      }
      val convWorkspace = queryOption(conn,
        "SELECT workspace_id FROM conversations WHERE conversation_id = ? AND forest_id = ?",
        st => { st.setString(1, node.conversationId.value); st.setString(2, node.forestId.value) })(
        _.getString(1))
      convWorkspace match
        case None => throw ReadRequestError(s"node references a missing conversation: ${node.conversationId.value}")
        case Some(ws) if ws != node.workspaceId.value =>
          throw ReadRequestError(
            s"node ${node.id.value} conversation workspace $ws != node workspace ${node.workspaceId.value}")
        case Some(_) => ()
      node.kind match
        case NodeKind.Root =>
          if node.parentId.isDefined then
            throw ReadRequestError(s"root node must not have a parent: ${node.id.value}")
        case NodeKind.Run =>
          node.parentId match
            case None => throw ReadRequestError(s"run node requires a parent: ${node.id.value}")
            case Some(p) =>
              queryOption(conn, "SELECT workspace_id FROM nodes WHERE node_id = ? AND forest_id = ?",
                st => { st.setString(1, p.value); st.setString(2, node.forestId.value) })(_.getString(1)) match
                case None => throw ReadRequestError(s"run node parent is missing: ${p.value}")
                case Some(pws) if pws != node.workspaceId.value =>
                  throw ReadRequestError(
                    s"node ${node.id.value} parent workspace $pws != node workspace ${node.workspaceId.value}")
                case Some(_) => ()
      using(conn.prepareStatement(
        """INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
                              | status, archived, hidden, birth, severity)
                              | VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
        ps.setString(1, node.id.value)
        ps.setString(2, node.forestId.value)
        ps.setString(3, node.workspaceId.value)
        ps.setString(4, node.conversationId.value)
        ps.setString(5, node.kind.toString)
        node.parentId match
          case Some(p) => ps.setString(6, p.value)
          case None    => ps.setNull(6, Types.VARCHAR)
        ps.setString(7, node.status.toString)
        ps.setBoolean(8, node.archived)
        ps.setBoolean(9, node.hidden)
        ps.setLong(10, node.birth)
        ps.setLong(11, node.severity)
        ps.executeUpdate()
        ()
      }
      events.foreach { e =>
        using(conn.prepareStatement(
          "INSERT INTO node_events (node_id, source_time, kind, data) VALUES (?, ?, ?, ?)")) { ps =>
          ps.setString(1, node.id.value)
          ps.setLong(2, e.sourceTime)
          ps.setString(3, e.kind)
          ps.setString(4, e.data)
          ps.executeUpdate()
          ()
        }
      }
      // Projection maintenance for the affected tree only (siblings re-rank, ancestors re-aggregate).
      ProjectionOps.refreshAfterTopology(conn, node.forestId.value, node.parentId)
      topologyChange(conn, node.forestId, node.conversationId, "node-upsert")
    }

  def removeNode(nodeId: NodeId): Int =
    inTransaction { conn =>
      // Topology lock (spec m3-creation.md §2.7); see addNode. NOT on the claim fast path.
      val forestOfNode = queryOption(conn,
        "SELECT forest_id FROM nodes WHERE node_id = ?",
        st => st.setString(1, nodeId.value))(_.getString(1))
      forestOfNode.foreach(fid => lockTopology(conn, ForestId(fid)))
      final case class SubtreeRow(
          id: NodeId, forestId: ForestId, conversationId: ConversationId,
          grave: NodeGrave)
      val subtree = queryList(conn,
        """WITH RECURSIVE subtree AS (
             |  SELECT node_id FROM nodes WHERE node_id = ?
             |  UNION ALL
             |  SELECT c.node_id FROM nodes c JOIN subtree s ON c.parent_id = s.node_id
             |)
             |SELECT n.node_id, n.forest_id, n.workspace_id, n.conversation_id, n.parent_id,
             |       n.kind, n.birth, n.severity
             |FROM nodes n JOIN subtree s ON n.node_id = s.node_id""".stripMargin,
        st => st.setString(1, nodeId.value)) { rs =>
        SubtreeRow(
          id = NodeId(rs.getString("node_id")),
          forestId = ForestId(rs.getString("forest_id")),
          conversationId = ConversationId(rs.getString("conversation_id")),
          grave = NodeGrave(
            id = NodeId(rs.getString("node_id")),
            forestId = ForestId(rs.getString("forest_id")),
            workspaceId = WorkspaceId(rs.getString("workspace_id")),
            parentId = Option(rs.getString("parent_id")).map(NodeId.apply),
            kind = NodeKind.valueOf(rs.getString("kind")),
            birth = rs.getLong("birth"),
            severity = rs.getLong("severity"),
          ),
        )
      }
      if subtree.isEmpty then 0
      else
        val subject = subtree.find(_.id == nodeId).getOrElse(subtree.head)
        // Grave trust (A1.F9 "never retain hidden graves"): a removed node keeps
        // positional memory ONLY if its FULL chain was structurally trusted at removal time —
        // every hop: same forest/workspace, unhidden, still-visible conversation, sound kind/
        // parent shape, parent exists. ONE batched recursive CTE over the removed ids (unnest —
        // no per-row roundtrips); untrusted graves are NOT retained. Trusted graves record their
        // scope (own + root conversation, V4) and are re-checked against CURRENT authorization at
        // every read (grave()). Pre-V4 / e2e-injected graves carry NULL scope: recorded as no
        // conversation constraint (coordination note in m2-reads.md A1.4).
        val verdicts = queryList(conn,
          """WITH RECURSIVE starts(node_id) AS (SELECT unnest(?::text[])),
            |anc AS (
            |  SELECT s.node_id AS start_id, n.node_id, n.parent_id, n.kind, n.conversation_id, n.hidden,
            |         n.forest_id, n.workspace_id
            |  FROM nodes n JOIN starts s ON n.node_id = s.node_id
            |  UNION ALL
            |  SELECT a.start_id, p.node_id, p.parent_id, p.kind, p.conversation_id, p.hidden,
            |         p.forest_id, p.workspace_id
            |  FROM nodes p JOIN anc a ON p.node_id = a.parent_id
            |)
            |SELECT start_id,
            |       bool_and(forest_id = ? AND workspace_id = ? AND NOT hidden
            |                AND ((kind = 'Root' AND parent_id IS NULL) OR (kind = 'Run' AND parent_id IS NOT NULL))
            |                AND (parent_id IS NULL OR EXISTS (SELECT 1 FROM nodes p2 WHERE p2.node_id = anc.parent_id))
            |                AND EXISTS (SELECT 1 FROM conversations cv WHERE cv.conversation_id = anc.conversation_id AND NOT cv.hidden)
            |       ) AS chain_ok,
            |       (SELECT conversation_id FROM anc a2
            |        WHERE a2.start_id = anc.start_id AND a2.parent_id IS NULL LIMIT 1) AS root_conv
            |FROM anc
            |GROUP BY start_id""".stripMargin,
          ps =>
            val idArr = new Array[Object](subtree.length)
            subtree.zipWithIndex.foreach { case (r, i) => idArr(i) = r.id.value }
            ps.setArray(1, ps.getConnection.createArrayOf("text", idArr))
            ps.setString(2, subject.forestId.value)
            ps.setString(3, subject.grave.workspaceId.value)
          ) { rs =>
            (rs.getString("start_id"), rs.getBoolean("chain_ok"), Option(rs.getString("root_conv")))
          }.map { case (sid, ok, rc) => sid -> (ok, rc) }.toMap
        subtree.foreach { row =>
          using(conn.prepareStatement("DELETE FROM node_events WHERE node_id = ?")) { ps =>
            ps.setString(1, row.id.value)
            ps.executeUpdate()
            ()
          }
          val (chainOk, rootConv) = verdicts.getOrElse(row.id.value, (false, None))
          if chainOk then
            val g = row.grave
            using(conn.prepareStatement(
              """INSERT INTO node_graves (node_id, forest_id, workspace_id, parent_id, kind, birth, severity,
                                          | hidden, own_conversation_id, root_conversation_id)
                | VALUES (?, ?, ?, ?, ?, ?, ?, FALSE, ?, ?)
                | ON CONFLICT (node_id) DO NOTHING""".stripMargin)) { ps =>
              ps.setString(1, g.id.value)
              ps.setString(2, g.forestId.value)
              ps.setString(3, g.workspaceId.value)
              g.parentId match
                case Some(p) => ps.setString(4, p.value)
                case None    => ps.setNull(4, Types.VARCHAR)
              ps.setString(5, g.kind.toString)
              ps.setLong(6, g.birth)
              ps.setLong(7, g.severity)
              ps.setString(8, row.conversationId.value)
              rootConv match
                case Some(rc) => ps.setString(9, rc)
                case None     => ps.setNull(9, Types.VARCHAR)
              ps.executeUpdate()
              ()
            }
          using(conn.prepareStatement("DELETE FROM nodes WHERE node_id = ?")) { ps =>
            ps.setString(1, row.id.value)
            ps.executeUpdate()
            ()
          }
        }
        // Projection maintenance for the affected tree only: the surviving siblings under the
        // removed node's parent re-rank; ancestor aggregates are recomputed; removed rows drop out.
        ProjectionOps.refreshAfterTopology(
          conn, subject.forestId.value,
          subject.grave.parentId,
          removedIds = subtree.map(_.id),
        )
        topologyChange(conn, subject.forestId, subject.conversationId, "node-remove")
        subtree.length
    }

  def updateSeverity(nodeId: NodeId, severity: Long): Unit =
    inTransaction { conn =>
      // Topology lock (spec m3-creation.md §2.7); see addNode. NOT on the claim fast path.
      val forestOfNode = queryOption(conn,
        "SELECT forest_id FROM nodes WHERE node_id = ?",
        st => st.setString(1, nodeId.value))(_.getString(1))
      forestOfNode.foreach(fid => lockTopology(conn, ForestId(fid)))
      val row = queryOption(conn,
        "SELECT kind, forest_id, conversation_id, parent_id FROM nodes WHERE node_id = ?",
        st => st.setString(1, nodeId.value)) { rs =>
        (NodeKind.valueOf(rs.getString("kind")), ForestId(rs.getString("forest_id")),
          ConversationId(rs.getString("conversation_id")),
          Option(rs.getString("parent_id")).map(NodeId.apply))
      }
      row match
        case None => throw ReadRequestError(s"missing node: ${nodeId.value}")
        case Some((NodeKind.Root, _, _, _)) =>
          throw ReadRequestError(s"root nodes order by birth, not severity: ${nodeId.value}")
        case Some((NodeKind.Run, forestId, convId, parentId)) =>
          using(conn.prepareStatement("UPDATE nodes SET severity = ? WHERE node_id = ?")) { ps =>
            ps.setLong(1, severity)
            ps.setString(2, nodeId.value)
            ps.executeUpdate()
            ()
          }
          // Sibling order under the parent changed: re-rank/re-path the affected tree.
          ProjectionOps.refreshAfterTopology(conn, forestId.value, parentId)
          topologyChange(conn, forestId, convId, "severity")
    }

  /** Journal + head + notify for one topology change (head locked first, as for claims).
   *  The journal row records the resulting head as its commit position (never a sequence). */
  private def topologyChange(
      conn: Connection,
      forestId: ForestId,
      conversationId: ConversationId,
      op: String,
  ): Unit =
    val conv = queryOption(conn,
      "SELECT claim_rev, owner_id FROM conversations WHERE conversation_id = ?",
      st => st.setString(1, conversationId.value)) { rs =>
      (rs.getLong("claim_rev"), Option(rs.getString("owner_id")))
    }.getOrElse((0L, None))
    val newHead = updateHead(conn, forestId)
    using(conn.prepareStatement(
      "INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head) VALUES (?, ?, ?, ?, ?, ?, ?)")) { ps =>
      ps.setString(1, forestId.value)
      ps.setString(2, conversationId.value)
      ps.setString(3, op)
      ps.setLong(4, conv._1)
      ps.setLong(5, conv._1) // topology never advances the claim revision
      conv._2 match
        case Some(o) => ps.setString(6, o)
        case None    => ps.setNull(6, Types.VARCHAR)
      ps.setLong(7, newHead)
      ps.executeUpdate()
      ()
    }
    notifyJournal(conn, forestId)  // ---- submit ----------------------------------------------------------------

  def submit(command: Command): CommandOutcome =
    inTransaction { conn =>
      // (1) Serialise same-command submissions BEFORE the receipt check. The advisory xact lock is
      //     held until commit/rollback, so a concurrent retry blocks instead of double-executing.
      lockCommandKey(conn, command)

      // Shared command-key space (spec m3-creation.md §3): a CREATION receipt or a private
      // refusal receipt under the same (forest, actor, commandId) is a reuse violation —
      // command IDs are globally unique per actor+forest across ALL command families. Nothing
      // is mutated.
      val hasCreationReceipt = queryOption(conn,
        "SELECT 1 FROM creations WHERE forest_id = ? AND actor_id = ? AND command_id = ?",
        st => { st.setString(1, command.forestId.value); st.setString(2, command.actor.value); st.setString(3, command.commandId.value) }
      )(_.getInt(1)).isDefined
      val hasRefusalReceipt = queryOption(conn,
        "SELECT 1 FROM creation_refusals WHERE forest_id = ? AND actor_id = ? AND command_id = ?",
        st => { st.setString(1, command.forestId.value); st.setString(2, command.actor.value); st.setString(3, command.commandId.value) }
      )(_.getInt(1)).isDefined
      // M4 key space (m4-management.md §3): a management receipt or an explanation
      // job/refusal under the same (forest, actor, commandId) is a reuse violation —
      // command IDs are globally unique per actor+forest across ALL command families.
      // Nothing is mutated.
      if hasCreationReceipt || hasRefusalReceipt || m4KeyConflictPG(conn, command.forestId, command.actor, command.commandId)
        then throw new CommandIdReuse(command.commandId)

      val fingerprint = Command.inputFingerprint(command)
      readReceipt(conn, command) match
        case Some(existing) =>
          if existing.inputHash != fingerprint then throw new CommandIdReuse(command.commandId)
          // Re-authorise the replay against CURRENT access; never leak a hidden/inaccessible
          // target. M4-D2 (memory parity — `claimFamilyAuthorized`): a HIDDEN row is reachable
          // ONLY for an EXPLICIT owner Release backed by a trusted Archive record — the SAME
          // scoped treatment `submit` gives; every other intent stays Unavailable on replay.
          if !claimFamilyAuthorizedPG(conn, command) then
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
              // V7 confirmed-creation fact (spec m3-creation.md §2.8) PLUS the trusted
              // materialized-legacy fact (m3-store.md §4.5): the EXPLICIT `confirmedCanvas`
              // eligibility fact is passed ONLY for canvas ids. A creation row is AUTHORITATIVE
              // (confirmed => eligible; pending/failed/uncertain and FOREIGN reservations =>
              // never eligible, no legacy fallback over V7). With NO creation row, a
              // materialized legacy canvas is eligible INDEPENDENT of telemetry status once its
              // SOURCE validates (canonical uuid + matching conversation clock + explicitly
              // mapped REGISTERED workspace equal to the row's + active managed state) — no
              // prefix-only trust. Everything else keeps M1 semantics.
              val confirmedCanvas =
                if command.conversationId.value.startsWith(Creation.CanonicalPrefix) then
                  val uuid = command.conversationId.value.drop(Creation.CanonicalPrefix.length)
                  val v7 = queryOption(conn,
                    "SELECT forest_id, phase FROM creations WHERE uuid = ?",
                    st => st.setString(1, uuid)) { rs =>
                    (ForestId(rs.getString(1)), rs.getString(2))
                  }
                  v7 match
                    case Some((cf, phase)) if cf == command.forestId => phase == "confirmed"
                    case Some(_) => false // foreign reservation: fail closed
                    case None =>
                      legacyMaterializedCanvasPG(conn, command.forestId, command.conversationId)
                else false
              val baseEligibility = Policy.eligibility(before, membership, command.intent, confirmedCanvas)
              // M4-D2 SCOPED archive release exception: an archived conversation hidden ONLY
              // via a trusted Archive record (store-level Archived management state OR an
              // observer ingest Archive) stays EXPLICITLY releasable by its OWNER. A generic
              // hidden row, a deleted tombstone, Claim and every other intent never get this;
              // the owner must still hold Read (no bypass). Everything else keeps the ordinary
              // eligibility.
              val archiveRelease =
                (command.intent match
                  case Intent.Release(_) => true
                  case _                 => false) &&
                baseEligibility == Eligibility.Unauthorized &&
                before.ownership == Ownership.Owned(command.actor) &&
                isArchivedHiddenPG(conn, command.forestId, before) &&
                loadMembership(conn, command.forestId, command.actor, before.workspaceId)
                  .exists(_.grants.contains(StoreGrant.Read))
              val baseAfterException = if archiveRelease then Eligibility.Eligible else baseEligibility
              // M4 transfer blocking (m4-management.md §2.5; m4-pg.md): while a management
              // job for the target is DISPATCHED or UNCERTAIN, the claim family answers
              // Blocked — the interpreter folds Eligibility.PendingProtectedAction (the enum
              // case and the Decision.decide mapping already exist; Policy.eligibility is
              // UNTOUCHED). The fold applies ONLY to an otherwise-Eligible result: an
              // unauthorized/ineligible actor never learns that a job is in flight, and
              // QUEUED work does not block.
              val eligibility =
                if baseAfterException == Eligibility.Eligible &&
                  manageInFlightPG(conn, command.forestId, command.conversationId)
                then Eligibility.PendingProtectedAction
                else baseAfterException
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
                val newHead = updateHead(conn, command.forestId)
                insertJournal(conn, command, op, before.claimRev, revAfter, ownerAfter, newHead)
              insertReceipt(conn, command, fingerprint, reply)
              // Mirror the memory interpreter: an Unavailable reply discloses no revision (sentinel -1);
              // the internal audit/journal above still record the real revisions.
              val outcomeRev = if reply == Reply.Unavailable then -1L else revAfter
              CommandOutcome(reply, command.commandId, replayed = false, revision = outcomeRev)
    }

  // ---- submit helpers --------------------------------------------------------

  private def lockCommandKey(conn: Connection, command: Command): Unit =
    lockCommandKey(conn, command.forestId, command.actor, command.commandId)

  /** The shared advisory command lock, usable from BOTH command families (claims and the M3
   *  creation algebra) so the (forest, actor, commandId) key space serialises across them. */
  private def lockCommandKey(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
  ): Unit =
    using(conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?), hashtext(?))")) { ps =>
      ps.setString(1, s"${forestId.value}|${actor.value}")
      ps.setString(2, commandId.value)
      val rs = ps.executeQuery()
      rs.close()
      ()
    }

  /**
   * Transaction-scoped TOPOLOGY lock (spec m3-creation.md §2.7) — a SEPARATE advisory namespace
   * from the command lock (different hashtext key space), held until commit/rollback. Taken
   * BEFORE any membership/conversation/creation row lock in: `plant` (after the command key),
   * `settle` (before the creation row lock) and the topology mutations `addNode` /
   * `removeNode` / `updateSeverity`. The M3 ingest writer will take the SAME lock. It is
   * deliberately NOT taken on the claim fast path (`submit`): claims serialize on the command
   * lock + the target conversation row exactly as in M1/M2, with no new lock.
   * Lock order (all creators): command key -> topology -> row locks -> forest head.
   */
  private def lockTopology(conn: Connection, forestId: ForestId): Unit =
    using(conn.prepareStatement(
      "SELECT pg_advisory_xact_lock(hashtext('darkforest-topology'), hashtext(?))")) { ps =>
      ps.setString(1, forestId.value)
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

  /** The claim-family access recheck (idempotent replay path; memory parity — m4-memory.md
   *  §2.5 `claimFamilyAuthorized`): Read is required; a HIDDEN row is reachable ONLY for an
   *  EXPLICIT owner Release backed by a trusted Archive record (the M4-D2 scoped exception —
   *  the SAME treatment `submit` gives, so a recorded Release replay never diverges from the
   *  submit-time archived handling). Claim and every other intent NEVER bypass `hidden`; a
   *  generic hidden row or a deleted tombstone stays Unavailable on replay (no leak). */
  private def claimFamilyAuthorizedPG(conn: Connection, command: Command): Boolean =
    loadConversationScope(conn, command.conversationId).exists { case (forestId, workspaceId, hidden) =>
      if forestId != command.forestId then false
      else
        val readOk = loadMembership(conn, forestId, command.actor, workspaceId)
          .exists(_.grants.contains(StoreGrant.Read))
        val releaseException = command.intent match
          case Intent.Release(_) =>
            hidden &&
            ownerOfPG(conn, command.conversationId).contains(command.actor) &&
            managedStateOfPG(conn, command.conversationId) != ManageState.Deleted &&
            (managedStateOfPG(conn, command.conversationId) == ManageState.Archived ||
              observerArchiveRecordPG(conn, forestId, command.conversationId))
          case _ => false
        readOk && (!hidden || releaseException)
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

  private def insertJournal(conn: Connection, command: Command, op: String, revBefore: Long, revAfter: Long, ownerAfter: Option[String], commitHead: Long): Unit =
    using(conn.prepareStatement(
      "INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head) VALUES (?, ?, ?, ?, ?, ?, ?)")) { ps =>
      ps.setString(1, command.forestId.value)
      ps.setString(2, command.conversationId.value)
      ps.setString(3, op)
      ps.setLong(4, revBefore)
      ps.setLong(5, revAfter)
      ownerAfter match
        case Some(o) => ps.setString(6, o)
        case None    => ps.setNull(6, Types.VARCHAR)
      ps.setLong(7, commitHead)
      ps.executeUpdate()
      ()
    }
    // Wake-up hint delivered at COMMIT (plan §4: NOTIFY as wake-up plus periodic polling).
    // The hint is never authoritative: readers re-check coverage/head in a fresh snapshot.
    notifyJournal(conn, command.forestId)

  private def notifyJournal(conn: Connection, forestId: ForestId): Unit =
    using(conn.prepareStatement("SELECT pg_notify('darkforest_journal', ?)")) { ps =>
      ps.setString(1, forestId.value)
      val rs = ps.executeQuery()
      rs.close()
      ()
    }

  /** Advance the transactional head and return the new value — the journal row that follows
   *  records it as its commit position (no sequence-as-watermark). The forests-row lock is held
   *  until commit, serialising concurrent changers exactly as in M1. */
  private def updateHead(conn: Connection, forestId: ForestId): Long =
    using(conn.prepareStatement("UPDATE forests SET head = head + 1 WHERE forest_id = ? RETURNING head")) { ps =>
      ps.setString(1, forestId.value)
      val rs = ps.executeQuery()
      val newHead =
        if rs.next() then rs.getLong(1)
        else throw new IllegalStateException(s"forest head row missing: ${forestId.value}")
      rs.close()
      newHead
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

  // ---- M3 ConversationCreation interpreter (tools/engine/m3-creation.md §2) ------------
  //
  // Every public creation operation runs in ONE transaction with the M1/M2 lock discipline:
  // advisory (forest, actor, commandId) command lock (shared with claims) -> target/creation
  // row locks -> membership grant locks -> transactional forest head. Confirmation commits the
  // conversations row (born OWNED by the persisted ORIGINAL requester at claim_rev 1 — the
  // decision-2 auto-claim, [[CreationAutoClaim]]), the Root node, the node_flat refresh, the
  // audit row (the ONE confirmed audit reflects 0 -> 1), the journal row (create 0 -> 1,
  // owner_after = creator) and the head increment + wake-up NOTIFY together; the V6
  // routing-stamp triggers stage the view epoch automatically inside the same transaction. The
  // V7 pre-reservation trigger is the storage-boundary backstop against any other writer
  // materialising a pending creation early.

  private final case class PgCreationRow(
      uuid: String,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      workspaceId: WorkspaceId,
      profile: String,
      inputHash: String,
      plantedAt: Long,
      phase: CreationPhase,
      dispatchState: String,
      attempts: Long,
      dispatchedAt: Option[Long],
      settledAt: Option[Long],
      settleOutcome: Option[String],
      reason: Option[String],
  )

  private def rowToCreation(rs: ResultSet): PgCreationRow =
    PgCreationRow(
      uuid = rs.getString("uuid"),
      forestId = ForestId(rs.getString("forest_id")),
      actor = ActorId(rs.getString("actor_id")),
      commandId = CommandId(rs.getString("command_id")),
      workspaceId = WorkspaceId(rs.getString("workspace_id")),
      profile = rs.getString("profile"),
      inputHash = rs.getString("input_hash"),
      plantedAt = rs.getLong("planted_at"),
      phase = CreationPhase.fromWireKey(rs.getString("phase")),
      dispatchState = rs.getString("dispatch_state"),
      attempts = rs.getLong("attempts"),
      dispatchedAt = nullableLong(rs, "dispatched_at"),
      settledAt = nullableLong(rs, "settled_at"),
      settleOutcome = Option(rs.getString("settle_outcome")),
      reason = Option(rs.getString("settle_reason")),
    )

  /** JDBC getLong maps NULL to 0; wasNull distinguishes a genuine 0 from SQL NULL. */
  private def nullableLong(rs: ResultSet, col: String): Option[Long] =
    val v = rs.getLong(col)
    if rs.wasNull then None else Some(v)

  private val creationColumns =
    "uuid, forest_id, actor_id, command_id, workspace_id, profile, input_hash, planted_at, " +
      "phase, dispatch_state, attempts, dispatched_at, settled_at, settle_outcome, settle_reason"

  private def toCreationView(row: PgCreationRow): CreationView =
    CreationView(
      forestId = row.forestId,
      commandId = row.commandId,
      uuid = row.uuid,
      conversationId = Creation.canonicalId(row.uuid),
      workspaceId = row.workspaceId,
      profile = row.profile,
      plantedAt = row.plantedAt,
      phase = row.phase,
      settledAt = row.settledAt,
      reason = row.reason,
    )

  /** Shared plant authorization (spec §2.1): per-(actor, workspace) profile grant + registered
   *  workspace config, PLUS the workspace registration fact (workspaces row) and the current
   *  Read+Plant membership. `lockGrants = true` takes the membership rows FOR UPDATE so a
   *  concurrent revoke cannot slip between check and commit (dispatch/plant paths); the
   *  read-only replay/status paths use `false`. */
  private def plantAccessOK(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      workspaceId: WorkspaceId,
      profile: String,
      lockGrants: Boolean,
  ): Boolean =
    // Registered facts and per-actor grants are checked INDEPENDENTLY (either can restrict):
    // registered workspace, registered profile, then the (actor, workspace) profile grant.
    if !plantConfig.registeredWorkspaces.contains(workspaceId) ||
      !plantConfig.registeredProfiles.contains(profile) ||
      !plantConfig.profileGrants.get(actor).flatMap(_.get(workspaceId)).exists(_.contains(profile))
    then false
    else
      // R2: with lockGrants the registration row is locked FOR SHARE — serialized against a
      // concurrent workspace de-/re-registration between check and commit (the grant rows are
      // locked FOR UPDATE by loadMembershipForUpdate).
      val registered = queryOption(conn,
        "SELECT 1 FROM workspaces WHERE forest_id = ? AND workspace_id = ?" +
          (if lockGrants then " FOR SHARE" else ""),
        st => { st.setString(1, forestId.value); st.setString(2, workspaceId.value) }
      )(_.getInt(1)).isDefined
      if !registered then false
      else
        val membership =
          if lockGrants then loadMembershipForUpdate(conn, forestId, actor, workspaceId)
          else loadMembership(conn, forestId, actor, workspaceId)
        Creation.plantAllowed(plantConfig, membership, actor, workspaceId, profile)

  private def readCreationByKey(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
  ): Option[PgCreationRow] =
    val sql =
      s"SELECT $creationColumns FROM creations WHERE forest_id = ? AND actor_id = ? AND command_id = ?"
    queryOption(conn, sql, st => {
      st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, commandId.value)
    })(rowToCreation)

  private def readCreationByUuid(conn: Connection, forestId: ForestId, uuid: String)
      : Option[PgCreationRow] =
    val sql = s"SELECT $creationColumns FROM creations WHERE forest_id = ? AND uuid = ?"
    queryOption(conn, sql, st => {
      st.setString(1, forestId.value); st.setString(2, uuid)
    })(rowToCreation)

  def plant(p: Plant, uuid: String, nowMillis: Long): PlantOutcome =
    Creation.validateUuid(uuid)
    inTransaction { conn =>
      // Lock order (spec §2.7): shared advisory command key, then the forest topology lock,
      // then row locks.
      lockCommandKey(conn, p.forestId, p.actor, p.commandId)
      lockTopology(conn, p.forestId)
      // A CLAIM receipt under the same key is a reuse violation (spec §3); nothing is mutated.
      val hasClaimReceipt = queryOption(conn,
        "SELECT 1 FROM receipts WHERE forest_id = ? AND actor_id = ? AND command_id = ?",
        st => {
          st.setString(1, p.forestId.value); st.setString(2, p.actor.value); st.setString(3, p.commandId.value)
        }
      )(_.getInt(1)).isDefined
      // M4 key space (m4-management.md §3): a management receipt or an explanation
      // job/refusal under the same (forest, actor, commandId) is a reuse violation; nothing
      // is mutated.
      if hasClaimReceipt || m4KeyConflictPG(conn, p.forestId, p.actor, p.commandId)
        then throw new CommandIdReuse(p.commandId)
      // A PRIVATE refusal receipt under the same key: identical input (EXACT stored fields)
      // replays the refusal forever — a grant added later never silently turns the refused
      // command into a plant; different input is CommandIdReuse. No uuid, no job, no disclosure.
      val refusal = queryOption(conn,
        "SELECT workspace_id, profile FROM creation_refusals WHERE forest_id = ? AND actor_id = ? AND command_id = ?",
        st => {
          st.setString(1, p.forestId.value); st.setString(2, p.actor.value); st.setString(3, p.commandId.value)
        }
      )(rs => (WorkspaceId(rs.getString("workspace_id")), rs.getString("profile")))
      refusal match
        case Some((ws, profile)) =>
          if !Plant.matches(p, ws, profile) then throw new CommandIdReuse(p.commandId)
          else PlantOutcome.unavailableReplayed
        case None =>
          val fingerprint = Plant.inputFingerprint(p)
          readCreationByKey(conn, p.forestId, p.actor, p.commandId) match
            case Some(row) =>
              // Identical input (exact stored fields) replays the recorded outcome AFTER
              // re-checking access; a different input under the same ID is CommandIdReuse;
              // lost access discloses nothing.
              if !Plant.matches(p, row.workspaceId, row.profile) then
                throw new CommandIdReuse(p.commandId)
              else if plantAccessOK(conn, row.forestId, row.actor, row.workspaceId, row.profile,
                  lockGrants = false)
              then PlantOutcome(Some(toCreationView(row)), replayed = true)
              else PlantOutcome.unavailableReplayed
            case None =>
              // Fail-closed validation: unregistered actor, missing Read+Plant grants, an
              // unregistered workspace or a profile not granted to THIS actor are refused —
              // and the refusal ITSELF is reserved (private receipt + audit) so the command
              // ID is bound to this input forever (spec §2.1).
              if !plantAccessOK(conn, p.forestId, p.actor, p.workspaceId, p.profile, lockGrants = true)
              then
                insertCreationRefusal(conn, p, fingerprint, nowMillis)
                insertCreationAudit(conn, p.forestId, p.actor, ConversationId(""), p.commandId,
                  CreationAudit.Refused, 0L, 0L)
                PlantOutcome.Unavailable
              else
                val cid = Creation.canonicalId(uuid)
                // One stable UUID per logical creation: never re-minted, never reused. The
                // collision check ALSO covers the ingest tables (m3-store.md §4.7): a uuid
                // already carried by staged ingest state — even HISTORY-ONLY (a
                // pre-reservation diagnostic/step event on `canvas:<uuid>`), a managed record
                // or a node record — is taken. Rejection happens BEFORE any reservation;
                // grants/owner are untouched.
                val canvasNode = IngestProjection.CanvasPrefix + uuid
                val uuidTaken = queryOption(conn, "SELECT 1 FROM creations WHERE uuid = ?",
                  st => st.setString(1, uuid))(_.getInt(1)).isDefined
                val convTaken = queryOption(conn,
                  "SELECT 1 FROM conversations WHERE conversation_id = ?",
                  st => st.setString(1, cid.value))(_.getInt(1)).isDefined
                val ingestTaken =
                  queryOption(conn,
                    "SELECT 1 FROM ingest_nodes WHERE forest_id = ? AND node_id = ?",
                    st => { st.setString(1, p.forestId.value); st.setString(2, canvasNode) })(
                    _.getInt(1)).isDefined ||
                  queryOption(conn,
                    "SELECT 1 FROM ingest_managed WHERE forest_id = ? AND conversation_id = ?",
                    st => { st.setString(1, p.forestId.value); st.setString(2, uuid) })(
                    _.getInt(1)).isDefined ||
                  queryOption(conn,
                    "SELECT 1 FROM ingest_events WHERE forest_id = ? AND node_id = ?",
                    st => { st.setString(1, p.forestId.value); st.setString(2, canvasNode) })(
                    _.getInt(1)).isDefined
                if uuidTaken || convTaken || ingestTaken then throw new CreationUuidConflict(uuid)
                using(conn.prepareStatement(
                  "INSERT INTO creations (uuid, forest_id, actor_id, command_id, workspace_id, " +
                    "profile, input_hash, planted_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) { ps =>
                  ps.setString(1, uuid)
                  ps.setString(2, p.forestId.value)
                  ps.setString(3, p.actor.value)
                  ps.setString(4, p.commandId.value)
                  ps.setString(5, p.workspaceId.value)
                  ps.setString(6, p.profile)
                  ps.setString(7, fingerprint)
                  ps.setLong(8, nowMillis)
                  ps.executeUpdate()
                  ()
                }
                // Durable receipt + audit in the SAME transaction. NO journal/head: pending is
                // not public (the public projection changes only at confirmation).
                insertCreationAudit(conn, p.forestId, p.actor, cid, p.commandId,
                  CreationAudit.Planted, 0L, 0L)
                val row = readCreationByUuid(conn, p.forestId, uuid)
                  .getOrElse(throw new IllegalStateException(s"creation vanished: $uuid"))
                PlantOutcome(Some(toCreationView(row)), replayed = false)
    }

  private def insertCreationRefusal(
      conn: Connection,
      p: Plant,
      fingerprint: String,
      nowMillis: Long,
  ): Unit =
    using(conn.prepareStatement(
      "INSERT INTO creation_refusals (forest_id, actor_id, command_id, workspace_id, " +
        "profile, input_hash, refused_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) { ps =>
      ps.setString(1, p.forestId.value)
      ps.setString(2, p.actor.value)
      ps.setString(3, p.commandId.value)
      ps.setString(4, p.workspaceId.value)
      ps.setString(5, p.profile)
      ps.setString(6, fingerprint)
      ps.setLong(7, nowMillis)
      ps.executeUpdate()
      ()
    }

  def status(actor: ActorId, forestId: ForestId, commandId: CommandId): Option[CreationView] =
    inRead { conn =>
      // Author-only + access re-checked against CURRENT grants (spec §2.3): None never leaks a
      // phase, uuid or revision.
      readCreationByKey(conn, forestId, actor, commandId)
        .filter(row => Creation.statusAllowed(
          loadMembership(conn, row.forestId, actor, row.workspaceId)))
        .map(toCreationView)
    }

  def reconcile(forestId: ForestId, uuid: String): Option[CreationView] =
    inRead { conn =>
      // UUID-only recovery lookup (server/worker side, no actor scope; spec §2.6).
      readCreationByUuid(conn, forestId, uuid).map(toCreationView)
    }

  def takeWork(forestId: ForestId, limit: Int, nowMillis: Long): List[OutboxJob] =
    val bounded = Creation.validateTakeLimit(limit)
    inTransaction { conn =>
      // Bounded ORDERED dequeue: oldest reservation first, deterministic uuid tie-break.
      // FOR UPDATE SKIP LOCKED: concurrent workers never double-hand a job.
      // [M9] an UNBOUND queued job is excluded from the candidate set ENTIRELY (it stays
      // queued — a HOLD with no state change): fetching-and-holding the oldest job would
      // STARVE every bound job behind it in the age order (the production worker dequeues with
      // limit 1). With the flag OFF the candidate query is byte-identical to the legacy one.
      val boundOnly =
        if verifiedBindings then
          """ AND EXISTS (SELECT 1 FROM creation_bindings b
                         | WHERE b.forest_id = creations.forest_id AND b.uuid = creations.uuid)""".stripMargin
        else ""
      val candidates = queryList(conn,
        s"""SELECT uuid, actor_id, command_id, workspace_id, profile, planted_at, attempts
           |FROM creations
           |WHERE forest_id = ? AND dispatch_state = 'queued'$boundOnly
           |ORDER BY planted_at, uuid
           |FOR UPDATE SKIP LOCKED LIMIT ?""".stripMargin,
        st => { st.setString(1, forestId.value); st.setInt(2, bounded) }) { rs =>
        (rs.getString("uuid"), ActorId(rs.getString("actor_id")),
          CommandId(rs.getString("command_id")),
          WorkspaceId(rs.getString("workspace_id")), rs.getString("profile"),
          rs.getLong("planted_at"), rs.getLong("attempts"))
      }
      val jobs = List.newBuilder[OutboxJob]
      candidates.foreach { case (uuid, actor, commandId, workspaceId, profile, plantedAt, _) =>
        // Grants rechecked JUST BEFORE the effect is handed out (spec §2.4), serialized against
        // membership revokes: the grant rows are locked FOR UPDATE here, so a committed revoke
        // either happened BEFORE this dequeue (job cancelled) or cannot commit until after it.
        // A requester who lost Read+Plant (or registration) has the job CANCELLED — never
        // dispatched, terminal Failed (reason accessRevoked), never claimable.
        //
        // [M9-LIVE-CREATE] opt-in gate (`verifiedBindings`): the dequeue decision ALSO requires
        // the persisted verified actor binding (strictly before dispatch, correlated by the
        // stable server-reserved uuid — see takeDecisionPG / CreationGuard.evaluateDispatch).
        // An unbound queued job is HELD: never dispatched, never cancelled, no state change.
        // With the flag OFF the decision is the byte-identical legacy plantAccessOK path.
        takeDecisionPG(conn, forestId, uuid, actor, workspaceId, profile) match
          case TakeDecision.Dispatch =>
            val newAttempts = queryOption(conn,
              """UPDATE creations
                |SET dispatch_state = 'dispatched', attempts = attempts + 1, dispatched_at = ?
                |WHERE uuid = ? AND dispatch_state = 'queued'
                |RETURNING attempts""".stripMargin,
              st => { st.setLong(1, nowMillis); st.setString(2, uuid) })(_.getLong(1))
            newAttempts.foreach { attempt =>
              jobs += OutboxJob(
                forestId = forestId, uuid = uuid,
                conversationId = Creation.canonicalId(uuid),
                workspaceId = workspaceId, profile = profile,
                plantedAt = plantedAt, attempt = attempt,
              )
            }
          case TakeDecision.Cancel =>
            using(conn.prepareStatement(
              """UPDATE creations
                |SET phase = 'failed', dispatch_state = 'settled', settle_outcome = 'failed',
                |    settle_reason = 'accessRevoked', settled_at = ?
                |WHERE uuid = ? AND dispatch_state = 'queued'""".stripMargin)) { ps =>
              ps.setLong(1, nowMillis)
              ps.setString(2, uuid)
              ps.executeUpdate()
              ()
            }
            insertCreationAudit(conn, forestId, actor, Creation.canonicalId(uuid),
              commandId, CreationPhase.wireKey(CreationPhase.Failed), 0L, 0L)
            // cancelled queued work: audited, never claimable
          case TakeDecision.Hold =>
            // held queued: no state change, no audit — the server binds after verification;
            // the next dequeue hands the job out (restart-safe: the hold survives a restart).
            ()
      }
      jobs.result()
    }

  def abandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int): List[OutboxJob] =
    val bounded = Creation.validateTakeLimit(limit)
    inRead { conn =>
      // READ-ONLY recovery (spec §2.6): dispatched-and-still-PENDING jobs dispatched at or
      // before the threshold, ordered by dispatch age then uuid — served by
      // idx_creations_forest_dispatched. NEVER queued jobs, never a state change: the worker
      // settles the rediscovered jobs, and settle's attempt CAS makes a duplicate lookup / a
      // duplicate settle safe (exactly one effect per dispatch).
      queryList(conn,
        """SELECT uuid, actor_id, command_id, workspace_id, profile, planted_at, attempts
          |FROM creations
          |WHERE forest_id = ? AND dispatch_state = 'dispatched' AND phase = 'pending'
          |  AND dispatched_at <= ?
          |ORDER BY dispatched_at, uuid
          |LIMIT ?""".stripMargin,
        st => { st.setString(1, forestId.value); st.setLong(2, dispatchedThroughMillis); st.setInt(3, bounded) }
      ) { rs =>
        OutboxJob(
          forestId = forestId, uuid = rs.getString("uuid"),
          conversationId = Creation.canonicalId(rs.getString("uuid")),
          workspaceId = WorkspaceId(rs.getString("workspace_id")),
          profile = rs.getString("profile"),
          plantedAt = rs.getLong("planted_at"),
          attempt = rs.getLong("attempts"),
        )
      }
    }

  def plantChoices(actor: ActorId, forestId: ForestId): List[(WorkspaceId, String)] =
    inRead { conn =>
      // Deterministic authorized choices from CURRENT state (spec §2.1/§2.4b): registration is
      // rechecked through a SQL JOIN against the workspaces table (+ DISTINCT), current access
      // through the membership rows, and the profile set through the injected config —
      // registered workspaces, registered profiles and per-(actor, workspace) grants are all
      // honored; ordered by (workspace, profile).
      val workspaces = queryList(conn,
        """SELECT DISTINCT mg.workspace_id
          |FROM membership_grants mg
          |JOIN workspaces w ON w.forest_id = mg.forest_id AND w.workspace_id = mg.workspace_id
          |WHERE mg.forest_id = ? AND mg.actor_id = ?""".stripMargin,
        st => { st.setString(1, forestId.value); st.setString(2, actor.value) })(_.getString(1))
      workspaces.flatMap { wsValue =>
        val ws = WorkspaceId(wsValue)
        val membership = loadMembership(conn, forestId, actor, ws)
        val hasWorkerGrants = membership.exists(m =>
          m.grants.contains(StoreGrant.Read) && m.grants.contains(StoreGrant.Plant))
        if !hasWorkerGrants || !plantConfig.registeredWorkspaces.contains(ws) then Nil
        else
          plantConfig.profileGrants.get(actor).flatMap(_.get(ws)).toList
            .flatMap(_.toList)
            .filter(plantConfig.registeredProfiles.contains)
            .map(p => (ws, p))
      }.distinct.sortBy { case (ws, profile) => (ws.value, profile) }
    }

  def settle(
      forestId: ForestId,
      uuid: String,
      expectedAttempt: Long,
      outcome: SettleOutcome,
      nowMillis: Long,
  ): SettleReply =
    inTransaction { conn =>
      // Lock order (spec §2.7): forest topology lock BEFORE the creation row lock. NOT taken
      // on the claim fast path.
      lockTopology(conn, forestId)
      val sql = s"SELECT $creationColumns FROM creations WHERE forest_id = ? AND uuid = ? FOR UPDATE"
      queryOption(conn, sql, st => {
        st.setString(1, forestId.value); st.setString(2, uuid)
      })(rowToCreation) match
        case None => SettleReply.Unknown
        case Some(row) =>
          // Guarded CAS (spec §2.5): only the exact dispatched attempt may settle; anything
          // else (duplicate delivery, stale receipt, never dispatched, already terminal) is
          // Stale with NO state change.
          if row.dispatchState != "dispatched" || row.attempts != expectedAttempt ||
            row.phase != CreationPhase.Pending
          then SettleReply.Stale
          else
            outcome match
              case SettleOutcome.Confirmed =>
                // [M9-LIVE-CREATE] opt-in confirmation gate (`verifiedBindings`): the persisted
                // verified binding must EXIST and identify the persisted ORIGINAL requester
                // (CreationGuard.evaluateConfirm — stable server-reserved uuid correlation; an
                // identity is never substituted). A missing/mismatched binding is terminal
                // Uncertain with a CLOSED reason code (never claimable, explicit review; the
                // attempt CAS still admits exactly one terminal settle and every duplicate is
                // Stale) — the conversation row is NEVER created. With the flag OFF the
                // confirmation is the byte-identical legacy path.
                val confirmVerdict =
                  if !verifiedBindings then GuardVerdict.Allow
                  else CreationGuard.evaluateConfirm(ConfirmGuardFacts(
                    actor = row.actor,
                    binding = readBindingPG(conn, forestId, uuid),
                    expectedForest = forestId,
                    expectedUuid = uuid,
                  ))
                confirmVerdict match
                  case GuardVerdict.Denied(GuardDenial.MissingBinding) =>
                    settleTerminalPG(conn, row, CreationPhase.Uncertain,
                      Some(CreationGuard.BindingMissingReason), nowMillis)
                  case GuardVerdict.Denied(_) =>
                    settleTerminalPG(conn, row, CreationPhase.Uncertain,
                      Some(CreationGuard.BindingMismatchReason), nowMillis)
                  case GuardVerdict.Allow =>
                    // Phase CAS pending -> confirmed: confirmation happens EXACTLY ONCE.
                    // [M9] settle_reason is CLEARED on confirmation: a lookup-recovery path may
                    // have recorded a non-terminal reason (e.g. 'lookupUnresolved') on the
                    // still-pending row; a confirmed creation must never display a stale reason.
                    // Legacy-safe: a pending legacy row never carries a reason (only terminal
                    // settles write one), so this is a NULL-to-NULL no-op there.
                    val updated = using(conn.prepareStatement(
                      """UPDATE creations
                        |SET phase = 'confirmed', dispatch_state = 'settled',
                        |    settle_outcome = 'confirmed', settle_reason = NULL, settled_at = ?
                        |WHERE uuid = ? AND forest_id = ? AND phase = 'pending'
                        |  AND dispatch_state = 'dispatched' AND attempts = ?""".stripMargin)) { ps =>
                      ps.setLong(1, nowMillis)
                      ps.setString(2, uuid)
                      ps.setString(3, forestId.value)
                      ps.setLong(4, expectedAttempt)
                      ps.executeUpdate()
                    }
                    if updated != 1 then SettleReply.Stale
                    else
                      confirmCreationPG(conn, row, nowMillis)
                      SettleReply.Settled(CreationPhase.Confirmed)
              case SettleOutcome.Failed(reason) =>
                settleTerminalPG(conn, row, CreationPhase.Failed, Some(reason), nowMillis)
              case SettleOutcome.Uncertain(reason) =>
                settleTerminalPG(conn, row, CreationPhase.Uncertain, Some(reason), nowMillis)
    }

  /** Terminal non-confirmed settle: phase transitions exactly once; NO conversations row is
   *  ever created (failed/uncertain are never claimable; spec §2.5). Audited; not journalled. */
  private def settleTerminalPG(
      conn: Connection,
      row: PgCreationRow,
      phase: CreationPhase,
      reason: Option[String],
      nowMillis: Long,
  ): SettleReply =
    val kind = CreationPhase.wireKey(phase)
    val updated = using(conn.prepareStatement(
      """UPDATE creations
        |SET phase = ?, dispatch_state = 'settled', settle_outcome = ?, settle_reason = ?,
        |    settled_at = ?
        |WHERE uuid = ? AND forest_id = ? AND phase = 'pending'
        |  AND dispatch_state = 'dispatched' AND attempts = ?""".stripMargin)) { ps =>
      ps.setString(1, kind)
      ps.setString(2, kind)
      reason match
        case Some(r) => ps.setString(3, r)
        case None    => ps.setNull(3, Types.VARCHAR)
      ps.setLong(4, nowMillis)
      ps.setString(5, row.uuid)
      ps.setString(6, row.forestId.value)
      ps.setLong(7, row.attempts)
      ps.executeUpdate()
    }
    if updated != 1 then SettleReply.Stale
    else
      insertCreationAudit(conn, row.forestId, row.actor, Creation.canonicalId(row.uuid),
        row.commandId, kind, 0L, 0L)
      SettleReply.Settled(phase)

  /** The EXACTLY-ONCE confirmation, inside the settling transaction: durable conversation
   *  BORN EXCLUSIVELY CLAIMED by the persisted ORIGINAL requester at revision 1 (Growing;
   *  decision 2 [M5-DEMO-CREATOR-20261224-0859] / [[CreationAutoClaim]]) + Root node +
   *  node_flat refresh + audit (0 -> 1) + journal/head + wake-up NOTIFY — all committed
   *  together in the SAME transaction as the phase CAS (spec §2.5; M1/M2 atomic head+journal
   *  contract). No intermediate unclaimed row ever exists and there is NO synthetic claim
   *  submission (no receipt, no `claimed` audit row, no claim journal row). */
  private def confirmCreationPG(conn: Connection, row: PgCreationRow, nowMillis: Long): Unit =
    val cid = Creation.canonicalId(row.uuid)
    // Decision-2 auto-claim: the owner is the PERSISTED requester from the creation row (never
    // the worker, never a client label); owner + revision are initialized ATOMICALLY in this
    // same transaction as creation+Root+node_flat+projection — no unclaimed intermediate state
    // is ever observable, and no replay path can re-claim (settle's CAS is terminal).
    val autoClaim = CreationAutoClaim.recordFor(row.actor)
    // The V7 pre-reservation trigger passes because the phase is ALREADY 'confirmed' in this
    // transaction (the CAS above changed the phase before this insert).
    using(conn.prepareStatement(
      """INSERT INTO conversations
        | (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
        | VALUES (?, ?, ?, 'Growing', FALSE, FALSE, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, cid.value)
      ps.setString(2, row.forestId.value)
      ps.setString(3, row.workspaceId.value)
      ps.setString(4, autoClaim.owner.value)
      ps.setLong(5, autoClaim.revAfter)
      ps.executeUpdate()
      ()
    }
    // Root tree node (uuids are validated canonical — slash-free — at plant, so the V5
    // node-id CHECK holds).
    using(conn.prepareStatement(
      """INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
                           | status, archived, hidden, birth, severity)
         | VALUES (?, ?, ?, ?, 'Root', NULL, 'Growing', FALSE, FALSE, ?, 0)""".stripMargin)) { ps =>
      ps.setString(1, cid.value)
      ps.setString(2, row.forestId.value)
      ps.setString(3, row.workspaceId.value)
      ps.setString(4, cid.value)
      ps.setLong(5, nowMillis)
      ps.executeUpdate()
      ()
    }
    // Projection maintenance: insert EXACTLY this one new node_flat root row — no forest scan,
    // no rewrite of unrelated roots (refreshAfterTopology(None) would reload the whole forest).
    // Field values mirror ProjectionOps.computeAll for a brand-new childless root: root_sort_key
    // = -birth (roots order newest-first), depth 0, sibling_rank 1, empty path, path_ids = own
    // id, visible (fresh conversation, node unhidden), vdc/latest_activity 0.
    // [M3-INGEST-HOOK] The future ingest writer adds its per-creation staging hook in this
    // section (both interpreters); confirm remains the ONLY writer of these rows.
    using(conn.prepareStatement(
      """INSERT INTO node_flat (forest_id, node_id, root_id, root_sort_key, workspace_id,
                               |                       conversation_id, kind, parent_id, depth, sibling_rank,
                               |                       path, path_ids, hidden, chain_hidden, birth, severity,
                               |                       status, archived, vdc, latest_activity)
         | VALUES (?, ?, ?, ?, ?, ?, 'Root', NULL, 0, 1, '', ?, FALSE, FALSE, ?, 0, 'Growing', FALSE, 0, 0)""".stripMargin)) { ps =>
      ps.setString(1, row.forestId.value)
      ps.setString(2, cid.value)
      ps.setString(3, cid.value)
      ps.setLong(4, -nowMillis)
      ps.setString(5, row.workspaceId.value)
      ps.setString(6, cid.value)
      ps.setString(7, cid.value)
      ps.setLong(8, nowMillis)
      ps.executeUpdate()
      ()
    }
    // The ONE existing `confirmed` audit row reflects the 0 -> 1 auto-claim (every other audit
    // kind — planted/refused/failed/uncertain — stays 0 -> 0, unchanged).
    insertCreationAudit(conn, row.forestId, row.actor, cid, row.commandId,
      CreationAudit.Confirmed, autoClaim.revBefore, autoClaim.revAfter)
    // [M3-INGEST-HOOK] (executor F, tools/engine/m3-store.md §6): project the early observer
    // data staged in the ingest tables INTO this confirmation — fields, history (incl. staged
    // children), clocks — WITHOUT a second journal/head (the 'create' row below is the batch's
    // only one), canonical same id, V7 workspace AUTHORITATIVE, audit + rev-1 auto-claim
    // already written, no duplicates (the canonical rows above are the only ones created here;
    // the hook syncs status/visibility only and NEVER touches owner/claim_rev).
    projectStagedIngestPG(conn, row.forestId, row.uuid, row.workspaceId)
    // Advance the transactional head FIRST (forests-row lock serialises concurrent changers),
    // then journal the resulting head as the commit position — the single `create` row carries
    // rev_before 0, rev_after 1 and owner_after the creator — then the wake-up hint: the exact
    // M1/M2 contract, in this same transaction.
    val newHead = updateHead(conn, row.forestId)
    using(conn.prepareStatement(
      """INSERT INTO journal
        | (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
        | VALUES (?, ?, 'create', ?, ?, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, row.forestId.value)
      ps.setString(2, cid.value)
      ps.setLong(3, autoClaim.revBefore)
      ps.setLong(4, autoClaim.revAfter)
      ps.setString(5, autoClaim.owner.value)
      ps.setLong(6, newHead)
      ps.executeUpdate()
      ()
    }
    notifyJournal(conn, row.forestId)

  private def insertCreationAudit(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      conversationId: ConversationId,
      commandId: CommandId,
      outcomeKind: String,
      revBefore: Long,
      revAfter: Long,
  ): Unit =
    using(conn.prepareStatement(
      """INSERT INTO audit
        | (forest_id, actor_id, conversation_id, command_id, outcome_kind, rev_before, rev_after)
        | VALUES (?, ?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, forestId.value)
      ps.setString(2, actor.value)
      ps.setString(3, conversationId.value)
      ps.setString(4, commandId.value)
      ps.setString(5, outcomeKind)
      ps.setLong(6, revBefore)
      ps.setLong(7, revAfter)
      ps.executeUpdate()
      ()
    }

  // ---- M9 live-create durable verified actor binding ([DF-M9-LIVE-CREATE]; core
  // CreationBinding.scala / CreationGuard.scala) ------------------------------------------------
  //
  // OPT-IN (`verifiedBindings`): the binding is persisted BEFORE dispatch, correlated ONLY by
  // the stable server-reserved uuid, and gated at BOTH effect boundaries — the dequeue (an
  // unbound queued job is HELD, never dispatched, never cancelled) and the confirmation (a
  // missing/mismatched binding is terminal Uncertain with a closed reason code; the
  // conversation row is never created). Lock discipline is the creation-family one: forest
  // topology lock -> creation row FOR UPDATE (same order as settle), and the dequeue gate
  // reuses the plantAccessOK locked reads (workspaces FOR SHARE -> membership FOR UPDATE) in
  // the SAME order, so serialization against committed revokes is unchanged.

  private def requireVerifiedBindingsEnabled(): Unit =
    if !verifiedBindings then
      throw new IllegalStateException(
        "verified actor bindings require the M9 live-create store (verifiedBindings)")

  private def readBindingPG(
      conn: Connection,
      forestId: ForestId,
      uuid: String,
  ): Option[VerifiedActorBinding] =
    queryOption(conn,
      "SELECT actor_id, identity_ref, verified_at FROM creation_bindings WHERE forest_id = ? AND uuid = ?",
      st => { st.setString(1, forestId.value); st.setString(2, uuid) }) { rs =>
      VerifiedActorBinding(
        forestId = forestId,
        uuid = uuid,
        actor = ActorId(rs.getString("actor_id")),
        identityRef = rs.getString("identity_ref"),
        verifiedAt = rs.getLong("verified_at"),
      )
    }

  override def bindVerifiedActor(
      forestId: ForestId,
      uuid: String,
      binding: VerifiedActorBinding,
      nowMillis: Long,
  ): BindReply =
    requireVerifiedBindingsEnabled()
    // Boundary validation BEFORE anything is read: canonical uuid (the ONE exact definition)
    // + scope match + bounded control-character-free identity reference.
    VerifiedActorBinding.validate(forestId, uuid, binding)
    inTransaction { conn =>
      // Creation-family lock order (spec m3-creation.md §2.7): topology lock, then the
      // creation row lock — the same order settle uses.
      lockTopology(conn, forestId)
      val sql = s"SELECT $creationColumns FROM creations WHERE forest_id = ? AND uuid = ? FOR UPDATE"
      queryOption(conn, sql, st => {
        st.setString(1, forestId.value); st.setString(2, uuid)
      })(rowToCreation) match
        case None => BindReply.Unknown
        case Some(row) =>
          // STRICTLY before dispatch: the reservation must still be pending AND queued.
          // A dispatched, settled or terminal lifecycle never re-binds (restart recovery
          // re-binds nothing; it recovers via abandoned/reconcile/settle only).
          if row.phase != CreationPhase.Pending || row.dispatchState != "queued" then BindReply.NotDispatchable
          else if row.actor != binding.actor then
            // An identity is NEVER substituted: the binding must be the persisted ORIGINAL
            // requester. Nothing changes.
            BindReply.ActorMismatch
          else
            // Idempotency: an identical binding replays (nothing new is durable; verifiedAt
            // is informational — the FIRST persisted binding stands); a DIFFERENT binding is
            // a conflict — an existing binding is never replaced.
            queryOption(conn,
              "SELECT identity_ref FROM creation_bindings WHERE forest_id = ? AND uuid = ?",
              st => { st.setString(1, forestId.value); st.setString(2, uuid) })(
              rs => rs.getString("identity_ref")) match
              case Some(existingRef) =>
                if existingRef == binding.identityRef then BindReply.Replayed else BindReply.Conflict
              case None =>
                // Grant + registration RECHECK at bind time (locked reads, serialized
                // against committed revokes): the ACTUAL registered workspace/profile of
                // the reservation — never a client label. Lost access is a retryable
                // refusal (no row written).
                if !plantAccessOK(conn, row.forestId, row.actor, row.workspaceId, row.profile,
                    lockGrants = true)
                then BindReply.GrantsLost
                else
                  using(conn.prepareStatement(
                    "INSERT INTO creation_bindings (forest_id, uuid, actor_id, identity_ref, " +
                      "verified_at) VALUES (?, ?, ?, ?, ?)")) { ps =>
                    ps.setString(1, forestId.value)
                    ps.setString(2, uuid)
                    ps.setString(3, binding.actor.value)
                    ps.setString(4, binding.identityRef)
                    ps.setLong(5, binding.verifiedAt)
                    ps.executeUpdate()
                    ()
                  }
                  BindReply.Bound
    }

  override def verifiedBinding(forestId: ForestId, uuid: String): Option[VerifiedActorBinding] =
    requireVerifiedBindingsEnabled()
    inRead { conn => readBindingPG(conn, forestId, uuid) }

  /** The M9 takeWork dequeue decision (opt-in `verifiedBindings` only). */
  private enum TakeDecision:
    /** Hand the job out (attempts CAS +1, dispatched). */
    case Dispatch
    /** Terminal cancel (grants/registration lost): Failed/accessRevoked, audited, never
     *  claimable — the SAME outcome as the legacy plantAccessOK-false path. */
    case Cancel
    /** HOLD: a queued job WITHOUT a persisted verified binding is never dispatched and never
     *  cancelled — no state change, no audit. The server binds after verification; the next
     *  dequeue hands it out. */
    case Hold

  private def takeDecisionPG(
      conn: Connection,
      forestId: ForestId,
      uuid: String,
      actor: ActorId,
      workspaceId: WorkspaceId,
      profile: String,
  ): TakeDecision =
    if !verifiedBindings then
      // Legacy dequeue: byte-identical behaviour.
      if plantAccessOK(conn, forestId, actor, workspaceId, profile, lockGrants = true) then TakeDecision.Dispatch
      else TakeDecision.Cancel
    else
      // M9 gate 1: the persisted verified binding (stable server-reserved uuid correlation).
      readBindingPG(conn, forestId, uuid) match
        case None => TakeDecision.Hold
        case Some(b) =>
          // M9 gate 2: ONE authoritative guard evaluation (CreationGuard.evaluateDispatch)
          // with the SAME locked reads plantAccessOK uses, in the SAME order (workspaces
          // FOR SHARE -> membership FOR UPDATE): serialization against committed revokes is
          // unchanged. Config facts (registered workspace/profile, per-actor grant) are
          // evaluated by the guard; the registration row is read only when the config
          // admits it (short-circuit — same as plantAccessOK).
          val workspaceRegistered =
            plantConfig.registeredWorkspaces.contains(workspaceId) &&
              queryOption(conn,
                "SELECT 1 FROM workspaces WHERE forest_id = ? AND workspace_id = ? FOR SHARE",
                st => { st.setString(1, forestId.value); st.setString(2, workspaceId.value) })(
                _.getInt(1)).isDefined
          val membership = loadMembershipForUpdate(conn, forestId, actor, workspaceId)
          CreationGuard.evaluateDispatch(DispatchGuardFacts(
            actor = actor,
            binding = Some(b),
            expectedForest = forestId,
            expectedUuid = uuid,
            membership = membership,
            workspaceRegistered = workspaceRegistered,
            profileRegistered = plantConfig.registeredProfiles.contains(profile),
            profileGranted = plantConfig.profileGrants.get(actor).flatMap(_.get(workspaceId))
              .exists(_.contains(profile)),
          )) match
            case GuardVerdict.Allow => TakeDecision.Dispatch
            case GuardVerdict.Denied(GuardDenial.GrantsLost | GuardDenial.WorkspaceUnavailable |
              GuardDenial.ProfileUnavailable) => TakeDecision.Cancel
            // Defensive hold (binding presence/actor were pre-checked; unreachable by
            // construction): never dispatch, never cancel on an identity doubt.
            case GuardVerdict.Denied(_) => TakeDecision.Hold

  // ---- M3 ingest interpreter (tools/engine/m3-store.md) ---------------------------------
  //
  // `accept` runs in ONE transaction with the M1/M2 lock discipline, taking the forest
  // TOPOLOGY lock FIRST (the SAME `lockTopology` namespace plant/settle/addNode/removeNode/
  // updateSeverity use — ingest is serialized with creation and every other topology mutation).
  // A's pure `RunIngest` runs against indexed single-key SQL reads over the committed state;
  // a `Left` persists NOTHING. A `Right` applies inserts, then ordered enrichments (+ the
  // source-revision bump), node/managed records, the M2 materialization bridge and bounded
  // affected-tree projection maintenance, and advances the head ONCE with one `op='ingest'`
  // journal row + wake-up. Event/node payloads are the canonical ProducerJson text (C §3/§4 —
  // NO Java serialization); telemetry NEVER writes owner/claim_rev/receipts/command audit.

  private def actionFromWire(value: String): ManagedAction = value match
    case "archive" => ManagedAction.Archive
    case "active"  => ManagedAction.Active
    case "delete"  => ManagedAction.Delete
    case other     => throw IllegalArgumentException(s"unknown managed action: $other")

  private def ingestManagedRow(
      conn: Connection,
      forestId: ForestId,
      conversation: ConversationId,
  ): Option[ManagedRecord] =
    queryOption(conn,
      "SELECT action, changed, event_id FROM ingest_managed WHERE forest_id = ? AND conversation_id = ?",
      st => { st.setString(1, forestId.value); st.setString(2, conversation.value) }) { rs =>
      ManagedRecord(
        conversation = conversation,
        action = actionFromWire(rs.getString(1)),
        changed = rs.getDouble(2),
        eventId = Option(rs.getString(3)).map(EventId.apply),
      )
    }

  private def stagedRecordPG(
      conn: Connection,
      forestId: ForestId,
      node: NodeId,
  ): Option[NodeRecord] =
    queryOption(conn,
      "SELECT record FROM ingest_nodes WHERE forest_id = ? AND node_id = ?",
      st => { st.setString(1, forestId.value); st.setString(2, node.value) }) { rs =>
      ProducerJson.decodeNode(rs.getString(1)) match
        case Right(rec) => rec
        // FAIL CLOSED on corruption (m3-store.md §5): a generic error, NEVER the body — the
        // reducer must not treat a corrupt stored record as "new" and overwrite it.
        case Left(_) => throw new SQLException("corrupt staged ingest node record")
    }

  /** QUIET decode for eligibility/guard paths only (never the reducer): corrupt => None =>
   *  fail closed by NOT being eligible. The reducer/materialization paths use the throwing
   *  [[stagedRecordPG]] instead. */
  private def stagedRecordPGQuiet(
      conn: Connection,
      forestId: ForestId,
      node: NodeId,
  ): Option[NodeRecord] =
    queryOption(conn,
      "SELECT record FROM ingest_nodes WHERE forest_id = ? AND node_id = ?",
      st => { st.setString(1, forestId.value); st.setString(2, node.value) }) { rs =>
      ProducerJson.decodeNode(rs.getString(1)).toOption
    }.flatten

  /** The forest of an EXISTING nodes row, if any (node ids are GLOBALLY keyed): materialization
   *  must never overwrite/delete/expose a FOREIGN row. */
  private def nodesRowForestPG(conn: Connection, nodeId: NodeId): Option[ForestId] =
    queryOption(conn, "SELECT forest_id FROM nodes WHERE node_id = ?",
      st => st.setString(1, nodeId.value)) { rs => ForestId(rs.getString(1)) }

  /** The forest of an EXISTING conversations row, if any (conversation ids are GLOBALLY keyed). */
  private def conversationsRowForestPG(
      conn: Connection,
      conversationId: ConversationId,
  ): Option[ForestId] =
    queryOption(conn, "SELECT forest_id FROM conversations WHERE conversation_id = ?",
      st => st.setString(1, conversationId.value)) { rs => ForestId(rs.getString(1)) }

  /**
   * Trusted materialized-legacy eligibility (m3-store.md §4.5): INDEPENDENT of telemetry status
   * (Growing etc.), a canvas conversation is eligible for an authorized Claim iff its SOURCE
   * validates: canonical uuid + a matching conversation clock + an explicitly mapped REGISTERED
   * workspace EQUAL to the row's workspace + active managed state. Corrupt stored text fails
   * closed (NOT eligible). No prefix-only trust; V7 rows never reach this path.
   */
  private def legacyMaterializedCanvasPG(
      conn: Connection,
      forestId: ForestId,
      cid: ConversationId,
  ): Boolean =
    IngestProjection.canvasUuid(NodeId(cid.value)).exists { uuid =>
      val canvasNode = NodeId(cid.value)
      queryOption(conn,
        "SELECT workspace_id FROM conversations WHERE conversation_id = ? AND forest_id = ?",
        st => { st.setString(1, cid.value); st.setString(2, forestId.value) })(
        rs => rs.getString(1)) match
        case None => false
        case Some(rowWs) =>
          val managedActive = !IngestProjection.hidesManaged(
            ingestManagedRow(conn, forestId, ConversationId(uuid)))
          val sourceOk = stagedRecordPGQuiet(conn, forestId, canvasNode).exists { rec =>
            IngestProjection.conversationText(rec).contains(uuid) &&
            IngestProjection.workspaceText(rec)
              .flatMap { raw =>
                if m9Live then Option.when(mirrorWorkspace.contains(raw))(PgStore.MirrorWorkspaceId)
                else IngestProjection.workspaceFromRaw(raw)
              }
              .exists { ws =>
                ws == rowWs &&
                queryOption(conn,
                  "SELECT 1 FROM workspaces WHERE forest_id = ? AND workspace_id = ?",
                  st => { st.setString(1, forestId.value); st.setString(2, ws) })(
                  _.getInt(1)).isDefined
              }
          }
          managedActive && sourceOk
    }

  private def stagedParentOfPG(
      conn: Connection,
      forestId: ForestId,
  ): NodeId => Option[NodeId] =
    n => stagedRecordPG(conn, forestId, n).flatMap(IngestProjection.parentOf)

  /**
   * Resolve a canvas node's materialization workspace (shared decision, m3-store.md §4):
   * canonical uuid + matching conversation clock + explicitly mapped REGISTERED workspace;
   * a RESERVED unconfirmed creation is never materialized (V7 collision rejection); a
   * confirmed creation's workspace is AUTHORITATIVE (telemetry never overwrites grant scope).
   */
  private def canvasWorkspacePG(
      conn: Connection,
      forestId: ForestId,
      node: NodeId,
  ): Option[WorkspaceId] =
    IngestProjection.canvasUuid(node).flatMap { uuid =>
      val creation = queryOption(conn,
        "SELECT forest_id, phase, workspace_id FROM creations WHERE uuid = ?",
        st => st.setString(1, uuid)) { rs =>
        (ForestId(rs.getString(1)), CreationPhase.fromWireKey(rs.getString(2)),
          WorkspaceId(rs.getString(3)))
      }
      creation match
        case Some((cf, phase, ws)) if cf != forestId => None // foreign reservation: fail closed
        case Some((_, phase, ws)) =>
          // [M9] reserved-root workspace agreement: a staged observation that DISAGREES with
          // the reservation (raw workspace text != the configured mirror path) is rejected at
          // EVERY phase — before AND after dispatch (fail closed: no materialization and no
          // visibility while unconfirmed; a materialized row stays hidden via ensureRoot and
          // the mirror reconcile's hidden facts). A record with NO workspace text carries no
          // opinion (the reservation is authoritative). M8/legacy: byte-identical (no check).
          val disagrees = m9Live &&
            stagedRecordPG(conn, forestId, node).exists(rec =>
              IngestProjection.workspaceText(rec).exists(raw => !mirrorWorkspace.contains(raw)))
          if disagrees then None
          else if phase != CreationPhase.Confirmed then None // unconfirmed: never materialized
          else Some(ws)
        case None =>
          stagedRecordPG(conn, forestId, node).flatMap { rec =>
            if !IngestProjection.conversationText(rec).contains(uuid) then None
            else
              mirrorWorkspace match
                case Some(configuredPath) =>
                  // [M8] MIRROR MODE: EXACT equality on the configured absolute path ONLY — no
                  // oak/maple fallback, no alias table, and the path is NEVER the workspace id
                  // (the fixed [[PgStore.MirrorWorkspaceId]] is). The `workspaces` row for the
                  // mirror id must be REGISTERED for this forest (fail closed without it); the
                  // mapping is NEVER an authorization (reads require separate membership_grants).
                  IngestProjection.workspaceText(rec).flatMap { raw =>
                    if raw != configuredPath then None
                    else
                      val registered = queryOption(conn,
                        "SELECT 1 FROM workspaces WHERE forest_id = ? AND workspace_id = ?",
                        st => {
                          st.setString(1, forestId.value); st.setString(2, PgStore.MirrorWorkspaceId)
                        })(_.getInt(1)).isDefined
                      if registered then Some(WorkspaceId(PgStore.MirrorWorkspaceId)) else None
                  }
                case None =>
                  IngestProjection.workspaceText(rec)
                    .flatMap(IngestProjection.workspaceFromRaw)
                    .flatMap { wsName =>
                      val registered = queryOption(conn,
                        "SELECT 1 FROM workspaces WHERE forest_id = ? AND workspace_id = ?",
                        st => { st.setString(1, forestId.value); st.setString(2, wsName) })(
                        _.getInt(1)).isDefined
                      if registered then Some(WorkspaceId(wsName)) else None
                    }
          }
    }

  private def ingestReadsFor(conn: Connection, forestId: ForestId): IngestReads =
    new IngestReads:
      def event(id: EventId): Option[IngestEvent] =
        queryOption(conn,
          "SELECT payload FROM ingest_events WHERE forest_id = ? AND event_id = ?",
          st => { st.setString(1, forestId.value); st.setString(2, id.value) }) { rs =>
          ProducerJson.decodeEvent(rs.getString(1)) match
            case Right(e) => e
            // FAIL CLOSED (m3-store.md §5): generic error, never the body; a corrupt stored
            // event must never be treated as "new" and overwritten.
            case Left(_) => throw new SQLException("corrupt staged ingest event payload")
        }
      def node(node: NodeId): Option[NodeRecord] = stagedRecordPG(conn, forestId, node)
      def managed(conversation: ConversationId): Option[ManagedRecord] =
        ingestManagedRow(conn, forestId, conversation)

  def ingestEvent(forestId: ForestId, id: EventId): Option[IngestEvent] =
    inRead { conn =>
      queryOption(conn,
        "SELECT payload FROM ingest_events WHERE forest_id = ? AND event_id = ?",
        st => { st.setString(1, forestId.value); st.setString(2, id.value) }) { rs =>
        ProducerJson.decodeEvent(rs.getString(1)) match
          case Right(e) => e
          case Left(_) => throw new SQLException("corrupt staged ingest event payload")
      }
    }

  def ingestNode(forestId: ForestId, node: NodeId): Option[NodeRecord] =
    inRead { conn => stagedRecordPG(conn, forestId, node) }

  def ingestManaged(forestId: ForestId, conversation: ConversationId): Option[ManagedRecord] =
    inRead { conn => ingestManagedRow(conn, forestId, conversation) }

  /** Internal: the store-side source-revision counter for a forest (C §7.8 bookkeeping). */
  def ingestSourceRevision(forestId: ForestId): Long =
    inRead { conn =>
      queryOption(conn, "SELECT source_revision FROM ingest_meta WHERE forest_id = ?",
        st => st.setString(1, forestId.value))(_.getLong(1)).getOrElse(0L)
    }

  def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
    inTransaction { conn =>
      // Lock order (m3-store.md §3): the forest TOPOLOGY lock FIRST — serialized with creation
      // and every other topology mutation. Advisory xact-scoped: no leak on Left/rollback.
      lockTopology(conn, forestId)
      val forestExists = queryOption(conn, "SELECT 1 FROM forests WHERE forest_id = ?",
        st => st.setString(1, forestId.value))(_.getInt(1)).isDefined
      if !forestExists then Left(IngestError.UnavailableScope)
      else
        RunIngest(ingestReadsFor(conn, forestId), batch) match
          case Left(err) => Left(err) // persist NOTHING (atomicity is total)
          case Right(result) =>
            persistIngestPG(conn, forestId, result)
            Right(result)
    }

  private def persistIngestPG(conn: Connection, forestId: ForestId, result: IngestResult): Unit =
    // 1. inserts FIRST, then the ordered enrichments (+ the source-revision bump).
    result.insertedEvents.foreach(e => insertIngestEventPG(conn, forestId, e))
    result.enrichedEvents.foreach(en => updateIngestEventPayloadPG(conn, forestId, en.merged))
    if result.enrichedEvents.nonEmpty then
      using(conn.prepareStatement(
        "INSERT INTO ingest_meta (forest_id, source_revision) VALUES (?, 0) " +
          "ON CONFLICT (forest_id) DO NOTHING")) { ps =>
        ps.setString(1, forestId.value)
        ps.executeUpdate()
        ()
      }
      using(conn.prepareStatement(
        "UPDATE ingest_meta SET source_revision = source_revision + ? WHERE forest_id = ?")) { ps =>
        ps.setLong(1, result.enrichedEvents.length.toLong)
        ps.setString(2, forestId.value)
        ps.executeUpdate()
        ()
      }
    // 2. node records (full precision; the M2 projection reads millis out of `born`).
    result.changedNodes.foreach(nc =>
      upsertIngestNodePG(conn, forestId, nc.node, nc.record))
    // 3. managed records (reducer precedence already decided; refused rows are never emitted).
    result.changedManaged.foreach(mc => upsertIngestManagedPG(conn, forestId, mc.record))
    // 4. materialization + 5. bounded projection + 6. journal/head — ONLY when the batch
    //    actually changed something (an exact-duplicate batch carries empty result lists and
    //    advances NOTHING).
    val changed = result.insertedEvents.nonEmpty || result.enrichedEvents.nonEmpty ||
      result.changedNodes.nonEmpty || result.changedManaged.nonEmpty
    if changed then
      val (seeds, materialized, activitySeeds) = materializeIngestPG(conn, forestId, result)
      mirrorWorkspace match
        case Some(_) =>
          // [M8] MIRROR MODE: the bounded private post-pass reconciles the staged canonical
          // Canvas parent edges onto the projected nodes (M2 nodes + node_flat ACTUALLY NEST),
          // verifying cycle/depth BEFORE any write, then the FULL projection rebuild runs —
          // mirror-ONLY (the default incremental refresh below is UNTOUCHED for legacy mode).
          mirrorReconcilePG(conn, forestId)
          ProjectionOps.rebuild(conn, forestId.value)
        case None =>
          // Bounded affected-TREE refresh (structural seeds: resolved roots of every touched/
          // affected node, old AND new trees of reparents), then latest_activity maintenance for
          // history-only event nodes (incl. their ancestors) — one set-based statement, no full scan.
          ProjectionOps.refreshAfterIngest(conn, forestId.value, seeds)
          ProjectionOps.refreshEventActivity(conn, forestId.value, activitySeeds)
      // Deterministic conservative-refresh hint: the code-point-smallest conversation
      // MATERIALIZED/SYNCED/HIDDEN by this batch — NEVER a pending reservation or an
      // unmaterialized canvas id, never an authorization (m3-store.md §3).
      val journalConv = materialized.toList.sortBy(_.value).headOption.getOrElse(ConversationId(""))
      val newHead = updateHead(conn, forestId)
      using(conn.prepareStatement(
        """INSERT INTO journal
          | (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
          | VALUES (?, ?, 'ingest', 0, 0, NULL, ?)""".stripMargin)) { ps =>
        ps.setString(1, forestId.value)
        ps.setString(2, journalConv.value)
        ps.setLong(3, newHead)
        ps.executeUpdate()
        ()
      }
      notifyJournal(conn, forestId)

  private def insertIngestEventPG(
      conn: Connection,
      forestId: ForestId,
      e: IngestEvent,
  ): Unit =
    // PLAIN INSERT (m3-store.md §5): the reducer already established the event as NEW under the
    // serialized topology lock — `ON CONFLICT DO NOTHING` here would MASK a conflict instead of
    // failing the transaction closed.
    using(conn.prepareStatement(
      """INSERT INTO ingest_events (forest_id, event_id, node_id, source_time, kind, payload)
        | VALUES (?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, forestId.value)
      ps.setString(2, e.id.value)
      ps.setString(3, e.node.value)
      ps.setDouble(4, e.t)
      ps.setString(5, IngestProjection.wireKind(e.kind))
      ps.setString(6, ProducerJson.encodeEvent(e))
      ps.executeUpdate()
      ()
    }

  private def updateIngestEventPayloadPG(
      conn: Connection,
      forestId: ForestId,
      e: IngestEvent,
  ): Unit =
    using(conn.prepareStatement(
      """UPDATE ingest_events
        | SET payload = ?, source_time = ?, kind = ?
        | WHERE forest_id = ? AND event_id = ?""".stripMargin)) { ps =>
      ps.setString(1, ProducerJson.encodeEvent(e))
      ps.setDouble(2, e.t)
      ps.setString(3, IngestProjection.wireKind(e.kind))
      ps.setString(4, forestId.value)
      ps.setString(5, e.id.value)
      ps.executeUpdate()
      ()
    }

  private def upsertIngestNodePG(
      conn: Connection,
      forestId: ForestId,
      node: NodeId,
      record: NodeRecord,
  ): Unit =
    val parentId = IngestProjection.parentOf(record).map(_.value).orNull
    using(conn.prepareStatement(
      """INSERT INTO ingest_nodes (forest_id, node_id, parent_id, record)
        | VALUES (?, ?, ?, ?)
        | ON CONFLICT (forest_id, node_id) DO UPDATE SET
        |   parent_id = EXCLUDED.parent_id, record = EXCLUDED.record""".stripMargin)) { ps =>
      ps.setString(1, forestId.value)
      ps.setString(2, node.value)
      ps.setString(3, parentId)
      ps.setString(4, ProducerJson.encodeNode(record))
      ps.executeUpdate()
      ()
    }

  private def upsertIngestManagedPG(
      conn: Connection,
      forestId: ForestId,
      record: ManagedRecord,
  ): Unit =
    using(conn.prepareStatement(
      """INSERT INTO ingest_managed (forest_id, conversation_id, action, changed, event_id)
        | VALUES (?, ?, ?, ?, ?)
        | ON CONFLICT (forest_id, conversation_id) DO UPDATE SET
        |   action = EXCLUDED.action, changed = EXCLUDED.changed, event_id = EXCLUDED.event_id""".stripMargin)) { ps =>
      ps.setString(1, forestId.value)
      ps.setString(2, record.conversation.value)
      ps.setString(3, IngestProjection.actionWire(record.action))
      ps.setDouble(4, record.changed)
      record.eventId match
        case Some(id) => ps.setString(5, id.value)
        case None     => ps.setNull(5, Types.VARCHAR)
      ps.executeUpdate()
      ()
    }

  /** One bounded-safe `node_events` bridge row: INSERT or (on replay enrichment) UPDATE — the
   *  partial unique index on (node_id, ingest_event_id) guarantees exactly one row per event
   *  ("no duplicate on enrichment"). */
  private def bridgeHistoryRowPG(
      conn: Connection,
      node: NodeId,
      e: IngestEvent,
  ): Unit =
    using(conn.prepareStatement(
      """INSERT INTO node_events (node_id, source_time, kind, data, ingest_event_id)
        | VALUES (?, ?, ?, ?, ?)
        | ON CONFLICT (node_id, ingest_event_id) WHERE ingest_event_id IS NOT NULL
        | DO UPDATE SET kind = EXCLUDED.kind, source_time = EXCLUDED.source_time,
        |   data = EXCLUDED.data""".stripMargin)) { ps =>
      ps.setString(1, node.value)
      ps.setLong(2, IngestProjection.millisOf(e.t))
      ps.setString(3, IngestProjection.wireKind(e.kind))
      ps.setString(4, IngestProjection.publicEventData(e))
      ps.setString(5, e.id.value)
      ps.executeUpdate()
      ()
    }

  /** The affected-descendant closure (m3-store.md §4.3): the seed runs PLUS their staged
   *  descendants via (forest_id, parent_id) edges (fixpoint, UNION-deduplicated), STOPPING at
   *  nested Canvas nodes (independent roots). Canvas ids are excluded — the canvas pass owns
   *  them. This re-evaluates children that arrived BEFORE their parent link (touchedNodeIds
   *  alone would miss them) and descendants of a reparented/detached run. */
  private def affectedClosurePG(
      conn: Connection,
      forestId: ForestId,
      seeds: List[NodeId],
  ): Set[NodeId] =
    if seeds.isEmpty then Set.empty
    else
      // Seeded from ALL touched nodes — canvas roots INCLUDED, so a LATE root arriving alone
      // still pulls in children staged before it (R2). The recursion STOPS at other Canvas
      // nodes (independent roots) and is depth-bounded (IngestProjection.MaxClosureDepth).
      queryList(conn,
        """WITH RECURSIVE aff(node_id, depth) AS (
          |    SELECT unnest(?::text[]), 0
          |    UNION ALL
          |    SELECT n.node_id, a.depth + 1
          |    FROM ingest_nodes n JOIN aff a ON n.parent_id = a.node_id
          |    WHERE n.forest_id = ? AND n.node_id NOT LIKE 'canvas:%' AND a.depth < ?
          |  )
          |SELECT DISTINCT node_id FROM aff WHERE node_id NOT LIKE 'canvas:%'""".stripMargin,
        st => {
          st.setArray(1, conn.createArrayOf("text",
            seeds.map(_.value).toArray.asInstanceOf[Array[Object]]))
          st.setString(2, forestId.value)
          st.setInt(3, IngestProjection.MaxClosureDepth)
        })(rs => NodeId(rs.getString(1))).toSet

  /** Stored ingest events for one node, stable (source_time, event_id) order; a corrupt stored
   *  payload THROWS (generic message, fail closed — m3-store.md §5). */
  private def storedEventsPG(
      conn: Connection,
      forestId: ForestId,
      node: NodeId,
  ): List[IngestEvent] =
    queryList(conn,
      """SELECT payload FROM ingest_events
        | WHERE forest_id = ? AND node_id = ?
        | ORDER BY source_time, event_id""".stripMargin, st => {
      st.setString(1, forestId.value)
      st.setString(2, node.value)
    }) { rs =>
      ProducerJson.decodeEvent(rs.getString(1)) match
        case Right(e) => e
        case Left(_) => throw new SQLException("corrupt staged ingest event payload")
    }

  /**
   * The M2 materialization bridge (m3-store.md §4). ONE coherent pass per changed batch:
   *  1. affected descendant closure (touched runs + staged descendants via parent edges,
   *     stopping at nested Canvas);
   *  2. canvas pass — touched roots materialized/synced, or FAIL-CLOSED hidden when their
   *     winning facts broke (old workspace preserved; V7 authority never downgraded);
   *  3. run pass — every affected run re-resolves its chain and projects ROOT DOWN with the
   *     correct parent direction; unresolvable runs are UNPROJECTED safely (bridge history
   *     only) and restored with backfill when a valid parent arrives later;
   *  4. bridge — one deduplicated row per (node, event) for nodes projected IN THIS FOREST
   *     (history-only events included; never a new node for an unattached event).
   * Scope rule: node/conversation ids are GLOBALLY keyed — every row check is forest-scoped; a
   * FOREIGN or conflicting row is never overwritten, deleted or exposed. Existing rows are
   * synced in status/visibility/parent ONLY: owner and claim revision are NEVER written, birth
   * is never rewritten. Returns (projection seeds, materialized conversations for the journal
   * hint, latest_activity maintenance seeds).
   */
  /** Root materialization outcome (m3-store.md §4; R2 corrections).
   *  `Foreign` and `Unmaterializable` are DISTINCT: a foreign root forbids ANY further write for
   *  the root or its descendants, while an unmaterializable root (pending reservation etc.) only
   *  permits unprojecting OUR OWN stale rows (staged ingest rows always remain). */
  private enum IngestRootState:
    case Foreign
    case Unmaterializable
    case Ready(workspaceId: WorkspaceId, hidden: Boolean)

  private def materializeIngestPG(
      conn: Connection,
      forestId: ForestId,
      result: IngestResult,
  ): (List[NodeId], Set[ConversationId], List[NodeId]) =
    val seeds = mutable.Buffer.empty[NodeId]
    val materialized = mutable.Set.empty[ConversationId]
    val projectedNow = mutable.Set.empty[NodeId]
    val unprojected = mutable.Buffer.empty[NodeId]
    val activitySeeds = mutable.Set.empty[NodeId]
    val isCanvas = (n: NodeId) => n.value.startsWith(IngestProjection.CanvasPrefix)

    /** Hide the root conversation + root nodes row (fail-closed); bookkeeping for the journal
     *  hint. Owner, claim rev and the workspace row are NEVER touched. */
    def hideRootPG(cid: ConversationId, n: NodeId): Unit =
      using(conn.prepareStatement(
        "UPDATE conversations SET hidden = TRUE " +
          "WHERE conversation_id = ? AND forest_id = ?")) { ps =>
        ps.setString(1, cid.value)
        ps.setString(2, forestId.value)
        ps.executeUpdate()
        ()
      }
      using(conn.prepareStatement(
        "UPDATE nodes SET hidden = TRUE WHERE forest_id = ? AND node_id = ?")) { ps =>
        ps.setString(1, forestId.value)
        ps.setString(2, n.value)
        ps.executeUpdate()
        ()
      }
      materialized += cid
      seeds += n

    /**
     * Ensure a canvas root is materialized (m3-store.md §4; R2).
     * Managed records are keyed by the BARE uuid (the reducer's conversation key) — NEVER the
     * `canvas:` node string. A FOREIGN conversation or nodes row (global ids owned by another
     * forest) RETURNS `Foreign` BEFORE any write: NOTHING is written for the root or its
     * descendants. A winning workspace change to a DIFFERENT registered workspace (e.g.
     * oak -> maple) fails closed: the OLD scope is hidden (old workspace + owner/claim rev
     * preserved) until matching facts return — the scope is never silently switched, and a
     * hidden conversation leaks neither history nor claimability. V7 authority is never
     * downgraded.
     */
    def ensureRoot(n: NodeId): IngestRootState =
      val cid = ConversationId(n.value)
      val bareConv = IngestProjection.canvasUuid(n).map(ConversationId.apply)
      // Foreign-scoped pre-checks (ONE read each, reused below): a FOREIGN conversation OR nodes
      // row aborts with NO writes at all for this root or its descendants (R2).
      val convForest = conversationsRowForestPG(conn, cid)
      val nodeForest = nodesRowForestPG(conn, n)
      if convForest.exists(_ != forestId) || nodeForest.exists(_ != forestId) then
        IngestRootState.Foreign
      else
        val rec = stagedRecordPG(conn, forestId, n).getOrElse(NodeRecord(0.0, Map.empty))
        val managedRec = bareConv.flatMap(c => ingestManagedRow(conn, forestId, c))
        val hidden = IngestProjection.hidesManaged(managedRec)
        val archived = managedRec.exists(m =>
          m.action == ManagedAction.Archive || m.action == ManagedAction.Delete)
        // M4 management state is AUTHORITATIVE for visibility while present (m4-pg.md;
        // M4-D2 archive parity with the M3 managed archive):
        //   deleted  — terminal tombstone: hidden + archived FORCED; a NEW ingest batch can
        //              NEVER un-hide it (owner_id/claim_rev are preserved on the row and are
        //              never written here);
        //   archived — archived FORCED TRUE (telemetry never silently un-does an explicit
        //              management action); hidden follows the managed precedence (the M4
        //              archive's own ingest record hides the row — M3 parity — and a strictly
        //              NEWER observer 'active' record may still supersede on the next sync).
        //              The owner keeps the SCOPED MyClaims / Release / manage exceptions via
        //              the trusted Archive record while the row stays hidden.
        // The fail-closed SECURITY hides below (workspace change / unregistered source) still
        // win over the archived override — registration loss is never overridden by telemetry.
        val m4State = managedStateRowPG(conn, cid)
        val (hiddenFinal, archivedFinal) = m4State match
          case Some(ManageState.Deleted)  => (true, true)
          case Some(ManageState.Archived) => (hidden, true)
          case _                          => (hidden, archived)
        val status = IngestProjection.statusForState(IngestProjection.stateText(rec))
        // The EXISTING authoritative workspace is read ONCE and compared EXPLICITLY (R2).
        val existingWs: Option[WorkspaceId] =
          if convForest.isDefined then
            queryOption(conn,
              "SELECT workspace_id FROM conversations WHERE conversation_id = ? AND forest_id = ?",
              st => { st.setString(1, cid.value); st.setString(2, forestId.value) })(
              rs => WorkspaceId(rs.getString(1)))
          else None
        canvasWorkspacePG(conn, forestId, n) match
          case Some(ws) =>
            existingWs match
              case Some(oldWs) if oldWs != ws =>
                // authoritative workspace CHANGED to another registered workspace: fail closed —
                // hide the OLD scope; the old workspace row + owner/rev stay untouched.
                hideRootPG(cid, n)
                IngestRootState.Ready(oldWs, true)
              case _ =>
                if !convForest.isDefined && m4State.isDefined then
                  // orphan M4 management state with NO conversation row: fail closed — a
                  // managed conversation is never materialized visible by telemetry alone.
                  return IngestRootState.Unmaterializable
                if convForest.isDefined then
                  // sync ONLY status/visibility — owner_id and claim_rev are NEVER written.
                  using(conn.prepareStatement(
                    "UPDATE conversations SET status = ?, archived = ?, hidden = ? " +
                      "WHERE conversation_id = ? AND forest_id = ?")) { ps =>
                    ps.setString(1, status.toString)
                    ps.setBoolean(2, archivedFinal)
                    ps.setBoolean(3, hiddenFinal)
                    ps.setString(4, cid.value)
                    ps.setString(5, forestId.value)
                    ps.executeUpdate()
                    ()
                  }
                else
                  // Legacy materialization: owner NULL, rev 0. The V7 pre-reservation trigger is
                  // the backstop; reserved unconfirmed uuids never reach here.
                  using(conn.prepareStatement(
                    """INSERT INTO conversations
                      | (conversation_id, forest_id, workspace_id, status, archived, hidden,
                      |  owner_id, claim_rev)
                      | VALUES (?, ?, ?, ?, ?, ?, NULL, 0)""".stripMargin)) { ps =>
                    ps.setString(1, cid.value)
                    ps.setString(2, forestId.value)
                    ps.setString(3, ws.value)
                    ps.setString(4, status.toString)
                    ps.setBoolean(5, archivedFinal)
                    ps.setBoolean(6, hiddenFinal)
                    ps.executeUpdate()
                    ()
                  }
                if nodeForest.isDefined then
                  // [M8] MIRROR MODE: the previous batch's reconcile may have left this row
                  // kind='Run' with a parent (nested); resetting parent to NULL alone would
                  // violate nodes_run_has_parent, so the mirror reset ALSO restores kind='Root'
                  // in the SAME statement (reconcile re-nests later in this same transaction).
                  // Legacy mode is byte-identical (the row is always kind='Root' there).
                  val resetSql =
                    if mirrorWorkspace.isDefined then
                      "UPDATE nodes SET workspace_id = ?, conversation_id = ?, kind = 'Root', " +
                        "parent_id = NULL, status = ?, archived = ?, hidden = ? " +
                        "WHERE forest_id = ? AND node_id = ?"
                    else
                      "UPDATE nodes SET workspace_id = ?, conversation_id = ?, parent_id = NULL, " +
                        "status = ?, archived = ?, hidden = ? WHERE forest_id = ? AND node_id = ?"
                  using(conn.prepareStatement(resetSql)) { ps =>
                    ps.setString(1, ws.value)
                    ps.setString(2, cid.value)
                    ps.setString(3, status.toString)
                    ps.setBoolean(4, archivedFinal)
                    ps.setBoolean(5, hiddenFinal)
                    ps.setString(6, forestId.value)
                    ps.setString(7, n.value)
                    ps.executeUpdate()
                    ()
                  }
                else
                  using(conn.prepareStatement(
                    """INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind,
                                         | parent_id, status, archived, hidden, birth, severity)
                      | VALUES (?, ?, ?, ?, 'Root', NULL, ?, ?, ?, ?, 0)""".stripMargin)) { ps =>
                    ps.setString(1, n.value)
                    ps.setString(2, forestId.value)
                    ps.setString(3, ws.value)
                    ps.setString(4, cid.value)
                    ps.setString(5, status.toString)
                    ps.setBoolean(6, archivedFinal)
                    ps.setBoolean(7, hiddenFinal)
                    ps.setLong(8, IngestProjection.millisOf(rec.born))
                    ps.executeUpdate()
                    ()
                  }
                  projectedNow += n
                materialized += cid
                seeds += n
                IngestRootState.Ready(ws, hiddenFinal)
          case None =>
            existingWs match
              case Some(oldWs) =>
                // fail closed: hide until matching registered facts are restored (old ws kept).
                hideRootPG(cid, n)
                IngestRootState.Ready(oldWs, true)
              case None => IngestRootState.Unmaterializable

    /** Project one chain member (never the root — [[ensureRoot]] owns it). Birth is NEVER
     *  rewritten; owner/claim state is never touched by telemetry. */
    def projectMemberPG(
        n: NodeId,
        ws: WorkspaceId,
        cid: ConversationId,
        parentId: NodeId,
        hidden: Boolean,
    ): Unit =
      val rec = stagedRecordPG(conn, forestId, n).getOrElse(NodeRecord(0.0, Map.empty))
      val status = IngestProjection.statusForState(IngestProjection.stateText(rec))
      nodesRowForestPG(conn, n) match
        case Some(other) if other != forestId => () // FOREIGN row: never overwrite
        case Some(_) =>
          using(conn.prepareStatement(
            "UPDATE nodes SET workspace_id = ?, conversation_id = ?, parent_id = ?, " +
              "status = ?, hidden = ? WHERE forest_id = ? AND node_id = ?")) { ps =>
            ps.setString(1, ws.value)
            ps.setString(2, cid.value)
            ps.setString(3, parentId.value)
            ps.setString(4, status.toString)
            ps.setBoolean(5, hidden)
            ps.setString(6, forestId.value)
            ps.setString(7, n.value)
            ps.executeUpdate()
            ()
          }
        case None =>
          using(conn.prepareStatement(
            """INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind,
                                 | parent_id, status, archived, hidden, birth, severity)
              | VALUES (?, ?, ?, ?, 'Run', ?, ?, FALSE, ?, ?, 0)""".stripMargin)) { ps =>
            ps.setString(1, n.value)
            ps.setString(2, forestId.value)
            ps.setString(3, ws.value)
            ps.setString(4, cid.value)
            ps.setString(5, parentId.value)
            ps.setString(6, status.toString)
            ps.setBoolean(7, hidden)
            ps.setLong(8, IngestProjection.millisOf(rec.born))
            ps.executeUpdate()
            ()
          }
          projectedNow += n
      seeds += n

    def unproject(n: NodeId): Unit =
      nodesRowForestPG(conn, n) match
        case Some(f) if f == forestId =>
          using(conn.prepareStatement(
            "DELETE FROM nodes WHERE forest_id = ? AND node_id = ?")) { ps =>
            ps.setString(1, forestId.value)
            ps.setString(2, n.value)
            ps.executeUpdate()
            ()
          }
          if !unprojected.contains(n) then unprojected += n
        case _ => () // absent or FOREIGN: never touch

    // ---- 1. affected descendant closure: seeded from ALL touched nodes (canvas roots
    // INCLUDED — a late root arriving alone still pulls in children staged before it) plus every
    // staged descendant via parent edges; stops at other Canvas; depth-bounded.
    val affected = affectedClosurePG(conn, forestId, result.touchedNodeIds.toList)

    // ---- 2. canvas pass: touched roots (deterministic code-point order).
    result.touchedNodeIds.filter(isCanvas).sortBy(_.value).foreach(n => ensureRoot(n))

    // ---- 3. run pass: EVERY affected run re-resolves its chain and projects ROOT DOWN. The
    // chain is [child, ..., root]: reversed, idx 0 is the ROOT (no parent — ensured above) and
    // every later member's parent is the element CLOSER TO THE ROOT (idx-1 reversed). ensureRoot
    // results are MEMOIZED per root (one query set per canvas node per pass — no duplicated
    // shape/checks for runs sharing a root).
    val rootCache = mutable.Map.empty[NodeId, IngestRootState]
    def ensureRootCached(n: NodeId): IngestRootState =
      rootCache.getOrElseUpdate(n, ensureRoot(n))
    affected.toList.sortBy(_.value).foreach { n =>
      // OLD root seed BEFORE any move (reparent maintenance: the old tree's aggregates change).
      nodesRowForestPG(conn, n).foreach { f =>
        if f == forestId then
          ProjectionOps.resolveRoot(conn, forestId.value, n).foreach(seeds += _)
      }
      IngestProjection.canvasChain(n, stagedParentOfPG(conn, forestId)) match
        case None =>
          // unresolved chain (orphan / missing / corrupt / no canvas ancestor): unproject our
          // own stale rows only; a later valid parent restores + backfills.
          unproject(n)
        case Some(chain) => ensureRootCached(chain.last) match
          case IngestRootState.Ready(ws, rootHidden) =>
            val cid = ConversationId(chain.last.value)
            val rootDown = chain.reverse
            rootDown.zipWithIndex.foreach { case (member, idx) =>
              if idx > 0 then projectMemberPG(member, ws, cid, rootDown(idx - 1), rootHidden)
            }
          case IngestRootState.Unmaterializable =>
            // root never materializable (e.g. pending V7 reservation): our OWN stale rows only.
            unproject(n)
          case IngestRootState.Foreign =>
            // FOREIGN root (global id owned by another forest): write NOTHING for the root or
            // its descendants — never touched, never exposed, never claimed.
            ()
    }

    // ---- 4. unprojection cleanup: flat membership + BRIDGE history rows ONLY (safely scoped;
    // unrelated rows are preserved).
    unprojected.toList.distinct.sortBy(_.value).foreach { n =>
      using(conn.prepareStatement(
        "DELETE FROM node_flat WHERE forest_id = ? AND node_id = ?")) { ps =>
        ps.setString(1, forestId.value)
        ps.setString(2, n.value)
        ps.executeUpdate()
        ()
      }
      using(conn.prepareStatement(
        "DELETE FROM node_events WHERE node_id = ? AND ingest_event_id IS NOT NULL")) { ps =>
        ps.setString(1, n.value)
        ps.executeUpdate()
        ()
      }
    }

    // ---- 5. node_events bridge: backfill newly/re-projected nodes from their stored events
    // (stable order, throw-on-corrupt), upsert the batch's inserted + enriched events on nodes
    // projected IN THIS FOREST (history-only events included; never a new node for an
    // unattached event). One row per (node, event); enrichment UPDATES, never duplicates.
    projectedNow.toList.sortBy(_.value).foreach { n =>
      storedEventsPG(conn, forestId, n).foreach(e => bridgeHistoryRowPG(conn, n, e))
    }
    (result.insertedEvents ++ result.enrichedEvents.map(_.merged))
      .sortBy(e => (e.node.value, e.t, e.id.value))
      .foreach { e =>
        nodesRowForestPG(conn, e.node).foreach { f =>
          if f == forestId then
            bridgeHistoryRowPG(conn, e.node, e)
            activitySeeds += e.node
        }
      }
    (seeds.toList.distinct, materialized.toSet, activitySeeds.toList)

  // ---- [M8-LIVE-READ-ONLY-FOREST] lane C: private mirror reconciliation ----------------------
  //
  // MIRROR MODE ONLY (mirrorWorkspace.isDefined): M2 nodes and node_flat MUST ACTUALLY NEST. The
  // existing materialization builds roots/runs first (ensureRoot resets every touched canvas row
  // to kind='Root'/parent NULL in the same statement — see resetSql — so the V2 kind/parent CHECKs
  // stay valid even when a previous batch's reconcile left the row kind='Run' nested); this
  // post-pass then reconciles the staged CANVAS parent edges onto the projected nodes IN THE SAME
  // TRANSACTION, BEFORE the projection refresh:
  //   * the winning edge is the record's Parent clock (IngestProjection.parentOf) of a canvas
  //     node; a canvas node whose winning parent is a staged, projected, valid canvas node NESTS:
  //     kind='Run', parent_id=<parent canvas node>, conversation_id stays its OWN canvas:<uuid>;
  //   * non-Canvas children (runs) inherit the NEAREST conversation as existing (unchanged);
  //   * only a parentless canvas node is a Root (kind='Root', parent_id NULL);
  //   * unresolved parents (parent not staged/projected YET — late parents) and bad parents
  //     (non-canonical, foreign, missing/corrupt staging, cycle, over-depth) QUARANTINE: the node
  //     AND its whole projected subtree stay hidden (nodes + conversations rows), never promoted;
  //     they RECOVER when the parent arrives (the pass re-runs on every changed batch);
  //   * cycle/depth bounds are verified BEFORE any write (fail closed to quarantine);
  //   * the pass is PURELY BOUNDED (MirrorNodeBound staged canvas nodes — exceeding it fails the
  //     batch closed, never silently truncates; MirrorMaxDepth chain depth) and NO full scan runs
  //     in the default store: the full ProjectionOps.rebuild is mirror-ONLY and the default
  //     incremental refresh is untouched.
  // The claim scope is UNCHANGED (claims/owner/rev stay conversation-level exactly as before);
  // navigation links use WindowNode.conversationId (each node's own conversation) separately.

  /** [M8] Mirror post-pass input bound: at most this many STAGED canvas nodes are ever examined
   *  per pass; exceeding it fails the batch closed (the pass never silently truncates). */
  private val MirrorNodeBound: Int = 4096

  /** [M8] Mirror chain-depth bound — MIRROR NESTING DEPTH IS CAPPED AT 64 (C2 correction): the
   *  bounded upward walks, the quarantine-subtree CTE and the descendant hidden-propagation CTE
   *  all feed THIS bound; a deeper chain fails closed (quarantine), never promoted. */
  private val MirrorMaxDepth: Int = 64

  /** [M8] Mirror verdict of ONE projected canvas node — computed for ALL projected canvas nodes
   *  BEFORE any write (cycle/depth verified first). */
  private enum MirrorVerdict:
    /** Parentless (or the chain's top): kind='Root', parent_id NULL. */
    case Top
    /** Valid nested edge to this parent canvas node: kind='Run', parent_id=<parent>. */
    case Nested(parent: NodeId)
    /** Unresolved/bad parent: hidden with descendants, never promoted, recovers on arrival. */
    case Quarantined

  /** [M8] The mirror reconciliation post-pass (mirror mode ONLY; called inside the accepting
   *  transaction after materialization, before the rebuild). See the section contract above. */
  private def mirrorReconcilePG(conn: Connection, forestId: ForestId): Unit =
    // 1. Bounded load of ALL staged canvas nodes — winning edges INCLUDING late parents (the
    //    pass is NOT limited to the batch's touched nodes). A corrupt stored record decodes to
    //    NO edge: the node (and every child chaining through it) quarantines — corruption is
    //    never mistaken for "no parent" (fail closed).
    val staged = queryList(conn,
      s"""SELECT node_id, record FROM ingest_nodes
         | WHERE forest_id = ? AND node_id LIKE 'canvas:%'
         | LIMIT ${MirrorNodeBound + 1}""".stripMargin,
      st => st.setString(1, forestId.value)) { rs =>
      (NodeId(rs.getString(1)), ProducerJson.decodeNode(rs.getString(2)))
    }
    if staged.size > MirrorNodeBound then
      throw new SQLException("mirror staged hierarchy bound exceeded")
    val edges: Map[NodeId, Option[NodeId]] = staged.flatMap {
      case (n, Right(rec)) => Some(n -> IngestProjection.parentOf(rec))
      case _               => None // corrupt staging: absent from the edge map => quarantined
    }.toMap

    // 2. The projected canvas nodes of THIS forest (foreign/global-id rows of other forests are
    //    excluded by the forest scoping; they are never touched).
    val projected = queryList(conn,
      s"""SELECT node_id FROM nodes
         | WHERE forest_id = ? AND node_id LIKE 'canvas:%'
         | LIMIT ${MirrorNodeBound + 1}""".stripMargin,
      st => st.setString(1, forestId.value)) { rs => NodeId(rs.getString(1)) }.toSet
    if projected.size > MirrorNodeBound then
      throw new SQLException("mirror projected hierarchy bound exceeded")
    if projected.isEmpty then return

    // 3. Classify EVERY projected canvas node — bounded upward walks, cycle/depth checked
    //    BEFORE any write happens.
    val isCanonicalCanvas = (n: NodeId) => IngestProjection.canvasUuid(n).isDefined
    // [M9] RESERVED-ROOT FACTS — ONE batched query (the C2 no-per-node-call rule): a projected
    // canvas node whose uuid holds a creations row is a RESERVED root. Two corrections, both
    // M9-only (M8/legacy keep the exact fail-closed verdicts below):
    //   * a CONFIRMED reservation WITHOUT its own staged observation is a VALID TOP — the
    //     reservation+confirmation are authoritative, so an unrelated batch arriving before the
    //     creation's own staged observation must NEVER quarantine a just-confirmed creation;
    //   * a reserved root is PARENTLESS by reservation: a staged PARENT edge is a parent
    //     mismatch — rejected (quarantined) before AND after dispatch, fail closed. A confirmed
    //     reservation is ALSO a valid nesting parent even without its own staged record.
    val (confirmedRoots, reservedRoots): (Set[NodeId], Set[NodeId]) =
      if !m9Live then (Set.empty, Set.empty)
      else
        val uuids = projected.toList.flatMap(IngestProjection.canvasUuid).distinct
        if uuids.isEmpty then (Set.empty, Set.empty)
        else
          val phaseByUuid: Map[String, String] = queryList(conn,
            "SELECT uuid, phase FROM creations WHERE forest_id = ? AND uuid = ANY(?)",
            st => {
              st.setString(1, forestId.value)
              st.setArray(2, conn.createArrayOf("text",
                uuids.toArray.asInstanceOf[Array[Object]]))
            })(rs => (rs.getString(1), rs.getString(2))).toMap
          val confirmed = projected.filter(n =>
            IngestProjection.canvasUuid(n).exists(u => phaseByUuid.get(u).contains("confirmed")))
          val reserved = projected.filter(n =>
            IngestProjection.canvasUuid(n).exists(phaseByUuid.contains))
          (confirmed.toSet, reserved.toSet)
    def classify(n: NodeId): MirrorVerdict =
      edges.get(n) match
        case None =>
          // [M9] a confirmed reservation without its own staged observation is a valid top;
          // every other missing-staging case stays quarantined (fail closed, unchanged).
          if confirmedRoots.contains(n) then MirrorVerdict.Top else MirrorVerdict.Quarantined
        case Some(edge) =>
          // [M9] a reserved root with a staged parent edge is a parent mismatch: rejected.
          if reservedRoots.contains(n) && edge.isDefined then MirrorVerdict.Quarantined
          else
            edge match
              case None => MirrorVerdict.Top // parentless: the only Root case
              case Some(p) =>
                if !isCanonicalCanvas(p) then MirrorVerdict.Quarantined // non-canonical parent: bad
                else if !(edges.contains(p) || confirmedRoots.contains(p)) || !projected.contains(p) then
                  MirrorVerdict.Quarantined
                else
                  // Bounded upward walk from p: every ancestor must be staged, projected and
                  // valid; a repeat (cycle) or the depth bound fails closed; reaching a
                  // parentless ancestor makes p a valid nesting parent. [M9] a confirmed
                  // reservation is a valid parentless ancestor even without its own staged
                  // record (it is parentless by reservation).
                  val visited = mutable.Set.empty[NodeId]
                  var cur: Option[NodeId] = Some(p)
                  var depth = 1
                  var ok = true
                  var found = false
                  while ok && cur.isDefined && !found do
                    val c = cur.get
                    if visited.contains(c) then ok = false
                    else if depth > MirrorMaxDepth then ok = false
                    else
                      visited += c
                      if !(edges.contains(c) || confirmedRoots.contains(c)) || !projected.contains(c) then ok = false
                      else if confirmedRoots.contains(c) then
                        if edges.get(c).flatten.isDefined then ok = false else found = true
                      else
                        edges(c) match
                          case None => found = true
                          case Some(gp) => depth += 1; cur = Some(gp)
                  if ok && found then MirrorVerdict.Nested(p) else MirrorVerdict.Quarantined

    val verdicts: List[(NodeId, MirrorVerdict)] =
      projected.toList.sortBy(_.value).map(n => n -> classify(n))
    val quarantined =
      verdicts.collect { case (n, MirrorVerdict.Quarantined) => n }.sortBy(_.value)
    val valid = verdicts.collect {
      case (n, MirrorVerdict.Top)       => (n, MirrorVerdict.Top)
      case (n, MirrorVerdict.Nested(p)) => (n, MirrorVerdict.Nested(p))
    }.sortBy(_._1.value)

    // 4. QUARANTINE writes (all verdicts are already decided — nothing is promoted while a
    //    parent is unresolved/bad): the quarantined canvas nodes + EVERY projected descendant
    //    (runs + nested canvases) stay hidden on `nodes`, and the conversations of the subtree
    //    stay hidden (history/resolve fail closed too). Depth-bounded like the existing closure.
    if quarantined.nonEmpty then
      val subtree = queryList(conn,
        """WITH RECURSIVE sub(node_id, depth) AS (
          |    SELECT unnest(?::text[]), 0
          |    UNION ALL
          |    SELECT c.node_id, sub.depth + 1
          |    FROM nodes c JOIN sub ON c.parent_id = sub.node_id
          |    WHERE c.forest_id = ? AND sub.depth < ?
          |  )
          |SELECT DISTINCT node_id FROM sub""".stripMargin,
        st => {
          st.setArray(1, conn.createArrayOf("text",
            quarantined.map(_.value).toArray.asInstanceOf[Array[Object]]))
          st.setString(2, forestId.value)
          st.setInt(3, MirrorMaxDepth)
        })(rs => rs.getString(1))
      val subtreeArr = subtree.toArray.asInstanceOf[Array[Object]]
      using(conn.prepareStatement(
        "UPDATE nodes SET hidden = TRUE WHERE forest_id = ? AND node_id = ANY(?)")) { ps =>
        ps.setString(1, forestId.value)
        ps.setArray(2, conn.createArrayOf("text", subtreeArr))
        ps.executeUpdate()
        ()
      }
      using(conn.prepareStatement(
        """UPDATE conversations SET hidden = TRUE
          |WHERE forest_id = ? AND conversation_id IN (
          |  SELECT DISTINCT n.conversation_id FROM nodes n
          |  WHERE n.forest_id = ? AND n.node_id = ANY(?))""".stripMargin)) { ps =>
        ps.setString(1, forestId.value)
        ps.setString(2, forestId.value)
        ps.setArray(3, conn.createArrayOf("text", subtreeArr))
        ps.executeUpdate()
        ()
      }

    // 5. VALID writes: structural nesting + managed/m4-or-workspace hidden. Deterministic
    //    (node_id ascending) order; conversation_id is NEVER touched (each canvas row keeps its
    //    OWN canvas conversation); owner/claim_rev/status/archived are NEVER written here.
    if valid.nonEmpty then
      // [C2] BATCHED hidden facts — NO per-node DB calls this pass (the former per-node helper
      // was N+1): ONE uuid-set creations query, ONE per-forest registration check, ONE
      // forest-scoped managed-records query, ONE conversation-set managed_state query; every
      // per-node evaluation below is PURE in-memory logic replicating [[canvasWorkspacePG]]'s
      // mirror precedence (creations authoritative; else staged conversation/workspace facts +
      // EXACT configured-path equality + registration) and the managed/m4 precedence EXACTLY.
      val configuredPath = mirrorWorkspace.getOrElse("") // the pass only runs in mirror mode
      val uuidByNode: Map[NodeId, Option[String]] =
        valid.map { case (n, _) => n -> IngestProjection.canvasUuid(n) }.toMap
      val uuidList = uuidByNode.values.flatten.toList.distinct
      val creationsMap: Map[String, (ForestId, CreationPhase, String)] =
        if uuidList.isEmpty then Map.empty
        else
          queryList(conn,
            "SELECT uuid, forest_id, phase, workspace_id FROM creations WHERE uuid = ANY(?)",
            st => st.setArray(1, conn.createArrayOf("text",
              uuidList.toArray.asInstanceOf[Array[Object]]))) { rs =>
            (rs.getString(1),
              (ForestId(rs.getString(2)), CreationPhase.fromWireKey(rs.getString(3)),
                rs.getString(4)))
          }.toMap
      val mirrorRegistered = queryOption(conn,
        "SELECT 1 FROM workspaces WHERE forest_id = ? AND workspace_id = ?",
        st => {
          st.setString(1, forestId.value); st.setString(2, PgStore.MirrorWorkspaceId)
        })(_.getInt(1)).isDefined
      val managedMap: Map[ConversationId, ManagedRecord] = queryList(conn,
        "SELECT conversation_id, action, changed, event_id FROM ingest_managed " +
          "WHERE forest_id = ? AND conversation_id = ANY(?)",
        st => {
          st.setString(1, forestId.value)
          st.setArray(2, conn.createArrayOf("text",
            uuidList.toArray.asInstanceOf[Array[Object]]))
        }) { rs =>
        val mcid = ConversationId(rs.getString(1)) // bare uuid (V8: WITHOUT 'canvas:' prefix)
        mcid -> ManagedRecord(conversation = mcid, action = actionFromWire(rs.getString(2)),
          changed = rs.getDouble(3), eventId = Option(rs.getString(4)).map(EventId.apply))
      }.toMap
      val convList = valid.map { case (n, _) => ConversationId(n.value).value }
      val m4Map: Map[ConversationId, ManageState] = queryList(conn,
        "SELECT conversation_id, state FROM managed_state WHERE conversation_id = ANY(?)",
        st => st.setArray(1, conn.createArrayOf("text",
          convList.toArray.asInstanceOf[Array[Object]]))) { rs =>
        ConversationId(rs.getString(1)) -> ManageState.fromWireKey(rs.getString(2))
      }.toMap
      // Staged records: the step-1 bounded load already decoded them IN THIS transaction (a
      // valid node's record is provably decodable — it produced its edge); no re-read.
      val stagedRecMap: Map[NodeId, NodeRecord] =
        staged.collect { case (n, Right(rec)) => n -> rec }.toMap
      val hiddenOf: Map[NodeId, Boolean] = valid.map { case (n, _) =>
        val uuid = uuidByNode(n)
        val managedHidden = uuid.flatMap(u => managedMap.get(ConversationId(u))).map(m =>
          m.action == ManagedAction.Archive || m.action == ManagedAction.Delete)
        val managedFinal = m4Map.get(ConversationId(n.value)) match
          case Some(ManageState.Deleted)  => true
          case Some(ManageState.Archived) => managedHidden.getOrElse(false)
          case _                          => managedHidden.getOrElse(false)
        // Fail-closed workspace hide: unmapped raw workspace facts keep the row hidden.
        val maps = uuid match
          case None => false
          case Some(u) =>
            creationsMap.get(u) match
              case Some((cf, phase, _)) =>
                // [M9] reserved-root workspace agreement (replicates canvasWorkspacePG): a
                // staged observation that DISAGREES with the reservation (raw workspace text !=
                // the configured mirror path) keeps the row HIDDEN — the fail-closed rejection
                // survives this pass instead of being un-hidden by the valid write. A record
                // with no workspace text carries no opinion. M8/legacy: byte-identical.
                val agrees =
                  !m9Live || !stagedRecMap.get(n).exists(rec =>
                    IngestProjection.workspaceText(rec).exists(_ != configuredPath))
                cf == forestId && phase == CreationPhase.Confirmed && agrees
              case None =>
                stagedRecMap.get(n).exists { rec =>
                  IngestProjection.conversationText(rec).contains(u) &&
                    IngestProjection.workspaceText(rec).exists(_ == configuredPath) &&
                    mirrorRegistered
                }
        n -> (managedFinal || !maps)
      }.toMap
      val topNodes = valid.collect { case (n, MirrorVerdict.Top) => n }
      val nestedNodes = valid.collect { case (n, MirrorVerdict.Nested(p)) => (n, p) }
      Seq(true, false).foreach { h =>
        val ids = topNodes.filter(n => hiddenOf(n) == h).map(_.value)
        if ids.nonEmpty then
          using(conn.prepareStatement(
            "UPDATE nodes SET kind = 'Root', parent_id = NULL, hidden = ? " +
              "WHERE forest_id = ? AND node_id = ANY(?)")) { ps =>
            ps.setBoolean(1, h)
            ps.setString(2, forestId.value)
            ps.setArray(3, conn.createArrayOf("text", ids.toArray.asInstanceOf[Array[Object]]))
            ps.executeUpdate()
            ()
          }
      }
      if nestedNodes.nonEmpty then
        // [C3] single set-based statement (was N+1 per nested node): unnest the (id, parent,
        // hidden) triples; the hidden array is BOXED java.lang.Boolean (a primitive boolean[]
        // is NEVER handed to pgjdbc — same pattern as step 6).
        using(conn.prepareStatement(
          """UPDATE nodes r SET kind = 'Run', parent_id = v.parent, hidden = v.h
            |FROM unnest(?::text[], ?::text[], ?::boolean[]) AS v(id, parent, h)
            |WHERE r.forest_id = ? AND r.node_id = v.id""".stripMargin)) { ps =>
          ps.setArray(1, conn.createArrayOf("text",
            nestedNodes.map { case (n, _) => n.value }.toArray.asInstanceOf[Array[Object]]))
          ps.setArray(2, conn.createArrayOf("text",
            nestedNodes.map { case (_, p) => p.value }.toArray.asInstanceOf[Array[Object]]))
          ps.setArray(3, conn.createArrayOf("boolean",
            nestedNodes.map { case (n, _) => java.lang.Boolean.valueOf(hiddenOf(n)) }.toArray[Object]))
          ps.setString(4, forestId.value)
          ps.executeUpdate()
          ()
        }
      Seq(true, false).foreach { h =>
        val ids = valid.collect { case (n, _) if hiddenOf(n) == h => n.value }
        if ids.nonEmpty then
          using(conn.prepareStatement(
            "UPDATE conversations SET hidden = ? WHERE forest_id = ? AND conversation_id = ANY(?)")) { ps =>
            ps.setBoolean(1, h)
            ps.setString(2, forestId.value)
            ps.setArray(3, conn.createArrayOf("text", ids.toArray.asInstanceOf[Array[Object]]))
            ps.executeUpdate()
            ()
          }
      }
      // 6. Non-Canvas descendants (runs) follow their NEAREST canvas ancestor's valid hidden
      //    flag (recovery after quarantine + root-hidden propagation). Runs whose nearest
      //    canvas is QUARANTINED are untouched here (step 4 already hid them).
      val ancIds = valid.map(_._1.value)
      val ancFlags = valid.map { case (n, _) => hiddenOf(n) }
      using(conn.prepareStatement(
        """WITH RECURSIVE up(node_id, cur_id, depth) AS (
          |    SELECT node_id, node_id, 0
          |    FROM nodes WHERE forest_id = ? AND node_id NOT LIKE 'canvas:%'
          |    UNION ALL
          |    SELECT up.node_id, c.parent_id, up.depth + 1
          |    FROM up JOIN nodes c ON c.node_id = up.cur_id
          |    WHERE c.forest_id = ? AND c.node_id NOT LIKE 'canvas:%'
          |      AND c.parent_id IS NOT NULL AND up.depth < ?
          |  ),
          |  nearest AS (
          |    SELECT up.node_id, c.node_id AS anc_id
          |    FROM up JOIN nodes c ON c.node_id = up.cur_id
          |    WHERE c.forest_id = ? AND c.node_id LIKE 'canvas:%'
          |  )
          |UPDATE nodes r SET hidden = v.h
          |FROM nearest n
          |JOIN unnest(?::text[], ?::boolean[]) AS v(anc_id, h) ON v.anc_id = n.anc_id
          |WHERE r.forest_id = ? AND r.node_id = n.node_id""".stripMargin)) { ps =>
        ps.setString(1, forestId.value)
        ps.setString(2, forestId.value)
        ps.setInt(3, MirrorMaxDepth)
        ps.setString(4, forestId.value)
        ps.setArray(5, conn.createArrayOf("text", ancIds.toArray.asInstanceOf[Array[Object]]))
        ps.setArray(6, conn.createArrayOf("boolean",
          ancFlags.map(b => java.lang.Boolean.valueOf(b)).toArray[Object]))
        ps.setString(7, forestId.value)
        ps.executeUpdate()
        ()
      }

  /**
   * [M3-INGEST-HOOK] confirm-time projection of the STAGED ingest state (m3-store.md §6),
   * inside the settling transaction after the canonical rows exist: a TARGETED pipeline for
   * the confirmed root + its affected descendants (parent-edge closure — NO repeated
   * forest-wide scan): root status/visibility sync (owner/rev untouched), staged descendants
   * inserted/synced under the CREATION's conversation + workspace (V7 authoritative), history
   * backfill for root + descendants (public data only, dedup per event, stable order), and a
   * bounded affected-tree projection refresh (children, status, activity, hidden) BEFORE the
   * head advances. No journal/head/audit additions; the canonical rows are never duplicated.
   */
  private def projectStagedIngestPG(
      conn: Connection,
      forestId: ForestId,
      uuid: String,
      workspaceId: WorkspaceId,
  ): Unit =
    val cid = Creation.canonicalId(uuid)
    val rootNode = NodeId(cid.value)
    // TARGETED closure: the root + staged descendants via (forest_id, parent_id) edges
    // (fixpoint, stopping at nested Canvas) — the reservation's blast radius, indexed.
    val descendants = queryList(conn,
      """WITH RECURSIVE aff(node_id, depth) AS (
        |    SELECT ?::text, 0
        |    UNION ALL
        |    SELECT n.node_id, a.depth + 1
        |    FROM ingest_nodes n JOIN aff a ON n.parent_id = a.node_id
        |    WHERE n.forest_id = ? AND n.node_id NOT LIKE 'canvas:%' AND a.depth < ?
        |  )
        |SELECT n.node_id, n.parent_id, n.record FROM ingest_nodes n
        |WHERE n.forest_id = ? AND n.node_id IN (SELECT node_id FROM aff WHERE depth > 0)
        | AND n.node_id <> ?""".stripMargin,
      st => {
        st.setString(1, rootNode.value)
        st.setString(2, forestId.value)
        st.setInt(3, IngestProjection.MaxClosureDepth)
        st.setString(4, forestId.value)
        st.setString(5, rootNode.value)
      }) { rs =>
        (NodeId(rs.getString(1)), Option(rs.getString(2)).map(NodeId.apply),
          ProducerJson.decodeNode(rs.getString(3)))
      }
    def recordOf(n: NodeId, recOrErr: Either[String, NodeRecord]): NodeRecord =
      recOrErr match
        case Right(rec) => rec
        case Left(_) => throw new SQLException("corrupt staged ingest node record")
    val descendantIds = descendants.map(_._1).toSet
    val managedRec = ingestManagedRow(conn, forestId, ConversationId(uuid))
    val hidden = IngestProjection.hidesManaged(managedRec)
    val archived = managedRec.exists(m =>
      m.action == ManagedAction.Archive || m.action == ManagedAction.Delete)
    // M4 override (m4-pg.md): the explicit management state is AUTHORITATIVE for visibility —
    // deleted tombstones are never un-hidden; an explicit archive keeps archived=true and
    // hidden follows the managed precedence (M4-D2 archive parity; the confirm path itself is
    // defensive — confirm runs exactly once per creation, before any M4 action can exist).
    val m4State = managedStateRowPG(conn, cid)
    val (hiddenFinal, archivedFinal) = m4State match
      case Some(ManageState.Deleted)  => (true, true)
      case Some(ManageState.Archived) => (hidden, true)
      case _                          => (hidden, archived)
    val rootStatus = IngestProjection.statusForState(
      queryOption(conn,
        "SELECT record FROM ingest_nodes WHERE forest_id = ? AND node_id = ?",
        st => { st.setString(1, forestId.value); st.setString(2, rootNode.value) }) { rs =>
        recordOf(rootNode, ProducerJson.decodeNode(rs.getString(1)))
      }.flatMap(IngestProjection.stateText))
    // Root sync: status/visibility from the staged record + managed precedence (owner/rev
    // untouched — the decision-2 auto-claim record stands).
    using(conn.prepareStatement(
      "UPDATE conversations SET status = ?, archived = ?, hidden = ? " +
        "WHERE conversation_id = ? AND forest_id = ?")) { ps =>
      ps.setString(1, rootStatus.toString)
      ps.setBoolean(2, archivedFinal)
      ps.setBoolean(3, hiddenFinal)
      ps.setString(4, cid.value)
      ps.setString(5, forestId.value)
      ps.executeUpdate()
      ()
    }
    using(conn.prepareStatement(
      "UPDATE nodes SET status = ?, archived = ?, hidden = ? " +
        "WHERE forest_id = ? AND node_id = ?")) { ps =>
      ps.setString(1, rootStatus.toString)
      ps.setBoolean(2, archivedFinal)
      ps.setBoolean(3, hiddenFinal)
      ps.setString(4, forestId.value)
      ps.setString(5, rootNode.value)
      ps.executeUpdate()
      ()
    }
    // Staged descendants: inserted/synced under the creation's conversation + workspace (V7
    // AUTHORITATIVE); the parent comes from the staged edge (by closure it is the root or
    // another affected member). Birth is never rewritten; owner/rev untouched.
    descendants.sortBy(_._1.value).foreach { case (n, parentOpt, recOrErr) =>
      val rec = recordOf(n, recOrErr)
      val status = IngestProjection.statusForState(IngestProjection.stateText(rec))
      val parentId = parentOpt.filter(p => p == rootNode || descendantIds.contains(p))
      nodesRowForestPG(conn, n) match
        case Some(other) if other != forestId => () // FOREIGN row: never touch
        case Some(_) =>
          using(conn.prepareStatement(
            "UPDATE nodes SET workspace_id = ?, conversation_id = ?, parent_id = ?, " +
              "status = ?, hidden = ? WHERE forest_id = ? AND node_id = ?")) { ps =>
            ps.setString(1, workspaceId.value)
            ps.setString(2, cid.value)
            ps.setString(3, parentId.map(_.value).orNull)
            ps.setString(4, status.toString)
            ps.setBoolean(5, hiddenFinal)
            ps.setString(6, forestId.value)
            ps.setString(7, n.value)
            ps.executeUpdate()
            ()
          }
        case None =>
          using(conn.prepareStatement(
            """INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind,
                                 | parent_id, status, archived, hidden, birth, severity)
              | VALUES (?, ?, ?, ?, 'Run', ?, ?, FALSE, ?, ?, 0)""".stripMargin)) { ps =>
            ps.setString(1, n.value)
            ps.setString(2, forestId.value)
            ps.setString(3, workspaceId.value)
            ps.setString(4, cid.value)
            ps.setString(5, parentId.map(_.value).orNull)
            ps.setString(6, status.toString)
            ps.setBoolean(7, hiddenFinal)
            ps.setLong(8, IngestProjection.millisOf(rec.born))
            ps.executeUpdate()
            ()
          }
    }
    // History backfill for the root + every affected descendant (public data only, dedup per
    // event, stable (source_time, event_id) order).
    (rootNode :: descendants.map(_._1)).distinct.sortBy(_.value).foreach { n =>
      storedEventsPG(conn, forestId, n).foreach(e => bridgeHistoryRowPG(conn, n, e))
    }
    // Projection maintenance BEFORE the head advances (confirm owns the ONLY journal/head):
    // children, status, activity, hidden — one bounded affected-tree refresh from the root.
    ProjectionOps.refreshAfterIngest(conn, forestId.value, rootNode :: descendants.map(_._1))

  // ---- M4 Management + Explanation interpreters -----------------------------------------
  //
  // Spec: tools/engine/m4-management.md (M4-A2 frozen vocabulary + semantics); PG
  // interpretation: tools/engine/m4-pg.md. Both algebras run in ONE transaction each with the
  // M1/M2/M3 lock discipline (m4-management.md §3):
  //   advisory command lock (forest|actor, commandId)  [shared key space with claims,
  //     creations, creation refusals, management and explanations — global per actor+forest]
  //   -> forest TOPOLOGY lock (management eligibility reads the node tree; the SAME
  //      `darkforest-topology` namespace plant/settle/ingest/addNode/removeNode use)
  //   -> conversation rows FOR UPDATE in ASCENDING conversation-id order (ALL candidates
  //      locked BEFORE any job processing — deterministic against concurrent submitters)
  //   -> membership grant rows FOR UPDATE in ascending (actor, workspace) order
  //   -> job rows FOR UPDATE (dequeue: SKIP LOCKED; settle: exact CAS)
  //   -> forest head LAST (settle Applied only; submitManage queues NO journal/head — the
  //      public projection changes only when the worker settles the job).
  // The claim fast path (`submit`) stays lock-free of the topology lock (M1 rule); it only
  // folds the in-flight transfer block (PendingProtectedAction) and the M4 key-space check.

  private def existsPG(conn: Connection, sql: String, bind: PreparedStatement => Unit): Boolean =
    queryOption(conn, sql, bind)(_.getInt(1)).isDefined

  /** M4 key-space conflict for the CLAIM/CREATION fast paths (m4-management.md §3): a
   *  management receipt or an explanation job/refusal under the same (forest, actor,
   *  commandId) is a reuse violation — nothing is mutated. */
  private def m4KeyConflictPG(
      conn: Connection, forestId: ForestId, actor: ActorId, commandId: CommandId,
  ): Boolean =
    val f = (st: PreparedStatement) =>
      { st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, commandId.value) }
    existsPG(conn, "SELECT 1 FROM manage_receipts WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM explanation_jobs WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM explanation_refusals WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f)

  /** M4 key-space conflict for `submitManage`: a claim receipt, a creation or a creation
   *  refusal, or an explanation job/refusal under the same key is a reuse violation. */
  private def manageKeyConflictPG(
      conn: Connection, forestId: ForestId, actor: ActorId, commandId: CommandId,
  ): Boolean =
    val f = (st: PreparedStatement) =>
      { st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, commandId.value) }
    existsPG(conn, "SELECT 1 FROM receipts WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM creations WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM creation_refusals WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM explanation_jobs WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM explanation_refusals WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f)

  /** M4 key-space conflict for `requestExplanation`: a claim receipt, a creation or a
   *  creation refusal, or a management receipt/job under the same key is a reuse violation. */
  private def explainKeyConflictPG(
      conn: Connection, forestId: ForestId, actor: ActorId, commandId: CommandId,
  ): Boolean =
    val f = (st: PreparedStatement) =>
      { st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, commandId.value) }
    existsPG(conn, "SELECT 1 FROM receipts WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM creations WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM creation_refusals WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM manage_receipts WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f) ||
    existsPG(conn, "SELECT 1 FROM manage_jobs WHERE forest_id = ? AND actor_id = ? AND command_id = ?", f)

  /** The durable M4 management state of a conversation (absence of a row == Live baseline). */
  private def managedStateOfPG(conn: Connection, conversationId: ConversationId): ManageState =
    managedStateRowPG(conn, conversationId).getOrElse(ManageState.Live)

  /** The durable M4 management state ROW (None == no explicit management action ever taken;
   *  the Live baseline). The ingest materialization paths need the row/existence distinction
   *  (an orphan managed row with no conversation row fails closed). */
  private def managedStateRowPG(conn: Connection, conversationId: ConversationId): Option[ManageState] =
    queryOption(conn,
      "SELECT state FROM managed_state WHERE conversation_id = ?",
      st => st.setString(1, conversationId.value)) { rs =>
      ManageState.fromWireKey(rs.getString(1))
    }

  /** Transfer-blocking fact (m4-management.md §2.2 #6 / §2.5): a management job for the
   *  conversation is DISPATCHED or UNCERTAIN. QUEUED work does NOT block. `exclude` drops the
   *  calling job itself from the in-flight fold (the dispatch guard re-checks WITHOUT its own
   *  queued job counting as in-flight). */
  private def manageInFlightPG(
      conn: Connection, forestId: ForestId, conversationId: ConversationId,
      exclude: Option[(ActorId, CommandId)] = None,
  ): Boolean =
    val excludeSql = if exclude.isDefined then " AND NOT (actor_id = ? AND command_id = ?)" else ""
    existsPG(conn,
      "SELECT 1 FROM manage_jobs WHERE forest_id = ? AND conversation_id = ? " +
        s"AND state IN ('dispatched', 'uncertain')$excludeSql LIMIT 1",
      st => {
        st.setString(1, forestId.value); st.setString(2, conversationId.value)
        exclude.foreach { case (a, c) => st.setString(3, a.value); st.setString(4, c.value) }
      })

  private def ownerOfPG(conn: Connection, conversationId: ConversationId): Option[ActorId] =
    queryOption(conn, "SELECT owner_id FROM conversations WHERE conversation_id = ?",
      st => st.setString(1, conversationId.value)) { rs =>
      Option(rs.getString(1)).map(ActorId.apply)
    }.flatten

  /** Top-level eligibility (legacy rule, m4-management.md §2.1; memory parity): the target's
   *  ROOT node has NO parent — the walk is SEEDED from the projected parent OR the ingest-
   *  STAGED parent edge (the legacy source is the staged node record's parent clock; a nested
   *  canonical canvas is an independent projection root whose staged edge still counts) — or
   *  EVERY ancestor resolves only through hidden nodes/conversations (hidden ancestors never
   *  block and never leak). A missing root, a cyclic parent chain and an unprojected staged
   *  ancestor all FAIL CLOSED (false). */
  private def topLevelPG(conn: Connection, forestId: ForestId, conversationId: ConversationId): Boolean =
    queryOption(conn,
      """SELECT node_id, parent_id FROM nodes
        |WHERE forest_id = ? AND conversation_id = ? AND kind = 'Root'
        |ORDER BY node_id LIMIT 1""".stripMargin,
      st => { st.setString(1, forestId.value); st.setString(2, conversationId.value) }) { rs =>
      (NodeId(rs.getString(1)), Option(rs.getString(2)).map(NodeId.apply))
    } match
      case None => false // no root node at all: fail closed
      case Some((rootNode, projectedParent)) =>
        // The staged parent edge seeds the walk ONLY (deeper ancestors use the projection).
        val stagedParent = ingestStagedParentPG(conn, forestId, rootNode)
        var currentParent = projectedParent.orElse(stagedParent)
        var topLevel = true
        var done = false
        val visited = mutable.Set(rootNode.value)
        while !done do
          currentParent match
            case None => done = true
            case Some(p) =>
              if !visited.add(p.value) then
                topLevel = false // cyclic chain: fail closed
                done = true
              else
                queryOption(conn,
                  "SELECT parent_id, conversation_id, hidden FROM nodes " +
                    "WHERE forest_id = ? AND node_id = ?",
                  st => { st.setString(1, forestId.value); st.setString(2, p.value) }) { rs =>
                  (Option(rs.getString(1)).map(NodeId.apply), ConversationId(rs.getString(2)),
                    rs.getBoolean(3))
                } match
                  case None =>
                    // An unprojected (staged-only) ancestor is observed producer data: fail
                    // closed as a BLOCKING ancestor (it may resolve visible later).
                    topLevel = false
                    done = true
                  case Some((pParent, pConv, pHidded)) =>
                    val convVisible = queryOption(conn,
                      "SELECT hidden FROM conversations WHERE conversation_id = ?",
                      st => st.setString(1, pConv.value))(_.getBoolean(1)).exists(!_)
                    if !pHidded && convVisible then
                      topLevel = false // a VISIBLE ancestor blocks eligibility
                      done = true
                    else currentParent = pParent
        topLevel

  /** The ingest-STAGED parent edge of a node (the legacy eligibility source: the staged node
   *  record's parent clock). A missing or undecodable record carries NO staged edge. */
  private def ingestStagedParentPG(conn: Connection, forestId: ForestId, nodeId: NodeId): Option[NodeId] =
    queryOption(conn,
      "SELECT record FROM ingest_nodes WHERE forest_id = ? AND node_id = ?",
      st => { st.setString(1, forestId.value); st.setString(2, nodeId.value) }) { rs =>
      ProducerJson.decodeNode(rs.getString(1))
    }.flatMap {
      case Right(rec) => IngestProjection.parentOf(rec)
      case Left(_)    => None
    }

  /** M4-D2 (memory parity): `hidden=true` is backed by a TRUSTED Archive record — the
   *  store-level Archived management state OR an observer ingest Archive managed record. A
   *  DELETED tombstone and a GENERIC hidden row (secret conversation, workspace hide, foreign
   *  scope) NEVER qualify. This is the ONLY basis on which MyClaims / explicit owner Release /
   *  owner manage act on an archived-hidden row (spec m4-management.md §2.3/§2.6; the scoped
   *  exceptions are documented in m4-pg.md). */
  private def isArchivedHiddenPG(
      conn: Connection, forestId: ForestId, state: ConversationState,
  ): Boolean =
    state.hidden &&
      managedStateOfPG(conn, state.id) != ManageState.Deleted &&
      (managedStateOfPG(conn, state.id) == ManageState.Archived ||
        observerArchiveRecordPG(conn, forestId, state.id))

  /** An observer (M3 ingest) Archive managed record for a canvas conversation: the ingest
   *  managed table keys the bare canonical uuid (V8), never the 'canvas:'-prefixed id. */
  private def observerArchiveRecordPG(
      conn: Connection, forestId: ForestId, cid: ConversationId,
  ): Boolean =
    IngestProjection.canvasUuid(NodeId(cid.value)).exists { uuid =>
      existsPG(conn,
        "SELECT 1 FROM ingest_managed " +
          "WHERE forest_id = ? AND conversation_id = ? AND action = 'archive'",
        st => { st.setString(1, forestId.value); st.setString(2, uuid) })
    }

  /** Cascade cleanliness (plan §3: "Reject cascades affecting another owner's conversation";
   *  memory parity): NO descendant resolves to ANOTHER owner's conversation. The walk covers
   *  BOTH the projected child index AND the ingest-staged parent edges (a nested canvas
   *  relationship exists ONLY in the staged edges), seeded from the conversation's ROOT node
   *  and depth-protected with a path-array cycle guard and [[IngestProjection.MaxClosureDepth]]
   *  (beyond the bound: FAIL CLOSED, never silently truncate). A NESTED canonical canvas is
   *  ownership-checked but NOT descended into (an independent projection); a descendant
   *  resolving to another owner — a run OR a nested canonical canvas — breaks the cascade.
   *  A missing root carries no descendants to cascade into (the top-level fact decides). */
  private def cascadeCleanPG(
      conn: Connection,
      forestId: ForestId,
      conversationId: ConversationId,
      actor: ActorId,
  ): Boolean =
    val rootOpt = queryOption(conn,
      """SELECT node_id FROM nodes
        |WHERE forest_id = ? AND conversation_id = ? AND kind = 'Root'
        |ORDER BY node_id LIMIT 1""".stripMargin,
      st => { st.setString(1, forestId.value); st.setString(2, conversationId.value) })
      (rs => NodeId(rs.getString(1)))
    rootOpt match
      case None => true // no tree: no descendants to cascade into (the top-level fact decides)
      case Some(rootNode) =>
        val rows = queryList(conn,
          """WITH RECURSIVE cas(node_id, depth, path) AS (
            |    SELECT r.node_id, 0, ARRAY[r.node_id]
            |    FROM (
            |      SELECT node_id FROM nodes
            |      WHERE forest_id = ? AND conversation_id = ? AND kind = 'Root'
            |      ORDER BY node_id LIMIT 1
            |    ) r
            |  UNION ALL
            |    SELECT c.node_id, x.depth + 1, x.path || c.node_id
            |    FROM (
            |      SELECT parent_id, node_id FROM nodes
            |      WHERE forest_id = ? AND parent_id IS NOT NULL
            |      UNION ALL
            |      SELECT parent_id, node_id FROM ingest_nodes
            |      WHERE forest_id = ? AND parent_id IS NOT NULL
            |    ) c JOIN cas x ON c.parent_id = x.node_id
            |    WHERE x.depth < ?
            |      AND NOT c.node_id = ANY (x.path)
            |      AND NOT (x.depth > 0 AND x.node_id LIKE 'canvas:%')
            |  )
            |SELECT cas.node_id, cas.depth,
            |       n.conversation_id AS projected_conversation
            |FROM cas LEFT JOIN nodes n
            |  ON n.forest_id = ? AND n.node_id = cas.node_id""".stripMargin,
          st => {
            st.setString(1, forestId.value); st.setString(2, conversationId.value)
            st.setString(3, forestId.value); st.setString(4, forestId.value)
            st.setInt(5, IngestProjection.MaxClosureDepth + 1)
            st.setString(6, forestId.value)
          }) { rs =>
            (NodeId(rs.getString(1)), rs.getInt(2),
              Option(rs.getString(3)).map(ConversationId.apply))
          }
        // Beyond the closure bound: fail CLOSED (never silently truncate).
        if rows.exists(_._2 > IngestProjection.MaxClosureDepth) then false
        else
          // The conversation a reached node resolves to: a canvas node is its OWN canonical
          // conversation; a projected run carries its projected conversation; a staged-only
          // run resolves through its chain to the root's conversation (fail toward the
          // target owner). A descendant owned by ANOTHER owner breaks the cascade.
          rows.forall { case (nodeId, _, projectedConversation) =>
            val pConv =
              if nodeId.value.startsWith(IngestProjection.CanvasPrefix) then ConversationId(nodeId.value)
              else projectedConversation.getOrElse(conversationId)
            pConv == conversationId || !ownerOfPG(conn, pConv).exists(_ != actor)
          }

  /** The full [[ManageFacts]] fold for one target (computed under the topology lock).
   *  `exclude` drops the calling job itself from the in-flight fold (the dispatch guard). */
  private def manageFactsPG(
      conn: Connection,
      forestId: ForestId,
      conversationId: ConversationId,
      actor: ActorId,
      exclude: Option[(ActorId, CommandId)] = None,
  ): ManageFacts =
    ManageFacts(
      manageState = managedStateOfPG(conn, conversationId),
      topLevel = topLevelPG(conn, forestId, conversationId),
      cascadeClean = cascadeCleanPG(conn, forestId, conversationId, actor),
      inFlight = manageInFlightPG(conn, forestId, conversationId, exclude),
    )

  // ---- ManagementStore (tools/engine/m4-management.md §2) --------------------------------

  def submitManage(request: ManageRequest, nowMillis: Long): ManageReply =
    // (1) Batch-shape validation BEFORE anything is reserved (spec §2.1): empty / >1000 /
    //     negative revision / duplicate target => [[ManageRequestError]].
    ManageRequest.validate(request)
    if !manageConfig.enabled then
      // (2) The INDEPENDENT feature switch refuses EVERY request with Unavailable BEFORE any
      //     reservation (m4-management.md §2.0): no receipt, no audit, no job, no key-space
      //     claim — the command ID stays free for a corrected attempt under an enabled config.
      ManageReply(
        commandId = request.commandId,
        action = request.action,
        replayed = false,
        results = request.targets.map(t => ManageResult(t, ManageOutcome.Unavailable)),
      )
    else
      inTransaction { conn =>
        // (3) Shared advisory command lock (same key space as claims/creations/explanations).
        lockCommandKey(conn, request.forestId, request.actor, request.commandId)
        if manageKeyConflictPG(conn, request.forestId, request.actor, request.commandId) then
          throw new CommandIdReuse(request.commandId)
        readManageReceiptPG(conn, request.forestId, request.actor, request.commandId) match
          case Some(recorded) =>
            // Identical input (EXACT stored fields, order-sensitive) replays after per-target
            // re-authorisation; a DIFFERENT input — including a reordered batch — under the
            // same ID is CommandIdReuse; nothing mutates.
            if !ManageRequest.matches(request, recorded._1, recorded._2) then
              throw new CommandIdReuse(request.commandId)
            replayManageReplyPG(conn, request.forestId, request.actor, request.commandId,
              recorded, replayed = true)
          case None =>
            // (4) Lock order: topology -> conversation rows ASCENDING id -> grants ASCENDING ws.
            lockTopology(conn, request.forestId)
            val locked = request.targets
              .map(_.conversationId).distinct.sortBy(_.value)
              .flatMap(cid => loadConversationForUpdate(conn, request.forestId, cid).map(s => (cid, s)))
              .toMap
            val memberships = locked.values.map(_.workspaceId).toList.distinct.sortBy(_.value)
              .map(ws => (ws, loadMembershipForUpdate(conn, request.forestId, request.actor, ws)))
              .toMap
            // (5) Decide per target IN REQUEST ORDER (locks were taken in deterministic order;
            //     one refusal never sinks the batch). Facts are computed only once the decision
            //     can reach them: unauthorized / hidden targets never disclose owner, job or
            //     revision, and the pure decision consumes the facts instead of re-deriving.
            val decided = request.targets.map { target =>
              locked.get(target.conversationId) match
                case None =>
                  (target, ManageOutcome.Unavailable, Option.empty[ConversationState])
                case Some(state) =>
                  val membership = memberships.get(state.workspaceId).flatten
                  val authorized =
                    ManageDecision.manageAuthorized(membership, request.actor, state.workspaceId)
                  // M4-D2 SCOPED archive exception: the OWNER (holding Manage) may still act
                  // on their archived-hidden conversation via a trusted Archive record —
                  // above all the DELETE of an archived row. This only neutralises the
                  // generic `hidden` refusal FOR THE OWNER; every other core guard
                  // (authorization, ownership, stale pin, in-flight, top-level, cascade)
                  // still applies unchanged. A non-owner, a generic hidden row and a deleted
                  // tombstone never reach this path (they answer Unavailable as before).
                  val effectiveState =
                    if state.ownership == Ownership.Owned(request.actor) &&
                      isArchivedHiddenPG(conn, request.forestId, state)
                    then state.copy(hidden = false)
                    else state
                  val facts =
                    if !authorized || effectiveState.hidden then ManageFacts.Baseline
                    else manageFactsPG(conn, request.forestId, target.conversationId, request.actor)
                  val outcome = ManageDecision.decide(
                    effectiveState, request.actor, request.action, target, authorized, facts)
                  (target, outcome, Option(state))
              }
            // (6) Persist together: queued jobs (Accepted ONLY — Noop queues NOTHING),
            //     per-target audit rows and the receipt + exact ordered results. submitManage
            //     writes NO journal row and advances NO head: the public projection changes
            //     only when the worker settles the job (same discipline as pending creations).
            //     EVERY decided target is audited with its outcome wire key (the revision the
            //     outcome carries; -1 for Unavailable/Blocked — the internal audit records the
            //     real durable form, the reply itself never leaks it).
            decided.foreach { case (target, outcome, _) =>
              insertManageAuditPG(conn, request.forestId, request.actor,
                target.conversationId, request.commandId, ManageOutcome.wireKey(outcome),
                ManageOutcome.revision(outcome))
              if ManageOutcome.isAccepted(outcome) then
                insertManageJobPG(conn, request, target, nowMillis)
            }
            insertManageResultsPG(conn, request, decided.map { case (t, o, _) => (t, o) },
              nowMillis)
            ManageReply(
              commandId = request.commandId,
              action = request.action,
              replayed = false,
              results = decided.map { case (target, outcome, _) =>
                ManageResult(target, outcome,
                  if ManageOutcome.isAccepted(outcome) then Some(ManageJobState.Queued) else None)
              },
            )
      }

  def manageReceipt(
      actor: ActorId,
      forestId: ForestId,
      commandId: CommandId,
  ): Option[ManageReply] =
    inRead { conn =>
      // Requester-only lookup: the recorded reply RE-AUTHORISED PER TARGET (spec §2.4). A
      // target whose workspace access (Read+Manage membership) was lost — or whose
      // conversation is foreign, or hidden WITHOUT a scoped exception (generic hidden row;
      // the M4-D2 owner-archive and the M4-C3 applied-delete exceptions are the ONLY
      // exceptions, see [[receiptHiddenExceptionPG]]) — answers Unavailable with jobState =
      // None; the recorded outcome of a revoked target is NEVER disclosed. Accessible
      // targets carry their re-authorised CURRENT job state; targets with no job default to
      // None. `None` when no receipt exists for the key OR the actor may see NONE of it
      // (every target revoked — nothing is disclosed at all).
      readManageReceiptPG(conn, forestId, actor, commandId)
        .map(recorded => replayManageReplyPG(conn, forestId, actor, commandId, recorded, replayed = true))
        .filter(_.results.exists(_.outcome != ManageOutcome.Unavailable))
    }

  def myClaims(
      actor: ActorId,
      forestId: ForestId,
      afterConversationId: Option[ConversationId],
      limit: Int,
  ): List[MyClaim] =
    val bounded = ManageDecision.validateMyClaimsLimit(limit)
    inRead { conn =>
      // Minimal "My claims" (spec §2.6): OWN conversations only, ACTIVE + ARCHIVED (no deleted
      // disclosures), Read access required, bounded keyset pagination ordered by conversation
      // id ASCENDING (the cursor is the last delivered id, strictly AFTER; never an offset).
      // M4-D2 SCOPED exception (memory parity): an archived row stays visible to its OWNER
      // even when hidden=true, via a TRUSTED Archive record (store-level Archived manage
      // state OR an observer ingest Archive). A GENERIC hidden live row (secret conversation,
      // workspace hide, foreign scope) and a DELETED tombstone are NEVER disclosed. The
      // disclosure rules mirror the shared [[ManageDecision.myClaim]] fold with the archive
      // case scoped to the owner; the entry carries NO history, evidence or workspace
      // internals beyond the minimal MyClaim fields.
      val cursorSql = if afterConversationId.isDefined then " AND c.conversation_id > ?" else ""
      // The observer-Archive managed record is keyed by the bare canonical uuid (V8) for
      // canvas conversations; a non-canvas id never matches (no ingest record exists).
      val uuidKey =
        "CASE WHEN c.conversation_id LIKE 'canvas:%' " +
          "THEN substring(c.conversation_id from 8) END"
      val observerArchiveSql =
        s"""EXISTS (SELECT 1 FROM ingest_managed im
                    | WHERE im.forest_id = c.forest_id
                    |   AND im.conversation_id = $uuidKey
                    |   AND im.action = 'archive')""".stripMargin
      // M4-C4 FIX (positional-binding discipline): the cursor clause MUST sit AFTER the
      // membership actor guard — JDBC `?` placeholders bind by SQL TEXT order, so the clause
      // order (forest, owner, REQUESTER, cursor, limit) is exactly what the binder below
      // assumes. With the cursor embedded before the guard, a present cursor inverted the
      // bindings: the keyset comparison received the ACTOR name and the Read guard checked
      // the actor NAMED BY THE CURSOR — a revoked requester could ride another actor's Read
      // grant (false authorization). The requester's Read check is now independent of the
      // cursor (strict keyset AND current requester Read).
      val sql =
        s"""SELECT c.conversation_id, c.workspace_id, c.claim_rev,
           |              COALESCE(ms.state, 'live') AS manage_state,
           |              $observerArchiveSql AS observer_archive
           |FROM conversations c
           |LEFT JOIN managed_state ms
           |  ON ms.conversation_id = c.conversation_id AND ms.forest_id = c.forest_id
           |WHERE c.forest_id = ? AND c.owner_id = ?
           |  AND COALESCE(ms.state, 'live') <> 'deleted'
           |  AND (NOT c.hidden
           |       OR COALESCE(ms.state, 'live') = 'archived'
           |       OR $observerArchiveSql)
           |  AND EXISTS (SELECT 1 FROM membership_grants mg
           |              WHERE mg.forest_id = c.forest_id AND mg.actor_id = ?
           |                AND mg.workspace_id = c.workspace_id AND mg.permission = 'Read')$cursorSql
           |ORDER BY c.conversation_id ASC
           |LIMIT ?""".stripMargin
      queryList(conn, sql, st => {
        st.setString(1, forestId.value)
        st.setString(2, actor.value)
        st.setString(3, actor.value)
        afterConversationId.foreach(c => st.setString(4, c.value))
        st.setInt(if afterConversationId.isDefined then 5 else 4, bounded)
      }) { rs =>
        // The disclosure fold (mirrors the shared myClaim rules + the M4-D2 owner-scoped
        // archive exception): foreign ownership is impossible by the owner_id predicate;
        // deleted rows are excluded; hidden rows qualify ONLY via a trusted Archive record.
        val mstate = ManageState.fromWireKey(rs.getString("manage_state"))
        val observerArchive = rs.getBoolean("observer_archive")
        if mstate == ManageState.Deleted then None
        else
          val archived = mstate == ManageState.Archived || observerArchive
          Some(MyClaim(
            conversationId = ConversationId(rs.getString("conversation_id")),
            workspaceId = WorkspaceId(rs.getString("workspace_id")),
            owner = actor,
            claimRev = rs.getLong("claim_rev"),
            state = if archived then MyClaimState.Archived else MyClaimState.Active,
          ))
      }.flatten
    }

  def takeManageWork(forestId: ForestId, limit: Int, nowMillis: Long): List[ManageJob] =
    val bounded = ManageDecision.validateTakeLimit(limit)
    inTransaction { conn =>
      // Bounded ORDERED dequeue (ORDER BY queued_at, conversation_id; FOR UPDATE SKIP LOCKED:
      // concurrent workers never double-hand a job). EVERY guard is rechecked JUST BEFORE the
      // effect is handed out (spec §2.5), serialized against committed revokes via the locked
      // grant rows: a job whose guards no longer hold is CANCELLED in this transaction
      // (state Cancelled, reason accessRevoked, audited) and NOT returned — cancelled work
      // never reaches the adapter. Returned jobs are marked Dispatched with attempt + 1 (the
      // settle CAS token); the external effect happens OUTSIDE the store transaction.
      lockTopology(conn, forestId)
      val candidates = queryList(conn,
        s"""SELECT $manageJobColumns
           |FROM manage_jobs
           |WHERE forest_id = ? AND state = 'queued'
           |ORDER BY queued_at, conversation_id
           |FOR UPDATE SKIP LOCKED
           |LIMIT ?""".stripMargin,
        st => { st.setString(1, forestId.value); st.setInt(2, bounded) }) { rs =>
        rowToManageJob(rs, forestId)
      }
      if candidates.isEmpty then Nil
      else
        // ALL candidate conversation rows locked in ASCENDING conversation-id order BEFORE any
        // job is processed (deterministic lock order; no inversion with submitManage), then the
        // (actor, workspace) grant pairs in ascending order.
        val locked = candidates.map(_.conversationId).distinct.sortBy(_.value)
          .flatMap(cid => loadConversationForUpdate(conn, forestId, cid).map(s => (cid, s))).toMap
        val pairs = candidates
          .map(j => (j.actor, locked.get(j.conversationId).map(_.workspaceId)))
          .collect { case (a, Some(ws)) => (a, ws) }.distinct
          .sortBy { case (a, ws) => (a.value, ws.value) }
        val memberships = pairs.map { case (a, ws) =>
          ((a, ws), loadMembershipForUpdate(conn, forestId, a, ws))
        }.toMap
        val jobs = List.newBuilder[ManageJob]
        candidates.foreach { job =>
          val stateOpt = locked.get(job.conversationId)
          val membership =
            stateOpt.flatMap(s => memberships.get((job.actor, s.workspaceId)).flatten)
          // GUARD RECHECK just before the effect is handed out (spec §2.5): re-run the PURE
          // decision on CURRENT facts (grants, ownership, pinned revision, lifecycle,
          // top-level, cascade, hidden — the job's own state is EXCLUDED from the in-flight
          // fold). The M4-D2 scoped archive exception applies exactly as at submission (the
          // owner may still delete their archived-hidden row via the trusted Archive record).
          // Anything but a fresh Accepted CANCELS the job HERE — cancelled work never reaches
          // the adapter.
          val guardsHold = stateOpt.exists { state =>
            val effectiveState =
              if state.ownership == Ownership.Owned(job.actor) &&
                isArchivedHiddenPG(conn, forestId, state)
              then state.copy(hidden = false)
              else state
            val facts = manageFactsPG(conn, forestId, job.conversationId, job.actor,
              Some((job.actor, job.commandId)))
            ManageDecision.decide(
              effectiveState, job.actor, job.action,
              ManageTarget(job.conversationId, job.observedRev),
              ManageDecision.manageAuthorized(membership, job.actor, state.workspaceId),
              facts) match
              case ManageOutcome.Accepted(_) => true
              case _                         => false
          }
          if !guardsHold then
            val cancelled = using(conn.prepareStatement(
              """UPDATE manage_jobs
                |SET state = 'cancelled', reason = 'accessRevoked', settled_at = ?
                |WHERE forest_id = ? AND actor_id = ? AND command_id = ? AND conversation_id = ?
                |  AND state = 'queued'""".stripMargin)) { ps =>
              ps.setLong(1, nowMillis)
              ps.setString(2, forestId.value)
              ps.setString(3, job.actor.value)
              ps.setString(4, job.commandId.value)
              ps.setString(5, job.conversationId.value)
              ps.executeUpdate()
            }
            if cancelled == 1 then
              insertManageAuditPG(conn, forestId, job.actor, job.conversationId, job.commandId,
                ManageJobState.wireKey(ManageJobState.Cancelled), job.observedRev)
          else
            val attempt = queryOption(conn,
              """UPDATE manage_jobs
                |SET state = 'dispatched', attempt = attempt + 1, dispatched_at = ?
                |WHERE forest_id = ? AND actor_id = ? AND command_id = ? AND conversation_id = ?
                |  AND state = 'queued'
                |RETURNING attempt""".stripMargin,
              st => {
                st.setLong(1, nowMillis)
                st.setString(2, forestId.value)
                st.setString(3, job.actor.value)
                st.setString(4, job.commandId.value)
                st.setString(5, job.conversationId.value)
              })(_.getLong(1))
            attempt.foreach { a =>
              jobs += job.copy(
                state = ManageJobState.Dispatched, attempt = a, dispatchedAt = Some(nowMillis))
            }
        }
        jobs.result()
    }

  def manageAbandoned(
      forestId: ForestId,
      dispatchedThroughMillis: Long,
      limit: Int,
  ): List[ManageJob] =
    val bounded = ManageDecision.validateTakeLimit(limit)
    inRead { conn =>
      // READ-ONLY recovery (spec §2.5): DISPATCHED/UNCERTAIN jobs at or before the threshold,
      // ordered by dispatch age then conversation id — the ALREADY-ASSIGNED attempt tokens.
      // Safe to call repeatedly/concurrently: it changes no state; settle's CAS (monotonic
      // attempts, absorbing terminal states) admits exactly one effect per dispatch (no ABA).
      // Transfers of the target stay BLOCKED while these jobs are unresolved.
      queryList(conn,
        s"""SELECT $manageJobColumns
           |FROM manage_jobs
           |WHERE forest_id = ? AND state IN ('dispatched', 'uncertain')
           |  AND dispatched_at <= ?
           |ORDER BY dispatched_at, conversation_id
           |LIMIT ?""".stripMargin,
        st => {
          st.setString(1, forestId.value)
          st.setLong(2, dispatchedThroughMillis)
          st.setInt(3, bounded)
        }) { rs => rowToManageJob(rs, forestId) }
    }

  def settleManage(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      conversationId: ConversationId,
      expectedAttempt: Long,
      outcome: ManageSettleOutcome,
      nowMillis: Long,
  ): ManageSettleReply =
    inTransaction { conn =>
      // Lock order (M3-compatible): topology advisory lock -> job row FIRST -> conversation row
      // -> forest head LAST (Applied). The topology lock serialises the settle's projection
      // refresh against concurrent ingest writers / topology mutations (same namespace as
      // takeManageWork).
      lockTopology(conn, forestId)
      queryOption(conn,
        s"""SELECT $manageJobColumns
           |FROM manage_jobs
           |WHERE forest_id = ? AND actor_id = ? AND command_id = ? AND conversation_id = ?
           |FOR UPDATE""".stripMargin,
        st => {
          st.setString(1, forestId.value); st.setString(2, actor.value)
          st.setString(3, commandId.value); st.setString(4, conversationId.value)
        }) { rs => rowToManageJob(rs, forestId) } match
        case None => ManageSettleReply.Unknown
        case Some(job) =>
          // Guarded CAS (spec §2.5): only the exact dispatched attempt may settle; anything
          // else (duplicate delivery, stale receipt, never dispatched, already terminal) is
          // Stale with NO state change. Attempts are monotonic and terminal states absorb —
          // an old token can never re-match a newer dispatch (no ABA). An UNCERTAIN job
          // re-settles on the SAME attempt token (manageAbandoned hands it back): the CAS
          // admits dispatched AND uncertain, never a terminal state.
          if (job.state != ManageJobState.Dispatched && job.state != ManageJobState.Uncertain)
            || job.attempt != expectedAttempt then
            ManageSettleReply.Stale
          else
            outcome match
              case ManageSettleOutcome.Applied =>
                applyManageEffectPG(conn, job, nowMillis)
              case ManageSettleOutcome.Rejected(reason) =>
                // Job terminal Cancelled with the reason; NO effect, NO journal — a corrected
                // attempt is a NEW explicit command, always allowed (no retry channel).
                val updated = casManageJobStatePG(conn, forestId, job,
                  ManageJobState.Cancelled, Some(reason), nowMillis)
                if updated != 1 then ManageSettleReply.Stale
                else
                  insertManageAuditPG(conn, forestId, actor, conversationId, commandId,
                    ManageJobState.wireKey(ManageJobState.Cancelled), job.observedRev)
                  // The frozen reply vocabulary carries the committed settle as Applied(action):
                  // "committed exactly once" — NOT "the effect was applied" (m4-pg.md).
                  ManageSettleReply.Applied(job.action)
              case ManageSettleOutcome.Uncertain(reason) =>
                // Job state Uncertain: transfers stay BLOCKED; recoverable via manageAbandoned
                // + adapter lookup + a guarded re-settle (the same attempt CAS). Never invent
                // a second effect. The committed settle answers Applied(action) — the durable
                // job state (Uncertain, visible via manageReceipt jobState and manageAbandoned)
                // is the authoritative discriminator (m4-pg.md).
                val updated = casManageJobStatePG(conn, forestId, job,
                  ManageJobState.Uncertain, Some(reason), nowMillis)
                if updated != 1 then ManageSettleReply.Stale
                else
                  insertManageAuditPG(conn, forestId, actor, conversationId, commandId,
                    ManageJobState.wireKey(ManageJobState.Uncertain), job.observedRev)
                  ManageSettleReply.Applied(job.action)
    }

  private val manageJobColumns =
    "forest_id, conversation_id, actor_id, action, command_id, observed_rev, state, attempt, " +
      "queued_at, dispatched_at, reason"

  private def rowToManageJob(rs: ResultSet, forestId: ForestId): ManageJob =
    ManageJob(
      forestId = forestId,
      conversationId = ConversationId(rs.getString("conversation_id")),
      actor = ActorId(rs.getString("actor_id")),
      action = ManageAction.fromWireKey(rs.getString("action")),
      commandId = CommandId(rs.getString("command_id")),
      observedRev = rs.getLong("observed_rev"),
      state = ManageJobState.fromWireKey(rs.getString("state")),
      attempt = rs.getLong("attempt"),
      queuedAt = rs.getLong("queued_at"),
      dispatchedAt = nullableLong(rs, "dispatched_at"),
      reason = Option(rs.getString("reason")),
    )

  private def insertManageJobPG(
      conn: Connection,
      request: ManageRequest,
      target: ManageTarget,
      nowMillis: Long,
  ): Unit =
    using(conn.prepareStatement(
      """INSERT INTO manage_jobs (forest_id, actor_id, command_id, conversation_id, action,
                           | observed_rev, state, attempt, queued_at)
        | VALUES (?, ?, ?, ?, ?, ?, 'queued', 0, ?)""".stripMargin)) { ps =>
      ps.setString(1, request.forestId.value)
      ps.setString(2, request.actor.value)
      ps.setString(3, request.commandId.value)
      ps.setString(4, target.conversationId.value)
      ps.setString(5, ManageAction.wireKey(request.action))
      ps.setLong(6, target.observedRev)
      ps.setLong(7, nowMillis)
      ps.executeUpdate()
      ()
    }

  /** Persist the decided batch outcomes (request order) for exact-input replay: the receipt
   *  header (action + fingerprint) plus the EXACT ordered per-target input + outcome rows. */
  private def insertManageResultsPG(
      conn: Connection,
      request: ManageRequest,
      decided: List[(ManageTarget, ManageOutcome)],
      nowMillis: Long,
  ): Unit =
    using(conn.prepareStatement(
      """INSERT INTO manage_receipts (forest_id, actor_id, command_id, action, input_hash, created_at)
        | VALUES (?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, request.forestId.value)
      ps.setString(2, request.actor.value)
      ps.setString(3, request.commandId.value)
      ps.setString(4, ManageAction.wireKey(request.action))
      ps.setString(5, ManageRequest.inputFingerprint(request))
      ps.setLong(6, nowMillis)
      ps.executeUpdate()
      ()
    }
    decided.zipWithIndex.foreach { case ((target, outcome), pos) =>
      using(conn.prepareStatement(
        """INSERT INTO manage_receipt_results (forest_id, actor_id, command_id, position,
                             | conversation_id, observed_rev, outcome_kind, outcome_rev)
          | VALUES (?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
        ps.setString(1, request.forestId.value)
        ps.setString(2, request.actor.value)
        ps.setString(3, request.commandId.value)
        ps.setInt(4, pos)
        ps.setString(5, target.conversationId.value)
        ps.setLong(6, target.observedRev)
        ps.setString(7, ManageOutcome.wireKey(outcome))
        ps.setLong(8, ManageOutcome.revision(outcome))
        ps.executeUpdate()
        ()
      }
    }

  /** The durable receipt of a management batch: (action, exact pinned targets, recorded
   *  outcomes in request order). `None` when no receipt exists for the key. */
  private def readManageReceiptPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
  ): Option[(ManageAction, List[ManageTarget], List[(String, Long)])] =
    val header = queryOption(conn,
      "SELECT action FROM manage_receipts WHERE forest_id = ? AND actor_id = ? AND command_id = ?",
      st => {
        st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, commandId.value)
      })(rs => ManageAction.fromWireKey(rs.getString(1)))
    header.map { action =>
      val rows = queryList(conn,
        """SELECT conversation_id, observed_rev, outcome_kind, outcome_rev
          |FROM manage_receipt_results
          |WHERE forest_id = ? AND actor_id = ? AND command_id = ?
          |ORDER BY position""".stripMargin,
        st => {
          st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, commandId.value)
        }) { rs =>
          (ConversationId(rs.getString(1)), rs.getLong(2), rs.getString(3), rs.getLong(4))
        }
      (action, rows.map { case (cid, rev, _, _) => ManageTarget(cid, rev) },
        rows.map { case (_, _, kind, rev) => (kind, rev) })
    }

  /** Replay/re-serve a recorded management reply, RE-AUTHORISED PER TARGET (spec §2.4): a
   *  target whose workspace access (Read+Manage membership) was lost — or whose conversation
   *  is now hidden/foreign — answers Unavailable with jobState = None (the recorded outcome is
   *  never disclosed). Accessible targets carry their re-authorised CURRENT job state; targets
   *  with no job default to None. Everything else replays VERBATIM. */
  private def replayManageReplyPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      recorded: (ManageAction, List[ManageTarget], List[(String, Long)]),
      replayed: Boolean,
  ): ManageReply =
    val (action, targets, results) = recorded
    ManageReply(
      commandId = commandId,
      action = action,
      replayed = replayed,
      results = targets.zip(results).map { case (target, (kind, rev)) =>
        // M4-C3 re-authorisation (memory parity + integration): Read+Manage is ALWAYS
        // required (deny-by-default — a newly unauthorized target is never disclosed); a
        // HIDDEN row stays disclosed ONLY via the scoped exceptions in
        // [[receiptHiddenExceptionPG]] (a GENERIC hidden row / a foreign owner / a released
        // row stays strictly opaque).
        val accessible =
          loadConversationScope(conn, target.conversationId).exists { case (fid, ws, hidden) =>
            fid == forestId &&
            loadMembership(conn, forestId, actor, ws).exists(m =>
              m.grants.contains(StoreGrant.Read) && m.grants.contains(StoreGrant.Manage)) &&
            (!hidden || receiptHiddenExceptionPG(
              conn, forestId, actor, commandId, action, target, kind, rev))
          }
        if !accessible then ManageResult(target, ManageOutcome.Unavailable, None)
        else
          ManageResult(target, outcomeFromWirePG(kind, rev),
            currentManageJobStatePG(conn, forestId, actor, commandId, target.conversationId))
      },
    )

  /** The receipt-replay exceptions for a HIDDEN row (M4-C3; memory parity + integration —
   *  `MemoryStore.replayManageReceipt` mirrors the same two branches). (a) The M4-D2 scoped
   *  OWNER-ARCHIVE exception: the requester's OWN conversation archived by a TRUSTED Archive
   *  record (store-level Archived or the observer ingest record) — the archive is the
   *  confirmed effect the receipt confirms, so the owner's Read+Manage keeps their accepted
   *  command (incl. the applied job) visible; NEVER after an owner release (the owner check
   *  fails once ownership is gone) and NEVER for a generic hidden row. (b) The applied-DELETE
   *  exception (integration): the requester may learn their OWN applied delete ONLY via the
   *  EXACT original accepted Delete receipt — matching command+target+revision, a terminal
   *  Applied job at the same revision, and the same preserved owner revision on the trusted
   *  Deleted tombstone — so the UI never reports hidden after confirmation without the
   *  applied job status. The tombstone itself is NEVER disclosed (no MyClaim / row facts /
   *  history — the receipt only); fresh submissions for a hidden deleted target stay
   *  Unavailable for either action; unknown/foreign ids stay strictly opaque. */
  private def receiptHiddenExceptionPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      action: ManageAction,
      target: ManageTarget,
      outcomeKind: String,
      outcomeRev: Long,
  ): Boolean =
    val cid = target.conversationId
    val mstate = managedStateOfPG(conn, cid)
    // (a) The M4-D2 owner-archive exception (isArchivedHiddenPG's trusted-record fold +
    // ownership; the hidden branch is already established at the call site).
    val archiveException =
      mstate != ManageState.Deleted &&
        (mstate == ManageState.Archived || observerArchiveRecordPG(conn, forestId, cid)) &&
        ownerOfPG(conn, cid).contains(actor)
    // (b) The applied-DELETE exception: the exact original accepted Delete receipt +
    // terminal Applied job at the same revision + the trusted Deleted tombstone preserving
    // the SAME owner revision for the requester.
    val deleteException =
      action == ManageAction.Delete &&
        outcomeKind == "accepted" &&
        outcomeRev == target.observedRev &&
        existsPG(conn,
          """SELECT 1 FROM manage_jobs
            |WHERE forest_id = ? AND actor_id = ? AND command_id = ? AND conversation_id = ?
            |  AND state = 'applied' AND observed_rev = ?""".stripMargin,
          st => {
            st.setString(1, forestId.value); st.setString(2, actor.value)
            st.setString(3, commandId.value); st.setString(4, cid.value)
            st.setLong(5, target.observedRev)
          }) &&
        mstate == ManageState.Deleted &&
        queryOption(conn,
          """SELECT owner_id, claim_rev FROM conversations
            |WHERE forest_id = ? AND conversation_id = ?""".stripMargin,
          st => { st.setString(1, forestId.value); st.setString(2, cid.value) }) { rs =>
            (Option(rs.getString(1)).map(ActorId.apply), rs.getLong(2))
          }.exists { case (owner, rev) => owner.contains(actor) && rev == target.observedRev }
    archiveException || deleteException

  private def outcomeFromWirePG(kind: String, rev: Long): ManageOutcome = kind match
    case "accepted"    => ManageOutcome.Accepted(rev)
    case "noop"        => ManageOutcome.Noop(rev)
    case "unavailable" => ManageOutcome.Unavailable
    case "notOwner"    => ManageOutcome.NotOwner(rev)
    case "conflict"    => ManageOutcome.Conflict(rev)
    case "blocked"     => ManageOutcome.Blocked
    case "ineligible"  => ManageOutcome.Ineligible(rev)
    case other         => throw new SQLException(s"unknown manage outcome kind: $other")

  /** The CURRENT job state of one target (re-authorised replay refill; None when no job). */
  private def currentManageJobStatePG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      conversationId: ConversationId,
  ): Option[ManageJobState] =
    queryOption(conn,
      """SELECT state FROM manage_jobs
        |WHERE forest_id = ? AND actor_id = ? AND command_id = ? AND conversation_id = ?""".stripMargin,
      st => {
        st.setString(1, forestId.value); st.setString(2, actor.value)
        st.setString(3, commandId.value); st.setString(4, conversationId.value)
      })(rs => ManageJobState.fromWireKey(rs.getString(1)))

  private def insertManageAuditPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      conversationId: ConversationId,
      commandId: CommandId,
      outcomeKind: String,
      rev: Long,
  ): Unit =
    // Management NEVER changes ownership or claim_rev: rev_before = rev_after (the audit of a
    // refusal records the real observed revision, mirroring the M1 audit discipline).
    using(conn.prepareStatement(
      """INSERT INTO audit (forest_id, actor_id, conversation_id, command_id, outcome_kind,
                           | rev_before, rev_after)
        | VALUES (?, ?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, forestId.value)
      ps.setString(2, actor.value)
      ps.setString(3, conversationId.value)
      ps.setString(4, commandId.value)
      ps.setString(5, outcomeKind)
      ps.setLong(6, rev)
      ps.setLong(7, rev)
      ps.executeUpdate()
      ()
    }

  /** The guarded job-state CAS (spec §2.5): exactly-once transition out of Dispatched/UNCERTAIN
   *  with the exact attempt token; anything else is Stale with NO state change. Only TERMINAL
   *  states (Applied/Cancelled) record settled_at — Uncertain is recoverable, never terminal. */
  private def casManageJobStatePG(
      conn: Connection,
      forestId: ForestId,
      job: ManageJob,
      newState: ManageJobState,
      reason: Option[String],
      nowMillis: Long,
  ): Int =
    val terminal = ManageJobState.isTerminal(newState)
    using(conn.prepareStatement(
      s"""UPDATE manage_jobs
         |SET state = ?, reason = ?, ${if terminal then "settled_at = ?" else "settled_at = settled_at"}
         |WHERE forest_id = ? AND actor_id = ? AND command_id = ? AND conversation_id = ?
         |  AND state IN ('dispatched', 'uncertain') AND attempt = ?""".stripMargin)) { ps =>
      var idx = 1
      ps.setString(idx, ManageJobState.wireKey(newState)); idx += 1
      reason match
        case Some(r) => ps.setString(idx, r); idx += 1
        case None    => ps.setNull(idx, Types.VARCHAR); idx += 1
      if terminal then
        ps.setLong(idx, nowMillis); idx += 1
      ps.setString(idx, forestId.value); idx += 1
      ps.setString(idx, job.actor.value); idx += 1
      ps.setString(idx, job.commandId.value); idx += 1
      ps.setString(idx, job.conversationId.value); idx += 1
      ps.setLong(idx, job.attempt)
      ps.executeUpdate()
    }

  /** settle Applied, EXACTLY ONCE: CAS the job Dispatched -> Applied, then persist the pure
   *  [[ManageEffect]] + audit + journal + head + wake-up in the SAME transaction. The
   *  conversation row is locked and the PRESERVED owner/rev read under that lock; management
   *  never writes ownership or claim_rev. */
  private def applyManageEffectPG(
      conn: Connection,
      job: ManageJob,
      nowMillis: Long,
  ): ManageSettleReply =
    val updated = casManageJobStatePG(conn, job.forestId, job, ManageJobState.Applied, None, nowMillis)
    if updated != 1 then ManageSettleReply.Stale
    else
      loadConversationForUpdate(conn, job.forestId, job.conversationId) match
        case None =>
          // The target row vanished between dispatch and settle: fail loud (the transaction
          // aborts; NOTHING commits). Fail closed.
          throw new SQLException("manage settle target conversation row missing")
        case Some(state) =>
          val prior = managedStateOfPG(conn, job.conversationId)
          val effect = ManageDecision.effect(job.action, prior,
            ManageOutcome.Accepted(job.observedRev))
          effect match
            case ManageEffect.NoChange =>
              // Defensive edge (practically unreachable: a competing job is cancelled at
              // dispatch by the in-flight guard): the end state already holds, the row is
              // NOT written twice, and the committed settle still records audit + journal
              // (memory parity — exactly-once is preserved at the conversation level).
              journalManagePG(conn, job, ManageAction.wireKey(job.action), state)
              insertManageAuditPG(conn, job.forestId, job.actor, job.conversationId,
                job.commandId, ManageJobState.wireKey(ManageJobState.Applied), state.claimRev)
              ManageSettleReply.Applied(job.action)
            case ManageEffect.Archive =>
              // M4-D2 (M3 managed-archive parity): an explicit archive HIDES the row
              // (archived = true + hidden = true) — it leaves lookups/windows/resolve/history;
              // owner/rev are PRESERVED; the owner keeps the SCOPED MyClaims / explicit
              // Release / manage exceptions via the trusted Archive record (isArchivedHiddenPG).
              using(conn.prepareStatement(
                """UPDATE conversations SET archived = TRUE, hidden = TRUE
                  |WHERE conversation_id = ? AND forest_id = ?""".stripMargin)) { ps =>
                ps.setString(1, job.conversationId.value)
                ps.setString(2, job.forestId.value)
                ps.executeUpdate()
                ()
              }
              upsertManagedStatePG(conn, job.forestId, job.conversationId,
                ManageAction.wireKey(job.action), "archived", nowMillis)
              upsertIngestManagedForManagePG(conn, job.forestId, job.conversationId,
                ManageAction.wireKey(job.action), nowMillis)
              // Bounded affected-tree projection refresh BEFORE the head advances (the M3
              // pipeline discipline): node_flat merges conversation hidden/archived LIVE, so
              // the window/resolve reads never disclose a stale managed state.
              refreshManagedTreePG(conn, job.forestId, job.conversationId)
              insertManageAuditPG(conn, job.forestId, job.actor, job.conversationId,
                job.commandId, ManageJobState.wireKey(ManageJobState.Applied), state.claimRev)
              journalManagePG(conn, job, "archive", state)
              ManageSettleReply.Applied(job.action)
            case ManageEffect.Delete =>
              // Terminal tombstone: hidden = true (+ archived, matching the ingest delete
              // precedence); the tombstone PRESERVES owner_id and claim_rev exactly (plan §3.3)
              // and survives new ingest batches (the ensureRoot managed-state override).
              using(conn.prepareStatement(
                """UPDATE conversations SET hidden = TRUE, archived = TRUE
                  |WHERE conversation_id = ? AND forest_id = ?""".stripMargin)) { ps =>
                ps.setString(1, job.conversationId.value)
                ps.setString(2, job.forestId.value)
                ps.executeUpdate()
                ()
              }
              upsertManagedStatePG(conn, job.forestId, job.conversationId,
                ManageAction.wireKey(job.action), "deleted", nowMillis)
              upsertIngestManagedForManagePG(conn, job.forestId, job.conversationId,
                ManageAction.wireKey(job.action), nowMillis)
              // The tombstone must hide IMMEDIATELY (no stale window disclosure): the same
              // bounded affected-tree refresh merges conversations.hidden live into node_flat.
              refreshManagedTreePG(conn, job.forestId, job.conversationId)
              insertManageAuditPG(conn, job.forestId, job.actor, job.conversationId,
                job.commandId, ManageJobState.wireKey(ManageJobState.Applied), state.claimRev)
              journalManagePG(conn, job, "delete", state)
              ManageSettleReply.Applied(job.action)

  /** Bounded affected-tree projection refresh for the applied management effect (m4-pg.md):
   *  the conversation's own nodes seed the refresh (top-level is guaranteed by the dispatch
   *  guard, so the refresh is exactly the conversation's tree); [[ProjectionOps]] merges
   *  conversation hidden/archived LIVE into node_flat BEFORE the head advances — window/resolve
   *  never disclose a stale managed state (the M3 pipeline's refresh discipline, reused). */
  private def refreshManagedTreePG(
      conn: Connection,
      forestId: ForestId,
      conversationId: ConversationId,
  ): Unit =
    val seeds = queryList(conn,
      "SELECT node_id FROM nodes WHERE forest_id = ? AND conversation_id = ?",
      st => { st.setString(1, forestId.value); st.setString(2, conversationId.value)
    })(rs => NodeId(rs.getString(1)))
    ProjectionOps.refreshAfterIngest(conn, forestId.value, seeds)

  /** The M1/M2 atomic settle contract: advance the transactional head FIRST (its forests-row
   *  lock serialises concurrent changers), journal the resulting head as the commit position,
   *  then the wake-up hint. revBefore = revAfter = the PRESERVED revision; ownerAfter = the
   *  PRESERVED owner (management never changes ownership — m4-management.md §2.3). */
  private def journalManagePG(
      conn: Connection,
      job: ManageJob,
      op: String,
      state: ConversationState,
  ): Unit =
    val newHead = updateHead(conn, job.forestId)
    val ownerAfter = state.ownership match
      case Ownership.Owned(by) => Some(by.value)
      case Ownership.Unowned   => None
    using(conn.prepareStatement(
      """INSERT INTO journal
        | (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
        | VALUES (?, ?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, job.forestId.value)
      ps.setString(2, job.conversationId.value)
      ps.setString(3, op)
      ps.setLong(4, state.claimRev)
      ps.setLong(5, state.claimRev)
      ownerAfter match
        case Some(o) => ps.setString(6, o)
        case None    => ps.setNull(6, Types.VARCHAR)
      ps.setLong(7, newHead)
      ps.executeUpdate()
      ()
    }
    notifyJournal(conn, job.forestId)

  private def upsertManagedStatePG(
      conn: Connection,
      forestId: ForestId,
      conversationId: ConversationId,
      action: String,
      state: String,
      nowMillis: Long,
  ): Unit =
    using(conn.prepareStatement(
      """INSERT INTO managed_state (conversation_id, forest_id, action, state, updated_at)
        | VALUES (?, ?, ?, ?, ?)
        | ON CONFLICT (conversation_id) DO UPDATE SET
        |   forest_id = EXCLUDED.forest_id, action = EXCLUDED.action,
        |   state = EXCLUDED.state, updated_at = EXCLUDED.updated_at""".stripMargin)) { ps =>
      ps.setString(1, conversationId.value)
      ps.setString(2, forestId.value)
      ps.setString(3, action)
      ps.setString(4, state)
      ps.setLong(5, nowMillis)
      ps.executeUpdate()
      ()
    }

  /** Reuse of the M3 ingest managed domain (m4-pg.md): the applied management action is
   *  recorded as a CONFIRMED LOCAL ingest_managed record (event_id NULL — wins exact ties)
   *  with the settle clock, so later ingest batches respect it through the existing reducer
   *  precedence (delete is terminal; the archive clock outruns producer clocks). A producer
   *  'delete' record is never overwritten. Only canonical canvas conversations are keyed (the
   *  bare uuid — the reducer's key); ingest never syncs non-canvas conversations, so their
   *  tombstones survive new ingest untouched. */
  private def upsertIngestManagedForManagePG(
      conn: Connection,
      forestId: ForestId,
      conversationId: ConversationId,
      action: String, // "archive" | "delete"
      nowMillis: Long,
  ): Unit =
    IngestProjection.canvasUuid(NodeId(conversationId.value)).foreach { uuid =>
      using(conn.prepareStatement(
        """INSERT INTO ingest_managed (forest_id, conversation_id, action, changed, event_id)
          | VALUES (?, ?, ?, ?, NULL)
          | ON CONFLICT (forest_id, conversation_id) DO UPDATE SET
          |   action = EXCLUDED.action, changed = EXCLUDED.changed, event_id = EXCLUDED.event_id
          | WHERE ingest_managed.action <> 'delete'""".stripMargin)) { ps =>
        ps.setString(1, forestId.value)
        ps.setString(2, uuid)
        ps.setString(3, action)
        ps.setDouble(4, nowMillis / 1000.0)
        ps.executeUpdate()
        ()
      }
    }

  // ---- ExplanationStore (tools/engine/m4-management.md §4) -------------------------------
  //
  // CONFIGURED (default disabled, fail-closed), REQUEST-ONLY (no retry channel, nothing
  // schedules or auto-retries), SYNTHETIC ONLY (the store never performs an external action;
  // the worker driver pulls bounded work and settles), BOUNDED visible evidence, guards at
  // acceptance AND dispatch, requester-only status. The event identity is the OPAQUE DECIMAL
  // node_events.seq string disambiguated by nodeId — never a raw producer event id.

  def requestExplanation(request: ExplanationRequest, nowMillis: Long): ExplanationViewOrRefusal =
    // (1) Shape validation BEFORE anything is reserved (opaque decimal seq; non-empty ids).
    ExplanationRequest.validate(request)
    inTransaction { conn =>
      lockCommandKey(conn, request.forestId, request.actor, request.commandId)
      if explainKeyConflictPG(conn, request.forestId, request.actor, request.commandId) then
        throw new CommandIdReuse(request.commandId)
      // PRIVATE refusal receipt replay: identical input (EXACT stored fields) replays the
      // recorded refusal forever — a grant added later never silently turns the refused
      // command into a job; different input is CommandIdReuse. No job, no disclosure.
      readExplanationRefusalPG(conn, request.forestId, request.actor, request.commandId) match
        case Some((refusalKind, convId, nodeId, seq)) =>
          if !ExplanationRequest.matches(request, ConversationId(convId), NodeId(nodeId), EventId(seq)) then
            throw new CommandIdReuse(request.commandId)
          ExplanationViewOrRefusal.Refused(ExplanationRefusal.fromWireKey(refusalKind), replayed = true)
        case None =>
          readExplanationJobPG(conn, request.forestId, request.actor, request.commandId, lock = false) match
            case Some(row) =>
              // Identical input re-checks access and returns the recorded view; a DIFFERENT
              // input under the same ID is CommandIdReuse.
              if !ExplanationRequest.matches(request, row.conversationId, row.nodeId, row.eventSeq) then
                throw new CommandIdReuse(request.commandId)
              else
                // The guard fold re-runs on CURRENT facts: disabled still wins over every
                // other guard, and a job whose guards no longer hold is never re-served as a
                // view (the recorded view is requester-only and the re-check is per call).
                val membership = explanationMembershipPG(conn, request.forestId, request.actor,
                  row.conversationId, lock = false)
                val facts = explanationFactsPG(conn, request.forestId, request)
                ExplanationGuards.decide(explanationConfig, membership, facts) match
                  case Some(refusal) =>
                    ExplanationViewOrRefusal.Refused(refusal, replayed = true)
                  case None
                      if !explanationEvidenceVisiblePG(conn, request.forestId, request.actor,
                        row.conversationId, row.nodeId, row.eventSeq) =>
                    // FULL-evidence re-authorization (coordinator guard directive): the recorded
                    // view is re-served ONLY while the SPECIFIC node + event remain visible —
                    // an absent node/event or a hidden/archived row anywhere in the FULL
                    // ancestry chain never re-discloses evidence (no leak).
                    ExplanationViewOrRefusal.Refused(
                      ExplanationRefusal.ConversationUnavailable, replayed = true)
                  case None =>
                    ExplanationViewOrRefusal.Job(explanationViewOfPG(conn, row))
            case None =>
              // Guards at acceptance (spec §4.3): disabled wins over EVERY other guard; the
              // refusal is reserved as a PRIVATE refusal receipt (+ audit) with no job. The
              // grant rows are locked so a committed revoke serialises against acceptance.
              val membership = explanationMembershipPG(conn, request.forestId, request.actor,
                request.conversationId, lock = true)
              val facts = explanationFactsPG(conn, request.forestId, request)
              ExplanationGuards.decide(explanationConfig, membership, facts) match
                case Some(refusal) =>
                  reserveExplanationRefusalPG(conn, request, refusal, nowMillis)
                case None =>
                  // Reserve ONE job (Pending) carrying the requester, the command and the
                  // SAFE CLOSED diagnostic; receipt + audit in the same transaction.
                  val lookup = explanationEventLookupPG(conn, request.nodeId, request.eventSeq)
                  val diagnostic = lookup match
                    case Some(l) =>
                      explanationDiagnosticPG(conn, request.forestId, request.nodeId, l.kindWire)
                    case None =>
                      // Unreachable: the guard fold passed, so the event row exists.
                      throw new SQLException("explanation event row vanished between guard and reserve")
                  insertExplanationJobPG(conn, request, diagnostic, nowMillis)
                  insertExplanationAuditPG(conn, request.forestId, request.actor,
                    request.conversationId, request.commandId,
                    ExplanationState.wireKey(ExplanationState.Pending))
                  ExplanationViewOrRefusal.Job(ExplanationView(
                    forestId = request.forestId,
                    commandId = request.commandId,
                    conversationId = request.conversationId,
                    nodeId = request.nodeId,
                    eventSeq = request.eventSeq,
                    requestedBy = request.actor,
                    state = ExplanationState.Pending,
                    createdAt = nowMillis,
                    updatedAt = nowMillis,
                    attempt = 0L,
                    reason = None,
                    report = None,
                  ))
      }

  def explanationStatus(
      actor: ActorId,
      forestId: ForestId,
      commandId: CommandId,
  ): Option[ExplanationView] =
    inRead { conn =>
      // Requester-only status lookup keyed by (actor, forest, COMMAND ID): the recorded view
      // iff a job exists AND the FULL evidence re-authorization holds — NOT merely a
      // conversation check: the SPECIFIC node and event must still be visible, FAILING CLOSED
      // on an absent node/event or a hidden/archived row anywhere in the FULL ancestry chain
      // (coordinator guard directive; memory parity with `ancestryChain`). `None` never leaks
      // a state, report or revision.
      readExplanationJobPG(conn, forestId, actor, commandId, lock = false) match
        case None => None
        case Some(row) =>
          if explanationEvidenceVisiblePG(conn, forestId, actor, row.conversationId,
                row.nodeId, row.eventSeq)
          then Some(explanationViewOfPG(conn, row))
          else None
    }

  def takeExplanationWork(forestId: ForestId, limit: Int, nowMillis: Long): List[ExplanationJob] =
    val bounded = ExplanationGuards.validateTakeLimit(limit)
    inTransaction { conn =>
      // Bounded ORDERED dequeue (ORDER BY created_at, conversation_id, event_seq; FOR UPDATE
      // SKIP LOCKED). Guards are RECHECKED just before the effect is handed out (Read +
      // conversation visibility + the failure signal still holds); a job whose guards no
      // longer hold is CANCELLED (Failed, reason accessRevoked, audited) in the same
      // transaction and NOT returned. Returned jobs are marked Dispatched with attempt + 1
      // (the settle CAS token); the synthetic adapter effect happens OUTSIDE the transaction.
      lockTopology(conn, forestId)
      val candidates = queryList(conn,
        s"""SELECT $explanationJobColumns
           |FROM explanation_jobs
           |WHERE forest_id = ? AND state = 'pending'
           |ORDER BY created_at, conversation_id, event_seq
           |FOR UPDATE SKIP LOCKED
           |LIMIT ?""".stripMargin,
        st => { st.setString(1, forestId.value); st.setInt(2, bounded) }) { rs =>
        rowToExplanationJob(rs, forestId)
      }
      if candidates.isEmpty then Nil
      else
        val locked = candidates.map(_.conversationId).distinct.sortBy(_.value)
          .flatMap(cid => loadConversationForUpdate(conn, forestId, cid).map(s => (cid, s))).toMap
        val pairs = candidates
          .map(j => (j.requestedBy, locked.get(j.conversationId).map(_.workspaceId)))
          .collect { case (a, Some(ws)) => (a, ws) }.distinct
          .sortBy { case (a, ws) => (a.value, ws.value) }
        val memberships = pairs.map { case (a, ws) =>
          ((a, ws), loadMembershipForUpdate(conn, forestId, a, ws))
        }.toMap
        val jobs = List.newBuilder[ExplanationJob]
        candidates.foreach { job =>
          val request = ExplanationRequest(forestId, job.requestedBy, job.commandId,
            job.conversationId, job.nodeId, job.eventSeq)
          val ws = locked.get(job.conversationId).map(_.workspaceId)
          val membership = ws.flatMap(w => memberships.get((job.requestedBy, w)).flatten)
          val facts = explanationFactsPG(conn, forestId, request)
          ExplanationGuards.decide(explanationConfig, membership, facts) match
            case Some(_) =>
              // Guards no longer hold: CANCELLED (Failed, accessRevoked, audited) — never
              // dispatched, never leaks a reason beyond the stable constant.
              val cancelled = using(conn.prepareStatement(
                """UPDATE explanation_jobs
                  |SET state = 'failed', reason = ?, updated_at = ?
                  |WHERE forest_id = ? AND actor_id = ? AND command_id = ? AND state = 'pending'""".stripMargin)) { ps =>
                ps.setString(1, Explanation.AccessRevokedReason)
                ps.setLong(2, nowMillis)
                ps.setString(3, forestId.value)
                ps.setString(4, job.requestedBy.value)
                ps.setString(5, job.commandId.value)
                ps.executeUpdate()
              }
              if cancelled == 1 then
                insertExplanationAuditPG(conn, forestId, job.requestedBy, job.conversationId,
                  job.commandId, ExplanationState.wireKey(ExplanationState.Failed))
            case None =>
              val attempt = queryOption(conn,
                """UPDATE explanation_jobs
                  |SET state = 'dispatched', attempt = attempt + 1, dispatched_at = ?, updated_at = ?
                  |WHERE forest_id = ? AND actor_id = ? AND command_id = ? AND state = 'pending'
                  |RETURNING attempt""".stripMargin,
                st => {
                  st.setLong(1, nowMillis); st.setLong(2, nowMillis)
                  st.setString(3, forestId.value)
                  st.setString(4, job.requestedBy.value)
                  st.setString(5, job.commandId.value)
                })(_.getLong(1))
              attempt.foreach { a =>
                jobs += job.copy(attempt = a, dispatchedAt = Some(nowMillis))
              }
        }
        jobs.result()
    }

  def explanationAbandoned(
      forestId: ForestId,
      dispatchedThroughMillis: Long,
      limit: Int,
  ): List[ExplanationJob] =
    val bounded = ExplanationGuards.validateTakeLimit(limit)
    inRead { conn =>
      // READ-ONLY recovery (spec §4.5): DISPATCHED jobs at or before the threshold, ordered
      // by dispatch age then (conversation_id, event_seq) — the ALREADY-ASSIGNED attempt
      // tokens. Safe to call repeatedly/concurrently: it changes no state; settle's CAS
      // (monotonic attempts, absorbing terminal states) admits exactly one effect per dispatch
      // (no ABA). The worker re-queries the synthetic adapter and settles the real outcome.
      queryList(conn,
        s"""SELECT $explanationJobColumns
           |FROM explanation_jobs
           |WHERE forest_id = ? AND state = 'dispatched'
           |  AND dispatched_at <= ?
           |ORDER BY dispatched_at, conversation_id, event_seq
           |LIMIT ?""".stripMargin,
        st => {
          st.setString(1, forestId.value)
          st.setLong(2, dispatchedThroughMillis)
          st.setInt(3, bounded)
        }) { rs => rowToExplanationJob(rs, forestId) }
    }

  def settleExplanation(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      expectedAttempt: Long,
      outcome: ExplanationSettleOutcome,
      nowMillis: Long,
  ): ExplanationSettleReply =
    inTransaction { conn =>
      readExplanationJobPG(conn, forestId, actor, commandId, lock = true) match
        case None => ExplanationSettleReply.Unknown
        case Some(job) =>
          // Guarded CAS (spec §4.5): only the exact dispatched attempt may settle; a duplicate
          // or stale settle is Stale with NO state change (absorbing terminal states, no ABA).
          if job.state != ExplanationState.Dispatched || job.attempt != expectedAttempt then
            ExplanationSettleReply.Stale
          else
            outcome match
              case ExplanationSettleOutcome.Ready(report) =>
                // Bound-check against the INJECTED config (spec §4.4): an over-bounded report
                // is recorded as a bounded Failed (reason reportBoundsExceeded) — never a
                // silent truncation and never an unbounded store.
                val withinBounds =
                  try
                    ExplanationReport.check(report, explanationConfig)
                    true
                  catch case _: ExplanationBoundError => false
                if !withinBounds then
                  casExplanationJobPG(conn, forestId, job, ExplanationState.Failed,
                    Some(Explanation.BoundsExceededReason), nowMillis) match
                    case 1 =>
                      insertExplanationAuditPG(conn, forestId, job.requestedBy, job.conversationId,
                        commandId, ExplanationState.wireKey(ExplanationState.Failed))
                      ExplanationSettleReply.Settled(ExplanationState.Failed)
                    case _ => ExplanationSettleReply.Stale
                else
                  casExplanationJobPG(conn, forestId, job, ExplanationState.Ready, None, nowMillis) match
                    case 1 =>
                      storeExplanationReportPG(conn, forestId, job.requestedBy, commandId, report)
                      insertExplanationAuditPG(conn, forestId, job.requestedBy, job.conversationId,
                        commandId, ExplanationState.wireKey(ExplanationState.Ready))
                      ExplanationSettleReply.Settled(ExplanationState.Ready)
                    case _ => ExplanationSettleReply.Stale
              case ExplanationSettleOutcome.Failed(reason) =>
                casExplanationJobPG(conn, forestId, job, ExplanationState.Failed,
                  Some(reason), nowMillis) match
                  case 1 =>
                    insertExplanationAuditPG(conn, forestId, job.requestedBy, job.conversationId,
                      commandId, ExplanationState.wireKey(ExplanationState.Failed))
                    ExplanationSettleReply.Settled(ExplanationState.Failed)
                  case _ => ExplanationSettleReply.Stale
    }

  // Explanation helpers ------------------------------------------------------------

  /** The durable explanation job row as stored: state + clocks + safe-closed diagnostic. */
  private final case class PgExplanationRow(
      forestId: ForestId,
      commandId: CommandId,
      conversationId: ConversationId,
      nodeId: NodeId,
      eventSeq: EventId,
      requestedBy: ActorId,
      state: ExplanationState,
      attempt: Long,
      createdAt: Long,
      updatedAt: Long,
      dispatchedAt: Option[Long],
      reason: Option[String],
      diagnostic: ExplanationDiagnostic,
  )

  private val explanationJobColumns =
    "conversation_id, node_id, event_seq, actor_id, command_id, attempt, created_at, updated_at, " +
      "dispatched_at, reason, diag_kind, diag_activity, diag_state, diag_step, diag_operation, diag_phase"

  private def rowToExplanationJob(rs: ResultSet, forestId: ForestId): ExplanationJob =
    ExplanationJob(
      forestId = forestId,
      commandId = CommandId(rs.getString("command_id")),
      conversationId = ConversationId(rs.getString("conversation_id")),
      nodeId = NodeId(rs.getString("node_id")),
      eventSeq = EventId(rs.getString("event_seq")),
      requestedBy = ActorId(rs.getString("actor_id")),
      attempt = rs.getLong("attempt"),
      createdAt = rs.getLong("created_at"),
      dispatchedAt = nullableLong(rs, "dispatched_at"),
      diagnostic = explanationDiagnosticOf(rs),
    )

  private def rowToExplanationRow(rs: ResultSet, forestId: ForestId): PgExplanationRow =
    PgExplanationRow(
      forestId = forestId,
      commandId = CommandId(rs.getString("command_id")),
      conversationId = ConversationId(rs.getString("conversation_id")),
      nodeId = NodeId(rs.getString("node_id")),
      eventSeq = EventId(rs.getString("event_seq")),
      requestedBy = ActorId(rs.getString("actor_id")),
      state = ExplanationState.fromWireKey(rs.getString("state")),
      attempt = rs.getLong("attempt"),
      createdAt = rs.getLong("created_at"),
      updatedAt = rs.getLong("updated_at"),
      dispatchedAt = nullableLong(rs, "dispatched_at"),
      reason = Option(rs.getString("reason")).filter(_.nonEmpty),
      diagnostic = explanationDiagnosticOf(rs),
    )

  /** The stored SAFE CLOSED diagnostic record: every field nullable/bounded. */
  private def explanationDiagnosticOf(rs: ResultSet): ExplanationDiagnostic =
    ExplanationDiagnostic(
      kind = DiagnosticKind.fromWireKey(rs.getString("diag_kind")),
      activity = Option(rs.getString("diag_activity")).filter(_.nonEmpty),
      state = Option(rs.getString("diag_state")).filter(_.nonEmpty),
      step = Option(rs.getString("diag_step")).filter(_.nonEmpty),
      operation = Option(rs.getString("diag_operation")).filter(_.nonEmpty),
      phase = Option(rs.getString("diag_phase")).filter(_.nonEmpty),
    )

  /** The conversation's workspace IF it exists in this forest (existence + scope only; no
   *  visibility/authorization judgement — the pure guard fold decides, in order). */
  private def conversationWorkspaceInForestPG(
      conn: Connection,
      forestId: ForestId,
      conversationId: ConversationId,
  ): Option[WorkspaceId] =
    loadConversationScope(conn, conversationId).flatMap { case (fid, ws, _) =>
      if fid == forestId then Some(ws) else None
    }

  /** FULL-evidence re-authorization for the explanation status/replay channels (coordinator
   *  guard directive; memory parity with `ancestryChain`): the SPECIFIC node and event must
   *  still be visible — FAIL CLOSED on an absent node/event, a hidden or archived row anywhere
   *  in the FULL ancestry chain, a broken/cyclic chain, or a lost Read grant. Strictly
   *  stronger than the conversation-only check: a node hidden after acceptance (or an
   *  ancestor hidden/archived) never re-discloses evidence. */
  private def explanationEvidenceVisiblePG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      conversationId: ConversationId,
      nodeId: NodeId,
      eventSeq: EventId,
  ): Boolean =
    // (1) The recorded conversation still exists here, is not hidden/archived/deleted, and
    //     the requester still holds Read on its workspace.
    val conversationOk =
      queryOption(conn,
        """SELECT c.hidden, c.workspace_id FROM conversations c
          |WHERE c.conversation_id = ? AND c.forest_id = ?""".stripMargin,
        st => { st.setString(1, conversationId.value); st.setString(2, forestId.value) }) { rs =>
        (rs.getBoolean(1), WorkspaceId(rs.getString(2)))
      } match
        case None => false
        case Some((convHidden, convWs)) =>
          !convHidden &&
          managedStateOfPG(conn, conversationId) != ManageState.Archived &&
          managedStateOfPG(conn, conversationId) != ManageState.Deleted &&
          loadMembership(conn, forestId, actor, convWs).exists(_.grants.contains(StoreGrant.Read))
    // (2) The event row itself must still exist on the node (the opaque decimal identity).
    val eventOk = existsPG(conn,
      "SELECT 1 FROM node_events WHERE node_id = ? AND seq::text = ?",
      st => { st.setString(1, nodeId.value); st.setString(2, eventSeq.value) })
    conversationOk && eventOk &&
      ancestryChainVisiblePG(conn, forestId, actor, nodeId, conversationId)

  /** One hop of the ancestry walk (internal). */
  private final case class AncestryHop(
      nodeId: NodeId,
      parentId: Option[NodeId],
      kind: String,
      workspaceId: WorkspaceId,
      conversationId: ConversationId,
      hidden: Boolean,
      depth: Int,
      convOk: Boolean,
  )

  /** The FULL ancestry walk (memory parity — `ancestryChain`): the node AND EVERY ancestor
   *  must exist in this forest, share ONE workspace (enforced by the walk join), be unhidden,
   *  belong to a visible conversation, and the chain must terminate at a parentless Root.
   *  A missing node, a missing/cross-workspace/cross-forest parent, a cycle or a non-Root
   *  terminator FAILS CLOSED. Read is checked once (the workspace is uniform across the
   *  chain by construction). */
  private def ancestryChainVisiblePG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      nodeId: NodeId,
      conversationId: ConversationId,
  ): Boolean =
    val hops = queryList(conn,
      """WITH RECURSIVE chain AS (
        |  SELECT n.node_id, n.parent_id, n.kind, n.workspace_id, n.conversation_id, n.hidden,
        |         1 AS depth, ARRAY[n.node_id] AS path,
        |         EXISTS (SELECT 1 FROM conversations cv
        |                  WHERE cv.conversation_id = n.conversation_id
        |                    AND cv.forest_id = ? AND cv.hidden = FALSE) AS conv_ok
        |  FROM nodes n
        |  WHERE n.forest_id = ? AND n.node_id = ?
        |  UNION ALL
        |  SELECT p.node_id, p.parent_id, p.kind, p.workspace_id, p.conversation_id, p.hidden,
        |         c.depth + 1, c.path || p.node_id,
        |         EXISTS (SELECT 1 FROM conversations cv
        |                  WHERE cv.conversation_id = p.conversation_id
        |                    AND cv.forest_id = ? AND cv.hidden = FALSE)
        |  FROM chain c
        |  JOIN nodes p ON p.node_id = c.parent_id AND p.forest_id = ?
        |   AND p.workspace_id = c.workspace_id
        |  WHERE NOT p.node_id = ANY(c.path) AND c.depth < 4096
        |)
        |SELECT node_id, parent_id, kind, workspace_id, conversation_id, hidden, depth, conv_ok
        |FROM chain""".stripMargin,
      st => {
        st.setString(1, forestId.value); st.setString(2, forestId.value); st.setString(3, nodeId.value)
        st.setString(4, forestId.value); st.setString(5, forestId.value)
      }) { rs =>
      AncestryHop(
        nodeId = NodeId(rs.getString("node_id")),
        parentId = Option(rs.getString("parent_id")).map(NodeId.apply),
        kind = rs.getString("kind"),
        workspaceId = WorkspaceId(rs.getString("workspace_id")),
        conversationId = ConversationId(rs.getString("conversation_id")),
        hidden = rs.getBoolean("hidden"),
        depth = rs.getInt("depth"),
        convOk = rs.getBoolean("conv_ok"),
      )
    }
    hops match
      case Nil => false // absent node: fail closed
      case base :: rest =>
        // The node's conversation binding must still be the recorded conversation; every hop
        // is unhidden with a visible conversation in the ONE uniform workspace; the Read grant
        // is uniform, so a single check covers the chain.
        base.conversationId == conversationId &&
        hops.forall(h => !h.hidden && h.convOk && h.workspaceId == base.workspaceId) &&
        loadMembership(conn, forestId, actor, base.workspaceId)
          .exists(_.grants.contains(StoreGrant.Read)) &&
        {
          val deepest = rest.foldLeft(base)((a, b) => if b.depth > a.depth then b else a)
          // Termination: a parentless Root ONLY (a Run without a parent, a missing parent, a
          // cycle stop or the depth bound all fail closed).
          deepest.parentId.isEmpty && deepest.kind == "Root"
        }

  /** Read-guard membership for an explanation request (memory parity): the conversation's
   *  workspace when it exists IN THIS FOREST; a foreign conversation resolves through the
   *  actor's membership in this forest for that workspace (fail-closed toward Unauthorized);
   *  a MISSING conversation falls back to the actor's Read membership ANYWHERE in the forest
   *  (the pure fold re-checks the grant — fail-closed toward Unauthorized). */
  private def explanationMembershipPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      conversationId: ConversationId,
      lock: Boolean,
  ): Option[Membership] =
    def load(ws: WorkspaceId): Option[Membership] =
      if lock then loadMembershipForUpdate(conn, forestId, actor, ws)
      else loadMembership(conn, forestId, actor, ws)
    conversationWorkspaceInForestPG(conn, forestId, conversationId) match
      case Some(ws) => load(ws)
      case None =>
        loadConversationScope(conn, conversationId) match
          case Some((_, foreignWs, _)) => load(foreignWs)
          case None =>
            queryOption(conn,
              """SELECT workspace_id FROM membership_grants
                |WHERE forest_id = ? AND actor_id = ? AND permission = 'Read'
                |ORDER BY workspace_id LIMIT 1""".stripMargin,
              st => { st.setString(1, forestId.value); st.setString(2, actor.value) }) { rs =>
              WorkspaceId(rs.getString(1))
            }.flatMap(load)

  /** The [[ExplanationFacts]] fold for one event (computed under the command/topology locks). */
  private def explanationFactsPG(
      conn: Connection,
      forestId: ForestId,
      request: ExplanationRequest,
  ): ExplanationFacts =
    val conversationExists =
      queryOption(conn,
        """SELECT 1 FROM conversations
          |WHERE conversation_id = ? AND forest_id = ?""".stripMargin,
        st => { st.setString(1, request.conversationId.value); st.setString(2, forestId.value)
        })(_ => 1).isDefined
    // Hidden conversations, ARCHIVED rows and deleted tombstones are never explainable (no
    // hidden leak; an archive hides the whole conversation from explanation as well).
    val conversationVisible = conversationExists &&
      managedStateOfPG(conn, request.conversationId) != ManageState.Deleted &&
      managedStateOfPG(conn, request.conversationId) != ManageState.Archived &&
      queryOption(conn,
        """SELECT 1 FROM conversations
          |WHERE conversation_id = ? AND forest_id = ? AND hidden = FALSE""".stripMargin,
        st => { st.setString(1, request.conversationId.value); st.setString(2, forestId.value)
        })(_ => 1).isDefined
    // ONE lookup carries the event kind + its own bounded public state field + the node's
    // scope/visibility. The failure refinement is EVENT-SPECIFIC (the chosen event itself
    // must carry the signal); the diagnostic reads the node's WINNING ingest record (closed
    // producer vocabularies), never the event's raw producer payload.
    val lookup = explanationEventLookupPG(conn, request.nodeId, request.eventSeq)
    // The node CARRYING the event must be visible to the requester (same forest, not hidden,
    // Read on its workspace). A node that is NOT projected (staged-only) is not blocked here
    // — the event's own conversation binding (eventInConversation) is the guard. Folded into
    // eventExists so a hidden/unauthorized node answers EventNotFound (no evidence leak).
    val nodeVisible = lookup.forall(_.nodeScope match
      case None => true
      case Some((nodeForest, nodeHidden, nodeWs)) =>
        nodeForest == forestId && !nodeHidden &&
        loadMembership(conn, forestId, request.actor, nodeWs)
          .exists(_.grants.contains(StoreGrant.Read)))
    val eventExists = lookup.isDefined && nodeVisible
    val eventInConversation =
      lookup.exists(_.nodeConversation.contains(request.conversationId))
    val eventIsFailure = lookup.exists(explanationFailureSignalPG)
    ExplanationFacts(conversationExists, conversationVisible, eventExists,
      eventInConversation, eventIsFailure)

  /** The failure-signal refinement (spec §4.3; memory parity): EVENT-SPECIFIC — the chosen
   *  event ITSELF must carry the failure signal: tool errors and tool diagnostics carry their
   *  kind directly (the closed [[ExplanationGuards.diagnosticKind]] map); an OUTCOME kind is
   *  an ACTUAL failure only when THAT VERY EVENT is a failed outcome (its own bounded public
   *  state field is the run-lifecycle `failed` — any outcome on the node could have set the
   *  node's aggregate marker, so a healthy outcome sharing a node with a failed one is NOT a
   *  failure). Every other kind carries NO failure signal. */
  private def explanationFailureSignalPG(lookup: PgEventLookup): Boolean =
    eventKindFromWirePG(lookup.kindWire).flatMap(ExplanationGuards.diagnosticKind) match
      case None => false
      case Some(DiagnosticKind.FailedOutcome) => lookup.state.contains(RunState.Failed.wire)
      case Some(_) => true

  /** The node's WINNING ingest record (ingest_nodes.record, canonical ProducerJson): the
   *  RunIngest marker discipline source for the explanation failure refinement + diagnostic.
   *  An undecodable record carries NO signal (fail-closed safe for explanations). */
  private def ingestNodeRecordPG(
      conn: Connection, forestId: ForestId, nodeId: NodeId,
  ): Option[NodeRecord] =
    queryOption(conn,
      "SELECT record FROM ingest_nodes WHERE forest_id = ? AND node_id = ?",
      st => { st.setString(1, forestId.value); st.setString(2, nodeId.value) }) { rs =>
      ProducerJson.decodeNode(rs.getString(1))
    }.flatMap {
      case Right(rec) => Some(rec)
      case Left(_)    => None
    }

  /** The event row lookup for the (opaque decimal) identity — ONE query: the event kind +
   *  its own bounded public state field + the node's scope/visibility/conversation. A corrupt
   *  payload fails loud at the jsonb cast (the bridge only ever writes validated JSON).
   *  `seq::text = ?` keeps the opaque decimal key OPAQUE — the interpreter never numerically
   *  interprets it. The raw producer event id is NEVER read here and NEVER disclosed (the
   *  public identity stays the opaque seq + nodeId, spec §4.2). */
  private final case class PgEventLookup(
      kindWire: String,
      state: Option[String],
      nodeScope: Option[(ForestId, Boolean, WorkspaceId)],
      nodeConversation: Option[ConversationId],
  )

  private def explanationEventLookupPG(
      conn: Connection,
      nodeId: NodeId,
      eventSeq: EventId,
  ): Option[PgEventLookup] =
    queryOption(conn,
      """SELECT e.kind,
        |       e.data::jsonb ->> 'state' AS state,
        |       n.forest_id       AS node_forest,
        |       n.hidden          AS node_hidden,
        |       n.workspace_id    AS node_workspace,
        |       n.conversation_id AS node_conversation
        |FROM node_events e
        |LEFT JOIN nodes n ON n.node_id = e.node_id
        |WHERE e.node_id = ? AND e.seq::text = ?""".stripMargin,
      st => { st.setString(1, nodeId.value); st.setString(2, eventSeq.value)
      }) { rs =>
        PgEventLookup(
          kindWire = rs.getString("kind"),
          state = Option(rs.getString("state")).filter(_.nonEmpty),
          nodeScope =
            if rs.getString("node_forest") == null then None
            else Some((ForestId(rs.getString("node_forest")), rs.getBoolean("node_hidden"),
              WorkspaceId(rs.getString("node_workspace")))),
          nodeConversation = Option(rs.getString("node_conversation")).map(ConversationId.apply),
        )
      }

  /** The SAFE CLOSED diagnostic for the event (spec §4.1; memory parity): the closed kind
   *  map ([[ExplanationGuards.diagnosticKind]]) + bounded activity/state signals from the
   *  node's WINNING ingest record (closed producer vocabularies), defensively bounded to
   *  [[ExplanationDiagnostic.MaxFieldChars]]. step/operation/phase stay None in the
   *  reference. Producer ids, paths, errors, payloads and credentials NEVER enter the
   *  diagnostic or the report. */
  private def explanationDiagnosticPG(
      conn: Connection,
      forestId: ForestId,
      nodeId: NodeId,
      kindWire: String,
  ): ExplanationDiagnostic =
    val kind = eventKindFromWirePG(kindWire)
      .flatMap(ExplanationGuards.diagnosticKind)
      .getOrElse(throw new SQLException("explanation event kind carries no failure signal"))
    def boundedText(key: FieldKey): Option[String] =
      ingestNodeRecordPG(conn, forestId, nodeId)
        .flatMap(_.fields.get(key))
        .map(_.value)
        .flatMap {
          case FieldValue.Text(v) if v.length <= ExplanationDiagnostic.MaxFieldChars => Some(v)
          case FieldValue.Text(v) => Some(v.take(ExplanationDiagnostic.MaxFieldChars))
          case _ => None
        }
    ExplanationDiagnostic(
      kind = kind,
      activity = boundedText(FieldKey.Activity),
      state = boundedText(FieldKey.State),
      step = None, operation = None, phase = None,
    )

  /** The closed wire-kind → EventKind table (mirror of [[IngestProjection.wireKind]]; core
   *  owns the wire strings; explicit name-based tables, never toString/ordinals). Unknown
   *  kinds are unrepresentable. */
  private def eventKindFromWirePG(wire: String): Option[EventKind] = wire match
    case "step"            => Some(EventKind.Step)
    case "create"          => Some(EventKind.Create)
    case "turn"            => Some(EventKind.Turn)
    case "outcome"         => Some(EventKind.Outcome)
    case "activity"        => Some(EventKind.Activity)
    case "coordination"    => Some(EventKind.Coordination)
    case "wait timing"     => Some(EventKind.WaitTiming)
    case "heartbeat"       => Some(EventKind.Heartbeat)
    case "usage"           => Some(EventKind.Usage)
    case "tool error"      => Some(EventKind.ToolError)
    case "tool diagnostic" => Some(EventKind.ToolDiagnostic)
    case "link"            => Some(EventKind.Link)
    case "metadata"        => Some(EventKind.Metadata)
    case "diagnostic"      => Some(EventKind.Diagnostic)
    case _                 => None

  /** The recorded PRIVATE refusal receipt (kind + exact stored input), or None. */
  private def readExplanationRefusalPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
  ): Option[(String, String, String, String)] =
    queryOption(conn,
      """SELECT refusal, conversation_id, node_id, event_seq FROM explanation_refusals
        |WHERE forest_id = ? AND actor_id = ? AND command_id = ?""".stripMargin,
      st => {
        st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, commandId.value)
      })(rs =>
        (rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))

  /** The job row for the (forest, actor, command) key; `lock` takes FOR UPDATE (settle path). */
  private def readExplanationJobPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      lock: Boolean,
  ): Option[PgExplanationRow] =
    queryOption(conn,
      s"""SELECT $explanationJobColumns, state FROM explanation_jobs
         |WHERE forest_id = ? AND actor_id = ? AND command_id = ?${if lock then " FOR UPDATE" else ""}""".stripMargin,
      st => {
        st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, commandId.value)
      }) { rs => rowToExplanationRow(rs, forestId) }

  private def insertExplanationJobPG(
      conn: Connection,
      request: ExplanationRequest,
      diagnostic: ExplanationDiagnostic,
      nowMillis: Long,
  ): Unit =
    using(conn.prepareStatement(
      """INSERT INTO explanation_jobs (forest_id, actor_id, command_id, conversation_id, node_id,
                           | event_seq, state, attempt, created_at, updated_at,
                           | diag_kind, diag_activity, diag_state, diag_step, diag_operation, diag_phase)
        | VALUES (?, ?, ?, ?, ?, ?, 'pending', 0, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, request.forestId.value)
      ps.setString(2, request.actor.value)
      ps.setString(3, request.commandId.value)
      ps.setString(4, request.conversationId.value)
      ps.setString(5, request.nodeId.value)
      ps.setString(6, request.eventSeq.value)
      ps.setLong(7, nowMillis)
      ps.setLong(8, nowMillis)
      ps.setString(9, DiagnosticKind.wireKey(diagnostic.kind))
      diagnostic.activity match
        case Some(s) => ps.setString(10, s)
        case None    => ps.setNull(10, Types.VARCHAR)
      diagnostic.state match
        case Some(s) => ps.setString(11, s)
        case None    => ps.setNull(11, Types.VARCHAR)
      diagnostic.step match
        case Some(s) => ps.setString(12, s)
        case None    => ps.setNull(12, Types.VARCHAR)
      diagnostic.operation match
        case Some(s) => ps.setString(13, s)
        case None    => ps.setNull(13, Types.VARCHAR)
      diagnostic.phase match
        case Some(s) => ps.setString(14, s)
        case None    => ps.setNull(14, Types.VARCHAR)
      ps.executeUpdate()
      ()
    }

  private def reserveExplanationRefusalPG(
      conn: Connection,
      request: ExplanationRequest,
      refusal: ExplanationRefusal,
      nowMillis: Long,
  ): ExplanationViewOrRefusal =
    using(conn.prepareStatement(
      """INSERT INTO explanation_refusals (forest_id, actor_id, command_id, refusal,
                           | input_hash, conversation_id, node_id, event_seq, refused_at)
        | VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, request.forestId.value)
      ps.setString(2, request.actor.value)
      ps.setString(3, request.commandId.value)
      ps.setString(4, ExplanationRefusal.wireKey(refusal))
      ps.setString(5, ExplanationRequest.inputFingerprint(request))
      ps.setString(6, request.conversationId.value)
      ps.setString(7, request.nodeId.value)
      ps.setString(8, request.eventSeq.value)
      ps.setLong(9, nowMillis)
      ps.executeUpdate()
      ()
    }
    insertExplanationAuditPG(conn, request.forestId, request.actor, request.conversationId,
      request.commandId, ExplanationRefusal.wireKey(refusal))
    ExplanationViewOrRefusal.Refused(refusal, replayed = false)

  private def insertExplanationAuditPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      conversationId: ConversationId,
      commandId: CommandId,
      outcomeKind: String,
  ): Unit =
    // Explanations NEVER change ownership or claim_rev and never disclose a conversation
    // revision: rev_before = rev_after = 0 (the memory-parity audit convention — a refusal
    // or failure audits the SAME shape, so no state is ever leaked through the audit row).
    val rev = 0L
    using(conn.prepareStatement(
      """INSERT INTO audit (forest_id, actor_id, conversation_id, command_id, outcome_kind,
                           | rev_before, rev_after)
        | VALUES (?, ?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
      ps.setString(1, forestId.value)
      ps.setString(2, actor.value)
      ps.setString(3, conversationId.value)
      ps.setString(4, commandId.value)
      ps.setString(5, outcomeKind)
      ps.setLong(6, rev)
      ps.setLong(7, rev)
      ps.executeUpdate()
      ()
    }

  /** The guarded job-state CAS: Dispatched -> {Ready, Failed} with the exact attempt token. */
  private def casExplanationJobPG(
      conn: Connection,
      forestId: ForestId,
      job: PgExplanationRow,
      newState: ExplanationState,
      reason: Option[String],
      nowMillis: Long,
  ): Int =
    using(conn.prepareStatement(
      """UPDATE explanation_jobs
         |SET state = ?, reason = ?, updated_at = ?
         |WHERE forest_id = ? AND actor_id = ? AND command_id = ? AND conversation_id = ?
         |  AND state = 'dispatched' AND attempt = ?""".stripMargin)) { ps =>
      var idx = 1
      ps.setString(idx, ExplanationState.wireKey(newState)); idx += 1
      reason match
        case Some(r) => ps.setString(idx, r); idx += 1
        case None    => ps.setNull(idx, Types.VARCHAR); idx += 1
      ps.setLong(idx, nowMillis); idx += 1
      ps.setString(idx, forestId.value); idx += 1
      ps.setString(idx, job.requestedBy.value); idx += 1
      ps.setString(idx, job.commandId.value); idx += 1
      ps.setString(idx, job.conversationId.value); idx += 1
      ps.setLong(idx, job.attempt)
      ps.executeUpdate()
    }

  private def storeExplanationReportPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      report: ExplanationReport,
  ): Unit =
    // The bounded report is stored atomically with the Ready transition (same transaction):
    // position 0 = the summary row, then the warnings, then the evidence rows (the bounded
    // event key + excerpt). Items replace by PK — a duplicate delivery never double-appends.
    var pos = 0
    def insert(kind: String, eventId: Option[String], text: String): Unit =
      using(conn.prepareStatement(
        """INSERT INTO explanation_report_items (forest_id, actor_id, command_id, position,
                             | kind, event_id, text)
          | VALUES (?, ?, ?, ?, ?, ?, ?)""".stripMargin)) { ps =>
        ps.setString(1, forestId.value)
        ps.setString(2, actor.value)
        ps.setString(3, commandId.value)
        ps.setInt(4, pos)
        ps.setString(5, kind)
        eventId match
          case Some(e) => ps.setString(6, e)
          case None    => ps.setNull(6, Types.VARCHAR)
        ps.setString(7, text)
        ps.executeUpdate()
        ()
      }
      pos += 1
    insert("summary", None, report.summary)
    report.warnings.foreach(w => insert("warning", None, w))
    report.evidence.foreach(e => insert("evidence", Some(e.eventId.value), e.excerpt))

  private def loadExplanationReportPG(
      conn: Connection,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
  ): ExplanationReport =
    val rows = queryList(conn,
      """SELECT kind, event_id, text FROM explanation_report_items
        |WHERE forest_id = ? AND actor_id = ? AND command_id = ?
        |ORDER BY position""".stripMargin,
      st => {
        st.setString(1, forestId.value); st.setString(2, actor.value); st.setString(3, commandId.value)
      }) { rs =>
        (rs.getString("kind"), Option(rs.getString("event_id")), rs.getString("text"))
      }
    // A Ready job always carries its summary row (written atomically with the transition);
    // a missing summary is projection corruption and fails loud.
    val summary = rows.find(_._1 == "summary").map(_._3)
      .getOrElse(throw new SQLException("ready explanation job without a summary row"))
    ExplanationReport(
      summary = summary,
      warnings = rows.filter(_._1 == "warning").map(_._3),
      evidence = rows.filter(_._1 == "evidence").flatMap { case (_, eid, text) =>
        eid.map(id => ExplanationEvidence(EventId(id), text))
      },
    )

  private def explanationViewOfPG(conn: Connection, row: PgExplanationRow): ExplanationView =
    ExplanationView(
      forestId = row.forestId,
      commandId = row.commandId,
      conversationId = row.conversationId,
      nodeId = row.nodeId,
      eventSeq = row.eventSeq,
      requestedBy = row.requestedBy,
      state = row.state,
      createdAt = row.createdAt,
      updatedAt = row.updatedAt,
      attempt = row.attempt,
      reason = row.reason,
      report =
        if row.state == ExplanationState.Ready then
          Some(loadExplanationReportPG(conn, row.forestId, row.requestedBy, row.commandId))
        else None,
    )

object PgStore:
  /** [M8-LIVE-READ-ONLY-FOREST] lane C: the FIXED storage workspace id of the opt-in private
   *  mirror mode. The configured absolute path is NEVER used as a workspace id (no path-as-alias)
   *  and there is NO oak/maple fallback: raw producer workspace equality on the configured path
   *  is the ONLY mapping, its `workspaces` row must be registered for the forest (fail closed
   *  without it), and the mapping is NEVER an authorization (reads require a separate
   *  membership_grants Read on this workspace). */
  val MirrorWorkspaceId: String = "mirror"

  /** Open a store and apply migrations (idempotent). Seeding is explicit via [[Seed.seed]]. */
  def create(url: String, user: String, password: String): PgStore =
    val store = new PgStore(url, user, password)
    store.ensureSchema()
    store

  /** M4 factory overload (m4-pg.md §3): the SAME migration as [[create]], relaying the
   *  explicit management/explanation feature configs to the constructor BY NAME
   *  (`manageConfig` / `explanationConfig`). Both default DISABLED (fail-closed) at the
   *  CONSTRUCTOR; the synthetic injection is the explicit [[ManageConfig.Synthetic]] /
   *  [[ExplanationConfig.Synthetic]]. */
  def create(
      url: String,
      user: String,
      password: String,
      manageConfig: ManageConfig,
      explanationConfig: ExplanationConfig,
  ): PgStore =
    val store = new PgStore(url, user, password,
      manageConfig = manageConfig, explanationConfig = explanationConfig)
    store.ensureSchema()
    store

  /** OPT-IN server factory (m2-A-livewindow-1835; m2-reads.md §A3.15): SAME migration as
   *  [[create]], PLUS a FIXED set of `liveWindowLanes` (1..16) private connections dedicated
   *  EXCLUSIVELY to windowWithCoverage. The lane count is validated here; every other route, the
   *  default [[create]] store, MemoryStore and the M2 signature are UNCHANGED. The caller owns the
   *  lifecycle (bootstrap constructs this; shutdown calls `store.close()`, which drains the lanes). */
  def createForServer(url: String, user: String, password: String, liveWindowLanes: Int): PgStore =
    if liveWindowLanes < LiveWindowLanes.MinLanes || liveWindowLanes > LiveWindowLanes.MaxLanes then
      throw new IllegalArgumentException(
        s"liveWindowLanes must be in ${LiveWindowLanes.MinLanes}..${LiveWindowLanes.MaxLanes}, got $liveWindowLanes")
    val store = new PgStore(url, user, password, liveWindowLanes)
    store.ensureSchema()
    store

  /** M4 factory overload (m4-pg.md §3): the SAME lanes + migration as [[createForServer]],
   *  relaying the explicit management/explanation feature configs BY NAME. */
  def createForServer(
      url: String,
      user: String,
      password: String,
      liveWindowLanes: Int,
      manageConfig: ManageConfig,
      explanationConfig: ExplanationConfig,
  ): PgStore =
    if liveWindowLanes < LiveWindowLanes.MinLanes || liveWindowLanes > LiveWindowLanes.MaxLanes then
      throw new IllegalArgumentException(
        s"liveWindowLanes must be in ${LiveWindowLanes.MinLanes}..${LiveWindowLanes.MaxLanes}, got $liveWindowLanes")
    val store = new PgStore(url, user, password, liveWindowLanes,
      manageConfig = manageConfig, explanationConfig = explanationConfig)
    store.ensureSchema()
    store

  /** OPT-IN private mirror factory ([M8-LIVE-READ-ONLY-FOREST] lane C): SAME migration/schema as
   *  [[create]] (ensured here, idempotent) and the SAME live-window lane budget validation as the
   *  constructor (0 = standalone, 1..16 dedicated lanes), PLUS the private mirror contract via the
   *  trailing constructor argument `mirrorWorkspace = Some(workspace)`.
   *
   *  `workspace` is the PRIVATE CONFIGURED absolute path (fail-fast: non-empty, leading '/'):
   *  ingest materialization maps a raw producer workspace to [[MirrorWorkspaceId]] ONLY on EXACT
   *  equality with this path — no oak/maple fallback, no path-as-alias, and the mapped workspace
   *  row must be REGISTERED in `workspaces` for the forest (fail closed otherwise). The mapping is
   *  NEVER an authorization: reads/claims still require separate membership_grants grants on the
   *  mirror workspace. NO seeding happens here (seeding stays the explicit [[Seed.seed]]).
   *
   *  Mirror mode changes ONLY the ingest materialization path (nodes + node_flat ACTUALLY NEST via
   *  the bounded post-pass + full rebuild); every legacy route, the default store and the memory
   *  interpreter are UNCHANGED. The caller owns the lifecycle (`store.close()` drains lanes). */
  def createForMirror(
      url: String,
      user: String,
      password: String,
      liveWindowLanes: Int,
      workspace: String,
  ): PgStore =
    if liveWindowLanes < 0 || liveWindowLanes > LiveWindowLanes.MaxLanes then
      throw new IllegalArgumentException(
        s"liveWindowLanes must be 0 (standalone) or in 1..${LiveWindowLanes.MaxLanes}, got $liveWindowLanes")
    if workspace.isEmpty || !workspace.startsWith("/") then
      // Fail fast on a relative/empty configured path; the raw value is NEVER echoed (a path can
      // carry private directory layout).
      throw new IllegalArgumentException("mirror workspace must be a non-empty absolute path")
    val store = new PgStore(url, user, password, liveWindowLanes,
      mirrorWorkspace = Some(workspace))
    store.ensureSchema()
    store

  /** OPT-IN M9 live-create factory ([DF-M9-LIVE-CREATE], lane store-reconcile): the DISTINCT
   *  write-capable path — the M9 schema (V1–V9 PLUS the V10 `creation_bindings` addition, via
   *  [[Migrations.M9LiveVersions]]) AND verified-binding enforcement ON (`verifiedBindings =
   *  true`): the dequeue gate holds any queued job without a persisted verified actor binding,
   *  and the confirmation gate refuses to confirm without a binding matching the persisted
   *  original requester (core CreationGuard.scala / CreationBinding.scala).
   *
   *  DELIBERATELY ISOLATED from the M8 read-only store and every legacy route: the default
   *  schema list STAYS exactly V1–V9 (the M8 readiness/mirror pin), [[createForMirror]] and the
   *  other factories are UNCHANGED, and the M8 write fences are never removed or weakened here
   *  (the readonly runtime keeps refusing mutations at ITS boundary — this factory is only for
   *  the separately enabled M9 live path, wired by the server lane). NO seeding happens here
   *  (seeding stays the explicit [[Seed.seed]]). The caller owns the lifecycle (`store.close()`
   *  drains lanes). */
  def createForLiveCreate(
      url: String,
      user: String,
      password: String,
      liveWindowLanes: Int = 0,
      // [M9] EXPLICIT config REQUIRED — no synthetic default: the live path's registered
      // workspaces/profiles/per-actor grants are a deployment fact the caller owns (wired from
      // the authority tables), never a test-world fallback.
      plantConfig: CreationConfig,
  ): PgStore =
    if liveWindowLanes < 0 || liveWindowLanes > LiveWindowLanes.MaxLanes then
      throw new IllegalArgumentException(
        s"liveWindowLanes must be 0 (standalone) or in 1..${LiveWindowLanes.MaxLanes}, got $liveWindowLanes")
    val store = new PgStore(url, user, password, liveWindowLanes, plantConfig,
      verifiedBindings = true)
    store.ensureSchema()
    store