package darkforest.server

import darkforest.core.*
import darkforest.memory.MemoryStore
import darkforest.wire.M3Phase
import darkforest.screen.RefusalCode
import darkforest.wire.{M2ServerFrame, M3ClientFrame, M3Codec, M3RejectionCode, M3ServerFrame, ServerFrame}
import munit.FunSuite
import M3TestSupport.*
import M9TestSupport.*

import scala.concurrent.duration.*

/**
 * M9 integration-lane suite 1 — the REAL opt-in Plant path (M9 assignment: "real opt-in
 * Plant path", "invalid workspace/profile", command-key discipline, pending privacy).
 *
 * Two layers, both against REAL production code, both synthetic-only:
 *  - STORE level: the real [[darkforest.memory.MemoryStore]] reference interpreter (the
 *    `server` module carries the `memory % "test->compile"` wiring) — authorization refusals,
 *    registered-vs-granted independence, refusal-receipt binding, UUID shape discipline,
 *    cross-family command-key uniqueness and pending privacy;
 *  - WS level: the REAL Ember app via the frozen [[M3TestSupport]] harness (NOT edited) —
 *    negotiation is genuinely opt-in (only an `m2:m3:` hello earns the M3 family), the
 *    handshake order and the single sorted choices frame, and the plant/replay/reuse wire
 *    mapping with the closed refusal vocabulary.
 *
 * Count-only evidence; bounded waits; no reserved gate marker in any test title.
 */
