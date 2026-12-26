package darkforest.core.ingest

import darkforest.core.{ConversationId, NodeId}

/**
 * M3 RunIngest domain model (rewrite plan §3 `RunIngest`: "Authenticate the producer, validate
 * and apply the batch atomically. Preserve event IDs, field clocks, replay enrichment and
 * parent-cycle checks."). Pure Scala-runtime constructs only (cross-built JVM+JS, no wire
 * dependency, NO JSON library in core). Public contract: `tools/engine/m3-ingest.md`.
 *
 * Behavior source of truth: `darkforest/web/ingestion.py` and the `darkforest/events`
 * package (source-only reading; no real data). Deliberate fail-closed differences from the
 * Python original are listed in the contract §7.
 *
 * Additive to M1/M2: reuses `darkforest.core.NodeId` and `darkforest.core.ConversationId` by
 * import only; changes nothing in the existing `darkforest.core` surface.
 */

/** Producer event ID: 1..256 code points (Python `len`), arbitrary characters. */
final case class EventId(value: String)

/** The 14 producer event kinds (`ingestion.py` kind set). */
enum EventKind:
  case Step, Create, Turn, Outcome, Activity, Coordination, WaitTiming, Heartbeat,
    Usage, ToolError, ToolDiagnostic, Link, Metadata, Diagnostic

object EventKind:
  /** Kinds recorded in event history but never applied to a node row (Python `continue`). */
  def isHistoryOnly(kind: EventKind): Boolean =
    kind == EventKind.Step || kind == EventKind.Diagnostic ||
      kind == EventKind.ToolDiagnostic || kind == EventKind.WaitTiming

/** `step` data values (`ingestion.py` step branch). */
enum StepKind:
  case UserMessage, AgentResponse, ToolAction, ToolResult

/** Structured coordination vocabulary (`ingestion.py` coordination branch). */
enum CoordOperation:
  case Wait, Started, Interacted

enum CoordPhase:
  case InProgress, Completed, Failed

/** Run lifecycle states (`ingestion.py` states). `wire` is the producer-facing string. */
enum RunState(val wire: String):
  case Running extends RunState("running")
  case Waiting extends RunState("waiting")
  case Finished extends RunState("finished")
  case Failed extends RunState("failed")
  case Idle extends RunState("idle")
  case Paused extends RunState("paused")

object RunState:
  def fromWire(value: String): Option[RunState] = values.find(_.wire == value)

/** Run activity vocabulary (`ingestion.py` activities). */
enum RunActivity(val wire: String):
  case Thinking extends RunActivity("thinking")
  case Tool extends RunActivity("tool")
  case Writing extends RunActivity("writing")
  case Reading extends RunActivity("reading")
  case WebSearch extends RunActivity("web search")
  case Waiting extends RunActivity("waiting")
  case Idle extends RunActivity("idle")

/**
 * The closed public failure vocabulary (`failure_details.py` REASONS). Each code carries its
 * exact fixed reason text; `diagnostic` events must pair a code with exactly that text.
 */
enum FailureCode(val text: String):
  case FiveHourLimit extends FailureCode("The provider’s five-hour usage limit was reached.")
  case WeeklyLimit extends FailureCode("The provider’s weekly usage limit was reached.")
  case UsageLimit extends FailureCode("The provider’s usage quota or credit balance was exhausted.")
  case RateLimit extends FailureCode("The provider rate-limited the request.")
  case Billing extends FailureCode("The provider reported a billing issue.")
  case AccountOnHold extends FailureCode("The provider has placed the account on hold.")
  case Budget extends FailureCode("The run reached its configured spending limit.")
  case IterationLimit extends FailureCode("The run reached its configured iteration limit.")
  case ContextLimit extends FailureCode("The request exceeded the model’s context window.")
  case OutputLimit extends FailureCode("The model reached its output token limit.")
  case Timeout extends FailureCode("The request timed out.")
  case StartupTimeout extends FailureCode("The agent timed out during startup.")
  case IdleTimeout extends FailureCode("The agent timed out while waiting for activity.")
  case Connection extends FailureCode("The agent connection closed before the turn finished.")
  case ConnectionError extends FailureCode("The agent could not connect to the service.")
  case Auth extends FailureCode("Authentication or access to the provider failed.")
  case Policy extends FailureCode("The provider declined the request under its usage policy.")
  case Config extends FailureCode("The agent or provider reported a configuration error.")
  case Provider extends FailureCode("The provider reported a service error.")
  case Transient extends FailureCode("The service reported a temporary failure.")
  case Internal extends FailureCode("OpenHands reported an internal error.")
  case ProcessExit extends FailureCode("The agent process exited before the turn finished.")
  case ProcessTerminated extends FailureCode("The agent process was terminated before the turn finished.")
  case PromptError extends FailureCode("The agent reported an error while processing the prompt.")
  case Unknown extends FailureCode("OpenHands reported a failure without a specific cause.")

