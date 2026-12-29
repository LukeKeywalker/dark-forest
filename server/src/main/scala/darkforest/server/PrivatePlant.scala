package darkforest.server

import darkforest.core.{
  ActorId, AuditEntry, Command, CommandId, CommandOutcome, ConversationId, ConversationState,
  Creation, CreationStore, CreationView, ForestId, ForestReadStore, HistoryCursor, HistoryEvent,
  HistoryPage, JournalEntry, NodeId, OutboxJob, Plant, PlantOutcome, Receipt, Reply, ResolveResult,
  RoutingStamp, RoutingUpdate, RoutingWatch, SettleOutcome, SettleReply, TreeNode, WindowPage,
  WindowRequest, WorkspaceId,
}
import darkforest.core.ingest.{
  EventId, IngestError, IngestEvent, IngestResult, IngestStore, ManagedRecord,
  NodeRecord => IngestNodeRecord,
}

/**
 * M9 PLANT OPT-IN support ([DF-M9-LIVE-CREATE], server lane) — INTERNAL wiring for the
 * sibling M9 entry point (darkforest/m9, package darkforest.server; M9Main owns the
 * plant worker bootstrap, the live canvas adapter and the PG session binding).
 *
 * SCOPE AND GUARANTEES:
 *  - `darkforest.server.PrivateMain` NEVER runs the plant family: [[PrivateConfig.fromEnv]]
 *    never produces [[PrivateMode.Plant]] and [[PrivateMain.allResources]] REFUSES it
 *    (fail closed) even if a plant config is copied/constructed directly. This file adds
 *    no environment surface, no credentials and no live path.
 *  - [[PrivatePlantFence]] is the plant-mode store fence for the M9 entry: reads and the
 *    ENTIRE [[CreationStore]] surface delegate UNTOUCHED to the underlying store (the
 *    storage lane's real authority — plant authorization, refusal receipts, the shared
 *    command-key space, the dispatch grant recheck, the settle CAS and the
 *    [[darkforest.core.CreationAutoClaim]] exclusive auto-claim of the original requester
 *    are never re-decided, re-ordered or suppressed here).
 *  - Writes: ONLY exact canonical canvas claim/release commands are delegated to
 *    `readUnderlying.submit` with NORMAL authorization (the store rechecks grants,
 *    lifecycle and idempotency); every other write is refused. The legacy flat
 *    direct-conversation paths (`lookup`/`history`) are restricted like M8 D4; ingest
 *    delegates ONLY to the injected optional [[IngestStore]] (the M9 entry supplies its
 *    own metadata-only guard); the fixture-only topology hooks are refused; no
 *    Management/Explanation algebra exists here.
 *  - M8 `readonly`, `shadow`, `serve`, the demo and every frozen M1–M4 route are
 *    UNCHANGED by this file.
 */

/** Closed-message refusal for the plant family in [[PrivateMain]] (the message is a FIXED
 *  constant — it never carries environment detail, payloads or identifiers). */
final class PrivatePlantError(message: String) extends RuntimeException(message)

object PrivatePlantError:
  /** Plant mode reached the non-M9 private entry point (even via a copied config). */
  val Refused: String =
    "the plant family is internal wiring for the M9 entry point (darkforest/m9); " +
    "this runtime refuses it"

