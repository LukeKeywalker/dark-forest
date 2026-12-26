package darkforest.wire.ingest

import darkforest.core.NodeId
import darkforest.core.ingest.CallScope
import darkforest.core.ingest.CoordOperation
import darkforest.core.ingest.CoordPhase
import darkforest.core.ingest.EventData
import darkforest.core.ingest.EventId
import darkforest.core.ingest.EventKind
import darkforest.core.ingest.FailureCode
import darkforest.core.ingest.FieldClock
import darkforest.core.ingest.FieldKey
import darkforest.core.ingest.FieldValue
import darkforest.core.ingest.FieldsData
import darkforest.core.ingest.HistoryLabels
import darkforest.core.ingest.IngestEvent
import darkforest.core.ingest.MetadataField
import darkforest.core.ingest.NodeRecord
import darkforest.core.ingest.RunActivity
import darkforest.core.ingest.RunIngest
import darkforest.core.ingest.RunState
import darkforest.core.ingest.SourceRef
import darkforest.core.ingest.StepKind
import darkforest.core.ingest.Transcript
import darkforest.core.ingest.TranscriptFinding
import darkforest.core.ingest.TranscriptWhere
import darkforest.core.ingest.Validate
import StrictJson.JValue
import StrictJson.JValue.*

/**
 * The M3 producer ingest JSON boundary (contract: `server/m3-ingest.md`). Cross-built JVM + JS:
 * the pinned ujson 3.3.1 API for encoding, the strict [[StrictJson]] parser for decoding, the
 * shared core model (`darkforest.core.ingest`) as the value representation, and
 * [[darkforest.core.ingest.Validate]] as the final semantic gate. No Java serialization, no
 * reflection, no platform types.
 *
 * Decode produces `Left(closedCode)` — fixed constants (plus `invalidEvent:<ClosedReason>`) —
 * never producer-supplied text, so codes are safe for logs and HTTP bodies. Decode never
 * throws. Encode emits the canonical Python-parity producer/stored shape (contract §3.5): every
 * object's keys sorted by code point, optional parts only when present, numbers via the pinned
 * ujson renderer (integral doubles render in integer form; fractional doubles via ujson's
 * deterministic shortest round-trippable rendering — byte-identical JVM/JS; value-level
 * round-trip holds on every platform).
 *
 * Wire vocabularies are mapped by EXPLICIT name-based tables (never via toString/ordinals):
 * the 14 kinds, step kinds, coordination operation/phase, call scope, transcript finding
 * `where`, failure codes (snake_case REASONS keys), metadata fields and the 24 internal node
 * field keys. Unknown members are unrepresentable and rejected (`unknownEnum`).
 */
