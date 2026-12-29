package darkforest.server

import cats.effect.{Deferred, IO, Ref}
import cats.effect.syntax.all.*
import cats.syntax.all.*
import darkforest.core.{ActorId, Command, CommandId, CommandOutcome, ConversationId, CreationStore, ForestId, ForestReadStore, HistoryEvent, ManageConfig, Ownership, Receipt, Reply}
import darkforest.core.management.ExplanationConfig
import darkforest.screen.RefusalCode
import darkforest.wire.{ClientFrame, ClaimBadge, ClaimOwner, Counter, HistoryRow, M2ClientFrame, M2Codec, M3ClientFrame, M3Codec, M3ServerFrame, M4ClientFrame, M4Codec, M4ServerFrame, NodeRecord, Outcome, PatchOp, Protocol, ServerFrame, WireCodec, WireError, WireIntent}
import fs2.{Pipe, Stream}
import org.http4s.websocket.WebSocketFrame
import scodec.bits.ByteVector

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.time.Instant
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
    /** Present only for `m2:`-prefix capability clients on a ForestReadStore stack. */
    m2: Option[M2Session],
    /** Present ONLY for `m2:m3:`-negotiated clients on a progressive stack whose store is a
     *  [[CreationStore]] (server/m3-session.md §2): `welcome` → `m2.supported` → exactly one
     *  `m3.choices`. Raw `m2:` and M1 clients NEVER own one — their `m3.*` frames are
     *  protocol violations at the router. */
    m3: Option[M3Session],
    /** Present ONLY for `m2:m3:m4:`-negotiated clients on a progressive stack whose store
     *  implements BOTH [[darkforest.core.ManagementStore]] AND
     *  [[darkforest.core.management.ExplanationStore]] (server/m4-contract.md §3): `welcome`
     *  → `m2.supported` → `m3.choices` → exactly one `m4.capabilities`. Raw `m2:`, `m2:m3:`
     *  and M1 clients NEVER own one — their `m4.*` frames are protocol violations at the
     *  router (no capability bypass, ever). */
    m4: Option[M4Session],
)

/** Exact-slot identity used for generation-safe queued-content drops (m2-contract.md §2). */
private[server] final case class SlotTag(subId: String, generation: Counter)

/**
 * One buffered outbound frame: an optional slot tag (M2 frames carry their exact slot so a
 * superseded/unwatched/purged generation can be dropped from the buffer — "drop superseded
 * queued content, not just state") and an optional payload (`None` = end-of-stream sentinel).
 */
private[server] final case class OutboundItem(
    tag: Option[SlotTag],
    payload: Option[WebSocketFrame],
    bytes: Int,
)

/**
 * The bounded per-connection outbound buffer (server/contract.md §6): FIFO and depth-bounded
 * (`WsLimits.OutboundQueueDepth` — an M1 subscriber cannot allocate arbitrarily many huge
 * queues either), with TRUE removal by slot tag and a lost-wakeup-free take.
 *
 * Handshake (no lost wakeups): a taker that finds the buffer empty creates a `Deferred`
 * and registers it in the SAME atomic `modify` step; an offer appends and, when a waiter is
 * registered, clears and completes it in ONE atomic step. The woken taker re-checks the
 * buffer, so an item appended between registration and completion is still observed.
 */
private[server] final class OutboundBuffer private (
    maxDepth: Int,
    state: Ref[IO, (List[OutboundItem], Set[SlotTag], Option[Deferred[IO, Unit]])],
):

  /** false = buffer full (and not a forced control frame): the caller disconnects. */
  def offer(item: OutboundItem, force: Boolean = false): IO[Boolean] =
    state.modify { case (buffer, superseded, waiter) =>
      if buffer.length >= maxDepth && !force then ((buffer, superseded, waiter), (false, waiter))
      else ((buffer :+ item, superseded, None), (true, waiter))
    }.flatMap {
      case (true, Some(wakeup)) => wakeup.complete(()).void.as(true)
      case (true, None)         => IO.pure(true)
      case (false, _)           => IO.pure(false)
    }

  /** Remove every buffered item whose tag matches AND mark it superseded (popped races are
   *  skipped at take time); returns the dropped count. */
  def drop(predicate: SlotTag => Boolean): IO[Int] =
    state.modify { case (buffer, superseded, waiter) =>
      val matched = buffer.filter(item => item.tag.exists(predicate)).flatMap(_.tag)
      val kept = buffer.filterNot(item => item.tag.exists(predicate))
      ((kept, superseded ++ matched, waiter), buffer.length - kept.length)
    }

  def length: IO[Int] = state.get.map(_._1.length)

  /** Take the next wire frame; None ends the stream. Items tagged superseded are skipped. */
  def take: IO[Option[WebSocketFrame]] =
    def loop: IO[Option[WebSocketFrame]] =
      Deferred[IO, Unit].flatMap { wakeup =>
        state.modify { case (buffer, superseded, waiter) =>
          buffer match
            case Nil => ((Nil, superseded, Some(wakeup)), None)
            case item :: rest =>
              val skip = item.tag.exists(superseded.contains)
              ((rest, superseded, waiter), Some((skip, item.payload)))
        }.flatMap {
          case None => wakeup.get *> loop // woken by an offer: re-check the buffer
          case Some((true, _)) => loop    // superseded queued content: dropped, never sent
          case Some((false, payload)) => IO.pure(payload)
        }
      }
    loop

