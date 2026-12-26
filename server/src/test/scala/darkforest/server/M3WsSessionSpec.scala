package darkforest.server

import darkforest.core.{ActorId, CreationAudit, ForestId, StoreGrant, SyntheticSeed}
import darkforest.screen.{ObservedClaim, RefusalCode}
import darkforest.wire.{M2ResetReason, M2ServerFrame, M3ClientFrame, M3Codec, M3Phase, M3RejectionCode, M3ServerFrame, Outcome, ServerFrame}
import munit.FunSuite
import M3TestSupport.*

import java.time.Instant
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*

/**
 * M3 WebSocket integration behavior against the REAL Ember app (server/m3-session.md §6,
 * browser/m3-contract.md §1/§3/§8 FROZEN): `m2:m3:`-only negotiation, the welcome →
 * m2.supported → single m3.choices order, store-backed plant/status mapping with the closed
 * refusal vocabulary, replay/reuse/cross-family command-key discipline, author-only pending
 * visibility, manual settle with early/late observers, whitelist-only reasons, durable
 * reconnect status, the LAZY expiry gate (M1 command/receipt + M3 inert after expiry, no
 * store spend), revocation purge (no queued M3 leak) and strict malformed-frame refusals.
 *
 * Synthetic fixtures ([[M3TestForest]] — a THIN wrapper whose behavior is the REAL
 * [[darkforest.memory.MemoryStore]] over [[SyntheticSeed]]); every wait is bounded (latches
 * + the ACTUAL issued expiry instant — no arbitrary sleep constants); no production paths,
 * no real services, no retries/skips. D owns the outbox/worker tests (no duplication here);
 * F/B own the store conformance suites (this spec exercises the SERVER integration only).
 *
 * M3-H-R1 corrections: the straddling-revocation test holds a REAL in-flight creation reply
 * (signal + latch) across a live revoke and demands ZERO scoped data on the wire plus a
 * closed rejection; the rate test demands the SPECIFIC rate cut (positive control first,
 * no "any error passes"); the expiry test waits on the ACTUAL issued expiry instant;
 * missing session / false authorization fail explicitly, with positive controls kept.
 */
