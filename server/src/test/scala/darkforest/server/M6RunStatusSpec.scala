package darkforest.server

import darkforest.core.{ConversationId, ConversationStatus, NodeId, NodeKind, Ownership, RunInfo, WindowNode}
import darkforest.screen.m2.ZoomStage
import darkforest.wire.Counter
import munit.FunSuite

/** B1 REAL-1: the authoritative DETAILED run-status mapping ([[M6RunStatus]]) —
 *  the Finished/failed/waiting/paused/idle variants survive enrichment; missing
 *  ingest data stays TRUTHFUL (root lifecycle mirror / "unknown"), never
 *  fabricated; the coarse wire `state` stays the frozen fallback. Parity with
 *  the core ViewFilter Labels rules (m4-filters.md §4) and the browser
 *  surfaces (ForestApp band rows / announcements / aria). */
class M6RunStatusSpec extends FunSuite:

  private def info(state: String, activity: Option[String] = None): RunInfo =
    RunInfo(
      workspace = "oak-atlas",
      state = state,
      activity = activity,
      badge = "",
      used = None,
      capacity = None,
      input = None,
      output = None,
      runSeconds = None,
      waitUntil = None,
    )

  private def node(
      kind: NodeKind,
      status: ConversationStatus,
      info: Option[RunInfo] = None,
  ): WindowNode =
    WindowNode(
      id = NodeId("n1"),
      conversationId = ConversationId("c1"),
      depth = if kind == NodeKind.Root then 0 else 1,
      parentId = None,
      kind = kind,
      status = status,
      archived = false,
      birth = 0L,
      severity = 0L,
      owner = Ownership.Unowned,
      claimRev = 0L,
      ancestorIds = Nil,
      edgeClipped = false,
      descendantCount = 0,
      latestActivity = 0L,
      info = info,
    )

  test("authoritative finished variant survives enrichment") {
    val n = node(NodeKind.Root, ConversationStatus.Settled, Some(info("finished")))
    assertEquals(M6RunStatus.outcomeOf(n), Some("finished"))
    assertEquals(M6RunStatus.labelOf(n), "finished")
  }

  test("failed/waiting/paused/idle/running variants are preserved, lower-cased") {
    List("Failed", "Waiting", "Paused", "Idle", "Running").foreach { s =>
      assertEquals(
        M6RunStatus.outcomeOf(node(NodeKind.Run, ConversationStatus.Growing, Some(info(s)))),
        Some(s.toLowerCase),
      )
    }
  }

  test("root without ingest mirrors the public lifecycle; Growing stays unknown") {
    assertEquals(M6RunStatus.labelOf(node(NodeKind.Root, ConversationStatus.Settled)), "finished")
    assertEquals(M6RunStatus.labelOf(node(NodeKind.Root, ConversationStatus.Failed)), "failed")
    assertEquals(M6RunStatus.labelOf(node(NodeKind.Root, ConversationStatus.Growing)), "unknown")
  }

  test("run without ingest is truthful missing, never fabricated") {
    assertEquals(M6RunStatus.outcomeOf(node(NodeKind.Run, ConversationStatus.Growing)), None)
    assertEquals(M6RunStatus.labelOf(node(NodeKind.Run, ConversationStatus.Growing)), "unknown")
  }

  test("blank ingest state falls back truthfully (not fabricated)") {
    assertEquals(
      M6RunStatus.outcomeOf(node(NodeKind.Root, ConversationStatus.Settled, Some(info("  ")))),
      Some("finished"),
    )
    assertEquals(
      M6RunStatus.activityOf(node(NodeKind.Root, ConversationStatus.Settled, Some(info("idle", Some("  "))))),
      None,
    )
  }

  test("activity passes through lower-cased when present") {
    assertEquals(
      M6RunStatus.activityOf(node(NodeKind.Run, ConversationStatus.Growing, Some(info("running", Some("Thinking"))))),
      Some("thinking"),
    )
  }

  private def windowParams(stage: ZoomStage): M2WindowParams =
    M2WindowParams(
      subId = "s1",
      generation = Counter.of("0").get,
      anchor = None,
      before = 0,
      after = 0,
      depth = 1,
      layout = "indented",
      stage = stage,
      folds = Nil,
    )

  test("toRecord wiring: enriched non-aggregate rows carry the detailed state; coarse paths stay historical") {
    val params = windowParams(ZoomStage.Full)
    val enriched = node(NodeKind.Root, ConversationStatus.Settled, Some(info("finished")))
    val rec = M2Records.toRecord(enriched, 0, params)
    assertEquals(rec.state, "finished")
    assertEquals(rec.info.map(_.state), Some("finished"))
    // Geometry stays stripped (no assignment/info leak) but keeps the state.
    val geo = M2Records.toGeometryRecord(rec)
    assertEquals(geo.assignment, None)
    assertEquals(geo.info, None)
    assertEquals(geo.state, "finished")
    // Aggregate path: historical coarse + no labels.
    val agg = M2Records.toRecord(enriched, 0, params.copy(stage = ZoomStage.Aggregate))
    assertEquals(agg.state, "Settled")
    assertEquals(agg.assignment, None)
    // No-view / not-enriched path: historical coarse, byte-identical.
    val coarse = M2Records.toRecord(node(NodeKind.Root, ConversationStatus.Settled), 0, params)
    assertEquals(coarse.state, "Settled")
    assertEquals(coarse.assignment, None)
    // Escaped-title allowance: a title-bearing record estimates larger.
    assert(
      M2Records.estimateRecordBytes(rec.copy(assignment = Some("title"))) >
        M2Records.estimateRecordBytes(rec.copy(assignment = None)),
    )
  }

  test("toRecord wiring: a real title-bearing node carries M6RunTitle.label through assignment") {
    val titled = node(NodeKind.Root, ConversationStatus.Settled, Some(info("finished")))
      .copy(displayTitle = Some("Triage the overnight ingest backpressure"))
    val rec = M2Records.toRecord(titled, 0, windowParams(ZoomStage.Full))
    assertEquals(rec.assignment, M6RunTitle.label(titled))
    assert(rec.assignment.exists(_.trim.nonEmpty))
    // Geometry strips the title; the detailed state survives.
    val geo = M2Records.toGeometryRecord(rec)
    assertEquals(geo.assignment, None)
    assertEquals(geo.state, "finished")
  }