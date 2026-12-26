package darkforest.postgres

import darkforest.core.*
import java.sql.{Connection, DriverManager, SQLException}
import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/**
 * Focused tests for the OPT-IN server live-window lanes (m2-A-livewindow-1835, see
 * tools/engine/m2-reads.md §A3.15). TWO tiers:
 *  A. FAKE-DRIVER lane-machinery regressions against the PRIVATE LiveWindowLane(s) helpers: the
 *     read-only/autoCommit/isolation init order, open/configure/body/commit/rollback/close/interrupt
 *     faults, the admission busy-skip + genuine saturation + no-reentry contract, idempotent
 *     terminal drain with SURFACED close errors, the deterministic held-read vs shutdown barrier,
 *     and the 1..16 budget + factory/constructor validation.
 *  B. REAL PgTestEnv regressions through the instrumented openLiveWindowConn seam: a REAL
 *     one-connection proof with read-only evidence, FULL-page parity of the lane route vs the
 *     standalone route (real forward/equal/regressed/negative, anchored deep nodeA11, filter/fold/
 *     aggregate/scope), multi-actor + security grant denied->granted->revoked + hide parity,
 *     same-head stamp stability, a real journal GAP with an exact captured-row restore control,
 *     cross-forest isolation on the same reused lane, validate-before-lease, per-call commit, and a
 *     predeclared NON-acceptance paired diagnostic (per-route nanoTime median/worst reported,
 *     single-lane dedicated opens EXACTLY 1, all compares EXACT).
 * Every negative carries a VISIBLE CONTROL; bounded awaits are REQUIRED (throw on false); NO
 * sleep-as-proof; NO fixture weakening. Titles avoid the literal words "ignored"/"skipped".
 */