object ProducerJson:

  // ------------------------------------------------------------------ public API

  /** Decode a producer batch: a JSON ARRAY of 1..500 event objects (contract §3). */
  def decodeBatch(text: String): Either[String, List[IngestEvent]] =
    StrictJson.parse(text).flatMap { jv =>
      jv match
        case JArr(items) =>
          if items.isEmpty then Left("emptyBatch")
          else if items.length > RunIngest.MaxBatchSize then Left("oversizedBatch")
          else
            items.foldRight(Right(Vector.empty[IngestEvent]): Either[String, Vector[IngestEvent]]) {
              (item, acc) =>
                for
                  a <- acc
                  e <- decodeEventValue(item)
                yield e +: a
            }.map(_.toList)
        case _ => Left("notAnArray")
    }

  /** Decode ONE event object with the same strictness as batch items. */
  def decodeEvent(text: String): Either[String, IngestEvent] =
    StrictJson.parse(text).flatMap { jv =>
      jv match
        case _: JObj => decodeEventValue(jv)
        case _ => Left("notAnObject")
    }

  /**
   * Encode ONE event in the canonical producer/stored shape. Throws IllegalArgumentException
   * (content-free message) ONLY for model values the wire cannot represent (non-finite,
   * or integral beyond ±2^53-1); such values are also rejected by decode.
   */
  def encodeEvent(event: IngestEvent): String = eventJson(event).render()

  /** Additive convenience: the batch transport shape (JSON array of encoded events). */
  def encodeBatch(events: List[IngestEvent]): String =
    ujson.Arr(events.map(eventJson)*).render()

  /** Encode a canonical internal node record for storage (contract §4): `{born, fields:{...}}`
   *  — field pairs nest under `fields` (the decode side requires that exact shape). */
  def encodeNode(node: NodeRecord): String =
    val fieldPairs = node.fields.toSeq.map((key, clock) => fieldKeyWire(key) -> encodeClock(clock))
    sortedPairs(Seq(
      "born" -> num(node.born),
      "fields" -> sortedPairs(fieldPairs))).render()

  /** Decode a node record; malformed storage values are REJECTED, never masked (contract §4.3). */
  def decodeNode(text: String): Either[String, NodeRecord] =
    StrictJson.parse(text).flatMap { jv =>
      jv match
        case _: JObj =>
          entriesOf(jv).flatMap { fields =>
            requireExactKeys(fields, Set("born", "fields")) flatMap { _ =>
              for
                born <- number(fields, "born")
                _ <- positive(born)
                fieldsJson <- nestedEntries(fields, "fields")
                clocks <- decodeFieldClocks(fieldsJson)
              yield NodeRecord(born, clocks)
            }
          }
        case _ => Left("notAnObject")
    }

  // ------------------------------------------------------------------ closed wire vocabularies

  private def kindToWire(kind: EventKind): String = kind match
    case EventKind.Step => "step"
    case EventKind.Create => "create"
    case EventKind.Turn => "turn"
    case EventKind.Outcome => "outcome"
    case EventKind.Activity => "activity"
    case EventKind.Coordination => "coordination"
    case EventKind.WaitTiming => "wait timing"
    case EventKind.Heartbeat => "heartbeat"
    case EventKind.Usage => "usage"
    case EventKind.ToolError => "tool error"
    case EventKind.ToolDiagnostic => "tool diagnostic"
    case EventKind.Link => "link"
    case EventKind.Metadata => "metadata"
    case EventKind.Diagnostic => "diagnostic"

  private val KindFromWire: Map[String, EventKind] =
    EventKind.values.map(k => kindToWire(k) -> k).toMap

  private def stepToWire(kind: StepKind): String = kind match
    case StepKind.UserMessage => "user message"
    case StepKind.AgentResponse => "agent response"
    case StepKind.ToolAction => "tool action"
    case StepKind.ToolResult => "tool result"

  private val StepFromWire: Map[String, StepKind] =
    StepKind.values.map(k => stepToWire(k) -> k).toMap

  private def coordOpToWire(op: CoordOperation): String = op match
    case CoordOperation.Wait => "wait"
    case CoordOperation.Started => "started"
    case CoordOperation.Interacted => "interacted"

  private val CoordOpFromWire: Map[String, CoordOperation] =
    CoordOperation.values.map(k => coordOpToWire(k) -> k).toMap

  private def coordPhaseToWire(phase: CoordPhase): String = phase match
    case CoordPhase.InProgress => "in_progress"
    case CoordPhase.Completed => "completed"
    case CoordPhase.Failed => "failed"

  private val CoordPhaseFromWire: Map[String, CoordPhase] =
    CoordPhase.values.map(k => coordPhaseToWire(k) -> k).toMap

  private def callScopeToWire(scope: CallScope): String = scope match
    case CallScope.Tool => "tool"
    case CallScope.Helper => "helper"

  private val CallScopeFromWire: Map[String, CallScope] =
    CallScope.values.map(k => callScopeToWire(k) -> k).toMap

  private def whereToWire(where: TranscriptWhere): String = where match
    case TranscriptWhere.Input => "input"
    case TranscriptWhere.Output => "output"

  private val WhereFromWire: Map[String, TranscriptWhere] =
    TranscriptWhere.values.map(k => whereToWire(k) -> k).toMap

  /** Failure codes: explicit name-based table (the core enum carries `.text`, not a wire name). */
  private val FailureCodeToWire: Map[FailureCode, String] = Map(
    FailureCode.FiveHourLimit -> "five_hour_limit",
    FailureCode.WeeklyLimit -> "weekly_limit",
    FailureCode.UsageLimit -> "usage_limit",
    FailureCode.RateLimit -> "rate_limit",
    FailureCode.Billing -> "billing",
    FailureCode.AccountOnHold -> "account_on_hold",
    FailureCode.Budget -> "budget",
    FailureCode.IterationLimit -> "iteration_limit",
    FailureCode.ContextLimit -> "context_limit",
    FailureCode.OutputLimit -> "output_limit",
    FailureCode.Timeout -> "timeout",
    FailureCode.StartupTimeout -> "startup_timeout",
    FailureCode.IdleTimeout -> "idle_timeout",
    FailureCode.Connection -> "connection",
    FailureCode.ConnectionError -> "connection_error",
    FailureCode.Auth -> "auth",
    FailureCode.Policy -> "policy",
    FailureCode.Config -> "config",
    FailureCode.Provider -> "provider",
    FailureCode.Transient -> "transient",
    FailureCode.Internal -> "internal",
    FailureCode.ProcessExit -> "process_exit",
    FailureCode.ProcessTerminated -> "process_terminated",
    FailureCode.PromptError -> "prompt_error",
    FailureCode.Unknown -> "unknown")

  private val FailureCodeFromWire: Map[String, FailureCode] = FailureCodeToWire.map(_.swap)

  private val MetadataToWire: Map[MetadataField, String] = Map(
    MetadataField.Model -> "model",
    MetadataField.Workspace -> "workspace",
    MetadataField.Branch -> "branch",
    MetadataField.Worktree -> "worktree",
    MetadataField.Revision -> "revision",
    MetadataField.GitObservedAt -> "git_observed_at",
    MetadataField.Summary -> "summary")

  private val MetadataFromWire: Map[String, MetadataField] = MetadataToWire.map(_.swap)

  /** The closed 24-name internal node field vocabulary (Python props names). */
  private val FieldKeyToWire: Map[FieldKey, String] = Map(
    FieldKey.Parent -> "parent",
    FieldKey.Conversation -> "conversation",
    FieldKey.Archived -> "archived",
    FieldKey.State -> "state",
    FieldKey.Activity -> "activity",
    FieldKey.Contact -> "contact",
    FieldKey.Progress -> "progress",
    FieldKey.Input -> "input",
    FieldKey.Output -> "output",
    FieldKey.Used -> "used",
    FieldKey.Capacity -> "capacity",
    FieldKey.ReadSeconds -> "read_seconds",
    FieldKey.TokensPerSecond -> "tokens_per_second",
    FieldKey.Profile -> "profile",
    FieldKey.Assignment -> "assignment",
    FieldKey.Model -> "model",
    FieldKey.Workspace -> "workspace",
    FieldKey.Branch -> "branch",
    FieldKey.Worktree -> "worktree",
    FieldKey.Revision -> "revision",
    FieldKey.GitObservedAt -> "git_observed_at",
    FieldKey.Summary -> "summary",
    FieldKey.FailedMarker -> "_failed",
    FieldKey.TurnMarker -> "_turn")

  private val FieldKeyFromWire: Map[String, FieldKey] = FieldKeyToWire.map(_.swap)

  private def fieldKeyWire(key: FieldKey): String =
    FieldKeyToWire.getOrElse(key,
      throw new IllegalArgumentException("unknown field key in ingest encode"))

  // ------------------------------------------------------------------ closed key sets

  private val EventKeys: Set[String] = Set("id", "node", "t", "kind", "data")
  private val EventExtraKeys: Set[String] = Set("source_ref", "transcript")
  private val LabelKeys: Set[String] = Set("activity_summary", "tool_label")
  private val DataFieldKeys: Set[String] = Set(
    "parent", "conversation", "archived", "state", "activity", "contact", "progress",
    "input", "output", "used", "capacity", "read_seconds", "tokens_per_second",
    "profile", "assignment", "model", "workspace", "branch", "worktree", "revision",
    "git_observed_at", "summary")

  /** Kinds whose `Fields` data may additionally carry history labels (Python strips labels for
   *  step/activity/turn/tool error; step has its own exact shape). */
  private val LabelFieldsKinds: Set[EventKind] =
    Set(EventKind.Activity, EventKind.Turn, EventKind.ToolError)

  // ------------------------------------------------------------------ decode helpers

  private def entriesOf(jv: JValue): Either[String, Map[String, JValue]] = jv match
    case JObj(entries) => Right(entries.toMap)
    case _ => Left("notAnObject")

  private def nestedEntries(fields: Map[String, JValue], key: String): Either[String, Map[String, JValue]] =
    fields.get(key) match
      case None => Left("missingKey")
      case Some(jv) => entriesOf(jv)

  private def requireExactKeys(fields: Map[String, JValue], allowed: Set[String]): Either[String, Unit] =
    val missing = allowed -- fields.keySet
    val unexpected = fields.keySet -- allowed
    if missing.nonEmpty then Left("missingKey")
    else if unexpected.nonEmpty then Left("unexpectedKey")
    else Right(())

  private def requireSubsetKeys(fields: Map[String, JValue], allowed: Set[String]): Either[String, Unit] =
    if fields.keySet.subsetOf(allowed) then Right(()) else Left("unexpectedKey")

  private def requireSupersetKeys(fields: Map[String, JValue], required: Set[String]): Either[String, Unit] =
    if required.forall(fields.keySet.contains) then Right(()) else Left("missingKey")

  private def str(fields: Map[String, JValue], key: String): Either[String, String] =
    fields.get(key) match
      case Some(JStr(s)) => Right(s)
      case Some(_) => Left("badType")
      case None => Left("missingKey")

  private def optStr(fields: Map[String, JValue], key: String): Either[String, Option[String]] =
    fields.get(key) match
      case None => Right(None)
      case Some(JStr(s)) => Right(Some(s))
      case Some(_) => Left("badType")

  private def boolean(fields: Map[String, JValue], key: String): Either[String, Boolean] =
    fields.get(key) match
      case Some(JBool(b)) => Right(b)
      case Some(_) => Left("badType")
      case None => Left("missingKey")

  /** Numeric field: integer OR float literal; booleans/strings/objects are NEVER numbers. */
  private def number(fields: Map[String, JValue], key: String): Either[String, Double] =
    fields.get(key) match
      case Some(jv) => JValue.asDouble(jv) match
        case Some(d) => Right(d)
        case None => Left("badType")
      case None => Left("missingKey")

  private def optNumber(fields: Map[String, JValue], key: String): Either[String, Option[Double]] =
    fields.get(key) match
      case None => Right(None)
      case Some(jv) => JValue.asDouble(jv) match
        case Some(d) => Right(Some(d))
        case None => Left("badType")

  /** Integer-form field (Python `type(x) is int` parity): floats/strings/booleans rejected. */
  private def optInteger(fields: Map[String, JValue], key: String): Either[String, Option[Long]] =
    fields.get(key) match
      case None => Right(None)
      case Some(jv) => JValue.asLong(jv) match
        case Some(l) => Right(Some(l))
        case None => Left("badType")

  private def optBoolean(fields: Map[String, JValue], key: String): Either[String, Option[Boolean]] =
    fields.get(key) match
      case None => Right(None)
      case Some(JBool(b)) => Right(Some(b))
      case Some(_) => Left("badType")

  private def positive(d: Double): Either[String, Unit] =
    if d > 0.0 then Right(()) else Left("badNumber")

  private def labelsOf(data: Map[String, JValue]): Either[String, HistoryLabels] =
    for
      activitySummary <- optStr(data, "activity_summary")
      toolLabel <- optStr(data, "tool_label")
    yield HistoryLabels(activitySummary, toolLabel)

  // ------------------------------------------------------------------ decode: event

  private def decodeEventValue(jv: JValue): Either[String, IngestEvent] =
    jv match
      case JObj(entries) =>
        val fields = entries.toMap
        val missing = EventKeys -- fields.keySet
        val unexpected = fields.keySet -- EventKeys -- EventExtraKeys
        if missing.nonEmpty then Left("missingKey")
        else if unexpected.nonEmpty then Left("unexpectedKey")
        else
          val built = for
            id <- str(fields, "id")
            node <- str(fields, "node")
            t <- number(fields, "t")
            kind <- kindOf(fields)
            data <- dataOf(kind, fields)
            source <- sourceOf(fields)
            transcript <- transcriptOf(fields)
          yield IngestEvent(EventId(id), NodeId(node), t, kind, data, source, transcript)
          built.flatMap(e => Validate.event(e) match
            case Some(reason) => Left("invalidEvent:" + reason.toString)
            case None => Right(e))
      case _ => Left("notAnObject")

  private def kindOf(fields: Map[String, JValue]): Either[String, EventKind] =
    str(fields, "kind").flatMap(wire => KindFromWire.get(wire).toRight("unknownEnum"))

  private def dataOf(kind: EventKind, fields: Map[String, JValue]): Either[String, EventData] =
    nestedEntries(fields, "data").flatMap(data => kind match
      case EventKind.Step => stepData(data)
      case EventKind.WaitTiming => waitTimingData(data)
      case EventKind.Coordination => coordinationData(data)
      case EventKind.ToolDiagnostic => toolDiagnosticData(data)
      case EventKind.Diagnostic => diagnosticData(data)
      case _ => fieldsData(kind, data))

  private def stepData(data: Map[String, JValue]): Either[String, EventData.Step] =
    requireSubsetKeys(data, Set("step") ++ LabelKeys) flatMap { _ =>
      requireSupersetKeys(data, Set("step")) flatMap { _ =>
        for
          step <- str(data, "step")
          stepKind <- StepFromWire.get(step).toRight("unknownEnum")
          labels <- labelsOf(data)
        yield EventData.Step(stepKind, labels)
      }
    }

  private def waitTimingData(data: Map[String, JValue]): Either[String, EventData.WaitTiming] =
    requireSubsetKeys(data, Set("call", "related", "start", "timeout_ms")) flatMap { _ =>
      requireSupersetKeys(data, Set("call", "related", "start")) flatMap { _ =>
        for
          call <- str(data, "call")
          related <- str(data, "related")
          start <- boolean(data, "start")
          timeoutMs <- optInteger(data, "timeout_ms")
        yield EventData.WaitTiming(call, related, start, timeoutMs)
      }
    }

  private def coordinationData(data: Map[String, JValue]): Either[String, EventData.Coordination] =
    requireExactKeys(data, Set("operation", "target", "phase")) flatMap { _ =>
      for
        operation <- str(data, "operation")
        operationEnum <- CoordOpFromWire.get(operation).toRight("unknownEnum")
        phase <- str(data, "phase")
        phaseEnum <- CoordPhaseFromWire.get(phase).toRight("unknownEnum")
        target <- str(data, "target")
      yield EventData.Coordination(operationEnum, target, phaseEnum)
    }

  private def toolDiagnosticData(data: Map[String, JValue]): Either[String, EventData.ToolDiagnostic] =
    requireSubsetKeys(data, Set("tool_event_id", "tool_name", "tool_reason", "exit_code")) flatMap { _ =>
      requireSupersetKeys(data, Set("tool_event_id", "tool_name")) flatMap { _ =>
        for
          toolEventId <- str(data, "tool_event_id")
          toolName <- str(data, "tool_name")
          toolReason <- optStr(data, "tool_reason")
          exitCode <- optExitCode(data)
        yield EventData.ToolDiagnostic(toolEventId, toolName, toolReason, exitCode)
      }
    }

  /** `exit_code` is integer-form; integer literals beyond the signed 32-bit range are
   *  unrepresentable in the core model (`badNumber`; Python rejects them via the -255..255
   *  range check — the same 400 outcome). Non-integers are shape errors (`badType`). */
  private def optExitCode(data: Map[String, JValue]): Either[String, Option[Int]] =
    data.get("exit_code") match
      case None => Right(None)
      case Some(jv: JInt) => JValue.asBoundedInt(jv) match
        case Some(i) => Right(Some(i))
        case None => Left("badNumber")
      case Some(_) => Left("badType")

  private def diagnosticData(data: Map[String, JValue]): Either[String, EventData] =
    if data.keySet == Set("failure_reason") then
      str(data, "failure_reason").map(EventData.DiagnosticFailureOnly.apply)
    else
      requireSupersetKeys(data, Set("failure_code", "failure_reason", "outcome_id")) flatMap { _ =>
        requireSubsetKeys(data, Set("failure_code", "failure_reason", "outcome_id", "reset_at")) flatMap { _ =>
          for
            code <- str(data, "failure_code")
            codeEnum <- FailureCodeFromWire.get(code).toRight("unknownEnum")
            reason <- str(data, "failure_reason")
            outcomeId <- str(data, "outcome_id")
            resetAt <- optNumber(data, "reset_at")
          yield EventData.DiagnosticDetail(codeEnum, reason, outcomeId, resetAt)
        }
      }

  private def fieldsData(kind: EventKind, data: Map[String, JValue]): Either[String, EventData.Fields] =
    val allowed = DataFieldKeys ++ (if LabelFieldsKinds.contains(kind) then LabelKeys else Set.empty[String])
    requireSubsetKeys(data, allowed) flatMap { _ =>
      for
        parent <- optStr(data, "parent").map(_.map(NodeId(_)))
        conversation <- optStr(data, "conversation")
        archived <- optBoolean(data, "archived")
        state <- optState(data)
        activity <- optActivity(data)
        profile <- optStr(data, "profile")
        assignment <- optStr(data, "assignment")
        input <- optNumber(data, "input")
        output <- optNumber(data, "output")
        used <- optNumber(data, "used")
        capacity <- optNumber(data, "capacity")
        progress <- optNumber(data, "progress")
        contact <- optNumber(data, "contact")
        readSeconds <- optNumber(data, "read_seconds")
        tokensPerSecond <- optNumber(data, "tokens_per_second")
        metadata <- metadataOf(data)
        labels <- labelsOf(data)
      yield EventData.Fields(
        FieldsData(
          parent = parent,
          conversation = conversation,
          archived = archived,
          state = state,
          activity = activity,
          profile = profile,
          assignment = assignment,
          input = input,
          output = output,
          used = used,
          capacity = capacity,
          progress = progress,
          contact = contact,
          readSeconds = readSeconds,
          tokensPerSecond = tokensPerSecond,
          metadata = metadata),
        labels)
    }

  private def optState(data: Map[String, JValue]): Either[String, Option[RunState]] =
    optStr(data, "state").flatMap {
      case None => Right(None): Either[String, Option[RunState]]
      case Some(wire) => RunState.fromWire(wire).toRight("unknownEnum").map(Some(_))
    }

  private def optActivity(data: Map[String, JValue]): Either[String, Option[RunActivity]] =
    optStr(data, "activity").flatMap {
      case None => Right(None): Either[String, Option[RunActivity]]
      case Some(wire) => RunActivity.values.find(_.wire == wire).toRight("unknownEnum").map(Some(_))
    }

  private def metadataOf(data: Map[String, JValue]): Either[String, Map[MetadataField, String]] =
    MetadataFromWire.foldLeft(
      Right(Map.empty[MetadataField, String]): Either[String, Map[MetadataField, String]]) {
      case (accRight, (wire, field)) =>
        accRight.flatMap(acc => optStr(data, wire).map {
          case Some(v) => acc + (field -> v)
          case None => acc
        })
    }

  // ------------------------------------------------------------------ decode: source / transcript

  private def sourceOf(fields: Map[String, JValue]): Either[String, Option[SourceRef]] =
    fields.get("source_ref") match
      case None => Right(None): Either[String, Option[SourceRef]]
      case Some(jv) =>
        entriesOf(jv).flatMap { ref =>
          // Python enters the Canvas branch iff the conversation_id KEY is present.
          if ref.contains("conversation_id") then canvasSource(ref).map(Some(_))
          else callSource(ref).map(Some(_))
        }

  private def canvasSource(ref: Map[String, JValue]): Either[String, SourceRef] =
    requireSubsetKeys(ref,
      Set("conversation_id", "event_id", "input_event_id", "output_event_id", "call_key")) flatMap { _ =>
      requireSupersetKeys(ref, Set("conversation_id", "event_id")) flatMap { _ =>
        for
          eventId <- str(ref, "event_id")
          inputEventId <- optStr(ref, "input_event_id")
          outputEventId <- optStr(ref, "output_event_id")
          callKey <- optStr(ref, "call_key")
          conversationId <- str(ref, "conversation_id")
        yield SourceRef.Canvas(eventId, inputEventId, outputEventId, callKey, Some(conversationId))
      }
    }

  private def callSource(ref: Map[String, JValue]): Either[String, SourceRef] =
    requireSubsetKeys(ref, Set("scope", "call_key", "helper_key")) flatMap { _ =>
      requireSupersetKeys(ref, Set("scope", "call_key")) flatMap { _ =>
        for
          scope <- str(ref, "scope")
          scopeEnum <- CallScopeFromWire.get(scope).toRight("unknownEnum")
          callKey <- str(ref, "call_key")
          helperKey <- optStr(ref, "helper_key")
        yield SourceRef.Call(scopeEnum, callKey, helperKey)
      }
    }

  private def transcriptOf(fields: Map[String, JValue]): Either[String, Option[Transcript]] =
    fields.get("transcript") match
      case None => Right(None): Either[String, Option[Transcript]]
      case Some(jv) =>
        entriesOf(jv).flatMap { t =>
          requireExactKeys(t, Set("call_key", "tool", "input", "output", "findings", "is_command")) flatMap { _ =>
            for
              callKey <- str(t, "call_key")
              tool <- str(t, "tool")
              input <- str(t, "input")
              output <- str(t, "output")
              isCommand <- boolean(t, "is_command")
              findings <- findingsOf(t)
            yield Some(Transcript(callKey, tool, input, output, findings, isCommand))
          }
        }

  private def findingsOf(t: Map[String, JValue]): Either[String, List[TranscriptFinding]] =
    t.get("findings") match
      case Some(JArr(items)) =>
        items.foldRight(Right(List.empty[TranscriptFinding]): Either[String, List[TranscriptFinding]]) {
          (item, acc) =>
            for
              a <- acc
              f <- findingOf(item)
            yield f :: a
        }
      case Some(_) => Left("badType")
      case None => Left("missingKey")

  private def findingOf(item: JValue): Either[String, TranscriptFinding] = item match
    case JArr(pair) if pair.length == 2 =>
      (pair(0), pair(1)) match
        case (JStr(label), JStr(where)) =>
          WhereFromWire.get(where).toRight("unknownEnum").map(TranscriptFinding(label, _))
        case _ => Left("badType")
    case _ => Left("badType")

  // ------------------------------------------------------------------ decode: node record

  private def decodeFieldClocks(
      fieldsJson: Map[String, JValue]): Either[String, Map[FieldKey, FieldClock]] =
    // Iterative (foreach): a wide fields object must never recurse per entry.
    val builder = Map.newBuilder[FieldKey, FieldClock]
    var error: Option[String] = None
    fieldsJson.foreach { case (wireKey, jv) =>
      if error.isEmpty then
        FieldKeyFromWire.get(wireKey) match
          case None => error = Some("unexpectedKey")
          case Some(key) =>
            decodeClock(jv) match
              case Left(err) => error = Some(err)
              case Right(clock) =>
                if valueKindAllowed(key, clock.value) then builder += (key -> clock)
                else error = Some("badType") // field/value-kind mismatch (contract §4.3)
    }
    error match
      case Some(err) => Left(err)
      case None => Right(builder.result())

  /**
   * Field-key <-> value-kind contract — exactly what the core reducer writes (contract §4.3):
   * `parent` is a node ref; the 8 numeric fields are amounts; the text fields are texts;
   * `archived`/`_turn` markers are flags; `_failed` copies the failed state clock
   * (`Text("failed")`) or is a flag. A stored value of the wrong kind is REJECTED, never
   * masked or coerced.
   */
  private def valueKindAllowed(key: FieldKey, value: FieldValue): Boolean =
    (key, value) match
      case (FieldKey.Parent, FieldValue.NodeRef(_)) => true
      case (FieldKey.FailedMarker, FieldValue.Text(text)) => text == RunState.Failed.wire
      case (FieldKey.FailedMarker, FieldValue.Flag(_)) => true
      case (FieldKey.TurnMarker, FieldValue.Flag(_)) => true
      case (FieldKey.Archived, FieldValue.Flag(_)) => true
      case (FieldKey.Input, FieldValue.Amount(_)) => true
      case (FieldKey.Output, FieldValue.Amount(_)) => true
      case (FieldKey.Used, FieldValue.Amount(_)) => true
      case (FieldKey.Capacity, FieldValue.Amount(_)) => true
      case (FieldKey.Progress, FieldValue.Amount(_)) => true
      case (FieldKey.Contact, FieldValue.Amount(_)) => true
      case (FieldKey.ReadSeconds, FieldValue.Amount(_)) => true
      case (FieldKey.TokensPerSecond, FieldValue.Amount(_)) => true
      case (FieldKey.Conversation, FieldValue.Text(_)) => true
      case (FieldKey.State, FieldValue.Text(_)) => true
      case (FieldKey.Activity, FieldValue.Text(_)) => true
      case (FieldKey.Profile, FieldValue.Text(_)) => true
      case (FieldKey.Assignment, FieldValue.Text(_)) => true
      case (FieldKey.Model, FieldValue.Text(_)) => true
      case (FieldKey.Workspace, FieldValue.Text(_)) => true
      case (FieldKey.Branch, FieldValue.Text(_)) => true
      case (FieldKey.Worktree, FieldValue.Text(_)) => true
      case (FieldKey.Revision, FieldValue.Text(_)) => true
      case (FieldKey.GitObservedAt, FieldValue.Text(_)) => true
      case (FieldKey.Summary, FieldValue.Text(_)) => true
      case _ => false

  private def decodeClock(jv: JValue): Either[String, FieldClock] =
    entriesOf(jv).flatMap { fields =>
      requireExactKeys(fields, Set("clock", "t", "value")) flatMap { _ =>
        for
          clockKey <- str(fields, "clock")
          _ <- clockKeyBounds(clockKey)
          t <- number(fields, "t")
          _ <- positive(t)
          value <- fields.get("value") match
            case None => Left("missingKey")
            case Some(j) => decodeFieldValue(j)
        yield FieldClock(t, clockKey, value)
      }
    }

  /** clockKey: 1..258 code points (event id, or "z:" + event id); NUL/hygiene via the parser. */
  private def clockKeyBounds(key: String): Either[String, Unit] =
    val cpLength = Validate.codePointLength(key)
    if cpLength >= 1 && cpLength <= 258 then Right(()) else Left("badString")

  private def decodeFieldValue(jv: JValue): Either[String, FieldValue] =
    entriesOf(jv).flatMap { fields =>
      requireExactKeys(fields, Set("kind", "value")) flatMap { _ =>
        str(fields, "kind").flatMap {
          case "node" =>
            str(fields, "value").flatMap { v =>
              if Validate.isNodeShape(v) then Right(FieldValue.NodeRef(NodeId(v)))
              else Left("invalidNodeRef")
            }
          case "text" => str(fields, "value").map(FieldValue.Text.apply)
          case "flag" => fields.get("value") match
            case Some(JBool(b)) => Right(FieldValue.Flag(b))
            case Some(_) => Left("badType")
            case None => Left("missingKey")
          case "amount" =>
            number(fields, "value").flatMap(v =>
              if v >= 0.0 then Right(FieldValue.Amount(v)) else Left("badNumber"))
          case _ => Left("unknownEnum")
        }
      }
    }

  // ------------------------------------------------------------------ encode helpers

  /**
   * ujson number with wire-safety guards: never emit JSON the strict decoder would reject.
   * Non-finite ⇒ throw (invalid JSON); integral |d| > 2^53-1 ⇒ throw (ujson would emit
   * integer-form digits the decoder rejects as `unsafeNumber`). Content-free messages.
   */
  private def num(d: Double): ujson.Num =
    if d.isNaN || d.isInfinite then
      throw new IllegalArgumentException("non-finite number in ingest encode")
    else if d == math.rint(d) && math.abs(d) >= StrictJson.UnsafeWholeDoubleBound then
      throw new IllegalArgumentException("unsafe integer in ingest encode")
    else ujson.Num(d)

  /** Canonical object: keys sorted by code point (ASCII wire keys; platform order agrees). */
  private def sortedPairs(pairs: Iterable[(String, ujson.Value)]): ujson.Obj =
    ujson.Obj.from(pairs.toList.sortBy(_._1))

  private def eventJson(event: IngestEvent): ujson.Obj =
    val pairs = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
    pairs += "id" -> ujson.Str(event.id.value)
    pairs += "node" -> ujson.Str(event.node.value)
    pairs += "t" -> num(event.t)
    pairs += "kind" -> ujson.Str(kindToWire(event.kind))
    pairs += "data" -> encodeData(event.data)
    event.source.foreach(source => pairs += "source_ref" -> encodeSource(source))
    event.transcript.foreach(transcript => pairs += "transcript" -> encodeTranscript(transcript))
    sortedPairs(pairs)

  private def encodeData(data: EventData): ujson.Obj = data match
    case EventData.Step(step, labels) =>
      sortedPairs(("step" -> ujson.Str(stepToWire(step))) +: labelPairs(labels))
    case EventData.WaitTiming(call, related, start, timeoutMs) =>
      val pairs = pairBuffer("call" -> ujson.Str(call), "related" -> ujson.Str(related),
        "start" -> ujson.Bool(start))
      timeoutMs.foreach(ms => pairs += ("timeout_ms" -> num(ms.toDouble)))
      sortedPairs(pairs)
    case EventData.Coordination(operation, target, phase) =>
      sortedPairs(Seq("operation" -> ujson.Str(coordOpToWire(operation)),
        "phase" -> ujson.Str(coordPhaseToWire(phase)), "target" -> ujson.Str(target)))
    case EventData.ToolDiagnostic(toolEventId, toolName, toolReason, exitCode) =>
      val pairs = pairBuffer("tool_event_id" -> ujson.Str(toolEventId),
        "tool_name" -> ujson.Str(toolName))
      toolReason.foreach(v => pairs += ("tool_reason" -> ujson.Str(v)))
      exitCode.foreach(v => pairs += ("exit_code" -> ujson.Num(v)))
      sortedPairs(pairs)
    case EventData.DiagnosticFailureOnly(reason) =>
      sortedPairs(Seq("failure_reason" -> ujson.Str(reason)))
    case EventData.DiagnosticDetail(code, reason, outcomeId, resetAt) =>
      val pairs = pairBuffer("failure_code" -> ujson.Str(FailureCodeToWire(code)),
        "failure_reason" -> ujson.Str(reason), "outcome_id" -> ujson.Str(outcomeId))
      resetAt.foreach(v => pairs += ("reset_at" -> num(v)))
      sortedPairs(pairs)
    case EventData.Fields(fields, labels) => encodeFields(fields, labels)

  private def pairBuffer(first: (String, ujson.Value), rest: (String, ujson.Value)*):
      scala.collection.mutable.ListBuffer[(String, ujson.Value)] =
    val b = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
    b += first
    rest.foreach(b += _)
    b

  private def encodeFields(fields: FieldsData, labels: HistoryLabels): ujson.Obj =
    val pairs = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
    fields.parent.foreach(p => pairs += "parent" -> ujson.Str(p.value))
    fields.conversation.foreach(c => pairs += "conversation" -> ujson.Str(c))
    fields.archived.foreach(a => pairs += "archived" -> ujson.Bool(a))
    fields.state.foreach(s => pairs += "state" -> ujson.Str(s.wire))
    fields.activity.foreach(a => pairs += "activity" -> ujson.Str(a.wire))
    fields.profile.foreach(v => pairs += "profile" -> ujson.Str(v))
    fields.assignment.foreach(v => pairs += "assignment" -> ujson.Str(v))
    fields.input.foreach(v => pairs += "input" -> num(v))
    fields.output.foreach(v => pairs += "output" -> num(v))
    fields.used.foreach(v => pairs += "used" -> num(v))
    fields.capacity.foreach(v => pairs += "capacity" -> num(v))
    fields.progress.foreach(v => pairs += "progress" -> num(v))
    fields.contact.foreach(v => pairs += "contact" -> num(v))
    fields.readSeconds.foreach(v => pairs += "read_seconds" -> num(v))
    fields.tokensPerSecond.foreach(v => pairs += "tokens_per_second" -> num(v))
    fields.metadata.foreach { case (field, v) => pairs += MetadataToWire(field) -> ujson.Str(v) }
    pairs ++= labelPairs(labels)
    sortedPairs(pairs)

  private def labelPairs(labels: HistoryLabels): Seq[(String, ujson.Value)] =
    labels.activitySummary.toList.map(v => "activity_summary" -> ujson.Str(v)) ++
      labels.toolLabel.toList.map(v => "tool_label" -> ujson.Str(v))

  private def encodeSource(source: SourceRef): ujson.Obj = source match
    case SourceRef.Canvas(eventId, inputEventId, outputEventId, callKey, conversationId) =>
      val pairs = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
      pairs += "event_id" -> ujson.Str(eventId)
      inputEventId.foreach(v => pairs += "input_event_id" -> ujson.Str(v))
      outputEventId.foreach(v => pairs += "output_event_id" -> ujson.Str(v))
      callKey.foreach(v => pairs += "call_key" -> ujson.Str(v))
      conversationId.foreach(v => pairs += "conversation_id" -> ujson.Str(v))
      sortedPairs(pairs)
    case SourceRef.Call(scope, callKey, helperKey) =>
      val pairs = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
      pairs += "call_key" -> ujson.Str(callKey)
      pairs += "scope" -> ujson.Str(callScopeToWire(scope))
      helperKey.foreach(v => pairs += "helper_key" -> ujson.Str(v))
      sortedPairs(pairs)

  private def encodeTranscript(transcript: Transcript): ujson.Obj =
    val findings = ujson.Arr(transcript.findings.map { finding =>
      ujson.Arr(ujson.Str(finding.label), ujson.Str(whereToWire(finding.where)))
    }*)
    sortedPairs(Seq(
      "call_key" -> ujson.Str(transcript.callKey),
      "findings" -> findings,
      "input" -> ujson.Str(transcript.input),
      "is_command" -> ujson.Bool(transcript.isCommand),
      "output" -> ujson.Str(transcript.output),
      "tool" -> ujson.Str(transcript.tool)))

  private def encodeClock(clock: FieldClock): ujson.Obj =
    sortedPairs(Seq(
      "clock" -> ujson.Str(clock.clockKey),
      "t" -> num(clock.t),
      "value" -> encodeFieldValue(clock.value)))

  private def encodeFieldValue(value: FieldValue): ujson.Obj = value match
    case FieldValue.NodeRef(node) =>
      sortedPairs(Seq("kind" -> ujson.Str("node"), "value" -> ujson.Str(node.value)))
    case FieldValue.Text(text) =>
      sortedPairs(Seq("kind" -> ujson.Str("text"), "value" -> ujson.Str(text)))
    case FieldValue.Flag(flag) =>
      sortedPairs(Seq("kind" -> ujson.Str("flag"), "value" -> ujson.Bool(flag)))
    case FieldValue.Amount(amount) =>
      sortedPairs(Seq("kind" -> ujson.Str("amount"), "value" -> num(amount)))
