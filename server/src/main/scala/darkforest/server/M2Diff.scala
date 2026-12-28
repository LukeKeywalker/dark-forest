package darkforest.server

import darkforest.wire.{ClaimBadge, ClaimOwner, Counter, M2NodeRecord, M2PatchOp}
import darkforest.screen.m2.ZoomStage

/**
 * Pure keyed diff between two authorized window snapshots (server-side half of plan §4
 * "Compute the right delta": re-read the bounded window, diff by stable key, emit keyed
 * upserts including slot changes, removals, claim badges, severity reorders and aggregate
 * summaries).
 *
 * Deterministic and dependency-free (wire DTOs only) so it is unit-testable without a
 * server, a store or a clock: `M2DiffSpec` drives it directly.
 *
 * Rules (browser/m2-contract.md §4, M2PatchOp):
 *  - rows are keyed by node id — EVERY index is keyed by ID, never by record identity;
 *  - operations are emitted in the NEW DFS order (including displaced nodes): removals
 *    first (they carry no position), then one ordered op group per surviving row in the
 *    fresh page order;
 *  - a slot change MOVES the row via `upsert` (the client places by slot — no global
 *    re-sort); a shape change emits `upsert` as well;
 *  - a claim change emits a dedicated `claim` op (badge);
 *  - M4-J1: an info-only change (the bounded public run summary — badge/wait/run-time/rolling
 *    filter membership at an unchanged head) emits `upsert` like any other shape change;
 *  - a severity/parent change emits `reorder` whose `before` is the FOLLOWING row in the
 *    new DFS order — the client inserts the row immediately before that id (None = last
 *    row), which is the exact DFS placement even for displaced nodes;
 *  - aggregate-stage count/activity changes emit `summary` (bands without full cards);
 *  - `anchorLost` fires when the retained anchor disappears from the page while it was
 *    retained before; the neighbor is A's deterministic fallback (or null ⇒ client-side);
 *  - offscreen NewRoots is NOT computed here: the session derives it from a bounded
 *    roots-only probe and the baseline root-key set (a removed root must never inflate
 *    the count — set difference counts ADDITIONS only).
 */
object M2Diff:

  final case class PatchPlan(
      operations: List[M2PatchOp],
      /** (anchor id, deterministic neighbor or null) when the retained anchor vanished. */
      anchorLost: Option[(String, Option[String])],
  )

  private val zeroCounter: Counter = Counter.of("0").get

  def diff(
      before: List[M2NodeRecord],
      after: List[M2NodeRecord],
      anchor: Option[String],
      anchorNeighbor: Option[String],
      stage: ZoomStage,
  ): PatchPlan =
    val beforeMap = before.map(n => n.id -> n).toMap
    // Indexes are keyed by ID (never by record identity), over the NEW DFS order.
    val afterIndexById = after.zipWithIndex.map { case (n, i) => n.id -> i }.toMap

    val removals =
      before.filterNot(n => afterIndexById.contains(n.id)).map(n => M2PatchOp.Remove(n.id))

    // One ordered op group per surviving row, in the fresh DFS order.
    val rowOps = after.flatMap { a =>
      val ops = scala.collection.mutable.ListBuffer.empty[M2PatchOp]
      beforeMap.get(a.id) match
        case None =>
          ops += M2PatchOp.Upsert(a)
        case Some(b) =>
          if shapeChanged(b, a, stage) || b.slot != a.slot then
            ops += M2PatchOp.Upsert(a)
          if b.claim != a.claim then
            ops += M2PatchOp.Claim(a.id, ownerOf(a.claim), revOf(a.claim))
          if b.severity != a.severity || b.parent != a.parent then
            ops += M2PatchOp.Reorder(a.id, a.parent,
              followingInOrder(a.id, after, afterIndexById), a.severity)
          if stage == ZoomStage.Aggregate &&
            (b.aggregateRuns != a.aggregateRuns || b.aggregateActivity != a.aggregateActivity) then
            ops += M2PatchOp.Summary(a.id,
              a.aggregateRuns.getOrElse(0), a.aggregateActivity.getOrElse(0))
      ops.toList
    }

    val anchorLost = anchor.flatMap { anchorId =>
      if !afterIndexById.contains(anchorId) && beforeMap.contains(anchorId) then
        Some((anchorId, anchorNeighbor))
      else None
    }

    PatchPlan(removals ++ rowOps, anchorLost)

  // ------------------------------------------------------------------ internals

  private def shapeChanged(before: M2NodeRecord, after: M2NodeRecord, stage: ZoomStage): Boolean =
    before.state != after.state ||
      before.born != after.born ||
      before.parent != after.parent ||
      before.conversation != after.conversation ||
      before.linkConversation != after.linkConversation ||
      before.assignment != after.assignment ||
      before.badge != after.badge ||
      before.topLevelCanvas != after.topLevelCanvas ||
      before.depth != after.depth ||
      before.severity != after.severity ||
      before.folded != after.folded ||
      // M4-J1 (server/m4-reads.md §2): the bounded public run summary ALWAYS diffs — a
      // clock-driven info change (stale/hung badge ladder, wait clock, run seconds, rolling
      // filter membership) at an UNCHANGED head ships as an upsert on the forced projection
      // tick. Structural equality of the ten closed RunInfo fields (or presence/absence).
      before.info != after.info ||
      (stage == ZoomStage.Aggregate &&
        (before.aggregateRuns != after.aggregateRuns ||
          before.aggregateActivity != after.aggregateActivity))

  /**
   * The row FOLLOWING the node in the new DFS order (the client inserts the reordered row
   * immediately before that id; None = the node is last). Keyed by ID over the fresh page.
   */
  private def followingInOrder(
      nodeId: String,
      after: List[M2NodeRecord],
      afterIndexById: Map[String, Int],
  ): Option[String] =
    afterIndexById.get(nodeId).flatMap { index =>
      if index + 1 < after.length then Some(after(index + 1).id) else None
    }

  private def ownerOf(claim: Option[ClaimBadge]): ClaimOwner =
    claim.flatMap(_.owner) match
      case Some(actor) => ClaimOwner.Owned(actor)
      case None        => ClaimOwner.Unset

  private def revOf(claim: Option[ClaimBadge]): Counter =
    claim.map(_.claimRev).getOrElse(zeroCounter)