package darkforest.memory

import darkforest.core.*

/**
 * M3 ConversationCreation tests for the deterministic reference interpreter
 * (spec `tools/engine/m3-creation.md`; review-card rows 1–21 + R1 additions: refusal receipts,
 * abandoned-dispatch recovery, plantChoices, canonical UUIDs, unrelated-topology preservation).
 * Mirrored against the real PostgreSQL interpreter in `PgCreationSpec`. Synthetic only: M1
 * seed identities, deterministic CANONICAL LOWERCASE uuids and a frozen clock (explicit
 * `nowMillis` arguments — the store never reads a clock).
 *
 * R1 SEMANTIC CHANGES vs the first static round (documented here and in the spec):
 *   - an unauthorized plant now RESERVES a private refusal receipt (+ audit "refused"): the
 *     same input replayed after a grant never silently becomes a plant, and reuse with
 *     different input (including across Claim) is CommandIdReuse;
 *   - `takeWork` cancels on LOST access only when serialized against committed revokes;
 *   - replays compare the EXACT stored fields (collision-free fingerprint is the durable form);
 *   - uuids must be canonical lowercase UUID strings at the store entry.
 *
 * R2 SEMANTIC CHANGES (documented here and in the spec):
 *   - dispatch CANCELLATION is audited through the same settleTerminal path as PG
 *     ("failed" outcome kind, reason accessRevoked);
 *   - choices are ordered (workspace, profile) ASCENDING — "gardener" BEFORE "scout";
 *   - registered profiles are INDEPENDENT of per-actor profile grants;
 *   - the explicit `confirmedCanvas` Policy fact: a confirmed creation canvas is claimable
 *     by an authorized worker regardless of telemetry (M1 eligibility was Failed-only);
 *     non-canvas ids keep exact M1 semantics (the Growing synthetic conversation stays
 *     Blocked); no automatic release — the owner releases explicitly.
 *
 * M5 DECISION-2 SEMANTIC CHANGE ([M5-DEMO-CREATOR-20261224-0859], retained by
 * [M5-CANVAS-OWNER-20261224-0901]; tools/engine/m3-creation.md §2.5):
 *   - the first visible CONFIRMED creation is born EXCLUSIVELY claimed by its persisted
 *     ORIGINAL requester at revision 1 — atomically with creation+Root+node_flat+projection
 *     in the same lock hold: ONE `confirmed` audit reflecting 0 -> 1 (other audits unchanged),
 *     the single `create` journal rev_before 0 -> rev_after 1 with owner_after = creator, the
 *     SAME single head bump/notify; NO intermediate unclaimed row, NO synthetic claim
 *     submission (no receipt/claimed-audit/claim-journal row), NO worker-as-owner;
 *   - NO re-claim on replay after an explicit owner release (rev 2) or a teammate's later
 *     claim (rev 3) — settle's attempt CAS answers Stale;
 *   - pending/failed/uncertain settles and unrelated ingest behavior are UNCHANGED; the
 *     auto-claim grants no permissions beyond the normal rules (no retroactive/imported
 *     claims, no takeover, no unconfirmed claims).
 */
class MemoryCreationSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val maple = SyntheticSeed.maple
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae

  // Canonical lowercase UUID fixtures (8-4-4-4-12 hex; java.util.UUID.toString() shapes).
  private val U1 = "6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9f"
  private val U2 = "1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081"
  private val U3 = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
  private val UA = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
  private val UB = "11111111-2222-4333-8444-555555555555"
  private val UF = "abcdef01-2345-4678-9abc-def012345678"
  private val UU = "98765432-fedc-4cba-9876-543210fedcba"

  private def plant(
      actor: ActorId = ana,
      commandId: String = "plant-1",
      workspace: WorkspaceId = oak,
      profile: String = "scout",
  ): Plant = Plant(forest, actor, CommandId(commandId), workspace, profile)

  private def view(p: Plant, uuid: String, now: Long): CreationView =
    CreationView(forest, p.commandId, uuid, Creation.canonicalId(uuid),
      p.workspaceId, p.profile, now, CreationPhase.Pending, None, None)

  private def claimCmd(actor: ActorId, commandId: String, cid: ConversationId, rev: Long): Command =
    Command(forest, actor, CommandId(commandId), cid, Intent.Claim(rev))

  test("plant reserves a pending creation: durable receipt + audit, NO journal/head (not public)") {
    val store = MemoryStore()
    val p = plant()
    val out = store.plant(p, U1, 1000L)
    assertEquals(out.replayed, false)
    assertEquals(out.view, Some(view(p, U1, 1000L)))
    assertEquals(store.status(ana, forest, p.commandId).map(_.phase), Some(CreationPhase.Pending))
    assertEquals(store.audit(forest).map(_.outcomeKind), List(CreationAudit.Planted))
    assertEquals(store.journal(forest), Nil)
    assertEquals(store.head(forest), 0L)
  }

  test("pending is unclaimable by anyone, including the author, and invisible to reads") {
    val store = MemoryStore()
    store.plant(plant(), U1, 1000L)
    val cid = Creation.canonicalId(U1)
    assertEquals(store.lookup(ana, cid), None)
    assertEquals(store.history(ana, cid, 5), None)
    val out = store.submit(claimCmd(ana, "claim-pending", cid, 0))
    assertEquals(out.reply, Reply.Unavailable)
    assertEquals(out.revision, -1L)
    assertEquals(store.head(forest), 0L)
  }

  test("plant replay: identical input replays the recorded outcome; nothing new is durable") {
    val store = MemoryStore()
    val p = plant()
    val first = store.plant(p, U1, 1000L)
    val replay = store.plant(p, U1, 2000L)
    assertEquals(first.replayed, false)
    assertEquals(replay.replayed, true)
    assertEquals(replay.view, first.view) // plantedAt is the RECORDED one, not the replay clock
    assertEquals(store.audit(forest).length, 1)
    assertEquals(store.journal(forest), Nil)
  }

  test("plant replay with different input under the same commandId is CommandIdReuse") {
    val store = MemoryStore()
    store.plant(plant(), U1, 1000L)
    intercept[CommandIdReuse] {
      store.plant(plant(profile = "gardener"), U1, 2000L)
    }
    // A different WORKSPACE under the same ID is a different input too (exact-field check).
    intercept[CommandIdReuse] {
      store.plant(plant(workspace = maple), U1, 2000L)
    }
    assertEquals(store.audit(forest).length, 1)
  }

  test("command IDs are globally unique per actor+forest ACROSS command families") {
    val store = MemoryStore()
    // Creation first, then a CLAIM under the same ID: reuse violation, nothing changes.
    store.plant(plant(), U1, 1000L)
    intercept[CommandIdReuse] {
      store.submit(claimCmd(ana, "plant-1", SyntheticSeed.targetConv, 7))
    }
    // Claim first, then a PLANT under the same ID: the other direction too.
    val store2 = MemoryStore()
    store2.submit(claimCmd(ana, "shared-1", SyntheticSeed.targetConv, 7))
    intercept[CommandIdReuse] {
      store2.plant(plant(commandId = "shared-1"), U2, 1000L)
    }
    assertEquals(store2.head(forest), 1L) // the claim still stands, untouched
  }

  test("a reserved uuid is never reused: conflict on a second creation with the same uuid") {
    val store = MemoryStore()
    store.plant(plant(commandId = "plant-1"), U1, 1000L)
    intercept[CreationUuidConflict] {
      store.plant(plant(commandId = "plant-2"), U1, 2000L)
    }
    assertEquals(store.status(ana, forest, CommandId("plant-2")), None)
  }

  test("only canonical lowercase UUIDs are accepted at the store entry") {
    val store = MemoryStore()
    intercept[CreationUuidInvalid](store.plant(plant(), "", 1000L))
    intercept[CreationUuidInvalid](store.plant(plant(), "uuid-0001", 1000L)) // legacy, non-canonical
    intercept[CreationUuidInvalid](store.plant(plant(), U1.toUpperCase, 1000L))
    intercept[CreationUuidInvalid](store.plant(plant(), "a/b", 1000L))
    intercept[CreationUuidInvalid](store.plant(plant(), "a:b", 1000L))
    intercept[CreationUuidInvalid](store.plant(plant(), "a b", 1000L))
    assertEquals(store.audit(forest), Nil)
  }

  test("unauthorized plants RESERVE a private refusal receipt; the same input never becomes a plant") {
    // rae gets an oak scout PROFILE grant in the config but starts WITHOUT the Plant grant;
    // the test then grants Plant and verifies the refused command never silently becomes one.
    val cfgWithRae = CreationConfig(
      CreationConfig.Synthetic.registeredWorkspaces,
      CreationConfig.Synthetic.registeredProfiles,
      CreationConfig.Synthetic.profileGrants + (rae -> Map(oak -> Set("scout"))),
    )
    val store = new MemoryStore(plantConfig = cfgWithRae)
    // rae has Read only (no Plant grant): refused — and the refusal is RESERVED.
    // (Each refusal uses its OWN command ID: a refused ID is bound to its exact input forever.)
    assertEquals(store.plant(plant(actor = rae, commandId = "p-rae"), U1, 1000L), PlantOutcome.Unavailable)
    // maple: unregistered for these actors AND not a registered plant workspace.
    assertEquals(store.plant(plant(workspace = maple, commandId = "p-maple"), U2, 1000L), PlantOutcome.Unavailable)
    // Unknown profile for ana.
    assertEquals(store.plant(plant(profile = "unknown", commandId = "p-prof"), U3, 1000L), PlantOutcome.Unavailable)
    // Private refusal audit rows (empty conversation sentinel), no uuid/job anywhere.
    assertEquals(store.audit(forest).map(_.outcomeKind),
      List(CreationAudit.Refused, CreationAudit.Refused, CreationAudit.Refused))
    assertEquals(store.journal(forest), Nil)
    assertEquals(store.head(forest), 0L)
    // GRANT ADDED AFTER THE REFUSAL: the same input still NEVER silently becomes a plant.
    assert(store.grantMembership(forest, rae, oak, StoreGrant.Plant))
    assertEquals(store.plant(plant(actor = rae, commandId = "p-rae"), U1, 2000L), PlantOutcome.unavailableReplayed)
    // A DIFFERENT input under a refused command ID is a reuse violation (across families too).
    intercept[CommandIdReuse] {
      store.plant(plant(actor = rae, commandId = "p-rae", profile = "gardener"), U1, 3000L)
    }
    intercept[CommandIdReuse] {
      store.submit(claimCmd(rae, "p-rae", SyntheticSeed.targetConv, 7))
    }
    // A corrected retry uses a NEW command ID — and now succeeds (rae holds Read+Plant).
    val retry = store.plant(plant(actor = rae, commandId = "rae-fixed"), U1, 4000L)
    assertEquals(retry.view.map(_.phase), Some(CreationPhase.Pending))
    assertEquals(store.audit(forest).count(_.outcomeKind == CreationAudit.Planted), 1)
  }

  test("confirmation happens exactly once: born EXCLUSIVELY claimed by its creator at rev 1") {
    val store = MemoryStore()
    store.plant(plant(), U1, 1000L)
    val jobs = store.takeWork(forest, 8, 2000L)
    assertEquals(jobs.map(_.uuid), List(U1))
    assertEquals(jobs.head.attempt, 1L)
    assertEquals(jobs.head.conversationId.value, s"canvas:$U1")
    val settled = store.settle(forest, U1, 1L, SettleOutcome.Confirmed, 3000L)
    assertEquals(settled, SettleReply.Settled(CreationPhase.Confirmed): SettleReply)
    // A duplicate settle (duplicate delivery / response-first) is Stale — confirmed exactly once.
    assertEquals(store.settle(forest, U1, 1L, SettleOutcome.Confirmed, 4000L), SettleReply.Stale)
    val cid = Creation.canonicalId(U1)
    // Decision 2: the FIRST VISIBLE conversation is exclusively owned by the ORIGINAL REQUESTER
    // (persisted CreationRow.actor — never the worker) at claimRev 1, born in the SAME atomic
    // step: no intermediate unclaimed row is ever observable (the single journal row below is
    // the only public trace of the confirmation).
    val state = store.lookup(ana, cid)
    assertEquals(state.map(_.status), Some(ConversationStatus.Growing))
    assertEquals(state.map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    assertEquals(state.map(_.claimRev), Some(CreationAutoClaim.ClaimedRev))
    // Public projection: Root node visible; journal + head advanced ATOMICALLY with the create.
    assertEquals(store.resolve(ana, forest, NodeId(cid.value)),
      ResolveResult.Resolved(cid, CreationAutoClaim.ClaimedRev, Ownership.Owned(ana),
        ConversationStatus.Growing))
    // The SINGLE create journal row: rev_before 0 -> rev_after 1, owner_after the creator.
    val creates = store.journal(forest).filter(_.op == "create")
    assertEquals(creates.length, 1)
    assertEquals(creates.head.conversationId, cid)
    assertEquals(creates.head.revBefore, CreationAutoClaim.BaselineRev)
    assertEquals(creates.head.revAfter, CreationAutoClaim.ClaimedRev)
    assertEquals(creates.head.ownerAfter, Some(ana))
    assertEquals(creates.head.commitHead, 1L)
    assertEquals(store.head(forest), 1L)
    // ONE existing confirmed audit reflects 0 -> 1; NO synthetic claim row is written anywhere.
    assertEquals(store.audit(forest).map(_.outcomeKind), List(CreationAudit.Planted, CreationAudit.Confirmed))
    val confirmedAudit = store.audit(forest).find(_.outcomeKind == CreationAudit.Confirmed).get
    assertEquals(confirmedAudit.revBefore, CreationAutoClaim.BaselineRev)
    assertEquals(confirmedAudit.revAfter, CreationAutoClaim.ClaimedRev)
    assert(store.audit(forest).forall(_.outcomeKind != "claimed"))
    assert(store.receipt(ana, CommandId("plant-1")).isEmpty) // no claim receipt was reserved
    // Teammate with read CAN view; non-owner writes are denied (claim/release).
    assert(store.window(ben, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == NodeId(cid.value)))
    assertEquals(store.submit(claimCmd(ben, "claim-stale", cid, 0)).reply,
      Reply.Conflict(Ownership.Owned(ana), CreationAutoClaim.ClaimedRev))
    assertEquals(store.submit(claimCmd(ben, "claim-held", cid, CreationAutoClaim.ClaimedRev)).reply,
      Reply.AlreadyClaimed(ana, CreationAutoClaim.ClaimedRev))
    assertEquals(store.submit(Command(forest, ben, CommandId("rel-ben"), cid,
      Intent.Release(CreationAutoClaim.ClaimedRev))).reply,
      Reply.NotOwner(CreationAutoClaim.ClaimedRev))
    // The owner's own re-claim at the current revision is a no-op Unchanged.
    assertEquals(store.submit(claimCmd(ana, "claim-own", cid, CreationAutoClaim.ClaimedRev)).reply,
      Reply.Unchanged(CreationAutoClaim.ClaimedRev))
    // EXPLICIT owner release: rev 2, unowned. Then the TEAMMATE claims by the NORMAL rules (rev 3).
    assertEquals(store.submit(Command(forest, ana, CommandId("rel-ana"), cid,
      Intent.Release(CreationAutoClaim.ClaimedRev))).reply,
      Reply.Released(CreationAutoClaim.ClaimedRev + 1))
    assertEquals(store.submit(claimCmd(ben, "claim-teammate", cid, CreationAutoClaim.ClaimedRev + 1)).reply,
      Reply.Claimed(CreationAutoClaim.ClaimedRev + 2))
    assertEquals(store.lookup(ben, cid).map(_.ownership), Some(Ownership.Owned(ben): Ownership))
    // NO RE-CLAIM ON REPLAY: the delayed/duplicate settle of the original dispatch (attempt 1)
    // after the release (rev 2) and the teammate's claim (rev 3) is Stale — the owner is never
    // reverted to the creator; the plant replay returns the recorded view and touches nothing.
    assertEquals(store.settle(forest, U1, 1L, SettleOutcome.Confirmed, 5000L), SettleReply.Stale)
    assertEquals(store.plant(plant(), U1, 6000L).view.map(_.phase), Some(CreationPhase.Confirmed))
    assertEquals(store.lookup(ben, cid).exists(c =>
      c.ownership == (Ownership.Owned(ben): Ownership) && c.claimRev == CreationAutoClaim.ClaimedRev + 2),
      true)
    assertEquals(store.audit(forest).count(_.outcomeKind == CreationAudit.Confirmed), 1)
    assertEquals(store.journal(forest).count(_.op == "create"), 1)
  }

  test("failed and uncertain settles are terminal, audited and NEVER claimable") {
    val store = MemoryStore()
    store.plant(plant(commandId = "p-fail"), UF, 1000L)
    store.plant(plant(commandId = "p-unc", profile = "gardener"), UU, 1000L)
    val jobs = store.takeWork(forest, 8, 2000L)
    assertEquals(jobs.map(_.uuid).sorted, List(UU, UF)) // deterministic uuid order
    assertEquals(
      store.settle(forest, UF, 1L, SettleOutcome.Failed("adapter-500"), 3000L),
      SettleReply.Settled(CreationPhase.Failed): SettleReply)
    assertEquals(
      store.settle(forest, UU, 1L, SettleOutcome.Uncertain("timeout"), 3000L),
      SettleReply.Settled(CreationPhase.Uncertain): SettleReply)
    // Duplicate settles are Stale; phases are terminal (a late Confirmed cannot resurrect).
    assertEquals(store.settle(forest, UF, 1L, SettleOutcome.Confirmed, 4000L), SettleReply.Stale)
    assertEquals(store.settle(forest, UU, 1L, SettleOutcome.Confirmed, 4000L), SettleReply.Stale)
    // No conversation row EVER exists for failed/uncertain: never claimable, never public.
    assertEquals(store.lookup(ana, Creation.canonicalId(UF)), None)
    assertEquals(store.lookup(ana, Creation.canonicalId(UU)), None)
    assertEquals(store.submit(claimCmd(ana, "c-fail", Creation.canonicalId(UF), 0)).reply,
      Reply.Unavailable)
    assertEquals(store.journal(forest), Nil)
    assertEquals(store.head(forest), 0L)
    assertEquals(store.audit(forest).map(_.outcomeKind),
      List(CreationAudit.Planted, CreationAudit.Planted, "failed", "uncertain"))
    assertEquals(store.status(ana, forest, CommandId("p-fail")).flatMap(_.reason), Some("adapter-500"))
    assertEquals(store.status(ana, forest, CommandId("p-unc")).flatMap(_.reason), Some("timeout"))
  }

  test("stale/unknown settles never change state") {
    val store = MemoryStore()
    store.plant(plant(), U1, 1000L)
    assertEquals(store.settle(forest, U1, 1L, SettleOutcome.Confirmed, 2000L), SettleReply.Stale)
    assertEquals(store.settle(forest, "00000000-0000-4000-8000-000000000001", 1L,
      SettleOutcome.Confirmed, 2000L), SettleReply.Unknown)
    val jobs = store.takeWork(forest, 8, 2000L)
    assertEquals(store.settle(forest, U1, 2L, SettleOutcome.Confirmed, 3000L), SettleReply.Stale)
    assertEquals(store.settle(forest, U1, 0L, SettleOutcome.Confirmed, 3000L), SettleReply.Stale)
    assertEquals(store.lookup(ana, Creation.canonicalId(U1)), None)
    assertEquals(jobs.head.attempt, 1L)
    assertEquals(store.settle(forest, U1, 1L, SettleOutcome.Confirmed, 3000L),
      SettleReply.Settled(CreationPhase.Confirmed): SettleReply)
  }

  test("takeWork is bounded and ordered by (plantedAt, uuid)") {
    val store = MemoryStore()
    store.plant(plant(commandId = "p-c"), U3, 3000L)
    store.plant(plant(commandId = "p-a"), U1, 1000L)
    store.plant(plant(commandId = "p-b", profile = "gardener"), U2, 2000L)
    val firstTwo = store.takeWork(forest, 2, 4000L)
    assertEquals(firstTwo.map(_.uuid), List(U1, U2))
    val rest = store.takeWork(forest, 8, 4000L)
    assertEquals(rest.map(_.uuid), List(U3))
    intercept[ReadRequestError](store.takeWork(forest, 0, 4000L))
    intercept[ReadRequestError](store.takeWork(forest, Creation.MaxTakeBatch + 1, 4000L))
  }

  test("abandoned recovery: read-only, bounded, age-ordered, dispatched-pending only, CAS-safe") {
    val store = MemoryStore()
    store.plant(plant(commandId = "p-old"), U1, 1000L)
    store.plant(plant(commandId = "p-new", profile = "gardener"), U2, 2000L)
    store.plant(plant(commandId = "p-queued"), U3, 3000L)
    // Dispatch only the oldest two; p-queued stays queued.
    val taken = store.takeWork(forest, 2, 5000L)
    assertEquals(taken.map(_.uuid), List(U1, U2))
    // READ-ONLY recovery: repeated/duplicate lookups change nothing and return the SAME jobs
    // with the ALREADY-ASSIGNED attempt tokens; queued jobs are NEVER returned.
    val found1 = store.abandoned(forest, 9000L, 8)
    val found2 = store.abandoned(forest, 9000L, 8)
    // Same dispatch age (both dequeued at 5000) => deterministic uuid tie-break: U2 < U1.
    assertEquals(found1.map(_.uuid), List(U2, U1))
    assertEquals(found2, found1)
    assertEquals(found1.map(_.attempt), List(1L, 1L))
    // The dispatch-age threshold excludes newer dispatches.
    assertEquals(store.abandoned(forest, 4999L, 8).map(_.uuid), Nil)
    // Bounded (the age-ordered head is U2).
    assertEquals(store.abandoned(forest, 9000L, 1).map(_.uuid), List(U2))
    intercept[ReadRequestError](store.abandoned(forest, 9000L, 0))
    // A duplicate SETTLE of the same dispatch is safe: exactly one effect (CAS on attempt).
    assertEquals(store.settle(forest, U1, 1L, SettleOutcome.Confirmed, 6000L),
      SettleReply.Settled(CreationPhase.Confirmed): SettleReply)
    assertEquals(store.settle(forest, U1, 1L, SettleOutcome.Confirmed, 6000L), SettleReply.Stale)
    // Lookup-only recovery keeps the decision-2 birth: the rediscovered dispatch confirms into
    // a conversation EXCLUSIVELY owned by the ORIGINAL requester at rev 1 (never the worker).
    assertEquals(store.lookup(ana, Creation.canonicalId(U1)).exists(c =>
      c.ownership == (Ownership.Owned(ana): Ownership) && c.claimRev == CreationAutoClaim.ClaimedRev),
      true)
    // Settled jobs drop out of the recovery set; the still-dispatched one remains.
    assertEquals(store.abandoned(forest, 9000L, 8).map(_.uuid), List(U2))
    assertEquals(store.takeWork(forest, 8, 7000L).map(_.uuid), List(U3)) // queued still dispatchable
  }

  test("abandoned dispatch is not re-dispatched; recovery is reconcile+settle by UUID only") {
    val store = MemoryStore()
    store.plant(plant(), U1, 1000L)
    val jobs = store.takeWork(forest, 8, 2000L)
    assertEquals(jobs.length, 1)
    // Worker "crashes" after the remote effect: no settle. No duplicate effect on re-take.
    assertEquals(store.takeWork(forest, 8, 3000L), Nil)
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Pending))
    assertEquals(store.settle(forest, U1, 1L, SettleOutcome.Confirmed, 4000L),
      SettleReply.Settled(CreationPhase.Confirmed): SettleReply)
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Confirmed))
    // Unknown uuid: the reservation never happened — never invent a second creation.
    assertEquals(store.reconcile(forest, "00000000-0000-4000-8000-000000000009"), None)
    assertEquals(store.reconcile(ForestId("other"), U1), None)
  }

  test("grant revocation: queued work is cancelled + AUDITED, replay/status re-authorise, nothing leaks") {
    val store = MemoryStore()
    store.plant(plant(), U1, 1000L)
    // Revoke ana's Plant grant: the queued job is CANCELLED at dequeue time, never dispatched.
    assert(store.revokeGrant(ana, oak, StoreGrant.Plant))
    assertEquals(store.takeWork(forest, 8, 2000L), Nil)
    assertEquals(store.status(ana, forest, CommandId("plant-1")).map(_.phase), Some(CreationPhase.Failed))
    assertEquals(store.status(ana, forest, CommandId("plant-1")).flatMap(_.reason), Some("accessRevoked"))
    assertEquals(store.lookup(ana, Creation.canonicalId(U1)), None)
    // R2: the cancellation is AUDITED exactly like the PG interpreter's (settleTerminal path);
    // the accessRevoked REASON lives on the creation record (asserted via status above).
    assertEquals(store.audit(forest).map(_.outcomeKind),
      List(CreationAudit.Planted, CreationPhase.wireKey(CreationPhase.Failed)))
    // Replay after revocation discloses nothing (Unavailable, replayed).
    assertEquals(store.plant(plant(), U1, 3000L), PlantOutcome.unavailableReplayed)
    // Revoke Read as well: even the requester's status lookup goes dark.
    assert(store.revokeGrant(ana, oak, StoreGrant.Read))
    assertEquals(store.status(ana, forest, CommandId("plant-1")), None)
    // The audit rows are unchanged by later lookups/revokes (append-only).
    assertEquals(store.audit(forest).length, 2)
  }

  test("status is author-only and forest-scoped") {
    val store = MemoryStore()
    store.plant(plant(), U1, 1000L)
    assertEquals(store.status(ben, forest, CommandId("plant-1")), None) // foreign actor
    assertEquals(store.status(rae, forest, CommandId("plant-1")), None) // no Plant access either
    assertEquals(store.status(ana, ForestId("other"), CommandId("plant-1")), None) // foreign forest
    assertEquals(store.status(ana, forest, CommandId("plant-1")).isDefined, true)
  }

  test("plantChoices: deterministic authorized choices, actor-scoped, injectable restriction") {
    val store = MemoryStore()
    // Deterministic order: workspace id, THEN profile ascending — "gardener" BEFORE "scout".
    assertEquals(store.plantChoices(ana, forest), List((oak, "gardener"), (oak, "scout")))
    assertEquals(store.plantChoices(ben, forest), List((oak, "gardener"), (oak, "scout")))
    assertEquals(store.plantChoices(rae, forest), Nil) // reader: no Plant grant
    // Injected restriction: ben limited to scout, INDEPENDENT of the global grant set.
    val restricted = new MemoryStore(
      plantConfig = CreationConfig(
        CreationConfig.Synthetic.registeredWorkspaces,
        CreationConfig.Synthetic.registeredProfiles,
        CreationConfig.Synthetic.profileGrants + (
          ben -> Map(oak -> Set("scout"))),
      ),
    )
    assertEquals(restricted.plantChoices(ben, forest), List((oak, "scout")))
    // The restriction is enforced at plant too: ben/gardener is a refused private receipt.
    assertEquals(restricted.plant(plant(actor = ben, commandId = "b-gardener", profile = "gardener"),
      U1, 1000L), PlantOutcome.Unavailable)
    assertEquals(restricted.audit(forest).map(_.outcomeKind), List(CreationAudit.Refused))
    // Registered profiles are independent: an UNREGISTERED profile is refused even when granted.
    val unregistered = new MemoryStore(
      plantConfig = CreationConfig(
        CreationConfig.Synthetic.registeredWorkspaces,
        Set("scout"),
        CreationConfig.Synthetic.profileGrants,
      ),
    )
    assertEquals(unregistered.plantChoices(ana, forest), List((oak, "scout")))
    assertEquals(unregistered.plant(plant(commandId = "p-unreg", profile = "gardener"),
      U1, 1000L), PlantOutcome.Unavailable)
  }

  test("decision-2 ownership: creator owns at rev 1; reader refused, non-owner release refused, owner releases, teammate re-claims") {
    val store = MemoryStore()
    store.plant(plant(), U1, 1000L)
    // A SECOND creation stays pending while the first confirms: pending remains unclaimable
    // (the decision-2 auto-claim never transforms a pending/reserved state).
    store.plant(plant(commandId = "p-second"), U2, 1500L)
    val job = store.takeWork(forest, 8, 2000L).head
    assertEquals(job.uuid, U1) // plantedAt order: U1 (1000) before U2 (1500)
    store.settle(forest, job.uuid, job.attempt, SettleOutcome.Confirmed, 3000L)
    val cid = Creation.canonicalId(U1)
    // A pending creation has NO conversation row: claiming its id is Unavailable (unmodified).
    assertEquals(store.submit(claimCmd(ana, "c-pending", Creation.canonicalId(U2), 0)).reply,
      Reply.Unavailable)
    // Decision 2: the confirmed canvas is ALREADY exclusively owned by its creator (ana) at
    // rev 1 — a teammate's claim at the observed rev is AlreadyClaimed, never Claimed.
    assertEquals(store.submit(claimCmd(ben, "claim-c1", cid, CreationAutoClaim.ClaimedRev)).reply,
      Reply.AlreadyClaimed(ana, CreationAutoClaim.ClaimedRev))
    // A reader (no Claim grant) is Unauthorized at the eligibility layer, which decide maps to
    // Reply.Unavailable (the M1 disclosure-safe refusal shape).
    assertEquals(store.submit(claimCmd(rae, "c-reader", cid, CreationAutoClaim.ClaimedRev)).reply,
      Reply.Unavailable)
    // A NON-owner release is refused by decide (NotOwner) — release is never automatic.
    assertEquals(store.submit(Command(forest, ben, CommandId("rel-x"), cid, Intent.Release(1))).reply,
      Reply.NotOwner(1))
    // The OWNER (the creator) releases explicitly; the conversation then behaves like any other.
    assertEquals(store.submit(Command(forest, ana, CommandId("rel-o"), cid, Intent.Release(1))).reply,
      Reply.Released(2))
    assertEquals(store.lookup(ana, cid).map(_.ownership), Some(Ownership.Unowned: Ownership))
    // The TEAMMATE re-claims by the NORMAL rules at the fresh revision (the explicit
    // confirmedCanvas fact keeps the Growing creation eligible); no special privilege.
    assertEquals(store.submit(claimCmd(ben, "claim-after", cid, 2)).reply,
      Reply.Claimed(3))
    assertEquals(store.lookup(ben, cid).map(_.ownership), Some(Ownership.Owned(ben): Ownership))
    // UNRELATED state is unchanged: the non-Failed synthetic conversation (non-canvas id) keeps
    // exact M1 semantics — still Blocked (no confirmedCanvas fact for non-canvas ids).
    assertEquals(store.submit(claimCmd(ana, "c-grow", SyntheticSeed.otherOakConv, 0)).reply,
      Reply.Blocked)
    assertEquals(store.lookup(ana, SyntheticSeed.otherOakConv).map(_.claimRev), Some(0L))
    // And the Failed synthetic target is claimable exactly as in M1.
    assertEquals(store.submit(claimCmd(ana, "c-target", SyntheticSeed.targetConv, SyntheticSeed.targetRev)).reply,
      Reply.Claimed(SyntheticSeed.targetRev + 1))
  }

  test("two simultaneous creators yield two distinct conversations, each owned by its creator") {
    val store = MemoryStore()
    store.plant(plant(actor = ana, commandId = "plant-a"), UA, 1000L)
    store.plant(plant(actor = ben, commandId = "plant-b"), UB, 1000L)
    val jobs = store.takeWork(forest, 8, 2000L)
    // Deterministic dequeue order: same plantedAt => uuid order (UB "1111..." < UA "aaaa...").
    assertEquals(jobs.map(_.uuid), List(UB, UA))
    jobs.foreach(j => store.settle(forest, j.uuid, j.attempt, SettleOutcome.Confirmed, 3000L))
    assertNotEquals(Creation.canonicalId(UA), Creation.canonicalId(UB))
    // Decision 2: EACH creator exclusively owns THEIR OWN conversation at rev 1.
    assertEquals(store.lookup(ana, Creation.canonicalId(UA)).map(_.ownership),
      Some(Ownership.Owned(ana): Ownership))
    assertEquals(store.lookup(ana, Creation.canonicalId(UA)).map(_.claimRev),
      Some(CreationAutoClaim.ClaimedRev))
    assertEquals(store.lookup(ben, Creation.canonicalId(UB)).map(_.ownership),
      Some(Ownership.Owned(ben): Ownership))
    assertEquals(store.lookup(ben, Creation.canonicalId(UB)).map(_.claimRev),
      Some(CreationAutoClaim.ClaimedRev))
    // Cross-owner: neither creator can claim the other's conversation.
    assertEquals(store.submit(claimCmd(ana, "x-claim-b", Creation.canonicalId(UB),
      CreationAutoClaim.ClaimedRev)).reply,
      Reply.AlreadyClaimed(ben, CreationAutoClaim.ClaimedRev))
    assertEquals(store.head(forest), 2L)
    assertEquals(store.journal(forest).map(_.op).sorted, List("create", "create"))
    // Each create journal row carries ITS creator as owner_after.
    assertEquals(store.journal(forest).filter(_.op == "create")
      .flatMap(_.ownerAfter.map(_.value)).sorted, List("ana", "ben"))
  }

  test("confirmed creation appears at the TOP of the shared forest window; unrelated rows preserved") {
    val store = MemoryStore()
    val before = store.window(ana, forest, WindowRequest(anchor = None, after = 100)).nodes
    store.plant(plant(), U1, 1000L)
    val job = store.takeWork(forest, 8, 2000L).head
    store.settle(forest, job.uuid, job.attempt, SettleOutcome.Confirmed, 9000L)
    val cid = Creation.canonicalId(U1)
    // The newest root (birth 9000 > every seeded birth) leads ana's window-start page...
    val after = store.window(ana, forest, WindowRequest(anchor = None, after = 100)).nodes
    assertEquals(after.headOption.map(_.id.value), Some(cid.value))
    // ...and NO UNRELATED ROW changed: the pre-existing authorized rows are identical, in order.
    assertEquals(after.tail.map(_.id), before.map(_.id))
    // The confirmed conversation resolves with the live decision-2 claim state (rev 1, owned
    // by the original creator).
    assertEquals(store.resolve(ana, forest, NodeId(cid.value)),
      ResolveResult.Resolved(cid, CreationAutoClaim.ClaimedRev, Ownership.Owned(ana),
        ConversationStatus.Growing))
  }

  test("grant revoked AFTER dispatch, BEFORE settle: still born owned by the ORIGINAL requester") {
    val store = MemoryStore()
    store.plant(plant(), U1, 1000L)
    // Dispatch happens WHILE the grants are intact (takeWork rechecked them just before).
    val job = store.takeWork(forest, 8, 2000L).head
    assertEquals(job.uuid, U1)
    // EDGE CASE (m3-creation.md §7): the Plant grant is revoked AFTER dispatch, BEFORE settle.
    // settle NEVER re-checks grants — the remote effect already happened, and cancelling a
    // settled creation would desync Canvas. Confirmation proceeds; the auto-claim owner is the
    // PERSISTED requester from the creation record (never the worker, never a client label).
    assert(store.revokeGrant(ana, oak, StoreGrant.Plant))
    assertEquals(store.settle(forest, U1, 1L, SettleOutcome.Confirmed, 3000L),
      SettleReply.Settled(CreationPhase.Confirmed): SettleReply)
    val cid = Creation.canonicalId(U1)
    // The claim is born for the ORIGINAL requester and held until EXPLICIT release.
    assertEquals(store.lookup(ana, cid).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    assertEquals(store.lookup(ana, cid).map(_.claimRev), Some(CreationAutoClaim.ClaimedRev))
    assertEquals(store.lookup(ben, cid).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    // A teammate's claim is refused; the auto-claim grants NO permissions beyond the normal
    // rules: a fresh plant by the revoked requester is refused, the plant replay re-authorises.
    assertEquals(store.submit(claimCmd(ben, "c-after-revoke", cid, CreationAutoClaim.ClaimedRev)).reply,
      Reply.AlreadyClaimed(ana, CreationAutoClaim.ClaimedRev))
    assertEquals(store.plant(plant(commandId = "p-after"), U2, 4000L), PlantOutcome.Unavailable)
    assertEquals(store.plant(plant(), U1, 5000L), PlantOutcome.unavailableReplayed)
  }

  test("management follows the auto-claim: owner accepted at rev 1, non-owner and stale-pin denied") {
    val store = new MemoryStore(manageConfig = ManageConfig.Synthetic)
    store.plant(plant(), U1, 1000L)
    val job = store.takeWork(forest, 8, 2000L).head
    store.settle(forest, job.uuid, job.attempt, SettleOutcome.Confirmed, 3000L)
    val cid = Creation.canonicalId(U1)
    // The creator owns at rev 1: management by the OWNER at the FRESH revision is accepted;
    // management NEVER changes ownership or claim_rev (M4 rule), and a queued job applies
    // nothing yet (no journal/head at submit time).
    val ownerReq = ManageRequest(forest, ana, CommandId("mg-owner"), ManageAction.Archive,
      List(ManageTarget(cid, CreationAutoClaim.ClaimedRev)))
    assertEquals(store.submitManage(ownerReq, 4000L).results.map(_.outcome),
      List[ManageOutcome](ManageOutcome.Accepted(CreationAutoClaim.ClaimedRev)))
    // A NON-owner (ben) is denied — the refusal carries the fresh rev, no owner leak, no effect.
    val foreignReq = ManageRequest(forest, ben, CommandId("mg-foreign"), ManageAction.Archive,
      List(ManageTarget(cid, CreationAutoClaim.ClaimedRev)))
    assertEquals(store.submitManage(foreignReq, 5000L).results.map(_.outcome),
      List[ManageOutcome](ManageOutcome.NotOwner(CreationAutoClaim.ClaimedRev)))
    // A STALE pin (observed rev 0 — the pre-auto-claim baseline) is refused with the fresh rev.
    val staleReq = ManageRequest(forest, ana, CommandId("mg-stale"), ManageAction.Archive,
      List(ManageTarget(cid, 0L)))
    assertEquals(store.submitManage(staleReq, 6000L).results.map(_.outcome),
      List[ManageOutcome](ManageOutcome.Conflict(CreationAutoClaim.ClaimedRev)))
    // Ownership + revision are untouched by all three decisions; submitManage writes NO
    // journal/head — the only public trace is still the confirmation's single create.
    assertEquals(store.lookup(ana, cid).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    assertEquals(store.lookup(ana, cid).map(_.claimRev), Some(CreationAutoClaim.ClaimedRev))
    assertEquals(store.journal(forest).map(_.op), List("create"))
    assertEquals(store.head(forest), 1L)
  }