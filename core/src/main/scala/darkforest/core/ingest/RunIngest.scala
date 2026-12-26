package darkforest.core.ingest

import darkforest.core.{ConversationId, NodeId}

/**
 * The M3 RunIngest reducer (rewrite plan §3 `RunIngest`: `Accept(batch)`). Pure, synchronous,
 * dependency-free; cross-built JVM+JS. Public contract: `tools/engine/m3-ingest.md`.
 *
 * Two phases, mirroring `darkforest/web/ingestion.py::ingest`:
 *  1. validate the FULL event set (fail-closed: an invalid event anywhere fails the batch
 *     before anything is applied);
 *  2. apply sequentially against the store's indexed `IngestReads` callbacks plus an in-batch
 *     overlay, so in-batch state (inserts, enrichments, node births, parent chains, managed
 *     records) is visible to later events without re-querying. Any phase-2 failure (replay
 *     conflict, source conflict, parent cycle) also fails the WHOLE batch: a `Left` carries no
 *     partial result and the caller must not persist anything.
 *
 * The reducer never touches claim revisions, performs no I/O and reads no clock: it is pure
 * batch-in / (error | changed records + affected keys)-out.
 */

/**
 * Indexed single-key lookups supplied by the store (PostgreSQL/memory). ONE key per call —
 * the reducer must never ask for a full forest/event dump (contract §1). The parent-chain
 * cycle walk is a bounded sequence of repeated `node` lookups.
 */
trait IngestReads:
  /** The stored event row for `id`, or None when the id is new. */
  def event(id: EventId): Option[IngestEvent]
  /** The stored node row (birth + field clocks, parent chain readable via FieldKey.Parent). */
  def node(node: NodeId): Option[NodeRecord]
  /** The stored managed record for a conversation (Delete tombstones must be visible here). */
  def managed(conversation: ConversationId): Option[ManagedRecord]

/** Batch-level failure. Carries index + closed code + IDs only — never event content (§7.7).
 *  `UnavailableScope` is the fail-closed mapping the [[IngestStore]] interpreters return when a
 *  forest scope is unavailable/unauthorized or a request would cross forests; the pure reducer
 *  itself never produces it (it operates inside a single already-scoped forest). */
enum IngestError:
  case EmptyBatch
  case OversizedBatch(size: Int)
  case Invalid(index: Int, reason: InvalidReason)
  case ReplayConflict(index: Int, id: EventId)
  case SourceConflict(index: Int, id: EventId)
  case ParentCycle(index: Int, id: EventId, node: NodeId)
  case UnavailableScope

/** A replay enrichment: what changed on an already-stored event (store updates its parts). */
final case class EventEnrichment(
    id: EventId,
    merged: IngestEvent,
    labelsChanged: Boolean,
    sourceChanged: Boolean,
    transcriptChanged: Boolean)

/** Final node row for a touched node (first-touch order in the result). */
final case class NodeChange(node: NodeId, born: Double, record: NodeRecord)

/** Final managed row for a touched conversation (first-touch order in the result). */
final case class ManagedChange(conversation: ConversationId, record: ManagedRecord)

/** Everything the store must persist for an accepted batch (contract §2.2). */
final case class IngestResult(
    insertedEvents: List[IngestEvent],
    enrichedEvents: List[EventEnrichment],
    changedNodes: List[NodeChange],
    changedManaged: List[ManagedChange],
    touchedEventIds: List[EventId],
    touchedNodeIds: List[NodeId],
    touchedConversationIds: List[ConversationId])

