package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.{Queue, Semaphore}
import cats.syntax.all.*
import com.comcast.ip4s.{Host, Port}
import darkforest.core.{ActorId, ForestStore}
import darkforest.screen.RefusalCode
import darkforest.wire.{ServerFrame, WireCodec}
import fs2.{Chunk, Stream}
import fs2.concurrent.SignallingRef
import org.http4s.{Headers, HttpApp, Method, Request, Response, ResponseCookie, SameSite, Status, Uri}
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.headers.{`Content-Type`, `Set-Cookie`}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import org.typelevel.ci.CIString

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import scala.concurrent.duration.*

/**
 * Injectable server dependencies (server/contract.md §8). One injection point for the whole
 * app: tests/harnesses substitute any [[ForestStore]] + [[ForestReads]] + [[SessionStore]];
 * production wires A's PgStore, the JDBC reads and the PG-backed sessions.
 */
final case class ServerDeps(
    store: ForestStore,
    reads: ForestReads,
    sessions: SessionStore,
    config: ServerConfig,
    dbPermits: Semaphore[IO],
    changeSignal: SignallingRef[IO, Long],
    ready: Ref[IO, Boolean],
    hub: Hub,
    peerBuckets: PeerBucketRegistry,
)

/**
 * Bounded registry of per-peer test-session rate buckets (loopback + synthetic peers only;
 * over capacity ⇒ refuse, no eviction — server/contract.md §3.1).
 */
final class PeerBucketRegistry private (
    maxPeers: Int,
    ref: Ref[IO, Map[String, TokenBucket]],
):
  def getOrCreate(peer: String): IO[Option[TokenBucket]] =
    ref.get.flatMap { buckets =>
      buckets.get(peer) match
        case Some(bucket) => IO.pure(Some(bucket))
        case None if buckets.size >= maxPeers => IO.pure(None)
        case None =>
          // Concurrent first-hits for one peer may create two buckets; last write wins —
          // harmless for the synthetic M1 bound (documented, not a correctness issue).
          TokenBucket.testSessionBucket.flatMap { bucket =>
            ref.update(_ + (peer -> bucket)).as(Some(bucket))
          }
    }

object PeerBucketRegistry:
  def create(maxPeers: Int): IO[PeerBucketRegistry] =
    Ref.of[IO, Map[String, TokenBucket]](Map.empty).map(new PeerBucketRegistry(maxPeers, _))

/** Synthetic actor whitelist aligned with A's seed (`darkforest.core.SyntheticSeed`). */
object TestActors:
  private val Allowed: Set[String] = Set(
    darkforest.core.SyntheticSeed.ana.value,
    darkforest.core.SyntheticSeed.ben.value,
    darkforest.core.SyntheticSeed.rae.value,
  )

  def normalize(candidate: String): Option[String] =
    Allowed.find(_.equalsIgnoreCase(candidate.trim))

