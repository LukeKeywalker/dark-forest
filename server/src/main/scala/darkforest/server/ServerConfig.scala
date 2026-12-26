package darkforest.server

import scala.concurrent.duration.FiniteDuration
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Startup configuration for the M1 server, parsed from environment variables
 * (server/contract.md §1). Validation is fail-fast and never echoes secrets.
 *
 * M1 is loopback-only and synthetic-only: the bind host must be a loopback address and the
 * PostgreSQL URL must be a loopback JDBC URL (the disposable instance from
 * `tools/engine/pg-lifecycle.sh`).
 */
final case class ServerConfig(
    bindHost: String,
    port: Int,
    pgUrl: String,
    pgUser: String,
    pgPassword: String,
    assetRoot: Option[Path],
    sessionTtlSeconds: Long,
    dbConcurrency: Int,
    windowPollMs: Long,
    ingestToken: Option[String],
    allowedHosts: Set[String],
    forestId: String,
    // ---- M2 progressive-forest bounds (defaults = browser/m2-contract.md §8; additive) ----
    /** Total per-socket queued+in-flight payload bound INCLUDING the command reserve. */
    m2PayloadBudgetBytes: Int = 1024 * 1024,
    /** Explicit stalled-reader (no-ACK) disconnect timeout. */
    m2StallTimeoutMs: Long = 10000,
    /** Scoped grant/session revalidation interval per progressive socket. */
    m2RevalidateMs: Long = 30000,
    /**
     * Clock-driven projection tick (server-wide ONE timer): sessions with a live baseline
     * re-read + diff on it WITHOUT any head/coverage change (timer-driven stale-badge
     * patching; m2-reads.md §5 known-limits (4) — the store carries no clock).
     */
    m2ProjectionTickMs: Long = 2000,
    /**
     * Bounded server-level RFC6455 IDLE keepalive cadence (one real Ping per authenticated
     * socket per interval). Purpose: keep an IDLE-but-healthy WebSocket alive BELOW the
     * transport idle expiry — http4s Ember applies its own `idleTimeout` to WebSocket
     * connections independently of any application timer (EmberServerBuilder idleTimeout,
     * defaulting to `org.http4s.server.defaults.IdleTimeout`; this app never overrides it),
     * so a socket with no application traffic can be reaped by the transport even though it
     * is perfectly healthy. The Ping stream is a TRANSPORT keepalive ONLY: it is NOT a
     * bypass for the finite stall deadline (no-ACK readers are still disconnected by the
     * stall watchdog), auth, revalidation, queue bounds, or termination — a Ping carries no
     * application payload, reserves no credit, and never resets the stall deadline. The
     * cadence MUST stay below the effective transport idle expiry; the client answers a real
     * Ping with a real Pong (RFC6455), which is itself inbound activity. NOT a dummy
     * application heartbeat and NOT a client-side reconnect.
     */
    m2WsKeepAliveMs: Long = 10000,
    // ---- M3 outbox worker + fake Canvas bounds (server/m3-outbox.md §5; additive) ----
    /** Idle poll interval (backoff floor) for the ONE bounded outbox worker. */
    m3OutboxPollMs: Long = 250,
    /** Idle backoff cap: bounds PG connection churn at steady state. */
    m3OutboxBackoffMaxMs: Long = 5000,
    /** Periodic READ-ONLY `abandoned` recovery deadline (also runs at startup). */
    m3OutboxRecoverMs: Long = 15000,
    /** Per network PHASE bound (connect / handshake / action) of the fake Canvas adapter. */
    m3CanvasTimeoutMs: Long = 2000,
    /**
     * `DF_M3_FAKE_CANVAS_PORT`: ABSENT = the in-process deterministic synthetic fake.
     * A numeric ephemeral port (1024..65535) selects the ISOLATED loopback fake adapter
     * (server/m3-outbox.md §6) — pinned to 127.0.0.1 in code, synthetic-handshake-gated,
     * and requiring the explicit activation + per-run nonce below. NEVER a URL/host input.
     */
    m3FakeCanvasPort: Option[Int] = None,
    /** Per-run in-memory handshake nonce (32..256 lowercase hex chars); REQUIRED with the
     *  port; NEVER printed or logged (server/m3-outbox.md §5/§6). */
    m3FakeCanvasNonce: Option[String] = None,
    // ---- M4 management/explanation switches (server/m4-contract.md §2; additive) ----
    /** `DF_M4_MANAGE`: ABSENT = management DISABLED (fail-closed default); `synthetic` =
     *  the explicit synthetic injection. INDEPENDENT of DF_M4_EXPLAIN and NEVER a grant
     *  source (the grant is the ACTUAL same-workspace Read+Manage membership). */
    m4ManageEnabled: Boolean = false,
    /** `DF_M4_EXPLAIN`: ABSENT = explanation DISABLED (fail-closed default); `synthetic` =
     *  the explicit synthetic injection. Explanations are REQUEST-ONLY — nothing here ever
     *  schedules or auto-retries one. */
    m4ExplainEnabled: Boolean = false,
    /**
     * `DF_M4_NOW_SECONDS` (M4-J1, server/m4-reads.md §4): ABSENT (or blank) = every
     * projection sweep takes its OWN fresh system clock reading (the frozen default —
     * byte-identical M1–M3 behavior). A present value is an EXPLICIT synthetic test clock:
     * the trusted injected "now" (Unix seconds) carried on M4-gated window reads
     * ([[darkforest.core.WindowRequest.nowSeconds]]) so one sweep's view-filter time
     * predicate and run-info enrichment share ONE clock. It is NEVER client-supplied (no
     * wire frame field maps onto it), NEVER an auth/logout input, and is validated
     * finite/non-negative/within the 2^53 exact bound (the wire M4ViewCodec discipline).
     */
    m4NowSeconds: Option[Double] = None,
    /**
     * `DF_DEMO_MODE` (M5 isolated demo, server/m5-demo.md §1): ABSENT (or blank) = demo
     * DISABLED (the frozen fail-closed default — byte-identical M1–M4 behavior); exactly
     * `synthetic` = the isolated demo account picker surface is ACTIVE (demo routes +
     * demo WS upgrade only). ANY other value is a configuration error (fail-fast, the
     * raw value is never echoed). NOT authentication: an isolated mock demo identity for
     * the Dark Forest demo only; the private runtime rejects this key entirely
     * ([[PrivateConfig.fromEnv]] inherited-control gate) and never serves demo APIs.
     */
    demoModeEnabled: Boolean = false,
):
  def sessionTtl: FiniteDuration = FiniteDuration(sessionTtlSeconds, "seconds")

