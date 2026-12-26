package darkforest.postgres

import java.sql.{Connection, SQLException}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * PRIVATE pg-internal helper for the OPT-IN server live-window lanes (m2-A-livewindow-1835, see
 * tools/engine/m2-reads.md §A3.15). This is NOT a general connection pool, NOT the rejected
 * read-lease pool (m2-A-readpool-1051), and NOT a watcher: it is a FIXED per-store set of 1..16
 * lanes dedicated EXCLUSIVELY to [[PgStore.windowWithCoverage]] reads. Nothing here is exposed
 * beyond this package; a JDBC handle NEVER leaves it; there is NO shared queue or waiter and NO
 * new thread. It supplies NO reusable public lease/work interface.
 *
 * ADMISSION (selection only): a short dedicated monitor serializes LANE SELECTION — the terminal
 * check, the same-thread recursive-use check, and the nonblocking claim. The monitor is NEVER held
 * during SQL/driver work or any blocking wait. Starting at a rolling index the selector examines up
 * to `count` lanes and try-locks the FIRST healthy free lane; the body then executes EXACTLY ONCE
 * OUTSIDE the monitor and the claim is released in a finally. Saturation is declared ONLY when no
 * lane could be claimed (no retry, no extra open). A poisoned lane is never reused.
 *
 * LIFECYCLE (per lane): each lane owns AT MOST ONE lazy connection for its lifetime, initialised
 * EXACTLY ONCE — JDBC read-only BEFORE the transaction, then autoCommit=false, then REPEATABLE READ
 * pinned once. A fault (open / configure / body / commit) invalidates the lane and closes the owned
 * connection EXACTLY ONCE (best-effort rollback on the fault path), PRESERVES the original
 * throwable, restores the interrupt flag when the original or a cleanup step is an
 * InterruptedException, attaches secondary cleanup errors as SUPPRESSED (self-suppression guarded),
 * and sticks POISON only when the close is UNCERTAIN. A safely-closed lane may be reopened by a
 * LATER independent operation; a poisoned lane refuses to reopen.
 *
 * SHUTDOWN (terminal): mark terminal UNDER the admission guard BEFORE draining, then drain each
 * lane under its OWN exclusive lock using a SEPARATE synchronization for the idempotent concurrent
 * finalizer. The admission monitor is NEVER held while waiting for a drain or SQL. EVERY lane is
 * drained even if one fails; the FIRST cleanup error is surfaced with the secondary errors
 * suppressed; an uncertain close sticks poison and is NEVER re-closed. Post-shutdown reads are
 * rejected immediately.
 */
private[postgres] object LiveWindowLanes:
  /** Inclusive lane-count budget accepted by [[PgStore.createForServer]]. */
  val MinLanes: Int = 1
  val MaxLanes: Int = 16

/**
 * A fixed set of `count` (1..16) live-window lanes. Selection runs under a short ADMISSION monitor
 * (terminal + recursive-use checks, then a nonblocking claim of the first healthy free lane from a
 * rolling index); the body executes once outside the monitor. `openConn` is the PgStore seam that
 * opens ONE dedicated lane connection (read-only, autoCommit=false REPEATABLE READ,
 * prepareThreshold=0 + server-side statement_timeout).
 */
