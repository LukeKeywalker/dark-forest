package darkforest.browser

// M7 adaptive-detail GL core + honest state-symbol vocabulary
// ([M7-ADAPTIVE-ZOOM-20261226]; renderer owner). This object holds NO
// state, NO GL objects and NO buffers: ProgressiveScene interpolates the
// GLSL snippet strings below into its existing shader sources (exactly like
// the existing `cameraUniforms` / `worldToClip` snippets), and M6GraphScene
// uses the Scala constants for the aFill.w (card instance index 19) state
// code and the text-layer roles.
//
// DESIGN CONTRACT (coordinator assignment)
//  - Actual onscreen CSS size per card: w = vSize.x * uScale, h likewise
//    (uScale = camera scale; DPR-INDEPENDENT — the drawing buffer is
//    device-pixel sized, every adaptive quantity below is CSS px).
//  - The SAME equations as darkforest.screen.m7.AdaptiveDetail.at(w, h):
//    ramps activity smoothstep(249,300,w), meta (225,249), title (161,182),
//    status (95,105); head = 32z*smoothstep(121,160,w); mark centre slides
//    over smoothstep(74,95,w); z = w/300; mid = head+(h-head)/2;
//    tile = min(84z, 0.28w); pad = max(4, 8z); mW = max(6, 14z);
//    xmark = tile/2 + (w-mW-pad-tile)/2*(1-smoothstep(74,95,w));
//    icon = min(h-head-5, max(16, 30z)); fs = max(11, 14z).
//    GLSL below mirrors AdaptiveDetail EXACTLY (hermite smooth, same clamp
//    order) — Scala and GPU cannot drift.
//  - aFill.w carries the HONEST state code derived from the AUTHORITATIVE
//    M6GraphScene.statusLabelOf — never a raw-record guess. Negative =
//    aggregate cluster (distinct: no mark, no glyph, no tile, no meter;
//    true descendant count stays in the title).
//  - Native compact SHAPES in the card fragment: 1 running -> filled right
//    triangle; 2 waiting/approval -> double vertical bars (warning ink);
//    3 paused -> ring + inner bar (distinct, text ink); 4 idle -> hollow
//    ring (distinct); 5 failed -> circled cross (failure ink); 6 finished
//    -> tick; 7 unknown -> hollow diamond (distinct; "Not reported" is
//    never claimed as a concrete state).
//  - Min 6 CSS px context meter when present (mW = max(6, 14z)); TRUE
//    remaining; missing used/capacity stays ABSENT (meterPresent gate).
//  - Accepted rich >=100% EXACT: at z = 1 every band is fully open and the
//    M6 composition reproduces exactly — head 32, tile rect [2, 2+84] x
//    [32, 32+71] world, EXACT emoji centre (44, 60.5) world at natural
//    size, body rows at head + relY, title x=12, meter column inside the
//    proof strip. Mobile widths keep proportions: rows are card-relative,
//    nothing moves beyond the card bottom (head + relY*z <= 93z < 105z).
//  - Legacy M2 row path (variant < 0.5, symbolCode 0, text role 0) renders
//    BYTE-IDENTICALLY: adaptive code exists only inside the M6 typed
//    branch / role >= 1 text instances.
//  - No per-frame rebuild/rebaking: scale ticks skip build/setGraphScene
//    (M6Window structureSame no longer keys on camera.scale); the atlas
//    cache keys on the FIXED world line sizes (11/12/14/40) so every zoom
//    reuses the same baked cells; only the vertex/fragment stages
//    re-derive positions from uScale.

