package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import com.raquo.laminar.codecs.StringAsIsCodec
import darkforest.screen.m2.Camera
import org.scalajs.dom
import scala.scalajs.js
/** M7-ADAPTIVE-ZOOM (2026-12-26). Zoom slider for the toolbar zoom group:
 *  native range 0..1000 units, piecewise percent 5..800 (mirrors Camera
 *  MinScale/MaxScale), precision band 20..130 in 700 units (0.157 %/u;
 *  100% -> 659). Arrows step from the LAST CAMERA SCALE (never the
 *  rounded slider value): exactly +/-1 percent below 130% (low band
 *  included: 5 -> 6 visibly), +/-1 slider unit at/above it (1 percent
 *  there would round to zero movement);
 *  Home/End stay native (5%/800%). Companion: ForestCameraInput
 *  .zoomToScale (direct centred snap). CSS hook: --m7-fill = thumb
 *  position percent (65.9% at 100%). Markup per m7-drafts/zoom.css. */
object M7Zoom:
  val MinPct: Double = Camera.MinScale * 100.0
  val MaxPct: Double = Camera.MaxScale * 100.0
  val PrecisionLoPct: Double = 20.0
  val PrecisionHiPct: Double = 130.0
  val SliderMax: Int = 1000
  private val BreakLo: Double = 150.0
  private val BreakHi: Double = 850.0
  def clampPercent(pct: Double): Double =
    if pct.isNaN || pct.isInfinite then 100.0 else math.max(MinPct, math.min(MaxPct, pct))
  def positionToPercent(pos: Double): Double =
    val p = if pos.isNaN then 0.0 else math.max(0.0, math.min(SliderMax.toDouble, pos))
    if p <= BreakLo then MinPct + (PrecisionLoPct - MinPct) * (p / BreakLo)
    else if p <= BreakHi then PrecisionLoPct + (PrecisionHiPct - PrecisionLoPct) * ((p - BreakLo) / (BreakHi - BreakLo))
    else PrecisionHiPct + (MaxPct - PrecisionHiPct) * ((p - BreakHi) / (SliderMax - BreakHi))
  def percentToPosition(pct: Double): Double =
    val c = clampPercent(pct)
    if c <= PrecisionLoPct then (c - MinPct) / (PrecisionLoPct - MinPct) * BreakLo
    else if c <= PrecisionHiPct then BreakLo + (c - PrecisionLoPct) / (PrecisionHiPct - PrecisionLoPct) * (BreakHi - BreakLo)
    else BreakHi + (c - PrecisionHiPct) / (MaxPct - PrecisionHiPct) * (SliderMax - BreakHi)
  def positionValue(scale: Double): String = math.round(percentToPosition(scale * 100.0)).toInt.toString
  def fillPercent(scale: Double): String = oneDecimal(percentToPosition(scale * 100.0) / SliderMax.toDouble * 100.0) + "%"
  def formatPercent(scale: Double): String = oneDecimal(clampPercent(scale * 100.0)) + "%"
  private def oneDecimal(x: Double): String =
    val r = math.round(x * 10.0)
    if r % 10 == 0 then (r / 10).toString else s"${r / 10}.${r % 10}"
/** Binding: owns NO camera state; onPercent (5..800) routes to
 *  ForestCameraInput.zoomToScale(pct / 100.0) — direct centred snap.
 *  No pointer tracking: programmatic writes never fire INPUT and the
 *  integer round-trip is exact (no fight, no stuck flag). aria-valuetext
 *  + --m7-fill + thumb follow the live camera on every sync; native
 *  keys untouched except arrows (camera-scale-based step). */
final class M7ZoomSlider(onPercent: Double => Unit):
  private var el: Option[dom.html.Input] = None
  private var lastScale: Double = 1.0
  private def currentPercent(i: dom.html.Input): Double =
    val v = scala.util.Try(i.value.toDouble).getOrElse(Double.NaN)
    if v.isNaN then M7Zoom.clampPercent(lastScale * 100.0) else M7Zoom.positionToPercent(v)
  private val onInputEv: js.Function1[dom.Event, Unit] = { _ => el.foreach(i => onPercent(currentPercent(i))) }
  private val onKeyDownEv: js.Function1[dom.KeyboardEvent, Unit] = { (e: dom.KeyboardEvent) =>
    val delta = if e.key == "ArrowRight" || e.key == "ArrowUp" then 1.0
                else if e.key == "ArrowLeft" || e.key == "ArrowDown" then -1.0 else 0.0
    if delta != 0.0 then el.foreach { i =>
      e.preventDefault() // native 1-unit move suppressed; exact re-step
      // Step from the LAST CAMERA SCALE, never the rounded slider value:
      // in the coarse band 1 percent < 1 unit, so a value-based step
      // would round back to the SAME position and stick.
      val base = M7Zoom.clampPercent(lastScale * 100.0)
      // Below 130% (low + precision bands): exactly +/-1 percent per
      // press (5 -> 6 visibly). At/above 130%: +/-1 slider unit, so the
      // thumb always advances at least one raw unit per press.
      val inBand = base < M7Zoom.PrecisionHiPct
      val nextPct = if inBand then M7Zoom.clampPercent(base + delta)
        else M7Zoom.positionToPercent(math.max(0.0, math.min(M7Zoom.SliderMax.toDouble,
          M7Zoom.percentToPosition(base) + delta)))
      i.value = math.round(M7Zoom.percentToPosition(nextPct)).toInt.toString
      onPercent(nextPct)
    }
  }
  lazy val sliderNode: Div = div(
    cls := "m6-zoom-slider-group",
    label(cls := "m6-zoom-slider-label", htmlAttr("for", StringAsIsCodec) := "zoom-slider", "Zoom"),
    input(
      idAttr := "zoom-slider",
      cls := "control m6-zoom-slider",
      `type` := "range",
      htmlAttr("min", StringAsIsCodec) := "0",
      htmlAttr("max", StringAsIsCodec) := M7Zoom.SliderMax.toString,
      htmlAttr("step", StringAsIsCodec) := "1",
      htmlAttr("data-action", StringAsIsCodec) := "zoom-slider",
      aria.ariaAttr("label", StringAsIsCodec) := "Zoom",
      title := "Zoom: drag or arrow keys; Home/End jump to 5%/800%",
      onMountCallback(ctx => attach(ctx.thisNode.ref)),
      onUnmountCallback(node => detachIf(node.ref)),
    ),
  )
  private def attach(i: dom.html.Input): Unit =
    el = Some(i)
    i.addEventListener("input", onInputEv)
    i.addEventListener("keydown", onKeyDownEv)
    syncFromScale(lastScale)
  private def detachIf(i: dom.html.Input): Unit =
    if el.contains(i) then
      i.removeEventListener("input", onInputEv)
      i.removeEventListener("keydown", onKeyDownEv)
      el = None
  def syncFromScale(scale: Double): Unit = // equality-guarded; no feedback
    lastScale = scale
    el.foreach { i =>
      val text = M7Zoom.formatPercent(scale)
      if i.getAttribute("aria-valuetext") != text then i.setAttribute("aria-valuetext", text)
      val v = M7Zoom.positionValue(scale)
      if i.value != v then i.value = v
      i.style.setProperty("--m7-fill", M7Zoom.fillPercent(scale))
    }
