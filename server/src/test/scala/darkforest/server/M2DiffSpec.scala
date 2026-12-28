package darkforest.server

import darkforest.screen.m2.ZoomStage
import darkforest.wire.{ClaimBadge, Counter, M2NodeRecord, M2PatchOp}
import darkforest.core.{ConversationId, ConversationStatus, ForestId, NodeId, NodeKind, Ownership, WindowNode, WindowPage}
import munit.FunSuite

/**
 * Deterministic unit tests for the keyed window diff (server/m2-contract.md §4):
 * slot-changing upserts, removals, claim badges, severity reorders (exact DFS placement
 * of displaced nodes), aggregate summaries and anchor loss. Pure function, no server, no
 * store. Offscreen NewRoots is derived in the session from a bounded roots-only probe and
 * the baseline root-key set (covered by M2ProtocolSpec), not by the pure diff.
 */
class M2DiffSpec extends FunSuite:

  private def record(
      id: String,
      slot: Int,
      depth: Int = 0,
      parent: Option[String] = None,
      severity: Int = 0,
      state: String = "Growing",
      claim: Option[ClaimBadge] = None,
      runs: Option[Int] = None,
      activity: Option[Int] = None,
      born: Double = 100.0,
  ): M2NodeRecord =
    M2NodeRecord(id, born, state, parent, Some(s"conv-$id"), None, "", depth, severity,
      slot, folded = false, None, runs, activity, claim)

  private val full = ZoomStage.Full

  // --- M7 REOPEN-OPEN-CONVERSATION: pure synthetic authorized-page fixtures (no store) ---

  private def wnode(
      id: String,
      conv: String,
      kind: NodeKind,
      parent: Option[String] = None,
      edgeClipped: Boolean = false,
      depth: Int = 0,
  ): WindowNode =
    WindowNode(
      id = NodeId(id),
      conversationId = ConversationId(conv),
      depth = depth,
      parentId = parent.map(NodeId(_)),
      kind = kind,
      status = ConversationStatus.Growing,
      archived = false,
      birth = 100L,
      severity = 0L,
      owner = Ownership.Unowned,
      claimRev = 0L,
      ancestorIds = Nil,
      edgeClipped = edgeClipped,
      descendantCount = 0,
      latestActivity = 0L,
    )

  private def wpage(nodes: List[WindowNode]): WindowPage =
    WindowPage(
      forestId = ForestId("f"),
      planHash = "h",
      nodes = nodes,
      anchorHit = false,
      anchorNeighbor = None,
      hasMoreBefore = false,
      hasMoreAfter = false,
      head = 1L,
      topRoot = None,
    )

  private def wparams(stage: ZoomStage): M2WindowParams =
    M2WindowParams(
      subId = "s",
      generation = Counter.of("0").get,
      anchor = None,
      before = 40,
      after = 40,
      depth = 3,
      layout = "indented",
      stage = stage,
      folds = Nil,
    )

  test("added and removed rows produce keyed upserts/removals in stable order") {
    val before = List(record("a", 0), record("b", 1))
    val after = List(record("a", 0), record("c", 1))
    val plan = M2Diff.diff(before, after, anchor = None, None, full)
    assertEquals(plan.operations, List(
      M2PatchOp.Remove("b"),
      M2PatchOp.Upsert(record("c", 1)),
    ))
    assertEquals(plan.anchorLost, None)
  }

  test("a slot change MOVES the row via upsert without a global re-sort") {
    val before = List(record("a", 0), record("b", 1))
    val after = List(record("b", 0), record("a", 1)) // same ids, slots exchanged
    val plan = M2Diff.diff(before, after, anchor = None, None, full)
    assertEquals(plan.operations, List(
      M2PatchOp.Upsert(record("b", 0)),
      M2PatchOp.Upsert(record("a", 1)),
    ))
  }

  test("operations are emitted in the NEW DFS order, including displaced nodes") {
    // b moves to the front (severity change); a and c shift one slot. The op groups must
    // follow the fresh page order b, a, c — never the old one.
    val before = List(
      record("a", 0, parent = Some("root"), severity = 1),
      record("b", 1, parent = Some("root"), severity = 2),
      record("c", 2, parent = Some("root"), severity = 3),
    )
    val after = List(
      record("b", 0, parent = Some("root"), severity = 0),
      record("a", 1, parent = Some("root"), severity = 1),
      record("c", 2, parent = Some("root"), severity = 3),
    )
    val plan = M2Diff.diff(before, after, anchor = None, None, full)
    val upsertOrder = plan.operations.collect { case M2PatchOp.Upsert(n) => n.id }
    assertEquals(upsertOrder, List("b", "a"), "upserts must follow the fresh DFS order")
    // b: slot+shape change => upsert; severity change => reorder whose `before` is the
    // row FOLLOWING it in the new order (a) — the client inserts immediately before it.
    assert(plan.operations.contains(M2PatchOp.Reorder("b", Some("root"), Some("a"), 0)),
      s"expected reorder(b, before=a) for the displaced node, got ${plan.operations}")
    // c unchanged: no op at all.
    assert(!plan.operations.exists {
      case M2PatchOp.Remove("c") => true
      case M2PatchOp.Upsert(n) if n.id == "c" => true
      case M2PatchOp.Reorder("c", _, _, _) => true
      case _ => false
    })
  }

  test("claim changes emit a dedicated claim op carrying owner and revision") {
    val before = List(record("a", 0, claim = Some(ClaimBadge(None, Counter.of("7").get))))
    val after = List(record("a", 0, claim = Some(ClaimBadge(Some("ana"), Counter.of("8").get))))
    val plan = M2Diff.diff(before, after, anchor = None, None, full)
    assertEquals(plan.operations, List(
      M2PatchOp.Claim("a", darkforest.wire.ClaimOwner.Owned("ana"), Counter.of("8").get),
    ))
  }

  test("a severity change of the LAST row reorders with before=null (client appends)") {
    val before = List(record("a", 0, parent = Some("root"), severity = 1),
      record("b", 1, parent = Some("root"), severity = 2))
    val after = List(record("b", 0, parent = Some("root"), severity = 2),
      record("a", 1, parent = Some("root"), severity = 9))
    val plan = M2Diff.diff(before, after, anchor = None, None, full)
    assert(plan.operations.contains(M2PatchOp.Reorder("a", Some("root"), None, 9)),
      s"expected reorder(a, before=null) for the last displaced row, got ${plan.operations}")
  }

  test("aggregate-stage count/activity changes emit summary ops") {
    val before = List(record("a", 0, runs = Some(2), activity = Some(100)))
    val after = List(record("a", 0, runs = Some(3), activity = Some(200)))
    val plan = M2Diff.diff(before, after, anchor = None, None, ZoomStage.Aggregate)
    assert(plan.operations.contains(M2PatchOp.Summary("a", 3, 200)), s"got ${plan.operations}")
    // At full stage the aggregate counts are NOT part of the row shape (they are only
    // carried by aggregate records): the same change yields no ops at all.
    val plan2 = M2Diff.diff(before, after, anchor = None, None, full)
    assert(!plan2.operations.exists { case M2PatchOp.Summary(_, _, _) => true; case _ => false })
    assertEquals(plan2.operations, Nil, "full stage ignores aggregate counts entirely")
  }

  test("anchor loss is announced with the deterministic neighbor only when retained before") {
    val before = List(record("anchor", 0), record("other", 1))
    val after = List(record("other", 0))
    val plan = M2Diff.diff(before, after,
      anchor = Some("anchor"), Some("other"), full)
    assertEquals(plan.anchorLost, Some(("anchor", Some("other"))))
    // An anchor that was never in the snapshot is not "lost" (nothing to compensate).
    val never = M2Diff.diff(before, after, anchor = Some("ghost"), None, full)
    assertEquals(never.anchorLost, None)
  }

  test("an empty diff yields no operations and no anchor loss") {
    val rows = List(record("a", 0), record("b", 1))
    val plan = M2Diff.diff(rows, rows, anchor = None, None, full)
    assertEquals(plan.operations, Nil)
    assertEquals(plan.anchorLost, None)
  }

  test("a row surviving in the fresh page is NEVER removed+re-added (no slot shift)") {
    // 'c' fell off the bounded window (the page cap pushed it out); a and b shifted up
    // one slot. Only the row that LEFT the page is removed exactly once — surviving
    // rows MOVE (upsert/reorder); they are never removed+re-added in the same patch,
    // which is what would shift the client's actual slots.
    val before = List(
      record("a", 0, parent = Some("root"), severity = 1),
      record("b", 1, parent = Some("root"), severity = 2),
      record("c", 2, parent = Some("root"), severity = 3),
    )
    val after = List(
      record("a", 0, parent = Some("root"), severity = 1),
      record("b", 1, parent = Some("root"), severity = 2),
    )
    val plan = M2Diff.diff(before, after, anchor = Some("a"), None, full)
    val removed = plan.operations.collect { case M2PatchOp.Remove(id) => id }
    assertEquals(removed, List("c"), "only the row that left the page is removed")
    val upserted = plan.operations.collect { case M2PatchOp.Upsert(n) => n.id }
    assertEquals(removed.intersect(upserted), Nil,
      "no surviving row may be removed AND re-added in the same patch")
  }

  test("an offscreen new root yields ZERO slot ops — count hint only (session-level)") {
    // The hot review issue: a deep view where the new root is NOT in the current page.
    // The pure diff sees the fresh page only — it must never invent an op for a node
    // outside it. The session announces such roots as a bounded NewRoots COUNT HINT
    // (roots-only probe + baseline root-key set difference); the real slot order and
    // the hasMore flags of the page are unaffected.
    val before = List(record("a", 0), record("b", 1))
    val after = List(record("a", 0), record("b", 1)) // identical: the new root is offscreen
    val plan = M2Diff.diff(before, after, anchor = Some("a"), None, full)
    assertEquals(plan.operations, Nil, "offscreen insertion produces no slot ops at all")
    assertEquals(plan.anchorLost, None)
  }

  test("partition links a distinct authorized child and an off-page-parent child, skips an ordinarily inherited one, and keeps conversation root-only") {
    val root = wnode("n-root", "conv-root", NodeKind.Root)
    val inherit = wnode("n-inherit", "conv-root", NodeKind.Run, parent = Some("n-root"), depth = 1)
    val distinct = wnode("n-distinct", "conv-other", NodeKind.Run, parent = Some("n-root"), depth = 1)
    val clipped = wnode("n-clipped", "conv-clipped", NodeKind.Run, parent = Some("n-offpage"), edgeClipped = true, depth = 1)
    val result = M2SnapshotPartition.partition(wpage(List(root, inherit, distinct, clipped)), wparams(ZoomStage.Full))
    val byId = result.all.map(r => r.id -> r).toMap
    // distinct OWN conversation vs its in-page parent => the override link rides
    assertEquals(byId("n-distinct").linkConversation, Some("conv-other"))
    // ordinarily inherited (same conversation as the parent) => NOT duplicated
    assertEquals(byId("n-inherit").linkConversation, None)
    // parent outside the bounded page (edgeClipped) => own authorized binding rides along
    assertEquals(byId("n-clipped").linkConversation, Some("conv-clipped"))
    // `conversation` stays ROOT-ONLY (children carry no conversation field)
    assertEquals(byId("n-root").conversation, Some("conv-root"))
    val childConvs = List(byId("n-inherit"), byId("n-distinct"), byId("n-clipped")).map(_.conversation)
    assertEquals(childConvs, List(None, None, None))
    // the geometry projection strips the link override (NO link fields on geometry)
    assertEquals(M2Records.toGeometryRecord(byId("n-distinct")).linkConversation, None)
  }

  test("aggregate stage carries NO child-link override (roots only)") {
    val root = wnode("n-root", "conv-root", NodeKind.Root)
    val distinct = wnode("n-distinct", "conv-other", NodeKind.Run, parent = Some("n-root"), depth = 1)
    val clipped = wnode("n-clipped", "conv-clipped", NodeKind.Run, parent = Some("n-offpage"), edgeClipped = true, depth = 1)
    val result = M2SnapshotPartition.partition(wpage(List(root, distinct, clipped)), wparams(ZoomStage.Aggregate))
    // aggregate bands are ROOTS ONLY, and a root never carries a link override
    assertEquals(result.all.map(_.id), List("n-root"))
    assertEquals(result.all.map(_.linkConversation), List(None))
  }

  test("a link-only delta upserts the row and preserves its claim (no spurious claim op)") {
    val claimed = ClaimBadge(Some("ana"), Counter.of("7").get)
    val before = record("n-distinct", 0, claim = Some(claimed))
    val after = before.copy(linkConversation = Some("conv-other"))
    val plan = M2Diff.diff(List(before), List(after), anchor = None, None, full)
    // ONLY linkConversation changed => exactly one Upsert carrying the full record
    assertEquals(plan.operations, List(M2PatchOp.Upsert(after)))
    // the upserted record still carries its claim AND the new link override
    val upserted = plan.operations.collect { case M2PatchOp.Upsert(n) => (n.linkConversation, n.claim) }
    assertEquals(upserted, List((Some("conv-other"), Some(claimed))))
    assert(!plan.operations.exists { case M2PatchOp.Claim(_, _, _) => true; case _ => false },
      "a link-only change must NOT emit a dedicated claim op")
  }