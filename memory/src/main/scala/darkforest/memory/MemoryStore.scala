package darkforest.memory

import darkforest.core.*
import darkforest.core.ingest.{EventId, EventKind, EventData, FieldKey, FieldValue, IngestError, IngestEvent,
  IngestProjection, IngestReads, IngestResult, ManagedAction, ManagedPrecedence, ManagedRecord, NodeRecord,
  RichHistory, RunIngest, RunState}
import darkforest.core.management.{
  DiagnosticKind, Explanation, ExplanationConfig, ExplanationDiagnostic, ExplanationFacts,
  ExplanationGuards, ExplanationJob, ExplanationReport, ExplanationRequest,
  ExplanationSettleOutcome, ExplanationSettleReply, ExplanationState,
  ExplanationStore, ExplanationView, ExplanationViewOrRefusal,
}
import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable

/**
 * The deterministic reference interpreter (rewrite plan §1: "Small, deterministic reference
 * implementation"). Implements [[ForestStore]] and the M2 [[ForestReadStore]] over in-memory
 * state, calling the same shared [[Policy.eligibility]], [[Decision.decide]], [[ReadPolicy]] and
 * [[WindowEngine]] as the PostgreSQL interpreter, so conformance compares like-for-like.
 *
 * Atomicity: every public operation runs under a single lock, and `submit` reserves the receipt,
 * applies the decision, and appends audit/journal/head together — the in-memory analogue of the
 * PostgreSQL transaction. M2 topology hooks journal + advance the head in the same hold, so the
 * journal/head contract (head = watermark, journal seq = coverage) holds exactly as in PG. There
 * are no leases and no clocks: a claim persists until released.
 */
