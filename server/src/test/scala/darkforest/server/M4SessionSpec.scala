package darkforest.server

import cats.effect.IO
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import darkforest.core.{CommandId, CommandIdReuse, ConversationId, ManageAction, ManageConfig, ManageResult, ManageTarget}
import darkforest.core.management.{
  ExplanationConfig,
  ExplanationRefusal,
  ExplanationState,
  ExplanationViewOrRefusal,
}
import darkforest.wire.{M4Capabilities, M4ClientFrame, M4RejectionCode, M4ServerFrame}
import M4TestSupport.*

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/**
 * M4 DRAFT session-controller tests (server/m4-contract.md §8): disabled-by-default
 * switches, current-grant capability announcements, revocation purge with NO stale re-add,
 * the revoked-socket entry guard (queue cancellation before any store effect), closed
 * refusal mapping (no private details for inaccessible targets), explanation ONLY via
 * explicit commands with generic unavailability, and the per-connection session limit.
 *
 * Synthetic-only, bounded (every wait is a bounded poll or a released latch), deterministic.
 * No test name uses a gate word; nothing is environment-dependent.
 */
class M4SessionSpec extends munit.FunSuite:

  private final class Harness(
      manageEnabled: Boolean = true,
      explainEnabled: Boolean = true,
      manageWorkspaces: () => Set[String] = () => Set("oak"),
      readWorkspaces: () => Set[String] = () => Set("oak"),
      targetsAuthorized: () => Boolean = () => true,
      dbPermits: Int = 2,
  ):
    val manageStore = FakeManagementStore()
    val explainStore = FakeExplanationStore()
    val frames = new ConcurrentLinkedQueue[M4ServerFrame]()
    val drops = AtomicInteger(0)
    /** Normal-close notifications (M3 R3 precedent) from recheck-detected manage loss. */
    val terminated = AtomicInteger(0)
    val permits = Semaphore[IO](dbPermits).unsafeRunSync()
    val session = M4Session.create(
      connId = "conn-m4-test",
      actor = Ana,
      forestId = Forest,
      dbPermits = permits,
      manageStore = manageStore,
      explainStore = explainStore,
      emitM4 = frame => IO(frames.add(frame)),
      sessionLive = IO.pure(true),
      dropScopedQueued = IO(drops.incrementAndGet()),
      manageWorkspacesFor = IO(manageWorkspaces()),
      manageTargetsAuthorized = _ => IO(targetsAuthorized()),
      readWorkspacesFor = IO(readWorkspaces()),
      manageConfig =
        if manageEnabled then ManageConfig.Synthetic else ManageConfig.Disabled,
      explainConfig =
        if explainEnabled then ExplanationConfig.Synthetic else ExplanationConfig.Disabled,
      onInternalError = IO.unit,
      onM4ManageRevoked = IO(terminated.incrementAndGet()),
    ).unsafeRunSync()

    def emitted: List[M4ServerFrame] = {
      val out = List.newBuilder[M4ServerFrame]
      frames.iterator.forEachRemaining(out += _)
      out.result()
    }

  private def manageFrame(commandId: String = "cmd-m4-1"): M4ClientFrame.Manage =
    M4ClientFrame.Manage(commandId, ManageAction.Archive, List(
      darkforest.wire.M4Target(Conv.value, CounterOf("7"))))

  private def explainFrame(commandId: String = "cmd-m4-2"): M4ClientFrame.Explain =
    M4ClientFrame.Explain(commandId, Conv.value, "session:7c1f", "17")

  private def CounterOf(raw: String) = darkforest.wire.Counter.of(raw).get

  private def waitUntil(cond: => Boolean): IO[Unit] =
    def loop(remaining: Int): IO[Unit] =
      if cond then IO.unit
      else if remaining <= 0 then IO.raiseError(new AssertionError("bounded wait timed out"))
      else IO.sleep(2.millis) *> loop(remaining - 1)
    loop(2000)

  // ------------------------------------------------------------------ capabilities

  test("capabilities announce switches and the actual grant exactly once"):
    val h = Harness()
    h.session.emitCapabilities.unsafeRunSync()
    h.session.emitCapabilities.unsafeRunSync() // second call: atomically inert
    assertEquals(h.emitted, List[M4ServerFrame](
      M4ServerFrame.Capabilities(M4Capabilities(
        manageEnabled = true, manageGranted = true, explainEnabled = true))))

  test("capabilities reflect a LOST manage grant (fail-closed probe, no global union)"):
    val h = Harness(manageWorkspaces = () => Set.empty)
    h.session.emitCapabilities.unsafeRunSync()
    assertEquals(h.emitted, List[M4ServerFrame](
      M4ServerFrame.Capabilities(M4Capabilities(
        manageEnabled = true, manageGranted = false, explainEnabled = true))))

  // ------------------------------------------------------------------ disabled switches

  test("disabled manage refuses with the closed code and NEVER calls the store"):
    val h = Harness(manageEnabled = false)
    h.session.onManage(manageFrame()).unsafeRunSync()
    h.session.onManageStatus(darkforest.wire.M4ClientFrame
      .ManageStatus("cmd-m4-1")).unsafeRunSync()
    assertEquals(h.emitted, List[M4ServerFrame](
      M4ServerFrame.Refused("cmd-m4-1", M4RejectionCode.Disabled),
      M4ServerFrame.Refused("cmd-m4-1", M4RejectionCode.Disabled)))
    assertEquals(h.manageStore.submitCount.get(), 0)
    assertEquals(h.manageStore.receiptCount.get(), 0)

  test("disabled explanation refuses explicitly and NEVER reserves a job"):
    val h = Harness(explainEnabled = false)
    h.session.onExplain(explainFrame()).unsafeRunSync()
    h.session.onExplainStatus(darkforest.wire.M4ClientFrame
      .ExplainStatus("cmd-m4-2")).unsafeRunSync()
    assertEquals(h.emitted, List[M4ServerFrame](
      M4ServerFrame.Refused("cmd-m4-2", M4RejectionCode.Disabled),
      M4ServerFrame.Refused("cmd-m4-2", M4RejectionCode.Disabled)))
    assertEquals(h.explainStore.requestCount.get(), 0)
    assertEquals(h.explainStore.statusCount.get(), 0)

  // ------------------------------------------------------------------ revocation purge

  test("revocation purges queued scoped frames, blocks new store effects, never re-adds"):
    val h = Harness()
    h.manageStore.submitReply = Some(manageReply(results = List(acceptedResult(7L))))
    h.session.onManage(manageFrame()).unsafeRunSync()
    assertEquals(h.emitted.size, 1) // the scoped ManageResult
    val dropsBefore = h.drops.get()

    h.session.onScopeRevoked.unsafeRunSync()
    assertEquals(h.drops.get(), dropsBefore + 1) // queued scoped frames dropped under the gate

    // Entry guard: a NEW command never reaches the store (queue cancellation), not even
    // after a hypothetical regrant on this socket.
    h.session.onManage(manageFrame("cmd-m4-9")).unsafeRunSync()
    assertEquals(h.manageStore.submitCount.get(), 1) // NO second store call, ever
    assertEquals(h.emitted.last,
      M4ServerFrame.Refused("cmd-m4-9", M4RejectionCode.Unavailable))

    // A queued emission racing the purge is DROPPED, never re-added: emit directly after
    // revocation via the status path is blocked by the entry guard; the scoped channel
    // itself stays closed (emitScoped suppresses on the revoked flag).
    h.session.onScopeRevoked.unsafeRunSync() // idempotent
    assertEquals(h.drops.get(), dropsBefore + 2)

  test("post-store access loss purges and answers the closed rejection (no stale result)"):
    // PER-TARGET re-authorization: the SAME targets are re-checked after the store call;
    // a loss landing between the store call and the emission refuses the batch.
    var targetsOk = true
    val h = Harness(targetsAuthorized = () => targetsOk)
    h.manageStore.submitReply = Some(manageReply(results = List(acceptedResult(7L))))
    // The revocation lands BETWEEN the store call and the reply emission: the probe reads
    // the flag AFTER submitManage has already run.
    h.manageStore.submitLatch = Some(new CountDownLatch(1))
    val program = for
      fiber <- h.session.onManage(manageFrame()).start
      _ <- waitUntil(h.manageStore.submitCount.get() == 1)
      _ <- IO { targetsOk = false }
      _ <- IO(h.manageStore.submitLatch.foreach(_.countDown()))
      _ <- fiber.join
    yield ()
    program.unsafeRunSync()
    assertEquals(h.emitted, List[M4ServerFrame](
      M4ServerFrame.Refused("cmd-m4-1", M4RejectionCode.Unavailable)))
    assertEquals(h.drops.get() > 0, true) // the purge ran

  test("M2 purge routing takes precedence and marks the socket"):
    val h = Harness()
    h.session.onM2Purge.unsafeRunSync()
    h.session.onManage(manageFrame()).unsafeRunSync()
    assertEquals(h.emitted, List[M4ServerFrame](
      M4ServerFrame.Refused("cmd-m4-1", M4RejectionCode.Unavailable)))
    assertEquals(h.manageStore.submitCount.get(), 0)

  // ------------------------------------------------------------------ wire mapping

  test("manage results map in request order with per-target job state"):
    val h = Harness()
    h.manageStore.submitReply = Some(manageReply(
      results = List(acceptedResult(7L), conflictResult(8L))))
    h.session.onManage(manageFrame()).unsafeRunSync()
    val frame = h.emitted.head.asInstanceOf[M4ServerFrame.ManageResult]
    assertEquals(frame.commandId, "cmd-m4-1")
    assertEquals(frame.replayed, false)
    assertEquals(frame.results.map(_.outcome), List(
      darkforest.core.ManageOutcome.Accepted(7L),
      darkforest.core.ManageOutcome.Conflict(8L)))
    assertEquals(frame.results.map(_.jobState), List(
      Some(darkforest.core.ManageJobState.Queued), None))

  test("receipt replay is re-authorised per target by the store and mapped as-is"):
    val h = Harness()
    h.manageStore.receiptReply = Some(manageReply(
      replayed = true,
      results = List(ManageResult(ManageTarget(Conv, 7L),
        darkforest.core.ManageOutcome.Unavailable, None))))
    h.session.onManageStatus(
      darkforest.wire.M4ClientFrame.ManageStatus("cmd-m4-1")).unsafeRunSync()
    val frame = h.emitted.head.asInstanceOf[M4ServerFrame.ManageResult]
    assertEquals(frame.replayed, true)
    assertEquals(frame.results.head.outcome, darkforest.core.ManageOutcome.Unavailable)

  test("unknown or foreign receipt answers the closed unavailable rejection"):
    val h = Harness()
    h.manageStore.receiptReply = None
    h.session.onManageStatus(
      darkforest.wire.M4ClientFrame.ManageStatus("cmd-m4-x")).unsafeRunSync()
    assertEquals(h.emitted, List[M4ServerFrame](
      M4ServerFrame.Refused("cmd-m4-x", M4RejectionCode.Unavailable)))

  test("command id reuse across families maps to the closed code"):
    val h = Harness()
    h.manageStore.submitError = Some(CommandIdReuse(CommandId("cmd-m4-1")))
    h.session.onManage(manageFrame()).unsafeRunSync()
    assertEquals(h.emitted, List[M4ServerFrame](
      M4ServerFrame.Refused("cmd-m4-1", M4RejectionCode.CommandIdReuse)))

  // ------------------------------------------------------------------ my claims

  test("myClaims is silent without Read access or after revocation (no leak vector)"):
    val h = Harness(readWorkspaces = () => Set.empty)
    h.manageStore.claims = List(myClaimRow())
    h.session.onMyClaims(darkforest.wire.M4ClientFrame
      .MyClaims(None, 10, None)).unsafeRunSync()
    assertEquals(h.emitted, Nil)
    assertEquals(h.manageStore.myClaimsCount.get(), 0)

    val h2 = Harness()
    h2.session.onScopeRevoked.unsafeRunSync()
    h2.session.onMyClaims(darkforest.wire.M4ClientFrame
      .MyClaims(None, 10, None)).unsafeRunSync()
    assertEquals(h2.emitted, Nil)
    assertEquals(h2.manageStore.myClaimsCount.get(), 0)

  test("myClaims emits the bounded own-claims page"):
    val h = Harness()
    h.manageStore.claims = List(
      myClaimRow(),
      myClaimRow(ConversationId("conv-oak-second"), 0L,
        darkforest.core.MyClaimState.Archived))
    h.session.onMyClaims(darkforest.wire.M4ClientFrame
      .MyClaims(None, 10, Some("corr-1"))).unsafeRunSync()
    val frame = h.emitted.head.asInstanceOf[M4ServerFrame.Claims]
    assertEquals(frame.correlation, Some("corr-1"))
    assertEquals(frame.claims.map(_.state), List(
      darkforest.core.MyClaimState.Active, darkforest.core.MyClaimState.Archived))
    assertEquals(frame.claims.head.claimRev, CounterOf("7"))

  // ------------------------------------------------------------------ explanation

  test("explanation is EXPLICIT-only: a request reserves exactly one job"):
    val h = Harness()
    h.explainStore.requestReply = Some(ExplanationViewOrRefusal.Job(explainView()))
    h.explainStore.statusView = Some(explainView())
    h.session.onExplain(explainFrame()).unsafeRunSync()
    assertEquals(h.explainStore.requestCount.get(), 1)
    val frame = h.emitted.head.asInstanceOf[M4ServerFrame.ExplainResult]
    assertEquals(frame.outcome, darkforest.wire.M4ExplainOutcome.Reserved)
    assertEquals(frame.state, Some(ExplanationState.Pending))
    assertEquals(frame.report, None) // report ONLY when ready

  test("explanation status of an unknown/foreign/lost command is GENERIC unavailable"):
    val h = Harness()
    h.explainStore.statusView = None
    h.session.onExplainStatus(
      darkforest.wire.M4ClientFrame.ExplainStatus("cmd-m4-x")).unsafeRunSync()
    val frame = h.emitted.head.asInstanceOf[M4ServerFrame.ExplainResult]
    assertEquals(frame.outcome, darkforest.wire.M4ExplainOutcome.Unavailable)
    assertEquals(frame.state, None)
    assertEquals(frame.refusal, None)
    assertEquals(frame.report, None) // carries NOTHING else — no leak

  test("a ready explanation carries the bounded report; refusals stay closed"):
    val h = Harness()
    val report = darkforest.core.management.ExplanationReport(
      "synthetic summary", List("synthetic warning"),
      List(darkforest.core.management.ExplanationEvidence(
        darkforest.core.ingest.EventId("17"), "bounded synthetic excerpt")))
    h.explainStore.statusView =
      Some(explainView(ExplanationState.Ready, Some(report)))
    h.session.onExplainStatus(
      darkforest.wire.M4ClientFrame.ExplainStatus("cmd-m4-2")).unsafeRunSync()
    val ready = h.emitted.head.asInstanceOf[M4ServerFrame.ExplainResult]
    assertEquals(ready.state, Some(ExplanationState.Ready))
    assertEquals(ready.report.map(_.summary), Some("synthetic summary"))

    h.explainStore.requestReply = Some(ExplanationViewOrRefusal
      .Refused(ExplanationRefusal.NotAFailure, replayed = true))
    h.session.onExplain(explainFrame("cmd-m4-3")).unsafeRunSync()
    val refused = h.emitted.last.asInstanceOf[M4ServerFrame.ExplainResult]
    assertEquals(refused.outcome, darkforest.wire.M4ExplainOutcome.Refused)
    assertEquals(refused.refusal, Some(ExplanationRefusal.NotAFailure))
    assertEquals(refused.state, None)

  // ------------------------------------------------------------------ session limits

  test("myClaims stays available to an owner with Read even after the Manage grant is lost"):
    // The Manage switch/grant axis is INDEPENDENT of the Read axis: an owner who keeps Read
    // but lost Manage still sees their OWN active+archived claims (archived rows included);
    // only the manage axis degrades (capabilities announce granted=false; the store decides
    // per target — never a session-level blanket refusal that would hide the claims).
    var manageWorkspaces: Set[String] = Set("oak")
    val h = Harness(manageWorkspaces = () => manageWorkspaces)
    h.manageStore.claims = List(
      myClaimRow(),
      myClaimRow(ConversationId("conv-oak-second"), 0L,
        darkforest.core.MyClaimState.Archived))
    h.session.emitCapabilities.unsafeRunSync()
    assertEquals(h.emitted.head.asInstanceOf[M4ServerFrame.Capabilities]
      .capabilities.manageGranted, true)

    manageWorkspaces = Set.empty // the Manage grant is lost (Read remains)
    h.session.recheckManageAccess.unsafeRunSync() // purges the manage axis + notifies (normal close)
    assertEquals(h.terminated.get(), 1) // the browser folds/reconnects for fresh caps
    h.session.onMyClaims(darkforest.wire.M4ClientFrame
      .MyClaims(None, 10, None)).unsafeRunSync()
    // The Read axis is unaffected by the M4 scoped purge: the claims page still flows.
    val page = h.emitted.last.asInstanceOf[M4ServerFrame.Claims]
    assertEquals(page.claims.size, 2)
    assertEquals(page.claims.map(_.state).toSet, Set(
      darkforest.core.MyClaimState.Active, darkforest.core.MyClaimState.Archived))

  test("recheckManageAccess purges on a Manage-ONLY loss after an announced grant"):
    var manageWorkspaces: Set[String] = Set("oak")
    val h = Harness(manageWorkspaces = () => manageWorkspaces)
    h.session.emitCapabilities.unsafeRunSync() // grants announced: the hook becomes live
    val dropsBefore = h.drops.get()

    manageWorkspaces = Set.empty // Manage-only loss (invisible to M2's lostRead/lostWorkspace purge)
    h.session.recheckManageAccess.unsafeRunSync()
    assert(h.drops.get() > dropsBefore) // queued scoped frames dropped under the gate
    assertEquals(h.terminated.get(), 1) // normal-close notification (M3 R3 precedent)

    // The revoked entry guard now owns the socket: new manage commands NEVER reach the store
    // (even with a hypothetical regrant on this socket); the claims axis is untouched.
    h.manageStore.submitReply = Some(manageReply(results = List(acceptedResult(7L))))
    h.session.onManage(manageFrame()).unsafeRunSync()
    assertEquals(h.manageStore.submitCount.get(), 0)
    assertEquals(h.emitted.last,
      M4ServerFrame.Refused("cmd-m4-1", M4RejectionCode.Unavailable))

  test("recheckManageAccess is inert when Manage was never announced granted"):
    // Zero database work on every verified scope check for sockets without an announced
    // Manage grant (ordinary readers and healthy non-M4 sockets untouched).
    val h = Harness(manageWorkspaces = () => Set.empty)
    h.session.emitCapabilities.unsafeRunSync() // announces manageGranted = false
    val dropsBefore = h.drops.get()
    h.session.recheckManageAccess.unsafeRunSync()
    h.session.recheckManageAccess.unsafeRunSync()
    assertEquals(h.drops.get(), dropsBefore) // never purged: nothing was announced granted
    assertEquals(h.terminated.get(), 0) // and never notified

  test("losing ONE of several announced workspaces purges the manage axis and notifies"):
    // The announced set is tracked EXACTLY: losing one Read+Manage workspace while OTHERS
    // remain is a detectable loss (a Boolean any-workspace probe could NOT see it => stale
    // scoped results). Purge + normal-close notification fire; the manage axis never reopens.
    var manageWorkspaces: Set[String] = Set("oak", "maple")
    val h = Harness(manageWorkspaces = () => manageWorkspaces)
    h.session.emitCapabilities.unsafeRunSync()
    assertEquals(h.emitted.head.asInstanceOf[M4ServerFrame.Capabilities]
      .capabilities.manageGranted, true) // two workspaces announced

    manageWorkspaces = Set("maple") // oak's Manage grant is lost; maple still granted
    h.session.recheckManageAccess.unsafeRunSync()
    assert(h.drops.get() > 0) // queued scoped frames dropped under the gate
    assertEquals(h.terminated.get(), 1) // normal-close: the browser refreshes caps on reconnect

    h.manageStore.submitReply = Some(manageReply(results = List(acceptedResult(7L))))
    h.session.onManage(manageFrame()).unsafeRunSync()
    assertEquals(h.manageStore.submitCount.get(), 0) // the entry guard owns the socket now
    assertEquals(h.emitted.last,
      M4ServerFrame.Refused("cmd-m4-1", M4RejectionCode.Unavailable))

  test("myClaims never discloses a row in a newly unauthorized workspace"):
    // Post-store per-row re-authorization: the page is emitted ONLY while EVERY row's
    // workspace is inside the actor's CURRENT Read set. A row in a workspace the actor no
    // longer reads is never emitted; the loss is a full-scope loss => purge, silently.
    val h = Harness(
      readWorkspaces = () => Set("oak"),
    )
    h.manageStore.claims = List(
      myClaimRow(),
      myClaimRow(ConversationId("conv-maple-row"), 3L,
        darkforest.core.MyClaimState.Active,
        darkforest.core.WorkspaceId("maple")))
    h.session.onMyClaims(darkforest.wire.M4ClientFrame.MyClaims(None, 10, None))
      .unsafeRunSync()
    assertEquals(h.manageStore.myClaimsCount.get(), 1) // the store read DID run
    assertEquals(h.emitted, List[M4ServerFrame]()) // NOT silent-leaky: no Claims frame at all
    // The scope purge owns the socket from here: a further page is silent too.
    h.session.onMyClaims(darkforest.wire.M4ClientFrame.MyClaims(None, 10, None))
      .unsafeRunSync()
    assertEquals(h.manageStore.myClaimsCount.get(), 1) // no second store call, ever

  test("the per-connection in-flight cap refuses overflow WITHOUT a store call"):
    // The cap test holds ALL MaxInFlightCommands store calls open on the latch, so the
    // fixture needs that MANY db permits (the in-flight slot count is independent of the
    // permit count; the wait simply cannot observe MaxInFlightCommands store entries with
    // fewer permits).
    val h = Harness(dbPermits = M4Session.MaxInFlightCommands)
    val latch = new CountDownLatch(1)
    h.manageStore.submitLatch = Some(latch)
    h.manageStore.submitReply = Some(manageReply(results = List(acceptedResult(7L))))
    val program = for
      starts <- IO(List.tabulate(M4Session.MaxInFlightCommands)(_ =>
        h.session.onManage(manageFrame()).start))
      fibers <- starts.traverse(identity)
      _ <- waitUntil(h.manageStore.submitCount.get() == M4Session.MaxInFlightCommands)
      _ <- h.session.onManage(manageFrame("cmd-m4-overflow"))
      _ <- IO(latch.countDown())
      _ <- fibers.traverse_(_.join)
    yield ()
    program.unsafeRunSync()
    assertEquals(h.manageStore.submitCount.get(), M4Session.MaxInFlightCommands)
    assert(h.emitted.exists {
      case M4ServerFrame.Refused("cmd-m4-overflow", M4RejectionCode.Unavailable) => true
      case _ => false
    }, "the overflow command must answer the closed unavailable refusal")