/**
 * The plant-mode store fence for the M9 entry point — placed AT THE ACTUAL STORE
 * BOUNDARY, same discipline as [[PrivateStoreFence]]:
 *
 *  - DELEGATES every durable read (`receipt`, `audit`, `journal`, `head` and the whole
 *    [[ForestReadStore]] read surface incl. window/coverage/rich-history/journal/routing),
 *  - RESTRICTS the legacy flat direct-conversation paths (`lookup`/`history`) like M8 D4
 *    (the old M1 flat surface must NEVER leak orphan/descendant information; the M2 read
 *    surface is the authorized read path),
 *  - DELEGATES `submit` ONLY for exact CANONICAL canvas claim/release commands (target
 *    conversation id is exactly `canvas:<canonical uuid>`) to `readUnderlying.submit`
 *    with NORMAL authorization — the store rechecks grants, lifecycle and idempotency;
 *    every other write gets the closed `Reply.Unavailable` answer with ZERO durable
 *    effect (the creator's claim authority is the store's auto-claim folded into the
 *    confirmation transaction, never a synthetic submit),
 *  - DELEGATES `accept` (ingest) ONLY to the injected optional [[IngestStore]] (absent =>
 *    the retryable `UnavailableScope`); the ingest READ hooks delegate to the same
 *    injection. No general ingest or management surface is introduced here,
 *  - DELEGATES the ENTIRE [[CreationStore]] surface untouched (plant/status/reconcile/
 *    takeWork/abandoned/plantChoices/settle),
 *  - REFUSES the fixture-only topology hooks (`addNode`/`removeNode`/`updateSeverity`) —
 *    defense in depth; no server production path calls them,
 *  - does NOT implement `ManagementStore` or `ExplanationStore`: the M4 family can never
 *    be negotiated, announced or dispatched on this fence (the WsSession router treats
 *    their frames as protocol violations).
 *
 * `close()` is a deliberate no-op: the fence never OWNS the wrapped store — the bootstrap
 * Resource finalizer closes it exactly once (single-owner semantics preserved).
 */
