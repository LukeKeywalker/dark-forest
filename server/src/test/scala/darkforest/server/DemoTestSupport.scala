package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import fs2.concurrent.SignallingRef

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse => JHttpResponse, WebSocket}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{ArrayBlockingQueue, BlockingQueue, TimeUnit}
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*

/**
 * M5 ISOLATED DEMO test harness (server/m5-demo.md §5) — worker L1. Isolated,
 * loopback, synthetic only: boots the REAL Ember app over the injected in-memory
 * TestForest/SessionStore WITH the demo binding registry wired, plus a JDK-only
 * WebSocket client that can offer the ephemeral `Sec-WebSocket-Protocol` binding
 * channel. All waits are bounded; no test may hang. Nothing here is production logic.
 */
object DemoTestSupport:

  import ServerTestSupport.TestTimeout

  val ShortTimeout: FiniteDuration = FiniteDuration(5, "seconds")

  /** A loopback config with the demo mode EXPLICITLY enabled (the absent default stays
   *  the disabled fail-closed state, covered by DemoConfigSpec/DemoRoutesSpec). */
  def demoConfig(
      sessionTtlSeconds: Long = 3600,
      assetRoot: Option[java.nio.file.Path] = None,
  ): ServerConfig =
    ServerTestSupport.testConfig(
      assetRoot = assetRoot,
      sessionTtlSeconds = sessionTtlSeconds,
    ).copy(demoModeEnabled = true)

  /** A reserved loopback port (for the private-authority Host-match test). */
  def freePort(): Int =
    val socket = new java.net.ServerSocket(0)
    try socket.getLocalPort finally socket.close()

  final case class DemoServer(
      port: Int,
      deps: ServerDeps,
      forest: TestForest,
      sessions: SessionStore,
      hub: Hub,
      registry: DemoBindingRegistry,
      httpClient: HttpClient,
  ):
    def baseUri: String = s"http://127.0.0.1:$port"

  /**
   * Boot the real app with the demo registry wired. The registry is INJECTED (the test
   * can pre-build bindings, inject a short TTL, or inspect issuance); the server is torn
   * down (sockets closed, Ember stopped, client terminated) when `use` returns.
   */
  def withDemoServer[A](
      config: ServerConfig = demoConfig(),
      registry: DemoBindingRegistry = new DemoBindingRegistry(),
      // L3: `false` wires NO registry (demoBindings = None) even with demo mode enabled —
      // the gate is config AND registry, so every demo path must 404 (drained) with no
      // fallback. Used by the registry-absent route test.
      wireRegistry: Boolean = true,
      forest: TestForest = new TestForest(),
      sessions: SessionStore = new InMemorySessionStore(),
      privateRuntime: Option[PrivateRuntime] = None,
  )(use: DemoServer => A): A =
    (for
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](config.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      deps = ServerDeps(forest, forest, sessions, config, dbPermits, changeSignal, ready,
        hub, peerBuckets,
        privateRuntime = privateRuntime,
        demoBindings = if wireRegistry then Some(registry) else None)
      port <- ServerApp.start(deps, hub)
      httpClient <- Resource.make(IO.blocking(HttpClient.newHttpClient()))(client =>
        IO.blocking {
          client.shutdown()
          if !client.awaitTermination(Duration.ofSeconds(5)) then client.shutdownNow()
          ()
      })
    yield DemoServer(port, deps, forest, sessions, hub, registry, httpClient))
      .use(started => IO.blocking(use(started)))
      .unsafeRunSync()

  // ------------------------------------------------------------------ HTTP helpers
  // (ServerTestSupport's helpers are reused where they fit; the demo exchange needs a
  //  plain POST with an EXPLICIT Origin, so a small local helper keeps it obvious.)

  final case class DemoHttpResponse(
      status: Int,
      body: String,
      setCookies: List[String],
      /** Lower-cased response header name -> values (L2: no-store/nosniff assertions). */
      headers: Map[String, List[String]],
  )

  def demoPost(
      server: DemoServer,
      path: String,
      body: String,
      origin: Option[String] = None,
      contentType: Option[String] = Some("application/json"),
      headers: Map[String, String] = Map.empty,
  ): DemoHttpResponse =
    val builder = HttpRequest
      .newBuilder(URI.create(server.baseUri + path))
      .timeout(Duration.ofSeconds(5))
    contentType.foreach(ct => builder.header("Content-Type", ct))
    origin.foreach(o => builder.header("Origin", o))
    headers.foreach { case (k, v) => builder.header(k, v) }
    builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
    val response = server.httpClient.send(builder.build(), JHttpResponse.BodyHandlers.ofString())
    DemoHttpResponse(
      status = response.statusCode(),
      body = response.body(),
      setCookies = response.headers().allValues("set-cookie").asScala.toList,
      headers = headerMap(response),
    )

  def demoGet(server: DemoServer, path: String, headers: Map[String, String] = Map.empty): DemoHttpResponse =
    val builder = HttpRequest
      .newBuilder(URI.create(server.baseUri + path))
      .timeout(Duration.ofSeconds(5))
    headers.foreach { case (k, v) => builder.header(k, v) }
    builder.GET()
    val response = server.httpClient.send(builder.build(), JHttpResponse.BodyHandlers.ofString())
    DemoHttpResponse(
      status = response.statusCode(),
      body = response.body(),
      setCookies = response.headers().allValues("set-cookie").asScala.toList,
      headers = headerMap(response),
    )

  private def headerMap(response: JHttpResponse[String]): Map[String, List[String]] =
    response.headers().map().asScala.iterator
      .map { case (k, v) => k.toLowerCase -> v.asScala.toList }
      .toMap

  /** The default same-origin Origin for the loopback test server. */
  def sameOrigin(server: DemoServer): String = s"http://127.0.0.1:${server.port}"

  /** Issue a FROZEN normal test-session cookie (the demo path must ignore it). */
  def testSessionCookie(server: DemoServer, actor: String): Option[String] =
    val response = demoPost(server, "/dark-forest/test-session", s"""{"actor":"$actor"}""")
    // SANITIZED failure: status code + the allowlist actor only — the response body
    // is NEVER echoed.
    require(response.status == 200,
      s"test-session $actor failed: status ${response.status}")
    response.setCookies.collectFirst {
      case cookie if cookie.startsWith("df_session=") =>
        cookie.drop("df_session=".length).takeWhile(_ != ';')
    }

  /** Exchange an account choice over the REAL HTTP surface; returns the binding token. */
  def exchangeBinding(server: DemoServer, account: String): String =
    val response = demoPost(server, "/dark-forest/demo/session",
      s"""{"account":"$account"}""", origin = Some(sameOrigin(server)))
    // SANITIZED failure: status code + the allowlist choice only — the response body
    // (and any raw value in it) is NEVER echoed.
    require(response.status == 200, s"demo exchange $account failed: status ${response.status}")
    val token = ujson.read(response.body)("binding").str
    require(DemoBinding.parseSubprotocol(token).isDefined, "malformed demo binding: grammar")
    token

  // ------------------------------------------------------------------ demo WebSocket client

  private object WsCloseSentinel

  /**
   * Minimal synchronous WebSocket client over `java.net.http.WebSocket` with the
   * OPTIONAL ephemeral `Sec-WebSocket-Protocol` channel (the demo binding). Frames are
   * collected into a bounded queue; `awaitFrame` never blocks longer than its timeout.
   */
  final class DemoWsClient private (
      val ws: WebSocket,
      frames: BlockingQueue[Any],
      val received: ListBuffer[String],
  ):
    def sendClient(frame: darkforest.wire.ClientFrame): Unit =
      ws.sendText(darkforest.wire.WireCodec.encodeClient(frame), true)

    /** Next decoded server frame, or None on close/timeout. */
    def awaitFrame(timeout: FiniteDuration = TestTimeout): Option[darkforest.wire.ServerFrame] =
      val raw = frames.poll(timeout.toMillis, TimeUnit.MILLISECONDS)
      raw match
        case WsCloseSentinel => None
        case text: String =>
          received.synchronized { received += text }
          darkforest.wire.WireCodec.decodeServer(text) match
            case Right(frame) => Some(frame)
            case Left(_) => Some(darkforest.wire.ServerFrame.Refuse(darkforest.screen.RefusalCode.BadRequest))
        case _ => None

    def awaitFrameWhere(
        predicate: darkforest.wire.ServerFrame => Boolean,
        timeout: FiniteDuration = TestTimeout,
    ): Option[darkforest.wire.ServerFrame] =
      val deadline = System.nanoTime() + timeout.toNanos
      var result: Option[darkforest.wire.ServerFrame] = None
      while result.isEmpty && System.nanoTime() < deadline do
        val remainingMs = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
        awaitFrame(FiniteDuration(remainingMs, scala.concurrent.duration.MILLISECONDS)).foreach { frame =>
          if predicate(frame) then result = Some(frame)
        }
      result

    def close(): Unit =
      try ws.sendClose(WebSocket.NORMAL_CLOSURE, "test done") catch case _: Throwable => ()

  object DemoWsClient:

    /**
     * Connect to the DEDICATED demo WS path. `subprotocols` rides the ephemeral
     * `Sec-WebSocket-Protocol` channel; `cookie` optionally carries a `df_session`
     * cookie that the demo path MUST ignore (no cookie fallback). `origin` is
     * three-state: ABSENT = the default same-origin; `Some(None)` = EXPLICITLY no Origin
     * header; `Some(Some(o))` = the given Origin. A non-101 handshake (missing/foreign
     * origin, unknown/malformed binding) is a LEFT.
     */
    def connect(
        server: DemoServer,
        subprotocols: List[String],
        origin: Option[Option[String]] = None,
        cookie: Option[String] = None,
        path: String = "/dark-forest/demo/stream",
    ): Either[Throwable, DemoWsClient] =
      val queue = new ArrayBlockingQueue[Any](256)
      val received = ListBuffer.empty[String]
      val listener = new WebSocket.Listener:
        private val builder = new StringBuilder
        override def onOpen(ws: WebSocket): Unit =
          ws.request(1)
          ()
        override def onText(ws: WebSocket, data: CharSequence, last: Boolean): java.util.concurrent.CompletionStage[_] =
          builder.synchronized {
            builder.append(data)
            if last then
              queue.put(builder.toString)
              builder.setLength(0)
          }
          ws.request(1)
          null
        override def onBinary(ws: WebSocket, data: java.nio.ByteBuffer, last: Boolean): java.util.concurrent.CompletionStage[_] =
          ws.request(1)
          null
        override def onClose(ws: WebSocket, status: Int, reason: String): java.util.concurrent.CompletionStage[_] =
          queue.put(WsCloseSentinel)
          ws.request(1)
          null
        override def onError(ws: WebSocket, error: Throwable): Unit =
          queue.put(WsCloseSentinel)
          ()
      val wsUri = URI.create(server.baseUri.replaceFirst("^http", "ws") + path)
      val b = HttpClient.newHttpClient().newWebSocketBuilder()
      origin.getOrElse(Some(sameOrigin(server))).foreach(o => b.header("Origin", o))
      cookie.foreach(c => b.header("Cookie", s"df_session=$c"))
      if subprotocols.nonEmpty then
        // java.net.http's WebSocket.Builder exposes `subprotocols(String, String...)`:
        // the FIRST argument is the protocol value; the varargs carry any further ones.
        b.subprotocols(subprotocols.head, subprotocols.tail*)
      val ws =
        try Right(b.buildAsync(wsUri, listener).get(5, TimeUnit.SECONDS))
        catch
          case error: Throwable => Left(error)
      ws.map(client => new DemoWsClient(client, queue, received))

    /** Hello with the M2 capability prefix (the demo socket is the frozen protocol). */
    def hello(clientId: String = "m2:demo-test"): darkforest.wire.ClientFrame =
      darkforest.wire.ClientFrame.Hello(clientId)
