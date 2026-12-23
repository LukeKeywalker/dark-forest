package darkforest.server

import cats.effect.IO
import darkforest.core.*
import darkforest.wire.{ClaimBadge, Counter, NodeRecord}

import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable

/**
 * Test-only in-memory forest (server/contract.md §8). Implements BOTH [[ForestStore]] and
 * [[ForestReads]] over the shared [[SyntheticSeed]] fixture, mirroring `PgStore`'s semantics
 * exactly: same [[Policy.eligibility]] + [[Decision.decide]], same `Command.inputFingerprint`
 * idempotency, same `Receipt.from`/`Receipt.toReply`, same receipt/audit/journal/head commit
 * shape. No PG, no leases, no clocks.
 *
 * Harness seams (test-only — production `PgStore` has no such hooks):
 *  - `holdSubmit`: runs INSIDE the submit lock before any mutation. A test can block here to
 *    hold one command's "transaction" open while another command blocks on the lock — the
 *    deterministic equivalent of real `SELECT … FOR UPDATE` overlap (server/contract.md §8).
 *  - `failNextSubmit`: thrown inside the lock before any mutation ⇒ the "transaction" rolls
 *    back and a waiting contender wins on unchanged state.
 *
 * For real PG lock overlap the e2e executor holds the row lock from a second psql session
 * (`BEGIN; SELECT … FOR UPDATE` on `conv-oak-target`); the server needs no seam there.
 */
