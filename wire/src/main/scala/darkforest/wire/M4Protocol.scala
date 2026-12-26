package darkforest.wire

import darkforest.core.{ManageAction, ManageJobState, ManageOutcome, Management, MyClaimState}
import darkforest.core.management.{ExplanationBounds, ExplanationRefusal, ExplanationState}

/**
 * M4 management/explanation wire family (draft contract: wire/m4-contract.md —
 * DRAFT, pending coordinator review; mirrors browser/m3-contract.md discipline).
 * JVM + JS cross-built.
 *
 * STRICTLY ADDITIVE to the M1/M2/M3 protocols:
 *  - separate ADTs (no new M1/M2/M3 enum cases), so every exhaustive match keeps
 *    compiling untouched;
 *  - wire type keys are prefixed `m4.` and routed by [[M4Codec.routesToM4]]
 *    BEFORE any other family decode (all family decoders reject unknown types
 *    by design);
 *  - SINGLE SOCKET: the M4 family shares the ONE existing WebSocket connection —
 *    no second socket, no side channel, ever;
 *  - the client NEVER supplies an actor, a grant or a feature-switch state: the
 *    server reads identity from the authenticated session and grants from the
 *    store. A client-supplied `actor`/`grant`/`enabled` key is a strict-decode
 *    refusal. The wire NEVER grants anything (capabilities are announcements);
 *  - refusals carry NO data: [[M4ServerFrame.Refused]] is exactly commandId +
 *    code from a CLOSED vocabulary; per-target manage refusals use the core
 *    [[ManageOutcome]] vocabulary (no owner identity, never a hidden leak).
 *
 * Negotiation: the browser hello clientId prefix `m2:m3:m4:` (still starts
 * `m2:` and `m2:m3:`) earns `welcome` → `m2.supported` → `m3.choices` (as
 * today) PLUS one [[M4ServerFrame.Capabilities]] announcement per connection
 * (feature-switch state + the actor's ACTUAL Manage grant). Raw `m2:` clients,
 * `m2:m3:` clients and M1 clients never receive any `m4.*` frame.
 *
 * Closed vocabularies are REUSED from core (single source of truth, no wire-side
 * copies): `ManageAction`, `ManageOutcome`, `ManageJobState`, `MyClaimState`
 * (`darkforest.core`) and `ExplanationRefusal`, `ExplanationState`
 * (`darkforest.core.management`). `deleted` is deliberately NOT a `myClaims`
 * wire state (no deleted disclosures — core `MyClaimState` has only
 * active/archived). All 64-bit revisions are canonical decimal STRINGS
 * ([[Counter]]) — never JSON numbers (JavaScript loses precision above 2^53).
 */
object M4Protocol:

  /** Bounds (draft contract §6). The server enforces; the client validates on
   *  decode. Batch/page bounds mirror the CORE constants (wire must never
   *  exceed them); report bounds mirror the core HARD ceilings — the injected
   *  [[darkforest.core.management.ExplanationConfig]] caps are tighter and are
   *  enforced server-side at settle time. */
  object Limits:
    val MaxCommandId: Int = 128
    val MaxWorkspace: Int = 64
    val MaxCorrelation: Int = 128
    /** Wire batch bound: core `Management.MaxWireBatchTargets` (32). */
    val MaxTargets: Int = Management.MaxWireBatchTargets
    /** Page bound: core `Management.MaxMyClaimsPage` (100). */
    val MaxClaimsPage: Int = Management.MaxMyClaimsPage
    val MaxSummaryChars: Int = ExplanationBounds.MaxSummaryChars
    val MaxWarnings: Int = ExplanationBounds.MaxWarnings
    val MaxWarningChars: Int = ExplanationBounds.MaxWarningChars
    val MaxEvidenceItems: Int = ExplanationBounds.MaxEvidenceItems
    val MaxEvidenceChars: Int = ExplanationBounds.MaxEvidenceChars
    val MaxTotalChars: Int = ExplanationBounds.MaxTotalChars

// ---------------------------------------------------------------- client frames

/** One pinned target: the CANONICAL conversation id and the exact claim
 *  revision the person OBSERVED when they chose it (decimal string, exact).
 *  The viewport, filter and pagination state are NEVER part of a target. */
final case class M4Target(conversationId: String, observedRev: Counter)

enum M4ClientFrame:
  /** Request one management batch. `commandId` is globally unique per
   *  (forest, actor) across ALL command families (claims, creations,
   *  management, explanations, refusal receipts share the receipt key space);
   *  NEVER reused with different input. Targets are evaluated INDEPENDENTLY
   *  and in request order; 1..32 unique pinned targets. No actor, no grant. */
  case Manage(commandId: String, action: ManageAction, targets: List[M4Target])
  /** Requester-only receipt lookup — also the RECONNECT lookup path (a
   *  mutation is never blindly retried). */
  case ManageStatus(commandId: String)
  /** Minimal "My claims" page: owned conversations only, ACTIVE + ARCHIVED
   *  (never deleted disclosures, never hidden entries, never other actors).
   *  Keyset pagination ordered by conversation id ascending; `limit` 1..100;
   *  optional `correlation` id echoed back on the reply (bounded, opaque). */
  case MyClaims(afterConversationId: Option[String], limit: Int, correlation: Option[String])
  /** Request ONE bounded failure explanation for `(conversationId, nodeId,
   *  eventSeq)`. `eventSeq` is the OPAQUE DECIMAL `node_events.seq` string
   *  (digits, 1..18, no leading zeros) — NEVER a raw producer event id.
   *  A corrected attempt is ALWAYS a NEW explicit command (new commandId). */
  case Explain(commandId: String, conversationId: String, nodeId: String, eventSeq: String)
  /** Requester-only explanation status lookup (re-authorised per call;
   *  `None` server-side answers the generic Unavailable outcome — no leak). */
  case ExplainStatus(commandId: String)