object OutboundBuffer:
  def create(maxDepth: Int): IO[OutboundBuffer] =
    Ref.of[IO, (List[OutboundItem], Set[SlotTag], Option[Deferred[IO, Unit]])](Nil, Set.empty, None)
      .map(new OutboundBuffer(maxDepth, _))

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
    outbound: OutboundBuffer,
    bucket: TokenBucket,
    state: Ref[IO, WsSessionState],
    fragment: Ref[IO, Option[(ByteArrayOutputStream, Long)]],
    sessionExpiry: Option[Instant],
    /** M9 [DF-M9-LIVE-CREATE] plant sockets ONLY: the gateway session revalidation
     *  (exact current actor + expiry equality) threaded from the upgrade. `None` is the
     *  frozen behavior — every M1–M4 stack, the demo and the private shadow/serve/readonly
     *  upgrades construct without it (the readonly OUTBOUND gate is a separate mechanism,
     *  unchanged). When present, a command NEVER executes on a revoked/invalid session:
     *  the check runs AFTER the db permit wait and IMMEDIATELY before the effect (M1), or
     *  BEFORE the frame is delegated to the M3 session (M3 plant — the router-level bound;
     *  the M3 session's own permit/gates are untouched). The revalidation takes NO db
     *  permit (its gateway lookup rides its own pool connection) — no permit deadlock.
     *  ANY failure fails closed. No actor, token or body is ever logged here. */
    commandRevalidate: Option[IO[Boolean]],
):

  private val forestId = ForestId(deps.config.forestId)

  // ------------------------------------------------------------------ inbound

  /** The receive pipe: bounded manual fragment reassembly + strict decode + dispatch. */
  def receivePipe: Pipe[IO, WebSocketFrame, Unit] =
    frames => frames.evalMap(handleFrame)

  /**
   * Called when the inbound stream ends for any reason (client close, error, shutdown).
   * TRANSPORT-OWNED lifecycle finalizer: ALWAYS runs — including when `closed` was already
   * flipped by a worker-triggered terminate (stall cut / grant loss / protocol violation).
   * (1) the once-only close transition (idempotent: the flip gates it), then (2) worker
   * cancellation + JOIN — on the TRANSPORT fiber, never on a worker, so nothing ever waits
   * on itself. No async orphan outlives the connection; no double finalization (every step
   * is once-only or idempotent).
   */
  def onConnectionEnd: IO[Unit] =
    terminate(CloseCodes.Normal) *>
      state.get.flatMap {
        case st if st.m2.isDefined =>
          st.m2 match
            case Some(session) => session.finalizeWorkers
            case None          => IO.unit
        case _ => IO.unit
      }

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
        // Routing discipline (browser/m3-contract.md §1/§2, server/m3-session.md §1): the M3
        // family routes by the top-level `type` prefix BEFORE any M1/M2 decode — the M3 codec
        // is the strictest preflight (StrictJson) and an M3 frame must NEVER reach the M1
        // baseline decoder (which rejects unknown types by design anyway). M2 then M1 keep
        // their exact existing paths and ordering.
        if M4Codec.routesToM4(text) then processM4Text(text)
        else if M3Codec.routesToM3(text) then processM3Text(text)
        else if M2Codec.routesToM2(text) then processM2Text(text)
        else
          WireCodec.decodeClient(text) match
            case Left(WireError.VersionMismatch(_)) =>
              logClose("protocolMismatch") *>
                emit(ServerFrame.Refuse(RefusalCode.ProtocolMismatch)) *> terminate(CloseCodes.ProtocolError)
            case Left(_) =>
              logClose("badRequest") *>
                emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
            case Right(frame) => dispatch(frame)
    }

  /**
   * Strict M3 decode + dispatch (server/m3-session.md §1). Decode failures are M1-style
   * protocol violations. An `m3.*` frame from an UNNEGOTIATED client (raw `m2:`, M1, or
   * `m2:m3:` without a CreationStore) is a protocol violation too — there is NO auth/capability
   * bypass: the frame never reaches the store.
   */
  private def processM3Text(text: String): IO[Unit] =
    M3Codec.decodeClient(text) match
      case Left(_) =>
        logClose("badRequestM3") *>
          emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
      case Right(frame) =>
        state.get.flatMap { st =>
          if !st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else st.m3 match
            case None =>
              // Un-negotiated client sent an m3.* frame: protocol violation, never a bypass.
              logClose("m3NotNegotiated") *>
                emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
            case Some(m3) =>
              frame match
                case p: M3ClientFrame.Plant  => m3.onPlant(p)
                case s: M3ClientFrame.Status => m3.onStatus(s)
        }

  // M9 [DF-M9-LIVE-CREATE]: the gateway session revalidation for an M3 PLANT is threaded
  // INSIDE [[M3Session]] (`sessionRevalidate` — after the db permit acquisition, immediately
  // before the store effect). A router-level recheck here was REMOVED as redundant: it could
  // only run BEFORE delegation, while the permit-hold point inside M3Session is the exact
  // fail-closed boundary (the frozen `None` path is byte-identical).

  /**
   * Strict M4 decode + dispatch (server/m4-contract.md §3/§6). Decode failures are M1-style
   * protocol violations. An `m4.*` frame from an UNNEGOTIATED client (raw `m2:`, `m2:m3:`,
   * or `m2:m3:m4:` on a stack WITHOUT both M4 algebras) is a protocol violation too — there
   * is NO auth/capability bypass: the frame never reaches the store.
   */
  private def processM4Text(text: String): IO[Unit] =
    M4Codec.decodeClient(text) match
      case Left(_) =>
        logClose("badRequestM4") *>
          emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
      case Right(frame) =>
        state.get.flatMap { st =>
          if !st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else st.m4 match
            case None =>
              // Un-negotiated client sent an m4.* frame: protocol violation, never a bypass.
              logClose("m4NotNegotiated") *>
                emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
            case Some(m4) =>
              frame match
                case f: M4ClientFrame.Manage        => m4.onManage(f)
                case f: M4ClientFrame.ManageStatus  => m4.onManageStatus(f)
                case f: M4ClientFrame.MyClaims      => m4.onMyClaims(f)
                case f: M4ClientFrame.Explain       => m4.onExplain(f)
                case f: M4ClientFrame.ExplainStatus => m4.onExplainStatus(f)
        }

  /** Strict M2 decode + dispatch; decode failures are M1-style protocol violations. */
  private def processM2Text(text: String): IO[Unit] =
    M2Codec.decodeClient(text) match
      case Left(_) =>
        logClose("badRequestM2") *>
          emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
      case Right(frame) =>
        state.get.flatMap {
          case st if !st.helloed =>
            refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          case st =>
            st.m2 match
              case None =>
                // An `m2.*` frame from a non-progressive client is a protocol violation.
                refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
              case Some(m2) =>
                frame match
                  case w: M2ClientFrame.Watch    => m2.onWatch(w)
                  case u: M2ClientFrame.Unwatch  => m2.onUnwatch(u)
                  case h: M2ClientFrame.History  => m2.onHistory(h)
                  case r: M2ClientFrame.Resolve  => m2.onResolve(r)
                  case a: M2ClientFrame.Applied  => m2.onApplied(a)
        }

  private def dispatch(frame: ClientFrame): IO[Unit] =
    state.get.flatMap { st =>
      frame match
        case ClientFrame.Hello(clientId) =>
          if st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else sendHello(clientId)
        case ClientFrame.Watch(subId, generation, _, before, after, layout) =>
          if !st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else if st.m2.isDefined then
            // No dual M1/M2 views for progressive clients (browser/m2-contract.md §1):
            // the M1 demo window is torn down; an M1 watch is a protocol violation.
            refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else if layout != WsSession.LayoutName then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else if st.subs.get(subId).exists(s => Counter.compare(s.generation, generation) >= 0) then
            IO.unit // superseded or stale generation: ignore (a newer generation cancels old work)
          else startSnapshot(subId, generation, before, after)
        case ClientFrame.Unwatch(subId, _) =>
          state.update(s => s.copy(subs = s.subs - subId))
        case ClientFrame.Command(commandId, _, intent) =>
          if !st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else
            // LAZY gate (server/m3-session.md §3): expiry AND closed-state are checked before
            // any mutation, and the effect is SKIPPED — not merely preceded by a terminate —
            // when the session is dead. The old `checkSessionExpiry *> handleCommand` ran the
            // store effect even after expiry had flipped the session closed; the post-permit
            // recheck inside submitCommand/handleHistory closes the same race.
            sessionLiveGate.flatMap {
              case false => IO.unit
              case true  => handleCommand(commandId, intent)
            }
        case ClientFrame.LookupReceipt(commandId) =>
          if !st.helloed then refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError)
          else
            sessionLiveGate.flatMap {
              case false => IO.unit
              case true  => handleReceiptLookup(commandId)
            }
        case ClientFrame.Applied(_, _, _) =>
          IO.unit // M1: acknowledgement accepted and ignored (bounded log only)
    }

  // ------------------------------------------------------------------ outbound helpers

  private def emit(frame: ServerFrame): IO[Unit] =
    val encoded = WireCodec.encodeServer(frame)
    val text = WebSocketFrame.Text(encoded)
    val bytes = encoded.getBytes(StandardCharsets.UTF_8).length
    // The socket bound covers M1 fallback traffic + the command reserve: count it.
    IO(M2Metrics.recordBytes(bytes.toLong)) *>
      outbound.offer(OutboundItem(None, Some(text), bytes)).flatMap {
      case true => IO.unit
      case false =>
        // Outbound buffer full: a stalled reader is disconnected; unsettled commands recover
        // via lookupReceipt on reconnect — never a blind mutation replay.
        logClose("outboundFull") *> terminate(CloseCodes.PolicyViolation)
    }

  private def refuseAndClose(code: RefusalCode, wsCode: Int): IO[Unit] =
    logClose(code.toString) *> emit(ServerFrame.Refuse(code)) *> terminate(wsCode)

  /** Idempotent: the first caller closes; later calls are no-ops. */
  def terminate(closeCode: Int): IO[Unit] =
    // ONCE-ONLY + UNCANCELABLE + SHORT close transition: the `closed` flip, hub unregister,
    // the close frame + end-of-stream sentinel and the M2 session close transition
    // (state/credit/gauges) — with NO fiber cancels, NO joins and NO self-await ANYWHERE.
    // ANY fiber may call this (stall watchdog, revalidation, the transport finalizer) and
    // the transition can NEVER be interrupted half-way: the old cancellable branch could
    // skip the sentinel/unregister/shutdown after the `closed` flip had already been set.
    // `offer(force = true)` is a pure Ref step (it cannot suspend inside the uncancelable
    // region). The worker fibers are cancelled AND joined by the transport-owned finalizer
    // (onConnectionEnd), which always runs when the connection stream ends — even when
    // `closed` was flipped here first.
    IO.uncancelable { _ =>
      state.modify { st =>
        if st.closed then (st, false) else (st.copy(closed = true), true)
      }.flatMap {
        case false => IO.unit
        case true =>
          val closeFrame = WebSocketFrame.Close(closeCode) match
            case Right(frame) => frame
            case Left(_) => WebSocketFrame.Close() // codes are all in-range; defensive only
          // Control frames bypass the depth bound (forced): the close frame and the
          // end-of-stream sentinel must always reach a draining reader. The send stream
          // skips superseded queued content and ends on the sentinel. Hub unregister runs
          // FIRST (a leaked hub registration keeps signalling a dead connection; hub
          // shutdownAll can no longer pick up a dying socket).
          deps.hub.unregister(connId) *>
            // Stale scoped M3/M4 data NEVER rides a terminating socket (server/m3-session.md
            // §4, server/m4-contract.md §6): the reserved tags are dropped from the buffer
            // BEFORE the close frame is forced.
            dropM3Queued *>
            dropM4Queued *>
            outbound.offer(OutboundItem(None, Some(closeFrame), 0), force = true) *>
            outbound.offer(OutboundItem(None, None, 0), force = true) *>
            state.get.flatMap {
              case st if st.m2.isDefined =>
                // NOT `Option.foreach(_.shutdown)`: that discards the IO and never runs it.
                st.m2 match
                  case Some(session) => session.shutdown
                  case None          => IO.unit
              case _ => IO.unit
            }
      }
    }

  // ------------------------------------------------------------------ welcome / snapshot

  /**
   * LAZY session liveness gate (server/m3-session.md §3): `false` = the session is CLOSED or
   * EXPIRED — the caller MUST NOT run the effect (and the store calls re-check this gate AFTER
   * holding their DB permit, so no effect ever lands on a dead session). An expired session
   * terminates (Normal) exactly like the historical expiry path; a closed session is inert
   * (terminate is once-only). Fresh sessions are unaffected (cheap local clock + Ref read).
   */
  private def sessionLiveGate: IO[Boolean] =
    state.get.flatMap { st =>
      if st.closed then IO.pure(false)
      else sessionExpiry match
        case Some(expiry) if !Instant.now().isBefore(expiry) =>
          logClose("sessionExpired") *> terminate(CloseCodes.Normal).as(false)
        case _ => IO.pure(true)
    }

  /** Gate + call: `None` = the session died — skip the effect, emit NOTHING. */
  private def withLiveSession[A](call: IO[A]): IO[Option[A]] =
    sessionLiveGate.flatMap {
      case false => IO.pure(None)
      case true  => call.map(Some(_))
    }

  private def sendWelcome: IO[Unit] =
    (deps.reads.workspacesFor(actor), deps.reads.grantsFor(actor)).tupled.flatMap {
      case (workspaces, grants) =>
        emit(ServerFrame.Welcome(actor.value, workspaces, WsSession.LayoutName, grants))
    }.handleErrorWith { err =>
      logError("welcome", err) *> terminate(CloseCodes.InternalError)
    }

  /**
   * Hello negotiation. A clientId with the `m2:` prefix on a ForestReadStore stack gets
   * `welcome` THEN `m2.supported` (browser/m2-contract.md §1) and an M2 controller; every
   * other client stays on the exact M1 flow (no `m2.supported`, ever).
   */
  private def sendHello(clientId: String): IO[Unit] =
    val progressive = clientId.startsWith("m2:") && progressiveCapable
    // M3 capability (browser/m3-contract.md §1, server/m3-session.md §2): the `m2:m3:` prefix
    // ALSO starts with `m2:`, so the progressive branch owns it. M3 is strictly additive:
    // welcome → m2.supported → exactly ONE m3.choices, and ONLY when the store implements
    // CreationStore. A raw `m2:` client and any M1 client never receive any `m3.*` frame; an
    // `m2:m3:` client on a stack WITHOUT a CreationStore simply never receives `m3.choices`
    // (the browser keeps the plant control hidden) and its `m3.*` frames are protocol
    // violations at processM3Text.
    val m3Requested = clientId.startsWith("m2:m3:")
    // M4 capability (server/m4-contract.md §3/§6): the `m2:m3:m4:` prefix ALSO starts with
    // `m2:` and `m2:m3:`, so the progressive branch owns it. M4 is strictly additive: one
    // `m4.capabilities` per negotiated connection, and ONLY when the store implements BOTH
    // ManagementStore AND ExplanationStore. A raw `m2:` / `m2:m3:` client never receives any
    // `m4.*` frame, and its `m4.*` frames are protocol violations at processM4Text.
    val m4Requested = clientId.startsWith("m2:m3:m4:")
    if !progressive then sendWelcome *> state.update(s => s.copy(helloed = true))
    else
      progressiveParts.flatMap {
        case None => sendWelcome *> state.update(s => s.copy(helloed = true))
        case Some((readStore, runtime)) =>
          (deps.reads.workspacesFor(actor), deps.reads.grantsFor(actor)).tupled.flatMap {
            case (workspaces, grants) =>
              for
                // The ACTUAL handshake workspace scope is passed through: revalidation
                // re-reads workspacesFor(actor) and revokes on ANY lost workspace.
                m2 <- M2Session.create(connId, actor, deps, readStore, runtime, forestId,
                  sessionExpiry, grants, workspaces,
                  emitM2Raw, dropQueued,
                  refuseAndClose(RefusalCode.BadRequest, CloseCodes.ProtocolError), terminate,
                  // M3-aware scope hook (M3-H-R2): a VERIFIED M2 scope change re-checks the
                  // negotiated M3 creation access promptly (Plant-grant-only loss is invisible
                  // to M2's lostRead/lostWorkspace purge). Inert without an M3 session.
                  Some(progressiveScopeHook),
                  // M4-J1 read-extension gate (wire/m4-contract.md §8.3, server/m4-reads.md
                  // §1): the additive read keys (`Watch.view`, `History.rich`, the injected
                  // sweep clock, the info-bearing records) are honored ONLY for a negotiated
                  // `m2:m3:m4:` hello — raw `m2:` / `m2:m3:` / M1 clients keep the frozen
                  // M2 behavior byte-identical regardless of their frame keys. The gate is
                  // the HELLO prefix itself (the negotiation); it is independent of the
                  // manage/explain algebras and NEVER a grant source.
                  m4ReadsEnabled = m4Requested)
                // M3 session ONLY for a negotiated `m2:m3:` client on a CreationStore stack;
                // construction is cheap (no IO beyond the Ref) and emits NOTHING by itself.
                m3 <- if !m3Requested then IO.pure(Option.empty[M3Session])
                      else deps.store match
                        case creation: CreationStore =>
                          M3Session.create(connId, actor, forestId, deps, creation,
                            emitM3Frame, sessionLiveGate, dropM3Queued,
                            // M3-H-R3: explicit Normal termination for a NEGOTIATED M3 session
                            // whose announced choices were lost (Plant-only loss): the idle
                            // browser folds immediately instead of keeping stale scoped data
                            // displayed. Negotiated M3 ONLY — no M1/M2 path changes.
                            terminate(CloseCodes.Normal),
                            terminate(CloseCodes.InternalError),
                            // M9 [DF-M9-LIVE-CREATE]: the gateway session revalidation is
                            // threaded into the M3 session's permit-held store path (plant
                            // sockets ONLY; `None` is the frozen composition everywhere else).
                            commandRevalidate)
                            .map(Some(_))
                        case _ => IO.pure(None)
                // M4 session ONLY for a negotiated `m2:m3:m4:` client on a stack implementing
                // BOTH M4 algebras (server/m4-contract.md §6): construction is cheap (no IO
                // beyond the Refs) and emits NOTHING by itself. The manage probes are the
                // EXACT authorized workspace SET (ForestReads.manageWorkspacesFor, fail-closed
                // empty-set default) and the PER-TARGET post-store re-authorization
                // (ForestReads.manageTargetsAuthorized, fail-closed false default); the Read
                // set for `m4.myClaims` is the existing workspacesFor rule (Read membership).
                // A recheck-detected Manage-axis loss terminates with the SAME normal-close
                // code M3 uses (R3): the browser folds/reconnects and refreshes caps. The
                // injected switches are the ONLY enable path (absent = disabled, fail-closed).
                m4 <- if !m4Requested then IO.pure(Option.empty[M4Session])
                      else (deps.store, deps.store) match
                        case (mg: darkforest.core.ManagementStore,
                              es: darkforest.core.management.ExplanationStore) =>
                          M4Session.create(connId, actor, forestId, deps.dbPermits, mg, es,
                            emitM4Frame, sessionLiveGate, dropM4Queued,
                            deps.reads.manageWorkspacesFor(actor),
                            ids => deps.reads.manageTargetsAuthorized(actor, ids),
                            deps.reads.workspacesFor(actor).map(_.toSet),
                            if deps.config.m4ManageEnabled then ManageConfig.Synthetic
                            else ManageConfig.Disabled,
                            if deps.config.m4ExplainEnabled then ExplanationConfig.Synthetic
                            else ExplanationConfig.Disabled,
                            terminate(CloseCodes.InternalError),
                            terminate(CloseCodes.Normal))
                            .map(Some(_))
                        case _ => IO.pure(None)
                _ <- emit(ServerFrame.Welcome(actor.value, workspaces, WsSession.LayoutName, grants))
                _ <- m2.emitSupported
                // Register the M2 session AND the owed gauge EXACTLY ONCE, in ONE
                // uncancelable transition gated on `!closed`, BEFORE any worker starts: a
                // concurrent terminate flips `closed` first, and a REJECTED registration
                // starts NO poller and emits NO gauge. Registering BEFORE startPoller also
                // means a concurrent terminate sees `m2.isDefined` and runs the session
                // close transition (shuttingDown) — so the poller's liveness takeWhile ends
                // and finalizeWorkers still reaches its handle: no worker escapes.
                // The M3 session rides the SAME registration transition (once-only, gated on
                // `!closed`): a rejected registration starts NO poller and emits NO choices.
                registered <- IO.uncancelable { _ =>
                  state.modify { st =>
                    if st.closed then (st, false)
                    else (st.copy(helloed = true, m2 = Some(m2), m3 = m3, m4 = m4), true)
                  }.flatMap {
                    case true  => IO(M2Metrics.connectionStarted()).as(true)
                    case false => IO.unit.as(false)
                  }
                }
                // Frame order (contract §1, m4-contract.md §3): welcome, m2.supported, the
                // single m3.choices, THEN the single m4.capabilities — each emitted only for a
                // REGISTERED negotiated session.
                _ <- if !registered then IO.unit
                     else m2.startPoller *> m3.traverse_(_.emitChoices) *> m4.traverse_(_.emitCapabilities)
              yield ()
          }.handleErrorWith { err =>
            logError("welcome", err) *> terminate(CloseCodes.InternalError)
          }
      }

  /** M2 capability gate: a ForestReadStore stack with a running journal watcher. */
  private def progressiveCapable: Boolean = progressivePartsCached

  private def progressivePartsCached: Boolean =
    deps.store.isInstanceOf[ForestReadStore] && deps.m2Runtime.get.isDefined

  private def progressiveParts: IO[Option[(ForestReadStore, M2Runtime)]] =
    IO(deps.store match
      case readStore: ForestReadStore => deps.m2Runtime.get.map((readStore, _))
      case _                          => None)

  /**
   * M2 outbound (raw): buffer PRE-ENCODED text tagged with its exact slot. The caller
   * ([[M2Session]]) reserved the actual encoded UTF-8 credit BEFORE calling this
   * (reserve-before-enqueue); `false` = buffer full ⇒ the caller releases credit and cuts
   * the stalled reader. Returns nothing — the byte count is the caller's reservation.
   */
  private def emitM2Raw(text: String, tag: Option[SlotTag], bytes: Int): IO[Boolean] =
    outbound.offer(OutboundItem(tag, Some(WebSocketFrame.Text(text)), bytes))

  /** Generation-safe drop of queued content for one exact slot (supersede/unwatch/purge).
   *  The RESERVED M3 tag is routed through [[purgeM3Scoped]] instead: a revocation must set
   *  the M3 revoked flag AND drop the queued scoped frames, serialized against M3 emission
   *  (server/m3-session.md §4) — not merely remove buffered items. */
  private def dropQueued(slotTag: SlotTag): IO[Unit] =
    if slotTag == M3Session.QueuedTag then purgeM3Scoped
    else if slotTag == M4Session.QueuedTag then purgeM4Scoped
    else
      outbound.drop(tag => tag.subId == slotTag.subId && tag.generation == slotTag.generation)
        .flatMap(n => IO(M2Metrics.supersededDropped(n)))

  /**
   * M3 scoped-state purge (revocation routing, server/m3-session.md §4): the M3 session sets
   * its revoked flag and drops the queued scoped frames THROUGH its own gate (serialized
   * against emission — no stale re-add). R6: this is the M2 lostRead/lostWorkspace routing —
   * `onM2Purge` takes M2 precedence (it cancels any M3 pending post-probe close; the
   * Read-revocation reset slots/delivery stay frozen). Without an M3 session (raw `m2:`/M1
   * clients) the plain tag drop is inert. M1/M2 slot handling is untouched.
   */
  private def purgeM3Scoped: IO[Unit] =
    state.get.flatMap { st =>
      st.m3 match
        case Some(m3) => m3.onM2Purge
        case None     => dropM3Queued
    }

  /**
   * M4 scoped-state purge (revocation routing, server/m4-contract.md §6): the M4 session
   * sets its revoked flag and drops the queued scoped frames THROUGH its own gate
   * (serialized against emission — no stale re-add). This is the M2 lostRead/lostWorkspace
   * routing — M2 purge TAKES PRECEDENCE (frozen Read-revocation reset semantics). Without an
   * M4 session (raw `m2:`/`m2:m3:`/M1 clients) the plain tag drop is inert. M1/M2/M3 slot
   * handling is untouched.
   */
  private def purgeM4Scoped: IO[Unit] =
    state.get.flatMap { st =>
      st.m4 match
        case Some(m4) => m4.onM2Purge
        case None     => dropM4Queued
    }

  /**
   * Combined M3/M4 scope hook, routed from [[M2Session]]'s VERIFIED scope check: the M3
   * semantics are UNCHANGED ([[M3Session.onScopeVerified]] decides from in-memory flags
   * alone — zero database work on an unchanged unmarked scope). The M4 addition
   * ([[M4Session.recheckManageAccess]]) re-checks the ANNOUNCED manage grant on EVERY
   * verified check that did NOT purge: a Manage-grant-ONLY loss is invisible to M2's
   * lostRead/lostWorkspace purge AND to M2's Read/Claim/Plant grant vocabulary (Manage is
   * NOT in it), so this bounded probe (one indexed same-workspace Read+Manage SQL query per
   * verified check per negotiated M4 socket; INERT when Manage was never announced granted)
   * is the ONLY detection point. Runs under M2's authGate by design: the M4 purge gate takes
   * NO authGate, so no lock ordering can deadlock against termination.
   */
  private def progressiveScopeHook: Boolean => IO[Unit] =
    changed => state.get.flatMap { st =>
      st.m3.traverse_(m => m.onScopeVerified(changed)) *>
         st.m4.traverse_(m => m.recheckManageAccess)
    }

  /**
   * Drop every queued M3 frame (reserved tag — a client can never forge it, so no M1/M2 slot
   * can collide). Called on termination here, and — through [[purgeM3Scoped]] — as the M3
   * session's `dropScopedQueued` hook on grant/session revocation ([[M2Session]]'s
   * `accessRevokedPurge` routes the reserved tag here; server/m3-session.md §4). Idempotent:
   * dropping an already-empty tag is inert.
   */
  private def dropM3Queued: IO[Unit] =
    outbound.drop(_.subId == M3Session.QueuedTag.subId).void

  /**
   * Drop every queued M4 frame (reserved `\u0000m4` tag — a client can never forge it, so no
   * M1/M2/M3 slot can collide). Called on termination here, and — through [[purgeM4Scoped]]
   * — as the M4 session's `dropScopedQueued` hook on grant/session revocation
   * ([[M2Session]]'s `accessRevokedPurge` routes the reserved tag here; server/m4-contract.md
   * §6). Idempotent: dropping an already-empty tag is inert.
   */
  private def dropM4Queued: IO[Unit] =
    outbound.drop(_.subId == M4Session.QueuedTag.subId).void

  /**
   * M3 outbound (raw, server/m3-session.md §4): strict [[M3Codec]] encode, tagged with the
   * reserved M3 slot tag (revocation/termination purge) and counted against the socket bound
   * like every other frame. M3 frames are small control-class frames: they reserve NO M2
   * credit ledger entry (the depth-bounded buffer is their bound — same class as the M1
   * fallback and M2 control frames); the command reserve is untouched.
   */
  private def emitM3Frame(frame: M3ServerFrame): IO[Unit] =
    val encoded = M3Codec.encodeServer(frame)
    val text = WebSocketFrame.Text(encoded)
    val bytes = encoded.getBytes(StandardCharsets.UTF_8).length
    IO(M2Metrics.recordBytes(bytes.toLong)) *>
      outbound.offer(OutboundItem(Some(M3Session.QueuedTag), Some(text), bytes)).flatMap {
      case true => IO.unit
      case false =>
        // Outbound buffer full: a stalled reader is disconnected; unsettled creations
        // recover via `m3.status` on reconnect — never a blind mutation replay.
        logClose("outboundFull") *> terminate(CloseCodes.PolicyViolation)
    }

  /**
   * M4 outbound (raw, server/m4-contract.md §6): strict [[M4Codec]] encode, tagged with the
   * reserved M4 slot tag (revocation/termination purge) and counted against the socket bound
   * like every other frame. M4 frames are small control-class frames: they reserve NO M2
   * credit ledger entry (the depth-bounded buffer is their bound — same class as the M1
   * fallback, M2 control frames and M3 frames); the command reserve is untouched.
   */
  private def emitM4Frame(frame: M4ServerFrame): IO[Unit] =
    val encoded = M4Codec.encodeServer(frame)
    val text = WebSocketFrame.Text(encoded)
    val bytes = encoded.getBytes(StandardCharsets.UTF_8).length
    IO(M2Metrics.recordBytes(bytes.toLong)) *>
       outbound.offer(OutboundItem(Some(M4Session.QueuedTag), Some(text), bytes)).flatMap {
      case true => IO.unit
      case false =>
        // Outbound buffer full: a stalled reader is disconnected; unsettled management
        // commands recover via `m4.manageStatus` on reconnect — never a blind mutation replay.
        logClose("outboundFull") *> terminate(CloseCodes.PolicyViolation)
    }

  /** The send stream's next frame (None ends the stream; superseded items are skipped). */
  def takeOutbound: IO[Option[WebSocketFrame]] = outbound.take

  /**
   * Bounded server-level RFC6455 IDLE keepalive: ONE real Ping per interval for as long as
   * the socket lives. TRANSPORT keepalive ONLY — it keeps an idle-but-healthy WebSocket
   * below the transport idle expiry (http4s Ember applies its OWN idleTimeout to WebSocket
   * connections independently of any application timer; see ServerConfig.m2WsKeepAliveMs).
   * It reserves NO credit, carries NO application payload, and NEVER resets the stall
   * deadline (a no-ACK reader is still disconnected by the stall watchdog). Offered
   * through the SAME depth-bounded outbound buffer and NEVER forced, so the queue bound is
   * respected: when the buffer is full there is active traffic anyway, so a skipped Ping is
   * harmless. Cancelled with the send stream (the end-of-stream sentinel ends it). The
   * client answers a real Ping with a real Pong (RFC6455) — itself inbound activity.
   */
  def keepAliveStream(interval: FiniteDuration): Stream[IO, Nothing] =
    Stream.awakeEvery[IO](interval)
      .evalMap(_ => offerKeepAlivePing)
      .drain

  private def offerKeepAlivePing: IO[Unit] =
    state.get.flatMap { st =>
      if st.closed then IO.unit
      else
        outbound.offer(OutboundItem(None, Some(WebSocketFrame.Ping(ByteVector.empty)), 0),
          force = false).void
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
    // released before any socket write (rewrite plan §3). The LAZY liveness gate runs AFTER the
    // permit is held: a termination/expiry racing the permit never spends the author's DB and
    // never emits on a dead session (server/m3-session.md §3).
    deps.dbPermits.permit.use(_ => gatedSubmit(command)).attempt.flatMap {
      case Right(None) => IO.unit // dead/revoked after the permit: no effect, no frame
      case Right(Some(outcome)) =>
        emit(resultFrame(commandId, command.conversationId.value, outcome)) *>
          deps.changeSignal.update(_ + 1L) // wake every connection's poller immediately
      case Left(_: darkforest.core.CommandIdReuse) =>
        logRejection("commandIdReuse") *>
          emit(ServerFrame.Refuse(RefusalCode.BadRequest)) *> terminate(CloseCodes.ProtocolError)
      case Left(err) =>
        logError("submit", err) *> terminate(CloseCodes.InternalError)
    }

  /**
   * Permit-held effect gate: the local liveness gate, then (M9 plant sockets ONLY) the
   * gateway session revalidation — AFTER the permit wait and IMMEDIATELY before the effect.
   * A revoked/invalid session NEVER executes the command (no effect, no frame); the socket
   * is cut once (terminate takes NO permit — no deadlock; the OUTBOUND gate is a separate
   * M8 mechanism, untouched). ANY revalidation failure fails closed. The frozen `None`
   * path is byte-identical to the historical liveness-gated blocking submit.
   */
  private def gatedSubmit(command: Command): IO[Option[CommandOutcome]] =
    sessionLiveGate.flatMap {
      case false => IO.pure(None)
      case true =>
        commandRevalidate match
          case None => IO.blocking(deps.store.submit(command)).map(Some(_))
          case Some(revalidate) =>
            revalidate.attempt.map(_.getOrElse(false)).flatMap {
              case false => terminate(CloseCodes.Normal).as(None)
              case true  => IO.blocking(deps.store.submit(command)).map(Some(_))
            }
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
      withLiveSession(IO.blocking(deps.store.receipt(actor, CommandId(commandId))))
    ).attempt.flatMap {
      case Left(err) => logError("receiptLookup", err) *> terminate(CloseCodes.InternalError)
      case Right(None) => IO.unit // closed/expired after the permit: no lookup, no frame
      case Right(Some(maybeReceipt)) =>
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
      withLiveSession(IO.blocking(deps.store.history(actor, ConversationId(nodeId), WsSession.HistoryLimit)))
    ).attempt.flatMap {
      case Left(err) => logError("history", err) *> terminate(CloseCodes.InternalError)
      case Right(None) => IO.unit // closed/expired after the permit: no read, no frame
      case Right(Some(maybeEvents)) =>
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
    IO(Console.err.println(s"[darkforest ws] conn=$connId actor=$logActor close=$reason"))

  private def logRejection(reason: String): IO[Unit] =
    IO(Console.err.println(s"[darkforest ws] conn=$connId actor=$logActor reject=$reason"))

  private def logError(where: String, err: Throwable): IO[Unit] =
    IO(Console.err.println(s"[darkforest ws] conn=$connId actor=$logActor $where failed: ${err.getClass.getSimpleName}"))

  /** M9 private-path logging discipline (plant mode ONLY): the session actor is NEVER
   *  rendered — no user data in logs on the M9 path; every other stack (M1–M4 synthetic,
   *  demo, private shadow/serve/readonly) keeps the frozen format byte-identical. */
  private def logActor: String =
    if deps.privateRuntime.exists(_.mode == PrivateMode.Plant) then "<redacted>" else actor.value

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
      bucket: TokenBucket,
      sessionExpiry: Option[Instant] = None,
      // M9 [DF-M9-LIVE-CREATE]: the gateway session revalidation is threaded ONLY into
      // plant-socket upgrades (ServerApp passes it there); EVERY other construction site
      // keeps the frozen `None` composition byte-identical.
      commandRevalidate: Option[IO[Boolean]] = None,
  ): IO[WsSession] =
    for
      outbound <- OutboundBuffer.create(WsLimits.OutboundQueueDepth)
      state <- Ref.of[IO, WsSessionState](WsSessionState(helloed = false, subs = Map.empty, closed = false, m2 = None, m3 = None, m4 = None))
      fragment <- Ref.of[IO, Option[(ByteArrayOutputStream, Long)]](None)
    yield new WsSession(connId, actor, deps, outbound, bucket, state, fragment, sessionExpiry,
      commandRevalidate)

object CloseCodes:
  val Normal: Int = 1000
  val ProtocolError: Int = 1002
  val PolicyViolation: Int = 1008
  val TooBig: Int = 1009
  val InternalError: Int = 1011
