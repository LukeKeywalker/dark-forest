package darkforest.memory

import darkforest.core.*
import darkforest.core.ingest.*

/**
 * M4 Management interpreter tests for the deterministic reference interpreter
 * (spec `tools/engine/m4-management.md` §6 rows 1-23 + the memory integration card
 * `tools/engine/m4-memory.md`). Synthetic only: M1 seed identities (the worker grant set now
 * carries the additive `StoreGrant.Manage`), canonical canvas fixtures and a frozen clock
 * (explicit `nowMillis` arguments). The store is constructed with the EXPLICIT synthetic
 * injection `ManageConfig.Synthetic` — the default stays disabled (fail-closed) and is tested
 * as such. Mirrored against the real PostgreSQL interpreter in `PgManageSpec`.
 *
 * Static-only slot: authored, NOT yet executed.
 */
class MemoryManageSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  private val target = SyntheticSeed.targetConv
  private val otherOak = SyntheticSeed.otherOakConv

  // Canonical lowercase UUID fixtures (8-4-4-4-12 hex; java.util.UUID.toString() shapes).
  private val UC = "0c000000-0000-4000-8000-00000000000c"
  private val UA = "0a000000-0000-4000-8000-00000000000a"
  private val UD = "0d000000-0000-4000-8000-00000000000d"
  private val U9 = "09000000-0000-4000-8000-000000000009"

  private def manageStore(): MemoryStore =
    MemoryStore(
      manageConfig = ManageConfig.Synthetic,
      explanationConfig = darkforest.core.management.ExplanationConfig.Synthetic)

  private def req(
      actor: ActorId = ana,
      commandId: String = "mg-1",
      action: ManageAction = ManageAction.Archive,
      targets: List[ManageTarget] = List(ManageTarget(target, SyntheticSeed.targetRev)),
  ): ManageRequest =
    ManageRequest(forest, actor, CommandId(commandId), action, targets)

  private def claim(
      store: MemoryStore,
      actor: ActorId,
      commandId: String,
      cid: ConversationId,
      rev: Long,
  ): CommandOutcome =
    store.submit(Command(forest, actor, CommandId(commandId), cid, Intent.Claim(rev)))

  /** ana claims the free M1 target at revision 7 -> owner ana, revision 8. */
  private def claimedTarget(store: MemoryStore): Long =
    assertEquals(claim(store, ana, "claim-t", target, SyntheticSeed.targetRev).reply,
      Reply.Claimed(SyntheticSeed.targetRev + 1))
    SyntheticSeed.targetRev + 1

  /** Ingest a materialized legacy canvas conversation in oak (unowned, visible). */
  private def materializeCanvas(store: MemoryStore, uuid: String, t: Double): ConversationId =
    val node = NodeId("canvas:" + uuid)
    val batch = List(
      IngestEvent(EventId(s"e-create-$uuid"), node, t, EventKind.Create,
        EventData.fields(FieldsData(
          conversation = Some(uuid),
          metadata = Map(MetadataField.Workspace -> "oak")))))
    assertEquals(store.accept(forest, batch).isRight, true)
    Creation.canonicalId(uuid)

  test("archive acceptance queues exactly one job with a queued jobState and writes no journal or head yet") {
    val store = manageStore()
    val rev = claimedTarget(store)
    val headBefore = store.head(forest)
    val reply = store.submitManage(
      req(action = ManageAction.Archive, targets = List(ManageTarget(target, rev))), 1000L)
    assertEquals(reply.replayed, false)
    assertEquals(reply.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
    assertEquals(reply.results.map(_.jobState), List(Option(ManageJobState.Queued)))
    // No public projection yet: the effect applies at settle (pending-creation discipline).
    assertEquals(store.journal(forest).map(_.op), List("claim"))
    assertEquals(store.head(forest), headBefore)
    assertEquals(store.audit(forest).map(_.outcomeKind).last, "accepted")
  }

  test("settle applied archives the conversation, hides history, preserves owner and revision, and journals exactly once") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    val jobs = store.takeManageWork(forest, 10, 2000L)
    assertEquals(jobs.map(_.state), List(ManageJobState.Dispatched))
    assertEquals(jobs.head.attempt, 1L)
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 1L,
      ManageSettleOutcome.Applied, 3000L), ManageSettleReply.Applied(ManageAction.Archive))
    // Management NEVER advances claim_rev or ownership. M4-D2: the archive HIDES the row from
    // lookups/windows/resolve/history; the owner keeps a SCOPED MyClaims exception via the
    // trusted Archive record, and the journal preserves owner + revision exactly.
    assertEquals(store.lookup(ana, target), None) // hidden: no read disclosure
    assertEquals(store.history(ana, target, 10), None) // history hidden for EVERYONE
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.state), List(MyClaimState.Archived))
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.claimRev), List(rev))
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.conversationId), List(target))
    val entries = store.journal(forest)
    assertEquals(entries.map(_.op), List("claim", "archive"))
    assertEquals(entries.last.revBefore, rev)
    assertEquals(entries.last.revAfter, rev)
    assertEquals(entries.last.ownerAfter, Some(ana))
    assertEquals(store.head(forest), 2L) // claim + archive: exactly one archive commit
    // A duplicate settle of the same attempt is stale: the effect commits exactly once.
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 1L,
      ManageSettleOutcome.Applied, 4000L), ManageSettleReply.Stale)
    assertEquals(store.audit(forest).count(_.outcomeKind == "applied"), 1)
    assertEquals(store.journal(forest).count(_.op == "archive"), 1)
  }

  test("delete of an archived row is a real transition and writes the terminal tombstone preserving owner and revision") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    store.takeManageWork(forest, 10, 2000L)
    store.settleManage(forest, ana, CommandId("mg-1"), target, 1L, ManageSettleOutcome.Applied, 3000L)
    // Delete of the ARCHIVED row: a real transition (not a no-op).
    val reply = store.submitManage(
      req(commandId = "mg-2", action = ManageAction.Delete, targets = List(ManageTarget(target, rev))), 4000L)
    assertEquals(reply.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
    store.takeManageWork(forest, 10, 5000L)
    assertEquals(store.settleManage(forest, ana, CommandId("mg-2"), target, 1L,
      ManageSettleOutcome.Applied, 6000L), ManageSettleReply.Applied(ManageAction.Delete))
    // Terminal tombstone: hidden; owner + revision PRESERVED at the storage layer; MyClaims
    // discloses NOTHING deleted.
    assertEquals(store.lookup(ana, target), None) // hidden: no read disclosure
    assertEquals(store.myClaims(ana, forest, None, 10), List())
    assertEquals(store.journal(forest).map(_.op), List("claim", "archive", "delete"))
    // Archive of the deleted tombstone: refused. The tombstone is HIDDEN, so the generic hidden
    // refusal (Unavailable) precedes the terminal-archive Ineligible check — a deleted row is
    // never disclosed as a manageable state (M4-D2: deleted never gets the archive exception).
    val afterDelete = store.submitManage(
      req(commandId = "mg-3", action = ManageAction.Archive, targets = List(ManageTarget(target, rev))), 7000L)
    assertEquals(afterDelete.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
  }

  test("a reader without the manage grant and a non-member are unavailable with no owner or revision detail") {
    val store = manageStore()
    claimedTarget(store)
    // rae holds Read only (no Manage): never identifies the owner or a job.
    val asReader = store.submitManage(req(actor = rae, commandId = "mg-reader"), 1000L)
    assertEquals(asReader.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
    assertEquals(asReader.results.map(_.jobState), List(Option.empty[ManageJobState]))
    // An actor with no membership in the workspace at all: same refusal.
    val asStranger = store.submitManage(
      req(actor = ActorId("zed"), commandId = "mg-stranger"), 1000L)
    assertEquals(asStranger.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
    // Nothing was queued for either refusal.
    assertEquals(store.takeManageWork(forest, 10, 2000L), List())
  }

  test("a disabled manage config refuses every request as unavailable before any reservation") {
    val store = MemoryStore() // default: ManageConfig.Disabled (fail-closed)
    claimedTarget(store)
    val reply = store.submitManage(req(), 1000L)
    assertEquals(reply.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
    // NOTHING reserved: no audit, no receipt, no job — the key stays free (no reuse trap).
    assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed"))
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-1")), None)
    assertEquals(store.takeManageWork(forest, 10, 2000L), List())
    // A second identical request is still a plain refusal (nothing was reserved).
    val again = store.submitManage(req(), 3000L)
    assertEquals(again.replayed, false)
    assertEquals(again.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
  }

  test("a non-owner sees notOwner with the fresh revision and no owner identity; ownership precedes the in-flight block") {
    val store = manageStore()
    val rev = claimedTarget(store)
    val asBen = store.submitManage(req(actor = ben, commandId = "mg-ben"), 1000L)
    assertEquals(asBen.results.map(_.outcome), List[ManageOutcome](ManageOutcome.NotOwner(rev)))
    // With a job DISPATCHED on the target, a non-owner still gets NotOwner (never Blocked):
    // a non-owner never learns that a job is in flight.
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 2000L)
    store.takeManageWork(forest, 10, 3000L)
    val benDuringFlight = store.submitManage(req(actor = ben, commandId = "mg-ben-2"), 4000L)
    assertEquals(benDuringFlight.results.map(_.outcome), List[ManageOutcome](ManageOutcome.NotOwner(rev)))
  }

  test("a stale pin conflicts with the fresh revision and a corrected attempt is a new explicit command") {
    val store = manageStore()
    claimedTarget(store) // target now at revision 8
    // Stale pin at 7: Conflict carries the FRESH observed revision; never a silent refresh.
    val stale = store.submitManage(req(targets = List(ManageTarget(target, 7L))), 1000L)
    assertEquals(stale.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Conflict(8L)))
    assertEquals(stale.results.map(_.jobState), List(Option.empty[ManageJobState]))
    // No retry channel: the corrected attempt is a NEW command (new command id), always allowed.
    val corrected = store.submitManage(
      req(commandId = "mg-2", targets = List(ManageTarget(target, 8L))), 2000L)
    assertEquals(corrected.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(8L)))
  }

  test("a dispatched job blocks transfers while queued work does not") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    // QUEUED work does not block: a foreign claim reaches the ordinary claim decision.
    val foreignWhileQueued = claim(store, ben, "claim-ben", target, rev)
    assertEquals(foreignWhileQueued.reply, Reply.AlreadyClaimed(ana, rev))
    // DISPATCHED work blocks transfers (claim AND release) via PendingProtectedAction.
    store.takeManageWork(forest, 10, 2000L)
    val ownerRelease = store.submit(
      Command(forest, ana, CommandId("rel-1"), target, Intent.Release(rev)))
    assertEquals(ownerRelease.reply, Reply.Blocked)
    val foreignClaim = claim(store, ben, "claim-ben-2", target, rev)
    assertEquals(foreignClaim.reply, Reply.Blocked)
  }

  test("a non-top-level target is ineligible: a nested canvas under a visible ancestor never qualifies") {
    val store = manageStore()
    val t = 1700000000.0
    val canvasA = materializeCanvas(store, UA, t)
    val sessionA = NodeId("session:a")
    // Stage sessionA under canvasA so the nested canvas has a REAL visible ancestor.
    assertEquals(store.accept(forest, List(
      IngestEvent(EventId("e-session-a"), sessionA, t + 5, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(NodeId("canvas:" + UA)))))),
      ).isRight, true)
    val canvasB = materializeCanvas(store, UC, t + 10)
    // Stage canvasB UNDER sessionA (a nested independent canvas projection): the staged
    // parent edge is the legacy eligibility source.
    assertEquals(store.accept(forest, List(
      IngestEvent(EventId("e-nest"), NodeId("canvas:" + UC), t + 20, EventKind.Create,
        EventData.fields(FieldsData(
          parent = Some(sessionA), conversation = Some(UC),
          metadata = Map(MetadataField.Workspace -> "oak"))))),
      ).isRight, true)
    // ana owns canvasA; canvasB is nested under a VISIBLE ancestor => not top-level.
    assertEquals(claim(store, ana, "claim-a", canvasA, 0L).reply, Reply.Claimed(1L))
    val reply = store.submitManage(
      req(targets = List(ManageTarget(canvasB, 0L))), 1000L)
    // canvasB is unowned: ownership is decided BEFORE the top-level fact (NotOwner, rev 0).
    assertEquals(reply.results.map(_.outcome), List[ManageOutcome](ManageOutcome.NotOwner(0L)))
    // ben claims canvasB (legacy-materialized eligible) and retries: now top-level fails.
    assertEquals(claim(store, ben, "claim-b", canvasB, 0L).reply, Reply.Claimed(1L))
    val nested = store.submitManage(
      req(actor = ben, commandId = "mg-nested", targets = List(ManageTarget(canvasB, 1L))), 2000L)
    assertEquals(nested.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Ineligible(1L)))
  }

  test("a cross-owner cascade through a projected run is refused and a corrected attempt re-decides") {
    val store = manageStore()
    val rev = claimedTarget(store)
    // ben owns a legacy-materialized canvas conversation (oak, unowned -> claimed).
    val canvasC = materializeCanvas(store, UC, 1700000000.0)
    assertEquals(claim(store, ben, "claim-c", canvasC, 0L).reply, Reply.Claimed(1L))
    // A projected run under ana's target root resolving to ben's conversation: the cascade
    // crosses owners -> Ineligible (plan §3: reject cascades affecting another owner). The
    // M4-D2 BFS walks the root's children (visited starts EMPTY so the root is walked).
    store.addNode(TreeNode(
      id = NodeId("n-cascade"), forestId = forest, workspaceId = oak,
      conversationId = canvasC, kind = NodeKind.Run, parentId = Some(NodeId("n-oak-a")),
      status = ConversationStatus.Growing, archived = false, hidden = false,
      birth = 500L, severity = 0L))
    val crossed = store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    assertEquals(crossed.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Ineligible(rev)))
    // Remove the crossing run; a corrected attempt is a NEW explicit command (no retry
    // channel): the archived-free target now accepts (a replay under mg-1 would return the
    // recorded Ineligible outcome, never a fresh decision).
    assertEquals(store.removeNode(NodeId("n-cascade")), 1)
    val clean = store.submitManage(
      req(commandId = "mg-2", targets = List(ManageTarget(target, rev))), 2000L)
    assertEquals(clean.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
  }

  test("a nested canonical canvas owned by ANOTHER owner breaks the cascade (fail closed)") {
    val store = manageStore()
    val t = 1700000000.0
    val canvasA = materializeCanvas(store, UA, t)
    assertEquals(claim(store, ana, "claim-a", canvasA, 0L).reply, Reply.Claimed(1L))
    val sessionA = NodeId("session:a")
    assertEquals(store.accept(forest, List(
      IngestEvent(EventId("e-session-a"), sessionA, t + 5, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(NodeId("canvas:" + UA)))))),
      ).isRight, true)
    val canvasB = materializeCanvas(store, UC, t + 10)
    // Stage canvasB UNDER sessionA: a nested independent canvas projection (staged edge only).
    assertEquals(store.accept(forest, List(
      IngestEvent(EventId("e-nest"), NodeId("canvas:" + UC), t + 20, EventKind.Create,
        EventData.fields(FieldsData(
          parent = Some(sessionA), conversation = Some(UC),
          metadata = Map(MetadataField.Workspace -> "oak")))),
      )).isRight, true)
    // ben owns the nested canvas canvasB.
    assertEquals(claim(store, ben, "claim-b", canvasB, 0L).reply, Reply.Claimed(1L))
    // ana archives her top-level canvasA: the M4-D2 cascade follows BOTH the projected index and
    // the staged parent edges down to the nested canvasB owned by ben -> cross-owner -> Ineligible.
    val crossed = store.submitManage(
      req(targets = List(ManageTarget(canvasA, 1L))), 1000L)
    assertEquals(crossed.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Ineligible(1L)))
  }

  test("a nested canonical canvas that is NOT another owner's does not break the cascade") {
    val store = manageStore()
    val t = 1700000000.0
    val canvasA = materializeCanvas(store, UA, t)
    assertEquals(claim(store, ana, "claim-a", canvasA, 0L).reply, Reply.Claimed(1L))
    val sessionA = NodeId("session:a")
    assertEquals(store.accept(forest, List(
      IngestEvent(EventId("e-session-a"), sessionA, t + 5, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(NodeId("canvas:" + UA)))))),
      ).isRight, true)
    val canvasB = materializeCanvas(store, UC, t + 10)
    assertEquals(store.accept(forest, List(
      IngestEvent(EventId("e-nest"), NodeId("canvas:" + UC), t + 20, EventKind.Create,
        EventData.fields(FieldsData(
          parent = Some(sessionA), conversation = Some(UC),
          metadata = Map(MetadataField.Workspace -> "oak")))),
      )).isRight, true)
    // canvasB stays UNOWNED: no other owner in the cascade -> the nested canvas never breaks it.
    val clean = store.submitManage(
      req(targets = List(ManageTarget(canvasA, 1L))), 1000L)
    assertEquals(clean.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(1L)))
  }

  test("batch shape violations are refused before any reservation") {
    val store = manageStore()
    val rev = claimedTarget(store)
    intercept[ManageRequestError](store.submitManage(
      req(targets = Nil), 1000L)) // empty batch
    intercept[ManageRequestError](store.submitManage(
      req(targets = List(ManageTarget(target, rev), ManageTarget(target, rev))), 1000L)) // duplicate id
    intercept[ManageRequestError](store.submitManage(
      req(targets = List(ManageTarget(target, -1L))), 1000L)) // negative revision
    intercept[ManageRequestError](store.submitManage(
      req(targets = (1 to 1001).map(i => ManageTarget(ConversationId(s"conv-x-$i"), 0L)).toList), 1000L))
    // Nothing reserved by the refused shapes.
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-1")), None)
    assertEquals(store.audit(forest).map(_.outcomeKind), List("claimed"))
  }

  test("command ids are shared across families in both directions including refusal receipts") {
    val store = manageStore()
    val rev = claimedTarget(store) // claim cmd "claim-t"
    // claim id -> manage: reuse.
    intercept[CommandIdReuse](store.submitManage(
      req(commandId = "claim-t", targets = List(ManageTarget(target, rev))), 1000L))
    // manage id -> claim / plant / explanation: reuse.
    store.submitManage(req(commandId = "mg-1", targets = List(ManageTarget(target, rev))), 1000L)
    intercept[CommandIdReuse](store.submit(
      Command(forest, ana, CommandId("mg-1"), otherOak, Intent.Claim(0L))))
    intercept[CommandIdReuse](store.plant(
      Plant(forest, ana, CommandId("mg-1"), oak, "scout"),
      "11111111-2222-4333-8444-555555555555", 2000L))
    intercept[CommandIdReuse](store.requestExplanation(
      darkforest.core.management.ExplanationRequest(
        forest, ana, CommandId("mg-1"), target, NodeId("n-oak-a"), EventId("1")), 3000L))
    // creation id -> manage: reuse.
    store.plant(Plant(forest, ben, CommandId("plant-1"), oak, "scout"),
      "22222222-3333-4444-8555-666666666666", 4000L)
    intercept[CommandIdReuse](store.submitManage(
      req(commandId = "plant-1", actor = ben, targets = List(ManageTarget(target, rev))), 5000L))
    // explanation refusal id -> manage and claim: reuse (private refusals hold the key).
    val refused = store.requestExplanation(
      darkforest.core.management.ExplanationRequest(
        forest, ActorId("zed"), CommandId("ex-1"), target, NodeId("n-oak-a"), EventId("1")), 6000L)
    assert(refused.isInstanceOf[darkforest.core.management.ExplanationViewOrRefusal.Refused])
    intercept[CommandIdReuse](store.submitManage(
      req(commandId = "ex-1", actor = ActorId("zed"), targets = List(ManageTarget(target, rev))), 7000L))
    intercept[CommandIdReuse](store.submit(
      Command(forest, ActorId("zed"), CommandId("ex-1"), otherOak, Intent.Claim(0L))))
  }

  test("claim and plant collide in BOTH directions on the shared key including after a refusal (M4-D4)") {
    val store = manageStore()
    // plant key -> claim: reuse. M4-D4 fix: the creation tables belong to CREATE and are
    // checked by CLAIM too (they were previously skipped, letting the claim slip through).
    assertEquals(
      store.plant(Plant(forest, ana, CommandId("k1"), oak, "scout"), U9, 100L)
        .view.map(_.phase), Some(CreationPhase.Pending))
    intercept[CommandIdReuse](
      store.submit(Command(forest, ana, CommandId("k1"), otherOak, Intent.Claim(0L))))
    // claim key -> plant: reuse (the reverse direction).
    assertEquals(
      claim(store, ben, "k2", target, SyntheticSeed.targetRev).reply,
      Reply.Claimed(SyntheticSeed.targetRev + 1))
    intercept[CommandIdReuse](
      store.plant(Plant(forest, ben, CommandId("k2"), oak, "scout"), UA, 200L))
    // A PRIVATE creation refusal holds the key against claim as well.
    assertEquals(store.plant(Plant(forest, rae, CommandId("k3"), oak, "scout"), UD, 300L),
      PlantOutcome.Unavailable)
    intercept[CommandIdReuse](
      store.submit(Command(forest, rae, CommandId("k3"), otherOak, Intent.Claim(0L))))
  }

  test("identical plant and claim receipts replay for the same owner while unrelated actors reuse ids freely (M4-D4)") {
    val store = manageStore()
    // Same-owner plant replay: identical input returns the RECORDED outcome. M4-D4 fix: the
    // create family's OWN tables are excluded from the cross-family check, so the replay is
    // no longer mistaken for reuse by its own creation row.
    val first = store.plant(Plant(forest, ana, CommandId("r1"), oak, "scout"), U9, 100L)
    val again = store.plant(Plant(forest, ana, CommandId("r1"), oak, "scout"), U9, 500L)
    assertEquals(again.replayed, true)
    assertEquals(again.view.map(_.conversationId), first.view.map(_.conversationId))
    // Different input under the same owner+id is reuse, never a silent rebind.
    intercept[CommandIdReuse](
      store.plant(Plant(forest, ana, CommandId("r1"), oak, "elsewhere"), U9, 600L))
    // An UNRELATED actor may use the SAME command id under the same family freely.
    assertEquals(store.plant(Plant(forest, ben, CommandId("r1"), oak, "scout"), UA, 200L)
      .view.isDefined, true)
    // Same-owner claim replay still replays (the claim family's own receipt is excluded).
    assertEquals(claim(store, ana, "r2", target, SyntheticSeed.targetRev).reply,
      Reply.Claimed(SyntheticSeed.targetRev + 1))
    assertEquals(claim(store, ana, "r2", target, SyntheticSeed.targetRev).replayed, true)
  }

  test("private refusal receipts hold the key against every other family and change no effects (M4-D4)") {
    val store = manageStore()
    val journalBefore = store.journal(forest).length
    val headBefore = store.head(forest)
    // rae is Read-only: the plant is refused and the PRIVATE refusal receipt reserves the key.
    assertEquals(store.plant(Plant(forest, rae, CommandId("rk"), oak, "scout"), U9, 100L),
      PlantOutcome.Unavailable)
    // Identical replay stays refused forever (no silent conversion into a plant).
    val replay = store.plant(Plant(forest, rae, CommandId("rk"), oak, "scout"), U9, 200L)
    assertEquals(replay.replayed, true)
    assertEquals(replay.view, None)
    // Every OTHER family collides on the refused key BEFORE any permission check.
    intercept[CommandIdReuse](
      store.submit(Command(forest, rae, CommandId("rk"), otherOak, Intent.Claim(0L))))
    intercept[CommandIdReuse](store.submitManage(req(actor = rae, commandId = "rk"), 300L))
    intercept[CommandIdReuse](store.requestExplanation(
      darkforest.core.management.ExplanationRequest(
        forest, rae, CommandId("rk"), target, NodeId("n-oak-a"), EventId("1")), 400L))
    // No effects changed by ANY of the refusals: no claim, no journal, no head.
    assertEquals(store.myClaims(rae, forest, None, 10), List())
    assertEquals(store.journal(forest).length, journalBefore)
    assertEquals(store.head(forest), headBefore)
  }

  test("identical input replays the recorded reply and a reordered batch is a reuse violation") {
    val store = manageStore()
    val rev = claimedTarget(store)
    val targets = List(ManageTarget(target, rev), ManageTarget(otherOak, 0L))
    val first = store.submitManage(req(targets = targets), 1000L)
    assertEquals(first.results.map(_.outcome),
      List[ManageOutcome](ManageOutcome.Accepted(rev), ManageOutcome.NotOwner(0L)))
    // Identical input (EXACT stored fields): the recorded reply replays after re-check.
    val replay = store.submitManage(req(targets = targets), 2000L)
    assertEquals(replay.replayed, true)
    assertEquals(replay.results.map(_.outcome), first.results.map(_.outcome))
    // A REORDERED batch under the same id is ambiguous input: reuse, never a silent re-order.
    intercept[CommandIdReuse](store.submitManage(req(targets = targets.reverse), 3000L))
    // No duplicate job: only the first decision queued work.
    assertEquals(store.takeManageWork(forest, 10, 4000L).map(_.commandId), List(CommandId("mg-1")))
  }

  test("receipt lookup re-authorises per target after a grant revoke and never leaks a revoked outcome") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(
      req(targets = List(ManageTarget(target, rev), ManageTarget(otherOak, 0L))), 1000L)
    // While access holds, the receipt replays the recorded outcomes with current job state.
    val before = store.manageReceipt(ana, forest, CommandId("mg-1"))
    assertEquals(before.map(_.results.map(_.outcome)),
      Some(List[ManageOutcome](ManageOutcome.Accepted(rev), ManageOutcome.NotOwner(0L))))
    assertEquals(before.map(_.results.map(_.jobState)),
      Some(List(Option(ManageJobState.Queued), Option.empty[ManageJobState])))
    // Revoke the Manage grant: every target loses access -> the lookup discloses NOTHING.
    assert(store.revokeGrant(ana, oak, StoreGrant.Manage))
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-1")), None)
    // An identical-input submit under the revoked key also answers per-target Unavailable.
    val revoked = store.submitManage(
      req(targets = List(ManageTarget(target, rev), ManageTarget(otherOak, 0L))), 2000L)
    assertEquals(revoked.replayed, true)
    assertEquals(revoked.results.map(_.outcome),
      List[ManageOutcome](ManageOutcome.Unavailable, ManageOutcome.Unavailable))
    assertEquals(revoked.results.map(_.jobState),
      List(Option.empty[ManageJobState], Option.empty[ManageJobState]))
  }

  test("a queued job is cancelled when its guards were revoked and never reaches the adapter") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    // Serialized revoke (committed before the dequeue): the guard recheck fails at dispatch.
    assert(store.revokeGrant(ana, oak, StoreGrant.Manage))
    assertEquals(store.takeManageWork(forest, 10, 2000L), List()) // cancelled, NOT returned
    assertEquals(store.audit(forest).map(_.outcomeKind).last, "cancelled")
    // The cancelled job is terminal: nothing further dispatches for the command.
    assertEquals(store.takeManageWork(forest, 10, 3000L), List())
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 1L,
      ManageSettleOutcome.Applied, 4000L), ManageSettleReply.Stale)
  }

  test("release while a job is queued is allowed and the queued job is cancelled at dispatch") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    // QUEUED work does not block the owner's explicit release (plan §3 confirmed rule).
    val released = store.submit(Command(forest, ana, CommandId("rel-1"), target, Intent.Release(rev)))
    assertEquals(released.reply, Reply.Released(rev + 1))
    // At dispatch the ownership guard no longer holds: the job is cancelled, never dispatched.
    assertEquals(store.takeManageWork(forest, 10, 2000L), List())
    assertEquals(store.audit(forest).map(_.outcomeKind).last, "cancelled")
    assertEquals(store.journal(forest).map(_.op), List("claim", "release")) // no archive effect
  }

  test("an uncertain settle keeps transfers blocked and recovers by guarded re-settle on the same attempt") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    store.takeManageWork(forest, 10, 2000L)
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 1L,
      ManageSettleOutcome.Uncertain("adapter timeout"), 3000L),
      ManageSettleReply.Applied(ManageAction.Archive))
    // Transfers stay blocked while the outcome is unresolved.
    assertEquals(store.submit(Command(forest, ana, CommandId("rel-2"), target, Intent.Release(rev))).reply,
      Reply.Blocked)
    // Read-only recovery rediscovers the job with the ALREADY-ASSIGNED attempt token.
    val abandoned = store.manageAbandoned(forest, 3000L, 10)
    assertEquals(abandoned.map(_.state), List(ManageJobState.Uncertain))
    assertEquals(abandoned.map(_.attempt), List(1L))
    // The adapter lookup resolves: a guarded re-settle on the SAME attempt commits the effect.
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 1L,
      ManageSettleOutcome.Applied, 4000L), ManageSettleReply.Applied(ManageAction.Archive))
    // M4-D2: the committed archive HIDES the row; the owner sees it via the scoped MyClaims.
    assertEquals(store.lookup(ana, target), None)
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.state), List(MyClaimState.Archived))
    // A duplicate settle (terminal state absorbs) is stale.
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 1L,
      ManageSettleOutcome.Applied, 5000L), ManageSettleReply.Stale)
  }

  test("abandoned dispatch recovery is read-only and a duplicate settle is stale") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    store.takeManageWork(forest, 10, 2000L)
    // Repeated recovery lookups change nothing and return the same attempt tokens.
    assertEquals(store.manageAbandoned(forest, 2000L, 10).map(_.attempt), List(1L))
    assertEquals(store.manageAbandoned(forest, 2000L, 10).map(_.attempt), List(1L))
    assertEquals(store.takeManageWork(forest, 10, 3000L), List()) // the job is dispatched already
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 1L,
      ManageSettleOutcome.Applied, 4000L), ManageSettleReply.Applied(ManageAction.Archive))
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 1L,
      ManageSettleOutcome.Applied, 5000L), ManageSettleReply.Stale)
  }

  test("settle with a wrong attempt or an unknown key is stale or unknown with no state change") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    store.takeManageWork(forest, 10, 2000L)
    // Wrong attempt token: stale, no change; the job stays dispatched (transfers stay blocked).
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 2L,
      ManageSettleOutcome.Applied, 3000L), ManageSettleReply.Stale)
    // Unknown command key in this forest: unknown.
    assertEquals(store.settleManage(forest, ana, CommandId("nope"), target, 1L,
      ManageSettleOutcome.Applied, 4000L), ManageSettleReply.Unknown)
    assertEquals(store.submit(Command(forest, ana, CommandId("rel-3"), target, Intent.Release(rev))).reply,
      Reply.Blocked) // still dispatched
    assertEquals(store.lookup(ana, target).map(_.archived), Some(false)) // no effect applied
  }

  test("a rejected settle cancels the job with no effect and no journal row") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    store.takeManageWork(forest, 10, 2000L)
    assertEquals(store.settleManage(forest, ana, CommandId("mg-1"), target, 1L,
      ManageSettleOutcome.Rejected("adapter refused"), 3000L),
      ManageSettleReply.Applied(ManageAction.Archive)) // committed settle; the job is cancelled
    assertEquals(store.lookup(ana, target).map(_.archived), Some(false)) // NO effect
    assertEquals(store.journal(forest).map(_.op), List("claim")) // NO journal
    assertEquals(store.audit(forest).map(_.outcomeKind).last, "cancelled")
    // No retry channel: a corrected attempt is a NEW explicit command.
    val corrected = store.submitManage(
      req(commandId = "mg-2", targets = List(ManageTarget(target, rev))), 4000L)
    assertEquals(corrected.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
  }

  test("myClaims is minimal, keyset-paginated and never discloses hidden, foreign or deleted rows") {
    val store = manageStore()
    val rev = claimedTarget(store)
    // ana also owns a confirmed creation canvas: decision 2 ([M5-DEMO-CREATOR-20261224-0859],
    // retained by [M5-CANVAS-OWNER-20261224-0901]) — the FIRST VISIBLE conversation is born
    // EXCLUSIVELY claimed by its persisted ORIGINAL requester at rev 1 (the automatic ownership;
    // NO synthetic claim submission ever writes a receipt/claimed-audit/claim-journal row).
    assertEquals(store.plant(Plant(forest, ana, CommandId("plant-9"), oak, "scout"), U9, 100L)
      .view.map(_.phase), Some(CreationPhase.Pending))
    store.takeWork(forest, 10, 200L)
    store.settle(forest, U9, 1L, SettleOutcome.Confirmed, 300L)
    // The automatic ownership + rev 1 are asserted DIRECTLY (independent of any claim command).
    assertEquals(store.lookup(ana, Creation.canonicalId(U9)).map(_.ownership),
      Some(Ownership.Owned(ana): Ownership))
    assertEquals(store.lookup(ana, Creation.canonicalId(U9)).map(_.claimRev), Some(1L))
    // An EXPLICIT same-owner claim at the CURRENT revision is a no-op Unchanged — never a second
    // Claimed, no extra journal/head (the claim-family probe is preserved, not weakened).
    assertEquals(claim(store, ana, "claim-9", Creation.canonicalId(U9), 1L).reply,
      Reply.Unchanged(1L))
    // ben owns a legacy-materialized canvas conversation.
    val canvasC = materializeCanvas(store, UC, 1700000000.0)
    assertEquals(claim(store, ben, "claim-c", canvasC, 0L).reply, Reply.Claimed(1L))
    // ana's claims: own ACTIVE rows only, ordered by conversation id ASCENDING (keyset).
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.conversationId),
      List(Creation.canonicalId(U9), target))
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.state),
      List(MyClaimState.Active, MyClaimState.Active))
    // Keyset pagination: strictly AFTER the cursor id, bounded (no offsets).
    assertEquals(store.myClaims(ana, forest, Some(Creation.canonicalId(U9)), 10)
      .map(_.conversationId), List(target))
    assertEquals(store.myClaims(ana, forest, Some(target), 10), List())
    // ben sees ONLY his own; the hidden seeded conversation never appears for anyone.
    assertEquals(store.myClaims(ben, forest, None, 10).map(_.conversationId), List(canvasC))
    assertEquals(store.myClaims(rae, forest, None, 10), List()) // rae owns nothing
    // After archive: the entry stays visible to the owner as ARCHIVED (explicit Release only).
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 2000L)
    store.takeManageWork(forest, 10, 3000L)
    store.settleManage(forest, ana, CommandId("mg-1"), target, 1L, ManageSettleOutcome.Applied, 4000L)
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.state),
      List(MyClaimState.Active, MyClaimState.Archived))
    // After delete: the tombstone is NEVER disclosed.
    store.submitManage(
      req(commandId = "mg-2", action = ManageAction.Delete, targets = List(ManageTarget(target, rev))), 5000L)
    store.takeManageWork(forest, 10, 6000L)
    store.settleManage(forest, ana, CommandId("mg-2"), target, 1L, ManageSettleOutcome.Applied, 7000L)
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.conversationId),
      List(Creation.canonicalId(U9)))
    // Limit bounds are caller errors.
    intercept[ReadRequestError](store.myClaims(ana, forest, None, 0))
    intercept[ReadRequestError](store.myClaims(ana, forest, None, 101))
  }

  test("an archived row survives a later ingest batch: archived stays true and history stays hidden") {
    val store = manageStore()
    val t = 1700000000.0
    val canvasA = materializeCanvas(store, UA, t)
    assertEquals(claim(store, ana, "claim-a", canvasA, 0L).reply, Reply.Claimed(1L))
    store.submitManage(req(targets = List(ManageTarget(canvasA, 1L))), 1000L)
    store.takeManageWork(forest, 10, 2000L)
    store.settleManage(forest, ana, CommandId("mg-1"), canvasA, 1L, ManageSettleOutcome.Applied, 3000L)
    assertEquals(store.history(ana, canvasA, 10), None) // history hidden for EVERYONE
    // A LATER ingest batch (a new event on the same canvas root) must NOT reset the store-level
    // archive: the explicit manage state wins over the ingest sync copy.
    val sessionA = NodeId("session:a")
    assertEquals(store.accept(forest, List(
      IngestEvent(EventId("e-session-a"), sessionA, t + 50, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(NodeId("canvas:" + UA)),
          activity = Some(RunActivity.Thinking)))),
      IngestEvent(EventId("e-late"), NodeId("canvas:" + UA), t + 60, EventKind.Heartbeat,
        EventData.fields(FieldsData(state = Some(RunState.Finished))))),
      ).isRight, true)
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.state), List(MyClaimState.Archived))
    // M4-D2: the archive stays HIDDEN through the later ingest batch (the confirmed LOCAL
    // managed Archive record keeps the M3 sync hiding the row).
    assertEquals(store.lookup(ana, canvasA), None)
    assertEquals(store.history(ana, canvasA, 10), None)
    // The owner's explicit pinned Release still works while archived (M4-D2 scoped exception).
    val released = store.submit(
      Command(forest, ana, CommandId("rel-a"), canvasA, Intent.Release(1L)))
    assertEquals(released.reply, Reply.Released(2L))
    // After the release the row is UNOWNED: it leaves the owner's MyClaims (rev preserved).
    assertEquals(store.myClaims(ana, forest, None, 10), List())
  }

  test("the archive exception is scoped: owner Release works while every Claim stays refused") {
    val store = manageStore()
    val rev = claimedTarget(store)
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    store.takeManageWork(forest, 10, 2000L)
    store.settleManage(forest, ana, CommandId("mg-1"), target, 1L, ManageSettleOutcome.Applied, 3000L)
    // The archived row is HIDDEN. The M4-D2 exception is Release-ONLY: a foreign Claim and even
    // the owner's own Claim stay Unavailable (no other command bypasses `hidden`).
    assertEquals(claim(store, ben, "claim-ben", target, rev).reply, Reply.Unavailable)
    assertEquals(store.submit(
      Command(forest, ana, CommandId("claim-ana-2"), target, Intent.Claim(rev))).reply,
      Reply.Unavailable)
    // The owner's EXPLICIT pinned Release is the one allowed action (scoped exception).
    assertEquals(store.submit(
      Command(forest, ana, CommandId("rel-archived"), target, Intent.Release(rev))).reply,
      Reply.Released(rev + 1))
    // A GENERIC hidden row never gets the exception: the seeded secret conversation stays
    // Unavailable for its (non-owner) readers even though they hold Read.
    assertEquals(store.submit(
      Command(forest, ana, CommandId("rel-secret"), SyntheticForest.secretConv, Intent.Release(0L))).reply,
      Reply.Unavailable)
  }

  test("an OBSERVER (ingest) archive also backs the scoped exception: MyClaims + owner Release") {
    val store = manageStore()
    val t = 1700000000.0
    val canvasA = materializeCanvas(store, UA, t)
    assertEquals(claim(store, ana, "claim-a", canvasA, 0L).reply, Reply.Claimed(1L))
    // An OBSERVER archive through the M3 ingest path (a Metadata archived=true event on the
    // canvas root): the conversation hides via the ingest sync, but the STORE manage state
    // stays Live — the trusted archive is the ingest managed record.
    assertEquals(store.accept(forest, List(
      IngestEvent(EventId("e-obs-arch"), NodeId("canvas:" + UA), t + 50, EventKind.Metadata,
        EventData.fields(FieldsData(archived = Some(true)))),
      )).isRight, true)
    // The owner still sees the row in MyClaims as ARCHIVED (observer Archive is trusted) and can
    // explicitly Release it; owner + revision survived the ingest sync untouched.
    assertEquals(store.myClaims(ana, forest, None, 10).map(_.state), List(MyClaimState.Archived))
    assertEquals(store.lookup(ana, canvasA), None) // hidden through the ingest sync
    val released = store.submit(
      Command(forest, ana, CommandId("rel-obs"), canvasA, Intent.Release(1L)))
    assertEquals(released.reply, Reply.Released(2L))
  }

  test("a deleted tombstone preserves owner and revision through a later ingest batch and never reappears") {
    val store = manageStore()
    val t = 1700000000.0
    val canvasD = materializeCanvas(store, UD, t)
    assertEquals(claim(store, ana, "claim-d", canvasD, 0L).reply, Reply.Claimed(1L))
    store.submitManage(
      req(action = ManageAction.Delete, targets = List(ManageTarget(canvasD, 1L))), 1000L)
    store.takeManageWork(forest, 10, 2000L)
    store.settleManage(forest, ana, CommandId("mg-1"), canvasD, 1L, ManageSettleOutcome.Applied, 3000L)
    assertEquals(store.lookup(ana, canvasD), None) // hidden tombstone
    // A LATER ingest batch touching the same canvas root must NOT un-hide the tombstone.
    assertEquals(store.accept(forest, List(
      IngestEvent(EventId("e-tomb"), NodeId("canvas:" + UD), t + 50, EventKind.Heartbeat,
        EventData.fields(FieldsData(state = Some(RunState.Running)))),
      )).isRight, true)
    assertEquals(store.lookup(ana, canvasD), None) // still hidden: no disclosure
    assertEquals(store.myClaims(ana, forest, None, 10), List()) // no deleted disclosures
    // The tombstone stays terminal for management too.
    val resurrect = store.submitManage(
      req(commandId = "mg-2", targets = List(ManageTarget(canvasD, 1L))), 4000L)
    assertEquals(resurrect.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
    // hidden conversation: Unavailable (no hidden leak), never the recorded state.
  }

  // ---- M4-C3 receipt parity: scoped hidden-row disclosure (owner archive + applied delete) ----

  test("the archived owner keeps their accepted command visible until release or a grant revoke, then opaque") {
    // Phase A — RELEASE: the M4-D2/S1 owner-archive exception keeps the owner's accepted
    // command (incl. the applied job) visible while ownership holds; an explicit owner
    // release ends it (NEVER after owner release).
    val store = manageStore()
    val rev = claimedTarget(store) // ana owns target at rev 8
    store.submitManage(req(targets = List(ManageTarget(target, rev))), 1000L)
    // While the row is LIVE the receipt replays the recorded outcome + job state.
    val live = store.manageReceipt(ana, forest, CommandId("mg-1"))
    assertEquals(live.map(_.results.map(_.outcome)),
      Some(List[ManageOutcome](ManageOutcome.Accepted(rev))))
    assertEquals(live.map(_.results.map(_.jobState)), Some(List(Option(ManageJobState.Queued))))
    store.takeManageWork(forest, 10, 2000L)
    store.settleManage(forest, ana, CommandId("mg-1"), target, 1L, ManageSettleOutcome.Applied, 3000L)
    // The row is now ARCHIVED-HIDDEN (owner/rev preserved) — hidden, but the RECEIPT is the
    // scoped exception.
    assertEquals(store.lookup(ana, target), None)
    val archived = store.manageReceipt(ana, forest, CommandId("mg-1"))
    assertEquals(archived.map(_.results.map(_.outcome)),
      Some(List[ManageOutcome](ManageOutcome.Accepted(rev))))
    assertEquals(archived.map(_.results.map(_.jobState)), Some(List(Option(ManageJobState.Applied))))
    // An identical-input submit replays the SAME scoped disclosure (replayed = true).
    val replay = store.submitManage(req(targets = List(ManageTarget(target, rev))), 7000L)
    assertEquals(replay.replayed, true)
    assertEquals(replay.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
    assertEquals(replay.results.map(_.jobState), List(Option(ManageJobState.Applied)))
    // The owner's EXPLICIT pinned Release still works (scoped exception) — and afterwards
    // the receipt discloses NOTHING (the owner check fails once ownership is gone).
    assertEquals(store.submit(
      Command(forest, ana, CommandId("rel-rcpt"), target, Intent.Release(rev))).reply,
      Reply.Released(rev + 1))
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-1")), None)
    // Phase B — GRANT REVOKE: Read+Manage is ALWAYS required — the owner-archive exception
    // never rides a lost Manage grant.
    val store2 = manageStore()
    val rev2 = claimedTarget(store2)
    store2.submitManage(req(targets = List(ManageTarget(target, rev2))), 1000L)
    store2.takeManageWork(forest, 10, 2000L)
    store2.settleManage(forest, ana, CommandId("mg-1"), target, 1L, ManageSettleOutcome.Applied, 3000L)
    assert(store2.manageReceipt(ana, forest, CommandId("mg-1")).isDefined)
    assert(store2.revokeGrant(ana, oak, StoreGrant.Manage))
    assertEquals(store2.manageReceipt(ana, forest, CommandId("mg-1")), None)
  }

  test("a deleted tombstone discloses the applied delete ONLY through the exact original receipt") {
    val store = manageStore()
    val rev = claimedTarget(store) // ana owns target at rev 8
    val first = store.submitManage(
      req(action = ManageAction.Delete, targets = List(ManageTarget(target, rev))), 1000L)
    assertEquals(first.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
    store.takeManageWork(forest, 10, 2000L)
    store.settleManage(forest, ana, CommandId("mg-1"), target, 1L, ManageSettleOutcome.Applied, 3000L)
    // The terminal tombstone: owner + revision preserved at the storage layer — hidden
    // through the read surface.
    assertEquals(store.lookup(ana, target), None)
    // The durable journal/audit/head baseline BEFORE any lookup (lookups must NOT increase
    // them — read-only disclosure; the job table has no public counter, the durable effects
    // are the journal/head/audit trio).
    val journalBefore = store.journal(forest)
    val auditBefore = store.audit(forest)
    val headBefore = store.head(forest)
    // M4-C3 INTEGRATION: the requester learns their OWN applied delete ONLY via the exact
    // original accepted Delete receipt — matching command+target+revision, the terminal
    // Applied job and the same preserved owner revision on the trusted tombstone.
    val receipt = store.manageReceipt(ana, forest, CommandId("mg-1"))
    assertEquals(receipt.map(_.results.map(_.outcome)),
      Some(List[ManageOutcome](ManageOutcome.Accepted(rev))))
    assertEquals(receipt.map(_.results.map(_.jobState)), Some(List(Option(ManageJobState.Applied))))
    // An identical-input submit replays the SAME scoped disclosure.
    val replay = store.submitManage(
      req(action = ManageAction.Delete, targets = List(ManageTarget(target, rev))), 7000L)
    assertEquals(replay.replayed, true)
    assertEquals(replay.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
    assertEquals(replay.results.map(_.jobState), List(Option(ManageJobState.Applied)))
    // NO journal/audit/head increase from the lookups or the replay.
    assertEquals(store.journal(forest), journalBefore)
    assertEquals(store.audit(forest), auditBefore)
    assertEquals(store.head(forest), headBefore)
    // The tombstone itself is NEVER disclosed: no MyClaims, no lookup, no history — and
    // FRESH submissions for the hidden deleted target answer Unavailable for EITHER action.
    assertEquals(store.myClaims(ana, forest, None, 100), List())
    assertEquals(store.lookup(ana, target), None)
    assertEquals(store.history(ana, target, 10), None)
    assertEquals(store.submitManage(
      req(action = ManageAction.Delete, commandId = "mg-del-fresh",
        targets = List(ManageTarget(target, rev))), 8000L
    ).results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
    assertEquals(store.submitManage(
      req(action = ManageAction.Archive, commandId = "mg-arch-fresh",
        targets = List(ManageTarget(target, rev))), 9000L
    ).results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
    // A FOREIGN requester (Read+Manage on the workspace, not the receipt's owner) is None —
    // the receipt key is requester-only and their own fresh command stays Unavailable.
    assertEquals(store.manageReceipt(ben, forest, CommandId("mg-1")), None)
    assertEquals(store.submitManage(
      req(actor = ben, action = ManageAction.Delete, commandId = "mg-del-ben",
        targets = List(ManageTarget(target, rev))), 10000L
    ).results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
  }

  test("receipt lookup redacts inaccessible targets per target and a revoked requester discloses nothing") {
    val store = manageStore()
    val rev = claimedTarget(store) // ana owns target at rev 8
    // A mixed batch: the accepted target + the seeded HIDDEN secret conversation (recorded
    // Unavailable at submit — a generic hidden row NEVER gets the disclosure exception).
    store.submitManage(
      req(targets = List(ManageTarget(target, rev), ManageTarget(SyntheticForest.secretConv, 0L))),
      1000L)
    val receipt = store.manageReceipt(ana, forest, CommandId("mg-1"))
    // The inaccessible target is REDACTED (Unavailable + no jobState); the accepted one
    // carries its recorded outcome + current job state.
    assertEquals(receipt.map(_.results.map(_.outcome)),
      Some(List[ManageOutcome](ManageOutcome.Accepted(rev), ManageOutcome.Unavailable)))
    assertEquals(receipt.map(_.results.map(_.jobState)),
      Some(List(Option(ManageJobState.Queued), Option.empty[ManageJobState])))
    // A REVOKED requester: the Read+Manage requirement always wins — after the Manage
    // revoke the WHOLE receipt discloses nothing (not even the accepted target).
    assert(store.revokeGrant(ana, oak, StoreGrant.Manage))
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-1")), None)
    // An UNKNOWN command id is None (no receipt, no disclosure).
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-unknown")), None)
  }
