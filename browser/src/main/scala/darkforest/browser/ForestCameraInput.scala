package darkforest.browser

import darkforest.screen.m2.{Camera, ZoomStage}
import org.scalajs.dom
import scala.scalajs.js
import scala.math.{exp, sqrt}

/**
 * DOM camera input for the progressive forest (rewrite plan §4.4;
 * browser/m2-contract.md §4).
 *
 * Wheel (including trackpad pinch = wheel+ctrlKey), two-pointer pinch,
 * pointer-drag pan and keyboard (`+`/`-`/`0`, arrows) all drive ONE continuous
 * camera through the pure [[Camera]] model:
 *  - zoom is pointer-anchored: the world point under the cursor / pinch
 *    midpoint / viewport centre stays fixed (exact in the pure model; the DOM
 *    drift budget ≤2 CSS px is browser rounding only);
 *  - pan is bidirectional and ordered;
 *  - interpolation runs on requestAnimationFrame; reduced motion
 *    (`prefers-reduced-motion: reduce`) snaps instead;
 *  - stage transitions use the hysteresis thresholds from [[ZoomStage]] and
 *    only SETTLED changes are reported (rapid reversals never notify); every
 *    publish settles to the FIXED POINT of that map (two evaluations), so an
 *    absolute jump (slider Home/End, reset) reports ONE final callback;
 *  - camera requests are coalesced: at most one RAF is pending, and the
 *    target camera is the latest one.
 *
 * The class owns no server state; window subscription changes are the app's
 * decision from [[onStageChange]] / [[onViewportChanged]].
 */
