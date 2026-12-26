package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import darkforest.screen.m4.{M4Selection => Pure}
import darkforest.screen.m4.M4Selection.Pin
import darkforest.wire.Counter

/**
 * M4 browser-side pinned multi-selection controller
 * (browser/m4-controls.md §3). Owns:
 *
 *  - the selection STATE (pure [[darkforest.screen.m4.M4Selection]] machine:
 *    primary pin + bounded insertion-ordered extras; at most
 *    [[Pure.MaxPinned]] = 32 pins; the primary is the resolved claim target,
 *    extras are pinned management targets);
 *  - the pin CAPTURE policy: each pin captures (nodeId, canonical
 *    conversationId, the ACTUAL DISPLAYED claim revision) once; surviving
 *    ids keep their captured pin — newer badges or eviction never
 *    reinterpret it;
 *  - the MARQUEE gesture geometry (Shift+drag or marquee mode on the
 *    progressive canvas): the app feeds pointer positions in CSS pixels and,
 *    on release, builds ONE pin per SELECTABLE ROOT from the record the
 *    scene actually drew ([[ProgressiveScene.hitTestRect]] picks ids; the
 *    app maps them through the displayed rows);
 *  - roving keyboard focus index for the accessible band list (arrow
 *    traversal across row bounds, announced).
 *
 * [[pins]] is the EXACT command input for later M4 management commands
 * (primary first, one pin per selected root) — bounded to 32.
 *
 * All server interaction (resolve, history, claim gating) stays in
 * ForestApp: this controller is pure state + geometry, never a socket peer.
 */
