package darkforest.postgres

import darkforest.core.*
import java.sql.Connection

/**
 * Applies the shared [[SyntheticSeed]] fixture to a migrated PostgreSQL database
 * (contract.md §5). `seed` fully resets the mutable state to the deterministic baseline so every
 * test/run starts from the same fixture: target `conv-oak-target` free at revision 7 in workspace
 * `oak`, workers ana/ben, reader rae, unrelated workspace `maple`, and readable history.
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
      // Reset mutable state to a clean baseline.
      List(
        "DELETE FROM events",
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

      for c <- SyntheticSeed.conversations do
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

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case c: AutoCloseable => c.close()
      case _                => ()