class PgLiveWindowSpec extends munit.FunSuite:
  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  /** otherOakConv's ROOT node -- a visible page row before the hide, gone after it. */
  private val oakB = SyntheticForest.nodeB

  private def props: java.util.Properties =
    val p = new java.util.Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    p

  private def conn(): Connection =
    val c = DriverManager.getConnection(cfg.url, props)
    c.setAutoCommit(true)
    c

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case c: AutoCloseable => c.close()
      case _ => ()

  /** Test-only DB mutation (sanctioned: hide / grant revoke-restore / raw journal gap). */
  private def execRaw(sql: String): Unit =
    val c = conn()
    try using(c.createStatement())(_.execute(sql))
    finally c.close()

  private def hide(conv: ConversationId): Unit =
    execRaw(s"UPDATE conversations SET hidden = TRUE WHERE conversation_id = '${conv.value}'")

  /** Parentless nodes must be Roots; Runs require a parent (the store validates this). */
  private def node(id: String, parent: Option[NodeId], birth: Long, severity: Long = 1L): TreeNode =
    val kind = if parent.isEmpty then NodeKind.Root else NodeKind.Run
    TreeNode(NodeId(id), forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      kind, parent, ConversationStatus.Growing, archived = false, hidden = false,
      birth = birth, severity = severity)

  private def awaitLatch(latch: CountDownLatch, what: String): Unit =
    if !latch.await(5L, TimeUnit.SECONDS) then
      throw new java.util.concurrent.TimeoutException(s"latch not reached in time: $what")

  // ---- tier A: fake-driver lane machinery -----------------------------------

  /** Deterministic Connection stub: records the init order (read-only, autoCommit, isolation),
   *  scripts faults, counts close/rollback/commit. NO PostgreSQL, NO Docker, NO lifecycle. */
  private final class LaneStub extends InvocationHandler:
    @volatile var readOnly: Boolean = false
    @volatile var autoCommit: Boolean = true
    @volatile var isolation: Int = Connection.TRANSACTION_READ_COMMITTED
    @volatile var failSetReadOnly: Boolean = false
    @volatile var failSetAutoCommit: Boolean = false
    @volatile var failSetIsolation: Boolean = false
    @volatile var failCommit: Boolean = false
    @volatile var failClose: Boolean = false
    @volatile var failRollback: Boolean = false
    val calls: mutable.ListBuffer[String] = mutable.ListBuffer.empty[String]
    @volatile var closeCount: Int = 0
    @volatile var rollbackCount: Int = 0
    @volatile var commitCount: Int = 0
    val proxy: Connection =
      Proxy.newProxyInstance(classOf[Connection].getClassLoader, Array(classOf[Connection]), this)
        .asInstanceOf[Connection]
    def invoke(p: Any, m: Method, args: Array[AnyRef]): AnyRef = m.getName match
      case "setReadOnly" =>
        calls += s"setReadOnly(${args(0)})"
        if failSetReadOnly then throw new SQLException("stub: setReadOnly failed", "08006")
        readOnly = args(0).asInstanceOf[Boolean]
        null
      case "isReadOnly" => Boolean.box(readOnly)
      case "setAutoCommit" =>
        calls += s"setAutoCommit(${args(0)})"
        if failSetAutoCommit then throw new SQLException("stub: setAutoCommit failed", "08006")
        autoCommit = args(0).asInstanceOf[Boolean]
        null
      case "getAutoCommit" => Boolean.box(autoCommit)
      case "setTransactionIsolation" =>
        calls += s"setIso(${args(0)})"
        if failSetIsolation then throw new SQLException("stub: setTransactionIsolation failed", "08006")
        isolation = args(0).asInstanceOf[Int]
        null
      case "getTransactionIsolation" => Int.box(isolation)
      case "commit" =>
        calls += "commit"
        commitCount += 1
        if failCommit then throw new SQLException("stub: commit failed", "08006")
        null
      case "rollback" =>
        calls += "rollback"
        rollbackCount += 1
        if failRollback then throw new SQLException("stub: rollback failed", "08006")
        null
      case "close" =>
        calls += "close"
        closeCount += 1
        if failClose then throw new SQLException("stub: close failed", "08006")
        null
      case "isClosed" => Boolean.box(closeCount > 0)
      case "toString" => "LaneStub"
      case "hashCode" => Int.box(System.identityHashCode(this))
      case "equals" => Boolean.box(p.asInstanceOf[AnyRef] eq args(0))
      case _ => throw new UnsupportedOperationException(s"LaneStub: unexpected ${m.getName}")

  // ---- tier A tests: init order, faults, poison ------------------------------

  test("lane: lazy init EXACTLY ONCE as read-only THEN autoCommit=false THEN REPEATABLE READ, body, commit, reuse") {
    val stub = new LaneStub
    val lanes = new LiveWindowLanes(1, () => stub.proxy)
    val out1 = lanes.use { c => stub.calls += "body1"; c.commit(); "a" }
    val out2 = lanes.use { c => stub.calls += "body2"; c.commit(); "b" }
    assertEquals(out1, "a")
    assertEquals(out2, "b")
    // init order: setReadOnly(true) BEFORE setAutoCommit(false) BEFORE setIso(4), all before body1
    assertEquals(stub.calls.toList,
      List("setReadOnly(true)", "setAutoCommit(false)", "setIso(4)", "body1", "commit", "body2", "commit"))
    assertEquals(stub.readOnly, true, "JDBC read-only pinned on the owned lane connection")
    assertEquals(stub.autoCommit, false, "autoCommit pinned false")
    assertEquals(stub.isolation, Connection.TRANSACTION_REPEATABLE_READ, "REPEATABLE READ pinned")
    assertEquals(stub.closeCount, 0, "a successful reused lane is NEVER closed")
  }

  test("lane: an open failure propagates the ORIGINAL; nothing owned; a GENUINELY DISTINCT conn reopens") {
    val stubs = mutable.ListBuffer.empty[LaneStub]
    var failOpen = true
    val lanes = new LiveWindowLanes(1, () => {
      if failOpen then throw new SQLException("stub: open failed", "08001")
      val s = new LaneStub; stubs += s; s.proxy
    })
    val e = intercept[SQLException](lanes.use { _ => "x" })
    assert(e.getMessage.contains("open failed"), s"open failure propagates: ${e.getMessage}")
    assertEquals(stubs.length, 0, "nothing was owned => no connection object was ever created")
    failOpen = false
    assertEquals(lanes.use { _ => "ok" }, "ok", "a later independent op reopens")
    assertEquals(stubs.length, 1, "the reopen created a GENUINELY DISTINCT connection object")
  }

  test("lane: a setReadOnly configure failure closes the owned conn ONCE, preserves the original, distinct reopen") {
    val stubs = mutable.ListBuffer.empty[LaneStub]
    val lanes = new LiveWindowLanes(1, () => {
      val s = new LaneStub; stubs += s
      if stubs.length == 1 then s.failSetReadOnly = true
      s.proxy
    })
    val e = intercept[SQLException](lanes.use { _ => "x" })
    assert(e.getMessage.contains("setReadOnly failed"), s"original propagates: ${e.getMessage}")
    assertEquals(stubs(0).closeCount, 1, "partial acquisition closes the owned conn EXACTLY ONCE")
    assertEquals(lanes.use { _ => "ok" }, "ok", "safe close => later op reopens")
    assertEquals(stubs.length, 2, "the reopen used a distinct connection object")
    assertEquals(stubs(1).readOnly, true, "the reopened lane re-pins read-only")
  }

  test("lane: a setAutoCommit configure failure closes ONCE, preserves the original, distinct reopen") {
    val stubs = mutable.ListBuffer.empty[LaneStub]
    val lanes = new LiveWindowLanes(1, () => {
      val s = new LaneStub; stubs += s
      if stubs.length == 1 then s.failSetAutoCommit = true
      s.proxy
    })
    val e = intercept[SQLException](lanes.use { _ => "x" })
    assert(e.getMessage.contains("setAutoCommit failed"), s"original propagates: ${e.getMessage}")
    assertEquals(stubs(0).closeCount, 1, "partial acquisition closes EXACTLY ONCE")
    assertEquals(lanes.use { _ => "ok" }, "ok")
    assertEquals(stubs.length, 2, "the reopen used a distinct connection object")
  }

  test("lane: a setTransactionIsolation configure failure closes ONCE, preserves the original, distinct reopen") {
    val stubs = mutable.ListBuffer.empty[LaneStub]
    val lanes = new LiveWindowLanes(1, () => {
      val s = new LaneStub; stubs += s
      if stubs.length == 1 then s.failSetIsolation = true
      s.proxy
    })
    val e = intercept[SQLException](lanes.use { _ => "x" })
    assert(e.getMessage.contains("setTransactionIsolation failed"), s"original propagates: ${e.getMessage}")
    assertEquals(stubs(0).closeCount, 1, "partial acquisition closes EXACTLY ONCE")
    assertEquals(lanes.use { _ => "ok" }, "ok")
    assertEquals(stubs.length, 2, "the reopen used a distinct connection object")
  }

  test("lane: a body failure rolls back, closes ONCE, preserves the ORIGINAL; a distinct conn reopens") {
    val stubs = mutable.ListBuffer.empty[LaneStub]
    val lanes = new LiveWindowLanes(1, () => { val s = new LaneStub; stubs += s; s.proxy })
    val boom = new RuntimeException("body boom")
    val e = intercept[RuntimeException](lanes.use { _ => throw boom })
    assert(e eq boom, "the ORIGINAL throwable is preserved (not a wrapper)")
    assertEquals(stubs(0).rollbackCount, 1, "rollback attempted on a fault")
    assertEquals(stubs(0).closeCount, 1, "owned conn closed EXACTLY ONCE")
    assertEquals(lanes.use { _ => "ok" }, "ok", "safe close => a distinct conn reopens")
    assertEquals(stubs.length, 2)
  }

  test("lane: a commit failure rolls back, closes ONCE, preserves the ORIGINAL") {
    val stub = new LaneStub
    stub.failCommit = true
    val lanes = new LiveWindowLanes(1, () => stub.proxy)
    val e = intercept[SQLException](lanes.use { c => c.commit() })
    assert(e.getMessage.contains("commit failed"), s"commit failure propagates: ${e.getMessage}")
    assertEquals(stub.rollbackCount, 1)
    assertEquals(stub.closeCount, 1)
  }

  test("lane: a body fault with a FAILING rollback attaches the rollback error as suppressed") {
    val stub = new LaneStub
    stub.failRollback = true
    val lanes = new LiveWindowLanes(1, () => stub.proxy)
    val boom = new SQLException("body boom", "08006")
    val e = intercept[SQLException](lanes.use { _ => throw boom })
    assert(e eq boom, "the ORIGINAL still propagates")
    assertEquals(stub.closeCount, 1)
    assertEquals(e.getSuppressed.length, 1, "the rollback cleanup error is attached")
    assert(e.getSuppressed.apply(0).getMessage.contains("rollback failed"))
  }

  test("lane: an UNCERTAIN close sticks POISON; original + close error surface; the lane is never reused") {
    val stub = new LaneStub
    stub.failClose = true
    var opens = 0
    val lanes = new LiveWindowLanes(1, () => { opens += 1; stub.proxy })
    val boom = new SQLException("body boom", "08006")
    val e = intercept[SQLException](lanes.use { _ => throw boom })
    assert(e eq boom, "the ORIGINAL still propagates")
    assertEquals(e.getSuppressed.length, 1, "the close cleanup error is attached")
    assert(e.getSuppressed.apply(0).getMessage.contains("close failed"))
    // ownership is UNCERTAIN => the poisoned lane is NEVER reused (no reopen, no second close)
    val e2 = intercept[SQLException](lanes.use { _ => "x" })
    assert(e2.getMessage.contains("saturated"), s"the poisoned lane is not claimable: ${e2.getMessage}")
    assertEquals(opens, 1, "the poisoned lane was NOT reopened")
    assertEquals(stub.closeCount, 1, "the poisoned lane was NOT re-closed")
  }

  // ---- tier A tests: interrupt, admission, drain, validation, barrier --------

  test("lane: an interrupted body RESTORES the interrupt flag and preserves the ORIGINAL (manual catch)") {
    val stub = new LaneStub
    val lanes = new LiveWindowLanes(1, () => stub.proxy)
    Thread.interrupted() // clear any stale flag
    try
      val ie = new InterruptedException("body interrupted")
      // MANUAL catch (NOT munit.intercept): InterruptedException is NOT NonFatal.
      var caught: Throwable = null
      try lanes.use { _ => throw ie }
      catch case e: InterruptedException => caught = e
      assert(caught eq ie, "the ORIGINAL InterruptedException is preserved")
      assert(Thread.currentThread().isInterrupted, "the interrupt flag is RESTORED")
    finally Thread.interrupted() // always clear
    assertEquals(stub.closeCount, 1, "the owned conn is still closed once")
  }

  test("lanes: the admission wrap SKIPS a busy lane and claims the next FREE healthy lane") {
    // DISTINCT stubs per lane, assigned by a THREAD-SAFE counter; one shared stub would conflate the
    // two lanes and hide the very wrap behaviour under test.
    val stubs = Vector.tabulate(2)(_ => new LaneStub)
    val assign = new AtomicInteger(0)
    val lanes = new LiveWindowLanes(2, () => stubs(assign.getAndIncrement()).proxy)
    val aHeld = new CountDownLatch(1)
    val aRelease = new CountDownLatch(1)
    val holder = new java.util.concurrent.FutureTask[Unit](() => {
      lanes.use { _ =>
        aHeld.countDown()
        val ok = aRelease.await(5L, TimeUnit.SECONDS)
        assert(ok, "the release latch did not open within the bounded wait") // FAIL on timeout
        ()
      }
    })
    val holderThread = new Thread(holder, "lane-holder")
    holderThread.setDaemon(true)
    holderThread.start()
    try
      awaitLatch(aHeld, "holder reached its body") // holder claims lane 0 (start=0), cursor->1
      // Advance the cursor so the NEXT use() wraps INTO the busy lane 0: holder did start=0
      // (cursor->1); a dummy use() does start=1 (lane 1 free), cursor->2; main then does start=0
      // (lane 0 BUSY) -> wraps -> lane 1 (FREE) -> claims.
      lanes.use { _ => () } // dummy: lane 1 free, advances cursor to 2
      var usedSecondProxy = false
      val out = lanes.use { c =>
        // WHILE the holder still holds lane 0, main must claim the SAME second actual proxy (lane 1).
        usedSecondProxy = c eq stubs(1).proxy
        "main"
      }
      assertEquals(out, "main", "the wrap skipped busy lane 0 and used the free lane 1")
      assert(usedSecondProxy, "main used the SAME second actual proxy (lane 1's distinct stub)")
      aRelease.countDown()
      holder.get(5L, TimeUnit.SECONDS) // BOUNDED + CHECKED (propagates holder errors)
    finally
      aRelease.countDown() // idempotent; ALWAYS release even after a failure
      holderThread.join(5000) // bounded join even after a failure
  }

  test("lanes: genuine saturation (no free healthy lane) rejects visibly WITHOUT an extra open") {
    val stub = new LaneStub
    var opens = 0
    val lanes = new LiveWindowLanes(1, () => { opens += 1; stub.proxy })
    val held = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val holder = new java.util.concurrent.FutureTask[Unit](() => {
      lanes.use { _ =>
        held.countDown()
        val ok = release.await(5L, TimeUnit.SECONDS)
        assert(ok, "the release latch did not open within the bounded wait") // FAIL on timeout
        ()
      }
    })
    val holderThread = new Thread(holder, "lane-holder")
    holderThread.setDaemon(true)
    holderThread.start()
    try
      awaitLatch(held, "holder reached its body") // the only lane is now busy
      val e = intercept[SQLException](lanes.use { _ => "should-not-run" })
      assert(e.getMessage.contains("saturated"), s"saturation rejection: ${e.getMessage}")
      assertEquals(opens, 1, "saturation opened NO extra connection (the lane budget is hard)")
      release.countDown()
      holder.get(5L, TimeUnit.SECONDS) // BOUNDED + CHECKED (propagates holder errors)
    finally
      release.countDown() // idempotent; ALWAYS release even after a failure
      holderThread.join(5000) // bounded join even after a failure
  }

  test("lanes: same-thread recursive use across lanes is rejected WITHOUT invalidating the shared conn") {
    val stub = new LaneStub
    val lanes = new LiveWindowLanes(2, () => stub.proxy)
    val out = lanes.use { c =>
      val e = intercept[SQLException](lanes.use { _ => "nested" })
      assert(e.getMessage.contains("reentrant"), s"reentrant rejection: ${e.getMessage}")
      c.commit()
      "outer"
    }
    assertEquals(out, "outer")
    assertEquals(stub.closeCount, 0, "the rejected recursive claim did NOT close the shared conn")
    assertEquals(stub.rollbackCount, 0, "the rejected recursive claim did NOT roll back")
  }

  test("lanes: terminal drain is IDEMPOTENT; a failing drain close sticks poison and SURFACES the error") {
    val stub = new LaneStub
    val lanes = new LiveWindowLanes(1, () => stub.proxy)
    lanes.use { _ => "warm" }
    lanes.shutdown()
    assertEquals(stub.closeCount, 1, "drain closes the owned conn once")
    lanes.shutdown()
    assertEquals(stub.closeCount, 1, "drain is idempotent (no second close, no throw)")
    // a FAILING drain close: sticks poison and SURFACES the first error (never swallowed)
    val stub2 = new LaneStub
    stub2.failClose = true
    val lanes2 = new LiveWindowLanes(1, () => stub2.proxy)
    lanes2.use { _ => "warm" }
    val e = intercept[SQLException](lanes2.shutdown())
    assert(e.getMessage.contains("close failed"), s"the drain close error is surfaced: ${e.getMessage}")
    val e2 = intercept[SQLException](lanes2.use { _ => "x" })
    assert(e2.getMessage.contains("shut down"), s"post-shutdown refuses: ${e2.getMessage}")
    assertEquals(stub2.closeCount, 1, "the uncertain close happened exactly once (never re-closed)")
  }

  test("lanes: a REENTRANT shutdown (caller holds a lane) is REJECTED; the lane stays usable; normal shutdown drains") {
    val stub = new LaneStub
    val lanes = new LiveWindowLanes(1, () => stub.proxy)
    var reentrantRejected: Throwable = null
    val out = lanes.use { _ =>
      // calling shutdown() from INSIDE the use body: the CURRENT thread holds the lane, so the
      // reentrant shutdown must be REJECTED (it must NOT drain/close the in-use connection).
      try lanes.shutdown() catch case e: SQLException => reentrantRejected = e
      "body-result"
    }
    assert(reentrantRejected != null, "the reentrant shutdown was rejected")
    assert(reentrantRejected.getMessage.contains("reentrant"), s"reentrant rejection: ${reentrantRejected.getMessage}")
    assertEquals(out, "body-result", "the use body completed normally despite the rejected shutdown")
    assertEquals(stub.closeCount, 0, "the rejected reentrant shutdown did NOT close the in-use conn")
    // the lane is STILL USABLE after the rejected reentrant shutdown
    assertEquals(lanes.use { _ => "again" }, "again", "the lane is still usable")
    // NORMAL shutdown (not reentrant) now drains
    lanes.shutdown()
    assertEquals(stub.closeCount, 1, "the normal shutdown drained the owned conn once")
  }

  test("lanes: multi-lane terminal drain closes EVERY lane; FIRST close failure surfaced with a SECOND suppressed; later lanes still close; idempotent no reclose") {
    val stubs = Vector.tabulate(3)(_ => new LaneStub)
    val assign = new AtomicInteger(0)
    val lanes = new LiveWindowLanes(3, () => stubs(assign.getAndIncrement()).proxy)
    assertEquals(lanes.use { _ => "a" }, "a")
    assertEquals(lanes.use { _ => "b" }, "b")
    assertEquals(lanes.use { _ => "c" }, "c")
    assertEquals(assign.get(), 3, "three distinct connections opened (one per lane)")
    // the FIRST and a MIDDLE lane fail to close; the LATER lane still closes successfully
    stubs(0).failClose = true
    stubs(1).failClose = true
    val e = intercept[SQLException](lanes.shutdown())
    assert(e.getMessage.contains("close failed"), s"the FIRST drain close failure is surfaced: ${e.getMessage}")
    assertEquals(e.getSuppressed.length, 1, "a SECOND close failure is suppressed onto the first")
    assert(e.getSuppressed.apply(0).getMessage.contains("close failed"), "the suppressed error is a close failure")
    // EVERY lane attempted its close exactly once; the LATER lane closed despite the earlier failures
    assertEquals(stubs(0).closeCount, 1, "lane 0 close attempted once (failed)")
    assertEquals(stubs(1).closeCount, 1, "lane 1 close attempted once (failed)")
    assertEquals(stubs(2).closeCount, 1, "the LATER lane 2 still closed")
    // idempotent: a second shutdown does NOT re-close any lane
    lanes.shutdown()
    assertEquals(stubs(0).closeCount, 1, "no re-close of lane 0")
    assertEquals(stubs(1).closeCount, 1, "no re-close of lane 1")
    assertEquals(stubs(2).closeCount, 1, "no re-close of lane 2")
  }

  test("lanes: fixed budget 1..16 validated; round-robin distributes; shutdown rejects further use") {
    intercept[IllegalArgumentException](new LiveWindowLanes(0, () => throw new SQLException("x", "08006")))
    intercept[IllegalArgumentException](new LiveWindowLanes(17, () => throw new SQLException("x", "08006")))
    val one = new LiveWindowLanes(1, () => throw new SQLException("x", "08006"))
    one.shutdown() // nothing owned => clean no-op
    // round-robin: 3 lanes each open their OWN connection once
    val stubs = (1 to 3).map(_ => new LaneStub)
    var idx = 0
    val lanes = new LiveWindowLanes(3, () => { val s = stubs(idx); idx += 1; s.proxy })
    assertEquals(lanes.use { _ => "a" }, "a")
    assertEquals(lanes.use { _ => "b" }, "b")
    assertEquals(lanes.use { _ => "c" }, "c")
    assertEquals(idx, 3, "round-robin opened each lane's own connection exactly once")
    lanes.shutdown()
    val e = intercept[SQLException](lanes.use { _ => "x" })
    assert(e.getMessage.contains("shut down"), s"post-shutdown rejection: ${e.getMessage}")
  }

  test("createForServer validates the lane budget BEFORE any migration/DB access") {
    // validation is the FIRST action: an out-of-range count is rejected with IllegalArgumentException
    // BEFORE ensureSchema/DriverManager (an INVALID placeholder url is never dialed). Visible control:
    // the rejection is the SPECIFIC validation error (the message names the 1..16 budget), not a
    // connection failure.
    val e0 = intercept[IllegalArgumentException](
      PgStore.createForServer("jdbc:invalid:lane", "", "", 0))
    assert(e0.getMessage.contains("1..16"), s"validation names the budget: ${e0.getMessage}")
    val e17 = intercept[IllegalArgumentException](
      PgStore.createForServer("jdbc:invalid:lane", "", "", 17))
    assert(e17.getMessage.contains("1..16"), s"validation names the budget: ${e17.getMessage}")
  }

  test("constructor rejects a negative or >16 lane count directly; 0 is standalone") {
    // the ctor guard is the FIRST statement: invalid counts throw BEFORE any field init / DB access.
    intercept[IllegalArgumentException](new PgStore("jdbc:invalid:lane", "", "", -1))
    intercept[IllegalArgumentException](new PgStore("jdbc:invalid:lane", "", "", 17))
    // visible control: 0 (standalone) passes the guard and constructs WITHOUT rejecting (the ctor
    // only validates the count; it never dials the invalid placeholder url).
    val standalone = new PgStore("jdbc:invalid:lane", "", "", 0)
    assert(standalone != null, "a 0-lane (standalone) store constructs without rejecting")
  }

  test("lanes: shutdown WAITS for a held read; admission is observably closed WHILE the read holds") {
    val stub = new LaneStub
    val lanes = new LiveWindowLanes(1, () => stub.proxy) // single lane
    val holding = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val reader = new java.util.concurrent.FutureTask[Unit](() => {
      lanes.use { _ =>
        holding.countDown()
        val ok = release.await(5L, TimeUnit.SECONDS)
        assert(ok, "the release latch did not open within the bounded wait") // FAIL on timeout
        ()
      }
    })
    val readerThread = new Thread(reader, "lane-reader")
    readerThread.setDaemon(true)
    readerThread.start()
    val shutdownDone = new CountDownLatch(1)
    val shutter = new Thread(() => {
      lanes.shutdown()
      shutdownDone.countDown()
    }, "lane-shutter")
    try
      awaitLatch(holding, "reader holds the lane") // BOUNDED + CHECKED
      shutter.setDaemon(true)
      shutter.start()
      // OBSERVE admission closed WHILE the reader holds: a new read is rejected "shut down" (a bounded
      // POSITIVE observation -- NOT a negative timer). The drain CANNOT complete while the reader holds
      // the lane lock, so the owned conn is still open at this point (the deterministic barrier).
      // The bounded spin is THROTTLED with onSpinWait -- NOT sleep-as-proof.
      var sawShutdownReject = false
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
      while !sawShutdownReject && System.nanoTime() < deadline do
        try lanes.use { _ => () }
        catch
          case e: SQLException =>
            if e.getMessage.contains("shut down") then sawShutdownReject = true
        if !sawShutdownReject then java.util.concurrent.locks.LockSupport.parkNanos(1000000L)
      assert(sawShutdownReject, "admission is observably closed while the read holds")
      assertEquals(stub.closeCount, 0, "the drain has NOT closed the held read's conn yet (barrier)")
      release.countDown()
      reader.get(5L, TimeUnit.SECONDS) // BOUNDED + CHECKED (propagates reader errors)
      readerThread.join(5000)
      assert(shutdownDone.await(5L, TimeUnit.SECONDS), "shutdown completes once the read finishes")
      shutter.join(5000)
      assertEquals(stub.closeCount, 1, "the held read's connection is closed by the drain AFTER the read")
      val e = intercept[SQLException](lanes.use { _ => "x" })
      assert(e.getMessage.contains("shut down"), s"post-shutdown rejection: ${e.getMessage}")
      assertEquals(stub.closeCount, 1, "no second open/close after shutdown")
    finally
      release.countDown() // idempotent; ALWAYS release the reader even after a failure
      readerThread.join(5000) // bounded join even after a failure
      shutter.join(5000) // bounded join even after a failure
  }

  // ---- tier B: REAL PostgreSQL through the instrumented seam -----------------

  /** A PgStore that INSTRUMENTS the protected openLiveWindowConn seam (counts + keeps conns). */
  private final class CountingLiveStore(url: String, user: String, password: String, lanes: Int)
      extends PgStore(url, user, password, lanes):
    private val opens = new AtomicInteger(0)
    private val connLock = new Object
    private val buf = mutable.ListBuffer.empty[Connection]
    override protected def openLiveWindowConn(): Connection =
      val c = super.openLiveWindowConn()
      opens.incrementAndGet()
      connLock.synchronized { buf += c }
      c
    def openCount: Int = opens.get()
    def laneConns: List[Connection] = connLock.synchronized { buf.toList }

  private def freshLiveStore(lanes: Int): CountingLiveStore =
    val s = new CountingLiveStore(cfg.url, cfg.user, cfg.password, lanes)
    s.ensureSchema()
    Seed.seed(cfg.url, cfg.user, cfg.password)
    s

  private def seededPair(lanes: Int): (CountingLiveStore, PgStore) =
    val laneStore = freshLiveStore(lanes)
    val standalone = PgStore.create(cfg.url, cfg.user, cfg.password)
    (laneStore, standalone)

  test("REAL one-connection proof: lanes=2 reuses EXACTLY two connections; read-only evidence; close() ACTUALLY closes") {
    val s = freshLiveStore(2)
    val req = WindowRequest(anchor = None, after = 10)
    try
      (1 to 8).foreach(_ => s.windowWithCoverage(ana, forest, req, 0L))
      assertEquals(s.openCount, 2, "EXACTLY two lane connections opened (one per lane), then reused")
      assert(s.laneConns.forall(c => !c.isClosed), "lane connections stay open across calls")
      // READ-ONLY evidence: every dedicated lane connection is JDBC read-only (pinned before txn)
      assert(s.laneConns.forall(c => c.isReadOnly), "every lane connection is JDBC read-only")
    finally s.close()
    assert(s.laneConns.forall(c => c.isClosed), "close() drained: every lane connection is closed")
    val e = intercept[SQLException](s.windowWithCoverage(ana, forest, req, 0L))
    assert(e.getMessage.contains("shut down"), s"post-close reads are rejected: ${e.getMessage}")
    assertEquals(s.openCount, 2, "no connection is opened after shutdown")
  }

  test("REAL parity: lane windowWithCoverage == standalone for a REAL forward / equal / regressed / negative interval") {
    val (laneStore, standalone) = seededPair(2)
    try
      // The fresh seed has head=0; a journaled write makes head>0 so afterHead=0 is a REAL
      // positive forward interval (afterHead < head), not a trivial equal case.
      laneStore.addNode(node("n-lw-parity", None, 10L))
      val req = WindowRequest(anchor = None, after = 100)
      val baseHead = standalone.window(ana, forest, req).head
      assert(baseHead > 0L, s"control: the journaled write advanced the head (baseHead=$baseHead)")
      val cases = List(0L, baseHead, baseHead + 5L, -1L) // forward / equal / regressed / negative
      cases.foreach { ah =>
        val lp = laneStore.windowWithCoverage(ana, forest, req, ah)
        val sp = standalone.windowWithCoverage(ana, forest, req, ah)
        assertEquals(lp, sp, s"FULL-page parity for afterHead=$ah")
        // REQUIRE the proof (a None would SILENTLY skip the whole check via foreach) and pin its
        // EXACT heads/forest before judging `covered`.
        val cov = lp.coverageProof.getOrElse(fail(s"coverage proof must be present for afterHead=$ah"))
        assertEquals(cov.forestId, forest, s"coverage proof forestId for afterHead=$ah")
        assertEquals(cov.afterHead, ah, s"coverage proof afterHead for afterHead=$ah")
        assertEquals(cov.throughHead, lp.head, s"coverage proof throughHead == page head for afterHead=$ah")
        if ah < 0L then assert(!cov.covered, s"negative afterHead=$ah => not covered")
        else if ah == baseHead then assert(cov.covered, "equal case is trivially covered")
        else if ah > baseHead then assert(!cov.covered, s"regressed afterHead=$ah => not covered")
        else assert(cov.covered, s"REAL forward afterHead=$ah < head=$baseHead => covered")
      }
    finally { laneStore.close(); standalone.close() }
  }

  test("REAL parity: lane == standalone for an anchored deep window (nodeA11), filters, folds, aggregate detail, scope") {
    val (laneStore, standalone) = seededPair(2)
    try
      val reqs = List(
        WindowRequest(anchor = Some(SyntheticForest.nodeA11), before = 3, after = 3, maxRows = 50),
        WindowRequest(anchor = None, after = 100, workspaceScope = Some(SyntheticSeed.oak)),
        WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Failed)),
        WindowRequest(anchor = None, after = 100, minDepth = 0, maxDepth = Some(2)),
        WindowRequest(anchor = None, after = 100, detail = WindowDetail.Aggregate),
        WindowRequest(anchor = None, after = 100, layout = WindowLayout.Compact),
        WindowRequest(anchor = None, after = 100, folds = Set(SyntheticForest.nodeA)))
      reqs.foreach { req =>
        val lp = laneStore.windowWithCoverage(ana, forest, req, 0L)
        val sp = standalone.windowWithCoverage(ana, forest, req, 0L)
        assertEquals(lp, sp, s"FULL-page parity for $req")
      }
    finally { laneStore.close(); standalone.close() }
  }

  test("REAL parity + security: lane == standalone across actors; a hide excludes identically (visible control)") {
    val (laneStore, standalone) = seededPair(2)
    try
      val req = WindowRequest(anchor = None, after = 100)
      List(ana, ben, rae).foreach { actor =>
        assertEquals(laneStore.windowWithCoverage(actor, forest, req, 0L),
          standalone.windowWithCoverage(actor, forest, req, 0L), s"parity for actor ${actor.value}")
      }
      // visible control BEFORE the hide: otherOakConv's root is on the page
      val before = laneStore.windowWithCoverage(ana, forest, req, 0L).nodes.map(_.id)
      assert(before.contains(oakB), "control: n-oak-b is visible before the hide")
      hide(SyntheticSeed.otherOakConv) // unjournaled viewEpoch bump; head UNCHANGED
      val afterLane = laneStore.windowWithCoverage(ana, forest, req, 0L)
      assertEquals(afterLane, standalone.windowWithCoverage(ana, forest, req, 0L), "parity after hide")
      assert(!afterLane.nodes.map(_.id).contains(oakB), "the hidden conversation's root is excluded")
      assert(afterLane.nodes.map(_.id).exists(id => id != oakB), "control: other rows remain")
    finally { laneStore.close(); standalone.close() }
  }

  test("REAL: same-head stamp stability + unjournaled-hide sensitivity on the lane route") {
    val s = freshLiveStore(2)
    try
      val req = WindowRequest(anchor = None, after = 100)
      val p1 = s.windowWithCoverage(ana, forest, req, 0L)
      val p2 = s.windowWithCoverage(ana, forest, req, 0L)
      assertEquals(p1.head, p2.head, "head is stable with no writes")
      assertEquals(p1.routingStamp, p2.routingStamp, "routing stamp is stable at the same head")
      assert(p2.routingStamp.isDefined, "the stamp is present (not unknown)")
      val headBefore = p2.head
      hide(SyntheticSeed.otherOakConv) // unjournaled: viewEpoch bumps, head UNCHANGED
      val p3 = s.windowWithCoverage(ana, forest, req, 0L)
      assertEquals(p3.head, headBefore, "an unjournaled hide does NOT advance the head")
      assert(p3.routingStamp.isDefined, "the stamp is still present after the hide")
      assert(p3.routingStamp.get.viewEpoch > p2.routingStamp.get.viewEpoch,
        "the hide bumps viewEpoch at the SAME head (conservative invalidation input)")
    finally s.close()
  }

  test("REAL: the lane route reports covered=false across a real journal GAP -- exact captured-row restore") {
    val s = freshLiveStore(1)
    try
      val req = WindowRequest(anchor = None, after = 100)
      val h0 = s.head(forest) // 0 after the seed (journal wiped, head reset)
      s.addNode(node("n-lw-g1", None, 100L))
      s.addNode(node("n-lw-g2", Some(NodeId("n-lw-g1")), 101L))
      s.addNode(node("n-lw-g3", Some(NodeId("n-lw-g2")), 102L))
      val h = s.head(forest)
      assert(h == h0 + 3L, s"three journaled writes advance the head by 3 (h0=$h0, h=$h)")
      // contiguous => the proof EXISTS and reports covered
      assert(s.windowWithCoverage(ana, forest, req, h0).coverageProof.exists(_.covered),
        "contiguous journal => covered")
      // capture the EXACT middle row BEFORE deleting (the restore must be the EXACT row)
      val middle = s.journalRange(forest, h0, h0 + 3L)
        .flatMap(_.find(_.commitHead == h0 + 2L)).getOrElse(fail("the middle row must exist pre-delete"))
      execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}' AND commit_head = ${h0 + 2}")
      // GAP => the proof EXISTS and reports NOT covered: exists(!_.covered), NOT !exists(_.covered)
      assert(s.windowWithCoverage(ana, forest, req, h0).coverageProof.exists(!_.covered),
        "a real journal GAP => the proof exists and reports NOT covered")
      // VISIBLE CONTROL: restore the EXACT captured row (original seq + payload + head)
      val ownerSql = middle.ownerAfter match
        case Some(a) => s"'${a.value}'"
        case None => "NULL"
      execRaw(s"""INSERT INTO journal (seq, forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
                  |VALUES (${middle.seq}, '${forest.value}', '${middle.conversationId.value}', '${middle.op}', ${middle.revBefore},
                  |        ${middle.revAfter}, $ownerSql, ${middle.commitHead})""".stripMargin)
      assert(s.windowWithCoverage(ana, forest, req, h0).coverageProof.exists(_.covered),
        "restoring the EXACT row restores coverage")
    finally s.close()
  }

  test("REAL: lane route is forest-scoped; full-page parity + per-forest positive scoped ids on the SAME reused lane") {
    val s = freshLiveStore(1) // single lane, reused across forests
    val standalone = PgStore.create(cfg.url, cfg.user, cfg.password)
    try
      execRaw("INSERT INTO forests (forest_id, head) VALUES ('xf', 0) ON CONFLICT DO NOTHING")
      val xf = ForestId("xf")
      val req = WindowRequest(anchor = None, after = 100)
      // the second forest has no nodes => empty page, faithfully echoed forest id (no leaked ids)
      val xfPage = s.windowWithCoverage(ana, xf, req, 0L)
      assert(xfPage.nodes.isEmpty, "the second forest has no nodes => an empty page")
      assertEquals(xfPage.forestId, xf, "the second forest id is echoed faithfully")
      // xf is genuinely EMPTY: require STANDALONE parity too, and claim NO xf positive node id
      assertEquals(xfPage, standalone.windowWithCoverage(ana, xf, req, 0L), "xf empty-page standalone parity")
      // the main forest page (SAME reused lane): FULL-page parity + its OWN positive scoped ids
      val mainPage = s.windowWithCoverage(ana, forest, req, 0L)
      assertEquals(mainPage, standalone.windowWithCoverage(ana, forest, req, 0L), "full-page parity (main)")
      assertEquals(mainPage.forestId, forest, "the main forest id is echoed")
      val mainIds = mainPage.nodes.map(_.id).toSet
      assert(mainIds.contains(SyntheticForest.nodeA), "main page carries main-forest's own positive id n-oak-a")
      assert(mainIds.contains(SyntheticForest.nodeB), "main page carries main-forest's own positive id n-oak-b")
      // SAME reused lane: both forests were served on the single dedicated connection
      assertEquals(s.openCount, 1, "both forests rode the SAME single lane connection")
    finally { s.close(); standalone.close() }
  }

  test("REAL security: actor denied -> newly granted -> revoked on the SAME live lane; unseen inverse + standalone parity") {
    val (laneStore, standalone) = seededPair(1) // single lane, reused
    val req = WindowRequest(anchor = None, after = 100)
    try
      // baseline: ana (granted by the seed) sees the forest
      val base = laneStore.windowWithCoverage(ana, forest, req, 0L)
      assert(base.nodes.nonEmpty, "control: granted ana sees nodes")
      // DENIED: revoke ana's Read grant on oak (scoped to THIS forest)
      execRaw("DELETE FROM membership_grants WHERE forest_id = 'main' AND actor_id = 'ana' AND workspace_id = 'oak' AND permission = 'Read'")
      val denied = laneStore.windowWithCoverage(ana, forest, req, 0L)
      assert(denied.nodes.isEmpty, "denied ana sees nothing (the unseen set)")
      assertEquals(denied, standalone.windowWithCoverage(ana, forest, req, 0L), "DENIED snapshot standalone parity")
      // NEWLY GRANTED: restore the Read grant => the previously-unseen nodes become visible (inverse)
      execRaw("INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES ('main', 'ana', 'oak', 'Read')")
      val granted = laneStore.windowWithCoverage(ana, forest, req, 0L)
      assert(granted.nodes.nonEmpty, "the previously-unseen nodes are now visible (inverse of denied)")
      assertEquals(granted.nodes.map(_.id), base.nodes.map(_.id), "re-granted view matches the pre-revocation view")
      assertEquals(granted, standalone.windowWithCoverage(ana, forest, req, 0L), "GRANTED snapshot standalone parity")
      // REVOKED again (scoped to THIS forest)
      execRaw("DELETE FROM membership_grants WHERE forest_id = 'main' AND actor_id = 'ana' AND workspace_id = 'oak' AND permission = 'Read'")
      val revoked = laneStore.windowWithCoverage(ana, forest, req, 0L)
      assert(revoked.nodes.isEmpty, "revocation denies again")
      assertEquals(revoked, standalone.windowWithCoverage(ana, forest, req, 0L), "REVOKED snapshot standalone parity")
      // SAME reused lane for denied/granted/revoked
      assertEquals(laneStore.openCount, 1, "denied/granted/revoked all rode the SAME single lane connection")
      // fresh standalone parity: with the grant restored, lane and a fresh standalone agree
      execRaw("INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES ('main', 'ana', 'oak', 'Read')")
      assertEquals(laneStore.windowWithCoverage(ana, forest, req, 0L),
        standalone.windowWithCoverage(ana, forest, req, 0L), "fresh standalone parity (granted view)")
    finally { laneStore.close(); standalone.close() }
  }

  test("REAL: request validated BEFORE any lease -- an invalid request opens NO lane connection") {
    val s = freshLiveStore(2)
    try
      intercept[ReadRequestError](s.windowWithCoverage(ana, forest, WindowRequest(anchor = None, after = -1), 0L))
      assertEquals(s.openCount, 0, "no lane connection is opened for an invalid (negative budget) request")
      intercept[ReadRequestError](s.windowWithCoverage(ana, forest, WindowRequest(anchor = None, after = 0, maxRows = 0), 0L))
      assertEquals(s.openCount, 0, "still no lane connection after a second invalid request")
    finally s.close()
  }

  test("REAL: the lane commits after EVERY read (no transaction is held open) and a later fresh write is visible") {
    val s = freshLiveStore(1)
    try
      val req = WindowRequest(anchor = None, after = 100)
      val p1 = s.windowWithCoverage(ana, forest, req, 0L)
      // a fresh journaled write AFTER the first lane read
      s.addNode(node("n-lw-fresh", None, 20L))
      val p2 = s.windowWithCoverage(ana, forest, req, 0L)
      assert(p2.head > p1.head, s"the fresh write is visible to a later lane read (p1.head=${p1.head}, p2.head=${p2.head})")
      assert(p2.nodes.exists(_.id == NodeId("n-lw-fresh")), "the fresh node appears on the later lane page")
      // the single lane connection was REUSED (not reopened) and stays read-only
      assertEquals(s.openCount, 1, "the lane connection is reused across reads")
      val laneConn = s.laneConns.head
      assert(!laneConn.isClosed, "the lane connection stays open")
      assert(laneConn.isReadOnly, "the lane connection remains read-only")
    finally s.close()
  }

  test("REAL: the dedicated lane connection carries the SERVER-SIDE statement_timeout (options property)") {
    val s = freshLiveStore(1)
    val req = WindowRequest(anchor = None, after = 10)
    try
      s.windowWithCoverage(ana, forest, req, 0L) // opens + configures the single lane connection
      assertEquals(s.openCount, 1, "exactly one dedicated lane connection")
      val laneConn = s.laneConns.head
      // PROBE the SERVER-SIDE statement_timeout on the test's OWN retained connection. The lane
      // pinned autocommit=false, so the probe's transaction is ended with a finally commit. This is
      // a liveness bound ONLY -- NO hard wall-clock / response-time promise.
      try
        using(laneConn.createStatement()) { stmt =>
          using(stmt.executeQuery(
            "SELECT current_setting('statement_timeout')::interval = interval '10 seconds'")) { rs =>
            assert(rs.next(), "the current_setting probe returns a row")
            assert(rs.getBoolean(1),
              "the lane connection's statement_timeout is 10 seconds (options=-c statement_timeout=10000)")
          }
        }
      finally laneConn.commit()
    finally s.close()
  }

  test("DIAGNOSTIC (NON-ACCEPTANCE): interleaved standalone-vs-lane samples -- EXACT compares, sanitized medians/worst, actual dedicated opens") {
    val laneStore = freshLiveStore(1) // single lane => exactly ONE dedicated open expected
    val standalone = PgStore.create(cfg.url, cfg.user, cfg.password)
    try
      val req = WindowRequest(anchor = None, after = 100)
      // a SEPARATE first pair (warmup), excluded from the samples -- still EXACT-compared
      assertEquals(laneStore.windowWithCoverage(ana, forest, req, 0L),
        standalone.windowWithCoverage(ana, forest, req, 0L), "warmup pair standalone-vs-lane parity")
      val n = 16
      val laneMs = mutable.ListBuffer.empty[Double]
      val stdMs = mutable.ListBuffer.empty[Double]
      var i = 0
      while i < n do
        // ALTERNATING order per sample to avoid a systematic ordering bias; the nanoTime windows
        // CLOSE BEFORE the page comparison, so the timings EXCLUDE the assertion.
        val sampled =
          if i % 2 == 0 then
            val t0 = System.nanoTime()
            val lp = laneStore.windowWithCoverage(ana, forest, req, 0L)
            val t1 = System.nanoTime()
            val t2 = System.nanoTime()
            val sp = standalone.windowWithCoverage(ana, forest, req, 0L)
            val t3 = System.nanoTime()
            (lp, sp, t1 - t0, t3 - t2)
          else
            val t2 = System.nanoTime()
            val sp = standalone.windowWithCoverage(ana, forest, req, 0L)
            val t3 = System.nanoTime()
            val t0 = System.nanoTime()
            val lp = laneStore.windowWithCoverage(ana, forest, req, 0L)
            val t1 = System.nanoTime()
            (lp, sp, t1 - t0, t3 - t2)
        laneMs += sampled._3 / 1000000.0
        stdMs += sampled._4 / 1000000.0
        // EXACT compare of BOTH returned pages for THIS timed pair (no tolerance; NO extra pair)
        assertEquals(sampled._1, sampled._2, s"lane and standalone pages are EXACTLY equal at sample $i")
        i += 1
      // assert the sample sizes are EXACTLY n=16 per route
      assertEquals(laneMs.length, n, "lane route collected EXACTLY n=16 samples")
      assertEquals(stdMs.length, n, "standalone route collected EXACTLY n=16 samples")
      // sanitized reporting: REAL median (average of the central pair for an even n) + worst ms
      def median(xs: List[Double]): Double =
        val s = xs.sorted
        if s.length % 2 == 0 then (s(s.length / 2 - 1) + s(s.length / 2)) / 2.0 else s(s.length / 2)
      println(s"[livewindow-diagnostic] samples lane=${laneMs.length} standalone=${stdMs.length}")
      println(s"[livewindow-diagnostic] lane medianMs=${median(laneMs.toList)} worstMs=${laneMs.max}")
      println(s"[livewindow-diagnostic] standalone medianMs=${median(stdMs.toList)} worstMs=${stdMs.max}")
      println(s"[livewindow-diagnostic] dedicated opens (single-lane) = ${laneStore.openCount}")
      // the single-lane route opened EXACTLY ONE dedicated connection (not a vague "1..2")
      assertEquals(laneStore.openCount, 1, "the single-lane route opened exactly ONE dedicated connection")
    finally { laneStore.close(); standalone.close() }
  }