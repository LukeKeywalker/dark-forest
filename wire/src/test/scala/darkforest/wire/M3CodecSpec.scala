package darkforest.wire

/**
 * Runnable wire tests for the additive M3 family (browser/m3-contract.md,
 * FROZEN). Same strictness standard as [[WireSpec]] / [[M2WireSpec]]: exact
 * keys, duplicate rejection, bounded identifiers — plus the M3-specific pins:
 * no client-supplied actor/uuid, canonical `canvas:<uuid>` in EVERY phase,
 * the no-disclosure Rejected shape and the closed phase/code vocabularies.
 * Shared tree: runs under wireJVM AND wireJS.
 */
final class M3CodecSpec extends munit.FunSuite:

  private val cid = "cmd-7-3f2b"
  private val canvas = "canvas:6f9c1b2e-3a4d-4e5f-8a7b-9c0d1e2f3a4b"

  // ------------------------------------------------------------------ routing

  test("routesToM3 accepts only top-level m3.* type keys") {
    assert(M3Codec.routesToM3("""{"v":1,"type":"m3.plant","commandId":"c","workspace":"oak","profile":"scout"}"""))
    assert(M3Codec.routesToM3("""{ "v" : 1 , "type" : "m3.status" }"""))
    assert(!M3Codec.routesToM3("""{"v":1,"type":"watch"}"""))
    assert(!M3Codec.routesToM3("""{"v":1,"type":"m2.watch","subId":"s"}"""))
    // An m3. substring inside a payload must never misroute another frame.
    assert(!M3Codec.routesToM3("""{"v":1,"type":"patch","operations":[{"op":"upsert","node":{"id":"m3.plant"}}]}"""))
    // Malformed text is not M3 (it fails the respective decoder).
    assert(!M3Codec.routesToM3("not json"))
    assert(!M3Codec.routesToM3("""{"v":1}"""))
    // Routing is exclusive per family: M1/M2 decoders reject m3 frames by design.
    assert(WireCodec.decodeServer(M3Codec.encodeServer(
      M3ServerFrame.Rejected(cid, M3RejectionCode.Unavailable))).isLeft)
    assert(M2Codec.decodeServer(M3Codec.encodeServer(
      M3ServerFrame.Rejected(cid, M3RejectionCode.Unavailable))).isLeft)
  }

  // ------------------------------------------------------------------ client frames

  test("m3.plant and m3.status round-trip") {
    val plant = M3ClientFrame.Plant(cid, "oak", "gardener")
    assertEquals(M3Codec.decodeClient(M3Codec.encodeClient(plant)), Right(plant))
    val status = M3ClientFrame.Status(cid)
    assertEquals(M3Codec.decodeClient(M3Codec.encodeClient(status)), Right(status))
  }

  test("m3.plant never accepts a supplied actor or uuid (closed key set)") {
    // Both facts are SERVER-supplied; a client field with either name is refused.
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout","actor":"ana"}""").isLeft)
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout","uuid":"$canvas"}""").isLeft)
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout","extra":1}""").isLeft)
  }

  test("m3 client frames enforce bounds, charsets and duplicate keys") {
    val longId = "c" * (M3Protocol.Limits.MaxCommandId + 1)
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$longId","workspace":"oak","profile":"scout"}""").isLeft)
    val longWs = "w" * (M3Protocol.Limits.MaxWorkspace + 1)
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"$longWs","profile":"scout"}""").isLeft)
    // Workspace charset: identifiers only (no spaces / control characters).
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"o ak","profile":"scout"}""").isLeft)
    val longProfile = "p" * (M3Protocol.Limits.MaxProfile + 1)
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"$longProfile"}""").isLeft)
    // Duplicate keys are refused (raw-text scan before parse).
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","commandId":"$cid","workspace":"oak","profile":"scout"}""").isLeft)
    // Missing keys and wrong version.
    assert(M3Codec.decodeClient("""{"v":1,"type":"m3.plant","commandId":"c","workspace":"oak"}""").isLeft)
    assert(M3Codec.decodeClient("""{"v":2,"type":"m3.plant","commandId":"c","workspace":"oak","profile":"scout"}""").isLeft)
    assert(M3Codec.decodeClient("""{"v":1,"type":"m3.unknown","commandId":"c"}""").isLeft)
  }

  // ------------------------------------------------------------------ server frames

  test("m3.choices round-trips empty and populated, bounded") {
    val empty = M3ServerFrame.Choices(Nil)
    assertEquals(M3Codec.decodeServer(M3Codec.encodeServer(empty)), Right(empty))
    val full = M3ServerFrame.Choices(List(M3Choice("oak", "gardener"), M3Choice("oak", "scout")))
    assertEquals(M3Codec.decodeServer(M3Codec.encodeServer(full)), Right(full))
    // > MaxChoices entries refused; a choice with an extra key refused.
    val tooMany = (1 to (M3Protocol.Limits.MaxChoices + 1)).map(i =>
      s"""{"workspace":"oak","profile":"p$i"}""").mkString("[", ",", "]")
    assert(M3Codec.decodeServer(s"""{"v":1,"type":"m3.choices","choices":$tooMany}""").isLeft)
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.choices","choices":[{"workspace":"oak","profile":"scout","uuid":"x"}]}""").isLeft)
  }

  test("m3.result round-trips every phase with canonical canvas id and replay flag") {
    for phase <- List(M3Phase.Pending, M3Phase.Confirmed, M3Phase.Failed, M3Phase.Uncertain) do
      val reason = if M3Phase.isTerminal(phase) then Some("accessRevoked") else None
      val frame = M3ServerFrame.Result(cid, phase, canvas, "oak", "gardener", reason, replayed = phase == M3Phase.Pending)
      assertEquals(M3Codec.decodeServer(M3Codec.encodeServer(frame)), Right(frame))
    // reason = null is a valid (key present) shape.
    val noReason = M3ServerFrame.Result(cid, M3Phase.Confirmed, canvas, "oak", "scout", None, replayed = false)
    assertEquals(M3Codec.decodeServer(M3Codec.encodeServer(noReason)), Right(noReason))
  }

  test("m3.result refuses non-canonical canvas ids, bad phases and unbounded reasons") {
    def resultJson(phase: String, canvasId: String, reason: String): String =
      s"""{"v":1,"type":"m3.result","commandId":"$cid","phase":"$phase","canvasId":"$canvasId",""" +
      s""""workspace":"oak","profile":"scout","reason":$reason,"replayed":false}"""
    // Every phase must carry the canonical shape; uppercase / short / alien ids refused.
    assert(M3Codec.decodeServer(resultJson("confirmed", canvas, "null")).isRight)
    assert(M3Codec.decodeServer(resultJson("confirmed", canvas.toUpperCase, "null")).isLeft)
    assert(M3Codec.decodeServer(resultJson("confirmed", "canvas:6f9c1b2e-3a4d-4e5f-8a7b", "null")).isLeft)
    assert(M3Codec.decodeServer(resultJson("confirmed", "conv-oak-target", "null")).isLeft)
    assert(M3Codec.decodeServer(resultJson("confirmed", "session:6f9c1b2e-3a4d-4e5f-8a7b-9c0d1e2f3a4b", "null")).isLeft)
    // Closed phase vocabulary.
    assert(M3Codec.decodeServer(resultJson("growing", canvas, "null")).isLeft)
    // reason bounds.
    val longReason = "\"" + ("r" * (M3Protocol.Limits.MaxReason + 1)) + "\""
    assert(M3Codec.decodeServer(resultJson("failed", canvas, longReason)).isLeft)
    assert(M3Codec.decodeServer(resultJson("failed", canvas, "\"ok\"")).isRight)
    // replayed must be a boolean; missing keys refused; duplicate keys refused.
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.result","commandId":"$cid","phase":"pending","canvasId":"$canvas",""" +
      s""""workspace":"oak","profile":"scout","reason":null,"replayed":"false"}""").isLeft)
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.result","commandId":"$cid","phase":"pending","canvasId":"$canvas",""" +
      s""""workspace":"oak","profile":"scout","replayed":false}""").isLeft) // reason missing
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.result","commandId":"$cid","commandId":"$cid","phase":"pending","canvasId":"$canvas",""" +
      s""""workspace":"oak","profile":"scout","reason":null,"replayed":false}""").isLeft)
  }

  test("m3.rejected is exactly commandId + code (no data leakage) and round-trips") {
    for code <- List(M3RejectionCode.Unavailable, M3RejectionCode.CommandIdReuse) do
      val frame = M3ServerFrame.Rejected(cid, code)
      assertEquals(M3Codec.decodeServer(M3Codec.encodeServer(frame)), Right(frame))
    // Any extra key (workspace/profile/uuid/reason/...) is refused: the shape
    // carries NO disclosure beyond the closed code.
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.rejected","commandId":"$cid","code":"unavailable","workspace":"oak"}""").isLeft)
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.rejected","commandId":"$cid","code":"unavailable","reason":"denied"}""").isLeft)
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.rejected","commandId":"$cid","code":"forbidden"}""").isLeft)
    assert(M3Codec.decodeClient(M3Codec.encodeClient(M3ClientFrame.Status(cid))).isRight)
  }

  // ------------------------------------------------------------------ strict preflight (M3-G-R1)

  /** A literal `\` + `uXXXX` escape sequence in the JSON TEXT (the Scala
   *  lexer would otherwise decode `\uXXXX` in the source itself). */
  private def esc(seq: String): String = "\\" + seq

  test("escaped alias duplicate keys are refused (StrictJson preflight)") {
    // "prof\u0069le" DECODES to "profile": the escape must not hide a duplicate.
    val alias = "prof" + esc("u0069le")
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout","$alias":"x"}""").isLeft)
    // Nested duplicates (inside a choices entry) are refused too.
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.choices","choices":[{"workspace":"oak","workspace":"oak","profile":"scout"}]}""").isLeft)
  }

  test("surrogates, NUL and raw control characters are refused") {
    // Lone high surrogate escape (decoded by the JSON parser, refused there).
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"sc""" +
      esc("ud800") + s"""out"}""").isLeft)
    // Embedded NUL escape.
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"a""" + esc("u0000") + s"""b","workspace":"oak","profile":"scout"}""").isLeft)
    // RAW control character: a literal tab byte inside the string literal
    // (non-triple-quoted source string so the tab is a real control char).
    assert(M3Codec.decodeClient(
      "{\"v\":1,\"type\":\"m3.plant\",\"commandId\":\"" + cid + "\",\"workspace\":\"o" + "\t" + "ak\",\"profile\":\"scout\"}").isLeft)
  }

  test("version is the integer literal 1 exactly (not 1.0, not out of range)") {
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout"}""").isRight)
    assert(M3Codec.decodeClient(
      s"""{"v":1.0,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout"}""").isLeft)
    assert(M3Codec.decodeClient(
      s"""{"v":2,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout"}""").isLeft)
    assert(M3Codec.decodeClient(
      s"""{"v":"1","type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout"}""").isLeft)
    assert(M3Codec.decodeClient(
      s"""{"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout"}""").isLeft)
  }

  test("deep nesting, malformed JSON and trailing content are refused") {
    // Nesting deeper than StrictJson.MaxDepth (32) — before any ujson value exists.
    val deep = "[" * 40 + "]" * 40
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout","deep":$deep}""").isLeft)
    // Malformed / truncated / trailing content.
    assert(M3Codec.decodeClient(s"""{"v":1,"type":"m3.plant","commandId":"$cid"""").isLeft)
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.status","commandId":"$cid"} garbage""").isLeft)
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.status","commandId":"$cid",}""").isLeft)
    // A malformed number form is refused (never silently accepted).
    assert(M3Codec.decodeClient(
      s"""{"v":1,"type":"m3.plant","commandId":"$cid","workspace":"oak","profile":"scout","n":1.}""").isLeft)
  }

  test("missing keys never throw (WireCodec.exact is total)") {
    // Every frame decoder answers a closed WireError for a missing key.
    assert(M3Codec.decodeServer("""{"v":1,"type":"m3.choices"}""" ).isLeft)
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.result","commandId":"$cid","phase":"pending"}""" ).isLeft)
    assert(M3Codec.decodeServer(
      s"""{"v":1,"type":"m3.rejected"}""" ).isLeft)
    assert(M3Codec.decodeClient("""{"v":1,"type":"m3.plant"}""" ).isLeft)
  }

  // ------------------------------------------------------------------ typed exhaustiveness

  test("phase and rejection-code vocabularies are closed and exhaustive") {
    // Every ADT case maps to its wire key and back (a new case fails the match).
    assertEquals(M3Phase.values.map(M3Phase.wireKey).toSet,
      Set("pending", "confirmed", "failed", "uncertain"))
    assertEquals(M3Phase.values.toList.flatMap(p => M3Phase.fromWire(M3Phase.wireKey(p))), M3Phase.values.toList)
    assert(M3Phase.fromWire("planted").isEmpty) // audit keys are NOT phase keys
    assertEquals(M3RejectionCode.values.map(M3RejectionCode.wireKey).toSet,
      Set("unavailable", "commandIdReuse"))
    assertEquals(M3RejectionCode.values.toList.flatMap(c => M3RejectionCode.fromWire(M3RejectionCode.wireKey(c))),
      M3RejectionCode.values.toList)
    // Terminal phases settle; only Pending keeps polling.
    assert(M3Phase.isTerminal(M3Phase.Confirmed) && M3Phase.isTerminal(M3Phase.Failed)
      && M3Phase.isTerminal(M3Phase.Uncertain) && !M3Phase.isTerminal(M3Phase.Pending))
  }
