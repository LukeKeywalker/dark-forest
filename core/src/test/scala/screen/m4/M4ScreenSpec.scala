package darkforest.screen.m4

/**
 * Pure-logic tests for the M4 screen vocabulary (browser/m4-controls.md).
 * Runs on BOTH platforms: coreJVM and coreJS share `core/src/test/scala`.
 * No DOM, no wire, no I/O. Synthetic fixtures only.
 */
final class M4ScreenSpec extends munit.FunSuite:

  // ------------------------------------------------------------------ fixtures

  private final case class Row(
      id: String,
      parent: Option[String] = None,
      state: String = "finished",
      badge: String = "",
      assignment: Option[String] = None,
      conversation: Option[String] = None,
      born: Double = 100.0,
      workspace: Option[String] = None,
      activity: Option[String] = None,
      claimOwner: Option[String] = None,
  ) extends M4Filters.FilterNode

  private def row(id: String, born: Double = 100.0, workspace: Option[String] = None,
                  owner: Option[String] = None): Row =
    Row(id = id, born = born, workspace = workspace, claimOwner = owner,
      conversation = Some(id))

  private def outcomeRow(id: String, state: String, badge: String = ""): Row =
    Row(id = id, state = state, badge = badge, conversation = Some(id))

  private def actionRow(id: String, activity: String): Row =
    Row(id = id, activity = Some(activity), conversation = Some(id))

  private val now = 1000.0

  // ------------------------------------------------------------------ Palette

  test("palette wire keys round-trip for all six palettes") {
    assertEquals(Palette.all.length, 6)
    for (p <- Palette.all)
      assertEquals(Palette.fromWire(Palette.wireKey(p)), Some(p))
    assertEquals(Palette.fromWire("nope"), None)
    assertEquals(Palette.wireKey(Palette.GruvLight), "gruv-light")
    assertEquals(Palette.wireKey(Palette.GruvDark), "gruv-dark")
  }

  test("forest palette reproduces the original M2 shader constants") {
    val c = Palette.glColors(Palette.Forest)
    assertEquals(c.clear, (0.04f, 0.07f, 0.05f))
    assertEquals(c.cardBase, (0.09f, 0.16f, 0.12f))
    assertEquals(c.failedTint, (0.34f, 0.13f, 0.10f))
    assertEquals(c.activeTint, (0.10f, 0.20f, 0.30f))
    assertEquals(c.finishedTint, (0.12f, 0.24f, 0.14f))
    assertEquals(c.ownerBorder, (0.85f, 0.68f, 0.20f))
    assertEquals(c.selectionRing, (0.55f, 0.85f, 0.95f))
    assertEquals(c.edge, (0.35f, 0.55f, 0.42f))
    assertEquals(c.glyphInk, (0.91f, 0.94f, 0.91f))
  }

  test("every palette color stays inside 0..1") {
    def inRange(t: (Float, Float, Float)): Boolean =
      t._1 >= 0f && t._1 <= 1f && t._2 >= 0f && t._2 <= 1f && t._3 >= 0f && t._3 <= 1f
    for (p <- Palette.all)
      val c = Palette.glColors(p)
      assert(inRange(c.clear), p.toString)
      assert(inRange(c.cardBase), p.toString)
      assert(inRange(c.glyphInk), p.toString)
  }

  // ------------------------------------------------------------------ Filters

  test("default state retains every row and is recognised as default") {
    val s = M4Filters.State()
    assert(s.isDefault)
    val rows = List(row("a"), row("b", workspace = Some("oak")))
    assertEquals(M4Filters.apply(rows, s, now).map(_.id), List("a", "b"))
  }

  test("search matches id, conversation, assignment, badge, state and workspace") {
    val rows = List(
      Row("canvas:review", assignment = Some("Re-check the pending changes"),
        conversation = Some("conv-oak-target")),
      Row("session:child", parent = Some("canvas:review")),
      Row("canvas:other", workspace = Some("maple"), state = "failed"),
    )
    def kept(q: String): List[String] =
      M4Filters.apply(rows, M4Filters.State(search = q), now).map(_.id).toList
    assertEquals(kept("review"), List("canvas:review"))
    assertEquals(kept("oak-target"), List("canvas:review"))
    assertEquals(kept("pending"), List("canvas:review"))
    assertEquals(kept("maple"), List("canvas:other"))
    assertEquals(kept("failed"), List("canvas:other"))
    assertEquals(kept("canvas"), List("canvas:review", "canvas:other"))
    assertEquals(kept("nothing-matches"), Nil)
    // Case-insensitive and trimmed (original applySearch semantics).
    assertEquals(kept("  REVIEW "), List("canvas:review"))
  }

  test("failed-only keeps failed rows using the original confirmed-error rule") {
    val rows = List(
      Row("a", state = "failed"),
      Row("b", state = "running", badge = "confirmed error"),
      Row("c", state = "finished"),
    )
    val s = M4Filters.State(failedOnly = true)
    assertEquals(M4Filters.apply(rows, s, now).map(_.id), List("a", "b"))
    assertEquals(M4Filters.outcomeOf(Row("x", state = "running", badge = "confirmed error")),
      "failed")
    assertEquals(M4Filters.outcomeOf(Row("x", state = "running")), "running")
    assertEquals(M4Filters.outcomeOf(Row("x", state = "")), "unknown")
  }

  test("unclaimed-only keeps free rows and drops owned ones") {
    val rows = List(
      row("free", owner = None),
      row("owned", owner = Some("ana")),
    )
    val s = M4Filters.State(unclaimedOnly = true)
    assertEquals(M4Filters.apply(rows, s, now).map(_.id), List("free"))
  }

  test("workspace exclusion hides excluded labels and keeps Unavailable rows") {
    val rows = List(
      row("a", workspace = Some("oak")),
      row("b", workspace = Some("maple")),
      row("c", workspace = None),
    )
    val s = M4Filters.State(excludedWorkspaces = Set("oak"))
    assertEquals(M4Filters.apply(rows, s, now).map(_.id), List("b", "c"))
  }

  test("outcome exclusion hides rows whose outcome is in the set") {
    val rows = List(
      outcomeRow("a", "running"),
      outcomeRow("b", "waiting"),
      outcomeRow("c", "running", badge = "confirmed error"), // outcome failed
    )
    // Exclude the "running" OUTCOME: both plain running rows go; the
    // confirmed-error row stays (its outcome is failed, not running).
    val s = M4Filters.State(excludedOutcomes = Set("running"))
    assertEquals(M4Filters.apply(rows, s, now).map(_.id), List("b", "c"))
    // Unknown values are allowed as entries: nothing matches here.
    val unknown = M4Filters.State(excludedOutcomes = Set("quantum"))
    assertEquals(M4Filters.apply(rows, unknown, now).map(_.id), List("a", "b", "c"))
  }

  test("activity exclusion hides rows whose activity is in the set") {
    val rows = List(
      actionRow("a", "thinking"),
      actionRow("b", "tool"),
      actionRow("c", "web search"),
      Row("d", conversation = Some("d")), // no activity -> "unknown"
    )
    val s = M4Filters.State(excludedActions = Set("thinking", "web search"))
    assertEquals(M4Filters.apply(rows, s, now).map(_.id), List("b", "d"))
    assertEquals(M4Filters.actionOf(Row("x")), "unknown")
    assertEquals(M4Filters.actionOf(actionRow("y", "tool")), "tool")
  }

  test("failed-only composes with outcome exclusion (conjunctive)") {
    val rows = List(outcomeRow("a", "failed"), outcomeRow("b", "running"))
    // failedOnly keeps ONLY failed; excluding "failed" empties the result.
    val both = M4Filters.State(failedOnly = true, excludedOutcomes = Set("failed"))
    assertEquals(M4Filters.apply(rows, both, now).map(_.id), Nil)
    // Excluding a non-failed outcome removes nothing extra under failedOnly.
    val other = M4Filters.State(failedOnly = true, excludedOutcomes = Set("running"))
    assertEquals(M4Filters.apply(rows, other, now).map(_.id), List("a"))
  }

  test("rolling and custom time windows bound by birth") {
    val rows = List(row("old", born = 100.0), row("recent", born = 950.0))
    assertEquals(
      M4Filters.apply(rows, M4Filters.State(time = M4Filters.TimeRange.Last(120L)), now)
        .map(_.id),
      List("recent"))
    assertEquals(
      M4Filters.apply(rows,
        M4Filters.State(time = M4Filters.TimeRange.Custom(50.0, 200.0)), now)
        .map(_.id),
      List("old"))
  }

  test("matching rows keep their ancestor chain for context") {
    val rows = List(
      Row("canvas:review", conversation = Some("conv-oak-target")),
      Row("session:mid", parent = Some("canvas:review")),
      Row("agent:leaf", parent = Some("session:mid"), assignment = Some("needle")),
      Row("canvas:other"),
    )
    val kept = M4Filters.apply(rows, M4Filters.State(search = "needle"), now).map(_.id)
    // The match keeps its full ancestor chain; the unrelated root does not.
    assertEquals(kept, List("canvas:review", "session:mid", "agent:leaf"))
  }

  test("selection-hidden reports a filtered-out selection and keeps context") {
    val rows = List(Row("a", conversation = Some("a")), Row("b", conversation = Some("b")))
    val s = M4Filters.State(search = "a")
    // 'a' matches; 'b' is filtered out; an ancestor of a match stays retained.
    val retained = M4Filters.retainedIds(rows, s, now)
    assert(retained.contains("a"))
    assert(!retained.contains("b"))
    assertEquals(M4Filters.selectionHidden(List("b"), rows, s, now), List("b"))
    assertEquals(M4Filters.selectionHidden(List("a"), rows, s, now), Nil)
    // Default filters never hide anything.
    assertEquals(M4Filters.selectionHidden(List("b"), rows, M4Filters.State(), now), Nil)
  }

  test("state bounds are enforced at construction") {
    intercept[IllegalArgumentException] {
      M4Filters.State(search = "x" * (M4Filters.MaxSearchLength + 1))
    }
    intercept[IllegalArgumentException] {
      M4Filters.State(time = M4Filters.TimeRange.Custom(10.0, 5.0))
    }
    intercept[IllegalArgumentException] {
      M4Filters.State(time = M4Filters.TimeRange.Last(0L))
    }
    intercept[IllegalArgumentException] {
      M4Filters.State(excludedOutcomes = Set("a" * 65))
    }
    intercept[IllegalArgumentException] {
      M4Filters.State(excludedActions = Set(""))
    }
    assertEquals(M4Filters.PresetSeconds, List(600L, 3600L, 86400L, 604800L))
    // Legacy vocabularies are closed lower-case lists; filter entries may
    // still be unknown values (exclusion sets are open).
    assert(M4Filters.LegacyOutcomes.forall(s => s == s.toLowerCase))
    assert(M4Filters.LegacyActivities.forall(s => s == s.toLowerCase))
  }

  // ------------------------------------------------------------------ Selection

  private def pin(id: String, rev: Option[String] = None, conv: Option[String] = None) =
    M4Selection.Pin(id, conv, rev)

  test("plain select replaces everything with one primary") {
    val multi = M4Selection.State(
      Some(pin("a", Some("7"))), List(pin("b"), pin("c")))
    val single = M4Selection.select(pin("d", Some("3")))
    assertEquals(single, M4Selection.State(Some(pin("d", Some("3"))), Nil))
    assert(single.isSingle)
    assertEquals(multi.selectedIds, List("a", "b", "c"))
    // pins are exposed in command order (primary first).
    assertEquals(multi.pins.map(_.nodeId), List("a", "b", "c"))
  }

  test("ctrl toggle follows the original set semantics with collapse") {
    var s = M4Selection.select(pin("a", Some("7")))
    s = M4Selection.toggle(s, pin("b"))
    // Two selected ids: multi-selection, NO claim target (original rule).
    assertEquals(s.primary, None)
    assertEquals(s.selectedIds, List("a", "b"))
    s = M4Selection.toggle(s, pin("b"))
    // Collapsing to one promotes it to primary, keeping the captured pin.
    assert(s.isSingle)
    assertEquals(s.primary.map(_.nodeId), Some("a"))
    assertEquals(s.primary.flatMap(_.observedRev), Some("7"))
    s = M4Selection.toggle(s, pin("a"))
    // Toggling the only remaining id off clears the selection.
    assertEquals(s, M4Selection.empty)
  }

  test("collapse to one selected id promotes it to primary") {
    var s = M4Selection.State(None, List(pin("b"), pin("c")))
    assertEquals(s.selectedIds, List("b", "c"))
    s = M4Selection.toggle(s, pin("c"))
    // {b} left = exactly one selected id -> single mode with b as primary.
    assert(s.isSingle)
    assertEquals(s.primary.map(_.nodeId), Some("b"))
    s = M4Selection.toggle(s, pin("b"))
    assertEquals(s, M4Selection.empty)
  }

  test("pins are never reinterpreted: surviving ids keep captured values") {
    val a1 = pin("a", Some("7"), Some("conv-a"))
    var s = M4Selection.select(a1)
    s = M4Selection.toggle(s, pin("b", Some("1")))
    s = M4Selection.toggle(s, pin("c", Some("2"), Some("conv-c")))
    // {a,b,c}; removing b leaves {a,c} — BOTH survivors keep their captured
    // pin (no reinterpretation on membership churn).
    s = M4Selection.toggle(s, pin("b"))
    assertEquals(s.pins.find(_.nodeId == "a").flatMap(_.observedRev), Some("7"))
    assertEquals(s.pins.find(_.nodeId == "a").flatMap(_.conversationId), Some("conv-a"))
    assertEquals(s.pins.find(_.nodeId == "c").flatMap(_.conversationId), Some("conv-c"))
    // A genuinely NEW (re-added) id takes the supplied capture.
    s = M4Selection.toggle(s, pin("b", Some("9"), Some("conv-b-new")))
    assertEquals(s.pins.find(_.nodeId == "b").flatMap(_.observedRev), Some("9"))
    assertEquals(s.pins.find(_.nodeId == "b").flatMap(_.conversationId), Some("conv-b-new"))
    // Marquee-add over an already-selected id keeps the CAPTURED pin.
    val m = M4Selection.marquee(s, List(pin("a", Some("99"), Some("conv-x"))), add = true)
    assertEquals(m.pins.find(_.nodeId == "a").flatMap(_.observedRev), Some("7"))
    // Eviction never drops a pin: reconcile is ONLY for server removal.
    val evicted = M4Selection.reconcile(s, id => id != "b")
    assertEquals(evicted.pins.map(_.nodeId), List("a", "c"))
    assertEquals(evicted.pins.find(_.nodeId == "a").flatMap(_.observedRev), Some("7"))
  }

  test("marquee replaces or adds by modifier, bounded to 32 pins") {
    val pins = (1 to 10).map(i => pin(s"n$i", Some(i.toString))).toList
    val replaced = M4Selection.marquee(M4Selection.empty, pins, add = false)
    assertEquals(replaced.selectedIds, pins.map(_.nodeId))
    // Each picked root carries its OWN canonical conversation pin.
    assertEquals(replaced.pins.forall(_.conversationId.isEmpty), true)
    val added = M4Selection.marquee(replaced,
      List(pin("n11"), pin("n12")), add = true)
    assertEquals(added.selectedIds.length, 12)
    // Bounded: at most MaxPinned (32) pins, never more.
    val huge = (1 to (M4Selection.MaxPinned + 20)).map(i => pin(s"h$i")).toList
    val bounded = M4Selection.marquee(M4Selection.empty, huge, add = false)
    assertEquals(bounded.selectedIds.length, M4Selection.MaxPinned)
    assert(M4Selection.MaxPinned == 32)
    // Toggle-add also respects the bound.
    var s = M4Selection.empty
    huge.foreach(p => s = M4Selection.toggle(s, p))
    assert(s.selectedIds.length <= M4Selection.MaxPinned)
    // Empty marquee without modifier clears the selection.
    assertEquals(M4Selection.marquee(replaced, Nil, add = false), M4Selection.empty)
  }

  test("marquee with modifier adds to the current set") {
    val base = M4Selection.State(Some(pin("a")), List(pin("b")))
    val s = M4Selection.marquee(base, List(pin("c"), pin("d")), add = true)
    assertEquals(s.primary, None)
    assertEquals(s.selectedIds, List("a", "b", "c", "d"))
    // Re-picking an already-selected id ADDS nothing (set semantics).
    val again = M4Selection.marquee(s, List(pin("a")), add = true)
    assertEquals(again.selectedIds, List("a", "b", "c", "d"))
    // Surviving pins keep their captured values (no reinterpretation).
    assertEquals(again.pins.find(_.nodeId == "a").flatMap(_.observedRev), None)
  }

  test("reconcile drops only server-removed ids; eviction never calls it") {
    val s = M4Selection.State(Some(pin("a", Some("7"))), List(pin("b")))
    // An explicit server-side removal reconciles the pinned set.
    val removed = M4Selection.reconcile(s, id => id != "b")
    assertEquals(removed.selectedIds, List("a"))
    // A no-op reconciliation returns the SAME state (identity preserved).
    assertEquals(M4Selection.reconcile(s, _ => true), s)
  }

  test("fromPins gives multi-selection no claim target until re-selection") {
    val multi = M4Selection.fromPins(List(pin("a"), pin("b")))
    assertEquals(multi.primary, None)
    assertEquals(multi.selectedIds, List("a", "b"))
    val single = M4Selection.fromPins(List(pin("a")))
    assertEquals(single.primary.map(_.nodeId), Some("a"))
    // One pin becomes primary even from a one-element seq.
    assertEquals(M4Selection.fromPins(List(pin("z", Some("4")))).primary
      .flatMap(_.observedRev), Some("4"))
  }

  // ------------------------------------------------------------------ Screen vocabulary

  test("M4 toolbar extension is the named closed declaration") {
    assertEquals(M4Screen.toolbarExtension("workspace-v1"),
      Some(M4Screen.M4Toolbar))
    assertEquals(M4Screen.toolbarExtension("unknown-layout"), None)
    assertEquals(M4Screen.M4Toolbar.controls.length, 3)
    assertEquals(M4Screen.M4Toolbar.controls.distinct, M4Screen.M4Toolbar.controls)
  }

  test("closed M4 control vocabulary round-trips its wire keys") {
    for (c <- M4Screen.M4ControlOrder)
      assertEquals(M4Screen.fromWireKey(M4Screen.wireKey(c)), Some(c))
    assertEquals(M4Screen.fromWireKey("nope"), None)
    assertEquals(M4Screen.wireKey(M4Screen.M4Control.UnclaimedOnly), "unclaimed-only")
  }

  test("narrow breakpoint matches the original mobile rule") {
    assert(M4Screen.isNarrow(390.0))
    assert(!M4Screen.isNarrow(640.0))
    assert(!M4Screen.isNarrow(1280.0))
    intercept[IllegalArgumentException] { M4Screen.isNarrow(-1.0) }
  }

  test("announcement keys are stable and distinct") {
    val keys = M4Screen.Announcement.values.map(M4Screen.announcementKey).toList
    assertEquals(keys.distinct.length, keys.length)
    assert(keys.contains("selection"))
    assert(keys.contains("filters"))
  }