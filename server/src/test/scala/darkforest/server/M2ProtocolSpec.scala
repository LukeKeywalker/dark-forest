package darkforest.server

import cats.effect.kernel.{Outcome => CEOutcome}
import cats.effect.syntax.all.*
import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import darkforest.core.{ActorId, AuditEntry, Command, CommandId, CommandOutcome, ConversationId, ConversationState, ConversationStatus, ForestId, ForestReadStore, HistoryCursor, HistoryEvent, HistoryPage, Intent, JournalEntry, NodeId, NodeKind, Receipt, Reply, ResolveResult, RoutingStamp, RoutingUpdate, RoutingWatch, TreeNode, WindowPage, WindowRequest, WorkspaceId}
import darkforest.screen.m2.{BandKind, ZoomStage}
import darkforest.wire.{ClaimOwner, Counter, M2ClientFrame, M2PatchOp, M2ResetReason, M2ServerFrame, Outcome, ServerFrame}
import munit.FunSuite
import M2TestSupport.*
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.*

/**
 * M2 progressive-forest protocol behavior against the REAL Ember app (server/m2-contract.md,
 * AMENDED): capability negotiation, single-read staged snapshots in deterministic DFS order
 * (geometry without labels, labels overlaying the same slots, overscan surrounding), atomic
 * baseline install with page.head + read-time coverage (tail race), generation cancel/drop,
 * keyed live patches (claim/reorder/newRoots/anchorLost), reserve-before-enqueue credit with
 * strict-FIFO ACKs, stalled-reader disconnect, independent history (unchanged pages never
 * re-emitted), resolve pinning, journal-gap resets of BOTH slots, timer-driven stale-badge
 * patching, oversize resets, grant revocation, idle-tick zero-DB and numeric-only metrics.
 *
 * Determinism: the fixture order is A's published SyntheticForest DFS order; every wait is
 * bounded; topology changes go through the store's synchronous hooks; the snapshot tail race
 * is exercised with a held window read (M2TestForest gate).
 */
