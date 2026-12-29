package darkforest.postgres

import darkforest.core.*
import darkforest.core.ingest.*

/**
 * M9 live-create ([DF-M9-LIVE-CREATE]) durable VERIFIED ACTOR BINDING + guard-gate tests for
 * the production PostgreSQL interpreter (lane store-reconcile; core CreationBinding.scala /
 * CreationGuard.scala; migration V10__creation_binding.sql).
 *
 * Focused synthetic coverage of the M9 store contract on TOP of the frozen M3/M5 behavior
 * (PgCreationSpec keeps the original matrix):
 *   - the binding lifecycle: bound strictly BEFORE dispatch, idempotent replay, conflict never
 *     replaces, actor mismatch never substitutes, post-dispatch/terminal refusals, grant
 *     recheck (retryable);
 *   - the dequeue gate: an unbound queued job is HELD (never dispatched, never cancelled, no
 *     state change) and EXCLUDED from the candidate set ENTIRELY — an unbound oldest job must
 *     never STARVE the bound queue behind it — "persist authoritative verified actor binding
 *     before dispatch" is enforced at the storage boundary, restart-safe;
 *   - the confirmation gate: a missing/mismatched binding is terminal Uncertain with the
 *     CLOSED reason codes (bindingMissing / bindingMismatch), the conversation row is never
 *     created, duplicates are Stale; the confirmed CAS CLEARS a stale settle_reason (a
 *     lookup-recovery row never displays a stale reason after confirmation);
 *   - first-visible confirmation still births the conversation EXCLUSIVELY owned by the
 *     persisted original requester at rev 1 (decision 2 unchanged), with the binding in place;
 *   - restart recovery (abandoned + settle) after a crashed dispatch; no re-claim on replay
 *     after an explicit owner release; teammate claim at the fresh revision;
 *   - per-conversation independence: a nested/pre-existing conversation row is NEVER
 *     backfilled, never inherits the root's owner/revision;
 *   - observation-before-response: observer data staged while the creation is pending merges
 *     at confirmation (the [M3-INGEST-HOOK] path) without disturbing the binding gates;
 *   - M9 NESTED Canvas conversations (kind='Run' but their OWN canvas id — mirror reconcile):
 *     the window/resolve/Unclaimed surfaces preserve the node's OWN conversation identity
 *     (own id/owner/claim revision, own live status), claim/release/read/resolve work per-row
 *     with NO ancestor inheritance, and a just-confirmed creation WITHOUT its own staged
 *     observation is a VALID TOP (an unrelated batch never quarantines it); a staged PARENT
 *     edge or a DISAGREEING workspace on a reserved root is rejected (fail closed) before AND
 *     after dispatch; unconfirmed reservations have no visibility;
 *   - M8/legacy preservation: the default schema list stays EXACTLY V1–V9 (the M8 readiness/
 *     mirror pin), V10 is NEVER applied to the shared lifecycle database, the legacy dequeue
 *     dispatches without a binding (byte-identical), and the binding API refuses on a
 *     non-M9 store.
 *
 * ISOLATION: every M9-mode test runs against a DISPOSABLE database (V10 applied there ONLY);
 * the shared lifecycle database stays EXACTLY V1–V9 so the existing pins (PrivateRuntimeSpec's
 * Versions list, the M5 rehearsal migration counts, the M8 readiness probe) never see V10.
 * The legacy/M8-preservation tests stay on the shared database (the default environment).
 * Requires the isolated lifecycle to be running (PgTestEnv). Synthetic only — no real data.
 * Static-only slot: authored, NOT yet executed (the coordinator's build queue runs them).
 */
class PgCreationBindingSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val oak = SyntheticSeed.oak
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  private val T0 = 1700000000.0

  // Canonical lowercase UUID fixtures (8-4-4-4-12 hex; java.util.UUID.toString() shapes).
  private val U1 = "6f9c2b45-1e2a-4c73-9d81-0a5b6c7d8e9f"
  private val U2 = "1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081"
  private val U3 = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
  private val UF = "abcdef01-2345-4678-9abc-def012345678"
  private val UR = "11111111-2222-4333-8444-555555555555" // nested-test root reservation
  private val UC = "66666666-7777-4888-9999-aaaaaaaaaaaa" // nested-test child conversation
  private val UE = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff" // unrelated-batch child
  private val UP = "99999999-8888-4777-aaaa-bbbbbbbbbbbb" // parent for the mismatch fixture
  private val UQ = "44444444-3333-4222-8111-222222222222" // pending workspace-mismatch fixture
  private val UW = "55555555-6666-4777-8888-999999999999" // confirmed workspace-mismatch fixture

  private val REF1 = "gw-subject-0001"
  private val REF2 = "gw-subject-0002"

  // ---- disposable M9 database (V10 isolation) ------------------------------------------------

  /** Replace the database segment of a jdbc URL (query string preserved). */
  private def withDb(url: String, db: String): String =
    val q = url.indexOf('?')
    val (base, query) = if q < 0 then (url, "") else (url.take(q), url.drop(q))
    val idx = base.lastIndexOf('/')
    if idx < 0 then s"$base/$db$query" else s"${base.take(idx)}/$db$query"

  private val m9Db = "darkforest_m9_" + java.util.UUID.randomUUID().toString.replace("-", "")
  private val m9Url = withDb(cfg.url, m9Db)

  private def adminExec(sql: String): Unit =
    val props = new java.util.Properties()
    props.setProperty("user", cfg.user)
    props.setProperty("password", cfg.password)
    // CREATE DATABASE cannot run inside a transaction.
    val conn = java.sql.DriverManager.getConnection(cfg.url, props)
    try conn.createStatement().execute(sql)
    finally conn.close()

  override def beforeAll(): Unit =
    // No reset or reuse: only the guard tears down its run-owned fixture.
    require(cfg.url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/darkforest") && cfg.user == "darkforest")
    adminExec(s"CREATE DATABASE $m9Db")

  // ---- stores ---------------------------------------------------------------------------------

  /** The OPT-IN M9 live-create store on the DISPOSABLE database (V10 + binding enforcement). */
  private def m9Store(): PgStore =
    val store = new PgStore(m9Url, cfg.user, cfg.password, 0, CreationConfig.Synthetic,
      verifiedBindings = true)
    store.ensureSchema()
    Seed.seed(m9Url, cfg.user, cfg.password)
    store

  /** A RESTARTED store instance over the SAME database (no seed — the durable state must
   *  survive; ensureSchema is idempotent). */
  private def restartedM9Store(): PgStore =
    val store = new PgStore(m9Url, cfg.user, cfg.password, 0, CreationConfig.Synthetic,
      verifiedBindings = true)
    store.ensureSchema()
    store

  /** The DEFAULT (legacy) store on the SHARED lifecycle database: byte-identical pre-M9
   *  behavior (V1–V9 only — V10 is NEVER applied there). */
  private def legacyStore(): PgStore =
    val store = new PgStore(cfg.url, cfg.user, cfg.password)
    store.ensureSchema()
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  // ---- M9 mirror-mode fixtures (nested Canvas conversations) -----------------------------------
  // The live M9 store runs in mirror mode with owner-provisioned workspace/authority facts
  // (tools/m9/authority.sql is owner-applied and out of this lane's scope); the synthetic
  // equivalents below register the SAME facts on the disposable database.

  /** The raw producer workspace text the mirror reconcile demands EXACTLY (absolute-path
   *  shape, never the workspace id). */
  private val mirrorPath = "/synthetic/m9/mirror"
  private val mirrorWs = WorkspaceId(PgStore.MirrorWorkspaceId) // "mirror"

  private def mirrorPlantConfig: CreationConfig = CreationConfig(
    registeredWorkspaces = Set(mirrorWs),
    registeredProfiles = CreationConfig.RegisteredProfiles,
    profileGrants = Map(
      ana -> Map(mirrorWs -> Set("scout")),
      ben -> Map(mirrorWs -> Set("scout")),
    ),
  )

  private def m9MirrorStore(): PgStore =
    val store = new PgStore(m9Url, cfg.user, cfg.password, 0, mirrorPlantConfig,
      mirrorWorkspace = Some(mirrorPath), verifiedBindings = true)
    store.ensureSchema()
    Seed.seed(m9Url, cfg.user, cfg.password)
    // Owner-provisioned mirror facts (synthetic equivalents): the mirror workspace registration
    // + memberships (ana/ben worker grants, rae Read-only) in the mirror workspace.
    execOn(m9Url, s"INSERT INTO workspaces (forest_id, workspace_id) " +
      s"VALUES ('${forest.value}', '${PgStore.MirrorWorkspaceId}')")
    val memberships = List(
      (ana, List("Read", "Claim", "Plant", "Manage")),
      (ben, List("Read", "Claim", "Plant", "Manage")),
      (rae, List("Read")),
    )
    for
      (actor, perms) <- memberships
      perm <- perms
    do
      execOn(m9Url, s"INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) " +
        s"VALUES ('${forest.value}', '${actor.value}', '${PgStore.MirrorWorkspaceId}', '$perm')")
    store

  // ---- command/action helpers -------------------------------------------------------------------

  private def plant(
      actor: ActorId = ana,
      commandId: String = "plant-1",
      workspace: WorkspaceId = oak,
      profile: String = "scout",
  ): Plant = Plant(forest, actor, CommandId(commandId), workspace, profile)

  private def mirrorPlant(
      actor: ActorId = ana,
      commandId: String = "plant-1",
  ): Plant = Plant(forest, actor, CommandId(commandId), mirrorWs, "scout")

  private def bind(
      uuid: String = U1,
      actor: ActorId = ana,
      ref: String = REF1,
      at: Long = 1000L,
  ): VerifiedActorBinding = VerifiedActorBinding(forest, uuid, actor, ref, at)

  private def claimCmd(actor: ActorId, commandId: String, cid: ConversationId, rev: Long): Command =
    Command(forest, actor, CommandId(commandId), cid, Intent.Claim(rev))

  private def releaseCmd(actor: ActorId, commandId: String, cid: ConversationId, rev: Long): Command =
    Command(forest, actor, CommandId(commandId), cid, Intent.Release(rev))

  private def revokePlant(actor: ActorId, workspaceId: WorkspaceId): Unit =
    Seed.exec(m9Url, cfg.user, cfg.password,
      "DELETE FROM membership_grants WHERE forest_id = ? AND actor_id = ? AND workspace_id = ? AND permission = 'Plant'",
      ps => { ps.setString(1, forest.value); ps.setString(2, actor.value); ps.setString(3, workspaceId.value) })

  private def grantPlant(actor: ActorId, workspaceId: WorkspaceId): Unit =
    Seed.exec(m9Url, cfg.user, cfg.password,
      "INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES (?, ?, ?, 'Plant')",
      ps => { ps.setString(1, forest.value); ps.setString(2, actor.value); ps.setString(3, workspaceId.value) })

  // ---- direct SQL helpers (URL-parameterized; synthetic negative controls) -----------------------

  private def execOn(url: String, sql: String): Unit =
    Seed.exec(url, cfg.user, cfg.password, sql, _ => ())

  /** M9 tests default to the DISPOSABLE database; legacy tests pass cfg.url explicitly. */
  private def exec(sql: String): Unit = execOn(m9Url, sql)

  private def countOn(url: String, sql: String): Long =
    val props = new java.util.Properties()
    props.setProperty("user", cfg.user)
    props.setProperty("password", cfg.password)
    val conn = java.sql.DriverManager.getConnection(url, props)
    try
      val st = conn.createStatement()
      val rs = st.executeQuery(sql)
      val n = if rs.next() then rs.getLong(1) else -1L
      rs.close(); st.close()
      n
    finally conn.close()

  private def count(sql: String): Long = countOn(m9Url, sql)

  private def ownerRevOn(url: String, cid: String): Option[(Option[String], Long)] =
    val props = new java.util.Properties()
    props.setProperty("user", cfg.user)
    props.setProperty("password", cfg.password)
    val conn = java.sql.DriverManager.getConnection(url, props)
    try
      val st = conn.prepareStatement(
        "SELECT owner_id, claim_rev FROM conversations WHERE conversation_id = ?")
      try
        st.setString(1, cid)
        val rs = st.executeQuery()
        val out =
          if rs.next() then
            val owner = Option(rs.getString(1))
            val rev = rs.getLong(2)
            Some((owner, rev))
          else None
        rs.close()
        out
      finally st.close()
    finally conn.close()

  private def ownerRev(cid: String): Option[(Option[String], Long)] = ownerRevOn(m9Url, cid)

  // ---- ingest fixtures (PgIngestSpec shapes) ------------------------------------------------------

  private def canvasNode(uuid: String): NodeId = NodeId(s"canvas:$uuid")

  /** Shared-database (legacy world) root observation: workspace text 'oak'. */
  private def createEv(id: String, uuid: String, t: Double): IngestEvent =
    IngestEvent(EventId(id), canvasNode(uuid), t, EventKind.Create, EventData.fields(FieldsData(
      conversation = Some(uuid),
      metadata = Map(MetadataField.Workspace -> "oak"))))

  /** Mirror-mode root observation: the workspace text is the CONFIGURED mirror path (exact
   *  equality), optionally with a parent edge (the nested/correction fixtures). */
  private def mirrorRootEv(
      id: String,
      uuid: String,
      parent: Option[NodeId],
      t: Double,
      workspace: String = mirrorPath,
  ): IngestEvent =
    IngestEvent(EventId(id), canvasNode(uuid), t, EventKind.Create, EventData.fields(FieldsData(
      conversation = Some(uuid),
      parent = parent,
      metadata = Map(MetadataField.Workspace -> workspace))))

  // ---- schema isolation (the M8 pin + V10 database isolation) ------------------------------------

  test("the default migration list stays EXACTLY V1–V9; V10 exists ONLY on the disposable M9 database") {
    // The M8 private runtime readiness probe and the mirror DB pin the recorded schema to
    // EXACTLY V1–V9 — appending V10 to Versions would change M8 read-only behavior.
    assert(!Migrations.Versions.contains("V10__creation_binding"))
    assertEquals(Migrations.Versions.size, 9)
    assertEquals(Migrations.M9LiveVersions, Migrations.Versions :+ "V10__creation_binding")
    // The M9 store applies V10 and creates the binding table — ON THE DISPOSABLE DATABASE ONLY.
    val m9 = m9Store()
    assertEquals(countOn(m9Url,
      "SELECT count(*) FROM schema_migrations WHERE version = 'V10__creation_binding'"), 1L)
    assertEquals(countOn(m9Url,
      "SELECT count(*) FROM information_schema.tables WHERE table_schema = current_schema() " +
        "AND table_name = 'creation_bindings'"), 1L)
    // The shared lifecycle database NEVER sees V10: the existing pins keep an exact V1–V9 set.
    val legacy = legacyStore()
    assertEquals(countOn(cfg.url, "SELECT count(*) FROM schema_migrations"), 9L)
    assertEquals(countOn(cfg.url,
      "SELECT count(*) FROM schema_migrations WHERE version IN " +
        "('V1__initial','V2__reads','V3__projection_and_commit_head','V4__grave_trust'," +
        "'V5__conversation_visibility_trust','V6__routing_stamp','V7__creation','V8__ingest'," +
        "'V9__management')"), 9L)
    assertEquals(countOn(cfg.url,
      "SELECT count(*) FROM information_schema.tables WHERE table_schema = current_schema() " +
        "AND table_name = 'creation_bindings'"), 0L)
    assertEquals(m9.verifiedBindings, true)
    assertEquals(legacy.verifiedBindings, false)
  }

  // ---- binding lifecycle ---------------------------------------------------------------------------

  test("bind before dispatch: Bound + read-back; replay is idempotent; conflict never replaces") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    assertEquals(store.bindVerifiedActor(forest, U1, bind(at = 1000L), 1100L), BindReply.Bound)
    assertEquals(store.verifiedBinding(forest, U1), Some(bind(at = 1000L)))
    // Identical binding, different verifiedAt: idempotent replay — the FIRST binding stands.
    assertEquals(store.bindVerifiedActor(forest, U1, bind(at = 9999L), 1200L), BindReply.Replayed)
    assertEquals(store.verifiedBinding(forest, U1), Some(bind(at = 1000L)))
    assertEquals(count("SELECT count(*) FROM creation_bindings"), 1L)
    // A DIFFERENT binding under the same uuid is a conflict — never replaced.
    assertEquals(store.bindVerifiedActor(forest, U1, bind(ref = REF2), 1300L), BindReply.Conflict)
    assertEquals(store.verifiedBinding(forest, U1).map(_.identityRef), Some(REF1))
    assertEquals(count("SELECT count(*) FROM creation_bindings"), 1L)
  }

  test("bind refuses: unknown uuid, substituted actor, post-dispatch and terminal lifecycles") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    // Unknown: an unreserved uuid is never bound into existence (reconcile by lookup only).
    assertEquals(store.bindVerifiedActor(forest, U3, bind(uuid = U3), 1100L), BindReply.Unknown)
    // ActorMismatch: the verified actor MUST be the persisted original requester.
    assertEquals(store.bindVerifiedActor(forest, U1, bind(actor = ben), 1100L), BindReply.ActorMismatch)
    assertEquals(store.verifiedBinding(forest, U1), None)
    // Happy path, then: once dispatched, binding is refused (strictly before dispatch).
    assertEquals(store.bindVerifiedActor(forest, U1, bind(), 1100L), BindReply.Bound)
    val job = store.takeWork(forest, 8, 1200L).head
    assertEquals(store.bindVerifiedActor(forest, U1, bind(), 1300L), BindReply.NotDispatchable)
    // Terminal lifecycle: a settled creation never re-binds (restart recovery re-binds
    // nothing either).
    store.plant(plant(commandId = "plant-2"), UF, 1000L)
    assertEquals(store.bindVerifiedActor(forest, UF, bind(uuid = UF), 1100L), BindReply.Bound)
    val fJob = store.takeWork(forest, 8, 1200L).find(_.uuid == UF).get
    store.settle(forest, UF, fJob.attempt, SettleOutcome.Failed("nope"), 1300L)
    assertEquals(store.bindVerifiedActor(forest, UF, bind(uuid = UF), 1400L), BindReply.NotDispatchable)
    assertEquals(count("SELECT count(*) FROM creation_bindings"), 2L)
    assert(job.attempt == 1L)
  }

  test("bind rechecks grants at bind time: lost Read+Plant is a retryable refusal") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    revokePlant(ana, oak)
    assertEquals(store.bindVerifiedActor(forest, U1, bind(), 1100L), BindReply.GrantsLost)
    assertEquals(store.verifiedBinding(forest, U1), None)
    // The grant returns: the retry binds (no stale refusal is durable).
    grantPlant(ana, oak)
    assertEquals(store.bindVerifiedActor(forest, U1, bind(), 1200L), BindReply.Bound)
  }

  test("binding input is validated at the boundary: canonical uuid + bounded reference") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    intercept[CreationUuidInvalid](
      store.bindVerifiedActor(forest, "uuid-0001", bind(uuid = "uuid-0001"), 1100L))
    intercept[CreationBindingInvalid](
      store.bindVerifiedActor(forest, U1, bind(ref = ""), 1100L))
    intercept[CreationBindingInvalid](
      store.bindVerifiedActor(forest, U1, bind(ref = "x" * 257), 1100L))
    intercept[CreationBindingInvalid](
      store.bindVerifiedActor(forest, U1, bind(ref = "x\u0000y"), 1100L))
    // Scope mismatch against the call arguments.
    intercept[CreationBindingInvalid](
      store.bindVerifiedActor(forest, U1, bind().copy(forestId = ForestId("other")), 1100L))
    assertEquals(store.verifiedBinding(forest, U1), None)
  }

  // ---- the dequeue gate ----------------------------------------------------------------------------

  test("takeWork HOLDS an unbound queued job: never dispatched, never cancelled, no state change") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    // Unbound: the dequeue holds it (the M9 gate) — the legacy plantAccessOK path would have
    // dispatched it (ana holds Read+Plant in oak).
    assertEquals(store.takeWork(forest, 8, 1100L), Nil)
    // The job is still queued, attempts untouched, no extra audit, no head advance.
    assertEquals(
      count(s"SELECT count(*) FROM creations WHERE uuid = '$U1' AND dispatch_state = 'queued' AND attempts = 0"),
      1L)
    assertEquals(store.audit(forest).map(_.outcomeKind), List(CreationAudit.Planted))
    assertEquals(store.head(forest), 0L)
    // A repeated dequeue holds it again (restart-safe: the hold survives; nothing was claimed).
    assertEquals(store.takeWork(forest, 8, 1200L), Nil)
    // The server binds after verification; the NEXT dequeue hands the job out (attempt 1).
    assertEquals(store.bindVerifiedActor(forest, U1, bind(), 1300L), BindReply.Bound)
    val jobs = store.takeWork(forest, 8, 1400L)
    assertEquals(jobs.map(_.uuid), List(U1))
    assertEquals(jobs.head.attempt, 1L)
    assertEquals(jobs.head.conversationId, Creation.canonicalId(U1))
  }

  test("an unbound oldest job never STARVES the bound queue: limit-1 dequeue skips held jobs") {
    val store = m9Store()
    // UA planted OLDER than UB but left UNBOUND; UB bound. The production worker dequeues
    // with limit 1: fetching-and-holding the oldest (unbound) job would starve everything
    // behind it — the candidate set excludes unbound jobs ENTIRELY (they stay queued).
    store.plant(plant(commandId = "plant-a"), U1, 1000L)
    store.plant(plant(commandId = "plant-b"), U2, 1100L)
    assertEquals(store.bindVerifiedActor(forest, U2, bind(uuid = U2, ref = REF2), 1200L), BindReply.Bound)
    val first = store.takeWork(forest, 1, 1300L)
    assertEquals(first.map(_.uuid), List(U2)) // the bound job, despite the older unbound one
    assertEquals(
      count(s"SELECT count(*) FROM creations WHERE uuid = '$U1' AND dispatch_state = 'queued' AND attempts = 0"),
      1L) // UA still held (queued, untouched)
    // Binding UA releases it to the NEXT dequeue (attempt 1 — never starved, never cancelled).
    assertEquals(store.bindVerifiedActor(forest, U1, bind(), 1400L), BindReply.Bound)
    val second = store.takeWork(forest, 1, 1500L)
    assertEquals(second.map(_.uuid), List(U1))
    assertEquals(second.head.attempt, 1L)
  }

  test("the legacy dequeue is byte-identical: flag-OFF dispatches without a binding") {
    val store = legacyStore()
    store.plant(plant(), U1, 1000L)
    val jobs = store.takeWork(forest, 8, 1100L)
    assertEquals(jobs.map(_.uuid), List(U1))
    assertEquals(jobs.head.attempt, 1L)
    // The binding API refuses on a non-M9 store (fail-closed, explicit).
    intercept[IllegalStateException](store.bindVerifiedActor(forest, U1, bind(), 1200L))
    intercept[IllegalStateException](store.verifiedBinding(forest, U1))
    // Seed's guarded reset keeps working on the V1–V9 schema (the table is simply absent).
    Seed.seed(cfg.url, cfg.user, cfg.password)
    assertEquals(countOn(cfg.url, "SELECT count(*) FROM creations"), 0L)
  }

  // ---- the confirmation gate ------------------------------------------------------------------------

  test("first-visible confirmation with the binding in place: born owned by the creator at rev 1") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    store.bindVerifiedActor(forest, U1, bind(), 1100L)
    val job = store.takeWork(forest, 8, 1200L).head
    val reply = store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1300L)
    assertEquals(reply, SettleReply.Settled(CreationPhase.Confirmed))
    // Decision 2 unchanged: EXCLUSIVELY the persisted original requester at rev 1.
    assertEquals(ownerRev(s"canvas:$U1"), Some((Some(ana.value), 1L)))
    // ONE confirmed audit reflecting 0 -> 1; no synthetic claim submission (no 'claimed' row).
    val audits = store.audit(forest).map(a => (a.outcomeKind, a.revBefore, a.revAfter))
    assertEquals(audits, List((CreationAudit.Planted, 0L, 0L), (CreationAudit.Confirmed, 0L, 1L)))
    // The single create journal row: rev 0 -> 1, owner_after = the creator, head advanced once.
    val journal = store.journal(forest)
    assertEquals(journal.map(j => (j.op, j.revBefore, j.revAfter, j.ownerAfter.map(_.value))),
      List(("create", 0L, 1L, Some(ana.value))))
    assertEquals(store.head(forest), 1L)
    // Duplicate settle: Stale (exactly-once CAS).
    assertEquals(store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1400L), SettleReply.Stale)
  }

  test("confirmation gate: a binding lost between dispatch and settle is terminal Uncertain (bindingMissing)") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    store.bindVerifiedActor(forest, U1, bind(), 1100L)
    val job = store.takeWork(forest, 8, 1200L).head
    // Synthetic negative control: the durable binding record is lost after dispatch. The
    // confirmation gate must FAIL CLOSED — never confirm on an unverified identity.
    exec("DELETE FROM creation_bindings")
    val reply = store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1300L)
    assertEquals(reply, SettleReply.Settled(CreationPhase.Uncertain))
    // Terminal, never claimable, CLOSED reason code; NO conversation row is ever created.
    assertEquals(
      count(s"SELECT count(*) FROM creations WHERE uuid = '$U1' " +
        "AND phase = 'uncertain' AND dispatch_state = 'settled' AND settle_reason = 'bindingMissing'"),
      1L)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$U1'"), 0L)
    assertEquals(store.lookup(ana, Creation.canonicalId(U1)), None)
    // Duplicates are Stale (the attempt CAS admitted exactly one terminal settle).
    assertEquals(store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1400L), SettleReply.Stale)
    // The requester still sees the recorded (private) view.
    assertEquals(store.status(ana, forest, CommandId("plant-1")).map(_.phase),
      Some(CreationPhase.Uncertain))
  }

  test("confirmation gate: a binding that does not identify the requester is terminal Uncertain (bindingMismatch)") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    store.bindVerifiedActor(forest, U1, bind(), 1100L)
    val job = store.takeWork(forest, 8, 1200L).head
    // Synthetic negative control: a forged/mutated binding names a DIFFERENT actor. An
    // identity is never substituted: fail closed, terminal, no conversation row.
    Seed.exec(m9Url, cfg.user, cfg.password,
      "UPDATE creation_bindings SET actor_id = ? WHERE uuid = ?",
      ps => { ps.setString(1, ben.value); ps.setString(2, U1) })
    val reply = store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1300L)
    assertEquals(reply, SettleReply.Settled(CreationPhase.Uncertain))
    assertEquals(
      count(s"SELECT count(*) FROM creations WHERE uuid = '$U1' " +
        "AND phase = 'uncertain' AND settle_reason = 'bindingMismatch'"),
      1L)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$U1'"), 0L)
    assertEquals(store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1400L), SettleReply.Stale)
  }

  test("the confirmed CAS clears a stale settle_reason recorded while the row was still pending") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    store.bindVerifiedActor(forest, U1, bind(), 1100L)
    val job = store.takeWork(forest, 8, 1200L).head
    // The M9 lookup-recovery shape: a non-terminal reason recorded on the STILL-PENDING row
    // (the server lane's raw uncertain write keeps phase pending). Synthetic negative control.
    exec(s"UPDATE creations SET settle_reason = 'lookupUnresolved' WHERE uuid = '$U1'")
    val reply = store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1300L)
    assertEquals(reply, SettleReply.Settled(CreationPhase.Confirmed))
    // The confirmed creation NEVER displays a stale reason.
    assertEquals(
      count(s"SELECT count(*) FROM creations WHERE uuid = '$U1' " +
        "AND phase = 'confirmed' AND settle_reason IS NULL"),
      1L)
  }

  // ---- restart / replay / release --------------------------------------------------------------------

  test("restart recovery: an abandoned dispatch settles Confirmed after a restart; no re-claim") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    store.bindVerifiedActor(forest, U1, bind(), 1100L)
    val job = store.takeWork(forest, 8, 1200L).head // dispatched, never settled (crash)
    // RESTART: a fresh store instance over the same database (the binding is durable).
    val restarted = restartedM9Store()
    assertEquals(restarted.verifiedBinding(forest, U1), Some(bind(at = 1000L)))
    val recovered = restarted.abandoned(forest, 1300L, 32)
    assertEquals(recovered.map(_.uuid), List(U1))
    assertEquals(recovered.head.attempt, job.attempt)
    val reply = restarted.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1400L)
    assertEquals(reply, SettleReply.Settled(CreationPhase.Confirmed))
    // Born owned by the creator at rev 1 — the restart changed nothing about ownership.
    assertEquals(ownerRev(s"canvas:$U1"), Some((Some(ana.value), 1L)))
    // A duplicate recovery settle is Stale (CAS); the binding is never re-bound.
    assertEquals(restarted.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1500L), SettleReply.Stale)
    assertEquals(restarted.bindVerifiedActor(forest, U1, bind(), 1600L), BindReply.NotDispatchable)
  }

  test("no re-claim on replay after an explicit release; a teammate claims at the fresh revision") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    store.bindVerifiedActor(forest, U1, bind(), 1100L)
    val job = store.takeWork(forest, 8, 1200L).head
    store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1300L)
    val cid = Creation.canonicalId(U1)
    // The owner releases EXPLICITLY (rev 1 -> 2). Release is never automatic.
    val released = store.submit(releaseCmd(ana, "rel-1", cid, 1L))
    assertEquals(released.reply, Reply.Released(2L))
    // Every replay path is Stale/the recorded view — NO re-claim for the creator.
    assertEquals(store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1400L), SettleReply.Stale)
    val replay = store.plant(plant(), U1, 1000L)
    assertEquals(replay.replayed, true)
    assertEquals(replay.view.map(v => (v.uuid, v.conversationId.value, v.phase)),
      Some((U1, s"canvas:$U1", CreationPhase.Confirmed)))
    assertEquals(store.reconcile(forest, U1).map(_.phase), Some(CreationPhase.Confirmed))
    assertEquals(ownerRev(s"canvas:$U1"), Some((None, 2L)))
    // A teammate claims at the FRESH revision (ordinary Decision rules; no special privilege).
    val teammate = store.submit(claimCmd(ben, "clm-1", cid, 2L))
    assertEquals(teammate.reply, Reply.Claimed(3L))
    assertEquals(ownerRev(s"canvas:$U1"), Some((Some(ben.value), 3L)))
    // The creator's replay STILL never re-claims (ownership after release is final).
    assertEquals(store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1500L), SettleReply.Stale)
    assertEquals(ownerRev(s"canvas:$U1"), Some((Some(ben.value), 3L)))
  }

  // ---- per-conversation independence --------------------------------------------------------------------

  test("nested/pre-existing conversations are never backfilled and never inherit ownership") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    store.bindVerifiedActor(forest, U1, bind(), 1100L)
    val job = store.takeWork(forest, 8, 1200L).head
    store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1300L)
    // A discovered PRE-EXISTING conversation (the M9 feed's nested row, materialized without
    // ownership — the ingest legacy-materialization shape): owner NULL, rev 0.
    Seed.exec(m9Url, cfg.user, cfg.password,
      """INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden)
        | VALUES (?, ?, ?, 'Failed', FALSE, FALSE)""".stripMargin,
      ps => { ps.setString(1, s"canvas:$U2"); ps.setString(2, forest.value); ps.setString(3, oak.value) })
    // The root's confirmation NEVER backfills the nested row (no retroactive claims).
    assertEquals(ownerRev(s"canvas:$U2"), Some((None, 0L)))
    // The nested row is claimed EXPLICITLY by its own authorized actor at its OWN revision.
    val nested = store.submit(claimCmd(ben, "clm-n1", Creation.canonicalId(U2), 0L))
    assertEquals(nested.reply, Reply.Claimed(1L))
    // Per-conversation independence: the root's owner/revision are untouched (no inheritance).
    assertEquals(ownerRev(s"canvas:$U1"), Some((Some(ana.value), 1L)))
    assertEquals(ownerRev(s"canvas:$U2"), Some((Some(ben.value), 1L)))
    // A stale pin on the nested row is refused (expected-revision recheck at the CURRENT rev).
    val stale = store.submit(claimCmd(ben, "clm-n2", Creation.canonicalId(U2), 0L))
    assertEquals(stale.reply, Reply.Conflict(Ownership.Owned(ben), 1L))
    // rae (Read-only teammate) has NO Claim grant: her claim is refused without a durable effect.
    val raeClaim = store.submit(claimCmd(rae, "clm-n3", Creation.canonicalId(U2), 1L))
    assertEquals(raeClaim.reply, Reply.Unavailable)
    assertEquals(ownerRev(s"canvas:$U2"), Some((Some(ben.value), 1L)))
  }

  // ---- observation before response ------------------------------------------------------------------------

  test("observation arrives BEFORE the response: staged observer data merges at confirmation") {
    val store = m9Store()
    store.plant(plant(), U1, 1000L)
    store.bindVerifiedActor(forest, U1, bind(), 1100L)
    // The observer delivers the creation's root event WHILE the creation is still pending
    // (before the worker's response/settle). It must be STAGED, never materialized early
    // (the V7 pre-reservation trigger is the backstop) and never claimable.
    val accepted = store.accept(forest, List(createEv("e-first", U1, T0 + 10)))
    assert(accepted.isRight)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$U1'"), 0L)
    assertEquals(count(s"SELECT count(*) FROM ingest_nodes WHERE node_id = 'canvas:$U1'"), 1L)
    // The pending creation is still unclaimable by anyone (including the author).
    assertEquals(store.lookup(ana, Creation.canonicalId(U1)), None)
    // Now the response arrives: the confirmation projects the staged observation (status sync)
    // WITHOUT touching owner/claim_rev (decision 2 stands) and WITHOUT a second journal row.
    val job = store.takeWork(forest, 8, 1200L).head
    val reply = store.settle(forest, U1, job.attempt, SettleOutcome.Confirmed, 1300L)
    assertEquals(reply, SettleReply.Settled(CreationPhase.Confirmed))
    assertEquals(ownerRev(s"canvas:$U1"), Some((Some(ana.value), 1L)))
    // The staged root record's status synced (no state clock => Growing); ONE create journal.
    assertEquals(
      count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$U1' " +
        "AND status = 'Growing' AND workspace_id = 'oak'"),
      1L)
    assertEquals(store.journal(forest).count(_.op == "create"), 1)
  }

  // ---- M9 mirror mode: NESTED Canvas conversations (verifiedBindings + mirrorWorkspace) --------------

  test("nested Canvas conversation: OWN identity in window/resolve; claim/release; per-row authorization") {
    val store = m9MirrorStore()
    // 1. The reservation root R (mirror workspace), confirmed with the binding in place.
    store.plant(mirrorPlant(commandId = "plant-r"), UR, 1000L)
    assertEquals(store.bindVerifiedActor(forest, UR, bind(uuid = UR), 1100L), BindReply.Bound)
    val rJob = store.takeWork(forest, 8, 1200L).head
    assertEquals(store.settle(forest, UR, rJob.attempt, SettleOutcome.Confirmed, 1300L),
      SettleReply.Settled(CreationPhase.Confirmed))
    assertEquals(ownerRev(s"canvas:$UR"), Some((Some(ana.value), 1L)))
    // 2. A NESTED Canvas conversation C discovered by the feed: parent edge R, own canvas id,
    //    mirror workspace text. The reconcile nests it (kind='Run', parent R) WITHOUT changing
    //    its conversation identity (conversation_id stays its OWN canvas:<uuid>).
    assert(store.accept(forest, List(mirrorRootEv("e-c", UC, Some(canvasNode(UR)), T0 + 10))).isRight)
    assertEquals(
      count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:$UC' " +
        "AND kind = 'Run' AND parent_id = 'canvas:" + UR + "' AND conversation_id = 'canvas:" + UC + "'"),
      1L)
    // The nested conversation materialized WITHOUT ownership (discovered rows are never backfilled).
    assertEquals(ownerRev(s"canvas:$UC"), Some((None, 0L)))
    // 3. WINDOW: the nested row keeps its OWN conversation id; owner/claim reflect its OWN
    //    conversation (unclaimed now; the root's badge never leaks down — no inheritance).
    val page = store.window(ana, forest, WindowRequest(anchor = None, after = 100))
    val byId = page.nodes.map(n => n.id.value -> n).toMap
    assert(byId.contains(s"canvas:$UR") && byId.contains(s"canvas:$UC"))
    val rNode = byId(s"canvas:$UR")
    val cNode = byId(s"canvas:$UC")
    assertEquals(rNode.kind, NodeKind.Root)
    assertEquals(rNode.owner, Ownership.Owned(ana))
    assertEquals(rNode.claimRev, 1L)
    assertEquals(cNode.kind, NodeKind.Run)
    assertEquals(cNode.conversationId, Creation.canonicalId(UC)) // OWN id — preserved
    assertEquals(cNode.owner, Ownership.Unowned)                 // its OWN (empty) claim
    assertEquals(cNode.claimRev, 0L)
    // 4. RESOLVE: the nested node resolves to its OWN conversation (own id/owner/rev/status) —
    //    never the root ancestor's (no parent inheritance).
    assertEquals(store.resolve(ana, forest, canvasNode(UC)),
      ResolveResult.Resolved(Creation.canonicalId(UC), 0L, Ownership.Unowned, ConversationStatus.Growing))
    assertEquals(store.resolve(ana, forest, canvasNode(UR)),
      ResolveResult.Resolved(Creation.canonicalId(UR), 1L, Ownership.Owned(ana), ConversationStatus.Growing))
    // 5. CLAIM/RELEASE on the nested row at its OWN revision (ordinary Decision rules).
    val claimed = store.submit(claimCmd(ben, "clm-c1", Creation.canonicalId(UC), 0L))
    assertEquals(claimed.reply, Reply.Claimed(1L))
    assertEquals(ownerRev(s"canvas:$UC"), Some((Some(ben.value), 1L)))
    // OWN badge in the window after the claim.
    val page2 = store.window(ana, forest, WindowRequest(anchor = None, after = 100))
    val c2 = page2.nodes.find(_.id.value == s"canvas:$UC").get
    assertEquals(c2.owner, Ownership.Owned(ben))
    assertEquals(c2.claimRev, 1L)
    assertEquals(store.resolve(ana, forest, canvasNode(UC)),
      ResolveResult.Resolved(Creation.canonicalId(UC), 1L, Ownership.Owned(ben), ConversationStatus.Growing))
    // The owner releases; the nested row returns to unclaimed at the FRESH revision.
    val released = store.submit(releaseCmd(ben, "rel-c1", Creation.canonicalId(UC), 1L))
    assertEquals(released.reply, Reply.Released(2L))
    assertEquals(store.resolve(ana, forest, canvasNode(UC)),
      ResolveResult.Resolved(Creation.canonicalId(UC), 2L, Ownership.Unowned, ConversationStatus.Growing))
    // 6. INDEPENDENCE: the root's owner/revision were NEVER touched by the nested lifecycle.
    assertEquals(ownerRev(s"canvas:$UR"), Some((Some(ana.value), 1L)))
    // 7. READ authorization: rae (Read in the mirror workspace) SEES both rows but has NO
    //    Claim grant — her claim on the nested row is refused without a durable effect.
    val raePage = store.window(rae, forest, WindowRequest(anchor = None, after = 100))
    assert(raePage.nodes.exists(_.id.value == s"canvas:$UC"))
    val raeClaim = store.submit(claimCmd(rae, "clm-c2", Creation.canonicalId(UC), 2L))
    assertEquals(raeClaim.reply, Reply.Unavailable)
    assertEquals(ownerRev(s"canvas:$UC"), Some((None, 2L)))
  }

  test("nested Unclaimed filter: the nested row's OWN claim decides; plain runs stay trivially unclaimed") {
    val store = m9MirrorStore()
    store.plant(mirrorPlant(commandId = "plant-r"), UR, 1000L)
    store.bindVerifiedActor(forest, UR, bind(uuid = UR), 1100L)
    val rJob = store.takeWork(forest, 8, 1200L).head
    store.settle(forest, UR, rJob.attempt, SettleOutcome.Confirmed, 1300L)
    // C: unclaimed nested conversation; D: a SECOND unclaimed nested conversation (a chain).
    assert(store.accept(forest,
      List(mirrorRootEv("e-c", UC, Some(canvasNode(UR)), T0 + 10),
           mirrorRootEv("e-d", UE, Some(canvasNode(UC)), T0 + 11))).isRight)
    val unclaimed = store.window(ana, forest,
      WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Unclaimed)))
    val ids = unclaimed.nodes.map(_.id.value).toSet
    // The claimed root is EXCLUDED; both unclaimed nested conversations are INCLUDED.
    assert(!ids.contains(s"canvas:$UR"))
    assert(ids.contains(s"canvas:$UC") && ids.contains(s"canvas:$UE"))
    // Claiming C excludes IT (its OWN conversation decides) — D and the root stay excluded/included.
    assertEquals(store.submit(claimCmd(ben, "clm-c1", Creation.canonicalId(UC), 0L)).reply,
      Reply.Claimed(1L))
    val unclaimed2 = store.window(ana, forest,
      WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Unclaimed)))
    val ids2 = unclaimed2.nodes.map(_.id.value).toSet
    assert(!ids2.contains(s"canvas:$UC"))  // now claimed (own conversation)
    assert(ids2.contains(s"canvas:$UE"))   // still unclaimed
    assert(!ids2.contains(s"canvas:$UR"))  // root still claimed
  }

  test("a just-confirmed creation WITHOUT staged observation is a valid top (no quarantine)") {
    val store = m9MirrorStore()
    // R confirmed with NO staged observation of its own (settle via the native lookup/receipt).
    store.plant(mirrorPlant(commandId = "plant-r"), UR, 1000L)
    store.bindVerifiedActor(forest, UR, bind(uuid = UR), 1100L)
    val rJob = store.takeWork(forest, 8, 1200L).head
    store.settle(forest, UR, rJob.attempt, SettleOutcome.Confirmed, 1300L)
    // ANOTHER batch arrives first (an unrelated child discovery under R). The mirror reconcile
    // MUST NOT quarantine the just-confirmed creation: the reservation+confirmation are
    // authoritative (the legacy fail-closed verdict would hide R).
    assert(store.accept(forest,
      List(mirrorRootEv("e-e", UE, Some(canvasNode(UR)), T0 + 10))).isRight)
    assertEquals(
      count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:$UR' AND hidden = FALSE"), 1L)
    assertEquals(
      count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$UR' AND hidden = FALSE"),
      1L)
    val page = store.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assert(page.nodes.exists(_.id.value == s"canvas:$UR"))
    assert(page.nodes.exists(_.id.value == s"canvas:$UE")) // the unrelated child nested fine
    // R's OWN observation arrives later (parentless, matching workspace): still a valid top,
    // no state change, still visible.
    assert(store.accept(forest, List(mirrorRootEv("e-r", UR, None, T0 + 11))).isRight)
    assertEquals(
      count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:$UR' AND hidden = FALSE " +
        "AND kind = 'Root' AND parent_id IS NULL"), 1L)
    val page2 = store.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assert(page2.nodes.exists(_.id.value == s"canvas:$UR"))
  }

  test("a reserved root with a staged PARENT edge is rejected (quarantined) before AND after dispatch") {
    val store = m9MirrorStore()
    // BEFORE dispatch: a pending reservation's observation carrying a parent edge is staged
    // but NEVER materialized (no visibility while unconfirmed) — the phase gate fails closed.
    store.plant(mirrorPlant(commandId = "plant-p"), UP, 1000L)
    assert(store.accept(forest,
      List(mirrorRootEv("e-p", UP, Some(canvasNode(UR)), T0 + 10))).isRight)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$UP'"), 0L)
    assertEquals(count(s"SELECT count(*) FROM ingest_nodes WHERE node_id = 'canvas:$UP'"), 1L)
    // AFTER dispatch: a CONFIRMED reservation R is parentless by reservation — a staged
    // parent edge is a parent mismatch: the reconcile quarantines it (fail closed, hidden).
    store.plant(mirrorPlant(commandId = "plant-r"), UR, 1100L)
    store.bindVerifiedActor(forest, UR, bind(uuid = UR), 1200L)
    val rJob = store.takeWork(forest, 8, 1300L).head
    store.settle(forest, UR, rJob.attempt, SettleOutcome.Confirmed, 1400L)
    // A valid parent canvas F (parentless, projected) so the mismatch is unambiguous.
    assert(store.accept(forest, List(mirrorRootEv("e-f", UF, None, T0 + 11))).isRight)
    // R's own observation NOW arrives WITH a parent edge (F): reserved root + parent = reject.
    assert(store.accept(forest,
      List(mirrorRootEv("e-r-bad", UR, Some(canvasNode(UF)), T0 + 12))).isRight)
    assertEquals(
      count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:$UR' AND hidden = TRUE"), 1L)
    assertEquals(
      count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$UR' AND hidden = TRUE"),
      1L)
    val page = store.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assert(!page.nodes.exists(_.id.value == s"canvas:$UR"))
    // The unrelated F stays visible (the rejection is scoped to the mismatched reservation).
    assert(page.nodes.exists(_.id.value == s"canvas:$UF"))
  }

  test("a staged observation DISAGREEING with the reservation's workspace is rejected at every phase") {
    val store = m9MirrorStore()
    val wrongWs = "/synthetic/other/workspace"
    // PENDING: a disagreeing observation is staged but NEVER materialized (no visibility).
    store.plant(mirrorPlant(commandId = "plant-q"), UQ, 1000L)
    assert(store.accept(forest,
      List(mirrorRootEv("e-q", UQ, None, T0 + 10, workspace = wrongWs))).isRight)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$UQ'"), 0L)
    assertEquals(count(s"SELECT count(*) FROM ingest_nodes WHERE node_id = 'canvas:$UQ'"), 1L)
    // CONFIRMED: the same disagreement on a materialized root keeps it HIDDEN (fail closed) —
    // the mirror reconcile's hidden facts replicate the reservation agreement, so the valid
    // write can never un-hide it.
    store.plant(mirrorPlant(commandId = "plant-w"), UW, 1100L)
    store.bindVerifiedActor(forest, UW, bind(uuid = UW), 1200L)
    val wJob = store.takeWork(forest, 8, 1300L).head
    store.settle(forest, UW, wJob.attempt, SettleOutcome.Confirmed, 1400L)
    assertEquals(
      count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:$UW' AND hidden = FALSE"), 1L)
    assert(store.accept(forest,
      List(mirrorRootEv("e-w-bad", UW, None, T0 + 11, workspace = wrongWs))).isRight)
    assertEquals(
      count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:$UW' AND hidden = TRUE"), 1L)
    assertEquals(
      count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$UW' AND hidden = TRUE"),
      1L)
    val page = store.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assert(!page.nodes.exists(_.id.value == s"canvas:$UW"))
    // A MATCHING observation (the configured mirror path) keeps a confirmed root visible.
    assert(store.accept(forest, List(mirrorRootEv("e-w-ok", UR, None, T0 + 12))).isRight)
    assertEquals(
      count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:$UR' AND hidden = FALSE"), 1L)
  }

  test("the M9 live-create factory REQUIRES the explicit plant config (no synthetic default)") {
    // The factory signature makes plantConfig a REQUIRED parameter (compile-time enforcement);
    // smoke-check the wiring on the disposable database: explicit config + verifiedBindings.
    m9MirrorStore().close() // provision the scoped workspace and individual grants
    val store = PgStore.createForLiveCreate(m9Url, cfg.user, cfg.password,
      plantConfig = mirrorPlantConfig)
    assertEquals(store.verifiedBindings, true)
    store.plant(mirrorPlant(commandId = "plant-f"), UF, 1000L)
    assertEquals(store.bindVerifiedActor(forest, UF, bind(uuid = UF), 1100L), BindReply.Bound)
    val job = store.takeWork(forest, 1, 1200L)
    assertEquals(job.map(_.uuid), List(UF))
    store.close()
  }