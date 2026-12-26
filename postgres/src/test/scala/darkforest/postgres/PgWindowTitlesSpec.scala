package darkforest.postgres

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.screen.m4.M4Filters

/**
 * M6 REAL-1 display-title projection tests — production PostgreSQL interpreter. Mirrors
 * `MemoryWindowTitlesSpec` (two-store parity) over REAL SQL: the original title precedence
 * (own summary > agent assignment > nearest canvas assignment; a canvas row's own assignment
 * IS its title) resolved from staged ingest records, the label after a SMALL WINDOW SHIFT
 * plus a real assignment/summary patch (the nearest owning canvas may lie OUTSIDE the page —
 * ONE bounded set-based visibility read, never per-row), the nearest-canvas visibility guard
 * (a hidden canvas leaks nothing while its staged record survives), truthful recordless
 * status (never a fake "idle" where the state is unknown — [[darkforest.core.ViewFilter]]
 * parity) and the enrichment gating (Aggregate / no-view carry no title).
 *
 * Requires the isolated lifecycle to be running (PgTestEnv); synthetic only.
 * Static-only slot: authored, NOT yet executed.
 */
class PgWindowTitlesSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val T0 = 1700000000.0
  private val frozen = T0 + 100000.0 // trusted injected clock (never client-supplied)

  private def cid(n: Int): String = f"00000000-0000-0000-0000-${n}%012d"
  private def canvas(n: Int): NodeId = NodeId("canvas:" + cid(n))
  private def session(name: String): NodeId = NodeId(s"session:$name")
  private def agent(name: String): NodeId = NodeId(s"agent:$name")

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

  // ---- the title fixture (canonical ids; workspace "oak" is REGISTERED) ----
  private val CANVAS_TITLE = "Re-check the pending changes before the next release"
  private val AGENT_TITLE = "Triage the overnight ingest backlog and replan the failed batches"
  private val SUMMARY_TITLE = "Verification suite completed with recorded synthetic evidence"
  private val SESSION_OWN = "A session node's own assignment is NOT a title (agent-only rule)"
  private val PATCHED_CANVAS_TITLE = "Patched canvas title after a small window shift"
  private val PATCHED_AGENT_TITLE = "Patched agent assignment"
  private val PATCH_SUMMARY = "Patched recorded summary"

  private def freshStore(): PgStore =
    val store = new PgStore(cfg.url, cfg.user, cfg.password)
    store.ensureSchema()
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  /**
   * One canvas root with its own assignment plus five run children:
   *   DFS order: [canvas1, s1, a1, s3, s4, s5]
   *   (children severity-0 ordered by birth: s1 < s3 < s4 < s5; a1 nests under s1).
   */
  private def titleFixture(): PgStore =
    val s = freshStore()
    val batch = List(
      createEv("t-create", canvas(1), T0 + 10, cid(1), "oak"),
      ev("t-canvas-assign", canvas(1), T0 + 11, EventKind.Turn,
        EventData.fields(FieldsData(assignment = Some(CANVAS_TITLE)))),
      ev("t-s1", session("s1"), T0 + 12, EventKind.Turn,
        EventData.fields(FieldsData(parent = Some(canvas(1)), state = Some(RunState.Finished)))),
      // a1: an AGENT node with its OWN assignment — the agent rule beats the canvas title.
      ev("t-a1", agent("a1"), T0 + 14, EventKind.Turn,
        EventData.fields(FieldsData(parent = Some(session("s1")),
          assignment = Some(AGENT_TITLE)))),
      ev("t-s3", session("s3"), T0 + 15, EventKind.Turn,
        EventData.fields(FieldsData(parent = Some(canvas(1))))),
      ev("t-s4", session("s4"), T0 + 16, EventKind.Turn,
        EventData.fields(FieldsData(parent = Some(canvas(1))))),
      ev("t-s5", session("s5"), T0 + 17, EventKind.Turn,
        EventData.fields(FieldsData(parent = Some(canvas(1))))),
    )
    assert(s.accept(forest, batch).isRight)
    s

  /** The default enriched full-window read (view present, frozen trusted clock). */
  private def win(
      s: PgStore,
      request: WindowRequest = WindowRequest(anchor = None, after = 50),
  ): WindowPage =
    s.window(ana, forest, request.copy(
      view = Some(M4Filters.State()), nowSeconds = Some(frozen)))

  /** The row's resolved title; the row MUST be on the page (absence is a test failure). */
  private def titleOf(page: WindowPage, id: NodeId): Option[String] =
    page.nodes.find(_.id == id)
      .map(_.displayTitle)
      .getOrElse(fail(s"row $id missing from page"))

  /** The page's title map (for membership/absence controls). */
  private def titlesOf(page: WindowPage): Map[NodeId, Option[String]] =
    page.nodes.map(n => n.id -> n.displayTitle).toMap

  // ------------------------------------------------------------------ precedence

  test("display titles follow the original precedence from REAL ingest records") {
    val s = titleFixture()
    val page = win(s)
    // A canvas row's OWN assignment IS its title (it is its own nearest canvas).
    assertEquals(titleOf(page, canvas(1)), Some(CANVAS_TITLE))
    // Runs without own title text inherit the NEAREST CANVAS assignment.
    assertEquals(titleOf(page, session("s1")), Some(CANVAS_TITLE))
    assertEquals(titleOf(page, session("s3")), Some(CANVAS_TITLE))
    assertEquals(titleOf(page, session("s4")), Some(CANVAS_TITLE))
    assertEquals(titleOf(page, session("s5")), Some(CANVAS_TITLE))
    // An AGENT node's OWN assignment beats the nearest canvas assignment.
    assertEquals(titleOf(page, agent("a1")), Some(AGENT_TITLE))
    // A recorded summary beats EVERYTHING (the node's own summary clock).
    val s2 = freshStore()
    assert(s2.accept(forest, List(
      createEv("u-create", canvas(2), T0 + 10, cid(2), "oak"),
      ev("u-assign", canvas(2), T0 + 11, EventKind.Turn,
        EventData.fields(FieldsData(assignment = Some(CANVAS_TITLE)))),
      ev("u-turn", session("u1"), T0 + 12, EventKind.Turn,
        EventData.fields(FieldsData(parent = Some(canvas(2))))),
      ev("u-summary", session("u1"), T0 + 13, EventKind.Metadata,
        EventData.fields(FieldsData(
          metadata = Map(MetadataField.Summary -> SUMMARY_TITLE)))),
    )).isRight)
    assertEquals(titleOf(win(s2), session("u1")), Some(SUMMARY_TITLE))
    // Vacuity control: a session node's OWN assignment is NOT a title for it (agent-only
    // rule) — it still carries the nearest canvas assignment.
    val s3 = freshStore()
    assert(s3.accept(forest, List(
      createEv("v-create", canvas(3), T0 + 10, cid(3), "oak"),
      ev("v-assign", canvas(3), T0 + 11, EventKind.Turn,
        EventData.fields(FieldsData(assignment = Some(CANVAS_TITLE)))),
      ev("v-sess", session("v1"), T0 + 12, EventKind.Turn,
        EventData.fields(FieldsData(parent = Some(canvas(3)),
          assignment = Some(SESSION_OWN)))),
    )).isRight)
    assertEquals(titleOf(win(s3), session("v1")), Some(CANVAS_TITLE))
  }

  // ------------------------------------------------------------------ patch + window shift

  test("a real patch after a small window shift serves the NEW ingested labels") {
    val s = titleFixture()
    // Control: the full window serves the ORIGINAL labels.
    val full = win(s)
    assertEquals(titleOf(full, canvas(1)), Some(CANVAS_TITLE))
    assertEquals(titleOf(full, session("s4")), Some(CANVAS_TITLE))
    // A REAL ingest patch (later clocks) replaces the canvas assignment, the agent's own
    // assignment and records a summary on one session child.
    assert(s.accept(forest, List(
      ev("p-canvas", canvas(1), T0 + 500, EventKind.Turn,
        EventData.fields(FieldsData(assignment = Some(PATCHED_CANVAS_TITLE)))),
      ev("p-agent", agent("a1"), T0 + 501, EventKind.Turn,
        EventData.fields(FieldsData(assignment = Some(PATCHED_AGENT_TITLE)))),
      ev("p-summary", session("s3"), T0 + 502, EventKind.Metadata,
        EventData.fields(FieldsData(
          metadata = Map(MetadataField.Summary -> PATCH_SUMMARY)))),
    )).isRight)
    // SMALL WINDOW SHIFT: a narrow page anchored at s4 — the canvas ROOT is NOT on it, so
    // every canvas-derived title below comes from the off-page canvas RECORD (the nearest
    // authorized visible owning canvas outside the page; ONE bounded visibility read).
    val shifted = win(s, WindowRequest(anchor = Some(session("s4")), before = 2, after = 1))
    val titles = titlesOf(shifted)
    assert(!titles.contains(canvas(1)), "control: the canvas root must be OFF the shifted page")
    // The patched agent assignment is the agent's own title.
    assertEquals(titleOf(shifted, agent("a1")), Some(PATCHED_AGENT_TITLE))
    // The patched summary beats the patched canvas assignment on s3.
    assertEquals(titleOf(shifted, session("s3")), Some(PATCH_SUMMARY))
    // s4/s5 carry the NEW canvas assignment — the real ingested label, never the stale one.
    assertEquals(titleOf(shifted, session("s4")), Some(PATCHED_CANVAS_TITLE))
    assertEquals(titleOf(shifted, session("s5")), Some(PATCHED_CANVAS_TITLE))
    // The full window agrees (same snapshot family; no per-page divergence).
    assertEquals(titleOf(win(s), canvas(1)), Some(PATCHED_CANVAS_TITLE))
    // windowWithCoverage shares the SAME snapshot implementation (windowInSnapshot) — the
    // covered page carries the identical resolved titles.
    val covered = s.windowWithCoverage(ana, forest, WindowRequest(
      anchor = None, after = 50, view = Some(M4Filters.State()), nowSeconds = Some(frozen)), 0L)
    assertEquals(titleOf(covered, canvas(1)), Some(PATCHED_CANVAS_TITLE))
    assertEquals(titleOf(covered, session("s4")), Some(PATCHED_CANVAS_TITLE))
  }

  // ------------------------------------------------------------------ recordless truthfulness

  test("recordless rows stay truthful: unknown where unknown, never a fake idle, never a title") {
    val s = freshStore() // the M1/M2 seed forest: NO ingest records at all
    val page = win(s)
    val infos = page.nodes.map(n => n.id -> n.info.get).toMap
    // Failed seed root: accurate mirror (unchanged M4-G3 behavior).
    assertEquals(infos.get(SyntheticForest.nodeA).map(_.state), Some("failed"))
    assertEquals(infos.get(SyntheticForest.nodeA).map(_.badge), Some("confirmed error"))
    // Settled seed root: accurate mirror.
    assertEquals(infos.get(SyntheticForest.nodeOld).map(_.state), Some("finished"))
    // Growing seed root: the lifecycle is AMBIGUOUS upstream => the closed "unknown"
    // label (ViewFilter.labelsOf parity) — NEVER a fabricated "idle".
    assertEquals(infos.get(SyntheticForest.nodeB).map(_.state), Some("unknown"))
    assertEquals(infos.get(SyntheticForest.nodeB).map(_.badge), Some(""))
    // Record-less Runs carry no lifecycle of their own => "unknown" (never "idle").
    assertEquals(infos.get(SyntheticForest.nodeA1).map(_.state), Some("unknown"))
    assertEquals(infos.get(SyntheticForest.nodeA2).map(_.state), Some("unknown"))
    assertEquals(infos.get(SyntheticForest.nodeB1).map(_.state), Some("unknown"))
    // No seed row ever carries a display title (no ingest records => no authorized title;
    // the seed conversation ids are NOT canvas roots — the nearest-canvas guard rejects
    // the non-root candidate id, and nothing is fabricated).
    assert(page.nodes.forall(_.displayTitle.isEmpty), page.nodes.map(_.displayTitle).toString)
  }

  // ------------------------------------------------------------------ visibility guard

  test("a hidden canvas leaks no title while its staged record survives") {
    val s = titleFixture()
    // Control: the visible canvas title flows to the root and its runs.
    assertEquals(titleOf(win(s), canvas(1)), Some(CANVAS_TITLE))
    assertEquals(titleOf(win(s), session("s1")), Some(CANVAS_TITLE))
    // A REAL managed archive (later clock) hides the canvas conversation.
    assert(s.accept(forest, List(ev("p-archive", canvas(1), T0 + 900, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(true)))))).isRight)
    assertEquals(s.ingestManaged(forest, ConversationId(cid(1))).map(_.action),
      Some(ManagedAction.Archive))
    val page = win(s)
    // The hidden root AND its runs are gone from the authorized page …
    assert(!page.nodes.exists(n =>
      n.id == canvas(1) || n.id.value.startsWith("session:") || n.id.value.startsWith("agent:")),
      page.nodes.map(_.id).toString)
    // … and NO row carries the hidden canvas's title text (no leak through any surface).
    assert(!page.nodes.exists(_.displayTitle.contains(CANVAS_TITLE)),
      page.nodes.flatMap(_.displayTitle).toString)
    // The staged record SURVIVES (absence is visibility-driven, never erasure): the guard
    // rejected the hidden candidate, the data is still there for authorized paths.
    assert(s.ingestNode(forest, canvas(1)).isDefined)
  }

  // ------------------------------------------------------------------ gating

  test("enrichment gating: Aggregate and no-view rows carry NO title") {
    val s = titleFixture()
    // Aggregate detail: enrichment NEVER runs (same gating as the RunInfo enrichment).
    val aggregate = s.window(ana, forest, WindowRequest(
      anchor = None, after = 50, detail = WindowDetail.Aggregate,
      view = Some(M4Filters.State()), nowSeconds = Some(frozen)))
    assert(aggregate.nodes.forall(n => n.displayTitle.isEmpty && n.info.isEmpty),
      aggregate.nodes.toString)
    // No view: enrichment NEVER runs.
    val noView = s.window(ana, forest, WindowRequest(
      anchor = None, after = 50, nowSeconds = Some(frozen)))
    assert(noView.nodes.forall(_.displayTitle.isEmpty), noView.nodes.toString)
    // Compact (non-Aggregate) detail WITH a view: the title IS carried.
    val compact = s.window(ana, forest, WindowRequest(
      anchor = None, after = 50, detail = WindowDetail.Compact,
      view = Some(M4Filters.State()), nowSeconds = Some(frozen)))
    assertEquals(titleOf(compact, canvas(1)), Some(CANVAS_TITLE))
  }