private[postgres] final class LiveWindowLanes(count: Int, openConn: () => Connection):
  require(count >= LiveWindowLanes.MinLanes && count <= LiveWindowLanes.MaxLanes,
    s"live-window lane count must be in ${LiveWindowLanes.MinLanes}..${LiveWindowLanes.MaxLanes}, got $count")

  private val lanes: Array[LiveWindowLane] =
    Array.tabulate(count)(i => new LiveWindowLane(openConn, i))

  /** Dedicated ADMISSION monitor: serializes lane SELECTION only (never SQL / driver / blocking). */
  private val admission: Object = new Object
  /** Separate monitor for the idempotent TERMINAL finalizer (the drain runs under THIS, never admission). */
  private val finalizer: Object = new Object
  private val startCursor: AtomicInteger = new AtomicInteger(0)
  @volatile private var shutDown: Boolean = false
  private var drained: Boolean = false // guarded by `finalizer`

  /** Run `body` on ONE claimed lane. Selection is nonblocking under the admission monitor; the body
   *  runs exactly once OUTSIDE the monitor; the claim is released in a finally. A poisoned/closed
   *  lane is never selected; a busy lane is skipped (the next healthy free lane is used); saturation
   *  (no claimable lane) rejects visibly WITHOUT retry and WITHOUT an extra open. */
  def use[A](body: Connection => A): A =
    var claimed: LiveWindowLane = null
    // ---- ADMISSION (selection only; short; NO SQL / driver / blocking wait inside) ----
    admission.synchronized {
      if shutDown then
        throw new SQLException("live-window lanes shut down; rejecting without retry", "55000")
      // non-reentrant contract: reject BEFORE opening if THIS thread already holds ANY lane.
      if lanes.exists(_.isHeldByCurrentThread) then
        throw new SQLException("live-window lane reentrant use rejected (no overlap allowed)", "55000")
      val start = (startCursor.getAndIncrement() & 0x7fffffff) % count
      var i = 0
      while i < count && (claimed == null) do
        val lane = lanes((start + i) % count)
        if lane.tryClaimHealthy() then claimed = lane
        i += 1
      if claimed == null then
        // saturation: NO lane could be claimed; reject visibly, NO retry, NO extra open.
        throw new SQLException(
          "live-window lanes saturated (no free healthy lane); rejecting without retry", "55000")
    }
    // ---- BODY executes EXACTLY ONCE OUTSIDE the admission monitor; release the claim in finally ----
    try
      claimed.runOwned(body)
    finally
      claimed.releaseClaim()

  /** TERMINAL shutdown. Under the admission guard a REENTRANT caller (the SAME thread already
   *  holding a lane) is REJECTED -- it must NOT drain its own active read. Otherwise mark terminal
   *  (no new claim can start), then release the guard; the idempotent finalizer drains every lane
   *  under a SEPARATE synchronization. The admission monitor is NEVER held while waiting for a
   *  drain. EVERY lane is drained even if one fails; the FIRST cleanup error is surfaced with the
   *  secondary errors suppressed. */
  def shutdown(): Unit =
    admission.synchronized {
      // a REENTRANT shutdown (the SAME thread already holds a lane) must NOT drain its own active
      // read -- the ReentrantLock would reenter and close the in-use conn; reject BEFORE terminal.
      if lanes.exists(_.isHeldByCurrentThread) then
        throw new SQLException("live-window lanes shutdown rejected: reentrant (caller holds a lane)", "55000")
      shutDown = true
    }
    finalizer.synchronized {
      if !drained then
        drained = true
        lanes.foreach(_.markClosed())
        var firstErr: Throwable = null
        lanes.foreach { lane =>
          lane.drain() match
            case None => ()
            case Some(e) =>
              if firstErr == null then firstErr = e
              else if !(e eq firstErr) then firstErr.addSuppressed(e)
        }
        if firstErr != null then throw firstErr
    }

/**
 * ONE lane: at most one owned lazy connection, a nonblocking exclusive claim, and the
 * fail-closed / sticky-poison / terminal-drain contract documented on [[LiveWindowLanes]].
 */
