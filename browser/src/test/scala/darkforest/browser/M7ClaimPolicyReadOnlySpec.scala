package darkforest.browser

import darkforest.screen.ObservedClaim
import darkforest.wire.{ClaimBadge, Counter, WireIntent}

/**
 * M8 lane E — browser-module unit tests for the READ-ONLY gating of the
 * inspector claim/action triplet ([[M7ClaimPolicy]]).
 *
 * PINS THE FROZEN CONTRACT (browser/contract.md §4 + m7-drafts/
 * claim-policy.md): a private read-only surface NEVER offers a write —
 * every session without the exact "Claim" grant is view-only (fail closed,
 * closed grant vocabulary, honest blocking reasons, never a false cause);
 * a missing/absent LIVE observation fails closed (never guessed from a
 * stale record); a stale pin keeps BOTH mutations closed until an explicit
 * Refresh; the pin is never re-captured automatically; and the F3
 * filter-hidden primary closes ALL THREE families. The valid worker paths
 * (free -> Claim, self-owned -> Release) stay enabled — existing demo/test
 * behavior is preserved by the same gates.
 *
 * Synthetic fixtures only: demo conversation ids and actor names from the
 * public seed vocabulary (ana/ben/rae, conv-oak-target); no real data, no
 * credentials, no services.
 */
