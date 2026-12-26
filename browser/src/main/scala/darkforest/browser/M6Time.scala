package darkforest.browser

import scala.scalajs.js

/**
 * The ONE documented presentation boundary for timestamps in the M6 inspector
 * (M6 REAL-1, `[M6-REOPEN-REAL-20261225]`).
 *
 * EXPLICIT unit contract (no heuristics, no unit sniffing — every quantity is
 * tagged by its SOURCE and converted to a `js.Date` EXACTLY ONCE, here):
 *
 *  - WIRE instants — `darkforest.wire.M2NodeRecord.born` and
 *    `darkforest.wire.HistoryRow.t` — carry the STORAGE unit, epoch
 *    MILLISECONDS. Evidence: `nodes.birth` / `node_events.source_time` are
 *    millis (`IngestProjection.millisOf` converts once at ingest; PgStore
 *    documents "root birth millis" / "millis" bridge rows); A's
 *    `Reads.WindowNode.birth` and core `HistoryEvent.sourceTime` propagate
 *    millis; `M2SessionState` maps `born = node.birth.toDouble` and the
 *    sessions map `HistoryRow(event.sourceTime.toDouble, ...)` unconverted.
 *  - PRODUCER instants — `darkforest.core.RunInfo.waitUntil` and
 *    data-embedded instants such as `reset_at` — carry the INGEST unit, epoch
 *    SECONDS (producer `t` is seconds — legacy `snapshot.py` `wait_clock`
 *    folds `t + timeout_ms/1000` in seconds; JSON data fields pass through
 *    the ingest projection unconverted).
 *  - DURATIONS — `RunInfo.runSeconds` and friends — are SECONDS (legacy
 *    `canvas_run_times`, `settings.STALE_SECONDS`); no instant conversion
 *    applies, only human formatting.
 *
 * Clock: viewer-local timezone everywhere (day labels state their GMT offset,
 * exactly as the original `history.js` day separator did); one shared clock
 * per render, no ad-hoc `Date.now()` inside formatters. Truthful missing: a
 * non-finite or `<= 0` instant (the born/sentinel shape) or a negative
 * duration is MISSING — callers render "Unavailable"/"—"/"Time unavailable",
 * never epoch 0.
 *
 * Companion server-side contract (B integrates): nothing on the wire path may
 * pre-convert these units. The producer→storage `millisOf` conversion at
 * ingest and the single presentation conversion above are the ONLY time-unit
 * conversions in the pipeline; storage and ordering stay in millis untouched.
 */
