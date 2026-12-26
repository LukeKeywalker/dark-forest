package darkforest.screen.m4

/**
 * Pure, client-side filter model for the M4 control strip (browser/
 * m4-controls.md §1–§2). Mirrors the ORIGINAL filter rules
 * (darkforest/web/static/js/filters.js) over the M2 row shape:
 *
 *  - SEARCH: case-insensitive substring over the row haystack — id
 *    (covers the type prefix), conversation, assignment, state, badge,
 *    derived workspace (original `matchesSearch` multi-field rule adapted
 *    to the M2 row shape); the needle is trimmed + lowercased once;
 *  - WORKSPACE exclusion: an exclusion set hides every row whose derived
 *    workspace is in it (original `#workspace-filter` checkbox list);
 *  - OUTCOME exclusion ([[State.excludedOutcomes]]): hides every row whose
 *    outcome ([[outcomeOf]]) is in the set;
 *  - ACTIVITY exclusion ([[State.excludedActions]]): hides every row whose
 *    activity is in the set;
 *  - FAILED-ONLY: only failed rows pass (`badge == "confirmed error"` ⇒
 *    failed, original `isFailedBadge`, else the row state);
 *  - UNCLAIMED-ONLY: only rows with NO claim owner anywhere up the parent
 *    chain pass (original `isUnclaimed`);
 *  - TIME: a rolling duration (last N seconds) or an explicit custom
 *    [from, to] range over the row birth epoch seconds;
 *  - CONTEXT: a row that passes keeps its ancestors VISIBLE so a hit is
 *    never an orphan (original `visibleNodeIds` keeps parents).
 *
 * EXCLUSION SEMANTICS (exact, M4-B2 final):
 *  - `excludedOutcomes` / `excludedActions` are EXCLUSION sets: a row is
 *    hidden iff its outcome/activity is IN the set. The empty set hides
 *    nothing. The vocabulary offered by the controls is the CLOSED lower-
 *    case legacy set ([[LegacyOutcomes]] / [[LegacyActivities]]); UNKNOWN
 *    values are allowed as filter entries (a row can be hidden by an
 *    outcome/activity the legacy vocabulary does not list) — the sets are
 *    plain `Set[String]`, never validated against the legacy list.
 *  - Interactions are conjunctive: a row must pass EVERY active predicate.
 *    `failedOnly` and the outcome exclusions compose: failedOnly keeps ONLY
 *    failed rows, so an excluded outcome other than failed removes nothing
 *    extra; an excluded outcome equal to "failed" empties the result.
 *
 * FILTER IS VIEW-PRIVATE: it never touches the wire window request (M2
 * contract §7 frozen). The window is server-authorized; filtering the
 * retained window is a pure client projection over it.
 *
 * EXTENSION POINT (later M4 task — server-wide filters): this object is
 * the SINGLE filter seam. Routing filters over M2 Watch or server-wide
 * authorized reads (including context ancestors, not just the retained
 * window) means producing a retained-id set from the SERVER and feeding
 * [[apply]] with it; the pure predicates here stay the reference semantics
 * and the local fallback. `State` is the exact serialization boundary for
 * such routing (UiState persists it; a wire request would encode the same
 * fields).
 *
 * Pure: no DOM, no wire, no I/O.
 */
