package darkforest.core.ingest

import darkforest.core.{ConversationId, ForestId, NodeId}

/**
 * Internal storage API for the M3 ingest domain — to be implemented identically by BOTH the
 * memory and PostgreSQL interpreters (contract §6; interpreter work is scheduled separately,
 * after review). These methods are NOT public endpoints: the HTTP `POST /ingest` path lives in
 * the server, which parses, authenticates and bounds the batch before calling [[accept]].
 *
 * Scope rules (fail-closed):
 *  - every operation is scoped to exactly one `forestId`; a request that would cross forests,
 *    or a scope the store cannot service, MUST return [[IngestError.UnavailableScope]] from
 *    `accept` (and `None` from the read hooks) rather than partial or foreign data;
 *  - managed keys are conversation UUIDs WITHOUT the `canvas:` node prefix: the managed
 *    conversation for node `canvas:<uuid>` is `<uuid>` (the reducer uses `node.drop(7)`);
 *  - `ingestEvent`/`ingestNode`/`ingestManaged` are the verified single-key read hooks the
 *    reducer's [[IngestReads]] callbacks delegate to; they never dump a forest, an event log or
 *    a node table.
 */
trait IngestStore:

  /** Validate + apply one 1..500-event batch atomically; `Left` => persist nothing. */
  def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult]

  /** One stored event row by ID (None when new or out of scope). */
  def ingestEvent(forestId: ForestId, id: EventId): Option[IngestEvent]

  /** One node row (birth + field clocks) by ID (None when new or out of scope). */
  def ingestNode(forestId: ForestId, node: NodeId): Option[NodeRecord]

  /** One managed record by conversation UUID (sans `canvas:` prefix; None when absent). */
  def ingestManaged(forestId: ForestId, conversation: ConversationId): Option[ManagedRecord]
