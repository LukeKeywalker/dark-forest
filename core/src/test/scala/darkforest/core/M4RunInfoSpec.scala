package darkforest.core

import darkforest.core.ingest.{FieldClock, FieldKey, FieldValue, NodeRecord}
import RunInfo.RunClockFacts

/**
 * Pure projection tests for the M4 bounded public node summary row (`RunInfo`;
 * draft contract `tools/engine/m4-history.md`). Synthetic records and FROZEN clock
 * constants only — no store, no clock reads, no I/O. Expected values are hand-pinned
 * characterization constants mirroring `darkforest/web/snapshot.py` semantics.
 */
class M4RunInfoSpec extends munit.FunSuite:

  // ---- frozen synthetic fixtures (characterization constants) ----
  private val T0 = 1000.0   // born / earliest clock
  private val NOW = 1100.0  // explicit shared "now" for every case

  private def facts(
      waitUntil: Option[Double] = None,
      runSeconds: Option[Double] = None,
      now: Double = NOW): RunClockFacts =
    RunClockFacts(now, waitUntil, runSeconds)

  private def clock(t: Double, key: String, value: FieldValue): FieldClock =
    FieldClock(t, key, value)

  private def record(born: Double = T0, rest: Seq[(FieldKey, FieldClock)] = Nil): NodeRecord =
    NodeRecord(born, rest.toMap)

  private val bareRecord: NodeRecord = record()

  test("a bare synthetic record projects to the closed deterministic default row") {
    val info = RunInfo.build(bareRecord, facts())
    assertEquals(info, RunInfo(
      workspace = "", state = "idle", activity = None, badge = "",
      used = None, capacity = None, input = None, output = None,
      runSeconds = None, waitUntil = None))
    // The workspace is ALWAYS caller-injected (M4-G3): the default stays closed.
    assertEquals(info.workspace, RunInfo.DefaultWorkspace)
  }

  test("public fields are read from the winning field clocks; workspace is injected, never raw") {
    val rec = record(rest = Seq(
      // M4-G3: a raw producer workspace metadata path is UNREPRESENTABLE in the output —
      // the caller injects the actual authorized registered workspace instead.
      FieldKey.Workspace -> clock(1001.0, "e1", FieldValue.Text("/synthetic/raw-path")),
      FieldKey.State -> clock(1002.0, "e2", FieldValue.Text("running")),
      FieldKey.Activity -> clock(1002.0, "e2", FieldValue.Text("thinking")),
      FieldKey.Used -> clock(1002.0, "e2", FieldValue.Amount(40.5)),
      FieldKey.Capacity -> clock(1001.0, "e1", FieldValue.Amount(200.0)),
      FieldKey.Input -> clock(1000.0, "e0", FieldValue.Amount(10.25)),
      FieldKey.Output -> clock(1000.0, "e0", FieldValue.Amount(3.0)),
      FieldKey.Contact -> clock(1095.0, "e9", FieldValue.Amount(1095.0)), // recent: no stale
    ))
    val info = RunInfo.build(rec, facts(), "oak")
    assertEquals(info.workspace, "oak") // the injected registered workspace
    assert(!info.workspace.contains("raw-path"))
    assertEquals(info.state, "running")
    assertEquals(info.activity, Some("thinking"))
    assertEquals(info.used, Some(40.5))
    assertEquals(info.capacity, Some(200.0))
    assertEquals(info.input, Some(10.25))
    assertEquals(info.output, Some(3.0))
    assertEquals(info.badge, "") // recent progress/contact keep it clean
  }

  test("stale threshold: an active node is flagged at exactly 60s of silence, clean below") {
    def staleAt(last: Double): RunInfo =
      val rec = record(rest = Seq(
        FieldKey.State -> clock(last, "e1", FieldValue.Text("waiting")),
        FieldKey.Contact -> clock(last, "e1", FieldValue.Amount(last))))
      RunInfo.build(rec, facts(now = last + 60.0))
    assertEquals(staleAt(1040.0).badge, "stale")     // exactly 60s -> stale
    val clean = RunInfo.build(record(rest = Seq(
      FieldKey.State -> clock(1040.0, "e1", FieldValue.Text("waiting")),
      FieldKey.Contact -> clock(1040.0, "e1", FieldValue.Amount(1040.0)))),
      facts(now = 1099.9))
    assertEquals(clean.badge, "")                    // 59.9s -> clean
  }

  test("the wait clock extends last contact, keeping a waiting node unflagged") {
    val rec = record(rest = Seq(
      FieldKey.State -> clock(1000.0, "e1", FieldValue.Text("waiting")),
      FieldKey.Contact -> clock(1000.0, "e1", FieldValue.Amount(1000.0))))
    // Contact is 100s old, but the preaggregated wait deadline is only 10s old.
    val info = RunInfo.build(rec, facts(waitUntil = Some(1090.0), now = 1100.0))
    assertEquals(info.badge, "")
    assertEquals(info.waitUntil, Some(1090.0))
    // Past the deadline with no newer contact: stale.
    val late = RunInfo.build(rec, facts(waitUntil = Some(1090.0), now = 1160.0))
    assertEquals(late.badge, "stale")
  }

  test("possibly hung requires 300s without progress AND a hung-eligible activity") {
    // Contact stays RECENT (via the wait clock) so the stale rung never preempts the
    // hung check; only progress goes quiet.
    def hungAt(activityWire: String, progress: Double, now: Double): String =
      RunInfo.build(record(rest = Seq(
        FieldKey.State -> clock(progress, "e1", FieldValue.Text("running")),
        FieldKey.Activity -> clock(progress, "e1", FieldValue.Text(activityWire)),
        FieldKey.Progress -> clock(progress, "e1", FieldValue.Amount(progress)),
        FieldKey.Contact -> clock(progress, "e1", FieldValue.Amount(progress)))),
        facts(waitUntil = Some(now - 10.0), now = now)).badge
    // waitUntil keeps `last` fresh so the stale rung never preempts the hung check.
    assertEquals(hungAt("tool", 800.0, 1100.0), "possibly hung")     // exactly 300s -> hung
    assertEquals(hungAt("writing", 800.1, 1100.0), "")               // 299.9s -> clean
    assertEquals(hungAt("idle", 800.0, 1100.0), "")                  // idle never hangs
    assertEquals(hungAt("waiting", 800.0, 1100.0), "")               // waiting activity never hangs
    assertEquals(hungAt("subagent wait", 800.0, 1100.0), "")         // coordination-set activity
    // No progress clock: it defaults to born (snapshot.py d.get("progress", born)).
    assertEquals(
      RunInfo.build(record(born = 799.0, rest = Seq(
        FieldKey.State -> clock(1090.0, "e1", FieldValue.Text("running")),
        FieldKey.Activity -> clock(1090.0, "e1", FieldValue.Text("tool")),
        FieldKey.Contact -> clock(1090.0, "e1", FieldValue.Amount(1090.0)))),
        facts(waitUntil = Some(1095.0), now = 1100.0)).badge,
      "possibly hung") // born 799 -> progress age 301 >= 300
  }

  test("stale takes precedence over possibly hung") {
    // 400s of silence AND 400s without progress: stale wins (the elif ladder).
    val rec = record(rest = Seq(
      FieldKey.State -> clock(700.0, "e1", FieldValue.Text("running")),
      FieldKey.Activity -> clock(700.0, "e1", FieldValue.Text("tool")),
      FieldKey.Progress -> clock(700.0, "e1", FieldValue.Amount(700.0)),
      FieldKey.Contact -> clock(700.0, "e1", FieldValue.Amount(700.0))))
    assertEquals(RunInfo.build(rec, facts(now = 1100.0)).badge, "stale")
  }

  test("a failed node is a confirmed error regardless of age") {
    val rec = record(rest = Seq(
      FieldKey.State -> clock(100.0, "e1", FieldValue.Text("failed")),
      FieldKey.Contact -> clock(100.0, "e1", FieldValue.Amount(100.0))))
    val info = RunInfo.build(rec, facts(now = 10000.0))
    assertEquals(info.state, "failed")
    assertEquals(info.badge, "confirmed error")
  }

  test("the failed marker beats the turn marker on ties and on later clocks") {
    def markerCase(failedT: Double, failedKey: String, turnT: Double, turnKey: String): RunInfo =
      RunInfo.build(record(rest = Seq(
        FieldKey.State -> clock(1000.0, "e0", FieldValue.Text("running")),
        FieldKey.Activity -> clock(1000.0, "e0", FieldValue.Text("tool")),
        FieldKey.FailedMarker -> clock(failedT, failedKey, FieldValue.Flag(true)),
        FieldKey.TurnMarker -> clock(turnT, turnKey, FieldValue.Flag(true)))),
        facts())
    // Ties go to the failed marker (Python `>=`): (t, "e2") vs (t, "e1").
    assertEquals(markerCase(1002.0, "e2", 1002.0, "e1").state, "failed")
    assertEquals(markerCase(1002.0, "e2", 1002.0, "e1").activity, Some("idle"))
    // A later failed marker also wins.
    assertEquals(markerCase(1003.0, "e9", 1002.0, "e1").state, "failed")
    // A missing turn marker always loses.
    val noTurn = RunInfo.build(record(rest = Seq(
      FieldKey.State -> clock(1000.0, "e0", FieldValue.Text("running")),
      FieldKey.FailedMarker -> clock(1001.0, "e1", FieldValue.Flag(true)))), facts())
    assertEquals(noTurn.state, "failed")
    assertEquals(noTurn.badge, "confirmed error")
  }

  test("a newer turn marker cancels the failed-marker override") {
    val rec = record(rest = Seq(
      FieldKey.State -> clock(1000.0, "e0", FieldValue.Text("running")),
      FieldKey.Activity -> clock(1000.0, "e0", FieldValue.Text("thinking")),
      FieldKey.FailedMarker -> clock(1001.0, "e1", FieldValue.Flag(true)),
      FieldKey.TurnMarker -> clock(1002.0, "e2", FieldValue.Flag(true)),
      FieldKey.Contact -> clock(1095.0, "e9", FieldValue.Amount(1095.0))))
    val info = RunInfo.build(rec, facts())
    assertEquals(info.state, "running")
    assertEquals(info.activity, Some("thinking"))
    assertEquals(info.badge, "")
  }

  test("used is dropped when it shares the input clock, kept otherwise") {
    val same = record(rest = Seq(
      FieldKey.Used -> clock(1002.0, "e2", FieldValue.Amount(40.5)),
      FieldKey.Input -> clock(1002.0, "e2", FieldValue.Amount(40.5))))
    assertEquals(RunInfo.build(same, facts()).used, None)
    val different = record(rest = Seq(
      FieldKey.Used -> clock(1002.0, "e2", FieldValue.Amount(40.5)),
      FieldKey.Input -> clock(1002.0, "e3", FieldValue.Amount(40.5))))
    assertEquals(RunInfo.build(different, facts()).used, Some(40.5))
  }

  test("run seconds and wait clock pass through the preaggregated facts verbatim") {
    val rec = record(rest = Seq(
      FieldKey.State -> clock(1000.0, "e1", FieldValue.Text("running"))))
    val info = RunInfo.build(rec, facts(waitUntil = Some(1050.5), runSeconds = Some(12.75)))
    assertEquals(info.runSeconds, Some(12.75))
    assertEquals(info.waitUntil, Some(1050.5))
    // Non-canvas nodes: the interpreter passes None for both aggregates.
    val plain = RunInfo.build(rec, facts())
    assertEquals(plain.runSeconds, None)
    assertEquals(plain.waitUntil, None)
  }
  // ---- M4-G2: the pure pre-aggregated fact folds (tools/engine/m4-history.md §6) ----

  private def waitEv(id: String, t: Double, call: String, related: String,
      start: Boolean, timeoutMs: Option[Long]): darkforest.core.ingest.IngestEvent =
    darkforest.core.ingest.IngestEvent(
      darkforest.core.ingest.EventId(id), N, t, darkforest.core.ingest.EventKind.WaitTiming,
      darkforest.core.ingest.EventData.WaitTiming(call, related, start, timeoutMs))

  private val N = NodeId("session:facts")

  test("waitClock folds per-call deadlines and completions, scoped to the turn") {
    val events = List(
      waitEv("w1", 100.0, "call-1", "c1", start = true, timeoutMs = Some(30000L)),  // 130
      waitEv("w2", 120.0, "call-1", "c1", start = false, timeoutMs = None),          // 120
      waitEv("w3", 125.0, "call-2", "c1", start = true, timeoutMs = None),           // 125
      waitEv("w0", 50.0,  "call-0", "c1", start = true, timeoutMs = Some(9000L)),    // before turn
    )
    // Per call: max(start + timeout, completion); the MAX over calls wins; the pre-turn
    // event is outside the turn window.
    assertEquals(RunInfo.waitClock(events, 90.0), Some(130.0))
    assertEquals(RunInfo.waitClock(events, 122.0), Some(125.0))
    // A completion may arrive BEFORE its start on replay: the deadline still rules.
    val replay = List(
      waitEv("w2", 101.0, "call-1", "c1", start = false, timeoutMs = None),
      waitEv("w1", 100.0, "call-1", "c1", start = true, timeoutMs = Some(5000L)),
    )
    assertEquals(RunInfo.waitClock(replay, 0.0), Some(105.0))
    // No wait timing in the turn: no deadline.
    assertEquals(RunInfo.waitClock(events, 200.0), None)
    assertEquals(RunInfo.waitClock(Nil, 0.0), None)
  }

  test("runIntervalTotal sums closed running intervals and the open one to now") {
    def stateEv(id: String, t: Double, state: Option[darkforest.core.ingest.RunState]) =
      darkforest.core.ingest.IngestEvent(
        darkforest.core.ingest.EventId(id), N, t, darkforest.core.ingest.EventKind.Outcome,
        darkforest.core.ingest.EventData.fields(
          darkforest.core.ingest.FieldsData(state = state)))
    val events = List(
      stateEv("s1", 100.0, Some(darkforest.core.ingest.RunState.Running)),  // opens
      stateEv("s2", 150.0, Some(darkforest.core.ingest.RunState.Waiting)),  // still open
      stateEv("s3", 200.0, Some(darkforest.core.ingest.RunState.Finished)), // closes: 100
      stateEv("s4", 210.0, Some(darkforest.core.ingest.RunState.Running)),  // opens again
      stateEv("s5", 220.0, None),                                           // no state: not counted
    )
    // 100 (100->200) + 40 (210->now 250) = 140.
    assertEquals(RunInfo.runIntervalTotal(events, 250.0), Some(140.0))
    // No events: the zero total (the store maps canvas nodes to Some(0.0) defaults).
    assertEquals(RunInfo.runIntervalTotal(Nil, 250.0), Some(0.0))
    // A now BEHIND an open start floors that interval at 0 (never negative).
    assertEquals(RunInfo.runIntervalTotal(List(stateEv("s1", 300.0,
      Some(darkforest.core.ingest.RunState.Running))), 250.0), Some(0.0))
  }

  test("runIntervalTotalOf folds the narrow SQL transition triples identically") {
    // The M4-G3 narrow variant (no event objects — (t, event id, state wire) triples) must
    // agree with the event fold exactly.
    val transitions = List(
      (100.0, "s1", Some("running")),
      (150.0, "s2", Some("waiting")),
      (200.0, "s3", Some("finished")),
      (210.0, "s4", Some("running")),
      (220.0, "s5", None), // stateless row: not counted
    )
    assertEquals(RunInfo.runIntervalTotalOf(transitions, 250.0), Some(140.0))
    assertEquals(RunInfo.runIntervalTotalOf(Nil, 250.0), Some(0.0))
    assertEquals(RunInfo.runIntervalTotalOf(List((300.0, "s1", Some("running"))), 250.0),
      Some(0.0)) // an open interval behind `now` floors at 0
  }
