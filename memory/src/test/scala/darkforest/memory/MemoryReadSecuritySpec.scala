package darkforest.memory

import darkforest.core.*

/**
 * M2 read-algebra SECURITY tests over the deterministic reference interpreter (round 1:
 * tools/engine/m2-reads.md A1). Every negative case pins the EXPECTED fail-closed behavior and
 * carries a visible control so it cannot pass vacuously. Cases that red-pin a round-2 production
 * fix are marked "(A1.Fn)" — they stay red until the patch lands; the rest are preservation
 * controls that must stay green.
 *
 * Untrusted-anchor contract (A1.F4/F5): an anchor that is hidden / in a foreign or inaccessible
 * workspace / conversation-hidden must produce a response SHAPE-IDENTICAL to a never-was anchor
 * (window-start rows, anchorHit=false, anchorNeighbor=None, identical flags, identical topRoot).
 * Authorized-but-not-row anchors (folded / predicate-filtered) and removed (grave) anchors KEEP
 * their structural-neighbor semantics.
 */
class MemoryReadSecuritySpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val ben = SyntheticSeed.ben

  private val a = SyntheticForest.nodeA
  private val a1 = SyntheticForest.nodeA1
  private val a11 = SyntheticForest.nodeA11
  private val a2 = SyntheticForest.nodeA2
  private val b = SyntheticForest.nodeB
  private val b1 = SyntheticForest.nodeB1
  private val old = SyntheticForest.nodeOld
  private val secret = SyntheticForest.nodeSecret
  private val maple = SyntheticForest.nodeMaple
  private val neverWas = NodeId("n-never-was")

  /** Topology nodes created by these tests. */
  private val hiddenRun = NodeId("n-sec-hidden-run") // hidden run under n-oak-a-1
  private val leafUnderHidden = NodeId("n-sec-leaf-under-hidden") // visible run under the hidden run
  private val underHiddenRoot = NodeId("n-sec-under-hidden-root") // visible run under hidden root
  private val visibleChild = NodeId("n-sec-visible-child") // visible run with an event
  private val foreignWsRun = NodeId("n-sec-foreign-ws-run") // refused at write time

  private def store: MemoryStore = MemoryStore()

  private def ids(page: WindowPage): List[NodeId] = page.nodes.map(_.id)

  /** The shape a window page must expose — the equality surface for the no-oracle contract. */
  private def shape(p: WindowPage): (List[NodeId], Boolean, Option[NodeId], Boolean, Boolean, Option[NodeId]) =
    (ids(p), p.anchorHit, p.anchorNeighbor, p.hasMoreBefore, p.hasMoreAfter, p.topRoot)

  private def win(s: ForestReadStore, actor: ActorId, request: WindowRequest): WindowPage =
    s.window(actor, forest, request)

  private def addHiddenLeafTopology(s: MemoryStore, hiddenLeafCarrier: Boolean = true): Unit =
    // hidden run under a1 (severity 99 sorts it first among a1's would-be children)
    s.addNode(TreeNode(hiddenRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = true,
      birth = 130L, severity = 99L),
      List(HistoryEvent(1L, SyntheticSeed.targetConv, 99000L, "observer", """{"event":"hidden"}""")))
    if hiddenLeafCarrier then
      s.addNode(TreeNode(leafUnderHidden, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
        NodeKind.Run, Some(hiddenRun), ConversationStatus.Growing, archived = false, hidden = false,
        birth = 131L, severity = 1L),
        List(HistoryEvent(1L, SyntheticSeed.targetConv, 98000L, "observer", """{"event":"leaf"}""")))

  // ---- A1.F1: resolve must not skip hidden INTERMEDIATE ancestors ---------------------------

  test("resolve: visible leaf under a hidden run is Unavailable, never the root's conversation (A1.F1)") {
    val s = store
    addHiddenLeafTopology(s)
    // The hidden run itself and the leaf under it are both unavailable.
    assertEquals(s.resolve(ana, forest, hiddenRun), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, leafUnderHidden), ResolveResult.Unavailable: ResolveResult)
    // Visible controls: the parent run and the root resolve normally (no vacuity).
    assertEquals(s.resolve(ana, forest, a1), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
    assertEquals(s.resolve(ana, forest, a), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
    // Vacuity guard: WITHOUT the hidden carrier the leaf resolves — the refusal is caused by the
    // hidden intermediate ancestor, not by the test topology.
    val s2 = store
    s2.addNode(TreeNode(hiddenRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 130L, severity = 99L))
    s2.addNode(TreeNode(leafUnderHidden, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(hiddenRun), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 131L, severity = 1L))
    assertEquals(s2.resolve(ana, forest, leafUnderHidden), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
  }

  test("resolve: node under a hidden root is Unavailable; visible-root children resolve (control)") {
    val s = store
    s.addNode(TreeNode(underHiddenRoot, forest, SyntheticSeed.oak, SyntheticForest.secretConv,
      NodeKind.Run, Some(secret), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 310L, severity = 2L))
    assertEquals(s.resolve(ana, forest, underHiddenRoot), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, secret), ResolveResult.Unavailable: ResolveResult)
    // Window: the hidden root's child never appears as a row; the hidden root is not topRoot.
    val page = win(s, ana, WindowRequest(anchor = None, after = 100))
    assert(!ids(page).contains(underHiddenRoot))
    assert(!ids(page).contains(secret))
    assertEquals(page.topRoot, Some(b))
  }

  // ---- A1.F4: untrusted anchors must be unknown-equivalent (no position oracle) --------------

  test("window: hidden-run anchor and leaf-under-hidden anchor are unknown-equivalent (A1.F4)") {
    val s = store
    addHiddenLeafTopology(s)
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    // Rows: the hidden subtree contributes nothing (visible control — the fixture rows remain).
    assertEquals(ids(win(s, ana, WindowRequest(anchor = None, after = 100))),
      List(b, b1, a, a2, a1, a11, old))
    // The hidden anchor must not disclose its true slot (rows/neighbor/flags vs never-was).
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(hiddenRun), before = 2, after = 2, maxRows = 50))), unknown)
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(leafUnderHidden), before = 2, after = 2, maxRows = 50))), unknown)
    // Visible control: an authorized anchor that IS a row behaves normally (anchorHit true).
    val hit = win(s, ana, WindowRequest(anchor = Some(a2), before = 2, after = 2, maxRows = 50))
    assertEquals(hit.anchorHit, true)
    assertEquals(ids(hit).toSet.contains(a2), true)
  }

  test("window: foreign-workspace anchor is unknown-equivalent (control: memory already fail-closed)") {
    val s = store
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(maple), before = 2, after = 2, maxRows = 50))), unknown)
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(neverWas), before = 2, after = 2, maxRows = 50))), unknown)
    // Hidden root anchor (hidden node + hidden conversation) — same contract.
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(secret), before = 2, after = 2, maxRows = 50))), unknown)
  }

  test("window: PRESERVED semantics — folded anchor keeps its structural neighbor (A1.3 control)") {
    val s = store
    // Fold n-oak-a: its strict descendants fold out, its own row stays visible.
    val page = win(s, ana, WindowRequest(anchor = None, after = 100, folds = Set(a)))
    assertEquals(ids(page), List(b, b1, a, old))
    // Anchoring a folded-out run keeps the deterministic neighbor (preceding row preferred).
    val anchored = win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50, folds = Set(a)))
    assertEquals(anchored.anchorHit, false)
    assertEquals(anchored.anchorNeighbor, Some(a))
  }

  // ---- A1.F9: removed graves — visible keeps neighbor semantics, hidden is unknown-equivalent --

  test("window: removed VISIBLE anchor keeps structural neighbor; removed HIDDEN anchor is unknown-equivalent (A1.F9)") {
    val s = store
    // Visible removal: n-oak-a-1 (+ its child) — the grave position must still resolve to a
    // deterministic neighbor over the surviving rows (existing removed-anchor semantics).
    assertEquals(s.removeNode(a1), 2)
    val removedVisible = win(s, ana, WindowRequest(anchor = Some(a1), before = 2, after = 2, maxRows = 50))
    assertEquals(ids(removedVisible), List(a, a2, old))
    assertEquals(removedVisible.anchorHit, false)
    assertEquals(removedVisible.anchorNeighbor, Some(a2))
    // Unknown anchor differs (no neighbor) — the grave semantics are preserved, not vacuous.
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assert(unknown._3.isEmpty)

    // Hidden removal: the removed node was hidden — its grave must NOT disclose a position.
    val s2 = store
    s2.addNode(TreeNode(hiddenRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = true,
      birth = 130L, severity = 99L))
    assertEquals(s2.removeNode(hiddenRun), 1)
    val unknownS2 = shape(win(s2, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s2, ana, WindowRequest(anchor = Some(hiddenRun), before = 2, after = 2, maxRows = 50))), unknownS2)
  }

  test("graves: a re-added node does not inherit positional memory from an earlier removal") {
    val s = store
    // Remove a VISIBLE leaf (trusted grave retained), then re-add the SAME id as a HIDDEN node.
    assertEquals(s.removeNode(a11), 1)
    s.addNode(TreeNode(a11, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = true,
      birth = 131L, severity = 1L))
    // The hidden re-add gets no positional oracle: the node branch shadows the stale grave, and
    // the stale grave itself is dropped at add time (parity with PG).
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))), unknown)
    assertEquals(s.resolve(ana, forest, a11), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, a11, None, 10).events, Nil: List[HistoryEvent])
    // Double-removal: removing the hidden re-add again must leave NOTHING behind — the stale
    // grave from the FIRST removal was dropped at add time, so no position is disclosed.
    assertEquals(s.removeNode(a11), 1)
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))), unknown)
  }

  // ---- A1.F4/F6: aggregates exclude hidden data; latest visible authorized activity -----------

  test("aggregates: hidden grandchild events/counts excluded; visible sibling included (control)") {
    val s = store
    addHiddenLeafTopology(s) // hidden run (99000) + visible leaf (98000) under a1
    s.addNode(TreeNode(visibleChild, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 132L, severity = 7L),
      List(HistoryEvent(2L, SyntheticSeed.targetConv, 5000L, "observer", """{"event":"visible"}""")))
    val page = win(s, ana, WindowRequest(anchor = None, after = 100))
    // Hidden run and its leaf never appear as rows; the visible child does.
    assertEquals(ids(page), List(b, b1, a, a2, a1, visibleChild, a11, old))
    val byId = page.nodes.map(n => n.id -> n).toMap
    // descendantCount (authorized VISIBLE descendants): a2(1) + a1(1 + a11(1) + visibleChild(1))
    // = 4 — the hidden run and the leaf under it contribute NOTHING (the leaf hangs under the
    // HIDDEN run, which is excluded with its whole subtree).
    assertEquals(byId(a).descendantCount, 4)
    // latestActivity: the visible child's 5000 counts; the hidden subtree's 99000/98000 do not.
    assertEquals(byId(a).latestActivity, 5000L)
    assertEquals(byId(visibleChild).latestActivity, 5000L)
    assertEquals(byId(visibleChild).severity, 7L) // the visible row exposes its OWN severity
    // The hidden subtree's events are not readable.
    assertEquals(s.readHistory(ana, forest, hiddenRun, None, 10).events, Nil: List[HistoryEvent])
    assertEquals(s.readHistory(ana, forest, leafUnderHidden, None, 10).events, Nil: List[HistoryEvent])
    assertEquals(s.readHistory(ana, forest, visibleChild, None, 10).events.length, 1)
    // Vacuity guard: with the carrier VISIBLE, the same topology counts/includes it.
    val s2 = store
    s2.addNode(TreeNode(hiddenRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 130L, severity = 99L),
      List(HistoryEvent(1L, SyntheticSeed.targetConv, 99000L, "observer", "{}")))
    val page2 = win(s2, ana, WindowRequest(anchor = None, after = 100))
    val byId2 = page2.nodes.map(n => n.id -> n).toMap
    assertEquals(byId2(a).descendantCount, 4)
    assertEquals(byId2(a).latestActivity, 99000L)
  }

  // ---- A1.F8: anomalous cross-workspace topology is refused at write time ---------------------

  test("write: cross-workspace conversation/parent topology is refused, never stored (A1.F8)") {
    val s = store
    // Run in oak carrying a MAPLE conversation: refused (conversation workspace != node workspace).
    intercept[ReadRequestError] {
      s.addNode(TreeNode(foreignWsRun, forest, SyntheticSeed.oak, SyntheticSeed.mapleConv,
        NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = false,
        birth = 133L, severity = 1L))
    }
    assertEquals(s.resolve(ana, forest, foreignWsRun), ResolveResult.Unavailable: ResolveResult)
    assert(!ids(win(s, ana, WindowRequest(anchor = None, after = 100))).contains(foreignWsRun))
    // Run in oak under a MAPLE parent: refused (parent workspace != node workspace).
    val mapleRoot = NodeId("n-sec-maple-root")
    s.addNode(TreeNode(mapleRoot, forest, SyntheticSeed.maple, SyntheticSeed.mapleConv,
      NodeKind.Root, None, ConversationStatus.Failed, archived = false, hidden = false,
      birth = 260L, severity = 0L)) // harness writer: no actor grant check (documented M2 scope)
    val mapleChild = NodeId("n-sec-maple-child")
    intercept[ReadRequestError] {
      s.addNode(TreeNode(mapleChild, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
        NodeKind.Run, Some(mapleRoot), ConversationStatus.Growing, archived = false, hidden = false,
        birth = 134L, severity = 1L))
    }
    assertEquals(s.resolve(ana, forest, mapleChild), ResolveResult.Unavailable: ResolveResult)
    // Control: the same-workspace write succeeds and is visible.
    val okRun = NodeId("n-sec-ok-run")
    s.addNode(TreeNode(okRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 135L, severity = 1L))
    assert(ids(win(s, ana, WindowRequest(anchor = None, after = 100))).contains(okRun))
  }

  // ---- A1.6.5: the '/' path delimiter is refused at the store boundary -------------------------
  // The PostgreSQL projection joins ancestor ids into node_flat.path_ids with '/'; a slash-bearing
  // id would split into bogus segments that match no nodes row and could silently shorten the live
  // eligibility ancestry walk. Memory models ancestry as a parent linked-list (no joined string),
  // but ids cross the store/wire boundary, so the same shape is refused here for parity and
  // defense-in-depth (PG enforces it at its store boundary AND via the V5 CHECK constraint).

  test("write: slash-bearing node ids are refused at the store boundary (A1.6.5)") {
    val s = store
    intercept[ReadRequestError] {
      s.addNode(TreeNode(NodeId("n-sec/bad"), forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
        NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = false,
        birth = 150L, severity = 1L))
    }
    assertEquals(s.resolve(ana, forest, NodeId("n-sec/bad")), ResolveResult.Unavailable: ResolveResult)
    assert(!ids(win(s, ana, WindowRequest(anchor = None, after = 100))).contains(NodeId("n-sec/bad")))
    // Control: slash-free ids are accepted (no regression on accepted shapes).
    val okRun = NodeId("n-sec-ok-delimiter")
    s.addNode(TreeNode(okRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 152L, severity = 1L))
    assert(ids(win(s, ana, WindowRequest(anchor = None, after = 100))).contains(okRun))
  }

  // ---- A1.F4/F6/F10: conversation-hidden root (live-merged in memory) -------------------------

  private def conversationHiddenStore: MemoryStore =
    MemoryStore(initialConversations = SyntheticSeed.conversations.map { c =>
      if c.id == SyntheticSeed.otherOakConv then c.copy(hidden = true) else c
    } ++ SyntheticForest.extraConversations)

  test("window: conversation-hidden root subtree is invisible; its anchor is unknown-equivalent (A1.F4/F10)") {
    val s = conversationHiddenStore
    // Rows: the hidden conversation's root and run never appear; topRoot skips it.
    val page = win(s, ana, WindowRequest(anchor = None, after = 100))
    assertEquals(ids(page), List(a, a2, a1, a11, old))
    assertEquals(page.topRoot, Some(a))
    // Resolve + history fail closed through the live conversation merge.
    assertEquals(s.resolve(ana, forest, b1), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, b1, None, 10).events, Nil: List[HistoryEvent])
    // The conversation-hidden root's run must not disclose its position either.
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(b1), before = 2, after = 2, maxRows = 50))), unknown)
    // Vacuity guard: with the conversation VISIBLE the same anchor works normally.
    val s2 = store
    val normal = win(s2, ana, WindowRequest(anchor = Some(b1), before = 0, after = 1, maxRows = 50))
    assertEquals(normal.anchorHit, true)
    assert(ids(normal).contains(b1))
  }

  // ---- untrusted direct checks: resolve / history / aggregate anchors --------------------------

  test("direct checks: untrusted ids are denied everywhere, visible controls succeed") {
    val s = store
    // resolve: hidden / foreign / missing are Unavailable.
    assertEquals(s.resolve(ana, forest, secret), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, maple), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, neverWas), ResolveResult.Unavailable: ResolveResult)
    // history: same trio denies with empty pages.
    assertEquals(s.readHistory(ana, forest, secret, None, 10).events, Nil: List[HistoryEvent])
    assertEquals(s.readHistory(ana, forest, maple, None, 10).events, Nil: List[HistoryEvent])
    assertEquals(s.readHistory(ana, forest, neverWas, None, 10).events, Nil: List[HistoryEvent])
    // Aggregate detail: hidden/foreign anchors are unknown-equivalent; a visible ROOT anchor works.
    val aggUnknown = shape(win(s, ana, WindowRequest(anchor = None, after = 2, maxRows = 50, detail = WindowDetail.Aggregate)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(secret), after = 2, maxRows = 50, detail = WindowDetail.Aggregate))), aggUnknown)
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(maple), after = 2, maxRows = 50, detail = WindowDetail.Aggregate))), aggUnknown)
    val aggRoot = win(s, ana, WindowRequest(anchor = Some(b), after = 2, maxRows = 50, detail = WindowDetail.Aggregate))
    assertEquals(aggRoot.anchorHit, true)
    assert(ids(aggRoot).contains(b))
    // Visible controls: resolve(a) resolves; the full window keeps the fixture order.
    assertEquals(s.resolve(ana, forest, a), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
    assertEquals(ids(win(s, ana, WindowRequest(anchor = None, after = 100))),
      List(b, b1, a, a2, a1, a11, old))
  }

  test("ben (separately authorized) sees the same denials as ana on untrusted ids") {
    val s = store
    addHiddenLeafTopology(s)
    assertEquals(s.resolve(ben, forest, leafUnderHidden), ResolveResult.Unavailable: ResolveResult)
    val unknownBen = shape(win(s, ben, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ben, WindowRequest(anchor = Some(hiddenRun), before = 2, after = 2, maxRows = 50))), unknownBen)
    // Control: ben's visible window is unaffected.
    assert(ids(win(s, ben, WindowRequest(anchor = None, after = 100))).contains(a))
  }