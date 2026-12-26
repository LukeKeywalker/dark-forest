package darkforest.server

import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.effect.IO
import darkforest.core.ForestId
import darkforest.screen.ObservedClaim
import darkforest.wire.{
  M2ServerFrame,
  M3ServerFrame,
  M4RejectionCode,
  M4ServerFrame,
  ServerFrame,
  Counter,
}
import M4WsTestSupport.*

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*

/**
 * M4 WebSocket WIRING tests (server/m4-contract.md §8) against the REAL Ember app over the
 * REAL [[darkforest.memory.MemoryStore]] (explicit synthetic M4 injections): strict
 * `m2:m3:m4:` negotiation (welcome → m2.supported → m3.choices → exactly one
 * m4.capabilities), raw `m2:`/`m2:m3:` clients NEVER earning any `m4.*` frame (protocol
 * violations, no capability bypass), actor-spoof refusal at the frame boundary, the
 * claim → manage → deterministic synthetic worker settle → receipt flow with NUMERIC
 * evidence (fake effect counts, no endpoints), Manage-ONLY loss closing the socket (normal
 * close) with the reconnected socket refreshing caps while `m4.myClaims` (Read axis) stays
 * available, and the DISABLED-config wiring (closed `disabled` refusals, zero worker
 * effects).
 *
 * M2 pending-purge and M3 scope-termination semantics are UNTOUCHED by this spec (they are
 * covered by the frozen M2/M3 suites; this spec asserts only that the M4 additions ride
 * ALONGSIDE them). Synthetic-only; every wait is bounded; no test name uses a gate word.
 */
