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
    )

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
