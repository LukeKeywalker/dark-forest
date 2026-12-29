package darkforest.core

/**
 * THE ONE AUTHORITATIVE GUARD CONTRACT for M9 live-create ([DF-M9-LIVE-CREATE]) — exposed to
 * BOTH the Scala server lane AND the native Canvas lane (handoff item 4: "shared current
 * actor, grant, exact conversation and ownership revision checks" on every mutation path,
 * including direct sends, agent controls, API paths and delayed/retried actions at
 * execution). It is a PURE vocabulary + evaluation: no IO, no clock, no leases, no randomness
 * — the same facts produce the same verdict in every interpreter, on every path.
 *
 * The contract encodes, in ONE place, the M9 rules that were previously distributed across
 * lanes:
 *
 *   1. VERIFIED IDENTITY FIRST: an effect is never attributed to an unverified or substituted
 *      actor. The dispatch/confirmation gates require the persisted [[VerifiedActorBinding]]
 *      (stable server-reserved uuid correlation; the binding's actor IS the creation's
 *      persisted original requester). Missing identity fails closed
 *      ([[GuardDenial.MissingBinding]]); an identity that does not match the persisted
 *      requester/forest/uuid is ambiguous and fails closed ([[GuardDenial.BindingMismatch]]).
 *      A client-supplied actor is NEVER trusted and a shared service key is NEVER converted
 *      to an individual.
 *   2. GRANTS RECHECKED AT THE EFFECT: the dispatch gate rechecks the CURRENT membership
 *      (Read+Plant), workspace registration and profile registration/grant — serialized
 *      against committed revokes by the interpreters' locked reads. Loss fails closed
 *      ([[GuardDenial.GrantsLost]], [[GuardDenial.WorkspaceUnavailable]],
 *      [[GuardDenial.ProfileUnavailable]]).
 *   3. EXACT CONVERSATION, OWN REVISION: the ownership gate inspects ONLY the exact
 *      conversation row's OWN facts ([[ConversationState]] of that row). Ownership is
 *      PER CONVERSATION — including nested conversations: a parent/root's owner or revision
 *      is NEVER inherited by a child row and never grants anything on it (no ancestor
 *      inheritance). Expected-revision rechecks are mandatory: a stale observation is
 *      refused ([[GuardDenial.StaleRevision]]), and release is owner-only
 *      ([[GuardDenial.NotOwner]]). A missing row is [[GuardDenial.UnknownConversation]].
 *   4. NO LEASES, NO TIME: nothing in this contract is time-based or lease-based. Ownership
 *      persists until an EXPLICIT release; there is no owner TTL, no automatic release on
 *      disconnect, no reclaim on replay/restore/reconnect/restart (the store's attempt CAS
 *      and phase CAS enforce this; the guard simply never asks "how long ago").
 *   5. DENIALS NEVER LEAK: the closed [[GuardDenial]] vocabulary discloses only the refusal
 *      class — never a phase, uuid, revision (except the explicit stale-revision refusal,
 *      which IS the authorized re-observation), grant, identity material or protected data.
 *
 * RELATIONSHIP TO THE EXISTING POLICY/DECISION SURFACE (unchanged): the store claim/release
 * path keeps folding facts through [[Policy.eligibility]] + [[Decision.decide]] (M1/M2/M5
 * semantics — eligibility, lifecycle, archived, AlreadyClaimed/Unchanged/Claimed/Released).
 * THIS guard is the shared M9 contract for the ADDITIONAL identity/binding/exact-row/
 * revision rechecks that native Canvas execution-time enforcement and the M9 store gates
 * must all agree on; it deliberately does NOT re-derive lifecycle eligibility. The native
 * lane must evaluate the SAME facts against the SAME authority (the store), never a local
 * copy: UI controls are not enforcement, and a reference guard alone is not sufficient.
 *
 * Pure, JVM+JS-safe (only Scala-runtime constructs); NOT part of the Stainless-verified
 * surface (same standing as [[Policy]]/[[Creation]]).
 */

/** Closed denial vocabulary (one per refusal class; never leaks protected data — see the
 *  contract header §5). Wire-stable names are the case names themselves. */
enum GuardDenial:
  /** No persisted verified actor binding (or none matched): fail closed before any effect. */
  case MissingBinding
  /** The binding does not identify the persisted requester of the exact reservation
   *  (forest/uuid/actor mismatch): an identity is never substituted. */
  case BindingMismatch
  /** The CURRENT membership lacks the required grants (Read+Plant for dispatch; Read for
   *  ownership checks), or there is no membership at all. */
  case GrantsLost
  /** The workspace is not registered (config AND the durable registration fact). */
  case WorkspaceUnavailable
  /** The profile is not registered, or is not granted to THIS actor in this workspace. */
  case ProfileUnavailable
  /** The expected revision does not match the exact conversation row's CURRENT revision:
   *  the caller must re-observe (this denial IS the authorized fresh view). */
  case StaleRevision
  /** The actor is not the owner of the EXACT conversation row (release is owner-only;
   *  never automatic, never inherited from an ancestor row). */
  case NotOwner
  /** No such conversation row in the scoped forest. */
  case UnknownConversation

/** Closed verdict vocabulary: allow, or deny with the refusal class. */
enum GuardVerdict:
  case Allow
  case Denied(denial: GuardDenial)

/** Facts for the DISPATCH gate (handing a reserved job to the remote effect): identity +
 *  current grants + actual registered workspace/profile of the reservation. */
