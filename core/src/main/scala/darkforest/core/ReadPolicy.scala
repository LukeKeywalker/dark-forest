package darkforest.core

/**
 * Shared store-side read policy (rewrite plan §3: "Share validation, predicate expansion,
 * cursor checks, ordering rules and page limits across interpreters"). Defined ONCE here and
 * folded by both the memory and PostgreSQL interpreters through the [[WindowEngine]].
 *
 * Not part of the Stainless-verified surface (the proof harness compiles only `Ids`/`Model`/
 * `Decision`), but kept pure and dependency-free like the rest of core.
 */

/**
 * The M2 tree node as stored. For a Root node, `status`/`archived` are MIRRORED LIVE from the
 * `conversations` row by the interpreter (never denormalized), and `hidden` is the resolved
 * visibility (node flag OR conversation flag). Run nodes carry their own static shape.
 */
final case class TreeNode(
    id: NodeId,
    forestId: ForestId,
    workspaceId: WorkspaceId,
    conversationId: ConversationId,
    kind: NodeKind,
    parentId: Option[NodeId],
    status: ConversationStatus,
    archived: Boolean,
    hidden: Boolean,
    birth: Long,
    severity: Long,
)

object ReadPolicy:

  // ---- ordering (total and deterministic; ties always break on node id) ----

  /** Root order: newest Canvas conversation first — birth DESC, then node id ASC. */
  def rootBefore(a: TreeNode, b: TreeNode): Boolean =
    if a.birth != b.birth then a.birth > b.birth else a.id.value < b.id.value

  /** Child order: branch severity DESC, then birth ASC, then node id ASC. */
  def childBefore(a: TreeNode, b: TreeNode): Boolean =
    if a.severity != b.severity then a.severity > b.severity
    else if a.birth != b.birth then a.birth < b.birth
    else a.id.value < b.id.value

  def sortRoots(nodes: List[TreeNode]): List[TreeNode] = nodes.sortWith(rootBefore)
  def sortChildren(nodes: List[TreeNode]): List[TreeNode] = nodes.sortWith(childBefore)

  /** Root-level key comparison used for grave (removed-anchor) positioning. */
  def rootKeyBefore(birthA: Long, idA: String, birthB: Long, idB: String): Boolean =
    if birthA != birthB then birthA > birthB else idA < idB

  /** Child-level key comparison used for grave positioning. */
  def childKeyBefore(sevA: Long, birthA: Long, idA: String, sevB: Long, birthB: Long, idB: String): Boolean =
    if sevA != sevB then sevA > sevB
    else if birthA != birthB then birthA < birthB
    else idA < idB

  // ---- validation ----

  val MaxPageLimit: Int = 500
  val MaxJournalLimit: Int = 5000
  /** Hard bound on a history cursor string (scope + two longs); oversized input is refused. */
  val MaxCursorLength: Int = 512
  /** Hard bound on `anchorOffset` (rows); keeps window arithmetic overflow-free on any platform. */
  val MaxAnchorOffset: Int = 1000000

  def validateWindow(request: WindowRequest): Unit =
    if request.before < 0 then throw ReadRequestError(s"negative before budget: ${request.before}")
    if request.after < 0 then throw ReadRequestError(s"negative after budget: ${request.after}")
    // Budgets beyond one page are meaningless (windowBudgets caps them) and would overflow the
    // budget arithmetic; refuse instead.
    if request.before > MaxPageLimit then
      throw ReadRequestError(s"before budget above $MaxPageLimit: ${request.before}")
    if request.after > MaxPageLimit then
      throw ReadRequestError(s"after budget above $MaxPageLimit: ${request.after}")
    if request.anchorOffset < 0 then throw ReadRequestError(s"negative anchor offset: ${request.anchorOffset}")
    if request.anchorOffset > MaxAnchorOffset then
      throw ReadRequestError(s"anchorOffset above $MaxAnchorOffset: ${request.anchorOffset}")
    if request.maxRows < 1 || request.maxRows > MaxPageLimit then
      throw ReadRequestError(s"maxRows out of 1..$MaxPageLimit: ${request.maxRows}")
    if request.minDepth < 0 then throw ReadRequestError(s"negative minDepth: ${request.minDepth}")
    request.maxDepth.foreach { max =>
      if max < request.minDepth then
        throw ReadRequestError(s"maxDepth $max below minDepth ${request.minDepth}")
    }

  /**
   * The shared row-budget split (one implementation for every interpreter): shrink `before`/`after`
   * so the window never exceeds `maxRows`, honouring the request direction when both cannot fit.
   */
  def windowBudgets(request: WindowRequest): (Int, Int) =
    var before = request.before
    var after = request.after
    if before + after + 1 > request.maxRows then
      request.direction match
        case WindowDirection.After =>
          before = math.min(before, request.maxRows - after - 1)
          if before + after + 1 > request.maxRows then
            after = request.maxRows - 1
            before = 0
        case WindowDirection.Before =>
          after = math.min(after, request.maxRows - before - 1)
          if before + after + 1 > request.maxRows then
            before = request.maxRows - 1
            after = 0
    (math.max(before, 0), math.max(after, 0))

  def validateLimit(limit: Int, max: Int): Int =
    if limit < 1 || limit > max then throw ReadRequestError(s"limit out of 1..$max: $limit")
    limit

  // ---- predicate expansion (one implementation for every interpreter) ----

  /**
   * AND-combined predicate match. `owner` is the resolved claim owner (Root: live conversation
   * owner; Run: `Unowned`). An empty predicate set matches everything visible.
   */
  def matchesPredicates(
      status: ConversationStatus,
      archived: Boolean,
      owner: Ownership,
      predicates: Set[ReadPredicate],
  ): Boolean =
    predicates.forall {
      case ReadPredicate.Failed    => status == ConversationStatus.Failed
      case ReadPredicate.Growing   => status == ConversationStatus.Growing
      case ReadPredicate.Settled   => status == ConversationStatus.Settled
      case ReadPredicate.Archived  => archived
      // A Run has no claim of its own; "unclaimed" is trivially true for it.
      case ReadPredicate.Unclaimed => owner == Ownership.Unowned
    }

  // ---- scoped stable cursors (revalidated on use; NEWEST-FIRST history) ----

  /**
   * Encode a keyset cursor bound to its authorized scope. History pages are NEWEST FIRST by
   * `(source_time, seq) DESC` (M0/wire contract): the cursor carries the last delivered
   * `(sourceTime, seq)` pair; the next page seeks strictly older. Any scope drift is a mismatch.
   */
  def encodeHistoryCursor(scope: String, sourceTime: Long, seq: Long): HistoryCursor =
    HistoryCursor(s"$scope|$sourceTime|$seq")

  /** Decode and REVALIDATE the scope; raises [[CursorScopeMismatch]] on drift, oversized input
   *  is refused as a [[ReadRequestError]] (never silently truncated). */
  def decodeHistoryCursor(cursor: HistoryCursor, scope: String): (Long, Long)
    =
    if cursor.value.length > MaxCursorLength then
      throw ReadRequestError(s"history cursor above $MaxCursorLength chars: ${cursor.value.length}")
    // Scope itself may contain '|'; the cursor grammar is scope '|' sourceTime '|' seq, so the
    // TWO LAST separators are the numeric fields.
    val sep1 = cursor.value.lastIndexOf('|')
    val sep2 = cursor.value.lastIndexOf('|', sep1 - 1)
    if sep1 <= 0 || sep2 < 0 then throw CursorScopeMismatch(cursor)
    val cursorScope = cursor.value.take(sep2)
    if cursorScope != scope then throw CursorScopeMismatch(cursor)
    try
      val sourceTime = cursor.value.drop(sep2 + 1).take(sep1 - sep2 - 1).toLong
      val seq = cursor.value.drop(sep1 + 1).toLong
      (sourceTime, seq)
    catch case _: NumberFormatException => throw CursorScopeMismatch(cursor)

  /** Keyset comparison for newest-first paging: is `(st, seq)` strictly older than `(ost, oseq)`? */
  def olderKey(sourceTime: Long, seq: Long, olderSourceTime: Long, olderSeq: Long): Boolean =
    if sourceTime != olderSourceTime then sourceTime < olderSourceTime else seq < olderSeq

  /** The scope key a history cursor is bound to (forest, node, limit). */
  def historyScope(forestId: ForestId, nodeId: NodeId, limit: Int): String =
    s"${forestId.value}|${nodeId.value}|$limit"

  // ---- plan hash (scope revalidation identity; stable FNV-1a, JVM+JS compatible) ----

  def planHash(
      forestId: ForestId,
      workspaceScope: Option[WorkspaceId],
      predicates: Set[ReadPredicate],
      folds: Set[NodeId],
      minDepth: Int,
      maxDepth: Option[Int],
      layout: WindowLayout,
      detail: WindowDetail,
  ): String =
    val predicatePart = predicates.toList.map(_.toString).sorted.mkString(",")
    val foldPart = folds.toList.map(_.value).sorted.mkString(",")
    val ws = workspaceScope.map(_.value).getOrElse("*")
    val md = maxDepth.map(_.toString).getOrElse("*")
    val raw =
      s"${forestId.value}|$ws|$predicatePart|$foldPart|$minDepth|$md|$layout|$detail"
    fnv1aHex(raw)

  /**
   * M4-I1 (tools/engine/m4-filters.md §5): the SCOPED plan hash — the structural plan hash
   * suffixed with the deterministic [[ViewFilter.scopeKey]] of an ACTIVE view (empty suffix
   * when the view is absent or default, so the frozen M2 fast-path hash is UNCHANGED). Every
   * consumer that keys a memo/cache or compares plan identity on a request carrying a view
   * MUST use this instead of [[planHash]]: a filter read is view-private and must never share
   * a scope key with the unfiltered plan or with another view's membership.
   */
  def scopedPlanHash(
      forestId: ForestId,
      request: WindowRequest,
  ): String =
    val base = planHash(
      forestId, request.workspaceScope, request.predicates, request.folds,
      request.minDepth, request.maxDepth, request.layout, request.detail,
    )
    val scope = ViewFilter.scopeKey(request.view)
    if scope.isEmpty then base else s"$base|$scope"

  private val FnvOffset: Long = 0xcbf29ce484222325L
  private val FnvPrime: Long = 0x100000001b3L
  private val Mask64: Long = 0xffffffffffffffffL

  /** Deterministic 64-bit FNV-1a over UTF-16 code units (identical on JVM and JS). */
  def fnv1aHex(s: String): String =
    var h = FnvOffset
    var i = 0
    while i < s.length do
      h ^= s.charAt(i).toLong
      h = (h * FnvPrime) & Mask64
      i += 1
    // Unsigned 64-bit hex via BigInt (cross-platform; no java.lang unsigned-string dependency).
    val unsigned = if h < 0 then BigInt(h) + (BigInt(1) << 64) else BigInt(h)
    val hex = unsigned.toString(16)
    // Pad to 16 chars so plan hashes are fixed-width and comparable.
    "0" * (16 - hex.length) + hex