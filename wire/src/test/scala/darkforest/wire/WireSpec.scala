package darkforest.wire

import darkforest.screen.{MessageKey, ObservedClaim, RefusalCode}

/**
 * Runnable wire tests for the DarkForest protocol (browser/contract.md §2–§5).
 *
 * These cover the two M1 wire requirements directly:
 *  - strict validation of untrusted frames (exact keys, types, ids, counters);
 *  - lossless 64-bit counters (canonical decimal strings, including values a JS
 *    double cannot represent).
 *
 * Run under the sbt `wire` cross-project once build ownership lands (worker A).
 */
final class WireSpec extends munit.FunSuite:

  private val cid = "conv-oak-target" // seed-compatible id, not a UUID (tools/engine/contract.md §5)
  private val nodeId = "conv-oak-target"

  // ------------------------------------------------------------- counters

  test("counters accept the full 64-bit range as canonical strings") {
    for (raw <- List("0", "1", "7", "9007199254740991", "9007199254740993", "9223372036854775806", "9223372036854775807"))
      assertEquals(Counter.of(raw).map(_.toString), Some(raw), s"counter $raw")
  }

  test("counters reject non-canonical or out-of-range strings") {
    for (raw <- List("", "07", "+1", " 1", "1 ", "1.0", "-1", "0x1", "1e3",
                     "9223372036854775808", "99999999999999999999", "１"))
      assertEquals(Counter.of(raw), None, s"counter $raw")
  }

  test("counter ordering is numeric") {
    val small = Counter.of("9007199254740991").get
    val large = Counter.of("9007199254740993").get
    assertEquals(Counter.compare(small, large), -1)
    assertEquals(Counter.compare(large, small), 1)
    assertEquals(Counter.compare(small, small), 0)
  }

  test("Counter.next advances within the 64-bit range") {
    assertEquals(Counter.next(Counter.of("0").get).toString, "1")
    assertEquals(Counter.next(Counter.of("9223372036854775806").get).toString, "9223372036854775807")
    intercept[IllegalArgumentException](Counter.next(Counter.of("9223372036854775807").get))
  }

  test("Counter.toLong is exact across the supported range on both platforms") {
    assertEquals(Counter.of("0").get.toLong, 0L)
    assertEquals(Counter.of("9007199254740991").get.toLong, 9007199254740991L)
    // Above 2^53 a JS double cannot hold this; the string path must stay exact.
    assertEquals(Counter.of("9007199254740993").get.toLong, 9007199254740993L)
    assertEquals(Counter.of("9223372036854775807").get.toLong, Long.MaxValue)
    // The companion form (used by server-side code paths) agrees with the instance form.
    assertEquals(Counter.toLong(Counter.of("7").get), 7L)
  }

  test("a command frame round-trips a counter a JS double cannot hold") {
    val frame = ClientFrame.Command("cmd-1", None,
      WireIntent.ClaimConversation(ObservedClaim(cid, 9007199254740993L)))
    val text = WireCodec.encodeClient(frame)
    assert(text.contains("\"observedRev\":\"9007199254740993\""), text)
    assertEquals(WireCodec.decodeClient(text), Right(frame))
  }

  // ------------------------------------------------------------- client frames

  private def clientRoundTrips(name: String, frame: ClientFrame): Unit =
    test(s"client round-trip: $name") {
      val text = WireCodec.encodeClient(frame)
      assertEquals(WireCodec.decodeClient(text), Right(frame))
    }

  clientRoundTrips("hello", ClientFrame.Hello("client-1"))
  clientRoundTrips("watch with anchor", ClientFrame.Watch("sub-1", Counter.of("3").get,
    Some(nodeId), 10, 20, "workspace-v1"))
  clientRoundTrips("watch without anchor", ClientFrame.Watch("sub-1", Counter.of("0").get,
    None, 0, 0, "workspace-v1"))
  clientRoundTrips("unwatch", ClientFrame.Unwatch("sub-1", Counter.of("4").get))
  clientRoundTrips("claim command", ClientFrame.Command("cmd-2", Some("sub-1"),
    WireIntent.ClaimConversation(ObservedClaim(cid, 7))))
  clientRoundTrips("release command", ClientFrame.Command("cmd-3", None,
    WireIntent.ReleaseClaim(ObservedClaim(cid, 8))))
  clientRoundTrips("history command", ClientFrame.Command("cmd-4", None,
    WireIntent.HistoryRequested(nodeId)))
  clientRoundTrips("lookupReceipt", ClientFrame.LookupReceipt("cmd-5"))
  clientRoundTrips("applied", ClientFrame.Applied("sub-1", Counter.of("2").get, Counter.of("9").get))

  // ------------------------------------------------------------- server frames

  private def node(id: String = nodeId, badge: String = "") = NodeRecord(
    id = id, born = 100.0, state = "finished", parent = None, conversation = Some(cid),
    assignment = Some("review the rewrite"), badge = badge, topLevelCanvas = Some(true),
    claim = Some(ClaimBadge(Some("ana"), Counter.of("7").get)))

  private def serverRoundTrips(name: String, frame: ServerFrame): Unit =
    test(s"server round-trip: $name") {
      val text = WireCodec.encodeServer(frame)
      assertEquals(WireCodec.decodeServer(text), Right(frame))
    }

  serverRoundTrips("welcome", ServerFrame.Welcome("ana", List("oak"), "workspace-v1", List("Read", "Claim")))
  serverRoundTrips("refuse", ServerFrame.Refuse(RefusalCode.Unauthenticated))
  serverRoundTrips("opened", ServerFrame.Opened("sub-1", Counter.of("1").get, 1, 2,
    Counter.of("12").get, List(node(), node("session:child-1"))))
  serverRoundTrips("chunk", ServerFrame.Chunk("sub-1", Counter.of("1").get, 2, 2,
    Counter.of("12").get, List(node())))
  serverRoundTrips("ready", ServerFrame.Ready("sub-1", Counter.of("1").get, Counter.of("12").get))
  serverRoundTrips("patch upsert/remove/claim", ServerFrame.Patch(
    "sub-1", Counter.of("1").get, Counter.of("5").get, Counter.of("6").get, Counter.of("12").get,
    List(
      PatchOp.Upsert(node(badge = "stale")),
      PatchOp.Remove("session:child-1"),
      PatchOp.Claim(nodeId, ClaimOwner.Owned("ben"), Counter.of("9223372036854775807").get),
      PatchOp.Claim(nodeId, ClaimOwner.Unset, Counter.of("0").get),
    )))
  serverRoundTrips("result claimed", ServerFrame.Result("cmd-2", cid, Outcome.Claimed,
    ClaimBadge(Some("ana"), Counter.of("8").get)))
  serverRoundTrips("receipt", ServerFrame.Receipt("cmd-2", Outcome.Conflict,
    ClaimBadge(Some("ben"), Counter.of("9").get), "hash-1"))
  serverRoundTrips("receiptMissing", ServerFrame.ReceiptMissing("cmd-2"))
  serverRoundTrips("history", ServerFrame.History("cmd-4", List(
    HistoryRow(65.0, "tool error", """{"progress":65,"tool_name":"Bash"}"""),
    HistoryRow(50.0, "outcome", """{"state":"failed"}"""))))
  serverRoundTrips("reset", ServerFrame.Reset("sub-1", Counter.of("1").get, ResetReason.StaleBase))

  // ------------------------------------------------------------- strictness

  test("malformed JSON is rejected, never thrown") {
    assert(WireCodec.decodeClient("{not json").isLeft)
    assert(WireCodec.decodeClient("[1,2]").isLeft)
    assert(WireCodec.decodeClient("null").isLeft)
  }

  test("version mismatch is rejected clearly") {
    val text = """{"v":2,"type":"hello","clientId":"c"}"""
    assertEquals(WireCodec.decodeClient(text), Left(WireError.VersionMismatch(-1)))
    val missing = """{"type":"hello","clientId":"c"}"""
    assertEquals(WireCodec.decodeClient(missing), Left(WireError.MissingKey("v")))
  }

  test("unknown frame types are rejected") {
    assertEquals(WireCodec.decodeClient("""{"v":1,"type":"launchMissiles"}"""),
      Left(WireError.UnknownType("launchMissiles")))
  }

  test("unknown and missing keys are rejected per frame") {
    assertEquals(WireCodec.decodeClient("""{"v":1,"type":"hello","clientId":"c","extra":1}"""),
      Left(WireError.UnexpectedKey("extra")))
    assertEquals(WireCodec.decodeClient("""{"v":1,"type":"hello"}"""),
      Left(WireError.MissingKey("clientId")))
  }

  test("duplicate keys are rejected") {
    assertEquals(WireCodec.decodeClient("""{"v":1,"type":"hello","clientId":"c","clientId":"d"}"""),
      Left(WireError.DuplicateKey("(frame)")))
  }

  test("counters must be strings, not JSON numbers") {
    val text = """{"v":1,"type":"applied","subId":"s","generation":3,"through":4}"""
    assertEquals(WireCodec.decodeClient(text), Left(WireError.BadCounter("generation")))
  }

  test("non-canonical counter strings are rejected") {
    val text = """{"v":1,"type":"applied","subId":"s","generation":"03","through":"4"}"""
    assertEquals(WireCodec.decodeClient(text), Left(WireError.BadCounter("generation")))
  }

  test("ids follow the seed-compatible identifier vocabulary") {
    assert(Validate.nodeId("conv-oak-target").isDefined)
    assert(Validate.nodeId("session:abc-123_x:y").isDefined)
    assert(Validate.nodeId("canvas:12345678-1234-5678-1234-567812345678").isDefined)
    assert(Validate.nodeId("").isEmpty)
    assert(Validate.nodeId("has space").isEmpty)
    assert(Validate.nodeId("x" * 181).isEmpty)
    assert(Validate.conversationId(cid).isDefined)
    assert(Validate.conversationId("12345678-1234-5678-1234-567812345678").isDefined)
    assert(Validate.conversationId("not a conversation").isEmpty)
  }

  test("a free authorized conversation keeps its revision with a null owner") {
    val text = """{"v":1,"type":"opened","subId":"s","generation":"1","seq":1,"total":1,
                 "watermark":"2","nodes":[{"id":"conv-oak-target","born":1,"state":"failed",
                 "badge":"","claim":{"owner":null,"claimRev":"7"}}]}"""
    assertEquals(WireCodec.decodeServer(text), Right(ServerFrame.Opened("s", Counter.of("1").get, 1, 1,
      Counter.of("2").get, List(NodeRecord("conv-oak-target", 1.0, "failed", None, None, None,
      "", None, Some(ClaimBadge(None, Counter.of("7").get)))))))
    val encoded = WireCodec.encodeServer(ServerFrame.Opened("s", Counter.of("1").get, 1, 1,
      Counter.of("2").get, List(NodeRecord("conv-oak-target", 1.0, "failed", None, None, None,
      "", None, Some(ClaimBadge(None, Counter.of("7").get))))))
    assert(encoded.contains("\"owner\":null"), encoded)
  }

  test("oversized and control-character strings are rejected") {
    val long = "x" * 129
    assert(WireCodec.decodeClient(s"""{"v":1,"type":"hello","clientId":"$long"}""").isLeft)
    assert(WireCodec.decodeClient("""{"v":1,"type":"hello","clientId":"a\u0007b"}""").isLeft)
  }

  test("history rows reject malformed kinds and times") {
    val badKind = """{"v":1,"type":"history","commandId":"c","rows":[{"t":1,"kind":7,"data":{}}]}"""
    assertEquals(WireCodec.decodeServer(badKind), Left(WireError.BadString("kind", 32)))
    val badTime = """{"v":1,"type":"history","commandId":"c","rows":[{"t":"1","kind":"step","data":{}}]}"""
    assertEquals(WireCodec.decodeServer(badTime), Left(WireError.BadNumber("t")))
  }

  test("unknown intent keys are rejected") {
    val text = """{"v":1,"type":"command","commandId":"c","subId":null,
                 "intent":{"key":"dropDatabase"}}"""
    assertEquals(WireCodec.decodeClient(text), Left(WireError.BadIntent("dropDatabase")))
  }

  test("claim intents require a valid conversation and counter") {
    val text = """{"v":1,"type":"command","commandId":"c","subId":null,
                 "intent":{"key":"claimConversation","conversationId":"has space","observedRev":"7"}}"""
    assertEquals(WireCodec.decodeClient(text), Left(WireError.BadId("conversationId")))
  }

  // ------------------------------------------------------------- closed vocabularies

  test("every message key has a wire translation and command keys build intents") {
    val keys = MessageKey.values.toSet
    assertEquals(keys.size, 10)
    for (key <- keys)
      assert(MessageKey.wireKey(key).nonEmpty)
    assertEquals(MessageKey.commandKeys,
      Set(MessageKey.ClaimConversation, MessageKey.ReleaseClaim, MessageKey.HistoryRequested))
    val rev = Counter.of("7").get
    assert(WireIntent.fromMessageKey(MessageKey.ClaimConversation, Some(cid), Some(rev), None).isDefined)
    assert(WireIntent.fromMessageKey(MessageKey.ReleaseClaim, Some(cid), Some(rev), None).isDefined)
    assert(WireIntent.fromMessageKey(MessageKey.HistoryRequested, None, None, Some(nodeId)).isDefined)
    assert(WireIntent.fromMessageKey(MessageKey.SelectNode, Some(cid), Some(rev), None).isEmpty)
    assert(WireIntent.fromMessageKey(MessageKey.ClaimConversation, None, Some(rev), None).isEmpty)
  }

  test("outcomes, refusals and reset reasons round-trip through their wire names") {
    val outcomes = Outcome.values.toSet
    assertEquals(outcomes.size, 9)
    for (outcome <- outcomes)
      assertEquals(Outcome.fromWire(Outcome.wireKey(outcome)), Some(outcome))
    val refusals = RefusalCode.values.toSet
    for (refusal <- refusals)
      assertEquals(RefusalCode.fromWire(RefusalCode.wireKey(refusal)), Some(refusal))
    val reasons = ResetReason.values.toSet
    for (reason <- reasons)
      assert(ResetReason.wireKey(reason).nonEmpty)
  }