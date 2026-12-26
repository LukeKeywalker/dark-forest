package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import darkforest.wire.{M2ClientFrame, M2Codec, M2ServerFrame, M3ClientFrame, M3Codec, M3ServerFrame, ServerFrame, WireCodec}
import fs2.concurrent.SignallingRef

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse => JHttpResponse, WebSocket}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{ArrayBlockingQueue, BlockingQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.{FiniteDuration, MILLISECONDS}
import scala.jdk.CollectionConverters.*

/**
 * Test harness for the M3 WebSocket integration (server/m3-session.md §6): boots the REAL
 * Ember app on a loopback random port with [[M3TestForest]] — a THIN wrapper whose every
 * ForestStore/ForestReadStore/CreationStore behavior is the REAL [[darkforest.memory.
 * MemoryStore]] (so the `m2:m3:` negotiation earns store-backed `m3.choices`), plus the
 * harness READS axis ([[M2TestForest]]) for the server's [[ForestReads]] seam — and provides
 * a JDK-only WebSocket client that speaks ALL THREE frame families (M1 claims/receipts, M2
 * progressive surface, M3 creation). All waits are bounded; no test may hang.
 *
 * The no-CreationStore negative case reuses [[M2TestSupport.withM2Server]] directly (its
 * [[M2TestForest]] is a ForestReadStore but NOT a CreationStore) — no duplicate harness there.
 */
object M3TestSupport:

  val Timeout: FiniteDuration = FiniteDuration(10, "seconds")
  private val ShortTimeout: FiniteDuration = FiniteDuration(3, "seconds")

  def runIO[A](io: IO[A]): A = io.unsafeRunSync()
  def runIOTimeout[A](io: IO[A]): A = io.timeout(Timeout).unsafeRunSync()

  final case class StartedM3Server(
      port: Int,
      deps: ServerDeps,
      forest: M3TestForest,
      sessions: SessionStore,
      hub: Hub,
      httpClient: HttpClient,
  ):
    def baseUri: String = s"http://127.0.0.1:$port"

    /** Issue a DIRECT short-lived session (expiry regression): the raw token is the cookie. */
    def issueSession(actor: String, ttl: FiniteDuration): IssuedSession =
      runIO(sessions.issue(actor, ttl))

  def withM3Server[A](
      config: ServerConfig = M2TestSupport.m2TestConfig(),
      forest: M3TestForest = new M3TestForest(),
      sessions: SessionStore = new InMemorySessionStore(),
  )(use: StartedM3Server => A): A =
    (for
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](config.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      // store = the REAL-behavior wrapper; reads = the harness READS axis (welcome scope,
      // revalidation, M1 snapshot) — the same ForestReads role M2 specs give M2TestForest.
      deps = ServerDeps(forest, forest.reads, sessions, config, dbPermits, changeSignal, ready, hub, peerBuckets)
      port <- ServerApp.start(deps, hub)
      httpClient <- httpClientResource // after ServerApp.start ⇒ released BEFORE Ember
    yield StartedM3Server(port, deps, forest, sessions, hub, httpClient))
      // IO.blocking: the test body blocks (queue polls, sleeps, nested unsafeRunSync); it must
      // NOT occupy compute-pool threads the server's fibers need (same discipline as M2TestSupport).
      .use(started => IO.blocking(use(started)))
      .unsafeRunSync()

  // ------------------------------------------------------------------ HTTP helpers

  private val ClientTeardownBoundSeconds: Long = 5L

  private def httpClientResource: Resource[IO, HttpClient] =
    Resource.make(IO.blocking(HttpClient.newHttpClient())) { client =>
      IO.blocking {
        client.shutdown()
        if !client.awaitTermination(Duration.ofSeconds(ClientTeardownBoundSeconds)) then
          client.shutdownNow()
          val terminated = client.awaitTermination(Duration.ofSeconds(ClientTeardownBoundSeconds))
          throw new IllegalStateException(
            "per-server HTTP client graceful shutdown timed out; final bounded " +
              s"termination confirmed=$terminated — failing visibly (no masking)")
      }
    }

  def login(server: StartedM3Server, actor: String): Option[String] =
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

  // ------------------------------------------------------------------ tri-family WS client

  private object CloseSentinel

  final class M3WsClient private (
      val ws: WebSocket,
      m1Frames: BlockingQueue[Any],
      m2Frames: BlockingQueue[Any],
      m3Frames: BlockingQueue[Any],
      val received: ListBuffer[String],
      closedFlag: AtomicBoolean,
      closeCode: AtomicInteger,
  ):
    def closed: Boolean = closedFlag.get()
    def closeStatusCode: Int = closeCode.get()

    def sendM1(frame: darkforest.wire.ClientFrame): Unit =
      ws.sendText(WireCodec.encodeClient(frame), true)

    def sendM2(frame: M2ClientFrame): Unit = ws.sendText(M2Codec.encodeClient(frame), true)

    def sendM3(frame: M3ClientFrame): Unit = ws.sendText(M3Codec.encodeClient(frame), true)

    /** Raw text (malformed/negative cases): whatever the server thinks of it is the assertion. */
    def sendRaw(text: String): Unit = ws.sendText(text, true)

    def helloM3(clientId: String = "m2:m3:test-client"): Unit =
      sendM1(darkforest.wire.ClientFrame.Hello(clientId))

    def helloM2(clientId: String = "m2:test-client"): Unit =
      sendM1(darkforest.wire.ClientFrame.Hello(clientId))

    def helloM1(clientId: String = "test-client"): Unit =
      sendM1(darkforest.wire.ClientFrame.Hello(clientId))

    /** Next server frame from ANY family (close/timeout => None); decoded per family. */
    def awaitFrame(timeout: FiniteDuration = Timeout): Option[Any] =
      val deadline = System.nanoTime() + timeout.toNanos
      while System.nanoTime() < deadline do
        val sliceMs = math.min(20L, math.max(1L, (deadline - System.nanoTime()) / 1000000L))
        pollOne(m1Frames, sliceMs).orElse(pollOne(m2Frames, sliceMs)).orElse(pollOne(m3Frames, sliceMs)) match
          case Some(frame) => return Some(frame)
          case None        => ()
      None

    private def pollOne(queue: BlockingQueue[Any], sliceMs: Long): Option[Any] =
      queue.poll(sliceMs, TimeUnit.MILLISECONDS) match
        case CloseSentinel => return None
        case text: String  =>
          received.synchronized { received += text }
          Some(decodeRaw(text))
        case null => None

    private def decodeRaw(text: String): Any =
      if M3Codec.routesToM3(text) then
        M3Codec.decodeServer(text) match
          case Right(frame) => frame
          case Left(_)      => text
      else if M2Codec.routesToM2(text) then
        M2Codec.decodeServer(text) match
          case Right(frame) => frame
          case Left(_)      => text
      else
        WireCodec.decodeServer(text) match
          case Right(frame) => frame
          case Left(_)      => text

    /** Await a specific M3 frame kind — polls the M3 family queue ONLY. */
    def awaitM3(
        predicate: M3ServerFrame => Boolean,
        timeout: FiniteDuration = Timeout,
    ): Option[M3ServerFrame] =
      val deadline = System.nanoTime() + timeout.toNanos
      var result: Option[M3ServerFrame] = None
      var stopped = false
      while result.isEmpty && !stopped && System.nanoTime() < deadline do
        val remainingMs = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
        m3Frames.poll(remainingMs, TimeUnit.MILLISECONDS) match
          case CloseSentinel => stopped = true
          case text: String if M3Codec.routesToM3(text) =>
            M3Codec.decodeServer(text) match
              case Right(frame) if predicate(frame) => result = Some(frame)
              case _                                => ()
          case _ => ()
      result

    /** Await a specific M2 frame kind — polls the M2 family queue ONLY. */
    def awaitM2(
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

    /** Await a specific M2 frame kind WITH its actual encoded UTF-8 byte count (the raw text
     *  the server encoded) — the strict-FIFO credit ledger matches on bytes. */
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
    def awaitM1(
        predicate: ServerFrame => Boolean,
        timeout: FiniteDuration = Timeout,
    ): Option[ServerFrame] =
      val deadline = System.nanoTime() + timeout.toNanos
      var result: Option[ServerFrame] = None
      var stopped = false
      while result.isEmpty && !stopped && System.nanoTime() < deadline do
        val remainingMs = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
        m1Frames.poll(remainingMs, TimeUnit.MILLISECONDS) match
          case CloseSentinel => stopped = true
          case text: String =>
            WireCodec.decodeServer(text) match
              case Right(frame) if predicate(frame) => result = Some(frame)
              case _                                => ()
          case _ => ()
      result

    /** True when no further frame arrives from ANY family within the (short) bound. */
    def awaitQuiet(bound: FiniteDuration = ShortTimeout): Boolean =
      awaitFrame(bound).isEmpty

    /** BARRIER: true once the SERVER closes this socket within the bound. */
    def awaitClosed(timeout: FiniteDuration): Boolean =
      val deadline = System.nanoTime() + timeout.toNanos
      while !closedFlag.get() && System.nanoTime() < deadline do
        awaitFrame(FiniteDuration(100, MILLISECONDS))
      closedFlag.get()

    def close(): Unit =
      try ws.sendClose(WebSocket.NORMAL_CLOSURE, "test done") catch case _: Throwable => ()

  object M3WsClient:
    def connect(server: StartedM3Server, cookie: Option[String]): M3WsClient =
      val m1Queue = new ArrayBlockingQueue[Any](256)
      val m2Queue = new ArrayBlockingQueue[Any](256)
      val m3Queue = new ArrayBlockingQueue[Any](256)
      val received = ListBuffer.empty[String]
      val closedFlag = new AtomicBoolean(false)
      val closeCode = new AtomicInteger(0)
      val listener = new WebSocket.Listener:
        private val builder = new StringBuilder
        override def onOpen(ws: WebSocket): Unit = ws.request(1)
        override def onText(ws: WebSocket, data: CharSequence, last: Boolean): java.util.concurrent.CompletionStage[_] =
          builder.synchronized {
            builder.append(data)
            if last then
              val text = builder.toString
              builder.setLength(0)
              received.synchronized { received += text }
              // FAMILY-SEPARATED routing (M3 first — the router's own order): a family-specific
              // await can NEVER swallow another family's frames.
              if M3Codec.routesToM3(text) then m3Queue.put(text)
              else if M2Codec.routesToM2(text) then m2Queue.put(text)
              else m1Queue.put(text)
          }
          ws.request(1)
          null
        override def onClose(ws: WebSocket, status: Int, reason: String): java.util.concurrent.CompletionStage[_] =
          closeCode.set(status)
          closedFlag.set(true)
          m1Queue.put(CloseSentinel)
          m2Queue.put(CloseSentinel)
          m3Queue.put(CloseSentinel)
          ws.request(1)
          null
        override def onError(ws: WebSocket, error: Throwable): Unit =
          closedFlag.set(true)
          m1Queue.put(CloseSentinel)
          m2Queue.put(CloseSentinel)
          m3Queue.put(CloseSentinel)
          ()
      val wsUri = URI.create(server.baseUri.replaceFirst("^http", "ws") + "/dark-forest/stream")
      val builder = HttpClient.newHttpClient().newWebSocketBuilder()
      builder.header("Origin", s"http://127.0.0.1:${server.port}")
      cookie.foreach(c => builder.header("Cookie", s"df_session=$c"))
      val ws = builder.buildAsync(wsUri, listener).get(5, TimeUnit.SECONDS)
      new M3WsClient(ws, m1Queue, m2Queue, m3Queue, received, closedFlag, closeCode)

    /** Log in as `actor` and open an authenticated client (hello is sent by the caller). */
    def connected(server: StartedM3Server, actor: String): M3WsClient =
      connect(server, login(server, actor))

  // ------------------------------------------------------------------ M2 window helpers (observer tests)

  /** Byte-accurate ACK of one consumed M2 part (window watermark; history through=0). */
  private def ackOf(client: M3WsClient, frame: M2ServerFrame, bytes: Int): Unit =
    frame match
      case M2ServerFrame.Opened(sub, gen, _, _, _, _, watermark, _) =>
        client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, bytes))
      case M2ServerFrame.Chunk(sub, gen, _, _, _, _, watermark, _) =>
        client.sendM2(M2ClientFrame.Applied(sub, gen, watermark, bytes))
      case M2ServerFrame.Patch(sub, gen, _, _, through, _, _) =>
        client.sendM2(M2ClientFrame.Applied(sub, gen, through, bytes))
      case _ => () // ready/reset/resolve/anchorLost are NOT acked

  private def isPartOrReady(f: M2ServerFrame): Boolean = f match
    case _: M2ServerFrame.Opened => true
    case _: M2ServerFrame.Chunk  => true
    case _: M2ServerFrame.Patch  => true
    case _: M2ServerFrame.Ready  => true
    case _                       => false

  /** Drain the window slot with byte-accurate ACKs until `ready` (or a reset). */
  def ackUntilReady(client: M3WsClient): Option[M2ServerFrame.Ready] =
    val deadline = System.nanoTime() + Timeout.toNanos
    var ready: Option[M2ServerFrame.Ready] = None
    var stopped = false
    while ready.isEmpty && !stopped && System.nanoTime() < deadline do
      val remaining = math.max(1L, (deadline - System.nanoTime()) / 1000000L)
      client.awaitM2WithBytes(isPartOrReady, FiniteDuration(remaining, MILLISECONDS)).foreach {
        case (frame: M2ServerFrame.Ready, _) => ready = Some(frame)
        case (frame: M2ServerFrame.Reset, _) => stopped = true
        case (frame, bytes)                  => ackOf(client, frame, bytes)
      }
    ready

  def watchFrame(
      subId: String = "w",
      generation: String = "1",
      before: Int = 0,
      after: Int = 6,
  ): M2ClientFrame =
    M2ClientFrame.Watch(subId, darkforest.wire.Counter.of(generation).get,
      None, before, after, 8, "workspace-v1",
      darkforest.screen.m2.ZoomStage.Full, Nil)

  def openWindow(client: M3WsClient): Option[M2ServerFrame.Ready] =
    client.sendM2(watchFrame())
    ackUntilReady(client)