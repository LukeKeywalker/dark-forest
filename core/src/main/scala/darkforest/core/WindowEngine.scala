package darkforest.core

import scala.collection.mutable

/**
 * The single window implementation shared by every interpreter (plan §3: "Execute reads as
 * collection operations in memory and parameterized, indexed queries in PostgreSQL" — the
 * ordering, predicate, fold, anchor and budget rules live HERE once; interpreters supply an
 * indexed [[WindowSource]]).
 *
 * Boundedness: row lookup never materializes the whole forest. Anchor ranks are computed with
 * memoized per-subtree spans (seek across roots, skip nonintersecting subtrees) and rows are
 * reached by span descent. Stores may seed the memo tables from a bounded cache keyed by
 * (plan, head) and harvest them afterwards.
 */
trait WindowSource:

  /** Roots in [[ReadPolicy.rootBefore]] order, `hidden`/`status`/`archived` resolved by the store. */
  def roots(workspaceScope: Option[WorkspaceId]): List[TreeNode]

  /** Children of a node in [[ReadPolicy.childBefore]] order. */
  def children(parent: TreeNode): List[TreeNode]

  /** Ancestor chain of a node, root first, EXCLUDING the node itself. */
  def path(node: TreeNode): List[TreeNode]

  def nodeById(id: NodeId): Option[TreeNode]

  /** Live claim view of a Root node (the conversations row is the sole claim authority). */
  def claimOf(root: TreeNode): (Ownership, Long)

  /** Max source time over the node's subtree events (0 when none). */
  def latestActivity(node: TreeNode): Long

  /** Positional memory of a removed node (deterministic neighbor fallback). */
  def grave(id: NodeId): Option[NodeGrave]

