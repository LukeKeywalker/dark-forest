package darkforest.server

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.memory.MemoryStore

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

/**
 * M9 integration-lane fixtures (M9 assignment: tools/m9/audit/, e2e/m9/ and the
 * M9-prefixed server suites). ADDITIVE ONLY — this file and the three M9 specs are NEW
 * files; no existing guard, build, coverage, support or lane file is edited.
 *
 * DISCIPLINE (shared by every M9 suite):
 *  - SYNTHETIC ONLY: the real reference interpreter [[darkforest.memory.MemoryStore]] over
 *    [[SyntheticSeed]] facts (the `server` module carries `memory % "test->compile"` wiring,
 *    the same axis M3WsSessionSpec uses); frozen synthetic identities and canonical lowercase
 *    UUIDs only. No production paths, no services, no real conversation content, no secrets,
 *    no environment reads.
 *  - COUNT-ONLY EVIDENCE: every assertion is over counts, phases, closed vocabularies and
 *    revision numbers — never over message bodies, raw payloads or identifying examples.
 *  - BOUNDED WAITS: latches with explicit bounds; no test may hang; no `munit.ignore`,
 *    no `assume`, no filtered runs, and no reserved gate marker word appears in any test
 *    title (the M8 laws-inventory lesson).
 *  - FAIL-CLOSED: a missing precondition, a wrong reply kind or a missing observation FAILS
 *    the test explicitly (positive controls kept alongside every negative).
 *
 * The store-level specs drive the REAL interpreters synchronously (deterministic, single
 * lock); the WS-level specs reuse the frozen M3 harness ([[M3TestSupport]]) WITHOUT editing
 * it — the real Ember app, the real `m2:m3:` negotiation and the real M3Session controller.
 */
