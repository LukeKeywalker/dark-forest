package darkforest.postgres

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.wire.ingest.ProducerJson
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


  // ------------------------------------------------------------------ [M8-LIVE-READ-ONLY-FOREST] lane C:
  // OPT-IN private MIRROR mode (`PgStore.createForMirror` / the trailing constructor argument
  // `mirrorWorkspace`). Mirror forests are NEVER seeded (setup below is explicit SQL, synthetic
  // only, fail-closed): the raw producer workspace must EQUAL the configured absolute path
  // exactly (no oak/maple fallback, no path-as-alias), the fixed 'mirror' workspaces row must be
  // registered, and the mapping is NEVER an authorization (grants are separate membership_grants
  // rows). In mirror mode M2 nodes + node_flat ACTUALLY NEST (kind='Run' + parent_id=<canvas
  // parent>, conversation_id stays the node's OWN canvas id; only a parentless canvas is a Root);
  // unresolved/bad parents quarantine the node WITH descendants (hidden, never promoted) and
  // recover when the parent arrives. The claim scope is UNCHANGED (conversation-level; mirror
  // conversations stay read-only — claims are refused) and navigation links use
  // WindowNode.conversationId separately.

  private val mirrorPath = "/synthetic/mirror/workspace"

  /** Deterministic reset of ONE synthetic mirror forest (re-runs in a shared lifecycle DB never
   *  collide). Mirror mode NEVER seeds: every fact below is an explicit synthetic fixture. */
  private def resetMirrorForest(f: String): Unit =
    List(
      s"DELETE FROM ingest_meta WHERE forest_id = '$f'",
      s"DELETE FROM ingest_events WHERE forest_id = '$f'",
      s"DELETE FROM ingest_nodes WHERE forest_id = '$f'",
      s"DELETE FROM ingest_managed WHERE forest_id = '$f'",
      s"DELETE FROM node_events WHERE node_id IN (SELECT node_id FROM nodes WHERE forest_id = '$f')",
      s"DELETE FROM node_graves WHERE forest_id = '$f'",
      s"DELETE FROM node_flat WHERE forest_id = '$f'",
      s"DELETE FROM nodes WHERE forest_id = '$f'",
      s"DELETE FROM conversations WHERE forest_id = '$f'",
      s"DELETE FROM managed_state WHERE forest_id = '$f'",
      s"DELETE FROM creations WHERE forest_id = '$f'",
      s"DELETE FROM creation_refusals WHERE forest_id = '$f'",
      s"DELETE FROM receipts WHERE forest_id = '$f'",
      s"DELETE FROM audit WHERE forest_id = '$f'",
      s"DELETE FROM journal WHERE forest_id = '$f'",
      s"DELETE FROM membership_grants WHERE forest_id = '$f'",
      s"DELETE FROM workspaces WHERE forest_id = '$f'",
      s"DELETE FROM forests WHERE forest_id = '$f'",
    ).foreach(exec)

  /** A fresh mirror store on an isolated synthetic forest. `registerWorkspace=false` leaves the
   *  REQUIRED 'mirror' workspaces row absent (fail-closed materialization); `readGrant=false`
   *  leaves the actor WITHOUT the separate Read grant (no authorization by mapping). */
  private def mirrorSetup(
      name: String,
      registerWorkspace: Boolean = true,
      readGrant: Boolean = true,
  ): (PgStore, ForestId) =
    val f = ForestId(s"mirror-$name")
    // [C2] ensureSchema BEFORE any fixture SQL (the reset DELETEs target real tables; a fresh
    // lifecycle DB may not carry the schema yet), then the deterministic per-forest reset.
    val store = new PgStore(cfg.url, cfg.user, cfg.password, mirrorWorkspace = Some(mirrorPath))
    store.ensureSchema()
    resetMirrorForest(f.value)
    exec(s"INSERT INTO forests (forest_id, head) VALUES ('${f.value}', 0)")
    if registerWorkspace then
      exec(s"INSERT INTO workspaces (forest_id, workspace_id) VALUES ('${f.value}', 'mirror')")
    if readGrant then
      exec(s"INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) " +
        s"VALUES ('${f.value}', 'ana', 'mirror', 'Read')")
    (store, f)

  private def mCreate(id: String, n: Int, t: Double, parent: Option[NodeId] = None): IngestEvent =
    ev(id, canvas(n), t, EventKind.Create, EventData.fields(FieldsData(
      parent = parent,
      conversation = Some(cid(n)),
      metadata = Map(MetadataField.Workspace -> mirrorPath))))

  private def mRun(id: String, name: String, t: Double, parent: NodeId): IngestEvent =
    ev(id, session(name), t, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(parent))))

  test("M8 mirror factory: positional contract; absolute-path + lane validation fail fast (no DB)") {
    // lane count validated BEFORE workspace/DB access (0 = standalone is allowed)
    intercept[IllegalArgumentException](
      PgStore.createForMirror("jdbc:invalid:mirror", "", "", 17, mirrorPath))
    // a relative/empty configured path is a caller error (the raw value is never echoed)
    intercept[IllegalArgumentException](
      PgStore.createForMirror("jdbc:invalid:mirror", "", "", 0, "relative/path"))
    intercept[IllegalArgumentException](
      PgStore.createForMirror("jdbc:invalid:mirror", "", "", 0, ""))
  }

  test("M8 mirror: REAL nested WindowPage rows; per-conversation ids; claim scope unchanged") {
    val (s, f) = mirrorSetup("nest")
    assertEquals(s.accept(f, List(
      mCreate("m-nest-outer", 90, T0 + 1000),
      mCreate("m-nest-inner", 91, T0 + 1001, parent = Some(canvas(90))),
      mRun("m-nest-run", "run90", T0 + 1002, canvas(91)))).isRight, true)
    // nodes ACTUALLY NEST: the inner canvas is a Run under the outer canvas with its OWN
    // conversation id; only the parentless canvas is a Root
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(91)}' AND kind = 'Run' " +
      s"AND parent_id = 'canvas:${cid(90)}' AND conversation_id = 'canvas:${cid(91)}'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(90)}' AND kind = 'Root' AND parent_id IS NULL"), 1L)
    // node_flat nests too: the inner root sits at depth 1 under the outer root
    assertEquals(count(s"SELECT count(*) FROM node_flat WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(91)}' AND depth = 1 " +
      s"AND parent_id = 'canvas:${cid(90)}'"), 1L)
    // REAL WindowPage rows: the nested edge is visible in the window
    val page = s.window(ana, f, WindowRequest(anchor = None, after = 100))
    val byId = page.nodes.map(n => n.id.value -> n).toMap
    assertEquals(byId(canvas(90).value).kind, NodeKind.Root: NodeKind)
    assertEquals(byId(canvas(90).value).parentId, None)
    assertEquals(byId(canvas(91).value).kind, NodeKind.Run: NodeKind)
    assertEquals(byId(canvas(91).value).parentId, Some(canvas(90)))
    assertEquals(byId(canvas(91).value).depth, 1)
    // links use WindowNode.conversationId SEPARATELY: every node carries its OWN conversation
    assertEquals(byId(canvas(91).value).conversationId, ConversationId("canvas:" + cid(91)))
    assertEquals(byId(session("run90").value).conversationId, ConversationId("canvas:" + cid(91)))
    // claim scope remains the ORIGINAL root: window claim fields stay Root-scoped (Run rows are
    // Unowned/0 by the existing WindowNode contract) ...
    assertEquals(byId(canvas(91).value).owner, Ownership.Unowned: Ownership)
    assertEquals(byId(canvas(91).value).claimRev, 0L)
    // ... and mirror conversations stay READ-ONLY: claims are refused (no authorization by
    // mapping; the claim path itself is UNCHANGED)
    assertEquals(s.submit(Command(f, ana, CommandId("m-claim-90"),
      ConversationId("canvas:" + cid(90)), Intent.Claim(0))).reply, Reply.Unavailable: Reply)
    exec(s"INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) " +
      s"VALUES ('${f.value}', 'ana', 'mirror', 'Claim')")
    assertEquals(s.submit(Command(f, ana, CommandId("m-claim-91"),
      ConversationId("canvas:" + cid(91)), Intent.Claim(0))).reply, Reply.Blocked: Reply)
    // the refused claims left NO owner/revision behind
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      "AND owner_id IS NOT NULL"), 0L)
  }

  test("M8 mirror: deep clipped descendant + leaf; ancestor chain nearest-first") {
    val (s, f) = mirrorSetup("deep")
    assertEquals(s.accept(f, List(
      mCreate("m-deep-92", 92, T0 + 1000),
      mCreate("m-deep-93", 93, T0 + 1001, parent = Some(canvas(92))),
      mCreate("m-deep-94", 94, T0 + 1002, parent = Some(canvas(93))),
      mCreate("m-deep-95", 95, T0 + 1003, parent = Some(canvas(94))),
      mCreate("m-deep-96", 96, T0 + 1004, parent = Some(canvas(95))),
      mCreate("m-deep-97", 97, T0 + 1005, parent = Some(canvas(96))),
      mRun("m-deep-leaf", "deep97", T0 + 1006, canvas(97)))).isRight, true)
    val leaf = session("deep97")
    // full window: the whole chain nests with correct depths (top root 0 ... leaf 6)
    val full = s.window(ana, f, WindowRequest(anchor = None, after = 100))
    val depths = full.nodes.map(n => n.id.value -> n.depth).toMap
    assertEquals(depths(canvas(92).value), 0)
    assertEquals(depths(canvas(93).value), 1)
    assertEquals(depths(canvas(97).value), 5)
    assertEquals(depths(leaf.value), 6)
    assertEquals(full.nodes.find(_.id == leaf).get.conversationId,
      ConversationId("canvas:" + cid(97)))
    // CLIPPED page: a single-row anchor window clips the parent edge (endpoint outside) and
    // reports the visible ancestors NEAREST-FIRST
    val clipped = s.window(ana, f, WindowRequest(anchor = Some(leaf), before = 0, after = 0))
    assertEquals(clipped.nodes.map(_.id), List(leaf))
    val leafRow = clipped.nodes.head
    assertEquals(leafRow.edgeClipped, true)
    assertEquals(clipped.hasMoreBefore, true)
    assertEquals(clipped.hasMoreAfter, false)
    assertEquals(leafRow.ancestorIds.map(_.value),
      List(canvas(97), canvas(96), canvas(95), canvas(94), canvas(93), canvas(92)).map(_.value))
    // the bounded window-start page is clipped too (more rows exist beyond it)
    val start = s.window(ana, f, WindowRequest(anchor = None, after = 2))
    assert(start.nodes.size <= 3, s"bounded start page leaked: ${start.nodes.size}")
    assertEquals(start.hasMoreAfter, true)
  }

  test("M8 mirror: late parent quarantines WITH descendants, then recovers on arrival") {
    val (s, f) = mirrorSetup("late")
    // batch 1: the inner canvas + its run stage BEFORE the outer parent exists -> QUARANTINE
    assertEquals(s.accept(f, List(
      mCreate("m-late-98", 98, T0 + 1000, parent = Some(canvas(99))),
      mRun("m-late-run", "late98", T0 + 1001, canvas(98)))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND hidden = TRUE AND node_id IN ('canvas:${cid(98)}', 'session:late98')"), 2L)
    val w1 = s.window(ana, f, WindowRequest(anchor = None, after = 100))
    assert(!w1.nodes.exists(_.id == canvas(98)), "quarantined canvas leaked into the window")
    assert(!w1.nodes.exists(_.id == session("late98")), "quarantined descendant leaked")
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      s"AND conversation_id = 'canvas:${cid(98)}' AND hidden = TRUE"), 1L)
    // batch 2: the outer parent arrives LATE — the bounded post-pass re-runs (ALL staged
    // edges incl. late parents) and the whole subtree RECOVERS nested
    assertEquals(s.accept(f, List(mCreate("m-late-99", 99, T0 + 1100))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(98)}' AND kind = 'Run' " +
      s"AND parent_id = 'canvas:${cid(99)}' AND hidden = FALSE"), 1L)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      "AND node_id = 'session:late98' AND hidden = FALSE"), 1L)
    val w2 = s.window(ana, f, WindowRequest(anchor = None, after = 100))
    val byId = w2.nodes.map(n => n.id.value -> n).toMap
    assertEquals(byId(canvas(99).value).kind, NodeKind.Root: NodeKind)
    assertEquals(byId(canvas(98).value).parentId, Some(canvas(99)))
    assertEquals(byId(session("late98").value).depth, 2)
  }

  test("M8 mirror: archive hides the nested row without losing the edge; restore recovers") {
    val (s, f) = mirrorSetup("arch")
    assertEquals(s.accept(f, List(
      mCreate("m-arch-103", 103, T0 + 1000),
      mCreate("m-arch-104", 104, T0 + 1001, parent = Some(canvas(103))))).isRight, true)
    // archive the INNER canvas via telemetry: hidden, but the nested edge + own conversation
    // id are PRESERVED (structural metadata survives the visibility flip)
    assertEquals(s.accept(f, List(ev("m-arch-a", canvas(104), T0 + 1100, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(true)))))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(104)}' AND hidden = TRUE AND kind = 'Run' " +
      s"AND parent_id = 'canvas:${cid(103)}'"), 1L)
    assert(!s.window(ana, f, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == canvas(104)))
    // restore: visible again with the edge intact; owner/claim state untouched throughout
    assertEquals(s.accept(f, List(ev("m-arch-r", canvas(104), T0 + 1200, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(false)))))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(104)}' AND hidden = FALSE AND kind = 'Run' " +
      s"AND parent_id = 'canvas:${cid(103)}'"), 1L)
    assert(s.window(ana, f, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == canvas(104)))
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      "AND owner_id IS NOT NULL"), 0L)
  }

  test("M8 mirror: access revoke hides EVERYTHING; re-grant restores (grants are separate)") {
    val (s, f) = mirrorSetup("revoke")
    assertEquals(s.accept(f, List(
      mCreate("m-rev-105", 105, T0 + 1000),
      mCreate("m-rev-106", 106, T0 + 1001, parent = Some(canvas(105))))).isRight, true)
    assert(s.window(ana, f, WindowRequest(anchor = None, after = 100)).nodes.nonEmpty)
    // revoke the separate Read grant: the mapping NEVER authorized anything
    exec(s"DELETE FROM membership_grants WHERE forest_id = '${f.value}' AND actor_id = 'ana'")
    val denied = s.window(ana, f, WindowRequest(anchor = None, after = 100))
    assert(denied.nodes.forall(n =>
      n.id.value != canvas(105).value && n.id.value != canvas(106).value), "revoked read leaked")
    assertEquals(s.submit(Command(f, ana, CommandId("m-rev-c"),
      ConversationId("canvas:" + cid(105)), Intent.Claim(0))).reply, Reply.Unavailable: Reply)
    // re-grant: everything is readable again (the structure survived untouched)
    exec(s"INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) " +
      s"VALUES ('${f.value}', 'ana', 'mirror', 'Read')")
    val restored = s.window(ana, f, WindowRequest(anchor = None, after = 100))
    val ids = restored.nodes.map(_.id.value).toSet
    assert(ids.contains(canvas(105).value) && ids.contains(canvas(106).value))
  }

  test("M8 mirror: exact replay is inert (structure, edges and rows stay identical)") {
    val (s, f) = mirrorSetup("replay")
    val batch = List(
      mCreate("m-rep-107", 107, T0 + 1000),
      mCreate("m-rep-108", 108, T0 + 1001, parent = Some(canvas(107))),
      mRun("m-rep-run", "rep108", T0 + 1002, canvas(108)))
    assertEquals(s.accept(f, batch).isRight, true)
    val nodesBefore = count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}'")
    val headBefore = s.head(f)
    assertEquals(s.accept(f, batch).isRight, true) // EXACT replay
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}'"), nodesBefore)
    assertEquals(s.head(f), headBefore)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(108)}' AND kind = 'Run' " +
      s"AND parent_id = 'canvas:${cid(107)}'"), 1L)
    val page = s.window(ana, f, WindowRequest(anchor = None, after = 100))
    assertEquals(page.nodes.find(_.id == canvas(108)).get.parentId, Some(canvas(107)))
    assertEquals(page.nodes.find(_.id == session("rep108")).get.depth, 2)
  }

  test("M8 mirror: restart keeps the nested structure durable (fresh connection, no re-setup)") {
    val (s, f) = mirrorSetup("restart")
    assertEquals(s.accept(f, List(
      mCreate("m-res-109", 109, T0 + 1000),
      mCreate("m-res-110", 110, T0 + 1001, parent = Some(canvas(109))))).isRight, true)
    // RESTART: a FRESH mirror store (new connections; schema already applied) reads the SAME
    // nested window — nothing about the structure is connection-local
    val restarted = new PgStore(cfg.url, cfg.user, cfg.password,
      mirrorWorkspace = Some(mirrorPath))
    val page = restarted.window(ana, f, WindowRequest(anchor = None, after = 100))
    assertEquals(page.nodes.find(_.id == canvas(110)).get.parentId, Some(canvas(109)))
    assertEquals(page.nodes.find(_.id == canvas(110)).get.kind, NodeKind.Run: NodeKind)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(109)}' AND kind = 'Root' AND parent_id IS NULL"), 1L)
  }

  test("M8 mirror: a staged cycle quarantines BOTH nodes (fail closed, never promoted)") {
    val (s, f) = mirrorSetup("cycle")
    assertEquals(s.accept(f, List(
      mCreate("m-cyc-100", 100, T0 + 1000),
      mCreate("m-cyc-101", 101, T0 + 1001, parent = Some(canvas(100))),
      mRun("m-cyc-run", "cyc101", T0 + 1002, canvas(101)))).isRight, true)
    assert(s.window(ana, f, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == canvas(100)), "acyclic baseline must be visible")
    // corrupt the staged record of canvas(100) so its winning Parent clock points BACK at
    // canvas(101) (test-only SQL injection; the reducer never produces this). ProducerJson
    // output carries double quotes only — safe inside the SQL string literal below.
    val cycRecord = NodeRecord(T0, Map(
      FieldKey.Conversation -> FieldClock(T0, "m-cyc-100", FieldValue.Text(cid(100))),
      FieldKey.Workspace -> FieldClock(T0, "m-cyc-100", FieldValue.Text(mirrorPath)),
      FieldKey.Parent -> FieldClock(T0 + 1, "m-cyc-100", FieldValue.NodeRef(canvas(101)))))
    exec(s"UPDATE ingest_nodes SET record = '${ProducerJson.encodeNode(cycRecord)}' " +
      s"WHERE forest_id = '${f.value}' AND node_id = 'canvas:${cid(100)}'")
    // ANY changed batch re-runs the bounded post-pass: cycle + depth are verified BEFORE any
    // write — both nodes AND the descendant quarantine (hidden, never promoted)
    assertEquals(s.accept(f, List(ev("m-cyc-t", session("cyc101"), T0 + 1100,
      EventKind.Activity, EventData.fields(FieldsData(state = Some(RunState.Waiting))))))
      .isRight, true)
    val w = s.window(ana, f, WindowRequest(anchor = None, after = 100))
    assert(!w.nodes.exists(n =>
      n.id == canvas(100) || n.id == canvas(101) || n.id == session("cyc101")),
      "cyclic chain leaked into the window")
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND hidden = TRUE AND node_id IN ('canvas:${cid(100)}', 'canvas:${cid(101)}', " +
      s"'session:cyc101')"), 3L)
  }

  test("M8 mirror: bad workspace never switches scope; unregistered/foreign ids fail closed") {
    val (s, f) = mirrorSetup("badws")
    assertEquals(s.accept(f, List(mCreate("m-bws-111", 111, T0 + 1000))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      s"AND conversation_id = 'canvas:${cid(111)}' AND workspace_id = 'mirror' " +
      "AND hidden = FALSE"), 1L)
    // the raw workspace moves to ANOTHER absolute path: fail closed — the row stays hidden on
    // the 'mirror' workspace (NO switch, NO oak/maple fallback); the path is never an id
    assertEquals(s.accept(f, List(ev("m-bws-away", canvas(111), T0 + 1100, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "/synthetic/mirror/other"))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      s"AND conversation_id = 'canvas:${cid(111)}' AND workspace_id = 'mirror' " +
      "AND hidden = TRUE"), 1L)
    assert(!s.window(ana, f, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == canvas(111)))
    // the raw workspace 'oak' is NOT a fallback target either: never materialized here
    assertEquals(s.accept(f, List(ev("m-bws-oak", canvas(112), T0 + 1110, EventKind.Create,
      EventData.fields(FieldsData(conversation = Some(cid(112)),
        metadata = Map(MetadataField.Workspace -> "oak")
        ))))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(112)}'"), 0L)
    // restoring the EXACT configured path: visible again on 'mirror'
    assertEquals(s.accept(f, List(ev("m-bws-back", canvas(111), T0 + 1200, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> mirrorPath))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      s"AND conversation_id = 'canvas:${cid(111)}' AND workspace_id = 'mirror' " +
      "AND hidden = FALSE"), 1L)
    // an UNREGISTERED 'mirror' workspaces row fails closed: nothing materializes until the
    // REQUIRED registration exists (then the next batch materializes normally)
    val (s2, f2) = mirrorSetup("unreg", registerWorkspace = false)
    assertEquals(s2.accept(f2, List(mCreate("m-unreg-113", 113, T0 + 1000))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f2.value}' " +
      s"AND node_id = 'canvas:${cid(113)}'"), 0L)
    assertEquals(count(s"SELECT count(*) FROM ingest_nodes WHERE forest_id = '${f2.value}' " +
      s"AND node_id = 'canvas:${cid(113)}'"), 1L) // staged safely, never materialized
    exec(s"INSERT INTO workspaces (forest_id, workspace_id) VALUES ('${f2.value}', 'mirror')")
    assertEquals(s2.accept(f2, List(ev("m-unreg-touch", canvas(113), T0 + 1100,
      EventKind.Activity, EventData.fields(FieldsData(state = Some(RunState.Waiting))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f2.value}' " +
      s"AND node_id = 'canvas:${cid(113)}' AND kind = 'Root'"), 1L)
    // a missing Read grant means an EMPTY window even though rows exist (no auth by mapping)
    val (s3, f3) = mirrorSetup("noga", readGrant = false)
    assertEquals(s3.accept(f3, List(mCreate("m-noga-114", 114, T0 + 1000))).isRight, true)
    assert(s3.window(ana, f3, WindowRequest(anchor = None, after = 100)).nodes.isEmpty)
  }

  test("M8 mirror regression: status-change + reparent replays keep ownership+nesting; " +
    "archive ANCESTOR hides the ENTIRE subtree (resolve+history), restore recovers") {
    val (s, f) = mirrorSetup("regr")
    // batch 1 — the ACTUAL create producer format across batches: the outer root carries its
    // conversation + workspace metadata ON the create event; a session run hangs under it.
    assertEquals(s.accept(f, List(
      mCreate("m-regr-c120", 120, T0 + 1000),
      mRun("m-regr-r1", "regr1", T0 + 1001, canvas(120)))).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(120)}' AND kind = 'Root' AND parent_id IS NULL"), 1L)
    // batch 2 — SEPARATE workspace-metadata producer format: the inner canvas creates WITH its
    // parent edge (matching the actual feed) but WITHOUT workspace metadata (staged safely,
    // NEVER materialized yet — no projected row at all).
    assertEquals(s.accept(f, List(ev("m-regr-c121", canvas(121), T0 + 1002, EventKind.Create,
      EventData.fields(FieldsData(parent = Some(canvas(120)), conversation = Some(cid(121)))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(121)}'"), 0L)
    assertEquals(count(s"SELECT count(*) FROM ingest_nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(121)}'"), 1L)
    // batch 3 — the workspace metadata arrives as a SEPARATE later event: the bounded post-pass
    // materializes the inner canvas NESTED under the outer root (its OWN conversation id kept).
    assertEquals(s.accept(f, List(ev("m-regr-ws", canvas(121), T0 + 1003, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> mirrorPath))))))
      .isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(121)}' AND kind = 'Run' " +
      s"AND parent_id = 'canvas:${cid(120)}' AND conversation_id = 'canvas:${cid(121)}'"), 1L)
    // batch 4 — STATUS change on an EXISTING child (the inner canvas), then EXACT replay: the
    // row's ownership (never claimed in mirror mode) AND nesting are PRESERVED.
    val statusBatch = List(ev("m-regr-st", canvas(121), T0 + 1004, EventKind.Activity,
      EventData.fields(FieldsData(state = Some(RunState.Failed)))))
    assertEquals(s.accept(f, statusBatch).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      s"AND conversation_id = 'canvas:${cid(121)}' AND status = 'Failed'"), 1L)
    assertEquals(s.accept(f, statusBatch).isRight, true) // EXACT replay
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(121)}' AND kind = 'Run' " +
      s"AND parent_id = 'canvas:${cid(120)}' AND conversation_id = 'canvas:${cid(121)}'"), 1L)
    // batch 5 — REPARENT an EXISTING child (session run moves from the inner canvas to the
    // outer root), then EXACT replay: the new nesting + own-conversation link are PRESERVED.
    assertEquals(s.accept(f, List(mRun("m-regr-r2", "regr2", T0 + 1005, canvas(121)))).isRight, true)
    val reparentBatch = List(ev("m-regr-mv", session("regr2"), T0 + 1006, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(canvas(120))))))
    assertEquals(s.accept(f, reparentBatch).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'session:regr2' AND parent_id = 'canvas:${cid(120)}' " +
      s"AND conversation_id = 'canvas:${cid(120)}'"), 1L)
    assertEquals(s.accept(f, reparentBatch).isRight, true) // EXACT replay
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'session:regr2' AND parent_id = 'canvas:${cid(120)}'"), 1L)
    // NO ownership anywhere: mirror claims are refused; owner/rev stay untouched throughout.
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      "AND owner_id IS NOT NULL"), 0L)
    // batch 6 — ARCHIVE the ANCESTOR: the ENTIRE subtree (outer root, inner canvas, BOTH runs)
    // leaves the window, and resolve + readHistory fail closed at every level.
    val archiveBatch = List(ev("m-regr-arch", canvas(120), T0 + 1007, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(true)))))
    assertEquals(s.accept(f, archiveBatch).isRight, true)
    val archIds = s.window(ana, f, WindowRequest(anchor = None, after = 100)).nodes
      .map(_.id.value).toSet
    assert(!archIds.contains(canvas(120).value) && !archIds.contains(canvas(121).value) &&
      !archIds.contains(session("regr1").value) && !archIds.contains(session("regr2").value),
      s"archived ancestor's subtree leaked: $archIds")
    assertEquals(s.resolve(ana, f, session("regr1")), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, f, session("regr2")), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, f, canvas(121)), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, f, session("regr1"), None, 10).events,
      Nil: List[HistoryEvent])
    assertEquals(s.readHistory(ana, f, canvas(121), None, 10).events,
      Nil: List[HistoryEvent])
    // replay of the archive batch: still hidden, nesting + ownership untouched
    assertEquals(s.accept(f, archiveBatch).isRight, true)
    assertEquals(count(s"SELECT count(*) FROM nodes WHERE forest_id = '${f.value}' " +
      s"AND node_id = 'canvas:${cid(121)}' AND kind = 'Run' " +
      s"AND parent_id = 'canvas:${cid(120)}'"), 1L)
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      "AND owner_id IS NOT NULL"), 0L)
    // batch 7 — RESTORE the ancestor: the whole subtree is visible again with nesting and the
    // status change preserved; resolve works again (every mirror link resolves to the OUTERMOST
    // parentless root's conversation — the claim scope is unchanged).
    assertEquals(s.accept(f, List(ev("m-regr-rest", canvas(120), T0 + 1008, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(false)))))).isRight, true)
    val restIds = s.window(ana, f, WindowRequest(anchor = None, after = 100)).nodes
      .map(_.id.value).toSet
    assert(restIds.contains(canvas(120).value) && restIds.contains(canvas(121).value) &&
      restIds.contains(session("regr1").value) && restIds.contains(session("regr2").value),
      s"restored subtree missing rows: $restIds")
    val restById = s.window(ana, f, WindowRequest(anchor = None, after = 100)).nodes
      .map(n => n.id.value -> n).toMap
    assertEquals(restById(canvas(121).value).parentId, Some(canvas(120)))
    assertEquals(restById(session("regr2").value).parentId, Some(canvas(120)))
    assertEquals(count(s"SELECT count(*) FROM conversations WHERE forest_id = '${f.value}' " +
      s"AND conversation_id = 'canvas:${cid(121)}' AND status = 'Failed'"), 1L)
    val expectedResolved = ResolveResult.Resolved(ConversationId("canvas:" + cid(120)), 0L,
      Ownership.Unowned, ConversationStatus.Growing)
    assertEquals(s.resolve(ana, f, session("regr1")), expectedResolved)
    assertEquals(s.resolve(ana, f, session("regr2")), expectedResolved)
    assertEquals(s.resolve(ana, f, canvas(121)), expectedResolved)
  }
