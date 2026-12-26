package darkforest.core

/**
 * Pure-vocabulary tests for the M4 Management algebra (tools/engine/m4-management.md, M4-A2
 * finalized). Interpreter behavior (atomicity, races, revocation, worker CAS) is tested in
 * memory/ and postgres/; this spec pins the shared pure helpers BOTH interpreters rely on:
 * batch validation, collision-free fingerprints, the per-target decision order, the effect
 * mapping, the ACTUAL Read+Manage grant fold, the minimal paginated My-claims fold and the
 * job-state transfer-blocking rule.
 */
class ManagementSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val maple = SyntheticSeed.maple
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae

  /** The synthetic target: Failed, unowned, revision 7, oak. */
  private def targetState(
      ownership: Ownership = Ownership.Unowned,
      claimRev: Long = SyntheticSeed.targetRev,
      archived: Boolean = false,
      hidden: Boolean = false,
  ): ConversationState =
    ConversationState(
      id = SyntheticSeed.targetConv,
      workspaceId = oak,
      status = ConversationStatus.Failed,
      archived = archived,
      hidden = hidden,
      ownership = ownership,
      claimRev = claimRev,
    )

  private val anaOwned7: ConversationState =
    targetState(ownership = Ownership.Owned(ana), claimRev = 7L)

  private def facts(
      manageState: ManageState = ManageState.Live,
      topLevel: Boolean = true,
      cascadeClean: Boolean = true,
      inFlight: Boolean = false,
  ): ManageFacts = ManageFacts(manageState, topLevel, cascadeClean, inFlight)

  private def pin(rev: Long = 7L): ManageTarget = ManageTarget(SyntheticSeed.targetConv, rev)

  private def request(
      action: ManageAction = ManageAction.Archive,
      targets: List[ManageTarget] = List(pin()),
      actor: ActorId = ana,
      commandId: CommandId = CommandId("cmd-m1"),
  ): ManageRequest = ManageRequest(forest, actor, commandId, action, targets)

  // ---- batch validation ----------------------------------------------------

  test("batch validation refuses empty, oversized and negative-revision batches before reservation") {
    ManageRequest.validate(request(targets = List.tabulate(ManageRequest.MaxBatchTargets)(i =>
      ManageTarget(ConversationId(s"conv-$i"), 7L))))
    intercept[ManageRequestError](ManageRequest.validate(request(targets = Nil)))
    intercept[ManageRequestError](
      ManageRequest.validate(
        request(targets = List.tabulate(ManageRequest.MaxBatchTargets + 1)(i =>
          ManageTarget(ConversationId(s"conv-$i"), 7L)))))
    intercept[ManageRequestError](
      ManageRequest.validate(request(targets = List(ManageTarget(SyntheticSeed.targetConv, -1L)))))
  }

  test("batch validation refuses a repeated conversation id even with identical pins") {
    val dup = List(pin(7L), pin(7L))
    intercept[ManageRequestError](ManageRequest.validate(request(targets = dup)))
    val conflicting = List(pin(7L), ManageTarget(SyntheticSeed.targetConv, 8L))
    intercept[ManageRequestError](ManageRequest.validate(request(targets = conflicting)))
    // Distinct conversations are fine, in any order.
    ManageRequest.validate(
      request(targets = List(pin(7L), ManageTarget(SyntheticSeed.otherOakConv, 0L))))
  }

  test("the wire batch bound is 32 while the core bound stays 1000") {
    assertEquals(Management.MaxWireBatchTargets, 32)
    assertEquals(ManageRequest.MaxBatchTargets, 1000)
    // A 32-target batch is within the wire bound; 33 exceeds it (wire-layer refusal).
    val wireOk = List.tabulate(Management.MaxWireBatchTargets)(i =>
      ManageTarget(ConversationId(s"conv-$i"), 7L))
    ManageRequest.validate(request(targets = wireOk))
    assert(wireOk.length < ManageRequest.MaxBatchTargets)
    val overWire = List.tabulate(Management.MaxWireBatchTargets + 1)(i =>
      ManageTarget(ConversationId(s"conv-$i"), 7L))
    // Still core-legal: the WIRE layer refuses it at the frame boundary, core validates shape.
    ManageRequest.validate(request(targets = overWire))
  }

  // ---- fingerprints and replay matching ------------------------------------

  test("manage fingerprint is collision-free for adversarial separators") {
    // A plain `|` separator would collide these two target lists; length prefixes must not.
    val a = ManageRequest.inputFingerprint(
      request(targets = List(ManageTarget(ConversationId("w|a"), 1L))))
    val b = ManageRequest.inputFingerprint(
      request(targets = List(ManageTarget(ConversationId("w"), 0L), pin()))
    )
    assertNotEquals(a, b)
    // Deterministic for identical inputs; distinguishes action, order and revision changes.
    assertEquals(a, ManageRequest.inputFingerprint(
      request(targets = List(ManageTarget(ConversationId("w|a"), 1L)))))
    assertNotEquals(a, ManageRequest.inputFingerprint(
      request(action = ManageAction.Delete,
        targets = List(ManageTarget(ConversationId("w|a"), 1L)))))
    assertNotEquals(a, ManageRequest.inputFingerprint(
      request(targets = List(ManageTarget(ConversationId("w|a"), 2L)))))
    val reordered = ManageRequest.inputFingerprint(request(targets = List(
      ManageTarget(ConversationId("w|a"), 1L), ManageTarget(ConversationId("w|b"), 3L))))
    val reversed = ManageRequest.inputFingerprint(request(targets = List(
      ManageTarget(ConversationId("w|b"), 3L), ManageTarget(ConversationId("w|a"), 1L))))
    assertNotEquals(reordered, reversed)
  }

  test("manage fingerprint is disjoint from the plant and claim family shapes") {
    val manageFp = ManageRequest.inputFingerprint(request())
    assert(manageFp.startsWith("manage|"))
    assert(!manageFp.startsWith("plant|"))
    val plantFp = Plant.inputFingerprint(Plant(forest, ana, CommandId("cmd-m1"), oak, "scout"))
    val claimFp = Command.inputFingerprint(
      Command(forest, ana, CommandId("cmd-m1"), SyntheticSeed.targetConv, Intent.Claim(7)))
    assert(!plantFp.startsWith("manage|"))
    assert(!claimFp.startsWith("manage|"))
  }

  test("matches compares the action and the exact ordered target list") {
    val r = request()
    assert(ManageRequest.matches(r, ManageAction.Archive, List(pin())))
    assert(!ManageRequest.matches(r, ManageAction.Delete, List(pin())))
    assert(!ManageRequest.matches(r, ManageAction.Archive, List(pin(8L))))
    // Reordering under the same command ID is a reuse violation, not a silent re-ordering.
    val two = request(targets = List(pin(7L), ManageTarget(SyntheticSeed.otherOakConv, 0L)))
    assert(ManageRequest.matches(two, ManageAction.Archive,
      List(pin(7L), ManageTarget(SyntheticSeed.otherOakConv, 0L))))
    assert(!ManageRequest.matches(two, ManageAction.Archive,
      List(ManageTarget(SyntheticSeed.otherOakConv, 0L), pin(7L))))
  }

  // ---- authorization (ACTUAL Read+Manage membership; no injected grant source) ----

  test("manageAuthorized requires ACTUAL Read+Manage on the SAME actor+workspace membership") {
    val anaOak = Membership(forest, ana, oak, Set(StoreGrant.Read, StoreGrant.Manage))
    val readOnly = Membership(forest, ana, oak, Set(StoreGrant.Read))
    val manageOnly = Membership(forest, ana, oak, Set(StoreGrant.Manage))
    val claimPlant = Membership(forest, ana, oak, Set(StoreGrant.Read, StoreGrant.Claim, StoreGrant.Plant))
    assert(ManageDecision.manageAuthorized(Some(anaOak), ana, oak))
    // Read alone is not enough; Manage alone is not enough; grants are DISTINCT per capability.
    assert(!ManageDecision.manageAuthorized(Some(readOnly), ana, oak))
    assert(!ManageDecision.manageAuthorized(Some(manageOnly), ana, oak))
    assert(!ManageDecision.manageAuthorized(Some(claimPlant), ana, oak))
    // No membership at all is refused.
    assert(!ManageDecision.manageAuthorized(None, ana, oak))
    // The membership must be the SAME actor+workspace pair: ana's oak row does not authorize
    // ana in maple, and ben's oak row does not authorize ana.
    assert(!ManageDecision.manageAuthorized(Some(anaOak), ana, maple))
    assert(!ManageDecision.manageAuthorized(Some(anaOak), ben, oak))
    val benOak = Membership(forest, ben, oak, Set(StoreGrant.Read, StoreGrant.Manage))
    assert(!ManageDecision.manageAuthorized(Some(benOak), ana, oak))
    assert(ManageDecision.manageAuthorized(Some(benOak), ben, oak))
  }

  test("the manage config is an independent feature switch, disabled by default") {
    assert(ManageConfig.Synthetic.enabled)
    assert(!ManageConfig.Disabled.enabled)
    // Fail-closed default: a bare construction is disabled.
    assert(!ManageConfig().enabled)
    // The switch is NOT a grant source: authorization never consults it.
    val anaOak = Membership(forest, ana, oak, Set(StoreGrant.Read, StoreGrant.Manage))
    assert(ManageDecision.manageAuthorized(Some(anaOak), ana, oak))
  }

  // ---- the per-target decision order ---------------------------------------

  test("unauthorized and hidden targets answer Unavailable without any detail") {
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Archive, pin(), authorized = false, facts()),
      ManageOutcome.Unavailable)
    // Hidden stays Unavailable even for the owner at a fresh revision (no leak).
    assertEquals(
      ManageDecision.decide(targetState(hidden = true), ana, ManageAction.Archive, pin(),
        authorized = true, facts()),
      ManageOutcome.Unavailable)
  }

  test("archive of a deleted conversation is Ineligible; the tombstone is terminal") {
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Archive, pin(), authorized = true,
        facts(manageState = ManageState.Deleted)),
      ManageOutcome.Ineligible(7L))
    // Delete of an already-deleted tombstone is the idempotent Noop, not a second effect.
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Delete, pin(), authorized = true,
        facts(manageState = ManageState.Deleted)),
      ManageOutcome.Noop(7L))
  }

  test("a foreign owner answers NotOwner with the fresh revision and no owner identity") {
    // ben pins ana's conversation at the right revision: NotOwner, rev only.
    assertEquals(
      ManageDecision.decide(anaOwned7, ben, ManageAction.Archive, pin(), authorized = true, facts()),
      ManageOutcome.NotOwner(7L))
    // An UNOWNED target is never manageable either (the actor must own each target).
    assertEquals(
      ManageDecision.decide(targetState(), ana, ManageAction.Delete, pin(), authorized = true, facts()),
      ManageOutcome.NotOwner(7L))
  }

  test("a stale pin answers Conflict with the fresh revision, even for the owner") {
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Archive, pin(6L), authorized = true, facts()),
      ManageOutcome.Conflict(7L))
    // Ownership is checked FIRST: a foreign stale pin is NotOwner, never Conflict.
    assertEquals(
      ManageDecision.decide(anaOwned7, ben, ManageAction.Archive, pin(6L), authorized = true, facts()),
      ManageOutcome.NotOwner(7L))
  }

  test("dispatched or uncertain work blocks the target with no revision disclosure") {
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Archive, pin(), authorized = true,
        facts(inFlight = true)),
      ManageOutcome.Blocked)
    // Order pin: ownership is decided BEFORE the in-flight block (a non-owner never learns
    // that a job is in flight on someone else's conversation).
    assertEquals(
      ManageDecision.decide(anaOwned7, ben, ManageAction.Archive, pin(), authorized = true,
        facts(inFlight = true)),
      ManageOutcome.NotOwner(7L))
  }

  test("non-top-level and cross-owner cascade targets are Ineligible") {
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Delete, pin(), authorized = true,
        facts(topLevel = false)),
      ManageOutcome.Ineligible(7L))
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Archive, pin(), authorized = true,
        facts(cascadeClean = false)),
      ManageOutcome.Ineligible(7L))
    // Order pin: the in-flight block precedes the eligibility fold.
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Delete, pin(), authorized = true,
        facts(topLevel = false, inFlight = true)),
      ManageOutcome.Blocked)
  }

  test("an owned fresh pin accepts archive and delete; repeats are Noop without a job") {
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Archive, pin(), authorized = true, facts()),
      ManageOutcome.Accepted(7L))
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Delete, pin(), authorized = true, facts()),
      ManageOutcome.Accepted(7L))
    // Archive of an already-archived row: idempotent Noop (legacy "prior == action" success).
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Archive, pin(), authorized = true,
        facts(manageState = ManageState.Archived)),
      ManageOutcome.Noop(7L))
    // Delete of an ARCHIVED row is a real transition (Accepted), not a Noop.
    assertEquals(
      ManageDecision.decide(anaOwned7, ana, ManageAction.Delete, pin(), authorized = true,
        facts(manageState = ManageState.Archived)),
      ManageOutcome.Accepted(7L))
  }

  // ---- effects --------------------------------------------------------------

  test("only accepted outcomes change state, and no effect ever touches ownership or revision") {
    assertEquals(ManageDecision.effect(ManageAction.Archive, ManageState.Live, ManageOutcome.Accepted(7L)),
      ManageEffect.Archive)
    assertEquals(ManageDecision.effect(ManageAction.Archive, ManageState.Archived, ManageOutcome.Noop(7L)),
      ManageEffect.NoChange)
    assertEquals(ManageDecision.effect(ManageAction.Delete, ManageState.Live, ManageOutcome.Accepted(7L)),
      ManageEffect.Delete)
    assertEquals(ManageDecision.effect(ManageAction.Delete, ManageState.Archived, ManageOutcome.Accepted(7L)),
      ManageEffect.Delete)
    assertEquals(ManageDecision.effect(ManageAction.Delete, ManageState.Deleted, ManageOutcome.Noop(7L)),
      ManageEffect.NoChange)
    // Every refusal is NoChange.
    List(ManageOutcome.Unavailable, ManageOutcome.Blocked, ManageOutcome.NotOwner(7L),
      ManageOutcome.Conflict(7L), ManageOutcome.Ineligible(7L)).foreach { o =>
      assertEquals(ManageDecision.effect(ManageAction.Archive, ManageState.Live, o), ManageEffect.NoChange)
      assertEquals(ManageDecision.effect(ManageAction.Delete, ManageState.Live, o), ManageEffect.NoChange)
    }
  }

  // ---- My claims -------------------------------------------------------------

  test("myClaim is owner-only, minimal: active + archived only, never hidden or deleted") {
    val mine = ManageDecision.myClaim(ana, anaOwned7, ManageState.Archived)
    assertEquals(mine, Some(MyClaim(SyntheticSeed.targetConv, oak, ana, 7L, MyClaimState.Archived)))
    // An active row is the baseline.
    assertEquals(
      ManageDecision.myClaim(ana, anaOwned7, ManageState.Live).map(_.state),
      Some(MyClaimState.Active): Option[MyClaimState])
    // NO deleted disclosures: the tombstone never appears (owner/rev survive in storage only).
    assertEquals(ManageDecision.myClaim(ana, anaOwned7, ManageState.Deleted), None: Option[MyClaim])
    // NO hidden live entries.
    assertEquals(
      ManageDecision.myClaim(ana, targetState(hidden = true), ManageState.Live),
      None: Option[MyClaim])
    // Another actor's conversation never appears, archived or not.
    assertEquals(ManageDecision.myClaim(ben, anaOwned7, ManageState.Live), None: Option[MyClaim])
    // Unowned conversations are not anyone's claim.
    assertEquals(ManageDecision.myClaim(ana, targetState(), ManageState.Live), None: Option[MyClaim])
  }

  test("myClaims keyset pagination orders by conversation id and pages after the cursor") {
    val c1 = MyClaim(ConversationId("conv-b"), oak, ana, 1L, MyClaimState.Active)
    val c2 = MyClaim(ConversationId("conv-a"), maple, ana, 2L, MyClaimState.Active)
    val c3 = MyClaim(ConversationId("conv-c"), oak, ana, 3L, MyClaimState.Archived)
    // Order by ID ascending, regardless of input order.
    assertEquals(
      ManageDecision.myClaimsPage(List(c1, c2, c3), None, Management.MaxMyClaimsPage),
      List(c2, c1, c3))
    // Keyset semantics: strictly AFTER the cursor id (never an offset, never re-delivery).
    assertEquals(ManageDecision.myClaimsPage(List(c1, c2, c3), Some(ConversationId("conv-a")), 10),
      List(c1, c3))
    assertEquals(ManageDecision.myClaimsPage(List(c1, c2, c3), Some(ConversationId("conv-c")), 10), Nil)
    // The page is BOUNDED by the limit.
    assertEquals(ManageDecision.myClaimsPage(List(c1, c2, c3), None, 2), List(c2, c1))
    assertEquals(ManageDecision.myClaimsPage(Nil, None, 5), Nil)
    // Limit validation is bounded.
    assertEquals(ManageDecision.validateMyClaimsLimit(1), 1)
    assertEquals(ManageDecision.validateMyClaimsLimit(Management.MaxMyClaimsPage), Management.MaxMyClaimsPage)
    intercept[ReadRequestError](ManageDecision.validateMyClaimsLimit(0))
    intercept[ReadRequestError](ManageDecision.validateMyClaimsLimit(Management.MaxMyClaimsPage + 1))
  }

  // ---- job states and wire vocabulary ------------------------------------------

  test("transfer blocking holds exactly for dispatched and uncertain jobs") {
    assert(ManageJobState.blocksTransfer(ManageJobState.Dispatched))
    assert(ManageJobState.blocksTransfer(ManageJobState.Uncertain))
    assert(!ManageJobState.blocksTransfer(ManageJobState.Queued))
    assert(!ManageJobState.blocksTransfer(ManageJobState.Applied))
    assert(!ManageJobState.blocksTransfer(ManageJobState.Cancelled))
    assert(ManageJobState.isTerminal(ManageJobState.Applied))
    assert(ManageJobState.isTerminal(ManageJobState.Cancelled))
    assert(!ManageJobState.isTerminal(ManageJobState.Queued))
    assert(!ManageJobState.isTerminal(ManageJobState.Dispatched))
    assert(!ManageJobState.isTerminal(ManageJobState.Uncertain))
  }

  test("action, state, outcome and job-state wire keys round-trip; unknown keys throw") {
    List(ManageAction.Archive, ManageAction.Delete)
      .foreach(a => assertEquals(ManageAction.fromWireKey(ManageAction.wireKey(a)), a))
    List(ManageState.Live, ManageState.Archived, ManageState.Deleted)
      .foreach(s => assertEquals(ManageState.fromWireKey(ManageState.wireKey(s)), s))
    List(MyClaimState.Active, MyClaimState.Archived)
      .foreach(s => assertEquals(MyClaimState.fromWireKey(MyClaimState.wireKey(s)), s))
    List(ManageJobState.Queued, ManageJobState.Dispatched, ManageJobState.Uncertain,
      ManageJobState.Applied, ManageJobState.Cancelled)
      .foreach(s => assertEquals(ManageJobState.fromWireKey(ManageJobState.wireKey(s)), s))
    val outcomes: List[(ManageOutcome, String)] = List(
      ManageOutcome.Accepted(7L) -> "accepted", ManageOutcome.Noop(7L) -> "noop",
      ManageOutcome.Unavailable -> "unavailable", ManageOutcome.NotOwner(7L) -> "notOwner",
      ManageOutcome.Conflict(7L) -> "conflict", ManageOutcome.Blocked -> "blocked",
      ManageOutcome.Ineligible(7L) -> "ineligible")
    outcomes.foreach { case (o, key) => assertEquals(ManageOutcome.wireKey(o), key) }
    assertEquals(ManageOutcome.revision(ManageOutcome.Blocked), -1L)
    assertEquals(ManageOutcome.revision(ManageOutcome.Unavailable), -1L)
    assertEquals(ManageOutcome.revision(ManageOutcome.Conflict(9L)), 9L)
    assert(ManageOutcome.isAccepted(ManageOutcome.Accepted(7L)))
    assert(!ManageOutcome.isAccepted(ManageOutcome.Noop(7L)))
    intercept[IllegalArgumentException](ManageAction.fromWireKey("restore"))
    intercept[IllegalArgumentException](ManageState.fromWireKey("tombstone"))
    intercept[IllegalArgumentException](MyClaimState.fromWireKey("deleted"))
    intercept[IllegalArgumentException](ManageJobState.fromWireKey("done"))
  }

  test("take limit validation is bounded to 1..128") {
    assertEquals(ManageDecision.validateTakeLimit(1), 1)
    assertEquals(ManageDecision.validateTakeLimit(Management.MaxTakeBatch), Management.MaxTakeBatch)
    intercept[ReadRequestError](ManageDecision.validateTakeLimit(0))
    intercept[ReadRequestError](ManageDecision.validateTakeLimit(-1))
    intercept[ReadRequestError](ManageDecision.validateTakeLimit(Management.MaxTakeBatch + 1))
  }

  test("reply keeps one result per target in request order, with jobState defaulting to None") {
    val r = request(targets = List(
      ManageTarget(SyntheticSeed.targetConv, 7L),
      ManageTarget(SyntheticSeed.otherOakConv, 0L)))
    // Default construction: no job state disclosed.
    val plain = ManageResult(r.targets.head, ManageOutcome.Accepted(7L))
    assertEquals(plain.jobState, None: Option[ManageJobState])
    // Submit-time shape: accepted targets carry the queued job state; refusals carry None.
    val results = List(
      ManageResult(r.targets.head, ManageOutcome.Accepted(7L), Some(ManageJobState.Queued)),
      ManageResult(r.targets(1), ManageOutcome.NotOwner(0L)),
    )
    val reply = ManageReply(r.commandId, r.action, replayed = false, results = results)
    assertEquals(reply.results.map(_.target.conversationId),
      List(SyntheticSeed.targetConv, SyntheticSeed.otherOakConv))
    assertEquals(reply.results.map(_.jobState),
      List(Some(ManageJobState.Queued), None): List[Option[ManageJobState]])
    assertEquals(reply.replayed, false)
    assertEquals(reply.action, ManageAction.Archive)
  }