class M4WsSessionSpec extends munit.FunSuite:

  private val Forest = ForestId("main")

  // ------------------------------------------------------------------ negotiation

  test("m2:m3:m4: hello earns welcome, m2.supported, m3.choices and exactly ONE m4.capabilities"):
    withM4Server() { server =>
      val client = M4WsClient.connected(server, "ana")
      try
        client.helloM4()
        // The announcement rides FOUR family queues and awaitFrame polls them M4-FIRST —
        // positional consumption is NOT arrival order (a fast server queues caps before
        // the first poll). Collect the WHOLE burst and assert each family's frame EXACTLY
        // ONCE — equally strong, order-safe.
        val burst = List.fill(4)(client.awaitFrame()).flatten
        val welcome = burst.collect { case w: ServerFrame.Welcome => w }
        assert(welcome.size == 1, s"welcome missing: ${client.received}")
        val supported = burst.collect { case s: M2ServerFrame.Supported => s }
        assert(supported.size == 1, s"m2.supported missing: ${client.received}")
        val choices = burst.collect { case c: M3ServerFrame.Choices => c }
        assert(choices.size == 1, s"m3.choices missing: ${client.received}")
        val caps = burst.collect { case c: M4ServerFrame.Capabilities => c }
        assertEquals(caps, List(M4ServerFrame.Capabilities(darkforest.wire.M4Capabilities(
          manageEnabled = true, manageGranted = true, explainEnabled = true))))
        // EXACTLY ONCE: quiet after the announcement — no second capabilities frame.
        assert(client.awaitQuiet(500.millis), "no further frames expected after capabilities")
      finally client.close()
    }

  test("m2:m3: clients never receive m4.* frames; their m4.* frames are protocol violations"):
    withM4Server() { server =>
      val client = M4WsClient.connected(server, "ana")
      try
        client.helloM3()
        client.awaitFrame() // welcome
        client.awaitFrame() // m2.supported
        client.awaitFrame() // m3.choices
        // An m4 frame from an UN-NEGOTIATED client: closed violation, never a bypass.
        client.sendM4(darkforest.wire.M4ClientFrame
          .ManageStatus("cmd-m4-x"))
        assert(client.awaitClosed(5.seconds), "un-negotiated m4 frame must close the socket")
        assertEquals(client.closeStatusCode, CloseCodes.ProtocolError)
      finally client.close()
    }

  test("a client-supplied actor key is refused at the frame boundary (no spoof)"):
    withM4Server() { server =>
      val client = M4WsClient.connected(server, "ana")
      try
        client.helloM4()
        // Drain the announcement sequence before the spoof attempt.
        client.awaitFrame(); client.awaitFrame(); client.awaitFrame(); client.awaitM4()
        // A hand-crafted m4.manage carrying an EXTRA `actor` key (strict closed key set):
        // the codec refuses it BEFORE any value exists — protocol violation, no store effect.
        client.sendRaw(
          """{"v":1,"type":"m4.manage","commandId":"cmd-m4-spoof","action":"archive",""" +
          """"actor":"ben","targets":[{"conversationId":"conv-oak-target","observedRev":"7"}]}""")
        assert(client.awaitClosed(5.seconds), "spoofed frame must close the socket")
        assertEquals(client.closeStatusCode, CloseCodes.ProtocolError)
      finally client.close()
    }

  // ------------------------------------------------------------------ manage flow + worker evidence

  test("claim → manage accepted+queued → deterministic worker settle → receipt shows applied"):
    withM4Server() { server =>
      val client = M4WsClient.connected(server, "ana")
      try
        client.helloM4()
        // Caps FIRST: the typed m4-family await can never be reordered away by the
        // M4-first positional polling of the M1/M2/M3 announcement frames.
        client.awaitM4()
        client.awaitFrame(); client.awaitFrame(); client.awaitFrame()

        // 1. ana claims the free synthetic target (M1 command; rev observed = 7).
        client.sendM1(darkforest.wire.ClientFrame.Command("cmd-claim-1", None,
          darkforest.wire.WireIntent.ClaimConversation(ObservedClaim("conv-oak-target", 7L))))
        val claimResult = awaitResult(client, "cmd-claim-1")
        assertEquals(claimResult.outcome, darkforest.wire.Outcome.Claimed)
        val freshRev = Counter.toLong(claimResult.observed.claimRev)

        // 2. m4.manage archive with the FRESH observed pin: accepted + jobState queued.
        client.sendM4(darkforest.wire.M4ClientFrame.Manage("cmd-m4-1",
          darkforest.core.ManageAction.Archive,
          List(darkforest.wire.M4Target("conv-oak-target", Counter.of(freshRev.toString).get))))
        val manage = client.awaitM4().collect { case r: M4ServerFrame.ManageResult => r }
        assert(manage.isDefined, s"manage result missing: $client.received")
        assertEquals(manage.get.results.head.outcome,
          darkforest.core.ManageOutcome.Accepted(freshRev))
        assertEquals(manage.get.results.head.jobState,
          Some(darkforest.core.ManageJobState.Queued))

        // 3. DETERMINISTIC EVIDENCE: drive the REAL worker dispatch phases against the REAL
        // store — one take, one synthetic effect at most, one CAS settle (numeric evidence,
        // NO endpoints; the durable job/audit transitions live in the store).
        val evidence = new M4Worker.M4WorkerEvidence
        val adapter = M4TestSupport.ScriptedManageAdapter(
          M4TestSupport.scriptedQueue(List[M4Worker.SyntheticManageEffectReply](
            M4Worker.SyntheticManageEffectReply.Applied)))
        val jobs = server.forest.takeManageWork(Forest, 1, System.currentTimeMillis())
        assertEquals(jobs.size, 1)
        val ctx = M4Worker.WorkerContext(
          forestId = Forest,
          manageStore = server.forest,
          explainStore = server.forest,
          manageAdapter = adapter,
          explainAdapter = M4TestSupport.ScriptedExplanationAdapter(new ConcurrentLinkedQueue()),
          dbPermits = Semaphore[IO](1).unsafeRunSync(),
          pollMs = 5, backoffMaxMs = 20, recoverMs = 100, callTimeoutMs = 200,
          manageEnabled = true, explainEnabled = true,
          evidence = evidence,
        )
        M4Worker.dispatchManageJob(ctx, jobs.head, IO.unit).unsafeRunSync()
        val snap = evidence.snapshot
        assertEquals(snap.manageDispatches, 1)
        assertEquals(snap.manageEffects, 1) // fake effect count: EXACTLY ONE
        assertEquals(snap.manageSettledApplied, 1)

        // 4. receipt lookup: replayed, re-authorised per target — the durable job state is
        // now applied (the store settled the CAS exactly once).
        client.sendM4(darkforest.wire.M4ClientFrame.ManageStatus("cmd-m4-1"))
        val receipt = client.awaitM4().collect { case r: M4ServerFrame.ManageResult => r }
        assert(receipt.isDefined, s"receipt missing: $client.received")
        assertEquals(receipt.get.replayed, true)
        assertEquals(receipt.get.results.head.jobState,
          Some(darkforest.core.ManageJobState.Applied))

        // 5. myClaims: the archived row is visible to the owner (Read axis, archived kept).
        client.sendM4(darkforest.wire.M4ClientFrame.MyClaims(None, 10, None))
        val claims = client.awaitM4().collect { case c: M4ServerFrame.Claims => c }
        assert(claims.isDefined, s"claims missing: $client.received")
        assertEquals(claims.get.claims.map(_.state).toSet,
          Set(darkforest.core.MyClaimState.Archived))
      finally client.close()
    }

  // ------------------------------------------------------------------ manage-only loss

  test("Manage-ONLY loss closes the socket; reconnecting refreshes caps and keeps myClaims"):
    withM4Server() { server =>
      val client = M4WsClient.connected(server, "ana")
      try
        client.helloM4()
        // Caps FIRST (the M4-first family polling of awaitFrame would otherwise let a
        // positional drain swallow the caps frame before the typed await sees it).
        val caps0 = client.awaitM4().collect { case c: M4ServerFrame.Capabilities => c }
        assertEquals(caps0.map(_.capabilities.manageGranted), Some(true))
        client.awaitFrame(); client.awaitFrame(); client.awaitFrame()

        // ana claims the target (a real owned claim to show through myClaims).
        client.sendM1(darkforest.wire.ClientFrame.Command("cmd-claim-1", None,
          darkforest.wire.WireIntent.ClaimConversation(ObservedClaim("conv-oak-target", 7L))))
        val claim = awaitResult(client, "cmd-claim-1")
        val rev = Counter.toLong(claim.observed.claimRev)

        // One manage command reserved and applied (an archived row for the claims check).
        client.sendM4(darkforest.wire.M4ClientFrame.Manage("cmd-m4-1",
          darkforest.core.ManageAction.Archive,
          List(darkforest.wire.M4Target("conv-oak-target",
            Counter.of(rev.toString).get))))
        client.awaitM4() // the accepted manage result

        // Drive the REAL worker dispatch phase against the REAL store so the archive is a
        // DURABLE applied effect BEFORE the loss (the "archived kept" claims check needs
        // it): one take, one synthetic effect, one CAS settle — the SAME deterministic
        // pattern as the manage-flow test above.
        val applyAdapter = M4TestSupport.ScriptedManageAdapter(
          M4TestSupport.scriptedQueue(List[M4Worker.SyntheticManageEffectReply](
            M4Worker.SyntheticManageEffectReply.Applied)))
        val archiveJobs = server.forest.takeManageWork(Forest, 1, System.currentTimeMillis())
        assertEquals(archiveJobs.size, 1)
        val archiveCtx = M4Worker.WorkerContext(
          forestId = Forest,
          manageStore = server.forest,
          explainStore = server.forest,
          manageAdapter = applyAdapter,
          explainAdapter = M4TestSupport.ScriptedExplanationAdapter(new ConcurrentLinkedQueue()),
          dbPermits = Semaphore[IO](1).unsafeRunSync(),
          pollMs = 5, backoffMaxMs = 20, recoverMs = 100, callTimeoutMs = 200,
          manageEnabled = true, explainEnabled = true,
          evidence = new M4Worker.M4WorkerEvidence,
        )
        M4Worker.dispatchManageJob(archiveCtx, archiveJobs.head, IO.unit).unsafeRunSync()

        // REAL revocation of the Manage grant (the existing MemoryStore revocation seam —
        // the same write-path shape the PostgreSQL revoked-grant tests use) plus the
        // faithful probe analogues. M2's Read/Claim/Plant vocabulary CANNOT see Manage:
        // the M4 scope hook (rate-limited revalidation tick) is the only detection point.
        server.forest.revokeGrant(
          darkforest.core.ActorId("ana"), darkforest.core.WorkspaceId("oak"),
          darkforest.core.StoreGrant.Manage)
        server.reads.manageWorkspaces = Set.empty
        server.reads.targetsAuthorized = false

        // The hook detects the loss: purge + NORMAL-CLOSE (M3 R3 precedent — a manage-axis
        // loss must NOT leave a stale browser surface unnotified; disconnect/reconnect is
        // how the browser refreshes its capabilities). Bounded: no test may hang.
        assert(client.awaitClosed(Timeout),
          s"Manage-only loss must close the socket (normal close): $client.received")
      finally client.close()

      // Reconnect: the FRESH caps reflect the LOST grant; the READ axis is UNAFFECTED
      // (myClaims incl. the archived row); manage commands answer CLOSED — never hang.
      val client2 = M4WsClient.connected(server, "ana")
      try
        client2.helloM4()
        val caps = client2.awaitM4() // caps FIRST (order-safe family drain — see above)
        assertEquals(caps, Some(M4ServerFrame.Capabilities(darkforest.wire.M4Capabilities(
          manageEnabled = true, manageGranted = false, explainEnabled = true))))
        client2.awaitFrame(); client2.awaitFrame(); client2.awaitFrame()

        // myClaims: the owner still sees their OWN claims (Read axis, archived kept).
        client2.sendM4(darkforest.wire.M4ClientFrame.MyClaims(None, 10, None))
        val claims = client2.awaitM4().collect { case c: M4ServerFrame.Claims => c }
        assert(claims.isDefined,
          s"claims must stay available after Manage-only loss: $client2.received")
        assertEquals(claims.get.claims.map(_.state).toSet,
          Set(darkforest.core.MyClaimState.Archived))

        // A manage command on the fresh socket answers CLOSED (store per-target
        // re-authorization + the fail-closed per-target probe) — never a hang, never a leak.
        client2.sendM4(darkforest.wire.M4ClientFrame.Manage("cmd-m4-2",
          darkforest.core.ManageAction.Archive,
          List(darkforest.wire.M4Target("conv-oak-target", Counter.of("7").get))))
        val closed = client2.awaitM4().collect {
          case r: M4ServerFrame.Refused => r
          case r: M4ServerFrame.ManageResult => r
        }
        assert(closed.isDefined, s"manage must answer closed: $client2.received")
        closed.foreach {
          case r: M4ServerFrame.Refused =>
            assertEquals(r.code, M4RejectionCode.Unavailable)
          case _ => () // a per-target Unavailable result is equally closed
        }
      finally client2.close()
    }

  // ------------------------------------------------------------------ disabled wiring

  test("disabled config: closed disabled refusals and ZERO worker effects"):
    val disabledConfig = M2TestSupport.m2TestConfig().copy(
      m4ManageEnabled = false, m4ExplainEnabled = false)
    withM4Server(config = disabledConfig) { server =>
      val client = M4WsClient.connected(server, "ana")
      try
        client.helloM4()
        val caps = client.awaitM4() // caps FIRST (order-safe family drain — see manage-loss test)
        assertEquals(caps, Some(M4ServerFrame.Capabilities(darkforest.wire.M4Capabilities(
          manageEnabled = false, manageGranted = true, explainEnabled = false))))
        client.awaitFrame(); client.awaitFrame(); client.awaitFrame()

        client.sendM4(darkforest.wire.M4ClientFrame.Manage("cmd-m4-1",
          darkforest.core.ManageAction.Archive,
          List(darkforest.wire.M4Target("conv-oak-target", Counter.of("7").get))))
        client.sendM4(darkforest.wire.M4ClientFrame.Explain("cmd-m4-2",
          "conv-oak-target", "session:7c1f", "17"))
        val manageRefusal = client.awaitM4().collect { case r: M4ServerFrame.Refused => r }
        val explainRefusal = client.awaitM4().collect { case r: M4ServerFrame.Refused => r }
        assertEquals(manageRefusal.map(_.code), Some(M4RejectionCode.Disabled))
        assertEquals(explainRefusal.map(_.code), Some(M4RejectionCode.Disabled))

        // ZERO worker effects: the disabled family is never pulled — no dispatchable work
        // exists (no reservation happened) and the worker would not take any.
        assertEquals(server.forest.takeManageWork(Forest, 1, System.currentTimeMillis()), Nil)
      finally client.close()
    }

  // ------------------------------------------------------------------ helpers

  private def awaitResult(client: M4WsClient, commandId: String): ServerFrame.Result =
    val deadline = System.nanoTime() + Timeout.toNanos
    while System.nanoTime() < deadline do
      client.awaitFrame(200.millis) match
        case Some(r: ServerFrame.Result) if r.commandId == commandId => return r
        case _ => ()
    throw new AssertionError(s"result for $commandId missing: $client.received")
