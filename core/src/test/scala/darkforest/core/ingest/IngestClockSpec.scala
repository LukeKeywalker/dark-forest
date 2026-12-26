package darkforest.core.ingest

/**
 * Field-clock semantics pinned to `characterization/fixtures/field_clocks.json` and the
 * Python `[t, key]` list comparison in `darkforest/web/ingestion.py`:
 *  - born = min(source time),
 *  - outcome@20 beats outcome@10 even when it arrives first in the batch,
 *  - activity@30 (tool) beats thinking@10,
 *  - metadata@10 ties decided by event ID (code-point order),
 *  - late older-t events never displace winning clocks,
 *  - Unicode tie order matches Python code-point order (NOT UTF-16 unit order).
 * Synthetic fixtures only. Runs on BOTH JVM and JS.
 */
class IngestClockSpec extends munit.FunSuite:
  import Fixtures.*

  private val node = sessionNode("clocks")

  private def metadata(id: String, t: Double, summary: String): IngestEvent =
    ev(id, node, t, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Summary -> summary))))

  private def outcome(id: String, t: Double, state: RunState): IngestEvent =
    ev(id, node, t, EventKind.Outcome, EventData.fields(FieldsData(state = Some(state))))

  private def activity(id: String, t: Double, act: RunActivity): IngestEvent =
    ev(id, node, t, EventKind.Activity, EventData.fields(FieldsData(activity = Some(act))))

  private def run(batch: List[IngestEvent]): (StubReads, IngestResult) =
    val reads = new StubReads
    RunIngest(reads, batch) match
      case Right(result) => (reads(result), result)
      case Left(err) => fail(s"unexpected: $err")

  test("born is the minimum source time (fixture born=10.0)") {
    val (applied, _) = run(List(
      metadata("a2", 10.0, "id-a2"),
      metadata("a3", 10.0, "id-a3"),
      outcome("b", 20.0, RunState.Finished),
      activity("c", 30.0, RunActivity.Tool),
      outcome("late", 50.0, RunState.Failed),
      outcome("x1", 100.0, RunState.Running)))
    assertEquals(applied.nodes(node).born, 10.0)
  }

  test("outcome@20 beats outcome@10 even when it arrives first (fixture state)") {
    // Batch order intentionally puts the winner first; time decides, not arrival.
    val (applied, _) = run(List(
      outcome("b", 20.0, RunState.Finished),
      outcome("a1", 10.0, RunState.Running)))
    assertEquals(applied.nodes(node).fields(FieldKey.State),
      FieldClock(20.0, "b", FieldValue.Text("finished")))
  }

  test("activity@30 (tool) beats thinking@10 (fixture activity)") {
    val (applied, _) = run(List(
      activity("d", 30.0, RunActivity.Tool),
      activity("c", 10.0, RunActivity.Thinking)))
    assertEquals(applied.nodes(node).fields(FieldKey.Activity),
      FieldClock(30.0, "d", FieldValue.Text("tool")))
  }

  test("metadata@10 tie decided by event ID: a3 beats a2 in BOTH batch orders") {
    val (byOrder, _) = run(List(
      metadata("a2", 10.0, "id-a2"),
      metadata("a3", 10.0, "id-a3")))
    assertEquals(byOrder.nodes(node).fields(FieldKey.Summary),
      FieldClock(10.0, "a3", FieldValue.Text("id-a3")))

    val (reverseOrder, _) = run(List(
      metadata("a3", 10.0, "id-a3"),
      metadata("a2", 10.0, "id-a2")))
    assertEquals(reverseOrder.nodes(node).fields(FieldKey.Summary),
      FieldClock(10.0, "a3", FieldValue.Text("id-a3")))
  }

  test("late older-t event never displaces a winning clock (fixture late_older_t)") {
    val (applied, _) = run(List(
      outcome("x1", 100.0, RunState.Running),
      outcome("x2", 50.0, RunState.Finished)))
    assertEquals(applied.nodes(node).fields(FieldKey.State),
      FieldClock(100.0, "x1", FieldValue.Text("running")))
    // Birth still tracks the minimum even when the older event loses its clock.
    assertEquals(applied.nodes(node).born, 50.0)
  }

  test("Unicode tie: code-point order decides, astral U+10000 beats BMP U+FFFF") {
    // Python compares strings by code point: "\uffff" < "\uD800\uDC00" (U+10000). Java/Scala.js
    // String.compareTo compares UTF-16 units and would pick the WRONG winner here
    // (0xFFFF > 0xD800), so the domain uses an explicit code-point comparison.
    // NOTE: Scala 3 has no \U escape; the astral char must be written as its surrogate pair.
    val bmp = "\uFFFF"
    val astral = "\uD800\uDC00"
    val (applied, _) = run(List(
      metadata(bmp, 10.0, "bmp"),
      metadata(astral, 10.0, "astral")))
    assertEquals(applied.nodes(node).fields(FieldKey.Summary),
      FieldClock(10.0, astral, FieldValue.Text("astral")))
  }

  test("ClockOrder primitives: numeric time first, then code-point key order") {
    assert(ClockOrder.beats(20.0, "a", 10.0, "z"))
    assert(!ClockOrder.beats(10.0, "z", 20.0, "a"))
    assert(!ClockOrder.beats(10.0, "a", 10.0, "b")) // equal t, lower key loses
    assert(!ClockOrder.beats(10.0, "a", 10.0, "a")) // identical (t, key) never wins
    assert(ClockOrder.compareKeys("\uFFFF", "\uD800\uDC00") < 0)
    assert(ClockOrder.compareKeys("\uD800\uDC00", "\uFFFF") > 0)
    assert(ClockOrder.compareKeys("a3", "a2") > 0)
    assert(ClockOrder.compareKeys("abc", "abd") < 0)
    assert(ClockOrder.compareKeys("", "a") < 0)
    assert(ClockOrder.compareKeys("a", "") > 0)
    assert(ClockOrder.compareKeys("same", "same") == 0)
  }

  test("time equality across numeric shapes (1.0 == 1) falls through to the key") {
    assert(ClockOrder.beats(1.0, "b", 1.0, "a"))
    assert(!ClockOrder.beats(1.0, "a", 1.0, "b"))
  }