object M9TestSupport:

  // ------------------------------------------------------------------ frozen synthetic identities

  val Forest: ForestId = SyntheticSeed.forestId // "main"
  val Oak: WorkspaceId = SyntheticSeed.oak
  val Ana: ActorId = SyntheticSeed.ana // worker: Read+Claim+Plant+Manage in oak
  val Ben: ActorId = SyntheticSeed.ben // worker: same grant set in oak
  val Rae: ActorId = SyntheticSeed.rae // READER: Read-only in oak; NO Plant membership
  val Maple: ActorId = ActorId("m9-maple-outsider") // no membership anywhere

  val ProfileGardener: String = "gardener"
  val ProfileScout: String = "scout"
  val UnregisteredProfile: String = "m9-unregistered-profile"
  val UnregisteredWorkspace: String = "m9-unregistered-workspace"

  // Frozen canonical lowercase UUIDs (8-4-4-4-12 hex) — synthetic reservation fixtures.
  val U1: String = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d"
  val U2: String = "b2c3d4e5-f6a7-4b8c-9d0e-1f2a3b4c5d6e"
  val U3: String = "c3d4e5f6-a7b8-4c9d-0e1f-2a3b4c5d6e7f"
  val U4: String = "d4e5f6a7-b8c9-4d0e-1f2a-3b4c5d6e7f80"

  val ConvU1: ConversationId = ConversationId(s"canvas:$U1")
  val ConvU2: ConversationId = ConversationId(s"canvas:$U2")

  // Deterministic synthetic clock values (millis) — the server clock is injected, never read.
  val T0: Long = 1700000000000L
  val T1: Long = T0 + 1000L
  val T2: Long = T0 + 2000L
  val T3: Long = T0 + 60000L // far-future instant: ownership is NOT time-based (no lease)

  /** Bound for every latch wait in the M9 suites (generous; bounded, never unbounded). */
  val LatchBoundMs: Long = 10000L

  // ------------------------------------------------------------------ store fixture

  /**
   * A REAL [[MemoryStore]] with the synthetic baseline (ana/ben workers in oak, rae reader,
   * maple unaffiliated; oak registered; scout+gardener registered and granted to ana/ben).
   * Fresh per test — no shared mutable state between specs.
   */
  def newStore(): MemoryStore = new MemoryStore()

  // ------------------------------------------------------------------ count-only evidence helpers

  /** Number of audit rows with the given outcome kind (and optionally conversation). */
  def auditCount(store: MemoryStore, kind: String, conv: Option[ConversationId] = None): Int =
    store.audit(Forest).count(e =>
      e.outcomeKind == kind && conv.forall(c => e.conversationId == c))

  /** Number of audit rows for one conversation (any kind). */
  def auditCountFor(store: MemoryStore, conv: ConversationId): Int =
    store.audit(Forest).count(_.conversationId == conv)

  /** Number of journal rows with the given op (and optionally conversation). */
  def journalCount(store: MemoryStore, op: String, conv: Option[ConversationId] = None): Int =
    store.journal(Forest).count(e =>
      e.op == op && conv.forall(c => e.conversationId == c))

  /** Number of journal rows for one conversation (any op). */
  def journalCountFor(store: MemoryStore, conv: ConversationId): Int =
    store.journal(Forest).count(_.conversationId == conv)

  /** The single journal row for one conversation, if exactly one exists (count-only view). */
  def singleJournalRow(store: MemoryStore, conv: ConversationId): Option[JournalEntry] =
    val rows = store.journal(Forest).filter(_.conversationId == conv)
    if rows.length == 1 then rows.headOption else None

  // ------------------------------------------------------------------ creation helpers

  def plant(
      store: MemoryStore,
      actor: ActorId,
      commandId: String,
      uuid: String = U1,
      workspace: WorkspaceId = Oak,
      profile: String = ProfileGardener,
      now: Long = T0,
  ): PlantOutcome =
    store.plant(
      Plant(Forest, actor, CommandId(commandId), workspace, profile), uuid, now)

  def statusOf(store: MemoryStore, actor: ActorId, commandId: String): Option[CreationView] =
    store.status(actor, Forest, CommandId(commandId))

  def settle(
      store: MemoryStore,
      uuid: String,
      attempt: Long,
      outcome: SettleOutcome,
      now: Long = T1,
  ): SettleReply =
    store.settle(Forest, uuid, attempt, outcome, now)

  /** Claim/release through the M1 command family with the REAL decision path. */
  def submitIntent(
      store: MemoryStore,
      actor: ActorId,
      commandId: String,
      conv: ConversationId,
      intent: Intent,
  ): CommandOutcome =
    store.submit(Command(Forest, actor, CommandId(commandId), conv, intent))

  def claim(store: MemoryStore, actor: ActorId, commandId: String, conv: ConversationId, rev: Long)
      : CommandOutcome =
    submitIntent(store, actor, commandId, conv, Intent.Claim(rev))

  def release(store: MemoryStore, actor: ActorId, commandId: String, conv: ConversationId, rev: Long)
      : CommandOutcome =
    submitIntent(store, actor, commandId, conv, Intent.Release(rev))

  // ------------------------------------------------------------------ synthetic observer fixtures

  /**
   * A VALID synthetic observer event on the canvas root node of one creation
   * (`conversation` field == the bare canonical uuid; node == "canvas:" + uuid — the
   * [[darkforest.core.ingest.Validate]] conversation-shape rule).
   */
  def canvasRootEvent(uuid: String, eventId: String, t: Double): IngestEvent =
    IngestEvent(
      EventId(eventId),
      NodeId(s"canvas:$uuid"),
      t,
      EventKind.Create,
      EventData.Fields(FieldsData(conversation = Some(uuid)), HistoryLabels.empty),
    )

  /** A VALID synthetic run (session) node observation hanging off one canvas root. */
  def sessionEvent(
      uuid: String,
      sessionId: String,
      eventId: String,
      t: Double,
      state: RunState = RunState.Running,
  ): IngestEvent =
    IngestEvent(
      EventId(eventId),
      NodeId(s"session:$sessionId"),
      t,
      EventKind.Activity,
      EventData.Fields(
        FieldsData(
          parent = Some(NodeId(s"canvas:$uuid")),
          state = Some(state),
          activity = Some(RunActivity.Thinking),
        ),
        HistoryLabels.empty,
      ),
    )

  /** A VALID synthetic agent-node observation (agent control surface) under one canvas root. */
  def agentEvent(uuid: String, agentId: String, eventId: String, t: Double): IngestEvent =
    IngestEvent(
      EventId(eventId),
      NodeId(s"agent:$agentId"),
      t,
      EventKind.Heartbeat,
      EventData.Fields(
        FieldsData(
          parent = Some(NodeId(s"canvas:$uuid")),
          state = Some(RunState.Idle),
        ),
        HistoryLabels.empty,
      ),
    )

  // ------------------------------------------------------------------ bounded latch helper

  /** Await a latch within [[LatchBoundMs]]; returns false on timeout (never hangs). */
  def awaitLatch(latch: CountDownLatch): Boolean =
    latch.await(LatchBoundMs, TimeUnit.MILLISECONDS)

  /**
   * Bounded polling wait until `predicate` holds (the deterministic substitute for fixed
   * sleeps in the WS-level response-loss scenario): checks immediately, then every 5 ms up
   * to [[LatchBoundMs]]. Returns whether the predicate ever held — NO test may hang.
   */
  def awaitUntil(predicate: () => Boolean, boundMs: Long = LatchBoundMs): Boolean =
    val deadline = System.nanoTime() + boundMs * 1000000L
    var done = false
    while !done && System.nanoTime() < deadline do
      done = predicate()
      if !done then Thread.sleep(5L)
    done

  /** A one-shot bounded counter for call-count evidence (test-thread discipline). */
  def counter(): AtomicInteger = new AtomicInteger(0)