package darkforest.wire

/**
 * M3 conversation-creation wire family (browser/m3-contract.md — FROZEN).
 * JVM + JS cross-built.
 *
 * STRICTLY ADDITIVE to the M1/M2 protocols:
 *  - separate ADTs (no new M1/M2 enum cases), so every exhaustive match keeps
 *    compiling untouched;
 *  - wire type keys are prefixed `m3.` and routed by [[M3Codec.routesToM3]]
 *    BEFORE any M1/M2 decode (both codecs reject unknown types by design);
 *  - the client NEVER supplies an actor or a uuid: the server mints the
 *    canonical reservation UUID and reads its clock (store contract
 *    `tools/engine/m3-creation.md` §2.1). A client-supplied `actor`/`uuid`
 *    key is a strict-decode refusal;
 *  - refusals carry NO data: [[M3ServerFrame.Rejected]] is exactly
 *    commandId + code (unavailable / commandIdReuse).
 *
 * Negotiation: the browser hello clientId prefix `m2:m3:` (still starts
 * `m2:`) earns `welcome` (unchanged) → `m2.supported` → `m3.choices` (once per
 * connection, authorized (workspace, profile) pairs from the store, sorted
 * ascending). Raw `m2:` clients and M1 clients never receive any `m3.*` frame.
 */
object M3Protocol:

  /** Bounds from browser/m3-contract.md §6. The server enforces; the client
   *  validates on decode. */
  object Limits:
    val MaxCommandId: Int = 128
    val MaxWorkspace: Int = 64
    val MaxProfile: Int = 32
    val MaxReason: Int = 200
    val MaxChoices: Int = 16

// ---------------------------------------------------------------- client frames

enum M3ClientFrame:
  /** Request one creation. `commandId` is globally unique per (forest, actor)
   *  across ALL command families (claims, creations, refusals share the
   *  receipt key space — store contract §3); NEVER reused, NEVER replayed.
   *  No actor, no uuid: both are server-supplied. */
  case Plant(commandId: String, workspace: String, profile: String)
  /** Requester-only status lookup — also the RECONNECT lookup path (a
   *  mutation is never blindly retried). */
  case Status(commandId: String)

// ---------------------------------------------------------------- server frames

final case class M3Choice(workspace: String, profile: String)

enum M3ServerFrame:
  /** Authorized plant choices, ONE per connection, only for `m2:m3:`-
   *  negotiated clients with a CreationStore. `[]` = no choices (rae).
   *  Server-sorted (workspace, profile) ascending; the client uses the
   *  server order as-is. */
  case Choices(choices: List[M3Choice])
  /** Answer to `m3.plant` AND `m3.status`; carries the SAME commandId the
   *  client sent. EVERY phase carries the canonical `canvas:<uuid>` (never a
   *  second id — reconciliation is by UUID lookup only). `replayed` marks an
   *  outcome recovered from a replayed receipt. */
  case Result(
      commandId: String,
      phase: M3Phase,
      canvasId: String,
      workspace: String,
      profile: String,
      reason: Option[String],
      replayed: Boolean,
  )
  /** No-disclosure refusal: EXACTLY commandId + code — never workspace,
   *  profile, uuid, reason or any other field. */
  case Rejected(commandId: String, code: M3RejectionCode)

/** Lifecycle phase of one reserved creation. Wire keys:
 *  pending/confirmed/failed/uncertain (store keys, `CreationPhase`). */
enum M3Phase:
  case Pending, Confirmed, Failed, Uncertain

object M3Phase:
  def wireKey(phase: M3Phase): String = phase match
    case M3Phase.Pending   => "pending"
    case M3Phase.Confirmed => "confirmed"
    case M3Phase.Failed    => "failed"
    case M3Phase.Uncertain => "uncertain"

  def fromWire(wire: String): Option[M3Phase] = wire match
    case "pending"   => Some(Pending)
    case "confirmed" => Some(Confirmed)
    case "failed"    => Some(Failed)
    case "uncertain" => Some(Uncertain)
    case _           => None

  /** Terminal phases settle the pending row; only `Pending` keeps polling. */
  def isTerminal(phase: M3Phase): Boolean = phase != M3Phase.Pending

/** Refusal code of [[M3ServerFrame.Rejected]]. Wire keys:
 *  unavailable / commandIdReuse. No other value exists — a refusal never
 *  discloses why beyond these two closed codes. */
enum M3RejectionCode:
  case Unavailable, CommandIdReuse

object M3RejectionCode:
  def wireKey(code: M3RejectionCode): String = code match
    case M3RejectionCode.Unavailable    => "unavailable"
    case M3RejectionCode.CommandIdReuse => "commandIdReuse"

  def fromWire(wire: String): Option[M3RejectionCode] = wire match
    case "unavailable"    => Some(Unavailable)
    case "commandIdReuse" => Some(CommandIdReuse)
    case _                => None
