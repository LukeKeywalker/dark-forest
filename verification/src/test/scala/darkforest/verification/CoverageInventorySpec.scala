package darkforest.verification

import darkforest.core.*

/**
 * M1 coverage inventory (coordinator review). Pins that the decision vocabulary is *completely*
 * exercised: every one of the nine [[Reply]] kinds is produced by a concrete probe, each maps to
 * its stable audit/wire [[ReplyKind]] string, and the pure [[Decision.effect]] split identifies
 * exactly the two mutating kinds. This is the inventory the M1 conformance suite is measured
 * against — if a reply kind ever became unreachable (or a probe stopped matching), this fails.
 *
 * The store-level ineligible path (an explicitly ARCHIVED conversation folded by `Policy` into
 * `IneligibleLifecycle` → `Blocked`) is exercised in `laws/ScenarioConformanceSpec`; here the
 * blocked probe uses the eligibility that folding produces.
 */
class CoverageInventorySpec extends munit.FunSuite:

  private val target = SyntheticSeed.targetConv
  private val oak = SyntheticSeed.oak
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben

  private def st(
      ownership: Ownership,
      rev: Long,
      status: ConversationStatus = ConversationStatus.Failed,
      archived: Boolean = false,
  ): ConversationState =
    ConversationState(target, oak, status, archived, hidden = false, ownership = ownership, claimRev = rev)

  /** (audit/wire kind, expected reply, state, actor, eligibility, intent). */
  private val inventory
      : List[(String, Reply, ConversationState, ActorId, Eligibility, Intent)] =
    List(
      ("unavailable", Reply.Unavailable,
        st(Ownership.Unowned, 7), ana, Eligibility.Unauthorized, Intent.Claim(7)),
      ("blocked", Reply.Blocked,
        st(Ownership.Unowned, 0), ana, Eligibility.IneligibleLifecycle, Intent.Claim(0)),
      ("conflict", Reply.Conflict(Ownership.Owned(ana), 8),
        st(Ownership.Owned(ana), 8), ben, Eligibility.Eligible, Intent.Claim(7)),
      ("unchanged", Reply.Unchanged(8),
        st(Ownership.Owned(ana), 8), ana, Eligibility.Eligible, Intent.Claim(8)),
      ("alreadyClaimed", Reply.AlreadyClaimed(ana, 8),
        st(Ownership.Owned(ana), 8), ben, Eligibility.Eligible, Intent.Claim(8)),
      ("notOwner", Reply.NotOwner(8),
        st(Ownership.Owned(ana), 8), ben, Eligibility.Eligible, Intent.Release(8)),
      ("revisionExhausted", Reply.RevisionExhausted(Decision.MaxClaimRev),
        st(Ownership.Unowned, Decision.MaxClaimRev), ana, Eligibility.Eligible, Intent.Claim(Decision.MaxClaimRev)),
      ("claimed", Reply.Claimed(8),
        st(Ownership.Unowned, 7), ana, Eligibility.Eligible, Intent.Claim(7)),
      ("released", Reply.Released(8),
        st(Ownership.Owned(ana), 7), ana, Eligibility.Eligible, Intent.Release(7)),
    )

  private val allKinds: Set[String] =
    Set("unavailable", "blocked", "conflict", "unchanged", "alreadyClaimed",
        "notOwner", "revisionExhausted", "claimed", "released")

  test("coverage inventory: every reply kind in the closed vocabulary is exercised") {
    inventory.foreach { case (kind, expected, state, actor, eligibility, intent) =>
      val actual = Decision.decide(state, actor, eligibility, intent)
      assertEquals(actual, expected, s"decision for reply kind '$kind'")
      assertEquals(ReplyKind.of(actual), kind, s"audit/wire kind for '$kind'")
    }
    assertEquals(inventory.map(_._1).toSet, allKinds, "inventory must cover the full reply vocabulary")
  }

  test("coverage inventory: the effect split marks exactly Claimed/Released as mutating") {
    val mutatingKinds = inventory
      .collect { case (kind, reply, _, _, _, _) if Decision.effect(reply) != Effect.NoChange => kind }
      .toSet
    assertEquals(mutatingKinds, Set("claimed", "released"))
    // …and every other inventory kind is a pure NoChange.
    val noChangeKinds = inventory
      .collect { case (kind, reply, _, _, _, _) if Decision.effect(reply) == Effect.NoChange => kind }
      .toSet
    val expectedNoChangeKinds: Set[String] = allKinds -- Set("claimed", "released")
    assertEquals(noChangeKinds, expectedNoChangeKinds)
  }

  test("coverage inventory: the pending-protected-action eligibility also blocks") {
    val reply = Decision.decide(st(Ownership.Unowned, 7), ana, Eligibility.PendingProtectedAction, Intent.Claim(7))
    assertEquals(reply, Reply.Blocked: Reply)
    assertEquals(ReplyKind.of(reply), "blocked")
  }