object ServerApp:

  private val SessionCookieName = "df_session"
  private val MaxTestSessionBody = 4096
  private val ShutdownTimeout: FiniteDuration = 5.seconds

  // ------------------------------------------------------------------ app wiring

  def httpApp(wb: WebSocketBuilder2[IO], deps: ServerDeps): HttpApp[IO] =
    HttpApp[IO](req => routeRequest(req, wb, deps))

  def routeRequest(req: Request[IO], wb: WebSocketBuilder2[IO], deps: ServerDeps): IO[Response[IO]] =
    val segments = req.uri.path.segments.map(_.encoded).toList.filter(_.nonEmpty)
    (req.method, segments) match
      case (Method.GET, List("dark-forest", "live")) =>
        IO.pure(json(Status.Ok, ujson.Obj("status" -> ujson.Str("live")).render()))
      case (Method.GET, List("dark-forest", "ready")) =>
        readyResponse(deps)
      case (Method.POST, List("dark-forest", "test-session")) =>
        testSession(req, deps)
      case (Method.GET, List("dark-forest", "login")) =>
        IO.pure(html(Status.Ok, LoginHtml.render(deps.config.sessionTtlSeconds)))
      case (Method.GET, List("dark-forest")) =>
        indexOrLogin(req, deps)
      case (Method.GET, List("dark-forest", "stream")) =>
        wsUpgrade(req, wb, deps)
      case (Method.POST, List("dark-forest", "ingest")) =>
        ingestBoundary(req, deps)
      case (Method.POST, List("ingest")) =>
        ingestBoundary(req, deps)
      // Known endpoints answer 405 for a wrong method BEFORE the generic asset branch could
      // misread e.g. `GET /dark-forest/test-session` as a request for a file named "test-session".
      case (_, segs) if isKnownPath(segs) =>
        IO.pure(json(Status.MethodNotAllowed, ujson.Obj("error" -> ujson.Str("methodNotAllowed")).render()))
      case (Method.GET, "dark-forest" :: rest) if rest.nonEmpty =>
        assetResponse(rest, deps)
      case _ =>
        IO.pure(json(Status.NotFound, ujson.Obj("error" -> ujson.Str("notFound")).render()))

  private def isKnownPath(segments: List[String]): Boolean =
    segments match
      case List("dark-forest") => true
      case List("dark-forest", tail) =>
        Set("live", "ready", "login", "stream", "test-session", "ingest").contains(tail)
      case List("ingest") => true
      case _ => false

  // ------------------------------------------------------------------ readiness

  private def readyResponse(deps: ServerDeps): IO[Response[IO]] =
    deps.ready.get.flatMap {
      case true => IO.pure(json(Status.Ok, ujson.Obj("status" -> ujson.Str("ready")).render()))
      case false =>
        IO.pure(json(Status.ServiceUnavailable, ujson.Obj("status" -> ujson.Str("starting")).render()))
    }

  // ------------------------------------------------------------------ test sessions

  private def testSession(req: Request[IO], deps: ServerDeps): IO[Response[IO]] =
    OriginGuard.check(req.headers, requiredOrigin = false, deps.config.allowedHosts) match
      case Left(rejection) => respondAfterDrain(req, forbiddenOrigin(rejection))
      case Right(_) =>
        val peer = req.remote.map(remote => remote.host.toString).getOrElse("unknown")
        deps.peerBuckets.getOrCreate(peer).flatMap {
          case None => respondAfterDrain(req, tooManyRequests)
          case Some(bucket) =>
            bucket.tryConsume().flatMap {
              case false => respondAfterDrain(req, tooManyRequests)
              case true =>
                if !jsonContentType(req) then respondAfterDrain(req, supports415)
                else
                  readBoundedBody(req, MaxTestSessionBody).flatMap {
                    case None => IO.pure(payloadTooLarge)
                    case Some(bytes) =>
                      parseActor(new String(bytes, StandardCharsets.UTF_8)) match
                        case Left(message) =>
                          IO.pure(json(Status.BadRequest,
                            ujson.Obj("error" -> ujson.Str(message)).render()))
                        case Right(actor) =>
                          deps.sessions.issue(actor, deps.config.sessionTtl).map(session =>
                            sessionCookieResponse(session))
                  }
            }
        }

  private def jsonContentType(req: Request[IO]): Boolean =
    req.headers.get(CIString("Content-Type"))
      .map(_.head.value.split(";")(0).trim.toLowerCase)
      .contains("application/json")

  private def parseActor(text: String): Either[String, String] =
    scala.util.Try(ujson.read(text)) match
      case scala.util.Success(obj: ujson.Obj) =>
        if obj.value.keySet != Set("actor") then Left("expected exactly one key: actor")
        else
          obj.value.get("actor") match
            case Some(s: ujson.Str) =>
              TestActors.normalize(s.value) match
                case Some(actor) => Right(actor)
                case None => Left("unknown synthetic actor")
            case _ => Left("actor must be a string")
      case scala.util.Failure(_) => Left("expected a JSON object")
      case scala.util.Success(_) => Left("expected a JSON object")

  /** Bounded body read: never accumulates more than `max + 1` bytes. */
  private def readBoundedBody(req: Request[IO], max: Int): IO[Option[Array[Byte]]] =
    req.body.chunks
      .mapAccumulate(0) { (total, chunk) =>
        val room = max + 1 - total
        if room <= 0 then (total, Chunk.empty[Byte])
        else (total + chunk.size, chunk.take(room))
      }
      .map(_._2)
      .takeWhile(_.nonEmpty)
      .compile
      .toList
      .map { chunks =>
        val bytes = chunks.flatMap(_.toList)
        if bytes.length > max then None else Some(bytes.toArray)
      }

  private def sessionCookieResponse(session: IssuedSession): Response[IO] =
    val cookie = ResponseCookie(
      name = SessionCookieName,
      content = session.rawToken,
      maxAge = Some(session.ttlSeconds),
      path = Some("/dark-forest/"),
      sameSite = Some(SameSite.Strict),
      httpOnly = true,
    )
    val body = ujson.Obj(
      "actor" -> ujson.Str(session.actor),
      "expiresIn" -> ujson.Num(session.ttlSeconds.toDouble),
    ).render()
    Response[IO](Status.Ok)
      .withEntity(body)
      .withHeaders(Headers(
        `Content-Type`(org.http4s.MediaType.application.json),
        `Set-Cookie`(cookie),
      ))

  // ------------------------------------------------------------------ index / assets

  private def indexOrLogin(req: Request[IO], deps: ServerDeps): IO[Response[IO]] =
    sessionActorFromCookie(req, deps).flatMap {
      case Some(_) =>
        assetResponse(List("index.html"), deps).flatMap { response =>
          if response.status == Status.NotFound then
            IO.pure(json(Status.ServiceUnavailable,
              ujson.Obj("error" -> ujson.Str("assetsNotConfigured")).render()))
          else IO.pure(response)
        }
      case None =>
        IO.pure(html(Status.Ok, LoginHtml.render(deps.config.sessionTtlSeconds)))
    }

  private def assetResponse(segments: List[String], deps: ServerDeps): IO[Response[IO]] =
    deps.config.assetRoot match
      case None => IO.pure(json(Status.ServiceUnavailable,
        ujson.Obj("error" -> ujson.Str("assetsNotConfigured")).render()))
      case Some(root) =>
        AssetServer.resolve(root, segments) match
          case Some(path) => AssetServer.responseFor(path)
          case None =>
            IO.pure(json(Status.NotFound, ujson.Obj("error" -> ujson.Str("notFound")).render()))

  private def sessionActorFromCookie(req: Request[IO], deps: ServerDeps): IO[Option[String]] =
    req.cookies.find(_.name == SessionCookieName) match
      case None => IO.pure(None)
      case Some(cookie) => deps.sessions.resolve(cookie.content)

  // ------------------------------------------------------------------ WebSocket upgrade

  private def wsUpgrade(req: Request[IO], wb: WebSocketBuilder2[IO], deps: ServerDeps): IO[Response[IO]] =
    OriginGuard.check(req.headers, requiredOrigin = true, deps.config.allowedHosts) match
      case Left(rejection) => IO.pure(forbiddenOrigin(rejection))
      case Right(_) =>
        sessionActorFromCookie(req, deps).flatMap {
          case None =>
            // Upgrade completes, then `refuse unauthenticated` + close (browser/contract.md §6).
            wb.withOnNonWebSocketRequest(IO.pure(badRequestJson("expected a WebSocket upgrade")))
              .build(
                send = Stream.emit(WebSocketFrame.Text(
                  WireCodec.encodeServer(ServerFrame.Refuse(RefusalCode.Unauthenticated)))),
                receive = frames => frames.evalMap(_ => IO.unit),
              )
          case Some(actorName) =>
            authenticatedUpgrade(wb, deps, ActorId(actorName))
        }

  private def authenticatedUpgrade(
      wb: WebSocketBuilder2[IO],
      deps: ServerDeps,
      actor: ActorId,
  ): IO[Response[IO]] =
    for
      connId <- IO(java.util.UUID.randomUUID().toString)
      bucket <- TokenBucket.wsFrameBucket
      outbound <- Queue.bounded[IO, Option[WebSocketFrame]](WsLimits.OutboundQueueDepth)
      session <- WsSession.create(connId, actor, deps, outbound, bucket)
      response <- wb.withDefragment(false).withFilterPingPongs(true)
        .build(
          send = Stream.repeatEval(outbound.take).unNoneTerminate.concurrently(session.pollStream),
          receive = frames => session.receivePipe(frames).onFinalize(session.onConnectionEnd),
        )
      _ <- deps.hub.register(HubEntry(connId, actor.value, session.terminate(CloseCodes.Normal)))
    yield response

  // ------------------------------------------------------------------ M1 ingest boundary

  /**
   * The producer `POST /ingest` contract (1–500 events, 1 MiB, 204) is M3 scope. M1 answers
   * honestly: 401 without the configured producer credential, 501 with it — never accept and
   * silently drop events.
   */
  private def ingestBoundary(req: Request[IO], deps: ServerDeps): IO[Response[IO]] =
    discardBody(req) *>
      (deps.config.ingestToken match
        case None => IO.pure(unauthorizedJson)
        case Some(token) =>
          val expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8)
          val provided = req.headers.get(CIString("Authorization"))
            .map(_.head.value)
            .getOrElse("")
            .getBytes(StandardCharsets.UTF_8)
          if MessageDigest.isEqual(expected, provided) then IO.pure(notImplementedJson)
          else IO.pure(unauthorizedJson))

  // ------------------------------------------------------------------ responses

  private def json(status: Status, body: String): Response[IO] =
    Response[IO](status).withEntity(body)
      .withHeaders(Headers(`Content-Type`(org.http4s.MediaType.application.json)))

  private def html(status: Status, body: String): Response[IO] =
    Response[IO](status).withEntity(body)
      .withHeaders(Headers(`Content-Type`(org.http4s.MediaType.text.html)))

  private def forbiddenOrigin(rejection: OriginRejection): Response[IO] =
    json(Status.Forbidden,
      ujson.Obj("error" -> ujson.Str("forbiddenOrigin"), "reason" -> ujson.Str(rejection.toString)).render())

  private def badRequestJson(message: String): Response[IO] =
    json(Status.BadRequest, ujson.Obj("error" -> ujson.Str(message)).render())

  private val tooManyRequests: Response[IO] =
    json(Status.TooManyRequests, ujson.Obj("error" -> ujson.Str("rateLimited")).render())

  private val supports415: Response[IO] =
    json(Status.UnsupportedMediaType, ujson.Obj("error" -> ujson.Str("jsonOnly")).render())

  private val payloadTooLarge: Response[IO] =
    json(Status.PayloadTooLarge, ujson.Obj("error" -> ujson.Str("bodyTooLarge")).render())

  private val unauthorizedJson: Response[IO] =
    json(Status.Unauthorized, ujson.Obj("error" -> ujson.Str("unauthorized")).render())

  /**
   * Read and discard the request body before an early error response. If the body is left unread
   * and the connection is closed, the OS sends a TCP RST (unread data in the receive buffer),
   * which can abort the client's in-flight response read — observed as "Connection reset" on the
   * 401/403/429/415 paths. The drain discards (never accumulates) the bytes.
   */
  private def discardBody(req: Request[IO]): IO[Unit] =
    req.body.compile.drain

  private def respondAfterDrain(req: Request[IO], response: Response[IO]): IO[Response[IO]] =
    discardBody(req) *> IO.pure(response)

  private val notImplementedJson: Response[IO] =
    json(Status.NotImplemented, ujson.Obj("error" -> ujson.Str("ingestNotInM1")).render())

  // ------------------------------------------------------------------ server lifecycle

  /** Bind the single loopback listener; returns the actually bound port (0 ⇒ OS-assigned). */
  def start(deps: ServerDeps, hub: Hub): Resource[IO, Int] =
    val host = Host.fromString(deps.config.bindHost)
      .getOrElse(throw new IllegalStateException("bind host is validated by ServerConfig"))
    val port = Port.fromInt(deps.config.port)
      .getOrElse(throw new IllegalStateException("port is validated by ServerConfig"))
    (Resource.make(IO.unit)(_ => hub.shutdownAll) *>
      EmberServerBuilder.default[IO]
        .withHost(host)
        .withPort(port)
        .withHttpWebSocketApp(wb => httpApp(wb, deps))
        .withShutdownTimeout(ShutdownTimeout)
        .build)
        .evalTap(_ => deps.ready.set(true))
        .map(server => server.address.getPort)

object WsLimits:
  /** Bounded outbound queue per connection (~1 MiB class of frames; stalled readers are cut). */
  val OutboundQueueDepth: Int = 256

  /** Best-effort drain bound when closing a socket whose reader stopped reading. */
  val TerminateDrainTimeout: FiniteDuration = 5.seconds
