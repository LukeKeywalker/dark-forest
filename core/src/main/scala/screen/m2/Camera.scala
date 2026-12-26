package darkforest.screen.m2

/**
 * Pure camera model for the progressive forest (rewrite plan §4.4;
 * browser/m2-contract.md §4). World coordinates are unbounded CSS-pixel-like
 * units at scale 1; the camera maps world -> screen:
 *
 *   screenX = (worldX + offsetX) * scale
 *   screenY = (worldY + offsetY) * scale
 *
 * All operations are exact float arithmetic with no DOM dependency, so both
 * platforms test the same invariants:
 *  - zoom keeps the world point under the focus (cursor / pinch midpoint)
 *    exactly fixed (pointer-anchored);
 *  - pan is bidirectional and anchored: dragging moves the world by the pixel
 *    delta divided by the current scale;
 *  - content shifting above the viewport (a new root arrives, a fold changes
 *    layout) is compensated so the retained world point under the viewport top
 *    keeps its screen position — the ≤2 CSS px drift budget is a DOM-level
 *    consequence of this exact compensation, tested here for exactness.
 */
final case class Camera(scale: Double, offsetX: Double, offsetY: Double):
  require(scale > 0, s"scale must be positive: $scale")
  require(!scale.isInfinite && !offsetX.isInfinite && !offsetY.isInfinite,
    s"camera must stay finite: $this")

  /** World point currently shown at the given screen point. */
  def worldAt(screenX: Double, screenY: Double): (Double, Double) =
    (screenX / scale - offsetX, screenY / scale - offsetY)

  /** Screen position of a world point. */
  def screenOf(worldX: Double, worldY: Double): (Double, Double) =
    ((worldX + offsetX) * scale, (worldY + offsetY) * scale)

object Camera:
  val MinScale: Double = 0.05
  val MaxScale: Double = 8.0

  def clampScale(scale: Double): Double =
    if scale.isInfinite || scale.isNaN then MinScale
    else math.max(MinScale, math.min(MaxScale, scale))

  def identity: Camera = Camera(1.0, 0.0, 0.0)

  /**
   * Zoom by `factor` around the screen focus point, keeping the world point
   * under the focus exactly fixed. Returns the clamped camera; when the scale
   * is clamped the focus point can no longer stay exact, but the world point
   * under the focus is preserved as well as the clamp allows (the world point
   * is recomputed from the *pre-zoom* camera, so no drift accumulates).
   */
  def zoomAt(camera: Camera, factor: Double, focusScreenX: Double, focusScreenY: Double): Camera =
    require(factor > 0 && !factor.isInfinite && !factor.isNaN, s"bad zoom factor: $factor")
    val target = clampScale(camera.scale * factor)
    val world = camera.worldAt(focusScreenX, focusScreenY)
    // offsetX' so that (world.x + offsetX') * target == focusScreenX
    val newOffsetX = focusScreenX / target - world._1
    val newOffsetY = focusScreenY / target - world._2
    Camera(target, newOffsetX, newOffsetY)

  /**
   * Bidirectional anchored pan: a drag of (dxScreen, dyScreen) pixels moves the
   * world content by the same screen distance (the world offset changes by
   * delta/scale). `contentBounds`, when present, clamps the visible world
   * range so the viewport can never be dragged into empty space beyond the
   * known content; `None` disables clamping (content size unknown yet).
   */
  def panBy(
      camera: Camera,
      dxScreen: Double,
      dyScreen: Double,
      contentBounds: Option[(Double, Double, Double, Double)] = None, // minX,maxX,minY,maxY world
  ): Camera =
    val next = Camera(camera.scale, camera.offsetX + dxScreen / camera.scale,
      camera.offsetY + dyScreen / camera.scale)
    contentBounds match
      case Some((minX, maxX, minY, maxY)) => clampToContent(next, minX, maxX, minY, maxY)
      case None => next

  /** Clamp camera offsets so the viewport stays inside known content bounds. */
  def clampToContent(
      camera: Camera, minX: Double, maxX: Double, minY: Double, maxY: Double,
  ): Camera =
    // Visible world span at this scale depends on the viewport; clamping the
    // *anchor* (world point at screen 0,0) keeps the invariant simple: the
    // anchor must stay within [min - span, max]. Callers pass viewport-sized
    // bounds; with zero-size bounds this reduces to anchoring on the content.
    val anchorX = -camera.offsetX
    val anchorY = -camera.offsetY
    val clampedX = math.max(minX, math.min(maxX, anchorX))
    val clampedY = math.max(minY, math.min(maxY, anchorY))
    Camera(camera.scale, -clampedX, -clampedY)

  /**
   * Compensate for content inserted (or removed) above the viewport top.
   * `deltaWorldY` is the world-space height added above world Y = top (a new
   * root card pushes everything down by deltaWorldY). To keep the world point
   * currently at the viewport top at the SAME screen position, the camera
   * offset must move by -deltaWorldY ... i.e. the same world point stays under
   * the pointer while the new content sits above it.
   *
   * Exactness: `screenOf(worldAfterShift) == screenOf(worldBeforeShift)` for
   * the retained point, so DOM-level drift is 0 for the compensation itself
   * (the ≤2 px budget in the e2e covers browser rounding only).
   */
  def shiftContent(camera: Camera, deltaWorldY: Double): Camera =
    Camera(camera.scale, camera.offsetX, camera.offsetY - deltaWorldY)

  /** The world point at the viewport top-left (the retained anchor). */
  def topAnchor(camera: Camera): (Double, Double) = camera.worldAt(0.0, 0.0)

  /** Linear interpolation used by the RAF loop (reduced motion snaps instead). */
  def lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t

  def lerpCamera(from: Camera, to: Camera, t: Double): Camera =
    val clamped = math.max(0.0, math.min(1.0, t))
    Camera(
      lerp(from.scale, to.scale, clamped),
      lerp(from.offsetX, to.offsetX, clamped),
      lerp(from.offsetY, to.offsetY, clamped),
    )

  /** Converged when within these tolerances (RAF loop stops interpolating). */
  val EpsilonScale: Double = 1e-4
  val EpsilonOffset: Double = 1e-2

  def converged(from: Camera, to: Camera): Boolean =
    math.abs(from.scale - to.scale) <= EpsilonScale &&
      math.abs(from.offsetX - to.offsetX) <= EpsilonOffset &&
      math.abs(from.offsetY - to.offsetY) <= EpsilonOffset