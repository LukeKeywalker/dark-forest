package darkforest.server

import cats.effect.{ExitCode, IO, IOApp, Ref, Resource}
import cats.effect.std.Semaphore
import cats.effect.syntax.all.*
import cats.syntax.all.*
import darkforest.core.{
  ActorId, AuditEntry, Command, CommandId, CommandOutcome, ConversationId, ConversationState,
  ForestId, ForestReadStore, HistoryCursor, HistoryEvent, HistoryPage, JournalEntry, NodeId,
  Receipt, Reply, ResolveResult, RoutingStamp, RoutingUpdate, RoutingWatch, TreeNode, WindowPage,
  WindowRequest,
}
import darkforest.core.ingest.{
  EventId, IngestError, IngestEvent, IngestResult, IngestStore, ManagedRecord,
  NodeRecord => IngestNodeRecord,
}
import fs2.concurrent.SignallingRef

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Paths}
import java.time.Instant
import scala.concurrent.duration.FiniteDuration

/**
 * M5 PRIVATE-RUNTIME ENTRY POINT (server/m5-private.md) — STATIC DRAFT, worker D.
 *
 * A NEW, separate, explicit production-shaped entry point for the isolated Abacus compose
 * container. `darkforest.server.Main` (M1–M4 loopback/synthetic) is UNCHANGED and remains the
 * only entry point for every development/test stack; this object is selected only by the
 * container command. Everything here is fail-closed:
 *
 *  - FIXED database target: the compose-private JDBC URL, the non-superuser role and the
 *    secret mount path are constants — there is NO configurable URL/host/user and NO user
 *    input for the database. The password is read from `/run/secrets/pg_app_password`
 *    (plain-text file; missing/empty/oversized/broken => startup failure; NEVER displayed).
 *  - FIXED listener: `0.0.0.0:8080` INSIDE the isolated container only (the host publishes
 *    127.0.0.1 only — topology, enforced by the compose project, not by this process).
 *  - FIXED forest `main`; FIXED bounded resources (pool, window poll, M2 bounds = defaults).
 *  - `DF_PRIVATE_ORIGIN` is REQUIRED: the exact valid private HTTPS authority
 *    (rehearsal: `https://forest.invalid`) used for the strict Host/Origin gate on every
 *    route and (with a REQUIRED same-origin `https://<Host>` Origin) on the WebSocket
 *    upgrade. Forwarded/identity headers are rejected; no identity header is ever read.
 *  - NO issuer: sessions are ONLY verified existing session cookies against the EXTERNAL,
 *    schema-qualified private gateway session table (`private_auth.sessions`, M5-D2: the
 *    synthetic `df_server_test_sessions` table is NEVER consulted — not even incidentally);
 *    the app role holds READ-ONLY SELECT over TOKEN DIGESTS only, validating a bounded
 *    individual actor plus expiry/revocation; missing/malformed rows or tables answer
 *    ANONYMOUS (fail closed, no leak). There is NO test-session/login/diagnostic route, NO
 *    seed, NO fake auth, and spoofed actors are never trusted. A trusted individual
 *    IdP/gateway integration is STILL REQUIRED before rollout (rewrite plan §7 open
 *    decision; the table interface is a documented contract, NOT provisioned here) —
 *    nothing in this runtime authorizes operational activation.
 *  - NO Canvas adapter/worker and NO Plant/Manage/Explain jobs in `shadow`/`serve`/
 *    `readonly`: the store fence below does not implement those algebras, so the capability
 *    negotiation can never announce them and their wire frames are protocol violations
 *    (WsSession router, unchanged).
 *  - M9 [DF-M9-LIVE-CREATE]: `PrivateMode.Plant` exists ONLY as INTERNAL wiring for the
 *    sibling M9 entry point (darkforest/m9, package darkforest.server — M9Main owns the
 *    plant worker bootstrap, the live canvas adapter and the PG session binding). THIS
 *    entry point never produces it (no env value) and REFUSES it even if a plant config is
 *    copied/constructed directly — fail closed, no partial startup. `shadow`/`serve`/
 *    `readonly`, the demo and every frozen M1–M4 route are UNCHANGED.
 *  - REAL migrations only (`PgIntegration.bootstrapPrivate` — NO seed; forest data comes
 *    from the authorized rehearsal/production import).
 *  - `DF_PRIVATE_MODE` (default `shadow`) rejects ALL mutations at the actual store
 *    boundary — claims, releases AND ingest — even with a bearer present. The optional
 *    explicit `serve` mode permits claims/releases ONLY through the authorized user's
 *    original store policy, and authenticated ingest ONLY if `/run/secrets/ingest_token`
 *    is privately mounted. NO worker runs in ANY mode of this entry point. No leases/
 *    auto-release exist.
 *  - M8 [M8-LIVE-READ-ONLY-FOREST] adds the explicit `readonly` mode (lane D): the TRUE
 *    read-only LIVE mode — the EXACT shadow write semantics are PRESERVED (claims,
 *    releases and every other user mutation are refused at the store boundary with ZERO
 *    durable effect; the topology hooks stay refused; the Plant/Manage/Explain algebras
 *    stay absent), PLUS mirror ingest is permitted ONLY through the separately
 *    authenticated producer gate (bounded constant-time Bearer, cookies never consulted)
 *    and ONLY if `/run/secrets/ingest_token` is privately mounted (a MISSING bearer — no
 *    token configured or no `Authorization` header — => 401; the hook unavailable AFTER
 *    authentication — e.g. shadow `UnavailableScope` or an operational fault — =>
 *    retryable 503; no token mounted leaves ingest permanently 401). No worker runs in
 *    `readonly` either. The readonly store is the M8 MIRROR store (`PgStore.createForMirror` — C
 *    contract, positional args; NO seed) instead of the migrations bootstrap, and the
 *    readonly served index carries the injected trusted bootstrap attributes
 *    (data-readonly / data-canvas-origin; ServerApp, fail closed). `readonly` ADDITIONALLY
 *    REQUIRES `DF_PRIVATE_WORKSPACE` (exact nonempty absolute path) and
 *    `DF_PRIVATE_CANVAS_ORIGIN` (a DISTINCT trusted HTTPS authority via the SAME strict
 *    [[PrivateAuthority]] grammar); BOTH keys are REFUSED in `shadow`/`serve`.
 *  - Inherited dev/synthetic environment controls (`DF_BIND_HOST`, `DF_PG_URL`, `DF_M4_*`,
 *    …) are REJECTED: the private env surface is exactly {DF_PRIVATE_MODE, DF_PRIVATE_ORIGIN,
 *    DF_PRIVATE_WORKSPACE, DF_PRIVATE_CANVAS_ORIGIN} — the last two ONLY in `readonly`.
 *    The refusal is CLOSED: user-controlled key NAMES and ALL values are never echoed.
 *  - Secret mounts: opened READ-ONLY with NOFOLLOW (symlinks are NEVER followed), bounded,
 *    role-UID readable (container contract for J: owner UID 10001, mode 0400/0440).
 *  - No debug surfaces, no secret logs, no absolute asset paths disclosed.
 */
