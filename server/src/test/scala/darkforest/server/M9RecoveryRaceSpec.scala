package darkforest.server

import darkforest.core.*
import darkforest.core.ingest.EventId
import darkforest.wire.M3Phase
import darkforest.wire.{M2ServerFrame, M3ClientFrame, M3RejectionCode, M3ServerFrame, ServerFrame}
import munit.FunSuite
import M3TestSupport.*
import M9TestSupport.*

/**
 * M9 integration-lane suite 3 — recovery, races and lifetime invariants (M9 assignment:
 * "response loss/retry and restart", "observation-first duplicate races", "new-root
 * discovery", "disconnect lifetime", "release/reclaim" (dispatch side), "revocation",
 * "stale owner/revision and delayed actions" (delayed remote effects)).
 *
 * Drives the REAL [[darkforest.memory.MemoryStore]] reference interpreter and the REAL
 * Ember WS surface (frozen [[M3TestSupport]] harness, NOT edited). Synthetic-only;
 * count-only evidence; every wait bounded; no reserved gate marker in any test title.
 *
 * The worker LOOP itself (bounded backoff, recovery ticks) is owned by [[CreationWorkerSpec]]
 * (M3 lane, frozen); these tests drive the SAME store algebras the worker uses
 * (takeWork / abandoned / reconcile / settle) directly and deterministically — the store
 * contract is the shared surface both lanes verify independently.
 */
