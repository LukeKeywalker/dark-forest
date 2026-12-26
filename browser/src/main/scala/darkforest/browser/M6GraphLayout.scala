package darkforest.browser

import scala.math.{max, min}

/**
 * M6 graph layout: the recognizable DESKTOP forest — left-to-right depth
 * columns, each parent vertically centered over its children, curved
 * connectors — plus the indented narrow-screen (mobile) mode.
 *
 * Fidelity reference: the ORIGINAL dashboard layout in
 * `darkforest/web/static/js/forest.js` (`draw`/`place`/`connect`/
 * `compareBranches`) and the theme references in `docs/images/themes/forest.png`.
 * The behavior rules come from rewrite plan §4.1 ("Keep the tree
 * recognizable"): child ordering, ancestor context, folds.
 *
 * PURE: no DOM, no GL, no wire. [[M6GraphScene]] converts wire records into
 * [[Node]]s and pushes the resulting geometry into ProgressiveScene; the
 * camera (ForestCameraInput + darkforest.screen.m2.Camera) maps world ->
 * screen exactly as for the M2 row scene.
 *
 * WORLD UNITS AND /zoom: the original SVG scales its whole canvas by the
 * zoom attribute AND divides several metrics by `zoom` (header 32/zoom,
 * tile 44/zoom, label font 14/zoom, touch padding 44/zoom, connector tuck
 * 5/zoom) so their SCREEN size stays constant while stage variants change.
 * The GL camera scales world -> screen exactly like the SVG zoom attribute,
 * so the original /zoom terms are kept VERBATIM: pass the CURRENT camera
 * scale as `zoom` and every heading stays 14 screen px at 70%, the touch
 * targets stay 44 screen px, etc.
 */