object RunIngest:

  val MinBatchSize: Int = 1
  val MaxBatchSize: Int = 500

  /** Pure batch application. `Left` => persist NOTHING (contract §1). */
  def apply(reads: IngestReads, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
    if batch.isEmpty then Left(IngestError.EmptyBatch)
    else if batch.length > MaxBatchSize then Left(IngestError.OversizedBatch(batch.length))
    else
      val firstInvalid = batch.zipWithIndex
        .map { (e, i) => Validate.event(e).map(r => IngestError.Invalid(i, r)) }
        .collect { case Some(err) => err }
        .headOption
      firstInvalid match
        case Some(err) => Left(err)
        case None =>
          val session = new Session(reads)
          val applied = batch.zipWithIndex.foldLeft(Right(()): Either[IngestError, Unit]):
            (acc, item) => acc.flatMap(_ => session.applyEvent(item._1, item._2))
          applied.map(_ => session.result)

  /**
   * Per-batch application state. Accumulators are private and mutable for boundedness; the
   * observable outputs (result records) are immutable values, and lookups resolve
   * overlay-first-then-delegate with per-batch memoisation of delegate answers (a batch never
   * mutates the delegate, so memoised `None`s stay correct).
   */
  private final class Session(reads: IngestReads):
    private var overlayEvents = Map.empty[EventId, IngestEvent]
    private var overlayNodes = Map.empty[NodeId, NodeRecord]
    private var overlayManaged = Map.empty[ConversationId, ManagedRecord]
    private var eventMemo = Map.empty[EventId, Option[IngestEvent]]
    private var nodeMemo = Map.empty[NodeId, Option[NodeRecord]]
    private var managedMemo = Map.empty[ConversationId, Option[ManagedRecord]]
    private var inserted = Vector.empty[IngestEvent]
    private var enriched = Vector.empty[EventEnrichment]
    private var eventOrder = Vector.empty[EventId]
    private var nodeOrder = Vector.empty[NodeId]
    private var managedOrder = Vector.empty[ConversationId]

    private def eventAt(id: EventId): Option[IngestEvent] =
      overlayEvents.get(id).orElse:
        eventMemo.get(id) match
          case Some(v) => v
          case None =>
            val v = reads.event(id)
            eventMemo += (id -> v)
            v

    private def nodeAt(node: NodeId): Option[NodeRecord] =
      overlayNodes.get(node).orElse:
        nodeMemo.get(node) match
          case Some(v) => v
          case None =>
            val v = reads.node(node)
            nodeMemo += (node -> v)
            v

    private def managedAt(conversation: ConversationId): Option[ManagedRecord] =
      overlayManaged.get(conversation).orElse:
        managedMemo.get(conversation) match
          case Some(v) => v
          case None =>
            val v = reads.managed(conversation)
            managedMemo += (conversation -> v)
            v

    private def touch[A](order: Vector[A], key: A): Vector[A] =
      if order.contains(key) then order else order :+ key

    /**
     * True when following the parent chain from `parent` reaches `node` (a cycle). Fails closed
     * on a corrupt repeated-ancestor chain (a cycle that does not contain `node`): the walk
     * tracks visited nodes so it can never loop unboundedly; a repeat is refused as a cycle.
     */
    private def closesCycle(node: NodeId, parent: NodeId): Boolean =
      val visited = scala.collection.mutable.Set.empty[NodeId]
      var ancestor: Option[NodeId] = Some(parent)
      var cyclic = false
      while ancestor.isDefined && !cyclic do
        val current = ancestor.get
        if current == node || visited.contains(current) then cyclic = true
        else
          visited += current
          val next = nodeAt(current).flatMap(_.fields.get(FieldKey.Parent).map(_.value))
          ancestor = next match
            case Some(FieldValue.NodeRef(n)) => Some(n)
            case _ => None
      cyclic

    private[RunIngest] def applyEvent(e: IngestEvent, index: Int): Either[IngestError, Unit] =
      eventAt(e.id) match
        case Some(stored) =>
          Replay.merge(stored, e) match
            case Left(ReplayFailure.Conflict) =>
              Left(IngestError.ReplayConflict(index, e.id))
            case Left(ReplayFailure.SourceConflict) =>
              Left(IngestError.SourceConflict(index, e.id))
            case Right(m) =>
              if m.labelsChanged || m.sourceChanged || m.transcriptChanged then
                overlayEvents += (e.id -> m.merged)
                enriched :+= EventEnrichment(
                  e.id, m.merged, m.labelsChanged, m.sourceChanged, m.transcriptChanged)
                eventOrder = touch(eventOrder, e.id)
              Right(())
        case None =>
          // First-seen events go into the overlay immediately: a later same-batch duplicate
          // merges against THIS record (never a second insert), and further merges apply to the
          // final (possibly enriched) overlay record.
          overlayEvents += (e.id -> e)
          inserted :+= e
          eventOrder = touch(eventOrder, e.id)
          if !EventKind.isHistoryOnly(e.kind) then applyNode(e, index)
          else Right(())

    private def applyNode(e: IngestEvent, index: Int): Either[IngestError, Unit] =
      val current = nodeAt(e.node).getOrElse(NodeRecord(e.t, Map.empty))
      val born = math.min(e.t, current.born)
      var fields = current.fields

      // 1. Parent: only a WINNING claim walks the chain (Python: cycle prevention on winning
      //    changes only). The walk observes overlay + delegate, so in-batch chains are checked.
      val parentStep: Either[IngestError, Unit] = e.data match
        case EventData.Fields(f, _) => f.parent match
          case None => Right(())
          case Some(parent) =>
            val wins = fields.get(FieldKey.Parent) match
              case None => true
              case Some(c) => ClockOrder.beats(e.t, e.id.value, c.t, c.clockKey)
            if !wins then Right(())
            else if closesCycle(e.node, parent) then
              Left(IngestError.ParentCycle(index, e.id, e.node))
            else
              fields += (FieldKey.Parent -> FieldClock(e.t, e.id.value, FieldValue.NodeRef(parent)))
              Right(())
        case _ => Right(())

      parentStep.map: _ =>
        // 2. Archived => managed record (validated upstream: metadata kind, canvas node).
        //    A refused record (Python ON CONFLICT WHERE not matching) changes nothing and is
        //    NOT emitted, so no spurious patch/journal entry is produced.
        e.data match
          case EventData.Fields(f, _) => f.archived.foreach: archived =>
            val conversation = ConversationId(e.node.value.drop("canvas:".length))
            val incoming = ManagedRecord(
              conversation,
              if archived then ManagedAction.Archive else ManagedAction.Active,
              e.t,
              Some(e.id))
            val existing = managedAt(conversation)
            val after = ManagedPrecedence.recordAfter(existing, incoming)
            // Emit only when the row would actually change: first-seen (no existing) or a
            // precedence-winning replacement. A refused record changes nothing (Python
            // ON CONFLICT WHERE not matching) and must not be emitted.
            if !existing.contains(after) then
              overlayManaged += (conversation -> after)
              managedOrder = touch(managedOrder, conversation)
          case _ => ()

        // 3. Markers: a state-failed node without a marker copies the state clock (Python:
        //    props["_failed"] = props["state"]) — for EVERY node event, before clock merging.
        fields.get(FieldKey.State) match
          case Some(clock) if clock.value == FieldValue.Text(RunState.Failed.wire) && !fields.contains(FieldKey.FailedMarker) =>
            fields += (FieldKey.FailedMarker -> clock)
          case _ => ()

        // 4. Field-clock candidates, then the winning-clock merge.
        val entries = clockEntries(e)
        entries.foreach: (key, t, clockKey, value) =>
          fields.get(key) match
            case None =>
              fields += (key -> FieldClock(t, clockKey, value))
            case Some(c) if ClockOrder.beats(t, clockKey, c.t, c.clockKey) =>
              fields += (key -> FieldClock(t, clockKey, value))
            case _ => ()

        overlayNodes += (e.node -> NodeRecord(born, fields))
        nodeOrder = touch(nodeOrder, e.node)
        ()

    /**
     * Candidate (FieldKey, t, clockKey, value) entries for one event. Coordination replaces
     * the whole clock set under the "z:" key; `used` is skipped when `input` is present
     * (Python skip rule); outcome/turn contribute the internal markers as candidates.
     */
    private def clockEntries(e: IngestEvent): List[(FieldKey, Double, String, FieldValue)] =
      e.data match
        case EventData.Coordination(operation, _, phase) =>
          val activity =
            if operation == CoordOperation.Wait && phase == CoordPhase.InProgress then "subagent wait"
            else if operation == CoordOperation.Wait then "thinking"
            else "tool"
          val zKey = "z:" + e.id.value
          List(
            (FieldKey.Activity, e.t, zKey, FieldValue.Text(activity)),
            (FieldKey.Progress, e.t, zKey, FieldValue.Amount(e.t)))
        case EventData.Fields(f, _) =>
          var entries = List.empty[(FieldKey, Double, String, FieldValue)]
          def add(key: FieldKey, value: FieldValue): Unit =
            entries :+= (key, e.t, e.id.value, value)
          f.parent.foreach(p => add(FieldKey.Parent, FieldValue.NodeRef(p)))
          f.conversation.foreach(c => add(FieldKey.Conversation, FieldValue.Text(c)))
          f.archived.foreach(a => add(FieldKey.Archived, FieldValue.Flag(a)))
          f.state.foreach(s => add(FieldKey.State, FieldValue.Text(s.wire)))
          f.activity.foreach(a => add(FieldKey.Activity, FieldValue.Text(a.wire)))
          f.profile.foreach(v => add(FieldKey.Profile, FieldValue.Text(v)))
          f.assignment.foreach(v => add(FieldKey.Assignment, FieldValue.Text(v)))
          f.input.foreach(v => add(FieldKey.Input, FieldValue.Amount(v)))
          f.output.foreach(v => add(FieldKey.Output, FieldValue.Amount(v)))
          f.capacity.foreach(v => add(FieldKey.Capacity, FieldValue.Amount(v)))
          f.progress.foreach(v => add(FieldKey.Progress, FieldValue.Amount(v)))
          f.contact.foreach(v => add(FieldKey.Contact, FieldValue.Amount(v)))
          f.readSeconds.foreach(v => add(FieldKey.ReadSeconds, FieldValue.Amount(v)))
          f.tokensPerSecond.foreach(v => add(FieldKey.TokensPerSecond, FieldValue.Amount(v)))
          // Python: `if k == "used" and "input" in d: continue`
          if f.used.isDefined && f.input.isEmpty then
            add(FieldKey.Used, FieldValue.Amount(f.used.get))
          f.metadata.foreach:
            case (MetadataField.Model, v) => add(FieldKey.Model, FieldValue.Text(v))
            case (MetadataField.Workspace, v) => add(FieldKey.Workspace, FieldValue.Text(v))
            case (MetadataField.Branch, v) => add(FieldKey.Branch, FieldValue.Text(v))
            case (MetadataField.Worktree, v) => add(FieldKey.Worktree, FieldValue.Text(v))
            case (MetadataField.Revision, v) => add(FieldKey.Revision, FieldValue.Text(v))
            case (MetadataField.GitObservedAt, v) => add(FieldKey.GitObservedAt, FieldValue.Text(v))
            case (MetadataField.Summary, v) => add(FieldKey.Summary, FieldValue.Text(v))
          if e.kind == EventKind.Outcome && f.state.contains(RunState.Failed) then
            add(FieldKey.FailedMarker, FieldValue.Flag(true))
          if e.kind == EventKind.Turn && f.state.contains(RunState.Running) then
            add(FieldKey.TurnMarker, FieldValue.Flag(true))
          entries
        case _ => Nil

    def result: IngestResult =
      IngestResult(
        insertedEvents = inserted.toList,
        enrichedEvents = enriched.toList,
        changedNodes = nodeOrder.toList.map((n: NodeId) =>
          val record = overlayNodes(n)
          NodeChange(n, record.born, record)),
        changedManaged = managedOrder.toList.map((c: ConversationId) =>
          ManagedChange(c, overlayManaged(c))),
        touchedEventIds = eventOrder.toList,
        touchedNodeIds = nodeOrder.toList,
        touchedConversationIds = managedOrder.toList)
