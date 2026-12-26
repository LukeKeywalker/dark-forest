package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import darkforest.core.ForestReadStore
import darkforest.wire.{M2ClientFrame, M2Codec, M2ServerFrame, ServerFrame, WireCodec}
import fs2.concurrent.SignallingRef

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse => JHttpResponse, WebSocket}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{ArrayBlockingQueue, BlockingQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong}
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.{FiniteDuration, MILLISECONDS, SECONDS}
import scala.jdk.CollectionConverters.*

/**
 * Test harness for the M2 progressive path (server/m2-contract.md): boots the REAL Ember
 * app on a loopback random port with [[M2TestForest]] (a ForestReadStore, so the M2
 * capability gate opens and the single journal watcher runs), and provides a JDK-only
 * WebSocket client that speaks BOTH frame families (M1 for claims/receipts, M2 for the
 * progressive surface). All waits are bounded; no test may hang.
 *
 * Lives in server/src/test only: build.sbt is NOT touched (coordinator: no build changes).
 */
object M2TestSupport:

  val Timeout: FiniteDuration = FiniteDuration(10, "seconds")
  private val ShortTimeout: FiniteDuration = FiniteDuration(3, "seconds")

  def runIO[A](io: IO[A]): A = io.unsafeRunSync()
  def runIOTimeout[A](io: IO[A]): A = io.timeout(Timeout).unsafeRunSync()

  def m2TestConfig(
      windowPollMs: Long = 50,
      revalidateMs: Long = 150,
      stallTimeoutMs: Long = 10000,
      payloadBudgetBytes: Int = 1024 * 1024,
      projectionTickMs: Long = 2000,
      wsKeepAliveMs: Long = 10000,
  ): ServerConfig =
    ServerConfig(
      bindHost = "127.0.0.1",
      port = 0,
      pgUrl = "jdbc:postgresql://127.0.0.1:1/unused-by-tests",
      pgUser = "",
      pgPassword = "",
      assetRoot = None,
      sessionTtlSeconds = 3600,
      dbConcurrency = 4,
      windowPollMs = windowPollMs,
      ingestToken = Some("synthetic-ingest-token"),
      allowedHosts = Set.empty,
      forestId = "main",
      m2PayloadBudgetBytes = payloadBudgetBytes,
      m2StallTimeoutMs = stallTimeoutMs,
      m2RevalidateMs = revalidateMs,
      m2ProjectionTickMs = projectionTickMs,
      m2WsKeepAliveMs = wsKeepAliveMs,
    )

  final case class StartedM2Server(
      port: Int,
      deps: ServerDeps,
      forest: M2TestForest,
      sessions: SessionStore,
      hub: Hub,
      httpClient: HttpClient,
  ):
    def baseUri: String = s"http://127.0.0.1:$port"

  def withM2Server[A](
      config: ServerConfig = m2TestConfig(),
      forest: M2TestForest = new M2TestForest(),
      sessions: SessionStore = new InMemorySessionStore(),
      // READS override (additive, defaulted): the session revalidation gate queries
      // `deps.reads` (workspacesFor/grantsFor) — a failure-injection wrapper around the
      // SAME forest lets a deterministic test drive the FAILED-check / uncertain path.
      // Every existing call site keeps passing `forest` for BOTH store and reads.
      readsOverride: Option[ForestReads] = None,
  )(use: StartedM2Server => A): A =
    (for
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](config.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      deps = ServerDeps(forest, readsOverride.getOrElse(forest), sessions, config,
        dbPermits, changeSignal, ready, hub, peerBuckets)
      port <- ServerApp.start(deps, hub)
      httpClient <- httpClientResource // after ServerApp.start ⇒ released BEFORE Ember
    yield StartedM2Server(port, deps, forest, sessions, hub, httpClient))
      // IO.blocking: the test body blocks (queue polls, sleeps, nested unsafeRunSync);
      // it must NOT occupy compute-pool threads the server's fibers need to make
      // progress, or the suite can deadlock. Resource lifetime is bounded by `.use`
      // (M2Runtime fiber cancel + pool shutdown, hub shutdownAll, Ember shutdown timeout).
      .use(started => IO.blocking(use(started)))
      .unsafeRunSync()

  // ------------------------------------------------------------------ HTTP helpers

  // Bounded graceful-shutdown wait for the PER-SERVER HTTP client. NEW bound — does NOT
  // shorten any existing grace (Ember ShutdownTimeout 5s, request .timeout(Duration.ofSeconds(5)),
  // Timeout 10s are all untouched).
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

  def httpGet(server: StartedM2Server, path: String): (Int, String) =
    val request = HttpRequest.newBuilder(URI.create(server.baseUri + path))
      .timeout(Duration.ofSeconds(5)).GET().build()
    val response = server.httpClient.send(request, JHttpResponse.BodyHandlers.ofString())
    (response.statusCode(), response.body())

  def login(server: StartedM2Server, actor: String): Option[String] =
    val request = HttpRequest
      .newBuilder(URI.create(server.baseUri + "/dark-forest/test-session"))
      .timeout(Duration.ofSeconds(5))
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(s"""{"actor":"$actor"}""", StandardCharsets.UTF_8))
      .build()
    val response = server.httpClient.send(request, JHttpResponse.BodyHandlers.ofString())
    require(response.statusCode() == 200, s"login $actor failed: ${response.statusCode()} ${response.body()}")
    response.headers().allValues("set-cookie").asScala
      .collectFirst { case cookie if cookie.startsWith("df_session=") =>
        cookie.drop("df_session=".length).takeWhile(_ != ';')
      }

  // ------------------------------------------------------------------ dual-family WS client

  private object CloseSentinel

  /** Queue marker for one observed server RFC6455 Ping (idle-keepalive barrier). */
  private object PingSentinel

  final class M2WsClient private (
      val ws: WebSocket,
      m1Frames: BlockingQueue[Any],
      m2Frames: BlockingQueue[Any],
      val rawReceived: ListBuffer[String],
      val closedFlag: AtomicBoolean,
      closeCode: AtomicInteger,
      closedViaErrorFlag: AtomicBoolean,
      pingCount: AtomicLong,
      pingQueue: BlockingQueue[Any],
  ):
    /** True once the SERVER ended the socket (close sentinel observed by the listener). */
    def closed: Boolean = closedFlag.get()
    /** The server's WebSocket close STATUS CODE (0 unless ended by a CLEAN onClose(code)). */
    def closeStatusCode: Int = closeCode.get()
    /** True when the socket ended via a transport error (onError), NOT a clean onClose(code). */
    def closedViaError: Boolean = closedViaErrorFlag.get()
    /** Total RFC6455 Ping frames the server sent on this socket (idle-keepalive evidence). */
    def pingsObserved: Long = pingCount.get()
    /** BARRIER: true when a server Ping arrives within the bound (blocks; never busy-spins). */
    def awaitPing(timeout: FiniteDuration): Boolean =
      pingQueue.poll(timeout.toMillis, TimeUnit.MILLISECONDS) != null
    /**
     * BARRIER: true once the SERVER closes this socket within the bound. Drains any frames
     * (the close sentinel sets `closedFlag`); never a fixed-sleep guess.
     */
    def awaitClosed(timeout: FiniteDuration): Boolean =
      val deadline = System.nanoTime() + timeout.toNanos
      while !closedFlag.get() && System.nanoTime() < deadline do
        awaitFrame(FiniteDuration(100, MILLISECONDS))
      closedFlag.get()
    def sendM2(frame: M2ClientFrame): Unit =
      ws.sendText(M2Codec.encodeClient(frame), true)

    def sendM1(frame: darkforest.wire.ClientFrame): Unit =
      ws.sendText(WireCodec.encodeClient(frame), true)

    def sendRaw(text: String): Unit = ws.sendText(text, true)

    private def decodeRaw(text: String): Any =
      if M2Codec.routesToM2(text) then
        M2Codec.decodeServer(text) match
          case Right(frame) => frame
          case Left(_)      => text // undecodable M2 frame: surfaced raw for assertions
      else
        WireCodec.decodeServer(text) match
          case Right(frame) => frame
          case Left(_)      => text

    /**
     * Next server frame from EITHER family (close/timeout => None). The reader routes raw
     * text into FAMILY-SEPARATED queues — a family-specific await can NEVER swallow the
     * other family's frames (an M2 patch arriving while awaiting an M1 result stays queued
     * for the M2 await instead of being consumed and lost).
     */
    def awaitFrame(timeout: FiniteDuration = Timeout): Option[Any] =
      val deadline = System.nanoTime() + timeout.toNanos
      while System.nanoTime() < deadline do
        val sliceMs = math.min(20L, math.max(1L, (deadline - System.nanoTime()) / 1000000L))
        m1Frames.poll(sliceMs, TimeUnit.MILLISECONDS) match
          case CloseSentinel => return None
          case text: String  => return Some(decodeRaw(text))
          case null =>
            m2Frames.poll(sliceMs, TimeUnit.MILLISECONDS) match
              case CloseSentinel => return None
              case text: String  => return Some(decodeRaw(text))
              case null          => ()
      None

    /** Await a specific M2 frame kind — polls the M2 family queue ONLY. */
    def awaitM2[A](
        predicate: M2ServerFrame => Boolean,
        timeout: FiniteDuration = Timeout,
    ): Option[M2ServerFrame] =
      val deadline = System.nanoTime() + timeout.toNanos
      var result: Option[M2ServerFrame] = None
      var stopped = false
      while result.isEmpty && !stopped && System.nanoTime() < deadline do
        val remainingMs = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
        m2Frames.poll(remainingMs, TimeUnit.MILLISECONDS) match
          case CloseSentinel => stopped = true
          case text: String if M2Codec.routesToM2(text) =>
            M2Codec.decodeServer(text) match
              case Right(frame) if predicate(frame) => result = Some(frame)
              case _                                => ()
          case _ => ()
      result

    /**
     * Like [[awaitM2]] but ALSO returns the frame's actual UTF-8 byte count (the raw text
     * the server encoded) — the strict-FIFO ACK ledger matches on bytes, so byte-accurate
     * ACKs are possible from the client side.
     */
    def awaitM2WithBytes(
        predicate: M2ServerFrame => Boolean,
        timeout: FiniteDuration = Timeout,
    ): Option[(M2ServerFrame, Int)] =
      val deadline = System.nanoTime() + timeout.toNanos
      var result: Option[(M2ServerFrame, Int)] = None
      var closed = false
      while result.isEmpty && !closed && System.nanoTime() < deadline do
        val remainingMs = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
        m2Frames.poll(remainingMs, TimeUnit.MILLISECONDS) match
          case CloseSentinel => closed = true
          case text: String if M2Codec.routesToM2(text) =>
            M2Codec.decodeServer(text) match
              case Right(frame) if predicate(frame) =>
                result = Some((frame, text.getBytes(StandardCharsets.UTF_8).length))
              case _ => ()
          case _ => ()
      result

    /** Await a specific M1 frame kind — polls the M1 family queue ONLY. */
    def awaitM1[A](
        predicate: ServerFrame => Boolean,
        timeout: FiniteDuration = Timeout,
    ): Option[ServerFrame] =
      val deadline = System.nanoTime() + timeout.toNanos
      var result: Option[ServerFrame] = None
      while result.isEmpty && System.nanoTime() < deadline do
        val remainingMs = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
        m1Frames.poll(remainingMs, TimeUnit.MILLISECONDS) match
          case CloseSentinel => ()
          case text: String =>
            WireCodec.decodeServer(text) match
              case Right(frame) if predicate(frame) => result = Some(frame)
              case _                                => ()
          case _ => ()
      result

    /** True when no further frame arrives within the (short) bound. */
    def awaitQuiet(bound: FiniteDuration = ShortTimeout): Boolean =
      awaitFrame(bound).isEmpty

    def close(): Unit =
      try ws.sendClose(WebSocket.NORMAL_CLOSURE, "test done") catch case _: Throwable => ()

  object M2WsClient:
    def connect(server: StartedM2Server, cookie: Option[String]): M2WsClient =
      val m1Queue = new ArrayBlockingQueue[Any](256)
      val m2Queue = new ArrayBlockingQueue[Any](256)
      val received = ListBuffer.empty[String]
      val closedFlag = new AtomicBoolean(false)
      val closeCode = new AtomicInteger(0)
      val closedViaError = new AtomicBoolean(false)
      val pingCount = new AtomicLong(0L)
      val pingQueue = new ArrayBlockingQueue[Any](64)
      val listener = new WebSocket.Listener:
        private val builder = new StringBuilder
        override def onOpen(ws: WebSocket): Unit = ws.request(1)
        override def onPing(ws: WebSocket, message: java.nio.ByteBuffer): java.util.concurrent.CompletionStage[_] =
          // OBSERVE the server's idle-keepalive Ping: count it + push the barrier
          // sentinel (positive evidence a real RFC6455 Ping reached the idle socket).
          // The JDK Listener delivers the payload as a java.nio.ByteBuffer. The server
          // treats Ping/Pong as transport-only liveness and IGNORES BOTH inbound
          // (WsSession), so the test asserts OBSERVATION — no app-level Pong is needed
          // (the JDK auto-sends the transport-level Pong).
          pingCount.incrementAndGet()
          pingQueue.offer(PingSentinel)
          // REPLENISH listener demand: delivering this Ping CONSUMED the single outstanding
          // request(1) unit (established by onOpen/onText). WITHOUT replenishing, the JDK
          // Flow.Subscriber demand hits ZERO and it STOPS DELIVERING ALL subsequent frames
          // — onText AND onClose — so a server Close would NEVER reach closedFlag (a
          // false-negative awaitClosed). The default JDK onPing replenishes; mirror the
          // onText/onClose request(1) pattern. No manual Pong: the JDK handles transport.
          ws.request(1)
          null
        override def onText(ws: WebSocket, data: CharSequence, last: Boolean): java.util.concurrent.CompletionStage[_] =
          builder.synchronized {
            builder.append(data)
            if last then
              val text = builder.toString
              builder.setLength(0)
              // FAMILY-SEPARATED routing: each family's await sees only its own frames.
              received.synchronized { received += text }
              if M2Codec.routesToM2(text) then m2Queue.put(text) else m1Queue.put(text)
          }
          ws.request(1)
          null
        override def onClose(ws: WebSocket, status: Int, reason: String): java.util.concurrent.CompletionStage[_] =
          closeCode.set(status)
          closedFlag.set(true)
          m1Queue.put(CloseSentinel)
          m2Queue.put(CloseSentinel)
          ws.request(1)
          null
        override def onError(ws: WebSocket, error: Throwable): Unit =
          closedViaError.set(true)
          closedFlag.set(true)
          m1Queue.put(CloseSentinel)
          m2Queue.put(CloseSentinel)
          ()
      val wsUri = URI.create(server.baseUri.replaceFirst("^http", "ws") + "/dark-forest/stream")
      val builder = HttpClient.newHttpClient().newWebSocketBuilder()
      builder.header("Origin", s"http://127.0.0.1:${server.port}")
      cookie.foreach(c => builder.header("Cookie", s"df_session=$c"))
      val ws = builder.buildAsync(wsUri, listener).get(5, TimeUnit.SECONDS)
      new M2WsClient(ws, m1Queue, m2Queue, received, closedFlag, closeCode, closedViaError, pingCount, pingQueue)

    /** Log in as `actor` and open an M2-capable client (hello is sent by the caller). */
    def connected(server: StartedM2Server, actor: String): M2WsClient =
      connect(server, login(server, actor))

  // ------------------------------------------------------------------ M2 frame builders

  /** Decode one server M2 frame from its raw wire text (None when undecodable). */
  def decodeServerM2(text: String): Option[M2ServerFrame] =
    M2Codec.decodeServer(text) match
      case Right(frame) => Some(frame)
      case Left(_)      => None

  def watchFrame(
      subId: String = "w",
      generation: String = "1",
      anchor: Option[String] = None,
      before: Int = 0,
      after: Int = 6,
      depth: Int = 8,
      stage: darkforest.screen.m2.ZoomStage = darkforest.screen.m2.ZoomStage.Full,
      folds: List[String] = Nil,
  ): M2ClientFrame =
    M2ClientFrame.Watch(subId, darkforest.wire.Counter.of(generation).get,
      anchor, before, after, depth, "workspace-v1", stage, folds)

  def helloM2(clientId: String = "m2:test-client"): darkforest.wire.ClientFrame =
    darkforest.wire.ClientFrame.Hello(clientId)