object M6GraphLayout:

  // ------------------------------------------------------------------ node input

  /** Structural view of one node the layout needs. [[M6GraphScene]] adapts
   *  the wire record; tests can build fixtures directly. */
  final case class Node(
      id: String,
      parent: Option[String],
      depth: Int,
      born: Double,
      severity: Int,
      state: String,
      badge: String,
      folded: Boolean,
  )

  // ------------------------------------------------------------------ metrics

  /** Card/step/lane metrics, ported from forest.js `draw()` INCLUDING the
   *  original /zoom compensation terms (see the world-units note above). */
  final case class Metrics(
      zoom: Double,
      mobile: Boolean,
      iconOnly: Boolean,
      showDetails: Boolean,
      expanded: Boolean,
      inset: Double,
      indentation: Double,
      width: Double,
      headerHeight: Double,
      tileHeight: Double,
      bodyHeight: Double,
      cardHeight: Double,
      step: Double,
      treeGap: Double,
      foldWidth: Double,
      foldHeight: Double,
      hitWidth: Double,
      hitHeight: Double,
      hitInset: Double,
      extraWidth: Double,
      lane: Double,
      /** Label font size in WORLD units (original: 14/zoom -> 14 screen px). */
      labelSize: Double,
      subSize: Double,
  ):
    /** Card width at a depth (mobile indents, clamped at 3 like the original). */
    def cardWidth(depth: Int): Double =
      if mobile then width - min(depth, 3) * indentation else width

    /** Column X of a card's left edge at `depth`. */
    def columnX(depth: Int): Double =
      if mobile then inset + min(depth, 3) * indentation else inset + depth * lane

  object Metrics:
    /** C-REAL-1: ONE COMPOSITION. The 100% node design is the ONLY design;
     *  every individual-node zoom simply scales it as one composition via
     *  the camera — no icon-only/compact/expanded swaps, no /zoom label
     *  compensation (labels are part of the scaled composition). The stage
     *  flags stay in the case class for source compatibility but are fixed
     *  constants.
     *
     *  M7 CACHE FIX: WORLD GEOMETRY IS ZOOM-INVARIANT. The coarse-pointer
     *  44 SCREEN px fold target is a PICK-time concern (see
     *  [[M6GraphLayout.foldHitFootprint]]), never a layout term: `step`,
     *  `lane`, the baked hit fields and `extraWidth` no longer consume
     *  `zoom` (the parameter/field stay for source compatibility). Card,
     *  world and branch geometry — desktop AND coarse/mobile — is now
     *  stable across zoom ticks, so the bridge can cache it; the effective
     *  fold touch target is adjusted at push/pick time instead. */
    def of(
        zoom: Double,
        mobile: Boolean = false,
        coarsePointer: Boolean = false,
        mobileViewportWidth: Double = 390.0,
    ): Metrics =
      val z = if zoom <= 0 then 1.0 else zoom
      val iconOnly = false
      val showDetails = true
      val expanded = false
      val inset = if mobile then 8.0 else 20.0
      val headerHeight = 32.0
      val tileHeight = 71.0
      val bodyHeight = max(tileHeight, 71.0)
      val cardHeight = headerHeight + bodyHeight + 2.0
      // Zoom-invariant base footprint (the 44/z coarse expansion lives in
      // foldHitFootprint, evaluated at the CURRENT camera zoom).
      val hitWidth = 26.0
      val hitHeight = 52.0
      val hitInset = 0.0
      val foldWidth = 16.0
      val foldHeight = 32.0
      val extraWidth = hitInset + hitWidth - foldWidth
      val step = cardHeight + (if mobile then 11.0 else 17.0)
      val treeGap = if mobile then 32.0 else 48.0
      val indentation = 12.0
      val width =
        if mobile then max(1.0, mobileViewportWidth - inset * 2.0 - 26.0)
        else 300.0
      val lane = width + foldWidth + max(32.0, extraWidth + 4.0)
      Metrics(z, mobile, iconOnly, showDetails, expanded,
        inset, indentation, width, headerHeight, tileHeight, bodyHeight,
        cardHeight, step, treeGap, foldWidth, foldHeight,
        hitWidth, hitHeight, hitInset, extraWidth, lane,
        labelSize = 14.0, subSize = 12.0)

  // ------------------------------------------------------------------ ordering

  /** Original `type(n)`: the id prefix before the first colon. */
  def nodeType(id: String): String =
    val i = id.indexOf(':')
    if i < 0 then id else id.substring(0, i)

  def isCanvasNode(n: Node): Boolean = nodeType(n.id) == "canvas"

  /** Original `health[n.badge]` warnings (state.js). */
  def healthLabel(badge: String): Option[String] = badge match
    case "stale" => Some("Stale connection")
    case "possibly hung" => Some("Possibly stalled")
    case _ => None

  /** Original `priorityRank` (forest.js): failure first, then health
   *  warnings, then waiting/paused, then running, then everything else. */
  def priorityRank(n: Node): Int =
    n.state match
      case "failed" => 0
      case _ if healthLabel(n.badge).isDefined => 1
      case "waiting" | "paused" => 2
      case "running" => 3
      case _ => 4

  /** Original `compareBranches` (forest.js): canvas conversations before
   *  sessions; canvas ordered by START TIME DESC (newest first, ties by id);
   *  sessions by the RESOLVED priority rank (descendant-propagated — see
   *  [[propagatePriority]]), then birth ASC, then id. Deterministic. */
  def compareBranches(a: Node, b: Node, rankOf: String => Int): Int =
    val (ca, cb) = (isCanvasNode(a), isCanvasNode(b))
    if ca != cb then (if ca then -1 else 1)
    else if ca then
      val sa = if a.born.isFinite then a.born else Double.NegativeInfinity
      val sb = if b.born.isFinite then b.born else Double.NegativeInfinity
      val byStart = sb.compare(sa)
      if byStart != 0 then byStart else a.id.compareTo(b.id)
    else
      val byRank = rankOf(a.id).compare(rankOf(b.id))
      if byRank != 0 then byRank
      else
        val byBorn = a.born.compare(b.born)
        if byBorn != 0 then byBorn else a.id.compareTo(b.id)

  /** Ordering with an explicit resolved-rank function (ids break every
   *  tie, so the comparator is a strict total order). */
  def order(rankOf: String => Int): Ordering[Node] =
    Ordering.fromLessThan((a, b) => compareBranches(a, b, rankOf) < 0)

  /**
   * Original `priority` propagation (forest.js): every MATCHED node walks up
   * its ancestor chain and contributes its [[priorityRank]] — an ancestor of
   * a failed run therefore sorts like a failure. `matched` defaults to ALL
   * input nodes when None. Ranks are the MINIMUM (most urgent) over the
   * matched subtree.
   */
  def propagatePriority(
      nodes: List[Node], matched: Option[Set[String]],
  ): Map[String, Int] =
    val byId = nodes.map(n => n.id -> n).toMap
    val priority = scala.collection.mutable.Map.empty[String, Int]
    def consider(id: String, rank: Int): Unit =
      val existing = priority.get(id)
      if existing.isEmpty || rank < existing.get then priority(id) = rank
    for n <- nodes if matched.forall(_.contains(n.id)) do
      val rank = priorityRank(n)
      var cur: Option[Node] = Some(n)
      val seen = scala.collection.mutable.Set.empty[String]
      while cur.isDefined && !seen.contains(cur.get.id) do
        val a = cur.get
        seen += a.id
        consider(a.id, rank)
        cur = a.parent.flatMap(byId.get)
    priority.toMap

  // ------------------------------------------------------------------ geometry

  /** One placed card. `(x, y)` is the card LEFT edge and vertical CENTER
   *  (the original places by center and translates by `-cardHeight/2`). */
  final case class Placed(
      id: String,
      depth: Int,
      x: Double,
      y: Double,
      cardW: Double,
      parentId: Option[String],
      hasChildren: Boolean,
      folded: Boolean,
  )

  /** One parent->child connector. Desktop: cubic Bézier with the original
   *  control points (`C sx+16 py, x-16 y, x y`). Mobile: an orthogonal
   *  polyline `V py+step/2, H px-4, V y, H x` (`bendY`/`turnX` carry the
   *  intermediate corners; unused on desktop). */
  final case class Curve(
      x1: Double, y1: Double, x2: Double, y2: Double,
      mobile: Boolean, bendY: Double, turnX: Double,
      // M7 RESTORE-FOLDS: additive connector fade (interpolation engine
      // drives it per rAF); 1.0 = fully opaque — byte-identical to the
      // accepted baseline.
      alpha: Float = 1.0f,
  )

  /** A laid-out graph: placed cards, connectors and the world content size. */
  final case class Geometry(
      placed: List[Placed],
      curves: List[Curve],
      width: Double,
      height: Double,
  ):
    def byId: Map[String, Placed] = placed.map(p => p.id -> p).toMap

    /** Content bounds for camera pan clamping (minX,maxX,minY,maxY world). */
    def contentBounds: (Double, Double, Double, Double) =
      if placed.isEmpty then (0.0, width, 0.0, height)
      else
        val minX = placed.map(_.x).min
        val maxX = placed.map(p => p.x + p.cardW).max
        val minY = placed.map(_.y).min
        val maxY = placed.map(_.y).max
        (minX, maxX, minY, maxY)

  /** Bézier sample count per connector (bounded: 17 points / 16 segments). */
  val CurveSegments: Int = 16

  /** Sample a connector into polyline points (GL draws LINES between
   *  consecutive samples; the caller emits segment PAIRS). */
  def curvePoints(c: Curve, segments: Int = CurveSegments): List[(Double, Double)] =
    if c.mobile then mobilePolyline(c)
    else
      val c1x = c.x1 + 16.0
      val c1y = c.y1
      val c2x = c.x2 - 16.0
      val c2y = c.y2
      (0 to segments).toList.map { i =>
        val t = i.toDouble / segments.toDouble
        val u = 1.0 - t
        val x = u * u * u * c.x1 + 3 * u * u * t * c1x + 3 * u * t * t * c2x + t * t * t * c.x2
        val y = u * u * u * c.y1 + 3 * u * u * t * c1y + 3 * u * t * t * c2y + t * t * t * c.y2
        (x, y)
      }

  private def mobilePolyline(c: Curve): List[(Double, Double)] =
    // M sx py  V bendY  H turnX  V y2  H x2   (forest.js mobile connect())
    List((c.x1, c.y1), (c.x1, c.bendY), (c.turnX, c.bendY),
      (c.turnX, c.y2), (c.x2, c.y2))

  /** Flat segment list ((x1,y1,x2,y2) per segment) for a GL line buffer. */
  def curveSegments(c: Curve): List[(Double, Double, Double, Double)] =
    val pts = curvePoints(c)
    pts.sliding(2).collect { case List(a, b) => (a._1, a._2, b._1, b._2) }.toList

  // ------------------------------------------------------------------ placement

  /**
   * The original layout (forest.js `place` + relaxation), desktop and
   * mobile:
   *  - roots sorted by [[compareBranches]] with the DESCENDANT-PROPAGATED
   *    ranks (`priority`), separated by `treeGap`;
   *  - a node WITH visible children sits at the MIDPOINT of its children's
   *    centers (recursively placed first); a leaf takes the next row slot;
   *  - each subtree owns a disjoint row interval; afterwards each level
   *    relaxes toward its PRIOR position (`previousY`, the retained
   *    geometry) inside that interval, keeping neighbors `step - 6` apart —
   *    fold/unfold animates from the retained positions instead of jumping;
   *  - folded subtrees are skipped BUT the folded node keeps its fold
   *    control (the children may be filtered out of the window entirely);
   *  - a node whose parent is absent from the input renders at root level.
   * `topInset` offsets the first row (the app may reserve a planner strip).
   */
  def layout(
      nodes: List[Node],
      m: Metrics,
      previousY: Map[String, Double] = Map.empty,
      topInset: Double = 0.0,
      priority: Map[String, Int] = Map.empty,
  ): Geometry =
    val byId = nodes.map(n => n.id -> n).toMap
    val childrenOf = scala.collection.mutable.Map.empty[String, List[String]]
    for n <- nodes do
      n.parent.foreach { p =>
        if byId.contains(p) then
          childrenOf.update(p, childrenOf.getOrElse(p, Nil) :+ n.id)
      }
    val rankOf: String => Int =
      id => priority.getOrElse(id, byId.get(id).fold(4)(priorityRank))
    val ord = order(rankOf)
    def sortedChildren(id: String): List[Node] =
      childrenOf.getOrElse(id, Nil).map(byId).sorted(ord)

    val roots = nodes
      .filter(n => n.parent.forall(p => !byId.contains(p)))
      .sorted(ord)

    // Placement cursor in ROW units (the original counts rows, then adds
    // gaps as fractional rows).
    var next = 0.0
    val pts = scala.collection.mutable.Map.empty[String, (Double, Double, Int)]
    val bounds = scala.collection.mutable.Map.empty[String, (Double, Double)]
    val levels = scala.collection.mutable.Map.empty[Int, List[String]]

    def place(n: Node, depth: Int): Double =
      val start = next
      val kids = if n.folded then Nil else sortedChildren(n.id)
      var y = 0.0
      if m.mobile then
        // Narrow-screen indented mode: every node takes its own row; depth
        // indents the column.
        y = m.step * next + m.step / 2
        next += 1
        pts(n.id) = (m.columnX(depth), y, depth)
        for k <- kids do place(k, depth + 1)
        y
      else
        if kids.nonEmpty then
          val ys = kids.map(k => place(k, depth + 1))
          y = (ys.head + ys.last) / 2
        else
          y = m.step * next + m.step / 2
          next += 1
        bounds(n.id) = (
          start * m.step + m.step / 2 - 3,
          max(start, next - 1) * m.step + m.step / 2 + 3)
        levels(depth) = levels.getOrElse(depth, Nil) :+ n.id
        pts(n.id) = (m.columnX(depth), y, depth)
        y

    for root <- roots do
      if next > 0 then next += m.treeGap / m.step
      place(root, 0)

    // Per-level relaxation toward the prior position inside each subtree's
    // row interval (desktop only; mobile rows are already disjoint).
    if !m.mobile then
      for depth <- levels.keys.toList.sorted do
        var prev = Double.NegativeInfinity
        for id <- levels(depth) do
          val (x, y, d) = pts(id)
          val (lo, hi) = bounds(id)
          val target = previousY.getOrElse(id, y)
          val relaxed = min(hi, max(lo, max(prev + m.step - 6, y * 0.8 + target * 0.2)))
          pts(id) = (x, relaxed, d)
          prev = relaxed

    // Shift everything below the top inset.
    if topInset != 0.0 then
      for (id, (x, y, d)) <- pts do pts(id) = (x, y + topInset, d)

    val placed = pts.toList.map { case (id, (x, y, depth)) =>
      val n = byId(id)
      Placed(id, depth, x, y, m.cardWidth(depth),
        // The fold control stays present for a FOLDED node even when its
        // children are not in the window at all (original: branchIds from
        // the visible set, plus the fold must remain toggleable).
        n.parent.filter(byId.contains),
        childrenOf.contains(id) || n.folded, n.folded)
    }

    val curves = placed.flatMap { p =>
      p.parentId.flatMap(pid => pts.get(pid)).map { case (px, py, pdepth) =>
        // Tuck the connector five WORLD units under the fold at every zoom
        // (C-REAL-1 single composition: the fold quad is world-sized, so
        // the tuck must be too — 5/zoom would misalign off 100%).
        val sourceX = px + m.cardWidth(pdepth) + m.foldWidth - 5.0
        Curve(sourceX, py, p.x, p.y, m.mobile,
          bendY = py + m.step / 2, turnX = px - 4.0)
      }
    }

    val maxDepth = if placed.isEmpty then 0 else placed.map(_.depth).max
    val contentWidth =
      if placed.isEmpty then 350.0
      else m.width + m.inset * 2 + m.foldWidth + m.extraWidth + m.lane * maxDepth
    val contentHeight =
      topInset + (if placed.isEmpty then 50.0 else next * m.step)

    Geometry(placed, curves, contentWidth, contentHeight)

  /** Anchor compensation: the world delta a retained node moved between two
   *  layouts (fold/unfold/reorder). The app feeds this to the camera so the
   *  anchor keeps its screen position (ForestCameraInput.shiftContent for
   *  vertical; the horizontal offset uses the same delta's X). */
  def anchorDelta(before: Geometry, after: Geometry, anchorId: String): Option[(Double, Double)] =
    val b = before.byId.get(anchorId)
    val a = after.byId.get(anchorId)
    for bb <- b; aa <- a yield (aa.x - bb.x, aa.y - bb.y)

  // ------------------------------------------------------------------ fold hit (M7)

  /** The coarse-pointer fold tap target in SCREEN pixels (the original's
   *  44px a11y footprint). */
  val FoldTouchTargetScreen: Double = 44.0

  /** Zoom quantization for the coarse fold-hit footprint: increments finer
   *  than this bucket never move the effective target by more than ~2 screen
   *  px, so the bridge can skip re-pushes for small zoom ticks. */
  val FoldHitZoomBucket: Double = 0.02

  /** The bucket key of `zoom` for the coarse fold-hit footprint (1.0 for
   *  non-positive zoom). PURE. */
  def foldHitBucket(zoom: Double): Double =
    if zoom <= 0 then 1.0
    else math.round(zoom / FoldHitZoomBucket) * FoldHitZoomBucket

  /**
   * The EFFECTIVE fold touch footprint at the CURRENT camera zoom, in
   * FoldQuad hit-offset convention (`hitX`/`hitY` offsets from the fold
   * quad origin, `hitW`/`hitH` world sizes — identical field semantics to
   * the baked base fields). PURE; consumed by the bridge at push/pick time
   * (NEVER baked into layout geometry), so geometry stays zoom-invariant
   * while the coarse target survives zoom ticks.
   *
   * HONEST BOUNDS:
   *  - fine pointer, zoom >= 1 or non-positive zoom: the base footprint,
   *    byte-identical to the REAL baked fields;
   *  - the fold ORIGIN is the card's RIGHT edge, so the footprint grows
   *    RIGHTWARD from it only (`hitX` is always 0): desktop span = the
   *    free lane gap `lane - width` (foldWidth + the 32 gap to the next
   *    column's card left edge); mobile span = 26 (the reserved edge
   *    margin right of the last card column) so it never rides the
   *    viewport edge. `hitW` = min(span, max(base hitWidth, 44/zoom)) —
   *    it can never overlap a card pick rect and always contains the
   *    fold triangle (16 wide);
   *  - vertical: the base height, or the 44/zoom world target when larger
   *    within ONE ROW INTERVAL (`step`) — never reaching a neighbouring
   *    row's cards or folds (fold-first picking cannot steal a row pick).
   *
   * On the REAL zoom ladder (40%+) the vertical target stays at the full
   * 44 screen px; below ~36% zoom the row clamp honestly caps it smaller
   *  rather than stealing neighbouring rows.
   */
  def foldHitFootprint(
      m: Metrics, zoom: Double, coarsePointer: Boolean,
  ): (Double, Double, Double, Double) =
    if !coarsePointer || zoom <= 0.0 || zoom >= 1.0 then
      (m.hitInset, (m.foldHeight - m.hitHeight) / 2.0, m.hitWidth, m.hitHeight)
    else
      val target = FoldTouchTargetScreen / zoom
      val spanRight = if m.mobile then 26.0 else m.lane - m.width
      val hitW = min(spanRight, max(m.hitWidth, target))
      val hitH = max(m.hitHeight, min(target, m.step))
      (0.0, (m.foldHeight - hitH) / 2.0, hitW, hitH)
end M6GraphLayout