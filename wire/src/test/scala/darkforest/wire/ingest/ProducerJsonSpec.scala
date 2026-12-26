package darkforest.wire.ingest

import darkforest.core.NodeId
import darkforest.core.ingest.CallScope
import darkforest.core.ingest.CoordOperation
import darkforest.core.ingest.CoordPhase
import darkforest.core.ingest.EventData
import darkforest.core.ingest.EventId
import darkforest.core.ingest.EventKind
import darkforest.core.ingest.FailureCode
import darkforest.core.ingest.FieldClock
import darkforest.core.ingest.FieldKey
import darkforest.core.ingest.FieldValue
import darkforest.core.ingest.FieldsData
import darkforest.core.ingest.HistoryLabels
import darkforest.core.ingest.IngestEvent
import darkforest.core.ingest.MetadataField
import darkforest.core.ingest.NodeRecord
import darkforest.core.ingest.RunActivity
import darkforest.core.ingest.RunState
import darkforest.core.ingest.SourceRef
import darkforest.core.ingest.StepKind
import darkforest.core.ingest.Transcript
import darkforest.core.ingest.TranscriptFinding
import darkforest.core.ingest.TranscriptWhere
import munit.FunSuite

/**
 * Producer JSON contract specs (server/m3-ingest.md §3/§4/§6): every closed vocabulary, the
 * strict-parse rules, canonical encoding, node-record round-trips (incl. astral ids, markers,
 * copied state clocks, fractional clocks), batch bounds and Validate integration. Synthetic
 * data only. Cross-built JVM+JS — no JVM-only APIs.
 *
 * NOT RUN in this static-only slot; the build slot must run
 * `sbt "wireJVM/testOnly darkforest.wire.ingest.*"` and `sbt "wireJS/testOnly darkforest.wire.ingest.*"`.
 */
