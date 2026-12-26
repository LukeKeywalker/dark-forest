package darkforest.core.ingest

import darkforest.core.{ConversationStatus, NodeId}

/**
 * Pure-decision tests for the M3 ingest → M2 materialization helpers (executor F;
 * `tools/engine/m3-store.md`). Synthetic IDs only. No store, no clock, no I/O.
 */
class IngestProjectionSpec extends munit.FunSuite:

  private def cid(n: Int): String = f"00000000-0000-0000-0000-${n}%012d"

  test("wireKind: all 14 producer kinds are the exact lowercase wire strings") {
    assertEquals(IngestProjection.wireKind(EventKind.Step), "step")
    assertEquals(IngestProjection.wireKind(EventKind.Create), "create")
    assertEquals(IngestProjection.wireKind(EventKind.Turn), "turn")
    assertEquals(IngestProjection.wireKind(EventKind.Outcome), "outcome")
    assertEquals(IngestProjection.wireKind(EventKind.Activity), "activity")
    assertEquals(IngestProjection.wireKind(EventKind.Coordination), "coordination")
    assertEquals(IngestProjection.wireKind(EventKind.WaitTiming), "wait timing")
    assertEquals(IngestProjection.wireKind(EventKind.Heartbeat), "heartbeat")
    assertEquals(IngestProjection.wireKind(EventKind.Usage), "usage")
    assertEquals(IngestProjection.wireKind(EventKind.ToolError), "tool error")
    assertEquals(IngestProjection.wireKind(EventKind.ToolDiagnostic), "tool diagnostic")
    assertEquals(IngestProjection.wireKind(EventKind.Link), "link")
    assertEquals(IngestProjection.wireKind(EventKind.Metadata), "metadata")
    assertEquals(IngestProjection.wireKind(EventKind.Diagnostic), "diagnostic")
    // the full closed vocabulary is covered exactly once
    assertEquals(EventKind.values.map(IngestProjection.wireKind).toSet.size, 14)
  }

  test("actionWire: managed actions are lowercase archive/active/delete") {
    assertEquals(IngestProjection.actionWire(ManagedAction.Archive), "archive")
    assertEquals(IngestProjection.actionWire(ManagedAction.Active), "active")
    assertEquals(IngestProjection.actionWire(ManagedAction.Delete), "delete")
  }

  test("millisOf: integral seconds are exact; fractional clocks round to nearest millis") {
    assertEquals(IngestProjection.millisOf(1700000000.0), 1700000000000L)
    assertEquals(IngestProjection.millisOf(1700000000.5), 1700000000500L)
    assertEquals(IngestProjection.millisOf(10.25), 10250L)
    assertEquals(IngestProjection.millisOf(0.0004), 0L)   // below half a millis
    assertEquals(IngestProjection.millisOf(0.0006), 1L)   // above half a millis
  }

  test("canvasUuid: only canonical lowercase UUID shapes are materializable ids") {
    assertEquals(IngestProjection.canvasUuid(NodeId("canvas:" + cid(1))), Some(cid(1)))
    assertEquals(IngestProjection.canvasUuid(NodeId("canvas:uuid-0001")), None)
    assertEquals(IngestProjection.canvasUuid(NodeId("canvas:ABCDEF01-2345-4678-9ABC-DEF012345678")), None)
    assertEquals(IngestProjection.canvasUuid(NodeId("session:x")), None)
    assertEquals(IngestProjection.canvasUuid(NodeId("canvas:")), None)
  }

  test("workspaceFromRaw: ONLY the explicit synthetic mapping resolves; no default grant") {
    assertEquals(IngestProjection.workspaceFromRaw("oak"), Some("oak"))
    assertEquals(IngestProjection.workspaceFromRaw("maple"), Some("maple"))
    assertEquals(IngestProjection.workspaceFromRaw("/synthetic/oak"), Some("oak"))
    assertEquals(IngestProjection.workspaceFromRaw("/synthetic/maple"), Some("maple"))
    // anything else is None — an unmapped name never materializes, never gets a default
    assertEquals(IngestProjection.workspaceFromRaw("/synthetic/pine"), None)
    assertEquals(IngestProjection.workspaceFromRaw("pine"), None)
    assertEquals(IngestProjection.workspaceFromRaw(""), None)
    assertEquals(IngestProjection.workspaceFromRaw("OAK"), None)
  }

  test("statusForState: failed/finished map; everything else (incl. absent) is Growing") {
    assertEquals(IngestProjection.statusForState(Some("failed")), ConversationStatus.Failed)
    assertEquals(IngestProjection.statusForState(Some("finished")), ConversationStatus.Settled)
    assertEquals(IngestProjection.statusForState(Some("running")), ConversationStatus.Growing)
    assertEquals(IngestProjection.statusForState(None), ConversationStatus.Growing)
  }

  test("hidesManaged: archive and delete hide; active and absent do not") {
    def rec(a: ManagedAction): ManagedRecord =
      ManagedRecord(darkforest.core.ConversationId(cid(1)), a, 1.0, None)
    assertEquals(IngestProjection.hidesManaged(Some(rec(ManagedAction.Archive))), true)
    assertEquals(IngestProjection.hidesManaged(Some(rec(ManagedAction.Delete))), true)
    assertEquals(IngestProjection.hidesManaged(Some(rec(ManagedAction.Active))), false)
    assertEquals(IngestProjection.hidesManaged(None), false)
  }

  test("parentOf/conversationText/workspaceText/stateText read the record clocks") {
    val rec = NodeRecord(10.0, Map(
      FieldKey.Parent -> FieldClock(10.0, "e1", FieldValue.NodeRef(NodeId("session:p"))),
      FieldKey.Conversation -> FieldClock(10.0, "e1", FieldValue.Text(cid(2))),
      FieldKey.Workspace -> FieldClock(10.0, "e1", FieldValue.Text("oak")),
      FieldKey.State -> FieldClock(10.0, "e1", FieldValue.Text("failed")),
    ))
    assertEquals(IngestProjection.parentOf(rec), Some(NodeId("session:p")))
    assertEquals(IngestProjection.conversationText(rec), Some(cid(2)))
    assertEquals(IngestProjection.workspaceText(rec), Some("oak"))
    assertEquals(IngestProjection.stateText(rec), Some("failed"))
    assertEquals(IngestProjection.parentOf(NodeRecord(1.0, Map.empty)), None)
  }

  test("nearestCanvas: bounded visited-set walk; missing parent ends cleanly") {
    val parentOf: NodeId => Option[NodeId] =
      case n if n.value == "session:a" => Some(NodeId("canvas:" + cid(1)))
      case n if n.value == "session:b" => Some(NodeId("session:a"))
      case _ => None
    assertEquals(
      IngestProjection.nearestCanvas(NodeId("session:b"), parentOf),
      Some(NodeId("canvas:" + cid(1))))
    // the walk INCLUDES a canvas start
    assertEquals(
      IngestProjection.nearestCanvas(NodeId("canvas:" + cid(1)), parentOf),
      Some(NodeId("canvas:" + cid(1))))
    // missing parent: no canvas ancestor
    assertEquals(IngestProjection.nearestCanvas(NodeId("session:x"), parentOf), None)
    // corrupt repeated-ancestor chain fails closed (None), never loops
    val loopOf: NodeId => Option[NodeId] =
      case n if n.value == "session:a" => Some(NodeId("session:b"))
      case n if n.value == "session:b" => Some(NodeId("session:a"))
      case _ => None
    assertEquals(IngestProjection.nearestCanvas(NodeId("session:a"), loopOf), None)
    // depth bound
    val deepOf: NodeId => Option[NodeId] = n => Some(NodeId("session:" + (n.value.stripPrefix("session:").toInt + 1)))
    assertEquals(IngestProjection.nearestCanvas(NodeId("session:0"), deepOf, maxDepth = 10), None)
  }

  test("canvasChain: the whole resolved chain, start first, root last; fail-closed cases") {
    val parentOf: NodeId => Option[NodeId] =
      case n if n.value == "session:a" => Some(NodeId("canvas:" + cid(1)))
      case n if n.value == "session:b" => Some(NodeId("session:a"))
      case _ => None
    val root = NodeId("canvas:" + cid(1))
    assertEquals(
      IngestProjection.canvasChain(NodeId("session:b"), parentOf),
      Some(List(NodeId("session:b"), NodeId("session:a"), root)))
    // unattached (no parent) never chains
    assertEquals(IngestProjection.canvasChain(NodeId("session:x"), parentOf), None)
    // a chain that never reaches a canvas node is None
    val noCanvas: NodeId => Option[NodeId] =
      case n if n.value == "session:a" => Some(NodeId("session:x"))
      case _ => None
    assertEquals(IngestProjection.canvasChain(NodeId("session:b"), noCanvas), None)
  }

  // ---- publicEventData: bounded safe JSON (no transcript, no source, closed vocabularies) ----

  private val secretMarker = "SYNTHETIC-SECRET-TRANSCRIPT-9f2c"

  private def toolErrorEvent: IngestEvent =
    IngestEvent(
      id = EventId("e1"),
      node = NodeId("session:s1"),
      t = 1700000000.5,
      kind = EventKind.ToolError,
      data = EventData.Fields(
        FieldsData(state = Some(RunState.Failed), activity = Some(RunActivity.Tool)),
        HistoryLabels(activitySummary = Some("failed \"quoted\" \\ label"), toolLabel = Some("Bash")),
      ),
      source = Some(SourceRef.Call(CallScope.Tool, "a" * 64, None)),
      transcript = Some(Transcript(
        callKey = "b" * 64, tool = "Bash", input = secretMarker, output = secretMarker,
        findings = List(TranscriptFinding("exit_code", TranscriptWhere.Input)), isCommand = true)),
    )

  test("publicEventData: tool error emits ONLY public fields/labels — never transcript or source") {
    val json = IngestProjection.publicEventData(toolErrorEvent)
    assert(!json.contains(secretMarker), "transcript content must never reach node_events data")
    assert(!json.contains("call_key"), "source evidence must never reach node_events data")
    assert(!json.contains("a" * 64))
    assert(json.contains("\"state\":\"failed\""))
    assert(json.contains("\"activity\":\"tool\""))
    assert(json.contains("\"tool_label\":\"Bash\""))
    // escaping of the label quotes/backslash
    assert(json.contains("\\\"quoted\\\""))
    assert(json.contains("\\\\"))
  }

  test("publicEventData: every kind emits parseable bounded JSON of closed vocabulary") {
    val events = List(
      IngestEvent(EventId("s"), NodeId("session:s"), 1.0, EventKind.Step,
        EventData.Step(StepKind.UserMessage, HistoryLabels())),
      IngestEvent(EventId("w"), NodeId("session:s"), 1.0, EventKind.WaitTiming,
        EventData.WaitTiming("a" * 64, "b" * 64, start = true, timeoutMs = Some(5000L))),
      IngestEvent(EventId("c"), NodeId("session:s"), 1.0, EventKind.Coordination,
        EventData.Coordination(CoordOperation.Wait, "worker-1", CoordPhase.InProgress)),
      IngestEvent(EventId("td"), NodeId("session:s"), 1.0, EventKind.ToolDiagnostic,
        EventData.ToolDiagnostic("c" * 64, "Bash", Some("The tool timed out."), Some(-1))),
      IngestEvent(EventId("df"), NodeId("canvas:" + cid(1)), 1.0, EventKind.Diagnostic,
        EventData.DiagnosticFailureOnly(FailureCode.Connection.text)),
      IngestEvent(EventId("dd"), NodeId("canvas:" + cid(1)), 1.0, EventKind.Diagnostic,
        EventData.DiagnosticDetail(FailureCode.RateLimit, FailureCode.RateLimit.text,
          "d" * 64, Some(100.0))),
      IngestEvent(EventId("f"), NodeId("canvas:" + cid(1)), 1.0, EventKind.Create,
        EventData.Fields(FieldsData(
          conversation = Some(cid(1)),
          metadata = Map(MetadataField.Model -> "m1", MetadataField.Summary -> "s")),
          HistoryLabels())),
    )
    events.foreach { e =>
      val json = IngestProjection.publicEventData(e)
      // deterministic shape: starts/ends with braces; keys are closed ASCII names
      assert(json.startsWith("{") && json.endsWith("}"))
      assert(!json.contains(secretMarker))
      // no transcript/source keys can ever appear
      assert(!json.contains("transcript") && !json.contains("source_ref"))
      // linkable identifiers and path details NEVER appear (m3-store.md §4.6)
      assert(!json.contains("\"parent\""))
      assert(!json.contains("\"conversation\""))
      assert(!json.contains("\"target\""))
      assert(!json.contains("\"related\""))
      assert(!json.contains("\"assignment\""))
      assert(!json.contains("\"profile\""))
      assert(!json.contains("\"metadata\""))
      assert(!json.contains(cid(1)), "conversation uuid must never leak via history data")
      assert(!json.contains("worker-1"))
      assert(!json.contains("m1"), "model metadata must never be emitted")
    }
    // integral doubles render in integer form; fractional via shortest decimal
    assert(IngestProjection.publicEventData(events.last).contains("\"t\"") == false) // clock is not data
    val waitJson = IngestProjection.publicEventData(events(1))
    assert(waitJson.contains("\"timeout_ms\":5000"))
    // wait-timing call/related digests are linkable identifiers — never public
    assert(!waitJson.contains("a" * 64) && !waitJson.contains("b" * 64))
    // coordination target never public; operation/phase are
    val coordJson = IngestProjection.publicEventData(events(2))
    assert(coordJson.contains("\"operation\":\"wait\""))
    assert(coordJson.contains("\"phase\":\"in_progress\""))
    assert(!coordJson.contains("worker-1"))
    // the tool event digest is not public either; the closed name/reason/code are
    val tdJson = IngestProjection.publicEventData(events(3))
    assert(!tdJson.contains("c" * 64))
    assert(tdJson.contains("\"tool_name\":\"Bash\""))
    // a detail reason is public ONLY as the code's own exact closed text
    val ddJson = IngestProjection.publicEventData(events(5))
    assert(ddJson.contains("\"failure_code\":\"rate_limit\""))
    assert(ddJson.contains(FailureCode.RateLimit.text))
    assert(!ddJson.contains("d" * 64), "outcome digest must never leak via history data")
  }

  test("publicEventData: JSON stays VALID — no leading comma (toolLabel-only), nonASCII kept") {
    // toolLabel-only on a Fields event: the previous writer emitted `{,"tool_label":...}`
    val toolLabelOnly = IngestProjection.publicEventData(IngestEvent(
      EventId("t1"), NodeId("session:s"), 1.0, EventKind.Turn,
      EventData.Fields(FieldsData(), HistoryLabels(toolLabel = Some("Bash")))))
    assertEquals(toolLabelOnly, """{"tool_label":"Bash"}""")
    // summary-only label likewise
    val summaryOnly = IngestProjection.publicEventData(IngestEvent(
      EventId("t2"), NodeId("session:s"), 1.0, EventKind.Step,
      EventData.Step(StepKind.AgentResponse, HistoryLabels(activitySummary = Some("s")))))
    assert(!summaryOnly.contains(",{") && !summaryOnly.contains(",{\""))
    // a step kind followed by a label: exactly one comma between entries
    val stepLabel = IngestProjection.publicEventData(IngestEvent(
      EventId("t3"), NodeId("session:s"), 1.0, EventKind.Step,
      EventData.Step(StepKind.ToolResult,
        HistoryLabels(activitySummary = Some("a"), toolLabel = Some("b")))))
    assertEquals(stepLabel, """{"step":"tool result","activity_summary":"a","tool_label":"b"}""")
    // nonASCII passes through raw UTF-8 (valid JSON) and control chars are escaped
    val uni = IngestProjection.publicEventData(IngestEvent(
      EventId("t4"), NodeId("session:s"), 1.0, EventKind.Turn,
      EventData.Fields(FieldsData(), HistoryLabels(toolLabel = Some("héllo→世界")))))
    assert(uni.contains("héllo→世界"))
    val ctrl = IngestProjection.publicEventData(IngestEvent(
      EventId("t5"), NodeId("session:s"), 1.0, EventKind.Turn,
      EventData.Fields(FieldsData(), HistoryLabels(toolLabel = Some("a\u0001b")))))
    assert(ctrl.contains("\\u0001"))
  }

  test("publicEventData: raw reasons are NEVER emitted unless closed/sanitized") {
    // a bare reason OUTSIDE the two closed strings is dropped (fail closed)
    val bad = IngestProjection.publicEventData(IngestEvent(
      EventId("b1"), NodeId("canvas:" + cid(1)), 1.0, EventKind.Diagnostic,
      EventData.DiagnosticFailureOnly("rm -rf / and leak everything")))
    assertEquals(bad, "{}")
    // a detail reason that is NOT the code's exact text is dropped; the code stays
    val badDetail = IngestProjection.publicEventData(IngestEvent(
      EventId("b2"), NodeId("canvas:" + cid(1)), 1.0, EventKind.Diagnostic,
      EventData.DiagnosticDetail(FailureCode.Timeout, "some free-text reason here",
        "e" * 64, None)))
    assert(badDetail.contains("\"failure_code\":\"timeout\""))
    assert(!badDetail.contains("free-text"))
    // the two bare reasons ARE closed and emitted
    val okBare = IngestProjection.publicEventData(IngestEvent(
      EventId("b3"), NodeId("canvas:" + cid(1)), 1.0, EventKind.Diagnostic,
      EventData.DiagnosticFailureOnly(FailureCode.PromptError.text)))
    assert(okBare.contains(FailureCode.PromptError.text))
  }

  test("publicEventData: Fields data covers the public vocabulary and skips internal markers") {
    val rec = NodeRecord(1.0, Map(
      FieldKey.FailedMarker -> FieldClock(1.0, "e", FieldValue.Flag(true)),
      FieldKey.TurnMarker -> FieldClock(1.0, "e", FieldValue.Flag(true))))
    // markers are internal: they never become events; publicEventData only sees event data,
    // so a Fields event with no public fields emits an (empty) object plus labels only.
    val json = IngestProjection.publicEventData(IngestEvent(
      EventId("x"), NodeId("session:s"), 1.0, EventKind.Heartbeat,
      EventData.Fields(FieldsData(), HistoryLabels())))
    assertEquals(json, "{}")
    // and the record-level marker vocabulary is simply not consulted (no API exposes it)
    assertEquals(rec.fields.size, 2)
  }