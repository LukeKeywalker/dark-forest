package darkforest.server

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import darkforest.core.{Creation, CreationConfig, WorkspaceId}

import java.io.{ByteArrayOutputStream, InputStream, OutputStream}
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import scala.util.control.NonFatal

/**
 * M3 Canvas adapter seam (server/m3-outbox.md §3): the typed boundary between the outbox
 * worker and the remote Canvas effect. ONE `create` + ONE read-only `lookup(uuid)` per call
 * site; the worker performs the effect EXACTLY ONCE per dispatch and NEVER re-creates.
 *
 * This is the seam for a FUTURE authorized private integration only — no credentials, no URL
 * configuration, no live path exist in this milestone. The two implementations here are both
 * SYNTHETIC:
 *   - [[FakeCanvasAdapter]] (default): deterministic in-process fake with the registration
 *     checks for the `oak` workspace and the `gardener`/`scout` profiles.
 *   - [[LoopbackCanvasAdapter]]: the e2e-only isolated loopback fake (contract §6), selected
 *     solely by `DF_M3_FAKE_CANVAS_PORT`, pinned to 127.0.0.1, synthetic-handshake-gated.
 *
 * Transport failures raise TYPED errors so the worker can map definite vs uncertain (§2):
 * [[CanvasConnectError]] / [[CanvasHandshakeError]] prove NO action was sent (definite);
 * [[CanvasIoError]] is the ambiguous action phase (the worker then looks up by the SAME uuid).
 */

/** One dispatch unit handed to the adapter (all fields come from the store's [[darkforest.core.OutboxJob]]). */
final case class CanvasCreateRequest(
    forestId: String,
    uuid: String,
    conversationId: String,
    workspaceId: String,
    profile: String,
)

/** The adapter's ANSWER to a create. `Refused` is a DEFINITE failure (the remote answered). */
enum CanvasCreateReply:
  case Accepted
  case Refused(code: String)

/** The adapter's answer to the read-only UUID recovery lookup. */
enum CanvasLookupReply:
  case Found
  case NotFound

/** Closed bounded terminal reason codes the WORKER may settle with (server/m3-outbox.md §2). */
object CanvasReasons:
  // ---- DEFINITE Failed (the remote effect definitely did NOT happen) ----
  val BindingInvalid: String = "bindingInvalid"
  val Unreachable: String = "unreachable"
  val HandshakeFailed: String = "handshakeFailed"
  // Adapter refusal codes (passed through by the worker; §2).
  val UnknownWorkspace: String = "unknownWorkspace"
  val UnknownProfile: String = "unknownProfile"
  val UuidMismatch: String = "uuidMismatch"
  /** Generic fallback for any refusal code OUTSIDE the closed set (still definite). */
  val Refused: String = "refused"
  // ---- Uncertain (the outcome could NOT be established; terminal, never claimable) ----
  val LookupUnresolved: String = "lookupUnresolved"

  /** The adapter refusal codes the worker passes through unchanged. */
  val AdapterRefusals: Set[String] = Set(UnknownWorkspace, UnknownProfile, UuidMismatch)

  /** Map an adapter refusal code into the closed set (unknown codes collapse to `refused`). */
  def refusalCode(code: String): String =
    if AdapterRefusals.contains(code) then code else Refused

/**
 * Base of the phase-tagged transport failures. DEFINITE subclasses ([[CanvasConnectError]],
 * [[CanvasHandshakeError]]) prove no action was sent; [[CanvasIoError]] is the ambiguous
 * action phase.
 */
sealed abstract class CanvasTransportError(message: String)
    extends RuntimeException(s"canvas adapter: $message")

/**
 * DEFINITE transport failure: the TCP connect failed — NOTHING was sent, so no remote effect
 * is possible. Mapped by the worker to `Failed(unreachable)`.
 */
final class CanvasConnectError(message: String)
    extends CanvasTransportError(message)

/**
 * DEFINITE transport failure: the synthetic-only handshake failed or the peer misbehaved
 * DURING it — NO action was ever sent. Mapped to `Failed(handshakeFailed)`.
 */