final class M7ClaimPolicyReadOnlySpec extends munit.FunSuite:

  // ---------------------------------------------------------------- fixtures

  private val Conv = "conv-oak-target"

  private def counter(s: String): Counter =
    Counter.of(s).getOrElse(fail(s"bad counter fixture: $s"))

  private def stateWith(
      grants: Set[String] = Set("Read", "Claim"),
      connection: Model.ConnectionState = Model.ConnectionState.Connected,
      actor: Option[String] = Some("ana"),
      selection: Option[Model.Selection] =
        Some(Model.Selection("n-oak-old", Some(Conv), Some(counter("7")))),
      pending: Map[String, Model.PendingCommand] = Map.empty,
  ): Model.State =
    Model.State(
      connection = connection,
      actor = actor,
      grants = grants,
      selection = selection,
      pending = pending,
    )

  private def freeBadge(rev: String): Option[ClaimBadge] =
    Some(ClaimBadge(None, counter(rev)))

  private def ownedBadge(owner: String, rev: String): Option[ClaimBadge] =
    Some(ClaimBadge(Some(owner), counter(rev)))

  private def decide(
      s: Model.State,
      live: Option[ClaimBadge],
      visible: Boolean = true,
      refreshing: Boolean = false,
      hiddenPrimary: Boolean = false,
  ): M7ClaimPolicy.Decision =
    M7ClaimPolicy.decide(
      M7ClaimPolicy.facts(s, live, visible, refreshing, hiddenPrimary))

  // ---------------------------------------------------------------- read-only sessions

  test("a session WITHOUT the Claim grant is view-only (reader): honest reason, no mutation offered") {
    // rae: Read only. The row is free and fresh, yet NO mutation is offered.
    val d = decide(
      stateWith(grants = Set("Read"), actor = Some("rae")),
      freeBadge("7"),
    )
    assertEquals(d.ownership, M7ClaimPolicy.Ownership.Free)
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.blockedClaim, Some("this session has no Claim grant"))
    assertEquals(d.blockedRelease, Some("this session has no Claim grant"))
    // Read access itself is intact: the free readout and the explicit
    // Refresh path stay (recapture is a read-axis action, not a mutation).
    assertEquals(d.ownerReadout, Some("Free"))
    assertEquals(d.refreshEnabled, true)
    assertEquals(d.stale, false)
  }

  test("the grant vocabulary is CLOSED: an unknown or wrongly-cased grant stays read-only") {
    val weird = decide(stateWith(grants = Set("Write")), freeBadge("7"))
    assertEquals(weird.claimEnabled, false)
    assertEquals(weird.blockedClaim, Some("this session has no Claim grant"))
    val lower = decide(stateWith(grants = Set("read", "claim")), freeBadge("7"))
    assertEquals(lower.claimEnabled, false)
    assertEquals(lower.blockedClaim, Some("this session has no Claim grant"))
    // The exact seed vocabulary still works (demo/test behavior preserved).
    val seeded = decide(stateWith(grants = Set("Read", "Claim", "Plant")), freeBadge("7"))
    assertEquals(seeded.claimEnabled, true)
  }

  test("a disconnected session offers no mutation (fail closed)") {
    val d = decide(
      stateWith(connection = Model.ConnectionState.Disconnected),
      freeBadge("7"),
    )
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.blockedClaim, Some("not connected to the server"))
  }

  test("a row without a LIVE claim observation fails closed (never guessed from a stale record)") {
    // The row is absent from the live window (visible=false).
    val notVisible = decide(stateWith(), freeBadge("7"), visible = false)
    assertEquals(notVisible.ownership, M7ClaimPolicy.Ownership.NoObservation)
    assertEquals(notVisible.claimEnabled, false)
    assertEquals(notVisible.releaseEnabled, false)
    assertEquals(notVisible.blockedClaim,
      Some("the selected row carries no live claim observation"))
    assertEquals(notVisible.ownerReadout, None)
    // Visible but carrying NO badge: the same fail-closed NoObservation.
    val noBadge = decide(stateWith(), None)
    assertEquals(noBadge.ownership, M7ClaimPolicy.Ownership.NoObservation)
    assertEquals(noBadge.claimEnabled, false)
    assertEquals(noBadge.blockedClaim,
      Some("the selected row carries no live claim observation"))
  }

  // ---------------------------------------------------------------- stale pin ladder

  test("a stale pin keeps BOTH mutations closed; Refresh is the single valid action") {
    val d = decide(stateWith(), freeBadge("9")) // pin 7, live 9
    assertEquals(d.stale, true)
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.refreshPrompt, true)
    assertEquals(d.refreshEnabled, true)
    assertEquals(d.blockedClaim,
      Some("the pinned revision differs from the live revision — Refresh selection first"))
    // The pin is NEVER re-captured automatically: the decision itself does
    // not move it (pure derivation over the immutable facts).
  }

  test("a MISSING pin cannot act (no pin == stale ladder, Refresh first)") {
    val noPin = decide(
      stateWith(selection = Some(Model.Selection("n-oak-old", Some(Conv), None))),
      freeBadge("7"),
    )
    assertEquals(noPin.stale, true)
    assertEquals(noPin.claimEnabled, false)
    assertEquals(noPin.refreshPrompt, true)
    assertEquals(noPin.blockedClaim,
      Some("the pinned revision differs from the live revision — Refresh selection first"))
  }

  test("after an OWN claim succeeds: self-owned + stale pin keeps Release closed until explicit Refresh") {
    // Badge updated (owner self, live N+1) while the pin stays N.
    val d = decide(stateWith(actor = Some("ana")), ownedBadge("ana", "8")) // pin 7, live 8
    assertEquals(d.ownership, M7ClaimPolicy.Ownership.OwnedBySelf)
    assertEquals(d.stale, true)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.refreshPrompt, true)
    assertEquals(d.ownerReadout, Some("ana"))
    assertEquals(d.blockedRelease,
      Some("the pinned revision differs from the live revision — Refresh selection first"))
    // After the explicit Refresh re-pin (pin 8 == live 8) Release opens.
    val refreshed = decide(
      stateWith(
        selection = Some(Model.Selection("n-oak-old", Some(Conv), Some(counter("8")))),
        actor = Some("ana"),
      ),
      ownedBadge("ana", "8"),
    )
    assertEquals(refreshed.releaseEnabled, true)
    assertEquals(refreshed.claimEnabled, false)
  }

  test("counter comparison is lossless above 2^53 (string/BigInt, never a JS number)") {
    val big = "9007199254740993" // 2^53 + 1
    val next = "9007199254740992" // 2^53 — a JS Number would collide with big
    val stale = decide(
      stateWith(selection = Some(Model.Selection("n", Some(Conv), Some(counter(big))))),
      freeBadge(next),
    )
    assertEquals(stale.stale, true)
    assertEquals(stale.claimEnabled, false)
    val equal = decide(
      stateWith(selection = Some(Model.Selection("n", Some(Conv), Some(counter(big))))),
      freeBadge(big),
    )
    assertEquals(equal.stale, false)
    assertEquals(equal.claimEnabled, true)
  }

  // ---------------------------------------------------------------- in-flight and hidden gates

  test("a refresh-selection resolve in flight closes both mutations") {
    val d = decide(stateWith(), freeBadge("7"), refreshing = true)
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.blockedClaim,
      Some("a refresh-selection resolve is in flight for this selection"))
  }

  test("a pending claim/release receipt FOR THIS conversation closes both mutations") {
    val pendingClaim = Map(
      "cmd-1" -> Model.PendingCommand("cmd-1",
        WireIntent.ClaimConversation(ObservedClaim(Conv, 7))),
    )
    val d = decide(stateWith(pending = pendingClaim), freeBadge("7"))
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.blockedClaim,
      Some("a claim/release receipt for this conversation is still pending"))
    // A pending receipt for a DIFFERENT conversation does not block.
    val pendingOther = Map(
      "cmd-1" -> Model.PendingCommand("cmd-1",
        WireIntent.ReleaseClaim(ObservedClaim("conv-other", 3))),
    )
    val other = decide(stateWith(pending = pendingOther), freeBadge("7"))
    assertEquals(other.claimEnabled, true)
  }

  test("the F3 filter-hidden primary closes ALL THREE families") {
    val d = decide(stateWith(), freeBadge("7"), hiddenPrimary = true)
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.refreshEnabled, false)
    assertEquals(d.ownerReadout, None)
    assertEquals(d.blockedClaim,
      Some("the selection is filter-hidden — Reveal or Clear it first"))
    assertEquals(d.refreshPrompt, false)
  }

  // ---------------------------------------------------------------- ownership matrix (worker paths preserved)

  test("eligible free row (pin == live): Claim is the valid action; Release is closed with the honest reason") {
    val d = decide(stateWith(), freeBadge("7"))
    assertEquals(d.ownership, M7ClaimPolicy.Ownership.Free)
    assertEquals(d.claimEnabled, true)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.blockedClaim, None)
    assertEquals(d.blockedRelease,
      Some("the conversation is free — Claim is the valid action"))
    assertEquals(d.ownerReadout, Some("Free"))
  }

  test("self-owned row (pin == live): Release is the valid action; Claim is closed with the honest reason") {
    val d = decide(stateWith(actor = Some("ana")), ownedBadge("ana", "7"))
    assertEquals(d.ownership, M7ClaimPolicy.Ownership.OwnedBySelf)
    assertEquals(d.releaseEnabled, true)
    assertEquals(d.claimEnabled, false)
    assertEquals(d.blockedRelease, None)
    assertEquals(d.blockedClaim,
      Some("you already own this claim — Release is the valid action"))
    assertEquals(d.ownerReadout, Some("ana"))
  }

  test("teammate-owned row is view only (no invalid mutation is offered)") {
    val d = decide(stateWith(actor = Some("ana")), ownedBadge("ben", "7"))
    assertEquals(d.ownership, M7ClaimPolicy.Ownership.OwnedByOther)
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.blockedClaim,
      Some("the conversation is owned by someone else — view only"))
    assertEquals(d.blockedRelease,
      Some("only the owner can release — view only"))
    assertEquals(d.ownerReadout, Some("ben"))
  }

  test("an unknown actor (pre-welcome) with an owner fails closed to OwnedByOther — never guessed as self") {
    val d = decide(stateWith(actor = None), ownedBadge("ana", "7"))
    assertEquals(d.ownership, M7ClaimPolicy.Ownership.OwnedByOther)
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.blockedClaim,
      Some("the conversation is owned by someone else — view only"))
  }

  // ---------------------------------------------------------------- selection edge cases

  test("no selection: nothing is selectable, the honest reason is 'no conversation selected'") {
    val d = decide(stateWith(selection = None), freeBadge("7"))
    assertEquals(d.ownership, M7ClaimPolicy.Ownership.NoSelection)
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    assertEquals(d.refreshEnabled, false)
    assertEquals(d.blockedClaim, Some("no conversation selected"))
    assertEquals(d.ownerReadout, None)
  }

  test("a selection without a conversation is not actionable") {
    val d = decide(
      stateWith(selection = Some(Model.Selection("n-oak-old", None, Some(counter("7"))))),
      freeBadge("7"),
    )
    assertEquals(d.ownership, M7ClaimPolicy.Ownership.NoSelection)
    assertEquals(d.claimEnabled, false)
    assertEquals(d.releaseEnabled, false)
    // Refresh stays available exactly when a selection exists (frozen).
    assertEquals(d.refreshEnabled, true)
  }