class ProducerJsonSpec extends FunSuite:

  private val d64: String = "a" * 64
  private val uuid1: String = "00000000-0000-0000-0000-000000000001"
  private val uuid2: String = "00000000-0000-0000-0000-000000000002"
  private val canvas1: NodeId = NodeId("canvas:" + uuid1)
  private val session1: NodeId = NodeId("session:s1")
  private val agent1: NodeId = NodeId("agent:a1")

  // ------------------------------------------------------------------ fixtures: one event per kind

  private val allKinds: List[IngestEvent] = List(
    IngestEvent(EventId("k-step"), session1, 1.5, EventKind.Step,
      EventData.Step(StepKind.UserMessage,
        HistoryLabels(Some("synthetic summary"), Some("synthetic tool"))),
      Some(SourceRef.Call(CallScope.Tool, d64, None))),
    IngestEvent(EventId("k-create"), canvas1, 2.5, EventKind.Create,
      EventData.Fields(FieldsData(), HistoryLabels.empty)),
    IngestEvent(EventId("k-turn"), agent1, 3.25, EventKind.Turn,
      EventData.Fields(FieldsData(state = Some(RunState.Running)), HistoryLabels.empty)),
    IngestEvent(EventId("k-outcome"), agent1, 4.0, EventKind.Outcome,
      EventData.Fields(FieldsData(state = Some(RunState.Failed)), HistoryLabels.empty)),
    IngestEvent(EventId("k-activity"), session1, 5.5, EventKind.Activity,
      EventData.Fields(FieldsData(activity = Some(RunActivity.Thinking)),
        HistoryLabels(Some("synthetic activity"), None))),
    IngestEvent(EventId("k-coord"), agent1, 6.75, EventKind.Coordination,
      EventData.Coordination(CoordOperation.Wait, "sub:agent-1", CoordPhase.InProgress)),
    IngestEvent(EventId("k-wait"), session1, 7.0, EventKind.WaitTiming,
      EventData.WaitTiming(d64, d64, start = true, timeoutMs = Some(5000L))),
    IngestEvent(EventId("k-heartbeat"), session1, 8.5, EventKind.Heartbeat,
      EventData.Fields(FieldsData(contact = Some(1.5)), HistoryLabels.empty)),
    IngestEvent(EventId("k-usage"), agent1, 9.125, EventKind.Usage,
      EventData.Fields(FieldsData(input = Some(10.0), output = Some(20.5), used = Some(5.0),
        capacity = Some(100.0), tokensPerSecond = Some(3.5)), HistoryLabels.empty)),
    IngestEvent(EventId("k-toolerr"), session1, 10.5, EventKind.ToolError,
      EventData.Fields(FieldsData(state = Some(RunState.Failed)), HistoryLabels.empty),
      None,
      Some(Transcript(d64, "Bash", "synthetic input", "synthetic output",
        List(TranscriptFinding("access_token", TranscriptWhere.Input),
          TranscriptFinding("api_key", TranscriptWhere.Output)), isCommand = true))),
    IngestEvent(EventId("k-tooldiag"), agent1, 11.0, EventKind.ToolDiagnostic,
      EventData.ToolDiagnostic(d64, "Bash", Some("The tool timed out."), Some(0))),
    IngestEvent(EventId("k-link"), agent1, 12.0, EventKind.Link,
      EventData.Fields(FieldsData(parent = Some(session1)), HistoryLabels.empty)),
    IngestEvent(EventId("k-meta"), canvas1, 13.0, EventKind.Metadata,
      EventData.Fields(FieldsData(metadata = Map(
        MetadataField.Model -> "synthetic-model",
        MetadataField.GitObservedAt -> "2026-12-23T00:00:00Z")), HistoryLabels.empty)),
    IngestEvent(EventId("k-diag"), session1, 14.0, EventKind.Diagnostic,
      EventData.DiagnosticDetail(FailureCode.Timeout, "The request timed out.", d64,
        Some(1000.5))),
  )

  private def eventOf(id: String, kind: EventKind, data: EventData,
      t: Double = 1.5, node: NodeId = session1,
      source: Option[SourceRef] = None, transcript: Option[Transcript] = None): IngestEvent =
    IngestEvent(EventId(id), node, t, kind, data, source, transcript)

  private def decodeOrCode(text: String): String =
    ProducerJson.decodeEvent(text) match
      case Left(code) => code
      case Right(_) => "unexpected-success"

  // ------------------------------------------------------------------ round-trips

  test("all 14 kinds round-trip through encodeEvent/decodeEvent") {
    assertEquals(allKinds.length, 14)
    allKinds.foreach { event =>
      assertEquals(ProducerJson.decodeEvent(ProducerJson.encodeEvent(event)), Right(event),
        event.kind.toString)
    }
  }

  test("decodeBatch(encodeBatch(xs)) == xs for the full kind set") {
    assertEquals(ProducerJson.decodeBatch(ProducerJson.encodeBatch(allKinds)), Right(allKinds))
  }

  test("fractional clocks round-trip exactly (t, field clocks, born)") {
    val clocks = List(0.5, 1700000000.125, 10.25, 1.0 / 3.0, 1700000001.25)
    clocks.foreach { t =>
      // t itself:
      val withT = eventOf("e-clock", EventKind.Heartbeat,
        EventData.Fields(FieldsData(), HistoryLabels.empty), t = t)
      assertEquals(ProducerJson.decodeEvent(ProducerJson.encodeEvent(withT)), Right(withT),
        s"t=$t")
      // contact as a fractional numeric field:
      val contactEvent = eventOf("e-contact", EventKind.Heartbeat,
        EventData.Fields(FieldsData(contact = Some(t)), HistoryLabels.empty))
      assertEquals(
        ProducerJson.decodeEvent(ProducerJson.encodeEvent(contactEvent)),
        Right(contactEvent), s"contact=$t")
    }
    // Node-record clocks:
    val node = NodeRecord(born = 10.25, fields = Map(
      FieldKey.Input -> FieldClock(1.0 / 3.0, "evt-in", FieldValue.Amount(0.125)),
      FieldKey.Contact -> FieldClock(1700000000.125, "evt-contact", FieldValue.Amount(1.5))))
    assertEquals(ProducerJson.decodeNode(ProducerJson.encodeNode(node)), Right(node))
  }

  test("astral ids, clock keys and text values round-trip (raw and escaped)") {
    val astral = "𝄞" // U+1D11E, one code point, two UTF-16 units
    val event = eventOf(s"evt-$astral-1", EventKind.Heartbeat,
      EventData.Fields(FieldsData(), HistoryLabels.empty))
    assertEquals(ProducerJson.decodeEvent(ProducerJson.encodeEvent(event)), Right(event))
    // Raw astral character inside hand-written JSON text:
    assertEquals(
      ProducerJson.decodeEvent(s"""{"id":"evt-$astral","node":"session:s1","t":1.0, """ +
        """"kind":"heartbeat","data":{}}"""),
      Right(eventOf(s"evt-$astral", EventKind.Heartbeat, EventData.Fields(FieldsData(), HistoryLabels.empty), t = 1.0)))
    // Escaped surrogate pair form (U+1D11E written as paired backslash-u escapes):
    assertEquals(
      ProducerJson.decodeBatch(
        "[{\"id\":\"evt-\\ud834\\udd1e\",\"node\":\"session:s1\",\"t\":1.0," +
          "\"kind\":\"heartbeat\",\"data\":{}}]"),
      Right(List(eventOf(s"evt-$astral", EventKind.Heartbeat,
        EventData.Fields(FieldsData(), HistoryLabels.empty), t = 1.0))))
    // Astral clock key and text value in a node record:
    val node = NodeRecord(born = 1.0, fields = Map(
      FieldKey.Summary -> FieldClock(2.0, s"z:evt-$astral", FieldValue.Text(s"synthetic $astral text"))))
    assertEquals(ProducerJson.decodeNode(ProducerJson.encodeNode(node)), Right(node))
  }

  test("node records round-trip: every FieldValue kind, markers, copied state clock") {
    val node = NodeRecord(
      born = 10.25,
      fields = Map(
        FieldKey.Parent -> FieldClock(10.5, "evt-parent", FieldValue.NodeRef(NodeId("session:s0"))),
        FieldKey.State -> FieldClock(11.0, "evt-state", FieldValue.Text("failed")),
        FieldKey.Activity -> FieldClock(12.5, "z:evt-coord", FieldValue.Text("subagent wait")),
        // Copied state clock: two fields, one clock key, one timestamp (Python parity).
        FieldKey.FailedMarker -> FieldClock(11.0, "evt-state", FieldValue.Text("failed")),
        FieldKey.TurnMarker -> FieldClock(13.0, "evt-turn", FieldValue.Flag(true)),
        FieldKey.Input -> FieldClock(15.125, "evt-in", FieldValue.Amount(1.5)),
        FieldKey.Conversation -> FieldClock(16.0, "evt-conv", FieldValue.Text(uuid1)),
        FieldKey.Archived -> FieldClock(17.0, "evt-arch", FieldValue.Flag(false))))
    assertEquals(ProducerJson.decodeNode(ProducerJson.encodeNode(node)), Right(node))
    // Empty node record:
    val empty = NodeRecord(born = 1.0, fields = Map.empty)
    assertEquals(ProducerJson.decodeNode(ProducerJson.encodeNode(empty)), Right(empty))
  }

  test("parser: decimal/exponent grammar — malformed forms rejected, valid forms accepted") {
    // Malformed decimal/exponent grammar MUST abort (never silently accepted, e.g. `1.` as 1.0):
    List("1.", "1.e2", "1.5e", "1.5e+", "1.5e-", "01.5", "-.5", "+1", ".5", "1.0.0", "1e",
      "1E", "1.2.3", "--1", "1--2").foreach { bad =>
      assert(StrictJson.parse(s"[$bad]").isLeft, s"malformed form accepted: $bad")
    }
    // Valid forms:
    List("0", "1", "-1", "1.0", "0.5", "-0.5", "1e5", "1E5", "1e+5", "1e-5", "1.5e10", "0e0",
      "-0", "1234567890123456").foreach { good =>
      assert(StrictJson.parse(s"[$good]").isRight, s"valid form rejected: $good")
    }
  }

  test("whole float literals at or beyond 2^53 are rejected (decode-side safety)") {
    def tJson(num: String): String =
      s"""{"id":"e1","node":"session:s1","t":$num,"kind":"heartbeat","data":{}}"""
    // 2^53 itself (decimal AND exponent forms), and any whole value beyond the bound:
    assertEquals(decodeOrCode(tJson("9007199254740992.0")), "unsafeNumber")
    assertEquals(decodeOrCode(tJson("9.007199254740992e15")), "unsafeNumber")
    assertEquals(decodeOrCode(tJson("1e20")), "unsafeNumber")
    assertEquals(decodeOrCode(tJson("-1e20")), "unsafeNumber")
    assertEquals(decodeOrCode(tJson("9007199254740993")), "unsafeNumber") // integer form
    // Whole floats BELOW the bound are fine (2^53-2, epoch-scale, fractional exponents):
    assert(ProducerJson.decodeEvent(tJson("9007199254740990.0")).isRight)
    assert(ProducerJson.decodeEvent(tJson("1700000000.0")).isRight)
    assert(ProducerJson.decodeEvent(tJson("1e-5")).isRight)
  }

  test("container item cap: 65536 items OK, 65537 rejected, wide arrays never stack-overflow") {
    val ok = "[" + List.fill(65536)("1").mkString(",") + "]"
    assert(StrictJson.parse(ok).isRight)
    assertEquals(StrictJson.parse("[" + List.fill(65537)("1").mkString(",") + "]"),
      Left("tooManyItems"))
    // 300k items: the cap fires long before any per-item recursion could build up — a wide
    // flat array can never stack-overflow (sibling loops are iterative).
    assertEquals(StrictJson.parse("[" + List.fill(300000)("1").mkString(",") + "]"),
      Left("tooManyItems"))
    // Deep-but-narrow nesting is bounded by depth, not by the item cap:
    assert(StrictJson.parse("[" * 32 + "]" * 32).isRight)
  }

  // ------------------------------------------------------------------ batch bounds

  test("batch bounds: 1..500 accepted; 0 => emptyBatch; 501 => oversizedBatch") {
    assertEquals(ProducerJson.decodeBatch("[]"), Left("emptyBatch"))
    val one = s"[${ProducerJson.encodeEvent(allKinds.head)}]"
    assertEquals(ProducerJson.decodeBatch(one).map(_.length), Right(1))
    val fiveHundred = ProducerJson.encodeBatch(List.fill(500)(allKinds.head))
    assertEquals(ProducerJson.decodeBatch(fiveHundred).map(_.length), Right(500))
    val fiveOhOne = ProducerJson.encodeBatch(List.fill(501)(allKinds.head))
    assertEquals(ProducerJson.decodeBatch(fiveOhOne), Left("oversizedBatch"))
    assertEquals(ProducerJson.decodeBatch("{}"), Left("notAnArray"))
    assertEquals(ProducerJson.decodeBatch("42"), Left("notAnArray"))
  }

  // ------------------------------------------------------------------ strict parser: syntax

  test("parser: trailing content, leading zeros and malformed escapes are rejected") {
    assertEquals(StrictJson.parse("[] x"), Left("malformed"))
    assertEquals(StrictJson.parse("[][]"), Left("malformed"))
    assertEquals(StrictJson.parse("[01]"), Left("malformed"))
    assertEquals(StrictJson.parse("[-01]"), Left("malformed"))
    assertEquals(StrictJson.parse("[\"\\q\"]"), Left("malformed"))
    assertEquals(StrictJson.parse("[\"\\u12g4\"]"), Left("malformed"))
    assertEquals(StrictJson.parse("[\"\\u12\"]"), Left("malformed")) // quote ends the escape early
    assertEquals(StrictJson.parse("[1e]"), Left("malformed"))
    assertEquals(StrictJson.parse("[1.]"), Left("malformed"))
    assertEquals(StrictJson.parse("-"), Left("malformed"))
    assertEquals(StrictJson.parse("[1 2]"), Left("malformed"))
  }

  test("parser: unicode whitespace is not JSON whitespace; raw control chars rejected") {
    assertEquals(StrictJson.parse("[\u00A0]"), Left("malformed")) // NBSP
    assertEquals(StrictJson.parse("[\u2028]"), Left("malformed")) // line separator
    assertEquals(StrictJson.parse("[\"a\u0001b\"]"), Left("malformed")) // raw SOH in string
    assertEquals(StrictJson.parse("[\"a\u0000b\"]"), Left("malformed")) // raw NUL in string
    // Legal JSON whitespace is accepted:
    assert(StrictJson.parse("[ \t\r\n1 \t]").isRight)
  }

  test("parser: depth bound 32") {
    assertEquals(StrictJson.parse("[" * 33 + "]" * 33), Left("depthExceeded"))
    // keyed nesting (objects require keys — empty `{{{}}}` is malformed, not deep)
    assertEquals(StrictJson.parse("{\"a\":" * 32 + "{}" + "}" * 32), Left("depthExceeded"))
    assert(StrictJson.parse("[" * 32 + "]" * 32).isRight)
  }

  test("parser: duplicate keys rejected at every depth") {
    assertEquals(StrictJson.parse("""{"a":1,"a":2}"""), Left("duplicateKey"))
    assertEquals(StrictJson.parse("""{"a":{"b":1,"b":2}}"""), Left("duplicateKey"))
    // The same key in SIBLING objects is fine:
    assert(StrictJson.parse("""[{"a":1},{"a":1}]""").isRight)
    // Duplicate keys are content-free:
    val dup = ProducerJson.decodeBatch(
      """[{"id":"SECRET-A","id":"SECRET-B","node":"session:s1","t":1.0, """ +
        """"kind":"heartbeat","data":{}}]""")
    assertEquals(dup, Left("duplicateKey"))
  }

  // ------------------------------------------------------------------ strict parser: numbers

  test("numbers: non-finite literals and unsafe integers rejected; safe values accepted") {
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":1e999, """ +
      """"kind":"heartbeat","data":{}}"""), "badNumber")
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":-1e999, """ +
      """"kind":"heartbeat","data":{}}"""), "badNumber")
    // 2^53 and 2^53+2 are not exactly representable as safe integers:
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":9007199254740992, """ +
      """"kind":"heartbeat","data":{}}"""), "unsafeNumber")
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":9007199254740993, """ +
      """"kind":"heartbeat","data":{}}"""), "unsafeNumber")
    // 2^53-1 is the safe boundary:
    assert(ProducerJson.decodeEvent(
      """{"id":"e1","node":"session:s1","t":9007199254740991, """ +
        """"kind":"heartbeat","data":{}}""").isRight)
    // timeout_ms is integer-form; an unsafe integer literal is rejected even there:
    assertEquals(decodeOrCode(waitTimingJson(timeout = "9007199254740992")), "unsafeNumber")
  }

  test("numbers: booleans and strings are never numbers") {
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":true, """ +
      """"kind":"heartbeat","data":{}}"""), "badType")
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":"1.5", """ +
      """"kind":"heartbeat","data":{}}"""), "badType")
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":1.5, """ +
      """"kind":"heartbeat","data":{"contact":true}}"""), "badType")
    // id is a string field: a number is not a string:
    assertEquals(decodeOrCode("""{"id":1,"node":"session:s1","t":1.5, """ +
      """"kind":"heartbeat","data":{}}"""), "badType")
    // is_command is a boolean field: 1 is not a boolean:
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"tool error","data":{"state":"failed"},""" +
        s""""transcript":{"call_key":"$d64","tool":"Bash","input":"i","output":"o",""" +
        """"findings":[],"is_command":1}}"""), "badType")
  }

  // ------------------------------------------------------------------ integer-form fields

  private def waitTimingJson(timeout: String): String =
    s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"wait timing","data": """ +
      s"""{"call":"$d64","related":"$d64","start":true,"timeout_ms":$timeout}}"""

  test("timeout_ms accepts integer-form literals ONLY (Python `type is int` parity)") {
    assert(ProducerJson.decodeEvent(waitTimingJson("5000")).isRight)
    assert(ProducerJson.decodeEvent(waitTimingJson("0")).isRight)
    assertEquals(decodeOrCode(waitTimingJson("1.0")), "badType")
    assertEquals(decodeOrCode(waitTimingJson("5e3")), "badType")
    assertEquals(decodeOrCode(waitTimingJson("true")), "badType")
    assertEquals(decodeOrCode(waitTimingJson("\"5000\"")), "badType")
  }

  test("exit_code accepts integer-form literals within the 32-bit bound; core range is checked") {
    def toolDiagJson(exit: String): String =
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"tool diagnostic","data": """ +
        s"""{"tool_event_id":"$d64","tool_name":"Bash","exit_code":$exit}}"""
    assert(ProducerJson.decodeEvent(toolDiagJson("30")).isRight)
    assert(ProducerJson.decodeEvent(toolDiagJson("-255")).isRight)
    assertEquals(decodeOrCode(toolDiagJson("1.5")), "badType")
    assertEquals(decodeOrCode(toolDiagJson("2.0")), "badType")
    assertEquals(decodeOrCode(toolDiagJson("true")), "badType")
    // Integer-form but outside the core [-255, 255] range => Validate rejects (closed code):
    assertEquals(decodeOrCode(toolDiagJson("300")), "invalidEvent:ToolDiagnosticShape")
  }

  // ------------------------------------------------------------------ NUL and surrogates

  test("NUL is rejected raw (control) and escaped (badString)") {
    assertEquals(StrictJson.parse("[\"a\\u0000b\"]"), Left("badString"))
    assertEquals(decodeOrCode("""{"id":"e\u00001","node":"session:s1","t":1.5, """ +
      """"kind":"heartbeat","data":{}}"""), "badString")
    // Raw NUL byte never survives the parser either:
    assertEquals(StrictJson.parse("[\"a\u0000b\"]"), Left("malformed"))
  }

  test("lone surrogates are rejected raw and escaped; valid pairs are accepted") {
    assertEquals(StrictJson.parse("[\"\\ud800\"]"), Left("badString")) // lone high
    assertEquals(StrictJson.parse("[\"\\udfff\"]"), Left("badString")) // lone low
    assertEquals(StrictJson.parse("[\"\\ud800\\u0041\"]"), Left("badString")) // high, not low
    assertEquals(StrictJson.parse("[\"\ud800\"]"), Left("badString")) // raw lone high
    assertEquals(StrictJson.parse("[\"\udfff\"]"), Left("badString")) // raw lone low
    // A valid paired escape decodes to the same value as the raw astral character:
    assertEquals(StrictJson.parse("[\"\\ud834\\udd1e\"]"),
      StrictJson.parse("[\"\ud834\udd1e\"]"))
  }

  // ------------------------------------------------------------------ closed vocabularies

  test("unknown enum members are rejected with unknownEnum") {
    def withKind(kind: String): String =
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"$kind","data":{}}"""
    assertEquals(decodeOrCode(withKind("nonsense")), "unknownEnum")
    assertEquals(decodeOrCode(withKind("Heartbeat")), "unknownEnum") // case-sensitive
    // step member:
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"step","data":{"step":"unknown"},""" +
        s""""source_ref":{"scope":"tool","call_key":"$d64"}}"""), "unknownEnum")
    // coordination operation/phase:
    assertEquals(decodeOrCode(
      """{"id":"e1","node":"session:s1","t":1.5,"kind":"coordination","data": """ +
        """{"operation":"paused","target":"x","phase":"in_progress"}}"""), "unknownEnum")
    assertEquals(decodeOrCode(
      """{"id":"e1","node":"session:s1","t":1.5,"kind":"coordination","data": """ +
        """{"operation":"wait","target":"x","phase":"pending"}}"""), "unknownEnum")
    // call scope:
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"heartbeat","data":{}, """ +
        s""""source_ref":{"scope":"agent","call_key":"$d64"}}"""), "unknownEnum")
    // transcript where:
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"tool error","data":{"state":"failed"},""" +
        s""""transcript":{"call_key":"$d64","tool":"Bash","input":"i","output":"o",""" +
        """"findings":[["secret","middle"]],"is_command":true}}"""), "unknownEnum")
    // state / activity / failure_code members:
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":1.5,"kind":"turn", """ +
      """"data":{"state":"done"}}"""), "unknownEnum")
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":1.5,"kind":"activity", """ +
      """"data":{"activity":"sleeping"}}"""), "unknownEnum")
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":1.5,"kind":"diagnostic", """ +
      """"data":{"failure_code":"nonsense","failure_reason":"The request timed out.",""" +
      s""""outcome_id":"$d64"}}"""), "unknownEnum")
    // node-record tagged value kind:
    assertEquals(ProducerJson.decodeNode(
      """{"born":1.0,"fields":{"state":{"clock":"c","t":1.0,"value":{"kind":"other","value":"x"}}}}"""),
      Left("unknownEnum"))
  }

  test("closed key sets: unknown keys rejected, missing keys rejected, per kind") {
    // Event-level extra key:
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":1.5,"kind":"heartbeat", """ +
      """"data":{},"evil":1}"""), "unexpectedKey")
    // Event-level missing key:
    assertEquals(decodeOrCode("""{"id":"e1","t":1.5,"kind":"heartbeat","data":{}}"""),
      "missingKey")
    // data-level extra key (create uses the fields shape; "step" belongs to step only):
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":1.5,"kind":"create", """ +
      """"data":{"step":"user message"}}"""), "unexpectedKey")
    // step data missing "step":
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"step","data":{}, """ +
        s""""source_ref":{"scope":"tool","call_key":"$d64"}}"""), "missingKey")
    // source extra key:
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"heartbeat","data":{}, """ +
        s""""source_ref":{"scope":"tool","call_key":"$d64","evil":1}}"""), "unexpectedKey")
    // transcript missing call_key:
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"tool error","data":{"state":"failed"},""" +
        """"transcript":{"tool":"Bash","input":"i","output":"o","findings":[],"is_command":true}}"""),
      "missingKey")
    // labels on a kind that forbids them (create): rejected by the closed key set, NOT by
    // Validate (LabelKind is unreachable through the wire — the parser is stricter):
    assertEquals(decodeOrCode("""{"id":"e1","node":"session:s1","t":1.5,"kind":"create", """ +
      """"data":{"activity_summary":"x"}}"""), "unexpectedKey")
  }

  // ------------------------------------------------------------------ Validate integration

  test("Validate integration: semantic rejections carry invalidEvent:<Reason> codes") {
    def decodeTyped(event: IngestEvent): String =
      ProducerJson.decodeEvent(ProducerJson.encodeEvent(event)) match
        case Left(code) => code
        case Right(_) => "unexpected-success"
    // step without source_ref:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Step,
      EventData.Step(StepKind.UserMessage, HistoryLabels.empty))), "invalidEvent:StepShape")
    // wait timing with timeout_ms but start=false:
    assertEquals(decodeTyped(eventOf("e1", EventKind.WaitTiming,
      EventData.WaitTiming(d64, d64, start = false, timeoutMs = Some(5000L)))),
      "invalidEvent:WaitTimingShape")
    // coordination target charset:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Coordination,
      EventData.Coordination(CoordOperation.Wait, "", CoordPhase.InProgress))),
      "invalidEvent:CoordinationShape")
    // tool diagnostic with an unknown tool name:
    assertEquals(decodeTyped(eventOf("e1", EventKind.ToolDiagnostic,
      EventData.ToolDiagnostic(d64, "NotATool", None, None))),
      "invalidEvent:ToolDiagnosticShape")
    // diagnostic detail with a reason that does not match the code text:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Diagnostic,
      EventData.DiagnosticDetail(FailureCode.Timeout, "wrong reason.", d64, None))),
      "invalidEvent:DiagnosticShape")
    // diagnostic failure-only requires a canvas/session node:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Diagnostic,
      EventData.DiagnosticFailureOnly(FailureCode.Connection.text), node = agent1)),
      "invalidEvent:DiagnosticShape")
    // failure-only on a session node with a bare reason is valid:
    assert(ProducerJson.decodeEvent(ProducerJson.encodeEvent(
      eventOf("e1", EventKind.Diagnostic,
        EventData.DiagnosticFailureOnly(FailureCode.Connection.text)))).isRight)
    // parent == node:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Create,
      EventData.Fields(FieldsData(parent = Some(session1)), HistoryLabels.empty), node = session1)),
      "invalidEvent:ParentShape")
    // conversation must equal the canvas node suffix:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Create,
      EventData.Fields(FieldsData(conversation = Some(uuid2)), HistoryLabels.empty), node = canvas1)),
      "invalidEvent:ConversationShape")
    // archived requires kind=metadata on a canvas node:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Create,
      EventData.Fields(FieldsData(archived = Some(true)), HistoryLabels.empty), node = canvas1)),
      "invalidEvent:ArchivedShape")
    // metadata value bounds (1..4096 code points):
    assertEquals(decodeTyped(eventOf("e1", EventKind.Metadata,
      EventData.Fields(FieldsData(metadata = Map(MetadataField.Summary -> ("x" * 4097))), HistoryLabels.empty))),
        "invalidEvent:MetadataLength")
    // profile/assignment bounds (<= 500 code points):
    assertEquals(decodeTyped(eventOf("e1", EventKind.Heartbeat,
      EventData.Fields(FieldsData(profile = Some("x" * 501)), HistoryLabels.empty))), "invalidEvent:StringLength")
    // numeric fields must be finite and non-negative:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Heartbeat,
      EventData.Fields(FieldsData(contact = Some(-1.0)), HistoryLabels.empty))), "invalidEvent:NumericRange")
    // id bounds (1..256 code points):
    assertEquals(decodeTyped(eventOf("x" * 257, EventKind.Heartbeat,
      EventData.Fields(FieldsData(), HistoryLabels.empty))), "invalidEvent:IdLength")
    assertEquals(decodeTyped(eventOf("", EventKind.Heartbeat,
      EventData.Fields(FieldsData(), HistoryLabels.empty))), "invalidEvent:IdLength")
    // node shape:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Heartbeat,
      EventData.Fields(FieldsData(), HistoryLabels.empty), node = NodeId("evil:x"))), "invalidEvent:NodeShape")
    // t bounds (> 0, finite):
    assertEquals(decodeTyped(eventOf("e1", EventKind.Heartbeat,
      EventData.Fields(FieldsData(), HistoryLabels.empty), t = 0.0)), "invalidEvent:TimeRange")
    assertEquals(decodeTyped(eventOf("e1", EventKind.Heartbeat,
      EventData.Fields(FieldsData(), HistoryLabels.empty), t = -1.0)), "invalidEvent:TimeRange")
    // label length with the 240/241 code-point astral boundary:
    val label240 = "𝄞" * 240
    val label241 = "𝄞" * 241
    assert(ProducerJson.decodeEvent(ProducerJson.encodeEvent(
      eventOf("e1", EventKind.Activity,
        EventData.Fields(FieldsData(), HistoryLabels(Some(label240), None))))).isRight)
    assertEquals(decodeTyped(eventOf("e1", EventKind.Activity,
      EventData.Fields(FieldsData(), HistoryLabels(Some(label241), None)))),
      "invalidEvent:LabelLength")
    // transcript node/kind gating vs bounded evidence:
    assertEquals(decodeTyped(eventOf("e1", EventKind.Heartbeat,
      EventData.Fields(FieldsData(), HistoryLabels.empty),
      transcript = Some(Transcript(d64, "Bash", "i", "o", Nil, false)))),
      "invalidEvent:TranscriptNodeShape")
    assertEquals(decodeTyped(eventOf("e1", EventKind.ToolError,
      EventData.Fields(FieldsData(), HistoryLabels.empty),
      transcript = Some(Transcript("not-a-digest", "Bash", "i", "o", Nil, false)))),
      "invalidEvent:TranscriptShape")
    // source rules:
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"canvas:$uuid1","t":1.5,"kind":"heartbeat","data":{}, """ +
        s""""source_ref":{"event_id":"e-src","conversation_id":"not-a-uuid"}}"""),
      "invalidEvent:SourceShape")
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"canvas:$uuid1","t":1.5,"kind":"heartbeat","data":{}, """ +
        s""""source_ref":{"event_id":"${"x" * 129}","conversation_id":"$uuid1"}}"""),
      "invalidEvent:SourceEventIdShape")
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"canvas:$uuid1","t":1.5,"kind":"heartbeat","data":{}, """ +
        s""""source_ref":{"scope":"tool","call_key":"$d64"}}"""),
      "invalidEvent:SourceShape") // call refs forbid canvas nodes
    assertEquals(decodeOrCode(
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"heartbeat","data":{}, """ +
        s""""source_ref":{"scope":"tool","call_key":"short"}}"""),
      "invalidEvent:SourceShape") // call_key must be a 64-char lowercase digest
  }

  test("decodeNode rejects field/value-kind mismatches (reducer contract)") {
    def nodeWith(key: String, value: String): String =
      nodeJson(s"""{"$key":${clockJson(value = value)}}""")
    // parent must be a node ref:
    assertEquals(ProducerJson.decodeNode(
      nodeWith("parent", """{"kind":"text","value":"session:s0"}""")), Left("badType"))
    assertEquals(ProducerJson.decodeNode(
      nodeWith("parent", """{"kind":"amount","value":1.0}""")), Left("badType"))
    // text fields must be text:
    assertEquals(ProducerJson.decodeNode(
      nodeWith("state", """{"kind":"flag","value":true}""")), Left("badType"))
    assertEquals(ProducerJson.decodeNode(
      nodeWith("conversation", """{"kind":"amount","value":1.0}""")), Left("badType"))
    assertEquals(ProducerJson.decodeNode(
      nodeWith("summary", """{"kind":"node","value":"session:s0"}""")), Left("badType"))
    // numeric fields must be amounts:
    assertEquals(ProducerJson.decodeNode(
      nodeWith("input", """{"kind":"text","value":"x"}""")), Left("badType"))
    assertEquals(ProducerJson.decodeNode(
      nodeWith("tokens_per_second", """{"kind":"flag","value":true}""")), Left("badType"))
    // flag fields must be flags:
    assertEquals(ProducerJson.decodeNode(
      nodeWith("archived", """{"kind":"text","value":"x"}""")), Left("badType"))
    assertEquals(ProducerJson.decodeNode(
      nodeWith("_turn", """{"kind":"amount","value":1.0}""")), Left("badType"))
    // _failed: the copied failed-state clock Text("failed") OR a flag — anything else rejected:
    assert(ProducerJson.decodeNode(
      nodeWith("_failed", """{"kind":"text","value":"failed"}""")).isRight)
    assert(ProducerJson.decodeNode(
      nodeWith("_failed", """{"kind":"flag","value":true}""")).isRight)
    assertEquals(ProducerJson.decodeNode(
      nodeWith("_failed", """{"kind":"text","value":"other"}""")), Left("badType"))
    assertEquals(ProducerJson.decodeNode(
      nodeWith("_failed", """{"kind":"amount","value":1.0}""")), Left("badType"))
    // valid pairings still decode:
    assert(ProducerJson.decodeNode(
      nodeWith("parent", """{"kind":"node","value":"session:s0"}""")).isRight)
    assert(ProducerJson.decodeNode(
      nodeWith("used", """{"kind":"amount","value":1.5}""")).isRight)
  }

  test("legacy run-state wire strings all round-trip") {
    val pairs = List(
      "running" -> RunState.Running, "waiting" -> RunState.Waiting,
      "finished" -> RunState.Finished, "failed" -> RunState.Failed,
      "idle" -> RunState.Idle, "paused" -> RunState.Paused)
    pairs.foreach { case (wire, state) =>
      val event = eventOf("e1", EventKind.Turn,
        EventData.Fields(FieldsData(state = Some(state)), HistoryLabels.empty))
      assertEquals(ProducerJson.decodeEvent(ProducerJson.encodeEvent(event)), Right(event), wire)
      assert(ProducerJson.encodeEvent(event).contains("\"state\":\"" + wire + "\""), wire)
    }
  }

  test("signed exit_code and non-ASCII failure strings are preserved") {
    def toolDiag(exit: String): String =
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"tool diagnostic","data": """ +
        s"""{"tool_event_id":"$d64","tool_name":"Bash","exit_code":$exit}}"""
    assert(ProducerJson.decodeEvent(toolDiag("-1")).isRight)
    assert(ProducerJson.decodeEvent(toolDiag("-255")).isRight)
    // A failure detail carrying a non-ASCII reason (U+2019 apostrophe) round-trips exactly:
    val detail = eventOf("e1", EventKind.Diagnostic,
      EventData.DiagnosticDetail(FailureCode.FiveHourLimit,
        FailureCode.FiveHourLimit.text, d64, None))
    assertEquals(ProducerJson.decodeEvent(ProducerJson.encodeEvent(detail)), Right(detail))
    // The bare-reason diagnostic (Connection) round-trips on a session node:
    val bare = eventOf("e1", EventKind.Diagnostic,
      EventData.DiagnosticFailureOnly(FailureCode.Connection.text))
    assertEquals(ProducerJson.decodeEvent(ProducerJson.encodeEvent(bare)), Right(bare))
  }

  // ------------------------------------------------------------------ node-record rejections

  private def clockJson(t: String = "11.0", clock: String = "\"evt-1\"",
      value: String = """{"kind":"text","value":"failed"}"""): String =
    s"""{"clock":$clock,"t":$t,"value":$value}"""

  private def nodeJson(fields: String, born: String = "10.5"): String =
    s"""{"born":$born,"fields":$fields}"""

  test("decodeNode: closed field vocabulary and clock hygiene") {
    // Unknown field key:
    assertEquals(ProducerJson.decodeNode(nodeJson(
      s"""{"state":${clockJson()},"evil":${clockJson()}}""")), Left("unexpectedKey"))
    // Missing required key:
    assertEquals(ProducerJson.decodeNode("""{"born":10.5}"""), Left("missingKey"))
    assertEquals(ProducerJson.decodeNode("""{"fields":{}}"""), Left("missingKey"))
    assertEquals(ProducerJson.decodeNode(nodeJson("""{"state":{"clock":"c","value":{"kind":"text","value":"x"}}}""")),
      Left("missingKey")) // clock missing t
    assertEquals(ProducerJson.decodeNode(nodeJson("""{"state":{"clock":"c","t":1.0}}""")),
      Left("missingKey")) // value missing
    // Extra top-level key:
    assertEquals(ProducerJson.decodeNode("""{"born":10.5,"fields":{},"evil":1}"""),
      Left("unexpectedKey"))
    // fields must be an object (uniform entriesOf convention: a non-object container is
    // notAnObject, exactly like the top-level case below; badType is for field/value-kind)
    assertEquals(ProducerJson.decodeNode(nodeJson("[]")), Left("notAnObject"))
    // Not an object at all:
    assertEquals(ProducerJson.decodeNode("[]"), Left("notAnObject"))
  }

  test("decodeNode: born and clock bounds, negative amounts, invalid node refs") {
    assertEquals(ProducerJson.decodeNode(nodeJson("{}", born = "0")), Left("badNumber"))
    assertEquals(ProducerJson.decodeNode(nodeJson("""{"state":""" + clockJson(t = "0") + """}""")),
      Left("badNumber"))
    assertEquals(ProducerJson.decodeNode(nodeJson("""{"state":""" + clockJson(t = "-1.0") + """}""")),
      Left("badNumber"))
    assertEquals(ProducerJson.decodeNode(nodeJson("""{"state":""" + clockJson(clock = "\"\"") + """}""")),
      Left("badString")) // empty clock key
    assertEquals(ProducerJson.decodeNode(
      nodeJson("""{"state":""" + clockJson(clock = "\"" + ("x" * 259) + "\"") + """}""")),
      Left("badString")) // clock key > 258 code points
    assert(ProducerJson.decodeNode(
      nodeJson("""{"state":""" + clockJson(clock = "\"" + ("x" * 258) + "\"") + """}""")).isRight)
    // Negative amounts:
    assertEquals(ProducerJson.decodeNode(nodeJson(
      s"""{"input":${clockJson(value = """{"kind":"amount","value":-1.0}""")}}""")),
      Left("badNumber"))
    // Invalid node refs:
    assertEquals(ProducerJson.decodeNode(nodeJson(
      s"""{"parent":${clockJson(value = """{"kind":"node","value":"evil:x"}""")}}""")),
      Left("invalidNodeRef"))
    // Non-string node-ref value:
    assertEquals(ProducerJson.decodeNode(nodeJson(
      s"""{"parent":${clockJson(value = """{"kind":"node","value":5}""")}}""")),
      Left("badType"))
    // Flag value must be boolean:
    assertEquals(ProducerJson.decodeNode(nodeJson(
      s"""{"archived":${clockJson(value = """{"kind":"flag","value":1}""")}}""")),
      Left("badType"))
  }

  // ------------------------------------------------------------------ canonical encoding

  test("canonical encoding: sorted keys, compact, exact strings") {
    val minimal = eventOf("e1", EventKind.Create, EventData.Fields(FieldsData(), HistoryLabels.empty), t = 0.5)
    assertEquals(ProducerJson.encodeEvent(minimal),
      """{"data":{},"id":"e1","kind":"create","node":"session:s1","t":0.5}""")
    // Top-level key order for a fully-loaded event: data < id < kind < node < source_ref < t
    // < transcript (code-point sort).
    val full = allKinds.find(_.id.value == "k-toolerr").get
    val encoded = ProducerJson.encodeEvent(full)
    val order = List("\"data\"", "\"id\"", "\"kind\"", "\"node\"", "\"t\":", "\"transcript\"")
      .map(encoded.indexOf)
    assertEquals(order.sorted, order)
    // Node record: born < fields; field keys sorted; clock/value keys sorted; integral clock
    // timestamps render in integer form (ujson canonical number rendering):
    val single = NodeRecord(10.5,
      Map(FieldKey.State -> FieldClock(11.0, "evt-1", FieldValue.Text("failed"))))
    assertEquals(ProducerJson.encodeNode(single),
      """{"born":10.5,"fields":{"state":{"clock":"evt-1","t":11,"value":{"kind":"text","value":"failed"}}}}""")
    // Exact shape of the empty-fields record (nested `fields`, integer-form born):
    assertEquals(ProducerJson.encodeNode(NodeRecord(1.0, Map.empty)),
      """{"born":1,"fields":{}}""")
  }

  test("encoded output is plain JSON: no Java-serialization markers") {
    val encoded = ProducerJson.encodeEvent(allKinds.head) + ProducerJson.encodeNode(
      NodeRecord(1.0, Map(FieldKey.State -> FieldClock(1.0, "c", FieldValue.Text("x")))))
    assert(!encoded.contains("darkforest"))
    assert(!encoded.contains("scala"))
    assert(!encoded.contains("$"))
  }

  test("encode-side numeric guards refuse un-representable values (content-free)") {
    val minimal = eventOf("e1", EventKind.Create, EventData.Fields(FieldsData(), HistoryLabels.empty), t = 0.5)
    intercept[IllegalArgumentException](
      ProducerJson.encodeEvent(minimal.copy(t = Double.NaN)))
    intercept[IllegalArgumentException](
      ProducerJson.encodeEvent(minimal.copy(t = Double.PositiveInfinity)))
    // Integral beyond 2^53-1: ujson would emit integer-form digits the decoder rejects:
    intercept[IllegalArgumentException](
      ProducerJson.encodeEvent(minimal.copy(t = 1e300)))
    intercept[IllegalArgumentException](
      ProducerJson.encodeNode(NodeRecord(Double.PositiveInfinity, Map.empty)))
  }

  // ------------------------------------------------------------------ hygiene

  test("error codes are closed and content-free: producer data never echoed") {
    val marker = "SECRET-MARKER-123"
    // badType on a marked string value:
    val bad = ProducerJson.decodeEvent(
      s"""{"id":"$marker","node":"session:s1","t":1.5,"kind":"heartbeat","data":{"contact":"$marker"}}""")
    assertEquals(bad, Left("badType"))
    // duplicate-key rejection never echoes either key:
    assertEquals(ProducerJson.decodeEvent(
      s"""{"id":"$marker","id":"$marker","node":"session:s1","t":1.5,"kind":"heartbeat","data":{}}"""),
      Left("duplicateKey"))
    // unknown enum member never echoes the member:
    assertEquals(ProducerJson.decodeEvent(
      s"""{"id":"e1","node":"session:s1","t":1.5,"kind":"$marker","data":{}}"""),
      Left("unknownEnum"))
    // Every code the specs can produce is from the closed vocabulary:
    val closed = Set("malformed", "duplicateKey", "depthExceeded", "tooManyItems", "badNumber",
      "unsafeNumber", "badString", "badType", "missingKey", "unexpectedKey", "unknownEnum",
      "notAnArray", "notAnObject", "emptyBatch", "oversizedBatch", "invalidNodeRef")
    val codes = List(
      StrictJson.parse("[x").left.toOption,
      StrictJson.parse("""{"a":1,"a":2}""").left.toOption,
      ProducerJson.decodeEvent("{}").left.toOption,
      ProducerJson.decodeEvent("[]").left.toOption,
      ProducerJson.decodeBatch("[]").left.toOption,
      ProducerJson.decodeBatch("[1]").left.toOption,
      ProducerJson.decodeNode("[]").left.toOption).flatten
    codes.foreach(code => assert(closed.contains(code) || code.startsWith("invalidEvent:"),
      s"unclosed code: $code"))
  }
