package darkforest.core.ingest

import darkforest.core.{ConversationId, NodeId}

/**
 * Shared test fixtures for the M3 ingest specs (contract §8). Synthetic IDs/nodes only —
 * no real data. `StubReads` is a minimal `IngestReads` backed by plain maps; it counts lookups
 * so the bounded-indexed-access guarantee can be asserted, and `apply(result)` materialises a
 * successful result for consecutive-batch tests.
 */
final class StubReads extends IngestReads:
  var events = Map.empty[EventId, IngestEvent]
  var nodes = Map.empty[NodeId, NodeRecord]
  var managedRows = Map.empty[ConversationId, ManagedRecord]
  var eventLookups = 0
  var nodeLookups = 0
  var managedLookups = 0
  /** Every result this stub has materialised, in order (for compact multi-run tests). */
  var appliedHistory = Vector.empty[IngestResult]

  def event(id: EventId): Option[IngestEvent] =
    eventLookups += 1
    events.get(id)

  def node(node: NodeId): Option[NodeRecord] =
    nodeLookups += 1
    nodes.get(node)

  def managed(conversation: ConversationId): Option[ManagedRecord] =
    managedLookups += 1
    managedRows.get(conversation)

  /** Persist an accepted result (what the store transaction would do). */
  def apply(result: IngestResult): StubReads =
    appliedHistory :+= result
    result.insertedEvents.foreach(e => events += (e.id -> e))
    result.enrichedEvents.foreach(en => events += (en.id -> en.merged))
    result.changedNodes.foreach(nc => nodes += (nc.node -> nc.record))
    result.changedManaged.foreach(mc => managedRows += (mc.conversation -> mc.record))
    this

  /** The most recent materialised result. */
  def lastResult: IngestResult = appliedHistory.last

object Fixtures:
  def cid(n: Int): String = f"00000000-0000-0000-0000-${n}%012d"
  def canvasNode(n: Int = 1): NodeId = NodeId("canvas:" + cid(n))
  def conversation(n: Int = 1): ConversationId = ConversationId(cid(n))
  def sessionNode(name: String): NodeId = NodeId("session:" + name)
  def digest(c: Char): String = List.fill(64)(c).mkString

  def ev(
      id: String,
      node: NodeId,
      t: Double,
      kind: EventKind,
      data: EventData,
      source: Option[SourceRef] = None,
      transcript: Option[Transcript] = None): IngestEvent =
    IngestEvent(EventId(id), node, t, kind, data, source, transcript)

  def callSource(key: String): SourceRef =
    SourceRef.Call(CallScope.Tool, key, None)

  def nodeRecord(
      born: Double,
      parent: Option[(NodeId, Double, String)] = None,
      rest: (FieldKey, FieldClock)*): NodeRecord =
    NodeRecord(
      born,
      parent.map(p => FieldKey.Parent -> FieldClock(p._2, p._3, FieldValue.NodeRef(p._1))).toMap ++ rest.toMap)
