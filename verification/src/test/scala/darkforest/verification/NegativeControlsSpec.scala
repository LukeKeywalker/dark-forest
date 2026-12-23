package darkforest.verification

import darkforest.core.*

/**
 * Negative controls for M1 (coordinator review: "Include no-op reply 'Unchanged' label mutant
 * along with the other 2 controls"). Each control re-implements the shared decision with exactly
 * one planted bug, then proves a conformance probe DETECTS it: the real [[Decision.decide]] gives
 * the correct reply while the mutant gives a different, wrong one. If a mutant were ever to slip
 * through a probe, the probe (and therefore the conformance suite) would be inadequate — these
 * controls fail closed when that happens.
 *
 *   1. Unchanged-label mutant — the owner no-op is mislabelled as a fresh `Claimed`.
 *   2. Overflow mutant       — the `MaxClaimRev` guard is dropped, so the counter wraps.
 *   3. Conflict-owner mutant — a stale claim reports a stale/unowned view instead of the fresh one.
 */
class NegativeControlsSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val target = SyntheticSeed.targetConv
  private val oak = SyntheticSeed.oak
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben

  private def state(ownership: Ownership, rev: Long): ConversationState =
    ConversationState(target, oak, ConversationStatus.Failed, archived = false, hidden = false,
      ownership = ownership, claimRev = rev)

  /** The shared decision with one planted bug, selected by `kind` (1/2/3). */
  private def mutantDecision(
      kind: Int,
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
              if kind == 3 then Reply.Conflict(Ownership.Unowned, observedRev) // BUG: stale view
              else Reply.Conflict(before.ownership, before.claimRev)
            else
              before.ownership match
                case Ownership.Owned(by) if by == actor =>
                  if kind == 1 then Reply.Claimed(before.claimRev) // BUG: no-op mislabelled
                  else Reply.Unchanged(before.claimRev)
                case Ownership.Owned(by) => Reply.AlreadyClaimed(by, before.claimRev)
                case Ownership.Unowned =>
                  if kind == 2 then Reply.Claimed(before.claimRev + 1) // BUG: no overflow guard
                  else if before.claimRev >= Decision.MaxClaimRev then Reply.RevisionExhausted(before.claimRev)
                  else Reply.Claimed(before.claimRev + 1)
          case Intent.Release(observedRev) =>
            if observedRev != before.claimRev then Reply.Conflict(before.ownership, before.claimRev)
            else
              before.ownership match
                case Ownership.Owned(by) if by == actor =>
                  if before.claimRev >= Decision.MaxClaimRev then Reply.RevisionExhausted(before.claimRev)
                  else Reply.Released(before.claimRev + 1)
                case Ownership.Owned(_)  => Reply.NotOwner(before.claimRev)
                case Ownership.Unowned   => Reply.NotOwner(before.claimRev)

  test("negative control 1: the Unchanged-label mutant is detected by the owner-no-op probe") {
    val before = state(Ownership.Owned(ana), 8L)
    val intent = Intent.Claim(8L)
    val real = Decision.decide(before, ana, Eligibility.Eligible, intent)
    val mutant = mutantDecision(1, before, ana, Eligibility.Eligible, intent)
    assertEquals(real, Reply.Unchanged(8L): Reply) // the correct no-op label
    assert(mutant != real)                  // the mutant is detected …
    assertEquals(mutant, Reply.Claimed(8L): Reply) // … precisely by the planted mislabel
  }

  test("negative control 2: the overflow mutant is detected by the max-revision probe") {
    val before = state(Ownership.Unowned, Decision.MaxClaimRev)
    val intent = Intent.Claim(Decision.MaxClaimRev)
    val real = Decision.decide(before, ana, Eligibility.Eligible, intent)
    val mutant = mutantDecision(2, before, ana, Eligibility.Eligible, intent)
    assertEquals(real, Reply.RevisionExhausted(Decision.MaxClaimRev): Reply) // refuses, never wraps
    assert(mutant != real)
    // The unguarded mutant wraps the counter instead of refusing.
    assertEquals(mutant, Reply.Claimed(Decision.MaxClaimRev + 1): Reply)
  }

  test("negative control 3: the conflict-owner mutant is detected by the stale-claim probe") {
    val before = state(Ownership.Owned(ana), 8L)
    val intent = Intent.Claim(7L) // stale observation
    val real = Decision.decide(before, ben, Eligibility.Eligible, intent)
    val mutant = mutantDecision(3, before, ben, Eligibility.Eligible, intent)
    assertEquals(real, Reply.Conflict(Ownership.Owned(ana), 8L): Reply) // fresh authorised view
    assert(mutant != real)
    assertEquals(mutant, Reply.Conflict(Ownership.Unowned, 7L): Reply) // the planted stale view
  }