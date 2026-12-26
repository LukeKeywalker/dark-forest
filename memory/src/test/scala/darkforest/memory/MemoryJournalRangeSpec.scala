package darkforest.memory

import darkforest.core.*

// =============================================================================
// Focused PURE tests for the journal-change dependency (tools/engine/m2-reads.md
// A2): the exact-contiguity validator (JournalRangeProof) and the memory store's
// `journalRange`. Runs on the reference interpreter + pure hand-built entries;
// no PostgreSQL / Docker / lifecycle.
// =============================================================================

class MemoryJournalRangeSpec extends munit.FunSuite:

  private val forest = SyntheticSeed.forestId
  private val other = ForestId("other-forest")

  // Parentless nodes must be Roots; Runs require a parent (both stores validate this).
  private def node(id: String, parent: Option[NodeId], birth: Long, severity: Long = 1L): TreeNode =
    val kind = if parent.isEmpty then NodeKind.Root else NodeKind.Run
    TreeNode(NodeId(id), forest, SyntheticSeed.oak, SyntheticSeed.targetConv,
      kind, parent, ConversationStatus.Growing, archived = false, hidden = false,
      birth = birth, severity = severity)

  private def entry(head: Long, f: ForestId = forest, op: String = "node-upsert"): JournalEntry =
    JournalEntry(seq = head, forestId = f, conversationId = SyntheticSeed.targetConv,
      op = op, revBefore = 1L, revAfter = 1L, ownerAfter = None, commitHead = head)

  // ---- JournalRangeProof.prove — the pure validator (single source of truth) ----

  test("prove: exact contiguous range is proven, in commit_head order") {
    val rows = List(entry(1L), entry(2L), entry(3L))
    assertEquals(JournalRangeProof.prove(rows, forest, 0L, 3L).map(_.map(_.commitHead)),
      Some(List(1L, 2L, 3L)))
  }

  test("prove: a gap is UNKNOWN (None) — never fuzzy") {
    // heads 1,2,4 for range (0,4]: head 3 missing.
    val rows = List(entry(1L), entry(2L), entry(4L))
    assertEquals(JournalRangeProof.prove(rows, forest, 0L, 4L), None)
  }

  test("prove: duplicate head is UNKNOWN") {
    val rows = List(entry(1L), entry(1L), entry(2L))
    assertEquals(JournalRangeProof.prove(rows, forest, 0L, 2L), None)
  }

  test("prove: foreign-forest row never covers") {
    val rows = List(entry(1L, f = other))
    assertEquals(JournalRangeProof.prove(rows, forest, 0L, 1L), None)
  }

  test("prove: descending order is UNKNOWN") {
    val rows = List(entry(2L), entry(1L))
    assertEquals(JournalRangeProof.prove(rows, forest, 0L, 2L), None)
  }

  test("prove: extra rows beyond the range are UNKNOWN (strict length)") {
    val rows = List(entry(1L), entry(2L), entry(3L))
    assertEquals(JournalRangeProof.prove(rows, forest, 0L, 2L), None)
  }

  test("prove: legacy commit_head 0 can never cover (same rule as covers)") {
    val legacy = JournalEntry(seq = 1L, forestId = forest, conversationId = SyntheticSeed.targetConv,
      op = "node-upsert", revBefore = 1L, revAfter = 1L, ownerAfter = None, commitHead = 0L)
    assertEquals(JournalRangeProof.prove(List(legacy), forest, 0L, 1L), None)
  }

  test("prove: oversize range is UNKNOWN; the boundary (256) is still proven") {
    val rows257 = (1L to 257L).map(h => entry(h)).toList
    assertEquals(JournalRangeProof.prove(rows257, forest, 0L, 257L), None) // > 256
    val rows256 = (1L to 256L).map(h => entry(h)).toList
    assert(JournalRangeProof.prove(rows256, forest, 0L, 256L).isDefined) // == 256 allowed
  }

  test("prove: negative afterHead is a caller error => UNKNOWN, never a proof") {
    assertEquals(JournalRangeProof.prove(List(entry(1L)), forest, -1L, 1L), None)
  }

  test("prove: inverted range is UNKNOWN (only EQUAL is the empty case)") {
    assertEquals(JournalRangeProof.prove(Nil, forest, 5L, 3L), None)
    assertEquals(JournalRangeProof.prove(List(entry(1L)), forest, 3L, 1L), None)
  }

  test("prove: equal range is the ONLY empty case => Some(Nil)") {
    assertEquals(JournalRangeProof.prove(Nil, forest, 5L, 5L), Some(Nil))
  }

  test("prove: overflow guard — heads near Long.MaxValue are UNKNOWN, never wrap") {
    assertEquals(JournalRangeProof.prove(Nil, forest, 0L, Long.MaxValue), None)
    assertEquals(JournalRangeProof.prove(List(entry(Long.MaxValue - 1L)), forest,
      Long.MaxValue - 10L, Long.MaxValue), None)
  }

  // ---- store-level: REAL writer paths (memory interpreter) ----

  test("store: real writers produce an exactly contiguous head-indexed journal") {
    val s = MemoryStore()
    val h0 = s.head(forest)
    s.addNode(node("n-a", None, 100L)) // Root, parentless
    s.addNode(node("n-a-1", Some(NodeId("n-a")), 101L)) // Run under the root
    s.updateSeverity(NodeId("n-a-1"), 5L) // severity (non-root: allowed)
    assertEquals(s.head(forest), h0 + 3L)
    assertEquals(s.journalRange(forest, h0, h0 + 3L).map(_.map(e => (e.commitHead - h0, e.op))),
      Some(List((1L, "node-upsert"), (2L, "node-upsert"), (3L, "severity"))))
    // equal range: the ONLY empty case
    assertEquals(s.journalRange(forest, h0 + 3L, h0 + 3L), Some(Nil))
    // bounds fail CLOSED (None = unknown => callers re-read)
    assertEquals(s.journalRange(forest, -1L, h0 + 2L), None) // negative
    assertEquals(s.journalRange(forest, h0 + 3L, h0 + 1L), None) // inverted
    assertEquals(s.journalRange(forest, h0, h0 + 258L), None) // oversize
    assertEquals(s.journalRange(forest, h0 + 2L, h0 + 4L), None) // beyond committed head
    assertEquals(s.journalRange(forest, h0, h0 + 4L), None) // through-head beyond committed head
    // foreign forest: those heads do not exist there => unknown
    assertEquals(s.journalRange(other, h0, h0 + 3L), None)
  }
