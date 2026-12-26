package darkforest.server

import cats.syntax.all.*
import darkforest.core.{ConversationId, ConversationStatus, ForestId, NodeId, NodeKind, TreeNode, WorkspaceId}
import darkforest.screen.m2.ZoomStage
import darkforest.screen.m4.M4Filters
import darkforest.wire.{Counter, M2ClientFrame, M2PatchOp, M2ServerFrame}
import munit.FunSuite
import M2TestSupport.*
import M4WsTestSupport.*
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

/**
 * M4-J1 integration coverage of the additive M4 read extensions over the REAL progressive
 * session (wire/m4-contract.md §8, server/m4-reads.md): the negotiated `m2:m3:m4:` hello
 * gates the view / rich / info path; the bounded public run info rides the labels band and
 * never the geometry or aggregate records; the store-side server-wide filter membership
 * (context ancestors included) is honored only for a negotiated client; an advanced
 * generation replaces the view EXACTLY; byte-accurate ACKs drain info-bearing records; a
 * clock-driven rolling-filter expiry patches at an UNCHANGED head; and the explicit frozen
 * sweep clock pins the rolling membership deterministically. Real Ember app on a loopback
 * port over the REAL MemoryStore (synthetic M4 injections); every wait is bounded; no test
 * may hang; synthetic fixtures only; no test name uses a gate word.
 */
