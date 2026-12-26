package darkforest.wire

import darkforest.wire.ingest.StrictJson

/**
 * Strict codec for the additive M3 frame family (browser/m3-contract.md,
 * FROZEN). Reuses the M1 [[WireCodec]] structural helpers (exact keys,
 * duplicate-key rejection, bounded identifiers) so all three families share
 * one strictness standard. Decode never throws: every failure is a
 * [[WireError]].
 *
 * [[routesToM3]] is the single routing decision: a frame belongs to the M3
 * family exactly when its TOP-LEVEL `type` string starts with `m3.`. The scan
 * is string- and escape-aware and only looks at the top object, so an `m3.`
 * substring inside any payload can never misroute a frame.
 *
 * Strictness pins (contract §2/§3):
 *  - closed key sets per frame; unknown AND duplicate keys are refused;
 *  - NO client-supplied `actor` or `uuid` (server-supplied facts — an
 *    unexpected key by construction);
 *  - `canvasId` is exactly `canvas:` + a canonical lowercase UUID
 *    (36 chars, 8-4-4-4-12 hex) in EVERY phase;
 *  - `Rejected` is exactly commandId + code — no data leakage;
 *  - lengths bounded per `M3Protocol.Limits`.
 */
object M3Codec:

  import WireCodec.{bounded, exact, optBounded, str}

  /** Canonical lowercase UUID: 36 chars, 8-4-4-4-12 lowercase hex groups
   *  (the `java.util.UUID.toString()` shape — ONE exact definition shared
   *  with the store entry, `Creation.validateUuid`). */
  private val canonicalUuid =
    """[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}""".r

  /** The canonical conversation id shape: `canvas:<uuid>`. */
  private val canonicalCanvasId = ("canvas:" + canonicalUuid.toString).r

  private def isCanonicalCanvasId(s: String): Boolean = canonicalCanvasId.matches(s)

  private def isWorkspaceId(s: String): Boolean =
    s.nonEmpty && s.length <= M3Protocol.Limits.MaxWorkspace &&
      """[A-Za-z0-9._:-]+""".r.matches(s)

  // ------------------------------------------------------------------ routing

  /** Whether this JSON text is an M3-family frame (top-level `type` starts
   *  with `m3.`). Malformed text is NOT M3 (it fails the respective decoder). */
  def routesToM3(text: String): Boolean =
    topLevelType(text).exists(_.startsWith("m3."))

  /**
   * Minimal string-aware scan for the first top-level `"type": "<string>"`
   * pair (same discipline as [[M2Codec]]'s routing scan): only the top object
   * is inspected; nested strings, escapes and braces inside values can never
   * misroute. Returns None for malformed input, a non-string type value, or a
   * missing type key.
   */
  private def topLevelType(text: String): Option[String] =
    val n = text.length
    var i = 0
    var depth = 0
    var expectingKey = true
    var pendingKey: Option[String] = None
    var result: Option[String] = None
    def readString(): Option[String] =
      // Assumes text.charAt(i) == '"'; consumes the whole (escape-aware) string.
      val sb = new StringBuilder
      i += 1
      var done = false
      var escaped = false
      while i < n && !done do
        val c = text.charAt(i)
        if escaped then { sb.append(c); escaped = false }
        else if c == '\\' then escaped = true
        else if c == '"' then done = true
        else sb.append(c)
        i += 1
      Some(sb.toString)
    while i < n && result.isEmpty do
      text.charAt(i) match
        case '"' =>
          readString().foreach { s =>
            if depth == 1 then
              if expectingKey then { pendingKey = Some(s); expectingKey = false }
              else if pendingKey.contains("type") then result = Some(s)
          }
        case '{' => depth += 1; if depth == 1 then expectingKey = true
        case '}' => depth -= 1
        case '[' => depth += 1
        case ']' => depth -= 1
        // ':' does NOT change expectingKey: the string after a colon at
        // depth 1 is a VALUE, captured only when the pending key is "type".
        case ',' => if depth == 1 then expectingKey = true
        case _ => ()
      i += 1
    result

  // ------------------------------------------------------------------ decode: client

  def decodeClient(text: String): Either[WireError, M3ClientFrame] =
    parseFrame(text).flatMap { fields =>
      str(fields, "type") flatMap {
        case "m3.plant" =>
          // Closed set: NO actor, NO uuid — both are server-supplied; any
          // such key is an unexpected-key refusal by construction.
          exact(fields, Set("v", "type", "commandId", "workspace", "profile")).flatMap { _ =>
            for
              cid <- bounded(fields, "commandId", M3Protocol.Limits.MaxCommandId)
              ws <- bounded(fields, "workspace", M3Protocol.Limits.MaxWorkspace)
                .flatMap(w => if isWorkspaceId(w) then Right(w) else Left(WireError.BadId("workspace")))
              profile <- bounded(fields, "profile", M3Protocol.Limits.MaxProfile)
            yield M3ClientFrame.Plant(cid, ws, profile)
          }
        case "m3.status" =>
          exact(fields, Set("v", "type", "commandId")).flatMap { _ =>
            bounded(fields, "commandId", M3Protocol.Limits.MaxCommandId)
              .map(M3ClientFrame.Status.apply)
          }
        case other => Left(WireError.UnknownType(other))
      }
    }

  // ------------------------------------------------------------------ decode: server

  def decodeServer(text: String): Either[WireError, M3ServerFrame] =
    parseFrame(text).flatMap { fields =>
      str(fields, "type") flatMap {
        case "m3.choices" =>
          exact(fields, Set("v", "type", "choices")).flatMap { _ =>
            choiceArray(fields("choices")).map(M3ServerFrame.Choices.apply)
          }
        case "m3.result" =>
          exact(fields, Set("v", "type", "commandId", "phase", "canvasId",
            "workspace", "profile", "reason", "replayed")).flatMap { _ =>
            for
              cid <- bounded(fields, "commandId", M3Protocol.Limits.MaxCommandId)
              phase <- fields("phase") match
                case ujson.Str(v) => M3Phase.fromWire(v).toRight(WireError.BadOutcome(v))
                case _ => Left(WireError.BadString("phase", -1))
              canvas <- fields("canvasId") match
                case ujson.Str(v) if isCanonicalCanvasId(v) => Right(v)
                case _ => Left(WireError.BadId("canvasId"))
              ws <- bounded(fields, "workspace", M3Protocol.Limits.MaxWorkspace)
                .flatMap(w => if isWorkspaceId(w) then Right(w) else Left(WireError.BadId("workspace")))
              profile <- bounded(fields, "profile", M3Protocol.Limits.MaxProfile)
              reason <- optBounded(fields, "reason", M3Protocol.Limits.MaxReason)
              replayed <- fields("replayed") match
                case b: ujson.Bool => Right(b.value)
                case _ => Left(WireError.BadNumber("replayed"))
            yield M3ServerFrame.Result(cid, phase, canvas, ws, profile, reason, replayed)
          }
        case "m3.rejected" =>
          // No-disclosure refusal: EXACTLY commandId + code. Any other key
          // (workspace/profile/uuid/reason/...) is an unexpected-key refusal.
          exact(fields, Set("v", "type", "commandId", "code")).flatMap { _ =>
            for
              cid <- bounded(fields, "commandId", M3Protocol.Limits.MaxCommandId)
              code <- fields("code") match
                case ujson.Str(v) => M3RejectionCode.fromWire(v).toRight(WireError.BadOutcome(v))
                case _ => Left(WireError.BadString("code", -1))
            yield M3ServerFrame.Rejected(cid, code)
          }
        case other => Left(WireError.UnknownType(other))
      }
    }

  private def choiceArray(value: ujson.Value): Either[WireError, List[M3Choice]] =
    value match
      case arr: ujson.Arr if arr.value.length <= M3Protocol.Limits.MaxChoices =>
        arr.value.foldRight(Right(List.empty[M3Choice]): Either[WireError, List[M3Choice]]) {
          (item, acc) =>
            for
              a <- acc
              choice <- item match
                case obj: ujson.Obj =>
                  WireCodec.fieldsOf(obj, "(choice)").flatMap { cf =>
                    exact(cf, Set("workspace", "profile")).flatMap { _ =>
                      for
                        ws <- WireCodec.bounded(cf, "workspace", M3Protocol.Limits.MaxWorkspace)
                          .flatMap(w => if isWorkspaceId(w) then Right(w) else Left(WireError.BadId("workspace")))
                        profile <- WireCodec.bounded(cf, "profile", M3Protocol.Limits.MaxProfile)
                      yield M3Choice(ws, profile)
                    }
                  }
                case _ => Left(WireError.NotObject)
            yield choice :: a
        }
      case arr: ujson.Arr => Left(WireError.BadNumber("choices"))
      case _ => Left(WireError.BadString("choices", -1))

  // ------------------------------------------------------------------ shared frame parse

  /**
   * M3 preflight (browser/m3-contract.md §2, M3-G-R1): [[darkforest.wire.ingest.StrictJson]]
   * parses the frame STRICTLY first — duplicate object keys at ANY depth
   * (escaped alias keys like `"prof\u0069le"` decode to the same key and are
   * caught), lone/unpaired surrogates, embedded NUL, raw control characters,
   * malformed number grammar, unsafe integers, nesting deeper than
   * [[darkforest.wire.ingest.StrictJson.MaxDepth]] and trailing content are all
   * refused before any ujson value exists (the pinned ujson parser silently
   * keeps the last duplicate and cannot tell `1` from `1.0`). The AST is then
   * converted to ujson for the shared strict field decoders below.
   *
   * Version: the top-level `v` MUST be the integer literal `1` (uint shape —
   * a `JFloat` such as `1.0`, any other value, or a missing key is refused).
   */
  private def parseFrame(text: String): Either[WireError, Map[String, ujson.Value]] =
    import StrictJson.JValue.*
    StrictJson.parse(text) match
      case Left("duplicateKey") => Left(WireError.DuplicateKey("(frame)"))
      case Left(_) => Left(WireError.NotObject)
      case Right(JObj(entries)) =>
        entries.find(_._1 == "v") match
          case Some((_, JInt(false, "1"))) =>
            Right(entries.map { case (k, v) => k -> toJson(v) }.toMap)
          case Some((_, _)) => Left(WireError.VersionMismatch(-1))
          case None => Left(WireError.MissingKey("v"))
      case _ => Left(WireError.NotObject)

  /** AST → ujson conversion AFTER the strict preflight: every value is
   *  well-formed (finite floats, canonical bounded integers), so the shared
   *  WireCodec field helpers see exactly the M1/M2 strictness standard. M3
   *  frames carry no counters; integers here are the version literal only. */
  private def toJson(jv: StrictJson.JValue): ujson.Value =
    import StrictJson.JValue.*
    jv match
      case JNull => ujson.Null
      case JBool(b) => ujson.Bool(b)
      case JInt(false, digits) => ujson.Num(digits.toDouble)
      case JInt(true, digits) => ujson.Num(-digits.toDouble)
      case JFloat(d) => ujson.Num(d)
      case JStr(s) => ujson.Str(s)
      case JArr(items) => ujson.Arr(items.map(toJson)*)
      case JObj(entries) => ujson.Obj.from(entries.map { case (k, v) => k -> toJson(v) })

  // ------------------------------------------------------------------ encoding

  def encodeClient(frame: M3ClientFrame): String = frame match
    case M3ClientFrame.Plant(cid, ws, profile) =>
      render("m3.plant", "commandId" -> cid, "workspace" -> ws, "profile" -> profile)
    case M3ClientFrame.Status(cid) =>
      render("m3.status", "commandId" -> cid)

  def encodeServer(frame: M3ServerFrame): String = frame match
    case M3ServerFrame.Choices(choices) =>
      render("m3.choices", "choices" -> choices.map { c =>
        ujson.Obj("workspace" -> jsonValue(c.workspace), "profile" -> jsonValue(c.profile))
      })
    case M3ServerFrame.Result(cid, phase, canvas, ws, profile, reason, replayed) =>
      render("m3.result", "commandId" -> cid, "phase" -> M3Phase.wireKey(phase),
        "canvasId" -> canvas, "workspace" -> ws, "profile" -> profile,
        "reason" -> reason, "replayed" -> replayed)
    case M3ServerFrame.Rejected(cid, code) =>
      render("m3.rejected", "commandId" -> cid, "code" -> M3RejectionCode.wireKey(code))

  // ------------------------------------------------------------------ json helpers

  private def jsonValue(value: Any): ujson.Value = value match
    case s: String => ujson.Str(s)
    case i: Int => ujson.Num(i)
    case d: Double => ujson.Num(d)
    case b: Boolean => ujson.Bool(b)
    case None => ujson.Null
    case Some(inner) => jsonValue(inner)
    case v: ujson.Value => v
    case xs: Seq[?] => ujson.Arr(xs.map(jsonValue)*)
    case other => throw IllegalArgumentException(s"unsupported json value: $other")

  private def render(tpe: String, extra: (String, Any)*): String =
    val fields = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
    fields += "v" -> ujson.Num(Protocol.Version)
    fields += "type" -> ujson.Str(tpe)
    extra.foreach { case (k, v) => fields += k -> jsonValue(v) }
    ujson.Obj.from(fields).render()
