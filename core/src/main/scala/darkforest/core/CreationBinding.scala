package darkforest.core

/**
 * M9 live-create ([DF-M9-LIVE-CREATE]) durable VERIFIED ACTOR BINDING vocabulary.
 *
 * The binding is the authoritative record that connects ONE reserved creation (its stable
 * server-reserved uuid — the ONLY correlation identity) to the INDIVIDUAL actor an external
 * authority verified, persisted BEFORE the dispatch leaves the store. It is the store-side
 * anchor for the handoff requirement "Persist authoritative verified actor binding before
 * dispatch" and "never a shared service identity":
 *
 *   - the binding is keyed by `(forest, uuid)` — the stable server identity. Callbacks,
 *     observations and recovery lookups correlate by this uuid ONLY (never by a client-supplied
 *     label, never by a second id);
 *   - `actor` MUST equal the creation's PERSISTED ORIGINAL requester: binding a different
 *     actor is refused ([[BindReply.ActorMismatch]]) and never silently substitutes an
 *     identity;
 *   - `identityRef` is an OPAQUE, BOUNDED, control-character-free reference to the
 *     server-verified individual identity (gateway session/subject reference). It is NEVER a
 *     credential, NEVER echoed, NEVER logged, and NEVER used as a client-supplied actor;
 *   - binding is IDEMPOTENT: an identical repeat is [[BindReply.Replayed]] with no second row;
 *     a DIFFERENT binding under the same uuid is [[BindReply.Conflict]] — an existing binding
 *     is never replaced;
 *   - binding is admitted STRICTLY BEFORE dispatch (phase `pending`, dispatch state `queued`):
 *     once a job is dispatched or terminal, later binding is [[BindReply.NotDispatchable]] —
 *     restart recovery never re-binds and never re-claims.
 *
 * Pure, JVM+JS-safe (only Scala-runtime constructs, like [[Creation]]); NOT part of the
 * Stainless-verified surface. The PG interpreter persists it via the additive V10 migration
 * (`creation_bindings`), applied ONLY by the opt-in M9 live-create store.
 */

/** One persisted verified actor binding for one reserved creation.
 *  `verifiedAt` is the server clock at verification (informational: an idempotent replay may
 *  carry a different `verifiedAt`; the FIRST persisted binding stands — never updated). */
final case class VerifiedActorBinding(
    forestId: ForestId,
    uuid: String,
    actor: ActorId,
    identityRef: String,
    verifiedAt: Long,
)

object VerifiedActorBinding:
  /** Hard bound on the opaque identity reference (code points) — bounded everywhere, like the
   *  producer metadata bounds. */
  val MaxIdentityRefLength: Int = 256

  /** TRUE when `s` is a well-formed opaque identity reference: 1..256 code points, NO control
   *  characters (C0 0x00–0x1F, DEL 0x7F, C1 0x80–0x9F). A reference can carry private identity
   *  layout, so control characters (which can spoof log lines) are refused at the boundary. */
  def validIdentityRef(s: String): Boolean =
    val n = s.codePointCount(0, s.length)
    n >= 1 && n <= MaxIdentityRefLength &&
      !s.exists(c => c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F))

  /** Validate a binding at the store entry: the uuid MUST be canonical (reusing the ONE
   *  exact definition, [[darkforest.core.ingest.Validate.isCanonicalUuid]] via
   *  [[Creation.validateUuid]]), the forest/uuid fields MUST match the call arguments, and the
   *  identity reference MUST be well-formed. Violations throw [[CreationBindingInvalid]]. */
  def validate(forestId: ForestId, uuid: String, b: VerifiedActorBinding): Unit =
    if b.forestId != forestId || b.uuid != uuid then
      throw new CreationBindingInvalid("binding scope does not match the call arguments")
    Creation.validateUuid(uuid)
    if !validIdentityRef(b.identityRef) then
      throw new CreationBindingInvalid("identity reference is empty, over the bound, or carries control characters")

  /** Exact binding identity for idempotency: forest, uuid, actor and identity reference must
   *  all match (`verifiedAt` is informational — the first persisted binding stands). */
  def matches(b: VerifiedActorBinding, forestId: ForestId, uuid: String, actor: ActorId, identityRef: String): Boolean =
    b.forestId == forestId && b.uuid == uuid && b.actor == actor && b.identityRef == identityRef

