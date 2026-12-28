package darkforest.browser

import darkforest.wire.M2NodeRecord

/**
 * M8 lane E — browser-module unit tests for the READ-ONLY conversation
 * source resolver ([[M7ConversationSelection.readonlySource]]) behind the
 * per-conversation trusted "Open conversation" link on a DECLARED read-only
 * surface.
 *
 * PINS THE M8 CONTRACT:
 *  - the target is the SERVER-AUTHORIZED own link / nearest authorized loaded
 *    ancestor ONLY — there is NO correlated-resolution (structural claim
 *    root) fallback (the method simply has no resolution parameter);
 *  - a GEOMETRY-ONLY row (aggregate/band cluster summary — `aggregateRuns`
 *    present) is NEVER a link source, and the ancestry walk STOPS at one
 *    (the hierarchy through a provisional cluster row is not trusted);
 *  - an ancestor that is not loaded fails closed (never an invented id);
 *  - the walk is PRESENCE-only (validation is `M7CanvasLinks.target`'s single
 *    final job — a read-only target rejects a present-but-invalid value) and
 *    bounded (64 hops, malformed-cycle safe).
 *
 * Synthetic rows only; no real data, no credentials.
 */
final class M7ConversationSelectionReadonlySpec extends munit.FunSuite:

  // ---------------------------------------------------------------- fixtures

  /** One synthetic loaded row: only the identity/link/geometry fields matter
   *  here. `aggregateRuns = Some(n)` marks a GEOMETRY-ONLY (cluster) row. */
  private def row(
      id: String,
      parent: Option[String] = None,
      conversation: Option[String] = None,
      linkConversation: Option[String] = None,
      aggregateRuns: Option[Int] = None,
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
      aggregateRuns = aggregateRuns,
      aggregateActivity = None,
      claim = None,
    )

  // ---------------------------------------------------------------- own row

  test("the selected row's OWN linkConversation wins over its conversation") {
    val rows = List(row("n1", conversation = Some("conv-own"), linkConversation = Some("conv-link")))
    assertEquals(M7ConversationSelection.readonlySource("n1", rows), Some("conv-link"))
  }

  test("absent linkConversation falls back to the row's own conversation") {
    val rows = List(row("n1", conversation = Some("conv-own")))
    assertEquals(M7ConversationSelection.readonlySource("n1", rows), Some("conv-own"))
  }

  // ---------------------------------------------------------------- ancestor walk

  test("no own candidate: the nearest loaded ancestor's linkConversation wins") {
    val rows = List(
      row("root", conversation = Some("conv-root"), linkConversation = Some("conv-root-link")),
      row("mid", parent = Some("root")),
      row("leaf", parent = Some("mid")),
    )
    assertEquals(M7ConversationSelection.readonlySource("leaf", rows), Some("conv-root-link"))
  }

  test("an ancestor's linkConversation beats its conversation") {
    val rows = List(
      row("root", conversation = Some("conv-root"), linkConversation = Some("conv-link")),
      row("leaf", parent = Some("root")),
    )
    assertEquals(M7ConversationSelection.readonlySource("leaf", rows), Some("conv-link"))
  }

  test("a nearer ancestor WITHOUT candidates yields to the next; a farther one answers") {
    val rows = List(
      row("root", conversation = Some("conv-root")),
      row("mid", parent = Some("root")), // no candidates — skipped
      row("leaf", parent = Some("mid")),
    )
    assertEquals(M7ConversationSelection.readonlySource("leaf", rows), Some("conv-root"))
  }

  // ---------------------------------------------------------------- no fallback (the M8 key)

  test("NO correlated-resolution fallback: nothing present => None (never invented)") {
    // readonlySource has NO resolution parameter — the structural claim root
    // is never a target. A row with no candidates and no eligible ancestor
    // fails closed.
    val rows = List(row("leaf"))
    assertEquals(M7ConversationSelection.readonlySource("leaf", rows), None)
    assertEquals(M7ConversationSelection.readonlySource("nunknown", rows), None)
  }

  test("an unknown selected id with a loaded ancestry still resolves by PRESENCE only") {
    // (Defensive: the selected row must be loaded to have ancestors; an
    // unknown id has no row => no candidates => None.)
    val rows = List(row("root", conversation = Some("conv-root")))
    assertEquals(M7ConversationSelection.readonlySource("nunknown", rows), None)
  }

  // ---------------------------------------------------------------- geometry-only guard

  test("a GEOMETRY-ONLY (aggregate) ancestor BLOCKS the walk — never a source") {
    val rows = List(
      row("root", conversation = Some("conv-root")),       // real, linked
      row("band", parent = Some("root"), aggregateRuns = Some(3)), // geometry-only — BLOCKS
      row("leaf", parent = Some("band")),
    )
    // The walk stops at the geometry-only `band`: `root`'s link is NOT
    // exposed through the provisional cluster row.
    assertEquals(M7ConversationSelection.readonlySource("leaf", rows), None)
  }

  test("a geometry-only row is never a source even when it is the nearest ancestor") {
    val rows = List(
      row("band", parent = None, aggregateRuns = Some(2), conversation = Some("conv-band")),
      row("leaf", parent = Some("band")),
    )
    assertEquals(M7ConversationSelection.readonlySource("leaf", rows), None)
  }

  test("a geometry-only SELECTED row skips its own link and walks ancestors") {
    // Defensive: the frozen selected-row gate blocks aggregate rows upstream,
    // but readonlySource itself never sources a geometry-only row — it walks
    // the (eligible) ancestry from the parent instead.
    val rows = List(
      row("root", conversation = Some("conv-root")),
      row("leaf", parent = Some("root"), aggregateRuns = Some(1), linkConversation = Some("conv-geom")),
    )
    // `leaf`'s own geometry-only linkConversation ("conv-geom") is NEVER used;
    // the eligible ancestor `root` answers.
    assertEquals(M7ConversationSelection.readonlySource("leaf", rows), Some("conv-root"))
  }

  // ---------------------------------------------------------------- fail-closed ancestry

  test("an ancestor that is NOT loaded fails closed (never invented)") {
    val rows = List(row("leaf", parent = Some("missing"))) // parent not loaded
    assertEquals(M7ConversationSelection.readonlySource("leaf", rows), None)
  }

  test("the ancestry walk is bounded (64 hops, guard boundary)") {
    def chain(candidateOn: Int): List[M2NodeRecord] =
      (0 to 65).toList.map { i =>
        row(
          s"n$i",
          parent = (if i < 65 then Some(s"n${i + 1}") else None),
          conversation = (if i == candidateOn then Some("conv-deep") else None),
        )
      }
    // n1..n64 are ancestors checked at hops 0..63 (< 64) — reachable.
    assertEquals(M7ConversationSelection.readonlySource("n0", chain(64)), Some("conv-deep"))
    // A candidate at the 65th ancestor is beyond the guard — not found.
    assertEquals(M7ConversationSelection.readonlySource("n0", chain(65)), None)
  }

  test("a malformed parent CYCLE terminates (bounded, no hang, no invention)") {
    val cycle = List(
      row("a", parent = Some("b")),
      row("b", parent = Some("a")), // a <-> b cycle, no candidates
      row("c", parent = Some("a")),
    )
    assertEquals(M7ConversationSelection.readonlySource("c", cycle), None)
    val selfCycle = List(row("a", parent = Some("a")))
    assertEquals(M7ConversationSelection.readonlySource("a", selfCycle), None)
  }

  // ---------------------------------------------------------------- presence-only semantics

  test("PRESENCE-only: a present-but-invalid own value flows through (validation is downstream)") {
    // readonlySource NEVER validates — that is M7CanvasLinks.target's single
    // final job (a read-only target rejects a non-canonical value). A
    // present-but-invalid linkConversation still beats the row's conversation.
    val rows = List(row("n1", conversation = Some("conv-ok"), linkConversation = Some("bad id!")))
    assertEquals(M7ConversationSelection.readonlySource("n1", rows), Some("bad id!"))
  }

  test("the resolved source composes with the strict read-only target (fail closed end to end)") {
    // An own linkConversation that is a legacy id: readonlySource returns it
    // (presence), but the strict read-only target REJECTS it (None) — the
    // end-to-end read-only link fails closed.
    val rows = List(row("n1", linkConversation = Some("conv-oak-target")))
    val source = M7ConversationSelection.readonlySource("n1", rows)
    assertEquals(source, Some("conv-oak-target"))
    val ro = M7CanvasLinks.fromRoot(syntheticReadonlyRoot())
    assertEquals(ro.target(source.get, demo = false), None)
  }

  private def syntheticReadonlyRoot(): org.scalajs.dom.Element =
    val table = Map(
      "data-readonly" -> "true",
      "data-canvas-origin" -> "https://canvas.example.invalid",
    )
    val getAttribute: scala.scalajs.js.Function1[String, String] =
      name => table.getOrElse(name, null)
    scala.scalajs.js.Dynamic.literal(getAttribute = getAttribute)
      .asInstanceOf[org.scalajs.dom.Element]