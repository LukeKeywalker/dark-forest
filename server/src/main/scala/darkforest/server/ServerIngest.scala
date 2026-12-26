package darkforest.server

import cats.effect.IO
import cats.effect.syntax.all.*
import cats.syntax.all.*
import darkforest.core.ForestId
import darkforest.core.ingest.IngestError
import darkforest.core.ingest.IngestEvent
import darkforest.core.ingest.IngestStore
import darkforest.wire.ingest.ProducerJson
import fs2.Stream
import org.http4s.Headers
import org.http4s.Request
import org.http4s.Response
import org.http4s.Status
import org.http4s.headers.`Content-Type`
import org.http4s.headers.Connection
import org.typelevel.ci.CIString

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import scala.concurrent.duration.{DurationInt, FiniteDuration}

/**
 * The M3 producer ingest boundary: HTTP bytes -> validated core events -> atomic store accept
 * (contract: `server/m3-ingest.md` §5). Gate order is strict:
 *
 *  1. **Auth FIRST** — the producer credential is the `Authorization: Bearer <token>` header
 *     ONLY (never cookies; separate from browser sessions). No configured token ⇒ always 401.
 *     Duplicate `Authorization` headers ⇒ 401. Comparison is constant-time over the full
 *     `"Bearer " + token` string (Python `hmac.compare_digest` parity). The body is consumed
 *     BOUNDED (at most [[ServerIngest.MaxBodyBytes]] bytes — never unbounded) before the
 *     401/501 response, and the response closes the connection (any remainder is unread).
 *  2. **Size bound** — `1..1048576` bytes inclusive. `Content-Length`: duplicate/conflicting
 *     headers or an unparseable value ⇒ 400 WITHOUT reading the body; `0` ⇒ 413 WITHOUT
 *     reading the body (Python `read_json` parity: `0 < size` fails ⇒ 413). `> 1048576` ⇒ 413
 *     — the verdict is immediate and storage-free; a PLAUSIBLE small overflow (declared ≤
 *     1 MiB + 64 KiB) is first DRAINED (bounded bytes via `take`/`compile.drain` — never
 *     accumulated or parsed — and a bounded 2 s) so the producer reliably SEES the 413
 *     (quarantine reliability; an early close mid-upload RSTs the sender). Implausible
 *     declared sizes are NEVER trusted: immediate 413 + close (an unfinished upload may RST;
 *     known limit — `server/m3-ingest.md` §8.3). Declared length must match the delivered
 *     stream (early end ⇒ 400). No Content-Length (chunked): bounded stream read of at most
 *     `1048576 + 1` bytes; more ⇒ 413; zero bytes ⇒ 413 (Python `size = 0` parity).
 *  3. **Strict UTF-8** (JVM decoder REPORT) — malformed input ⇒ 400 (Python `json.loads(bytes)`
 *     parity).
 *  4. **Parse** — `ProducerJson.decodeBatch`; any closed error code ⇒ 400.
 *  5. **Accept** — `deps.store` matched as `darkforest.core.ingest.IngestStore`; `accept`
 *     runs under the bounded blocking `dbPermits` semaphore via `IO.blocking` (the store's own
 *     atomicity applies; the server persists nothing itself). `Right` ⇒ **204 empty**;
 *     invalid/conflict/cycle/bounds ⇒ 400; `UnavailableScope` or a thrown operational failure
 *     ⇒ 503 generic + retryable (the Python reporter quarantines ONLY on 400/413, so every
 *     operational fault MUST be 503 to avoid dropping deliverable events).
 *
 * Body reads are bounded fs2 byte reads assembled at CHUNK level (`take(limit)` +
 * `foldChunks`/`copyToArray` — no per-byte boxing). Any thrown transport/operational error in
 * the body phase maps to the generic 503; malformed input maps to 400. NO event/exception data
 * is logged or echoed on any branch: response bodies are the fixed closed strings below; a
 * caught throwable is discarded, never logged.
 *
 * A stack whose store is not an `IngestStore` keeps the honest M1 501 — the ONLY place 501 may
 * remain, and only for such test stacks (production PgStore implements IngestStore).
 */
