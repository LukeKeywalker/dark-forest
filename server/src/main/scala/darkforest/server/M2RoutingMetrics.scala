package darkforest.server

import java.util.concurrent.atomic.AtomicLong

/**
 * SEPARATE internal counter group for CONSERVATIVE candidate routing (M2 server-side).
 *
 * Deliberately NOT part of `M2Metrics.snapshotJson`: the 24 public m2-metrics keys stay
 * BYTE-IDENTICAL (config.mjs transcribes them verbatim; budgets.mjs gates `ackMismatch == 0`).
 * Routing counters are an internal observability axis for the scale harness (F consumes them via
 * a dedicated loopback route `GET /dark-forest/m2-routing-metrics`). Precedent: M2Runtime's
 * `windowFlightJoinsForTests` is "Deliberately NOT part of snapshotJson" for the same reason.
 *
 * NUMERIC-ONLY: every value is a counter or a sum of monotonic nanoseconds — no ids, no payloads,
 * no actor names, no session material, no head/cursor values.
 *
 * KEY INVARIANTS (F may assert these from the snapshot):
 *  - `routingDecisions == routingSkips + routingRefreshes` (derived, never independently bumped);
 *  - `windowReadsAvoided == routingSkips` (derived): a skip AVOIDS A LOGICAL subscription refresh
 *    — NOT a physical DB call count (reads are coalesced singleflight, so physical DB reads would
 *    undercount the avoided logical work). Physical executions are `windowReads` below.
 *
 * AXIS DEFINITIONS:
 *  - `windowReads` / `windowReadNanos`: ACTUAL `readStore.window` executions (the singleflight
 *    LEADER's physical read, timed monotonic), incremented in M2Session.readWindowThrottled.
 *  - `readWaitCount` / `readWaitNanos`: aggregate read-PERMIT acquisition waits (dbPermits then
 *    readPermits), sum of monotonic nanos + count, in M2Session.withReads.
 *  - `journalProofQueries`: watcher journal-range proof queries (ONCE per ADVANCING head).
 *  - `forcedRefreshes`: projection-tick FORCED refreshes (clock-driven; never skip-routed).
 */
object M2RoutingMetrics:

  private val routingSkips = new AtomicLong(0L)
  private val routingRefreshes = new AtomicLong(0L)
  private val journalProofQueries = new AtomicLong(0L)
  private val windowReads = new AtomicLong(0L)
  private val windowReadNanos = new AtomicLong(0L)
  private val forcedRefreshes = new AtomicLong(0L)
  private val readWaitCount = new AtomicLong(0L)
  private val readWaitNanos = new AtomicLong(0L)

  // ---- routing decision counters (the skip/refresh branch in M2Session.routeOrRefresh) ----

  /** A subscription refresh was SKIPPED (positive proof of an irrelevant interval). */
  def routingSkip(): Unit = routingSkips.incrementAndGet()

  /** A subscription refresh was PERFORMED (no proof, or the interval is not provably irrelevant). */
  def routingRefresh(): Unit = routingRefreshes.incrementAndGet()

  /** The watcher queried the shared bounded journal-range proof (once per advancing head). */
  def journalProofQuery(): Unit = journalProofQueries.incrementAndGet()

  /** A projection-tick FORCED (clock-driven) refresh ran — never skip-routed. */
  def forcedRefresh(): Unit = forcedRefreshes.incrementAndGet()

  // ---- physical read / wait measurement ----

  /** ONE actual `store.window` execution took `nanos` (monotonic). Bumps windowReads + nanos sum. */
  def recordWindowRead(nanos: Long): Unit =
    windowReads.incrementAndGet()
    windowReadNanos.addAndGet(nanos)

  /** Aggregate read-permit acquisition waited `nanos` (monotonic). Bumps count + nanos sum. */
  def recordReadWait(nanos: Long): Unit =
    readWaitCount.incrementAndGet()
    readWaitNanos.addAndGet(nanos)

  /** Test-harness reset (synthetic runs only; production never calls this). */
  def resetAllForTests(): Unit =
    routingSkips.set(0L)
    routingRefreshes.set(0L)
    journalProofQueries.set(0L)
    windowReads.set(0L)
    windowReadNanos.set(0L)
    forcedRefreshes.set(0L)
    readWaitCount.set(0L)
    readWaitNanos.set(0L)

  private def num(v: Long): ujson.Num = ujson.Num(v.toDouble)

  /**
   * Numeric-only snapshot for the routing-metrics endpoint / harness (no secrets, no ids).
   * `routingDecisions` and `windowReadsAvoided` are DERIVED from the measured skip/refresh
   * counters so the two key invariants hold BY CONSTRUCTION (never independently bumped).
   */
  def snapshotJson: ujson.Obj =
    val skips = routingSkips.get()
    val refreshes = routingRefreshes.get()
    ujson.Obj(
      "routingDecisions" -> num(skips + refreshes),
      "routingSkips" -> num(skips),
      "routingRefreshes" -> num(refreshes),
      "windowReadsAvoided" -> num(skips),
      "journalProofQueries" -> num(journalProofQueries.get()),
      "windowReads" -> num(windowReads.get()),
      "forcedRefreshes" -> num(forcedRefreshes.get()),
      "readWaitCount" -> num(readWaitCount.get()),
      "readWaitNanos" -> num(readWaitNanos.get()),
      "windowReadNanos" -> num(windowReadNanos.get()),
    )