package darkforest.server

import org.http4s.Headers
import org.typelevel.ci.CIString

/**
 * Same-origin / loopback guard shared by every state-changing HTTP route and the WebSocket
 * upgrade (rewrite plan §4: "Validate Origin during upgrade"; OWASP WebSocket guidance).
 *
 * Rules (server/contract.md §3.2), mirroring the characterized old dashboard:
 *  - proxy-forwarding headers (`Forwarded`, `X-Forwarded-*`) are rejected outright;
 *  - the `Host` header must be present and its host part loopback (or explicitly allowed);
 *  - `Origin` must equal the request's own origin (`http://<Host>`); it is required on the WS
 *    upgrade and optional-but-checked on synthetic test-session POSTs.
 *
 * Rejections never echo untrusted content (only the closed rejection kind).
 */
enum OriginRejection:
  case ForwardedHeaders
  case MissingHost
  case BadHost
  case MissingOrigin
  case OriginMismatch

object OriginGuard:

  val LoopbackHosts: Set[String] = Set("127.0.0.1", "localhost", "::1", "[::1]")

  private val ForwardedHeaderNames = List("Forwarded", "X-Forwarded-For", "X-Forwarded-Host",
    "X-Forwarded-Proto")

  /** Host part of a `Host`/`Origin` authority (port stripped, brackets kept for IPv6). */
  private def hostPart(authority: String): String =
    val withoutPort =
      if authority.startsWith("[") then
        val close = authority.indexOf(']')
        if close >= 0 then authority.take(close + 1) else authority
      else authority.takeWhile(_ != ':')
    withoutPort.toLowerCase

  private def headerValue(headers: Headers, name: String): Option[String] =
    headers.get(CIString(name)).map(_.head.value).filter(_.nonEmpty)

  /**
   * @param requiredOrigin true for the WebSocket upgrade (browsers always send Origin),
   *                       false for synthetic test-session POSTs (harness/curl may omit it).
   * @return the expected same-origin base `http://<host>` on success.
   */
  def check(
      headers: Headers,
      requiredOrigin: Boolean,
      allowedHosts: Set[String] = Set.empty,
  ): Either[OriginRejection, String] =
    if ForwardedHeaderNames.exists(name => headerValue(headers, name).isDefined) then
      Left(OriginRejection.ForwardedHeaders)
    else
      headerValue(headers, "Host") match
        case None => Left(OriginRejection.MissingHost)
        case Some(hostHeader) =>
          if hostHeader.exists(c => c == '/' || c == ' ' || c < ' ') then Left(OriginRejection.BadHost)
          else
            val host = hostPart(hostHeader)
            if !LoopbackHosts.contains(host) && !allowedHosts.contains(host) then
              Left(OriginRejection.BadHost)
            else
              val origin = s"http://$hostHeader"
              headerValue(headers, "Origin") match
                case None if requiredOrigin => Left(OriginRejection.MissingOrigin)
                case None => Right(origin)
                case Some(value) =>
                  if value.toLowerCase == origin.toLowerCase then Right(origin)
                  else Left(OriginRejection.OriginMismatch)
