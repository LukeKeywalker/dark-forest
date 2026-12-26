package darkforest.server

import cats.effect.IO
import cats.effect.syntax.all.*
import darkforest.core.{Creation, WorkspaceId}
import darkforest.core.ingest.Validate.isCanonicalUuid

import scala.concurrent.duration.*

/**
 * M3 PRIVATE Canvas protocol contract (server/m3-private-contract.md) — executor K.
 *
 * A transport-injected, FULLY OFFLINE implementation of the existing [[CanvasAdapter]] for the
 * LEGACY authorized-adapter SHAPE (darkforest/host/plant.py): the closed legacy path+method+data
 * set behind a narrow typed [[PrivateCanvasCapability]] seam. This complements — never replaces —
 * the ACTIVE wired D paths ([[FakeCanvasAdapter]] in-process default and
 * [[LoopbackCanvasAdapter]] e2e loopback fake, server/m3-outbox.md §3/§6). It is wired NOWHERE:
 * no Main/ServerConfig/runtime selection, no env var, no flag, no profile selects it.
 *
 * HARD GUARANTEES (normative; see the contract doc):
 *   - NO credential loading, NO URL/endpoint configuration, NO networking, DNS or any IO beyond
 *     the four injected capability methods. No code in this file ever connects to a service.
 *   - The capability is an ALREADY-AUTHORIZED transport supplied by the injector (a synthetic
 *     in-process implementation exists in TEST scope ONLY). The adapter performs no actor
 *     authorization: local author authorization remains the STORE's responsibility before
 *     dispatch (plant/takeWork recheck grants); the injected mapping/allowlist are LOCAL bounds
 *     on the trusted capability, not grants.
 *   - MODELS the closed legacy operation set (an OPERATION MODEL — the typed ADTs and
 *     [[PrivateConversationRequest.renderBody]] are NOT yet a literal wire contract; a future
 *     authorized transport maps them onto the real API) — never arbitrary request execution:
 *       GET  /api/workspaces            (registered workspace paths)
 *       GET  /api/agent-profiles        (registered profile ids)
 *       POST /api/conversations         (stable uuid + LocalWorkspace path + allowed profile)
 *       GET  /api/conversations/{uuid}  (READ-ONLY recovery lookup, canonical uuid ONLY)
 *   - Fail closed: pre-validation invalid uuid/path/profile (INCLUDING untrimmed values and
 *     malformed mapped paths on BOTH create and lookup) refuse with ZERO capability calls —
 *     DEFINITE on create, AMBIGUOUS on lookup (the worker settles Uncertain); unknown/
 *     malformed/missing evidence, capability errors, timeouts and duplicate post-create
 *     conflicts (409) are AMBIGUOUS ([[CanvasIoError]]) ⇒ the worker's read-only SAME-uuid
 *     lookup; never inference, never an automatic retry, never a second uuid. Definite refusals
 *     happen ONLY pre-validation or via the adapter's whitelisted refusal codes.
 *   - No user-supplied paths: the by-id path is built ONLY from a validated canonical uuid; the
 *     working dir comes ONLY from the injected trusted mapping; no effect before validation.
 *   - SANITIZED capability invocation: a capability call is taken BY NAME and suspended
 *     (`IO.defer` + capture), so a synchronous throw BEFORE any capability IO exists can never
 *     escape; every failure (sync throw, raised error — including definite-looking Connect/
 *     Handshake classes — timeout) is re-raised as a payload-free AMBIGUOUS [[CanvasIoError]]
 *     naming only the exception CLASS. The capability's own messages never leak.
 *   - Bounded/cancelable: every capability call is wrapped in an injected wall-clock timeout.
 *   - NO payload in exceptions/diagnostics: messages are fixed structural strings; exception
 *     CLASS names only. Refusal codes pass ONLY the closed whitelist.
 *
 * The REAL private transport / credential contract and any deployment remain UNAUTHORIZED and
 * unwired: a future authorized implementation supplies an already-authorized capability mapping
 * 1:1 onto this seam; nothing here reads or holds secrets.
 */

