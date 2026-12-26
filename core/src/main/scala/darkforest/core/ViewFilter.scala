package darkforest.core

import darkforest.core.ingest.{ClockOrder, FieldKey, FieldValue, NodeRecord}
import darkforest.screen.m4.M4Filters

/**
 * M4-I1 — the SERVER-SIDE forest-wide view filter (spec: `tools/engine/m4-filters.md`).
 *
 * This is the dedicated filter source for [[WindowRequest.view]]: the pure, shared,
 * interpreter-independent semantics BOTH stores apply to eligibility so a filtered window is
 * a genuine forest-wide authorized read (keyset-indexed in PostgreSQL, collection operations in
 * memory) — never a narrowing of the retained viewport.
 *
 * It deliberately DIFFERS from the pure client model `darkforest.screen.m4.M4Filters` (which
 * stays the browser-local reference over a retained window):
 *
 *  - the server haystack is CLOSED over the stable PUBLIC labels only — node id, canonical
 *    owning conversation, workspace, type label ("canvas"/"run"), status label. Assignment,
 *    summary, profiles, digests, transcripts and raw producer ids are UNREPRESENTABLE here and
 *    can never be searched, counted, ordered or disclosed by a filter read;
 *  - the TIME predicate runs over the OWNING canvas/root start (the Root node's birth, millis
 *    converted to seconds), mirroring the legacy `matchesCanvasTime` owner-born rule — not the
 *    row's own birth;
 *  - UNCLAIMED-ONLY resolves the claim through the ROOT owner (a run under a claimed
 *    conversation is NOT unclaimed), mirroring the legacy `isUnclaimed` parent-chain walk;
 *  - FAILED includes the ingest failure-marker precedence (`_failed >= _turn`, [[RunInfo]]
 *    rule 2) — see [[labelsOf]].
 *
 * CONTEXT ANCESTORS (M4-I2): the wire record carries NO ancestor ids (`M2NodeRecord` never
 * sends them), so ancestor context cannot ride `ancestorIds` — a filtered Aggregate would lose
 * every child hit whose root does not itself match. Instead, a hit's visible ancestors are
 * served as REAL ROWS of the filtered window: a node is a row iff it is structurally eligible
 * (visible/granted/in-depth/not-folded) AND (it matches the view OR some node in its subtree
 * matches). The engine computes that membership with one memoized bottom-up pass
 * (`WindowEngine.hasHitDescendant`); PostgreSQL mirrors it with an index-range subtree
 * `EXISTS` (m4-filters.md §4). Rows so admitted drop out of `ancestorIds`/`edgeClipped`
 * automatically (they ARE rows). Folds/depth remain eligibility concerns upstream of the
 * predicate.
 *
 * Pure: no clock reads of its own (the caller injects `nowSeconds`), no I/O, no wire types.
 * Cross-built JVM+JS. Additive to M1–M4: no existing behavior changes; a view that is absent
 * or [[M4Filters.State.isDefault]] produces the IDENTICAL fast path everywhere.
 */