object PrivateMain extends IOApp:

  def run(args: List[String]): IO[ExitCode] =
    if args.nonEmpty then
      IO(Console.err.println("[darkforest] private runtime takes no command-line arguments")) *>
        IO.pure(ExitCode.Error)
    else
      PrivateConfig.fromEnv(sys.env.toMap) match
        case Left(message) =>
          IO(Console.err.println(s"[darkforest] private configuration error: $message")) *>
            IO.pure(ExitCode.Error)
        case Right(config) =>
          // Secret phase: STRICT/missing fail; the values are NEVER printed or logged.
          // shadow NEVER reads the ingest secret (strictly fewer secret accesses); serve
          // and the M8 readonly live mode read it ONLY if privately mounted (absent =>
          // None => ingest always 401). The Plant arm below is defensive ONLY (this entry
          // point refuses plant before any secret is read).
          val prepared: IO[ExitCode] = for
            password <- PrivateSecrets.readRequired(config.pgPasswordPath)
            ingestToken <- config.mode match
              case PrivateMode.Shadow | PrivateMode.Plant => IO.pure(None)
              // serve AND the M8 readonly live mode read the ingest secret OPTIONALALLY
              // (absent => None => ingest always 401; present-but-broken => failure).
              case PrivateMode.Serve | PrivateMode.Readonly =>
                PrivateSecrets.readOptional(config.ingestTokenPath)
            _ <- allResources(config, password, ingestToken).use { port =>
                    IO(println(banner(config, port))) *> IO.never[ExitCode]
                  }
          yield ExitCode.Success
          // Closed diagnostics only: the PrivateSecretError message is a closed string
          // naming ONLY the fixed mount path; every other failure shows just the exception
          // CLASS name (never a message/stack that could carry environment detail).
          prepared.handleErrorWith {
            case error: PrivateSecretError =>
              IO(Console.err.println(s"[darkforest] private secret error: ${error.getMessage}")) *>
                IO.pure(ExitCode.Error)
            // M9: the plant refusal message is a CLOSED fixed constant (never environment
            // detail, payloads or identifiers), so it may be printed.
            case error: PrivatePlantError =>
              IO(Console.err.println(s"[darkforest] private plant error: ${error.getMessage}")) *>
                IO.pure(ExitCode.Error)
            case error =>
              IO(Console.err.println(
                s"[darkforest] private startup failed: ${error.getClass.getSimpleName}")) *>
                IO.pure(ExitCode.Error)
          }

  /**
   * Resource wiring — the SAME acquisition discipline as `Main` minus every worker: pool =>
   * store bootstrap => fence + read-only session resolver => reads => hub/permits/signal =>
   * Ember bind. Reverse release order: sockets/hub => store => pool. NO CanvasAdapter, NO
   * CreationWorker, NO M4Worker are ever acquired here (server/m5-private.md §5).
   *
   * M9 [DF-M9-LIVE-CREATE]: `PrivateMode.Plant` is INTERNAL wiring for the sibling M9 entry
   * point ONLY — this entry point REFUSES it (fail closed) before any resource is acquired,
   * even if a plant config is copied/constructed directly. The M4Worker is NEVER acquired
   * in ANY private mode.
   *
   * M8 D2: `shadow`/`serve` bootstrap via the real-migrations NO-seed factory
   * ([[PgIntegration.bootstrapPrivate]]); the `readonly` live mode instead wires the M8 MIRROR
   * store (`darkforest.postgres.PgStore.createForMirror` — C contract, positional args;
   * NO seed) bounded by the REQUIRED [[PrivateConfig.mirrorWorkspace]] path. In `readonly`
   * the [[ForestReads]] surface is additionally wrapped ([[PrivateReadonlyReads]]) so the M1
   * flat snapshot NEVER discloses rows and the announced grant vocabulary is Read-only.
   *
   * `private[server]` (M8 D2): the SAME logic as `run` — there is NO test bypass and NO
   * second wiring path; a synthetic isolated E2E may acquire these resources through this
   * entry point only.
   */
  private[server] def allResources(
      config: PrivateConfig,
      password: String,
      ingestToken: Option[String],
  ): Resource[IO, Int] =
    val serverConfig = config.toServerConfig(password, ingestToken)
    // M9: this entry point NEVER runs the plant family — `PrivateMode.Plant` is INTERNAL
    // wiring for the sibling M9 entry point. A plant config — even a copied/constructed
    // one — is REFUSED here, fail closed, BEFORE any resource is acquired.
    val modeGate: Resource[IO, Unit] =
      if config.mode == PrivateMode.Plant then
        Resource.eval(IO.raiseError(new PrivatePlantError(PrivatePlantError.Refused)))
      else Resource.pure(())
    for
      _ <- modeGate
      pool <- JdbcPool.make(serverConfig.dbConcurrency, serverConfig.pgUrl,
        serverConfig.pgUser, serverConfig.pgPassword)
      // M8 D2: readonly => the MIRROR store (workspace-bounded, NO seed); shadow/serve =>
      // the real-migrations NO-seed bootstrap factory. The finalizer releases the store LAST.
      store <- Resource.make(mirrorBootstrap(config, serverConfig))(s => IO.blocking(s.close()))
      // The write fence sits AT THE ACTUAL STORE BOUNDARY: reads delegate, mutations are
      // mode-gated, the Plant/Manage/Explain algebras are absent by construction.
      // (Plant mode is refused above — this fence never sees it; its defensive Plant arms
      // keep it fail closed for that mode regardless.)
      fenced = new PrivateStoreFence(store, Some(store), config.mode)
      // M5-D2: sessions resolve ONLY from the EXTERNAL gateway table (read-only digests);
      // the synthetic df_server_test_sessions table is NEVER consulted here.
      // M8 D5: shadow/serve use the IDENTICAL existing resolver; READONLY resolves through
      // the MIRROR-BOUND variant — the SAME active-digest SELECT plus, ATOMICALLY within
      // the SAME SELECT, EXISTS checks against the CURRENT mirror membership
      // (membership_grants Read for forest 'main' / workspace 'mirror' AND the workspaces
      // registration) — so every HTTP gate AND every WS outbound revalidation is cut after
      // a grant revoke. The injectable synthetic test route (the lookup seam) is unchanged.
      sessions = config.mode match
        case PrivateMode.Readonly =>
          PrivateGatewaySessionResolver.fromPool(pool, mirrorChecks = true)
        case _ =>
          PrivateGatewaySessionResolver.fromPool(pool)
      baseReads = JdbcForestReads(pool, ForestId(config.forestId))
      // M8 D2: readonly wraps the reads — NO M1 flat snapshot disclosure, Read-only grant
      // vocabulary (authorization surfaces stay delegated).
      reads = config.mode match
        case PrivateMode.Readonly => new PrivateReadonlyReads(baseReads)
        case _                    => baseReads
      hub <- Hub.resource
      dbPermits <- Resource.eval(Semaphore[IO](serverConfig.dbConcurrency))
      changeSignal <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peerBuckets <- Resource.eval(PeerBucketRegistry.create(4096))
      privateRuntime = PrivateRuntime(config.mode, config.authority,
        privateReadiness(pool, config.forestId), config.canvasOrigin)
      deps = ServerDeps(
        store = fenced,
        reads = reads,
        sessions = sessions,
        config = serverConfig,
        dbPermits = dbPermits,
        changeSignal = changeSignal,
        ready = ready,
        hub = hub,
        peerBuckets = peerBuckets,
        privateRuntime = Some(privateRuntime),
      )
      port <- ServerApp.start(deps, hub)
    yield port

  /**
   * M8 D2 store bootstrap: `readonly` wires the MIRROR store — the C contract
   * `darkforest.postgres.PgStore.createForMirror(url, user, password, dbConcurrency,
   * workspace)` (POSITIONAL args; NO seed of any kind) bounded by the REQUIRED
   * [[PrivateConfig.mirrorWorkspace]] absolute path — instead of the migrations bootstrap.
   * `shadow`/`serve` keep the existing real-migrations NO-seed factory untouched. The
   * missing-workspace branch is unreachable by construction (`PrivateConfig.fromEnv`
   * REQUIRES the path in `readonly`) and fails closed anyway.
   */
  private def mirrorBootstrap(
      config: PrivateConfig,
      serverConfig: ServerConfig,
  ): IO[darkforest.postgres.PgStore] =
    config.mode match
      case PrivateMode.Readonly =>
        config.mirrorWorkspace match
          case Some(workspace) =>
            IO.blocking(darkforest.postgres.PgStore.createForMirror(
              serverConfig.pgUrl,
              serverConfig.pgUser,
              serverConfig.pgPassword,
              serverConfig.dbConcurrency,
              workspace,
            ))
          case None =>
            IO.raiseError(new IllegalStateException(
              "the readonly configuration is incomplete (mirror workspace missing)"))
      case _ =>
        PgIntegration.bootstrapPrivate(serverConfig)

  /**
   * Bounded readiness probe for `GET /dark-forest/ready` (E probes it; PUBLIC inside the
   * isolated network, unauthenticated by design — it discloses nothing but a closed status):
   * PG reachability ([[PrivateReadiness.SelectOne]]) PLUS the migration bookkeeping
   * ([[PrivateReadiness.SelectVersions]]): the recorded `schema_migrations` set must be
   * EXACTLY [[darkforest.postgres.Migrations.Versions]] (V1–V9) — a missing version is not
   * ready, and an EXTRA (drift) version is not ready either (M5-D2: EXACT, no migration
   * drift). Connection semantics: ONE pooled connection per probe via `pool.use` (acquired
   * and released by the probe itself; no connection state is mutated), both result sets and
   * the statement closed in `finally`, bounded by [[PrivateRuntime.ReadinessTimeout]];
   * ANY failure/timeout => `false` => 503. The probe never surfaces SQL details.
   */
  private def privateReadiness(pool: JdbcPool, forestId: String): IO[Boolean] =
    pool
      .use { connection =>
        IO.blocking {
          val statement = connection.createStatement()
          try
            val one = statement.executeQuery(PrivateReadiness.SelectOne)
            try
              if !one.next() then false
              else
                one.close()
                val versions = statement.executeQuery(PrivateReadiness.SelectVersions)
                try
                  val applied = scala.collection.mutable.Set.empty[String]
                  while versions.next() do applied += versions.getString(1)
                  val expected = darkforest.postgres.Migrations.Versions
                  // EXACT set equality: missing => not ready; extra (drift) => not ready.
                  applied.toSet == expected.toSet
                finally versions.close()
            finally if !one.isClosed then one.close()
          finally statement.close()
        }
      }
      .timeout(PrivateRuntime.ReadinessTimeout)
      .handleError(_ => false)

  /** Minimal banner: NO secret, NO absolute asset path, NO origin value, NO environment echo. */
  private def banner(config: PrivateConfig, port: Int): String =
    val modeStatus = config.mode match
      case PrivateMode.Shadow =>
        "shadow — ALL mutations rejected at the store boundary (claims, release, ingest); authenticated reads only"
      case PrivateMode.Serve =>
        "serve — claims/release ONLY via the original store policy; tokened ingest ONLY if the private ingest secret is mounted; NO worker"
      case PrivateMode.Readonly =>
        "readonly (M8 live read-only) — ALL user mutations refused at the store boundary (shadow write semantics preserved); separately authenticated mirror ingest ONLY if the private ingest secret is mounted; NO worker"
      // Unreachable: allResources refuses plant before the banner is ever printed.
      case PrivateMode.Plant => "plant (refused by this entry point)"
    s"""[darkforest] private runtime listening on ${config.bindHost}:$port (container-internal; the host publishes loopback-only)
       |  mode:       $modeStatus
       |  forest:     ${config.forestId}
       |  database:   compose-private PostgreSQL, non-superuser role (password: private secret mount — never displayed)
       |  sessions:   READ-ONLY verification of existing session cookies against the EXTERNAL private gateway
       |              session table (private_auth.sessions; token digests only) — NO issuer here, the synthetic
       |              session table is NEVER consulted; a trusted individual IdP/gateway integration is STILL
       |              REQUIRED before rollout; missing/malformed => anonymous (fail closed)
       |  readiness:  GET /dark-forest/ready — bounded PG reachability + migration check (503 on failure)
       |  nothing in this runtime authorizes operational activation""".stripMargin

