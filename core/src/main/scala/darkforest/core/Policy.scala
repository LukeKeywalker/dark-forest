package darkforest.core

/**
 * Shared store-side policy (rewrite plan §3: "Share validation, predicate expansion … across
 * interpreters"). The grant vocabulary and the eligibility computation are defined once here so
 * the memory and PostgreSQL interpreters fold grants, workspace visibility, hidden/archived state
 * and lifecycle into the same [[Eligibility]] before calling the pure [[Decision.decide]].
 *
 * Not part of the Stainless-verified surface (the proof harness compiles only `Ids`/`Model`/
 * `Decision`), but kept pure and dependency-free like the rest of core.
 */

/** M1 workspace grants. Mirrors `darkforest.screen.WorkspaceV1.Grant` (Read, Claim, Plant).
 *  M4-A2 (additive, spec `tools/engine/m4-management.md` §5.1): `Manage` joins the store-side
 *  grant vocabulary for the Management algebra. NO M1 policy logic changes: `Policy.eligibility`
 *  is untouched; the screen-side Grant mapping is a separate later integration. */
enum StoreGrant:
  case Read, Claim, Plant, Manage

/** One actor's grants in one workspace of one forest. */
final case class Membership(
    forestId: ForestId,
    actor: ActorId,
    workspaceId: WorkspaceId,
    grants: Set[StoreGrant],
)

object Policy:

  /**
   * Fold the facts about "may this actor attempt this intent on this conversation right now"
   * into an [[Eligibility]]. `membership` is the actor's membership in the conversation's
   * workspace (already scoped to the forest by the interpreter); `None` means no access.
   *
   * `confirmedCanvas` is the EXPLICIT, authoritative V7 fact "this conversation id is a
   * canvas:<uuid> whose creation phase in the durable store is `confirmed`". It defaults to
   * `false` and BOTH interpreters pass it on submit ONLY after an authoritative phase lookup
   * for canvas ids (no client-supplied or prefix-only trust; no extra SQL for non-canvas
   * ids). A confirmed creation canvas is nonarchived + visible + Claim-granted ⇒ ELIGIBLE
   * regardless of telemetry/status (M1 eligibility was Failed-only, so a confirmed Growing
   * creation would otherwise never be claimable). There is NO automatic release path: the
   * owner must explicitly release (decide's NotOwner keeps non-owners out).
   *
   * Ownership is deliberately NOT inspected here: claiming a held conversation must reach
   * [[Decision.decide]] so it can answer `AlreadyClaimed`/`Unchanged` rather than `Blocked`.
   */
  def eligibility(
      state: ConversationState,
      membership: Option[Membership],
      intent: Intent,
      confirmedCanvas: Boolean = false,
  ): Eligibility =
    membership match
      case None => Eligibility.Unauthorized
      case Some(m) =>
        val canRead = m.grants.contains(StoreGrant.Read)
        if state.hidden || !canRead then Eligibility.Unauthorized
        else
          intent match
            case Intent.Claim(_) =>
              if !m.grants.contains(StoreGrant.Claim) then Eligibility.Unauthorized
              else if state.archived then Eligibility.IneligibleLifecycle
              else if confirmedCanvas then Eligibility.Eligible
              else if state.status != ConversationStatus.Failed then Eligibility.IneligibleLifecycle
              else Eligibility.Eligible
            case Intent.Release(_) =>
              // The owner may release even when archived; a non-owner is refused by decide (NotOwner).
              Eligibility.Eligible