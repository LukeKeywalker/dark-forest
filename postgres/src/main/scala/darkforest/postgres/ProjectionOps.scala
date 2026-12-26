package darkforest.postgres

import java.sql.Connection
import scala.collection.mutable

import darkforest.core.{NodeId, NodeKind}

/**
 * The flattened DFS projection (`node_flat`) behind bounded PG window seeks — m2-reads.md
 * amendment §2.2. One row per node carrying its structural key (root sort key, sibling rank,
 * padded ancestor path), resolved hidden flags, and the hidden-aware aggregates (visible
 * descendant count, latest visible activity) the window rows report.
 *
 * Maintenance contract:
 *   - bulk import        -> [[rebuild]] once after all rows exist (harness entry point);
 *   - topology mutation  -> [[refreshAfterTopology]] rewrites ONLY the affected tree plus the
 *     ancestor aggregate chain; never a full rebuild per read;
 *   - event batch        -> [[refreshEventActivity]] recomputes latest_activity for the
 *     affected ancestor chain in one set-based statement.
 *
 * All writes run inside the caller's transaction (the M1 commit rule: journal/notify and
 * projection maintenance commit with the state change).
 */
object ProjectionOps:

  /** One projection row's computed shape (pre-write). */
  final case class FlatData(
      nodeId: NodeId,
      rootId: NodeId,
      rootSortKey: Long,
      workspaceId: String,
      conversationId: String,
      kind: NodeKind,
      parentId: Option[NodeId],
      depth: Int,
      siblingRank: Int,
      path: String,
      pathIds: String,
      hidden: Boolean,
      chainHidden: Boolean,
      birth: Long,
      severity: Long,
      status: String,
      archived: Boolean,
      vdc: Int,
      latestActivity: Long,
  )

  private final case class NodeRec(
      id: NodeId,
      conversationId: String,
      workspaceId: String,
      kind: NodeKind,
      parentId: Option[NodeId],
      birth: Long,
      severity: Long,
      hidden: Boolean,
      status: String,
      archived: Boolean,
  )

  private final case class Model(
      nodes: Map[NodeId, NodeRec],
      resolvedHidden: Map[NodeId, Boolean],
      roots: List[NodeRec],
      children: Map[NodeId, List[NodeRec]],
      eventMax: Map[NodeId, Long],
  )

  private final class Acc(
      val rootId: NodeId,
      val rootSortKey: Long,
      val depth: Int,
      val rank: Int,
      val path: String,
      val pathIds: String,
      val hidden: Boolean,
      val chainHidden: Boolean,
  ):
    var vdc: Int = 0
    var act: Long = 0L

  private def pad(rank: Int): String = f"$rank%09d"

  private def loadModel(conn: Connection, forestId: String): Model =
    val nodes = mutable.Map.empty[NodeId, NodeRec]
    val ns = conn.prepareStatement(
      """SELECT node_id, conversation_id, workspace_id, kind, parent_id, birth, severity,
        |       hidden, status, archived
        |FROM nodes WHERE forest_id = ?""".stripMargin)
    ns.setString(1, forestId)
    val nrs = ns.executeQuery()
    while nrs.next() do
      val id = NodeId(nrs.getString(1))
      nodes(id) = NodeRec(
        id,
        nrs.getString(2),
        nrs.getString(3),
        NodeKind.valueOf(nrs.getString(4)),
        Option(nrs.getString(5)).map(NodeId.apply),
        nrs.getLong(6),
        nrs.getLong(7),
        nrs.getBoolean(8),
        nrs.getString(9),
        nrs.getBoolean(10),
      )
    nrs.close()

    val cs = conn.prepareStatement(
      "SELECT conversation_id, hidden FROM conversations WHERE forest_id = ?")
    cs.setString(1, forestId)
    val crs = cs.executeQuery()
    val convHidden = mutable.Set.empty[String]
    while crs.next() do if crs.getBoolean(2) then convHidden.add(crs.getString(1))
    crs.close()

    // node_events has no forest_id; scope by joining the forest's node ids (node ids are unique).
    val es = conn.prepareStatement(
      """SELECT e.node_id, MAX(e.source_time) FROM node_events e
         |JOIN nodes n ON n.node_id = e.node_id
         |WHERE n.forest_id = ? GROUP BY e.node_id""".stripMargin)
    es.setString(1, forestId)
    val ers = es.executeQuery()
    val eventMax = mutable.Map.empty[NodeId, Long]
    while ers.next() do eventMax(NodeId(ers.getString(1))) = ers.getLong(2)
    ers.close()

    // A1.F6 (ALL kinds): a node is hidden by its own flag OR by ANY conversation it belongs to —
    // for a Root that is its conversation; for a Run, its own conversation_id (equal to its
    // root's for well-formed data). Keeping this live in the projection means a rebuild or
    // affected-tree refresh never leaves a conversation-hidden row visible: the node_flat cache
    // must not surface hidden rows from a stale snapshot. Reads ADDITIONALLY check the node's own
    // and root conversations LIVE (eligibility joins), so a conversation hidden AFTER the last
    // refresh goes dark without one either.
    def resolvedHidden(n: NodeRec): Boolean =
      n.hidden || convHidden.contains(n.conversationId)

    // Record-level mirrors of ReadPolicy's total orders (roots: birth DESC, id ASC;
    // children: severity DESC, birth ASC, id ASC) — one implementation per interpreter.
    def recRootBefore(a: NodeRec, b: NodeRec): Boolean =
      if a.birth != b.birth then a.birth > b.birth else a.id.value < b.id.value
    def recChildBefore(a: NodeRec, b: NodeRec): Boolean =
      if a.severity != b.severity then a.severity > b.severity
      else if a.birth != b.birth then a.birth < b.birth
      else a.id.value < b.id.value
    val rootList = nodes.values
      .filter(_.kind == NodeKind.Root)
      .toList
      .sortWith(recRootBefore)
    val childMap = mutable.Map.empty[NodeId, List[NodeRec]]
    nodes.values.filter(_.kind == NodeKind.Run).groupBy(_.parentId).foreach { case (pid, kids) =>
      childMap(pid.get) = kids.toList.sortWith(recChildBefore)
    }
    Model(
      nodes.toMap,
      nodes.view.mapValues(resolvedHidden).toMap,
      rootList,
      childMap.toMap,
      eventMax.toMap,
    )

  /** Full DFS structural computation: paths/ranks/depths (BFS) then hidden-aware aggregates
   *  (reverse BFS order guarantees children before parents). O(N) in memory; the DB writes
   *  remain scoped to the affected region by the callers. */
  private def computeAll(model: Model, forestId: String): List[FlatData] =
    val acc = mutable.LinkedHashMap.empty[NodeId, Acc]
    val order = mutable.ArrayBuffer.empty[NodeId]
    model.roots.foreach: r =>
      val h = model.resolvedHidden(r.id)
      acc(r.id) = new Acc(r.id, -r.birth, 0, 1, "", r.id.value, h, h)
      order += r.id
    var i = 0
    while i < order.length do
      val pid = order(i)
      i += 1
      val pa = acc(pid)
      var rank = 1
      model.children.getOrElse(pid, Nil).foreach: c =>
        val h = model.resolvedHidden(c.id)
        val childPath = if pa.path.isEmpty then pad(rank) else pa.path + "." + pad(rank)
        acc(c.id) = new Acc(
          pa.rootId, pa.rootSortKey, pa.depth + 1, rank, childPath,
          pa.pathIds + "/" + c.id.value, h, pa.chainHidden || h,
        )
        order += c.id
        rank += 1
    var j = order.length - 1
    while j >= 0 do
      val n = order(j)
      j -= 1
      val a = acc(n)
      var v = 0
      var act = if a.hidden then 0L else model.eventMax.getOrElse(n, 0L)
      model.children.getOrElse(n, Nil).foreach: c =>
        val ca = acc(c.id)
        if !ca.hidden then
          v += 1 + ca.vdc
          if ca.act > act then act = ca.act
      a.vdc = v
      a.act = act
    order.toList.map: id =>
      val a = acc(id)
      val rec = model.nodes(id)
      FlatData(
        id, a.rootId, a.rootSortKey, rec.workspaceId, rec.conversationId, rec.kind,
        rec.parentId, a.depth, a.rank, a.path, a.pathIds, a.hidden, a.chainHidden,
        rec.birth, rec.severity, rec.status, rec.archived, a.vdc, a.act,
      )

  private def insertRows(conn: Connection, forestId: String, rows: List[FlatData]): Unit =
    val ins = conn.prepareStatement(
      """INSERT INTO node_flat (forest_id, node_id, root_id, root_sort_key, workspace_id,
        |                       conversation_id, kind, parent_id, depth, sibling_rank, path,
        |                       path_ids, hidden, chain_hidden, birth, severity, status,
        |                       archived, vdc, latest_activity)
        |VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""".stripMargin)
    rows.foreach: r =>
      ins.setString(1, forestId)
      ins.setString(2, r.nodeId.value)
      ins.setString(3, r.rootId.value)
      ins.setLong(4, r.rootSortKey)
      ins.setString(5, r.workspaceId)
      ins.setString(6, r.conversationId)
      ins.setString(7, r.kind.toString)
      ins.setString(8, r.parentId.map(_.value).orNull)
      ins.setInt(9, r.depth)
      ins.setInt(10, r.siblingRank)
      ins.setString(11, r.path)
      ins.setString(12, r.pathIds)
      ins.setBoolean(13, r.hidden)
      ins.setBoolean(14, r.chainHidden)
      ins.setLong(15, r.birth)
      ins.setLong(16, r.severity)
      ins.setString(17, r.status)
      ins.setBoolean(18, r.archived)
      ins.setInt(19, r.vdc)
      ins.setLong(20, r.latestActivity)
      ins.addBatch()
    ins.executeBatch()
    ins.close()

  /** Bulk-import entry point: rebuild the ENTIRE forest projection once, after all node/event
   *  rows exist (harness function per m2-reads.md amendment §2.2). */
  def rebuild(conn: Connection, forestId: String): Unit =
    val model = loadModel(conn, forestId)
    val all = computeAll(model, forestId)
    val del = conn.prepareStatement("DELETE FROM node_flat WHERE forest_id = ?")
    del.setString(1, forestId)
    del.executeUpdate()
    del.close()
    insertRows(conn, forestId, all)

  /** Topology-maintenance entry point: rewrite ONLY the affected tree (the subtree under
   *  `parentHint`, ranks/paths/aggregates recomputed) plus the ancestor aggregate chain.
   *  `parentHint = None` means a root-level change (upsert the touched root row, or delete
   *  rows for `removedIds`). Never a full rebuild per read. */
  def refreshAfterTopology(
      conn: Connection,
      forestId: String,
      parentHint: Option[NodeId],
      removedIds: List[NodeId] = Nil,
  ): Unit =
    val model = loadModel(conn, forestId)
    val all = computeAll(model, forestId)
    parentHint match
      case None =>
        // Root-level change: delete removed root rows; upsert the surviving/touched root rows
        // (roots are few; root order is by birth, so no sibling re-ranking exists at this level).
        if removedIds.nonEmpty then
          val del = conn.prepareStatement(
            "DELETE FROM node_flat WHERE forest_id = ? AND node_id = ANY(?)")
          del.setString(1, forestId)
          del.setArray(2, conn.createArrayOf("text", removedIds.map(_.value).toArray.asInstanceOf[Array[Object]]))
          del.executeUpdate()
          del.close()
        val upsertable = all.filter(_.parentId.isEmpty)
        if upsertable.nonEmpty then
          val upd = conn.prepareStatement(
            """INSERT INTO node_flat (forest_id, node_id, root_id, root_sort_key, workspace_id,
              |                       conversation_id, kind, parent_id, depth, sibling_rank, path,
              |                       path_ids, hidden, chain_hidden, birth, severity, status,
              |                       archived, vdc, latest_activity)
              |VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
              |ON CONFLICT (forest_id, node_id) DO UPDATE SET
              |  root_id = EXCLUDED.root_id, root_sort_key = EXCLUDED.root_sort_key,
              |  workspace_id = EXCLUDED.workspace_id, conversation_id = EXCLUDED.conversation_id,
              |  kind = EXCLUDED.kind, parent_id = EXCLUDED.parent_id, depth = EXCLUDED.depth,
              |  sibling_rank = EXCLUDED.sibling_rank, path = EXCLUDED.path,
              |  path_ids = EXCLUDED.path_ids, hidden = EXCLUDED.hidden,
              |  chain_hidden = EXCLUDED.chain_hidden, birth = EXCLUDED.birth,
              |  severity = EXCLUDED.severity, status = EXCLUDED.status,
              |  archived = EXCLUDED.archived, vdc = EXCLUDED.vdc,
              |  latest_activity = EXCLUDED.latest_activity""".stripMargin)
          upsertable.foreach: r =>
            upd.setString(1, forestId)
            upd.setString(2, r.nodeId.value)
            upd.setString(3, r.rootId.value)
            upd.setLong(4, r.rootSortKey)
            upd.setString(5, r.workspaceId)
            upd.setString(6, r.conversationId)
            upd.setString(7, r.kind.toString)
            upd.setString(8, r.parentId.map(_.value).orNull)
            upd.setInt(9, r.depth)
            upd.setInt(10, r.siblingRank)
            upd.setString(11, r.path)
            upd.setString(12, r.pathIds)
            upd.setBoolean(13, r.hidden)
            upd.setBoolean(14, r.chainHidden)
            upd.setLong(15, r.birth)
            upd.setLong(16, r.severity)
            upd.setString(17, r.status)
            upd.setBoolean(18, r.archived)
            upd.setInt(19, r.vdc)
            upd.setLong(20, r.latestActivity)
            upd.addBatch()
          upd.executeBatch()
          upd.close()
      case Some(parentId) =>
        val byId = all.map(r => r.nodeId -> r).toMap
        val parentRow = byId.getOrElse(parentId, sys.error(s"projection parent missing: $parentId"))
        val prefix = parentRow.pathIds + "/"
        val subtree = all.filter(r => r.pathIds == parentRow.pathIds || r.pathIds.startsWith(prefix))
        // Rewrite the affected tree only; removed rows (deleted from `nodes` in this same txn)
        // drop out because they are no longer in `all` but must still be purged from the index.
        val deleteIds = (subtree.map(_.nodeId.value) ++ removedIds.map(_.value)).distinct.toArray
        val del = conn.prepareStatement(
          "DELETE FROM node_flat WHERE forest_id = ? AND node_id = ANY(?)")
        del.setString(1, forestId)
        del.setArray(2, conn.createArrayOf("text", deleteIds.asInstanceOf[Array[Object]]))
        del.executeUpdate()
        del.close()
        insertRows(conn, forestId, subtree)
        // Ancestor aggregate chain (vdc / latest_activity) up to the root.
        var cur = parentRow.parentId
        while cur.isDefined do
          val aid = cur.get
          byId.get(aid).foreach: ar =>
            val upd = conn.prepareStatement(
              """UPDATE node_flat SET vdc = ?, latest_activity = ?
                |WHERE forest_id = ? AND node_id = ?""".stripMargin)
            upd.setInt(1, ar.vdc)
            upd.setLong(2, ar.latestActivity)
            upd.setString(3, forestId)
            upd.setString(4, aid.value)
            val n = upd.executeUpdate()
            upd.close()
            if n != 1 then sys.error(s"projection ancestor update missed: $aid")
          cur = byId.get(aid).flatMap(_.parentId)

  /** Event-batch maintenance: recompute latest_activity for the ancestor chain of the given
   *  nodes (hidden-aware, one set-based statement). Used after event inserts. */
  def refreshEventActivity(conn: Connection, forestId: String, nodeIds: List[NodeId]): Unit =
    if nodeIds.isEmpty then return
    val st = conn.prepareStatement(
      """WITH RECURSIVE affected AS (
        |    SELECT node_id FROM unnest(?::text[]) AS t(node_id)
        |    UNION
        |    SELECT n.parent_id FROM node_flat n JOIN affected a ON n.node_id = a.node_id
        |    WHERE n.forest_id = ? AND n.parent_id IS NOT NULL
        |  ),
        |  desc_of AS (
        |    SELECT a.node_id AS anc, a.node_id AS node_id
        |    FROM affected a JOIN node_flat n ON n.node_id = a.node_id
        |    WHERE n.forest_id = ? AND NOT n.hidden
        |    UNION ALL
        |    SELECT d.anc, c.node_id
        |    FROM node_flat c JOIN desc_of d ON c.parent_id = d.node_id
        |    WHERE c.forest_id = ? AND NOT c.hidden
        |  )
        |UPDATE node_flat nf
        |SET latest_activity = COALESCE(x.m, 0)
        |FROM (
        |  SELECT d.anc, MAX(e.source_time) AS m
        |  FROM desc_of d JOIN node_events e ON e.node_id = d.node_id
        |  GROUP BY d.anc
        |) x
        |WHERE nf.forest_id = ? AND nf.node_id = x.anc""".stripMargin)
    st.setArray(1, conn.createArrayOf("text", nodeIds.map(_.value).toArray.asInstanceOf[Array[Object]]))
    st.setString(2, forestId) // affected (upward walk)
    st.setString(3, forestId) // desc_of start
    st.setString(4, forestId) // desc_of recursive step
    st.setString(5, forestId) // UPDATE target
    st.executeUpdate()
    st.close()
  // ---- M3 ingest maintenance (executor F; tools/engine/m3-store.md §5) --------------------
  //
  // Bounded affected-tree refresh: NEVER a full-forest reload per ingest. Each seed resolves to
  // its root by a bounded parent-chain walk; each DISTINCT root's tree is then loaded alone
  // (recursive CTE over `nodes`), run through the SAME structural computation as `computeAll`
  // for that single root, and its `node_flat` rows are deleted + re-inserted. The root is inside
  // the loaded tree, so ancestor aggregates (vdc / latest_activity / chain_hidden) within the
  // tree are recomputed with it. Reparented runs additionally seed the OLD root (membership
  // moved away => the old tree's aggregates change).

  /** Resolve the topmost ancestor of `seed` within the forest (bounded visited-set walk; a
   *  corrupt repeated-ancestor chain fails closed to None). Package-visible: the ingest writer
   *  seeds the OLD root of a reparented run with it. */
  private[postgres] def resolveRoot(conn: Connection, forestId: String, seed: NodeId): Option[NodeId] =
    val visited = mutable.Set.empty[NodeId]
    var current: Option[NodeId] = Some(seed)
    var last: Option[NodeId] = None
    var broken = false
    while current.isDefined && !broken do
      val n = current.get
      if visited.contains(n) then broken = true
      else
        visited += n
        last = Some(n)
        val parent = conn.prepareStatement(
          "SELECT parent_id FROM nodes WHERE forest_id = ? AND node_id = ?")
        try
          parent.setString(1, forestId)
          parent.setString(2, n.value)
          val rs = parent.executeQuery()
          current =
            if rs.next() then
              Option(rs.getString(1)).map(NodeId.apply)
            else None // missing row: chain broken (fail closed)
          rs.close()
        finally parent.close()
    if broken then None else last

  /** Load ONLY one root's tree (nodes + conversation-hidden + event maxima), shaped as the
   *  `Model` `computeAll` consumes. Roots list = at most the one root (empty if the chain is
   *  not Root-kind — nothing is written, fail closed). */
  private def loadSubtreeModel(conn: Connection, forestId: String, rootId: NodeId): Model =
    val nodes = mutable.Map.empty[NodeId, NodeRec]
    val convIds = mutable.Set.empty[String]
    val subQuery =
      """WITH RECURSIVE subtree AS (
        |    SELECT node_id FROM nodes WHERE forest_id = ? AND node_id = ?
        |    UNION ALL
        |    SELECT n.node_id FROM nodes n JOIN subtree s ON n.parent_id = s.node_id
        |    WHERE n.forest_id = ?
        |  )
        |SELECT n.node_id, n.conversation_id, n.workspace_id, n.kind, n.parent_id, n.birth,
        |       n.severity, n.hidden, n.status, n.archived
        |FROM nodes n JOIN subtree s ON s.node_id = n.node_id
        |WHERE n.forest_id = ?""".stripMargin
    // Every statement AND result set is closed (m3-store.md §5): read fully, then close rs,
    // then close the statement (closing a statement closes its result sets anyway).
    val ns = conn.prepareStatement(subQuery)
    try
      ns.setString(1, forestId); ns.setString(2, rootId.value)
      ns.setString(3, forestId); ns.setString(4, forestId)
      val nrs = ns.executeQuery()
      try
        while nrs.next() do
          val id = NodeId(nrs.getString(1))
          convIds += nrs.getString(2)
          nodes(id) = NodeRec(
            id,
            nrs.getString(2),
            nrs.getString(3),
            NodeKind.valueOf(nrs.getString(4)),
            Option(nrs.getString(5)).map(NodeId.apply),
            nrs.getLong(6),
            nrs.getLong(7),
            nrs.getBoolean(8),
            nrs.getString(9),
            nrs.getBoolean(10),
          )
      finally nrs.close()
    finally ns.close()

    val convHidden = mutable.Set.empty[String]
    if convIds.nonEmpty then
      val cs = conn.prepareStatement(
        "SELECT conversation_id, hidden FROM conversations WHERE forest_id = ? AND conversation_id = ANY(?)")
      try
        cs.setString(1, forestId)
        cs.setArray(2, conn.createArrayOf("text", convIds.toArray.asInstanceOf[Array[Object]]))
        val crs = cs.executeQuery()
        try while crs.next() do if crs.getBoolean(2) then convHidden.add(crs.getString(1))
        finally crs.close()
      finally cs.close()

    val eventMax = mutable.Map.empty[NodeId, Long]
    if nodes.nonEmpty then
      val ids = nodes.keys.map(_.value).toArray
      val es = conn.prepareStatement(
        "SELECT node_id, MAX(source_time) FROM node_events WHERE node_id = ANY(?) GROUP BY node_id")
      try
        es.setArray(1, conn.createArrayOf("text", ids.asInstanceOf[Array[Object]]))
        val ers = es.executeQuery()
        try while ers.next() do eventMax(NodeId(ers.getString(1))) = ers.getLong(2)
        finally ers.close()
      finally es.close()

    def resolvedHidden(n: NodeRec): Boolean = n.hidden || convHidden.contains(n.conversationId)
    val rootList = nodes.get(rootId).filter(_.kind == NodeKind.Root).toList
    val childMap = mutable.Map.empty[NodeId, List[NodeRec]]
    nodes.values.filter(_.kind == NodeKind.Run).groupBy(_.parentId).foreach { case (pid, kids) =>
      // Same total order as loadModel/computeAll (severity DESC, birth ASC, id ASC).
      childMap(pid.get) = kids.toList.sortWith { (a, b) =>
        if a.severity != b.severity then a.severity > b.severity
        else if a.birth != b.birth then a.birth < b.birth
        else a.id.value < b.id.value
      }
    }
    Model(
      nodes.toMap,
      nodes.view.mapValues(resolvedHidden).toMap,
      rootList,
      childMap.toMap,
      eventMax.toMap,
    )

  /** Ingest-maintenance entry point: refresh ONLY the trees rooted at the seeds' roots
   *  (distinct, deterministic order). All writes run inside the caller's transaction. */
  def refreshAfterIngest(conn: Connection, forestId: String, seedIds: List[NodeId]): Unit =
    if seedIds.isEmpty then return
    val roots = mutable.LinkedHashSet.empty[NodeId]
    seedIds.foreach { seed => resolveRoot(conn, forestId, seed).foreach(roots.add) }
    roots.toList.foreach { rootId =>
      val model = loadSubtreeModel(conn, forestId, rootId)
      if model.roots.nonEmpty then
        val all = computeAll(model, forestId)
        val ids = all.map(_.nodeId.value).toArray
        val del = conn.prepareStatement(
          "DELETE FROM node_flat WHERE forest_id = ? AND node_id = ANY(?)")
        del.setString(1, forestId)
        del.setArray(2, conn.createArrayOf("text", ids.asInstanceOf[Array[Object]]))
        del.executeUpdate()
        del.close()
        insertRows(conn, forestId, all)
    }
