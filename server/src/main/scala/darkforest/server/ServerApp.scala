package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Semaphore
import cats.syntax.all.*
import com.comcast.ip4s.{Host, Port}
import darkforest.core.{ActorId, ForestStore}
import darkforest.screen.RefusalCode
import darkforest.wire.{ServerFrame, WireCodec}
import fs2.{Chunk, Stream}
import fs2.concurrent.SignallingRef
import org.http4s.{Header, Headers, HttpApp, Method, Request, Response, ResponseCookie, SameSite, Status, Uri}
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.headers.{`Content-Type`, `Set-Cookie`}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import org.typelevel.ci.CIString

import java.nio.charset.StandardCharsets
import java.nio.file.Files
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
    /**
     * M2 progressive runtime holder (M2 addition; defaulted so every M1 construction
     * site keeps compiling). `ServerApp.start` populates it BEFORE binding when the
     * injected store is a `ForestReadStore`; M1 stacks leave it empty and never send
     * `m2.supported`.
     */
    m2Runtime: M2RuntimeHolder = new M2RuntimeHolder,
    /**
     * M5 PRIVATE RUNTIME (server/m5-private.md): `Some` ONLY when the app was wired by
     * `darkforest.server.PrivateMain` — every gate below then switches to the strict private
     * behavior (strict Host/Origin, removed dev/synthetic routes, authenticated index/assets,
     * injected bounded readiness). `None` (the default) is the frozen M1–M4 loopback/synthetic
     * behavior, byte-identical: `Main` and every M1–M4 test stack never sets this field.
     */
    privateRuntime: Option[PrivateRuntime] = None,
    /**
     * M5 ISOLATED DEMO (server/m5-demo.md): `Some` ONLY when `Main` wired the app with
     * `DF_DEMO_MODE=synthetic` — the in-memory demo binding registry behind the demo
     * routes. `None` (the default) is the frozen behavior: the demo route cases in the
     * frozen table are gated on BOTH this registry AND `config.demoModeEnabled`, so an
     * unset registry can never serve demo APIs. The private runtime never populates it
     * and its route table never reaches the demo cases (fail closed).
     */
    demoBindings: Option[DemoBindingRegistry] = None,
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
    deps.privateRuntime match
      case Some(runtime) => privateRouteRequest(req, wb, deps, runtime)
      case None          => frozenRouteRequest(req, wb, deps)

  /**
   * FROZEN M1–M4 route table (server/contract.md §2): the EXACT pre-M5 behavior, unchanged
   * whenever no private runtime is present (the default for `Main` and every M1–M4 stack).
   */
  private def frozenRouteRequest(req: Request[IO], wb: WebSocketBuilder2[IO], deps: ServerDeps): IO[Response[IO]] =
    val segments = req.uri.path.segments.map(_.encoded).toList.filter(_.nonEmpty)
    // M5 isolated demo (server/m5-demo.md §3): the demo cases exist ONLY when the explicit
    // mode is active AND the registry was wired (Main does both together). With demo mode
    // disabled every demo path falls through to the FROZEN behavior below (the asset branch
    // 404s — the shell is server-rendered, never a file). The private runtime never reaches
    // this table at all.
    val demoOn = deps.config.demoModeEnabled && deps.demoBindings.isDefined
    (req.method, segments) match
      case (Method.GET, List("dark-forest", "live")) =>
        IO.pure(json(Status.Ok, ujson.Obj("status" -> ujson.Str("live")).render()))
      case (Method.GET, List("dark-forest", "ready")) =>
        readyResponse(deps)
      case (Method.POST, List("dark-forest", "test-session")) =>
        testSession(req, deps)
      case (Method.GET, List("dark-forest", "m2-metrics")) =>
        // Synthetic-only, numeric-only measurements for ./verify scale (no ids/payloads).
        IO.pure(json(Status.Ok, M2Metrics.snapshotJson.render()))
      case (Method.GET, List("dark-forest", "m2-routing-metrics")) =>
        // SEPARATE internal routing-observability axis (slot m2-C-invalidation-1212): numeric-only
        // counters for conservative candidate routing. The 24 public m2-metrics keys stay
        // byte-identical; F consumes this dedicated loopback route (no ids/payloads/heads). A
        // wrong method on this known path answers 405 via the isKnownPath branch below.
        IO.pure(json(Status.Ok, M2RoutingMetrics.snapshotJson.render()))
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
      // ---- M5 isolated demo (server/m5-demo.md §3; demo mode disabled => not matched) ----
      case (Method.GET, List("dark-forest", "demo")) if demoOn =>
        demoShellResponse(deps)
      case (Method.POST, List("dark-forest", "demo", "session")) if demoOn =>
        demoSessionExchange(req, deps)
      case (Method.GET, List("dark-forest", "demo", "stream")) if demoOn =>
        demoWsUpgrade(req, wb, deps)
      // Known endpoints answer 405 for a wrong method BEFORE the generic asset branch could
      // misread e.g. `GET /dark-forest/test-session` as a request for a file named "test-session".
      case (_, segs) if isKnownPath(segs) =>
        IO.pure(json(Status.MethodNotAllowed, ujson.Obj("error" -> ujson.Str("methodNotAllowed")).render()))
      case (_, segs) if demoOn && isDemoKnownPath(segs) =>
        IO.pure(json(Status.MethodNotAllowed, ujson.Obj("error" -> ujson.Str("methodNotAllowed")).render()))
      // L3: whenever the demo surface is INACTIVE — mode absent OR registry absent (the
      // gate is config AND registry) — EVERY /dark-forest/demo* path and method answers
      // 404 THROUGH respondAfterDrain BEFORE the asset fallback: the drained body keeps
      // strict HTTP clients (POST with a body included) from aborting mid-response (the
      // documented RST family), and NO asset/picker fallback ever exists for the demo
      // subtree. With demo mode ON the demo cases above and the 405 discipline above
      // already own the contract paths; this case only catches their residue.
      case (_, segs) if segs.startsWith(List("dark-forest", "demo")) =>
        respondAfterDrain(req,
          json(Status.NotFound, ujson.Obj("error" -> ujson.Str("notFound")).render()))
      case (Method.GET, "dark-forest" :: rest) if rest.nonEmpty =>
        assetResponse(rest, deps)
      case _ =>
        IO.pure(json(Status.NotFound, ujson.Obj("error" -> ujson.Str("notFound")).render()))

  private def isKnownPath(segments: List[String]): Boolean =
    segments match
      case List("dark-forest") => true
      case List("dark-forest", tail) =>
        Set("live", "ready", "login", "stream", "test-session", "ingest", "m2-metrics",
          "m2-routing-metrics").contains(tail)
      case List("ingest") => true
      case _ => false

  /** Demo-known paths for the 405 discipline (only consulted when demo mode is ON). */
  private def isDemoKnownPath(segments: List[String]): Boolean =
    segments match
      case List("dark-forest", "demo") => true
      case List("dark-forest", "demo", "session") => true
      case List("dark-forest", "demo", "stream") => true
      case _ => false

  // ------------------------------------------------------------------ M5 private runtime routing

  /**
   * PRIVATE runtime route table (server/m5-private.md §3) — reached ONLY when
   * [[ServerDeps.privateRuntime]] is present. Deviations from the frozen table, all
   * fail-closed:
   *  - the strict Host/Origin gate runs on EVERY app route (the WS upgrade re-checks with a
   *    REQUIRED same-origin `https://<Host>` Origin inside [[wsUpgrade]]); the health probes
   *    `live`/`ready` are the documented exception — PUBLIC INSIDE the isolated network (E
   *    probes them; they disclose only a closed status);
   *  - `test-session`, `login`, `m2-metrics`, `m2-routing-metrics` are REMOVED: 404 for every
   *    method (no session issuance, no login page, no diagnostics — never a bypass);
   *  - the index AND every asset require an authenticated session cookie: unauthenticated =>
   *    401 (no login HTML is ever rendered here);
   *  - `ready` answers from the INJECTED bounded readiness probe (PG reachability + migration
   *    bookkeeping; 503 on failure);
   *  - `live` and the ingest boundary are otherwise the frozen handlers (ingest mutations are
   *    mode-gated at the store fence and the token gate, NOT here).
   */
  private def privateRouteRequest(req: Request[IO], wb: WebSocketBuilder2[IO], deps: ServerDeps, runtime: PrivateRuntime): IO[Response[IO]] =
    val segments = req.uri.path.segments.map(_.encoded).toList.filter(_.nonEmpty)
    (req.method, segments) match
      // Health probes: PUBLIC INSIDE the isolated network (bounded closed statuses only).
      case (Method.GET, List("dark-forest", "live")) =>
        IO.pure(json(Status.Ok, ujson.Obj("status" -> ujson.Str("live")).render()))
      case (Method.GET, List("dark-forest", "ready")) =>
        privateReadyResponse(runtime)
      case _ =>
        originGate(req, deps, requiredOrigin = false) match
          case Left(rejection) => IO.pure(rejection)
          case Right(_) =>
            (req.method, segments) match
              case (Method.GET, List("dark-forest", "stream")) =>
                privateWsUpgrade(req, wb, deps)
              case (Method.POST, List("dark-forest", "ingest")) | (Method.POST, List("ingest")) =>
                ingestBoundary(req, deps)
              case (Method.GET, List("dark-forest")) =>
                privateIndex(req, deps)
              // Known dev/synthetic routes are REMOVED: 404 for every method (no oracle).
              // POST-capable refusals drain the request body first (the frozen `respondAfterDrain`
              // discipline): an undrained body breaks strict HTTP clients mid-response.
              case (_, List("dark-forest", tail)) if PrivateRemovedTails.contains(tail) =>
                respondAfterDrain(req, json(Status.NotFound, ujson.Obj("error" -> ujson.Str("notFound")).render()))
              // M5 isolated demo (server/m5-demo.md §1): EVERY /dark-forest/demo* path is
              // 404 for every method in the private runtime — the demo surface never exists
              // here (no shell, no exchange, no stream, no picker fallback). Additive
              // fail-closed hardening: no D4 route behavior changes.
              case (_, segs) if segs.startsWith(List("dark-forest", "demo")) =>
                respondAfterDrain(req, json(Status.NotFound, ujson.Obj("error" -> ujson.Str("notFound")).render()))
              case (_, segs) if isPrivateKnownPath(segs) =>
                respondAfterDrain(req, json(Status.MethodNotAllowed, ujson.Obj("error" -> ujson.Str("methodNotAllowed")).render()))
              case (Method.GET, "dark-forest" :: rest) if rest.nonEmpty =>
                privateAssetResponse(rest, req, deps)
              case _ =>
                respondAfterDrain(req, json(Status.NotFound, ujson.Obj("error" -> ujson.Str("notFound")).render()))

  /** Known dev/synthetic tail names REMOVED in the private runtime (404 for every method).
   *  M5 demo (server/m5-demo.md §1): `demo` joins the removed set — the private runtime
   *  NEVER serves the demo shell or any picker fallback (deeper demo tails fall through
   *  to the generic 404 below). */
  private val PrivateRemovedTails: Set[String] =
    Set("test-session", "login", "m2-metrics", "m2-routing-metrics", "demo")

  private def isPrivateKnownPath(segments: List[String]): Boolean =
    segments match
      case List("dark-forest") => true
      case List("dark-forest", tail) => Set("live", "ready", "stream", "ingest").contains(tail)
      case List("ingest") => true
      case _ => false

  /** Bounded readiness: the INJECTED probe decides 200/503 (closed bodies; no SQL detail). */
  private def privateReadyResponse(runtime: PrivateRuntime): IO[Response[IO]] =
    runtime.readiness.flatMap {
      case true => IO.pure(json(Status.Ok, ujson.Obj("status" -> ujson.Str("ready")).render()))
      case false => IO.pure(json(Status.ServiceUnavailable, ujson.Obj("status" -> ujson.Str("unavailable")).render()))
    }

  /**
   * M5-D4: the PRIVATE session gate — ONE validated, bounded external gateway lookup
   * returning (actor, MANDATORY unexpired expiry) ATOMICALLY ([[PrivateGatewaySessionResolver.verify]]).
   * Cookie strictness (fail closed, anonymous on ANY anomaly — no authenticated frames):
   *  - the request must NOT combine multiple `Cookie` header fields (duplicate Cookie
   *    headers are malformed — refused, never merged);
   *  - EXACTLY ONE `df_session` cookie (missing/duplicate/empty/oversized/malformed =>
   *    anonymous);
   *  - the token goes to the gateway resolver in ONE call: no separate expiry lookup (a
   *    second lookup could fail or see a revoked row between the two — the old fail-open
   *    condition produced an unbounded WS), and NO fallback store: if the wired session
   *    store is not the gateway resolver, the answer is anonymous.
   * SQL/null/malformed handling is closed: ANY error => None (no leak, no default).
   */
  private def privateSessionPair(req: Request[IO], deps: ServerDeps): IO[Option[(String, java.time.Instant)]] =
    val cookieHeaderCount = req.headers.get(CIString("Cookie")).map(_.toList.length).getOrElse(0)
    val dfSessionCookies = req.cookies.filter(_.name == SessionCookieName)
    if cookieHeaderCount > 1 || dfSessionCookies.length > 1 then IO.pure(None)
    else
      dfSessionCookies match
        case Nil => IO.pure(None)
        case cookie :: Nil =>
          deps.sessions match
            case gateway: PrivateGatewaySessionResolver => gateway.verify(cookie.content)
            case _                                      => IO.pure(None) // no fallback store

  /**
   * M5-D4: the PRIVATE WS upgrade — the frozen origin gate + the ONE atomic gateway
   * verification; the expiry is MANDATORY from the single result (there is NO
   * authenticated branch without expiry, so the session-bounded `sessionLiveGate` can
   * never see an unbounded socket). Anonymous/invalid/ambiguous cookies take the frozen
   * unauthenticated flow (upgrade completes, `Refuse(unauthenticated)`, close) — NO
   * authenticated frames on error. The frozen `wsUpgrade` (M1–M4) is UNCHANGED.
   */
  private def privateWsUpgrade(req: Request[IO], wb: WebSocketBuilder2[IO], deps: ServerDeps): IO[Response[IO]] =
    originGate(req, deps, requiredOrigin = true) match
      case Left(rejection) => IO.pure(rejection)
      case Right(_) =>
        privateSessionPair(req, deps).flatMap {
          case None =>
            // Anonymous / invalid / ambiguous cookie: the frozen unauthenticated flow.
            wb.withOnNonWebSocketRequest(IO.pure(badRequestJson("expected a WebSocket upgrade")))
              .build(
                send = Stream.emit(WebSocketFrame.Text(
                  WireCodec.encodeServer(ServerFrame.Refuse(RefusalCode.Unauthenticated)))),
                receive = frames => frames.evalMap(_ => IO.unit),
              )
          case Some((actorName, expiry)) =>
            // M8 D4 + M9 [DF-M9-LIVE-CREATE]: the revocation revalidation callback is wired
            // in the READONLY and PLANT live modes ONLY — shadow/serve keep the frozen None
            // composition. A FRESH lookup (IO.defer) against the EXTERNAL gateway on the
            // SAME upgrade request runs at EVERY gated outbound dequeue (the keepalive Ping
            // rides the SAME takeOutbound buffer, so an idle socket is re-checked every
            // keepalive cadence too — NO extra timer). Valid ONLY for the STRICTLY SAME
            // actor AND MANDATORY EXPIRY EQUALITY with the value attached at upgrade (a
            // rotated/revoked/missing row breaks it; the resolver enforces expiry +
            // revocation SQL-side and re-checks expiry app-side). ANY error fails closed
            // (false => one sequential cut: the terminal refusal + the session cut — no
            // authenticated data is released).
            // M9: plant sockets thread the SAME callback into WsSession as well
            // (`commandRevalidate`): a revoked socket NEVER executes a command even before
            // any outbound frame — the command path rechecks AFTER the permit wait,
            // IMMEDIATELY before the effect (the revalidation takes NO db permit — its
            // gateway lookup rides its own pool connection; no permit deadlock).
            // NOTE: plant resolves through the SAME plain gateway resolver as shadow/serve
            // (the mirror-bound variant is READONLY-only) — the revalidation is the
            // actor+expiry equality cut, nothing mirror-specific. M8 readonly keeps its
            // frozen OUTBOUND-only composition (no commandRevalidate).
            deps.privateRuntime match
              case Some(runtime)
                  if runtime.mode == PrivateMode.Readonly || runtime.mode == PrivateMode.Plant =>
                val revalidate: IO[Boolean] = IO.defer {
                  privateSessionPair(req, deps).flatMap {
                    case None => IO.pure(false)
                    case Some((revalidatedActor, revalidatedExpiry)) =>
                      IO.pure(revalidatedActor == actorName && revalidatedExpiry == expiry)
                  }.handleError(_ => false)
                }
                if runtime.mode == PrivateMode.Plant then
                  authenticatedUpgrade(wb, deps, ActorId(actorName), Some(expiry),
                    Some(revalidate), commandRevalidate = Some(revalidate))
                else
                  authenticatedUpgrade(wb, deps, ActorId(actorName), Some(expiry), Some(revalidate))
              case _ =>
                authenticatedUpgrade(wb, deps, ActorId(actorName), Some(expiry))
        }

  /**
   * Index: authenticated => the index asset (404 => honest 503); unauthenticated => 401.
   * M8 D2: in the `readonly` live mode the authenticated index is served WITH the injected
   * trusted bootstrap attributes (data-readonly / data-canvas-origin; fail closed — see
   * [[privateReadonlyIndex]]). M9 [DF-M9-LIVE-CREATE]: the `plant` mode serves the SAME
   * authenticated root index WITH the plant bootstrap attributes (data-m9-plant /
   * data-canvas-origin; fail closed — see [[privatePlantIndex]]); EVERY other mode keeps
   * the frozen asset behavior byte-identical. The SAME handler covers `/dark-forest` and
   * `/dark-forest/` (empty path segments are filtered before routing, so both collapse
   * here — NO alias).
   */
  private def privateIndex(req: Request[IO], deps: ServerDeps): IO[Response[IO]] =
    privateSessionPair(req, deps).flatMap {
      case None => IO.pure(unauthorizedJson)
      case Some(_) =>
        deps.privateRuntime match
          case Some(runtime) if runtime.mode == PrivateMode.Readonly =>
            privateReadonlyIndex(deps, runtime)
          case Some(runtime) if runtime.mode == PrivateMode.Plant =>
            privatePlantIndex(deps, runtime)
          case _ =>
            assetResponse(List("index.html"), deps).flatMap { response =>
              if response.status == Status.NotFound then
                IO.pure(json(Status.ServiceUnavailable,
                  ujson.Obj("error" -> ujson.Str("assetsNotConfigured")).render()))
              else IO.pure(response)
            }
    }

  /**
   * Assets are private too: unauthenticated => 401 (no disclosure of ANY asset, ever).
   * M8 D2: the readonly index is ALSO injected when requested by its explicit asset path
   * (`/dark-forest/index.html`) — the SAME injection surface, NO alias route. M9: the
   * plant index gets the SAME treatment at the SAME two surfaces ONLY — NO other path.
   */
  private def privateAssetResponse(segments: List[String], req: Request[IO], deps: ServerDeps): IO[Response[IO]] =
    privateSessionPair(req, deps).flatMap {
      case None => IO.pure(unauthorizedJson)
      case Some(_) =>
        deps.privateRuntime match
          case Some(runtime)
            if runtime.mode == PrivateMode.Readonly && segments == List("index.html") =>
            privateReadonlyIndex(deps, runtime)
          case Some(runtime)
            if runtime.mode == PrivateMode.Plant && segments == List("index.html") =>
            privatePlantIndex(deps, runtime)
          case _ => assetResponse(segments, deps)
    }

  /**
   * M8 D2 readonly index delivery: reads the index asset, injects the trusted bootstrap
   * attributes into the #dark-forest-root mount marker EXACTLY ONCE ([[PrivateReadonlyIndex]])
   * and answers text/html with NO-STORE (plus nosniff/DENY, mirroring the asset discipline).
   * EVERY anomaly fails closed with the closed 503 body (NO raw asset, NO partial injection,
   * NO origin echo): missing canvas origin, missing/unreadable asset, malformed UTF-8,
   * missing/duplicate mount marker.
   */
  private def privateReadonlyIndex(deps: ServerDeps, runtime: PrivateRuntime): IO[Response[IO]] =
    (runtime.canvasOrigin, deps.config.assetRoot) match
      case (Some(origin), Some(root)) =>
        AssetServer.resolve(root, List("index.html")) match
          case None => IO.pure(readonlyIndexRefused)
          case Some(path) =>
            IO.blocking(Files.readAllBytes(path)).attempt.flatMap {
              case Left(_) => IO.pure(readonlyIndexRefused)
              case Right(bytes) =>
                PrivateReadonlyIndex.render(bytes, origin.origin) match
                  case None => IO.pure(readonlyIndexRefused)
                  case Some(html) =>
                    IO.pure(Response[IO](Status.Ok)
                      .withEntity(html)
                      .withHeaders(Headers(
                        `Content-Type`(org.http4s.MediaType.text.html),
                        Header.Raw(CIString("X-Content-Type-Options"), "nosniff"),
                        Header.Raw(CIString("X-Frame-Options"), "DENY"),
                        Header.Raw(CIString("Cache-Control"), "no-store"),
                      )))
            }
      case _ => IO.pure(readonlyIndexRefused)

  private val readonlyIndexRefused: Response[IO] =
    json(Status.ServiceUnavailable,
      ujson.Obj("error" -> ujson.Str("readonlyIndexRefused")).render())

  /**
   * M9 [DF-M9-LIVE-CREATE] plant index delivery: the EXACT [[privateReadonlyIndex]]
   * discipline (same strict mount marker, same fail-closed 503, same header set) but the
   * injected bootstrap attributes are `data-m9-plant="true"` + `data-canvas-origin`
   * (NOT data-readonly). Reached ONLY from the authenticated private plant index surfaces
   * (`/dark-forest`, `/dark-forest/` and the explicit `/dark-forest/index.html` asset;
   * NO other path, NO alias route). The canvas origin is the runtime's injected trusted
   * authority ([[PrivateRuntime.canvasOrigin]]); ANY anomaly fails closed with the closed
   * 503 body (NO raw asset, NO partial injection, NO origin echo).
   */
  private def privatePlantIndex(deps: ServerDeps, runtime: PrivateRuntime): IO[Response[IO]] =
    (runtime.canvasOrigin, deps.config.assetRoot) match
      case (Some(origin), Some(root)) =>
        AssetServer.resolve(root, List("index.html")) match
          case None => IO.pure(plantIndexRefused)
          case Some(path) =>
            IO.blocking(Files.readAllBytes(path)).attempt.flatMap {
              case Left(_) => IO.pure(plantIndexRefused)
              case Right(bytes) =>
                PrivateReadonlyIndex.renderPlant(bytes, origin.origin) match
                  case None => IO.pure(plantIndexRefused)
                  case Some(html) =>
                    IO.pure(Response[IO](Status.Ok)
                      .withEntity(html)
                      .withHeaders(Headers(
                        `Content-Type`(org.http4s.MediaType.text.html),
                        Header.Raw(CIString("X-Content-Type-Options"), "nosniff"),
                        Header.Raw(CIString("X-Frame-Options"), "DENY"),
                        Header.Raw(CIString("Cache-Control"), "no-store"),
                      )))
            }
      case _ => IO.pure(plantIndexRefused)

  private val plantIndexRefused: Response[IO] =
    json(Status.ServiceUnavailable,
      ujson.Obj("error" -> ujson.Str("plantIndexRefused")).render())

  // M5-D2: `PrivateOriginRejection` is a TOP-LEVEL enum in OriginGuard.scala (not nested in
  // `object OriginGuard`) — the reference must match the declaration.
  private def privateOriginRejection(rejection: PrivateOriginRejection): Response[IO] =
    json(Status.Forbidden,
      ujson.Obj("error" -> ujson.Str("forbiddenOrigin"), "reason" -> ujson.Str(rejection.toString)).render())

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

  // ------------------------------------------------------------------ M5 isolated demo

  /**
   * M5 ISOLATED DEMO (server/m5-demo.md §3). The three demo handlers below are reached
   * ONLY from the frozen table's demo cases — gated on `config.demoModeEnabled` AND the
   * wired [[DemoBindingRegistry]] — and NEVER from the private table. NOT authentication:
   * an isolated mock demo identity for the Dark Forest demo only (external IdP deferred).
   */

  /** §3.1: the server-rendered demo shell with the mount marker. */
  private def demoShellResponse(deps: ServerDeps): IO[Response[IO]] =
    deps.config.assetRoot match
      case None => IO.pure(json(Status.ServiceUnavailable,
        ujson.Obj("error" -> ujson.Str("assetsNotConfigured")).render()))
      case Some(_) => IO.pure(html(Status.Ok, DemoShellHtml.render()))

  /** §3.2: the strict binding exchange. Origin-guarded (required), per-peer bounded,
   *  JSON-only, ≤ 512 bytes, EXACTLY one key `account` from the allowlist — extra fields
   *  (role/actor injection) are impossible by construction. The binding token rides ONLY
   *  in the response body (never a URL, never a log, never a cookie). */
  private def demoSessionExchange(req: Request[IO], deps: ServerDeps): IO[Response[IO]] =
    originGate(req, deps, requiredOrigin = true) match
      case Left(rejection) => respondAfterDrain(req, rejection)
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
                  readBoundedBody(req, DemoSessionExchange.MaxBodyBytes).flatMap {
                    case None => IO.pure(payloadTooLarge)
                    case Some(bytes) =>
                      val text = new String(bytes, StandardCharsets.UTF_8)
                      // L2 hardening: ujson COLLAPSES duplicate member names, so the
                      // raw text is checked for duplicate object keys BEFORE the parsed
                      // shape check — a repeated `account` key can never slip through
                      // the exact-keySet validation.
                      if DemoBodyGuard.hasDuplicateObjectKeys(text) then
                        IO.pure(json(Status.BadRequest,
                          ujson.Obj("error" -> ujson.Str("badRequest")).render()))
                      else
                        parseDemoAccount(text) match
                          case Left(_) =>
                            // Closed category only: the raw body is never echoed.
                            IO.pure(json(Status.BadRequest,
                              ujson.Obj("error" -> ujson.Str("badRequest")).render()))
                          case Right(account) =>
                            deps.demoBindings match
                              case None => IO.pure(json(Status.NotFound,
                                ujson.Obj("error" -> ujson.Str("notFound")).render()))
                              case Some(registry) =>
                                registry.issue(account).map { binding =>
                                  // L3 fix: `putHeaders` APPENDS — `withHeaders` REPLACES
                                  // the whole header set and would clobber the
                                  // application/json Content-Type set by `json()`. The
                                  // BINDING response keeps application/json AND carries
                                  // no-store (a ticket is never cached) + nosniff.
                                  json(Status.Ok, ujson.Obj(
                                    "binding" -> ujson.Str(binding.rawToken),
                                    "account" -> ujson.Str(account.choice),
                                    "actor" -> ujson.Str(account.actor.value),
                                    "role" -> ujson.Str(account.roleLabel),
                                    "expiresIn" -> ujson.Num(binding.ttlSecondsRemaining.toDouble),
                                  ).render())
                                    .putHeaders(
                                      Header.Raw(CIString("Cache-Control"), "no-store"),
                                      Header.Raw(CIString("X-Content-Type-Options"), "nosniff"),
                                    )
                                }
                  }
            }
        }

  /** STRICT demo exchange body: a JSON object with EXACTLY one key `account`, value the
   *  exact case-sensitive allowlist choice. Malformed input answers a CLOSED 400 (the raw
   *  body is never echoed). */
  private def parseDemoAccount(text: String): Either[String, DemoAccounts.DemoAccount] =
    scala.util.Try(ujson.read(text)) match
      case scala.util.Success(obj: ujson.Obj) =>
        if obj.value.keySet != Set("account") then Left("expected exactly one key: account")
        else
          obj.value.get("account") match
            case Some(s: ujson.Str) =>
              DemoAccounts.resolve(s.value) match
                case Some(account) => Right(account)
                case None => Left("unknown demo account")
            case _ => Left("account must be a string")
      case scala.util.Failure(_) => Left("expected a JSON object")
      case scala.util.Success(_) => Left("expected a JSON object")

  /**
   * §3.3: the dedicated demo WS upgrade. The actor is resolved SERVER-SIDE from the
   * ephemeral `Sec-WebSocket-Protocol` subprotocol channel ONLY — exactly one header
   * value, strict `dfdemo-` + 32 lowercase hex grammar, in-memory registry lookup, MANDATORY
   * expiry. Missing/duplicate/malformed/unknown/expired ⇒ 401 BEFORE any upgrade. There is
   * NO cookie fallback and NO label fallback: a `df_session` cookie on this path is
   * IGNORED. The selected subprotocol is echoed in the 101 (http4s Ember emits the
   * builder's `ctx.headers`, so the raw response header is added here — the frozen normal
   * socket path never calls `withHeaders` and is untouched).
   */
  private def demoWsUpgrade(req: Request[IO], wb: WebSocketBuilder2[IO], deps: ServerDeps): IO[Response[IO]] =
    originGate(req, deps, requiredOrigin = true) match
      case Left(rejection) => IO.pure(rejection)
      case Right(_) =>
        val protocolHeaders =
          req.headers.get(CIString("Sec-WebSocket-Protocol")).map(_.toList.map(_.value)).getOrElse(Nil)
        protocolHeaders match
          case Nil => IO.pure(demoBindingRequired)
          case _ :: _ :: _ => IO.pure(demoBindingRequired) // duplicates: refused, never merged
          case value :: Nil =>
            // GRAMMAR GATE first (strict: `dfdemo-` + 32 lowercase hex). The REGISTRY KEY
            // is the RAW subprotocol value: `issue` stores sha256 of the FULL raw token
            // (`dfdemo-...`), so the lookup MUST use the raw value — parseSubprotocol's
            // Some(body) is only the grammar proof, NOT the key (L2 fix: resolving the
            // prefix-STRIPPED body could never match an issued entry — every upgrade 401'd).
            DemoBinding.parseSubprotocol(value) match
              case None => IO.pure(demoBindingRequired)
              case Some(_) =>
                deps.demoBindings match
                  case None => IO.pure(demoBindingRequired)
                  case Some(registry) =>
                    registry.resolve(value).flatMap {
                      case None => IO.pure(demoBindingRequired)
                      case Some(binding) =>
                        val actor = binding.account.actor
                        val expiry = Some(binding.expiresAt)
                        val selected =
                          Header.Raw(CIString("Sec-WebSocket-Protocol"), binding.subprotocol)
                        authenticatedUpgrade(
                          wb.withHeaders(Headers(selected)), deps, ActorId(actor.value), expiry)
                    }

  private val demoBindingRequired: Response[IO] =
    json(Status.Unauthorized, ujson.Obj("error" -> ujson.Str("demoBindingRequired")).render())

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

  private def sessionTokenFromCookie(req: Request[IO]): Option[String] =
    req.cookies.find(_.name == SessionCookieName).map(_.content)

  // ------------------------------------------------------------------ WebSocket upgrade

  private def wsUpgrade(req: Request[IO], wb: WebSocketBuilder2[IO], deps: ServerDeps): IO[Response[IO]] =
    originGate(req, deps, requiredOrigin = true) match
      case Left(rejection) => IO.pure(rejection)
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
            sessionTokenFromCookie(req) match
              case None =>
                authenticatedUpgrade(wb, deps, ActorId(actorName), None)
              case Some(token) =>
                deps.sessions.expiresAt(token)
                  .flatMap(expiry => authenticatedUpgrade(wb, deps, ActorId(actorName), expiry))
        }

  private def authenticatedUpgrade(
      wb: WebSocketBuilder2[IO],
      deps: ServerDeps,
      actor: ActorId,
      sessionExpiry: Option[java.time.Instant],
      // M8 D3: the optional OUTBOUND revocation revalidation callback (private readonly
      // upgrades; M9 plant too). `None` reproduces the FROZEN composition BYTE-FOR-BYTE —
      // every M1–M4 stack, the demo upgrade and the private shadow/serve upgrades pass
      // None and are untouched.
      revalidate: Option[IO[Boolean]] = None,
      // M9 [DF-M9-LIVE-CREATE]: the SAME callback threaded into WsSession's COMMAND path
      // (plant sockets ONLY): a revoked socket never executes a command even before any
      // outbound frame. `None` (every other upgrade) is the frozen behavior.
      commandRevalidate: Option[IO[Boolean]] = None,
  ): IO[Response[IO]] =
    for
      connId <- IO(java.util.UUID.randomUUID().toString)
      bucket <- TokenBucket.wsFrameBucket
      session <- WsSession.create(connId, actor, deps, bucket, sessionExpiry,
        commandRevalidate)
      // The send stream ALSO carries the bounded RFC6455 idle keepalive (ONE real Ping per
      // `m2WsKeepAliveMs`): an idle-but-healthy socket stays below the transport idle expiry
      // (http4s Ember applies its OWN idleTimeout to WebSocket connections). `concurrently`
      // cancels the keepalive when the send stream ends on its sentinel, so termination and
      // every other bound (stall deadline, auth, revalidation, queue cap) are unchanged.
      response <- wb.withDefragment(false).withFilterPingPongs(true)
        .build(
          send = revocationGuardedSend(session, deps, revalidate),
          receive = frames => session.receivePipe(frames).onFinalize(session.onConnectionEnd),
        )
      _ <- deps.hub.register(HubEntry(connId, actor.value, session.terminate(CloseCodes.Normal)))
    yield response

  /**
   * M8 D4 send-stream composition — ENTIRELY within ServerApp (WsSession is NOT edited).
   *
   *  - `revalidate = None`: the FROZEN composition BYTE-FOR-BYTE (every M1–M4 stack, the
   *    demo upgrade AND the private shadow/serve upgrades).
   *  - `Some(rawCheck)` (private READONLY and M9 PLANT upgrades ONLY): the revocation gate —
   *    (1) EVERY outbound frame passes `rawCheck` BEFORE release, INCLUDING the keepalive
   *    Ping (`WsSession.keepAliveStream` enqueues it into the SAME takeOutbound buffer
   *    every keepalive cadence — an idle socket is therefore re-checked periodically
   *    with NO extra timer); ONLY the Close frame bypasses (no payload — the RFC6455
   *    close handshake completes);
   *    (2) on the FIRST failed check: ONE sequential cut — a sticky `Ref[Boolean]` flag,
   *    the once-only uncancelable `WsSession.terminate` (close frame + end-of-stream
   *    sentinel + hub unregister + M2 shutdown; the transport-owned finalizer still owns
   *    worker cleanup) and the TERMINAL `Refuse(Unauthenticated)` frame emitted via THIS
   *    stream (at most once);
   *    (3) every later data frame DROPS at the gate (never leaks); the normal close
   *    passes and the sentinel ends the stream.
   *
   * Failures fail closed: ANY check error is `false`; the sticky flag makes the cut
   * exactly once. (fs2 3.11.0 has NO evalMapConcat; `flatMap(gateStep)` over the
   * `WebSocketFrame => Stream` step is the exact per-frame gate.)
   */
  private def revocationGuardedSend(
      session: WsSession,
      deps: ServerDeps,
      revalidate: Option[IO[Boolean]],
  ): Stream[IO, WebSocketFrame] =
    val keepAlive = session.keepAliveStream(deps.config.m2WsKeepAliveMs.millis)
    revalidate match
      case None =>
        Stream.repeatEval(session.takeOutbound).unNoneTerminate
          .concurrently(session.pollStream)
          .concurrently(keepAlive)
      case Some(rawCheck) =>
        // ONE sticky cut flag (Ref[Boolean]): the FIRST failed check cuts exactly once;
        // every later data frame drops; the terminal rides the gate stream itself.
        Stream.eval(Ref.of[IO, Boolean](false)).flatMap { revoked =>
          val terminalFrame = WebSocketFrame.Text(
            WireCodec.encodeServer(ServerFrame.Refuse(RefusalCode.Unauthenticated)))
          def gateStep(frame: WebSocketFrame): Stream[IO, WebSocketFrame] =
            frame match
              case _: WebSocketFrame.Close => Stream.emit(frame) // handshake: no payload
              case _ => // EVERY other frame (payload AND the keepalive Ping) is gated
                Stream.eval(revoked.get).flatMap {
                  case true => Stream.empty // already cut: drop remaining data, never leak
                  case false =>
                    Stream.eval(rawCheck.handleError(_ => false)).flatMap {
                      case true => Stream.emit(frame)
                      case false =>
                        // ONE sequential cut: sticky flag + the once-only session cut;
                        // the terminal refusal rides THIS stream (map(_ => terminalFrame)
                        // — the exact `.as` semantics, one element emitted after the cut).
                        Stream.eval(
                          revoked.set(true) *> session.terminate(CloseCodes.Normal)
                        ).map(_ => terminalFrame)
                    }
                }
          Stream.repeatEval(session.takeOutbound)
            .unNoneTerminate
            .flatMap(gateStep)
            .concurrently(session.pollStream)
            .concurrently(keepAlive)
        }

  // ------------------------------------------------------------------ M3 ingest boundary

  /**
   * Producer `POST /ingest` (and `/dark-forest/ingest`): the M3 boundary. Auth FIRST
   * (constant-time Bearer, duplicate headers rejected, cookies never consulted), strict body
   * bound (1..1048576 with Python-parity 413s), strict producer JSON
   * (`darkforest.wire.ingest.ProducerJson`), then the injected
   * `darkforest.core.ingest.IngestStore` accepts atomically under the bounded blocking
   * dbPermits; true acceptance answers 204 empty. Stacks whose store is not an IngestStore
   * keep the honest M1 501 (test fallback only). Full contract: `server/m3-ingest.md`;
   * logic lives in [[ServerIngest]] (owned file) — this section only delegates.
   */
  private def ingestBoundary(req: Request[IO], deps: ServerDeps): IO[Response[IO]] =
    ServerIngest.boundary(req, deps)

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

  /**
   * Unified origin gate: the FROZEN loopback check for M1–M4 stacks, the strict configured-
   * authority check for the private runtime (server/m5-private.md §4). Both reject forwarded
   * headers; the private gate additionally requires an exact Host match and (on the upgrade)
   * an exact same-origin `https://<Host>` Origin. No identity header is ever read.
   */
  private def originGate(req: Request[IO], deps: ServerDeps, requiredOrigin: Boolean): Either[Response[IO], Unit] =
    deps.privateRuntime match
      case Some(runtime) =>
        OriginGuard.checkPrivate(req.headers, runtime.authority, requiredOrigin)
          .left.map(privateOriginRejection)
      case None =>
        OriginGuard.check(req.headers, requiredOrigin, deps.config.allowedHosts)
          .map(_ => ())
          .left.map(forbiddenOrigin)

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
    // ONE change-signal reader for the whole server, started before the listener binds and
    // released after every socket is closed (reverse acquisition order). M1 stacks (no
    // ForestReadStore) leave the holder empty: no `m2.supported` is ever sent.
    val m2Resource: Resource[IO, Unit] = deps.store match
      case readStore: darkforest.core.ForestReadStore =>
        M2Runtime
          .resource(
            readStore,
            darkforest.core.ForestId(deps.config.forestId),
            deps.config.windowPollMs,
            deps.config.m2ProjectionTickMs,
            // Bounded blocking pool: every JDBC/blocking store call runs here (never the
            // compute pool); the watcher's blocking await needs one thread of headroom.
            math.max(4L, deps.config.dbConcurrency.toLong + 2L).toInt,
          )
          .evalTap(runtime => IO(deps.m2Runtime.set(runtime)))
          .void
      case _ => Resource.pure(())
    (m2Resource *>
      Resource.make(IO.unit)(_ => hub.shutdownAll) *>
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

/**
 * M8 D2 readonly index injection — reached ONLY from the authenticated private readonly
 * index surfaces (`/dark-forest`, `/dark-forest/` and the explicit `/dark-forest/index.html`
 * asset; NO alias route, NO frozen-branch change). The EXACT mount marker
 * `<div id="dark-forest-root"` must appear EXACTLY ONCE in the served index; the trusted
 * bootstrap attributes are inserted immediately after it:
 *   data-readonly="true"
 *   data-canvas-origin="<the configured trusted canvas authority>"
 * M9 [DF-M9-LIVE-CREATE]: the plant index reuses the SAME strict renderer with the plant
 * attribute set (`data-m9-plant="true"` + `data-canvas-origin`, NOT data-readonly) —
 * [[renderPlant]]. The readonly path itself is UNCHANGED (byte-identical output).
 * ANY other shape fails closed (`None` => the caller answers the closed 503): missing
 * marker, duplicate markers, malformed UTF-8. The origin value is grammar-validated
 * upstream ([[PrivateAuthority]]) and minimally attribute-escaped here (defense in
 * depth — the validated grammar cannot produce escapable characters).
 */
object PrivateReadonlyIndex:

  // M8 D3: PLAIN escaped strings ONLY — Scala 3 triple quotes carry a backslash
  // LITERALLY (they have NO escapes), so the previous triple-quoted marker/attribute
  // literals could NEVER match the real browser markup and corrupted the origin value.
  // The ACTUAL marker in browser/web/index.html is `<div id="dark-forest-root"></div>`
  // (NO backslash) — the spec tests this EXACT markup.
  private val MountMarker = "<div id=\"dark-forest-root\""

  /** The M8 readonly mount attribute (byte-identical to the historical injection). */
  private val ReadonlyModeAttribute = " data-readonly=\"true\""

  /** M9 plant mount attribute (NOT data-readonly). */
  private val PlantModeAttribute = " data-m9-plant=\"true\""

  /** D3: the readonly mount prefix — relative `./asset` references are rewritten to
   *  ABSOLUTE /dark-forest/ paths so the bare `/dark-forest` index is fully usable. */
  private val MountPrefix = "/dark-forest/"

  /** Bounded strict UTF-8 decode + injection + asset absolutization; `None` on ANY
   *  anomaly (fail closed). */
  def render(bytes: Array[Byte], canvasOrigin: String): Option[String] =
    renderWith(bytes, canvasOrigin, ReadonlyModeAttribute)

  /** M9 plant variant: the SAME strict discipline, plant attribute set only. */
  def renderPlant(bytes: Array[Byte], canvasOrigin: String): Option[String] =
    renderWith(bytes, canvasOrigin, PlantModeAttribute)

  private def renderWith(
      bytes: Array[Byte],
      canvasOrigin: String,
      modeAttribute: String,
  ): Option[String] =
    decodeStrictUtf8(bytes)
      .flatMap(html => inject(html, canvasOrigin, modeAttribute).map(absolutizeAssetPaths))

  /** Inject after the EXACTLY-ONCE mount marker; `None` when absent or duplicated. */
  def inject(html: String, canvasOrigin: String): Option[String] =
    inject(html, canvasOrigin, ReadonlyModeAttribute)

  private def inject(
      html: String,
      canvasOrigin: String,
      modeAttribute: String,
  ): Option[String] =
    val first = html.indexOf(MountMarker)
    if first < 0 then None
    else if html.indexOf(MountMarker, first + MountMarker.length) >= 0 then None
    else
      val insertAt = first + MountMarker.length
      val attributes =
        modeAttribute + " data-canvas-origin=\"" + escapeAttribute(canvasOrigin) + "\""
      Some(html.substring(0, insertAt) + attributes + html.substring(insertAt))

  /**
   * D3: rewrite ONLY the exact relative-reference forms `href="./` and `src="./` to the
   * absolute mount prefix — a deterministic bounded string rewrite (NO regex, NO markup
   * parsing); every other reference is untouched.
   */
  private def absolutizeAssetPaths(html: String): String =
    html
      .replace("href=\"./", "href=\"" + MountPrefix)
      .replace("src=\"./", "src=\"" + MountPrefix)

  /** Minimal HTML-attribute escaping (defense in depth; the validated origin grammar
   *  cannot produce these characters). */
  private def escapeAttribute(value: String): String =
    value.flatMap {
      case '&' => "&amp;"
      case '"' => "&quot;"
      case '<' => "&lt;"
      case '>' => "&gt;"
      case c => c.toString
    }

  /** Strict UTF-8 decode (REPORT); `None` on malformed input — fail closed. */
  private def decodeStrictUtf8(bytes: Array[Byte]): Option[String] =
    try
      Some(
        StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
          .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(bytes))
          .toString)
    catch case _: java.nio.charset.CharacterCodingException => None