/**
 * M8 D2 readonly [[ForestReads]] wrapper — NO M1 flat snapshot disclosure:
 *  - `snapshot` NEVER discloses rows (ZERO nodes, watermark 0 — fail closed; the LIVE M2
 *    window/rich-history surfaces stay available through the fenced store's delegated
 *    read surface, which is the authorized M8 read path),
 *  - `grantsFor` is restricted to `Read` ONLY (the welcome grant vocabulary can never
 *    announce Claim/Plant in the read-only live mode),
 *  - `workspacesFor` delegation is PRESERVED (the authorization surface is unchanged —
 *    Read-membership workspaces only, exactly as the production implementation queries),
 *  - the M4 authorization probes (`manageWorkspacesFor`/`manageTargetsAuthorized`) delegate
 *    (read-only probes; Manage/Explain frames are refused anyway — the algebras are absent).
 */
final class PrivateReadonlyReads(underlying: ForestReads) extends ForestReads:

  def workspacesFor(actor: ActorId): IO[List[String]] =
    underlying.workspacesFor(actor)

  def grantsFor(actor: ActorId): IO[List[String]] =
    underlying.grantsFor(actor).map(_.filter(_ == "Read"))

  def snapshot(actor: ActorId, rowLimit: Int): IO[WindowSnapshot] =
    IO.pure(WindowSnapshot(watermark = 0L, nodes = Nil))

  override def manageWorkspacesFor(actor: ActorId): IO[Set[String]] =
    underlying.manageWorkspacesFor(actor)

  override def manageTargetsAuthorized(actor: ActorId, conversationIds: List[String])
      : IO[Boolean] =
    underlying.manageTargetsAuthorized(actor, conversationIds)

// ------------------------------------------------------------------ mode + authority

/**
 * The explicit runtime modes (server/m5-private.md §2 + M8 lane D + M9 [DF-M9-LIVE-CREATE]).
 * `shadow` is the fail-closed default. `serve` follows the original store policy for
 * claims/releases. M8 [M8-LIVE-READ-ONLY-FOREST] adds `readonly`: the TRUE read-only LIVE
 * mode — the EXACT shadow WRITE semantics (every user mutation refused with ZERO durable
 * effect) PRESERVED, plus mirror ingest permitted ONLY through the separately authenticated
 * producer gate and ONLY with the privately mounted ingest token. M9 [DF-M9-LIVE-CREATE]
 * adds `Plant` as INTERNAL wiring ONLY for the sibling M9 entry point (darkforest/m9):
 * [[PrivateConfig.fromEnv]] NEVER produces it and this entry point REFUSES it (fail
 * closed). NO worker runs in ANY mode of this entry point.
 */
enum PrivateMode:
  case Shadow
  case Serve
  case Readonly
  case Plant

/**
 * The exact configured private HTTPS authority. `parse` is STRICT: `https://host[:port]`
 * only — no path, no userinfo, no query, no fragment, no whitespace, no wildcard, no
 * trailing dot; host is a DNS name, an IPv4 literal or a bracketed IPv6 literal; the port
 * is 1..65535 without leading zeros (absent => the implicit 443). "Private" is enforced by
 * the deployment topology (isolated compose network; loopback-only host publish) and by the
 * rehearsal pin `https://forest.invalid` (RFC6761 reserved); the grammar check here is the
 * exactness/validity half of the contract.
 */
