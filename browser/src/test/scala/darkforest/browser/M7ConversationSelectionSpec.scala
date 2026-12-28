package darkforest.browser

import darkforest.wire.M2NodeRecord

/**
 * M8 lane E — browser-module unit tests for the B-ancestry conversation
 * source resolver ([[M7ConversationSelection]]) behind the per-conversation
 * trusted "Open conversation" link.
 *
 * PINS THE FROZEN CONTRACT (M7-REOPEN-OPEN-CONVERSATION): the FIRST PRESENT
 * candidate wins, in the fixed preference order
 *   selected row `linkConversation` -> selected row `conversation`
 *   -> nearest loaded ANCESTOR `linkConversation` -> its `conversation`
 *   -> the authorized selection resolution;
 * the helper is PRESENCE-ONLY (it never validates an id — the single final
 * validation is `M7CanvasLinks.target`, which fails closed), NEVER invents
 * an id from a run/node id, NEVER requires a claim/write grant, and the
 * ancestry walk is bounded (64 hops, malformed-cycle safe).
 *
 * CLAIM SCOPE IS SEPARATE: a link candidate is never a claim, a claim is
 * never a link redirect (docs/m7-open-conversation.md). Synthetic rows only.
 */
final class M7ConversationSelectionSpec extends munit.FunSuite:

  // ---------------------------------------------------------------- fixtures

  /** One synthetic loaded row: only the identity/link fields matter here. */
  private def row(
      id: String,
      parent: Option[String] = None,
      conversation: Option[String] = None,
      linkConversation: Option[String] = None,
  ): M2NodeRecord =
    M2NodeRecord(
      id = id,
      born = 0.0,
      state = "Live",
      parent = parent,
      conversation = conversation,
      linkConversation = linkConversation,
      assignment = None,
      badge = "",
      depth = 0,
      severity = 0,
      slot = 0,
      folded = false,
      topLevelCanvas = None,
      aggregateRuns = None,
      aggregateActivity = None,
      claim = None,
    )

  // ---------------------------------------------------------------- preference order

  test("the selected row's OWN linkConversation wins over its conversation") {
    val rows = List(row("n1", conversation = Some("conv-own"), linkConversation = Some("conv-link")))
    assertEquals(M7ConversationSelection.source("n1", rows, None), Some("conv-link"))
  }

  test("absent linkConversation falls back to the row's own conversation") {
    val rows = List(row("n1", conversation = Some("conv-own")))
    assertEquals(M7ConversationSelection.source("n1", rows, Some("conv-resolved")), Some("conv-own"))
  }

  test("no candidate on the row: the nearest loaded ancestor's linkConversation wins") {
    val rows = List(
      row("root", conversation = Some("conv-root"), linkConversation = Some("conv-root-link")),
      row("mid", parent = Some("root")),
      row("leaf", parent = Some("mid")),
    )
    // The NEAREST candidate ancestor (root) wins; mid carries nothing.
    assertEquals(M7ConversationSelection.source("leaf", rows, Some("conv-resolved")), Some("conv-root-link"))
  }

  test("nearest ancestor by PRESENCE: a nearer ancestor without candidates yields to the next, a farther one answers") {
    val rows = List(
      row("root", conversation = Some("conv-root")),
      row("mid", parent = Some("root")), // no candidates — skipped
      row("leaf", parent = Some("mid")),
    )
    assertEquals(M7ConversationSelection.source("leaf", rows, None), Some("conv-root"))
  }

  test("an ancestor's linkConversation beats its conversation") {
    val rows = List(
      row("root", conversation = Some("conv-root"), linkConversation = Some("conv-link")),
      row("leaf", parent = Some("root")),
    )
    assertEquals(M7ConversationSelection.source("leaf", rows, None), Some("conv-link"))
  }

  test("a candidate OUTSIDE the ancestry (unrelated loaded row) is never used") {
    val rows = List(
      row("root", conversation = Some("conv-root")),
      row("leaf", parent = Some("root")),
      row("sibling", conversation = Some("conv-sibling")), // not an ancestor of leaf
    )
    assertEquals(M7ConversationSelection.source("leaf", rows, None), Some("conv-root"))
  }

  test("nothing present: the authorized selection resolution is the last candidate") {
    val rows = List(row("leaf"))
    assertEquals(M7ConversationSelection.source("leaf", rows, Some("conv-resolved")), Some("conv-resolved"))
  }

  test("no candidate and no resolution: None — never an invented id") {
    val rows = List(row("leaf"))
    assertEquals(M7ConversationSelection.source("leaf", rows, None), None)
    // An unknown selected id with no resolution also fails closed.
    assertEquals(M7ConversationSelection.source("nunknown", rows, None), None)
  }

  test("an unknown selected id still honours the supplied resolution") {
    val rows = List(row("leaf"))
    assertEquals(M7ConversationSelection.source("nunknown", rows, Some("conv-resolved")), Some("conv-resolved"))
  }

  // ---------------------------------------------------------------- presence-only semantics

  test("PRESENCE-only: a present-but-invalid explicit value flows through unfiltered") {
    // The helper NEVER validates (that is M7CanvasLinks.target's single
    // final job, which fails closed): an invalid linkConversation still
    // beats the row's valid conversation — no silent fallback.
    val rows = List(row("n1", conversation = Some("conv-ok"), linkConversation = Some("bad id!")))
    assertEquals(M7ConversationSelection.source("n1", rows, Some("conv-resolved")), Some("bad id!"))
  }

  test("an empty-string conversation is PRESENT and flows through (validation stays downstream)") {
    val rows = List(row("n1", conversation = Some("")))
    assertEquals(M7ConversationSelection.source("n1", rows, None), Some(""))
  }

  // ---------------------------------------------------------------- bounded ancestry walk

  /** Chain n0 (selected) -> n1 -> ... -> nK; the candidate sits on ancestor
   *  index `candidateOn` (n1 is the first ancestor). */
  private def chain(max: Int, candidateOn: Int): List[M2NodeRecord] =
    (0 to max).toList.map { i =>
      row(
        s"n$i",
        parent = (if i < max then Some(s"n${i + 1}") else None),
        conversation = (if i == candidateOn then Some("conv-deep") else None),
      )
    }

  test("the ancestry walk finds a candidate at the 64th ancestor (guard boundary)") {
    // n1..n64 are ancestors; the walk checks them at hops 0..63 (< 64).
    assertEquals(M7ConversationSelection.source("n0", chain(64, 64), None), Some("conv-deep"))
  }

  test("the ancestry walk is bounded: a candidate at the 65th ancestor is NOT found") {
    // hops reaches the guard (>= 64) before the 65th ancestor is checked.
    assertEquals(M7ConversationSelection.source("n0", chain(65, 65), None), None)
  }

  test("a malformed parent CYCLE terminates (bounded walk, no hang, no invention)") {
    val cycle = List(
      row("a", parent = Some("b")),
      row("b", parent = Some("a")), // a <-> b cycle, no candidates
      row("c", parent = Some("a")),
    )
    assertEquals(M7ConversationSelection.source("c", cycle, None), None)
    // A self-parent cycle likewise terminates.
    val selfCycle = List(row("a", parent = Some("a")))
    assertEquals(M7ConversationSelection.source("a", selfCycle, None), None)
  }

  test("a candidate beyond a cycle's hop budget is never reached (fail closed)") {
    // Cycle a<->b plus a deep tail: the walk exhausts its budget and returns
    // None rather than looping or guessing.
    val rows =
      List(row("a", parent = Some("b")), row("b", parent = Some("a"))) ++
        (3 to 70).map(i => row(s"n$i", parent = Some(s"n${i + 1}"),
          conversation = (if i == 70 then Some("conv-deep") else None)))
    assertEquals(M7ConversationSelection.source("a", rows, None), None)
  }