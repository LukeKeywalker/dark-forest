package darkforest.server

import darkforest.wire.{ClientFrame, Counter, Outcome, PatchOp, ServerFrame, WireCodec}
import munit.FunSuite
import ServerTestSupport.*
import scala.concurrent.duration.*

/**
 * WebSocket protocol behavior (server/contract.md §6): handshake policy, frame ordering,
 * authorized windows, claim results, receipt durability, history bounds, and the message
 * size / rate bounds. Every frame the server sends is decoded with B's wire codec.
 */
class WsProtocolSpec extends FunSuite:

  private def connect(server: StartedServer, actor: String): TestWsClient =
    connectActor(server, actor)

  private def isRefuse(code: darkforest.screen.RefusalCode)(frame: ServerFrame): Boolean =
    frame match
      case ServerFrame.Refuse(c) => c == code
      case _                     => false

  test("upgrade without a session is refused unauthenticated, then closed") {
    withServer(testConfig()) { server =>
      val client = TestWsClient.connect(server, cookie = None)
      try
        val frame = client.awaitFrame()
        assert(frame.exists(isRefuse(darkforest.screen.RefusalCode.Unauthenticated)), s"got $frame")
      finally client.close()
    }
  }

  test("foreign Origin fails the handshake before any frame") {
    withServer(testConfig()) { server =>
      val failure = TestWsClient.connectExpectFailure(server, "http://evil.example")
      assert(failure.isDefined, "expected the upgrade to be rejected")
    }
  }

  test("watch before hello is refused and closes the connection") {
    withServer(testConfig()) { server =>
      val client = connect(server, "ana")
      try
        client.sendClient(watchFrame())
        val frame = client.awaitFrame()
        assert(frame.exists(isRefuse(darkforest.screen.RefusalCode.BadRequest)), s"got $frame")
        // The server then closes: the next await sees no frame (sentinel) within a short bound.
        assertEquals(client.awaitFrame(2.seconds), None)
      finally client.close()
    }
  }

  test("welcome carries the session actor, workspaces, grants and layout") {
    withServer(testConfig()) { server =>
      val ana = connect(server, "ana")
      val rae = connect(server, "rae")
      try
        ana.sendClient(helloFrame())
        rae.sendClient(helloFrame())
        ana.awaitFrame() match
          case Some(ServerFrame.Welcome(actor, workspaces, layout, grants)) =>
            assertEquals(actor, "ana")
            assertEquals(workspaces, List("oak"))
            assertEquals(layout, "workspace-v1")
            assertEquals(grants, List("Read", "Claim", "Plant"))
          case other => fail(s"expected Welcome for ana, got $other")
        rae.awaitFrame() match
          case Some(ServerFrame.Welcome(actor, workspaces, layout, grants)) =>
            assertEquals(actor, "rae")
            assertEquals(workspaces, List("oak"))
            assertEquals(layout, "workspace-v1")
            assertEquals(grants, List("Read")) // reader: no Claim/Plant, no identity injection
          case other => fail(s"expected Welcome for rae, got $other")
      finally
        ana.close()
        rae.close()
    }
  }

  test("watch returns only the authorized bounded window, then ready") {
    withServer(testConfig()) { server =>
      val client = connect(server, "ana")
      try
        client.sendClient(helloFrame())
        client.awaitFrame() // welcome
        client.sendClient(watchFrame())
        val opened = client.awaitFrameWhere {
          case o: ServerFrame.Opened => true
          case _                     => false
        }
        opened match
          case Some(ServerFrame.Opened(subId, generation, seq, total, watermark, nodes)) =>
            assertEquals(subId, "sub-1")
            assertEquals(seq, 1)
            assert(total >= 1)
            assertEquals(watermark, Counter.of("0").get)
            val ids = nodes.map(_.id).toSet
            assert(ids.contains("conv-oak-target"), s"missing target in $ids")
            assert(ids.contains("conv-oak-other"), s"missing other oak in $ids")
            assert(!ids.contains("conv-maple-1"), "maple must not be visible to oak members")
            assert(!ids.contains("conv-oak-hidden"), "hidden conversations must never surface")
            val target = nodes.find(_.id == "conv-oak-target").get
            assert(target.claim.isDefined, "seeded target must carry a claim badge")
            assertEquals(target.claim.get.owner, None)
            assertEquals(target.claim.get.claimRev, Counter.of("7").get)
          case other => fail(s"expected Opened, got $other")
        val ready = client.awaitFrameWhere {
          case r: ServerFrame.Ready => true
          case _                    => false
        }
        assert(ready.isDefined, "expected Ready after the snapshot parts")
      finally client.close()
    }
  }

  test("claim produces a result and patches both connected browsers") {
    withServer(testConfig()) { server =>
      val ana = connect(server, "ana")
      val ben = connect(server, "ben")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        ben.sendClient(helloFrame()); ben.awaitFrame()
        ana.sendClient(watchFrame(subId = "ana-sub")); ana.awaitFrameWhere { case _: ServerFrame.Opened => true; case _ => false }
        ana.awaitFrameWhere { case _: ServerFrame.Ready => true; case _ => false }
        ben.sendClient(watchFrame(subId = "ben-sub")); ben.awaitFrameWhere { case _: ServerFrame.Opened => true; case _ => false }
        ben.awaitFrameWhere { case _: ServerFrame.Ready => true; case _ => false }

        ana.sendClient(claimFrame("cmd-claim-1", "conv-oak-target", 7L))
        ana.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false } match
          case Some(ServerFrame.Result(commandId, conversationId, outcome, observed)) =>
            assertEquals(commandId, "cmd-claim-1")
            assertEquals(conversationId, "conv-oak-target")
            assertEquals(outcome, Outcome.Claimed)
            assertEquals(observed.owner, Some("ana"))
            assertEquals(observed.claimRev, Counter.of("8").get)
          case other => fail(s"expected Claimed result, got $other")

        // The other browser converges via a Claim patch (wake signal, not just the poll timer).
        val benPatch = ben.awaitFrameWhere {
          case ServerFrame.Patch(_, _, _, _, _, ops) =>
            ops.exists {
              case PatchOp.Claim("conv-oak-target", darkforest.wire.ClaimOwner.Owned("ana"), rev) =>
                rev == Counter.of("8").get
              case _ => false
            }
          case _ => false
        }
        assert(benPatch.isDefined, "ben must converge on ana's claim via a Claim patch")
      finally
        ana.close()
        ben.close()
    }
  }

  test("stale observation conflicts with the fresh owner and changes nothing") {
    withServer(testConfig()) { server =>
      val ana = connect(server, "ana")
      val ben = connect(server, "ben")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        ben.sendClient(helloFrame()); ben.awaitFrame()
        ana.sendClient(claimFrame("cmd-a", "conv-oak-target", 7L))
        ana.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }
          .foreach(r => assertEquals(r.asInstanceOf[ServerFrame.Result].outcome, Outcome.Claimed))

        // ben still observes rev 7 (his window has not patched yet); the store is at 8.
        ben.sendClient(claimFrame("cmd-b", "conv-oak-target", 7L))
        ben.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false } match
          case Some(ServerFrame.Result(_, _, outcome, observed)) =>
            assertEquals(outcome, Outcome.Conflict)
            assertEquals(observed.owner, Some("ana"))
            assertEquals(observed.claimRev, Counter.of("8").get)
          case other => fail(s"expected Conflict, got $other")
        // The store still shows ana at rev 8.
        assertEquals(forestOf(server).lookup(darkforest.core.ActorId("ana"),
          darkforest.core.ConversationId("conv-oak-target")).map(_.claimRev), Some(8L))
      finally
        ana.close()
        ben.close()
    }
  }

  private def forestOf(server: StartedServer): TestForest = server.forest

  test("rae cannot claim and never learns an owner identity") {
    withServer(testConfig()) { server =>
      val rae = connect(server, "rae")
      val ana = connect(server, "ana")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        ana.sendClient(claimFrame("cmd-ana", "conv-oak-target", 7L))
        ana.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }

        rae.sendClient(helloFrame()); rae.awaitFrame()
        rae.sendClient(claimFrame("cmd-rae", "conv-oak-target", 8L))
        rae.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false } match
          case Some(ServerFrame.Result(_, _, outcome, observed)) =>
            assertEquals(outcome, Outcome.Unavailable) // no Claim grant: no leak, no owner
            assertEquals(observed.owner, None)
          case other => fail(s"expected Unavailable for rae, got $other")
      finally
        rae.close()
        ana.close()
    }
  }

  test("history: authorized rows for the target, nothing for hidden or foreign ids") {
    withServer(testConfig()) { server =>
      val ana = connect(server, "ana")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        ana.sendClient(historyFrame("hist-1", "conv-oak-target"))
        ana.awaitFrameWhere { case h: ServerFrame.History => true; case _ => false } match
          case Some(ServerFrame.History(commandId, rows)) =>
            assertEquals(commandId, "hist-1")
            assertEquals(rows.length, 3)
            assertEquals(rows.head.kind, "observer")
            assert(rows.head.data.contains("planted"))
          case other => fail(s"expected History, got $other")

        ana.sendClient(historyFrame("hist-2", "conv-oak-hidden"))
        ana.awaitFrameWhere { case h: ServerFrame.History => true; case _ => false } match
          case Some(ServerFrame.History(_, rows)) => assertEquals(rows, Nil)
          case other => fail(s"expected empty History for hidden, got $other")

        ana.sendClient(historyFrame("hist-3", "conv-maple-1"))
        ana.awaitFrameWhere { case h: ServerFrame.History => true; case _ => false } match
          case Some(ServerFrame.History(_, rows)) => assertEquals(rows, Nil)
          case other => fail(s"expected empty History for foreign workspace, got $other")
      finally ana.close()
    }
  }

  test("receipt lookup survives a reconnect; unknown ids report missing") {
    val forest = new TestForest()
    val sessions = new InMemorySessionStore()
    // First connection: claim, then remember the session cookie.
    val cookie = withServer(testConfig(), forest, sessions) { server =>
      val sessionCookieValue = login(server, "ana")
      val client = TestWsClient.connect(server, sessionCookieValue)
      try
        client.sendClient(helloFrame()); client.awaitFrame()
        client.sendClient(claimFrame("cmd-durable", "conv-oak-target", 7L))
        client.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }
      finally client.close()
      sessionCookieValue
    }
    // Reconnect with the SAME session store: the receipt is still there.
    withServer(testConfig(), forest, sessions) { server =>
      val client = TestWsClient.connect(server, cookie)
      try
        client.sendClient(helloFrame()); client.awaitFrame()
        client.sendClient(lookupFrame("cmd-durable"))
        client.awaitFrameWhere { case r: ServerFrame.Receipt => true; case _ => false } match
          case Some(ServerFrame.Receipt(commandId, outcome, observed, inputHash)) =>
            assertEquals(commandId, "cmd-durable")
            assertEquals(outcome, Outcome.Claimed)
            // A `Claimed` receipt stores no observed owner (ReplyKind.observedOwner covers only
            // refusal outcomes), but the server derives the issuing actor so the durable receipt
            // matches the original Result frame, which attributed this claim to ana.
            assertEquals(observed.owner, Some("ana"))
            assertEquals(observed.claimRev, Counter.of("8").get)
            assert(inputHash.nonEmpty)
          case other => fail(s"expected durable Receipt, got $other")
        client.sendClient(lookupFrame("cmd-never-sent"))
        client.awaitFrameWhere { case r: ServerFrame.ReceiptMissing => true; case _ => false } match
          case Some(ServerFrame.ReceiptMissing(commandId)) => assertEquals(commandId, "cmd-never-sent")
          case other => fail(s"expected ReceiptMissing, got $other")
      finally client.close()
    }
  }

  test("oversized client messages are refused and the connection closed") {
    withServer(testConfig()) { server =>
      val client = connect(server, "ana")
      try
        client.sendClient(helloFrame()); client.awaitFrame()
        val huge = "x" * (65 * 1024)
        client.sendText(huge)
        // The server refuses (or simply closes): either way the session must not survive.
        val frame = client.awaitFrame(3.seconds)
        frame.foreach(f => assert(isRefuse(darkforest.screen.RefusalCode.BadRequest)(f), s"got $f"))
        assertEquals(client.awaitFrame(2.seconds), None)
      finally client.close()
    }
  }

  test("frame rate bound disconnects an abusive client") {
    withServer(testConfig()) { server =>
      val client = connect(server, "ana")
      try
        client.sendClient(helloFrame()); client.awaitFrame()
        // Unwatch frames are valid but silent; the bucket (60 burst) must trip on a fast burst.
        for _ <- 1 to 70 do client.sendClient(ClientFrame.Unwatch("sub-x", Counter.of("1").get))
        val refused = client.awaitFrameWhere(isRefuse(darkforest.screen.RefusalCode.RateLimited), 3.seconds)
        assert(refused.isDefined, "expected a rateLimited refusal during the burst")
      finally client.close()
    }
  }

  test("identity cannot be injected through frame content") {
    withServer(testConfig()) { server =>
      val client = connect(server, "ana") // ana's cookie
      try
        // A frame that tries to name another actor is structurally rejected (exact keys only).
        client.sendText("""{"v":1,"type":"hello","clientId":"c","actor":"ben"}""")
        val frame = client.awaitFrame()
        assert(frame.exists(isRefuse(darkforest.screen.RefusalCode.BadRequest)), s"got $frame")
        assertEquals(client.awaitFrame(2.seconds), None)
      finally client.close()
    }
  }

  test("commandId reuse: identical input replays, different input is refused") {
    withServer(testConfig()) { server =>
      val client = connect(server, "ana")
      try
        client.sendClient(helloFrame()); client.awaitFrame()
        client.sendClient(claimFrame("cmd-reuse", "conv-oak-target", 7L))
        client.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false } match
          case Some(ServerFrame.Result(_, _, Outcome.Claimed, _)) => () // first use claims
          case other => fail(s"expected first claim, got $other")
        // Identical (actor, commandId, conversation, rev): the recorded outcome replays.
        client.sendClient(claimFrame("cmd-reuse", "conv-oak-target", 7L))
        client.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false } match
          case Some(ServerFrame.Result(_, _, Outcome.Claimed, _)) => () // replayed, still claimed
          case other => fail(s"expected replayed claim, got $other")
        // Different intent under the same commandId: idempotency violation ⇒ refuse + close.
        client.sendClient(releaseFrame("cmd-reuse", "conv-oak-target", 8L))
        val frame = client.awaitFrame()
        assert(frame.exists(isRefuse(darkforest.screen.RefusalCode.BadRequest)), s"got $frame")
        assertEquals(client.awaitFrame(2.seconds), None)
      finally client.close()
    }
  }

  test("unwatch drops the subscription; applied is accepted; the session stays usable") {
    withServer(testConfig()) { server =>
      val client = connect(server, "ana")
      try
        client.sendClient(helloFrame()); client.awaitFrame()
        client.sendClient(watchFrame(subId = "sub-a"))
        client.awaitFrameWhere { case _: ServerFrame.Opened => true; case _ => false }
        client.awaitFrameWhere { case _: ServerFrame.Ready => true; case _ => false }
        client.sendClient(ClientFrame.Unwatch("sub-a", Counter.of("1").get))
        client.sendClient(ClientFrame.Applied("sub-a", Counter.of("1").get, Counter.of("0").get))
        // A fresh generation on the same subId re-snapshots: the connection is alive.
        client.sendClient(watchFrame(subId = "sub-a", generation = "2"))
        val reopened = client.awaitFrameWhere { case _: ServerFrame.Opened => true; case _ => false }
        assert(reopened.isDefined, "session should survive unwatch/applied and re-watch")
      finally client.close()
    }
  }
