package darkforest.postgres

import darkforest.core.*
import java.sql.{Connection, DriverManager, SQLException}

// =============================================================================
// Focused tests for the transactional routing stamp (tools/engine/m2-reads.md A3)
// against REAL PostgreSQL. The stamp is staged per-transaction in a private queue and
// flushed to the singleton ONLY at precommit (a DEFERRABLE constraint trigger), so the
// singleton lock is never taken mid-transaction (no lock inversion with addNode / V5
// visibility flips / claim-before-head). Coverage: V6 artifacts + idempotent re-apply,
// viewEpoch bumps on unjournaled drift, claimWrites counting (single + MULTI-row), the
// activity hot-path exclusion, bulk coalescing, rollback, deferred-to-commit bumping,
// fail-closed on a missing singleton, page-stamp vs routingSample consistency, zero
// residual queue rows, and a bounded concurrent-writer smoke check. Every negative
// carries a VISIBLE CONTROL.
// =============================================================================

class PgRoutingStampSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val ana = SyntheticSeed.ana
  /** otherOakConv's ROOT node -- a visible page row before the hide, gone after it. */
  private val oakB = NodeId("n-oak-b")

  private def props: java.util.Properties =
    val p = new java.util.Properties()
    p.setProperty("user", cfg.user)
    p.setProperty("password", cfg.password)
    p

  private def conn(): Connection =
    val c = DriverManager.getConnection(cfg.url, props)
    c.setAutoCommit(true)
    c

  private def using[A, B](resource: A)(f: A => B): B =
    try f(resource)
    finally resource match
      case c: AutoCloseable => c.close()
      case _ => ()

  /** Test-only DB mutation (sanctioned pattern: unjournaled drift / prune / rollback probes). */
  private def execRaw(sql: String): Unit =
    val c = conn()
    try using(c.createStatement())(_.execute(sql))
    finally c.close()

  private def rawQueryList(sql: String): List[String] =
    val c = conn()
    try queryListOn(c, sql) finally c.close()

  private def queryListOn(c: Connection, sql: String): List[String] =
    using(c.prepareStatement(sql)) { ps =>
      val rs = ps.executeQuery()
      val b = List.newBuilder[String]
      while rs.next() do b += rs.getString(1)
      rs.close()
      b.result()
    }

  private def countOn(c: Connection, sql: String): Long =
    using(c.prepareStatement(sql)) { ps =>
      val rs = ps.executeQuery()
      val v = if rs.next() then rs.getLong(1) else -1L
      rs.close()
      v
    }

  private def rawCount(sql: String): Long =
    val c = conn()
    try countOn(c, sql) finally c.close()

  private def freshStore(): PgStore =
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  /** (view_epoch, claim_writes) of the singleton on a FRESH connection; (-1,-1) if absent. */
  private def stampOf(): (Long, Long) =
    val c = conn()
    try countStamp(c) finally c.close()

  private def countStamp(c: Connection): (Long, Long) =
    using(c.prepareStatement("SELECT view_epoch, claim_writes FROM routing_stamp WHERE id = 1")) { ps =>
      val rs = ps.executeQuery()
      val t = if rs.next() then (rs.getLong(1), rs.getLong(2)) else (-1L, -1L)
      rs.close()
      t
    }

  private def queueCount(): Long = rawCount("SELECT count(*) FROM routing_stamp_queue")

  private def hide(conv: ConversationId): Unit =
    execRaw(s"UPDATE conversations SET hidden = TRUE WHERE conversation_id = '${conv.value}'")

  private def fullWindowIds(s: PgStore): List[NodeId] =
    s.window(ana, forest, WindowRequest(anchor = None, after = 100)).nodes.map(_.id)

  /** Parentless nodes must be Roots; Runs require a parent (the store validates this). */
  private def node(id: String, parent: Option[NodeId], birth: Long, severity: Long = 1L): TreeNode =
    val kind = if parent.isEmpty then NodeKind.Root else NodeKind.Run
    TreeNode(NodeId(id), forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      kind, parent, ConversationStatus.Growing, archived = false, hidden = false,
      birth = birth, severity = severity)

  test("V6 migration: singleton + queue tables, non-negative CHECKs, all nine triggers, idempotent re-apply") {
    val s = freshStore()
    assert(Migrations.Versions.contains("V6__routing_stamp"), "V6 registered in Migrations.Versions")
    assert(rawQueryList("SELECT version FROM schema_migrations").contains("V6__routing_stamp"),
      "V6 recorded in schema_migrations")
    // both tables exist
    val tables = rawQueryList(
      "SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename IN ('routing_stamp', 'routing_stamp_queue')")
    assertEquals(tables.distinct.sorted, List("routing_stamp", "routing_stamp_queue"), "both V6 tables exist")
    // singleton row non-negative
    val (ve, cw) = stampOf()
    assert(ve >= 0 && cw >= 0, s"singleton stamp non-negative: ($ve, $cw)")
    // all nine triggers: 7 view-stage (statement) + 1 claim-stage (row) + 1 deferred flush (constraint)
    val trg = rawQueryList(
      """SELECT tgname FROM pg_trigger WHERE tgname IN (
          'darkforest_membership_grants_view_trg','darkforest_workspaces_view_trg',
          'darkforest_nodes_view_trg','darkforest_node_graves_view_trg',
          'darkforest_conversations_view_trg','darkforest_node_flat_view_trg',
          'darkforest_journal_view_trg','darkforest_conversations_claims_trg',
          'darkforest_routing_stamp_flush_trg')""")
    assertEquals(trg.distinct.sorted.size, 9, s"all nine V6 triggers present: $trg")
    // the flush trigger is a DEFERRABLE, INITIALLY-DEFERRED CONSTRAINT trigger on the queue.
    // pg_trigger.tgconstraint is the constraint OID (0 for a plain trigger) -- NOT a boolean --
    // so the check is: a non-zero constraint OID AND deferrable AND initially deferred.
    val flushKind = rawQueryList(
      """SELECT CASE WHEN t.tgconstraint <> 0 AND t.tgdeferrable AND t.tginitdeferred
                     THEN 'deferred-constraint' ELSE 'plain-or-immediate' END
           FROM pg_trigger t WHERE t.tgname = 'darkforest_routing_stamp_flush_trg'""")
    assertEquals(flushKind, List("deferred-constraint"),
      "flush is a DEFERRABLE INITIALLY DEFERRED CONSTRAINT trigger (tgconstraint OID <> 0)")
    // non-negative CHECK constraints present
    val chk = rawQueryList("SELECT conname FROM pg_constraint WHERE conrelid = 'routing_stamp'::regclass")
    assert(chk.contains("routing_stamp_view_epoch_nonnegative"), s"view_epoch CHECK present: $chk")
    assert(chk.contains("routing_stamp_claim_writes_nonnegative"), s"claim_writes CHECK present: $chk")
    // the CHECK actually refuses a negative epoch (visible control: the row is unchanged)
    val c = conn()
    try
      val st = c.createStatement()
      intercept[SQLException](st.executeUpdate("UPDATE routing_stamp SET view_epoch = -5 WHERE id = 1"))
    finally c.close()
    assertEquals(stampOf()._1, ve, "negative epoch refused; stamp unchanged")
    // idempotent re-apply on a transactional connection (as ensureSchema does): no error, stamp intact
    val c2 = conn()
    c2.setAutoCommit(false)
    try
      Migrations.migrate(c2)
      Migrations.migrate(c2)
      c2.commit()
    catch
      case e =>
        try c2.rollback() catch case _: Exception => ()
        throw e
    finally c2.close()
    assert(stampOf()._1 >= ve, s"re-apply did not corrupt the stamp")
  }

  test("viewEpoch bumps on UNJOURNALED view-affecting changes; node_events never does") {
    val s = freshStore()
    val (ve0, _) = stampOf()
    // VISIBLE CONTROL (the hide is real at the page boundary): otherOakConv's root page row
    // (n-oak-b) is present BEFORE the hide and ABSENT after it -- the V5 hidden flip propagates
    // chain_hidden, so the window drops the conversation's subtree.
    assert(fullWindowIds(s).contains(oakB), "page ID n-oak-b is a visible page row before the hide")
    // conversation hide (unjournaled)
    hide(SyntheticSeed.otherOakConv)
    assert(!fullWindowIds(s).contains(oakB),
      "page ID n-oak-b is ABSENT from the page after the hide (visible control)")
    val (ve1, _) = stampOf()
    assert(ve1 > ve0, s"conversation hide bumps viewEpoch: $ve0 -> $ve1")
    // membership grant with the ACTUAL 'Read' case (StoreGrant.Read). VISIBLE CONTROL: the
    // actor's membership is EMPTY before the grant and actually VISIBLE after it.
    assertEquals(rawCount("SELECT count(*) FROM membership_grants WHERE actor_id = 'visible-actor'"), 0L,
      "membership is empty before the grant (visible control)")
    execRaw(s"INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) " +
      s"VALUES ('${forest.value}', 'visible-actor', '${SyntheticSeed.oak.value}', 'Read')")
    assert(rawCount("SELECT count(*) FROM membership_grants WHERE actor_id = 'visible-actor'") > 0L,
      "membership is actually visible after the grant (visible control)")
    val (ve2, _) = stampOf()
    assert(ve2 > ve1, s"grant 'Read' bumps viewEpoch: $ve1 -> $ve2")
    // node topology change
    execRaw(s"UPDATE nodes SET severity = severity + 1 WHERE forest_id = '${forest.value}'")
    val (ve3, _) = stampOf()
    assert(ve3 > ve2, s"node topology change bumps viewEpoch: $ve2 -> $ve3")
    // journal prune (DELETE) invalidates any stale proof
    execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}'")
    val (ve4, _) = stampOf()
    assert(ve4 > ve3, s"journal prune bumps viewEpoch: $ve3 -> $ve4")
    // VISIBLE CONTROL: a node_events insert is NOT a bump source (activity hot path)
    execRaw(s"INSERT INTO node_events (node_id, source_time, kind, data) VALUES ('n-oak-a', 1, 'activity', '{}')")
    assertEquals(stampOf()._1, ve4, "node_events insert is NOT a viewEpoch bump source")
  }

  test("claimWrites counts journaled claim/release; claims never bump viewEpoch") {
    val s = freshStore()
    val (ve0, cw0) = stampOf()
    val claimOut = s.submit(Command(forest, ana, CommandId("stamp-c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    val claimedRev = claimOut.reply match
      case Reply.Claimed(rev) => rev
      case r => fail(s"expected Claimed, got $r")
    val (ve1, cw1) = stampOf()
    assert(cw1 == cw0 + 1, s"claim bumps claimWrites by exactly 1: $cw0 -> $cw1")
    assertEquals(ve1, ve0, s"claim does NOT bump viewEpoch: $ve0 -> $ve1")
    val relOut = s.submit(Command(forest, ana, CommandId("stamp-r1"), SyntheticSeed.targetConv,
      Intent.Release(claimedRev)))
    assert(relOut.reply.isInstanceOf[Reply.Released], s"release succeeds: ${relOut.reply}")
    val (ve2, cw2) = stampOf()
    assert(cw2 == cw1 + 1, s"release bumps claimWrites by exactly 1: $cw1 -> $cw2")
    assertEquals(ve2, ve1, s"release does NOT bump viewEpoch: $ve1 -> $ve2")
    // VISIBLE CONTROL: claimWrites delta == exact journaled claim+release count over the suffix.
    assertEquals(cw2 - cw0, 2L, "claimWrites delta == exact claim+release count")
  }

  test("MULTI-ROW unjournaled claim writes are counted (ROW trigger, per affected row)") {
    val s = freshStore()
    val (ve0, cw0) = stampOf()
    val n = rawCount(s"SELECT count(*) FROM conversations WHERE forest_id = '${forest.value}'")
    assert(n >= 2, s"fixture has multiple conversations to bulk-update: $n")
    // unjournaled bulk owner_id update (raw SQL, NOT submit => NO journal rows) across ALL conversations
    execRaw(s"UPDATE conversations SET owner_id = 'bulk-actor' WHERE forest_id = '${forest.value}'")
    val (ve1, cw1) = stampOf()
    assertEquals(cw1 - cw0, n, s"claim_writes counted all $n affected rows: $cw0 -> $cw1")
    // owner_id is a CLAIM column => the view trigger does NOT fire => viewEpoch unchanged
    assertEquals(ve1, ve0, s"owner_id-only update does NOT bump viewEpoch: $ve0 -> $ve1")
  }

  test("activity ingest NEVER touches the counters (latest_activity-only + events excluded)") {
    val s = freshStore()
    val (ve0, cw0) = stampOf()
    // the activity hot path: node_flat latest_activity-only update -- EXCLUDED from the trigger
    execRaw(s"UPDATE node_flat SET latest_activity = latest_activity + 1 WHERE forest_id = '${forest.value}'")
    assertEquals(stampOf()._1, ve0, "latest_activity-only update does NOT bump viewEpoch")
    // node_events insert -- not a bump source
    execRaw(s"INSERT INTO node_events (node_id, source_time, kind, data) VALUES ('n-oak-a', 2, 'activity', '{}')")
    assertEquals(stampOf()._1, ve0, "node_events insert does NOT bump viewEpoch")
    assertEquals(stampOf()._2, cw0, "activity does not touch claimWrites")
    // VISIBLE CONTROL: a STRUCTURAL node_flat change (vdc) DOES bump -- the exclusion is column-selective.
    execRaw(s"UPDATE node_flat SET vdc = vdc + 1 WHERE forest_id = '${forest.value}'")
    assert(stampOf()._1 > ve0, s"structural node_flat change bumps viewEpoch (control)")
  }

  test("bulk visibility update stages ONCE per transaction (statement-level coalescing)") {
    val s = freshStore()
    val (ve0, cw0) = stampOf()
    // ONE statement flipping hidden across MANY conversations
    execRaw(s"UPDATE conversations SET hidden = TRUE WHERE forest_id = '${forest.value}'")
    val (ve1, cw1) = stampOf()
    assertEquals(ve1 - ve0, 1L, s"bulk hidden update bumps viewEpoch exactly ONCE: $ve0 -> $ve1")
    assertEquals(cw1, cw0, "hidden update does not touch claimWrites")
  }

  test("rollback leaves the stamp AND the queue unchanged; a committed flip is the control") {
    val s = freshStore()
    val (ve0, cw0) = stampOf()
    // manual transaction that bumps then ROLLS BACK
    val c = conn()
    c.setAutoCommit(false)
    try
      using(c.createStatement())(_.executeUpdate(
        s"UPDATE conversations SET hidden = TRUE WHERE conversation_id = '${SyntheticSeed.targetConv.value}'"))
      c.rollback()
    finally c.close()
    val (ve1, cw1) = stampOf()
    assertEquals(ve1, ve0, s"rolled-back flip leaves viewEpoch unchanged: $ve0 -> $ve1")
    assertEquals(cw1, cw0, "rolled-back change leaves claimWrites unchanged")
    assertEquals(queueCount(), 0L, "rollback leaves ZERO queue rows")
    // VISIBLE CONTROL: the SAME flip COMMITTED (real transition) DOES bump.
    hide(SyntheticSeed.targetConv)
    assert(stampOf()._1 > ve1, "committed hidden flip bumps viewEpoch (control)")
  }

  test("stamp bump is DEFERRED to commit: mid-tx the singleton is unchanged ON THE STAGING CONNECTION") {
    val s = freshStore()
    val (ve0, _) = stampOf()
    val c = conn()
    c.setAutoCommit(false)
    try
      using(c.createStatement())(_.executeUpdate(
        s"UPDATE conversations SET hidden = TRUE WHERE conversation_id = '${SyntheticSeed.mapleConv.value}'"))
      // mid-transaction (uncommitted): the queue row IS staged (visible on THIS connection)...
      assertEquals(countOn(c, "SELECT count(*) FROM routing_stamp_queue WHERE txid = txid_current()"), 1L,
        "queue row staged mid-transaction")
      // ...but the SINGLETON is NOT yet bumped -- asserted on the SAME staging connection, which
      // is the only sound proof (an external reader could be looking at a different snapshot).
      assertEquals(countStamp(c)._1, ve0,
        "singleton unchanged mid-transaction ON THE STAGING CONNECTION (bump deferred to commit)")
      c.commit()
    finally c.close()
    // after commit the bump is visible on a fresh connection.
    assert(stampOf()._1 > ve0, "singleton bumped at commit")
  }

  test("missing singleton: reads => None stamp; writes FAIL CLOSED (no silent unmarked commit)") {
    val s = freshStore()
    // Capture the prior stamp BEFORE the destructive delete so the finally can restore it.
    val prior = stampOf()
    try
      execRaw("DELETE FROM routing_stamp WHERE id = 1")
      // read side: unknown stamp => never skip
      val (_, _, stamp) = s.routingSample(forest)
      assertEquals(stamp, None, "missing singleton => None stamp => never skip")
      // write side: a view-affecting change must FAIL at commit (fail closed), never commit unstamped
      intercept[SQLException](hide(SyntheticSeed.otherOakConv))
      assertEquals(queueCount(), 0L, "the failed (rolled-back) write leaves ZERO queue rows")
      // VISIBLE CONTROL: re-insert => reads recover AND writes succeed.
      execRaw(s"INSERT INTO routing_stamp (id, view_epoch, claim_writes) VALUES (1, ${math.max(0L, prior._1)}, ${math.max(0L, prior._2)})")
      assert(s.routingSample(forest)._3.isDefined, "re-inserted singleton => stamp known")
      val before = stampOf()._1
      hide(SyntheticSeed.mapleConv)
      assert(stampOf()._1 > before, "writes succeed again after re-insert (control)")
    finally
      // Restore the singleton to AT LEAST the captured prior values -- NEVER reset to 0 and
      // NEVER leave it deleted -- even if an assertion above failed. GREATEST keeps any later
      // bump and re-creates the row if the test aborted before the control re-insert.
      execRaw(
        s"""INSERT INTO routing_stamp (id, view_epoch, claim_writes)
           |   VALUES (1, ${math.max(0L, prior._1)}, ${math.max(0L, prior._2)})
           |ON CONFLICT (id) DO UPDATE SET
           |   view_epoch   = GREATEST(routing_stamp.view_epoch, ${math.max(0L, prior._1)}),
           |   claim_writes = GREATEST(routing_stamp.claim_writes, ${math.max(0L, prior._2)})""".stripMargin)
  }

  test("page stamp == routingSample stamp (quiescent, after claim and after unjournaled hide)") {
    val s = freshStore()
    val req = WindowRequest(anchor = None, after = 100)
    val (_, _, sA) = s.routingSample(forest)
    assertEquals(s.window(ana, forest, req).routingStamp, sA, "quiescent: page stamp == routingSample stamp")
    // valid journaled claim: claimWrites bumps, viewEpoch unchanged
    s.submit(Command(forest, ana, CommandId("stamp-page-c1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    val (_, _, sB) = s.routingSample(forest)
    assert(sB.get.claimWrites > sA.get.claimWrites, "claim bumps claimWrites")
    assertEquals(sB.get.viewEpoch, sA.get.viewEpoch, "claim does not bump viewEpoch")
    assertEquals(s.window(ana, forest, req).routingStamp, sB, "after claim: page stamp == routingSample")
    // unjournaled hide on a DIFFERENT conversation: viewEpoch bumps, head UNCHANGED
    val headBefore = s.head(forest)
    hide(SyntheticSeed.otherOakConv)
    assertEquals(s.head(forest), headBefore, "unjournaled hide does not advance head")
    val (_, _, sC) = s.routingSample(forest)
    assert(sC.get.viewEpoch > sB.get.viewEpoch, "hide bumps viewEpoch")
    assertEquals(s.window(ana, forest, req).routingStamp, sC, "after hide (same head): page stamp == routingSample")
  }

  test("queue holds ZERO committed rows after normal commits and a claim") {
    val s = freshStore()
    hide(SyntheticSeed.otherOakConv)
    execRaw(s"INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission) " +
      s"VALUES ('${forest.value}', 'q-actor', '${SyntheticSeed.oak.value}', 'Read')")
    s.submit(Command(forest, ana, CommandId("stamp-q1"), SyntheticSeed.targetConv,
      Intent.Claim(SyntheticSeed.targetRev)))
    assertEquals(queueCount(), 0L, "the precommit flush leaves ZERO queue rows after commits")
  }

  test("concurrency smoke: 3 structural+visibility writers commit; stamp advances by exactly 3") {
    val s = freshStore()
    val (ve0, _) = stampOf()
    // Three writers, each on a DIFFERENT conversation, each doing a visibility flip plus a
    // structural nodes write in ONE transaction -- the resource pair that inverted under a
    // direct in-trigger bump. The stamp is staged per-tx and flushed at precommit, so the
    // singleton lock is not held mid-tx. This is a BOUNDED best-effort smoke check (no
    // artificial delays): it asserts the writers commit cleanly and the stamp advances by
    // exactly one per writer transaction. It does NOT claim global deadlock-freedom.
    val convs = List(SyntheticSeed.targetConv, SyntheticSeed.otherOakConv, SyntheticSeed.mapleConv)
    val errs = scala.collection.mutable.ListBuffer.empty[String]
    val startGate = new java.util.concurrent.CountDownLatch(1)
    val doneGate = new java.util.concurrent.CountDownLatch(convs.size)
    val workers: List[Thread] = convs.zipWithIndex.map { case (conv, i) =>
      val th = new Thread(new Runnable {
        def run(): Unit =
          try
            // bounded start gate: all writers begin together (real contention, bounded wait)
            startGate.await(20L, java.util.concurrent.TimeUnit.SECONDS)
            val c = conn()
            c.setAutoCommit(false)
            try
              using(c.createStatement()) { st =>
                st.setQueryTimeout(15)                        // statement timeout INSIDE the test
                st.executeUpdate("SET lock_timeout = '10000'") // lock timeout INSIDE the test
                st.executeUpdate(s"UPDATE conversations SET hidden = TRUE WHERE conversation_id = '${conv.value}'")
                st.executeUpdate(s"UPDATE nodes SET severity = ${i + 1} WHERE forest_id = '${forest.value}' AND node_id = 'n-oak-a'")
              }
              c.commit()
            finally c.close()
          catch
            case e: Throwable =>
              errs.synchronized(errs += e.toString)
              ()
          finally
            doneGate.countDown()
      })
      th.setDaemon(true) // no orphan thread can block JVM / test exit
      th.start()
      th
    }
    val deadline = System.currentTimeMillis() + 60000L // bounded TOTAL wait (NOT three 30s joins)
    try
      startGate.countDown() // release all writers simultaneously
      workers.foreach(th => th.join(math.max(1L, deadline - System.currentTimeMillis())))
      // OUTCOME: every writer finished (!isAlive -- no hang), none errored, and the stamp
      // advanced by EXACTLY one per writer transaction (3 total).
      assert(workers.forall(th => !th.isAlive), "all writers finished (no hang)")
      assert(errs.isEmpty, s"no writer failed: ${errs.mkString("; ")}")
      assertEquals(stampOf()._1 - ve0, 3L, "stamp advanced by exactly 3 (one per writer tx)")
      assertEquals(queueCount(), 0L, "concurrent commits left ZERO queue rows")
    finally
      // release any writer still waiting on the gate, then bounded-join stragglers
      // (join on an already-finished thread returns immediately).
      startGate.countDown()
      workers.foreach(th => th.join(3000L))
  }

  // =============================================================================
  // routingUpdate (ATOMIC single-snapshot routing update) — the successor to bracketing
  // SEPARATE routingSample + journalRange + routingSample calls (three fresh physical
  // connections whose snapshots MAY DISAGREE under write churn — a plausible, UNMEASURED
  // cause of the quick2 skip-rate collapse). These tests pin the head/coverage/stamp/proof
  // capture, the EXACT bounded-suffix proof, the fail-closed contract, and concurrency
  // parity. Every negative carries a VISIBLE CONTROL.
  // =============================================================================

  test("routingUpdate: head is the per-forest watermark, coverage is MAX(seq) — distinct sources") {
    val s = freshStore()
    val h0 = s.head(forest) // 0 after the seed (journal wiped, head reset)
    val upd = s.routingUpdate(forest, h0, 8).getOrElse(fail("quiescent update must be Some"))
    // head comes from the forests watermark; coverage comes from MAX(seq) over the journal.
    assertEquals(upd.head, s.head(forest), "head == forests.head (watermark)")
    assertEquals(upd.coverage, s.journalCoverage(forest), "coverage == MAX(seq) (coverage probe)")
    assert(upd.stamp.isDefined, "quiescent: stamp present")
    assertEquals(upd.proof, None, "no head advance => proof None")
    // A journaled write advances the WATERMARK by exactly one; the proof interval is keyed on
    // HEAD (commit_head <= head), never on seq.
    s.addNode(node("n-ru-hv", None, 10L))
    val h1 = s.head(forest)
    assertEquals(h1, h0 + 1L, "watermark advanced by exactly one journaled write")
    val upd2 = s.routingUpdate(forest, h0, 8).getOrElse(fail("advancing update must be Some"))
    assertEquals(upd2.head, h1, "head tracks the watermark")
    val proved = upd2.proof.getOrElse(fail("the advance must prove"))
    assert(proved.nonEmpty, "the advance produced a proof row")
    assert(proved.forall(_.commitHead <= upd2.head), "proof is bounded by HEAD (watermark), not seq")
    // FORCE a REAL head-vs-seq distinction (no assumption that seq starts at 1 or tracks head):
    // plant a legacy-style row with an explicit, huge seq and NULL commit_head. coverage (MAX(seq))
    // jumps to the planted value while the watermark does NOT move.
    execRaw(s"""INSERT INTO journal (seq, forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
               |VALUES (4000000000, '${forest.value}', '${SyntheticSeed.targetConv.value}', 'node-upsert', 1, 1, NULL, NULL)""".stripMargin)
    val forced = s.routingUpdate(forest, h0, 8).getOrElse(fail("forced-distinction update must be Some"))
    assert(forced.coverage >= 4000000000L, "coverage IS MAX(seq): it jumped to the planted seq")
    assertEquals(forced.head, h1, "the watermark did NOT move with seq")
    assert(forced.coverage != forced.head, "head and coverage are DISTINCT axes (forced, not assumed)")
    // VISIBLE CONTROL: remove the planted row => coverage returns to the real journal values.
    execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}' AND seq = 4000000000")
    val unforced = s.routingUpdate(forest, h0, 8).getOrElse(fail("post-control update must be Some"))
    assert(unforced.coverage < 4000000000L, "control: planted seq gone => coverage back to real values")
  }

  test("routingUpdate: idle and same-head unjournaled hide keep head, refresh stamp, proof None") {
    val s = freshStore()
    val h0 = s.head(forest)
    val idle = s.routingUpdate(forest, h0, 8).getOrElse(fail("idle update must be Some"))
    assertEquals(idle.head, h0, "idle: head unchanged")
    assertEquals(idle.proof, None, "idle: no advance => proof None")
    assert(idle.stamp.isDefined, "idle: stamp present")
    val before = idle.stamp.get
    hide(SyntheticSeed.otherOakConv) // unjournaled: bumps viewEpoch, head UNCHANGED
    assertEquals(s.head(forest), h0, "unjournaled hide does not advance head")
    val same = s.routingUpdate(forest, h0, 8).getOrElse(fail("same-head update must be Some"))
    assertEquals(same.head, h0, "same-head: head unchanged")
    assertEquals(same.proof, None, "same-head: no journal advance => proof None")
    assert(same.stamp.isDefined, "same-head: stamp present")
    assert(same.stamp.get.viewEpoch > before.viewEpoch, "unjournaled hide refreshed the stamp (viewEpoch)")
  }

  test("routingUpdate: a head advance proves EXACTLY the bounded suffix, ordered by commit_head") {
    val s = freshStore()
    val h0 = s.head(forest)
    s.addNode(node("n-ru-a", None, 100L))
    s.addNode(node("n-ru-a1", Some(NodeId("n-ru-a")), 101L))
    s.updateSeverity(NodeId("n-ru-a1"), 5L)
    assertEquals(s.head(forest), h0 + 3L, "three journaled writes advance head by three")
    val upd = s.routingUpdate(forest, h0, 3).getOrElse(fail("an exact advance must prove"))
    assertEquals(upd.head, h0 + 3L, "head advanced")
    val proof = upd.proof.getOrElse(fail("an exact advance must prove"))
    assertEquals(proof.map(_.commitHead - h0), List(1L, 2L, 3L), "proof is EXACTLY the suffix, ascending")
    assertEquals(proof.map(_.op), List("node-upsert", "node-upsert", "severity"), "proof ops match the writes")
    assert(upd.stamp.isDefined, "stamp present")
  }

  test("routingUpdate: suffixHeads bounds the proved suffix to the most recent heads") {
    val s = freshStore()
    val h0 = s.head(forest)
    (1 to 5).foreach(i => s.addNode(node(s"n-ru-m$i", None, 100L + i)))
    assertEquals(s.head(forest), h0 + 5L, "five journaled writes advance head by five")
    val bounded = s.routingUpdate(forest, h0, 2).getOrElse(fail("bounded suffix must prove"))
    assertEquals(bounded.head, h0 + 5L)
    assertEquals(bounded.proof.map(_.map(_.commitHead - h0)), Some(List(4L, 5L)),
      "suffixHeads=2 proves ONLY the last two heads")
    val full = s.routingUpdate(forest, h0, 5).getOrElse(fail("full suffix must prove"))
    assertEquals(full.proof.map(_.map(_.commitHead - h0)), Some(List(1L, 2L, 3L, 4L, 5L)),
      "suffixHeads=5 proves all five")
  }

  test("routingUpdate: a pruned/gapped suffix is UNKNOWN — visible control: restore => proof returns") {
    val s = freshStore()
    val h0 = s.head(forest)
    s.addNode(node("n-ru-g1", None, 100L))
    s.addNode(node("n-ru-g2", Some(NodeId("n-ru-g1")), 101L))
    s.addNode(node("n-ru-g3", Some(NodeId("n-ru-g2")), 102L))
    val h = s.head(forest)
    // Capture the EXACT middle row BEFORE deleting it: the restore must be the EXACT row, never
    // an invented revision.
    val middle = s.journalRange(forest, h0 + 1L, h0 + 3L)
      .flatMap(_.find(_.commitHead == h0 + 2L)).getOrElse(fail("middle row must exist pre-delete"))
    // Delete the MIDDLE journal row (head h0+2): an exact hole in the suffix.
    execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}' AND commit_head = ${h0 + 2}")
    val gapped = s.routingUpdate(forest, h0, 8).getOrElse(fail("update must be Some (head reported)"))
    assertEquals(gapped.head, h, "head still reported despite the gap")
    assertEquals(gapped.proof, None, "a real gap in the suffix => proof None (never trust)")
    // VISIBLE CONTROL: restore the EXACT captured row — its ORIGINAL seq explicitly (never
    // invented), plus payload and head — => the same interval proves again.
    execRaw(s"""INSERT INTO journal (seq, forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
               |VALUES (${middle.seq}, '${forest.value}', '${middle.conversationId.value}', '${middle.op}', ${middle.revBefore},
               |        ${middle.revAfter}, ${middle.ownerAfter.map(o => s"'${o.value}'").getOrElse("NULL")},
               |        ${middle.commitHead})""".stripMargin)
    val restored = s.routingUpdate(forest, h0, 8).getOrElse(fail("update must be Some"))
    assertEquals(restored.proof.map(_.map(_.commitHead - h0)), Some(List(1L, 2L, 3L)),
      "restoring the row restores the full proof")
  }

  test("routingUpdate: a stray journal row AHEAD of the committed head is never part of the proof") {
    val s = freshStore()
    val h0 = s.head(forest)
    s.addNode(node("n-ru-f1", None, 100L))
    val h = s.head(forest)
    // Plant a stray row at head h+1 (AHEAD of the committed head h): the suffix is bounded by
    // commit_head <= head, so the stray row is EXCLUDED and the valid range still proves.
    execRaw(s"""INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
               |VALUES ('${forest.value}', '${SyntheticSeed.targetConv.value}', 'node-upsert', 1, 1, NULL, ${h + 1})""".stripMargin)
    val upd = s.routingUpdate(forest, h0, 8).getOrElse(fail("update must be Some"))
    assertEquals(upd.head, h, "head is the COMMITTED head (not the stray row's head)")
    val proof = upd.proof.getOrElse(fail("the valid range must still prove"))
    assertEquals(proof.map(_.commitHead), List(h0 + 1L), "proof covers ONLY up to the committed head")
    assert(proof.forall(_.commitHead <= h), "no future head is ever proved")
    // VISIBLE CONTROL: remove the stray row => still proves (the stray row was irrelevant).
    execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}' AND commit_head = ${h + 1}")
    assert(s.routingUpdate(forest, h0, 8).flatMap(_.proof).isDefined,
      "control: the valid range still proves without the stray row")
  }

  test("routingUpdate: missing stamp keeps atomic metadata with stamp/proof None — control: restore => known") {
    val s = freshStore()
    val h0 = s.head(forest)
    s.addNode(node("n-ru-s1", None, 100L))
    val hAfter = s.head(forest)
    val prior = stampOf()
    try
      execRaw("DELETE FROM routing_stamp WHERE id = 1")
      // MISSING stamp: the ATOMIC metadata is PRESERVED (same snapshot), but stamp=None +
      // proof=None together mean the consumer can NEVER skip (fail-safe refresh).
      val missing = s.routingUpdate(forest, h0, 8)
      assert(missing.isDefined, "missing stamp: atomic metadata preserved (not an outer None)")
      assertEquals(missing.get.head, hAfter, "metadata head captured despite the missing stamp")
      assertEquals(missing.get.stamp, None, "missing stamp => stamp None => NEVER skip")
      assertEquals(missing.get.proof, None, "missing stamp => proof None (no trust without the stamp)")
    finally
      // Restore to AT LEAST the captured prior values — NEVER reset to 0, NEVER leave deleted.
      execRaw(
        s"""INSERT INTO routing_stamp (id, view_epoch, claim_writes)
           |   VALUES (1, ${math.max(0L, prior._1)}, ${math.max(0L, prior._2)})
           |ON CONFLICT (id) DO UPDATE SET
           |   view_epoch   = GREATEST(routing_stamp.view_epoch, ${math.max(0L, prior._1)}),
           |   claim_writes = GREATEST(routing_stamp.claim_writes, ${math.max(0L, prior._2)})""".stripMargin)
    val after = s.routingUpdate(forest, h0, 8)
    assert(after.isDefined, "restored singleton => Some update")
    assert(after.get.stamp.isDefined, "restored singleton => stamp known")
  }

  test("routingUpdate: an unknown forest is never trusted (outer None); known forest is the control") {
    val s = freshStore()
    assertEquals(s.routingUpdate(ForestId("no-such-forest"), 0L, 8), None,
      "unknown forest => outer None (invalid input; nothing to trust)")
    // VISIBLE CONTROL: the known forest in the SAME database updates atomically.
    val known = s.routingUpdate(forest, s.head(forest), 8)
    assert(known.isDefined, "known forest => Some (atomic metadata preserved)")
    assert(known.get.stamp.isDefined, "known forest => stamp present")
  }

  test("routingUpdate: suffixHeads outside 1..MaxRange and negative previousHead are UNKNOWN") {
    val s = freshStore()
    val h0 = s.head(forest)
    s.addNode(node("n-ru-e1", None, 100L))
    s.addNode(node("n-ru-e2", Some(NodeId("n-ru-e1")), 101L))
    assertEquals(s.routingUpdate(forest, h0, 0), None, "suffixHeads=0 is out of range => None")
    assertEquals(s.routingUpdate(forest, h0, JournalRangeProof.MaxRange + 1), None, "suffixHeads>MaxRange => None")
    assertEquals(s.routingUpdate(forest, h0, -1), None, "negative suffixHeads => None")
    assertEquals(s.routingUpdate(forest, -1, 8), None, "negative previousHead => None")
    // Width-1 EDGE: the suffix is ONLY (head-1, head] = the LAST head.
    val edge = s.routingUpdate(forest, h0, 1).getOrElse(fail("width-1 edge must be Some"))
    assertEquals(edge.proof.map(_.map(_.commitHead - h0)), Some(List(2L)), "width-1 proves ONLY the last head")
  }

  test("routingUpdate: concurrent journaled writers settle to a CONSISTENT atomic update") {
    val s = freshStore()
    val h0 = s.head(forest)
    val n = 3
    val errs = scala.collection.mutable.ListBuffer.empty[String]
    val startGate = new java.util.concurrent.CountDownLatch(1)
    val workers: List[Thread] = (0 until n).toList.map { i =>
      val th = new Thread(new Runnable {
        def run(): Unit =
          try
            // BOUNDED await (a stuck gate can never block a worker forever) + the REAL journaled
            // store operation (PgStore is connection-per-op, so concurrent writers are safe).
            // The await result is REQUIRED: a false (timeout) throws instead of proceeding.
            val gated = startGate.await(20L, java.util.concurrent.TimeUnit.SECONDS)
            if !gated then throw new java.util.concurrent.TimeoutException("startGate await timed out")
            s.addNode(node(s"n-ru-c$i", None, 100L + i)) // journaled addNode, advances head
          catch
            case e: Throwable =>
              errs.synchronized(errs += e.toString)
              ()
      })
      th.setDaemon(true) // no orphan thread can block JVM / test exit
      th.start()
      th
    }
    val deadline = System.currentTimeMillis() + 60000L // bounded TOTAL wait
    try
      startGate.countDown() // release all writers simultaneously
      workers.foreach(th => th.join(math.max(1L, deadline - System.currentTimeMillis())))
      assert(workers.forall(th => !th.isAlive), "all writers finished (no hang)")
      assert(errs.isEmpty, s"no writer failed: ${errs.mkString("; ")}")
      // SETTLED: commit_head is assigned under the head lock at commit time, so the writers'
      // heads are contiguous; the atomic update must agree with the separate reads (PARITY).
      val hFinal = s.head(forest)
      assertEquals(hFinal, h0 + n.toLong, "three concurrent journaled writers advanced head by three")
      val upd = s.routingUpdate(forest, h0, 16).getOrElse(fail("settled update must be Some"))
      assertEquals(upd.head, s.head(forest), "atomic head == separate head read (parity)")
      assertEquals(upd.coverage, s.journalCoverage(forest), "atomic coverage == separate coverage read (parity)")
      assertEquals(upd.stamp, s.routingSample(forest)._3, "atomic stamp == separate routingSample stamp (parity)")
      assert(upd.stamp.isDefined, "atomic stamp present")
      val proved = upd.proof.getOrElse(fail("the contiguous advance must prove")).map(_.commitHead)
      assertEquals(proved, (h0 + 1L to hFinal).toList, "the writers' heads are contiguous and fully proved")
    finally
      startGate.countDown()
      workers.foreach(th => th.join(3000L))
  }

  // =============================================================================
  // routingWatch handle regressions (ADDITIVE, m2-A-watch-1654): REAL-PostgreSQL behavior of
  // the private forest-bound handle — standalone-vs-handle update equivalence, real advance +
  // stamp-only change (same head), bounded timeout/verified wait, real gap with exact
  // seq+payload+head restore control, and terminal idempotent close. Existing tests above are
  // UNCHANGED/UNWEAKENED.
  // =============================================================================

  test("routingWatch: the handle update EQUALS the standalone update on real data") {
    val s = freshStore()
    s.addNode(node("n-rw-1", None, 100L))
    val watch = s.openRoutingWatch(forest)
    try
      val standalone = s.routingUpdate(forest, 0L, 8)
      val viaHandle1 = watch.routingUpdate(0L, 8)
      val viaHandle2 = watch.routingUpdate(0L, 8) // repeated: SAME owned connection
      assertEquals(standalone, viaHandle1, "handle update == standalone update (factored SQL)")
      assertEquals(standalone, viaHandle2, "repeated handle updates are stable")
      assert(viaHandle1.isDefined, "known forest => Some (atomic metadata)")
      assert(viaHandle1.get.stamp.isDefined, "stamp present")
      assert(viaHandle1.get.proof.isDefined, "an advancing head proves the bounded suffix")
    finally watch.close()
  }

  test("routingWatch: real advance AND stamp-only change (same head) through ONE handle") {
    val s = freshStore()
    val watch = s.openRoutingWatch(forest)
    try
      val idle = watch.routingUpdate(0L, 8).getOrElse(fail("idle update must be Some"))
      assertEquals(idle.head, 0L, "seeded head is 0")
      assertEquals(idle.proof, None, "no advance => no proof")
      // REAL advance: a journaled write moves the watermark and proves the bounded suffix.
      s.addNode(node("n-rw-2", None, 100L))
      val advanced = watch.routingUpdate(0L, 8).getOrElse(fail("advanced update must be Some"))
      assertEquals(advanced.head, 1L, "the watermark advanced")
      assert(advanced.proof.isDefined, "the advance proves the bounded suffix")
      // STAMP-ONLY change: an unjournaled hide bumps viewEpoch; head is UNCHANGED (same head),
      // the stamp MOVES, and the proved suffix is identical.
      hide(SyntheticSeed.otherOakConv)
      val stampOnly = watch.routingUpdate(0L, 8).getOrElse(fail("stamp-only update must be Some"))
      assertEquals(stampOnly.head, advanced.head, "same head (no journaled write)")
      assert(stampOnly.stamp != advanced.stamp, "the stamp MOVED (viewEpoch bumped) at the same head")
      assertEquals(stampOnly.proof, advanced.proof, "the same suffix proves identically")
    finally watch.close()
  }

  test("routingWatch: wait returns TRUE on verified coverage and FALSE on a bounded timeout") {
    val s = freshStore()
    val watch = s.openRoutingWatch(forest)
    try
      s.addNode(node("n-rw-3", None, 100L)) // journaled: coverage >= 1
      assertEquals(watch.awaitJournalChange(0L, 2000L), true,
        "coverage exceeds the target in-snapshot => true")
      val t0 = System.nanoTime()
      assertEquals(watch.awaitJournalChange(s.journalCoverage(forest) + 1000000L, 150L), false,
        "unreachable target => bounded FALSE (timeout WITHOUT verified advancement)")
      val elapsedMs = (System.nanoTime() - t0) / 1000000L
      assert(elapsedMs >= 100L && elapsedMs < 5000L, s"bounded by the deadline: ${elapsedMs}ms")
    finally watch.close()
  }

  test("routingWatch: a real gap yields proof None; exact captured-row (seq+payload+head) restore is the control") {
    val s = freshStore()
    val h0 = s.head(forest)
    s.addNode(node("n-rw-4a", None, 100L))
    s.addNode(node("n-rw-4b", Some(NodeId("n-rw-4a")), 101L))
    s.addNode(node("n-rw-4c", Some(NodeId("n-rw-4b")), 102L))
    val watch = s.openRoutingWatch(forest)
    try
      // Capture the EXACT middle row BEFORE deleting it (restore = exact seq+payload+head).
      val middle = s.journalRange(forest, h0 + 1L, h0 + 3L)
        .flatMap(_.find(_.commitHead == h0 + 2L)).getOrElse(fail("middle row must exist pre-delete"))
      execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}' AND commit_head = ${h0 + 2}")
      val gapped = watch.routingUpdate(h0, 8).getOrElse(fail("update must be Some (head reported)"))
      assertEquals(gapped.head, h0 + 3L, "head still reported despite the gap")
      assertEquals(gapped.proof, None, "a real gap in the suffix => proof None (never trust)")
      // VISIBLE CONTROL: restore the EXACT captured row => the same interval proves again.
      execRaw(s"""INSERT INTO journal (seq, forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
                 |VALUES (${middle.seq}, '${forest.value}', '${middle.conversationId.value}', '${middle.op}', ${middle.revBefore},
                 |        ${middle.revAfter}, ${middle.ownerAfter.map(o => s"'${o.value}'").getOrElse("NULL")},
                 |        ${middle.commitHead})""".stripMargin)
      val restored = watch.routingUpdate(h0, 8).getOrElse(fail("update must be Some"))
      assertEquals(restored.proof.map(_.map(_.commitHead - h0)), Some(List(1L, 2L, 3L)),
        "restoring the exact row restores the full proof")
    finally watch.close()
  }

  test("routingWatch: terminal close is idempotent; post-close ops fail closed WITHOUT reconnect") {
    val s = freshStore()
    s.addNode(node("n-rw-5", None, 100L))
    val watch = s.openRoutingWatch(forest)
    try
      assert(watch.routingUpdate(0L, 8).isDefined, "the handle serves before close")
      watch.close()
      watch.close() // idempotent
      assertEquals(watch.routingUpdate(0L, 8), None, "post-close update fails closed (None)")
      assertEquals(watch.awaitJournalChange(0L, 100L), false, "post-close wait fails closed (false)")
    finally watch.close() // terminal + idempotent: safe after the explicit close too
  }

  /** TEST-LOCAL named PgStore subclass (m2-A-watch-1654 review): REAL one-connection
   *  instrumentation — counts openWatchConn calls and stores the ACTUAL latest Connection so
   *  the test can verify isClosed (live during use; closed by the terminal close). The
   *  standalone paths ride the private open() and are NOT counted. */
  private final class CountingPgStore(url: String, user: String, password: String)
      extends PgStore(url, user, password):
    @volatile var watchOpens: Int = 0
    @volatile var lastWatchConn: Connection = null
    override protected def openWatchConn(): Connection =
      watchOpens += 1
      val c = super.openWatchConn()
      lastWatchConn = c
      c

  test("routingWatch: REAL one-connection proof — updates/waits/advance/same-head-stamp ride ONE LIVE connection across committed changes") {
    freshStore() // seed the shared fixture DB first (existing helper; head resets to 0)
    val cs = new CountingPgStore(cfg.url, cfg.user, cfg.password)
    val watch = cs.openRoutingWatch(forest)
    try
      val u1 = watch.routingUpdate(0L, 8).getOrElse(fail("seeded update must be Some"))
      assertEquals(u1.head, 0L, "freshly seeded head is 0")
      assertEquals(u1.proof, None, "no advance => no proof")
      // A REAL committed change: journaled write + verified coverage wait on the SAME handle.
      cs.addNode(node("n-rw-6", None, 100L))
      assertEquals(watch.awaitJournalChange(0L, 2000L), true, "coverage crossed on the owned conn")
      val u2 = watch.routingUpdate(0L, 8).getOrElse(fail("advanced update must be Some"))
      assertEquals(u2.head, 1L, "the watermark advanced")
      assertEquals(u2.proof.map(_.map(_.commitHead)), Some(List(1L)),
        "the FULL bounded suffix proves (single committed entry)")
      // STAMP-ONLY at the SAME head: previousHead == advanced.head => moved stamp, None proof.
      hide(SyntheticSeed.otherOakConv)
      val u3 = watch.routingUpdate(u2.head, 8).getOrElse(fail("same-head update must be Some"))
      assertEquals(u3.head, u2.head, "same head (previousHead == advanced head)")
      assert(u3.stamp != u2.stamp, "the stamp MOVED at the same head (viewEpoch bumped)")
      assertEquals(u3.proof, None, "no advance => proof None")
      // ONE owned connection across ALL handle ops; the connection is LIVE throughout.
      assertEquals(cs.watchOpens, 1, "openWatchConn called EXACTLY ONCE across all handle ops")
      assert(!cs.lastWatchConn.isClosed, "the owned connection is LIVE during use")
    finally
      watch.close() // close in finally; NEVER mask an original failure with a second one
    // AFTER try/finally (never masks the original SQL failure):
    assert(cs.lastWatchConn != null && cs.lastWatchConn.isClosed,
      "terminal close closed the owned connection")
  }