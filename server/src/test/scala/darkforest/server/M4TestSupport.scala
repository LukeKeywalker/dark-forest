package darkforest.server

import cats.effect.IO
import darkforest.core.{
  ActorId,
  CommandId,
  ConversationId,
  ForestId,
  ManageAction,
  ManageJob,
  ManageJobState,
  ManageOutcome,
  ManageReply,
  ManageRequest,
  ManageResult,
  ManageSettleOutcome,
  ManageSettleReply,
  ManageTarget,
  ManagementStore,
  MyClaim,
  MyClaimState,
}
import darkforest.core.management.{
  DiagnosticKind,
  ExplanationDiagnostic,
  ExplanationJob,
  ExplanationRefusal,
  ExplanationReport,
  ExplanationSettleOutcome,
  ExplanationSettleReply,
  ExplanationState,
  ExplanationStore,
  ExplanationView,
  ExplanationViewOrRefusal,
}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/**
 * M4 DRAFT test fixtures (server/m4-contract.md §8): deterministic SYNTHETIC fakes for the
 * two store algebras and the two worker adapters. No network, no real actions, no services —
 * everything is scripted in-process and every wait in the specs is bounded. Mirrors the
 * `WorkerTestCreationStore` discipline of [[CreationWorkerSpec]] (the `server` module does
 * not depend on `memory`; a coordinator-approved wiring would allow re-running the SAME
 * scenarios against the real interpreters later).
 */