final class M4SelectionController(
    /** Fired when the PRIMARY selection changes (id + captured revision):
     *  the app re-resolves/pins/history-resets exactly as a plain select. */
    onPrimaryChange: (String, Option[Counter]) => Unit,
    /** Announcement channel (role=status kinds, browser/m4-controls.md §5). */
    onAnnounce: (String, String) => Unit,
):

  private val state = Var(Pure.empty)

  /** Live selection state for reactive DOM bindings. */
  def signal: Signal[Pure.State] = state.signal
  def now(): Pure.State = state.now()

  /** The pinned set in command order (primary first): EXACTLY what later
   *  M4 commands consume. Bounded to [[Pure.MaxPinned]] (32). Never
   *  reinterpreted: surviving pins keep their captured conversation/rev. */
  def pins: List[Pin] = state.now().pins
  def pinsSignal: Signal[List[Pin]] = state.signal.map(_.pins)

  private def revString(rev: Option[Counter]): Option[String] = rev.map(_.toString)

  /** Plain select (click / Enter): replaces the selection, captures the pin
   *  (canonical conversation + displayed revision), notifies the app
   *  (resolve + history reset). */
  def select(nodeId: String, conversationId: Option[String], observedRev: Option[Counter]): Unit =
    state.set(Pure.select(Pin(nodeId, conversationId, revString(observedRev))))
    onPrimaryChange(nodeId, observedRev)
    announceSelection()

  /** Ctrl/Meta click, Space, or touch multi-select mode: set-semantics with
   *  collapse (original selectCanvases). A collapse to a single row promotes
   *  it to primary — the app re-resolves THAT row. Surviving ids keep their
   *  captured pins; only a genuinely new id captures the supplied values. */
  def toggle(nodeId: String, conversationId: Option[String], observedRev: Option[Counter]): Unit =
    val before = state.now()
    val next = Pure.toggle(before, Pin(nodeId, conversationId, revString(observedRev)))
    state.set(next)
    // A promoted primary (collapse from multi to single) re-targets the app.
    val promoted = next.primary.filter(p => !before.primary.exists(_.nodeId == p.nodeId))
    promoted.foreach { p =>
      val rev = p.observedRev.flatMap(darkforest.wire.Counter.of)
      onPrimaryChange(p.nodeId, rev)
    }
    announceSelection()

  /** Marquee release: `pins` are the per-root captures built by the app from
   *  the ACTUAL displayed records (canonical conversation + displayed
   *  revision, one pin per selectable root). Pure set semantics
   *  (replace / add); surviving pins are never reinterpreted. */
  def marquee(pins: Seq[Pin], add: Boolean): Unit =
    val before = state.now()
    val next = Pure.marquee(before, pins, add)
    state.set(next)
    val promoted = next.primary.filter(p => !before.primary.exists(_.nodeId == p.nodeId))
    promoted.foreach { p =>
      val rev = p.observedRev.flatMap(darkforest.wire.Counter.of)
      onPrimaryChange(p.nodeId, rev)
    }
    val count = next.count
    if count == 0 then onAnnounce("marquee", "Marquee selection is empty.")
    else if count == 1 then
      onAnnounce("marquee", s"Marquee selected ${next.selectedIds.head}.")
    else
      onAnnounce("marquee", s"Marquee selected $count runs (at most ${Pure.MaxPinned} pins).")

  /** Purge on access revocation / teardown: selection state and any live
   *  marquee rectangle are view data bound to the purged projection. */
  def purge(): Unit =
    state.set(Pure.empty)
    marqueeBox.set(None)

  // ------------------------------------------------------------------ marquee geometry

  /** Live marquee rectangle in CSS pixels relative to the canvas
   *  (None = no gesture). The overlay div renders it. */
  private val marqueeBox = Var(Option.empty[(Double, Double, Double, Double)])
  def marqueeBoxSignal: Signal[Option[(Double, Double, Double, Double)]] = marqueeBox.signal

  private var marqueePointerId = -1.0
  private var marqueeStart: (Double, Double) = (0.0, 0.0)
  private var marqueeAdd = false
  private var marqueeActive = false

  def isMarqueeActive: Boolean = marqueeActive

  /** Gesture start (canvas-local CSS px). `add` = ctrl/meta held. */
  def beginMarquee(pointerId: Double, x: Double, y: Double, add: Boolean): Unit =
    marqueePointerId = pointerId
    marqueeStart = (x, y)
    marqueeAdd = add
    marqueeActive = true
    marqueeBox.set(Some((x, y, x, y)))

  /** Gesture move: update the rectangle. */
  def moveMarquee(pointerId: Double, x: Double, y: Double): Boolean =
    if marqueeActive && pointerId == marqueePointerId then
      marqueeBox.set(Some((marqueeStart._1, marqueeStart._2, x, y)))
      true
    else false

  /** Gesture end: returns the rectangle for picking (None = cancelled or
   *  below the click threshold — a tap is a click, never a marquee). */
  def endMarquee(pointerId: Double, x: Double, y: Double): Option[(Double, Double, Double, Double)] =
    if marqueeActive && pointerId == marqueePointerId then
      marqueeActive = false
      marqueePointerId = -1.0
      val dx = x - marqueeStart._1
      val dy = y - marqueeStart._2
      // Below the drag threshold the gesture is a CLICK (same discipline as
      // the camera pan layer): no marquee, no selection change.
      if math.abs(dx) < 4.0 && math.abs(dy) < 4.0 then
        marqueeBox.set(None)
        None
      else
        val rect = Some((marqueeStart._1, marqueeStart._2, x, y))
        marqueeBox.set(None)
        rect
    else None

  /** Whether a pointer down STARTS a marquee: Shift held, or marquee mode
   *  on (the app's toggle button). Mouse pointers only (the original rule:
   *  touch keeps tap-select and pinch-zoom). Touch multi-select rides the
   *  app's multi-select MODE (a tap toggles membership — no drag gesture). */
  def shouldBeginMarquee(pointerType: String, shiftKey: Boolean, marqueeMode: Boolean): Boolean =
    pointerType == "mouse" && (shiftKey || marqueeMode)

  // ------------------------------------------------------------------ roving focus

  private val focusedIndex = Var(-1)
  def focusedIndexSignal: Signal[Int] = focusedIndex.signal

  /** Sync the focus index WITHOUT announcing (the app drives focus from
   *  the rendered row ids; moveFocus/jumpFocus then move from there). */
  def setFocusIndex(index: Int): Unit =
    focusedIndex.set(index)

  /** Restore a persisted selection state (HMR remount): pins only, never
   *  re-resolved here (the app's existing restore path owns the resolve
   *  pins). Over-bound states fall back to empty (the bound is 32). */
  def restore(saved: Pure.State): Unit =
    if saved.pins.length <= Pure.MaxPinned then state.set(saved)
    else state.set(Pure.empty)

  /** Move the roving focus by `delta` rows — the APP owns traversal across
   *  bounds (pan/rebase/refetch); this helper only tracks the index and
   *  announces within [0, count). Returns the new index (-1 = no rows). */
  def moveFocus(delta: Int, count: Int): Int =
    if count <= 0 then
      focusedIndex.set(-1)
      -1
    else
      val base =
        val cur = focusedIndex.now()
        if cur < 0 || cur >= count then 0 else cur
      val next = math.max(0, math.min(count - 1, base + delta))
      focusedIndex.set(next)
      onAnnounce("focus", s"Row ${next + 1} of $count focused.")
      next

  /** Jump the roving focus to an absolute index (Home/End/Page). */
  def jumpFocus(index: Int, count: Int): Int =
    if count <= 0 then
      focusedIndex.set(-1)
      -1
    else
      val next = math.max(0, math.min(count - 1, index))
      focusedIndex.set(next)
      onAnnounce("focus", s"Row ${next + 1} of $count focused.")
      next

  private def announceSelection(): Unit =
    val s = state.now()
    if s.count == 0 then ()
    else if s.isSingle then
      onAnnounce("selection", s"Selected ${s.primary.map(_.nodeId).getOrElse("")}.")
    else
      onAnnounce("selection",
        s"${s.count} runs selected (pinned set bounded to ${Pure.MaxPinned}).")