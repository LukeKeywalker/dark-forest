package darkforest.core.ingest

import darkforest.core.{ConversationId, ReadPolicy}

/**
 * M4-G1 — the bounded PUBLIC rich-history projection (M3 ingest events → wire rows).
 *
 * Behavior source of truth (read for semantics only, synthetic data): `darkforest/web/
 * history.py` (`history_rows`) — newest-first event rows with targeted diagnostic joins
 * (failure reasons on failed outcomes, tool details on tool errors, wait timeouts on
 * coordination rows) and the public tool-label fallback.
 *
 * Boundaries and guarantees:
 *  - PURE and cross-built (JVM+JS): folds ONE bounded page of already-fetched rows. It
 *    never queries, never persists and never materializes anything beyond its input page
 *    (the interpreter supplies set-based indexed queries — PG plan in
 *    tools/engine/m4-history.md §5 — and the core bound [[MaxInputRows]] fails closed);
 *  - public surface only: each output [[HistoryEvent]] carries the opaque positive decimal
 *    bridge seq (`node_events.seq` string — NEVER a raw producer event id), the source
 *    time, the wire kind and the bounded safe public JSON of [[IngestProjection.
 *    publicEventData]] SAFELY EXTENDED with the joined closed-vocabulary keys. Transcript
 *    text, source evidence, call/target/related digests, conversation ids, paths,
 *    assignment/profile/metadata details and any free text are UNREPRESENTABLE here;
 *  - no unbounded materialization: join maps live only for this call and are keyed by the
 *    page contents alone; output size is bounded by the emitted candidate count.
 *
 * Additive to M1/M2/M3: reuses `IngestProjection.publicEventData` and the typed `Model`
 * vocabulary by import only; NOTHING existing is changed (the wire-string table below is a
 * deliberate private mirror of IngestProjection's closed table — a later integration may
 * factor it out without a behavior change; tests pin the exact strings).
 */
