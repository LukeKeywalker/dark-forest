package darkforest.server

import java.util.concurrent.atomic.{AtomicLong, LongAdder}

/**
 * Bounded, non-secret numeric measurements for the M2 progressive path (coordinator
 * assignment: "safe nonsecret numeric measurements ... for E's future ./verify scale").
 *
 * Every field is a counter or a gauge of a NUMBER ONLY: no ids, no payloads, no actor
 * names, no session material. Exposed by the loopback `GET /dark-forest/m2-metrics`
 * route (ServerApp) and readable directly from the JVM test harness.
 *
 * Gauges (`activeConnections`, `activeWindowSubs`, `activeHistorySubs`) are incremented
 * on acquire and decremented on release; a leaked decrement is impossible because every
 * acquire site is paired with a finalizer-scoped release in M2Session/ServerApp.
 */
object M2Metrics:

  // ---- gauges (live counts) ----
  private val activeConnections = new AtomicLong(0L)
  private val activeWindowSubs = new AtomicLong(0L)
  private val activeHistorySubs = new AtomicLong(0L)

  // ---- peak tracker ----
  private val peakQueuedBytes = new AtomicLong(0L)

  // ---- cumulative counters ----
  private val partsEmitted = new AtomicLong(0L)
  private val patchesEmitted = new AtomicLong(0L)
  private val resnapshots = new AtomicLong(0L)
  private val droppedGenerations = new AtomicLong(0L)
  private val discardedLateFrames = new AtomicLong(0L)
  private val resetStaleBase = new AtomicLong(0L)
  private val resetJournalGap = new AtomicLong(0L)
  private val resetAccessRevoked = new AtomicLong(0L)
  private val resetOversize = new AtomicLong(0L)
  private val stalledDisconnects = new AtomicLong(0L)
  private val poolWaitCount = new AtomicLong(0L)
  private val poolWaitMaxNanos = new AtomicLong(0L)
  private val journalWakeups = new AtomicLong(0L)
  private val idleTicks = new AtomicLong(0L)
  private val projectionTicks = new AtomicLong(0L)
  private val ackMismatchCount = new AtomicLong(0L)
  private val supersededDropped = new AtomicLong(0L)
  private val readsTotal = new AtomicLong(0L)
  private val ackBytes = new AtomicLong(0L)
  private val queueBytesTotal = new AtomicLong(0L)

  // ---- M4-J1 read-path counters (server/m4-reads.md §5) ----
  // Server-internal observability ONLY: deliberately NOT part of the fixed 24-key
  // `snapshotJson` (M2ProtocolSpec pins that key set byte-identically and this file's
  // owner grant does not extend to it). Exposed to tests via the private[server]
  // accessors below (deterministic barriers, no endpoint surface).
  private val m4ViewWindowReads = new AtomicLong(0L)
  private val m4RichHistoryPages = new AtomicLong(0L)

  // ---- gauge operations ----

  def connectionStarted(): Unit = activeConnections.incrementAndGet()
  def connectionStopped(): Unit = activeConnections.decrementAndGet()
  def windowSubStarted(): Unit = activeWindowSubs.incrementAndGet()
  def windowSubStopped(): Unit = activeWindowSubs.decrementAndGet()
  def historySubStarted(): Unit = activeHistorySubs.incrementAndGet()
  def historySubStopped(): Unit = activeHistorySubs.decrementAndGet()

  // ---- counter operations ----

  def recordPartBytes(bytes: Long): Unit =
    partsEmitted.incrementAndGet()
    queueBytesTotal.addAndGet(bytes)

  /**
   * Byte accounting for ALL outbound frames: M1 command results/receipts ride the SAME
   * socket bound (the command reserve), so they are counted here too — the queue metrics
   * reflect the REAL outbound volume, M2 parts and M1 fallback traffic alike.
   */
  def recordBytes(bytes: Long): Unit =
    queueBytesTotal.addAndGet(bytes)

  /** Record the CURRENT queued+in-flight payload for one connection (peak tracking). */
  def recordOutstanding(bytes: Long): Unit =
    peakQueuedBytes.updateAndGet(current => math.max(current, bytes))

  def patchEmitted(): Unit = patchesEmitted.incrementAndGet()
  def resnapshot(): Unit = resnapshots.incrementAndGet()
  def droppedGeneration(): Unit = droppedGenerations.incrementAndGet()
  def discardedLateFrame(): Unit = discardedLateFrames.incrementAndGet()

  def resetSent(reason: darkforest.wire.M2ResetReason): Unit = reason match
    case darkforest.wire.M2ResetReason.StaleBase     => resetStaleBase.incrementAndGet()
    case darkforest.wire.M2ResetReason.JournalGap    => resetJournalGap.incrementAndGet()
    case darkforest.wire.M2ResetReason.AccessRevoked => resetAccessRevoked.incrementAndGet()
    case darkforest.wire.M2ResetReason.Oversize      => resetOversize.incrementAndGet()

  def stalledDisconnect(): Unit = stalledDisconnects.incrementAndGet()

  def recordPoolWait(nanos: Long): Unit =
    poolWaitCount.incrementAndGet()
    poolWaitMaxNanos.updateAndGet(current => math.max(current, nanos))

  def journalWakeup(): Unit = journalWakeups.incrementAndGet()
  def idleTick(): Unit = idleTicks.incrementAndGet()
  def projectionTick(): Unit = projectionTicks.incrementAndGet()

  /** An ACK matched no outstanding entry (stale/foreign/strict-FIFO mismatch): ignored. */
  def ackMismatch(): Unit = ackMismatchCount.incrementAndGet()

  /** Queued frames dropped for a superseded/unwatched/purged slot (never sent). */
  def supersededDropped(count: Int): Unit =
    if count > 0 then supersededDropped.addAndGet(count.toLong)
  def readPerformed(): Unit = readsTotal.incrementAndGet()
  def ackBytesRecorded(bytes: Int): Unit = ackBytes.addAndGet(bytes.toLong)

  /** M4-J1: a view-carrying window read (filter membership + run-info enrichment ride it). */
  private[server] def m4ViewWindowRead(): Unit = m4ViewWindowReads.incrementAndGet()

  /** M4-J1: one EMITTED rich history page (negotiated `m2.history.rich = true` slot). */
  private[server] def m4RichHistoryPage(): Unit = m4RichHistoryPages.incrementAndGet()

  /** Test barrier: view-carrying window reads so far (not an endpoint metric). */
  private[server] def m4ViewWindowReadsForTests: Long = m4ViewWindowReads.get()

  /** Test barrier: emitted rich history pages so far (not an endpoint metric). */
  private[server] def m4RichHistoryPagesForTests: Long = m4RichHistoryPages.get()

  /** Test-harness reset (synthetic runs only; production never calls this). */
  def resetAllForTests(): Unit =
    activeConnections.set(0L)
    activeWindowSubs.set(0L)
    activeHistorySubs.set(0L)
    peakQueuedBytes.set(0L)
    partsEmitted.set(0L)
    patchesEmitted.set(0L)
    resnapshots.set(0L)
    droppedGenerations.set(0L)
    discardedLateFrames.set(0L)
    resetStaleBase.set(0L)
    resetJournalGap.set(0L)
    resetAccessRevoked.set(0L)
    resetOversize.set(0L)
    stalledDisconnects.set(0L)
    poolWaitCount.set(0L)
    poolWaitMaxNanos.set(0L)
    journalWakeups.set(0L)
    idleTicks.set(0L)
    projectionTicks.set(0L)
    ackMismatchCount.set(0L)
    supersededDropped.set(0L)
    readsTotal.set(0L)
    ackBytes.set(0L)
    queueBytesTotal.set(0L)
    m4ViewWindowReads.set(0L)
    m4RichHistoryPages.set(0L)

  /** Numeric-only snapshot for the metrics endpoint / harness (no secrets, no ids). */
  /**
   * ujson 4.x deliberately converts `Long` to `Str` (JSON numbers beyond 2^53 lose
   * precision in JS) — the metrics endpoint must be NUMERIC-ONLY, so every counter is
   * rendered through `ujson.Num` (integral doubles render without a fractional part).
   */
  private def num(v: Long): ujson.Num = ujson.Num(v.toDouble)

  def snapshotJson: ujson.Obj = ujson.Obj(
    "activeConnections" -> num(activeConnections.get()),
    "activeWindowSubs" -> num(activeWindowSubs.get()),
    "activeHistorySubs" -> num(activeHistorySubs.get()),
    "peakQueuedBytes" -> num(peakQueuedBytes.get()),
    "partsEmitted" -> num(partsEmitted.get()),
    "patchesEmitted" -> num(patchesEmitted.get()),
    "resnapshots" -> num(resnapshots.get()),
    "droppedGenerations" -> num(droppedGenerations.get()),
    "discardedLateFrames" -> num(discardedLateFrames.get()),
    "resetStaleBase" -> num(resetStaleBase.get()),
    "resetJournalGap" -> num(resetJournalGap.get()),
    "resetAccessRevoked" -> num(resetAccessRevoked.get()),
    "resetOversize" -> num(resetOversize.get()),
    "stalledDisconnects" -> num(stalledDisconnects.get()),
    "poolWaitCount" -> num(poolWaitCount.get()),
    "poolWaitMaxNanos" -> num(poolWaitMaxNanos.get()),
    "journalWakeups" -> num(journalWakeups.get()),
    "idleTicks" -> num(idleTicks.get()),
    "projectionTicks" -> num(projectionTicks.get()),
    "ackMismatch" -> num(ackMismatchCount.get()),
    "supersededDropped" -> num(supersededDropped.get()),
    "readsTotal" -> num(readsTotal.get()),
    "ackBytes" -> num(ackBytes.get()),
    "queueBytesTotal" -> num(queueBytesTotal.get()),
  )