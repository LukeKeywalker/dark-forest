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