final case class PrivateAuthority(host: String, port: Int):
  /** The canonical origin string of this authority (informational; the strict gate compares
   *  against the VALIDATED Host header, not this value). */
  def origin: String =
    if port == 443 then s"https://$host" else s"https://$host:$port"

object PrivateAuthority:

  private val Scheme = "https://"

  private val DnsLabel = """[a-z0-9]([a-z0-9-]*[a-z0-9])?""".r

  def parse(raw: String): Option[PrivateAuthority] =
    if raw.isEmpty || raw.exists(c => c.isWhitespace || c.isControl) then None
    else if !raw.regionMatches(true, 0, Scheme, 0, Scheme.length) then None
    else
      val rest = raw.drop(Scheme.length)
      if rest.isEmpty then None
      else
        val (hostRaw, portRaw) = splitAuthority(rest)
        for
          host <- normalizeHost(hostRaw)
          port <- parsePort(portRaw)
        yield PrivateAuthority(host, port)

  /** Split `host[:port]` (bracket-aware for IPv6). `None` portRaw = implicit default. */
  private def splitAuthority(candidate: String): (String, Option[String]) =
    if candidate.startsWith("[") then
      val close = candidate.indexOf(']')
      if close < 0 then (candidate, None) // normalizeHost rejects
      else
        val host = candidate.take(close + 1)
        val tail = candidate.drop(close + 1)
        if tail.isEmpty then (host, None)
        else if tail.head == ':' then (host, Some(tail.tail))
        else (candidate, None) // garbage after the bracket: normalizeHost rejects
    else
      val colon = candidate.lastIndexOf(':')
      if colon < 0 then (candidate, None)
      else (candidate.take(colon), Some(candidate.drop(colon + 1)))

  private def normalizeHost(raw: String): Option[String] =
    val lowered = raw.toLowerCase
    if lowered.startsWith("[") && lowered.endsWith("]") then
      val inner = lowered.substring(1, lowered.length - 1)
      // Conservative IPv6 literal check: hex groups, bounded colons, optional dotted tail.
      if inner.isEmpty || !inner.forall(c => c.isDigit || (c >= 'a' && c <= 'f') || c == ':' || c == '.') then None
      else if inner.count(_ == ':') > 7 then None
      else Some(lowered)
    else if lowered.startsWith("[") || lowered.endsWith("]") then None
    else if isIpv4(lowered) then Some(lowered)
    else if isDnsName(lowered) then Some(lowered)
    else None

  private def isIpv4(candidate: String): Boolean =
    val parts = candidate.split('.').toList
    parts.length == 4 && parts.forall { part =>
      part.nonEmpty && part.length <= 3 && part.forall(_.isDigit) &&
        (part == "0" || !part.startsWith("0")) && part.toIntOption.exists(v => v >= 0 && v <= 255)
    }

  private def isDnsName(candidate: String): Boolean =
    candidate.nonEmpty && candidate.length <= 253 && !candidate.endsWith(".") &&
      // A PURE-NUMERIC dotted host can only be a malformed IP literal: refuse (exactness).
      !candidate.split('.').forall(_.forall(_.isDigit)) &&
      candidate.split('.').toList.forall { label =>
        label.nonEmpty && label.length <= 63 && DnsLabel.matches(label)
      }

  private def parsePort(raw: Option[String]): Option[Int] =
    raw match
      case None => Some(443)
      case Some(value) =>
        if value.isEmpty || value.length > 5 || !value.forall(_.isDigit) ||
            (value.length > 1 && value.startsWith("0")) then None
        else value.toIntOption.filter(v => v >= 1 && v <= 65535)

// ------------------------------------------------------------------ runtime + config

/**
 * The private runtime bundle carried by [[ServerDeps.privateRuntime]]. `readiness` is the
 * bounded probe behind `GET /dark-forest/ready` (injected — tests substitute pure IOs).
 * M8 D2: `canvasOrigin` is the OPTIONAL trusted canvas authority carried into the runtime
 * — `Some` ONLY for the `readonly` live mode (REQUIRED by [[PrivateConfig.fromEnv]] there);
 * `None` in `shadow`/`serve` and the readonly index injection then FAILS CLOSED (503).
 */
final case class PrivateRuntime(
    mode: PrivateMode,
    authority: PrivateAuthority,
    readiness: IO[Boolean],
    canvasOrigin: Option[PrivateAuthority] = None,
)

object PrivateRuntime:
  /** Bound for the readiness probe (ONE pooled connection; ANY overrun => false => 503). */
  val ReadinessTimeout: FiniteDuration = FiniteDuration(2, "seconds")

/**
 * Fail-closed startup configuration for the private runtime. The env surface is EXACTLY
 * {DF_PRIVATE_MODE, DF_PRIVATE_ORIGIN, DF_PRIVATE_WORKSPACE, DF_PRIVATE_CANVAS_ORIGIN}:
 * ANY other `DF_*` key present in the environment is an inherited dev/synthetic control and
 * REFUSES startup (names only are echoed — never values). The last two keys are M8 D2
 * READONLY-ONLY controls: REQUIRED (workspace path + distinct trusted canvas origin) in
 * `readonly` and REFUSED in `shadow`/`serve`. Every database/asset/listener value is a
 * fixed constant (server/m5-private.md §1).
 */
final case class PrivateConfig(
    mode: PrivateMode,
    authority: PrivateAuthority,
    pgUrl: String,
    pgUser: String,
    pgPasswordPath: String,
    ingestTokenPath: String,
    assetRoot: java.nio.file.Path,
    bindHost: String,
    port: Int,
    forestId: String,
    dbConcurrency: Int,
    sessionTtlSeconds: Long,
    windowPollMs: Long,
    /** M8 D2: the REQUIRED readonly mirror workspace path (absolute); None elsewhere. */
    mirrorWorkspace: Option[String] = None,
    /** M8 D2: the DISTINCT trusted canvas origin (readonly only); None elsewhere. */
    canvasOrigin: Option[PrivateAuthority] = None,
):

  /** Map onto the EXISTING [[ServerConfig]] (the frozen M1–M4 case class) — the private
   *  entry point constructs it directly; `ServerConfig.fromEnv` is NEVER used here, so the
   *  M1–M4 parsing behavior is untouched. */
  def toServerConfig(password: String, ingestToken: Option[String]): ServerConfig =
    ServerConfig(
      bindHost = bindHost,
      port = port,
      pgUrl = pgUrl,
      pgUser = pgUser,
      pgPassword = password,
      assetRoot = Some(assetRoot),
      sessionTtlSeconds = sessionTtlSeconds,
      dbConcurrency = dbConcurrency,
      windowPollMs = windowPollMs,
      ingestToken = ingestToken,
      allowedHosts = Set.empty,
      forestId = forestId,
    )