object RichHistory:

  /** Caller errors only (a malformed bridge seq or an oversized page is an interpreter
   *  bug, never attacker input). Carries closed reason text — no event payloads. */
  final class RichHistoryError(message: String) extends RuntimeException(message)

  /** Emitted candidates per page: the legacy window is `LIMIT 100` (history.py). */
  val MaxPageRows: Int = 100

  /** Hard core bound on the TOTAL input page (candidates + join material). Exceeding it is
   *  refused: the interpreter must page with set-based indexed SQL instead of materializing. */
  val MaxInputRows: Int = 1000

  /**
   * M4-G3: per-KIND cap for TARGETED join material. Joins are no longer "the N most recent
   * rows of a kind": each store fetches only the rows that TARGET a selected page row
   * (diagnostics whose `outcome_id` is a page failed outcome; tool diagnostics whose
   * `tool_event_id` is a page tool error; wait timings whose `related` is a page
   * coordination event), each bucket bounded by this cap and the COMBINED join material
   * trimmed so `candidates ++ joins` never exceeds [[MaxInputRows]]. Unrelated
   * heartbeat/usage rows are never join material at all.
   */
  val MaxJoinRows: Int = 200

  /**
   * One public history row. `eventSeq` is the opaque positive decimal bridge seq string
   * (digits, 1..18, no leading zeros — the same canonical shape the explanation API keys
   * on); `sourceTime` carries the STORAGE unit epoch MILLISECONDS on every EMITTED public
   * row ([[toHistoryPage]] re-anchors each row to its BRIDGE row, whose `sourceTime` is
   * millis; the producer's epoch SECONDS are converted once at ingest by
   * [[darkforest.core.ingest.IngestProjection.millisOf]] — [[project]]'s intermediate
   * rows temporarily hold producer seconds and are internal, never emitted);
   * `kind` the wire kind string; `data`
   * the bounded safe public JSON object (fixed key order).
   */
  final case class HistoryEvent(
      eventSeq: String,
      sourceTime: Double,
      kind: String,
      data: String)

  /**
   * One input row: the bridge seq plus the validated ingest event. Source time is
   * `event.t`; the raw producer id (`event.id`) is used ONLY for the internal newest-first
   * tie-break (Python `ORDER BY t DESC, id DESC`) and NEVER appears in output.
   */
  final case class SourceRow(eventSeq: String, event: IngestEvent)

  /**
   * One materialized BRIDGE row (`node_events`) for an ingest event: the derived opaque
   * `seq` (the positive decimal identity surfaced as [[HistoryEvent.eventSeq]] / the M2
   * `HistoryEvent.seq`), the millis `sourceTime`, and the producer event id (INTERNAL only —
   * it keys the typed payload lookup and is never emitted).
   */
  final case class BridgeRow(seq: Long, sourceTime: Long, producerEventId: String)

  /**
   * M4-G2: map ONE bounded raw bridge window + the projection output into the shared
   * [[darkforest.core.HistoryPage]] shape (same type/cursor discipline as `readHistory`).
   *
   * `bridgeWindow` is the RAW keyset window (already `limit + 1` lookahead, ordered newest
   * first by `(sourceTime DESC, seq DESC)`); `projected` is [[RichHistory.project]]'s output
   * over the page's typed events. Emitted rows are re-anchored to BRIDGE order (the keyset
   * order — deterministic, source-clock newest first with the derived `seq` tie-break), and
   * the next cursor is the LAST RAW bridge row of the window (even when that row itself was
   * a join-only kind that never emitted): paging then never duplicates or skips a row.
   */
  def toHistoryPage(
      conversationId: ConversationId,
      head: Long,
      scope: String,
      bounded: Int,
      bridgeWindow: List[BridgeRow],
      projected: List[HistoryEvent],
  ): darkforest.core.HistoryPage =
    val emittedByProducer =
      scala.collection.mutable.Map.empty[String, HistoryEvent]
    projected.foreach(p => emittedByProducer.update(p.eventSeq, p))
    val window = bridgeWindow.take(bounded)
    val rows = List.newBuilder[darkforest.core.HistoryEvent]
    window.foreach { b =>
      emittedByProducer.get(b.seq.toString).foreach { p =>
        rows += darkforest.core.HistoryEvent(
          seq = b.seq,
          conversationId = conversationId,
          sourceTime = b.sourceTime,
          kind = p.kind,
          data = p.data,
        )
      }
    }
    val hasMore = bridgeWindow.length > bounded
    darkforest.core.HistoryPage(
      events = rows.result(),
      nextCursor =
        if hasMore && window.nonEmpty then
          // §6 (M4-G4 corrected): the cursor is the LAST DELIVERED window row — the next
          // keyset is strictly older, so a silent (join-only) delivered row still advances
          // (no rescan loop) and the lookahead row is NEVER skipped (no gaps).
          Some(ReadPolicy.encodeHistoryCursor(scope, window.last.sourceTime, window.last.seq))
        else None,
      hasMore = hasMore,
      head = head,
    )


  // ------------------------------------------------------------------ bridge seq shape

  /** Opaque positive decimal seq: digits only, 1..18 chars, no leading zeros
   *  ("0"/"01"/"+1" invalid). Mirrors the explanation API's canonical seq shape. */
  object HistoryEventSeq:
    val MaxLength: Int = 18

    def isValid(value: String): Boolean =
      value.nonEmpty && value.length <= MaxLength &&
        value.forall(c => c >= '0' && c <= '9') &&
        value.head != '0'

  // ------------------------------------------------------------------ wire mirror
  // Private mirror of IngestProjection's CLOSED failure-code table (no existing file
  // edited). Pinned exactly in RichHistorySpec.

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

  private val ToolNameUnknown: String = "Unknown tool"
  private val ToolReasonExit: String = "The command returned a nonzero exit code."

  /** Kinds consumed as join material (or never public) — NEVER emitted rows
   *  (Python: `kind != 'usage'`, heartbeat excluded from the window, diagnostic /
   *  tool diagnostic / wait timing are joins only). */
  private def isJoinOnly(kind: EventKind): Boolean =
    kind == EventKind.Heartbeat || kind == EventKind.Usage ||
      kind == EventKind.Diagnostic || kind == EventKind.ToolDiagnostic ||
      kind == EventKind.WaitTiming

  // ------------------------------------------------------------------ join ranks

  /** An explicit provider reason outranks a generic prompt error/unknown even if the
   *  wrapper reported the generic one later; presence of `reset_at` breaks the next tie
   *  (history.py rank tuple). */
  private def reasonRank(d: EventData.DiagnosticDetail): (Boolean, Boolean) =
    (d.code != FailureCode.Unknown && d.code != FailureCode.PromptError, d.resetAt.isDefined)

  /** Tuple-boolean `<=` (lexicographic) WITHOUT the Ordering implicit-extension import. */
  private def rankLE(a: (Boolean, Boolean), b: (Boolean, Boolean)): Boolean =
    if a._1 != b._1 then a._1 < b._1 else a._2 <= b._2

  /** The tool detail fold (history.py setdefault/replace semantics), keyed by the tool
   *  event digest — INTERNAL only, the digest never reaches output. */
  private final class ToolDetailFold:
    var toolName: Option[String] = None
    var toolReason: Option[String] = None
    var exitCode: Option[Int] = None

    def absorb(d: EventData.ToolDiagnostic): Unit =
      // Rows arrive newest first: the first NON-unknown name wins; a concrete reason
      // replaces an absent one or the generic exit-code reason; exit code keeps first.
      if toolName.isEmpty && d.toolName != ToolNameUnknown then toolName = Some(d.toolName)
      if d.toolReason.isDefined && (toolReason.isEmpty || toolReason.contains(ToolReasonExit)) then
        toolReason = d.toolReason
      if exitCode.isEmpty then exitCode = d.exitCode

  // ------------------------------------------------------------------ safe JSON extension

  /** Splice closed-vocabulary key/value pairs into a bounded safe JSON object produced by
   *  [[IngestProjection.publicEventData]]. The base is a deterministic non-empty object
   *  string ending in `}`; values here come ONLY from closed enum wire tables and
   *  validated numbers, so the splice cannot introduce free text or unescaped payloads. */
  private def extend(base: String, pairs: List[(String, String)]): String =
    if pairs.isEmpty then base
    else
      val body = base.substring(0, base.length - 1) // drop the closing '}'
      val sb = new StringBuilder(body)
      // The base was "{}" exactly when its body is just '{': the first pair needs no comma.
      var first = body.length == 1
      pairs.foreach { (k, v) =>
        if !first then sb.append(',')
        sb.append('"').append(k).append("\":").append(v)
        first = false
      }
      sb.append('}')
      sb.result()

  private def numStr(value: Double): String =
    if value == math.rint(value) && math.abs(value) < 9.007199254740992E15
    then value.toLong.toString
    else value.toString

  // ------------------------------------------------------------------ projection

  /**
   * Fold ONE bounded page into public history rows, newest first by `(source time,
   * producer event id)` — the internal tie-break only; raw ids never surface.
   *
   * `toolLabelOf` resolves the bounded public tool-label fallback for activity/tool rows
   * that carry no name yet (the interpreter's first-seen-wins HISTORY_DETAILS lookup);
   * it returns `None` when no public label exists.
   *
   * Fails closed ([[RichHistoryError]]) on: an invalid bridge seq, a non-positive or
   * non-finite source time, or an input page larger than [[MaxInputRows]].
   */
  def project(
      page: List[SourceRow],
      toolLabelOf: EventId => Option[String] = _ => None,
  ): List[HistoryEvent] =
    if page.size > MaxInputRows then
      throw new RichHistoryError(s"rich history page exceeds $MaxInputRows input rows")

    // Validate + normalize order: newest first by (t DESC, event id DESC) — the exact
    // legacy `ORDER BY t DESC, id DESC`.
    val rows = page.map { row =>
      if !HistoryEventSeq.isValid(row.eventSeq) then
        throw new RichHistoryError("rich history bridge seq must be an opaque positive decimal string")
      val t = row.event.t
      if !t.isFinite || t <= 0.0 then
        throw new RichHistoryError("rich history source time must be positive and finite")
      (row, t)
    }
    val sorted = rows.sortWith { (a, b) =>
      if a._2 != b._2 then a._2 > b._2
      else if a._1.event.id.value != b._1.event.id.value then
        a._1.event.id.value > b._1.event.id.value
      else false
    }
    val ordered = sorted.map(_._1)

    // Pass 1: consume join material (newest first — the rank rules depend on it).
    val reasons =
      scala.collection.mutable.Map.empty[String, ((Boolean, Boolean), EventData.DiagnosticDetail)]
    val waitTimeouts = scala.collection.mutable.Map.empty[String, Long]
    val toolDetails = scala.collection.mutable.Map.empty[String, ToolDetailFold]
    ordered.foreach: row =>
      row.event.data match
        case d: EventData.DiagnosticDetail =>
          val rank = reasonRank(d)
          reasons.get(d.outcomeId) match
            // Strict replace: on an equal rank the NEWER row (seen first) is kept.
            case Some((stored, _)) if rankLE(rank, stored) => ()
            case _                                   => reasons.update(d.outcomeId, (rank, d))
        case EventData.WaitTiming(_, related, _, timeoutMs) =>
          timeoutMs.foreach(t => waitTimeouts.update(related, t))
        case d: EventData.ToolDiagnostic =>
          toolDetails.getOrElseUpdate(d.toolEventId, new ToolDetailFold).absorb(d)
        case _ => ()

    // Pass 2: emit (join material never emits), merge joined closed keys, apply the
    // public tool-label fallback.
    val emitted = List.newBuilder[HistoryEvent]
    ordered.foreach: row =>
      val e = row.event
      if !isJoinOnly(e.kind) then
        var merged = List.empty[(String, String)]
        var toolLabelKnown = e.data match
          case EventData.Fields(_, labels) => labels.toolLabel.isDefined
          case _                           => false
        val failedOutcome = e.kind == EventKind.Outcome && (e.data match
          case EventData.Fields(f, _) => f.state.contains(RunState.Failed)
          case _                      => false)
        val toolError = e.kind == EventKind.ToolError
        val coordination = e.kind == EventKind.Coordination

        if failedOutcome then
          reasons.get(e.id.value).foreach: (_, d) =>
            merged :+= ("failure_code" -> ('"' + failureCodeWire(d.code) + '"'))
            if d.reason == d.code.text then
              merged :+= ("failure_reason" -> ('"' + d.reason + '"'))
            d.resetAt.foreach(r => merged :+= ("reset_at" -> numStr(r)))

        if toolError then
          toolDetails.get(e.id.value).foreach: detail =>
            detail.toolName.foreach(n => merged :+= ("tool_name" -> ('"' + n + '"')))
            detail.toolReason.foreach(r => merged :+= ("tool_reason" -> ('"' + r + '"')))
            detail.exitCode.foreach(c => merged :+= ("exit_code" -> numStr(c.toDouble)))
            if detail.toolName.exists(_ != ToolNameUnknown) then toolLabelKnown = true

        // Wait-timeout join: coordination rows keyed by their OWN event id (history.py
        // joins the wait-timing `related` digest — the coordination event id — onto the
        // coordination row).
        if coordination then
          waitTimeouts.get(e.id.value).foreach(t =>
            merged :+= ("timeout_ms" -> numStr(t.toDouble)))

        // Public tool-label fallback (history.py): activity "tool" rows and tool errors
        // without a resolved name; never overwrite an existing label.
        val needsLabel = !toolLabelKnown && (e.data match
          case EventData.Fields(f, _) =>
            (e.kind == EventKind.Activity && f.activity.contains(RunActivity.Tool)) ||
            (toolError && !merged.exists(_._1 == "tool_name"))
          case _ => false)
        if needsLabel then
          toolLabelOf(e.id).foreach(label =>
            merged :+= ("tool_label" -> ('"' + label + '"')))

        emitted += HistoryEvent(
          eventSeq = row.eventSeq,
          sourceTime = e.t,
          kind = IngestProjection.wireKind(e.kind),
          data = extend(IngestProjection.publicEventData(e), merged))
    emitted.result()