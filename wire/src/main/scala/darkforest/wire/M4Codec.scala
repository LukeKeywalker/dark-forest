package darkforest.wire

import darkforest.core.{ManageAction, ManageJobState, ManageOutcome, MyClaimState}
import darkforest.core.management.{ExplanationEventSeq, ExplanationRefusal, ExplanationState}
import darkforest.wire.ingest.StrictJson

/**
 * Strict codec for the additive M4 frame family (DRAFT contract:
 * wire/m4-contract.md). Reuses the M1 [[WireCodec]] structural helpers and the
 * [[darkforest.wire.ingest.StrictJson]] preflight (the M3-G-R1 discipline:
 * duplicate keys at ANY depth, lone surrogates, embedded NUL, raw control
 * characters, malformed number grammar, unsafe integers, deep nesting and
 * trailing content are refused BEFORE any value exists) so all families share
 * one strictness standard. Decode never throws: every failure is a
 * [[WireError]].
 *
 * [[routesToM4]] is the single routing decision: a frame belongs to the M4
 * family exactly when its TOP-LEVEL `type` string starts with `m4.`. The scan
 * is string- and escape-aware and only looks at the top object, so an `m4.`
 * substring inside any payload can never misroute a frame.
 *
 * Strictness pins (draft contract §2/§3):
 *  - closed key sets per frame; unknown AND duplicate keys are refused;
 *  - NO client-supplied `actor`, `grant` or `enabled` (server-supplied facts —
 *    an unexpected key by construction);
 *  - ids use the strict [[Validate]] node/conversation shapes; workspace ids
 *    use the M3 identifier charset; every 64-bit revision is a canonical
 *    decimal STRING ([[Counter]]) — never a JSON number;
 *  - `eventSeq` is the opaque decimal `node_events.seq` shape
 *    ([[ExplanationEventSeq]]): digits, 1..18, no leading zeros — raw producer
 *    ids are refused;
 *  - manage batches are 1..32 unique pinned targets
 *    ([[M4Protocol.Limits.MaxTargets]]); `myClaims` limits are 1..100;
 *  - `myClaims` rows are active/archived ONLY — a `deleted` state is refused
 *    (no deleted disclosures);
 *  - report bounds mirror the core hard ceilings ([[ExplanationBounds]]);
 *  - `Refused` is exactly commandId + code — no data leakage.
 */
