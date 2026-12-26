package darkforest.memory

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.screen.m4.M4Filters

/**
 * M4-G2 two-store rich-history + window RunInfo enrichment tests for the deterministic
 * reference interpreter (spec `tools/engine/m4-history.md` §6). Synthetic only; mirrors the
 * PostgreSQL matrix in `PgRichHistorySpec`. Covers: the rich page for materialized ingest
 * nodes (derived opaque seqs, millis source times, newest-first source clocks, safe public
 * fields, join material), the UNCHANGED plain readHistory fallback for M1/M2 seed nodes,
 * authorization denial, bounded keyset paging, and window enrichment gating (view present +
 * non-Aggregate detail; registered workspaces; no-ingest roots; frozen trusted clock).
 *
 * Static-only slot: authored, NOT yet executed.
 */
class MemoryRichHistorySpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val T0 = 1700000000.0

  private def cid(n: Int): String = f"00000000-0000-0000-0000-${n}%012d"
  private def canvas(n: Int): NodeId = NodeId("canvas:" + cid(n))
  /** Synthetic 64-char hex digest — the §3 join-key shape (outcome_id/tool_event_id/call/related). */
  private def dg(c: Char): String = List.fill(64)(c).mkString
  private def session(name: String): NodeId = NodeId(s"session:$name")

  private def ev(
      id: String,
      node: NodeId,
      t: Double,
      kind: EventKind,
      data: EventData): IngestEvent =
    IngestEvent(EventId(id), node, t, kind, data)

  private def createEv(id: String, node: NodeId, t: Double, uuid: String, ws: String): IngestEvent =
    ev(id, node, t, EventKind.Create, EventData.fields(FieldsData(
      conversation = Some(uuid),
      metadata = Map(MetadataField.Workspace -> ws))))

  // M4-G3: the RAW producer workspace alias on purpose — the materialized row must carry the
  // ACTUAL registered workspace (`oak`), never this raw producer string.
  private val rawWorkspaceAlias = "/synthetic/oak"

  private def store(): MemoryStore = MemoryStore()

  /** The canonical synthetic ingest fixture: a canvas root plus one session run with a
   *  failed outcome, a specific diagnostic, a wait timing and a coordination row, plus
   *  heartbeat/usage rows that must NEVER surface. */
  private def ingestFixture(): MemoryStore =
    val s = store()
    val batch = List(
      createEv("e-create", canvas(1), T0 + 10, cid(1), rawWorkspaceAlias),
      ev("e-crun", canvas(1), T0 + 12, EventKind.Turn,
        EventData.fields(FieldsData(state = Some(RunState.Running)))),
      ev("e-turn", session("a"), T0 + 11, EventKind.Turn,
        EventData.fields(FieldsData(parent = Some(canvas(1)), state = Some(RunState.Running)))),
      ev("e-act", session("a"), T0 + 12, EventKind.Activity,
        EventData.fields(FieldsData(activity = Some(RunActivity.Tool)))),
      ev(dg('a'), session("a"), T0 + 13, EventKind.Outcome,
        EventData.fields(FieldsData(state = Some(RunState.Failed)))),
      ev("e-diag", session("a"), T0 + 14, EventKind.Diagnostic,
        EventData.DiagnosticDetail(FailureCode.RateLimit, FailureCode.RateLimit.text, dg('a'), None)),
      ev("e-wait", session("a"), T0 + 15, EventKind.WaitTiming,
        EventData.WaitTiming(dg('c'), dg('b'), start = true, timeoutMs = Some(30000L))),
      ev(dg('b'), session("a"), T0 + 16, EventKind.Coordination,
        EventData.Coordination(CoordOperation.Wait, "target-x", CoordPhase.InProgress)),
      ev("e-hb", session("a"), T0 + 17, EventKind.Heartbeat,
        EventData.fields(FieldsData(contact = Some(T0 + 17)))),
      ev("e-use", session("a"), T0 + 18, EventKind.Usage,
        EventData.fields(FieldsData(input = Some(1.0), output = Some(2.0)))),
    )
    assert(s.accept(forest, batch).isRight)
    s

  // ------------------------------------------------------------------ rich history

  test("rich history serves materialized ingest nodes: safe rows, joins, no join-only kinds") {
    val s = ingestFixture()
    val page = s.readRichHistory(ana, forest, session("a"), None, 10)
    val kinds = page.events.map(_.kind)
    // Join-only kinds NEVER emit; the emitted rows are the run's public history.
    assert(!kinds.contains("heartbeat"), kinds.toString)
    assert(!kinds.contains("usage"), kinds.toString)
    assert(!kinds.contains("diagnostic"), kinds.toString)
    assert(!kinds.contains("tool diagnostic"), kinds.toString)
    assert(!kinds.contains("wait timing"), kinds.toString)
    assert(kinds.contains("turn") && kinds.contains("activity") &&
      kinds.contains("outcome") && kinds.contains("coordination"), kinds.toString)
    // Newest first by source clock (millis), deterministic seq tie-break.
    val times = page.events.map(_.sourceTime)
    assertEquals(times, times.sortBy(-_))
    // Derived opaque seqs: positive decimals, strictly ordered within equal times.
    assert(page.events.forall(e => e.seq > 0L))
    // The failed outcome carries the joined provider reason; the coordination row the
    // joined wait timeout — and NO digest/target/free text anywhere.
    val outcome = page.events.find(_.kind == "outcome").get
    assert(outcome.data.contains("\"failure_code\":\"rate_limit\""), outcome.data)
    assert(outcome.data.contains("rate-limited"), outcome.data)
    val coord = page.events.find(_.kind == "coordination").get
    assert(coord.data.contains("\"timeout_ms\":30000"), coord.data)
    assert(!coord.data.contains("target-x"), coord.data)
    assert(!coord.data.contains(dg('c')), coord.data)
    assert(page.events.forall(e => !e.data.contains(dg('a')) && !e.data.contains(dg('b'))))
    assertEquals(page.hasMore, false)
    assertEquals(page.nextCursor, None)
  }

  test("rich history pages by a scoped keyset cursor without duplicates or gaps") {
    val s = ingestFixture()
    val first = s.readRichHistory(ana, forest, session("a"), None, 2)
    assert(first.hasMore)
    val cursor = first.nextCursor.getOrElse(fail("expected a next cursor"))
    val second = s.readRichHistory(ana, forest, session("a"), Some(cursor), 2)
    val firstSeqs = first.events.map(_.seq).toSet
    val secondSeqs = second.events.map(_.seq).toSet
    assertEquals(firstSeqs.intersect(secondSeqs).size, 0) // no duplicates across pages
    val all = first.events.map(_.sourceTime) ++ second.events.map(_.sourceTime)
    assertEquals(all, all.sortBy(-_)) // merged newest-first
    // The cursor scope binds forest+node+limit: a different limit is a scope mismatch.
    intercept[CursorScopeMismatch] {
      s.readRichHistory(ana, forest, session("a"), Some(cursor), 3)
    }
    // A foreign node id is a scope mismatch too.
    intercept[CursorScopeMismatch] {
      s.readRichHistory(ana, forest, session("b"), Some(cursor), 2)
    }
  }

  test("rich history falls back to the unchanged plain page for M1/M2 seed nodes") {
    val s = ingestFixture()
    val seedNode = SyntheticForest.nodeA // no ingest state at all
    val plain = s.readHistory(ana, forest, seedNode, None, 10)
    val rich = s.readRichHistory(ana, forest, seedNode, None, 10)
    assertEquals(rich.events.map(_.seq), plain.events.map(_.seq))
    assertEquals(rich.events.map(_.data), plain.events.map(_.data))
    assertEquals(rich.hasMore, plain.hasMore)
    assertEquals(rich.nextCursor.map(_.value), plain.nextCursor.map(_.value))
  }

  test("rich history denies exactly like readHistory: unknown, foreign and hidden nodes") {
    val s = ingestFixture()
    // Unknown node: empty page (same shape as readHistory denial).
    val unknown = s.readRichHistory(ana, forest, session("never-ingested"), None, 5)
    assertEquals(unknown.events, Nil)
    assertEquals(unknown.hasMore, false)
    assertEquals(unknown.nextCursor, None)
    // Hidden seed conversation node: empty page.
    val hidden = s.readRichHistory(ana, forest, SyntheticForest.nodeSecret, None, 5)
    assertEquals(hidden.events, Nil)
    // Foreign-forest scope: empty page (never foreign data).
    val foreign = s.readRichHistory(ana, ForestId("nowhere"), session("a"), None, 5)
    assertEquals(foreign.events, Nil)
  }

  // ------------------------------------------------------------------ window enrichment

  test("window fills info only with a view and a non-Aggregate detail, same snapshot") {
    val s = ingestFixture()
    val frozen = T0 + 100000.0 // trusted injected clock (never client-supplied)
    val withView = s.window(ana, forest, WindowRequest(
      anchor = None, after = 20, view = Some(M4Filters.State()), nowSeconds = Some(frozen)))
    assert(withView.nodes.nonEmpty)
    assert(withView.nodes.forall(_.info.isDefined))
    // Aggregate detail: enrichment NEVER runs.
    val aggregate = s.window(ana, forest, WindowRequest(
      anchor = None, after = 20, detail = WindowDetail.Aggregate,
      view = Some(M4Filters.State()), nowSeconds = Some(frozen)))
    assert(aggregate.nodes.forall(_.info.isEmpty))
    // No view: enrichment NEVER runs (byte-identical M2 page shape otherwise).
    val noView = s.window(ana, forest, WindowRequest(anchor = None, after = 20, nowSeconds = Some(frozen)))
    assert(noView.nodes.forall(_.info.isEmpty))
    // windowWithCoverage enriches through the SAME default delegation (memory).
    val covered = s.windowWithCoverage(ana, forest, WindowRequest(
      anchor = None, after = 20, view = Some(M4Filters.State()), nowSeconds = Some(frozen)), 0L)
    assert(covered.nodes.forall(_.info.isDefined))
  }

  test("enriched info carries the ACTUAL registered workspace, ingest states and seed rows") {
    val s = ingestFixture()
    val frozen = T0 + 100000.0
    val page = s.window(ana, forest, WindowRequest(
      anchor = None, after = 20, view = Some(M4Filters.State()), nowSeconds = Some(frozen)))
    val byId = page.nodes.map(n => n.id -> n.info.get).toMap
    // The ingest canvas root: the REGISTERED workspace (never the raw producer alias).
    val rootInfo = byId.get(canvas(1)).getOrElse(fail("canvas root missing from page"))
    assertEquals(rootInfo.workspace, "oak")
    assertEquals(rootInfo.state, "running")
    assertEquals(rootInfo.badge, "stale")
    // The ingest session RUN CHILD: the authorized registered workspace too (M4-G3), and
    // the failed marker wins -> confirmed error.
    val runInfo = byId.get(session("a")).getOrElse(fail("session node missing from page"))
    assertEquals(runInfo.workspace, "oak")
    assertEquals(runInfo.state, "failed")
    assertEquals(runInfo.badge, "confirmed error")
    // A no-ingest seed ROOT derives its status accurately (M4-G3): n-oak-a is Failed.
    val seedInfo = byId.get(SyntheticForest.nodeA).getOrElse(fail("seed root missing from page"))
    assertEquals(seedInfo.workspace, "oak")
    assertEquals(seedInfo.state, "failed")
    assertEquals(seedInfo.badge, "confirmed error")
    assertEquals(seedInfo.activity, None)
    // A Settled no-ingest seed root mirrors `finished`.
    val oldInfo = byId.get(SyntheticForest.nodeOld).getOrElse(fail("settled seed root missing"))
    assertEquals(oldInfo.state, "finished")
    assertEquals(oldInfo.badge, "")
  }

  test("the frozen trusted clock keeps badges deterministic across repeated sweeps") {
    val s = ingestFixture()
    def sweep(now: Double): Map[NodeId, RunInfo] =
      s.window(ana, forest, WindowRequest(
        anchor = None, after = 20, view = Some(M4Filters.State()), nowSeconds = Some(now)))
        .nodes.map(n => n.id -> n.info.get).toMap
    val a = sweep(T0 + 50.0)  // 40s after the last ingest clock: below the stale threshold
    val b = sweep(T0 + 200.0) // past 60s: the running canvas root turns stale
    assertEquals(a(canvas(1)).badge, "")
    assertEquals(b(canvas(1)).badge, "stale")
    // The failed session row is age-independent.
    assertEquals(a(session("a")).badge, "confirmed error")
    assertEquals(b(session("a")).badge, "confirmed error")
  }
  // ------------------------------------------------------------------ M4-G3 joins & noise

  test("a heartbeat-heavy node still pages its emitted rows and a pure-noise page is empty") {
    val s = store()
    val noise = (1 to 150).map { i =>
      val kind =
        if i % 2 == 0 then EventKind.Heartbeat
        else EventKind.Usage
      val data =
        if kind == EventKind.Heartbeat then EventData.fields(FieldsData(contact = Some(T0 + i)))
        else EventData.fields(FieldsData(input = Some(i.toDouble)))
      ev(s"n$i", session("h"), T0 + i.toDouble, kind, data)
    }
    val emitted = List(
      ev("h-act", session("h"), T0 + 151, EventKind.Activity,
        EventData.fields(FieldsData(parent = Some(canvas(1)), activity = Some(RunActivity.Tool)))),
      ev("h-fail", session("h"), T0 + 152, EventKind.Outcome,
        EventData.fields(FieldsData(state = Some(RunState.Failed)))),
      ev("h-coord", session("h"), T0 + 153, EventKind.Coordination,
        EventData.Coordination(CoordOperation.Wait, "target-h", CoordPhase.InProgress)),
    )
    assert(s.accept(forest,
      List(createEv("h-create", canvas(1), T0 + 9, cid(1), "oak"))).isRight)
    assert(s.accept(forest, emitted ++ noise).isRight)
    // Noise never consumes a page slot: the three emitted rows come back whole.
    val page = s.readRichHistory(ana, forest, session("h"), None, 10)
    assertEquals(page.events.map(_.kind).toSet,
      Set("activity", "outcome", "coordination"))
    assertEquals(page.events.size, 3)
    assertEquals(page.hasMore, false)
    // A PURE-noise node (heartbeat/usage only, never emitted): the rich page is EMPTY —
    // noise rows never surface, on the rich path or via the plain fallback.
    val pureNoise = session("pn")
    val noiseOnlyList = (1 to 31).map { i =>
      val kind = if i % 2 == 0 then EventKind.Heartbeat else EventKind.Usage
      val data =
        if kind == EventKind.Heartbeat then EventData.fields(FieldsData(contact = Some(T0 + i)))
        else EventData.fields(FieldsData(input = Some(i.toDouble)))
      ev(s"pn$i", pureNoise, T0 + i.toDouble, kind, data)
    }
    assert(s.accept(forest, noiseOnlyList.toList).isRight)
    val anchored = s.readRichHistory(ana, forest, pureNoise, None, 10)
    assertEquals(anchored.events, Nil) // noise-only rows never emit
    assertEquals(anchored.hasMore, false)
    assertEquals(anchored.nextCursor, None)
  }

  test("a diagnostic link survives pagination: the anchor keeps its join on its own page") {
    val s = ingestFixture()
    // limit 1: page 1 is the coordination row (its wait-timing join), page 2 is the failed
    // outcome — whose diagnostic (between the two in source time, never emitted itself) is
    // found by TARGETED matching regardless of its position (cross-page link).
    val first = s.readRichHistory(ana, forest, session("a"), None, 1)
    assertEquals(first.events.map(_.kind), List("coordination"))
    assert(first.events.head.data.contains("\"timeout_ms\":30000"), first.events.head.data)
    val cursor = first.nextCursor.getOrElse(fail("expected a next cursor"))
    val second = s.readRichHistory(ana, forest, session("a"), Some(cursor), 1)
    assertEquals(second.events.map(_.kind), List("outcome"))
    val outcome = second.events.head
    assertEquals(outcome.data,
      "{\"state\":\"failed\",\"failure_code\":\"rate_limit\"," +
        "\"failure_reason\":\"The provider rate-limited the request.\"}")
    // Exact public JSON keys on the coordination row too (real encoding check).
    assertEquals(first.events.head.data,
      "{\"operation\":\"wait\",\"phase\":\"in_progress\",\"timeout_ms\":30000}")
  }
