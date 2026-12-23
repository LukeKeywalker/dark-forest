package darkforest.laws

import darkforest.core.*
import darkforest.postgres.{PgStore, PgTestEnv, Seed}
import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}

/**
 * Real-infrastructure lock-overlap tests (rewrite plan §5: "In two PostgreSQL sessions hold the
 * first claim open, observe the contender waiting, commit, and verify one winner. Repeat with
 * rollback.").
 *
 * Session 1 opens a genuine transaction, locks the target row with `SELECT … FOR UPDATE`, applies
 * a claim and holds it open. Session 2 (the production [[darkforest.postgres.PgStore]]) submits a
 * stale claim against the same row. That the contender is genuinely *waiting* is proven from
 * PostgreSQL itself — `pg_stat_activity` + `pg_blocking_pids` show its backend blocked by session
 * 1's pid — not merely inferred from a sleep or a live thread. Committing session 1 makes the
 * contender observe the fresh owned-at-8 view (Conflict, one winner); rolling it back leaves the
 * conversation free and the contender wins. No simulation — real rows, real locks, real evidence.
 */
class LockOverlapSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val target = SyntheticSeed.targetConv
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val seededRev = SyntheticSeed.targetRev // 7

  private def freshStore(): PgStore =
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  private def connection(): Connection =
    val props = new java.util.Properties()
    props.setProperty("user", cfg.user)
    props.setProperty("password", cfg.password)
    DriverManager.getConnection(cfg.url, props)

  private def runQuery(conn: Connection, sql: String, bind: PreparedStatement => Unit): Unit =
    val ps = conn.prepareStatement(sql); bind(ps)
    val rs = ps.executeQuery(); rs.close(); ps.close(); ()

  private def runUpdate(conn: Connection, sql: String, bind: PreparedStatement => Unit): Unit =
    val ps = conn.prepareStatement(sql); bind(ps); ps.executeUpdate(); ps.close(); ()

  private def queryLong(conn: Connection, sql: String): Long =
    val ps = conn.prepareStatement(sql)
    val rs = ps.executeQuery()
    val v = if rs.next() then rs.getLong(1) else -1L
    rs.close(); ps.close(); v

  private def queryLongList(conn: Connection, sql: String, bind: PreparedStatement => Unit): List[Long] =
    val ps = conn.prepareStatement(sql); bind(ps)
    val rs = ps.executeQuery()
    val b = List.newBuilder[Long]
    while rs.next() do b += rs.getLong(1)
    val out = b.result(); rs.close(); ps.close(); out

  /** Session 1: lock the target, apply a claim (audit/journal/head) and leave it UNCOMMITTED. */
  private def holdClaimOpen(conn: Connection, actor: ActorId, newRev: Long): Unit =
    runQuery(conn, "SELECT conversation_id FROM conversations WHERE conversation_id = ? FOR UPDATE",
      ps => ps.setString(1, target.value))
    runUpdate(conn, "UPDATE conversations SET owner_id = ?, claim_rev = ? WHERE conversation_id = ?",
      ps => { ps.setString(1, actor.value); ps.setLong(2, newRev); ps.setString(3, target.value) })
    runUpdate(conn,
      "INSERT INTO audit (forest_id, actor_id, conversation_id, command_id, outcome_kind, rev_before, rev_after) VALUES (?, ?, ?, ?, 'claimed', ?, ?)",
      ps => { ps.setString(1, forest.value); ps.setString(2, actor.value); ps.setString(3, target.value)
              ps.setString(4, s"${actor.value}-hold"); ps.setLong(5, seededRev); ps.setLong(6, newRev) })
    runUpdate(conn,
      "INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after) VALUES (?, ?, 'claim', ?, ?, ?)",
      ps => { ps.setString(1, forest.value); ps.setString(2, target.value)
              ps.setLong(3, seededRev); ps.setLong(4, newRev); ps.setString(5, actor.value) })
    runUpdate(conn, "UPDATE forests SET head = head + 1 WHERE forest_id = ?",
      ps => ps.setString(1, forest.value))

  private def await(latch: CountDownLatch, millis: Long): Boolean =
    latch.await(millis, TimeUnit.MILLISECONDS)

  /**
   * PostgreSQL-side evidence that some backend is waiting on a lock held by `holderPid`:
   * `pg_stat_activity` rows in a lock wait whose `pg_blocking_pids` include the holder.
   */
  private def backendsBlockedBy(monitor: Connection, holderPid: Long): List[Long] =
    queryLongList(monitor,
      "SELECT pid FROM pg_stat_activity " +
        "WHERE datname = current_database() AND wait_event_type = 'Lock' " +
        "AND ? = ANY(pg_blocking_pids(pid))",
      ps => ps.setLong(1, holderPid))

  /** Bounded poll for the blocking evidence; returns the observed blocker-wait pids. */
  private def waitForBlockEvidence(monitor: Connection, holderPid: Long, maxAttempts: Int = 100): List[Long] =
    var attempts = 0
    var evidence = backendsBlockedBy(monitor, holderPid)
    while evidence.isEmpty && attempts < maxAttempts do
      Thread.sleep(50)
      attempts += 1
      evidence = backendsBlockedBy(monitor, holderPid)
    evidence

  /**
   * Runs the overlap scenario: `holder` performs the held-open claim, then either commits or
   * rolls back once PostgreSQL itself reports the contender waiting on it. Returns the
   * contender's outcome and the store.
   */
  private def runOverlap(commit: Boolean): (CommandOutcome, PgStore) =
    val store = freshStore()
    val holder = connection()
    holder.setAutoCommit(false)
    val holderPid = new AtomicLong(-1L)
    val lockHeld = new CountDownLatch(1)
    val release = new CountDownLatch(1)

    val holderTask: Runnable = () =>
      holderPid.set(queryLong(holder, "SELECT pg_backend_pid()"))
      holdClaimOpen(holder, ana, seededRev + 1)
      lockHeld.countDown()
      await(release, 15000)
      if commit then holder.commit() else holder.rollback()
    val holderThread = new Thread(holderTask)
    holderThread.start()
    assert(await(lockHeld, 15000), "session 1 did not acquire the row lock")

    val benOutcome = new AtomicReference[CommandOutcome]()
    val benStarted = new CountDownLatch(1)
    val benTask: Runnable = () =>
      benStarted.countDown()
      benOutcome.set(store.submit(Command(forest, ben, CommandId("ben-race"), target, Intent.Claim(seededRev))))
    val benThread = new Thread(benTask)
    benThread.start()
    assert(await(benStarted, 15000), "contender thread did not start")

    // Evidence (not a sleep): PostgreSQL reports the contender's backend blocked by session 1.
    val monitor = connection()
    val evidence =
      try waitForBlockEvidence(monitor, holderPid.get())
      finally monitor.close()
    assert(evidence.nonEmpty,
      s"PostgreSQL never reported a backend blocked by session 1 (pid ${holderPid.get}) within the bounded wait")

    release.countDown() // session 1 commits or rolls back
    benThread.join(15000)
    holderThread.join(15000)
    holder.close()
    assert(!benThread.isAlive, "contender did not finish after the lock was released")
    (benOutcome.get(), store)

  test("commit: a held claim blocks the contender, then the stale contender Conflicts (one winner)") {
    val (outcome, store) = runOverlap(commit = true)
    // Ana won: Ben's stale claim (observed 7) sees the fresh owned-at-8 view as a Conflict.
    assertEquals(outcome.reply, Reply.Conflict(Ownership.Owned(ana), 8L): Reply)
    assertEquals(outcome.replayed, false)
    // Exactly one owner at revision 8; the held claim is the single committed change.
    assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    assertEquals(store.lookup(ana, target).map(_.claimRev), Some(8L))
    assertEquals(store.head(forest), 1L)
    assertEquals(store.journal(forest).length, 1)
  }

  test("rollback: a rolled-back claim leaves the conversation free and the contender wins") {
    val (outcome, store) = runOverlap(commit = false)
    // Ana's claim rolled back: the row is still free at 7, so Ben's claim(7) wins.
    assertEquals(outcome.reply, Reply.Claimed(8L): Reply)
    assertEquals(outcome.replayed, false)
    assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ben): Ownership))
    assertEquals(store.lookup(ana, target).map(_.claimRev), Some(8L))
    assertEquals(store.head(forest), 1L)
    assertEquals(store.journal(forest).length, 1)
  }