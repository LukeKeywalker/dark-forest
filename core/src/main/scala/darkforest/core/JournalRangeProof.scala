package darkforest.core

/**
 * The EXACT-contiguity validator for [[ForestReadStore.journalRange]]: `Some(rows)` iff the
 * range is trivially empty (`throughHead == afterHead`), or `entries` is EXACTLY the
 * contiguous ordered forest-scoped commit_head sequence `(afterHead, throughHead]` — one row
 * per committed head, ascending, no duplicates, no extras, forest matching. Anything else is
 * `None` (UNKNOWN — callers re-read; never fuzzy). Keyed on `commit_head`, NEVER a sequence
 * number. Heads are non-negative by construction (the head counter): a negative `afterHead`
 * is a caller error => `None`, never a proof. Overflow-safe for every `Long` head pair
 * (the range width is computed by subtraction of two non-negative longs; heads within
 * `MaxRange` of `Long.MaxValue` are rejected as unknown).
 */
object JournalRangeProof:

  /** Hard bound: a range wider than this is UNKNOWN (None) — cheap by construction. */
  val MaxRange: Int = 256

  def prove(entries: List[JournalEntry], forestId: ForestId, afterHead: Long, throughHead: Long)
      : Option[List[JournalEntry]] =
    if afterHead < 0L then None // caller error: unknown, never a proof
    else if throughHead < afterHead then None // inverted: unknown
    else if throughHead == afterHead then Some(Nil) // the ONLY empty case
    else if throughHead > Long.MaxValue - MaxRange.toLong then None // overflow guard: bounds
      // the head walk (h <= throughHead + 1 <= Long.MaxValue - MaxRange) and the width
      // subtraction (throughHead - afterHead <= Long.MaxValue - MaxRange) — no overflow
    else if throughHead - afterHead > MaxRange.toLong then None // oversize: unknown
    else
      val out = List.newBuilder[JournalEntry]
      var h = afterHead + 1L
      val it = entries.iterator
      var valid = true
      while valid && it.hasNext do
        val e = it.next()
        // commit_head must equal the expected head EXACTLY (ascending, one per head, no
        // duplicates), forest must match. The strict walk rejects any deviation.
        valid = e.commitHead == h && e.forestId == forestId
        if valid then
          out += e
          h += 1L
      if valid && h == throughHead + 1L && !it.hasNext then Some(out.result()) else None