object M4Filters:

  /** Original `maxChars = 180` (filters.js SEARCH_MAX_LENGTH). */
  val MaxSearchLength = 180

  /** Rolling presets offered by the original select (filters.js TIME_PRESETS). */
  val PresetSeconds: List[Long] = List(600L, 3600L, 86400L, 604800L)

  /** CLOSED lower-case legacy outcome vocabulary (filters.js outcomeOf
   *  branches + the row states the original list renders). Filter entries
   *  may ALSO be unknown values (exclusion sets are open `Set[String]`). */
  val LegacyOutcomes: List[String] =
    List("failed", "waiting", "running", "finished", "paused", "idle", "unknown")

  /** CLOSED lower-case legacy activity vocabulary (filters.js activityOf
   *  branches). Unknown activities are allowed as filter entries. */
  val LegacyActivities: List[String] = List(
    "thinking", "tool", "writing", "reading", "web search",
    "waiting", "subagent wait", "idle",
  )

  /** Time-window kind. `All` = no time filter (original `all`). */
  enum TimeRange:
    case All
    case Last(durationSeconds: Long)
    case Custom(from: Double, to: Double)

  /** Row-shaped input the pure matcher consumes (ForestApp adapts
   *  NodeRecordAlias; tests use synthetic fixtures). `activity` is the row
   *  activity label when the feed provides one (None ⇒ "unknown", the
   *  original `activityOf` fallback). */
  trait FilterNode:
    def id: String
    def parent: Option[String]
    def state: String
    def badge: String
    def assignment: Option[String]
    def conversation: Option[String]
    def born: Double
    def workspace: Option[String]
    def activity: Option[String]
    /** Claim owner resolved up the parent chain (None ⇒ unclaimed). */
    def claimOwner: Option[String]

  /** The filter state. EXACT field set (M4-B2 final — no further grants):
   *  the four exclusion sets are plain lower-case string sets; unknown
   *  values are allowed; the empty set hides nothing. */
  final case class State(
      search: String = "",
      excludedWorkspaces: Set[String] = Set.empty,
      excludedOutcomes: Set[String] = Set.empty,
      excludedActions: Set[String] = Set.empty,
      failedOnly: Boolean = false,
      unclaimedOnly: Boolean = false,
      time: TimeRange = TimeRange.All,
  ):
    require(search.length <= MaxSearchLength, s"search exceeds $MaxSearchLength")
    require(
      excludedWorkspaces.size <= 64 &&
        excludedWorkspaces.forall(s => s.nonEmpty && s.length <= 64),
      "workspace exclusion set out of bounds")
    require(
      excludedOutcomes.size <= 64 &&
        excludedOutcomes.forall(s => s.nonEmpty && s.length <= 64),
      "outcome exclusion set out of bounds")
    require(
      excludedActions.size <= 64 &&
        excludedActions.forall(s => s.nonEmpty && s.length <= 64),
      "activity exclusion set out of bounds")
    require(
      time match
        case TimeRange.Last(d) => d > 0
        case TimeRange.Custom(from, to) => from <= to && from >= 0
        case TimeRange.All => true,
      "time window invalid")

    def isDefault: Boolean =
      search.isEmpty && excludedWorkspaces.isEmpty && excludedOutcomes.isEmpty &&
        excludedActions.isEmpty && !failedOnly && !unclaimedOnly &&
        time == TimeRange.All

  /** Original `outcomeOf`: the failed badge wins; otherwise the row state. */
  def outcomeOf(node: FilterNode): String =
    if node.badge == "confirmed error" then "failed"
    else if node.state.nonEmpty then node.state
    else "unknown"

  /** Original `actionOf`: the row activity, defaulting to "unknown". */
  def actionOf(node: FilterNode): String =
    node.activity.getOrElse("unknown")

  /** The ORIGINAL predicate chain, conjunctive, applied to one row.
   *  Search mirrors the original multi-field haystack (filters.js
   *  `matchesSearch`: type/id/assignment/summary/workspace — adapted to the
   *  M2 row shape: id (covers the type prefix), conversation, assignment,
   *  state, badge, derived workspace); the needle is trimmed + lowercased
   *  ONCE, values are raw lowercased (original semantics). */
  def matches(node: FilterNode, state: State, now: Double): Boolean =
    if state.search.nonEmpty then
      val needle = state.search.trim.toLowerCase
      val haystack = List(
        node.id,
        node.conversation.getOrElse(""),
        node.assignment.getOrElse(""),
        node.state,
        node.badge,
        node.workspace.getOrElse(""),
      )
      if !haystack.exists(_.toLowerCase.contains(needle)) then return false
    if state.excludedWorkspaces.exists(ws => node.workspace.contains(ws)) then return false
    if state.excludedOutcomes.contains(outcomeOf(node)) then return false
    if state.excludedActions.contains(actionOf(node)) then return false
    if state.failedOnly && outcomeOf(node) != "failed" then return false
    if state.unclaimedOnly && node.claimOwner.isDefined then return false
    matchesTime(node.born, state.time, now)

  private def matchesTime(born: Double, time: TimeRange, now: Double): Boolean =
    time match
      case TimeRange.All => true
      case TimeRange.Last(durationSeconds) => born >= now - durationSeconds
      case TimeRange.Custom(from, to) => born >= from && born <= to

  /** Context-preserving retention (original `visibleNodeIds`): the ids of
   *  every matching row PLUS every ancestor up the chain, so hits are
   *  rendered inside their visible context. Returns the retained id set;
   *  order is the input order (callers keep DFS order). */
  def retainedIds(
      rows: Seq[FilterNode],
      state: State,
      now: Double,
  ): Set[String] =
    val byId = rows.map(n => n.id -> n).toMap
    val keep = scala.collection.mutable.Set.empty[String]
    rows.foreach { n =>
      if matches(n, state, now) then
        var cur: Option[FilterNode] = Some(n)
        var guard = 0
        while cur.isDefined && guard < 64 do
          val id = cur.get.id
          if !keep.contains(id) then keep.add(id)
          cur = cur.get.parent.flatMap(byId.get)
          guard += 1
    }
    keep.toSet

  /** Apply the filter to rows: the retained rows in ORIGINAL order. */
  def apply[T](rows: Seq[T], toNode: T => FilterNode, state: State, now: Double): Seq[T] =
    if state.isDefault then rows
    else
      val keep = retainedIds(rows.map(toNode), state, now)
      rows.filter(n => keep.contains(toNode(n).id))

  /** Convenience for rows that already ARE FilterNodes (tests, local
   *  fallback): identity adapter. */
  def apply[T <: FilterNode](rows: Seq[T], state: State, now: Double): Seq[T] =
    apply(rows, (n: T) => n, state, now)

  /** Selection-hidden notice source (original filters.js "The selected run
   *  is hidden by the current filters."): the selected ids that are NOT in
   *  the retained set. */
  def selectionHidden(selectedIds: Seq[String], rows: Seq[FilterNode], state: State, now: Double): List[String] =
    if state.isDefault then Nil
    else
      val keep = retainedIds(rows, state, now)
      selectedIds.filter(id => !keep.contains(id)).toList