private[browser] object M6Time:

  /** ECMAScript Date time-value bound: ±8,640,000,000,000,000 ms (±100,000,000
   *  days, ECMA-262 `TimeClip`). Outside this range a `js.Date` is INVALID —
   *  every getter yields NaN and stringification throws — so out-of-range
   *  values are treated as MISSING here (explicit bound, no heuristics) and
   *  are never formatted or interpolated into a Date. */
  final val MaxValidMillis: Double = 8.64e15

  /** True for a MISSING instant: non-finite, the `<= 0` sentinel shape, or
   *  beyond the ECMAScript Date range (wire unit is already millis). */
  def isMissingInstant(t: Double): Boolean =
    !t.isFinite || t <= 0.0 || math.abs(t) > MaxValidMillis

  /** The ONE wire→instant conversion (storage millis → Date). */
  def wireInstant(millis: Double): Option[js.Date] =
    if isMissingInstant(millis) then None else Some(new js.Date(millis))

  /** The ONE producer→instant conversion (ingest seconds → Date). The range
   *  check runs AFTER scaling: seconds are valid iff their millisecond
   *  instant lies inside the ECMAScript Date range. */
  def producerInstant(seconds: Double): Option[js.Date] =
    if !seconds.isFinite || seconds <= 0.0 then None
    else
      val millis = seconds * 1000.0
      if math.abs(millis) > MaxValidMillis then None else Some(new js.Date(millis))

  private val MonthNames = Array(
    "Jan", "Feb", "Mar", "Apr", "May", "Jun",
    "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

  private def pad2(v: Int): String = if v < 10 then s"0$v" else v.toString
  private def pad3(v: Int): String =
    if v < 10 then s"00$v" else if v < 100 then s"0$v" else v.toString

  private def gmtLabel(d: js.Date): String =
    val offMin = -d.getTimezoneOffset().toInt
    val sign = if offMin < 0 then "-" else "+"
    val abs = math.abs(offMin)
    val h = abs / 60
    val m = abs % 60
    if m == 0 then s"GMT$sign$h" else s"GMT$sign$h:${pad2(m)}"

  /** Local 24-hour clock with milliseconds (the original history clock). */
  def clock(millis: Double): String =
    wireInstant(millis).map { d =>
      s"${pad2(d.getHours().toInt)}:${pad2(d.getMinutes().toInt)}:" +
        s"${pad2(d.getSeconds().toInt)}.${pad3((d.getMilliseconds()).toInt)}"
    }.getOrElse("Time unavailable")

  /** Stable local-calendar-day key for a WIRE instant (grouping headers). */
  def dayKey(millis: Double): String =
    wireInstant(millis).map { d =>
      s"${d.getFullYear().toInt}-${d.getMonth().toInt}-${d.getDate().toInt}"
    }.getOrElse("Date unavailable")

  /** "Dec 4, 2026, GMT+1" (the original day separator, compact). */
  def dayLabel(millis: Double): String =
    wireInstant(millis).map(dayLabelFrom).getOrElse("Date unavailable")

  private def dayLabelFrom(d: js.Date): String =
    s"${MonthNames(d.getMonth().toInt)} ${d.getDate().toInt}," +
      s" ${d.getFullYear().toInt}, ${gmtLabel(d)}"

  /** "Dec 4, 2026" (no time zone — compact timestamps). */
  private def dayShortFrom(d: js.Date): String =
    s"${MonthNames(d.getMonth().toInt)} ${d.getDate().toInt}," +
      s" ${d.getFullYear().toInt}"

  /** "Dec 4, 2026, 1:40:52 PM" (compact local timestamp). */
  private def dayTimeFrom(d: js.Date): String =
    val h = d.getHours().toInt
    val h12 = if h % 12 == 0 then 12 else h % 12
    val ampm = if h < 12 then "AM" else "PM"
    s"${dayShortFrom(d)}, $h12:${pad2(d.getMinutes().toInt)}:" +
      s"${pad2(d.getSeconds().toInt)} $ampm"

  /** Compact local timestamp for a WIRE instant (millis). */
  def dayTimeWire(millis: Double): String =
    wireInstant(millis).map(dayTimeFrom).getOrElse("Unavailable")

  /** Compact local timestamp for a PRODUCER instant (seconds). */
  def dayTimeProducer(seconds: Double): String =
    producerInstant(seconds).map(dayTimeFrom).getOrElse("Unavailable")

  /** Full local timestamp for a WIRE instant (day label + clock). */
  def full(millis: Double): String =
    wireInstant(millis).map(d => s"${dayLabelFrom(d)} ${clockFrom(d)}")
      .getOrElse("Time unavailable")

  private def clockFrom(d: js.Date): String =
    s"${pad2(d.getHours().toInt)}:${pad2(d.getMinutes().toInt)}:" +
      s"${pad2(d.getSeconds().toInt)}.${pad3((d.getMilliseconds()).toInt)}"

  /** SECONDS duration → the ORIGINAL graph vocabulary (history-events.js
   *  `elapsedTime`, mirrored by M6GraphScene.elapsedTime): FLOOR, never
   *  round — "N s" / "N min M s" / "N h M min" (REAL-2 review: the earlier
   *  `math.round` rounding diverged from the original floor). NON-FINITE
   *  stays MISSING ("—") for the caller; M6 callers map missing AND
   *  negative durations to unavailable BEFORE reaching here, so the
   *  `max(0, floor)` clamp is only the original graph's defensive
   *  zero-clamp for raw values that do arrive — it never reports a
   *  negative duration as measured time. */
  def durationHuman(seconds: Double): String =
    if !seconds.isFinite then "—"
    else
      val s = math.max(0.0, math.floor(seconds)).toLong
      if s < 60 then s"$s s"
      else if s < 3600 then s"${s / 60} min ${s % 60} s"
      else s"${s / 3600} h ${(s % 3600) / 60} min"