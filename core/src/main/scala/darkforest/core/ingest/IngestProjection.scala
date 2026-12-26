package darkforest.core.ingest

import darkforest.core.{ConversationStatus, NodeId}

/**
 * M3 ingest → M2 materialization decisions (executor F; spec `tools/engine/m3-store.md`).
 * PURE, cross-built (JVM+JS), dependency-free — the SHARED decision helpers both interpreters
 * call so the memory and PostgreSQL bridges decide identically.
 *
 * Boundaries:
 *  - this file never persists anything and never reads a clock; it only turns validated
 *    reducer output ([[IngestEvent]], [[NodeRecord]]) and node ids into the M2-facing shapes
 *    (wire kind strings, millis clocks, workspace mappings, status mappings, the bounded safe
 *    `node_events` JSON) plus bounded chain-walk helpers;
 *  - the JSON writer below is deliberately hand-rolled (NO JSON library in core — A's contract
 *    §1): it emits exactly the bounded, validated public vocabulary. Transcript text, source
 *    evidence and raw tool bodies are UNREPRESENTABLE here by construction;
 *  - additive to M1/M2 and to A's `darkforest.core.ingest` surface: nothing existing is changed.
 */
object IngestProjection:

  val CanvasPrefix: String = "canvas:"

  // ------------------------------------------------------------------ wire vocabularies
  // (mirrors the wire layer's closed tables; core owns the lowercase producer kind strings
  //  because the memory interpreter may NOT depend on `wire`.)

  def wireKind(kind: EventKind): String = kind match
    case EventKind.Step           => "step"
    case EventKind.Create         => "create"
    case EventKind.Turn           => "turn"
    case EventKind.Outcome        => "outcome"
    case EventKind.Activity       => "activity"
    case EventKind.Coordination   => "coordination"
    case EventKind.WaitTiming     => "wait timing"
    case EventKind.Heartbeat      => "heartbeat"
    case EventKind.Usage          => "usage"
    case EventKind.ToolError      => "tool error"
    case EventKind.ToolDiagnostic => "tool diagnostic"
    case EventKind.Link           => "link"
    case EventKind.Metadata       => "metadata"
    case EventKind.Diagnostic     => "diagnostic"

  private def stepWire(kind: StepKind): String = kind match
    case StepKind.UserMessage   => "user message"
    case StepKind.AgentResponse => "agent response"
    case StepKind.ToolAction    => "tool action"
    case StepKind.ToolResult    => "tool result"

  private def coordOpWire(op: CoordOperation): String = op match
    case CoordOperation.Wait       => "wait"
    case CoordOperation.Started    => "started"
    case CoordOperation.Interacted => "interacted"

  private def coordPhaseWire(phase: CoordPhase): String = phase match
    case CoordPhase.InProgress => "in_progress"
    case CoordPhase.Completed  => "completed"
    case CoordPhase.Failed     => "failed"

  private def failureCodeWire(code: FailureCode): String = code match
    case FailureCode.FiveHourLimit      => "five_hour_limit"
    case FailureCode.WeeklyLimit        => "weekly_limit"
    case FailureCode.UsageLimit         => "usage_limit"
    case FailureCode.RateLimit          => "rate_limit"
    case FailureCode.Billing            => "billing"
    case FailureCode.AccountOnHold      => "account_on_hold"
    case FailureCode.Budget             => "budget"
    case FailureCode.IterationLimit     => "iteration_limit"
    case FailureCode.ContextLimit       => "context_limit"
    case FailureCode.OutputLimit        => "output_limit"
    case FailureCode.Timeout            => "timeout"
    case FailureCode.StartupTimeout     => "startup_timeout"
    case FailureCode.IdleTimeout        => "idle_timeout"
    case FailureCode.Connection         => "connection"
    case FailureCode.ConnectionError    => "connection_error"
    case FailureCode.Auth               => "auth"
    case FailureCode.Policy             => "policy"
    case FailureCode.Config             => "config"
    case FailureCode.Provider           => "provider"
    case FailureCode.Transient          => "transient"
    case FailureCode.Internal           => "internal"
    case FailureCode.ProcessExit        => "process_exit"
    case FailureCode.ProcessTerminated  => "process_terminated"
    case FailureCode.PromptError        => "prompt_error"
    case FailureCode.Unknown            => "unknown"

  private def metadataWire(field: MetadataField): String = field match
    case MetadataField.Model        => "model"
    case MetadataField.Workspace    => "workspace"
    case MetadataField.Branch       => "branch"
    case MetadataField.Worktree     => "worktree"
    case MetadataField.Revision     => "revision"
    case MetadataField.GitObservedAt => "git_observed_at"
    case MetadataField.Summary      => "summary"

  /** The managed action wire strings (e2e §6: lowercase archive/active/delete). */
  def actionWire(action: ManagedAction): String = action match
    case ManagedAction.Archive => "archive"
    case ManagedAction.Active  => "active"
    case ManagedAction.Delete  => "delete"

  // ------------------------------------------------------------------ clocks

  /** M2-facing clock conversion: producer Unix-seconds (Double, full precision kept in the
   *  ingest tables) to the BIGINT millis the M2 `nodes.birth` / `node_events.source_time`
   *  columns use. Integral-second producers are exact; fractional clocks round to the nearest
   *  millis (documented limit — m3-store.md §7.2). `t` is validated finite and > 0 upstream,
   *  and producer bounds keep `t * 1000` far inside the Long range. */
  def millisOf(t: Double): Long = math.round(t * 1000.0)

  // ------------------------------------------------------------------ node-id decisions

  /** The canonical creation UUID of a `canvas:<uuid>` node id, or None for any non-canonical
   *  shape (opaque `canvas:` ids are stored but NEVER materialized — no prefix-only trust). */
  def canvasUuid(node: NodeId): Option[String] =
    val v = node.value
    if v.startsWith(CanvasPrefix) then
      val uuid = v.substring(CanvasPrefix.length)
      if Validate.isCanonicalUuid(uuid) then Some(uuid) else None
    else None

  /** The record's Parent clock target (NodeRef), if any. */
  def parentOf(record: NodeRecord): Option[NodeId] =
    record.fields.get(FieldKey.Parent).flatMap(_.value match
      case FieldValue.NodeRef(n) => Some(n)
      case _                     => None)

  /** The record's `conversation` clock Text value, if any. */
  def conversationText(record: NodeRecord): Option[String] =
    record.fields.get(FieldKey.Conversation).flatMap(_.value match
      case FieldValue.Text(v) => Some(v)
      case _                  => None)

  /** The record's `workspace` metadata clock Text value, if any. */
  def workspaceText(record: NodeRecord): Option[String] =
    record.fields.get(FieldKey.Workspace).flatMap(_.value match
      case FieldValue.Text(v) => Some(v)
      case _                  => None)

  /** The record's `state` clock Text value (run-state wire string), if any. */
  def stateText(record: NodeRecord): Option[String] =
    record.fields.get(FieldKey.State).flatMap(_.value match
      case FieldValue.Text(v) => Some(v)
      case _                  => None)

  /** Lifecycle mapping for a materialized/synced conversation: `failed` → Failed,
   *  `finished` → Settled, everything else (including no state clock) → Growing. */
  def statusForState(state: Option[String]): ConversationStatus = state match
    case Some("failed")   => ConversationStatus.Failed
    case Some("finished") => ConversationStatus.Settled
    case _                => ConversationStatus.Growing

  /** TRUE when a managed record hides the conversation: Archive and Delete hide (Delete is
   *  terminal — the reducer's precedence guarantees a delete record is never replaced by a
   *  native active), Active (or no record) does not. */
  def hidesManaged(record: Option[ManagedRecord]): Boolean = record.exists(m =>
    m.action == ManagedAction.Archive || m.action == ManagedAction.Delete)

  // ------------------------------------------------------------------ explicit synthetic workspace mapping
  //
  // NO default grant: only these EXACT mappings resolve. `oak`/`maple` pass through (the
  // synthetic registered pair); the `/synthetic/...` path aliases are explicit entries. The
  // interpreter additionally requires the workspace to be REGISTERED for the forest (PG: the
  // `workspaces` row; memory: the seeded synthetic set) — mapping alone never grants anything.

  val SyntheticWorkspaceAliases: Map[String, String] = Map(
    "/synthetic/oak"   -> "oak",
    "/synthetic/maple" -> "maple",
  )

  /** Resolve a raw producer workspace string to a canonical workspace name through the EXPLICIT
   *  synthetic mapping only; anything unmapped is None (stored safely, never materialized). */
  def workspaceFromRaw(raw: String): Option[String] =
    if raw == "oak" || raw == "maple" then Some(raw)
    else SyntheticWorkspaceAliases.get(raw)

  /** The bounded depth for staged parent-edge closure walks and chain walks alike (R2: deep
   *  chains are bounded everywhere — a corrupt/deep chain fails closed instead of running). */
  val MaxClosureDepth: Int = 512

  // ------------------------------------------------------------------ bounded chain walk

  /**
   * The nearest `canvas:` ancestor of `start` following `parentOf` (the record Parent clock —
   * repeated single-key lookups, exactly A §6's bounded pattern). Fail-closed: a visited-set
   * bounds corrupt repeated-ancestor chains (a repeat ends the walk as None), `maxDepth` bounds
   * the walk, and a missing parent ends it cleanly. Returns the ancestor node id (the walk
   * INCLUDES a canvas start itself).
   */
  def nearestCanvas(start: NodeId, parentOf: NodeId => Option[NodeId], maxDepth: Int = MaxClosureDepth): Option[NodeId] =
    val visited = scala.collection.mutable.Set.empty[NodeId]
    var current: Option[NodeId] = Some(start)
    var depth = 0
    var found: Option[NodeId] = None
    while current.isDefined && found.isEmpty && depth < maxDepth do
      val n = current.get
      if visited.contains(n) then found = None // corrupt chain: fail closed
      else
        visited += n
        if n.value.startsWith(CanvasPrefix) then found = Some(n)
        else current = parentOf(n)
      depth += 1
    found

  /** The full ancestor chain (start FIRST) up to and including the nearest canvas ancestor, or
   *  None when the chain is missing/corrupt/too deep. Every member of a Some chain is projected
   *  together (late arrival / reparent correctness). */
  def canvasChain(
      start: NodeId,
      parentOf: NodeId => Option[NodeId],
      maxDepth: Int = MaxClosureDepth,
  ): Option[List[NodeId]] =
    val visited = scala.collection.mutable.Set.empty[NodeId]
    val chain = List.newBuilder[NodeId]
    var current: Option[NodeId] = Some(start)
    var depth = 0
    var ok = true
    while current.isDefined && ok do
      val n = current.get
      if visited.contains(n) || depth >= maxDepth then ok = false
      else
        visited += n
        chain += n
        if n.value.startsWith(CanvasPrefix) then current = None
        else current = parentOf(n)
      depth += 1
    if ok && chain.result().exists(_.value.startsWith(CanvasPrefix)) then Some(chain.result())
    else None

  // ------------------------------------------------------------------ bounded safe node_events JSON
  //
  // PUBLIC surface ONLY (m3-store.md §4.6): closed enum vocabularies, validated numbers/booleans
  // and the two explicitly public bounded history labels (activity_summary / tool_label). NEVER
  // emitted: parent/target/related/conversation identifiers, assignment, profile, metadata path
  // details (workspace/branch/worktree/revision/git/summary/model), tool event digests, outcome
  // digests, wait-timing call/related digests, transcript text, `source_ref` evidence, raw tool
  // bodies and any free text — none of these may link a pending/private/foreign/hidden node or
  // disclose a path. Reasons are emitted ONLY when closed-sanitized (a `failure_code`'s exact
  // text, one of the two bare-reason strings, or a closed `ToolReasons` entry); anything else is
  // dropped. Every emitted value was length/charset/range-validated by `Validate.event` upstream.
  // Keys are emitted in a fixed deterministic order (ASCII keys).

  def publicEventData(e: IngestEvent): String =
    val b = new StringBuilder
    b.append("{")
    e.data match
      case EventData.Step(step, labels) =>
        put(b, "step", str(stepWire(step)), first = true)
        labelsInto(b, labels)
      case EventData.WaitTiming(_, _, start, timeoutMs) =>
        // call/related digests are linkable identifiers — never public.
        put(b, "start", bool(start), first = true)
        timeoutMs.foreach(t => put(b, "timeout_ms", num(t.toDouble)))
      case EventData.Coordination(operation, _, phase) =>
        // target digest — never public.
        put(b, "operation", str(coordOpWire(operation)), first = true)
        put(b, "phase", str(coordPhaseWire(phase)))
      case EventData.ToolDiagnostic(_, toolName, toolReason, exitCode) =>
        // tool_name is a closed ToolNames vocabulary entry; tool_reason a closed ToolReasons
        // entry; the tool event digest itself is NOT public.
        put(b, "tool_name", str(toolName), first = true)
        toolReason.foreach(r => put(b, "tool_reason", str(r)))
        exitCode.foreach(c => put(b, "exit_code", num(c.toDouble)))
      case EventData.DiagnosticFailureOnly(reason) =>
        // closed bare reasons only (fail closed: anything else emits nothing).
        FailureCode.bareReasons.find(_ == reason)
          .foreach(r => put(b, "failure_reason", str(r), first = true))
      case EventData.DiagnosticDetail(code, reason, _, resetAt) =>
        put(b, "failure_code", str(failureCodeWire(code)), first = true)
        // the reason is public ONLY as the code's own exact closed text (sanitized).
        if reason == code.text then put(b, "failure_reason", str(reason))
        resetAt.foreach(r => put(b, "reset_at", num(r)))
      case EventData.Fields(f, labels) =>
        fieldsInto(b, f)
        labelsInto(b, labels)
    b.append("}")
    b.result()

  private def fieldsInto(b: StringBuilder, f: FieldsData): Unit =
    var first = b.charAt(b.length - 1) == '{'
    def p(key: String, value: String): Unit =
      put(b, key, value, first)
      first = false
    // parent/conversation identifiers, profile, assignment and ALL metadata path details are
    // never public; only closed enums, validated numbers and the public labels are emitted.
    f.archived.foreach(v => p("archived", bool(v)))
    f.state.foreach(v => p("state", str(v.wire)))
    f.activity.foreach(v => p("activity", str(v.wire)))
    f.input.foreach(v => p("input", num(v)))
    f.output.foreach(v => p("output", num(v)))
    f.used.foreach(v => p("used", num(v)))
    f.capacity.foreach(v => p("capacity", num(v)))
    f.progress.foreach(v => p("progress", num(v)))
    f.contact.foreach(v => p("contact", num(v)))
    f.readSeconds.foreach(v => p("read_seconds", num(v)))
    f.tokensPerSecond.foreach(v => p("tokens_per_second", num(v)))

  private def labelsInto(b: StringBuilder, labels: HistoryLabels): Unit =
    // The `first` flag must be threaded through BOTH labels: a toolLabel-only put after an
    // absent activity_summary must NOT emit a leading comma (JSON validity).
    var first = b.charAt(b.length - 1) == '{'
    labels.activitySummary.foreach { v =>
      put(b, "activity_summary", str(v), first)
      first = false
    }
    labels.toolLabel.foreach { v =>
      put(b, "tool_label", str(v), first)
      first = false
    }

  // ---- minimal deterministic JSON writers (no library; core stays dependency-free) ----

  private def put(b: StringBuilder, key: String, jsonValue: String, first: Boolean = false): Unit =
    if !first then b.append(',')
    b.append(str(key))
    b.append(':')
    b.append(jsonValue)

  private def str(value: String): String =
    val sb = new StringBuilder
    sb.append('"')
    var i = 0
    while i < value.length do
      val c = value.charAt(i)
      c match
        case '"'  => sb.append("\\\"")
        case '\\' => sb.append("\\\\")
        case '\n' => sb.append("\\n")
        case '\r' => sb.append("\\r")
        case '\t' => sb.append("\\t")
        case _ =>
          if c < ' ' then sb.append("\\u" + f"${c.toInt}%04x")
          else sb.append(c)
      i += 1
    sb.append('"')
    sb.result()

  private def bool(value: Boolean): String = if value then "true" else "false"

  /** Deterministic number rendering: integral values in integer form, otherwise the platform
   *  shortest round-trip decimal. Values here are validated finite and >= 0. */
  private def num(value: Double): String =
    if value == math.rint(value) && math.abs(value) < 9.007199254740992E15
    then value.toLong.toString
    else value.toString