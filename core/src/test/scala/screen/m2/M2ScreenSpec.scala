package darkforest.screen.m2

/**
 * Pure-logic tests for the M2 screen vocabulary (browser/m2-contract.md §4–§5).
 * Runs on BOTH platforms: coreJVM and coreJS share `core/src/test/scala`.
 * No DOM, no wire, no I/O.
 */
final class M2ScreenSpec extends munit.FunSuite:

  // ------------------------------------------------------------------ ZoomStage hysteresis

  test("wire keys round-trip for every stage") {
    for (stage <- List(ZoomStage.Aggregate, ZoomStage.Compact, ZoomStage.Full))
      assertEquals(ZoomStage.fromWire(ZoomStage.wireKey(stage)), Some(stage))
    assertEquals(ZoomStage.fromWire("nope"), None)
  }

  test("stage transitions use distinct enter/leave thresholds (no flicker)") {
    // Full stays full down to 0.55 (inclusive); leaving happens strictly below.
    assertEquals(ZoomStage.stageFor(0.56, ZoomStage.Full), ZoomStage.Full)
    assertEquals(ZoomStage.stageFor(0.55, ZoomStage.Full), ZoomStage.Full)
    assertEquals(ZoomStage.stageFor(0.54, ZoomStage.Full), ZoomStage.Compact)
    // Compact stays compact up to 0.65 (inclusive); entering full needs > 0.65.
    assertEquals(ZoomStage.stageFor(0.64, ZoomStage.Compact), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.65, ZoomStage.Compact), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.66, ZoomStage.Compact), ZoomStage.Full)
    // Compact -> aggregate strictly below 0.22; aggregate -> compact strictly above 0.28.
    assertEquals(ZoomStage.stageFor(0.21, ZoomStage.Compact), ZoomStage.Aggregate)
    assertEquals(ZoomStage.stageFor(0.22, ZoomStage.Compact), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.23, ZoomStage.Compact), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.28, ZoomStage.Aggregate), ZoomStage.Aggregate)
    assertEquals(ZoomStage.stageFor(0.27, ZoomStage.Aggregate), ZoomStage.Aggregate)
    assertEquals(ZoomStage.stageFor(0.29, ZoomStage.Aggregate), ZoomStage.Compact)
  }

  test("a scale oscillating on one boundary never changes stage twice") {
    // Oscillate around the full<->compact boundary (0.55/0.65): once compact,
    // staying below 0.65 keeps compact; once full, staying above 0.55 keeps full.
    var stage = ZoomStage.Full
    for (_ <- 1 to 50)
      stage = ZoomStage.stageFor(0.60, stage) // inside the hysteresis band
    assertEquals(stage, ZoomStage.Full)
    var stage2 = ZoomStage.Compact
    for (_ <- 1 to 50)
      stage2 = ZoomStage.stageFor(0.60, stage2)
    assertEquals(stage2, ZoomStage.Compact)
  }

  test("stage moves at most one settled level per evaluation") {
    // A huge jump from aggregate scale still only steps to compact.
    assertEquals(ZoomStage.stageFor(8.0, ZoomStage.Aggregate), ZoomStage.Compact)
    // A huge jump down from full only steps to compact; the NEXT evaluation
    // (continuous camera input) steps compact -> aggregate.
    assertEquals(ZoomStage.stageFor(0.01, ZoomStage.Full), ZoomStage.Compact)
    assertEquals(ZoomStage.stageFor(0.01, ZoomStage.Compact), ZoomStage.Aggregate)
  }

  test("transitions reports only settled changes") {
    assert(ZoomStage.transitions(0.50, ZoomStage.Full))
    assert(!ZoomStage.transitions(0.60, ZoomStage.Full))
    assert(ZoomStage.transitions(0.70, ZoomStage.Compact))
    assert(!ZoomStage.transitions(0.60, ZoomStage.Compact))
  }

  // ------------------------------------------------------------------ WindowSpec bounds

  test("window specs validate the contract bounds") {
    assert(WindowSpec.of(None, 100, 100, 4, "workspace-v1", ZoomStage.Full).isDefined)
    assert(WindowSpec.of(Some("conv-x"), 0, 512, 1, "workspace-v1", ZoomStage.Compact).isDefined)
    // rows over 512 are rejected, never silently clamped
    assertEquals(WindowSpec.of(None, 300, 300, 4, "workspace-v1", ZoomStage.Full), None)
    // depth bounds
    assertEquals(WindowSpec.of(None, 0, 0, 0, "workspace-v1", ZoomStage.Full), None)
    assertEquals(WindowSpec.of(None, 0, 0, 65, "workspace-v1", ZoomStage.Full), None)
    // unknown layout names are rejected (closed set)
    assertEquals(WindowSpec.of(None, 0, 1, 1, "m3-layout", ZoomStage.Full), None)
    // negative budgets rejected
    assertEquals(WindowSpec.of(None, -1, 0, 1, "workspace-v1", ZoomStage.Full), None)
  }

  // ------------------------------------------------------------------ Camera anchoring

  test("zoom keeps the world point under the focus exactly fixed") {
    val cam = Camera(1.0, 13.5, -7.25)
    val focusX = 421.0
    val focusY = 96.0
    val world = cam.worldAt(focusX, focusY)
    for (factor <- List(0.5, 0.9, 1.0, 1.3, 2.0, 7.7))
      val zoomed = Camera.zoomAt(cam, factor, focusX, focusY)
      val (wx, wy) = zoomed.worldAt(focusX, focusY)
      assertEqualsDouble(wx, world._1, 1e-9)
      assertEqualsDouble(wy, world._2, 1e-9)
  }

  test("zoom clamps to the scale range without accumulating drift") {
    val cam = Camera(1.0, 0.0, 0.0)
    val clampedHigh = Camera.zoomAt(cam, 1000.0, 100.0, 100.0)
    assertEqualsDouble(clampedHigh.scale, Camera.MaxScale, 1e-12)
    val clampedLow = Camera.zoomAt(cam, 1e-9, 100.0, 100.0)
    assertEqualsDouble(clampedLow.scale, Camera.MinScale, 1e-12)
    // The world point under the focus is still exact at the clamped scale.
    val world = cam.worldAt(100.0, 100.0)
    val (wx, wy) = clampedHigh.worldAt(100.0, 100.0)
    assertEqualsDouble(wx, world._1, 1e-9)
    assertEqualsDouble(wy, world._2, 1e-9)
  }

  test("pan is bidirectional and anchored by scale") {
    val cam = Camera(2.0, 0.0, 0.0)
    val down = Camera.panBy(cam, 0.0, 40.0) // drag down: content moves down
    assertEqualsDouble(down.offsetY, 20.0, 1e-12) // 40px / scale 2
    val up = Camera.panBy(cam, 0.0, -40.0)
    assertEqualsDouble(up.offsetY, -20.0, 1e-12)
    val right = Camera.panBy(cam, 30.0, 0.0)
    assertEqualsDouble(right.offsetX, 15.0, 1e-12)
  }

  test("pan clamps to content bounds when provided") {
    val cam = Camera(1.0, 0.0, 0.0)
    val clamped = Camera.panBy(cam, 0.0, -10000.0, Some((0.0, 1000.0, 0.0, 1000.0)))
    // Dragging up pushes the top anchor past maxY; the anchor clamps to 1000.
    assertEqualsDouble(-clamped.offsetY, 1000.0, 1e-12)
  }

  test("content shift compensation is exact (the <=2px drift budget root)") {
    val cam = Camera(1.5, 4.0, 100.0)
    val anchor = Camera.topAnchor(cam) // world point at the viewport top
    val before = cam.screenOf(anchor._1, anchor._2)
    // A new root pushes content down by 240 world units: the node that WAS at
    // the anchor is now at anchor + 240 and must keep its screen position.
    val shifted = Camera.shiftContent(cam, 240.0)
    val after = shifted.screenOf(anchor._1, anchor._2 + 240.0)
    assertEqualsDouble(before._1, after._1, 1e-9)
    assertEqualsDouble(before._2, after._2, 1e-9)
    // And the new content above occupies world [anchor, anchor + 240) in the
    // new coordinates: the viewport top now shows the displaced old anchor.
    val newTopWorld = shifted.worldAt(0.0, 0.0)
    assertEqualsDouble(newTopWorld._2, anchor._2 + 240.0, 1e-9)
  }

  test("camera interpolation converges and respects reduced-motion snapping") {
    val from = Camera(1.0, 0.0, 0.0)
    val to = Camera(2.0, 10.0, -5.0)
    assert(!Camera.converged(from, to))
    val near = Camera.lerpCamera(from, to, 0.999999)
    assert(Camera.converged(near, to))
    // Reduced motion: the browser snaps (t = 1) instead of interpolating.
    val snapped = Camera.lerpCamera(from, to, 1.0)
    assertEqualsDouble(snapped.scale, 2.0, 1e-12)
    assertEqualsDouble(snapped.offsetX, 10.0, 1e-12)
    assertEqualsDouble(snapped.offsetY, -5.0, 1e-12)
  }

  // ------------------------------------------------------------------ RetainedBands budget

  private def key(stage: ZoomStage, kind: BandKind, region: String) =
    RetainedBands.BandKey(stage, kind, region)

  private def band(stage: ZoomStage, kind: BandKind, region: String,
                   bytes: Int, distance: Int, ids: List[String] = List("conv-a")) =
    RetainedBands.Band(key(stage, kind, region), ids, bytes, distance)

  test("bands are reused by stable key (overlap refresh, no duplication)") {
    val (c1, _) = RetainedBands.admit(RetainedBands.empty, band(ZoomStage.Full, BandKind.Geometry, "r0", 100, 0))
    val (c2, evicted) = RetainedBands.admit(c1, band(ZoomStage.Full, BandKind.Geometry, "r0", 120, 0))
    assertEquals(evicted, Nil)
    assertEquals(c2.size, 1)
    assertEquals(c2.totalBytes, 120)
    assertEquals(c2.get(key(ZoomStage.Full, BandKind.Geometry, "r0")).map(_.bytes), Some(120))
  }

  test("eviction drops the furthest bands until the 32 MiB budget fits") {
    val chunk = 8 * 1024 * 1024 // 8 MiB bands
    var cache = RetainedBands.empty
    var allEvicted = List.empty[RetainedBands.BandKey]
    for (i <- 0 until 6) // 6 x 8 MiB = 48 MiB > 32 MiB budget
      val (next, evicted) = RetainedBands.admit(cache,
        band(ZoomStage.Full, BandKind.Overscan, s"r$i", chunk, i))
      cache = next
      allEvicted = allEvicted ++ evicted
    assert(cache.totalBytes <= RetainedBands.BudgetBytes,
      s"retained ${cache.totalBytes} exceeds budget ${RetainedBands.BudgetBytes}")
    // r3 (admitted at exactly the budget) and r4 (over it) are evicted, each
    // when the next band pushes the total past the budget.
    assert(allEvicted.contains(key(ZoomStage.Full, BandKind.Overscan, "r3")))
    assert(allEvicted.contains(key(ZoomStage.Full, BandKind.Overscan, "r4")))
    // The most recent band survives; the closest band also survives.
    assert(cache.get(key(ZoomStage.Full, BandKind.Overscan, "r5")).isDefined)
    assert(cache.get(key(ZoomStage.Full, BandKind.Overscan, "r0")).isDefined)
    assertEquals(cache.size, 4)
  }

  test("the incoming band is never evicted, even when oversized alone") {
    val (cache, evicted) = RetainedBands.admit(RetainedBands.empty,
      band(ZoomStage.Full, BandKind.Geometry, "huge", RetainedBands.BudgetBytes + 1, 0))
    assertEquals(evicted, Nil)
    assertEquals(cache.size, 1)
  }

  test("eviction is deterministic (ties broken by key)") {
    val a = band(ZoomStage.Compact, BandKind.Overscan, "aaa", 100, 5)
    val b = band(ZoomStage.Compact, BandKind.Overscan, "bbb", 100, 5)
    var cache = RetainedBands.empty
    val (c1, _) = RetainedBands.admit(cache, a)
    cache = c1
    val (c2, _) = RetainedBands.admit(cache, b)
    cache = c2
    // Force eviction with one more oversized-but-allowed band; ties at distance 5
    // must evict in key order ("aaa" before "bbb").
    val (c3, evicted) = RetainedBands.admit(cache,
      band(ZoomStage.Compact, BandKind.Overscan, "zzz", RetainedBands.BudgetBytes, 0))
    assert(evicted.nonEmpty)
    assertEquals(evicted.head, key(ZoomStage.Compact, BandKind.Overscan, "aaa"))
  }

  test("visible keys are the distance-0 bands") {
    var cache = RetainedBands.empty
    val (c1, _) = RetainedBands.admit(cache, band(ZoomStage.Full, BandKind.Geometry, "vis", 10, 0))
    cache = c1
    val (c2, _) = RetainedBands.admit(cache, band(ZoomStage.Full, BandKind.Overscan, "over", 10, 3))
    assertEquals(RetainedBands.visibleKeys(c2), List(key(ZoomStage.Full, BandKind.Geometry, "vis")))
  }

  test("band key validation rejects empty/long regions") {
    intercept[IllegalArgumentException](RetainedBands.BandKey(ZoomStage.Full, BandKind.Geometry, ""))
    intercept[IllegalArgumentException](RetainedBands.BandKey(ZoomStage.Full, BandKind.Geometry, "x" * 129))
  }

  test("painting order is geometry, labels, overscan") {
    assertEquals(BandKind.paintingOrder, List(BandKind.Geometry, BandKind.Labels, BandKind.Overscan))
    for (kind <- BandKind.paintingOrder)
      assertEquals(BandKind.fromWire(BandKind.wireKey(kind)), Some(kind))
  }

  // ------------------------------------------------------------------ ForestLayout

  test("row geometry is deterministic") {
    assertEqualsDouble(ForestLayout.rowWorldY(0), 0.0, 1e-12)
    assertEqualsDouble(ForestLayout.rowWorldY(1), ForestLayout.RowHeight + ForestLayout.RowGap, 1e-12)
    assertEqualsDouble(ForestLayout.indentX(0), 0.0, 1e-12)
    assertEqualsDouble(ForestLayout.indentX(3), 3 * ForestLayout.IndentPerDepth, 1e-12)
    assertEqualsDouble(ForestLayout.contentHeight(0), 0.0, 1e-12)
    assertEqualsDouble(ForestLayout.contentHeight(2),
      ForestLayout.rowWorldY(1) + ForestLayout.RowHeight, 1e-12)
    intercept[IllegalArgumentException](ForestLayout.rowWorldY(-1))
  }

  test("visible range covers the viewport and clamps overscan") {
    val cam = Camera(1.0, 0.0, 0.0) // top world Y = 0
    val v = ForestLayout.visibleRange(cam, ForestLayout.RowHeight * 2, 100)
    assertEquals(v.visible.from, 0)
    assert(v.visible.until >= 2, s"visible $v")
    assertEquals(v.overscanAbove, ForestLayout.Range(0, 0)) // nothing above row 0
    assert(v.overscanBelow.from >= v.visible.until - 1)
    // Scrolled to row 50: overscan exists on both sides.
    val cam2 = Camera(1.0, 0.0, -ForestLayout.rowWorldY(50))
    val v2 = ForestLayout.visibleRange(cam2, ForestLayout.RowHeight * 2, 100)
    assert(v2.visible.from >= 48 && v2.visible.from <= 52, s"visible $v2")
    assert(v2.overscanAbove.from < v2.overscanAbove.until)
    assert(v2.overscanBelow.until > v2.overscanBelow.from)
  }

  test("inserted top rows shift the camera offset exactly (anchor drift budget)") {
    val cam = Camera(1.5, 3.0, 500.0)
    val delta = 3.0 * (ForestLayout.RowHeight + ForestLayout.RowGap)
    val shifted = cam.copy(offsetY = ForestLayout.shiftedOffsetFor(cam, 3))
    // The node that WAS at the viewport-top world point is now delta higher;
    // it must keep its screen position:
    val anchor = Camera.topAnchor(cam)
    val before = cam.screenOf(anchor._1, anchor._2)
    val after = shifted.screenOf(anchor._1, anchor._2 + delta)
    assertEqualsDouble(before._1, after._1, 1e-9)
    assertEqualsDouble(before._2, after._2, 1e-9)
    assertEqualsDouble(shifted.offsetY, cam.offsetY - delta, 1e-12)
  }

  test("nearest row clamps into the content") {
    assertEquals(ForestLayout.nearestRow(0.0, 10), 0)
    assertEquals(ForestLayout.nearestRow(ForestLayout.rowWorldY(9), 10), 9)
    assertEquals(ForestLayout.nearestRow(-500.0, 10), 0)
    assertEquals(ForestLayout.nearestRow(1e9, 10), 9)
    assertEquals(ForestLayout.nearestRow(0.0, 0), 0)
  }

  test("slot-anchored rebase keeps the anchor row at the same screen Y") {
    // The anchor was at row 12 with a camera offset of 40 world units;
    // the replacement window moved it to row 9 (rows inserted above).
    val scale = 1.25
    val camBefore = Camera(scale, 0.0, 40.0)
    val anchorWorldY = ForestLayout.rowWorldY(12)
    val (_, screenY) = camBefore.screenOf(0.0, anchorWorldY)
    val offsetY = ForestLayout.anchorOffsetFor(screenY, scale, 9)
    val camAfter = Camera(scale, 0.0, offsetY)
    val (_, screenYAfter) = camAfter.screenOf(0.0, ForestLayout.rowWorldY(9))
    assertEqualsDouble(screenYAfter, screenY, 1e-9)
    // Zero scale is refused; negative indices are refused.
    intercept[IllegalArgumentException](ForestLayout.anchorOffsetFor(100.0, 0.0, 0))
    intercept[IllegalArgumentException](ForestLayout.anchorOffsetFor(100.0, 1.0, -1))
  }

  // ------------------------------------------------------------------ treeOrder

  private final case class FixtureNode(
      parent: Option[String], severity: Int, born: Double, folded: Boolean,
  ) extends ForestLayout.M2NodeRecordLike

  test("tree order: severity desc, birth desc, id; folded subtrees excluded") {
    val nodes = Map[String, ForestLayout.M2NodeRecordLike](
      "root-a" -> FixtureNode(None, 0, 10.0, false),
      "root-b" -> FixtureNode(None, 1, 5.0, false),
      "a-child-old" -> FixtureNode(Some("root-a"), 0, 1.0, false),
      "a-child-new" -> FixtureNode(Some("root-a"), 0, 9.0, false),
      "a-child-sev" -> FixtureNode(Some("root-a"), 2, 2.0, false),
      "folded-branch" -> FixtureNode(Some("root-b"), 0, 8.0, true),
      "hidden-under-fold" -> FixtureNode(Some("folded-branch"), 0, 99.0, false),
    )
    val order = ForestLayout.treeOrder(nodes)
    // root-b has higher severity: first. Its folded child is skipped entirely.
    assertEquals(order.head, "root-b")
    assert(!order.contains("hidden-under-fold"))
    assert(order.contains("folded-branch"))
    // root-a next; children by severity desc, then birth desc, then id.
    val aIdx = order.indexOf("root-a")
    assertEquals(order(aIdx + 1), "a-child-sev")   // severity 2
    assertEquals(order(aIdx + 2), "a-child-new")   // birth 9
    assertEquals(order(aIdx + 3), "a-child-old")   // birth 1
    assertEquals(order(1), "folded-branch")        // root-b's unfolded child
    assertEquals(order.last, "a-child-old")
  }

  test("tree order: orphan nodes render at root level, ties break by id") {
    val nodes = Map[String, ForestLayout.M2NodeRecordLike](
      "z-root" -> FixtureNode(None, 0, 1.0, false),
      "a-root" -> FixtureNode(None, 0, 1.0, false),
      "orphan" -> FixtureNode(Some("missing-parent"), 0, 1.0, false),
    )
    val order = ForestLayout.treeOrder(nodes)
    assertEquals(order, List("a-root", "orphan", "z-root"))
  }

  test("in-window new-root viewport filter counts only retained roots ABOVE the visible range, never at the top") {
    val rowIds = (0 until 10).map(i => s"r$i").toSeq // slots 0..9
    // Scrolled so the visible range starts at slot 5 (topWorld=400, viewport 240 => visible 5..9).
    val cam = Camera(1.0, 0.0, -400.0)
    val vp = 240.0
    assertEquals(ForestLayout.visibleRange(cam, vp, rowIds.length).visible.from, 5)
    // Above the visible range (slot < 5): counts.
    assertEquals(ForestLayout.countNewRootsAboveViewport(Set("r2"), rowIds, cam, vp, scrolled = true), 1)
    assertEquals(ForestLayout.countNewRootsAboveViewport(Set("r0", "r4"), rowIds, cam, vp, scrolled = true), 2)
    // Inside/below the visible range: does NOT count.
    assertEquals(ForestLayout.countNewRootsAboveViewport(Set("r5"), rowIds, cam, vp, scrolled = true), 0)
    assertEquals(ForestLayout.countNewRootsAboveViewport(Set("r7"), rowIds, cam, vp, scrolled = true), 0)
    // Absent/deleted id (no slot): never counts.
    assertEquals(ForestLayout.countNewRootsAboveViewport(Set("gone"), rowIds, cam, vp, scrolled = true), 0)
    // At the top (not scrolled): NEVER counts (the top is never compensated).
    assertEquals(ForestLayout.countNewRootsAboveViewport(Set("r0", "r1"), rowIds, Camera(1.0, 0.0, 0.0), vp, scrolled = false), 0)
    // Empty id set: 0.
    assertEquals(ForestLayout.countNewRootsAboveViewport(Set.empty[String], rowIds, cam, vp, scrolled = true), 0)
  }

  test("viewAnchorOf: top visible row + actual app-world Y + bounded ids; empty range falls back to the first row") {
    val ids = (0 until 10).map(i => s"r$i").toSeq // slots 0..9, pitch 80
    // Visible [3, 6): the anchor is r3 at origin 400 + 3*80 = 640; ids bounded to 2.
    val Some((anchorId, appY, vis)) = ForestLayout.viewAnchorOf(ids, 3, 6, 400.0, 80.0, 2)
    assertEquals(anchorId, "r3")
    assertEquals(appY, 640.0)
    assertEquals(vis, List("r3", "r4"))
    // Empty visible range (camera parked past the content): the FIRST row
    // anchors at the origin's own world Y (never crash, never anchor nothing).
    val Some((a2, y2, v2)) = ForestLayout.viewAnchorOf(ids, 10, 10, 400.0, 80.0, 16)
    assertEquals(a2, "r0")
    assertEquals(y2, 400.0)
    assertEquals(v2, Nil)
    // Out-of-range bounds are clamped, never crash.
    val Some((a3, _, v3)) = ForestLayout.viewAnchorOf(ids, -5, 99, 0.0, 80.0, 16)
    assertEquals(a3, "r0")
    assertEquals(v3.length, 10)
    // No rows -> no locator; non-positive pitch -> no locator.
    assertEquals(ForestLayout.viewAnchorOf(Nil, 0, 0, 0.0, 80.0, 16), None)
    assertEquals(ForestLayout.viewAnchorOf(ids, 0, 3, 0.0, 0.0, 16), None)
  }