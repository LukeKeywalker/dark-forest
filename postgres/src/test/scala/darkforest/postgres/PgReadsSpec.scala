package darkforest.postgres

import darkforest.core.*

/**
 * M2 read-algebra tests against REAL PostgreSQL over the shared M2 fixture (m2-reads.md §2),
 * mirroring the memory interpreter's hand-authored expectations and adding the production-only
 * guarantees: additive idempotent migration, REPEATABLE READ head+projection snapshots, journal
 * coverage/latest/wake via NOTIFY, and scoped cursor revalidation. Requires the isolated
 * lifecycle (`tools/engine/pg-lifecycle.sh start` or `./verify laws`).
 */
class PgReadsSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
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

  private val fullOrder = List(b, b1, a, a2, a1, a11, old)

  private def freshStore(): PgStore =
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  private def ids(page: WindowPage): List[NodeId] = page.nodes.map(_.id)

  private def fullWindow(s: ForestReadStore, actor: ActorId = ana): WindowPage =
    s.window(actor, forest, WindowRequest(anchor = None, after = 100))

  test("migration V2 is additive and idempotent; seed reproduces the M2 fixture") {
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    store.ensureSchema() // second apply must converge, never fail
    store.ensureSchema()
    // Seed the fixture FIRST so the fixture-count assertions below are deterministic no matter
    // which spec ran earlier on the shared lifecycle database (cross-suite isolation: other specs
    // add nodes/conversations to the same DB). Seed.seed truncates, so this is idempotent and
    // does not disturb the schema_migrations rows the version assertion below inspects.
    Seed.seed(cfg.url, cfg.user, cfg.password)
    val props = new java.util.Properties()
    props.setProperty("user", cfg.user)
    props.setProperty("password", cfg.password)
    val conn = java.sql.DriverManager.getConnection(cfg.url, props)
    try
      val versions = scala.collection.mutable.Buffer.empty[String]
      using(conn.createStatement()) { st =>
        val rs = st.executeQuery("SELECT version FROM schema_migrations ORDER BY version")
        while rs.next() do versions += rs.getString(1)
        rs.close()
      }
      // V4__grave_trust + V5__conversation_visibility_trust + V6__routing_stamp + V7__creation
      // + V8__ingest + V9__management are ADDITIVE; no prior migration is rewritten. (V7 = M3
      // ConversationCreation, tools/engine/m3-creation.md; V8 = M3 ingest storage,
      // tools/engine/m3-store.md; V9 = M4 management + explanation, tools/engine/m4-pg.md.)
      assertEquals(versions.toList, List("V1__initial", "V2__reads", "V3__projection_and_commit_head", "V4__grave_trust", "V5__conversation_visibility_trust", "V6__routing_stamp", "V7__creation", "V8__ingest", "V9__management"))
      // M1 seed values are byte-identical; M2 only ADDS.
      val n = count(conn, "SELECT count(*) FROM conversations")
      assertEquals(n, SyntheticSeed.conversations.length + SyntheticForest.extraConversations.length)
      val nodes = count(conn, "SELECT count(*) FROM nodes")
      assertEquals(nodes, SyntheticForest.nodes.length)
      // The flattened projection covers exactly the fixture (bulk build by Seed).
      val flat = count(conn, "SELECT count(*) FROM node_flat WHERE forest_id = 'main'")
      assertEquals(flat, SyntheticForest.nodes.length)
    finally conn.close()
    // Seed resets the M2 tables too.
    Seed.seed(cfg.url, cfg.user, cfg.password)
    assertEquals(fullWindow(store).head, 0L)
  }

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case c: AutoCloseable => c.close()
      case _                => ()

  private def count(conn: java.sql.Connection, sql: String): Int =
    using(conn.createStatement()) { st =>
      val rs = st.executeQuery(sql)
      rs.next()
      val v = rs.getInt(1)
      rs.close()
      v
    }

  test("full window: hand-authored order, aggregates, no hidden or foreign leakage") {
    val store = freshStore()
    val page = fullWindow(store)
    assertEquals(ids(page), fullOrder)
    assertEquals(page.head, 0L)
    val all = page.nodes.map(_.id)
    assert(!all.contains(secret))
    assert(!all.contains(maple))
    val byId = page.nodes.map(n => n.id -> n).toMap
    assertEquals(byId(a).descendantCount, 3)
    assertEquals(byId(b).descendantCount, 1)
    assertEquals(byId(a).latestActivity, 3000L)
    assertEquals(byId(b).latestActivity, 4200L) // subtree roll-up through n-oak-b-1
    assertEquals(byId(b1).latestActivity, 4200L)
    assertEquals(byId(a).claimRev, SyntheticSeed.targetRev)
    assertEquals(byId(a).owner, Ownership.Unowned: Ownership)
    // New-interface invariants: conversation pinning + newest visible root.
    assertEquals(page.topRoot, Some(b))
    assertEquals(byId(a).conversationId, SyntheticSeed.targetConv)
    assertEquals(byId(a2).conversationId, SyntheticSeed.targetConv)
  }

  test("predicates and folds: Failed+Unclaimed, Archived, fold of a branch") {
    val store = freshStore()
    assertEquals(ids(store.window(ana, forest,
      WindowRequest(anchor = None, after = 100,
        predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed)))), List(a))
    assertEquals(ids(store.window(ana, forest,
      WindowRequest(anchor = None, after = 100, predicates = Set(ReadPredicate.Archived)))), List(old))
    val folded = store.window(ana, forest, WindowRequest(anchor = None, after = 100, folds = Set(a)))
    assertEquals(ids(folded), List(b, b1, a, old))
    // descendantCount is the STRUCTURAL authorized aggregate — folds never reshape it.
    assertEquals(folded.nodes.find(_.id == a).get.descendantCount, 3)
    assertEquals(folded.topRoot, Some(b))
  }

  test("bidirectional window: budgets, clipped edges, ancestor context") {
    val store = freshStore()
    val page = store.window(ana, forest, WindowRequest(anchor = Some(a1), before = 1, after = 1))
    assertEquals(ids(page), List(a2, a1, a11))
    assertEquals(page.anchorHit, true)
    assertEquals(page.hasMoreBefore, true)
    assertEquals(page.hasMoreAfter, true)
    val byId = page.nodes.map(n => n.id -> n).toMap
    assertEquals(byId(a2).edgeClipped, true)
    assertEquals(byId(a2).ancestorIds, List(a))
    assertEquals(byId(a11).ancestorIds, List(a)) // a1 is a row (context lists non-row ancestors only)
  }

  test("removed anchor: deterministic nearest-neighbor fallback over real graves") {
    val store = freshStore()
    assertEquals(store.removeNode(a1), 2)
    val page = store.window(ana, forest, WindowRequest(anchor = Some(a1), before = 2, after = 2))
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, Some(a2))
    assertEquals(ids(page), List(a, a2, old))
    // The grave row exists (positional memory), and the journal records the removal.
    assertEquals(store.journal(forest).map(_.op), List("node-remove"))
    assertEquals(store.head(forest), 1L)
  }

  test("severity reorder, new root, and M1 claim visibility") {
    val store = freshStore()
    store.updateSeverity(a1, 20L)
    assertEquals(ids(fullWindow(store)), List(b, b1, a, a1, a11, a2, old))
    store.addNode(TreeNode(NodeId("n-oak-new"), forest, SyntheticSeed.oak, SyntheticSeed.otherOakConv,
      NodeKind.Root, None, ConversationStatus.Growing, archived = false, hidden = false,
      birth = 500L, severity = 0L))
    assertEquals(ids(fullWindow(store)).head, NodeId("n-oak-new"))
    // Claim: M2 reads project the live conversations row immediately.
    val out = store.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    assertEquals(out.reply, Reply.Claimed(8L))
    val rowA = fullWindow(store).nodes.find(_.id == a).get
    assertEquals(rowA.owner, Ownership.Owned(ana))
    assertEquals(rowA.claimRev, 8L)
    assertEquals(store.resolve(ana, forest, a11),
      ResolveResult.Resolved(SyntheticSeed.targetConv, 8L, Ownership.Owned(ana), ConversationStatus.Failed))
    // Topology never advances the claim revision.
    assert(store.journal(forest).filter(e => e.op == "severity" || e.op == "node-upsert")
      .forall(e => e.revBefore == e.revAfter))
  }

  test("resolve denial: hidden conversation, foreign workspace, missing node") {
    val store = freshStore()
    assertEquals(store.resolve(ana, forest, secret), ResolveResult.Unavailable: ResolveResult)
    assertEquals(store.resolve(ana, forest, maple), ResolveResult.Unavailable: ResolveResult)
    assertEquals(store.resolve(rae, forest, NodeId("n-nope")), ResolveResult.Unavailable: ResolveResult)
  }

  test("paged history: NEWEST-FIRST keyset pages, scoped cursor, mismatch, denial, head in snapshot") {
    val store = freshStore()
    // Seq values are BIGSERIAL and not reset by seeding; compare the fixture payload instead.
    // Newest first by (source_time, seq) DESC (M0/wire contract).
    val p1 = store.readHistory(rae, forest, a, None, 2)
    assertEquals(p1.events.map(e => (e.sourceTime, e.kind, e.data)),
      List((3000L, "observer", """{"event":"failed","run":"r1"}"""),
        (2000L, "observer", """{"event":"run","run":"r1"}""")))
    assertEquals(p1.hasMore, true)
    val p2 = store.readHistory(rae, forest, a, p1.nextCursor, 2)
    assertEquals(p2.events.map(e => (e.sourceTime, e.kind, e.data)),
      List((1000L, "observer", """{"event":"planted"}""")))
    assertEquals(p2.hasMore, false)
    intercept[CursorScopeMismatch](store.readHistory(rae, forest, a, p1.nextCursor, 3))
    // Oversized cursors are refused outright (never silently truncated).
    intercept[ReadRequestError](store.readHistory(rae, forest, a,
      Some(HistoryCursor("x" * (ReadPolicy.MaxCursorLength + 1))), 2))
    val denied = store.readHistory(ana, forest, maple, None, 10)
    assertEquals(denied.events, Nil)
    intercept[ReadRequestError](store.readHistory(ana, forest, a, None, 0))
    assert(p1.head >= 0L)
  }

  test("journal coverage / latest / wake via NOTIFY; head stays the watermark") {
    val store = freshStore()
    assertEquals(store.journalCoverage(forest), 0L)
    store.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    val coverage = store.journalCoverage(forest)
    assert(coverage >= 1L)
    assertEquals(store.journalSince(forest, 0L, 10).map(_.op), List("claim"))
    assertEquals(store.journalSince(forest, coverage, 10), Nil)
    assertEquals(store.awaitJournalChange(forest, 0L, 1000L), true)
    val t = new Thread(() => {
      Thread.sleep(150L)
      // A topology change is journaled exactly like a claim (a second claim here would be
      // Blocked on a Growing conversation, which correctly journals nothing).
      store.updateSeverity(a1, 42L)
      ()
    })
    t.start()
    assertEquals(store.awaitJournalChange(forest, coverage, 10000L), true)
    t.join()
    assert(store.journalCoverage(forest) > coverage)
    assertEquals(store.head(forest), 2L)
  }

  test("keyed patch equivalence and adjacent-window overlap on real SQL reads") {
    val store = freshStore()
    val before = fullWindow(store)
    store.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    store.updateSeverity(a1, 30L)
    val fresh = fullWindow(store)
    val patch = Projection.diff(before, fresh).getOrElse(fail("diff must exist within one plan"))
    val applied = Projection.apply(before.nodes, patch, before.planHash)
      .fold(e => fail(e.getMessage), identity)
    assertEquals(applied, fresh.nodes)
    // Adjacent windows agree on overlap — on a freshly seeded store (the severity change above
    // deliberately reorders rows, so overlap is verified against the canonical fixture order).
    val s2 = freshStore()
    val w1 = s2.window(ana, forest, WindowRequest(anchor = Some(a11), before = 3, after = 0))
    val w2 = s2.window(ana, forest, WindowRequest(anchor = Some(old), before = 3, after = 0))
    assertEquals(w1.nodes.takeRight(3).map(_.id), w2.nodes.dropRight(1).map(_.id))
  }

  test("validation limits and plan scoping") {
    val store = freshStore()
    intercept[ReadRequestError](store.window(ana, forest, WindowRequest(anchor = None, after = 1, maxRows = 0)))
    intercept[ReadRequestError](store.window(ana, forest, WindowRequest(anchor = None, after = -1)))
    // Overflow bounds: budgets and anchor offsets are refused before any arithmetic.
    intercept[ReadRequestError](store.window(ana, forest,
      WindowRequest(anchor = None, after = 1, before = ReadPolicy.MaxPageLimit + 1)))
    intercept[ReadRequestError](store.window(ana, forest,
      WindowRequest(anchor = None, after = 1, anchorOffset = ReadPolicy.MaxAnchorOffset + 1)))
    intercept[ReadRequestError](store.updateSeverity(a, 5L))
    val scoped = store.window(ana, forest,
      WindowRequest(anchor = None, after = 100, workspaceScope = Some(SyntheticSeed.maple)))
    assertEquals(ids(scoped), Nil)
  }

  test("aggregate detail: roots ONLY with real authorized aggregates; run anchor maps to its root") {
    val store = freshStore()
    val agg = store.window(ana, forest, WindowRequest(anchor = None, after = 100, detail = WindowDetail.Aggregate))
    assertEquals(ids(agg), List(b, a, old))
    val byId = agg.nodes.map(n => n.id -> n).toMap
    assertEquals(byId(b).descendantCount, 1)
    assertEquals(byId(a).descendantCount, 3)
    assertEquals(byId(b).latestActivity, 4200L)
    assertEquals(byId(a).latestActivity, 3000L)
    assertEquals(agg.topRoot, Some(b))
    val anchored = store.window(ana, forest,
      WindowRequest(anchor = Some(a11), before = 1, after = 1, detail = WindowDetail.Aggregate))
    assertEquals(anchored.anchorHit, true)
    assert(anchored.nodes.forall(_.kind == NodeKind.Root))
  }

  test("covers: commit positions verify the journal range; gaps and overreach are refused") {
    val store = freshStore()
    assert(store.covers(forest, 0L, 0L))
    store.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    assert(store.covers(forest, 0L, 1L))
    assert(store.covers(forest, 1L, 1L))
    assert(!store.covers(forest, 0L, 2L))
    store.updateSeverity(a1, 11L)
    assert(store.covers(forest, 0L, 2L))
    assert(!store.covers(forest, 0L, 3L))
    assertEquals(store.journal(forest).map(_.commitHead), List(1L, 2L))
    // A pruned commit position is a GAP: covers must report false, never silently succeed.
    execRaw("DELETE FROM journal WHERE forest_id = 'main' AND commit_head = 1")
    assert(!store.covers(forest, 0L, 2L))
    assert(store.covers(forest, 1L, 2L)) // the intact sub-range still covers
  }

  // =============================================================================
  // windowWithCoverage + WindowCoverage (combined coverage; design agreed with C): the page is
  // EXACTLY window()'s page and the typed verdict is computed INSIDE the same repeatable-read
  // transaction (no separate connection, no cache). Every negative carries a VISIBLE CONTROL.
  // =============================================================================

  test("windowWithCoverage: identical page to window and verdict parity with separate covers") {
    val store = freshStore()
    store.submit(Command(forest, ana, CommandId("wvc-c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    store.updateSeverity(a1, 11L)
    val plain = fullWindow(store)
    val h = plain.head
    val req = WindowRequest(anchor = None, after = 100)
    val wvc = store.windowWithCoverage(ana, forest, req, h - 2L)
    // Identical page: same nodes/head/anchor fields (same validation, authorization, keyset --
    // ONE shared implementation).
    assertEquals(ids(wvc), ids(plain))
    assertEquals(wvc.head, plain.head)
    assertEquals(wvc.anchorHit, plain.anchorHit)
    assertEquals(wvc.anchorNeighbor, plain.anchorNeighbor)
    assertEquals(wvc.hasMoreBefore, plain.hasMoreBefore)
    assertEquals(wvc.hasMoreAfter, plain.hasMoreAfter)
    assertEquals(wvc.topRoot, plain.topRoot)
    assertEquals(wvc.planHash, plain.planHash)
    assertEquals(wvc.routingStamp, plain.routingStamp)
    // EXACT full-page equality (internal-only verdict field stripped):
    assertEquals(wvc.copy(coverageProof = None), plain)
    // Typed verdict: (h-2, h] agrees with the SEPARATE covers call (same snapshot semantics).
    assertEquals(wvc.coverageProof,
      Some(WindowCoverage(forest, h - 2L, h, store.covers(forest, h - 2L, h))))
    assert(wvc.coverageProof.get.covered, "claim+severity rows make (h-2, h] complete")
    // Equal interval: trivially covered (same semantics as covers); page still identical.
    assertEquals(store.windowWithCoverage(ana, forest, req, h).coverageProof,
      Some(WindowCoverage(forest, h, h, true)))
    // Negative and REGRESSED afterHead fail closed (never a fabricated empty/regressed proof).
    assertEquals(store.windowWithCoverage(ana, forest, req, -1L).coverageProof.map(_.covered), Some(false))
    assertEquals(store.windowWithCoverage(ana, forest, req, h + 1L).coverageProof.map(_.covered), Some(false))
  }

  test("windowWithCoverage: missing interior and last rows flip the verdict; exact restore is the control") {
    val store = freshStore()
    store.submit(Command(forest, ana, CommandId("wvc-c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev))) // head 1 (op 'claim')
    store.updateSeverity(a1, 11L) // head 2 (op 'severity')
    val h = store.head(forest)
    val req = WindowRequest(anchor = None, after = 100)
    // Capture the EXACT rows BEFORE any deletion (restores must be exact, never invented).
    val rows = store.journalRange(forest, 0L, h).getOrElse(fail("pre-delete journal must prove"))
    def restore(e: JournalEntry): Unit =
      // Restores the EXACT captured row: its ORIGINAL seq explicitly (never invented), plus
      // payload and head.
      execRaw(s"""INSERT INTO journal (seq, forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
                 |VALUES (${e.seq}, '${forest.value}', '${e.conversationId.value}', '${e.op}', ${e.revBefore},
                 |        ${e.revAfter}, ${e.ownerAfter.map(o => s"'${o.value}'").getOrElse("NULL")},
                 |        ${e.commitHead})""".stripMargin)
    // Interior row (head 1) missing => (0, 2] is a GAP => false...
    execRaw("DELETE FROM journal WHERE forest_id = 'main' AND commit_head = 1")
    assertEquals(store.windowWithCoverage(ana, forest, req, 0L).coverageProof.map(_.covered), Some(false))
    // ...but the EXACT SHORT interval after the gap ((1, 2]) still proves -- no fabrication either way.
    assertEquals(store.windowWithCoverage(ana, forest, req, 1L).coverageProof.map(_.covered), Some(true))
    // VISIBLE CONTROL: restore the EXACT row => the full interval proves again.
    restore(rows.find(_.commitHead == 1L).getOrElse(fail("row at head 1 captured pre-delete")))
    assertEquals(store.windowWithCoverage(ana, forest, req, 0L).coverageProof.map(_.covered), Some(true))
    // LAST row (head 2) missing => (1, 2] is a gap too => false; exact restore is the control.
    execRaw("DELETE FROM journal WHERE forest_id = 'main' AND commit_head = 2")
    assertEquals(store.windowWithCoverage(ana, forest, req, 1L).coverageProof.map(_.covered), Some(false))
    restore(rows.find(_.commitHead == 2L).getOrElse(fail("row at head 2 captured pre-delete")))
    assertEquals(store.windowWithCoverage(ana, forest, req, 1L).coverageProof.map(_.covered), Some(true))
  }

  test("windowWithCoverage: legacy NULL positions and stray future rows never fabricate coverage") {
    val store = freshStore()
    store.submit(Command(forest, ana, CommandId("wvc-c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    store.updateSeverity(a1, 11L)
    val h = store.head(forest)
    val req = WindowRequest(anchor = None, after = 100)
    // Legacy-style NULL commit_head on an interior row: the position is lost => GAP => false.
    execRaw("UPDATE journal SET commit_head = NULL WHERE forest_id = 'main' AND commit_head = 1")
    assertEquals(store.windowWithCoverage(ana, forest, req, 0L).coverageProof.map(_.covered), Some(false))
    // VISIBLE CONTROL: restore the position => proves again.
    execRaw("UPDATE journal SET commit_head = 1 WHERE forest_id = 'main' AND commit_head IS NULL")
    assertEquals(store.windowWithCoverage(ana, forest, req, 0L).coverageProof.map(_.covered), Some(true))
    // Stray row AHEAD of the committed head: excluded (bounded to the committed head of the SAME
    // snapshot) -- the valid range still proves, the head is unchanged, and the stray can NEVER
    // fabricate coverage or extend the verdict.
    execRaw(s"""INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
               |VALUES ('main', 'conv-oak-target', 'node-upsert', 1, 1, NULL, 3)""".stripMargin)
    assertEquals(store.head(forest), h, "a stray row does not move the committed head")
    val wvc = store.windowWithCoverage(ana, forest, req, 0L)
    assertEquals(wvc.coverageProof.map(c => (c.afterHead, c.throughHead, c.covered)), Some((0L, h, true)))
    // CONTROL: remove the stray row => still proves (it was irrelevant).
    execRaw("DELETE FROM journal WHERE forest_id = 'main' AND commit_head = 3")
    assertEquals(store.windowWithCoverage(ana, forest, req, 0L).coverageProof.map(_.covered), Some(true))
  }

  test("windowWithCoverage: reader parity on the same page and claim journaled into the verdict") {
    val store = freshStore()
    // Reader actor: the coverage page must be IDENTICAL to window's page (same authorization).
    val plainRae = fullWindow(store, rae)
    val wvcRae = store.windowWithCoverage(rae, forest, WindowRequest(anchor = None, after = 100), 0L)
    assertEquals(ids(wvcRae), ids(plainRae))
    assertEquals(wvcRae.head, plainRae.head)
    assertEquals(wvcRae.anchorNeighbor, plainRae.anchorNeighbor)
    // EXACT full-page equality (internal-only verdict field stripped):
    assertEquals(wvcRae.copy(coverageProof = None), plainRae)
    assert(wvcRae.coverageProof.isDefined, "the verdict is computed for a reader too")
    // A claim journals 'claim' and advances the head: the typed verdict sees it in-snapshot.
    val h0 = store.head(forest)
    store.submit(Command(forest, ana, CommandId("wvc-c2"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    assertEquals(store.head(forest), h0 + 1L, "claim journals and advances the head")
    val wvc = store.windowWithCoverage(ana, forest, WindowRequest(anchor = None, after = 100), h0)
    assertEquals(wvc.coverageProof.map(c => (c.afterHead, c.throughHead, c.covered)),
      Some((h0, h0 + 1L, true)))
    assertEquals(store.journal(forest).map(_.op).lastOption, Some("claim"))
  }

  test("windowWithCoverage: an uncommitted concurrent write is invisible until commit (barrier)") {
    val store = freshStore()
    store.submit(Command(forest, ana, CommandId("wvc-c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev))) // head 1
    val h = store.head(forest)
    val req = WindowRequest(anchor = None, after = 100)
    val props = new java.util.Properties()
    props.setProperty("user", cfg.user)
    props.setProperty("password", cfg.password)
    val written = new java.util.concurrent.CountDownLatch(1)
    val proceed = new java.util.concurrent.CountDownLatch(1)
    val errs = scala.collection.mutable.ListBuffer.empty[String]
    val writer = new Thread(new Runnable {
      def run(): Unit =
        try
          val c = java.sql.DriverManager.getConnection(cfg.url, props)
          c.setAutoCommit(false)
          try
            using(c.createStatement()) { st =>
              st.setQueryTimeout(15)
              st.executeUpdate(s"""INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
                                  |VALUES ('main', 'conv-oak-target', 'node-upsert', 1, 1, NULL, ${h + 1})""".stripMargin)
              st.executeUpdate(s"UPDATE forests SET head = ${h + 1} WHERE forest_id = 'main'")
            }
            written.countDown() // BARRIER: staged but NOT committed
            // Bounded; the await result is REQUIRED: a false (timeout) throws instead of
            // proceeding to commit.
            val released = proceed.await(20L, java.util.concurrent.TimeUnit.SECONDS)
            if !released then throw new java.util.concurrent.TimeoutException("proceed await timed out")
            c.commit()
          finally c.close()
        catch
          case e: Throwable =>
            errs.synchronized(errs += e.toString)
            ()
    })
    writer.setDaemon(true) // no orphan thread can block JVM / test exit
    writer.start()
    try
      assert(written.await(20L, java.util.concurrent.TimeUnit.SECONDS), "writer staged its transaction")
      // UNCOMMITTED: the snapshot must NOT see the write -- head and verdict unchanged.
      assertEquals(store.head(forest), h, "uncommitted head bump is invisible")
      assertEquals(store.windowWithCoverage(ana, forest, req, h).coverageProof,
        Some(WindowCoverage(forest, h, h, true)), "equal interval over the committed head")
      // COMMIT: now the write is visible and the verdict extends over it.
      proceed.countDown()
      writer.join(30000L) // bounded
      assert(!writer.isAlive, "writer finished (no hang)")
      assert(errs.isEmpty, s"writer did not fail: ${errs.mkString("; ")}")
      assertEquals(store.head(forest), h + 1L, "committed head bump is visible")
      assertEquals(store.windowWithCoverage(ana, forest, req, h).coverageProof.map(c => (c.throughHead, c.covered)),
        Some((h + 1L, true)))
    finally
      proceed.countDown() // never leave the writer blocked on the barrier
      writer.join(3000L)
  }

  private def execRaw(sql: String): Unit =
    val p = new java.util.Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    val c = java.sql.DriverManager.getConnection(cfg.url, p)
    try
      c.setAutoCommit(true)
      using(c.createStatement())(_.execute(sql))
    finally c.close()

  test("hidden subtrees leak nothing: aggregates, counts and rows exclude hidden data") {
    val store = freshStore()
    store.addNode(TreeNode(NodeId("n-oak-hidden-run"), forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      NodeKind.Run, Some(a), ConversationStatus.Growing, archived = false, hidden = true,
      birth = 130L, severity = 99L),
      List(HistoryEvent(7L, SyntheticSeed.targetConv, 99000L, "observer", "{}")))
    val page = fullWindow(store)
    assertEquals(ids(page), fullOrder)
    val byId = page.nodes.map(n => n.id -> n).toMap
    assertEquals(byId(a).latestActivity, 3000L) // hidden event (99000) excluded
    assertEquals(byId(a).descendantCount, 3) // hidden child excluded from the count
    val denied = store.readHistory(rae, forest, NodeId("n-oak-hidden-run"), None, 10)
    assertEquals(denied.events, Nil)
    assertEquals(denied.hasMore, false)
  }

  test("cross-scope parent/child mismatches are refused, never stored") {
    val store = freshStore()
    intercept[ReadRequestError](store.addNode(TreeNode(NodeId("n-bad-1"), forest, SyntheticSeed.maple,
      SyntheticSeed.mapleConv, NodeKind.Run, Some(b), ConversationStatus.Growing,
      archived = false, hidden = false, birth = 600L, severity = 0L)))
    intercept[ReadRequestError](store.addNode(TreeNode(NodeId("n-bad-2"), forest, SyntheticSeed.oak,
      SyntheticSeed.mapleConv, NodeKind.Run, Some(b), ConversationStatus.Growing,
      archived = false, hidden = false, birth = 600L, severity = 0L)))
    assertEquals(store.resolve(ana, forest, NodeId("n-bad-1")), ResolveResult.Unavailable: ResolveResult)
    assertEquals(store.resolve(ana, forest, NodeId("n-bad-2")), ResolveResult.Unavailable: ResolveResult)
  }

  test("exact root rank for later-tree anchors under filters; repeated cold invalidation stays fresh") {
    val store = freshStore()
    val filtered = store.window(ana, forest, WindowRequest(
      anchor = Some(old), before = 1, after = 1,
      predicates = Set(ReadPredicate.Failed, ReadPredicate.Unclaimed)))
    assertEquals(ids(filtered), List(a))
    assertEquals(filtered.anchorHit, false)
    assertEquals(filtered.anchorNeighbor, Some(a))
    assertEquals(filtered.hasMoreBefore, false)
    assertEquals(filtered.hasMoreAfter, false)
    // Repeated cold invalidation: every read is a fresh snapshot; head changes never serve stale plans.
    val before = fullWindow(store)
    assertEquals(before.head, 0L)
    store.submit(Command(forest, ana, CommandId("c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    val after = fullWindow(store)
    assertEquals(after.head, 1L)
    assertEquals(after.nodes.find(_.id == a).get.claimRev, 8L)
    val again = fullWindow(store)
    assertEquals(again.head, 1L)
    assertEquals(again.nodes, after.nodes)
    val raePage = store.window(rae, forest, WindowRequest(anchor = None, after = 100))
    assertEquals(ids(raePage), fullOrder)
    assertEquals(raePage.head, 1L)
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
    val s = freshStore()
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
    val s = freshStore()
    s.removeNode(old) // trusted grave
    val page = s.window(ana, forest, WindowRequest(anchor = Some(old), before = 0, after = 0,
      predicates = Set(ReadPredicate.Growing)))
    assertEquals(ids(page), Nil)
    assertEquals(page.anchorHit, false)
    assertEquals(page.anchorNeighbor, Some(a11)) // rowAt(4): last row before old's slot
  }

  test("parity: depth-filtered non-root anchor's slot-adjacent neighbor spans ALL preceding roots") {
    val s = freshStore()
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
  // MemoryReadsSpec so BOTH stores are pinned to the same WindowEngine-expected values. ----

  test("parity: removed FIRST root's grave slot has no preceding row; neighbor is the following slot-filler") {
    val s = freshStore()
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
    val s = freshStore()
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
    val s = freshStore()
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
    val s = freshStore()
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