class M2ProtocolSpec extends FunSuite:

  private val forestId = ForestId("main")

  /** ana's full DFS order over the seeded fixture (m2-reads.md §2), hidden/maple excluded. */
  private val expectedDfs: List[String] =
    List("n-oak-b", "n-oak-b-1", "n-oak-a", "n-oak-a-2", "n-oak-a-1", "n-oak-a-1-1", "n-oak-old")

  private def connectM2(server: StartedM2Server, actor: String, clientId: String = "m2:test-client"): M2WsClient =
    val client = M2WsClient.connected(server, actor)
    client.sendM1(helloM2(clientId))
    // welcome, then m2.supported (capability opens ONLY for the m2: prefix).
    client.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
      .getOrElse(fail(s"expected welcome for $actor"))
    client.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
      .getOrElse(fail(s"expected m2.supported for $clientId"))
    client

  /** Byte-accurate ACK of one consumed part (window: its watermark; history: through=0). */
  private def ackOf(client: M2WsClient, frame: M2ServerFrame, bytes: Int): Unit =
    frame match
      case M2ServerFrame.Opened(sub, gen, _, _, _, _, watermark, _) =>
        client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, bytes))
      case M2ServerFrame.Chunk(sub, gen, _, _, _, _, watermark, _) =>
        client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, bytes))
      case M2ServerFrame.Patch(sub, gen, _, _, through, _, _) =>
        client.sendM2(M2ClientFrame.Applied(sub, gen, through, bytes))
      case M2ServerFrame.HistoryPage(sub, gen, _, _, _, _) =>
        client.sendM2(M2ClientFrame.Applied(sub, gen, Counter.of("0").get, bytes))
      case _ => () // ready/reset/resolve/anchorLost are NOT acked (contract §3)

  private def isPartOrReady(f: M2ServerFrame): Boolean = f match
    case _: M2ServerFrame.Opened => true
    case _: M2ServerFrame.Chunk  => true
    case _: M2ServerFrame.Patch  => true
    case _: M2ServerFrame.Ready  => true
    case _                       => false

  /**
   * Drain the window slot with byte-accurate ACKs until `ready` (or a reset). Returns the
   * ready frame; every consumed part/patch was ACKed with its actual encoded byte count.
   */
  private def ackUntilReady(client: M2WsClient): Option[M2ServerFrame.Ready] =
    val deadline = System.nanoTime() + Timeout.toNanos
    var ready: Option[M2ServerFrame.Ready] = None
    var stopped = false
    while ready.isEmpty && !stopped && System.nanoTime() < deadline do
      val remaining = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
      client.awaitM2WithBytes(isPartOrReady, FiniteDuration(remaining, MILLISECONDS)).foreach {
        case (frame: M2ServerFrame.Ready, _) => ready = Some(frame)
        case (frame: M2ServerFrame.Reset, _) => stopped = true
        case (frame, bytes)                  => ackOf(client, frame, bytes)
      }
    ready

  private def openWindow(
      client: M2WsClient,
      subId: String = "w",
      generation: String = "1",
      anchor: Option[String] = None,
      before: Int = 0,
      after: Int = 6,
      stage: ZoomStage = ZoomStage.Full,
  ): Option[M2ServerFrame.Ready] =
    client.sendM2(watchFrame(subId = subId, generation = generation, anchor = anchor,
      before = before, after = after, stage = stage))
    ackUntilReady(client)

  private def partFrames(raw: List[String]): List[(BandKind, List[darkforest.wire.M2NodeRecord])] =
    raw.flatMap { text =>
      M2TestSupport.decodeServerM2(text).collect {
        case M2ServerFrame.Opened(_, _, _, _, _, band, _, nodes) => (band, nodes)
        case M2ServerFrame.Chunk(_, _, _, _, _, band, _, nodes)  => (band, nodes)
      }
    }

  /** Sanitized: true when ANY raw frame carries a NewRoots count hint (kind/count only). */
  private def framesHintNewRoots(texts: List[String]): Boolean =
    texts.exists(text => M2TestSupport.decodeServerM2(text).exists {
      case M2ServerFrame.Patch(_, _, _, _, _, _, ops) =>
        ops.exists { case M2PatchOp.NewRoots(_) => true; case _ => false }
      case _ => false
    })

  /** Sanitized frame-kind labels for failure messages — NEVER raw frames or payloads. */
  private def sanitizedFrameKinds(texts: List[String]): List[String] =
    texts.map(text => M2TestSupport.decodeServerM2(text) match
      case Some(_: M2ServerFrame.Patch) => "Patch"
      case Some(_: M2ServerFrame.Reset) => "Reset"
      case Some(_)                     => "Other"
      case None                        => "Undecodable")

  /**
   * Deterministic settle barrier (never a fixed sleep guess): drain any frames the pending
   * change legitimately produced, then require the stream quiet, so the server's refresh has
   * certainly run before the caller inspects `rawReceived`.
   */
  private def awaitSettled(client: M2WsClient,
      bound: FiniteDuration = FiniteDuration(2, SECONDS)): Unit =
    val deadline = System.nanoTime() + bound.toNanos
    var settled = false
    while !settled && System.nanoTime() < deadline do
      settled = client.awaitFrame(FiniteDuration(120, MILLISECONDS)).isEmpty

  /** Deterministic barrier: wait until at least `n` waiters have coalesced onto a flight
   *  (yields to the scheduler; IO.defer keeps the bounded retry from building a deep stack).
   *  NEVER a fixed sleep: it observes the runtime's REAL coalescing counter. */
  private def awaitJoins(runtime: M2Runtime, n: Long): IO[Unit] =
    val deadline = System.nanoTime() + FiniteDuration(3, SECONDS).toNanos
    def loop: IO[Unit] =
      IO.defer(runtime.windowFlightJoinsForTests.flatMap {
        case j if j >= n => IO.unit
        case _ =>
          if System.nanoTime() >= deadline then
            IO.raiseError(new RuntimeException("a coalesced waiter did not join within the bound"))
          else IO.cede *> loop // IO.cede (CE3 cooperative yield) + IO.defer: NO eager recursion
      })
    loop

  /** A minimal synthetic window page for the singleflight unit tests (value is irrelevant;
   *  only IDENTITY/sharing of the read RESULT is under test). */
  private def synthPage(head: Long): WindowPage =
    WindowPage(ForestId("main"), "synthetic", Nil, anchorHit = false,
      anchorNeighbor = None, hasMoreBefore = false, hasMoreAfter = false, head = head,
      topRoot = None)

  /** A synthetic page for the coverage-proof trust-gate unit tests (explicit stamp + proof). */
  private def synthCoveragePage(
      forestId: ForestId,
      head: Long,
      stamp: Option[RoutingStamp],
      proof: Option[darkforest.core.WindowCoverage],
  ): WindowPage =
    WindowPage(forestId, "synthetic", Nil, anchorHit = false,
      anchorNeighbor = None, hasMoreBefore = false, hasMoreAfter = false, head = head,
      topRoot = None, routingStamp = stamp, coverageProof = proof)

  // ------------------------------------------------------------------ capability

  test("m2: hello gets welcome then m2.supported; a plain hello never does") {
    withM2Server() { server =>
      val progressive = M2WsClient.connected(server, "ana")
      try
        progressive.sendM1(helloM2("m2:probe-1"))
        progressive.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          .getOrElse(fail("expected welcome"))
        val supported = progressive.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
          .getOrElse(fail("expected m2.supported for the m2: prefix"))
        supported match
          case M2ServerFrame.Supported(stages, maxRows, historyLimit, budgetBytes) =>
            assertEquals(stages, List(ZoomStage.Aggregate, ZoomStage.Compact, ZoomStage.Full))
            assertEquals(maxRows, darkforest.wire.M2Protocol.Limits.MaxWindowRows)
            assertEquals(historyLimit, 200)
            assertEquals(budgetBytes, darkforest.wire.M2Protocol.Limits.RetainedBudgetBytes)
          case other => fail(s"unexpected supported frame: $other")

        // A plain (non-m2:) client stays on the pure M1 flow: no m2.supported, ever.
        val plain = M2WsClient.connected(server, "ben")
        try
          plain.sendM1(darkforest.wire.ClientFrame.Hello("test-client"))
          plain.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
            .getOrElse(fail("expected welcome"))
          assertEquals(plain.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false },
            FiniteDuration(300, MILLISECONDS)), None, "a plain client must never receive m2.supported")
          // And an m2.* frame from a plain client is a protocol violation: refuse + close.
          plain.sendM2(watchFrame())
          plain.awaitM1({ case ServerFrame.Refuse(_) => true; case _ => false })
            .getOrElse(fail("expected refuse for m2 frame from a plain client"))
          assertEquals(plain.awaitFrame(FiniteDuration(2, SECONDS)), None, "expected close after refuse")
        finally plain.close()
      finally progressive.close()
    }
  }

  test("m1 watch from a progressive client is refused (no dual M1/M2 views)") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        client.sendM1(watchFrameFromServerTestSupport())
        client.awaitM1({ case ServerFrame.Refuse(_) => true; case _ => false })
          .getOrElse(fail("expected refuse for the M1 watch on a progressive socket"))
        assertEquals(client.awaitFrame(FiniteDuration(2, SECONDS)), None, "expected close after refuse")
      finally client.close()
    }
  }

  private def watchFrameFromServerTestSupport(): darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.Watch("sub-1", Counter.of("1").get, None, 50, 10, "workspace-v1")

  // ------------------------------------------------------------------ staged snapshot (ONE read)

  test("window snapshot: ONE read staged as geometry (no labels) + labels overlaying the SAME slots + DFS order") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        client.sendM2(watchFrame(after = 6))
        val ready = ackUntilReady(client).getOrElse(fail("expected ready"))
        val parts = partFrames(client.rawReceived.synchronized(client.rawReceived.toList))
        assert(parts.nonEmpty, s"expected snapshot parts, got ${client.rawReceived.toList}")
        // seq starts at 0 and increments by exactly 1; total fixed at open.
        val seqs = client.rawReceived.synchronized(client.rawReceived.toList).flatMap { text =>
          M2TestSupport.decodeServerM2(text).collect {
            case M2ServerFrame.Opened(_, _, seq, _, _, _, _, _) => seq
            case M2ServerFrame.Chunk(_, _, seq, _, _, _, _, _)  => seq
          }
        }
        assertEquals(seqs, seqs.indices.toList)
        // Painting order: geometry first, then labels overlaying the SAME slots.
        val bands = parts.map(_._1)
        assertEquals(bands.head, BandKind.Geometry)
        assert(bands.contains(BandKind.Labels), s"expected a labels band, got $bands")
        // Consistent stage + watermark across all parts (readiness validation rule 3).
        val stages = client.rawReceived.synchronized(client.rawReceived.toList).flatMap { text =>
          M2TestSupport.decodeServerM2(text).collect {
            case f: M2ServerFrame.Opened => f.stage
            case f: M2ServerFrame.Chunk  => f.stage
          }
        }
        assertEquals(stages.distinct, List(ZoomStage.Full))
        val watermarks = client.rawReceived.synchronized(client.rawReceived.toList).flatMap { text =>
          M2TestSupport.decodeServerM2(text).collect {
            case f: M2ServerFrame.Opened => f.watermark.toString
            case f: M2ServerFrame.Chunk  => f.watermark.toString
          }
        }
        assertEquals(watermarks.distinct.length, 1)

        // The seeded forest fits the window: geometry is DFS order WITHOUT labels; the
        // labels band carries the SAME ids/slots enriched (claim badge lives there).
        val geometry = parts.filter(_._1 == BandKind.Geometry).flatMap(_._2)
        val labels = parts.filter(_._1 == BandKind.Labels).flatMap(_._2)
        assertEquals(geometry.map(_.id), expectedDfs)
        assertEquals(geometry.map(_.slot), (0 until expectedDfs.length).toList)
        geometry.foreach { row =>
          assertEquals(row.badge, "", "geometry MUST NOT contain labels")
          assertEquals(row.assignment, None)
          assertEquals(row.claim, None, "geometry MUST NOT contain claim labels")
        }
        assertEquals(labels.map(_.id), geometry.map(_.id), "labels overlay the SAME slots")
        assertEquals(labels.map(_.slot), geometry.map(_.slot))
        labels.find(_.id == "n-oak-a").foreach { root =>
          assertEquals(root.conversation, Some("conv-oak-target"), "roots carry the canonical conversation")
          assertEquals(root.depth, 0)
          assertEquals(root.claim.map(b => (b.owner, b.claimRev.raw)), Some((None, "7")),
            "authorized roots always carry the claim badge, including when free")
        }
        labels.find(_.id == "n-oak-b-1").foreach { child =>
          assertEquals(child.parent, Some("n-oak-b"))
          assertEquals(child.depth, 1)
          assertEquals(child.claim, None, "runs never carry their own claim")
          assertEquals(child.conversation, None, "conversation is sent ONLY on root records")
        }

        // Ready flags: anchor=null (top) reports a hit; the seeded forest fits the window.
        ready match
          case M2ServerFrame.Ready(_, _, _, watermark, anchorHit, neighbor, hasMoreBefore, hasMoreAfter) =>
            assertEquals(anchorHit, true)
            assertEquals(neighbor, None)
            assertEquals(hasMoreBefore, false)
            assertEquals(hasMoreAfter, false)
            assertEquals(watermark.toString, watermarks.head)
          case other => fail(s"unexpected ready shape: $other")
      finally client.close()
    }
  }

  test("aggregate stage is roots-only with aggregate counts and NO claim/labels") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        client.sendM2(watchFrame(subId = "agg", generation = "1", stage = ZoomStage.Aggregate))
        ackUntilReady(client).getOrElse(fail("expected ready (aggregate)"))
        val parts = partFrames(client.rawReceived.synchronized(client.rawReceived.toList))
        val geometry = parts.filter(_._1 == BandKind.Geometry).flatMap(_._2)
        assertEquals(geometry.map(_.id), List("n-oak-b", "n-oak-a", "n-oak-old"))
        geometry.find(_.id == "n-oak-a").foreach { root =>
          assertEquals(root.aggregateRuns, Some(3), "n-oak-a has 3 visible descendant rows")
          assert(root.aggregateActivity.isDefined)
          assertEquals(root.claim, None, "aggregate rows carry no claim badge")
          assertEquals(root.badge, "", "aggregate rows carry no labels")
        }
      finally client.close()
    }
  }

  test("adjacent windows agree on the overlap rows (read laws)") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        client.sendM2(watchFrame(subId = "w1", generation = "1", after = 3))
        ackUntilReady(client).getOrElse(fail("expected ready w1"))
        val w1 = partFrames(client.rawReceived.synchronized(client.rawReceived.toList))
          .filter(_._1 == BandKind.Geometry).flatMap(_._2).map(r => r.id -> r).toMap
        assert(w1.keySet.subsetOf(expectedDfs.toSet) && w1.nonEmpty)

        client.rawReceived.synchronized(client.rawReceived.clear())
        client.sendM2(watchFrame(subId = "w2", generation = "2",
          anchor = Some("n-oak-a"), before = 1, after = 1))
        ackUntilReady(client).getOrElse(fail("expected ready w2"))
        val w2 = partFrames(client.rawReceived.synchronized(client.rawReceived.toList))
          .filter(_._1 == BandKind.Geometry).flatMap(_._2).map(r => r.id -> r).toMap
        val overlap = w1.keySet.intersect(w2.keySet)
        assert(overlap.nonEmpty, "adjacent windows must share the overlap rows")
        overlap.foreach { id =>
          assertEquals(w2(id).state, w1(id).state)
          assertEquals(w2(id).conversation, w1(id).conversation)
          assertEquals(w2(id).born, w1(id).born)
        }
      finally client.close()
    }
  }
  // ------------------------------------------------------------------ generations

  test("generation rules: same/older generations have no effect; a newer generation replaces") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, generation = "1").getOrElse(fail("expected ready gen1"))
        // Same generation re-watch: superseded/stale — no frames at all.
        client.sendM2(watchFrame(subId = "w", generation = "1"))
        assert(client.awaitQuiet(FiniteDuration(300, MILLISECONDS)),
          "a same-generation re-watch must not emit anything")
        // Newer generation replaces the window (stage change via advanced generation).
        client.rawReceived.synchronized(client.rawReceived.clear())
        client.sendM2(watchFrame(subId = "w", generation = "2", stage = ZoomStage.Compact))
        val compactReady = ackUntilReady(client).getOrElse(fail("expected ready gen2"))
        assertEquals(compactReady.stage, ZoomStage.Compact)
        // Older generation after a newer one: discarded before touching state.
        client.rawReceived.synchronized(client.rawReceived.clear())
        client.sendM2(watchFrame(subId = "w", generation = "1", stage = ZoomStage.Full))
        assert(client.awaitQuiet(FiniteDuration(300, MILLISECONDS)),
          "an older generation must not emit anything")
      finally client.close()
    }
  }

  test("superseded queued content is DROPPED, not just state: gen1 frames never follow a gen2 open") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        // Two watches back-to-back WITHOUT reading: the newer generation must cancel the
        // in-flight snapshot AND drop its queued content from the outbound buffer.
        client.sendM2(watchFrame(subId = "w", generation = "1", after = 6))
        client.sendM2(watchFrame(subId = "w", generation = "2", after = 6))
        val deadline = System.nanoTime() + Timeout.toNanos
        var sawGen2Open = false
        var violation = false
        var ready2 = false
        while !ready2 && !violation && System.nanoTime() < deadline do
          val remaining = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
          client.awaitM2WithBytes(isPartOrReady, FiniteDuration(remaining, MILLISECONDS)).foreach {
            case (M2ServerFrame.Opened("w", gen, _, _, _, _, _, _), bytes)
              if gen.raw == "1" && sawGen2Open =>
              violation = true // a gen1 part ARRIVED AFTER the gen2 open: not dropped
            case (M2ServerFrame.Opened("w", gen, _, _, _, _, _, _), bytes) if gen.raw == "2" =>
              sawGen2Open = true
              client.sendM2(M2ClientFrame.Applied("w", gen, Counter.of("0").get, bytes))
            case (frame, bytes) => ackOf(client, frame, bytes)
          }
          // ready detection:
          client.awaitM2({ case _: M2ServerFrame.Ready => true; case _ => false },
            FiniteDuration(10, MILLISECONDS)).foreach(r => ready2 = true)
        assert(!violation, "superseded gen1 content must be dropped from the outbound buffer")
        assert(ready2, "the gen2 snapshot must still complete")
      finally client.close()
    }
  }

  // ------------------------------------------------------------------ live patches

  test("claim rides the M1 family and lands as a keyed M2 claim patch with strict +1 counters") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        // Mutations stay on the M1 family: claim/release/receipt semantics are unchanged.
        client.sendM1(darkforest.wire.ClientFrame.Command("cmd-1", None,
          darkforest.wire.WireIntent.ClaimConversation(
            darkforest.screen.ObservedClaim("conv-oak-target", 7L))))
        client.awaitM1({
          case ServerFrame.Result("cmd-1", _, Outcome.Claimed, badge) =>
            badge.owner.contains("ana") && badge.claimRev.raw == "8"
          case _ => false
        }).getOrElse(fail("expected Claimed result for cmd-1"))

        // The journal wake produces ONE coalesced patch: base 0 (ZERO baseline), next 1,
        // through = the DB head (independent axis), Claim op with the fresh revision.
        client.awaitM2({
          case M2ServerFrame.Patch("w", gen, base, next, through, _, ops)
            if gen.raw == "1" && base.raw == "0" && next.raw == "1" =>
            ops.exists {
              case M2PatchOp.Claim("n-oak-a", ClaimOwner.Owned("ana"), rev) => rev.raw == "8"
              case _ => false
            }
          case _ => false
        }).getOrElse(fail(s"expected a claim patch on the window slot, got: " +
          client.rawReceived.synchronized(client.rawReceived.toList).mkString("|").take(600)))

        // Second change: release as the owner; the projection counter advances strictly +1
        // and NEVER reuses a counter (base == previous next).
        client.sendM1(darkforest.wire.ClientFrame.Command("cmd-2", None,
          darkforest.wire.WireIntent.ReleaseClaim(
            darkforest.screen.ObservedClaim("conv-oak-target", 8L))))
        client.awaitM1({ case ServerFrame.Result("cmd-2", _, Outcome.Released, _) => true; case _ => false })
          .getOrElse(fail("expected Released result for cmd-2"))
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, base, next, _, _, ops)
            if base.raw == "1" && next.raw == "2" =>
            ops.exists {
              case M2PatchOp.Claim("n-oak-a", ClaimOwner.Unset, rev) => rev.raw == "9"
              case _ => false
            }
          case _ => false
        }).getOrElse(fail(s"expected the release patch with base=1 next=2, got: " +
          client.rawReceived.synchronized(client.rawReceived.toList).mkString("|").takeRight(900)))
      finally client.close()
    }
  }

  test("severity reorder and topology removal produce keyed patch ops in DFS order") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, anchor = Some("n-oak-a"), before = 2, after = 3)
          .getOrElse(fail("expected ready"))
        // Branch-severity reorder of a run under the anchor (displacement: sev 1 sorts
        // below n-oak-a-1's 5). The reorder op + displaced upserts ride one patch.
        server.forest.updateSeverity(NodeId("n-oak-a-2"), 1L)
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) =>
            ops.exists { case M2PatchOp.Reorder("n-oak-a-2", _, _, 1) => true; case _ => false }
          case _ => false
        }).getOrElse(fail("expected a reorder patch for n-oak-a-2"))

        // Removing a run under the anchor emits a keyed removal.
        server.forest.removeNode(NodeId("n-oak-a-2"))
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) =>
            ops.contains(M2PatchOp.Remove("n-oak-a-2"))
          case _ => false
        }).getOrElse(fail("expected a removal patch for n-oak-a-2"))
      finally client.close()
    }
  }

  test("offscreen NewRoots uses the actual newest keys; removing a root never inflates it") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        // Scrolled reader: anchor on the DEEPEST run, minimal window. The seeded forest
        // is tiny, so a batch of new roots lands FAR above the anchor — beyond the ±32
        // extended margin — i.e. genuinely offscreen.
        val ready = openWindow(client, anchor = Some("n-oak-a-1-1"), before = 0, after = 0)
          .getOrElse(fail("expected ready"))
        // Deep-view accounting, part 1: the SEEDED forest fits this minimal window in
        // both directions (the batch below makes it genuinely bounded).
        assert(!ready.hasMoreBefore && !ready.hasMoreAfter,
          s"the seeded forest must fit this minimal window, got $ready")
        // 40 brand-new roots (birth 900+ — all newer than every seeded root): with the
        // extended margin ~13 of them are off the fresh page; the bounded roots-only
        // probe + baseline root-key set difference announce exactly those (the ACTUAL
        // offscreen newest keys — no insertion has to still be inside the page).
        server.forest.addNodesBatch((0 until 40).toList.map { i =>
          TreeNode(NodeId(s"n-oak-new-$i"), forestId, WorkspaceId("oak"),
            darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
            ConversationStatus.Growing, archived = false, hidden = false,
            birth = 900L + i, severity = 0L)
        })
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) =>
            val hint = ops.exists { case M2PatchOp.NewRoots(count) => count >= 1; case _ => false }
            if !hint then false
            else
              // The count hint carries NO slot information: the actual slots are never
              // shifted by it — surviving rows are never removed AND re-added in the
              // same patch (that would shift the client's slot order); rows that fell
              // off the bounded page are removed exactly once.
              val removed = ops.collect { case M2PatchOp.Remove(id) => id }
              val upserted = ops.collect { case M2PatchOp.Upsert(n) => n.id }
              removed.intersect(upserted).isEmpty
          case _ => false
        }).getOrElse(fail("expected a NewRoots patch for the offscreen new roots"))

        // Removing an ANNOUNCED OFFSCREEN new root (n-oak-new-39 — the newest root,
        // rank 0, far above the page's first visible row) must NEVER announce a
        // NewRoots hint: the hint was absorbed into the slot's announced set and the
        // difference runs FROM the probe (the removed root is gone from it). NOTE: the
        // anchor-relative window SLIDES by one row when an above-anchor rank vanishes
        // (a plain upsert patch is legitimate and expected) — the invariant is the
        // ABSENCE OF THE HINT, not frame silence.
        val framesBeforeRemoval =
          client.rawReceived.synchronized(client.rawReceived.length)
        server.forest.removeNode(NodeId("n-oak-new-39"))
        // Deterministic settle barrier: drain any legitimate slide frames, then require
        // quiet — never a fixed sleep guess.
        awaitSettled(client)
        val framesAfterRemoval =
          client.rawReceived.synchronized(client.rawReceived.toList).drop(framesBeforeRemoval)
        val hintedNewRoots = framesHintNewRoots(framesAfterRemoval)
        assert(!hintedNewRoots,
          s"removing an announced offscreen root must never announce NewRoots " +
            s"(sanitized: ${framesAfterRemoval.length} frames, " +
            s"kinds=${sanitizedFrameKinds(framesAfterRemoval)})")

        // Deep-view accounting, part 2: re-read the SAME deep view with a NEW
        // generation — 39 newer roots still sit FAR above the anchor, so the
        // page-derived hasMoreBefore MUST be true. hasMore is never recomputed from
        // patch ops (the NewRoots count hint carries no slot information and shifts
        // no actual slots).
        val reread = openWindow(client, generation = "2", anchor = Some("n-oak-a-1-1"),
            before = 0, after = 0)
          .getOrElse(fail("expected ready for the deep re-read"))
        assert(reread.hasMoreBefore,
          s"newer roots above the anchor must make hasMoreBefore true, got $reread")

        // Removing the anchor's subtree: the retained anchor disappears => AnchorLost with
        // the deterministic neighbor (or null for a client-side fallback).
        server.forest.removeNode(NodeId("n-oak-a"))
        client.awaitM2({
          case M2ServerFrame.AnchorLost("w", _, "n-oak-a-1-1", _) => true
          case _                                                => false
        }).getOrElse(fail("expected AnchorLost for the removed anchor n-oak-a-1-1"))
      finally client.close()
    }
  }

  test("offscreen NewRoots high-water key: one insertion is exactly one, deletions never inflate, rescan idempotent") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        // MANY pre-existing offscreen roots planted BEFORE the baseline (far above the deep
        // anchor, beyond the extended margin): they form the baseline high-water key (their
        // immutable births) and are NEVER announced as new on the first insert.
        server.forest.addNodesBatch((0 until 40).toList.map { i =>
          TreeNode(NodeId(s"n-oak-hw-$i"), forestId, WorkspaceId("oak"),
            darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
            ConversationStatus.Growing, archived = false, hidden = false,
            birth = 900L + i, severity = 0L)
        })
        openWindow(client, anchor = Some("n-oak-a-1-1"), before = 0, after = 0)
          .getOrElse(fail("expected ready"))

        // (a) A SINGLE insertion above the anchor => EXACTLY ONE new offscreen root: the 40
        //     pre-existing offscreen roots are anchored by the high-water key, so they are
        //     never re-announced and the count cannot inflate.
        server.forest.addNode(TreeNode(NodeId("n-oak-hw-one"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false,
          birth = 950L, severity = 0L))
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) =>
            ops.collect { case M2PatchOp.NewRoots(count) => count }.sum == 1
          case _ => false
        }).getOrElse(fail("expected EXACTLY one NewRoots hint for the single insertion"))

        // (c) Rescan idempotence: re-reading the same deep view re-anchors the key at the
        //     current newest root and must NOT re-announce the already-absorbed roots.
        val beforeRescan = client.rawReceived.synchronized(client.rawReceived.length)
        openWindow(client, generation = "2", anchor = Some("n-oak-a-1-1"), before = 0, after = 0)
          .getOrElse(fail("expected ready for the rescan"))
        val rescanFrames =
          client.rawReceived.synchronized(client.rawReceived.toList).drop(beforeRescan)
        assert(!framesHintNewRoots(rescanFrames),
          s"rescan must be idempotent (no re-announce of absorbed roots); sanitized kinds=" +
            sanitizedFrameKinds(rescanFrames))

        // (b) Deleting the NEWEST root must never announce a hint — even though the older
        //     pre-existing roots now rise into the roots-only probe (their births sit BELOW
        //     the high-water key, so they are not "new").
        val beforeDeletion = client.rawReceived.synchronized(client.rawReceived.length)
        server.forest.removeNode(NodeId("n-oak-hw-one"))
        awaitSettled(client) // deterministic settle barrier (drain legitimate frames + quiet)
        val deletionFrames =
          client.rawReceived.synchronized(client.rawReceived.toList).drop(beforeDeletion)
        assert(!framesHintNewRoots(deletionFrames),
          s"deleting the newest root must never announce NewRoots even as older roots enter " +
            s"the probe (sanitized: ${deletionFrames.length} frames, " +
            s"kinds=${sanitizedFrameKinds(deletionFrames)})")

        // (d) hasMore revalidation near the edge: after the deletion the deep view still has
        //     40 pre-existing roots FAR above the anchor => a fresh read revalidates
        //     hasMoreBefore = true (never stale; never recomputed from count hints).
        val edge = openWindow(client, generation = "3", anchor = Some("n-oak-a-1-1"),
            before = 0, after = 0).getOrElse(fail("expected ready for the edge re-read"))
        assert(edge.hasMoreBefore,
          "pre-existing roots above the anchor must keep hasMoreBefore true after the " +
            "deletion (hasMore is page-derived, never stale)")
      finally client.close()
    }
  }

  test("in-page new roots are ABSORBED into the high-water key: a later displacement never re-announces them (no double count)") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        // DETERMINISTIC, INDEPENDENTLY COUNTABLE LAYOUT (correction: the earlier "exactly
        // 8" guess anchored on the DEEP seeded node, whose 32 rows above it are the
        // NEAREST rows — not the newest — and M2Diff re-Upserts moved survivors, so upserts
        // != new additions). Here a FRESH anchor (birth 800) carries EXACTLY 27 newer
        // childless roots (801..827); the seeded forest's 7 visible rows (births 50..210)
        // ALL sit BELOW the anchor, so the 32-row margin above it is filled SOLELY by the
        // preseeded rows + the inserted batches. Every count below is arithmetic on this
        // layout, not an engine-ordering hypothesis.
        val anchorId = "n-cnt-anchor"
        server.forest.addNodesBatch(
          TreeNode(NodeId(anchorId), forestId, WorkspaceId("oak"),
            darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
            ConversationStatus.Growing, archived = false, hidden = false, birth = 800L,
            severity = 0L) ::
          (801L to 827L).map(i => TreeNode(NodeId(s"n-cnt-row-$i"), forestId,
            WorkspaceId("oak"), darkforest.core.ConversationId("conv-oak-other"),
            NodeKind.Root, None, ConversationStatus.Growing, archived = false,
            hidden = false, birth = i, severity = 0L)).toList
        )
        openWindow(client, anchor = Some(anchorId), before = 0, after = 0)
          .getOrElse(fail("expected ready"))

        // TRUSTED PRIOR IDs: the server's ACTUAL baseline snapshot (every band,
        // de-duplicated). Slots are page-relative DFS indices, so inserting rows above
        // shifts every survivor and M2Diff re-Upserts them; a blind "all upserts are new
        // arrivals" reading would over-count. Excluding the trusted prior IDs is PRECISE
        // (NOT a relaxed assertion): only genuinely-new ids may appear in the patch.
        val priorIds =
          partFrames(client.rawReceived.synchronized(client.rawReceived.toList))
            .flatMap(_._2.map(_.id)).toSet

        // PHASE 1: 5 new roots (900..904) sort ABOVE the 27 preseeded rows but land
        // INSIDE the 32-row margin (27 + 5 = 32 exactly). They are genuine NEW ARRIVALS:
        // EXACTLY their 5 upserts and ZERO hints (count 0 — all in-page). The high-water
        // key ABSORBS birth 904 (the in-page maximum) so a later displacement can NEVER
        // re-announce them.
        val inPageIds = (900L to 904L).map(i => s"n-cnt-inpage-$i").toSet
        server.forest.addNodesBatch((900L to 904L).map(i =>
          TreeNode(NodeId(s"n-cnt-inpage-$i"), forestId, WorkspaceId("oak"),
            darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
            ConversationStatus.Growing, archived = false, hidden = false, birth = i,
            severity = 0L)).toList)
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) =>
            val newlyArrived =
              ops.collect { case M2PatchOp.Upsert(n) => n.id }.toSet -- priorIds
            newlyArrived == inPageIds &&
              !ops.exists { case M2PatchOp.NewRoots(_) => true; case _ => false }
          case _ => false
        }).getOrElse(fail(
          "expected EXACTLY the 5 newly-arrived in-page upserts (900..904) and ZERO " +
            "NewRoots hints; reshuffled survivors are excluded via the trusted prior-ID " +
            "set — never by relaxing the count"))

        // PHASE 2 (ONE batch): 5 INTERMEDIATE roots (850..854) + the 8 NEWEST (910..917).
        // Above the anchor the rows now sort 917..900 (13), then 854..850 (5), then
        // 827..801 (27). The 32-row margin keeps the 32 NEAREST rows above the anchor
        // (854..850 + 827..801); the absorbed 900..904 are DISPLACED OUT and the 8 newest
        // stay offscreen. The bounded depth-1 probe (anchor=None, after=32 => the top 33
        // rows) still sees BOTH batches, but the high-water key (904) EXCLUDES the older
        // 900..904 => EXACTLY 8 hints (the 8 newest), NEVER 13 (8 newest + the 5 absorbed
        // re-announced — the double count this test exists to prevent).
        val displacedIds = (900L to 904L).map(i => s"n-cnt-inpage-$i").toSet
        val midIds = (850L to 854L).map(i => s"n-cnt-mid-$i").toSet
        server.forest.addNodesBatch(
          ((850L to 854L) ++ (910L to 917L)).map(i =>
            TreeNode(NodeId(if i <= 854L then s"n-cnt-mid-$i" else s"n-cnt-top-$i"),
              forestId, WorkspaceId("oak"),
              darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
              ConversationStatus.Growing, archived = false, hidden = false, birth = i,
              severity = 0L)).toList)
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) =>
            val hint = ops.collect { case M2PatchOp.NewRoots(c) => c }.sum
            val removed = ops.collect { case M2PatchOp.Remove(id) => id }.toSet
            val upserted = ops.collect { case M2PatchOp.Upsert(n) => n.id }.toSet
            hint == 8 && displacedIds.subsetOf(removed) && midIds.subsetOf(upserted)
          case _ => false
        }).getOrElse(fail(
          "expected EXACTLY 8 offscreen NewRoots (the 8 newest 910..917), the displaced " +
            "900..904 DROPPED, and the 5 intermediate 850..854 upserted; a count of 13 " +
            "would mean the absorbed in-page batch was re-announced (key not absorbed)"))
      finally client.close()
    }
  }

  test("snapshot/watermark race: a roots-probe STRADDLING the window read DELAYS — never guesses a hint for an in-page root") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        // Deep window, minimal margin: the extended read covers ±32 rows around the anchor.
        openWindow(client, anchor = Some("n-oak-a-1-1"), before = 0, after = 0)
          .getOrElse(fail("expected ready"))

        // Arm the gate at POST-CAPTURE: the next window read captures its consistent
        // snapshot and then HOLDS. Commit X (changes the top root, so the refresh WILL
        // probe), then root Y lands AFTER the held read's capture but BEFORE the probe
        // read: the probe sees a root the window read never captured.
        val (entered, release) = server.forest.holdWindowRead(M2WindowReadGateStage.PostCapture)
        server.forest.addNode(TreeNode(NodeId("n-oak-raceX"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 900L, severity = 0L))
        assert(entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
          "the held window read never reached the gate")
        server.forest.addNode(TreeNode(NodeId("n-oak-raceY"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 901L, severity = 0L))
        // CORRECTION: capture the raw-frame baseline BEFORE releasing the hold. The raced
        // refresh's patch is emitted the instant the held read's probe completes, so a
        // baseline taken AFTER releaseWindowRead() would MISS it (vacuously passing).
        val racedFrom = client.rawReceived.synchronized(client.rawReceived.length)
        server.forest.releaseWindowRead()
        awaitSettled(client) // drain the raced refresh AND the consistent refresh's frames
        val raceFrames =
          client.rawReceived.synchronized(client.rawReceived.toList).drop(racedFrom)

        // POSITIVE evidence (NEVER vacuous absence): the RACED refresh (the held read
        // captured X; the probe STRADDLED by Y) emitted X's upsert and DELAYED the hint;
        // the CONSISTENT refresh (Y's wake) emitted Y's upsert. BOTH patches must be
        // PRESENT and Y must arrive by UPSERT (in-page) — a straddling probe must never
        // guess a hint, and an empty/absent stream would prove NOTHING.
        val patches = raceFrames.flatMap(t => M2TestSupport.decodeServerM2(t).collect {
          case M2ServerFrame.Patch(_, _, _, _, _, _, ops) => ops
        })
        val upsertedIds = patches.flatMap(_.collect { case M2PatchOp.Upsert(n) => n.id }).toSet
        assert(upsertedIds.contains("n-oak-raceX") && upsertedIds.contains("n-oak-raceY"),
          s"expected BOTH the raced patch (X upsert) AND the consistent patch (Y upsert) — " +
            s"positive evidence, not vacuous absence (sanitized: ${raceFrames.length} frames, " +
            s"kinds=${sanitizedFrameKinds(raceFrames)})")
        assert(!framesHintNewRoots(raceFrames),
          s"a probe straddling the window read must DELAY — never a hint for the in-page " +
            s"root Y (sanitized: ${raceFrames.length} frames, kinds=${sanitizedFrameKinds(raceFrames)})")
      finally
        server.forest.releaseWindowRead()
        client.close()
    }
  }

  test("journal gap with BOTH slots live and an unACKed history page: exactly-once resets, monotone generations, stale re-watch never resurrects, tail covered") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        // An INDEPENDENT history slot with an UNACKED first page (credit outstanding ON
        // PURPOSE): the gap reset is a control-frame event and must fire regardless of
        // the outstanding history reservation, then release it.
        client.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 5))
        client.awaitM2WithBytes({ case _: M2ServerFrame.HistoryPage => true; case _ => false })
          .getOrElse(fail("expected a history page"))
        // Deliberately NOT ACKed here (stalled/unACKed history page).

        // Move the head so both slots carry live cursors past the original journal, then
        // prune the journal below them.
        server.forest.addNode(TreeNode(NodeId("n-oak-gapB"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 700L, severity = 0L))
        client.awaitM2({ case M2ServerFrame.Patch("w", _, _, _, _, _, ops) => ops.nonEmpty; case _ => false })
          .getOrElse(fail("expected a patch for the added node"))

        val beforePrune = client.rawReceived.synchronized(client.rawReceived.length)
        val resetsBefore = M2Metrics.snapshotJson("resetJournalGap").num.toLong
        server.forest.pruneJournalUpTo(Long.MaxValue)
        client.awaitM2({
          case M2ServerFrame.Reset("w", _, M2ResetReason.JournalGap) => true
          case _                                                    => false
        }).getOrElse(fail("expected the window journalGap reset"))
        client.awaitM2({
          case M2ServerFrame.Reset("h", _, M2ResetReason.JournalGap) => true
          case _                                                    => false
        }).getOrElse(fail("expected the history journalGap reset"))
        awaitSettled(client)

        // EXACTLY-ONCE resets at the FRAME level: the window pass resets BOTH slots; the
        // history-signal pass (same signal tick) must NOT re-emit a stale duplicate Reset
        // for the already-purged history generation.
        val gapFrames =
          client.rawReceived.synchronized(client.rawReceived.toList).drop(beforePrune)
        val resets = gapFrames.flatMap(t => M2TestSupport.decodeServerM2(t).collect {
          case r: M2ServerFrame.Reset => (r.subId, r.generation.raw, r.reason)
        })
        assert(resets.length == 2 && resets.distinct.length == 2,
          s"expected EXACTLY two distinct journalGap resets (one per slot), got " +
            s"${resets.length} reset frames (sanitized: ${sanitizedFrameKinds(gapFrames)})")
        // EXACTLY-ONCE at the metric level: one reset event (the history pass skips).
        val resetsAfter = M2Metrics.snapshotJson("resetJournalGap").num.toLong
        assert(resetsAfter - resetsBefore == 1,
          s"expected EXACTLY ONE journalGap reset event; delta=${resetsAfter - resetsBefore} " +
            "(2 would mean the history pass re-emitted a stale duplicate reset)")

        // MONOTONE GENERATIONS + tail coverage: resubscribe BOTH slots at gen+1; the
        // purged slots never resurrect and both deliver fresh data.
        val refreshed = openWindow(client, generation = "2", after = 6)
        assert(refreshed.isDefined, "expected a fresh window ready at generation 2")
        client.sendM2(M2ClientFrame.History("h", Counter.of("2").get, "n-oak-a", None, 5))
        client.awaitM2({
          case M2ServerFrame.HistoryPage("h", gen, _, _, _, _) if gen.raw == "2" => true
          case _                                                                => false
        }).getOrElse(fail("expected a history page at generation 2 after the gap"))

        // CANCELLATION / STALE DELIVERY: a re-watch at the PURGED generation is ignored —
        // it never duplicates a slot and never resurrects gen-1 content.
        val beforeStale = client.rawReceived.synchronized(client.rawReceived.length)
        client.sendM2(watchFrame(subId = "w", generation = "1", anchor = None, before = 0, after = 6))
        awaitSettled(client)
        val staleFrames =
          client.rawReceived.synchronized(client.rawReceived.toList).drop(beforeStale)
        val staleGenViolation = staleFrames.exists(t => M2TestSupport.decodeServerM2(t).exists {
          case M2ServerFrame.Opened(_, gen, _, _, _, _, _, _)     => gen.raw == "1"
          case M2ServerFrame.Chunk(_, gen, _, _, _, _, _, _)      => gen.raw == "1"
          case M2ServerFrame.Ready(_, gen, _, _, _, _, _, _)      => gen.raw == "1"
          case M2ServerFrame.Patch(_, gen, _, _, _, _, _)         => gen.raw == "1"
          case _                                                  => false
        })
        assert(!staleGenViolation,
          s"stale-generation re-watch must never resurrect the purged slot (sanitized: " +
            s"${staleFrames.length} frames, kinds=${sanitizedFrameKinds(staleFrames)})")

        // The LIVE gen-2 window slot survives the ignored stale re-watch: a new commit
        // still produces a gen-2 patch (tail coverage after the gap + resubscription).
        server.forest.addNode(TreeNode(NodeId("n-oak-tailB"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 800L, severity = 0L))
        client.awaitM2({
          case M2ServerFrame.Patch("w", gen, _, _, _, _, ops) if gen.raw == "2" && ops.nonEmpty => true
          case _                                                                               => false
        }).getOrElse(fail(
          "expected a gen-2 tail patch after the stale re-watch was ignored"))
      finally client.close()
    }
  }

  test("history dead generation: a re-watch at a PURGED generation is rejected (no resurrection) while generation+1 is still processed") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        // An INDEPENDENT history slot at generation 1 (no window slot: the history-signal
        // pass is exercised in isolation).
        //
        // CORRECTION — establish POSITIVE journal coverage DETERMINISTICALLY BEFORE any
        // prune, via EVENT evidence (awaitJournalChange) + READ evidence (the first page).
        // The seed does NOT journal, so coverage starts at 0; a prune-to-empty then could
        // NEVER regress it (0 < 0 is false => no gap => the reset would never fire and the
        // test would race/hang against an UNOBSERVED commit). One observed commit lifts
        // coverage above zero FIRST — awaitJournalChange is the deterministic event barrier
        // that proves the journal landed — and the first history page is the read evidence
        // that the slot now carries that coverage.
        server.forest.addNode(TreeNode(NodeId("n-oak-histGap"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 700L, severity = 0L))
        assert(server.forest.awaitJournalChange(forestId, 0L, Timeout.toMillis),
          "the journal commit was never observed (positive coverage not established)")

        client.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 5))
        client.awaitM2WithBytes({ case _: M2ServerFrame.HistoryPage => true; case _ => false })
          .getOrElse(fail("expected the first history page at generation 1"))
        // Settle the change-signal pass before pruning: should the first page's read ever
        // observe a LAGGING published signal (coverage 0), the periodic signal sweep (50ms)
        // re-reads and ADOPTS the now-positive coverage onto the slot first. The adoption
        // re-emits NOTHING (an unchanged page), so this is a quiet barrier, never a frame.
        awaitSettled(client)

        // Prune the journal below the slot's cursors: coverage regresses to EMPTY => the
        // history-signal pass confirms the gap against a FRESH sample (sampleNow) and
        // purges the gen-1 history slot (journalGap reset).
        server.forest.pruneJournalUpTo(Long.MaxValue)
        client.awaitM2({
          case r: M2ServerFrame.Reset if r.subId == "h" => true
          case _                                        => false
        }).getOrElse(fail("expected the history journalGap reset purging generation 1"))
        awaitSettled(client)

        // DEAD GENERATION: a re-watch at the PURGED generation 1 must be REJECTED — the
        // slot never resurrects and NO gen-1 history page is ever emitted again. (Without
        // the dead-generation guard the same-generation request would replace the purged
        // slot and re-serve a DEAD generation.)
        val beforeDead = client.rawReceived.synchronized(client.rawReceived.length)
        client.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 5))
        awaitSettled(client)
        val deadFrames =
          client.rawReceived.synchronized(client.rawReceived.toList).drop(beforeDead)
        val deadGenViolation = deadFrames.exists(t => M2TestSupport.decodeServerM2(t).exists {
          case p: M2ServerFrame.HistoryPage => p.generation.raw == "1"
          case _                            => false
        })
        assert(!deadGenViolation,
          s"a re-watch at a PURGED history generation must be rejected — no gen-1 page " +
            s"(sanitized: ${deadFrames.length} frames, kinds=${sanitizedFrameKinds(deadFrames)})")

        // GENERATION+1 IS PROCESSED with a REAL fresh page: the history store
        // (nodeEventsMap) SURVIVES the journal prune, so the valid cursor is served a
        // genuine gen-2 HistoryPage. A Reset is NEVER tolerated as "recovery" here — the
        // dead-generation guard must ACCEPT the advanced generation AND the read contract
        // must ANSWER it with a page (tolerating a Reset would mask a dead-slot leak).
        client.sendM2(M2ClientFrame.History("h", Counter.of("2").get, "n-oak-a", None, 5))
        client.awaitM2({
          case p: M2ServerFrame.HistoryPage if p.generation.raw == "2" => true
          case _                                                       => false
        }).getOrElse(fail(
          "expected a REAL fresh gen-2 HistoryPage (the history store survives the journal " +
            "prune); a Reset must NEVER be tolerated as recovery for a valid cursor"))
      finally client.close()
    }
  }

  // ------------------------------------------------------------------ snapshot tail race

  test("snapshot tail race: a commit held across snapshot delivery is NEVER lost (base 0, next 1)") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        // Hold the window read AFTER its consistent capture: the read result (and the
        // installed page.head cursor) are stale by construction; the commit below lands
        // in between — the tail must be caught by the next wake, never dropped.
        val (entered, release) = server.forest.holdWindowRead(M2WindowReadGateStage.PostCapture)
        client.sendM2(watchFrame(after = 6))
        assert(entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
          "the window read never reached the gate")
        server.forest.addNode(TreeNode(NodeId("n-oak-tail"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 900L, severity = 0L))
        server.forest.releaseWindowRead()

        // The stale snapshot still completes (ready), WITHOUT the tail row...
        val ready = ackUntilReady(client).getOrElse(fail("expected ready after release"))
        val snapshotRows = partFrames(client.rawReceived.synchronized(client.rawReceived.toList))
          .filter(_._1 == BandKind.Geometry).flatMap(_._2).map(_.id)
        assert(!snapshotRows.contains("n-oak-tail"),
          "the held read captured state BEFORE the commit: the row must not be in the snapshot")
        // ...and the tail arrives as the FIRST patch (ZERO baseline): base 0, next 1.
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, base, next, _, _, ops)
            if base.raw == "0" && next.raw == "1" =>
            ops.exists { case M2PatchOp.Upsert(n) => n.id == "n-oak-tail"; case _ => false }
          case _ => false
        }).getOrElse(fail("the commit between read and delivery was DROPPED (no tail patch)"))
        assertEquals(ready.anchorHit, true)
      finally
        server.forest.releaseWindowRead()
        client.close()
    }
  }

  test("timer-driven stale badge patch with UNCHANGED head via the clock (no head advance)") {
    withM2Server(m2TestConfig(projectionTickMs = 100)) { server =>
      val client = connectM2(server, "ana")
      try
        val ready = openWindow(client, after = 6).getOrElse(fail("expected ready"))
        val headBefore = ready.watermark
        // Mutate the claim badge DIRECTLY: no journal row, no head advance (production
        // writers journal+head together). The CLOCK tick must still detect and patch it.
        server.forest.mutateClaimWithoutJournal(
          darkforest.core.ConversationId("conv-oak-target"),
          Some(darkforest.core.ActorId("ana")), 42L)
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, base, next, through, _, ops)
            if through.raw == headBefore.raw =>
            ops.exists {
              case M2PatchOp.Claim("n-oak-a", ClaimOwner.Owned("ana"), rev) => rev.raw == "42"
              case _ => false
            } && base.toString != next.toString
          case _ => false
        }).getOrElse(fail("expected a timer-driven stale-badge patch with unchanged head"))
      finally client.close()
    }
  }

  test("oversize patch (>256 ops) resets with reason=oversize instead of truncating") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, anchor = Some("n-oak-a"), before = 0, after = 260)
          .getOrElse(fail("expected ready"))
        // 129 runs under the anchor in ONE batched commit (single journal row + head
        // advance): the next tick diffs them as ONE patch of 129 upserts (≤256, fine).
        server.forest.addNodesBatch((0 until 129).toList.map { i =>
          TreeNode(NodeId(s"n-oak-wide-$i"), forestId, WorkspaceId("oak"),
            darkforest.core.ConversationId("conv-oak-other"), NodeKind.Run, Some(NodeId("n-oak-a")),
            ConversationStatus.Growing, archived = false, hidden = false,
            birth = 950L + i, severity = 50L)
        })
        // Consume the addition patch with a byte-accurate ACK (bounded ledger).
        client.awaitM2WithBytes({
          case _: M2ServerFrame.Patch => true
          case _: M2ServerFrame.Reset => true
          case _                      => false
        }).foreach {
          case (M2ServerFrame.Patch(sub, gen, _, _, through, _, ops), bytes) =>
            assert(ops.length <= darkforest.wire.M2Protocol.Limits.MaxPatchOps,
              s"the addition patch must stay within bounds, got ${ops.length} ops")
            client.sendM2(M2ClientFrame.Applied(sub, gen, through, bytes))
          case (M2ServerFrame.Reset(_, _, reason), _) =>
            fail(s"unexpected reset during baseline warmup: $reason")
        }

        // ONE batched severity change of all 129 runs: the refresh diff emits 129 upserts
        // + 129 reorders = 258 ops > MaxPatchOps(256) => oversize reset, never truncate.
        server.forest.updateSeveritiesBatch((0 until 129).map(i => NodeId(s"n-oak-wide-$i") -> 7L).toMap)
        client.awaitM2({
          case M2ServerFrame.Reset("w", _, M2ResetReason.Oversize) => true
          case _                                                   => false
        }).getOrElse(fail("expected an oversize reset for the >256-op patch"))
      finally client.close()
    }
  }

  // ------------------------------------------------------------------ independent history

  test("history: newest-first pages on an independent slot, scoped cursors, through-0 ACKs") {
    withM2Server() { server =>
      val client = connectM2(server, "rae") // reader: Read only
      try
        // The history slot is independent of the window slot (own subId AND generation).
        client.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 2))
        val first = client.awaitM2({
          case M2ServerFrame.HistoryPage("h", gen, "n-oak-a", _, rows, hasMore)
            if gen.raw == "1" =>
            rows.map(_.t) == List(2000.0, 1000.0) && hasMore // A pages by seq; server renders newest-first
          case _ => false
        }).getOrElse(fail("expected the first history page"))
        first match
          case M2ServerFrame.HistoryPage(_, _, _, cursor, _, _) =>
            assert(cursor.isDefined, "expected a next cursor")
            // Client ACKs history pages with the HISTORY slot and through="0".
            client.sendM2(M2ClientFrame.Applied("h", Counter.of("1").get, Counter.of("0").get, 64))

            // Second page via the scoped cursor.
            client.sendM2(M2ClientFrame.History("h", Counter.of("2").get, "n-oak-a", cursor, 2))
            client.awaitM2({
              case M2ServerFrame.HistoryPage("h", _, "n-oak-a", _, rows, hasMore) =>
                rows.map(_.t) == List(3000.0) && !hasMore
              case _ => false
            }).getOrElse(fail("expected the second history page"))

            // A cursor used outside its scope (different node) is a stale base: reset.
            client.sendM2(M2ClientFrame.History("h", Counter.of("3").get, "n-oak-b", cursor, 2))
            client.awaitM2({
              case M2ServerFrame.Reset("h", _, M2ResetReason.StaleBase) => true
              case _                                                    => false
            }).getOrElse(fail("expected staleBase reset for the cross-scope cursor"))
          case other => fail(s"unexpected history page shape: $other")
      finally client.close()
    }
  }

  test("history: an unchanged re-read is NEVER re-emitted; unauthorized targets stay empty") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        client.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 5))
        client.awaitM2({
          case M2ServerFrame.HistoryPage("h", _, _, _, rows, _) => rows.nonEmpty
          case _ => false
        }).getOrElse(fail("expected a history page"))

        // A commit elsewhere moves coverage; the history re-read returns the SAME page
        // (fingerprint): it must NOT be re-emitted.
        server.forest.addNode(TreeNode(NodeId("n-oak-hist-unrelated"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 610L, severity = 0L))
        // The window slot is absent here (no watch), so wait for pure quiet on history.
        assert(client.awaitQuiet(FiniteDuration(500, MILLISECONDS)),
          "an unchanged history page must never be re-emitted")

        // Unauthorized node: an empty page, never data (independent authorization).
        client.sendM2(M2ClientFrame.History("h2", Counter.of("1").get, "n-maple-1", None, 5))
        client.awaitM2({
          case M2ServerFrame.HistoryPage("h2", _, "n-maple-1", _, rows, hasMore) =>
            rows.isEmpty && !hasMore
          case _ => false
        }).getOrElse(fail("expected an empty page for the unauthorized node"))
      finally client.close()
    }
  }

  // ------------------------------------------------------------------ resolve

  test("resolve pins the canonical conversation and revision; denial never leaks") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        // A deep child run resolves to its nearest owning conversation + pinned revision.
        client.sendM2(M2ClientFrame.Resolve("res-1", "n-oak-a-1-1"))
        client.awaitM2({
          case M2ServerFrame.ResolveResult("res-1", darkforest.wire.ResolveStatus.Resolved,
              "n-oak-a-1-1", Some("conv-oak-target"), Some(badge)) =>
            badge.owner.isEmpty && badge.claimRev.raw == "7"
          case _ => false
        }).getOrElse(fail("expected a resolved result for the deep child run"))

        // Foreign workspace and hidden nodes: Unavailable, never an owner/revision.
        client.sendM2(M2ClientFrame.Resolve("res-2", "n-maple-1"))
        client.awaitM2({
          case M2ServerFrame.ResolveResult("res-2", darkforest.wire.ResolveStatus.Unavailable,
              "n-maple-1", None, None) => true
          case _                       => false
        }).getOrElse(fail("expected Unavailable for the maple node"))

        client.sendM2(M2ClientFrame.Resolve("res-3", "n-oak-secret"))
        client.awaitM2({
          case M2ServerFrame.ResolveResult("res-3", darkforest.wire.ResolveStatus.Unavailable,
              "n-oak-secret", None, None) => true
          case _                          => false
        }).getOrElse(fail("expected Unavailable for the hidden node"))
      finally client.close()
    }
  }

  // ------------------------------------------------------------------ stream recovery

  test("journal gap via PURE head advance (coverage unchanged) resets with journalGap") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        // Advance the head WITHOUT any journal row (coverage stays put): the shared
        // watcher samples the real HEAD even when coverage does not move, publishes it,
        // and covers(lastThrough, head) must fail => journalGap reset (never partial).
        server.forest.injectHeadGap(server.forest.head(forestId) + 5)
        client.awaitM2({
          case M2ServerFrame.Reset("w", _, M2ResetReason.JournalGap) => true
          case _                                                    => false
        }).getOrElse(fail("expected a journalGap reset from a pure head advance"))

        // After the reset the client re-watches at an advanced generation and gets a
        // fresh, complete snapshot (the server never resurrects the purged slot).
        val refreshed = openWindow(client, generation = "2", after = 6)
        assert(refreshed.isDefined, "expected a fresh ready after the resnapshot")
      finally client.close()
    }
  }

  test("prune-to-empty coverage is also a journalGap reset (BOTH slots)") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        // An independent history slot rides the same reset (gap resets window+inspector).
        client.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 5))
        client.awaitM2({ case M2ServerFrame.HistoryPage("h", _, _, _, _, _) => true; case _ => false })
          .getOrElse(fail("expected a history page"))

        server.forest.addNode(TreeNode(NodeId("n-oak-gap2"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 700L, severity = 0L))
        client.awaitM2({ case M2ServerFrame.Patch("w", _, _, _, _, _, ops) => ops.nonEmpty; case _ => false })
          .getOrElse(fail("expected a patch for the added node"))
        // Empty the journal: coverage regresses to empty below the projection's cursor.
        server.forest.pruneJournalUpTo(Long.MaxValue)
        client.awaitM2({
          case M2ServerFrame.Reset("w", _, M2ResetReason.JournalGap) => true
          case _                                                    => false
        }).getOrElse(fail("expected a journalGap reset after pruning to empty"))
        client.awaitM2({
          case M2ServerFrame.Reset("h", _, M2ResetReason.JournalGap) => true
          case _                                                    => false
        }).getOrElse(fail("expected the history slot reset too (gap resets both)"))
      finally client.close()
    }
  }

  // ------------------------------------------------------------------ permissions

  test("grant revocation purges scoped state, drops queued content and announces accessRevoked") {
    withM2Server() { server =>
      val client = connectM2(server, "rae") // reader: Read only
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        // Live revocation of the oak Read grant: the bounded revalidation timer must
        // notice, purge the cached rows, drop queued content and announce accessRevoked
        // (no dual view, no leak).
        server.forest.revokeRead(darkforest.core.SyntheticSeed.rae, darkforest.core.SyntheticSeed.oak)
        client.awaitM2({
          case M2ServerFrame.Reset("w", _, M2ResetReason.AccessRevoked) => true
          case _                                                       => false
        }).getOrElse(fail("expected accessRevoked after the Read grant was revoked"))
        // Queued work is rechecked: no further window frames for the purged slot.
        assert(client.awaitQuiet(FiniteDuration(400, MILLISECONDS)),
          "a purged slot must not emit window frames")
      finally client.close()
    }
  }

  test("revalidation revokes on ANY lost workspace even with Read remaining; teammate and valid access survive") {
    withM2Server() { server =>
      // Build a TWO-workspace reader for ana: oak (seeded) + maple (Read granted here), so
      // the handshake scope is genuinely two workspaces (server/m2-contract.md §7).
      server.forest.grantWorkspace(darkforest.core.SyntheticSeed.ana,
        darkforest.core.SyntheticSeed.maple, Set(darkforest.core.StoreGrant.Read))
      val ana = connectM2(server, "ana")
      try
        openWindow(ana).getOrElse(fail("expected ready for the two-workspace reader"))
        // ana loses maple but KEEPS oak + Read: losing ONE of two workspaces must STILL
        // revoke (a cached page may reference the lost scope). Deterministic barrier: await
        // the accessRevoked reset off the idle revalidation gate — never a sleep guess.
        server.forest.revokeRead(darkforest.core.SyntheticSeed.ana,
          darkforest.core.SyntheticSeed.maple)
        ana.awaitM2({
          case M2ServerFrame.Reset("w", _, M2ResetReason.AccessRevoked) => true
          case _                                                        => false
        }).getOrElse(fail("expected accessRevoked after losing one of two workspaces"))
        // Sanitized (kinds/counts only — no raw frames, no event payloads): a revoked
        // session emits no further window frames for the purged slot.
        assert(ana.awaitQuiet(FiniteDuration(400, MILLISECONDS)),
          "a revoked session must not emit further window frames")
      finally ana.close()

      // The read-only teammate is UNAFFECTED by ana's revocation (independent session):
      // valid, unexpired Read access keeps working (no collateral revoke).
      val rae = connectM2(server, "rae")
      try
        openWindow(rae).getOrElse(fail("read-only teammate must keep valid unexpired access"))
      finally rae.close()

      // A second valid worker session is likewise unaffected.
      val ben = connectM2(server, "ben")
      try
        openWindow(ben).getOrElse(fail("valid unexpired access must not be revoked"))
      finally ben.close()
    }
  }

  test("unauthorized history and resolve never leak rows, owners or revisions") {
    withM2Server() { server =>
      val client = connectM2(server, "rae")
      try
        client.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-maple-1", None, 5))
        client.awaitM2({
          case M2ServerFrame.HistoryPage("h", _, _, _, rows, _) => rows.isEmpty
          case _ => false
        }).getOrElse(fail("expected an empty history page"))
        client.sendM2(M2ClientFrame.Resolve("r", "n-maple-1"))
        client.awaitM2({
          case M2ServerFrame.ResolveResult("r", darkforest.wire.ResolveStatus.Unavailable, _, None, None) => true
          case _ => false
        }).getOrElse(fail("expected Unavailable"))
      finally client.close()
    }
  }

  // ------------------------------------------------------------------ bounds and idle behavior

  test("idle timer ticks issue ZERO window reads per socket (projection tick parked)") {
    withM2Server(m2TestConfig(projectionTickMs = 600000)) { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        // Let the shared watcher settle, then measure a window of idle ticks.
        Thread.sleep(200)
        server.forest.resetReadCounters()
        Thread.sleep(450) // ≥ 8 timer ticks at 50 ms; no journal change anywhere
        assertEquals(server.forest.windowReads, 0,
          "idle timer ticks must not read the window per socket")
        assertEquals(server.forest.historyReads, 0)
      finally client.close()
    }
  }

  test("covers read is unnecessary for an EMPTY coverage range (unchanged head) but paid UNCONDITIONALLY for a NON-EMPTY range") {
    withM2Server(m2TestConfig(projectionTickMs = 100)) { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        // Settle the baseline, then count from a clean slate.
        awaitSettled(client)
        server.forest.resetReadCounters()

        // PHASE 1 — EMPTY range (covers MUST be skipped). Mutate a claim badge with NO
        // journal row and NO head advance: only the CLOCK tick can see it. The forced
        // re-read diffs `(lastThrough, page.head]` == EMPTY => the covers read is skipped
        // entirely. The emitted stale-badge patch is the BARRIER proving the forced refresh
        // really ran (windowReads grows) — so `coversReads == 0` is NON-VACUOUS.
        server.forest.mutateClaimWithoutJournal(
          darkforest.core.ConversationId("conv-oak-target"),
          Some(darkforest.core.ActorId("ana")), 42L)
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) =>
            ops.exists {
              case M2PatchOp.Claim("n-oak-a", ClaimOwner.Owned("ana"), rev) => rev.raw == "42"
              case _                                                        => false
            }
          case _ => false
        }).getOrElse(fail("expected a timer-driven stale-badge patch (forced refresh, unchanged head)"))
        assert(server.forest.windowReads >= 1,
          "the clock tick must have forced a window re-read (else the covers-skip claim is vacuous)")
        assert(server.forest.coversReads == 0,
          s"an unchanged head yields an EMPTY coverage range: covers must be SKIPPED, " +
            s"got coversReads=${server.forest.coversReads}")

        // PHASE 2 — NON-EMPTY range (covers MUST be paid). ONE commit advances the head, so
        // `(lastThrough, page.head]` is non-empty: journal-gap detection is UNCONDITIONAL.
        server.forest.resetReadCounters()
        server.forest.addNode(TreeNode(NodeId("n-oak-covprobe"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 900L, severity = 0L))
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) => ops.nonEmpty
          case _                                            => false
        }).getOrElse(fail("expected a patch for the coverage-probe commit"))
        assert(server.forest.coversReads >= 1,
          s"a NON-EMPTY coverage range must pay the covers read unconditionally, " +
            s"got coversReads=${server.forest.coversReads}")
      finally client.close()
    }
  }

  /** Join a singleflight fiber, re-raising any failure (the reads under test never fail). */
  private def joinPage(fiber: cats.effect.Fiber[IO, Throwable, WindowPage]): IO[WindowPage] =
    fiber.join.flatMap {
      case CEOutcome.Succeeded(pageIO) => pageIO // Succeeded wraps F[A]=IO[WindowPage]; return the IO directly
      case other                       => IO.raiseError(new RuntimeException(s"singleflight fiber: $other"))
    }

  test("covers classification: EQUAL heads skip, a REGRESSED head FAILS CLOSED, FORWARD pays covers") {
    // PURE unit test of the extracted classification. The fail-closed regression branch is
    // otherwise MASKED by the signal path's own sampleNow verification, so this is the
    // NON-VACUOUS positive evidence for the covers-skip correction.
    assertEquals(M2Session.m2CoverageClass(100L, 100L), M2Session.M2CoverageClass.Empty,
      "equal heads => EMPTY range (the redundant covers read is skipped)")
    assertEquals(M2Session.m2CoverageClass(99L, 100L), M2Session.M2CoverageClass.Regressed,
      "a REGRESSED page head must NEVER be covered: fail CLOSED (journal-gap reset)")
    assertEquals(M2Session.m2CoverageClass(101L, 100L), M2Session.M2CoverageClass.Forward,
      "a FORWARD non-empty range pays the covers read UNCONDITIONALLY")
  }

  test("stall deadline transitions: ARM only on the FIRST outstanding entry, TOUCH never re-arms, only a MATCHED ACK RESETS — a no-ACK reader is never masked") {
    import M2Session.{M2StallDeadlineAction => Act, M2StallDeadlineTransition => Tr}
    // PURE unit test of the extracted three-transition decision (the live touch/arm/reset
    // defs DELEGATE to this same function, so model and behavior CANNOT drift). It pins the
    // masking-resistance semantics the slot-13 correction introduced — DETERMINISTICALLY (no
    // timing, no fiber scheduling): a server that keeps shipping (continuous reservations) or
    // keeps purging/releasing (touch) can NEVER push the deadline out, and only a genuine
    // matched FIFO ACK resets it.
    // (1) ARM: the FIRST reservation (deadline unset, ledger now non-empty) ARMS it.
    assertEquals(M2Session.m2StallDeadlineDecision(Tr.Arm,
      deadlineSet = false, ledgerEmpty = false, shuttingDown = false), Act.Arm,
      "the FIRST outstanding entry must ARM the stall deadline")
    // (1b) ARM does NOT re-arm: a LATER reservation (deadline already set) KEEPS it — the
    // continuous-reservation masking resistance: the watchdog still cuts a no-ACK reader
    // after the full timeout from the FIRST un-acked frame, however much the server ships.
    assertEquals(M2Session.m2StallDeadlineDecision(Tr.Arm,
      deadlineSet = true, ledgerEmpty = false, shuttingDown = false), Act.Keep,
      "a LATER reservation must NEVER re-arm the deadline (continuous-reservation masking)")
    // (2) TOUCH (server-side cleanup: release/purge/supersede/unwatch/reset): a NON-EMPTY
    // ledger LEAVES the deadline UNCHANGED — a purge or release can never push it out and
    // mask a no-ACK reader (including one stalled on a DIFFERENT slot).
    assertEquals(M2Session.m2StallDeadlineDecision(Tr.Touch,
      deadlineSet = true, ledgerEmpty = false, shuttingDown = false), Act.Keep,
      "server-side cleanup with an outstanding ledger must NEVER re-arm the deadline")
    // (2b) TOUCH clears ONLY when the ledger is now EMPTY (everything ACKed/released).
    assertEquals(M2Session.m2StallDeadlineDecision(Tr.Touch,
      deadlineSet = true, ledgerEmpty = true, shuttingDown = false), Act.Clear,
      "cleanup with an EMPTY ledger clears the deadline")
    // (3) RESET: a MATCHED strict-FIFO ACK (ledger still non-empty) is genuine forward
    // progress — the deadline RESETS (a continuously ACKing client is NEVER cut).
    assertEquals(M2Session.m2StallDeadlineDecision(Tr.Reset,
      deadlineSet = true, ledgerEmpty = false, shuttingDown = false), Act.Reset,
      "a MATCHED ACK with credit still outstanding must RESET the deadline")
    // (3b) RESET clears when the ledger emptied (the last outstanding entry was ACKed).
    assertEquals(M2Session.m2StallDeadlineDecision(Tr.Reset,
      deadlineSet = true, ledgerEmpty = true, shuttingDown = false), Act.Clear,
      "a RESET that empties the ledger clears the deadline")
    // (4) SHUTTING DOWN: ANY transition CLEARS (a closing session never keeps a deadline).
    assertEquals(M2Session.m2StallDeadlineDecision(Tr.Reset,
      deadlineSet = true, ledgerEmpty = false, shuttingDown = true), Act.Clear,
      "shutting down must clear the deadline (Reset)")
    assertEquals(M2Session.m2StallDeadlineDecision(Tr.Arm,
      deadlineSet = false, ledgerEmpty = false, shuttingDown = true), Act.Clear,
      "shutting down must clear the deadline (Arm)")
    assertEquals(M2Session.m2StallDeadlineDecision(Tr.Touch,
      deadlineSet = true, ledgerEmpty = false, shuttingDown = true), Act.Clear,
      "shutting down must clear the deadline (Touch)")
  }

  test("M2 idle keepalive: the server sends real RFC6455 Pings to an idle authenticated socket") {
    withM2Server(m2TestConfig(wsKeepAliveMs = 200)) { server =>
      val client = connectM2(server, "ana")
      try
        // Authenticated + handshake complete, now IDLE (no application traffic). The bounded
        // keepalive MUST deliver a real Ping: a barrier (never a sleep) awaits the first and
        // the observed count is the positive evidence it really arrived.
        assert(client.awaitPing(FiniteDuration(3, SECONDS)),
          "no server keepalive Ping observed on an idle socket within the bound")
        assert(client.pingsObserved >= 1,
          s"expected >=1 keepalive Ping, observed ${client.pingsObserved}")
      finally client.close()
    }
  }

  test("M2 idle keepalive: Pings do NOT mask a no-ACK reader; a healthy idle survivor stays connected") {
    withM2Server(m2TestConfig(stallTimeoutMs = 1500, wsKeepAliveMs = 200)) { server =>
      // Clean GAUGE baseline (this suite is sequential): the stall teardown below must
      // return the connection + window-sub gauges to EXACTLY the survivor-only counts.
      M2Metrics.resetAllForTests()
      // SURVIVOR: healthy, fully-ACKed baseline, then IDLE observing keepalive Pings.
      val survivor = connectM2(server, "ana")
      try
        openWindow(survivor).getOrElse(fail("survivor baseline never completed"))
        // STALLED: a no-ACK reader. Keepalive Pings are TRANSPORT liveness only — they must
        // NOT bypass the finite stall deadline, so the watchdog still cuts this socket.
        val stalled = M2WsClient.connected(server, "ben")
        try
          stalled.sendM1(helloM2("m2:stalled"))
          stalled.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          stalled.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
          stalled.sendM2(watchFrame(subId = "w", generation = "1"))
          assert(stalled.awaitClosed(FiniteDuration(5, SECONDS)),
            "keepalive Pings must NOT mask a no-ACK reader: the stall watchdog must still cut it")
          // POSITIVE evidence the cut reached THIS socket and was the STALL policy: the
          // server's keepalive Pings were observed on the stalled reader (transport liveness
          // did NOT mask the stall), and the end was a CLEAN onClose(1008 PolicyViolation)
          // — NOT a transport onError and NOT merely closedFlag — within the deadline.
          assert(stalled.pingsObserved >= 1,
            s"the stalled socket must observe the server's keepalive Pings, got ${stalled.pingsObserved}")
          assert(stalled.closeStatusCode == 1008,
            s"the stall watchdog must cut the no-ACK reader with a 1008 PolicyViolation close, got ${stalled.closeStatusCode}")
          assert(!stalled.closedViaError,
            "the stalled reader's cut must be a clean onClose(1008), not a transport error")
        finally stalled.close()
        // POSITIVE evidence the 1008 cut is a REAL teardown (not merely a closed socket):
        // the server's connection + window-sub gauges return to the survivor-only baseline
        // (1/1) — ben's shutdown decremented them EXACTLY ONCE — INDEPENDENT of the healthy
        // survivor (still connected, still counted). Bounded poll: the gauge decrement is
        // asynchronous to Close delivery (never a fixed-sleep guess; check-first, sleep only
        // between polls).
        val gaugeDeadline = System.nanoTime() + FiniteDuration(3, SECONDS).toNanos
        var gaugesAtBaseline = false
        while !gaugesAtBaseline && System.nanoTime() < gaugeDeadline do
          val (_, gaugeBody) = httpGet(server, "/dark-forest/m2-metrics")
          val gaugeMetrics = ujson.read(gaugeBody)
          gaugesAtBaseline = gaugeMetrics.obj("activeConnections").num == 1.0 &&
            gaugeMetrics.obj("activeWindowSubs").num == 1.0
          if !gaugesAtBaseline then Thread.sleep(20)
        assert(gaugesAtBaseline,
          "after the stalled reader's clean 1008 cut, activeConnections/activeWindowSubs " +
            "must return to the survivor-only baseline (1/1): the stall teardown decrements " +
            "the gauges exactly once, independent of the healthy survivor")
        // The healthy idle survivor (empty credit ledger, observing keepalive Pings) is NOT
        // cut — the deliberate contrast to the stalled reader.
        assert(survivor.awaitPing(FiniteDuration(3, SECONDS)),
          "the idle survivor observed no keepalive Ping while idle")
        assert(!survivor.closed,
          "the healthy idle survivor was unexpectedly disconnected")
        // The survivor is a LIVE listener, not a frozen one: it consumed MORE THAN ONE
        // keepalive Ping, and AFTER the stalled reader's deadline it STILL converges a NEW
        // advanced-generation (2) window with true byte-accurate ACKs.
        assert(survivor.pingsObserved > 1,
          s"the idle survivor must consume more than one keepalive Ping (a live listener), got ${survivor.pingsObserved}")
        val advanced = openWindow(survivor, generation = "2").getOrElse(
          fail("the healthy survivor must converge a NEW advanced-generation window after the stall cut (live, not frozen)"))
        assert(advanced.generation == Counter.of("2").get,
          s"expected the advanced-generation (2) Ready, got generation ${advanced.generation.raw}")
      finally survivor.close()
    }
  }

  test("stall deadline: a MISMATCHED-ACK reader (wrong bytes) is NOT saved — the ack mismatch is registered and the watchdog still cuts it with 1008") {
    withM2Server(m2TestConfig(stallTimeoutMs = 1500)) { server =>
      def ackMismatchNow(): Double =
        ujson.read(httpGet(server, "/dark-forest/m2-metrics")._2).obj("ackMismatch").num
      val client = M2WsClient.connected(server, "ana")
      try
        client.sendM1(helloM2("m2:mismatch"))
        client.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          .getOrElse(fail("expected welcome"))
        client.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
          .getOrElse(fail("expected m2.supported"))
        client.sendM2(watchFrame(subId = "w", generation = "1"))
        // Receive a window part: this reservation ARMS the stall deadline on the FIRST
        // outstanding entry (armStallDeadline). The reader will NEVER send a matching ACK.
        val (frame, bytes) = client.awaitM2WithBytes(f => f match
          case _: M2ServerFrame.Opened | _: M2ServerFrame.Chunk => true
          case _                                                => false
        ).getOrElse(fail("expected a window part"))
        val mismatchBase = ackMismatchNow()
        // Send a MISMATCHED ACK: the CORRECT slot + watermark but a WRONG byte count.
        // onApplied's strict FIFO match FAILS on the bytes => ackMismatch, and the stall
        // deadline is NEVER reset by a non-matching ACK (only an exact match resets it).
        frame match
          case M2ServerFrame.Opened(sub, gen, _, _, _, _, watermark, _) =>
            client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, bytes + 999))
          case M2ServerFrame.Chunk(sub, gen, _, _, _, _, watermark, _) =>
            client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, bytes + 999))
          case _ => fail("expected a window part (Opened/Chunk)")
        // POSITIVE evidence the mismatch was RECEIVED and REJECTED (not silently dropped):
        // the ackMismatch counter rose. Bounded check-first poll (sleep ONLY between polls).
        val mismatchDeadline = System.nanoTime() + FiniteDuration(2, SECONDS).toNanos
        var mismatchRegistered = false
        while !mismatchRegistered && System.nanoTime() < mismatchDeadline do
          mismatchRegistered = ackMismatchNow() > mismatchBase
          if !mismatchRegistered then Thread.sleep(20)
        assert(mismatchRegistered,
          "the mismatched ACK must be registered (ackMismatch delta > 0): a wrong-byte ACK " +
            "is processed and REJECTED, not silently dropped")
        // The watchdog must STILL cut the reader: the mismatched ACK did NOT extend the
        // deadline (armed on the first reservation, never re-armed by a bad ACK). POSITIVE
        // evidence: a CLEAN onClose(1008 PolicyViolation) — not a transport error.
        assert(client.awaitClosed(FiniteDuration(5, SECONDS)),
          "a mismatched-ACK reader must still be cut: wrong-byte ACKs never reset the " +
            "stall deadline")
        assert(client.closeStatusCode == 1008,
          s"the mismatched-ACK reader must be cut with 1008 PolicyViolation, got ${client.closeStatusCode}")
        assert(!client.closedViaError,
          "the cut must be a clean onClose(1008), not a transport error")
      finally client.close()
    }
  }

  test("lifecycle regression: gauges AND the hub registry settle to EXACTLY zero after every client closes — the transport-owned teardown unregisters/decrements exactly once (no leak, no double-finalization, no async orphan)") {
    withM2Server() { server =>
      // Clean baseline (this suite is sequential).
      M2Metrics.resetAllForTests()
      def metric(name: String): Double =
        ujson.read(httpGet(server, "/dark-forest/m2-metrics")._2).obj(name).num
      def hubCount: Int = M2TestSupport.runIO(server.hub.count)
      // Bounded check-first poll for the joint target (sleep ONLY between polls).
      def awaitSettled(conns: Double, subs: Double, hub: Int): Boolean =
        val deadline = System.nanoTime() + FiniteDuration(5, SECONDS).toNanos
        var reached = false
        while !reached && System.nanoTime() < deadline do
          reached = metric("activeConnections") == conns &&
            metric("activeWindowSubs") == subs && hubCount == hub
          if !reached then Thread.sleep(20)
        reached
      val a = connectM2(server, "ana")
      val b = connectM2(server, "ben")
      try
        openWindow(a).getOrElse(fail("a baseline window"))
        openWindow(b).getOrElse(fail("b baseline window"))
        // POSITIVE baseline: BOTH connections AND BOTH window subs are counted, and BOTH are
        // hub-registered (never a vacuous 0==0).
        assert(awaitSettled(2.0, 2.0, 2),
          "both connections + both window subs must be counted and hub-registered before " +
            s"close (got conns=${metric("activeConnections")} subs=${metric("activeWindowSubs")} hub=$hubCount)")
      finally
        a.close()
        b.close()
      // REGRESSION: after EVERY client closes, the gauges AND the hub registry settle to
      // EXACTLY zero — the transport-owned onConnectionEnd teardown unregisters + decrements
      // each connection and each live window sub EXACTLY ONCE. A leak would strand a count >0;
      // a double-decrement / double-finalization would strand a count <0 (impossible for the
      // gauges, but the hub map size is exact). Bounded poll: the decrement is asynchronous to
      // Close delivery (never a fixed-sleep guess).
      assert(awaitSettled(0.0, 0.0, 0),
        "after both clients close, activeConnections/activeWindowSubs AND the hub count " +
          s"must settle to EXACTLY zero — exactly-once teardown per connection/slot " +
          s"(got conns=${metric("activeConnections")} subs=${metric("activeWindowSubs")} hub=$hubCount)")
    }
  }

  test("tick lock: a held refresh + a concurrent commit never double-emits (no shared base), keeps the projection counters strict, and still converges to the latest state") {
    withM2Server(m2TestConfig(windowPollMs = 10)) { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, anchor = Some("n-oak-a-1-1"), before = 0, after = 0)
          .getOrElse(fail("expected ready"))
        // Arm the gate at POST-CAPTURE: the refresh reading this window runs INSIDE
        // withTickLock (tickBusy held). Commit X triggers that held read; commit Y's wake
        // lands WHILE the refresh is held and MUST coalesce (the lock truly excludes now —
        // the old `case false => (false, true)` never SET the flag, so a concurrent tick
        // could refresh the same slot twice with ONE base). The periodic sweep then re-sees
        // Y, so NOTHING is lost.
        val (entered, release) = server.forest.holdWindowRead(M2WindowReadGateStage.PostCapture)
        server.forest.addNode(TreeNode(NodeId("n-oak-tickX"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 900L, severity = 0L))
        assert(entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
          "the held window read never reached the gate")
        server.forest.addNode(TreeNode(NodeId("n-oak-tickY"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 901L, severity = 0L))
        val tickFrom = client.rawReceived.synchronized(client.rawReceived.length)
        server.forest.releaseWindowRead()
        awaitSettled(client)
        val tickFrames = client.rawReceived.synchronized(client.rawReceived.toList).drop(tickFrom)
        val patches = tickFrames.flatMap(t => M2TestSupport.decodeServerM2(t).collect {
          case p: M2ServerFrame.Patch => p
        })
        // (1) EVENTUAL LATEST STATE (positive, never vacuous): BOTH commits are delivered —
        // the coalesced wake is re-seen by the sweep, no change lost.
        val upsertedIds = patches.flatMap(_.operations.collect {
          case M2PatchOp.Upsert(n) => n.id
        }).toSet
        assert(upsertedIds.contains("n-oak-tickX") && upsertedIds.contains("n-oak-tickY"),
          s"a coalesced wake must be re-seen by the sweep — BOTH commits delivered " +
            s"(sanitized: ${tickFrames.length} frames, kinds=${sanitizedFrameKinds(tickFrames)})")
        // (2) NO DOUBLE-EMIT with a shared base: every patch advances the projection counter,
        // so bases are UNIQUE. The old lock bug let two concurrent refreshes of one slot emit
        // the SAME base twice.
        val bases = patches.map(p => p.base.raw)
        assertEquals(bases.distinct.length, bases.length,
          s"two patches shared a base counter (double-emit under a concurrent tick): $bases")
        // (2b) BASES CONTIGUOUS FROM ZERO: projCounter starts at 0 (installSnapshot) and
        // advances EXACTLY +1 per EMITTED patch, so the bases are exactly {0, 1, ..., n-1}.
        // A gap or a non-zero start would mean a patch was skipped or double-counted — the
        // client's counter and the server's would have desynced.
        // ACTUAL RECEIVE ORDER (`.sorted` REMOVED): the bases must be contiguous from zero AS
        // RECEIVED (0, 1, 2, ..., n-1 in arrival order). A SORTED check would HIDE an
        // out-of-order or duplicated-base emission a reordering buffer could introduce — this
        // is the ACTIVE tick-lock regression check: under a held refresh + a concurrent
        // commit, patches must STILL arrive in strict +1 base order (no shared base, no
        // reorder), proving the lock serialises emission AND the socket preserves order.
        val baseLongs = patches.map(p => Counter.toLong(p.base))
        assertEquals(baseLongs, (0 until patches.length).toList.map(_.toLong),
          s"patch bases must be contiguous from zero IN RECEIVE ORDER (projCounter strictly +1 " +
            s"per emitted patch, no reordering): got $baseLongs for ${patches.length} patches")
        // (3) STRICT PROTOCOL preserved: `next` is EXACTLY base + 1 (the projection counter
        // advances strictly +1 — never a jump, never a repeat); `through` NONDECREASING.
        patches.foreach { p =>
          assertEquals(Counter.toLong(p.next) - Counter.toLong(p.base), 1L,
            s"next must be EXACTLY base + 1 (strict +1 projection counter): " +
              s"base=${p.base.raw} next=${p.next.raw}")
        }
        val throughs = patches.map(p => Counter.toLong(p.through))
        assert(throughs.zip(throughs.tail).forall { case (a, b) => b >= a },
          s"through must be nondecreasing across patches: $throughs")
        // (4) No reset: the protocol stayed strict under the overlap.
        assert(!tickFrames.exists(t =>
            M2TestSupport.decodeServerM2(t).exists(_.isInstanceOf[M2ServerFrame.Reset])),
          s"a held refresh + concurrent commit must NOT reset " +
            s"(sanitized: ${sanitizedFrameKinds(tickFrames)})")
      finally
        server.forest.releaseWindowRead()
        client.close()
    }
  }

  test("tick gate: a claim signal published behind a held FORCED read is SERIALIZED — delivered with a strict patch+ACK before a very long sweep, no reset") {
    // VERY long sweep + clock: NEITHER the periodic sweep NOR the next clock tick can fire
    // during the test, so ANY delivery within the bound PROVES the serialized tick-gate wake
    // (not the sweep) carried the queued claim signal. Complements the concurrent tick-lock
    // test above (no double-emit under overlap): this proves a wake published BEHIND a held
    // FORCED read is SERIALIZED (delivered as soon as the gate frees), not dropped to the
    // next sweep. The gate bounds OUTSTANDING BRANCHES (ONE in-flight refresh per socket),
    // NOT a wall-clock wait. Bounded check-first barriers only — NO sleep-as-proof, and the
    // forced hold is released STRICTLY inside its 5s gate window (elapsed deadline from
    // before enter through release, publications included).
    withM2Server(m2TestConfig(windowPollMs = 60000, projectionTickMs = 60000)) { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        val runtime = server.deps.m2Runtime.get.getOrElse(fail("M2 runtime not started"))
        // ACK-ledger observers: openWindow's ackUntilReady has ALREADY ACKed every part, so
        // the strict-FIFO ledger is clean and the claim patch is the ONLY outstanding entry.
        def ackBytesNow(): Double =
          ujson.read(httpGet(server, "/dark-forest/m2-metrics")._2).obj("ackBytes").num
        def ackMismatchNow(): Double =
          ujson.read(httpGet(server, "/dark-forest/m2-metrics")._2).obj("ackMismatch").num
        // Bounded check-first poll: wait until ackBytes has risen by the byte count of the
        // single ACKed frame — never a fixed-sleep guess (sleep ONLY between polls).
        def awaitAckedDelta(base: Double, delta: Double): Boolean =
          val deadline = System.nanoTime() + FiniteDuration(2, SECONDS).toNanos
          var reached = false
          while !reached && System.nanoTime() < deadline do
            reached = ackBytesNow() >= base + delta
            if !reached then Thread.sleep(20)
          reached
        val mismatchBase = ackMismatchNow()
        // Arm the gate at POST-CAPTURE: the FORCED (clock) refresh runs INSIDE the tick gate.
        val (entered, _) = server.forest.holdWindowRead(M2WindowReadGateStage.PostCapture)
        // ELAPSED reference recorded BEFORE enter: the gate's release.await(5s) clock starts
        // when the read REACHES PostCapture, so the WHOLE enter -> release sequence (the
        // claim, awaitM1 and the publication barrier) MUST finish STRICTLY inside that 5s —
        // the hold can NEVER auto-expire before the proof runs.
        val enterRef = System.nanoTime()
        val gateDeadline = enterRef + FiniteDuration(4, SECONDS).toNanos
        // Drive ONE forced projection tick deterministically through the runtime's tickBus.
        M2TestSupport.runIOTimeout(runtime.tickBus.update(_ + 1L))
        assert(entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
          "the held FORCED read never reached the PostCapture gate")
        // The forced read now HOLDS the tick gate. Record the published head, then publish a
        // REAL claim signal behind the gate (a journalled claim advances the head => the
        // watcher publishes an advanced-head signal the poller wakes on).
        val headBefore = M2TestSupport.runIOTimeout(runtime.signalBus.get.map(_.head))
        client.sendM1(darkforest.wire.ClientFrame.Command("cmd-1", None,
          darkforest.wire.WireIntent.ClaimConversation(
            darkforest.screen.ObservedClaim("conv-oak-target", 7L))))
        client.awaitM1({ case ServerFrame.Result("cmd-1", _, Outcome.Claimed, _) => true
                         case _ => false }, FiniteDuration(2, SECONDS))
          .getOrElse(fail("expected Claimed result for cmd-1"))
        // ackBase is taken HERE — right after the awaited Claimed Result: same-socket frames
        // are processed IN ORDER, so openWindow's baseline ACKs are ALREADY processed — a
        // STABLE post-baseline value (late baseline bytes cannot contaminate the delta).
        val ackBase = ackBytesNow()
        // BOUNDED publication barrier INSIDE the gate window (check-first poll; sleep ONLY
        // between polls): the claim's signal is published (head advanced) WHILE the gate is
        // held, so its wake queues behind it.
        var published = false
        while !published && System.nanoTime() < gateDeadline do
          published = M2TestSupport.runIOTimeout(runtime.signalBus.get.map(_.head)) > headBefore
          if !published then Thread.sleep(20L)
        assert(published, "the claim's signal was never published pre-release (bounded barrier)")
        // The ACTUAL claim head: the claim journalled ONE entry, so the forest head advanced.
        val claimHead = server.forest.head(forestId)
        // Release STRICTLY inside the 5s gate window: the forced read completes, the gate
        // frees, the QUEUED claim wake runs and delivers. The 60s sweep / 60s clock CANNOT
        // be the delivery path within this bound.
        server.forest.releaseWindowRead()
        // The release MUST land strictly inside the 4s barrier (which itself sits inside the
        // gate's real 5s hold) — and the claim MUST have advanced the head (positive evidence
        // the claim journalled before the release).
        assert(System.nanoTime() < gateDeadline,
          "PostCapture release must complete before the 4s barrier inside the 5s hold")
        assert(claimHead > headBefore,
          "the claim must advance the forest head past the pre-claim published head " +
            "(positive evidence the claim journalled before the release)")
        // FIRST UNFILTERED frame: whatever the server emits next MUST BE the claim patch with
        // EXACT slot/generation/counters/head/op — an UNEXPECTED frame FAILS the test.
        val (firstFrame, bytes) = client
          .awaitM2WithBytes(_ => true, FiniteDuration(5, SECONDS))
          .getOrElse(fail(
            "the claim patch was NOT delivered before the very long sweep — the tick-gate " +
              "serialization did not carry the queued signal wake"))
        firstFrame match
          case M2ServerFrame.Patch("w", gen, base, next, through, _, ops) =>
            assertEquals(gen.raw, "1",
              "the claim patch must ride window slot w at generation 1")
            assertEquals(base.raw, "0", "base must be the ZERO projection baseline")
            assertEquals(next.raw, "1", "next must be the FIRST projection counter (strict +1)")
            assertEquals(Counter.toLong(through), claimHead,
              "through must equal the ACTUAL claim head (the independent DB watermark axis)")
            assert(ops.exists {
                case M2PatchOp.Claim("n-oak-a", ClaimOwner.Owned("ana"), rev) => rev.raw == "8"
                case _                                                        => false
              },
              "the patch must carry the real rev-8 owner-ana Claim op")
            // Byte-EXACT ACK + bounded ackBytes delta + NO mismatch: the strict-FIFO ledger
            // matches on bytes, so an exact ACK advances ackBytes by EXACTLY the frame's
            // bytes and registers NO ackMismatch.
            ackOf(client, firstFrame, bytes)
            assert(awaitAckedDelta(ackBase, bytes.toDouble),
              "the claim-patch ACK must be recorded (bounded ackBytes delta)")
            assertEquals(ackBytesNow() - ackBase, bytes.toDouble,
              "the ackBytes delta must be BYTE-EXACT (ONLY the claim patch's bytes)")
            assertEquals(ackMismatchNow(), mismatchBase,
              "the strict-FIFO ACK must MATCH exactly — a mismatch is a failure")
          case other =>
            val kind = other match
              case _: M2ServerFrame.Patch  => "Patch"
              case _: M2ServerFrame.Reset  => "Reset"
              case _: M2ServerFrame.Ready  => "Ready"
              case _: M2ServerFrame.Opened => "Opened"
              case _: M2ServerFrame.Chunk  => "Chunk"
              case _                       => "Other"
            fail(s"the FIRST frame after release must BE the claim patch on slot w, got a " +
              s"$kind frame (sanitized) — an unexpected frame is a failure")
        awaitSettled(client)
        val frames = client.rawReceived.synchronized(client.rawReceived.toList)
        assert(!frames.exists(t =>
            M2TestSupport.decodeServerM2(t).exists(_.isInstanceOf[M2ServerFrame.Reset])),
          s"a held forced read + queued claim signal must NOT reset " +
            s"(sanitized: ${sanitizedFrameKinds(frames)})")
        assert(!client.closed, "the connection must stay open under the serialized wake")
      finally
        server.forest.releaseWindowRead()
        client.close()
    }
  }

  test("slot-scoped credit release in ALL THREE paths — unwatch WINDOW, unwatch HISTORY, and SUPERSEDE — each retains the OTHER slot's credit with a byte-EXACT ACK delta") {
    withM2Server() { server =>
      def ackBytesNow(): Double =
        ujson.read(httpGet(server, "/dark-forest/m2-metrics")._2).obj("ackBytes").num
      // Bounded check-first poll: wait until ackBytes has risen by the byte count of the
      // single ACKed frame — never a fixed-sleep guess (sleep ONLY between polls).
      def awaitAckedDelta(base: Double, delta: Double): Boolean =
        val deadline = System.nanoTime() + FiniteDuration(2, SECONDS).toNanos
        var reached = false
        while !reached && System.nanoTime() < deadline do
          reached = ackBytesNow() >= base + delta
          if !reached then Thread.sleep(20)
        reached
      def isWindowPart(f: M2ServerFrame): Boolean = f match
        case _: M2ServerFrame.Opened | _: M2ServerFrame.Chunk => true
        case _                                                => false
      def isHistoryPage(f: M2ServerFrame): Boolean = f match
        case _: M2ServerFrame.HistoryPage => true
        case _                            => false
      // ---- DIRECTION A: unwatch the WINDOW slot; the HISTORY slot's credit SURVIVES. ----
      val a = connectM2(server, "ana")
      try
        // Hold WINDOW credit: receive the first snapshot part, do NOT ACK it.
        a.sendM2(watchFrame(subId = "w", generation = "1", after = 6))
        a.awaitM2WithBytes(isWindowPart).getOrElse(fail("expected a window part"))
        // Hold HISTORY credit: receive a history page, do NOT ACK it.
        a.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 2))
        val (histA, histBytesA) = a.awaitM2WithBytes(isHistoryPage)
          .getOrElse(fail("expected a history page"))
        val baseA = ackBytesNow()
        // onUnwatch now releases the REMOVED slot's credit by EXACT TAG (removedWindowTag /
        // removedHistoryTag => releaseCreditFor); the OTHER slot's entries + bytes SURVIVE.
        a.sendM2(M2ClientFrame.Unwatch("w", Counter.of("1").get))
        ackOf(a, histA, histBytesA) // byte-accurate history ACK (through=0)
        assert(awaitAckedDelta(baseA, histBytesA.toDouble),
          "unwatching the WINDOW slot must NOT release the HISTORY slot's credit: the " +
            "history ACK must still succeed (byte-EXACT ackBytes delta)")
        assertEquals(ackBytesNow() - baseA, histBytesA.toDouble,
          "the unwatched-window delta must be BYTE-EXACT: ONLY the history ACK's bytes " +
            "were counted (the released window credit released NOTHING of the history's)")
        assert(a.awaitQuiet(FiniteDuration(400, MILLISECONDS)),
          "an unwatched window slot must emit nothing further")
      finally a.close()
      // ---- DIRECTION B: unwatch the HISTORY slot; the WINDOW slot's credit SURVIVES. ----
      val b = connectM2(server, "ben")
      try
        b.sendM2(watchFrame(subId = "w", generation = "1", after = 6))
        val (winB, winBytesB) = b.awaitM2WithBytes(isWindowPart)
          .getOrElse(fail("expected a window part"))
        b.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 2))
        b.awaitM2WithBytes(isHistoryPage).getOrElse(fail("expected a history page"))
        val baseB = ackBytesNow()
        // Unwatching "h" releases ONLY the history tag's credit; the WINDOW entries + their
        // bytes SURVIVE — a byte-accurate window ACK (its watermark) still succeeds.
        b.sendM2(M2ClientFrame.Unwatch("h", Counter.of("1").get))
        ackOf(b, winB, winBytesB)
        assert(awaitAckedDelta(baseB, winBytesB.toDouble),
          "unwatching the HISTORY slot must NOT release the WINDOW slot's credit: the " +
            "window ACK must still succeed (byte-EXACT ackBytes delta)")
        assertEquals(ackBytesNow() - baseB, winBytesB.toDouble,
          "the unwatched-history delta must be BYTE-EXACT: ONLY the window ACK's bytes " +
            "were counted (the released history credit released NOTHING of the window's)")
      finally b.close()
      // ---- DIRECTION C: SUPERSEDE the WINDOW slot (gen 1 -> 2); the HISTORY slot's credit
      // SURVIVES. The supersede path (onWatch) releases the OLD tag's credit via the SAME
      // tag-scoped releaseCreditFor — a DIFFERENT release helper than the old subId-wide
      // unwatch release. A supersede that leaked or desynced credit would make the history
      // ACK mismatch (ackBytes would NOT advance). ----
      val c = connectM2(server, "rae") // Read-only reader (proven readable on n-oak-a)
      try
        // Hold WINDOW credit (gen 1): receive the first snapshot part, do NOT ACK it.
        c.sendM2(watchFrame(subId = "w", generation = "1", after = 6))
        c.awaitM2WithBytes(isWindowPart).getOrElse(fail("expected a gen-1 window part"))
        // Hold HISTORY credit: receive a history page, do NOT ACK it.
        c.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 2))
        val (histC, histBytesC) = c.awaitM2WithBytes(isHistoryPage)
          .getOrElse(fail("expected a history page"))
        val baseC = ackBytesNow()
        // SUPERSEDE: a NEWER generation for the SAME subId cancels gen 1 and releases ONLY
        // (w, gen1)'s credit (tag-scoped); the HISTORY slot (h) is untouched.
        c.sendM2(watchFrame(subId = "w", generation = "2", after = 6))
        ackOf(c, histC, histBytesC) // byte-accurate history ACK (through=0)
        assert(awaitAckedDelta(baseC, histBytesC.toDouble),
          "superseding the WINDOW slot (gen 1 -> 2) must NOT release the HISTORY slot's " +
            "credit: the history ACK must still succeed (byte-EXACT ackBytes delta)")
        assertEquals(ackBytesNow() - baseC, histBytesC.toDouble,
          "the supersede delta must be BYTE-EXACT: ONLY the history ACK's bytes were " +
            "counted (the superseded window credit released NOTHING of the history's)")
      finally c.close()
    }
  }

  test("singleflight: concurrent IDENTICAL window reads coalesce to ONE store read") {
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(100L)
        val key = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"),
          WindowRequest(anchor = None), 100L, Nil, Nil)
        for
          reads <- Ref.of[IO, Int](0)
          gate <- Deferred[IO, Unit]
          started <- Deferred[IO, Unit]
          read = reads.update(_ + 1) *> started.complete(()).void *> gate.get.as(page)
          leader <- runtime.windowSingleFlight(key, read).start
          _ <- started.get // the leader is in-flight (holding the gate)
          waiter <- runtime.windowSingleFlight(key, read).start
          _ <- awaitJoins(runtime, 1L) // DETERMINISTIC barrier: the waiter coalesced
          _ <- gate.complete(())
          leaderPage <- joinPage(leader)
          waiterPage <- joinPage(waiter)
          count <- reads.get
          joins <- runtime.windowFlightJoinsForTests
        yield
          assertEquals(count, 1, "concurrent identical reads must coalesce to ONE store read")
          assertEquals(leaderPage, waiterPage, "the waiter must receive the leader's shared page")
          assertEquals(joins, 1L, "exactly one coalesced waiter join")
      }
    }
  }

  test("singleflight: DIFFERENT actor / request / signal epoch are DIFFERENT flights (never shared)") {
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(100L)
        val baseReq = WindowRequest(anchor = None)
        val baseKey = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"), baseReq, 100L,
          Nil, Nil)
        for
          rA <- Ref.of[IO, Int](0)
          rB <- Ref.of[IO, Int](0)
          rR <- Ref.of[IO, Int](0)
          rE <- Ref.of[IO, Int](0)
          gate <- Deferred[IO, Unit]
          sA <- Deferred[IO, Unit]
          sB <- Deferred[IO, Unit]
          sR <- Deferred[IO, Unit]
          sE <- Deferred[IO, Unit]
          readA = rA.update(_ + 1) *> sA.complete(()).void *> gate.get.as(page)
          readB = rB.update(_ + 1) *> sB.complete(()).void *> gate.get.as(page)
          readR = rR.update(_ + 1) *> sR.complete(()).void *> gate.get.as(page)
          readE = rE.update(_ + 1) *> sE.complete(()).void *> gate.get.as(page)
          fA <- runtime.windowSingleFlight(baseKey, readA).start
          _ <- sA.get
          fB <- runtime.windowSingleFlight(baseKey.copy(actor = ActorId("ben")), readB).start
          _ <- sB.get
          fR <- runtime.windowSingleFlight(
            baseKey.copy(request = baseReq.copy(folds = Set(NodeId("n-x")))), readR).start
          _ <- sR.get
          fE <- runtime.windowSingleFlight(baseKey.copy(signalHead = 999L), readE).start
          _ <- sE.get
          _ <- gate.complete(())
          _ <- joinPage(fA)
          _ <- joinPage(fB)
          _ <- joinPage(fR)
          _ <- joinPage(fE)
          a <- rA.get
          b <- rB.get
          rr <- rR.get
          ee <- rE.get
          joins <- runtime.windowFlightJoinsForTests
        yield
          assertEquals(a, 1, "the base flight read once")
          assertEquals(b, 1, "a DIFFERENT ACTOR reads independently (no sharing)")
          assertEquals(rr, 1, "a DIFFERENT REQUEST reads independently (no sharing)")
          assertEquals(ee, 1, "a DIFFERENT signal epoch reads independently (no sharing)")
          assertEquals(joins, 0L, "NO waiter joined: different scopes never share a flight")
      }
    }
  }

  test("singleflight: a COMPLETED flight is never cached — a later identical read is fresh") {
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(100L)
        val key = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"),
          WindowRequest(anchor = None), 100L, Nil, Nil)
        for
          reads <- Ref.of[IO, Int](0)
          p1 <- runtime.windowSingleFlight(key, reads.update(_ + 1).as(page))
          p2 <- runtime.windowSingleFlight(key, reads.update(_ + 1).as(page))
          count <- reads.get
        yield
          assertEquals(p1, p2, "both reads return their page")
          assertEquals(count, 2, "a completed flight must NOT be cached: the later read is fresh")
      }
    }
  }

  test("singleflight: IDENTICAL coverageAfter cursors coalesce to ONE store read") {
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(100L)
        val baseKey = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"),
          WindowRequest(anchor = None), 100L, Nil, Nil)
        val key = baseKey.copy(coverageAfter = Some(50L))
        for
          reads <- Ref.of[IO, Int](0)
          gate <- Deferred[IO, Unit]
          started <- Deferred[IO, Unit]
          read = reads.update(_ + 1) *> started.complete(()).void *> gate.get.as(page)
          leader <- runtime.windowSingleFlight(key, read).start
          _ <- started.get // the leader is in-flight (holding the gate)
          waiter <- runtime.windowSingleFlight(key, read).start
          _ <- awaitJoins(runtime, 1L) // DETERMINISTIC barrier: the waiter coalesced
          _ <- gate.complete(())
          leaderPage <- joinPage(leader)
          waiterPage <- joinPage(waiter)
          count <- reads.get
          joins <- runtime.windowFlightJoinsForTests
        yield
          assertEquals(count, 1, "IDENTICAL coverageAfter cursors must coalesce to ONE store read")
          assertEquals(leaderPage, waiterPage, "the waiter must receive the leader's shared page")
          assertEquals(joins, 1L, "exactly one coalesced waiter join")
      }
    }
  }

  test("singleflight: DIFFERENT coverageAfter cursors are DIFFERENT flights (never shared)") {
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(100L)
        val baseKey = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"),
          WindowRequest(anchor = None), 100L, Nil, Nil)
        for
          rA <- Ref.of[IO, Int](0)
          rB <- Ref.of[IO, Int](0)
          gate <- Deferred[IO, Unit]
          sA <- Deferred[IO, Unit]
          sB <- Deferred[IO, Unit]
          readA = rA.update(_ + 1) *> sA.complete(()).void *> gate.get.as(page)
          readB = rB.update(_ + 1) *> sB.complete(()).void *> gate.get.as(page)
          fA <- runtime.windowSingleFlight(baseKey.copy(coverageAfter = Some(50L)), readA).start
          _ <- sA.get
          fB <- runtime.windowSingleFlight(baseKey.copy(coverageAfter = Some(60L)), readB).start
          _ <- sB.get
          _ <- gate.complete(())
          _ <- joinPage(fA)
          _ <- joinPage(fB)
          a <- rA.get
          b <- rB.get
          joins <- runtime.windowFlightJoinsForTests
        yield
          assertEquals(a, 1, "the Some(50) coverage cursor reads independently")
          assertEquals(b, 1, "the Some(60) coverage cursor reads independently")
          assertEquals(joins, 0L, "NO waiter joined: different coverageAfter cursors never share a flight")
      }
    }
  }

  test("coverage trust gate: an EXACT scoped proof is trusted (covered=false FAILS CLOSED); malformed / mismatched / unknown-stamp / missing are NEVER covered") {
    val main = ForestId("main")
    val validStamp = Some(RoutingStamp(1L, 2L))
    val exact = synthCoveragePage(main, 100L, validStamp,
      Some(darkforest.core.WindowCoverage(main, 50L, 100L, true)))
    assertEquals(M2Session.trustedCoverageVerdict(exact, main, 50L), Some(true),
      "an EXACT scoped proof with covered=true is trusted")
    val exactFalse = synthCoveragePage(main, 100L, validStamp,
      Some(darkforest.core.WindowCoverage(main, 50L, 100L, false)))
    assertEquals(M2Session.trustedCoverageVerdict(exactFalse, main, 50L), Some(false),
      "an EXACT scoped proof with covered=false FAILS CLOSED (Some(false) => journalGapReset)")
    val wrongForest = synthCoveragePage(main, 100L, validStamp,
      Some(darkforest.core.WindowCoverage(ForestId("other"), 50L, 100L, true)))
    assertEquals(M2Session.trustedCoverageVerdict(wrongForest, main, 50L), None,
      "a proof for a DIFFERENT forest is mismatched => None (never covered)")
    val wrongThrough = synthCoveragePage(main, 100L, validStamp,
      Some(darkforest.core.WindowCoverage(main, 50L, 99L, true)))
    assertEquals(M2Session.trustedCoverageVerdict(wrongThrough, main, 50L), None,
      "a proof whose throughHead != page.head is mismatched => None")
    val wrongAfter = synthCoveragePage(main, 100L, validStamp,
      Some(darkforest.core.WindowCoverage(main, 40L, 100L, true)))
    assertEquals(M2Session.trustedCoverageVerdict(wrongAfter, main, 50L), None,
      "a proof whose afterHead != the exact cursor is mismatched => None")
    val negCursor = synthCoveragePage(main, 100L, validStamp,
      Some(darkforest.core.WindowCoverage(main, -1L, 100L, true)))
    assertEquals(M2Session.trustedCoverageVerdict(negCursor, main, -1L), None,
      "a NEGATIVE cursor is rejected => None")
    val unknownStamp = synthCoveragePage(main, 100L, None,
      Some(darkforest.core.WindowCoverage(main, 50L, 100L, true)))
    assertEquals(M2Session.trustedCoverageVerdict(unknownStamp, main, 50L), None,
      "an UNKNOWN page stamp disables trust => None (pay the separate covers)")
    val missing = synthCoveragePage(main, 100L, validStamp, None)
    assertEquals(M2Session.trustedCoverageVerdict(missing, main, 50L), None,
      "an ABSENT coverage proof => None (fallback to the authoritative separate covers)")
  }

  test("singleflight: DIFFERENT authorized workspaces / grants / FOREST are DIFFERENT flights (never shared)") {
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(100L)
        val req = WindowRequest(anchor = None)
        val baseKey = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"), req, 100L,
          M2Runtime.canonicalScope(List("oak")), M2Runtime.canonicalScope(List("Read", "Claim")))
        for
          rW <- Ref.of[IO, Int](0)
          rG <- Ref.of[IO, Int](0)
          rF <- Ref.of[IO, Int](0)
          gate <- Deferred[IO, Unit]
          sW <- Deferred[IO, Unit]
          sG <- Deferred[IO, Unit]
          sF <- Deferred[IO, Unit]
          readW = rW.update(_ + 1) *> sW.complete(()).void *> gate.get.as(page)
          readG = rG.update(_ + 1) *> sG.complete(()).void *> gate.get.as(page)
          readF = rF.update(_ + 1) *> sF.complete(()).void *> gate.get.as(page)
          fW <- runtime.windowSingleFlight(baseKey.copy(workspaces = List("maple")), readW).start
          _ <- sW.get
          fG <- runtime.windowSingleFlight(
            baseKey.copy(grants = M2Runtime.canonicalScope(List("Read"))), readG).start
          _ <- sG.get
          fF <- runtime.windowSingleFlight(baseKey.copy(forestId = ForestId("other")), readF).start
          _ <- sF.get
          _ <- gate.complete(())
          _ <- joinPage(fW)
          _ <- joinPage(fG)
          _ <- joinPage(fF)
          w <- rW.get
          g <- rG.get
          f <- rF.get
          joins <- runtime.windowFlightJoinsForTests
        yield
          assertEquals(w, 1, "a DIFFERENT authorized-workspace scope reads independently (no sharing)")
          assertEquals(g, 1, "a DIFFERENT grant scope reads independently (no sharing)")
          assertEquals(f, 1, "a DIFFERENT forest reads independently (no sharing)")
          assertEquals(joins, 0L, "NO waiter joined: different auth scope / forest never share a flight")
      }
    }
  }

  test("singleflight: a CANCELED leader RELEASES its joined follower (no hang) and a LATER read is fresh") {
    // runIOTimeout: a HARD bound on the whole test. The no-hang property itself is
    // STRUCTURAL (the leader's guaranteeCase finalizer ALWAYS completes the shared
    // Deferred), so the joins below are deterministic barriers, not sleeps.
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(300L)
        val key = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"),
          WindowRequest(anchor = None), 300L, Nil, Nil)
        for
          reads <- Ref.of[IO, Int](0)
          gate <- Deferred[IO, Unit]
          started <- Deferred[IO, Unit]
          gatedRead = reads.update(_ + 1) *> started.complete(()).void *> gate.get.as(page)
          leader <- runtime.windowSingleFlight(key, gatedRead).start
          _ <- started.get // the leader is in-flight (holding the gate)
          follower <- runtime.windowSingleFlight(key, gatedRead).start
          _ <- awaitJoins(runtime, 1L) // DETERMINISTIC barrier: the follower coalesced
          _ <- leader.cancel // cancel the leader; its finalizer MUST release the follower
          fOutcome <- follower.join // BOUNDED by runIOTimeout; released structurally by the finalizer
          // A canceled leader NEVER produces a page and NEVER fails the follower with
          // an UNRELATED error: the follower is released by the cancellation itself —
          // as a real CancellationException (Errored) or as fiber cancellation
          // (Canceled). A success, or a non-cancellation failure, is the bug.
          // (PATTERN match, NOT `== CEOutcome.Succeeded(page)`: constructing the
          //  generic Outcome.Succeeded would leave its F/E type params undetermined.)
          _ <- fOutcome match
            case CEOutcome.Succeeded(_) =>
              IO.raiseError(new AssertionError(
                "a follower must NOT succeed after its leader was canceled"))
            case CEOutcome.Errored(err) =>
              // MUST be the leader's actual CancellationException — not any failure.
              if err.isInstanceOf[java.util.concurrent.CancellationException] then IO.unit
              else IO.raiseError(new AssertionError(
                "a canceled leader must release its follower with a CancellationException, not " +
                  err.getClass.getSimpleName))
            case CEOutcome.Canceled() =>
              IO.unit // released via fiber-level cancellation — a valid cancellation release
          // A LATER identical read is a FRESH flight (the registry entry was cleared).
          freshPage <- runtime.windowSingleFlight(key, IO.pure(synthPage(301L)))
          readsAfter <- reads.get
        yield
          assertEquals(freshPage.head, 301L, "a later read is a fresh independent flight")
          assertEquals(readsAfter, 1, "the gated leader read ran exactly once; the fresh read bypassed it")
      }
    }
  }

  test("singleflight: a CANCELED follower does NOT disturb the leader; the leader completes and the flight is cleared") {
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(400L)
        val key = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"),
          WindowRequest(anchor = None), 400L, Nil, Nil)
        for
          reads <- Ref.of[IO, Int](0)
          gate <- Deferred[IO, Unit]
          started <- Deferred[IO, Unit]
          gatedRead = reads.update(_ + 1) *> started.complete(()).void *> gate.get.as(page)
          leader <- runtime.windowSingleFlight(key, gatedRead).start
          _ <- started.get // the leader is in-flight (holding the gate)
          follower <- runtime.windowSingleFlight(key, gatedRead).start
          _ <- awaitJoins(runtime, 1L) // DETERMINISTIC barrier: the follower coalesced
          _ <- follower.cancel // cancel ONLY the follower; the leader must be unaffected
          _ <- gate.complete(()) // release the leader's read
          leaderPage <- joinPage(leader) // the leader completes normally with its own page
          // After completion the registry is cleared: a later identical read is fresh.
          freshPage <- runtime.windowSingleFlight(key, IO.pure(synthPage(401L)))
          readsAfter <- reads.get
          joins <- runtime.windowFlightJoinsForTests
        yield
          assertEquals(leaderPage, page,
            "the leader completes with its own read result despite the follower cancel")
          assertEquals(freshPage.head, 401L, "after completion the flight is cleared; a later read is fresh")
          assertEquals(readsAfter, 1, "the gated read ran exactly once")
          assertEquals(joins, 1L, "exactly one coalesced join was counted")
      }
    }
  }

  test("singleflight: a FAILED leader releases its waiter with the shared error; a LATER read retries fresh") {
    // runIOTimeout: HARD bound on the whole test; no-hang is STRUCTURAL (the
    // guaranteeCase finalizer ALWAYS completes the shared Deferred with the error).
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val boom = new RuntimeException("synthetic window read failure")
        val key = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"),
          WindowRequest(anchor = None), 500L, Nil, Nil)
        for
          reads <- Ref.of[IO, Int](0)
          gate <- Deferred[IO, Unit]
          started <- Deferred[IO, Unit]
          failRead = reads.update(_ + 1) *> started.complete(()).void *> gate.get *> IO.raiseError(boom)
          leader <- runtime.windowSingleFlight(key, failRead).start
          _ <- started.get // the leader is in-flight (holding the gate)
          waiter <- runtime.windowSingleFlight(key, failRead).start
          _ <- awaitJoins(runtime, 1L) // DETERMINISTIC barrier: the waiter coalesced
          _ <- gate.complete(()) // release the leader's read -> it FAILS
          leaderOutcome <- leader.join // BOUNDED by runIOTimeout; waiter released structurally
          waiterOutcome <- waiter.join // the waiter sees the SAME shared error (asserted below)
          // A LATER read retries fresh (the failure is NOT cached).
          retryPage <- runtime.windowSingleFlight(key, IO.pure(synthPage(501L)))
          readsAfter <- reads.get
        yield
          assert((leaderOutcome match
            case CEOutcome.Errored(_) => true
            case _                    => false),
            "the leader must fail with the synthetic error")
          assert((waiterOutcome match
            case CEOutcome.Errored(_) => true
            case _                    => false),
            "the waiter must be released with the leader's failure (never hang)")
          assertEquals(retryPage.head, 501L, "a later read retries fresh after the failure")
          assertEquals(readsAfter, 1, "the failed read ran exactly once; the retry is fresh")
      }
    }
  }

  test("strict FIFO ACK: mismatched bytes/generation release NOTHING; the exact ACK releases one") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        client.sendM2(watchFrame(after = 6))
        val (frame, bytes) = client.awaitM2WithBytes({
          case _: M2ServerFrame.Opened => true
          case _                      => false
        }).getOrElse(fail("expected the first part"))

        // Wrong bytes: strict FIFO finds no exact match — credit is NOT released.
        client.sendM2(M2ClientFrame.Applied("w", Counter.of("1").get, Counter.of("0").get, bytes + 1))
        // Wrong generation: foreign/stale ACK — ignored.
        client.sendM2(M2ClientFrame.Applied("w", Counter.of("9").get, frame match
          case M2ServerFrame.Opened(_, _, _, _, _, _, watermark, _) => watermark
          case _ => Counter.of("0").get, bytes))
        // The exact ACK (bytes + through + sub + generation) releases the entry.
        frame match
          case M2ServerFrame.Opened(sub, gen, _, _, _, _, watermark, _) =>
            client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, bytes))
          case _ => fail("unexpected first part")

        // The mismatched ACKs are counted (numeric-only metrics), and the socket lives:
        // the snapshot still completes with byte-accurate ACKs.
        ackUntilReady(client).getOrElse(fail("expected ready after strict-FIFO ACKs"))
        val (_, metricsBody) = httpGet(server, "/dark-forest/m2-metrics")
        val metrics = ujson.read(metricsBody)
        assert(metrics.obj("ackMismatch").num >= 1.0,
          s"expected counted mismatched ACKs, got $metricsBody")
      finally client.close()
    }
  }

  test("strict FIFO ACK ledger: out-of-order, future through and history through release NOTHING; valid FIFO counts matched bytes only") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        def metrics(): ujson.Value =
          val (_, body) = httpGet(server, "/dark-forest/m2-metrics")
          ujson.read(body)
        // Delta-observed (global counters): other suites are never disturbed, and the queue /
        // total-bytes enforcement (queueBytesTotal/peakQueuedBytes) stays SEPARATE from the
        // ledger counters (ackBytes/ackMismatch) asserted here.
        val before = metrics()
        val mismatch0 = before.obj("ackMismatch").num
        val ackBytes0 = before.obj("ackBytes").num

        // Bounded CHECK-FIRST ledger barrier. The server applies EVERY ACK on its OWN evalMap
        // fiber, so a fresh metrics() read can LAG the test's sends — the historical race read
        // the mismatch delta < 2 before the server had caught up. Poll FRESH ACTUAL HTTP metrics
        // until BOTH counter deltas are EXACTLY the wanted values; sleep ONLY between attempts
        // (never as proof); on timeout FAIL with SANITIZED counter deltas only (plain numbers —
        // never raw frames or event payloads).
        def awaitLedgerDelta(desc: String, baseMismatch: Double, baseBytes: Double,
            wantMismatch: Double, wantBytes: Double): Unit =
          val barrierDeadline = System.nanoTime() + FiniteDuration(3, SECONDS).toNanos
          var cur = metrics() // CHECK FIRST: a fresh read before any sleep
          var dm = cur.obj("ackMismatch").num - baseMismatch
          var db = cur.obj("ackBytes").num - baseBytes
          while (dm != wantMismatch || db != wantBytes) && System.nanoTime() < barrierDeadline do
            Thread.sleep(20) // sleep ONLY between attempts
            cur = metrics()
            dm = cur.obj("ackMismatch").num - baseMismatch
            db = cur.obj("ackBytes").num - baseBytes
          assert(dm == wantMismatch && db == wantBytes,
            s"$desc: sanitized ledger deltas did not converge within 3s " +
              s"(got ackMismatch delta=$dm, ackBytes delta=$db; " +
              s"want ackMismatch delta=$wantMismatch, ackBytes delta=$wantBytes)")

        // The baseline snapshot ships Geometry + Labels bands => AT LEAST two outstanding
        // parts (both ride through = page.head; they differ in encoded bytes).
        client.sendM2(watchFrame(after = 6))
        val part1 = client.awaitM2WithBytes({ case _: M2ServerFrame.Opened => true; case _ => false })
          .getOrElse(fail("expected the first part"))
        val part2 = client.awaitM2WithBytes({ case _: M2ServerFrame.Chunk => true; case _ => false })
          .getOrElse(fail("expected a second part (Labels band) for the out-of-order case"))
        // DISTINCT part sizes are REQUIRED: the out-of-order ACK re-sends part2's EXACT bytes
        // against part1's ledger entry, which is only a TRUE mismatch (never an accidental
        // exact-match release) when the two encoded sizes differ.
        assert(part1._2 != part2._2,
          s"the two window parts must have DISTINCT encoded sizes for the out-of-order case " +
            s"(got part1=${part1._2}, part2=${part2._2})")

        // (1) OUT-OF-ORDER with otherwise-exact size: ACK part2's EXACT bytes while part1 is
        //     still the FIRST outstanding entry. Strict FIFO checks part1 => no match.
        part2._1 match
          case M2ServerFrame.Chunk(sub, gen, _, _, _, _, watermark, _) =>
            client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, part2._2))
          case _ => fail("unexpected second part")
        // (2) INCORRECT FUTURE THROUGH: part1's exact bytes but a through beyond the entry.
        part1._1 match
          case M2ServerFrame.Opened(sub, gen, _, _, _, _, watermark, _) =>
            client.sendM2(M2ClientFrame.Applied(sub, gen, Counter.of("999999").get, part1._2))
          case _ => fail("unexpected first part")
        // BARRIER after BOTH invalid window ACKs and BEFORE any valid send: the mismatch delta
        // must be EXACTLY 2 and ackBytes must be UNCHANGED (a mismatch releases/counts NOTHING).
        awaitLedgerDelta("after out-of-order + future-through ACKs", mismatch0, ackBytes0, 2.0, 0.0)

        // The socket must LIVE through mismatches; valid FIFO ACKs now converge.
        // (3) VALID FIFO: part1 exact, then part2 exact.
        part1._1 match
          case M2ServerFrame.Opened(sub, gen, _, _, _, _, watermark, _) =>
            client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, part1._2))
          case _ => fail("unexpected first part")
        part2._1 match
          case M2ServerFrame.Chunk(sub, gen, _, _, _, _, watermark, _) =>
            client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, part2._2))
          case _ => fail("unexpected second part")
        // BARRIER after the valid ACKs: ackBytes must equal the EXACT matched bytes of the two
        // validly-ACKed parts (matched-only counting — nothing more is guessed), and the
        // mismatch delta must STILL be exactly 2 (a valid match never adds a mismatch).
        awaitLedgerDelta("after valid FIFO ACKs", mismatch0, ackBytes0, 2.0,
          (part1._2 + part2._2).toDouble)
        ackUntilReady(client).getOrElse(fail("expected ready"))

        assert(!client.closed, "the socket must stay alive through mismatched ACKs")

        // (4) HISTORY THROUGH: history rides through="0". An exact-bytes ACK with a NON-ZERO
        //     through is a mismatch (ONLY the through differs); the through-0 ACK matches.
        //     Baseline = the settled post-window ledger, read fresh AFTER the barriers above.
        val histBase = metrics()
        val mismatchH = histBase.obj("ackMismatch").num
        val ackBytesH = histBase.obj("ackBytes").num
        client.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 2))
        val hist = client.awaitM2WithBytes({ case _: M2ServerFrame.HistoryPage => true; case _ => false })
          .getOrElse(fail("expected a history page"))
        hist._1 match
          case M2ServerFrame.HistoryPage(sub, gen, _, _, _, _) =>
            // wrong-through EXACT bytes FIRST: a +1 mismatch with ackBytes UNCHANGED.
            client.sendM2(M2ClientFrame.Applied(sub, gen, Counter.of("7").get, hist._2))
            awaitLedgerDelta("after history wrong-through ACK", mismatchH, ackBytesH, 1.0, 0.0)
            // then through-0: +hist bytes and NO further mismatch (the match releases the entry).
            client.sendM2(M2ClientFrame.Applied(sub, gen, Counter.of("0").get, hist._2))
            awaitLedgerDelta("after history through-0 ACK", mismatchH, ackBytesH, 1.0,
              hist._2.toDouble)
          case _ => fail("unexpected history page")
      finally client.close()
    }
  }

  test("a stalled no-ACK reader is disconnected explicitly without stalling healthy clients") {
    withM2Server(m2TestConfig(stallTimeoutMs = 400, payloadBudgetBytes = 4096)) { server =>
      // Grow the forest so one window snapshot exceeds the tiny per-socket budget
      // (the command reserve shrinks proportionally: bound = 4096 - 1024 = 3072 bytes).
      server.forest.addNodesBatch((0 until 30).toList.map { i =>
        TreeNode(NodeId(s"n-oak-stall-$i"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false,
          birth = 900L + i, severity = 0L)
      })
      Thread.sleep(150) // let the shared watcher publish the growth

      // Stalled reader: consumes nothing, ACKs nothing.
      val stalled = M2WsClient.connected(server, "ana")
      try
        stalled.sendM1(helloM2("m2:stalled"))
        stalled.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
        stalled.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
        stalled.sendM2(watchFrame(subId = "sw", after = 200))
        // No m2.applied is ever sent: the server delivers the initial snapshot frames and
        // then MUST cut the stalled reader explicitly after the stall timeout — the socket
        // ends (close sentinel), it is never buffered unboundedly.
        val drainDeadline = System.nanoTime() + FiniteDuration(3, SECONDS).toNanos
        var framesSeen = 0
        while !stalled.closed && System.nanoTime() < drainDeadline do
          stalled.awaitFrame(FiniteDuration(100, MILLISECONDS)).foreach(_ => framesSeen += 1)
        assert(stalled.closed,
          s"a stalled reader must be disconnected, not buffered unboundedly (saw $framesSeen frames)")
        assert(framesSeen >= 1,
          "the server must begin delivering the snapshot before cutting a stalled reader")
      finally stalled.close()

      // A healthy client that ACKs every part stays connected and converges.
      val healthy = M2WsClient.connected(server, "ben")
      try
        healthy.sendM1(helloM2("m2:healthy"))
        healthy.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
        healthy.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
        healthy.sendM2(watchFrame(subId = "hw", after = 200))
        assert(ackUntilReady(healthy).isDefined,
          "the healthy ACKing client must converge to ready")
        // The stalled disconnect is a measured, safe numeric fact.
        val (_, metricsBody) = httpGet(server, "/dark-forest/m2-metrics")
        val metrics = ujson.read(metricsBody)
        assert(metrics.obj("stalledDisconnects").num >= 1.0,
          s"expected a measured stalled disconnect, got $metricsBody")
      finally healthy.close()
    }
  }

  test("unwatch ends the slot; no further frames for it") {
    withM2Server() { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        client.sendM2(M2ClientFrame.Unwatch("w", Counter.of("1").get))
        // The mutation below is a DIRECT store mutation, not a client frame — the
        // transport cannot order it against the unwatch. Give the server's inbound
        // stream a bounded grace to process the unwatch FIRST, so the quietness
        // assertion tests the real contract (no frames AFTER the slot ended), not a
        // wake that legitimately raced an unprocessed unwatch frame.
        Thread.sleep(200)
        server.forest.addNode(TreeNode(NodeId("n-oak-after-unwatch"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 800L, severity = 0L))
        client.awaitFrame(FiniteDuration(400, MILLISECONDS)) match
          case None      => () // quiet ✓
          case Some(frm) => fail(s"an unwatched slot must emit nothing, got: $frm")
      finally client.close()
    }
  }

  // ------------------------------------------------------------------ metrics

  test("the loopback metrics endpoint exposes safe numeric measurements only") {
    withM2Server() { server =>
      val (status, body) = httpGet(server, "/dark-forest/m2-metrics")
      assertEquals(status, 200)
      val json = ujson.read(body)
      val expectedKeys = Set(
        "activeConnections", "activeWindowSubs", "activeHistorySubs", "peakQueuedBytes",
        "partsEmitted", "patchesEmitted", "resnapshots", "droppedGenerations",
        "discardedLateFrames", "resetStaleBase", "resetJournalGap", "resetAccessRevoked",
        "resetOversize", "stalledDisconnects", "poolWaitCount", "poolWaitMaxNanos",
        "journalWakeups", "idleTicks", "projectionTicks", "ackMismatch", "supersededDropped",
        "readsTotal", "ackBytes", "queueBytesTotal",
      )
      assert(json.obj.keySet.subsetOf(expectedKeys),
        s"metrics must stay numeric-only, got ${json.obj.keySet}")
      expectedKeys.foreach(key => assert(json.obj.contains(key), s"missing metric $key"))
      json.obj.values.foreach { value =>
        assert(value match { case _: ujson.Num => true; case _ => false },
          s"every metric must be numeric, got $value")
      }
    }
  }

  test("the loopback routing-metrics endpoint exposes safe numeric routing counters only (SEPARATE from the fixed 24 m2-metrics keys)") {
    withM2Server() { server =>
      val (status, body) = httpGet(server, "/dark-forest/m2-routing-metrics")
      assertEquals(status, 200)
      val json = ujson.read(body)
      // EXACT key set (no more, no fewer): the conservative-routing observability axis is a
      // SEPARATE internal group; the 24 public m2-metrics keys stay byte-identical (the
      // sibling endpoint test above pins those).
      val expectedKeys = Set(
        "routingDecisions", "routingSkips", "routingRefreshes", "windowReadsAvoided",
        "journalProofQueries", "windowReads", "forcedRefreshes", "readWaitCount",
        "readWaitNanos", "windowReadNanos",
      )
      assert(json.obj.keySet == expectedKeys,
        s"routing-metrics must expose EXACTLY the fixed routing keys, got ${json.obj.keySet}")
      // NUMERIC-ONLY / NO SENSITIVE DATA: every value is a JSON number — no ids, no payloads,
      // no actor names, no session material, and no head/cursor values ride this endpoint.
      json.obj.values.foreach { value =>
        assert(value match { case _: ujson.Num => true; case _ => false },
          s"every routing metric must be numeric (no sensitive data), got $value")
      }
      // INTERNAL CONSISTENCY INVARIANTS (hold by construction — these two keys are DERIVED,
      // never independently bumped): routingDecisions == routingSkips + routingRefreshes;
      // windowReadsAvoided == routingSkips (a skip AVOIDS A LOGICAL subscription refresh,
      // NOT a pre-coalescing physical DB call — physical executions are `windowReads`).
      val o = json.obj
      assertEquals(o("routingDecisions").num, o("routingSkips").num + o("routingRefreshes").num,
        "routingDecisions must equal routingSkips + routingRefreshes")
      assertEquals(o("windowReadsAvoided").num, o("routingSkips").num,
        "windowReadsAvoided must equal routingSkips (logical refreshes avoided)")
      // The fixed public metrics endpoint is UNTOUCHED by the routing axis (still 200 with its
      // exact 24-key numeric-only shape) — the two endpoints are independent.
      val (metricsStatus, metricsBody) = httpGet(server, "/dark-forest/m2-metrics")
      assertEquals(metricsStatus, 200)
      assert(ujson.read(metricsBody).obj.keySet.size == 24,
        "the public m2-metrics endpoint must keep EXACTLY its 24 fixed keys")
    }
  }

  test("the CLOCK-driven forced refresh is NEVER skip-routed (routingSkips stays 0; forcedRefreshes rises)") {
    withM2Server(m2TestConfig(projectionTickMs = 100)) { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        awaitSettled(client)
        // Reset AFTER the baseline settles so the counter deltas are attributable to the probe
        // alone (an earlier forced tick may already have bumped forcedRefreshes).
        M2RoutingMetrics.resetAllForTests()
        // A claim-badge mutation with NO journal row and NO head advance is visible ONLY to the
        // CLOCK tick => the forced projection path must re-read. The forced axis is NEVER
        // skip-routed by construction (onProjectionTick calls refreshWindowSlot directly), so the
        // emitted stale-badge patch is the BARRIER proving the forced refresh really ran.
        server.forest.mutateClaimWithoutJournal(
          darkforest.core.ConversationId("conv-oak-target"),
          Some(darkforest.core.ActorId("ana")), 77L)
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) =>
            ops.exists {
              case M2PatchOp.Claim("n-oak-a", ClaimOwner.Owned("ana"), rev) => rev.raw == "77"
              case _                                                        => false
            }
          case _ => false
        }).getOrElse(fail("expected a timer-driven stale-badge patch (forced refresh, unchanged head)"))
        val o = ujson.read(httpGet(server, "/dark-forest/m2-routing-metrics")._2).obj
        assert(o("forcedRefreshes").num >= 1.0,
          s"the clock tick must have forced a refresh, got forcedRefreshes=${o("forcedRefreshes").num}")
        // POSITIVE evidence the forced axis never skips: routingSkips (and its derived
        // windowReadsAvoided) stay at ZERO even though a refresh was unquestionably performed.
        assertEquals(o("routingSkips").num, 0.0,
          "the CLOCK-driven forced path must NEVER be skip-routed")
        assertEquals(o("windowReadsAvoided").num, 0.0,
          "windowReadsAvoided is derived from routingSkips => 0 on the forced axis")
      finally client.close()
    }
  }

  test("a forward head advance NEVER skips without a positive journal proof AND a matching stamp (conservative routing)") {
    withM2Server(m2TestConfig(projectionTickMs = 600000)) { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        awaitSettled(client)
        // Reset AFTER the baseline settles so the deltas are attributable to the probe commit
        // alone (the watcher's initial sample may have queried the proof once at startup).
        M2RoutingMetrics.resetAllForTests()
        server.forest.resetReadCounters()
        // ONE commit advances the head. The watcher queries the shared bounded proof ONCE
        // (journalProofQueries rises); the store default journalRange is None (NO proof) and no
        // RoutingStamp exists yet, so the slot MUST refresh (routingRefreshes rises) and NEVER
        // skip (routingSkips stays 0). A skip REQUIRES BOTH axes to prove "unchanged".
        server.forest.addNode(TreeNode(NodeId("n-oak-noskip"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 950L, severity = 0L))
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) => ops.nonEmpty
          case _                                            => false
        }).getOrElse(fail("expected a patch for the head-advancing commit"))
        val o = ujson.read(httpGet(server, "/dark-forest/m2-routing-metrics")._2).obj
        assert(o("journalProofQueries").num >= 1.0,
          s"the watcher must query the shared journal proof for the advancing head, " +
            s"got journalProofQueries=${o("journalProofQueries").num}")
        assert(o("routingRefreshes").num >= 1.0,
          s"with NO journal proof the slot must REFRESH, got routingRefreshes=${o("routingRefreshes").num}")
        assertEquals(o("routingSkips").num, 0.0,
          "a skip REQUIRES a positive exact journal proof AND a matching stamp — neither exists")
      finally client.close()
    }
  }

  test("stampsAgree is a PURE fail-closed stamp comparison (viewEpoch identity + exact claimWrites delta)") {
    import darkforest.core.RoutingStamp
    def entry(op: String, revBefore: Long, revAfter: Long, owner: Option[darkforest.core.ActorId]) =
      darkforest.core.JournalEntry(seq = 1L, forestId = forestId,
        conversationId = darkforest.core.ConversationId("conv-stamp"), op = op,
        revBefore = revBefore, revAfter = revAfter, ownerAfter = owner, commitHead = 5L)
    val oneClaim = List(entry("claim", 0L, 1L, Some(darkforest.core.ActorId("ana"))))
    // BOTH present, viewEpoch IDENTICAL, claimWrites delta == the interval's well-formed
    // claim/release count (1) => AGREE.
    assertEquals(
      M2Invalidation.stampsAgree(Some(RoutingStamp(3L, 10L)), Some(RoutingStamp(3L, 11L)), Some(oneClaim)),
      true, "identical viewEpoch + delta == 1 well-formed claim => agree")
    // viewEpoch MISMATCH (grants / visibility / topology / pruning bumped) => DISAGREE even if
    // the claimWrites delta matches — a global invalidation can NEVER be skipped.
    assertEquals(
      M2Invalidation.stampsAgree(Some(RoutingStamp(3L, 10L)), Some(RoutingStamp(4L, 11L)), Some(oneClaim)),
      false, "a viewEpoch bump is a global invalidation => never agree")
    // claimWrites delta (3) != the well-formed claim/release count (1) => DISAGREE: the extra 2
    // are claim writes the journal proof cannot see (Pg counts affected claim rows atomically).
    assertEquals(
      M2Invalidation.stampsAgree(Some(RoutingStamp(3L, 10L)), Some(RoutingStamp(3L, 13L)), Some(oneClaim)),
      false, "claimWrites delta 3 != 1 well-formed claim => disagree (unjournaled claim effect)")
    // EITHER stamp missing => DISAGREE (never a vacuous agreement).
    assertEquals(M2Invalidation.stampsAgree(None, Some(RoutingStamp(3L, 10L)), Some(oneClaim)), false,
      "a missing slot stamp never agrees")
    assertEquals(M2Invalidation.stampsAgree(Some(RoutingStamp(3L, 10L)), None, Some(oneClaim)), false,
      "a missing current stamp never agrees")
    // NEGATIVE counters fail closed.
    assertEquals(
      M2Invalidation.stampsAgree(Some(RoutingStamp(-1L, 10L)), Some(RoutingStamp(3L, 11L)), Some(oneClaim)),
      false, "a negative viewEpoch fails closed")
    assertEquals(
      M2Invalidation.stampsAgree(Some(RoutingStamp(3L, -2L)), Some(RoutingStamp(3L, 11L)), Some(oneClaim)),
      false, "a negative claimWrites fails closed")
    // EMPTY interval (entries == None) + delta 0 => AGREE (trivially consistent, no claim writes).
    assertEquals(
      M2Invalidation.stampsAgree(Some(RoutingStamp(3L, 10L)), Some(RoutingStamp(3L, 10L)), None),
      true, "no entries => 0 expected claim writes; delta 0 agrees")
    // A NON-claim/release entry (activity) does NOT count toward the expected delta.
    assertEquals(
      M2Invalidation.stampsAgree(Some(RoutingStamp(3L, 10L)), Some(RoutingStamp(3L, 10L)),
        Some(List(entry("activity", 7L, 7L, None)))),
      true, "an activity entry is not a claim write => delta 0 agrees")
  }

  // ------------------------------------------------------------------ round 3: stamp / scope-loss / uncertainty

  test("singleflight: reads under DIFFERENT dependency stamps are never shared (same head, same request)") {
    // The stamp axis (A/C/D FIXED safety API): an unjournaled hide / claim / grant at the
    // SAME head changes the dependency stamp — a same-head read must NEVER join a stale
    // leader's flight (it would adopt a page from the wrong epoch). `None` (no stamp
    // sampled) shares ONLY with `None`, never blindly across stamp presence.
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(100L)
        val baseReq = WindowRequest(anchor = None)
        // Every variant differs ONLY in its dependency stamp: same actor / forest / request /
        // signal head / authorized scope (same head on ALL of them).
        for
          rV <- Ref.of[IO, Int](0) // viewEpoch moved (same head)
          rC <- Ref.of[IO, Int](0) // claimWrites moved (same head)
          rN <- Ref.of[IO, Int](0) // NO stamp sampled
          gate <- Deferred[IO, Unit]
          sV <- Deferred[IO, Unit]
          sC <- Deferred[IO, Unit]
          sN <- Deferred[IO, Unit]
          readV = rV.update(_ + 1) *> sV.complete(()).void *> gate.get.as(page)
          readC = rC.update(_ + 1) *> sC.complete(()).void *> gate.get.as(page)
          readN = rN.update(_ + 1) *> sN.complete(()).void *> gate.get.as(page)
          fV <- runtime.windowSingleFlight(
            M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"), baseReq, 100L,
              Nil, Nil, Some(RoutingStamp(2L, 0L))), readV).start
          _ <- sV.get
          fC <- runtime.windowSingleFlight(
            M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"), baseReq, 100L,
              Nil, Nil, Some(RoutingStamp(1L, 5L))), readC).start
          _ <- sC.get
          fN <- runtime.windowSingleFlight(
            M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"), baseReq, 100L,
              Nil, Nil, None), readN).start
          _ <- sN.get
          _ <- gate.complete(())
          _ <- joinPage(fV)
          _ <- joinPage(fC)
          _ <- joinPage(fN)
          v <- rV.get
          c <- rC.get
          n <- rN.get
          joins <- runtime.windowFlightJoinsForTests
        yield
          assertEquals(v, 1, "a moved viewEpoch (same head) reads independently (no stale sharing)")
          assertEquals(c, 1, "a moved claimWrites (same head) reads independently (no stale sharing)")
          assertEquals(n, 1, "an UNSTAMPED read shares ONLY with None — never with a stamped flight")
          assertEquals(joins, 0L, "NO waiter joined: different dependency stamps never share a flight")
      }
    }
  }

  test("singleflight: reads under the IDENTICAL dependency stamp DO share one flight (positive control)") {
    // The complement of the disjointness test: stamp EQUALITY must still coalesce (the
    // key is not simply "stamp always differs") — the DETERMINISTIC barrier is the
    // runtime's REAL coalescing counter (awaitJoins), never a sleep guess.
    M2TestSupport.runIOTimeout {
      M2Runtime.resource(new M2TestForest(), ForestId("main"), 50, 2000, 4).use { runtime =>
        val page = synthPage(100L)
        val key = M2Runtime.WindowReadKey(ActorId("ana"), ForestId("main"),
          WindowRequest(anchor = None), 100L, Nil, Nil, Some(RoutingStamp(7L, 3L)))
        for
          reads <- Ref.of[IO, Int](0)
          gate <- Deferred[IO, Unit]
          started <- Deferred[IO, Unit]
          read = reads.update(_ + 1) *> started.complete(()).void *> gate.get.as(page)
          leader <- runtime.windowSingleFlight(key, read).start
          _ <- started.get // the leader is in-flight (holding the gate)
          waiter <- runtime.windowSingleFlight(key, read).start
          _ <- awaitJoins(runtime, 1L) // DETERMINISTIC barrier: the waiter coalesced
          _ <- gate.complete(())
          leaderPage <- joinPage(leader)
          waiterPage <- joinPage(waiter)
          count <- reads.get
          joins <- runtime.windowFlightJoinsForTests
        yield
          assertEquals(count, 1, "an identical stamp shares ONE store read")
          assertEquals(leaderPage, waiterPage, "the waiter must receive the leader's shared page")
          assertEquals(joins, 1L, "exactly one coalesced waiter join (stamp match)")
      }
    }
  }

  test("live SAME-HEAD scope loss purges BOTH slots: window AND history announce accessRevoked") {
    // D's authoritative-stamp store (constructor `authoritativeStamps`): revokeRead BUMPS
    // viewEpoch at the SAME head — an unjournaled authorization change the journal proof
    // cannot see. `revalidateMs` is deliberately LONGER than every await bound below: the
    // interval path is DEAD for this test, so the revocation can ONLY be caught by the
    // epoch-forced gate (triggerEpoch differs from the recorded scope epoch) — the interval
    // bypass is impossible by construction.
    val forest = new M2TestForest(authoritativeStamps = true)
    withM2Server(m2TestConfig(revalidateMs = 60000L), forest) { server =>
      val client = connectM2(server, "rae") // reader: Read only on oak
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        // A live history subscription on a root rae may read (oak scope).
        client.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 5))
        client.awaitM2({
          case M2ServerFrame.HistoryPage("h", _, _, _, _, _) => true
          case _                                             => false
        }).getOrElse(fail("expected the first history page"))
        // SAME-HEAD scope loss: rae loses the oak Read grant — NO journal entry, NO head
        // move, but the authoritative store BUMPS viewEpoch. The epoch-forced gate must
        // catch it (the interval is dead): BOTH slots purge, BOTH announce accessRevoked,
        // and the history subscription must NOT stay visible (a lost scope leaves NO
        // queued content).
        server.forest.revokeRead(darkforest.core.SyntheticSeed.rae, darkforest.core.SyntheticSeed.oak)
        client.awaitM2({
          case M2ServerFrame.Reset("w", _, M2ResetReason.AccessRevoked) => true
          case _                                                        => false
        }, FiniteDuration(5, SECONDS)).getOrElse(
          fail("expected the window slot purged with accessRevoked (epoch-forced gate)"))
        client.awaitM2({
          case M2ServerFrame.Reset("h", _, M2ResetReason.AccessRevoked) => true
          case _                                                        => false
        }, FiniteDuration(5, SECONDS)).getOrElse(
          fail("expected the history slot purged with accessRevoked"))
        // Queued work is rechecked: no further window OR history frames for the purged
        // slots (the queued drop precedes the resets; nothing stays visible).
        assert(client.awaitQuiet(FiniteDuration(400, MILLISECONDS)),
          "purged slots must not emit window or history frames")
      finally client.close()
    }
  }

  test("a FAILED revalidation leaves the session uncertain: no progress until a check succeeds again") {
    // Failure-injection reads wrapper: the SAME forest for the snapshot, but the workspace /
    // grant queries FAIL on demand. A DETERMINISTIC failed-call counter lets the test wait
    // (bounded poll) for the ACTUAL failed call instead of assuming it from a timing window.
    // A failed check must NEVER stamp the auth clock or the recorded epoch: the session goes
    // UNCERTAIN (no skip, no emission) until a check succeeds again — the recovery patch is
    // the POSITIVE evidence the earlier silence was the GATE, not a dead session.
    final class FailingReads(
        forest: M2TestForest,
        failing: AtomicBoolean,
        failedCalls: AtomicLong,
    ) extends ForestReads:
      def workspacesFor(actor: ActorId): IO[List[String]] =
        if failing.get then
          failedCalls.incrementAndGet()
          IO.raiseError(new RuntimeException("injected scope query failure"))
        else forest.workspacesFor(actor)
      def grantsFor(actor: ActorId): IO[List[String]] =
        if failing.get then
          failedCalls.incrementAndGet()
          IO.raiseError(new RuntimeException("injected scope query failure"))
        else forest.grantsFor(actor)
      def snapshot(actor: ActorId, rowLimit: Int): IO[WindowSnapshot] =
        forest.snapshot(actor, rowLimit)

    val forest = new M2TestForest()
    val failing = new AtomicBoolean(false)
    val failedCalls = new AtomicLong(0L)
    val reads = new FailingReads(forest, failing, failedCalls)
    withM2Server(m2TestConfig(revalidateMs = 50), forest, new InMemorySessionStore(),
      Some(reads)) { server =>
      val client = connectM2(server, "ana")
      try
        openWindow(client, after = 6).getOrElse(fail("expected ready"))
        awaitSettled(client)
        // (1) Fail the scope queries; WAIT (bounded check-first poll — NEVER a timing
        // assumption) for the ACTUAL failed call to land, then require quiet.
        failing.set(true)
        val failedDeadline = System.nanoTime() + FiniteDuration(3, SECONDS).toNanos
        while failedCalls.get < 1L && System.nanoTime() < failedDeadline do
          Thread.sleep(20L) // between polls ONLY
        assert(failedCalls.get >= 1L, "the failed scope check must ACTUALLY run (counter)")
        assert(client.awaitQuiet(FiniteDuration(200, MILLISECONDS)),
          "an uncertain session must not emit while the scope check keeps failing")
        // (2) A committed change to an EXISTING authorized oak conversation must make NO
        // progress while the check keeps failing — and the gate must RETRY (the failed-call
        // counter rises: the uncertain session re-checks on every sweep, never a success stamp).
        val before = failedCalls.get
        server.forest.addNode(TreeNode(NodeId("n-oak-uncertain"), forestId, WorkspaceId("oak"),
          darkforest.core.ConversationId("conv-oak-other"), NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false,
          birth = 960L, severity = 0L))
        val patchWhileUncertain = client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, _) => true
          case _                                          => false
        }, FiniteDuration(300, MILLISECONDS))
        assertEquals(patchWhileUncertain, None,
          "a failed scope check must block ALL window progress (uncertain)")
        assert(failedCalls.get > before,
          "the uncertain session must RETRY the failed check (counter rises)")
        // (3) RECOVERY (positive evidence): once the failure clears, a successful check
        // restores progress and the pending change is delivered as REAL data (a non-empty
        // patch) — the session was never dead, only gated.
        failing.set(false)
        client.awaitM2({
          case M2ServerFrame.Patch("w", _, _, _, _, _, ops) => ops.nonEmpty
          case _                                            => false
        }).getOrElse(fail("a successful scope check must restore progress (deliver the pending patch)"))
      finally client.close()
    }
  }

  test("held STAMPED baseline straddling a SAME-HEAD revoke delivers NO stale frames: explicit reset + authorized successor control") {
    // D's authoritative-stamp store: the baseline page carries a RoutingStamp captured AT
    // page capture. The read is HELD at PostCapture (stamp ALREADY captured) so a SAME-HEAD
    // revoke (viewEpoch bump, NO journal entry, NO head move) lands DURING the hold. The
    // journal proof CANNOT see an unjournaled authorization change — only the stamp can.
    // `revalidateMs` is LONGER than every await bound: the interval path is DEAD for this
    // test, so the revocation can ONLY be caught by the epoch-forced gate.
    //
    // WATCHER-PUBLISH BARRIER (deterministic, NEVER a timing guess): a SECOND LIVE rae socket
    // (long interval, live window slot) can ONLY learn of the revoke via the epoch-forced
    // gate; its accessRevoked proves the watcher PUBLISHED the bumped viewEpoch BEFORE the
    // held read is released — so the post-read eligibility check deterministically sees the
    // NEWER published stamp (the stale E1 page lags it) instead of racing the publish.
    val forest = new M2TestForest(authoritativeStamps = true)
    withM2Server(m2TestConfig(revalidateMs = 60000L), forest) { server =>
      val witness = connectM2(server, "rae") // reader: Read only on oak — the BARRIER socket
      val held = connectM2(server, "rae") // the HELD-baseline socket
      try
        // Witness baseline installs BEFORE the gate is armed (its read is NOT held).
        openWindow(witness, after = 6).getOrElse(fail("witness baseline must install"))
        // Arm the gate at POST-CAPTURE: the held baseline read captures its stamp (E1) then
        // HOLDS, straddling the revoke. Send the watch DIRECTLY — openWindow would block on
        // the held Ready.
        val (entered, release) = forest.holdWindowRead(M2WindowReadGateStage.PostCapture)
        try
          held.sendM2(watchFrame(subId = "w", generation = "1", after = 6))
          assert(entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
            "the held baseline read never reached the PostCapture gate")
          // SAME-HEAD revoke: rae loses the oak Read grant — NO journal entry, NO head move,
          // but the authoritative store BUMPS viewEpoch (E1 -> E2).
          forest.revokeRead(darkforest.core.SyntheticSeed.rae, darkforest.core.SyntheticSeed.oak)
          // BARRIER: the witness (interval DEAD) catches E2 via the epoch-forced gate and is
          // purged with accessRevoked — the watcher HAS published E2 before we release.
          assert(
            witness.awaitM2({
              case M2ServerFrame.Reset(_, _, M2ResetReason.AccessRevoked) => true
              case _ => false
            }, FiniteDuration(5, SECONDS)).isDefined,
            "witness did not observe the epoch-forced accessRevoked (watcher-publish barrier)")
          // RELEASE: the held read completes carrying the STALE E1 stamp. releaseWindowRead()
          // also CLEARS the gate stage so the successor control's read is never held.
          forest.releaseWindowRead()
        finally
          forest.releaseWindowRead() // idempotent: guarantee release on any failure path
        // The held baseline is STALE (E1 lags the published E2): it must NEVER be delivered.
        // An explicit reset (accessRevoked via the epoch-forced gate, or staleBase via the
        // post-read eligibility) OR closure must be announced ...
        val announced = held.awaitM2({
          case _: M2ServerFrame.Reset => true
          case _ => false
        }, FiniteDuration(5, SECONDS))
        assert(announced.isDefined || held.closed,
          "the held stale baseline must announce an explicit reset or closure")
        // ... and NO stale Ready/Opened/Chunk frame may EVER have been sent. This is a
        // POSITIVE absence check over rawReceived (EVERY raw frame is recorded), NOT a
        // predicate-filtered awaitM2 that could silently swallow a stale frame.
        val staleKinds = held.rawReceived.synchronized(held.rawReceived.toList).flatMap { text =>
          M2TestSupport.decodeServerM2(text).collect {
            case _: M2ServerFrame.Ready => "Ready"
            case _: M2ServerFrame.Opened => "Opened"
            case _: M2ServerFrame.Chunk => "Chunk"
          }
        }
        assert(staleKinds.isEmpty,
          s"the held stale baseline must NOT deliver Ready/Opened/Chunk frames " +
            s"(sanitized: ${held.rawReceived.synchronized(held.rawReceived.length)} raw frames, " +
            s"staleKinds=[${staleKinds.mkString(",")}])")
      finally
        held.close()
        witness.close()
      // POSITIVE AUTHORIZED SUCCESSOR CONTROL: rae is revoked, so a DIFFERENT authorized
      // actor (ana, worker grants) opens a window successfully — the reset path left the
      // server healthy and an authorized successor install works (non-vacuous control).
      val ctrl = connectM2(server, "ana")
      try
        openWindow(ctrl, after = 6).getOrElse(fail("authorized successor control must install"))
      finally ctrl.close()
    }
  }

  // ===== M6 REAL r6 regression: initial stamped window crossed by a SAME-VIEW ownership write =====
  // r6 full-scale 10x recorded ONE unexpected StaleBase: the CURRENT code sends an explicit
  // StaleBase when the INITIAL baseline's captured stamp LAGS a newer PUBLISHED same-view
  // claimWrites. The POLICY under test (these two deterministic tests): BEFORE any frame, a
  // stale INITIAL page is DISCARDED and EXACTLY ONE new bounded initial read is allowed on the
  // SAME generation; stale rows are NEVER published. If the SECOND read is ALSO overtaken, the
  // result is an EXACT reset (one staleBase, SAME generation) with NO repetition (never a third
  // read). Both tests hold the read at PostCapture (stamp captured) so the crossing is injected
  // DETERMINISTICALLY, and `revalidateMs`/`projectionTickMs` are LONGER than every await bound so
  // the interval/tick path is DEAD — the crossing is caught ONLY by the post-read stamp check.

  test("held STAMPED initial baseline crossed by a SAME-VIEW claim write BEFORE the first frame: the stale page is DISCARDED and EXACTLY ONE fresh same-generation bounded initial read installs a REAL Ready (fresh watermark, n-oak-a LABEL owner ana rev8) — NEVER a reset, EXACTLY 2 window reads") {
    val forest = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    withM2Server(m2TestConfig(revalidateMs = 60000L, projectionTickMs = 60000L), forest) { server =>
      val runtime = server.deps.m2Runtime.get.getOrElse(fail("m2Runtime must be started"))
      val client = connectM2(server, "ana")
      val (entered, _) = forest.holdWindowRead(M2WindowReadGateStage.PostCapture)
      try
        // Arm PostCapture BEFORE the watch (openWindow would block on the held Ready). Read #1
        // captures stamp (viewEpoch=0, claimWrites=0) UNDER the store lock, then HOLDS.
        client.sendM2(watchFrame(subId = "w", generation = "1", after = 6))
        assert(entered.await(5, TimeUnit.SECONDS),
          "the held initial baseline read never reached the PostCapture gate")
        // SAME-VIEW ownership write crossing the held read: claim 7->8 (viewEpoch stays 0).
        val outcome = forest.submit(Command(ForestId("main"), ActorId("ana"),
          CommandId("cmd-h1"), ConversationId("conv-oak-target"), Intent.Claim(7L)))
        assertEquals(outcome.reply, Reply.Claimed(8L), "the crossing claim must produce Reply.Claimed(8)")
        // BARRIER (deterministic, NEVER a timing guess): REQUIRE the ACTUAL published head/stamp —
        // SAME view (viewEpoch=0) with the NEW claimWrites — BEFORE the held read is released.
        val crossed = runtime.currentSignal.map { s =>
          s.head >= 1L && s.stamp.exists(st => st.viewEpoch == 0L && st.claimWrites >= 1L)
        }
        val published = runIOTimeout(pollUntilIO(2000L)(crossed))
        assert(published,
          "the same-view claim must be PUBLISHED (head>=1, stamp viewEpoch=0 claimWrites>=1) before the held read is released")
        // RELEASE: the held read completes carrying the STALE (0,0) stamp; releaseWindowRead also
        // CLEARS the gate so the ONE allowed successor read is never held.
        forest.releaseWindowRead()
        // The stale page must be DISCARDED (never published) and EXACTLY ONE fresh same-generation
        // bounded initial read must install: a REAL Ready with fresh data, and NO reset.
        val ready = ackUntilReady(client).getOrElse(fail(
          "the discarded stale baseline must be replaced by ONE fresh same-generation Ready (no reset); got " +
          sanitizedFrameKinds(client.rawReceived.synchronized(client.rawReceived.toList)).mkString("|")))
        assertEquals(ready.generation.raw, "1", "the successor Ready must be the SAME generation")
        val decoded = client.rawReceived.synchronized(client.rawReceived.toList).flatMap(M2TestSupport.decodeServerM2)
        assertEquals(decoded.collect { case _: M2ServerFrame.Ready => 1 }.length, 1, "EXACTLY ONE Ready frame")
        // A REAL (ACKed) snapshot: parts were delivered and drained by ackUntilReady.
        val parts = partFrames(client.rawReceived.synchronized(client.rawReceived.toList))
        assert(parts.nonEmpty, "the fresh same-generation snapshot must deliver real parts")
        // Fresh watermark: EVERY part and the Ready carry the POST-claim head (1), never the stale 0.
        val watermarks = decoded.collect {
          case f: M2ServerFrame.Opened => f.watermark.toString
          case f: M2ServerFrame.Chunk  => f.watermark.toString
        }
        assert(watermarks.nonEmpty, "the fresh snapshot must carry watermarks")
        assertEquals(watermarks.distinct, List("1"), "every part must carry the fresh post-claim watermark 1")
        assertEquals(ready.watermark.toString, "1", "the Ready watermark must be the fresh post-claim head")
        // Fresh LABEL data: n-oak-a carries the NEW claim badge (owner ana, rev 8) — never the stale row.
        val labels = parts.filter(_._1 == BandKind.Labels).flatMap(_._2)
        val nOakA = labels.find(_.id == "n-oak-a").flatMap(_.claim)
        assertEquals(nOakA.flatMap(_.owner), Some("ana"), "the fresh baseline must carry n-oak-a LABEL owner ana")
        assertEquals(nOakA.map(_.claimRev.raw), Some("8"), "the fresh baseline must carry n-oak-a LABEL rev 8")
        // NO reset for the FIRST crossing, and EXACTLY two physical window reads (initial + successor).
        assertEquals(decoded.collect { case _: M2ServerFrame.Reset => 1 }.length, 0,
          "the first same-view crossing must NOT produce a reset")
        assertEquals(forest.windowReads, 2,
          "EXACTLY two window reads: the discarded stale initial + the one fresh successor")
      finally
        forest.releaseWindowRead() // idempotent: guarantee release on any failure path
        client.close()
    }
  }

  test("held STAMPED initial baseline whose ONE allowed successor read is ALSO overtaken by a SECOND same-view write: EXACT one staleBase reset for the SAME generation, NO opened/chunk/ready, NO repeat — EXACTLY 2 window reads") {
    val forest = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
    withM2Server(m2TestConfig(revalidateMs = 60000L, projectionTickMs = 60000L), forest) { server =>
      val runtime = server.deps.m2Runtime.get.getOrElse(fail("m2Runtime must be started"))
      val client = connectM2(server, "ana")
      val (entered1, release1) = forest.holdWindowRead(M2WindowReadGateStage.PostCapture)
      try
        client.sendM2(watchFrame(subId = "w", generation = "1", after = 6))
        assert(entered1.await(5, TimeUnit.SECONDS),
          "the held initial baseline read never reached the PostCapture gate")
        // FIRST same-view crossing: claim 7->8 (viewEpoch stays 0), PUBLISHED before the release.
        val claim1 = forest.submit(Command(ForestId("main"), ActorId("ana"),
          CommandId("cmd-h1"), ConversationId("conv-oak-target"), Intent.Claim(7L)))
        assertEquals(claim1.reply, Reply.Claimed(8L), "the first crossing claim must produce Reply.Claimed(8)")
        val crossed1 = runtime.currentSignal.map { s =>
          s.head >= 1L && s.stamp.exists(st => st.viewEpoch == 0L && st.claimWrites >= 1L)
        }
        val published1 = runIOTimeout(pollUntilIO(2000L)(crossed1))
        assert(published1, "the first same-view claim must be PUBLISHED before the first held read is released")
        // RE-ARM a SECOND PostCapture gate WHILE read #1 is still held: holdWindowRead REPLACES
        // the gate, so read #1 stays held on its OWN saved release latch (release1).
        val (entered2, _) = forest.holdWindowRead(M2WindowReadGateStage.PostCapture)
        // Release read #1 DIRECTLY on its saved latch (releaseWindowRead would hit the re-armed
        // gate instead). Read #1 is stale ((0,0) lags the published (0,1)) => DISCARDED, and the
        // ONE allowed successor read is issued on the SAME generation => it enters the re-armed gate.
        release1.countDown()
        assert(entered2.await(5, TimeUnit.SECONDS),
          "the one allowed successor read must enter the re-armed PostCapture gate (the stale initial is discarded, not reset)")
        // SECOND same-view crossing WHILE the successor read is held: release the claim (ana owns
        // rev 8) via a REAL submit — journaled, so the watcher RE-PUBLISHES an advanced claimWrites.
        val release2 = forest.submit(Command(ForestId("main"), ActorId("ana"),
          CommandId("cmd-h2"), ConversationId("conv-oak-target"), Intent.Release(8L)))
        assertEquals(release2.reply, Reply.Released(9L), "the second crossing release must produce Reply.Released(9)")
        val crossed2 = runtime.currentSignal.map { s =>
          s.head >= 2L && s.stamp.exists(st => st.viewEpoch == 0L && st.claimWrites >= 2L)
        }
        val published2 = runIOTimeout(pollUntilIO(2000L)(crossed2))
        assert(published2,
          "the second same-view write must be PUBLISHED (same epoch, claimWrites>=2) before the successor read is released")
        // Release the successor read: it captured (0,1) and now lags the published (0,2) => the
        // SECOND overtaking is an EXACT reset (one staleBase, SAME generation), with NO repetition.
        forest.releaseWindowRead()
        val resetFrame = client.awaitM2({
          case M2ServerFrame.Reset("w", _, M2ResetReason.StaleBase) => true
          case _ => false
        }, FiniteDuration(5, SECONDS)).getOrElse(fail(
          "the second overtaking must produce EXACTLY one staleBase reset; got " +
          sanitizedFrameKinds(client.rawReceived.synchronized(client.rawReceived.toList)).mkString("|")))
        resetFrame match
          case M2ServerFrame.Reset("w", gen, M2ResetReason.StaleBase) =>
            assertEquals(gen.raw, "1", "the staleBase reset must target the SAME generation")
          case other => fail(s"unreachable: expected a staleBase reset, got $other")
        val decoded = client.rawReceived.synchronized(client.rawReceived.toList).flatMap(M2TestSupport.decodeServerM2)
        assertEquals(decoded.collect { case _: M2ServerFrame.Reset => 1 }.length, 1,
          "EXACTLY ONE reset (no repeat)")
        assertEquals(decoded.collect { case _: M2ServerFrame.Opened => 1 }.length
          + decoded.collect { case _: M2ServerFrame.Chunk => 1 }.length
          + decoded.collect { case _: M2ServerFrame.Ready => 1 }.length, 0,
          "NO opened/chunk/ready may ever be published for the overtaken baseline")
        assertEquals(forest.windowReads, 2,
          "EXACTLY two window reads (initial + the one successor) — the second overtaking resets, NEVER a third read")
      finally
        release1.countDown() // idempotent: the first read can NEVER hang
        forest.releaseWindowRead() // idempotent: release the re-armed gate on any failure path
        client.close()
    }
  }

  // ===== m2-C-watch-1654 (iteration 2): per-runtime RoutingWatch handle lifecycle =====
  // DETERMINISTIC, focused tests for the EXACTLY-ONE resource-scoped RoutingWatch handle:
  // single acquisition / sampler REUSE across repeated update+await calls / ordered shutdown
  // (close AFTER the in-flight held await COMPLETES — no overlap, no post-close use), the
  // atomic + legacy paths with REAL counter proofs, and REAL recovery after a thrown
  // await/update (tracked failure + completed success + fresh advance publication). ONE
  // shared bounded CHECK-FIRST poll (pollUntil below): a sleep is NEVER the proof.
  // GROUNDING: `RoutingWatch` / `openRoutingWatch` are A's LANDED core API (integration
  // m2-C-watch-integrate-1713); the build remains the API arbiter.

  /**
   * The ONE shared bounded CHECK-FIRST IO poll for ALL handle tests (EFFECTFUL variant):
   * runs the `probe` effect FIRST, sleeps 20ms ONLY between attempts, bounded by a nanoTime
   * deadline; the recursion AND the deadline read are DEFERRED. A sleep is NEVER the proof
   * — the probe's result is.
   */
  private def pollUntilIO(budgetMs: Long)(probe: IO[Boolean]): IO[Boolean] =
    val deadline = System.nanoTime() + FiniteDuration(budgetMs, MILLISECONDS).toNanos
    def loop: IO[Boolean] =
      IO.defer {
        probe.flatMap { reached =>
          if reached then IO.pure(true)
          else if System.nanoTime() < deadline then IO.sleep(20L.millis) *> IO.defer(loop)
          else IO.pure(false)
        }
      }
    loop

  /** The by-name variant: delegates to [[pollUntilIO]] via `IO(cond)`. */
  private def pollUntil(budgetMs: Long)(cond: => Boolean): IO[Boolean] =
    pollUntilIO(budgetMs)(IO(cond))

  test("RoutingWatch handle: ONE acquisition, sampler REUSE across repeated update+await calls, ordered shutdown — close AFTER the in-flight held await COMPLETES; no concurrency, no overlap, no post-close use") {
    M2TestSupport.runIOTimeout {
      val store = new RoutingWatchTestStore(new M2TestForest())
      M2Runtime.resource(store, ForestId("main"), 50, 2000, 4).use { _ =>
        for
          // PHASE 1 (reuse): WITHOUT the hold the sampler cycles freely (each await is
          // bounded by awaitTimeoutMs) — prove update AND await ACTUALLY REPEAT on the
          // SAME handle before any shutdown exercise.
          repeated <- pollUntil(3000L)(
            store.handle.updateCalls.get() >= 2L && store.handle.awaitCalls.get() >= 2L)
          // PHASE 2 (held in-flight): arm the deterministic ONE-SHOT hold; the NEXT await
          // the sampler enters is held on the latch (bounded natural timeout — never an
          // external helper fiber).
          _ <- IO { store.handle.holdAwaits = true }
          held <- pollUntil(3000L)(store.handle.holdEntered.getCount == 0L)
          inFlightNow <- IO(store.handle.inFlight)
          opensDuring <- IO(store.openCalls.get())
        yield
          assert(repeated, "the sampler must REPEAT its update AND await calls on the ONE handle")
          assert(held, "the sampler's next await must reach the handle and be HELD in-flight")
          assertEquals(inFlightNow, 1L, "exactly ONE handle call in-flight while held")
          assertEquals(opensDuring, 1L, "EXACTLY ONE acquisition so far")
        // END OF BODY => release: tick cancel -> sampler cancel WAITS (uncancelable) for the
        // in-flight held await -> its bounded natural timeout COMPLETES it -> the cancel
        // finishes -> handle close -> pool shutdown. No sleep is the proof.
      } *> IO {
        val ev = store.handle.events
        val closeIdx = ev.indexOf("close")
        val holdIdx = ev.indexOf("await:hold-completed")
        val exitIdx = ev.lastIndexOf("await:exit")
        assertEquals(store.openCalls.get(), 1L, "EXACTLY ONE acquisition per runtime")
        assertEquals(store.handle.closeCalls.get(), 1L, "EXACTLY ONE release (close) per runtime")
        assert(closeIdx >= 0, "the close event must be recorded in the ordered log")
        assert(store.handle.holdTimedOut,
          "the held await must have reached its bounded NATURAL timeout (holdRelease.await returned false)")
        assert(holdIdx >= 0, "the held await's hold-specific completion must be logged")
        assert(holdIdx < closeIdx, "the hold-specific completion must be logged BEFORE close")
        assert(exitIdx >= 0, "an await:exit event must exist (a missing one must NOT pass vacuously via -1)")
        assert(exitIdx < closeIdx,
          "the in-flight await must COMPLETE (exit) BEFORE the handle closes")
        assertEquals(store.handle.inFlightAtClose, 0L, "close must NEVER overlap an in-flight call")
        assertEquals(store.handle.concurrentEntries.get(), 0L, "NO concurrent handle use")
        assertEquals(store.handle.closedUses.get(), 0L, "NO handle use after close")
      }
    }
  }

  test("RoutingWatch handle: the ADVANCING atomic path proves Reply.Claimed(8), the EXACT head advance, the POSITIVE stamp + proof contents, positive updateSome and ZERO fallback routingSample/journalRange") {
    M2TestSupport.runIOTimeout {
      val forest = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
      val store = new RoutingWatchTestStore(forest)
      M2Runtime.resource(store, ForestId("main"), 50, 2000, 4).use { runtime =>
        for
          // ORDERING barrier: the sampler's FIRST update must have COMPLETED and its FIRST
          // await STARTED before the claim is submitted — the sampler can NEVER miss it.
          started <- pollUntil(3000L)(
            store.handle.updateCalls.get() >= 1L && store.handle.awaitCalls.get() >= 1L)
          outcome <- IO(forest.submit(
            Command(ForestId("main"), ActorId("ana"), CommandId("cmd-c1"),
              ConversationId("conv-oak-target"), Intent.Claim(7L))))
          // The signal is the ONLY valid barrier: lastAdvancing is set BEFORE publishing.
          advanced <- pollUntilIO(3000L)(runtime.currentSignal.map(_.head >= 1L))
          signal <- runtime.currentSignal
          headNow <- IO(forest.head(ForestId("main")))
          someUpdates <- IO(store.handle.updateSome.get())
          opens <- IO(store.openCalls.get())
        yield
          assert(started, "the sampler must complete its first update and start its first await BEFORE the claim")
          assertEquals(outcome.reply, Reply.Claimed(8L), "the claim must produce the ACTUAL Reply.Claimed(8)")
          assertEquals(outcome.revision, 8L, "the claim outcome revision must be 8")
          assertEquals(headNow, 1L, "the head must advance EXACTLY 0 -> 1")
          assert(advanced, "the signal must ADVANCE past 0 via the atomic path (lastAdvancing alone is set BEFORE publishing and cannot be the only barrier)")
          assertEquals(signal.head, 1L, "the published signal head must be EXACTLY 1")
          val advancing = store.handle.lastAdvancing.get
          assertEquals(advancing.head, 1L, "the advancing atomic update must report head 1")
          assertEquals(advancing.stamp, Some(RoutingStamp(0L, 1L)),
            "the advancing update must carry the POSITIVE (viewEpoch=0, claimWrites=1) stamp")
          assertEquals(signal.stamp, advancing.stamp, "the published signal must carry the SAME stamp as the advancing update")
          assertEquals(signal.proof, advancing.proof, "the published signal must carry the SAME proof as the advancing update")
          val proof = advancing.proof.getOrElse(fail("the advancing atomic update must carry the suffix proof"))
          assertEquals(proof.map(_.op), List("claim"), "the proof must be the claim journal row")
          assertEquals(proof.map(_.commitHead), List(1L), "the proof row must carry commit_head 1")
          assertEquals(proof.map(_.revBefore), List(7L), "the proof row must carry revBefore 7")
          assertEquals(proof.map(_.revAfter), List(8L), "the proof row must carry revAfter 8")
          assertEquals(proof.map(_.ownerAfter), List(Some(ActorId("ana"))), "the proof row must carry ownerAfter ana")
          assert(someUpdates >= 2L, "updateSome must be POSITIVE (the atomic path returned Some)")
          assertEquals(forest.journalRangeCalls, 0, "ZERO fallback journalRange on the atomic path")
          assertEquals(forest.routingSampleCalls, 0, "ZERO fallback routingSample on the atomic path")
          assertEquals(opens, 1L, "EXACTLY ONE acquisition")
      }
    }
  }

  test("RoutingWatch handle: the UNSUPPORTED (None) path falls back to the REAL legacy bracket — None counted, the bracket journalRange + bracketing samples executed, and the EXACT advancing signal") {
    M2TestSupport.runIOTimeout {
      val forest = new M2TestForest(authoritativeStamps = true, atomicRouting = false)
      val store = new RoutingWatchTestStore(forest)
      M2Runtime.resource(store, ForestId("main"), 50, 2000, 4).use { runtime =>
        for
          // ORDERING barrier: the sampler's FIRST update must have COMPLETED and its FIRST
          // await STARTED before the claim is submitted.
          started <- pollUntil(3000L)(
            store.handle.updateCalls.get() >= 1L && store.handle.awaitCalls.get() >= 1L)
          outcome <- IO(forest.submit(
            Command(ForestId("main"), ActorId("ana"), CommandId("cmd-c1"),
              ConversationId("conv-oak-target"), Intent.Claim(7L))))
          advanced <- pollUntilIO(3000L)(runtime.currentSignal.map(_.head >= 1L))
          signal <- runtime.currentSignal
          headNow <- IO(forest.head(ForestId("main")))
          noneCount <- IO(store.handle.updateNone.get())
          bracketQueries <- IO(forest.journalRangeCalls)
          bracketSamples <- IO(forest.routingSampleCalls)
          forestAtomicCalls <- IO(forest.routingUpdateCalls)
          trace <- IO(store.trace)
          opens <- IO(store.openCalls.get())
        yield
          assert(started, "the sampler must complete its first update and start its first await BEFORE the claim")
          assert(advanced, "the legacy fallback must publish the advancing head on the signal")
          assertEquals(outcome.reply, Reply.Claimed(8L), "the claim must produce the ACTUAL Reply.Claimed(8)")
          assertEquals(signal.head, 1L, "the signal head must be EXACTLY 1 after the single claim")
          assertEquals(headNow, 1L, "the head must be EXACTLY 1")
          assertEquals(signal.stamp, Some(RoutingStamp(0L, 1L)),
            "the published signal must carry the REAL advancing stamp")
          val sigProof = signal.proof.getOrElse(fail("the published signal must carry the bracket proof"))
          assertEquals(sigProof.map(_.op), List("claim"), "the signal proof must be the claim journal row")
          assertEquals(sigProof.map(_.commitHead), List(1L), "the signal proof row must carry commit_head 1")
          assertEquals(sigProof.map(_.revBefore), List(7L), "the signal proof row must carry revBefore 7")
          assertEquals(sigProof.map(_.revAfter), List(8L), "the signal proof row must carry revAfter 8")
          assertEquals(sigProof.map(_.ownerAfter), List(Some(ActorId("ana"))), "the signal proof row must carry ownerAfter ana")
          assert(noneCount >= 2L, "the handle's routingUpdate must return None at least twice (initial + advancing cycle; unsupported => fallback engaged)")
          // PIN the advancing bracket INDEPENDENT of legal idle samples: a CONTIGUOUS
          // subsequence sample(head=1) -> range(0,1] -> sample(head=1) in the ordered trace.
          val bracketPinned = trace.indices.exists { i =>
            i + 2 < trace.length &&
            trace(i).startsWith("sample(head=1,") &&
            trace(i + 1) == "range(0,1,present=true)" &&
            trace(i + 2).startsWith("sample(head=1,")
          }
          assert(bracketPinned,
            "the REAL bracket must be pinned as a CONTIGUOUS subsequence: sample(head=1) -> range(0,1] -> sample(head=1)")
          assertEquals(bracketQueries, 1, "EXACTLY ONE bracket proof query (journalRange) per single advance — idle sampling never queries")
          assert(bracketSamples >= 3, "at least the initial + advancing + bracketing samples must run (legal idle samples only ADD)")
          assertEquals(forestAtomicCalls, 0, "the forest's routingUpdate counter stays 0 (unsupported => never counted)")
          assertEquals(opens, 1L, "EXACTLY ONE acquisition")
      }
    }
  }

  test("RoutingWatch handle: a THROWN awaitJournalChange is a REAL tracked failure the sampler RECOVERS from — a completed successful update+await follows, then a known command's advance STILL publishes; ONE open, no early close, finalized once") {
    M2TestSupport.runIOTimeout {
      val forest = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
      val store = new RoutingWatchTestStore(forest, awaitThrows = 1L) // the FIRST await ACTUALLY throws
      M2Runtime.resource(store, ForestId("main"), 50, 2000, 4).use { runtime =>
        for
          // The FIRST await must ACTUALLY FAIL (tracked separately from mere entry).
          failed <- pollUntil(3000L)(store.handle.awaitThrown.get() >= 1L)
          // REAL recovery: a COMPLETED successful update AND await must FOLLOW the throw.
          // updateReturned >= 2: the FIRST update completed BEFORE the await failure, and the
          // post-backoff retry update completed too — a re-entered call alone proves nothing.
          recovered <- pollUntil(3000L)(
            store.handle.updateReturned.get() >= 2L && store.handle.awaitReturned.get() >= 1L)
          earlyClose <- IO(store.handle.closeCalls.get())
          // FRESH advance with a KNOWN command AFTER recovery: the sampler is fully healthy.
          outcome <- IO(forest.submit(
            Command(ForestId("main"), ActorId("ana"), CommandId("cmd-c1"),
              ConversationId("conv-oak-target"), Intent.Claim(7L))))
          advanced <- pollUntilIO(3000L)(runtime.currentSignal.map(_.head >= 1L))
          opens <- IO(store.openCalls.get())
        yield
          assert(failed, "the first awaitJournalChange must ACTUALLY throw (tracked failure)")
          assertEquals(outcome.reply, Reply.Claimed(8L), "the claim must produce the ACTUAL Reply.Claimed(8)")
          assert(recovered, "a COMPLETED successful update (>=2: the first precedes the await failure, then the retry) AND a successful await must follow the thrown one (real recovery)")
          assertEquals(earlyClose, 0L, "the handle must NOT close early while the runtime is live")
          assert(advanced, "after recovery, the known command's advance must STILL publish (signal head >= 1)")
          assertEquals(opens, 1L, "the SAME handle: EXACTLY ONE acquisition")
      } *> IO {
        assertEquals(store.handle.closeCalls.get(), 1L, "finalized EXACTLY once on release")
        assertEquals(store.openCalls.get(), 1L, "still EXACTLY ONE acquisition after release")
      }
    }
  }

  test("RoutingWatch handle: a THROWN routingUpdate is a REAL tracked failure the sampler RECOVERS from — a completed successful update+await follows, then a known command's advance STILL publishes; ONE open, no early close, finalized once") {
    M2TestSupport.runIOTimeout {
      val forest = new M2TestForest(authoritativeStamps = true, atomicRouting = true)
      val store = new RoutingWatchTestStore(forest, updateThrows = 1L) // the FIRST update ACTUALLY throws
      M2Runtime.resource(store, ForestId("main"), 50, 2000, 4).use { runtime =>
        for
          // The FIRST update must ACTUALLY FAIL (tracked separately from mere entry).
          failed <- pollUntil(3000L)(store.handle.updateThrown.get() >= 1L)
          // REAL recovery: a COMPLETED successful update AND await must FOLLOW the throw.
          recovered <- pollUntil(3000L)(
            store.handle.updateReturned.get() >= 1L && store.handle.awaitReturned.get() >= 1L)
          earlyClose <- IO(store.handle.closeCalls.get())
          // FRESH advance with a KNOWN command AFTER recovery: the sampler is fully healthy.
          outcome <- IO(forest.submit(
            Command(ForestId("main"), ActorId("ana"), CommandId("cmd-c1"),
              ConversationId("conv-oak-target"), Intent.Claim(7L))))
          advanced <- pollUntilIO(3000L)(runtime.currentSignal.map(_.head >= 1L))
          opens <- IO(store.openCalls.get())
        yield
          assert(failed, "the first routingUpdate must ACTUALLY throw (tracked failure)")
          assertEquals(outcome.reply, Reply.Claimed(8L), "the claim must produce the ACTUAL Reply.Claimed(8)")
          assert(recovered, "a COMPLETED successful update AND await must follow the thrown one (real recovery)")
          assertEquals(earlyClose, 0L, "the handle must NOT close early while the runtime is live")
          assert(advanced, "after recovery, the known command's advance must STILL publish (signal head >= 1)")
          assertEquals(opens, 1L, "the SAME handle: EXACTLY ONE acquisition")
      } *> IO {
        assertEquals(store.handle.closeCalls.get(), 1L, "finalized EXACTLY once on release")
        assertEquals(store.openCalls.get(), 1L, "still EXACTLY ONE acquisition after release")
      }
    }
  }

