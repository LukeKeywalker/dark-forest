package darkforest.memory

import darkforest.core.*
import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable

/**
 * The deterministic reference interpreter (rewrite plan §1: "Small, deterministic reference
 * implementation"). Implements [[ForestStore]] over in-memory state, calling the same shared
 * [[Policy.eligibility]] and [[Decision.decide]] as the PostgreSQL interpreter, so conformance
 * compares like-for-like.
 *
 * Atomicity: every public operation runs under a single lock, and `submit` reserves the receipt,
 * applies the decision, and appends audit/journal/head together — the in-memory analogue of the
 * PostgreSQL transaction. There are no leases and no clocks: a claim persists until released.
 */
class MemoryStore(
    initialConversations: List[ConversationState] = SyntheticSeed.conversations,
    initialMemberships: List[Membership] = SyntheticSeed.memberships,
    initialHistory: Map[ConversationId, List[HistoryEvent]] = MemoryStore.defaultHistory,
) extends ForestStore:

  private val lock = ReentrantLock()

  private val conversations: mutable.Map[ConversationId, ConversationState] =
    mutable.Map.from(initialConversations.map(c => c.id -> c))
  private val memberships: mutable.Buffer[Membership] = mutable.Buffer.from(initialMemberships)
  private val historyMap: mutable.Map[ConversationId, List[HistoryEvent]] =
    mutable.Map.from(initialHistory)
  // Idempotency receipts keyed by (forest, actor, commandId); the target conversation is stored
  // alongside so an independent receipt lookup can re-authorise against CURRENT access.
  private val receipts: mutable.Map[(ForestId, ActorId, CommandId), (Receipt, ConversationId)] = mutable.Map.empty
  private val auditLog: mutable.Buffer[AuditEntry] = mutable.Buffer.empty
  private val journalLog: mutable.Buffer[JournalEntry] = mutable.Buffer.empty
  private val heads: mutable.Map[ForestId, Long] = mutable.Map.empty
  private var auditSeq: Long = 0L
  private var journalSeq: Long = 0L

  private def membershipFor(
      actor: ActorId,
      conversationId: ConversationId,
  ): Option[Membership] =
    conversations.get(conversationId).flatMap { state =>
      // M1 is single-forest per store instance; match the actor's membership in the row's workspace.
      memberships.find(m => m.actor == actor && m.workspaceId == state.workspaceId)
    }

  private def ownerOf(state: ConversationState): Option[ActorId] = state.ownership match
    case Ownership.Owned(by) => Some(by)
    case Ownership.Unowned   => None

  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState] =
    lock.lock()
    try
      conversations.get(conversationId).filter { state =>
        !state.hidden &&
        membershipFor(actor, conversationId).exists(_.grants.contains(StoreGrant.Read))
      }
    finally lock.unlock()

  def submit(command: Command): CommandOutcome =
    lock.lock()
    try
      val fingerprint = Command.inputFingerprint(command)
      val key = (command.forestId, command.actor, command.commandId)
      receipts.get(key) match
        case Some((receipt, _)) =>
          if receipt.inputHash != fingerprint then throw new CommandIdReuse(command.commandId)
          // Identical input: re-check access, then replay the recorded outcome without re-applying.
          val current = conversations.get(command.conversationId)
          val stillAuthorized =
            current.exists(s => !s.hidden) &&
              membershipFor(command.actor, command.conversationId)
                .exists(_.grants.contains(StoreGrant.Read))
          if !stillAuthorized then
            // Access was lost (hidden / membership revoked): replay Unavailable and never leak the revision.
            CommandOutcome(Reply.Unavailable, command.commandId, replayed = true, revision = -1L)
          else
            CommandOutcome(Receipt.toReply(receipt), command.commandId, replayed = true,
              revision = receipt.observedRev)
        case None =>
          conversations.get(command.conversationId) match
            case None =>
              // Missing conversation: record Unavailable so a replay stays consistent.
              receipts(key) = (Receipt.from(command.commandId, fingerprint, Reply.Unavailable), command.conversationId)
              CommandOutcome(Reply.Unavailable, command.commandId, replayed = false, revision = -1L)
            case Some(before) =>
              val eligibility = Policy.eligibility(before, membershipFor(command.actor, command.conversationId), command.intent)
              val reply = Decision.decide(before, command.actor, eligibility, command.intent)
              val effect = Decision.effect(reply)
              val (stored, revAfter) = effect match
                case Effect.NoChange =>
                  (before, before.claimRev)
                case Effect.TakeOwnership(rev) =>
                  val s = before.copy(ownership = Ownership.Owned(command.actor), claimRev = rev)
                  (s, rev)
                case Effect.ReleaseOwnership(rev) =>
                  val s = before.copy(ownership = Ownership.Unowned, claimRev = rev)
                  (s, rev)
              if effect != Effect.NoChange then
                conversations(command.conversationId) = stored
              // Audit every decided command (change or refusal); journal + head only for changes.
              auditSeq += 1
              auditLog += AuditEntry(
                seq = auditSeq, forestId = command.forestId, actor = command.actor,
                conversationId = command.conversationId, commandId = command.commandId,
                outcomeKind = ReplyKind.of(reply), revBefore = before.claimRev, revAfter = revAfter,
              )
              if effect != Effect.NoChange then
                journalSeq += 1
                val op = effect match
                  case Effect.TakeOwnership(_)   => "claim"
                  case Effect.ReleaseOwnership(_) => "release"
                  case Effect.NoChange          => "none"
                journalLog += JournalEntry(
                  seq = journalSeq, forestId = command.forestId,
                  conversationId = command.conversationId, op = op,
                  revBefore = before.claimRev, revAfter = revAfter, ownerAfter = ownerOf(stored),
                )
                // Atomic head + journal: the watermark advances with the committed change.
                heads(command.forestId) = heads.getOrElse(command.forestId, 0L) + 1
              receipts(key) = (Receipt.from(command.commandId, fingerprint, reply), command.conversationId)
              // An Unavailable reply means the actor has no access (hidden / no membership / no read):
              // never disclose the conversation's revision to them. Every other reply is authorized to
              // observe the fresh revision. The internal audit/journal still record the real revisions.
              val outcomeRev = if reply == Reply.Unavailable then -1L else revAfter
              CommandOutcome(reply, command.commandId, replayed = false, revision = outcomeRev)
    finally lock.unlock()

  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt] =
    // Re-authorise against CURRENT access (mirror of the PostgreSQL interpreter): the stored target
    // must still be readable by this actor; a revoked/hidden target surfaces no recorded outcome.
    lock.lock()
    try
      receipts.collectFirst { case ((_, a, c), (r, conv)) if a == actor && c == commandId => (r, conv) }
        .filter { case (_, conv) => lookup(actor, conv).isDefined }
        .map { case (r, _) => r }
    finally lock.unlock()

  def audit(forestId: ForestId): List[AuditEntry] =
    lock.lock()
    try auditLog.filter(_.forestId == forestId).toList
    finally lock.unlock()

  def journal(forestId: ForestId): List[JournalEntry] =
    lock.lock()
    try journalLog.filter(_.forestId == forestId).toList
    finally lock.unlock()

  def head(forestId: ForestId): Long =
    lock.lock()
    try heads.getOrElse(forestId, 0L)
    finally lock.unlock()

  def history(actor: ActorId, conversationId: ConversationId, limit: Int): Option[List[HistoryEvent]] =
    lock.lock()
    try
      val bounded = if limit < 1 then 1 else limit
      conversations.get(conversationId).filter { state =>
        !state.hidden &&
        membershipFor(actor, conversationId).exists(_.grants.contains(StoreGrant.Read))
      }.map(_ => historyMap.getOrElse(conversationId, Nil).take(bounded))
    finally lock.unlock()

  def close(): Unit = ()

object MemoryStore:
  val defaultHistory: Map[ConversationId, List[HistoryEvent]] =
    SyntheticSeed.conversations.map(c => c.id -> SyntheticSeed.history(c.id)).toMap