object M4TestSupport:

  val Forest: ForestId = ForestId("forest-m4-draft")
  val Ana: ActorId = ActorId("ana")
  val Ben: ActorId = ActorId("ben")
  val Conv: ConversationId = ConversationId("conv-oak-target")
  val Conv2: ConversationId = ConversationId("conv-oak-second")

  // ------------------------------------------------------------------ management fake

  /** Scripted [[ManagementStore]] fake: canned replies, injectable errors/latches and
   *  numeric call counters (test evidence without endpoints). */
  final class FakeManagementStore extends ManagementStore:
    val submitCount = AtomicInteger(0)
    val receiptCount = AtomicInteger(0)
    val myClaimsCount = AtomicInteger(0)
    val takeCount = AtomicInteger(0)
    val abandonedCount = AtomicInteger(0)
    val settleCount = AtomicInteger(0)

    var submitReply: Option[ManageReply] = None
    var submitError: Option[Throwable] = None
    var submitLatch: Option[CountDownLatch] = None
    var receiptReply: Option[ManageReply] = None
    var claims: List[MyClaim] = Nil
    var takeBatch: List[ManageJob] = Nil
    var abandonedBatch: List[ManageJob] = Nil
    var settleReply: ManageSettleReply = ManageSettleReply.Applied(ManageAction.Archive)
    val lastSettleOutcome = new AtomicReference[Option[ManageSettleOutcome]](None)
    val lastSettleAttempt = new AtomicReference[Option[Long]](None)

    def submitManage(request: ManageRequest, nowMillis: Long): ManageReply =
      submitCount.incrementAndGet()
      submitLatch.foreach(_.await())
      submitError.foreach(err => throw err)
      submitReply.getOrElse(
        throw IllegalStateException("no scripted submitManage reply"))

    def manageReceipt(actor: ActorId, forestId: ForestId, commandId: CommandId)
        : Option[ManageReply] =
      receiptCount.incrementAndGet()
      receiptReply

    def myClaims(actor: ActorId, forestId: ForestId,
        afterConversationId: Option[ConversationId], limit: Int): List[MyClaim] =
      myClaimsCount.incrementAndGet()
      claims

    def takeManageWork(forestId: ForestId, limit: Int, nowMillis: Long): List[ManageJob] =
      takeCount.incrementAndGet()
      takeBatch

    def manageAbandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int)
        : List[ManageJob] =
      abandonedCount.incrementAndGet()
      abandonedBatch

    def settleManage(
        forestId: ForestId,
        actor: ActorId,
        commandId: CommandId,
        conversationId: ConversationId,
        expectedAttempt: Long,
        outcome: ManageSettleOutcome,
        nowMillis: Long,
    ): ManageSettleReply =
      settleCount.incrementAndGet()
      lastSettleOutcome.set(Some(outcome))
      lastSettleAttempt.set(Some(expectedAttempt))
      settleReply

    override def close(): Unit = ()

  // ------------------------------------------------------------------ explanation fake

  /** Scripted [[ExplanationStore]] fake (same discipline as above). */
  final class FakeExplanationStore extends ExplanationStore:
    val requestCount = AtomicInteger(0)
    val statusCount = AtomicInteger(0)
    val takeCount = AtomicInteger(0)
    val abandonedCount = AtomicInteger(0)
    val settleCount = AtomicInteger(0)

    var requestReply: Option[ExplanationViewOrRefusal] = None
    var requestError: Option[Throwable] = None
    var statusView: Option[ExplanationView] = None
    var takeBatch: List[ExplanationJob] = Nil
    var abandonedBatch: List[ExplanationJob] = Nil
    var settleReply: ExplanationSettleReply =
      ExplanationSettleReply.Settled(ExplanationState.Ready)
    val lastSettleOutcome = new AtomicReference[Option[ExplanationSettleOutcome]](None)

    def requestExplanation(
        request: darkforest.core.management.ExplanationRequest,
        nowMillis: Long,
    ): ExplanationViewOrRefusal =
      requestCount.incrementAndGet()
      requestError.foreach(err => throw err)
      requestReply.getOrElse(
        throw IllegalStateException("no scripted requestExplanation reply"))

    def explanationStatus(actor: ActorId, forestId: ForestId, commandId: CommandId)
        : Option[ExplanationView] =
      statusCount.incrementAndGet()
      statusView

    def takeExplanationWork(forestId: ForestId, limit: Int, nowMillis: Long)
        : List[ExplanationJob] =
      takeCount.incrementAndGet()
      takeBatch

    def explanationAbandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int)
        : List[ExplanationJob] =
      abandonedCount.incrementAndGet()
      abandonedBatch

    def settleExplanation(
        forestId: ForestId,
        actor: ActorId,
        commandId: CommandId,
        expectedAttempt: Long,
        outcome: ExplanationSettleOutcome,
        nowMillis: Long,
    ): ExplanationSettleReply =
      settleCount.incrementAndGet()
      lastSettleOutcome.set(Some(outcome))
      settleReply

    override def close(): Unit = ()

  // ------------------------------------------------------------------ synthetic adapters

  /** Scripted deterministic management adapter (call counts + scripted replies). */
  final class ScriptedManageAdapter(
      replies: ConcurrentLinkedQueue[M4Worker.SyntheticManageEffectReply],
      lookupReply: M4Worker.SyntheticManageLookup = M4Worker.SyntheticManageLookup.Found,
  ) extends M4Worker.SyntheticManageAdapter:
    val effectCalls = AtomicInteger(0)
    val lookupCalls = AtomicInteger(0)
    val lastJob = new AtomicReference[Option[ManageJob]](None)

    def applyEffect(job: ManageJob): IO[M4Worker.SyntheticManageEffectReply] = IO {
      effectCalls.incrementAndGet()
      lastJob.set(Some(job))
      val reply = replies.poll()
      if reply == null then M4Worker.SyntheticManageEffectReply.Applied else reply
    }

    def lookup(conversationId: String): IO[M4Worker.SyntheticManageLookup] = IO {
      lookupCalls.incrementAndGet()
      lookupReply
    }

  /** Scripted deterministic explanation adapter: captures the job (asserting the worker
   *  feeds ONLY the safe closed diagnostic) and replies from the script. */
  final class ScriptedExplanationAdapter(
      replies: ConcurrentLinkedQueue[ExplanationSettleOutcome],
  ) extends M4Worker.SyntheticExplanationAdapter:
    val effectCalls = AtomicInteger(0)
    val lastJob = new AtomicReference[Option[ExplanationJob]](None)
    var failWith: Option[Throwable] = None

    def explain(job: ExplanationJob): IO[ExplanationSettleOutcome] = IO {
      effectCalls.incrementAndGet()
      lastJob.set(Some(job))
      failWith.foreach(err => throw err)
      val reply = replies.poll()
      if reply == null then readyReport() else reply
    }

  /** Seed a synthetic scripted-reply queue from a Scala list: the java.util queue
   *  constructor takes no Scala collection. Test fixture only — SYNTHETIC replies. */
  def scriptedQueue[A](items: List[A]): ConcurrentLinkedQueue[A] =
    val q = new ConcurrentLinkedQueue[A]()
    items.foreach(q.add)
    q

  // ------------------------------------------------------------------ fixtures

  def manageJob(
      conversationId: ConversationId = Conv,
      actor: ActorId = Ana,
      commandId: String = "cmd-m4-1",
      attempt: Long = 1L,
      action: ManageAction = ManageAction.Archive,
  ): ManageJob =
    ManageJob(
      forestId = Forest,
      conversationId = conversationId,
      actor = actor,
      action = action,
      commandId = CommandId(commandId),
      observedRev = 7L,
      state = ManageJobState.Dispatched,
      attempt = attempt,
      queuedAt = 1000L,
      dispatchedAt = Some(2000L),
      reason = None,
    )

  def explanationJob(
      commandId: String = "cmd-m4-2",
      attempt: Long = 1L,
  ): ExplanationJob =
    ExplanationJob(
      forestId = Forest,
      commandId = CommandId(commandId),
      conversationId = Conv,
      nodeId = darkforest.core.NodeId("session:7c1f"),
      eventSeq = darkforest.core.ingest.EventId("17"),
      requestedBy = Ana,
      attempt = attempt,
      createdAt = 1000L,
      dispatchedAt = Some(2000L),
      diagnostic = ExplanationDiagnostic(
        kind = DiagnosticKind.ToolError,
        activity = Some("synthetic activity"),
        state = Some("synthetic state"),
        step = Some("step-3"),
        operation = Some("synthetic operation"),
        phase = Some("synthetic phase"),
      ),
    )

  def explainView(
      state: ExplanationState = ExplanationState.Pending,
      report: Option[ExplanationReport] = None,
      commandId: String = "cmd-m4-2",
  ): ExplanationView =
    ExplanationView(
      forestId = Forest,
      commandId = CommandId(commandId),
      conversationId = Conv,
      nodeId = darkforest.core.NodeId("session:7c1f"),
      eventSeq = darkforest.core.ingest.EventId("17"),
      requestedBy = Ana,
      state = state,
      createdAt = 1000L,
      updatedAt = 2000L,
      attempt = 1L,
      reason = None,
      report = report,
    )

  def readyReport(): ExplanationSettleOutcome =
    ExplanationSettleOutcome.Ready(ExplanationReport(
      summary = "synthetic summary",
      warnings = List("synthetic warning"),
      evidence = List(darkforest.core.management.ExplanationEvidence(
        darkforest.core.ingest.EventId("17"), "bounded synthetic excerpt")),
    ))

  def manageReply(
      commandId: String = "cmd-m4-1",
      action: ManageAction = ManageAction.Archive,
      replayed: Boolean = false,
      results: List[ManageResult] = Nil,
  ): ManageReply =
    ManageReply(CommandId(commandId), action, replayed, results)

  def acceptedResult(rev: Long): ManageResult =
    ManageResult(ManageTarget(Conv, rev), ManageOutcome.Accepted(rev),
      Some(ManageJobState.Queued))

  def conflictResult(rev: Long): ManageResult =
    ManageResult(ManageTarget(Conv2, rev), ManageOutcome.Conflict(rev), None)

  def myClaimRow(
      conversationId: ConversationId = Conv,
      rev: Long = 7L,
      state: MyClaimState = MyClaimState.Active,
      workspaceId: darkforest.core.WorkspaceId = darkforest.core.WorkspaceId("oak"),
  ): MyClaim =
    MyClaim(conversationId, workspaceId, Ana, rev, state)
