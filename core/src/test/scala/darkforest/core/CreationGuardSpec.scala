package darkforest.core

/**
 * Pure-vocabulary tests for the M9 live-create GUARD CONTRACT ([DF-M9-LIVE-CREATE];
 * core/CreationGuard.scala + core/CreationBinding.scala). Interpreter behavior (the PG store
 * gates, lock serialization, restart/replay races) is tested in postgres/
 * (PgCreationBindingSpec); this spec pins the shared pure contract BOTH the server and the
 * Canvas lanes consume — one authoritative evaluation, closed denials, per-conversation
 * ownership (no ancestor inheritance), expected-revision rechecks, no leases.
 */
class CreationGuardSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val otherForest = ForestId("other")
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae

  private val U1 = "6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9f"
  private val U2 = "1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081"

  private def binding(
      actor: ActorId = ana,
      uuid: String = U1,
      ref: String = "gw-subject-0001",
      f: ForestId = forest,
  ): VerifiedActorBinding = VerifiedActorBinding(f, uuid, actor, ref, 1000L)

  private def workerMembership(actor: ActorId = ana): Membership =
    Membership(forest, actor, oak, Set(StoreGrant.Read, StoreGrant.Claim, StoreGrant.Plant, StoreGrant.Manage))

  private def readerMembership(actor: ActorId = rae): Membership =
    Membership(forest, actor, oak, Set(StoreGrant.Read))

  private def dispatchFacts(
      actor: ActorId = ana,
      b: Option[VerifiedActorBinding] = Some(binding()),
      membership: Option[Membership] = Some(workerMembership()),
      workspaceRegistered: Boolean = true,
      profileRegistered: Boolean = true,
      profileGranted: Boolean = true,
      uuid: String = U1,
  ): DispatchGuardFacts = DispatchGuardFacts(
    actor = actor, binding = b, expectedForest = forest, expectedUuid = uuid,
    membership = membership, workspaceRegistered = workspaceRegistered,
    profileRegistered = profileRegistered, profileGranted = profileGranted,
  )

  private def conv(
      id: ConversationId = ConversationId("conv-a"),
      owner: Ownership = Ownership.Unowned,
      rev: Long = 0L,
      ws: WorkspaceId = oak,
  ): ConversationState = ConversationState(id, ws, ConversationStatus.Growing,
    archived = false, hidden = false, owner, rev)

  // ---- VerifiedActorBinding validation -------------------------------------------------

  test("identity reference is bounded and control-character-free") {
    assert(VerifiedActorBinding.validIdentityRef("gw-subject-0001"))
    assert(!VerifiedActorBinding.validIdentityRef(""))
    assert(!VerifiedActorBinding.validIdentityRef("x" * (VerifiedActorBinding.MaxIdentityRefLength + 1)))
    assert(VerifiedActorBinding.validIdentityRef("x" * VerifiedActorBinding.MaxIdentityRefLength))
    // C0 / DEL / C1 controls are refused (they can spoof log lines / carry private layout).
    assert(!VerifiedActorBinding.validIdentityRef("a\u0000b"))
    assert(!VerifiedActorBinding.validIdentityRef("a\u001Fb"))
    assert(!VerifiedActorBinding.validIdentityRef("a\u007Fb"))
    assert(!VerifiedActorBinding.validIdentityRef("a\u0085b"))
    // Ordinary (non-control) unicode is fine.
    assert(VerifiedActorBinding.validIdentityRef("subj-\u00e9\u00fc"))
  }

  test("binding validation enforces scope, canonical uuid and the reference bound") {
    val ok = binding()
    VerifiedActorBinding.validate(forest, U1, ok) // no throw
    // Scope mismatch against the call arguments.
    intercept[CreationBindingInvalid](VerifiedActorBinding.validate(otherForest, U1, ok))
    intercept[CreationBindingInvalid](VerifiedActorBinding.validate(forest, U2, ok))
    // Non-canonical uuid (the ONE exact definition — same as plant).
    intercept[CreationUuidInvalid](
      VerifiedActorBinding.validate(forest, "uuid-0001", binding(uuid = "uuid-0001")))
    // Empty / over-bound / control-character reference.
    intercept[CreationBindingInvalid](
      VerifiedActorBinding.validate(forest, U1, binding(ref = "")))
    intercept[CreationBindingInvalid](
      VerifiedActorBinding.validate(forest, U1, binding(ref = "x\u0000y")))
  }

  test("binding identity comparison excludes the informational clock") {
    val a = binding()
    val replay = a.copy(verifiedAt = 999999L)
    assert(VerifiedActorBinding.matches(a, forest, U1, ana, "gw-subject-0001"))
    assert(VerifiedActorBinding.matches(replay, forest, U1, ana, "gw-subject-0001"))
    assert(!VerifiedActorBinding.matches(a, forest, U1, ben, "gw-subject-0001"))
    assert(!VerifiedActorBinding.matches(a, forest, U1, ana, "gw-subject-0002"))
  }

  // ---- Dispatch gate -------------------------------------------------------------------

  test("dispatch gate allows a bound, granted, registered dispatch") {
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts()), GuardVerdict.Allow)
  }

  test("dispatch gate fails closed on a missing binding") {
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts(b = None)),
      GuardVerdict.Denied(GuardDenial.MissingBinding))
  }

  test("dispatch gate fails closed on an identity that does not match the reservation") {
    // Wrong actor (a substituted identity).
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts(b = Some(binding(actor = ben)))),
      GuardVerdict.Denied(GuardDenial.BindingMismatch))
    // Wrong forest / wrong uuid (the stable server identity scope).
    assertEquals(CreationGuard.evaluateDispatch(
        dispatchFacts(b = Some(binding(f = otherForest)))),
      GuardVerdict.Denied(GuardDenial.BindingMismatch))
    assertEquals(CreationGuard.evaluateDispatch(
        dispatchFacts(b = Some(binding(uuid = U2)))),
      GuardVerdict.Denied(GuardDenial.BindingMismatch))
  }

  test("dispatch gate rechecks CURRENT grants (Read+Plant) at the effect") {
    // No membership at all.
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts(membership = None)),
      GuardVerdict.Denied(GuardDenial.GrantsLost))
    // Reader only: Read without Plant.
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts(membership = Some(readerMembership()))),
      GuardVerdict.Denied(GuardDenial.GrantsLost))
    // Plant without Read is also lost (both required).
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts(
        membership = Some(Membership(forest, ana, oak, Set(StoreGrant.Plant))))),
      GuardVerdict.Denied(GuardDenial.GrantsLost))
  }

  test("dispatch gate checks the ACTUAL registered workspace/profile independently") {
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts(workspaceRegistered = false)),
      GuardVerdict.Denied(GuardDenial.WorkspaceUnavailable))
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts(profileRegistered = false)),
      GuardVerdict.Denied(GuardDenial.ProfileUnavailable))
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts(profileGranted = false)),
      GuardVerdict.Denied(GuardDenial.ProfileUnavailable))
  }

  test("dispatch gate denies identity BEFORE grants (deterministic precedence)") {
    // Unverified identity + lost grants: the identity denial wins.
    assertEquals(CreationGuard.evaluateDispatch(dispatchFacts(b = None, membership = None)),
      GuardVerdict.Denied(GuardDenial.MissingBinding))
    assertEquals(CreationGuard.evaluateDispatch(
        dispatchFacts(b = Some(binding(actor = ben)), membership = None)),
      GuardVerdict.Denied(GuardDenial.BindingMismatch))
  }

  // ---- Confirmation gate ----------------------------------------------------------------

  test("confirmation gate requires a binding matching the persisted requester") {
    val ok = ConfirmGuardFacts(ana, Some(binding()), forest, U1)
    assertEquals(CreationGuard.evaluateConfirm(ok), GuardVerdict.Allow)
    assertEquals(CreationGuard.evaluateConfirm(ok.copy(binding = None)),
      GuardVerdict.Denied(GuardDenial.MissingBinding))
    assertEquals(CreationGuard.evaluateConfirm(ok.copy(binding = Some(binding(actor = ben)))),
      GuardVerdict.Denied(GuardDenial.BindingMismatch))
    assertEquals(CreationGuard.evaluateConfirm(ok.copy(binding = Some(binding(uuid = U2)))),
      GuardVerdict.Denied(GuardDenial.BindingMismatch))
    assertEquals(CreationGuard.evaluateConfirm(ok.copy(binding = Some(binding(f = otherForest)))),
      GuardVerdict.Denied(GuardDenial.BindingMismatch))
  }

  test("confirmation gate carries NO grant facts (desync protection)") {
    // A revoke in flight never blocks an already-dispatched confirmation; ownership comes
    // from the persisted requester.
    val facts = ConfirmGuardFacts(rae, Some(binding()), forest, U1)
    // rae (reader) is NOT the requester — the mismatch denial is about identity, not grants.
    assertEquals(CreationGuard.evaluateConfirm(facts), GuardVerdict.Denied(GuardDenial.BindingMismatch))
    val permitted = ConfirmGuardFacts(ana, Some(binding()), forest, U1)
    assertEquals(CreationGuard.evaluateConfirm(permitted), GuardVerdict.Allow)
  }

  // ---- Ownership gate ------------------------------------------------------------------

  test("ownership gate refuses a missing conversation row") {
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Claim(0),
        OwnershipGuardFacts(ana, None, Some(workerMembership()))),
      GuardVerdict.Denied(GuardDenial.UnknownConversation))
  }

  test("ownership gate requires the CURRENT Read grant") {
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Claim(0),
        OwnershipGuardFacts(ana, Some(conv()), None)),
      GuardVerdict.Denied(GuardDenial.GrantsLost))
    // A Plant-only membership without Read is lost too.
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Claim(0),
        OwnershipGuardFacts(ana, Some(conv()),
          Some(Membership(forest, ana, oak, Set(StoreGrant.Plant))))),
      GuardVerdict.Denied(GuardDenial.GrantsLost))
  }

  test("ownership gate rechecks the expected revision on the EXACT row") {
    val state = conv(rev = 7L)
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Claim(6),
        OwnershipGuardFacts(ana, Some(state), Some(workerMembership()))),
      GuardVerdict.Denied(GuardDenial.StaleRevision))
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Release(6),
        OwnershipGuardFacts(ana, Some(state.copy(ownership = Ownership.Owned(ana))), Some(workerMembership()))),
      GuardVerdict.Denied(GuardDenial.StaleRevision))
    // The current revision is admitted (claim by any Read holder; the store's Decision
    // surface still answers Unchanged/AlreadyClaimed/Claimed).
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Claim(7),
        OwnershipGuardFacts(ana, Some(state), Some(workerMembership()))),
      GuardVerdict.Allow)
  }

  test("release is owner-only; a non-owner release is NotOwner (never automatic)") {
    val owned = conv(owner = Ownership.Owned(ana), rev = 3L)
    val facts = OwnershipGuardFacts(ben, Some(owned), Some(workerMembership()))
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Release(3), facts),
      GuardVerdict.Denied(GuardDenial.NotOwner))
    // The owner releases at the current revision.
    val ownerFacts = OwnershipGuardFacts(ana, Some(owned), Some(workerMembership()))
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Release(3), ownerFacts),
      GuardVerdict.Allow)
    // An unowned row: nobody releases it.
    val unowned = conv(rev = 0L)
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Release(0),
        OwnershipGuardFacts(ana, Some(unowned), Some(workerMembership()))),
      GuardVerdict.Denied(GuardDenial.NotOwner))
  }

  test("ownership is PER CONVERSATION: nested rows never inherit an ancestor's owner or revision") {
    // Parent root: owned by ana at rev 4. Child conversation: a DIFFERENT row, unowned at rev 0.
    val parent = conv(id = ConversationId("canvas-parent"), owner = Ownership.Owned(ana), rev = 4L)
    val child = conv(id = ConversationId("canvas-child"), owner = Ownership.Unowned, rev = 0L)
    // ben (teammate, Read) may claim the CHILD at its own revision — the parent's owner/rev
    // are irrelevant to the child's evaluation (no ancestor inheritance).
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Claim(0),
        OwnershipGuardFacts(ben, Some(child), Some(readerMembership()))),
      GuardVerdict.Allow)
    // The child is NOT owned: ben cannot release it; ana cannot release it either.
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Release(0),
        OwnershipGuardFacts(ben, Some(child), Some(readerMembership()))),
      GuardVerdict.Denied(GuardDenial.NotOwner))
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Release(0),
        OwnershipGuardFacts(ana, Some(child), Some(readerMembership()))),
      GuardVerdict.Denied(GuardDenial.NotOwner))
    // The parent evaluates on ITS OWN facts only.
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Release(4),
        OwnershipGuardFacts(ana, Some(parent), Some(readerMembership()))),
      GuardVerdict.Allow)
    assertEquals(CreationGuard.evaluateOwnership(OwnershipIntent.Release(4),
        OwnershipGuardFacts(ben, Some(parent), Some(readerMembership()))),
      GuardVerdict.Denied(GuardDenial.NotOwner))
  }

  // ---- Contract constants ---------------------------------------------------------------

  test("the guard contract pins the binding rule and the closed reason codes") {
    assert(CreationGuard.BindingRequiredBeforeDispatch)
    assertEquals(CreationGuard.BindingMissingReason, "bindingMissing")
    assertEquals(CreationGuard.BindingMismatchReason, "bindingMismatch")
    // The denial vocabulary is closed: every case is referenced by a stable name.
    assertEquals(GuardDenial.values.toList.map(_.toString).sorted, List(
      "BindingMismatch", "GrantsLost", "MissingBinding", "NotOwner",
      "ProfileUnavailable", "StaleRevision", "UnknownConversation", "WorkspaceUnavailable"))
  }