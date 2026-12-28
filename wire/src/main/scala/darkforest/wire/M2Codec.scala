package darkforest.wire

import darkforest.screen.m2.{BandKind, ZoomStage}

/**
 * Strict codec for the additive M2 frame family (browser/m2-contract.md,
 * AMENDED). Reuses the M1 [[WireCodec]] structural helpers (exact keys,
 * duplicate-key rejection, canonical decimal counters, bounded identifiers)
 * so both families share one strictness standard. Decode never throws: every
 * failure is a [[WireError]].
 *
 * [[routesToM2]] is the single routing decision used by the client (and the
 * reference server-side pattern): a frame belongs to the M2 family exactly
 * when its TOP-LEVEL `type` string starts with `m2.`. The scan is string- and
 * escape-aware and only looks at the top object, so an `m2.` substring inside
 * any payload can never misroute a frame.
 */
object M2Codec:

  import WireCodec.{asText, bounded, counter, exact, fieldsOf, intField, nodeIdField, optBounded, optNodeId, str}

  // ------------------------------------------------------------------ routing

  /** Whether this JSON text is an M2-family frame (top-level `type` starts
   *  with `m2.`). Malformed text is NOT M2 (it fails the respective decoder). */
  def routesToM2(text: String): Boolean =
    topLevelType(text).exists(_.startsWith("m2."))

  /**
   * Minimal string-aware scan for the first top-level `"type": "<string>"`
   * pair. Only the top object is inspected; nested strings, escapes and braces
   * inside values can never misroute. Returns None for malformed input, a
   * non-string type value, or a missing type key.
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

  def decodeClient(text: String): Either[WireError, M2ClientFrame] =
    parseFrame(text).flatMap { fields =>
      str(fields, "type") flatMap {
        case "m2.watch" =>
          // M4-F2 additive: "view" is the OPTIONAL filter-state key (absent or
          // null = the frozen default); every frozen M2 key stays required.
          exactRequired(fields,
            Set("v", "type", "subId", "generation", "anchor", "before", "after",
              "depth", "layout", "stage", "folds"),
            Set("v", "type", "subId", "generation", "anchor", "before", "after",
              "depth", "layout", "stage", "folds", "view")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
              anchor <- optNodeId(fields, "anchor")
              before <- intField(fields, "before")
              after <- intField(fields, "after")
              depth <- intField(fields, "depth")
              layout <- bounded(fields, "layout", 32)
              stage <- stageField(fields("stage"))
              folds <- fields.get("folds") match
                case None => Right(Nil) // default []
                case Some(ujson.Null) => Right(Nil)
                case Some(v) => foldArray(v)
              view <- fields.get("view") match
                case None => Right(None)
                case Some(ujson.Null) => Right(None)
                case Some(v) => M4ViewCodec.decodeView(v).map(Some(_))
              _ <- Either.cond(before >= 0 && after >= 0 && before + after <= M2Protocol.Limits.MaxWindowRows,
                (), WireError.BadNumber("before+after"))
              _ <- Either.cond(depth >= 1 && depth <= M2Protocol.Limits.MaxDepth, (), WireError.BadNumber("depth"))
              _ <- Either.cond(darkforest.screen.m2.WindowSpec.KnownLayouts.contains(layout),
                (), WireError.BadString("layout", 32))
            yield M2ClientFrame.Watch(sub, gen, anchor, before, after, depth, layout, stage, folds, view)
          }
        case "m2.unwatch" =>
          exact(fields, Set("v", "type", "subId", "generation")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
            yield M2ClientFrame.Unwatch(sub, gen)
          }
        case "m2.history" =>
          // M4-F2 additive: "rich" is OPTIONAL (absent or null = false, the
          // frozen default); true only from a negotiated rich-history query.
          exactRequired(fields,
            Set("v", "type", "subId", "generation", "nodeId", "cursor", "limit"),
            Set("v", "type", "subId", "generation", "nodeId", "cursor", "limit", "rich")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
              node <- nodeIdField(fields, "nodeId")
              cursor <- optBounded(fields, "cursor", M2Protocol.Limits.MaxCursor)
              limit <- intField(fields, "limit")
              rich <- fields.get("rich") match
                case None => Right(false)
                case Some(ujson.Null) => Right(false)
                case Some(b: ujson.Bool) => Right(b.value)
                case Some(_) => Left(WireError.BadNumber("rich"))
              _ <- Either.cond(limit >= 1 && limit <= M2Protocol.Limits.MaxHistoryLimit,
                (), WireError.BadNumber("limit"))
            yield M2ClientFrame.History(sub, gen, node, cursor, limit, rich)
          }
        case "m2.resolve" =>
          exact(fields, Set("v", "type", "commandId", "nodeId")).flatMap { _ =>
            for
              cid <- bounded(fields, "commandId", M2Protocol.Limits.MaxCommandId)
              node <- nodeIdField(fields, "nodeId")
            yield M2ClientFrame.Resolve(cid, node)
          }
        case "m2.applied" =>
          exact(fields, Set("v", "type", "subId", "generation", "through", "bytes")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
              through <- counter(fields, "through")
              bytes <- intField(fields, "bytes")
            yield M2ClientFrame.Applied(sub, gen, through, bytes)
          }
        case other => Left(WireError.UnknownType(other))
      }
    }

  private def foldArray(value: ujson.Value): Either[WireError, List[String]] =
    value match
      case arr: ujson.Arr if arr.value.length <= M2Protocol.Limits.MaxFolds =>
        arr.value.foldRight(Right(List.empty[String]): Either[WireError, List[String]]) { (item, acc) =>
          for
            a <- acc
            id <- item match
              case ujson.Str(v) => Validate.nodeId(v).toRight(WireError.BadId("folds"))
              case _ => Left(WireError.BadId("folds"))
          yield id :: a
        }
      case arr: ujson.Arr => Left(WireError.BadNumber("folds"))
      case _ => Left(WireError.NotObject)

  // ------------------------------------------------------------------ decode: server

  def decodeServer(text: String): Either[WireError, M2ServerFrame] =
    parseFrame(text).flatMap { fields =>
      str(fields, "type") flatMap {
        case "m2.supported" =>
          exact(fields, Set("v", "type", "stages", "maxRows", "historyLimit", "budgetBytes")).flatMap { _ =>
            for
              stages <- stageArray(fields("stages"))
              maxRows <- intField(fields, "maxRows")
              historyLimit <- intField(fields, "historyLimit")
              budgetBytes <- intField(fields, "budgetBytes")
              _ <- Either.cond(maxRows >= 1 && maxRows <= 500, (), WireError.BadNumber("maxRows"))
              _ <- Either.cond(historyLimit >= 1 && historyLimit <= M2Protocol.Limits.MaxHistoryLimit, (), WireError.BadNumber("historyLimit"))
              _ <- Either.cond(budgetBytes >= 0 && budgetBytes <= M2Protocol.Limits.RetainedBudgetBytes,
                (), WireError.BadNumber("budgetBytes"))
            yield M2ServerFrame.Supported(stages, maxRows, historyLimit, budgetBytes)
          }
        case tpe @ ("m2.opened" | "m2.chunk") =>
          exact(fields, Set("v", "type", "subId", "generation", "seq", "total", "stage", "band",
            "watermark", "nodes")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
              seq <- intField(fields, "seq")
              total <- intField(fields, "total")
              stage <- stageField(fields("stage"))
              band <- bandField(fields("band"))
              watermark <- counter(fields, "watermark")
              nodes <- nodeArray(fields("nodes"))
              _ <- Either.cond(total >= 1, (), WireError.BadNumber("total"))
              _ <- Either.cond(nodes.length <= M2Protocol.Limits.MaxNodesPerPart, (), WireError.BadNumber("nodes"))
            yield
              if tpe == "m2.opened" then M2ServerFrame.Opened(sub, gen, seq, total, stage, band, watermark, nodes)
              else M2ServerFrame.Chunk(sub, gen, seq, total, stage, band, watermark, nodes)
          }
        case "m2.ready" =>
          exact(fields, Set("v", "type", "subId", "generation", "stage", "watermark",
            "anchorHit", "anchorNeighbor", "hasMoreBefore", "hasMoreAfter")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
              stage <- stageField(fields("stage"))
              watermark <- counter(fields, "watermark")
              anchorHit <- boolField(fields, "anchorHit")
              anchorNeighbor <- optNodeId(fields, "anchorNeighbor")
              hasMoreBefore <- boolField(fields, "hasMoreBefore")
              hasMoreAfter <- boolField(fields, "hasMoreAfter")
            yield M2ServerFrame.Ready(sub, gen, stage, watermark, anchorHit, anchorNeighbor,
              hasMoreBefore, hasMoreAfter)
          }
        case "m2.patch" =>
          exact(fields, Set("v", "type", "subId", "generation", "base", "next", "through", "stage", "operations")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
              base <- counter(fields, "base")
              next <- counter(fields, "next")
              through <- counter(fields, "through")
              stage <- stageField(fields("stage"))
              ops <- opArray(fields("operations"))
            yield M2ServerFrame.Patch(sub, gen, base, next, through, stage, ops)
          }
        case "m2.historyPage" =>
          exact(fields, Set("v", "type", "subId", "generation", "nodeId", "cursor", "rows", "hasMore")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
              node <- nodeIdField(fields, "nodeId")
              cursor <- optBounded(fields, "cursor", M2Protocol.Limits.MaxCursor)
              rows <- historyRowArray(fields("rows"))
              hasMore <- boolField(fields, "hasMore")
              _ <- Either.cond(rows.length <= M2Protocol.Limits.MaxHistoryRows, (), WireError.BadNumber("rows"))
            yield M2ServerFrame.HistoryPage(sub, gen, node, cursor, rows, hasMore)
          }
        case "m2.resolve" =>
          exact(fields, Set("v", "type", "commandId", "status", "nodeId", "conversationId", "observed")).flatMap { _ =>
            for
              cid <- bounded(fields, "commandId", M2Protocol.Limits.MaxCommandId)
              status <- fields("status") match
                case ujson.Str(v) => ResolveStatus.fromWire(v).toRight(WireError.BadOutcome(v))
                case _ => Left(WireError.BadString("status", -1))
              node <- nodeIdField(fields, "nodeId")
              conv <- optNodeId(fields, "conversationId")
              observed <- fields("observed") match
                case ujson.Null => Right(None)
                case v => decodeBadge(v).map(Some(_))
              _ <- status match
                case ResolveStatus.Resolved =>
                  Either.cond(conv.isDefined, (), WireError.MissingKey("conversationId"))
                case ResolveStatus.Unavailable =>
                  // Unavailable must never identify an owner: observed must be null.
                  Either.cond(observed.isEmpty, (), WireError.UnexpectedKey("observed"))
            yield M2ServerFrame.ResolveResult(cid, status, node, conv, observed)
          }
        case "m2.anchorLost" =>
          exact(fields, Set("v", "type", "subId", "generation", "anchor", "neighbor")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
              anchor <- nodeIdField(fields, "anchor")
              neighbor <- optNodeId(fields, "neighbor")
            yield M2ServerFrame.AnchorLost(sub, gen, anchor, neighbor)
          }
        case "m2.reset" =>
          exact(fields, Set("v", "type", "subId", "generation", "reason")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", M2Protocol.Limits.MaxSubId)
              gen <- counter(fields, "generation")
              reason <- str(fields, "reason") flatMap {
                r => M2ResetReason.fromWire(r).toRight(WireError.BadOutcome(r))
              }
            yield M2ServerFrame.Reset(sub, gen, reason)
          }
        case other => Left(WireError.UnknownType(other))
      }
    }

  // ------------------------------------------------------------------ shared field helpers

  private def parseFrame(text: String): Either[WireError, Map[String, ujson.Value]] =
    WireCodec.parseObject(text).flatMap(expectVersion)

  private def expectVersion(value: ujson.Value): Either[WireError, Map[String, ujson.Value]] =
    WireCodec.fieldsOf(value, "(frame)").flatMap { fields =>
      fields.get("v") match
        case Some(n: ujson.Num) if n.value == n.value.floor && n.value.isValidInt && n.value.toInt == Protocol.Version =>
          Right(fields)
        case Some(_) => Left(WireError.VersionMismatch(-1))
        case None => Left(WireError.MissingKey("v"))
    }

  private def stageField(value: ujson.Value): Either[WireError, ZoomStage] = value match
    case ujson.Str(v) => ZoomStage.fromWire(v).toRight(WireError.BadOutcome(v))
    case _ => Left(WireError.BadString("stage", -1))

  private def bandField(value: ujson.Value): Either[WireError, BandKind] = value match
    case ujson.Str(v) => BandKind.fromWire(v).toRight(WireError.BadOutcome(v))
    case _ => Left(WireError.BadString("band", -1))

  private def boolField(fields: Map[String, ujson.Value], key: String): Either[WireError, Boolean] =
    fields.get(key) match
      case Some(b: ujson.Bool) => Right(b.value)
      case Some(_) => Left(WireError.BadNumber(key))
      case None => Left(WireError.MissingKey(key))

  /** Closed key set with a REQUIRED subset: the remaining allowed keys are
   *  OPTIONAL (absent = the frozen default). Unknown keys are still refused
   *  (the M4-F2 additive-key discipline). */
  private def exactRequired(
      fields: Map[String, ujson.Value], required: Set[String], allowed: Set[String],
  ): Either[WireError, Unit] =
    val missing = required -- fields.keySet
    val unexpected = fields.keySet -- allowed
    if missing.nonEmpty then Left(WireError.MissingKey(missing.toSeq.sorted.mkString(",")))
    else if unexpected.nonEmpty then Left(WireError.UnexpectedKey(unexpected.toSeq.sorted.mkString(",")))
    else Right(())

  private def stageArray(value: ujson.Value): Either[WireError, List[ZoomStage]] =
    value match
      case arr: ujson.Arr =>
        arr.value.foldRight(Right(List.empty[ZoomStage]): Either[WireError, List[ZoomStage]]) { (item, acc) =>
          for { a <- acc; s <- item match
            case ujson.Str(v) => ZoomStage.fromWire(v).toRight(WireError.BadOutcome(v))
            case _ => Left(WireError.BadString("stages", -1)) }
          yield s :: a
        }
      case _ => Left(WireError.BadString("stages", -1))

  private def historyRowArray(value: ujson.Value): Either[WireError, List[HistoryRow]] =
    value match
      case arr: ujson.Arr =>
        arr.value.foldRight(Right(List.empty[HistoryRow]): Either[WireError, List[HistoryRow]]) { (item, acc) =>
          for { a <- acc; row <- decodeHistoryRow(item) } yield row :: a
        }
      case _ => Left(WireError.BadString("rows", -1))

  private def opArray(value: ujson.Value): Either[WireError, List[M2PatchOp]] =
    value match
      case arr: ujson.Arr if arr.value.length <= M2Protocol.Limits.MaxPatchOps =>
        arr.value.foldRight(Right(List.empty[M2PatchOp]): Either[WireError, List[M2PatchOp]]) { (item, acc) =>
          for { a <- acc; op <- decodeOp(item) } yield op :: a
        }
      case arr: ujson.Arr => Left(WireError.BadNumber("operations"))
      case _ => Left(WireError.BadNumber("operations"))

  private def decodeHistoryRow(value: ujson.Value): Either[WireError, HistoryRow] =
    WireCodec.fieldsOf(value, "(historyRow)").flatMap { fields =>
      WireCodec.exact(fields, Set("t", "kind", "data")).flatMap { _ =>
        val time: Either[WireError, Double] = fields.get("t") match
          case Some(n: ujson.Num) if !n.value.isInfinite && n.value >= 0 => Right(n.value)
          case Some(_) => Left(WireError.BadNumber("t"))
          case None => Left(WireError.MissingKey("t"))
        val kindE: Either[WireError, String] = WireCodec.bounded(fields, "kind", 32)
        val dataE: Either[WireError, String] = fields.get("data") match
          case Some(obj: ujson.Obj) => Right(obj.render())
          case Some(_) => Left(WireError.NotObject)
          case None => Left(WireError.MissingKey("data"))
        for
          t <- time
          kind <- kindE
          data <- dataE
        yield HistoryRow(t, kind, data)
      }
    }

  private def decodeBadge(value: ujson.Value): Either[WireError, ClaimBadge] =
    WireCodec.fieldsOf(value, "(badge)").flatMap { fields =>
      WireCodec.exact(fields, Set("owner", "claimRev")).flatMap { _ =>
        for
          owner <- fields("owner") match
            case ujson.Null => Right(None)
            case other => WireCodec.asText(other).flatMap(Validate.actor(_))
              .toRight(WireError.BadString("owner", 64)).map(Some(_))
          rev <- WireCodec.counter(fields, "claimRev")
        yield ClaimBadge(owner, rev)
      }
    }

  private def decodeOp(value: ujson.Value): Either[WireError, M2PatchOp] =
    WireCodec.fieldsOf(value, "(op)").flatMap { fields =>
      WireCodec.str(fields, "op") flatMap {
        case "upsert" =>
          WireCodec.exact(fields, Set("op", "node")).flatMap { _ =>
            decodeNode(fields.getOrElse("node", ujson.Null)).map(M2PatchOp.Upsert.apply)
          }
        case "remove" =>
          WireCodec.exact(fields, Set("op", "nodeId")).flatMap { _ =>
            WireCodec.nodeIdField(fields, "nodeId").map(M2PatchOp.Remove.apply)
          }
        case "claim" =>
          WireCodec.exact(fields, Set("op", "nodeId", "owner", "claimRev")).flatMap { _ =>
            for
              node <- WireCodec.nodeIdField(fields, "nodeId")
              owner <- fields("owner") match
                case ujson.Null => Right(ClaimOwner.Unset)
                case other => WireCodec.asText(other).flatMap(Validate.actor(_))
                  .toRight(WireError.BadString("owner", 64)).map(ClaimOwner.Owned.apply)
              rev <- WireCodec.counter(fields, "claimRev")
            yield M2PatchOp.Claim(node, owner, rev)
          }
        case "reorder" =>
          WireCodec.exact(fields, Set("op", "nodeId", "parent", "before", "severity")).flatMap { _ =>
            for
              node <- WireCodec.nodeIdField(fields, "nodeId")
              parent <- WireCodec.optNodeId(fields, "parent")
              before <- WireCodec.optNodeId(fields, "before")
              severity <- WireCodec.intField(fields, "severity")
            yield M2PatchOp.Reorder(node, parent, before, severity)
          }
        case "fold" =>
          WireCodec.exact(fields, Set("op", "nodeId", "folded")).flatMap { _ =>
            for
              node <- WireCodec.nodeIdField(fields, "nodeId")
              folded <- fields("folded") match
                case b: ujson.Bool => Right(b.value)
                case _ => Left(WireError.BadNumber("folded"))
            yield M2PatchOp.Fold(node, folded)
          }
        case "summary" =>
          WireCodec.exact(fields, Set("op", "nodeId", "runs", "activity")).flatMap { _ =>
            for
              node <- WireCodec.nodeIdField(fields, "nodeId")
              runs <- WireCodec.intField(fields, "runs")
              activity <- WireCodec.intField(fields, "activity")
            yield M2PatchOp.Summary(node, runs, activity)
          }
        case "newRoots" =>
          WireCodec.exact(fields, Set("op", "count")).flatMap { _ =>
            WireCodec.intField(fields, "count").map(M2PatchOp.NewRoots.apply)
          }
        case other => Left(WireError.BadOp(other))
      }
    }

  private def decodeNode(value: ujson.Value): Either[WireError, M2NodeRecord] =
    WireCodec.fieldsOf(value, "(node)").flatMap { fields =>
      val allowed = Set("id", "born", "state", "parent", "conversation", "assignment", "badge",
        "topLevelCanvas", "depth", "severity", "slot", "folded", "aggregateRuns", "aggregateActivity", "claim", "info",
        "linkConversation")
      val unexpected = fields.keySet -- allowed
      if unexpected.nonEmpty then Left(WireError.UnexpectedKey(unexpected.toSeq.sorted.mkString(",")))
      else
        for
          id <- WireCodec.nodeIdField(fields, "id")
          born <- fields.get("born") match
            case Some(n: ujson.Num) if !n.value.isInfinite => Right(n.value)
            case Some(_) => Left(WireError.BadNumber("born"))
            case None => Left(WireError.MissingKey("born"))
          state <- WireCodec.bounded(fields, "state", 32)
          parent <- WireCodec.optNodeId(fields, "parent")
          conversation <- WireCodec.optNodeId(fields, "conversation")
          assignment <- WireCodec.optBounded(fields, "assignment", 500)
          badge <- fields.get("badge") match
            case None => Right("")
            case Some(ujson.Null) => Right("")
            case Some(v) => WireCodec.asText(v)
              .flatMap(s => if s.length <= 32 && !s.exists(ch => ch < ' ' || ch == '\u007f') then Some(s) else None)
              .toRight(WireError.BadString("badge", 32))
          topLevel <- fields.get("topLevelCanvas") match
            case Some(b: ujson.Bool) => Right(Some(b.value))
            case Some(_) => Left(WireError.BadNumber("topLevelCanvas"))
            case None => Right(None)
          depth <- boundedInt(fields, "depth", default = None, max = None)
          severity <- boundedInt(fields, "severity", default = Some(0), max = None)
          slot <- boundedInt(fields, "slot", default = Some(0), max = Some(M2Protocol.Limits.MaxSlot))
          folded <- fields.get("folded") match
            case Some(b: ujson.Bool) => Right(b.value)
            case Some(_) => Left(WireError.BadNumber("folded"))
            case None => Right(false)
          aggRuns <- optCount(fields, "aggregateRuns")
          aggActivity <- optCount(fields, "aggregateActivity")
          claim <- fields.get("claim") match
            case Some(ujson.Null) => Right(None)
            case Some(v) => decodeBadge(v).map(Some(_))
            case None => Right(None)
          // M4-F2 additive: the OPTIONAL bounded public run summary.
          info <- fields.get("info") match
            case None => Right(None)
            case Some(ujson.Null) => Right(None)
            case Some(v) => M4ViewCodec.decodeInfo(v).map(Some(_))
          // M7 REOPEN-OPEN-CONVERSATION additive: the OPTIONAL authorized
          // read-only child-link override — the SAME strict bounded node-id
          // codec as `conversation` (absent/null -> None; never identity/claims).
          linkConversation <- WireCodec.optNodeId(fields, "linkConversation")
        yield M2NodeRecord(id, born, state, parent, conversation, assignment, badge,
          depth, severity, slot, folded, topLevel, aggRuns, aggActivity, claim, info,
          linkConversation)
    }

  /** Non-negative int with optional default and optional upper bound. */
  private def boundedInt(
      fields: Map[String, ujson.Value], key: String,
      default: Option[Int], max: Option[Int],
  ): Either[WireError, Int] =
    fields.get(key) match
      case None => default.toRight(WireError.MissingKey(key))
      case Some(ujson.Null) => default.toRight(WireError.MissingKey(key))
      case Some(n: ujson.Num)
        if n.value == n.value.floor && n.value.isValidInt && n.value.toInt >= 0 &&
          max.forall(n.value.toInt <= _) =>
        Right(n.value.toInt)
      case Some(_) => Left(WireError.BadNumber(key))

  private def optCount(fields: Map[String, ujson.Value], key: String): Either[WireError, Option[Int]] =
    fields.get(key) match
      case None => Right(None)
      case Some(ujson.Null) => Right(None)
      case Some(n: ujson.Num) if n.value == n.value.floor && n.value.isValidInt && n.value.toInt >= 0 =>
        Right(Some(n.value.toInt))
      case Some(_) => Left(WireError.BadNumber(key))

  private def nodeArray(value: ujson.Value): Either[WireError, List[M2NodeRecord]] =
    value match
      case arr: ujson.Arr =>
        arr.value.foldRight(Right(List.empty[M2NodeRecord]): Either[WireError, List[M2NodeRecord]]) { (item, acc) =>
          for { a <- acc; node <- decodeNode(item) } yield node :: a
        }
      case _ => Left(WireError.BadString("nodes", -1))

  // ------------------------------------------------------------------ encoding

  def encodeClient(frame: M2ClientFrame): String = frame match
    case M2ClientFrame.Watch(sub, gen, anchor, before, after, depth, layout, stage, folds, view) =>
      val extra = scala.collection.mutable.ListBuffer.empty[(String, Any)]
      extra += "subId" -> sub
      extra += "generation" -> gen.toString
      extra += "anchor" -> anchor
      extra += "before" -> before
      extra += "after" -> after
      extra += "depth" -> depth
      extra += "layout" -> layout
      extra += "stage" -> ZoomStage.wireKey(stage)
      extra += "folds" -> folds.map(f => jsonValue(f))
      // Frozen shape when absent/default: the key is OMITTED for None.
      view.foreach(v => extra += "view" -> M4ViewCodec.encodeView(v))
      render("m2.watch", extra.toSeq*)
    case M2ClientFrame.Unwatch(sub, gen) =>
      render("m2.unwatch", "subId" -> sub, "generation" -> gen.toString)
    case M2ClientFrame.History(sub, gen, node, cursor, limit, rich) =>
      val extra = scala.collection.mutable.ListBuffer.empty[(String, Any)]
      extra += "subId" -> sub
      extra += "generation" -> gen.toString
      extra += "nodeId" -> node
      extra += "cursor" -> cursor
      extra += "limit" -> limit
      // Frozen shape when absent/default: the key is OMITTED for false.
      if rich then extra += "rich" -> true
      render("m2.history", extra.toSeq*)
    case M2ClientFrame.Resolve(cid, node) =>
      render("m2.resolve", "commandId" -> cid, "nodeId" -> node)
    case M2ClientFrame.Applied(sub, gen, through, bytes) =>
      render("m2.applied", "subId" -> sub, "generation" -> gen.toString,
        "through" -> through.toString, "bytes" -> bytes)

  def encodeServer(frame: M2ServerFrame): String = frame match
    case M2ServerFrame.Supported(stages, maxRows, historyLimit, budgetBytes) =>
      render("m2.supported",
        "stages" -> stages.map(s => jsonValue(ZoomStage.wireKey(s))),
        "maxRows" -> maxRows, "historyLimit" -> historyLimit, "budgetBytes" -> budgetBytes)
    case f: M2ServerFrame.Opened => renderPart("m2.opened", f)
    case f: M2ServerFrame.Chunk  => renderPart("m2.chunk", f)
    case M2ServerFrame.Ready(sub, gen, stage, watermark, anchorHit, anchorNeighbor,
                             hasMoreBefore, hasMoreAfter) =>
      render("m2.ready", "subId" -> sub, "generation" -> gen.toString,
        "stage" -> ZoomStage.wireKey(stage), "watermark" -> watermark.toString,
        "anchorHit" -> anchorHit, "anchorNeighbor" -> anchorNeighbor,
        "hasMoreBefore" -> hasMoreBefore, "hasMoreAfter" -> hasMoreAfter)
    case M2ServerFrame.Patch(sub, gen, base, next, through, stage, operations) =>
      render("m2.patch", "subId" -> sub, "generation" -> gen.toString,
        "base" -> base.toString, "next" -> next.toString, "through" -> through.toString,
        "stage" -> ZoomStage.wireKey(stage),
        "operations" -> operations.map(op => encodeOp(op)))
    case M2ServerFrame.HistoryPage(sub, gen, node, cursor, rows, hasMore) =>
      render("m2.historyPage", "subId" -> sub, "generation" -> gen.toString,
        "nodeId" -> node, "cursor" -> cursor,
        "rows" -> rows.map(row => ujson.Obj("t" -> jsonValue(row.t), "kind" -> jsonValue(row.kind),
          "data" -> ujson.read(row.data))),
        "hasMore" -> hasMore)
    case M2ServerFrame.ResolveResult(cid, status, node, conv, observed) =>
      render("m2.resolve", "commandId" -> cid, "status" -> ResolveStatus.wireKey(status),
        "nodeId" -> node, "conversationId" -> conv,
        "observed" -> observed.map(encodeBadge))
    case M2ServerFrame.AnchorLost(sub, gen, anchor, neighbor) =>
      render("m2.anchorLost", "subId" -> sub, "generation" -> gen.toString,
        "anchor" -> anchor, "neighbor" -> neighbor)
    case M2ServerFrame.Reset(sub, gen, reason) =>
      render("m2.reset", "subId" -> sub, "generation" -> gen.toString,
        "reason" -> M2ResetReason.wireKey(reason))

  private def renderPart(tpe: String, f: M2ServerFrame): String = f match
    case M2ServerFrame.Opened(sub, gen, seq, total, stage, band, watermark, nodes) =>
      render(tpe, "subId" -> sub, "generation" -> gen.toString, "seq" -> seq, "total" -> total,
        "stage" -> ZoomStage.wireKey(stage), "band" -> BandKind.wireKey(band),
        "watermark" -> watermark.toString, "nodes" -> nodes.map(node => encodeNode(node)))
    case M2ServerFrame.Chunk(sub, gen, seq, total, stage, band, watermark, nodes) =>
      render(tpe, "subId" -> sub, "generation" -> gen.toString, "seq" -> seq, "total" -> total,
        "stage" -> ZoomStage.wireKey(stage), "band" -> BandKind.wireKey(band),
        "watermark" -> watermark.toString, "nodes" -> nodes.map(node => encodeNode(node)))
    case _ => throw IllegalArgumentException(s"not a snapshot part: $tpe")

  private def encodeOp(op: M2PatchOp): ujson.Value = op match
    case M2PatchOp.Upsert(node) => ujson.Obj("op" -> jsonValue("upsert"), "node" -> encodeNode(node))
    case M2PatchOp.Remove(nodeId) => ujson.Obj("op" -> jsonValue("remove"), "nodeId" -> jsonValue(nodeId))
    case M2PatchOp.Claim(nodeId, owner, rev) =>
      ujson.Obj("op" -> jsonValue("claim"), "nodeId" -> jsonValue(nodeId),
        "owner" -> (owner match
          case ClaimOwner.Unset => ujson.Null
          case ClaimOwner.Owned(actor) => jsonValue(actor)),
        "claimRev" -> jsonValue(rev.toString))
    case M2PatchOp.Reorder(nodeId, parent, before, severity) =>
      ujson.Obj("op" -> jsonValue("reorder"), "nodeId" -> jsonValue(nodeId),
        "parent" -> jsonValue(parent), "before" -> jsonValue(before), "severity" -> severity)
    case M2PatchOp.Fold(nodeId, folded) =>
      ujson.Obj("op" -> jsonValue("fold"), "nodeId" -> jsonValue(nodeId), "folded" -> folded)
    case M2PatchOp.Summary(nodeId, runs, activity) =>
      ujson.Obj("op" -> jsonValue("summary"), "nodeId" -> jsonValue(nodeId),
        "runs" -> runs, "activity" -> activity)
    case M2PatchOp.NewRoots(count) =>
      ujson.Obj("op" -> jsonValue("newRoots"), "count" -> count)

  private def encodeNode(node: M2NodeRecord): ujson.Obj =
    val fields = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
    fields += "id" -> jsonValue(node.id)
    fields += "born" -> jsonValue(node.born)
    fields += "state" -> jsonValue(node.state)
    node.parent.foreach(p => fields += "parent" -> jsonValue(p))
    node.conversation.foreach(c => fields += "conversation" -> jsonValue(c))
    node.assignment.foreach(a => fields += "assignment" -> jsonValue(a))
    if node.badge.nonEmpty then fields += "badge" -> jsonValue(node.badge)
    node.topLevelCanvas.foreach(t => fields += "topLevelCanvas" -> jsonValue(t))
    fields += "depth" -> node.depth
    fields += "severity" -> node.severity
    fields += "slot" -> node.slot
    if node.folded then fields += "folded" -> jsonValue(true)
    node.aggregateRuns.foreach(r => fields += "aggregateRuns" -> jsonValue(r))
    node.aggregateActivity.foreach(a => fields += "aggregateActivity" -> jsonValue(a))
    node.claim.foreach(c => fields += "claim" -> encodeBadge(c))
    // Frozen shape when absent/default: the key is OMITTED for None.
    node.info.foreach(i => fields += "info" -> M4ViewCodec.encodeInfo(i))
    // M7 REOPEN-OPEN-CONVERSATION additive: OMITTED for None (frozen shape);
    // the same strict node-id codec as `conversation` validates on decode.
    node.linkConversation.foreach(c => fields += "linkConversation" -> jsonValue(c))
    ujson.Obj.from(fields)

  private def encodeBadge(badge: ClaimBadge): ujson.Obj =
    ujson.Obj("owner" -> jsonValue(badge.owner), "claimRev" -> jsonValue(badge.claimRev.toString))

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