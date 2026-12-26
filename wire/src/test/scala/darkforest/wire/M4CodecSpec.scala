package darkforest.wire

import darkforest.core.{ManageAction, ManageJobState, ManageOutcome, MyClaimState}
import darkforest.core.management.{ExplanationRefusal, ExplanationState}

/**
 * Runnable wire tests for the additive M4 family (DRAFT contract:
 * wire/m4-contract.md). Same strictness standard as [[M3CodecSpec]] — exact
 * keys, duplicate rejection (raw + escaped aliases via the StrictJson
 * preflight), bounded identifiers, decimal-string counters — plus the M4
 * pins: no client-supplied actor/grant/enabled, the 32-target wire batch
 * bound, the opaque decimal event-seq shape, the active/archived-only
 * myClaims rows (no deleted disclosures), the per-outcome revision rules,
 * the closed explain-result combinations, the generic Unavailable outcome
 * and the no-disclosure Refused shape. Shared tree: runs under wireJVM AND
 * wireJS. SYNTHETIC fixtures only — no real data anywhere.
 */
final class M4CodecSpec extends munit.FunSuite:

  private val cid = "cmd-m4-7f2b"
  private val conv = "conv-oak-target"
  private val node = "session:7c1f"
  private val ws = "oak"

  private def target(id: String = conv, rev: String = "7"): String =
    s"""{"conversationId":"$id","observedRev":"$rev"}"""

  private def manageJson(targets: String, action: String = "archive", id: String = cid): String =
    s"""{"v":1,"type":"m4.manage","commandId":"$id","action":"$action","targets":$targets}"""

  private def esc(seq: String): String = "\\" + seq // a literal \uXXXX in the JSON text

  // ------------------------------------------------------------------ routing

  test("routesToM4 accepts only top-level m4.* type keys") {
    assert(M4Codec.routesToM4("""{"v":1,"type":"m4.manage","commandId":"c","action":"archive","targets":[]}"""))
    assert(M4Codec.routesToM4("""{ "v" : 1 , "type" : "m4.explainStatus" }"""))
    assert(!M4Codec.routesToM4("""{"v":1,"type":"watch"}"""))
    assert(!M4Codec.routesToM4("""{"v":1,"type":"m3.plant","commandId":"c"}"""))
    // An m4. substring inside a payload must never misroute another frame.
    assert(!M4Codec.routesToM4("""{"v":1,"type":"patch","operations":[{"op":"upsert","node":{"id":"m4.manage"}}]}"""))
    // Malformed text is not M4 (it fails the respective decoder).
    assert(!M4Codec.routesToM4("not json"))
    assert(!M4Codec.routesToM4("""{"v":1}"""))
    // Routing is exclusive per family: every other decoder rejects m4 frames.
    val frame = M4Codec.encodeClient(M4ClientFrame.ManageStatus(cid))
    assert(WireCodec.decodeServer(frame).isLeft)
    assert(M2Codec.decodeServer(frame).isLeft)
    assert(M3Codec.decodeServer(frame).isLeft)
    assert(M4Codec.decodeClient(frame).isRight)
  }

  // ------------------------------------------------------------------ client frames

  test("all five client frames round-trip") {
    val manage = M4ClientFrame.Manage(cid, ManageAction.Archive,
      List(M4Target(conv, Counter.of("7").get), M4Target("conv-oak-second", Counter.of("0").get)))
    assertEquals(M4Codec.decodeClient(M4Codec.encodeClient(manage)), Right(manage))
    val delete = M4ClientFrame.Manage(cid, ManageAction.Delete, List(M4Target(conv, Counter.of("9223372036854775807").get)))
    assertEquals(M4Codec.decodeClient(M4Codec.encodeClient(delete)), Right(delete))
    val status = M4ClientFrame.ManageStatus(cid)
    assertEquals(M4Codec.decodeClient(M4Codec.encodeClient(status)), Right(status))
    val claims = M4ClientFrame.MyClaims(Some(conv), 100, Some("corr-1"))
    assertEquals(M4Codec.decodeClient(M4Codec.encodeClient(claims)), Right(claims))
    val claimsBare = M4ClientFrame.MyClaims(None, 1, None)
    assertEquals(M4Codec.decodeClient(M4Codec.encodeClient(claimsBare)), Right(claimsBare))
    val explain = M4ClientFrame.Explain(cid, conv, node, "17")
    assertEquals(M4Codec.decodeClient(M4Codec.encodeClient(explain)), Right(explain))
    val explainStatus = M4ClientFrame.ExplainStatus(cid)
    assertEquals(M4Codec.decodeClient(M4Codec.encodeClient(explainStatus)), Right(explainStatus))
  }

  test("manage never accepts a supplied actor, grant or enabled key") {
    // All three facts are SERVER-supplied; any such client key is refused.
    assert(M4Codec.decodeClient(manageJson(s"[$target()]").replace("\"commandId\"", "\"actor\":\"ana\",\"commandId\"")).isLeft)
    assert(M4Codec.decodeClient(manageJson(s"[$target()]").replace("\"action\"", "\"grant\":\"manage\",\"action\"")).isLeft)
    assert(M4Codec.decodeClient(manageJson(s"[$target()]").replace("\"action\"", "\"enabled\":true,\"action\"")).isLeft)
    assert(M4Codec.decodeClient(manageJson(s"[$target()]").replace("\"targets\"", "\"extra\":1,\"targets\"")).isLeft)
  }

  test("manage enforces the 32-target wire bound, uniqueness and shape") {
    // Empty batch refused.
    assert(M4Codec.decodeClient(manageJson("[]")).isLeft)
    // 33 targets refused (wire bound; the core bound stays 1000 server-side).
    val many = (1 to 33).map(i => target(s"conv-oak-$i")).mkString("[", ",", "]")
    assert(M4Codec.decodeClient(manageJson(many)).isLeft)
    // Exactly 32 targets accepted.
    val exactly = (1 to 32).map(i => target(s"conv-oak-$i")).mkString("[", ",", "]")
    assert(M4Codec.decodeClient(manageJson(exactly)).isRight)
    // Duplicate conversation id refused (ambiguous batch input never reaches the store).
    val dup = s"[${target()},${target()}]"
    assert(M4Codec.decodeClient(manageJson(dup)).isLeft)
    // A target with an extra key or a non-object entry refused.
    assert(M4Codec.decodeClient(manageJson("""[{"conversationId":"conv-oak-target","observedRev":"7","owner":"ana"}]""")).isLeft)
    assert(M4Codec.decodeClient(manageJson("""["conv-oak-target"]""")).isLeft)
    // Missing keys and wrong action vocabulary.
    assert(M4Codec.decodeClient("""{"v":1,"type":"m4.manage","commandId":"c","action":"archive"}""").isLeft)
    assert(M4Codec.decodeClient(manageJson(s"[$target()]", action = "remove")).isLeft)
  }

  test("revisions are exact decimal strings, never JSON numbers") {
    // A JSON number (any form) is refused — JavaScript loses precision above 2^53.
    assert(M4Codec.decodeClient(manageJson("""[{"conversationId":"conv-oak-target","observedRev":7}]""")).isLeft)
    assert(M4Codec.decodeClient(manageJson("""[{"conversationId":"conv-oak-target","observedRev":7.0}]""")).isLeft)
    // Canonical decimal strings only: negatives, floats, leading zeros and
    // values above the 64-bit range are all refused; "0" is the exact floor.
    assert(M4Codec.decodeClient(manageJson(s"[${target(rev = "-1")}]")).isLeft)
    assert(M4Codec.decodeClient(manageJson(s"[${target(rev = "1.5")}]")).isLeft)
    assert(M4Codec.decodeClient(manageJson(s"[${target(rev = "07")}]")).isLeft)
    assert(M4Codec.decodeClient(manageJson(s"[${target(rev = "99999999999999999999")}]")).isLeft)
    assert(M4Codec.decodeClient(manageJson(s"[${target(rev = "9223372036854775807")}]")).isRight)
    assert(M4Codec.decodeClient(manageJson(s"[${target(rev = "0")}]")).isRight)
  }

  test("identifiers use the strict node/conversation shapes") {
    // Spaces / control characters / alien ids refused in every id position.
    assert(M4Codec.decodeClient(manageJson("""[{"conversationId":"conv oak","observedRev":"7"}]""")).isLeft)
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.explain","commandId":"$cid","conversationId":"$conv","nodeId":"no de","eventSeq":"17"}""").isLeft)
    // The three exceptional producer prefixes keep the extended shape.
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.explain","commandId":"$cid","conversationId":"$conv","nodeId":"agent:worker-1","eventSeq":"17"}""").isRight)
    val longId = "c" * (M4Protocol.Limits.MaxCommandId + 1)
    assert(M4Codec.decodeClient(manageJson(s"[$target()]", id = longId)).isLeft)
  }

  test("eventSeq is the opaque decimal node_events.seq shape only") {
    def explainJson(seq: String): String =
      s"""{"v":1,"type":"m4.explain","commandId":"$cid","conversationId":"$conv","nodeId":"$node","eventSeq":$seq}"""
    // Raw producer ids, leading zeros, empties, 19+ digits and numbers refused.
    assert(M4Codec.decodeClient(explainJson("\"evt_123\"")).isLeft)
    assert(M4Codec.decodeClient(explainJson("\"0\"")).isLeft)
    assert(M4Codec.decodeClient(explainJson("\"017\"")).isLeft)
    assert(M4Codec.decodeClient(explainJson("\"\"")).isLeft)
    assert(M4Codec.decodeClient(explainJson("\"1234567890123456789\"")).isLeft)
    assert(M4Codec.decodeClient(explainJson("17")).isLeft)
    // The exact ceiling (18 digits) and plain decimals accepted.
    assert(M4Codec.decodeClient(explainJson("\"1\"")).isRight)
    assert(M4Codec.decodeClient(explainJson("\"123456789012345678\"")).isRight)
  }

  test("myClaims limit is 1..100 in integer literal form") {
    def claimsJson(limit: String, extra: String = ""): String =
      s"""{"v":1,"type":"m4.myClaims","limit":$limit$extra}"""
    assert(M4Codec.decodeClient(claimsJson("0")).isLeft)
    assert(M4Codec.decodeClient(claimsJson("101")).isLeft)
    assert(M4Codec.decodeClient(claimsJson("1.0")).isLeft) // float form refused
    assert(M4Codec.decodeClient(claimsJson("\"50\"")).isLeft) // string form refused
    assert(M4Codec.decodeClient(claimsJson("1")).isRight)
    assert(M4Codec.decodeClient(claimsJson("100")).isRight)
    // Optional keys: absent, null and populated all accepted; unknown refused.
    assert(M4Codec.decodeClient(claimsJson("5", s""","afterConversationId":"$conv","correlation":"corr-1"""")).isRight)
    assert(M4Codec.decodeClient(claimsJson("5", ""","afterConversationId":null,"correlation":null""")).isRight)
    assert(M4Codec.decodeClient(claimsJson("5", ""","actor":"ana"""")).isLeft)
    val longCorr = "x" * (M4Protocol.Limits.MaxCorrelation + 1)
    assert(M4Codec.decodeClient(claimsJson("5", s""","correlation":"$longCorr"""")).isLeft)
  }

  // ------------------------------------------------------------------ server frames

  test("capabilities announce enabled and per-grant state, booleans only") {
    val caps = M4ServerFrame.Capabilities(M4Capabilities(manageEnabled = true, manageGranted = true, explainEnabled = false))
    assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(caps)), Right(caps))
    assert(M4Codec.decodeServer(
      """{"v":1,"type":"m4.capabilities","manageEnabled":true,"manageGranted":"yes","explainEnabled":false}""").isLeft)
    assert(M4Codec.decodeServer(
      """{"v":1,"type":"m4.capabilities","manageEnabled":true,"manageGranted":true}""").isLeft)
    assert(M4Codec.decodeServer(
      """{"v":1,"type":"m4.capabilities","manageEnabled":true,"manageGranted":true,"explainEnabled":false,"grant":"manage"}""").isLeft)
  }

  test("manageResult round-trips every outcome with exact revision rules") {
    val withRev = List(ManageOutcome.Accepted(7L), ManageOutcome.Noop(8L), ManageOutcome.NotOwner(9L),
      ManageOutcome.Conflict(10L), ManageOutcome.Ineligible(11L))
    for outcome <- withRev do
      val frame = M4ServerFrame.ManageResult(cid, ManageAction.Archive, false,
        List(M4TargetResult(conv, outcome, Some(ManageJobState.Queued))))
      assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(frame)), Right(frame))
    // Outcomes without a revision: Unavailable / Blocked carry NO revision key.
    for outcome <- List(ManageOutcome.Unavailable, ManageOutcome.Blocked) do
      val frame = M4ServerFrame.ManageResult(cid, ManageAction.Delete, true,
        List(M4TargetResult(conv, outcome, None)))
      assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(frame)), Right(frame))
      // A revision riding along with those outcomes is refused (no leak).
      val key = ManageOutcome.wireKey(outcome)
      assert(M4Codec.decodeServer(
        s"""{"v":1,"type":"m4.manageResult","commandId":"$cid","action":"archive","replayed":false,""" +
        s""""results":[{"conversationId":"$conv","outcome":"$key","revision":"7"}]}""").isLeft)
    // The reverse: a rev-carrying outcome WITHOUT its revision is refused.
    for key <- List("accepted", "noop", "notOwner", "conflict", "ineligible") do
      assert(M4Codec.decodeServer(
        s"""{"v":1,"type":"m4.manageResult","commandId":"$cid","action":"archive","replayed":false,""" +
        s""""results":[{"conversationId":"$conv","outcome":"$key"}]}""").isLeft)
    // Unknown outcome / job-state keys refused; order preserved across results.
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.manageResult","commandId":"$cid","action":"archive","replayed":false,""" +
      s""""results":[{"conversationId":"$conv","outcome":"denied","revision":"7"}]}""").isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.manageResult","commandId":"$cid","action":"archive","replayed":false,""" +
      s""""results":[{"conversationId":"$conv","outcome":"accepted","revision":"7","jobState":"running"}]}""").isLeft)
    val ordered = M4ServerFrame.ManageResult(cid, ManageAction.Archive, false, List(
      M4TargetResult("conv-a", ManageOutcome.Accepted(1L), Some(ManageJobState.Queued)),
      M4TargetResult("conv-b", ManageOutcome.Unavailable, None),
      M4TargetResult("conv-c", ManageOutcome.Conflict(2L), None)))
    assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(ordered)), Right(ordered))
    // More than 32 results refused (the wire frame bound).
    val many = (1 to 33).map(i => s"""{"conversationId":"conv-oak-$i","outcome":"accepted","revision":"1"}""")
      .mkString("[", ",", "]")
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.manageResult","commandId":"$cid","action":"archive","replayed":false,"results":$many}""").isLeft)
  }

  test("claims pages carry active/archived rows only — never deleted, never an owner") {
    val page = M4ServerFrame.Claims(Some("corr-1"), List(
      M4ClaimRow(conv, ws, Counter.of("7").get, MyClaimState.Active),
      M4ClaimRow("conv-oak-second", ws, Counter.of("8").get, MyClaimState.Archived)))
    assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(page)), Right(page))
    val bare = M4ServerFrame.Claims(None, Nil)
    assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(bare)), Right(bare))
    // "deleted" is NOT a wire state: a deleted disclosure is refused by construction.
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.claims","claims":[{"conversationId":"$conv","workspace":"$ws","claimRev":"7","state":"deleted"}]}""").isLeft)
    // An owner key is refused: the page is self-only by construction.
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.claims","claims":[{"conversationId":"$conv","workspace":"$ws","claimRev":"7","state":"active","owner":"ana"}]}""").isLeft)
    // More than 100 rows refused; a JSON-number claimRev refused.
    val many = (1 to 101).map(i => s"""{"conversationId":"conv-oak-$i","workspace":"$ws","claimRev":"1","state":"active"}""")
      .mkString("[", ",", "]")
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.claims","claims":$many}""").isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.claims","claims":[{"conversationId":"$conv","workspace":"$ws","claimRev":7,"state":"active"}]}""").isLeft)
  }

  test("explainResult enforces the closed outcome combinations") {
    val report = """{"summary":"synthetic note","warnings":["w1"],"evidence":[{"eventSeq":"17","excerpt":"bounded excerpt"}]}"""
    // Reserved + pending (no report) and Reserved + ready (with report) accepted.
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"reserved","replayed":false,"state":"pending"}""").isRight)
    val ready = M4ServerFrame.ExplainResult(cid, M4ExplainOutcome.Reserved, replayed = true,
      state = Some(ExplanationState.Ready), refusal = None,
      report = Some(M4ExplainReport("synthetic note", List("w1"), List(M4EvidenceItem("17", "bounded excerpt")))))
    assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(ready)), Right(ready))
    // Reserved without state, ready without report, report on a non-ready state: refused.
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"reserved","replayed":false}""").isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"reserved","replayed":false,"state":"ready"}""").isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"reserved","replayed":false,"state":"pending","report":$report}""").isLeft)
    // Refused carries the closed refusal vocabulary and NOTHING else.
    for refusal <- ExplanationRefusal.values do
      val frame = M4ServerFrame.ExplainResult(cid, M4ExplainOutcome.Refused, replayed = false,
        state = None, refusal = Some(refusal), report = None)
      assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(frame)), Right(frame))
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"refused","replayed":false,"refusal":"notAFailure"}""").isRight)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"refused","replayed":false,"refusal":"mystery"}""").isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"refused","replayed":false,"refusal":"disabled","state":"pending"}""").isLeft)
    // Unavailable is GENERIC: no state, no refusal, no report may ride along.
    val generic = M4ServerFrame.ExplainResult(cid, M4ExplainOutcome.Unavailable, false, None, None, None)
    assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(generic)), Right(generic))
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"unavailable","replayed":false,"state":"failed"}""").isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"unavailable","replayed":false,"refusal":"unauthorized"}""").isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"unavailable","replayed":false,"report":$report}""").isLeft)
  }

  test("ready reports are bounded piecewise and in total") {
    def reportJson(summary: String, warnings: String, evidence: String): String =
      s"""{"v":1,"type":"m4.explainResult","commandId":"$cid","outcome":"reserved","replayed":false,"state":"ready",""" +
      s""""report":{"summary":$summary,"warnings":$warnings,"evidence":$evidence}}"""
    val okEvidence = """[{"eventSeq":"17","excerpt":"bounded excerpt"}]"""
    assert(M4Codec.decodeServer(reportJson("\"s\"", """["w1"]""", okEvidence)).isRight)
    // Over-cap summary / too many warnings / over-long warning / over-cap excerpt refused.
    val longSummary = "\"" + ("s" * (M4Protocol.Limits.MaxSummaryChars + 1)) + "\""
    assert(M4Codec.decodeServer(reportJson(longSummary, "[]", "[]")).isLeft)
    val manyWarnings = (1 to (M4Protocol.Limits.MaxWarnings + 1)).map(i => s""""w$i"""").mkString("[", ",", "]")
    assert(M4Codec.decodeServer(reportJson("\"s\"", manyWarnings, "[]")).isLeft)
    val longWarning = "\"" + ("w" * (M4Protocol.Limits.MaxWarningChars + 1)) + "\""
    assert(M4Codec.decodeServer(reportJson("\"s\"", s"[$longWarning]", "[]")).isLeft)
    val longExcerpt = "\"" + ("e" * (M4Protocol.Limits.MaxEvidenceChars + 1)) + "\""
    assert(M4Codec.decodeServer(reportJson("\"s\"", "[]", s"""[{"eventSeq":"17","excerpt":$longExcerpt}]""")).isLeft)
    // Individually-bounded pieces can still overflow the TOTAL cap: refused,
    // never truncated. Summary at its own cap + 16 max-size warnings
    // (4096 + 16×4096 = 69632 > the 65536 total cap), every piece legal.
    val summaryAtCap = "\"" + ("s" * M4Protocol.Limits.MaxSummaryChars) + "\""
    val warningAtCap = "\"" + ("w" * M4Protocol.Limits.MaxWarningChars) + "\""
    val warningsAtCap = List.fill(16)(warningAtCap).mkString("[", ",", "]")
    assert(M4Codec.decodeServer(reportJson(summaryAtCap, warningsAtCap, "[]")).isLeft)
    // A raw producer id inside evidence is refused (opaque seq shape only).
    assert(M4Codec.decodeServer(reportJson("\"s\"", "[]", """[{"eventSeq":"evt_9","excerpt":"x"}]""")).isLeft)
    // An extra key inside a report entry is refused.
    assert(M4Codec.decodeServer(reportJson("\"s\"", "[]",
      """[{"eventSeq":"17","excerpt":"x","producer":"p"}]""")).isLeft)
  }

  test("refused is exactly commandId + code (no data leakage) and round-trips") {
    for code <- M4RejectionCode.values do
      val frame = M4ServerFrame.Refused(cid, code)
      assertEquals(M4Codec.decodeServer(M4Codec.encodeServer(frame)), Right(frame))
    // Any extra key (targets/revisions/owner/reason/...) is refused.
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.refused","commandId":"$cid","code":"unavailable","revision":"7"}""").isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.refused","commandId":"$cid","code":"unavailable","reason":"denied"}""").isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.refused","commandId":"$cid","code":"forbidden"}""").isLeft)
  }

  // ------------------------------------------------------------------ strict preflight

  test("escaped alias duplicate keys are refused (StrictJson preflight)") {
    // "command\u0049d" DECODES to "commandId": the escape must not hide a duplicate.
    val alias = "command" + esc("u0049d")
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.manageStatus","commandId":"$cid","$alias":"$cid"}""").isLeft)
    // Nested duplicates (inside a target / a claim row) are refused too.
    assert(M4Codec.decodeClient(manageJson(
      """[{"conversationId":"conv-oak-target","conversationId":"conv-oak-target","observedRev":"7"}]""")).isLeft)
    assert(M4Codec.decodeServer(
      s"""{"v":1,"type":"m4.claims","claims":[{"conversationId":"$conv","workspace":"$ws","claimRev":"7","claimRev":"7","state":"active"}]}""").isLeft)
  }

  test("surrogates, NUL and raw control characters are refused") {
    // Lone high surrogate escape (decoded by the JSON parser, refused there).
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.explain","commandId":"$cid","conversationId":"$conv","nodeId":"$node","eventSeq":"1""" +
      esc("ud800") + s"""7"}""").isLeft)
    // Embedded NUL escape.
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.manageStatus","commandId":"a""" + esc("u0000") + s"""b"}""").isLeft)
    // RAW control character: a literal tab byte INSIDE the string literal
    // (non-triple-quoted source string so the tab is a real control char).
    assert(M4Codec.decodeClient(
      "{\"v\":1,\"type\":\"m4.manageStatus\",\"commandId\":\"" + cid + "\t" + "\"}" ).isLeft)
  }

  test("version is the integer literal 1 exactly (not 1.0, not a string, not missing)") {
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.manageStatus","commandId":"$cid"}""").isRight)
    assert(M4Codec.decodeClient(
      s"""{"v":1.0,"type":"m4.manageStatus","commandId":"$cid"}""").isLeft)
    assert(M4Codec.decodeClient(
      s"""{"v":2,"type":"m4.manageStatus","commandId":"$cid"}""").isLeft)
    assert(M4Codec.decodeClient(
      s"""{"v":"1","type":"m4.manageStatus","commandId":"$cid"}""").isLeft)
    assert(M4Codec.decodeClient(
      s"""{"type":"m4.manageStatus","commandId":"$cid"}""").isLeft)
  }

  test("deep nesting, malformed JSON and trailing content are refused") {
    // Nesting deeper than StrictJson.MaxDepth (32) — before any value exists.
    val deep = "[" * 40 + "]" * 40
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.manageStatus","commandId":"$cid","deep":$deep}""").isLeft)
    // Malformed / truncated / trailing content / trailing comma.
    assert(M4Codec.decodeClient(s"""{"v":1,"type":"m4.manageStatus","commandId":"$cid"""").isLeft)
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.manageStatus","commandId":"$cid"} garbage""").isLeft)
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.manageStatus","commandId":"$cid",}""").isLeft)
    // A malformed number form is refused (never silently accepted).
    assert(M4Codec.decodeClient(
      s"""{"v":1,"type":"m4.myClaims","limit":1.}""").isLeft)
  }

  test("missing keys never throw (every decoder answers a closed WireError)") {
    assert(M4Codec.decodeClient("""{"v":1,"type":"m4.manage"}"""").isLeft)
    assert(M4Codec.decodeClient("""{"v":1,"type":"m4.myClaims"}"""").isLeft)
    assert(M4Codec.decodeClient("""{"v":1,"type":"m4.explain"}"""").isLeft)
    assert(M4Codec.decodeServer("""{"v":1,"type":"m4.capabilities"}"""").isLeft)
    assert(M4Codec.decodeServer("""{"v":1,"type":"m4.manageResult"}"""").isLeft)
    assert(M4Codec.decodeServer("""{"v":1,"type":"m4.claims"}"""").isLeft)
    assert(M4Codec.decodeServer("""{"v":1,"type":"m4.explainResult"}"""").isLeft)
    assert(M4Codec.decodeServer("""{"v":1,"type":"m4.refused"}"""").isLeft)
    assert(M4Codec.decodeClient("""{"v":1,"type":"m4.unknown"}"""").isLeft)
    assert(M4Codec.decodeServer("""{"v":1,"type":"m4.unknown"}"""").isLeft)
  }

  // ------------------------------------------------------------------ typed exhaustiveness

  test("outcome and rejection vocabularies are closed and exhaustive") {
    // Every ADT case maps to its wire key and back (a new case fails the match).
    assertEquals(M4ExplainOutcome.values.map(M4ExplainOutcome.wireKey).toSet,
      Set("reserved", "refused", "unavailable"))
    assertEquals(M4ExplainOutcome.values.toList.flatMap(o => M4ExplainOutcome.fromWire(M4ExplainOutcome.wireKey(o))),
      M4ExplainOutcome.values.toList)
    assertEquals(M4RejectionCode.values.map(M4RejectionCode.wireKey).toSet,
      Set("unavailable", "commandIdReuse", "disabled"))
    assertEquals(M4RejectionCode.values.toList.flatMap(c => M4RejectionCode.fromWire(M4RejectionCode.wireKey(c))),
      M4RejectionCode.values.toList)
    // The core shared vocabularies are the wire vocabularies (no wire-side
    // copies). NOTE: a parameterized enum (ManageOutcome carries a revision
    // in some cases) has NO auto-generated `.values` — the exhaustive list
    // below plus the core's exhaustive wireKey match are the pins.
    val allOutcomes = List(ManageOutcome.Accepted(1L), ManageOutcome.Noop(1L),
      ManageOutcome.Unavailable, ManageOutcome.NotOwner(1L), ManageOutcome.Conflict(1L),
      ManageOutcome.Blocked, ManageOutcome.Ineligible(1L))
    assertEquals(allOutcomes.map(ManageOutcome.wireKey).toSet,
      Set("accepted", "noop", "unavailable", "notOwner", "conflict", "blocked", "ineligible"))
    assertEquals(ManageJobState.values.map(ManageJobState.wireKey).toSet,
      Set("queued", "dispatched", "uncertain", "applied", "cancelled"))
    assertEquals(MyClaimState.values.map(MyClaimState.wireKey).toSet, Set("active", "archived"))
    assertEquals(ExplanationState.values.map(ExplanationState.wireKey).toSet,
      Set("pending", "dispatched", "ready", "failed"))
    assertEquals(ExplanationRefusal.values.map(ExplanationRefusal.wireKey).toSet,
      Set("disabled", "unauthorized", "conversationUnavailable", "eventNotFound", "eventMismatch", "notAFailure"))
  }