object M4Codec:

  import StrictJson.JValue // the AST type itself
  import StrictJson.JValue.* // its cases (JStr/JObj/JArr/JInt/JBool/JNull)

  private type Fields = Map[String, JValue]

  private val workspaceId = """[A-Za-z0-9._:-]+""".r

  // ------------------------------------------------------------------ routing

  /** Whether this JSON text is an M4-family frame (top-level `type` starts
   *  with `m4.`). Malformed text is NOT M4 (it fails the respective decoder). */
  def routesToM4(text: String): Boolean =
    topLevelType(text).exists(_.startsWith("m4."))

  /**
   * Minimal string-aware scan for the first top-level `"type": "<string>"`
   * pair (same discipline as [[M3Codec]]'s routing scan): only the top object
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
    def readString(): String =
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
      sb.toString
    while i < n && result.isEmpty do
      text.charAt(i) match
        case '"' =>
          val s = readString()
          if depth == 1 then
            if expectingKey then { pendingKey = Some(s); expectingKey = false }
            else if pendingKey.contains("type") then result = Some(s)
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

  // ------------------------------------------------------------------ field helpers

  private def asText(value: JValue): Option[String] = value match
    case JStr(s) => Some(s)
    case _ => None

  private def exact(fs: Fields, allowed: Set[String]): Either[WireError, Unit] =
    val missing = allowed -- fs.keySet
    val unexpected = fs.keySet -- allowed
    if missing.nonEmpty then Left(WireError.MissingKey(missing.toSeq.sorted.mkString(",")))
    else if unexpected.nonEmpty then Left(WireError.UnexpectedKey(unexpected.toSeq.sorted.mkString(",")))
    else Right(())

  /** Closed key set with a REQUIRED subset: the remaining allowed keys are
   *  optional (absent = None; the encoders omit them when empty). Unknown
   *  keys are still refused. */
  private def exactWith(fs: Fields, required: Set[String], allowed: Set[String]): Either[WireError, Unit] =
    val missing = required -- fs.keySet
    val unexpected = fs.keySet -- allowed
    if missing.nonEmpty then Left(WireError.MissingKey(missing.toSeq.sorted.mkString(",")))
    else if unexpected.nonEmpty then Left(WireError.UnexpectedKey(unexpected.toSeq.sorted.mkString(",")))
    else Right(())

  private def strField(fs: Fields, key: String, max: Int): Either[WireError, String] =
    fs.get(key) match
      case None => Left(WireError.MissingKey(key))
      case Some(v) => asText(v)
        .flatMap(s => Validate.bounded(s, max).map(_ => s))
        .toRight(WireError.BadString(key, max))

  private def optStrField(fs: Fields, key: String, max: Int): Either[WireError, Option[String]] =
    fs.get(key) match
      case None => Right(None)
      case Some(JNull) => Right(None)
      case Some(v) => asText(v)
        .flatMap(s => Validate.bounded(s, max).map(_ => s))
        .toRight(WireError.BadString(key, max))
        .map(Some(_))

  /** Strict node/conversation id shape (the shared [[Validate]] rule —
   *  `[A-Za-z0-9._:-]{1,180}` plus the three exceptional producer prefixes). */
  private def idField(fs: Fields, key: String): Either[WireError, String] =
    fs.get(key) match
      case None => Left(WireError.MissingKey(key))
      case Some(v) => asText(v).flatMap(Validate.nodeId(_)).toRight(WireError.BadId(key))

  private def optIdField(fs: Fields, key: String): Either[WireError, Option[String]] =
    fs.get(key) match
      case None => Right(None)
      case Some(JNull) => Right(None)
      case Some(v) => asText(v).flatMap(Validate.nodeId(_)).toRight(WireError.BadId(key)).map(Some(_))

  /** Canonical decimal STRING counter (never a JSON number — exact 64-bit). */
  private def counterField(fs: Fields, key: String): Either[WireError, Counter] =
    fs.get(key) match
      case None => Left(WireError.MissingKey(key))
      case Some(v) => asText(v).flatMap(Counter.of(_)).toRight(WireError.BadCounter(key))

  /** Non-negative bounded integer in INTEGER literal form only (`5.0`, `"+1"`
   *  and any other shape are refused — the AST keeps the forms apart). */
  private def boundedIntField(fs: Fields, key: String, min: Int, max: Int): Either[WireError, Int] =
    fs.get(key) match
      case Some(JInt(false, digits)) if digits.length <= 9 =>
        val n = digits.toInt
        if n >= min && n <= max then Right(n) else Left(WireError.BadInt(key))
      case Some(_) => Left(WireError.BadInt(key))
      case None => Left(WireError.MissingKey(key))

  private def boolField(fs: Fields, key: String): Either[WireError, Boolean] =
    fs.get(key) match
      case Some(JBool(b)) => Right(b)
      case Some(_) => Left(WireError.BadNumber(key))
      case None => Left(WireError.MissingKey(key))

  /** Closed-vocabulary string field; core `fromWireKey` throws on unknown
   *  keys, so the throw is caught and answered as a [[WireError]]. */
  private def enumField[A](fs: Fields, key: String, fromWire: String => A): Either[WireError, A] =
    fs.get(key) match
      case None => Left(WireError.MissingKey(key))
      case Some(v) => asText(v) match
        case None => Left(WireError.BadString(key, -1))
        case Some(w) =>
          scala.util.Try(fromWire(w)).toOption.toRight(WireError.BadOutcome(w))

  private def workspaceField(fs: Fields, key: String): Either[WireError, String] =
    strField(fs, key, M4Protocol.Limits.MaxWorkspace)
      .flatMap(w => if workspaceId.matches(w) then Right(w) else Left(WireError.BadId(key)))

  // ------------------------------------------------------------------ decode: client

  def decodeClient(text: String): Either[WireError, M4ClientFrame] =
    parseFrame(text).flatMap { fs =>
      strField(fs, "type", 32) flatMap {
        case "m4.manage" =>
          // Closed set: NO actor, NO grant, NO enabled — server-supplied facts.
          exact(fs, Set("v", "type", "commandId", "action", "targets")).flatMap { _ =>
            for
              cid <- strField(fs, "commandId", M4Protocol.Limits.MaxCommandId)
              action <- enumField(fs, "action", ManageAction.fromWireKey)
              targets <- targetArray(fs.getOrElse("targets", JNull))
            yield M4ClientFrame.Manage(cid, action, targets)
          }
        case "m4.manageStatus" =>
          exact(fs, Set("v", "type", "commandId")).flatMap { _ =>
            strField(fs, "commandId", M4Protocol.Limits.MaxCommandId)
              .map(M4ClientFrame.ManageStatus.apply)
          }
        case "m4.myClaims" =>
          // afterConversationId / correlation are OPTIONAL (absent or null).
          exactWith(fs, Set("v", "type", "limit"),
            Set("v", "type", "afterConversationId", "limit", "correlation")).flatMap { _ =>
            for
              after <- optIdField(fs, "afterConversationId")
              limit <- boundedIntField(fs, "limit", 1, M4Protocol.Limits.MaxClaimsPage)
              correlation <- optStrField(fs, "correlation", M4Protocol.Limits.MaxCorrelation)
            yield M4ClientFrame.MyClaims(after, limit, correlation)
          }
        case "m4.explain" =>
          exact(fs, Set("v", "type", "commandId", "conversationId", "nodeId", "eventSeq")).flatMap { _ =>
            for
              cid <- strField(fs, "commandId", M4Protocol.Limits.MaxCommandId)
              conv <- idField(fs, "conversationId")
              node <- idField(fs, "nodeId")
              seq <- fs.get("eventSeq") match
                case None => Left(WireError.MissingKey("eventSeq"))
                case Some(JStr(s)) if ExplanationEventSeq.isValid(s) => Right(s)
                case Some(_) => Left(WireError.BadId("eventSeq"))
            yield M4ClientFrame.Explain(cid, conv, node, seq)
          }
        case "m4.explainStatus" =>
          exact(fs, Set("v", "type", "commandId")).flatMap { _ =>
            strField(fs, "commandId", M4Protocol.Limits.MaxCommandId)
              .map(M4ClientFrame.ExplainStatus.apply)
          }
        case other => Left(WireError.UnknownType(other))
      }
    }

  /** 1..32 pinned targets, request order preserved; duplicate conversation
   *  ids are refused at the wire boundary (core refuses them too — an
   *  ambiguous batch never reaches the store). */
  private def targetArray(value: JValue): Either[WireError, List[M4Target]] =
    value match
      case JArr(items)
        if items.nonEmpty && items.length <= M4Protocol.Limits.MaxTargets =>
        items.foldRight(Right(List.empty[M4Target]): Either[WireError, List[M4Target]]) {
          (item, acc) =>
            for
              a <- acc
              t <- item match
                case JObj(entries) =>
                  val tf = entries.toMap
                  exact(tf, Set("conversationId", "observedRev")).flatMap { _ =>
                    for
                      conv <- idField(tf, "conversationId")
                      rev <- counterField(tf, "observedRev")
                    yield M4Target(conv, rev)
                  }
                case _ => Left(WireError.NotObject)
              // Duplicate conversation ids are refused at the wire boundary
              // (the core refuses them too — an ambiguous batch never reaches
              // the store).
              _ <-
                if a.exists(_.conversationId == t.conversationId) then
                  Left(WireError.BadId("conversationId"))
                else Right(())
            yield t :: a
        }
      case JArr(_) => Left(WireError.BadInt("targets"))
      case _ => Left(WireError.NotObject)

  // ------------------------------------------------------------------ decode: server

  def decodeServer(text: String): Either[WireError, M4ServerFrame] =
    parseFrame(text).flatMap { fs =>
      strField(fs, "type", 32) flatMap {
        case "m4.capabilities" =>
          exact(fs, Set("v", "type", "manageEnabled", "manageGranted", "explainEnabled")).flatMap { _ =>
            for
              me <- boolField(fs, "manageEnabled")
              mg <- boolField(fs, "manageGranted")
              ee <- boolField(fs, "explainEnabled")
            yield M4ServerFrame.Capabilities(M4Capabilities(me, mg, ee))
          }
        case "m4.manageResult" =>
          exact(fs, Set("v", "type", "commandId", "action", "replayed", "results")).flatMap { _ =>
            for
              cid <- strField(fs, "commandId", M4Protocol.Limits.MaxCommandId)
              action <- enumField(fs, "action", ManageAction.fromWireKey)
              replayed <- boolField(fs, "replayed")
              results <- resultArray(fs.getOrElse("results", JNull))
            yield M4ServerFrame.ManageResult(cid, action, replayed, results)
          }
        case "m4.claims" =>
          // correlation is OPTIONAL (absent or null; echoed when the request carried one).
          exactWith(fs, Set("v", "type", "claims"),
            Set("v", "type", "correlation", "claims")).flatMap { _ =>
            for
              correlation <- optStrField(fs, "correlation", M4Protocol.Limits.MaxCorrelation)
              claims <- claimArray(fs.getOrElse("claims", JNull))
            yield M4ServerFrame.Claims(correlation, claims)
          }
        case "m4.explainResult" =>
          // state / refusal / report are OPTIONAL keys; the closed combination
          // rules below decide which MUST be present per outcome.
          exactWith(fs, Set("v", "type", "commandId", "outcome", "replayed"),
            Set("v", "type", "commandId", "outcome", "replayed", "state",
              "refusal", "report")).flatMap { _ =>
            for
              cid <- strField(fs, "commandId", M4Protocol.Limits.MaxCommandId)
              outcome <- fs.get("outcome") match
                case None => Left(WireError.MissingKey("outcome"))
                case Some(JStr(w)) =>
                  M4ExplainOutcome.fromWire(w).toRight(WireError.BadOutcome(w))
                case Some(_) => Left(WireError.BadString("outcome", -1))
              replayed <- boolField(fs, "replayed")
              state <- optEnumField(fs, "state", ExplanationState.fromWireKey)
              refusal <- optEnumField(fs, "refusal", ExplanationRefusal.fromWireKey)
              report <- optReportField(fs, "report")
              // Closed combination rules — no half-typed disclosure.
              checked <- outcome match
                case M4ExplainOutcome.Reserved =>
                  if state.isEmpty then Left(WireError.MissingKey("state"))
                  else if report.isEmpty && state.contains(ExplanationState.Ready) then
                    Left(WireError.MissingKey("report"))
                  else if report.isDefined && !state.contains(ExplanationState.Ready) then
                    Left(WireError.UnexpectedKey("report"))
                  else if refusal.isDefined then Left(WireError.UnexpectedKey("refusal"))
                  else Right(())
                case M4ExplainOutcome.Refused =>
                  if refusal.isEmpty then Left(WireError.MissingKey("refusal"))
                  else if state.isDefined || report.isDefined then
                    Left(WireError.UnexpectedKey("state,report"))
                  else Right(())
                case M4ExplainOutcome.Unavailable =>
                  // GENERIC: nothing else may ride along (no leak).
                  if state.isDefined || refusal.isDefined || report.isDefined then
                    Left(WireError.UnexpectedKey("state,refusal,report"))
                  else Right(())
            yield M4ServerFrame.ExplainResult(cid, outcome, replayed, state, refusal, report)
          }
        case "m4.refused" =>
          // No-disclosure refusal: EXACTLY commandId + code. Any other key
          // (targets/revisions/owner/reason/...) is an unexpected-key refusal.
          exact(fs, Set("v", "type", "commandId", "code")).flatMap { _ =>
            for
              cid <- strField(fs, "commandId", M4Protocol.Limits.MaxCommandId)
              // fromWire here answers an Option (it never throws), unlike the
              // core enum helpers — match it directly.
              code <- fs.get("code") match
                case None => Left(WireError.MissingKey("code"))
                case Some(JStr(w)) => M4RejectionCode.fromWire(w).toRight(WireError.BadOutcome(w))
                case Some(_) => Left(WireError.BadString("code", -1))
            yield M4ServerFrame.Refused(cid, code)
          }
        case other => Left(WireError.UnknownType(other))
      }
    }

  private def optEnumField[A](fs: Fields, key: String, fromWire: String => A): Either[WireError, Option[A]] =
    fs.get(key) match
      case None => Right(None)
      case Some(JNull) => Right(None)
      case Some(v) => asText(v) match
        case None => Left(WireError.BadString(key, -1))
        case Some(w) => scala.util.Try(fromWire(w)).toOption
          .toRight(WireError.BadOutcome(w)).map(Some(_))

  /** 1..32 per-target results, request order preserved. The revision key is
   *  REQUIRED exactly when the outcome carries one and FORBIDDEN otherwise
   *  (Unavailable/Blocked carry no revision). */
  private def resultArray(value: JValue): Either[WireError, List[M4TargetResult]] =
    value match
      case JArr(items) if items.nonEmpty && items.length <= M4Protocol.Limits.MaxTargets =>
        items.foldRight(Right(List.empty[M4TargetResult]): Either[WireError, List[M4TargetResult]]) {
          (item, acc) =>
            for
              a <- acc
              r <- item match
                case JObj(entries) =>
                  val rf = entries.toMap
                  // revision / jobState are OPTIONAL keys; the outcome rules below
                  // decide whether a revision MUST (or MUST NOT) be present.
                  exactWith(rf, Set("conversationId", "outcome"),
                    Set("conversationId", "outcome", "revision", "jobState")).flatMap { _ =>
                    for
                      conv <- idField(rf, "conversationId")
                      outcome <- rf.get("outcome") match
                        case None => Left(WireError.MissingKey("outcome"))
                        case Some(JStr(w)) => Right(w)
                        case Some(_) => Left(WireError.BadString("outcome", -1))
                      revision <- rf.get("revision") match
                        case None => Right(None)
                        case Some(JNull) => Right(None)
                        case Some(v) => asText(v).flatMap(Counter.of(_)).toRight(WireError.BadCounter("revision")).map(Some(_))
                      jobState <- optEnumField(rf, "jobState", ManageJobState.fromWireKey)
                      built <- manageOutcome(outcome, revision)
                    yield M4TargetResult(conv, built, jobState)
                  }
                case _ => Left(WireError.NotObject)
            yield r :: a
        }
      case JArr(_) => Left(WireError.BadInt("results"))
      case _ => Left(WireError.NotObject)

  /** Rebuild the core [[ManageOutcome]] ADT from the closed wire key + the
   *  revision field, enforcing presence/absence per case. */
  private def manageOutcome(wire: String, revision: Option[Counter]): Either[WireError, ManageOutcome] =
    def withRev(f: Long => ManageOutcome): Either[WireError, ManageOutcome] =
      revision match
        case Some(c) =>
          val l = scala.util.Try(c.toLong).toOption
          l.map(f).toRight(WireError.BadCounter("revision"))
        case None => Left(WireError.MissingKey("revision"))
    wire match
      case "accepted"    => withRev(ManageOutcome.Accepted.apply)
      case "noop"        => withRev(ManageOutcome.Noop.apply)
      case "notOwner"    => withRev(ManageOutcome.NotOwner.apply)
      case "conflict"    => withRev(ManageOutcome.Conflict.apply)
      case "ineligible"  => withRev(ManageOutcome.Ineligible.apply)
      case "unavailable" =>
        if revision.isDefined then Left(WireError.UnexpectedKey("revision"))
        else Right(ManageOutcome.Unavailable)
      case "blocked" =>
        if revision.isDefined then Left(WireError.UnexpectedKey("revision"))
        else Right(ManageOutcome.Blocked)
      case other => Left(WireError.BadOutcome(other))

  /** ≤100 minimal claim rows. `deleted` is NOT a wire state (the core
   *  `MyClaimState` vocabulary has only active/archived — a deleted value is
   *  refused: no deleted disclosures). */
  private def claimArray(value: JValue): Either[WireError, List[M4ClaimRow]] =
    value match
      case JArr(items) if items.length <= M4Protocol.Limits.MaxClaimsPage =>
        items.foldRight(Right(List.empty[M4ClaimRow]): Either[WireError, List[M4ClaimRow]]) {
          (item, acc) =>
            for
              a <- acc
              row <- item match
                case JObj(entries) =>
                  val cf = entries.toMap
                  // Closed set: NO owner key — the page is self-only by construction.
                  exact(cf, Set("conversationId", "workspace", "claimRev", "state")).flatMap { _ =>
                    for
                      conv <- idField(cf, "conversationId")
                      ws <- workspaceField(cf, "workspace")
                      rev <- counterField(cf, "claimRev")
                      state <- enumField(cf, "state", MyClaimState.fromWireKey)
                    yield M4ClaimRow(conv, ws, rev, state)
                  }
                case _ => Left(WireError.NotObject)
            yield row :: a
        }
      case JArr(_) => Left(WireError.BadInt("claims"))
      case _ => Left(WireError.NotObject)

  /** Bounded ready report (hard ceilings; the injected config caps tighter
   *  server-side). Every piece AND the total are checked — an over-bounded
   *  report is refused, never truncated. */
  private def optReportField(fs: Fields, key: String): Either[WireError, Option[M4ExplainReport]] =
    fs.get(key) match
      case None => Right(None)
      case Some(JNull) => Right(None)
      case Some(jobj @ JObj(entries)) =>
        val rf = entries.toMap
        exact(rf, Set("summary", "warnings", "evidence")).flatMap { _ =>
          for
            summary <- strField(rf, "summary", M4Protocol.Limits.MaxSummaryChars)
            warnings <- strArrayField(rf, "warnings", M4Protocol.Limits.MaxWarnings,
              M4Protocol.Limits.MaxWarningChars)
            evidence <- evidenceArray(rf.getOrElse("evidence", JNull))
            total = summary.length + warnings.map(_.length).sum +
              evidence.map(_.excerpt.length).sum
            _ <-
              if total > M4Protocol.Limits.MaxTotalChars then Left(WireError.BadString("report", -1))
              else Right(())
          yield Some(M4ExplainReport(summary, warnings, evidence))
        }
      case Some(_) => Left(WireError.NotObject)

  private def strArrayField(fs: Fields, key: String, maxItems: Int, maxChars: Int): Either[WireError, List[String]] =
    fs.get(key) match
      case Some(JArr(items)) if items.length <= maxItems =>
        items.foldRight(Right(List.empty[String]): Either[WireError, List[String]]) { (item, acc) =>
          for
            a <- acc
            s <- item match
              case JStr(s) => Validate.bounded(s, maxChars).map(_ => s).toRight(WireError.BadString(key, maxChars))
              case _ => Left(WireError.BadString(key, maxChars))
          yield s :: a
        }
      case Some(JArr(_)) => Left(WireError.BadInt(key))
      case Some(_) => Left(WireError.BadString(key, maxChars))
      case None => Right(Nil)

  private def evidenceArray(value: JValue): Either[WireError, List[M4EvidenceItem]] =
    value match
      case JArr(items) if items.length <= M4Protocol.Limits.MaxEvidenceItems =>
        items.foldRight(Right(List.empty[M4EvidenceItem]): Either[WireError, List[M4EvidenceItem]]) {
          (item, acc) =>
            for
              a <- acc
              e <- item match
                case JObj(entries) =>
                  val ef = entries.toMap
                  exact(ef, Set("eventSeq", "excerpt")).flatMap { _ =>
                    for
                      seq <- ef.get("eventSeq") match
                        case None => Left(WireError.MissingKey("eventSeq"))
                        case Some(JStr(s)) if ExplanationEventSeq.isValid(s) => Right(s)
                        case Some(_) => Left(WireError.BadId("eventSeq"))
                      excerpt <- strField(ef, "excerpt", M4Protocol.Limits.MaxEvidenceChars)
                    yield M4EvidenceItem(seq, excerpt)
                  }
                case _ => Left(WireError.NotObject)
            yield e :: a
        }
      case JArr(_) => Left(WireError.BadInt("evidence"))
      case _ => Left(WireError.NotObject)

  // ------------------------------------------------------------------ shared frame parse

  /**
   * M4 preflight (the M3-G-R1 discipline): [[StrictJson]] parses the frame
   * STRICTLY first — duplicate object keys at ANY depth (escaped alias keys
   * like `"command\u0049d"` decode to the same key and are caught), lone/unpaired
   * surrogates, embedded NUL, raw control characters, malformed number grammar,
   * unsafe integers, nesting deeper than [[StrictJson.MaxDepth]] and trailing
   * content are all refused before any value exists. Decoding then reads the
   * AST DIRECTLY (no ujson round-trip): integer literal forms stay exact, so a
   * `5.0` limit is refused where `5` is accepted.
   *
   * Version: the top-level `v` MUST be the integer literal `1` (uint shape —
   * a `JFloat` such as `1.0`, any other value, or a missing key is refused).
   */
  private def parseFrame(text: String): Either[WireError, Fields] =
    StrictJson.parse(text) match
      case Left("duplicateKey") => Left(WireError.DuplicateKey("(frame)"))
      case Left(_) => Left(WireError.NotObject)
      case Right(JObj(entries)) =>
        entries.find(_._1 == "v") match
          case Some((_, JInt(false, "1"))) => Right(entries.toMap)
          case Some((_, _)) => Left(WireError.VersionMismatch(-1))
          case None => Left(WireError.MissingKey("v"))
      case _ => Left(WireError.NotObject)

  // ------------------------------------------------------------------ encoding

  def encodeClient(frame: M4ClientFrame): String = frame match
    case M4ClientFrame.Manage(cid, action, targets) =>
      render("m4.manage", "commandId" -> cid, "action" -> ManageAction.wireKey(action),
        "targets" -> targets.map { t =>
          ujson.Obj("conversationId" -> jsonValue(t.conversationId),
            "observedRev" -> jsonValue(t.observedRev.toString))
        })
    case M4ClientFrame.ManageStatus(cid) =>
      render("m4.manageStatus", "commandId" -> cid)
    case M4ClientFrame.MyClaims(after, limit, correlation) =>
      render("m4.myClaims", "afterConversationId" -> after, "limit" -> limit,
        "correlation" -> correlation)
    case M4ClientFrame.Explain(cid, conv, node, seq) =>
      render("m4.explain", "commandId" -> cid, "conversationId" -> conv,
        "nodeId" -> node, "eventSeq" -> seq)
    case M4ClientFrame.ExplainStatus(cid) =>
      render("m4.explainStatus", "commandId" -> cid)

  def encodeServer(frame: M4ServerFrame): String = frame match
    case M4ServerFrame.Capabilities(c) =>
      render("m4.capabilities", "manageEnabled" -> c.manageEnabled,
        "manageGranted" -> c.manageGranted, "explainEnabled" -> c.explainEnabled)
    case M4ServerFrame.ManageResult(cid, action, replayed, results) =>
      render("m4.manageResult", "commandId" -> cid, "action" -> ManageAction.wireKey(action),
        "replayed" -> replayed, "results" -> results.map { r =>
          val revision = ManageOutcome.revision(r.outcome)
          val fields = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
          fields += "conversationId" -> jsonValue(r.conversationId)
          fields += "outcome" -> jsonValue(ManageOutcome.wireKey(r.outcome))
          if revision >= 0 then fields += "revision" -> jsonValue(revision.toString)
          r.jobState.foreach(s => fields += "jobState" -> jsonValue(ManageJobState.wireKey(s)))
          ujson.Obj.from(fields)
        })
    case M4ServerFrame.Claims(correlation, claims) =>
      render("m4.claims", "correlation" -> correlation, "claims" -> claims.map { c =>
        ujson.Obj("conversationId" -> jsonValue(c.conversationId),
          "workspace" -> jsonValue(c.workspace),
          "claimRev" -> jsonValue(c.claimRev.toString),
          "state" -> jsonValue(MyClaimState.wireKey(c.state)))
      })
    case M4ServerFrame.ExplainResult(cid, outcome, replayed, state, refusal, report) =>
      val fields = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
      fields += "v" -> ujson.Num(Protocol.Version)
      fields += "type" -> ujson.Str("m4.explainResult")
      fields += "commandId" -> jsonValue(cid)
      fields += "outcome" -> jsonValue(M4ExplainOutcome.wireKey(outcome))
      fields += "replayed" -> jsonValue(replayed)
      state.foreach(s => fields += "state" -> jsonValue(ExplanationState.wireKey(s)))
      refusal.foreach(r => fields += "refusal" -> jsonValue(ExplanationRefusal.wireKey(r)))
      report.foreach(rp => fields += "report" -> encodeReport(rp))
      ujson.Obj.from(fields).render()
    case M4ServerFrame.Refused(cid, code) =>
      render("m4.refused", "commandId" -> cid, "code" -> M4RejectionCode.wireKey(code))

  private def encodeReport(report: M4ExplainReport): ujson.Obj =
    ujson.Obj(
      "summary" -> jsonValue(report.summary),
      "warnings" -> jsonValue(report.warnings),
      "evidence" -> jsonValue(report.evidence.map { e =>
        ujson.Obj("eventSeq" -> jsonValue(e.eventSeq), "excerpt" -> jsonValue(e.excerpt))
      }),
    )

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