class M9RecoveryRaceSpec extends FunSuite:

  // ------------------------------------------------------------------ 1. restart recovery

  test("restart recovery: a dispatched-but-unsettled job is rediscovered READ-ONLY and settled exactly once") {
    val store = newStore()
    try
      assert(plant(store, Ana, "m9-rec-plant-1", uuid = U1).view.isDefined)
      // Dispatch attempt 1, then the worker "crashes": the job stays dispatched + Pending.
      val jobs = store.takeWork(Forest, 1, T1)
      assertEquals(jobs.map(_.uuid), List(U1))
      assertEquals(jobs.head.attempt, 1L)
      // READ-ONLY recovery: two abandoned lookups return the SAME already-assigned token and
      // change NOTHING (safe to call repeatedly/concurrently).
      val rec1 = store.abandoned(Forest, T1, 32)
      val rec2 = store.abandoned(Forest, T1, 32)
      assertEquals(rec1.map(j => (j.uuid, j.attempt)), List((U1, 1L)))
      assertEquals(rec2, rec1, "abandoned is READ-ONLY: a duplicate lookup changes nothing")
      // The UUID-only recovery lookup finds the ONE reservation (never a second creation).
      val recovered = store.reconcile(Forest, U1)
      assert(recovered.isDefined)
      assertEquals(recovered.map(_.phase), Some(CreationPhase.Pending))
      assertEquals(recovered.map(_.uuid), Some(U1))
      // The restart settles the REAL outcome with the rediscovered attempt token: exactly once.
      assertEquals(settle(store, U1, rec1.head.attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Settled(CreationPhase.Confirmed))
      // Duplicate/stale settles are Stale (the CAS admits exactly ONE effect per dispatch).
      assertEquals(settle(store, U1, rec1.head.attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Stale)
      assertEquals(settle(store, U1, rec1.head.attempt + 1, SettleOutcome.Confirmed, now = T2),
        SettleReply.Stale)
      // After the settle: no queued work remains, nothing is abandoned, ONE creation total.
      assertEquals(store.takeWork(Forest, 4, T3), Nil)
      assertEquals(store.abandoned(Forest, T3, 32), Nil)
      assertEquals(auditCount(store, CreationAudit.Planted), 1,
        "recovery must NEVER create a second reservation")
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Owned(Ana)))
      assertEquals(store.lookup(Ana, ConvU1).map(_.claimRev), Some(1L))
    finally store.close()
  }

  test("uncertain dispatch: an unresolvable remote outcome stays terminal Uncertain — never claimable") {
    val store = newStore()
    try
      assert(plant(store, Ben, "m9-rec-plant-2", uuid = U2).view.isDefined)
      val jobs = store.takeWork(Forest, 1, T1)
      assertEquals(settle(store, U2, jobs.head.attempt, SettleOutcome.Uncertain("lookupUnresolved"), now = T2),
        SettleReply.Settled(CreationPhase.Uncertain))
      // NO conversation row exists for an uncertain creation: nobody can see or claim it.
      assertEquals(store.lookup(Ana, ConvU2), None)
      assertEquals(store.lookup(Ben, ConvU2), None)
      assertEquals(claim(store, Ben, "m9-rec-uncertain-claim", ConvU2, rev = 0L).reply,
        Reply.Unavailable)
      // The AUTHOR sees the terminal phase (author-only status), with the closed reason.
      val view = statusOf(store, Ben, "m9-rec-plant-2")
      assertEquals(view.map(_.phase), Some(CreationPhase.Uncertain))
      assertEquals(view.flatMap(_.reason), Some("lookupUnresolved"))
      // Terminal: nothing to recover, duplicate settles are Stale, public projection untouched.
      assertEquals(store.abandoned(Forest, T3, 32), Nil)
      assertEquals(settle(store, U2, jobs.head.attempt, SettleOutcome.Confirmed, now = T3),
        SettleReply.Stale, "a terminal phase never accepts a late Confirmed")
      assertEquals(journalCountFor(store, ConvU2), 0)
      assertEquals(auditCount(store, "uncertain", Some(ConvU2)), 1)
    finally store.close()
  }

  // ------------------------------------------------------------------ 2. response loss at the store boundary

  test("store-boundary response loss: an identical retry replays; a changed retry is reuse; lost access discloses nothing") {
    val store = newStore()
    try
      // The first plant's response is "lost" (never observed by the client): the reservation
      // is committed, and the retry path is the recorded outcome — never a second creation.
      val lost = plant(store, Ana, "m9-loss-plant-1", uuid = U1)
      assert(lost.view.isDefined)
      val minted = lost.view.get.uuid
      val retry = plant(store, Ana, "m9-loss-plant-1", uuid = U1)
      assertEquals(retry.replayed, true, "an identical retry replays the recorded outcome")
      assertEquals(retry.view.map(_.uuid), Some(minted), "the retry NEVER re-mints the uuid")
      assertEquals(retry.view.map(_.phase), Some(CreationPhase.Pending))
      // A CHANGED retry under the same command id is a reuse violation, never a new creation.
      intercept[CommandIdReuse] {
        plant(store, Ana, "m9-loss-plant-1", uuid = U1, profile = "scout")
      }
      // After the reservation is taken, a queued retry of a DIFFERENT command is a fresh plant.
      assert(plant(store, Ana, "m9-loss-plant-2", uuid = U2).view.isDefined)
      // LOSS OF ACCESS: a replay after Read-loss discloses NOTHING (unavailable replayed).
      store.revokeGrant(Ana, Oak, StoreGrant.Read)
      val afterLoss = plant(store, Ana, "m9-loss-plant-1", uuid = U1)
      assertEquals(afterLoss.view, None)
      assertEquals(afterLoss.replayed, true)
      assertEquals(statusOf(store, Ana, "m9-loss-plant-1"), None,
        "status re-authorizes per call: a Read-loss never leaks the recorded view")
      // The reservation itself is untouched by the loss (durable row fact).
      assertEquals(store.reconcile(Forest, U1).map(_.phase), Some(CreationPhase.Pending))
    finally store.close()
  }

  // ------------------------------------------------------------------ 3. observation-first duplicate races

  test("observation-first race: observer data staged before confirmation projects EXACTLY once — ownership untouched") {
    val store = newStore()
    try
      assert(plant(store, Ana, "m9-race-plant-1", uuid = U1).view.isDefined)
      val jobs = store.takeWork(Forest, 1, T1) // dispatched; the remote effect happened
      val headBefore = store.head(Forest)

      // The observer batch (canvas root + session child + agent node) ARRIVES FIRST — while
      // the creation is still Pending: staged in the ingest tables, NOT public.
      val batch = List(
        canvasRootEvent(U1, "m9-race-obs-root", 1700000001.0),
        sessionEvent(U1, "m9-race-session", "m9-race-obs-child", 1700000002.0),
        agentEvent(U1, "m9-race-agent", "m9-race-obs-agent", 1700000003.0),
      )
      val accepted = store.accept(Forest, batch)
      assert(accepted.isRight, s"a valid observer batch must be accepted: $accepted")
      // Staged rows exist (count-only): the event and the node record are durably stored.
      assert(store.ingestEvent(Forest, EventId("m9-race-obs-root")).isDefined)
      assert(store.ingestNode(Forest, NodeId("session:m9-race-session")).isDefined)
      // NOT public yet: no conversation row, no resolution, NO journal row for the creation.
      assertEquals(store.lookup(Ana, ConvU1), None)
      assertEquals(store.lookup(Ben, ConvU1), None)
      assertEquals(store.lookup(Rae, ConvU1), None)
      assertEquals(store.resolve(Ana, Forest, NodeId(s"canvas:$U1")), ResolveResult.Unavailable)
      assertEquals(journalCountFor(store, ConvU1), 0,
        "a pending reservation must NEVER carry a public journal row")
      // The batch DID advance the head once (the ingest journal row carries the EMPTY hint —
      // never the pending canvas id).
      assertEquals(store.head(Forest), headBefore + 1)
      assertEquals(journalCount(store, "ingest", Some(ConversationId(""))), 1)

      // Confirmation lands: the staged data projects INTO the confirmation transaction.
      assertEquals(settle(store, U1, jobs.head.attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Settled(CreationPhase.Confirmed))
      // Born owned by the creator at rev 1 — the hook NEVER touches owner/claim_rev.
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Owned(Ana)))
      assertEquals(store.lookup(Ana, ConvU1).map(_.claimRev), Some(1L))
      // Projected EXACTLY once: the root resolves; the child + agent nodes hang under the
      // creation's conversation; the root's history carries the backfilled observer event.
      store.resolve(Ben, Forest, NodeId(s"canvas:$U1")) match
        case ResolveResult.Resolved(ConvU1, 1L, Ownership.Owned(Ana), _) => ()
        case other => fail(s"expected the confirmed root to resolve, got $other")
      store.resolve(Ben, Forest, NodeId("session:m9-race-session")) match
        case ResolveResult.Resolved(ConvU1, _, _, _) => () // the child resolves to the creation
        case other => fail(s"expected the staged child to resolve under the creation, got $other")
      val rootHistory = store.readHistory(Ben, Forest, NodeId(s"canvas:$U1"), None, 50)
      assert(rootHistory.events.nonEmpty,
        "the backfilled observer history must be readable by an authorized teammate")
      // ONE create journal row for the creation; the ingest batch added NO second row for it.
      assertEquals(journalCountFor(store, ConvU1), 1)
      assertEquals(singleJournalRow(store, ConvU1).map(_.op), Some("create"))

      // DUPLICATE RACE: the SAME batch is delivered again (replay) — deduplicated: no new
      // rows, no new journal/head movement, ownership untouched.
      val headAfterConfirm = store.head(Forest)
      val replayed = store.accept(Forest, batch)
      assert(replayed.isRight, s"an exact-duplicate batch must be accepted as a no-op: $replayed")
      assertEquals(store.head(Forest), headAfterConfirm,
        "an exact-duplicate observer batch must NOT advance the head")
      assertEquals(journalCount(store, "ingest", Some(ConversationId(""))), 1,
        "an exact-duplicate observer batch must NOT add a journal row")
      assertEquals(store.lookup(Ana, ConvU1).map(_.ownership), Some(Ownership.Owned(Ana)))
      assertEquals(store.lookup(Ana, ConvU1).map(_.claimRev), Some(1L))
      val rootHistoryAfter = store.readHistory(Ben, Forest, NodeId(s"canvas:$U1"), None, 50)
      assertEquals(rootHistoryAfter.events.length, rootHistory.events.length,
        "an exact-duplicate observer batch must NOT duplicate history rows")
    finally store.close()
  }

  // ------------------------------------------------------------------ 4. new-root discovery

  test("new-root discovery: a confirmed creation appears as an INDEPENDENT root in every authorized reader's projection") {
    val store = newStore()
    try
      // A confirmed creation is a NEW root (no parent) — discovered through the ordinary
      // window projection by every authorized reader, independently of any fixed mirror root.
      assert(plant(store, Ana, "m9-newroot-plant-1", uuid = U1).view.isDefined)
      val jobs = store.takeWork(Forest, 1, T1)
      assertEquals(settle(store, U1, jobs.head.attempt, SettleOutcome.Confirmed, now = T2),
        SettleReply.Settled(CreationPhase.Confirmed))

      val window = store.window(Ana, Forest, WindowRequest(anchor = None, after = 64))
      val newRoot = window.nodes.find(_.id == NodeId(s"canvas:$U1"))
        .getOrElse(fail("the confirmed creation must appear as a window row"))
      assertEquals(newRoot.kind, NodeKind.Root)
      assertEquals(newRoot.parentId, None, "a creation is born a NEW ROOT — never under another root")
      assertEquals(newRoot.conversationId, ConvU1)
      assertEquals(newRoot.owner, Ownership.Owned(Ana))
      assertEquals(newRoot.claimRev, 1L)
      // A teammate discovers the SAME independent root (read axis), with the same facts.
      val benWindow = store.window(Ben, Forest, WindowRequest(anchor = None, after = 64))
      val benRoot = benWindow.nodes.find(_.id == NodeId(s"canvas:$U1"))
        .getOrElse(fail("a Read teammate must discover the new root"))
      assertEquals((benRoot.kind, benRoot.parentId, benRoot.owner, benRoot.claimRev),
        (NodeKind.Root, None, Ownership.Owned(Ana), 1L))
      // An unauthorized actor discovers NOTHING of it (the window never leaks the row).
      val mapleWindow = store.window(Maple, Forest, WindowRequest(anchor = None, after = 64))
      assert(mapleWindow.nodes.forall(_.id != NodeId(s"canvas:$U1")))
      // The seeded stock roots remain untouched by the new creation (independent discovery).
      assert(window.nodes.exists(_.id == NodeId("n-oak-a")),
        "the pre-existing stock roots must remain visible alongside the new root")
    finally store.close()
  }

  // ------------------------------------------------------------------ 5. revocation (dispatch side)

  test("revocation before dispatch: a queued job whose requester lost Read+Plant is CANCELLED, never dispatched") {
    val store = newStore()
    try
      assert(plant(store, Ana, "m9-rev-plant-1", uuid = U1).view.isDefined)
      val headBefore = store.head(Forest)
      // The requester loses BOTH creation grants before the job is handed out.
      assert(store.revokeGrant(Ana, Oak, StoreGrant.Read))
      assert(store.revokeGrant(Ana, Oak, StoreGrant.Plant))
      // takeWork rechecks grants JUST BEFORE the effect: the job is cancelled in the SAME
      // transaction — terminal Failed/accessRevoked — and NEVER returned for dispatch.
      assertEquals(store.takeWork(Forest, 4, T2), Nil,
        "a revoked job must NEVER be dispatched")
      // The cancellation is visible through the UUID-only recovery lookup (no actor scope).
      val cancelled = store.reconcile(Forest, U1)
      assertEquals(cancelled.map(_.phase), Some(CreationPhase.Failed))
      assertEquals(cancelled.flatMap(_.reason), Some("accessRevoked"))
      // Terminal Failed: no conversation row, no claimability, ONE audit row (failed 0->0).
      assertEquals(store.lookup(Ben, ConvU1), None)
      assertEquals(claim(store, Ben, "m9-rev-claim", ConvU1, rev = 0L).reply, Reply.Unavailable)
      assertEquals(auditCount(store, "failed", Some(ConvU1)), 1)
      assertEquals(auditCount(store, CreationAudit.Planted, Some(ConvU1)), 1)
      // A DELAYED settle of the cancelled dispatch is Stale — the remote effect can never
      // resurrect local state (the CAS guard answers before any state change).
      assertEquals(settle(store, U1, 0L, SettleOutcome.Confirmed, now = T3), SettleReply.Stale)
      assertEquals(settle(store, U1, 1L, SettleOutcome.Confirmed, now = T3), SettleReply.Stale)
      assertEquals(store.reconcile(Forest, U1).map(_.phase), Some(CreationPhase.Failed))
      // The public projection did not move (cancellation is terminal, never public).
      assertEquals(store.head(Forest), headBefore)
      assertEquals(journalCountFor(store, ConvU1), 0)
    finally store.close()
  }

  test("revocation on a live socket: closed refusals only — no scoped data, no store bypass") {
    withM3Server() { server =>
      val ana = M3WsClient.connected(server, "ana")
      ana.helloM3()
      ana.awaitM1({ case _: ServerFrame.Welcome => true; case _ => false })
        .getOrElse(fail("expected welcome"))
      ana.awaitM2({ case _: M2ServerFrame.Supported => true; case _ => false })
        .getOrElse(fail("expected m2.supported"))
      ana.awaitM3({ case _: M3ServerFrame.Choices => true; case _ => false })
        .getOrElse(fail("expected choices"))
      try
        // 1. A normal pending plant while authorized.
        ana.sendM3(M3ClientFrame.Plant("m9-rev-ws-1", "oak", "gardener"))
        ana.awaitM3({
          case r: M3ServerFrame.Result => r.commandId == "m9-rev-ws-1" && r.phase == M3Phase.Pending
          case _ => false
        }).getOrElse(fail("expected the pending result while authorized"))
        val minted = server.forest.lastPlantUuid.get() // the FIRST plant's server-minted uuid
        // 2. Live revocation of ana's Read+Plant on the STORE axis only (the deterministic
        //    seam: the harness READS axis stays untouched, so no async M2 purge races this
        //    test — the revocation-event purge paths are the M3 lane's frozen surface).
        assert(server.forest.store.revokeGrant(ActorId("ana"), Oak, StoreGrant.Read))
        assert(server.forest.store.revokeGrant(ActorId("ana"), Oak, StoreGrant.Plant))
        // 3. A status lookup on the SAME socket: the store re-authorizes per call => the
        //    recorded view is NEVER emitted after the loss — the closed refusal is the only
        //    answer (no phase, no uuid, no reason).
        ana.sendM3(M3ClientFrame.Status("m9-rev-ws-1"))
        ana.awaitM3({
          case r: M3ServerFrame.Rejected =>
            r.commandId == "m9-rev-ws-1" && r.code == M3RejectionCode.Unavailable
          case _ => false
        }).getOrElse(fail("expected a closed unavailable rejection after revocation"))
        // 4. A NEW plant on the revoked socket: the store refuses (no Read+Plant) — the
        //    closed refusal again carries NO scoped data; the socket stays usable for the
        //    M1/M2 surface (the revocation is scoped to the M3 family).
        ana.sendM3(M3ClientFrame.Plant("m9-rev-ws-2", "oak", "gardener"))
        ana.awaitM3({
          case r: M3ServerFrame.Rejected =>
            r.commandId == "m9-rev-ws-2" && r.code == M3RejectionCode.Unavailable
          case _ => false
        }).getOrElse(fail("expected a closed unavailable rejection for the revoked plant"))
        // 5. Count-only store evidence: EXACTLY two plant attempts reached the store (the
        //    authorized one + the refused one); the refused one reserved NOTHING public, and
        //    the FIRST (pending) creation never grew a journal row either.
        assertEquals(server.forest.plantCalls.get(), 2)
        assertEquals(auditCount(server.forest.store, CreationAudit.Refused), 1)
        assertEquals(journalCountFor(server.forest.store, ConversationId(s"canvas:$minted")), 0,
          "a pending or refused plant must NEVER carry a public journal row")
      finally ana.close()
    }
  }

  // ------------------------------------------------------------------ 6. dispatch ordering + bounds

  test("dispatch ordering and bounds: oldest reservation first; out-of-range limits are caller errors") {
    val store = newStore()
    try
      // Two reservations at DIFFERENT plantedAt instants: dequeue order is (plantedAt, uuid).
      assert(plant(store, Ana, "m9-order-plant-1", uuid = U2, now = T2).view.isDefined)
      assert(plant(store, Ana, "m9-order-plant-2", uuid = U1, now = T1).view.isDefined)
      val first = store.takeWork(Forest, 1, T3)
      assertEquals(first.map(_.uuid), List(U1), "the OLDEST reservation is dispatched first")
      // Bounded batch: the second job comes with its own attempt token.
      val second = store.takeWork(Forest, 1, T3)
      assertEquals(second.map(_.uuid), List(U2))
      assertEquals(second.head.attempt, 1L)
      // Out-of-range take limits are caller errors (the bounded contract fails fast).
      intercept[ReadRequestError] { store.takeWork(Forest, 0, T3) }
      intercept[ReadRequestError] { store.takeWork(Forest, Creation.MaxTakeBatch + 1, T3) }
      intercept[ReadRequestError] { store.abandoned(Forest, T3, 0) }
      // The abandoned bound is the SAME closed vocabulary.
      intercept[ReadRequestError] { store.abandoned(Forest, T3, Creation.MaxTakeBatch + 1) }
    finally store.close()
  }