object PrivateConfig:

  /** The CLOSED refusal for any inherited control: fixed constant names of the permitted
   *  surface only — user-controlled key NAMES and ALL values are NEVER echoed (M5-D2). */
  private val InheritedControlRefusal:
      String = "the private runtime rejects unrecognised darkforest environment controls; " +
      "the permitted surface is exactly DF_PRIVATE_MODE, DF_PRIVATE_ORIGIN, " +
      "DF_PRIVATE_WORKSPACE and DF_PRIVATE_CANVAS_ORIGIN"

  // ---- fixed constants (server/m5-private.md §1; NOT configurable) ----
  val PgUrl: String = "jdbc:postgresql://db:5432/darkforest"
  val PgUser: String = "darkforest_app"
  val PgPasswordPath: String = "/run/secrets/pg_app_password"
  val IngestTokenPath: String = "/run/secrets/ingest_token"
  val AssetRoot: String = "/app/web"
  val BindHost: String = "0.0.0.0"
  val Port: Int = 8080
  val ForestIdValue: String = "main"
  val DbConcurrency: Int = 4
  val SessionTtlSeconds: Long = 3600
  val WindowPollMs: Long = 250

  /** The ONLY permitted `DF_*` environment keys (M8 D2: the last two are readonly-only). */
  private val AllowedPrivateKeys: Set[String] =
    Set("DF_PRIVATE_MODE", "DF_PRIVATE_ORIGIN",
      "DF_PRIVATE_WORKSPACE", "DF_PRIVATE_CANVAS_ORIGIN")

  /** The CLOSED refusal for a readonly-only key in shadow/serve (fixed names only; NO
   *  value is ever echoed). */
  private val ReadonlyOnlyRefusal:
      String = "DF_PRIVATE_WORKSPACE and DF_PRIVATE_CANVAS_ORIGIN are accepted ONLY in " +
      "readonly mode (DF_PRIVATE_MODE=readonly); they are refused in shadow and serve"

  def fromEnv(env: Map[String, String]): Either[String, PrivateConfig] =
    val inheritedPresent = env.keys.exists(key =>
      key.startsWith("DF_") && !AllowedPrivateKeys.contains(key))
    if inheritedPresent then
      // M5-D2: CLOSED refusal — the inherited key NAMES are user-controlled and are NEVER
      // echoed (nor any value); only the fixed permitted-surface constants may be named.
      Left(InheritedControlRefusal)
    else if (env.contains("DF_PRIVATE_WORKSPACE") || env.contains("DF_PRIVATE_CANVAS_ORIGIN"))
        && env.get("DF_PRIVATE_MODE").map(_.trim).filter(_.nonEmpty) != Some("readonly")
      // M8 D2: the readonly-only keys are REFUSED in shadow/serve (PRESENT-OR-BLANK: a key
      // with an empty value still counts as present — fail closed; NO value is echoed).
      then Left(ReadonlyOnlyRefusal)
    else
      for
        mode <- parseMode(env.get("DF_PRIVATE_MODE"))
        authority <- parseOrigin(env.get("DF_PRIVATE_ORIGIN"))
        // M8 D2: readonly REQUIRES the mirror workspace path and the DISTINCT trusted
        // canvas origin; shadow/serve keep both None (their keys are already refused).
        mirrorWorkspace <- parseMirrorWorkspace(mode, env.get("DF_PRIVATE_WORKSPACE"))
        canvasOrigin <- parseCanvasOrigin(mode, authority, env.get("DF_PRIVATE_CANVAS_ORIGIN"))
      yield PrivateConfig(
        mode = mode,
        authority = authority,
        pgUrl = PgUrl,
        pgUser = PgUser,
        pgPasswordPath = PgPasswordPath,
        ingestTokenPath = IngestTokenPath,
        assetRoot = Paths.get(AssetRoot),
        bindHost = BindHost,
        port = Port,
        forestId = ForestIdValue,
        dbConcurrency = DbConcurrency,
        sessionTtlSeconds = SessionTtlSeconds,
        windowPollMs = WindowPollMs,
        mirrorWorkspace = mirrorWorkspace,
        canvasOrigin = canvasOrigin,
      )

  /**
   * M8 D2 readonly-only mirror workspace path. `readonly` REQUIRES it; shadow/serve keep
   * `None` (the key itself is refused there before this parser runs). STRICT: the raw
   * value is NEVER trimmed — an EXACT nonempty ABSOLUTE path only (starts with `/`, no
   * whitespace/control characters anywhere, no empty/`.`/`..` segments). The value is
   * NEVER echoed (closed failure category only).
   */
  private def parseMirrorWorkspace(
      mode: PrivateMode,
      raw: Option[String],
  ): Either[String, Option[String]] =
    mode match
      case PrivateMode.Readonly =>
        raw match
          case None =>
            Left("DF_PRIVATE_WORKSPACE is required in readonly mode: the exact nonempty " +
              "absolute mirror workspace path")
          case Some(value) =>
            if isExactAbsolutePath(value) then Right(Some(value))
            else
              Left("DF_PRIVATE_WORKSPACE must be an exact nonempty absolute path " +
                "(no whitespace, no empty, '.' or '..' segments)")
      case _ => Right(None)

  /** EXACT absolute path grammar: `/`-rooted, no whitespace/control chars, no empty or
   *  dot segments; the value is never echoed. */
  private def isExactAbsolutePath(value: String): Boolean =
    value.nonEmpty && value.startsWith("/") &&
      !value.exists(c => c.isWhitespace || c.isControl) &&
      value.split("/", -1).toList.drop(1).forall(segment =>
        segment.nonEmpty && segment != "." && segment != "..")

  /**
   * M8 D2 readonly-only trusted canvas origin. `readonly` REQUIRES it; shadow/serve keep
   * `None`. STRICT: the SAME [[PrivateAuthority.parse]] grammar as DF_PRIVATE_ORIGIN (no
   * trimming; any whitespace is refused by the parser) AND the origin must be DISTINCT
   * from the runtime authority (same host AND effective port => refused). The raw value
   * is NEVER echoed (closed failure category only).
   */
  private def parseCanvasOrigin(
      mode: PrivateMode,
      runtimeAuthority: PrivateAuthority,
      raw: Option[String],
  ): Either[String, Option[PrivateAuthority]] =
    mode match
      case PrivateMode.Readonly =>
        raw match
          case None =>
            Left("DF_PRIVATE_CANVAS_ORIGIN is required in readonly mode: the exact trusted " +
              "HTTPS canvas authority (e.g. https://canvas.invalid), distinct from " +
              "DF_PRIVATE_ORIGIN")
          case Some(value) =>
            if value.trim.isEmpty then
              Left("DF_PRIVATE_CANVAS_ORIGIN is required in readonly mode: the exact trusted " +
                "HTTPS canvas authority, distinct from DF_PRIVATE_ORIGIN")
            else
              PrivateAuthority.parse(value) match
                case Some(canvas) if canvas != runtimeAuthority => Right(Some(canvas))
                case _ =>
                  Left("DF_PRIVATE_CANVAS_ORIGIN must be an exact https://host[:port] authority " +
                    "without path, userinfo, query, fragment or whitespace, and DISTINCT from " +
                    "DF_PRIVATE_ORIGIN")
      case _ => Right(None)

  /** ABSENT (or blank) = `shadow` (the fail-closed default); exactly `shadow`/`serve`/`readonly`.
   *  (M9: `plant` is INTERNAL wiring for the sibling entry point — it is NEVER an accepted
   *  env value here; an unknown value is refused.) */
  private def parseMode(raw: Option[String]): Either[String, PrivateMode] =
    raw.map(_.trim).filter(_.nonEmpty) match
      case None => Right(PrivateMode.Shadow)
      case Some("shadow") => Right(PrivateMode.Shadow)
      case Some("serve") => Right(PrivateMode.Serve)
      case Some("readonly") => Right(PrivateMode.Readonly)
      case Some(_) =>
        Left("DF_PRIVATE_MODE must be absent (shadow, the fail-closed default), " +
          "'shadow', 'serve' or 'readonly'")

  // M5-D2: STRICT — the raw value is NEVER trimmed: any leading/trailing/embedded
  // whitespace is refused by [[PrivateAuthority.parse]] itself (only a BLANK value counts
  // as absent). The raw value is never echoed (closed failure category only).
  private def parseOrigin(raw: Option[String]): Either[String, PrivateAuthority] =
    raw match
      case None =>
        Left("DF_PRIVATE_ORIGIN is required: the exact private HTTPS authority " +
          "(e.g. https://forest.invalid) for the strict Host/Origin gate")
      case Some(value) =>
        if value.trim.isEmpty then
          Left("DF_PRIVATE_ORIGIN is required: the exact private HTTPS authority " +
            "(e.g. https://forest.invalid) for the strict Host/Origin gate")
        else
          PrivateAuthority.parse(value) match
            case Some(authority) => Right(authority)
            case None =>
              Left("DF_PRIVATE_ORIGIN must be an exact https://host[:port] authority without " +
                "path, userinfo, query, fragment or whitespace")