final case class DispatchGuardFacts(
    /** The creation's persisted ORIGINAL requester. */
    actor: ActorId,
    /** The persisted verified binding for the reservation, if any. */
    binding: Option[VerifiedActorBinding],
    /** The reservation's stable server identity scope. */
    expectedForest: ForestId,
    expectedUuid: String,
    /** The actor's CURRENT membership in the reservation's workspace (locked reads in the
     *  interpreters — serialized against committed revokes). */
    membership: Option[Membership],
    /** Workspace registration: config fact AND the durable registration row. */
    workspaceRegistered: Boolean,
    /** Profile registration (independent registered fact). */
    profileRegistered: Boolean,
    /** Per-(actor, workspace) profile grant contains the profile (independent fact). */
    profileGranted: Boolean,
)

/** Facts for the CONFIRMATION gate (first-visible confirmation): identity only. Grants are
 *  deliberately NOT rechecked here (m3-creation.md §2.5/R7: a dispatch in flight when a revoke
 *  lands still confirms — desync protection; the conversation is born owned by the PERSISTED
 *  requester either way). */
final case class ConfirmGuardFacts(
    /** The creation's persisted ORIGINAL requester. */
    actor: ActorId,
    /** The persisted verified binding for the reservation, if any. */
    binding: Option[VerifiedActorBinding],
    expectedForest: ForestId,
    expectedUuid: String,
)

/** What the actor asks of the ownership guard. `observedRev` is the revision the caller last
 *  observed on the EXACT row (the expected-revision recheck). */
enum OwnershipIntent:
  case Claim(observedRev: Long)
  case Release(observedRev: Long)

/** Facts for the OWNERSHIP gate: the EXACT conversation row's OWN facts — never an ancestor's,
 *  never a summary. Nested conversations carry their OWN row, their OWN owner and their OWN
 *  revision; this is the structural guarantee against ancestor inheritance. */
final case class OwnershipGuardFacts(
    actor: ActorId,
    conversation: Option[ConversationState],
    /** The actor's CURRENT membership in the conversation's workspace. */
    membership: Option[Membership],
)

object CreationGuard:

  /** Closed durable reason codes the PG interpreter records on a binding-gated confirmation
   *  refusal (terminal `Uncertain`, never claimable, explicit review). Stable wire strings —
   *  the server/Canvas lanes map them, they never carry payloads. */
  val BindingMissingReason: String = "bindingMissing"
  val BindingMismatchReason: String = "bindingMismatch"

  /** TRUE iff a dispatch gate requires a persisted verified binding (the M9 live-create rule:
   *  "persist authoritative verified actor binding before dispatch"). A constant so both lanes
   *  reference ONE definition rather than re-deriving it. */
  val BindingRequiredBeforeDispatch: Boolean = true

  /** The DISPATCH gate: verified binding first, then current grants + actual registration.
   *  Order is deterministic: identity denials take precedence over grant denials (an
   *  unverified identity is refused whatever its grants say). */
  def evaluateDispatch(facts: DispatchGuardFacts): GuardVerdict =
    facts.binding match
      case None => GuardVerdict.Denied(GuardDenial.MissingBinding)
      case Some(b) =>
        if b.forestId != facts.expectedForest || b.uuid != facts.expectedUuid ||
          b.actor != facts.actor
        then GuardVerdict.Denied(GuardDenial.BindingMismatch)
        else if !hasGrants(facts.membership, Set(StoreGrant.Read, StoreGrant.Plant)) then
          GuardVerdict.Denied(GuardDenial.GrantsLost)
        else if !facts.workspaceRegistered then
          GuardVerdict.Denied(GuardDenial.WorkspaceUnavailable)
        else if !facts.profileRegistered || !facts.profileGranted then
          GuardVerdict.Denied(GuardDenial.ProfileUnavailable)
        else GuardVerdict.Allow

  /** The CONFIRMATION gate: the persisted binding must exist and identify the persisted
   *  original requester of the exact reservation. No grant facts (see [[ConfirmGuardFacts]]). */
  def evaluateConfirm(facts: ConfirmGuardFacts): GuardVerdict =
    facts.binding match
      case None => GuardVerdict.Denied(GuardDenial.MissingBinding)
      case Some(b) =>
        if b.forestId != facts.expectedForest || b.uuid != facts.expectedUuid ||
          b.actor != facts.actor
        then GuardVerdict.Denied(GuardDenial.BindingMismatch)
        else GuardVerdict.Allow

  /** The OWNERSHIP gate (claim/release/reclaim rechecks): exact row, current Read grant,
   *  expected revision, owner-only release. Allow means "the attempt is admitted" — the
   *  store's [[Policy]]/[[Decision]] surface still produces the final outcome
   *  (Unchanged/AlreadyClaimed/Claimed/Released) at the fresh revision. */
  def evaluateOwnership(intent: OwnershipIntent, facts: OwnershipGuardFacts): GuardVerdict =
    facts.conversation match
      case None => GuardVerdict.Denied(GuardDenial.UnknownConversation)
      case Some(state) =>
        if !hasGrants(facts.membership, Set(StoreGrant.Read)) then
          GuardVerdict.Denied(GuardDenial.GrantsLost)
        else
          val observed = intent match
            case OwnershipIntent.Claim(rev)  => rev
            case OwnershipIntent.Release(rev) => rev
          if observed != state.claimRev then GuardVerdict.Denied(GuardDenial.StaleRevision)
          else
            intent match
              case OwnershipIntent.Release(_) =>
                state.ownership match
                  case Ownership.Owned(by) if by == facts.actor => GuardVerdict.Allow
                  case _ => GuardVerdict.Denied(GuardDenial.NotOwner)
              case OwnershipIntent.Claim(_) => GuardVerdict.Allow

  private def hasGrants(membership: Option[Membership], required: Set[StoreGrant]): Boolean =
    membership.exists(m => required.subsetOf(m.grants))