/**
 * m2-C-watch-1654 (iteration 2) TEST-LOCAL handle: a counting, throwable, HOLDABLE
 * [[darkforest.core.RoutingWatch]] for the focused handle tests. Instrumentation:
 * entered / ACTUAL-failure / completed-success counters per method; an in-flight gauge with
 * enter/exit recorded in FINALLY; concurrent-entry and closed-use detection (INCLUDING use
 * entering DURING close); an ordered event log (enter/exit/close) for the BEFORE-close
 * proof; and a deterministic ONE-SHOT held await on a bounded latch — the bounded natural
 * timeout completes it (never an external helper fiber, never a sleep-as-proof).
 * NOT for concurrent use. GROUNDING: `RoutingWatch` is A's LANDED core API (integration
 * m2-C-watch-integrate-1713); the build remains the API arbiter.
 */
private[server] final class RoutingWatchTestHandle(
    underlying: M2TestForest,
    forestId: ForestId,
    throwAwaitTimes: AtomicLong,
    throwUpdateTimes: AtomicLong,
) extends RoutingWatch:
  // entered / ACTUAL failures / completed successfully:
  val updateCalls = new AtomicLong(0L)
  val updateThrown = new AtomicLong(0L)
  val updateReturned = new AtomicLong(0L)
  val updateSome = new AtomicLong(0L)
  val updateNone = new AtomicLong(0L)
  val awaitCalls = new AtomicLong(0L)
  val awaitThrown = new AtomicLong(0L)
  val awaitReturned = new AtomicLong(0L)
  val closeCalls = new AtomicLong(0L)
  // overlap / closed-use detection + ordered event log + the deterministic hold:
  private val inFlightCounter = new AtomicLong(0L)
  val concurrentEntries = new AtomicLong(0L)
  val closedUses = new AtomicLong(0L)
  @volatile var inFlightAtClose: Long = -1L
  @volatile var closed: Boolean = false
  @volatile var holdAwaits: Boolean = false
  @volatile var holdTimedOut: Boolean = false
  @volatile var lastAdvancing: Option[RoutingUpdate] = None
  private val eventLog = scala.collection.mutable.ArrayBuffer.empty[String]
  val holdEntered = new CountDownLatch(1)
  private val holdRelease = new CountDownLatch(1)

  def inFlight: Long = inFlightCounter.get()
  def events: List[String] = eventLog.synchronized(eventLog.toList)

  private def enter(kind: String, calls: AtomicLong): Unit =
    val n = inFlightCounter.incrementAndGet()
    calls.incrementAndGet()
    if n > 1L then concurrentEntries.incrementAndGet()
    if closed then closedUses.incrementAndGet()
    eventLog.synchronized(eventLog += s"$kind:enter")

  private def exit(kind: String): Unit =
    inFlightCounter.decrementAndGet()
    eventLog.synchronized(eventLog += s"$kind:exit")

  def routingUpdate(previousHead: Long, suffixHeads: Int): Option[RoutingUpdate] =
    enter("update", updateCalls)
    try
      if throwUpdateTimes.getAndDecrement() > 0L then
        updateThrown.incrementAndGet()
        throw new RuntimeException("test: routingUpdate thrown")
      val result = underlying.routingUpdate(forestId, previousHead, suffixHeads)
      updateReturned.incrementAndGet()
      result.foreach { update =>
        updateSome.incrementAndGet()
        if update.head > previousHead then lastAdvancing = Some(update)
      }
      if result.isEmpty then updateNone.incrementAndGet()
      result
    finally exit("update")

  def awaitJournalChange(atLeastSeq: Long, timeoutMillis: Long): Boolean =
    enter("await", awaitCalls)
    try
      if throwAwaitTimes.getAndDecrement() > 0L then
        awaitThrown.incrementAndGet()
        throw new RuntimeException("test: awaitJournalChange thrown")
      if holdAwaits && holdEntered.getCount > 0L then
        // DETERMINISTIC ONE-SHOT HOLD: announce in-flight, then wait the latch with the
        // BOUNDED natural timeout (1s); an elapsed hold COMPLETES the await as `false`
        // (a timeout is NEVER "advanced"). Never an external helper fiber. The test VERIFIES
        // the natural timeout ACTUALLY occurred (holdTimedOut) and that this hold-specific
        // completion is logged BEFORE close.
        holdEntered.countDown()
        holdTimedOut = !holdRelease.await(1000L, TimeUnit.MILLISECONDS)
        eventLog.synchronized(eventLog += "await:hold-completed")
        awaitReturned.incrementAndGet()
        false
      else
        val result = underlying.awaitJournalChange(forestId, atLeastSeq, timeoutMillis)
        awaitReturned.incrementAndGet()
        result
    finally exit("await")

  def close(): Unit =
    closed = true // FIRST: any use ENTERING during close is detected as closed-use
    inFlightAtClose = inFlightCounter.get()
    closeCalls.incrementAndGet()
    eventLog.synchronized(eventLog += "close")

