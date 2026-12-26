package darkforest.server

import darkforest.core.{ActorId, ConversationId, ConversationStatus, ForestId, JournalEntry, NodeId, NodeKind, Ownership, RunInfo, WindowNode}
import darkforest.screen.m2.ZoomStage
import darkforest.screen.m4.M4Filters
import darkforest.wire.{Counter, M2NodeRecord, M2PatchOp}
import munit.FunSuite

/**
 * M4-J1 pure unit coverage of the server-side read-path integration (server/m4-reads.md
 * §2–§3): the bounded public run info rides the LABELS band only (geometry and aggregate
 * records stay bare), the record size estimate accounts for it, the keyed diff ALWAYS ships
 * an info change as an upsert, a view-carrying slot NEVER takes the journal-safe routing
 * decision, and the rich-history eventSeq relay splices the opaque bridge seq as a JSON
 * STRING for the approved diagnostic rows only. Synthetic hand-pinned fixtures only; no
 * server, store or clock; no test name uses a gate word.
 */
class M4ReadsSpec extends FunSuite:

  private val Forest = ForestId("main")

  private def runInfo(badge: String = ""): RunInfo =
    RunInfo(
      workspace = "oak", state = "running", activity = Some("tool"), badge = badge,
      used = Some(12.5), capacity = Some(100.0), input = Some(3.0), output = Some(7.5),
      runSeconds = Some(42.0), waitUntil = None,
    )

  private def windowNode(id: String, kind: NodeKind = NodeKind.Root,
      info: Option[RunInfo] = None): WindowNode =
    WindowNode(
      id = NodeId(id),
      conversationId = ConversationId("conv-oak-other"),
      depth = if kind == NodeKind.Root then 0 else 1,
      parentId = if kind == NodeKind.Root then None else Some(NodeId("conv-oak-target")),
      kind = kind,
      status = ConversationStatus.Growing,
      archived = false,
      birth = 100L,
      severity = 0L,
      owner = Ownership.Unowned,
      claimRev = 0L,
      ancestorIds = Nil,
      edgeClipped = false,
      descendantCount = 0,
      latestActivity = 0L,
      info = info,
    )

  private def params(stage: ZoomStage = ZoomStage.Full): M2WindowParams =
    M2WindowParams(
      subId = "w", generation = Counter.of("1").get, anchor = None,
      before = 0, after = 6, depth = 8, layout = "workspace-v1", stage = stage, folds = Nil,
    )

  private def record(id: String, info: Option[RunInfo] = None): M2NodeRecord =
    M2NodeRecord(
      id = id, born = 100.0, state = "Growing", parent = None,
      conversation = Some("conv-oak-other"), assignment = None, badge = "",
      depth = 0, severity = 0, slot = 0, folded = false, topLevelCanvas = None,
      aggregateRuns = None, aggregateActivity = None, claim = None, info = info,
    )

  // ------------------------------------------------------------------ record mapping

  test("toRecord carries the store-filled run info on a non-aggregate row"):
    val rec = M2Records.toRecord(windowNode("n-x", info = Some(runInfo())), 0, params())
    assertEquals(rec.info.map(_.badge), Some(""))
    assertEquals(rec.info.map(_.workspace), Some("oak"))

  test("toRecord NEVER carries run info on an aggregate-stage row"):
    val rec = M2Records.toRecord(windowNode("n-x", info = Some(runInfo())), 0,
      params(ZoomStage.Aggregate))
    assertEquals(rec.info, None)

  test("an absent store fill stays absent (never a fabricated default)"):
    val rec = M2Records.toRecord(windowNode("n-x"), 0, params())
    assertEquals(rec.info, None)

  test("the geometry projection strips labels AND run info (the labels band overlays)"):
    val full = M2Records.toRecord(windowNode("n-x", info = Some(runInfo("stale"))), 0, params())
    val geometry = M2Records.toGeometryRecord(full)
    assertEquals(geometry.info, None)
    assertEquals(geometry.badge, "")
    assertEquals(geometry.claim, None)
    assertEquals(geometry.assignment, None)
    // The labels band keeps the full record (the client places by slot — no duplication).
    assertEquals(full.info.map(_.badge), Some("stale"))

  test("the part-size estimate grows for an info-bearing record (bound honesty)"):
    val bare = record("n-x")
    val enriched = record("n-x", info = Some(runInfo()))
    assert(M2Records.estimateRecordBytes(enriched) > M2Records.estimateRecordBytes(bare),
      "an info-bearing record must estimate strictly larger than the bare record")

  test("the window request carries the view and the trusted sweep clock verbatim"):
    val view = M4Filters.State(search = "err", time = M4Filters.TimeRange.Last(3600L))
    val withM4 = params().copy(view = Some(view), nowSeconds = Some(1735000000.5))
    val request = M2Records.toWindowRequest(withM4)
    assertEquals(request.view, Some(view))
    assertEquals(request.nowSeconds, Some(1735000000.5))
    // The frozen default: absent view/clock ride the request as absent (unchanged fast path).
    val plain = M2Records.toWindowRequest(params())
    assertEquals(plain.view, None)
    assertEquals(plain.nowSeconds, None)

  test("the extended overscan request preserves the exact view and clock"):
    val withM4 = params().copy(before = 2, after = 2,
      view = Some(M4Filters.State(failedOnly = true)), nowSeconds = Some(10.0))
    val extended = M2Records.extendedParams(withM4)
    assertEquals(extended.view, withM4.view)
    assertEquals(extended.nowSeconds, withM4.nowSeconds)
    assert(extended.before >= withM4.before && extended.after >= withM4.after)

  // ------------------------------------------------------------------ keyed diff

  test("an info-only change diffs as an upsert (the clock-driven badge ladder)"):
    val before = List(record("n-x"))
    val after = List(record("n-x", info = Some(runInfo("possibly hung"))))
    val plan = M2Diff.diff(before, after, None, None, ZoomStage.Full)
    assertEquals(plan.operations, List(M2PatchOp.Upsert(after.head)))
    assertEquals(plan.anchorLost, None)

  test("an info field change alone diffs as an upsert (badge included)"):
    val before = List(record("n-x", info = Some(runInfo("stale"))))
    val after = List(record("n-x", info = Some(runInfo(""))))
    val plan = M2Diff.diff(before, after, None, None, ZoomStage.Full)
    assertEquals(plan.operations, List(M2PatchOp.Upsert(after.head)))

  test("an info presence change diffs as an upsert in BOTH directions"):
    val bare = record("n-x")
    val enriched = record("n-x", info = Some(runInfo()))
    assertEquals(M2Diff.diff(List(bare), List(enriched), None, None, ZoomStage.Full).operations,
      List(M2PatchOp.Upsert(enriched)))
    assertEquals(M2Diff.diff(List(enriched), List(bare), None, None, ZoomStage.Full).operations,
      List(M2PatchOp.Upsert(bare)))

  test("an unchanged info-bearing row emits nothing"):
    val row = record("n-x", info = Some(runInfo()))
    val plan = M2Diff.diff(List(row), List(row.copy()), None, None, ZoomStage.Full)
    assertEquals(plan.operations, Nil)

  // ------------------------------------------------------------------ routing gate

  private def safeActivityEntry(commitHead: Long): JournalEntry =
    JournalEntry(
      seq = commitHead, forestId = Forest, conversationId = ConversationId("conv-oak-other"),
      op = "activity", revBefore = 0L, revAfter = 0L, ownerAfter = None, commitHead = commitHead,
    )

  private val retainedRun: List[M2NodeRecord] = List(record("n-x"))

  test("the journal-safe interval still routes normally for the frozen default (no view)"):
    val entries = List(safeActivityEntry(1L))
    val skippable = M2Invalidation.canSkip(Forest, 0L, 1L, Some(entries),
      ZoomStage.Full, Set.empty, retainedRun)
    assertEquals(skippable, true)

  test("a present view NEVER takes the journal-safe routing decision (filters and enrichment)"):
    val entries = List(safeActivityEntry(1L))
    // Even a DEFAULT state (its presence is the enrichment trigger) refuses the routing.
    assertEquals(M2Invalidation.canSkip(Forest, 0L, 1L, Some(entries),
      ZoomStage.Full, Set.empty, retainedRun, view = Some(M4Filters.State())), false)
    assertEquals(M2Invalidation.canSkip(Forest, 0L, 1L, Some(entries),
      ZoomStage.Full, Set.empty, retainedRun,
      view = Some(M4Filters.State(search = "err", failedOnly = true))), false)
    // The refusal holds for the other safe op classes too (claim/release are irrelevant
    // once a view rides the read).
    val claimEntry = JournalEntry(
      seq = 1L, forestId = Forest, conversationId = ConversationId("conv-oak-target"),
      op = "claim", revBefore = 7L, revAfter = 8L,
      ownerAfter = Some(ActorId("ana")), commitHead = 1L)
    assertEquals(M2Invalidation.canSkip(Forest, 0L, 1L, Some(List(claimEntry)),
      ZoomStage.Full, Set.empty, retainedRun, view = Some(M4Filters.State())), false)

  // ------------------------------------------------------------------ rich-history eventSeq relay

  private def obj(json: String): ujson.Obj = ujson.read(json) match
    case o: ujson.Obj => o
    case _            => throw new IllegalArgumentException("fixture must be an object")

  test("a tool-error row gains the opaque bridge eventSeq as a JSON STRING"):
    val data = M2Session.richHistoryData("tool error", 17L,
      obj("""{"exit_code":1}"""))
    assertEquals(ujson.read(data).obj("eventSeq").str, "17")
    // The original bounded public fields survive the splice.
    assertEquals(ujson.read(data).obj("exit_code").num, 1.0)

  test("a failed-outcome row gains the eventSeq; a non-failed outcome does not"):
    val failed = M2Session.richHistoryData("outcome", 5L, obj("""{"state":"failed"}"""))
    assertEquals(ujson.read(failed).obj("eventSeq").str, "5")
    val running = M2Session.richHistoryData("outcome", 5L, obj("""{"state":"running"}"""))
    assertEquals(running, """{"state":"running"}""")

  test("an unapproved kind never gains the eventSeq (the raw shape is preserved)"):
    val step = M2Session.richHistoryData("step", 9L, obj("""{"step":"tool action"}"""))
    assertEquals(step, """{"step":"tool action"}""")
    val usage = M2Session.richHistoryData("usage", 9L, obj("""{}"""))
    assertEquals(usage, "{}")

  test("an existing eventSeq is NEVER overwritten (the store value wins)"):
    val data = M2Session.richHistoryData("tool error", 17L,
      obj("""{"eventSeq":"42","exit_code":1}"""))
    assertEquals(ujson.read(data).obj("eventSeq").str, "42")

  test("a non-positive seq is never relayed"):
    val data = M2Session.richHistoryData("tool error", 0L, obj("""{"exit_code":1}"""))
    assertEquals(data, """{"exit_code":1}""")
