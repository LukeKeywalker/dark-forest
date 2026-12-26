package darkforest.server

import cats.effect.IO
import darkforest.core.*
import darkforest.memory.MemoryStore

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/**
 * THIN server-side harness wrapper (M3-H-R1): ALL behavior is the REAL
 * [[darkforest.memory.MemoryStore]] — the fully-tested reference interpreter implementing
 * [[ForestReadStore]], [[CreationStore]] and the ingest store. NO shadow store, NO simulation
 * of creation/outbox/status behavior: plant/status/reconcile/takeWork/abandoned/plantChoices/
 * settle, the shared `(forest, actor, commandId)` key space, refusal receipts, replay
 * discipline, grant rechecks and the exactly-once confirmation (conversation + Root + audit +
 * journal/head + wake) are the REAL store's — the same code F/B test in `MemoryCreationSpec`.
 *
 * The wrapper adds ONLY what a server harness cannot get from the store itself:
 *  - call counters (plant/status/submit) for the lazy-gate inertness assertions;
 *  - the two-axis revocation hook: the REAL store's grant axis (`revokeGrant` on Read and
 *    Plant) AND the harness READS axis ([[M2TestForest]], which serves the server's
 *    [[ForestReads]] seam — welcome scope + revalidation — exactly the role M2 specs give it)
 *    so one call drives the M2 purge announcement and the creation-side refusal together;
 *  - a bounded plant-REPLY hold seam (signal + latch, NO arbitrary sleeps) so a test can
 *    straddle a live revocation with an in-flight creation reply;
 *  - `lastPlantUuid`: the reservation UUID the store wrapper last saw (server-minted), so a
 *    leak assertion can check the EXACT scoped id instead of a generic pattern.
 *
 * Synthetic fixtures only (the store's own defaults); actual DB e2e is a separate slot.
 */
