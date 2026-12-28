package darkforest.browser

import darkforest.wire.M2NodeRecord
import scala.annotation.tailrec

/**
 * [M7-REOPEN-OPEN-CONVERSATION] B-ancestry conversation-source resolver.
 *
 * A PURE, side-effect-free helper for the ForestApp integrator (f615bf98):
 * given a selected node id, it resolves the candidate conversation id that
 * the "Open conversation" link should point at — by PRESENCE only, in a
 * fixed preference order. It performs NO id validation of its own: the
 * SINGLE final validation/normalization is `M7CanvasLinks.target`, which
 * accepts a canonical uuid, a `canvas:<canonical-uuid>`, or a legacy
 * `[A-Za-z0-9_-]+` id, and FAILS CLOSED (None, never a fallback) for an
 * invalid explicit target. The helper NEVER invents an id from a node/run
 * id and NEVER requires a claim/write grant (a Read-authorized selection
 * is enough).
 *
 * PREFERENCE ORDER (the first PRESENT candidate wins):
 *  1. the selected row's OWN `linkConversation` — the additive read-only
 *     child-link override on [[darkforest.wire.M2NodeRecord]] — then its
 *     `conversation`;
 *  2. else the NEAREST visible (loaded) ANCESTOR's `linkConversation`, then
 *     its `conversation`: walking `parent` up the loaded rows (the
 *     reference `ancestor(n)` convention, darkforest/web/static/js/state.js),
 *     bounded by 64 hops (mirroring M7Selection.rootOf) against a malformed
 *     cycle;
 *  3. else the authorized SELECTION RESOLUTION supplied by the caller
 *     (`Model.Selection.conversationId`), which the caller passes ONLY while
 *     it still correlates to the CURRENT selection (a stale reply is
 *     rejected upstream by the nodeId match).
 *
 * Candidates are chosen by PRESENCE (`Option.orElse`) — never by a local
 * pattern check — so a present-but-invalid explicit value flows straight
 * through to `M7CanvasLinks.target`, which fails closed instead of silently
 * falling back to another id.
 */
