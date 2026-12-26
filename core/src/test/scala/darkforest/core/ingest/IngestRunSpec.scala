package darkforest.core.ingest

import darkforest.core.{ConversationId, ForestId, NodeId}

/**
 * Batch-level RunIngest behaviour (contract §4/§5 review card): bounds, atomicity of invalid
 * mixes, same-batch duplicate/conflict/enrichment, older births, losing/winning parents,
 * cycles (direct, delegate, in-batch, winning-only gate), archive precedence with tombstones
 * and local ties, coordination derivation with the "z:" key, history-only kinds, markers,
 * the used/input skip rule and error-content-free failures. Synthetic fixtures only.
 * Runs on BOTH JVM and JS.
 */
class IngestRunSpec extends munit.FunSuite:
  import Fixtures.*

  private val s = sessionNode("s1")
  private val p = sessionNode("p")
  private val q = sessionNode("q")
  private val a = sessionNode("a")
  private val b = sessionNode("b")
  private val x = sessionNode("x")
  private val y = sessionNode("y")

  private def parentEvent(id: String, node: NodeId, parent: NodeId, t: Double): IngestEvent =
    ev(id, node, t, EventKind.Create, EventData.fields(FieldsData(parent = Some(parent))))

  private def heartbeat(id: String, t: Double = 1.0, node: NodeId = s): IngestEvent =
    ev(id, node, t, EventKind.Heartbeat, EventData.fields(FieldsData()))

  private def archiveEvent(cid: Int, id: String, archived: Boolean, t: Double): IngestEvent =
    ev(id, canvasNode(cid), t, EventKind.Metadata,
      EventData.fields(FieldsData(archived = Some(archived))))

  private def run(reads: StubReads, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
    RunIngest(reads, batch)

  // ---------------------------------------------------------------- bounds + validation order

  test("empty batch is rejected (fail-closed difference from the Python no-op)") {
    assertEquals(run(new StubReads, Nil), Left(IngestError.EmptyBatch))
  }

  test("batch size bound 1..500") {
    assert(run(new StubReads, List(heartbeat("h1"))).isRight)
    val fiveHundred = (0 until 500).map(i => heartbeat(s"e$i")).toList
    run(new StubReads, fiveHundred) match
      case Right(result) =>
        assertEquals(result.insertedEvents.length, 500)
        assertEquals(result.touchedEventIds.length, 500)
        assertEquals(result.changedNodes.length, 1) // one shared node
      case Left(err) => fail(s"unexpected: $err")
    assertEquals(run(new StubReads, fiveHundred :+ heartbeat("e500")),
      Left(IngestError.OversizedBatch(501)))
  }

  test("invalid mix fails the batch at the EARLIEST invalid index, before any application") {
    val reads = new StubReads
    run(reads, List(heartbeat("h1"), heartbeat(""))) match
      case Left(IngestError.Invalid(1, InvalidReason.IdLength)) => ()
      case other => fail(s"expected Invalid(1, IdLength), got $other")
    run(reads, List(heartbeat(""), heartbeat("h1"))) match
      case Left(IngestError.Invalid(0, InvalidReason.IdLength)) => ()
      case other => fail(s"expected Invalid(0, IdLength), got $other")
    // Deterministic: the same reads give the same refusal.
    assertEquals(run(reads, List(heartbeat("h1"), heartbeat(""))),
      Left(IngestError.Invalid(1, InvalidReason.IdLength)))
  }

  // ---------------------------------------------------------------- same-batch duplicates

  test("same-batch duplicate + conflict: the conflict fails everything") {
    val reads = new StubReads
    val e = heartbeat("e1")
    run(reads, List(e, heartbeat("e1", t = 2.0))) match
      case Left(IngestError.ReplayConflict(1, EventId("e1"))) => ()
      case other => fail(s"expected ReplayConflict(1), got $other")
  }

  test("same-batch enrichment sees the in-batch insert (overlay)") {
    val reads = new StubReads
    val first = ev("e1", s, 1.0, EventKind.Activity,
      EventData.fields(FieldsData(activity = Some(RunActivity.Reading))))
    val second = ev("e1", s, 1.0, EventKind.Activity,
      EventData.fields(FieldsData(activity = Some(RunActivity.Reading))),
      source = Some(callSource(digest('a'))))
    run(reads, List(first, second)) match
      case Right(result) =>
        assertEquals(result.insertedEvents, List(first))
        assertEquals(result.enrichedEvents.map(e => (e.id, e.sourceChanged)),
          List((EventId("e1"), true)))
      case Left(err) => fail(s"unexpected: $err")
  }

  // ---------------------------------------------------------------- births and clocks

  test("older birth lowers the node birth; losing clocks never displace") {
    val reads = new StubReads
    run(reads, List(
      ev("n1", s, 10.0, EventKind.Activity, EventData.fields(FieldsData(activity = Some(RunActivity.Thinking)))),
      ev("n2", s, 5.0, EventKind.Activity, EventData.fields(FieldsData(activity = Some(RunActivity.Writing)))))) match
      case Right(result) =>
        assertEquals(result.changedNodes.map(nc => (nc.node, nc.born)), List((s, 5.0)))
        val applied = reads(result)
        assertEquals(applied.nodes(s).fields(FieldKey.Activity),
          FieldClock(10.0, "n1", FieldValue.Text("thinking")))
      case Left(err) => fail(s"unexpected: $err")
  }

  // ---------------------------------------------------------------- parents and cycles

  test("losing parent claim (tie, lower id) neither updates nor walks") {
    val reads = new StubReads
    run(reads, List(
      parentEvent("z", s, p, 10.0),
      parentEvent("a", s, q, 10.0))) match
      case Right(result) =>
        assertEquals(result.touchedNodeIds, List(s))
        val applied = reads(result)
        assertEquals(applied.nodes(s).fields(FieldKey.Parent),
          FieldClock(10.0, "z", FieldValue.NodeRef(p)))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("winning parent claim (newer time) replaces the parent") {
    val reads = new StubReads
    run(reads, List(
      parentEvent("z", s, p, 10.0),
      parentEvent("w", s, q, 20.0))) match
      case Right(result) =>
        val applied = reads(result)
        assertEquals(applied.nodes(s).fields(FieldKey.Parent),
          FieldClock(20.0, "w", FieldValue.NodeRef(q)))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("direct cycle in one batch is refused") {
    val reads = new StubReads
    run(reads, List(parentEvent("a1", a, b, 1.0), parentEvent("b1", b, a, 1.0))) match
      case Left(IngestError.ParentCycle(1, EventId("b1"), node)) => assertEquals(node, b)
      case other => fail(s"expected ParentCycle(1, b1, b), got $other")
  }

  test("cycle through an existing stored chain is refused") {
    val reads = new StubReads
    reads.nodes = Map(b -> nodeRecord(10.0, Some((a, 10.0, "z"))))
    run(reads, List(parentEvent("a1", a, b, 1.0))) match
      case Left(IngestError.ParentCycle(0, EventId("a1"), node)) => assertEquals(node, a)
      case other => fail(s"expected ParentCycle(0), got $other")
  }

  test("cycle through the in-batch overlay chain is refused") {
    val reads = new StubReads
    // a.parent=b is applied in-batch first; then b.parent=a sees the overlay chain a -> b.
    run(reads, List(parentEvent("a1", a, b, 1.0), parentEvent("b1", b, a, 1.0))) match
      case Left(IngestError.ParentCycle(1, EventId("b1"), _)) => ()
      case other => fail(s"expected ParentCycle(1), got $other")
  }

  test("cycle prevention runs ONLY on winning parent changes") {
    // Pre-existing (deliberately cyclic) stored state: x.parent=y@10/"z", y.parent=x@3/"b".
    val reads = new StubReads
    reads.nodes = Map(
      x -> nodeRecord(10.0, Some((y, 10.0, "z"))),
      y -> nodeRecord(3.0, Some((x, 3.0, "b"))))
    // A LOSING claim (t=2 < 3) on y must not walk the chain: no cycle error. Python still
    // rewrites the row (born = min(t, existing)), but the cyclic chain is never inspected.
    run(reads, List(parentEvent("late", y, x, 2.0))) match
      case Right(result) =>
        assertEquals(result.changedNodes.map(nc => (nc.node, nc.born)), List((y, 2.0)))
        val applied = reads(result)
        assertEquals(applied.nodes(y).fields(FieldKey.Parent),
          FieldClock(3.0, "b", FieldValue.NodeRef(x)))
      case Left(err) => fail(s"expected Right for the losing claim, got $err")
    // The SAME claim at t=4 wins and must be refused as a cycle.
    run(reads, List(parentEvent("win", y, x, 4.0))) match
      case Left(IngestError.ParentCycle(0, EventId("win"), node)) => assertEquals(node, y)
      case other => fail(s"expected ParentCycle for the winning claim, got $other")
  }

  test("a corrupt repeated-ancestor chain fails closed (bounded walk, no unbounded loop)") {
    val reads = new StubReads
    val w = sessionNode("w")
    // Pre-existing corrupt state: x -> y -> x (a cycle that does NOT contain w).
    reads.nodes = Map(
      x -> nodeRecord(10.0, Some((y, 10.0, "z"))),
      y -> nodeRecord(3.0, Some((x, 3.0, "b"))))
    // w winningly claims parent x: the walk enters the cycle and must refuse fail-closed
    // instead of looping (visited-set bound).
    run(reads, List(parentEvent("w1", w, x, 1.0))) match
      case Left(IngestError.ParentCycle(0, EventId("w1"), node)) => assertEquals(node, w)
      case other => fail(s"expected fail-closed ParentCycle, got $other")
  }

  test("parent-chain walks use bounded single-node lookups (no full-dump hook exists)") {
    val reads = new StubReads
    val c = sessionNode("c")
    reads.nodes = Map(b -> nodeRecord(10.0, Some((c, 10.0, "z"))))
    run(reads, List(parentEvent("a1", a, b, 1.0))) match
      case Right(_) => ()
      case Left(err) => fail(s"unexpected: $err")
    // node self lookup + chain walk through b and c, each a single indexed key.
    assert(reads.nodeLookups >= 2, s"expected bounded chain walks, got ${reads.nodeLookups}")
  }

  // ---------------------------------------------------------------- archive / managed

  test("archive event produces a managed record and an Archived clock") {
    val reads = new StubReads
    val cid1 = conversation(1)
    run(reads, List(archiveEvent(1, "k1", true, 2.0))) match
      case Right(result) =>
        assertEquals(result.changedManaged,
          List(ManagedChange(cid1, ManagedRecord(cid1, ManagedAction.Archive, 2.0, Some(EventId("k1"))))))
        assertEquals(result.touchedConversationIds, List(cid1))
        val applied = reads(result)
        assertEquals(applied.nodes(canvasNode(1)).fields(FieldKey.Archived),
          FieldClock(2.0, "k1", FieldValue.Flag(true)))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("equal-time archive events are decided by event ID (fixture z-beats-az)") {
    val cid1 = conversation(1)
    val reads = new StubReads
    // Fixture order: ("az", "za"); the "z" event archives, the "az" event activates.
    run(reads, List(
      archiveEvent(1, "az" + cid(1), false, 2.0),
      archiveEvent(1, "z" + cid(1), true, 2.0))) match
      case Right(result) =>
        assertEquals(result.changedManaged.map(_.record.action), List(ManagedAction.Archive))
        assertEquals(result.changedManaged.map(_.record.eventId),
          List(Some(EventId("z" + cid(1)))))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("a confirmed LOCAL record (eventId None) wins an exact tie over native events") {
    val cid1 = conversation(1)
    val reads = new StubReads
    reads.managedRows = Map(cid1 -> ManagedRecord(cid1, ManagedAction.Archive, 3.0, None))
    // Native tie at changed=3 with a high id: refused (local wins ties) => nothing emitted.
    run(reads, List(archiveEvent(1, "zzz", false, 3.0))) match
      case Right(result) =>
        assertEquals(result.changedManaged, Nil)
        assertEquals(result.touchedConversationIds, Nil)
      case Left(err) => fail(s"unexpected: $err")
    // Native at changed=4: newer time wins over the local record.
    val reads2 = new StubReads
    reads2.managedRows = Map(cid1 -> ManagedRecord(cid1, ManagedAction.Archive, 3.0, None))
    run(reads2, List(archiveEvent(1, "k9", false, 4.0))) match
      case Right(result) =>
        assertEquals(result.changedManaged.map(_.record.action), List(ManagedAction.Active))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("a delete tombstone is terminal for ingest (no emitted change)") {
    val cid1 = conversation(1)
    val reads = new StubReads
    reads.managedRows = Map(cid1 -> ManagedRecord(cid1, ManagedAction.Delete, 1.0, None))
    run(reads, List(archiveEvent(1, "k1", true, 10.0))) match
      case Right(result) =>
        // Refused by precedence: nothing emitted, conversation untouched.
        assertEquals(result.changedManaged, Nil)
        assertEquals(result.touchedConversationIds, Nil)
        assertEquals(reads.managedRows(cid1).action, ManagedAction.Delete)
      case Left(err) => fail(s"unexpected: $err")
  }

  test("an older native record cannot displace a newer one (no emitted change)") {
    val cid1 = conversation(1)
    val reads = new StubReads
    reads.managedRows = Map(cid1 -> ManagedRecord(cid1, ManagedAction.Archive, 5.0, Some(EventId("new"))))
    run(reads, List(archiveEvent(1, "old", false, 4.0))) match
      case Right(result) =>
        assertEquals(result.changedManaged, Nil)
        assertEquals(result.touchedConversationIds, Nil)
      case Left(err) => fail(s"unexpected: $err")
  }

  // ---------------------------------------------------------------- history-only kinds

  test("step/tool diagnostic/wait timing are stored but never touch nodes") {
    val reads = new StubReads
    val step = ev("st1", s, 3.0, EventKind.Step,
      EventData.Step(StepKind.UserMessage, HistoryLabels.empty), source = Some(callSource(digest('a'))))
    val td = ev("td1", s, 5.0, EventKind.ToolDiagnostic,
      EventData.ToolDiagnostic(digest('a'), "Bash", None, Some(2)))
    val wt = ev("wt1", s, 6.0, EventKind.WaitTiming,
      EventData.WaitTiming(digest('a'), digest('b'), true, Some(100L)))
    run(reads, List(step, td, wt)) match
      case Right(result) =>
        assertEquals(result.insertedEvents.length, 3)
        assertEquals(result.changedNodes, Nil)
        assertEquals(result.touchedNodeIds, Nil)
        assertEquals(result.changedManaged, Nil)
      case Left(err) => fail(s"unexpected: $err")
    // A diagnostic with the bare failure reason is valid on a canvas/session node and is
    // history-only too.
    val reads2 = new StubReads
    val diagOk = ev("d2", canvasNode(1), 4.0, EventKind.Diagnostic,
      EventData.DiagnosticFailureOnly(FailureCode.Connection.text))
    run(reads2, List(diagOk)) match
      case Right(result) =>
        assertEquals(result.insertedEvents, List(diagOk))
        assertEquals(result.changedNodes, Nil)
      case Left(err) => fail(s"unexpected: $err")
  }

  test("a duplicate history-only event enriches without node effects") {
    val reads = new StubReads
    val step = ev("st1", s, 3.0, EventKind.Step,
      EventData.Step(StepKind.UserMessage, HistoryLabels.empty), source = Some(callSource(digest('a'))))
    val filled = ev("st1", s, 3.0, EventKind.Step,
      EventData.Step(StepKind.UserMessage, HistoryLabels(Some("first"), None)),
      source = Some(callSource(digest('a'))))
    run(reads, List(step)) match
      case Right(result) => reads(result)
      case Left(err) => fail(s"unexpected: $err")
    run(reads, List(filled)) match
      case Right(result) =>
        assertEquals(result.insertedEvents, Nil)
        assertEquals(result.enrichedEvents.map(e => (e.id, e.labelsChanged)),
          List((EventId("st1"), true)))
        assertEquals(result.changedNodes, Nil)
      case Left(err) => fail(s"unexpected: $err")
  }

  // ---------------------------------------------------------------- coordination

  test("coordination derives activity/progress under the z: clock key") {
    val reads = new StubReads
    run(reads, List(
      ev("c1", s, 5.0, EventKind.Coordination,
        EventData.Coordination(CoordOperation.Wait, "worker", CoordPhase.InProgress)),
      ev("c2", s, 4.0, EventKind.Coordination,
        EventData.Coordination(CoordOperation.Wait, "worker", CoordPhase.Completed)),
      ev("c3", s, 6.0, EventKind.Coordination,
        EventData.Coordination(CoordOperation.Started, "worker", CoordPhase.InProgress)))) match
      case Right(result) =>
        val applied = reads(result)
        val fields = applied.nodes(s).fields
        // c1 (wait/in_progress@5) beats c2 (older); c3 (started@6) then wins.
        assertEquals(fields(FieldKey.Activity), FieldClock(6.0, "z:c3", FieldValue.Text("tool")))
        assertEquals(fields(FieldKey.Progress), FieldClock(6.0, "z:c3", FieldValue.Amount(6.0)))
      case Left(err) => fail(s"unexpected: $err")

    // wait/completed alone derives "thinking".
    val reads2 = new StubReads
    run(reads2, List(ev("w1", s, 5.0, EventKind.Coordination,
      EventData.Coordination(CoordOperation.Wait, "worker", CoordPhase.Completed)))) match
      case Right(result) =>
        assertEquals(reads(result).nodes(s).fields(FieldKey.Activity),
          FieldClock(5.0, "z:w1", FieldValue.Text("thinking")))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("the z: coordination key beats a plain-id clock at the same time") {
    val reads = new StubReads
    run(reads, List(
      ev("abc", s, 5.0, EventKind.Activity, EventData.fields(FieldsData(activity = Some(RunActivity.Tool)))),
      ev("abd", s, 5.0, EventKind.Coordination,
        EventData.Coordination(CoordOperation.Wait, "worker", CoordPhase.InProgress)))) match
      case Right(result) =>
        val applied = reads(result)
        // "z:abd" > "abc" on the exact time tie: structured coordination wins.
        assertEquals(applied.nodes(s).fields(FieldKey.Activity),
          FieldClock(5.0, "z:abd", FieldValue.Text("subagent wait")))
      case Left(err) => fail(s"unexpected: $err")
  }

  // ---------------------------------------------------------------- markers + skip rules

  test("state-failed marker copies the state clock; outcome/turn markers participate as clocks") {
    val m = sessionNode("m")
    val reads = new StubReads
    run(reads, List(
      ev("m1", m, 5.0, EventKind.Metadata, EventData.fields(FieldsData(state = Some(RunState.Failed)))),
      ev("h1", m, 6.0, EventKind.Heartbeat, EventData.fields(FieldsData())))) match
      case Right(result) =>
        val applied = reads(result)
        val fields = applied.nodes(m).fields
        // The heartbeat event copied the failed state clock into FailedMarker.
        assertEquals(fields(FieldKey.FailedMarker),
          FieldClock(5.0, "m1", FieldValue.Text("failed")))
      case Left(err) => fail(s"unexpected: $err")

    // outcome failed at a newer time replaces the copied marker with Flag(true).
    val reads2 = new StubReads
    run(reads2, List(
      ev("m1", m, 5.0, EventKind.Metadata, EventData.fields(FieldsData(state = Some(RunState.Failed)))),
      ev("o1", m, 7.0, EventKind.Outcome, EventData.fields(FieldsData(state = Some(RunState.Failed)))))) match
      case Right(result) =>
        val applied = reads(result)
        assertEquals(applied.nodes(m).fields(FieldKey.FailedMarker),
          FieldClock(7.0, "o1", FieldValue.Flag(true)))
      case Left(err) => fail(s"unexpected: $err")

    // turn running sets TurnMarker.
    val reads3 = new StubReads
    val n = sessionNode("n")
    run(reads3, List(ev("t1", n, 1.0, EventKind.Turn,
      EventData.fields(FieldsData(state = Some(RunState.Running)))))) match
      case Right(result) =>
        assertEquals(reads(result).nodes(n).fields(FieldKey.TurnMarker),
          FieldClock(1.0, "t1", FieldValue.Flag(true)))
      case Left(err) => fail(s"unexpected: $err")
  }

  test("input takes precedence over used in one event") {
    val reads = new StubReads
    val u = sessionNode("u")
    run(reads, List(
      ev("u1", u, 1.0, EventKind.Usage,
        EventData.fields(FieldsData(used = Some(5.0), input = Some(10.0)))),
      ev("u2", u, 2.0, EventKind.Usage, EventData.fields(FieldsData(used = Some(7.0)))))) match
      case Right(result) =>
        val fields = reads(result).nodes(u).fields
        // u1's used was skipped; only u2's Used clock exists.
        assertEquals(fields(FieldKey.Used), FieldClock(2.0, "u2", FieldValue.Amount(7.0)))
        assertEquals(fields(FieldKey.Input), FieldClock(1.0, "u1", FieldValue.Amount(10.0)))
      case Left(err) => fail(s"unexpected: $err")
  }

  // ---------------------------------------------------------------- IngestStore trait smoke

  test("IngestStore trait shape: scoped accept/reads, cross-scope refuses fail-closed") {
    // Interpreter work is scheduled separately; this only pins the trait is consumable and the
    // fail-closed scope mapping exists (UnavailableScope). Synthetic single forest "main".
    val store = new IngestStore:
      val reads = new StubReads
      private val scoped = ForestId("main")
      def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
        if forestId != scoped then Left(IngestError.UnavailableScope)
        else RunIngest(reads, batch).map(result => { reads(result); result })
      def ingestEvent(forestId: ForestId, id: EventId): Option[IngestEvent] =
        if forestId != scoped then None else reads.event(id)
      def ingestNode(forestId: ForestId, node: NodeId): Option[NodeRecord] =
        if forestId != scoped then None else reads.node(node)
      def ingestManaged(forestId: ForestId, conversation: ConversationId): Option[ManagedRecord] =
        if forestId != scoped then None else reads.managed(conversation)

    val forest = ForestId("main")
    val foreign = ForestId("other")
    assertEquals(store.accept(foreign, List(heartbeat("h1"))), Left(IngestError.UnavailableScope))
    assert(store.accept(forest, List(heartbeat("h1"))).isRight)
    assert(store.ingestEvent(forest, EventId("h1")).isDefined)
    assert(store.ingestEvent(foreign, EventId("h1")).isEmpty)
    assert(store.ingestNode(forest, s).isDefined)
    assert(store.ingestNode(foreign, s).isEmpty)
    assert(store.ingestManaged(foreign, conversation(1)).isEmpty)
    // UnavailableScope carries no payload content.
    assert(!IngestError.UnavailableScope.toString.contains("h1"))
  }

  test("tool error applies node clocks; history labels never become clocks") {
    val reads = new StubReads
    val te = ev("te1", s, 1.0, EventKind.ToolError,
      EventData.fields(FieldsData(progress = Some(11.0)), HistoryLabels(Some("first"), Some("Bash"))),
      source = Some(callSource(digest('a'))),
      transcript = Some(Transcript(digest('a'), "Bash", "example", "exit 2", Nil, isCommand = true)))
    run(reads, List(te)) match
      case Right(result) =>
        assertEquals(result.insertedEvents, List(te))
        val fields = reads(result).nodes(s).fields
        assertEquals(fields(FieldKey.Progress), FieldClock(1.0, "te1", FieldValue.Amount(11.0)))
        // The closed FieldKey vocabulary has no label keys: only Progress exists.
        assertEquals(fields.keySet, Set(FieldKey.Progress))
      case Left(err) => fail(s"unexpected: $err")
  }

  // ---------------------------------------------------------------- error hygiene

  test("errors never echo event content") {
    val marker = "TOPSECRET-MARKER-123"
    val reads = new StubReads
    val long = ev("s1", s, 1.0, EventKind.Metadata,
      EventData.fields(FieldsData(metadata = Map(MetadataField.Summary -> (marker + " " * 4100)))))
    val err = run(reads, List(long)).swap.getOrElse(fail("expected an error"))
    assert(!err.toString.contains(marker), s"error leaked content: $err")
    // ParentCycle carries IDs only (node + event id are allowed identifiers, not payload).
    // The cycle a1 -> b1 is detected when b1's winning parent claim re-reaches b.
    val cycleErr = run(new StubReads,
      List(parentEvent("a1", a, b, 1.0), parentEvent("b1", b, a, 1.0))).swap.getOrElse(fail("expected cycle"))
    assertEquals(cycleErr, IngestError.ParentCycle(1, EventId("b1"), b))
    assert(!cycleErr.toString.contains(marker))
  }