class M3WsSessionSpec extends FunSuite:

  private val forestId = ForestId("main")
  private val canvasPattern =
    """canvas:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}""".r

  // ------------------------------------------------------------------ helpers

  /** Connect, negotiate `m2:m3:` and return the client AFTER the full handshake
   *  (welcome → m2.supported → m3.choices, in that exact order). */
  private def connectM3(server: StartedM3Server, actor: String): M3WsClient =
    val client = M3WsClient.connected(server, actor)
    client.helloM3()
    client.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
      .getOrElse(fail(s"expected welcome for $actor"))
    client.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
      .getOrElse(fail(s"expected m2.supported for $actor"))
    client.awaitM3({ case _: M3ServerFrame.Choices => true; case _ => false })
      .getOrElse(fail(s"expected m3.choices for $actor"))
    client

  private def isRefuse(code: RefusalCode)(frame: ServerFrame): Boolean = frame match
    case ServerFrame.Refuse(c) => c == code
    case _                     => false

  private def uuidOf(canvasId: String): String = canvasId.drop("canvas:".length)

  private def plantFrame(commandId: String, workspace: String = "oak", profile: String = "gardener")
      : M3ClientFrame =
    M3ClientFrame.Plant(commandId, workspace, profile)

  private def claimFrame(commandId: String, conversationId: String, observedRev: Long)
      : darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.Command(commandId, None,
      darkforest.wire.WireIntent.ClaimConversation(ObservedClaim(conversationId, observedRev)))

  private def lookupFrame(commandId: String): darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.LookupReceipt(commandId)

  // ------------------------------------------------------------------ 1. negotiation

  test("m2:m3: negotiation: welcome, m2.supported, exactly ONE sorted m3.choices (ana, rae)") {
    withM3Server() { server =>
      // Explicit handshake CAPTURING the choices frame (connectM3 consumes it): the frame
      // arrives EXACTLY ONCE, so it must be captured here, not re-awaited.
      def handshake(actor: String): (M3WsClient, List[darkforest.wire.M3Choice]) =
        val client = M3WsClient.connected(server, actor)
        client.helloM3()
        client.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          .getOrElse(fail(s"expected welcome for $actor"))
        client.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
          .getOrElse(fail(s"expected m2.supported for $actor"))
        val choices = client.awaitM3({ case _: M3ServerFrame.Choices => true })
          .collect { case M3ServerFrame.Choices(cs) => cs }
          .getOrElse(fail(s"expected m3.choices for $actor"))
        (client, choices)

      val (ana, anaChoices) = handshake("ana")
      try
        // ana: authorized pairs sorted (workspace, profile) ascending — gardener BEFORE scout.
        assertEquals(anaChoices.map(c => (c.workspace, c.profile)),
          List(("oak", "gardener"), ("oak", "scout")))
        // EXACTLY ONE per connection: nothing further within the short bound.
        assert(ana.awaitQuiet(FiniteDuration(600, MILLISECONDS)),
          "exactly one m3.choices per connection")
      finally ana.close()

      val (rae, raeChoices) = handshake("rae")
      try
        // rae: NO Plant grant => the authorized choice set is EMPTY ([]), never absent.
        assert(raeChoices.isEmpty, s"rae must have no authorized choices, got $raeChoices")
        assert(rae.awaitQuiet(FiniteDuration(600, MILLISECONDS)))
      finally rae.close()
    }
  }

  test("raw m2: and M1 clients never receive m3 frames; their m3.* is a protocol violation") {
    withM3Server() { server =>
      // RAW m2: client (no m3: segment): welcome + m2.supported, NEVER any m3.* frame.
      val rawM2 = M3WsClient.connected(server, "ana")
      try
        rawM2.helloM2("m2:test-client")
        rawM2.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          .getOrElse(fail("expected welcome"))
        rawM2.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
          .getOrElse(fail("expected m2.supported"))
        assert(rawM2.awaitQuiet(FiniteDuration(600, MILLISECONDS)),
          "a raw m2: client must NEVER receive an m3.* frame")
        assertEquals(rawM2.received.synchronized(rawM2.received.toList).count(M3Codec.routesToM3), 0,
          "no m3 frame may ever be routed to a raw m2: client")
        // Its own m3.* frame is a protocol violation: refuse + close, no store effect.
        val plantsBefore = server.forest.plantCalls.get()
        rawM2.sendRaw(M3Codec.encodeClient(plantFrame("cmd-raw-m2")))
        rawM2.awaitM1(isRefuse(RefusalCode.BadRequest))
          .getOrElse(fail("expected a BadRequest refusal for an unnegotiated m3 frame"))
        assert(rawM2.awaitClosed(FiniteDuration(2, SECONDS)), "expected the socket to close")
        assertEquals(rawM2.closeStatusCode, 1002)
        assertEquals(server.forest.plantCalls.get(), plantsBefore,
          "an unnegotiated m3 frame must NEVER reach the store")
      finally rawM2.close()

      // M1 client: welcome only; its m3.* frame is equally a protocol violation.
      val m1 = M3WsClient.connected(server, "ben")
      try
        m1.helloM1("test-client")
        m1.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          .getOrElse(fail("expected welcome"))
        assert(m1.awaitQuiet(FiniteDuration(600, MILLISECONDS)),
          "an M1 client must NEVER receive an m3.* frame")
        m1.sendRaw(M3Codec.encodeClient(M3ClientFrame.Status("cmd-m1-status")))
        m1.awaitM1(isRefuse(RefusalCode.BadRequest))
          .getOrElse(fail("expected a BadRequest refusal for an M1-client m3 frame"))
        assert(m1.awaitClosed(FiniteDuration(2, SECONDS)))
        assertEquals(m1.closeStatusCode, 1002)
      finally m1.close()
    }
  }

  test("m2:m3: on a stack WITHOUT a CreationStore: no choices; m3 frames refused (no bypass)") {
    // M2TestForest is a ForestReadStore but NOT a CreationStore: the negotiation opens M2 but
    // NEVER m3.choices, and an m3.* frame from such a client is a protocol violation.
    M2TestSupport.withM2Server() { server =>
      val client = M2TestSupport.M2WsClient.connected(server, "ana")
      try
        client.sendM1(M2TestSupport.helloM2("m2:m3:no-store-client"))
        client.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          .getOrElse(fail("expected welcome"))
        client.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
          .getOrElse(fail("expected m2.supported"))
        assert(client.awaitQuiet(FiniteDuration(600, MILLISECONDS)),
          "a stack without a CreationStore must NEVER send m3.choices")
        assertEquals(client.rawReceived.synchronized(client.rawReceived.toList).count(M3Codec.routesToM3), 0)
        client.sendRaw(M3Codec.encodeClient(plantFrame("cmd-no-store")))
        client.awaitM1(isRefuse(RefusalCode.BadRequest))
          .getOrElse(fail("expected a BadRequest refusal"))
        assert(client.awaitClosed(FiniteDuration(2, SECONDS)))
      finally client.close()
    }
  }

  // ------------------------------------------------------------------ 2. plant mapping

  test("plant reserves pending with the canonical id; pending is author-only and unclaimable") {
    withM3Server() { server =>
      val ana = connectM3(server, "ana")
      var canvasId = ""
      try
        ana.sendM3(plantFrame("cmd-plant-1"))
        ana.awaitM3({
          case M3ServerFrame.Result(cid, phase, canvas, ws, profile, reason, replayed) =>
            cid == "cmd-plant-1" && phase == M3Phase.Pending && canvasPattern.matches(canvas) &&
              ws == "oak" && profile == "gardener" && reason.isEmpty && !replayed
          case _ => false
        }).getOrElse(fail("expected the pending m3.result for cmd-plant-1")) match
          case M3ServerFrame.Result(_, _, canvas, _, _, _, _) => canvasId = canvas
          case _ => fail("expected a Result frame for cmd-plant-1")

        // PENDING IS UNCLAIMABLE: the M1 claim family sees no conversation at all.
        ana.sendM1(claimFrame("cmd-claim-pending", canvasId, 0L))
        ana.awaitM1({
          case ServerFrame.Result(_, _, Outcome.Unavailable, _) => true
          case _                                                => false
        }).getOrElse(fail("a pending creation must be unclaimable (Unavailable)"))

        // Author status: still pending.
        ana.sendM3(M3ClientFrame.Status("cmd-plant-1"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-plant-1", M3Phase.Pending, c, _, _, _, _) if c == canvasId => true
          case _ => false
        }).getOrElse(fail("the author must see its own pending command"))

        // HIDDEN: a foreign actor (ben) and a reader (rae) NEVER see another's command.
        val ben = connectM3(server, "ben")
        try
          ben.sendM3(M3ClientFrame.Status("cmd-plant-1"))
          ben.awaitM3({
            case M3ServerFrame.Rejected("cmd-plant-1", M3RejectionCode.Unavailable) => true
            case _ => false
          }).getOrElse(fail("a foreign status lookup must be rejected unavailable (no leak)"))
        finally ben.close()

        val rae = connectM3(server, "rae")
        try
          rae.sendM3(M3ClientFrame.Status("cmd-plant-1"))
          rae.awaitM3({
            case M3ServerFrame.Rejected("cmd-plant-1", M3RejectionCode.Unavailable) => true
            case _ => false
          }).getOrElse(fail("a reader status lookup must be rejected unavailable (no leak)"))
        finally rae.close()
      finally ana.close()
    }
  }

  test("replay, reuse and cross-family command-id collisions; choices-binding refusals") {
    withM3Server() { server =>
      val ana = connectM3(server, "ana")
      try
        // (a) Identical input replays the recorded outcome.
        ana.sendM3(plantFrame("cmd-reuse-1"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-reuse-1", M3Phase.Pending, _, _, _, _, false) => true
          case _ => false
        }).getOrElse(fail("expected the first plant to reserve pending"))
        ana.sendM3(plantFrame("cmd-reuse-1"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-reuse-1", M3Phase.Pending, _, _, _, _, true) => true
          case _ => false
        }).getOrElse(fail("identical input under the same id must replay (replayed=true)"))

        // (b) Different input under the same id is commandIdReuse.
        ana.sendM3(plantFrame("cmd-reuse-1", "oak", "scout"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-reuse-1", M3RejectionCode.CommandIdReuse) => true
          case _ => false
        }).getOrElse(fail("different input under the same id must be commandIdReuse"))

        // (c) Choices-binding refusals: ungranted workspace / ungranted profile.
        ana.sendM3(plantFrame("cmd-ws-maple", "maple", "gardener"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-ws-maple", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("an ungranted workspace must be refused unavailable"))
        ana.sendM3(plantFrame("cmd-profile-x", "oak", "reader"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-profile-x", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("an ungranted profile must be refused unavailable"))

        // (d) The refusal itself is reserved: identical input replays the refusal (still
        //     unavailable — indistinguishable to the client, by design).
        ana.sendM3(plantFrame("cmd-ws-maple", "maple", "gardener"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-ws-maple", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("a reserved refusal must replay as unavailable"))

        // (d2) A DIFFERENT input under the same REFUSED id is commandIdReuse (M3-H-R4):
        //      the refusal binds the EXACT input forever — same discipline as a planted
        //      command — and the refusal key is checked BEFORE any authorization (ana IS
        //      authorized for oak/gardener; the refusal key still wins).
        ana.sendM3(plantFrame("cmd-ws-maple", "oak", "gardener"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-ws-maple", M3RejectionCode.CommandIdReuse) => true
          case _ => false
        }).getOrElse(fail("different input under a refused id must be commandIdReuse"))

        // (e) CROSS-FAMILY: a claim receipt under the same (forest, actor, commandId) key
        //     binds the id to the claim family forever.
        ana.sendM1(claimFrame("cmd-claim-x", SyntheticSeed.targetConv.value, 7L))
        ana.awaitM1({
          case ServerFrame.Result(_, _, Outcome.Claimed, _) => true
          case _                                            => false
        }).getOrElse(fail("expected the claim to succeed (seeded target at rev 7)"))
        ana.sendM3(plantFrame("cmd-claim-x"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-claim-x", M3RejectionCode.CommandIdReuse) => true
          case _ => false
        }).getOrElse(fail("a claim-reserved command id must be commandIdReuse for m3.plant"))
      finally ana.close()
    }
  }

  // ------------------------------------------------------------------ 3. manual settle + observers

  test("manual settle: early observer sees the confirmed root; late observer sees it in the window") {
    withM3Server() { server =>
      val ana = connectM3(server, "ana")
      var canvasId = ""
      try
        ana.sendM3(plantFrame("cmd-settle-1"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-settle-1", M3Phase.Pending, canvas, _, _, _, false)
              if canvasPattern.matches(canvas) =>
            canvasId = canvas; true
          case _ => false
        }).getOrElse(fail("expected pending for cmd-settle-1"))

        // EARLY OBSERVER: connected and watching BEFORE the settle.
        val early = M3WsClient.connected(server, "ben")
        try
          early.helloM3()
          early.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
            .getOrElse(fail("expected welcome"))
          early.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
            .getOrElse(fail("expected m2.supported"))
          early.awaitM3({ case _: M3ServerFrame.Choices => true })
            .getOrElse(fail("expected m3.choices"))
          // Baseline WITHOUT the pending creation (pending is NOT public): watch a window wide
          // enough to include every root, then settle and require the conservative refresh.
          early.sendM2(watchFrameAfter(50))
          ackUntilReady(early).getOrElse(fail("expected the early observer's baseline"))
          val baselineTexts = early.received.synchronized(early.received.toList)
          assert(!baselineTexts.exists(_.contains(canvasId)),
            "a PENDING creation must never be public before confirmation")

          // Manual settle through the fixture (the worker driver is D's scope — not here).
          val jobs = server.forest.takeWork(forestId, 128, System.currentTimeMillis())
          val job = jobs.find(j => j.uuid == uuidOf(canvasId))
            .getOrElse(fail("the queued job must be dispatched"))
          assertEquals(server.forest.settle(forestId, job.uuid, job.attempt,
            darkforest.core.SettleOutcome.Confirmed, System.currentTimeMillis()),
            darkforest.core.SettleReply.Settled(darkforest.core.CreationPhase.Confirmed))

          // The confirmed root arrives as a CONSERVATIVE refresh (a create/node-upsert op is
          // never skip-safe — no false claim-only proof): the early observer sees the patch.
          early.awaitM2({
            case M2ServerFrame.Patch(_, _, _, _, _, _, ops) =>
              ops.exists { case darkforest.wire.M2PatchOp.Upsert(node) => node.id == canvasId; case _ => false }
            case _ => false
          }, FiniteDuration(10, SECONDS))
            .getOrElse(fail("the early observer must receive the confirmed root patch"))
        finally early.close()

        // The author's status now answers CONFIRMED.
        ana.sendM3(M3ClientFrame.Status("cmd-settle-1"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-settle-1", M3Phase.Confirmed, c, _, _, _, false) if c == canvasId => true
          case _ => false
        }).getOrElse(fail("expected the confirmed result for the author"))

        // LATE OBSERVER: connects AFTER confirmation — the root is in the window baseline.
        val late = M3WsClient.connected(server, "ben")
        try
          late.helloM3()
          late.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
            .getOrElse(fail("expected welcome"))
          late.sendM2(watchFrameAfter(50))
          ackUntilReady(late).getOrElse(fail("expected the late observer's baseline"))
          val lateTexts = late.received.synchronized(late.received.toList)
          assert(lateTexts.exists(_.contains(canvasId)),
            "a CONFIRMED creation must be visible in the authorized window")
        finally late.close()
      finally ana.close()
    }
  }

  test("terminal reasons: only the closed whitelist passes; everything else degrades to null") {
    withM3Server() { server =>
      val ana = connectM3(server, "ana")
      val ids = scala.collection.mutable.Map.empty[String, String] // commandId -> canvasId
      try
        List("cmd-fail-ok" -> "unreachable", "cmd-fail-junk" -> "payload text must never leak",
          "cmd-unc-ok" -> "lookupUnresolved").foreach { case (cid, _) =>
          ana.sendM3(plantFrame(cid))
          ana.awaitM3({
            case M3ServerFrame.Result(c, M3Phase.Pending, canvas, _, _, _, false) if c == cid =>
              ids(cid) = canvas; true
            case _ => false
          }).getOrElse(fail(s"expected pending for $cid"))
        }

        val jobs = server.forest.takeWork(forestId, 128, System.currentTimeMillis())
        def settleFor(cid: String, outcome: darkforest.core.SettleOutcome): Unit =
          val canvasId = ids(cid)
          val job = jobs.find(j => j.uuid == uuidOf(canvasId))
            .getOrElse(fail(s"no dispatched job for $cid"))
          server.forest.settle(forestId, job.uuid, job.attempt, outcome, System.currentTimeMillis())

        settleFor("cmd-fail-ok", darkforest.core.SettleOutcome.Failed("unreachable"))
        settleFor("cmd-fail-junk", darkforest.core.SettleOutcome.Failed("payload text must never leak"))
        settleFor("cmd-unc-ok", darkforest.core.SettleOutcome.Uncertain("lookupUnresolved"))

        ana.sendM3(M3ClientFrame.Status("cmd-fail-ok"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-fail-ok", M3Phase.Failed, _, _, _, Some("unreachable"), _) => true
          case _ => false
        }).getOrElse(fail("a whitelisted reason must pass through"))

        ana.sendM3(M3ClientFrame.Status("cmd-fail-junk"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-fail-junk", M3Phase.Failed, _, _, _, None, _) => true
          case _ => false
        }).getOrElse(fail("a NON-whitelisted reason must degrade to null (never raw data)"))

        ana.sendM3(M3ClientFrame.Status("cmd-unc-ok"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-unc-ok", M3Phase.Uncertain, _, _, _, Some("lookupUnresolved"), _) => true
          case _ => false
        }).getOrElse(fail("an uncertain result must carry its whitelisted reason"))
      finally ana.close()
    }
  }

  test("status durability across reconnect; an unknown command id is invisible") {
    withM3Server() { server =>
      val ana = connectM3(server, "ana")
      try
        ana.sendM3(plantFrame("cmd-durable-1"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-durable-1", M3Phase.Pending, _, _, _, _, false) => true
          case _ => false
        }).getOrElse(fail("expected pending"))
      finally ana.close() // disconnect WITHOUT settling: the receipt is durable

      // RECONNECT: a fresh socket looks the outstanding command up — never a blind replant.
      val reconnected = connectM3(server, "ana")
      try
        reconnected.sendM3(M3ClientFrame.Status("cmd-durable-1"))
        reconnected.awaitM3({
          case M3ServerFrame.Result("cmd-durable-1", M3Phase.Pending, canvas, _, _, _, false) =>
            canvasPattern.matches(canvas); true
          case _ => false
        }).getOrElse(fail("the reconnect lookup must answer from the durable receipt"))
        reconnected.sendM3(M3ClientFrame.Status("cmd-never-reserved"))
        reconnected.awaitM3({
          case M3ServerFrame.Rejected("cmd-never-reserved", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("an unknown command id must be rejected unavailable"))
      finally reconnected.close()
    }
  }

  // ------------------------------------------------------------------ 4. expiry lazy gate

  test("expiry: M1 command, receipt lookup and M3 plant are INERT after expiry (no DB spend)") {
    // The M2 poller would close an expired progressive socket on its own idle tick; a slow
    // poll/revalidation interval isolates the LAZY WsSession gate (the unit under test).
    val config = M2TestSupport.m2TestConfig(windowPollMs = 5000, revalidateMs = 60000)
    withM3Server(config) { server =>
      def expiredClient(): (M3WsClient, IssuedSession) =
        val session = server.issueSession("ana", FiniteDuration(400, MILLISECONDS))
        val client = M3WsClient.connect(server, Some(session.rawToken))
        client.helloM3()
        client.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          .getOrElse(fail("expected welcome before expiry"))
        client.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
          .getOrElse(fail("expected m2.supported before expiry"))
        client.awaitM3({ case _: M3ServerFrame.Choices => true })
          .getOrElse(fail("expected m3.choices before expiry"))
        (client, session)

      // WAIT ON THE ACTUAL ISSUED EXPIRY INSTANT — the very value the lazy gate compares
      // against (`sessionExpiry` is resolved from the session store at upgrade) — bounded,
      // NOT an arbitrary sleep constant (M3-H-R1).
      def awaitExpiry(expiresAt: Instant): Unit =
        val deadline = System.nanoTime() + FiniteDuration(5, SECONDS).toNanos
        while Instant.now().isBefore(expiresAt) && System.nanoTime() < deadline do
          Thread.sleep(2)
        assert(!Instant.now().isBefore(expiresAt),
          "the issued expiry instant must be reached within the bound")

      val submitsBefore = server.forest.submitCalls.get()
      val plantsBefore = server.forest.plantCalls.get()

      // (a) M1 command after expiry: closed (Normal), store NEVER reached.
      val (a, aSession) = expiredClient()
      try
        awaitExpiry(aSession.expiresAt)
        a.sendM1(claimFrame("cmd-expired-claim", SyntheticSeed.targetConv.value, 7L))
        assert(a.awaitClosed(FiniteDuration(2, SECONDS)),
          "an expired session must close on the command path")
        assertEquals(a.closeStatusCode, 1000)
      finally a.close()
      assertEquals(server.forest.submitCalls.get(), submitsBefore,
        "an expired session must NEVER spend the author's database on a command")

      // (b) Receipt lookup after expiry: closed (Normal).
      val (b, bSession) = expiredClient()
      try
        awaitExpiry(bSession.expiresAt)
        b.sendM1(lookupFrame("cmd-expired-receipt"))
        assert(b.awaitClosed(FiniteDuration(2, SECONDS)))
        assertEquals(b.closeStatusCode, 1000)
      finally b.close()

      // (c) M3 plant after expiry: closed (Normal), store NEVER reached.
      val (c, cSession) = expiredClient()
      try
        awaitExpiry(cSession.expiresAt)
        c.sendM3(plantFrame("cmd-expired-plant"))
        assert(c.awaitClosed(FiniteDuration(2, SECONDS)),
          "an expired session must close on the m3.plant path")
        assertEquals(c.closeStatusCode, 1000)
      finally c.close()
      assertEquals(server.forest.plantCalls.get(), plantsBefore,
        "an expired session must NEVER spend the author's database on a plant")
    }
  }

  // ------------------------------------------------------------------ 5. revocation + purge

  test("revocation straddling an in-flight plant reply: ZERO stale scoped data, closed rejections") {
    withM3Server() { server =>
      val ana = connectM3(server, "ana")
      // Open an M2 window FIRST: the purge needs a live slot to announce accessRevoked
      // (M2 behavior unchanged by this slot). The baseline carries NO pending creation data.
      ana.sendM2(watchFrameAfter(6))
      ackUntilReady(ana).getOrElse(fail("expected the M2 baseline"))
      // Hold the plant REPLY inside the store wrapper: the reservation COMMITS in the real
      // store, the reply has NOT reached the session yet (signal + latch, no sleeps).
      val (held, release) = server.forest.holdPlantReply()
      try
        ana.sendM3(plantFrame("cmd-straddle-1"))
        assert(held.await(5, TimeUnit.SECONDS), "the plant reply must be held in flight")
        val scopedUuid = server.forest.lastPlantUuid.get()
        assert(scopedUuid.nonEmpty, "the held plant must have minted a reservation uuid")

        // Live revocation WHILE the reply is in flight: BOTH store grant axes (Read+Plant)
        // AND the harness READS axis (the M2 revalidation then announces accessRevoked).
        server.forest.revoke(ActorId("ana"), SyntheticSeed.oak)

        // Release: the in-flight, disclosure-bearing reply now lands on a REVOKED scope.
        release.countDown()

        // The M2 surface announces the purge (M2 behavior UNCHANGED by this slot).
        ana.awaitM2({
          case M2ServerFrame.Reset(_, _, M2ResetReason.AccessRevoked) => true
          case _                                                      => false
        }, FiniteDuration(5, SECONDS))
          .getOrElse(fail("expected accessRevoked reset after revocation"))

        // The stale result MUST NOT arrive: access was lost => closed unavailable rejection
        // (the post-store access re-read fires; the flag suppresses every scoped emission).
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-straddle-1", M3RejectionCode.Unavailable) => true
          case _ => false
        }, FiniteDuration(5, SECONDS))
          .getOrElse(fail("the revoked in-flight plant must be rejected unavailable"))

        // ZERO stale scoped data: the reserved canvas uuid NEVER reaches the client —
        // not the held result, not any queued frame, not any later frame.
        val received = ana.received.synchronized(ana.received.toList)
        assert(!received.exists(_.contains(scopedUuid)),
          "no scoped creation data may reach the client after revocation")
        assert(!received.exists(t => canvasPattern.findFirstIn(t).isDefined),
          "no canvas id may reach the client after revocation")

        // FRESH unauthorized request: denied with the CLOSED rejection (never re-opened).
        ana.sendM3(plantFrame("cmd-straddle-2"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-straddle-2", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("a fresh post-revoke plant must be rejected unavailable"))
        val finalReceived = ana.received.synchronized(ana.received.toList)
        assert(!finalReceived.exists(_.contains(scopedUuid)),
          "no scoped creation data may EVER reach the revoked connection")
      finally
        release.countDown() // never leak the latch (bounded hold unblocks regardless)
        server.forest.clearPlantHold()
        ana.close()
    }
  }

  // ------------------------------------------------------------------ R6 post-probe close

  test("R6 straddle Plant-only loss: an in-flight plant across the revocation converges to ONE Normal close with ZERO stale scoped data and ZERO new store effect") {
    // Slow cadence bounds the convergence. EITHER mechanism may fire first — the prompt
    // scope hook's idle detection (recheckAccess) or the in-flight probe failure's mark —
    // because the watcher's sampling phase relative to the revocation is uncontrollable.
    // BOTH converge to the SAME guarantee (asserted below, deterministically): ONE Normal
    // close, the stale result NEVER delivered, no canvas id ever, zero new store effect.
    // The post-probe MECHANISM itself (mark -> close on the next UNCHANGED verified check +
    // entry-guarded no-new-plant) is pinned deterministically by the injected-failing-probe
    // test below (unchanged grants => no idle-path race at all).
    val config = M2TestSupport.m2TestConfig(windowPollMs = 3000, revalidateMs = 3000)
    withM3Server(config) { server =>
      val ana = connectM3(server, "ana")
      val (held, release) = server.forest.holdPlantReply()
      try
        ana.sendM3(plantFrame("cmd-r6-straddle"))
        assert(held.await(5, TimeUnit.SECONDS), "the plant reply must be held in flight")
        val plantsBefore = server.forest.plantCalls.get()
        val statusBefore = server.forest.statusCalls.get()
        // Plant-grant-ONLY loss (Read stays) WHILE the plant reply is in flight.
        server.forest.revokePlantOnly(ActorId("ana"), SyntheticSeed.oak)
        release.countDown()
        // ONCE-only explicit Normal termination within the bound (idle path: immediate;
        // probe path: the next verified check, <= windowPollMs).
        assert(ana.awaitClosed(FiniteDuration(10, SECONDS)),
          "the straddled plant-only revocation must terminate the connection (Normal)")
        assertEquals(ana.closeStatusCode, 1000)
        // ZERO stale scoped data EVER: no canvas id, and the held plant's command id never
        // appears in any m3.result frame (both mechanisms suppress the stale result).
        val received = ana.received.synchronized(ana.received.toList)
        assert(!received.exists(t => canvasPattern.findFirstIn(t).isDefined),
          "no canvas id may reach the connection after a straddled plant-only revocation")
        assert(!received.exists(t => t.contains("m3.result") && t.contains("cmd-r6-straddle")),
          "the stale in-flight plant result must NEVER be delivered")
        // ZERO new store effect: neither mechanism plants or statuses on the revoked scope.
        assertEquals(server.forest.plantCalls.get(), plantsBefore,
          "no plant may reach the store after the straddled revocation")
        assertEquals(server.forest.statusCalls.get(), statusBefore,
          "no status may reach the store after the straddled revocation")
      finally
        release.countDown() // never leak the latch (bounded hold unblocks regardless)
        server.forest.clearPlantHold()
        ana.close()
    }
  }

  test("R6 injected FAILING probe with UNCHANGED grants: fail-closed mark + once-only Normal close on the next UNCHANGED verified check; no new plant") {
    withM3Server() { server => // default cadence: windowPollMs=50, revalidateMs=150
      val ana = connectM3(server, "ana")
      val (held, release) = server.forest.holdPlantReply()
      try
        ana.sendM3(plantFrame("cmd-r6-probefail"))
        assert(held.await(5, TimeUnit.SECONDS), "the plant reply must be held in flight")
        val plantsBefore = server.forest.plantCalls.get()
        // Inject a FAILING access probe; the grants stay UNCHANGED the whole time.
        server.forest.failPlantChoices.set(true)
        release.countDown()
        // The post-store probe FAILS => fail-closed => closed rejection + R6 post-probe mark.
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-r6-probefail", M3RejectionCode.Unavailable) => true
          case _ => false
        }, FiniteDuration(5, SECONDS))
          .getOrElse(fail("a failing probe must fail closed (unavailable)"))
        assert(!ana.closed,
          "the post-probe socket must stay OPEN until the next verified scope check")
        // NO NEW PLANT on the marked socket: the entry guard refuses WITHOUT the store.
        ana.sendM3(plantFrame("cmd-r6-probefail-2"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-r6-probefail-2", M3RejectionCode.Unavailable) => true
          case _ => false
        }, FiniteDuration(2, SECONDS))
          .getOrElse(fail("the marked socket must refuse a new plant"))
        assertEquals(server.forest.plantCalls.get(), plantsBefore,
          "no new plant may reach the store on the marked socket")
        // ONCE-ONLY Normal termination on the next VERIFIED check — grants UNCHANGED (no
        // revocation ever happened: the close must NOT wait for a grant change).
        assert(ana.awaitClosed(FiniteDuration(10, SECONDS)),
          "the post-probe mark must terminate on the next UNCHANGED verified scope check")
        assertEquals(ana.closeStatusCode, 1000)
      finally
        server.forest.failPlantChoices.set(false)
        release.countDown() // never leak the latch (bounded hold unblocks regardless)
        server.forest.clearPlantHold()
        ana.close()
    }
  }

  test("Plant-only grant loss: prompt scoped purge + NORMAL close with ZERO M2 slots; regrant restores fresh auth; a reader's [] never close-loops") {
    withM3Server() { server =>
      // ZERO M2 slots: the purge/terminate path is slot-INDEPENDENT — the negotiated M3
      // scope hook fires from the verified M2 scope check regardless of M2 slots, and the
      // reserved-tag drop is top-level in accessRevokedPurge.
      val ana = connectM3(server, "ana")
      val framesBefore = ana.received.synchronized(ana.received.length)
      val plantsBefore = server.forest.plantCalls.get()
      val statusBefore = server.forest.statusCalls.get()
      try
        // Plant-grant-ONLY loss (Read stays): M2's lostRead/lostWorkspace purge stays silent
        // (unrelated M2 untouched); only the negotiated M3 scope hook can detect it.
        server.forest.revokePlantOnly(ActorId("ana"), SyntheticSeed.oak)

        // OBSERVABLE CLOSE (Normal 1000) — M3-H-R3: silent suppression alone would leave
        // the idle browser displaying STALE choices/outcomes/UUIDs, so the connection is
        // ACTIVELY terminated: the browser folds immediately, reconnects, re-authorizes and
        // re-derives its choice set ([] while the grant is lost).
        assert(ana.awaitClosed(FiniteDuration(5, SECONDS)),
          "a plant-only revocation must TERMINATE the negotiated M3 connection")
        assertEquals(ana.closeStatusCode, 1000)

        // NO STALE FRAMES WHILE IDLE: no m3.* frame at all after the revocation — in
        // particular no scoped creation data (canvas id) ever reaches the connection.
        val afterRevoke = ana.received.synchronized(ana.received.toList.drop(framesBefore))
        assert(!afterRevoke.exists(M3Codec.routesToM3),
          "no m3.* frame may be emitted after a plant-only revocation (idle purge)")
        assert(!afterRevoke.exists(t => canvasPattern.findFirstIn(t).isDefined),
          "no canvas id may reach a revoked idle connection")

        // NO NEW STORE EFFECT from the revocation/close path (no plant, no status spend).
        assertEquals(server.forest.plantCalls.get(), plantsBefore,
          "the revocation/close path must NEVER spend the author's database on a plant")
        assertEquals(server.forest.statusCalls.get(), statusBefore,
          "the revocation/close path must NEVER spend the author's database on a status")
      finally ana.close()

      // REGRAIN the Plant grant on BOTH axes: a FRESH authentication re-derives the choice
      // set — a plant succeeds again (positive control). The revoked socket stayed closed
      // and spent nothing between the revocation and the close.
      server.forest.store.grantMembership(forestId, ActorId("ana"), SyntheticSeed.oak,
        StoreGrant.Plant)
      server.forest.reads.grantWorkspace(ActorId("ana"), SyntheticSeed.oak,
        Set(StoreGrant.Plant))

      val fresh = connectM3(server, "ana")
      try
        fresh.sendM3(plantFrame("cmd-plantloss-fresh"))
        fresh.awaitM3({
          case M3ServerFrame.Result("cmd-plantloss-fresh", M3Phase.Pending, _, _, _, _, false) => true
          case _ => false
        }).getOrElse(fail("fresh authentication after a regrant must be able to plant"))
      finally fresh.close()

      // ARBITRARY READER: a fresh read-only connection gets [] and is NEVER closed —
      // an empty choice set is NOT a revocation (no close loop).
      val rae = connectM3(server, "rae")
      try
        assert(!rae.closed, "a reader's [] choice set must never trigger a close")
        assert(rae.awaitQuiet(FiniteDuration(600, MILLISECONDS)),
          "an idle reader connection must NOT be closed (empty choices are not a revocation)")
      finally rae.close()
    }
  }

  test("the reserved M3 queue tag purges ONLY queued M3 frames (buffer-level mechanism)") {
    // Pins the mechanism BOTH purge call sites use: termination (WsSession.terminate) and
    // revocation (M2Session.accessRevokedPurge => dropQueued(M3Session.QueuedTag)).
    val buffer = runIO(OutboundBuffer.create(8))
    val untagged1 = OutboundItem(None, Some(org.http4s.websocket.WebSocketFrame.Text("m1-1")), 4)
    val m3Item = OutboundItem(Some(M3Session.QueuedTag),
      Some(org.http4s.websocket.WebSocketFrame.Text("{}")), 2)
    val untagged2 = OutboundItem(None, Some(org.http4s.websocket.WebSocketFrame.Text("m1-2")), 4)
    assertEquals(runIO(buffer.offer(untagged1)), true)
    assertEquals(runIO(buffer.offer(m3Item)), true)
    assertEquals(runIO(buffer.offer(untagged2)), true)
    assertEquals(runIO(buffer.drop(_.subId == M3Session.QueuedTag.subId)), 1,
      "exactly the M3-tagged item must be dropped")
    // The untagged M1 items survive IN ORDER (M1/M2 delivery ordering untouched).
    assertEquals(runIO(buffer.take), Some(org.http4s.websocket.WebSocketFrame.Text("m1-1")))
    assertEquals(runIO(buffer.take), Some(org.http4s.websocket.WebSocketFrame.Text("m1-2")))
  }

  // ------------------------------------------------------------------ 6. strict malformed frames

  test("malformed / spoofed m3 frames are strict refusals: close, never a store effect") {
    withM3Server() { server =>
      def violatedOnce(label: String)(raw: String): Unit =
        val client = M3WsClient.connected(server, "ana")
        try
          client.helloM3()
          client.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
            .getOrElse(fail(s"$label: expected welcome"))
          client.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
            .getOrElse(fail(s"$label: expected m2.supported"))
          client.awaitM3({ case _: M3ServerFrame.Choices => true })
            .getOrElse(fail(s"$label: expected m3.choices"))
          val plantsBefore = server.forest.plantCalls.get()
          client.sendRaw(raw)
          client.awaitM1(isRefuse(RefusalCode.BadRequest))
            .getOrElse(fail(s"$label: expected a BadRequest refusal"))
          assert(client.awaitClosed(FiniteDuration(2, SECONDS)), s"$label: expected close")
          assertEquals(server.forest.plantCalls.get(), plantsBefore,
            s"$label: a malformed frame must NEVER reach the store")
        finally client.close()

      // Client-supplied `actor` (server-supplied fact — never trusted from a frame).
      violatedOnce("actor key")(
        """{"v":1,"type":"m3.plant","commandId":"cmd-bad-actor","actor":"ana","workspace":"oak","profile":"gardener"}""")
      // Client-supplied `uuid` (the server mints the reservation UUID).
      violatedOnce("uuid key")(
        """{"v":1,"type":"m3.plant","commandId":"cmd-bad-uuid","uuid":"6f9c1b2e-3a4d-4e5f-8a7b-9c0d1e2f3a4b","workspace":"oak","profile":"gardener"}""")
      // Duplicate keys (escaped alias included — StrictJson preflight).
      violatedOnce("duplicate keys")(
        """{"v":1,"type":"m3.plant","commandId":"cmd-dup","workspace":"oak","profile":"gardener","profile":"scout"}""")
      // Non-integer version literal.
      violatedOnce("float version")(
        """{"v":1.0,"type":"m3.plant","commandId":"cmd-vfloat","workspace":"oak","profile":"gardener"}""")
      // Oversized command id (bound 128).
      violatedOnce("oversized commandId")(
        s"""{"v":1,"type":"m3.plant","commandId":"${"x" * 129}","workspace":"oak","profile":"gardener"}""")

      // An m3 frame BEFORE hello is a protocol violation too.
      val preHello = M3WsClient.connected(server, "ben")
      try
        preHello.sendRaw(M3Codec.encodeClient(plantFrame("cmd-pre-hello")))
        preHello.awaitM1(isRefuse(RefusalCode.BadRequest))
          .getOrElse(fail("expected a BadRequest refusal before hello"))
        assert(preHello.awaitClosed(FiniteDuration(2, SECONDS)))
        assertEquals(preHello.closeStatusCode, 1002)
      finally preHello.close()
    }
  }

  // ------------------------------------------------------------------ 7. shared rate bucket

  test("m3 frames share the per-connection rate bucket (no bypass)") {
    withM3Server() { server =>
      val ana = connectM3(server, "ana")
      try
        // KNOWN-GOOD CONTROL FIRST (M3-H-R1): one valid m3 frame is FULLY served (a pending
        // result) — the negotiation, the bucket and the store path are all healthy before the
        // burst, so the burst outcome can only be the rate cut itself.
        ana.sendM3(plantFrame("cmd-rate-control"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-rate-control", M3Phase.Pending, _, _, _, _, false) => true
          case _ => false
        }).getOrElse(fail("the known-good control frame must be served before the burst"))

        // The bucket is 60 burst / 20 sustained per second: 120 rapid frames MUST exhaust it.
        // The outcome must be the SPECIFIC rate cut — a rateLimited refusal and/or a
        // PolicyViolation close — NEVER "any error passes".
        var index = 0
        var sendStopped = false
        while !sendStopped && index < 120 do
          try
            ana.sendM3(M3ClientFrame.Status(s"cmd-rate-$index"))
            index += 1
          catch
            case _: IllegalStateException =>
              // The socket went away mid-burst (server-side rate cut closing it): stop
              // sending. This catch NEVER passes anything — the FINAL assertion below
              // judges the SPECIFIC outcome (rateLimited refusal and/or PolicyViolation
              // close); a spurious send failure fails that assertion.
              sendStopped = true
        val refused = ana.awaitM1(isRefuse(RefusalCode.RateLimited), FiniteDuration(5, SECONDS))
        val closed = ana.awaitClosed(FiniteDuration(3, SECONDS))
        assert(refused.isDefined || (closed && ana.closeStatusCode == CloseCodes.PolicyViolation),
          s"burst must hit the SPECIFIC rate cut: refused=$refused closed=$closed " +
            s"code=${ana.closeStatusCode}")
      finally ana.close()
    }
  }

  test("missing session: the unauthenticated upgrade is refused — no store effect, ever") {
    withM3Server() { server =>
      // NO cookie: the upgrade completes but the server refuses Unauthenticated and closes
      // (browser/contract.md §6) — there is NO session, NO actor and NO store path.
      val client = M3WsClient.connect(server, None)
      try
        client.helloM3()
        client.awaitM1({
          case ServerFrame.Refuse(RefusalCode.Unauthenticated) => true
          case _                                               => false
        }).getOrElse(fail("an unauthenticated upgrade must be refused Unauthenticated"))
        assert(client.awaitClosed(FiniteDuration(2, SECONDS)),
          "the unauthenticated connection must close")
        assertEquals(server.forest.plantCalls.get(), 0,
          "an unauthenticated client must NEVER reach the store")
        assertEquals(server.forest.submitCalls.get(), 0,
          "an unauthenticated client must NEVER reach the store")
      finally client.close()
    }
  }

  test("false authorization: plants outside the authorized choices are closed rejections") {
    withM3Server() { server =>
      val ana = connectM3(server, "ana")
      val rae = connectM3(server, "rae") // reader only: NO plant choices at all
      try
        // POSITIVE CONTROL: ana's authorized plant succeeds — the stack is healthy, so the
        // denials below are AUTHORIZATION outcomes, not a broken connection.
        ana.sendM3(plantFrame("cmd-authz-control"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-authz-control", M3Phase.Pending, _, _, _, _, false) => true
          case _ => false
        }).getOrElse(fail("the authorized control plant must succeed"))

        // rae (no Read+Plant): plant is a CLOSED rejection — no phase/uuid/reason.
        rae.sendM3(plantFrame("cmd-authz-rae"))
        rae.awaitM3({
          case M3ServerFrame.Rejected("cmd-authz-rae", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("a reader's plant must be rejected unavailable"))

        // ana OUTSIDE her authorized choices (maple is ungranted for her): closed rejection.
        ana.sendM3(plantFrame("cmd-authz-maple", "maple", "gardener"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-authz-maple", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("an ungranted workspace plant must be rejected unavailable"))
      finally { ana.close(); rae.close() }
    }
  }

  // ------------------------------------------------------------------ R4 refusal receipts

  test("R4: refusal receipts are durable + author-bound; reader denial leaves ZERO footprint; no revocation loophole") {
    withM3Server() { server =>
      val ana = connectM3(server, "ana")
      val rae = connectM3(server, "rae") // reader: Read only, NO plant choices
      try
        // POSITIVE CONTROL: ana's authorized plant succeeds — the denials below are
        // authorization outcomes, not a broken stack.
        ana.sendM3(plantFrame("cmd-refusal-control"))
        ana.awaitM3({
          case M3ServerFrame.Result("cmd-refusal-control", M3Phase.Pending, _, _, _, _, false) => true
          case _ => false
        }).getOrElse(fail("the authorized control plant must succeed"))

        // (1) rae's unauthorized plant: CLOSED rejection — and the refusal is RESERVED
        //     durably (private audit row, EMPTY conversation sentinel: no uuid minted).
        val headBefore = server.forest.head(forestId)
        rae.sendM3(plantFrame("cmd-refusal-rae-1"))
        rae.awaitM3({
          case M3ServerFrame.Rejected("cmd-refusal-rae-1", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("a reader's plant must be rejected unavailable"))

        val raeAudit = server.forest.audit(forestId)
          .filter(_.commandId.value == "cmd-refusal-rae-1")
        assertEquals(raeAudit.size, 1, "exactly ONE refusal audit row per refused command")
        assertEquals(raeAudit.head.outcomeKind, CreationAudit.Refused)
        assertEquals(raeAudit.head.actor, ActorId("rae"))
        assertEquals(raeAudit.head.conversationId.value, "",
          "a refusal has NO canonical conversation (empty sentinel — no uuid allocated)")
        // ZERO creation footprint: no Planted audit for the refused id; head untouched (a
        // refusal is never public — no journal, no head move); no canvas id on the wire.
        assertEquals(
          server.forest.audit(forestId).count(a =>
            a.outcomeKind == CreationAudit.Planted && a.commandId.value == "cmd-refusal-rae-1"),
          0, "a refused command must NEVER reserve a creation row")
        assertEquals(server.forest.head(forestId), headBefore,
          "a refusal must not move the forest head (no journal, no public state)")
        val raeFrames = rae.received.synchronized(rae.received.toList)
        assert(!raeFrames.exists(t => canvasPattern.findFirstIn(t).isDefined),
          "no canvas id may ever reach a refused reader")
        assert(!rae.closed, "a refused reader stays HEALTHY (denial is per-command, not lockout)")

        // (2) Author-bound status: rae looking up ANA's command id is refused — the lookup
        //     is author-scoped, so a foreign command id is indistinguishable from unknown.
        rae.sendM3(M3ClientFrame.Status("cmd-refusal-control"))
        rae.awaitM3({
          case M3ServerFrame.Rejected("cmd-refusal-control", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("a foreign command id must be refused unavailable (author-scoped)"))

        // (3) DURABLE refusal + NO revocation loophole: ana's maple refusal stays bound to
        //     its exact input FOREVER — granting ana a maple membership afterwards must NOT
        //     silently turn the refused command into a plant (replay stays unavailable).
        ana.sendM3(plantFrame("cmd-refusal-maple", "maple", "gardener"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-refusal-maple", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("an ungranted workspace plant must be rejected unavailable"))
        server.forest.store.grantMembership(forestId, ActorId("ana"), SyntheticSeed.maple,
          StoreGrant.Plant)
        ana.sendM3(plantFrame("cmd-refusal-maple", "maple", "gardener"))
        ana.awaitM3({
          case M3ServerFrame.Rejected("cmd-refusal-maple", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("a refusal must replay as unavailable even after a later grant"))

        // (4) GRANT RESTORES FRESH COMMANDS (the refusal binds the COMMAND, not the actor):
        //     rae gains Read+Plant (both axes) + the profile grant; her refused id STILL
        //     refuses (durable, no loophole), but a FRESH command plants — and the grant
        //     arrival on a reader's [] choices must not close-loop her idle connection
        //     (R3 hook: announced [] = no loss = no purge, no terminate).
        server.forest.store.grantMembership(forestId, ActorId("rae"), SyntheticSeed.oak,
          StoreGrant.Plant)
        server.forest.reads.grantWorkspace(ActorId("rae"), SyntheticSeed.oak,
          Set(StoreGrant.Plant))
        rae.sendM3(plantFrame("cmd-refusal-rae-1")) // SAME refused input, now fully granted
        rae.awaitM3({
          case M3ServerFrame.Rejected("cmd-refusal-rae-1", M3RejectionCode.Unavailable) => true
          case _ => false
        }).getOrElse(fail("a refused command must NEVER become a plant after a later grant"))
        rae.sendM3(plantFrame("cmd-refusal-rae-fresh")) // FRESH command: authorized now
        rae.awaitM3({
          case M3ServerFrame.Result("cmd-refusal-rae-fresh", M3Phase.Pending, _, _, _, _, false) => true
          case _ => false
        }).getOrElse(fail("a freshly granted reader must be able to plant a NEW command"))
        assert(!rae.closed, "grant arrival on a reader's [] choices must never close the connection")
      finally { ana.close(); rae.close() }
    }
  }

  // ------------------------------------------------------------------ extra helper

  private def watchFrameAfter(after: Int) =
    M2TestSupport.watchFrame(subId = "w", generation = "1", after = after)