package darkforest.server

import cats.effect.{IO, Ref}
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import darkforest.core.*
import darkforest.memory.MemoryStore

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * Private-protocol connector tests (server/m3-private-contract.md §7) — executor K. STATIC
 * SLOT: authored, NOT compiled/executed until the coordinator's explicit grant.
 *
 * Two layers, both against the PURELY IN-PROCESS [[PrivateCanvasFakeCapability]] (the only
 * synthetic transport; test scope only — no sockets, no files, no environment):
 *   1. connector level — [[PrivateCanvasAdapter]] vs the fake capability: the exact closed
 *      method/body set (+ the PURE closed body renderer pinned by independent re-parse),
 *      stable-id confirmation, allowlist+registration gates, definite pre-action failures,
 *      timeout-after-recorded-success + same-id lookup, mismatched/partial/untrimmed evidence,
 *      unknown/ambiguous fail-closed (incl. capability SYNCHRONOUS throws sanitized),
 *      at-most-once effects (ATTEMPTS vs recorded EFFECTS counted separately), bounded
 *      timeouts and payload-free diagnostics;
 *   2. worker level — the REAL [[CreationWorker.dispatchJob]] over the REAL
 *      [[MemoryStore]] (test scope via build.sbt `memory % "test->compile"`; NO store harness
 *      is duplicated here) driven by the private connector.
 *
 * All waits are bounded (test-instructed delays only); no test may hang. Synthetic data only.
 */
class PrivateCanvasAdapterSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val maple = SyntheticSeed.maple
  private val ana = SyntheticSeed.ana
  private val OakPath = "/synthetic/oak"
  private val MaplePath = "/synthetic/maple"

  // Canonical lowercase UUID fixtures (same fixtures as the D worker spec; no new ids).
  private val U1 = "6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9f"
  private val U2 = "1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081"

  private val TimeoutMs = 500L
  private val ShortTimeoutMs = 50L

  private def runIO[A](io: IO[A]): A = io.unsafeRunSync()

  private def newCapability(
      paths: Set[String] = PrivateCanvasFakeCapability.SyntheticPaths,
      profiles: Set[String] = PrivateCanvasFakeCapability.SyntheticProfiles,
  ): PrivateCanvasFakeCapability = PrivateCanvasFakeCapability(paths, profiles)

  private def newAdapter(
      capability: PrivateCanvasCapability,
      allowlist: Set[String] = Set("scout", "gardener"),
      timeoutMs: Long = TimeoutMs,
      paths: Map[WorkspaceId, String] = Map(oak -> OakPath, maple -> MaplePath),
  ): PrivateCanvasAdapter =
    PrivateCanvasAdapter(capability, paths, allowlist, timeoutMs)

  private def createRequest(
      uuid: String = U1,
      conversationId: Option[String] = None,
      workspace: String = "oak",
      profile: String = "scout",
  ): CanvasCreateRequest =
    CanvasCreateRequest(forest.value, uuid,
      conversationId.getOrElse(s"${Creation.CanonicalPrefix}$uuid"), workspace, profile)

  private def witness(
      id: Option[String] = Some(U1),
      kind: Option[String] = Some("LocalWorkspace"),
      dir: Option[String] = Some(OakPath),
      profile: Option[String] = Some("scout"),
  ): PrivateCreateWitness = PrivateCreateWitness(id, kind, dir, profile)

  private def raisesIoError(io: IO[Any]): CanvasIoError =
    runIO(io.attempt) match
      case Left(error: CanvasIoError) => error
      case Left(other) => fail(s"expected CanvasIoError, got $other")
      case Right(value) => fail(s"expected an ambiguous CanvasIoError, got $value")

  // ------------------------------------------------------------------ 1. connector level

  test("create issues the EXACT closed legacy sequence and body; by-id lookup is read-only") {
    val cap = newCapability()
    val adapter = newAdapter(cap)
    assertEquals(runIO(adapter.create(createRequest())), CanvasCreateReply.Accepted)
    assertEquals(cap.workspacesCalls.get(), 1)
    assertEquals(cap.profilesCalls.get(), 1)
    assertEquals(cap.posts.size, 1)
    assertEquals(cap.posts.peek(),
      PrivateConversationRequest(U1, "LocalWorkspace", OakPath, "scout"))
    assertEquals(cap.lookups.size, 0) // no hidden extra actions
    assertEquals(runIO(adapter.lookup(U1, "oak", "scout")), CanvasLookupReply.Found)
    assertEquals(cap.lookups.asScala.toList, List(U1))
    assertEquals(cap.posts.size, 1) // lookup never creates
    // The seam's path mapping is the documented legacy set (contract §3).
    assertEquals(PrivateCanvasOps.WorkspacesPath, "/api/workspaces")
    assertEquals(PrivateCanvasOps.AgentProfilesPath, "/api/agent-profiles")
    assertEquals(PrivateCanvasOps.ConversationsPath, "/api/conversations")
    assertEquals(PrivateCanvasOps.ConversationByIdPrefix, "/api/conversations/")
    assertEquals(PrivateCanvasOps.LocalWorkspaceKind, "LocalWorkspace")
  }

  test("outbound body renderer pins the EXACT legacy snake-case/nested key set") {
    val cap = newCapability()
    assertEquals(runIO(newAdapter(cap).create(createRequest())), CanvasCreateReply.Accepted)
    // Pin the body INDEPENDENTLY on the captured request: render, re-parse, assert structure.
    val captured = cap.posts.peek()
    val rendered = captured.renderBody
    val parsed = ujson.read(rendered.render())
    val root = parsed match
      case obj: ujson.Obj => obj
      case other => fail(s"expected a JSON object, got $other")
    assertEquals(root.value.keySet.toSet, Set("conversation_id", "workspace", "agent_profile_id"))
    val conversationId = root.value("conversation_id") match
      case ujson.Str(s) => s
      case other => fail(s"expected conversation_id string, got $other")
    assertEquals(conversationId, U1)
    val workspace = root.value("workspace") match
      case obj: ujson.Obj => obj
      case other => fail(s"expected workspace object, got $other")
    assertEquals(workspace.value.keySet.toSet, Set("kind", "working_dir"))
    val kind = workspace.value("kind") match
      case ujson.Str(s) => s
      case other => fail(s"expected kind string, got $other")
    assertEquals(kind, "LocalWorkspace")
    val workingDir = workspace.value("working_dir") match
      case ujson.Str(s) => s
      case other => fail(s"expected working_dir string, got $other")
    assertEquals(workingDir, OakPath)
    val agentProfileId = root.value("agent_profile_id") match
      case ujson.Str(s) => s
      case other => fail(s"expected agent_profile_id string, got $other")
    assertEquals(agentProfileId, "scout")
    // The rendered literal is the exact legacy body: `render()` uses the pinned defaults
    // (indent = -1 compact, escapeUnicode = false) and ujson.Obj is a LinkedHashMap, so the
    // key order is the insertion order of renderBody (ujson/Value.scala + BaseCharRenderer.scala).
    assertEquals(rendered.render(),
      s"""{"conversation_id":"$U1","workspace":{"kind":"LocalWorkspace","working_dir":"$OakPath"},"agent_profile_id":"scout"}""")
  }

  test("stable-id confirmation: full witness Accepted; SAME-id lookup Found; mismatch ambiguous") {
    val cap = newCapability()
    val adapter = newAdapter(cap)
    assertEquals(runIO(adapter.create(createRequest())), CanvasCreateReply.Accepted)
    assertEquals(runIO(adapter.lookup(U1, "oak", "scout")), CanvasLookupReply.Found)
    // A lookup whose witness binding mismatches is ambiguous — never a silent Found.
    raisesIoError(adapter.lookup(U1, "oak", "gardener"))
    assertEquals(cap.posts.size, 1)
  }

  test("authorized allowlist + registration gate the POST (definite, closed codes)") {
    // Profile OUTSIDE the local allowlist: definite refusal, ZERO capability calls.
    val cap1 = newCapability()
    val adapter1 = newAdapter(cap1, allowlist = Set("scout"))
    assertEquals(runIO(adapter1.create(createRequest(profile = "gardener"))),
      CanvasCreateReply.Refused("unknownProfile"))
    assertEquals(cap1.workspacesCalls.get() + cap1.profilesCalls.get() + cap1.posts.size, 0)

    // Workspace OUTSIDE the trusted mapping: definite refusal, ZERO capability calls.
    assertEquals(runIO(adapter1.create(createRequest(workspace = "unknown"))),
      CanvasCreateReply.Refused("unknownWorkspace"))

    // Mapped path NOT in the remote registry: definite refusal after the workspace read,
    // ZERO posts (legacy early refusal — the profile read is skipped, no extra actions).
    val cap2 = newCapability(paths = Set(MaplePath))
    assertEquals(runIO(newAdapter(cap2).create(createRequest())),
      CanvasCreateReply.Refused("unknownWorkspace"))
    assertEquals(cap2.workspacesCalls.get(), 1)
    assertEquals(cap2.profilesCalls.get(), 0)
    assertEquals(cap2.posts.size, 0)

    // Profile NOT in the remote registry: definite refusal, ZERO posts.
    val cap3 = newCapability(profiles = Set("scout"))
    assertEquals(runIO(newAdapter(cap3).create(createRequest(profile = "gardener"))),
      CanvasCreateReply.Refused("unknownProfile"))
    assertEquals(cap3.workspacesCalls.get(), 1)
    assertEquals(cap3.profilesCalls.get(), 1)
    assertEquals(cap3.posts.size, 0)
  }

  test("definite pre-action failures: invalid uuid/path/profile refuse with ZERO capability calls") {
    val cap = newCapability()
    assertEquals(runIO(newAdapter(cap).create(
      createRequest(uuid = "uuid-0001"))), CanvasCreateReply.Refused("uuidMismatch"))
    assertEquals(runIO(newAdapter(cap).create(
      createRequest(conversationId = Some("canvas:not-the-uuid")))),
      CanvasCreateReply.Refused("uuidMismatch"))
    // Invalid mapped PATH shapes (plant.py folder(): absolute, no '..', control chars).
    val relative = newAdapter(cap, paths = Map(oak -> "relative/path"))
    assertEquals(runIO(relative.create(createRequest())),
      CanvasCreateReply.Refused("unknownWorkspace"))
    val escaping = newAdapter(cap, paths = Map(oak -> "/synthetic/../etc"))
    assertEquals(runIO(escaping.create(createRequest())),
      CanvasCreateReply.Refused("unknownWorkspace"))
    // Invalid profile text (control chars / empty).
    val control = newAdapter(cap, allowlist = Set("scout\n"))
    assertEquals(runIO(control.create(createRequest(profile = "scout\n"))),
      CanvasCreateReply.Refused("unknownProfile"))
    assertEquals(runIO(newAdapter(cap, allowlist = Set("")).create(createRequest(profile = ""))),
      CanvasCreateReply.Refused("unknownProfile"))
    // NOTHING reached the capability: no effect before validation.
    assertEquals(cap.workspacesCalls.get() + cap.profilesCalls.get() + cap.posts.size, 0)
  }

  test("timeout-after-recorded success: ambiguous create, then SAME-id lookup resolves; no retry") {
    val cap = newCapability()
    cap.postDelayMs = 300L // records FIRST, then answers late
    val adapter = newAdapter(cap, timeoutMs = ShortTimeoutMs) // 50ms budget « 300ms delay
    val error = raisesIoError(adapter.create(createRequest()))
    assert(!error.getMessage.contains(U1), "diagnostics must not carry the uuid")
    assertEquals(cap.posts.size, 1) // exactly one POST attempt — never re-created
    // The record survived the cancelled reply wait: the same-id lookup finds it.
    assertEquals(runIO(adapter.lookup(U1, "oak", "scout")), CanvasLookupReply.Found)
    assertEquals(cap.posts.size, 1)
    assertEquals(cap.lookups.asScala.toList, List(U1))
  }

  test("mismatched, partial and untrimmed acks are AMBIGUOUS (never Accepted)") {
    val variants = List(
      witness(id = Some(U2)),           // wrong id
      witness(id = None),               // missing id (incomplete ack)
      witness(id = Some(s" $U1")),      // untrimmed id never matches exactly
      witness(kind = None),             // missing workspace kind
      witness(kind = Some("RemoteWorkspace")), // wrong kind
      witness(dir = None),              // missing working dir
      witness(dir = Some("/other")),    // wrong working dir
      witness(dir = Some(s"$OakPath ")), // untrimmed working dir
      witness(profile = None),          // missing profile
      witness(profile = Some("gardener")), // wrong profile
      witness(profile = Some(" scout")),   // untrimmed profile
    )
    variants.foreach { w =>
      val cap = newCapability()
      cap.postScript.enqueue(Right(PrivateCreateOutcome.Acked(w)))
      val error = raisesIoError(newAdapter(cap).create(createRequest()))
      assertEquals(cap.posts.size, 1) // one attempt per create call; no hidden retry
      assert(error.getMessage.nonEmpty)
    }
  }

  test("unknown/ambiguous evidence fails closed; only whitelisted refusal codes pass") {
    // Generic capability error → ambiguous (never Refused/Accepted).
    val cap1 = newCapability()
    cap1.postScript.enqueue(Left(new RuntimeException("boom")))
    raisesIoError(newAdapter(cap1).create(createRequest()))

    // Refusal code OUTSIDE the closed set → ambiguous; the code is NEVER echoed.
    val cap2 = newCapability()
    cap2.postScript.enqueue(Right(PrivateCreateOutcome.Refused("weird-peer-code")))
    val error = raisesIoError(newAdapter(cap2).create(createRequest()))
    assert(!error.getMessage.contains("weird-peer-code"), "refusal code must not leak")

    // Whitelisted refusal code passes through unchanged (definite).
    val cap3 = newCapability()
    cap3.postScript.enqueue(Right(PrivateCreateOutcome.Refused("unknownProfile")))
    assertEquals(runIO(newAdapter(cap3).create(createRequest())),
      CanvasCreateReply.Refused("unknownProfile"))

    // Duplicate post-create conflict (409) → ambiguous; lookup decides, never a retry.
    val cap4 = newCapability() // records the binding; the scripted answer is Conflict
    cap4.postScript.enqueue(Right(PrivateCreateOutcome.Conflict))
    val adapter4 = newAdapter(cap4)
    raisesIoError(adapter4.create(createRequest()))
    assertEquals(runIO(adapter4.lookup(U1, "oak", "scout")), CanvasLookupReply.Found)

    // Lookup evidence: error → ambiguous; mismatched witness → ambiguous; Missing → NotFound.
    val cap5 = newCapability()
    cap5.lookupScript.enqueue(Left(new CanvasIoError("down")))
    raisesIoError(newAdapter(cap5).lookup(U1, "oak", "scout"))
    cap5.lookupScript.enqueue(Right(PrivateConversationOutcome.Found(witness(dir = Some("/other")))))
    raisesIoError(newAdapter(cap5).lookup(U1, "oak", "scout"))
    cap5.lookupScript.enqueue(Right(PrivateConversationOutcome.Missing))
    assertEquals(runIO(newAdapter(cap5).lookup(U2, "oak", "scout")), CanvasLookupReply.NotFound)
  }

  test("no secrets/payload in exceptions or diagnostics") {
    val cap = newCapability()
    // A capability failure whose MESSAGE carries marker data must not leak into diagnostics.
    cap.workspacesScript = Some(Left(new IllegalArgumentException("secret-marker-value")))
    val error = raisesIoError(newAdapter(cap).create(createRequest()))
    val message = error.getMessage
    assert(!message.contains("secret-marker-value"), "cause payload leaked into the message")
    assert(message.contains("IllegalArgumentException"), "exception CLASS name is allowed")
    // Registry/lookup ambiguities never carry uuid/path/profile values either.
    val cap2 = newCapability()
    cap2.lookupScript.enqueue(Left(new RuntimeException(U1)))
    val lookupError = raisesIoError(newAdapter(cap2).lookup(U1, "oak", "scout"))
    assert(!lookupError.getMessage.contains(U1))
    assert(!lookupError.getMessage.contains(OakPath))
    assert(!lookupError.getMessage.contains("scout"))
  }

  test("bounded per-call timeout: a hung capability cannot hang the adapter") {
    val cap = newCapability()
    cap.postDelayMs = 5000L
    val adapter = newAdapter(cap, timeoutMs = ShortTimeoutMs)
    val started = System.nanoTime()
    raisesIoError(adapter.create(createRequest()))
    val elapsedMs = (System.nanoTime() - started) / 1000000L
    assert(elapsedMs < 2000L, s"bounded timeout escaped: ${elapsedMs}ms")
  }

  test("a capability synchronous throw (before any IO exists) is captured and sanitized") {
    // Every method throws SYNCHRONOUSLY with marker payload in the message — none of it may
    // escape into our diagnostics; only the exception CLASS name is allowed.
    val throwing = new PrivateCanvasCapability:
      def fetchWorkspaces(): IO[PrivateWorkspaceRegistry] =
        throw new IllegalStateException("payload-marker-workspaces")
      def fetchAgentProfiles(): IO[PrivateProfileRegistry] =
        IO.pure(PrivateProfileRegistry(Set("scout", "gardener")))
      def postConversation(request: PrivateConversationRequest): IO[PrivateCreateOutcome] =
        throw new RuntimeException("payload-marker-post")
      def fetchConversation(uuid: String): IO[PrivateConversationOutcome] =
        throw new CanvasIoError("payload-marker-lookup")

    val createError = raisesIoError(newAdapter(throwing).create(createRequest()))
    assert(!createError.getMessage.contains("payload-marker"), "sync-throw payload leaked")
    assert(createError.getMessage.contains("IllegalStateException"), "class name is allowed")

    // The POST-phase sync throw: registry reads succeed, postConversation throws.
    val throwingPost = new PrivateCanvasCapability:
      def fetchWorkspaces(): IO[PrivateWorkspaceRegistry] =
        IO.pure(PrivateWorkspaceRegistry(Set(OakPath)))
      def fetchAgentProfiles(): IO[PrivateProfileRegistry] =
        IO.pure(PrivateProfileRegistry(Set("scout", "gardener")))
      def postConversation(request: PrivateConversationRequest): IO[PrivateCreateOutcome] =
        throw new RuntimeException("payload-marker-post")
      def fetchConversation(uuid: String): IO[PrivateConversationOutcome] =
        IO.pure(PrivateConversationOutcome.Missing)
    val postError = raisesIoError(newAdapter(throwingPost).create(createRequest()))
    assert(!postError.getMessage.contains("payload-marker"), "sync-throw payload leaked")
    assert(postError.getMessage.contains("RuntimeException"), "class name is allowed")

    // Lookup: the capability's own CanvasIoError message must NOT pass through.
    val lookupError = raisesIoError(newAdapter(throwing).lookup(U1, "oak", "scout"))
    assert(!lookupError.getMessage.contains("payload-marker"), "sync-throw payload leaked")
    assert(lookupError.getMessage.contains("CanvasIoError"), "class name is allowed")
  }

  test("a hung lookup times out to AMBIGUOUS — never Found unless the witness is exact") {
    // The capability would answer a FULLY matching witness, but only after 3s — far past the
    // 50ms budget: the timeout must produce the ambiguous error, never a Found.
    val hanging = new PrivateCanvasCapability:
      def fetchWorkspaces(): IO[PrivateWorkspaceRegistry] =
        IO.pure(PrivateWorkspaceRegistry(Set(OakPath)))
      def fetchAgentProfiles(): IO[PrivateProfileRegistry] =
        IO.pure(PrivateProfileRegistry(Set("scout", "gardener")))
      def postConversation(request: PrivateConversationRequest): IO[PrivateCreateOutcome] =
        IO.pure(PrivateCreateOutcome.Acked(witness()))
      def fetchConversation(uuid: String): IO[PrivateConversationOutcome] =
        IO.sleep(3.seconds).map(_ => PrivateConversationOutcome.Found(witness()))
    val adapter = PrivateCanvasAdapter(hanging, Map(oak -> OakPath), Set("scout"), ShortTimeoutMs)
    val started = System.nanoTime()
    raisesIoError(adapter.lookup(U1, "oak", "scout"))
    val elapsedMs = (System.nanoTime() - started) / 1000000L
    assert(elapsedMs < 2000L, s"hung lookup escaped the bound: ${elapsedMs}ms")
  }

  test("lookup fails closed WITHOUT any capability call on invalid binding evidence") {
    val cap = newCapability()
    val adapter = newAdapter(cap)
    raisesIoError(adapter.lookup("uuid-0001", "oak", "scout")) // non-canonical uuid
    raisesIoError(adapter.lookup(U1, "unknown", "scout"))      // no trusted mapping
    raisesIoError(adapter.lookup(U1, "oak", "not-allowed"))    // outside local allowlist
    raisesIoError(adapter.lookup(U1, "oak", " scout"))         // untrimmed profile
    // INVALID mapped paths fail closed on lookup too (`..` escape + relative path).
    val escaping = newAdapter(cap, paths = Map(oak -> "/synthetic/../etc"))
    raisesIoError(escaping.lookup(U1, "oak", "scout"))
    val relative = newAdapter(cap, paths = Map(oak -> "relative/path"))
    raisesIoError(relative.lookup(U1, "oak", "scout"))
    val untrimmed = newAdapter(cap, paths = Map(oak -> s" $OakPath"))
    raisesIoError(untrimmed.lookup(U1, "oak", "scout"))
    assertEquals(cap.workspacesCalls.get() + cap.profilesCalls.get() + cap.posts.size +
      cap.lookups.size + cap.recordedEffects.get(), 0)
  }

  // ------------------------------------------------------------------ 2. worker level
  // The REAL CreationWorker.dispatchJob over the REAL MemoryStore (test scope via build.sbt).

  private def newStore(): MemoryStore = MemoryStore()

  private def newPermits(): Semaphore[IO] = Semaphore[IO](1).unsafeRunSync()

  /** Plant (authorized: ana holds Read+Claim+Plant in oak, Synthetic config) and dequeue. */
  private def plantAndTake(
      store: MemoryStore,
      uuid: String,
      commandId: String,
      profile: String = "scout",
      workspace: WorkspaceId = oak,
      now: Long = 1000L,
  ): OutboxJob =
    val outcome = store.plant(
      Plant(forest, ana, CommandId(commandId), workspace, profile), uuid, now)
    assert(outcome.view.isDefined, "the store refused the authorized plant")
    store.takeWork(forest, 1, now + 1L).find(_.uuid == uuid)
      .getOrElse(fail("no dispatched job for the reserved uuid"))

  private def dispatch(
      store: MemoryStore,
      job: OutboxJob,
      adapter: CanvasAdapter,
      callTimeoutMs: Long = ShortTimeoutMs, // worker backstop = 4 × this
  ): Unit =
    val context = CreationWorker.WorkerContext(
      forestId = forest,
      store = store,
      adapter = adapter,
      dbPermits = newPermits(),
      pollMs = 5L,
      backoffMaxMs = 10L,
      recoverMs = 1000000L,
      callTimeoutMs = callTimeoutMs,
      plantConfig = CreationConfig.Synthetic,
    )
    val nextRecovery = Ref.of[IO, Long](0L).unsafeRunSync()
    CreationWorker.dispatchJob(context, job, nextRecovery).unsafeRunSync()

  test("dispatchJob through the private connector: exact body, stable id, Confirmed exactly once") {
    val store = newStore()
    val cap = newCapability()
    val job = plantAndTake(store, U1, "plant-1")
    dispatch(store, job, newAdapter(cap))
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Confirmed))
    assertEquals(cap.workspacesCalls.get(), 1)
    assertEquals(cap.profilesCalls.get(), 1)
    assertEquals(cap.posts.size, 1)
    assertEquals(cap.posts.peek(),
      PrivateConversationRequest(U1, "LocalWorkspace", OakPath, "scout"))
    // The confirmed creation exists as the canonical unclaimed conversation.
    assert(store.lookup(ana, Creation.canonicalId(U1)).isDefined)
    // Effect at most once: nothing re-queues and no second POST ever happens.
    assertEquals(store.takeWork(forest, 1, 5000L).map(_.uuid), Nil)
    assertEquals(cap.posts.size, 1)
  }

  test("worker timeout-after-recorded success resolves by SAME-id lookup; never re-creates") {
    val store = newStore()
    val cap = newCapability()
    cap.postDelayMs = 300L // remote recorded; the reply arrives after the worker backstop
    val job = plantAndTake(store, U1, "plant-timeout")
    // callTimeoutMs 50 → backstop 200ms « 300ms delay ⇒ ambiguous ⇒ lookup-only recovery.
    dispatch(store, job, newAdapter(cap), callTimeoutMs = ShortTimeoutMs)
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Confirmed))
    assertEquals(cap.posts.size, 1) // never re-created
    assertEquals(cap.lookups.asScala.toList, List(U1))
  }

  test("definite remote refusal via the POST reply: ONE attempted POST, ZERO recorded effects") {
    val store = newStore()
    val cap = newCapability()
    cap.recordPosts = false // a definite refusal records NO effect
    cap.postScript.enqueue(Right(PrivateCreateOutcome.Refused("unknownProfile")))
    val job = plantAndTake(store, U1, "plant-refused-reply", profile = "gardener")
    dispatch(store, job, newAdapter(cap))
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Failed))
    assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("unknownProfile"))
    // ATTEMPTS vs EFFECTS: the remote REPLIED, so one POST was attempted — but zero effects.
    assertEquals(cap.posts.size, 1)
    assertEquals(cap.recordedEffects.get(), 0)
    assertEquals(cap.lookups.size, 0) // definite refusal ⇒ no lookup, no re-create
  }

  test("unregistered remote profile refuses at the registry read: ZERO POST attempts") {
    val store = newStore()
    val cap = newCapability(profiles = Set("scout")) // gardener NOT registered remotely
    val job = plantAndTake(store, U1, "plant-refused", profile = "gardener")
    dispatch(store, job, newAdapter(cap))
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Failed))
    assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("unknownProfile"))
    // The registry refusal happens BEFORE any POST: zero POST attempts, zero effects.
    assertEquals(cap.posts.size, 0)
    assertEquals(cap.recordedEffects.get(), 0)
    assertEquals(cap.profilesCalls.get(), 1)
    assertEquals(cap.lookups.size, 0) // definite refusal ⇒ no lookup
  }

  test("local denial through the worker: ZERO capability attempts at all") {
    val store = newStore()
    val cap = newCapability()
    // The worker's binding check passes (Synthetic config grants gardener), but the LOCAL
    // allowlist denies BEFORE any capability call — zero attempts, zero effects.
    val job = plantAndTake(store, U1, "plant-local", profile = "gardener")
    dispatch(store, job, newAdapter(cap, allowlist = Set("scout")))
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Failed))
    assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("unknownProfile"))
    assertEquals(cap.workspacesCalls.get() + cap.profilesCalls.get() + cap.posts.size +
      cap.recordedEffects.get() + cap.lookups.size, 0)
  }

  test("ambiguous ack + unresolved lookup: terminal Uncertain; effect at most once") {
    val store = newStore()
    val cap = newCapability()
    cap.recordPosts = false // nothing was recorded remotely
    cap.postScript.enqueue(Right(PrivateCreateOutcome.Acked(witness(id = Some(U2)))))
    val job = plantAndTake(store, U1, "plant-ambiguous")
    dispatch(store, job, newAdapter(cap))
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Uncertain))
    assertEquals(store.reconcile(forest, U1).flatMap(_.reason), Some("lookupUnresolved"))
    assertEquals(cap.posts.size, 1) // one attempt; the ambiguous path never re-creates
    assertEquals(cap.lookups.asScala.toList, List(U1))
    // Uncertain is terminal and NEVER claimable: no conversation row exists.
    assert(store.lookup(ana, Creation.canonicalId(U1)).isEmpty)
  }

  test("Conflict (duplicate post-create) is ambiguous; the recorded binding resolves Confirmed") {
    val store = newStore()
    val cap = newCapability() // records the binding; the scripted answer is Conflict (409)
    cap.postScript.enqueue(Right(PrivateCreateOutcome.Conflict))
    val job = plantAndTake(store, U1, "plant-conflict")
    dispatch(store, job, newAdapter(cap))
    // Ambiguous ⇒ read-only SAME-id lookup ⇒ the recorded binding matches ⇒ Confirmed.
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Confirmed))
    assertEquals(cap.posts.size, 1) // never retried, never re-created
    assertEquals(cap.lookups.asScala.toList, List(U1))
  }