/** M7 adaptive-detail GL core + honest state-symbol vocabulary. */
object M7AdaptiveGL:

  // ------------------------------------------------------------ symbol codes
  // aFill.w (card instance index 19). Negative keeps aggregates distinct.
  object Symbol:
    val None = 0.0f // legacy / defensive: no mark drawn
    val Running = 1.0f
    val Waiting = 2.0f // "Waiting for approval"
    val Paused = 3.0f
    val Idle = 4.0f
    val Failed = 5.0f
    val Finished = 6.0f
    val Unknown = 7.0f // "Not reported"
    val Aggregate = -1.0f // cluster: distinct, no mark/glyph/tile/meter

  /** Honest state-symbol code derived from the AUTHORITATIVE
   *  M6GraphScene.statusLabelOf label — the ONLY input. "Not reported"
   *  (growing/unknown lifecycle) maps to the distinct Unknown mark; it is
   *  never claimed as any concrete state. Aggregates never reach here
   *  (callers pass Symbol.Aggregate directly). */
  def symbolCodeOf(statusLabel: String): Float = statusLabel match
    case "In progress" => Symbol.Running
    case "Waiting for approval" => Symbol.Waiting
    case "Paused" => Symbol.Paused
    case "Idle" => Symbol.Idle
    case "Failed" => Symbol.Failed
    case "Finished" => Symbol.Finished
    case _ => Symbol.Unknown

  /** Compact-width state vocabulary: the ACTUAL shorter form of the SAME
   *  authoritative statusLabelOf label — what fits the compact text column
   *  (tw) at the 95..105+ CSS status band without overflow or cut-off
   *  ("Waiting", "Running", ...). Same source label — never a second
   *  opinion; "Not reported" stays honestly Unknown. */
  def shortStatusLabelOf(statusLabel: String): String = statusLabel match
    case "In progress" => "Running"
    case "Waiting for approval" => "Waiting"
    case "Paused" => "Paused"
    case "Idle" => "Idle"
    case "Failed" => "Failed"
    case "Finished" => "Finished"
    case _ => "Unknown"

  /** Bake/truncation budget (WORLD units) for the compact status line:
   *  64 world at 14px may truncate "Finished"/"Running" — raised to 76 so
   *  the WHOLE word bakes (76 world renders at <= 76*11/14 = 59.7 CSS at
   *  the fs floor 11); the text vertex stage then fits role 9 qSize to g.tw
   *  UNIFORMLY, so the whole word is always visible — never clipped,
   *  never cut off unreadably, never overflowing. */
  val ShortStatusBudget: Double = 76.0

  // ------------------------------------------------------------ text roles
  // Per-instance role ids (text program). Role 0 = fixed legacy placement
  // at natural size (M2 row labels AND aggregate overview rows — alpha 1,
  // exact current world math; they scale with the camera like M6, so they
  // can never overflow the card). Roles 1..12 ride the adaptive geometry
  // (10..12 = planner New / tree / +).
  object Role:
    val Fixed = 0.0
    val Title = 1.0
    val Status = 2.0 // full authoritative label (meta-band gated)
    val Health = 3.0 // warning row under the status row (meta fade)
    val Identity = 4.0
    val Detail = 5.0 // run time / "% context remaining" row
    val ActivityLabel = 6.0 // centred on the mark column (fixed M6 centre)
    val Glyph = 7.0 // emoji glyph — EXACT M6 centre, natural size
    val Owner = 8.0 // header band right edge (meta fade)
    val ShortStatus = 9.0 // compact label centred on g.mid
    val PlannerLabel = 10.0 // M7 NEW TREE: planner "New" — width-fade
    val PlannerTree = 11.0 // bounded scale compensation + caption-fade drop
    val PlannerPlus = 12.0 // proportional centre right of the tile
  object Align:
    val Left = 0.0
    val Center = 1.0
    val Right = 2.0

  // ------------------------------------------------------------ GLSL core
  // Mirrors darkforest.screen.m7.AdaptiveDetail.at(w, h) EXACTLY. Shared by
  // the card FRAGMENT stage and the text VERTEX stage (both declare
  // `uniform float uScale` via the existing cameraUniforms snippet — the
  // card fragment source gains the cameraUniforms include in its M7 edit).
  val adaptiveCoreGLSL: String =
    """// M7 adaptive geometry — CSS px; EXACT mirror of
      |// darkforest.screen.m7.AdaptiveDetail.at(w, h) (z = w/300 prototype).
      |struct AdaptiveGeom {
      |  float z;
      |  float titleA;
      |  float metaA;
      |  float statusA;
      |  float activityA;
      |  float head;
      |  float pad;
      |  float tile;
      |  float tx;
      |  float tw;
      |  float xmark;
      |  float icon;
      |  float fs;
      |  float mW;
      |  float mH;
      |  float mid;
      |  float dy;
      |  float stroke;
      |  float rad;
      |  float scale;
      |};
      |float smoothW(float v, float a, float b) {
      |  float t = clamp((v - a) / (b - a), 0.0, 1.0);
      |  return t * t * (3.0 - 2.0 * t);
      |}
      |AdaptiveGeom adaptiveGeom(vec2 css) {
      |  float w = css.x;
      |  float h = css.y;
      |  AdaptiveGeom g;
      |  g.z = w / 300.0;
      |  g.titleA = smoothW(w, 161.0, 182.0);
      |  g.metaA = smoothW(w, 225.0, 249.0);
      |  g.statusA = smoothW(w, 95.0, 105.0);
      |  g.activityA = smoothW(w, 249.0, 300.0);
      |  g.pad = max(4.0, 8.0 * g.z);
      |  g.mW = max(6.0, 14.0 * g.z);
      |  g.head = 32.0 * g.z * smoothW(w, 121.0, 160.0);
      |  g.mid = g.head + (h - g.head) * 0.5;
      |  g.tile = min(84.0 * g.z, w * 0.28);
      |  g.tx = g.tile + g.pad;
      |  g.tw = w - g.tx - g.mW - g.pad * 2.0;
      |  g.xmark = g.tile * 0.5 +
      |    (w - g.mW - g.pad - g.tile) * 0.5 * (1.0 - smoothW(w, 74.0, 95.0));
      |  g.icon = min(h - g.head - 5.0, max(16.0, 30.0 * g.z));
      |  g.fs = max(11.0, 14.0 * g.z);
      |  g.mH = h - g.head - 10.0 * g.z;
      |  g.dy = min(21.0 * g.z, (h - g.head) * 0.285) * smoothW(w, 194.0, 225.0);
      |  g.stroke = max(1.3, 2.1 * g.z);
      |  g.rad = min(9.0, 8.0 * g.z);
      |  g.scale = max(g.z, 0.82);
      |  return g;
      |}""".stripMargin

  // ------------------------------------------------------------ GLSL symbols
  // Compact native state shapes, evaluated in CSS px around the mark centre
  // (xmark, mid); s = icon/2 is the shape half-extent. Signed distance
  // (negative = ink). Approximate (half-plane/box unions) — compact glyphs
  // with a 1 CSS px AA band, so exact distance is unnecessary.
  val symbolSdfGLSL: String =
    """float sdRoundBox(vec2 p, vec2 b, float r) {
      |  vec2 q = abs(p) - b + r;
      |  return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
      |}
      |float sdSegment(vec2 p, vec2 a, vec2 b) {
      |  vec2 pa = p - a, ba = b - a;
      |  float hh = clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0);
      |  return length(pa - ba * hh);
      |}
      |// Honest state symbol (aFill.w code). p = CSS px from the mark centre;
      |// s = icon/2. 1000000.0 = no mark (code 0 / aggregate defensive).
      |float symbolSDF(float code, vec2 p, float s) {
      |  if (code < 0.5) return 1000000.0;
      |  if (code < 1.5) {
      |    // RUNNING: filled right triangle (play).
      |    float d1 = -(p.x + s * 0.85);
      |    float d2 = dot(p - vec2(-s * 0.85, s * 0.95), normalize(vec2(0.95, 1.75)));
      |    float d3 = dot(p - vec2(-s * 0.85, -s * 0.95), normalize(vec2(0.95, -1.75)));
      |    return max(max(d1, d2), d3);
      |  }
      |  if (code < 2.5) {
      |    // WAITING / APPROVAL: double vertical bars (warning ink).
      |    float b1 = sdRoundBox(p - vec2(-s * 0.45, 0.0), vec2(s * 0.22, s * 0.80), s * 0.10);
      |    float b2 = sdRoundBox(p - vec2(s * 0.45, 0.0), vec2(s * 0.22, s * 0.80), s * 0.10);
      |    return min(b1, b2);
      |  }
      |  if (code < 3.5) {
      |    // PAUSED (distinct from waiting): ring with an inner vertical bar.
      |    float ring = abs(length(p) - s * 0.72) - s * 0.14;
      |    float bar = sdRoundBox(p, vec2(s * 0.13, s * 0.42), s * 0.06);
      |    return min(ring, bar);
      |  }
      |  if (code < 4.5) {
      |    // IDLE (distinct): hollow ring.
      |    return abs(length(p) - s * 0.62) - s * 0.16;
      |  }
      |  if (code < 5.5) {
      |    // FAILED: circled cross (failure ink).
      |    float ring = abs(length(p) - s * 0.72) - s * 0.13;
      |    vec2 r = vec2(p.x + p.y, p.y - p.x) * 0.70710678;
      |    float c1 = sdRoundBox(r, vec2(s * 0.50, s * 0.09), s * 0.04);
      |    float c2 = sdRoundBox(r, vec2(s * 0.09, s * 0.50), s * 0.04);
      |    return min(ring, min(c1, c2));
      |  }
      |  if (code < 6.5) {
      |    // FINISHED: tick (y-down card space: vertex below centre).
      |    float t1 = sdSegment(p, vec2(-s * 0.62, -s * 0.02), vec2(-s * 0.15, s * 0.52)) - s * 0.14;
      |    float t2 = sdSegment(p, vec2(-s * 0.15, s * 0.52), vec2(s * 0.68, -s * 0.50)) - s * 0.14;
      |    return min(t1, t2);
      |  }
      |  // UNKNOWN (distinct): HOLLOW diamond — "Not reported" is a shape of
      |  // its own, never a concrete state. abs(dq) turns the filled L1
      |  // diamond into a hollow band; sqrt(2) approximates true distance.
      |  float dq = abs(p.x) + abs(p.y) - s * 0.78;
      |  return abs(dq) * 0.70710678 - s * 0.15;
      |}
      |// Symbol ink follows the M6 status tone logic (M6GraphScene toneColor)
      |// from the ACTIVE theme: failed -> failure tone, waiting/approval ->
      |// warning tone, the rest -> text ink. Uniforms are set in
      |// ProgressiveScene.setCardUniforms (uniform-only; no inventory churn).
      |vec3 symbolInk(float code) {
      |  if (code > 4.5 && code < 5.5) return uMarkFailed;
      |  if (code > 1.5 && code < 2.5) return uMarkWarning;
      |  return uMarkInk;
      |}""".stripMargin

  // ------------------------------------------------------------ GLSL roles
  // Text-layer adaptive placement. Returns vec4(anchorX, anchorY, alpha,
  // textScale) in CSS px; anchorY is the row's vertical CENTRE (the M6 line
  // convention). `rel` = (relX, relY): relX carries the meter-present flag
  // for body rows (clip budget) and the fixed tile-centre X (44 world) for
  // roles 6/7; relY is the line's authored offset BELOW the header in WORLD
  // units (M6GraphScene sets relY = line.y - headerHeight: 15 status, 32
  // health, 38/52 identity, 61 detail, 59 activity label) — at z = 1 every
  // row lands at the EXACT accepted M6 100% position (head + relY) and
  // compresses proportionally with zoom. textScale multiplies the BAKED
  // world quad: fs/(14*uScale) puts 14-world-unit rows at fs CSS px (exact
  // at z = 1), sub-rows scale proportionally; the emoji keeps scale 1.0
  // (natural 40-world camera scaling — exact M6 size at 100%).
  //
  // Overlap/overflow rules (coordinator): the FULL status label is meta-band
  // gated (alpha statusA*metaA) and rides head+relY when meta is in, while
  // the SHORT label (role 9) owns the mid centre with complementary alpha
  // statusA*(1-metaA) — they crossfade and never overlap; health/identity/
  // detail/owner fade like META (not status/title); the vertex stage clips
  // body rows to the text column (meter column reserved when present) and
  // wide rows to the card width, so nothing overflows at any width.
  //
  // dy is PUBLISHED (AdaptiveDetail + per-hit detail) but intentionally NOT
  // consumed by the row placement: the exact-100% row fidelity (head +
  // relY*z) takes priority; dy-based row spreading is a flagged followup.
  val roleAnchorGLSL: String =
    """// M7 text role anchor (CSS px). role 0 (fixed/aggregate) is handled
      |// by the caller with the EXACT legacy origin/size math and alpha 1.
      |vec4 roleAnchor(float role, vec2 css, vec2 rel, AdaptiveGeom g) {
      |  float fsS = g.fs / (14.0 * uScale);
      |  // MOBILE BODY FACTOR: non-tile body rows (2..5) scale rel.y by
      |  // min(z, (css.y - head)/73) so rows always fit the body band.
      |  float bodyF = min(g.z, (css.y - g.head) / 73.0);
      |  if (role < 1.5) {
      |    // TITLE: header band, left margin (M6 x=12 exact at z=1, safe
      |    // floor 6 CSS). rel.x carries the OWNER RESERVE (world, 0 = no
      |    // owner): the caller (textPlace) fits the WHOLE title quad
      |    // UNIFORMLY into the remaining header width BEFORE clipping —
      |    // atlas ellipsis preserved, no chopping, no squishing.
      |    return vec4(max(6.0, 12.0 * g.z), g.head * 0.5, g.titleA, fsS);
      |  }
      |  if (role < 2.5) {
      |    // FULL STATUS: meta-band gated; centres on mid as meta fades out,
      |    // exact M6 head row when meta is in.
      |    return vec4(g.tx, mix(g.mid, g.head + rel.y * bodyF, g.metaA),
      |      g.statusA * g.metaA, fsS);
      |  }
      |  if (role < 3.5) {
      |    // HEALTH row: fades like meta (not status/title).
      |    return vec4(g.tx, g.head + rel.y * bodyF, g.metaA, fsS);
      |  }
      |  if (role < 4.5) {
      |    // IDENTITY: fades with the meta band.
      |    return vec4(g.tx, g.head + rel.y * bodyF, g.metaA, fsS);
      |  }
      |  if (role < 5.5) {
      |    // DETAIL row (run time / context %): fades with the meta band.
      |    return vec4(g.tx, g.head + rel.y * bodyF, g.metaA, fsS);
      |  }
      |  if (role < 6.5) {
      |    // ACTIVITY LABEL: centred on the fixed M6 tile centre. rel.y is
      |    // the ABSOLUTE world Y (tileTop + tileHeight - 12 = 91, equal
      |    // to the M6 y field) — read EXACTLY ONCE (rel.y * uScale). NATURAL
      |    // scale like role 7 (no fs growth) so the caption never overgrows
      |    // the 84-world tile column on mobile.
      |    return vec4(rel.x * uScale, rel.y * uScale, g.activityA, 1.0);
      |  }
      |  if (role < 7.5) {
      |    // GLYPH (emoji): EXACT M6 centre, natural size, activity fade.
      |    return vec4(rel.x * uScale, rel.y * uScale, g.activityA, 1.0);
      |  }
      |  if (role < 8.5) {
      |    // OWNER: header band right edge (M6 width-10 exact at z=1);
      |    // fades like meta.
      |    return vec4(css.x - max(6.0, 10.0 * g.z), g.head * 0.5,
      |      g.metaA, fsS);
      |  }
      |  if (role < 9.5) {
      |    // SHORT STATUS: the actual compact label centred on mid;
      |    // complementary to the full status — they never overlap.
      |    return vec4(g.tx, g.mid, g.statusA * (1.0 - g.metaA), fsS);
      |  }
      |  if (role < 10.5) {
      |    // PLANNER LABEL ("New", M7 NEW TREE): authored tile-centre
      |    // position (rel = card-local WORLD centre, y-down); NATURAL scale
      |    // (camera-true, no rebake). Fades out when the projected card
      |    // width is cramped — the planner tree/+ never fade.
      |    float fade = smoothstep(130.0, 165.0, css.x);
      |    return vec4(rel.x * uScale, rel.y * uScale, fade, 1.0);
      |  }
      |  if (role < 11.5) {
      |    // PLANNER TREE: bounded natural-scale compensation — a LITTLE
      |    // over the bare scaled size at 25/35% (max +30%, ~natural at
      |    // >=~65% and 100%+), so it stays crisp and easy to recognize.
      |    // Moves DOWN to the tile middle (39.5) as the caption fades out
      |    // (rel.y = 32.5 authored above it) — no overlap ever.
      |    float fade = smoothstep(130.0, 165.0, css.x);
      |    float boost = 1.0 + 0.30 * (1.0 - smoothstep(90.0, 200.0, css.x));
      |    return vec4(rel.x * uScale, mix(39.5, rel.y, fade) * uScale,
      |      1.0, boost);
      |  }
      |  if (role < 12.5) {
      |    // PLANNER PLUS: the ACTUAL centre proportional to the available
      |    // width right of the tile (ANY m.width — mobile included, NOT a
      |    // fixed x): remainder [90, W-3] world with the forest -28px
      |    // tile-whitespace correction (-14 world). Same bounded boost;
      |    // themed accent ink (the caller's line color).
      |    float boost = 1.0 + 0.30 * (1.0 - smoothstep(90.0, 200.0, css.x));
      |    float plusCx = (css.x + 87.0 * uScale) * 0.5 - 14.0 * uScale;
      |    return vec4(plusCx, rel.y * uScale, 1.0, boost);
      |  }
      |  return vec4(0.0, 0.0, 0.0, 1.0);
      |}""".stripMargin

  // ------------------------------------------------------------ GLSL card mark
  // The card-fragment mark block: compact state shape at (xmark, mid), size
  // `icon`. Alpha = 1 - activityA: the mark is the compact width-symbol; as
  // the activity band (249..300 CSS) opens, the emoji tile takes over and
  // the mark crossfades out — at 100% the M6 rich composition (emoji tile)
  // is fully present and the mark is absent (no double image).
  val cardMarkGLSL: String =
    """// M7 state mark — compact native shape (symbolSDF), CSS px.
      |// code = vFill.w (aFill.w, instance index 19): < 0 aggregate (never a
      |// mark), 0 none, 1..7 the honest status vocabulary.
      |void markPaint(float code, vec2 lc, AdaptiveGeom g, float markFade,
      |               inout vec3 base) {
      |  if (code < 0.5 || markFade < 0.004 || g.icon < 0.5) return;
      |  float s = g.icon * 0.5;
      |  vec2 sp = lc - vec2(g.xmark, g.mid);
      |  float sd = symbolSDF(code, sp, s);
      |  float a = (1.0 - smoothstep(0.0, 1.0, sd)) * markFade;
      |  base = mix(base, symbolInk(code), a);
      |}""".stripMargin

  // ------------------------------------------------------------ GLSL text vertex
  // Text-vertex adaptive placement. aCard = (cardX, cardY, cardW, cardH)
  // world; aRoleAlign = (role, alignMode); aRel = (relX, relY); cardAlpha
  // is the per-instance card fade (M7 RESTORE-FOLDS, 1.0 default —
  // byte-identical baseline). Role 0 keeps the EXACT current math
  // (aOrigin/aSize, natural size) and alpha = cardAlpha — the M2 legacy
  // path and aggregate overview are untouched. Roles 1..12
  // re-derive position/alpha/scale from uScale (no rebuild, no rebake) and
  // are clipped per role family so long titles/status never overflow the
  // card or the text column at compact widths. Returns the FINAL vertex
  // world position (the adaptive branch ADDS (corner+0.5)*qSize — a bare
  // origin would collapse every adaptive quad to zero size).
  val textVertexAdaptiveGLSL: String =
    """// M7 text placement. Varyings carry the band fade, the vertex CSS x
      |// inside the card, and the per-role clip window (CSS px).
      |vec2 textPlace(vec2 corner, vec2 origin, vec2 size, vec4 uv,
      |               vec4 card, vec2 roleAlign, vec2 rel, float cardAlpha,
      |               out vec2 outUv, out float outAlpha,
      |               out float outTextX, out vec2 outClip) {
      |  outUv = vec2(
      |    uv.x + (corner.x + 0.5) * (uv.z - uv.x),
      |    uv.y + (corner.y + 0.5) * (uv.w - uv.y));
      |  if (roleAlign.x < 0.5) {
      |    // FIXED legacy placement (M2 rows + aggregate overview): EXACT
      |    // current world math, natural size, no clip. Alpha = the card
      |    // fade (1.0 default — byte-identical to the accepted baseline).
      |    outAlpha = cardAlpha;
      |    outTextX = 0.0;
      |    outClip = vec2(-1.0e9, 1.0e9);
      |    return origin + (corner + 0.5) * size;
      |  }
      |  vec2 css = card.zw * uScale;
      |  AdaptiveGeom g = adaptiveGeom(css);
      |  vec4 ra = roleAnchor(roleAlign.x, css, rel, g);
      |  vec2 qSize = size * ra.w;          // world quad size (scale-corrected)
      |  // ROLE 9 ONLY (short status): fit the WHOLE word into g.tw
      |  // UNIFORMLY (shrinks only if needed — never clipped). Roles 10+
      |  // (planner tree/+/New) must NOT get the short-status fit.
      |  if (roleAlign.x > 8.5 && roleAlign.x < 9.5)
      |    qSize *= min(1.0, (g.tw / uScale) / max(qSize.x, 1.0e-4));
      |  // ROLE 1 (title): fit the ENTIRE quad into the header width
      |  // BEFORE clipping — UNIFORM (no squishing), the atlas ellipsis is
      |  // preserved (no chopping through glyphs), readable type retained
      |  // (14px at 100%, ~11px floor band at 65%). Safe left inset = ra.x
      |  // (single read, max(6, 12z)); right edge = M6 width-12 inset, or
      |  // the OWNER cap when rel.x > 0: projected owner width (rel.x * uScale)
      |  // + 6 gap before the owner's right-aligned edge (max(6, 10z)) —
      |  // title and owner never conflict, owner never clipped.
      |  if (roleAlign.x > 0.5 && roleAlign.x < 1.5) {
      |    float rightX = css.x - max(6.0, 12.0 * g.z);
      |    if (rel.x > 0.5)
      |      rightX = css.x - max(6.0, 10.0 * g.z) - rel.x * uScale - 6.0;
      |    float avail = max(rightX - ra.x, 8.0);
      |    qSize *= min(1.0, avail / max(qSize.x * uScale, 1.0e-4));
      |  }
      |  vec2 qCss = qSize * uScale;
      |  float ax;
      |  if (roleAlign.x > 5.5 && roleAlign.x < 7.5) {
      |    // Roles 6/7 ONLY: the anchor IS the centre (fixed M6 world rel).
      |    // Roles 8 (owner) / 9 (short status) must NOT centre here —
      |    // they fall through to the align switch below.
      |    ax = ra.x - qCss.x * 0.5;
      |  } else {
      |    float mode = roleAlign.y;
      |    ax = ra.x - (mode > 0.5 && mode < 1.5 ? qCss.x * 0.5
      |                 : (mode > 1.5 ? qCss.x : 0.0));
      |  }
      |  float ay = ra.y - qCss.y * 0.5;    // row centre -> quad top (y-down)
      |  outAlpha = ra.z * cardAlpha;  // band fade x card fade
      |  vec2 worldV = card.xy + vec2(ax, ay) / uScale + (corner + 0.5) * qSize;
      |  outTextX = (worldV.x - card.x) * uScale;
      |  // Clip window (CSS px): body rows (2,3,4,5,9) clip to the text
      |  // column with the meter column reserved when present (rel.x flag);
      |  // title/owner/glyph/planner rows (10,11,12) clip to the card
      |  // width. Role 0: no clip.
      |  bool bodyRow = (roleAlign.x > 1.5 && roleAlign.x < 5.5) ||
      |    (roleAlign.x > 8.5 && roleAlign.x < 9.5);
      |  if (bodyRow) {
      |    outClip = vec2(g.tx - 1.0,
      |      css.x - g.pad + 1.0 - (rel.x > 0.5 ? g.mW : 0.0));
      |  } else {
      |    outClip = vec2(-1.0, css.x + 1.0);
      |  }
      |  return worldV;
      |}""".stripMargin

end M7AdaptiveGL
