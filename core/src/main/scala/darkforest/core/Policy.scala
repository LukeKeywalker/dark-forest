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

/** M1 workspace grants. Mirrors `darkforest.screen.WorkspaceV1.Grant` (Read, Claim, Plant). */
enum StoreGrant:
  case Read, Claim, Plant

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
   * Ownership is deliberately NOT inspected here: claiming a held conversation must reach
   * [[Decision.decide]] so it can answer `AlreadyClaimed`/`Unchanged` rather than `Blocked`.
   */
  def eligibility(
      state: ConversationState,
      membership: Option[Membership],
      intent: Intent,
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
              else if state.status != ConversationStatus.Failed then Eligibility.IneligibleLifecycle
              else Eligibility.Eligible
            case Intent.Release(_) =>
              // The owner may release even when archived; a non-owner is refused by decide (NotOwner).
              Eligibility.Eligible