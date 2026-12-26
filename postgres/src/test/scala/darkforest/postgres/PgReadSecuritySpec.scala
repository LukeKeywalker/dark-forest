package darkforest.postgres

import darkforest.core.*
import java.sql.{Connection, DriverManager}

/**
 * M2 read-algebra SECURITY tests against REAL PostgreSQL (round 1: tools/engine/m2-reads.md A1).
 * Mirrors the memory interpreter's fail-closed pins and adds the PG-only live-mutation cases:
 * a conversation hidden AFTER the projection was built (test-only DB mutation — the projection
 * is a snapshot, reads must fail closed WITHOUT a refresh), grant revocation/restore, raw
 * cross-conversation topology, and orphan/inaccessible-parent resolve.
 *
 * Untrusted-anchor contract (A1.F4/F5): hidden / foreign / conversation-hidden anchors must be
 * shape-identical to a never-was anchor. Folded/filtered/removed-authorized anchors KEEP their
 * structural-neighbor semantics. Cases marked "(A1.Fn)" red-pin the round-2 production patch.
 */
class PgReadSecuritySpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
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

  private val hiddenRun = NodeId("n-sec-hidden-run")
  private val leafUnderHidden = NodeId("n-sec-leaf-under-hidden")
  private val underHiddenRoot = NodeId("n-sec-under-hidden-root")
  private val visibleChild = NodeId("n-sec-visible-child")
  private val foreignWsRun = NodeId("n-sec-foreign-ws-run")
  private val xConvRun = NodeId("n-x-conv")

  private def freshStore(): PgStore =
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  private def props: java.util.Properties =
    val p = new java.util.Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    p

  private def conn(): Connection =
    val c = DriverManager.getConnection(cfg.url, props)
    c.setAutoCommit(true)
    c

  /** Test-only DB mutation (sanctioned in round 1: live conversation-hidden / revocation / raw topology). */
  private def execRaw(sql: String): Unit =
    val c = conn()
    try using(c.createStatement())(_.execute(sql))
    finally c.close()

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case cc: AutoCloseable => cc.close()
      case _                 => ()

  private def ids(page: WindowPage): List[NodeId] = page.nodes.map(_.id)

  private def shape(p: WindowPage): (List[NodeId], Boolean, Option[NodeId], Boolean, Boolean, Option[NodeId]) =
    (ids(p), p.anchorHit, p.anchorNeighbor, p.hasMoreBefore, p.hasMoreAfter, p.topRoot)

  private def win(s: ForestReadStore, actor: ActorId, request: WindowRequest): WindowPage =
    s.window(actor, forest, request)

  private def addHiddenLeafTopology(s: PgStore): Unit =
    s.addNode(TreeNode(hiddenRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = true,
      birth = 130L, severity = 99L),
      List(HistoryEvent(1L, SyntheticSeed.targetConv, 99000L, "observer", """{"event":"hidden"}""")))
    s.addNode(TreeNode(leafUnderHidden, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(hiddenRun), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 131L, severity = 1L),
      List(HistoryEvent(1L, SyntheticSeed.targetConv, 98000L, "observer", """{"event":"leaf"}""")))

  // ---- A1.F1: resolve must not skip hidden INTERMEDIATE ancestors ---------------------------

  test("resolve: visible leaf under a hidden run is Unavailable (A1.F1)") {
    val s = freshStore()
    addHiddenLeafTopology(s)
    assertEquals(s.resolve(ana, forest, hiddenRun), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, leafUnderHidden), ResolveResult.Unavailable: ResolveResult)
    // Visible controls (no vacuity).
    assertEquals(s.resolve(ana, forest, a1), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
    assertEquals(s.resolve(ana, forest, a), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
    // Vacuity guard: without the hidden carrier the leaf resolves.
    val s2 = freshStore()
    s2.addNode(TreeNode(hiddenRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 130L, severity = 99L))
    s2.addNode(TreeNode(leafUnderHidden, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(hiddenRun), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 131L, severity = 1L))
    assertEquals(s2.resolve(ana, forest, leafUnderHidden), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
  }

  test("resolve: orphan and inaccessible parents must NOT become roots (A1.F2)") {
    val s = freshStore()
    // Test-only raw topology: a run whose parent row does not exist (no grave either).
    execRaw("""INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
                 status, archived, hidden, birth, severity)
              VALUES ('n-sec-orphan-run', 'main', 'oak', 'conv-oak-target', 'Run', 'n-sec-missing-parent',
                      'Growing', FALSE, FALSE, 130, 3)""")
    assertEquals(s.resolve(ana, forest, NodeId("n-sec-orphan-run")), ResolveResult.Unavailable: ResolveResult)
    // A run whose parent lives in a workspace the actor cannot read: the parent lookup fails the
    // grant check — the run must not silently resolve through its own (denormalized) conversation.
    execRaw("""INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
                 status, archived, hidden, birth, severity)
              VALUES ('n-sec-xws-run', 'main', 'oak', 'conv-oak-target', 'Run', 'n-maple-1',
                      'Growing', FALSE, FALSE, 131, 3)""")
    assertEquals(s.resolve(ana, forest, NodeId("n-sec-xws-run")), ResolveResult.Unavailable: ResolveResult)
    // Control: a well-formed run resolves.
    assertEquals(s.resolve(ana, forest, a), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
  }

  test("resolve: node under a hidden root is Unavailable (control)") {
    val s = freshStore()
    s.addNode(TreeNode(underHiddenRoot, forest, SyntheticSeed.oak, SyntheticForest.secretConv,
      NodeKind.Run, Some(secret), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 310L, severity = 2L))
    assertEquals(s.resolve(ana, forest, underHiddenRoot), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, secret), ResolveResult.Unavailable: ResolveResult)
    val page = win(s, ana, WindowRequest(anchor = None, after = 100))
    assert(!ids(page).contains(underHiddenRoot))
    assertEquals(page.topRoot, Some(b))
  }

  // ---- A1.F4: untrusted anchors must be unknown-equivalent -----------------------------------

  test("window: hidden-run and leaf-under-hidden anchors are unknown-equivalent (A1.F4)") {
    val s = freshStore()
    addHiddenLeafTopology(s)
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(ids(win(s, ana, WindowRequest(anchor = None, after = 100))),
      List(b, b1, a, a2, a1, a11, old))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(hiddenRun), before = 2, after = 2, maxRows = 50))), unknown)
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(leafUnderHidden), before = 2, after = 2, maxRows = 50))), unknown)
    // Visible control: an anchor that IS a row reports anchorHit.
    assertEquals(win(s, ana, WindowRequest(anchor = Some(a2), before = 2, after = 2, maxRows = 50)).anchorHit, true)
  }

  test("window: foreign-workspace and hidden-root anchors are unknown-equivalent (A1.F4)") {
    val s = freshStore()
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(maple), before = 2, after = 2, maxRows = 50))), unknown)
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(secret), before = 2, after = 2, maxRows = 50))), unknown)
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(neverWas), before = 2, after = 2, maxRows = 50))), unknown)
  }

  test("window: PRESERVED semantics — removed VISIBLE anchor keeps its structural neighbor (control)") {
    val s = freshStore()
    assertEquals(s.removeNode(a1), 2)
    val removedVisible = win(s, ana, WindowRequest(anchor = Some(a1), before = 2, after = 2, maxRows = 50))
    assertEquals(ids(removedVisible), List(a, a2, old))
    assertEquals(removedVisible.anchorHit, false)
    assertEquals(removedVisible.anchorNeighbor, Some(a2))
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assert(unknown._3.isEmpty) // the grave semantics are preserved, not vacuous
  }

  test("window: removed HIDDEN anchor is unknown-equivalent (A1.F9 — graves need hidden)") {
    val s = freshStore()
    s.addNode(TreeNode(hiddenRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = true,
      birth = 130L, severity = 99L))
    assertEquals(s.removeNode(hiddenRun), 1)
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(hiddenRun), before = 2, after = 2, maxRows = 50))), unknown)
  }

  test("graves: a removed VISIBLE grave is redacted once its conversation goes hidden (A1.F9 + ambient)") {
    val s = freshStore()
    // Remove a visible leaf: structurally trusted at removal -> grave retained WITH scope metadata.
    assertEquals(s.removeNode(a11), 1)
    // Control: the trusted grave keeps deterministic removed-anchor semantics (neighbor = a1).
    val removedTrusted = win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))
    assertEquals(removedTrusted.anchorHit, false)
    assertEquals(removedTrusted.anchorNeighbor, Some(a1))
    val unknownBefore = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assert(unknownBefore._3.isEmpty) // grave semantics are preserved, not vacuous
    // Test-only live mutation: hide the grave's conversation AFTER removal — the grave's recorded
    // scope (own + root conversation) must fail the CURRENT-authorization check at read time.
    execRaw("UPDATE conversations SET hidden = TRUE WHERE conversation_id = 'conv-oak-target'")
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))), unknown)
    // Restore (test hygiene): the trusted grave works again.
    execRaw("UPDATE conversations SET hidden = FALSE WHERE conversation_id = 'conv-oak-target'")
    val restored = win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))
    assertEquals(restored.anchorNeighbor, Some(a1))
  }

  test("graves: a re-added node does not inherit positional memory from an earlier removal") {
    val s = freshStore()
    // Remove a VISIBLE leaf (trusted grave retained), then re-add the SAME id as a HIDDEN node.
    assertEquals(s.removeNode(a11), 1)
    s.addNode(TreeNode(a11, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = true,
      birth = 131L, severity = 1L))
    // The hidden re-add gets no positional oracle: node branch shadows the (deleted) stale grave.
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))), unknown)
    assertEquals(s.resolve(ana, forest, a11), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, a11, None, 10).events, Nil: List[HistoryEvent])
    // Double-removal: removing the hidden re-add again must leave NOTHING behind — the stale
    // grave from the FIRST removal was dropped at add time, so no position is disclosed.
    assertEquals(s.removeNode(a11), 1)
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))), unknown)
  }

  test("graves: UNKNOWN (NULL) scope DEFAULTS TO DENY — pre-V4/legacy rows are redacted, not unconstrained") {
    val s = freshStore()
    // Control: a production grave carries explicit scope and keeps neighbor semantics.
    assertEquals(s.removeNode(a11), 1)
    val scoped = win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))
    assertEquals(scoped.anchorHit, false)
    assert(scoped.anchorNeighbor.isDefined)
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assert(unknown._3.isEmpty) // grave semantics preserved, not vacuous
    // Simulate a pre-V4 / legacy row: strip the scope metadata (NULL = unknown).
    execRaw(s"UPDATE node_graves SET own_conversation_id = NULL, root_conversation_id = NULL WHERE node_id = '${a11.value}'")
    // Round-4 grant: unknown scope DENIES — the anchor degrades to the exact never-seen shape.
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))), unknown)
  }

  test("window: a LIVE newly-hidden INTERMEDIATE conversation cannot leak its subtree from a stale projection (A1.F6 + round-4)") {
    val s = freshStore()
    // r1 under a (targetConv); r2 under r1 carrying its OWN conversation (conv-oak-other, same
    // workspace — the write path checks workspace identity, not conversation identity); r3 under
    // r2 (targetConv). r2 is an INTERMEDIATE ancestor of r3 — the stale-snapshot gap victim.
    val r1 = NodeId("n-sec-inter-r1")
    val r2 = NodeId("n-sec-inter-r2")
    val r3 = NodeId("n-sec-inter-r3")
    s.addNode(TreeNode(r1, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 140L, severity = 1L))
    s.addNode(TreeNode(r2, forest, SyntheticSeed.oak, SyntheticSeed.otherOakConv,
      NodeKind.Run, Some(r1), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 141L, severity = 1L))
    s.addNode(TreeNode(r3, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(r2), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 142L, severity = 1L),
      List(HistoryEvent(3L, SyntheticSeed.targetConv, 6000L, "observer", """{"event":"inter"}""")))
    // Control (vacuity): before the hide the whole chain is visible (projection current via addNode).
    assert(ids(win(s, ana, WindowRequest(anchor = None, after = 100))).contains(r3))
    // Test-only live mutation: hide r2's OWN conversation. chain_hidden is a stale snapshot.
    execRaw("UPDATE conversations SET hidden = TRUE WHERE conversation_id = 'conv-oak-other'")
    val after = ids(win(s, ana, WindowRequest(anchor = None, after = 100)))
    assert(!after.contains(r3),
      "r3 must not leak from a stale chain_hidden when an INTERMEDIATE conversation is hidden live")
    assert(!after.contains(r2), "r2 (own conversation hidden) must not leak")
    // r1 (targetConv; no hidden conversation on its path) stays visible — no over-refusal.
    assert(after.contains(r1), "r1 must stay visible (its conversation and ancestors are visible)")
    // Resolve/history fail closed through the per-hop conversation check (not the row filter).
    assertEquals(s.resolve(ana, forest, r3), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, r3, None, 10).events, Nil: List[HistoryEvent])
    // Restore (causation; the snapshot was never touched).
    execRaw("UPDATE conversations SET hidden = FALSE WHERE conversation_id = 'conv-oak-other'")
    assert(ids(win(s, ana, WindowRequest(anchor = None, after = 100))).contains(r3))
  }

  test("graves: a REVOKED-grave anchor degrades to never-seen in BOTH regular and aggregate branches") {
    val s = freshStore()
    assertEquals(s.removeNode(a11), 1) // trusted grave, explicit scope recorded
    // Control: while the grant holds, the grave keeps neighbor semantics.
    val scoped = win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))
    assert(scoped.anchorNeighbor.isDefined)
    // Test-only live mutation: revoke ana's Read grant on oak.
    execRaw("DELETE FROM membership_grants WHERE actor_id = 'ana' AND workspace_id = 'oak' AND permission = 'Read'")
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    // Regular branch: the grave anchor is no longer trusted (grant check fails) -> never-seen shape.
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(a11), before = 2, after = 2, maxRows = 50))), unknown)
    // Aggregate branch: identical degrade.
    val aggUnknown = shape(win(s, ana, WindowRequest(anchor = None, after = 2, maxRows = 50, detail = WindowDetail.Aggregate)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(a11), after = 2, maxRows = 50, detail = WindowDetail.Aggregate))), aggUnknown)
    // Restore (hygiene).
    execRaw("INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES ('main', 'ana', 'oak', 'Read')")
  }

  // ---- A1.F4/F5: aggregates -------------------------------------------------------------------

  test("aggregate: hidden descendant anchor is unknown-equivalent; visible root anchor works (A1.F5)") {
    val s = freshStore()
    s.addNode(TreeNode(hiddenRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = true,
      birth = 130L, severity = 99L))
    val aggUnknown = shape(win(s, ana, WindowRequest(anchor = None, after = 2, maxRows = 50, detail = WindowDetail.Aggregate)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(hiddenRun), after = 2, maxRows = 50, detail = WindowDetail.Aggregate))), aggUnknown)
    // Visible root anchor: normal aggregate behavior (anchorHit on its own root row).
    val aggRoot = win(s, ana, WindowRequest(anchor = Some(b), after = 2, maxRows = 50, detail = WindowDetail.Aggregate))
    assertEquals(aggRoot.anchorHit, true)
    assert(ids(aggRoot).contains(b))
  }

  test("aggregates: hidden grandchild events/counts excluded; visible sibling included (control)") {
    val s = freshStore()
    addHiddenLeafTopology(s)
    s.addNode(TreeNode(visibleChild, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 132L, severity = 7L),
      List(HistoryEvent(2L, SyntheticSeed.targetConv, 5000L, "observer", """{"event":"visible"}""")))
    val page = win(s, ana, WindowRequest(anchor = None, after = 100))
    assertEquals(ids(page), List(b, b1, a, a2, a1, visibleChild, a11, old))
    val byId = page.nodes.map(n => n.id -> n).toMap
    assertEquals(byId(a).descendantCount, 4) // a2 + a1 + a11 + visibleChild; hidden run + its leaf excluded
    assertEquals(byId(a).latestActivity, 5000L) // visible child's event; hidden 99000/98000 excluded
    assertEquals(byId(visibleChild).latestActivity, 5000L)
    assertEquals(s.readHistory(ana, forest, hiddenRun, None, 10).events, Nil: List[HistoryEvent])
    assertEquals(s.readHistory(ana, forest, leafUnderHidden, None, 10).events, Nil: List[HistoryEvent])
    assertEquals(s.readHistory(ana, forest, visibleChild, None, 10).events.length, 1)
    // Vacuity guard: with the carrier VISIBLE it counts/reports.
    val s2 = freshStore()
    s2.addNode(TreeNode(hiddenRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 130L, severity = 99L),
      List(HistoryEvent(1L, SyntheticSeed.targetConv, 99000L, "observer", "{}")))
    val byId2 = win(s2, ana, WindowRequest(anchor = None, after = 100)).nodes.map(n => n.id -> n).toMap
    assertEquals(byId2(a).descendantCount, 4)
    assertEquals(byId2(a).latestActivity, 99000L)
  }

  // ---- A1.F8: write-side invariants ------------------------------------------------------------

  test("write: cross-workspace conversation/parent topology is refused, never stored (A1.F8)") {
    val s = freshStore()
    intercept[ReadRequestError] {
      s.addNode(TreeNode(foreignWsRun, forest, SyntheticSeed.oak, SyntheticSeed.mapleConv,
        NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = false,
        birth = 133L, severity = 1L))
    }
    assertEquals(s.resolve(ana, forest, foreignWsRun), ResolveResult.Unavailable: ResolveResult)
    val mapleRoot = NodeId("n-sec-maple-root")
    s.addNode(TreeNode(mapleRoot, forest, SyntheticSeed.maple, SyntheticSeed.mapleConv,
      NodeKind.Root, None, ConversationStatus.Failed, archived = false, hidden = false,
      birth = 260L, severity = 0L))
    val mapleChild = NodeId("n-sec-maple-child")
    intercept[ReadRequestError] {
      s.addNode(TreeNode(mapleChild, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
        NodeKind.Run, Some(mapleRoot), ConversationStatus.Growing, archived = false, hidden = false,
        birth = 134L, severity = 1L))
    }
    assertEquals(s.resolve(ana, forest, mapleChild), ResolveResult.Unavailable: ResolveResult)
    val okRun = NodeId("n-sec-ok-run")
    s.addNode(TreeNode(okRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 135L, severity = 1L))
    assert(ids(win(s, ana, WindowRequest(anchor = None, after = 100))).contains(okRun))
  }

  // ---- A1.F6/F7: LIVE conversation-hidden after projection build (test-only DB mutation) -------

  test("window: conversation hidden AFTER projection build goes dark without refresh (A1.F6)") {
    val s = freshStore()
    // Visible control first: the b subtree is readable.
    val before = win(s, ana, WindowRequest(anchor = None, after = 100))
    assert(ids(before).contains(b))
    assert(ids(before).contains(b1))
    assertEquals(before.topRoot, Some(b))
    // Test-only live mutation: hide the conversation (the projection snapshot is NOT refreshed).
    execRaw("UPDATE conversations SET hidden = TRUE WHERE conversation_id = 'conv-oak-other'")
    val after = win(s, ana, WindowRequest(anchor = None, after = 100))
    assert(!ids(after).contains(b), "a live-hidden conversation's root row must not leak without refresh")
    assert(!ids(after).contains(b1), "a live-hidden conversation's run row must not leak without refresh")
    assert(after.topRoot != Some(b), "topRoot must skip a live-hidden conversation's root")
    // Resolve + history already fail closed through the LIVE conversation merge (controls).
    assertEquals(s.resolve(ana, forest, b), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, b1), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, b1, None, 10).events, Nil: List[HistoryEvent])
    // The separately-authorized actor (ben, also Read) sees the same darkness — hidden wins.
    val benAfter = win(s, ben, WindowRequest(anchor = None, after = 100))
    assert(!ids(benAfter).contains(b))
    // Visible content is unaffected (no over-refusal).
    assert(ids(after).contains(a))
    assert(ids(after).contains(a2))
    assertEquals(s.resolve(ana, forest, a), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
    // Un-hide restores visibility (proves causation; snapshot was never touched).
    execRaw("UPDATE conversations SET hidden = FALSE WHERE conversation_id = 'conv-oak-other'")
    val restored = win(s, ana, WindowRequest(anchor = None, after = 100))
    assert(ids(restored).contains(b))
    assert(ids(restored).contains(b1))
  }

  test("window/history: run under ANOTHER oak conversation goes dark when its own conversation is hidden (A1.F6/F7)") {
    val s = freshStore()
    // Test-only raw topology: a run under n-oak-a carrying conv-oak-other (same workspace — the
    // write-side invariant checks workspace identity, not conversation identity).
    execRaw("""INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
                 status, archived, hidden, birth, severity)
              VALUES ('n-x-conv', 'main', 'oak', 'conv-oak-other', 'Run', 'n-oak-a',
                      'Growing', FALSE, FALSE, 125, 3)""")
    execRaw("INSERT INTO node_events (node_id, source_time, kind, data) VALUES ('n-x-conv', 7000, 'observer', '{}')")
    // Bulk-import entry point: the raw rows become projection-visible through ONE rebuild.
    s.rebuildProjection(forest)
    // Control: before hiding, the run's row and its event are readable.
    val before = win(s, ana, WindowRequest(anchor = None, after = 100))
    assert(ids(before).contains(xConvRun))
    assertEquals(s.readHistory(ana, forest, xConvRun, None, 10).events.length, 1)
    // Test-only live mutation: hide the run's OWN conversation.
    execRaw("UPDATE conversations SET hidden = TRUE WHERE conversation_id = 'conv-oak-other'")
    val after = win(s, ana, WindowRequest(anchor = None, after = 100))
    assert(!ids(after).contains(xConvRun),
      "a run whose OWN conversation is hidden must not leak as a row (Run-level conversation merge)")
    assertEquals(s.readHistory(ana, forest, xConvRun, None, 10).events, Nil: List[HistoryEvent],
      "history must check the node's OWN conversation hidden flag, not only the root's")
    // Restore (test hygiene).
    execRaw("UPDATE conversations SET hidden = FALSE WHERE conversation_id = 'conv-oak-other'")
  }

  // ---- grants: live revocation/restore ----------------------------------------------------------

  test("grants: live Read-revocation darkens every read; restore brings it back (control)") {
    val s = freshStore()
    execRaw("DELETE FROM membership_grants WHERE actor_id = 'ana' AND workspace_id = 'oak' AND permission = 'Read'")
    val page = win(s, ana, WindowRequest(anchor = None, after = 100))
    assertEquals(ids(page), Nil: List[NodeId])
    assertEquals(page.topRoot, None: Option[NodeId])
    assertEquals(s.resolve(ana, forest, a), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, a, None, 10).events, Nil: List[HistoryEvent])
    // An anchored read with no grants is shape-identical to the start page (fail closed).
    val unknown = shape(win(s, ana, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(a), before = 2, after = 2, maxRows = 50))), unknown)
    // Separately-authorized control: ben is unaffected.
    assert(ids(win(s, ben, WindowRequest(anchor = None, after = 100))).nonEmpty)
    // Restore.
    execRaw("INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES ('main', 'ana', 'oak', 'Read')")
    assert(ids(win(s, ana, WindowRequest(anchor = None, after = 100))).contains(a))
  }

  // ---- untrusted direct checks ------------------------------------------------------------------

  test("direct checks: untrusted ids are denied everywhere, visible controls succeed") {
    val s = freshStore()
    assertEquals(s.resolve(ana, forest, secret), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, maple), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.resolve(ana, forest, neverWas), ResolveResult.Unavailable: ResolveResult)
    assertEquals(s.readHistory(ana, forest, secret, None, 10).events, Nil: List[HistoryEvent])
    assertEquals(s.readHistory(ana, forest, maple, None, 10).events, Nil: List[HistoryEvent])
    assertEquals(s.readHistory(ana, forest, neverWas, None, 10).events, Nil: List[HistoryEvent])
    val aggUnknown = shape(win(s, ana, WindowRequest(anchor = None, after = 2, maxRows = 50, detail = WindowDetail.Aggregate)))
    assertEquals(shape(win(s, ana, WindowRequest(anchor = Some(maple), after = 2, maxRows = 50, detail = WindowDetail.Aggregate))), aggUnknown)
    assertEquals(s.resolve(ana, forest, a), ResolveResult.Resolved(
      SyntheticSeed.targetConv, SyntheticSeed.targetRev, Ownership.Unowned, ConversationStatus.Failed))
    assertEquals(ids(win(s, ana, WindowRequest(anchor = None, after = 100))),
      List(b, b1, a, a2, a1, a11, old))
  }

  test("ben (separately authorized) sees the same denials as ana on untrusted ids") {
    val s = freshStore()
    addHiddenLeafTopology(s)
    assertEquals(s.resolve(ben, forest, leafUnderHidden), ResolveResult.Unavailable: ResolveResult)
    val unknownBen = shape(win(s, ben, WindowRequest(anchor = None, before = 2, after = 2, maxRows = 50)))
    assertEquals(shape(win(s, ben, WindowRequest(anchor = Some(hiddenRun), before = 2, after = 2, maxRows = 50))), unknownBen)
    assert(ids(win(s, ben, WindowRequest(anchor = None, after = 100))).contains(a))
  }

  // ---- A1.6.4: stored aggregates must not leak a conversation hidden AFTER the build -----------
  // node_flat.vdc / latest_activity are build-maintained snapshots. The V5 trigger repairs the
  // AFFECTED REGION (the conversation's rows + their ancestor chain) TRANSACTIONALLY on a real
  // hidden flip, so the corrected aggregates are observable BEFORE any rebuild and with zero
  // per-read cost. These pins red-pin the trigger: without it the stored count/activity keep
  // counting/timestamping the now-hidden subtree until a full rebuild.

  test("aggregates: conversation hidden live drops the subtree from the visible root's stored count+activity BEFORE any rebuild; restore returns them (A1.6.4)") {
    val s = freshStore()
    val aggRun = NodeId("n-sec-agg-run")
    val convOakAgg = ConversationId("conv-oak-agg")
    // Dedicated VISIBLE conversation in the SAME workspace (the write path checks workspace identity).
    execRaw(s"INSERT INTO conversations (forest_id, conversation_id, workspace_id, status, hidden) " +
      s"VALUES ('main', '${convOakAgg.value}', 'oak', 'Growing', FALSE)")
    s.addNode(TreeNode(aggRun, forest, SyntheticSeed.oak, convOakAgg,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 140L, severity = 1L),
      List(HistoryEvent(1L, convOakAgg, 999999L, "observer", """{"event":"agg"}""")))
    // Control (vacuity): the projection is current via addNode; the run counts + timestamps at root a.
    val beforePage = win(s, ana, WindowRequest(anchor = None, after = 100))
    val before = beforePage.nodes.map(n => n.id -> n).toMap
    assertEquals(before(a).descendantCount, 4) // a2 + a1 + a11 + aggRun
    assertEquals(before(a).latestActivity, 999999L)
    // Test-only live mutation: hide the run's OWN conversation. No rebuild; the snapshot is stale.
    execRaw(s"UPDATE conversations SET hidden = TRUE WHERE conversation_id = '${convOakAgg.value}'")
    val afterPage = win(s, ana, WindowRequest(anchor = None, after = 100))
    val after = afterPage.nodes.map(n => n.id -> n).toMap
    assertEquals(after(a).descendantCount, 3,
      "the hidden run must not be counted at the visible root before any rebuild (A1.6.4)")
    assertEquals(after(a).latestActivity, 3000L,
      "the hidden run's activity must not timestamp the visible root before any rebuild (A1.6.4)")
    assert(!ids(afterPage).contains(aggRun), "the hidden run's row must not leak")
    // Restore (causation): un-hiding returns the stored aggregates to their built values.
    execRaw(s"UPDATE conversations SET hidden = FALSE WHERE conversation_id = '${convOakAgg.value}'")
    val restored = win(s, ana, WindowRequest(anchor = None, after = 100)).nodes.map(n => n.id -> n).toMap
    assertEquals(restored(a).descendantCount, 4)
    assertEquals(restored(a).latestActivity, 999999L)
  }

  test("aggregates: a ROOT conversation hidden live darkens its subtree, leaks no stored aggregate, and does not over-refuse sibling roots (A1.6.4 root)") {
    val s = freshStore()
    val beforePage = win(s, ana, WindowRequest(anchor = None, after = 100))
    assertEquals(beforePage.nodes.map(n => n.id -> n).toMap.apply(a).descendantCount, 3) // a2 + a1 + a11
    // Test-only live mutation: hide a's OWN conversation (a is a ROOT; its runs share it).
    execRaw("UPDATE conversations SET hidden = TRUE WHERE conversation_id = 'conv-oak-target'")
    val afterPage = win(s, ana, WindowRequest(anchor = None, after = 100))
    val afterIds = ids(afterPage)
    assert(!afterIds.contains(a), "a live-hidden root row must not leak")
    assert(!afterIds.contains(a1) && !afterIds.contains(a2) && !afterIds.contains(a11),
      "the hidden root's subtree must not leak")
    // Sibling roots are unaffected (no over-refusal); the hidden root's aggregate is not surfaced.
    assert(afterIds.contains(b) && afterIds.contains(b1))
    assertEquals(afterPage.topRoot, Some(b))
    // Restore.
    execRaw("UPDATE conversations SET hidden = FALSE WHERE conversation_id = 'conv-oak-target'")
    val restoredPage = win(s, ana, WindowRequest(anchor = None, after = 100))
    assertEquals(restoredPage.nodes.map(n => n.id -> n).toMap.apply(a).descendantCount, 3)
    assert(ids(restoredPage).contains(a))
  }

  test("chain_hidden: an ancestor conversation hidden WHEN THE FLAT WAS BUILT and un-hidden live restores its subtree without a stale blocker, aggregates correct before any rebuild (A1.6.4 round-7)") {
    val s = freshStore()
    val hInter = NodeId("n-sec-h-inter")
    val hLeaf = NodeId("n-sec-h-leaf")
    val convHidden = ConversationId("conv-oak-hid")
    // A conversation created HIDDEN: the addNode projection refresh therefore stores chain_hidden
    // =TRUE for hInter AND (top-down) for hLeaf -- the "hidden when the flat was built" state that
    // a later un-hide must recover from WITHOUT a rebuild.
    execRaw(s"INSERT INTO conversations (forest_id, conversation_id, workspace_id, status, hidden) " +
      s"VALUES ('main', '${convHidden.value}', 'oak', 'Growing', TRUE)")
    // hInter (under a1) carries the hidden conversation; hLeaf (under hInter) is targetConv.
    s.addNode(TreeNode(hInter, forest, SyntheticSeed.oak, convHidden,
      NodeKind.Run, Some(a1), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 160L, severity = 3L),
      List(HistoryEvent(1L, convHidden, 8800L, "observer", """{"event":"hid"}""")))
    s.addNode(TreeNode(hLeaf, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(hInter), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 161L, severity = 2L))
    // Control: at build/refresh time the conversation was hidden -- the subtree is dark and the
    // stored aggregates exclude it (count 3; activity 3000 from a's own events only).
    val beforePage = win(s, ana, WindowRequest(anchor = None, after = 100))
    val beforeIds = ids(beforePage)
    assert(!beforeIds.contains(hInter) && !beforeIds.contains(hLeaf),
      "hidden-at-build subtree must be dark before the un-hide")
    val before = beforePage.nodes.map(n => n.id -> n).toMap
    assertEquals(before(a).descendantCount, 3) // a2 + a1 + a11; hInter/hLeaf excluded
    assertEquals(before(a).latestActivity, 3000L)
    // Live un-hide (causation): the projection is NOT rebuilt. The stale chain_hidden must NOT
    // block the subtree, and the aggregates must be correct BEFORE any rebuild.
    execRaw(s"UPDATE conversations SET hidden = FALSE WHERE conversation_id = '${convHidden.value}'")
    val afterPage = win(s, ana, WindowRequest(anchor = None, after = 100))
    val afterIds = ids(afterPage)
    assert(afterIds.contains(hInter),
      "an un-hid intermediate must be visible again (no stale chain_hidden blocker)")
    assert(afterIds.contains(hLeaf),
      "an un-hid descendant must be visible again (chain_hidden cleared top-down)")
    val after = afterPage.nodes.map(n => n.id -> n).toMap
    assertEquals(after(a).descendantCount, 5, "a2 + a1 + a11 + hInter + hLeaf, before any rebuild")
    assertEquals(after(a).latestActivity, 8800L, "hInter's event counts once visible")
  }

  // ---- A1.6.5: the '/' path delimiter must be refused at the store AND storage boundaries -------

  test("write: slash-bearing node ids are refused at the store boundary and the storage boundary (A1.6.5)") {
    val s = freshStore()
    // Store boundary: addNode refuses a '/' in the node id (the path_ids ancestor delimiter).
    intercept[ReadRequestError] {
      s.addNode(TreeNode(NodeId("n-sec/bad"), forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
        NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = false,
        birth = 150L, severity = 1L))
    }
    assertEquals(s.resolve(ana, forest, NodeId("n-sec/bad")), ResolveResult.Unavailable: ResolveResult)
    // Storage boundary: a direct insert with a '/' node_id violates the V5 CHECK constraint (loud).
    intercept[java.sql.SQLException] {
      execRaw("""INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
                    status, archived, hidden, birth, severity)
                 VALUES ('n-sec/bad-raw', 'main', 'oak', 'conv-oak-target', 'Run', 'n-oak-a',
                         'Growing', FALSE, FALSE, 151, 3)""")
    }
    // Control: slash-free ids are accepted (no regression on accepted shapes).
    // (conversation_id is deliberately NOT guarded: it is not a path_ids component, so a CHECK on
    //  it would be superfluous for path safety -- round-7 review.)
    val okRun = NodeId("n-sec-ok-delimiter")
    s.addNode(TreeNode(okRun, forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = false,
      birth = 152L, severity = 1L))
    assert(ids(win(s, ana, WindowRequest(anchor = None, after = 100))).contains(okRun))
  }