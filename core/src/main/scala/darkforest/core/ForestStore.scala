package darkforest.core

/**
 * The store algebra shared by the memory and PostgreSQL interpreters (rewrite plan §3).
 *
 * A single synchronous, blocking API the server wraps on its blocking executor. The atomic
 * unit is [[ForestStore.submit]]: reserve the idempotency receipt, lock the target row, recheck
 * grants under the same transaction, run the shared [[Decision.decide]], then persist the state
 * change, audit entry, receipt and journal batch together with the `forest_head` increment.
 *
 * There are no leases and no time-based expiry anywhere: a claim persists until the owner
 * explicitly releases it.
 */

/** A mutation request bound to a unique `(forest, actor, commandId)` receipt key. */
final case class Command(
    forestId: ForestId,
    actor: ActorId,
    commandId: CommandId,
    conversationId: ConversationId,
    intent: Intent,
)

object Command:
  /**
   * A deterministic, collision-free fingerprint of the command input (conversation + intent),
   * used for idempotency: the same `(forest, actor, commandId)` with an identical fingerprint
   * replays the recorded outcome; a different one is a [[CommandIdReuse]].
   */
  def inputFingerprint(command: Command): String =
    val intentPart = command.intent match
      case Intent.Claim(rev)   => s"claim:$rev"
      case Intent.Release(rev) => s"release:$rev"
    s"${command.conversationId.value}|$intentPart"

/** Result of a [[ForestStore.submit]]: the reply, whether it was a receipt replay, the revision. */
final case class CommandOutcome(
    reply: Reply,
    commandId: CommandId,
    replayed: Boolean,
    revision: Long,
)

/** Thrown when a `commandId` is reused with different input (idempotency violation). */
final class CommandIdReuse(commandId: CommandId)
    extends RuntimeException(s"commandId already used with different input: ${commandId.value}")

/** An atomically reserved idempotency receipt recording the outcome of one command. */
final case class Receipt(
    commandId: CommandId,
    inputHash: String,
    outcomeKind: String,
    observedOwner: Option[ActorId],
    observedRev: Long,
)

object Receipt:
  /** Capture the durable, replayable form of a decided reply. */
  def from(commandId: CommandId, inputHash: String, reply: Reply): Receipt =
    Receipt(
      commandId = commandId,
      inputHash = inputHash,
      outcomeKind = ReplyKind.of(reply),
      observedOwner = ReplyKind.observedOwner(reply),
      observedRev = ReplyKind.observedRev(reply),
    )

  /** Reconstruct the recorded reply for an idempotent replay. */
  def toReply(receipt: Receipt): Reply =
    val owner = receipt.observedOwner
    receipt.outcomeKind match
      case "claimed"            => Reply.Claimed(receipt.observedRev)
      case "released"           => Reply.Released(receipt.observedRev)
      case "unchanged"          => Reply.Unchanged(receipt.observedRev)
      case "conflict"           => Reply.Conflict(ownerOwnership(owner), receipt.observedRev)
      case "alreadyClaimed"     => Reply.AlreadyClaimed(owner.getOrElse(ActorId("")), receipt.observedRev)
      case "notOwner"           => Reply.NotOwner(receipt.observedRev)
      case "revisionExhausted"  => Reply.RevisionExhausted(receipt.observedRev)
      case "unavailable"        => Reply.Unavailable
      case "blocked"            => Reply.Blocked
      case other                => throw IllegalArgumentException(s"unknown outcome kind: $other")

  private def ownerOwnership(owner: Option[ActorId]): Ownership =
    owner match
      case Some(a) => Ownership.Owned(a)
      case None    => Ownership.Unowned

/** A durable audit row for one decided command (plan: "audit entry … together"). */
final case class AuditEntry(
    seq: Long,
    forestId: ForestId,
    actor: ActorId,
    conversationId: ConversationId,
    commandId: CommandId,
    outcomeKind: String,
    revBefore: Long,
    revAfter: Long,
)

/** A durable change-journal row; batches commit together with the `forest_head` increment.
 *  `commitHead` is the head value AFTER this commit's increment — the per-forest journal
 *  position used by [[ForestReadStore.covers]] (never a sequence number; 0 for rows written
 *  before the commit_head migration, which are therefore never "covered"). */
final case class JournalEntry(
    seq: Long,
    forestId: ForestId,
    conversationId: ConversationId,
    op: String,
    revBefore: Long,
    revAfter: Long,
    ownerAfter: Option[ActorId],
    commitHead: Long = 0L,
)

/** One readable synthetic history row for a conversation (visible to authorized readers). */
final case class HistoryEvent(
    seq: Long,
    conversationId: ConversationId,
    sourceTime: Long,
    kind: String,
    data: String,
)

/** Stable wire/audit kind for a reply; mirrors `darkforest.wire.Outcome.wireKey`. */
object ReplyKind:
  def of(reply: Reply): String = reply match
    case Reply.Unavailable        => "unavailable"
    case Reply.Blocked            => "blocked"
    case Reply.Conflict(_, _)     => "conflict"
    case Reply.Unchanged(_)       => "unchanged"
    case Reply.AlreadyClaimed(_, _) => "alreadyClaimed"
    case Reply.NotOwner(_)        => "notOwner"
    case Reply.RevisionExhausted(_) => "revisionExhausted"
    case Reply.Claimed(_)         => "claimed"
    case Reply.Released(_)        => "released"

  /** The observed owner of a reply, if any (for receipts / wire badges). */
  def observedOwner(reply: Reply): Option[ActorId] = reply match
    case Reply.AlreadyClaimed(owner, _) => Some(owner)
    case Reply.Conflict(Ownership.Owned(by), _) => Some(by)
    case _ => None

  /** The observed revision of a reply, if it carries one. */
  def observedRev(reply: Reply): Long = reply match
    case Reply.Conflict(_, rev)        => rev
    case Reply.Unchanged(rev)          => rev
    case Reply.AlreadyClaimed(_, rev)  => rev
    case Reply.NotOwner(rev)           => rev
    case Reply.RevisionExhausted(rev)  => rev
    case Reply.Claimed(rev)            => rev
    case Reply.Released(rev)           => rev
    case Reply.Unavailable | Reply.Blocked => -1L

/**
 * A DarkForest store. Implemented by `darkforest.memory.MemoryStore` (deterministic reference)
 * and `darkforest.postgres.PgStore` (production JDBC). Both call the same [[Decision.decide]].
 */
trait ForestStore extends AutoCloseable:

  /** Authorized read of the current conversation state, or `None` if missing/unauthorized. */
  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState]

  /**
   * Atomically decide and persist one claim/release command with idempotency, grant recheck,
   * audit and journal. Throws [[CommandIdReuse]] if `commandId` was used with different input.
   */
  def submit(command: Command): CommandOutcome

  /** The recorded receipt for `(actor, commandId)`, if reserved. */
  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt]

  /** Durable audit rows for a forest, in commit order. */
  def audit(forestId: ForestId): List[AuditEntry]

  /** Durable change-journal rows for a forest, in commit order. */
  def journal(forestId: ForestId): List[JournalEntry]

  /** The current committed head watermark for a forest. */
  def head(forestId: ForestId): Long

  /**
   * Authorized readable history for a conversation, or `None` if the actor may not read it.
   * Bounded by `limit` (>= 1). Independent of any visible window (plan §3 read policy).
   */
  def history(actor: ActorId, conversationId: ConversationId, limit: Int): Option[List[HistoryEvent]]

  override def close(): Unit