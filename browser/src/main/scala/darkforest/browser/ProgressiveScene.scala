package darkforest.browser

import darkforest.screen.m2.{Camera, ZoomStage}
import darkforest.screen.m4.Palette
import darkforest.screen.m7.AdaptiveDetail
import org.scalajs.dom
import scala.scalajs.js
import scala.scalajs.js.typedarray.Float32Array
import scala.scalajs.js.typedarray.Uint8ClampedArray

/**
 * The progressive WebGL2 renderer (rewrite plan §4.6; browser/m2-contract.md §9).
 *
 * Real instanced drawing — never a static quad:
 *  - cards: one instanced draw call for all visible cards (interleaved
 *    per-instance attributes: world position, size, state, owner, selection,
 *    severity + the ADDITIVE M6 detail block: activity tile, context meter,
 *    dimming, typed FILL/FRAME colors). Lifecycle state and ownership tint
 *    the legacy body, an owner adds a warm border, the selection adds a
 *    focus ring; M6 typed cards paint the ORIGINAL node colors (canvas
 *    green / session blue / agent purple fills with a 3-unit rounded frame
 *    in the per-type accent, a distinct WHITE selection ring and a subtle
 *    owner accent) — see M6GraphScene.ThemeColors;
 *  - lines: ONE colored LINES pass (per-vertex RGBA) covering both the M2
 *    clipped edges and the M6 CURVED connectors (tessellated Bézier
 *    polylines; curves paint the parent's frame color, matching the fold);
 *  - background: the original viewport DOT GRID (style.css
 *    `radial-gradient(var(--theme-line,#35473d) 1px, transparent 1px)
 *    0 0/24px 24px`) reproduced by a screen-space fullscreen pass;
 *  - text: a bounded DYNAMIC text atlas (canvas 2D, transparent, measured
 *    advances, real weight/size/family via --dashboard-font, real platform
 *    emoji (no detection, no placeholder), ASCII
 *    ellipsis, left/center/right alignment) rendered as instanced quads —
 *    multi-line readable typed cards;
 *  - folds: a TRIANGLES pass for the fold-control triangles (per-type
 *    accent baked per vertex);
 *  - picking: CPU-side card rects in CSS pixels, published every drawn frame
 *    as `window.__dfHits` (Playwright hit-test metadata) and queryable via
 *    [[hitTest]]; fold footprints via [[hitTestFold]] / `window.__dfM6Folds`;
 *  - DPR: the drawing buffer is sized to devicePixelRatio;
 *  - context loss: `webglcontextlost` is preventDefault-ed and
 *    `webglcontextrestored` rebuilds programs/buffers from the RETAINED
 *    Scala data (the renderer never depends on GL memory for truth);
 *  - resource counters live in their OWN window namespace (`__dfGlM2`) so
 *    the M1 reload check (exactly 2 buffers + 1 program in `__dfGl`) stays
 *    exact. LIVE identity of this scene: 5 buffers (corner, card, line,
 *    text, fold) + 5 programs (card, line, text, fold, dots) + 1 texture
 *    (atlas); shaders are alloc/free paired.
 *
 * The M2 row path is unchanged in behavior: [[setScene]] passes no curves,
 * no folds and the default [[M6CardDetail]] (variant 0) keeps the original
 * flat card shading and single centered label exactly.
 *
 * M7 ADAPTIVE DETAIL ([M7-ADAPTIVE-ZOOM-20261226]): inside the M6 typed
 * card path and role >= 1 text instances, every band/geometry quantity
 * derives per frame from the ACTUAL onscreen CSS size (vSize * uScale —
 * DPR-independent) via [[M7AdaptiveGL]]'s GLSL mirror of
 * darkforest.screen.m7.AdaptiveDetail.at(w, h): title/meta/status/activity
 * crossfades, the growing header band, the sliding compact state mark
 * (native shapes keyed by the honest aFill.w state code) and the min-6-CSS
 * context meter. Scale ticks never rebuild/rebake (M6Window structureSame
 * no longer keys on camera.scale; the atlas cache keys on the fixed world
 * line sizes). The legacy M2 path and the aggregate overview stay exact.
 *
 * M7 RESTORE-FOLDS: the interpolation engine pushes an interpolated
 * Result every rAF during fold animations — SceneCard/FoldQuad carry
 * `alpha`/`retiring`, M6GraphLayout.Curve carries `alpha`. Every GL pass
 * multiplies its FINAL color alpha (card + frame + selection, text +
 * emoji, curve segments, fold triangles); retiring and fully invisible
 * elements are ALWAYS omitted from hits/marquee/publication (__dfHits /
 * __dfM6Folds) — paint-only fade, exactly like the original retiring
 * graphics losing data-node/tabindex/pointer-events. Uploads are
 * optimized: bufferSubData on stable capacity, the 4 MiB atlas texture
 * re-uploads only on actual bakes, unchanged lines never rebake.
 *
 * Accessible fallback: the Laminar band list renders the same bounded range;
 * when WebGL2 is unavailable the canvas is simply not drawn ([[available]]
 * is false) and the list is the whole representation.
 */
