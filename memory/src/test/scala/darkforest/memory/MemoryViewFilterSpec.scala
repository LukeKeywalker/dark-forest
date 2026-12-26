package darkforest.memory

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.screen.m4.M4Filters

/**
 * M4-I1 forest-wide view-filter tests over the deterministic reference interpreter
 * (spec `tools/engine/m4-filters.md`). Hand-pinned expected row sets from the fixture shape,
 * synthetic-only, frozen injected clocks (`nowSeconds`) — no real time, no I/O.
 *
 * Covered: the unchanged fast path (absent/default view), search with CONTEXT ANCESTORS of a
 * hit, a RARE OFF-WINDOW hit (forest-wide, not viewport-narrowed), true workspace exclusion,
 * time over the owning root start (millis => seconds), failed (incl. the `_failed >= _turn`
 * marker rule) + unclaimed (root owner), activity exclusion, hidden non-leakage, grant loss
 * on the unchanged watermark, a FRESH clock on an unchanged watermark, folds/anchor,
 * aggregate roots, and AND composition.
 */
class MemoryViewFilterSpec extends munit.FunSuite:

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
  // I2 fixtures: a FUTURE-born root (birth 2_000_000 millis => 2000.0s, past every test
  // clock) and a Run whose MIRRORED status is Failed (the status-bypass parity pin).
  private val nFuture = NodeId("n-future-root")
  private val nRunMirror = NodeId("n-run-failed-mirror")

  private val a = SyntheticForest.nodeA
  private val b = SyntheticForest.nodeB

  private def ids(page: WindowPage): List[NodeId] = page.nodes.map(_.id)

  private def baseStore: MemoryStore =
    MemoryStore(
      initialConversations = SyntheticSeed.conversations ++ SyntheticForest.extraConversations ++ List(
        ConversationState(convV1, SyntheticSeed.oak, ConversationStatus.Growing,
          archived = false, hidden = false, ownership = Ownership.Unowned, claimRev = 0L),
        ConversationState(convV2, SyntheticSeed.oak, ConversationStatus.Growing,
          archived = false, hidden = false, ownership = Ownership.Unowned, claimRev = 0L),
        ConversationState(convW, willow, ConversationStatus.Growing,
          archived = false, hidden = false, ownership = Ownership.Unowned, claimRev = 0L),
        ConversationState(convFuture, SyntheticSeed.oak, ConversationStatus.Growing,
          archived = false, hidden = false, ownership = Ownership.Unowned, claimRev = 0L),
      ),
      initialMemberships = SyntheticSeed.memberships ++ List(
        Membership(forest, ana, willow, Set(StoreGrant.Read)),
        Membership(forest, ben, willow, Set(StoreGrant.Read)),
      ),
      initialNodes = SyntheticForest.nodes ++ List(
        TreeNode(nV1, forest, SyntheticSeed.oak, convV1, NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 900_000L, severity = 0L),
        TreeNode(nV2, forest, SyntheticSeed.oak, convV2, NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 50_000L, severity = 0L),
        TreeNode(nWillow, forest, willow, convW, NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 899_000L, severity = 0L),
        TreeNode(nFuture, forest, SyntheticSeed.oak, convFuture, NodeKind.Root, None,
          ConversationStatus.Growing, archived = false, hidden = false, birth = 2_000_000L, severity = 0L),
        TreeNode(nDeep, forest, SyntheticSeed.oak, convV1, NodeKind.Run, Some(nV1),
          ConversationStatus.Growing, archived = false, hidden = false, birth = 901_000L, severity = 0L),
        TreeNode(nDeep2, forest, SyntheticSeed.oak, convV1, NodeKind.Run, Some(nDeep),
          ConversationStatus.Growing, archived = false, hidden = false, birth = 902_000L, severity = 0L),
        TreeNode(nRunMirror, forest, SyntheticSeed.oak, convV1, NodeKind.Run, Some(nV1),
          ConversationStatus.Failed, archived = false, hidden = false, birth = 903_000L, severity = 0L),
      ),
    )

  /** 60 filler runs under nV2 (birth ASC) + a rare match sorting LAST (birth 99000). */
  private def addFillers(s: MemoryStore): Unit =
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
      s: MemoryStore,
      v: M4Filters.State,
      now: Option[Double] = None,
      request: WindowRequest = WindowRequest(anchor = None, after = 100),
      actor: ActorId = ana,
  ): WindowPage =
    s.window(actor, forest, request.copy(view = Some(v), nowSeconds = now))

  // ---- fast path ---------------------------------------------------------------

  test("absent/default view is the unchanged fast path: same rows and plan hash") {
    val s = baseStore
    val plain = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    val withDefault = wView(s, M4Filters.State(), now = Some(1000.0))
    assertEquals(ids(withDefault), ids(plain))
    assertEquals(withDefault.planHash, plain.planHash)
    // G enrichment triggers on view PRESENCE: the default view still fills `info`.
    assert(plain.nodes.forall(_.info.isEmpty))
    assert(withDefault.nodes.forall(_.info.isDefined))
  }

  // ---- search + context ancestors ----------------------------------------------

  test("searching a child returns its ancestor CONTEXT ROWS in DFS order (I2)") {
    val s = baseStore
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
    val s = baseStore
    // An UNESCAPED '%' would match every row; the escaped needle matches only literal '%'
    // ids — none exist. Same for '_'.
    assertEquals(ids(wView(s, view(search = "%"), now = Some(1000.0))), Nil)
    assertEquals(ids(wView(s, view(search = "_"), now = Some(1000.0))), Nil)
    // Infix matching (I2 trailing '%'): a MIDDLE substring hits the deep chain + its root.
    val infix = wView(s, view(search = "view-1-deep"), now = Some(1000.0))
    assertEquals(ids(infix), List(nV1, nDeep, nDeep2))
  }

  test("search NEVER discloses a hidden row, even by its own id") {
    val s = baseStore
    val page = wView(s, view(search = "secret"), now = Some(1000.0))
    assertEquals(ids(page), Nil)
    assert(page.nodes.forall(n => !n.id.value.contains("secret")))
  }

  // ---- rare off-window hit (forest-wide, not viewport-narrowed) ------------------

  test("a rare match beyond the window budget is found forest-wide, not narrowed to the viewport") {
    val s = baseStore
    addFillers(s)
    val plain = s.window(ana, forest, WindowRequest(anchor = None, after = 10))
    assert(!ids(plain).contains(NodeId("n-view-2-rare")),
      "the plain window must NOT include the rare row within 10 rows")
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
    val s = baseStore
    val all = wView(s, view(), now = Some(1000.0))
    assert(ids(all).contains(nWillow))
    val excluded = wView(s, view(excludedWorkspaces = Set("willow")), now = Some(1000.0))
    assert(!ids(excluded).contains(nWillow))
    assert(ids(excluded).contains(nV1)) // oak rows unaffected
    // The excluded workspace's rows leave no trace in counts/edges either.
    assert(excluded.nodes.forall(n => n.conversationId != convW))
  }

  // ---- time over the owning root start -------------------------------------------

  test("time Last/Custom run over the owning ROOT start (millis => seconds; Last <= now)") {
    val s = baseStore
    // Last(100) at now=1000 => root start in [900.0, 1000.0] (I2: bounded ABOVE by now too;
    // the 900.0 tie passes): nV1's chain passes; nWillow (899.0), nV2 (50.0), the base roots
    // (0.1..0.3) and the FUTURE root nFuture (2000.0 > 1000.0) are outside.
    val last = wView(s, view(time = M4Filters.TimeRange.Last(100L)), now = Some(1000.0))
    assertEquals(ids(last), List(nV1, nDeep, nDeep2, nRunMirror))
    assert(!ids(last).contains(nFuture), "a future-born root is outside every rolling window")
    // Custom [898, 901]: nV1's chain AND nWillow (899.0); root order newest first.
    val custom = wView(s, view(time = M4Filters.TimeRange.Custom(898.0, 901.0)), now = Some(1000.0))
    assertEquals(ids(custom), List(nV1, nDeep, nDeep2, nRunMirror, nWillow))
    // The row's OWN birth never matters: deep-2 (own birth 902.0s) passes on its ROOT's 900.0.
    assert(ids(custom).contains(nDeep2))
    // Custom is an explicit [from, to]: a future root passes INSIDE it (no now bound applies).
    val futureWindow = wView(s,
      view(search = "n-future", time = M4Filters.TimeRange.Custom(1999.0, 2001.0)),
      now = Some(1000.0))
    assertEquals(ids(futureWindow), List(nFuture))
  }

  // ---- failed (incl. the marker rule) + unclaimed (root owner) -------------------

  test("failedOnly+unclaimedOnly: a failed unclaimed root passes, its runs do not") {
    val s = baseStore
    val page = wView(s, view(failedOnly = true, unclaimedOnly = true), now = Some(1000.0))
    // n-oak-a: Root, public status Failed => outcome "failed"; target conversation unowned.
    // Its runs carry no record => "unknown" => failedOnly excludes them.
    assertEquals(ids(page), List(a))
    // I2 status bypass: nRunMirror is a Run whose MIRRORED status is Failed — a Run carries
    // no state, so its outcome is "unknown" and failedOnly excludes it (both stores agree).
    assert(!ids(page).contains(nRunMirror))
    // Claim the target: the root owner is no longer unclaimed => empty. A FRESH claim at
    // the seed rev 7 SUCCEEDS at rev 8 (the MemoryStoreSpec fresh-claim precedent) — the
    // reply carries the ADVANCED rev, never the observed one.
    val outcome = s.submit(Command(forest, ana, CommandId("cmd-view-claim"),
      SyntheticSeed.targetConv, Intent.Claim(SyntheticSeed.targetRev)))
    assertEquals(outcome.reply, Reply.Claimed(SyntheticSeed.targetRev + 1))
    val afterClaim = wView(s, view(failedOnly = true, unclaimedOnly = true), now = Some(1000.0))
    assertEquals(ids(afterClaim), Nil)
  }

  test("failedOnly INCLUDES the ingest _failed >= _turn marker outcome and excludes the rest") {
    val s = MemoryStore()
    val T = 1_700_000_000.0
    def cid(n: Int): String = f"00000000-0000-0000-0000-${n}%012d"
    def canvas(n: Int): NodeId = NodeId("canvas:" + cid(n))
    def ev(id: String, node: NodeId, t: Double, kind: EventKind, data: EventData): IngestEvent =
      IngestEvent(EventId(id), node, t, kind, data, None, None)
    val batch = List(
      // canvasA: running + tool activity.
      ev("vf-create-a", canvas(90), T, EventKind.Create, EventData.fields(FieldsData(
        conversation = Some(cid(90)), metadata = Map(MetadataField.Workspace -> "oak")))),
      ev("vf-state-a", canvas(90), T + 1, EventKind.Activity, EventData.fields(FieldsData(
        state = Some(RunState.Running), activity = Some(RunActivity.Tool)))),
      // canvasB: turn (running) then a failed state => the marker wins over the turn.
      ev("vf-create-b", canvas(91), T, EventKind.Create, EventData.fields(FieldsData(
        conversation = Some(cid(91)), metadata = Map(MetadataField.Workspace -> "oak")))),
      ev("vf-turn-b", canvas(91), T + 1, EventKind.Turn, EventData.fields(FieldsData(
        state = Some(RunState.Running)))),
      ev("vf-fail-b", canvas(91), T + 2, EventKind.Outcome, EventData.fields(FieldsData(
        state = Some(RunState.Failed)))),
      // canvasC (I2 tie-break pin, mirrored in PgViewFilterSpec): an EQUAL-TIME NEWER TURN.
      // canvas(92)'s _turn clock (T+5, "vf-turn-c") ties its _failed clock (T+5,
      // "vf-fail-c") on time; "vf-turn-c" > "vf-fail-c" by code point, so the TURN wins the
      // tie-break and the outcome is the winning state clock (running), NOT failed. The
      // SQL mirror must compare failed.t STRICTLY greater than turn.t (`>=`-on-time-only
      // defeats exactly this tie-break).
      ev("vf-create-c", canvas(92), T, EventKind.Create, EventData.fields(FieldsData(
        conversation = Some(cid(92)), metadata = Map(MetadataField.Workspace -> "oak")))),
      ev("vf-fail-c", canvas(92), T + 5, EventKind.Outcome, EventData.fields(FieldsData(
        state = Some(RunState.Failed)))),
      ev("vf-turn-c", canvas(92), T + 5, EventKind.Turn, EventData.fields(FieldsData(
        state = Some(RunState.Running)))),
    )
    assertEquals(s.accept(forest, batch).isRight, true)
    val page = wView(s, view(failedOnly = true), now = Some(T + 10))
    // canvasB (marker >= turn => failed) + n-oak-a (public Failed status); root order:
    // the ingest canvases (birth ~1.7e12 millis) precede every seed root. canvas(92)'s
    // equal-time newer turn beats its _failed marker => running, excluded.
    assertEquals(ids(page), List(canvas(91), a))
    assert(!ids(page).contains(canvas(92)),
      "an equal-time turn with a larger clock key beats the _failed marker")
    // Activity: canvasA is "tool"; excluding it hides canvasA only.
    val toolExcluded = wView(s, view(excludedActions = Set("tool")), now = Some(T + 10))
    assert(!ids(toolExcluded).contains(canvas(90)))
    assert(ids(toolExcluded).contains(canvas(91)))
    // canvasB's activity is forced "idle" by the marker rule: excluding "idle" hides IT.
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

  test("grant loss takes effect on the unchanged watermark: no stale memo, scoped re-auth") {
    val s = baseStore
    val before = wView(s, view(search = "n-view"), now = Some(1000.0))
    // Root order birth DESC: nV1 (900000) + chain, nWillow (899000), nV2 (50000).
    assertEquals(ids(before), List(nV1, nDeep, nDeep2, nWillow, nV2))
    val headBefore = s.head(forest)
    assertEquals(s.revokeGrant(ana, SyntheticSeed.oak, StoreGrant.Read), true)
    assertEquals(s.head(forest), headBefore) // revocation does not advance the head
    // ana keeps willow: the oak view roots are gone, the willow row survives — and the
    // second read under the SAME head must not be served from any stale memo.
    val after = wView(s, view(search = "n-view"), now = Some(1000.0))
    assertEquals(ids(after), List(nWillow))
    val plainAfter = s.window(ana, forest, WindowRequest(anchor = None, after = 100))
    assertEquals(ids(plainAfter), List(nWillow))
    // Another actor never lost anything.
    val benView = wView(s, view(search = "n-view"), now = Some(1000.0), actor = ben)
    assertEquals(ids(benView), List(nV1, nDeep, nDeep2, nWillow, nV2))
    // Re-granting restores the rows on the same head (no poisoned cache entry either way).
    assertEquals(s.grantMembership(forest, ana, SyntheticSeed.oak, StoreGrant.Read), true)
    val restored = wView(s, view(search = "n-view"), now = Some(1000.0))
    assertEquals(ids(restored), List(nV1, nDeep, nDeep2, nWillow, nV2))
  }

  // ---- fresh clock on an unchanged watermark ---------------------------------------

  test("a FRESH injected now on the unchanged watermark changes the rolling result") {
    val s = baseStore
    val headBefore = s.head(forest)
    // Last(99): at now=100 the window is [1, 100] => only nV2 (50.0) is inside — nV1 (900.0)
    // and nWillow (899.0) are FUTURE relative to the clock (I2 upper bound) and the base
    // roots (0.1..0.3) are below it. At now=1000 it is [901, 1000] => NO fixture root start
    // passes (900.0/899.0/50.0/2000.0 are out). NO writes between the reads.
    val early = wView(s, view(time = M4Filters.TimeRange.Last(99L)), now = Some(100.0))
    val late = wView(s, view(time = M4Filters.TimeRange.Last(99L)), now = Some(1000.0))
    assertEquals(early.head, headBefore)
    assertEquals(late.head, headBefore) // unchanged watermark, different clock
    assertEquals(ids(early), List(nV2))
    assertEquals(ids(late), Nil)
  }

  // ---- folds + anchor --------------------------------------------------------------

  test("folds hide matching rows and an anchored match is a hit under the view") {
    val s = baseStore
    val folded = wView(s, view(search = "deep-2"), now = Some(1000.0),
      request = WindowRequest(anchor = None, after = 100, folds = Set(nV1)))
    assertEquals(ids(folded), Nil) // the match lives under the folded root
    val anchored = wView(s, view(search = "deep-2"), now = Some(1000.0),
      request = WindowRequest(anchor = Some(nDeep2), before = 0, after = 10))
    assertEquals(ids(anchored), List(nDeep2))
    assertEquals(anchored.anchorHit, true)
    // An anchor that does NOT match the view is not a row of the filtered window.
    val anchoredMismatch = wView(s, view(search = "deep-2"), now = Some(1000.0),
      request = WindowRequest(anchor = Some(b), before = 0, after = 10))
    assertEquals(anchoredMismatch.anchorHit, false)
    assert(!ids(anchoredMismatch).contains(b))
  }

  // ---- aggregate roots --------------------------------------------------------------

  test("aggregate detail applies the view to ROOTS (context-free far zoom)") {
    val s = baseStore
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
    val s = baseStore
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
    val s = baseStore
    // SyntheticForest carries n-maple-1 in maple; NO seeded actor holds a maple grant.
    val page = wView(s, view(search = "maple"), now = Some(1000.0))
    assertEquals(ids(page), Nil)
    assert(page.nodes.forall(n => !n.id.value.contains("maple")))
    // The same read under another actor is equally empty — the grant boundary, not the view.
    assertEquals(ids(wView(s, view(search = "maple"), now = Some(1000.0), actor = ben)), Nil)
  }

  // ---- AND composition ---------------------------------------------------------------

  test("AND composition: search + unclaimed + time all pass together, one fails alone") {
    val s = baseStore
    addFillers(s)
    val rare = NodeId("n-view-2-rare")
    // All three hold for every n-view-2 child (root start 50.0, unowned conversation).
    val all = wView(s, view(search = "n-view-2-r", unclaimedOnly = true,
      time = M4Filters.TimeRange.Custom(49.0, 51.0)), now = Some(1000.0))
    // 60 fillers + the rare row + the CONTEXT ancestor root row nV2 (I2: the root holds the
    // hits in its subtree even though the needle never matches its id).
    assertEquals(ids(all).length, 62)
    assertEquals(ids(all).head, nV2)
    assertEquals(ids(all).tail.head, NodeId("n-view-2-r0"))
    assertEquals(ids(all).last, rare)
    // One predicate failing alone empties the result (time window moves past the root start).
    val one = wView(s, view(search = "n-view-2-r", unclaimedOnly = true,
      time = M4Filters.TimeRange.Custom(51.0, 60.0)), now = Some(1000.0))
    assertEquals(ids(one), Nil)
  }