// ------------------------------------------------------------------ secrets

/** Closed-message startup failure for the private secret mounts (never carries content). */
final class PrivateSecretError(message: String) extends RuntimeException(message)

object PrivateSecrets:

  /** Bounded read: a secret mount larger than this is a broken mount, refused. */
  val MaxSecretBytes: Int = 4096

  /**
   * Container contract for J (server/m5-private.md §1.1): the app role mounts each secret
   * READ-ONLY, owned by the role UID [[ContainerRoleUid]] (mode 0400/0440); this process
   * runs AS that UID, opens each mount READ-only, NEVER follows symlinks, and never
   * writes/chowns/chmods anything. An unreadable mount fails startup closed.
   */
  val ContainerRoleUid: Int = 10001

  /** STRICT: missing/not-a-regular-file/empty/oversized/line-break => failure. Never displays. */
  def readRequired(path: String): IO[String] =
    read(path).flatMap {
      case Some(value) => IO.pure(value)
      case None => IO.raiseError(new PrivateSecretError(
        s"the required private secret mount is missing: $path"))
    }

  /** Absent mount => None (ingest then stays permanently 401); present-but-broken => failure. */
  def readOptional(path: String): IO[Option[String]] = read(path)

  private def read(path: String): IO[Option[String]] = IO.blocking {
    val file = Paths.get(path)
    // M5-D4: NOFOLLOW regular-file gate BEFORE any open — the link itself is consulted,
    // never a target. A symlink at this path is present-but-broken and is REFUSED
    // (arbitrary symlinks are NEVER followed); a FIFO/device/directory is present-but-
    // NOT-a-regular-file and is REFUSED too (opening a FIFO read-only would block).
    if Files.notExists(file, LinkOption.NOFOLLOW_LINKS) then None
    else if !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) then
      throw new PrivateSecretError(
        s"the private secret mount is not a regular file (symlinks, FIFOs and directories " +
          s"are never accepted): $path")
    else
      val bytes =
        try
          // Defense in depth: the open itself is NOFOLLOW + READ-only, and the read is
          // BOUNDED (at most MaxSecretBytes + one chunk beyond; oversized content is
          // refused below, never accumulated).
          val in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)
          try
            val out = new java.io.ByteArrayOutputStream(4096)
            val chunk = new Array[Byte](4096)
            var readCount = in.read(chunk)
            while readCount > 0 && out.size() <= MaxSecretBytes do
              out.write(chunk, 0, readCount)
              readCount = in.read(chunk)
            out.toByteArray
          finally in.close()
        catch
          case _: java.io.IOException =>
            // Unreadable for the role UID, or a vanished race: a closed category only —
            // nothing beyond the fixed mount path is ever echoed.
            throw new PrivateSecretError(s"the private secret mount is not readable by the role: $path")
      if bytes.length > MaxSecretBytes then
        throw new PrivateSecretError(s"the private secret mount exceeds the bounded size: $path")
      // STRICT UTF-8: invalid byte sequences FAIL CLOSED (no U+FFFD substitution).
      val text =
        try StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString
        catch
          case _: java.nio.charset.CharacterCodingException =>
            throw new PrivateSecretError(s"the private secret mount is not valid UTF-8: $path")
      // Strip EXACTLY ONE trailing line end — LF or CRLF — and NEVER a standalone CR
      // (the Docker-secret convention); anything still containing a line break (including
      // a standalone CR) or empty content is refused.
      val withoutLineEnd =
        if text.endsWith("\r\n") then text.dropRight(2)
        else if text.endsWith("\n") then text.dropRight(1)
        else text
      if withoutLineEnd.isEmpty then
        throw new PrivateSecretError(s"the private secret mount is empty: $path")
      if withoutLineEnd.exists(c => c == '\n' || c == '\r') then
        throw new PrivateSecretError(s"the private secret mount contains a line break: $path")
      Some(withoutLineEnd)
  }

/**
 * The bounded SQL surface of the readiness probe (M5-D2: test-visible constants; the probe
 * is strictly read-only, references ONLY `schema_migrations`, and takes no user input).
 */
object PrivateReadiness:
  val SelectOne: String = "SELECT 1"
  val SelectVersions: String = "SELECT version FROM schema_migrations"

// ------------------------------------------------------------------ store fence

/** Thrown by the fence for fixture-only topology hooks that the private runtime never runs. */
final class PrivateWriteRefused(message: String) extends RuntimeException(message)

/**
 * The private-runtime write fence — placed AT THE ACTUAL STORE BOUNDARY (server/m5-private.md
 * §2). It wraps the production store and:
 *
 *  - DELEGATES every read (`lookup`, `receipt`, `audit`, `journal`, `head`, `history` and the
 *    whole [[ForestReadStore]] read surface incl. window/coverage/rich-history/journal/routing),
 *  - GATES `submit` (claims/releases): `shadow` AND the M8 `readonly` live mode => the
 *    closed `Reply.Unavailable` answer with ZERO durable effect (no receipt reserved, no
 *    audit, no journal, no state change — the wrapped store is never touched; the existing
 *    shadow WRITE semantics are PRESERVED verbatim — no user writes/claims/control); `serve`
 *    => the ORIGINAL store policy decides (grants, lifecycle, idempotency — unchanged),
 *  - GATES `accept` (ingest): `shadow` => `Left(IngestError.UnavailableScope)` (the boundary
 *    maps to the retryable 503 — producers quarantine and retry, nothing is persisted) EVEN
 *    WITH A VALID BEARER; `serve` AND `readonly` => delegate to the ingest hook (auth
 *    already happened at the HTTP boundary — the separately authenticated bounded Bearer
 *    producer gate; cookies are never consulted; a MISSING bearer => 401 BEFORE the hook is
 *    ever reached — no token mounted leaves ingest permanently 401; the hook unavailable
 *    AFTER authentication => 503),
 *  - REFUSES the fixture-only topology hooks (`addNode`/`removeNode`/`updateSeverity`) —
 *    defense in depth; no server production path calls them,
 *  - DOES NOT implement `CreationStore`, `ManagementStore` or `ExplanationStore`: Plant /
 *    Manage / Explain can never be negotiated, announced or dispatched (the WsSession router
 *    treats their frames as protocol violations), and NO worker exists in this runtime.
 *    (M9: the plant family is wired by the sibling M9 entry point's own fence — this fence
 *    never sees that mode; its Plant arms are defensive fail-closed duplicates.)
 *
 * `close()` is a deliberate no-op: the fence never OWNS the wrapped store — the bootstrap
 * Resource finalizer closes it exactly once (single-owner semantics preserved).
 */