private[postgres] final class LiveWindowLane(openConn: () => Connection, laneIndex: Int):

  private val lock: ReentrantLock = new ReentrantLock(false) // nonfair
  @volatile private var owned: Connection = null
  @volatile private var closed: Boolean = false
  @volatile private var poisoned: Boolean = false

  /** True iff the CURRENT thread holds this lane's exclusive lock (used for the cross-lane
   *  recursive-use check under the admission monitor). */
  def isHeldByCurrentThread: Boolean = lock.isHeldByCurrentThread

  /** Under the ADMISSION monitor: claim this lane iff it is HEALTHY (not closed / not poisoned) and
   *  FREE (the nonblocking try-lock succeeds). The authoritative closed/poisoned recheck happens
   *  UNDER the lane lock. Returns true if claimed (the caller MUST [[releaseClaim]]). A
   *  poisoned/closed/busy lane is NEVER claimed and NEVER opened. */
  def tryClaimHealthy(): Boolean =
    if poisoned || closed then false // fast volatile filter; authoritative recheck under the lock
    else if lock.tryLock() then
      if closed || poisoned then
        lock.unlock()
        false
      else true
    else false // busy

  /** Release a claim taken by [[tryClaimHealthy]] (called by the consumer's finally). */
  def releaseClaim(): Unit = lock.unlock()

  /** Run `body` on the owned connection. The lane lock is ALREADY held (claimed by admission). The
   *  connection is initialised EXACTLY ONCE first (see [[ensureInitOnce]]); a fault in the body
   *  invalidates + closes once, preserving the original. This method does NOT unlock (the caller's
   *  [[releaseClaim]] does). */
  def runOwned[A](body: Connection => A): A =
    ensureInitOnce()
    try
      body(owned)
    catch
      case original: Throwable =>
        invalidateOwned(original)
        throw original

  /** Lazy init EXACTLY ONCE: JDBC read-only BEFORE the transaction, then autoCommit=false, then
   *  REPEATABLE READ pinned once. A configure fault invalidates + closes the partially-opened
   *  connection once and rethrows the ORIGINAL. */
  private def ensureInitOnce(): Unit =
    if owned == null then
      // recheck the terminal state under the lane exclusive lock (held by the claim) BEFORE a NEW
      // open: a concurrent shutdown may have marked this lane closed AFTER admission.
      if closed || poisoned then
        throw new SQLException("live-window lane closed/poisoned before open; rejecting without opening", "55000")
      val c = openConn()
      owned = c
      try
        c.setReadOnly(true) // JDBC read-only BEFORE the transaction (the lane is read-only by use)
        c.setAutoCommit(false)
        c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
      catch
        case e: Throwable =>
          invalidateOwned(e)
          throw e

  /** Mark closed BEFORE draining (terminal shutdown). Idempotent. */
  def markClosed(): Unit = closed = true

  /** TERMINAL drain: close the owned connection under the exclusive lock, WAITING for any current
   *  work. NO gratuitous idle rollback (the transaction already ended via the body's commit or a
   *  fault's invalidate; PostgreSQL rolls back on close regardless). A failing close marks the lane
   *  POISONED (sticky, uncertain) and is RETURNED (not thrown) so the finalizer surfaces it; the
   *  owned handle is nulled so the lane is NEVER re-closed. */
  def drain(): Option[Throwable] =
    lock.lock()
    try
      val c = owned
      owned = null
      if c == null then None
      else
        var closeErr: Throwable = null
        try
          c.close()
        catch
          case e: Throwable =>
            poisoned = true // uncertain close => sticky; NEVER reopen
            closeErr = e
        // an interrupted terminal drain must not swallow the interrupt: restore the flag.
        if isInterrupted(closeErr) || Thread.currentThread().isInterrupted then
          Thread.currentThread().interrupt()
        Option(closeErr)
    finally
      lock.unlock()

  /** Invalidate + close the owned connection EXACTLY ONCE on a fault. Preserves the original
   *  (restoring the interrupt flag if it is an InterruptedException), restores the flag when a
   *  CLEANUP step (rollback / close) is interrupted, attaches secondary cleanup errors as suppressed
   *  (self-suppression guarded), and sticks POISON only on an UNCERTAIN close. */
  private def invalidateOwned(original: Throwable): Unit =
    val c = owned
    owned = null
    var cleanupInterrupted = false
    if c != null then
      var cleanupErr: Throwable = null
      // fault path: a transaction MAY be open, so a best-effort rollback IS appropriate here
      // (unlike the idle drain path).
      try
        c.rollback()
      catch
        case e: Throwable =>
          cleanupErr = e
      var closeErr: Throwable = null
      try
        c.close()
      catch
        case e: Throwable =>
          closeErr = e
          poisoned = true // uncertain => sticky
      cleanupInterrupted = isInterrupted(cleanupErr) || isInterrupted(closeErr)
      attachSuppressed(original, cleanupErr)
      attachSuppressed(original, closeErr)
    // restore the interrupt flag AFTER cleanup: the original InterruptedException, an interrupted
    // cleanup step (rollback/close), or an already-set flag.
    if isInterrupted(original) || cleanupInterrupted || Thread.currentThread().isInterrupted then
      Thread.currentThread().interrupt()

  private def isInterrupted(t: Throwable): Boolean =
    t != null && t.isInstanceOf[InterruptedException]

  private def attachSuppressed(original: Throwable, secondary: Throwable): Unit =
    if secondary != null && !(secondary eq original) then
      try
        original.addSuppressed(secondary)
      catch
        case _: Throwable => ()