final class ProgressiveScene(canvas: dom.html.Canvas, onRestore: () => Unit = () => (),
                             onContextLost: () => Unit = () => ()):
  import ProgressiveScene.*

  private var gl: js.Dynamic = null
  private var cardProgram: js.Dynamic = null
  private var lineProgram: js.Dynamic = null
  private var textProgram: js.Dynamic = null
  private var foldProgram: js.Dynamic = null
  private var dotsProgram: js.Dynamic = null
  private var cornerBuffer: js.Dynamic = null
  private var cardBuffer: js.Dynamic = null
  private var lineBuffer: js.Dynamic = null
  private var textBuffer: js.Dynamic = null
  private var foldBuffer: js.Dynamic = null
  private var atlasTexture: js.Dynamic = null
  private var contextLost = false
  private var disposed = false
  private var dpr = 1.0
  // Numeric redraw/context diagnostics (REAL counters — no fake signals): D
  // correlates these with screenshots/geometry. `drawAttempts` counts frames
  // the draw pass PROCESSED (valid context); `redrawCount` counts frames that
  // actually RENDERED geometry — attempts > 0 with redraws == 0 means the
  // frame drew empty/broken-program, attempts == 0 means no draw at all.
  private var redrawCount = 0
  private var drawAttempts = 0
  private var contextLossCount = 0
  private var contextRestoreCount = 0
  // Latest drawn frame (camera/viewport/stage): a context restore repaints
  // the retained scene with it INDEPENDENTLY of the app's signature path.
  private var lastFrame: Option[(Camera, Double, Double, ZoomStage)] = None
  // Program build diagnostics (REAL counters): attempts vs failures make
  // "built N, live N-1" discriminating — a failed build is logged loudly
  // at build time AND counted here; the live identity stays in `__dfGlM2`.
  private var programBuilds = 0
  private var programFailures = 0

  // Retained scene data (Scala collections are the truth; GL buffers are a
  // projection of them, rebuilt after context loss).
  private var cards: List[SceneCard] = Nil
  private var edges: List[SceneEdge] = Nil
  // M6 graph retained data: curve segments (x1,y1,x2,y2 world) with their
  // per-curve color, fold-control quads and the text instances.
  // M7 RESTORE-FOLDS: segments carry their curve's fade alpha (triple).
  private var curveSegments: List[((Double, Double, Double, Double), (Float, Float, Float), Float)] = Nil
  private var folds: List[M6GraphScene.FoldQuad] = Nil
  private var textInstances: List[TextInstance] = Nil
  private var retainedBytes = 0
  // ACTIVE palette colors (M4: the six original palettes reach WebGL too).
  // Scala-retained: a context restore repaints with the CURRENT palette
  // without any GL-memory dependency.
  private var palette: Palette.GlColors = Palette.glColors(Palette.Forest)
  // Viewport dot-grid color (the original #viewport radial-gradient dot):
  // supplied by the caller (M6GraphScene.ThemeColors.dot) or derived from
  // the active palette.
  private var dotColor: (Float, Float, Float) =
    deriveDot(Palette.glColors(Palette.Forest))
  // ACTIVE original theme colors (M6 graph mode): canvas clear, dot grid,
  // tank/fuel/stroke — supplied by the caller (M6GraphScene.themeOf) so the
  // graph matches the ORIGINAL #viewport background (#121e19 forest etc.).
  // None keeps the legacy M2 row-path constants exactly.
  private var themeColors: Option[M6GraphScene.ThemeColors] = None
  // GRAPH-mode flag (C14): the original #viewport dot grid belongs to the
  // graph ONLY — the compact LEGACY list window's empty gaps must stay
  // pristine (zero non-background pixels, e2e win-clipped-edge-pixels).
  // Set on EVERY scene push from the theme argument (graph pushes carry the
  // theme; setScene/list pushes and graph->list transitions pass None), so
  // it can never go stale. The dotsProgram object is still created and
  // disposed (5+5+1 inventory untouched) — only the DRAW is gated.
  private var graphMode = false

  private def deriveDot(c: Palette.GlColors): (Float, Float, Float) =
    (c.clear._1 * 0.35f + c.edge._1 * 0.65f,
     c.clear._2 * 0.35f + c.edge._2 * 0.65f,
     c.clear._3 * 0.35f + c.edge._3 * 0.65f)

  // ---- dynamic text atlas (bounded, canvas-2D, retained across context
  // loss: the 2D canvas does not depend on the GL context).
  private val AtlasSize = 1024
  private var atlasCanvas: js.Dynamic = null
  private var atlasCtx: js.Dynamic = null
  private var atlasCache = Map.empty[String, (Double, Double, Double, Double)]
  private var atlasX = 0.0
  private var atlasY = 0.0
  private var atlasRowHeight = 0.0
  private var atlasFontFamily: String = _

  /** Push the active palette (M4). Uniform-only: no buffer rebuild, no
   *  signature churn — the next drawn frame simply uses the new colors.
   *  [[Palette.Forest]] reproduces the ORIGINAL shader constants exactly.
   *  The optional `dot` overrides the derived viewport dot-grid color
   *  (pass [[M6GraphScene.ThemeColors]] `dot` for exact original fidelity). */
  def setPalette(colors: Palette.GlColors, dot: Option[(Float, Float, Float)] = None): Unit =
    if !disposed then
      palette = colors
      dotColor = dot.getOrElse(deriveDot(colors))

  /** Push the active ORIGINAL theme (M6 graph mode): clear background,
   *  dot grid and meter colors follow the original CSS theme. Optional —
   *  the legacy M2 path keeps the GlColors constants when unset. */
  def setTheme(theme: M6GraphScene.ThemeColors): Unit =
    if !disposed then
      themeColors = Some(theme)
      dotColor = theme.dot

  // ------------------------------------------------------------------ availability

  def available: Boolean = init() != null && !contextLost
  def isRetainedEmpty: Boolean = cards.isEmpty && folds.isEmpty && curveSegments.isEmpty
  def retainedByteEstimate: Int = retainedBytes

  /** Cheap numeric diagnostics (REAL counters — INSTANCE state): processed
   *  draw frames, frames that rendered geometry, and context events. Lives
   *  in the CLASS (it reads instance counters); single-number window fields
   *  kept OUT of the `__dfGlM2` identity probe. */
  private def publishRedrawDiagnostics(): Unit =
    try
      val win = js.Dynamic.global.window
      win.__dfGlM2DrawAttempts = drawAttempts.toDouble
      win.__dfGlM2Redraws = redrawCount.toDouble
      win.__dfGlM2ContextLosses = contextLossCount.toDouble
      win.__dfGlM2ContextRestores = contextRestoreCount.toDouble
      win.__dfGlM2ProgramBuilds = programBuilds.toDouble
      win.__dfGlM2ProgramFailures = programFailures.toDouble
    catch case _: Throwable => ()

  private def init(): js.Dynamic =
    if gl == null && !contextLost then
      val context = canvas.getContext("webgl2")
      if js.isUndefined(context) || context == null then return null
      gl = context
      rebuild()
    gl

  /** (Re)build every GL resource from retained data. Also the context-restore path. */
  private def rebuild(): Unit =
    cardProgram = buildProgram(cardVertexSource, cardFragmentSource)
    lineProgram = buildProgram(lineVertexSource, lineFragmentSource)
    textProgram = buildProgram(textVertexSource, textFragmentSource)
    foldProgram = buildProgram(foldVertexSource, foldFragmentSource)
    dotsProgram = buildProgram(dotsVertexSource, dotsFragmentSource)
    // Real build accounting: buildProgram logs every compile/link failure
    // loudly; these counters make "built 5, live 4" observable in-page.
    programBuilds += 5
    programFailures += List(cardProgram, lineProgram, textProgram, foldProgram, dotsProgram)
      .count(_ == null)
    publishRedrawDiagnostics()
    cornerBuffer = gl.createBuffer()
    bumpAlloc("buffers")
    cardBuffer = gl.createBuffer()
    bumpAlloc("buffers")
    lineBuffer = gl.createBuffer()
    bumpAlloc("buffers")
    textBuffer = gl.createBuffer()
    bumpAlloc("buffers")
    foldBuffer = gl.createBuffer()
    bumpAlloc("buffers")
    // Fresh GL buffers: recorded capacities reset so the first upload of
    // each buffer takes the bufferData path; the atlas texture (if any)
    // must be re-uploaded in full.
    cardBufferBytes = 0
    lineBufferBytes = 0
    foldBufferBytes = 0
    textBufferBytes = 0
    atlasDirty = true
    uploadCorners()
    uploadScene()

  private def uploadCorners(): Unit =
    val corners = Float32Array(js.Array(-0.5f, -0.5f, 0.5f, -0.5f, -0.5f, 0.5f, 0.5f, 0.5f))
    gl.bindBuffer(gl.ARRAY_BUFFER, cornerBuffer)
    gl.bufferData(gl.ARRAY_BUFFER, corners, gl.STATIC_DRAW)

  /** Upload retained card/line/fold/text data into the instance buffers. */
  // M7 RESTORE-FOLDS upload optimization: the interpolation engine pushes
  // an interpolated Result EVERY rAF during a fold animation — instance
  // buffers use bufferSubData when the retained capacity matches (no
  // per-frame realloc) and bufferData otherwise; recorded capacities
  // reset in rebuild() (fresh GL buffers). The 4 MiB atlas TEXTURE
  // re-uploads ONLY when a new cell was actually baked (atlasDirty) —
  // unchanged lines never rebake and never re-upload the texture.
  private var cardBufferBytes = 0
  private var lineBufferBytes = 0
  private var foldBufferBytes = 0
  private var textBufferBytes = 0
  private var atlasDirty = true
  // M7 RESTORE-FOLDS: the ACTUAL uploaded line-vertex count (edges + the
  // NON-faded curve segments) — the draw pass must match the upload
  // exactly (fully faded segments are skipped there).
  private var lineVertexCountRetained = 0

  private def uploadDynamic(data: Float32Array, recorded: Int): Int =
    if data.length == 0 then recorded
    else if recorded == data.length * 4 then
      gl.bufferSubData(gl.ARRAY_BUFFER, 0, data)
      recorded
    else
      gl.bufferData(gl.ARRAY_BUFFER, data, gl.STREAM_DRAW)
      data.length * 4

  private def uploadScene(): Unit =
    if gl == null || contextLost then return
    uploadCards()
    uploadLines()
    uploadFolds()
    uploadText()

  private def uploadCards(): Unit =
    val cardData = new Float32Array(cards.length * CardStride)
    var i = 0
    for (card <- cards)
      val o = i * CardStride
      val d = card.detail
      cardData(o) = card.worldX.toFloat
      cardData(o + 1) = card.worldY.toFloat
      cardData(o + 2) = card.width.toFloat
      cardData(o + 3) = card.height.toFloat
      cardData(o + 4) = card.stateCode
      cardData(o + 5) = card.ownerFlag
      cardData(o + 6) = card.selectedFlag
      cardData(o + 7) = card.severityNorm
      cardData(o + 8) = d.activity
      cardData(o + 9) = d.variant
      cardData(o + 10) = d.meter
      cardData(o + 11) = d.meterPresent
      cardData(o + 12) = d.dimmed
      cardData(o + 13) = d.headerHeight
      cardData(o + 14) = d.tileHeight
      cardData(o + 15) = d.tileWidth
      cardData(o + 16) = d.fill._1
      cardData(o + 17) = d.fill._2
      cardData(o + 18) = d.fill._3
      // M7: the previously unused aFill.w slot carries the HONEST state
      // symbol code derived from M6GraphScene.statusLabelOf (negative =
      // aggregate; 0 = legacy/none). Legacy cards keep the default 0.0f —
      // buffer bytes unchanged there.
      cardData(o + 19) = d.symbolCode
      cardData(o + 20) = d.frame._1
      cardData(o + 21) = d.frame._2
      cardData(o + 22) = d.frame._3
      cardData(o + 23) = CardRadius.toFloat
      // M7 RESTORE-FOLDS: continuous fade (interpolation engine) —
      // multiplies the FINAL painted alpha (card + frame + selection);
      // 1.0f default keeps the accepted baseline byte-identical. Indices
      // 25..27 stay zero (stride padding).
      cardData(o + 24) = card.alpha
      i += 1
    gl.bindBuffer(gl.ARRAY_BUFFER, cardBuffer)
    cardBufferBytes = uploadDynamic(cardData, cardBufferBytes)

  private def uploadLines(): Unit =
    // Line buffer: straight edges (2 vertices each, palette edge color with
    // the clipped alpha) followed by curve polyline segments (2 vertices
    // each, the parent's frame color) — ONE colored LINES draw covers both.
    // M7 RESTORE-FOLDS: fully faded-out curve segments are skipped (the
    // interpolation engine drives Curve.alpha to 0 on retire; 1.0 default
    // keeps the accepted baseline byte-identical).
    val segs = curveSegments.filterNot(_._3 <= 0.0f)
    val total = edges.length + segs.length
    val lineData = new Float32Array(total * 2 * 6)
    val (er, eg, eb) = palette.edge
    var j = 0
    for (edge <- edges)
      val alpha = (0.55f + (0.22f - 0.55f) * edge.clipped)
      var v = 0
      for ((x, y) <- List((edge.worldX1, edge.worldY1), (edge.worldX2, edge.worldY2)))
        val o = (j * 2 + v) * 6
        lineData(o) = x.toFloat
        lineData(o + 1) = y.toFloat
        lineData(o + 2) = er
        lineData(o + 3) = eg
        lineData(o + 4) = eb
        lineData(o + 5) = alpha
        v += 1
      j += 1
    for (((x1, y1, x2, y2), color, alpha) <- segs)
      var v = 0
      for ((x, y) <- List((x1, y1), (x2, y2)))
        val o = (j * 2 + v) * 6
        lineData(o) = x.toFloat
        lineData(o + 1) = y.toFloat
        lineData(o + 2) = color._1
        lineData(o + 3) = color._2
        lineData(o + 4) = color._3
        lineData(o + 5) = 0.9f * alpha
        v += 1
      j += 1
    gl.bindBuffer(gl.ARRAY_BUFFER, lineBuffer)
    lineBufferBytes = uploadDynamic(lineData, lineBufferBytes)
    lineVertexCountRetained = total * 2

  private def uploadFolds(): Unit =
    if folds.nonEmpty then
      val foldData = new Float32Array(folds.length * 3 * 6)
      var f = 0
      for (fold <- folds)
        val verts = List(
          (fold.x, fold.y),
          (fold.x + fold.w, fold.y + fold.h / 2),
          (fold.x, fold.y + fold.h))
        var v = 0
        for ((vx, vy) <- verts)
          val o = (f * 3 + v) * 6
          foldData(o) = vx.toFloat
          foldData(o + 1) = vy.toFloat
          foldData(o + 2) = fold.color._1
          foldData(o + 3) = fold.color._2
          foldData(o + 4) = fold.color._3
          // M7 RESTORE-FOLDS: per-fold continuous fade (1.0 default =
          // accepted baseline byte-identical).
          foldData(o + 5) = fold.alpha
          v += 1
        f += 1
      gl.bindBuffer(gl.ARRAY_BUFFER, foldBuffer)
      foldBufferBytes = uploadDynamic(foldData, foldBufferBytes)
    else if foldBuffer != null then
      gl.bindBuffer(gl.ARRAY_BUFFER, foldBuffer)
      gl.bufferData(gl.ARRAY_BUFFER, 4, gl.STREAM_DRAW)
      foldBufferBytes = 4

  // ------------------------------------------------------------------ text atlas

  /** The lines a card contributes to the text pass: M6 detail lines, or the
   *  legacy single centered label (original ink color, 14px). */
  private def desiredLines(card: SceneCard): List[M6TextLine] =
    if card.detail.lines.nonEmpty then card.detail.lines
    else if card.label.nonEmpty then
      List(M6TextLine(text = card.label, x = 12.0, y = card.height / 2.0,
        size = 14.0, weight = 400, color = palette.glyphInk))
    else Nil

  private def ensureAtlas(): Unit =
    if atlasCanvas == null then
      val c = js.Dynamic.global.document.createElement("canvas").asInstanceOf[js.Dynamic]
      c.width = AtlasSize
      c.height = AtlasSize
      atlasCanvas = c
      atlasCtx = c.getContext("2d")
      if js.isUndefined(atlasCtx) || atlasCtx == null then
        js.Dynamic.global.console.error("progressive scene: text atlas 2D context unavailable")
        atlasCtx = null

  private def fontFamily(): String =
    if atlasFontFamily == null then
      atlasFontFamily =
        try
          val cs = js.Dynamic.global.window
            .getComputedStyle(js.Dynamic.global.document.documentElement)
          val f = cs.getPropertyValue("--dashboard-font").asInstanceOf[String]
          if f != null && f.trim.nonEmpty then f.trim else "system-ui, sans-serif"
        catch case _: Throwable => "system-ui, sans-serif"
    atlasFontFamily

  private def fontString(weight: Int, bakePx: Int, emoji: Boolean): String =
    val base = fontFamily()
    if emoji then
      s"$weight ${bakePx}px \"Apple Color Emoji\", \"Segoe UI Emoji\", " +
      s"\"Noto Color Emoji\", $base"
    else s"$weight ${bakePx}px $base"

  /** Real-emoji availability detection was REMOVED (C6): width-based
   *  detection false-negatived and every emoji became a placeholder disc.
   *  The ORIGINAL dashboard paints platform emoji through the same font
   *  stack the atlas now uses — no detection, no fallback substitution. */

  private def cssColor(c: (Float, Float, Float)): String =
    f"rgb(${(c._1 * 255).toInt},${(c._2 * 255).toInt},${(c._3 * 255).toInt})"

  /** ~1x bake (original glyph world sizes are 11-40): the 2x bake overflowed
   *  the bounded 1024² atlas at moderate zoom and blanked/half-blanked
   *  cards. Padding 6px; cell height 1.5x. */
  private def bakePxFor(size: Double): Int =
    math.max(16, math.min(72, math.ceil(size).toInt))

  /** One atlas entry: measure, truncate to the bounded width (BEFORE the
   *  cache lookup — the key is the FINAL text, so maxWidth/emoji state never
   *  need to be part of it), paint into the free atlas cell and return the
   *  instance TOGETHER WITH the final baked text (post-trim, for the K
   *  render-observation contract). `None` = the atlas is full (caller
   *  resets and retries once).
   *  Emoji are ALWAYS painted as real platform glyphs through the emoji font
   *  stack — no width-based detection, no placeholder substitution (C6). */
  private def atlasEntryFor(card: SceneCard, line: M6TextLine): Option[(TextInstance, String)] =
    if atlasCtx == null then None
    else
      val emoji = line.emoji
      val bakePx = bakePxFor(line.size)
      val font = fontString(line.weight, bakePx, emoji)
      atlasCtx.font = font
      // Bounded binary-search ellipsis truncation against the line's world
      // width budget (ASCII ellipsis: the atlas family may lack "…").
      var text = line.text
      if line.maxWidth > 0 then
        val limit = line.maxWidth * bakePx / line.size
        if atlasCtx.measureText(text).width.asInstanceOf[Double] > limit then
          var lo = 1
          var hi = text.length - 1
          var best = 0
          while lo <= hi do
            val mid = (lo + hi) / 2
            val candidate = text.take(mid) + "..."
            atlasCtx.font = font
            if atlasCtx.measureText(candidate).width.asInstanceOf[Double] <= limit then
              best = mid
              lo = mid + 1
            else hi = mid - 1
          if best > 0 then
            // Surrogate-safe (C-REAL-3): never cut a UTF-16 surrogate pair
            // in half — walk the prefix end back off a high surrogate.
            var end = best
            while end > 0 && Character.isHighSurrogate(text.charAt(end - 1)) do end -= 1
            // Trim trailing whitespace so the ellipsis never floats after
            // a space ("change ..." -> "change...") — the original's
            // clipped labels carry no dangling space (C12).
            text = text.take(end).replaceAll("\\s+$", "") + "..."
            atlasCtx.font = font
      val measured = atlasCtx.measureText(text).width.asInstanceOf[Double]
      // Glyph identity in the cache key (C11): the SAME emoji string bakes
      // differently per theme (native color / gruvbox quantization / mono
      // ink tint), so the key carries the filtered theme identity and the
      // mono ink color (its contrast against the tile fill).
      val glyphMode =
        if !emoji then ""
        else themeColors match
          case Some(t) if t.glyphPalette.isDefined =>
            // BOTH gruv themes quantize — the bare "|gruv" marker aliased
            // GruvLight against GruvDark (identical head color 282828).
            // Head+last palette colors disambiguate them (C12).
            val pal = t.glyphPalette.get
            "|gruv|" + cssColor(pal.head) + cssColor(pal.last)
          case Some(t) if t.monoGlyph => "|mono|" + cssColor(t.text)
          case _ => "|native"
      val key = s"$bakePx|${line.weight}|$font|${cssColor(line.color)}|$emoji|$glyphMode|$text"
      atlasCache.get(key) match
        case Some((u0, v0, u1, v1)) =>
          // Cache hit: recompute the world quad from the retained card
          // position and the CACHED uv (no stale ink: resetAtlas clears the
          // cache together with the canvas in the same step).
          val worldW = (u1 - u0) * AtlasSize.toDouble * (line.size / bakePx.toDouble)
          Some((worldQuadFor(card, line, u0, v0, u1, v1, worldW, line.size * 1.5), text))
        case None =>
          val cellW = measured + 6.0
          val cellH = bakePx * 1.5
          if atlasX + cellW > AtlasSize.toDouble then
            atlasY += atlasRowHeight
            atlasX = 0.0
            atlasRowHeight = 0.0
          if atlasX + cellW > AtlasSize.toDouble || atlasY + cellH > AtlasSize.toDouble then
            return None // atlas full: the caller resets and retries once
          val u0 = atlasX / AtlasSize.toDouble
          val v0 = atlasY / AtlasSize.toDouble
          val u1 = (atlasX + cellW) / AtlasSize.toDouble
          val v1 = (atlasY + cellH) / AtlasSize.toDouble
          atlasCtx.font = font
          atlasCtx.fillStyle = cssColor(line.color)
          atlasCtx.textBaseline = "alphabetic"
          atlasCtx.fillText(text, atlasX + 3.0, atlasY + bakePx * 1.02)
          if emoji then applyGlyphFilter(atlasX, atlasY, cellW, cellH)
          atlasCache = atlasCache + (key -> (u0, v0, u1, v1))
          atlasDirty = true
          atlasX += cellW
          atlasRowHeight = math.max(atlasRowHeight, cellH)
          Some((worldQuadFor(card, line, u0, v0, u1, v1,
            measured * (line.size / bakePx.toDouble), line.size * 1.5), text))

  private def worldQuadFor(card: SceneCard, line: M6TextLine,
                           u0: Double, v0: Double, u1: Double, v1: Double,
                           worldW: Double, worldH: Double): TextInstance =
    val ox =
      if line.alignRightOf > 0 then card.worldX + line.alignRightOf - worldW
      else if line.alignCenterOf > 0 then card.worldX + line.alignCenterOf - worldW / 2
      else card.worldX + line.x
    val oy = card.worldY + line.y - worldH / 2
    // M7: the instance also carries the card's world origin/size and the
    // line's role/align/rel data so the text VERTEX stage can re-derive
    // the adaptive placement per frame from uScale (no rebuild, no rebake).
    TextInstance(ox, oy, worldW, worldH, u0, v0, u1, v1,
      card.worldX, card.worldY, card.width, card.height,
      line.role, line.alignMode, line.relX, line.relY,
      // M7 RESTORE-FOLDS: every line of a card fades with the card.
      card.alpha.toDouble)

  /** themedGlyph (preferences.js) pixel pass — non-forest themes NEVER show
   *  color emoji. Gruv themes: quantize every opaque glyph pixel to the
   *  nearest of the 13 gruvbox palette colors. Mono themes (paper/ink/crt):
   *  tint the glyph with the theme --text ink, keeping the emoji's own
   *  shading as continuous alpha (alpha *= 0.12 + 0.88 * luminance) — the
   *  original's single-ink facial features/shading. Forest: untouched
   *  native color. ctx.filter is never engaged, so normal text needs no
   *  reset. The cell rect is padded by the 3px/6px bake margins, so the
   *  read-back never touches a neighbouring cell. */
  private def applyGlyphFilter(x: Double, y: Double,
                               cellW: Double, cellH: Double): Unit =
    themeColors.filter(t => t.monoGlyph || t.glyphPalette.isDefined).foreach { t =>
      val w = cellW.ceil.toInt
      val h = cellH.ceil.toInt
      val img = atlasCtx.getImageData(x, y, w.toDouble, h.toDouble)
      val px = img.data.asInstanceOf[Uint8ClampedArray]
      val ink = t.text
      val inkR = (ink._1 * 255.0).round.toInt
      val inkG = (ink._2 * 255.0).round.toInt
      val inkB = (ink._3 * 255.0).round.toInt
      var i = 0
      while i < w * h * 4 do
        val a = px(i + 3)
        if a > 0 then
          val r = px(i)
          val g = px(i + 1)
          val b = px(i + 2)
          t.glyphPalette match
            case Some(palette) =>
              var best = Double.MaxValue
              var cr = 0
              var cg = 0
              var cb = 0
              palette.foreach { case (pr, pg, pb) =>
                val pr8 = (pr * 255.0).round.toInt
                val pg8 = (pg * 255.0).round.toInt
                val pb8 = (pb * 255.0).round.toInt
                val d = (r - pr8) * (r - pr8) + (g - pg8) * (g - pg8) +
                  (b - pb8) * (b - pb8)
                if d < best then
                  best = d
                  cr = pr8
                  cg = pg8
                  cb = pb8
              }
              px.update(i, cr)
              px.update(i + 1, cg)
              px.update(i + 2, cb)
            case None =>
              val light = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
              px.update(i + 3, (a * (0.12 + 0.88 * light)).round.toInt)
              px.update(i, inkR)
              px.update(i + 1, inkG)
              px.update(i + 2, inkB)
        i += 4
      atlasCtx.putImageData(img, x, y)
    }

  private def resetAtlas(): Unit =
    ensureAtlas()
    if atlasCtx != null then
      atlasCtx.clearRect(0, 0, AtlasSize.toDouble, AtlasSize.toDouble)
    atlasCache = Map.empty
    atlasDirty = true
    atlasX = 0.0
    atlasY = 0.0
    atlasRowHeight = 0.0

  private def buildTextInstances(): List[TextInstance] =
    ensureAtlas()
    if atlasCtx == null then Nil
    else
      // Priority (C6): activity icons FIRST, then headers/body in card
      // order — a stable sort keeps card order inside each priority band.
      // When the bounded 1024² atlas overflows, the LOWEST-priority body
      // lines drop first; icons and headers survive. ONE reset+retry, never
      // a mid-pass reset that could serve stale UVs (resetAtlas clears the
      // cache together with the ink).
      val pairs = cards.flatMap { card =>
        desiredLines(card).map(line =>
          (if line.emoji then 0 else 1, card, line))
      }.sortBy(_._1)
      var dropped = 0
      // K render-observation: the ACTUAL baked/drawn text per card (post
      // trim, post atlas-drop) — published on window.__dfHits. Mutable
      // per-card buffers: O(lines) per pass, never an immutable-Map copy
      // chain (no N² on scene pushes).
      val drawnBuf =
        scala.collection.mutable.Map.empty[String,
          scala.collection.mutable.ListBuffer[String]]
      def attempt(): List[TextInstance] =
        val out = scala.collection.mutable.ListBuffer.empty[TextInstance]
        drawnBuf.clear()
        for ((_, card, line) <- pairs) do
          atlasEntryFor(card, line) match
            case Some((t, txt)) =>
              out += t
              drawnBuf.getOrElseUpdate(card.id,
                scala.collection.mutable.ListBuffer.empty[String]) += txt
            case None => dropped += 1
        out.toList
      val first = attempt()
      val finalInstances =
        if dropped > 0 then
          resetAtlas()
          dropped = 0
          attempt()
        else first
      lastDrawnLines = drawnBuf.iterator.map { case (k, v) => k -> v.toList }.toMap
      finalInstances

  private def uploadText(): Unit =
    textInstances = buildTextInstances()
    val textData = new Float32Array(textInstances.length * 20)
    var i = 0
    for (t <- textInstances)
      textData(i * 20) = t.ox.toFloat
      textData(i * 20 + 1) = t.oy.toFloat
      textData(i * 20 + 2) = t.w.toFloat
      textData(i * 20 + 3) = t.h.toFloat
      textData(i * 20 + 4) = t.u0.toFloat
      textData(i * 20 + 5) = t.v0.toFloat
      textData(i * 20 + 6) = t.u1.toFloat
      textData(i * 20 + 7) = t.v1.toFloat
      // M7 extra instance data: card world origin/size, role/align, rel.
      textData(i * 20 + 8) = t.cardX.toFloat
      textData(i * 20 + 9) = t.cardY.toFloat
      textData(i * 20 + 10) = t.cardW.toFloat
      textData(i * 20 + 11) = t.cardH.toFloat
      textData(i * 20 + 12) = t.role.toFloat
      textData(i * 20 + 13) = t.alignMode.toFloat
      textData(i * 20 + 14) = t.relX.toFloat
      textData(i * 20 + 15) = t.relY.toFloat
      // M7 RESTORE-FOLDS: per-instance card fade (interpolation engine);
      // 1.0 default keeps the accepted baseline byte-identical. Indices
      // 17..19 stay zero (stride padding).
      textData(i * 20 + 16) = t.alpha.toFloat
      i += 1
    gl.bindBuffer(gl.ARRAY_BUFFER, textBuffer)
    textBufferBytes = uploadDynamic(textData, textBufferBytes)
    if atlasTexture == null then
      atlasTexture = gl.createTexture()
      bumpAlloc("textures")
      atlasDirty = true
    gl.bindTexture(gl.TEXTURE_2D, atlasTexture)
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR)
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR)
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE)
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE)
    // The 4 MiB atlas texture re-uploads ONLY when a new cell was actually
    // baked (atlasDirty) — per-rAF interpolation never re-uploads
    // unchanged ink (no per-frame atlas rebake/texture).
    if atlasDirty && atlasCanvas != null then
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, atlasCanvas)
      atlasDirty = false

  // ------------------------------------------------------------------ public API

  /**
   * Replace the retained scene. `selection` marks the selected card.
   * Graph cards ALWAYS retain their single-composition label lines at
   * every stage — `withLabels` is inert for graph detail (legacy M2 row
   * cards fall back to their `label` field). Returns the retained byte
   * estimate (for the 32 MiB budget accounting).
   *
   * M2 row path: no curves, no folds, default (legacy) card detail.
   */
  def setScene(newCards: List[SceneCard], newEdges: List[SceneEdge],
               selection: Option[String], withLabels: Boolean): Int =
    setGraphScene(newCards, newEdges, Nil, Nil, selection, withLabels)

  /**
   * M6 graph replacement: rich cards ([[M6CardDetail]]), CURVED connectors
   * (tessellated into polyline segments riding the colored line buffer;
   * `curveColors` aligns with `curves`, falling back to the palette edge
   * color) and FOLD controls. Same retention/dirty-discipline as
   * [[setScene]] — the atlas and instance buffers upload ONLY here, never
   * on camera ticks. The returned byte estimate covers cards + text + curve
   * segments + folds for the 32 MiB budget.
   */
  def setGraphScene(newCards: List[SceneCard], newEdges: List[SceneEdge],
                    curves: List[M6GraphLayout.Curve],
                    newFolds: List[M6GraphScene.FoldQuad],
                    selection: Option[String], withLabels: Boolean,
                    curveColors: List[(Float, Float, Float)] = Nil,
                    theme: Option[M6GraphScene.ThemeColors] = None): Int =
    if disposed then retainedBytes
    else
      // Graph pushes carry the ORIGINAL theme (H passes it); the list path
      // (setScene -> setGraphScene with theme = None) must CLEAR a retained
      // graph theme and restore the derived dot color — otherwise the M6
      // theme would leak into the legacy compact list path (C7).
      val themeChanged = theme.exists(t => !themeColors.contains(t))
      graphMode = theme.isDefined
      theme match
        case Some(t) => setTheme(t)
        case None =>
          themeColors = None
          dotColor = deriveDot(palette)
      // A REAL theme switch (structural equality on ThemeColors) drops the
      // old theme's baked ink and cache entries: otherwise every switch
      // leaves stale cells in the bounded 1024² atlas until overflow (C12).
      // Same theme -> no churn; legacy None path -> unchanged.
      if themeChanged && atlasCtx != null then resetAtlas()
      cards = newCards.map { card =>
        if selection.contains(card.id) then card.copy(selectedFlag = 1.0f)
        else card
      }
      edges = newEdges
      curveSegments = curves.zipWithIndex.map { case (c, i) =>
        val color =
          if i < curveColors.length then curveColors(i) else palette.edge
        (M6GraphLayout.curveSegments(c), color, c.alpha.toFloat)
      }.flatMap { case (segs, color, alpha) => segs.map(s => (s, color, alpha)) }
      folds = newFolds
      if init() != null then uploadScene()
      // TRUE retained budget (bytes), counted AFTER upload so textInstances
      // reflects the CURRENT build (not the previous scene): instance
      // buffers at their real sizes (cards 28 floats, line vertices 6
      // floats, folds 6 floats, text 20 floats), the curve segment count at
      // 48 B/segment (2 vertices), and the 4 MiB atlas TEXTURE whenever
      // text is retained — not just the per-item state counters.
      val lineVertices = edges.length * 2 + curveSegments.length * 2
      retainedBytes =
        cards.length * CardStride * 4 +
          lineVertices * 6 * 4 +
          folds.length * 3 * 6 * 4 +
          textInstances.length * 20 * 4 +
          (if textInstances.nonEmpty then AtlasSize * AtlasSize * 4 else 0) +
          cards.foldLeft(0)((acc, c) =>
            acc + 64 + c.id.length +
              // Honest accounting: graph lines are ALWAYS baked now (single
              // composition), so count them regardless of the legacy
              // withLabels flag; legacy cards keep their label fallback.
              (if c.detail.lines.nonEmpty then c.detail.lines.foldLeft(0)((a, l) => a + l.text.length)
               else c.label.length))
      retainedBytes

  def resize(width: Double, height: Double): Unit =
    dpr = js.Dynamic.global.devicePixelRatio.asInstanceOf[Double]
    if dpr <= 0 then dpr = 1.0
    if init() != null && width > 0 && height > 0 then
      val w = (width * dpr).toInt
      val h = (height * dpr).toInt
      // Setting canvas.width/height RESETS the drawing buffer: only resize
      // when the size ACTUALLY CHANGED. A per-frame reset is churn — it
      // clears the buffer every frame for nothing (the frame redraws it
      // anyway) and can fight the compositor between reset and repaint.
      if canvas.width != w then canvas.width = w
      if canvas.height != h then canvas.height = h

  /** Draw one frame at the given camera. Publishes hit metadata. */
  def draw(camera: Camera, viewportWidth: Double, viewportHeight: Double, stage: ZoomStage): Unit =
    // Capture the latest frame: a context restore repaints the retained scene
    // with it INDEPENDENTLY of the app's dirty-signature/scheduling path.
    lastFrame = Some((camera, viewportWidth, viewportHeight, stage))
    // M7 NEW TREE: hitTestPlanner bounds (visible-pixel intersection).
    lastViewportW = viewportWidth
    lastViewportH = viewportHeight
    if contextLost then () // the lost context is a no-op surface; skip cleanly
    else if init() == null then ()
    else
      // Publish EVERY processed frame so `__dfGlM2DrawAttempts` stays fresh
      // even on degenerate (early-return) frames — that freshness IS the
      // discriminator between "no draw at all" and "drew empty/broken".
      drawAttempts += 1
      publishRedrawDiagnostics()
      val width = canvas.width.asInstanceOf[Double]
      val height = canvas.height.asInstanceOf[Double]
      gl.viewport(0, 0, width.toInt, height.toInt)
      // Clear color comes from the ACTIVE palette (M4); the forest palette
      // keeps the original (0.04, 0.07, 0.05) constants exactly.
      val (clr, clg, clb) = themeColors match
        case Some(t) => (t.canvasBg._1, t.canvasBg._2, t.canvasBg._3)
        case None => (palette.clear._1, palette.clear._2, palette.clear._3)
      gl.clearColor(clr, clg, clb, 1.0f)
      gl.clear(gl.COLOR_BUFFER_BIT)
      // Lines, glyph ink and dimmed cards use alpha: blending is on for the
      // whole frame.
      gl.enable(gl.BLEND)
      gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA)
      val scale = camera.scale.toFloat
      val offsetX = camera.offsetX.toFloat
      val offsetY = camera.offsetY.toFloat
      val vpW = viewportWidth.toFloat
      val vpH = viewportHeight.toFloat
      // M7 RESTORE-FOLDS: the retained count matches the uploaded buffer
      // exactly (fully faded curve segments are skipped in uploadLines).
      val lineVertexCount = lineVertexCountRetained

      // ---- background dot grid (original #viewport radial-gradient dots,
      //      screen-space 24px grid, 1px radius). GRAPH ONLY (C14): the
      //      compact legacy list window leaves its gaps pristine.
      if dotsProgram != null && graphMode then
        gl.useProgram(dotsProgram)
        gl.uniform1f(gl.getUniformLocation(dotsProgram, "uViewportW"), vpW)
        gl.uniform1f(gl.getUniformLocation(dotsProgram, "uViewportH"), vpH)
        gl.uniform3f(gl.getUniformLocation(dotsProgram, "uDotColor"),
          dotColor._1, dotColor._2, dotColor._3)
        gl.bindBuffer(gl.ARRAY_BUFFER, cornerBuffer)
        gl.enableVertexAttribArray(DotsAttrCorner)
        gl.vertexAttribPointer(DotsAttrCorner, 2, gl.FLOAT, false, 0, 0)
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4)
        gl.disableVertexAttribArray(DotsAttrCorner)

      if cards.isEmpty && edges.isEmpty && curveSegments.isEmpty then
        publishHits(Nil)
        publishFoldHits(Nil)
        lastPlannerRect = None // M7 NEW TREE: cleared/unavailable
        publishPlanner()
        return
      if cardProgram == null || lineProgram == null then
        // A shader/program failure is VISIBLE (console at build time) and the
        // frame never draws through a broken program; the accessible band
        // list remains the real representation.
        publishHits(Nil)
        publishFoldHits(Nil)
        lastPlannerRect = None // M7 NEW TREE: nothing drawn
        publishPlanner()
        return

      // ---- lines: M2 clipped edges + M6 curved connectors, ONE colored
      //      LINES draw over the shared line buffer. The camera uniforms
      //      (world→screen) MUST be set here too — without them the line
      //      pass drew at clip-space garbage (no curves visible, C6).
      if lineVertexCount > 0 then
        gl.useProgram(lineProgram)
        setCameraUniforms(lineProgram, scale, offsetX, offsetY, vpW, vpH)
        gl.lineWidth(2.0f) // best-effort (platform may clamp to 1)
        gl.bindBuffer(gl.ARRAY_BUFFER, lineBuffer)
        gl.enableVertexAttribArray(LineAttrWorld)
        gl.vertexAttribPointer(LineAttrWorld, 2, gl.FLOAT, false, 24, 0)
        gl.enableVertexAttribArray(LineAttrColor)
        gl.vertexAttribPointer(LineAttrColor, 4, gl.FLOAT, false, 24, 8)
        // Two parallel passes straddling the centreline: -0.5px then +0.5px
        // perpendicular (world y = screen y for these near-horizontal
        // connectors) -> a smooth ~2 CSS px parent-colored line on platforms
        // that clamp lineWidth to 1. Same buffer, same vertex count: the
        // true byte accounting is unchanged.
        val safeScale = math.max(scale, 1e-6f)
        val halfPx = 0.5f / safeScale
        val offLoc = gl.getUniformLocation(lineProgram, "uLineOffset")
        gl.uniform2f(offLoc, 0.0f, -halfPx)
        gl.drawArrays(gl.LINES, 0, lineVertexCount)
        gl.uniform2f(offLoc, 0.0f, halfPx)
        gl.drawArrays(gl.LINES, 0, lineVertexCount)
        gl.disableVertexAttribArray(LineAttrWorld)
        gl.disableVertexAttribArray(LineAttrColor)

      // ---- cards (instanced)
      if cards.nonEmpty then
        gl.useProgram(cardProgram)
        setCardUniforms(cardProgram, scale, offsetX, offsetY, vpW, vpH)
        gl.bindBuffer(gl.ARRAY_BUFFER, cornerBuffer)
        gl.enableVertexAttribArray(CardAttrCorner)
        gl.vertexAttribPointer(CardAttrCorner, 2, gl.FLOAT, false, 0, 0)
        gl.bindBuffer(gl.ARRAY_BUFFER, cardBuffer)
        val stride = CardStride * 4
        gl.enableVertexAttribArray(CardAttrWorld)
        gl.vertexAttribPointer(CardAttrWorld, 2, gl.FLOAT, false, stride, 0)
        gl.vertexAttribDivisor(CardAttrWorld, 1)
        gl.enableVertexAttribArray(CardAttrSize)
        gl.vertexAttribPointer(CardAttrSize, 2, gl.FLOAT, false, stride, 8)
        gl.vertexAttribDivisor(CardAttrSize, 1)
        gl.enableVertexAttribArray(CardAttrFlags)
        gl.vertexAttribPointer(CardAttrFlags, 4, gl.FLOAT, false, stride, 16)
        gl.vertexAttribDivisor(CardAttrFlags, 1)
        gl.enableVertexAttribArray(CardAttrDetail)
        gl.vertexAttribPointer(CardAttrDetail, 4, gl.FLOAT, false, stride, 32)
        gl.vertexAttribDivisor(CardAttrDetail, 1)
        gl.enableVertexAttribArray(CardAttrRegion)
        gl.vertexAttribPointer(CardAttrRegion, 4, gl.FLOAT, false, stride, 48)
        gl.vertexAttribDivisor(CardAttrRegion, 1)
        gl.enableVertexAttribArray(CardAttrFill)
        gl.vertexAttribPointer(CardAttrFill, 4, gl.FLOAT, false, stride, 64)
        gl.vertexAttribDivisor(CardAttrFill, 1)
        gl.enableVertexAttribArray(CardAttrFrame)
        gl.vertexAttribPointer(CardAttrFrame, 4, gl.FLOAT, false, stride, 80)
        gl.vertexAttribDivisor(CardAttrFrame, 1)
        // M7 RESTORE-FOLDS: continuous card fade (index 24, offset 96).
        gl.enableVertexAttribArray(CardAttrAlpha)
        gl.vertexAttribPointer(CardAttrAlpha, 1, gl.FLOAT, false, stride, 96)
        gl.vertexAttribDivisor(CardAttrAlpha, 1)
        gl.drawArraysInstanced(gl.TRIANGLE_STRIP, 0, 4, cards.length)
        gl.disableVertexAttribArray(CardAttrWorld)
        gl.disableVertexAttribArray(CardAttrSize)
        gl.disableVertexAttribArray(CardAttrFlags)
        gl.disableVertexAttribArray(CardAttrDetail)
        gl.disableVertexAttribArray(CardAttrRegion)
        gl.disableVertexAttribArray(CardAttrFill)
        gl.disableVertexAttribArray(CardAttrFrame)
        gl.disableVertexAttribArray(CardAttrAlpha)
        gl.vertexAttribDivisor(CardAttrWorld, 0)
        gl.vertexAttribDivisor(CardAttrSize, 0)
        gl.vertexAttribDivisor(CardAttrFlags, 0)
        gl.vertexAttribDivisor(CardAttrDetail, 0)
        gl.vertexAttribDivisor(CardAttrRegion, 0)
        gl.vertexAttribDivisor(CardAttrFill, 0)
        gl.vertexAttribDivisor(CardAttrFrame, 0)
        gl.vertexAttribDivisor(CardAttrAlpha, 0)

      // ---- M6 fold-control triangles (own program/buffer)
      if folds.nonEmpty && foldProgram != null && foldBuffer != null then
        gl.useProgram(foldProgram)
        setCameraUniforms(foldProgram, scale, offsetX, offsetY, vpW, vpH)
        gl.bindBuffer(gl.ARRAY_BUFFER, foldBuffer)
        gl.enableVertexAttribArray(FoldAttrWorld)
        gl.vertexAttribPointer(FoldAttrWorld, 2, gl.FLOAT, false, 24, 0)
        gl.enableVertexAttribArray(FoldAttrColor)
        gl.vertexAttribPointer(FoldAttrColor, 4, gl.FLOAT, false, 24, 8)
        gl.drawArrays(gl.TRIANGLES, 0, folds.length * 3)
        gl.disableVertexAttribArray(FoldAttrWorld)
        gl.disableVertexAttribArray(FoldAttrColor)

      // ---- text (instanced atlas quads; multi-line typed cards)
      if textProgram != null && atlasTexture != null && textInstances.nonEmpty then
        gl.useProgram(textProgram)
        setCameraUniforms(textProgram, scale, offsetX, offsetY, vpW, vpH)
        gl.activeTexture(gl.TEXTURE0)
        gl.bindTexture(gl.TEXTURE_2D, atlasTexture)
        gl.uniform1i(gl.getUniformLocation(textProgram, "uAtlas"), 0)
        gl.bindBuffer(gl.ARRAY_BUFFER, cornerBuffer)
        gl.enableVertexAttribArray(TextAttrCorner)
        gl.vertexAttribPointer(TextAttrCorner, 2, gl.FLOAT, false, 0, 0)
        gl.bindBuffer(gl.ARRAY_BUFFER, textBuffer)
        gl.enableVertexAttribArray(TextAttrOrigin)
        gl.vertexAttribPointer(TextAttrOrigin, 2, gl.FLOAT, false, 80, 0)
        gl.vertexAttribDivisor(TextAttrOrigin, 1)
        gl.enableVertexAttribArray(TextAttrSize)
        gl.vertexAttribPointer(TextAttrSize, 2, gl.FLOAT, false, 80, 8)
        gl.vertexAttribDivisor(TextAttrSize, 1)
        gl.enableVertexAttribArray(TextAttrUv)
        gl.vertexAttribPointer(TextAttrUv, 4, gl.FLOAT, false, 80, 16)
        gl.vertexAttribDivisor(TextAttrUv, 1)
        // M7 extra instance data: card geometry + role/align + rel (role
        // and actual card dimensions/offsets; bounded atlas, no per-frame
        // rebuild or rebaking).
        gl.enableVertexAttribArray(TextAttrCard)
        gl.vertexAttribPointer(TextAttrCard, 4, gl.FLOAT, false, 80, 32)
        gl.vertexAttribDivisor(TextAttrCard, 1)
        gl.enableVertexAttribArray(TextAttrRoleAlign)
        gl.vertexAttribPointer(TextAttrRoleAlign, 2, gl.FLOAT, false, 80, 48)
        gl.vertexAttribDivisor(TextAttrRoleAlign, 1)
        gl.enableVertexAttribArray(TextAttrRel)
        gl.vertexAttribPointer(TextAttrRel, 2, gl.FLOAT, false, 80, 56)
        gl.vertexAttribDivisor(TextAttrRel, 1)
        // M7 RESTORE-FOLDS: per-instance card fade (index 16, offset 64).
        gl.enableVertexAttribArray(TextAttrAlpha)
        gl.vertexAttribPointer(TextAttrAlpha, 1, gl.FLOAT, false, 80, 64)
        gl.vertexAttribDivisor(TextAttrAlpha, 1)
        gl.drawArraysInstanced(gl.TRIANGLE_STRIP, 0, 4, textInstances.length)
        gl.disableVertexAttribArray(TextAttrOrigin)
        gl.disableVertexAttribArray(TextAttrSize)
        gl.disableVertexAttribArray(TextAttrUv)
        gl.disableVertexAttribArray(TextAttrCard)
        gl.disableVertexAttribArray(TextAttrRoleAlign)
        gl.disableVertexAttribArray(TextAttrRel)
        gl.disableVertexAttribArray(TextAttrAlpha)
        gl.vertexAttribDivisor(TextAttrOrigin, 0)
        gl.vertexAttribDivisor(TextAttrSize, 0)
        gl.vertexAttribDivisor(TextAttrUv, 0)
        gl.vertexAttribDivisor(TextAttrCard, 0)
        gl.vertexAttribDivisor(TextAttrRoleAlign, 0)
        gl.vertexAttribDivisor(TextAttrRel, 0)
        gl.vertexAttribDivisor(TextAttrAlpha, 0)

      redrawCount += 1
      publishRedrawDiagnostics()
      publishHits(hitRects(camera, viewportWidth, viewportHeight))
      publishFoldHits(foldHitRects(camera, viewportWidth, viewportHeight))
      // M7 NEW TREE WEBGL: planner rect — the UNCLIPPED CSS rect when it
      // positively intersects the viewport; None when wholly outside /
      // unavailable / faded out. __dfPlanner (diagnostics only): [x,y,w,h]
      // full CSS rect, else "null".
      lastPlannerRect = plannerRectOf(camera, viewportWidth, viewportHeight)
      publishPlanner()

  // ------------------------------------------------------------------ picking

  /** CSS-pixel hit test against the last drawn frame (picking metadata). */
  def hitTest(cssX: Double, cssY: Double): Option[String] =
    lastHits.find { h =>
      cssX >= h.x && cssX <= h.x + h.w && cssY >= h.y && cssY <= h.y + h.h
    }.map(_.id)

  /** M6 fold-control hit test (CSS px against the last drawn frame): the
   *  enlarged touch footprint around each fold triangle. */
  def hitTestFold(cssX: Double, cssY: Double): Option[String] =
    lastFoldHits.find { h =>
      cssX >= h.x && cssX <= h.x + h.w && cssY >= h.y && cssY <= h.y + h.h
    }.map(_.id)

  /** MARQUEE picking (M4): every card rect intersecting the given CSS-px
   *  rectangle, in draw order. Rect endpoints may be given in either
   *  order (a drag can move up/left). Empty result = nothing picked. */
  def hitTestRect(x1: Double, y1: Double, x2: Double, y2: Double): List[String] =
    val loX = math.min(x1, x2)
    val hiX = math.max(x1, x2)
    val loY = math.min(y1, y2)
    val hiY = math.max(y1, y2)
    lastHits.filter { h =>
      h.x < hiX && h.x + h.w > loX && h.y < hiY && h.y + h.h > loY
    }.map(_.id)

  // ------------------------------------------------- planner API (M7 NEW TREE)

  /** Keyboard focus state of the planner card (the app calls this BEFORE
   *  draws): drives the high-contrast inner focus ring in the card
   *  fragment (CSS parity: outline-offset -5px, 2-unit ring). */
  def setPlannerFocus(focused: Boolean): Unit = plannerFocused = focused

  /** The LAST DRAWN planner rect in CSS px — UNCLIPPED, but ONLY when it
   *  positively intersects the viewport; None when wholly outside,
   *  unavailable, lost or cleared. Never leaks into __dfHits/hitTest /
   *  marquee (the planner has its own API). */
  def plannerRect: Option[HitRect] = lastPlannerRect

  /** Planner hit test against the ACTUAL VISIBLE PIXELS (last drawn rect ∩
   *  viewport). The planner is never part of hitTest/hitTestRect/marquee. */
  def hitTestPlanner(cssX: Double, cssY: Double): Boolean =
    lastPlannerRect.exists { h =>
      val loX = math.max(h.x, 0.0)
      val hiX = math.min(h.x + h.w, lastViewportW)
      val loY = math.max(h.y, 0.0)
      val hiY = math.min(h.y + h.h, lastViewportH)
      hiX > loX && hiY > loY &&
        cssX >= loX && cssX <= hiX && cssY >= loY && cssY <= hiY
    }

  /** M7 NEW TREE: the planner card is identified by the variant=4f
   *  SENTINEL — never by id (the empty id is honest and collision-proof;
   *  no fake id leaks to data). Retiring/fully faded planners are
   *  unavailable for the rect API. */
  private def plannerCardOpt: Option[SceneCard] =
    cards.find(c => c.detail.variant > 3.5f && !c.retiring && c.alpha > 0.0f)

  private def plannerRectOf(camera: Camera, vpW: Double, vpH: Double): Option[HitRect] =
    if gl == null || contextLost then None
    else
      plannerCardOpt.flatMap { planner =>
        val (sx, sy) = camera.screenOf(planner.worldX, planner.worldY)
        val rw = planner.width * camera.scale
        val rh = planner.height * camera.scale
        val rect = HitRect("", sx, sy, rw, rh, planner.alpha.toDouble)
        // Positive viewport intersection only (canvas clips all edges).
        if sx + rw > 0 && sx < vpW && sy + rh > 0 && sy < vpH then Some(rect)
        else None
      }

  /** Diagnostics only (never a data hook): [x,y,w,h] full CSS rect string
   *  when the planner intersects the viewport, else "null". */
  private def publishPlanner(): Unit =
    try
      js.Dynamic.global.window.__dfPlanner = lastPlannerRect match
        case Some(h) => js.JSON.stringify(js.Array(h.x, h.y, h.w, h.h))
        case None => "null"
    catch case _: Throwable => ()

  private var lastHits: List[HitRect] = Nil
  def hasVisibleCards: Boolean = lastHits.nonEmpty
  private var lastFoldHits: List[HitRect] = Nil

  // M7 NEW TREE WEBGL: planner state — focus flag (setPlannerFocus, called
  // BEFORE draws), the last drawn planner CSS rect (unclipped; None when
  // wholly outside/unavailable/lost/cleared) and the last viewport size
  // (hitTestPlanner visible-pixel bounds).
  private var plannerFocused = false
  private var lastPlannerRect: Option[HitRect] = None
  private var lastViewportW = 0.0
  private var lastViewportH = 0.0

  private def hitRects(camera: Camera, vpW: Double, vpH: Double): List[HitRect] =
    // M7 RESTORE-FOLDS: retiring and fully invisible cards are PAINT-ONLY
    // (continuous fade) — NEVER hit-testable, marquee-selectable or
    // published (forest.js retiring model: data-node/tabindex/
    // pointer-events removed mid-flight). Live hits publish their alpha.
    // M7 NEW TREE: the planner (variant-4 sentinel) is NEVER hit-testable
    // or published here — it has its own API (plannerRect/hitTestPlanner).
    cards.filterNot(c =>
      c.retiring || c.alpha <= 0.0f || c.detail.variant > 3.5f).map { card =>
      val (sx, sy) = camera.screenOf(card.worldX, card.worldY)
      HitRect(card.id, sx, sy, card.width * camera.scale, card.height * camera.scale,
        card.alpha.toDouble)
    }.filterNot(h => h.x + h.w < 0 || h.x > vpW || h.y + h.h < 0 || h.y > vpH)

  private def foldHitRects(camera: Camera, vpW: Double, vpH: Double): List[HitRect] =
    // The layout owns the exact touch footprint (FoldQuad.hitRect, built
    // from the same metrics as the triangle); screen-map it like card rects.
    // M7 RESTORE-FOLDS: retiring/fully invisible folds are paint-only —
    // never hit-testable or published; the marker itself stays painted
    // (folded nodes keep it even with no children in the window).
    folds.filterNot(f => f.retiring || f.alpha <= 0.0f).map { fold =>
      val (hx, hy, hw, hh) = fold.hitRect
      val (sx, sy) = camera.screenOf(hx, hy)
      HitRect(fold.id, sx, sy, hw * camera.scale, hh * camera.scale,
        fold.alpha.toDouble)
    }.filterNot(h => h.x + h.w < 0 || h.x > vpW || h.y + h.h < 0 || h.y > vpH)

  private var lastDrawnLines: Map[String, List[String]] = Map.empty

  private def publishHits(hits: List[HitRect]): Unit =
    lastHits = hits
    try
      // K render-observation contract: on GRAPH cards the entry additionally
      // carries `lines` (the ACTUAL baked/drawn text lines, post trim and
      // post atlas-drop), `meter` (the exact shader input 0..1, null when no
      // context meter is present) and `variant` (the exact scene variant).
      // x/y/w/h/id keep their original meanings; no extra or sensitive data.
      val byId = cards.iterator.map(c => c.id -> c).toMap
      val arr = js.Array(hits.map { h =>
        if graphMode then
          val card = byId.get(h.id)
          val lines = card.map(_ => lastDrawnLines.getOrElse(h.id, Nil)).getOrElse(Nil)
          js.Dynamic.literal(
            id = h.id, x = h.x, y = h.y, w = h.w, h = h.h,
            // M7 RESTORE-FOLDS: additive fade on LIVE hits (retiring and
            // fully invisible elements are omitted upstream — never here).
            alpha = h.alpha,
            lines = js.Array(lines*),
            meter = card match
              case Some(c) if c.detail.meterPresent > 0.5f => c.detail.meter.toDouble
              case _ => null,
            variant = card.map(_.detail.variant.toDouble).getOrElse(0.0),
            // M7 lockstep detail: the ACTUAL adaptive geometry of this
            // drawn card at THIS frame's camera — the same equations as
            // the GPU (AdaptiveDetail.at is the shared source; w/h are the
            // published onscreen CSS rect). ADDITIVE: the id/x/y/w/h +
            // lines/meter/variant contract above is unchanged.
            detail = card match
              case Some(c) =>
                val d = AdaptiveDetail.at(h.w, h.h)
                val meterPx = if c.detail.meterPresent > 0.5f then d.mW else 0.0
                js.Dynamic.literal(
                  titleA = d.title, metaA = d.meta, statusA = d.status,
                  activityA = d.activity, mark = d.xmark,
                  meterWidth = meterPx,
                  title = d.title, meta = d.meta, status = d.status,
                  metadata = d.meta, stateMark = d.xmark, meterPx = meterPx,
                  w = h.w, h = h.h, z = h.w / 300.0,
                  head = d.head, pad = d.pad, tile = d.tile, tx = d.tx,
                  tw = d.tw, xmark = d.xmark, icon = d.icon, fs = d.fs,
                  mW = d.mW, mH = d.mH, mid = d.mid, dy = d.dy,
                  stroke = d.stroke, rad = d.rad, scale = d.scale,
                  symbol = c.detail.symbolCode.toDouble)
              case None => js.Dynamic.literal())
        else
          js.Dynamic.literal(id = h.id, x = h.x, y = h.y, w = h.w, h = h.h,
            alpha = h.alpha)
      }*)
      js.Dynamic.global.window.__dfHits = js.JSON.stringify(arr)
    catch case _: Throwable => ()

  /** Fold pick metadata in its OWN window namespace (test hooks read
   *  `__dfHits` for cards; folds must not pollute it). */
  private def publishFoldHits(hits: List[HitRect]): Unit =
    lastFoldHits = hits
    try
      val arr = js.Array(hits.map(h => js.Dynamic.literal(
        id = h.id, x = h.x, y = h.y, w = h.w, h = h.h,
        alpha = h.alpha))*)
      js.Dynamic.global.window.__dfM6Folds = js.JSON.stringify(arr)
    catch case _: Throwable => ()

  // ------------------------------------------------------------------ GL plumbing

  private def buildProgram(vs: String, fs: String): js.Dynamic =
    val vertex = compile(gl.VERTEX_SHADER, vs, "vertex")
    val fragment = compile(gl.FRAGMENT_SHADER, fs, "fragment")
    if vertex == null || fragment == null then
      // Compile failure: report it loudly (info log), dispose what exists and
      // return null — the draw pass skips a null program instead of drawing
      // through a broken one.
      if vertex != null then { gl.deleteShader(vertex); bumpFree("shaders") }
      if fragment != null then { gl.deleteShader(fragment); bumpFree("shaders") }
      js.Dynamic.global.console.error("progressive scene: shader compile failed")
      return null
    val prog = gl.createProgram()
    bumpAlloc("programs")
    gl.attachShader(prog, vertex)
    gl.attachShader(prog, fragment)
    gl.linkProgram(prog)
    if !gl.getProgramParameter(prog, gl.LINK_STATUS).asInstanceOf[Boolean] then
      val log = gl.getProgramInfoLog(prog)
      js.Dynamic.global.console.error(
        s"progressive scene link failed: ${if js.isUndefined(log) || log == null then "" else log.asInstanceOf[String]}")
      gl.deleteProgram(prog)
      bumpFree("programs")
      // Linked programs keep their own copy; dispose the shader objects now
      // (same discipline as the M1 CardScene counters).
      gl.deleteShader(vertex)
      bumpFree("shaders")
      gl.deleteShader(fragment)
      bumpFree("shaders")
      return null
    // Linked programs keep their own copy; dispose the shader objects now
    // (same discipline as the M1 CardScene counters).
    gl.deleteShader(vertex)
    bumpFree("shaders")
    gl.deleteShader(fragment)
    bumpFree("shaders")
    prog

  private def compile(kind: js.Dynamic, source: String, what: String): js.Dynamic =
    val shader = gl.createShader(kind)
    bumpAlloc("shaders")
    gl.shaderSource(shader, source)
    gl.compileShader(shader)
    if !gl.getShaderParameter(shader, gl.COMPILE_STATUS).asInstanceOf[Boolean] then
      val log = gl.getShaderInfoLog(shader)
      js.Dynamic.global.console.error(
        s"progressive scene ${what} shader compile failed: " +
        s"${if js.isUndefined(log) || log == null then "" else log.asInstanceOf[String]}")
      gl.deleteShader(shader)
      bumpFree("shaders")
      return null
    shader

  private def setCameraUniforms(prog: js.Dynamic, scale: Float, ox: Float, oy: Float,
                                vpW: Float, vpH: Float): Unit =
    gl.uniform1f(gl.getUniformLocation(prog, "uScale"), scale)
    gl.uniform1f(gl.getUniformLocation(prog, "uOffsetX"), ox)
    gl.uniform1f(gl.getUniformLocation(prog, "uOffsetY"), oy)
    gl.uniform1f(gl.getUniformLocation(prog, "uViewportW"), vpW)
    gl.uniform1f(gl.getUniformLocation(prog, "uViewportH"), vpH)

  private def setCardUniforms(prog: js.Dynamic, scale: Float, ox: Float, oy: Float,
                              vpW: Float, vpH: Float): Unit =
    setCameraUniforms(prog, scale, ox, oy, vpW, vpH)
    gl.uniform3f(gl.getUniformLocation(prog, "uCardBase"),
      palette.cardBase._1, palette.cardBase._2, palette.cardBase._3)
    gl.uniform3f(gl.getUniformLocation(prog, "uFailedTint"),
      palette.failedTint._1, palette.failedTint._2, palette.failedTint._3)
    gl.uniform3f(gl.getUniformLocation(prog, "uActiveTint"),
      palette.activeTint._1, palette.activeTint._2, palette.activeTint._3)
    gl.uniform3f(gl.getUniformLocation(prog, "uFinishedTint"),
      palette.finishedTint._1, palette.finishedTint._2, palette.finishedTint._3)
    gl.uniform3f(gl.getUniformLocation(prog, "uOwnerTint"),
      palette.ownerBorder._1, palette.ownerBorder._2, palette.ownerBorder._3)
    gl.uniform3f(gl.getUniformLocation(prog, "uSelectedTint"),
      palette.selectionRing._1, palette.selectionRing._2, palette.selectionRing._3)
    // Meter colors (uniform-only): with an active ORIGINAL theme the tank
    // bg/stroke and the GREEN fuel follow the theme exactly (#84dbb1 forest
    // etc.); otherwise the legacy palette-derived values.
    val clear = palette.clear
    val active = palette.activeTint
    themeColors match
      case Some(t) =>
        gl.uniform3f(gl.getUniformLocation(prog, "uTankColor"),
          t.tankBg._1, t.tankBg._2, t.tankBg._3)
        gl.uniform3f(gl.getUniformLocation(prog, "uTankStroke"),
          t.tankStroke._1, t.tankStroke._2, t.tankStroke._3)
        gl.uniform3f(gl.getUniformLocation(prog, "uFuelColor"),
          t.fuel._1, t.fuel._2, t.fuel._3)
      case None =>
        gl.uniform3f(gl.getUniformLocation(prog, "uTankColor"),
          clear._1 * 0.6f, clear._2 * 0.6f, clear._3 * 0.6f)
        gl.uniform3f(gl.getUniformLocation(prog, "uTankStroke"),
          palette.edge._1, palette.edge._2, palette.edge._3)
        gl.uniform3f(gl.getUniformLocation(prog, "uFuelColor"),
          active._1 + (1.0f - active._1) * 0.35f,
          active._2 + (1.0f - active._2) * 0.35f,
          active._3 + (1.0f - active._3) * 0.35f)
    // Activity tile ink (original .action-square fill): theme canvas color;
    // forest/black fallback keeps the legacy path exact.
    val tile = themeColors.map(_.tileColor).getOrElse((0.0f, 0.0f, 0.0f))
    gl.uniform3f(gl.getUniformLocation(prog, "uTileColor"),
      tile._1, tile._2, tile._3)
    // M7 state-symbol ink (ACTIVE theme tones — uniform-only, no inventory
    // churn): failed -> failure, waiting/approval -> warning, the rest ->
    // text ink. The legacy None path keeps palette-derived fallbacks (the
    // legacy branch never draws marks).
    val (markInk, markFailed, markWarning) = themeColors match
      case Some(t) => (t.text, t.failure, t.warning)
      case None => (palette.glyphInk, palette.failedTint, palette.edge)
    gl.uniform3f(gl.getUniformLocation(prog, "uMarkInk"),
      markInk._1, markInk._2, markInk._3)
    gl.uniform3f(gl.getUniformLocation(prog, "uMarkFailed"),
      markFailed._1, markFailed._2, markFailed._3)
    gl.uniform3f(gl.getUniformLocation(prog, "uMarkWarning"),
      markWarning._1, markWarning._2, markWarning._3)
    // M7 NEW TREE: planner focus ring (setPlannerFocus, called BEFORE
    // draws) — high-contrast accent ring 5 units inside the card edge.
    gl.uniform1f(gl.getUniformLocation(prog, "uPlannerFocus"),
      if plannerFocused then 1.0f else 0.0f)
    val plannerRing = themeColors.map(_.accent).getOrElse(palette.selectionRing)
    gl.uniform3f(gl.getUniformLocation(prog, "uPlannerRing"),
      plannerRing._1, plannerRing._2, plannerRing._3)

  // ------------------------------------------------------------------ context loss / restore

  private val onLost: js.Function1[dom.Event, Unit] = { (e: dom.Event) =>
    e.preventDefault() // required: the browser only fires `restored` after this
    contextLost = true
    // The lost context DESTROYED every GL object: account for them as freed
    // now (the identity allocated-freed == live stays exact) and drop the
    // references so the restore rebuild allocates cleanly and dispose never
    // double-frees.
    if gl != null then
      if cornerBuffer != null then { bumpFree("buffers"); cornerBuffer = null }
      if cardBuffer != null then { bumpFree("buffers"); cardBuffer = null }
      if lineBuffer != null then { bumpFree("buffers"); lineBuffer = null }
      if textBuffer != null then { bumpFree("buffers"); textBuffer = null }
      if foldBuffer != null then { bumpFree("buffers"); foldBuffer = null }
      if atlasTexture != null then { bumpFree("textures"); atlasTexture = null }
      if cardProgram != null then { bumpFree("programs"); cardProgram = null }
      if lineProgram != null then { bumpFree("programs"); lineProgram = null }
      if textProgram != null then { bumpFree("programs"); textProgram = null }
      if foldProgram != null then { bumpFree("programs"); foldProgram = null }
      if dotsProgram != null then { bumpFree("programs"); dotsProgram = null }
    lastHits = Nil
    lastFoldHits = Nil
    publishHits(Nil)
    publishFoldHits(Nil)
    lastPlannerRect = None // M7 NEW TREE: lost context
    publishPlanner()
    contextLossCount += 1
    publishRedrawDiagnostics()
    // Notify the app so it invalidates its dirty-scene signature: the restore
    // path then RE-PUSHES the scene (rebuild from the app's truth) instead of
    // skipping a stale signature against a rebuilt, blank context.
    onContextLost()
  }

  private val onRestored: js.Function1[dom.Event, Unit] = _ =>
    if !disposed then
      contextLost = false
      gl = null // force re-acquisition + rebuild from retained data
      val rebuilt = init()
      // Validate the rebuild: a null context or null programs would blank the
      // canvas into clear-only frames (events fire, ZERO geometry pixels) —
      // report it loudly (real signal, never a fake one); the accessible band
      // list remains the real representation.
      if rebuilt == null || cardProgram == null || lineProgram == null then
        js.Dynamic.global.console.error(
          "progressive scene: context restore rebuild incomplete")
      // The 2D atlas canvas survives the context loss; uploadText re-uploads
      // its (retained) content into the fresh texture.
      uploadScene()
      contextRestoreCount += 1
      publishRedrawDiagnostics()
      // Redraw INDEPENDENT of the app's signature/scheduling: repaint the
      // retained scene NOW with the last known frame (selection flags live in
      // the retained `cards`; the app still re-pushes setScene afterwards).
      if !cards.isEmpty || !edges.isEmpty || !curveSegments.isEmpty then
        lastFrame.foreach { case (cam, w, h, st) => draw(cam, w, h, st) }
      onRestore()

  def attachContextHandlers(): Unit =
    canvas.addEventListener("webglcontextlost", onLost)
    canvas.addEventListener("webglcontextrestored", onRestored)

  // ------------------------------------------------------------------ dispose

  def dispose(): Unit =
    disposed = true
    canvas.removeEventListener("webglcontextlost", onLost)
    canvas.removeEventListener("webglcontextrestored", onRestored)
    // Revocation clears the render-observation globals too.
    lastDrawnLines = Map.empty
    try
      js.Dynamic.global.window.__dfHits = "[]"
      js.Dynamic.global.window.__dfM6Folds = "[]"
    catch case _: Throwable => ()
    if gl != null then
      if cornerBuffer != null then { gl.deleteBuffer(cornerBuffer); bumpFree("buffers") }
      if cardBuffer != null then { gl.deleteBuffer(cardBuffer); bumpFree("buffers") }
      if lineBuffer != null then { gl.deleteBuffer(lineBuffer); bumpFree("buffers") }
      if textBuffer != null then { gl.deleteBuffer(textBuffer); bumpFree("buffers") }
      if foldBuffer != null then { gl.deleteBuffer(foldBuffer); bumpFree("buffers") }
      if atlasTexture != null then { gl.deleteTexture(atlasTexture); bumpFree("textures") }
      if cardProgram != null then { gl.deleteProgram(cardProgram); bumpFree("programs") }
      if lineProgram != null then { gl.deleteProgram(lineProgram); bumpFree("programs") }
      if textProgram != null then { gl.deleteProgram(textProgram); bumpFree("programs") }
      if foldProgram != null then { gl.deleteProgram(foldProgram); bumpFree("programs") }
      if dotsProgram != null then { gl.deleteProgram(dotsProgram); bumpFree("programs") }
    gl = null
    cardProgram = null
    lineProgram = null
    textProgram = null
    foldProgram = null
    dotsProgram = null
    cornerBuffer = null
    cardBuffer = null
    lineBuffer = null
    textBuffer = null
    foldBuffer = null
    atlasTexture = null
    cards = Nil
    edges = Nil
    curveSegments = Nil
    folds = Nil
    textInstances = Nil
    lastHits = Nil
    lastFoldHits = Nil
    publishHits(Nil)
    publishFoldHits(Nil)
    lastPlannerRect = None // M7 NEW TREE: cleared
    publishPlanner()

