package darkforest.core

/**
 * Keyed projection patch: the shared diff/apply vocabulary for incremental window updates
 * (plan §4 "Compute the right delta"; laws: "incremental patches yield the same result as a
 * fresh authorized projection"). Pure and dependency-free; the wire layer maps these to frames.
 *
 * `apply` revalidates the patch plan against the base page's plan hash and raises
 * [[StalePlanError]] on drift — a patch never silently applies across a scope change.
 */
enum PatchOp:
  /** Insert or replace one keyed row (replace keeps the row's position; insert appends). */
  case Upsert(entry: WindowNode)
  /** Remove one keyed row. */
  case Remove(id: NodeId)
  /** Reposition one keyed row directly after `beforeId` (or at the front when `beforeId` is None). */
  case Move(id: NodeId, beforeId: Option[NodeId])

final case class KeyedPatch(planHash: String, baseHead: Long, ops: List[PatchOp])

object Projection:

  /** Apply a keyed patch to a base row list; `Left(StalePlanError)` on plan drift. */
  def apply(base: List[WindowNode], patch: KeyedPatch, basePlanHash: String): Either[StalePlanError, List[WindowNode]] =
    if patch.planHash != basePlanHash then Left(StalePlanError(patch.planHash))
    else
      val result = patch.ops.foldLeft(base) { (acc, op) =>
        op match
          case PatchOp.Remove(id) => acc.filterNot(_.id == id)
          case PatchOp.Upsert(entry) =>
            acc.indexWhere(_.id == entry.id) match
              case -1 => acc :+ entry
              case i  => acc.updated(i, entry)
          case PatchOp.Move(id, beforeId) =>
            val without = acc.filterNot(_.id == id)
            acc.find(_.id == id) match
              case None => without
              case Some(entry) =>
                val anchorIdx = beforeId.flatMap { b =>
                  val i = without.indexWhere(_.id == b)
                  if i >= 0 then Some(i) else None
                }
                anchorIdx match
                  case Some(i) => without.patch(i + 1, List(entry), 0)
                  case None    => entry :: without
      }
      Right(result)

  /**
   * Keyed diff of two pages of the SAME plan. `None` when the plans differ (a scope change is a
   * reset, never a patch). Otherwise: removals, upserts for added/changed rows (in after-order),
   * then `Move` ops re-establishing the after order only when the order actually changed.
   */
  def diff(before: WindowPage, after: WindowPage): Option[KeyedPatch] =
    if before.planHash != after.planHash then None
    else
      val beforeById = before.nodes.map(n => n.id -> n).toMap
      val afterById = after.nodes.map(n => n.id -> n).toMap
      val removed = before.nodes.map(_.id).filterNot(id => afterById.contains(id))
      val addedOrChanged =
        after.nodes.filter(n => !beforeById.contains(n.id) || beforeById(n.id) != n)
      // Simulate the state after removals + upserts: existing rows keep their relative order,
      // added rows append in after-order.
      val simulated =
        before.nodes.map(_.id).filter(id => afterById.contains(id)) ++
          after.nodes.map(_.id).filterNot(id => beforeById.contains(id))
      val target = after.nodes.map(_.id)
      val moves: List[PatchOp] =
        if simulated == target then Nil
        else
          target.zipWithIndex.map { case (id, i) =>
            PatchOp.Move(id, if i == 0 then None else Some(target(i - 1)))
          }
      val ops =
        removed.map(id => PatchOp.Remove(id): PatchOp) ++
          addedOrChanged.map(n => PatchOp.Upsert(n): PatchOp) ++
          moves
      Some(KeyedPatch(after.planHash, before.head, ops))