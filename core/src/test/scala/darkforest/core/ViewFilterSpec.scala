package darkforest.core

import darkforest.core.ingest.{FieldClock, FieldKey, FieldValue, NodeRecord}
import darkforest.screen.m4.M4Filters

/**
 * M4-I1 pure tests for the SERVER-SIDE view filter source ([[ViewFilter]]; spec
 * `tools/engine/m4-filters.md`). Hand-pinned, synthetic-only, frozen clock constants — no
 * store, no clock reads, no I/O. These pin the semantics BOTH interpreters mirror:
 * the closed public haystack, the RunInfo failure-marker precedence, the root-born time
 * window, the root-owner unclaimed rule, AND composition and the scoped key determinism.
 */
class ViewFilterSpec extends munit.FunSuite:

  // ---- frozen synthetic fixtures ----
  private val NOW = 1000.0
  private val ROOT_BIRTH_MILLIS = 900_000L // => 900.0 seconds (the root-born conversion)

  private def clock(t: Double, key: String, value: FieldValue): FieldClock =
    FieldClock(t, key, value)

  private def record(rest: (FieldKey, FieldClock)*): NodeRecord =
    NodeRecord(500.0, rest.toMap)

  private def facts(
      id: String = "session:alpha",
      conversationId: String = "conv-oak-target",
      workspaceId: String = "oak",
      kind: NodeKind = NodeKind.Run,
      status: ConversationStatus = ConversationStatus.Growing,
      outcome: String = "running",
      activity: Option[String] = Some("tool"),
      rootBirthSeconds: Double = 900.0,
      rootUnclaimed: Boolean = true,
  ): ViewFilter.Facts =
    ViewFilter.Facts(
      id = id, conversationId = conversationId, workspaceId = workspaceId,
      typeLabel = ViewFilter.typeLabel(kind), statusLabel = ViewFilter.statusLabel(status),
      outcome = outcome, activity = activity,
      rootBirthSeconds = rootBirthSeconds, rootUnclaimed = rootUnclaimed)

  private def state(
      search: String = "",
      excludedWorkspaces: Set[String] = Set.empty,
      excludedOutcomes: Set[String] = Set.empty,
      excludedActions: Set[String] = Set.empty,
      failedOnly: Boolean = false,
      unclaimedOnly: Boolean = false,
      time: M4Filters.TimeRange = M4Filters.TimeRange.All,
  ): M4Filters.State =
    M4Filters.State(
      search = search, excludedWorkspaces = excludedWorkspaces,
      excludedOutcomes = excludedOutcomes, excludedActions = excludedActions,
      failedOnly = failedOnly, unclaimedOnly = unclaimedOnly, time = time)

  // ---- label derivation (RunInfo parity) ----

  test("labelsOf: a record-less ROOT mirrors the public lifecycle with closed fallbacks") {
    assertEquals(ViewFilter.labelsOf(None, NodeKind.Root, ConversationStatus.Failed),
      ViewFilter.Labels("failed", None))
    assertEquals(ViewFilter.labelsOf(None, NodeKind.Root, ConversationStatus.Settled),
      ViewFilter.Labels("finished", None))
    // Growing is ambiguous upstream (running/waiting/idle/paused all map to it): unknown.
    assertEquals(ViewFilter.labelsOf(None, NodeKind.Root, ConversationStatus.Growing),
      ViewFilter.Labels("unknown", None))
  }

  test("labelsOf: a record-less Run is ALWAYS the closed unknown label (I2 status bypass)") {
    // A Run's TreeNode.status is an M2 mirror, never an outcome label — the PG SQL mirror
    // bypasses Run status the same way (Root-only lifecycle mirror).
    assertEquals(ViewFilter.labelsOf(None, NodeKind.Run, ConversationStatus.Failed),
      ViewFilter.Labels("unknown", None))
    assertEquals(ViewFilter.labelsOf(None, NodeKind.Run, ConversationStatus.Settled),
      ViewFilter.Labels("unknown", None))
    assertEquals(ViewFilter.labelsOf(None, NodeKind.Run, ConversationStatus.Growing),
      ViewFilter.Labels("unknown", None))
  }

  test("labelsOf: the failure marker at-or-after the turn marker wins (ties go to _failed)") {
    val marker = clock(600.0, "e-f", FieldValue.Text("failed"))
    val withTurn = record(
      FieldKey.State -> clock(600.0, "e-s", FieldValue.Text("running")),
      FieldKey.FailedMarker -> marker,
      FieldKey.TurnMarker -> clock(600.0, "e-b", FieldValue.Text("turn")))
    // Tie on t, clockKey "e-f" > "e-b" by code point => _failed wins (ties go to _failed;
    // the equal-time turn with a LARGER clock key — the newer-turn side that WINS the
    // tie-break instead — is pinned in the next test and in both store specs' fixtures).
    assertEquals(ViewFilter.labelsOf(Some(withTurn), NodeKind.Root, ConversationStatus.Growing),
      ViewFilter.Labels("failed", Some("idle")))
    val withoutTurn = record(
      FieldKey.State -> clock(600.0, "e-s", FieldValue.Text("running")),
      FieldKey.FailedMarker -> marker)
    assertEquals(ViewFilter.labelsOf(Some(withoutTurn), NodeKind.Root, ConversationStatus.Growing),
      ViewFilter.Labels("failed", Some("idle")))
  }

  test("labelsOf: the failure marker LOSES a tie only to itself — equal keys still go to _failed") {
    // Identical (t, clockKey) on both markers: `_failed >= _turn` => failed wins (ties to _failed).
    val tie = record(
      FieldKey.State -> clock(600.0, "e-x", FieldValue.Text("running")),
      FieldKey.FailedMarker -> clock(600.0, "e-x", FieldValue.Text("failed")),
      FieldKey.TurnMarker -> clock(600.0, "e-x", FieldValue.Text("turn")))
    assertEquals(ViewFilter.labelsOf(Some(tie), NodeKind.Root, ConversationStatus.Growing),
      ViewFilter.Labels("failed", Some("idle")))
    // _failed STRICTLY older than _turn => the turn wins: the state clock survives.
    val stale = record(
      FieldKey.State -> clock(600.0, "e-s", FieldValue.Text("running")),
      FieldKey.FailedMarker -> clock(599.0, "e-f", FieldValue.Text("failed")),
      FieldKey.TurnMarker -> clock(600.0, "e-t", FieldValue.Text("turn")))
    assertEquals(ViewFilter.labelsOf(Some(stale), NodeKind.Root, ConversationStatus.Growing),
      ViewFilter.Labels("running", None))
    // The equal-time NEWER turn (I2 tie-break pin, mirrored in both store specs): failed
    // (600, "e-f") vs turn (600, "e-t") — same time, the turn's clock key LARGER => the
    // turn WINS the tie-break and the state clock survives. (The SQL mirror compares
    // failed.t STRICTLY > turn.t plus the >= clock-key tie; `>=`-on-time-only defeats this.)
    val newerTurn = record(
      FieldKey.State -> clock(600.0, "e-s", FieldValue.Text("running")),
      FieldKey.FailedMarker -> clock(600.0, "e-f", FieldValue.Text("failed")),
      FieldKey.TurnMarker -> clock(600.0, "e-t", FieldValue.Text("turn")))
    assertEquals(ViewFilter.labelsOf(Some(newerTurn), NodeKind.Root, ConversationStatus.Growing),
      ViewFilter.Labels("running", None))
  }

  test("labelsOf: a turn marker strictly beating the failure marker keeps the state") {
    val rec = record(
      FieldKey.State -> clock(600.0, "e-s", FieldValue.Text("running")),
      FieldKey.Activity -> clock(600.0, "e-a", FieldValue.Text("thinking")),
      FieldKey.FailedMarker -> clock(600.0, "e-f", FieldValue.Text("failed")),
      FieldKey.TurnMarker -> clock(601.0, "e-t", FieldValue.Text("turn")))
    assertEquals(ViewFilter.labelsOf(Some(rec), NodeKind.Root, ConversationStatus.Growing),
      ViewFilter.Labels("running", Some("thinking")))
  }

  test("labelsOf: a record without a state clock defaults to the closed idle label") {
    val rec = record(FieldKey.Activity -> clock(600.0, "e-a", FieldValue.Text("reading")))
    assertEquals(ViewFilter.labelsOf(Some(rec), NodeKind.Root, ConversationStatus.Growing),
      ViewFilter.Labels("idle", Some("reading")))
  }

  test("rootBirthSeconds: M2 bigint millis convert to the filter's Unix seconds") {
    assertEquals(ViewFilter.rootBirthSeconds(900_000L), 900.0)
    assertEquals(ViewFilter.rootBirthSeconds(1_700_000_000_123L), 1_700_000_000.123)
  }

  // ---- search: the CLOSED public haystack ----

  test("search matches the public labels only, trimmed and lowercased once") {
    val f = facts()
    assert(ViewFilter.matches(f, state(search = "  ALPHA "), NOW)) // id substring
    assert(ViewFilter.matches(f, state(search = "CONV-OAK"), NOW)) // owning conversation
    assert(ViewFilter.matches(f, state(search = "oak"), NOW))      // workspace
    assert(ViewFilter.matches(f, state(search = "run"), NOW))      // type label
    assert(ViewFilter.matches(f, state(search = "growing"), NOW))  // status label
    assert(ViewFilter.matches(facts(kind = NodeKind.Root), state(search = "canvas"), NOW))
  }

  test("search NEVER matches assignment/summary-style private content") {
    // The haystack is closed: a private-looking needle over the row fields cannot match.
    val f = facts()
    assert(!ViewFilter.matches(f, state(search = "secret-summary"), NOW))
    assert(!ViewFilter.matches(f, state(search = "private/assignment/path"), NOW))
    assert(!ViewFilter.matches(f, state(search = "digest-42"), NOW))
    // A row whose id does not contain the needle is refused even if other rows would match.
    assert(!ViewFilter.matches(f, state(search = "beta"), NOW))
  }

  // ---- exclusion sets, failed-only, unclaimed ----

  test("workspace exclusion hides exactly the excluded registered workspace") {
    val oakRow = facts()
    val mapleRow = facts(workspaceId = "maple")
    val s = state(excludedWorkspaces = Set("maple"))
    assert(ViewFilter.matches(oakRow, s, NOW))
    assert(!ViewFilter.matches(mapleRow, s, NOW))
  }

  test("outcome and activity exclusions compose conjunctively; empty sets hide nothing") {
    val f = facts(outcome = "running", activity = Some("tool"))
    assert(ViewFilter.matches(f, state(), NOW)) // default: nothing hidden
    assert(!ViewFilter.matches(f, state(excludedOutcomes = Set("running")), NOW))
    assert(ViewFilter.matches(f, state(excludedOutcomes = Set("failed")), NOW))
    assert(!ViewFilter.matches(f, state(excludedActions = Set("tool")), NOW))
    // BOTH active: a row must pass every predicate.
    assert(!ViewFilter.matches(f, state(excludedOutcomes = Set("failed"), excludedActions = Set("tool")), NOW))
  }

  test("failedOnly keeps failed rows; the failure marker is already the failed outcome") {
    val failedRow = facts(outcome = "failed", activity = Some("idle"))
    val runningRow = facts()
    assert(ViewFilter.matches(failedRow, state(failedOnly = true), NOW))
    assert(!ViewFilter.matches(runningRow, state(failedOnly = true), NOW))
    // failedOnly + excluding a non-failed outcome removes nothing extra; excluding
    // "failed" empties the result (the frozen M4Filters composition rule).
    assert(ViewFilter.matches(failedRow, state(failedOnly = true, excludedOutcomes = Set("idle")), NOW))
    assert(!ViewFilter.matches(failedRow, state(failedOnly = true, excludedOutcomes = Set("failed")), NOW))
  }

  test("unclaimedOnly resolves the ROOT owner: a run under a claimed conversation fails") {
    val unclaimedRun = facts(rootUnclaimed = true)
    val claimedRun = facts(rootUnclaimed = false)
    val s = state(unclaimedOnly = true)
    assert(ViewFilter.matches(unclaimedRun, s, NOW))
    assert(!ViewFilter.matches(claimedRun, s, NOW))
  }

  // ---- time over the owning root start ----

  test("time Last runs over the root start seconds against the injected now") {
    val f = facts(rootBirthSeconds = 900.0)
    assert(ViewFilter.matches(f, state(time = M4Filters.TimeRange.Last(200L)), NOW))   // 900 >= 800
    assert(!ViewFilter.matches(f, state(time = M4Filters.TimeRange.Last(50L)), NOW))   // 900 < 950
    // The row's OWN birth is irrelevant: only the root start decides.
    val otherOwn = facts(rootBirthSeconds = 900.0)
    assert(ViewFilter.matches(otherOwn, state(time = M4Filters.TimeRange.Last(200L)), NOW))
  }

  test("time Last is bounded ABOVE by now: ties pass, a FUTURE-born root never does (I2)") {
    // Lower tie: start == now - d passes (inclusive).
    assert(ViewFilter.matches(facts(rootBirthSeconds = 900.0),
      state(time = M4Filters.TimeRange.Last(100L)), NOW))
    // Upper tie: start == now passes (inclusive).
    assert(ViewFilter.matches(facts(rootBirthSeconds = 1000.0),
      state(time = M4Filters.TimeRange.Last(100L)), NOW))
    // A root born in the FUTURE relative to `now` is outside every rolling window — the
    // legacy matchesCanvasTime [from, to] rule with to = now (both stores mirror this).
    assert(!ViewFilter.matches(facts(rootBirthSeconds = 1000.1),
      state(time = M4Filters.TimeRange.Last(100L)), NOW))
    // Custom is an explicit [from, to] — no `now` bound applies to it.
    assert(ViewFilter.matches(facts(rootBirthSeconds = 1000.1),
      state(time = M4Filters.TimeRange.Custom(1000.0, 1001.0)), NOW))
  }

  test("time Custom is inclusive [from, to] over the root start") {
    val f = facts(rootBirthSeconds = 900.0)
    assert(ViewFilter.matches(f, state(time = M4Filters.TimeRange.Custom(900.0, 900.0)), NOW))
    assert(ViewFilter.matches(f, state(time = M4Filters.TimeRange.Custom(800.0, 1000.0)), NOW))
    assert(!ViewFilter.matches(f, state(time = M4Filters.TimeRange.Custom(900.1, 1000.0)), NOW))
    assert(!ViewFilter.matches(f, state(time = M4Filters.TimeRange.Custom(0.0, 899.9)), NOW))
  }

  // ---- scope key (scoped plan-hash identity) ----

  test("scopeKey: absent/default views carry the EMPTY key (frozen fast path unchanged)") {
    assertEquals(ViewFilter.scopeKey(None), "")
    assertEquals(ViewFilter.scopeKey(Some(M4Filters.State())), "")
  }

  test("scopeKey: deterministic under set order, needle normalization and time kinds") {
    val a = state(
      search = "  ERR ", excludedWorkspaces = Set("b", "a"),
      excludedOutcomes = Set("x"), excludedActions = Set("y"),
      failedOnly = true, time = M4Filters.TimeRange.Last(600L))
    val b = state(
      search = "err", excludedWorkspaces = Set("a", "b"),
      excludedOutcomes = Set("x"), excludedActions = Set("y"),
      failedOnly = true, time = M4Filters.TimeRange.Last(600L))
    assertEquals(ViewFilter.scopeKey(Some(a)), ViewFilter.scopeKey(Some(b)))
    assert(ViewFilter.scopeKey(Some(a)).nonEmpty)
    // Different time kinds produce different keys.
    val custom = a.copy(time = M4Filters.TimeRange.Custom(1.0, 2.0))
    assertNotEquals(ViewFilter.scopeKey(Some(a)), ViewFilter.scopeKey(Some(custom)))
    val all = a.copy(time = M4Filters.TimeRange.All)
    assertNotEquals(ViewFilter.scopeKey(Some(a)), ViewFilter.scopeKey(Some(all)))
    // failedOnly toggling changes the key.
    assertNotEquals(ViewFilter.scopeKey(Some(a)), ViewFilter.scopeKey(Some(a.copy(failedOnly = false))))
  }