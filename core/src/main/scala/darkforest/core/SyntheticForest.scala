package darkforest.core

/**
 * The M2 synthetic tree fixture (tools/engine/m2-reads.md §2), defined once so the memory and
 * PostgreSQL interpreters seed byte-for-byte identical data. Purely additive to the M1 seed:
 * no M1 conversation, membership, history or revision value changes. Synthetic only.
 *
 * Deterministic DFS row order for ana/ben/rae (no predicates, no folds):
 *   [n-oak-b, n-oak-b-1, n-oak-a, n-oak-a-2, n-oak-a-1, n-oak-a-1-1, n-oak-old]
 * `n-oak-secret` is hidden (conversation + node) and `n-maple-1` is outside every seeded
 * actor's grants, so neither ever appears — with no descendant, count, edge or revision leak.
 */
object SyntheticForest:

  val secretConv: ConversationId = ConversationId("conv-oak-secret")
  val oldConv: ConversationId    = ConversationId("conv-oak-old")

  /** Extra conversations (oak workspace; grants come from the M1 memberships). */
  def extraConversations: List[ConversationState] = List(
    ConversationState(
      id = secretConv, workspaceId = SyntheticSeed.oak, status = ConversationStatus.Growing,
      archived = false, hidden = true, ownership = Ownership.Unowned, claimRev = 0L,
    ),
    ConversationState(
      id = oldConv, workspaceId = SyntheticSeed.oak, status = ConversationStatus.Settled,
      archived = true, hidden = false, ownership = Ownership.Unowned, claimRev = 0L,
    ),
  )

  val nodeA: NodeId           = NodeId("n-oak-a")
  val nodeA1: NodeId          = NodeId("n-oak-a-1")
  val nodeA11: NodeId         = NodeId("n-oak-a-1-1")
  val nodeA2: NodeId          = NodeId("n-oak-a-2")
  val nodeB: NodeId           = NodeId("n-oak-b")
  val nodeB1: NodeId          = NodeId("n-oak-b-1")
  val nodeOld: NodeId         = NodeId("n-oak-old")
  val nodeSecret: NodeId      = NodeId("n-oak-secret")
  val nodeMaple: NodeId       = NodeId("n-maple-1")

  private def root(
      id: NodeId,
      conv: ConversationId,
      status: ConversationStatus,
      archived: Boolean,
      hidden: Boolean,
      birth: Long,
  ): TreeNode =
    TreeNode(id, SyntheticSeed.forestId, SyntheticSeed.oak, conv, NodeKind.Root, None,
      status, archived, hidden, birth, 0L)

  private def run(
      id: NodeId,
      parent: NodeId,
      conv: ConversationId,
      status: ConversationStatus,
      birth: Long,
      severity: Long,
  ): TreeNode =
    TreeNode(id, SyntheticSeed.forestId, SyntheticSeed.oak, conv, NodeKind.Run, Some(parent),
      status, archived = false, hidden = false, birth, severity)

  /** Node shape. Root status/archived are MIRRORED LIVE from conversations by the interpreters. */
  def nodes: List[TreeNode] = List(
    root(nodeSecret, secretConv, ConversationStatus.Growing, archived = false, hidden = true, birth = 300L),
    root(nodeB, SyntheticSeed.otherOakConv, ConversationStatus.Growing, archived = false, hidden = false, birth = 200L),
    run(nodeB1, nodeB, SyntheticSeed.otherOakConv, ConversationStatus.Growing, birth = 210L, severity = 0L),
    root(nodeA, SyntheticSeed.targetConv, ConversationStatus.Failed, archived = false, hidden = false, birth = 100L),
    run(nodeA2, nodeA, SyntheticSeed.targetConv, ConversationStatus.Growing, birth = 115L, severity = 9L),
    run(nodeA1, nodeA, SyntheticSeed.targetConv, ConversationStatus.Growing, birth = 110L, severity = 5L),
    run(nodeA11, nodeA1, SyntheticSeed.targetConv, ConversationStatus.Growing, birth = 120L, severity = 1L),
    root(nodeOld, oldConv, ConversationStatus.Settled, archived = true, hidden = false, birth = 50L),
    TreeNode(nodeMaple, SyntheticSeed.forestId, SyntheticSeed.maple, SyntheticSeed.mapleConv,
      NodeKind.Root, None, ConversationStatus.Failed, archived = false, hidden = false, birth = 250L, severity = 0L),
  )

  /** Readable per-node history (node_events / memory map), matching m2-reads.md §2. */
  def nodeEvents: Map[NodeId, List[HistoryEvent]] = Map(
    nodeA -> List(
      HistoryEvent(1L, SyntheticSeed.targetConv, 1000L, "observer", """{"event":"planted"}"""),
      HistoryEvent(2L, SyntheticSeed.targetConv, 2000L, "observer", """{"event":"run","run":"r1"}"""),
      HistoryEvent(3L, SyntheticSeed.targetConv, 3000L, "observer", """{"event":"failed","run":"r1"}"""),
    ),
    nodeB -> List(
      HistoryEvent(1L, SyntheticSeed.otherOakConv, 4000L, "observer", """{"event":"planted"}"""),
      HistoryEvent(2L, SyntheticSeed.otherOakConv, 4100L, "observer", """{"event":"run","run":"b1"}"""),
    ),
    nodeB1 -> List(
      HistoryEvent(1L, SyntheticSeed.otherOakConv, 4200L, "observer", """{"event":"tool","tool":"grep"}"""),
    ),
  )