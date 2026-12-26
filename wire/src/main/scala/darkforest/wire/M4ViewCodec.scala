package darkforest.wire

import darkforest.core.RunInfo
import darkforest.screen.m4.M4Filters

/**
 * Strict codec for the M4-F2 additive READ shapes on the M2 family
 * (wire/m4-contract.md §8): the optional `m2.watch` filter `view`
 * ([[darkforest.screen.m4.M4Filters.State]]) and the optional
 * [[darkforest.core.RunInfo]] node summary `info`.
 *
 * These helpers are called by [[M2Codec]] (which owns the frame preflight:
 * [[WireCodec.parseObject]] already rejects duplicate object keys at ANY depth
 * and the strict version literal, so nested view/info duplicates are refused
 * there). Decode never throws: every failure is a [[WireError]].
 *
 * Strictness pins (draft contract §8.2):
 *  - CLOSED key sets per shape; every field of [[M4Filters.State]] /
 *    [[RunInfo]] is required (unknown keys — including any client-supplied
 *    clock/`now` — are refused);
 *  - the view carries NO client time source: `time` is a closed
 *    all/last/custom shape in SECONDS only (relative duration or explicit
 *    epoch-second range);
 *  - bounds: search ≤ [[M4Filters.MaxSearchLength]]; each exclusion set
 *    ≤ 64 non-empty entries of ≤ 64 chars; `last` duration in
 *    1..[[Limits.MaxDurationSeconds]]; custom range finite, non-negative,
 *    from ≤ to, within the 2^53 safe-integer bound; RunInfo numerics are
 *    finite, non-negative and within the 2^53 bound (null optionals);
 *  - the ENCODER emits the frozen keys only when the value is non-default
 *    (the callers in [[M2Codec]] omit `view`/`rich`/`info` entirely when
 *    `None`/`false`/`None`), so M1–M3 JSON stays byte-identical.
 */