object ViewFilter:

  /** The public outcome/activity labels derived for ONE row (closed vocabulary members plus
   *  the deterministic fallbacks; unknown producer values pass through as opaque labels). */
  final case class Labels(outcome: String, activity: Option[String])

  /** Type labels in the search haystack (legacy `type(n)`: a canvas root is "canvas"). */
  def typeLabel(kind: NodeKind): String = kind match
    case NodeKind.Root => "canvas"
    case NodeKind.Run  => "run"

  /** Status label in the search haystack: the stable lower-case lifecycle name. */
  def statusLabel(status: ConversationStatus): String = status.toString.toLowerCase

  /** The Root-node birth conversion the TIME predicate runs over: M2 `nodes.birth` is BIGINT
   *  millis; the filter window bounds are Unix SECONDS (legacy `matchesCanvasTime`). */
  def rootBirthSeconds(birthMillis: Long): Double = birthMillis / 1000.0

  private def textValue(value: FieldValue): Option[String] = value match
    case FieldValue.Text(v) => Some(v)
    case _                  => None

  /**
   * The public outcome/activity labels for one row — the shared derivation BOTH interpreters
   * use (PG mirrors the identical rules in SQL over the `ingest_nodes` record JSON; see
   * m4-filters.md §4 for the exact expression parity):
   *
   *  1. an ingest record present: the [[RunInfo]] failure-marker precedence — a `_failed`
   *     clock with `(t, clockKey) >=` the `_turn` clock (a missing `_turn` always loses; ties
   *     go to `_failed`) forces outcome `failed` + activity `idle`; otherwise the outcome is
   *     the winning `state` clock text (closed default `idle`, the [[RunInfo]] default) and
   *     the activity is the winning `activity` clock text (None => "unknown" at match time);
   *  2. NO ingest record (M1/M2 seeds, plain `addNode` fixtures): a ROOT mirrors its public
   *     lifecycle — `Failed` => "failed", `Settled` => "finished" (the bijective half of
   *     [[darkforest.core.ingest.IngestProjection.statusForState]]); `Growing` is ambiguous
   *     (running/waiting/idle/paused all map to it upstream) => the closed "unknown" label.
   *     A RUN carries no state of its own (its `TreeNode.status` is an M2 mirror, never an
   *     outcome label — M4-I2 parity pin: the PG mirror bypasses Run status the same way), so
   *     a record-less Run ALWAYS falls back to "unknown". Activity stays None ("unknown").
   */
  def labelsOf(record: Option[NodeRecord], kind: NodeKind, status: ConversationStatus): Labels =
    record match
      case None =>
        kind match
          case NodeKind.Run => Labels("unknown", None)
          case NodeKind.Root =>
            status match
              case ConversationStatus.Failed  => Labels("failed", None)
              case ConversationStatus.Settled => Labels("finished", None)
              case ConversationStatus.Growing => Labels("unknown", None)
      case Some(rec) =>
        val failed = rec.fields.get(FieldKey.FailedMarker)
        val turn = rec.fields.get(FieldKey.TurnMarker)
        val failedWins = failed.isDefined && turn.fold(true)(turnClock =>
          // RunInfo rule 2 parity: `_failed` wins ties; `_turn` strictly beats only the other way.
          !ClockOrder.beats(turnClock.t, turnClock.clockKey, failed.get.t, failed.get.clockKey))
        if failedWins then Labels("failed", Some(RunInfo.ActivityIdle))
        else
          val state = rec.fields.get(FieldKey.State).flatMap(c => textValue(c.value))
          val activity = rec.fields.get(FieldKey.Activity).flatMap(c => textValue(c.value))
          Labels(state.getOrElse(RunInfo.StateIdle), activity)

  /** The row-shaped facts ONE candidate row presents to the filter predicate. Every field is
   *  a stable PUBLIC label or an already-resolved structural fact (root owner, root start). */
  final case class Facts(
      id: String,
      conversationId: String,
      workspaceId: String,
      typeLabel: String,
      statusLabel: String,
      outcome: String,
      activity: Option[String],
      rootBirthSeconds: Double,
      rootUnclaimed: Boolean)

  /** The search needle: trimmed + lowercased ONCE (legacy `matchesSearch` discipline). */
  def needleOf(search: String): Option[String] =
    val needle = search.trim.toLowerCase
    if needle.isEmpty then None else Some(needle)

  /** The CLOSED public search haystack (never assignment/summary/paths/digests). */
  def haystack(f: Facts): List[String] =
    List(f.id, f.conversationId, f.workspaceId, f.typeLabel, f.statusLabel)

  /**
   * The AND-combined server-side match: a row passes EVERY active predicate. Mirrors
   * [[M4Filters.matches]]' conjunctive discipline over the server facts; the time predicate
   * runs over the ROOT start seconds with the caller's injected `nowSeconds`.
   */
  def matches(f: Facts, state: M4Filters.State, nowSeconds: Double): Boolean =
    needleOf(state.search) match
      case Some(needle) =>
        if !haystack(f).exists(_.toLowerCase.contains(needle)) then return false
      case None => ()
    if state.excludedWorkspaces.exists(f.workspaceId.contains) then return false
    if state.excludedOutcomes.contains(f.outcome) then return false
    if state.excludedActions.contains(f.activity.getOrElse("unknown")) then return false
    if state.failedOnly && f.outcome != "failed" then return false
    if state.unclaimedOnly && !f.rootUnclaimed then return false
    matchesTime(f.rootBirthSeconds, state.time, nowSeconds)

  private def matchesTime(birthSeconds: Double, time: M4Filters.TimeRange, now: Double): Boolean =
    time match
      case M4Filters.TimeRange.All => true
      // M4-I2: Last is bounded ABOVE by the sweep clock as well — a root born in the FUTURE
      // relative to `now` is outside every rolling window (legacy `matchesCanvasTime` runs
      // over [from, to] with to = now; the pure client model has no clock to bound against).
      // Both bounds are INCLUSIVE: start == now - d and start == now both pass (ties pinned).
      case M4Filters.TimeRange.Last(durationSeconds) =>
        birthSeconds >= now - durationSeconds && birthSeconds <= now
      case M4Filters.TimeRange.Custom(from, to) => birthSeconds >= from && birthSeconds <= to

  /**
   * The deterministic scope key of a view (empty for absent/default): the scoped plan-hash
   * suffix and cache-key component that keeps every active view's read SEPARATE from the
   * structural plan scope — a filter read is never served from, or cached into, another
   * view's (or the unfiltered) memo tables, so a stale clock or another actor's membership
   * can never ride a shared entry. Sets are sorted (never iteration order); the needle is
   * normalized the same way [[needleOf]] does (semantically identical searches share a key).
   */
  def scopeKey(view: Option[M4Filters.State]): String =
    view match
      case None => ""
      case Some(s) if s.isDefault => ""
      case Some(s) =>
        val needle = s.search.trim.toLowerCase
        val workspaces = s.excludedWorkspaces.toList.sorted.mkString(",")
        val outcomes = s.excludedOutcomes.toList.sorted.mkString(",")
        val actions = s.excludedActions.toList.sorted.mkString(",")
        val time = s.time match
          case M4Filters.TimeRange.All => "all"
          case M4Filters.TimeRange.Last(durationSeconds) => s"last$durationSeconds"
          case M4Filters.TimeRange.Custom(from, to) => s"custom$from,$to"
        s"$needle|$workspaces|$outcomes|$actions|" +
          s"${if s.failedOnly then 1 else 0}|${if s.unclaimedOnly then 1 else 0}|$time"