package darkforest.postgres

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.core.management.*

/**
 * M4 explanation store integration tests for the production PostgreSQL interpreter
 * (spec `tools/engine/m4-management.md` §4/§6 rows 24-31 + `tools/engine/m4-pg.md`). Mirrors
 * the memory matrix in `MemoryExplanationSpec` and adds the real-database guarantees: durable
 * private refusal receipts, dispatch-time guard rechecks with cancellation, the CAS settle
 * protocol, bounded report enforcement against the INJECTED config, and requester-only status
 * with zero disclosure. Event identity is the OPAQUE DECIMAL node_events.seq (never a raw
 * producer id); the failure signals are a failed OUTCOME (refined EVENT-SPECIFICALLY — the
 * chosen event itself must carry state=failed) and TOOL errors / TOOL diagnostics.
 *
 * Requires the isolated lifecycle to be running (PgTestEnv); synthetic only.
 * Static-only slot: authored, NOT yet executed.
 */
class PgExplanationSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  private val target = SyntheticSeed.targetConv
  private val secret = SyntheticForest.secretConv

  private val UE = "0e000000-0000-4000-8000-00000000000e"
  private val T0 = 1700000000.0
  private val digest = "a" * 64
  private val canvasNode = NodeId("canvas:" + UE)
  private val cid = Creation.canonicalId(UE)
  private val s1 = NodeId("session:s1")
  private val s2 = NodeId("session:s2")
  private val s3 = NodeId("session:s3")
  private val s4 = NodeId("session:s4")
  private val s5 = NodeId("session:s5")

  // ---- fixtures ---------------------------------------------------------------------------

  private def props: java.util.Properties =
    val p = new java.util.Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    p

  private def explStore(): PgStore =
    val store = new PgStore(cfg.url, cfg.user, cfg.password,
      manageConfig = ManageConfig.Synthetic,
      explanationConfig = ExplanationConfig.Synthetic)
    store.ensureSchema()
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  /** The fail-closed DEFAULT interpreter: explanation disabled. */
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

  /**
   * The ASSIGNED opaque decimal seq of one bridged event (node_events.seq is a global
   * BIGSERIAL — the test reads it back, never assumes it). Optional state filter for the
   * two outcomes sharing node s5.
   */
  private def eventSeqOf(node: NodeId, kind: String, state: Option[String] = None): String =
    val conn = java.sql.DriverManager.getConnection(cfg.url, props)
    try
      val sql =
        if state.isDefined then
          "SELECT MIN(seq)::text FROM node_events WHERE node_id = ? AND kind = ? " +
            "AND data::jsonb ->> 'state' = ?"
        else
          "SELECT MIN(seq)::text FROM node_events WHERE node_id = ? AND kind = ?"
      val st = conn.prepareStatement(sql)
      try
        st.setString(1, node.value)
        st.setString(2, kind)
        if state.isDefined then st.setString(3, state.get)
        val rs = st.executeQuery()
        val v = if rs.next() then rs.getString(1) else fail(s"no event $kind/$state on $node")
        rs.close()
        v
      finally st.close()
    finally conn.close()

  /**
   * Materialized legacy canvas in oak with five session nodes: s1 a TOOL ERROR, s2 a TOOL
   * DIAGNOSTIC, s3 a FAILED OUTCOME (state=failed), s4 a HEALTHY outcome (state=finished) and
   * s5 BOTH a healthy and a failed outcome (event-specific refinement). Bridge order per node
   * is (source_time, event id): the link activity comes first.
   */
  private def fixtureStore(): PgStore =
    val store = explStore()
    val batch = List(
      IngestEvent(EventId("e-create"), canvasNode, T0 + 1000, EventKind.Create,
        EventData.fields(FieldsData(
          conversation = Some(UE), metadata = Map(MetadataField.Workspace -> "oak")))),
      IngestEvent(EventId("e-link1"), s1, T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvasNode), activity = Some(RunActivity.Tool)))),
      IngestEvent(EventId("e-link2"), s2, T0 + 1002, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvasNode)))),
      IngestEvent(EventId("e-link3"), s3, T0 + 1003, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvasNode)))),
      IngestEvent(EventId("e-link4"), s4, T0 + 1004, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvasNode)))),
      IngestEvent(EventId("e-toolerr"), s1, T0 + 1005, EventKind.ToolError,
        EventData.fields(FieldsData())),
      IngestEvent(EventId("e-tooldiag"), s2, T0 + 1006, EventKind.ToolDiagnostic,
        EventData.ToolDiagnostic(digest, "Bash", None, None)),
      IngestEvent(EventId("e-failed"), s3, T0 + 1007, EventKind.Outcome,
        EventData.fields(FieldsData(state = Some(RunState.Failed)))),
      IngestEvent(EventId("e-healthy"), s4, T0 + 1008, EventKind.Outcome,
        EventData.fields(FieldsData(state = Some(RunState.Finished)))),
      IngestEvent(EventId("e-link5"), s5, T0 + 1009, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvasNode)))),
      IngestEvent(EventId("e-healthy2"), s5, T0 + 1010, EventKind.Outcome,
        EventData.fields(FieldsData(state = Some(RunState.Finished)))),
      IngestEvent(EventId("e-failed2"), s5, T0 + 1011, EventKind.Outcome,
        EventData.fields(FieldsData(state = Some(RunState.Failed)))),
    )
    assertEquals(store.accept(forest, batch).isRight, true)
    store

  private def req(
      actor: ActorId = ana,
      commandId: String = "ex-1",
      conversationId: ConversationId = target,
      nodeId: NodeId = SyntheticForest.nodeA,
      seq: String = "1",
  ): ExplanationRequest =
    ExplanationRequest(forest, actor, CommandId(commandId), conversationId, nodeId, EventId(seq))

  /** Failure-event request on the fixture conversation: s1's tool error. */
  private def failureReq(
      actor: ActorId = ana,
      commandId: String = "ex-1",
      node: NodeId = s1,
      seq: String = "",
  ): ExplanationRequest =
    val s = if seq.isEmpty then eventSeqOf(node, "tool error") else seq
    req(actor, commandId, cid, node, s)

  private def report(summary: String = "The run failed on a tool error.") =
    ExplanationReport(
      summary,
      List("A bounded warning."),
      List(ExplanationEvidence(EventId("2"), "tool error at step two")))

  // ---- feature switch / private receipts ------------------------------------------------------

  test("the default config is disabled, refuses with a private receipt and disabled wins over every other guard") {
    val store = disabledStore() // fail-closed DEFAULT: ExplanationConfig.Disabled
    val out = store.requestExplanation(req(), 1000L)
    assertEquals(out, ExplanationViewOrRefusal.Refused(ExplanationRefusal.Disabled, replayed = false))
    // Disabled wins over EVERY other guard: even an actor with no membership at all is
    // Disabled (not Unauthorized); the refusal is reserved privately.
    val stranger = store.requestExplanation(req(actor = ActorId("zed")), 2000L)
    assertEquals(stranger, ExplanationViewOrRefusal.Refused(ExplanationRefusal.Disabled, replayed = false))
    // Identical input replays the refusal (idempotent); different input is reuse.
    val replay = store.requestExplanation(req(), 3000L)
    assertEquals(replay, ExplanationViewOrRefusal.Refused(ExplanationRefusal.Disabled, replayed = true))
    intercept[CommandIdReuse](store.requestExplanation(req(seq = "2"), 4000L))
    // Nothing scheduled: no job exists, and the refusals are audited privately.
    assertEquals(store.takeExplanationWork(forest, 10, 5000L), List())
    assertEquals(store.audit(forest).map(_.outcomeKind), List("disabled", "disabled"))
  }

  test("a private refusal receipt survives a later grant: the same input never silently becomes a job") {
    val store = fixtureStore()
    // zed has no membership: Unauthorized, reserved privately (no job, no disclosure).
    val refused = store.requestExplanation(req(actor = ActorId("zed")), 1000L)
    assertEquals(refused, ExplanationViewOrRefusal.Refused(ExplanationRefusal.Unauthorized, replayed = false))
    // A grant added AFTER the refusal never turns the refused command into a job.
    exec("INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) " +
      "VALUES ('main', 'zed', 'oak', 'Read')")
    val replay = store.requestExplanation(req(actor = ActorId("zed")), 2000L)
    assertEquals(replay, ExplanationViewOrRefusal.Refused(ExplanationRefusal.Unauthorized, replayed = true))
    assertEquals(store.takeExplanationWork(forest, 10, 3000L), List())
    // A corrected attempt is a NEW explicit command (new command id), always allowed.
    val corrected = store.requestExplanation(failureReq(actor = ActorId("zed"), commandId = "ex-2"), 4000L)
    assert(corrected.isInstanceOf[ExplanationViewOrRefusal.Job])
    // Different input under the refused id is reuse.
    intercept[CommandIdReuse](store.requestExplanation(req(actor = ActorId("zed"), seq = "2"), 5000L))
  }

  // ---- reservation ----------------------------------------------------------------------------

  test("an allowed request reserves exactly one pending job visible only to the requester") {
    val store = fixtureStore()
    val out = store.requestExplanation(failureReq(), 1000L)
    out match
      case ExplanationViewOrRefusal.Job(view) =>
        assertEquals(view.state, ExplanationState.Pending)
        assertEquals(view.attempt, 0L)
        assertEquals(view.requestedBy, ana)
        assertEquals(view.conversationId, cid)
        assertEquals(view.report, None)
      case other => fail(s"expected a job, got $other")
    // Requester-only status: another actor's lookup of the same command id is None (no leak).
    assertEquals(store.explanationStatus(ana, forest, CommandId("ex-1")).map(_.state),
      Some(ExplanationState.Pending))
    assertEquals(store.explanationStatus(ben, forest, CommandId("ex-1")), None)
    assertEquals(store.explanationStatus(rae, forest, CommandId("ex-1")), None)
    // Exactly one job: a duplicate take hands nothing out twice.
    assertEquals(store.takeExplanationWork(forest, 10, 2000L).map(_.attempt), List(1L))
    assertEquals(store.takeExplanationWork(forest, 10, 3000L), List())
  }

  // ---- dispatch + settle ----------------------------------------------------------------------

  test("dispatch carries the safe closed diagnostic and a ready settle commits the report exactly once") {
    val store = fixtureStore()
    store.requestExplanation(failureReq(), 1000L)
    val jobs = store.takeExplanationWork(forest, 10, 2000L)
    assertEquals(jobs.map(_.diagnostic.kind), List(DiagnosticKind.ToolError))
    // The diagnostic is the bounded public signal from the node's winning record — activity
    // "tool" — never raw producer data; step/operation/phase stay closed-None here.
    assertEquals(jobs.head.diagnostic.activity, Some("tool"))
    assertEquals(jobs.head.diagnostic.step, None)
    ExplanationDiagnostic.validate(jobs.head.diagnostic)
    assertEquals(store.settleExplanation(forest, ana, CommandId("ex-1"), 1L,
      ExplanationSettleOutcome.Ready(report()), 3000L),
      ExplanationSettleReply.Settled(ExplanationState.Ready))
    val view = store.explanationStatus(ana, forest, CommandId("ex-1"))
    assertEquals(view.map(_.state), Some(ExplanationState.Ready))
    assertEquals(view.flatMap(_.report).map(_.summary), Some("The run failed on a tool error."))
    // A duplicate settle (terminal state absorbs) is stale: exactly one effect.
    assertEquals(store.settleExplanation(forest, ana, CommandId("ex-1"), 1L,
      ExplanationSettleOutcome.Ready(report()), 4000L), ExplanationSettleReply.Stale)
  }

  test("failure signals: tool error, tool diagnostic and refined failed outcome qualify; a healthy outcome carries none") {
    val store = fixtureStore()
    // s1 tool error, s2 tool diagnostic, s3 failed outcome: allowed.
    assertEquals(store.requestExplanation(failureReq(node = s1, commandId = "ex-a"), 1000L)
      .isInstanceOf[ExplanationViewOrRefusal.Job], true)
    assertEquals(store.requestExplanation(failureReq(node = s2, commandId = "ex-b",
      seq = eventSeqOf(s2, "tool diagnostic")), 1001L)
      .isInstanceOf[ExplanationViewOrRefusal.Job], true)
    assertEquals(store.requestExplanation(failureReq(node = s3, commandId = "ex-c",
      seq = eventSeqOf(s3, "outcome", Some("failed"))), 1002L)
      .isInstanceOf[ExplanationViewOrRefusal.Job], true)
    // s4 healthy outcome (state=finished, no failed marker on the event itself): NotAFailure.
    val healthy = store.requestExplanation(failureReq(node = s4, commandId = "ex-d",
      seq = eventSeqOf(s4, "outcome", Some("finished"))), 1003L)
    assertEquals(healthy,
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.NotAFailure, replayed = false))
    // Seeded synthetic events carry the "observer" kind: no failure signal either.
    val observer = store.requestExplanation(
      req(commandId = "ex-e", nodeId = SyntheticForest.nodeA,
        seq = eventSeqOf(SyntheticForest.nodeA, "observer")), 1004L)
    assertEquals(observer,
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.NotAFailure, replayed = false))
    // Refusals queue nothing.
    assertEquals(store.takeExplanationWork(forest, 10, 2000L).map(_.commandId.value),
      List("ex-a", "ex-b", "ex-c"))
  }

  test("the failure signal follows the ACTUAL chosen event, not the node's aggregate marker") {
    val store = fixtureStore()
    // s5 carries BOTH a healthy outcome and a failed outcome: the node's failed marker is set
    // by the failed one, but the interpreter must refine on the CHOSEN event. The healthy
    // outcome sharing the node is NOT a failure (event-specific refinement).
    assertEquals(store.requestExplanation(failureReq(node = s5, commandId = "ex-mixed-h",
      seq = eventSeqOf(s5, "outcome", Some("finished"))), 1000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.NotAFailure, replayed = false))
    // The failed outcome on the SAME node IS a failure.
    assertEquals(store.requestExplanation(failureReq(node = s5, commandId = "ex-mixed-f",
      seq = eventSeqOf(s5, "outcome", Some("failed"))), 1001L)
      .isInstanceOf[ExplanationViewOrRefusal.Job], true)
  }

  test("the dispatch diagnostic extracts the bounded winning-record field out of its FieldClock") {
    val store = fixtureStore()
    // s3 carries a failed outcome: the node record holds state=failed as a FieldClock wrapper.
    // The diagnostic pulls the FieldValue.Text OUT of the FieldClock (never the clock itself)
    // and bounds it; the kind is the refined FailedOutcome.
    store.requestExplanation(failureReq(node = s3, commandId = "ex-diag",
      seq = eventSeqOf(s3, "outcome", Some("failed"))), 1000L)
    val jobs = store.takeExplanationWork(forest, 10, 2000L)
    assertEquals(jobs.map(_.diagnostic.kind), List(DiagnosticKind.FailedOutcome))
    assertEquals(jobs.head.diagnostic.state, Some("failed"))
    ExplanationDiagnostic.validate(jobs.head.diagnostic)
  }

  // ---- visibility guards -----------------------------------------------------------------------

  test("an archived conversation is not explainable (the archive hides it like any hidden row)") {
    val store = fixtureStore()
    // Claim + archive the fixture canvas conversation through the management path.
    assertEquals(store.submit(Command(forest, ana, CommandId("claim-cid"), cid, Intent.Claim(0L))).reply,
      Reply.Claimed(1L))
    store.submitManage(
      ManageRequest(forest, ana, CommandId("mg-arch"), ManageAction.Archive,
        List(ManageTarget(cid, 1L))), 1000L)
    store.takeManageWork(forest, 10, 2000L)
    store.settleManage(forest, ana, CommandId("mg-arch"), cid, 1L,
      ManageSettleOutcome.Applied, 3000L)
    // The archive HIDES the conversation: an explanation request on its tool-error event is
    // ConversationUnavailable (no hidden leak), and the requester-only status discloses nothing.
    assertEquals(store.requestExplanation(failureReq(commandId = "ex-arch"), 4000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.ConversationUnavailable, replayed = false))
    assertEquals(store.explanationStatus(ana, forest, CommandId("ex-arch")), None)
  }

  test("a hidden node's event is not explainable (node visibility is enforced)") {
    val store = fixtureStore()
    // s1 carries a TOOL ERROR event: hide the node — its event now answers EventNotFound
    // (no evidence leak), not a job.
    exec(s"UPDATE nodes SET hidden = TRUE WHERE node_id = '${s1.value}'")
    assertEquals(store.requestExplanation(failureReq(commandId = "ex-hidden"), 1000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.EventNotFound, replayed = false))
  }

  test("status and replay re-authorize the FULL ancestry chain: a hidden ancestor never re-discloses") {
    val store = fixtureStore()
    store.requestExplanation(failureReq(), 1000L)
    // The recorded view re-serves while the chain is intact.
    assertEquals(store.explanationStatus(ana, forest, CommandId("ex-1")).map(_.state),
      Some(ExplanationState.Pending))
    // Hide the canvas ROOT (an ANCESTOR of s1): the node itself and the event are untouched,
    // but the FULL chain is broken — the status channel discloses NOTHING and a same-input
    // replay is refused (no evidence leak). The node-only request-time fold does NOT catch
    // this case (s1 stays visible); the status/replay re-authorization does.
    exec(s"UPDATE nodes SET hidden = TRUE WHERE node_id = '${canvasNode.value}'")
    assertEquals(store.explanationStatus(ana, forest, CommandId("ex-1")), None)
    assertEquals(store.requestExplanation(failureReq(), 2000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.ConversationUnavailable, replayed = true))
    // An ABSENT node fails closed too: remove the event's node row entirely — the event row
    // alone is never enough. The shared fold answers EventMismatch (the node's conversation
    // binding is no longer establishable) and the status channel discloses nothing.
    exec(s"DELETE FROM nodes WHERE node_id = '${s1.value}'")
    assertEquals(store.explanationStatus(ana, forest, CommandId("ex-1")), None)
    assertEquals(store.requestExplanation(failureReq(), 3000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.EventMismatch, replayed = true))
  }

  test("opaque seq comparison is exact across the full 18-digit ceiling (no Long truncation)") {
    val store = fixtureStore()
    // The largest canonical seq shape (18 digits, below Long.MaxValue): missing -> EventNotFound,
    // parsed and compared exactly (never truncated, never a JS-unsafe rounding).
    assertEquals(store.requestExplanation(req(seq = "9" * 18, commandId = "ex-big"), 1000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.EventNotFound, replayed = false))
    // An existing seq still resolves exactly (the comparison is exact equality, not a cast).
    assertEquals(store.requestExplanation(failureReq(commandId = "ex-ok"), 2000L)
      .isInstanceOf[ExplanationViewOrRefusal.Job], true)
  }

  test("guard refusals: unauthorized, hidden conversation, missing event and wrong conversation") {
    val store = fixtureStore()
    // No membership in the forest: Unauthorized.
    assertEquals(store.requestExplanation(req(actor = ActorId("zed")), 1000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.Unauthorized, replayed = false))
    // Hidden conversation (seeded secret): ConversationUnavailable — no hidden leak, even
    // though the actor holds Read.
    assertEquals(store.requestExplanation(
      req(conversationId = secret, nodeId = SyntheticForest.nodeSecret, seq = "1", commandId = "ex-h"),
      2000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.ConversationUnavailable, replayed = false))
    // Missing event: EventNotFound (BEFORE the mismatch check).
    assertEquals(store.requestExplanation(req(seq = "999", commandId = "ex-m"), 3000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.EventNotFound, replayed = false))
    // Event exists but belongs to ANOTHER conversation: EventMismatch (no cross-conversation
    // evidence leak). n-oak-b's first event lives in conv-oak-other.
    assertEquals(store.requestExplanation(
      req(nodeId = SyntheticForest.nodeB,
        seq = eventSeqOf(SyntheticForest.nodeB, "observer"), commandId = "ex-x"),
      4000L),
      ExplanationViewOrRefusal.Refused(ExplanationRefusal.EventMismatch, replayed = false))
    assertEquals(store.takeExplanationWork(forest, 10, 2000L), List())
  }

  test("request shape validation refuses non-canonical seqs and empty ids before any reservation") {
    val store = fixtureStore()
    // Raw producer ids, leading zeros, an oversized seq and empty node/conversation ids.
    intercept[ExplanationRequestError](store.requestExplanation(
      req(seq = "e-toolerr"), 1000L)) // a raw producer event id is NEVER the key
    intercept[ExplanationRequestError](store.requestExplanation(
      req(seq = "01"), 2000L)) // leading zeros are not canonical
    intercept[ExplanationRequestError](store.requestExplanation(
      req(seq = "1" * 19), 3000L)) // above the 18-digit opaque ceiling
    intercept[ExplanationRequestError](store.requestExplanation(
      req(nodeId = NodeId(""), commandId = "ex-n"), 4000L))
    intercept[ExplanationRequestError](store.requestExplanation(
      req(conversationId = ConversationId(""), commandId = "ex-c"), 5000L))
    // Nothing reserved by the refused shapes.
    assertEquals(store.takeExplanationWork(forest, 10, 6000L), List())
    assertEquals(store.explanationStatus(ana, forest, CommandId("ex-1")), None)
  }

  // ---- dispatch-time recheck + bounds + CAS ----------------------------------------------------

  test("dispatch after a guard revoke cancels the job and never dispatches it") {
    val store = fixtureStore()
    store.requestExplanation(failureReq(), 1000L)
    // Serialized revoke (committed before the dequeue): the guard recheck fails at dispatch.
    exec("DELETE FROM membership_grants WHERE forest_id = 'main' AND actor_id = 'ana' " +
      "AND workspace_id = 'oak' AND permission = 'Read'")
    assertEquals(store.takeExplanationWork(forest, 10, 2000L), List()) // cancelled, NOT returned
    // Requester-only status discloses nothing once Read is lost.
    assertEquals(store.explanationStatus(ana, forest, CommandId("ex-1")), None)
    assertEquals(store.audit(forest).map(_.outcomeKind).last, "failed")
    // The cancelled job is terminal: a stale settle can never resurrect it.
    assertEquals(store.settleExplanation(forest, ana, CommandId("ex-1"), 1L,
      ExplanationSettleOutcome.Ready(report()), 3000L), ExplanationSettleReply.Stale)
  }

  test("over-bounded reports are recorded as bounded failures, never truncated and never stored whole") {
    val store = fixtureStore()
    store.requestExplanation(failureReq(), 1000L)
    store.takeExplanationWork(forest, 10, 2000L)
    // Summary above the injected cap (1024): a bounded Failed, reason reportBoundsExceeded.
    assertEquals(store.settleExplanation(forest, ana, CommandId("ex-1"), 1L,
      ExplanationSettleOutcome.Ready(report("x" * 2000)), 3000L),
      ExplanationSettleReply.Settled(ExplanationState.Failed))
    val view = store.explanationStatus(ana, forest, CommandId("ex-1"))
    assertEquals(view.map(_.state), Some(ExplanationState.Failed))
    assertEquals(view.flatMap(_.reason), Some("reportBoundsExceeded"))
    assertEquals(view.flatMap(_.report), None) // never stored whole
    // A second explicit command after the failure: a NEW command id is always allowed.
    val corrected = store.requestExplanation(failureReq(commandId = "ex-2"), 4000L)
    assert(corrected.isInstanceOf[ExplanationViewOrRefusal.Job])
    store.takeExplanationWork(forest, 10, 5000L)
    // Individually-bounded pieces can still overflow the TOTAL cap (4096): 600 + 8x512.
    val totalOverflow = ExplanationReport(
      "x" * 600,
      List.fill(8)("w" * 512),
      Nil)
    assertEquals(store.settleExplanation(forest, ana, CommandId("ex-2"), 1L,
      ExplanationSettleOutcome.Ready(totalOverflow), 6000L),
      ExplanationSettleReply.Settled(ExplanationState.Failed))
    assertEquals(store.explanationStatus(ana, forest, CommandId("ex-2")).flatMap(_.reason),
      Some("reportBoundsExceeded"))
  }

  test("CAS discipline: wrong attempt, unknown key and terminal absorption; abandoned recovery is read-only") {
    val store = fixtureStore()
    store.requestExplanation(failureReq(), 1000L)
    store.takeExplanationWork(forest, 10, 2000L)
    // Wrong attempt token: stale, no change.
    assertEquals(store.settleExplanation(forest, ana, CommandId("ex-1"), 2L,
      ExplanationSettleOutcome.Ready(report()), 3000L), ExplanationSettleReply.Stale)
    // Unknown command key: unknown.
    assertEquals(store.settleExplanation(forest, ben, CommandId("nope"), 1L,
      ExplanationSettleOutcome.Ready(report()), 4000L), ExplanationSettleReply.Unknown)
    // Read-only recovery: the same already-assigned attempt token, repeatedly.
    assertEquals(store.explanationAbandoned(forest, 2000L, 10).map(_.attempt), List(1L))
    assertEquals(store.explanationAbandoned(forest, 2000L, 10).map(_.attempt), List(1L))
    // A Failed settle is terminal; a duplicate settle is stale.
    assertEquals(store.settleExplanation(forest, ana, CommandId("ex-1"), 1L,
      ExplanationSettleOutcome.Failed("adapter error"), 5000L),
      ExplanationSettleReply.Settled(ExplanationState.Failed))
    assertEquals(store.settleExplanation(forest, ana, CommandId("ex-1"), 1L,
      ExplanationSettleOutcome.Ready(report()), 6000L), ExplanationSettleReply.Stale)
    assertEquals(store.explanationAbandoned(forest, 6000L, 10), List()) // terminal: no recovery
  }

  test("explanation command ids share the global key space in both directions") {
    val store = fixtureStore()
    store.requestExplanation(failureReq(commandId = "ex-1"), 1000L)
    // claim by the SAME actor under the explanation key: reuse (the key is per actor+forest).
    intercept[CommandIdReuse](store.submit(
      Command(forest, ana, CommandId("ex-1"), target, Intent.Claim(7L))))
    // explanation under a claim key: reuse.
    store.submit(Command(forest, ana, CommandId("claim-1"), target, Intent.Claim(7L)))
    intercept[CommandIdReuse](store.requestExplanation(
      failureReq(commandId = "claim-1"), 2000L))
    // explanation under a management key: reuse.
    store.submitManage(
      ManageRequest(forest, ana, CommandId("mg-1"), ManageAction.Archive,
        List(ManageTarget(SyntheticSeed.otherOakConv, 0L))), 3000L)
    intercept[CommandIdReuse](store.requestExplanation(
      failureReq(commandId = "mg-1"), 4000L))
    // Take-limit bounds are caller errors.
    intercept[ReadRequestError](store.takeExplanationWork(forest, 0, 5000L))
    intercept[ReadRequestError](store.takeExplanationWork(forest, 129, 6000L))
  }
