package darkforest.screen.m2

/**
 * Pure row layout for the progressive forest (rewrite plan §4.1–§4.2):
 * ordered rows, deterministic world positions, viewport ranges and overscan.
 *
 * Ordering follows the characterization rules: branch severity desc, then
 * birth desc, then id (the caller supplies the already-ordered list; the
 * layout only maps index -> world geometry). No DOM, no wire.
 */
object ForestLayout:

  /** World row height at scale 1 (CSS-pixel-like units). */
  val RowHeight: Double = 72.0
  val RowGap: Double = 8.0
  /** Indent per depth level (indented narrow-screen mode). */
  val IndentPerDepth: Double = 24.0
  val CardWidth: Double = 640.0
  /** Overscan: rows kept just outside the viewport (prefetch bands). */
  val OverscanRows: Int = 12

  /** World Y of row `index` (top of the card). */
  def rowWorldY(index: Int): Double =
    require(index >= 0, s"negative row index: $index")
    index.toDouble * (RowHeight + RowGap)

  /** World X of a card at `depth` (indent). */
  def indentX(depth: Int): Double =
    require(depth >= 0, s"negative depth: $depth")
    depth.toDouble * IndentPerDepth

  /** Total content height for `count` rows. */
  def contentHeight(count: Int): Double =
    if count <= 0 then 0.0 else rowWorldY(count - 1) + RowHeight

  /**
   * The half-open row range [from, until) intersecting the viewport, plus the
   * overscan ranges above and below within [[OverscanRows]] (prefetch bands,
   * biased by the caller toward motion). All indices are clamped to
   * [0, count].
   */
  final case class Range(from: Int, until: Int)

  final case class Visible(
      visible: Range,
      overscanAbove: Range,
      overscanBelow: Range,
  )

  def visibleRange(
      camera: Camera, viewportHeight: Double, count: Int,
  ): Visible =
    require(viewportHeight > 0, s"non-positive viewport: $viewportHeight")
    val topWorld = -camera.offsetY // world Y at screen 0
    val bottomWorld = topWorld + viewportHeight / camera.scale
    val first = math.max(0, math.floor(topWorld / (RowHeight + RowGap)).toInt)
    val last = math.min(count, math.ceil(bottomWorld / (RowHeight + RowGap)).toInt + 1)
    val visible = Range(first, math.max(first, last))
    val above = Range(math.max(0, first - OverscanRows), first)
    val below = Range(last, math.min(count, last + OverscanRows))
    Visible(visible, above, below)

  /** In-window new-root viewport filter (browser/m2-contract.md, Fix 1): count
   *  the ids of newly arrived ROOTS that are RETAINED (present in
   *  `rowIdAtSlot`, i.e. a real slot >= 0) AND lie ABOVE the visible slot
   *  range (`slot < visible.from`). `scrolled == false` (pinned at the top)
   *  NEVER counts — the top must stay put and never be compensated; a
   *  deleted/absent id (no slot) never counts. This is DISJOINT from the
   *  server's offscreen `NewRoots` probe (which counts only roots OUTSIDE the
   *  extended page): in-window roots landing above the viewport are owned by
   *  the browser. Pure: no DOM, no wire. */
  def countNewRootsAboveViewport(
      newRootIds: Set[String],
      rowIdAtSlot: Seq[String],
      camera: Camera,
      viewportHeight: Double,
      scrolled: Boolean,
  ): Int =
    if !scrolled || newRootIds.isEmpty then 0
    else
      val range = visibleRange(camera, viewportHeight, rowIdAtSlot.length)
      newRootIds.count { id =>
        val slot = rowIdAtSlot.indexWhere(_ == id)
        slot >= 0 && slot < range.visible.from
      }

  /** Bounded visible locator (browser/m2-contract.md §6; UiState v5): the
   *  top-most VISIBLE row id (fallback: the FIRST retained row when the
   *  visible range is empty — a parked camera past the content must still
   *  anchor SOMETHING), its ACTUAL app-world Y (`windowOriginY + slot·pitch`),
   *  and at most `maxIds` visible stable ids. IDs + numbers ONLY — never
   *  rows, no DOM, no wire. Pure. */
  def viewAnchorOf(
      rowIds: Seq[String],
      from: Int,
      until: Int,
      windowOriginY: Double,
      pitch: Double,
      maxIds: Int,
  ): Option[(String, Double, List[String])] =
    if rowIds.isEmpty || pitch <= 0 then None
    else
      val lo = math.max(0, math.min(from, rowIds.length))
      val hi = math.max(lo, math.min(until, rowIds.length))
      val slot = if lo < hi then lo else 0
      Some((rowIds(slot), windowOriginY + slot.toDouble * pitch,
        rowIds.slice(lo, hi).take(math.max(0, maxIds)).toList))

  /**
   * Anchor compensation for content inserted above the viewport: when `k`
   * rows are inserted at the top, the retained anchor row index shifts by k
   * and the camera offset must shift by -k * (RowHeight + RowGap) world units
   * so the same card keeps its screen position (the ≤2 px drift budget is
   * DOM rounding on top of this exact compensation).
   */
  def shiftedOffsetFor(camera: Camera, insertedRows: Int): Double =
    camera.offsetY - insertedRows.toDouble * (RowHeight + RowGap)

  /** Nearest visible row index to a world Y (anchor-lost fallback). */
  def nearestRow(worldY: Double, count: Int): Int =
    if count <= 0 then 0
    else math.max(0, math.min(count - 1, math.round(worldY / (RowHeight + RowGap)).toInt))

  /**
   * Slot-anchored rebase: the camera offset that keeps the retained anchor
   * row at the SAME screen position after the replacement window arrives and
   * the anchor's row index changed (rows inserted/removed above). `screenY`
   * is where the anchor was on screen when the watch was sent; exact in the
   * pure model (the ≤2 px e2e budget is DOM rounding on top).
   */
  def anchorOffsetFor(anchorScreenY: Double, scale: Double, rowIndex: Int): Double =
    require(scale > 0, s"non-positive scale: $scale")
    require(rowIndex >= 0, s"negative row index: $rowIndex")
    anchorScreenY / scale - rowWorldY(rowIndex)

  /**
   * Tree order for rendering (rewrite plan §4.1): roots sorted by branch
   * severity desc, then birth desc, then id; children under each parent in
   * the same order; folded subtrees are skipped (their fold state hides the
   * subtree but the fold control itself stays reachable via the parent row).
   * Cycles cannot form (the server serializes topology changes); a node whose
   * parent is absent renders at the root level.
   */
  def treeOrder(nodes: Map[String, M2NodeRecordLike]): List[String] =
    val childrenOf = scala.collection.mutable.Map.empty[String, List[String]]
    val roots = scala.collection.mutable.ListBuffer.empty[String]
    for ((id, n) <- nodes)
      n.parent match
        case Some(p) if nodes.contains(p) =>
          childrenOf.update(p, childrenOf.getOrElse(p, Nil) :+ id)
        case _ => roots += id
    val order = Ordering.by[(String, M2NodeRecordLike), (Int, Double, String)] { case (id, n) =>
      (-n.severity, -n.born, id)
    }
    def sortedChildren(id: String): List[String] =
      childrenOf.getOrElse(id, Nil).map(c => (c, nodes(c))).sorted(order).map(_._1)
    val out = scala.collection.mutable.ListBuffer.empty[String]
    def visit(id: String, depth: Int): Unit =
      out += id
      if !nodes(id).folded then
        for (child <- sortedChildren(id)) visit(child, depth + 1)
    for (root <- roots.map(r => (r, nodes(r))).sorted(order)) visit(root._1, 0)
    out.toList

  /** Structural view of a node needed by [[treeOrder]] (the wire DTO and any
   *  test fixture satisfy it). */
  trait M2NodeRecordLike:
    def parent: Option[String]
    def severity: Int
    def born: Double
    def folded: Boolean