package darkforest.postgres

// =============================================================================
// Focused PURE tests for the watcher same-connection coverage: dedicated watcher
// SAME-CONNECTION coverage (PgStore.awaitJournalChange). Stub connections via
// java.lang.reflect.Proxy — NO PostgreSQL / Docker / lifecycle. Pinned contract:
//  - `protected def openWatchConn(): Connection` seam (default: open()).
//  - coverage SELECT + driver SELECT 1 + LISTEN all run on the ONE watcher
//    connection; exactly ONE connection per awaitJournalChange call.
//  - wake is a HINT, never the authority: the loop converges on coverage alone.
//  - failures PROPAGATE (never a silent false); per-statement timeouts bounded
//    to 1..5 seconds.
//  - deadline exit returns FALSE when coverage never advanced (semantic fix: ONLY VERIFIED
//    coverage advancement returns true); InterruptedException semantics UNCHANGED.
//  - HANDLE coverage (ADDITIVE, m2-A-watch-1654): openRoutingWatch returns a private
//    forest-bound handle that rides AT MOST ONE owned connection (openWatchConn INSTRUMENTED
//    via StubStore.openCount; REOPENS return DISTINCT stub connections) across repeated
//    routingUpdate + MULTIPLE awaitJournalChange calls; the factored atomic routing SQL is
//    served by a scripted metadata row; failures PROPAGATE + invalidate (owned := null; close
//    EXACTLY ONCE incl. partial acquisition; a FAILED close is STICKY => later calls REPORT
//    failure, no reopen; the NEXT call reopens a DISTINCT connection ONLY); an interrupted
//    atomic read throws a nonfatal SQLException with cause (NEVER None) while an interrupted
//    wait keeps false + flag; invalid inputs open NOTHING; terminal close is idempotent +
//    race-safe (FutureTask + bounded checked latches; both thread results captured). Existing
//    tests above are UNCHANGED/UNWEAKENED (stub knobs default to off).
// =============================================================================

import java.sql.{Connection, SQLException}
import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.collection.mutable

