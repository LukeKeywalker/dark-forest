package darkforest.wire

import scala.util.Try

/**
 * Strict uPickle-based codec for the DarkForest wire protocol (browser/contract.md).
 *
 * Rules:
 *  - exactly the declared keys per frame; unknown or duplicate keys are rejected;
 *  - counters are canonical decimal strings ([[Counter]]), never JSON numbers;
 *  - strings are length- and charset-bounded ([[Validate]]); ids are bounded
 *    seed-compatible identifiers (no UUID requirement);
 *  - decode never throws: every failure is a [[WireError]];
 *  - only the ujson API is used (compatible with the pinned upickle 3.3.1).
 *
 * All text is extracted from ujson.Str before validation: ujson.Str is not a String.
 *
 * M2 note: the structural helpers below are `private[wire]` (M2 phase) so
 * [[M2Codec]] reuses the exact same strictness rules for the additive `m2.*`
 * family. No M1 decode/encode behaviour changed.
 */
object WireCodec:

  // ------------------------------------------------------------------ helpers

  private[wire] def asText(value: ujson.Value): Option[String] = value match
    case s: ujson.Str => Some(s.value)
    case _ => None

  private[wire] def bounded(fields: Map[String, ujson.Value], key: String, max: Int): Either[WireError, String] =
    fields.get(key) match
      case Some(v) => asText(v).flatMap(Validate.bounded(_, max))
        .toRight(WireError.BadString(key, max))
      case None => Left(WireError.MissingKey(key))

  private[wire] def optBounded(fields: Map[String, ujson.Value], key: String, max: Int): Either[WireError, Option[String]] =
    fields.get(key) match
      case None => Right(None)
      case Some(ujson.Null) => Right(None)
      case Some(v) => asText(v).flatMap(Validate.bounded(_, max))
        .toRight(WireError.BadString(key, max)).map(Some(_))

  private[wire] def nodeIdField(fields: Map[String, ujson.Value], key: String): Either[WireError, String] =
    fields.get(key) match
      case Some(v) => asText(v).flatMap(Validate.nodeId(_))
        .toRight(WireError.BadId(key))
      case None => Left(WireError.MissingKey(key))

  private[wire] def optNodeId(fields: Map[String, ujson.Value], key: String): Either[WireError, Option[String]] =
    fields.get(key) match
      case None => Right(None)
      case Some(ujson.Null) => Right(None)
      case Some(v) => asText(v).flatMap(Validate.nodeId(_))
        .toRight(WireError.BadId(key)).map(Some(_))

  private[wire] def str(fields: Map[String, ujson.Value], key: String): Either[WireError, String] =
    fields.get(key) match
      case Some(v) => asText(v).toRight(WireError.BadString(key, -1))
      case None => Left(WireError.MissingKey(key))

  private[wire] def counter(fields: Map[String, ujson.Value], key: String): Either[WireError, Counter] =
    fields.get(key) match
      case Some(v) => asText(v).flatMap(Counter.of(_)).toRight(WireError.BadCounter(key))
      case None => Left(WireError.MissingKey(key))

  private[wire] def intField(fields: Map[String, ujson.Value], key: String): Either[WireError, Int] =
    fields.get(key) match
      case Some(n: ujson.Num) if n.value == n.value.floor && n.value.isValidInt && n.value.toInt >= 0 =>
        Right(n.value.toInt)
      case Some(_) => Left(WireError.BadNumber(key))
      case None => Left(WireError.MissingKey(key))

  private[wire] def exact(fields: Map[String, ujson.Value], allowed: Set[String]): Either[WireError, Unit] =
    val missing = allowed -- fields.keySet
    val unexpected = fields.keySet -- allowed
    if missing.nonEmpty then Left(WireError.MissingKey(missing.toSeq.sorted.mkString(",")))
    else if unexpected.nonEmpty then Left(WireError.UnexpectedKey(unexpected.toSeq.sorted.mkString(",")))
    else Right(())

  private[wire] def fieldsOf(value: ujson.Value, label: String): Either[WireError, Map[String, ujson.Value]] =
    value match
      case obj: ujson.Obj =>
        val pairs = obj.value.toSeq
        if pairs.map(_._1).distinct.length != pairs.length then Left(WireError.DuplicateKey(label))
        else Right(pairs.toMap)
      case _ => Left(WireError.NotObject)

  private[wire] def parseObject(text: String): Either[WireError, ujson.Value] =
    // ujson's parser silently keeps the last value for repeated object keys; the
    // wire contract rejects duplicates. Scan the raw text before parsing.
    findDuplicateKey(text) match
      case Some(_) => Left(WireError.DuplicateKey("(frame)"))
      case None => Try(ujson.read(text)).toEither.left.map(_ => WireError.NotObject)

  /**
   * String-aware, escape-aware scan for the first key repeated inside one object
   * scope. A string is a key only in key position: right after `{` or after `,`
   * within an object context (never inside arrays). Returns the duplicated key.
   */
  private[wire] def findDuplicateKey(text: String): Option[String] =
    val stack = scala.collection.mutable.ArrayStack.empty[(Char, scala.collection.mutable.Set[String], Boolean)]
    // Each frame: object ('o') or array ('a'), the keys seen in that scope, and
    // whether the next string is expected to be a key.
    var i = 0
    val n = text.length
    var inString = false
    var escaped = false
    var stringIsKey = false
    val sb = new StringBuilder
    var found: Option[String] = None
    def topObject: Option[(Char, scala.collection.mutable.Set[String], Boolean)] =
      if stack.isEmpty then None else Some(stack.top)
    def replaceTop(expectKey: Boolean): Unit =
      stack.top match
        case (kind, seen, _) => stack.pop(); stack.push((kind, seen, expectKey))
    while i < n && found.isEmpty do
      val c = text.charAt(i)
      if inString then
        if escaped then escaped = false
        else if c == '\\' then escaped = true
        else if c == '"' then
          inString = false
          if stringIsKey then
            val key = sb.toString
            stack.top match
              case (_, seen, _) =>
                if seen.contains(key) then found = Some(key) else seen += key
          sb.clear()
          stringIsKey = false
        else sb.append(c)
      else
        c match
          case '"' =>
            inString = true
            sb.clear()
            stringIsKey = topObject.exists(t => t._1 == 'o' && t._3)
          case '{' =>
            stack.push(('o', scala.collection.mutable.Set.empty, true))
          case '}' =>
            if stack.nonEmpty then stack.pop()
          case '[' =>
            stack.push(('a', scala.collection.mutable.Set.empty, false))
          case ']' =>
            if stack.nonEmpty then stack.pop()
          case ',' =>
            // A comma re-arms key position only inside an object.
            topObject.foreach(t => if t._1 == 'o' then replaceTop(expectKey = true))
          case ':' =>
            // A colon ends key position.
            topObject.foreach(t => if t._1 == 'o' then replaceTop(expectKey = false))
          case _ => () // whitespace, numbers, literals
      i += 1
    found

  private def expectVersion(value: ujson.Value): Either[WireError, Map[String, ujson.Value]] =
    fieldsOf(value, "(frame)") flatMap { fields =>
      fields.get("v") match
        case Some(n: ujson.Num) if n.value == n.value.floor && n.value.isValidInt && n.value.toInt == Protocol.Version =>
          Right(fields)
        case Some(_) => Left(WireError.VersionMismatch(-1))
        case None => Left(WireError.MissingKey("v"))
    }

  // ------------------------------------------------------------------ decoding: client

  def decodeClient(text: String): Either[WireError, ClientFrame] =
    parseObject(text).flatMap(expectVersion).flatMap { fields =>
      str(fields, "type") flatMap {
        case "hello" =>
          exact(fields, Set("v", "type", "clientId")).flatMap { _ =>
            bounded(fields, "clientId", 128).map(ClientFrame.Hello.apply)
          }
        case "watch" =>
          exact(fields, Set("v", "type", "subId", "generation", "anchor", "before", "after", "layout")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", 64)
              gen <- counter(fields, "generation")
              anchor <- optNodeId(fields, "anchor")
              before <- intField(fields, "before")
              after <- intField(fields, "after")
              layout <- bounded(fields, "layout", 32)
            yield ClientFrame.Watch(sub, gen, anchor, before, after, layout)
          }
        case "unwatch" =>
          exact(fields, Set("v", "type", "subId", "generation")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", 64)
              gen <- counter(fields, "generation")
            yield ClientFrame.Unwatch(sub, gen)
          }
        case "command" =>
          exact(fields, Set("v", "type", "commandId", "subId", "intent")).flatMap { _ =>
            for
              cid <- bounded(fields, "commandId", 128)
              sub <- optBounded(fields, "subId", 64)
              intent <- decodeIntent(fields.getOrElse("intent", ujson.Null))
            yield ClientFrame.Command(cid, sub, intent)
          }
        case "lookupReceipt" =>
          exact(fields, Set("v", "type", "commandId")).flatMap { _ =>
            bounded(fields, "commandId", 128).map(ClientFrame.LookupReceipt.apply)
          }
        case "applied" =>
          exact(fields, Set("v", "type", "subId", "generation", "through")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", 64)
              gen <- counter(fields, "generation")
              through <- counter(fields, "through")
            yield ClientFrame.Applied(sub, gen, through)
          }
        case other => Left(WireError.UnknownType(other))
      }
    }

  private def decodeIntent(value: ujson.Value): Either[WireError, WireIntent] =
    fieldsOf(value, "(intent)") flatMap { fields =>
      str(fields, "key") flatMap {
        case "claimConversation" =>
          exact(fields, Set("key", "conversationId", "observedRev")).flatMap { _ =>
            for
              cid <- nodeIdField(fields, "conversationId")
              rev <- counter(fields, "observedRev")
            yield WireIntent.ClaimConversation(darkforest.screen.ObservedClaim(cid, rev.toLong))
          }
        case "releaseClaim" =>
          exact(fields, Set("key", "conversationId", "observedRev")).flatMap { _ =>
            for
              cid <- nodeIdField(fields, "conversationId")
              rev <- counter(fields, "observedRev")
            yield WireIntent.ReleaseClaim(darkforest.screen.ObservedClaim(cid, rev.toLong))
          }
        case "historyRequested" =>
          exact(fields, Set("key", "nodeId")).flatMap { _ =>
            nodeIdField(fields, "nodeId").map(WireIntent.HistoryRequested.apply)
          }
        case other => Left(WireError.BadIntent(other))
      }
    }

  // ------------------------------------------------------------------ decoding: server

  def decodeServer(text: String): Either[WireError, ServerFrame] =
    parseObject(text).flatMap(expectVersion).flatMap { fields =>
      str(fields, "type") flatMap {
        case "welcome" =>
          exact(fields, Set("v", "type", "actor", "workspaces", "layoutVersion", "grants")).flatMap { _ =>
            for
              actor <- bounded(fields, "actor", 64)
              workspaces <- stringArray(fields("workspaces"), 64)
              layout <- bounded(fields, "layoutVersion", 32)
              grants <- stringArray(fields("grants"), 16)
            yield ServerFrame.Welcome(actor, workspaces, layout, grants)
          }
        case "refuse" =>
          exact(fields, Set("v", "type", "reason")).flatMap { _ =>
            str(fields, "reason") flatMap { code =>
              darkforest.screen.RefusalCode.fromWire(code)
                .toRight(WireError.BadOutcome(code))
                .map(ServerFrame.Refuse.apply)
            }
          }
        case tpe @ ("opened" | "chunk") =>
          exact(fields, Set("v", "type", "subId", "generation", "seq", "total", "watermark", "nodes")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", 64)
              gen <- counter(fields, "generation")
              seq <- intField(fields, "seq")
              total <- intField(fields, "total")
              watermark <- counter(fields, "watermark")
              nodes <- nodeArray(fields("nodes"))
            yield
              if tpe == "opened" then ServerFrame.Opened(sub, gen, seq, total, watermark, nodes)
              else ServerFrame.Chunk(sub, gen, seq, total, watermark, nodes)
          }
        case "ready" =>
          exact(fields, Set("v", "type", "subId", "generation", "watermark")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", 64)
              gen <- counter(fields, "generation")
              watermark <- counter(fields, "watermark")
            yield ServerFrame.Ready(sub, gen, watermark)
          }
        case "patch" =>
          exact(fields, Set("v", "type", "subId", "generation", "base", "next", "through", "operations")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", 64)
              gen <- counter(fields, "generation")
              base <- counter(fields, "base")
              next <- counter(fields, "next")
              through <- counter(fields, "through")
              ops <- fields("operations") match
                case arr: ujson.Arr =>
                  arr.value.foldRight(Right(List.empty[PatchOp]): Either[WireError, List[PatchOp]]) { (item, acc) =>
                    for { a <- acc; op <- decodeOp(item) } yield op :: a
                  }
                case _ => Left(WireError.BadNumber("operations"))
            yield ServerFrame.Patch(sub, gen, base, next, through, ops)
          }
        case "result" =>
          exact(fields, Set("v", "type", "commandId", "conversationId", "outcome", "observed")).flatMap { _ =>
            for
              cid <- bounded(fields, "commandId", 128)
              conv <- nodeIdField(fields, "conversationId")
              outcome <- outcomeField(fields("outcome"))
              observed <- decodeBadge(fields("observed"))
            yield ServerFrame.Result(cid, conv, outcome, observed)
          }
        case "receipt" =>
          exact(fields, Set("v", "type", "commandId", "outcome", "observed", "inputHash")).flatMap { _ =>
            for
              cid <- bounded(fields, "commandId", 128)
              outcome <- outcomeField(fields("outcome"))
              observed <- decodeBadge(fields("observed"))
              hash <- bounded(fields, "inputHash", 128)
            yield ServerFrame.Receipt(cid, outcome, observed, hash)
          }
        case "receiptMissing" =>
          exact(fields, Set("v", "type", "commandId")).flatMap { _ =>
            bounded(fields, "commandId", 128).map(ServerFrame.ReceiptMissing.apply)
          }
        case "history" =>
          exact(fields, Set("v", "type", "commandId", "rows")).flatMap { _ =>
            for
              cid <- bounded(fields, "commandId", 128)
              rows <- fields("rows") match
                case arr: ujson.Arr =>
                  arr.value.foldRight(Right(List.empty[HistoryRow]): Either[WireError, List[HistoryRow]]) { (item, acc) =>
                    for { a <- acc; row <- decodeHistoryRow(item) } yield row :: a
                  }
                case _ => Left(WireError.BadString("rows", -1))
            yield ServerFrame.History(cid, rows)
          }
        case "reset" =>
          exact(fields, Set("v", "type", "subId", "generation", "reason")).flatMap { _ =>
            for
              sub <- bounded(fields, "subId", 64)
              gen <- counter(fields, "generation")
              reason <- str(fields, "reason") flatMap {
                case "staleBase" => Right(ResetReason.StaleBase)
                case "journalGap" => Right(ResetReason.JournalGap)
                case "accessRevoked" => Right(ResetReason.AccessRevoked)
                case other => Left(WireError.BadOutcome(other))
              }
            yield ServerFrame.Reset(sub, gen, reason)
          }
        case other => Left(WireError.UnknownType(other))
      }
    }

  private def outcomeField(value: ujson.Value): Either[WireError, Outcome] =
    value match
      case s: ujson.Str => Outcome.fromWire(s.value).toRight(WireError.BadOutcome(s.value))
      case _ => Left(WireError.BadString("outcome", -1))

  private def decodeHistoryRow(value: ujson.Value): Either[WireError, HistoryRow] =
    fieldsOf(value, "(historyRow)") flatMap { fields =>
      exact(fields, Set("t", "kind", "data")).flatMap { _ =>
        val time: Either[WireError, Double] = fields.get("t") match
          case Some(n: ujson.Num) if !n.value.isInfinite && n.value >= 0 => Right(n.value)
          case Some(_) => Left(WireError.BadNumber("t"))
          case None => Left(WireError.MissingKey("t"))
        val kindE: Either[WireError, String] = bounded(fields, "kind", 32)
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

  private def decodeOp(value: ujson.Value): Either[WireError, PatchOp] =
    fieldsOf(value, "(op)") flatMap { fields =>
      str(fields, "op") flatMap {
        case "upsert" =>
          exact(fields, Set("op", "node")).flatMap { _ =>
            decodeNode(fields.getOrElse("node", ujson.Null)).map(PatchOp.Upsert.apply)
          }
        case "remove" =>
          exact(fields, Set("op", "nodeId")).flatMap { _ =>
            nodeIdField(fields, "nodeId").map(PatchOp.Remove.apply)
          }
        case "claim" =>
          exact(fields, Set("op", "nodeId", "owner", "claimRev")).flatMap { _ =>
            for
              node <- nodeIdField(fields, "nodeId")
              owner <- fields("owner") match
                case ujson.Null => Right(ClaimOwner.Unset)
                case other => asText(other).flatMap(Validate.actor(_))
                  .toRight(WireError.BadString("owner", 64)).map(ClaimOwner.Owned.apply)
              rev <- counter(fields, "claimRev")
            yield PatchOp.Claim(node, owner, rev)
          }
        case other => Left(WireError.BadOp(other))
      }
    }

  private def decodeNode(value: ujson.Value): Either[WireError, NodeRecord] =
    fieldsOf(value, "(node)") flatMap { fields =>
      val allowed = Set("id", "born", "state", "parent", "conversation", "assignment", "badge", "topLevelCanvas", "claim")
      val unexpected = fields.keySet -- allowed
      if unexpected.nonEmpty then Left(WireError.UnexpectedKey(unexpected.toSeq.sorted.mkString(",")))
      else
        for
          id <- nodeIdField(fields, "id")
          born <- fields.get("born") match
            case Some(n: ujson.Num) if !n.value.isInfinite => Right(n.value)
            case Some(_) => Left(WireError.BadNumber("born"))
            case None => Left(WireError.MissingKey("born"))
          state <- bounded(fields, "state", 32)
          parent <- optNodeId(fields, "parent")
          conversation <- optNodeId(fields, "conversation")
          assignment <- optBounded(fields, "assignment", 500)
          // An empty badge is valid: a free authorized conversation row carries
          // its revision without any badge text.
          badge <- fields.get("badge") match
            case None => Right("")
            case Some(ujson.Null) => Right("")
            case Some(v) => asText(v)
              .flatMap(s => if s.length <= 32 && !s.exists(ch => ch < ' ' || ch == '\u007f') then Some(s) else None)
              .toRight(WireError.BadString("badge", 32))
          topLevel <- fields.get("topLevelCanvas") match
            case Some(b: ujson.Bool) => Right(Some(b.value))
            case Some(_) => Left(WireError.BadNumber("topLevelCanvas"))
            case None => Right(None)
          claim <- fields.get("claim") match
            case Some(ujson.Null) => Right(None)
            case Some(v) => decodeBadge(v).map(Some(_))
            case None => Right(None)
        yield NodeRecord(id, born, state, parent, conversation, assignment, badge, topLevel, claim)
    }

  private def decodeBadge(value: ujson.Value): Either[WireError, ClaimBadge] =
    fieldsOf(value, "(badge)") flatMap { fields =>
      exact(fields, Set("owner", "claimRev")).flatMap { _ =>
        for
          // A free-but-authorized row has a null owner; the revision is always present.
          owner <- fields("owner") match
            case ujson.Null => Right(None)
            case other => asText(other).flatMap(Validate.actor(_))
              .toRight(WireError.BadString("owner", 64)).map(Some(_))
          rev <- counter(fields, "claimRev")
        yield ClaimBadge(owner, rev)
      }
    }

  private def nodeArray(value: ujson.Value): Either[WireError, List[NodeRecord]] =
    value match
      case arr: ujson.Arr =>
        arr.value.foldRight(Right(List.empty[NodeRecord]): Either[WireError, List[NodeRecord]]) { (item, acc) =>
          for { a <- acc; node <- decodeNode(item) } yield node :: a
        }
      case _ => Left(WireError.BadString("nodes", -1))

  private def stringArray(value: ujson.Value, max: Int): Either[WireError, List[String]] =
    value match
      case arr: ujson.Arr =>
        arr.value.foldRight(Right(List.empty[String]): Either[WireError, List[String]]) { (item, acc) =>
          for
            a <- acc
            s <- asText(item).flatMap(Validate.bounded(_, max)).toRight(WireError.BadString("(item)", max))
          yield s :: a
        }
      case _ => Left(WireError.BadString("(array)", max))

  // ------------------------------------------------------------------ encoding

  def encodeClient(frame: ClientFrame): String = frame match
    case ClientFrame.Hello(clientId) =>
      render("hello", "clientId" -> clientId)
    case ClientFrame.Watch(sub, gen, anchor, before, after, layout) =>
      render("watch", "subId" -> sub, "generation" -> gen.toString, "anchor" -> anchor,
        "before" -> before, "after" -> after, "layout" -> layout)
    case ClientFrame.Unwatch(sub, gen) =>
      render("unwatch", "subId" -> sub, "generation" -> gen.toString)
    case ClientFrame.Command(cid, sub, intent) =>
      render("command", "commandId" -> cid, "subId" -> sub, "intent" -> encodeIntent(intent))
    case ClientFrame.LookupReceipt(cid) =>
      render("lookupReceipt", "commandId" -> cid)
    case ClientFrame.Applied(sub, gen, through) =>
      render("applied", "subId" -> sub, "generation" -> gen.toString, "through" -> through.toString)

  def encodeServer(frame: ServerFrame): String = frame match
    case ServerFrame.Welcome(actor, workspaces, layout, grants) =>
      render("welcome", "actor" -> actor, "workspaces" -> workspaces,
        "layoutVersion" -> layout, "grants" -> grants)
    case ServerFrame.Refuse(code) =>
      render("refuse", "reason" -> darkforest.screen.RefusalCode.wireKey(code))
    case ServerFrame.Opened(sub, gen, seq, total, watermark, nodes) =>
      part("opened", sub, gen, seq, total, watermark, nodes)
    case ServerFrame.Chunk(sub, gen, seq, total, watermark, nodes) =>
      part("chunk", sub, gen, seq, total, watermark, nodes)
    case ServerFrame.Ready(sub, gen, watermark) =>
      render("ready", "subId" -> sub, "generation" -> gen.toString, "watermark" -> watermark.toString)
    case ServerFrame.Patch(sub, gen, base, next, through, operations) =>
      render("patch", "subId" -> sub, "generation" -> gen.toString, "base" -> base.toString,
        "next" -> next.toString, "through" -> through.toString,
        "operations" -> operations.map(op => encodeOp(op)))
    case ServerFrame.Result(cid, conv, outcome, observed) =>
      render("result", "commandId" -> cid, "conversationId" -> conv,
        "outcome" -> Outcome.wireKey(outcome), "observed" -> encodeBadge(observed))
    case ServerFrame.Receipt(cid, outcome, observed, hash) =>
      render("receipt", "commandId" -> cid, "outcome" -> Outcome.wireKey(outcome),
        "observed" -> encodeBadge(observed), "inputHash" -> hash)
    case ServerFrame.ReceiptMissing(cid) =>
      render("receiptMissing", "commandId" -> cid)
    case ServerFrame.History(cid, rows) =>
      render("history", "commandId" -> cid, "rows" -> rows.map(row =>
        ujson.Obj("t" -> jsonValue(row.t), "kind" -> jsonValue(row.kind), "data" -> ujson.read(row.data))))
    case ServerFrame.Reset(sub, gen, reason) =>
      render("reset", "subId" -> sub, "generation" -> gen.toString, "reason" -> ResetReason.wireKey(reason))

  private def part(tpe: String, sub: String, gen: Counter, seq: Int, total: Int,
                   watermark: Counter, nodes: List[NodeRecord]): String =
    render(tpe, "subId" -> sub, "generation" -> gen.toString, "seq" -> seq, "total" -> total,
      "watermark" -> watermark.toString, "nodes" -> nodes.map(node => encodeNode(node)))

  private def encodeIntent(intent: WireIntent): ujson.Value = intent match
    case WireIntent.ClaimConversation(target) =>
      ujson.Obj("key" -> jsonValue("claimConversation"), "conversationId" -> jsonValue(target.conversationId),
        "observedRev" -> jsonValue(target.observedRev.toString))
    case WireIntent.ReleaseClaim(target) =>
      ujson.Obj("key" -> jsonValue("releaseClaim"), "conversationId" -> jsonValue(target.conversationId),
        "observedRev" -> jsonValue(target.observedRev.toString))
    case WireIntent.HistoryRequested(node) =>
      ujson.Obj("key" -> jsonValue("historyRequested"), "nodeId" -> jsonValue(node))

  private def encodeOp(op: PatchOp): ujson.Value = op match
    case PatchOp.Upsert(node) => ujson.Obj("op" -> jsonValue("upsert"), "node" -> encodeNode(node))
    case PatchOp.Remove(nodeId) => ujson.Obj("op" -> jsonValue("remove"), "nodeId" -> jsonValue(nodeId))
    case PatchOp.Claim(nodeId, owner, rev) =>
      ujson.Obj("op" -> jsonValue("claim"), "nodeId" -> jsonValue(nodeId),
        "owner" -> (owner match
          case ClaimOwner.Unset => ujson.Null
          case ClaimOwner.Owned(actor) => jsonValue(actor)),
        "claimRev" -> jsonValue(rev.toString))

  private def encodeNode(node: NodeRecord): ujson.Obj =
    val fields = scala.collection.mutable.ListBuffer.empty[(String, ujson.Value)]
    fields += "id" -> jsonValue(node.id)
    fields += "born" -> jsonValue(node.born)
    fields += "state" -> jsonValue(node.state)
    node.parent.foreach(p => fields += "parent" -> jsonValue(p))
    node.conversation.foreach(c => fields += "conversation" -> jsonValue(c))
    node.assignment.foreach(a => fields += "assignment" -> jsonValue(a))
    if node.badge.nonEmpty then fields += "badge" -> jsonValue(node.badge)
    node.topLevelCanvas.foreach(t => fields += "topLevelCanvas" -> jsonValue(t))
    node.claim.foreach(c => fields += "claim" -> encodeBadge(c))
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