final class CanvasHandshakeError(message: String)
    extends CanvasTransportError(message)

/**
 * AMBIGUOUS transport failure in the ACTION phase (timeout / malformed / mismatched reply /
 * post-send transport error): a partially delivered request MAY have taken effect remotely.
 * The worker reacts with the read-only SAME-uuid lookup (§4.1), never a second create.
 */
final class CanvasIoError(message: String)
    extends CanvasTransportError(message)

trait CanvasAdapter extends AutoCloseable:
  def create(request: CanvasCreateRequest): IO[CanvasCreateReply]
  /** Read-only recovery lookup. The EXPECTED binding (workspace/profile of the dispatched
   *  job) is supplied so implementations can validate any "found" answer against it; a
   *  mismatch raises [[CanvasIoError]] (ambiguous ⇒ the worker settles Uncertain). */
  def lookup(uuid: String, workspaceId: String, profile: String): IO[CanvasLookupReply]
  override def close(): Unit

object CanvasAdapter:

  /** Resource-scoped adapter selection (server/m3-outbox.md §3/§5): loopback fake iff a port
   *  is configured (validated with the synthetic activation + nonce by [[ServerConfig]]);
   *  otherwise the in-process deterministic fake. */
  def resource(config: ServerConfig): Resource[IO, CanvasAdapter] =
    Resource.make(IO(inProcess(config)))(adapter => IO.blocking(adapter.close()))

  private def inProcess(config: ServerConfig): CanvasAdapter =
    (config.m3FakeCanvasPort, config.m3FakeCanvasNonce) match
      case (None, None) => new FakeCanvasAdapter()
      case (Some(port), Some(nonce)) =>
        new LoopbackCanvasAdapter(port, nonce, config.m3CanvasTimeoutMs)
      case _ =>
        // ServerConfig.fromEnv rejects unpaired values; this is a defensive fail-fast for
        // direct (test) constructions — never a silent fallback.
        throw new IllegalStateException(
          "fake canvas port/nonce must be configured together (server/m3-outbox.md §5)")

/**
 * Default in-process DETERMINISTIC SYNTHETIC fake (server/m3-outbox.md §3). Registration
 * checks against the injected [[CreationConfig]] (synthetic default: `oak` registered;
 * `gardener`/`scout` profiles registered): an unregistered workspace/profile or a broken
 * uuid/canonical-id binding is a DEFINITE [[CanvasCreateReply.Refused]]. Accepted creates are
 * recorded by uuid with their (workspace, profile) binding in a CAPPED insertion-ordered
 * history (oldest evicted — synthetic bound only, never unbounded); `lookup` answers
 * `Found`/`NotFound` from that record and raises [[CanvasIoError]] (ambiguous) when the
 * recorded binding does not match the expected one. No faults, no clock, no randomness —
 * the worker's at-most-once dispatch discipline lives in the worker, not here.
 */