object FailureCode:
  /** The two `{failure_reason}`-only strings (`ingestion.py` failure_reasons). */
  val bareReasons: Set[String] = Set(Connection.text, PromptError.text)

/** Bounded public tool vocabulary (`tool_details.py`). */
object ToolNames:
  val all: Set[String] = Set(
    // _CLAUDE_NAMES
    "Agent", "Task", "Bash", "Read", "Write", "Edit", "MultiEdit", "Glob", "Grep",
    "WebFetch", "WebSearch", "NotebookEdit", "TodoWrite", "TaskCreate", "TaskUpdate",
    "TaskList", "TaskGet", "TaskOutput", "TaskStop", "ToolSearch", "Skill",
    "EnterPlanMode", "ExitPlanMode", "AskUserQuestion", "ReportFindings",
    // _KNOWN_NAMES values (alias targets)
    "Terminal", "File editor", "Task tracker", "Browser", "Delegate",
    // _KIND_NAMES values (kind labels)
    "Delete", "Move", "Search", "Fetch", "Think", "Switch mode",
    // explicit extras
    "MCP tool", "Unknown tool")

object ToolReasons:
  val all: Set[String] = Set(
    "Permission denied.",
    "The file was not found.",
    "The command was not found.",
    "The tool timed out.",
    "The tool was interrupted.",
    "The tool rejected its input.",
    "The user declined the tool call.",
    "The tool could not connect to the service.",
    "The command returned a nonzero exit code.",
    "The shell wildcard matched no files.",
    "The final command redirected its error output to /dev/null.")

/** Bounded metadata string fields (`ingestion.py` metadata_fields). */
enum MetadataField:
  case Model, Workspace, Branch, Worktree, Revision, GitObservedAt, Summary

/** First-seen-wins public history labels (HISTORY_DETAILS in `event_replay.py`). */
final case class HistoryLabels(
    activitySummary: Option[String] = None,
    toolLabel: Option[String] = None)

object HistoryLabels:
  val empty: HistoryLabels = HistoryLabels()
  def isPresent(labels: HistoryLabels): Boolean =
    labels.activitySummary.isDefined || labels.toolLabel.isDefined

/** The typed common event fields (`ingestion.py` `fields`, per-key branches). */
final case class FieldsData(
    parent: Option[NodeId] = None,
    conversation: Option[String] = None,
    archived: Option[Boolean] = None,
    state: Option[RunState] = None,
    activity: Option[RunActivity] = None,
    profile: Option[String] = None,
    assignment: Option[String] = None,
    input: Option[Double] = None,
    output: Option[Double] = None,
    used: Option[Double] = None,
    capacity: Option[Double] = None,
    progress: Option[Double] = None,
    contact: Option[Double] = None,
    readSeconds: Option[Double] = None,
    tokensPerSecond: Option[Double] = None,
    metadata: Map[MetadataField, String] = Map.empty)

/**
 * Closed per-kind data shapes. `Fields` covers create/turn/outcome/activity/heartbeat/usage/
 * tool error/link/metadata. Labels are meaningful only on Step/Activity/Turn/ToolError
 * (enforced by [[Validate]]).
 */
