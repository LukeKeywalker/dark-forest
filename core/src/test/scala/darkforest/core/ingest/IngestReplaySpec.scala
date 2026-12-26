package darkforest.core.ingest

import darkforest.core.NodeId

/**
 * Replay/enrichment semantics pinned to `characterization/fixtures/replay.json` and
 * `tests/web/test_replay.py` (synthetic only): exact duplicate no-op, first-seen labels win,
 * conflicting time/kind/immutable-field/data rejection, source fill-in, conflicting source,
 * transcript fills missing input, transcript keeps first non-empty. Both same-batch and
 * cross-batch duplicates are covered. Runs on BOTH JVM and JS.
 */
class IngestReplaySpec extends munit.FunSuite:
  import Fixtures.*

  private val node = sessionNode("s1")
  private val callA = digest('a')
  private val callB = digest('b')
  private val src = callSource(callA)

  private def activity(id: String = "e1", t: Double = 1.0,
      labels: HistoryLabels = HistoryLabels.empty,
      act: Option[RunActivity] = Some(RunActivity.Reading),
      source: Option[SourceRef] = None,
      transcript: Option[Transcript] = None): IngestEvent =
    ev(id, node, t, EventKind.Activity,
      EventData.fields(FieldsData(activity = act), labels), source, transcript)

  private def seeded(stored: IngestEvent*): StubReads =
    val reads = new StubReads
    RunIngest(reads, stored.toList) match
      case Right(result) => reads(result)
      case Left(err) => fail(s"seed failed: $err")

  test("exact duplicate is a no-op (fixture exact_duplicate_is_noop)") {
    val e = activity()
    val reads = seeded(e)
    val before = reads.nodes
    RunIngest(reads, List(e)) match
      case Right(result) =>
        assertEquals(result.insertedEvents, Nil)
        assertEquals(result.enrichedEvents, Nil)
        assertEquals(result.touchedEventIds, Nil)
        assertEquals(result.changedNodes, Nil)
        assertEquals(reads.nodes, before)
      case Left(err) => fail(s"unexpected: $err")
  }

  test("same-batch exact duplicate inserts once and applies the node once") {
    val reads = new StubReads
    val e = activity()
    RunIngest(reads, List(e, e)) match
      case Right(result) =>
        assertEquals(result.insertedEvents, List(e))
        assertEquals(result.enrichedEvents, Nil)
        assertEquals(result.touchedEventIds, List(EventId("e1")))
        assertEquals(result.changedNodes.length, 1)
        val applied = reads(result)
        assertEquals(applied.nodes(node).fields(FieldKey.Activity),
          FieldClock(1.0, "e1", FieldValue.Text("reading")))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("first-seen labels win; incoming fills only missing labels (fixture first_seen_label_wins)") {
    val stored = activity(labels = HistoryLabels(Some("first"), None))
    val incoming = activity(labels = HistoryLabels(Some("second"), Some("Bash")))
    val reads = seeded(stored)
    RunIngest(reads, List(incoming)) match
      case Right(result) =>
        assertEquals(result.enrichedEvents, List(EventEnrichment(
          EventId("e1"),
          stored.copy(data = EventData.Fields(
            FieldsData(activity = Some(RunActivity.Reading)),
            HistoryLabels(Some("first"), Some("Bash")))),
          labelsChanged = true, sourceChanged = false, transcriptChanged = false)))
        // A replay never re-applies node clocks.
        assertEquals(result.changedNodes, Nil)
        assertEquals(result.insertedEvents, Nil)
      case Left(err) => fail(s"unexpected: $err")
  }

  test("differing label with nothing to fill changes nothing") {
    val stored = activity(labels = HistoryLabels(Some("first"), None))
    val incoming = activity(labels = HistoryLabels(Some("second"), None))
    val reads = seeded(stored)
    RunIngest(reads, List(incoming)) match
      case Right(result) =>
        assertEquals(result.enrichedEvents, Nil)
        assertEquals(result.touchedEventIds, Nil)
      case Left(err) => fail(s"unexpected: $err")
  }

  test("same-batch enrichment: insert then source/label fill in one batch") {
    val reads = new StubReads
    val first = activity(labels = HistoryLabels(Some("first"), None))
    val second = activity(labels = HistoryLabels(Some("second"), Some("Bash")), source = Some(src))
    RunIngest(reads, List(first, second)) match
      case Right(result) =>
        assertEquals(result.insertedEvents, List(first))
        assertEquals(result.enrichedEvents.length, 1)
        val enrichment = result.enrichedEvents.head
        assertEquals(enrichment.id, EventId("e1"))
        assertEquals(enrichment.labelsChanged, true)
        assertEquals(enrichment.sourceChanged, true)
        assertEquals(enrichment.merged.source, Some(src))
        val mergedLabels = enrichment.merged.data match
          case EventData.Fields(_, labels) => labels
          case _ => fail("unexpected data shape")
        assertEquals(mergedLabels, HistoryLabels(Some("first"), Some("Bash")))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("same-batch duplicate chain merges against the final record (no double insert)") {
    val reads = new StubReads
    val base = activity()
    val withSource = activity(source = Some(src))
    val withLabel = activity(labels = HistoryLabels(None, Some("Bash")), source = Some(src))
    RunIngest(reads, List(base, withSource, withLabel)) match
      case Right(result) =>
        assertEquals(result.insertedEvents, List(base))
        assertEquals(result.enrichedEvents.map(e => (e.sourceChanged, e.labelsChanged)),
          List((true, false), (false, true)))
        val finalMerged = result.enrichedEvents.last.merged
        assertEquals(finalMerged.source, Some(src))
        val finalLabels = finalMerged.data match
          case EventData.Fields(_, labels) => labels
          case _ => fail("unexpected data shape")
        assertEquals(finalLabels, HistoryLabels(None, Some("Bash")))
        assertEquals(result.changedNodes.length, 1) // node applied once, not per duplicate
      case Left(err) => fail(s"unexpected: $err")
  }

  test("conflicting time/kind/node/data are all replay conflicts (fixture conflicting_*)") {
    val stored = activity()
    def expectConflict(incoming: IngestEvent): Unit =
      val reads = seeded(stored)
      RunIngest(reads, List(incoming)) match
        case Left(IngestError.ReplayConflict(0, id)) => assertEquals(id, EventId("e1"))
        case other => fail(s"expected ReplayConflict, got $other")
    expectConflict(activity(t = 2.0))
    expectConflict(ev("e1", node, 1.0, EventKind.Turn,
      EventData.fields(FieldsData(activity = Some(RunActivity.Reading)))))
    expectConflict(ev("e1", sessionNode("other"), 1.0, EventKind.Activity,
      EventData.fields(FieldsData(activity = Some(RunActivity.Reading)))))
    expectConflict(activity(act = Some(RunActivity.Writing)))
  }

  test("conflict fails the WHOLE batch atomically (fixture conflicting replay rollback)") {
    val stored = activity()
    val reads = seeded(stored)
    val conflict = activity(t = 2.0)
    val fresh = activity(id = "another", t = 2.0, act = Some(RunActivity.Tool))
    RunIngest(reads, List(fresh, conflict)) match
      case Left(IngestError.ReplayConflict(1, EventId("e1"))) => ()
      case other => fail(s"expected ReplayConflict at index 1, got $other")
    // Nothing was applied: a retry without the conflict must still see the original state.
    RunIngest(reads, List(fresh)) match
      case Right(result) =>
        assertEquals(result.insertedEvents, List(fresh))
        assertEquals(result.touchedEventIds, List(EventId("another")))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("source fills a missing source; differing source conflicts (fixtures source_fill_in/conflicting_source)") {
    val stored = activity()
    val reads = seeded(stored)
    RunIngest(reads, List(activity(source = Some(src)))) match
      case Right(result) =>
        assertEquals(result.enrichedEvents.map(e => (e.sourceChanged, e.merged.source)),
          List((true, Some(src))))
        assertEquals(result.changedNodes, Nil)
      case Left(err) => fail(s"unexpected: $err")

    val seededWithSource = seeded(stored.copy(source = Some(src)))
    RunIngest(seededWithSource, List(activity(source = Some(callSource(callB))))) match
      case Left(IngestError.SourceConflict(0, EventId("e1"))) => ()
      case other => fail(s"expected SourceConflict, got $other")

    // identical source is not a change
    val reads2 = seededWithSource
    RunIngest(reads2, List(activity(source = Some(src)))) match
      case Right(result) => assertEquals(result.enrichedEvents, Nil)
      case Left(err) => fail(s"unexpected: $err")
  }

  private def toolError(input: String, callKey: String = callA): IngestEvent =
    ev("te1", node, 1.0, EventKind.ToolError,
      EventData.fields(FieldsData(progress = Some(1.0))),
      source = Some(src),
      transcript = Some(Transcript(callKey, "Bash", input, "exit 2", Nil, isCommand = false)))

  test("transcript fills a missing input with a matching call key") {
    val reads = seeded(toolError(""))
    RunIngest(reads, List(toolError("example"))) match
      case Right(result) =>
        assertEquals(result.enrichedEvents.map(e => (e.transcriptChanged, e.merged.transcript.map(_.input))),
          List((true, Some("example"))))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("transcript keeps the first non-empty input and never replaces on a different call key") {
    val reads = seeded(toolError("original"))
    RunIngest(reads, List(toolError("replacement"))) match
      case Right(result) => assertEquals(result.enrichedEvents, Nil)
      case Left(err) => fail(s"unexpected: $err")

    val reads2 = seeded(toolError(""))
    RunIngest(reads2, List(toolError("other", callKey = callB))) match
      case Right(result) => assertEquals(result.enrichedEvents, Nil)
      case Left(err) => fail(s"unexpected: $err")
  }

  test("replay enrichment of a duplicate never re-applies node effects (tests/web/test_replay.py parity)") {
    // The Python enrichment path updates only the event row/source/transcript; the node row
    // and managed state are untouched by a replay.
    val stored = activity(labels = HistoryLabels(Some("first"), None))
    val reads = seeded(stored)
    val nodesBefore = reads.nodes
    val managedBefore = reads.managedRows
    RunIngest(reads, List(activity(labels = HistoryLabels(None, Some("Bash")), source = Some(src)))) match
      case Right(result) =>
        assertEquals(result.changedNodes, Nil)
        assertEquals(result.changedManaged, Nil)
        assertEquals(result.touchedNodeIds, Nil)
        assertEquals(result.touchedConversationIds, Nil)
      case Left(err) => fail(s"unexpected: $err")
  }
