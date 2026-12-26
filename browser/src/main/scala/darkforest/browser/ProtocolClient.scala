package darkforest.browser

import darkforest.wire.*
import darkforest.screen.RefusalCode
import scala.scalajs.js
import scala.scalajs.js.timers.{setTimeout, clearTimeout, SetTimeoutHandle}
import scala.util.Random

/**
 * The one WebSocket owner for the M1 screen (rewrite plan §4: "the browser owns the socket").
 *
 * Behavior pinned by the assignment:
 *  - reconnect with jittered backoff and fresh authorization (hello again, cookie-based);
 *  - never replay a mutation blindly: after reconnect the client issues `lookupReceipt`
 *    for every outstanding commandId;
 *  - inbound frames are decoded strictly by the wire codec; undecodable frames are
 *    reported, never trusted;
 *  - message sizes are bounded (contract §1).
 */
final class ProtocolClient(
    url: String,
    onFrame: ServerFrame => Unit,
    onStateChange: Model.ConnectionState => Unit,
    random: Random = Random(System.nanoTime()),
):
  private var socket: js.Dynamic = null
  private var reconnectAttempt = 0
  private var reconnectTimer: SetTimeoutHandle = null
  private var closedByUser = false
  private var fatalRefusal = false
  private var clientId = ""

  /** Refusals that a blind reconnect can never fix: the client fails closed and the
   *  UI points at a fresh sign-in (or a protocol-consistent reload) instead. */
  private def isFatalRefusal(code: RefusalCode): Boolean = code match
    case RefusalCode.ProtocolMismatch |
         RefusalCode.Unauthenticated |
         RefusalCode.ForbiddenWorkspace => true
    case RefusalCode.RateLimited | RefusalCode.BadRequest => false

  /** CommandIds the caller still awaits; supplied by the app so reconnect can look them up. */
  var outstandingCommandIds: () => List[String] = () => Nil

  /**
   * M5 ISOLATED DEMO (server/m5-demo.md §3.3): ephemeral `Sec-WebSocket-Protocol`
   * subprotocols offered at construction (the demo binding token channel). EMPTY (the
   * default) is the frozen behavior — the normal socket is constructed exactly as before
   * and the demo path is never touched. The demo token lives IN MEMORY ONLY (never any
   * storage/URL/log); it rides the dedicated demo WS upgrade and resolves the server
   * session actor server-side. Reconnects of the SAME socket re-offer the same list
   * (multi-use binding within its mandatory TTL).
   */
  var subprotocols: List[String] = Nil

  /**
   * M2 routing (browser/m2-contract.md §1): frames whose top-level `type`
   * starts with `m2.` are decoded by [[M2Codec]] and delivered here with
   * their ACTUAL UTF-8 byte length (ACK accounting — browser/m3-contract.md
   * §7.2: never `text.length`, so non-ASCII history payloads credit exactly
   * the bytes the server ledger charged). Everything else follows the
   * untouched M1 path. The M1/M2 codecs reject unknown types by design, so
   * routing MUST happen before the decode — never by trial decode. This
   * client remains the single socket owner: one stream per tab, all
   * families on it.
   */
  var m2FrameHandler: Option[(M2ServerFrame, Int) => Unit] = None

  /** M3 routing (browser/m3-contract.md §1): frames whose top-level `type`
   *  starts with `m3.` are decoded by [[M3Codec]]. Additive family on the
   *  SAME socket; unrouted m3 frames (no handler) are protocol violations. */
  var m3FrameHandler: Option[M3ServerFrame => Unit] = None

  /** M4 routing (wire/m4-contract.md §1): frames whose top-level `type`
   *  starts with `m4.` are decoded by [[M4Codec]] — routed BEFORE the M3/M2
   *  decodes (the family decoders reject `m4.*` by design, so the M4 scan
   *  must run first; it is string- and escape-aware and never misroutes a
   *  payload substring). Additive family on the SAME single socket.
   *
   *  SAFE RECEIVE HOLDER (M4-B4): until the job-UI owner wires the `m4.*`
   *  UI actions, the app installs a holder that receives the ONE
   *  `m4.capabilities` announcement per negotiated connection and safely
   *  ignores the remaining family frames (a routed-but-unconsumed frame is
   *  NEVER a protocol violation — only an UNROUTED `m4.*` frame is). */
  var m4FrameHandler: Option[M4ServerFrame => Unit] = None

  def connect(clientIdValue: String): Unit =
    clientId = clientIdValue
    closedByUser = false
    fatalRefusal = false // a fresh connect is a fresh authorization attempt
    openSocket()

  def disconnect(): Unit =
    closedByUser = true
    if reconnectTimer != null then clearTimeout(reconnectTimer)
    if socket != null then
      try socket.close() catch case _: Throwable => ()
      socket = null
    onStateChange(Model.ConnectionState.Disconnected)

  private def openSocket(): Unit =
    onStateChange(if reconnectAttempt == 0 then Model.ConnectionState.Connecting
                 else Model.ConnectionState.Reconnecting(reconnectAttempt))
    val ws = js.Dynamic.global.WebSocket
    // Explicit JS function types so the callbacks cross into the WebSocket as real
    // JS functions, never boxed Scala closures.
    val opened: js.Function1[js.Dynamic, Unit] = _ => onOpen()
    val message: js.Function1[js.Dynamic, Unit] = event => onMessage(event.data.toString)
    val error: js.Function1[js.Dynamic, Unit] = _ => ()
    val close: js.Function1[js.Dynamic, Unit] = _ => onClose()
    // The subprotocol list is EMPTY on the frozen path (byte-identical construction);
    // only the dedicated demo socket offers the ephemeral binding subprotocol.
    val protocolArg = js.Array(subprotocols.map(s => s: js.Any)*)
    socket = js.Dynamic.newInstance(ws)(url, protocolArg).asInstanceOf[js.Dynamic]
    socket.onopen = opened
    socket.onmessage = message
    socket.onerror = error
    socket.onclose = close

  private def onOpen(): Unit =
    reconnectAttempt = 0
    onStateChange(Model.ConnectionState.Connecting)
    // Fresh authorization on every (re)connect; the cookie carries the session.
    send(ClientFrame.Hello(clientId))
    // Look up unsettled commands instead of retrying them.
    for commandId <- outstandingCommandIds() do
      send(ClientFrame.LookupReceipt(commandId))

  private def onMessage(text: String): Unit =
    // ACK accounting measures ACTUAL UTF-8 bytes (browser/m3-contract.md
    // §7.2): the inbound cap and the per-frame credit use the same honest
    // measure — never `text.length` (non-ASCII history payloads included).
    val wireBytes = text.getBytes("UTF-8").length
    if wireBytes > Protocol.MaxInboundQueueBytes then
      onStateChange(Model.ConnectionState.Refused("rateLimited"))
      disconnect()
    else if M4Codec.routesToM4(text) then
      // M4 family FIRST (wire/m4-contract.md §1): exclusive top-level `m4.`
      // routing before the M3/M2 decodes; strict additive decode, and an
      // undecodable frame is a violation.
      m4FrameHandler match
        case Some(handler) =>
          M4Codec.decodeServer(text) match
            case Right(frame) => handler(frame)
            case Left(_) =>
              onStateChange(Model.ConnectionState.Refused("badRequest"))
        case None =>
          // M4 family not wired: an unexpected m4 frame is a protocol
          // violation, not data to guess at.
          onStateChange(Model.ConnectionState.Refused("badRequest"))
    else if M3Codec.routesToM3(text) then
      // M3 family: strict additive decode; undecodable frames are violations.
      m3FrameHandler match
        case Some(handler) =>
          M3Codec.decodeServer(text) match
            case Right(frame) => handler(frame)
            case Left(_) =>
              onStateChange(Model.ConnectionState.Refused("badRequest"))
        case None =>
          // M3 family not wired: an unexpected m3 frame is a protocol
          // violation, not data to guess at.
          onStateChange(Model.ConnectionState.Refused("badRequest"))
    else if M2Codec.routesToM2(text) then
      // M2 family: strict additive decode; undecodable frames are violations.
      m2FrameHandler match
        case Some(handler) =>
          M2Codec.decodeServer(text) match
            case Right(frame) => handler(frame, wireBytes)
            case Left(_) =>
              onStateChange(Model.ConnectionState.Refused("badRequest"))
        case None =>
          // Progressive family not wired (M1-only mount): an unexpected m2
          // frame is a protocol violation, not data to guess at.
          onStateChange(Model.ConnectionState.Refused("badRequest"))
    else
      WireCodec.decodeServer(text) match
        case Right(frame) =>
          frame match
            case ServerFrame.Refuse(code) if isFatalRefusal(code) => fatalRefusal = true
            case _ => ()
          onFrame(frame)
        case Left(error) =>
          // An undecodable frame is a protocol violation, not data to guess at.
          onStateChange(Model.ConnectionState.Refused("badRequest"))

  private def onClose(): Unit =
    socket = null
    if closedByUser then onStateChange(Model.ConnectionState.Disconnected)
    else if fatalRefusal then
      // Fail closed: reconnecting with the same credentials/protocol would fail the
      // same way. The UI offers the fresh-cookie login path instead.
      onStateChange(Model.ConnectionState.Disconnected)
    else scheduleReconnect()

  private def scheduleReconnect(): Unit =
    reconnectAttempt += 1
    onStateChange(Model.ConnectionState.Reconnecting(reconnectAttempt))
    // Jittered exponential backoff, bounded at 15s (rewrite plan §4).
    val base = math.min(1000.0 * math.pow(2, math.min(reconnectAttempt - 1, 4)), 15000.0)
    val jitter = random.nextDouble() * base * 0.3
    reconnectTimer = setTimeout(base + jitter) { openSocket() }

  /** A frame may ride the socket ONLY while it is non-null AND in
   *  `WebSocket.OPEN` (readyState 1). A `null` socket, a still-CONNECTING one,
   *  a CLOSING/CLOSED one, or the HMR proxy's transitional state must NEVER
   *  receive a send — the real `WebSocket.send` throws `InvalidStateError`
   *  off-OPEN. This is the single send gate for all three families. */
  private def canSend: Boolean =
    socket != null && socket.readyState.asInstanceOf[Int] == 1

  def send(frame: ClientFrame): Unit =
    if !canSend then ()
    else
      val text = WireCodec.encodeClient(frame)
      if text.getBytes("UTF-8").length <= Protocol.MaxClientMessageBytes then
        socket.send(text)

  /** M2 family send (browser/m2-contract.md §1): same socket, same size cap,
   *  additive codec, same OPEN-only send gate. The M1 send path above is
   *  otherwise untouched. */
  def sendM2(frame: M2ClientFrame): Unit =
    if !canSend then ()
    else
      val text = M2Codec.encodeClient(frame)
      if text.getBytes("UTF-8").length <= Protocol.MaxClientMessageBytes then
        socket.send(text)

  /** M3 family send (browser/m3-contract.md §1): same socket, same size cap,
   *  additive codec, same OPEN-only send gate (M3-G-R2: a non-OPEN socket is
   *  never sent to). The M1/M2 send paths above are otherwise untouched. */
  def sendM3(frame: M3ClientFrame): Unit =
    if !canSend then ()
    else
      val text = M3Codec.encodeClient(frame)
      if text.getBytes("UTF-8").length <= Protocol.MaxClientMessageBytes then
        socket.send(text)

  /** M4 family send (wire/m4-contract.md §1): same single socket, same size
   *  cap, additive codec, same OPEN-only send gate. Reserved for the M4
   *  management/explanation actions the job-UI owner wires; the M1/M2/M3
   *  send paths above are otherwise untouched. */
  def sendM4(frame: M4ClientFrame): Unit =
    if !canSend then ()
    else
      val text = M4Codec.encodeClient(frame)
      if text.getBytes("UTF-8").length <= Protocol.MaxClientMessageBytes then
        socket.send(text)