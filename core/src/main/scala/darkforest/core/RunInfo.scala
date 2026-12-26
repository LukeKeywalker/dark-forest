package darkforest.core

import darkforest.core.ingest.
  {ClockOrder, EventData, EventKind, FieldKey, FieldValue, IngestEvent, NodeRecord}

/**
 * M4-G1 — the bounded PUBLIC node summary row (snapshot parity).
 *
 * Behavior source of truth (read for semantics only, synthetic data): `darkforest/web/
 * snapshot.py` — the per-node projection of the legacy dashboard (`state`, `activity`,
 * `badge`, `used`/`capacity`/`input`/`output`, `run_seconds`, wait clock, workspace) with
 * the `settings.STALE` (60s) / `settings.STALL` (300s) thresholds.
 *
 * Boundaries and guarantees:
 *  - PURE and cross-built (JVM+JS): no clock reads, no I/O, no store access. `nowSeconds`
 *    is an EXPLICIT input ([[RunClockFacts]]); the caller (interpreter) injects its own
 *    monotonic "now" once per projection sweep so every row in a snapshot shares one clock.
 *  - BOUNDED public fields ONLY: the ten fields below are the whole surface. Parent,
 *    conversation, born, profile, assignment, metadata path details, transcripts, source
 *    references and raw producer ids are UNREPRESENTABLE here (they never enter this type).
 *  - Deterministic fallback: a bare/synthetic `NodeRecord` (no field clocks at all — the
 *    M2 `TreeNode` synthetic shape) projects to the closed default row: state `idle`,
 *    empty workspace, no activity, no amounts, no badges. Never throws on empty records.
 *  - Pre-aggregated interval inputs: the per-call wait deadline fold (`wait_clock` in
 *    snapshot.py — completions may arrive before starts on replay) and the canvas run
 *    interval totals (`canvas_run_times`) are computed by the interpreter with indexed,
 *    set-based queries and handed in as [[RunClockFacts]]; this file NEVER walks events.
 *
 * Additive to M1/M2/M3/M4: touches nothing existing. Imports `darkforest.core.ingest`
 * model types (same compilation unit) by name only.
 */
final case class RunInfo(
    workspace: String,
    state: String,
    activity: Option[String],
    badge: String,
    used: Option[Double],
    capacity: Option[Double],
    input: Option[Double],
    output: Option[Double],
    runSeconds: Option[Double],
    waitUntil: Option[Double])