object M4ViewCodec:

  import WireCodec.{asText, exact, fieldsOf}

  /** Explicit wire bounds for the additive read shapes. */
  object Limits:
    /** Max rolling `last` duration in seconds (one year; longer windows are
     *  expressed as an explicit custom range). */
    val MaxDurationSeconds: Long = 31536000L
    /** Max exclusion-set size (mirrors `M4Filters.State`'s own require). */
    val MaxExcludedEntries: Int = 64
    /** Max chars of one exclusion-set entry. */
    val MaxEntryChars: Int = 64
    /** Max chars of the search needle (mirrors `M4Filters.MaxSearchLength`). */
    val MaxSearchChars: Int = M4Filters.MaxSearchLength
    /** Max chars of workspace / state / badge / activity strings. */
    val MaxTextChars: Int = 64
    val MaxStateChars: Int = 32
    /** 2^53: the exact Double integer bound (same discipline as
     *  `StrictJson`'s unsafe-number refusal). */
    val MaxSafeMagnitude: Double = 9007199254740992.0

  private val workspaceId = """[A-Za-z0-9._:-]+""".r

  // ------------------------------------------------------------------ view (M2ClientFrame.Watch.view)

  /** Decode the optional `view` object into the pure [[M4Filters.State]].
   *  Bounds are validated BEFORE construction (the State `require`s must
   *  never throw inside a decoder). */
  def decodeView(value: ujson.Value): Either[WireError, M4Filters.State] =
    fieldsOf(value, "(view)").flatMap { fields =>
      exact(fields, Set("search", "excludedWorkspaces", "excludedOutcomes",
        "excludedActions", "failedOnly", "unclaimedOnly", "time")).flatMap { _ =>
        for
          search <- boundedText(fields, "search", Limits.MaxSearchChars, allowEmpty = true)
          excludedWorkspaces <- stringSet(fields("excludedWorkspaces"), "excludedWorkspaces")
          excludedOutcomes <- stringSet(fields("excludedOutcomes"), "excludedOutcomes")
          excludedActions <- stringSet(fields("excludedActions"), "excludedActions")
          failedOnly <- boolField(fields, "failedOnly")
          unclaimedOnly <- boolField(fields, "unclaimedOnly")
          time <- decodeTime(fields("time"))
          state = M4Filters.State(
            search = search,
            excludedWorkspaces = excludedWorkspaces,
            excludedOutcomes = excludedOutcomes,
            excludedActions = excludedActions,
            failedOnly = failedOnly,
            unclaimedOnly = unclaimedOnly,
            time = time,
          )
        yield state
      }
    }

  /** Closed time shape in seconds: `{"kind":"all"}`,
   *  `{"kind":"last","seconds":N}` (1..MaxDurationSeconds) or
   *  `{"kind":"custom","from":F,"to":T}` (finite, non-negative, F ≤ T).
   *  NO client clock/`now` field exists — unknown keys are refused. */
  private def decodeTime(value: ujson.Value): Either[WireError, M4Filters.TimeRange] =
    fieldsOf(value, "(time)").flatMap { fields =>
      val kind = asText(fields.getOrElse("kind", ujson.Null))
      kind match
        case Some("all") =>
          exact(fields, Set("kind")).map(_ => M4Filters.TimeRange.All)
        case Some("last") =>
          exact(fields, Set("kind", "seconds")).flatMap { _ =>
            positiveSeconds(fields, "seconds").map(d => M4Filters.TimeRange.Last(d))
          }
        case Some("custom") =>
          exact(fields, Set("kind", "from", "to")).flatMap { _ =>
            for
              from <- safeDouble(fields, "from")
              to <- safeDouble(fields, "to")
              _ <- Either.cond(from <= to, (), WireError.BadNumber("to"))
            yield M4Filters.TimeRange.Custom(from, to)
          }
        case _ => Left(WireError.BadOutcome(kind.getOrElse("")))
    }

  private def positiveSeconds(fields: Map[String, ujson.Value], key: String): Either[WireError, Long] =
    fields.get(key) match
      // Bounded before the Long conversion (the bound is far below 2^53, so
      // the integral Double is exactly representable and toLong is safe).
      case Some(n: ujson.Num)
        if !n.value.isInfinite && !n.value.isNaN && n.value == n.value.floor &&
          n.value >= 1 && n.value <= Limits.MaxDurationSeconds.toDouble =>
        Right(n.value.toLong)
      case Some(_) => Left(WireError.BadNumber(key))
      case None => Left(WireError.MissingKey(key))

  /** Finite, non-negative Double within the 2^53 exact-integer bound. */
  private def safeDouble(fields: Map[String, ujson.Value], key: String): Either[WireError, Double] =
    fields.get(key) match
      case Some(n: ujson.Num)
        if !n.value.isInfinite && !n.value.isNaN && n.value >= 0 &&
          n.value <= Limits.MaxSafeMagnitude =>
        Right(n.value)
      case Some(_) => Left(WireError.BadNumber(key))
      case None => Left(WireError.MissingKey(key))

  private def boolField(fields: Map[String, ujson.Value], key: String): Either[WireError, Boolean] =
    fields.get(key) match
      case Some(b: ujson.Bool) => Right(b.value)
      case Some(_) => Left(WireError.BadNumber(key))
      case None => Left(WireError.MissingKey(key))

  /** Bounded string; control characters always refused; emptiness optional. */
  private def boundedText(
      fields: Map[String, ujson.Value], key: String, max: Int, allowEmpty: Boolean,
  ): Either[WireError, String] =
    fields.get(key) match
      case None => Left(WireError.MissingKey(key))
      case Some(v) => asText(v).flatMap { s =>
        if s.length <= max && !s.exists(c => c < ' ' || c == '\u007f') &&
          (allowEmpty || s.nonEmpty)
        then Some(s) else None
      }.toRight(WireError.BadString(key, max))

  /** Exclusion set: ≤ 64 non-empty entries of ≤ 64 chars (duplicate entries
   *  collapse — the semantic carrier is a Set). */
  private def stringSet(value: ujson.Value, key: String): Either[WireError, Set[String]] =
    value match
      case arr: ujson.Arr if arr.value.length <= Limits.MaxExcludedEntries =>
        arr.value.foldLeft(Right(Set.empty[String]): Either[WireError, Set[String]]) { (acc, item) =>
          for
            a <- acc
            s <- item match
              case ujson.Str(v) =>
                if v.nonEmpty && v.length <= Limits.MaxEntryChars &&
                  !v.exists(c => c < ' ' || c == '\u007f')
                then Right(v) else Left(WireError.BadString(key, Limits.MaxEntryChars))
              case _ => Left(WireError.BadString(key, Limits.MaxEntryChars))
          yield a + s
        }
      case arr: ujson.Arr => Left(WireError.BadNumber(key))
      case _ => Left(WireError.NotObject)

  /** Encode the filter state. Deterministic: exclusion sets are emitted
   *  SORTED (a Set has no order; sorting keeps the JSON stable). */
  def encodeView(state: M4Filters.State): ujson.Obj =
    ujson.Obj(
      "search" -> ujson.Str(state.search),
      "excludedWorkspaces" -> ujson.Arr(state.excludedWorkspaces.toList.sorted.map(ujson.Str.apply)*),
      "excludedOutcomes" -> ujson.Arr(state.excludedOutcomes.toList.sorted.map(ujson.Str.apply)*),
      "excludedActions" -> ujson.Arr(state.excludedActions.toList.sorted.map(ujson.Str.apply)*),
      "failedOnly" -> ujson.Bool(state.failedOnly),
      "unclaimedOnly" -> ujson.Bool(state.unclaimedOnly),
      "time" -> encodeTime(state.time),
    )

  private def encodeTime(time: M4Filters.TimeRange): ujson.Obj = time match
    case M4Filters.TimeRange.All => ujson.Obj("kind" -> ujson.Str("all"))
    case M4Filters.TimeRange.Last(seconds) =>
      ujson.Obj("kind" -> ujson.Str("last"), "seconds" -> ujson.Num(seconds.toDouble))
    case M4Filters.TimeRange.Custom(from, to) =>
      ujson.Obj("kind" -> ujson.Str("custom"), "from" -> ujson.Num(from), "to" -> ujson.Num(to))

  // ------------------------------------------------------------------ info (M2NodeRecord.info)

  /** Decode the optional bounded public run summary. All ten fields are
   *  REQUIRED (null for the optionals); numerics are finite, non-negative
   *  and within the 2^53 bound. NEVER carries parent/conversation/born/
   *  profile/transcripts/raw producer ids (unrepresentable in [[RunInfo]]). */
  def decodeInfo(value: ujson.Value): Either[WireError, RunInfo] =
    fieldsOf(value, "(info)").flatMap { fields =>
      exact(fields, Set("workspace", "state", "activity", "badge",
        "used", "capacity", "input", "output", "runSeconds", "waitUntil")).flatMap { _ =>
        for
          workspace <- boundedText(fields, "workspace", Limits.MaxTextChars, allowEmpty = true)
          state <- boundedText(fields, "state", Limits.MaxStateChars, allowEmpty = true)
          activity <- optText(fields, "activity", Limits.MaxTextChars)
          badge <- boundedText(fields, "badge", Limits.MaxTextChars, allowEmpty = true)
          used <- optSafeNumber(fields, "used")
          capacity <- optSafeNumber(fields, "capacity")
          input <- optSafeNumber(fields, "input")
          output <- optSafeNumber(fields, "output")
          runSeconds <- optSafeNumber(fields, "runSeconds")
          waitUntil <- optSafeNumber(fields, "waitUntil")
        yield RunInfo(workspace, state, activity, badge, used, capacity, input, output, runSeconds, waitUntil)
      }
    }

  private def optText(fields: Map[String, ujson.Value], key: String, max: Int): Either[WireError, Option[String]] =
    fields.get(key) match
      case None => Right(None)
      case Some(ujson.Null) => Right(None)
      case Some(v) => asText(v).flatMap { s =>
        if s.nonEmpty && s.length <= max && !s.exists(c => c < ' ' || c == '\u007f') then Some(s) else None
      }.toRight(WireError.BadString(key, max)).map(Some(_))

  private def optSafeNumber(fields: Map[String, ujson.Value], key: String): Either[WireError, Option[Double]] =
    fields.get(key) match
      case None => Right(None)
      case Some(ujson.Null) => Right(None)
      case Some(n: ujson.Num)
        if !n.value.isInfinite && !n.value.isNaN && n.value >= 0 &&
          n.value <= Limits.MaxSafeMagnitude =>
        Right(Some(n.value))
      case Some(_) => Left(WireError.BadNumber(key))

  /** Encode the run summary: every key present, null optionals explicit. */
  def encodeInfo(info: RunInfo): ujson.Obj =
    def num(value: Option[Double]): ujson.Value = value match
      case Some(d) => ujson.Num(d)
      case None => ujson.Null
    ujson.Obj(
      "workspace" -> ujson.Str(info.workspace),
      "state" -> ujson.Str(info.state),
      "activity" -> (info.activity match
        case Some(a) => ujson.Str(a): ujson.Value
        case None => ujson.Null),
      "badge" -> ujson.Str(info.badge),
      "used" -> num(info.used),
      "capacity" -> num(info.capacity),
      "input" -> num(info.input),
      "output" -> num(info.output),
      "runSeconds" -> num(info.runSeconds),
      "waitUntil" -> num(info.waitUntil),
    )