/** The closed legacy operation set (exact method+path mapping; documentation + test anchor). */
object PrivateCanvasOps:
  val WorkspacesPath: String = "/api/workspaces"
  val AgentProfilesPath: String = "/api/agent-profiles"
  val ConversationsPath: String = "/api/conversations"
  /** By-id prefix — the adapter appends a VALIDATED canonical uuid and nothing else. */
  val ConversationByIdPrefix: String = "/api/conversations/"
  val LocalWorkspaceKind: String = "LocalWorkspace"
  val Get: String = "GET"
  val Post: String = "POST"

/** Registered workspace paths (GET /api/workspaces; legacy items carry path+name, validation
 *  consumes `path` only). */
final case class PrivateWorkspaceRegistry(paths: Set[String])

/** Registered agent profiles (GET /api/agent-profiles; legacy items carry id+name, validation
 *  consumes `id` only). */
final case class PrivateProfileRegistry(ids: Set[String])

/** The EXACT legacy POST /api/conversations body shape (plant.py `create_conversation`) —
 *  an OPERATION MODEL, not yet a literal wire contract. [[renderBody]] renders the closed
 *  legacy key set PURELY; a future authorized transport maps it onto the real API. There is no
 *  generic request surface anywhere in this seam. */
final case class PrivateConversationRequest(
    conversationId: String,
    workspaceKind: String,
    workingDir: String,
    agentProfileId: String,
):
  /** PURE renderer of the closed outbound body with the EXACT legacy snake-case/nested keys:
   *  `conversation_id`, `workspace: {kind, working_dir}`, `agent_profile_id`. */
  def renderBody: ujson.Obj =
    ujson.Obj(
      "conversation_id" -> ujson.Str(conversationId),
      "workspace" -> ujson.Obj(
        "kind" -> ujson.Str(workspaceKind),
        "working_dir" -> ujson.Str(workingDir),
      ),
      "agent_profile_id" -> ujson.Str(agentProfileId),
    )

/** Assumed create-ack / by-id info shape: every witness field MAY be absent from the reply —
 *  an incomplete witness is AMBIGUOUS, never a silent verdict. */
final case class PrivateCreateWitness(
    id: Option[String],
    workspaceKind: Option[String],
    workingDir: Option[String],
    agentProfileId: Option[String],
)

/** POST /api/conversations outcome. `Conflict` (legacy HTTP 409) is a DUPLICATE conflict:
 *  ambiguous — the remote may already hold the id; the worker looks up, never retries. */
enum PrivateCreateOutcome:
  case Acked(witness: PrivateCreateWitness)
  case Refused(code: String)
  case Conflict

/** GET /api/conversations/{uuid} outcome. `Missing` (legacy 404) is the only definite
 *  not-found; any error/malformed/partial evidence raises (ambiguous). */
enum PrivateConversationOutcome:
  case Found(witness: PrivateCreateWitness)
  case Missing

/**
 * The narrow typed, ALREADY-AUTHORIZED capability seam. Each method corresponds 1:1 to exactly
 * one legacy operation (constants in [[PrivateCanvasOps]]); there is NO generic
 * request(method, path, payload) surface — arbitrary request execution is out of the contract.
 * Implementations own their own transport/lifecycle (the injector does); the adapter only calls
 * these four methods, each bounded by the adapter's injected timeout.
 */
trait PrivateCanvasCapability:
  def fetchWorkspaces(): IO[PrivateWorkspaceRegistry]
  def fetchAgentProfiles(): IO[PrivateProfileRegistry]
  def postConversation(request: PrivateConversationRequest): IO[PrivateCreateOutcome]
  /** READ-ONLY by-id lookup; `uuid` is the VALIDATED canonical uuid (never a raw path). */
  def fetchConversation(uuid: String): IO[PrivateConversationOutcome]

/**
 * The offline private-protocol [[CanvasAdapter]]. Constructor-injected trusted configuration
 * ONLY: `workspacePaths` (registered workspace id ⇒ legacy LocalWorkspace working dir, e.g.
 * `oak` ⇒ `/synthetic/oak` in synthetic use), `allowedProfiles` (the LOCAL profile allowlist)
 * and `requestTimeoutMs` (per-call wall-clock bound). Nothing is read from the environment.
 */
