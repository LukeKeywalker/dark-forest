package darkforest.screen.m7

import darkforest.screen.m2.ZoomStage

/**
 * Pure-logic laws for `darkforest.screen.m7.AdaptiveDetail.at(w, h)`
 * ([M7-ADAPTIVE-ZOOM-20261226]). Runs on BOTH platforms: coreJVM and coreJS
 * share `core/src/test/scala`. No DOM, no GL, no wire, no I/O.
 *
 * Every assertion is keyed on PROJECTED CSS-PIXEL WIDTH (unitless 0..1
 * reveal ramps for title/meta/status/activity; CSS-px geometry otherwise;
 * z = w/300). Source of truth: the prototype formulas in
 * `core/src/main/scala/screen/m7/AdaptiveDetail.scala` (verbatim in its
 * scaladoc): smooth(v,a,b) = t^2(3-2t), t = clamp((v-a)/(b-a),0,1);
 * head = 32z*smooth(w,121,160); xmark blends centered -> tile/2 via
 * smooth(w,74,95); mW = max(6, 14z); dy gated by smooth(w,194,225);
 * tile = min(84z, 0.28w) (identical terms: 84z == 0.28w).
 *
 * The ZoomStage jump/hysteresis cases live in THIS suite (NOT in
 * M2ScreenSpec, which stays untouched).
 */
