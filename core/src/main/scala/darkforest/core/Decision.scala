package darkforest.core

/**
 * The single production claim decision (rewrite plan §3: "Write the decision once. Prove its
 * consequences. Test every interpreter independently.").
 *
 * This exact source is consumed by:
 *   - the memory interpreter (`darkforest.memory`),
 *   - the PostgreSQL interpreter (`darkforest.postgres`),
 *   - the Stainless proof harness (`verification/stainless`), which adds the proof obligations
 *     in a separate build and checks them against this file verbatim.
 *
 * Production carries **no** `require`/`ensures` here (no runtime proof obligations); the proof
 * harness supplies contracts around calls into this function. The function is total: every
 * combination of [[Eligibility]], [[Intent]] and [[ConversationState]] yields a [[Reply]], and
 * [[Decision.effect]] gives the pure persistence effect of that reply.
 *
 * Decision order is the plan's "first applicable condition wins" table:
 *   1. unauthorized / hidden            -> Unavailable   (never identifies the owner)
 *   2. ineligible lifecycle / pending   -> Blocked
 *   3. observed revision differs        -> Conflict(fresh ownership, fresh revision)
 *   4. owner no-op / foreign hold       -> Unchanged / AlreadyClaimed / NotOwner
 *   5. counter would overflow           -> RevisionExhausted (no change)
 *   6. fresh claim / owner release      -> Claimed / Released (revision advances exactly once)
 */
object Decision:

  /** The largest representable claim revision; a change beyond this is refused, never wraps. */
  val MaxClaimRev: Long = Long.MaxValue

  /** True when applying a change would push the counter past [[MaxClaimRev]]. */
  private def wouldOverflow(rev: Long): Boolean = rev >= MaxClaimRev

  def decide(
      before: ConversationState,
      actor: ActorId,
      eligibility: Eligibility,
      intent: Intent,
  ): Reply =
    eligibility match
      case Eligibility.Unauthorized          => Reply.Unavailable
      case Eligibility.IneligibleLifecycle   => Reply.Blocked
      case Eligibility.PendingProtectedAction => Reply.Blocked
      case Eligibility.Eligible =>
        intent match
          case Intent.Claim(observedRev) =>
            if observedRev != before.claimRev then
              // Stale observation: refuse with a fresh authorized view, even for the current owner.
              Reply.Conflict(before.ownership, before.claimRev)
            else
              before.ownership match
                case Ownership.Owned(by) if by == actor => Reply.Unchanged(before.claimRev)
                case Ownership.Owned(by)                => Reply.AlreadyClaimed(by, before.claimRev)
                case Ownership.Unowned =>
                  if wouldOverflow(before.claimRev) then Reply.RevisionExhausted(before.claimRev)
                  else Reply.Claimed(before.claimRev + 1)
          case Intent.Release(observedRev) =>
            if observedRev != before.claimRev then
              Reply.Conflict(before.ownership, before.claimRev)
            else
              before.ownership match
                case Ownership.Owned(by) if by == actor =>
                  if wouldOverflow(before.claimRev) then Reply.RevisionExhausted(before.claimRev)
                  else Reply.Released(before.claimRev + 1)
                case Ownership.Owned(_)  => Reply.NotOwner(before.claimRev)
                case Ownership.Unowned   => Reply.NotOwner(before.claimRev)

  /**
   * The pure persistence effect of a reply. Only [[Reply.Claimed]] and [[Reply.Released]] change
   * state; every refusal and no-op is [[Effect.NoChange]]. The mutating effects carry the new
   * revision, which the deciding rules guarantee is exactly `before.claimRev + 1`.
   */
  def effect(reply: Reply): Effect = reply match
    case Reply.Claimed(rev)   => Effect.TakeOwnership(rev)
    case Reply.Released(rev)  => Effect.ReleaseOwnership(rev)
    case Reply.Conflict(_, _) => Effect.NoChange
    case Reply.Unchanged(_)   => Effect.NoChange
    case Reply.AlreadyClaimed(_, _) => Effect.NoChange
    case Reply.NotOwner(_)    => Effect.NoChange
    case Reply.RevisionExhausted(_) => Effect.NoChange
    case Reply.Unavailable    => Effect.NoChange
    case Reply.Blocked        => Effect.NoChange