package darkforest.core.ingest

import darkforest.core.NodeId

/**
 * Phase-1 validation rules (contract §3), hand-derived from `darkforest/web/ingestion.py`
 * `validate`, `darkforest/events/source.py` and the bounded vocabularies. Synthetic fixtures
 * only. Runs on BOTH JVM and JS.
 */
class IngestValidateSpec extends munit.FunSuite:
  import Fixtures.*

  private val s1 = sessionNode("s1")
  private val s2 = sessionNode("s2")
  private val c1 = canvasNode(1)

  private def check(e: IngestEvent): Option[InvalidReason] = Validate.event(e)

  private def heartbeat(id: String = "h1", t: Double = 1.0, node: NodeId = s1): IngestEvent =
    ev(id, node, t, EventKind.Heartbeat, EventData.fields(FieldsData()))

  private def fields(data: FieldsData, id: String = "f1", kind: EventKind = EventKind.Create,
      node: NodeId = s1, t: Double = 1.0, source: Option[SourceRef] = None): IngestEvent =
    ev(id, node, t, kind, EventData.fields(data), source)

  test("valid minimal heartbeat passes") {
    assertEquals(check(heartbeat()), None)
  }

  test("id length counts code points (Python len parity)") {
    assertEquals(check(ev("", s1, 1.0, EventKind.Heartbeat, EventData.fields(FieldsData()))),
      Some(InvalidReason.IdLength))
    assertEquals(check(ev("x" * 256, s1, 1.0, EventKind.Heartbeat, EventData.fields(FieldsData()))), None)
    assertEquals(check(ev("x" * 257, s1, 1.0, EventKind.Heartbeat, EventData.fields(FieldsData()))),
      Some(InvalidReason.IdLength))
    // 200 astral characters = 400 UTF-16 units but 200 code points: valid under Python len.
    val astral = List.fill(200)("😀").mkString
    assertEquals(check(ev(astral, s1, 1.0, EventKind.Heartbeat, EventData.fields(FieldsData()))), None)
  }

  test("node shape: prefix + [a-zA-Z0-9._:-]{1,180}") {
    assertEquals(check(heartbeat(node = NodeId("canvas:a.b_c:d-e"))), None)
    assertEquals(check(heartbeat(node = NodeId("agent:x.y_z:a-b"))), None)
    assertEquals(check(heartbeat(node = NodeId("session:x"))), None)
    assertEquals(check(heartbeat(node = NodeId("canvas:"))), Some(InvalidReason.NodeShape))
    assertEquals(check(heartbeat(node = NodeId("foo:x"))), Some(InvalidReason.NodeShape))
    assertEquals(check(heartbeat(node = NodeId("canvas:a b"))), Some(InvalidReason.NodeShape))
    assertEquals(check(heartbeat(node = NodeId("canvas:" + ("x" * 181)))), Some(InvalidReason.NodeShape))
    assertEquals(check(heartbeat(node = NodeId("canvas:" + ("x" * 180)))), None)
  }

  test("time must be finite and > 0") {
    assertEquals(check(heartbeat(t = 0.0)), Some(InvalidReason.TimeRange))
    assertEquals(check(heartbeat(t = -1.0)), Some(InvalidReason.TimeRange))
    assertEquals(check(heartbeat(t = Double.NaN)), Some(InvalidReason.TimeRange))
    assertEquals(check(heartbeat(t = Double.PositiveInfinity)), Some(InvalidReason.TimeRange))
    assertEquals(check(heartbeat(t = 0.5)), None)
  }

  test("kind and data shape must agree (fail-closed typed guard)") {
    val stepData = EventData.Step(StepKind.ToolAction, HistoryLabels.empty)
    assertEquals(check(ev("k1", s1, 1.0, EventKind.Activity, stepData)),
      Some(InvalidReason.DataKindMismatch))
    assertEquals(check(ev("k2", s1, 1.0, EventKind.Step, EventData.fields(FieldsData()))),
      Some(InvalidReason.DataKindMismatch))
    val coord = EventData.Coordination(CoordOperation.Wait, "worker", CoordPhase.InProgress)
    assertEquals(check(ev("k3", s1, 1.0, EventKind.Activity, coord)),
      Some(InvalidReason.DataKindMismatch))
  }

  test("step requires a source_ref and bounded labels") {
    val step = EventData.Step(StepKind.UserMessage, HistoryLabels.empty)
    assertEquals(check(ev("st1", s1, 1.0, EventKind.Step, step)), Some(InvalidReason.StepShape))
    assertEquals(check(ev("st2", s1, 1.0, EventKind.Step, step, source = Some(callSource(digest('a'))))), None)
    val labelled = EventData.Step(StepKind.ToolResult, HistoryLabels(Some("y" * 240), None))
    assertEquals(check(ev("st3", s1, 1.0, EventKind.Step, labelled, source = Some(callSource(digest('a'))))), None)
    val tooLong = EventData.Step(StepKind.ToolResult, HistoryLabels(Some("y" * 241), None))
    assertEquals(check(ev("st4", s1, 1.0, EventKind.Step, tooLong, source = Some(callSource(digest('a'))))),
      Some(InvalidReason.LabelLength))
  }

  test("history labels only on activity/step/turn/tool error kinds") {
    val labels = HistoryLabels(None, Some("Bash"))
    assertEquals(check(ev("l1", s1, 1.0, EventKind.Create, EventData.fields(FieldsData(), labels))),
      Some(InvalidReason.LabelKind))
    assertEquals(check(ev("l2", s1, 1.0, EventKind.Activity, EventData.fields(FieldsData(), labels))), None)
    assertEquals(check(ev("l3", s1, 1.0, EventKind.Turn, EventData.fields(FieldsData(), labels))), None)
  }

  test("wait timing: digests, start/timeout rules") {
    def wt(call: String = digest('a'), related: String = digest('b'), start: Boolean = true,
        timeout: Option[Long] = None): IngestEvent =
      ev("w1", s1, 1.0, EventKind.WaitTiming, EventData.WaitTiming(call, related, start, timeout))
    assertEquals(check(wt()), None)
    assertEquals(check(wt(call = digest('A'))), Some(InvalidReason.WaitTimingShape))
    assertEquals(check(wt(related = "z" * 64)), Some(InvalidReason.WaitTimingShape))
    // timeout_ms only with start=true, bounded 0..2^53-1
    assertEquals(check(wt(start = false, timeout = Some(5L))), Some(InvalidReason.WaitTimingShape))
    assertEquals(check(wt(start = true, timeout = Some(0L))), None)
    assertEquals(check(wt(start = true, timeout = Some(9007199254740991L))), None)
    assertEquals(check(wt(start = true, timeout = Some(9007199254740992L))), Some(InvalidReason.WaitTimingShape))
  }

  test("coordination target charset includes U+2013 and space, bounded 1..1040") {
    def coord(target: String): IngestEvent =
      ev("co1", s1, 1.0, EventKind.Coordination,
        EventData.Coordination(CoordOperation.Wait, target, CoordPhase.InProgress))
    assertEquals(check(coord("worker-1 / main, phase: a–b")), None)
    assertEquals(check(coord("x" * 1040)), None)
    assertEquals(check(coord("")), Some(InvalidReason.CoordinationShape))
    assertEquals(check(coord("x" * 1041)), Some(InvalidReason.CoordinationShape))
    assertEquals(check(coord("café")), Some(InvalidReason.CoordinationShape))
    assertEquals(check(coord("line\nbreak")), Some(InvalidReason.CoordinationShape))
  }

  test("tool diagnostic vocabulary and bounds") {
    def td(name: String, reason: Option[String] = None, exit: Option[Int] = None,
        id: String = digest('a')): IngestEvent =
      ev("td1", s1, 1.0, EventKind.ToolDiagnostic,
        EventData.ToolDiagnostic(id, name, reason, exit))
    assertEquals(check(td("Bash", Some("Permission denied."), Some(-255))), None)
    assertEquals(check(td("Switch mode", None, Some(255))), None)
    assertEquals(check(td("Nope")), Some(InvalidReason.ToolDiagnosticShape))
    assertEquals(check(td("Bash", reason = Some("Nope."))), Some(InvalidReason.ToolDiagnosticShape))
    assertEquals(check(td("Bash", exit = Some(256))), Some(InvalidReason.ToolDiagnosticShape))
    assertEquals(check(td("Bash", exit = Some(-256))), Some(InvalidReason.ToolDiagnosticShape))
    assertEquals(check(td("Bash", id = digest('a').dropRight(1))), Some(InvalidReason.ToolDiagnosticShape))
  }

  test("diagnostic: bare failure_reason only on canvas/session with exact texts") {
    def bare(reason: String, node: NodeId = c1): IngestEvent =
      ev("d1", node, 1.0, EventKind.Diagnostic, EventData.DiagnosticFailureOnly(reason))
    assertEquals(check(bare(FailureCode.Connection.text)), None)
    assertEquals(check(bare(FailureCode.PromptError.text)), None)
    assertEquals(check(bare(FailureCode.Connection.text, node = sessionNode("s9"))), None)
    assertEquals(check(bare(FailureCode.Connection.text, node = NodeId("agent:a1"))),
      Some(InvalidReason.DiagnosticShape))
    assertEquals(check(bare("Nope")), Some(InvalidReason.DiagnosticShape))
  }

  test("diagnostic detail: code/text pairing, digest outcome id, reset bounds") {
    def detailR(code: FailureCode, reason: String, outcome: String, reset: Option[Double]): IngestEvent =
      ev("d2", s1, 1.0, EventKind.Diagnostic,
        EventData.DiagnosticDetail(code, reason, outcome, reset))
    def detail(code: FailureCode): IngestEvent =
      detailR(code, code.text, digest('c'), None)
    assertEquals(check(detail(FailureCode.RateLimit)), None)
    // trailing space after the exact Python text -> byte-exact pairing fails
    assertEquals(check(detailR(FailureCode.RateLimit, "The provider rate-limited the request. ", digest('c'), None)),
      Some(InvalidReason.DiagnosticShape))
    assertEquals(check(detailR(FailureCode.Unknown, FailureCode.Unknown.text, "C" * 64, None)),
      Some(InvalidReason.DiagnosticShape))
    assertEquals(check(detailR(FailureCode.Timeout, FailureCode.Timeout.text, digest('c'), Some(0.0))),
      Some(InvalidReason.DiagnosticShape))
    assertEquals(check(detailR(FailureCode.Timeout, FailureCode.Timeout.text, digest('c'), Some(253402300800.0))),
      Some(InvalidReason.DiagnosticShape))
    assertEquals(check(detailR(FailureCode.Timeout, FailureCode.Timeout.text, digest('c'), Some(1.0e11))), None)
  }

  test("parent field: node shape and not self") {
    assertEquals(check(fields(FieldsData(parent = Some(sessionNode("other"))))), None)
    assertEquals(check(fields(FieldsData(parent = Some(s1)))), Some(InvalidReason.ParentShape))
    assertEquals(check(fields(FieldsData(parent = Some(NodeId("bad node"))))), Some(InvalidReason.ParentShape))
  }

  test("conversation field: canonical uuid on the matching canvas node") {
    val uuid = cid(1)
    // cid(n) is all digits, so a real case/mismatch test needs a lettered uuid
    val mixedUuid = "01234567-89ab-cdef-0123-456789abcdef"
    assertEquals(check(fields(FieldsData(conversation = Some(uuid)), node = c1)), None)
    assertEquals(check(fields(FieldsData(conversation = Some(uuid)), node = s1)),
      Some(InvalidReason.ConversationShape))
    // canonical but not the node's own canvas id
    assertEquals(check(fields(FieldsData(conversation = Some(mixedUuid)), node = c1)),
      Some(InvalidReason.ConversationShape))
    // uppercase is never canonical (Python str(UUID(v)) != v)
    assertEquals(check(fields(FieldsData(conversation = Some(mixedUuid.toUpperCase)), node = s1)),
      Some(InvalidReason.ConversationShape))
    assertEquals(check(fields(FieldsData(conversation = Some(cid(2))), node = c1)),
      Some(InvalidReason.ConversationShape))
  }

  test("archived: metadata kind on a canvas node only") {
    assertEquals(check(fields(FieldsData(archived = Some(true)), kind = EventKind.Metadata, node = c1)), None)
    assertEquals(check(fields(FieldsData(archived = Some(true)), kind = EventKind.Turn, node = c1)),
      Some(InvalidReason.ArchivedShape))
    assertEquals(check(fields(FieldsData(archived = Some(true)), kind = EventKind.Metadata, node = s1)),
      Some(InvalidReason.ArchivedShape))
  }

  test("metadata strings 1..4096; profile/assignment <= 500 (0 allowed)") {
    assertEquals(check(fields(FieldsData(metadata = Map(MetadataField.Summary -> "y" * 4096)))), None)
    assertEquals(check(fields(FieldsData(metadata = Map(MetadataField.Summary -> "y" * 4097)))),
      Some(InvalidReason.MetadataLength))
    assertEquals(check(fields(FieldsData(metadata = Map(MetadataField.Summary -> "")))),
      Some(InvalidReason.MetadataLength))
    assertEquals(check(fields(FieldsData(assignment = Some("z" * 500)))), None)
    assertEquals(check(fields(FieldsData(assignment = Some("z" * 501)))), Some(InvalidReason.StringLength))
    assertEquals(check(fields(FieldsData(profile = Some("")))), None)
  }

  test("numeric fields finite and >= 0; booleans are not numbers (typed)") {
    assertEquals(check(fields(FieldsData(progress = Some(0.0)))), None)
    assertEquals(check(fields(FieldsData(contact = Some(12.5)))), None)
    assertEquals(check(fields(FieldsData(progress = Some(-0.5)))), Some(InvalidReason.NumericRange))
    assertEquals(check(fields(FieldsData(used = Some(Double.NaN)))), Some(InvalidReason.NumericRange))
    assertEquals(check(fields(FieldsData(capacity = Some(Double.PositiveInfinity)))),
      Some(InvalidReason.NumericRange))
    // Python accepted `true` as the number 1; the typed model makes that unrepresentable.
  }

  test("canonical UUID: every hyphen and hex position checked, lowercase only") {
    val good = "01234567-89ab-cdef-0123-456789abcdef"
    assert(Validate.isCanonicalUuid(good))
    // hyphens MUST sit at 8, 13, 18, 23 (a digit there is rejected)
    assert(!Validate.isCanonicalUuid(good.updated(8, '0')))
    assert(!Validate.isCanonicalUuid(good.updated(13, '0')))
    assert(!Validate.isCanonicalUuid(good.updated(18, '0')))
    assert(!Validate.isCanonicalUuid(good.updated(23, '0')))
    // a hyphen at a hex position is rejected
    assert(!Validate.isCanonicalUuid(good.updated(3, '-')))
    assert(!Validate.isCanonicalUuid(good.updated(10, '-')))
    assert(!Validate.isCanonicalUuid(good.updated(15, '-')))
    assert(!Validate.isCanonicalUuid(good.updated(20, '-')))
    // non-hex / uppercase characters in EVERY group are rejected
    assert(!Validate.isCanonicalUuid(good.updated(0, 'g')))
    assert(!Validate.isCanonicalUuid(good.updated(9, 'G')))
    assert(!Validate.isCanonicalUuid(good.updated(14, 'z')))
    assert(!Validate.isCanonicalUuid(good.updated(19, 'Q')))
    assert(!Validate.isCanonicalUuid(good.updated(24, 'G')))
    assert(!Validate.isCanonicalUuid(good.updated(35, 'F')))
    assert(!Validate.isCanonicalUuid(good.toUpperCase))
    // wrong lengths
    assert(!Validate.isCanonicalUuid(good.dropRight(1)))
    assert(!Validate.isCanonicalUuid(good + "0"))
    // the fixture ids are canonical (all digits: uppercase is a no-op, so probe a hex letter)
    assert(Validate.isCanonicalUuid(cid(1)))
    assert(!Validate.isCanonicalUuid(cid(1).updated(35, 'g')))
  }

  test("codePointLength counts code points across the astral boundary") {
    assertEquals(Validate.codePointLength(""), 0)
    assertEquals(Validate.codePointLength("abc"), 3)
    assertEquals(Validate.codePointLength("\uD83D\uDE00"), 1)
    assertEquals(Validate.codePointLength(List.fill(240)("😀").mkString), 240)
    // 240 astral characters are 480 UTF-16 units: a valid label under Python len().
    val ok = HistoryLabels(Some(List.fill(240)("😀").mkString), None)
    assertEquals(check(ev("l240", s1, 1.0, EventKind.Activity, EventData.fields(FieldsData(), ok))), None)
    val tooLong = HistoryLabels(Some(List.fill(241)("😀").mkString), None)
    assertEquals(
      check(ev("l241", s1, 1.0, EventKind.Activity, EventData.fields(FieldsData(), tooLong))),
      Some(InvalidReason.LabelLength))
  }

  test("tool error fields accept labels, transcript and source in every combination") {
    val tr = Transcript(digest('a'), "Bash", "example", "exit 2", Nil, isCommand = true)
    def te(labels: HistoryLabels, transcript: Option[Transcript], source: Option[SourceRef]): IngestEvent =
      ev("te1", s1, 1.0, EventKind.ToolError,
        EventData.fields(FieldsData(progress = Some(1.0)), labels), source, transcript)
    assertEquals(check(te(HistoryLabels.empty, None, None)), None)
    assertEquals(check(te(HistoryLabels(Some("first"), None), None, None)), None)
    assertEquals(check(te(HistoryLabels.empty, Some(tr), None)), None)
    assertEquals(check(te(HistoryLabels(None, Some("Bash")), None, Some(callSource(digest('a'))))), None)
    assertEquals(check(te(HistoryLabels(Some("first"), None), Some(tr), Some(callSource(digest('a'))))), None)
    // ToolError is NOT history-only: it applies node clocks (checked in RunIngestSpec).
  }

  test("transcript: tool error on session/agent nodes only, bounded evidence") {
    def tr(tool: String = "Bash", input: String = "x", findings: List[TranscriptFinding] = Nil,
        callKey: String = digest('a')): Transcript =
      Transcript(callKey, tool, input, "out", findings, isCommand = true)
    def te(transcript: Transcript, node: NodeId = s1, kind: EventKind = EventKind.ToolError): IngestEvent =
      ev("te1", node, 1.0, kind, EventData.fields(FieldsData()), transcript = Some(transcript))
    assertEquals(check(te(tr())), None)
    assertEquals(check(te(tr(), node = NodeId("agent:a1:x"))), None)
    assertEquals(check(te(tr(), node = c1)), Some(InvalidReason.TranscriptNodeShape))
    assertEquals(check(te(tr(), kind = EventKind.Activity)), Some(InvalidReason.TranscriptNodeShape))
    assertEquals(check(te(tr(findings = List(TranscriptFinding("Bad", TranscriptWhere.Input))))),
      Some(InvalidReason.TranscriptShape))
    assertEquals(check(te(tr(findings = List.fill(33)(TranscriptFinding("ok", TranscriptWhere.Output))))),
      Some(InvalidReason.TranscriptShape))
    assertEquals(check(te(tr(input = "x" * 1801))), Some(InvalidReason.TranscriptShape))
    assertEquals(check(te(tr(tool = "t" * 101))), Some(InvalidReason.TranscriptShape))
    assertEquals(check(te(tr(callKey = digest('A')))), Some(InvalidReason.TranscriptShape))
  }

  test("source: canvas branch ids, digest and uuid coupling") {
    val uuid = cid(1)
    def canvasSrc(eventId: String = "ok_id", input: Option[String] = None,
        callKey: Option[String] = None, conversation: Option[String] = Some(uuid)): SourceRef =
      SourceRef.Canvas(eventId, input, None, callKey, conversation)
    assertEquals(check(fields(FieldsData(), source = Some(canvasSrc()))), None)
    assertEquals(check(fields(FieldsData(), source = Some(canvasSrc()), node = c1)), None)
    // The conversation_id KEY is required to take the canvas branch at all.
    assertEquals(check(fields(FieldsData(), source = Some(canvasSrc(conversation = None)))),
      Some(InvalidReason.SourceShape))
    assertEquals(check(fields(FieldsData(), source = Some(canvasSrc(eventId = "bad id")))),
      Some(InvalidReason.SourceEventIdShape))
    assertEquals(check(fields(FieldsData(), source = Some(canvasSrc(input = Some("x y"))))),
      Some(InvalidReason.SourceEventIdShape))
    assertEquals(check(fields(FieldsData(), source = Some(canvasSrc(callKey = Some(digest('A')))))),
      Some(InvalidReason.SourceShape))
    val mixedUuid = "01234567-89ab-cdef-0123-456789abcdef"
    // uppercase is never canonical (Python str(UUID(cid)) != cid)
    assertEquals(check(fields(FieldsData(), source = Some(canvasSrc(conversation = Some(mixedUuid.toUpperCase))), node = s1)),
      Some(InvalidReason.SourceShape))
    // a canvas node must equal canvas:+cid
    assertEquals(check(fields(FieldsData(), source = Some(canvasSrc(conversation = Some(cid(2)))), node = c1)),
      Some(InvalidReason.SourceShape))
    // non-canvas nodes may reference a conversation id
    assertEquals(check(fields(FieldsData(), source = Some(canvasSrc(conversation = Some(uuid))), node = s1)),
      None)
  }

  test("source: call branch forbids canvas nodes and requires digests") {
    assertEquals(check(fields(FieldsData(), source = Some(SourceRef.Call(CallScope.Tool, digest('a'), None)))), None)
    assertEquals(check(fields(FieldsData(), source = Some(SourceRef.Call(CallScope.Helper, digest('a'), Some(digest('b')))))), None)
    assertEquals(check(fields(FieldsData(), source = Some(SourceRef.Call(CallScope.Tool, digest('a'), None)), node = c1)),
      Some(InvalidReason.SourceShape))
    assertEquals(check(fields(FieldsData(), source = Some(SourceRef.Call(CallScope.Tool, "short", None)))),
      Some(InvalidReason.SourceShape))
    assertEquals(check(fields(FieldsData(), source = Some(SourceRef.Call(CallScope.Tool, digest('a'), Some("nope"))))),
      Some(InvalidReason.SourceShape))
  }