final class PrivateStoreFence(
    underlying: ForestReadStore,
    ingest: Option[IngestStore],
    mode: PrivateMode,
) extends ForestReadStore with IngestStore:

  // ---- ForestStore reads (delegate; M8 D4: the LEGACY flat direct-conversation paths
  //      `lookup`/`history` REFUSE in readonly — the old M1 surface must NEVER leak
  //      orphan/descendant information through the flat paths. The M2 read surface
  //      (readHistory/resolve/window and below) is UNCHANGED and still delegates.) ----

  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState] =
    mode match
      // M8 D4: legacy flat path; readonly refuses. The Plant arm is defensive ONLY (this
      // entry point refuses plant before any resource is acquired).
      case PrivateMode.Readonly | PrivateMode.Plant => None
      case _                                        => underlying.lookup(actor, conversationId)

  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt] =
    underlying.receipt(actor, commandId)

  def audit(forestId: ForestId): List[AuditEntry] = underlying.audit(forestId)

  def journal(forestId: ForestId): List[JournalEntry] = underlying.journal(forestId)

  def head(forestId: ForestId): Long = underlying.head(forestId)

  def history(actor: ActorId, conversationId: ConversationId,
              limit: Int): Option[List[HistoryEvent]] =
    mode match
      // M8 D4: legacy flat path; readonly refuses. The Plant arm is defensive ONLY (this
      // entry point refuses plant before any resource is acquired).
      case PrivateMode.Readonly | PrivateMode.Plant => None
      case _                                        => underlying.history(actor, conversationId, limit)

  // ---- ForestStore write boundary (mode-gated) ----

  /**
   * `shadow` and the M8 `readonly` live mode: the closed `Unavailable` refusal WITHOUT
   * touching the wrapped store (no receipt, no audit, no journal, no state; a later `serve`
   * run can still use the commandId) — the existing shadow WRITE semantics are PRESERVED
   * verbatim (no user writes/claims/control). `serve`: the original store policy
   * (grants/lifecycle/idempotency) decides — unchanged.
   */
  def submit(command: Command): CommandOutcome =
    mode match
      case PrivateMode.Serve =>
        underlying.submit(command)
      // M9: defensive ONLY — this entry point refuses plant before any resource is
      // acquired; the arm keeps the fence fail closed for that mode regardless.
      case PrivateMode.Shadow | PrivateMode.Readonly | PrivateMode.Plant =>
        CommandOutcome(
          reply = Reply.Unavailable,
          commandId = command.commandId,
          replayed = false,
          revision = -1L,
        )

  // ---- ForestReadStore read surface (delegate; trait defaults that would DEGRADE the
  //      production overrides are overridden here so the wrapped store's exact behavior is kept) ----

  def window(actor: ActorId, forestId: ForestId,
             request: WindowRequest): WindowPage =
    underlying.window(actor, forestId, request)

  override def windowWithCoverage(actor: ActorId, forestId: ForestId,
                                  request: WindowRequest, afterHead: Long): WindowPage =
    underlying.windowWithCoverage(actor, forestId, request, afterHead)

  def resolve(actor: ActorId, forestId: ForestId,
              nodeId: NodeId): ResolveResult =
    underlying.resolve(actor, forestId, nodeId)

  def readHistory(actor: ActorId, forestId: ForestId, nodeId: NodeId,
                  cursor: Option[HistoryCursor], limit: Int): HistoryPage =
    underlying.readHistory(actor, forestId, nodeId, cursor, limit)

  override def readRichHistory(actor: ActorId, forestId: ForestId, nodeId: NodeId,
                               cursor: Option[HistoryCursor], limit: Int): HistoryPage =
    underlying.readRichHistory(actor, forestId, nodeId, cursor, limit)

  def journalCoverage(forestId: ForestId): Long = underlying.journalCoverage(forestId)

  def journalSince(forestId: ForestId, afterSeq: Long, limit: Int): List[JournalEntry] =
    underlying.journalSince(forestId, afterSeq, limit)

  def awaitJournalChange(forestId: ForestId, atLeastSeq: Long, timeoutMillis: Long): Boolean =
    underlying.awaitJournalChange(forestId, atLeastSeq, timeoutMillis)

  def covers(forestId: ForestId, afterHead: Long, throughHead: Long): Boolean =
    underlying.covers(forestId, afterHead, throughHead)

  override def journalRange(forestId: ForestId, afterHead: Long, throughHead: Long)
      : Option[List[JournalEntry]] =
    underlying.journalRange(forestId, afterHead, throughHead)

  override def routingSample(forestId: ForestId): (Long, Long, Option[RoutingStamp]) =
    underlying.routingSample(forestId)

  override def routingUpdate(forestId: ForestId, previousHead: Long, suffixHeads: Int)
      : Option[RoutingUpdate] =
    underlying.routingUpdate(forestId, previousHead, suffixHeads)

  override def openRoutingWatch(forestId: ForestId): RoutingWatch =
    underlying.openRoutingWatch(forestId)

  // ---- fixture-only topology hooks: refused in the private runtime (never called by any
  //      server production path; defense in depth) ----

  def addNode(node: TreeNode, events: List[HistoryEvent] = Nil): Unit =
    throw new PrivateWriteRefused("the private runtime never mutates topology directly (addNode)")

  def removeNode(nodeId: NodeId): Int =
    throw new PrivateWriteRefused("the private runtime never mutates topology directly (removeNode)")

  def updateSeverity(nodeId: NodeId, severity: Long): Unit =
    throw new PrivateWriteRefused("the private runtime never mutates topology directly (updateSeverity)")

  // ---- ingest boundary (mode-gated accept; read hooks delegate) ----

  def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
    mode match
      // M9: defensive ONLY — this entry point refuses plant before any resource is
      // acquired; the same retryable UnavailableScope semantics apply.
      case PrivateMode.Shadow | PrivateMode.Plant => Left(IngestError.UnavailableScope)
      // serve AND the M8 readonly live mode: mirror ingest ONLY through the separately
      // authenticated hook (the HTTP Bearer producer gate already ran; no mounted token
      // => the hook is absent => fail-closed 503).
      case PrivateMode.Serve | PrivateMode.Readonly =>
        ingest match
          case Some(store) => store.accept(forestId, batch)
          case None        => Left(IngestError.UnavailableScope)

  def ingestEvent(forestId: ForestId, id: EventId): Option[IngestEvent] =
    ingest.flatMap(_.ingestEvent(forestId, id))

  def ingestNode(forestId: ForestId, node: NodeId): Option[IngestNodeRecord] =
    ingest.flatMap(_.ingestNode(forestId, node))

  def ingestManaged(forestId: ForestId, conversation: ConversationId)
      : Option[ManagedRecord] =
    ingest.flatMap(_.ingestManaged(forestId, conversation))

  /** No-op: the fence never owns the wrapped store (the bootstrap Resource owns closure). */
  override def close(): Unit = ()

// ------------------------------------------------------------------ session resolver

/**
 * READ-ONLY verification of EXISTING session cookies against the EXTERNAL private gateway
 * session table (server/m5-private.md §3; M5-D2 correction). There is NO issuer here: `issue`
 * fails closed (and the test-session route does not exist in the private runtime anyway).
 *
 * Resolution contract (M5-D2):
 *  - the ONLY session source is the dedicated, externally provisioned, schema-qualified
 *    gateway table [[PrivateGatewaySessions]] (`private_auth.sessions`). The synthetic
 *    `df_server_test_sessions` table is NEVER consulted — not even incidentally (no code
 *    path here touches it, and [[PrivateGatewaySessions.SelectActiveSql]] references it
 *    nowhere);
 *  - the app role holds READ-ONLY SELECT; the query takes TOKEN DIGESTS only (SHA-256 hex of
 *    the raw cookie via [[SessionTokens.sha256Hex]]) — the raw token never reaches SQL and
 *    the digest never leaves this module;
 *  - each returned row is validated: a BOUNDED individual actor (non-empty, <= 128 chars,
 *    ASCII letters/digits/`. _ - @ +`) and expiry (re-checked app-side against the SQL
 *    `expires_at >` filter); revocation is enforced by the SQL `revoked_at IS NULL` filter;
 *  - missing table/columns, malformed rows, oversize/empty tokens, ANY SQL error =>
 *    ANONYMOUS (`None`) — fail closed, no leak, nothing logged;
 *  - HTTP routes and the WebSocket upgrade share THIS resolver (identical validation on both
 *    surfaces).
 *
 * The lookup seam receives the DIGEST and is injectable for tests (no database, no fixture
 * credential access, no session creation).
 */
