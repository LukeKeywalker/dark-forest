package darkforest.server

import cats.effect.{IO, Ref}
import cats.effect.std.Queue
import cats.effect.syntax.all.*
import cats.syntax.all.*
import darkforest.core.{ActorId, Command, CommandId, CommandOutcome, ConversationId, ForestId, HistoryEvent, Ownership, Receipt, Reply}
import darkforest.screen.RefusalCode
import darkforest.wire.{ClientFrame, ClaimBadge, ClaimOwner, Counter, HistoryRow, NodeRecord, Outcome, PatchOp, Protocol, ServerFrame, WireCodec, WireError, WireIntent}
import fs2.{Pipe, Stream}
import org.http4s.websocket.WebSocketFrame

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

/** One subscription's diff state (server/contract.md §6). */
private[server] final case class WsSubState(
    generation: Counter,
    snapshot: WindowSnapshot,
    rowLimit: Int,
    projRev: Counter,
)

/** One connection's session state. */
private[server] final case class WsSessionState(
    helloed: Boolean,
    subs: Map[String, WsSubState],
    closed: Boolean,
)

/**
 * One authenticated WebSocket connection's protocol session (server/contract.md §6).
 *
 * Owns: hello-once ordering, watch/snapshot emission in ordered parts, command execution
 * through A's [[darkforest.core.ForestStore]] (bounded; the DB connection is released before
 * any socket write), receipt lookups, history reads, the bounded per-connection outbound
 * queue, the fragment/size/rate bounds, and the per-subscription poll/diff loop that keeps
 * every browser converged on the newest revision without losing newer ones on a race.
 *
 * All frame encoding/decoding goes through B's `darkforest.wire.WireCodec` unchanged.
 */
