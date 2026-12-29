package darkforest.browser

import darkforest.wire.Counter

/**
 * M9 lane [DF-M9-LIVE-CREATE] — the additive M7 policy gate for the
 * resolve/row mismatch ([[M7ClaimPolicy]] `targetMismatch`).
 *
 * The AUTHORITATIVE M9 store exposes the exact child on resolve AND on the
 * window; the client never substitutes a cached badge or a root for a
 * different resolved conversation or a newer revision. A mismatch FAILS
 * the claim/release actions CLOSED with the honest Refresh prompt — the
 * explicit Refresh ladder stays. The gate is ADDITIVE (default false):
 * every frozen caller and the frozen M7 coverage are byte-identical.
 *
 * Synthetic fixtures ONLY.
 */
final class M9ClaimMismatchSpec extends munit.FunSuite:

  private def base(targetMismatch: Boolean): M7ClaimPolicy.Facts =
    M7ClaimPolicy.Facts(
      hasSelection = true,
      hasConversation = true,
      grantClaim = true,
      connected = true,
      actor = Some("actor-alpha-synthetic"),
      owner = Some("actor-alpha-synthetic"),
      pinnedRev = Some(Counter.of("3").get),
      liveRev = Some(Counter.of("3").get),
      visible = true,
      refreshing = false,
      pending = false,
      hiddenPrimary = false,
      targetMismatch = targetMismatch,
    )

  test("the default (frozen) facts are byte-identical: no mismatch gate") {
    val d = M7ClaimPolicy.decide(base(targetMismatch = false))
    // Self-owned at the pinned revision: Release is the valid action.
    assert(d.releaseEnabled)
    assert(!d.claimEnabled)
    assertEquals(d.blockedClaim,
      Some("you already own this claim — Release is the valid action"))
  }

  test("a resolve/row mismatch fails claim/release CLOSED; the Refresh ladder stays") {
    val d = M7ClaimPolicy.decide(base(targetMismatch = true))
    assert(!d.claimEnabled && !d.releaseEnabled)
    assert(d.blockedClaim.exists(_.contains("Refresh selection first")))
    assert(d.blockedRelease.exists(_.contains("Refresh selection first")))
    assert(d.refreshEnabled, "the explicit Refresh ladder stays open")
    assert(!d.stale, "a mismatch is NOT a stale revision — no false cause")
  }

  test("the mismatch reason is the FIRST honest cause behind the frozen ladder") {
    // Hidden primary keeps priority (the F3 alert is the surface).
    val hidden = M7ClaimPolicy.decide(base(targetMismatch = true).copy(hiddenPrimary = true))
    assert(hidden.blockedClaim.exists(_.contains("filter-hidden")))
    // A pending receipt outranks the mismatch notice.
    val pending = M7ClaimPolicy.decide(base(targetMismatch = true).copy(
      pending = true))
    assert(pending.blockedClaim.exists(_.contains("still pending")))
  }