class M4ReadsSessionSpec extends FunSuite:

  private val Forest = ForestId("main")

  // ------------------------------------------------------------------ harness helpers

  private def config(
      projectionTickMs: Long = 2000,
      nowSeconds: Option[Double] = None,
  ): ServerConfig =
    M2TestSupport.m2TestConfig(projectionTickMs = projectionTickMs).copy(
      m4ManageEnabled = true,
      m4ExplainEnabled = true,
      m4NowSeconds = nowSeconds,
    )

  private def connect(server: StartedM4Server, actor: String, clientId: String): M4WsClient =
    val client = M4WsClient.connected(server, actor)
    client.sendM1(darkforest.wire.ClientFrame.Hello(clientId))
    assert(awaitRaw(client, isSupported, M2TestSupport.Timeout),
      s"expected m2.supported for $clientId")
    client

  private def isSupported(text: String): Boolean =
    M2TestSupport.decodeServerM2(text).exists { case _: M2ServerFrame.Supported => true; case _ => false }

  /** Bounded NON-CONSUMING poll over the client's raw received log. */
  private def awaitRaw(client: M4WsClient, pred: String => Boolean, bound: FiniteDuration): Boolean =
    val deadline = System.nanoTime() + bound.toNanos
    var found = false
    while !found && System.nanoTime() < deadline do
      found = client.received.synchronized { client.received.exists(pred) }
      if !found then Thread.sleep(5L)
    found

  private def framesSince(client: M4WsClient, from: Int): List[M2ServerFrame] =
    client.received.synchronized {
      client.received.toList.drop(from).flatMap(text => M2TestSupport.decodeServerM2(text).toList)
    }

  private def readyFor(client: M4WsClient, subId: String, generation: String): Option[M2ServerFrame.Ready] =
    val gen = Counter.of(generation).get
    client.received.synchronized {
      client.received.toList.drop(0).flatMap(M2TestSupport.decodeServerM2).collectFirst {
        case r: M2ServerFrame.Ready if r.subId == subId && r.generation == gen => r
      }
    }

  private def awaitReady(client: M4WsClient, subId: String, generation: String): M2ServerFrame.Ready =
    val deadline = System.nanoTime() + M2TestSupport.Timeout.toNanos
    var ready: Option[M2ServerFrame.Ready] = None
    while ready.isEmpty && System.nanoTime() < deadline do
      ready = readyFor(client, subId, generation)
      if ready.isEmpty then Thread.sleep(5L)
    ready.getOrElse(fail(s"expected Ready for $subId/$generation"))

  private def watch(
      subId: String,
      generation: String,
      view: Option[M4Filters.State] = None,
      stage: ZoomStage = ZoomStage.Full,
      after: Int = 10,
  ): M2ClientFrame.Watch =
    M2ClientFrame.Watch(subId, Counter.of(generation).get, None, 0, after, 8,
      "workspace-v1", stage, Nil, view)

  private def bandsOf(frames: List[M2ServerFrame]): List[(darkforest.screen.m2.BandKind, List[darkforest.wire.M2NodeRecord])] =
    frames.collect {
      case o: M2ServerFrame.Opened => (o.band, o.nodes)
      case c: M2ServerFrame.Chunk  => (c.band, c.nodes)
    }

  private def rowsOf(frames: List[M2ServerFrame]): List[darkforest.wire.M2NodeRecord] =
    bandsOf(frames).flatMap(_._2)

  /** Byte-accurate drain of the window slot until its Ready (info-bearing records included). */
  private def drainUntilReady(client: M4WsClient, subId: String, generation: String, from: Int): Boolean =
    val gen = Counter.of(generation).get
    val deadline = System.nanoTime() + M2TestSupport.Timeout.toNanos
    var consumed = from
    var readySeen = false
    while !readySeen && System.nanoTime() < deadline do
      val texts = client.received.synchronized { client.received.toList }
      var i = consumed
      while i < texts.length && !readySeen do
        val text = texts(i)
        val bytes = text.getBytes(StandardCharsets.UTF_8).length
        M2TestSupport.decodeServerM2(text).foreach {
          case f: M2ServerFrame.Opened if f.subId == subId && f.generation == gen =>
            client.sendM2(M2ClientFrame.Applied(f.subId, f.generation, f.watermark, bytes))
          case f: M2ServerFrame.Chunk if f.subId == subId && f.generation == gen =>
            client.sendM2(M2ClientFrame.Applied(f.subId, f.generation, f.watermark, bytes))
          case f: M2ServerFrame.Patch if f.subId == subId && f.generation == gen =>
            client.sendM2(M2ClientFrame.Applied(f.subId, f.generation, f.through, bytes))
          case r: M2ServerFrame.Ready if r.subId == subId && r.generation == gen =>
            readySeen = true
          case _ => ()
        }
        i += 1
      consumed = i
      if !readySeen then Thread.sleep(5L)
    readySeen

  private def freshRoot(id: String, birthMillis: Long): TreeNode =
    TreeNode(NodeId(id), Forest, WorkspaceId("oak"), ConversationId("conv-oak-other"),
      NodeKind.Root, None, ConversationStatus.Growing, archived = false, hidden = false,
      birth = birthMillis, severity = 0L)

  // ------------------------------------------------------------------ negotiated gating

  test("a negotiated view watch enriches the labels band and keeps the geometry band bare"):
    withM4Server() { server =>
      val client = connect(server, "ana", "m2:m3:m4:reads-enrich")
      try
        val from = client.received.synchronized { client.received.length }
        // A DEFAULT view state is still a PRESENT view: the enrichment trigger is presence.
        client.sendM2(watch("w", "1", view = Some(M4Filters.State())))
        awaitReady(client, "w", "1")
        val bands = bandsOf(framesSince(client, from))
        val geometry = bands.flatMap { case (band, rows) => if band == darkforest.screen.m2.BandKind.Geometry then rows else Nil }
        val labels = bands.flatMap { case (band, rows) => if band == darkforest.screen.m2.BandKind.Labels then rows else Nil }
        val overscan = bands.flatMap { case (band, rows) => if band == darkforest.screen.m2.BandKind.Overscan then rows else Nil }
        assert(geometry.nonEmpty, "the fixture must produce a geometry part")
        assert(labels.nonEmpty, "the fixture must produce a labels part")
        assert(geometry.forall(_.info.isEmpty),
          "the geometry band must NEVER carry run info (labels overlay the same slots)")
        assert(labels.forall(_.info.isDefined),
          "the labels band must carry the bounded public run info on every row")
        assert(labels.exists(_.info.exists(_.workspace.nonEmpty)),
          "the enriched info must carry the row's actual public workspace")
        // Overscan rows (when the fixture produces them) ride the SAME enriched records.
        assert(overscan.forall(_.info.isDefined))
      finally client.close()
    }

  test("an aggregate-stage view watch NEVER carries run info"):
    withM4Server() { server =>
      val client = connect(server, "ana", "m2:m3:m4:reads-agg")
      try
        val from = client.received.synchronized { client.received.length }
        client.sendM2(watch("w", "1", view = Some(M4Filters.State()), stage = ZoomStage.Aggregate))
        awaitReady(client, "w", "1")
        val rows = rowsOf(framesSince(client, from))
        assert(rows.nonEmpty, "the aggregate window must produce rows")
        assert(rows.forall(_.info.isEmpty),
          "aggregate bands carry no info and no labels")
      finally client.close()
    }

  test("a non-negotiated client watch with a view keeps the frozen shape (the hello gate)"):
    withM4Server() { server =>
      val client = connect(server, "ana", "m2:reads-plain")
      try
        val from = client.received.synchronized { client.received.length }
        // A view that would filter everything away IF honored — the gate must keep it
        // absent: the frozen default window ships, byte-identical, with no info.
        val filtering = M4Filters.State(search = "n-oak-b")
        client.sendM2(watch("w", "1", view = Some(filtering)))
        awaitReady(client, "w", "1")
        val rows = rowsOf(framesSince(client, from))
        assert(rows.exists(_.id == "n-oak-a"),
          "the unfiltered frozen window must still ship (the view key is ignored)")
        assert(rows.forall(_.info.isEmpty),
          "a non-negotiated client must NEVER receive run info")
      finally client.close()
    }

  // ------------------------------------------------------------------ server-side filtering

  test("a negotiated search view filters the authorized window with context ancestors"):
    withM4Server() { server =>
      val client = connect(server, "ana", "m2:m3:m4:reads-search")
      try
        val from = client.received.synchronized { client.received.length }
        client.sendM2(watch("w", "1", view = Some(M4Filters.State(search = "n-oak-b"))))
        awaitReady(client, "w", "1")
        val ids = rowsOf(framesSince(client, from)).map(_.id).toSet
        // The needle matches the root and its run child; the hits keep their visible
        // ancestors (a hit is never an orphan) — nothing else survives.
        assertEquals(ids, Set("n-oak-b", "n-oak-b-1"))
      finally client.close()
    }

  test("an advanced generation replaces the view EXACTLY (no bleed of the old view)"):
    withM4Server() { server =>
      val client = connect(server, "ana", "m2:m3:m4:reads-replace")
      try
        val from1 = client.received.synchronized { client.received.length }
        client.sendM2(watch("w", "1", view = Some(M4Filters.State(search = "n-oak-b"))))
        awaitReady(client, "w", "1")
        val ids1 = rowsOf(framesSince(client, from1)).map(_.id).toSet
        assertEquals(ids1, Set("n-oak-b", "n-oak-b-1"))
        // Generation 2 carries a DIFFERENT view: the replacement ships the new membership
        // and NOTHING of the superseded view's rows.
        val from2 = client.received.synchronized { client.received.length }
        client.sendM2(watch("w", "2", view = Some(M4Filters.State(search = "n-oak-a"))))
        awaitReady(client, "w", "2")
        val ids2 = rowsOf(framesSince(client, from2)).map(_.id).toSet
        assertEquals(ids2, Set("n-oak-a", "n-oak-a-1", "n-oak-a-2", "n-oak-a-1-1"))
      finally client.close()
    }

  // ------------------------------------------------------------------ size / ACK

  test("info-bearing records drain with byte-accurate strict-FIFO ACKs"):
    withM4Server() { server =>
      val client = connect(server, "ana", "m2:m3:m4:reads-ack")
      try
        val from = client.received.synchronized { client.received.length }
        client.sendM2(watch("w", "1", view = Some(M4Filters.State())))
        assert(drainUntilReady(client, "w", "1", from),
          "the enriched window must converge to Ready under byte-accurate ACKs")
      finally client.close()
    }

  // ------------------------------------------------------------------ clock-driven paths

  test("a rolling time-filter expiry patches at an unchanged head on a clock tick"):
    withM4Server(config = config(projectionTickMs = 200)) { server =>
      // A fresh root (birth 2s ago) INSIDE a Last(10) window: it expires ~8s from now.
      val birthMillis = System.currentTimeMillis() - 2000L
      server.forest.addNode(freshRoot("n-m4-expiring", birthMillis))
      val client = connect(server, "ana", "m2:m3:m4:reads-expiry")
      try
        val from = client.received.synchronized { client.received.length }
        client.sendM2(watch("w", "1",
          view = Some(M4Filters.State(time = M4Filters.TimeRange.Last(10L)))))
        val ready = awaitReady(client, "w", "1")
        val baseline = rowsOf(framesSince(client, from)).map(_.id)
        assert(baseline.contains("n-m4-expiring"),
          "the fresh root must be inside the rolling window at baseline")
        // NO write happens from here: head/coverage stay put. The forced projection tick
        // re-reads with the SAME view; the rolling window expiry removes the row at the
        // UNCHANGED head — delivered as a Remove patch, never a reset. The row expires ~8s
        // after its birth, so WAIT (bounded) for a clock tick to carry the patch — the
        // immediate check below must never race the expiry.
        val expiringPatch = (text: String) => M2TestSupport.decodeServerM2(text).exists {
          case p: M2ServerFrame.Patch =>
            p.operations.exists { case M2PatchOp.Remove(id) => id == "n-m4-expiring"; case _ => false }
          case _ => false
        }
        assert(awaitRaw(client, expiringPatch, 15.seconds),
          "the rolling-filter expiry must ship a Remove patch on a clock tick")
        val patchText = client.received.synchronized {
          client.received.toList.drop(from).find(expiringPatch)
        }
        // Head honesty: the patch's `through` is the UNCHANGED baseline watermark.
        val patch = M2TestSupport.decodeServerM2(patchText.get).collect { case p: M2ServerFrame.Patch => p }.get
        assertEquals(patch.through.raw, ready.watermark.raw,
          "the expiry patch must ride the unchanged head (no journal write happened)")
        assert(!client.received.synchronized {
          client.received.toList.drop(from).exists(text =>
            M2TestSupport.decodeServerM2(text).exists { case _: M2ServerFrame.Reset => true; case _ => false })
        }, "a clock-driven expiry must NEVER reset the slot")
      finally client.close()
    }

  test("the explicit frozen sweep clock pins the rolling membership deterministically"):
    val frozen = 1735000000.0
    withM4Server(config = config(nowSeconds = Some(frozen))) { server =>
      // Births relative to the FROZEN clock only: 30s old (inside Last(60)) and 120s old
      // (outside). Real wall time is irrelevant — the injected clock is the ONE sweep clock.
      server.forest.addNode(freshRoot("n-m4-fresh", ((frozen - 30.0) * 1000.0).toLong))
      server.forest.addNode(freshRoot("n-m4-stale", ((frozen - 120.0) * 1000.0).toLong))
      val client = connect(server, "ana", "m2:m3:m4:reads-frozen")
      try
        val from = client.received.synchronized { client.received.length }
        client.sendM2(watch("w", "1",
          view = Some(M4Filters.State(time = M4Filters.TimeRange.Last(60L)))))
        awaitReady(client, "w", "1")
        val ids = rowsOf(framesSince(client, from)).map(_.id).toSet
        assertEquals(ids, Set("n-m4-fresh"),
          "the frozen clock must pin membership exactly (seeded births are far outside)")
      finally client.close()
    }

  // ------------------------------------------------------------------ rich history

  test("the rich history slot serves pages for negotiated and plain clients alike"):
    withM4Server() { server =>
      // Negotiated client: rich=true routes through readRichHistory (the store serves the
      // bounded rich projection; a non-ingest node falls back to the unchanged plain page).
      val negotiated = connect(server, "ana", "m2:m3:m4:reads-rich")
      try
        val from = negotiated.received.synchronized { negotiated.received.length }
        negotiated.sendM2(M2ClientFrame.History("h", Counter.of("1").get, "n-oak-a", None, 50, rich = true))
        assert(awaitRaw(negotiated, isHistoryPage("h"), M2TestSupport.Timeout),
          "a negotiated rich history query must receive a page")
        // Plain (rich=false) on the SAME negotiated connection: the frozen plain page.
        val plainFrom = negotiated.received.synchronized { negotiated.received.length }
        negotiated.sendM2(M2ClientFrame.History("h2", Counter.of("1").get, "n-oak-a", None, 50, rich = false))
        assert(awaitRaw(negotiated, isHistoryPage("h2"), M2TestSupport.Timeout),
          "a plain history query must receive a page")
        assert(framesSince(negotiated, from).exists {
          case M2ServerFrame.HistoryPage("h", _, _, _, rows, _) => rows.nonEmpty
          case _                                                => false
        }, "the target conversation's seeded history must page")
        // Non-negotiated client: the additive `rich` key is IGNORED (the gate) — the page
        // still arrives through the frozen plain path.
        val plainClient = connect(server, "ana", "m2:reads-rich-plain")
        try
          val gateFrom = plainClient.received.synchronized { plainClient.received.length }
          plainClient.sendM2(M2ClientFrame.History("h3", Counter.of("1").get, "n-oak-a", None, 50, rich = true))
          assert(awaitRaw(plainClient, isHistoryPage("h3"), M2TestSupport.Timeout),
            "a non-negotiated rich-keyed query must still receive the frozen plain page")
          assert(!framesSince(plainClient, gateFrom).exists {
            case M2ServerFrame.Reset("h3", _, _) => true
            case _                               => false
          }, "the gated rich key must never disturb the frozen history slot")
        finally plainClient.close()
      finally negotiated.close()
    }

  private def isHistoryPage(subId: String)(text: String): Boolean =
    M2TestSupport.decodeServerM2(text).exists {
      case M2ServerFrame.HistoryPage(id, _, _, _, _, _) => id == subId
      case _                                            => false
    }