/** The outcome of [[CreationBindingStore.bindVerifiedActor]]. Closed vocabulary — every case
 *  discloses ONLY the refusal class, never phases, revisions, grants or identity material. */
enum BindReply:
  /** The binding was persisted now (first binding for this uuid). */
  case Bound
  /** An identical binding already existed: idempotent replay, nothing new is durable. */
  case Replayed
  /** A DIFFERENT binding already exists for this uuid: never replaced, nothing changes. */
  case Conflict
  /** The binding's actor is not the creation's persisted ORIGINAL requester: an identity is
   *  never substituted, nothing changes. */
  case ActorMismatch
  /** No such reserved creation in this forest: the caller must not invent one (reconcile by
   *  uuid lookup only). */
  case Unknown
  /** The creation is no longer strictly before dispatch (dispatched, settled or terminal
   *  phase): binding is admitted BEFORE dispatch only; nothing changes. Restart recovery
   *  never re-binds. */
  case NotDispatchable
  /** The requester lost Read+Plant or the workspace/profile registration at bind time
   *  (rechecked, serialized against committed revokes): nothing changes; a retry after the
   *  grant/registration returns is admitted. */
  case GrantsLost

/** Thrown when a server-supplied verified actor binding is malformed (scope mismatch,
 *  non-canonical uuid, or an empty/over-bound/control-character identity reference). */
final class CreationBindingInvalid(message: String)
    extends RuntimeException(s"invalid creation binding: $message")

/**
 * The M9 durable binding algebra, implemented by the PG live-create interpreter alongside
 * [[CreationStore]]. DELIBERATELY a SEPARATE trait (not a member of [[CreationStore]]): the
 * binding enforcement is the OPT-IN M9 live-create path; the shared creation algebra, its
 * memory interpreter and every legacy route stay byte-identical.
 *
 * Ordering contract (handoff item 2): the server verifies the individual actor through its
 * external authority, then persists the binding THROUGH THE STORE before the worker dispatches
 * the job. The store's dequeue gate holds any unbound queued job (never dispatches without a
 * persisted binding) and the confirmation gate refuses to confirm without a binding that
 * matches the persisted requester — so "before dispatch" is enforced at the storage boundary,
 * not only by caller discipline.
 */
trait CreationBindingStore:

  /** Persist the verified actor binding for one reserved creation, STRICTLY before dispatch.
   *  Idempotent (identical repeat => [[BindReply.Replayed]]); never replaces an existing
   *  binding ([[BindReply.Conflict]]); refuses a different actor ([[BindReply.ActorMismatch]]),
   *  an unknown uuid ([[BindReply.Unknown]]), a post-dispatch/terminal lifecycle
   *  ([[BindReply.NotDispatchable]]) or lost grants/registration ([[BindReply.GrantsLost]] —
   *  retryable). Malformed input throws [[CreationBindingInvalid]] before anything is read.
   *  The binding is rechecked (locked reads) against the creation's OWN workspace/profile —
   *  the ACTUAL registered workspace/profile of the reservation — never a client label. */
  def bindVerifiedActor(
      forestId: ForestId,
      uuid: String,
      binding: VerifiedActorBinding,
      nowMillis: Long,
  ): BindReply

  /** READ-ONLY lookup of the persisted binding for correlation (worker/recovery/Canvas
   *  side). `None` means no binding was persisted — the job must not be dispatched. */
  def verifiedBinding(forestId: ForestId, uuid: String): Option[VerifiedActorBinding]