final class TestForest extends ForestStore with ForestReads:

  private val lock = new ReentrantLock()

  // ------------------------------------------------------------------ state

  private var headValue: Long = 0L
  private val conversations = mutable.Map.empty[ConversationId, ConversationState]
  private val receipts = mutable.Map.empty[(ActorId, CommandId), Receipt]
  private val auditLog = mutable.ListBuffer.empty[AuditEntry]
  private val journalLog = mutable.ListBuffer.empty[JournalEntry]
  private val eventLog = mutable.Map.empty[ConversationId, List[HistoryEvent]]
  private var auditSeq: Long = 0L
  private var journalSeq: Long = 0L

  /** Test-only harness hooks (see class doc). */
  @volatile var holdSubmit: Option[() => Unit] = None
  @volatile var failNextSubmit: Option[Throwable] = None

  // Seed from A's shared fixture, plus ONE test-only hidden conversation for the
  // "unauthorized hidden ids get no data" boundary (SyntheticSeed itself has no hidden row).
  SyntheticSeed.conversations.foreach(c => conversations.update(c.id, c))
  conversations.update(
    ConversationId("conv-oak-hidden"),
    ConversationState(
      id = ConversationId("conv-oak-hidden"),
      workspaceId = SyntheticSeed.oak,
      status = ConversationStatus.Failed,
      archived = false,
      hidden = true,
      ownership = Ownership.Unowned,
      claimRev = 3L,
    ),
  )
  eventLog.update(SyntheticSeed.targetConv, SyntheticSeed.history(SyntheticSeed.targetConv))

  // ------------------------------------------------------------------ ForestStore

  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState] =
    withLock {
      conversations.get(conversationId).filter(readable(actor, _))
    }

  def submit(command: Command): CommandOutcome =
    withLock {
      // Hooks run inside the lock BEFORE any mutation: deterministic overlap/rollback point.
      holdSubmit.foreach(_())
      failNextSubmit match
        case Some(error) =>
          failNextSubmit = None
          throw error
        case None => ()

      val fingerprint = Command.inputFingerprint(command)
      receipts.get((command.actor, command.commandId)) match
        case Some(existing) =>
          if existing.inputHash != fingerprint then throw new CommandIdReuse(command.commandId)
          if !readAccess(command.actor, command.conversationId) then
            CommandOutcome(Reply.Unavailable, command.commandId, replayed = true,
              revision = conversations.get(command.conversationId).map(_.claimRev).getOrElse(-1L))
          else
            CommandOutcome(Receipt.toReply(existing), command.commandId, replayed = true,
              revision = existing.observedRev)
        case None =>
          conversations.get(command.conversationId) match
            case None =>
              insertReceipt(command, fingerprint, Reply.Unavailable)
              CommandOutcome(Reply.Unavailable, command.commandId, replayed = false, revision = -1L)
            case Some(before) =>
              val membership = membershipsOf(command.actor, before.workspaceId)
              val eligibility = Policy.eligibility(before, membership, command.intent)
              val reply = Decision.decide(before, command.actor, eligibility, command.intent)
              val effect = Decision.effect(reply)
              val revAfter = effect match
                case Effect.NoChange            => before.claimRev
                case Effect.TakeOwnership(rev)  => rev
                case Effect.ReleaseOwnership(rev) => rev
              effect match
                case Effect.NoChange => ()
                case Effect.TakeOwnership(rev) =>
                  conversations.update(command.conversationId,
                    before.copy(ownership = Ownership.Owned(command.actor), claimRev = rev))
                case Effect.ReleaseOwnership(rev) =>
                  conversations.update(command.conversationId,
                    before.copy(ownership = Ownership.Unowned, claimRev = rev))
              auditSeq += 1
              auditLog += AuditEntry(
                seq = auditSeq,
                forestId = command.forestId,
                actor = command.actor,
                conversationId = command.conversationId,
                commandId = command.commandId,
                outcomeKind = ReplyKind.of(reply),
                revBefore = before.claimRev,
                revAfter = revAfter,
              )
              if effect != Effect.NoChange then
                journalSeq += 1
                val op = effect match
                  case Effect.TakeOwnership(_)    => "claim"
                  case Effect.ReleaseOwnership(_) => "release"
                  case Effect.NoChange            => "none"
                val ownerAfter = effect match
                  case Effect.TakeOwnership(_) => Some(command.actor)
                  case _                       => None
                journalLog += JournalEntry(
                  seq = journalSeq,
                  forestId = command.forestId,
                  conversationId = command.conversationId,
                  op = op,
                  revBefore = before.claimRev,
                  revAfter = revAfter,
                  ownerAfter = ownerAfter,
                )
                headValue += 1
              insertReceipt(command, fingerprint, reply)
              CommandOutcome(reply, command.commandId, replayed = false, revision = revAfter)
    }

  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt] =
    withLock { receipts.get((actor, commandId)) }

  def audit(forestId: ForestId): List[AuditEntry] =
    withLock { auditLog.toList.filter(_.forestId == forestId) }

  def journal(forestId: ForestId): List[JournalEntry] =
    withLock { journalLog.toList.filter(_.forestId == forestId) }

  def head(forestId: ForestId): Long =
    withLock {
      if forestId.value == SyntheticSeed.forestId.value then headValue else 0L
    }

  def history(actor: ActorId, conversationId: ConversationId, limit: Int): Option[List[HistoryEvent]] =
    withLock {
      val bounded = if limit < 1 then 1 else limit
      val readableRow = conversations.get(conversationId).exists(readable(actor, _))
      if !readableRow then None
      else Some(eventLog.getOrElse(conversationId, Nil).take(bounded))
    }

  def close(): Unit = ()

  // ------------------------------------------------------------------ ForestReads

  def workspacesFor(actor: ActorId): IO[List[String]] = IO {
    SyntheticSeed.memberships.filter(_.actor == actor)
      .map(_.workspaceId.value).distinct.sorted
  }

  def grantsFor(actor: ActorId): IO[List[String]] = IO {
    val granted = SyntheticSeed.memberships.filter(_.actor == actor).flatMap(_.grants)
    GrantVocabulary.Ordered.filter(g => granted.exists(_.toString == g))
  }

  def snapshot(actor: ActorId, rowLimit: Int): IO[WindowSnapshot] = IO {
    val limit = math.max(1, math.min(rowLimit, 500))
    val authorized = SyntheticSeed.memberships.filter(_.actor == actor).map(_.workspaceId).toSet
    val nodes = conversations.values.toList
      .filter(c => authorized.contains(c.workspaceId) && !c.hidden)
      .sortBy(_.id.value)
      .take(limit)
      .map(toNodeRecord)
    WindowSnapshot(headValue, nodes)
  }

  // ------------------------------------------------------------------ helpers

  private def withLock[A](fa: => A): A =
    lock.lock()
    try fa
    finally lock.unlock()

  private def membershipsOf(actor: ActorId, workspaceId: WorkspaceId): Option[Membership] =
    SyntheticSeed.memberships.find(m =>
      m.actor == actor && m.workspaceId == workspaceId && m.forestId == SyntheticSeed.forestId)

  private def readable(actor: ActorId, state: ConversationState): Boolean =
    !state.hidden &&
      membershipsOf(actor, state.workspaceId).exists(_.grants.contains(StoreGrant.Read))

  private def readAccess(actor: ActorId, conversationId: ConversationId): Boolean =
    conversations.get(conversationId).exists(readable(actor, _))

  private def insertReceipt(command: Command, fingerprint: String, reply: Reply): Unit =
    receipts.update((command.actor, command.commandId),
      Receipt.from(command.commandId, fingerprint, reply))

  private def toNodeRecord(c: ConversationState): NodeRecord =
    NodeRecord(
      id = c.id.value,
      born = 0.0, // V1 has no born column; M1 window orders by id (server/contract.md §7 G6)
      state = c.status.toString,
      parent = None,
      conversation = Some(c.id.value),
      assignment = None,
      badge = "",
      topLevelCanvas = None,
      claim = Some(ClaimBadge(
        owner = c.ownership match
          case Ownership.Owned(by) => Some(by.value)
          case Ownership.Unowned   => None,
        claimRev = Counter.of(c.claimRev.toString).getOrElse(Counter.of("0").get),
      )),
    )
