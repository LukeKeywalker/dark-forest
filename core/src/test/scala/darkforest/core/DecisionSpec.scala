package darkforest.core

/**
 * Pure decision tests for the shared core, run on BOTH JVM and JS (rewrite plan §5: "JVM and JS
 * core tests"). Deterministic cases mirroring the plan's explicit generation set: fresh, stale,
 * future, no-op, forbidden, exhausted and change-back. The property-based conformance against the
 * memory and PostgreSQL interpreters lives in `laws` (ScalaCheck/Discipline).
 */
class DecisionSpec extends munit.FunSuite:

  private val ana = ActorId("ana")
  private val ben = ActorId("ben")
  private val oak = WorkspaceId("oak")
  private val conv = ConversationId("conv-oak-target")

  private def free(rev: Long = 7): ConversationState =
    ConversationState(conv, oak, ConversationStatus.Failed, archived = false, hidden = false,
      Ownership.Unowned, rev)

  private def held(by: ActorId, rev: Long = 7): ConversationState =
    free(rev).copy(ownership = Ownership.Owned(by))

  test("fresh eligible claim on a free conversation succeeds at rev+1") {
    val r = Decision.decide(free(7), ana, Eligibility.Eligible, Intent.Claim(7))
    assertEquals(r, Reply.Claimed(8))
    assertEquals(Decision.effect(r), Effect.TakeOwnership(8))
  }

  test("stale observation (observed below current) is a Conflict with a fresh view") {
    val r = Decision.decide(free(9), ana, Eligibility.Eligible, Intent.Claim(7))
    assertEquals(r, Reply.Conflict(Ownership.Unowned, 9))
    assertEquals(Decision.effect(r), Effect.NoChange)
  }

  test("future observation (observed above current) is also a Conflict") {
    val r = Decision.decide(free(7), ana, Eligibility.Eligible, Intent.Claim(8))
    assertEquals(r, Reply.Conflict(Ownership.Unowned, 7))
  }

  test("claim by the current owner is an Unchanged no-op at the same revision") {
    val r = Decision.decide(held(ana, 8), ana, Eligibility.Eligible, Intent.Claim(8))
    assertEquals(r, Reply.Unchanged(8))
    assertEquals(Decision.effect(r), Effect.NoChange)
  }

  test("claim by another person while held is AlreadyClaimed, no change") {
    val r = Decision.decide(held(ana, 8), ben, Eligibility.Eligible, Intent.Claim(8))
    assertEquals(r, Reply.AlreadyClaimed(ana, 8))
    assertEquals(Decision.effect(r), Effect.NoChange)
  }

  test("release by a non-owner is NotOwner, no change") {
    val r = Decision.decide(held(ana, 8), ben, Eligibility.Eligible, Intent.Release(8))
    assertEquals(r, Reply.NotOwner(8))
    assertEquals(Decision.effect(r), Effect.NoChange)
  }

  test("release by the owner succeeds at rev+1 and clears ownership") {
    val r = Decision.decide(held(ana, 8), ana, Eligibility.Eligible, Intent.Release(8))
    assertEquals(r, Reply.Released(9))
    assertEquals(Decision.effect(r), Effect.ReleaseOwnership(9))
  }

  test("unauthorized eligibility never identifies the owner") {
    val r = Decision.decide(held(ana, 8), ben, Eligibility.Unauthorized, Intent.Claim(8))
    assertEquals(r, Reply.Unavailable)
    assertEquals(Decision.effect(r), Effect.NoChange)
  }

  test("ineligible lifecycle and pending protected action are Blocked") {
    assertEquals(Decision.decide(free(), ana, Eligibility.IneligibleLifecycle, Intent.Claim(7)), Reply.Blocked)
    assertEquals(Decision.decide(free(), ana, Eligibility.PendingProtectedAction, Intent.Claim(7)), Reply.Blocked)
  }

  test("a change at the maximum revision is RevisionExhausted, never wraps") {
    val max = Decision.MaxClaimRev
    val r = Decision.decide(free(max), ana, Eligibility.Eligible, Intent.Claim(max))
    assertEquals(r, Reply.RevisionExhausted(max))
    assertEquals(Decision.effect(r), Effect.NoChange)
    val rel = Decision.decide(held(ana, max), ana, Eligibility.Eligible, Intent.Release(max))
    assertEquals(rel, Reply.RevisionExhausted(max))
  }

  test("change-back: after release and reclaim, the old tab's stale release still fails") {
    // Ana holds at 8, releases at 9, reclaims at 10; her old tab submits Release(observed=8).
    val reclaimed = held(ana, 10)
    val stale = Decision.decide(reclaimed, ana, Eligibility.Eligible, Intent.Release(8))
    assertEquals(stale, Reply.Conflict(Ownership.Owned(ana), 10))
    assertEquals(Decision.effect(stale), Effect.NoChange)
    // A fresh release at the true revision still works for the owner.
    val fresh = Decision.decide(reclaimed, ana, Eligibility.Eligible, Intent.Release(10))
    assertEquals(fresh, Reply.Released(11))
  }

  test("effect is NoChange for every refusal and no-op reply") {
    val noChange: List[Reply] = List(
      Reply.Unavailable, Reply.Blocked, Reply.Conflict(Ownership.Unowned, 1),
      Reply.Unchanged(1), Reply.AlreadyClaimed(ana, 1), Reply.NotOwner(1),
      Reply.RevisionExhausted(1),
    )
    noChange.foreach(r => assertEquals(Decision.effect(r), Effect.NoChange, s"effect of $r"))
  }

  test("ReplyKind mirrors the wire Outcome vocabulary") {
    assertEquals(ReplyKind.of(Reply.Claimed(1)), "claimed")
    assertEquals(ReplyKind.of(Reply.Released(1)), "released")
    assertEquals(ReplyKind.of(Reply.Conflict(Ownership.Owned(ana), 2)), "conflict")
    assertEquals(ReplyKind.observedOwner(Reply.AlreadyClaimed(ben, 3)), Some(ben))
    assertEquals(ReplyKind.observedOwner(Reply.Conflict(Ownership.Owned(ana), 3)), Some(ana))
    assertEquals(ReplyKind.observedRev(Reply.Conflict(Ownership.Unowned, 5)), 5L)
  }