final class PrivateGatewaySessionResolver(
    lookup: String => IO[Option[(String, Instant)]],
) extends SessionStore:

  private val MaxTokenLength: Int = 256
  private val MaxActorLength: Int = 128

  /** Bounded individual-actor charset: ASCII letters/digits plus `. _ - @ +` only. */
  private def isActorChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
      c == '.' || c == '_' || c == '-' || c == '@' || c == '+'

  def issue(actor: String, ttl: FiniteDuration): IO[IssuedSession] =
    IO.raiseError(new UnsupportedOperationException(
      "the private runtime never issues sessions (no issuer; IdP/gateway integration required)"))

  /**
   * M5-D4: the ATOMIC private verification — ONE bounded gateway lookup returning
   * (actor, MANDATORY unexpired expiry), or `None` for ANY missing/malformed/failed
   * case. There is NO session without an expiry and NO fallback path: a second, separate
   * expiry lookup could fail or see a revoked row between the two (the old fail-open
   * condition produced an unbounded WS) — the private HTTP gates and the WS upgrade
   * consume THIS single result instead.
   */
  def verify(rawToken: String): IO[Option[(String, Instant)]] =
    guarded(rawToken).flatMap {
      case None => IO.pure(None)
      case Some(token) =>
        lookup(SessionTokens.sha256Hex(token)).handleError(_ => None).map {
          case Some((actor, expiresAt)) if validActor(actor) && !expired(expiresAt) =>
            Some((actor, expiresAt))
          case _ => None // malformed/expired/revoked row => anonymous (no leak)
        }
    }

  // The trait surface rides the SAME single validated call (no second lookup path).
  def resolve(rawToken: String): IO[Option[String]] = verify(rawToken).map(_.map(_._1))

  def expiresAt(rawToken: String): IO[Option[Instant]] = verify(rawToken).map(_.map(_._2))

  /** The private runtime never reports a session count (the session store is external). */
  def liveCount: IO[Int] = IO.pure(0)

  private def expired(at: Instant): Boolean = !at.isAfter(Instant.now())

  private def validActor(actor: String): Boolean =
    // M8 D2: a MISSING identity (null actor column from a malformed external row) fails
    // closed — the null check precedes every method call (no NPE path out of `verify`).
    actor != null && actor.nonEmpty && actor.length <= MaxActorLength && actor.forall(isActorChar)

  private def guarded(rawToken: String): IO[Option[String]] =
    if rawToken.isEmpty || rawToken.length > MaxTokenLength then IO.pure(None)
    else IO.pure(Some(rawToken))

object PrivateGatewaySessionResolver:

  /**
   * Production wiring: the EXTERNAL gateway table ([[PrivateGatewaySessions]]), READ-ONLY —
   * no `init`, no CREATE, no INSERT, no seed, no session creation of any kind. Until the
   * trusted individual IdP/gateway integration lands (rewrite §7 open decision), real
   * sessions do not exist here, so every authentication fails closed (anonymous).
   *
   * M8 D5: `mirrorChecks` (OPTIONAL, default `false`) selects
   * [[PrivateGatewaySessions.SelectActiveMirrorSql]] — the READONLY mirror-bound variant:
   * the SAME active-digest SELECT (the SAME two parameters incl. expiry) PLUS atomic
   * EXISTS checks against the CURRENT mirror membership within the SAME SELECT. The
   * default preserves the frozen wiring BYTE-FOR-BYTE for shadow/serve and every
   * existing caller.
   */
  def fromPool(pool: JdbcPool, mirrorChecks: Boolean = false): PrivateGatewaySessionResolver =
    new PrivateGatewaySessionResolver(digest =>
      pool.use { connection =>
        IO.blocking {
          val sql = if mirrorChecks then PrivateGatewaySessions.SelectActiveMirrorSql
                    else PrivateGatewaySessions.SelectActiveSql
          val statement = connection.prepareStatement(sql)
          try
            statement.setString(1, digest)
            statement.setObject(2, java.sql.Timestamp.from(Instant.now()))
            val result = statement.executeQuery()
            try
              if result.next() then
                Some((result.getString(1), result.getTimestamp(2).toInstant))
              else None
            finally result.close()
          finally statement.close()
        }
      })

/**
 * The EXACT external interface contract (server/m5-private.md §3.1) — provisioned and OWNED
 * by the trusted individual gateway/IdP OUTSIDE the public schema; this runtime ONLY ever
 * SELECTs from it and NEVER creates it or any row (M5-D2: no provisioning here, no reliance
 * on real provisioning). Column semantics:
 *  - `token_digest`  PRIMARY KEY — SHA-256 (lowercase hex) of the raw session token; the
 *    raw token is NEVER stored here and NEVER sent to this module;
 *  - `actor`         the bounded individual identity (validated app-side: <= 128 chars,
 *    ASCII letters/digits/`. _ - @ +`);
 *  - `expires_at`    TIMESTAMPTZ, strict expiry filter (`expires_at > now()`);
 *  - `revoked_at`    NULL = active; any value = revoked (`revoked_at IS NULL` filter).
 * The app role (`darkforest_app`) holds SELECT ONLY on this table/schema.
 */
object PrivateGatewaySessions:
  val Schema: String = "private_auth"
  val Table: String = "private_auth.sessions"
  val SelectActiveSql: String =
    "SELECT actor, expires_at FROM private_auth.sessions " +
      "WHERE token_digest = ? AND expires_at > ? AND revoked_at IS NULL"

  /**
   * M8 D5: the READONLY MIRROR variant — the EXACT same active-digest SELECT (the SAME
   * two parameters: `token_digest = ?`, `expires_at > ?`) PLUS, ATOMICALLY within the
   * SAME SELECT (ONE consistent snapshot — no second lookup that could race between
   * the two), two EXISTS checks against the CURRENT mirror membership state:
   *  1. a `membership_grants` Read row for the session's ACTOR
   *     (`actor_id = s.actor`) on forest 'main' / workspace 'mirror';
   *  2. the `workspaces` registration of the same forest/workspace.
   * The HTTP gates and EVERY WS outbound revalidation consume this single SELECT, so a
   * revoked mirror grant (or a de-registered workspace) cuts the session on the very
   * next request/dequeue. The forest/workspace literals are the fixed private constants
   * ([[PrivateConfig.ForestIdValue]] = "main"; the mirror workspace is "mirror").
   */
  val SelectActiveMirrorSql: String =
    "SELECT s.actor, s.expires_at FROM private_auth.sessions s " +
      "WHERE s.token_digest = ? AND s.expires_at > ? AND s.revoked_at IS NULL " +
      "AND EXISTS (SELECT 1 FROM membership_grants mg " +
      "WHERE mg.forest_id = 'main' AND mg.workspace_id = 'mirror' " +
      "AND mg.actor_id = s.actor AND mg.permission = 'Read') " +
      "AND EXISTS (SELECT 1 FROM workspaces w " +
      "WHERE w.forest_id = 'main' AND w.workspace_id = 'mirror')"