package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.effect.syntax.all.*
import cats.syntax.all.*
import fs2.concurrent.SignallingRef

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse => JHttpResponse, WebSocket}
import java.nio.charset.StandardCharsets
import java.time.Duration
import scala.collection.mutable.ListBuffer
import java.util.concurrent.{ArrayBlockingQueue, BlockingQueue, TimeUnit}
import scala.concurrent.duration.{FiniteDuration, MILLISECONDS}
import scala.jdk.CollectionConverters.*

/**
 * Test harness for the M1 server (server/contract.md §8/§9): real Ember app on a loopback
 * random port, injected in-memory store/sessions, JDK-only HTTP and WebSocket clients.
 *
 * Nothing here is production logic: the seams are dependency injection ([[ServerDeps]]) and
 * the test-only `TestForest` hooks. All waits are bounded; no test may hang.
 */
object ServerTestSupport:

  val TestTimeout: FiniteDuration = FiniteDuration(10, "seconds")
  private val ShortTimeout: FiniteDuration = FiniteDuration(5, "seconds")

  def runIO[A](io: IO[A]): A = io.unsafeRunSync()
  def runIOTimeout[A](io: IO[A]): A = io.timeout(TestTimeout).unsafeRunSync()

  // ------------------------------------------------------------------ config

  def testConfig(
      assetRoot: Option[java.nio.file.Path] = None,
      ingestToken: Option[String] = Some("synthetic-ingest-token"),
      windowPollMs: Long = 50,
      sessionTtlSeconds: Long = 3600,
  ): ServerConfig =
    ServerConfig(
      bindHost = "127.0.0.1",
      port = 0, // OS-assigned loopback port
      pgUrl = "jdbc:postgresql://127.0.0.1:1/unused-by-tests", // fakes injected; never connected
      pgUser = "",
      pgPassword = "",
      assetRoot = assetRoot,
      sessionTtlSeconds = sessionTtlSeconds,
      dbConcurrency = 4,
      windowPollMs = windowPollMs,
      ingestToken = ingestToken,
      allowedHosts = Set.empty,
      forestId = "main",
    )

  // ------------------------------------------------------------------ server lifecycle

  final case class StartedServer(
      port: Int,
      deps: ServerDeps,
      forest: TestForest,
      sessions: SessionStore,
      hub: Hub,
      httpClient: HttpClient,
  ):
    def baseUri: String = s"http://127.0.0.1:$port"

  /**
   * Boot the real app inside a scope; the server is torn down (sockets closed, Ember stopped)
   * when `use` returns. Pass the same `TestForest`/`SessionStore` across two boots to model an
   * app restart with persistence, or fresh ones to model a cold start.
   */
  def withServer[A](
      config: ServerConfig,
      forest: TestForest = new TestForest(),
      sessions: SessionStore = new InMemorySessionStore(),
  )(use: StartedServer => A): A =
    (for
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](config.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      deps = ServerDeps(forest, forest, sessions, config, dbPermits, changeSignal, ready, hub, peerBuckets)
      port <- ServerApp.start(deps, hub)
      httpClient <- httpClientResource // after ServerApp.start ⇒ released BEFORE Ember
    yield StartedServer(port, deps, forest, sessions, hub, httpClient))
      // IO.blocking: the test body blocks (queue polls, sleeps, nested unsafeRunSync);
      // it must NOT occupy compute-pool threads the server's fibers need to make
      // progress, or the suite can deadlock. Resource lifetime is bounded by `.use`
      // (hub shutdownAll, Ember shutdown timeout).
      .use(started => IO.blocking(use(started)))
      .unsafeRunSync()

  // ------------------------------------------------------------------ HTTP client

  final case class TestHttpResponse(status: Int, body: String, setCookies: List[String])

  // Bounded graceful-shutdown wait for the PER-SERVER HTTP client. NEW bound — does NOT
  // shorten any existing grace (Ember ShutdownTimeout 5s, request .timeout(Duration.ofSeconds(5)),
  // TestTimeout 10s are all untouched).
  private val ClientTeardownBoundSeconds: Long = 5L

  /**
   * ONE dedicated Java 21 HttpClient per started server (java.net.http.HttpClient is
   * AutoCloseable since JDK 21: shutdown() / awaitTermination(Duration) / isTerminated() /
   * shutdownNow() / close()). Acquired via Resource AFTER ServerApp.start — so its finalizer
   * runs BEFORE the Ember server resource releases — and released with a bounded graceful
   * shutdown + awaitTermination on IO.blocking, EVEN when the test body failed (Resource
   * finalization always runs; a finalizer error is attached as suppressed and never masks the
   * primary failure). On a graceful timeout we signal shutdownNow for THIS dedicated plain-HTTP
   * client only, confirm the final bounded termination, and FAIL VISIBLY (no masking). Reused by
   * every plain-HTTP helper for THAT server only. WS clients/transport are NOT touched.
   */
  private def httpClientResource: Resource[IO, HttpClient] =
    Resource.make(IO.blocking(HttpClient.newHttpClient())) { client =>
      IO.blocking {
        client.shutdown()
        if !client.awaitTermination(Duration.ofSeconds(ClientTeardownBoundSeconds)) then
          client.shutdownNow()
          val terminated = client.awaitTermination(Duration.ofSeconds(ClientTeardownBoundSeconds))
          throw new IllegalStateException(
            "per-server HTTP client graceful shutdown timed out; shutdownNow signalled for this " +
              s"client only; final bounded termination confirmed=$terminated — failing visibly (no masking)")
      }
    }

  def httpGet(server: StartedServer, path: String, headers: Map[String, String] = Map.empty): TestHttpResponse =
    send(server, "GET", path, body = None, contentType = None, headers)

  def httpPost(
      server: StartedServer,
      path: String,
      body: String,
      contentType: Option[String] = Some("application/json"),
      headers: Map[String, String] = Map.empty,
  ): TestHttpResponse =
    send(server, "POST", path, body = Some(body), contentType, headers)

  private def send(
      server: StartedServer,
      method: String,
      path: String,
      body: Option[String],
      contentType: Option[String],
      headers: Map[String, String],
  ): TestHttpResponse =
    val builder = HttpRequest
      .newBuilder(URI.create(server.baseUri + path))
      .timeout(Duration.ofSeconds(5))
    contentType.foreach(ct => builder.header("Content-Type", ct))
    headers.foreach { case (k, v) => builder.header(k, v) }
    body match
      case Some(text) => builder.POST(HttpRequest.BodyPublishers.ofString(text, StandardCharsets.UTF_8))
      case None => builder.GET()
    val response = server.httpClient.send(builder.build(), JHttpResponse.BodyHandlers.ofString())
    TestHttpResponse(
      status = response.statusCode(),
      body = response.body(),
      setCookies = response.headers().allValues("set-cookie").asScala.toList,
    )

  /** Extract the df_session cookie value from a test-session response. */
  def sessionCookie(response: TestHttpResponse): Option[String] =
    response.setCookies.collectFirst {
      case cookie if cookie.startsWith("df_session=") =>
        cookie.drop("df_session=".length).takeWhile(_ != ';')
    }

  // ------------------------------------------------------------------ WebSocket client

  private object WsCloseSentinel

  /**
   * Minimal synchronous WebSocket client over `java.net.http.WebSocket` (JDK built-in).
   * Frames are collected into a bounded queue; `awaitFrame` never blocks longer than its
   * timeout. Client frames are encoded with B's wire codec (the server decodes the same way).
   */
  final class TestWsClient private (
      val ws: WebSocket,
      frames: BlockingQueue[Any],
      val received: ListBuffer[String],
  ):
    def sendClient(frame: darkforest.wire.ClientFrame): Unit =
      ws.sendText(darkforest.wire.WireCodec.encodeClient(frame), true)

    def sendText(text: String): Unit = ws.sendText(text, true)

    /** Next decoded server frame, or None on close/timeout. Never throws on protocol frames. */
    def awaitFrame(timeout: FiniteDuration = TestTimeout): Option[darkforest.wire.ServerFrame] =
      // `toMillis` converts the duration's magnitude to milliseconds; using `.length` here with a
      // MILLISECONDS unit would silently shrink e.g. a 10 *second* timeout to 10 milliseconds.
      val raw = frames.poll(timeout.toMillis, TimeUnit.MILLISECONDS)
      raw match
        case WsCloseSentinel => None
        case text: String =>
          received.synchronized { received += text }
          darkforest.wire.WireCodec.decodeServer(text) match
            case Right(frame) => Some(frame)
            case Left(_) => Some(darkforest.wire.ServerFrame.Refuse(darkforest.screen.RefusalCode.BadRequest))
        case _ => None

    /** Await a specific frame kind (by discriminator), skipping others within the timeout. */
    def awaitFrameWhere(
        predicate: darkforest.wire.ServerFrame => Boolean,
        timeout: FiniteDuration = TestTimeout,
    ): Option[darkforest.wire.ServerFrame] =
      val deadline = System.nanoTime() + timeout.toNanos
      var result: Option[darkforest.wire.ServerFrame] = None
      while result.isEmpty && System.nanoTime() < deadline do
        val remainingMs = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
        awaitFrame(FiniteDuration(remainingMs, MILLISECONDS)).foreach { frame =>
          if predicate(frame) then result = Some(frame)
        }
      result

    def close(): Unit =
      try ws.sendClose(WebSocket.NORMAL_CLOSURE, "test done") catch case _: Throwable => ()

  object TestWsClient:
    def connect(
        server: StartedServer,
        cookie: Option[String],
        origin: Option[String] = None,
    ): TestWsClient =
      val queue = new ArrayBlockingQueue[Any](256)
      val received = ListBuffer.empty[String]
      val listener = new WebSocket.Listener:
        private val builder = new StringBuilder
        override def onOpen(ws: WebSocket): Unit =
          ws.request(1)
          ()
        override def onText(ws: WebSocket, data: CharSequence, last: Boolean): java.util.concurrent.CompletionStage[_] = {
          builder.synchronized {
            builder.append(data)
            if last then
              queue.put(builder.toString)
              builder.setLength(0)
          }
          ws.request(1)
          null
        }
        override def onBinary(ws: WebSocket, data: java.nio.ByteBuffer, last: Boolean): java.util.concurrent.CompletionStage[_] = {
          ws.request(1)
          null
        }
        override def onClose(ws: WebSocket, status: Int, reason: String): java.util.concurrent.CompletionStage[_] = {
          queue.put(WsCloseSentinel)
          ws.request(1)
          null
        }
        override def onError(ws: WebSocket, error: Throwable): Unit = {
          queue.put(WsCloseSentinel)
          ws.request(1)
          ()
        }
      val handshake = {
        val wsUri = URI.create(server.baseUri.replaceFirst("^http", "ws") + "/dark-forest/stream")
        val b = HttpClient.newHttpClient().newWebSocketBuilder()
        origin.orElse(Some(s"http://127.0.0.1:${server.port}")).foreach(o => b.header("Origin", o))
        cookie.foreach(c => b.header("Cookie", s"df_session=$c"))
        (b, wsUri)
      }
      val ws = try
        handshake._1.buildAsync(handshake._2, listener).get(5, TimeUnit.SECONDS)
      catch
        case error: Throwable =>
          throw new IllegalStateException(s"WebSocket handshake failed: ${error.getMessage}", error)
      new TestWsClient(ws, queue, received)

    /** Connect expecting a non-101 handshake (e.g. foreign Origin ⇒ 403). */
    def connectExpectFailure(server: StartedServer, origin: String): Option[Throwable] =
      try
        TestWsClient.connect(server, cookie = None, origin = Some(origin))
        None
      catch
        case error: Throwable => Some(error)

  // ------------------------------------------------------------------ helpers

  def login(server: StartedServer, actor: String): Option[String] =
    val response = httpPost(server, "/dark-forest/test-session", s"""{"actor":"$actor"}""")
    require(response.status == 200, s"login $actor failed: ${response.status} ${response.body}")
    sessionCookie(response)

  /** Log in and open an authenticated WebSocket in one step. */
  def connectActor(server: StartedServer, actor: String): TestWsClient =
    TestWsClient.connect(server, login(server, actor))

  def helloFrame(clientId: String = "test-client"): darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.Hello(clientId)

  def watchFrame(
      subId: String = "sub-1",
      generation: String = "1",
      before: Int = 50,
      after: Int = 10,
  ): darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.Watch(subId,
      darkforest.wire.Counter.of(generation).get, None, before, after, "workspace-v1")

  def claimFrame(commandId: String, conversationId: String, observedRev: Long): darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.Command(commandId, None,
      darkforest.wire.WireIntent.ClaimConversation(
        darkforest.screen.ObservedClaim(conversationId, observedRev)))

  def releaseFrame(commandId: String, conversationId: String, observedRev: Long): darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.Command(commandId, None,
      darkforest.wire.WireIntent.ReleaseClaim(
        darkforest.screen.ObservedClaim(conversationId, observedRev)))

  def historyFrame(commandId: String, nodeId: String): darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.Command(commandId, None,
      darkforest.wire.WireIntent.HistoryRequested(nodeId))

  def lookupFrame(commandId: String): darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.LookupReceipt(commandId)