// ---------------------------------------------------------------- server frames

/** Server capability announcement, ONE per connection for `m2:m3:m4:`-
 *  negotiated clients. `manageEnabled` is the injected feature-switch state
 *  (disabled = fail-closed default); `manageGranted` is the actor's ACTUAL
 *  Read+Manage membership grant; `explainEnabled` is the explanation config
 *  state. Purely informational: the wire NEVER grants anything — every guard
 *  is re-checked server-side per command. */
final case class M4Capabilities(
    manageEnabled: Boolean,
    manageGranted: Boolean,
    explainEnabled: Boolean,
)

/** One per-target result, in REQUEST order. `outcome` uses the CLOSED core
 *  [[ManageOutcome]] vocabulary; the revision it carries (when any) is the
 *  explicit decimal string; `jobState` is the CURRENT job state re-authorised
 *  per target (`None` when the target is inaccessible or holds no job — never
 *  a disclosure of a job the actor may not see). NEVER carries an actor. */
final case class M4TargetResult(
    conversationId: String,
    outcome: ManageOutcome,
    jobState: Option[ManageJobState],
)

/** Minimal "My claims" row: ONLY the owner's own ACTIVE or ARCHIVED
 *  conversation. No history, no evidence, no other actors, no workspace
 *  internals beyond the bounded workspace id; `owner` is omitted by
 *  construction (the page is self-only). */
final case class M4ClaimRow(
    conversationId: String,
    workspace: String,
    claimRev: Counter,
    state: MyClaimState,
)

/** One bounded, visible piece of evidence for a ready report: the opaque
 *  decimal event seq + a bounded derived excerpt. NEVER raw producer ids,
 *  NEVER evidence text beyond the cap, NEVER credentials. */
final case class M4EvidenceItem(eventSeq: String, excerpt: String)

/** A ready explanation report: bounded summary + bounded warnings + bounded
 *  evidence, TOTAL text also capped (core [[ExplanationBounds]] ceilings;
 *  the injected config caps tighter server-side). SYNTHETIC-only content:
 *  the store never performs a real external action to produce it. */
final case class M4ExplainReport(
    summary: String,
    warnings: List[String],
    evidence: List[M4EvidenceItem],
)

/** The closed reply outcome of `m4.explain` / `m4.explainStatus`:
 *  - `Reserved`  — the job exists for this requester (carries `state`;
 *    `report` only when `state == ready`);
 *  - `Refused`   — the private refusal vocabulary (carries `refusal`);
 *  - `Unavailable` — GENERIC: no receipt, access lost, or another actor's
 *    command — carries NOTHING else (no state, no report, no revision). */
enum M4ExplainOutcome:
  case Reserved, Refused, Unavailable

object M4ExplainOutcome:
  def wireKey(outcome: M4ExplainOutcome): String = outcome match
    case M4ExplainOutcome.Reserved    => "reserved"
    case M4ExplainOutcome.Refused     => "refused"
    case M4ExplainOutcome.Unavailable => "unavailable"

  def fromWire(wire: String): Option[M4ExplainOutcome] = wire match
    case "reserved"    => Some(Reserved)
    case "refused"     => Some(Refused)
    case "unavailable" => Some(Unavailable)
    case _             => None

enum M4ServerFrame:
  /** Capability announcement (above). */
  case Capabilities(capabilities: M4Capabilities)
  /** Answer to `m4.manage` AND `m4.manageStatus`; carries the SAME commandId
   *  the client sent. `replayed` marks a result recovered from a replayed
   *  receipt (re-authorised PER TARGET). Results are in request order. */
  case ManageResult(
      commandId: String,
      action: ManageAction,
      replayed: Boolean,
      results: List[M4TargetResult],
  )
  /** Answer to `m4.myClaims`: the bounded page (≤100 rows), optional echoed
   *  `correlation` id. Active + archived rows only. */
  case Claims(correlation: Option[String], claims: List[M4ClaimRow])
  /** Answer to `m4.explain` AND `m4.explainStatus` (closed combination rules:
   *  Reserved ⇒ state present, report only when ready; Refused ⇒ refusal
   *  present; Unavailable ⇒ nothing else). */
  case ExplainResult(
      commandId: String,
      outcome: M4ExplainOutcome,
      replayed: Boolean,
      state: Option[ExplanationState],
      refusal: Option[ExplanationRefusal],
      report: Option[M4ExplainReport],
  )
  /** No-disclosure refusal: EXACTLY commandId + code — never targets,
   *  revisions, owners or reasons beyond these closed codes. */
  case Refused(commandId: String, code: M4RejectionCode)

/** Refusal code of [[M4ServerFrame.Refused]]. Wire keys: unavailable /
 *  commandIdReuse / disabled. No other value exists — a refusal never
 *  discloses why beyond these closed codes. */
enum M4RejectionCode:
  case Unavailable, CommandIdReuse, Disabled

object M4RejectionCode:
  def wireKey(code: M4RejectionCode): String = code match
    case M4RejectionCode.Unavailable    => "unavailable"
    case M4RejectionCode.CommandIdReuse => "commandIdReuse"
    case M4RejectionCode.Disabled       => "disabled"

  def fromWire(wire: String): Option[M4RejectionCode] = wire match
    case "unavailable"    => Some(Unavailable)
    case "commandIdReuse" => Some(CommandIdReuse)
    case "disabled"       => Some(Disabled)
    case _                => None