class M9OptInPlantSpec extends FunSuite:

  // ------------------------------------------------------------------ store-level: authorization

  test("store: an unauthorized plant reserves a PRIVATE refusal — no uuid, no job, no disclosure") {
    val store = newStore()
    try
      // maple has NO membership anywhere: the refusal is reserved, never a creation.
      val outcome = plant(store, Maple, "m9-optin-maple-1")
      assertEquals(outcome.view, None, "an unauthorized plant must not disclose a view")
      assertEquals(outcome.replayed, false)
      // Private refusal receipt + audit ONLY: refused 0->0, NO planted row, no conversation.
      assertEquals(auditCount(store, CreationAudit.Refused), 1)
      assertEquals(auditCount(store, CreationAudit.Planted), 0)
      assertEquals(store.head(Forest), 0L,
        "a refusal must NOT advance the public head (pending/refusal is not public)")
      assertEquals(journalCount(store, "create"), 0)
      // The refusal binds the command key: a REPLAY after access is restored never silently
      // plants. ben temporarily loses his oak Read+Plant membership (the additive test
      // seam), is refused, then gets the membership back — the refused command STILL
      // replays as unavailable (the private refusal receipt wins over the restored grant).
      assert(store.revokeGrant(Ben, Oak, StoreGrant.Read))
      assert(store.revokeGrant(Ben, Oak, StoreGrant.Plant))
      val revoked = plant(store, Ben, "m9-optin-ben-revoked")
      assertEquals(revoked.view, None, "a membership-less plant is refused")
      assertEquals(revoked.replayed, false)
      assert(store.grantMembership(Forest, Ben, Oak, StoreGrant.Read))
      assert(store.grantMembership(Forest, Ben, Oak, StoreGrant.Plant))
      val afterGrant = plant(store, Ben, "m9-optin-ben-revoked")
      assertEquals(afterGrant.view, None, "a refused command must NEVER become a plant after a grant")
      assertEquals(afterGrant.replayed, true, "the refusal receipt replays as unavailable")
      assertEquals(auditCount(store, CreationAudit.Refused), 2,
        "the replay is a refusal replay, not a plant")
      // A FRESH command id plants now (the refusal is per-command, not a lockout).
      val fresh = plant(store, Ben, "m9-optin-ben-fresh")
      assert(fresh.view.isDefined, "a fresh authorized command plants")
      assertEquals(fresh.replayed, false)
      assertEquals(auditCount(store, CreationAudit.Planted), 1)
    finally store.close()
  }

  test("store: registered facts and per-actor grants are INDEPENDENT — invalid profile refused") {
    // Injected config: ben is restricted to SCOUT in oak even though gardener is registered.
    val config = CreationConfig(
      registeredWorkspaces = Set(Oak),
      registeredProfiles = CreationConfig.RegisteredProfiles,
      profileGrants = Map(
        Ana -> Map(Oak -> Set("scout", "gardener")),
        Ben -> Map(Oak -> Set("scout")), // restricted: gardener registered but NOT granted to ben
      ),
    )
    val store = new MemoryStore(plantConfig = config)
    try
      // ben + gardener: registered profile, NOT granted to ben => refused (private receipt).
      val refused = plant(store, Ben, "m9-optin-ben-gardener", profile = "gardener")
      assertEquals(refused.view, None)
      assertEquals(auditCount(store, CreationAudit.Refused), 1)
      // ben + scout: granted => plants (the first creation claims U1).
      val ok = plant(store, Ben, "m9-optin-ben-scout", profile = "scout", uuid = U1)
      assert(ok.view.isDefined)
      // ana + gardener: unaffected by ben's restriction (a DISTINCT uuid — one stable
      // uuid per logical creation, never reused).
      val anaOk = plant(store, Ana, "m9-optin-ana-gardener", uuid = U2)
      assert(anaOk.view.isDefined)
      // UNREGISTERED profile: refused even for a fully granted actor.
      val badProfile = plant(store, Ana, "m9-optin-ana-badprofile", profile = UnregisteredProfile)
      assertEquals(badProfile.view, None)
      // UNREGISTERED workspace: refused for a fully granted actor.
      val badWs = plant(store, Ana, "m9-optin-ana-badws",
        workspace = WorkspaceId(UnregisteredWorkspace))
      assertEquals(badWs.view, None)
      assertEquals(auditCount(store, CreationAudit.Refused), 3)
      assertEquals(auditCount(store, CreationAudit.Planted), 2)
      // Choice sets reflect CURRENT memberships + config, never stored state.
      assertEquals(
        store.plantChoices(Ben, Forest).map { case (ws, p) => (ws.value, p) },
        List((Oak.value, "scout")),
        "ben's authorized choices must exclude the ungranted gardener")
      assertEquals(
        store.plantChoices(Maple, Forest),
        Nil,
        "an actor without membership has NO choices")
    finally store.close()
  }

  test("store: command ids are globally unique per actor across BOTH families (reuse both directions)") {
    val store = newStore()
    try
      // 1. plant first, claim second under the SAME command id => CommandIdReuse.
      val first = plant(store, Ana, "m9-optin-shared-key")
      assert(first.view.isDefined)
      intercept[CommandIdReuse] {
        claim(store, Ana, "m9-optin-shared-key", ConvU1, rev = 0L)
      }
      // 2. claim first, plant second under the SAME command id => CommandIdReuse.
      claim(store, Ben, "m9-optin-shared-key-2", SyntheticSeed.targetConv, rev = SyntheticSeed.targetRev)
      intercept[CommandIdReuse] {
        plant(store, Ben, "m9-optin-shared-key-2")
      }
      // 3. Different input under one id is reuse EVEN inside the creation family.
      val planted = plant(store, Ana, "m9-optin-reuse-input", uuid = U2)
      assert(planted.view.isDefined)
      intercept[CommandIdReuse] {
        plant(store, Ana, "m9-optin-reuse-input", uuid = U3, profile = "scout")
      }
      // 4. A refusal receipt shares the key space too.
      plant(store, Maple, "m9-optin-refusal-key") // refusal reserved for maple (oak/gardener)
      // SAME input under the refused id: the refusal REPLAYS as unavailable (never a
      // plant) — the receipt binds the key and the input together.
      val refusalReplay = plant(store, Maple, "m9-optin-refusal-key", uuid = U4)
      assert(refusalReplay.view.isEmpty)
      assert(refusalReplay.replayed)
      // DIFFERENT input under the same refused id is CommandIdReuse (the key is bound
      // to its input forever).
      intercept[CommandIdReuse] {
        plant(store, Maple, "m9-optin-refusal-key", uuid = U4, profile = "scout")
      }
      // The public projection never moved for any of these command-key events.
      assertEquals(journalCount(store, "create"), 0)
    finally store.close()
  }

  test("store: reservation uuid shape is strictly canonical; a reserved uuid is never re-minted") {
    val store = newStore()
    try
      intercept[CreationUuidInvalid] { plant(store, Ana, "m9-optin-uuid-1", uuid = "uuid-0001") }
      intercept[CreationUuidInvalid] {
        plant(store, Ana, "m9-optin-uuid-2", uuid = U1.toUpperCase)
      }
      intercept[CreationUuidInvalid] {
        plant(store, Ana, "m9-optin-uuid-3", uuid = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5g") // non-hex
      }
      intercept[CreationUuidInvalid] {
        plant(store, Ana, "m9-optin-uuid-4", uuid = s"canvas:$U1") // prefixed is NOT a reservation uuid
      }
      assertEquals(auditCount(store, CreationAudit.Planted), 0,
        "no refused-shape attempt reserves anything")
      // A valid reservation, then a SECOND creation under the SAME uuid (new command id):
      // never re-minted, never reused — a conflict, not a second creation.
      val ok = plant(store, Ana, "m9-optin-uuid-ok", uuid = U1)
      assert(ok.view.isDefined)
      intercept[CreationUuidConflict] {
        plant(store, Ana, "m9-optin-uuid-conflict", uuid = U1)
      }
      // reconcile is the UUID-only recovery path: it finds the ONE reservation.
      val recovered = store.reconcile(Forest, U1)
      assert(recovered.isDefined)
      assertEquals(recovered.map(_.conversationId.value), Some(s"canvas:$U1"))
      assertEquals(recovered.map(_.uuid), Some(U1))
    finally store.close()
  }

  test("store: pending is unclaimable by ANYONE (including the author) and changes NO public projection") {
    val store = newStore()
    try
      val headBefore = store.head(Forest)
      val outcome = plant(store, Ana, "m9-optin-pending-1", uuid = U1)
      val view = outcome.view.getOrElse(fail("expected a pending view"))
      assertEquals(view.phase, CreationPhase.Pending)
      assertEquals(view.conversationId.value, s"canvas:$U1")
      // The conversation row does NOT exist yet: a claim against the pending canvas id is
      // Unavailable (never a leak, never a mutation) — for the author AND for a teammate.
      val authorClaim = claim(store, Ana, "m9-optin-pending-claim-a", ConvU1, rev = 0L)
      assertEquals(authorClaim.reply, Reply.Unavailable)
      assertEquals(authorClaim.revision, -1L, "an Unavailable reply must not disclose the revision")
      val mateClaim = claim(store, Ben, "m9-optin-pending-claim-b", ConvU1, rev = 0L)
      assertEquals(mateClaim.reply, Reply.Unavailable)
      // Status is AUTHOR-ONLY + access re-checked: ben (Read in oak) sees NOTHING of ana's pending.
      assertEquals(statusOf(store, Ana, "m9-optin-pending-1").map(_.phase), Some(CreationPhase.Pending))
      assertEquals(statusOf(store, Ben, "m9-optin-pending-1"), None)
      assertEquals(statusOf(store, Maple, "m9-optin-pending-1"), None)
      // Public projection untouched: no conversation row, no journal, head unchanged.
      assertEquals(store.lookup(Ana, ConvU1), None)
      assertEquals(journalCountFor(store, ConvU1), 0)
      assertEquals(store.head(Forest), headBefore)
      // The planted audit row is 0->0 (pending is not a claim event).
      assertEquals(auditCount(store, CreationAudit.Planted, Some(ConvU1)), 1)
    finally store.close()
  }

  // ------------------------------------------------------------------ WS level: the real opt-in path

  /** Connect + full `m2:m3:` handshake through welcome + m2.supported (choices awaited by callers). */
  private def connectNegotiated(server: StartedM3Server, actor: String): M3WsClient =
    val client = M3WsClient.connected(server, actor)
    client.helloM3()
    client.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
      .getOrElse(fail(s"expected welcome for $actor"))
    client.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
      .getOrElse(fail(s"expected m2.supported for $actor"))
    client

  private def isRefuse(code: RefusalCode)(frame: ServerFrame): Boolean = frame match
    case ServerFrame.Refuse(c) => c == code
    case _                     => false

  private val canvasIdPattern =
    """canvas:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}""".r

  test("WS: the M3 family is OPT-IN — raw m2:/M1 clients never receive m3.* and their m3.* violates") {
    withM3Server() { server =>
      // RAW m2: client (no m3: segment): earns welcome + m2.supported, NEVER any m3 frame.
      val rawM2 = M3WsClient.connected(server, "ana")
      try
        rawM2.helloM2("m2:m9-raw")
        rawM2.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          .getOrElse(fail("expected welcome for the raw m2 client"))
        rawM2.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
          .getOrElse(fail("expected m2.supported for the raw m2 client"))
        assert(rawM2.awaitQuiet(FiniteDuration(600, MILLISECONDS)),
          "a raw m2: client must NEVER receive an m3.* frame (opt-in, never silent)")
        assertEquals(
          rawM2.received.synchronized(rawM2.received.toList).count(M3Codec.routesToM3), 0,
          "zero m3-routed frames may reach an unnegotiated client")
        // Its own m3.* frame is a protocol violation: closed refusal + close, ZERO store effect.
        val plantsBefore = server.forest.plantCalls.get()
        rawM2.sendRaw(M3Codec.encodeClient(
          M3ClientFrame.Plant("m9-optin-violation", "oak", "gardener")))
        rawM2.awaitM1(isRefuse(RefusalCode.BadRequest))
          .getOrElse(fail("expected a closed BadRequest refusal for an unnegotiated m3 frame"))
        assert(rawM2.awaitClosed(FiniteDuration(2, SECONDS)), "expected the socket to close")
        assertEquals(rawM2.closeStatusCode, 1002)
        assertEquals(server.forest.plantCalls.get(), plantsBefore,
          "an unnegotiated m3 frame must NEVER reach the creation store")
      finally rawM2.close()

      // M1 client (no m2: prefix at all): same guarantee.
      val m1 = M3WsClient.connected(server, "ana")
      try
        m1.helloM1("m9-optin-m1")
        m1.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
          .getOrElse(fail("expected welcome for the M1 client"))
        assert(m1.awaitQuiet(FiniteDuration(600, MILLISECONDS)),
          "an M1 client must NEVER receive an m3.* frame")
        m1.sendRaw(M3Codec.encodeClient(M3ClientFrame.Status("m9-optin-violation-2")))
        m1.awaitM1(isRefuse(RefusalCode.BadRequest))
          .getOrElse(fail("expected a closed BadRequest refusal for an unnegotiated m3 status"))
        assert(m1.awaitClosed(FiniteDuration(2, SECONDS)))
        assertEquals(m1.closeStatusCode, 1002)
      finally m1.close()
    }
  }

  test("WS: negotiated handshake order + EXACTLY ONE sorted choices frame; [] for Plant-less actors") {
    withM3Server() { server =>
      // ana: authorized pairs, server-sorted (workspace, profile) ascending.
      val ana = connectNegotiated(server, "ana")
      try
        val choices = ana.awaitM3({ case _: M3ServerFrame.Choices => true; case _ => false })
          .collect { case M3ServerFrame.Choices(cs) => cs }
          .getOrElse(fail("expected m3.choices for ana"))
        assertEquals(choices.map(c => (c.workspace, c.profile)),
          List(("oak", "gardener"), ("oak", "scout")),
          "choices must be the authorized pairs sorted ascending")
        // EXACTLY ONE per connection: nothing further within the bound.
        assert(ana.awaitQuiet(FiniteDuration(600, MILLISECONDS)),
          "exactly one m3.choices per negotiated connection")
        // No result/rejected may precede the choices frame on a fresh connection.
        val m3Frames = ana.received.synchronized(ana.received.toList).filter(M3Codec.routesToM3)
        assertEquals(m3Frames.count(t => t.contains("\"m3.result\"") || t.contains("\"m3.rejected\"")), 0,
          "no m3 result/rejected frame may arrive before the single choices frame")
      finally ana.close()

      // rae: Read-only membership, NO Plant grant => the authorized choice set is EMPTY ([]),
      // never absent (the frame still arrives: negotiation succeeded, authorization did not).
      val rae = connectNegotiated(server, "rae")
      try
        val raeChoices = rae.awaitM3({ case _: M3ServerFrame.Choices => true; case _ => false })
          .collect { case M3ServerFrame.Choices(cs) => cs }
          .getOrElse(fail("expected an (empty) m3.choices for rae"))
        assert(raeChoices.isEmpty, s"rae must have an EMPTY choice set, got $raeChoices")
        // rae's plant is a closed authorization refusal (no disclosure), not a protocol error.
        rae.sendM3(M3ClientFrame.Plant("m9-optin-rae-plant", "oak", "gardener"))
        rae.awaitM3({
          case r: M3ServerFrame.Rejected =>
            r.commandId == "m9-optin-rae-plant" && r.code == M3RejectionCode.Unavailable
          case _ => false
        }).getOrElse(fail("expected a closed unavailable rejection for rae's plant"))
        assert(rae.awaitQuiet(FiniteDuration(600, MILLISECONDS)))
      finally rae.close()
    }
  }

  test("WS: plant maps to a pending result with the canonical id; replay replays; reuse is closed") {
    withM3Server() { server =>
      val ana = connectNegotiated(server, "ana")
      try
        ana.awaitM3({ case _: M3ServerFrame.Choices => true; case _ => false })
          .getOrElse(fail("expected choices before planting"))
        // 1. Fresh plant => pending result, canonical canvas id (server-minted), exact echo.
        ana.sendM3(M3ClientFrame.Plant("m9-optin-ws-1", "oak", "gardener"))
        val result = ana.awaitM3({
          case r: M3ServerFrame.Result => r.commandId == "m9-optin-ws-1"
          case _ => false
        }).collect { case r: M3ServerFrame.Result => r }
          .getOrElse(fail("expected the m3.result for the fresh plant"))
        assertEquals(result.phase, M3Phase.Pending)
        assertEquals(result.commandId, "m9-optin-ws-1")
        assertEquals(result.workspace, "oak")
        assertEquals(result.profile, "gardener")
        assertEquals(result.replayed, false)
        val minted = server.forest.lastPlantUuid.get()
        assertEquals(result.canvasId, s"canvas:$minted",
          "the result must carry the EXACT server-minted canonical id")
        assert(canvasIdPattern.matches(result.canvasId),
          "the canvas id must be the canonical lowercase-uuid shape")
        // 2. Identical replay => the SAME uuid, replayed=true (never re-minted).
        ana.sendM3(M3ClientFrame.Plant("m9-optin-ws-1", "oak", "gardener"))
        val replay = ana.awaitM3({
          case r: M3ServerFrame.Result => r.commandId == "m9-optin-ws-1" && r.replayed
          case _ => false
        }).collect { case r: M3ServerFrame.Result => r }
          .getOrElse(fail("expected a replayed result for the identical plant"))
        assertEquals(replay.canvasId, result.canvasId, "a replay must NEVER re-mint the uuid")
        assertEquals(replay.phase, M3Phase.Pending)
        // 3. Different input under the same command id => CLOSED commandIdReuse refusal.
        ana.sendM3(M3ClientFrame.Plant("m9-optin-ws-1", "oak", "scout"))
        ana.awaitM3({
          case r: M3ServerFrame.Rejected =>
            r.commandId == "m9-optin-ws-1" && r.code == M3RejectionCode.CommandIdReuse
          case _ => false
        }).getOrElse(fail("expected a closed commandIdReuse rejection for the changed input"))
        // 4. A client-supplied actor/uuid key is a strict-decode refusal by construction:
        //    closed BadRequest + protocol close, and the frame NEVER reaches the store.
        val plantsBefore = server.forest.plantCalls.get()
        val smuggled =
          "{\"type\":\"m3.plant\",\"commandId\":\"m9-optin-smuggle\",\"workspace\":\"oak\"," +
            "\"profile\":\"gardener\",\"actor\":\"ben\",\"uuid\":\"" + U1 + "\"}"
        ana.sendRaw(smuggled)
        ana.awaitM1(isRefuse(RefusalCode.BadRequest))
          .getOrElse(fail("expected a BadRequest refusal for a smuggled actor/uuid plant"))
        assert(ana.awaitClosed(FiniteDuration(2, SECONDS)))
        assertEquals(ana.closeStatusCode, 1002)
        assertEquals(server.forest.plantCalls.get(), plantsBefore,
          "a smuggled frame must NEVER reach the creation store")
      finally ana.close()
    }
  }

  test("WS: status is the reconnect lookup path — a mutation is never blindly retried") {
    withM3Server() { server =>
      // Connect 1: plant, then DISCONNECT without consuming the result (response loss).
      val first = connectNegotiated(server, "ana")
      first.awaitM3({ case _: M3ServerFrame.Choices => true; case _ => false })
        .getOrElse(fail("expected choices"))
      first.sendM3(M3ClientFrame.Plant("m9-optin-loss-1", "oak", "gardener"))
      // Wait until the reservation is COMMITTED server-side (observable: the planted audit
      // row exists), so the reconnect lookup is deterministic — no fixed sleep.
      assert(awaitUntil(() =>
        server.forest.audit(Forest).count(_.outcomeKind == CreationAudit.Planted) >= 1),
        "the reservation must commit before the disconnect")
      val minted = server.forest.lastPlantUuid.get()
      first.close() // the result frame is lost with the socket

      // Connect 2: negotiate, then m3.status with the SAME command id recovers the recorded view.
      val second = connectNegotiated(server, "ana")
      try
        second.awaitM3({ case _: M3ServerFrame.Choices => true; case _ => false })
          .getOrElse(fail("expected choices on reconnect"))
        second.sendM3(M3ClientFrame.Status("m9-optin-loss-1"))
        val recovered = second.awaitM3({
          case r: M3ServerFrame.Result => r.commandId == "m9-optin-loss-1"
          case _ => false
        }).collect { case r: M3ServerFrame.Result => r }
          .getOrElse(fail("expected the recorded view via m3.status after reconnect"))
        assertEquals(recovered.phase, M3Phase.Pending)
        assertEquals(recovered.canvasId, s"canvas:$minted",
          "status must recover the EXACT recorded reservation, never a second one")
        // The store saw EXACTLY ONE plant call: status is a lookup, never a blind retry.
        assertEquals(server.forest.plantCalls.get(), 1,
          "a reconnect lookup must NEVER re-reserve the creation")
        // A foreign or unknown command id is the SAME closed unavailable refusal.
        second.sendM3(M3ClientFrame.Status("m9-optin-foreign-id"))
        second.awaitM3({
          case r: M3ServerFrame.Rejected =>
            r.commandId == "m9-optin-foreign-id" && r.code == M3RejectionCode.Unavailable
          case _ => false
        }).getOrElse(fail("expected a closed unavailable rejection for an unknown command id"))
        // ben (teammate with Read) must NOT see ana's pending command: closed refusal.
        val ben = connectNegotiated(server, "ben")
        try
          ben.awaitM3({ case _: M3ServerFrame.Choices => true; case _ => false })
            .getOrElse(fail("expected choices for ben"))
          ben.sendM3(M3ClientFrame.Status("m9-optin-loss-1"))
          ben.awaitM3({
            case r: M3ServerFrame.Rejected =>
              r.commandId == "m9-optin-loss-1" && r.code == M3RejectionCode.Unavailable
            case _ => false
          }).getOrElse(fail("a teammate must get the SAME closed refusal for a foreign command id"))
        finally ben.close()
      finally second.close()
    }
  }