final class AdaptiveDetailSpec extends munit.FunSuite:

  private val Eps = 1e-9

  private val sweepWidths: List[Double] =
    List(0.5, 1.0, 37.4, 74.0, 84.5, 95.0, 121.0, 140.5, 160.0, 171.5,
      182.0, 194.0, 209.5, 225.0, 237.0, 249.0, 274.5, 300.0, 337.5,
      600.0, 1200.0, 5000.0)
  private val sweepHeights: List[Double] = List(40.0, 60.0, 105.0, 400.0, 1200.0)

  // ------------------------------------------------- 100% default reproduction

  test("at(300, 105) reproduces the 100% default design exactly (z = 1)") {
    val d = AdaptiveDetail.at(300.0, 105.0)
    assertEqualsDouble(d.title, 1.0, Eps)
    assertEqualsDouble(d.meta, 1.0, Eps)
    assertEqualsDouble(d.status, 1.0, Eps)
    assertEqualsDouble(d.activity, 1.0, Eps)
    assertEqualsDouble(d.head, 32.0, Eps) // 32 * 1 * smooth(300,121,160)=1
    assertEqualsDouble(d.pad, 8.0, Eps) // max(4, 8*1)
    assertEqualsDouble(d.mW, 14.0, Eps) // max(6, 14*1)
    assertEqualsDouble(d.tile, 84.0, Eps) // min(84*1, 0.28*300)
    assertEqualsDouble(d.tx, 92.0, Eps) // tile + pad
    assertEqualsDouble(d.tw, 178.0, Eps) // 300 - 92 - 14 - 16
    assertEqualsDouble(d.xmark, 42.0, Eps) // tile/2 (centered term x 0 at ramp 1)
    assertEqualsDouble(d.icon, 30.0, Eps) // min(105-32-5, max(16,30))
    assertEqualsDouble(d.fs, 14.0, Eps) // max(11, 14*1)
    assertEqualsDouble(d.mH, 63.0, Eps) // 105 - 32 - 10
    assertEqualsDouble(d.mid, 68.5, Eps) // 32 + (105-32)/2
    assertEqualsDouble(d.dy, 73.0 * 0.285, Eps) // min(21, 73*0.285) * 1
    assertEqualsDouble(d.stroke, 2.1, Eps) // max(1.3, 2.1*1)
    assertEqualsDouble(d.rad, 8.0, Eps) // min(9, 8*1)
    assertEqualsDouble(d.scale, 1.0, Eps) // max(z, 0.82)
  }

  // ------------------------------------------------- purity / one fixed geometry

  test("one fixed geometry per width: deterministic, finite, call-stable") {
    for (w <- sweepWidths; h <- sweepHeights)
      val d1 = AdaptiveDetail.at(w, h)
      val d2 = AdaptiveDetail.at(w, h)
      assertEquals(d1, d2) // exact structural equality: pure, no hidden state
      val fields = List(d1.title, d1.meta, d1.status, d1.activity, d1.head,
        d1.pad, d1.tile, d1.tx, d1.tw, d1.xmark, d1.icon, d1.fs, d1.mW,
        d1.mH, d1.mid, d1.dy, d1.stroke, d1.rad, d1.scale)
      assert(fields.forall(f => !f.isNaN && !f.isInfinite), s"non-finite field at $w x $h")
  }

  // ------------------------------------------------- width-keyed ramps

  test("title ramp: 0 at 161, 0.5 at 171.5, 1 at 182; flat outside") {
    assertEqualsDouble(AdaptiveDetail.at(160.9, 105).title, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(161.0, 105).title, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(171.5, 105).title, 0.5, Eps)
    assertEqualsDouble(AdaptiveDetail.at(182.0, 105).title, 1.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(182.1, 105).title, 1.0, Eps)
  }

  test("meta ramp: 0 at 225, 0.5 at 237, 1 at 249; flat outside") {
    assertEqualsDouble(AdaptiveDetail.at(224.9, 105).meta, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(225.0, 105).meta, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(237.0, 105).meta, 0.5, Eps)
    assertEqualsDouble(AdaptiveDetail.at(249.0, 105).meta, 1.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(249.1, 105).meta, 1.0, Eps)
  }

  test("status ramp: 0 at 95, 0.5 at 100, 1 at 105; flat outside") {
    assertEqualsDouble(AdaptiveDetail.at(94.9, 105).status, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(95.0, 105).status, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(100.0, 105).status, 0.5, Eps)
    assertEqualsDouble(AdaptiveDetail.at(105.0, 105).status, 1.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(105.1, 105).status, 1.0, Eps)
  }

  test("activity ramp: 0 at 249, 0.5 at 274.5, 1 at 300; flat outside") {
    assertEqualsDouble(AdaptiveDetail.at(248.9, 105).activity, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(249.0, 105).activity, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(274.5, 105).activity, 0.5, Eps)
    assertEqualsDouble(AdaptiveDetail.at(300.0, 105).activity, 1.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(300.1, 105).activity, 1.0, Eps)
  }

  test("all four ramps are unitless 0..1, monotone in width, and smoothstep-continuous") {
    var prevT = -1.0; var prevM = -1.0; var prevS = -1.0; var prevA = -1.0
    for (w <- sweepWidths.sorted)
      val d = AdaptiveDetail.at(w, 105.0)
      assert(d.title >= 0.0 && d.title <= 1.0)
      assert(d.meta >= 0.0 && d.meta <= 1.0)
      assert(d.status >= 0.0 && d.status <= 1.0)
      assert(d.activity >= 0.0 && d.activity <= 1.0)
      assert(d.title >= prevT && d.meta >= prevM && d.status >= prevS && d.activity >= prevA,
        s"ramp decreased at w=$w")
      // Width continuity: smoothstep max slope is 1.5/(b-a), so a 0.01 px
      // step can never move a ramp further than that (plus slack).
      val step = 0.01
      val a1 = AdaptiveDetail.at(w, 105.0); val a2 = AdaptiveDetail.at(w + step, 105.0)
      assert(math.abs(a2.title - a1.title) <= 1.5 * step / (182.0 - 161.0) + 1e-6)
      assert(math.abs(a2.meta - a1.meta) <= 1.5 * step / (249.0 - 225.0) + 1e-6)
      assert(math.abs(a2.status - a1.status) <= 1.5 * step / (105.0 - 95.0) + 1e-6)
      assert(math.abs(a2.activity - a1.activity) <= 1.5 * step / (300.0 - 249.0) + 1e-6)
      prevT = d.title; prevM = d.meta; prevS = d.status; prevA = d.activity
  }

  // ------------------------------------------------- head / xmark / dy gates

  test("head = 32 z smooth(w, 121, 160): zero below 121, half at 140.5, full above 160") {
    assertEqualsDouble(AdaptiveDetail.at(120.9, 105).head, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(121.0, 105).head, 0.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(140.5, 105).head, 16.0 * (140.5 / 300.0), Eps)
    assertEqualsDouble(AdaptiveDetail.at(160.0, 105).head, 32.0 * (160.0 / 300.0), Eps)
    // z-linear: at w=600 (z=2, ramp saturated) head = 64.
    assertEqualsDouble(AdaptiveDetail.at(600.0, 400).head, 64.0, Eps)
    // Monotone non-decreasing in w across the gate.
    var prev = -1.0
    for (w <- List(1.0, 60.0, 121.0, 130.0, 140.5, 150.0, 160.0, 200.0, 400.0))
      val h = AdaptiveDetail.at(w, 105.0).head
      assert(h >= prev - Eps, s"head decreased at w=$w")
      prev = h
  }

  test("xmark: centered minus meter at w<=74, tile/2 at w>=95, monotone blend between") {
    // At w = 74 the tile term cancels: xmark = (w - mW - pad) / 2 = (74-6-4)/2 = 32.
    assertEqualsDouble(AdaptiveDetail.at(74.0, 105).xmark, (74.0 - 6.0 - 4.0) / 2.0, Eps)
    // At w = 95 the centered term vanishes: xmark = tile / 2 = 0.28*95/2 = 13.3.
    assertEqualsDouble(AdaptiveDetail.at(95.0, 105).xmark, 0.28 * 95.0 / 2.0, Eps)
    // Intermediate w = 84.5: smooth = 0.5 (halfway between centered and tile/2).
    val mid = AdaptiveDetail.at(84.5, 105)
    val tileMid = 0.28 * 84.5
    assertEqualsDouble(mid.xmark,
      tileMid / 2.0 + (84.5 - mid.mW - mid.pad - tileMid) / 2.0 * 0.5, Eps)
    // Blend is monotone non-increasing across [74, 95] and never below tile/2.
    var prev = Double.PositiveInfinity
    for (w <- List(74.0, 78.0, 84.5, 90.0, 95.0, 120.0, 300.0))
      val d = AdaptiveDetail.at(w, 105.0)
      assert(d.xmark <= prev + Eps, s"xmark increased at w=$w")
      assert(d.xmark >= 0.28 * w / 2.0 - Eps, s"xmark below tile/2 at w=$w")
      prev = d.xmark
  }

  test("dy is width-gated: 0 below 194, half at 209.5, full above 225, height-capped") {
    assertEqualsDouble(AdaptiveDetail.at(150.0, 105).dy, 0.0, Eps) // below 194
    assertEqualsDouble(AdaptiveDetail.at(194.0, 105).dy, 0.0, Eps)
    // w = 209.5 (z = 0.6983): ramp 0.5; head saturated (w >= 160).
    val z1 = 209.5 / 300.0
    assertEqualsDouble(AdaptiveDetail.at(209.5, 105).dy,
      math.min(21.0 * z1, (105.0 - 32.0 * z1) * 0.285) * 0.5, Eps)
    // w = 240 (z = 0.8): ramp 1; the 21z cap binds: (105-25.6)*0.285 > 21*0.8.
    assertEqualsDouble(AdaptiveDetail.at(240.0, 105).dy, 21.0 * 0.8, Eps)
    // Height cap at large h: dy = 21z regardless of h.
    assertEqualsDouble(AdaptiveDetail.at(300.0, 1000.0).dy, 21.0, Eps)
  }

  // ------------------------------------------------- meter truth: floor and columns

  test("meter truth: mW 6px floor everywhere, exactly max(6, 14z), column identities hold") {
    for (w <- sweepWidths)
      val d = AdaptiveDetail.at(w, 105.0)
      assert(d.mW >= 6.0 - Eps, s"meter floor violated at w=$w")
      assertEqualsDouble(d.mW, math.max(6.0, 14.0 * w / 300.0), Eps)
      // Meter column never steals the text column: tx + tw + mW + 2*pad == w.
      assertEqualsDouble(d.tx + d.tw + d.mW + 2.0 * d.pad, w, 1e-6)
    // Floor binds strictly below w = 300*6/14 ~= 128.57; ramp above it.
    assertEqualsDouble(AdaptiveDetail.at(128.0, 105).mW, 6.0, Eps)
    assert(AdaptiveDetail.at(129.0, 105).mW > 6.0)
    assertEqualsDouble(AdaptiveDetail.at(300.0, 105).mW, 14.0, Eps)
  }

  test("tile/tx/tw identities: tile = 0.28w, tx = tile + pad, tw = w - tx - mW - 2pad") {
    for (w <- List(37.4, 74.0, 95.0, 160.0, 225.0, 300.0, 720.0, 1920.0))
      val d = AdaptiveDetail.at(w, 105.0)
      assertEqualsDouble(d.tile, 0.28 * w, Eps) // min(84z, 0.28w): identical terms
      assertEqualsDouble(d.tx, d.tile + d.pad, Eps)
      assertEqualsDouble(d.tw, w - d.tx - d.mW - 2.0 * d.pad, Eps)
  }

  // ------------------------------------------------- floors, caps, scale floor

  test("floors and caps: pad>=4, fs>=11, stroke>=1.3, scale>=0.82, rad<=9") {
    val tiny = AdaptiveDetail.at(1.0, 105.0)
    assertEqualsDouble(tiny.pad, 4.0, Eps)
    assertEqualsDouble(tiny.fs, 11.0, Eps)
    assertEqualsDouble(tiny.stroke, 1.3, Eps)
    assertEqualsDouble(tiny.scale, 0.82, Eps) // floor binds for z < 0.82
    assertEqualsDouble(AdaptiveDetail.at(246.0, 105).scale, 0.82, Eps) // z = 0.82 boundary
    assertEqualsDouble(AdaptiveDetail.at(300.0, 105).scale, 1.0, Eps)
    assert(AdaptiveDetail.at(337.5, 105).rad <= 9.0 + Eps) // min(9, 8z) caps at w >= 337.5
    assertEqualsDouble(AdaptiveDetail.at(1.0, 105.0).rad, 8.0 / 300.0, Eps)
    // Unbounded growth above: linear in z, no cap on pad/fs/stroke.
    assertEqualsDouble(AdaptiveDetail.at(6000.0, 105.0).pad, 160.0, Eps)
    assertEqualsDouble(AdaptiveDetail.at(6000.0, 105.0).fs, 280.0, Eps)
  }

  // ------------------------------------------------- height variation

  test("height variation: width-keyed ramps invariant; mid/mH/icon/dy follow h exactly") {
    for (h <- List(60.0, 105.0, 200.0, 400.0))
      val d = AdaptiveDetail.at(300.0, h)
      // Ramps keyed ONLY on width: identical for every h.
      assertEqualsDouble(d.title, 1.0, Eps)
      assertEqualsDouble(d.meta, 1.0, Eps)
      assertEqualsDouble(d.status, 1.0, Eps)
      assertEqualsDouble(d.activity, 1.0, Eps)
      assertEqualsDouble(d.mid, 32.0 + (h - 32.0) / 2.0, Eps)
      assertEqualsDouble(d.mH, h - 32.0 - 10.0, Eps)
      assertEqualsDouble(d.icon, math.min(h - 32.0 - 5.0, 30.0), Eps)
      assertEqualsDouble(d.dy, math.min(21.0, (h - 32.0) * 0.285), Eps)
    // Narrow h shrinks icon below the 30 cap.
    assertEqualsDouble(AdaptiveDetail.at(300.0, 50.0).icon, 50.0 - 32.0 - 5.0, Eps)
    // Below the head gate (w=100 < 121): head = 0, mid = h/2, dy = 0.
    val z = 100.0 / 300.0
    val d = AdaptiveDetail.at(100.0, 80.0)
    assertEqualsDouble(d.head, 0.0, Eps)
    assertEqualsDouble(d.mid, 40.0, Eps)
    assertEqualsDouble(d.mH, 80.0 - 10.0 * z, Eps)
    assertEqualsDouble(d.dy, 0.0, Eps)
  }

  // ------------------------------------------------- large/small + decreasing reversal

  test("large and small widths monotone; decreasing reversal retraces exactly") {
    val asc = sweepWidths.sorted
    val ascending = asc.map(w => w -> AdaptiveDetail.at(w, 105.0)).toMap
    // Monotone non-decreasing geometry in w.
    for (w <- asc.tail)
      val a = ascending(w)
      val lower = AdaptiveDetail.at(w - 0.5, 105.0)
      assert(a.pad >= lower.pad - Eps)
      assert(a.tile >= lower.tile - Eps)
      assert(a.fs >= lower.fs - Eps)
      assert(a.mW >= lower.mW - Eps)
      assert(a.stroke >= lower.stroke - Eps)
      assert(a.scale >= lower.scale - Eps)
      assert(a.head >= lower.head - Eps)
    // Decreasing reversal: pure function of (w, h) — descending sweep must
    // retrace the ascending values EXACTLY, no accumulated state.
    for (w <- asc.reverse)
      assertEquals(AdaptiveDetail.at(w, 105.0), ascending(w))
  }

  // ------------------------------------------------- stageFor jump + hysteresis

  test("stageFor jump: one settled level per evaluation; double application stable") {
    // A huge jump from aggregate scale still only steps to compact.
    assertEquals(ZoomStage.stageFor(8.0, ZoomStage.Aggregate), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.01, ZoomStage.Full), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.01, ZoomStage.Compact), ZoomStage.Aggregate)
    // Double application is a fixed point once settled (stageFor(stageFor(..))).
    val once = ZoomStage.stageFor(0.25, ZoomStage.Full) // 0.25 < 0.55 -> Compact
    assertEquals(once, ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.25, once), ZoomStage.Compact)
    val up = ZoomStage.stageFor(1.15, ZoomStage.Compact)
    assertEquals(up, ZoomStage.Full)
    assertEquals(ZoomStage.stageFor(1.15, up), ZoomStage.Full)
  }

  test("hysteresis: 25% Compact reachable; scale 0.30 BOTH directions; equality thresholds exact") {
    // 25% (scale 0.25) is reachable Compact from Full; from Aggregate it is
    // still below the 0.28 leave threshold (honest: stays aggregate).
    assertEquals(ZoomStage.stageFor(0.25, ZoomStage.Full), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.25, ZoomStage.Aggregate), ZoomStage.Aggregate)
    // Scale 0.30 BOTH directions: descending from Full and ascending from
    // Aggregate both settle Compact; from Compact it holds (inside the band).
    assertEquals(ZoomStage.stageFor(0.30, ZoomStage.Full), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.30, ZoomStage.Aggregate), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.30, ZoomStage.Compact), ZoomStage.Compact)
    // Equality thresholds: entering uses <, leaving uses >; the exact
    // boundary values keep the current stage (no flicker at equality).
    assertEquals(ZoomStage.stageFor(0.28, ZoomStage.Aggregate), ZoomStage.Aggregate)
    assertEquals(ZoomStage.stageFor(0.29, ZoomStage.Aggregate), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.55, ZoomStage.Full), ZoomStage.Full)
    assertEquals(ZoomStage.stageFor(0.54, ZoomStage.Full), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.65, ZoomStage.Compact), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.66, ZoomStage.Compact), ZoomStage.Full)
    assertEquals(ZoomStage.stageFor(0.22, ZoomStage.Compact), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.21, ZoomStage.Compact), ZoomStage.Aggregate)
    // Oscillation inside a band never changes stage twice.
    var s = ZoomStage.Full
    for (_ <- 0 until 10) s = ZoomStage.stageFor(0.60, s)
    assertEquals(s, ZoomStage.Full)
    var c = ZoomStage.Compact
    for (_ <- 0 until 10) c = ZoomStage.stageFor(0.60, c)
    assertEquals(c, ZoomStage.Compact)
  }

  test("zoom ladder 25/35/50/65/70/85/100/115%: settled stages both directions") {
    val ladder = List(0.25, 0.35, 0.50, 0.65, 0.70, 0.85, 1.00, 1.15)
    // Descending from Full: 0.25..0.50 settle Compact, 0.65+ stay Full.
    val fromFull = ladder.map(s => ZoomStage.stageFor(s, ZoomStage.Full))
    assertEquals(fromFull, List(ZoomStage.Compact, ZoomStage.Compact,
      ZoomStage.Compact, ZoomStage.Full, ZoomStage.Full, ZoomStage.Full,
      ZoomStage.Full, ZoomStage.Full))
    // Ascending from Aggregate: 0.25 stays Aggregate (< 0.28), 0.35..0.65
    // Compact (0.65 equality keeps Compact), 0.70+ Full.
    val fromAgg = ladder.map(s => ZoomStage.stageFor(s, ZoomStage.Aggregate))
    assertEquals(fromAgg, List(ZoomStage.Aggregate, ZoomStage.Compact,
      ZoomStage.Compact, ZoomStage.Compact, ZoomStage.Full, ZoomStage.Full,
      ZoomStage.Full, ZoomStage.Full))
    // Reversal walk: Full -> Compact -> Aggregate -> Compact -> Full via the
    // ladder extremes; every step settles exactly one level.
    var s = ZoomStage.Full
    s = ZoomStage.stageFor(0.25, s); assertEquals(s, ZoomStage.Compact)
    s = ZoomStage.stageFor(0.21, s); assertEquals(s, ZoomStage.Aggregate)
    s = ZoomStage.stageFor(0.29, s); assertEquals(s, ZoomStage.Compact)
    s = ZoomStage.stageFor(0.70, s); assertEquals(s, ZoomStage.Full)
  }

end AdaptiveDetailSpec