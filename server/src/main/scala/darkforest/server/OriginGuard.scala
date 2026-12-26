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

/**
 * Closed rejection vocabulary for the M5 PRIVATE-RUNTIME strict gate
 * (server/m5-private.md §4). Same no-echo discipline as [[OriginRejection]]: only the closed
 * kind is ever surfaced; untrusted header content is NEVER echoed.
 */
enum PrivateOriginRejection:
  case ForwardedHeaders
  case MissingHost
  case DuplicateHost
  case HostMismatch
  case MissingOrigin
  case DuplicateOrigin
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

  // ------------------------------------------------------------------ M5 private runtime

  /** ALL values of one header (duplicates included; empty list = absent). */
  private def headerEntries(headers: Headers, name: String): List[String] =
    headers.get(CIString(name)).map(_.toList.map(_.value)).getOrElse(Nil)

  /**
   * STRICT private-runtime gate (server/m5-private.md §4) — additive; the frozen M1–M4
   * [[check]] above is UNCHANGED. Rules:
   *  - proxy-forwarding headers (`Forwarded`, `X-Forwarded-*`) are rejected outright by
   *    PRESENCE (even an empty value) — no forwarded identity is ever consulted;
   *  - DUPLICATE `Host` or DUPLICATE `Origin` headers are rejected outright (M5-D2: there is
   *    NO ambiguity resolution — a request carrying two Host/Origin values is refused, even
   *    when both values are individually valid);
   *  - `Host` must be present, well-formed and EXACTLY the configured authority
   *    ([[PrivateAuthority]]): same host (case-insensitive; IPv6 brackets kept) and a port
   *    that either matches the authority's effective port explicitly, or is absent while the
   *    authority uses the implicit 443;
   *  - `Origin`, when `requiredOrigin` (the WebSocket upgrade), must be PRESENT and exactly
   *    `https://<Host>` (the validated raw Host value, scheme included) — the TLS scheme is
   *    terminated at the gateway; the app enforces the public HTTPS authority NAME here;
   *  - on non-upgrade routes `Origin` is optional but, when present, must satisfy the same
   *    exact equality (a cross-site fetch can never match the configured authority).
   *
   * @return the closed rejection kind on failure; `Unit` on success (no origin is echoed).
   */
  def checkPrivate(
      headers: Headers,
      authority: PrivateAuthority,
      requiredOrigin: Boolean,
  ): Either[PrivateOriginRejection, Unit] =
    if ForwardedHeaderNames.exists(name => headerEntries(headers, name).nonEmpty) then
      Left(PrivateOriginRejection.ForwardedHeaders)
    else
      headerEntries(headers, "Host") match
        case Nil => Left(PrivateOriginRejection.MissingHost)
        case _ :: _ :: _ => Left(PrivateOriginRejection.DuplicateHost)
        case hostHeader :: Nil =>
          if hostHeader.isEmpty ||
              hostHeader.exists(c => c == '/' || c == ' ' || c == '\t' || c < ' ') then
            Left(PrivateOriginRejection.HostMismatch)
          else
            val (host, explicitPort) = splitHostAndPort(hostHeader)
            val hostOk = host.toLowerCase == authority.host
            val portOk = explicitPort match
              case None => authority.port == 443 // implicit default only
              case Some(portPart) =>
                portPart.nonEmpty && portPart.length <= 5 && portPart.forall(_.isDigit) &&
                  !(portPart.length > 1 && portPart.startsWith("0")) &&
                  portPart.toIntOption.contains(authority.port)
            if !hostOk || !portOk then Left(PrivateOriginRejection.HostMismatch)
            else
              headerEntries(headers, "Origin") match
                case Nil if requiredOrigin => Left(PrivateOriginRejection.MissingOrigin)
                case Nil => Right(())
                case _ :: _ :: _ => Left(PrivateOriginRejection.DuplicateOrigin)
                case value :: Nil =>
                  if value.toLowerCase == s"https://$hostHeader".toLowerCase then Right(())
                  else Left(PrivateOriginRejection.OriginMismatch)

  /** Host part (brackets kept for IPv6) + optional explicit port of a `Host` header value. */
  private def splitHostAndPort(header: String): (String, Option[String]) =
    if header.startsWith("[") then
      val close = header.indexOf(']')
      if close < 0 then (header, None)
      else
        val host = header.take(close + 1)
        val tail = header.drop(close + 1)
        if tail.isEmpty then (host, None)
        else if tail.head == ':' then (host, Some(tail.tail))
        else (header, None) // malformed: the caller's equality check refuses
    else
      val colon = header.lastIndexOf(':')
      if colon < 0 then (header, None)
      else (header.take(colon), Some(header.drop(colon + 1)))
