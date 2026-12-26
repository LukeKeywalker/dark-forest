package darkforest.wire

import darkforest.screen.{MessageKey, ObservedClaim, RefusalCode}

/**
 * Versioned DarkForest wire protocol (browser/contract.md). JVM + JS cross-built.
 *
 * Frames are JSON. Every frame carries `v` (protocol version) and `type`. Untrusted input
 * is parsed by [[WireCodec]] with strict structural checks before any case is built;
 * semantic validation of domain objects happens in core constructors at the server
 * boundary (see contract §3 [A]).
 *
 * All 64-bit counters are canonical decimal strings ([[Counter]]): never JSON numbers,
 * because JavaScript loses integer precision above 2^53.
 */
object Protocol:
  val Version: Int = 1
  val MaxClientMessageBytes: Int = 64 * 1024
  val MaxInboundQueueBytes: Int = 1024 * 1024

/** A lossless 64-bit counter carried as a canonical decimal string. */
final case class Counter private (raw: String):
  override def toString: String = raw

  /** Cross-platform conversion to Long; rejects values outside the Long range.
   *  On Scala.js prefer `raw` + BigInt above 2^53; this is exact for the whole
   *  signed range on the JVM and for the JS-representable range on Scala.js. */
  def toLong: Long =
    val big = scala.math.BigInt(raw)
    require(big.isValidLong, s"counter out of Long range: $raw")
    big.toLong

object Counter:
  private val canonical = """0|[1-9][0-9]{0,18}""".r
  private val Max = "9223372036854775807" // 2^63 - 1

  def of(candidate: String): Option[Counter] =
    if canonical.matches(candidate) && (candidate.length < Max.length || candidate <= Max) then
      Some(Counter(candidate))
    else None

  /** Numeric order for canonical decimal strings, normalized to -1/0/1. */
  def compare(a: Counter, b: Counter): Int =
    // BigInteger.compareTo is signum-normalized on the JVM; Scala.js BigInt
    // ordering agrees for the whole supported range.
    BigInt(a.raw).compare(BigInt(b.raw))

  /** Advance a counter by one (used for client watch generations). */
  def next(counter: Counter): Counter =
    val advanced = BigInt(counter.raw) + 1
    require(advanced.isValidLong && advanced.toString.length <= Max.length,
      s"counter would exhaust the 64-bit range: ${counter.raw}")
    Counter(advanced.toString)

  /** Cross-platform conversion; rejects values outside the Long range on every platform. */
  def toLong(counter: Counter): Long =
    val big = scala.math.BigInt(counter.raw)
    require(big.isValidLong, s"counter out of Long range: ${counter.raw}")
    big.toLong

/** Strict structural validation of untrusted strings. Semantic checks live in core. */
object Validate:
  // Identifier vocabulary aligned with the M1 seed (tools/engine/contract.md §5):
  // conversations look like `conv-oak-target`, legacy dashboard nodes like
  // `canvas:<uuid>` / `session:<id>`; both are bounded [A-Za-z0-9._:-] identifiers.
  // UUIDs are NOT required — no UUID on oak. Core constructors add semantics later.
  private val identifier = """[A-Za-z0-9._:-]{1,180}""".r

  // M3 contract §7.1 (pinned correction, additive): Python producers emit node
  // ids of the shape `session:<id>` / `agent:<id>` / `canvas:<id>` whose SUFFIX
  // may exceed the general 180-char total bound. These THREE prefixes are the
  // ONLY exceptional valid shapes: the suffix keeps the exact identifier
  // charset and may be up to 180 chars AFTER the prefix (empty suffix refused).
  // NO general relaxation: every other id — including other `xxx:` prefixes —
  // keeps the general `{1,180}` total bound unchanged.
  private val exceptionalPrefixes = List("session:", "agent:", "canvas:")
  private val suffixCharset = """[A-Za-z0-9._:-]{1,180}""".r

  def nodeId(candidate: Any): Option[String] = candidate match
    case s: String if identifier.matches(s) => Some(s)
    case s: String =>
      exceptionalPrefixes.find(s.startsWith).flatMap { prefix =>
        val suffix = s.substring(prefix.length)
        if suffixCharset.matches(suffix) then Some(s) else None
      }
    case _ => None

  def conversationId(candidate: Any): Option[String] = nodeId(candidate)

  def bounded(candidate: Any, max: Int): Option[String] = candidate match
    case s: String if s.nonEmpty && s.length <= max && !s.exists(c => c < ' ' || c == '\u007f') => Some(s)
    case _ => None

  def actor(candidate: Any): Option[String] = bounded(candidate, 64)

  def nonNegativeInt(candidate: Any): Option[Int] = candidate match
    case i: Int if i >= 0 => Some(i)
    case _ => None

/** Why a frame was rejected. Never contains untrusted payload text. */
enum WireError:
  case NotObject
  case VersionMismatch(found: Int)
  case UnknownType(tpe: String)
  case MissingKey(key: String)
  case UnexpectedKey(key: String)
  case BadCounter(field: String)
  case BadId(field: String)
  case BadString(field: String, max: Int)
  case BadInt(field: String)
  case BadIntent(key: String)
  case BadOutcome(code: String)
  case BadOp(op: String)
  case DuplicateKey(key: String)
  case BadNumber(field: String)

// ---------------------------------------------------------------- client frames