object M7ConversationSelection:

  /** Bounded ancestry-walk guard (mirrors M7Selection.rootOf's depth cap). */
  private val AncestryGuard = 64

  /** One row's link candidate: its explicit `linkConversation` override,
   *  else its own `conversation`. PRESENCE-only — this helper never
   *  validates the id (that is `M7CanvasLinks.target`'s single final job),
   *  so a present-but-invalid value flows through to target, which fails
   *  closed rather than falling back. */
  private def rowLink(row: M2NodeRecord): Option[String] =
    row.linkConversation.orElse(row.conversation)

  /**
   * B-ancestry source candidate: the selected row's `linkConversation` →
   * `conversation` → the nearest loaded ancestor's `linkConversation` →
   * `conversation` → the authorized selection resolution. Returns None when
   * no candidate is present — never an invented id. The caller feeds the
   * result to `M7CanvasLinks.target`, which performs the final validation.
   */
  def source(
      selectedId: String,
      rows: List[M2NodeRecord],
      resolvedConversation: Option[String],
  ): Option[String] =
    val byId = rows.iterator.map(r => r.id -> r).toMap
    // 1-2: the selected row's own linkConversation, then conversation.
    // 3-4: else the nearest visible ancestor's, then 5: the resolution.
    byId.get(selectedId).flatMap(rowLink)
      .orElse(nearestAncestorLink(selectedId, byId))
      .orElse(resolvedConversation)

  /** The nearest loaded ANCESTOR (starting at the selected row's PARENT)
   *  carrying a link candidate: `linkConversation`, else `conversation`. */
  private def nearestAncestorLink(
      selectedId: String,
      byId: Map[String, M2NodeRecord],
  ): Option[String] =
    val startParent = byId.get(selectedId).flatMap(_.parent)
    @tailrec
    def walk(currentId: Option[String], hops: Int): Option[String] =
      currentId match
        case None => None
        case Some(id) if hops >= AncestryGuard => None
        case Some(id) =>
          byId.get(id).flatMap(rowLink) match
            case found @ Some(_) => found
            case None => walk(byId.get(id).flatMap(_.parent), hops + 1)
    walk(startParent, 0)

  // ---------------------------------------------------------------- M8 lane E
  //
  // The READ-ONLY strict source resolver. A declared read-only surface
  // ([M8-LIVE-READ-ONLY-FOREST]) resolves the "Open conversation" target
  // from the SERVER-AUTHORIZED own link / nearest authorized loaded ancestor
  // ONLY — it NEVER falls back to the correlated selection resolution (a
  // STRUCTURAL claim root, never a trusted direct-link target) and NEVER
  // exposes a temporarily-wrong ancestor derived from a geometry-only row.

  /** A GEOMETRY-ONLY row: an aggregate/band cluster summary (`aggregateRuns`
   *  present — "Cluster with N descendants", the M2 contract's structural
   *  geometry), NOT a real conversation row. Such a row is NEVER a link
   *  source, and — because the hierarchy THROUGH it is provisional while
   *  loading — it BLOCKS the ancestry walk (fail closed). This mirrors the
   *  frozen selected-row discipline (`selectedRow.exists(_.aggregateRuns.isEmpty)`
   *  in ForestApp.m7OpenConversation): an aggregate row is never a link
   *  target, at ANY position of the ancestry. */
  private def isGeometryOnly(row: M2NodeRecord): Boolean =
    row.aggregateRuns.isDefined

  /**
   * M8 lane E — READ-ONLY source candidate, PRESENCE-only in the SAME fixed
   * preference order as [[source]] BUT without the correlated-resolution
   * fallback and with the geometry-only guard:
   *  1. the selected row's OWN `linkConversation`, else its `conversation`
   *     — UNLESS the selected row is geometry-only (aggregate), in which
   *     case its own link is NEVER sourced and the ancestry walk simply
   *     starts at its parent;
   *  2. else the NEAREST loaded ANCESTOR's `linkConversation`, else its
   *     `conversation` — a geometry-only ANCESTOR is never a source AND
   *     STOPS the walk (the hierarchy through a provisional cluster row is
   *     not trusted); an ancestor that is not loaded also fails closed (no
   *     invented id).
   * Returns None when no eligible candidate is present — never an invented
   * id, never the structural claim root. The caller feeds the result to
   * `M7CanvasLinks.target` (read-only mode), which performs the strict
   * canonical validation and fails closed on a present-but-invalid value.
   */
  def readonlySource(
      selectedId: String,
      rows: List[M2NodeRecord],
  ): Option[String] =
    val byId = rows.iterator.map(r => r.id -> r).toMap
    // 1: the selected row's own candidate — geometry-only never sources.
    byId.get(selectedId).filterNot(isGeometryOnly).flatMap(rowLink)
      // 2: else the nearest eligible ancestor (geometry-only blocks).
      .orElse(nearestAncestorReadonlyLink(selectedId, byId))

  /** The nearest loaded ELIGIBLE ancestor (starting at the selected row's
   *  PARENT) carrying a link candidate. A geometry-only (aggregate) ancestor
   *  is never a source AND STOPS the walk (returns None); an unloaded parent
   *  also fails closed. Bounded by [[AncestryGuard]] hops against a malformed
   *  cycle. */
  private def nearestAncestorReadonlyLink(
      selectedId: String,
      byId: Map[String, M2NodeRecord],
  ): Option[String] =
    val startParent = byId.get(selectedId).flatMap(_.parent)
    @tailrec
    def walk(currentId: Option[String], hops: Int): Option[String] =
      currentId match
        case None => None
        case Some(id) if hops >= AncestryGuard => None
        case Some(id) =>
          byId.get(id) match
            case None => None // parent not loaded — fail closed, never invented
            case Some(row) if isGeometryOnly(row) => None // geometry-only blocks
            case Some(row) =>
              // M8 lane E (E3): explicit `match` keeps the recursion in TAIL
              // position (`.orElse(walk(...))` is NOT a tail call, breaks @tailrec).
              rowLink(row) match
                case found @ Some(_) => found
                case None => walk(row.parent, hops + 1)
    walk(startParent, 0)