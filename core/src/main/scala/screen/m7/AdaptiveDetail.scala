package darkforest.screen.m7

/**
 * M7 ADAPTIVE DETAIL — pure width-driven CSS-pixel geometry.
 *
 * [M7-ADAPTIVE-ZOOM-20261226] supersedes "no morph": the accepted M6 REAL
 * r7 default stays 100%+ intact — at the 300x105 default world every field
 * reproduces the 100% design exactly (z = 1). Overview counts are NOT
 * touched here (ForestLayout/RetainedBands own those); this object is pure
 * layout math only: no DOM, no GL, no wire, no stage decisions, no state.
 *
 * UNITS: every result is CSS pixels, INDEPENDENT of device pixel ratio.
 * The ramps (`title`, `meta`, `status`, `activity`) are unitless 0..1
 * reveal factors keyed ONLY on the PROJECTED CSS-PIXEL WIDTH `w` — never
 * on the zoom percentage / camera scale (camera zoom is a separate concern
 * owned by darkforest.screen.m2.Camera / ZoomStage; do not conflate).
 *
 * Prototype (coordinator assignment, verbatim):
 *   z      = w / 300
 *   smooth(v, a, b) = t^2 * (3 - 2t),  t = clamp((v - a) / (b - a), 0, 1)
 *   title    = smooth(w, 161, 182)      meta  = smooth(w, 225, 249)
 *   status   = smooth(w,  95, 105)      activity = smooth(w, 249, 300)
 *   pad  = max(4, 8z)                   mW   = max(6, 14z)
 *   head = 32z * smooth(w, 121, 160)
 *   mid  = head + (h - head) / 2
 *   tile = min(84z, 0.28w)
 *   tx   = tile + pad
 *   tw   = w - tx - mW - 2*pad
 *   xmark = tile/2 + (w - mW - pad - tile)/2 * (1 - smooth(w, 74, 95))
 *   icon = min(h - head - 5, max(16, 30z))
 *   fs   = max(11, 14z)
 *   mH   = h - head - 10z
 *   dy   = min(21z, (h - head) * 0.285) * smooth(w, 194, 225)
 *   stroke = max(1.3, 2.1z)             rad = min(9, 8z)
 *   scale  = max(z, 0.82)
 *
 * Prototype fidelity note: as assigned, non-positive `w`/`h` are NOT
 * clamped here (callers own degenerate-frame rejection, e.g. M6Window's
 * `width <= 0 || height <= 0` guard); fields may go non-positive for
 * degenerate input by construction.
 */
object AdaptiveDetail:

  /** One frame's adaptive detail geometry (CSS px; ramps unitless 0..1). */
  final case class Detail(
      /** 0..1 reveal ramp for the title band (width 161..182). */
      title: Double,
      /** 0..1 reveal ramp for the meta band (width 225..249). */
      meta: Double,
      /** 0..1 reveal ramp for the status band (width 95..105). */
      status: Double,
      /** 0..1 reveal ramp for the activity band (width 249..300). */
      activity: Double,
      /** Header band height (CSS px). */
      head: Double,
      /** Content padding (CSS px). */
      pad: Double,
      /** Tile size (CSS px). */
      tile: Double,
      /** Tile left edge X (CSS px). */
      tx: Double,
      /** Text column width (CSS px). */
      tw: Double,
      /** X mark center (CSS px). */
      xmark: Double,
      /** Icon size (CSS px). */
      icon: Double,
      /** Font size (CSS px). */
      fs: Double,
      /** Meta column width (CSS px). */
      mW: Double,
      /** Meta column height (CSS px). */
      mH: Double,
      /** Vertical mid of the body below the header (CSS px). */
      mid: Double,
      /** Vertical detail offset (CSS px). */
      dy: Double,
      /** Stroke width (CSS px). */
      stroke: Double,
      /** Corner radius (CSS px). */
      rad: Double,
      /** Layout scale floor (unitless; NOT a camera/ZoomStage scale). */
      scale: Double,
  )

  /** Smoothstep: 0 below `a`, 1 above `b`, hermite in between. */
  private def smooth(v: Double, a: Double, b: Double): Double =
    val t = math.max(0.0, math.min(1.0, (v - a) / (b - a)))
    t * t * (3.0 - 2.0 * t)

  /** The adaptive detail geometry for a projected CSS-pixel viewport of
   *  `w` x `h` (DPR-independent). Pure; safe for per-frame use. */
  def at(w: Double, h: Double): Detail =
    val z = w / 300.0
    val title = smooth(w, 161.0, 182.0)
    val meta = smooth(w, 225.0, 249.0)
    val status = smooth(w, 95.0, 105.0)
    val activity = smooth(w, 249.0, 300.0)
    val pad = math.max(4.0, 8.0 * z)
    val mW = math.max(6.0, 14.0 * z)
    val head = 32.0 * z * smooth(w, 121.0, 160.0)
    val mid = head + (h - head) / 2.0
    val tile = math.min(84.0 * z, w * 0.28)
    val tx = tile + pad
    val tw = w - tx - mW - pad * 2.0
    val xmark = tile / 2.0 + (w - mW - pad - tile) / 2.0 * (1.0 - smooth(w, 74.0, 95.0))
    val icon = math.min(h - head - 5.0, math.max(16.0, 30.0 * z))
    val fs = math.max(11.0, 14.0 * z)
    val mH = h - head - 10.0 * z
    val dy = math.min(21.0 * z, (h - head) * 0.285) * smooth(w, 194.0, 225.0)
    val stroke = math.max(1.3, 2.1 * z)
    val rad = math.min(9.0, 8.0 * z)
    val scale = math.max(z, 0.82)
    Detail(title, meta, status, activity, head, pad, tile, tx, tw,
      xmark, icon, fs, mW, mH, mid, dy, stroke, rad, scale)

end AdaptiveDetail