object ServerConfig:

  private val LoopbackHosts = Set("127.0.0.1", "localhost", "::1")

  /** M1 forest id; A's seed (`tools/engine/contract.md` §5) creates exactly one: `main`. */
  val DefaultForestId: String = "main"

  def fromEnv(env: Map[String, String]): Either[String, ServerConfig] =
    for
      bindHost <- loopback(env.getOrElse("DF_BIND_HOST", "127.0.0.1"))
      port <- intInRange(env.getOrElse("DF_PORT", "0"), 0, 65535, "DF_PORT")
      pgUrl <- pgUrl(env)
      pgUser = env.getOrElse("DF_PG_USER", "")
      pgPassword = env.getOrElse("DF_PG_PASSWORD", "")
      assetRoot <- assetRoot(env.get("DF_ASSET_ROOT"))
      sessionTtl <- longInRange(env.getOrElse("DF_SESSION_TTL_SECONDS", "3600"), 1, 86400,
        "DF_SESSION_TTL_SECONDS")
      dbConcurrency <- intInRange(env.getOrElse("DF_DB_CONCURRENCY", "4"), 1, 16, "DF_DB_CONCURRENCY")
      windowPollMs <- longInRange(env.getOrElse("DF_WINDOW_POLL_MS", "250"), 50, 60000, "DF_WINDOW_POLL_MS")
      ingestToken = env.get("DF_INGEST_TOKEN").filter(_.nonEmpty)
      allowedHosts = env.get("DF_ALLOWED_HOSTS").fold(Set.empty[String])(_.split(',')
        .map(_.trim.toLowerCase).filter(_.nonEmpty).toSet)
      forestId = DefaultForestId
      m2PayloadBudgetBytes <- intInRange(env.getOrElse("DF_M2_PAYLOAD_BUDGET_BYTES", "1048576"),
        4096, 64 * 1024 * 1024, "DF_M2_PAYLOAD_BUDGET_BYTES")
      m2StallTimeoutMs <- longInRange(env.getOrElse("DF_M2_STALL_TIMEOUT_MS", "10000"),
        100, 600000, "DF_M2_STALL_TIMEOUT_MS")
      m2RevalidateMs <- longInRange(env.getOrElse("DF_M2_REVALIDATE_MS", "30000"),
        50, 3600000, "DF_M2_REVALIDATE_MS")
      m2ProjectionTickMs <- longInRange(env.getOrElse("DF_M2_PROJECTION_TICK_MS", "2000"),
        50, 3600000, "DF_M2_PROJECTION_TICK_MS")
      m2WsKeepAliveMs <- longInRange(env.getOrElse("DF_M2_WS_KEEPALIVE_MS", "10000"),
        500, 600000, "DF_M2_WS_KEEPALIVE_MS")
      m3OutboxPollMs <- longInRange(env.getOrElse("DF_M3_OUTBOX_POLL_MS", "250"), 50, 60000,
        "DF_M3_OUTBOX_POLL_MS")
      m3OutboxBackoffMaxMs <- longInRange(env.getOrElse("DF_M3_OUTBOX_BACKOFF_MAX_MS", "5000"),
        100, 600000, "DF_M3_OUTBOX_BACKOFF_MAX_MS")
      m3OutboxRecoverMs <- longInRange(env.getOrElse("DF_M3_OUTBOX_RECOVER_MS", "15000"),
        1000, 3600000, "DF_M3_OUTBOX_RECOVER_MS")
      m3CanvasTimeoutMs <- longInRange(env.getOrElse("DF_M3_CANVAS_TIMEOUT_MS", "2000"),
        100, 120000, "DF_M3_CANVAS_TIMEOUT_MS")
      fakeCanvas <- fakeCanvasConfig(env)
      m4ManageEnabled <- syntheticSwitch(env.get("DF_M4_MANAGE"), "DF_M4_MANAGE")
      m4ExplainEnabled <- syntheticSwitch(env.get("DF_M4_EXPLAIN"), "DF_M4_EXPLAIN")
      m4NowSeconds <- frozenNowSeconds(env.get("DF_M4_NOW_SECONDS"))
      demoModeEnabled <- syntheticSwitch(env.get("DF_DEMO_MODE"), "DF_DEMO_MODE")
    yield ServerConfig(
      bindHost = bindHost,
      port = port,
      pgUrl = pgUrl,
      pgUser = pgUser,
      pgPassword = pgPassword,
      assetRoot = assetRoot,
      sessionTtlSeconds = sessionTtl,
      dbConcurrency = dbConcurrency,
      windowPollMs = windowPollMs,
      ingestToken = ingestToken,
      allowedHosts = allowedHosts,
      forestId = forestId,
      m2PayloadBudgetBytes = m2PayloadBudgetBytes,
      m2StallTimeoutMs = m2StallTimeoutMs,
      m2RevalidateMs = m2RevalidateMs,
      m2ProjectionTickMs = m2ProjectionTickMs,
      m2WsKeepAliveMs = m2WsKeepAliveMs,
      m3OutboxPollMs = m3OutboxPollMs,
      m3OutboxBackoffMaxMs = m3OutboxBackoffMaxMs,
      m3OutboxRecoverMs = m3OutboxRecoverMs,
      m3CanvasTimeoutMs = m3CanvasTimeoutMs,
      m3FakeCanvasPort = fakeCanvas._1,
      m3FakeCanvasNonce = fakeCanvas._2,
      m4ManageEnabled = m4ManageEnabled,
      m4ExplainEnabled = m4ExplainEnabled,
      m4NowSeconds = m4NowSeconds,
      demoModeEnabled = demoModeEnabled,
    )

  /**
   * M4 synthetic switch parsing (server/m4-contract.md §2): ABSENT (or blank) = DISABLED
   * (the fail-closed default); exactly `synthetic` = the explicit synthetic injection; any
   * other value is a configuration error (fail-fast, no echo of the raw value). The two M4
   * switches are parsed INDEPENDENTLY — neither enables the other.
   */
  private def syntheticSwitch(raw: Option[String], name: String): Either[String, Boolean] =
    raw.map(_.trim).filter(_.nonEmpty) match
      case None => Right(false)
      case Some("synthetic") => Right(true)
      case Some(_) =>
        Left(s"$name must be absent (disabled, fail-closed default) or exactly 'synthetic'")

  /** M4-J1 frozen sweep clock (server/m4-reads.md §4): ABSENT (or blank) = the fresh system
   *  reading (the frozen default). A present value must be a STRICT decimal finite,
   *  non-negative Double within the 2^53 exact bound (the same discipline as the wire
   *  M4ViewCodec numeric bound). Fail-fast; the raw value is NEVER echoed. This clock is a
   *  server-side synthetic injection ONLY — it is never a client clock source and never
   *  feeds auth, expiry, logout or any authorization decision. */
  private val MaxSweepNowMagnitude: Double = 9007199254740992.0

  private val DecimalNumber: scala.util.matching.Regex =
    """^[0-9]+(\.[0-9]+)?([eE][+-]?[0-9]+)?$""".r

  private def frozenNowSeconds(raw: Option[String]): Either[String, Option[Double]] =
    raw.map(_.trim).filter(_.nonEmpty) match
      case None => Right(None)
      case Some(value) if DecimalNumber.matches(value) =>
        scala.util.Try(value.toDouble).toEither
          .left.map(_ =>
            "DF_M4_NOW_SECONDS must be a finite non-negative number within the 2^53 exact bound")
          .flatMap { parsed =>
            if !parsed.isFinite || parsed.isNaN || parsed < 0.0 || parsed > MaxSweepNowMagnitude then
              Left("DF_M4_NOW_SECONDS must be a finite non-negative number within the 2^53 exact bound")
            else Right(Some(parsed))
          }
      case Some(_) =>
        // Malformed grammar (hex, NaN/Infinity spellings, signs, units, empty tail, ...):
        // refused by the shape check BEFORE any numeric conversion — no echo of the raw value.
        Left("DF_M4_NOW_SECONDS must be a finite non-negative number within the 2^53 exact bound")

  private def loopback(candidate: String): Either[String, String] =
    val normalized = candidate.trim.toLowerCase
    if LoopbackHosts.contains(normalized) then Right(normalized)
    else Left(s"DF_BIND_HOST must be a loopback host (127.0.0.1/localhost/::1) in M1; got a non-loopback value")

  /** The disposable PG must be loopback-only (tools/engine/contract.md §4). */
  private def pgUrl(env: Map[String, String]): Either[String, String] =
    env.get("DF_PG_URL").map(_.trim).filter(_.nonEmpty) match
      case None =>
        Left("DF_PG_URL is required (disposable loopback PostgreSQL; see tools/engine/contract.md §4)")
      case Some(url) =>
        val lower = url.toLowerCase
        if lower.startsWith("jdbc:postgresql://") then
          val authority = lower.stripPrefix("jdbc:postgresql://")
          val hostPart = authority.takeWhile(c => c != '/' && c != '?' && c != ':')
          val host = hostPart.stripPrefix("//")
          val hostOnly = host.takeWhile(_ != ':')
          if LoopbackHosts.contains(hostOnly) then Right(url)
          else Left("DF_PG_URL must point at a loopback host in M1")
        else Left("DF_PG_URL must be a jdbc:postgresql:// URL")

  private def assetRoot(candidate: Option[String]): Either[String, Option[Path]] =
    candidate.map(_.trim).filter(_.nonEmpty) match
      case None => Right(None)
      case Some(raw) =>
        val path = Paths.get(raw)
        if path.isAbsolute then Right(Some(path))
        else Left("DF_ASSET_ROOT must be an absolute path")

  private def intInRange(raw: String, min: Int, max: Int, name: String): Either[String, Int] =
    scala.util.Try(raw.trim.toInt).toEither.left.map(_ => s"$name must be an integer")
      .flatMap { value =>
        if value >= min && value <= max then Right(value)
        else Left(s"$name must be in [$min, $max]")
      }

  private def longInRange(raw: String, min: Long, max: Long, name: String): Either[String, Long] =
    scala.util.Try(raw.trim.toLong).toEither.left.map(_ => s"$name must be an integer")
      .flatMap { value =>
        if value >= min && value <= max then Right(value)
        else Left(s"$name must be in [$min, $max]")
      }

  /**
   * M3 fake-Canvas selection (server/m3-outbox.md §5). ABSENT `DF_M3_FAKE_CANVAS_PORT` =
   * the in-process synthetic fake. A port (1024..65535) selects the isolated loopback fake
   * and REQUIRES the explicit synthetic activation (`DF_M3_CANVAS_MODE=synthetic`) AND a
   * per-run in-memory nonce (`DF_M3_FAKE_CANVAS_NONCE`, 32..256 lowercase hex chars, even
   * length). Mode/nonce WITHOUT a port is a configuration error (they are meaningless alone).
   * Fail-fast; the nonce is never echoed (only the failure CATEGORY is named).
   */
  private def fakeCanvasConfig(env: Map[String, String]): Either[String, (Option[Int], Option[String])] =
    val portRaw = env.get("DF_M3_FAKE_CANVAS_PORT").map(_.trim).filter(_.nonEmpty)
    val mode = env.get("DF_M3_CANVAS_MODE").map(_.trim).filter(_.nonEmpty)
    val nonceRaw = env.get("DF_M3_FAKE_CANVAS_NONCE").map(_.trim).filter(_.nonEmpty)
    (portRaw, mode, nonceRaw) match
      case (None, None, None) => Right((None, None))
      case (None, Some(_), None) | (None, None, Some(_)) | (None, Some(_), Some(_)) =>
        Left("DF_M3_CANVAS_MODE / DF_M3_FAKE_CANVAS_NONCE are only meaningful together with DF_M3_FAKE_CANVAS_PORT")
      case (Some(rawPort), rawMode, rawNonce) =>
        for
          port <- intInRange(rawPort, 1024, 65535, "DF_M3_FAKE_CANVAS_PORT")
          _ <-
            if rawMode.contains("synthetic") then Right(())
            else Left("DF_M3_FAKE_CANVAS_PORT requires the explicit synthetic activation DF_M3_CANVAS_MODE=synthetic")
          nonce <- rawNonce match
            case None =>
              Left("DF_M3_FAKE_CANVAS_PORT requires a per-run DF_M3_FAKE_CANVAS_NONCE (32..256 lowercase hex characters)")
            case Some(value)
                if value.length >= 32 && value.length <= 256 && value.length % 2 == 0 &&
                  value.forall(c => "0123456789abcdef".contains(c)) =>
              Right(value)
            case Some(_) =>
              Left("DF_M3_FAKE_CANVAS_NONCE must be 32..256 lowercase hex characters (even length)")
        yield (Some(port), Some(nonce))
