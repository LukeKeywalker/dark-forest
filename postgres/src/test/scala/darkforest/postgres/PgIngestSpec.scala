package darkforest.postgres

import darkforest.core.*
import darkforest.core.ingest.*
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference

/**
 * M3 ingest store integration tests for the production PostgreSQL interpreter
 * (spec `tools/engine/m3-store.md`). Mirrors the memory matrix in `MemoryIngestSpec` and adds
 * the guarantees the real database must carry: topology-lock serialization across concurrent
 * ingest writers (the concurrent cycle case), V8 table registration + Seed reset coverage,
 * `node_flat` affected-tree maintenance, and the V7 confirm hook over real SQL.
 *
 * Requires the isolated lifecycle to be running (PgTestEnv); synthetic only.
 * Static-only slot: authored, NOT yet executed.
 */
class PgIngestSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae
  private val T0 = 1700000000.0

  private def cid(n: Int): String = f"00000000-0000-0000-0000-${n}%012d"
  private def canvas(n: Int): NodeId = NodeId("canvas:" + cid(n))
  private def session(name: String): NodeId = NodeId(s"session:$name")

  private def ev(
      id: String,
      node: NodeId,
      t: Double,
      kind: EventKind,
      data: EventData,
      source: Option[SourceRef] = None,
      transcript: Option[Transcript] = None): IngestEvent =
    IngestEvent(EventId(id), node, t, kind, data, source, transcript)

  private def createEv(id: String, node: NodeId, t: Double, uuid: String, ws: String): IngestEvent =
    ev(id, node, t, EventKind.Create, EventData.fields(FieldsData(
      conversation = Some(uuid),
      metadata = Map(MetadataField.Workspace -> ws))))

  private def freshStore(): PgStore =
    val store = new PgStore(cfg.url, cfg.user, cfg.password)
    store.ensureSchema()
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  private def count(sql: String): Long =
    val conn = java.sql.DriverManager.getConnection(cfg.url, props)
    try
      val st = conn.createStatement()
      val rs = st.executeQuery(sql)
      val n = if rs.next() then rs.getLong(1) else -1L
      rs.close(); st.close()
      n
    finally conn.close()

  private def props: java.util.Properties =
    val p = new java.util.Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    p

  /** Direct test-only SQL write (foreign-forest fixtures, corruption injection). */
  private def exec(sql: String): Unit =
    val conn = java.sql.DriverManager.getConnection(cfg.url, props)
    try
      val st = conn.createStatement()
      try st.executeUpdate(sql)
      finally st.close()
    finally conn.close()

  test("V8 is registered; Seed resets the ingest tables (test baseline)") {
    freshStore()
    assertEquals(count("SELECT count(*) FROM ingest_events"), 0L)
    assertEquals(count("SELECT count(*) FROM ingest_nodes"), 0L)
    assertEquals(count("SELECT count(*) FROM ingest_managed"), 0L)
    assertEquals(count("SELECT count(*) FROM ingest_meta"), 0L)
    val versions = count(
      "SELECT count(*) FROM schema_migrations WHERE version = 'V8__ingest'")
    assertEquals(versions, 1L)
  }

  test("accept stores canonical payloads; scoped reads round-trip; unknown scope fails closed") {
    val s = freshStore()
    val batch = List(
      createEv("e-create", canvas(21), T0 + 1000, cid(21), "oak"),
      ev("e-act", session("pa"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(21)), activity = Some(RunActivity.Thinking)))),
    )
    assertEquals(s.accept(forest, batch).isRight, true)
    // full-fidelity round-trip through the canonical ProducerJson TEXT columns
    assertEquals(s.ingestEvent(forest, EventId("e-create")).map(_.id.value), Some("e-create"))
    assertEquals(s.ingestNode(forest, canvas(21)).map(_.born), Some(T0 + 1000))
    assertEquals(s.ingestNode(forest, session("pa")).flatMap(IngestProjection.parentOf),
      Some(canvas(21)))
    assertEquals(s.ingestEvent(ForestId("other"), EventId("e-create")), None)
    assertEquals(s.ingestEvent(forest, EventId("nope")), None)
    assertEquals(s.accept(ForestId("nowhere"), batch), Left(IngestError.UnavailableScope))
    // canonical payload text: sorted keys, integral doubles in integer form (e2e §6 predicates)
    val payload = count(
      s"SELECT count(*) FROM ingest_events WHERE payload LIKE '%\"node\":\"canvas:${cid(21)}\"%'")
    assertEquals(payload, 1L)
    // derived parent index column
    assertEquals(count(
      s"SELECT count(*) FROM ingest_nodes WHERE node_id = 'session:pa' AND parent_id = 'canvas:${cid(21)}'"), 1L)
  }

  test("invalid batch is atomic: nothing persisted, no head move") {
    val s = freshStore()
    val headBefore = s.head(forest)
    val badLabel = ev("e-bad", session("pb"), T0, EventKind.Create,
      EventData.fields(FieldsData(), HistoryLabels(activitySummary = Some("x"))))
    assert(s.accept(forest, List(createEv("e-ok2", canvas(22), T0 + 1, cid(22), "oak"), badLabel)).isLeft)
    assertEquals(count("SELECT count(*) FROM ingest_events WHERE event_id = 'e-ok2'"), 0L)
    assertEquals(count("SELECT count(*) FROM ingest_nodes"), 0L)
    assertEquals(s.head(forest), headBefore)
  }

  test("exact duplicate is inert; replay enrichment updates ONE row and bumps source_revision") {
    val s = freshStore()
    val batch = List(createEv("e-dup", canvas(23), T0 + 10, cid(23), "oak"))
    assertEquals(s.accept(forest, batch).isRight, true)
    val headAfterFirst = s.head(forest)
    assertEquals(s.accept(forest, batch).isRight, true)
    assertEquals(s.head(forest), headAfterFirst)
    assertEquals(count("SELECT count(*) FROM ingest_events"), 1L)

    val first = ev("e-enr", session("pe"), T0 + 5, EventKind.ToolError,
      EventData.fields(FieldsData(), HistoryLabels(activitySummary = Some("first"))),
      transcript = Some(Transcript("a" * 64, "Bash", "", "out", Nil, isCommand = false)))
    assertEquals(s.accept(forest, List(first)).isRight, true)
    assertEquals(s.ingestSourceRevision(forest), 0L)
    val again = ev("e-enr", session("pe"), T0 + 5, EventKind.ToolError,
      EventData.fields(FieldsData(), HistoryLabels(activitySummary = Some("second"),
        toolLabel = Some("Read"))),
      source = Some(SourceRef.Call(CallScope.Tool, "b" * 64, None)),
      transcript = Some(Transcript("a" * 64, "Bash", "in", "out", Nil, isCommand = false)))
    assertEquals(s.accept(forest, List(again)).isRight, true)
    assertEquals(s.ingestSourceRevision(forest), 1L)
    assertEquals(count("SELECT count(*) FROM ingest_events WHERE event_id = 'e-enr'"), 1L)
    assertEquals(s.ingestEvent(forest, EventId("e-enr")).flatMap(_.source).isDefined, true)
    assertEquals(s.ingestEvent(forest, EventId("e-enr")).flatMap(_.transcript).map(_.input),
      Some("in"))
  }

  test("legacy root: conversations/nodes/node_flat share the canonical id; rev 0, unowned, visible") {
    val s = freshStore()
    assertEquals(s.accept(forest, List(createEv("e-m2", canvas(24), T0 + 1000, cid(24), "oak")))
      .isRight, true)
    val rootId = "canvas:" + cid(24)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = '$rootId' " +
      "AND owner_id IS NULL AND claim_rev = 0"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = '$rootId' AND kind = 'Root'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM node_flat WHERE forest_id = 'main' AND node_id = '$rootId'"), 1L)
    assertEquals(s.lookup(ana, ConversationId(rootId)).map(_.claimRev), Some(0L))
    assertEquals(s.journal(forest).map(_.op), List("ingest"))
    assertEquals(s.head(forest), 1L)
    val page = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assert(page.nodes.exists(_.id == NodeId(rootId)))
    // history bridge: the create event is one bounded-safe row (lowercase kind, no transcript)
    assertEquals(count(
      s"SELECT count(*) FROM node_events WHERE node_id = '$rootId' AND kind = 'create' " +
        "AND ingest_event_id = 'e-m2'"), 1L)
  }

  test("archive hides window/history/resolve; reactivate preserves owner and revision") {
    val s = freshStore()
    val root = canvas(25)
    val rootId = "canvas:" + cid(25)
    assertEquals(s.accept(forest, List(
      ev("e-a25", root, T0 + 1000, EventKind.Create, EventData.fields(FieldsData(
        conversation = Some(cid(25)),
        metadata = Map(MetadataField.Workspace -> "oak"),
        state = Some(RunState.Failed)))),
      ev("e-att25", session("ph"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(root)))))).isRight, true)
    assertEquals(s.submit(Command(forest, ana, CommandId("pc-25"), ConversationId(rootId),
      Intent.Claim(0))).reply, Reply.Claimed(1))
    assertEquals(s.accept(forest, List(ev("e-arch25", root, T0 + 1100, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(true)))))).isRight, true)
    assertEquals(s.ingestManaged(forest, ConversationId(cid(25))).map(_.action),
      Some(ManagedAction.Archive))
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == root))
    assertEquals(s.resolve(ana, forest, session("ph")), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, root, None, 10).events, Nil)
    assertEquals(s.accept(forest, List(ev("e-react25", root, T0 + 1110, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(false)))))).isRight, true)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == root))
    // owner + revision survived the archive cycle untouched by telemetry
    assertEquals(s.lookup(ana, ConversationId(rootId)).map(_.claimRev), Some(1L))
    assertEquals(s.lookup(ana, ConversationId(rootId)).map(_.ownership),
      Some(Ownership.Owned(ana): Ownership))
  }

  test("out-of-order child/parent: late parent link projects the stored child; orphan stays stored") {
    val s = freshStore()
    assertEquals(s.accept(forest, List(
      createEv("e-root26", canvas(26), T0 + 1000, cid(26), "oak"),
      ev("e-child26", session("late26"), T0 + 500, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(26)), state = Some(RunState.Running))))),
      ).isRight, true)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == session("late26")))
    assertEquals(s.accept(forest, List(ev("e-orphan26", session("orphan26"), T0 + 600,
      EventKind.Activity, EventData.fields(FieldsData(state = Some(RunState.Running))))))
      .isRight, true)
    assertEquals(count("SELECT count(*) FROM ingest_nodes WHERE node_id = 'session:orphan26'"), 1L)
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == session("orphan26")))
    assertEquals(s.accept(forest, List(ev("e-link26", session("orphan26"), T0 + 700,
      EventKind.Activity, EventData.fields(FieldsData(parent = Some(canvas(26)))))))
      .isRight, true)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == session("orphan26")))
    // backfilled history exists exactly once per event
    assertEquals(count(
      "SELECT count(*) FROM node_events WHERE node_id = 'session:orphan26' " +
        "AND ingest_event_id IN ('e-orphan26', 'e-link26')"), 2L)
  }

  test("concurrent cycle across two sessions: topology lock serializes; exactly one direction wins") {
    val s = freshStore()
    val results = new AtomicReference[List[Either[IngestError, IngestResult]]](Nil)
    val started = new CountDownLatch(1)
    val done = new CountDownLatch(2)
    def runner(batch: List[IngestEvent]): Thread =
      val t = new Thread(() =>
        try
          started.await()
          val r = s.accept(forest, batch)
          results.updateAndGet(existing => r :: existing)
          ()
        catch case _: InterruptedException => ()
        finally done.countDown())
      t.start()
      t
    // direction 1: X -> Y ; direction 2: Y -> X — ONE direction per batch: the topology lock
    // serializes, so the first batch COMMITS and the second's parent claim closes a cycle
    // against the COMMITTED chain -> total rollback of the second batch only.
    val b1 = List(
      ev("e-cx", session("cx"), T0 + 1, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(session("cy"))))))
    val b2 = List(
      ev("e-cy", session("cy"), T0 + 2, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(session("cx"))))))
    val t1 = runner(b1)
    val t2 = runner(b2)
    started.countDown()
    assert(done.await(30, TimeUnit.SECONDS), "concurrent ingest did not finish")
    val rs = results.get()
    assertEquals(rs.length, 2)
    // serialized by the topology lock: one batch commits, the other sees the committed chain
    // and its winning parent claim closes the cycle -> total rollback of THAT batch only.
    assertEquals(rs.count(_.isRight), 1)
    assertEquals(rs.count(_.isLeft), 1)
    // the committed state is consistent: exactly one direction survived
    val cxParent = count(
      "SELECT count(*) FROM ingest_nodes WHERE node_id = 'session:cx' AND parent_id = 'session:cy'")
    val cyParent = count(
      "SELECT count(*) FROM ingest_nodes WHERE node_id = 'session:cy' AND parent_id = 'session:cx'")
    assert(cxParent + cyParent == 1L, s"expected exactly one surviving direction: $cxParent/$cyParent")
    t1.interrupt(); t2.interrupt()
  }

  test("telemetry never touches claim state, receipts or command audit") {
    val s = freshStore()
    val target = SyntheticSeed.targetConv
    val auditBefore = s.audit(forest).length
    val receiptsBefore = count("SELECT count(*) FROM receipts")
    assertEquals(s.submit(Command(forest, ana, CommandId("pc-tel"), target, Intent.Claim(7))).reply,
      Reply.Claimed(8))
    val revBefore = s.lookup(ana, target).map(_.claimRev)
    assertEquals(s.accept(forest, List(
      createEv("e-tel", canvas(27), T0 + 1000, cid(27), "oak"),
      ev("e-tel2", session("pt"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(27))))))).isRight, true)
    assertEquals(s.lookup(ana, target).map(_.claimRev), revBefore)
    assertEquals(s.audit(forest).length, auditBefore + 1)
    // the ingest batch added exactly the ONE claim receipt — nothing else
    assertEquals(count("SELECT count(*) FROM receipts"), receiptsBefore + 1)
  }

  test("V7 reservation: staged events never materialize; confirm projects them without a second head") {
    val s = freshStore()
    val uuid = cid(28)
    assertEquals(s.plant(
      Plant(forest, ana, CommandId("plant-28"), SyntheticSeed.oak, "scout"),
      uuid, (T0.toLong * 1000L) + 1000L).view.map(_.phase), Some(CreationPhase.Pending))
    assertEquals(s.accept(forest, List(
      createEv("e-p28", canvas(28), T0 + 1000, uuid, "oak"),
      ev("e-p28c", session("pc28"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(28))))))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:$uuid'"), 0L)
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == canvas(28)))
    // the journal hint NEVER discloses a pending reservation's canvas conversation
    assertEquals(s.journal(forest).map(_.conversationId), List(ConversationId("")))
    assertEquals(s.takeWork(forest, 10, (T0.toLong * 1000L) + 2000L).map(_.uuid), List(uuid))
    val headBeforeSettle = s.head(forest)
    assertEquals(s.settle(forest, uuid, 1L, SettleOutcome.Confirmed,
      (T0.toLong * 1000L) + 5000L), SettleReply.Settled(CreationPhase.Confirmed))
    val rootId = s"canvas:$uuid"
    // decision-2 auto-claim birth: the confirmed row is born OWNED by the ORIGINAL requester
    // at rev 1 — atomically with creation+Root+node_flat+projection (no intermediate row).
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = '$rootId' " +
      s"AND owner_id = 'ana' AND claim_rev = ${CreationAutoClaim.ClaimedRev}"), 1L)
    // the single create journal row carries rev 0 -> 1 and owner_after the creator
    assertEquals(count(s"SELECT count(*) FROM journal WHERE conversation_id = '$rootId' " +
      s"AND op = 'create' AND rev_before = ${CreationAutoClaim.BaselineRev} " +
      s"AND rev_after = ${CreationAutoClaim.ClaimedRev} AND owner_after = 'ana'"), 1L)
    // staged child projected; history backfilled for root + child
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:pc28' " +
      s"AND conversation_id = '$rootId'"), 1L)
    assert(count(s"SELECT count(*) FROM node_events WHERE node_id = '$rootId' " +
      s"AND ingest_event_id = 'e-p28'") == 1L)
    // journal: the ingest batch marker + the single 'create' — no second head for staging
    assertEquals(s.journal(forest).map(_.op), List("ingest", "create"))
    assertEquals(s.head(forest), headBeforeSettle + 1L)
    // late observer after confirmation merges normally; telemetry still never claims: the
    // decision-2 auto-claim (owner ana, rev 1) is preserved untouched
    assertEquals(s.accept(forest, List(ev("e-late28", session("pc28"), T0 + 1002,
      EventKind.Activity, EventData.fields(FieldsData(state = Some(RunState.Waiting))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = '$rootId' " +
      s"AND owner_id = 'ana' AND claim_rev = ${CreationAutoClaim.ClaimedRev}"), 1L)
  }

  test("unrelated rows and projection are untouched by an ingest batch") {
    val s = freshStore()
    val flatBefore = count("SELECT count(*) FROM node_flat WHERE forest_id = 'main'")
    val targetRevBefore = s.lookup(ana, SyntheticSeed.targetConv).map(_.claimRev)
    assertEquals(s.accept(forest, List(createEv("e-un29", canvas(29), T0 + 1000, cid(29), "oak")))
      .isRight, true)
    assertEquals(s.lookup(ana, SyntheticSeed.targetConv).map(_.claimRev), targetRevBefore)
    // exactly ONE new projection row (the new root) — no whole-forest rewrite side effects
    assertEquals(count("SELECT count(*) FROM node_flat WHERE forest_id = 'main'"), flatBefore + 1)
  }

  test("trusted materialized legacy eligibility: Growing legacy root claimable; broken source fails closed") {
    val s = freshStore()
    val root = canvas(40)
    val conv = ConversationId("canvas:" + cid(40))
    assertEquals(s.accept(forest, List(createEv("e-leg40", root, T0 + 1000, cid(40), "oak")))
      .isRight, true)
    // NO state clock: M1 eligibility is Failed-only, yet the VALIDATED legacy source (canonical
    // uuid + matching conversation clock + registered workspace equal to the row's) makes the
    // canvas eligible INDEPENDENT of telemetry status
    assertEquals(s.submit(Command(forest, ana, CommandId("c-leg40"), conv, Intent.Claim(0))).reply,
      Reply.Claimed(1))
    // broken winning facts (workspace changed away to an UNMAPPED value): fail closed — hidden,
    // OLD workspace preserved, owner/rev survive, the claim path refuses
    assertEquals(s.accept(forest, List(ev("e-away40", root, T0 + 1100, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "pine"))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations " +
      s"WHERE conversation_id = 'canvas:${cid(40)}' AND hidden = TRUE AND workspace_id = 'oak'"), 1L)
    assertEquals(s.submit(Command(forest, ana, CommandId("c-leg40b"), conv, Intent.Claim(0))).reply,
      Reply.Unavailable: Reply)
    assertEquals(s.lookup(ana, conv), None) // hidden => invisible (fail closed)
    assertEquals(count(s"SELECT claim_rev FROM conversations " +
      s"WHERE conversation_id = 'canvas:${cid(40)}' AND owner_id = 'ana' AND claim_rev = 1"),
      1L) // owner/rev preserved underneath (lookup filters hidden by design)
    // matching registered facts restored: visible again, owner/rev still preserved
    assertEquals(s.accept(forest, List(ev("e-back40", root, T0 + 1200, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "oak"))))))
      .isRight, true)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == root))
    assertEquals(s.lookup(ana, conv).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    // prefix-only canvas ids are NEVER materialized/eligible (no prefix-only trust)
    assertEquals(s.accept(forest, List(ev("e-prefix40", NodeId("canvas:not-a-uuid"), T0 + 1300,
      EventKind.Metadata, EventData.fields(FieldsData(
        metadata = Map(MetadataField.Workspace -> "oak")))))).isRight, true)
    assertEquals(count("SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:not-a-uuid'"), 0L)
    assertEquals(count("SELECT count(*) FROM nodes WHERE node_id = 'canvas:not-a-uuid'"), 0L)
    assertEquals(s.submit(Command(forest, ana, CommandId("c-prefix40"),
      ConversationId("canvas:not-a-uuid"), Intent.Claim(0))).reply, Reply.Unavailable: Reply)
  }

  test("plant collision covers staged ingest state (history-only included): rejected pre-reservation") {
    val s = freshStore()
    // uuid A: HISTORY-ONLY diagnostic event on canvas:<uuid> — no record, no conversation
    assertEquals(s.accept(forest, List(ev("e-hist41", canvas(41), T0,
      EventKind.Diagnostic, EventData.DiagnosticFailureOnly(FailureCode.Connection.text))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE conversation_id = 'canvas:${cid(41)}'"), 0L)
    intercept[CreationUuidConflict](s.plant(
      Plant(forest, ana, CommandId("plant-41"), SyntheticSeed.oak, "scout"), cid(41), 0L))
    // uuid B: staged node record only (an unmapped ws keeps it stored-only)
    assertEquals(s.accept(forest, List(
      createEv("e-b41", canvas(42), T0 + 1, cid(42), "/synthetic/pine"))).isRight, true)
    intercept[CreationUuidConflict](s.plant(
      Plant(forest, ana, CommandId("plant-42"), SyntheticSeed.oak, "scout"), cid(42), 0L))
    // uuid C: managed record (archive) on a canvas — also taken
    assertEquals(s.accept(forest, List(
      createEv("e-c41", canvas(43), T0 + 2, cid(43), "/synthetic/pine"),
      ev("e-c41-arch", canvas(43), T0 + 3, EventKind.Metadata,
        EventData.fields(FieldsData(archived = Some(true)))))).isRight, true)
    intercept[CreationUuidConflict](s.plant(
      Plant(forest, ana, CommandId("plant-43"), SyntheticSeed.oak, "scout"), cid(43), 0L))
    // grants preserved: no refusal rows leaked from the rejected attempts, and the SAME actor
    // can still plant an untouched uuid
    assertEquals(count("SELECT count(*) FROM creation_refusals"), 0L)
    assertEquals(s.plant(Plant(forest, ana, CommandId("plant-44"), SyntheticSeed.oak, "scout"),
      cid(44), 0L).view.map(_.phase), Some(CreationPhase.Pending))
  }

  test("descendant closure: children staged BEFORE parent/root project when the root arrives late") {
    val s = freshStore()
    assertEquals(s.accept(forest, List(ev("e-c45", session("c45"), T0 + 100, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(session("p45"))))))).isRight, true)
    assertEquals(s.accept(forest, List(ev("e-c45b", session("c45b"), T0 + 110, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(session("c45"))))))).isRight, true)
    assertEquals(count("SELECT count(*) FROM nodes WHERE node_id IN ('session:c45','session:c45b')"), 0L)
    // the INTERMEDIATE parent + the ROOT arrive (root touched ONLY here; c45/c45b are NOT
    // touched — the affected-descendant closure must re-evaluate them)
    assertEquals(s.accept(forest, List(
      ev("e-p45", session("p45"), T0 + 150, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(45))))),
      createEv("e-r45", canvas(45), T0 + 200, cid(45), "oak"))).isRight, true)
    // untouched staged children + descendant project via the closure, ROOT DOWN with correct
    // parents (the chain order: root last, no parent; each member under the closer-to-root one)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:p45' " +
      s"AND parent_id = 'canvas:${cid(45)}'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:c45' " +
      s"AND parent_id = 'session:p45' AND conversation_id = 'canvas:${cid(45)}'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:c45b' " +
      s"AND parent_id = 'session:c45' AND conversation_id = 'canvas:${cid(45)}'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:${cid(45)}' " +
      "AND parent_id IS NULL AND kind = 'Root'"), 1L)
    // node_flat gained exactly the new members; history backfilled for the early children
    assertEquals(count(s"SELECT count(*) FROM node_flat WHERE forest_id = 'main' " +
      "AND node_id IN ('session:c45','session:c45b','session:p45')"), 3L)
    assert(count(s"SELECT count(*) FROM node_events WHERE node_id = 'session:c45' " +
      "AND ingest_event_id = 'e-c45'") == 1L)
  }

  test("a LATE ROOT arriving ALONE pulls its pre-staged children into the closure (R2)") {
    val s = freshStore()
    // batch 1: a child + grandchild staged with parent links to a root that is NOT stored yet
    assertEquals(s.accept(forest, List(
      ev("e-lr61", session("lr61"), T0 + 100, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(61))))),
      ev("e-lr62", session("lr62"), T0 + 110, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(session("lr61"))))))).isRight, true)
    assertEquals(count("SELECT count(*) FROM nodes WHERE node_id IN ('session:lr61','session:lr62')"), 0L)
    // batch 2: the ROOT arrives ALONE (no intermediate event). The closure is seeded from ALL
    // touched nodes — canvas roots INCLUDED — so the pre-staged children project (R2 fix).
    assertEquals(s.accept(forest, List(createEv("e-lr61root", canvas(61), T0 + 200, cid(61), "oak")))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:lr61' " +
      s"AND parent_id = 'canvas:${cid(61)}' AND conversation_id = 'canvas:${cid(61)}'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:lr62' " +
      s"AND parent_id = 'session:lr61' AND conversation_id = 'canvas:${cid(61)}'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:${cid(61)}' " +
      "AND parent_id IS NULL AND kind = 'Root'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM node_flat WHERE forest_id = 'main' " +
      "AND node_id IN ('session:lr61','session:lr62')"), 2L)
  }

  test("deep reparent between roots, detach and recovery: stale rows unproject, later restore") {
    val s = freshStore()
    assertEquals(s.accept(forest, List(
      createEv("e-r46a", canvas(46), T0 + 1000, cid(46), "oak"),
      createEv("e-r46b", canvas(47), T0 + 1001, cid(47), "oak"),
      ev("e-r46", session("deep46"), T0 + 1002, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(46))))),
      ev("e-r46c", session("deep46c"), T0 + 1003, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(session("deep46"))))))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:deep46' " +
      s"AND conversation_id = 'canvas:${cid(46)}' AND parent_id = 'canvas:${cid(46)}'"), 1L)
    // deep reparent between the two roots: the run AND its staged child move together
    assertEquals(s.accept(forest, List(ev("e-rep46", session("deep46"), T0 + 2000,
      EventKind.Activity, EventData.fields(FieldsData(parent = Some(canvas(47)))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:deep46' " +
      s"AND conversation_id = 'canvas:${cid(47)}'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:deep46c' " +
      s"AND conversation_id = 'canvas:${cid(47)}' AND parent_id = 'session:deep46'"), 1L)
    // detach to a MISSING parent: run + descendant unproject SAFELY (staged rows remain; bridge
    // history + flat rows removed; unrelated rows preserved)
    assertEquals(s.accept(forest, List(ev("e-det46", session("deep46"), T0 + 3000,
      EventKind.Activity, EventData.fields(FieldsData(parent = Some(session("ghost46")))))))
      .isRight, true)
    assertEquals(count("SELECT count(*) FROM nodes WHERE node_id IN ('session:deep46','session:deep46c')"), 0L)
    assertEquals(count("SELECT count(*) FROM node_flat WHERE node_id IN ('session:deep46','session:deep46c')"), 0L)
    assertEquals(count("SELECT count(*) FROM node_events WHERE node_id IN ('session:deep46','session:deep46c')"), 0L)
    assertEquals(count("SELECT count(*) FROM ingest_nodes WHERE node_id IN ('session:deep46','session:deep46c')"), 2L)
    // recovery: a valid parent arrives later — both restore WITH backfilled history
    assertEquals(s.accept(forest, List(ev("e-rec46", session("deep46"), T0 + 4000,
      EventKind.Activity, EventData.fields(FieldsData(parent = Some(canvas(47)))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:deep46' " +
      s"AND conversation_id = 'canvas:${cid(47)}'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'session:deep46c' " +
      s"AND conversation_id = 'canvas:${cid(47)}'"), 1L)
    assert(count(s"SELECT count(*) FROM node_events WHERE node_id = 'session:deep46' " +
      "AND ingest_event_id = 'e-r46'") == 1L, "history restored via backfill")
  }

  test("V7 confirmed authority is never downgraded by a telemetry workspace change") {
    val s = freshStore()
    val uuid = cid(48)
    assertEquals(s.plant(
      Plant(forest, ana, CommandId("plant-48"), SyntheticSeed.oak, "scout"),
      uuid, (T0.toLong * 1000L) + 1000L).view.map(_.phase), Some(CreationPhase.Pending))
    assertEquals(s.accept(forest, List(createEv("e-v48", canvas(48), T0 + 1000, uuid, "oak")))
      .isRight, true)
    assertEquals(s.takeWork(forest, 10, (T0.toLong * 1000L) + 2000L).map(_.uuid), List(uuid))
    assertEquals(s.settle(forest, uuid, 1L, SettleOutcome.Confirmed,
      (T0.toLong * 1000L) + 5000L), SettleReply.Settled(CreationPhase.Confirmed))
    // a telemetry workspace change to an unmapped value can NEVER hide a confirmed creation
    // canvas or move it off the AUTHORITATIVE creation workspace
    assertEquals(s.accept(forest, List(ev("e-away48", canvas(48), T0 + 1100, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "pine"))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations " +
      s"WHERE conversation_id = 'canvas:$uuid' AND hidden = FALSE AND workspace_id = 'oak'"), 1L)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == canvas(48)))
  }

  test("authoritative workspace change oak->maple->oak: hide the OLD scope, descendants hide too (R2)") {
    val s = freshStore()
    val root = canvas(62)
    val conv = ConversationId("canvas:" + cid(62))
    assertEquals(s.accept(forest, List(
      createEv("e-wm62a", root, T0 + 1000, cid(62), "oak"),
      ev("e-wm62b", session("wm62"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(root)))))).isRight, true)
    assertEquals(s.submit(Command(forest, ana, CommandId("c-wm62"), conv, Intent.Claim(0))).reply,
      Reply.Claimed(1))
    // the workspace changes to ANOTHER REGISTERED workspace (maple): fail closed — the OLD scope
    // is hidden, the old workspace row + owner/rev are preserved, and descendants hide too
    assertEquals(s.accept(forest, List(ev("e-wm62c", root, T0 + 1100, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "maple")))))
      ).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations " +
      s"WHERE conversation_id = 'canvas:${cid(62)}' AND forest_id = 'main' " +
      "AND hidden = TRUE AND workspace_id = 'oak' AND owner_id = 'ana' AND claim_rev = 1"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes " +
      s"WHERE node_id = 'session:wm62' AND forest_id = 'main' AND hidden = TRUE " +
      s"AND conversation_id = 'canvas:${cid(62)}'"), 1L)
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == root))
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == session("wm62")))
    assertEquals(s.submit(Command(forest, ana, CommandId("c-wm62b"), conv, Intent.Claim(0))).reply,
      Reply.Unavailable: Reply) // hidden -> never claimable with mismatched registration
    // restored to the SAME registered workspace: visible again; owner/rev/workspace preserved
    assertEquals(s.accept(forest, List(ev("e-wm62d", root, T0 + 1200, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "oak")))))
      ).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations " +
      s"WHERE conversation_id = 'canvas:${cid(62)}' AND forest_id = 'main' " +
      "AND hidden = FALSE AND workspace_id = 'oak' AND owner_id = 'ana' AND claim_rev = 1"), 1L)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == root))
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == session("wm62")))
  }

  test("nested canvas roots stay independent projections; source parent clocks stay staged") {
    val s = freshStore()
    assertEquals(s.accept(forest, List(
      createEv("e-n49a", canvas(49), T0 + 1000, cid(49), "oak"),
      ev("e-n49b", canvas(50), T0 + 1001, EventKind.Create, EventData.fields(FieldsData(
        parent = Some(canvas(49)),
        conversation = Some(cid(50)),
        metadata = Map(MetadataField.Workspace -> "oak")))),
      ev("e-n49r", session("nr49"), T0 + 1002, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(50))))))).isRight, true)
    // the INNER root projects with NO parent (independent projection)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE node_id = 'canvas:${cid(50)}' " +
      "AND parent_id IS NULL AND kind = 'Root'"), 1L)
    // the source parent clock stays in the staged ingest tables
    assertEquals(count(s"SELECT count(*) FROM ingest_nodes WHERE node_id = 'canvas:${cid(50)}' " +
      s"AND parent_id = 'canvas:${cid(49)}'"), 1L)
    // the run resolves to the NEAREST canvas root (50), not the outer one
    assertEquals(s.resolve(ana, forest, session("nr49")),
      ResolveResult.Resolved(ConversationId("canvas:" + cid(50)), 0L, Ownership.Unowned,
        ConversationStatus.Growing))
  }

  test("corrupt stored payload THROWS fail closed (generic, no body) and persists nothing") {
    val s = freshStore()
    assertEquals(s.accept(forest, List(createEv("e-corr", canvas(51), T0 + 1000, cid(51), "oak")))
      .isRight, true)
    exec(s"UPDATE ingest_nodes SET record = '{not-json' " +
      s"WHERE forest_id = 'main' AND node_id = 'canvas:${cid(51)}'")
    // reducer/public reads THROW on corruption — generic message, NEVER the stored body
    val err = intercept[java.sql.SQLException](s.ingestNode(forest, canvas(51)))
    assert(!err.getMessage.contains("not-json"))
    // a batch that reads the corrupt record fails closed: nothing new persists, head unmoved
    val headBefore = s.head(forest)
    intercept[java.sql.SQLException](s.accept(forest, List(ev("e-after-corr", session("ac51"),
      T0 + 1001, EventKind.Activity, EventData.fields(FieldsData(parent = Some(canvas(51))))))))
    assertEquals(s.head(forest), headBefore)
    assertEquals(count("SELECT count(*) FROM ingest_events WHERE event_id = 'e-after-corr'"), 0L)
  }

  test("history-only events refresh latest_activity (incl. ancestors) without new nodes") {
    val s = freshStore()
    val root = canvas(52)
    val run = session("act52")
    assertEquals(s.accept(forest, List(
      createEv("e-a52", root, T0 + 1000, cid(52), "oak"),
      ev("e-a52r", run, T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(root)))))).isRight, true)
    val nodesBefore = count("SELECT count(*) FROM nodes WHERE forest_id = 'main'")
    // a HISTORY-ONLY step event on the projected run, later than every existing clock
    assertEquals(s.accept(forest, List(ev("e-a52s", run, T0 + 5000, EventKind.Step,
      EventData.Step(StepKind.UserMessage, HistoryLabels()),
      source = Some(SourceRef.Call(CallScope.Tool, "a" * 64, None))))).isRight, true)
    assertEquals(count("SELECT count(*) FROM nodes WHERE forest_id = 'main'"), nodesBefore)
    val latest = IngestProjection.millisOf(T0 + 5000)
    assertEquals(count(s"SELECT count(*) FROM node_flat WHERE node_id = 'session:act52' " +
      s"AND latest_activity = $latest"), 1L)
    assertEquals(count(s"SELECT count(*) FROM node_flat WHERE node_id = 'canvas:${cid(52)}' " +
      s"AND latest_activity = $latest"), 1L)
  }

  test("foreign rows are never overwritten, deleted or exposed (global ids, forest-scoped writes)") {
    val s = freshStore()
    // a FOREIGN forest row carrying the SAME globally-keyed node/conversation ids
    exec("INSERT INTO forests (forest_id, head) VALUES ('foreign-forest', 0)")
    exec(s"""INSERT INTO conversations
        | (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
        | VALUES ('canvas:${cid(53)}', 'foreign-forest', 'oak', 'Failed', FALSE, FALSE, 'foreign-owner', 5)""".stripMargin)
    exec(s"""INSERT INTO nodes
        | (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status,
        |  archived, hidden, birth, severity)
        | VALUES ('canvas:${cid(53)}', 'foreign-forest', 'oak', 'canvas:${cid(53)}', 'Root',
        |         NULL, 'Failed', FALSE, FALSE, ${IngestProjection.millisOf(T0)}, 0)""".stripMargin)
    // ingest materialization for OUR forest touches the same canvas id: the foreign row must
    // NEVER be overwritten, and our forest stays fail-closed over a foreign id
    assertEquals(s.accept(forest, List(createEv("e-f53", canvas(53), T0 + 1000, cid(53), "oak")))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations " +
      s"WHERE conversation_id = 'canvas:${cid(53)}' AND forest_id = 'foreign-forest' " +
      "AND owner_id = 'foreign-owner' AND claim_rev = 5 AND status = 'Failed'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes " +
      s"WHERE node_id = 'canvas:${cid(53)}' AND forest_id = 'foreign-forest' " +
      "AND status = 'Failed' AND hidden = FALSE"), 1L)
    assertEquals(count(s"SELECT count(*) FROM conversations " +
      s"WHERE conversation_id = 'canvas:${cid(53)}' AND forest_id = 'main'"), 0L)
    assertEquals(count(s"SELECT count(*) FROM nodes " +
      s"WHERE node_id = 'canvas:${cid(53)}' AND forest_id = 'main'"), 0L)
    assertEquals(count(s"SELECT count(*) FROM node_events WHERE node_id = 'canvas:${cid(53)}'"), 0L)
    // R2: a run in OUR forest chaining to the FOREIGN root: NOTHING is written for the run
    // (a Foreign root aborts the run pass before ANY statement — no row, no history, no
    // exposure), and the foreign rows remain untouched
    assertEquals(s.accept(forest, List(ev("e-f53run", session("f53run"), T0 + 1100,
      EventKind.Activity, EventData.fields(FieldsData(parent = Some(canvas(53))))))).isRight, true)
    assertEquals(count("SELECT count(*) FROM nodes WHERE node_id = 'session:f53run'"), 0L)
    assertEquals(count("SELECT count(*) FROM node_events WHERE node_id = 'session:f53run'"), 0L)
    assertEquals(count(s"SELECT count(*) FROM conversations " +
      s"WHERE conversation_id = 'canvas:${cid(53)}' AND forest_id = 'main'"), 0L)
  }