final class WsSession private (
    connId: String,
    actor: ActorId,
    deps: ServerDeps,
    outbound: Queue[IO, Option[WebSocketFrame]],
    bucket: TokenBucket,
    state: Ref[IO, WsSessionState],
    fragment: Ref[IO, Option[(ByteArrayOutputStream, Long)]],
):

  private val forestId = ForestId(deps.config.forestId)

  // ------------------------------------------------------------------ inbound

  /** The receive pipe: bounded manual fragment reassembly + strict decode + dispatch. */
  def receivePipe: Pipe[IO, WebSocketFrame, Unit] =
    frames => frames.evalMap(handleFrame)

  /** Called when the inbound stream ends for any reason (client close, error, shutdown). */
  def onConnectionEnd: IO[Unit] = terminate(CloseCodes.Normal)

  private def handleFrame(frame: WebSocketFrame): IO[Unit] =
    frame match
      case t: WebSocketFrame.Text =>
        val bytes = t.str.getBytes(StandardCharsets.UTF_8)
        if bytes.length > Protocol.MaxClientMessageBytes then
          refuseAndClose(RefusalCode.BadRequest, CloseCodes.TooBig)
        else if t.last then
          fragment.get.flatMap {
            case None => processText(t.str)
            case Some(_) =>
              // A complete text frame while a fragment is in progress is malformed.
              refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          }
        else
          fragment.get.flatMap {
            case Some(_) =>
              // A second Text frame can only continue a message if it is a Continuation;
              // a fresh Text while fragmenting is a protocol violation.
              refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
            case None =>
              val out = new ByteArrayOutputStream(bytes.length)
              out.write(bytes)
              fragment.set(Some((out, bytes.length)))
          }
      case c: WebSocketFrame.Continuation =>
        fragment.get.flatMap {
          case None => refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          case Some((out, total)) =>
            val add = c.data.length
            if total + add > Protocol.MaxClientMessageBytes then
              refuseAndClose(RefusalCode.BadRequest, CloseCodes.TooBig)
            else
              out.write(c.data.toArray)
              if c.last then
                fragment.set(None) *>
                  processText(new String(out.toByteArray, StandardCharsets.UTF_8))
              else fragment.set(Some((out, total + add)))
        }
      case _: WebSocketFrame.Binary =>
        // M1 is text-only (all frames are JSON text, browser/contract.md §1).
        refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
      case _: WebSocketFrame.Close =>
        terminate(CloseCodes.Normal)
      case _: WebSocketFrame.Ping => IO.unit
      case _: WebSocketFrame.Pong => IO.unit

  private def processText(text: String): IO[Unit] =
    bucket.tryConsume().flatMap {
      case false =>
        logClose("rateLimited") *>
          emit(ServerFrame.Refuse(RefusalCode.RateLimited)) *> terminate(CloseCodes.PolicyViolation)
      case true =>
        WireCodec.decodeClient(text) match
          case Left(WireError.VersionMismatch(_)) =>
            logClose("protocolMismatch") *>
              emit(ServerFrame.Refuse(RefusalCode.ProtocolMismatch)) *> terminate(CloseCodes.ProtocolError)
          case Left(_) =>
            logClose("badRequest") *>
              emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
          case Right(frame) => dispatch(frame)
    }

  private def dispatch(frame: ClientFrame): IO[Unit] =
    state.get.flatMap { st =>
      frame match
        case ClientFrame.Hello(_) =>
          if st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else sendWelcome *> state.update(s => s.copy(helloed = true))
        case ClientFrame.Watch(subId, generation, _, before, after, layout) =>
          if !st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else if layout != WsSession.LayoutName then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else if st.subs.get(subId).exists(s => Counter.compare(s.generation, generation) >= 0) then
            IO.unit // superseded or stale generation: ignore (a newer generation cancels old work)
          else startSnapshot(subId, generation, before, after)
        case ClientFrame.Unwatch(subId, _) =>
          state.update(s => s.copy(subs = s.subs - subId))
        case ClientFrame.Command(commandId, _, intent) =>
          if !st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else handleCommand(commandId, intent)
        case ClientFrame.LookupReceipt(commandId) =>
          if !st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else handleReceiptLookup(commandId)
        case ClientFrame.Applied(_, _, _) =>
          IO.unit // M1: acknowledgement accepted and ignored (bounded log only)
    }

  // ------------------------------------------------------------------ outbound helpers

  private def emit(frame: ServerFrame): IO[Unit] =
    val text = WebSocketFrame.Text(WireCodec.encodeServer(frame))
    outbound.tryOffer(Some(text)).flatMap {
      case true => IO.unit
      case false =>
        // Outbound queue full: a stalled reader is disconnected; unsettled commands recover
        // via lookupReceipt on reconnect — never a blind mutation replay.
        logClose("outboundFull") *> terminate(CloseCodes.PolicyViolation)
    }

  private def refuseAndClose(code: RefusalCode, wsCode: Int): IO[Unit] =
    logClose(code.toString) *> emit(ServerFrame.Refuse(code)) *> terminate(wsCode)

  /** Idempotent: the first caller closes; later calls are no-ops. */
  def terminate(closeCode: Int): IO[Unit] =
    state.modify { st =>
      if st.closed then (st, false) else (st.copy(closed = true), true)
    }.flatMap {
      case true =>
        val closeFrame = WebSocketFrame.Close(closeCode) match
          case Right(frame) => frame
          case Left(_) => WebSocketFrame.Close() // codes are all in-range; defensive only
        // Best-effort drain into the send stream: `offer` blocks while a (slow) reader drains;
        // a permanently stalled client is cut after the bound instead of pinning this fiber.
        (outbound.offer(Some(closeFrame)) *> outbound.offer(None))
          .timeoutTo(WsLimits.TerminateDrainTimeout, IO.unit) *>
          deps.hub.unregister(connId)
      case false => IO.unit
    }

  // ------------------------------------------------------------------ welcome / snapshot

  private def sendWelcome: IO[Unit] =
    (deps.reads.workspacesFor(actor), deps.reads.grantsFor(actor)).tupled.flatMap {
      case (workspaces, grants) =>
        emit(ServerFrame.Welcome(actor.value, workspaces, WsSession.LayoutName, grants))
    }.handleErrorWith { err =>
      logError("welcome", err) *> terminate(CloseCodes.InternalError)
    }

  private def startSnapshot(subId: String, generation: Counter, before: Int, after: Int): IO[Unit] =
    // M1 window: the whole authorized forest, bounded (anchor is accepted and ignored — M2 work).
    val rowLimit = (before.toLong + after.toLong + 1L).min(500L).toInt
    deps.reads.snapshot(actor, rowLimit).attempt.flatMap {
      case Left(err) => logError("snapshot", err) *> terminate(CloseCodes.InternalError)
      case Right(snap) =>
        val parts = snap.nodes.grouped(WsSession.SnapshotPartSize).toList
        val total = math.max(1, parts.length)
        val watermark = WsSession.counterOf(snap.watermark)
        val sendParts =
          emit(ServerFrame.Opened(subId, generation, 1, total, watermark,
            parts.headOption.getOrElse(Nil))) *>
            parts.tail.zipWithIndex.traverse_ { case (part, idx) =>
              emit(ServerFrame.Chunk(subId, generation, 2 + idx, total, watermark, part))
            } *>
            emit(ServerFrame.Ready(subId, generation, watermark))
        sendParts *> state.update(s => s.copy(subs = s.subs.updated(subId,
          WsSubState(generation, snap, rowLimit, WsSession.zeroCounter))))
    }

  // ------------------------------------------------------------------ commands / receipts / history

  private def handleCommand(commandId: String, intent: WireIntent): IO[Unit] =
    intent match
      case WireIntent.HistoryRequested(nodeId) => handleHistory(commandId, nodeId)
      case claimIntent =>
        SyntheticClaimRequests.validate(forestId, actor.value, commandId, claimIntent) match
          case Left(rejection) =>
            logRejection(s"claimRequestRejected:$rejection") *>
              emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
          case Right(command) => submitCommand(commandId, command)

  private def submitCommand(commandId: String, command: Command): IO[Unit] =
    // Bounded blocking DB IO; `submit` is one self-contained transaction, so the connection is
    // released before any socket write (rewrite plan §3).
    deps.dbPermits.permit.use(_ => IO.blocking(deps.store.submit(command))).attempt.flatMap {
      case Right(outcome) =>
        emit(resultFrame(commandId, command.conversationId.value, outcome)) *>
          deps.changeSignal.update(_ + 1L) // wake every connection's poller immediately
      case Left(_: darkforest.core.CommandIdReuse) =>
        logRejection("commandIdReuse") *>
          emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
      case Left(err) =>
        logError("submit", err) *> terminate(CloseCodes.InternalError)
    }

  /**
   * Stable result mapping (server/contract.md §6). `ReplyKind.observedOwner` does not cover
   * every case, so the owner badge is derived here explicitly; outcomes that must never
   * identify an owner (unavailable/blocked/revisionExhausted) carry owner null, and
   * unavailable/blocked use a "0" revision placeholder the client ignores (B contract §3).
   */
  private def resultFrame(commandId: String, conversationId: String, outcome: CommandOutcome): ServerFrame =
    val (wireOutcome, owner, rev) = outcome.reply match
      case Reply.Claimed(rev)                       => (Outcome.Claimed, Some(actor.value), rev)
      case Reply.Released(rev)                      => (Outcome.Released, None, rev)
      case Reply.Unchanged(rev)                     => (Outcome.Unchanged, Some(actor.value), rev)
      case Reply.Conflict(Ownership.Owned(by), rev) => (Outcome.Conflict, Some(by.value), rev)
      case Reply.Conflict(Ownership.Unowned, rev)   => (Outcome.Conflict, None, rev)
      case Reply.AlreadyClaimed(by, rev)            => (Outcome.AlreadyClaimed, Some(by.value), rev)
      case Reply.NotOwner(rev)                      => (Outcome.NotOwner, None, rev)
      case Reply.RevisionExhausted(rev)             => (Outcome.RevisionExhausted, None, rev)
      case Reply.Unavailable                        => (Outcome.Unavailable, None, WsSession.PlaceholderRev)
      case Reply.Blocked                            => (Outcome.Blocked, None, WsSession.PlaceholderRev)
    ServerFrame.Result(commandId, conversationId, wireOutcome,
      ClaimBadge(owner, WsSession.counterOf(rev)))

  private def handleReceiptLookup(commandId: String): IO[Unit] =
    deps.dbPermits.permit.use(_ =>
      IO.blocking(deps.store.receipt(actor, CommandId(commandId)))
    ).attempt.flatMap {
      case Left(err) => logError("receiptLookup", err) *> terminate(CloseCodes.InternalError)
      case Right(maybeReceipt) =>
        maybeReceipt.flatMap(receiptFrame) match
          case Some(frame) => emit(frame)
          case None => emit(ServerFrame.ReceiptMissing(commandId))
    }

  private def receiptFrame(receipt: Receipt): Option[ServerFrame] =
    Outcome.fromWire(receipt.outcomeKind).map { outcome =>
      val rev = if receipt.observedRev < 0L then WsSession.PlaceholderRev else receipt.observedRev
      // `Receipt.from` persists an observed owner only for refusal outcomes (AlreadyClaimed /
      // Conflict(Owned)); a `Claimed`/`Unchanged` receipt therefore stores none. The original
      // Result frame still attributed those to the issuing actor, and a receipt read is scoped to
      // the authenticated actor (`store.receipt(actor, …)`), so the lookup actor IS the issuer.
      // Derive the same owner here so a durable receipt never contradicts the result it replays.
      val owner = outcome match
        case Outcome.Claimed | Outcome.Unchanged => Some(actor.value)
        case _                                   => receipt.observedOwner.map(_.value)
      ServerFrame.Receipt(receipt.commandId.value, outcome,
        ClaimBadge(owner, WsSession.counterOf(rev)), receipt.inputHash)
    }

  private def handleHistory(commandId: String, nodeId: String): IO[Unit] =
    deps.dbPermits.permit.use(_ =>
      IO.blocking(deps.store.history(actor, ConversationId(nodeId), WsSession.HistoryLimit))
    ).attempt.flatMap {
      case Left(err) => logError("history", err) *> terminate(CloseCodes.InternalError)
      case Right(maybeEvents) =>
        // Unauthorized/hidden targets yield no rows: no data is leaked, ever.
        val rows = maybeEvents.getOrElse(Nil).flatMap(historyRow)
        emit(ServerFrame.History(commandId, rows))
    }

  private def historyRow(event: HistoryEvent): Option[HistoryRow] =
    scala.util.Try(ujson.read(event.data)) match
      case scala.util.Success(obj: ujson.Obj) =>
        Some(HistoryRow(event.sourceTime.toDouble, event.kind, obj.render()))
      case _ => None // a malformed data row is never forwarded (seed data is well-formed)

  // ------------------------------------------------------------------ poll / diff

  /** Per-connection poller: timer ticks merged with the global change signal; emits nothing. */
  def pollStream: Stream[IO, Nothing] =
    Stream.awakeEvery[IO](deps.config.windowPollMs.millis)
      .merge(deps.changeSignal.discrete.map(_ => ()))
      .evalMap(_ => pollOnce.handleErrorWith(err => logError("poll", err) *> IO.unit))
      .drain

  private def pollOnce: IO[Unit] =
    state.get.flatMap { st =>
      if st.closed then IO.unit
      else st.subs.toList.traverse_ { case (subId, sub) => diffSub(subId, sub) }
    }

  private def diffSub(subId: String, sub: WsSubState): IO[Unit] =
    deps.reads.snapshot(actor, sub.rowLimit).attempt.flatMap {
      case Left(err) => logError("pollSnapshot", err) *> IO.unit
      case Right(snap) =>
        val ops = diffNodes(sub.snapshot.nodes, snap.nodes)
        if ops.isEmpty then IO.unit
        else
          val nextRev = Counter.next(sub.projRev)
          emit(ServerFrame.Patch(subId, sub.generation, sub.projRev, nextRev,
            WsSession.counterOf(snap.watermark), ops)) *>
            state.update(s => s.copy(subs = s.subs.updated(subId,
              sub.copy(snapshot = snap, projRev = nextRev))))
    }

  /**
   * Diff two authorized window reads. Each patch reflects one fresh consistent read and each
   * connection's queue is FIFO, so both browsers converge on the newest revision without
   * losing newer ones on a race; rapid changes coalesce into one patch (plan §4).
   */
  private def diffNodes(before: List[NodeRecord], after: List[NodeRecord]): List[PatchOp] =
    val beforeMap = before.map(n => n.id -> n).toMap
    val afterMap = after.map(n => n.id -> n).toMap
    val added = afterMap.keys.filterNot(beforeMap.contains).toList.sorted
      .map(id => PatchOp.Upsert(afterMap(id)))
    val removed = beforeMap.keys.filterNot(afterMap.contains).toList.sorted
      .map(id => PatchOp.Remove(id))
    val changed = afterMap.keys.filter(beforeMap.contains).toList.sorted.flatMap { id =>
      val b = beforeMap(id)
      val a = afterMap(id)
      if b.claim != a.claim then List(PatchOp.Claim(id, claimOwner(a.claim), claimRevOf(a.claim)))
      else if b.born != a.born || b.state != a.state then List(PatchOp.Upsert(a))
      else Nil
    }
    added ++ removed ++ changed

  private def claimOwner(owner: Option[ClaimBadge]): ClaimOwner =
    owner.flatMap(_.owner) match
      case Some(name) => ClaimOwner.Owned(name)
      case None => ClaimOwner.Unset

  private def claimRevOf(badge: Option[ClaimBadge]): Counter =
    badge.map(_.claimRev).getOrElse(WsSession.zeroCounter)

  // ------------------------------------------------------------------ logging (no untrusted payloads)

  private def logClose(reason: String): IO[Unit] =
    IO(Console.err.println(s"[darkforest ws] conn=$connId actor=${actor.value} close=$reason"))

  private def logRejection(reason: String): IO[Unit] =
    IO(Console.err.println(s"[darkforest ws] conn=$connId actor=${actor.value} reject=$reason"))

  private def logError(where: String, err: Throwable): IO[Unit] =
    IO(Console.err.println(s"[darkforest ws] conn=$connId actor=${actor.value} $where failed: ${err.getClass.getSimpleName}"))

object WsSession:

  val LayoutName: String = "workspace-v1"
  private[server] val SnapshotPartSize: Int = 64
  private[server] val HistoryLimit: Int = 200

  /** Revision placeholder for outcomes that must never identify an owner (client ignores it). */
  private[server] val PlaceholderRev: Long = 0L

  private[server] val zeroCounter: Counter = Counter.of("0").get

  private[server] def counterOf(rev: Long): Counter =
    Counter.of(rev.toString).getOrElse(zeroCounter)

  def create(
      connId: String,
      actor: ActorId,
      deps: ServerDeps,
      outbound: Queue[IO, Option[WebSocketFrame]],
      bucket: TokenBucket,
  ): IO[WsSession] =
    for
      state <- Ref.of[IO, WsSessionState](WsSessionState(helloed = false, subs = Map.empty, closed = false))
      fragment <- Ref.of[IO, Option[(ByteArrayOutputStream, Long)]](None)
    yield new WsSession(connId, actor, deps, outbound, bucket, state, fragment)

object CloseCodes:
  val Normal: Int = 1000
  val ProtocolError: Int = 1002
  val PolicyViolation: Int = 1008
  val TooBig: Int = 1009
  val InternalError: Int = 1011