final class WindowEngine(
    val source: WindowSource,
    val forestId: ForestId,
    val request: WindowRequest,
    seedSpans: Map[NodeId, Int] = Map.empty,
    seedEligible: Map[NodeId, Boolean] = Map.empty,
    /**
     * M4-I1: the per-row public label derivation for the view filter (store-supplied: the
     * memory interpreter folds the staged ingest record; the DEFAULT derives from the node's
     * public lifecycle alone — no ingest record). Called only for an ACTIVE view.
     */
    viewLabels: TreeNode => ViewFilter.Labels =
      (n: TreeNode) => ViewFilter.labelsOf(None, n.kind, n.status),
    /**
     * M4-I1: the ONE trusted "now" (Unix seconds) of this window sweep, shared by the time
     * predicate and the caller's enrichment. `None` = a fresh system reading here at engine
     * construction (never a client-supplied clock; the store injects its own reading so the
     * page and the sweep share ONE clock).
     */
    injectedNowSeconds: Option[Double] = None,
):
  ReadPolicy.validateWindow(request)

  private val folds: Set[NodeId] = request.folds.toSet
  private val spanMemo: mutable.Map[NodeId, Int] = mutable.Map.from(seedSpans)
  private val eligibleMemo: mutable.Map[NodeId, Boolean] = mutable.Map.from(seedEligible)
  private val vdcMemo: mutable.Map[NodeId, Int] = mutable.Map.empty
  private val pathMemo: mutable.Map[NodeId, List[TreeNode]] = mutable.Map.empty
  /** One root enumeration per window (index-ordered in SQL; cached per plan+head by stores). */
  private lazy val rootList: List[TreeNode] = source.roots(request.workspaceScope)

  /** M4-I1: the single sweep clock — resolved ONCE per engine so every row of one window
   *  shares the same "now" (a rolling time filter can never see two clocks inside a page). */
  private val nowSeconds: Double =
    injectedNowSeconds.getOrElse(System.currentTimeMillis() / 1000.0)

  /** Harvested memo tables so a store can cache them under (planHash, head). */
  def memos: (Map[NodeId, Int], Map[NodeId, Boolean]) =
    (spanMemo.toMap, eligibleMemo.toMap)

  // ---- structural helpers --------------------------------------------------

  private def pathOf(n: TreeNode): List[TreeNode] =
    pathMemo.getOrElseUpdate(n.id, source.path(n))

  private def depthOf(n: TreeNode): Int = pathOf(n).length

  private def foldedOut(n: TreeNode): Boolean =
    pathOf(n).exists(p => folds.contains(p.id))

  private def chainVisible(n: TreeNode): Boolean =
    !n.hidden && pathOf(n).forall(p => !p.hidden)

  private def claimOf(n: TreeNode): (Ownership, Long) =
    if n.kind == NodeKind.Root then source.claimOf(n) else (Ownership.Unowned, 0L)

  /** A node is a ROW iff it is STRUCTURALLY eligible (visible, in the depth range,
   *  predicate-matching, not fold-hidden) AND passes the row-membership rule: under an ACTIVE
   *  view (M4-I1/I2) a row is a VIEW HIT or a CONTEXT ANCESTOR of one — the wire record carries
   *  no ancestor ids, so ancestor context rides the row set itself (hits are never orphaned and
   *  DFS order/ranks/counts stay consistent). Under an absent/default view the membership rule
   *  is the unchanged fast path `true` (M2 behavior byte-identical). */
  def eligible(n: TreeNode): Boolean =
    eligibleMemo.getOrElseUpdate(n.id, structuralEligible(n) && viewRowPasses(n))

  private def structuralEligible(n: TreeNode): Boolean =
    chainVisible(n) &&
      depthOf(n) >= request.minDepth &&
      request.maxDepth.forall(_ >= depthOf(n)) &&
      !foldedOut(n) && {
        val (owner, _) = claimOf(n)
        ReadPolicy.matchesPredicates(n.status, n.archived, owner, request.predicates)
      }

  private def viewActive: Boolean = request.view.exists(v => !v.isDefault)

  /** M4-I2 row membership under an active view: the node itself matches, OR some node in its
   *  subtree is a hit — then it is a CONTEXT ANCESTOR ROW (DFS keeps hits from being orphans
   *  even though the wire record carries no ancestor ids). */
  private def viewRowPasses(n: TreeNode): Boolean =
    if !viewActive then true else viewMatches(n) || hasHitDescendant(n)

  /**
   * M4-I1: the server-side view predicate over the row's PUBLIC labels (ViewFilter is the
   * shared semantics; the store supplies the ingest-backed label derivation). The time and
   * unclaimed facts resolve through the OWNING ROOT (root start birth; root claim owner),
   * mirroring the legacy owner-born/parent-chain rules. A non-matching ancestor of a hit is a
   * CONTEXT ROW (M4-I2): `viewRowPasses` admits it into the row set (the wire record carries no
   * ancestor ids), so it is a row in its own right — `ancestorIds`/`edgeClipped` drop it
   * automatically because it IS in the row set.
   */
  private def viewMatches(n: TreeNode): Boolean =
    request.view match
      case Some(v) if !v.isDefault =>
        val root = pathOf(n).headOption.getOrElse(n)
        val (owner, _) = claimOf(root)
        val labels = viewLabels(n)
        ViewFilter.matches(
          ViewFilter.Facts(
            id = n.id.value,
            conversationId = n.conversationId.value,
            workspaceId = n.workspaceId.value,
            typeLabel = ViewFilter.typeLabel(n.kind),
            statusLabel = ViewFilter.statusLabel(n.status),
            outcome = labels.outcome,
            activity = labels.activity,
            rootBirthSeconds = ViewFilter.rootBirthSeconds(root.birth),
            rootUnclaimed = owner == Ownership.Unowned,
          ),
          v,
          nowSeconds,
        )
      case _ => true

  // ---- M4-I2 context membership: ONE memoized bottom-up pass over the authorized tree ----
  // The reference interpreter's bounded cost: each node's "has a hit in its subtree" bit is
  // computed at most ONCE per window (O(authorized forest) total, no per-node subtree re-walk,
  // no N+1). PostgreSQL mirrors the SAME membership with an index-range subtree EXISTS
  // (m4-filters.md §4) — never a whole-forest load.

  private val hitDescMemo: mutable.Map[NodeId, Boolean] = mutable.Map.empty

  /** True iff some node in `n`'s subtree (STRICT descendants only) is a hit. */
  private def hasHitDescendant(n: TreeNode): Boolean =
    hitDescMemo.getOrElseUpdate(n.id, source.children(n).exists(isHitNodeOrDesc))

  /** A hit, or an ancestor of one. Pruned: hidden and fold-hidden subtrees contain NO hits
   *  (both properties are hereditary down the tree), so they can never make an ancestor a
   *  context row — the recursion stops there. */
  private def isHitNodeOrDesc(n: TreeNode): Boolean =
    if !chainVisible(n) || foldedOut(n) then false
    else isHit(n) || hasHitDescendant(n)

  private def isHit(n: TreeNode): Boolean = structuralEligible(n) && viewMatches(n)

  /** Number of eligible rows in the node's subtree (the node itself included). */
  def span(n: TreeNode): Int =
    spanMemo.getOrElseUpdate(n.id,
      if n.hidden || foldedOut(n) then 0
      else
        val own = if eligible(n) then 1 else 0
        own + source.children(n).map(span).sum)

  /**
   * Authorized VISIBLE descendant count (hidden-aware; grants are already folded into the
   * store-provided children view). Deliberately NOT per-view fold/predicate filtered: it is the
   * structural aggregate the zoom bands and cluster expansion report, identical across views.
   */
  private def authorizedDescendants(n: TreeNode): Int =
    vdcMemo.getOrElseUpdate(n.id,
      if n.hidden then 0
      else source.children(n).map(c => if c.hidden then 0 else 1 + authorizedDescendants(c)).sum)

  // ---- ranking (rows strictly before a position; spans make this bounded) ----

  private def spansBeforeSiblings(n: TreeNode): Int =
    pathOf(n).lastOption match
      case None =>
        // A root's "siblings" are the other roots: spans of ALL preceding roots. NOT filtered
        // by eligible(r): a predicate-mismatched (or depth-filtered) root still contributes the
        // spans of its matching descendants, which precede this root's subtree in DFS row order
        // — filtering them here would desync rankNode from totalRows/rowAt. Hidden/folded roots
        // contribute 0 via span() itself (the hidden/fold rules stay there).
        rootList
          .filter(r => ReadPolicy.rootBefore(r, n))
          .map(span)
          .sum
      case Some(p) =>
        val sibs = source.children(p)
        val idx = sibs.indexWhere(_.id == n.id)
        if idx < 0 then 0 else sibs.take(idx).map(span).sum

  /** Rows strictly before the node's DFS slot (ancestors' rows + preceding sibling spans). */
  def rankNode(n: TreeNode): Long =
    val path = pathOf(n) // root .. parent(n)
    var r = 0L
    path.foreach(p => if eligible(p) then r += 1)
    path.foreach(p => r += spansBeforeSiblings(p))
    r += spansBeforeSiblings(n)
    r.toLong

  private def rootsSpanBeforeRootKey(birth: Long, id: String): Int =
    // ALL preceding roots (see spansBeforeSiblings): a preceding predicate-mismatched root's
    // matching descendants precede this key's slot in DFS row order.
    rootList
      .filter(r => ReadPolicy.rootKeyBefore(r.birth, r.id.value, birth, id))
      .map(span)
      .sum

  private def childSpansBeforeGrave(parent: TreeNode, g: NodeGrave): Int =
    source.children(parent)
      .filter(c =>
        ReadPolicy.childKeyBefore(c.severity, c.birth, c.id.value, g.severity, g.birth, g.id.value))
      .map(span)
      .sum

  /**
   * Rank of a removed anchor's would-be slot, reconstructed from graves. Invariant: a missing
   * parent implies the whole subtree is missing (removeNode takes the subtree; addNode validates
   * its parent), so rows before a grave whose parent is itself a grave equal the rows before
   * that parent's slot.
   */
  def graveRank(g: NodeGrave): Long =
    def loop(gg: NodeGrave): Long =
      gg.parentId match
        case None => rootsSpanBeforeRootKey(gg.birth, gg.id.value).toLong
        case Some(pid) =>
          source.nodeById(pid) match
            case Some(p) =>
              rankNode(p) + (if eligible(p) then 1 else 0) + childSpansBeforeGrave(p, gg).toLong
            case None =>
              source.grave(pid) match
                case Some(pg) => loop(pg)
                // Defensive: parent vanished without a grave record — degrade deterministically
                // to a root-level key comparison rather than guessing a position.
                case None => rootsSpanBeforeRootKey(gg.birth, gg.id.value).toLong
    loop(g)

  // ---- row access by index (span descent; no full materialization) ----

  private def totalRows: Int = rootList.map(span).sum

  private def descend(n: TreeNode, i: Int): TreeNode =
    // i is relative to n's row sequence; every slot maps to an eligible node.
    if eligible(n) && i == 0 then n
    else
      var rest = if eligible(n) then i - 1 else i
      val it = source.children(n).iterator
      while it.hasNext do
        val c = it.next()
        val s = span(c)
        if rest < s then return descend(c, rest)
        rest -= s
      throw new IllegalStateException(s"row index $i outside span of ${n.id.value}")

  private def rowAt(global: Int): Option[TreeNode] =
    if global < 0 || global >= totalRows then None
    else
      var rest = global
      val it = rootList.iterator
      while it.hasNext do
        val r = it.next()
        val s = span(r)
        if rest < s then return Some(descend(r, rest))
        rest -= s
      None

  // ---- the window itself ---------------------------------------------------

  /** Budget adjustment: cap total rows at maxRows, shrinking the non-primary side first. */
  private def budgets(): (Int, Int) = ReadPolicy.windowBudgets(request)

  def plan(head: Long): WindowPage =
    if request.detail == WindowDetail.Aggregate then planAggregate(head)
    else planRegular(head)

  /** Newest root that is a ROW of this window: hidden roots stay excluded on every path, and
   *  under an ACTIVE view the root must itself be a row (a hit, or a context ancestor of one) —
   *  topRoot never points at a root the view excluded (M4-I2), and it never discloses a hidden
   *  root's position (no hidden counts ride it). */
  private def topRootId: Option[NodeId] =
    rootList.find(r => !r.hidden && (!viewActive || eligible(r))).map(_.id)

  private def planHead(head: Long): String =
    // M4-I1: the SCOPED hash — an active view's membership is part of the plan identity, so a
    // filter read never compares (or caches) under the unfiltered structural plan key.
    ReadPolicy.scopedPlanHash(forestId, request)

  /**
   * Aggregate (far-zoom) detail: ROOTS ONLY with real authorized descendantCount/latestActivity,
   * no child rows. A Run anchor maps to its nearest Root ("cluster expands to real members" is
   * the caller's follow-up full-detail window); a removed anchor maps through its grave chain.
   */
  private def planAggregate(head: Long): WindowPage =
    val (before, after) = budgets()
    val eligibleRoots = rootList.filter(eligible)
    val anchorRootId: Option[NodeId] = request.anchor.flatMap { id =>
      source.nodeById(id) match
        case Some(n) => Some(pathOf(n).headOption.getOrElse(n).id)
        case None =>
          source.grave(id).flatMap { g =>
            @annotation.tailrec
            def up(gg: NodeGrave): NodeId =
              if gg.kind == NodeKind.Root then gg.id
              else gg.parentId.flatMap(source.grave) match
                case Some(pg) => up(pg)
                case None     => gg.id // defensive: degrade to the grave's own id
            Some(up(g))
          }
    }
    // Rank of the anchor root among eligible roots (root-level key comparison; exact).
    val rank: Long = anchorRootId.flatMap(source.nodeById) match
      case Some(r) => eligibleRoots.count(x => ReadPolicy.rootBefore(x, r)).toLong
      case None =>
        anchorRootId match
          case Some(rid) =>
            source.grave(rid).map(g =>
              eligibleRoots.count(x =>
                ReadPolicy.rootKeyBefore(x.birth, x.id.value, g.birth, g.id.value)).toLong
            ).getOrElse(0L)
          case None => 0L
    val center = rank + request.anchorOffset.toLong
    val lo = math.max(0L, center - before.toLong)
    val hi = math.min(eligibleRoots.length.toLong, center + after.toLong + 1L)
    val rows = eligibleRoots.slice(lo.toInt, hi.toInt)
    val rowIds = rows.map(_.id).toSet
    val anchorHit = anchorRootId.exists(id => rowIds.contains(id))
    // Nearest eligible root around the anchor position, mirroring planRegular's neighbor rules:
    // eligible-but-outside -> nearest slice edge; not a row -> slot-adjacent (preceding first).
    val anchorRootEligible: Boolean =
      anchorRootId.exists(id => source.nodeById(id).exists(eligible))
    val anchorNeighbor: Option[NodeId] =
      if anchorHit || anchorRootId.isEmpty then None
      else if anchorRootEligible then
        if rank < lo then eligibleRoots.lift((lo - 1).toInt).map(_.id)
        else eligibleRoots.lift(hi.toInt).map(_.id).orElse(eligibleRoots.lift((hi - 1).toInt).map(_.id))
      else eligibleRoots.lift((rank - 1).toInt).map(_.id)
        .orElse(eligibleRoots.lift(rank.toInt).map(_.id))
    WindowPage(
      forestId = forestId,
      planHash = planHead(head),
      nodes = rows.map(toWindowNode(_, rowIds)),
      anchorHit = anchorHit,
      anchorNeighbor = anchorNeighbor,
      hasMoreBefore = lo > 0,
      hasMoreAfter = hi < eligibleRoots.length.toLong,
      head = head,
      topRoot = topRootId,
    )

  private def planRegular(head: Long): WindowPage =
    val (before, after) = budgets()
    val anchorId = request.anchor

    // Position and hit status of the anchor.
    val rank: Long =
      anchorId.flatMap(source.nodeById) match
        case Some(n) => rankNode(n)
        case None =>
          anchorId.flatMap(source.grave) match
            case Some(g) => graveRank(g)
            case None    => 0L // never-seen anchor: deterministic window start

    val center: Long = rank.toLong + request.anchorOffset.toLong
    val lo = math.max(0L, center - before.toLong)
    val hiExclusive = math.min(totalRows.toLong, center + after.toLong + 1L)

    val rows: List[TreeNode] =
      (lo.toInt until hiExclusive.toInt).flatMap(i => rowAt(i)).toList

    val rowIds = rows.map(_.id).toSet

    // anchorHit: the anchor is itself a row of THIS page.
    val anchorHit: Boolean =
      anchorId.exists(id => source.nodeById(id).exists(eligible) && rowIds.contains(id))

    // Deterministic nearest visible neighbor when the anchor is not a row of this page:
    //  - present but eligible yet outside the slice: the row at the nearest slice edge;
    //  - filtered/folded/hidden or removed: the row adjacent to the anchor's DFS slot
    //    (preceding row preferred, then following).
    val anchorNeighbor: Option[NodeId] =
      if anchorHit || anchorId.isEmpty then None
      else if anchorId.exists(id => source.nodeById(id).exists(eligible)) then
        if rank < lo then rowAt((lo - 1).toInt).map(_.id)
        else rowAt(hiExclusive.toInt).map(_.id).orElse(rowAt((hiExclusive - 1).toInt).map(_.id))
      else
        rowAt((rank - 1).toInt).map(_.id).orElse(rowAt(rank.toInt).map(_.id))

    val nodes = rows.map(toWindowNode(_, rowIds))

    WindowPage(
      forestId = forestId,
      planHash = planHead(head),
      nodes = nodes,
      anchorHit = anchorHit,
      anchorNeighbor = anchorNeighbor,
      hasMoreBefore = lo > 0,
      hasMoreAfter = hiExclusive.toLong < totalRows.toLong,
      head = head,
      topRoot = topRootId,
    )

  private def toWindowNode(n: TreeNode, rowIds: Set[NodeId]): WindowNode =
    val (owner, rev) = claimOf(n)
    val ancestors = pathOf(n)
    WindowNode(
      id = n.id,
      conversationId = n.conversationId,
      depth = ancestors.length,
      parentId = n.parentId,
      kind = n.kind,
      status = n.status,
      archived = n.archived,
      birth = n.birth,
      severity = n.severity,
      owner = owner,
      claimRev = rev,
      ancestorIds = ancestors.reverse.collect { case p if !rowIds.contains(p.id) => p.id },
      edgeClipped = n.parentId.exists(id => !rowIds.contains(id)),
      descendantCount = authorizedDescendants(n),
      latestActivity = source.latestActivity(n),
    )