package darkforest.core.ingest

/**
 * Replay merge, clock ordering and managed-record precedence — the exact semantics of
 * `darkforest/events/event_replay.py::merge_replay`, the `[t, key]` list comparison in
 * `darkforest/web/ingestion.py` and the `managed` ON CONFLICT clause in
 * `darkforest/web/management.py::record_action`. Pure functions; contract §4.1/§4.4/§4.5.
 */

/** Why a duplicate event could not be merged (contract §4.1). */
enum ReplayFailure:
  case Conflict      // Python: "conflicting replay"
  case SourceConflict // Python: "conflicting source"

/**
 * Clock/tie ordering (Python `[t, key] > props[k][:2]`).
 *
 * Time compares numerically first (Python int/float equality: 1 == 1.0). On an exact time tie
 * the key decides by **Unicode code-point** order — Python string comparison is by code point,
 * while Java/Scala.js `String.compareTo` is by UTF-16 units and diverges for astral characters
 * (e.g. U+FFFF vs U+10000), so this is implemented explicitly (contract §4.5/§7.3).
 */
object ClockOrder:

  /** Lexicographic string comparison by code point (Python `str` ordering). */
  def compareKeys(a: String, b: String): Int =
    var i = 0
    var j = 0
    while i < a.length && j < b.length do
      val ca = a.codePointAt(i)
      val cb = b.codePointAt(j)
      if ca != cb then return if ca < cb then -1 else 1
      i += (if ca > 0xFFFF then 2 else 1)
      j += (if cb > 0xFFFF then 2 else 1)
    val left = a.length - i
    val right = b.length - j
    if left == 0 && right == 0 then 0
    else if left == 0 then -1
    else 1

  /** True when `(t, key)` strictly beats `(prevT, prevKey)`. */
  def beats(t: Double, key: String, prevT: Double, prevKey: String): Boolean =
    if t != prevT then t > prevT
    else compareKeys(key, prevKey) > 0

/** Outcome of merging an incoming replay into the stored record. */
final case class MergeOutcome(
    merged: IngestEvent,
    labelsChanged: Boolean,
    sourceChanged: Boolean,
    transcriptChanged: Boolean)

object Replay:

  /** Data payload equality ignoring first-seen-wins history labels (Python non-HISTORY_DETAILS). */
  def samePayload(a: EventData, b: EventData): Boolean = (a, b) match
    case (EventData.Step(s1, _), EventData.Step(s2, _)) => s1 == s2
    case (EventData.WaitTiming(c1, r1, s1, t1), EventData.WaitTiming(c2, r2, s2, t2)) =>
      c1 == c2 && r1 == r2 && s1 == s2 && t1 == t2
    case (EventData.Coordination(o1, t1, p1), EventData.Coordination(o2, t2, p2)) =>
      o1 == o2 && t1 == t2 && p1 == p2
    case (EventData.ToolDiagnostic(i1, n1, r1, e1), EventData.ToolDiagnostic(i2, n2, r2, e2)) =>
      i1 == i2 && n1 == n2 && r1 == r2 && e1 == e2
    case (EventData.DiagnosticFailureOnly(x1), EventData.DiagnosticFailureOnly(x2)) => x1 == x2
    case (EventData.DiagnosticDetail(c1, r1, o1, x1), EventData.DiagnosticDetail(c2, r2, o2, x2)) =>
      c1 == c2 && r1 == r2 && o1 == o2 && x1 == x2
    case (EventData.Fields(f1, _), EventData.Fields(f2, _)) => f1 == f2
    case _ => false

  private def labelsOf(data: EventData): HistoryLabels = data match
    case EventData.Step(_, labels) => labels
    case EventData.Fields(_, labels) => labels
    case _ => HistoryLabels.empty

  private def withLabels(data: EventData, labels: HistoryLabels): EventData = data match
    case EventData.Step(step, _) => EventData.Step(step, labels)
    case EventData.Fields(fields, _) => EventData.Fields(fields, labels)
    case other => other

  private def mergeTranscript(
      stored: Option[Transcript],
      incoming: Option[Transcript]): (Option[Transcript], Boolean) =
    incoming match
      case None => (stored, false)
      case Some(next) =>
        stored match
          case None => (Some(next), true)
          case Some(old) =>
            // Fill only the empty-input case with a matching call key; otherwise first-seen wins.
            if old.callKey == next.callKey && old.input.isEmpty && next.input.nonEmpty then
              (Some(next), true)
            else (stored, false)

  /**
   * Merge an incoming replay of a known event (Python `merge_replay`). Immutable fields
   * (id/node/t/kind) and the non-label payload must match; labels are first-seen-wins; a
   * missing source is filled; a differing source conflicts; transcripts follow the fill rule.
   */
  def merge(stored: IngestEvent, incoming: IngestEvent): Either[ReplayFailure, MergeOutcome] =
    if stored.id != incoming.id || stored.node != incoming.node ||
        stored.t != incoming.t || stored.kind != incoming.kind ||
        !samePayload(stored.data, incoming.data) then
      Left(ReplayFailure.Conflict)
    else
      val storedLabels = labelsOf(stored.data)
      val incomingLabels = labelsOf(incoming.data)
      // {**new_data, **old_data}: the stored label wins; incoming fills only missing labels.
      val mergedLabels = HistoryLabels(
        storedLabels.activitySummary.orElse(incomingLabels.activitySummary),
        storedLabels.toolLabel.orElse(incomingLabels.toolLabel))
      val labelsChanged = mergedLabels != storedLabels

      val source: Either[ReplayFailure, (Option[SourceRef], Boolean)] = incoming.source match
        case None => Right((stored.source, false))
        case Some(next) =>
          stored.source match
            case Some(old) if old != next => Left(ReplayFailure.SourceConflict)
            case _ => Right((Some(next), stored.source.isEmpty))

      val (mergedTranscript, transcriptChanged) = mergeTranscript(stored.transcript, incoming.transcript)

      source.map { (mergedSource, sourceChanged) =>
        MergeOutcome(
          merged = stored.copy(
            data = withLabels(stored.data, mergedLabels),
            source = mergedSource,
            transcript = mergedTranscript),
          labelsChanged = labelsChanged,
          sourceChanged = sourceChanged,
          transcriptChanged = transcriptChanged)
      }

/**
 * Managed (archive) record precedence — the exact `record_action` ON CONFLICT clause.
 * Ingest events always carry `eventId`; `eventId == None` marks a confirmed LOCAL management
 * action (produced by the separately-assigned management path) which wins exact time ties.
 * A `Delete` record is a terminal tombstone and is never overwritten by ingest.
 */
object ManagedPrecedence:

  /** True when `incoming` replaces `existing` (Python SQL WHERE clause, ported exactly). */
  def applies(existing: ManagedRecord, incoming: ManagedRecord): Boolean =
    if existing.action == ManagedAction.Delete then false
    else if incoming.action == ManagedAction.Delete then true
    else if incoming.changed > existing.changed then true
    else if incoming.changed == existing.changed then
      incoming.eventId match
        case None => true
        case Some(id) =>
          existing.eventId match
            case None => false // a native event can never beat a local record on a tie
            case Some(prev) => ClockOrder.compareKeys(id.value, prev.value) > 0
    else false

  /** Final record for `incoming` given the current state (None = no record yet). */
  def recordAfter(
      existing: Option[ManagedRecord],
      incoming: ManagedRecord): ManagedRecord =
    existing match
      case None => incoming
      case Some(m) if applies(m, incoming) => incoming
      case Some(m) => m