final class ForestCameraInput(
    element: dom.html.Div,
    initial: Camera = Camera.identity,
    onCamera: Camera => Unit,
    onStageChange: ZoomStage => Unit,
    onViewportChanged: () => Unit,
    onPanEnd: (Double, Double) => Unit, // accumulated drag delta in world units
    // Known world content bounds (minX,maxX,minY,maxY) for pan clamping;
    // None disables clamping (content size unknown yet).
    contentBounds: () => Option[(Double, Double, Double, Double)] = () => None,
    // Row pitch for keyboard pan (ArrowUp/Down, PageUp/Down). The M2 row
    // scene uses ForestLayout's constant pitch; the M6 GRAPH scene passes
    // its layout step (card height + gap, mobile-adjusted) so keyboard
    // traversal moves exactly one card per press.
    rowPitch: () => Double = () =>
      darkforest.screen.m2.ForestLayout.RowHeight +
        darkforest.screen.m2.ForestLayout.RowGap,
    // The ACTUAL drawing surface (the progressive canvas): every coordinate
    // computation (zoom anchor, pinch midpoint, local point) uses the canvas
    // rect — never the mount container — so gestures stay aligned with the
    // drawn GL surface even when the region box differs. Falls back to the
    // event element when no surface is mounted (non-WebGL fallback).
    surface: () => Option[dom.html.Element] = () => None,
    initialStage: ZoomStage = ZoomStage.Full,
    keepIndividualNodes: Boolean = false,
):
  import ForestCameraInput.*

  private var target = initial
  private var current = initial
  private var stage = initialStage
  private var rafHandle = -1
  private var reducedMotion = detectReducedMotion()
  /** Stored MediaQueryList so detach() can remove the motion listener (no
   *  stale listener after an HMR remount). `js.Any` keeps the interop safe. */
  private var motionMql: js.Any = _
  /** Optional callback fired on every reduced-motion media change; drives the
   *  rendered `data-motion` probe in ForestApp. Cleared on detach. */
  private var reducedMotionCallback: Option[Boolean => Unit] = None
  private var dragging = false
  private var dragStartX = 0.0
  private var dragStartY = 0.0
  private var dragAccumX = 0.0
  private var dragAccumY = 0.0
  private var pinchActive = false
  private var pinchStartDistance = 0.0
  private var pinchMidX = 0.0
  private var pinchMidY = 0.0
  private val pointers = scala.collection.mutable.Map.empty[Double, (Double, Double)]
  private var lastPointer: Option[(Double, Double)] = None
  private var disposed = false
  /** Threshold-based drag: a pointer down ARMS a potential drag; capture and
   *  panning only start after [[DragThresholdPx]] of movement. Below the
   *  threshold the gesture is a CLICK — pointer capture is never taken, so
   *  row/button clicks are never swallowed by the pan layer. */
  private var dragArmed = false
  private var dragPointerId = -1.0
  /** M4 marquee suppression: while the app is running a marquee gesture
   *  (Shift+drag or marquee mode), pointer-drag PAN is disabled so the drag
   *  draws the selection rectangle instead. Pinch and wheel are untouched;
   *  the flag is set/cleared by the app around the gesture only. */
  private var marqueeSuppressed = false
  /** Middle-button (button 1) drag: IMMEDIATE pan, no drag threshold and no
   *  click semantics — the original dashboard's middle-drag pan parity. */
  private var middleDrag = false

  /** Enable/disable marquee suppression (M4 marquee via picking). */
  def setMarqueeSuppressed(suppressed: Boolean): Unit =
    if !disposed then
      marqueeSuppressed = suppressed
      if suppressed then
        // An in-flight pan never becomes a marquee mid-gesture: disarm the
        // drag completely (no capture, no pan) until the next pointer down.
        dragArmed = false
        dragging = false
        dragPointerId = -1.0

  // ------------------------------------------------------------------ public

  def camera: Camera = current
  def currentStage: ZoomStage = stage

  /** External zoom (buttons/keyboard): anchored at the drawing-surface centre. */
  def zoomBy(factor: Double): Unit =
    val rect = surfaceRect.getOrElse(element.getBoundingClientRect())
    setTarget(Camera.zoomAt(target, factor, rect.width / 2, rect.height / 2))

  /** Absolute zoom for the M7 slider (requestedScale = absolute camera
   *  scale, 0.05..8.0): DIRECT snap — current AND target jump to the
   *  requested scale around the drawing-surface centre (stable viewport
   *  centre, no rubber-band lag during drag). The slider gesture has no
   *  surface point: a stale lastPointer is cleared so it can never anchor
   *  a later stage-change reveal. Settled stage goes through the fixed
   *  point publish path (ONE callback per publish). */
  def zoomToScale(requestedScale: Double): Unit =
    if !disposed then
      val clamped = Camera.clampScale(requestedScale)
      val rect = surfaceRect.getOrElse(element.getBoundingClientRect())
      lastPointer = None
      val factor = clamped / current.scale
      if factor != 1.0 then
        val next = Camera.zoomAt(current, factor, rect.width / 2, rect.height / 2)
        current = next
        target = next
        publishCamera()
      else if target != current then
        target = current // already at scale: drop any pending interpolation

  /** External pan (keyboard arrows): one row per press, ordered. ArrowDown /
   *  PageDown reveal content BELOW: the world top moves down, so offsetY
   *  decreases (panBy's dyScreen is a content-movement distance). The pitch
   *  is injectable (M6 graph step vs the M2 row pitch). */
  def panRows(rows: Int): Unit =
    val dy = rows.toDouble * rowPitch()
    setTarget(Camera.panBy(target, 0.0, -dy, contentBounds()))

  /** Reset to the identity camera (zoom-reset control). */
  def reset(): Unit = setTarget(Camera.identity)

  /**
   * Focus the row at the given world Y (top-aligned) at a scale that settles
   * into the requested stage. Used when clicking an AGGREGATE row: zoom to
   * that member cluster; the settled stage change then drives a fresh
   * compact/full Watch (stage changes replace the window at an advanced
   * generation — contract §5). Hysteresis stays authoritative: the private
   * stage is NOT forced, `publishCamera` re-settles from the new scale.
   */
  def focusRow(worldY: Double, targetStage: ZoomStage): Unit =
    if !disposed then
      val scale = targetStage match
        case ZoomStage.Aggregate => AggregateFocusScale
        case ZoomStage.Compact   => CompactFocusScale
        case ZoomStage.Full      => FullFocusScale
      target = Camera(scale, 0.0, -worldY)
      if reducedMotion then
        current = target
        publishCamera()
      else scheduleFrame()

  /** Reduced-motion state (rendered probe `data-motion`). */
  def isReducedMotion: Boolean = reducedMotion

  /** Register a callback fired whenever the reduced-motion media state
   *  changes (the driver for ForestApp's `data-motion` probe). */
  def onReducedMotionChange(cb: Boolean => Unit): Unit = reducedMotionCallback = Some(cb)

  /** Last pointer position in element-local CSS pixels (stage-change anchor
   *  keeping: the row under the pointer stays the watch anchor). */
  def lastPointerScreen: Option[(Double, Double)] = lastPointer

  /**
   * External camera sync (slot-anchored rebase): snap target AND current to
   * the given camera and publish. No interpolation — when the replacement
   * window arrives the retained anchor must not drift while the camera is
   * rebased onto it.
   */
  def snapTo(camera: Camera): Unit =
    if !disposed then
      target = camera
      current = camera
      publishCamera()

  /**
   * Compensate for content inserted above the viewport (a new root arrives
   * while the reader is scrolled): shift BOTH current and target cameras so
   * the retained anchor keeps its screen position (exact compensation; the
   * ≤2 px e2e budget is DOM rounding only). The new-root indicator counts
   * separately in the app.
   */
  def shiftContent(deltaWorldY: Double): Unit =
    if !disposed && deltaWorldY != 0.0 then
      target = Camera.shiftContent(target, deltaWorldY)
      current = Camera.shiftContent(current, deltaWorldY)
      publishCamera()

  /**
   * Quiet rebase for M6Window anchor compensation (M7-RESTORE-FOLDS): the
   * bridge corrects the camera once per real reflow under a retained anchor
   * (fold toggle / window reflow) and publishes the corrected camera via
   * [[M6Window.lastCamera]]. This aligns current AND target to the
   * (before -> corrected) delta on BOTH offset axes (and scale) with NO
   * callback, NO invalidation and NO WS: in-flight interpolation keeps its
   * direction toward the corrected target (both move by the same delta),
   * and deliberate user zoom/pan made after `before` rides on top of the
   * correction (delta semantics — the correction replaces the base the
   * input assumed). The app (F3) persists the corrected camera itself
   * (camera lockstep) and drives the redraw. The stage field stays
   * authoritative: fold corrections keep scale, and the next publish
   * re-settles if anything ever crossed a band.
   */
  def rebaseCamera(before: Camera, corrected: Camera): Unit =
    if !disposed then
      val dx = corrected.offsetX - before.offsetX
      val dy = corrected.offsetY - before.offsetY
      val ds = corrected.scale - before.scale
      target = Camera(target.scale + ds, target.offsetX + dx, target.offsetY + dy)
      current = Camera(current.scale + ds, current.offsetX + dx, current.offsetY + dy)

  /** Scroll to the top keeping the current zoom (new-root indicator click). */
  def scrollTop(): Unit =
    if !disposed then setTarget(target.copy(offsetY = 0.0))

  /** Reduced-motion state changed (e.g. OS setting): snap the current camera. */
  def refreshReducedMotion(): Unit =
    reducedMotion = detectReducedMotion()

  def dispose(): Unit =
    disposed = true
    if rafHandle != -1 then dom.window.cancelAnimationFrame(rafHandle)
    rafHandle = -1

  // ------------------------------------------------------------------ target/RAF

  private def setTarget(next: Camera): Unit =
    if !disposed then
      target = next
      if reducedMotion then
        // Reduced motion: snap, no interpolation.
        current = target
        publishCamera()
      else scheduleFrame()

  private def scheduleFrame(): Unit =
    if rafHandle == -1 && !disposed then
      val callback: js.Function1[Double, Unit] = _ => tick()
      rafHandle = dom.window.requestAnimationFrame(callback)

  private def tick(): Unit =
    rafHandle = -1
    if disposed then ()
    else if Camera.converged(current, target) then
      current = target
      publishCamera()
    else
      current = Camera.lerpCamera(current, target, InterpolationStep)
      publishCamera()
      scheduleFrame()

  private def publishCamera(): Unit =
    onCamera(current)
    val settled = settledStage(current.scale, stage, keepIndividualNodes)
    if settled != stage then
      stage = settled
      onStageChange(settled)
    onViewportChanged()

  // ------------------------------------------------------------------ DOM events

  /** The ACTUAL canvas rect (CSS px) when a drawing surface exists; the
   *  event element otherwise. Never the mount container. */
  private def surfaceRect: Option[dom.DOMRect] =
    surface().map(_.getBoundingClientRect())

  private def localPoint(event: dom.MouseEvent): (Double, Double) =
    val rect = surfaceRect.getOrElse(element.getBoundingClientRect())
    (event.clientX - rect.left, event.clientY - rect.top)

  private val onWheel: js.Function1[dom.WheelEvent, Unit] = { (e: dom.WheelEvent) =>
    if !disposed then
      e.preventDefault()
      val (fx, fy) = localPoint(e)
      lastPointer = Some((fx, fy))
      if e.ctrlKey then
        // Trackpad pinch (wheel+ctrlKey) and ctrl-wheel: pointer-anchored
        // ZOOM. Factor is continuous and sign-correct. The anchor is the
        // LATEST pointer position (recorded dynamically), so a data arrival
        // mid-zoom can never snap the camera back to a stale point.
        val factor = exp(-e.deltaY * WheelCtrlIntensity)
        setTarget(Camera.zoomAt(target, factor, fx, fy))
      else
        // Plain wheel/trackpad PAN. HORIZONTAL follows native Mac trackpad
        // semantics (C-REAL-1): a POSITIVE deltaX (two fingers right) moves
        // the VIEWPORT right / the graph LEFT; negative reverses. Vertical
        // keeps the legacy "wheel down reveals content below" direction,
        // diagonal gestures pan on both axes, and the content-bounds clamp
        // still applies. Pinch/ctrl-anchor (above) and drag are untouched.
        setTarget(Camera.panBy(target, -e.deltaX, -e.deltaY, contentBounds()))
  }

  private val onPointerDown: js.Function1[dom.PointerEvent, Unit] = { (e: dom.PointerEvent) =>
    if !disposed then
      pointers.update(e.pointerId, (e.clientX, e.clientY))
      // Record the LATEST pointer position immediately (stage-change anchor
      // and zoom anchoring must never use a stale point).
      val (lx, ly) = localPoint(e)
      lastPointer = Some((lx, ly))
      if pointers.size == 1 then
        if e.button == 1 then
          // Middle-button drag: immediate pan (original parity), capture at
          // once; a click is never implied.
          e.preventDefault()
          dragArmed = false
          middleDrag = true
          dragging = true
          dragPointerId = e.pointerId
          dragStartX = e.clientX
          dragStartY = e.clientY
          dragAccumX = 0.0
          dragAccumY = 0.0
          try element.asInstanceOf[js.Dynamic].setPointerCapture(e.pointerId)
          catch case _: Throwable => ()
        else
          // ARM only: no capture, no preventDefault — a click below the drag
          // threshold must reach rows/buttons untouched. Marquee mode (M4)
          // never arms the pan: the app's marquee gesture owns the drag.
          dragArmed = !marqueeSuppressed
          dragging = false
          dragPointerId = e.pointerId
          dragStartX = e.clientX
          dragStartY = e.clientY
          dragAccumX = 0.0
          dragAccumY = 0.0
      else if pointers.size == 2 then
        dragArmed = false
        dragging = false
        pinchActive = true
        val pts = pointers.values.toList
        pinchStartDistance = distance(pts(0), pts(1))
        val rect = surfaceRect.getOrElse(element.getBoundingClientRect())
        pinchMidX = (pts(0)._1 + pts(1)._1) / 2 - rect.left
        pinchMidY = (pts(0)._2 + pts(1)._2) / 2 - rect.top
  }

  private val onPointerMove: js.Function1[dom.PointerEvent, Unit] = { (e: dom.PointerEvent) =>
    if !disposed then
      val (lx, ly) = localPoint(e)
      lastPointer = Some((lx, ly))
      if pointers.contains(e.pointerId) then
        pointers.update(e.pointerId, (e.clientX, e.clientY))
      if pinchActive && pointers.size >= 2 then
        val pts = pointers.values.toList
        val d = distance(pts(0), pts(1))
        if pinchStartDistance > 0 && d > 0 then
          // Pinch midpoint stays anchored; the distance ratio IS the factor.
          setTarget(Camera.zoomAt(target, d / pinchStartDistance, pinchMidX, pinchMidY))
          pinchStartDistance = d
      else if (dragArmed || middleDrag) && pointers.size == 1 && e.pointerId == dragPointerId then
        val totalDx = e.clientX - dragStartX
        val totalDy = e.clientY - dragStartY
        if !dragging && !middleDrag &&
            sqrt(totalDx * totalDx + totalDy * totalDy) >= DragThresholdPx then
          // Threshold crossed: THIS is a drag. Only now take pointer capture
          // (so the pan survives leaving the element) and start panning.
          dragging = true
          try element.asInstanceOf[js.Dynamic].setPointerCapture(e.pointerId)
          catch case _: Throwable => ()
        if dragging then
          val dx = e.clientX - dragStartX
          val dy = e.clientY - dragStartY
          dragStartX = e.clientX
          dragStartY = e.clientY
          dragAccumX += dx
          dragAccumY += dy
          // Drag moves content WITH the pointer (grab semantics): panning down
          // reveals content above. Clamped to known content bounds.
          setTarget(Camera.panBy(target, dx, dy, contentBounds()))
  }

  private val onPointerUp: js.Function1[dom.PointerEvent, Unit] = { (e: dom.PointerEvent) =>
    if !disposed then
      pointers.remove(e.pointerId)
      if e.pointerId == dragPointerId then
        dragArmed = false
        middleDrag = false
        dragPointerId = -1.0
      if pointers.isEmpty then
        if dragging then
          dragging = false
          onPanEnd(dragAccumX / target.scale, dragAccumY / target.scale)
        dragArmed = false
        middleDrag = false
        pinchActive = false
  }

  private val onKeyDown: js.Function1[dom.KeyboardEvent, Unit] = { (e: dom.KeyboardEvent) =>
    if !disposed then
      e.key match
        case "+" | "=" => zoomBy(ZoomStepUp)
        case "-" | "_" => zoomBy(1.0 / ZoomStepUp)
        case "0" => reset()
        case "ArrowDown" => panRows(1)
        case "ArrowUp" => panRows(-1)
        case "PageDown" => panRows(ViewportRows)
        case "PageUp" => panRows(-ViewportRows)
        case _ => ()
  }

  private val onResize: js.Function1[dom.Event, Unit] = _ =>
    if !disposed then onViewportChanged()

  private val onMotionChange: js.Function1[js.Dynamic, Unit] = _ =>
    refreshReducedMotion()
    reducedMotionCallback.foreach(_(reducedMotion))

  // ------------------------------------------------------------------ attach/detach

  def attach(): Unit =
    // Two-arg overload: a div is never passively registered by default, so
    // preventDefault in the wheel handler stays effective and the typed API
    // stays simple.
    element.addEventListener("wheel", onWheel)
    element.addEventListener("pointerdown", onPointerDown)
    element.addEventListener("pointermove", onPointerMove)
    element.addEventListener("pointerup", onPointerUp)
    element.addEventListener("pointercancel", onPointerUp)
    element.addEventListener("keydown", onKeyDown)
    dom.window.addEventListener("resize", onResize)
    val motion = dom.window.matchMedia("(prefers-reduced-motion: reduce)")
    motionMql = motion
    if !js.isUndefined(motion) && motion != null then
      try motion.addEventListener("change", onMotionChange) catch case _: Throwable => ()

  def detach(): Unit =
    element.removeEventListener("wheel", onWheel)
    element.removeEventListener("pointerdown", onPointerDown)
    element.removeEventListener("pointermove", onPointerMove)
    element.removeEventListener("pointerup", onPointerUp)
    element.removeEventListener("pointercancel", onPointerUp)
    element.removeEventListener("keydown", onKeyDown)
    dom.window.removeEventListener("resize", onResize)
    // Remove the reduced-motion listener so an HMR remount never leaves a
    // stale listener behind, and drop the callback (no stale probe updates).
    if motionMql != null && !js.isUndefined(motionMql) then
      val mql = motionMql.asInstanceOf[js.Dynamic]
      try mql.removeEventListener("change", onMotionChange)
      catch case _: Throwable => ()
    motionMql = null
    reducedMotionCallback = None

