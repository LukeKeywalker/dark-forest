package darkforest.memory

import darkforest.core.*
import darkforest.core.ingest.*

/**
 * M3 ingest store integration tests for the deterministic reference interpreter
 * (spec `tools/engine/m3-store.md`). Synthetic only. Mirrors the PostgreSQL matrix in
 * `PgIngestSpec`: atomic batches, duplicates/enrichment, the M2 materialization bridge
 * (legacy root, archive/reactivate, out-of-order parent/child, reparent), claim/telemetry
 * invariance, V7 reservation collision + confirm hook, and scoped read hooks.
 *
 * Static-only slot: authored, NOT yet executed.
 */
class MemoryIngestSpec extends munit.FunSuite:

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

  private def store(): MemoryStore = MemoryStore()

  test("accept stores events/nodes/managed; scoped reads agree; unknown scope is fail-closed") {
    val s = store()
    val batch = List(
      createEv("e-create", canvas(1), T0 + 1000, cid(1), "oak"),
      ev("e-act", session("a"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(1)), activity = Some(RunActivity.Thinking)))),
    )
    assertEquals(s.accept(forest, batch).isRight, true)
    assertEquals(s.ingestEvent(forest, EventId("e-create")).map(_.id.value), Some("e-create"))
    assertEquals(s.ingestNode(forest, canvas(1)).map(_.born), Some(T0 + 1000))
    assertEquals(s.ingestNode(forest, session("a")).flatMap(IngestProjection.parentOf),
      Some(canvas(1)))
    // out of scope / new ids answer None
    assertEquals(s.ingestEvent(ForestId("other"), EventId("e-create")), None)
    assertEquals(s.ingestEvent(forest, EventId("nope")), None)
    // an unserviceable forest scope is refused with NOTHING persisted
    assertEquals(s.accept(ForestId("nowhere"), batch), Left(IngestError.UnavailableScope))
  }

  test("invalid batch is atomic: nothing persisted, no head move") {
    val s = store()
    val headBefore = s.head(forest)
    // an actually invalid event: history labels are only meaningful on
    // Step/Activity/Turn/ToolError — a label on `create` is LabelKind.
    val badLabel = ev("e-bad", session("a"), T0, EventKind.Create,
      EventData.fields(FieldsData(), HistoryLabels(activitySummary = Some("x"))))
    val res = s.accept(forest, List(
      createEv("e-ok", canvas(2), T0 + 1, cid(2), "oak"),
      badLabel))
    assert(res.isLeft)
    assertEquals(s.ingestEvent(forest, EventId("e-ok")), None) // phase 1 precedes ALL application
    assertEquals(s.ingestNode(forest, canvas(2)), None)
    assertEquals(s.head(forest), headBefore)
  }

  test("exact duplicate is a true no-op: no second row, no head move") {
    val s = store()
    val batch = List(createEv("e-dup", canvas(3), T0 + 10, cid(3), "oak"))
    assertEquals(s.accept(forest, batch).isRight, true)
    val headAfterFirst = s.head(forest)
    assertEquals(s.accept(forest, batch).isRight, true)
    assertEquals(s.head(forest), headAfterFirst) // duplicate advances nothing
    assertEquals(s.ingestEvent(forest, EventId("e-dup")).isDefined, true)
  }

  test("replay enrichment: one row, source/transcript filled, first labels win, revision bumps") {
    val s = store()
    val first = ev("e-enrich", session("e"), T0 + 5, EventKind.ToolError,
      EventData.fields(FieldsData(), HistoryLabels(activitySummary = Some("first"))),
      transcript = Some(Transcript("a" * 64, "Bash", "", "out", Nil, isCommand = false)))
    assertEquals(s.accept(forest, List(first)).isRight, true)
    assertEquals(s.ingestSourceRevision(forest), 0L)
    val again = ev("e-enrich", session("e"), T0 + 5, EventKind.ToolError,
      EventData.fields(FieldsData(), HistoryLabels(activitySummary = Some("second"),
        toolLabel = Some("Read"))),
      source = Some(SourceRef.Call(CallScope.Tool, "b" * 64, None)),
      transcript = Some(Transcript("a" * 64, "Bash", "in", "out", Nil, isCommand = false)))
    assertEquals(s.accept(forest, List(again)).isRight, true)
    assertEquals(s.ingestSourceRevision(forest), 1L)
    val stored = s.ingestEvent(forest, EventId("e-enrich")).get
    assertEquals(stored.source.isDefined, true)
    assertEquals(stored.transcript.map(_.input), Some("in"))
    // node row untouched by enrichment (no double node effect)
    assertEquals(s.ingestNode(forest, session("e")).map(_.born), Some(T0 + 5))
  }

  test("legacy root materialization: same canonical id in conversations/nodes; rev 0, unowned") {
    val s = store()
    assertEquals(s.accept(forest, List(createEv("e-m2", canvas(4), T0 + 1000, cid(4), "oak")))
      .isRight, true)
    val conv = ConversationId("canvas:" + cid(4))
    assertEquals(s.lookup(ana, conv).map(_.claimRev), Some(0L))
    assertEquals(s.lookup(ana, conv).map(_.ownership), Some(Ownership.Unowned: Ownership))
    assertEquals(s.lookup(rae, conv).isDefined, true)
    // journal: one 'ingest' op for the batch, head advanced once
    assertEquals(s.journal(forest).map(_.op), List("ingest"))
    assertEquals(s.head(forest), 1L)
    // visible in the authorized window (newest root: birth millis dominate the seed fixture)
    val page = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assert(page.nodes.exists(_.id == NodeId("canvas:" + cid(4))))
    // maple workspace stays unauthorized: an unmapped workspace never materializes
    assertEquals(s.accept(forest, List(createEv("e-maple", canvas(5), T0 + 900, cid(5), "/synthetic/pine")))
      .isRight, true)
    assertEquals(s.lookup(ana, ConversationId("canvas:" + cid(5))), None)
    // but the event/node rows ARE safely stored
    assertEquals(s.ingestEvent(forest, EventId("e-maple")).isDefined, true)
  }

  test("archive hides window/history/resolve; reactivate preserves owner and revision") {
    val s = store()
    val root = canvas(6)
    val conv = ConversationId("canvas:" + cid(6))
    // state=failed so the M1 Failed-only eligibility makes the claim observable
    assertEquals(s.accept(forest, List(
      ev("e-a", root, T0 + 1000, EventKind.Create, EventData.fields(FieldsData(
        conversation = Some(cid(6)),
        metadata = Map(MetadataField.Workspace -> "oak"),
        state = Some(RunState.Failed)))),
      ev("e-attach", session("h"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(root)))))).isRight, true)
    // claim first so the rev/owner invariance is observable across the archive cycle
    assertEquals(s.submit(Command(forest, ana, CommandId("c-claim"), conv, Intent.Claim(0))).reply,
      Reply.Claimed(1))
    // archive
    assertEquals(s.accept(forest, List(ev("e-arch", root, T0 + 1100, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(true)))))).isRight, true)
    assertEquals(s.ingestManaged(forest, ConversationId(cid(6))).map(_.action),
      Some(ManagedAction.Archive))
    val pageHidden = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assert(!pageHidden.nodes.exists(_.id == root))
    assertEquals(s.resolve(ana, forest, session("h")), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, root, None, 10).events, Nil)
    // reactivate (later clock wins)
    assertEquals(s.accept(forest, List(ev("e-react", root, T0 + 1110, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(false)))))).isRight, true)
    val pageBack = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assert(pageBack.nodes.exists(_.id == root))
    // owner and revision survived the whole cycle untouched by telemetry
    assertEquals(s.lookup(ana, conv).map(_.claimRev), Some(1L))
    assertEquals(s.lookup(ana, conv).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
  }

  test("out-of-order child/parent: a late parent link projects the stored child under the root") {
    val s = store()
    assertEquals(s.accept(forest, List(
      createEv("e-root", canvas(7), T0 + 1000, cid(7), "oak"),
      ev("e-child", session("late"), T0 + 500, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(7)), state = Some(RunState.Running))))),
      ).isRight, true)
    // child projects in the SAME batch (parent already stored)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == session("late")))
    // a child arriving BEFORE any parent link stays stored-only until resolvable
    assertEquals(s.accept(forest, List(ev("e-orphan", session("orphan"), T0 + 600,
      EventKind.Activity, EventData.fields(FieldsData(state = Some(RunState.Running))))))
      .isRight, true)
    assertEquals(s.ingestNode(forest, session("orphan")).isDefined, true)
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == session("orphan")))
    // now the parent link arrives: the orphan projects under the root (late arrival)
    assertEquals(s.accept(forest, List(ev("e-link", session("orphan"), T0 + 700,
      EventKind.Activity, EventData.fields(FieldsData(parent = Some(canvas(7)))))))
      .isRight, true)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == session("orphan")))
    // and its earlier event is backfilled into readable history (no duplicates on re-delivery)
    val hist = s.readHistory(ana, forest, session("orphan"), None, 50).events
    assert(hist.exists(_.kind == "activity"))
  }

  test("reparent moves the run between canvas roots; old and new membership both refresh") {
    val s = store()
    assertEquals(s.accept(forest, List(
      createEv("e-r1", canvas(8), T0 + 1000, cid(8), "oak"),
      createEv("e-r2", canvas(9), T0 + 1001, cid(9), "oak"),
      ev("e-move", session("mover"), T0 + 1002, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(8))))))).isRight, true)
    val before = s.resolve(ana, forest, session("mover"))
    assertEquals(before, ResolveResult.Resolved(ConversationId("canvas:" + cid(8)), 0L,
      Ownership.Unowned, ConversationStatus.Growing))
    // a LATER winning parent claim reparents the run to the second root
    assertEquals(s.accept(forest, List(ev("e-reparent", session("mover"), T0 + 2000,
      EventKind.Activity, EventData.fields(FieldsData(parent = Some(canvas(9)))))))
      .isRight, true)
    val after = s.resolve(ana, forest, session("mover"))
    assertEquals(after, ResolveResult.Resolved(ConversationId("canvas:" + cid(9)), 0L,
      Ownership.Unowned, ConversationStatus.Growing))
  }

  test("telemetry never touches claim state, receipts or command audit") {
    val s = store()
    val target = SyntheticSeed.targetConv
    val auditBefore = s.audit(forest).length
    val receiptBefore = s.receipt(ana, CommandId("r-none")).isDefined
    assertEquals(s.submit(Command(forest, ana, CommandId("c-t"), target, Intent.Claim(7))).reply,
      Reply.Claimed(8))
    val revBefore = s.lookup(ana, target).map(_.claimRev)
    // unrelated telemetry on a DIFFERENT conversation must not move the target's rev
    assertEquals(s.accept(forest, List(
      createEv("e-tel", canvas(10), T0 + 1000, cid(10), "oak"),
      ev("e-tel2", session("t"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(10))))))).isRight, true)
    assertEquals(s.lookup(ana, target).map(_.claimRev), revBefore)
    assertEquals(s.audit(forest).length, auditBefore + 1) // only the claim command audited
    assertEquals(s.receipt(ana, CommandId("r-none")).isDefined, receiptBefore)
    // no receipt was created by the ingest itself
    assertEquals(s.journal(forest).count(_.op == "ingest"), 1)
  }

  test("parent cycle is refused atomically (whole batch rolls back)") {
    val s = store()
    assertEquals(s.accept(forest, List(
      ev("e-x", session("x"), T0 + 1, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(session("y"))))),
      ev("e-y", session("y"), T0 + 2, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(session("x"))))))),
      Left(IngestError.ParentCycle(1, EventId("e-y"), session("y"))))
    assertEquals(s.ingestEvent(forest, EventId("e-x")), None)
    assertEquals(s.ingestNode(forest, session("x")), None)
    assertEquals(s.head(forest), 0L)
  }

  test("V7 reservation: staged observer events never materialize; confirm projects them with the decision-2 auto-claim") {
    val s = store()
    val uuid = cid(11)
    val plant = s.plant(
      Plant(forest, ana, CommandId("plant-11"), SyntheticSeed.oak, "scout"),
      uuid, T0.toLong * 1000L)
    assertEquals(plant.view.map(_.phase), Some(CreationPhase.Pending))
    // observer events against the reserved canvas id: stored, staged, NEVER public
    assertEquals(s.accept(forest, List(
      createEv("e-pending", canvas(11), T0 + 1000, uuid, "oak"),
      ev("e-pending-child", session("pc"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(11))))))).isRight, true)
    assertEquals(s.ingestEvent(forest, EventId("e-pending")).isDefined, true)
    assertEquals(s.lookup(ana, ConversationId("canvas:" + uuid)), None) // no conversations row
    // the journal hint NEVER discloses a pending reservation's canvas conversation
    assertEquals(s.journal(forest).map(_.conversationId), List(ConversationId("")))
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == canvas(11)))
    // confirmation projects the staged data WITHOUT a second head advance beyond create; the
    // decision-2 auto-claim birth (rev 1, owned by the ORIGINAL requester) stands through it
    assertEquals(s.takeWork(forest, 10, T0.toLong * 1000L + 1000L).map(_.uuid), List(uuid))
    val headBeforeSettle = s.head(forest)
    val settled = s.settle(forest, uuid, 1L, SettleOutcome.Confirmed, T0.toLong * 1000L + 5000L)
    assertEquals(settled, SettleReply.Settled(CreationPhase.Confirmed))
    val conv = ConversationId("canvas:" + uuid)
    assertEquals(s.lookup(ana, conv).map(_.claimRev), Some(CreationAutoClaim.ClaimedRev))
    assertEquals(s.lookup(ana, conv).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    // staged child + root history are projected; the ONLY journal rows are the ingest batch
    // marker and the single 'create' (no second head for the staged projection); the create
    // row carries the 0 -> 1 auto-claim and owner_after the creator
    assertEquals(s.journal(forest).map(_.op), List("ingest", "create"))
    val createRow = s.journal(forest).find(_.op == "create").get
    assertEquals(createRow.revBefore, CreationAutoClaim.BaselineRev)
    assertEquals(createRow.revAfter, CreationAutoClaim.ClaimedRev)
    assertEquals(createRow.ownerAfter, Some(ana))
    assertEquals(s.head(forest), headBeforeSettle + 1L)
    assert(s.readHistory(ana, forest, canvas(11), None, 50).events.nonEmpty)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 100))
      .nodes.exists(_.id == session("pc")))
    // a LATE observer batch after confirmation merges normally (identical outcome, no dupes)
    assertEquals(s.accept(forest, List(ev("e-late", session("pc"), T0 + 1002,
      EventKind.Activity, EventData.fields(FieldsData(state = Some(RunState.Waiting))))))
      .isRight, true)
    assertEquals(s.ingestEvent(forest, EventId("e-pending")).isDefined, true)
    // telemetry still never claims: the decision-2 auto-claim (rev 1, owner ana) is preserved
    assertEquals(s.lookup(ana, conv).map(_.claimRev), Some(CreationAutoClaim.ClaimedRev))
    assertEquals(s.lookup(ana, conv).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
  }

  test("unrelated seed rows are untouched by ingest") {
    val s = store()
    val targetRevBefore = s.lookup(ana, SyntheticSeed.targetConv).map(_.claimRev)
    val nodesBefore = s.window(ana, forest, WindowRequest(anchor = None, after = 500)).nodes.length
    assertEquals(s.accept(forest, List(createEv("e-un", canvas(12), T0 + 1000, cid(12), "oak")))
      .isRight, true)
    assertEquals(s.lookup(ana, SyntheticSeed.targetConv).map(_.claimRev), targetRevBefore)
    // the window grew by exactly the one new root
    val nodesAfter = s.window(ana, forest, WindowRequest(anchor = None, after = 500)).nodes.length
    assertEquals(nodesAfter, nodesBefore + 1)
  }

  test("trusted materialized legacy eligibility: a Growing legacy root is claimable; a broken source fails closed") {
    val s = store()
    val root = canvas(20)
    val conv = ConversationId("canvas:" + cid(20))
    assertEquals(s.accept(forest, List(createEv("e-leg", root, T0 + 1000, cid(20), "oak")))
      .isRight, true)
    // NO state clock: M1 eligibility is Failed-only, yet the VALIDATED legacy source (canonical
    // uuid + matching conversation clock + registered workspace equal to the row's) makes the
    // canvas eligible INDEPENDENT of telemetry status
    assertEquals(s.submit(Command(forest, ana, CommandId("c-leg"), conv, Intent.Claim(0))).reply,
      Reply.Claimed(1))
    // broken winning facts (workspace changed away to an UNMAPPED value): fail closed — the root
    // is HIDDEN, the OLD workspace is preserved, owner/rev survive, the claim path refuses
    assertEquals(s.accept(forest, List(ev("e-away", root, T0 + 1100, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "pine"))))))
      .isRight, true)
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == root))
    assertEquals(s.resolve(ana, forest, root), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.submit(Command(forest, ana, CommandId("c-leg2"), conv, Intent.Claim(0))).reply,
      Reply.Unavailable: Reply) // hidden -> Unauthorized
    assertEquals(s.lookup(ana, conv), None) // hidden => invisible (fail closed); owner/rev
    // preservation is observable only AFTER restore — lookup filters hidden by M2 design
    // matching registered facts restored: visible again, owner/rev still preserved
    assertEquals(s.accept(forest, List(ev("e-back", root, T0 + 1200, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "oak"))))))
      .isRight, true)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == root))
    assertEquals(s.lookup(ana, conv).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    assertEquals(s.lookup(ana, conv).map(_.claimRev), Some(1L)) // rev preserved across hide/restore
    // prefix-only canvas ids are NEVER eligible/materialized (no prefix-only trust)
    val prefixOnly = NodeId("canvas:not-a-uuid")
    assertEquals(s.accept(forest, List(ev("e-prefix", prefixOnly, T0 + 1300, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "oak"))))))
      .isRight, true)
    assertEquals(s.lookup(ana, ConversationId("canvas:not-a-uuid")), None)
    assertEquals(s.submit(Command(forest, ana, CommandId("c-prefix"),
      ConversationId("canvas:not-a-uuid"), Intent.Claim(0))).reply, Reply.Unavailable: Reply)
  }

  test("plant collision covers staged ingest state (history-only included): rejected pre-reservation") {
    val s = store()
    // uuid A: HISTORY-ONLY diagnostic event on canvas:<uuid> — no record, no conversation
    assertEquals(s.accept(forest, List(ev("e-hist", canvas(21), T0,
      EventKind.Diagnostic, EventData.DiagnosticFailureOnly(FailureCode.Connection.text))))
      .isRight, true)
    assertEquals(s.lookup(ana, ConversationId("canvas:" + cid(21))), None) // never materialized
    intercept[CreationUuidConflict](s.plant(
      Plant(forest, ana, CommandId("plant-21"), SyntheticSeed.oak, "scout"), cid(21), 0L))
    // uuid B: staged node record only (an unmapped ws keeps it stored-only)
    assertEquals(s.accept(forest, List(
      createEv("e-b", canvas(22), T0 + 1, cid(22), "/synthetic/pine"))).isRight, true)
    intercept[CreationUuidConflict](s.plant(
      Plant(forest, ana, CommandId("plant-22"), SyntheticSeed.oak, "scout"), cid(22), 0L))
    // uuid C: managed record (archive) on a canvas — also taken
    assertEquals(s.accept(forest, List(
      createEv("e-c", canvas(23), T0 + 2, cid(23), "/synthetic/pine"),
      ev("e-c-arch", canvas(23), T0 + 3, EventKind.Metadata,
        EventData.fields(FieldsData(archived = Some(true)))))).isRight, true)
    intercept[CreationUuidConflict](s.plant(
      Plant(forest, ana, CommandId("plant-23"), SyntheticSeed.oak, "scout"), cid(23), 0L))
    // grants/owner preserved: no creations/refusal rows leaked from the rejected attempts, and
    // the SAME actor can still plant an untouched uuid
    assertEquals(s.audit(forest).count(_.outcomeKind == CreationAudit.Refused), 0)
    val ok = s.plant(Plant(forest, ana, CommandId("plant-24"), SyntheticSeed.oak, "scout"),
      cid(24), 0L)
    assertEquals(ok.view.map(_.phase), Some(CreationPhase.Pending))
  }

  test("descendant closure: children staged BEFORE parent/root project when the root arrives late") {
    val s = store()
    // batch 1: a child whose parent is NOT yet stored — stored-only
    assertEquals(s.accept(forest, List(ev("e-c1", session("c1"), T0 + 100, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(session("p1"))))))).isRight, true)
    // batch 2: a DESCENDANT of that child — also unresolvable
    assertEquals(s.accept(forest, List(ev("e-c2", session("c2"), T0 + 110, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(session("c1"))))))).isRight, true)
    // batch 3: the INTERMEDIATE parent + the ROOT arrive (root touched ONLY here; c1/c2 are
    // NOT touched — the affected-descendant closure must re-evaluate them)
    assertEquals(s.accept(forest, List(
      ev("e-p1", session("p1"), T0 + 150, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(25))))),
      createEv("e-root25", canvas(25), T0 + 200, cid(25), "oak"))).isRight, true)
    val page = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assert(page.nodes.exists(_.id == session("p1")))
    assert(page.nodes.exists(_.id == session("c1")),
      "an untouched staged child must project via the closure")
    assert(page.nodes.exists(_.id == session("c2")),
      "an untouched staged descendant must project via the closure")
    assertEquals(s.resolve(ana, forest, session("c2")),
      ResolveResult.Resolved(ConversationId("canvas:" + cid(25)), 0L, Ownership.Unowned,
        ConversationStatus.Growing))
    // the early child's history was backfilled (stable order) and is readable
    assert(s.readHistory(ana, forest, session("c1"), None, 50).events.exists(_.kind == "activity"))
  }

  test("a LATE ROOT arriving ALONE pulls its pre-staged children into the closure (R2)") {
    val s = store()
    // batch 1: a child + grandchild staged with parent links to a root that is NOT stored yet
    assertEquals(s.accept(forest, List(
      ev("e-lc1", session("lc1"), T0 + 100, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(33))))),
      ev("e-lc2", session("lc2"), T0 + 110, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(session("lc1"))))))).isRight, true)
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == session("lc1")))
    // batch 2: the ROOT arrives ALONE (no intermediate event). The closure is seeded from ALL
    // touched nodes — canvas roots INCLUDED — so the pre-staged children are re-evaluated and
    // project (R2 fix: a run-only seed used to skip them).
    assertEquals(s.accept(forest, List(createEv("e-lroot", canvas(33), T0 + 200, cid(33), "oak")))
      .isRight, true)
    val page = s.window(ana, forest, WindowRequest(anchor = None, after = 500))
    assert(page.nodes.exists(_.id == session("lc1")))
    assert(page.nodes.exists(_.id == session("lc2")))
    assertEquals(s.resolve(ana, forest, session("lc2")),
      ResolveResult.Resolved(ConversationId("canvas:" + cid(33)), 0L, Ownership.Unowned,
        ConversationStatus.Growing))
    assert(s.readHistory(ana, forest, session("lc1"), None, 50).events.exists(_.kind == "activity"))
  }

  test("FOREIGN canvas root: write NOTHING for the root or its descendants (R2)") {
    // a canvas root already owned by ANOTHER forest (global ids are forest-scoped)
    val foreignRoot = canvas(35)
    val foreignNode = TreeNode(
      id = foreignRoot, forestId = ForestId("other-forest"), workspaceId = SyntheticSeed.oak,
      conversationId = ConversationId("canvas:" + cid(35)), kind = NodeKind.Root,
      parentId = None, status = ConversationStatus.Growing, archived = false, hidden = false,
      birth = 0L, severity = 0L)
    val s = MemoryStore(initialNodes = SyntheticForest.nodes :+ foreignNode)
    // our run chains to the foreign root — twice, in separate batches
    assertEquals(s.accept(forest, List(ev("e-fo1", session("fo"), T0 + 100, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(foreignRoot)))))).isRight, true)
    // NOTHING is written: no conversation, no run row, no exposure, no claimability
    assertEquals(s.lookup(ana, ConversationId("canvas:" + cid(35))), None)
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == session("fo")))
    assertEquals(s.resolve(ana, forest, session("fo")), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, session("fo"), None, 50).events, Nil)
    assertEquals(s.submit(Command(forest, ana, CommandId("c-fo"),
      ConversationId("canvas:" + cid(35)), Intent.Claim(0))).reply, Reply.Unavailable: Reply)
    // a LATER batch touching the run still writes nothing for it or the foreign root
    assertEquals(s.accept(forest, List(ev("e-fo2", session("fo"), T0 + 200, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(foreignRoot)))))).isRight, true)
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == session("fo")))
    // (the FOREIGN nodes row itself is never written by any of the above paths — the run pass
    // returns before any statement for a Foreign root)
  }

  test("authoritative workspace change oak->maple->oak: hide the OLD scope, descendants hide too (R2)") {
    val s = store()
    val root = canvas(34)
    val conv = ConversationId("canvas:" + cid(34))
    assertEquals(s.accept(forest, List(
      createEv("e-wm0", root, T0 + 1000, cid(34), "oak"),
      ev("e-wm1", session("wm"), T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(root)))))).isRight, true)
    assertEquals(s.submit(Command(forest, ana, CommandId("c-wm"), conv, Intent.Claim(0))).reply,
      Reply.Claimed(1))
    // the workspace changes to ANOTHER REGISTERED workspace (maple): fail closed — the OLD scope
    // is hidden, the old workspace row + owner/rev are preserved, and descendants hide too
    assertEquals(s.accept(forest, List(ev("e-wm2", root, T0 + 1100, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "maple")))))
      ).isRight, true)
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == root))
    assert(!s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == session("wm")), "hidden descendants must not leak via the window")
    assertEquals(s.resolve(ana, forest, session("wm")), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, session("wm"), None, 50).events, Nil)
    assertEquals(s.lookup(ana, conv), None) // hidden => invisible (fail closed); the old scope,
    // owner and rev are preserved but observable only AFTER restore (lookup filters hidden)
    // mismatched registration is NEVER claimable while hidden
    assertEquals(s.submit(Command(forest, ana, CommandId("c-wm2"), conv, Intent.Claim(0))).reply,
      Reply.Unavailable: Reply)
    // restored to the SAME registered workspace: visible again; owner/rev/workspace preserved
    assertEquals(s.accept(forest, List(ev("e-wm3", root, T0 + 1200, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Workspace -> "oak")))))
      ).isRight, true)
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == root))
    assert(s.window(ana, forest, WindowRequest(anchor = None, after = 500))
      .nodes.exists(_.id == session("wm")))
    assertEquals(s.lookup(ana, conv).map(_.claimRev), Some(1L))
    assertEquals(s.lookup(ana, conv).map(_.workspaceId), Some(SyntheticSeed.oak: WorkspaceId))
    assertEquals(s.lookup(ana, conv).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
  }

  test("deep reparent between roots, detach and recovery: stale descendants unproject, later restore") {
    val s = store()
    assertEquals(s.accept(forest, List(
      createEv("e-r1", canvas(26), T0 + 1000, cid(26), "oak"),
      createEv("e-r2", canvas(27), T0 + 1001, cid(27), "oak"),
      ev("e-r", session("deep"), T0 + 1002, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(26))))),
      ev("e-rc", session("deepchild"), T0 + 1003, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(session("deep"))))))).isRight, true)
    def resolvedUnder(convId: String): Boolean =
      s.resolve(ana, forest, session("deep")) ==
        ResolveResult.Resolved(ConversationId(convId), 0L, Ownership.Unowned,
          ConversationStatus.Growing)
    assert(resolvedUnder("canvas:" + cid(26)))
    // deep reparent between the two roots: the run AND its staged child move together
    assertEquals(s.accept(forest, List(ev("e-rep", session("deep"), T0 + 2000, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(canvas(27))))))).isRight, true)
    assert(resolvedUnder("canvas:" + cid(27)))
    assertEquals(s.resolve(ana, forest, session("deepchild")),
      ResolveResult.Resolved(ConversationId("canvas:" + cid(27)), 0L, Ownership.Unowned,
        ConversationStatus.Growing))
    // detach to a MISSING parent: run + descendant unproject SAFELY (staged rows remain)
    assertEquals(s.accept(forest, List(ev("e-detach", session("deep"), T0 + 3000,
      EventKind.Activity, EventData.fields(FieldsData(parent = Some(session("ghost")))))))
      .isRight, true)
    val page = s.window(ana, forest, WindowRequest(anchor = None, after = 500))
    assert(!page.nodes.exists(_.id == session("deep")))
    assert(!page.nodes.exists(_.id == session("deepchild")))
    assert(s.ingestNode(forest, session("deep")).isDefined) // still staged
    // recovery: a valid parent arrives later — both restore WITH backfilled history
    assertEquals(s.accept(forest, List(ev("e-rec", session("deep"), T0 + 4000, EventKind.Activity,
      EventData.fields(FieldsData(parent = Some(canvas(27))))))).isRight, true)
    assert(resolvedUnder("canvas:" + cid(27)))
    assert(s.readHistory(ana, forest, session("deep"), None, 50).events.nonEmpty)
    assert(s.readHistory(ana, forest, session("deepchild"), None, 50).events.nonEmpty)
  }

  test("nested canvas roots stay independent projections; source parent clocks stay staged") {
    val s = store()
    assertEquals(s.accept(forest, List(
      createEv("e-n1", canvas(30), T0 + 1000, cid(30), "oak"),
      ev("e-n2", canvas(31), T0 + 1001, EventKind.Create, EventData.fields(FieldsData(
        parent = Some(canvas(30)),
        conversation = Some(cid(31)),
        metadata = Map(MetadataField.Workspace -> "oak")))),
      ev("e-nrun", session("nr"), T0 + 1002, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(31))))))).isRight, true)
    val page = s.window(ana, forest, WindowRequest(anchor = None, after = 500))
    assert(page.nodes.exists(_.id == canvas(30)))
    assert(page.nodes.exists(_.id == canvas(31)))
    // the INNER root projects with NO parent (an independent projection); the source parent
    // clock stays in the staged ingest tables
    assertEquals(s.ingestNode(forest, canvas(31)).flatMap(IngestProjection.parentOf),
      Some(canvas(30)))
    // the run resolves to the NEAREST canvas root (31), not the outer one
    assertEquals(s.resolve(ana, forest, session("nr")),
      ResolveResult.Resolved(ConversationId("canvas:" + cid(31)), 0L, Ownership.Unowned,
        ConversationStatus.Growing))
  }

  test("history-only events never create nodes; enrichment dedups one row per event") {
    val s = store()
    val root = canvas(32)
    val run = session("hist")
    assertEquals(s.accept(forest, List(
      createEv("e-h0", root, T0 + 1000, cid(32), "oak"),
      ev("e-h1", run, T0 + 1001, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(root)))))).isRight, true)
    val nodesBefore = s.window(ana, forest, WindowRequest(anchor = None, after = 500)).nodes.length
    // a HISTORY-ONLY step event on the projected run (needs a source) — no new node ever
    assertEquals(s.accept(forest, List(ev("e-h2", run, T0 + 1002, EventKind.Step,
      EventData.Step(StepKind.UserMessage, HistoryLabels()),
      source = Some(SourceRef.Call(CallScope.Tool, "a" * 64, None))))).isRight, true)
    assertEquals(s.window(ana, forest, WindowRequest(anchor = None, after = 500)).nodes.length,
      nodesBefore)
    // enrichment of the same event: still ONE row per event (no duplicate), stable order
    assertEquals(s.accept(forest, List(ev("e-h2", run, T0 + 1002, EventKind.Step,
      EventData.Step(StepKind.UserMessage, HistoryLabels(activitySummary = Some("later"))),
      source = Some(SourceRef.Call(CallScope.Tool, "a" * 64, None))))).isRight, true)
    val hist = s.readHistory(ana, forest, run, None, 50).events
    assertEquals(hist.count(_.kind == "step"), 1)
    assert(hist.nonEmpty)
  }