final class M3TestForest(
    val store: MemoryStore = new MemoryStore(plantConfig = M3TestForest.plantConfig),
    val reads: M2TestForest = new M2TestForest(),
) extends ForestReadStore with CreationStore:

  // ------------------------------------------------------------------ harness counters

  val plantCalls: AtomicInteger = new AtomicInteger(0)
  val statusCalls: AtomicInteger = new AtomicInteger(0)
  val submitCalls: AtomicInteger = new AtomicInteger(0)

  /** The LAST server-minted reservation uuid seen by [[plant]] (leak assertions). */
  val lastPlantUuid: AtomicReference[String] = new AtomicReference("")

  /** R6 injected-probe seam: when set, [[plantChoices]] THROWS — the post-store access probe
   *  then FAILS CLOSED (sanitized class logging, no payload). Tests set it AFTER the hello
   *  handshake (choices are announced first) and clear it in the finally block. */
  val failPlantChoices: java.util.concurrent.atomic.AtomicBoolean =
    new java.util.concurrent.atomic.AtomicBoolean(false)

  // ------------------------------------------------------------------ revocation hook

  /**
   * Live revocation of one actor's creation axis in one workspace: drops Read AND Plant on
   * the REAL store (plant/status then refuse — the store re-authorizes per call) AND drops
   * the harness READS-axis Read grant (the M2 revalidation announces `accessRevoked`).
   */
  def revoke(actor: ActorId, workspace: WorkspaceId): Unit =
    store.revokeGrant(actor, workspace, StoreGrant.Read)
    store.revokeGrant(actor, workspace, StoreGrant.Plant)
    reads.revokeRead(actor, workspace)

  /**
   * Plant-grant-ONLY revocation (M3-H-R2 test): the store axis AND the harness READS axis
   * lose Plant (Read stays). M2's lostRead/lostWorkspace purge stays SILENT (unrelated M2
   * untouched) — only the negotiated M3 scope hook ([[M3Session.recheckAccess]], fired on a
   * verified M2 scope change) can purge scoped creation state promptly.
   */
  def revokePlantOnly(actor: ActorId, workspace: WorkspaceId): Unit =
    store.revokeGrant(actor, workspace, StoreGrant.Plant)
    reads.revokeGrant(actor, workspace, StoreGrant.Plant)

  // ------------------------------------------------------------------ plant hold seam (R1)

  private val plantHold = new AtomicReference[(CountDownLatch, CountDownLatch)](null)

  /**
   * Arm the hold: the NEXT [[plant]] call commits the reservation in the REAL store, signals
   * `held`, then BLOCKS until `release` is counted down — the reply straddles whatever the
   * test does in between (a live revocation, in particular). Bounded: a forgotten release
   * unblocks after [[HoldBoundSeconds]] (the test's `finally` always releases).
   */
  def holdPlantReply(): (CountDownLatch, CountDownLatch) =
    val held = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    plantHold.set((held, release))
    (held, release)

  def clearPlantHold(): Unit = plantHold.set(null)

  private object HoldBoundSeconds:
    val value: Long = 10L

  // ------------------------------------------------------------------ ForestStore (M1) delegation

  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState] =
    store.lookup(actor, conversationId)

  def submit(command: Command): CommandOutcome =
    submitCalls.incrementAndGet()
    store.submit(command)

  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt] =
    store.receipt(actor, commandId)

  def audit(forestId: ForestId): List[AuditEntry] = store.audit(forestId)

  def journal(forestId: ForestId): List[JournalEntry] = store.journal(forestId)

  def head(forestId: ForestId): Long = store.head(forestId)

  def history(actor: ActorId, conversationId: ConversationId, limit: Int)
      : Option[List[HistoryEvent]] =
    store.history(actor, conversationId, limit)

  def close(): Unit = store.close()

  // ------------------------------------------------------------------ ForestReadStore (M2) delegation

  def window(actor: ActorId, forestId: ForestId, request: WindowRequest): WindowPage =
    store.window(actor, forestId, request)

  override def windowWithCoverage(
      actor: ActorId,
      forestId: ForestId,
      request: WindowRequest,
      afterHead: Long,
  ): WindowPage =
    store.windowWithCoverage(actor, forestId, request, afterHead)

  def resolve(actor: ActorId, forestId: ForestId, nodeId: NodeId): ResolveResult =
    store.resolve(actor, forestId, nodeId)

  def readHistory(
      actor: ActorId,
      forestId: ForestId,
      nodeId: NodeId,
      cursor: Option[HistoryCursor],
      limit: Int,
  ): HistoryPage =
    store.readHistory(actor, forestId, nodeId, cursor, limit)

  def journalCoverage(forestId: ForestId): Long = store.journalCoverage(forestId)

  def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry] =
    store.journalSince(forestId, afterSeq, limit)

  def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean =
    store.awaitJournalChange(forestId, atLeastSeq, timeoutMillis)

  def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean =
    store.covers(forestId, afterHead, throughHead)

  override def journalRange(
      forestId: ForestId,
      afterHead: Long,
      throughHead: Long,
  ): Option[List[JournalEntry]] =
    store.journalRange(forestId, afterHead, throughHead)

  override def routingSample(forestId: ForestId): (Long, Long, Option[RoutingStamp]) =
    store.routingSample(forestId)

  override def routingUpdate(
      forestId: ForestId,
      previousHead: Long,
      suffixHeads: Int,
  ): Option[RoutingUpdate] =
    store.routingUpdate(forestId, previousHead, suffixHeads)

  // ------------------------------------------------------------------ topology hook delegation
  // (ForestReadStore's synthetic-fixture write hooks — the REAL store journals + advances head)

  def addNode(node: TreeNode, events: List[HistoryEvent] = Nil): Unit =
    store.addNode(node, events)

  def removeNode(nodeId: NodeId): Int = store.removeNode(nodeId)

  def updateSeverity(nodeId: NodeId, severity: Long): Unit =
    store.updateSeverity(nodeId, severity)

  // ------------------------------------------------------------------ CreationStore delegation

  def plant(p: Plant, uuid: String, nowMillis: Long): PlantOutcome =
    plantCalls.incrementAndGet()
    lastPlantUuid.set(uuid)
    val outcome = store.plant(p, uuid, nowMillis)
    val hold = plantHold.get()
    if hold != null then
      // The reservation is COMMITTED in the real store; hold the REPLY so the test can
      // straddle a live revocation (signal + latch — no arbitrary sleeps, bounded wait).
      hold._1.countDown()
      hold._2.await(HoldBoundSeconds.value, TimeUnit.SECONDS)
    outcome

  def status(actor: ActorId, forestId: ForestId, commandId: CommandId): Option[CreationView] =
    statusCalls.incrementAndGet()
    store.status(actor, forestId, commandId)

  def reconcile(forestId: ForestId, uuid: String): Option[CreationView] =
    store.reconcile(forestId, uuid)

  def takeWork(forestId: ForestId, limit: Int, nowMillis: Long): List[OutboxJob] =
    store.takeWork(forestId, limit, nowMillis)

  def abandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int)
      : List[OutboxJob] =
    store.abandoned(forestId, dispatchedThroughMillis, limit)

  def plantChoices(actor: ActorId, forestId: ForestId): List[(WorkspaceId, String)] =
    if failPlantChoices.get() then
      throw new RuntimeException("injected plantChoices probe failure (R6 seam)")
    else store.plantChoices(actor, forestId)

  def settle(
      forestId: ForestId,
      uuid: String,
      expectedAttempt: Long,
      outcome: SettleOutcome,
      nowMillis: Long,
  ): SettleReply =
    store.settle(forestId, uuid, expectedAttempt, outcome, nowMillis)

object M3TestForest:
  /**
   * Plant config for the harness store (M3-H-R4): the synthetic defaults PLUS an oak
   * `gardener` PROFILE grant for rae, so the refusal-receipt test can prove that a FULLY
   * granted reader's REFUSED command still refuses (the refusal binds the exact input
   * forever) while a FRESH command plants (the refusal is per-command, not a lockout).
   * INERT for every earlier M3 test: rae has NO Plant MEMBERSHIP, so her choice set stays
   * `[]` and her denials stay authorization-driven (plantAllowed fails on the Plant grant
   * regardless of the profile grant); ana/ben are unchanged.
   */
  private val plantConfig: CreationConfig = CreationConfig(
    CreationConfig.Synthetic.registeredWorkspaces,
    CreationConfig.Synthetic.registeredProfiles,
    CreationConfig.Synthetic.profileGrants +
      (SyntheticSeed.rae -> Map(SyntheticSeed.oak -> Set("gardener"))),
  )