final class PrivatePlantFence(
    readUnderlying: ForestReadStore,
    ingest: Option[IngestStore],
    creation: CreationStore,
) extends ForestReadStore with IngestStore with CreationStore:

  // ---- ForestStore reads: the legacy FLAT direct-conversation paths are RESTRICTED
  //      like M8 D4 (the M2 read surface below is the authorized read path) ----

  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState] =
    None // M8 D4 discipline: the legacy flat path never discloses in the plant runtime

  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt] =
    readUnderlying.receipt(actor, commandId)

  def audit(forestId: ForestId): List[AuditEntry] = readUnderlying.audit(forestId)

  def journal(forestId: ForestId): List[JournalEntry] = readUnderlying.journal(forestId)

  def head(forestId: ForestId): Long = readUnderlying.head(forestId)

  def history(actor: ActorId, conversationId: ConversationId,
              limit: Int): Option[List[HistoryEvent]] =
    None // M8 D4 discipline: the legacy flat path never discloses in the plant runtime

  // ---- ForestStore write boundary: ONLY exact canonical canvas claims/releases delegate ----

  /**
   * The target must be EXACTLY the canonical conversation id of a creation
   * (`canvas:<canonical lowercase uuid>` — nothing else: no prefixes/suffixes, no foreign
   * ids). Delegated commands keep NORMAL authorization: the wrapped store rechecks grants,
   * lifecycle and idempotency under its own transaction. Everything else is the closed
   * `Unavailable` refusal with ZERO durable effect (no receipt, no audit, no journal, no
   * state; a different mode/entry can still use the commandId).
   */
  def submit(command: Command): CommandOutcome =
    if isCanonicalCanvasTarget(command.conversationId) then readUnderlying.submit(command)
    else
      CommandOutcome(
        reply = Reply.Unavailable,
        commandId = command.commandId,
        replayed = false,
        revision = -1L,
      )

  /** EXACT canonical shape: `canvas:` prefix + a canonical lowercase UUID suffix, nothing
   *  more (the same definition [[Creation.validateUuid]] uses — creation and this gate
   *  can never drift). */
  private def isCanonicalCanvasTarget(conversationId: ConversationId): Boolean =
    val value = conversationId.value
    value.startsWith(Creation.CanonicalPrefix) &&
      darkforest.core.ingest.Validate.isCanonicalUuid(
        value.drop(Creation.CanonicalPrefixLength))

  // ---- ForestReadStore read surface (delegate; overrides kept so the wrapped store's
  //      exact behavior is preserved) ----

  def window(actor: ActorId, forestId: ForestId,
             request: WindowRequest): WindowPage =
    readUnderlying.window(actor, forestId, request)

  override def windowWithCoverage(actor: ActorId, forestId: ForestId,
                                  request: WindowRequest, afterHead: Long): WindowPage =
    readUnderlying.windowWithCoverage(actor, forestId, request, afterHead)

  def resolve(actor: ActorId, forestId: ForestId,
              nodeId: NodeId): ResolveResult =
    readUnderlying.resolve(actor, forestId, nodeId)

  def readHistory(actor: ActorId, forestId: ForestId, nodeId: NodeId,
                  cursor: Option[HistoryCursor], limit: Int): HistoryPage =
    readUnderlying.readHistory(actor, forestId, nodeId, cursor, limit)

  override def readRichHistory(actor: ActorId, forestId: ForestId, nodeId: NodeId,
                               cursor: Option[HistoryCursor], limit: Int): HistoryPage =
    readUnderlying.readRichHistory(actor, forestId, nodeId, cursor, limit)

  def journalCoverage(forestId: ForestId): Long = readUnderlying.journalCoverage(forestId)

  def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry] =
    readUnderlying.journalSince(forestId, afterSeq, limit)

  def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean =
    readUnderlying.awaitJournalChange(forestId, atLeastSeq, timeoutMillis)

  def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean =
    readUnderlying.covers(forestId, afterHead, throughHead)

  override def journalRange(forestId: ForestId, afterHead: Long, throughHead: Long)
      : Option[List[JournalEntry]] =
    readUnderlying.journalRange(forestId, afterHead, throughHead)

  override def routingSample(forestId: ForestId): (Long, Long, Option[RoutingStamp]) =
    readUnderlying.routingSample(forestId)

  override def routingUpdate(forestId: ForestId, previousHead: Long, suffixHeads: Int)
      : Option[RoutingUpdate] =
    readUnderlying.routingUpdate(forestId, previousHead, suffixHeads)

  override def openRoutingWatch(forestId: ForestId): RoutingWatch =
    readUnderlying.openRoutingWatch(forestId)

  // ---- CreationStore surface: DELEGATE UNTOUCHED (the storage lane's real authority) ----

  def plant(p: Plant, uuid: String, nowMillis: Long): PlantOutcome =
    creation.plant(p, uuid, nowMillis)

  def status(actor: ActorId, forestId: ForestId, commandId: CommandId): Option[CreationView] =
    creation.status(actor, forestId, commandId)

  def reconcile(forestId: ForestId, uuid: String): Option[CreationView] =
    creation.reconcile(forestId, uuid)

  def takeWork(forestId: ForestId, limit: Int, nowMillis: Long): List[OutboxJob] =
    creation.takeWork(forestId, limit, nowMillis)

  def abandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int): List[OutboxJob] =
    creation.abandoned(forestId, dispatchedThroughMillis, limit)

  def plantChoices(actor: ActorId, forestId: ForestId): List[(WorkspaceId, String)] =
    creation.plantChoices(actor, forestId)

  def settle(
      forestId: ForestId,
      uuid: String,
      expectedAttempt: Long,
      outcome: SettleOutcome,
      nowMillis: Long,
  ): SettleReply =
    creation.settle(forestId, uuid, expectedAttempt, outcome, nowMillis)

  // ---- fixture-only topology hooks: refused in the plant runtime (defense in depth) ----

  def addNode(node: TreeNode, events: List[HistoryEvent] = Nil): Unit =
    throw new PrivateWriteRefused("the plant runtime never mutates topology directly (addNode)")

  def removeNode(nodeId: NodeId): Int =
    throw new PrivateWriteRefused("the plant runtime never mutates topology directly (removeNode)")

  def updateSeverity(nodeId: NodeId, severity: Long): Unit =
    throw new PrivateWriteRefused("the plant runtime never mutates topology directly (updateSeverity)")

  // ---- ingest boundary: delegate ONLY to the injected optional store (the M9 entry
  //      supplies its own metadata-only guard); reads delegate to the same injection ----

  def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
    ingest match
      case Some(store) => store.accept(forestId, batch)
      case None        => Left(IngestError.UnavailableScope)

  def ingestEvent(forestId: ForestId, id: EventId): Option[IngestEvent] =
    ingest.flatMap(_.ingestEvent(forestId, id))

  def ingestNode(forestId: ForestId, node: NodeId): Option[IngestNodeRecord] =
    ingest.flatMap(_.ingestNode(forestId, node))

  def ingestManaged(forestId: ForestId, conversation: ConversationId)
      : Option[ManagedRecord] =
    ingest.flatMap(_.ingestManaged(forestId, conversation))

  /** No-op: the fence never owns the wrapped store (the bootstrap Resource owns closure). */
  override def close(): Unit = ()