object RunInfo:

  /** Legacy `settings.STALE_SECONDS` default — inactive-active threshold (seconds). */
  val StaleSeconds: Double = 60.0

  /** Legacy `settings.STALL_SECONDS` default — possibly-hung threshold (seconds). */
  val HungSeconds: Double = 300.0

  val BadgeNone: String = ""
  val BadgeStale: String = "stale"
  val BadgeHung: String = "possibly hung"
  val BadgeConfirmedError: String = "confirmed error"

  val StateIdle: String = "idle"
  val StateFailed: String = "failed"
  val StateRunning: String = "running"
  val StateWaiting: String = "waiting"

  /** The activity wire string forced by the failure-marker rule. */
  val ActivityIdle: String = "idle"

  /** The deterministic default workspace when the caller has NO authorized registered
   *  workspace to supply (bare synthetic TreeNodes). Empty string — the closed, non-linkable
   *  fallback. M4-G3: `build` NEVER reads the record's raw workspace metadata; the caller
   *  injects `conversations.workspace_id` for every real row. */
  val DefaultWorkspace: String = ""

  /** Activities that never mark a running node "possibly hung" (snapshot.py set;
   *  `subagent wait` is set by the coordination clock rule, not the RunActivity enum). */
  val NonHungActivities: Set[String] = Set("idle", "waiting", "subagent wait")

  /**
   * The pre-aggregated clock facts for ONE node, computed by the interpreter OUTSIDE this
   * pure fold (indexed/set-based queries — see tools/engine/m4-history.md §4):
   *
   *  - `nowSeconds` — the explicit shared "now" of this projection sweep (never read here);
   *  - `waitUntil` — the wait clock (`wait_clock`): for the node's current turn, the MAX
   *    over wait-timing calls of `max(latest start t + timeout_ms/1000, latest completion t)`;
   *    `None` when the node has no wait timing since the turn start (a completion may
   *    arrive BEFORE its start on replay — the interpreter folds both sides per call);
   *  - `runSecondsTotal` — the canvas run interval total (canvas nodes only: sum of ended
   *    running/waiting intervals plus the open interval up to `nowSeconds`); `None` for
   *    non-canvas nodes and for nodes with no completed intervals.
   */
  final case class RunClockFacts(
      nowSeconds: Double,
      waitUntil: Option[Double],
      runSecondsTotal: Option[Double])

  // ------------------------------------------------------------------ bounded field readers

  private def amountOf(record: NodeRecord, key: FieldKey): Option[Double] =
    record.fields.get(key).flatMap(_.value match
      case FieldValue.Amount(v) => Some(v)
      case _                    => None)

  private def textOf(record: NodeRecord, key: FieldKey): Option[String] =
    record.fields.get(key).flatMap(_.value match
      case FieldValue.Text(v) => Some(v)
      case _                  => None)

  // ------------------------------------------------------------------ pre-aggregated fact folds
  //
  // M4-G2 (tools/engine/m4-history.md §6): PURE folds the interpreters call over a bounded,
  // NODE-SCOPED slice of the producer event log to derive [[RunClockFacts]]. They never scan
  // a forest or an unbounded log: the store fetches the slice with its indexed queries and
  // these folds only reduce it. Semantics mirror `snapshot.py` (`wait_clock`,
  // `canvas_run_times`) exactly.

  /**
   * The wait clock for ONE node (snapshot.py `wait_clock`): over `wait timing` events with
   * `t >= turnFromSeconds` (the node's current turn start — its `_turn` marker clock or
   * birth), group by `call`; each call releases its own deadline `max(start t + timeout_ms/
   * 1000, completion t)` (a completion may arrive BEFORE its start on replay); the clock is
   * the MAX over calls. `None` when the node has no wait timing in the turn (no deadline).
   */
  def waitClock(events: Iterable[IngestEvent], turnFromSeconds: Double): Option[Double] =
    final class CallSlot:
      var startDeadline: Double = 0.0
      var ended: Double = 0.0
    val perCall = scala.collection.mutable.Map.empty[String, CallSlot]
    events.foreach { e =>
      if e.kind == EventKind.WaitTiming then
        e.data match
          case EventData.WaitTiming(call, _, start, timeoutMs) if e.t >= turnFromSeconds =>
            val slot = perCall.getOrElseUpdate(call, new CallSlot)
            if start then
              val deadline = e.t + timeoutMs.getOrElse(0L).toDouble / 1000.0
              if deadline > slot.startDeadline then slot.startDeadline = deadline
            else if e.t > slot.ended then slot.ended = e.t
          case _ => ()
    }
    if perCall.isEmpty then None
    else Some(perCall.valuesIterator.map(s => math.max(s.startDeadline, s.ended)).max)

  /** Hard cap for one node's state-transition slice feeding [[runIntervalTotal]]: a canvas
   *  node whose state history exceeds it fails closed to `None` (never a partial total). */
  val MaxRunIntervalEvents: Int = 5000

  /**
   * The canvas run-interval total for ONE node (snapshot.py `canvas_run_times`): over the
   * node's state-bearing events in `(t, event id)` order, each `running`/`waiting` state
   * opens an interval that the next state change closes at its own `t`; an interval still
   * open at the end runs to `nowSeconds` (floored at 0). `None` when the slice exceeds
   * [[MaxRunIntervalEvents]] (fail closed); `Some(0.0)` when the node has state events but
   * no open/ended running interval.
   */
  def runIntervalTotal(
      events: Iterable[IngestEvent],
      nowSeconds: Double,
  ): Option[Double] =
    val ordered = events.toList.sortBy(e => (e.t, e.id.value))
    if ordered.length > MaxRunIntervalEvents then None
    else
      runIntervalTotalOf(ordered.map(e => e.data match
        case EventData.Fields(f, _) => (e.t, e.id.value, f.state.map(_.wire))
        case _                      => (0.0, "", Option.empty[String])), nowSeconds)

  /**
   * M4-G3: the narrow pre-aggregated variant of [[runIntervalTotal]] — the caller (PG) has
   * already extracted `(source t, event id, state wire string)` triples with a BOUNDED,
   * NARROW set-based SQL query (no payload materialization, no raw strings beyond the closed
   * state vocabulary). An EMPTY state string marks "no state on this event" and is ignored.
   * The caller enforces its own row cap; this fold never sees more than it is given.
   */
  def runIntervalTotalOf(
      transitions: Iterable[(Double, String, Option[String])],
      nowSeconds: Double,
  ): Option[Double] =
    var total = 0.0
    var openStart: Option[Double] = None
    transitions.toList.sortBy((t, id, _) => (t, id)).foreach { (t, _, stateWire) =>
      stateWire.foreach { wire =>
        if wire == "running" || wire == "waiting" then
          if openStart.isEmpty then openStart = Some(t)
        else
          openStart.foreach(s => total += math.max(0.0, t - s))
          openStart = None
      }
    }
    openStart.foreach(s => total += math.max(0.0, nowSeconds - s))
    Some(total)

  // ------------------------------------------------------------------ projection

  /**
   * Project one node record into the bounded public row. Rules mirror snapshot.py exactly:
   *
   *  1. `workspace` — NEVER read from the record (M4-G3): the producer's workspace metadata
   *     is a raw path-ish string and stays UNREPRESENTABLE here. The caller supplies the
   *     actual AUTHORIZED REGISTERED workspace (`conversations.workspace_id` of the owning
   *     conversation) through the trailing `workspace` parameter for EVERY row, including
   *     ingest run children; [[DefaultWorkspace]] applies only when the caller has none;
   *     `state` — the state clock Text, defaulting to `idle`;
   *  2. failure-marker precedence: a `_failed` marker clock whose `(t, clockKey)` is
   *     `>=` the `_turn` marker clock `(t, clockKey)` forces `state = failed` and
   *     `activity = idle` (a missing `_turn` marker always loses; ties go to `_failed`,
   *     matching Python `>=`);
   *  3. the used/input rule: when the `used` and `input` clocks carry the IDENTICAL
   *     `(t, clockKey)` pair, `used` is dropped (the same producer report said both);
   *  4. `last` = max(born, state clock t, contact clock t, `waitUntil` when the node is
   *     active); badge precedence — `confirmed error` for failed; else `stale` when the
   *     node is active and `nowSeconds - last >= StaleSeconds`; else `possibly hung` when
   *     running with a hung-eligible activity and `nowSeconds - progress >= HungSeconds`
   *     (progress defaults to born); else none. STALE WINS over possibly hung (elif).
   *  5. `runSeconds` / `waitUntil` are the pre-aggregated facts, passed through verbatim.
   */
  def build(record: NodeRecord, facts: RunClockFacts, workspace: String = DefaultWorkspace): RunInfo =
    val stateClock = record.fields.get(FieldKey.State)
    val rawState = textOf(record, FieldKey.State).getOrElse(StateIdle)

    // 2. failure-marker precedence (Python: _failed[:2] >= _turn[:2] -> failed + idle).
    val failedMarker = record.fields.get(FieldKey.FailedMarker)
    val turnMarker = record.fields.get(FieldKey.TurnMarker)
    val failedWins = failedMarker.isDefined &&
      turnMarker.fold(true)(turn =>
        // `_failed` wins ties and strict wins; `_turn` strictly beats only the other way.
        !ClockOrder.beats(turn.t, turn.clockKey, failedMarker.get.t, failedMarker.get.clockKey))
    val state = if failedWins then StateFailed else rawState
    val activity: Option[String] =
      if failedWins then Some(ActivityIdle)
      else textOf(record, FieldKey.Activity)

    // 3. used/input same-clock rule (Python: props["used"][:2] == props["input"][:2]).
    val usedClock = record.fields.get(FieldKey.Used)
    val inputClock = record.fields.get(FieldKey.Input)
    val usedSameClock = usedClock.isDefined && inputClock.isDefined &&
      usedClock.get.t == inputClock.get.t && usedClock.get.clockKey == inputClock.get.clockKey
    val used = if usedSameClock then None else amountOf(record, FieldKey.Used)

    // 4. last-contact and the badge ladder.
    val active = state == StateRunning || state == StateWaiting
    val contactT = amountOf(record, FieldKey.Contact).getOrElse(record.born)
    val stateT = stateClock.map(_.t).getOrElse(record.born)
    var last = math.max(math.max(record.born, contactT), stateT)
    if active then facts.waitUntil.foreach(w => last = math.max(last, w))

    val progressT = amountOf(record, FieldKey.Progress).getOrElse(record.born)
    val badge =
      if state == StateFailed then BadgeConfirmedError
      else if active && facts.nowSeconds - last >= StaleSeconds then BadgeStale
      else if state == StateRunning && !activity.exists(NonHungActivities.contains) &&
        facts.nowSeconds - progressT >= HungSeconds then BadgeHung
      else BadgeNone

    RunInfo(
      workspace = workspace,
      state = state,
      activity = activity,
      badge = badge,
      used = used,
      capacity = amountOf(record, FieldKey.Capacity),
      input = amountOf(record, FieldKey.Input),
      output = amountOf(record, FieldKey.Output),
      runSeconds = facts.runSecondsTotal,
      waitUntil = facts.waitUntil)