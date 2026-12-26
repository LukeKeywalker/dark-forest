package darkforest.core

/**
 * Pure-vocabulary tests for the M3 ConversationCreation algebra (tools/engine/m3-creation.md).
 * Interpreter behavior (atomicity, races, revocation) is tested in memory/ and postgres/; this
 * spec pins the shared pure helpers BOTH interpreters rely on.
 */
class CreationSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val maple = SyntheticSeed.maple
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  private val cfg = CreationConfig.Synthetic

  private def plant(workspace: WorkspaceId = oak, profile: String = "scout"): Plant =
    Plant(forest, ana, CommandId("cmd-1"), workspace, profile)

  test("plant fingerprint is collision-free for adversarial separators") {
    // A plain `|` separator would collide these two inputs; length prefixes must not.
    val a = Plant.inputFingerprint(plant(workspace = WorkspaceId("w|a"), profile = "b"))
    val b = Plant.inputFingerprint(plant(workspace = WorkspaceId("w"), profile = "a|b"))
    assertNotEquals(a, b)
    // Deterministic for identical inputs; distinguishes workspace/profile changes.
    assertEquals(a, Plant.inputFingerprint(plant(workspace = WorkspaceId("w|a"), profile = "b")))
    assertNotEquals(a, Plant.inputFingerprint(plant(workspace = oak, profile = "b")))
    assertNotEquals(a, Plant.inputFingerprint(plant(workspace = oak, profile = "gardener")))
    // A claim fingerprint can never collide with a plant fingerprint shape.
    val claimFp = Command.inputFingerprint(
      Command(forest, ana, CommandId("cmd-1"), SyntheticSeed.targetConv, Intent.Claim(7)))
    assert(!claimFp.startsWith("plant|"))
  }

  test("Plant.matches compares the exact stored fields") {
    val p = plant()
    assert(Plant.matches(p, oak, "scout"))
    assert(!Plant.matches(p, oak, "gardener"))
    assert(!Plant.matches(p, maple, "scout"))
  }

  test("canonical id is canvas:<uuid> and stable; prefix length is the SQL substring offset") {
    assertEquals(Creation.canonicalId("6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9f").value,
      "canvas:6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9f")
    assertEquals(Creation.canonicalId("abc"), Creation.canonicalId("abc"))
    // The V7 guard extracts the uuid with substring(id, CanonicalPrefixLength + 1).
    assertEquals(Creation.CanonicalPrefixLength, 7)
    assertEquals("canvas:xyz".substring(Creation.CanonicalPrefixLength), "xyz")
  }

  test("uuid validation accepts ONLY canonical lowercase UUID strings") {
    // java.util.UUID.toString() shapes validate.
    Creation.validateUuid("6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9f")
    Creation.validateUuid("00000000-0000-4000-8000-000000000000")
    Creation.validateUuid("ffffffff-ffff-ffff-ffff-ffffffffffff")
    // Everything else is refused: uppercase, wrong lengths, wrong delimiters, non-hex, empties.
    intercept[CreationUuidInvalid](Creation.validateUuid(""))
    intercept[CreationUuidInvalid](Creation.validateUuid("6F9C2B45-1E2A-4C73-9D81-0A5B6C7D8E9F"))
    intercept[CreationUuidInvalid](Creation.validateUuid("uuid-0001"))
    intercept[CreationUuidInvalid](Creation.validateUuid("6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9")) // 35
    intercept[CreationUuidInvalid](Creation.validateUuid("6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9ff")) // 37
    intercept[CreationUuidInvalid](Creation.validateUuid("6f9c2b45_1e2a_4c73_9d81_0a5b6c7d8e9f"))
    intercept[CreationUuidInvalid](Creation.validateUuid("6f9c2b4g-1e2a-4c73-9d81-0a5b6c7d8e9f")) // non-hex
    intercept[CreationUuidInvalid](Creation.validateUuid("a/b"))
    intercept[CreationUuidInvalid](Creation.validateUuid("a:b"))
    intercept[CreationUuidInvalid](Creation.validateUuid("a b"))
  }

  test("take limit validation is bounded") {
    assertEquals(Creation.validateTakeLimit(1), 1)
    assertEquals(Creation.validateTakeLimit(Creation.MaxTakeBatch), Creation.MaxTakeBatch)
    intercept[ReadRequestError](Creation.validateTakeLimit(0))
    intercept[ReadRequestError](Creation.validateTakeLimit(-1))
    intercept[ReadRequestError](Creation.validateTakeLimit(Creation.MaxTakeBatch + 1))
  }

  private def membershipIn(
      actor: ActorId,
      workspaceId: WorkspaceId,
      grants: Set[StoreGrant],
  ): Membership = Membership(forest, actor, workspaceId, grants)

  private val workerGrants = Set(StoreGrant.Read, StoreGrant.Plant)

  test("plantAllowed requires Read+Plant membership, registered workspace AND the actor's profile grant") {
    val both = membershipIn(ana, oak, workerGrants)
    val read = membershipIn(ana, oak, Set(StoreGrant.Read))
    val claimOnly = membershipIn(ana, oak, Set(StoreGrant.Claim))
    val mapleMember = membershipIn(ana, maple, workerGrants)
    assert(Creation.plantAllowed(cfg, Some(both), ana, oak, "scout"))
    assert(Creation.plantAllowed(cfg, Some(both), ana, oak, "gardener"))
    // No membership at all (unregistered).
    assert(!Creation.plantAllowed(cfg, None, ana, oak, "scout"))
    // Missing the Plant grant (a reader cannot plant).
    assert(!Creation.plantAllowed(cfg, Some(read), ana, oak, "scout"))
    // Claim alone is not enough; grants are DISTINCT per capability.
    assert(!Creation.plantAllowed(cfg, Some(claimOnly), ana, oak, "scout"))
    // Unregistered workspace (maple is not in registeredWorkspaces, even with grants).
    assert(!Creation.plantAllowed(cfg, Some(mapleMember), ana, maple, "scout"))
    // Profile not granted to THIS actor in THIS workspace.
    assert(!Creation.plantAllowed(cfg, Some(both), ana, oak, "unknown-profile"))
    // rae has no profile grants at all (even a Plant grant would not help).
    val raeWorker = membershipIn(rae, oak, workerGrants)
    assert(!Creation.plantAllowed(cfg, Some(raeWorker), rae, oak, "scout"))
    // ANOTHER actor's grant does not leak: ben's grants do not authorize ana.
    val benOnly = CreationConfig(cfg.registeredWorkspaces, cfg.registeredProfiles,
      Map(ben -> Map(oak -> Set("scout", "gardener"))))
    assert(!Creation.plantAllowed(benOnly, Some(both), ana, oak, "scout"))
    // Injected restriction: ben limited to scout, independent of the global grant set.
    val restricted = CreationConfig(cfg.registeredWorkspaces, cfg.registeredProfiles,
      Map(ana -> Map(oak -> Set("scout", "gardener")), ben -> Map(oak -> Set("scout"))))
    assert(Creation.plantAllowed(restricted, Some(membershipIn(ben, oak, workerGrants)), ben, oak, "scout"))
    assert(!Creation.plantAllowed(restricted, Some(membershipIn(ben, oak, workerGrants)), ben, oak, "gardener"))
  }

  test("registered profiles are INDEPENDENT of the per-actor profile grants") {
    val both = membershipIn(ana, oak, workerGrants)
    // A profile GRANTED to the actor but NOT registered is refused.
    val unregisteredProfile = CreationConfig(cfg.registeredWorkspaces, Set("scout"),
      Map(ana -> Map(oak -> Set("scout", "gardener"))))
    assert(Creation.plantAllowed(unregisteredProfile, Some(both), ana, oak, "scout"))
    assert(!Creation.plantAllowed(unregisteredProfile, Some(both), ana, oak, "gardener"))
    // A profile REGISTERED but not granted to THIS actor is still refused.
    val notGranted = CreationConfig(cfg.registeredWorkspaces, Set("scout", "gardener", "surveyor"),
      Map(ana -> Map(oak -> Set("scout"))))
    assert(!Creation.plantAllowed(notGranted, Some(both), ana, oak, "surveyor"))
    // Choices never include an unregistered profile.
    assertEquals(
      Creation.plantChoices(unregisteredProfile, List(both)),
      List((oak, "scout")))
  }

  test("plantChoices is deterministic, actor-scoped and config-restricted") {
    val anaM = membershipIn(ana, oak, workerGrants)
    val benM = membershipIn(ben, oak, workerGrants)
    val raeM = membershipIn(rae, oak, Set(StoreGrant.Read))
    // Deterministic order: workspace id, THEN profile ascending — "gardener" < "scout".
    assertEquals(Creation.plantChoices(cfg, List(anaM)),
      List((oak, "gardener"), (oak, "scout")))
    assertEquals(Creation.plantChoices(cfg, List(benM)),
      List((oak, "gardener"), (oak, "scout")))
    assertEquals(Creation.plantChoices(cfg, List(raeM)), Nil) // reader: no choices
    assertEquals(Creation.plantChoices(cfg, Nil), Nil)
    // Order is by workspace then profile regardless of input order.
    val mapleM = membershipIn(ana, maple, workerGrants) // maple unregistered -> excluded
    assertEquals(Creation.plantChoices(cfg, List(mapleM, anaM)),
      List((oak, "gardener"), (oak, "scout")))
    // Injected restriction shrinks ben's choices independently.
    val restricted = CreationConfig(cfg.registeredWorkspaces, cfg.registeredProfiles,
      Map(ana -> Map(oak -> Set("scout", "gardener")), ben -> Map(oak -> Set("scout"))))
    assertEquals(Creation.plantChoices(restricted, List(benM)), List((oak, "scout")))
  }

  test("statusAllowed requires current Read access only") {
    val read = membershipIn(ana, oak, Set(StoreGrant.Read))
    val plantOnly = membershipIn(ana, oak, Set(StoreGrant.Plant))
    assert(Creation.statusAllowed(Some(read)))
    assert(!Creation.statusAllowed(Some(plantOnly)))
    assert(!Creation.statusAllowed(None))
  }

  test("phase wire keys round-trip and terminality is exact; audit kinds are stable") {
    assertEquals(CreationPhase.wireKey(CreationPhase.Pending), "pending")
    assertEquals(CreationPhase.wireKey(CreationPhase.Confirmed), "confirmed")
    assertEquals(CreationPhase.wireKey(CreationPhase.Failed), "failed")
    assertEquals(CreationPhase.wireKey(CreationPhase.Uncertain), "uncertain")
    List(CreationPhase.Pending, CreationPhase.Confirmed, CreationPhase.Failed, CreationPhase.Uncertain)
      .foreach(p => assertEquals(CreationPhase.fromWireKey(CreationPhase.wireKey(p)), p))
    intercept[IllegalArgumentException](CreationPhase.fromWireKey("planted"))
    assert(!CreationPhase.isTerminal(CreationPhase.Pending))
    assert(CreationPhase.isTerminal(CreationPhase.Confirmed))
    assert(CreationPhase.isTerminal(CreationPhase.Failed))
    assert(CreationPhase.isTerminal(CreationPhase.Uncertain))
    assertEquals(CreationAudit.Planted, "planted")
    assertEquals(CreationAudit.Refused, "refused")
    assertEquals(CreationAudit.Confirmed, "confirmed")
  }

  test("PlantOutcome unavailable shapes never carry a view") {
    assertEquals(PlantOutcome.Unavailable.view, None: Option[CreationView])
    assertEquals(PlantOutcome.Unavailable.replayed, false)
    assertEquals(PlantOutcome.unavailableReplayed.view, None: Option[CreationView])
    assertEquals(PlantOutcome.unavailableReplayed.replayed, true)
  }

  test("config synthetic defaults are deterministic") {
    assertEquals(cfg.registeredWorkspaces, Set(SyntheticSeed.oak): Set[WorkspaceId])
    assertEquals(cfg.registeredProfiles, Set("scout", "gardener"): Set[String])
    assertEquals(cfg.profileGrants(SyntheticSeed.ana)(SyntheticSeed.oak), Set("scout", "gardener"))
    assertEquals(cfg.profileGrants(SyntheticSeed.ben)(SyntheticSeed.oak), Set("scout", "gardener"))
    // rae and maple have NO choices.
    assert(!cfg.profileGrants.contains(SyntheticSeed.rae))
    assert(!cfg.registeredWorkspaces.contains(SyntheticSeed.maple))
  }

  test("decision-2 auto-claim: the shared pure record is IDENTICAL for every store/path") {
    // [M5-DEMO-CREATOR-20261224-0859] decision 2: the first visible CONFIRMED creation is born
    // EXCLUSIVELY claimed by its persisted ORIGINAL requester at revision 1. Both interpreters
    // fold the SAME pure facts into the ONE confirmation transaction, so the durable record is
    // byte-identical: owner = the requester, audit 0 -> 1, journal create 0 -> 1 + owner_after.
    val rec = CreationAutoClaim.recordFor(ana)
    assertEquals(rec.owner, ana)
    assertEquals(rec.revBefore, CreationAutoClaim.BaselineRev)
    assertEquals(rec.revAfter, CreationAutoClaim.ClaimedRev)
    // The fresh baseline is 0 and the auto-claim advances it by EXACTLY one revision (never an
    // overflow case: the row is new and MaxClaimRev is Long.MaxValue).
    assertEquals(CreationAutoClaim.BaselineRev, 0L)
    assertEquals(CreationAutoClaim.ClaimedRev, CreationAutoClaim.BaselineRev + 1L)
    // The ONE `confirmed` audit row reflects 0 -> 1; every OTHER audit kind stays 0 -> 0.
    assertEquals(CreationAutoClaim.AuditRevisions, (0L, 1L))
    assertEquals(CreationAutoClaim.AuditRevisions, (rec.revBefore, rec.revAfter))
    // The record is owner-parameterised and deterministic: the same requester always yields the
    // same durable values (worker retries / delayed confirmations / recovery paths agree).
    assertEquals(CreationAutoClaim.recordFor(ana), rec)
    assertNotEquals(CreationAutoClaim.recordFor(ben).owner, rec.owner)
    assertEquals(CreationAutoClaim.recordFor(ben).revAfter, CreationAutoClaim.ClaimedRev)
    // The claimed revision can never exhaust the counter (no RevisionExhausted case at birth).
    assert(CreationAutoClaim.ClaimedRev < Decision.MaxClaimRev)
  }