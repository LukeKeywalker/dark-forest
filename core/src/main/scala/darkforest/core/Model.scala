package darkforest.core

/**
 * The pure claim-decision domain (rewrite plan §3 "Claim policy and PostgreSQL implementation").
 *
 * Stainless-consumed verbatim: this file and [[Decision]]/[[Ids]] use only constructs the
 * Stainless dotty frontend verifies — top-level `enum`s with qualified case patterns, case
 * classes, `Long` arithmetic and string equality. There is deliberately **no `scala.Option`
 * pattern matching** here (ownership is the [[Ownership]] enum) and no third-party dependency,
 * so the exact production source is what the proof harness checks.
 *
 * A claim lasts until the owner explicitly releases it: nothing in this domain is time-based
 * (no leases, no expiry).
 */

/** Persistent ownership of one conversation. Never a bare nullable in the verified module. */
enum Ownership:
  case Unowned
  case Owned(by: ActorId)

/** Run/conversation lifecycle used to decide claim eligibility (plan: `Failed && Unclaimed`). */
enum ConversationStatus:
  case Growing
  case Failed
  case Settled

/**
 * The durable conversation row, reduced to what the claim decision needs. The interpreter
 * loads this (with `SELECT … FOR UPDATE` in PostgreSQL) before calling [[Decision.decide]].
 */
final case class ConversationState(
    id: ConversationId,
    workspaceId: WorkspaceId,
    status: ConversationStatus,
    archived: Boolean,
    hidden: Boolean,
    ownership: Ownership,
    claimRev: Long,
)

/**
 * Facts the interpreter computes about "may this actor attempt this intent on this row right
 * now", folding grants, workspace visibility, hidden/archived state and lifecycle. The pure
 * decision consumes these instead of re-deriving permissions, keeping `decide` total and the
 * grant policy in one place per interpreter.
 */
enum Eligibility:
  case Eligible
  case Unauthorized
  case IneligibleLifecycle
  case PendingProtectedAction

/** What the person asked to do, plus the exact revision they observed. */
enum Intent:
  case Claim(observedRev: Long)
  case Release(observedRev: Long)

/**
 * The closed reply vocabulary. Mirrors `darkforest.wire.Outcome` one-for-one so the server can
 * map replies to wire frames without loss (browser/contract.md §5).
 */
enum Reply:
  case Unavailable
  case Blocked
  case Conflict(observed: Ownership, observedRev: Long)
  case Unchanged(rev: Long)
  case AlreadyClaimed(owner: ActorId, rev: Long)
  case NotOwner(rev: Long)
  case RevisionExhausted(rev: Long)
  case Claimed(rev: Long)
  case Released(rev: Long)

/**
 * The pure state effect of a reply: what the interpreter must persist. `NoChange` covers every
 * refusal and no-op; the two mutating replies advance the revision by exactly one. Using an enum
 * (rather than `Option[ConversationState]`) keeps the effect total and Stainless-friendly.
 */
enum Effect:
  case NoChange
  case TakeOwnership(rev: Long)
  case ReleaseOwnership(rev: Long)