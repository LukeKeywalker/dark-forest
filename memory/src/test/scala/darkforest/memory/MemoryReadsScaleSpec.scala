package darkforest.memory

import darkforest.core.*
import scala.collection.mutable

/**
 * M2 scale evidence on the deterministic reference interpreter: a generated synthetic forest
 * (300 roots x 6 runs, one 60-deep branch, one 200-wide root) proves windows stay bounded in
 * time and structure — deep, wide and sparse — without materializing the forest per window.
 */
class MemoryReadsScaleSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  private val rootCount = 300
  private val runsPerRoot = 6
  private val deepDepth = 60
  private val wideChildren = 200

  private def buildStore(): MemoryStore =
    val nodesB = mutable.Buffer.empty[TreeNode]
    val convsB = mutable.Buffer.empty[ConversationState]
    for i <- 0 until rootCount do
      val rid = NodeId(s"n-m-root-$i")
      val cid = ConversationId(s"conv-m-$i")
      convsB += ConversationState(cid, SyntheticSeed.oak, ConversationStatus.Growing,
        archived = false, hidden = false, ownership = Ownership.Unowned, claimRev = 0L)
      nodesB += TreeNode(rid, forest, SyntheticSeed.oak, cid, NodeKind.Root, None,
        ConversationStatus.Growing, archived = false, hidden = false, birth = 100000L - i, severity = 0L)
      for j <- 0 until runsPerRoot do
        nodesB += TreeNode(NodeId(s"$rid-r$j"), forest, SyntheticSeed.oak, cid, NodeKind.Run,
          Some(rid), ConversationStatus.Growing, archived = false, hidden = false,
          birth = 1000L + i, severity = ((i * 5 + j * 11) % 19).toLong)
    // Deep branch under root 0.
    var prev = NodeId("n-m-root-0")
    for d <- 0 until deepDepth do
      val id = NodeId(s"n-m-root-0-deep-$d")
      nodesB += TreeNode(id, forest, SyntheticSeed.oak, ConversationId("conv-m-0"), NodeKind.Run,
        Some(prev), ConversationStatus.Growing, archived = false, hidden = false,
        birth = 2000L + d, severity = 1L)
      prev = id
    // Wide root 1.
    for j <- 0 until wideChildren do
      nodesB += TreeNode(NodeId(s"n-m-root-1-wide-$j"), forest, SyntheticSeed.oak,
        ConversationId("conv-m-1"), NodeKind.Run, Some(NodeId("n-m-root-1")),
        ConversationStatus.Growing, archived = false, hidden = false,
        birth = 1500L + j, severity = (j % 13).toLong)
    MemoryStore(
      initialConversations = SyntheticSeed.conversations ++ SyntheticForest.extraConversations ++ convsB.toList,
      initialNodes = SyntheticForest.nodes ++ nodesB.toList,
      initialNodeEvents = Map.empty,
    )

  test("deep anchor window is bounded and structurally sound") {
    val s = buildStore()
    val t0 = System.nanoTime()
    val page = s.window(ana, forest,
      WindowRequest(anchor = Some(NodeId(s"n-m-root-0-deep-${deepDepth - 1}")), before = 5, after = 5, maxRows = 50))
    val millis = (System.nanoTime() - t0) / 1000000
    println(s"[MemoryReadsScale] deep-anchor window: rows=${page.nodes.length} timeMs=$millis")
    assertEquals(page.nodes.length, 11)
    assertEquals(page.anchorHit, true)
    val deepest = page.nodes.find(_.id == NodeId(s"n-m-root-0-deep-${deepDepth - 1}")).get
    assertEquals(deepest.depth, deepDepth)
    assert(millis < 5000, s"deep window too slow: ${millis}ms")
  }

  test("wide and sparse windows stay bounded; invariants hold on the generated forest") {
    val s = buildStore()
    val wide = s.window(ana, forest,
      WindowRequest(anchor = Some(NodeId("n-m-root-1-wide-100")), before = 10, after = 10, maxRows = 50))
    assertEquals(wide.nodes.length, 21)
    // Structural invariants on a larger window: unique ids, ancestors visible, order total.
    val big = s.window(ana, forest, WindowRequest(anchor = None, after = 120, maxRows = 120))
    val idsList = big.nodes.map(_.id)
    assertEquals(idsList.distinct.length, idsList.length) // no duplicates
    val idSet = idsList.toSet
    big.nodes.foreach { n =>
      assert(n.ancestorIds.forall(idSet.contains), s"ancestor leak outside window: ${n.id.value}")
      assert(n.edgeClipped == n.parentId.exists(id => !idSet.contains(id)))
      assert(n.depth >= 0)
    }
    // Sparse: a predicate combination that matches nothing in the visible forest (the fixture's
    // Failed root is not Settled; the fixture's Settled root is not Failed).
    val none = s.window(ana, forest,
      WindowRequest(anchor = None, after = 50, predicates = Set(ReadPredicate.Failed, ReadPredicate.Settled)))
    assertEquals(none.nodes.length, 0)
    val t0 = System.nanoTime()
    s.window(ana, forest, WindowRequest(anchor = None, after = 120, maxRows = 120))
    val millis = (System.nanoTime() - t0) / 1000000
    println(s"[MemoryReadsScale] wide+big windows timeMs=$millis (budget 5000ms)")
    assert(millis < 5000)
  }