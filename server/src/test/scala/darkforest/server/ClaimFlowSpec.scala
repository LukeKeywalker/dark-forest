package darkforest.server

import darkforest.core.{ActorId, CommandId, ConversationId, ForestId, Intent}
import darkforest.screen.ObservedClaim
import darkforest.server.SyntheticClaimRequests.Rejection
import darkforest.wire.{Counter, Outcome, ServerFrame, WireIntent}
import munit.FunSuite
import ServerTestSupport.*

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.*

/**
 * Claim-flow behavior under the real decision path (server/contract.md §6/§9): serialization
 * of overlapping claims, rollback of a failed submit, claim durability across an app restart
 * (no leases — a claim persists until explicitly released), stale-release refusal, and the
 * stable [[SyntheticClaimRequests]] validation seam.
 *
 * The overlap tests use the test-only [[TestForest]] hooks (`holdSubmit`, `failNextSubmit`);
 * the production `PgStore` achieves the same overlap with real `SELECT … FOR UPDATE` locks.
 */
class ClaimFlowSpec extends FunSuite:

  private def result(frame: Option[ServerFrame]): Option[ServerFrame.Result] =
    frame.collect { case r: ServerFrame.Result => r }

  test("overlapping claims serialize: one wins, the other conflicts on the fresh revision") {
    val forest = new TestForest()
    val entered = new CountDownLatch(1) // ana's submit is inside the lock
    val gate = new CountDownLatch(1)    // release ana's submit
    forest.holdSubmit = Some(() => {
      entered.countDown()
      gate.await(5, TimeUnit.SECONDS)
      ()
    })
    withServer(testConfig(), forest) { server =>
      val ana = connectActor(server, "ana")
      val ben = connectActor(server, "ben")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        ben.sendClient(helloFrame()); ben.awaitFrame()

        // ana claims: her submit enters the hold (holding the store lock).
        ana.sendClient(claimFrame("cmd-race-ana", "conv-oak-target", 7L))
        assert(entered.await(5, TimeUnit.SECONDS), "ana's submit should be held inside the lock")

        // ben claims the same row while ana holds it: he queues behind the lock.
        ben.sendClient(claimFrame("cmd-race-ben", "conv-oak-target", 7L))

        gate.countDown() // ana commits Claimed(8); ben then decides against rev 8.

        result(ana.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }) match
          case Some(ServerFrame.Result(_, _, Outcome.Claimed, observed)) =>
            assertEquals(observed.owner, Some("ana"))
            assertEquals(observed.claimRev, Counter.of("8").get)
          case other => fail(s"expected ana's Claimed, got $other")

        result(ben.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }) match
          case Some(ServerFrame.Result(_, _, Outcome.Conflict, observed)) =>
            assertEquals(observed.owner, Some("ana"))
            assertEquals(observed.claimRev, Counter.of("8").get)
          case other => fail(s"expected ben's Conflict, got $other")

        assertEquals(forest.lookup(ActorId("ana"), ConversationId("conv-oak-target"))
          .map(_.claimRev), Some(8L))
      finally
        gate.countDown()
        ana.close()
        ben.close()
    }
  }

  test("a failed submit rolls back completely; a waiting contender wins on unchanged state") {
    val forest = new TestForest()
    forest.failNextSubmit = Some(new RuntimeException("synthetic db failure"))
    withServer(testConfig(), forest) { server =>
      val ana = connectActor(server, "ana")
      val ben = connectActor(server, "ben")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        ben.sendClient(helloFrame()); ben.awaitFrame()

        // ana's submit fails inside the transaction: no result frame, connection closed.
        ana.sendClient(claimFrame("cmd-fail", "conv-oak-target", 7L))
        assertEquals(ana.awaitFrame(3.seconds), None, "ana should see only the close")

        // Nothing was persisted: no state change, no receipt, no audit row.
        assertEquals(forest.lookup(ActorId("ana"), ConversationId("conv-oak-target"))
          .map(_.claimRev), Some(7L))
        assertEquals(forest.receipt(ActorId("ana"), CommandId("cmd-fail")), None)
        assertEquals(forest.audit(ForestId("main")).size, 0)

        // ben claims the pristine row and wins.
        ben.sendClient(claimFrame("cmd-after-fail", "conv-oak-target", 7L))
        result(ben.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }) match
          case Some(ServerFrame.Result(_, _, Outcome.Claimed, observed)) =>
            assertEquals(observed.owner, Some("ben"))
            assertEquals(observed.claimRev, Counter.of("8").get)
          case other => fail(s"expected ben's Claimed after rollback, got $other")
      finally
        ana.close()
        ben.close()
    }
  }

  test("a claim persists across an app restart — no leases, no expiry") {
    val forest = new TestForest()
    val sessions = new InMemorySessionStore()

    // Boot 1: ana claims the seeded target.
    withServer(testConfig(), forest, sessions) { server =>
      val ana = connectActor(server, "ana")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        ana.sendClient(claimFrame("cmd-restart", "conv-oak-target", 7L))
        result(ana.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false })
          .foreach(r => assertEquals(r.outcome, Outcome.Claimed))
      finally ana.close()
    }

    // Boot 2 (same store): the claim is still ana's at rev 8; her receipt still resolves.
    withServer(testConfig(), forest, sessions) { server =>
      val ben = connectActor(server, "ben")
      try
        ben.sendClient(helloFrame()); ben.awaitFrame()
        ben.sendClient(watchFrame())
        ben.awaitFrameWhere { case o: ServerFrame.Opened => true; case _ => false } match
          case Some(ServerFrame.Opened(_, _, _, _, _, nodes)) =>
            val target = nodes.find(_.id == "conv-oak-target").get
            assertEquals(target.claim.flatMap(_.owner), Some("ana"))
            assertEquals(target.claim.map(_.claimRev), Some(Counter.of("8").get))
          case other => fail(s"expected Opened after restart, got $other")
      finally ben.close()

      val ana = connectActor(server, "ana")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        ana.sendClient(lookupFrame("cmd-restart"))
        ana.awaitFrameWhere { case r: ServerFrame.Receipt => true; case _ => false } match
          case Some(ServerFrame.Receipt(_, outcome, observed, _)) =>
            assertEquals(outcome, Outcome.Claimed)
            assertEquals(observed.claimRev, Counter.of("8").get)
          case other => fail(s"expected the durable receipt after restart, got $other")
      finally ana.close()
    }
  }

  test("release then reclaim; a stale release fails without touching the owner") {
    withServer(testConfig()) { server =>
      val ana = connectActor(server, "ana")
      val ben = connectActor(server, "ben")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        ben.sendClient(helloFrame()); ben.awaitFrame()

        ana.sendClient(claimFrame("cmd-1", "conv-oak-target", 7L))
        result(ana.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false })
          .foreach(r => assertEquals(r.outcome, Outcome.Claimed))

        ana.sendClient(releaseFrame("cmd-2", "conv-oak-target", 8L))
        result(ana.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }) match
          case Some(ServerFrame.Result(_, _, Outcome.Released, observed)) =>
            assertEquals(observed.owner, None)
            assertEquals(observed.claimRev, Counter.of("9").get)
          case other => fail(s"expected Released, got $other")

        // A stale tab releases the already-released revision: conflict, no state change.
        ana.sendClient(releaseFrame("cmd-3", "conv-oak-target", 8L))
        result(ana.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }) match
          case Some(ServerFrame.Result(_, _, Outcome.Conflict, observed)) =>
            assertEquals(observed.owner, None) // unowned: no owner is leaked
            assertEquals(observed.claimRev, Counter.of("9").get)
          case other => fail(s"expected Conflict for the stale release, got $other")

        // ben reclaims the free row at the fresh revision.
        ben.sendClient(claimFrame("cmd-4", "conv-oak-target", 9L))
        result(ben.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }) match
          case Some(ServerFrame.Result(_, _, Outcome.Claimed, observed)) =>
            assertEquals(observed.owner, Some("ben"))
            assertEquals(observed.claimRev, Counter.of("10").get)
          case other => fail(s"expected ben's reclaim, got $other")
      finally
        ana.close()
        ben.close()
    }
  }

  test("claiming a non-failed conversation is blocked without owner leakage") {
    withServer(testConfig()) { server =>
      val ana = connectActor(server, "ana")
      try
        ana.sendClient(helloFrame()); ana.awaitFrame()
        // conv-oak-other is Growing: claim eligibility is lifecycle-ineligible ⇒ Blocked.
        ana.sendClient(claimFrame("cmd-growing", "conv-oak-other", 0L))
        result(ana.awaitFrameWhere { case r: ServerFrame.Result => true; case _ => false }) match
          case Some(ServerFrame.Result(_, _, Outcome.Blocked, observed)) =>
            assertEquals(observed.owner, None)
          case other => fail(s"expected Blocked for a growing conversation, got $other")
      finally ana.close()
    }
  }

  test("SyntheticClaimRequests validates synthetic claim request ids (stable seam)") {
    val forestId = ForestId("main")
    val claimIntent = WireIntent.ClaimConversation(ObservedClaim("conv-oak-target", 7L))

    // Happy path: claim and release translate to bound core commands.
    SyntheticClaimRequests.validate(forestId, "ana", "cmd-1", claimIntent) match
      case Right(command) =>
        assertEquals(command.forestId, forestId)
        assertEquals(command.actor, ActorId("ana"))
        assertEquals(command.commandId, CommandId("cmd-1"))
        assertEquals(command.conversationId, ConversationId("conv-oak-target"))
        assertEquals(command.intent, Intent.Claim(7L))
      case Left(rejection) => fail(s"a valid claim was rejected: $rejection")

    SyntheticClaimRequests.validate(forestId, "ben", "cmd-2",
      WireIntent.ReleaseClaim(ObservedClaim("conv-oak-target", 3L))) match
      case Right(command) => assertEquals(command.intent, Intent.Release(3L))
      case Left(rejection) => fail(s"a valid release was rejected: $rejection")

    // Closed rejections — structure only; semantics stay in Policy/Decision.
    assertEquals(SyntheticClaimRequests.validate(forestId, "", "cmd-1", claimIntent),
      Left(Rejection.MissingActor))
    assertEquals(SyntheticClaimRequests.validate(forestId, "ana", "", claimIntent),
      Left(Rejection.BadCommandId))
    assertEquals(SyntheticClaimRequests.validate(forestId, "ana", "x" * 129, claimIntent),
      Left(Rejection.BadCommandId))
    assertEquals(SyntheticClaimRequests.validate(forestId, "ana", "cmd\u0001", claimIntent),
      Left(Rejection.BadCommandId))
    assertEquals(SyntheticClaimRequests.validate(forestId, "ana", "cmd-1",
      WireIntent.ClaimConversation(ObservedClaim("conv oak", 7L))),
      Left(Rejection.BadConversationId))
    assertEquals(SyntheticClaimRequests.validate(forestId, "ana", "cmd-1",
      WireIntent.ClaimConversation(ObservedClaim("conv/../etc", 7L))),
      Left(Rejection.BadConversationId))
    assertEquals(SyntheticClaimRequests.validate(forestId, "ana", "cmd-1",
      WireIntent.HistoryRequested("conv-oak-target")),
      Left(Rejection.NotAClaimCommand))

    // A negative observed revision cannot even be constructed (core invariant); the server
    // branch is defensive. Verify the invariant holds rather than the unreachable branch.
    intercept[IllegalArgumentException](ObservedClaim("conv-oak-target", -1L))
  }
