package darkforest.core.ingest

/**
 * Phase-1 validation for the RunIngest batch (contract §3): the full event set is checked
 * BEFORE anything is applied. Mirrors `darkforest/web/ingestion.py::validate`,
 * `darkforest/events/source.py` and the exact bounded vocabularies in the `darkforest/events`
 * package.
 *
 * Fail-closed notes (contract §7): lengths count CODE POINTS (Python `len` parity); booleans
 * are never numbers; unknown enum members are unrepresentable (wire rejects them); reason codes
 * are closed and never carry event content.
 */

/** Closed validation failure codes. Never event content. */
enum InvalidReason:
  case IdLength
  case NodeShape
  case TimeRange
  case LabelLength
  case LabelKind
  case StepShape
  case WaitTimingShape
  case CoordinationShape
  case ToolDiagnosticShape
  case DiagnosticShape
  case ParentShape
  case ConversationShape
  case ArchivedShape
  case MetadataLength
  case StringLength
  case NumericRange
  case SourceShape
  case TranscriptShape
  case TranscriptNodeShape
  case SourceEventIdShape
  case DataKindMismatch

object Validate:

  // ------------------------------------------------------------ character helpers

  /** Python `len(str)` counts code points; Java/JS String.length counts UTF-16 units.
   *  Advances by the full code-point width (2 for supplementary planes); `codePointAt` on a
   *  lone surrogate returns the surrogate value itself (counted as one, Python parity).
   *  Pure JVM+JS constructs only. */
  def codePointLength(value: String): Int =
    var count = 0
    var i = 0
    while i < value.length do
      count += 1
      i += (if value.codePointAt(i) > 0xFFFF then 2 else 1)
    count

  private def isLowerHex(c: Char): Boolean =
    (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')

  private def isAsciiLetter(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')

  private def isAsciiDigit(c: Char): Boolean = c >= '0' && c <= '9'

  /** `[a-f0-9]{64}` (DIGEST in source.py / ingestion.py). */
  def isDigest(value: String): Boolean =
    value.length == 64 && value.forall(isLowerHex)

  /** `[A-Za-z0-9_-]{1,128}` (SOURCE_ID in source.py). */
  def isSourceId(value: String): Boolean =
    val n = value.length
    n >= 1 && n <= 128 && value.forall(c =>
      isAsciiLetter(c) || isAsciiDigit(c) || c == '_' || c == '-')

  /** Canonical lowercase `str(UUID(v)) == v` shape: 8-4-4-4-12 lowercase hex with hyphens at
   *  positions 8, 13, 18 and 23; hex groups at 0-7, 9-12, 14-17, 19-22 and 24-35. */
  def isCanonicalUuid(value: String): Boolean =
    value.length == 36 &&
      value.charAt(8) == '-' && value.charAt(13) == '-' &&
      value.charAt(18) == '-' && value.charAt(23) == '-' &&
      (0 until 8).forall(i => isLowerHex(value.charAt(i))) &&
      (9 until 13).forall(i => isLowerHex(value.charAt(i))) &&
      (14 until 18).forall(i => isLowerHex(value.charAt(i))) &&
      (19 until 23).forall(i => isLowerHex(value.charAt(i))) &&
      (24 until 36).forall(i => isLowerHex(value.charAt(i)))

  /** `(canvas|session|agent):[a-zA-Z0-9._:-]{1,180}` fullmatch (NODE_ID). */
  def isNodeShape(value: String): Boolean =
    List("canvas:", "session:", "agent:").exists { prefix =>
      if !value.startsWith(prefix) then false
      else
        val rest = value.substring(prefix.length)
        rest.length >= 1 && rest.length <= 180 &&
          rest.forall(c =>
            isAsciiLetter(c) || isAsciiDigit(c) || c == '.' || c == '_' || c == ':' || c == '-')
    }

  /** `[a-zA-Z0-9/., _:–-]{1,1040}` fullmatch (coordination target; includes U+2013). */
  def isCoordinationTarget(value: String): Boolean =
    val n = codePointLength(value)
    n >= 1 && n <= 1040 && value.forall { c =>
      isAsciiLetter(c) || isAsciiDigit(c) ||
        c == '/' || c == '.' || c == ',' || c == ' ' || c == '_' || c == ':' ||
        c == '\u2013' || c == '-'
    }

  /** `[a-z_]{1,32}` fullmatch (transcript finding label). */
  def isFindingLabel(value: String): Boolean =
    value.length >= 1 && value.length <= 32 &&
      value.forall(c => (c >= 'a' && c <= 'z') || c == '_')

  private def isFiniteNonNegative(value: Double): Boolean =
    !value.isNaN && !value.isInfinite && value >= 0.0

  private def labelsOf(data: EventData): HistoryLabels = data match
    case EventData.Step(_, labels) => labels
    case EventData.Fields(_, labels) => labels
    case _ => HistoryLabels.empty

  /** Kinds that may carry history labels (`ingestion.py`: activity, step, turn, tool error). */
  private def labelKindAllowed(kind: EventKind): Boolean =
    kind == EventKind.Activity || kind == EventKind.Step ||
      kind == EventKind.Turn || kind == EventKind.ToolError

  private def validLabel(labels: HistoryLabels): Boolean =
    labels.activitySummary.forall(s =>
        val n = codePointLength(s); n >= 1 && n <= 240) &&
      labels.toolLabel.forall(s =>
        val n = codePointLength(s); n >= 1 && n <= 240)

  // ------------------------------------------------------------ per-kind data checks

  private def checkWaitTiming(d: EventData.WaitTiming): Boolean =
    isDigest(d.call) && isDigest(d.related) &&
      d.timeoutMs.forall(ms => d.start && ms >= 0L && ms <= 9007199254740991L)

  private def checkToolDiagnostic(d: EventData.ToolDiagnostic): Boolean =
    isDigest(d.toolEventId) &&
      ToolNames.all.contains(d.toolName) &&
      d.toolReason.forall(ToolReasons.all.contains) &&
      d.exitCode.forall(code => code >= -255 && code <= 255)

  private def checkDiagnostic(e: IngestEvent): Boolean = e.data match
    case EventData.DiagnosticFailureOnly(reason) =>
      (e.node.value.startsWith("canvas:") || e.node.value.startsWith("session:")) &&
        FailureCode.bareReasons.contains(reason)
    case EventData.DiagnosticDetail(code, reason, outcomeId, resetAt) =>
      reason == code.text && isDigest(outcomeId) &&
        resetAt.forall(x => !x.isNaN && !x.isInfinite && x > 0.0 && x < 253402300800.0)
    case _ => false

  private def checkFields(e: IngestEvent, d: FieldsData): Option[InvalidReason] =
    val node = e.node.value
    val parentBad = d.parent.exists(parent =>
      !isNodeShape(parent.value) || parent.value == node)
    val conversationBad = d.conversation.exists(cid =>
      !node.startsWith("canvas:") || !isCanonicalUuid(cid) || node != "canvas:" + cid)
    val archivedBad = d.archived.isDefined &&
      (e.kind != EventKind.Metadata || !node.startsWith("canvas:"))
    val metadataBad = d.metadata.exists((_, value) =>
      val n = codePointLength(value); n < 1 || n > 4096)
    val stringBad = List(d.profile, d.assignment).flatten.exists(
      value => codePointLength(value) > 500)
    val numerics = List(d.input, d.output, d.used, d.capacity, d.progress,
      d.contact, d.readSeconds, d.tokensPerSecond).flatten
    val numericBad = !numerics.forall(isFiniteNonNegative)
    if parentBad then Some(InvalidReason.ParentShape)
    else if conversationBad then Some(InvalidReason.ConversationShape)
    else if archivedBad then Some(InvalidReason.ArchivedShape)
    else if metadataBad then Some(InvalidReason.MetadataLength)
    else if stringBad then Some(InvalidReason.StringLength)
    else if numericBad then Some(InvalidReason.NumericRange)
    else None

  private def checkTranscript(e: IngestEvent): Boolean =
    e.transcript.forall { t =>
      e.kind == EventKind.ToolError &&
        (e.node.value.startsWith("session:") || e.node.value.startsWith("agent:")) &&
        isDigest(t.callKey) &&
        codePointLength(t.tool) <= 100 &&
        codePointLength(t.input) <= 1800 &&
        codePointLength(t.output) <= 1800 &&
        t.findings.length <= 32 &&
        t.findings.forall(f => isFindingLabel(f.label))
    }

  private def checkSource(e: IngestEvent): Option[InvalidReason] =
    e.source match
      case None => None
      case Some(SourceRef.Canvas(eventId, inputEventId, outputEventId, callKey, conversationId)) =>
        val node = e.node.value
        // Python enters the conversation branch only when the conversation_id KEY is present,
        // and that branch requires it; a Canvas ref without it matches neither wire shape.
        if conversationId.isEmpty then Some(InvalidReason.SourceShape)
        else if !isSourceId(eventId) || !inputEventId.forall(isSourceId) ||
            !outputEventId.forall(isSourceId) then Some(InvalidReason.SourceEventIdShape)
        else if !callKey.forall(isDigest) ||
            !conversationId.forall(isCanonicalUuid) ||
            !conversationId.forall(cid => !node.startsWith("canvas:") || node == "canvas:" + cid)
        then Some(InvalidReason.SourceShape)
        else None
      case Some(SourceRef.Call(_, callKey, helperKey)) =>
        if e.node.value.startsWith("canvas:") || !isDigest(callKey) ||
            !helperKey.forall(isDigest) then Some(InvalidReason.SourceShape)
        else None

  /** The event kind must match the data shape (Python rejects mismatched per-kind data). */
  private def kindDataConsistent(e: IngestEvent): Boolean = e.data match
    case EventData.Step(_, _) => e.kind == EventKind.Step
    case _: EventData.WaitTiming => e.kind == EventKind.WaitTiming
    case _: EventData.Coordination => e.kind == EventKind.Coordination
    case _: EventData.ToolDiagnostic => e.kind == EventKind.ToolDiagnostic
    case _: EventData.DiagnosticFailureOnly | _: EventData.DiagnosticDetail =>
      e.kind == EventKind.Diagnostic
    case _: EventData.Fields =>
      e.kind == EventKind.Create || e.kind == EventKind.Turn ||
        e.kind == EventKind.Outcome || e.kind == EventKind.Activity ||
        e.kind == EventKind.Heartbeat || e.kind == EventKind.Usage ||
        e.kind == EventKind.ToolError || e.kind == EventKind.Link ||
        e.kind == EventKind.Metadata

  // ------------------------------------------------------------ entry point

  /** `None` when the event passes every §3 constraint; otherwise the first failing code. */
  def event(e: IngestEvent): Option[InvalidReason] =
    val idLen = codePointLength(e.id.value)
    if idLen < 1 || idLen > 256 then Some(InvalidReason.IdLength)
    else if !isNodeShape(e.node.value) then Some(InvalidReason.NodeShape)
    else if e.t.isNaN || e.t.isInfinite || e.t <= 0.0 then Some(InvalidReason.TimeRange)
    else if !kindDataConsistent(e) then Some(InvalidReason.DataKindMismatch)
    else if !labelKindAllowed(e.kind) && HistoryLabels.isPresent(labelsOf(e.data)) then
      Some(InvalidReason.LabelKind)
    else if !validLabel(labelsOf(e.data)) then Some(InvalidReason.LabelLength)
    else
      val shape: Option[InvalidReason] = e.data match
        case EventData.Step(_, _) =>
          if e.source.isEmpty then Some(InvalidReason.StepShape) else None
        case d: EventData.WaitTiming =>
          if checkWaitTiming(d) then None else Some(InvalidReason.WaitTimingShape)
        case EventData.Coordination(_, target, _) =>
          if isCoordinationTarget(target) then None else Some(InvalidReason.CoordinationShape)
        case d: EventData.ToolDiagnostic =>
          if checkToolDiagnostic(d) then None else Some(InvalidReason.ToolDiagnosticShape)
        case _: EventData.DiagnosticFailureOnly | _: EventData.DiagnosticDetail =>
          if checkDiagnostic(e) then None else Some(InvalidReason.DiagnosticShape)
        case EventData.Fields(fields, _) =>
          checkFields(e, fields)
      if shape.isDefined then shape
      else if !checkTranscript(e) then
        // Node/kind gating failures report TranscriptNodeShape; bounded-evidence failures
        // report TranscriptShape (a ToolError on a session/agent node with bad evidence).
        val nodeKindOk = e.kind == EventKind.ToolError &&
          (e.node.value.startsWith("session:") || e.node.value.startsWith("agent:"))
        Some(if nodeKindOk then InvalidReason.TranscriptShape else InvalidReason.TranscriptNodeShape)
      else checkSource(e)
