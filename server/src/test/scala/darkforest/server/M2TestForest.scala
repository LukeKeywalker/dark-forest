package darkforest.server

import cats.effect.IO
import darkforest.core.*
import darkforest.wire.{ClaimBadge, Counter, NodeRecord}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable

/** Where a held window read pauses (test-only, deterministic snapshot-tail-race gate). */
private[server] enum M2WindowReadGateStage:
  case PreCapture, PostCapture

/**
 * Test-only in-memory M2 stand-in (server/contract.md §8 seam; coordinator: "M1 TestForest
 * need not support M2 — the real stack MUST", and build.sbt is NOT touched, so the stand-in
 * lives here in server/src/test). Implements [[ForestStore]], the M2 [[ForestReadStore]] and
 * the server's [[ForestReads]] over the shared [[SyntheticSeed]] + [[SyntheticForest]]
 * fixtures, folding the same [[Policy.eligibility]] + [[Decision.decide]], [[ReadPolicy]]
 * and [[WindowEngine]] as the real interpreters.
 *
 * Test-only harness hooks (never in a production path):
 *  - `pruneJournalUpTo(seq)`: removes journal rows with seq ≤ the argument — the
 *    deterministic equivalent of journal pruning, so a projection's `covers` check must
 *    fail and the server must answer `m2.reset` reason `journalGap`;
 *  - `revokeRead(actor, workspace)`: drops the Read grant (live grant revocation);
 *  - bounded read counters (`windowReads`, `historyReads`, `resolveReads`) prove idle
 *    timer ticks cost ZERO database reads per socket;
 *  - `covers(forestId, afterHead, throughHead)`: the interface A is adding to
 *    `ForestReadStore` (every journal `commit_head` in `(after, through]` present). In
 *    this stand-in head and journal seq advance together per append, so the commit head
 *    of the entry with seq `s` is `s`; the method will satisfy the trait when A lands it.
 */