final class FakeCanvasAdapter(
    config: CreationConfig = CreationConfig.Synthetic,
    historyCap: Int = FakeCanvasAdapter.DefaultHistoryCap,
) extends CanvasAdapter:

  require(historyCap >= 1, "fake canvas lookup history cap must be >= 1")

  // Insertion-ordered, CAPPED at historyCap entries (oldest evicted first). Synthetic-only
  // bound: an evicted uuid simply answers NotFound afterwards (the worker would settle
  // Uncertain — terminal and safe). All access is synchronized (the worker is sequential;
  // tests may call concurrently).
  private val accepted =
    new java.util.LinkedHashMap[String, (String, String)](16, 0.75f, false):
      override def removeEldestEntry(
          eldest: java.util.Map.Entry[String, (String, String)],
      ): Boolean = size() > historyCap

  def create(request: CanvasCreateRequest): IO[CanvasCreateReply] = IO {
    val refusal: Option[String] =
      if !darkforest.core.ingest.Validate.isCanonicalUuid(request.uuid) then
        Some(CanvasReasons.UuidMismatch)
      else if request.conversationId != Creation.canonicalId(request.uuid).value then
        Some(CanvasReasons.UuidMismatch)
      else if !config.registeredWorkspaces.contains(WorkspaceId(request.workspaceId)) then
        Some(CanvasReasons.UnknownWorkspace)
      else if !config.registeredProfiles.contains(request.profile) then
        Some(CanvasReasons.UnknownProfile)
      else None
    refusal match
      case Some(code) => CanvasCreateReply.Refused(code)
      case None =>
        accepted.synchronized {
          accepted.put(request.uuid, (request.workspaceId, request.profile))
          ()
        }
        CanvasCreateReply.Accepted
  }

  def lookup(uuid: String, workspaceId: String, profile: String): IO[CanvasLookupReply] = IO {
    val recorded = accepted.synchronized(Option(accepted.get(uuid)))
    recorded match
      case None => CanvasLookupReply.NotFound
      case Some((recordedWorkspace, recordedProfile))
          if recordedWorkspace == workspaceId && recordedProfile == profile =>
        CanvasLookupReply.Found
      case Some(_) =>
        // The remote record does not match the expected binding: AMBIGUOUS (the worker
        // reacts with Uncertain), never a silent Found.
        throw new CanvasIoError("recorded binding does not match the lookup request")
  }

  override def close(): Unit = ()

object FakeCanvasAdapter:
  /** Bounded synthetic lookup-history cap (entries; oldest evicted first). */
  val DefaultHistoryCap: Int = 1024

/**
 * E2E-only ISOLATED LOOPBACK fake adapter (server/m3-outbox.md §6). Selected solely by
 * `DF_M3_FAKE_CANVAS_PORT` (validated 1024..65535 + `DF_M3_CANVAS_MODE=synthetic` + per-run
 * nonce by [[ServerConfig]]). Pinned to 127.0.0.1 IN CODE (constructor port-range check;
 * explicit `Proxy.NO_PROXY` socket — never a proxy, no redirects, no URL input, no
 * credentials). ONE connection per action: connect → handshake → exactly ONE action → close.
 * Bounded connect/request/response BYTES (MaxLineBytes) and per-phase WALL-CLOCK budgets
 * (checked between reads — a trickle stream cannot extend them); concurrency 1 (the worker
 * is sequential). The socket is scoped: always closed on every path.
 *
 * HANDSHAKE (per-run stub identification): the client sends hello WITHOUT the nonce (the
 * nonce is never exposed to a possibly-unexpected listener); hello-ok MUST carry the per-run
 * synthetic nonce — proving the peer is THIS run's stub — validated for exact shape,
 * protocol 1 and synthetic-only. The nonce is NEVER logged. No action is ever sent before a
 * valid hello-ok, so a create is never delivered to an unrelated loopback port.
 *
 * Phase-tagged failures (§2/§6): connect + handshake phases are DEFINITE
 * ([[CanvasConnectError]] / [[CanvasHandshakeError]]); everything from the action request out
 * is AMBIGUOUS ([[CanvasIoError]]) — the worker then looks up by the SAME uuid. Every reply
 * (hello-ok included) is strict: exact kind, protocol == 1, exact allowed key set (the
 * refusal `code` key ONLY on a refused create), no duplicate keys, valid UTF-8, and — on
 * `accepted` create / `found` lookup — uuid + workspaceId + profile must match the dispatched
 * job (a mismatch is AMBIGUOUS).
 */