/**
 * m2-C-watch-1654 (iteration 2) TEST-LOCAL store: delegates EVERY ForestReadStore method to an
 * internal M2TestForest (final — cannot be subclassed) and OVERRIDES openRoutingWatch to hand
 * out the counting [[RoutingWatchTestHandle]] (EXACTLY ONE per acquisition). Delegation
 * signatures mirror core's ForestStore / ForestReadStore exactly as read from the traits at
 * authoring time; the build remains the API arbiter (NO compile under this static grant).
 */
private[server] final class RoutingWatchTestStore(
    val underlying: M2TestForest,
    awaitThrows: Long = 0L,
    updateThrows: Long = 0L,
) extends ForestReadStore:
  val openCalls = new AtomicLong(0L)
  @volatile var handle: RoutingWatchTestHandle = null
  private val awaitThrowsRemaining = new AtomicLong(awaitThrows)
  private val updateThrowsRemaining = new AtomicLong(updateThrows)

  override def openRoutingWatch(forestId: ForestId): RoutingWatch =
    openCalls.incrementAndGet()
    val h = new RoutingWatchTestHandle(underlying, forestId, awaitThrowsRemaining, updateThrowsRemaining)
    handle = h
    h

  // ---- ForestStore (write path): delegate ----
  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState] = underlying.lookup(actor, conversationId)
  def submit(command: Command): CommandOutcome = underlying.submit(command)
  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt] = underlying.receipt(actor, commandId)
  def audit(forestId: ForestId): List[AuditEntry] = underlying.audit(forestId)
  def journal(forestId: ForestId): List[JournalEntry] = underlying.journal(forestId)
  def head(forestId: ForestId): Long = underlying.head(forestId)
  def history(actor: ActorId, conversationId: ConversationId, limit: Int): Option[List[HistoryEvent]] = underlying.history(actor, conversationId, limit)
  def close(): Unit = underlying.close()

  // ---- ForestReadStore (read path): delegate ----
  def window(actor: ActorId, forestId: ForestId, request: WindowRequest): WindowPage = underlying.window(actor, forestId, request)
  def resolve(actor: ActorId, forestId: ForestId, nodeId: NodeId): ResolveResult = underlying.resolve(actor, forestId, nodeId)
  def readHistory(actor: ActorId, forestId: ForestId, nodeId: NodeId, cursor: Option[HistoryCursor], limit: Int): HistoryPage = underlying.readHistory(actor, forestId, nodeId, cursor, limit)
  def journalCoverage(forestId: ForestId): Long = underlying.journalCoverage(forestId)
  def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry] = underlying.journalSince(forestId, afterSeq, limit)
  def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean = underlying.awaitJournalChange(forestId, atLeastSeq, timeoutMillis)
  def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean = underlying.covers(forestId, afterHead, throughHead)
  def addNode(node: TreeNode, events: List[HistoryEvent] = Nil): Unit = underlying.addNode(node, events)
  def removeNode(nodeId: NodeId): Int = underlying.removeNode(nodeId)
  def updateSeverity(nodeId: NodeId, severity: Long): Unit = underlying.updateSeverity(nodeId, severity)

  // ---- routing (concrete in the trait => override): delegate to the underlying forest ----
  // ORDERED SYNCHRONIZED TRACE of the REAL routing calls (delegation PRESERVED) — the legacy
  // test pins the advancing bracket as a CONTIGUOUS subsequence ("sample(head=1)" ->
  // "range(0,1]" -> "sample(head=1)") INDEPENDENT of legal idle samples.
  private val routeTrace = scala.collection.mutable.ArrayBuffer.empty[String]
  def trace: List[String] = routeTrace.synchronized(routeTrace.toList)

  override def routingSample(forestId: ForestId): (Long, Long, Option[RoutingStamp]) =
    val result = underlying.routingSample(forestId)
    routeTrace.synchronized(routeTrace += s"sample(head=${result._1},claimWrites=${result._2})")
    result

  override def journalRange(forestId: ForestId, afterHead: Long, throughHead: Long): Option[List[JournalEntry]] =
    val result = underlying.journalRange(forestId, afterHead, throughHead)
    routeTrace.synchronized(routeTrace += s"range($afterHead,$throughHead,present=${result.isDefined})")
    result
  override def routingUpdate(forestId: ForestId, previousHead: Long, suffixHeads: Int): Option[RoutingUpdate] = underlying.routingUpdate(forestId, previousHead, suffixHeads)
  override def windowWithCoverage(actor: ActorId, forestId: ForestId, request: WindowRequest, afterHead: Long): WindowPage = underlying.windowWithCoverage(actor, forestId, request, afterHead)