final class PrivateCanvasAdapter(
    capability: PrivateCanvasCapability,
    workspacePaths: Map[WorkspaceId, String],
    allowedProfiles: Set[String],
    requestTimeoutMs: Long,
) extends CanvasAdapter:

  require(requestTimeoutMs >= 1L && requestTimeoutMs <= 120000L, "private canvas timeout out of range 1..120000")
  require(workspacePaths.nonEmpty, "private canvas workspace mapping must not be empty")
  require(allowedProfiles.nonEmpty, "private canvas profile allowlist must not be empty")

  def create(request: CanvasCreateRequest): IO[CanvasCreateReply] =
    localRefusal(request) match
      case Some(code) => IO.pure(CanvasCreateReply.Refused(code)) // DEFINITE: zero capability calls
      case None =>
        val workingDir = workspacePaths(WorkspaceId(request.workspaceId)) // validated above
        for
          // Legacy order (plant.py): registered-workspace check FIRST; a definite refusal here
          // skips the profile fetch — no extra actions beyond the minimum legacy path.
          workspaceRegistered <- registryRead(
            capability.fetchWorkspaces().map(_.paths.contains(workingDir)))
          profileRegistered <-
            if workspaceRegistered then
              registryRead(capability.fetchAgentProfiles().map(_.ids.contains(request.profile)))
            else IO.pure(false)
          reply <-
            if !workspaceRegistered then IO.pure(CanvasCreateReply.Refused(CanvasReasons.UnknownWorkspace))
            else if !profileRegistered then IO.pure(CanvasCreateReply.Refused(CanvasReasons.UnknownProfile))
            else
              capabilityCall(capability.postConversation(PrivateConversationRequest(
                request.uuid, PrivateCanvasOps.LocalWorkspaceKind, workingDir, request.profile)))
                .flatMap {
                  case PrivateCreateOutcome.Acked(witness)
                      if witness.id == Some(request.uuid)
                        && witness.workspaceKind == Some(PrivateCanvasOps.LocalWorkspaceKind)
                        && witness.workingDir == Some(workingDir)
                        && witness.agentProfileId == Some(request.profile) =>
                    IO.pure(CanvasCreateReply.Accepted) // exact uuid AND full matching witness
                  case PrivateCreateOutcome.Acked(_) =>
                    IO.raiseError(ambiguous("create ack is incomplete or does not match the job binding"))
                  case PrivateCreateOutcome.Refused(code)
                      if CanvasReasons.AdapterRefusals.contains(code) =>
                    IO.pure(CanvasCreateReply.Refused(code)) // whitelisted definite refusal
                  case PrivateCreateOutcome.Refused(_) =>
                    IO.raiseError(ambiguous("create refusal code is outside the closed set"))
                  case PrivateCreateOutcome.Conflict =>
                    IO.raiseError(ambiguous("create conflict (duplicate) is not a definite verdict"))
                }
        yield reply

  /** READ-ONLY recovery lookup. EVERY unknown outcome (invalid binding evidence, transport
   *  failure, timeout, partial/mismatched witness) is AMBIGUOUS — the worker settles Uncertain;
   *  the adapter NEVER claims Found unless the uuid AND the full workspace kind/path/profile
   *  witness are exact, and never answers a mismatched witness with a silent Found. */
  def lookup(uuid: String, workspaceId: String, profile: String): IO[CanvasLookupReply] =
    if !isCanonicalUuid(uuid) then IO.raiseError(ambiguous("lookup uuid is not canonical"))
    else workspacePaths.get(WorkspaceId(workspaceId)) match
      case None => IO.raiseError(ambiguous("lookup workspace has no trusted path mapping"))
      case Some(workingDir) =>
        if !validFolder(workingDir) then
          IO.raiseError(ambiguous("lookup workspace mapping is not a valid registered path"))
        else if !validProfileText(profile) || !allowedProfiles.contains(profile) then
          IO.raiseError(ambiguous("lookup profile is outside the local allowlist"))
        else
          capabilityCall(capability.fetchConversation(uuid)).flatMap {
            case PrivateConversationOutcome.Found(witness)
                if witness.id == Some(uuid)
                  && witness.workspaceKind == Some(PrivateCanvasOps.LocalWorkspaceKind)
                  && witness.workingDir == Some(workingDir)
                  && witness.agentProfileId == Some(profile) =>
              IO.pure(CanvasLookupReply.Found)
            case PrivateConversationOutcome.Found(_) =>
              IO.raiseError(ambiguous("lookup witness is incomplete or does not match the job binding"))
            case PrivateConversationOutcome.Missing => IO.pure(CanvasLookupReply.NotFound)
          }

  /** The injector owns the capability lifecycle; the adapter holds no resources of its own. */
  override def close(): Unit = ()

  /** DEFINITE pre-validation refusals (zero capability calls, mirroring plant.py's checks):
   *  canonical uuid, canonical conversation id, trusted path mapping, folder shape, profile
   *  text shape and the LOCAL allowlist. */
  private def localRefusal(request: CanvasCreateRequest): Option[String] =
    if !isCanonicalUuid(request.uuid) then Some(CanvasReasons.UuidMismatch)
    else if request.conversationId != Creation.canonicalId(request.uuid).value then
      Some(CanvasReasons.UuidMismatch)
    else workspacePaths.get(WorkspaceId(request.workspaceId)) match
      case None => Some(CanvasReasons.UnknownWorkspace)
      case Some(path) =>
        if !validFolder(path) then Some(CanvasReasons.UnknownWorkspace)
        else if !validProfileText(request.profile) then Some(CanvasReasons.UnknownProfile)
        else if !allowedProfiles.contains(request.profile) then Some(CanvasReasons.UnknownProfile)
        else None

  /** One registry read: membership answer, or AMBIGUOUS on ANY capability failure/timeout/
   *  synchronous throw (error/timeout is ambiguous evidence — the worker's lookup path then
   *  settles safely). Failures arrive sanitized via [[capabilityCall]]. */
  private def registryRead(call: => IO[Boolean]): IO[Boolean] =
    capabilityCall(call)

  /** ONE capability invocation, sanitized end to end: ANY failure — synchronous throw before
   *  the capability IO exists, a raised error (including definite-looking Connect/Handshake
   *  classes — this seam has no connect/handshake phase), or a timeout — is re-raised as a
   *  payload-free AMBIGUOUS [[CanvasIoError]]. The capability's own exception message NEVER
   *  escapes; only its exception CLASS name is named. */
  private def capabilityCall[A](call: => IO[A]): IO[A] =
    bounded(call).attempt.flatMap {
      case Right(value) => IO.pure(value)
      case Left(error) => IO.raiseError(privateCanvasFailure(error))
    }

  /** Suspended, synchronous-throw-capturing, wall-clock-bounded evaluation of ONE by-name
   *  capability call. `IO(call)` captures a synchronous throw (before any capability IO exists)
   *  into the error channel regardless of how the capability raised; `IO.defer` keeps the whole
   *  description suspended until run; the timeout bounds AND cancels the call. */
  private def bounded[A](call: => IO[A]): IO[A] =
    IO.defer(IO(call)).flatten.timeout(requestTimeoutMs.millis)

  /** Fixed structural message ONLY — never payload, uuid, path or profile values
   *  (server/m3-outbox.md §1.4 discipline). */
  private def ambiguous(message: String): CanvasIoError =
    new CanvasIoError(message)

  /** Sanitized capability failure: fixed structural message + the capability exception's
   *  CLASS name only — never its message payload. */
  private def privateCanvasFailure(error: Throwable): CanvasIoError =
    new CanvasIoError(s"private canvas capability failure (${error.getClass.getSimpleName})")

  /** plant.py `folder()`: absolute POSIX path, no `..` part, <= 4096 chars, no control chars,
   *  and REJECTED when untrimmed (leading/trailing whitespace is invalid registration data). */
  private def validFolder(path: String): Boolean =
    path.nonEmpty && path == path.trim && path.length <= 4096 && path.startsWith("/") &&
      !path.split('/').contains("..") && path.forall(isPrintableText)

  /** plant.py `text()`: 1..256 chars, no control chars, and REJECTED when untrimmed. */
  private def validProfileText(profile: String): Boolean =
    profile.nonEmpty && profile == profile.trim && profile.length <= 256 &&
      profile.forall(isPrintableText)

  private def isPrintableText(c: Char): Boolean = c >= ' ' && c != '\u007F'