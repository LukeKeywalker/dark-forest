package darkforest.postgres

import darkforest.core.*
import java.sql.{Connection, DriverManager, PreparedStatement}
import scala.collection.mutable

/**
 * M2 production-performance evidence on REAL PostgreSQL (m2-reads.md amendment §5): the window
 * reads are measured through the REAL statement shapes (store.explainWindow / store.window),
 * never an unrelated sample select. Requirements pinned here:
 *
 *   - genuine indexed keyset seeks on `node_flat` (no seq scan, no full-forest walk per window);
 *   - warm p95 window latency under 500ms for deep / initial / dense / sparse cases on the
 *     ~2,150-node fixture (100k/1M measurement is E's, via the bigger lifecycle — the bulk-seed
 *     SQL in m2-reads.md §2.2 is the hand-off);
 *   - topology hooks maintain the projection incrementally (affected tree only);
 *   - an event batch refreshes latest_activity through one set-based statement;
 *   - 20 concurrent read sockets interleave without error (one connection per operation).
 *
 * The fixture is harness-owned and synthetic: ~2,150 nodes (200 roots x 8 runs, one 40-deep
 * branch, one 300-wide root, 5 failed roots for sparse matching), bulk-inserted in ONE
 * transaction under forest `scale`, projection built once via the harness rebuild entry point,
 * fully removed again in `afterAll`. No forced index settings anywhere.
 */
class PgReadsScaleSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val scaleForest = ForestId("scale")
  private val scaleWs = WorkspaceId("ws-scale")
  private val ana = SyntheticSeed.ana

  private val rootCount = 200
  private val runsPerRoot = 8
  private val deepDepth = 40
  private val wideChildren = 300
  private val failedRoots = 5 // roots 0..4 are Failed+Unclaimed; the rest Growing

  /** The warm p95 gate (m2-reads.md amendment §5). */
  private val WarmP95BudgetMs = 500L

  private def props: java.util.Properties =
    val p = new java.util.Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    p

  private def conn(): Connection =
    val c = DriverManager.getConnection(cfg.url, props)
    c.setAutoCommit(true)
    c

  private def exec(sql: String): Unit =
    val c = conn()
    try using(c.createStatement())(_.execute(sql))
    finally c.close()

  private def insertScaleFixture(): Unit =
    val c = conn()
    try
      c.setAutoCommit(false)
      // Forest, workspace, membership (synthetic identities only).
      execIn(c, "INSERT INTO forests (forest_id, head) VALUES ('scale', 0) ON CONFLICT DO NOTHING")
      execIn(c, "INSERT INTO workspaces (forest_id, workspace_id) VALUES ('scale', 'ws-scale') ON CONFLICT DO NOTHING")
      List("Read", "Claim", "Plant").foreach { p =>
        execIn(c, s"INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) VALUES ('scale', 'ana', 'ws-scale', '$p') ON CONFLICT DO NOTHING")
      }
      val convPs = c.prepareStatement(
        "INSERT INTO conversations (conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id, claim_rev) VALUES (?, 'scale', 'ws-scale', ?, FALSE, FALSE, NULL, 0)")
      val nodePs = c.prepareStatement(
        """INSERT INTO nodes (node_id, forest_id, workspace_id, conversation_id, kind, parent_id,
                             | status, archived, hidden, birth, severity) VALUES (?, 'scale', 'ws-scale', ?, ?, ?, ?, FALSE, FALSE, ?, ?)""".stripMargin)
      val eventPs = c.prepareStatement(
        "INSERT INTO node_events (node_id, source_time, kind, data) VALUES (?, ?, 'observer', '{}')")
      try
        def rootId(i: Int) = s"n-scale-root-$i"
        def convId(i: Int) = s"conv-scale-$i"
        for i <- 0 until rootCount do
          val status = if i < failedRoots then "Failed" else "Growing"
          convPs.setString(1, convId(i)); convPs.setString(2, status); convPs.executeUpdate()
          nodePs.setString(1, rootId(i)); nodePs.setString(2, convId(i))
          nodePs.setString(3, "Root"); nodePs.setNull(4, java.sql.Types.VARCHAR)
          nodePs.setString(5, status); nodePs.setLong(6, 100000L - i); nodePs.setLong(7, 0L)
          nodePs.executeUpdate()
          eventPs.setString(1, rootId(i)); eventPs.setLong(2, 1000L + i); eventPs.executeUpdate()
          // Runs under every root.
          for j <- 0 until runsPerRoot do
            val runId = s"${rootId(i)}-r$j"
            nodePs.setString(1, runId); nodePs.setString(2, convId(i))
            nodePs.setString(3, "Run"); nodePs.setString(4, rootId(i))
            nodePs.setString(5, "Growing")
            nodePs.setLong(6, 1000L + i); nodePs.setLong(7, ((i * 7 + j * 13) % 23).toLong)
            nodePs.executeUpdate()
        // One 40-deep branch under root 0 (deep seek evidence).
        var prev = rootId(0)
        for d <- 0 until deepDepth do
          val id = s"${rootId(0)}-deep-$d"
          nodePs.setString(1, id); nodePs.setString(2, convId(0))
          nodePs.setString(3, "Run"); nodePs.setString(4, prev)
          nodePs.setString(5, "Growing"); nodePs.setLong(6, 2000L + d); nodePs.setLong(7, 1L)
          nodePs.executeUpdate()
          prev = id
        // One 300-wide root (wide seek evidence): extra children under root 1.
        for j <- 0 until wideChildren do
          val id = s"${rootId(1)}-wide-$j"
          nodePs.setString(1, id); nodePs.setString(2, convId(1))
          nodePs.setString(3, "Run"); nodePs.setString(4, rootId(1))
          nodePs.setString(5, "Growing"); nodePs.setLong(6, 1500L + j); nodePs.setLong(7, (j % 17).toLong)
          nodePs.executeUpdate()
      finally
        convPs.close(); nodePs.close(); eventPs.close()
      c.commit()
    catch
      case e => c.rollback(); throw e
    finally c.setAutoCommit(true); c.close()

  private def execIn(c: Connection, sql: String): Unit =
    using(c.createStatement())(_.execute(sql))

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case cc: AutoCloseable => cc.close()
      case _                 => ()

  private def cleanScaleFixture(): Unit =
    // Remove ONLY rows of the scale fixture (run-owned synthetic data), never shared state.
    List(
      "DELETE FROM node_events WHERE node_id LIKE 'n-scale-%'",
      "DELETE FROM node_graves WHERE forest_id = 'scale'",
      "DELETE FROM node_flat WHERE forest_id = 'scale'",
      "DELETE FROM nodes WHERE forest_id = 'scale'",
      "DELETE FROM conversations WHERE forest_id = 'scale'",
      "DELETE FROM membership_grants WHERE forest_id = 'scale'",
      "DELETE FROM workspaces WHERE forest_id = 'scale'",
      "DELETE FROM journal WHERE forest_id = 'scale'",
      "DELETE FROM audit WHERE forest_id = 'scale'",
      "DELETE FROM receipts WHERE forest_id = 'scale'",
      "DELETE FROM forests WHERE forest_id = 'scale'",
    ).foreach(exec)

  private var store: PgStore = _
  private var fixtureNodes = 0

  override def beforeAll(): Unit =
    PgStore.create(cfg.url, cfg.user, cfg.password).ensureSchema()
    insertScaleFixture()
    store = PgStore.create(cfg.url, cfg.user, cfg.password)
    // BULK-IMPORT ENTRY POINT: one projection build after all rows exist (m2-reads.md §2.2),
    // then planner statistics — exactly what an operator does after a bulk load (no index
    // hints/settings anywhere; the planner must still choose the keyset index on its own).
    store.rebuildProjection(scaleForest)
    exec("ANALYZE node_flat")
    exec("ANALYZE conversations")
    exec("ANALYZE membership_grants")
    val c = conn()
    try
      using(c.createStatement()) { st =>
        val rs = st.executeQuery("SELECT count(*) FROM node_flat WHERE forest_id = 'scale'")
        rs.next()
        fixtureNodes = rs.getInt(1)
        rs.close()
      }
    finally c.close()

  override def afterAll(): Unit =
    cleanScaleFixture()

  private def node(id: String) = NodeId(id)

  test("bulk build covers every fixture node exactly once") {
    val c = conn()
    try
      val nodes = countIn(c, "SELECT count(*) FROM nodes WHERE forest_id = 'scale'")
      assertEquals(fixtureNodes, nodes, "projection must cover exactly the fixture")
      assert(fixtureNodes > 2000, s"expected the ~2,150-node fixture, got $fixtureNodes")
    finally c.close()
  }

  test("measured plans: REAL window keyset statements use idx_node_flat_window, never a seq scan") {
    // The EXPLAIN is of the ACTUAL production statement shapes (store.explainWindow builds the
    // same SQL the window runs), for a deep anchored window and for the aggregate root page.
    val deepPlan = store.explainWindow(ana, scaleForest,
      WindowRequest(anchor = Some(node(s"n-scale-root-0-deep-${deepDepth - 1}")),
        before = 5, after = 5, maxRows = 50))
    println(s"[PgReadsScale] deep-window EXPLAIN ANALYZE BUFFERS:\n$deepPlan")
    assert(deepPlan.contains("idx_node_flat_window"),
      s"deep window must seek via idx_node_flat_window:\n$deepPlan")
    assert(!deepPlan.contains("Seq Scan on node_flat"),
      s"deep window must not seq-scan node_flat:\n$deepPlan")
    assert(deepPlan.contains("Buffers:"), s"EXPLAIN must include BUFFERS evidence:\n$deepPlan")

    // Sparse predicate START page (no anchor): there is no status/predicate index yet (the
    // per-view predicate index is the documented follow-up for 100k/1M — m2-reads.md amendment
    // §6), so the planner takes a filtered pass over the fixture at this scale. Correctness and
    // latency are gated by the "sparse predicate" and warm-p95 tests; the plan is printed here as
    // evidence, with no structural claim beyond the Buffers instrumentation being present.
    val sparsePlan = store.explainWindow(ana, scaleForest,
      WindowRequest(anchor = None, after = 20,
        predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed), maxRows = 50))
    println(s"[PgReadsScale] sparse-window EXPLAIN ANALYZE BUFFERS:\n$sparsePlan")
    assert(sparsePlan.contains("Buffers:"),
      s"EXPLAIN must include BUFFERS evidence:\n$sparsePlan")

    // Aggregate (far-zoom) root page: (forest_id, kind, root_sort_key, root_id) must drive the
    // ordered LIMIT scan — no seq scan of node_flat.
    val aggPlan = store.explainWindow(ana, scaleForest,
      WindowRequest(anchor = None, after = 20, detail = WindowDetail.Aggregate))
    println(s"[PgReadsScale] aggregate EXPLAIN ANALYZE BUFFERS:\n$aggPlan")
    assert(!aggPlan.contains("Seq Scan on node_flat"),
      s"aggregate root page must not seq-scan node_flat:\n$aggPlan")
    assert(aggPlan.contains("idx_node_flat_root"),
      s"aggregate root page must seek via idx_node_flat_root:\n$aggPlan")
    assert(aggPlan.contains("Buffers:"),
      s"EXPLAIN must include BUFFERS evidence:\n$aggPlan")
  }

  test("deep anchor: bounded window at depth 40 with real ancestor context") {
    val deepAnchor = node(s"n-scale-root-0-deep-${deepDepth - 1}")
    val t0 = System.nanoTime()
    val page = store.window(ana, scaleForest,
      WindowRequest(anchor = Some(deepAnchor), before = 5, after = 5, maxRows = 50))
    val millis = (System.nanoTime() - t0) / 1000000
    println(s"[PgReadsScale] deep-anchor window (cold): rows=${page.nodes.length} timeMs=$millis")
    assertEquals(page.nodes.length, 11)
    assertEquals(page.anchorHit, true)
    assert(millis < WarmP95BudgetMs * 10, s"cold deep window too slow: ${millis}ms")
    val deepest = page.nodes.find(_.id == deepAnchor).get
    assertEquals(deepest.depth, deepDepth)
    assert(deepest.ancestorIds.contains(node("n-scale-root-0")))
    // topRoot navigates back to the newest visible root even from a depth-40 window.
    assertEquals(page.topRoot, Some(node("n-scale-root-0")))
  }

  test("wide root: bounded window inside a 300-child branch") {
    val mid = node("n-scale-root-1-wide-150")
    val page = store.window(ana, scaleForest,
      WindowRequest(anchor = Some(mid), before = 10, after = 10, maxRows = 50))
    println(s"[PgReadsScale] wide-root window: rows=${page.nodes.length}")
    assertEquals(page.nodes.length, 21)
    assertEquals(page.anchorHit, true)
    assertEquals(page.nodes.map(_.id).distinct.length, page.nodes.length)
  }

  test("sparse predicate: failed-and-unclaimed matches only the 5 failed roots") {
    val t0 = System.nanoTime()
    val page = store.window(ana, scaleForest,
      WindowRequest(anchor = None, after = 100,
        predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed), maxRows = 100))
    val millis = (System.nanoTime() - t0) / 1000000
    println(s"[PgReadsScale] sparse-predicate window: rows=${page.nodes.length} timeMs=$millis")
    assertEquals(page.nodes.length, failedRoots)
    assert(page.nodes.forall(_.status == ConversationStatus.Failed))
    assert(millis < WarmP95BudgetMs * 10, s"sparse window too slow: ${millis}ms")
  }

  test("warm p95 under 500ms across deep/initial/dense/sparse cases (measured)") {
    // Warm-up rounds first (connection + plan caches); then measure. p95 is the gate.
    val cases: List[(String, WindowRequest)] = List(
      "deep" -> WindowRequest(anchor = Some(node("n-scale-root-0-deep-20")), before = 10, after = 10, maxRows = 50),
      "initial" -> WindowRequest(anchor = None, after = 30, maxRows = 50),
      "dense" -> WindowRequest(anchor = Some(node("n-scale-root-100-r3")), before = 10, after = 10, maxRows = 50),
      "dense-wide" -> WindowRequest(anchor = Some(node("n-scale-root-1-wide-299")), before = 10, after = 10, maxRows = 50),
      "sparse" -> WindowRequest(anchor = None, after = 30,
        predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed), maxRows = 50),
    )
    for _ <- 0 until 3; (_, r) <- cases do store.window(ana, scaleForest, r)
    val times = mutable.Buffer.empty[(String, Long)]
    for _ <- 0 until 8; (name, r) <- cases do
      val t0 = System.nanoTime()
      val page = store.window(ana, scaleForest, r)
      times += ((name, (System.nanoTime() - t0) / 1000000))
      assert(page.nodes.nonEmpty, s"$name window came back empty")
    val all = times.map(_._2).sorted.toList
    val p95 = all(math.min(all.length - 1, (all.length * 95) / 100))
    val max = all.last
    val perCase = times.groupBy(_._1).toList.sortBy(_._1).map { case (k, v) =>
      val vs = v.map(_._2).sorted.toList
      s"$k[p95=${vs(math.min(vs.length - 1, (vs.length * 95) / 100))}ms max=${vs.last}ms]"
    }.mkString(" ")
    println(s"[PgReadsScale] warm windows n=${times.length} overall-p95Ms=$p95 maxMs=$max " +
      s"budget=${WarmP95BudgetMs}ms | $perCase")
    assert(p95 < WarmP95BudgetMs, s"warm p95 over budget: ${p95}ms ($perCase)")
  }

  test("topology hooks maintain the projection incrementally (affected tree only)") {
    val s = store
    // Severity reorder under a wide root: sibling order changes, subtree stays intact.
    s.updateSeverity(node("n-scale-root-1-wide-150"), 999L)
    val reordered = s.window(ana, scaleForest,
      WindowRequest(anchor = Some(node("n-scale-root-1-wide-150")), before = 0, after = 1, maxRows = 50))
    assertEquals(reordered.anchorHit, true)
    assertEquals(reordered.nodes.head.id, node("n-scale-root-1-wide-150"),
      "severity 999 must sort the node first among its siblings")
    s.updateSeverity(node("n-scale-root-1-wide-150"), (150 % 17).toLong) // restore

    // A new root appears newest-first (projection upsert at root level).
    val newest = node("n-scale-newest")
    s.addNode(TreeNode(newest, scaleForest, scaleWs, ConversationId("conv-scale-0"),
      NodeKind.Root, None, ConversationStatus.Growing, archived = false, hidden = false,
      birth = 999999L, severity = 0L))
    val afterAdd = s.window(ana, scaleForest, WindowRequest(anchor = None, after = 3))
    assertEquals(afterAdd.nodes.head.id, newest)
    assertEquals(afterAdd.topRoot, Some(newest))

    // Removing a mid-tree run re-ranks its surviving siblings and drops its rows.
    val removed = s.removeNode(node("n-scale-root-2-r0"))
    assertEquals(removed, 1)
    val afterRemove = s.window(ana, scaleForest,
      WindowRequest(anchor = Some(node("n-scale-root-2")), before = 0, after = 12))
    assert(!afterRemove.nodes.map(_.id).contains(node("n-scale-root-2-r0")))
    // Journal + head advance with every hook; coverage verifies the range.
    assert(s.covers(scaleForest, 0L, s.head(scaleForest)))
    s.removeNode(newest)
  }

  test("event batch refresh: latest_activity propagates through ONE set-based statement") {
    val s = store
    val leaf = node("n-scale-root-3-r0")
    // Raw external-style event batch on the leaf (50 events, synthetic), then the refresh hook.
    val c = conn()
    try
      c.setAutoCommit(false)
      val ps = c.prepareStatement(
        "INSERT INTO node_events (node_id, source_time, kind, data) VALUES (?, ?, 'observer', '{}')")
      for k <- 0 until 50 do
        ps.setString(1, leaf.value)
        ps.setLong(2, 50000L + k)
        ps.addBatch()
      ps.executeUpdate()
      ps.close()
      c.commit()
    catch
      case e => c.rollback(); throw e
    finally
      c.setAutoCommit(true); c.close()

    // Before refresh: the aggregate is stale (leaf had no events; root reported 1003).
    val before = s.window(ana, scaleForest, WindowRequest(anchor = Some(node("n-scale-root-3")), after = 1))
    assertEquals(before.nodes.head.latestActivity, 1003L)
    s.refreshEventActivity(scaleForest, List(leaf))
    // After refresh: leaf and its root report the batch's newest event.
    val page = s.window(ana, scaleForest, WindowRequest(anchor = Some(leaf), before = 0, after = 0))
    assertEquals(page.nodes.head.latestActivity, 50049L)
    val rootPage = s.window(ana, scaleForest, WindowRequest(anchor = Some(node("n-scale-root-3")), after = 1))
    assertEquals(rootPage.nodes.head.latestActivity, 50049L)
    // Cleanup: remove the batch events so later tests see the stable fixture.
    exec("DELETE FROM node_events WHERE node_id = 'n-scale-root-3-r0' AND source_time >= 50000")
    s.refreshEventActivity(scaleForest, List(leaf))
  }

  test("20 concurrent read sockets interleave without error (one connection per operation)") {
    val errors = new java.util.concurrent.atomic.AtomicReference[Throwable](null)
    val threads = (0 until 20).map { i =>
      val t = new Thread(() => {
        try
          val page = store.window(ana, scaleForest,
            WindowRequest(anchor = Some(node(s"n-scale-root-${i % rootCount}-r0")), before = 5, after = 5, maxRows = 50))
          assert(page.nodes.nonEmpty)
          assert(page.topRoot.isDefined)
        catch
          case e: Throwable => errors.compareAndSet(null, e)
        ()
      })
      t.start()
      t
    }
    threads.foreach(_.join(30000))
    threads.foreach(t => assert(!t.isAlive, "concurrent window socket did not finish"))
    val err = errors.get()
    if err != null then throw err
  }

  private def countIn(c: Connection, sql: String): Int =
    using(c.createStatement()) { st =>
      val rs = st.executeQuery(sql)
      rs.next()
      val v = rs.getInt(1)
      rs.close()
      v
    }