package darkforest.verification.proofs

import darkforest.core.*

/**
 * Stainless proof harness for the DarkForest claim decision (rewrite plan §5 "How a change earns
 * confidence"). This is a SEPARATE build that consumes the EXACT production sources
 * `core/src/main/scala/darkforest/core/{Ids,Model,Decision}.scala` verbatim; the production
 * decision itself carries no proof obligations.
 *
 * Each `def` below is a named proof obligation. Run via `tools/engine/run-stainless.sh`, which
 * compiles these together with the exact core sources and the pinned Stainless 0.11.6 dotty
 * standalone. `require`/`assert` here are Stainless contracts/assertions (Predef), checked by the
 * SMT-backed verifier; an invalid or missing obligation fails the run.
 *
 * Obligations (plan §5): fresh eligible acquisition succeeds when capacity remains; only an owner
 * can release; a real change increments exactly once; stale requests preserve state; and two
 * serialized claims at the same revision cannot both win.
 */
object ClaimProofs:

  // 1. A fresh, eligible claim on a free conversation with remaining capacity succeeds and
  //    takes ownership at exactly revision+1.
  def freshEligibleAcquisitionSucceeds(before: ConversationState, actor: ActorId): Unit = {
    require(before.ownership == Ownership.Unowned)
    require(before.claimRev < Decision.MaxClaimRev)
    val reply = Decision.decide(before, actor, Eligibility.Eligible, Intent.Claim(before.claimRev))
    assert(reply == Reply.Claimed(before.claimRev + 1))
    assert(Decision.effect(reply) == Effect.TakeOwnership(before.claimRev + 1))
  }

  // 2. Only the owner can release: the owner's release succeeds; a foreign release is refused
  //    with no state change.
  def onlyOwnerCanRelease(before: ConversationState, owner: ActorId, foreign: ActorId): Unit = {
    require(before.ownership == Ownership.Owned(owner))
    require(before.claimRev < Decision.MaxClaimRev)
    require(foreign != owner)
    val ownerReply = Decision.decide(before, owner, Eligibility.Eligible, Intent.Release(before.claimRev))
    assert(ownerReply == Reply.Released(before.claimRev + 1))
    assert(Decision.effect(ownerReply) == Effect.ReleaseOwnership(before.claimRev + 1))
    val foreignReply = Decision.decide(before, foreign, Eligibility.Eligible, Intent.Release(before.claimRev))
    assert(foreignReply == Reply.NotOwner(before.claimRev))
    assert(Decision.effect(foreignReply) == Effect.NoChange)
  }

  // 3. ANY changed effect increments the revision by exactly one — for ARBITRARY ownership and
  //    actor, not only a free claim with capacity. A mutating claim/release always lands on
  //    `claimRev + 1`; every no-op / refusal (owner re-claim, foreign hold, non-owner release,
  //    exhausted counter) is NoChange and never increments.
  def realChangeIncrementsExactlyOnce(before: ConversationState, actor: ActorId): Unit = {
    // Claim at the current revision: whatever the outcome, a mutating effect is exactly +1.
    val claimEffect = Decision.effect(
      Decision.decide(before, actor, Eligibility.Eligible, Intent.Claim(before.claimRev)))
    val claimIncrements = claimEffect match
      case Effect.TakeOwnership(rev)    => rev == before.claimRev + 1
      case Effect.ReleaseOwnership(rev) => rev == before.claimRev + 1
      case Effect.NoChange              => true
    assert(claimIncrements)
    // Release at the current revision: whatever the outcome, a mutating effect is exactly +1.
    val releaseEffect = Decision.effect(
      Decision.decide(before, actor, Eligibility.Eligible, Intent.Release(before.claimRev)))
    val releaseIncrements = releaseEffect match
      case Effect.TakeOwnership(rev)    => rev == before.claimRev + 1
      case Effect.ReleaseOwnership(rev) => rev == before.claimRev + 1
      case Effect.NoChange              => true
    assert(releaseIncrements)
  }

  // 6. For ARBITRARY ownership and actor, a release effect can only be produced when the actor is
  //    the current owner: releasing is never granted to a non-owner, and no other reply yields a
  //    ReleaseOwnership effect. (Generalises proof 2 from a fixed owner/foreign pair to all inputs.)
  def releaseEffectRequiresOwnership(before: ConversationState, actor: ActorId): Unit = {
    val reply = Decision.decide(before, actor, Eligibility.Eligible, Intent.Release(before.claimRev))
    val released = Decision.effect(reply) match
      case Effect.ReleaseOwnership(_) => true
      case _                          => false
    // A release effect arises only for the owner; equivalently a non-owner never sees one.
    assert(!released || before.ownership == Ownership.Owned(actor))
  }

  // 4. A stale observation (revision differs) is refused with a fresh view and never changes
  //    state — for both claim and release intents.
  def staleRequestsPreserveState(before: ConversationState, actor: ActorId, staleRev: Long): Unit = {
    require(staleRev != before.claimRev)
    val claim = Decision.decide(before, actor, Eligibility.Eligible, Intent.Claim(staleRev))
    assert(claim == Reply.Conflict(before.ownership, before.claimRev))
    assert(Decision.effect(claim) == Effect.NoChange)
    val release = Decision.decide(before, actor, Eligibility.Eligible, Intent.Release(staleRev))
    assert(release == Reply.Conflict(before.ownership, before.claimRev))
    assert(Decision.effect(release) == Effect.NoChange)
  }

  // 5. Two serialized claims at the same revision cannot both win: the first takes ownership; the
  //    second is either a stale Conflict or an AlreadyClaimed, never a second Claimed.
  def twoSerializedClaimsCannotBothWin(before: ConversationState, first: ActorId, second: ActorId): Unit = {
    require(before.ownership == Ownership.Unowned)
    require(before.claimRev < Decision.MaxClaimRev)
    require(first != second)
    val r1 = Decision.decide(before, first, Eligibility.Eligible, Intent.Claim(before.claimRev))
    assert(r1 == Reply.Claimed(before.claimRev + 1))
    val after = before.copy(ownership = Ownership.Owned(first), claimRev = before.claimRev + 1)
    // Second actor at the ORIGINAL (now stale) revision: Conflict, not Claimed.
    val stale = Decision.decide(after, second, Eligibility.Eligible, Intent.Claim(before.claimRev))
    assert(stale == Reply.Conflict(Ownership.Owned(first), after.claimRev))
    assert(Decision.effect(stale) == Effect.NoChange)
    // Second actor at the FRESH revision: AlreadyClaimed, not Claimed.
    val fresh = Decision.decide(after, second, Eligibility.Eligible, Intent.Claim(after.claimRev))
    assert(fresh == Reply.AlreadyClaimed(first, after.claimRev))
    assert(Decision.effect(fresh) == Effect.NoChange)
  }