object ProgressiveScene:
  // Instance layout (card program): 28 floats, 112-byte stride. Floats
  // 0..7 are the ORIGINAL M2 record (position, size, state/owner/
  // selected/severity); 8..23 are the ADDITIVE M6 detail block (activity,
  // variant, meter, meterPresent, dim, header height, tile height, tile
  // width, typed fill RGB + M7 honest state code at index 19 (aFill.w —
  // negative = aggregate), typed frame RGB + corner radius); index 24 is
  // the M7 RESTORE-FOLDS continuous fade alpha (aAlpha; 25..27 padding).
  val CardStride = 28
  val CardRadius = 8.0
  val CardAttrCorner = 0
  val CardAttrWorld = 1
  val CardAttrSize = 2
  val CardAttrFlags = 3
  val CardAttrDetail = 4
  val CardAttrRegion = 5
  val CardAttrFill = 6
  val CardAttrFrame = 7
  val CardAttrAlpha = 8
  val LineAttrWorld = 0
  val LineAttrColor = 1
  val TextAttrCorner = 0
  val TextAttrOrigin = 1
  val TextAttrSize = 2
  val TextAttrUv = 3
  val TextAttrCard = 4
  val TextAttrRoleAlign = 5
  val TextAttrRel = 6
  val TextAttrAlpha = 7
  val FoldAttrWorld = 0
  val FoldAttrColor = 1
  val DotsAttrCorner = 0
  /** M6 rich cards: at most this many glyph lines per card. */
  val MaxLabelLines = 6
  /** Legacy truncation estimate (the text atlas measures precisely). */
  val GlyphAdvance = 14.0
  val MaxLabelChars = 28

  /** One text instance: world quad origin/size + atlas UV rect + M7 extra
   *  instance data (card world origin/size, role, align, rel offsets) so
   *  the text VERTEX stage re-derives the adaptive placement per frame
   *  from uScale — bounded atlas, no per-frame rebuild or rebaking.
   *  `alpha` is the M7 RESTORE-FOLDS card fade (1.0 = accepted baseline;
   *  multiplies the band alpha in the text vertex stage). */
  final case class TextInstance(
      ox: Double, oy: Double, w: Double, h: Double,
      u0: Double, v0: Double, u1: Double, v1: Double,
      cardX: Double, cardY: Double, cardW: Double, cardH: Double,
      role: Double, alignMode: Double, relX: Double, relY: Double,
      alpha: Double = 1.0)

  /** One glyph text line. `x`/`y` are offsets from the card TOP-LEFT in
   *  world units (y = the line's vertical CENTER); `size`/`weight` drive
   *  the atlas font; `color` is the baked RGB; `alignCenterOf`/
   *  `alignRightOf` (> 0) override `x` for centered/right-aligned lines;
   *  `maxWidth` enables measured ellipsis truncation. */
  final case class M6TextLine(
      text: String,
      x: Double = 0.0, y: Double = 0.0,
      size: Double = 14.0, weight: Int = 400,
      color: (Float, Float, Float) = (0.91f, 0.94f, 0.91f),
      alignCenterOf: Double = 0.0, alignRightOf: Double = 0.0,
      maxWidth: Double = 0.0,
      // M7 text-layer roles (M7AdaptiveGL.Role): 0 = fixed legacy
      // placement (M2 rows + aggregate overview); 1..9 adaptive card
      // rows; 10..12 planner rows (New / tree / +). align =
      // M7AdaptiveGL.Align. relX carries the meter-present flag for body
      // rows (clip budget) / the fixed tile-centre X for roles 6/7 and
      // the planner tree; relY is the authored offset (world units).
      role: Double = 0.0, alignMode: Double = 0.0,
      relX: Double = 0.0, relY: Double = 0.0,
      // EXACT activity-glyph flag (C9): set by M6GraphScene only for the
      // tile emoji lines. A codepoint scan (>127) wrongly treated headings
      // containing "·", punctuation or non-English text as emoji and put
      // them on the emoji font stack.
      emoji: Boolean = false,
  )

  /**
   * M6 additive card detail. [[empty]] (the default) keeps the ORIGINAL
   * flat card shading exactly: variant 0 skips every M6 decoration, the
   * meter is absent, nothing is dimmed and no extra lines render.
   */
  final case class M6CardDetail(
      activity: Float = 0.0f,
      variant: Float = 0.0f,
      meter: Float = 0.0f,
      meterPresent: Float = 0.0f,
      dimmed: Float = 0.0f,
      headerHeight: Float = 0.0f,
      tileHeight: Float = 0.0f,
      tileWidth: Float = 0.0f,
      fill: (Float, Float, Float) = (0.0f, 0.0f, 0.0f),
      frame: (Float, Float, Float) = (0.0f, 0.0f, 0.0f),
      // M7 honest state-symbol code (aFill.w, card instance index 19),
      // derived from M6GraphScene.statusLabelOf; negative = aggregate
      // (distinct: no mark/glyph/tile/meter). Default 0.0f keeps the
      // legacy empty detail byte-identical.
      symbolCode: Float = 0.0f,
      lines: List[M6TextLine] = Nil,
  )

  object M6CardDetail:
    val empty: M6CardDetail = M6CardDetail()

  /** One drawn card in world coordinates (companion so ForestApp can name it
   *  without a path-dependent type). */
  final case class SceneCard(
      id: String,
      worldX: Double, worldY: Double, width: Double, height: Double,
      stateCode: Float, ownerFlag: Float, selectedFlag: Float, severityNorm: Float,
      label: String,
      detail: M6CardDetail = M6CardDetail.empty,
      // M7 RESTORE-FOLDS: the interpolation engine's continuous fade state.
      // alpha multiplies the FINAL painted alpha (card + frame + selection
      // + text + emoji); retiring marks paint-only fade-out graphics that
      // are ALWAYS omitted from hits/marquee/publication (forest.js
      // retiring model: data-node/tabindex/pointer-events removed).
      alpha: Float = 1.0f,
      retiring: Boolean = false,
  )

  final case class SceneEdge(worldX1: Double, worldY1: Double, worldX2: Double, worldY2: Double, clipped: Float)

  /** One drawn card rect in CSS pixels (picking metadata). */
  // M7 RESTORE-FOLDS: additive `alpha` on LIVE hits (retiring/fully
  // invisible elements are filtered before publication).
  final case class HitRect(id: String, x: Double, y: Double, w: Double, h: Double,
                           alpha: Double = 1.0)

  private def counters(): js.Dynamic =
    val win = js.Dynamic.global.window
    val existing = win.__dfGlM2Counters
    if js.isUndefined(existing) then
      val created = js.Dynamic.literal(
        buffers = 0, programs = 0, textures = 0, shaders = 0,
        allocated = 0, freed = 0,
        allocBuffer = 0, allocProgram = 0, allocTexture = 0, allocShader = 0,
        freeBuffer = 0, freeProgram = 0, freeTexture = 0, freeShader = 0)
      win.__dfGlM2Counters = created
      created
    else existing

  private def num(d: js.Dynamic): Double = d.asInstanceOf[Double]

  /** GLSL ES float literal: ALWAYS carries a decimal point. An integer
   *  literal where a float is expected (e.g. `mod(x, 16)`) fails GLSL ES
   *  compilation — the invariant must not depend on any platform's numeric
   *  rendering (`glslFloat(16.0)` yields "16.0" on every platform). */
  private def glslFloat(d: Double): String =
    val s = d.toString
    if s.contains('.') || s.contains('e') || s.contains('E') then s else s + ".0"

  private def publish(): Unit =
    val c = counters()
    val totalFreed = num(c.freed)
    // `freed` is a HYBRID probe: per-category counts AND numeric coercion
    // (valueOf) to the TOTAL — the reload harness reads `.shader` (category)
    // and the total (arithmetic/comparison) from the same field; both stay
    // exact. `allocated` stays a plain total number.
    val freedObj = js.Dynamic.literal(
      buffer = num(c.freeBuffer), program = num(c.freeProgram),
      texture = num(c.freeTexture), shader = num(c.freeShader),
      valueOf = (() => totalFreed): js.Function0[Double])
    js.Dynamic.global.window.__dfGlM2 = js.Dynamic.literal(
      buffers = c.buffers, programs = c.programs, textures = c.textures,
      shaders = c.shaders,
      allocated = c.allocated,
      freed = freedObj,
      allocations = js.Dynamic.literal(
        buffer = num(c.allocBuffer), program = num(c.allocProgram),
        texture = num(c.allocTexture), shader = num(c.allocShader)))

  private def bumpAlloc(kind: String): Unit =
    val c = counters()
    if kind == "buffers" then c.buffers = num(c.buffers) + 1.0
    else if kind == "programs" then c.programs = num(c.programs) + 1.0
    else if kind == "textures" then c.textures = num(c.textures) + 1.0
    else c.shaders = num(c.shaders) + 1.0
    if kind == "buffers" then c.allocBuffer = num(c.allocBuffer) + 1.0
    else if kind == "programs" then c.allocProgram = num(c.allocProgram) + 1.0
    else if kind == "textures" then c.allocTexture = num(c.allocTexture) + 1.0
    else c.allocShader = num(c.allocShader) + 1.0
    c.allocated = num(c.allocated) + 1.0
    publish()

  private def bumpFree(kind: String): Unit =
    val c = counters()
    if kind == "buffers" then c.buffers = num(c.buffers) - 1.0
    else if kind == "programs" then c.programs = num(c.programs) - 1.0
    else if kind == "textures" then c.textures = num(c.textures) - 1.0
    else c.shaders = num(c.shaders) - 1.0
    if kind == "buffers" then c.freeBuffer = num(c.freeBuffer) + 1.0
    else if kind == "programs" then c.freeProgram = num(c.freeProgram) + 1.0
    else if kind == "textures" then c.freeTexture = num(c.freeTexture) + 1.0
    else c.freeShader = num(c.freeShader) + 1.0
    c.freed = num(c.freed) + 1.0
    publish()

  // ------------------------------------------------------------------ shaders

  private val worldToClip =
    """
      |vec2 toClip(vec2 world) {
      |  vec2 screen = (world + vec2(uOffsetX, uOffsetY)) * uScale;
      |  return vec2(screen.x / uViewportW * 2.0 - 1.0, 1.0 - screen.y / uViewportH * 2.0);
      |}
      |""".stripMargin

  private val cameraUniforms =
    """
      |uniform float uScale;
      |uniform float uOffsetX;
      |uniform float uOffsetY;
      |uniform float uViewportW;
      |uniform float uViewportH;
      |""".stripMargin

  private val cardVertexSource =
    s"""#version 300 es
       |precision highp float;
       |layout(location = $CardAttrCorner) in vec2 aCorner;
       |layout(location = $CardAttrWorld) in vec2 aWorld;
       |layout(location = $CardAttrSize) in vec2 aSize;
       |layout(location = $CardAttrFlags) in vec4 aFlags; // state, owner, selected, severity
       |layout(location = $CardAttrDetail) in vec4 aDetail; // activity, variant, meter, meterPresent
       |layout(location = $CardAttrRegion) in vec4 aRegion; // dim, headerHeight, tileHeight, tileWidth
       |layout(location = $CardAttrFill) in vec4 aFill; // typed fill rgb (+ unused)
       |layout(location = $CardAttrFrame) in vec4 aFrame; // typed frame rgb + corner radius
       |layout(location = $CardAttrAlpha) in float aAlpha; // M7 RESTORE-FOLDS: continuous fade
       |$cameraUniforms
       |out float vState;
       |out float vOwner;
       |out float vSelected;
       |out float vSeverity;
       |out vec4 vDetail;
       |out vec4 vRegion;
       |out vec4 vFill;
       |out vec4 vFrame;
       |out vec2 vSize;
       |out vec2 vUv;
       |out float vPad;
       |out float vAlpha;
       |$worldToClip
       |void main() {
       |  // aWorld is the card's TOP-LEFT corner (Y-down world). The quad is
       |  // padded on every side so the frame and the selection ring can
       |  // paint OUTSIDE the card rect (the original SVG strokes centered
       |  // on the shell edge); hit rects stay on the exact card bounds.
       |  // M7: M6 typed cards pad by the CSS-floor selection-ring reach
       |  // plus a margin so the ring stays clearly visible at low zoom;
       |  // the LEGACY path keeps the EXACT 6-unit padding — byte-identical.
       |  float selHi2 = max(3.4, 3.0 / uScale);
       |  float padW = mix(6.0, max(6.0, selHi2 + 1.5), step(0.5, aDetail.y));
       |  vec2 padded = aSize + 2.0 * padW;
       |  vec2 world = aWorld - padW + (aCorner + 0.5) * padded;
       |  gl_Position = vec4(toClip(world), 0.0, 1.0);
       |  vState = aFlags.x;
       |  vOwner = aFlags.y;
       |  vSelected = aFlags.z;
       |  vSeverity = aFlags.w;
       |  vDetail = aDetail;
       |  vRegion = aRegion;
       |  vFill = aFill;
       |  vFrame = aFrame;
       |  vSize = aSize;
       |  vUv = aCorner + 0.5;
       |  vPad = padW;
       |  vAlpha = aAlpha;
       |}""".stripMargin

  private val cardFragmentSource =
    s"""#version 300 es
       |precision highp float;
       |in float vState;
       |in float vOwner;
       |in float vSelected;
       |in float vSeverity;
       |in vec4 vDetail;   // activity, variant, meter, meterPresent
       |in vec4 vRegion;   // dim, headerHeight, tileHeight, tileWidth
       |in vec4 vFill;     // typed fill rgb
       |in vec4 vFrame;    // typed frame rgb + radius
       |in vec2 vSize;
       |in vec2 vUv;
       |in float vPad;
       |in float vAlpha;   // M7 RESTORE-FOLDS: continuous card fade
       |uniform vec3 uCardBase;
       |uniform vec3 uFailedTint;
       |uniform vec3 uActiveTint;
       |uniform vec3 uFinishedTint;
       |uniform vec3 uOwnerTint;
       |uniform vec3 uSelectedTint;
       |uniform vec3 uTankColor;
       |uniform vec3 uTankStroke;
       |uniform vec3 uFuelColor;
       |uniform vec3 uTileColor;
       |uniform float uScale;
       |uniform vec3 uMarkInk;
       |uniform vec3 uMarkFailed;
       |uniform vec3 uMarkWarning;
       |uniform float uPlannerFocus;
       |uniform vec3 uPlannerRing;
       |${M7AdaptiveGL.adaptiveCoreGLSL}
       |${M7AdaptiveGL.symbolSdfGLSL}
       |${M7AdaptiveGL.cardMarkGLSL}
       |out vec4 color;
       |void main() {
       |  // Card-local pixels (vUv spans the PADDED quad; subtract the pad
       |  // margin so local (0,0) is the card's top-left corner). vPad is
       |  // exactly 6.0 for the legacy path (byte-identical) and the
       |  // adaptive selection-ring reach for M6 typed cards.
       |  vec2 local = vUv * (vSize + 2.0 * vPad) - vPad;
       |  float radius = vFrame.w;
       |  // Rounded-rectangle signed distance (original shell rx=8).
       |  vec2 half_ = vSize * 0.5;
       |  vec2 q = abs(local - half_) - max(half_ - vec2(radius), vec2(0.0));
       |  float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
       |  vec3 rgb;
       |  float alpha;
       |  if (vDetail.y < 0.5) {
       |    // ---- LEGACY M2 row card: the ORIGINAL flat shading, byte-exact.
       |    vec3 base = uCardBase;
       |    if (vState > 0.5 && vState < 1.5) base = mix(base, uFailedTint, 0.65);
       |    else if (vState > 1.5 && vState < 2.5) base = mix(base, uActiveTint, 0.45);
       |    else if (vState > 2.5) base = mix(base, uFinishedTint, 0.35);
       |    base *= 1.0 - min(vSeverity, 4.0) * 0.04;
       |    float border = 1.0 - step(0.04, min(min(vUv.x, 1.0 - vUv.x), min(vUv.y, 1.0 - vUv.y)));
       |    rgb = base;
       |    if (vOwner > 0.5) rgb = mix(rgb, uOwnerTint, border * 0.9 + 0.10);
       |    if (vSelected > 0.5) rgb = mix(rgb, uSelectedTint, border * 0.7);
       |    alpha = 1.0 - 0.28 * vRegion.x;
       |  } else if (vDetail.y > 3.5) {
       |    // ---- PLANNER card (variant-4 sentinel — M7 NEW TREE WEBGL):
       |    // the first-class themed "Plant new tree" action. Fixed world
       |    // geometry (m.width x 79 at m.inset), camera-true scaling, no
       |    // header band / activity ramp / state mark / meter (nothing
       |    // bogus is claimed). The border paints INSIDE the card edge
       |    // (forest: "the planner border is inside" — border-box).
       |    vec3 base = vFill.rgb;              // --theme-toolbar fill
       |    // Action tile: the exact forest tile rect [3,87]x[4,75] (84x71
       |    // centred inside the 3-unit border): theme canvas at 27%.
       |    if (local.x >= 3.0 && local.x <= 87.0 &&
       |        local.y >= 4.0 && local.y <= 75.0)
       |      base = mix(base, uTileColor, 0.27);
       |    // 3-unit INSIDE border in the accent frame color.
       |    float innerBorder =
       |      smoothstep(-3.5, -2.5, d) * (1.0 - smoothstep(-0.5, 0.5, d));
       |    rgb = mix(base, vFrame.rgb, innerBorder);
       |    // Keyboard focus ring (setPlannerFocus): high-contrast inset
       |    // ring (CSS parity outline-offset: -5px) with a capped CSS
       |    // min width so it stays reliable at 25/35/65%.
       |    if (uPlannerFocus > 0.5) {
       |      // Focus ring — reliable at 25/35/65% via a capped CSS min
       |      // width: >= 2 CSS px thick, capped at 10 world units so it
       |      // never dominates the card at extreme zoom-out. Inset ring
       |      // (5 units inside the edge, CSS parity outline-offset -5px).
       |      float ringW = max(2.0, min(2.0 / max(uScale, 0.01), 10.0));
       |      float ring =
       |        smoothstep(-5.5 - ringW, -4.5 - ringW, d) *
       |        (1.0 - smoothstep(-5.5, -4.5, d));
       |      rgb = mix(rgb, uPlannerRing, ring);
       |    }
       |    float fillA = 1.0 - smoothstep(-0.5, 0.5, d);
       |    alpha = max(fillA, innerBorder) * (1.0 - 0.28 * vRegion.x);
       |  } else {
       |    // ---- M6 TYPED card: original node fill + per-type frame + M7
       |    // adaptive detail. Every band/geometry quantity derives from
       |    // the ACTUAL onscreen CSS size (vSize * uScale) — DPR-
       |    // independent — via adaptiveGeom, the exact GLSL mirror of
       |    // darkforest.screen.m7.AdaptiveDetail.at(w, h).
       |    vec3 base = vFill.rgb;
       |    vec2 css = vSize * uScale;
       |    AdaptiveGeom g = adaptiveGeom(css);
       |    vec2 lc = local * uScale;
       |    // Honest state code (aFill.w, instance index 19): < 0 aggregate
       |    // (no mark/tile/meter), 0 none, 1..7 the status vocabulary.
       |    float symbolCode = vFill.w;
       |    float headerH = vRegion.y;
       |    float tileH = vRegion.z;
       |    float tileW = vRegion.w;
       |    // Header band (title lightening): head CSS units — M6 32 exact
       |    // at z=1, growing over 121..160 CSS.
       |    if (vDetail.y > 1.5 && lc.y < g.head) {
       |      // Title band: node-fill lightened 9% toward text white.
       |      base = mix(base, vec3(1.0), 0.09);
       |    }
       |    // Activity tile square (action-square: var(--theme-canvas,#000)
       |    // at 27% — uTileColor): the M6 tile column keeps its EXACT world
       |    // rect (x=2, header row, tileW x tileH) so the >=100% composition
       |    // and the emoji centre stay accepted-exact; the activity band
       |    // (249..300 CSS) fades it in. Aggregate (code < 0): no tile.
       |    if (g.activityA > 0.004 && symbolCode >= 0.0 &&
       |        lc.x >= 2.0 * uScale && lc.x <= (2.0 + tileW) * uScale &&
       |        lc.y >= headerH * uScale &&
       |        lc.y <= (headerH + tileH) * uScale) {
       |      base = mix(base, uTileColor, 0.27 * g.activityA);
       |    }
       |    // Context meter: right column, min 6 CSS when present, TRUE
       |    // remaining; missing stays absent (meterPresent gate); the
       |    // aggregate (code < 0) never draws one.
       |    if (vDetail.w > 0.5 && symbolCode >= 0.0) {
       |      float mx0 = css.x - g.pad - g.mW;
       |      float my0 = g.head + 5.0 * g.z;
       |      float edge = max(1.0, g.z);
       |      if (lc.x >= mx0 - edge && lc.x <= mx0 + g.mW + edge &&
       |          lc.y >= my0 - edge && lc.y <= my0 + g.mH + edge) {
       |        bool inTank = lc.x >= mx0 && lc.x <= mx0 + g.mW &&
       |          lc.y >= my0 && lc.y <= my0 + g.mH;
       |        if (!inTank) base = uTankStroke;
       |        else {
       |          float fuelH = vDetail.z * max(0.0, g.mH - 4.0 * edge);
       |          bool inFuel = fuelH > 0.0 &&
       |            lc.x >= mx0 + edge && lc.x <= mx0 + g.mW - edge &&
       |            lc.y >= my0 + g.mH - 2.0 * g.z - fuelH &&
       |            lc.y <= my0 + g.mH - 2.0 * g.z;
       |          base = inFuel ? uFuelColor : uTankColor;
       |        }
       |      }
       |    }
       |    // M7 state mark: compact native shape at (xmark, mid), size
       |    // icon; crossfades out as the activity band brings the emoji
       |    // tile in (no double image at 100%).
       |    markPaint(symbolCode, lc, g, 1.0 - g.activityA, base);
       |    // 3-unit frame in the per-type accent (original .shell stroke 3).
       |    float strokeA = 1.0 - smoothstep(1.0, 2.0, abs(d));
       |    rgb = mix(base, vFrame.rgb, strokeA);
       |    // Owner: subtle but clear inner accent ring (collaborative).
       |    if (vOwner > 0.5) {
       |      float ownA = step(-5.5, d) * (1.0 - smoothstep(-4.4, -3.4, d));
       |      rgb = mix(rgb, uOwnerTint, ownA * 0.6);
       |    }
       |    // Selection: DISTINCT WHITE outer ring — M7 CSS floor keeps it
       |    // clearly visible at low zoom (exact M6 world band at z >= 1).
       |    float selA = 0.0;
       |    if (vSelected > 0.5) {
       |      float selLo = max(1.0, 0.8 / uScale);
       |      float selHi1 = max(2.6, 2.2 / uScale);
       |      float selHi2 = max(3.4, 3.0 / uScale);
       |      selA = step(selLo, d) * (1.0 - smoothstep(selHi1, selHi2, d));
       |      rgb = mix(rgb, vec3(1.0), selA);
       |    }
       |    float fillA = 1.0 - smoothstep(-0.5, 0.5, d);
       |    alpha = max(max(fillA, strokeA), selA) * (1.0 - 0.28 * vRegion.x);
       |  }
       |  // M7 RESTORE-FOLDS: EVERY pass multiplies its FINAL color alpha —
       |  // the card fade (interpolation engine) covers card, frame,
       |  // selection and owner rings; 1.0 default = accepted baseline.
       |  color = vec4(rgb, alpha * vAlpha);
       |}""".stripMargin

  private val lineVertexSource =
    s"""#version 300 es
       |precision highp float;
       |layout(location = $LineAttrWorld) in vec2 aWorld;
       |layout(location = $LineAttrColor) in vec4 aColor;
       |$cameraUniforms
       |// C9: SwiftShader clamps lineWidth to 1, so the 2px connectors are
       |// drawn as TWO parallel passes offset +/-0.5 CSS px perpendicular
       |// (world units supplied per-frame via uLineOffset — no buffer or GL
       |// inventory change).
       |uniform vec2 uLineOffset;
       |out vec4 vColor;
       |$worldToClip
       |void main() {
       |  gl_Position = vec4(toClip(aWorld + uLineOffset), 0.0, 1.0);
       |  vColor = aColor;
       |}""".stripMargin

  private val lineFragmentSource =
    """#version 300 es
      |precision highp float;
      |in vec4 vColor;
      |out vec4 color;
      |void main() {
      |  // M2 clipped edges render dimmer (stop at the window boundary, no
      |  // blank seams); M6 curves carry the parent's frame color.
      |  color = vColor;
      |}""".stripMargin

  private val textVertexSource =
    s"""#version 300 es
       |precision highp float;
       |layout(location = $TextAttrCorner) in vec2 aCorner;
       |layout(location = $TextAttrOrigin) in vec2 aOrigin;
       |layout(location = $TextAttrSize) in vec2 aSize;
       |layout(location = $TextAttrUv) in vec4 aUv;
       |layout(location = $TextAttrCard) in vec4 aCard;
       |layout(location = $TextAttrRoleAlign) in vec2 aRoleAlign;
       |layout(location = $TextAttrRel) in vec2 aRel;
       |layout(location = $TextAttrAlpha) in float aTextAlpha; // M7 card fade
       |$cameraUniforms
       |${M7AdaptiveGL.adaptiveCoreGLSL}
       |${M7AdaptiveGL.roleAnchorGLSL}
       |${M7AdaptiveGL.textVertexAdaptiveGLSL}
       |out vec2 vTextUv;
       |out float vTextAlpha;
       |out float vTextX;
       |out vec2 vClip;
       |$worldToClip
       |void main() {
       |  // aCorner.y = -0.5 is the quad TOP (Y-down world): sample the TOP
       |  // of the atlas cell (canvas y grows downward, matching world y).
       |  // Role 0 keeps the EXACT legacy placement; roles 1..9 re-derive
       |  // position/alpha/scale/clip from uScale (M7 adaptive bands — no
       |  // per-frame rebuild, no rebaking).
       |  vec2 uvOut;
       |  float alphaOut;
       |  float xOut;
       |  vec2 clipOut;
       |  vec2 world = textPlace(aCorner, aOrigin, aSize, aUv, aCard,
       |    aRoleAlign, aRel, aTextAlpha, uvOut, alphaOut, xOut, clipOut);
       |  vTextUv = uvOut;
       |  vTextAlpha = alphaOut;
       |  vTextX = xOut;
       |  vClip = clipOut;
       |  gl_Position = vec4(toClip(world), 0.0, 1.0);
       |}""".stripMargin

  private val textFragmentSource =
    """#version 300 es
      |precision highp float;
      |in vec2 vTextUv;
      |in float vTextAlpha;
      |in float vTextX;
      |in vec2 vClip;
      |uniform sampler2D uAtlas;
      |out vec4 color;
      |void main() {
      |  // M7 role clip window (CSS px inside the card): long titles and
      |  // compact status rows never overflow the card or the text column
      |  // at any width.
      |  if (vTextX < vClip.x || vTextX > vClip.y) discard;
      |  // Transparent atlas: the baked text/emoji color and alpha pass
      |  // through directly (standard SRC_ALPHA blending); the band fade
      |  // multiplies alpha (role 0 / legacy: exactly 1.0 — unchanged).
      |  vec4 c = texture(uAtlas, vTextUv);
      |  color = vec4(c.rgb, c.a * vTextAlpha);
      |}""".stripMargin

  private val foldVertexSource =
    s"""#version 300 es
       |precision highp float;
       |layout(location = $FoldAttrWorld) in vec2 aWorld;
       |layout(location = $FoldAttrColor) in vec4 aColor; // rgb + M7 fold fade
       |$cameraUniforms
       |out vec4 vColor;
       |$worldToClip
       |void main() {
       |  gl_Position = vec4(toClip(aWorld), 0.0, 1.0);
       |  vColor = aColor;
       |}""".stripMargin

  private val foldFragmentSource =
    """#version 300 es
      |precision highp float;
      |in vec4 vColor;
      |out vec4 color;
      |void main() {
      |  // Slightly transparent like the original fold face over the canvas;
      |  // M7 RESTORE-FOLDS: the interpolation engine's continuous fade
      |  // multiplies the FINAL alpha (1.0 default = accepted baseline).
      |  color = vec4(vColor.rgb, 0.9 * vColor.a);
      |}""".stripMargin

  private val dotsVertexSource =
    """#version 300 es
      |precision highp float;
      |layout(location = 0) in vec2 aCorner;
      |uniform float uViewportW;
      |uniform float uViewportH;
      |out vec2 vScreen;
      |void main() {
      |  // cornerBuffer spans [-0.5, 0.5]: stretch to FULL clip space
      |  // (x2) — the old vec4(aCorner, ..) only covered the central half
      |  // of the viewport (C9). vScreen must be (corner + 0.5): the raw
      |  // [-0.5,0.5] corners map to [0,1] of the viewport (corner*0.5+0.5
      |  // would give [0.25,0.75] -> 48px spacing, C10), so the 24px
      |  // modulo is camera-independent across the whole surface.
      |  gl_Position = vec4(aCorner * 2.0, 0.0, 1.0);
      |  vScreen = (aCorner + 0.5) * vec2(uViewportW, uViewportH);
      |}""".stripMargin

  private val dotsFragmentSource =
    """#version 300 es
      |precision highp float;
      |in vec2 vScreen;
      |uniform vec3 uDotColor;
      |out vec4 color;
      |void main() {
      |  // Original: radial-gradient(dotColor 1px, transparent 1px) 0 0/24px
      |  // 24px — a 1px-radius dot at the center of every 24px cell, fixed
      |  // to the viewport (screen-space), NOT to the world.
      |  vec2 p = mod(vScreen, 24.0) - 12.0;
      |  float d = length(p);
      |  float a = 1.0 - smoothstep(0.5, 1.5, d);
      |  color = vec4(uDotColor, a);
      |}""".stripMargin
end ProgressiveScene
