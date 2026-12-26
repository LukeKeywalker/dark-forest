package darkforest.postgres

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.screen.m4.M4Filters
import java.sql.DriverManager

/**
 * M4-I1 forest-wide view-filter tests against REAL PostgreSQL (spec `tools/engine/m4-filters.md`),
 * mirroring the memory interpreter's hand-pinned expectations and adding the production-only
 * guarantees: the view fragment stays a BOUNDED, index-driven keyset read (EXPLAIN (ANALYZE,
 * BUFFERS) evidence on a synthetic dense fixture and an honest sparse path), and the SQL mirror
 * of the shared [[ViewFilter]] semantics agrees row-for-row with the reference interpreter.
 *
 * Requires the isolated lifecycle (`tools/engine/pg-lifecycle.sh start` or `./verify laws`);
 * synthetic only; frozen injected clocks (`nowSeconds`) for every time case.
 */
class PgViewFilterSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben

  private val willow = WorkspaceId("willow")
  private val convV1 = ConversationId("conv-view-1")
  private val convV2 = ConversationId("conv-view-2")
  private val convW = ConversationId("conv-view-willow")
  private val convFuture = ConversationId("conv-view-future")

  // Root births in M2 BIGINT millis (=> seconds: 900.0 / 50.0 / 899.0 / 2000.0-future).
  private val nV1 = NodeId("n-view-1")
  private val nDeep = NodeId("n-view-1-deep")
  private val nDeep2 = NodeId("n-view-1-deep-2")
  private val nV2 = NodeId("n-view-2")
  private val nWillow = NodeId("n-view-willow")
  // I2 fixtures: a FUTURE-born root (2000.0s, past every test clock) and a Run whose
  // MIRRORED status is Failed (the status-bypass parity pin).
  private val nFuture = NodeId("n-future-root")
  private val nRunMirror = NodeId("n-run-failed-mirror")

  private val a = SyntheticForest.nodeA

  private def ids(page: WindowPage): List[NodeId] = page.nodes.map(_.id)

  private def props: java.util.Properties =
    val p = new java.util.Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    p

  private def exec(sql: String): Unit =
    val c = DriverManager.getConnection(cfg.url, props)
    try
      val st = c.createStatement()
      try st.executeUpdate(sql)
      finally st.close()
    finally c.close()

  private def freshStore(): PgStore =
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    store.ensureSchema()
    Seed.seed(cfg.url, cfg.user, cfg.password)
    // The M4-I1 fixture: a second granted workspace + the view roots and chain.
    exec("INSERT INTO workspaces (forest_id, workspace_id) VALUES ('main', 'willow')")
    List("ana", "ben").foreach { actor =>
      exec(s"INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES ('main', '$actor', 'willow', 'Read')")
    }
    List(convV1, convV2, convFuture).foreach { conv =>
      exec(s"""INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
              | VALUES ('${conv.value}', 'main', 'oak', 'Growing', FALSE, FALSE, NULL, 0)""".stripMargin)
    }
    exec(s"""INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
            | VALUES ('${convW.value}', 'main', 'willow', 'Growing', FALSE, FALSE, NULL, 0)""".stripMargin)
    store.addNode(TreeNode(nV1, forest, SyntheticSeed.oak, convV1, NodeKind.Root, None,
      ConversationStatus.Growing, archived = false, hidden = false, birth = 900_000L, severity = 0L))
    store.addNode(TreeNode(nV2, forest, SyntheticSeed.oak, convV2, NodeKind.Root, None,
      ConversationStatus.Growing, archived = false, hidden = false, birth = 50_000L, severity = 0L))
    store.addNode(TreeNode(nWillow, forest, willow, convW, NodeKind.Root, None,
      ConversationStatus.Growing, archived = false, hidden = false, birth = 899_000L, severity = 0L))
    store.addNode(TreeNode(nFuture, forest, SyntheticSeed.oak, convFuture, NodeKind.Root, None,
      ConversationStatus.Growing, archived = false, hidden = false, birth = 2_000_000L, severity = 0L))
    store.addNode(TreeNode(nDeep, forest, SyntheticSeed.oak, convV1, NodeKind.Run, Some(nV1),
      ConversationStatus.Growing, archived = false, hidden = false, birth = 901_000L, severity = 0L))
    store.addNode(TreeNode(nDeep2, forest, SyntheticSeed.oak, convV1, NodeKind.Run, Some(nDeep),
      ConversationStatus.Growing, archived = false, hidden = false, birth = 902_000L, severity = 0L))
    store.addNode(TreeNode(nRunMirror, forest, SyntheticSeed.oak, convV1, NodeKind.Run, Some(nV1),
      ConversationStatus.Failed, archived = false, hidden = false, birth = 903_000L, severity = 0L))
    store

  /** 60 filler runs under nV2 (birth ASC) + a rare match sorting LAST (birth 99000). */
  private def addFillers(s: PgStore): Unit =
    for j <- 0 until 60 do
      s.addNode(TreeNode(NodeId(s"n-view-2-r$j"), forest, SyntheticSeed.oak, convV2,
        NodeKind.Run, Some(nV2), ConversationStatus.Growing, archived = false, hidden = false,
        birth = 60_000L + j, severity = 0L))
    s.addNode(TreeNode(NodeId("n-view-2-rare"), forest, SyntheticSeed.oak, convV2,
      NodeKind.Run, Some(nV2), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 99_000L, severity = 0L))

  private def view(
      search: String = "",
      excludedWorkspaces: Set[String] = Set.empty,
      excludedOutcomes: Set[String] = Set.empty,
      excludedActions: Set[String] = Set.empty,
      failedOnly: Boolean = false,
      unclaimedOnly: Boolean = false,
      time: M4Filters.TimeRange = M4Filters.TimeRange.All,
  ): M4Filters.State =
    M4Filters.State(
      search = search, excludedWorkspaces = excludedWorkspaces,
      excludedOutcomes = excludedOutcomes, excludedActions = excludedActions,
      failedOnly = failedOnly, unclaimedOnly = unclaimedOnly, time = time)

  private def wView(
      s: ForestReadStore,
      v: M4Filters.State,
      now: Option[Double] = None,
      request: WindowRequest = WindowRequest(anchor = None, after = 100),
      actor: ActorId = ana,
  ): WindowPage =
    s.window(actor, forest, request.copy(view = Some(v), nowSeconds = now))

  // ---- fast path ---------------------------------------------------------------

  test("absent/default view is the unchanged fast path: same rows and plan hash") {
    val s = freshStore()
    val plain = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    val withDefault = wView(s, M4Filters.State(), now = Some(1000.0))
    assertEquals(ids(withDefault), ids(plain))
    assertEquals(withDefault.planHash, plain.planHash)
    assert(plain.nodes.forall(_.info.isEmpty))
    assert(withDefault.nodes.forall(_.info.isDefined))
  }

  // ---- search + context ancestors ----------------------------------------------

  test("searching a child returns its ancestor CONTEXT ROWS in DFS order (I2)") {
    val s = freshStore()
    val page = wView(s, view(search = "DEEP-2"), now = Some(1000.0))
    // The wire record carries NO ancestor ids: the hit's visible ancestors are served as
    // REAL ROWS of the filtered window (hits are never orphaned), in DFS order.
    assertEquals(ids(page), List(nV1, nDeep, nDeep2))
    // Every chain row IS a row => ancestorIds empty, edges unclipped; the hit keeps its
    // conversation. Infix matching: the needle is a substring of every chain id.
    assertEquals(page.nodes.map(n => (n.id, n.ancestorIds, n.edgeClipped)),
      List((nV1, Nil, false), (nDeep, Nil, false), (nDeep2, Nil, false)))
    assertEquals(page.nodes.last.conversationId, convV1)
    assert(page.nodes.forall(n => n.id.value.contains("view-1")))
  }

  test("literal wildcards in the needle match NOTHING (escaping intact; infix works)") {
    val s = freshStore()
    // An UNESCAPED '%' would match every row; the escaped needle matches only literal '%'
    // ids — none exist. Same for '_'.
    assertEquals(ids(wView(s, view(search = "%"), now = Some(1000.0))), Nil)
    assertEquals(ids(wView(s, view(search = "_"), now = Some(1000.0))), Nil)
    // Infix matching (I2 trailing '%'): a MIDDLE substring hits the deep chain + its root.
    val infix = wView(s, view(search = "view-1-deep"), now = Some(1000.0))
    assertEquals(ids(infix), List(nV1, nDeep, nDeep2))
  }

  test("search NEVER discloses a hidden row, even by its own id") {
    val s = freshStore()
    val page = wView(s, view(search = "secret"), now = Some(1000.0))
    assertEquals(ids(page), Nil)
    assert(page.nodes.forall(n => !n.id.value.contains("secret")))
  }

  // ---- rare off-window hit ------------------------------------------------------

  test("a rare match beyond the window budget is found forest-wide, not narrowed to the viewport") {
    val s = freshStore()
    addFillers(s)
    val plain = s.window(ana, forest, WindowRequest(anchor = None, after = 10))
    assert(!ids(plain).contains(NodeId("n-view-2-rare")))
    val rare = NodeId("n-view-2-rare")
    val page = wView(s, view(search = "rare"), now = Some(1000.0),
      request = WindowRequest(anchor = None, after = 10))
    // I2: the rare HIT plus its context ancestor ROOT row (nV2 holds the hit in its subtree).
    assertEquals(ids(page), List(nV2, rare))
    val rareRow = page.nodes.last
    assertEquals(rareRow.ancestorIds, Nil) // its parent IS a row (context)
    assertEquals(rareRow.edgeClipped, false)
    // The row set IS the match + context: nothing eligible before/after it.
    assertEquals(page.hasMoreAfter, false)
    assertEquals(page.hasMoreBefore, false)
  }

  // ---- workspace exclusion -------------------------------------------------------

  test("workspace exclusion hides exactly the excluded registered workspace") {
    val s = freshStore()
    val all = wView(s, view(), now = Some(1000.0))
    assert(ids(all).contains(nWillow))
    val excluded = wView(s, view(excludedWorkspaces = Set("willow")), now = Some(1000.0))
    assert(!ids(excluded).contains(nWillow))
    assert(ids(excluded).contains(nV1))
    assert(excluded.nodes.forall(n => n.conversationId != convW))
  }

  // ---- time over the owning root start -------------------------------------------

  test("time Last/Custom run over the owning ROOT start (millis => seconds; Last <= now)") {
    val s = freshStore()
    // Last(100) at now=1000 => root start in [900.0, 1000.0] (I2: bounded ABOVE by now too;
    // the 900.0 tie passes): nV1's chain passes; nWillow (899.0), nV2 (50.0), the base roots
    // and the FUTURE root nFuture (2000.0 > 1000.0) are outside.
    val last = wView(s, view(time = M4Filters.TimeRange.Last(100L)), now = Some(1000.0))
    assertEquals(ids(last), List(nV1, nDeep, nDeep2, nRunMirror))
    assert(!ids(last).contains(nFuture), "a future-born root is outside every rolling window")
    val custom = wView(s, view(time = M4Filters.TimeRange.Custom(898.0, 901.0)), now = Some(1000.0))
    assertEquals(ids(custom), List(nV1, nDeep, nDeep2, nRunMirror, nWillow))
    // Custom is an explicit [from, to]: a future root passes INSIDE it (no now bound applies).
    val futureWindow = wView(s,
      view(search = "n-future", time = M4Filters.TimeRange.Custom(1999.0, 2001.0)),
      now = Some(1000.0))
    assertEquals(ids(futureWindow), List(nFuture))
  }

  // ---- failed (incl. the marker rule) + unclaimed (root owner) -------------------

  test("failedOnly+unclaimedOnly: the failed unclaimed root passes; a claim removes it") {
    val s = freshStore()
    val page = wView(s, view(failedOnly = true, unclaimedOnly = true), now = Some(1000.0))
    assertEquals(ids(page), List(a))
    // I2 status bypass: nRunMirror is a Run whose MIRRORED status is Failed — a Run carries
    // no state, so its outcome is "unknown" and failedOnly excludes it (labelsOf parity).
    assert(!ids(page).contains(nRunMirror))
    // A FRESH claim at the seed rev 7 SUCCEEDS at rev 8 (the memory spec's fresh-claim
    // precedent; PG/memory parity) — the reply carries the ADVANCED rev.
    val outcome = s.submit(Command(forest, ana, CommandId("cmd-view-claim"),
      SyntheticSeed.targetConv, Intent.Claim(SyntheticSeed.targetRev)))
    assertEquals(outcome.reply, Reply.Claimed(SyntheticSeed.targetRev + 1))
    val afterClaim = wView(s, view(failedOnly = true, unclaimedOnly = true), now = Some(1000.0))
    assertEquals(ids(afterClaim), Nil)
  }

  test("failedOnly INCLUDES the ingest _failed >= _turn marker outcome; activity exclusion agrees") {
    val s = freshStore()
    val T = 1_700_000_000.0
    def cid(n: Int): String = f"00000000-0000-0000-0000-${n}%012d"
    def canvas(n: Int): NodeId = NodeId("canvas:" + cid(n))
    def ev(id: String, node: NodeId, t: Double, kind: EventKind, data: EventData): IngestEvent =
      IngestEvent(EventId(id), node, t, kind, data, None, None)
    val batch = List(
      ev("vf-create-a", canvas(90), T, EventKind.Create, EventData.fields(FieldsData(
        conversation = Some(cid(90)), metadata = Map(MetadataField.Workspace -> "oak")))),
      ev("vf-state-a", canvas(90), T + 1, EventKind.Activity, EventData.fields(FieldsData(
        state = Some(RunState.Running), activity = Some(RunActivity.Tool)))),
      ev("vf-create-b", canvas(91), T, EventKind.Create, EventData.fields(FieldsData(
        conversation = Some(cid(91)), metadata = Map(MetadataField.Workspace -> "oak")))),
      ev("vf-turn-b", canvas(91), T + 1, EventKind.Turn, EventData.fields(FieldsData(
        state = Some(RunState.Running)))),
      ev("vf-fail-b", canvas(91), T + 2, EventKind.Outcome, EventData.fields(FieldsData(
        state = Some(RunState.Failed)))),
      // I2 tie-break pin: an EQUAL-TIME NEWER TURN. canvas(92)'s _turn clock (T+5,
      // "vf-turn-c") ties its _failed clock (T+5, "vf-fail-c") on time; "vf-turn-c" >
      // "vf-fail-c" by code point, so the TURN wins the tie-break and the outcome is the
      // winning state clock (running), NOT failed. The SQL mirror must compare failed.t
      // STRICTLY greater than turn.t (the `>=`-on-time-only form short-circuits the OR and
      // defeats exactly this tie-break). Mirrored in MemoryViewFilterSpec.
      ev("vf-create-c", canvas(92), T, EventKind.Create, EventData.fields(FieldsData(
        conversation = Some(cid(92)), metadata = Map(MetadataField.Workspace -> "oak")))),
      ev("vf-fail-c", canvas(92), T + 5, EventKind.Outcome, EventData.fields(FieldsData(
        state = Some(RunState.Failed)))),
      ev("vf-turn-c", canvas(92), T + 5, EventKind.Turn, EventData.fields(FieldsData(
        state = Some(RunState.Running)))),
    )
    assertEquals(s.accept(forest, batch).isRight, true)
    val page = wView(s, view(failedOnly = true), now = Some(T + 10))
    // The ingest canvases (birth ~1.7e12 millis) lead every seed root; canvasA is running.
    // canvas(92)'s equal-time newer turn beats its _failed marker => running, excluded.
    assertEquals(ids(page), List(canvas(91), a))
    assert(!ids(page).contains(canvas(92)),
      "an equal-time turn with a larger clock key beats the _failed marker")
    val toolExcluded = wView(s, view(excludedActions = Set("tool")), now = Some(T + 10))
    assert(!ids(toolExcluded).contains(canvas(90)))
    assert(ids(toolExcluded).contains(canvas(91)))
    val idleExcluded = wView(s, view(excludedActions = Set("idle")), now = Some(T + 10))
    assert(ids(idleExcluded).contains(canvas(90)))
    assert(!ids(idleExcluded).contains(canvas(91)))
    // Cross-check the G enrichment on the SAME rows (one clock, one snapshot).
    val full = wView(s, view(), now = Some(T + 10))
    val byId = full.nodes.map(n => n.id -> n).toMap
    assertEquals(byId.get(canvas(90)).flatMap(_.info).map(_.state), Some("running"))
    assertEquals(byId.get(canvas(91)).flatMap(_.info).map(_.badge), Some(RunInfo.BadgeConfirmedError))
    // The equal-time newer turn wins in the enrichment fold TOO (RunInfo rule 2 parity).
    assertEquals(byId.get(canvas(92)).flatMap(_.info).map(_.state), Some("running"))
    assertEquals(byId.get(canvas(92)).flatMap(_.info).map(_.badge), Some(RunInfo.BadgeNone))
  }

  // ---- grant loss on the unchanged watermark --------------------------------------

  test("grant loss takes effect on the unchanged watermark: scoped re-auth, no stale rows") {
    val s = freshStore()
    val before = wView(s, view(search = "n-view"), now = Some(1000.0))
    // Root order birth DESC: nV1 (900000) + chain, nWillow (899000), nV2 (50000).
    assertEquals(ids(before), List(nV1, nDeep, nDeep2, nWillow, nV2))
    val headBefore = s.head(forest)
    exec("DELETE FROM membership_grants WHERE forest_id = 'main' AND actor_id = 'ana' AND workspace_id = 'oak' AND permission = 'Read'")
    assertEquals(s.head(forest), headBefore) // revocation does not advance the head
    // ana keeps willow: the oak view roots are gone, the willow row survives.
    val after = wView(s, view(search = "n-view"), now = Some(1000.0))
    assertEquals(ids(after), List(nWillow))
    val plainAfter = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assertEquals(ids(plainAfter), List(nWillow))
    val benView = wView(s, view(search = "n-view"), now = Some(1000.0), actor = ben)
    assertEquals(ids(benView), List(nV1, nDeep, nDeep2, nWillow, nV2))
    // Re-granting restores the rows (no poisoned cache entry either way).
    exec("INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES ('main', 'ana', 'oak', 'Read')")
    val restored = wView(s, view(search = "n-view"), now = Some(1000.0))
    assertEquals(ids(restored), List(nV1, nDeep, nDeep2, nWillow, nV2))
  }

  // ---- fresh clock on an unchanged watermark ---------------------------------------

  test("a FRESH injected now on the unchanged watermark changes the rolling result") {
    val s = freshStore()
    val headBefore = s.head(forest)
    // Last(99): at now=100 the window is [1, 100] => only nV2 (50.0) is inside — nV1 (900.0)
    // and nWillow (899.0) are FUTURE relative to the clock (I2 upper bound). At now=1000 it
    // is [901, 1000] => NO fixture root start passes. NO writes between the reads.
    val early = wView(s, view(time = M4Filters.TimeRange.Last(99L)), now = Some(100.0))
    val late = wView(s, view(time = M4Filters.TimeRange.Last(99L)), now = Some(1000.0))
    assertEquals(early.head, headBefore)
    assertEquals(late.head, headBefore) // unchanged watermark, different clock
    assertEquals(ids(early), List(nV2))
    assertEquals(ids(late), Nil)
  }

  // ---- folds + anchor --------------------------------------------------------------

  test("folds hide matching rows and an anchored match is a hit under the view") {
    val s = freshStore()
    val folded = wView(s, view(search = "deep-2"), now = Some(1000.0),
      request = WindowRequest(anchor = None, after = 100, folds = Set(nV1)))
    assertEquals(ids(folded), Nil)
    val anchored = wView(s, view(search = "deep-2"), now = Some(1000.0),
      request = WindowRequest(anchor = Some(nDeep2), before = 0, after = 10))
    assertEquals(ids(anchored), List(nDeep2))
    assertEquals(anchored.anchorHit, true)
    val anchoredMismatch = wView(s, view(search = "deep-2"), now = Some(1000.0),
      request = WindowRequest(anchor = Some(SyntheticForest.nodeB), before = 0, after = 10))
    assertEquals(anchoredMismatch.anchorHit, false)
    assert(!ids(anchoredMismatch).contains(SyntheticForest.nodeB))
  }

  // ---- aggregate roots --------------------------------------------------------------

  test("aggregate detail applies the view to ROOTS (context-free far zoom)") {
    val s = freshStore()
    val failedRoots = wView(s, view(failedOnly = true), now = Some(1000.0),
      request = WindowRequest(anchor = None, after = 100, detail = WindowDetail.Aggregate))
    assertEquals(ids(failedRoots), List(a))
    val searched = wView(s, view(search = "n-view-2"), now = Some(1000.0),
      request = WindowRequest(anchor = None, after = 100, detail = WindowDetail.Aggregate))
    assertEquals(ids(searched), List(nV2))
    // I2: Aggregate expands the ROOT of any hit — a needle matching ONLY a deep run still
    // returns its root (the root itself does not match; it holds the hit in its subtree).
    val childOnly = wView(s, view(search = "deep-2"), now = Some(1000.0),
      request = WindowRequest(anchor = None, after = 100, detail = WindowDetail.Aggregate))
    assertEquals(ids(childOnly), List(nV1))
  }

  // ---- topRoot scoping + no-grants non-leakage (I2) ---------------------------------

  test("topRoot is scoped to the filtered row set: hidden roots never, filtered-out roots never") {
    val s = freshStore()
    // Default (no view): the newest VISIBLE root — nFuture (birth 2_000_000) leads.
    val plain = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assertEquals(plain.topRoot, Some(nFuture))
    // Active view "willow": the newest root that is a ROW — nV1 (newer) matches nothing and
    // holds no hit, so topRoot is nWillow; the filtered-out nV1/nFuture never ride it.
    val filtered = wView(s, view(search = "willow"), now = Some(1000.0))
    assertEquals(ids(filtered), List(nWillow))
    assertEquals(filtered.topRoot, Some(nWillow))
  }

  test("the no-grants case: an ungranted workspace's hits never surface, even by id") {
    val s = freshStore()
    // SyntheticForest carries n-maple-1 in maple; NO seeded actor holds a maple grant.
    val page = wView(s, view(search = "maple"), now = Some(1000.0))
    assertEquals(ids(page), Nil)
    assert(page.nodes.forall(n => !n.id.value.contains("maple")))
    // The same read under another actor is equally empty — the grant boundary, not the view.
    assertEquals(ids(wView(s, view(search = "maple"), now = Some(1000.0), actor = ben)), Nil)
  }

  // ---- AND composition ---------------------------------------------------------------

  test("AND composition: search + unclaimed + time all pass together, one fails alone") {
    val s = freshStore()
    addFillers(s)
    val rare = NodeId("n-view-2-rare")
    val all = wView(s, view(search = "n-view-2-r", unclaimedOnly = true,
      time = M4Filters.TimeRange.Custom(49.0, 51.0)), now = Some(1000.0))
    // 60 fillers + the rare row + the CONTEXT ancestor root row nV2 (I2: the root holds the
    // hits in its subtree even though the needle never matches its id).
    assertEquals(ids(all).length, 62)
    assertEquals(ids(all).head, nV2)
    assertEquals(ids(all).tail.head, NodeId("n-view-2-r0"))
    assertEquals(ids(all).last, rare)
    val one = wView(s, view(search = "n-view-2-r", unclaimedOnly = true,
      time = M4Filters.TimeRange.Custom(51.0, 60.0)), now = Some(1000.0))
    assertEquals(ids(one), Nil)
  }

  // ---- EXPLAIN (ANALYZE, BUFFERS) evidence: dense + sparse ----------------------------

  /** The synthetic dense fixture (~510 nodes, own forest): bulk-inserted in ONE transaction,
   *  projection built once through the harness rebuild entry point. Roots 0..4 are Failed. */
  private val denseForest = ForestId("vf-scale")

  private def buildDenseFixture(): Unit =
    val c = DriverManager.getConnection(cfg.url, props)
    try
      c.setAutoCommit(false)
      def ins(sql: String): Unit =
        val st = c.createStatement()
        try st.executeUpdate(sql)
        finally st.close()
      ins("INSERT INTO forests (forest_id, head) VALUES ('vf-scale', 0) ON CONFLICT DO NOTHING")
      ins("INSERT INTO workspaces (forest_id, workspace_id) VALUES ('vf-scale', 'ws-vf') ON CONFLICT DO NOTHING")
      ins("INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES ('vf-scale', 'ana', 'ws-vf', 'Read') ON CONFLICT DO NOTHING")
      for i <- 0 until 100 do
        val status = if i < 5 then "Failed" else "Growing"
        ins(s"""INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev)
               | VALUES ('conv-vf-$i', 'vf-scale', 'ws-vf', '$status', FALSE, FALSE, NULL, 0) ON CONFLICT DO NOTHING""".stripMargin)
        ins(s"""INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
               | VALUES ('n-vf-root-$i', 'vf-scale', 'ws-vf', 'conv-vf-$i', 'Root', NULL, '$status', FALSE, FALSE, ${100000 - i}, 0) ON CONFLICT DO NOTHING""".stripMargin)
        for j <- 0 until 4 do
          ins(s"""INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
                 | VALUES ('n-vf-root-$i-r$j', 'vf-scale', 'ws-vf', 'conv-vf-$i', 'Run', 'n-vf-root-$i', 'Growing', FALSE, FALSE, ${1000 + j}, ${(i * 7 + j) % 23}) ON CONFLICT DO NOTHING""".stripMargin)
      // One depth-10 chain under root 0 (deep anchored keyset evidence): deep-0 hangs off
      // the root; deep-1..9 chain upward.
      ins(s"""INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
             | VALUES ('n-vf-root-0-deep-0', 'vf-scale', 'ws-vf', 'conv-vf-0', 'Run', 'n-vf-root-0', 'Growing', FALSE, FALSE, 2000, 1) ON CONFLICT DO NOTHING""".stripMargin)
      for d <- 1 until 10 do
        ins(s"""INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id, status, archived, hidden, birth, severity)
               | VALUES ('n-vf-root-0-deep-$d', 'vf-scale', 'ws-vf', 'conv-vf-0', 'Run', 'n-vf-root-0-deep-${d - 1}', 'Growing', FALSE, FALSE, ${2000 + d}, 1) ON CONFLICT DO NOTHING""".stripMargin)
      c.commit()
    catch
      case e => c.rollback(); throw e
    finally c.setAutoCommit(true); c.close()

  test("EXPLAIN (ANALYZE, BUFFERS): the view-filtered window stays an index-driven keyset read (dense + sparse)") {
    val s = freshStore()
    buildDenseFixture()
    s.rebuildProjection(denseForest)

    // DENSE anchored keyset with an active view: the (forest_id, root_sort_key, root_id, path)
    // btree must still drive the seek — no seq scan of node_flat.
    val densePlan = s.explainWindow(ana, denseForest,
      WindowRequest(
        anchor = Some(NodeId("n-vf-root-0-deep-9")), before = 5, after = 5, maxRows = 50,
        view = Some(view(search = "deep-")), nowSeconds = Some(1000.0)))
    println(s"[PgViewFilter] dense view-window EXPLAIN ANALYZE BUFFERS:\n$densePlan")
    assert(densePlan.contains("idx_node_flat_window"),
      s"dense view window must seek via idx_node_flat_window:\n$densePlan")
    assert(!densePlan.contains("Seq Scan on node_flat"),
      s"dense view window must not seq-scan node_flat:\n$densePlan")
    assert(densePlan.contains("Buffers:"),
      s"EXPLAIN must include BUFFERS evidence:\n$densePlan")

    // SPARSE path: a rolling time window that matches NOTHING (root starts ~100s, window
    // [999, inf)). Like the M2 scale spec's sparse precedent: correctness/latency are gated
    // by the behavior tests above; here the evidence is the real statement shape with BUFFERS
    // instrumentation, with no structural plan claim at fixture scale.
    val sparsePlan = s.explainWindow(ana, denseForest,
      WindowRequest(anchor = None, after = 20, maxRows = 50,
        view = Some(view(time = M4Filters.TimeRange.Last(1L))), nowSeconds = Some(1000.0)))
    println(s"[PgViewFilter] sparse view-window EXPLAIN ANALYZE BUFFERS:\n$sparsePlan")
    assert(sparsePlan.contains("Buffers:"),
      s"EXPLAIN must include BUFFERS evidence:\n$sparsePlan")

    // AGGREGATE root page with a view: (forest_id, kind, root_sort_key, root_id) drives the
    // ordered LIMIT scan — no seq scan of node_flat.
    val aggPlan = s.explainWindow(ana, denseForest,
      WindowRequest(anchor = None, after = 20, maxRows = 50, detail = WindowDetail.Aggregate,
        view = Some(view(failedOnly = true)), nowSeconds = Some(1000.0)))
    println(s"[PgViewFilter] aggregate view EXPLAIN ANALYZE BUFFERS:\n$aggPlan")
    assert(!aggPlan.contains("Seq Scan on node_flat"),
      s"aggregate view page must not seq-scan node_flat:\n$aggPlan")
    assert(aggPlan.contains("idx_node_flat_root"),
      s"aggregate view page must seek via idx_node_flat_root:\n$aggPlan")
    assert(aggPlan.contains("Buffers:"),
      s"EXPLAIN must include BUFFERS evidence:\n$aggPlan")
  }