final class LoopbackCanvasAdapter(port: Int, nonce: String, timeoutMs: Long)
    extends CanvasAdapter:

  import LoopbackCanvasAdapter.*

  require(port >= MinPort && port <= MaxPort, "fake canvas port out of range")
  require(nonce.nonEmpty, "fake canvas nonce must not be empty")

  private val connectTimeoutMs: Int = timeoutMs.toInt
  private val soTimeoutMs: Int = timeoutMs.toInt
  private val timeoutNanos: Long = timeoutMs * 1000000L

  /** Client hello: synthetic intent ONLY — the nonce is NEVER sent to a possibly-unexpected
   *  listener; the per-run proof travels in hello-ok (server → client) instead. */
  private val helloLine: String =
    ujson.Obj(
      "kind" -> ujson.Str("hello"),
      "protocol" -> ujson.Num(1),
      "synthetic" -> ujson.Bool(true),
    ).render()

  def create(request: CanvasCreateRequest): IO[CanvasCreateReply] =
    val requestLine = ujson.Obj(
      "kind" -> ujson.Str("create"),
      "protocol" -> ujson.Num(1),
      "uuid" -> ujson.Str(request.uuid),
      "conversationId" -> ujson.Str(request.conversationId),
      "workspaceId" -> ujson.Str(request.workspaceId),
      "profile" -> ujson.Str(request.profile),
    ).render()
    call(requestLine).flatMap(reply => parseCreateReply(reply, request))

  def lookup(uuid: String, workspaceId: String, profile: String): IO[CanvasLookupReply] =
    val requestLine = ujson.Obj(
      "kind" -> ujson.Str("lookup"),
      "protocol" -> ujson.Num(1),
      "uuid" -> ujson.Str(uuid),
    ).render()
    call(requestLine).flatMap(reply => parseLookupReply(reply, uuid, workspaceId, profile))

  override def close(): Unit = ()

  /**
   * One isolated action. Every phase is bounded by its own WALL-CLOCK deadline (checked
   * between reads — SO_TIMEOUT alone would not bound a trickle stream); failures are
   * phase-tagged per §6. The socket is ALWAYS closed (finally), success or failure.
   */
  private def call(requestLine: String): IO[String] =
    IO.blocking {
      val socket = new Socket(java.net.Proxy.NO_PROXY)
      try
        // Phase 1: connect — pinned loopback. DEFINITE failure (nothing was sent).
        try socket.connect(new InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
        catch
          case NonFatal(_) =>
            throw new CanvasConnectError(s"TCP connect to 127.0.0.1:$port failed")
        socket.setSoTimeout(soTimeoutMs)
        socket.setTcpNoDelay(true)
        val out = socket.getOutputStream
        val in = socket.getInputStream
        // Wire protocol §6: EVERY message is ONE newline-terminated line. The byte bound
        // covers the full line INCLUDING the terminator.
        val requestBytes = (requestLine + "\n").getBytes(StandardCharsets.UTF_8)
        if requestBytes.length > MaxLineBytes then
          throw new CanvasConnectError(
            s"request exceeds the $MaxLineBytes-byte bound (refused before send)")
        // Phase 2: synthetic-only handshake — DEFINITE failures (no action was sent).
        try writeBytes(out, (helloLine + "\n").getBytes(StandardCharsets.UTF_8))
        catch
          case NonFatal(_) => throw new CanvasHandshakeError("hello write failed")
        val helloDeadline = System.nanoTime() + timeoutNanos
        validateHandshake(readReplyLine(in, Phase.Hello, helloDeadline))
        // Phase 3: the action itself — AMBIGUOUS from here on.
        val actionDeadline = System.nanoTime() + timeoutNanos
        try writeBytes(out, requestBytes)
        catch
          case NonFatal(_) => throw new CanvasIoError("action write failed")
        readReplyLine(in, Phase.Action, actionDeadline)
      finally LoopbackCanvasAdapter.closeQuietly(socket)
    }

  private def writeBytes(out: OutputStream, bytes: Array[Byte]): Unit =
    out.write(bytes)
    out.flush()

  /** Read ONE newline-terminated reply line, bounded by MaxLineBytes AND by the phase
   *  wall-clock deadline (checked between reads); phase-tagged failures. */
  private def readReplyLine(in: InputStream, phase: Phase, deadlineNanos: Long): String =
    val buffer = new ByteArrayOutputStream(MaxLineBytes)
    try
      var done = false
      while !done do
        if System.nanoTime() - deadlineNanos >= 0 then
          throw phaseError(phase, "reply exceeded the wall-clock budget")
        val b = in.read()
        if b == -1 then throw phaseError(phase, "connection closed without a complete reply")
        else if b == '\n' then done = true
        else
          if buffer.size >= MaxLineBytes then
            throw phaseError(phase, s"reply exceeds the $MaxLineBytes-byte bound")
          buffer.write(b)
    catch
      case error: CanvasTransportError => throw error
      case _: java.net.SocketTimeoutException => throw phaseError(phase, "reply timed out")
      case NonFatal(_) => throw phaseError(phase, "reply read failed")
    if buffer.size == 0 then throw phaseError(phase, "empty reply line")
    decodeUtf8Strict(buffer.toByteArray, phase)

  /** STRICT UTF-8: malformed bytes are rejected (never silently replaced). */
  private def decodeUtf8Strict(bytes: Array[Byte], phase: Phase): String =
    try
      StandardCharsets.UTF_8.newDecoder()
        .decode(java.nio.ByteBuffer.wrap(bytes))
        .toString
    catch
      case NonFatal(_) => throw phaseError(phase, "reply is not valid UTF-8")

  /** hello-ok MUST be the exact synthetic shape WITH the per-run nonce; anything else is
   *  DEFINITE failure (no action was sent). The nonce is never logged. */
  private def validateHandshake(text: String): Unit =
    try
      val obj = strictObject(text, "hello-ok")
      requireKeySet(obj, Set("kind", "protocol", "synthetic", "nonce"))
      obj.value.get("synthetic") match
        case Some(ujson.Bool(true)) => ()
        case _ => throw new CanvasHandshakeError("hello-ok is not synthetic-only")
      if strField(obj, "nonce") != Some(nonce) then
        throw new CanvasHandshakeError("hello-ok nonce does not identify this run's stub")
    catch
      case error: CanvasHandshakeError => throw error
      case error: CanvasTransportError =>
        // Structural message ONLY (fixed strings by construction — never wire payload).
        throw new CanvasHandshakeError(s"handshake reply rejected: ${error.getMessage}")
      case NonFatal(_) => throw new CanvasHandshakeError("malformed handshake reply")

  private def parseCreateReply(text: String, request: CanvasCreateRequest): IO[CanvasCreateReply] =
    IO {
      val obj = strictObject(text, "create-result")
      requireUuidMatch(obj, request.uuid)
      strField(obj, "result") match
        case Some("accepted") =>
          requireKeySet(obj, Set("kind", "protocol", "uuid", "result", "workspaceId", "profile"))
          // accepted: uuid + workspaceId + profile must ALL match the dispatched job
          // (AMBIGUOUS otherwise).
          if strField(obj, "workspaceId") != Some(request.workspaceId) then
            throw new CanvasIoError("reply workspaceId does not match the job")
          if strField(obj, "profile") != Some(request.profile) then
            throw new CanvasIoError("reply profile does not match the job")
          CanvasCreateReply.Accepted
        case Some("refused") =>
          requireKeySet(obj, Set("kind", "protocol", "uuid", "result", "code"))
          val code = strField(obj, "code").getOrElse("")
          CanvasCreateReply.Refused(CanvasReasons.refusalCode(code))
        case _ => throw new CanvasIoError("create reply has an unknown result")
    }

  private def parseLookupReply(
      text: String,
      expectedUuid: String,
      expectedWorkspaceId: String,
      expectedProfile: String,
  ): IO[CanvasLookupReply] =
    IO {
      val obj = strictObject(text, "lookup-result")
      requireUuidMatch(obj, expectedUuid)
      strField(obj, "result") match
        case Some("found") =>
          requireKeySet(obj, Set("kind", "protocol", "uuid", "result", "workspaceId", "profile"))
          if strField(obj, "workspaceId") != Some(expectedWorkspaceId) then
            throw new CanvasIoError("lookup-found workspaceId does not match the job")
          if strField(obj, "profile") != Some(expectedProfile) then
            throw new CanvasIoError("lookup-found profile does not match the job")
          CanvasLookupReply.Found
        case Some("not-found") =>
          requireKeySet(obj, Set("kind", "protocol", "uuid", "result"))
          CanvasLookupReply.NotFound
        case _ => throw new CanvasIoError("lookup reply has an unknown result")
    }

  /** A mismatched uuid in a reply is AMBIGUOUS (the peer is not answering OUR request). */
  private def requireUuidMatch(obj: ujson.Obj, expectedUuid: String): Unit =
    if strField(obj, "uuid") != Some(expectedUuid) then
      throw new CanvasIoError("reply uuid does not match the request uuid")

  private def requireKeySet(obj: ujson.Obj, keys: Set[String]): Unit =
    if obj.value.keySet != keys then throw new CanvasIoError("reply has an unexpected key set")

  /** Strict JSON-object parse: exact kind, protocol == 1 on EVERY reply, no duplicate keys,
   *  valid JSON; malformed ⇒ ambiguous (key-set exactness is enforced separately by
   *  requireKeySet per reply shape). */
  private def strictObject(text: String, expectedKind: String): ujson.Obj =
    rejectDuplicateKeys(text)
    val value: ujson.Value =
      try ujson.read(text)
      catch case NonFatal(e) =>
        // Structural diagnostic ONLY (exception class name — never wire payload).
        throw new CanvasIoError(s"malformed JSON reply (${e.getClass.getSimpleName}; length ${text.length})")
    value match
      case obj: ujson.Obj =>
        if strField(obj, "kind") != Some(expectedKind) then
          throw new CanvasIoError(s"malformed JSON reply (expected kind '$expectedKind')")
        obj.value.get("protocol") match
          case Some(ujson.Num(n)) if n == 1.0 => obj
          case _ => throw new CanvasIoError("reply protocol is not 1")
      case _ => throw new CanvasIoError(s"malformed JSON reply (not an object; length ${text.length})")

  private def strField(obj: ujson.Obj, key: String): Option[String] =
    obj.value.get(key) match
      case Some(ujson.Str(s)) => Some(s)
      case _ => None

  /** Reject DUPLICATE top-level keys (a JSON parser silently collapses them; the wire
   *  contract forbids them). Scans escape-aware string tokens at object depth 1 whose next
   *  non-whitespace token is `:` (i.e. actual keys, not values). */
  private def rejectDuplicateKeys(text: String): Unit =
    val seen = scala.collection.mutable.Set.empty[String]
    val n = text.length
    var i = 0
    var depth = 0
    while i < n do
      text.charAt(i) match
        case '"' =>
          var j = i + 1
          val token = new StringBuilder
          var closed = false
          while j < n && !closed do
            val c = text.charAt(j)
            if c == '\\' then
              if j + 1 < n then token.append(text.charAt(j + 1))
              j += 2
            else if c == '"' then closed = true
            else
              token.append(c)
              j += 1
          var k = j + 1
          while k < n && (text.charAt(k) == ' ' || text.charAt(k) == '\t') do k += 1
          if depth == 1 && k < n && text.charAt(k) == ':' then
            val key = token.toString
            if seen.contains(key) then throw new CanvasIoError("duplicate JSON key in reply")
            seen += key
          i = j + 1
        case '{' | '[' =>
          depth += 1
          i += 1
        case '}' | ']' =>
          depth -= 1
          i += 1
        case _ =>
          i += 1

  private def phaseError(phase: Phase, message: String): CanvasTransportError =
    phase match
      case Phase.Hello  => new CanvasHandshakeError(message)
      case Phase.Action => new CanvasIoError(message)

object LoopbackCanvasAdapter:
  /** Hard byte bound per request/response line (server/m3-outbox.md §6). */
  val MaxLineBytes: Int = 4096

  /** Ephemeral port range enforced at construction (matches ServerConfig validation). */
  val MinPort: Int = 1024
  val MaxPort: Int = 65535

  private enum Phase:
    case Hello
    case Action

  private def closeQuietly(socket: Socket): Unit =
    try socket.close() catch case _: Throwable => ()
