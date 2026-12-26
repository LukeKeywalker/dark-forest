package darkforest.postgres

import darkforest.core.*
import java.sql.{Connection, DriverManager}

// =============================================================================
// Focused tests for the journal-change dependency (tools/engine/m2-reads.md A2)
// against REAL PostgreSQL: exact contiguity, head bounds, a REAL gap (deleted
// row), pruning, legacy NULL commit_head rows, foreign-forest rows, and a STRAY
// future journal row ahead of the committed head. Every negative carries a
// VISIBLE CONTROL (restore => proof returns). Requires the isolated lifecycle
// (tools/engine/pg-lifecycle.sh start) and a live grant.
// =============================================================================

class PgJournalRangeSpec extends munit.FunSuite:

  private val cfg = PgTestEnv.get
  private val forest = SyntheticSeed.forestId
  private val foreign = ForestId("foreign-f")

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

  /** Test-only DB mutation (sanctioned pattern: live gap/pruning/legacy/foreign/stray rows). */
  private def execRaw(sql: String): Unit =
    val c = conn()
    try using(c.createStatement())(_.execute(sql))
    finally c.close()

  private def freshStore(): PgStore =
    val store = PgStore.create(cfg.url, cfg.user, cfg.password)
    Seed.seed(cfg.url, cfg.user, cfg.password)
    store

  // Parentless nodes must be Roots; Runs require a parent (the store validates this).
  private def node(id: String, parent: Option[NodeId], birth: Long, severity: Long = 1L): TreeNode =
    val kind = if parent.isEmpty then NodeKind.Root else NodeKind.Run
    TreeNode(NodeId(id), forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      kind, parent, ConversationStatus.Growing, archived = false, hidden = false,
      birth = birth, severity = severity)

  /** Three real writes: node-upsert, node-upsert, severity — heads h0+1..h0+3. */
  private def threeWrites(s: PgStore): Long =
    val h0 = s.head(forest)
    s.addNode(node("n-a", None, 100L))
    s.addNode(node("n-a-1", Some(NodeId("n-a")), 101L))
    s.updateSeverity(NodeId("n-a-1"), 5L)
    h0

  test("exact contiguity: three real writes prove exactly, ordered by commit_head") {
    val s = freshStore()
    val h0 = threeWrites(s)
    assertEquals(s.head(forest), h0 + 3L)
    assertEquals(s.journalRange(forest, h0, h0 + 3L).map(_.map(e => (e.commitHead - h0, e.op))),
      Some(List((1L, "node-upsert"), (2L, "node-upsert"), (3L, "severity"))))
    // equal range: the ONLY empty case
    assertEquals(s.journalRange(forest, h0 + 3L, h0 + 3L), Some(Nil))
  }

  test("head bounds: beyond the committed head, oversize, negative and inverted are UNKNOWN") {
    val s = freshStore()
    val h0 = threeWrites(s)
    val h = s.head(forest)
    assertEquals(s.journalRange(forest, h, h + 1L), None) // beyond committed head: no row there
    assertEquals(s.journalRange(forest, h0, h0 + 300L), None) // oversize (> 256)
    assertEquals(s.journalRange(forest, -1L, h0 + 2L), None) // negative afterHead
    assertEquals(s.journalRange(forest, h0 + 3L, h0 + 1L), None) // inverted
    assertEquals(s.journalRange(forest, h0 + 2L, h0 + 4L), None) // head h0+4 does not exist
  }

  test("stray future journal row ahead of the committed head never covers") {
    val s = freshStore()
    val h0 = threeWrites(s)
    val h = s.head(forest)
    // A stray row committing head h+1 exists, but the forest head is still h: the head_ok
    // snapshot check must reject the interval (throughHead > committed head => unknown),
    // even though a row physically exists at h+1.
    execRaw(s"""INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
               |VALUES ('${forest.value}', '${SyntheticSeed.targetConv.value}', 'node-upsert', 1, 1, NULL, ${h + 1})""".stripMargin)
    assertEquals(s.journalRange(forest, h, h + 1L), None,
      "a stray row ahead of the committed head must never produce a proof")
    assertEquals(s.journalRange(forest, h0, h + 1L), None)
    // VISIBLE CONTROL: remove the stray row; the real contiguous range (h0, h] still proves.
    execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}' AND commit_head = ${h + 1}")
    assert(s.journalRange(forest, h0, h).isDefined, "the real contiguous range still proves")
  }

  test("REAL gap (deleted row) is UNKNOWN — visible control: restore => proof returns") {
    val s = freshStore()
    val h0 = threeWrites(s)
    // Delete the row committing head h0+2: an exact hole in the interval.
    execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}' AND commit_head = ${h0 + 2}")
    assertEquals(s.journalRange(forest, h0, h0 + 3L), None, "a real gap must never be covered")
    // VISIBLE CONTROL: restore the exact row => the same interval proves again.
    execRaw(s"""INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
               |VALUES ('${forest.value}', '${SyntheticSeed.targetConv.value}', 'node-upsert', 1, 1, NULL, ${h0 + 2})""".stripMargin)
    assert(s.journalRange(forest, h0, h0 + 3L).isDefined, "restoring the row restores the proof")
  }

  test("pruning below a floor: proof above the floor survives; crossing the floor is UNKNOWN") {
    val s = freshStore()
    val h0 = threeWrites(s)
    // Prune the oldest journal row (head h0+1): retention-style cleanup.
    execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}' AND commit_head = ${h0 + 1}")
    // Range entirely ABOVE the pruned row still proves (heads h0+2, h0+3 contiguous).
    assertEquals(s.journalRange(forest, h0 + 1L, h0 + 3L).map(_.map(_.commitHead - h0)),
      Some(List(2L, 3L)))
    // Range CROSSING the pruned row is UNKNOWN (head h0+1 missing).
    assertEquals(s.journalRange(forest, h0, h0 + 3L), None)
  }

  test("legacy NULL commit_head never covers — visible control: restore => proof returns") {
    val s = freshStore()
    val h0 = threeWrites(s)
    // Simulate a pre-V3 legacy row: its commit position is lost (NULL).
    execRaw(s"UPDATE journal SET commit_head = NULL WHERE forest_id = '${forest.value}' AND commit_head = ${h0 + 2}")
    assertEquals(s.journalRange(forest, h0, h0 + 3L), None, "a legacy row must never cover")
    // VISIBLE CONTROL: restore the commit position => the interval proves again.
    execRaw(s"UPDATE journal SET commit_head = ${h0 + 2} WHERE forest_id = '${forest.value}' AND commit_head IS NULL")
    assert(s.journalRange(forest, h0, h0 + 3L).isDefined)
  }

  test("foreign-forest row never covers — visible control: restore main row => proof returns") {
    val s = freshStore()
    val h0 = threeWrites(s)
    // Remove main's head h0+2 row and plant a FOREIGN-forest row at the same head
    // (the unique index is per-forest, so both can coexist; foreign must not cover).
    execRaw(s"DELETE FROM journal WHERE forest_id = '${forest.value}' AND commit_head = ${h0 + 2}")
    execRaw(s"""INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
               |VALUES ('${foreign.value}', '${SyntheticSeed.targetConv.value}', 'node-upsert', 1, 1, NULL, ${h0 + 2})""".stripMargin)
    assertEquals(s.journalRange(forest, h0, h0 + 3L), None, "a foreign row must never cover main")
    // VISIBLE CONTROL: restore main's row => the interval proves (foreign row stays, harmless).
    execRaw(s"""INSERT INTO journal (forest_id, conversation_id, op, rev_before, rev_after, owner_after, commit_head)
               |VALUES ('${forest.value}', '${SyntheticSeed.targetConv.value}', 'node-upsert', 1, 1, NULL, ${h0 + 2})""".stripMargin)
    assert(s.journalRange(forest, h0, h0 + 3L).isDefined)
  }