object ForestCameraInput:
  /** Settle jumps across both thresholds before comparing stages. In the live
   *  forest, Aggregate would replace all descendants with root summaries.
   *  Keep compact records at any distance so zoom never acts like a fold. */
  private[browser] def settledStage(
      scale: Double, previous: ZoomStage, keepIndividualNodes: Boolean
  ): ZoomStage =
    val next = ZoomStage.stageFor(scale, ZoomStage.stageFor(scale, previous))
    if keepIndividualNodes && next == ZoomStage.Aggregate then ZoomStage.Compact
    else next

  /** Per-event zoom intensity (wheel deltaY units -> log-scale factor). */
  private val WheelIntensity = 0.0015
  private val WheelCtrlIntensity = 0.01
  /** Pointer movement (CSS px) that turns an armed pointer-down into a drag;
   *  below it the gesture stays a click (no capture, no swallowed clicks). */
  private val DragThresholdPx = 4.0
  /** Keyboard/button zoom step. */
  private val ZoomStepUp = 1.25
  /** RAF interpolation step (reduced motion snaps instead). */
  private val InterpolationStep = 0.25
  /** Rows moved by PageUp/PageDown (approximate viewport rows). */
  private val ViewportRows = 8
  /** focusRow scales: inside the hysteresis bands of the requested stage. */
  private val AggregateFocusScale = 0.24
  private val CompactFocusScale = 0.6
  private val FullFocusScale = 1.0

  private def distance(a: (Double, Double), b: (Double, Double)): Double =
    val dx = a._1 - b._1
    val dy = a._2 - b._2
    sqrt(dx * dx + dy * dy)

  private def detectReducedMotion(): Boolean =
    try
      val motion = dom.window.matchMedia("(prefers-reduced-motion: reduce)")
      !js.isUndefined(motion) && motion != null && motion.matches.asInstanceOf[Boolean]
    catch case _: Throwable => false