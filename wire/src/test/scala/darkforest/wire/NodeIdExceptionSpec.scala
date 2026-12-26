package darkforest.wire

/**
 * Pinned M3-contract §7.1 correction: the node-id EXCEPTIONAL shapes.
 * Python producers emit `session:<id>` / `agent:<id>` / `canvas:<id>` ids
 * whose suffix may run up to 180 characters AFTER the prefix. These three
 * prefixes are the ONLY exceptional valid shapes; the GENERAL bound
 * (`[A-Za-z0-9._:-]{1,180}` total) is unchanged and no other prefix gains an
 * exception. Shared tree: runs under wireJVM AND wireJS.
 */
final class NodeIdExceptionSpec extends munit.FunSuite:

  test("general bound is unchanged (no relaxation)") {
    assert(Validate.nodeId("conv-oak-target").isDefined)
    assert(Validate.nodeId("n-oak-a-1").isDefined)
    assert(Validate.nodeId("x" * 180).isDefined)
    assert(Validate.nodeId("x" * 181).isEmpty)
    assert(Validate.nodeId("").isEmpty)
    assert(Validate.nodeId("has space").isEmpty)
    assert(Validate.nodeId(42).isEmpty)
    // Other prefixes keep the general bound even within 180 total.
    assert(Validate.nodeId("run:" + ("x" * 170)).isDefined)   // total 174 ≤ 180
    assert(Validate.nodeId("run:" + ("x" * 178)).isEmpty)     // total 182 > 180, no exception
  }

  test("session:/agent:/canvas: accept up to a 180-char identifier suffix") {
    for prefix <- List("session:", "agent:", "canvas:") do
      val ok = prefix + ("a" * 180)
      assert(Validate.nodeId(ok).isDefined, s"$prefix + 180 suffix must be accepted")
      assert(Validate.nodeId(prefix + ("a" * 181)).isEmpty, s"$prefix + 181 suffix must be refused")
      // The BARE prefix remains a valid general-boundary identifier (charset
      // includes ':'); the exception only concerns long suffixes.
      assert(Validate.nodeId(prefix).isDefined)
      assert(Validate.nodeId(prefix + ("a b")).isEmpty)
      assert(Validate.nodeId(prefix + ("a" * 100) + "/").isEmpty)
      // Short suffixes were already valid under the general bound; they stay valid.
      assert(Validate.nodeId(prefix + "child-1").isDefined)
    // The canonical creation id shape keeps working.
    assert(Validate.nodeId("canvas:6f9c1b2e-3a4d-4e5f-8a7b-9c0d1e2f3a4b").isDefined)
  }

  test("conversationId follows the same nodeId rules") {
    assert(Validate.conversationId("session:" + ("s" * 180)).isDefined)
    assert(Validate.conversationId("session:" + ("s" * 181)).isEmpty)
    assert(Validate.conversationId("y" * 181).isEmpty)
  }

  test("exception shapes decode through the M2/M1 node fields") {
    // The exception rides the shared node-id field used by every family.
    val longId = "session:" + ("z" * 180)
    val text = s"""{"v":1,"type":"m2.resolve","commandId":"c","nodeId":"$longId"}"""
    assert(M2Codec.decodeClient(text).isRight)
    val tooLong = "session:" + ("z" * 181)
    assert(M2Codec.decodeClient(
      s"""{"v":1,"type":"m2.resolve","commandId":"c","nodeId":"$tooLong"}""").isLeft)
  }