enum ClientFrame:
  case Hello(clientId: String)
  case Watch(
      subId: String,
      generation: Counter,
      anchor: Option[String],
      before: Int,
      after: Int,
      layout: String,
  )
  case Unwatch(subId: String, generation: Counter)
  case Command(commandId: String, subId: Option[String], intent: WireIntent)
  case LookupReceipt(commandId: String)
  case Applied(subId: String, generation: Counter, through: Counter)

enum WireIntent:
  case ClaimConversation(target: ObservedClaim)
  case ReleaseClaim(target: ObservedClaim)
  case HistoryRequested(nodeId: String)

object WireIntent:
  /**
   * Exhaustive translation from the closed screen vocabulary (core/screen). A new
   * command key without a case here fails the build. Reads never fabricate a target.
   */
  def fromMessageKey(
      key: MessageKey,
      conversationId: Option[String],
      observedRev: Option[Counter],
      nodeId: Option[String],
  ): Option[WireIntent] = key match
    case MessageKey.ClaimConversation =>
      for
        cid <- conversationId
        rev <- observedRev
      yield WireIntent.ClaimConversation(ObservedClaim(cid, rev.toLong))
    case MessageKey.ReleaseClaim =>
      for
        cid <- conversationId
        rev <- observedRev
      yield WireIntent.ReleaseClaim(ObservedClaim(cid, rev.toLong))
    case MessageKey.HistoryRequested =>
      nodeId.map(WireIntent.HistoryRequested.apply)
    case _ => None

// ---------------------------------------------------------------- server frames

enum ClaimOwner:
  case Unset
  case Owned(actor: String)

enum PatchOp:
  case Upsert(node: NodeRecord)
  case Remove(nodeId: String)
  case Claim(nodeId: String, owner: ClaimOwner, claimRev: Counter)

final case class NodeRecord(
    id: String,
    born: Double,
    state: String,
    parent: Option[String],
    conversation: Option[String],
    assignment: Option[String],
    badge: String,
    topLevelCanvas: Option[Boolean],
    claim: Option[ClaimBadge],
)

final case class ClaimBadge(owner: Option[String], claimRev: Counter)
/**
 * An authorized conversation row always carries its claim revision, including when it
 * is free (`owner = None`). Unauthorized/hidden rows carry no claim observation at all.
 */

enum ServerFrame:
  case Welcome(
      actor: String,
      workspaces: List[String],
      layoutVersion: String,
      grants: List[String],
  )
  case Refuse(code: RefusalCode)
  case Opened(subId: String, generation: Counter, seq: Int, total: Int, watermark: Counter, nodes: List[NodeRecord])
  case Chunk(subId: String, generation: Counter, seq: Int, total: Int, watermark: Counter, nodes: List[NodeRecord])
  case Ready(subId: String, generation: Counter, watermark: Counter)
  case Patch(
      subId: String,
      generation: Counter,
      base: Counter,
      next: Counter,
      through: Counter,
      operations: List[PatchOp],
  )
  case Result(commandId: String, conversationId: String, outcome: Outcome, observed: ClaimBadge)
  case History(commandId: String, rows: List[HistoryRow])
  case Receipt(commandId: String, outcome: Outcome, observed: ClaimBadge, inputHash: String)
  case ReceiptMissing(commandId: String)
  case Reset(subId: String, generation: Counter, reason: ResetReason)

enum Outcome:
  case Claimed, Released, Unchanged, Conflict, AlreadyClaimed, NotOwner,
       Unavailable, Blocked, RevisionExhausted

object Outcome:
  def wireKey(outcome: Outcome): String = outcome match
    case Outcome.Claimed            => "claimed"
    case Outcome.Released           => "released"
    case Outcome.Unchanged          => "unchanged"
    case Outcome.Conflict           => "conflict"
    case Outcome.AlreadyClaimed     => "alreadyClaimed"
    case Outcome.NotOwner           => "notOwner"
    case Outcome.Unavailable        => "unavailable"
    case Outcome.Blocked            => "blocked"
    case Outcome.RevisionExhausted  => "revisionExhausted"

  def fromWire(code: String): Option[Outcome] = code match
    case "claimed"            => Some(Claimed)
    case "released"           => Some(Released)
    case "unchanged"          => Some(Unchanged)
    case "conflict"           => Some(Conflict)
    case "alreadyClaimed"     => Some(AlreadyClaimed)
    case "notOwner"           => Some(NotOwner)
    case "unavailable"        => Some(Unavailable)
    case "blocked"            => Some(Blocked)
    case "revisionExhausted"  => Some(RevisionExhausted)
    case _                    => None

enum ResetReason:
  case StaleBase, JournalGap, AccessRevoked

/** One rendered history row: source time, event kind and the event data as JSON
 *  text. `t` is epoch MILLISECONDS (the storage unit of `node_events.source_time`
 *  / `events.source_time`; the producer's epoch SECONDS are converted once at
 *  ingest by `IngestProjection.millisOf`, and the browser converts once more at
 *  its presentation boundary, `darkforest.browser.M6Time` — M6 REAL-1). */
final case class HistoryRow(t: Double, kind: String, data: String)

object ResetReason:
  def wireKey(reason: ResetReason): String = reason match
    case ResetReason.StaleBase     => "staleBase"
    case ResetReason.JournalGap    => "journalGap"
    case ResetReason.AccessRevoked => "accessRevoked"