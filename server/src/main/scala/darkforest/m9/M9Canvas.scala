package darkforest.server

import cats.effect.IO
import cats.syntax.all.*
import darkforest.core.Creation
import darkforest.core.ingest.Validate.isCanonicalUuid
import darkforest.wire.M9Receipt
import java.net.{Proxy, URI}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import javax.net.ssl.HttpsURLConnection
import scala.util.Using

/** The individual is identified by the signed API credential, NEVER by an
  * actor header. Only the native, reservation-aware endpoint may start a
  * conversation. In particular there is no fallback to the unguarded legacy
  * /api/conversations endpoint or a shared session key. */
private[server] trait M9Transport:
  def exchange(create: Boolean, uuid: String, identityRef: String): IO[Option[String]]

private[server] final class M9Https(
    origin: PrivateAuthority,
    readIndividual: String => IO[String] = ref => PrivateSecrets.readRequired(s"/run/secrets/m9-users/$ref"),
    loopbackTls: Option[javax.net.ssl.SSLSocketFactory] = None,
) extends M9Transport:
  require(loopbackTls.isEmpty || origin.host == "127.0.0.1")
  def exchange(create: Boolean, uuid: String, identityRef: String): IO[Option[String]] = IO.defer {
    require(isCanonicalUuid(uuid) && isCanonicalUuid(identityRef))
    readIndividual(identityRef).flatMap { token =>
      IO.interruptibleMany {
        require(token.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"))
        val url = URI.create(s"${origin.origin}/api/df-m9/conversations/$uuid").toURL
        val http = url.openConnection(Proxy.NO_PROXY).asInstanceOf[HttpsURLConnection]
        try
          loopbackTls.foreach(factory => http.setSSLSocketFactory(factory))
          http.setUseCaches(false)
          http.setInstanceFollowRedirects(false)
          http.setConnectTimeout(2000)
          http.setReadTimeout(3000)
          http.setRequestProperty("Authorization", "Bearer " + token)
          http.setRequestProperty("Accept", "application/json")
          if create then
            http.setRequestMethod("POST")
            // Fixed-length streaming mode prevents automatic POST replay on a
            // dropped response. The request has no user-controlled fields.
            http.setFixedLengthStreamingMode(0)
            http.setDoOutput(true)
            http.getOutputStream.close()
          else http.setRequestMethod("GET")
          http.getResponseCode match
            case 404 if !create => None
            case code if code == (if create then 201 else 200) =>
              require(Option(http.getContentType).exists(_.takeWhile(_ != ';').trim == "application/json"))
              val bytes = Using.resource(http.getInputStream)(_.readNBytes(8193))
              require(bytes.length <= 8192)
              Some(UTF_8.newDecoder.decode(ByteBuffer.wrap(bytes)).toString)
            case _ => throw new CanvasIoError("unconfirmed native response")
        finally http.disconnect()
      }
    }
  }.handleErrorWith(_ => IO.raiseError(new CanvasIoError("native transport unavailable")))

private[server] final case class M9Target(identityRef: String, profileId: String)

private[server] final class M9Canvas(
    settings: M9Settings,
    resolve: (String, String) => IO[Option[M9Target]],
    transport: M9Transport,
) extends CanvasAdapter:
  private def check(uuid: String, workspace: String, profile: String, create: Boolean): IO[Boolean] =
    IO.defer {
      require(isCanonicalUuid(uuid) && workspace == M9Settings.Workspace)
      resolve(uuid, profile).flatMap {
        case None => IO.raiseError(new CanvasIoError("reservation unavailable"))
        case Some(target) => transport.exchange(create, uuid, target.identityRef).map {
          case Some(body) if M9Receipt.matches(body, uuid, settings.scope, settings.workspace, target.profileId) => true
          case None if !create => false
          case _ => throw new CanvasIoError("missing native witness")
        }
      }
    }.handleErrorWith(_ => IO.raiseError(new CanvasIoError("native outcome unknown")))

  def create(r: CanvasCreateRequest): IO[CanvasCreateReply] =
    if r.forestId != "main" || !isCanonicalUuid(r.uuid) || r.conversationId != Creation.canonicalId(r.uuid).value then
      IO.pure(CanvasCreateReply.Refused(CanvasReasons.BindingInvalid))
    else check(r.uuid, r.workspaceId, r.profile, true).as(CanvasCreateReply.Accepted)

  def lookup(uuid: String, workspaceId: String, profile: String): IO[CanvasLookupReply] =
    check(uuid, workspaceId, profile, false).map(found => if found then CanvasLookupReply.Found else CanvasLookupReply.NotFound)

  def close(): Unit = ()
