package darkforest.core.ingest

import darkforest.core.NodeId

/**
 * Pure projection tests for the M4 bounded PUBLIC rich-history fold (`RichHistory`;
 * draft contract `tools/engine/m4-history.md`). Synthetic events, frozen clock constants
 * and hand-pinned expected JSON only — no store, no clock reads, no I/O. Characterization
 * semantics mirror `darkforest/web/history.py` (`history_rows`).
 */
class RichHistorySpec extends munit.FunSuite:

  // ---- frozen synthetic fixtures ----
  private val N = NodeId("session:synth-1")
  private val TOOL_DIGEST = "a" * 64

  private def ev(
      id: String,
      t: Double,
      kind: EventKind,
      data: EventData): IngestEvent =
    IngestEvent(EventId(id), N, t, kind, data)

  private def row(seq: String, e: IngestEvent): RichHistory.SourceRow =
    RichHistory.SourceRow(seq, e)

  private def failedOutcome(id: String, t: Double): IngestEvent =
    ev(id, t, EventKind.Outcome,
      EventData.fields(FieldsData(state = Some(RunState.Failed))))

  private def diagnostic(
      id: String,
      t: Double,
      code: FailureCode,
      outcomeId: String,
      resetAt: Option[Double] = None): IngestEvent =
    ev(id, t, EventKind.Diagnostic,
      EventData.DiagnosticDetail(code, code.text, outcomeId, resetAt))

  private def toolDiagnostic(
      id: String,
      t: Double,
      name: String,
      reason: Option[String] = None,
      exit: Option[Int] = None,
      toolEventId: String = TOOL_DIGEST): IngestEvent =
    ev(id, t, EventKind.ToolDiagnostic,
      EventData.ToolDiagnostic(toolEventId, name, reason, exit))

  test("bridge seq shape: opaque positive decimal strings accepted, malformed seqs fail closed") {
    assert(RichHistory.HistoryEventSeq.isValid("1"))
    assert(RichHistory.HistoryEventSeq.isValid("18446744073709551615".take(18)))
    assert(!RichHistory.HistoryEventSeq.isValid("0"))
    assert(!RichHistory.HistoryEventSeq.isValid("01"))
    assert(!RichHistory.HistoryEventSeq.isValid("+1"))
    assert(!RichHistory.HistoryEventSeq.isValid(""))
    assert(!RichHistory.HistoryEventSeq.isValid("1234567890123456789")) // 19 digits
    assert(!RichHistory.HistoryEventSeq.isValid("12a4"))
    val bad = List(row("01", ev("e1", 10.0, EventKind.Step,
      EventData.Step(StepKind.UserMessage, HistoryLabels.empty))))
    intercept[RichHistory.RichHistoryError](RichHistory.project(bad))
    val nonPositiveTime = List(row("1", ev("e1", 0.0, EventKind.Step,
      EventData.Step(StepKind.UserMessage, HistoryLabels.empty))))
    intercept[RichHistory.RichHistoryError](RichHistory.project(nonPositiveTime))
  }

  test("heartbeat, usage, diagnostic, tool diagnostic and wait timing rows never emit") {
    val page = List(
      row("5", ev("e5", 50.0, EventKind.Heartbeat,
        EventData.fields(FieldsData(contact = Some(50.0))))),
      row("4", ev("e4", 40.0, EventKind.Usage,
        EventData.fields(FieldsData(input = Some(1.0))))),
      row("3", diagnostic("e3", 30.0, FailureCode.Budget, "eX")),
      row("2", toolDiagnostic("e2", 20.0, "Bash")),
      row("1", ev("e1", 10.0, EventKind.WaitTiming,
        EventData.WaitTiming("c", "e0", start = true, timeoutMs = Some(5000L)))),
      row("6", ev("e6", 60.0, EventKind.Step,
        EventData.Step(StepKind.AgentResponse, HistoryLabels.empty))))
    val out = RichHistory.project(page)
    assertEquals(out.map(_.kind), List("step"))
    assertEquals(out.map(_.eventSeq), List("6"))
  }

  test("rows come back newest first by source time with an event-id tie-break") {
    val page = List(
      row("3", ev("b", 20.0, EventKind.Step, EventData.Step(StepKind.UserMessage, HistoryLabels.empty))),
      row("1", ev("a", 30.0, EventKind.Step, EventData.Step(StepKind.UserMessage, HistoryLabels.empty))),
      row("2", ev("z", 20.0, EventKind.Step, EventData.Step(StepKind.UserMessage, HistoryLabels.empty))))
    // (t DESC, id DESC): 30/"a" first, then 20/"z", then 20/"b" — page order is irrelevant.
    val out = RichHistory.project(page)
    assertEquals(out.map(_.sourceTime), List(30.0, 20.0, 20.0))
    assertEquals(out.map(_.eventSeq), List("1", "2", "3"))
  }

  test("a failed outcome joins the highest-ranked provider reason") {
    // The generic wrapper reason is reported LATER but must not outrank the specific one.
    val page = List(
      row("2", diagnostic("d2", 25.0, FailureCode.Unknown, "o1")),
      row("1", failedOutcome("o1", 20.0)),
      row("3", diagnostic("d3", 30.0, FailureCode.RateLimit, "o1")))
    val out = RichHistory.project(page)
    assertEquals(out.size, 1)
    val data = out.head.data
    assert(data.contains("\"failure_code\":\"rate_limit\""), data)
    assert(data.contains("\"failure_reason\":\"The provider rate-limited the request.\""), data)
    assert(!data.contains("unknown"), data)
  }

  test("equal-rank reasons keep the newer row; reset_at breaks the tie") {
    // Both unknown: the NEWER row (seen first, t=30) wins on the strict rank rule.
    val newerWins = RichHistory.project(List(
      row("2", diagnostic("d2", 25.0, FailureCode.Unknown, "o1", resetAt = Some(99.0))),
      row("1", failedOutcome("o1", 20.0)),
      row("3", diagnostic("d3", 30.0, FailureCode.Unknown, "o1", resetAt = Some(88.0)))))
    assert(newerWins.head.data.contains("\"reset_at\":88"), newerWins.head.data)
    // Older but with reset_at outranks newer without it (rank tuple second component).
    val resetWins = RichHistory.project(List(
      row("1", failedOutcome("o1", 20.0)),
      row("3", diagnostic("d3", 30.0, FailureCode.Unknown, "o1")),
      row("2", diagnostic("d2", 25.0, FailureCode.Unknown, "o1", resetAt = Some(77.0)))))
    assert(resetWins.head.data.contains("\"reset_at\":77"), resetWins.head.data)
  }

  test("a failed outcome without any diagnostic emits only its own public state") {
    val out = RichHistory.project(List(row("1", failedOutcome("o1", 20.0))))
    assertEquals(out.head.data, "{\"state\":\"failed\"}")
  }

  test("wait timeouts join onto the coordination row keyed by related") {
    val page = List(
      row("2", ev("w1", 20.0, EventKind.WaitTiming,
        EventData.WaitTiming("call-1", "c1", start = false, timeoutMs = Some(60000L)))),
      row("1", ev("c1", 10.0, EventKind.Coordination,
        EventData.Coordination(CoordOperation.Wait, "target-x", CoordPhase.InProgress))),
      // A start without timeout never overwrites the join.
      row("3", ev("w2", 30.0, EventKind.WaitTiming,
        EventData.WaitTiming("call-1", "c1", start = true, timeoutMs = None))))
    val out = RichHistory.project(page)
    assertEquals(out.size, 1)
    assertEquals(out.head.kind, "coordination")
    assertEquals(out.head.data,
      "{\"operation\":\"wait\",\"phase\":\"in_progress\",\"timeout_ms\":60000}")
    // The related/target digest itself is never public.
    assert(!out.head.data.contains("target-x"))
    assert(!out.head.data.contains("call-1"))
  }

  test("tool diagnostics join name, reason and exit-code detail onto the tool error") {
    val page = List(
      row("4", toolDiagnostic("td2", 40.0, "Unknown tool",
        reason = Some("The tool timed out."), exit = Some(124), toolEventId = "te1")),
      row("3", toolDiagnostic("td1", 30.0, "Bash",
        reason = Some("The command returned a nonzero exit code."), exit = Some(1),
        toolEventId = "te1")),
      row("2", ev("te1", 20.0, EventKind.ToolError,
        EventData.fields(FieldsData(activity = Some(RunActivity.Tool))))),
      row("1", ev("other", 10.0, EventKind.Step,
        EventData.Step(StepKind.ToolResult, HistoryLabels.empty))))
    val out = RichHistory.project(page)
    val toolError = out.find(_.kind == "tool error").get
    // Newest first: "Unknown tool" is set aside, "Bash" wins; the concrete timeout reason
    // replaces the generic exit-code reason; the FIRST (newest) exit code is kept.
    assert(toolError.data.contains("\"tool_name\":\"Bash\""), toolError.data)
    assert(toolError.data.contains("\"tool_reason\":\"The tool timed out.\""), toolError.data)
    assert(toolError.data.contains("\"exit_code\":124"), toolError.data)
    // M4-G3: verify the EXACT JSON keys/order against the real public encoding — the base
    // safe object first, then the joined closed keys in the fixed merge order.
    assertEquals(toolError.data,
      "{\"activity\":\"tool\",\"tool_name\":\"Bash\"," +
        "\"tool_reason\":\"The tool timed out.\",\"exit_code\":124}")
    // The tool event digest is never public.
    assert(!toolError.data.contains(TOOL_DIGEST))
  }

  test("the public tool-label fallback fills unnamed tool rows and never overwrites") {
    val activity = ev("a1", 20.0, EventKind.Activity,
      EventData.fields(FieldsData(activity = Some(RunActivity.Tool))))
    val labelled = ev("a2", 30.0, EventKind.Activity,
      EventData.fields(FieldsData(activity = Some(RunActivity.Tool)),
        HistoryLabels(toolLabel = Some("Edit"))))
    val toolError = ev("te1", 10.0, EventKind.ToolError,
      EventData.fields(FieldsData(activity = Some(RunActivity.Tool))))
    val writing = ev("w1", 40.0, EventKind.Activity,
      EventData.fields(FieldsData(activity = Some(RunActivity.Writing))))
    val labels: EventId => Option[String] =
      e => if e.value == "a1" || e.value == "te1" then Some("Bash") else None
    val out = RichHistory.project(
      List(row("1", toolError), row("2", activity), row("3", labelled), row("4", writing)),
      labels)
    val byKindSeq = out.map(h => (h.kind, h.eventSeq, h.data))
    assert(byKindSeq.exists((k, s, d) => k == "activity" && s == "2" && d.contains("\"tool_label\":\"Bash\"")))
    // An existing public label is never overwritten.
    assert(byKindSeq.exists((k, s, d) => k == "activity" && s == "3" &&
      d.contains("\"tool_label\":\"Edit\"") && !d.contains("Bash")))
    // The tool error without any name gets the fallback label.
    assert(byKindSeq.exists((k, s, d) => k == "tool error" && s == "1" && d.contains("\"tool_label\":\"Bash\"")))
    // Non-tool activities are never labelled.
    assert(byKindSeq.forall((k, s, d) => k != "activity" || s != "4" || !d.contains("tool_label")))
  }

  test("output carries no raw producer ids, transcripts, sources or free text") {
    val secretText = "SYNTHETIC-PRIVATE-TOKEN-42"
    val withTranscript = IngestEvent(
      EventId("raw-producer-id-xyz"), N, 50.0, EventKind.ToolError,
      EventData.fields(FieldsData(
        activity = Some(RunActivity.Tool),
        metadata = Map(MetadataField.Summary -> secretText,
          MetadataField.Branch -> "feature/private-path"))),
      source = Some(SourceRef.Call(CallScope.Tool, "b" * 64, None)),
      transcript = Some(Transcript(
        callKey = "b" * 64, tool = "Bash", input = secretText, output = secretText,
        findings = List(TranscriptFinding(secretText, TranscriptWhere.Output)), isCommand = true)))
    val out = RichHistory.project(List(row("7", withTranscript)))
    val data = out.head.data
    assert(!data.contains(secretText))
    assert(!data.contains("raw-producer-id-xyz"))
    assert(!data.contains("feature/private-path"))
    assert(!data.contains(("b" * 64)))
    assert(data.startsWith("{") && data.endsWith("}"))
    // The public bridge seq is the ONLY identifier on the row.
    assertEquals(out.head.eventSeq, "7")
  }

  test("merged JSON stays a bounded object with a closed key set") {
    // Empty base fields object + a join: the splice must not leave a dangling comma.
    val outcome = ev("o1", 20.0, EventKind.Outcome, EventData.fields(FieldsData()))
    val diag = ev("d1", 25.0, EventKind.Diagnostic,
      EventData.DiagnosticDetail(FailureCode.ContextLimit, FailureCode.ContextLimit.text, "o1", None))
    val out = RichHistory.project(List(row("2", diag), row("1", outcome)))
    // NOTE: the outcome carries no state clock, so it is NOT a failed-outcome join target
    // here — the row still emits its own (empty) safe data and the diag never surfaces.
    assertEquals(out.size, 1)
    assertEquals(out.head.kind, "outcome")
    assertEquals(out.head.data, "{}")
    assert(out.forall(h => h.data.startsWith("{") && h.data.endsWith("}")))
    assert(out.forall(h => !h.data.contains(",}")))
    assert(out.forall(h => !h.data.contains("{,")))
    // A genuine failed outcome with a joined reason keeps valid JSON.
    val merged = RichHistory.project(List(
      row("2", diagnostic("d1", 25.0, FailureCode.ContextLimit, "o1")),
      row("1", failedOutcome("o1", 20.0))))
    assertEquals(merged.head.data,
      "{\"state\":\"failed\",\"failure_code\":\"context_limit\"," +
        "\"failure_reason\":\"The request exceeded the model’s context window.\"}")
  }

  test("an oversized input page is refused before any projection work") {
    val page = (1 to (RichHistory.MaxInputRows + 1)).toList.map(i =>
      row(i.toString, ev(s"e$i", i.toDouble, EventKind.Heartbeat,
        EventData.fields(FieldsData(contact = Some(i.toDouble))))))
    intercept[RichHistory.RichHistoryError](RichHistory.project(page))
  }

  test("the failure-code wire mirror covers the closed vocabulary exactly once") {
    // Every code renders a distinct lowercase wire string; the join uses this table.
    val codes = FailureCode.values.map(_.toString)
    assertEquals(codes.distinct.size, FailureCode.values.size)
    val out = RichHistory.project(FailureCode.values.toList.zipWithIndex.map { (code, i) =>
      row((i + 1).toString, diagnostic(s"d$i", 100.0 + i, code, "o1"))
    } ++ List(row("999", failedOutcome("o1", 50.0))))
    val data = out.head.data
    // Only the newest equal-rank diagnostic survives; whatever it is, the wire string
    // must be lowercase snake_case of the closed table.
    assert(data.contains("\"failure_code\":\""), data)
    val wire = data.split("\"failure_code\":\"")(1).takeWhile(_ != '"')
    assert(wire.forall(c => c.isLetterOrDigit || c == '_'))
  }
  // ---- M4-G2: the shared HistoryPage mapping (tools/engine/m4-history.md §6) ----

  test("toHistoryPage re-anchors to bridge order and cursors the LAST DELIVERED row") {
    val conv = darkforest.core.ConversationId(
      "00000000-0000-0000-0000-000000000007")
    val scope = s"main|${N.value}|2"
    // Raw keyset window (limit 2 + 1 lookahead), newest first; the OLDEST raw row is a
    // heartbeat that never emits — the next keyset is strictly older than the cursor, so
    // the silent row is simply absent and paging can never loop or duplicate.
    val window = List(
      RichHistory.BridgeRow(seq = 12L, sourceTime = 30000L, producerEventId = "a"),
      RichHistory.BridgeRow(seq = 11L, sourceTime = 20000L, producerEventId = "b"),
      RichHistory.BridgeRow(seq = 10L, sourceTime = 10000L, producerEventId = "h"),
    )
    val step = (id: String, t: Double) =>
      ev(id, t, EventKind.Step, EventData.Step(StepKind.AgentResponse, HistoryLabels.empty))
    // Projection output keyed strictly by bridge seq — the mapping re-anchors regardless of
    // the projection's internal order (producer (t, id) tie-break).
    val projected = List(
      RichHistory.HistoryEvent("12", 30.0, "step", "{\"step\":\"agent response\"}"),
      RichHistory.HistoryEvent("11", 20.0, "step", "{\"step\":\"agent response\"}"),
    )
    val page = RichHistory.toHistoryPage(conv, 99L, scope, 2, window, projected)
    // Bridge order (source_time DESC, seq DESC), the non-emitting row simply absent.
    assertEquals(page.events.map(_.seq), List(12L, 11L))
    assertEquals(page.events.map(_.sourceTime), List(30000L, 20000L))
    assertEquals(page.events.map(_.data), projected.map(_.data))
    assertEquals(page.events.forall(_.conversationId == conv), true)
    assert(page.hasMore)
    // The cursor is the LAST DELIVERED window row (20000/11): the next page is strictly
    // older — the lookahead (silent heartbeat) is NEVER skipped, the delivered rows are
    // never repeated.
    val cursor = page.nextCursor.getOrElse(fail("expected a next cursor"))
    val (st, seq) = darkforest.core.ReadPolicy.decodeHistoryCursor(cursor, scope)
    assertEquals(st, 20000L)
    assertEquals(seq, 11L)
    assertEquals(page.head, 99L)
    // A window that fits: no cursor, no hasMore.
    val full = RichHistory.toHistoryPage(conv, 99L, scope, 5, window, projected)
    assertEquals(full.hasMore, false)
    assertEquals(full.nextCursor, None)
  }