object ServerIngest:

  /** Producer body bound: 1 MiB inclusive (Python `read_json(1048576)` parity). */
  val MaxBodyBytes: Int = 1048576

  /** Plausible-overflow drain bound: a declared size up to `MaxBodyBytes + 64 KiB` is DRAINED
   *  (bounded bytes + bounded time) before the 413 so the producer reliably sees the verdict;
   *  larger declared sizes are never trusted (immediate 413 + close). */
  val OverflowDrainBoundBytes: Long = 65536L

  /** Bounded time for the plausible-overflow drain; a stalled sender gets the same 413. */
  private val OverflowDrainTimeout: FiniteDuration = 2.seconds

  def boundary(req: Request[IO], deps: ServerDeps): IO[Response[IO]] =
    authCheck(req, deps) match
      case Left(rejection) => drainAndRespond(req, rejection)
      case Right(_) =>
        deps.store match
          case store: IngestStore =>
            // Generic transport/operational safety net: a thrown body-read or pipeline error
            // becomes the retryable 503 — never a 5xx with leaked detail, never a silent drop.
            sizeGated(req, deps, store).attempt.flatMap {
              case Right(response) => IO.pure(response)
              case Left(_) => IO.pure(ingestUnavailableJson)
            }
          case _ => drainAndRespond(req, notImplementedJson)

  // ------------------------------------------------------------------ gate 1: auth

  private def authCheck(req: Request[IO], deps: ServerDeps): Either[Response[IO], Unit] =
    deps.config.ingestToken match
      case None => Left(unauthorizedJson)
      case Some(token) =>
        req.headers.get(CIString("Authorization")) match
          case None => Left(unauthorizedJson)
          // Duplicate Authorization headers: never guess which to compare — reject.
          case Some(values) if values.tail.nonEmpty => Left(unauthorizedJson)
          case Some(values) =>
            val provided = values.head.value.getBytes(StandardCharsets.UTF_8)
            val expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8)
            if MessageDigest.isEqual(expected, provided) then Right(())
            else Left(unauthorizedJson)

  // ------------------------------------------------------------------ gate 2: size

  private def sizeGated(req: Request[IO], deps: ServerDeps, store: IngestStore): IO[Response[IO]] =
    contentLength(req) match
      case Left(rejection) => IO.pure(rejection) // 400: body NOT read; connection closed
      case Right(None) =>
        // Chunked (no CL): bounded stream read; over the bound or empty => 413.
        readBounded(req.body, MaxBodyBytes.toLong + 1L).flatMap { bytes =>
          if bytes.length.toLong > MaxBodyBytes then IO.pure(payloadTooLargeJson)
          else if bytes.isEmpty then IO.pure(payloadTooLargeJson) // Python size-0 parity
          else decodeAndAccept(deps, store, bytes)
        }
      case Right(Some(declared)) =>
        if declared == 0L then IO.pure(payloadTooLargeJson)
        else if declared > MaxBodyBytes then overflowRejection(req, declared)
        else
          readBounded(req.body, declared).flatMap { bytes =>
            if bytes.length.toLong != declared then IO.pure(badRequestClosedJson) // early end
            else decodeAndAccept(deps, store, bytes)
          }

  /**
   * 413 for a DECLARED over-limit size. The verdict is immediate and storage-free (nothing is
   *  ever parsed or buffered past the bound); the only question is whether the producer can
   *  RELIABLY SEE it: closing mid-upload RSTs the sender, so a PLAUSIBLE small overflow
   *  (declared ≤ `MaxBodyBytes + OverflowDrainBoundBytes`) is DRAINED first — bounded bytes
   *  (`take(declared)` + `compile.drain`, never accumulated), bounded time (2 s; a stalled
   *  sender gets the same verdict). Implausible declared sizes are NEVER trusted: immediate
   *  413 + close (an unfinished hostile upload may RST — known limit, server/m3-ingest.md
   *  §8.3).
   */
  private def overflowRejection(req: Request[IO], declared: Long): IO[Response[IO]] =
    if declared <= MaxBodyBytes.toLong + OverflowDrainBoundBytes then
      req.body.take(declared).compile.drain.timeout(OverflowDrainTimeout).attempt
        .flatMap(_ => IO.pure(payloadTooLargeJson)) // drained / stalled / failed: same verdict
    else IO.pure(payloadTooLargeJson)

  /** Exactly-one parseable non-negative Content-Length, or the 400 rejection (body unread). */
  private def contentLength(req: Request[IO]): Either[Response[IO], Option[Long]] =
    req.headers.get(CIString("Content-Length")) match
      case None => Right(None)
      case Some(values) if values.tail.nonEmpty => Left(badRequestClosedJson)
      case Some(values) =>
        val raw = values.head.value.trim
        if raw.nonEmpty && raw.length <= 10 && raw.forall(c => c >= '0' && c <= '9') then
          Right(Some(raw.toLong))
        else Left(badRequestClosedJson)

  // ------------------------------------------------------------------ gates 3-5: body

  private def decodeAndAccept(deps: ServerDeps, store: IngestStore, bytes: Array[Byte]): IO[Response[IO]] =
    strictUtf8(bytes) match
      case None => IO.pure(badRequestJson)
      case Some(text) =>
        ProducerJson.decodeBatch(text) match
          case Left(_) => IO.pure(badRequestJson)
          case Right(batch) => acceptBatch(deps, store, batch)

  private def acceptBatch(deps: ServerDeps, store: IngestStore, batch: List[IngestEvent]): IO[Response[IO]] =
    val forestId = ForestId(deps.config.forestId)
    deps.dbPermits.permit.use(_ => IO.blocking(store.accept(forestId, batch)).attempt).flatMap {
      case Right(Right(_)) => IO.pure(acceptedNoContent)
      // Operational (scope unserviceable / DB down / thrown): generic, retryable, never 400/413
      // (the reporter quarantines ONLY on 400/413); the throwable carries NO logged data.
      case Right(Left(IngestError.UnavailableScope)) => IO.pure(ingestUnavailableJson)
      case Left(_) => IO.pure(ingestUnavailableJson)
      // Producer-shaped rejections: invalid / conflicting replay / conflicting source /
      // parent cycle / batch bounds — all 400, whole-batch quarantine (Python parity).
      case Right(Left(_)) => IO.pure(badRequestJson)
    }

  /** Strict UTF-8 decode; `None` on malformed input (Python `json.loads(bytes)` parity). */
  private def strictUtf8(bytes: Array[Byte]): Option[String] =
    try
      Some(
        StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString)
    catch case _: CharacterCodingException => None

  /**
   * Bounded byte read: at most `limit` bytes, accumulated at CHUNK level into a growing
   * byte-stream buffer (amortized-linear internal growth — no repeated full-copy concatenation,
   * no per-byte boxing), then flattened once. An early stream end yields fewer bytes (the
   * declared-length gate then rejects the mismatch).
   */
  private def readBounded(body: Stream[IO, Byte], limit: Long): IO[Array[Byte]] =
    body.take(limit).compile.foldChunks(new java.io.ByteArrayOutputStream) { (acc, chunk) =>
      val arr = chunk.toArray // one copy per chunk into the amortized buffer
      acc.write(arr, 0, arr.length)
      acc
    }.map(_.toByteArray) // single final flatten

  // ------------------------------------------------------------------ responses / hygiene

  /**
   * Consume the body BOUNDED (at most [[MaxBodyBytes]] bytes — a hostile oversized body is
   * never fully accumulated) before an early rejection, then close the connection: any
   * remainder is unread, so the connection cannot be reused safely.
   */
  private def drainAndRespond(req: Request[IO], response: Response[IO]): IO[Response[IO]] =
    req.body.take(MaxBodyBytes.toLong).compile.drain *>
      IO.pure(response.putHeaders(Connection.close))

  private def json(status: Status, body: String): Response[IO] =
    Response[IO](status).withEntity(body)
      .withHeaders(Headers(`Content-Type`(org.http4s.MediaType.application.json)))

  private val unauthorizedJson: Response[IO] =
    json(Status.Unauthorized, """{"error":"unauthorized"}""")

  /** 400 AFTER the body was fully read (UTF-8/parse/store rejections): connection reusable. */
  private val badRequestJson: Response[IO] =
    json(Status.BadRequest, """{"error":"batchRejected"}""")

  /** 400 with the body left unread (CL gate / declared-length mismatch): close the connection. */
  private val badRequestClosedJson: Response[IO] =
    badRequestJson.putHeaders(Connection.close)

  /** 413: over-limit bodies are drained ONLY within the plausible-overflow bound (never
   *  parsed/buffered); the connection is closed (Python parity; server/m3-ingest.md §8.3). */
  private val payloadTooLargeJson: Response[IO] =
    json(Status.PayloadTooLarge, """{"error":"bodyTooLarge"}""").putHeaders(Connection.close)

  private val ingestUnavailableJson: Response[IO] =
    json(Status.ServiceUnavailable, """{"error":"ingestUnavailable"}""")

  /** M1 honest fallback — ONLY for stacks whose store is not an IngestStore (test stacks). */
  private val notImplementedJson: Response[IO] =
    json(Status.NotImplemented, """{"error":"ingestNotInM1"}""")

  /** True acceptance: 204, empty body, no entity (Python `send(204, b"", ...)` parity). */
  private val acceptedNoContent: Response[IO] = Response[IO](Status.NoContent)
