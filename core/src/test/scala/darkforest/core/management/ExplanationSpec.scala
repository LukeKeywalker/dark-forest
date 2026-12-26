package darkforest.core.management

import darkforest.core.{ActorId, CommandId, ConversationId, ForestId, Membership, NodeId, ReadRequestError, StoreGrant}
import darkforest.core.ingest.{EventId, EventKind}

/**
 * Pure-vocabulary tests for the M4 Explanation algebra (tools/engine/m4-management.md §7,
 * M4-A2 finalized). Interpreter behavior (atomicity, CAS settles, guard rechecks at dispatch)
 * is tested in memory/ and postgres/; this spec pins the shared pure helpers BOTH interpreters
 * rely on: config bounds (default disabled), request validation on the opaque decimal seq,
 * the request-time guard fold order, the failure-signal kind map, the safe closed diagnostic
 * record, the report bound enforcement and the wire vocabulary.
 */
class ExplanationSpec extends munit.FunSuite:

  private val forest = ForestId("main")
  private val oak = darkforest.core.WorkspaceId("oak")
  private val ana = ActorId("ana")
  private val ben = ActorId("ben")
  private val conv = ConversationId("conv-oak-target")
  private val node = NodeId("node-1")
  private val cfg = ExplanationConfig.Synthetic

  private def req(
      commandId: CommandId = CommandId("cmd-e1"),
      conversationId: ConversationId = conv,
      nodeId: NodeId = node,
      eventSeq: EventId = EventId("42"),
      actor: ActorId = ana,
  ): ExplanationRequest =
    ExplanationRequest(forest, actor, commandId, conversationId, nodeId, eventSeq)

  private val allGood: ExplanationFacts = ExplanationFacts(
    conversationExists = true,
    conversationVisible = true,
    eventExists = true,
    eventInConversation = true,
    eventIsFailure = true,
  )

  private def reader(actor: ActorId = ana): Membership =
    Membership(forest, actor, oak, Set(StoreGrant.Read))

  // ---- configuration ---------------------------------------------------------

  test("the default config is DISABLED and Synthetic is the explicit enabled injection") {
    // Fail-closed default: a bare construction disables the capability.
    assert(!ExplanationConfig().enabled)
    assert(!ExplanationConfig.Disabled.enabled)
    assertEquals(ExplanationConfig(), ExplanationConfig.Disabled)
    // The synthetic injection is explicitly enabled with the documented bounds.
    assert(cfg.enabled)
    assertEquals(cfg.maxSummaryChars, 1024)
    assertEquals(cfg.maxWarnings, 32)
    assertEquals(cfg.maxWarningChars, 512)
    assertEquals(cfg.maxEvidenceItems, 8)
    assertEquals(cfg.maxEvidenceChars, 2048)
    assertEquals(cfg.maxTotalChars, 4096)
    // Hard ceilings are the outer bound every injected config must respect.
    assert(cfg.maxSummaryChars <= ExplanationBounds.MaxSummaryChars)
    assert(cfg.maxWarnings <= ExplanationBounds.MaxWarnings)
    assert(cfg.maxWarningChars <= ExplanationBounds.MaxWarningChars)
    assert(cfg.maxEvidenceItems <= ExplanationBounds.MaxEvidenceItems)
    assert(cfg.maxEvidenceChars <= ExplanationBounds.MaxEvidenceChars)
    assert(cfg.maxTotalChars <= ExplanationBounds.MaxTotalChars)
    ExplanationConfig.validate(cfg)
  }

  test("config validation refuses zero, negative and above-ceiling bounds") {
    intercept[ExplanationConfigError](ExplanationConfig.validate(cfg.copy(maxSummaryChars = 0)))
    intercept[ExplanationConfigError](ExplanationConfig.validate(cfg.copy(maxWarnings = -1)))
    intercept[ExplanationConfigError](
      ExplanationConfig.validate(cfg.copy(maxWarningChars = ExplanationBounds.MaxWarningChars + 1)))
    intercept[ExplanationConfigError](
      ExplanationConfig.validate(cfg.copy(maxEvidenceItems = ExplanationBounds.MaxEvidenceItems + 1)))
    intercept[ExplanationConfigError](
      ExplanationConfig.validate(cfg.copy(maxEvidenceChars = ExplanationBounds.MaxEvidenceChars + 1)))
    intercept[ExplanationConfigError](
      ExplanationConfig.validate(cfg.copy(maxTotalChars = ExplanationBounds.MaxTotalChars + 1)))
    // The maximum legal config validates.
    ExplanationConfig.validate(ExplanationConfig(
      enabled = true,
      maxSummaryChars = ExplanationBounds.MaxSummaryChars,
      maxWarnings = ExplanationBounds.MaxWarnings,
      maxWarningChars = ExplanationBounds.MaxWarningChars,
      maxEvidenceItems = ExplanationBounds.MaxEvidenceItems,
      maxEvidenceChars = ExplanationBounds.MaxEvidenceChars,
      maxTotalChars = ExplanationBounds.MaxTotalChars,
    ))
  }

  // ---- request validation and fingerprints ------------------------------------

  test("the event seq is an opaque decimal node_events.seq string; raw producer ids are refused") {
    ExplanationRequest.validate(req())
    // Canonical decimal shapes validate.
    List("1", "9", "42", "123456789012345678").foreach(s =>
      assert(ExplanationEventSeq.isValid(s), s"expected valid seq: $s"))
    // Non-decimal, oversized and leading-zero shapes are refused (raw producer ids like
    // "evt-1" or "0042" never pass).
    List("", "0", "01", "007", "+1", "1.5", "evt-1", "abc", "1e3", "18446744073709551616",
      "1234567890123456789").foreach(s =>
      assert(!ExplanationEventSeq.isValid(s), s"expected invalid seq: $s"))
    intercept[ExplanationRequestError](ExplanationRequest.validate(req(eventSeq = EventId(""))))
    intercept[ExplanationRequestError](ExplanationRequest.validate(req(eventSeq = EventId("0"))))
    intercept[ExplanationRequestError](ExplanationRequest.validate(req(eventSeq = EventId("01"))))
    intercept[ExplanationRequestError](ExplanationRequest.validate(req(eventSeq = EventId("evt-1"))))
    intercept[ExplanationRequestError](ExplanationRequest.validate(
      req(eventSeq = EventId("1" * (ExplanationEventSeq.MaxLength + 1)))))
    intercept[ExplanationRequestError](ExplanationRequest.validate(req(nodeId = NodeId(""))))
    intercept[ExplanationRequestError](ExplanationRequest.validate(req(conversationId = ConversationId(""))))
    // Exactly the maximum length validates.
    ExplanationRequest.validate(req(eventSeq = EventId("9" * ExplanationEventSeq.MaxLength)))
  }

  test("explanation fingerprint is collision-free, node-disambiguated and family-disjoint") {
    val a = ExplanationRequest.inputFingerprint(
      req(conversationId = ConversationId("w|a"), nodeId = NodeId("n|1"), eventSeq = EventId("42")))
    val b = ExplanationRequest.inputFingerprint(
      req(conversationId = ConversationId("w"), nodeId = NodeId("a|n|1"), eventSeq = EventId("42")))
    assertNotEquals(a, b)
    // The NODE disambiguates the per-node seq: same conv+seq, different node, different fp.
    assertNotEquals(a, ExplanationRequest.inputFingerprint(
      req(conversationId = ConversationId("w|a"), nodeId = NodeId("n|2"), eventSeq = EventId("42"))))
    assertEquals(a, ExplanationRequest.inputFingerprint(
      req(conversationId = ConversationId("w|a"), nodeId = NodeId("n|1"), eventSeq = EventId("42"))))
    assert(a.startsWith("explain|"))
    assert(!a.startsWith("manage|"))
    assert(!a.startsWith("plant|"))
    // Exact-input equality for idempotency.
    val r = req()
    assert(ExplanationRequest.matches(r, conv, node, EventId("42")))
    assert(!ExplanationRequest.matches(r, ConversationId("conv-oak-other"), node, EventId("42")))
    assert(!ExplanationRequest.matches(r, conv, NodeId("node-2"), EventId("42")))
    assert(!ExplanationRequest.matches(r, conv, node, EventId("43")))
  }

  // ---- the guard fold ------------------------------------------------------------

  test("the guard fold admits a configured, readable, visible failure request") {
    assertEquals(ExplanationGuards.decide(cfg, Some(reader()), allGood), None: Option[ExplanationRefusal])
  }

  test("a disabled config refuses before anything else is considered") {
    // Disabled wins even over an unauthorized actor (the capability is off for everyone).
    assertEquals(
      ExplanationGuards.decide(ExplanationConfig.Disabled, None, allGood),
      Some(ExplanationRefusal.Disabled))
    assertEquals(
      ExplanationGuards.decide(ExplanationConfig.Disabled, Some(reader()), allGood),
      Some(ExplanationRefusal.Disabled))
  }

  test("access requires a membership with the Read grant") {
    assertEquals(ExplanationGuards.decide(cfg, None, allGood), Some(ExplanationRefusal.Unauthorized))
    val claimOnly = Membership(forest, ana, oak, Set(StoreGrant.Claim))
    assertEquals(ExplanationGuards.decide(cfg, Some(claimOnly), allGood), Some(ExplanationRefusal.Unauthorized))
    // The fold consumes the REQUESTER's own membership; interpreters scope it per actor
    // (a Read membership row authorizes its own holder, never another actor).
    val benMembership = Membership(forest, ben, oak, Set(StoreGrant.Read))
    assertEquals(ExplanationGuards.decide(cfg, Some(benMembership), allGood), None: Option[ExplanationRefusal])
  }

  test("missing, hidden and deleted conversations are ConversationUnavailable") {
    assertEquals(
      ExplanationGuards.decide(cfg, Some(reader()), allGood.copy(conversationExists = false)),
      Some(ExplanationRefusal.ConversationUnavailable))
    // A hidden conversation (or a deleted tombstone) is never explainable: no hidden leak.
    assertEquals(
      ExplanationGuards.decide(cfg, Some(reader()), allGood.copy(conversationVisible = false)),
      Some(ExplanationRefusal.ConversationUnavailable))
  }

  test("event existence, conversation membership and failure-signal are checked in order") {
    assertEquals(
      ExplanationGuards.decide(cfg, Some(reader()), allGood.copy(eventExists = false)),
      Some(ExplanationRefusal.EventNotFound))
    // Order pin: a missing event is EventNotFound even when it also sits in the wrong place.
    assertEquals(
      ExplanationGuards.decide(cfg, Some(reader()),
        allGood.copy(eventExists = false, eventInConversation = false)),
      Some(ExplanationRefusal.EventNotFound))
    assertEquals(
      ExplanationGuards.decide(cfg, Some(reader()), allGood.copy(eventInConversation = false)),
      Some(ExplanationRefusal.EventMismatch))
    assertEquals(
      ExplanationGuards.decide(cfg, Some(reader()), allGood.copy(eventIsFailure = false)),
      Some(ExplanationRefusal.NotAFailure))
  }

  test("failed outcomes and tool errors are the failure signals; other kinds carry none") {
    assertEquals(ExplanationGuards.diagnosticKind(EventKind.ToolError), Some(DiagnosticKind.ToolError))
    assertEquals(ExplanationGuards.diagnosticKind(EventKind.ToolDiagnostic), Some(DiagnosticKind.ToolDiagnostic))
    assertEquals(ExplanationGuards.diagnosticKind(EventKind.Outcome), Some(DiagnosticKind.FailedOutcome))
    assert(ExplanationGuards.failureSignalKind(EventKind.Outcome))
    assert(ExplanationGuards.failureSignalKind(EventKind.ToolError))
    // Healthy kinds carry no failure signal.
    List(EventKind.Step, EventKind.Create, EventKind.Turn, EventKind.Activity,
      EventKind.Coordination, EventKind.WaitTiming, EventKind.Heartbeat, EventKind.Usage,
      EventKind.Link, EventKind.Metadata, EventKind.Diagnostic).foreach(k =>
      assert(!ExplanationGuards.failureSignalKind(k), s"expected no failure signal: $k"))
  }

  // ---- safe closed diagnostic detail ----------------------------------------------

  test("the diagnostic record is closed, bounded and carries only public Forest signal") {
    val d = ExplanationDiagnostic(
      kind = DiagnosticKind.ToolError,
      activity = Some("run r1"),
      state = Some("failed"),
      step = Some("tool"),
      operation = Some("exec"),
      phase = Some("post"),
    )
    ExplanationDiagnostic.validate(d)
    // Every present field is bounded.
    intercept[ExplanationBoundError](ExplanationDiagnostic.validate(
      d.copy(step = Some("s" * (ExplanationDiagnostic.MaxFieldChars + 1)))))
    // Absent fields are fine.
    ExplanationDiagnostic.validate(
      ExplanationDiagnostic(DiagnosticKind.FailedOutcome, None, None, None, None, None))
    // Wire keys round-trip.
    List(DiagnosticKind.ToolError, DiagnosticKind.ToolDiagnostic, DiagnosticKind.FailedOutcome)
      .foreach(k => assertEquals(DiagnosticKind.fromWireKey(DiagnosticKind.wireKey(k)), k))
    intercept[IllegalArgumentException](DiagnosticKind.fromWireKey("rawPayload"))
  }

  // ---- bounded reports ------------------------------------------------------------

  private def report(
      summary: String = "run r1 failed at step 3",
      warnings: List[String] = List("tool timeout"),
      evidence: List[ExplanationEvidence] = List(ExplanationEvidence(EventId("7"), "excerpt")),
  ): ExplanationReport = ExplanationReport(summary, warnings, evidence)

  test("a report within every bound — including the total cap — validates exactly") {
    // Summary at its bound, warnings at the per-warning char bound, evidence at its char
    // bound, and the TOTAL exactly at maxTotalChars (4096): every cap holds simultaneously.
    val summaryChars = cfg.maxTotalChars - 2 * cfg.maxWarningChars - cfg.maxEvidenceChars
    assert(summaryChars <= cfg.maxSummaryChars)
    ExplanationReport.check(report(
      summary = "s" * summaryChars,
      warnings = List.fill(2)("w" * cfg.maxWarningChars),
      evidence = List(ExplanationEvidence(EventId("7"), "x" * cfg.maxEvidenceChars)),
    ), cfg)
    assertEquals(
      ExplanationReport.totalChars(report(
        summary = "s" * summaryChars,
        warnings = List.fill(2)("w" * cfg.maxWarningChars),
        evidence = List(ExplanationEvidence(EventId("7"), "x" * cfg.maxEvidenceChars)))),
      cfg.maxTotalChars)
  }

  test("over-bounded reports are refused, never truncated and never stored whole") {
    intercept[ExplanationBoundError](ExplanationReport.check(report(summary = "s" * (cfg.maxSummaryChars + 1)), cfg))
    intercept[ExplanationBoundError](
      ExplanationReport.check(report(warnings = List.fill(cfg.maxWarnings + 1)("w")), cfg))
    intercept[ExplanationBoundError](
      ExplanationReport.check(report(warnings = List("w" * (cfg.maxWarningChars + 1))), cfg))
    intercept[ExplanationBoundError](ExplanationReport.check(
      report(evidence = List.fill(cfg.maxEvidenceItems + 1)(
        ExplanationEvidence(EventId("7"), "x"))), cfg))
    intercept[ExplanationBoundError](ExplanationReport.check(
      report(evidence = List(ExplanationEvidence(EventId("7"), "x" * (cfg.maxEvidenceChars + 1)))), cfg))
    // TOTAL text bound: individually legal pieces can still overflow the total cap.
    val totalOverflow = report(
      summary = "s" * 600,
      warnings = List.fill(8)("w" * 500),
      evidence = List(ExplanationEvidence(EventId("7"), "x" * 1500)),
    )
    assert(ExplanationReport.totalChars(totalOverflow) > cfg.maxTotalChars) // but the total overflows
    // Each piece is individually within its own bound; only the TOTAL refuses it.
    assert(totalOverflow.summary.length <= cfg.maxSummaryChars)
    assert(totalOverflow.warnings.forall(_.length <= cfg.maxWarningChars))
    assert(totalOverflow.evidence.forall(_.excerpt.length <= cfg.maxEvidenceChars))
    intercept[ExplanationBoundError](ExplanationReport.check(totalOverflow, cfg))
    assertEquals(ExplanationReport.totalChars(report()), "run r1 failed at step 3".length + "tool timeout".length + "excerpt".length)
    // The stable settle reason for a bound violation is fixed.
    assertEquals(Explanation.BoundsExceededReason, "reportBoundsExceeded")
    assertEquals(Explanation.AccessRevokedReason, "accessRevoked")
  }

  // ---- wire vocabulary -------------------------------------------------------------

  test("state and refusal wire keys round-trip; terminality is exact") {
    List(ExplanationState.Pending, ExplanationState.Dispatched, ExplanationState.Ready,
      ExplanationState.Failed).foreach(s =>
      assertEquals(ExplanationState.fromWireKey(ExplanationState.wireKey(s)), s))
    assert(!ExplanationState.isTerminal(ExplanationState.Pending))
    assert(!ExplanationState.isTerminal(ExplanationState.Dispatched))
    assert(ExplanationState.isTerminal(ExplanationState.Ready))
    assert(ExplanationState.isTerminal(ExplanationState.Failed))
    List(ExplanationRefusal.Disabled, ExplanationRefusal.Unauthorized,
      ExplanationRefusal.ConversationUnavailable, ExplanationRefusal.EventNotFound,
      ExplanationRefusal.EventMismatch, ExplanationRefusal.NotAFailure).foreach(r =>
      assertEquals(ExplanationRefusal.fromWireKey(ExplanationRefusal.wireKey(r)), r))
    intercept[IllegalArgumentException](ExplanationState.fromWireKey("done"))
    intercept[IllegalArgumentException](ExplanationRefusal.fromWireKey("denied"))
  }

  test("take limit validation is bounded to 1..128") {
    assertEquals(ExplanationGuards.validateTakeLimit(1), 1)
    assertEquals(ExplanationGuards.validateTakeLimit(Explanation.MaxTakeBatch), Explanation.MaxTakeBatch)
    intercept[ReadRequestError](ExplanationGuards.validateTakeLimit(0))
    intercept[ReadRequestError](ExplanationGuards.validateTakeLimit(Explanation.MaxTakeBatch + 1))
  }

  test("a settled view and a dispatch job carry only bounded, requester-visible fields") {
    val view = ExplanationView(
      forestId = forest,
      commandId = CommandId("cmd-e1"),
      conversationId = conv,
      nodeId = node,
      eventSeq = EventId("42"),
      requestedBy = ana,
      state = ExplanationState.Ready,
      createdAt = 1000L,
      updatedAt = 2000L,
      attempt = 1L,
      reason = None,
      report = Some(report()),
    )
    assertEquals(view.state, ExplanationState.Ready)
    assertEquals(view.report.map(_.evidence.length), Some(1))
    // A pending job never carries a report.
    assertEquals(view.copy(state = ExplanationState.Pending, report = None).report, None: Option[ExplanationReport])
    // The dispatch job carries the command + requester + safe closed diagnostic.
    val job = ExplanationJob(
      forestId = forest,
      commandId = CommandId("cmd-e1"),
      conversationId = conv,
      nodeId = node,
      eventSeq = EventId("42"),
      requestedBy = ana,
      attempt = 1L,
      createdAt = 1000L,
      dispatchedAt = Some(1001L),
      diagnostic = ExplanationDiagnostic(
        DiagnosticKind.ToolError, None, Some("failed"), None, None, None),
    )
    assertEquals(job.requestedBy, ana)
    assertEquals(job.diagnostic.kind, DiagnosticKind.ToolError)
  }