enum EventData:
  case Step(step: StepKind, labels: HistoryLabels)
  case WaitTiming(call: String, related: String, start: Boolean, timeoutMs: Option[Long])
  case Coordination(operation: CoordOperation, target: String, phase: CoordPhase)
  case ToolDiagnostic(
      toolEventId: String, toolName: String,
      toolReason: Option[String], exitCode: Option[Int])
  case DiagnosticFailureOnly(reason: String)
  case DiagnosticDetail(code: FailureCode, reason: String, outcomeId: String, resetAt: Option[Double])
  case Fields(fields: FieldsData, labels: HistoryLabels)

object EventData:
  /** Construction helper: fields data with optional history labels (labels default to empty). */
  def fields(fields: FieldsData, labels: HistoryLabels = HistoryLabels.empty): EventData =
    EventData.Fields(fields, labels)

/** Source reference scopes (`source.py` call branch). */
enum CallScope:
  case Tool, Helper

/**
 * Producer source reference. Canvas branch requires a canonical lowercase UUID conversation id
 * (a canvas node must equal `canvas:` + cid); event_id is required; event/input/output ids use
 * the source-id charset `[A-Za-z0-9_-]{1,128}`; call_key is a 64-char lowercase digest. Call
 * branch forbids canvas nodes.
 */
enum SourceRef:
  case Canvas(
      eventId: String,
      inputEventId: Option[String],
      outputEventId: Option[String],
      callKey: Option[String],
      conversationId: Option[String])
  case Call(scope: CallScope, callKey: String, helperKey: Option[String])

/** Where a transcript finding was observed (`source.py` transcript rules). */
enum TranscriptWhere:
  case Input, Output

final case class TranscriptFinding(label: String, where: TranscriptWhere)

/** Tool-error transcript evidence; raw text stays bounded (tool ≤ 100, input/output ≤ 1800). */
final case class Transcript(
    callKey: String,
    tool: String,
    input: String,
    output: String,
    findings: List[TranscriptFinding],
    isCommand: Boolean)

/**
 * One validated producer event. This is ALSO the stored-event shape: Python persists exactly
 * `{id,node,t,kind,data[,source_ref][,transcript]}`, so `IngestReads.event` returns this type
 * and [[Replay]] merges two of them.
 */
final case class IngestEvent(
    id: EventId,
    node: NodeId,
    t: Double,
    kind: EventKind,
    data: EventData,
    source: Option[SourceRef] = None,
    transcript: Option[Transcript] = None)

// ------------------------------------------------------------------ node state

/** Typed node field values. Raw tool/transcript text is deliberately unrepresentable. */
enum FieldValue:
  case NodeRef(node: NodeId)
  case Text(value: String)
  case Flag(value: Boolean)
  case Amount(value: Double)

/**
 * The closed node field vocabulary: the 22 producer data fields plus the two internal markers
 * (`_failed`, `_turn` in `ingestion.py`).
 */
enum FieldKey:
  case Parent, Conversation, Archived, State, Activity, Contact, Progress,
    Input, Output, Used, Capacity, ReadSeconds, TokensPerSecond,
    Profile, Assignment, Model, Workspace, Branch, Worktree, Revision,
    GitObservedAt, Summary, FailedMarker, TurnMarker

/**
 * One field clock: `(t, clockKey, value)`. `clockKey` is the tie-break key — the event ID,
 * except coordination events which use `"z:" + event id` so structured coordination beats the
 * original tool activity on an exact time tie (Python comment, `ingestion.py`).
 */
final case class FieldClock(t: Double, clockKey: String, value: FieldValue)

/** A node row: birth (min source time ever seen) and the per-field winning clocks. */
final case class NodeRecord(born: Double, fields: Map[FieldKey, FieldClock])

// ------------------------------------------------------------------ managed (archive) state

enum ManagedAction:
  case Archive, Active, Delete

/**
 * One conversation's management record (`management.py` `managed` table). `Delete` is terminal
 * and is produced only by the separately-assigned management path; ingest respects it.
 * `eventId == None` marks a confirmed LOCAL management action, which wins exact time ties.
 */
final case class ManagedRecord(
    conversation: ConversationId,
    action: ManagedAction,
    changed: Double,
    eventId: Option[EventId])
