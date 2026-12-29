package darkforest.postgres

import darkforest.core.*
import java.sql.Connection

/**
 * Applies the shared [[SyntheticSeed]] M1 fixture plus the additive [[SyntheticForest]] M2
 * fixture (tools/engine/m2-reads.md §2) to a migrated PostgreSQL database (contract.md §5).
 * `seed` fully resets the mutable state to the deterministic baseline so every test/run starts
 * from the same fixture: target `conv-oak-target` free at revision 7 in workspace `oak`, workers
 * ana/ben, reader rae, unrelated workspace `maple`, readable history, and the M2 tree.
 */
object Seed:

  /** Open a connection from the isolated-lifecycle settings and seed it. */
  def seed(url: String, user: String, password: String): Unit =
    val conn = java.sql.DriverManager.getConnection(url, connectionProps(user, password))
    try seed(conn)
    finally conn.close()

  /** Run one arbitrary statement against the seeded database (test-only setup, e.g. hiding a row). */
  def exec(url: String, user: String, password: String, sql: String, bind: java.sql.PreparedStatement => Unit): Unit =
    val conn = java.sql.DriverManager.getConnection(url, connectionProps(user, password))
    try
      conn.setAutoCommit(true)
      using(conn.prepareStatement(sql)) { ps =>
        bind(ps)
        ps.executeUpdate()
        ()
      }
    finally conn.close()

  private def connectionProps(user: String, password: String): java.util.Properties =
    val props = new java.util.Properties()
    props.setProperty("user", user)
    props.setProperty("password", password)
    props

  def seed(conn: Connection): Unit =
    conn.setAutoCommit(false)
    try
      // Reset mutable state to a clean baseline (M1 + additive M2/M3/M4 tables).
      // `creations` / `creation_refusals` (V7, M3 ConversationCreation) are cleared FIRST so
      // the pre-reservation guard trigger never sees a stale pending reservation during the
      // reset. The V8 ingest tables (M3 ingest storage, m3-store.md) carry no seeded rows and
      // are cleared with the rest of the mutable state. The V9 management/explanation tables
      // (m4-management.md / m4-pg.md) carry no seeded rows either: every conversation starts
      // at the live baseline (no managed_state row), with no jobs, receipts or refusals.
      // [M9-LIVE-CREATE] `creation_bindings` (V10) exists ONLY on the opt-in M9 live-create
      // store: it is cleared when PRESENT (test-baseline isolation) and SKIPPED when absent,
      // so V1–V9 seeding — including the M8 mirror baseline — stays byte-identical.
      if tableExists(conn, "creation_bindings") then
        using(conn.createStatement())(_.execute("DELETE FROM creation_bindings"))
      List(
        "DELETE FROM creations",
        "DELETE FROM creation_refusals",
        "DELETE FROM ingest_events",
        "DELETE FROM ingest_nodes",
        "DELETE FROM ingest_managed",
        "DELETE FROM ingest_meta",
        "DELETE FROM explanation_report_items",
        "DELETE FROM explanation_jobs",
        "DELETE FROM explanation_refusals",
        "DELETE FROM manage_receipt_results",
        "DELETE FROM manage_receipts",
        "DELETE FROM manage_jobs",
        "DELETE FROM managed_state",
        "DELETE FROM events",
        "DELETE FROM node_events",
        "DELETE FROM node_graves",
        "DELETE FROM node_flat",
        "DELETE FROM nodes",
        "DELETE FROM receipts",
        "DELETE FROM audit",
        "DELETE FROM journal",
        "DELETE FROM conversations",
        "DELETE FROM membership_grants",
        "DELETE FROM workspaces",
        "DELETE FROM forests",
      ).foreach(sql => using(conn.createStatement())(_.execute(sql)))

      insert(conn, "INSERT INTO forests (forest_id, head) VALUES (?, ?)",
        st => { st.setString(1, SyntheticSeed.forestId.value); st.setLong(2, 0L) })

      List((SyntheticSeed.oak), (SyntheticSeed.maple)).foreach { ws =>
        insert(conn, "INSERT INTO workspaces (forest_id, workspace_id) VALUES (?, ?)",
          st => { st.setString(1, SyntheticSeed.forestId.value); st.setString(2, ws.value) })
      }

      for m <- SyntheticSeed.memberships; grant <- m.grants.toList.sortBy(_.toString) do
        insert(conn,
          "INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES (?, ?, ?, ?)",
          st => {
            st.setString(1, m.forestId.value)
            st.setString(2, m.actor.value)
            st.setString(3, m.workspaceId.value)
            st.setString(4, grant.toString)
          })

      for c <- SyntheticSeed.conversations ++ SyntheticForest.extraConversations do
        insert(conn,
          """INSERT INTO conversations
            | (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
            | VALUES (?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin,
          st => {
            st.setString(1, c.id.value)
            st.setString(2, SyntheticSeed.forestId.value)
            st.setString(3, c.workspaceId.value)
            st.setString(4, c.status.toString)
            st.setBoolean(5, c.archived)
            st.setBoolean(6, c.hidden)
            c.ownership match
              case Ownership.Owned(by) => st.setString(7, by.value)
              case Ownership.Unowned   => st.setNull(7, java.sql.Types.VARCHAR)
            st.setLong(8, c.claimRev)
          })

      for e <- SyntheticSeed.history(SyntheticSeed.targetConv) do
        insert(conn,
          "INSERT INTO events (conversation_id, source_time, kind, data) VALUES (?, ?, ?, ?)",
          st => {
            st.setString(1, e.conversationId.value)
            st.setLong(2, e.sourceTime)
            st.setString(3, e.kind)
            st.setString(4, e.data)
          })

      // M2 tree fixture (additive; m2-reads.md §2). Root status/archived are read live from
      // conversations; the stored values are the fixture baseline.
      for n <- SyntheticForest.nodes do
        insert(conn,
          """INSERT INTO nodes
            | (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
            |  status, archived, hidden, birth, severity)
            | VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin,
          st => {
            st.setString(1, n.id.value)
            st.setString(2, n.forestId.value)
            st.setString(3, n.workspaceId.value)
            st.setString(4, n.conversationId.value)
            st.setString(5, n.kind.toString)
            n.parentId match
              case Some(p) => st.setString(6, p.value)
              case None    => st.setNull(6, java.sql.Types.VARCHAR)
            st.setString(7, n.status.toString)
            st.setBoolean(8, n.archived)
            st.setBoolean(9, n.hidden)
            st.setLong(10, n.birth)
            st.setLong(11, n.severity)
          })

      for (nodeId, events) <- SyntheticForest.nodeEvents.toList.sortBy(_._1.value); e <- events do
        insert(conn,
          "INSERT INTO node_events (node_id, source_time, kind, data) VALUES (?, ?, ?, ?)",
          st => {
            st.setString(1, nodeId.value)
            st.setLong(2, e.sourceTime)
            st.setString(3, e.kind)
            st.setString(4, e.data)
          })

      // Bulk-import projection build: ONE rebuild after all node/event rows exist (the harness
      // entry point per m2-reads.md amendment §2.2; topology hooks maintain it incrementally).
      ProjectionOps.rebuild(conn, SyntheticSeed.forestId.value)

      conn.commit()
    catch
      case e =>
        conn.rollback()
        throw e
    finally conn.setAutoCommit(true)

  private def insert(conn: Connection, sql: String, bind: java.sql.PreparedStatement => Unit): Unit =
    using(conn.prepareStatement(sql)) { ps =>
      bind(ps)
      ps.executeUpdate()
      ()
    }

  /** [M9-LIVE-CREATE] existence probe for the opt-in V10 addition (schema-scoped): the reset
   *  list must stay executable on V1–V9 databases (the table is simply absent there). */
  private def tableExists(conn: Connection, table: String): Boolean =
    using(conn.prepareStatement(
      "SELECT 1 FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = ?")) { ps =>
      ps.setString(1, table)
      val rs = ps.executeQuery()
      try rs.next()
      finally rs.close()
    }

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case c: AutoCloseable => c.close()
      case _                => ()