class MemoryStore(
    initialConversations: List[ConversationState] =
      SyntheticSeed.conversations ++ SyntheticForest.extraConversations,
    initialMemberships: List[Membership] = SyntheticSeed.memberships,
    initialHistory: Map[ConversationId, List[HistoryEvent]] = MemoryStore.defaultHistory,
    initialNodes: List[TreeNode] = SyntheticForest.nodes,
    initialNodeEvents: Map[NodeId, List[HistoryEvent]] = SyntheticForest.nodeEvents,
    plantConfig: CreationConfig = CreationConfig.Synthetic,
    // M4 feature switches (tools/engine/m4-memory.md): BOTH default DISABLED (fail-closed);
    // the M4 test suites inject `ManageConfig.Synthetic` / `ExplanationConfig.Synthetic`
    // EXPLICITLY. The switches are independent of the ACTUAL Read+Manage grant fold.
    manageConfig: ManageConfig = ManageConfig.Disabled,
    explanationConfig: ExplanationConfig = ExplanationConfig.Disabled,
) extends ForestReadStore with CreationStore with darkforest.core.ingest.IngestStore
    with ManagementStore with ExplanationStore:

  private val lock = ReentrantLock()
  /** Notified on every journal append so [[awaitJournalChange]] can block instead of poll hot. */
  private val journalCond = new Object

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

  // ---- M3 ConversationCreation state (tools/engine/m3-creation.md) ----------------
  //
  // Durable creation receipts keyed by the reserved uuid (globally unique; the canonical
  // conversation id `canvas:<uuid>` is a deterministic function of it). The dispatch state is
  // the worker outbox lifecycle: queued -> dispatched -> settled. Pending creations have NO
  // conversations row (unclaimable by anyone, author-only via status); the conversation + Root
  // node + audit + journal/head are created EXACTLY ONCE at confirmation, inside this same
  // lock hold (the in-memory analogue of the V7 transaction). Command IDs share the receipt
  // key space with claims: `submit` rejects a claim whose (forest, actor, commandId) holds a
  // creation receipt, and `plant` rejects a plant whose key holds a claim receipt.
  private final case class CreationRow(
      uuid: String,
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      workspaceId: WorkspaceId,
      profile: String,
      inputHash: String,
      plantedAt: Long,
      phase: CreationPhase,
      dispatchState: String, // "queued" | "dispatched" | "settled"
      attempts: Long,
      dispatchedAt: Option[Long],
      settledAt: Option[Long],
      settleOutcome: Option[String],
      reason: Option[String],
  )
  private val creations: mutable.Map[String, CreationRow] = mutable.Map.empty

  /** PRIVATE refusal receipts (spec m3-creation.md §2.1/§3): an unauthorized plant is still
   *  RESERVED under the shared (forest, actor, commandId) key — with its exact input fields —
   *  so the same input replayed after a grant NEVER silently becomes a plant, and reuse with
   *  different input (including across the Claim family) is a CommandIdReuse. No uuid, no job,
   *  no disclosure: the audit row uses an EMPTY conversation-id sentinel (refusals have no
   *  canonical conversation). */
  private final case class CreationRefusal(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      workspaceId: WorkspaceId,
      profile: String,
      inputHash: String,
      refusedAt: Long,
  )
  private val creationRefusals:
    mutable.Map[(ForestId, ActorId, CommandId), CreationRefusal] = mutable.Map.empty

  // ---- M4 Management + Explanation state (tools/engine/m4-memory.md; spec m4-management.md) --
  //
  // Durable per-conversation manage state (absent = Live). A store-level Archive hides the
  // conversation's HISTORY (legacy hidden_history) while keeping the row minimally visible to
  // its owner (MyClaims + explicit pinned Release); a store-level Delete is the TERMINAL
  // tombstone (hidden=true) that PRESERVES owner/rev at the storage layer forever — later
  // ingest syncs never unhide it and never reset it.
  private val manageStates: mutable.Map[ConversationId, ManageState] = mutable.Map.empty
  /** Conversations whose history is hidden by a confirmed store-level archive/delete. */
  private val historyHidden: mutable.Set[ConversationId] = mutable.Set.empty

  private final case class ManageJobRow(
      forestId: ForestId,
      conversationId: ConversationId,
      actor: ActorId,
      action: ManageAction,
      commandId: CommandId,
      observedRev: Long,
      state: ManageJobState,
      attempt: Long,
      queuedAt: Long,
      dispatchedAt: Option[Long],
      reason: Option[String],
  )
  /** Job key: the settle CAS key WITHOUT the attempt — (forest, actor, commandId, conversation).
   *  Attempts are monotonic per job; terminal states absorb (no ABA re-match). */
  private val manageJobs:
    mutable.Map[(ForestId, ActorId, CommandId, ConversationId), ManageJobRow] = mutable.Map.empty

  /** The durable receipt form of one manage batch: the EXACT stored input fields (action +
   *  ordered targets) plus the recorded per-target outcomes. Replays re-authorise per target
   *  against CURRENT access + job state (spec §2.4). */
  private final case class ManageReceiptRow(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      action: ManageAction,
      targets: List[ManageTarget],
      inputHash: String,
      outcomes: List[(ManageTarget, ManageOutcome)],
  )
  private val manageReceipts:
    mutable.Map[(ForestId, ActorId, CommandId), ManageReceiptRow] = mutable.Map.empty

  private final case class ExplanationJobRow(
      forestId: ForestId,
      requestedBy: ActorId,
      commandId: CommandId,
      conversationId: ConversationId,
      nodeId: NodeId,
      eventSeq: EventId,
      state: ExplanationState,
      attempt: Long,
      createdAt: Long,
      updatedAt: Long,
      dispatchedAt: Option[Long],
      reason: Option[String],
      report: Option[ExplanationReport],
      diagnostic: ExplanationDiagnostic,
  )
  private val explanationJobs:
    mutable.Map[(ForestId, ActorId, CommandId), ExplanationJobRow] = mutable.Map.empty

  /** PRIVATE refusal receipts (spec §4.6): reserved under the shared key with the EXACT input
   *  fields, so the same input after a grant NEVER silently becomes a job. */
  private final case class ExplanationRefusalRow(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      conversationId: ConversationId,
      nodeId: NodeId,
      eventSeq: EventId,
      refusal: darkforest.core.management.ExplanationRefusal,
      refusedAt: Long,
  )
  private val explanationRefusals:
    mutable.Map[(ForestId, ActorId, CommandId), ExplanationRefusalRow] = mutable.Map.empty

  // ---- M2 tree state ----------------------------------------------------------

  private val nodes: mutable.Map[NodeId, TreeNode] = mutable.Map.from(initialNodes.map(n => n.id -> n))
  private val nodeEventsMap: mutable.Map[NodeId, List[HistoryEvent]] =
    mutable.Map.from(initialNodeEvents)
  private val graves: mutable.Map[NodeId, NodeGrave] = mutable.Map.empty
  /**
   * INTERNAL trust metadata for recorded graves (NOT part of the core `NodeGrave` API; the
   * additive core+PG round is proposed to carry `hidden`/scope on the grave itself). Which
   * conversations a grave's positional memory depends on, so a post-removal hidden change can
   * redact it instead of leaking a position.
   */
  private final case class GraveScope(ownConversationId: ConversationId, rootConversationId: ConversationId)
  private val graveScopes: mutable.Map[NodeId, GraveScope] = mutable.Map.empty
  /** Ordered child index; rebuilt on topology mutation (reference interpreter: bounded fixtures). */
  private var childrenIndex: Map[NodeId, List[TreeNode]] = Map.empty
  /**
   * Bounded span/eligibility cache keyed by (forest, ACTOR, plan hash) and validated against the
   * head watermark. The actor is part of the key: spans/eligibility are grant-dependent, so a
   * cached plan is never shared across actors (grant revocation can never surface another
   * actor's view). A head change simply produces a new key — no invalidation storm.
   */
  private val readsCache:
    mutable.LinkedHashMap[(ForestId, ActorId, String), (Long, Map[NodeId, Int], Map[NodeId, Boolean])] =
    mutable.LinkedHashMap.empty

  rebuildChildIndex()

  private def rebuildChildIndex(): Unit =
    val grouped = mutable.Map.empty[NodeId, mutable.Buffer[TreeNode]]
    nodes.values.foreach { n =>
      n.parentId.foreach(p => grouped.getOrElseUpdate(p, mutable.Buffer.empty) += n)
    }
    childrenIndex = grouped.map { case (p, buf) =>
      p -> ReadPolicy.sortChildren(buf.toList)
    }.toMap

  private def membershipFor(
      actor: ActorId,
      conversationId: ConversationId,
  ): Option[Membership] =
    conversations.get(conversationId).flatMap { state =>
      // M1 is single-forest per store instance; match the actor's membership in the row's workspace.
      memberships.find(m => m.actor == actor && m.workspaceId == state.workspaceId)
    }

  private def canRead(forestId: ForestId, actor: ActorId, workspaceId: WorkspaceId): Boolean =
    memberships.exists(m =>
      m.forestId == forestId && m.actor == actor && m.workspaceId == workspaceId &&
        m.grants.contains(StoreGrant.Read))

  private def membershipIn(
      forestId: ForestId,
      actor: ActorId,
      workspaceId: WorkspaceId,
  ): Option[Membership] =
    memberships.find(m =>
      m.forestId == forestId && m.actor == actor && m.workspaceId == workspaceId)

  private def ownerOf(state: ConversationState): Option[ActorId] = state.ownership match
    case Ownership.Owned(by) => Some(by)
    case Ownership.Unowned   => None

  /**
   * The claim-family access recheck (idempotent replay path): Read is required; a HIDDEN row is
   * reachable ONLY for an EXPLICIT owner Release backed by a trusted Archive record (the M4-D2
   * scoped exception). Claim and every other intent NEVER bypass `hidden`; a generic hidden row
   * or a deleted tombstone stays Unavailable on replay.
   */
  private def claimFamilyAuthorized(command: Command, state: ConversationState): Boolean =
    val readOk = membershipFor(command.actor, command.conversationId)
      .exists(_.grants.contains(StoreGrant.Read))
    val releaseException = command.intent match
      case Intent.Release(_) =>
        state.ownership == Ownership.Owned(command.actor) &&
          isArchivedHidden(command.forestId, state)
      case _ => false
    readOk && (!state.hidden || releaseException)

  /** Closed family taxonomy of the shared command-key space (M4-D4). */
  private enum CommandKeyFamily:
    case Claim, Create, Manage, Explain

  /**
   * True when ANY OTHER command family already holds this `(forest, actor, commandId)` key. M4
   * joins management + explanation (jobs AND private refusal receipts) to the shared receipt
   * key space with BOTH-direction discipline (spec m4-management.md §3): `own` names the
   * calling family so its OWN tables are excluded here and decided by the family's own
   * fingerprint/exact-field replay logic instead.
   *
   * M4-D4 fix: the previous stringly-typed `own` mis-bucketed the CREATION tables
   * (`creations` + `creationRefusals`) under "claim", so (a) an identical plant-receipt
   * replay found its OWN creation row and was wrongly rejected as cross-family reuse, and
   * (b) a claim skipped those tables entirely and could succeed PAST an existing plant key.
   * The closed enum makes a family/bucket mismatch a compile error instead of a runtime one.
   */
  private def commandKeyTaken(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      own: CommandKeyFamily,
  ): Boolean =
    val claimTaken = receipts.contains((forestId, actor, commandId))
    val createTaken =
      creations.values.exists(c =>
        c.forestId == forestId && c.actor == actor && c.commandId == commandId) ||
        creationRefusals.contains((forestId, actor, commandId))
    val manageTaken =
      manageReceipts.contains((forestId, actor, commandId)) ||
        manageJobs.keysIterator.exists(k =>
          k._1 == forestId && k._2 == actor && k._3 == commandId)
    val explainTaken =
      explanationJobs.contains((forestId, actor, commandId)) ||
        explanationRefusals.contains((forestId, actor, commandId))
    own match
      case CommandKeyFamily.Claim   => createTaken || manageTaken || explainTaken
      case CommandKeyFamily.Create  => claimTaken || manageTaken || explainTaken
      case CommandKeyFamily.Manage  => claimTaken || createTaken || explainTaken
      case CommandKeyFamily.Explain => claimTaken || createTaken || manageTaken

  /** A Root node with status/archived/hidden MIRRORED LIVE from its conversations row. */
  private def rootView(n: TreeNode): Option[TreeNode] =
    conversations.get(n.conversationId).map { c =>
      n.copy(status = c.status, archived = c.archived, hidden = n.hidden || c.hidden)
    }

  // ---- M2 read authorization (round-2 memory corrections; tools/engine/m2-reads.md A1) ----

  /** The conversation row must EXIST and not be hidden (fail-closed on a missing row). */
  private def conversationVisible(cid: ConversationId): Boolean =
    conversations.get(cid).exists(c => !c.hidden)

  /**
   * Full ancestry visibility: Some(root) iff the node and EVERY ancestor exist, live in this
   * forest and the SAME workspace, are not hidden, belong to a visible conversation and are
   * grant-readable; a Root must have no parent and a Run must have one (mirrors the PG CHECK
   * constraints). Fail-closed: a missing or inaccessible parent is NEVER treated as a root, and
   * a hidden intermediate ancestor hides the node (A1.F1/F2).
   */
  private def ancestryChain(n: TreeNode, actor: ActorId, forestId: ForestId): Option[TreeNode] =
    if n.forestId != forestId || n.hidden || !conversationVisible(n.conversationId) ||
      !canRead(forestId, actor, n.workspaceId)
    then None
    else n.parentId match
      case None => if n.kind == NodeKind.Root then Some(n) else None
      case Some(pid) =>
        nodes.get(pid) match
          case None => None
          case Some(p) if p.forestId != forestId || p.workspaceId != n.workspaceId => None
          case Some(p) => ancestryChain(p, actor, forestId)

  /** Fully visible to the actor: intact ancestry + visible conversations + grants at every hop. */
  private def visibleTo(actor: ActorId, forestId: ForestId, n: TreeNode): Boolean =
    ancestryChain(n, actor, forestId).isDefined

  /**
   * As [[visibleTo]], but also returns the resolved ROOT: its conversation row is the resolve
   * target and its workspace grant is re-checked live (A1.F3 — ambient grant changes).
   */
  private def visibleRoot(n: TreeNode, actor: ActorId, forestId: ForestId): Option[TreeNode] =
    ancestryChain(n, actor, forestId).flatMap { root =>
      conversations.get(root.conversationId).flatMap { c =>
        if canRead(forestId, actor, c.workspaceId) then Some(root) else None
      }
    }

  /**
   * The row view the shared engine sees: Roots mirror their conversations row live; a Run whose
   * OWN conversation is hidden is marked hidden, so its subtree contributes no rows, spans or
   * activity (A1.F6 Run-level conversation merge). Applied to every store-provided child,
   * ancestor and anchor view so conversation-hidden state is never skipped.
   */
  private def engineView(n: TreeNode): TreeNode =
    val base = if n.kind == NodeKind.Root then rootView(n).getOrElse(n) else n
    if conversationVisible(n.conversationId) then base else base.copy(hidden = true)

  /** Ancestry structure only (no actor): grants are actor-relative and re-checked per read. */
  private def ancestryIntact(n: TreeNode, forestId: ForestId): Boolean =
    n.parentId match
      case None => n.kind == NodeKind.Root
      case Some(pid) =>
        nodes.get(pid) match
          case None => false
          case Some(p) => p.forestId == forestId && p.workspaceId == n.workspaceId && ancestryIntact(p, forestId)

  /**
   * A removed node keeps positional memory ONLY if it was structurally trusted at removal time
   * (no hidden node or conversation ANYWHERE in its chain, intact same-forest/same-workspace
   * ancestry). Untrusted graves are NOT RETAINED (round-2 grant instruction); actor-relative
   * trust (grants) and post-removal conversation-hidden changes are re-checked when the grave
   * is read.
   */
  private def structurallyTrusted(n: TreeNode, forestId: ForestId): Boolean =
    if n.forestId != forestId || n.hidden || !conversationVisible(n.conversationId) then false
    else n.parentId match
      case None => n.kind == NodeKind.Root
      case Some(pid) =>
        nodes.get(pid) match
          case None => false
          case Some(p) if p.forestId != forestId || p.workspaceId != n.workspaceId => false
          case Some(p) => structurallyTrusted(p, forestId)

  private def graveWorthy(n: TreeNode): Boolean =
    structurallyTrusted(n, n.forestId)

  /** Conversation-level trust of a recorded grave (internal scope metadata; fail-closed). */
  private def graveTrusted(id: NodeId): Boolean =
    graveScopes.get(id).exists { s =>
      conversationVisible(s.ownConversationId) && conversationVisible(s.rootConversationId)
    }

  /**
   * True iff an anchor id may keep positional semantics for this actor. Everything else
   * (hidden node, foreign/inaccessible workspace, broken ancestry, conversation-hidden, missing
   * without a trusted grave) degrades to the window-start shape: NO positional oracle (A1.F4/F5).
   * Folded / predicate-filtered / removed-visible anchors stay TRUSTED: they are visible and
   * authorized, and the engine keeps their structural-neighbor semantics.
   */
  private def anchorTrusted(forestId: ForestId, actor: ActorId, id: NodeId): Boolean =
    nodes.get(id) match
      case Some(n) => visibleTo(actor, forestId, n)
      case None =>
        graves.get(id).exists { g =>
          g.forestId == forestId && canRead(forestId, actor, g.workspaceId) && graveTrusted(id)
        }

  private def notifyJournal(): Unit = journalCond.synchronized(())

  private def appendJournal(
      forestId: ForestId,
      conversationId: ConversationId,
      op: String,
      revBefore: Long,
      revAfter: Long,
      ownerAfter: Option[ActorId],
  ): Unit =
    journalSeq += 1
    // The head advances FIRST (the lock hold is the serialization point); the journal row then
    // records the resulting head as its commit position. Sequence numbers are never watermarks.
    heads(forestId) = heads.getOrElse(forestId, 0L) + 1
    journalLog += JournalEntry(
      seq = journalSeq, forestId = forestId, conversationId = conversationId, op = op,
      revBefore = revBefore, revAfter = revAfter, ownerAfter = ownerAfter,
      commitHead = heads(forestId),
    )
    notifyJournal()

  // ---- M1 claim path (unchanged semantics) -------------------------------------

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
      // Shared command-key space: a commandId already used by ANOTHER family (creation,
      // creation refusal, management, explanation — jobs and private refusal receipts alike)
      // is a reuse violation (command IDs are globally unique per actor+forest, including
      // claims; spec m3-creation §3 + m4-management §3).
      if commandKeyTaken(command.forestId, command.actor, command.commandId,
          CommandKeyFamily.Claim) then
        throw new CommandIdReuse(command.commandId)
      val fingerprint = Command.inputFingerprint(command)
      val key = (command.forestId, command.actor, command.commandId)
      receipts.get(key) match
        case Some((receipt, _)) =>
          if receipt.inputHash != fingerprint then throw new CommandIdReuse(command.commandId)
          // Identical input: re-check access, then replay the recorded outcome without re-applying.
          val current = conversations.get(command.conversationId)
          val stillAuthorized = current.exists(s => claimFamilyAuthorized(command, s))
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
              // V7 confirmed-creation fact (spec m3-creation.md §2.8) PLUS the trusted
              // materialized-legacy fact (m3-store.md §4.5): the EXPLICIT `confirmedCanvas`
              // eligibility fact is passed ONLY for canvas ids. A creation row is AUTHORITATIVE
              // (confirmed => eligible; pending/failed/uncertain and FOREIGN reservations =>
              // never eligible, no legacy fallback over V7). With NO creation row, a materialized
              // legacy canvas is eligible INDEPENDENT of telemetry status once its SOURCE
              // validates (canonical uuid + matching conversation clock + explicitly mapped
              // REGISTERED workspace equal to the row's + active managed state) — no prefix-only
              // trust. Everything else keeps M1 semantics.
              val confirmedCanvas =
                if command.conversationId.value.startsWith(Creation.CanonicalPrefix) then
                  val uuid = command.conversationId.value.drop(Creation.CanonicalPrefix.length)
                  creations.get(uuid) match
                    case Some(c) if c.forestId == command.forestId =>
                      c.phase == CreationPhase.Confirmed
                    case Some(_) => false // foreign reservation: fail closed
                    case None => legacyMaterializedCanvas(command.forestId, command.conversationId)
                else false
              val baseEligibility = Policy.eligibility(before, membershipFor(command.actor, command.conversationId), command.intent, confirmedCanvas)
              // M4-D2 SCOPED archive release exception: an archived conversation hidden ONLY via
              // a trusted Archive record (store-level Archived manage state OR an observer
              // ingest Archive) stays EXPLICITLY releasable by its OWNER. A generic hidden row,
              // a deleted tombstone, Claim and every other intent never get this; the owner must
              // still hold Read (no bypass). Everything else keeps the ordinary eligibility.
              val isReleaseIntent = command.intent match
                case Intent.Release(_) => true
                case _                 => false
              val archiveRelease =
                isReleaseIntent &&
                  baseEligibility == Eligibility.Unauthorized &&
                  before.ownership == Ownership.Owned(command.actor) &&
                  isArchivedHidden(command.forestId, before) &&
                  membershipIn(command.forestId, command.actor, before.workspaceId)
                    .exists(_.grants.contains(StoreGrant.Read))
              val baseAfterException = if archiveRelease then Eligibility.Eligible else baseEligibility
              // M4 transfer blocking (spec m4-management.md §2.5/§5.3): a management job
              // DISPATCHED or UNCERTAIN on the target folds Eligibility.PendingProtectedAction
              // into the claim family (claim AND release); QUEUED work never blocks.
              val eligibility =
                if baseAfterException == Eligibility.Eligible &&
                  manageInFlight(command.forestId, command.conversationId, None)
                then Eligibility.PendingProtectedAction
                else baseAfterException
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
                val op = effect match
                  case Effect.TakeOwnership(_)   => "claim"
                  case Effect.ReleaseOwnership(_) => "release"
                  case Effect.NoChange          => "none"
                appendJournal(
                  command.forestId, command.conversationId, op,
                  before.claimRev, revAfter, ownerOf(stored),
                )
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
        // M4 archive integration: a store-level archived conversation hides its HISTORY
        // (legacy hidden_history) for EVERYONE — the owner keeps the minimally-visible row
        // (MyClaims + explicit pinned Release), never the events.
        !historyHidden.contains(conversationId) &&
        membershipFor(actor, conversationId).exists(_.grants.contains(StoreGrant.Read))
      }.map(_ => historyMap.getOrElse(conversationId, Nil).take(bounded))
    finally lock.unlock()

  def close(): Unit = ()

  // ---- M2 read algebra ----------------------------------------------------------

  /** The window source bound to one actor/scope; every call runs under the store lock. */
  private final class ReadSource(
      actor: ActorId,
      forestId: ForestId,
      workspaceScope: Option[WorkspaceId],
  ) extends WindowSource:

    def roots(scope: Option[WorkspaceId]): List[TreeNode] =
      ReadPolicy.sortRoots(
        nodes.values.toList.filter { n =>
          n.forestId == forestId && n.kind == NodeKind.Root &&
          scope.forall(_ == n.workspaceId) &&
          canRead(forestId, actor, n.workspaceId)
        }.flatMap(rootView)
      )

    def children(parent: TreeNode): List[TreeNode] =
      childrenIndex
        .getOrElse(parent.id, Nil)
        .filter(n => n.forestId == forestId && canRead(forestId, actor, n.workspaceId))
        .map(engineView)

    def path(node: TreeNode): List[TreeNode] =
      val b = List.newBuilder[TreeNode]
      var cur = node.parentId.flatMap(nodes.get)
      while cur.isDefined do
        b += engineView(cur.get)
        cur = cur.get.parentId.flatMap(nodes.get)
      b.result().reverse

    def nodeById(id: NodeId): Option[TreeNode] =
      // Visibility at EVERY hop (A1.F1/F2/F4/F6): hidden intermediate ancestors, missing or
      // inaccessible parents and conversation-hidden subtrees are all invisible here, and a
      // Root's conversations row is mirrored live so predicates evaluate CURRENT status.
      nodes.get(id)
        .filter(n => n.forestId == forestId && canRead(forestId, actor, n.workspaceId))
        .filter(n => ancestryChain(n, actor, forestId).isDefined)
        .map(engineView)

    def claimOf(root: TreeNode): (Ownership, Long) =
      conversations.get(root.conversationId) match
        case Some(c) => (c.ownership, c.claimRev)
        case None    => (Ownership.Unowned, 0L)

    def latestActivity(node: TreeNode): Long =
      // Hidden- AND conversation-aware subtree walk over the ordered child index: a hidden node
      // or a node under a hidden conversation contributes NOTHING (not even its own events), and
      // only grant-readable, same-forest, intact-ancestry branches are walked — the aggregate
      // must never leak a hidden or unauthorized subtree's activity (A1.F6 aggregates).
      def walk(n: TreeNode): Long =
        if n.hidden || !conversationVisible(n.conversationId) then 0L
        else
          val own = nodeEventsMap.getOrElse(n.id, Nil).map(_.sourceTime).maxOption.getOrElse(0L)
          val kids = childrenIndex.getOrElse(n.id, Nil)
            .filter(c =>
              c.forestId == forestId && canRead(forestId, actor, c.workspaceId) &&
              ancestryIntact(c, forestId))
            .map(walk)
          if kids.isEmpty then own else math.max(own, kids.max)
      walk(node)

    def grave(id: NodeId): Option[NodeGrave] =
      // Positional memory is served ONLY to an actor who can still read the grave's workspace
      // AND whose conversations (own + root) are still visible: a revoked grant or a
      // conversation hidden after removal redacts the position instead of leaking it
      // (A1.F9 + ambient changes). Untrusted graves were never retained at removal time.
      graves.get(id).filter { g =>
        g.forestId == forestId && canRead(forestId, actor, g.workspaceId) && graveTrusted(id)
      }

  def window(actor: ActorId, forestId: ForestId, request: WindowRequest): WindowPage =
    lock.lock()
    try
      // UNTRUSTED ANCHOR => window-start shape (A1.F4/F5): an anchor that is hidden, in a
      // foreign/inaccessible workspace, under a conversation-hidden root, on a broken ancestry,
      // or missing without a trusted grave is degraded to `anchor = None` BEFORE the shared
      // engine runs, so rows/flags/neighbor/topRoot are IDENTICAL to a never-was anchor — no
      // positional oracle. The engine's rank-0 fallback would otherwise still disclose a
      // neighbor (rowAt(rank)) for a regular window. Trusted-but-not-row anchors (folded,
      // predicate-filtered, removed-visible graves) keep their structural-neighbor semantics.
      // The anchor is not part of the plan hash, so the cache key is unaffected.
      val effective =
        if request.anchor.exists(id => !anchorTrusted(forestId, actor, id)) then request.copy(anchor = None)
        else request
      // M4-I1 (tools/engine/m4-filters.md §3): the SCOPED plan hash — an active view's
      // membership is part of the cache key identity, and an ACTIVE view is NEVER served from
      // (or written into) the shared span/eligibility cache: the rolling time predicate
      // depends on this sweep's `now`, and filter membership is view-private — a memo keyed
      // by (plan, head) would pin a stale clock or leak one view's membership into another's.
      // The unfiltered fast path keeps the unchanged cache behaviour.
      val viewActive = request.view.exists(v => !v.isDefault)
      val planHash = ReadPolicy.scopedPlanHash(forestId, request)
      val h = heads.getOrElse(forestId, 0L)
      val cacheKey = (forestId, actor, planHash)
      val (seedSpans, seedEligible) =
        if viewActive then (Map.empty, Map.empty)
        else readsCache.get(cacheKey) match
          case Some((hh, s, e)) if hh == h => (s, e)
          case _                           => (Map.empty, Map.empty)
      // ONE trusted clock for the whole sweep: the engine's time predicate and the M4-G2
      // enrichment below read the SAME `now` (injected test clock when present).
      val now = request.nowSeconds.getOrElse(System.currentTimeMillis() / 1000.0)
      val engine = new WindowEngine(new ReadSource(actor, forestId, request.workspaceScope),
        forestId, effective, seedSpans, seedEligible,
        viewLabels = n =>
          ViewFilter.labelsOf(ingestNodeMap(forestId).flatMap(_.get(n.id)), n.kind, n.status),
        injectedNowSeconds = Some(now))
      val page = engine.plan(h)
      if !viewActive then
        val (spans, elig) = engine.memos
        readsCache.update(cacheKey, (h, spans, elig))
        while readsCache.size > 8 do readsCache.remove(readsCache.head._1)
      // M4-G2 enrichment (tools/engine/m4-history.md §6): OUTSIDE the cached plan — the cache
      // keeps the un-enriched page, and `info` is folded per call under the SAME lock hold
      // (one snapshot: head, spans and infos all read together).
      if request.view.isDefined && request.detail != WindowDetail.Aggregate then
        page.copy(nodes = enrichWindowInfos(forestId, actor, page.nodes, now))
      else page
    finally lock.unlock()

  // ---- M4-G2 rich history + window RunInfo enrichment (tools/engine/m4-history.md §6/§12) ----

  /**
   * The window-EXCLUDED wire kinds (M4-G3): join material and non-public rows never consume
   * a page slot, so a heartbeat/usage-heavy node can no longer starve its emitted rows or
   * produce a pure-noise empty page. Mirrors the PG window's `kind NOT IN (...)` and the
   * legacy window exclusions.
   */
  private val NoiseKinds: Set[String] =
    Set("heartbeat", "usage", "diagnostic", "tool diagnostic", "wait timing")

  /**
   * The bounded, node-scoped typed-event slice for ONE page node (never a forest scan): the
   * ingest map is filtered to this node once and reused by both fact folds.
   */
  private def nodeIngestEvents(forestId: ForestId, node: NodeId): List[IngestEvent] =
    ingestEventMap(forestId)
      .map(_.valuesIterator.filter(_.node == node).toList)
      .getOrElse(Nil)

  /** M4-G3: the ACTUAL authorized REGISTERED workspace for a page row (the node's owning
   *  conversation row — never the raw producer workspace metadata). */
  private def registeredWorkspaceOf(n: WindowNode): String =
    nodes.get(n.id).map(t => t.workspaceId.value)
      .orElse(conversations.get(n.conversationId).map(_.workspaceId.value))
      .getOrElse(RunInfo.DefaultWorkspace)

  /**
   * M4-G3/M6 REAL-1: the accurate no-ingest row state — derived from the row's OWN M2 facts,
   * never a blanket "idle": a Failed row is `failed` (+ `confirmed error`), a Settled row is
   * `finished`; Roots mirror their conversation status. A Growing root's lifecycle is
   * AMBIGUOUS upstream (the M2 status is a mirror, never an outcome label) and a record-less
   * Run carries no lifecycle of its own — both are the closed "unknown" label
   * ([[darkforest.core.ViewFilter.labelsOf]] recordless parity), never a fabricated "idle".
   */
  private def noIngestInfo(n: WindowNode): RunInfo =
    val state =
      if n.kind == NodeKind.Root then n.status match
        case ConversationStatus.Failed  => RunInfo.StateFailed
        case ConversationStatus.Settled => "finished"
        case _                          => "unknown"
      else "unknown"
    val badge =
      if state == RunInfo.StateFailed then RunInfo.BadgeConfirmedError else RunInfo.BadgeNone
    RunInfo(registeredWorkspaceOf(n), state, None, badge,
      None, None, None, None, None, None)

  /**
   * M4-G2/M6 REAL-1: fill each visible page row's trailing `info` with the bounded public
   * [[RunInfo]] AND the resolved public `displayTitle`. Ingest-backed nodes project from their
   * staged record + node-scoped fact folds (wait clock since the turn marker/birth; canvas
   * run-interval total); nodes WITHOUT ingest state get the accurate [[noIngestInfo]] row.
   * EVERY row carries the ACTUAL authorized registered workspace (M4-G3). The title is
   * [[darkforest.core.WindowTitle]]'s PURE precedence over the row's OWN record and the
   * NEAREST AUTHORIZED VISIBLE canvas record ([[canvasRecordOf]] below). Bounded by the page
   * size — no full-history or all-forest materialization (the reference interpreter's event
   * maps are node-filtered per page node).
   */
  private def enrichWindowInfos(
      forestId: ForestId,
      actor: ActorId,
      pageNodes: List[WindowNode],
      nowSeconds: Double,
  ): List[WindowNode] =
    // M6 REAL-1: the NEAREST OWNING CANVAS record for one row — the authorized canonical
    // canvas root id (`NodeId(conversationId)`: a canvas root's conversation id IS its own
    // node id on the producer path), even when the canvas lies OUTSIDE the page. The
    // candidate must be an ACTUAL visible root: same forest, Root kind, the producer-path
    // relationship (its conversation id IS the candidate), and the established full read
    // visibility (live ancestry, conversation visibility, current grants via [[visibleRoot]]).
    // A hidden, foreign, ungranted or non-root candidate yields None — its assignment text
    // can never leak through a descendant's title. Bounded: O(1) map lookups per page row.
    def canvasRecordOf(n: WindowNode): Option[NodeRecord] =
      val canvasId = NodeId(n.conversationId.value)
      val visible = nodes.get(canvasId).exists { root =>
        root.kind == NodeKind.Root &&
        root.conversationId.value == canvasId.value &&
        visibleRoot(root, actor, forestId).isDefined
      }
      if visible then ingestNodeMap(forestId).flatMap(_.get(canvasId)) else None

    pageNodes.map { n =>
      val ws = registeredWorkspaceOf(n)
      val record = ingestNodeMap(forestId).flatMap(_.get(n.id))
      val info = record match
        case Some(rec) =>
          val events = nodeIngestEvents(forestId, n.id)
          val turnFrom = rec.fields.get(FieldKey.TurnMarker).map(_.t).getOrElse(rec.born)
          val waitUntil = RunInfo.waitClock(events, turnFrom)
          val isCanvas = n.id.value.startsWith(IngestProjection.CanvasPrefix)
          val runSeconds =
            if isCanvas then RunInfo.runIntervalTotal(events, nowSeconds) else None
          RunInfo.build(rec, RunInfo.RunClockFacts(nowSeconds, waitUntil, runSeconds), ws)
        case None =>
          noIngestInfo(n)
      // M6 REAL-1: resolved public display title (own summary > agent assignment > nearest
      // canvas assignment; a canvas row's own assignment IS its title). Typed validated
      // clock fields only; no transcript/private history; None = no authorized title
      // (never a fabricated default).
      val canvas = canvasRecordOf(n)
      n.copy(info = Some(info), displayTitle = WindowTitle.resolve(n.id, record, canvas))
    }

  override def readRichHistory(
      actor: ActorId,
      forestId: ForestId,
      nodeId: NodeId,
      cursor: Option[HistoryCursor],
      limit: Int,
  ): HistoryPage =
    lock.lock()
    try
      val bounded = ReadPolicy.validateLimit(limit, ReadPolicy.MaxPageLimit)
      val h = heads.getOrElse(forestId, 0L)
      // Cursor decode BEFORE the authorization branch — EXACT readHistory ordering: a
      // scope-violating cursor throws for ANY requested node (foreign id, drifted limit),
      // while an in-scope cursor over an unreadable node still yields the empty page.
      val scope = ReadPolicy.historyScope(forestId, nodeId, bounded)
      val (cursorSourceTime, cursorSeq) = cursor match
        case Some(c) => ReadPolicy.decodeHistoryCursor(c, scope)
        case None    => (Long.MaxValue, Long.MaxValue)
      // Authorization is IDENTICAL to readHistory (same snapshot under the lock): full
      // visibility chain, no hidden conversation, current grants.
      val readable = nodes.get(nodeId).exists(n =>
        n.forestId == forestId && !historyHidden.contains(n.conversationId) &&
        visibleRoot(n, actor, forestId).isDefined
      )
      if !readable then HistoryPage(Nil, None, hasMore = false, head = h)
      else
        // Bridge tracking for this node: producer id -> derived opaque seq.
        val seqByProducer: Map[EventId, Long] = ingestHistorySeqs.collect {
          case ((n, eid), seq) if n == nodeId => eid -> seq
        }.toMap
        if seqByProducer.isEmpty then
          // Non-ingest node (M1/M2 seed, plain fixture): the UNCHANGED plain page. The lock
          // is reentrant, so delegating inside this hold is the SAME snapshot.
          readHistory(actor, forestId, nodeId, cursor, limit)
        else
          val seqToProducer: Map[Long, EventId] = seqByProducer.map(_.swap)
          // EMITTED-CANDIDATE window only (M4-G3): bridge rows whose wire kind is NOT join
          // material / non-public — noise never consumes a page slot, so old emitted rows
          // (incl. failure anchors) are never silently displaced by heartbeat/usage volume.
          val bridged = nodeEventsMap.getOrElse(nodeId, Nil)
            .filter(b => seqToProducer.contains(b.seq))
            .filter(b => !NoiseKinds.contains(b.kind))
            .filter(b => ReadPolicy.olderKey(b.sourceTime, b.seq, cursorSourceTime, cursorSeq))
            .sortBy(b => (-b.sourceTime, -b.seq))
          val bridgeWindow = bridged.take(bounded + 1)
          val bridgeRows = bridgeWindow.map(b =>
            RichHistory.BridgeRow(b.seq, b.sourceTime, seqToProducer(b.seq).value))
          if bridgeRows.isEmpty then HistoryPage(Nil, None, hasMore = false, head = h)
          else
            val evMap = ingestEventMap(forestId).getOrElse(mutable.Map.empty)
            // Candidate page rows: typed events behind the window's bridge rows.
            val candidates = bridgeRows.flatMap(b =>
              evMap.get(EventId(b.producerEventId)).map(e =>
                RichHistory.SourceRow(b.seq.toString, e)))
            // M4-G3 TARGETED joins: only rows that TARGET a selected page row —
            // diagnostics for the page's failed outcomes, tool diagnostics for the page's
            // tool errors, wait timings for the page's coordination events. Unrelated
            // heartbeat/usage rows are never join material; each bucket is capped and the
            // combined material fits the core page bound. Links survive pagination: the
            // targeted fetch is position-independent, so an older/newer diagnostic still
            // joins its anchor row on whichever page that anchor lands on.
            val pageEvents = candidates.map(_.event)
            val failedOutcomeIds = pageEvents.flatMap { e =>
              if e.kind == EventKind.Outcome then e.data match
                case EventData.Fields(f, _) if f.state.contains(RunState.Failed) => List(e.id.value)
                case _ => Nil
              else Nil
            }.toSet
            val toolErrorIds = pageEvents.collect {
              case e if e.kind == EventKind.ToolError => e.id.value
            }.toSet
            val coordinationIds = pageEvents.collect {
              case e if e.kind == EventKind.Coordination => e.id.value
            }.toSet
            def targeted(matcher: IngestEvent => Boolean): List[RichHistory.SourceRow] =
              evMap.valuesIterator
                .filter(e => e.node == nodeId && matcher(e))
                .toList
                .sortBy(e => (-e.t, e.id.value))
                .take(RichHistory.MaxJoinRows)
                .flatMap(e => seqByProducer.get(e.id).map(seq =>
                  RichHistory.SourceRow(seq.toString, e)))
            def matchesTarget(e: IngestEvent): Boolean = e.data match
              case EventData.DiagnosticDetail(_, _, outcomeId, _) =>
                failedOutcomeIds.contains(outcomeId)
              case EventData.ToolDiagnostic(toolEventId, _, _, _) =>
                toolErrorIds.contains(toolEventId)
              case EventData.WaitTiming(_, related, _, _) =>
                coordinationIds.contains(related)
              case _ => false
            val joinRows =
              if failedOutcomeIds.isEmpty && toolErrorIds.isEmpty && coordinationIds.isEmpty then Nil
              else targeted(matchesTarget)
                .take((RichHistory.MaxInputRows - candidates.size).max(0))
            val projected = RichHistory.project(candidates ++ joinRows)
            val conv = nodes.get(nodeId).map(_.conversationId).getOrElse(ConversationId(""))
            RichHistory.toHistoryPage(conv, h, scope, bounded, bridgeRows, projected)
    finally lock.unlock()

  def resolve(actor: ActorId, forestId: ForestId, nodeId: NodeId): ResolveResult =
    lock.lock()
    try
      // Visibility at EVERY hop (A1.F1/F2/F6): a hidden intermediate ancestor, a missing or
      // inaccessible parent, a conversation-hidden node/conversation or a lost grant all deny.
      // The root conversation is read LIVE (status/claim/owner) and its workspace grant is
      // re-checked against CURRENT membership (A1.F3 — ambient changes).
      nodes.get(nodeId).flatMap(n => visibleRoot(n, actor, forestId)).flatMap { root =>
        conversations.get(root.conversationId).map { c =>
          ResolveResult.Resolved(c.id, c.claimRev, c.ownership, c.status)
        }
      }.getOrElse(ResolveResult.Unavailable)
    finally lock.unlock()

  def readHistory(
      actor: ActorId,
      forestId: ForestId,
      nodeId: NodeId,
      cursor: Option[HistoryCursor],
      limit: Int,
  ): HistoryPage =
    lock.lock()
    try
      val bounded = ReadPolicy.validateLimit(limit, ReadPolicy.MaxPageLimit)
      val h = heads.getOrElse(forestId, 0L)
      val scope = ReadPolicy.historyScope(forestId, nodeId, bounded)
      // NEWEST-FIRST keyset paging by (source_time, seq) DESC (M0/wire contract): the cursor
      // carries the last delivered pair; the next page seeks strictly older.
      val (cursorSourceTime, cursorSeq) = cursor match
        case Some(c) => ReadPolicy.decodeHistoryCursor(c, scope)
        case None    => (Long.MaxValue, Long.MaxValue)
      // Authorize independently of any visible window: the node must be fully visible — intact
      // same-forest/same-workspace ancestry, no hidden node or conversation ANYWHERE in the chain
      // (including the node's OWN conversation — A1.F7), current grants, readable root conversation.
      // M4: a node under a store-level archived conversation serves NO history rows.
      val readable = nodes.get(nodeId).exists(n =>
        n.forestId == forestId && !historyHidden.contains(n.conversationId) &&
        visibleRoot(n, actor, forestId).isDefined
      )
      if !readable then HistoryPage(Nil, None, hasMore = false, head = h)
      else
        val events = nodeEventsMap
          .getOrElse(nodeId, Nil)
          .filter(e => ReadPolicy.olderKey(e.sourceTime, e.seq, cursorSourceTime, cursorSeq))
          .sortBy(e => (-e.sourceTime, -e.seq))
        val hasMore = events.length > bounded
        val page = events.take(bounded)
        HistoryPage(
          events = page,
          nextCursor =
            if hasMore && page.nonEmpty then
              Some(ReadPolicy.encodeHistoryCursor(scope, page.last.sourceTime, page.last.seq))
            else None,
          hasMore = hasMore,
          head = h,
        )
    finally lock.unlock()

  def journalCoverage(forestId: ForestId): Long =
    lock.lock()
    try journalLog.filter(_.forestId == forestId).map(_.seq).maxOption.getOrElse(0L)
    finally lock.unlock()

  def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry] =
    lock.lock()
    try
      val bounded = ReadPolicy.validateLimit(limit, ReadPolicy.MaxJournalLimit)
      journalLog.filter(e => e.forestId == forestId && e.seq > afterSeq).sortBy(_.seq).take(bounded).toList
    finally lock.unlock()

  def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean =
    val deadline = System.currentTimeMillis() + math.max(0L, timeoutMillis)
    var done = false
    while !done do
      val coverage = journalCoverage(forestId)
      if coverage > atLeastSeq then done = true
      else
        val remaining = deadline - System.currentTimeMillis()
        if remaining <= 0 then done = true // timed out; caller re-checks coverage in a fresh snapshot
        else journalCond.synchronized(journalCond.wait(math.min(remaining, 50L)))
    done

  def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean =
    lock.lock()
    try
      if throughHead <= afterHead then true // empty range
      else if throughHead > heads.getOrElse(forestId, 0L) then false // beyond the committed head
      else
        // Every head value in (afterHead, throughHead] must have a journal row carrying it as
        // its commit position. Commit positions are unique per forest, so an exact count proves
        // there is no pruned row, no missing commit and no gap. Rows written before the
        // commit_head migration carry 0 and can never cover.
        val present = journalLog.iterator
          .filter(e => e.forestId == forestId && e.commitHead > afterHead && e.commitHead <= throughHead)
          .map(_.commitHead)
          .toSet
        present.size == (throughHead - afterHead).toInt
    finally lock.unlock()

  override def journalRange(forestId: ForestId, afterHead: Long, throughHead: Long)
      : Option[List[JournalEntry]] =
    // The SAME exact-contiguity contract as PG (m2-reads.md A2). Bounds fail CLOSED before any
    // scan (None = unknown => callers re-read); the through-head check mirrors covers (beyond
    // the committed head: never provable). The journal log is scanned in APPEND order (commit
    // positions are assigned under the store lock in head order — the core validator checks
    // the order, nothing is sorted); output is bounded by the range width.
    lock.lock()
    try
      if afterHead < 0L then None // caller error: unknown, never a proof
      else if throughHead < afterHead then None // inverted: unknown
      else if throughHead == afterHead then Some(Nil) // the ONLY empty case
      else if throughHead > heads.getOrElse(forestId, 0L) then None // beyond committed head
      else if throughHead - afterHead > JournalRangeProof.MaxRange.toLong then None // oversize
      else
        val rows = List.newBuilder[JournalEntry]
        val it = journalLog.iterator
        while it.hasNext do
          val e = it.next()
          if e.forestId == forestId && e.commitHead > afterHead && e.commitHead <= throughHead then
            rows += e
        JournalRangeProof.prove(rows.result(), forestId, afterHead, throughHead)
    finally lock.unlock()

  // ---- M2 topology hooks (synthetic-fixture support; M3 ingest replaces the write path) ----

  def addNode(node: TreeNode, events: List[HistoryEvent] = Nil): Unit =
    lock.lock()
    try
      // A1.6.5: '/' is the delimiter the PostgreSQL projection uses to join ancestor ids into
      // node_flat.path_ids. The memory store models ancestry as a parent linked-list (not a joined
      // string), so a slash cannot corrupt its own paths -- but ids cross store/wire boundaries, and
      // the same id ingested into PG would split into bogus path segments and silently shorten the
      // live eligibility ancestry walk. Refuse it here for parity and defense-in-depth (PG enforces
      // the same rule at its store boundary and via the V5 CHECK constraint on nodes.node_id).
      if node.id.value.contains('/') then
        throw ReadRequestError(s"node id must not contain '/': ${node.id.value}")
      if nodes.contains(node.id) then
        throw ReadRequestError(s"node already exists: ${node.id.value}")
      // Hygiene (parity with PG): a re-added node must not inherit positional memory from an
      // earlier removal — a stale grave would be consulted once the node is removed again, and
      // could lend positional memory to a hidden node (A1.F9 + round-2 grant: trusted graves
      // must pass CURRENT authorization; node branches shadow graves in anchorTrusted). 
      graves.remove(node.id)
      node.kind match
        case NodeKind.Root =>
          if node.parentId.isDefined then
            throw ReadRequestError(s"root node must not have a parent: ${node.id.value}")
          if !conversations.contains(node.conversationId) then
            throw ReadRequestError(s"root node references a missing conversation: ${node.conversationId.value}")
        case NodeKind.Run =>
          node.parentId match
            case None => throw ReadRequestError(s"run node requires a parent: ${node.id.value}")
            case Some(p) =>
              if !nodes.contains(p) then
                throw ReadRequestError(s"run node parent is missing: ${p.value}")
              if !conversations.contains(node.conversationId) then
                throw ReadRequestError(s"run node references a missing conversation: ${node.conversationId.value}")
      // Cross-scope invariant: a node's conversation and its parent live in the SAME workspace as
      // the node. Mismatches are refused, never silently stored (they would corrupt chain reads).
      conversations.get(node.conversationId).foreach { c =>
        if c.workspaceId != node.workspaceId then
          throw ReadRequestError(
            s"node ${node.id.value} conversation workspace ${c.workspaceId.value} != node workspace ${node.workspaceId.value}")
      }
      if node.kind == NodeKind.Run then
        nodes.get(node.parentId.get).foreach { p =>
          if p.workspaceId != node.workspaceId then
            throw ReadRequestError(
              s"node ${node.id.value} parent workspace ${p.workspaceId.value} != node workspace ${node.workspaceId.value}")
        }
      nodes(node.id) = node
      if events.nonEmpty then nodeEventsMap(node.id) = nodeEventsMap.getOrElse(node.id, Nil) ++ events
      rebuildChildIndex()
      val convRev = conversations.get(node.conversationId).map(_.claimRev).getOrElse(0L)
      val convOwner = conversations.get(node.conversationId).flatMap(c => ownerOf(c))
      appendJournal(node.forestId, node.conversationId, "node-upsert", convRev, convRev, convOwner)
    finally lock.unlock()

  def removeNode(nodeId: NodeId): Int =
    lock.lock()
    try
      nodes.get(nodeId) match
        case None => 0
        case Some(root) =>
          // Remove the node AND its subtree (hidden descendants included — a hidden node is
          // invisible, not immortal), recording positional graves for anchor fallback.
          val removed = mutable.Buffer.empty[TreeNode]
          def walk(n: TreeNode): Unit =
            removed += n
            childrenIndex.getOrElse(n.id, Nil).foreach(walk)
          walk(root)
          // Compute grave trust metadata BEFORE removing anything (the true-root walk needs the
          // still-intact tree). Graves of structurally untrusted nodes are NOT retained at all;
          // retained graves carry the conversation scope re-checked at every read (A1.F9).
          @annotation.tailrec
          def trueRootId(id: NodeId): NodeId =
            nodes.get(id).flatMap(_.parentId) match
              case Some(p) if nodes.contains(p) => trueRootId(p)
              case _                            => id
          val scopes = removed.map { n =>
            val top = trueRootId(n.id)
            n.id -> GraveScope(
              n.conversationId,
              nodes.get(top).map(_.conversationId).getOrElse(n.conversationId),
            )
          }.toMap
          // Worthiness is computed BEFORE any removal (a purged node's ancestors are still
          // present; checking inside the removal loop would see already-removed parents).
          val worthy = removed.map(n => n.id -> graveWorthy(n)).toMap
          removed.foreach { n =>
            if worthy(n.id) then
              graveScopes(n.id) = scopes(n.id)
              graves(n.id) = NodeGrave(n.id, n.forestId, n.workspaceId, n.parentId, n.kind, n.birth, n.severity)
            nodes.remove(n.id)
            nodeEventsMap.remove(n.id)
          }
          rebuildChildIndex()
          val convRev = conversations.get(root.conversationId).map(_.claimRev).getOrElse(0L)
          val convOwner = conversations.get(root.conversationId).flatMap(c => ownerOf(c))
          appendJournal(root.forestId, root.conversationId, "node-remove", convRev, convRev, convOwner)
          removed.length
    finally lock.unlock()

  def updateSeverity(nodeId: NodeId, severity: Long): Unit =
    lock.lock()
    try
      nodes.get(nodeId) match
        case None => throw ReadRequestError(s"missing node: ${nodeId.value}")
        case Some(n) =>
          if n.kind == NodeKind.Root then
            throw ReadRequestError(s"root nodes order by birth, not severity: ${nodeId.value}")
          nodes(nodeId) = n.copy(severity = severity)
          rebuildChildIndex()
          val convRev = conversations.get(n.conversationId).map(_.claimRev).getOrElse(0L)
          val convOwner = conversations.get(n.conversationId).flatMap(c => ownerOf(c))
          appendJournal(n.forestId, n.conversationId, "severity", convRev, convRev, convOwner)
    finally lock.unlock()

  // ---- M3 ConversationCreation interpreter (tools/engine/m3-creation.md §2) ------------
  //
  // Every public creation operation runs under the SAME single store lock as the M1/M2 paths,
  // so receipts, audit, conversation/node writes, journal and head advance atomically exactly
  // as the PostgreSQL V7 transaction does. Memory is single-forest per instance (M1 rule): the
  // forest binding of a creation comes from the actor's membership in the plant workspace.
  //
  // Test seam (additive): revoke one grant from an actor's membership, mirroring the
  // PostgreSQL revoked-grant tests (a real revocation is an M3-ingest/server write path).
  // Returns true when a membership row was changed or removed.
  def revokeGrant(actor: ActorId, workspaceId: WorkspaceId, grant: StoreGrant): Boolean =
    lock.lock()
    try
      val idx = memberships.indexWhere(m =>
        m.actor == actor && m.workspaceId == workspaceId && m.grants.contains(grant))
      if idx < 0 then false
      else
        val remaining = memberships(idx).grants - grant
        if remaining.isEmpty then memberships.remove(idx)
        else memberships(idx) = memberships(idx).copy(grants = remaining)
        true
    finally lock.unlock()

  // Test seam (additive): grant one grant to an actor's membership (creating the row when
  // absent) — used by the refusal-receipt tests that verify a grant added AFTER a refusal
  // never silently turns the refused command into a plant.
  def grantMembership(
      forestId: ForestId,
      actor: ActorId,
      workspaceId: WorkspaceId,
      grant: StoreGrant,
  ): Boolean =
    lock.lock()
    try
      val idx = memberships.indexWhere(m =>
        m.forestId == forestId && m.actor == actor && m.workspaceId == workspaceId)
      if idx < 0 then
        memberships += Membership(forestId, actor, workspaceId, Set(grant))
        true
      else if memberships(idx).grants.contains(grant) then false
      else
        memberships(idx) = memberships(idx).copy(grants = memberships(idx).grants + grant)
        true
    finally lock.unlock()

  private def creationView(row: CreationRow): CreationView =
    CreationView(
      forestId = row.forestId,
      commandId = row.commandId,
      uuid = row.uuid,
      conversationId = Creation.canonicalId(row.uuid),
      workspaceId = row.workspaceId,
      profile = row.profile,
      plantedAt = row.plantedAt,
      phase = row.phase,
      settledAt = row.settledAt,
      reason = row.reason,
    )

  def plant(p: Plant, uuid: String, nowMillis: Long): PlantOutcome =
    lock.lock()
    try
      Creation.validateUuid(uuid)
      val fingerprint = Plant.inputFingerprint(p)
      val key = (p.forestId, p.actor, p.commandId)
      // Shared command-key space with claims AND management/explanations (spec §3 + M4 §3):
      // a receipt, job or private refusal under the same key from ANY other family is a reuse
      // violation.
      if commandKeyTaken(p.forestId, p.actor, p.commandId, CommandKeyFamily.Create) then
        throw new CommandIdReuse(p.commandId)
      // A PRIVATE refusal receipt under the same key: identical input replays the refusal
      // forever (a grant added later never silently turns it into a plant); different input
      // is CommandIdReuse. No uuid, no job, no disclosure.
      creationRefusals.get(key) match
        case Some(refusal) =>
          if !Plant.matches(p, refusal.workspaceId, refusal.profile) then
            throw new CommandIdReuse(p.commandId)
          else PlantOutcome.unavailableReplayed
        case None =>
          val byKey = creations.values.find(c =>
            c.forestId == p.forestId && c.actor == p.actor && c.commandId == p.commandId)
          byKey match
            case Some(row) =>
              // Identical input (EXACT stored fields) replays the recorded outcome AFTER
              // re-checking access; a different input under the same ID is CommandIdReuse;
              // lost access discloses nothing.
              if !Plant.matches(p, row.workspaceId, row.profile) then
                throw new CommandIdReuse(p.commandId)
              else if Creation.plantAllowed(
                  plantConfig, membershipIn(row.forestId, row.actor, row.workspaceId),
                  row.actor, row.workspaceId, row.profile)
              then PlantOutcome(Some(creationView(row)), replayed = true)
              else PlantOutcome.unavailableReplayed
            case None =>
              // Fail-closed validation: unregistered actor, missing Read+Plant grants, an
              // unregistered workspace or a profile not granted to THIS actor are refused —
              // and the refusal ITSELF is reserved (private receipt + audit) so the command
              // ID is bound to this input forever (spec §2.1).
              if !Creation.plantAllowed(
                  plantConfig, membershipIn(p.forestId, p.actor, p.workspaceId),
                  p.actor, p.workspaceId, p.profile)
              then
                creationRefusals(key) = CreationRefusal(
                  p.forestId, p.actor, p.commandId, p.workspaceId, p.profile, fingerprint, nowMillis)
                auditSeq += 1
                auditLog += AuditEntry(
                  seq = auditSeq, forestId = p.forestId, actor = p.actor,
                  // Empty sentinel: a refusal has no canonical conversation (no uuid was minted).
                  conversationId = ConversationId(""), commandId = p.commandId,
                  outcomeKind = CreationAudit.Refused, revBefore = 0L, revAfter = 0L,
                )
                PlantOutcome.Unavailable
              else
                val cid = Creation.canonicalId(uuid)
                // One stable UUID per logical creation: never re-minted, never reused (spec §2.1).
                // The collision check ALSO covers the ingest tables (m3-store.md §4.7): a uuid
                // already carried by staged ingest state — even HISTORY-ONLY (a pre-reservation
                // diagnostic/step event on `canvas:<uuid>`), a managed record or a node record —
                // is taken. Rejection happens BEFORE any reservation; grants/owner are untouched.
                if creations.contains(uuid) || conversations.contains(cid) ||
                  ingestUuidUsed(p.forestId, uuid)
                then
                  throw new CreationUuidConflict(uuid)
                val row = CreationRow(
                  uuid = uuid, forestId = p.forestId, actor = p.actor, commandId = p.commandId,
                  workspaceId = p.workspaceId, profile = p.profile, inputHash = fingerprint,
                  plantedAt = nowMillis, phase = CreationPhase.Pending,
                  dispatchState = "queued", attempts = 0L,
                  dispatchedAt = None, settledAt = None, settleOutcome = None, reason = None,
                )
                creations(uuid) = row
                // Durable receipt + audit in the same hold. NO journal/head: pending is not
                // public.
                auditSeq += 1
                auditLog += AuditEntry(
                  seq = auditSeq, forestId = p.forestId, actor = p.actor,
                  conversationId = cid, commandId = p.commandId,
                  outcomeKind = CreationAudit.Planted, revBefore = 0L, revAfter = 0L,
                )
                PlantOutcome(Some(creationView(row)), replayed = false)
    finally lock.unlock()

  def status(actor: ActorId, forestId: ForestId, commandId: CommandId): Option[CreationView] =
    lock.lock()
    try
      // Author-only + access re-checked (spec §2.3): None never leaks a phase, uuid or revision.
      creations.values.find(c =>
          c.forestId == forestId && c.actor == actor && c.commandId == commandId)
        .filter(row => Creation.statusAllowed(membershipIn(row.forestId, actor, row.workspaceId)))
        .map(creationView)
    finally lock.unlock()

  def reconcile(forestId: ForestId, uuid: String): Option[CreationView] =
    lock.lock()
    try
      // UUID-only recovery lookup (server/worker side, no actor scope; spec §2.6).
      creations.get(uuid).filter(_.forestId == forestId).map(creationView)
    finally lock.unlock()

  def takeWork(forestId: ForestId, limit: Int, nowMillis: Long): List[OutboxJob] =
    lock.lock()
    try
      val bounded = Creation.validateTakeLimit(limit)
      // Bounded ORDERED dequeue: oldest reservation first, deterministic tie-break by uuid.
      val candidates = creations.values
        .filter(c => c.forestId == forestId && c.dispatchState == "queued")
        .toList
        .sortBy(c => (c.plantedAt, c.uuid))
        .take(bounded)
      val jobs = List.newBuilder[OutboxJob]
      candidates.foreach { row =>
        // Grants rechecked JUST BEFORE the effect is handed out (spec §2.4): a requester who
        // lost Read+Plant (or registration) has the job CANCELLED here — never dispatched,
        // terminal Failed, never claimable.
        if Creation.plantAllowed(
            plantConfig, membershipIn(row.forestId, row.actor, row.workspaceId),
            row.actor, row.workspaceId, row.profile)
        then
          val attempt = row.attempts + 1L
          creations(row.uuid) = row.copy(
            dispatchState = "dispatched", attempts = attempt, dispatchedAt = Some(nowMillis))
          jobs += OutboxJob(
            forestId = row.forestId, uuid = row.uuid,
            conversationId = Creation.canonicalId(row.uuid),
            workspaceId = row.workspaceId, profile = row.profile,
            plantedAt = row.plantedAt, attempt = attempt,
          )
        else
          // Cancelled queued work: terminal Failed + AUDIT through the SAME settleTerminal path
          // the PG interpreter uses for cancellations (R2: the memory cancellation audit row was
          // missing). Never dispatched, never claimable.
          settleTerminal(row, CreationPhase.Failed, Some("accessRevoked"), nowMillis)
      }
      jobs.result()
    finally lock.unlock()

  def abandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int): List[OutboxJob] =
    lock.lock()
    try
      val bounded = Creation.validateTakeLimit(limit)
      // READ-ONLY recovery (spec §2.6): dispatched-and-still-PENDING jobs dispatched at or
      // before the threshold, ordered by dispatch age then uuid. NEVER queued jobs, never a
      // state change — the worker settles the rediscovered jobs; settle's attempt CAS makes a
      // duplicate lookup/duplicate settle safe (exactly one effect per dispatch).
      creations.values
        .filter(c =>
          c.forestId == forestId && c.dispatchState == "dispatched" &&
            c.phase == CreationPhase.Pending &&
            c.dispatchedAt.exists(_ <= dispatchedThroughMillis))
        .toList
        .sortBy(c => (c.dispatchedAt.getOrElse(Long.MaxValue), c.uuid))
        .take(bounded)
        .map(c => OutboxJob(
          forestId = c.forestId, uuid = c.uuid,
          conversationId = Creation.canonicalId(c.uuid),
          workspaceId = c.workspaceId, profile = c.profile,
          plantedAt = c.plantedAt, attempt = c.attempts,
        ))
    finally lock.unlock()

  def plantChoices(actor: ActorId, forestId: ForestId): List[(WorkspaceId, String)] =
    lock.lock()
    try
      // Deterministic authorized choices from CURRENT memberships + the injected config.
      Creation.plantChoices(
        plantConfig,
        memberships.filter(m => m.forestId == forestId && m.actor == actor).toList,
      )
    finally lock.unlock()

  def settle(
      forestId: ForestId,
      uuid: String,
      expectedAttempt: Long,
      outcome: SettleOutcome,
      nowMillis: Long,
  ): SettleReply =
    lock.lock()
    try
      creations.get(uuid).filter(_.forestId == forestId) match
        case None => SettleReply.Unknown
        case Some(row) =>
          // Guarded CAS (spec §2.5): only the exact dispatched attempt may settle; anything
          // else (duplicate delivery, stale receipt, never dispatched) is Stale, no change.
          if row.dispatchState != "dispatched" || row.attempts != expectedAttempt then
            SettleReply.Stale
          else if row.phase != CreationPhase.Pending then SettleReply.Stale
          else
            outcome match
              case SettleOutcome.Confirmed =>
                confirmCreation(row, nowMillis)
              case SettleOutcome.Failed(reason) =>
                settleTerminal(row, CreationPhase.Failed, Some(reason), nowMillis)
              case SettleOutcome.Uncertain(reason) =>
                settleTerminal(row, CreationPhase.Uncertain, Some(reason), nowMillis)
    finally lock.unlock()

  /** Terminal non-confirmed settle: phase transitions exactly once; NEVER a conversation row
   *  (failed/uncertain are never claimable; spec §2.5). Audited; no journal/head (not public). */
  private def settleTerminal(
      row: CreationRow,
      phase: CreationPhase,
      reason: Option[String],
      nowMillis: Long,
  ): SettleReply =
    val settled = row.copy(
      phase = phase, dispatchState = "settled", settleOutcome = Some(CreationPhase.wireKey(phase)),
      reason = reason, settledAt = Some(nowMillis),
    )
    creations(row.uuid) = settled
    auditSeq += 1
    auditLog += AuditEntry(
      seq = auditSeq, forestId = row.forestId, actor = row.actor,
      conversationId = Creation.canonicalId(row.uuid), commandId = row.commandId,
      outcomeKind = CreationPhase.wireKey(phase), revBefore = 0L, revAfter = 0L,
    )
    SettleReply.Settled(phase)

  /** The EXACTLY-ONCE confirmation: durable conversation BORN EXCLUSIVELY CLAIMED by the
   *  persisted ORIGINAL requester at revision 1 (Growing; decision 2
   *  [M5-DEMO-CREATOR-20261224-0859] / [[CreationAutoClaim]]) + Root node + audit (0 -> 1) +
   *  journal/head + wake-up, all inside this single lock hold — no intermediate unclaimed
   *  row, no synthetic claim submission (spec §2.5 + m5-demo-creator.md §2). */
  private def confirmCreation(row: CreationRow, nowMillis: Long): SettleReply =
    val cid = Creation.canonicalId(row.uuid)
    if conversations.contains(cid) then
      throw new IllegalStateException(s"creation conversation already exists: ${cid.value}")
    creations(row.uuid) = row.copy(
      phase = CreationPhase.Confirmed, dispatchState = "settled",
      settleOutcome = Some("confirmed"), settledAt = Some(nowMillis),
    )
    // Decision-2 auto-claim: the owner is the PERSISTED requester from the creation record
    // (never the worker, never a client label); the row is born owned at rev 1 in this same
    // hold — there is never an observable unclaimed intermediate state.
    val autoClaim = CreationAutoClaim.recordFor(row.actor)
    conversations(cid) = ConversationState(
      id = cid, workspaceId = row.workspaceId, status = ConversationStatus.Growing,
      archived = false, hidden = false,
      ownership = Ownership.Owned(autoClaim.owner), claimRev = autoClaim.revAfter,
    )
    // Root tree node (same id convention guard as addNode: no '/' — uuids are validated
    // slash-free at plant) so the confirmed creation is visible in the shared forest.
    val nodeId = NodeId(cid.value)
    nodes(nodeId) = TreeNode(
      id = nodeId, forestId = row.forestId, workspaceId = row.workspaceId,
      conversationId = cid, kind = NodeKind.Root, parentId = None,
      status = ConversationStatus.Growing, archived = false, hidden = false,
      birth = nowMillis, severity = 0L,
    )
    rebuildChildIndex()
    // The ONE existing `confirmed` audit row reflects the 0 -> 1 auto-claim (every other audit
    // kind — planted/refused/failed/uncertain — stays 0 -> 0, unchanged).
    auditSeq += 1
    auditLog += AuditEntry(
      seq = auditSeq, forestId = row.forestId, actor = row.actor,
      conversationId = cid, commandId = row.commandId,
      outcomeKind = "confirmed", revBefore = autoClaim.revBefore, revAfter = autoClaim.revAfter,
    )
    // Journal + head + wake-up atomically (M1/M2 contract): head advances first inside
    // appendJournal; the journal row records the resulting head as its commit position. The
    // single `create` row carries rev_before 0, rev_after 1 and owner_after the creator.
    // [M3-INGEST-HOOK] (executor F, m3-store.md §6): project the early observer data staged in
    // the ingest tables INTO this confirmation — fields, history (incl. children), clocks —
    // WITHOUT a second journal/head (the 'create' row above is the batch's only one), canonical
    // same id, V7 workspace authoritative, audit + rev-1 auto-claim already written, no
    // duplicates; the hook only syncs status/visibility and NEVER touches owner/claim_rev.
    projectStagedIngest(row.forestId, row.uuid, row.workspaceId)
    appendJournal(
      row.forestId, cid, "create",
      autoClaim.revBefore, autoClaim.revAfter, Some(autoClaim.owner),
    )
    SettleReply.Settled(CreationPhase.Confirmed)

  // ---- M3 ingest interpreter (tools/engine/m3-store.md) ---------------------------------
  //
  // `accept` runs A's pure `RunIngest` under the SAME single store lock as every other public
  // operation (the in-memory analogue of the PG transaction + `lockTopology`), persists NOTHING
  // on a `Left`, and on a `Right` applies inserts, ordered enrichments, node/managed records,
  // the M2 materialization bridge and (only when the batch actually changed something) ONE
  // journal row `op='ingest'` + head advance + wake-up. Telemetry NEVER writes owner/rev,
  // receipts or command audit (M1 rule). Scope is fail-closed: an unserviceable forest yields
  // `UnavailableScope` / `None` and never partial or foreign data.

  /** Staged ingest rows per forest: events / node records / managed records. */
  private val ingestEventsByForest =
    mutable.Map.empty[ForestId, mutable.Map[EventId, IngestEvent]]
  private val ingestNodesByForest =
    mutable.Map.empty[ForestId, mutable.Map[NodeId, NodeRecord]]
  private val ingestManagedByForest =
    mutable.Map.empty[ForestId, mutable.Map[ConversationId, ManagedRecord]]
  /** Store-side source-revision counter (C §7.8): bumped by the enrichment count per batch. */
  private val ingestSourceRevisions = mutable.Map.empty[ForestId, Long]
  /** Bridge dedup: (node, event) -> the `node_events` seq of its (single) history row. */
  private val ingestHistorySeqs = mutable.Map.empty[(NodeId, EventId), Long]

  /** Serviceable scopes (parity with the PG `forests` row check): the forests known to this
   *  instance — seeded from the initial memberships (the M1 synthetic baseline is `main`). */
  private val knownForests: Set[ForestId] = initialMemberships.map(_.forestId).toSet
  /** Registered-workspace parity set (m3-store.md §7.3): the synthetic registered pair — the
   *  same pair the PG `workspaces` table carries. Mapping alone never grants anything. */
  private val knownWorkspaces: Set[WorkspaceId] =
    initialMemberships.map(_.workspaceId).toSet ++ Set(SyntheticSeed.oak, SyntheticSeed.maple)

  private def ingestEventMap(forestId: ForestId): Option[mutable.Map[EventId, IngestEvent]] =
    ingestEventsByForest.get(forestId)

  private def ingestNodeMap(forestId: ForestId): Option[mutable.Map[NodeId, NodeRecord]] =
    ingestNodesByForest.get(forestId)

  def ingestEvent(forestId: ForestId, id: EventId): Option[IngestEvent] =
    lock.lock()
    try ingestEventMap(forestId).flatMap(_.get(id))
    finally lock.unlock()

  def ingestNode(forestId: ForestId, node: NodeId): Option[NodeRecord] =
    lock.lock()
    try ingestNodeMap(forestId).flatMap(_.get(node))
    finally lock.unlock()

  def ingestManaged(forestId: ForestId, conversation: ConversationId): Option[ManagedRecord] =
    lock.lock()
    try ingestManagedByForest.get(forestId).flatMap(_.get(conversation))
    finally lock.unlock()

  /** The creation uuid is ALREADY carried by staged ingest state (m3-store.md §4.7): a node
   *  record, a managed record, or ANY event on `canvas:<uuid>` — HISTORY-ONLY included (a
   *  pre-reservation diagnostic/step event). Such a uuid is TAKEN for a new plant. */
  private def ingestUuidUsed(forestId: ForestId, uuid: String): Boolean =
    val canvasNode = NodeId(IngestProjection.CanvasPrefix + uuid)
    ingestNodesByForest.get(forestId).exists(_.contains(canvasNode)) ||
    ingestManagedByForest.get(forestId).exists(_.contains(ConversationId(uuid))) ||
    ingestEventsByForest.get(forestId).exists(_.exists { case (_, e) => e.node == canvasNode })

  /**
   * Trusted materialized-legacy eligibility (m3-store.md §4.5): INDEPENDENT of telemetry status
   * (Growing etc.), a canvas conversation is eligible for an authorized Claim iff its SOURCE
   * validates: canonical uuid + a matching conversation clock + an explicitly mapped REGISTERED
   * workspace EQUAL to the row's workspace + active managed state (no archive/delete tombstone).
   * No prefix-only trust; every missing/broken fact fails closed.
   */
  private def legacyMaterializedCanvas(forestId: ForestId, cid: ConversationId): Boolean =
    IngestProjection.canvasUuid(NodeId(cid.value)).exists { uuid =>
      val canvasNode = NodeId(cid.value)
      conversations.get(cid).exists { conv =>
        val sourceOk = ingestNodeMap(forestId).flatMap(_.get(canvasNode)).exists { rec =>
          IngestProjection.conversationText(rec).contains(uuid) &&
          IngestProjection.workspaceText(rec)
            .flatMap(IngestProjection.workspaceFromRaw)
            .exists { ws => knownWorkspaces.contains(WorkspaceId(ws)) && ws == conv.workspaceId.value }
        }
        val managedOk = !IngestProjection.hidesManaged(
          ingestManagedByForest.get(forestId).flatMap(_.get(ConversationId(uuid))))
        sourceOk && managedOk
      }
    }

  def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
    lock.lock()
    try
      if !knownForests.contains(forestId) then Left(IngestError.UnavailableScope)
      else
        // ONE indexed key per reducer lookup — the same bounded contract as the PG delegate.
        val reads = new IngestReads:
          def event(id: EventId): Option[IngestEvent] =
            ingestEventMap(forestId).flatMap(_.get(id))
          def node(node: NodeId): Option[NodeRecord] =
            ingestNodeMap(forestId).flatMap(_.get(node))
          def managed(conversation: ConversationId): Option[ManagedRecord] =
            ingestManagedByForest.get(forestId).flatMap(_.get(conversation))
        RunIngest(reads, batch) match
          case Left(err) => Left(err) // persist NOTHING (atomicity is total)
          case Right(result) =>
            persistIngestResult(forestId, result)
            Right(result)
    finally lock.unlock()

  /** Internal: persisted-state observation for tests/parity (source revision per forest). */
  def ingestSourceRevision(forestId: ForestId): Long =
    lock.lock()
    try ingestSourceRevisions.getOrElse(forestId, 0L)
    finally lock.unlock()

  private def persistIngestResult(forestId: ForestId, result: IngestResult): Unit =
    val evMap = ingestEventsByForest.getOrElseUpdate(forestId, mutable.Map.empty)
    val nodeMap = ingestNodesByForest.getOrElseUpdate(forestId, mutable.Map.empty)
    val manMap = ingestManagedByForest.getOrElseUpdate(forestId, mutable.Map.empty)
    // 1. inserts FIRST, then the ordered enrichments (spec m3-store.md §3.4).
    result.insertedEvents.foreach(e => evMap += (e.id -> e))
    result.enrichedEvents.foreach(en => evMap += (en.id -> en.merged))
    if result.enrichedEvents.nonEmpty then
      ingestSourceRevisions(forestId) =
        ingestSourceRevisions.getOrElse(forestId, 0L) + result.enrichedEvents.length
    // 2. node records (full precision; the M2 projection only reads millis out of `born`).
    result.changedNodes.foreach(nc => nodeMap += (nc.node -> nc.record))
    // 3. managed records (reducer precedence already decided; refused rows are never emitted).
    result.changedManaged.foreach(mc => manMap += (mc.conversation -> mc.record))
    // 4. materialization + 5. journal/head — ONLY when the batch actually changed something
    //    (an exact-duplicate batch carries empty result lists and advances NOTHING).
    val changed = result.insertedEvents.nonEmpty || result.enrichedEvents.nonEmpty ||
      result.changedNodes.nonEmpty || result.changedManaged.nonEmpty
    if changed then materializeIngest(forestId, result)

  private def stagedNode(forestId: ForestId, node: NodeId): Option[NodeRecord] =
    ingestNodeMap(forestId).flatMap(_.get(node))

  /**
   * Resolve a canvas node's materialization workspace, or None when it must stay stored-only:
   * non-canonical id, a conversation clock that does not match the id (no prefix-only trust),
   * an unmapped/unregistered workspace (no default grant), or a RESERVED unconfirmed creation
   * (V7 collision rejection — even with hidden/unprojected observer state).
   */
  private def ingestCanvasWorkspace(forestId: ForestId, node: NodeId): Option[WorkspaceId] =
    IngestProjection.canvasUuid(node).flatMap { uuid =>
      creations.get(uuid) match
        case Some(row) if row.forestId != forestId => None // foreign reservation: fail closed
        case Some(row) if row.phase != CreationPhase.Confirmed => None
        case Some(row) => Some(row.workspaceId) // confirmed: V7 workspace AUTHORITATIVE
        case None =>
          val conversationMatches = stagedNode(forestId, node)
            .exists(rec => IngestProjection.conversationText(rec).contains(uuid))
          if !conversationMatches then None
          else
            stagedNode(forestId, node).flatMap(rec =>
              IngestProjection.workspaceText(rec).flatMap(IngestProjection.workspaceFromRaw))
              .flatMap(ws => if knownWorkspaces.contains(WorkspaceId(ws)) then Some(WorkspaceId(ws)) else None)
    }

  /**
   * The M2 materialization bridge (m3-store.md §4). ONE coherent pass per changed batch:
   *  1. AFFECTED DESCENDANT CLOSURE — the touched runs PLUS their staged descendants via parent
   *     edges (fixpoint), stopping at nested Canvas nodes. Children that arrived BEFORE their
   *     parent link and descendants of a reparented/detached run are re-evaluated too.
   *  2. canvas pass — touched roots materialized/synced (or fail-closed hidden).
   *  3. run pass — every affected run re-resolves its chain and projects ROOT DOWN with the
   *     CORRECT parent direction (chain = [child, ..., root]; the root projects with NO parent).
   *     Unresolvable runs (orphan/missing/pending/corrupt root) are UNPROJECTED safely (bridge
   *     history only) and restored with backfill when a valid parent arrives later.
   *  4. bridge — one deduplicated history row per (node, event) for nodes projected IN THIS
   *     FOREST; never a new node for an unattached event; enrichment UPDATES, never duplicates.
   *  5. ONE journal row `op='ingest'` + head advance + wake-up — the hint is the smallest
   *     conversation actually materialized/synced/hidden by this batch (NEVER a pending one).
   * Scope rule: node/conversation ids are GLOBALLY keyed — every row check is forest-scoped; a
   * FOREIGN or conflicting row is never overwritten, deleted or exposed.
   */
  /** Root materialization outcome (m3-store.md §4; R2 corrections).
   *  `Foreign` and `Unmaterializable` are DISTINCT: a foreign root forbids ANY further write for
   *  the root or its descendants, while an unmaterializable root (pending reservation etc.) only
   *  permits unprojecting OUR OWN stale rows (staged ingest rows always remain). */
  private enum IngestRootState:
    case Foreign
    case Unmaterializable
    case Ready(workspaceId: WorkspaceId, hidden: Boolean)

  private def materializeIngest(forestId: ForestId, result: IngestResult): Unit =
    val materialized = mutable.Buffer.empty[ConversationId]
    val projectedNow = mutable.Set.empty[NodeId]
    val unprojected = mutable.Buffer.empty[NodeId]

    val staged = ingestNodeMap(forestId).map(_.toMap).getOrElse(Map.empty[NodeId, NodeRecord])
    def parentOf: NodeId => Option[NodeId] = n => staged.get(n).flatMap(IngestProjection.parentOf)

    // ---- 1. affected descendant closure (fixpoint over staged parent edges; nested Canvas stops).
    // closure: seeded from ALL touched nodes — INCLUDING canvas roots, so a LATE root arriving
    // alone still pulls in children staged before it (R2) — plus every non-Canvas descendant
    // reached through staged parent edges. The walk STOPS at other Canvas nodes (independent
    // roots) and is depth-bounded (deep chains fail closed, they never run away).
    val childrenByParent = mutable.Map.empty[NodeId, List[NodeId]]
    staged.foreach { (n, rec) =>
      IngestProjection.parentOf(rec).foreach(p =>
        childrenByParent(p) = n :: childrenByParent.getOrElse(p, Nil))
    }
    val affected = mutable.Set.empty[NodeId]
    val worklist = scala.collection.mutable.Queue.empty[(NodeId, Int)]
    result.touchedNodeIds.toList.foreach(n => worklist.enqueue((n, 0)))
    while worklist.nonEmpty do
      val (n, depth) = worklist.dequeue()
      val isCanvas = n.value.startsWith(IngestProjection.CanvasPrefix)
      val collect = !isCanvas && affected.add(n)
      if (collect || isCanvas) && depth < IngestProjection.MaxClosureDepth then
        childrenByParent.getOrElse(n, Nil).foreach(c => worklist.enqueue((c, depth + 1)))

    // ---- 2. helpers ------------------------------------------------------------------------

    /**
     * Ensure a canvas root is materialized (m3-store.md §4; R2).
     * Managed records are keyed by the BARE uuid (the reducer's conversation key) — NEVER the
     * `canvas:` node string. A FOREIGN nodes row (global id owned by another forest) RETURNS
     * `Foreign` and writes NOTHING for the root or its descendants. A winning workspace change to
     * a DIFFERENT registered workspace (e.g. oak -> maple) fails closed: the OLD scope is hidden
     * (old workspace + owner/claim rev preserved) until matching facts return — the scope is
     * never silently switched, and a hidden conversation leaks neither history nor claimability.
     */
    def ensureRoot(n: NodeId): IngestRootState =
      val cid = ConversationId(n.value)
      val bareConv = IngestProjection.canvasUuid(n).map(ConversationId.apply)
      nodes.get(n) match
        case Some(existing) if existing.forestId != forestId => IngestRootState.Foreign
        case _ =>
          val rec = staged.getOrElse(n, NodeRecord(0.0, Map.empty))
          val managedRec = bareConv.flatMap(c =>
            ingestManagedByForest.get(forestId).flatMap(_.get(c)))
          val hidden = IngestProjection.hidesManaged(managedRec)
          val archived = managedRec.exists(m =>
            m.action == ManagedAction.Archive || m.action == ManagedAction.Delete)
          val status = IngestProjection.statusForState(IngestProjection.stateText(rec))
          ingestCanvasWorkspace(forestId, n) match
            case Some(ws) =>
              conversations.get(cid) match
                case Some(c) if c.workspaceId != ws =>
                  // authoritative workspace CHANGED to another registered workspace: fail closed —
                  // hide the OLD scope, keep the old workspace row + owner/rev untouched.
                  conversations(cid) = c.copy(hidden = true)
                  nodes.get(n).foreach { r =>
                    if r.forestId == forestId then nodes(n) = r.copy(hidden = true)
                  }
                  materialized += cid
                  IngestRootState.Ready(c.workspaceId, true)
                case Some(c) =>
                  // sync status/visibility ONLY — owner and claim revision are NEVER written.
                  // M4 preservation (m4-memory.md §4): a store-level Archived/Deleted manage
                  // state survives ANY later ingest sync — an archived row stays archived
                  // (MyClaims + explicit owner Release) and a deleted tombstone stays hidden
                  // and terminal; the copy checks the EXPLICIT manage state, not generic
                  // hidden, and never weakens owner/rev. The root NODE row carries the same
                  // preserved flags for consistency (rootView mirrors the row live anyway).
                  val preservedArchived = archived || managePreservesFlag(cid)
                  val preservedHidden = hidden || manageIsDeleted(cid)
                  conversations(cid) = c.copy(
                    status = status,
                    archived = preservedArchived,
                    hidden = preservedHidden)
                  nodes.get(n) match
                    case Some(existing) =>
                      nodes(n) = existing.copy(
                        workspaceId = ws, conversationId = cid, parentId = None,
                        status = status, archived = preservedArchived, hidden = preservedHidden)
                    case None =>
                      nodes(n) = TreeNode(
                        id = n, forestId = forestId, workspaceId = ws, conversationId = cid,
                        kind = NodeKind.Root, parentId = None, status = status,
                        archived = preservedArchived, hidden = preservedHidden,
                        birth = IngestProjection.millisOf(rec.born), severity = 0L)
                      projectedNow += n
                  materialized += cid
                  // The run pass inherits the PRESERVED hidden flag (a tombstone hides its
                  // runs too; an archived row keeps the ingest-computed visibility).
                  IngestRootState.Ready(ws, preservedHidden)
                case None =>
                  conversations(cid) = ConversationState(
                    id = cid, workspaceId = ws, status = status, archived = archived,
                    hidden = hidden, ownership = Ownership.Unowned, claimRev = 0L)
                  nodes(n) = TreeNode(
                    id = n, forestId = forestId, workspaceId = ws, conversationId = cid,
                    kind = NodeKind.Root, parentId = None, status = status,
                    archived = archived, hidden = hidden,
                    birth = IngestProjection.millisOf(rec.born), severity = 0L)
                  projectedNow += n
                  materialized += cid
                  IngestRootState.Ready(ws, hidden)
            case None =>
              conversations.get(cid) match
                case Some(c) =>
                  // fail closed: hide until matching registered facts are restored (old ws kept).
                  conversations(cid) = c.copy(hidden = true)
                  nodes.get(n).foreach { r =>
                    if r.forestId == forestId then nodes(n) = r.copy(hidden = true)
                  }
                  materialized += cid
                  IngestRootState.Ready(c.workspaceId, true)
                case None => IngestRootState.Unmaterializable

    def projectMember(
        n: NodeId,
        ws: WorkspaceId,
        cid: ConversationId,
        parentId: NodeId,
        hidden: Boolean,
    ): Unit =
      val rec = staged.getOrElse(n, NodeRecord(0.0, Map.empty))
      val status = IngestProjection.statusForState(IngestProjection.stateText(rec))
      nodes.get(n) match
        case Some(existing) if existing.forestId != forestId => () // FOREIGN row: never overwrite
        case Some(existing) =>
          // sync workspace/conversation/parent/status/hidden ONLY: birth is NEVER rewritten and
          // claim state is never touched by telemetry.
          nodes(n) = existing.copy(
            workspaceId = ws, conversationId = cid, parentId = Some(parentId),
            status = status, hidden = hidden)
        case None =>
          nodes(n) = TreeNode(
            id = n, forestId = forestId, workspaceId = ws, conversationId = cid,
            kind = NodeKind.Run, parentId = Some(parentId), status = status,
            archived = false, hidden = hidden,
            birth = IngestProjection.millisOf(rec.born), severity = 0L)
          projectedNow += n

    def unproject(n: NodeId): Unit =
      nodes.get(n) match
        case Some(r) if r.forestId == forestId =>
          nodes.remove(n)
          if !unprojected.contains(n) then unprojected += n
        case _ => () // absent or FOREIGN: never touch

    // ---- 3. canvas pass: touched roots (deterministic order).
    result.touchedNodeIds.iterator
      .filter(_.value.startsWith(IngestProjection.CanvasPrefix)).toList.sortBy(_.value)
      .foreach(n => ensureRoot(n))

    // ---- 4. run pass: EVERY affected run re-resolves its chain and projects ROOT DOWN. The
    // chain is [child, ..., root]: reversed, idx 0 is the ROOT (no parent — ensured above) and
    // every later member's parent is the element CLOSER TO THE ROOT (idx-1 reversed).
    affected.toList.sortBy(_.value).foreach { n =>
      IngestProjection.canvasChain(n, parentOf) match
        case None =>
          // unresolved chain (orphan / missing / corrupt / no canvas ancestor): unproject our own
          // stale rows only; a later valid parent restores + backfills.
          unproject(n)
        case Some(chain) => ensureRoot(chain.last) match
          case IngestRootState.Ready(ws, rootHidden) =>
            val cid = ConversationId(chain.last.value)
            val rootDown = chain.reverse
            rootDown.zipWithIndex.foreach { case (member, idx) =>
              if idx > 0 then projectMember(member, ws, cid, rootDown(idx - 1), rootHidden)
            }
          case IngestRootState.Unmaterializable =>
            // root never materializable (e.g. pending V7 reservation): our OWN stale rows only.
            unproject(n)
          case IngestRootState.Foreign =>
            // FOREIGN root (global id owned by another forest): write NOTHING for the root or
            // its descendants — the foreign root is never touched, never exposed, never claimed.
            ()
    }

    // ---- 5. unprojection cleanup: membership is derived live (child index rebuilt below); the
    // BRIDGE history rows of an unprojected node are removed (ONLY rows this pipeline bridged)
    // and their dedup tracking dropped.
    unprojected.toList.sortBy(_.value).foreach { n =>
      val bridgedSeqs = ingestHistorySeqs.collect {
        case ((node, _), seq) if node == n => seq
      }.toSet
      if bridgedSeqs.nonEmpty then
        nodeEventsMap.get(n).foreach { list =>
          val kept = list.filterNot(h => bridgedSeqs.contains(h.seq))
          if kept.isEmpty then nodeEventsMap.remove(n) else nodeEventsMap(n) = kept
        }
      ingestHistorySeqs.keysIterator.filter(_._1 == n).toList.foreach(k => ingestHistorySeqs.remove(k))
    }

    // ---- 6. node_events bridge: backfill newly/re-projected nodes from their stored history
    // (ordered by (source_time, event_id) — stable), upsert the batch's inserted + enriched
    // events on nodes projected IN THIS FOREST (history-only events included; never a new node
    // for an unattached event). One row per (node, event); enrichment UPDATES, never duplicates.
    val evMap = ingestEventsByForest.getOrElse(forestId, mutable.Map.empty)
    val eventsByNode = evMap.valuesIterator.toList.groupBy(_.node)
    def bridgeEvent(e: IngestEvent): Unit =
      ingestHistorySeqs.get((e.node, e.id)) match
        case Some(seq) =>
          val updated = IngestProjection.publicEventData(e)
          nodeEventsMap.get(e.node).foreach { list =>
            nodeEventsMap(e.node) = list.map(h =>
              if h.seq == seq then h.copy(data = updated) else h)
          }
        case None =>
          val seq = nodeEventsMap.get(e.node).flatMap(_.map(_.seq).maxOption).getOrElse(0L) + 1
          ingestHistorySeqs((e.node, e.id)) = seq
          val conv = nodes.get(e.node).map(_.conversationId).getOrElse(ConversationId(""))
          nodeEventsMap(e.node) = nodeEventsMap.getOrElse(e.node, Nil) :+ HistoryEvent(
            seq = seq,
            conversationId = conv,
            sourceTime = IngestProjection.millisOf(e.t),
            kind = IngestProjection.wireKind(e.kind),
            data = IngestProjection.publicEventData(e),
          )
    projectedNow.toList.sortBy(_.value).foreach { n =>
      eventsByNode.getOrElse(n, Nil).sortBy(e => (e.t, e.id.value)).foreach(bridgeEvent)
    }
    (result.insertedEvents ++ result.enrichedEvents.map(_.merged))
      .sortBy(e => (e.node.value, e.t, e.id.value))
      .foreach { e =>
        // only nodes projected IN THIS FOREST (a foreign row is never exposed or overwritten)
        if nodes.get(e.node).exists(_.forestId == forestId) then bridgeEvent(e)
      }

    rebuildChildIndex()

    // ---- 7. ONE journal row + head advance + wake-up for the whole changed batch (spec §3.4.6).
    // The conversation hint is the code-point-smallest conversation MATERIALIZED/SYNCED/HIDDEN
    // by this batch — NEVER a pending reservation or an unmaterialized canvas id, and never an
    // authorization.
    val journalConv = materialized.toList.sortBy(_.value).headOption.getOrElse(ConversationId(""))
    appendJournal(forestId, journalConv, "ingest", 0L, 0L, None)

  /**
   * [M3-INGEST-HOOK] confirm-time projection of the STAGED ingest state (spec m3-store.md §6).
   * Runs INSIDE the settling lock hold, after the canonical rows exist: a TARGETED pipeline for
   * the confirmed root + its affected descendants (staged parent-edge closure — NO repeated
   * forest-wide scan of staged rows): projects the staged fields (clocks stay in the ingest
   * tables), the history of the root AND its staged children, with the CREATION's workspace
   * AUTHORITATIVE; no second journal/head/audit, owner/rev stay at the decision-2 auto-claim
   * (the hook NEVER touches them), and the canonical root row is
   * never duplicated.
   */
  private def projectStagedIngest(forestId: ForestId, uuid: String, workspaceId: WorkspaceId): Unit =
    val cid = Creation.canonicalId(uuid)
    val rootNode = NodeId(cid.value)
    val staged = ingestNodeMap(forestId).map(_.toMap).getOrElse(Map.empty)
    // TARGETED closure: the root + its staged descendants via parent edges (fixpoint, stopping
    // at nested Canvas nodes) — the reservation's blast radius, bounded and indexed.
    val childrenByParent = staged.iterator
      .flatMap { case (n, rec) => IngestProjection.parentOf(rec).map(_ -> n) }
      .toList.groupBy(_._1).map { case (p, kids) => p -> kids.map(_._2) }
    val affected = mutable.Set.empty[NodeId]
    affected += rootNode
    val worklist = scala.collection.mutable.Queue.empty[(NodeId, Int)]
    worklist.enqueue((rootNode, 0))
    while worklist.nonEmpty do
      val (n, depth) = worklist.dequeue()
      if depth < IngestProjection.MaxClosureDepth then
        childrenByParent.getOrElse(n, Nil).foreach { c =>
          if !c.value.startsWith(IngestProjection.CanvasPrefix) && affected.add(c) then
            worklist.enqueue((c, depth + 1))
        }
    // Root sync: status/visibility from the staged record + managed precedence (owner/rev
    // untouched — the decision-2 auto-claim record stands).
    val rootRec = staged.get(rootNode)
    val managedRec = ingestManagedByForest.get(forestId)
      .flatMap(_.get(ConversationId(uuid)))
    val hidden = IngestProjection.hidesManaged(managedRec)
    val archived = managedRec.exists(m =>
      m.action == ManagedAction.Archive || m.action == ManagedAction.Delete)
    val rootStatus = IngestProjection.statusForState(rootRec.flatMap(IngestProjection.stateText))
    // M4 preservation (same rule as ensureRoot): the confirm hook never un-archives an
    // archived row and never un-hides a deleted tombstone.
    val preservedArchived = archived || managePreservesFlag(cid)
    val preservedHidden = hidden || manageIsDeleted(cid)
    conversations.get(cid).foreach { c =>
      conversations(cid) = c.copy(status = rootStatus, archived = preservedArchived, hidden = preservedHidden)
    }
    nodes.get(rootNode).foreach { r =>
      nodes(rootNode) = r.copy(status = rootStatus, archived = preservedArchived, hidden = preservedHidden)
    }
    // Staged descendants: inserted/synced under the creation's conversation + workspace (V7
    // AUTHORITATIVE); the parent comes from the staged edge (by closure it is the root or
    // another affected member — a foreign/absent row is never touched).
    affected.toList.filter(_ != rootNode).sortBy(_.value).foreach { n =>
      val rec = staged.getOrElse(n, NodeRecord(0.0, Map.empty))
      val status = IngestProjection.statusForState(IngestProjection.stateText(rec))
      val parentId = IngestProjection.parentOf(rec).filter(affected.contains)
      nodes.get(n) match
        case Some(existing) if existing.forestId != forestId => ()
        case Some(existing) =>
          nodes(n) = existing.copy(
            workspaceId = workspaceId, conversationId = cid, parentId = parentId, status = status)
        case None =>
          nodes(n) = TreeNode(
            id = n, forestId = forestId, workspaceId = workspaceId, conversationId = cid,
            kind = NodeKind.Run, parentId = parentId, status = status,
            archived = false, hidden = false,
            birth = IngestProjection.millisOf(rec.born), severity = 0L)
    }
    rebuildChildIndex()
    // History backfill for the root + every affected descendant (public data only, dedup per
    // event, stable (source_time, event_id) order).
    val evMap = ingestEventsByForest.getOrElse(forestId, mutable.Map.empty)
    val eventsByNode = evMap.valuesIterator.toList.groupBy(_.node)
    affected.toList.sortBy(_.value).foreach { n =>
      eventsByNode.getOrElse(n, Nil).sortBy(e => (e.t, e.id.value)).foreach { e =>
        val key = (e.node, e.id)
        if !ingestHistorySeqs.contains(key) then
          val seq = nodeEventsMap.get(e.node).flatMap(_.map(_.seq).maxOption).getOrElse(0L) + 1
          ingestHistorySeqs(key) = seq
          nodeEventsMap(e.node) = nodeEventsMap.getOrElse(e.node, Nil) :+ HistoryEvent(
            seq = seq,
            conversationId = cid,
            sourceTime = IngestProjection.millisOf(e.t),
            kind = IngestProjection.wireKind(e.kind),
            data = IngestProjection.publicEventData(e),
          )
      }
    }

  // ---- M4 Management interpreter (spec tools/engine/m4-management.md §2; card m4-memory.md) ----
  //
  // Every public operation runs under the SAME single store lock as M1/M2/M3 (the in-memory
  // analogue of the PG transaction + advisory command lock + topology lock). `submitManage`
  // writes NO journal row and advances NO head: the public projection changes only when the
  // worker settles the job (the pending-creation discipline).

  /** The durable manage state of a conversation (absent row = Live). */
  private def manageStateOf(cid: ConversationId): ManageState =
    manageStates.getOrElse(cid, ManageState.Live)

  /** True when a store-level archive/delete keeps the row's `archived` flag true through any
   *  later ingest sync (the deleted tombstone was archived at delete time). */
  private def managePreservesFlag(cid: ConversationId): Boolean =
    val s = manageStateOf(cid)
    s == ManageState.Archived || s == ManageState.Deleted

  /** True for the TERMINAL tombstone: later ingest never un-hides it. */
  private def manageIsDeleted(cid: ConversationId): Boolean =
    manageStateOf(cid) == ManageState.Deleted

  /** An OBSERVER (ingest) Archive managed record for a canvas conversation. The store-level
   *  manage state only ever records the store's OWN archive; an archive delivered through the
   *  M3 ingest path (a native `archived` event) lives here instead. */
  private def observerArchiveRecord(forestId: ForestId, cid: ConversationId): Boolean =
    IngestProjection.canvasUuid(NodeId(cid.value)).exists { uuid =>
      ingestManagedByForest.get(forestId)
        .flatMap(_.get(ConversationId(uuid)))
        .exists(_.action == ManagedAction.Archive)
    }

  /**
   * The SCOPED M4-D2 archive exception predicate: `hidden=true` is backed by a TRUSTED Archive
   * record — the store-level Archived manage state OR an observer ingest Archive managed record.
   * A DELETED tombstone and a GENERIC hidden row (secret conversation, workspace hide, foreign
   * scope) NEVER qualify. This is the ONLY basis on which MyClaims / explicit owner Release /
   * owner manage act on an archived-hidden row (spec m4-management.md §2.5 + card m4-memory.md).
   */
  private def isArchivedHidden(forestId: ForestId, state: ConversationState): Boolean =
    state.hidden &&
      manageStateOf(state.id) != ManageState.Deleted &&
      (manageStateOf(state.id) == ManageState.Archived ||
        observerArchiveRecord(forestId, state.id))

  /** The owner-with-Manage manage exception: the OWNER may still act (delete of an archived
   *  row) on their archived-hidden conversation via a trusted Archive record. Every OTHER core
   *  guard (ownership, stale pin, in-flight, top-level, cascade) still applies — this only
   *  neutralises the generic `hidden` refusal for the owner. */
  private def manageArchiveException(
      forestId: ForestId,
      actor: ActorId,
      state: ConversationState,
  ): Boolean =
    isArchivedHidden(forestId, state) && state.ownership == Ownership.Owned(actor)

  /** The ACTUAL Read+Manage membership fold (shared pure helper; spec §2.0). */
  private def manageAllowed(forestId: ForestId, actor: ActorId, state: ConversationState): Boolean =
    ManageDecision.manageAuthorized(
      membershipIn(forestId, actor, state.workspaceId), actor, state.workspaceId)

  /** The conversation's Root node (an M1 synthetic root or a canonical canvas root). */
  private def rootManageNode(cid: ConversationId): Option[TreeNode] =
    nodes.values.find(n => n.conversationId == cid && n.kind == NodeKind.Root)

  /**
   * Top-level eligibility (the legacy rule, spec §2.1 + management.py eligibility): the root
   * has NO parent — the legacy source is the staged node record's parent clock (`nodes` table),
   * so the walk is SEEDED from the projected parent OR the ingest-staged parent edge — or
   * EVERY ancestor resolves only through hidden nodes/conversations (hidden ancestors never
   * block and never leak). A missing or cyclic parent chain fails CLOSED (not top-level); an
   * unprojected staged ancestor fails closed as a blocking ancestor.
   */
  private def topLevelManage(forestId: ForestId, cid: ConversationId): Boolean =
    rootManageNode(cid) match
      case None => false // no root node at all: fail closed
      case Some(root) =>
        val stagedParent = ingestNodeMap(forestId)
          .flatMap(_.get(root.id))
          .flatMap(IngestProjection.parentOf)
        var cur = root.parentId.orElse(stagedParent)
        var topLevel = true
        var running = true
        val visited = mutable.Set(root.id)
        while running do
          cur match
            case None => running = false
            case Some(pid) if visited.contains(pid) =>
              topLevel = false // corrupt cyclic chain: fail closed
              running = false
            case Some(pid) =>
              visited += pid
              nodes.get(pid) match
                case None =>
                  // Not projected: a staged-only ancestor is observed producer data — fail
                  // closed as a BLOCKING ancestor (it may resolve visible later).
                  topLevel = false
                  running = false
                case Some(p) =>
                  val visibleAncestor = !p.hidden && conversationVisible(p.conversationId)
                  if visibleAncestor then
                    topLevel = false // a VISIBLE ancestor blocks eligibility
                    running = false
                  else cur = p.parentId
        topLevel

  /**
   * Cascade cleanliness (plan §3: "Reject cascades affecting another owner's conversation"):
   * no descendant resolves to ANOTHER owner's conversation. The walk covers BOTH the projected
   * child index AND the ingest-staged parent edges (m3-store.md closure discipline — a nested
   * canvas relationship exists ONLY in the staged edges), is depth-protected with a visited set
   * and FAILS CLOSED beyond [[IngestProjection.MaxClosureDepth]]. The ROOT is always walked; a
   * NESTED canonical canvas is ownership-checked but NOT descended into (an independent
   * projection); a descendant resolving to another owner — a run OR a nested canonical canvas —
   * breaks the cascade.
   */
  private def cascadeCleanManage(forestId: ForestId, cid: ConversationId): Boolean =
    val ownerOpt = conversations.get(cid).flatMap(ownerOf)
    rootManageNode(cid) match
      case None => true // no tree: no descendants to cascade into (the top-level fact decides)
      case Some(root) =>
        // Combined child edges: projected child index PLUS ingest-staged parent links.
        val children = mutable.Map.empty[NodeId, mutable.Buffer[NodeId]]
        childrenIndex.foreach { case (p, kids) =>
          kids.foreach(k => children.getOrElseUpdate(p, mutable.Buffer.empty) += k.id)
        }
        ingestNodeMap(forestId).foreach { staged =>
          staged.foreach { case (n, rec) =>
            IngestProjection.parentOf(rec).foreach(p =>
              children.getOrElseUpdate(p, mutable.Buffer.empty) += n)
          }
        }
        // The conversation a reached node resolves to: a canvas node is its OWN canonical
        // conversation; a projected run carries its projected conversation; a staged-only run
        // resolves through its chain to the root's conversation (fail toward the target owner).
        def conversationOf(nid: NodeId): ConversationId =
          if nid.value.startsWith(IngestProjection.CanvasPrefix) then ConversationId(nid.value)
          else nodes.get(nid).map(_.conversationId).getOrElse(cid)
        val queue = mutable.Queue.empty[(NodeId, Int)]
        queue.enqueue((root.id, 0))
        val visited = mutable.Set.empty[NodeId] // EMPTY at start: the root itself is walked
        var clean = true
        while queue.nonEmpty && clean do
          val (nid, depth) = queue.dequeue()
          if depth > IngestProjection.MaxClosureDepth then
            clean = false // beyond the closure bound: fail CLOSED (never silently truncate)
          else if !visited.contains(nid) then
            visited += nid
            val isRoot = nid == root.id
            val nestedCanvas = !isRoot && nid.value.startsWith(IngestProjection.CanvasPrefix)
            // A descendant (run OR nested canonical canvas) resolving to ANOTHER owner's
            // conversation breaks the cascade.
            conversations.get(conversationOf(nid)).flatMap(ownerOf) match
              case Some(by) if ownerOpt.exists(_ != by) => clean = false
              case _ =>
                if !nestedCanvas then
                  children.getOrElse(nid, Nil).foreach(c => queue.enqueue((c, depth + 1)))
        clean

  /** True while a management job for the target is DISPATCHED or UNCERTAIN (queued never
   *  blocks). `exclude` drops the calling job itself from the in-flight fold (dispatch guard). */
  private def manageInFlight(
      forestId: ForestId,
      cid: ConversationId,
      exclude: Option[(ActorId, CommandId)],
  ): Boolean =
    manageJobs.values.exists(j =>
      j.forestId == forestId && j.conversationId == cid &&
        ManageJobState.blocksTransfer(j.state) &&
        exclude.forall { case (a, c) => !(j.actor == a && j.commandId == c) })

  private def manageFacts(
      forestId: ForestId,
      cid: ConversationId,
      exclude: Option[(ActorId, CommandId)],
  ): ManageFacts =
    ManageFacts(
      manageState = manageStateOf(cid),
      topLevel = topLevelManage(forestId, cid),
      cascadeClean = cascadeCleanManage(forestId, cid),
      inFlight = manageInFlight(forestId, cid, exclude),
    )

  private def manageJobView(j: ManageJobRow): ManageJob =
    ManageJob(
      forestId = j.forestId, conversationId = j.conversationId, actor = j.actor,
      action = j.action, commandId = j.commandId, observedRev = j.observedRev,
      state = j.state, attempt = j.attempt, queuedAt = j.queuedAt,
      dispatchedAt = j.dispatchedAt, reason = j.reason,
    )

  /** The per-target decision on CURRENT facts (shared pure fold; spec §2.2 order). */
  private def decideManageTarget(request: ManageRequest, target: ManageTarget): ManageResult =
    conversations.get(target.conversationId) match
      case None => ManageResult(target, ManageOutcome.Unavailable)
      case Some(state) =>
        val facts = manageFacts(request.forestId, target.conversationId, None)
        // M4-D2 SCOPED archive exception: the OWNER (holding Manage) may still act on their
        // archived-hidden conversation via a trusted Archive record — above all the DELETE of an
        // archived row. This only neutralises the generic `hidden` refusal FOR THE OWNER; every
        // other core guard (authorization, ownership, stale pin, in-flight, top-level, cascade)
        // still applies unchanged. A non-owner, a generic hidden row and a deleted tombstone
        // never reach this path (they answer Unavailable as before).
        val effectiveState =
          if manageArchiveException(request.forestId, request.actor, state)
          then state.copy(hidden = false)
          else state
        val outcome = ManageDecision.decide(
          effectiveState, request.actor, request.action, target,
          manageAllowed(request.forestId, request.actor, state), facts)
        ManageResult(
          target, outcome,
          if ManageOutcome.isAccepted(outcome) then Some(ManageJobState.Queued) else None)

  /** Replay/lookup re-authorisation PER TARGET (spec §2.4): a target whose access was lost
   *  answers Unavailable with jobState None — the recorded outcome of a revoked target is
   *  never disclosed; accessible targets carry their RE-AUTHORISED current job state. */
  private def replayManageReceipt(row: ManageReceiptRow): ManageReply =
    val results = row.outcomes.map { case (t, outcome) =>
      conversations.get(t.conversationId) match
        // M4-D2 PARITY (receipts): the CURRENT Read+Manage access is always required
        // (deny-by-default — a newly unauthorized target is NEVER disclosed), and a hidden
        // row stays disclosed ONLY via the two scoped exceptions: (a) the SAME trusted
        // owner-Archive exception the manage decision and myClaims use — the requester's OWN
        // conversation archived by a trusted Archive record keeps its receipt visible (the
        // archive is the confirmed effect the receipt confirms; NEVER after an owner release
        // — the owner check fails once ownership is gone); (b) the M4-C3 applied-DELETE
        // exception below. A GENERIC hidden row / a foreign owner stays strictly Unavailable.
        case Some(state)
          if manageAllowed(row.forestId, row.actor, state) &&
            (!state.hidden ||
              manageArchiveException(row.forestId, row.actor, state) ||
              deleteReceiptException(row, state, t, outcome)) =>
          ManageResult(
            t, outcome,
            manageJobs
              .get((row.forestId, row.actor, row.commandId, t.conversationId))
              .map(_.state))
        case _ => ManageResult(t, ManageOutcome.Unavailable, None)
    }
    ManageReply(row.commandId, row.action, replayed = true, results)

  /** M4-C3 INTEGRATION (applied-DELETE disclosure): the requester may learn their OWN applied
   *  delete ONLY via the EXACT original accepted Delete receipt — matching command+target+
   *  revision, a terminal Applied job at the same revision, and the same preserved owner
   *  revision on the trusted Deleted tombstone (the current Read+Manage access is checked at
   *  the call site) — so the UI never reports hidden after confirmation without the applied
   *  job status. The tombstone itself is NEVER disclosed (no MyClaim / row facts / history —
   *  the receipt only); fresh submissions for a hidden deleted target stay Unavailable for
   *  either action; unknown/foreign ids and generic hidden targets stay strictly opaque. PG
   *  mirrors the same branch in `receiptHiddenExceptionPG`. */
  private def deleteReceiptException(
      row: ManageReceiptRow,
      state: ConversationState,
      target: ManageTarget,
      outcome: ManageOutcome,
  ): Boolean =
    outcome match
      case ManageOutcome.Accepted(rev) if rev == target.observedRev =>
        row.action == ManageAction.Delete &&
          manageJobs
            .get((row.forestId, row.actor, row.commandId, target.conversationId))
            .exists(job =>
              job.state == ManageJobState.Applied && job.observedRev == target.observedRev) &&
          manageStateOf(target.conversationId) == ManageState.Deleted &&
          state.ownership == Ownership.Owned(row.actor) &&
          state.claimRev == target.observedRev
      case _ => false

  def submitManage(request: ManageRequest, nowMillis: Long): ManageReply =
    lock.lock()
    try
      // 1. Shape validation BEFORE anything is reserved (spec §2.1 step 1).
      ManageRequest.validate(request)
      val key = (request.forestId, request.actor, request.commandId)
      // 2. Shared command-key space, BOTH directions (claims/creations/refusals/explanations).
      if commandKeyTaken(request.forestId, request.actor, request.commandId,
          CommandKeyFamily.Manage) then
        throw new CommandIdReuse(request.commandId)
      // The feature switch is enforced HERE (server/worker boundary): a DISABLED feature
      // refuses every request with Unavailable BEFORE any reservation (spec §2.0). Nothing
      // is stored, so the key stays free for a later enabled injection.
      if !manageConfig.enabled then
        ManageReply(
          request.commandId, request.action, replayed = false,
          request.targets.map(t => ManageResult(t, ManageOutcome.Unavailable)))
      else
        manageReceipts.get(key) match
          case Some(row) =>
            // Identical input (EXACT stored fields, order-sensitive) replays the recorded
            // reply after per-target re-authorisation; a reordered/edited batch is reuse.
            if !ManageRequest.matches(request, row.action, row.targets) then
              throw new CommandIdReuse(request.commandId)
            else replayManageReceipt(row)
          case None =>
            val results = request.targets.map(t => decideManageTarget(request, t))
            // Persist queued jobs (one per Accepted target; Noop queues NOTHING), audit rows
            // and the receipt together. NO journal/head here (the effect applies at settle).
            results.zip(request.targets).foreach { case (r, t) =>
              r.outcome match
                case ManageOutcome.Accepted(_) =>
                  manageJobs((request.forestId, request.actor, request.commandId, t.conversationId)) =
                    ManageJobRow(
                      forestId = request.forestId, conversationId = t.conversationId,
                      actor = request.actor, action = request.action,
                      commandId = request.commandId, observedRev = t.observedRev,
                      state = ManageJobState.Queued, attempt = 0L,
                      queuedAt = nowMillis, dispatchedAt = None, reason = None)
                case _ => ()
              auditSeq += 1
              auditLog += AuditEntry(
                seq = auditSeq, forestId = request.forestId, actor = request.actor,
                conversationId = t.conversationId, commandId = request.commandId,
                outcomeKind = ManageOutcome.wireKey(r.outcome),
                revBefore = ManageOutcome.revision(r.outcome),
                revAfter = ManageOutcome.revision(r.outcome))
            }
            manageReceipts(key) = ManageReceiptRow(
              request.forestId, request.actor, request.commandId, request.action,
              request.targets, ManageRequest.inputFingerprint(request),
              results.map(r => (r.target, r.outcome)))
            ManageReply(request.commandId, request.action, replayed = false, results)
    finally lock.unlock()

  def manageReceipt(
      actor: ActorId,
      forestId: ForestId,
      commandId: CommandId,
  ): Option[ManageReply] =
    lock.lock()
    try
      // Requester-only: the re-authorised replay, or None when the actor may see NONE of it
      // (every target lost access) — never a leak of the recorded outcomes.
      manageReceipts.get((forestId, actor, commandId))
        .map(replayManageReceipt)
        .filter(_.results.exists(_.outcome != ManageOutcome.Unavailable))
    finally lock.unlock()

  def myClaims(
      actor: ActorId,
      forestId: ForestId,
      afterConversationId: Option[ConversationId],
      limit: Int,
  ): List[MyClaim] =
    val bounded = ManageDecision.validateMyClaimsLimit(limit)
    lock.lock()
    try
      // Minimal entries: owned conversations only, ACTIVE + ARCHIVED, Read access required,
      // keyset-paginated. M4-D2 SCOPED exception: an archived row stays visible to its OWNER
      // even when hidden=true, via a TRUSTED Archive record (store-level Archived manage state
      // OR an observer ingest Archive). A GENERIC hidden live row and a DELETED tombstone are
      // NEVER disclosed. This mirrors the shared ManageDecision.myClaim fold with the archive
      // case scoped to the owner (the Pg interpreter mirrors the same exception).
      val claims = conversations.values.toList
        .filter(c => canRead(forestId, actor, c.workspaceId))
        .flatMap { c =>
          val ms = manageStateOf(c.id)
          if ms == ManageState.Deleted then None // tombstone: never disclosed
          else c.ownership match
            case Ownership.Owned(by) if by == actor =>
              if c.hidden && !isArchivedHidden(forestId, c) then None // generic hidden: never
              else
                val archived = ms == ManageState.Archived || observerArchiveRecord(forestId, c.id)
                val claimState =
                  if archived then MyClaimState.Archived else MyClaimState.Active
                Some(MyClaim(c.id, c.workspaceId, actor, c.claimRev, claimState))
            case _ => None
        }
      ManageDecision.myClaimsPage(claims, afterConversationId, bounded)
    finally lock.unlock()

  def takeManageWork(forestId: ForestId, limit: Int, nowMillis: Long): List[ManageJob] =
    lock.lock()
    try
      val bounded = ManageDecision.validateTakeLimit(limit)
      // Bounded ORDERED dequeue: oldest queued first, deterministic tie-break (spec §2.5).
      val candidates = manageJobs.values
        .filter(j => j.forestId == forestId && j.state == ManageJobState.Queued)
        .toList
        .sortBy(j => (j.queuedAt, j.conversationId.value))
        .take(bounded)
      val jobs = List.newBuilder[ManageJob]
      candidates.foreach { row =>
        // GUARD RECHECK just before the effect is handed out, serialized against committed
        // revokes (single lock hold): re-run the pure decision on CURRENT facts (grants,
        // ownership, pinned revision, lifecycle, top-level, cascade, hidden; the job's own
        // state is excluded from the in-flight fold). Anything but a fresh Accepted CANCELS
        // the job HERE — cancelled work never reaches the adapter.
        val holds = conversations.get(row.conversationId) match
          case Some(state) =>
            val facts = manageFacts(
              row.forestId, row.conversationId, Some((row.actor, row.commandId)))
            // M4-D2 SCOPED archive exception: the dispatch guard recheck MUST mirror the
            // submit-time decision (decideManageTarget); else an owner Delete of an
            // archived-hidden row — accepted at submit via the trusted-Archive exception —
            // is wrongly CANCELLED here on the generic `hidden` refusal (the later settle
            // would then answer Stale). Scoped to owner + trusted archive record only.
            val effectiveState =
              if manageArchiveException(row.forestId, row.actor, state)
              then state.copy(hidden = false)
              else state
            ManageDecision.decide(
              effectiveState, row.actor, row.action,
              ManageTarget(row.conversationId, row.observedRev),
              manageAllowed(row.forestId, row.actor, state), facts) match
              case ManageOutcome.Accepted(_) => true
              case _                         => false
          case None => false
        if holds then
          val attempt = row.attempt + 1L
          manageJobs((row.forestId, row.actor, row.commandId, row.conversationId)) =
            row.copy(
              state = ManageJobState.Dispatched, attempt = attempt,
              dispatchedAt = Some(nowMillis))
          jobs += manageJobView(manageJobs(
            (row.forestId, row.actor, row.commandId, row.conversationId)))
        else cancelManageJob(row, nowMillis)
      }
      jobs.result()
    finally lock.unlock()

  /** Cancel a queued job on a failed guard (terminal, audited, reason accessRevoked). */
  private def cancelManageJob(row: ManageJobRow, nowMillis: Long): Unit =
    manageJobs((row.forestId, row.actor, row.commandId, row.conversationId)) =
      row.copy(state = ManageJobState.Cancelled, reason = Some(Explanation.AccessRevokedReason))
    auditSeq += 1
    auditLog += AuditEntry(
      seq = auditSeq, forestId = row.forestId, actor = row.actor,
      conversationId = row.conversationId, commandId = row.commandId,
      outcomeKind = ManageJobState.wireKey(ManageJobState.Cancelled),
      revBefore = row.observedRev, revAfter = row.observedRev)

  def manageAbandoned(
      forestId: ForestId,
      dispatchedThroughMillis: Long,
      limit: Int,
  ): List[ManageJob] =
    lock.lock()
    try
      val bounded = ManageDecision.validateTakeLimit(limit)
      // READ-ONLY recovery (spec §2.5): DISPATCHED/UNCERTAIN jobs at/before the threshold,
      // ordered by dispatch age then conversation id, with the ALREADY-ASSIGNED attempt
      // tokens. Transfers of the target stay BLOCKED while these are unresolved.
      manageJobs.values
        .filter(j =>
          j.forestId == forestId && ManageJobState.blocksTransfer(j.state) &&
            j.dispatchedAt.exists(_ <= dispatchedThroughMillis))
        .toList
        .sortBy(j => (j.dispatchedAt.getOrElse(Long.MaxValue), j.conversationId.value))
        .take(bounded)
        .map(manageJobView)
    finally lock.unlock()

  def settleManage(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      conversationId: ConversationId,
      expectedAttempt: Long,
      outcome: ManageSettleOutcome,
      nowMillis: Long,
  ): ManageSettleReply =
    lock.lock()
    try
      manageJobs.get((forestId, actor, commandId, conversationId)) match
        case None => ManageSettleReply.Unknown
        case Some(row) =>
          // CAS: the exact attempt token of a DISPATCHED job — or an UNCERTAIN job under the
          // SAME token (the guarded re-settle of an abandoned dispatch, spec §2.5). Terminal
          // states absorb and attempts are monotonic, so a duplicate or old-token settle can
          // never re-match (no ABA).
          if row.attempt != expectedAttempt ||
            (row.state != ManageJobState.Dispatched && row.state != ManageJobState.Uncertain)
          then ManageSettleReply.Stale
          else
            outcome match
              case ManageSettleOutcome.Applied => applyManageEffect(row, nowMillis)
              case ManageSettleOutcome.Rejected(reason) =>
                commitManageSettle(row, ManageJobState.Cancelled, Some(reason), nowMillis)
                // Committed settle (the job is terminally cancelled; NO effect, NO journal).
                // NOTE (m4-memory.md §5): the closed reply enum carries only Applied(action)/
                // Stale/Unknown — a committed Rejected/Uncertain settle answers Applied(action)
                // with the job's action; the DURABLE job state (Cancelled/Uncertain) is the
                // authoritative discriminator (manageReceipt jobState / manageAbandoned).
                ManageSettleReply.Applied(row.action)
              case ManageSettleOutcome.Uncertain(reason) =>
                commitManageSettle(row, ManageJobState.Uncertain, Some(reason), nowMillis)
                ManageSettleReply.Applied(row.action)
    finally lock.unlock()

  /**
   * Emit a confirmed LOCAL management action into the ingest managed table (card m4-memory.md
   * §3): the canonical uuid key, seconds granularity, `eventId=None` (a confirmed LOCAL record
   * wins exact time ties — the M3 managed precedence). [[ManagedPrecedence]] decides
   * supersession: Delete is terminal (never replaced); a strictly NEWER observer record still
   * supersedes on the next ingest sync. A NON-canvas conversation has no uuid key (the
   * store-level manage state is its only record), so nothing is emitted for it.
   */
  private def emitLocalManagedAction(
      forestId: ForestId,
      cid: ConversationId,
      action: ManagedAction,
      nowMillis: Long,
  ): Unit =
    IngestProjection.canvasUuid(NodeId(cid.value)).foreach { uuid =>
      val convKey = ConversationId(uuid)
      val manMap = ingestManagedByForest.getOrElseUpdate(forestId, mutable.Map.empty)
      val incoming = ManagedRecord(convKey, action, nowMillis.toDouble / 1000.0, None)
      manMap(convKey) = ManagedPrecedence.recordAfter(manMap.get(convKey), incoming)
    }

  /** The exactly-once effect commit (spec §2.3): archive hides history (owner/rev preserved),
   *  delete writes the terminal tombstone (owner/rev PRESERVED exactly); audit + journal +
   *  head + wake-up in the same hold. The journal op is the action wire key; revBefore =
   *  revAfter = the preserved revision; ownerAfter = the preserved owner. */
  private def applyManageEffect(row: ManageJobRow, nowMillis: Long): ManageSettleReply =
    val cid = row.conversationId
    val prior = manageStateOf(cid)
    val effect = ManageDecision.effect(row.action, prior, ManageOutcome.Accepted(row.observedRev))
    conversations.get(cid).foreach { c =>
      effect match
        case ManageEffect.Archive =>
          // M4-D2: an explicit archive HIDES the row (M3 managed-archive parity) — it leaves
          // lookups/windows/resolve/history. Owner MyClaims + explicit Release keep a SCOPED
          // exception via the trusted Archive record; a confirmed LOCAL managed action is
          // emitted so the M3 ingest path observes the archive with the right precedence.
          conversations(cid) = c.copy(archived = true, hidden = true)
          manageStates(cid) = ManageState.Archived
          historyHidden += cid
          emitLocalManagedAction(row.forestId, cid, ManagedAction.Archive, nowMillis)
        case ManageEffect.Delete =>
          // Terminal tombstone: hidden=true, owner/rev preserved exactly; the archived flag
          // stays true (delete of a live row is archived+hidden, the M3 managed precedence).
          conversations(cid) = c.copy(archived = true, hidden = true)
          manageStates(cid) = ManageState.Deleted
          historyHidden += cid
          emitLocalManagedAction(row.forestId, cid, ManagedAction.Delete, nowMillis)
        case ManageEffect.NoChange => ()
      val preservedRev = c.claimRev
      val preservedOwner = ownerOf(c)
      auditSeq += 1
      auditLog += AuditEntry(
        seq = auditSeq, forestId = row.forestId, actor = row.actor,
        conversationId = cid, commandId = row.commandId,
        outcomeKind = ManageJobState.wireKey(ManageJobState.Applied),
        revBefore = preservedRev, revAfter = preservedRev)
      appendJournal(
        row.forestId, cid, ManageAction.wireKey(row.action),
        preservedRev, preservedRev, preservedOwner)
    }
    manageJobs((row.forestId, row.actor, row.commandId, cid)) =
      row.copy(state = ManageJobState.Applied)
    ManageSettleReply.Applied(row.action)

  private def commitManageSettle(
      row: ManageJobRow,
      state: ManageJobState,
      reason: Option[String],
      nowMillis: Long,
  ): Unit =
    manageJobs((row.forestId, row.actor, row.commandId, row.conversationId)) =
      row.copy(state = state, reason = reason)
    auditSeq += 1
    auditLog += AuditEntry(
      seq = auditSeq, forestId = row.forestId, actor = row.actor,
      conversationId = row.conversationId, commandId = row.commandId,
      outcomeKind = ManageJobState.wireKey(state),
      revBefore = row.observedRev, revAfter = row.observedRev)

  // ---- M4 Explanation interpreter (spec m4-management.md §4; card m4-memory.md) ------------
  //
  // Configured (default DISABLED, fail-closed), request-only, bounded, synthetic: the store
  // performs NO external action and schedules NOTHING. Event identity is the OPAQUE DECIMAL
  // node_events.seq (validated by ExplanationRequest.validate); the interpreter parses it to
  // match the per-node seq rows — the core never does.

  private def explanationViewOf(j: ExplanationJobRow): ExplanationView =
    ExplanationView(
      forestId = j.forestId, commandId = j.commandId,
      conversationId = j.conversationId, nodeId = j.nodeId, eventSeq = j.eventSeq,
      requestedBy = j.requestedBy, state = j.state, createdAt = j.createdAt,
      updatedAt = j.updatedAt, attempt = j.attempt, reason = j.reason, report = j.report)

  private def explanationJobOf(j: ExplanationJobRow): ExplanationJob =
    ExplanationJob(
      forestId = j.forestId, commandId = j.commandId,
      conversationId = j.conversationId, nodeId = j.nodeId, eventSeq = j.eventSeq,
      requestedBy = j.requestedBy, attempt = j.attempt, createdAt = j.createdAt,
      dispatchedAt = j.dispatchedAt, diagnostic = j.diagnostic)

  /** Read-guard membership for the request: the conversation's workspace when it exists,
   *  else the actor's membership anywhere in the forest (fail-closed toward Unauthorized). */
  private def explanationMembership(
      forestId: ForestId,
      actor: ActorId,
      cid: ConversationId,
  ): Option[Membership] =
    conversations.get(cid) match
      case Some(c) => membershipIn(forestId, actor, c.workspaceId)
      case None    => memberships.find(m => m.forestId == forestId && m.actor == actor)

  /**
   * The failure signal of ONE stored (bridged/seeded) history event. Tool errors and tool
   * diagnostics carry their kind directly; an OUTCOME event is refined to an ACTUAL failure by
   * checking whether THAT VERY EVENT is a failed outcome (state=failed on the original ingest
   * record) — NOT the node's aggregate failed marker (any outcome on the node could have set
   * that marker, so a healthy outcome sharing a node with a failed one is NOT a failure). Every
   * other kind carries NO failure signal.
   */
  private def failureSignalOf(
      forestId: ForestId,
      nodeId: NodeId,
      event: HistoryEvent,
  ): Option[DiagnosticKind] =
    event.kind match
      case "tool error"      => Some(DiagnosticKind.ToolError)
      case "tool diagnostic" => Some(DiagnosticKind.ToolDiagnostic)
      case "outcome" =>
        // Event-specific refinement: reverse-map (node, bridged seq) to the ORIGINAL ingest
        // event and require that exact event to be a failed outcome.
        val originalEventId = ingestHistorySeqs.collectFirst {
          case ((n, id), s) if n == nodeId && s == event.seq => id
        }
        val original = originalEventId.flatMap(id => ingestEventMap(forestId).flatMap(_.get(id)))
        val isFailedOutcome = original.exists { e =>
          e.kind == EventKind.Outcome && (e.data match {
            case EventData.Fields(f, _) => f.state.contains(RunState.Failed)
            case _                     => false
          })
        }
        if isFailedOutcome then Some(DiagnosticKind.FailedOutcome) else None
      case _ => None

  private def explanationFactsOf(
      forestId: ForestId,
      actor: ActorId,
      cid: ConversationId,
      nodeId: NodeId,
      eventSeq: EventId,
  ): ExplanationFacts =
    val seqOpt = eventSeq.value.toLongOption // digits-only, <= 18 chars: always representable
    val event = nodeEventsMap
      .getOrElse(nodeId, Nil)
      .find(h => seqOpt.exists(_.equals(h.seq)))
    // The node CARRYING the event must be visible to the requester (same forest, not hidden,
    // Read on its workspace). A node that is NOT projected (staged-only) is not blocked here —
    // the event's own conversation binding (eventInConversation) is the guard. Folded into
    // eventExists so a hidden/unauthorized node answers EventNotFound (no evidence leak).
    val nodeVisible = nodes.get(nodeId) match
      case None    => true
      case Some(n) => n.forestId == forestId && !n.hidden && canRead(forestId, actor, n.workspaceId)
    ExplanationFacts(
      conversationExists = conversations.contains(cid),
      // Hidden conversations, ARCHIVED rows and deleted tombstones are never explainable (no
      // hidden leak; an archive hides the whole conversation from explanation as well).
      conversationVisible = conversations.get(cid).exists(c =>
        !c.hidden && manageStateOf(cid) != ManageState.Deleted &&
          manageStateOf(cid) != ManageState.Archived),
      eventExists = event.isDefined && nodeVisible,
      // The event must belong to THIS conversation (no cross-conversation evidence leak).
      eventInConversation = event.exists(_.conversationId == cid),
      eventIsFailure = event.exists(e => failureSignalOf(forestId, nodeId, e).isDefined))

  /** The SAFE CLOSED diagnostic for a dispatch job: the kind plus the bounded public
   *  activity/state signals from the node's winning record — never raw producer data,
   *  payloads or credentials. Fields are defensively bounded to MaxFieldChars (a derived
   *  closed signal, not evidence). */
  private def buildDiagnostic(
      forestId: ForestId,
      nodeId: NodeId,
      kindWire: String,
  ): ExplanationDiagnostic =
    val kind = kindWire match
      case "tool error"      => DiagnosticKind.ToolError
      case "tool diagnostic" => DiagnosticKind.ToolDiagnostic
      case _                 => DiagnosticKind.FailedOutcome
    def boundedText(key: FieldKey): Option[String] =
      ingestNodeMap(forestId)
        .flatMap(_.get(nodeId))
        .flatMap(_.fields.get(key))
        .map(_.value) // NodeRecord.fields holds FieldClock (winning-record wrapper) -> FieldValue
        .flatMap {
          case FieldValue.Text(v) if v.length <= ExplanationDiagnostic.MaxFieldChars => Some(v)
          case FieldValue.Text(v) => Some(v.take(ExplanationDiagnostic.MaxFieldChars))
          case _ => None
        }
    ExplanationDiagnostic(
      kind = kind,
      activity = boundedText(FieldKey.Activity),
      state = boundedText(FieldKey.State),
      step = None, operation = None, phase = None)

  def requestExplanation(
      request: ExplanationRequest,
      nowMillis: Long,
  ): ExplanationViewOrRefusal =
    lock.lock()
    try
      // Shape validation BEFORE anything is reserved (opaque decimal seq shape included).
      ExplanationRequest.validate(request)
      val key = (request.forestId, request.actor, request.commandId)
      if commandKeyTaken(request.forestId, request.actor, request.commandId,
          CommandKeyFamily.Explain) then
        throw new CommandIdReuse(request.commandId)
      explanationJobs.get(key) match
        case Some(row) =>
          // Identical input: re-check access; the recorded view is returned only while the
          // guards still hold (a revoked job discloses nothing); different input is reuse.
          if !ExplanationRequest.matches(request, row.conversationId, row.nodeId, row.eventSeq) then
            throw new CommandIdReuse(request.commandId)
          else
            val refusal = ExplanationGuards.decide(
              explanationConfig,
              explanationMembership(request.forestId, request.actor, row.conversationId),
              explanationFactsOf(
                request.forestId, request.actor, row.conversationId, row.nodeId, row.eventSeq))
            refusal match
              case Some(r) => ExplanationViewOrRefusal.Refused(r, replayed = true)
              case None    => ExplanationViewOrRefusal.Job(explanationViewOf(row))
        case None =>
          explanationRefusals.get(key) match
            case Some(ref) =>
              if !ExplanationRequest.matches(request, ref.conversationId, ref.nodeId, ref.eventSeq) then
                throw new CommandIdReuse(request.commandId)
              // A private refusal receipt is bound to its input forever: the same input after
              // a grant NEVER silently becomes a job (spec §4.6); a corrected attempt is a
              // NEW explicit command.
              ExplanationViewOrRefusal.Refused(ref.refusal, replayed = true)
            case None =>
              val facts = explanationFactsOf(
                request.forestId, request.actor,
                request.conversationId, request.nodeId, request.eventSeq)
              ExplanationGuards.decide(
                explanationConfig,
                explanationMembership(request.forestId, request.actor, request.conversationId),
                facts) match
                case Some(refusal) =>
                  // Private refusal receipt + audit: no job, no disclosure; disabled wins
                  // over every other guard (the pure fold decides that order).
                  explanationRefusals(key) = ExplanationRefusalRow(
                    request.forestId, request.actor, request.commandId,
                    request.conversationId, request.nodeId, request.eventSeq,
                    refusal, nowMillis)
                  auditSeq += 1
                  auditLog += AuditEntry(
                    seq = auditSeq, forestId = request.forestId, actor = request.actor,
                    conversationId = request.conversationId, commandId = request.commandId,
                    outcomeKind = darkforest.core.management.ExplanationRefusal.wireKey(refusal),
                    revBefore = 0L, revAfter = 0L)
                  ExplanationViewOrRefusal.Refused(refusal, replayed = false)
                case None =>
                  val event = nodeEventsMap
                    .getOrElse(request.nodeId, Nil)
                    .find(h => request.eventSeq.value.toLongOption.exists(_.equals(h.seq)))
                  val kindWire = event.map(_.kind).getOrElse("")
                  val row = ExplanationJobRow(
                    forestId = request.forestId, requestedBy = request.actor,
                    commandId = request.commandId, conversationId = request.conversationId,
                    nodeId = request.nodeId, eventSeq = request.eventSeq,
                    state = ExplanationState.Pending, attempt = 0L,
                    createdAt = nowMillis, updatedAt = nowMillis,
                    dispatchedAt = None, reason = None, report = None,
                    diagnostic = buildDiagnostic(request.forestId, request.nodeId, kindWire))
                  explanationJobs(key) = row
                  auditSeq += 1
                  auditLog += AuditEntry(
                    seq = auditSeq, forestId = request.forestId, actor = request.actor,
                    conversationId = request.conversationId, commandId = request.commandId,
                    outcomeKind = ExplanationState.wireKey(ExplanationState.Pending),
                    revBefore = 0L, revAfter = 0L)
                  ExplanationViewOrRefusal.Job(explanationViewOf(row))
    finally lock.unlock()

  def explanationStatus(
      actor: ActorId,
      forestId: ForestId,
      commandId: CommandId,
  ): Option[ExplanationView] =
    lock.lock()
    try
      // Requester-only, re-authorised per call: the Read guard must still hold AND the
      // conversation must still be visible. None never leaks a state, report or revision.
      explanationJobs.get((forestId, actor, commandId)).flatMap { row =>
        val ok = conversations.get(row.conversationId).exists(c =>
          !c.hidden && manageStateOf(row.conversationId) != ManageState.Deleted &&
            manageStateOf(row.conversationId) != ManageState.Archived &&
            membershipIn(forestId, actor, c.workspaceId)
              .exists(_.grants.contains(StoreGrant.Read)))
        if ok then Some(explanationViewOf(row)) else None
      }
    finally lock.unlock()

  def takeExplanationWork(forestId: ForestId, limit: Int, nowMillis: Long): List[ExplanationJob] =
    lock.lock()
    try
      val bounded = ExplanationGuards.validateTakeLimit(limit)
      // Bounded ORDERED dequeue (createdAt, conversationId, eventSeq); guards RECHECKED just
      // before the effect is handed out — a revoked job is cancelled here and never dispatched.
      val candidates = explanationJobs.values
        .filter(j => j.forestId == forestId && j.state == ExplanationState.Pending)
        .toList
        .sortBy(j => (j.createdAt, j.conversationId.value, j.eventSeq.value))
        .take(bounded)
      val jobs = List.newBuilder[ExplanationJob]
      candidates.foreach { row =>
        val key = (row.forestId, row.requestedBy, row.commandId)
        val refusal = ExplanationGuards.decide(
          explanationConfig,
          explanationMembership(row.forestId, row.requestedBy, row.conversationId),
          explanationFactsOf(
            row.forestId, row.requestedBy, row.conversationId, row.nodeId, row.eventSeq))
        if refusal.isDefined then
          explanationJobs(key) = row.copy(
            state = ExplanationState.Failed,
            reason = Some(Explanation.AccessRevokedReason),
            updatedAt = nowMillis)
          auditSeq += 1
          auditLog += AuditEntry(
            seq = auditSeq, forestId = row.forestId, actor = row.requestedBy,
            conversationId = row.conversationId, commandId = row.commandId,
            outcomeKind = ExplanationState.wireKey(ExplanationState.Failed),
            revBefore = 0L, revAfter = 0L)
        else
          val attempt = row.attempt + 1L
          val dispatched = row.copy(
            state = ExplanationState.Dispatched, attempt = attempt,
            dispatchedAt = Some(nowMillis), updatedAt = nowMillis)
          explanationJobs(key) = dispatched
          jobs += explanationJobOf(dispatched)
      }
      jobs.result()
    finally lock.unlock()

  def explanationAbandoned(
      forestId: ForestId,
      dispatchedThroughMillis: Long,
      limit: Int,
  ): List[ExplanationJob] =
    lock.lock()
    try
      val bounded = ExplanationGuards.validateTakeLimit(limit)
      // READ-ONLY recovery: DISPATCHED jobs at/before the threshold with the ALREADY-ASSIGNED
      // attempt tokens; ordered by dispatch age, then (conversationId, eventSeq).
      explanationJobs.values
        .filter(j =>
          j.forestId == forestId && j.state == ExplanationState.Dispatched &&
            j.dispatchedAt.exists(_ <= dispatchedThroughMillis))
        .toList
        .sortBy(j =>
          (j.dispatchedAt.getOrElse(Long.MaxValue), j.conversationId.value, j.eventSeq.value))
        .take(bounded)
        .map(explanationJobOf)
    finally lock.unlock()

  def settleExplanation(
      forestId: ForestId,
      actor: ActorId,
      commandId: CommandId,
      expectedAttempt: Long,
      outcome: ExplanationSettleOutcome,
      nowMillis: Long,
  ): ExplanationSettleReply =
    lock.lock()
    try
      explanationJobs.get((forestId, actor, commandId)) match
        case None => ExplanationSettleReply.Unknown
        case Some(row) =>
          // CAS: the exact dispatched attempt; terminal states absorb (no ABA).
          if row.state != ExplanationState.Dispatched || row.attempt != expectedAttempt then
            ExplanationSettleReply.Stale
          else
            outcome match
              case ExplanationSettleOutcome.Failed(reason) =>
                explanationJobs((forestId, actor, commandId)) = row.copy(
                  state = ExplanationState.Failed, reason = Some(reason),
                  updatedAt = nowMillis)
                auditSeq += 1
                auditLog += AuditEntry(
                  seq = auditSeq, forestId = forestId, actor = actor,
                  conversationId = row.conversationId, commandId = commandId,
                  outcomeKind = ExplanationState.wireKey(ExplanationState.Failed),
                  revBefore = 0L, revAfter = 0L)
                ExplanationSettleReply.Settled(ExplanationState.Failed)
              case ExplanationSettleOutcome.Ready(report) =>
                // Bound-check against the INJECTED config: an over-bounded report is recorded
                // as a bounded Failed — never truncated silently, never stored whole.
                try
                  ExplanationReport.check(report, explanationConfig)
                  explanationJobs((forestId, actor, commandId)) = row.copy(
                    state = ExplanationState.Ready, report = Some(report),
                    updatedAt = nowMillis)
                  auditSeq += 1
                  auditLog += AuditEntry(
                    seq = auditSeq, forestId = forestId, actor = actor,
                    conversationId = row.conversationId, commandId = commandId,
                    outcomeKind = ExplanationState.wireKey(ExplanationState.Ready),
                    revBefore = 0L, revAfter = 0L)
                  ExplanationSettleReply.Settled(ExplanationState.Ready)
                catch
                  case _: darkforest.core.management.ExplanationBoundError =>
                    explanationJobs((forestId, actor, commandId)) = row.copy(
                      state = ExplanationState.Failed,
                      reason = Some(Explanation.BoundsExceededReason),
                      updatedAt = nowMillis)
                    auditSeq += 1
                    auditLog += AuditEntry(
                      seq = auditSeq, forestId = forestId, actor = actor,
                      conversationId = row.conversationId, commandId = commandId,
                      outcomeKind = ExplanationState.wireKey(ExplanationState.Failed),
                      revBefore = 0L, revAfter = 0L)
                    ExplanationSettleReply.Settled(ExplanationState.Failed)
    finally lock.unlock()

object MemoryStore:
  val defaultHistory: Map[ConversationId, List[HistoryEvent]] =
    SyntheticSeed.conversations.map(c => c.id -> SyntheticSeed.history(c.id)).toMap