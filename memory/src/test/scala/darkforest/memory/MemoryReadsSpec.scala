package darkforest.memory

import darkforest.core.*

/**
 * M2 read-algebra tests over the deterministic reference interpreter and the shared M2 fixture
 * (tools/engine/m2-reads.md §2). Expected row orders are HAND-AUTHORED from the fixture shape,
 * never read back from the implementation.
 */
class MemoryReadsSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben
  private val rae = SyntheticSeed.rae

  private val a = SyntheticForest.nodeA
  private val a1 = SyntheticForest.nodeA1
  private val a11 = SyntheticForest.nodeA11
  private val a2 = SyntheticForest.nodeA2
  private val b = SyntheticForest.nodeB
  private val b1 = SyntheticForest.nodeB1
  private val old = SyntheticForest.nodeOld
  private val secret = SyntheticForest.nodeSecret
  private val maple = SyntheticForest.nodeMaple

  /** The hand-authored full DFS row order (m2-reads.md §2). */
  private val fullOrder = List(b, b1, a, a2, a1, a11, old)

  private def store: MemoryStore = MemoryStore()

  private def ids(page: WindowPage): List[NodeId] = page.nodes.map(_.id)

  private def fullWindow(s: ForestReadStore = store, actor: ActorId = ana): WindowPage =
    s.window(actor, forest, WindowRequest(anchor = None, after = 100))

  test("full window: hand-authored order, aggregates, no hidden or foreign leakage") {
    val page = fullWindow()
    assertEquals(ids(page), fullOrder)
    assertEquals(page.head, 0L)
    assertEquals(page.hasMoreBefore, false)
    assertEquals(page.hasMoreAfter, false)
    assertEquals(page.anchorHit, false) // no anchor requested
    // No hidden node / foreign workspace data anywhere: no ids, counts, edges or revisions.
    val all = page.nodes.map(_.id)
    assert(!all.contains(secret))
    assert(!all.contains(maple))
    val byId = page.nodes.map(n => n.id -> n).toMap
    assertEquals(byId(a).descendantCount, 3)
    assertEquals(byId(b).descendantCount, 1)
    assertEquals(byId(a).latestActivity, 3000L)
    // Aggregates roll up to members: n-oak-b's subtree includes n-oak-b-1's 4200 event.
    assertEquals(byId(b).latestActivity, 4200L)
    assertEquals(byId(b1).latestActivity, 4200L)
    assertEquals(byId(a).claimRev, SyntheticSeed.targetRev)
    assertEquals(byId(a).owner, Ownership.Unowned: Ownership)
    // New-interface invariants: conversation pinning + newest visible root.
    assertEquals(page.nodes.map(_.conversationId).distinct.toSet,
      Set(SyntheticSeed.targetConv, SyntheticSeed.otherOakConv, SyntheticForest.oldConv))
    assertEquals(byId(a).conversationId, SyntheticSeed.targetConv)
    assertEquals(byId(a2).conversationId, SyntheticSeed.targetConv) // run pins its ROOT's conversation
    assertEquals(page.topRoot, Some(b))
    // Root order: newest birth first; child order: severity desc, birth asc, id asc.
    assertEquals(byId(a2).severity, 9L)
    assertEquals(ids(page).indexOf(a2) < ids(page).indexOf(a1), true)
  }

  test("meaningful predicate Failed && Unclaimed yields exactly the failed unclaimed root") {
    val page = store.window(ana, forest,
      WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed)))
    assertEquals(ids(page), List(a))
    // Archived predicate.
    val arch = store.window(ana, forest,
      WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Archived)))
    assertEquals(ids(arch), List(old))
  }

  test("per-view folds hide subtrees but keep the folded node visible") {
    val page = store.window(ana, forest,
      WindowRequest(anchor = None, after = 100, folds = Set(a)))
    assertEquals(ids(page), List(b, b1, a, old))
    // descendantCount is the STRUCTURAL authorized aggregate — a view's folds never reshape it.
    val folded = page.nodes.find(_.id == a).get
    assertEquals(folded.descendantCount, 3)
    // topRoot is visibility-only: folds and predicates never move it.
    assertEquals(page.topRoot, Some(b))
  }

  test("bidirectional window around an anchor: budgets, clipped edges, ancestor context") {
    val page = store.window(ana, forest,
      WindowRequest(anchor = Some(a1), before = 1, after = 1))
    assertEquals(ids(page), List(a2, a1, a11))
    assertEquals(page.anchorHit, true)
    assertEquals(page.hasMoreBefore, true)
    assertEquals(page.hasMoreAfter, true)
    val byId = page.nodes.map(n => n.id -> n).toMap
    // Parent outside the range => clipped edge + ancestor context (visible, not a row).
    assertEquals(byId(a2).edgeClipped, true)
    assertEquals(byId(a2).ancestorIds, List(a))
    assertEquals(byId(a11).ancestorIds, List(a)) // a1 is a row (context lists non-row ancestors only)
    assertEquals(byId(a11).edgeClipped, false)
  }

  test("removed anchor: deterministic nearest-neighbor fallback (preceding row preferred)") {
    val s = store
    assertEquals(s.removeNode(a1), 2) // a1 + a11 subtree
    val page = s.window(ana, forest, WindowRequest(anchor = Some(a1), before = 2, after = 2))
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, Some(a2))
    // Grave rank 4 with budgets 2/2 => rows [2,5) of [b, b1, a, a2, old].
    assertEquals(ids(page), List(a, a2, old))
  }

  test("severity reorder moves retained rows deterministically and journals + heads") {
    val s = store
    s.updateSeverity(a1, 20L)
    val page = fullWindow(s)
    assertEquals(ids(page), List(b, b1, a, a1, a11, a2, old))
    assertEquals(s.head(forest), 1L)
    assertEquals(s.journal(forest).map(_.op), List("severity"))
    // claim_rev is untouched by telemetry/topology.
    assertEquals(s.journal(forest).head.revAfter, s.journal(forest).head.revBefore)
  }

  test("new root appears newest-first; journal op node-upsert; head advances once") {
    val s = store
    s.addNode(TreeNode(NodeId("n-oak-new"), forest, SyntheticSeed.oak, SyntheticSeed.otherOakConv,
      NodeKind.Root, None, ConversationStatus.Growing, archived = false, hidden = false,
      birth = 500L, severity = 0L))
    val page = fullWindow(s)
    assertEquals(ids(page).head, NodeId("n-oak-new"))
    assertEquals(ids(page).tail, fullOrder)
    assertEquals(s.head(forest), 1L)
    assertEquals(s.journal(forest).map(_.op), List("node-upsert"))
  }

  test("M1 claim is immediately visible to M2 reads and changes predicate outcomes") {
    val s = store
    val out = s.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    assertEquals(out.reply, Reply.Claimed(8L))
    val page = fullWindow(s)
    val rowA = page.nodes.find(_.id == a).get
    assertEquals(rowA.owner, Ownership.Owned(ana))
    assertEquals(rowA.claimRev, 8L)
    // Failed && Unclaimed no longer matches the claimed conversation.
    val pred = s.window(ana, forest,
      WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed)))
    assertEquals(ids(pred), Nil)
    // Resolve pins the fresh revision.
    assertEquals(s.resolve(ana, forest, a11),
      ResolveResult.Resolved(SyntheticSeed.targetConv, 8L, Ownership.Owned(ana), ConversationStatus.Failed))
  }

  test("resolve: runs resolve to the nearest owning conversation; hidden/foreign are Unavailable") {
    val s = store
    assertEquals(s.resolve(rae, forest, a11),
      ResolveResult.Resolved(SyntheticSeed.targetConv, SyntheticSeed.targetRev,
        Ownership.Unowned, ConversationStatus.Failed))
    assertEquals(s.resolve(ben, forest, b1),
      ResolveResult.Resolved(SyntheticSeed.otherOakConv, 0L, Ownership.Unowned, ConversationStatus.Growing))
    assertEquals(s.resolve(ana, forest, secret), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, maple), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, NodeId("n-nope")), ResolveResult.Unavailable: ResolveResult)
  }

  test("paged history: NEWEST-FIRST keyset pages, scoped cursor, scope mismatch, independent denial") {
    val s = store
    // Newest first by (source_time, seq) DESC: 3000/2000 then 1000.
    val p1 = s.readHistory(rae, forest, a, None, 2)
    assertEquals(p1.events.map(_.sourceTime), List(3000L, 2000L))
    assertEquals(p1.events.map(_.seq), List(3L, 2L))
    assertEquals(p1.hasMore, true)
    assert(p1.nextCursor.isDefined)
    val p2 = s.readHistory(rae, forest, a, p1.nextCursor, 2)
    assertEquals(p2.events.map(_.sourceTime), List(1000L))
    assertEquals(p2.events.map(_.seq), List(1L))
    assertEquals(p2.hasMore, false)
    assertEquals(p2.nextCursor, None)
    // A cursor reused under a DIFFERENT limit is a scope mismatch, never silent data.
    intercept[CursorScopeMismatch](s.readHistory(rae, forest, a, p1.nextCursor, 3))
    // Oversized cursors are refused outright (never silently truncated).
    intercept[ReadRequestError](s.readHistory(rae, forest, a,
      Some(HistoryCursor("x" * (ReadPolicy.MaxCursorLength + 1))), 2))
    // Denial: foreign workspace node yields an empty page (no leak), independently of windows.
    val denied = s.readHistory(ana, forest, maple, None, 10)
    assertEquals(denied.events, Nil)
    assertEquals(denied.hasMore, false)
    // Invalid limit fails fast.
    intercept[ReadRequestError](s.readHistory(ana, forest, a, None, 0))
  }

  test("journal coverage / latest / wake contract; head stays the watermark") {
    val s = store
    assertEquals(s.journalCoverage(forest), 0L)
    s.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    val coverage = s.journalCoverage(forest)
    assert(coverage >= 1L)
    assertEquals(s.journalSince(forest, 0L, 10).map(_.op), List("claim"))
    assertEquals(s.journalSince(forest, coverage, 10), Nil)
    // Already-satisfied wake returns immediately.
    assertEquals(s.awaitJournalChange(forest, 0L, 1000L), true)
    // A concurrent change wakes a blocked waiter (LISTEN/notify analogue). A topology change is
    // journaled exactly like a claim; (a second claim here would be Blocked, not journaled).
    val t = new Thread(() => {
      Thread.sleep(100L)
      s.updateSeverity(a1, 42L)
      ()
    })
    t.start()
    assertEquals(s.awaitJournalChange(forest, coverage, 5000L), true)
    t.join()
    // Wake is a hint: coverage re-read in a fresh snapshot is the authority.
    assert(s.journalCoverage(forest) > coverage)
    assertEquals(s.head(forest), 2L)
  }

  test("keyed patch equivalence: diff/apply of an incremental change equals a fresh projection") {
    val s = store
    val before = fullWindow(s)
    s.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    s.updateSeverity(a1, 30L)
    val fresh = fullWindow(s)
    val patch = Projection.diff(before, fresh).getOrElse(fail("diff must exist within one plan"))
    val applied = Projection.apply(before.nodes, patch, before.planHash)
      .fold(e => fail(e.getMessage), identity)
    assertEquals(applied, fresh.nodes)
    // A patch across a plan change is a reset, never a silent apply.
    val otherPlan = s.window(ana, forest,
      WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Archived)))
    assertEquals(Projection.diff(before, otherPlan), None)
  }

  test("adjacent windows agree on overlap") {
    val s = store
    val w1 = s.window(ana, forest, WindowRequest(anchor = Some(a11), before = 3, after = 0))
    val w2 = s.window(ana, forest, WindowRequest(anchor = Some(old), before = 3, after = 0))
    val overlapFromW1 = w1.nodes.takeRight(3).map(_.id)
    val overlapFromW2 = w2.nodes.dropRight(1).map(_.id)
    assertEquals(overlapFromW1, overlapFromW2)
  }

  test("unknown anchor and validation limits fail deterministically") {
    val s = store
    // Never-seen anchor id: no node, no grave. A1.F4/F5 (security rounds 1-4): an untrusted or
    // never-seen anchor is degraded to the window-start shape — indistinguishable from requesting
    // no anchor at all (no neighbor, no positional oracle). This SUPERSEDES the pre-security
    // rank-0 "first-row neighbor" behavior; the full shape-equivalence contract is pinned by
    // MemoryReadSecuritySpec (A1.F4/F5) and the ReadConformance untrusted-anchor laws.
    val page = s.window(ana, forest, WindowRequest(anchor = Some(NodeId("n-never")), after = 3))
    val noAnchor = s.window(ana, forest, WindowRequest(anchor = None, after = 3))
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, noAnchor.anchorNeighbor) // degraded: identical to no anchor
    intercept[ReadRequestError](s.window(ana, forest, WindowRequest(anchor = None, after = 1, maxRows = 0)))
    intercept[ReadRequestError](s.window(ana, forest, WindowRequest(anchor = None, after = -1)))
    // Overflow bounds: budgets and anchor offsets are refused before any arithmetic.
    intercept[ReadRequestError](s.window(ana, forest,
      WindowRequest(anchor = None, after = 1, before = ReadPolicy.MaxPageLimit + 1)))
    intercept[ReadRequestError](s.window(ana, forest,
      WindowRequest(anchor = None, after = 1, anchorOffset = ReadPolicy.MaxAnchorOffset + 1)))
    intercept[ReadRequestError](s.updateSeverity(a, 5L)) // roots order by birth, not severity
  }

  test("aggregate detail: roots ONLY with real authorized aggregates; run anchor maps to its root") {
    val s = store
    val agg = s.window(ana, forest, WindowRequest(anchor = None, after = 100, detail = WindowDetail.Aggregate))
    assertEquals(ids(agg), List(b, a, old)) // roots only — no child rows
    val byId = agg.nodes.map(n => n.id -> n).toMap
    assertEquals(byId(b).descendantCount, 1) // real structural aggregate
    assertEquals(byId(a).descendantCount, 3)
    assertEquals(byId(b).latestActivity, 4200L)
    assertEquals(byId(a).latestActivity, 3000L)
    assertEquals(agg.topRoot, Some(b))
    // A Run anchor maps to its root in aggregate mode (the cluster expands via a full-detail follow-up).
    val anchored = s.window(ana, forest,
      WindowRequest(anchor = Some(a11), before = 1, after = 1, detail = WindowDetail.Aggregate))
    assertEquals(anchored.anchorHit, true) // root a is the mapped anchor row
    assert(anchored.nodes.forall(_.kind == NodeKind.Root))
  }

  test("covers: commit positions verify the journal range; gaps and overreach are refused") {
    val s = store
    assert(s.covers(forest, 0L, 0L)) // empty range
    s.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    assert(s.covers(forest, 0L, 1L))
    assert(s.covers(forest, 1L, 1L)) // empty range inside history
    assert(!s.covers(forest, 0L, 2L)) // beyond the committed head
    assert(!s.covers(forest, 1L, 2L))
    s.updateSeverity(a1, 11L)
    assert(s.covers(forest, 0L, 2L))
    assert(s.covers(forest, 1L, 2L))
    assert(!s.covers(forest, 0L, 3L))
    // Every journal row carries its commit position (never a sequence number).
    assertEquals(s.journal(forest).map(_.commitHead), List(1L, 2L))
  }

  test("hidden subtrees leak nothing: aggregates, counts and rows exclude hidden data") {
    val s = store
    // A hidden run WITH events under a: its activity must never surface through a's aggregates.
    s.addNode(TreeNode(NodeId("n-oak-hidden-run"), forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = true,
      birth = 130L, severity = 99L),
      List(HistoryEvent(7L, SyntheticSeed.targetConv, 99000L, "observer", "{}")))
    val page = fullWindow(s)
    assertEquals(ids(page), fullOrder) // hidden row never appears
    val byId = page.nodes.map(n => n.id -> n).toMap
    assertEquals(byId(a).latestActivity, 3000L) // hidden event (99000) excluded
    assertEquals(byId(a).descendantCount, 3) // hidden child excluded from the count
    // Direct history on the hidden node is denied independently.
    val denied = s.readHistory(rae, forest, NodeId("n-oak-hidden-run"), None, 10)
    assertEquals(denied.events, Nil)
    assertEquals(denied.hasMore, false)
  }

  test("cross-scope parent/child mismatches are refused, never stored") {
    val s = store
    // Run in maple workspace under an oak parent: refused.
    intercept[ReadRequestError](s.addNode(TreeNode(NodeId("n-bad-1"), forest, SyntheticSeed.maple,
      SyntheticSeed.mapleConv, NodeKind.Run, Some(b), ConversationStatus.Growing,
      archived = false, hidden = false, birth = 600L, severity = 0L)))
    // Oak run whose conversation lives in maple: refused.
    intercept[ReadRequestError](s.addNode(TreeNode(NodeId("n-bad-2"), forest, SyntheticSeed.oak,
      SyntheticSeed.mapleConv, NodeKind.Run, Some(b), ConversationStatus.Growing,
      archived = false, hidden = false, birth = 600L, severity = 0L)))
    // Neither bad node exists afterwards.
    assertEquals(s.resolve(ana, forest, NodeId("n-bad-1")), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, NodeId("n-bad-2")), ResolveResult.Unavailable: ResolveResult)
  }

  test("exact root rank for later-tree anchors under filters; repeated cold invalidation stays fresh") {
    val s = store
    // Anchor on the LAST root under a filter that matches only the FIRST root: the rank must
    // count filtered-out roots correctly (neighbor = the single eligible row, no seam gaps).
    val filtered = s.window(ana, forest, WindowRequest(
      anchor = Some(old), before = 1, after = 1,
      predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed)))
    assertEquals(ids(filtered), List(a))
    assertEquals(filtered.anchorHit, false)
    assertEquals(filtered.anchorNeighbor, Some(a))
    assertEquals(filtered.hasMoreBefore, false)
    assertEquals(filtered.hasMoreAfter, false)
    // Repeated cold invalidation: head changes must never serve a stale cached plan.
    val before = fullWindow(s)
    assertEquals(before.head, 0L)
    s.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    val after = fullWindow(s)
    assertEquals(after.head, 1L)
    assertEquals(after.nodes.find(_.id == a).get.claimRev, 8L)
    val again = fullWindow(s) // cache hit on the NEW head
    assertEquals(again.head, 1L)
    assertEquals(again.nodes, after.nodes)
    // Actor-safe caching: a second actor's identical-plan read is computed for ITS grants.
    val raePage = s.window(rae, forest, WindowRequest(anchor = None, after = 100))
    assertEquals(ids(raePage), fullOrder)
    assertEquals(raePage.head, 1L)
  }

  test("workspace scope narrows without leaking; reader sees the same authorized forest") {
    val s = store
    val scoped = s.window(ana, forest,
      WindowRequest(anchor = None, after = 100, workspaceScope = Some(SyntheticSeed.maple)))
    assertEquals(ids(scoped), Nil)
    val raePage = s.window(rae, forest, WindowRequest(anchor = None, after = 100))
    assertEquals(ids(raePage), fullOrder)
  }

  // ---- WindowEngine rank parity: rankNode/graveRank must span ALL
  // preceding ROOT spans — a predicate-mismatched root's MATCHING descendants precede later
  // roots' subtrees in DFS row order (totalRows/rowAt count every root's span). Hand-authored
  // against the §2 fixture (root order birth DESC: secret(hidden)/maple(no ana grant)/B/A
  // (Failed, mismatch)/old(Settled+archived, mismatch)); original grant/unknown-anchor rules
  // untouched. ----

  private val parityX = NodeId("n-parity-x")
  private val parityY = NodeId("n-parity-y")

  private def growingRun(id: NodeId, parent: NodeId, birth: Long): TreeNode =
    TreeNode(id, forest, SyntheticSeed.oak, SyntheticForest.oldConv, NodeKind.Run, Some(parent),
      ConversationStatus.Growing, archived = false, hidden = false, birth = birth, severity = 1L)

  test("parity: anchor under a mismatched root ranks behind that root's matching descendants") {
    val s = store
    // old (Settled+archived) mismatches {Growing}; its Growing child X is a row. A (Failed)
    // mismatches too, but its Growing descendants A2/A1/A11 ARE rows preceding X.
    s.addNode(growingRun(parityX, old, 60L))
    val page = s.window(ana, forest, WindowRequest(anchor = Some(parityX), before = 0, after = 0,
      predicates = Set(ReadPredicate.Growing)))
    assertEquals(ids(page), List(parityX))
    assertEquals(page.anchorHit, true)
    assertEquals(page.anchorNeighbor, None)
    assertEquals(page.hasMoreBefore, true)
    assertEquals(page.hasMoreAfter, false)
  }

  test("parity: removed root anchor's grave slot spans ALL preceding root spans") {
    val s = store
    s.removeNode(old) // trusted grave
    val page = s.window(ana, forest, WindowRequest(anchor = Some(old), before = 0, after = 0,
      predicates = Set(ReadPredicate.Growing)))
    assertEquals(ids(page), Nil)
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, Some(a11)) // rowAt(4): last row before old's slot
  }

  test("parity: depth-filtered non-root anchor's slot-adjacent neighbor spans ALL preceding roots") {
    val s = store
    s.addNode(growingRun(parityX, old, 60L))
    s.addNode(growingRun(parityY, parityX, 61L))
    val page = s.window(ana, forest, WindowRequest(anchor = Some(parityY), before = 0, after = 0,
      maxDepth = Some(1), predicates = Set(ReadPredicate.Growing)))
    // Y is depth-2 => filtered (maxDepth=1) => not a row; its DFS slot is after X (row 4).
    assertEquals(ids(page), Nil)
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, Some(parityX)) // rowAt(4) = X — slot-adjacent, preceding
  }

  // ---- Round-17 additive rank-parity controls (independent of the fixtures above). Each pins a
  // NONROW anchor whose DFS slot is filled by the first eligible FOLLOWING row (WindowEngine
  // hi = center+after+1): the neighbor is slot-adjacent PRECEDING-first, the page carries the
  // slot-filler + `after` following rows, and hasMoreAfter uses the +1 lookahead. Mirrored in
  // PgReadsSpec so BOTH stores are pinned to the same WindowEngine-expected values. ----

  test("parity: removed FIRST root's grave slot has no preceding row; neighbor is the following slot-filler") {
    val s = store
    assertEquals(s.removeNode(b), 2) // b + b1 subtree; b was the FIRST eligible root (birth 200)
    val page = s.window(ana, forest, WindowRequest(anchor = Some(b), before = 0, after = 1,
      predicates = Set(ReadPredicate.Growing)))
    // Growing rows after b's removal: a2, a1, a11 (a=Failed, old=Settled excluded). b's grave slot
    // is rank 0 => NO preceding row; neighbor = the slot-filler a2 = rowAt(0). The page carries the
    // slot-filler + `after`=1 following row (a1), with hasMoreAfter true via the +1 lookahead.
    assertEquals(ids(page), List(a2, a1))
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, Some(a2))
    assertEquals(page.hasMoreBefore, false)
    assertEquals(page.hasMoreAfter, true)
  }

  test("parity: removed interior leaf's grave slot prefers the preceding row with eligible rows on both sides") {
    val s = store
    assertEquals(s.removeNode(a2), 1) // a2 is a leaf; its grave slot sits between a and a1
    val page = s.window(ana, forest, WindowRequest(anchor = Some(a2), before = 1, after = 1))
    // No predicate: rows are b, b1, a, a1, a11, old. a2's grave slot is rank 3 (b, b1, a precede
    // it); the nonrow neighbor is the slot-adjacent PRECEDING row a (rowAt(2)), and the page carries
    // a (preceding) + a1 (slot-filler) + a11 (following) with hasMore on BOTH sides.
    assertEquals(ids(page), List(a, a1, a11))
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, Some(a))
    assertEquals(page.hasMoreBefore, true)
    assertEquals(page.hasMoreAfter, true)
  }

  test("parity: aggregate trusted-removal root grave uses the preceding eligible root as neighbor") {
    val s = store
    assertEquals(s.removeNode(a), 4) // a + a2 + a1 + a11 subtree; a was a Failed ROOT (birth 100)
    val page = s.window(ana, forest, WindowRequest(anchor = Some(a), before = 1, after = 1,
      detail = WindowDetail.Aggregate))
    // Aggregate roots (no predicate): b, old (a removed). a's root slot sits between b and old
    // (rank 1); the nonrow neighbor is the slot-adjacent PRECEDING root b (rank-1 preferred over
    // the rank slot-filler old). Page = b (preceding) + old (slot-filler).
    assertEquals(ids(page), List(b, old))
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, Some(b))
    assertEquals(page.hasMoreBefore, false)
    assertEquals(page.hasMoreAfter, false)
  }

  test("parity: aggregate removed-FIRST-root grave slot has no preceding root; neighbor is following") {
    val s = store
    assertEquals(s.removeNode(b), 2) // b + b1; b was the FIRST root (birth 200)
    val page = s.window(ana, forest, WindowRequest(anchor = Some(b), before = 0, after = 1,
      detail = WindowDetail.Aggregate))
    // Aggregate roots after b's removal: a, old. b's root slot is rank 0 => NO preceding root;
    // the nonrow neighbor is the FOLLOWING slot-filler a (eligibleRoots(0)). Page = a + old.
    assertEquals(ids(page), List(a, old))
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, Some(a))
    assertEquals(page.hasMoreBefore, false)
    assertEquals(page.hasMoreAfter, false)
  }