class PgStoreWatcherSameConnSpec extends munit.FunSuite:

  private final class WatchStub(coverageScript: List[Long], failCoverageAfter: Int = Int.MaxValue)
      extends InvocationHandler:
    val sqlLog = mutable.ListBuffer.empty[String]
    val timeouts = mutable.ListBuffer.empty[Int]
    /** Deterministic barrier: counts down on the FIRST coverage poll (CORRECTION 5). */
    val firstCoverage = new CountDownLatch(1)
    @volatile var closeCount: Int = 0
    @volatile var autoCommit: Boolean = true
    @volatile var isolation: Int = 2 // ADDITIVE: TRANSACTION_READ_COMMITTED default
    @volatile var failListenExecute: Boolean = false // ADDITIVE: LISTEN-execute failure knob
    @volatile var failClose: Boolean = false // ADDITIVE: close-failure knob (sticky-ownership control)
    @volatile var failRoutingQuery: Boolean = false // ADDITIVE: atomic routing SQL failure knob
    /** ADDITIVE: scripted row for the FACTORED atomic routing SQL (empty suffix: commit_head
     *  NULL => metadata-only update, proof None). */
    var routingRow: RoutingRow = new RoutingRow(true, 0L, 0L, 0L, 0L, 0L, Set("commit_head"))
    private var coverageCalls: Int = 0
    private var script: List[Long] = coverageScript

    private def nextCoverage(): Long =
      coverageCalls += 1
      if coverageCalls == 1 then firstCoverage.countDown()
      if coverageCalls > failCoverageAfter then
        throw new SQLException("stub: coverage query failed", "08006")
      val v = if script.length > 1 then script.head else script.last
      if script.length > 1 then script = script.tail
      v

    private val statementStub: StatementProxy = new StatementProxy(sqlLog, timeouts,
      () => failListenExecute) // ADDITIVE: LISTEN-execute failure knob (default: never)
    // CORRECTION 3: prepared statements get a FRESH ResultSet per query (below).
    private val preparedStub: StatementProxy = new StatementProxy(sqlLog, timeouts):
      override def onExecuteQuery(sql: String): AnyRef =
        sqlLog += s"PREPARE:$sql"
        // ADDITIVE: the FACTORED atomic routing SQL gets its scripted metadata row; the
        // coverage SELECT keeps the scripted coverage ResultSet (existing tests UNCHANGED).
        if sql.contains("WITH meta AS") then
          if failRoutingQuery then throw new SQLException("stub: routing query failed", "08006")
          new RoutingRowProxy(routingRow).proxy
        else new ResultSetProxy(() => nextCoverage()).proxy

    val proxy: Connection =
      Proxy
        .newProxyInstance(classOf[Connection].getClassLoader, Array(classOf[Connection]), this)
        .asInstanceOf[Connection]

    def invoke(p: Any, m: Method, args: Array[AnyRef]): AnyRef = m.getName match
      case "setAutoCommit" =>
        autoCommit = args(0).asInstanceOf[Boolean]
        null
      case "getAutoCommit" => Boolean.box(autoCommit)
      // ADDITIVE: the handle pins autoCommit + READ COMMITTED on its owned connection.
      case "setTransactionIsolation" =>
        isolation = args(0).asInstanceOf[Int]
        null
      case "getTransactionIsolation" => Int.box(isolation)
      case "createStatement" => statementStub.proxy
      case "prepareStatement" =>
        // CORRECTION 1: store the SQL for the no-arg executeQuery; return the proxy.
        preparedStub.setSql(args(0).asInstanceOf[String])
        preparedStub.proxy
      case "unwrap" =>
        // NOT pgjdbc: the candidate's defensive hint path must kick in.
        throw new SQLException("stub: not a pgjdbc connection", "0A000")
      case "close" =>
        closeCount += 1
        if failClose then throw new SQLException("stub: close failed", "08006") // ADDITIVE knob
        null
      case "toString" => "WatchStub"
      case "hashCode" => Int.box(System.identityHashCode(this))
      // CORRECTION 4: cast — `p: Any` cannot `eq` directly.
      case "equals" => Boolean.box(p.asInstanceOf[AnyRef] eq args(0))
      case _ => throw new UnsupportedOperationException(s"stub: unexpected ${m.getName}")

  /** Minimal Statement/PreparedStatement proxy. ADDITIVE: failListen knob (default: never
   *  fires; existing tests UNCHANGED). */
  private class StatementProxy(log: mutable.ListBuffer[String], timeouts: mutable.ListBuffer[Int],
      failListen: () => Boolean = () => false):
    // CORRECTION 2: PreparedStatement.executeQuery() carries no args — remember the SQL.
    private var storedSql: String = ""
    def setSql(sql: String): Unit = storedSql = sql
    def onExecuteQuery(sql: String): AnyRef =
      log += s"QUERY:$sql"
      new ResultSetProxy(() => 1L).proxy // fresh per query (CORRECTION 3)
    val proxy: AnyRef =
      Proxy.newProxyInstance(
        classOf[Connection].getClassLoader,
        Array(classOf[java.sql.Statement], classOf[java.sql.PreparedStatement]),
        new InvocationHandler:
          def invoke(p: Any, m: Method, args: Array[AnyRef]): AnyRef = m.getName match
            case "setQueryTimeout" =>
              timeouts += args(0).asInstanceOf[Int]
              null
            case "execute" =>
              val sql = args(0).asInstanceOf[String]
              if failListen() && sql.contains("LISTEN") then
                throw new SQLException("stub: LISTEN failed", "08006")
              log += s"EXECUTE:$sql"
              Boolean.box(true)
            case "executeQuery" =>
              // CORRECTION 2: reflective args MAY BE NULL for no-arg methods.
              val sql = if args != null && args.nonEmpty then args(0).asInstanceOf[String] else storedSql
              onExecuteQuery(sql)
            case "setString" | "setLong" | "setInt" => null
            case "close" => null
            case "toString" => "StatementStub"
            case "hashCode" => Int.box(System.identityHashCode(this))
            case "equals" => Boolean.box(p.asInstanceOf[AnyRef] eq args(0)) // CORRECTION 4
            case _ => throw new UnsupportedOperationException(s"stmt stub: unexpected ${m.getName}")
      ).asInstanceOf[AnyRef]

  /** Minimal ResultSet proxy: one row, getLong(1) from a scripted supplier. */
  private class ResultSetProxy(value: () => Long):
    private var consumed: Boolean = false
    val proxy: AnyRef =
      Proxy.newProxyInstance(
        classOf[Connection].getClassLoader, Array(classOf[java.sql.ResultSet]),
        new InvocationHandler:
          def invoke(p: Any, m: Method, args: Array[AnyRef]): AnyRef = m.getName match
            case "next" =>
              if consumed then Boolean.box(false)
              else { consumed = true; Boolean.box(true) }
            case "getLong" => Long.box(value())
            case "close" => null
            case "toString" => "ResultSetStub"
            case "hashCode" => Int.box(System.identityHashCode(this))
            case "equals" => Boolean.box(p.asInstanceOf[AnyRef] eq args(0)) // CORRECTION 4
            case _ => throw new UnsupportedOperationException(s"rs stub: unexpected ${m.getName}")
      ).asInstanceOf[AnyRef]

  /** ADDITIVE (m2-A-watch-1654): scripted metadata row for the FACTORED atomic routing SQL.
   *  `nulls` marks the columns whose getLong must be followed by wasNull == true (the empty
   *  LEFT JOIN suffix: commit_head NULL => metadata-only update, proof None). */
  private final class RoutingRow(val forestKnown: Boolean, val head: Long, val coverage: Long,
      val viewEpoch: Long, val claimWrites: Long, val commitHead: Long, val nulls: Set[String])

  /** ADDITIVE: name-based single-row ResultSet serving the routing SQL's metadata columns. */
  private class RoutingRowProxy(row: RoutingRow):
    private var consumed: Boolean = false
    private var lastWasNull: Boolean = false
    val proxy: AnyRef =
      Proxy.newProxyInstance(
        classOf[Connection].getClassLoader, Array(classOf[java.sql.ResultSet]),
        new InvocationHandler:
          def invoke(p: Any, m: Method, args: Array[AnyRef]): AnyRef = m.getName match
            case "next" =>
              if consumed then Boolean.box(false)
              else { consumed = true; Boolean.box(true) }
            case "getBoolean" => Boolean.box(row.forestKnown)
            case "getLong" =>
              val col = args(0).asInstanceOf[String]
              val v = col match
                case "head" => row.head
                case "coverage" => row.coverage
                case "view_epoch" => row.viewEpoch
                case "claim_writes" => row.claimWrites
                case "commit_head" => row.commitHead
                case _ => 0L
              lastWasNull = row.nulls.contains(col)
              Long.box(v)
            case "wasNull" => Boolean.box(lastWasNull)
            // the empty-suffix row never reads the journal string columns (commit_head gates)
            case "getString" => null
            case "close" => null
            case "toString" => "RoutingRowProxy"
            case "hashCode" => Int.box(System.identityHashCode(this))
            case "equals" => Boolean.box(p.asInstanceOf[AnyRef] eq args(0))
            case _ => throw new UnsupportedOperationException(s"routing rs stub: unexpected ${m.getName}")
      ).asInstanceOf[AnyRef]

  /** Pure store: the seam returns the stub; construction opens NOTHING. ADDITIVE: failFirstOpen
   *  knob (default: OFF; existing tests UNCHANGED). */
  private final class StubStore(stub: WatchStub)
      extends PgStore("jdbc:postgresql://stub-loopback", "", ""):
    @volatile var openCount: Int = 0
    @volatile var failFirstOpen: Boolean = false
    /** ADDITIVE: coverage script for REOPEN (2nd+) connections — each reopen returns a
     *  DISTINCT stub connection with the first stub's failure knobs INHERITED at open time
     *  (independently tracked; existing single-open tests are UNAFFECTED). */
    @volatile var reopenScript: List[Long] = List(99L)
    val reopenStubs: mutable.ListBuffer[WatchStub] = mutable.ListBuffer.empty
    override protected def openWatchConn(): Connection =
      openCount += 1
      if failFirstOpen && openCount == 1 then
        throw new SQLException("stub: connection refused", "08001")
      if openCount == 1 then stub.proxy
      else
        val s = new WatchStub(reopenScript)
        s.failListenExecute = stub.failListenExecute
        s.failClose = stub.failClose
        s.failRoutingQuery = stub.failRoutingQuery
        reopenStubs += s
        s.proxy

  test("ONE connection per await call: LISTEN + coverage + driver SELECT all ride it") {
    // First poll below the target (exercises the driver probe), second crosses.
    val stub = WatchStub(List(0L, 99L))
    val store = new StubStore(stub)
    val done = store.awaitJournalChange(darkforest.core.ForestId("main"), 5L, 2000L)
    assertEquals(done, true)
    assertEquals(store.openCount, 1, "exactly ONE watcher connection per await call")
    assertEquals(stub.closeCount, 1, "the watcher connection closes exactly once")
    assertEquals(stub.sqlLog.count(s => s.startsWith("EXECUTE:") && s.contains("LISTEN")), 1)
    assert(stub.sqlLog.exists(_.contains("COALESCE(MAX(seq), 0)")), "coverage SQL ran")
    assert(stub.sqlLog.exists(s => s.startsWith("QUERY:") && s.contains("SELECT 1")), "driver probe ran")
    assertEquals(stub.sqlLog.count(_.contains("PREPARE:SELECT COALESCE")), 2,
      "both coverage polls rode the ONE connection")
  }

  test("wake is NOT the authority: converges on coverage alone (no notification support)") {
    // unwrap throws in the stub -> the defensive no-hint path; coverage drives convergence.
    val stub = WatchStub(List(0L, 0L, 7L))
    val store = new StubStore(stub)
    val t0 = System.nanoTime()
    val done = store.awaitJournalChange(darkforest.core.ForestId("main"), 5L, 5000L)
    val elapsedMs = (System.nanoTime() - t0) / 1000000L
    assertEquals(done, true, "coverage crossing the target ends the wait")
    assert(elapsedMs >= 25L, "the bounded wake cadence still paces the loop")
    assertEquals(stub.closeCount, 1)
    assertEquals(store.openCount, 1)
    // coverage was polled until it crossed: >= 3 coverage SELECTs, all on the one connection
    assert(stub.sqlLog.count(_.contains("PREPARE:SELECT COALESCE")) >= 3)
  }

  test("SEMANTIC NEGATIVE: deadline exit returns FALSE when coverage never advanced") {
    // Fix: awaitJournalChange returns `true` ONLY on VERIFIED coverage advancement.
    // Coverage stays at 0 (never crosses atLeastSeq=5), so the deadline elapses with NO
    // advancement and the call MUST return false (the trait contract: "false on timeout; caller
    // re-checks coverage in a fresh snapshot"). The pre-fix loop returned `true` here -- the exact
    // defect this negative pins. Bounds + single-close are unchanged.
    val stub = WatchStub(List(0L))
    val store = new StubStore(stub)
    val t0 = System.nanoTime()
    val done = store.awaitJournalChange(darkforest.core.ForestId("main"), 5L, 120L)
    val elapsedMs = (System.nanoTime() - t0) / 1000000L
    assertEquals(done, false, "timeout WITHOUT verified advancement returns false (corrected contract)")
    assert(elapsedMs >= 100L && elapsedMs < 5000L, s"bounded by the deadline: ${elapsedMs}ms")
    assertEquals(stub.closeCount, 1)
    // the coverage SELECT still rode the ONE dedicated connection up to the deadline
    assert(stub.sqlLog.count(_.contains("PREPARE:SELECT COALESCE")) >= 1)
  }

  test("failures PROPAGATE (never a silent false); per-statement timeouts stay bounded 1..5s") {
    val stub = WatchStub(List(0L, 0L, 0L), failCoverageAfter = 2)
    val store = new StubStore(stub)
    intercept[SQLException](store.awaitJournalChange(darkforest.core.ForestId("main"), 5L, 5000L))
    assert(stub.timeouts.nonEmpty, "per-statement timeouts were applied")
    assert(stub.timeouts.forall(t => t >= 1 && t <= 5), s"timeouts bounded 1..5: ${stub.timeouts.toList}")
    assertEquals(stub.closeCount, 1, "the connection closes even on failure")
  }

  test("interruption: flag restored, false returned, connection closed once (unchanged semantics)") {
    val stub = WatchStub(List(0L))
    val store = new StubStore(stub)
    @volatile var result: Boolean = true
    @volatile var flagRestored: Boolean = false
    val t = new Thread(() => {
      result = store.awaitJournalChange(darkforest.core.ForestId("main"), 5L, 10000L)
      flagRestored = Thread.interrupted() // capture AND clear
    })
    t.start()
    // CORRECTION 5: deterministic barrier — wait for the loop's FIRST coverage poll instead
    // of a mandatory sleep; the interrupt then lands inside the bounded sleep (or the flag
    // is already set when the loop reaches it — Thread.sleep checks the flag on entry).
    assert(stub.firstCoverage.await(2, TimeUnit.SECONDS), "the loop reached its first coverage poll")
    t.interrupt()
    t.join(5000L)
    assert(!t.isAlive, "the wait must end promptly on interruption")
    assertEquals(result, false, "interrupted wait returns false (unchanged)")
    assert(flagRestored, "the interrupt flag must be restored, never swallowed")
    assertEquals(stub.closeCount, 1)
  }

  // =============================================================================
  // HANDLE regressions (ADDITIVE, m2-A-watch-1654): openRoutingWatch returns a PRIVATE,
  // forest-bound handle riding AT MOST ONE owned connection (openWatchConn INSTRUMENTED via
  // StubStore.openCount) across repeated routingUpdate + awaitJournalChange calls. Every
  // negative carries a VISIBLE CONTROL; existing tests above are UNCHANGED/UNWEAKENED.
  // =============================================================================

  test("handle: repeated routingUpdate + MULTIPLE awaitJournalChange calls ride ONE owned connection; terminal close is idempotent") {
    val stub = WatchStub(List(0L, 0L, 99L, 0L, 99L))
    stub.routingRow = new RoutingRow(true, 7L, 3L, 1L, 0L, 0L, Set("commit_head"))
    // PROVE the handle's setters actually run: start with WRONG values; the handle must pin
    // autoCommit=true + READ COMMITTED before its first sampled statement.
    stub.autoCommit = false
    stub.isolation = Connection.TRANSACTION_SERIALIZABLE
    val store = new StubStore(stub)
    val watch = store.openRoutingWatch(darkforest.core.ForestId("main"))
    // Repeated UPDATES: the factored atomic SQL rides the ONE connection; identical inputs
    // produce the identical atomic update (empty scripted suffix => proof None).
    val u1 = watch.routingUpdate(0L, 8)
    val u2 = watch.routingUpdate(6L, 8)
    assertEquals(u1.map(_.head), Some(7L))
    assertEquals(u2.map(_.head), Some(7L))
    assertEquals(u1, u2, "identical atomic update across repeated handle calls")
    assertEquals(u1.flatMap(_.stamp).map(s => (s.viewEpoch, s.claimWrites)), Some((1L, 0L)))
    // SETUP ASSERTIONS: autoCommit + READ COMMITTED pinned on the owned connection; LISTEN
    // registered BEFORE the first sampled statement; per-statement timeouts applied and
    // bounded 1..5s.
    assertEquals(stub.autoCommit, true)
    assertEquals(stub.isolation, Connection.TRANSACTION_READ_COMMITTED, "READ COMMITTED pinned")
    val listenIdx = stub.sqlLog.indexWhere(s => s.startsWith("EXECUTE:") && s.contains("LISTEN"))
    val firstReadIdx = stub.sqlLog.indexWhere(s => s.contains("SELECT COALESCE") || s.contains("WITH meta"))
    assert(listenIdx >= 0 && firstReadIdx >= 0 && listenIdx < firstReadIdx,
      s"LISTEN precedes the first sampled read: listen=$listenIdx firstRead=$firstReadIdx")
    // EXACTLY 3 timeout registrations BEFORE the waits: LISTEN + u1 + u2.
    assertEquals(stub.timeouts.size, 3,
      s"pre-wait timeouts are EXACTLY LISTEN + both updates: ${stub.timeouts.toList}")
    // TWO waits (>= 2) ride the SAME connection: each converges on VERIFIED coverage
    // (script 0,0,99 then 0,99 crosses the target 5 => 5 coverage polls).
    assertEquals(watch.awaitJournalChange(5L, 2000L), true, "first wait converges on coverage")
    assertEquals(watch.awaitJournalChange(5L, 2000L), true, "second wait converges on coverage")
    // EXACTLY 8 AFTER the waits: 3 + the 5 scripted coverage polls; the 1..5 bound assertion
    // runs on the COMPLETE sequence.
    assertEquals(stub.timeouts.size, 8,
      s"post-wait timeouts are EXACTLY LISTEN + both updates + 5 coverage polls: ${stub.timeouts.toList}")
    assert(stub.timeouts.forall(t => t >= 1 && t <= 5), s"timeouts bounded 1..5: ${stub.timeouts.toList}")
    assertEquals(store.openCount, 1, "openWatchConn called EXACTLY ONCE across updates+waits")
    assertEquals(stub.sqlLog.count(s => s.startsWith("EXECUTE:") && s.contains("LISTEN")), 1,
      "LISTEN registered EXACTLY ONCE (one per connection)")
    assertEquals(stub.closeCount, 0, "the owned connection is NOT closed between calls")
    // VISIBLE CONTROL + terminal close: closes EXACTLY ONCE; post-close ops fail closed
    // WITHOUT reconnecting; close() is idempotent.
    watch.close()
    assertEquals(stub.closeCount, 1)
    assertEquals(watch.routingUpdate(0L, 8), None, "post-close update fails closed (None)")
    assertEquals(watch.awaitJournalChange(5L, 100L), false, "post-close wait fails closed (false)")
    assertEquals(store.openCount, 1, "NO reconnect after terminal close")
    watch.close()
    watch.close()
    assertEquals(stub.closeCount, 1, "terminal close is idempotent")
  }

  test("handle: coverage failure PROPAGATES + invalidates (close EXACTLY ONCE); NEXT call reopens a DISTINCT connection ONLY") {
    val stub = WatchStub(List(0L, 0L, 0L), failCoverageAfter = 2)
    stub.routingRow = new RoutingRow(true, 7L, 3L, 1L, 0L, 0L, Set("commit_head"))
    val store = new StubStore(stub)
    val watch = store.openRoutingWatch(darkforest.core.ForestId("main"))
    // A successful update first (proves the connection is owned/reused).
    assert(watch.routingUpdate(0L, 8).isDefined)
    assertEquals(store.openCount, 1)
    // The wait's 3rd coverage poll fails => the ORIGINAL SQLException PROPAGATES (never a
    // silent false); the owned connection closes EXACTLY ONCE; NO invisible retry in-call.
    intercept[SQLException](watch.awaitJournalChange(5L, 5000L))
    assertEquals(stub.closeCount, 1, "the FIRST owned connection closes EXACTLY ONCE on failure")
    assertEquals(store.openCount, 1, "NO invisible retry within the failed call")
    // VISIBLE CONTROL: the NEXT operation reopens — a DISTINCT stub connection (independently
    // tracked) with a fresh LISTEN registration on it.
    assert(watch.routingUpdate(0L, 8).isDefined, "the invalidated handle reopens on the NEXT call")
    assertEquals(store.openCount, 2, "openWatchConn called again (reopen)")
    assertEquals(store.reopenStubs.size, 1, "the reopen produced a DISTINCT stub connection")
    val reopened = store.reopenStubs.head
    assert(reopened ne stub, "distinct connection instances")
    assertEquals(reopened.sqlLog.count(s => s.startsWith("EXECUTE:") && s.contains("LISTEN")), 1,
      "LISTEN registered once PER connection (on the reopened one)")
    assertEquals(reopened.closeCount, 0, "the reopened connection is owned, not closed yet")
    assertEquals(stub.closeCount, 1, "the FIRST connection's close stays independent at 1")
    watch.close()
    assertEquals(reopened.closeCount, 1, "terminal close closes the CURRENT connection once")
    assertEquals(stub.closeCount, 1, "the first connection is NOT closed again")
  }

  test("handle: PARTIAL init failure (LISTEN) closes the acquired connection EXACTLY ONCE") {
    val stub = WatchStub(List(7L))
    stub.routingRow = new RoutingRow(true, 7L, 3L, 1L, 0L, 0L, Set("commit_head"))
    val store = new StubStore(stub)
    val watch = store.openRoutingWatch(darkforest.core.ForestId("main"))
    stub.failListenExecute = true
    // open succeeds, autoCommit/isolation succeed, LISTEN fails => PARTIAL acquisition: the
    // opened connection closes EXACTLY ONCE; the ORIGINAL failure propagates; NO in-call retry.
    intercept[SQLException](watch.routingUpdate(0L, 8))
    assertEquals(stub.closeCount, 1, "partial acquisition closes the acquired connection once")
    assertEquals(store.openCount, 1, "no invisible retry within the failed call")
    // The NEXT operation reopens a DISTINCT connection (the failure knob is INHERITED at open
    // time => LISTEN still failing => fails again, closing its OWN conn once).
    intercept[SQLException](watch.routingUpdate(0L, 8))
    assertEquals(store.reopenStubs.size, 1, "the reopen produced a DISTINCT stub connection")
    assertEquals(store.reopenStubs.head.closeCount, 1, "each failed acquisition closes its own connection once")
    assertEquals(stub.closeCount, 1, "the first connection is NOT closed again")
    assertEquals(store.openCount, 2)
    // VISIBLE CONTROL: once LISTEN succeeds, the SAME handle serves (owned == null => may reopen).
    stub.failListenExecute = false
    assert(watch.routingUpdate(0L, 8).isDefined, "once LISTEN succeeds, the handle serves")
    assertEquals(store.openCount, 3)
    assertEquals(store.reopenStubs.size, 2)
    assertEquals(store.reopenStubs(1).closeCount, 0, "the serving connection is owned, not closed")
    watch.close()
    assertEquals(store.reopenStubs(1).closeCount, 1)
    assertEquals(stub.closeCount, 1, "the first connection is NOT closed again")
  }

  test("handle: failed FIRST open acquires NOTHING (nothing closed); invalidated; NEXT reopens a DISTINCT connection") {
    val stub = WatchStub(List(7L))
    stub.routingRow = new RoutingRow(true, 7L, 3L, 1L, 0L, 0L, Set("commit_head"))
    val store = new StubStore(stub)
    store.failFirstOpen = true
    val watch = store.openRoutingWatch(darkforest.core.ForestId("main"))
    intercept[SQLException](watch.routingUpdate(0L, 8))
    assertEquals(stub.closeCount, 0, "nothing acquired => NOTHING closed (explicit)")
    assertEquals(store.openCount, 1, "the failed open attempt is counted (no invisible retry)")
    // VISIBLE CONTROL: the NEXT operation reopens a DISTINCT connection successfully.
    assert(watch.routingUpdate(0L, 8).isDefined)
    assertEquals(store.openCount, 2)
    assertEquals(store.reopenStubs.size, 1, "the reopen produced a DISTINCT stub connection")
    assertEquals(store.reopenStubs.head.closeCount, 0, "the reopened connection is owned, not closed")
    watch.close()
    assertEquals(store.reopenStubs.head.closeCount, 1, "terminal close closes the CURRENT connection")
    assertEquals(stub.closeCount, 0, "the never-acquired first stub is NOT closed")
  }

  test("handle: terminal close is race-safe (synchronized): close exactly once, no reconnect, BOTH results captured") {
    val stub = WatchStub(List(7L))
    stub.routingRow = new RoutingRow(true, 7L, 3L, 1L, 0L, 0L, Set("commit_head"))
    val store = new StubStore(stub)
    val watch = store.openRoutingWatch(darkforest.core.ForestId("main"))
    assert(watch.routingUpdate(0L, 8).isDefined, "the handle serves before close")
    assertEquals(store.openCount, 1)
    // BOUNDED + CHECKED ready/go latches (a missed latch FAILS the test — never passes silently);
    // FutureTask PROPAGATES thread failures via get(); explicit (): Unit bodies (no stray
    // Boolean from a results lambda); NO sleep-as-proof.
    val ready = new CountDownLatch(2)
    val go = new CountDownLatch(1)
    def awaitLatch(latch: CountDownLatch, what: String): Unit =
      if !latch.await(5L, TimeUnit.SECONDS) then
        throw new java.util.concurrent.TimeoutException(s"latch not reached in time: $what")
    val closer = new java.util.concurrent.FutureTask[Unit](() => {
      ready.countDown()
      awaitLatch(go, "closer go")
      watch.close()
      ()
    })
    val operator = new java.util.concurrent.FutureTask[Unit](() => {
      ready.countDown()
      awaitLatch(go, "operator go")
      val _ = watch.routingUpdate(0L, 8) // Some (update-then-close) or None (close-then-fail-closed)
      ()
    })
    val closerThread = new Thread(closer, "watch-closer")
    val operatorThread = new Thread(operator, "watch-operator")
    closerThread.setDaemon(true)
    operatorThread.setDaemon(true)
    closerThread.start()
    operatorThread.start()
    awaitLatch(ready, "both threads ready") // BOUNDED + CHECKED: both reached the barrier
    go.countDown()
    closer.get(5L, TimeUnit.SECONDS) // BOUNDED + CHECKED results from BOTH threads (errors propagate)
    operator.get(5L, TimeUnit.SECONDS)
    // EITHER interleaving is valid (update-then-close, or close-then-fail-closed update):
    assertEquals(stub.closeCount, 1, "the owned connection closes EXACTLY ONCE")
    assertEquals(store.openCount, 1, "NO reconnect after terminal close (either order)")
    watch.close()
    assertEquals(stub.closeCount, 1, "terminal close stays idempotent")
    assertEquals(watch.routingUpdate(0L, 8), None, "post-close update fails closed")
    assertEquals(store.openCount, 1, "still no reconnect")
  }

  test("handle: close FAILURE is sticky — the ORIGINAL failure is RETAINED; later calls REPORT failure (no reopen); terminal close idempotent") {
    val stub = WatchStub(List(0L), failCoverageAfter = 0) // the FIRST coverage poll fails
    stub.routingRow = new RoutingRow(true, 7L, 3L, 1L, 0L, 0L, Set("commit_head"))
    val store = new StubStore(stub)
    stub.failClose = true // the invalidating close FAILS => ownership UNCERTAIN
    val watch = store.openRoutingWatch(darkforest.core.ForestId("main"))
    // The wait fails (coverage) => invalidate => close FAILS => the ORIGINAL SQLException
    // PROPAGATES with the close failure attached as SUPPRESSED (retained, never masked).
    val thrown = intercept[SQLException](watch.awaitJournalChange(5L, 5000L))
    assertEquals(stub.closeCount, 1, "the invalidating close was ATTEMPTED exactly once")
    assert(thrown.getSuppressed.exists(_.getMessage.contains("close failed")),
      "the close failure is attached to the original (retained, not masked)")
    // LATER CALLS REPORT the sticky failure — NO reopen, NO DB touch, NO spin:
    val later = intercept[SQLException](watch.routingUpdate(0L, 8))
    assert(later.getMessage.contains("ownership uncertain"), "later calls report the ownership failure")
    assert(later.getCause != null, "the stored close failure is the reported cause")
    assertEquals(store.openCount, 1, "NO reopen on uncertain ownership")
    // VISIBLE CONTROL: explicit terminal close is idempotent (owned already null => nothing
    // is re-closed); post-terminal ops keep their fail-closed shape.
    watch.close()
    watch.close()
    assertEquals(stub.closeCount, 1, "no second close attempt")
    assertEquals(watch.routingUpdate(0L, 8), None, "post-terminal update fails closed")
    assertEquals(watch.awaitJournalChange(5L, 100L), false, "post-terminal wait fails closed")
    assertEquals(store.openCount, 1, "still no reopen")
  }

  test("handle: INVALID inputs fail closed WITHOUT opening any connection (no-open control)") {
    val stub = WatchStub(List(7L))
    val store = new StubStore(stub)
    val watch = store.openRoutingWatch(darkforest.core.ForestId("main"))
    assertEquals(watch.routingUpdate(0L, 0), None, "suffixHeads < 1 => None")
    assertEquals(watch.routingUpdate(0L, darkforest.core.JournalRangeProof.MaxRange + 1), None,
      "suffixHeads > MaxRange => None")
    assertEquals(watch.routingUpdate(-1L, 8), None, "negative previousHead => None")
    assertEquals(store.openCount, 0, "INVALID inputs open NOTHING (gates run before any open)")
    watch.close()
    assertEquals(store.openCount, 0, "close of a never-opened handle closes NOTHING")
  }

  test("handle: interrupted wait returns FALSE with the flag RESTORED; the connection is NOT invalidated (reused)") {
    val stub = WatchStub(List(0L)) // coverage never crosses the target => the loop parks in sleep
    val store = new StubStore(stub)
    val watch = store.openRoutingWatch(darkforest.core.ForestId("main"))
    @volatile var result: Boolean = true
    @volatile var flagRestored: Boolean = false
    val t = new Thread(() => {
      result = watch.awaitJournalChange(5L, 10000L)
      flagRestored = Thread.interrupted() // capture AND clear
    })
    t.setDaemon(true)
    t.start()
    // BOUNDED + CHECKED barrier (NO sleep-as-proof): wait for the loop's FIRST coverage poll.
    assert(stub.firstCoverage.await(2L, TimeUnit.SECONDS), "the loop reached its first coverage poll")
    t.interrupt()
    t.join(5000L)
    assert(!t.isAlive, "the interrupted wait must end promptly")
    assertEquals(result, false, "interrupted wait returns false (standalone semantics kept)")
    assert(flagRestored, "the interrupt flag must be RESTORED, never swallowed")
    assertEquals(stub.closeCount, 0, "an interrupt is NOT a connection failure: NOT invalidated")
    // VISIBLE CONTROL: the SAME owned connection still serves (no invalidation, no reopen).
    assertEquals(store.openCount, 1)
    assert(watch.routingUpdate(0L, 8).isDefined, "the handle still serves on the SAME connection")
    assertEquals(store.openCount, 1, "still ONE owned connection")
    watch.close()
    assertEquals(stub.closeCount, 1)
  }

  test("handle: FAILED update PROPAGATES + closes the owned connection EXACTLY ONCE; NEXT call reopens a DISTINCT connection") {
    val stub = WatchStub(List(7L))
    stub.routingRow = new RoutingRow(true, 7L, 3L, 1L, 0L, 0L, Set("commit_head"))
    val store = new StubStore(stub)
    stub.failRoutingQuery = true
    val watch = store.openRoutingWatch(darkforest.core.ForestId("main"))
    intercept[SQLException](watch.routingUpdate(0L, 8))
    assertEquals(stub.closeCount, 1, "the owned connection closes EXACTLY ONCE on update failure")
    assertEquals(store.openCount, 1, "NO invisible retry within the failed call")
    // VISIBLE CONTROL: NEXT call reopens a DISTINCT connection and serves.
    stub.failRoutingQuery = false
    assert(watch.routingUpdate(0L, 8).isDefined, "the handle serves after reopen")
    assertEquals(store.openCount, 2)
    assertEquals(store.reopenStubs.size, 1, "the reopen produced a DISTINCT stub connection")
    val reopened = store.reopenStubs.head
    assert(reopened ne stub, "distinct connection instances")
    assertEquals(reopened.sqlLog.count(s => s.startsWith("EXECUTE:") && s.contains("LISTEN")), 1,
      "LISTEN registered once PER connection (on the reopened one)")
    assertEquals(reopened.closeCount, 0, "the reopened connection is owned, not closed")
    watch.close()
    assertEquals(reopened.closeCount, 1, "terminal close closes the CURRENT connection")
    assertEquals(stub.closeCount, 1, "the first connection is NOT closed again")
  }
