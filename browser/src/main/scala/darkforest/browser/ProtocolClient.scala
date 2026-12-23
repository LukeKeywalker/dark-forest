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
    socket = js.Dynamic.newInstance(ws)(url, js.Array()).asInstanceOf[js.Dynamic]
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
    if text.length > Protocol.MaxInboundQueueBytes then
      onStateChange(Model.ConnectionState.Refused("rateLimited"))
      disconnect()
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

  def send(frame: ClientFrame): Unit =
    if socket == null then ()
    else
      val text = WireCodec.encodeClient(frame)
      if text.getBytes("UTF-8").length <= Protocol.MaxClientMessageBytes then
        socket.send(text)