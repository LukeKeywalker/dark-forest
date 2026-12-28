package darkforest.wire

import darkforest.screen.m2.{BandKind, ZoomStage}

/**
 * Runnable wire tests for the additive M2 family (browser/m2-contract.md,
 * AMENDED). Same strictness standard as [[WireSpec]]: exact keys, duplicate
 * rejection, canonical decimal counters, bounded ids — plus the M2-specific
 * routing rule and the amended bounds (before+after ≤ 499, cursor ≤ 512,
 * folds ≤ 64, slot 0…499, no wire edges, `m2.stage` is GONE: stage changes
 * replace the window via an advanced-generation watch).
 * Shared tree: runs under wireJVM AND wireJS.
 */
final class M2WireSpec extends munit.FunSuite:

  private val gen = Counter.of("3").get
  private val sub = "sub-m2-1"

  // ------------------------------------------------------------------ routing

  test("routesToM2 accepts only top-level m2.* type keys") {
    assert(M2Codec.routesToM2("""{"v":1,"type":"m2.watch","subId":"s"}"""))
    assert(M2Codec.routesToM2("""{ "v" : 1 , "type" : "m2.reset" }"""))
    assert(!M2Codec.routesToM2("""{"v":1,"type":"watch"}"""))
    // An m2. substring inside a payload must never misroute an M1 frame.
    assert(!M2Codec.routesToM2("""{"v":1,"type":"patch","operations":[{"op":"upsert","node":{"id":"m2.watch"}}]}"""))
    // Malformed text is not M2 (it fails the respective decoder).
    assert(!M2Codec.routesToM2("not json"))
    assert(!M2Codec.routesToM2("""{"v":1}"""))
  }

  // ------------------------------------------------------------------ client frames

  test("m2.watch round-trips with folds and validated bounds") {
    val frame = M2ClientFrame.Watch(sub, gen, Some("conv-oak-target"), 100, 50, 8,
      "workspace-v1", ZoomStage.Full, List("n-a", "n-b"))
    val text = M2Codec.encodeClient(frame)
    assertEquals(M2Codec.decodeClient(text), Right(frame))
    // anchor = null means TOP; folds default to [] in the wire shape.
    val top = M2ClientFrame.Watch(sub, gen, None, 0, 249, 8, "workspace-v1", ZoomStage.Compact, Nil)
    assertEquals(M2Codec.decodeClient(M2Codec.encodeClient(top)), Right(top))
  }

  test("m2.watch rejects out-of-bounds windows, depths, layouts and folds") {
    // before+after ≤ 499
    assert(M2Codec.decodeClient(
      """{"v":1,"type":"m2.watch","subId":"s","generation":"1","anchor":null,"before":300,"after":300,"depth":1,"layout":"workspace-v1","stage":"full","folds":[]}""").isLeft)
    assert(M2Codec.decodeClient(
      """{"v":1,"type":"m2.watch","subId":"s","generation":"1","anchor":null,"before":250,"after":249,"depth":1,"layout":"workspace-v1","stage":"full","folds":[]}""").isRight)
    assert(M2Codec.decodeClient(
      """{"v":1,"type":"m2.watch","subId":"s","generation":"1","anchor":null,"before":0,"after":0,"depth":0,"layout":"workspace-v1","stage":"full","folds":[]}""").isLeft)
    assert(M2Codec.decodeClient(
      """{"v":1,"type":"m2.watch","subId":"s","generation":"1","anchor":null,"before":0,"after":1,"depth":1,"layout":"m3-layout","stage":"full","folds":[]}""").isLeft)
    assert(M2Codec.decodeClient(
      """{"v":1,"type":"m2.watch","subId":"s","generation":"1","anchor":null,"before":0,"after":1,"depth":1,"layout":"workspace-v1","stage":"ultra","folds":[]}""").isLeft)
    // folds ≤ 64
    val tooMany = List.fill(65)("n").mkString("[\"", "\", \"", "\"]")
    assert(M2Codec.decodeClient(
      s"""{"v":1,"type":"m2.watch","subId":"s","generation":"1","anchor":null,"before":0,"after":1,"depth":1,"layout":"workspace-v1","stage":"full","folds":$tooMany}""").isLeft)
    // duplicate fold ids are rejected by the app-level validator, not the codec
    // (the codec checks shape only) — but a non-string fold entry is rejected:
    assert(M2Codec.decodeClient(
      """{"v":1,"type":"m2.watch","subId":"s","generation":"1","anchor":null,"before":0,"after":1,"depth":1,"layout":"workspace-v1","stage":"full","folds":[1]}""").isLeft)
  }

  test("m2.history validates cursor (≤512) and limit bounds") {
    val frame = M2ClientFrame.History(sub, gen, "conv-oak-target", Some("cursor-1"), 50)
    assertEquals(M2Codec.decodeClient(M2Codec.encodeClient(frame)), Right(frame))
    assert(M2Codec.decodeClient(
      """{"v":1,"type":"m2.history","subId":"s","generation":"1","nodeId":"n","cursor":null,"limit":201}""").isLeft)
    assert(M2Codec.decodeClient(
      """{"v":1,"type":"m2.history","subId":"s","generation":"1","nodeId":"n","cursor":null,"limit":0}""").isLeft)
    val longCursor = "c" * 513
    assert(M2Codec.decodeClient(
      s"""{"v":1,"type":"m2.history","subId":"s","generation":"1","nodeId":"n","cursor":"$longCursor","limit":50}""").isLeft)
    val okCursor = "c" * 512
    assert(M2Codec.decodeClient(
      s"""{"v":1,"type":"m2.history","subId":"s","generation":"1","nodeId":"n","cursor":"$okCursor","limit":50}""").isRight)
  }

  test("m2.unwatch, m2.resolve and m2.applied round-trip (m2.stage is GONE)") {
    val frames = List(
      M2ClientFrame.Unwatch(sub, gen),
      M2ClientFrame.Resolve("cmd-1", "conv-oak-target"),
      M2ClientFrame.Applied(sub, gen, Counter.of("12").get, 4096),
    )
    for (frame <- frames)
      assertEquals(M2Codec.decodeClient(M2Codec.encodeClient(frame)), Right(frame), frame.toString)
    // A same-generation stage frame does not exist in the amended family.
    assert(M2Codec.decodeClient(
      """{"v":1,"type":"m2.stage","subId":"s","generation":"1","stage":"compact"}""").isLeft)
  }

  // ------------------------------------------------------------------ server frames

  private val node = M2NodeRecord(
    id = "n-oak-a-1", born = 1700000000.5, state = "failed",
    parent = Some("n-oak-a"), conversation = Some("conv-oak-target"),
    assignment = Some("oak target"), badge = "failed",
    depth = 1, severity = 2, slot = 3, folded = false,
    topLevelCanvas = Some(false), aggregateRuns = None, aggregateActivity = None,
    claim = Some(ClaimBadge(Some("ana"), Counter.of("8").get)),
  )

  test("m2.supported round-trips and validates bounds") {
    val frame = M2ServerFrame.Supported(List(ZoomStage.Aggregate, ZoomStage.Compact, ZoomStage.Full), 499, 200, 33554432)
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(frame)), Right(frame))
    assert(M2Codec.decodeServer(
      """{"v":1,"type":"m2.supported","stages":["compact"],"maxRows":501,"historyLimit":200,"budgetBytes":1024}""").isLeft)
    assert(M2Codec.decodeServer(
      """{"v":1,"type":"m2.supported","stages":["compact"],"maxRows":10,"historyLimit":200,"budgetBytes":33554433}""").isLeft)
  }

  test("snapshot parts round-trip with stage, band and nodes (NO wire edges)") {
    val opened = M2ServerFrame.Opened(sub, gen, 0, 3, ZoomStage.Full, BandKind.Geometry,
      Counter.of("100").get, List(node))
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(opened)), Right(opened))
    val chunk = M2ServerFrame.Chunk(sub, gen, 1, 3, ZoomStage.Compact, BandKind.Labels,
      Counter.of("100").get, Nil)
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(chunk)), Right(chunk))
    // The wire shape has no edges key at all (edges are client-derived).
    assert(M2Codec.decodeServer(
      """{"v":1,"type":"m2.opened","subId":"s","generation":"1","seq":0,"total":1,"stage":"full","band":"geometry","watermark":"1","nodes":[],"edges":[]}""").isLeft)
  }

  test("node slot validates 0…499 with default 0") {
    val base = """{"v":1,"type":"m2.opened","subId":"s","generation":"1","seq":0,"total":1,"stage":"full","band":"geometry","watermark":"1","nodes":[%s]}"""
    val ok = node.copy(slot = 499)
    assert(M2Codec.decodeServer(M2Codec.encodeServer(
      M2ServerFrame.Opened(sub, gen, 0, 1, ZoomStage.Full, BandKind.Geometry, Counter.of("1").get, List(ok)))).isRight)
    // slot 500 is out of bounds
    val text = base.format("""{"id":"n","born":0,"state":"s","depth":0,"severity":0,"slot":500}""")
    assert(M2Codec.decodeServer(text).isLeft)
    // slot may be omitted (default 0)
    val noSlot = base.format("""{"id":"n","born":0,"state":"s","depth":0,"severity":0}""")
    val decoded = M2Codec.decodeServer(noSlot)
    assertEquals(decoded.map(_.asInstanceOf[M2ServerFrame.Opened].nodes.head.slot), Right(0))
  }

  test("part node counts are bounded") {
    val many = List.fill(129)(node)
    val text = M2Codec.encodeServer(M2ServerFrame.Opened(sub, gen, 0, 1, ZoomStage.Full,
      BandKind.Geometry, Counter.of("1").get, many))
    assert(M2Codec.decodeServer(text).isLeft)
    val ok = List.fill(128)(node)
    val okText = M2Codec.encodeServer(M2ServerFrame.Opened(sub, gen, 0, 1, ZoomStage.Full,
      BandKind.Geometry, Counter.of("1").get, ok))
    assert(M2Codec.decodeServer(okText).isRight)
  }

  test("m2.ready carries anchor hit/neighbor and more-flags") {
    val ready = M2ServerFrame.Ready(sub, gen, ZoomStage.Full, Counter.of("100").get,
      anchorHit = false, anchorNeighbor = Some("n-oak-a"), hasMoreBefore = true, hasMoreAfter = false)
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(ready)), Right(ready))
    val hit = M2ServerFrame.Ready(sub, gen, ZoomStage.Compact, Counter.of("1").get,
      anchorHit = true, anchorNeighbor = None, hasMoreBefore = false, hasMoreAfter = true)
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(hit)), Right(hit))
  }

  test("m2.patch round-trips every operation kind incl. newRoots") {
    val patch = M2ServerFrame.Patch(sub, gen, Counter.of("0").get, Counter.of("2").get,
      Counter.of("5").get, ZoomStage.Full, List(
        M2PatchOp.Upsert(node),
        M2PatchOp.Remove("n-oak-old"),
        M2PatchOp.Claim("n-oak-a-1", ClaimOwner.Owned("ana"), Counter.of("9").get),
        M2PatchOp.Reorder("n-oak-a-1", Some("n-oak-a"), None, 3),
        M2PatchOp.Fold("n-oak-a", true),
        M2PatchOp.Summary("n-oak-a", 42, 7),
        M2PatchOp.NewRoots(3),
      ))
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(patch)), Right(patch))
    val text = M2Codec.encodeServer(M2ServerFrame.Patch(sub, gen, Counter.of("0").get,
      Counter.of("1").get, Counter.of("1").get, ZoomStage.Compact, List(M2PatchOp.NewRoots(0))))
    assert(text.contains("\"newRoots\""), text)
  }

  test("m2.resolve enforces the unavailable-never-identifies-owner rule") {
    val resolved = M2ServerFrame.ResolveResult("cmd-1", ResolveStatus.Resolved,
      "n-oak-a-1", Some("conv-oak-target"),
      Some(ClaimBadge(Some("ana"), Counter.of("8").get)))
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(resolved)), Right(resolved))
    // resolved without a conversation id is rejected
    assert(M2Codec.decodeServer(
      """{"v":1,"type":"m2.resolve","commandId":"c","status":"resolved","nodeId":"n","conversationId":null,"observed":null}""").isLeft)
    // unavailable WITH an observed badge is rejected
    assert(M2Codec.decodeServer(
      """{"v":1,"type":"m2.resolve","commandId":"c","status":"unavailable","nodeId":"n","conversationId":null,"observed":{"owner":"ana","claimRev":"8"}}""").isLeft)
    val unavailable = M2ServerFrame.ResolveResult("cmd-2", ResolveStatus.Unavailable, "n-oak-a-1", None, None)
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(unavailable)), Right(unavailable))
  }

  test("m2.historyPage, m2.anchorLost and m2.reset round-trip") {
    val page = M2ServerFrame.HistoryPage(sub, gen, "conv-oak-target", Some("c2"),
      List(HistoryRow(1.0, "tool", ujson.Obj("k" -> 1).render()), HistoryRow(2.0, "event", "{}")), true)
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(page)), Right(page))
    val lost = M2ServerFrame.AnchorLost(sub, gen, "n-oak-gone", Some("n-oak-neighbor"))
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(lost)), Right(lost))
    val reset = M2ServerFrame.Reset(sub, gen, M2ResetReason.JournalGap)
    assertEquals(M2Codec.decodeServer(M2Codec.encodeServer(reset)), Right(reset))
    for (reason <- List(M2ResetReason.StaleBase, M2ResetReason.JournalGap,
                        M2ResetReason.AccessRevoked, M2ResetReason.Oversize))
      assertEquals(M2ResetReason.fromWire(M2ResetReason.wireKey(reason)), Some(reason))
  }

  // ------------------------------------------------------------------ strictness shared with M1

  test("M2 frames reject duplicate keys, unknown keys and bad counters") {
    assert(M2Codec.decodeServer(
      """{"v":1,"type":"m2.reset","subId":"s","generation":"1","reason":"staleBase","reason":"staleBase"}""").isLeft)
    assert(M2Codec.decodeServer(
      """{"v":1,"type":"m2.reset","subId":"s","generation":"1","reason":"staleBase","extra":1}""").isLeft)
    assert(M2Codec.decodeServer(
      """{"v":1,"type":"m2.reset","subId":"s","generation":"01","reason":"staleBase"}""").isLeft)
    assert(M2Codec.decodeServer(
      """{"v":2,"type":"m2.reset","subId":"s","generation":"1","reason":"staleBase"}""").isLeft)
  }

  test("M2 counters travel losslessly above 2^53") {
    val big = "9007199254740993"
    val patch = M2ServerFrame.Patch(sub, gen, Counter.of(big).get, Counter.of("1").get,
      Counter.of(big).get, ZoomStage.Full,
      List(M2PatchOp.Claim("n-oak-a-1", ClaimOwner.Unset, Counter.of(big).get)))
    val text = M2Codec.encodeServer(patch)
    assert(text.contains(big), s"counter must survive as a decimal string: $text")
    assertEquals(M2Codec.decodeServer(text), Right(patch))
  }

  test("M1 decode still rejects m2 frames (routing is mandatory)") {
    // The M1 codec knows nothing about m2.* — this is exactly why ProtocolClient
    // must route by prefix BEFORE the M1 decode.
    assert(WireCodec.decodeServer("""{"v":1,"type":"m2.watch"}""").isLeft)
    assert(WireCodec.decodeClient("""{"v":1,"type":"m2.unwatch"}""").isLeft)
  }

  test("node linkConversation is an additive authorized read-only child-link override") {
    // POSITIVE round-trip: a bounded node-id link override survives encode/decode
    // (and stays DISTINCT from the root-only `conversation`).
    val linked = node.copy(linkConversation = Some("conv-oak-linked"))
    val opened = M2ServerFrame.Opened(sub, gen, 0, 1, ZoomStage.Full, BandKind.Geometry,
      Counter.of("1").get, List(linked))
    val text = M2Codec.encodeServer(opened)
    assertEquals(M2Codec.decodeServer(text), Right(opened))
    assert(text.contains("linkConversation"), text)
    // ABSENT: the frozen `node` fixture (linkConversation = None) OMITS the key
    // entirely — byte-identical to the old record shape — and decodes to None.
    val absentText = M2Codec.encodeServer(M2ServerFrame.Opened(sub, gen, 0, 1,
      ZoomStage.Full, BandKind.Geometry, Counter.of("1").get, List(node)))
    assert(!absentText.contains("linkConversation"), absentText)
    assertEquals(
      M2Codec.decodeServer(absentText).map(_.asInstanceOf[M2ServerFrame.Opened].nodes.head.linkConversation),
      Right(None))
    // INVALID control: a non-node-id value is rejected by the SAME strict id codec.
    val base = """{"v":1,"type":"m2.opened","subId":"s","generation":"1","seq":0,"total":1,"stage":"full","band":"geometry","watermark":"1","nodes":[%s]}"""
    assert(M2Codec.decodeServer(base.format(
      """{"id":"n","born":0,"state":"s","depth":0,"severity":0,"linkConversation":"bad id"}""")).isLeft)
    // null is absent (None), never an error.
    assertEquals(
      M2Codec.decodeServer(base.format(
        """{"id":"n","born":0,"state":"s","depth":0,"severity":0,"linkConversation":null}"""))
        .map(_.asInstanceOf[M2ServerFrame.Opened].nodes.head.linkConversation),
      Right(None))
  }