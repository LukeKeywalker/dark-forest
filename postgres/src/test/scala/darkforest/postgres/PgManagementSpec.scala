package darkforest.postgres

import darkforest.core.*
import darkforest.core.ingest.*

/**
 * M4 management store integration tests for the production PostgreSQL interpreter
 * (spec `tools/engine/m4-management.md` §2/§3 + `tools/engine/m4-pg.md`). Mirrors the memory
 * matrix in `MemoryManageSpec` and adds the guarantees the real database must carry:
 * durable receipts + exact-input replay, dispatch-time guard rechecks with cancellation,
 * the CAS settle protocol (including UNCERTAIN recovery), tombstone preservation through new
 * ingest, affected-tree projection refresh, the M4-D2 scoped archive exceptions (owner
 * MyClaims / Release / manage on trusted Archive records), the global command-key mutual
 * exclusion against the claim/plant/explanation families, and the V9 schema/Seed reset
 * coverage.
 *
 * Requires the isolated lifecycle to be running (PgTestEnv); synthetic only.
 * Static-only slot: authored, NOT yet executed.
 */
class PgManagementSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  private val oak = SyntheticSeed.oak
  private val target = SyntheticSeed.targetConv
  private val secret = SyntheticForest.secretConv
  private val T0 = 1700000000.0

  // ---- fixtures ---------------------------------------------------------------------------

  private def props: java.util.Properties =
    val p = new java.util.Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    p

  private def freshStore(): PgStore =
    val store = new PgStore(cfg.url, cfg.user, cfg.password,
      manageConfig = ManageConfig.Synthetic)
    store.ensureSchema()
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  private def disabledStore(): PgStore =
    val store = new PgStore(cfg.url, cfg.user, cfg.password)
    store.ensureSchema()
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  private def exec(sql: String): Unit =
    val conn = java.sql.DriverManager.getConnection(cfg.url, props)
    try
      val st = conn.createStatement()
      try st.executeUpdate(sql)
      finally st.close()
    finally conn.close()

  private def count(sql: String): Long =
    val conn = java.sql.DriverManager.getConnection(cfg.url, props)
    try
      val st = conn.createStatement()
      val rs = st.executeQuery(sql)
      val n = if rs.next() then rs.getLong(1) else -1L
      rs.close(); st.close()
      n
    finally conn.close()

  private def claim(
      store: PgStore,
      actor: ActorId,
      conv: ConversationId,
      rev: Long,
      commandId: String,
  ): Reply =
    store.submit(Command(forest, actor, CommandId(commandId), conv, Intent.Claim(rev))).reply

  private def release(
      store: PgStore,
      actor: ActorId,
      conv: ConversationId,
      rev: Long,
      commandId: String,
  ): Reply =
    store.submit(Command(forest, actor, CommandId(commandId), conv, Intent.Release(rev))).reply

  /** ana claims the free M1 target at revision 7 -> owner ana, revision 8. */
  private def claimedTarget(store: PgStore): Long =
    assertEquals(claim(store, ana, target, SyntheticSeed.targetRev, "claim-t"),
      Reply.Claimed(SyntheticSeed.targetRev + 1))
    SyntheticSeed.targetRev + 1

  /** Ingest a materialized legacy canvas conversation in oak (unowned, visible; claimable
   *  through the legacy-materialized eligibility fact). */
  private def materializeCanvas(store: PgStore, uuid: String, t: Double): ConversationId =
    val node = NodeId("canvas:" + uuid)
    assert(store.accept(forest, List(
      IngestEvent(EventId(s"e-create-$uuid"), node, t, EventKind.Create,
        EventData.fields(FieldsData(
          conversation = Some(uuid),
          metadata = Map(MetadataField.Workspace -> "oak"))), None, None))).isRight)
    Creation.canonicalId(uuid)

  /** The durable conversations row facts (archived, hidden, owner, rev) — read INDEPENDENT of
   *  the read surface (a hidden row is unreadable, but the storage facts are assertable). */
  private def rowFlags(convId: ConversationId): (Boolean, Boolean, Option[String], Long) =
    val conn = java.sql.DriverManager.getConnection(cfg.url, props)
    try
      val st = conn.prepareStatement(
        "SELECT archived, hidden, owner_id, claim_rev FROM conversations WHERE conversation_id = ?")
      try
        st.setString(1, convId.value)
        val rs = st.executeQuery()
        if !rs.next() then (false, false, None, -1L)
        else
          val r = (rs.getBoolean(1), rs.getBoolean(2), Option(rs.getString(3)), rs.getLong(4))
          rs.close()
          r
      finally st.close()
    finally conn.close()

  private def manageReq(
      actor: ActorId,
      commandId: String,
      action: ManageAction,
      targets: (ConversationId, Long)*,
  ): ManageRequest =
    ManageRequest(forest, actor, CommandId(commandId), action,
      targets.toList.map { case (c, r) => ManageTarget(c, r) })

  private def takeOne(store: PgStore, now: Long = 5000L): List[ManageJob] =
    store.takeManageWork(forest, 10, now)

  private def settleApplied(store: PgStore, job: ManageJob, now: Long = 6000L): ManageSettleReply =
    store.settleManage(job.forestId, job.actor, job.commandId, job.conversationId,
      job.attempt, ManageSettleOutcome.Applied, now)

  private def cid(n: Int): String = f"00000000-0000-0000-0000-${n}%012d"
  private def canvas(n: Int): NodeId = NodeId("canvas:" + cid(n))
  private def createEv(id: String, node: NodeId, t: Double, uuid: String): IngestEvent =
    IngestEvent(EventId(id), node, t, EventKind.Create,
      EventData.fields(FieldsData(
        conversation = Some(uuid),
        metadata = Map(MetadataField.Workspace -> "oak"))), None, None)

  // ---- schema / baseline -------------------------------------------------------------------

  test("V9 is registered; Seed resets the management tables (test baseline)") {
    freshStore()
    assertEquals(count("SELECT count(*) FROM managed_state"), 0L)
    assertEquals(count("SELECT count(*) FROM manage_jobs"), 0L)
    assertEquals(count("SELECT count(*) FROM manage_receipts"), 0L)
    assertEquals(count("SELECT count(*) FROM manage_receipt_results"), 0L)
    assertEquals(count("SELECT count(*) FROM explanation_jobs"), 0L)
    assertEquals(count("SELECT count(*) FROM explanation_report_items"), 0L)
    assertEquals(count("SELECT count(*) FROM explanation_refusals"), 0L)
    // the closed grant vocabulary now INCLUDES Manage
    assertEquals(count(
      "SELECT count(*) FROM membership_grants WHERE permission = 'Manage' AND actor_id = 'ana'"), 1L)
  }

  // ---- feature switch ----------------------------------------------------------------------

  test("disabled config refuses every batch with Unavailable and reserves nothing") {
    val store = disabledStore()
    val req = manageReq(ana, "mg-disabled", ManageAction.Archive, target -> SyntheticSeed.targetRev)
    val reply = store.submitManage(req, 1000L)
    assertEquals(reply.replayed, false)
    assertEquals(reply.results.map(_.outcome), List(ManageOutcome.Unavailable: ManageOutcome))
    // NOTHING reserved: no receipt, no job, no audit — the command ID stays free
    assertEquals(count("SELECT count(*) FROM manage_receipts"), 0L)
    assertEquals(count("SELECT count(*) FROM manage_jobs"), 0L)
    assertEquals(count("SELECT count(*) FROM audit WHERE command_id = 'mg-disabled'"), 0L)
    // the SAME command ID works under an enabled config (no key-space claim was made):
    // ana claims the target first, so the identical (pin 7) batch is now a stale-pin Conflict
    // — the command was PROCESSED, proving the disabled store never touched the key space.
    val enabled = freshStore()
    assertEquals(claim(enabled, ana, target, SyntheticSeed.targetRev, "pre-claim"),
      Reply.Claimed(8L))
    val processed = enabled.submitManage(req, 1000L)
    assertEquals(processed.results.map(_.outcome), List(ManageOutcome.Conflict(8L)))
  }

  // ---- per-target decision ------------------------------------------------------------------

  test("batch decides per target in request order; one refusal never sinks the batch") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    // ben claims a materialized canvas first (a foreign owner for ana's batch)
    val foreignCanvas = materializeCanvas(store, cid(81), T0)
    assertEquals(claim(store, ben, foreignCanvas, 0L, "seed-foreign"), Reply.Claimed(1L))
    val req = manageReq(ana, "mg-batch", ManageAction.Archive,
      target -> 8L,                            // Accepted (owner ana, fresh pin, top-level)
      foreignCanvas -> 0L,                     // NotOwner(ben's fresh rev 1)
      secret -> 0L,                            // Unavailable (hidden)
      ConversationId("conv-maple-1") -> 0L,    // Unavailable (no membership)
      ConversationId("conv-nope") -> 0L)       // Unavailable (missing)
    // NO journal/head change from the batch ITSELF: the projection changes only at settle
    // (the M1 claim/ingest entries above predate the batch — snapshot them first).
    val journalBefore = store.journal(forest)
    val headBefore = store.head(forest)
    val reply = store.submitManage(req, 1000L)
    assertEquals(reply.results.length, 5)
    assertEquals(reply.results(0).outcome, ManageOutcome.Accepted(8L))
    assertEquals(reply.results(0).jobState, Some(ManageJobState.Queued))
    assertEquals(reply.results(1).outcome, ManageOutcome.NotOwner(1L))
    assertEquals(reply.results(1).jobState, None)
    assertEquals(reply.results(2).outcome, ManageOutcome.Unavailable)
    assertEquals(reply.results(3).outcome, ManageOutcome.Unavailable)
    assertEquals(reply.results(4).outcome, ManageOutcome.Unavailable)
    // exactly ONE queued job (the accepted target only)
    assertEquals(count("SELECT count(*) FROM manage_jobs"), 1L)
    // the batch added NOTHING to the journal and advanced NOTHING (settle-only projection)
    assertEquals(store.journal(forest), journalBefore)
    assertEquals(store.head(forest), headBefore)
  }

  test("exact-input replay is idempotent; reordered or changed input is CommandIdReuse") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    val foreignCanvas = materializeCanvas(store, cid(81), T0)
    assertEquals(claim(store, ben, foreignCanvas, 0L, "seed-foreign-2"), Reply.Claimed(1L))
    val req = manageReq(ana, "mg-replay", ManageAction.Archive,
      target -> 8L, foreignCanvas -> 0L)
    val first = store.submitManage(req, 1000L)
    assertEquals(first.replayed, false)
    assertEquals(first.results.map(_.outcome),
      List(ManageOutcome.Accepted(8L), ManageOutcome.NotOwner(1L)))
    val again = store.submitManage(req, 2000L)
    assertEquals(again.replayed, true)
    assertEquals(again.results.map(_.outcome), first.results.map(_.outcome))
    // nothing new is durable
    assertEquals(count("SELECT count(*) FROM manage_jobs"), 1L)
    assertEquals(count("SELECT count(*) FROM manage_receipts"), 1L)
    // a DIFFERENT input under the same ID (changed revision) is a reuse violation
    intercept[CommandIdReuse](
      store.submitManage(manageReq(ana, "mg-replay", ManageAction.Archive,
        target -> 9L, foreignCanvas -> 0L), 3000L))
    // a REORDERED batch under the same ID is also a reuse violation (order is part of input)
    intercept[CommandIdReuse](
      store.submitManage(manageReq(ana, "mg-replay", ManageAction.Archive,
        foreignCanvas -> 0L, target -> 8L), 3000L))
    // a different ACTION under the same ID is a reuse violation
    intercept[CommandIdReuse](
      store.submitManage(manageReq(ana, "mg-replay", ManageAction.Delete,
        target -> 8L, foreignCanvas -> 0L), 3000L))
  }

  test("stale pin conflicts with the fresh revision; foreign owner never leaks") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    // stale pin: ana owns the target at rev 8; pinning 7 conflicts with the FRESH revision
    val stale = store.submitManage(
      manageReq(ana, "mg-stale", ManageAction.Archive, target -> 7L), 1000L)
    assertEquals(stale.results.map(_.outcome), List(ManageOutcome.Conflict(8L)))
    // a foreign owner: ben owns a materialized canvas; ana's batch never leaks the owner
    val foreignCanvas = materializeCanvas(store, cid(81), T0)
    assertEquals(claim(store, ben, foreignCanvas, 0L, "seed-foreign-3"), Reply.Claimed(1L))
    val foreign = store.submitManage(
      manageReq(ana, "mg-foreign", ManageAction.Archive, foreignCanvas -> 0L), 2000L)
    assertEquals(foreign.results.map(_.outcome), List(ManageOutcome.NotOwner(1L)))
    // the owner (ben) with the fresh pin is Accepted
    val owner = store.submitManage(
      manageReq(ben, "mg-owner", ManageAction.Archive, foreignCanvas -> 1L), 3000L)
    assertEquals(owner.results.map(_.outcome), List(ManageOutcome.Accepted(1L)))
  }

  test("batch shape violations throw before anything is reserved") {
    val store = freshStore()
    intercept[ManageRequestError](
      store.submitManage(manageReq(ana, "mg-empty", ManageAction.Archive), 1000L))
    intercept[ManageRequestError](
      store.submitManage(manageReq(ana, "mg-neg", ManageAction.Archive,
        target -> -1L), 1000L))
    intercept[ManageRequestError](
      store.submitManage(manageReq(ana, "mg-dup", ManageAction.Archive,
        target -> 7L, target -> 7L), 1000L))
    assertEquals(count("SELECT count(*) FROM manage_receipts"), 0L)
    assertEquals(count("SELECT count(*) FROM manage_jobs"), 0L)
  }

  // ---- dispatch-time guard rechecks ----------------------------------------------------------

  test("revoke queued: guards rechecked at dispatch; cancelled work never reaches the adapter") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    val reply = store.submitManage(
      manageReq(ana, "mg-revoke", ManageAction.Archive, target -> 8L), 1000L)
    assertEquals(reply.results.map(_.outcome), List(ManageOutcome.Accepted(8L)))
    // revoke ana's Manage grant (committed before the dequeue)
    exec("DELETE FROM membership_grants WHERE forest_id = 'main' AND actor_id = 'ana' " +
      "AND workspace_id = 'oak' AND permission = 'Manage'")
    // the dequeue CANCELS the job (guards no longer hold) and returns NOTHING
    assertEquals(takeOne(store), Nil)
    assertEquals(count("SELECT count(*) FROM manage_jobs WHERE state = 'cancelled' " +
      "AND reason = 'accessRevoked'"), 1L)
    assertEquals(count("SELECT count(*) FROM audit WHERE command_id = 'mg-revoke' " +
      "AND outcome_kind = 'cancelled'"), 1L)
    // the receipt re-authorisation discloses NOTHING: every target revoked => None (the
    // recorded outcomes of a revoked target are never leaked, no jobState either)
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-revoke")), None)
    // the job never reached the adapter: no effect; the journal holds ONLY the fixture
    // claim entry — the cancelled manage work wrote nothing to the projection
    assertEquals(store.lookup(ana, target).map(_.archived), Some(false))
    assertEquals(store.journal(forest).map(_.op), List("claim"))
  }

  test("dispatch recheck: a stale pinned revision cancels the queued job") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    store.submitManage(
      manageReq(ana, "mg-stale-dispatch", ManageAction.Archive, target -> 8L), 1000L)
    // the revision moves before the dequeue (release + re-claim; ownership holds, the pin moved)
    assertEquals(release(store, ana, target, 8L, "bump-release"), Reply.Released(9L))
    assertEquals(claim(store, ana, target, 9L, "bump-reclaim"), Reply.Claimed(10L))
    assertEquals(takeOne(store), Nil)
    assertEquals(count("SELECT count(*) FROM manage_jobs WHERE state = 'cancelled'"), 1L)
    // the cancelled job wrote nothing: the journal holds exactly the M1 fixture churn
    assertEquals(store.journal(forest).map(_.op), List("claim", "release", "claim"))
  }

  test("dispatch recheck: a released target cancels the queued job") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    store.submitManage(
      manageReq(ana, "mg-foreign-dispatch", ManageAction.Archive, target -> 8L), 1000L)
    // ana releases the target: the queued job's ownership guard no longer holds
    assertEquals(release(store, ana, target, 8L, "rel-before-dispatch"), Reply.Released(9L))
    assertEquals(takeOne(store), Nil)
    assertEquals(count("SELECT count(*) FROM manage_jobs WHERE state = 'cancelled'"), 1L)
    assertEquals(count("SELECT count(*) FROM audit WHERE command_id = 'mg-foreign-dispatch' " +
      "AND outcome_kind = 'cancelled'"), 1L)
  }

  // ---- settle: archive -----------------------------------------------------------------------

  test("archive settle: row hidden (M4-D2), history hidden, owner/rev preserved, journal+head advance") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    val reply = store.submitManage(
      manageReq(ana, "mg-arch", ManageAction.Archive, target -> 8L), 1000L)
    assertEquals(reply.results.map(_.outcome), List(ManageOutcome.Accepted(8L)))
    val job = takeOne(store).head
    assertEquals(job.state, ManageJobState.Dispatched)
    assertEquals(settleApplied(store, job), ManageSettleReply.Applied(ManageAction.Archive))
    // M4-D2 (M3 managed-archive parity): the explicit archive HIDES the row — every read
    // disclosure stops; the durable storage facts PRESERVE owner + revision exactly.
    assertEquals(store.lookup(ana, target), None)
    val (archived, hidden, owner, rev) = rowFlags(target)
    assertEquals(archived, true)
    assertEquals(hidden, true)
    assertEquals(owner, Some(ana.value))
    assertEquals(rev, 8L)
    // the durable managed state
    assertEquals(count("SELECT count(*) FROM managed_state WHERE conversation_id = 'conv-oak-target' " +
      "AND action = 'archive' AND state = 'archived'"), 1L)
    // history is hidden (M1 + M2 guards)
    assertEquals(store.history(ana, target, 10), None)
    assertEquals(store.readHistory(ana, forest, SyntheticForest.nodeA, None, 10).events, Nil)
    // the window stops disclosing the archived conversation's nodes
    assert(!store.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == SyntheticForest.nodeA))
    // My claims show the ARCHIVED row through the SCOPED owner exception (owner/rev kept)
    assertEquals(store.myClaims(ana, forest, None, 100).map(_.state),
      List(MyClaimState.Archived))
    assertEquals(store.myClaims(ana, forest, None, 100).map(_.claimRev), List(8L))
    // journal + head advanced atomically (the fixture claim entry comes first); rev/owner
    // preserved by the archive effect — the LAST entry is the archive
    assertEquals(store.journal(forest).map(_.op), List("claim", "archive"))
    assertEquals(store.journal(forest).last.revBefore, 8L)
    assertEquals(store.journal(forest).last.revAfter, 8L)
    assertEquals(store.journal(forest).last.ownerAfter, Some(ana))
    assertEquals(store.head(forest), 2L)
    // audit
    assert(store.audit(forest).exists(_.outcomeKind == "applied"))
    // the settle is exactly-once: a duplicate settle with the same token is Stale
    assertEquals(store.settleManage(forest, ana, CommandId("mg-arch"), target, job.attempt,
      ManageSettleOutcome.Applied, 7000L), ManageSettleReply.Stale)
    // a stale attempt token never re-matches
    assertEquals(store.settleManage(forest, ana, CommandId("mg-arch"), target, job.attempt + 1,
      ManageSettleOutcome.Applied, 7000L), ManageSettleReply.Stale)
    // an unknown job is Unknown
    assertEquals(store.settleManage(forest, ana, CommandId("mg-unknown"), target, 1L,
      ManageSettleOutcome.Applied, 7000L), ManageSettleReply.Unknown)
  }

  test("archive Release: the scoped owner exception — stale pin conflicts, fresh pin releases, every Claim stays refused") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    store.submitManage(manageReq(ana, "mg-arch-2", ManageAction.Archive, target -> 8L), 1000L)
    settleApplied(store, takeOne(store).head)
    // the archived-hidden row: a foreign Claim and even the owner's own Claim stay refused
    assertEquals(claim(store, ben, target, 8L, "ben-claim-arch"), Reply.Unavailable)
    assertEquals(claim(store, ana, target, 8L, "ana-claim-arch"), Reply.Unavailable)
    // a stale owner Release conflicts with the fresh (preserved) revision
    assertEquals(release(store, ana, target, 7L, "ana-release-stale"),
      Reply.Conflict(Ownership.Owned(ana), 8L))
    // the owner's EXPLICIT pinned Release is the one allowed action (scoped exception)
    assertEquals(release(store, ana, target, 8L, "ana-release"), Reply.Released(9L))
    // the managed state is untouched by the claim family (still archived)
    assertEquals(count("SELECT count(*) FROM managed_state WHERE state = 'archived'"), 1L)
  }

  test("claim-family receipt replay treats archived like submit: owner Release replays, Claim stays Unavailable") {
    val store = freshStore()
    // ana claims, releases, re-claims (owner ana, rev 10; receipts c1/c2/c3 recorded).
    assertEquals(claim(store, ana, target, 7L, "c1"), Reply.Claimed(8L))
    assertEquals(release(store, ana, target, 8L, "c2"), Reply.Released(9L))
    assertEquals(claim(store, ana, target, 9L, "c3"), Reply.Claimed(10L))
    // An M4 archive hides the row (owner + rev preserved; the trusted Archive record is the
    // store-level Archived manage state — a non-canvas conversation has no ingest uuid key).
    store.submitManage(manageReq(ana, "mg-arch-replay", ManageAction.Archive, target -> 10L), 2000L)
    settleApplied(store, takeOne(store).head)
    assertEquals(rowFlags(target)._2, true) // hidden
    // The RECORDED owner Release replays (the scoped exception mirrors submit: owner + trusted
    // Archive record + Read; the recorded outcome is idempotent history).
    val releaseReplay = store.submit(
      Command(forest, ana, CommandId("c2"), target, Intent.Release(8L)))
    assertEquals(releaseReplay.replayed, true)
    assertEquals(releaseReplay.reply, Reply.Released(9L))
    // A recorded CLAIM never bypasses `hidden` (only an explicit owner Release gets the
    // exception): the Claim receipt replays Unavailable — no revision leak.
    val claimReplay = store.submit(
      Command(forest, ana, CommandId("c3"), target, Intent.Claim(9L)))
    assertEquals(claimReplay.replayed, true)
    assertEquals(claimReplay.reply, Reply.Unavailable)
    // A DIFFERENT input under a recorded key is still reuse.
    intercept[CommandIdReuse](store.submit(
      Command(forest, ana, CommandId("c2"), target, Intent.Release(7L))))
  }

  // ---- settle: delete ------------------------------------------------------------------------

  test("delete settle: terminal tombstone preserves owner/rev and hides every read") {
    val store = freshStore()
    val root = canvas(71)
    val rootId = ConversationId("canvas:" + cid(71))
    assert(store.accept(forest, List(createEv("e-del71", root, T0, cid(71)))).isRight)
    assertEquals(claim(store, ana, rootId, 0L, "ana-claims-del"), Reply.Claimed(1L))
    val reply = store.submitManage(
      manageReq(ana, "mg-del", ManageAction.Delete, rootId -> 1L), 1000L)
    assertEquals(reply.results.map(_.outcome), List(ManageOutcome.Accepted(1L)))
    settleApplied(store, takeOne(store).head)
    // the tombstone: hidden + archived, owner + revision PRESERVED exactly (storage facts)
    assertEquals(store.lookup(ana, rootId), None)
    val (archived, hidden, owner, rev) = rowFlags(rootId)
    assertEquals(archived, true)
    assertEquals(hidden, true)
    assertEquals(owner, Some(ana.value))
    assertEquals(rev, 1L)
    assertEquals(count("SELECT count(*) FROM managed_state WHERE state = 'deleted' " +
      "AND action = 'delete'"), 1L)
    // every read hides it: M1 history, M2 node history, My claims, window
    assertEquals(store.history(ana, rootId, 10), None)
    assertEquals(store.readHistory(ana, forest, root, None, 10).events, Nil)
    assertEquals(store.myClaims(ana, forest, None, 100), Nil)
    assert(!store.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == root))
    // the claim family never discloses the tombstone (hidden => Unauthorized; deleted never
    // gets the archive exception)
    assertEquals(claim(store, ana, rootId, 1L, "ana-claims-tomb"), Reply.Unavailable)
    // journal ops: the fixture ingest + claim entries first, then the delete tombstone
    // (rev/owner preserved by the effect — the LAST entry is the delete)
    assertEquals(store.journal(forest).map(_.op), List("ingest", "claim", "delete"))
    assertEquals(store.journal(forest).last.revBefore, 1L)
    assertEquals(store.journal(forest).last.revAfter, 1L)
    // the ingest managed record is the confirmed LOCAL delete (event_id NULL wins ties)
    assertEquals(count("SELECT count(*) FROM ingest_managed WHERE conversation_id = '" +
      cid(71) + "' AND action = 'delete' AND event_id IS NULL"), 1L)
  }

  test("tombstone survives a new ingest batch (canvas authority override)") {
    val store = freshStore()
    val root = canvas(72)
    val rootId = ConversationId("canvas:" + cid(72))
    assert(store.accept(forest, List(createEv("e-surv72", root, T0, cid(72)))).isRight)
    assertEquals(claim(store, ana, rootId, 0L, "ana-claims-surv"), Reply.Claimed(1L))
    store.submitManage(manageReq(ana, "mg-del-surv", ManageAction.Delete, rootId -> 1L), 1000L)
    settleApplied(store, takeOne(store).head)
    // a NEW ingest batch touches the same conversation (activity under the root)
    val late = IngestEvent(EventId("e-late72"), NodeId("session:s72"), T0 + 1000,
      EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(root))), None, None)
    assert(store.accept(forest, List(late)).isRight)
    // the tombstone is NEVER un-hidden by telemetry: owner/rev still preserved, still hidden
    val (archived, hidden, owner, rev) = rowFlags(rootId)
    assertEquals(archived, true)
    assertEquals(hidden, true)
    assertEquals(owner, Some(ana.value))
    assertEquals(rev, 1L)
    assertEquals(store.history(ana, rootId, 10), None)
    assertEquals(store.myClaims(ana, forest, None, 100), Nil)
    // a repeat Delete on the tombstone is UNAVAILABLE (hidden; deleted never gets the
    // archive exception — a deleted row is never disclosed as a manageable state)
    val again = store.submitManage(
      manageReq(ana, "mg-del-surv2", ManageAction.Delete, rootId -> 1L), 2000L)
    assertEquals(again.results.map(_.outcome), List(ManageOutcome.Unavailable: ManageOutcome))
    assertEquals(count("SELECT count(*) FROM manage_jobs"), 1L)
  }

  test("archive of an archived row is a Noop; delete of an archived row is real; archive of a tombstone is unavailable") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    // archive first
    store.submitManage(manageReq(ana, "mg-cyc-arch", ManageAction.Archive, target -> 8L), 1000L)
    settleApplied(store, takeOne(store).head)
    // archive of an ARCHIVED conversation is a Noop (already in the target state; the scoped
    // owner exception neutralises the generic hidden refusal FOR THE OWNER)
    val noop = store.submitManage(
      manageReq(ana, "mg-cyc-noop", ManageAction.Archive, target -> 8L), 2000L)
    assertEquals(noop.results.map(_.outcome), List(ManageOutcome.Noop(8L)))
    // delete of an ARCHIVED conversation is a REAL transition (Accepted, not Noop)
    val del = store.submitManage(
      manageReq(ana, "mg-cyc-del", ManageAction.Delete, target -> 8L), 3000L)
    assertEquals(del.results.map(_.outcome), List(ManageOutcome.Accepted(8L)))
    settleApplied(store, takeOne(store).head)
    assertEquals(rowFlags(target)._2, true) // hidden tombstone
    // Archive of a DELETED conversation is UNAVAILABLE: the tombstone is HIDDEN, so the
    // generic hidden refusal precedes the terminal-state check — a deleted row is never
    // disclosed as a manageable state (M4-D2: deleted never gets the archive exception).
    val arch = store.submitManage(
      manageReq(ana, "mg-cyc-arch2", ManageAction.Archive, target -> 8L), 4000L)
    assertEquals(arch.results.map(_.outcome), List(ManageOutcome.Unavailable: ManageOutcome))
    // and the tombstone never discloses through My claims
    assertEquals(store.myClaims(ana, forest, None, 100), Nil)
  }

  // ---- settle: CAS protocol ------------------------------------------------------------------

  test("uncertain settle blocks transfers; abandoned recovery + guarded re-settle apply exactly once") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    store.submitManage(manageReq(ana, "mg-unc", ManageAction.Archive, target -> 8L), 1000L)
    val job = takeOne(store).head
    // the adapter outcome is UNCERTAIN (the effect may or may not have happened)
    assertEquals(store.settleManage(forest, ana, CommandId("mg-unc"), target, job.attempt,
      ManageSettleOutcome.Uncertain("adapter timeout"), 2000L),
      ManageSettleReply.Applied(ManageAction.Archive))
    assertEquals(count("SELECT count(*) FROM manage_jobs WHERE state = 'uncertain' " +
      "AND settled_at IS NULL"), 1L)
    // transfers are BLOCKED strictly while the job is uncertain (both directions)
    assertEquals(claim(store, ana, target, 8L, "ana-claim-unc"), Reply.Blocked)
    assertEquals(claim(store, ben, target, 8L, "ben-claim-unc"), Reply.Blocked)
    // the job stays BLOCKED for new manage batches too
    val again = store.submitManage(
      manageReq(ana, "mg-unc-again", ManageAction.Archive, target -> 8L), 3000L)
    assertEquals(again.results.map(_.outcome), List(ManageOutcome.Blocked: ManageOutcome))
    // READ-ONLY recovery: manageAbandoned hands back the already-assigned attempt token
    val abandoned = store.manageAbandoned(forest, 9999999L, 10)
    assertEquals(abandoned.map(_.attempt), List(job.attempt))
    assertEquals(abandoned.map(_.state), List(ManageJobState.Uncertain))
    // calling it again changes NOTHING (read-only, safe to repeat)
    assertEquals(store.manageAbandoned(forest, 9999999L, 10).length, 1)
    // the guarded re-settle on the SAME token applies exactly once
    assertEquals(store.settleManage(forest, ana, CommandId("mg-unc"), target, job.attempt,
      ManageSettleOutcome.Applied, 4000L), ManageSettleReply.Applied(ManageAction.Archive))
    // a duplicate settle (same token) is Stale; the effect is NOT duplicated
    assertEquals(store.settleManage(forest, ana, CommandId("mg-unc"), target, job.attempt,
      ManageSettleOutcome.Applied, 5000L), ManageSettleReply.Stale)
    assertEquals(count("SELECT count(*) FROM manage_jobs WHERE state = 'applied'"), 1L)
    assertEquals(count("SELECT count(*) FROM journal WHERE op = 'archive'"), 1L)
    // transfers unblock once the job is terminal: the archived-hidden row stays releasable
    // by its owner through the scoped exception
    assertEquals(release(store, ana, target, 8L, "ana-release-after"), Reply.Released(9L))
  }

  test("rejected settle cancels with the reason; a corrected attempt is a new command") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    store.submitManage(manageReq(ana, "mg-rej", ManageAction.Archive, target -> 8L), 1000L)
    val job = takeOne(store).head
    assertEquals(store.settleManage(forest, ana, CommandId("mg-rej"), target, job.attempt,
      ManageSettleOutcome.Rejected("producer refused"), 2000L),
      ManageSettleReply.Applied(ManageAction.Archive))
    // the job is terminal Cancelled WITH the reason; NO effect, NO journal
    assertEquals(count("SELECT count(*) FROM manage_jobs WHERE state = 'cancelled' " +
      "AND reason = 'producer refused'"), 1L)
    assertEquals(store.lookup(ana, target).map(_.archived), Some(false))
    // the cancelled settle wrote NOTHING: the journal/head hold only the fixture claim
    assertEquals(store.journal(forest).map(_.op), List("claim"))
    assertEquals(store.head(forest), 1L)
    assert(store.audit(forest).exists(_.outcomeKind == "cancelled"))
    // transfers are NOT blocked by a cancelled job
    assertEquals(release(store, ana, target, 8L, "ana-release-rej"), Reply.Released(9L))
    // a corrected attempt is a NEW explicit command (always allowed; no retry channel): ana
    // re-claims (the cancelled job never blocked the transfer), then corrects the pin — the
    // new key is PROCESSED (owner holds, fresh pin), never reuse
    assertEquals(claim(store, ana, target, 9L, "ana-reclaim-rej"), Reply.Claimed(10L))
    val corrected = store.submitManage(
      manageReq(ana, "mg-rej-corrected", ManageAction.Archive, target -> 10L), 3000L)
    assertEquals(corrected.results.map(_.outcome), List(ManageOutcome.Accepted(10L)))
    // the OLD command ID still replays its recorded receipt (never a new job)
    val receipt = store.manageReceipt(ana, forest, CommandId("mg-rej"))
    assertEquals(receipt.map(_.replayed), Some(true))
  }

  // ---- top-level / cascade guards --------------------------------------------------------------

  test("projection cascade across owners is ineligible; a root-less target is ineligible") {
    val store = freshStore()
    // fixture (test-only rows): conv-casc-a (ana-owned) with a projection-child node in
    // conv-casc-b (ben-owned) — archiving conv-casc-a would cascade into ben's conversation.
    exec("INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev) " +
      "VALUES ('conv-casc-a', 'main', 'oak', 'Failed', FALSE, FALSE, 'ana', 3)")
    exec("INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev) " +
      "VALUES ('conv-casc-b', 'main', 'oak', 'Growing', FALSE, FALSE, 'ben', 0)")
    exec("INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity) " +
      "VALUES ('n-casc-a', 'main', 'oak', 'conv-casc-a', 'Root', NULL, 'Failed', FALSE, FALSE, 500, 0)")
    exec("INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity) " +
      "VALUES ('n-casc-b', 'main', 'oak', 'conv-casc-b', 'Run', 'n-casc-a', 'Growing', FALSE, FALSE, 501, 0)")
    // top-level fixture: conv-casc-c has NO Root node at all — its only node is a Run hanging
    // under conv-casc-a's node: the root-less target fails CLOSED (not top-level).
    exec("INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev) " +
      "VALUES ('conv-casc-c', 'main', 'oak', 'Failed', FALSE, FALSE, 'ana', 1)")
    exec("INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity) " +
      "VALUES ('n-casc-c', 'main', 'oak', 'conv-casc-c', 'Run', 'n-casc-a', 'Failed', FALSE, FALSE, 502, 0)")
    val cascade = store.submitManage(
      manageReq(ana, "mg-casc", ManageAction.Archive, ConversationId("conv-casc-a") -> 3L), 1000L)
    assertEquals(cascade.results.map(_.outcome), List(ManageOutcome.Ineligible(3L)))
    val nested = store.submitManage(
      manageReq(ana, "mg-nested", ManageAction.Archive, ConversationId("conv-casc-c") -> 1L), 2000L)
    assertEquals(nested.results.map(_.outcome), List(ManageOutcome.Ineligible(1L)))
    // nothing was queued by the refusals
    assertEquals(count("SELECT count(*) FROM manage_jobs"), 0L)
  }

  test("source-level nested canvas: a visible staged ancestor blocks top-level; a foreign staged descendant breaks the cascade") {
    val store = freshStore()
    // outer canvas owned by ben; INNER canvas (ana) source-nested under it via the STAGED
    // parent edge. The projection maps the inner canvas as an INDEPENDENT root; the staged
    // edge is the legacy eligibility source — the top-level walk sees it, the cascade
    // descent sees it from the outside.
    assert(store.accept(forest, List(
      createEv("e-nest-outer", canvas(73), T0, cid(73)),
      IngestEvent(EventId("e-nest-inner"), canvas(74), T0 + 1, EventKind.Create,
        EventData.fields(FieldsData(
          parent = Some(canvas(73)),
          conversation = Some(cid(74)),
          metadata = Map(MetadataField.Workspace -> "oak"))), None, None),
    )).isRight)
    val outerId = ConversationId("canvas:" + cid(73))
    val innerId = ConversationId("canvas:" + cid(74))
    assertEquals(claim(store, ben, outerId, 0L, "ben-outer"), Reply.Claimed(1L))
    assertEquals(claim(store, ana, innerId, 0L, "ana-inner"), Reply.Claimed(1L))
    // ana manages the INNER canvas: the staged parent edge (canvas 73) resolves to a VISIBLE
    // ancestor conversation => not top-level => Ineligible.
    val inner = store.submitManage(
      manageReq(ana, "mg-inner", ManageAction.Archive, innerId -> 1L), 1000L)
    assertEquals(inner.results.map(_.outcome), List(ManageOutcome.Ineligible(1L)))
    // ben (outer owner) manages the OUTER canvas: top-level passes (no staged ancestor), but
    // the staged DESCENT from the outer root reaches the inner canvas (ana-owned) —
    // a cross-owner cascade => Ineligible.
    val outer = store.submitManage(
      manageReq(ben, "mg-outer", ManageAction.Archive, outerId -> 1L), 2000L)
    assertEquals(outer.results.map(_.outcome), List(ManageOutcome.Ineligible(1L)))
    assertEquals(count("SELECT count(*) FROM manage_jobs"), 0L)
  }

  test("M4-D2 scoped exception: trusted Archive records keep owner exceptions; generic hidden never qualifies") {
    val store = freshStore()
    // (a) an M3 OBSERVER archive (ingest managed record, NO M4 action) hides a canvas
    // conversation the owner claimed while visible: MyClaims keeps the row (Archived) and
    // the explicit owner Release works; every Claim stays refused.
    val obsCanvas = materializeCanvas(store, cid(82), T0)
    assertEquals(claim(store, ana, obsCanvas, 0L, "ana-obs-claim"), Reply.Claimed(1L))
    exec("UPDATE conversations SET hidden = TRUE, archived = TRUE " +
      s"WHERE conversation_id = '${obsCanvas.value}'")
    exec("INSERT INTO ingest_managed (forest_id, conversation_id, action, changed, event_id) " +
      s"VALUES ('main', '${cid(82)}', 'archive', ${T0}, 'e-obs-arch')")
    assertEquals(store.myClaims(ana, forest, None, 100).map(_.state), List(MyClaimState.Archived))
    assertEquals(claim(store, ana, obsCanvas, 1L, "ana-obs-claim2"), Reply.Unavailable)
    assertEquals(claim(store, ben, obsCanvas, 1L, "ben-obs-claim"), Reply.Unavailable)
    assertEquals(release(store, ana, obsCanvas, 1L, "ana-obs-release"), Reply.Released(2L))
    // (b) a GENERIC hidden row never gets the exception: a hidden non-canvas conversation
    // owned by ben stays out of MyClaims and refuses every command (test-only ownership).
    exec("UPDATE conversations SET owner_id = 'ben' WHERE conversation_id = 'conv-oak-secret'")
    assert(!store.myClaims(ben, forest, None, 100).exists(_.conversationId == secret))
    assertEquals(release(store, ben, secret, 0L, "ben-secret-release"), Reply.Unavailable)
  }

  // ---- global key mutual exclusion --------------------------------------------------------------

  test("global key mutual exclusion with M1 submit and plant (both directions)") {
    val store = freshStore()
    // manage receipt FIRST: the M1 claim family refuses the same ID
    store.submitManage(manageReq(ana, "mg-key-1", ManageAction.Archive,
      target -> SyntheticSeed.targetRev), 1000L)
    intercept[CommandIdReuse](store.submit(
      Command(forest, ana, CommandId("mg-key-1"), target, Intent.Claim(7L))))
    // M1 receipt FIRST: submitManage refuses the same ID
    assertEquals(claim(store, ana, target, 7L, "claim-key-2"), Reply.Claimed(8L))
    intercept[CommandIdReuse](store.submitManage(
      manageReq(ana, "claim-key-2", ManageAction.Archive, target -> 8L), 2000L))
    // plant FIRST: submitManage refuses the same ID
    store.plant(Plant(forest, ana, CommandId("plant-key-3"), oak, "scout"), cid(75), 3000L)
    intercept[CommandIdReuse](store.submitManage(
      manageReq(ana, "plant-key-3", ManageAction.Archive, target -> 8L), 4000L))
    // submitManage FIRST: plant refuses the same ID
    store.submitManage(manageReq(ana, "mg-key-5", ManageAction.Archive, target -> 8L), 5000L)
    intercept[CommandIdReuse](
      store.plant(Plant(forest, ana, CommandId("mg-key-5"), oak, "scout"), cid(76), 6000L))
    // the key space is per (forest, actor, commandId): a DIFFERENT forest's same ID is free
    val foreign = store.submitManage(
      ManageRequest(ForestId("other-forest"), ana, CommandId("mg-key-1"), ManageAction.Archive,
        List(ManageTarget(target, 8L))), 7000L)
    assertEquals(foreign.results.map(_.outcome), List(ManageOutcome.Unavailable: ManageOutcome))
  }

  // ---- my claims --------------------------------------------------------------------------------

  test("myClaims: own only, active+archived, bounded keyset, Read required") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    val second = materializeCanvas(store, cid(83), T0)
    assertEquals(claim(store, ana, second, 0L, "mc-claim-2"), Reply.Claimed(1L))
    // rae (Read-only) owns nothing
    assertEquals(store.myClaims(rae, forest, None, 100), Nil)
    val anaClaims = store.myClaims(ana, forest, None, 100)
    assertEquals(anaClaims.map(_.conversationId), List(second, target))
    assertEquals(anaClaims.map(_.owner).distinct, List(ana))
    // archived rows stay visible minimally through the scoped owner exception (Active -> Archived)
    store.submitManage(manageReq(ana, "mc-arch", ManageAction.Archive, target -> 8L), 1000L)
    settleApplied(store, takeOne(store).head)
    assertEquals(store.myClaims(ana, forest, None, 100).map(_.state),
      List(MyClaimState.Active, MyClaimState.Archived))
    // deleted tombstones are NEVER disclosed
    store.submitManage(manageReq(ana, "mc-del", ManageAction.Delete, second -> 1L), 2000L)
    settleApplied(store, takeOne(store).head)
    assertEquals(store.myClaims(ana, forest, None, 100).map(_.conversationId),
      List(target))
    // keyset pagination: the cursor is the last delivered id, strictly AFTER (never offset)
    assertEquals(store.myClaims(ana, forest, None, 1).map(_.conversationId), List(target))
    assertEquals(store.myClaims(ana, forest, Some(target), 10).map(_.conversationId), Nil)
    // limit validation
    intercept[ReadRequestError](store.myClaims(ana, forest, None, 0))
    intercept[ReadRequestError](store.myClaims(ana, forest, None, 101))
  }

  // ---- transfer blocking -------------------------------------------------------------------------

  test("transfer blocking is two-directional; queued work does not block") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    store.submitManage(manageReq(ana, "tb-arch", ManageAction.Archive, target -> 8L), 1000L)
    // QUEUED work does NOT block transfers
    assertEquals(release(store, ana, target, 8L, "tb-release-queued"), Reply.Released(9L))
    // re-claim so the job's ownership guard holds again at dispatch
    assertEquals(claim(store, ana, target, 9L, "tb-reclaim"), Reply.Claimed(10L))
    // the job pinned rev 8 is now stale at dispatch — cancel it and re-pin correctly
    assertEquals(count("SELECT count(*) FROM manage_jobs WHERE state = 'queued'"), 1L)
    assertEquals(takeOne(store), Nil) // cancelled: the pin moved
    store.submitManage(manageReq(ana, "tb-arch2", ManageAction.Archive, target -> 10L), 2000L)
    val job = takeOne(store).head
    // DISPATCHED work blocks BOTH directions strictly
    assertEquals(release(store, ana, target, 10L, "tb-release-dispatched"), Reply.Blocked)
    assertEquals(claim(store, ben, target, 10L, "tb-claim-dispatched"), Reply.Blocked)
    // UNCERTAIN keeps blocking (re-settle uncertain on the same token)
    store.settleManage(forest, ana, CommandId("tb-arch2"), target, job.attempt,
      ManageSettleOutcome.Uncertain("adapter timeout"), 3000L)
    assertEquals(release(store, ana, target, 10L, "tb-release-unc"), Reply.Blocked)
    // terminal Applied unblocks: the archived-hidden row stays releasable by its owner
    store.settleManage(forest, ana, CommandId("tb-arch2"), target, job.attempt,
      ManageSettleOutcome.Applied, 4000L)
    assertEquals(release(store, ana, target, 10L, "tb-release-applied"), Reply.Released(11L))
  }

  // ---- audit / receipt durability ------------------------------------------------------------------

  test("audit rows are atomic per target; the receipt stores the exact ordered input") {
    val store = freshStore()
    assertEquals(claimedTarget(store), 8L)
    val foreignCanvas = materializeCanvas(store, cid(81), T0)
    assertEquals(claim(store, ben, foreignCanvas, 0L, "au-ben"), Reply.Claimed(1L))
    val req = manageReq(ana, "au-batch", ManageAction.Archive,
      target -> 8L, foreignCanvas -> 0L, secret -> 0L)
    store.submitManage(req, 1000L)
    // one audit row per decided target (accepted + notOwner + hidden-unavailable), in order
    val auditKinds = store.audit(forest).filter(_.commandId == CommandId("au-batch"))
      .map(_.outcomeKind)
    assertEquals(auditKinds, List("accepted", "notOwner", "unavailable"))
    // rev_before == rev_after on every management audit row (no rev changes; -1 for
    // Unavailable/Blocked — the durable form of "no revision carried")
    assert(store.audit(forest).filter(_.commandId == CommandId("au-batch"))
      .forall(a => a.revBefore == a.revAfter))
    // the receipt stores the EXACT ordered input (targets + revisions + outcomes)
    assertEquals(count("SELECT count(*) FROM manage_receipt_results WHERE command_id = 'au-batch'"), 3L)
    assertEquals(count("SELECT count(*) FROM manage_receipt_results WHERE command_id = 'au-batch' " +
      "AND conversation_id = 'conv-oak-target' AND position = 0 AND observed_rev = 8 " +
      "AND outcome_kind = 'accepted' AND outcome_rev = 8"), 1L)
    assertEquals(count("SELECT count(*) FROM manage_receipt_results WHERE command_id = 'au-batch' " +
      "AND position = 1 AND observed_rev = 0 AND outcome_kind = 'notOwner' " +
      "AND outcome_rev = 1"), 1L)
    assertEquals(count("SELECT count(*) FROM manage_receipt_results WHERE command_id = 'au-batch' " +
      "AND position = 2 AND outcome_kind = 'unavailable' AND outcome_rev = -1"), 1L)
  }

  test("take/abandoned limit validation and job ordering") {
    val store = freshStore()
    intercept[ReadRequestError](store.takeManageWork(forest, 0, 1000L))
    intercept[ReadRequestError](store.takeManageWork(forest, 129, 1000L))
    intercept[ReadRequestError](store.manageAbandoned(forest, 0L, 0))
    // deterministic ORDER BY (queued_at, conversation_id): two queued jobs dequeue in order
    assertEquals(claimedTarget(store), 8L)
    val second = materializeCanvas(store, cid(84), T0)
    assertEquals(claim(store, ana, second, 0L, "ord-claim-2"), Reply.Claimed(1L))
    store.submitManage(manageReq(ana, "ord-later", ManageAction.Archive, second -> 1L), 2000L)
    store.submitManage(manageReq(ana, "ord-earlier", ManageAction.Archive, target -> 8L), 1000L)
    val taken = takeOne(store)
    assertEquals(taken.map(_.commandId.value), List("ord-earlier", "ord-later"))
    assertEquals(taken.map(_.attempt), List(1L, 1L))
    assertEquals(taken.map(_.state), List(ManageJobState.Dispatched, ManageJobState.Dispatched))
  }

  // ---- M4-C3 receipt parity: scoped hidden-row disclosure (owner archive + applied delete) ----

  test("the archived owner keeps their accepted command visible until release or a grant revoke, then opaque") {
    // Phase A — RELEASE: the M4-D2/S1 owner-archive exception keeps the owner's accepted
    // command (incl. the applied job) visible while ownership holds; an explicit owner
    // release ends it (NEVER after owner release).
    val store = freshStore()
    val rev = claimedTarget(store) // ana owns target at rev 8
    store.submitManage(manageReq(ana, "mg-arch-rcpt", ManageAction.Archive, target -> rev), 1000L)
    // While the row is LIVE the receipt replays the recorded outcome + job state.
    val live = store.manageReceipt(ana, forest, CommandId("mg-arch-rcpt"))
    assertEquals(live.map(_.results.map(_.outcome)),
      Some(List[ManageOutcome](ManageOutcome.Accepted(rev))))
    assertEquals(live.map(_.results.map(_.jobState)), Some(List(Option(ManageJobState.Queued))))
    settleApplied(store, takeOne(store).head) // the row becomes ARCHIVED-HIDDEN (owner/rev preserved)
    assertEquals(store.lookup(ana, target), None) // hidden — but the RECEIPT is the exception
    val archived = store.manageReceipt(ana, forest, CommandId("mg-arch-rcpt"))
    assertEquals(archived.map(_.results.map(_.outcome)),
      Some(List[ManageOutcome](ManageOutcome.Accepted(rev))))
    assertEquals(archived.map(_.results.map(_.jobState)), Some(List(Option(ManageJobState.Applied))))
    // An identical-input submit replays the SAME scoped disclosure (replayed = true).
    val replay = store.submitManage(
      manageReq(ana, "mg-arch-rcpt", ManageAction.Archive, target -> rev), 7000L)
    assertEquals(replay.replayed, true)
    assertEquals(replay.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
    assertEquals(replay.results.map(_.jobState), List(Option(ManageJobState.Applied)))
    // The owner's EXPLICIT pinned Release still works (scoped exception) — and afterwards
    // the receipt discloses NOTHING (the owner check fails once ownership is gone).
    assertEquals(release(store, ana, target, rev, "rel-rcpt"), Reply.Released(rev + 1))
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-arch-rcpt")), None)
    // Phase B — GRANT REVOKE: Read+Manage is ALWAYS required — the owner-archive exception
    // never rides a lost Manage grant.
    val store2 = freshStore()
    val rev2 = claimedTarget(store2)
    store2.submitManage(manageReq(ana, "mg-arch-rcpt2", ManageAction.Archive, target -> rev2), 1000L)
    settleApplied(store2, takeOne(store2).head)
    assert(store2.manageReceipt(ana, forest, CommandId("mg-arch-rcpt2")).isDefined)
    exec("DELETE FROM membership_grants WHERE forest_id = 'main' AND actor_id = 'ana' " +
      "AND workspace_id = 'oak' AND permission = 'Manage'")
    assertEquals(store2.manageReceipt(ana, forest, CommandId("mg-arch-rcpt2")), None)
  }

  test("a deleted tombstone discloses the applied delete ONLY through the exact original receipt") {
    val store = freshStore()
    val rev = claimedTarget(store) // ana owns target at rev 8
    val first = store.submitManage(
      manageReq(ana, "mg-del-rcpt", ManageAction.Delete, target -> rev), 1000L)
    assertEquals(first.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
    settleApplied(store, takeOne(store).head) // the terminal tombstone (owner/rev preserved)
    val (archived, hidden, owner, tombRev) = rowFlags(target)
    assertEquals((archived, hidden, owner, tombRev), (true, true, Some(ana.value), rev))
    // The durable job/audit/head baseline BEFORE any lookup (lookups must NOT increase them).
    val jobsBefore = count("SELECT count(*) FROM manage_jobs")
    val auditBefore = count("SELECT count(*) FROM audit")
    val headBefore = store.head(forest)
    // M4-C3 INTEGRATION: the requester learns their OWN applied delete ONLY via the exact
    // original accepted Delete receipt — matching command+target+revision, the terminal
    // Applied job and the same preserved owner revision on the trusted tombstone.
    val receipt = store.manageReceipt(ana, forest, CommandId("mg-del-rcpt"))
    assertEquals(receipt.map(_.results.map(_.outcome)),
      Some(List[ManageOutcome](ManageOutcome.Accepted(rev))))
    assertEquals(receipt.map(_.results.map(_.jobState)), Some(List(Option(ManageJobState.Applied))))
    // An identical-input submit replays the SAME scoped disclosure.
    val replay = store.submitManage(
      manageReq(ana, "mg-del-rcpt", ManageAction.Delete, target -> rev), 7000L)
    assertEquals(replay.replayed, true)
    assertEquals(replay.results.map(_.outcome), List[ManageOutcome](ManageOutcome.Accepted(rev)))
    assertEquals(replay.results.map(_.jobState), List(Option(ManageJobState.Applied)))
    // NO job/audit/head increase from the lookups or the replay (read-only disclosure).
    assertEquals(count("SELECT count(*) FROM manage_jobs"), jobsBefore)
    assertEquals(count("SELECT count(*) FROM audit"), auditBefore)
    assertEquals(store.head(forest), headBefore)
    // The tombstone itself is NEVER disclosed: no MyClaims, no lookup, no history — and
    // FRESH submissions for the hidden deleted target answer Unavailable for EITHER action.
    assertEquals(store.myClaims(ana, forest, None, 100), Nil)
    assertEquals(store.lookup(ana, target), None)
    assertEquals(store.history(ana, target, 10), None)
    assertEquals(store.submitManage(
      manageReq(ana, "mg-del-fresh", ManageAction.Delete, target -> rev), 8000L
    ).results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
    assertEquals(store.submitManage(
      manageReq(ana, "mg-arch-fresh", ManageAction.Archive, target -> rev), 9000L
    ).results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
    // A FOREIGN requester (Read+Manage on the workspace, not the receipt's owner) is None —
    // the receipt key is requester-only and their own fresh command stays Unavailable.
    assertEquals(store.manageReceipt(ben, forest, CommandId("mg-del-rcpt")), None)
    assertEquals(store.submitManage(
      manageReq(ben, "mg-del-ben", ManageAction.Delete, target -> rev), 10000L
    ).results.map(_.outcome), List[ManageOutcome](ManageOutcome.Unavailable))
  }

  test("receipt lookup redacts inaccessible targets per target and a revoked requester discloses nothing") {
    val store = freshStore()
    val rev = claimedTarget(store) // ana owns target at rev 8
    // A mixed batch: the accepted target + the seeded HIDDEN secret conversation (recorded
    // Unavailable at submit — a generic hidden row NEVER gets the disclosure exception).
    store.submitManage(
      manageReq(ana, "mg-mixed", ManageAction.Archive, target -> rev, secret -> 0L), 1000L)
    val receipt = store.manageReceipt(ana, forest, CommandId("mg-mixed"))
    // The inaccessible target is REDACTED (Unavailable + no jobState); the accepted one
    // carries its recorded outcome + current job state.
    assertEquals(receipt.map(_.results.map(_.outcome)),
      Some(List[ManageOutcome](ManageOutcome.Accepted(rev), ManageOutcome.Unavailable)))
    assertEquals(receipt.map(_.results.map(_.jobState)),
      Some(List(Option(ManageJobState.Queued), Option.empty[ManageJobState])))
    // A REVOKED requester: the Read+Manage requirement always wins — after the Manage
    // revoke the WHOLE receipt discloses nothing (not even the accepted target).
    exec("DELETE FROM membership_grants WHERE forest_id = 'main' AND actor_id = 'ana' " +
      "AND workspace_id = 'oak' AND permission = 'Manage'")
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-mixed")), None)
    // An UNKNOWN command id is None (no receipt, no disclosure).
    assertEquals(store.manageReceipt(ana, forest, CommandId("mg-unknown")), None)
  }

  // ---- M4-C4 myClaims cursor: strict keyset + requester-Read binding discipline ---------------

  test("myClaims keyset pagination delivers non-vacuous sorted successive pages with a cursor between ids") {
    val store = freshStore()
    // ana owns three oak conversations with strictly sortable ids: two materialized
    // canvases (canvas:uuid) ordering BEFORE conv-oak-target ('a' < 'o' at position 1).
    val canvasA = materializeCanvas(store, cid(91), T0)
    val canvasB = materializeCanvas(store, cid(92), T0)
    assertEquals(claim(store, ana, canvasA, 0L, "pg-claim-91"), Reply.Claimed(1L))
    assertEquals(claim(store, ana, canvasB, 0L, "pg-claim-92"), Reply.Claimed(1L))
    val rev = claimedTarget(store) // conv-oak-target at rev 8
    val expected = List(canvasA.value, canvasB.value, target.value) // ascending
    // The full page: ascending and complete (non-vacuous baseline).
    val all = store.myClaims(ana, forest, None, 100).map(_.conversationId.value)
    assertEquals(all, expected)
    // Successive pages of 2: the FIRST page is non-vacuous; the cursor is the LAST
    // delivered id (strictly AFTER) and the second page carries exactly the tail.
    val page1 = store.myClaims(ana, forest, None, 2).map(_.conversationId.value)
    assertEquals(page1, List(canvasA.value, canvasB.value))
    val page2 = store.myClaims(ana, forest, Some(ConversationId(canvasB.value)), 2)
      .map(_.conversationId.value)
    assertEquals(page2, List(target.value))
    // Past the end: empty (strict keyset — never an offset).
    assertEquals(store.myClaims(ana, forest, Some(ConversationId(target.value)), 2), Nil)
    // An ARBITRARY cursor BETWEEN existing ids (ordering before the first canvas) returns
    // the full ascending tail from that point — the cursor POSITION never corrupts the
    // keyset comparison or the grant check.
    val mid = store.myClaims(ana, forest, Some(ConversationId("canvas:" + cid(50))), 100)
      .map(_.conversationId.value)
    assertEquals(mid, expected)
    // A cursor equal to the FIRST id splits exactly the remainder.
    val split = store.myClaims(ana, forest, Some(ConversationId(canvasA.value)), 100)
      .map(_.conversationId.value)
    assertEquals(split, List(canvasB.value, target.value))
    // A cursor ordering AFTER every id: empty.
    assertEquals(store.myClaims(ana, forest, Some(ConversationId("conv-zzz-last")), 100), Nil)
  }

  test("myClaims never rides another actor's Read grant: a revoked requester with a granted actor id as cursor sees nothing") {
    val store = freshStore()
    // ana owns an ACTIVE claim and an ARCHIVED one (the manage archive hides the canvas;
    // the owner-scoped exception would normally keep both visible).
    val canvasA = materializeCanvas(store, cid(93), T0)
    assertEquals(claim(store, ana, canvasA, 0L, "sec-claim-93"), Reply.Claimed(1L))
    val rev = claimedTarget(store)
    store.submitManage(manageReq(ana, "sec-arch", ManageAction.Archive, canvasA -> 1L), 1000L)
    settleApplied(store, takeOne(store).head) // canvasA: archived-hidden (owner ana preserved)
    // Baseline (NON-VACUOUS): while ana holds Read, BOTH claims are visible.
    val baseline = store.myClaims(ana, forest, None, 100)
    assertEquals(baseline.map(_.conversationId.value), List(canvasA.value, target.value))
    assertEquals(baseline.map(_.state), List(MyClaimState.Archived, MyClaimState.Active))
    // THE VULNERABILITY (M4-C4): with a cursor present the positional bindings inverted —
    // the membership EXISTS checked the actor NAMED BY THE CURSOR. ben holds Read on oak;
    // ana's Read is revoked. The cursor "ben" orders BEFORE every claim id, so the
    // vulnerable query (checking ben's grant) WOULD have returned ana's rows — the fixed
    // query checks the REQUESTER's own Read (revoked) and must answer NOTHING.
    exec("DELETE FROM membership_grants WHERE forest_id = 'main' AND actor_id = 'ana' " +
      "AND workspace_id = 'oak' AND permission = 'Read'")
    assertEquals(store.myClaims(ana, forest, None, 100), Nil)
    assertEquals(store.myClaims(ana, forest, Some(ConversationId(ben.value)), 100), Nil)
    // Control (NON-VACUOUS): with Read RESTORED, the SAME cursor returns BOTH claims —
    // proving the cursor itself was valid and the revocation was the deciding factor.
    exec("INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) " +
      "VALUES ('main', 'ana', 'oak', 'Read')")
    val restored = store.myClaims(ana, forest, Some(ConversationId(ben.value)), 100)
    assertEquals(restored.map(_.conversationId.value), List(canvasA.value, target.value))
    assertEquals(restored.map(_.state), List(MyClaimState.Archived, MyClaimState.Active))
  }
