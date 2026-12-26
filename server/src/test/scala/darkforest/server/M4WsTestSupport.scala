package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import darkforest.core.ManageConfig
import darkforest.core.management.ExplanationConfig
import darkforest.memory.MemoryStore
import darkforest.wire.{M2ClientFrame, M2Codec, M3Codec, M4ClientFrame, M4Codec, M4ServerFrame, ServerFrame, WireCodec}
import fs2.concurrent.SignallingRef

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse => JHttpResponse, WebSocket}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{ArrayBlockingQueue, BlockingQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*

/**
 * M4 WebSocket wiring harness (server/m4-contract.md §8): boots the REAL Ember app on a
 * loopback random port over [[M4TestForest]] — the REAL [[darkforest.memory.MemoryStore]]
 * with the EXPLICIT synthetic M4 injections (`ManageConfig.Synthetic` /
 * `ExplanationConfig.Synthetic`; the stores' own fail-closed defaults stay untouched) — plus
 * a [[M4TestReads]] ForestReads axis with an injected same-workspace Read+Manage probe
 * (the production SQL seam's test analogue). A JDK-only WebSocket client speaks ALL FOUR
 * frame families (M1 claims/receipts, M2 progressive surface, M3 creation, M4
 * management/explanation) with FAMILY-SEPARATED queues. All waits are bounded; no test may
 * hang. Synthetic-only; no real services.
 */
object M4WsTestSupport:

  val Timeout: FiniteDuration = FiniteDuration(10, "seconds")

  /** The REAL MemoryStore with the explicit synthetic M4 switches injected (the fail-closed
   *  store defaults stay untouched; only this test fixture injects them). */
  final class M4TestForest extends MemoryStore(
    manageConfig = ManageConfig.Synthetic,
    explanationConfig = ExplanationConfig.Synthetic,
  )

  /** ForestReads axis: delegates to the M2 harness reads; overrides the M4 manage probes
   *  with injected state (the production same-workspace Read+Manage SQL seams' test
   *  analogue — the EXACT authorized workspace SET and the PER-TARGET re-authorization
   *  question; fail-closed defaults in the trait). */
  final class M4TestReads(delegate: ForestReads) extends ForestReads:
    @volatile var manageWorkspaces: Set[String] = Set("oak")
    @volatile var targetsAuthorized: Boolean = true
    def workspacesFor(actor: darkforest.core.ActorId): IO[List[String]] =
      delegate.workspacesFor(actor)
    def grantsFor(actor: darkforest.core.ActorId): IO[List[String]] =
      delegate.grantsFor(actor)
    def snapshot(actor: darkforest.core.ActorId, rowLimit: Int): IO[WindowSnapshot] =
      delegate.snapshot(actor, rowLimit)
    override def manageWorkspacesFor(actor: darkforest.core.ActorId): IO[Set[String]] =
      IO(manageWorkspaces)
    override def manageTargetsAuthorized(actor: darkforest.core.ActorId,
        conversationIds: List[String]): IO[Boolean] =
      IO(targetsAuthorized)

  final case class StartedM4Server(
      port: Int,
      deps: ServerDeps,
      forest: M4TestForest,
      reads: M4TestReads,
      sessions: SessionStore,
      hub: Hub,
      httpClient: HttpClient,
  ):
    def baseUri: String = s"http://127.0.0.1:$port"

  /** Base config: the M2 harness config with BOTH M4 synthetic switches explicitly enabled
   *  (the ABSENT default is the disabled fail-closed state — covered by M4ServerConfigSpec
   *  and the disabled-wiring test below). */
  def m4TestConfig(): ServerConfig =
    M2TestSupport.m2TestConfig().copy(
      m4ManageEnabled = true,
      m4ExplainEnabled = true,
    )

  def withM4Server[A](
      config: ServerConfig = m4TestConfig(),
      forest: M4TestForest = new M4TestForest(),
      manageWorkspaces: Set[String] = Set("oak"),
      sessions: SessionStore = new InMemorySessionStore(),
  )(use: StartedM4Server => A): A =
    val reads = new M4TestReads(new M2TestForest())
    reads.manageWorkspaces = manageWorkspaces
    (for
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](config.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      deps = ServerDeps(forest, reads, sessions, config, dbPermits, changeSignal, ready, hub, peerBuckets)
      port <- ServerApp.start(deps, hub)
      httpClient <- httpClientResource
    yield StartedM4Server(port, deps, forest, reads, sessions, hub, httpClient))
      .use(started => IO.blocking(use(started)))
      .unsafeRunSync()

  private val ClientTeardownBoundSeconds: Long = 5L

  private def httpClientResource: Resource[IO, HttpClient] =
    Resource.make(IO.blocking(HttpClient.newHttpClient())) { client =>
      IO.blocking {
        client.shutdown()
        if !client.awaitTermination(Duration.ofSeconds(ClientTeardownBoundSeconds)) then
          client.shutdownNow()
          val terminated = client.awaitTermination(Duration.ofSeconds(ClientTeardownBoundSeconds))
          throw new IllegalStateException(
            s"per-server HTTP client graceful shutdown timed out; confirmed=$terminated")
      }
    }

  def login(server: StartedM4Server, actor: String): Option[String] =
    val request = HttpRequest
      .newBuilder(URI.create(server.baseUri + "/dark-forest/test-session"))
      .timeout(Duration.ofSeconds(5))
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(s"""{"actor":"$actor"}""", StandardCharsets.UTF_8))
      .build()
    val response = server.httpClient.send(request, JHttpResponse.BodyHandlers.ofString())
    require(response.statusCode() == 200, s"login $actor failed: ${response.statusCode()}")
    response.headers().allValues("set-cookie").asScala
      .collectFirst { case cookie if cookie.startsWith("df_session=") =>
        cookie.drop("df_session=".length).takeWhile(_ != ';')
      }

  // ------------------------------------------------------------------ quad-family WS client

  private object CloseSentinel

  final class M4WsClient private (
      val ws: WebSocket,
      m1Frames: BlockingQueue[Any],
      m2Frames: BlockingQueue[Any],
      m3Frames: BlockingQueue[Any],
      m4Frames: BlockingQueue[Any],
      val received: ListBuffer[String],
      closedFlag: AtomicBoolean,
      closeCode: AtomicInteger,
  ):
    def closed: Boolean = closedFlag.get()
    def closeStatusCode: Int = closeCode.get()

    def sendM1(frame: darkforest.wire.ClientFrame): Unit =
      ws.sendText(WireCodec.encodeClient(frame), true)
    def sendM2(frame: M2ClientFrame): Unit = ws.sendText(M2Codec.encodeClient(frame), true)
    def sendM4(frame: M4ClientFrame): Unit = ws.sendText(M4Codec.encodeClient(frame), true)
    def sendRaw(text: String): Unit = ws.sendText(text, true)

    def helloM4(clientId: String = "m2:m3:m4:test-client"): Unit =
      sendM1(darkforest.wire.ClientFrame.Hello(clientId))
    def helloM3(clientId: String = "m2:m3:test-client"): Unit =
      sendM1(darkforest.wire.ClientFrame.Hello(clientId))
    def helloM2(clientId: String = "m2:test-client"): Unit =
      sendM1(darkforest.wire.ClientFrame.Hello(clientId))

    /** Next frame from ANY family (close/timeout => None). */
    def awaitFrame(timeout: FiniteDuration = Timeout): Option[Any] =
      val deadline = System.nanoTime() + timeout.toNanos
      while System.nanoTime() < deadline do
        val sliceMs = math.min(20L, math.max(1L, (deadline - System.nanoTime()) / 1000000L))
        pollOne(m4Frames, sliceMs).orElse(pollOne(m3Frames, sliceMs))
          .orElse(pollOne(m2Frames, sliceMs)).orElse(pollOne(m1Frames, sliceMs)) match
          case Some(frame) => return Some(frame)
          case None        => ()
      None

    private def pollOne(queue: BlockingQueue[Any], sliceMs: Long): Option[Any] =
      queue.poll(sliceMs, TimeUnit.MILLISECONDS) match
        case CloseSentinel => return None
        case text: String =>
          received.synchronized { received += text }
          Some(decodeRaw(text))
        case null => None

    private def decodeRaw(text: String): Any =
      if M4Codec.routesToM4(text) then
        M4Codec.decodeServer(text) match
          case Right(frame) => frame
          case Left(_)      => text
      else if M3Codec.routesToM3(text) then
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

    /** Await an M4 frame kind (polls the M4 queue ONLY); bounded. */
    def awaitM4(
        timeout: FiniteDuration = Timeout,
    ): Option[M4ServerFrame] =
      val deadline = System.nanoTime() + timeout.toNanos
      while System.nanoTime() < deadline do
        pollOne(m4Frames, math.min(20L, math.max(1L,
          (deadline - System.nanoTime()) / 1000000L))) match
          case Some(f: M4ServerFrame) => return Some(f)
          case Some(other)            => received.synchronized { received += other.toString }
          case None                   => ()
      None

    /** Await until `cond` holds or the bound expires (bounded poll; NO unbounded waits). */
    def awaitUntil(cond: => Boolean, bound: FiniteDuration = Timeout): Boolean =
      val deadline = System.nanoTime() + bound.toNanos
      while !cond && System.nanoTime() < deadline do
        Thread.sleep(2L)
      cond

    /** True when NO frame arrives on ANY family queue within the bound (peek-only: nothing
     *  is consumed — a burst inside the window fails the once-only assertions visibly). */
    def awaitQuiet(bound: FiniteDuration): Boolean =
      val deadline = System.nanoTime() + bound.toNanos
      while System.nanoTime() < deadline do
        if m1Frames.peek() != null || m2Frames.peek() != null ||
          m3Frames.peek() != null || m4Frames.peek() != null then return false
        Thread.sleep(5L)
      true

    def awaitClosed(timeout: FiniteDuration): Boolean =
      awaitUntil(closed, timeout)

    def close(): Unit =
      try ws.sendClose(1000, "done")
      catch case _: Exception => ()

  object M4WsClient:
    def connect(server: StartedM4Server, cookie: Option[String]): M4WsClient =
      val m1Queue = new ArrayBlockingQueue[Any](256)
      val m2Queue = new ArrayBlockingQueue[Any](256)
      val m3Queue = new ArrayBlockingQueue[Any](256)
      val m4Queue = new ArrayBlockingQueue[Any](256)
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
              // FAMILY-SEPARATED routing (M4 first — the router's own order): a
              // family-specific await can NEVER swallow another family's frames.
              if M4Codec.routesToM4(text) then m4Queue.put(text)
              else if M3Codec.routesToM3(text) then m3Queue.put(text)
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
          m4Queue.put(CloseSentinel)
          ws.request(1)
          null
        override def onError(ws: WebSocket, error: Throwable): Unit =
          closedFlag.set(true)
          m1Queue.put(CloseSentinel)
          m2Queue.put(CloseSentinel)
          m3Queue.put(CloseSentinel)
          m4Queue.put(CloseSentinel)
          ()
      val wsUri = URI.create(server.baseUri.replaceFirst("^http", "ws") + "/dark-forest/stream")
      val builder = HttpClient.newHttpClient().newWebSocketBuilder()
      builder.header("Origin", s"http://127.0.0.1:${server.port}")
      cookie.foreach(c => builder.header("Cookie", s"df_session=$c"))
      val ws = builder.buildAsync(wsUri, listener).get(5, TimeUnit.SECONDS)
      new M4WsClient(ws, m1Queue, m2Queue, m3Queue, m4Queue, received, closedFlag, closeCode)

    def connected(server: StartedM4Server, actor: String): M4WsClient =
      connect(server, login(server, actor))
