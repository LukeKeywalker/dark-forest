package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import darkforest.core.*
import darkforest.core.ingest.EventId
import darkforest.core.ingest.IngestError
import darkforest.core.ingest.IngestEvent
import darkforest.core.ingest.IngestResult
import darkforest.core.ingest.ManagedRecord
import darkforest.core.ingest.NodeRecord
import fs2.concurrent.SignallingRef

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import scala.collection.mutable

/**
 * Test-only ingest-capable store for the M3 HTTP boundary specs (`server/m3-ingest.md` §6):
 * delegates the whole M1/M2 `ForestStore`/`ForestReads` surface to a fresh [[TestForest]] and
 * implements `darkforest.core.ingest.IngestStore` as a RECORDING stub — every `accept` call is
 * captured (forestId + exact parsed batch) for assertions, with injectable next-result / throw
 * for the conflict and operational paths. Synthetic data only; no PG, no lifecycle.
 *
 * Concurrency note: `accept` runs on the server's blocking thread under dbPermits; the specs
 * issue requests sequentially (JDK client is synchronous), so the plain mutable recording is
 * sufficient — the HTTP round-trip provides the visibility edge before assertions.
 */
final class IngestCapableForest(delegate: TestForest)
    extends ForestStore
    with ForestReads
    with darkforest.core.ingest.IngestStore:

  // ------------------------------------------------------------------ recording / injection

  val acceptedBatches: mutable.ListBuffer[(ForestId, List[IngestEvent])] =
    mutable.ListBuffer.empty[(ForestId, List[IngestEvent])]

  @volatile var nextResult: Either[IngestError, IngestResult] =
    Right(IngestResult(Nil, Nil, Nil, Nil, Nil, Nil, Nil))

  @volatile var nextThrow: Option[Throwable] = None

  def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
    nextThrow match
      case Some(error) =>
        nextThrow = None
        throw error
      case None => ()
    acceptedBatches += ((forestId, batch))
    nextResult

  def ingestEvent(forestId: ForestId, id: EventId): Option[IngestEvent] = None
  def ingestNode(forestId: ForestId, node: NodeId): Option[NodeRecord] = None
  def ingestManaged(forestId: ForestId, conversation: ConversationId): Option[ManagedRecord] = None

  // ------------------------------------------------------------------ ForestStore delegation

  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState] =
    delegate.lookup(actor, conversationId)

  def submit(command: Command): CommandOutcome = delegate.submit(command)

  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt] =
    delegate.receipt(actor, commandId)

  def audit(forestId: ForestId): List[AuditEntry] = delegate.audit(forestId)

  def journal(forestId: ForestId): List[JournalEntry] = delegate.journal(forestId)

  def head(forestId: ForestId): Long = delegate.head(forestId)

  def history(actor: ActorId, conversationId: ConversationId, limit: Int): Option[List[HistoryEvent]] =
    delegate.history(actor, conversationId, limit)

  def close(): Unit = delegate.close()

  // ------------------------------------------------------------------ ForestReads delegation

  def workspacesFor(actor: ActorId): IO[List[String]] = delegate.workspacesFor(actor)

  def grantsFor(actor: ActorId): IO[List[String]] = delegate.grantsFor(actor)

  def snapshot(actor: ActorId, rowLimit: Int): IO[WindowSnapshot] = delegate.snapshot(actor, rowLimit)

/**
 * Minimal bounded boot harness for the ingest specs: real Ember app on a loopback OS-assigned
 * port, injected [[IngestCapableForest]] as store AND reads, dedicated JDK HttpClient with a
 * bounded graceful teardown (mirrors `ServerTestSupport` lifecycle; test-only, never
 * production). All waits bounded; no test may hang.
 */
object IngestTestHarness:

  final case class TestResponse(status: Int, body: String)

  private val ClientTeardownBoundSeconds: Long = 5L

  def withServer[A](config: ServerConfig)(use: (Int, HttpClient, IngestCapableForest) => A): A =
    withStore(config, new IngestCapableForest(new TestForest()))(use)

  def withStore[A](
      config: ServerConfig,
      forest: IngestCapableForest)(use: (Int, HttpClient, IngestCapableForest) => A): A =
    (for
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](config.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      deps = ServerDeps(forest, forest, new InMemorySessionStore(), config, dbPermits,
        changeSignal, ready, hub, peerBuckets)
      port <- ServerApp.start(deps, hub)
      client <- Resource.make(IO.blocking(HttpClient.newHttpClient())) { c =>
        IO.blocking {
          c.shutdown()
          c.awaitTermination(Duration.ofSeconds(ClientTeardownBoundSeconds))
          ()
        }
      }
    yield (port, client, forest))
      // IO.blocking: the test body blocks (synchronous JDK client); it must not occupy
      // compute-pool threads the server fibers need (same rationale as ServerTestSupport).
      .use(started => IO.blocking(use(started._1, started._2, started._3)))
      .unsafeRunSync()

  /** Synchronous POST/GET with explicit header multiplicity (duplicate headers supported). */
  def send(
      client: HttpClient,
      port: Int,
      method: String,
      path: String,
      body: Option[Array[Byte]] = None,
      headers: Seq[(String, String)] = Nil,
  ): TestResponse =
    val builder = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .timeout(Duration.ofSeconds(5))
    headers.foreach { case (name, value) => builder.header(name, value) }
    body match
      case Some(bytes) => builder.method(method, HttpRequest.BodyPublishers.ofByteArray(bytes))
      case None => builder.method(method, HttpRequest.BodyPublishers.noBody())
    val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    TestResponse(response.statusCode(), response.body())

  def postJson(
      client: HttpClient,
      port: Int,
      path: String,
      text: String,
      headers: Seq[(String, String)] = Nil,
  ): TestResponse =
    send(client, port, "POST", path, Some(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
      Seq("Content-Type" -> "application/json") ++ headers)

  /**
   * Raw-publisher send. `BodyPublishers.ofInputStream` has an UNKNOWN length, so the JDK
   * client frames the request without Content-Length (chunked transfer encoding) — the
   * genuine no-CL boundary path. (If a JDK ever buffered and set CL instead, the server's
   * CL gates produce the same verdicts, so the assertions stay robust either way.)
   */
  def sendPublisher(
      client: HttpClient,
      port: Int,
      method: String,
      path: String,
      publisher: HttpRequest.BodyPublisher,
      headers: Seq[(String, String)] = Nil,
  ): TestResponse =
    val builder = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .timeout(Duration.ofSeconds(5))
    headers.foreach { case (name, value) => builder.header(name, value) }
    builder.method(method, publisher)
    val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    TestResponse(response.statusCode(), response.body())