final class M2TestForest(
    val authoritativeStamps: Boolean = false,
    val atomicRouting: Boolean = false,
    // M2-D-atomic-1451 ITERATION 2 (both DEFAULT false => every existing spec keeps the OLD
    // separate-covers path byte-for-byte):
    //  - cursorCoverage: opt-in COMBINED single-snapshot cursor coverage — `windowWithCoverage`
    //    becomes ONE locked page + stamp + verdict snapshot (see the override below);
    //  - malformedCoverage: corrupts the combined verdict DETERMINISTICALLY (wrong cursor +
    //    unfounded TRUE) so the server's trust gate must REJECT it and pay the authoritative
    //    separate covers read. Only meaningful WITH cursorCoverage (ignored otherwise).
    val cursorCoverage: Boolean = false,
    val malformedCoverage: Boolean = false,
) extends ForestReadStore with ForestReads:

  private val lock = new ReentrantLock()
  private val journalCond = new Object

  private val conversations = mutable.Map.empty[ConversationId, ConversationState]
  private val memberships = mutable.Buffer.empty[Membership]
  private val receipts = mutable.Map.empty[(ForestId, ActorId, CommandId), (Receipt, ConversationId)]
  private val auditLog = mutable.ListBuffer.empty[AuditEntry]
  private val journalLog = mutable.ListBuffer.empty[JournalEntry]
  private val commitHeads = mutable.Map.empty[Long, Long] // journal seq -> committed head it advanced to
  private val heads = mutable.Map.empty[ForestId, Long]
  private val historyMap = mutable.Map.empty[ConversationId, List[HistoryEvent]]
  private var auditSeq: Long = 0L
  private var journalSeq: Long = 0L

  private val nodes = mutable.Map.empty[NodeId, TreeNode]
  private val nodeEventsMap = mutable.Map.empty[NodeId, List[HistoryEvent]]
  private val graves = mutable.Map.empty[NodeId, NodeGrave]
  private var childrenIndex: Map[NodeId, List[TreeNode]] = Map.empty

  // journalRange hard bound — mirrors A's `JournalRangeProof.MaxRange` and C's
  // `M2Invalidation.MaxRange`: a wider interval is UNKNOWN (None) => the caller refreshes.
  private val journalRangeMaxRange: Int = 256

  // Authoritative routing-stamp counters (opt-in via the `authoritativeStamps` constructor flag;
  // DEFAULT FALSE so every existing spec — including the clock-driven timer path — keeps
  // exercising the UNKNOWN / no-stamp fail-closed branch). BOTH counters are bumped UNDER THE
  // SAME store lock as the mutation they describe, so a stamp is an atomic snapshot:
  //  - `viewEpoch`: grant / revoke / prune / topology changes — the GLOBAL invalidations a
  //    journal-range proof cannot see (Pg bumps it transactionally on the same connection);
  //  - `claimWrites`: every successful claim/release AND every unjournaled claim mutation, so an
  //    unjournaled claim write makes the stamp delta EXCEED the journal's claim/release count.
  private var viewEpoch: Long = 0L
  private var claimWrites: Long = 0L

  // Bounded read counters (test assertions on idle ticks / throttling).
  @volatile var windowReads: Int = 0
  @volatile var historyReads: Int = 0
  @volatile var resolveReads: Int = 0
  @volatile var coversReads: Int = 0

  // ATOMIC routing instrumentation (test-only, ADDITIVE — M2-D-atomic-1451). These counters
  // prove the opt-in `routingUpdate` atomic path was the ONE consistent snapshot the watcher
  // used AND that the OLD bracket (a separate `journalRange` proof query PLUS a bracketing
  // `routingSample`) was NOT exercised:
  //   - routingUpdateCalls: watcher ATOMIC snapshots. ONLY the watcher's atomic path calls
  //     `routingUpdate` — a SESSION never does — so this is a WATCHER-ONLY counter;
  //   - journalRangeCalls: bracket-path proof queries. ONLY the watcher's OLD bracket path
  //     calls `journalRange` (sessions read `signal.proof`, never `journalRange`), so this
  //     MUST stay 0 while the atomic path is active ("no extra bracket");
  //   - routingSampleCalls: ALL `routingSample` reads — BOTH the watcher's change-detection
  //     sample AND every legitimate SESSION `sampleNow` (blocking.sample). It is therefore
  //     NEVER a watcher-call counter (it would count session reads); it exists only so a test
  //     can show the atomic path needs NO bracketing sample on top of `routingUpdate`.
  @volatile var routingUpdateCalls: Int = 0
  @volatile var journalRangeCalls: Int = 0
  @volatile var routingSampleCalls: Int = 0

  // COMBINED single-snapshot cursor-coverage instrumentation (test-only, ADDITIVE —
  // M2-D-atomic-1451 iteration 2). These DISTINGUISH the two coverage axes the server may take:
  //   - windowCoverageCalls: EVERY call into `windowWithCoverage` (delegating OR combined);
  //   - windowCoverageCursors: the REQUESTED coverage cursor of each COMBINED snapshot, recorded
  //     UNDER THE STORE LOCK — the "captured cursor(s)" axis (e.g. the delivered watermark the
  //     server passed as lastThrough, NEVER the eval cursor);
  //   - windowCoverageVerdicts: the verdict EACH COMBINED page carried (the malformed knob's
  //     output is recorded verbatim — what the page carried is what the server must judge);
  //   - coversCursors: the (afterHead, throughHead) range of EVERY SEPARATE `covers` call,
  //     recorded under the same lock as `coversReads` — the authoritative fallback axis.
  @volatile var windowCoverageCalls: Int = 0
  @volatile var windowCoverageCursors: List[Long] = Nil
  @volatile var windowCoverageVerdicts: List[WindowCoverage] = Nil
  @volatile var coversCursors: List[(Long, Long)] = Nil

  // Snapshot-race gate (deterministic tests): a window read can be held at a chosen
  // stage while an external commit lands, so the tail race is exercised deterministically.
  @volatile var windowReadGateStage: Option[M2WindowReadGateStage] = None
  @volatile var windowReadEntered: Option[CountDownLatch] = None
  @volatile var windowReadRelease: Option[CountDownLatch] = None

  SyntheticSeed.conversations.foreach(c => conversations.update(c.id, c))
  SyntheticForest.extraConversations.foreach(c => conversations.update(c.id, c))
  memberships ++= SyntheticSeed.memberships
  nodes ++= SyntheticForest.nodes.map(n => n.id -> n)
  nodeEventsMap ++= SyntheticForest.nodeEvents
  historyMap.update(SyntheticSeed.targetConv, SyntheticSeed.history(SyntheticSeed.targetConv))
  rebuildChildIndex()

  def resetReadCounters(): Unit =
    lock.lock()
    try
      windowReads = 0
      historyReads = 0
      resolveReads = 0
      coversReads = 0
    finally lock.unlock()

  /** Reset the ATOMIC routing instrumentation counters (additive; see the counter block above).
    * Tests call this AFTER baseline setup so a delta is attributable to the test's OWN mutation
    * (the background watcher samples `routingUpdate` on EVERY poll/wake — a hint notify or the
    * bounded await timeout; only an ADVANCING head is proof-eligible, so a non-advancing sample
    * carries no suffix proof and republishes without one). */
  def resetRoutingCounters(): Unit =
    lock.lock()
    try
      routingUpdateCalls = 0
      journalRangeCalls = 0
      routingSampleCalls = 0
    finally lock.unlock()

  /** Reset the COMBINED coverage instrumentation (additive; see the counter block above). Tests
    * call this AFTER baseline setup so a delta is attributable to the test's OWN mutation. */
  def resetWindowCoverageCounters(): Unit =
    lock.lock()
    try
      windowCoverageCalls = 0
      windowCoverageCursors = Nil
      windowCoverageVerdicts = Nil
      coversCursors = Nil
    finally lock.unlock()

  // ------------------------------------------------------------------ harness hooks

  /**
   * Hold the next window read at `stage` until released: the caller gets (entered,
   * release) latches — `entered` counts down when the read reaches the gate, `release`
   * lets it finish. Deterministic snapshot-tail-race injection (coordinator: "one
   * deterministic test holding snapshot delivery across external commit").
   */
  def holdWindowRead(stage: M2WindowReadGateStage): (CountDownLatch, CountDownLatch) =
    lock.lock()
    try
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      windowReadGateStage = Some(stage)
      windowReadEntered = Some(entered)
      windowReadRelease = Some(release)
      (entered, release)
    finally lock.unlock()

  def releaseWindowRead(): Unit =
    lock.lock()
    try
      windowReadGateStage = None
      windowReadRelease.foreach(_.countDown())
      windowReadEntered = None
      windowReadRelease = None
    finally lock.unlock()

  private def awaitWindowReadGate(stage: M2WindowReadGateStage): Unit =
    val stageOpt = windowReadGateStage
    val entered = windowReadEntered
    val release = windowReadRelease
    if stageOpt.contains(stage) then
      entered.foreach(_.countDown())
      // Bounded: a forgotten release fails the test by timeout, never hangs the suite.
      release.foreach(_.await(5L, TimeUnit.SECONDS))

  /**
   * Timer-driven staleness injection (coordinator: "timer-driven stale badge patch with
   * unchanged head via clock"): mutate the claim badge DIRECTLY — no journal row, no
   * head advance (production writers journal+head together; this hook proves the clock
   * tick path detects and patches badge drift WITHOUT any head change).
   */
  def mutateClaimWithoutJournal(
      convId: ConversationId,
      owner: Option[ActorId],
      rev: Long,
  ): Unit =
    lock.lock()
    try
      conversations.get(convId).foreach { c =>
        conversations(convId) = c.copy(
          ownership = owner.fold[Ownership](Ownership.Unowned)(Ownership.Owned(_)),
          claimRev = rev,
        )
        // An unjournaled claim mutation STILL counts as a claim write (Pg counts affected claim
        // rows atomically INCLUDING unjournaled ones) => the stamp delta exceeds the journal's
        // well-formed claim/release count => stampsAgree rejects the skip.
        claimWrites += 1
      }
    finally lock.unlock()

  /**
   * Test-only ATOMIC combined write (differential fixture): apply an UNJOURNALLED claim mutation
   * AND a real journalled claim under ONE lock hold, so the server watcher can NEVER sample a
   * state between the two writes (the stamp delta must then exceed the journal's well-formed
   * claim/release count by exactly the unjournaled write). The journalled claim runs through the
   * normal `submit` path (the store lock is a ReentrantLock, so the nesting is safe).
   */
  def atomicUnjournaledClaimPlusJournalled(
      unjournaledConv: ConversationId,
      unjournaledOwner: Option[ActorId],
      unjournaledRev: Long,
      journalled: Command,
  ): CommandOutcome =
    withLock {
      mutateClaimWithoutJournal(unjournaledConv, unjournaledOwner, unjournaledRev)
      submit(journalled)
    }

  /**
   * Test-only: seed UNIQUE conversations copied from the `SyntheticSeed.targetConv` template
   * (Failed / oak / Unowned) at claimRev 0 — so freshly planted roots are genuinely CLAIMABLE
   * (a Growing conversation blocks claims). ONE viewEpoch bump for the whole seeding, under the
   * store lock, BEFORE any window capture stamps the store.
   */
  def seedTestConversations(ids: List[ConversationId]): Unit =
    withLock {
      val template = conversations(SyntheticSeed.targetConv)
      ids.foreach { id =>
        if conversations.contains(id) then
          throw ReadRequestError(s"conversation already exists: ${id.value}")
        conversations.update(id, template.copy(id = id, claimRev = 0L))
      }
      viewEpoch += 1
    }

  /** Simulate journal pruning: rows with seq ≤ the argument are gone forever. */
  def pruneJournalUpTo(seq: Long): Unit =
    lock.lock()
    try
      journalLog.filterInPlace(e => e.seq > seq)
      commitHeads.filterInPlace { case (s, _) => s > seq }
      // Pruning is a GLOBAL invalidation (coverage moves, the proof set shrinks) => bump viewEpoch.
      viewEpoch += 1
      // Coverage moved (possibly to empty): wake every waiter — the watcher samples it.
      journalCond.synchronized(journalCond.notifyAll())
    finally lock.unlock()

  /** Live grant revocation: drop Read for one actor in one workspace. */
  def revokeRead(actor: ActorId, workspace: WorkspaceId): Unit =
    lock.lock()
    try
      val idx = memberships.indexWhere(m => m.actor == actor && m.workspaceId == workspace)
      if idx >= 0 then
        memberships(idx) = memberships(idx).copy(grants = memberships(idx).grants - StoreGrant.Read)
      // A revocation is a GLOBAL invalidation the journal cannot see => bump viewEpoch under lock.
      viewEpoch += 1
    finally lock.unlock()

  /**
   * M3-H-R2 (ADDITIVE harness hook — mirrors the real store's `revokeGrant` test seam):
   * revoke ONE grant from an actor's membership (e.g. a Plant-only loss, which `lostRead`
   * cannot see), bumping `viewEpoch` like every other global invalidation. Removes the row
   * when no grants remain. Existing specs never call it — behavior byte-unchanged for them.
   */
  def revokeGrant(actor: ActorId, workspace: WorkspaceId, grant: StoreGrant): Boolean =
    lock.lock()
    try
      val idx = memberships.indexWhere(m => m.actor == actor && m.workspaceId == workspace)
      if idx < 0 || !memberships(idx).grants.contains(grant) then false
      else
        val remaining = memberships(idx).grants - grant
        if remaining.isEmpty then memberships.remove(idx)
        else memberships(idx) = memberships(idx).copy(grants = remaining)
        // A revocation is a GLOBAL invalidation the journal cannot see => bump viewEpoch.
        viewEpoch += 1
        true
    finally lock.unlock()

  /**
   * Deterministic scope setup for revalidation tests: grant an actor Read (plus any further
   * grants) in one workspace, ADDING the membership when absent. Lets a test build a
   * TWO-workspace actor so that losing ONE workspace — with Read remaining elsewhere — must
   * still revoke the session (server/m2-contract.md §7).
   */
  def grantWorkspace(actor: ActorId, workspace: WorkspaceId, grants: Set[StoreGrant]): Unit =
    lock.lock()
    try
      val idx = memberships.indexWhere(m => m.actor == actor && m.workspaceId == workspace)
      if idx >= 0 then
        memberships(idx) = memberships(idx).copy(grants = memberships(idx).grants ++ grants)
      else
        memberships += Membership(SyntheticSeed.forestId, actor, workspace, grants)
      // A grant change is a GLOBAL invalidation the journal cannot see => bump viewEpoch under lock.
      viewEpoch += 1
    finally lock.unlock()

  /**
   * Deterministic journal-gap injection: advance the head watermark to `targetHead`
   * WITHOUT a journal row (and thus commit head) for the skipped range — a PURE head
   * advance with unchanged coverage. The shared watcher samples the real HEAD even when
   * coverage does not move, publishes it, and the next `covers(lastThrough, targetHead)`
   * must fail ⇒ `m2.reset` reason `journalGap` (plan §4: "if the journal no longer covers
   * the cursor, reset" — including empty coverage after pruning).
   */
  def injectHeadGap(targetHead: Long): Unit =
    lock.lock()
    try
      heads(SyntheticSeed.forestId) = targetHead
      journalCond.synchronized(journalCond.notifyAll())
    finally lock.unlock()

  /**
   * M2-D-atomic-1451: a test-only ACTIVITY journal append (additive control). Journals an
   * `activity` row for `convId` — `revBefore` is the conversation's CURRENT revision and
   * `revAfter` is `revBefore + revDelta` — then advances the head (appendJournal), WITHOUT touching
   * `viewEpoch` or `claimWrites` (activity is neither a global invalidation nor a claim write).
   * With the DEFAULT `revDelta = 0` the entry is a SAME-revision activity change whose exclusive
   * effect (`latest_activity`) is not projected in Full/Compact — the provably IRRELEVANT op the
   * differential skip path keys on. A NON-ZERO `revDelta` MOVES the revision, which
   * `M2Invalidation.canSkip` REJECTS (not the exclusive latestActivity effect) => refresh. The
   * stamp delta stays 0 == the 0 well-formed claim/release count, so a same-rev skip needs ONLY
   * the journal axis (stampsAgree holds).
   */
  def journalActivity(convId: ConversationId, revDelta: Long = 0L): Unit =
    withLock {
      val rev = conversations.get(convId).map(_.claimRev).getOrElse(0L)
      val owner = conversations.get(convId).flatMap(ownerOf)
      appendJournal(SyntheticSeed.forestId, convId, "activity", rev, rev + revDelta, owner)
    }

  // ------------------------------------------------------------------ ForestStore (M1, unchanged semantics)

  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState] =
    withLock {
      conversations.get(conversationId).filter { state =>
        !state.hidden &&
          membershipFor(actor, conversationId).exists(_.grants.contains(StoreGrant.Read))
      }
    }

  def submit(command: Command): CommandOutcome =
    withLock {
      val fingerprint = Command.inputFingerprint(command)
      val key = (command.forestId, command.actor, command.commandId)
      receipts.get(key) match
        case Some((receipt, _)) =>
          if receipt.inputHash != fingerprint then throw new CommandIdReuse(command.commandId)
          val current = conversations.get(command.conversationId)
          val stillAuthorized =
            current.exists(s => !s.hidden) &&
              membershipFor(command.actor, command.conversationId)
                .exists(_.grants.contains(StoreGrant.Read))
          if !stillAuthorized then
            CommandOutcome(Reply.Unavailable, command.commandId, replayed = true, revision = -1L)
          else
            CommandOutcome(Receipt.toReply(receipt), command.commandId, replayed = true,
              revision = receipt.observedRev)
        case None =>
          conversations.get(command.conversationId) match
            case None =>
              receipts(key) = (Receipt.from(command.commandId, fingerprint, Reply.Unavailable),
                command.conversationId)
              CommandOutcome(Reply.Unavailable, command.commandId, replayed = false, revision = -1L)
            case Some(before) =>
              val eligibility = Policy.eligibility(before,
                membershipFor(command.actor, command.conversationId), command.intent)
              val reply = Decision.decide(before, command.actor, eligibility, command.intent)
              val effect = Decision.effect(reply)
              val (stored, revAfter) = effect match
                case Effect.NoChange => (before, before.claimRev)
                case Effect.TakeOwnership(rev) =>
                  val s = before.copy(ownership = Ownership.Owned(command.actor), claimRev = rev)
                  (s, rev)
                case Effect.ReleaseOwnership(rev) =>
                  val s = before.copy(ownership = Ownership.Unowned, claimRev = rev)
                  (s, rev)
              if effect != Effect.NoChange then conversations(command.conversationId) = stored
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
                appendJournal(command.forestId, command.conversationId, op,
                  before.claimRev, revAfter, ownerOf(stored))
                // A successful claim/release is a claim write: bump the stamp counter UNDER the
                // same lock so claimWrites tracks every journalled ownership transition.
                claimWrites += 1
              receipts(key) = (Receipt.from(command.commandId, fingerprint, reply), command.conversationId)
              val outcomeRev = if reply == Reply.Unavailable then -1L else revAfter
              CommandOutcome(reply, command.commandId, replayed = false, revision = outcomeRev)
    }

  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt] =
    withLock {
      receipts.collectFirst { case ((_, a, c), (r, conv)) if a == actor && c == commandId => (r, conv) }
        .filter { case (_, conv) => lookup(actor, conv).isDefined }
        .map { case (r, _) => r }
    }

  def audit(forestId: ForestId): List[AuditEntry] =
    withLock(auditLog.filter(_.forestId == forestId).toList)

  def journal(forestId: ForestId): List[JournalEntry] =
    withLock(journalLog.filter(_.forestId == forestId).toList)

  def head(forestId: ForestId): Long =
    withLock(heads.getOrElse(forestId, 0L))

  def history(actor: ActorId, conversationId: ConversationId, limit: Int): Option[List[HistoryEvent]] =
    withLock {
      val bounded = if limit < 1 then 1 else limit
      conversations.get(conversationId).filter { state =>
        !state.hidden &&
          membershipFor(actor, conversationId).exists(_.grants.contains(StoreGrant.Read))
      }.map(_ => historyMap.getOrElse(conversationId, Nil).take(bounded))
    }

  def close(): Unit = ()
  // ------------------------------------------------------------------ M2 read algebra

  private def canRead(forestId: ForestId, actor: ActorId, workspaceId: WorkspaceId): Boolean =
    memberships.exists(m =>
      m.forestId == forestId && m.actor == actor && m.workspaceId == workspaceId &&
        m.grants.contains(StoreGrant.Read))

  private def membershipFor(actor: ActorId, conversationId: ConversationId): Option[Membership] =
    conversations.get(conversationId).flatMap { state =>
      memberships.find(m => m.actor == actor && m.workspaceId == state.workspaceId)
    }

  private def ownerOf(state: ConversationState): Option[ActorId] = state.ownership match
    case Ownership.Owned(by) => Some(by)
    case Ownership.Unowned   => None

  /** A Root node with status/archived/hidden MIRRORED LIVE from its conversations row. */
  private def rootView(n: TreeNode): Option[TreeNode] =
    conversations.get(n.conversationId).map { c =>
      n.copy(status = c.status, archived = c.archived, hidden = n.hidden || c.hidden)
    }

  private def appendJournal(
      forestId: ForestId,
      conversationId: ConversationId,
      op: String,
      revBefore: Long,
      revAfter: Long,
      ownerAfter: Option[ActorId],
  ): Unit =
    journalSeq += 1
    journalLog += JournalEntry(
      seq = journalSeq, forestId = forestId, conversationId = conversationId, op = op,
      revBefore = revBefore, revAfter = revAfter, ownerAfter = ownerAfter,
    )
    val nextHead = heads.getOrElse(forestId, 0L) + 1
    heads(forestId) = nextHead
    commitHeads(journalSeq) = nextHead
    // IMMEDIATE wake: every append (claims included — M1 submit journals atomically with
    // the head increment) notifies the shared watcher's awaitJournalChange.
    journalCond.synchronized(journalCond.notifyAll())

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

    def path(node: TreeNode): List[TreeNode] =
      val b = List.newBuilder[TreeNode]
      var cur = node.parentId.flatMap(nodes.get)
      while cur.isDefined do
        b += cur.get
        cur = cur.get.parentId.flatMap(nodes.get)
      b.result().reverse

    def nodeById(id: NodeId): Option[TreeNode] =
      nodes.get(id).filter { n =>
        n.forestId == forestId && canRead(forestId, actor, n.workspaceId)
      }

    def claimOf(root: TreeNode): (Ownership, Long) =
      conversations.get(root.conversationId) match
        case Some(c) => (c.ownership, c.claimRev)
        case None    => (Ownership.Unowned, 0L)

    def latestActivity(node: TreeNode): Long =
      val b = mutable.Buffer.empty[Long]
      def walk(n: TreeNode): Unit =
        b ++= nodeEventsMap.getOrElse(n.id, Nil).map(_.sourceTime)
        if !n.hidden then childrenIndex.getOrElse(n.id, Nil).foreach(walk)
      walk(node)
      if b.isEmpty then 0L else b.max

    def grave(id: NodeId): Option[NodeGrave] = graves.get(id)

  def window(actor: ActorId, forestId: ForestId, request: WindowRequest): WindowPage =
    awaitWindowReadGate(M2WindowReadGateStage.PreCapture)
    val page = withLock {
      windowReads += 1
      val h = heads.getOrElse(forestId, 0L)
      val planned =
        new WindowEngine(new ReadSource(actor, forestId, request.workspaceScope), forestId, request).plan(h)
      // Stamp under the SAME lock at ACTUAL page capture (NOT after the PostCapture gate) so the
      // slot's stamp is the counters AT the snapshot, atomically. UNKNOWN (None) when the opt-in
      // flag is false => the server can never skip on an unauthenticated / absent stamp.
      if authoritativeStamps then planned.copy(routingStamp = Some(RoutingStamp(viewEpoch, claimWrites)))
      else planned
    }
    // Held OUTSIDE the store lock: an external commit may land while the read is held,
    // exercising the snapshot tail race deterministically.
    awaitWindowReadGate(M2WindowReadGateStage.PostCapture)
    page

  /**
   * M2-D-atomic-1451 iteration 2: the COMBINED single-snapshot cursor-coverage read — the agreed
   * core API `ForestReadStore.windowWithCoverage(actor, forestId, request, afterHead)` with
   * `WindowPage.coverageProof: Option[WindowCoverage]`.
   *
   * OPT-IN ONLY (`cursorCoverage`; DEFAULT false => delegate to `window` byte-for-byte, so the
   * verdict stays `None` = unknown and the server keeps paying the separate authoritative
   * covers). When enabled the read is the SAME shape as `window` — the PreCapture gate OUTSIDE
   * the store lock, ONE `windowReads` increment, page + stamp planned UNDER THE SAME lock —
   * PLUS the coverage verdict over `(afterHead, page.head]` computed IN THAT SAME LOCKED
   * SNAPSHOT (no second read, no cache), and the PostCapture gate OUTSIDE the lock.
   *
   * Verdict semantics (A's contract, mirroring `covers` EXACTLY so the fallback can never
   * disagree): negative `afterHead` or a REGRESSED interval => explicit `false` (never a
   * fabricated empty/regressed proof); EQUAL => trivially covered; FORWARD => the exact
   * commit-head check over `(afterHead, throughHead]` resolved through the `commitHeads` map
   * (seq -> head, NEVER the unset `JournalEntry.commitHead`) — the FORWARD EXACT COMMIT_HEAD
   * PROOF ONLY.
   *
   * `malformedCoverage` (additive, only meaningful WITH `cursorCoverage`) corrupts the verdict
   * DETERMINISTICALLY — wrong cursor (`afterHead + 1`, never equal to the request) AND an
   * unfounded `covered = true` — so the server's trust gate must REJECT the proof and pay the
   * authoritative separate covers read. The recorded verdict is what the PAGE carries.
   *
   * SCOPE (confirmed): this is DELIBERATE FAULT INJECTION on the verdict axis ONLY — it does
   * NOT mirror routingUpdate's A-side "missing stamp => proof None" coupling (there the stamp
   * and the proof are ONE atomic metadata bundle; here the coverage verdict is an independent
   * journal fact and the server's trust gate COMPOSES stamp + scope + verdict). Intended use is
   * WITH `authoritativeStamps = true` so a rejection isolates the SCOPE-MISMATCH cause; on a
   * no-stamp double the page's stamp is None, `validRoutingStamp(None)` is false, and the proof
   * is rejected on the stamp axis anyway — still fail-closed (the separate covers is paid),
   * never trusted.
   */
  override def windowWithCoverage(
      actor: ActorId,
      forestId: ForestId,
      request: WindowRequest,
      afterHead: Long,
  ): WindowPage =
    if !cursorCoverage then
      // DEFAULT: byte-identical delegation to `window` (verdict None). The call counter is
      // guarded by the store lock even here; NO lock is ever held around a gate (`window()`
      // owns the PreCapture/PostCapture gates OUTSIDE its own lock).
      withLock { windowCoverageCalls += 1 }
      window(actor, forestId, request)
    else
      // PreCapture gate OUTSIDE the store lock (same shape + rationale as `window`).
      awaitWindowReadGate(M2WindowReadGateStage.PreCapture)
      val result = withLock {
        windowCoverageCalls += 1 // guarded together with the snapshot itself
        windowReads += 1 // EXACTLY ONCE per physical read (the delegation path counts in `window`)
        val h = heads.getOrElse(forestId, 0L)
        val planned =
          new WindowEngine(new ReadSource(actor, forestId, request.workspaceScope), forestId, request).plan(h)
        // Stamp under the SAME lock at ACTUAL page capture — identical to `window`.
        val stamped =
          if authoritativeStamps then planned.copy(routingStamp = Some(RoutingStamp(viewEpoch, claimWrites)))
          else planned
        // The verdict IN THE SAME LOCKED SNAPSHOT as the page: forward exact commit-head proof
        // ONLY, with `covers`-identical semantics (equal trivially true; negative or regressed
        // explicit false; forward = every head in (afterHead, h] present exactly).
        val verdict =
          if malformedCoverage then WindowCoverage(forestId, afterHead + 1L, h, covered = true)
          else if afterHead < 0L then WindowCoverage(forestId, afterHead, h, covered = false)
          else if afterHead == h then WindowCoverage(forestId, afterHead, h, covered = true)
          else if afterHead > h then WindowCoverage(forestId, afterHead, h, covered = false)
          else
            val actualHeads = journalLog.iterator
              .filter(_.forestId == forestId)
              .flatMap(e => commitHeads.get(e.seq))
              .toSet
            WindowCoverage(forestId, afterHead, h, covered = (afterHead + 1L to h).forall(actualHeads.contains))
        // Record the captured cursor(s) + verdict UNDER THE SAME LOCK (atomic instrumentation).
        windowCoverageCursors = windowCoverageCursors :+ afterHead
        windowCoverageVerdicts = windowCoverageVerdicts :+ verdict
        (stamped, verdict)
      }
      // PostCapture gate OUTSIDE the store lock (same shape + rationale as `window`).
      awaitWindowReadGate(M2WindowReadGateStage.PostCapture)
      val (page, verdict) = result
      page.copy(coverageProof = Some(verdict))

  def resolve(actor: ActorId, forestId: ForestId, nodeId: NodeId): ResolveResult =
    withLock {
      resolveReads += 1
      val authorized = nodes.get(nodeId).exists { n =>
        n.forestId == forestId && !n.hidden && canRead(forestId, actor, n.workspaceId)
      }
      if !authorized then ResolveResult.Unavailable
      else
        @annotation.tailrec
        def toRoot(id: NodeId): NodeId =
          nodes.get(id).flatMap(_.parentId) match
            case Some(p) if nodes.contains(p) => toRoot(p)
            case _                            => id
        val rootId = toRoot(nodeId)
        nodes.get(rootId).flatMap(rootView).flatMap { root =>
          if root.hidden then None
          else
            conversations.get(root.conversationId).map { c =>
              ResolveResult.Resolved(c.id, c.claimRev, c.ownership, c.status)
            }
        }.getOrElse(ResolveResult.Unavailable)
    }

  def readHistory(
      actor: ActorId,
      forestId: ForestId,
      nodeId: NodeId,
      cursor: Option[HistoryCursor],
      limit: Int,
  ): HistoryPage =
    withLock {
      historyReads += 1
      val bounded = ReadPolicy.validateLimit(limit, ReadPolicy.MaxPageLimit)
      val h = heads.getOrElse(forestId, 0L)
      val scope = ReadPolicy.historyScope(forestId, nodeId, bounded)
      // A's cursor grammar is scope|sourceTime|seq: decode REVALIDATES the scope (drift
      // raises CursorScopeMismatch) and yields (sourceTime, seq); paging continues after seq.
      val afterSeq = cursor match
        case Some(c) =>
          val (_, seq) = ReadPolicy.decodeHistoryCursor(c, scope)
          seq
        case None => 0L
      val readable = nodes.get(nodeId).exists { n =>
        n.forestId == forestId && !n.hidden && canRead(forestId, actor, n.workspaceId) &&
          ancestorsVisible(n) && rootReadable(forestId, actor, n)
      }
      if !readable then HistoryPage(Nil, None, hasMore = false, head = h)
      else
        val events = nodeEventsMap.getOrElse(nodeId, Nil).filter(_.seq > afterSeq).sortBy(_.seq)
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
    }

  private def ancestorsVisible(n: TreeNode): Boolean =
    var cur = n.parentId.flatMap(nodes.get)
    var ok = true
    while ok && cur.isDefined do
      if cur.get.hidden then ok = false
      cur = cur.get.parentId.flatMap(nodes.get)
    ok

  private def rootReadable(forestId: ForestId, actor: ActorId, n: TreeNode): Boolean =
    @annotation.tailrec
    def toRoot(id: NodeId): NodeId =
      nodes.get(id).flatMap(_.parentId) match
        case Some(p) if nodes.contains(p) => toRoot(p)
        case _                            => id
    nodes.get(toRoot(n.id)).flatMap(rootView).exists { root =>
      !root.hidden && conversations.get(root.conversationId).exists(c =>
        canRead(forestId, actor, c.workspaceId))
    }

  def journalCoverage(forestId: ForestId): Long =
    withLock(journalLog.filter(_.forestId == forestId).map(_.seq).maxOption.getOrElse(0L))

  /**
   * A's conservative refresh-routing sample. The `ForestReadStore` DEFAULT returns a `None` stamp
   * (= UNKNOWN => a consumer must NEVER skip). With the `authoritativeStamps` opt-in this stand-in
   * returns the transactional `(viewEpoch, claimWrites)` stamp captured UNDER THE SAME LOCK as the
   * counters it reports, so the differential can prove BOTH routing axes (journal proof AND stamp
   * agreement). DEFAULT (flag false) stays UNKNOWN/no-stamp: every existing spec and the
   * clock-driven timer path keeps exercising the fail-closed "no stamp => no skip" branch.
   */
  override def routingSample(forestId: ForestId): (Long, Long, Option[RoutingStamp]) =
    withLock {
      routingSampleCalls += 1
      val stamp =
        if authoritativeStamps then Some(RoutingStamp(viewEpoch, claimWrites)) else None
      val headNow = heads.getOrElse(forestId, 0L)
      val coverage = journalLog.filter(_.forestId == forestId).map(_.seq).maxOption.getOrElse(0L)
      (headNow, coverage, stamp)
    }

  /**
   * M2-D-atomic-1451: the ATOMIC refresh-routing snapshot — the agreed core API
   * `ForestReadStore.routingUpdate(forestId, previousHead, suffixHeads): Option[RoutingUpdate]`.
   *
   * OPT-IN ONLY (the `atomicRouting` constructor flag; DEFAULT false => `None` = UNSUPPORTED, so
   * every existing spec keeps exercising the OLD bracket path and the C watcher falls back to it).
   * When enabled this reads head + coverage + stamp + the EXACT validated suffix proof under ONE
   * consistent locked snapshot — the watcher's atomic path therefore needs NO bracketing re-sample
   * (no bracket race, no connection churn).
   *
   *  - head / coverage / stamp come from the SAME `withLock` block as `routingSample` (the stamp
   *    is `Some(viewEpoch, claimWrites)` ONLY under the `authoritativeStamps` opt-in, else None);
   *  - the proof is the EXACT, head-bounded, validated journal range `(max(0, head - suffixHeads),
   *    head]` — the SAME core `JournalRangeProof.prove` over commit-head-resolved rows that
   *    `journalRange` uses (resolved through the `commitHeads` map, NEVER the unset
   *    `JournalEntry.commitHead`), bounded at `MaxRange + 1` BEFORE `.toList`;
   *  - "only advancing": the suffix proof is meaningful for an ADVANCING head. When `head` has
   *    NOT advanced past `previousHead` there is NO new interval to prove, so the proof is `None`
   *    (the watcher then handles a coverage-only / stamp-only move, republishing WITHOUT proof —
   *    exactly the existing bracket-path semantics). head/coverage/stamp are STILL reported.
   *
   * This method performs NO mutation, NO reset and NO weakening; it is a pure consistent read.
   */
  override def routingUpdate(forestId: ForestId, previousHead: Long, suffixHeads: Int)
      : Option[RoutingUpdate] =
    if !atomicRouting then None // DEFAULT unsupported => the watcher falls back to the OLD bracket
    else if suffixHeads < 1 || suffixHeads > JournalRangeProof.MaxRange then None // out-of-range width: INVALID INPUT => fail closed (A's PG contract)
    else if previousHead < 0L then None // negative watermark is a caller error => fail closed (A's PG contract)
    else
      withLock {
        routingUpdateCalls += 1
        val headNow = heads.getOrElse(forestId, 0L)
        val coverage = journalLog.filter(_.forestId == forestId).map(_.seq).maxOption.getOrElse(0L)
        val stamp =
          if authoritativeStamps then Some(RoutingStamp(viewEpoch, claimWrites)) else None
        // "only advancing": an EXACT validated suffix proof exists ONLY for an ADVANCING head.
        val proof =
          if headNow > previousHead then
            val afterHead = math.max(0L, headNow - suffixHeads)
            // throughHead == headNow == the committed head here, so journalRange's "beyond the
            // committed head" guard is a no-op; `prove` owns EVERY fail-closed branch uniformly
            // (gap / hole / oversize / wrong order / foreign forest / negative / inverted).
            val ranged = journalLog.iterator
              .filter(_.forestId == forestId)
              .map(entry => (commitHeads.getOrElse(entry.seq, 0L), entry))
              .filter { case (head, _) => head > afterHead && head <= headNow }
              .take(JournalRangeProof.MaxRange + 1)
              .toList
              .map { case (head, entry) => entry.copy(commitHead = head) }
            JournalRangeProof.prove(ranged, forestId, afterHead, headNow)
          else None
        Some(RoutingUpdate(head = headNow, coverage = coverage, stamp = stamp, proof = proof))
      }

  def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry] =
    withLock {
      val bounded = ReadPolicy.validateLimit(limit, ReadPolicy.MaxJournalLimit)
      journalLog.filter(e => e.forestId == forestId && e.seq > afterSeq).sortBy(_.seq).take(bounded).toList
    }

  /** TRUE iff the forest's journal coverage STRICTLY advanced past `atLeastSeq` within the bound.
    * A timeout is NOT success: when the bound elapses without an actual advance the result is
    * `false` (callers must fail closed, never read a timeout as "the journal moved"). */
  def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean =
    val deadline = System.currentTimeMillis() + math.max(0L, timeoutMillis)
    var done = false
    var advanced = false
    while !done do
      val coverage = journalCoverage(forestId)
      if coverage > atLeastSeq then
        advanced = true
        done = true
      else
        val remaining = deadline - System.currentTimeMillis()
        if remaining <= 0 then done = true // bounded exit — but NOT advanced => returns false
        else journalCond.synchronized(journalCond.wait(math.min(remaining, 50L)))
    advanced

  /**
   * The interface A is adding to `ForestReadStore`: every journal `commit_head` in
   * `(afterHead, throughHead]` must be present. Pruning (or empty coverage) fails it,
   * which the server maps to `m2.reset` reason `journalGap`.
   */
  def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean =
    withLock {
      coversReads += 1
      // ADDITIVE (iteration 2): record the SEPARATE covers call's exact range under the same
      // lock — it DISTINGUISHES the authoritative fallback axis from the combined cursor(s).
      coversCursors = coversCursors :+ (afterHead, throughHead)
      // A's contract: the range is EMPTY when `throughHead <= afterHead` (trivially covered —
      // the same empty semantics `journalRange` gives for an equal interval). Otherwise EVERY
      // committed head in (afterHead, throughHead] must have a forest-scoped journal row whose
      // ACTUAL commit head is that head — resolved through the commitHeads map (seq -> head),
      // NEVER assumed equal to its seq (injectHeadGap deliberately desyncs head from seq). A
      // strictly-positive range beyond the COMMITTED head can never be covered.
      if throughHead <= afterHead then true
      else if throughHead > heads.getOrElse(forestId, 0L) then false
      else
        val actualHeads = journalLog.iterator
          .filter(_.forestId == forestId)
          .flatMap(e => commitHeads.get(e.seq))
          .toSet
        (afterHead + 1L to throughHead).forall(actualHeads.contains)
    }

  /**
   * The real `ForestReadStore.journalRange` (declared in the core `ForestReadStore` trait in
   * Reads.scala, default `None`). The EXACT, head-ordered journal proof for the half-open interval
   * `(afterHead, throughHead]`, or `None` (unknown => the caller MUST refresh). Fail-closed:
   *  - negative `afterHead` (caller error), an OVERSIZED range (> [[journalRangeMaxRange]]), or
   *    ANY hole / duplicate / overrun / underrun => `None`;
   *  - an EQUAL interval (`throughHead == afterHead`) is the trivial empty proof => `Some(Nil)`; an
   *    INVERTED range (`throughHead < afterHead`) or a negative `afterHead` => `None` (via prove);
   *  - otherwise the forest-scoped rows whose ACTUAL commit head falls in the range are handed, in
   *    ascending commit-head order, to the REAL core `JournalRangeProof.prove`, which returns them
   *    ONLY when those heads are EXACTLY `afterHead+1 .. throughHead` (one row per committed head).
   *
   * M2TestForest SPECIFIC: `appendJournal` does NOT populate `JournalEntry.commitHead` (it
   * records `commitHeads(seq) = head` in a side map), and `injectHeadGap` advances the head
   * watermark WITHOUT a journal row (deliberately desyncing head from seq). So each entry's head
   * is resolved through the ACTUAL [[commitHeads]] map — NEVER assumed equal to its seq, and
   * NEVER read from the (unset) `JournalEntry.commitHead` field. The RETURNED rows are COPIES
   * with `commitHead` populated from that map (the store's own rows are never mutated), so the
   * proof is self-describing for `M2Invalidation.canSkip` (which keys its contiguity re-check on
   * `commitHead`). Runs entirely under the store lock; performs NO mutation, NO reset and NO
   * weakening of the journal or the head.
   */
  override def journalRange(forestId: ForestId, afterHead: Long, throughHead: Long)
      : Option[List[JournalEntry]] =
    withLock {
      journalRangeCalls += 1
      // A's trait contract: REQUIRE `throughHead <= committed forest head` for a STRICTLY-POSITIVE
      // range (a stray head beyond the committed head can never cover). An EQUAL interval is the
      // trivial empty proof (`prove` => `Some(Nil)`) and is NOT head-bounded — so `journalRange(F,
      // 7, 7)` is `Some(Nil)` even at head 0. NOTE the deliberate asymmetry the differential pins:
      // the STORE yields `Some(Nil)` for an equal interval, but C's `canSkip` REJECTS it (a skip
      // needs a strictly-positive interval) => `canSkip` is false where `journalRange` is `Some(Nil)`.
      if throughHead > afterHead && throughHead > heads.getOrElse(forestId, 0L) then None
      else
        // Resolve each forest entry to its ACTUAL commit head via the commitHeads map
        // (appendJournal NEVER populates `JournalEntry.commitHead`; injectHeadGap deliberately
        // desyncs head from seq), keep the forest-scoped rows inside (afterHead, throughHead],
        // and hand them to the REAL core validator `JournalRangeProof.prove` — keyed on
        // `commit_head`, NEVER a sequence number — in the journal's ACTUAL APPEND ORDER: the
        // ListBuffer iteration IS append order and is NEVER re-sorted (a sort could mask an
        // ordering bug; prove's ascending walk rejects any deviation fail-closed). prove owns
        // EVERY fail-closed branch uniformly: negative afterHead, inverted, equal (=> Some(Nil)),
        // oversize (> 256), near-`Long.MaxValue` overflow, and any hole / duplicate /
        // non-ascending / underrun / foreign-forest row => None. The candidate list is bounded at
        // `MaxRange + 1` BEFORE `.toList` so an oversized range never hands prove an unbounded
        // list. Returned rows are COPIES carrying `commitHead` from the map (the store's own rows
        // are NEVER mutated), so the proof is self-describing for `M2Invalidation.canSkip`'s
        // independent contiguity re-check.
        val ranged = journalLog.iterator
          .filter(_.forestId == forestId)
          .map(entry => (commitHeads.getOrElse(entry.seq, 0L), entry))
          .filter { case (head, _) => head > afterHead && head <= throughHead }
          .take(JournalRangeProof.MaxRange + 1)
          .toList
          .map { case (head, entry) => entry.copy(commitHead = head) }
        JournalRangeProof.prove(ranged, forestId, afterHead, throughHead)
    }

  // ------------------------------------------------------------------ topology hooks

  def addNode(node: TreeNode, events: List[HistoryEvent] = Nil): Unit =
    withLock {
      if nodes.contains(node.id) then throw ReadRequestError(s"node already exists: ${node.id.value}")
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
      nodes(node.id) = node
      if events.nonEmpty then nodeEventsMap(node.id) = nodeEventsMap.getOrElse(node.id, Nil) ++ events
      rebuildChildIndex()
      val convRev = conversations.get(node.conversationId).map(_.claimRev).getOrElse(0L)
      val convOwner = conversations.get(node.conversationId).flatMap(ownerOf)
      appendJournal(node.forestId, node.conversationId, "node-upsert", convRev, convRev, convOwner)
      // A topology change is a GLOBAL invalidation => bump viewEpoch under the same lock.
      viewEpoch += 1
    }

  def removeNode(nodeId: NodeId): Int =
    withLock {
      nodes.get(nodeId) match
        case None => 0
        case Some(root) =>
          val removed = mutable.Buffer.empty[TreeNode]
          def walk(n: TreeNode): Unit =
            removed += n
            if !n.hidden then childrenIndex.getOrElse(n.id, Nil).foreach(walk)
          walk(root)
          removed.foreach { n =>
            graves(n.id) = NodeGrave(n.id, n.forestId, n.workspaceId, n.parentId, n.kind, n.birth, n.severity)
            nodes.remove(n.id)
            nodeEventsMap.remove(n.id)
          }
          rebuildChildIndex()
          val convRev = conversations.get(root.conversationId).map(_.claimRev).getOrElse(0L)
          val convOwner = conversations.get(root.conversationId).flatMap(ownerOf)
          appendJournal(root.forestId, root.conversationId, "node-remove", convRev, convRev, convOwner)
          // A topology change is a GLOBAL invalidation => bump viewEpoch under the same lock.
          viewEpoch += 1
          removed.length
    }

  def updateSeverity(nodeId: NodeId, severity: Long): Unit =
    withLock {
      nodes.get(nodeId) match
        case None => throw ReadRequestError(s"missing node: ${nodeId.value}")
        case Some(n) =>
          if n.kind == NodeKind.Root then
            throw ReadRequestError(s"root nodes order by birth, not severity: ${nodeId.value}")
          nodes(nodeId) = n.copy(severity = severity)
          rebuildChildIndex()
          val convRev = conversations.get(n.conversationId).map(_.claimRev).getOrElse(0L)
          val convOwner = conversations.get(n.conversationId).flatMap(ownerOf)
          appendJournal(n.forestId, n.conversationId, "severity", convRev, convRev, convOwner)
          // A topology change is a GLOBAL invalidation => bump viewEpoch under the same lock.
          viewEpoch += 1
    }

  /**
   * Batch topology hook (test-only): insert many nodes with ONE journal row + ONE head
   * advance (a single commit), so a projection sees them as one wake — deterministic
   * patch-shape tests (e.g. the >256-op oversize reset).
   */
  def addNodesBatch(batch: List[TreeNode]): Unit =
    withLock {
      batch.foreach { node =>
        if nodes.contains(node.id) then
          throw ReadRequestError(s"node already exists: ${node.id.value}")
        if !conversations.contains(node.conversationId) then
          throw ReadRequestError(s"root node references a missing conversation: ${node.conversationId.value}")
        nodes(node.id) = node
      }
      rebuildChildIndex()
      val first = batch.headOption
        .flatMap(n => conversations.get(n.conversationId))
        .getOrElse(throw ReadRequestError("addNodesBatch: empty or unknown conversation"))
      appendJournal(SyntheticSeed.forestId, first.id, "node-upsert",
        first.claimRev, first.claimRev, ownerOf(first))
      // A topology change is a GLOBAL invalidation => bump viewEpoch under the same lock.
      viewEpoch += 1
    }

  /**
   * Batch severity hook (test-only): change many severities with ONE journal row + ONE
   * head advance, so the next projection tick diffs them as a single commit (oversize
   * patch tests).
   */
  def updateSeveritiesBatch(severities: Map[NodeId, Long]): Unit =
    withLock {
      severities.foreach { case (nodeId, severity) =>
        nodes.get(nodeId) match
          case None => throw ReadRequestError(s"missing node: ${nodeId.value}")
          case Some(n) =>
            if n.kind == NodeKind.Root then
              throw ReadRequestError(s"root nodes order by birth, not severity: ${nodeId.value}")
            nodes(nodeId) = n.copy(severity = severity)
      }
      rebuildChildIndex()
      val first = severities.keys.headOption.flatMap(nodes.get)
        .flatMap(n => conversations.get(n.conversationId))
        .getOrElse(throw ReadRequestError("updateSeveritiesBatch: empty"))
      appendJournal(SyntheticSeed.forestId, first.id, "severity",
        first.claimRev, first.claimRev, ownerOf(first))
      // A topology change is a GLOBAL invalidation => bump viewEpoch under the same lock.
      viewEpoch += 1
    }

  // ------------------------------------------------------------------ ForestReads (welcome surface)

  def workspacesFor(actor: ActorId): IO[List[String]] = IO {
    withLock {
      memberships.filter(m => m.actor == actor && m.grants.contains(StoreGrant.Read))
        .map(_.workspaceId.value).distinct.sorted.toList
    }
  }

  def grantsFor(actor: ActorId): IO[List[String]] = IO {
    withLock {
      val grants = memberships.filter(_.actor == actor).flatMap(_.grants).toSet
      List("Read", "Claim", "Plant").filter(name => grants.contains(StoreGrant.valueOf(name)))
    }
  }

  def snapshot(actor: ActorId, rowLimit: Int): IO[WindowSnapshot] = IO {
    val limit = math.max(1, math.min(rowLimit, 500))
    val forestId = ForestId("main")
    val page = window(actor, forestId, WindowRequest(anchor = None, after = limit - 1, maxRows = limit))
    val nodes = page.nodes.map { n =>
      NodeRecord(
        id = n.id.value,
        born = n.birth.toDouble,
        state = n.status.toString,
        parent = n.parentId.map(_.value),
        conversation = Some(M2CoreBridge.conversationOf(n)),
        assignment = None,
        badge = "",
        topLevelCanvas = None,
        claim =
          if n.kind == NodeKind.Root then
            Some(ClaimBadge(
              owner = n.owner match
                case Ownership.Owned(by) => Some(by.value)
                case Ownership.Unowned   => None,
              claimRev = Counter.of(n.claimRev.toString).getOrElse(Counter.of("0").get),
            ))
          else None,
      )
    }
    WindowSnapshot(page.head, nodes)
  }

  // ------------------------------------------------------------------ internals

  private def rebuildChildIndex(): Unit =
    val grouped = mutable.Map.empty[NodeId, mutable.Buffer[TreeNode]]
    nodes.values.foreach { n =>
      n.parentId.foreach(p => grouped.getOrElseUpdate(p, mutable.Buffer.empty) += n)
    }
    childrenIndex = grouped.map { case (p, buf) =>
      p -> ReadPolicy.sortChildren(buf.toList)
    }.toMap

  private def withLock[A](body: => A): A =
    lock.lock()
    try body
    finally lock.unlock()

