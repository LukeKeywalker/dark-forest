package darkforest.wire

import darkforest.core.RunInfo
import darkforest.screen.m2.{BandKind, ForestLayout, WindowSpec, ZoomStage}
import darkforest.screen.m4.M4Filters

/**
 * M2 progressive-forest wire family (browser/m2-contract.md, AMENDED).
 * JVM + JS cross-built.
 *
 * STRICTLY ADDITIVE to the M1 protocol in [[Protocol]]:
 *  - separate ADTs (no new M1 enum cases), so every exhaustive M1 match — in
 *    the browser, the codec and the server — keeps compiling untouched;
 *  - wire type keys are prefixed `m2.` and routed by [[M2Codec.routesToM2]]
 *    BEFORE any M1 decode (the M1 codec rejects unknown types by design);
 *  - claim/result/receipt semantics stay on the M1 family: M2 adds no second
 *    claim path and no mutation replay.
 *
 * Capability: the client identifies itself in the M1 `hello` with clientId
 * prefix `m2:`; the server replies `welcome` then `m2.supported` ONLY for
 * that prefix. All counters are canonical decimal strings ([[Counter]]).
 *
 * M4-F2 ADDITIVE READ EXTENSIONS (wire/m4-contract.md §8; defaults keep the
 * frozen M1–M3 JSON byte-identical when absent):
 *  - `Watch.view` — the OPTIONAL pure client filter state
 *    ([[darkforest.screen.m4.M4Filters.State]]): server-wide authorized read
 *    filters (search / exclusion sets / failed-only / unclaimed-only /
 *    seconds time ranges). View-private state; NEVER a write or window
 *    precondition, NEVER a client clock source; bound/shape-checked by
 *    [[M4ViewCodec]];
 *  - `History.rich` — `true` ONLY for a negotiated browser query that uses
 *    [[darkforest.core.Reads.readRichHistory]] (server-side policy; the wire
 *    transports the flag, default `false` keeps the frozen page shape);
 *  - `M2NodeRecord.info` — the OPTIONAL bounded public run summary
 *    ([[darkforest.core.RunInfo]]: workspace/state/activity/badge/amounts/
 *    runSeconds/waitUntil); `None` keeps the frozen record shape.
 */
object M2Protocol:

  /** Bounds from browser/m2-contract.md §8. The server enforces; the client
   *  validates on decode. */
  object Limits:
    val MaxWindowRows: Int = 499
    val MaxFolds: Int = 64
    val MaxDepth: Int = 64
    val MaxHistoryLimit: Int = 200
    val MaxCursor: Int = 512
    val MaxSlot: Int = 499
    val MaxNodesPerPart: Int = 128
    val MaxHistoryRows: Int = 200
    val MaxPatchOps: Int = 256
    val MaxSubId: Int = 64
    val MaxCommandId: Int = 128
    /** Pre-ready delta buffer bound (bytes); exceeding it resyncs. */
    val MaxQueuedDeltaBytes: Int = 256 * 1024
    /** Browser retained budget (rewrite plan §4 / m2-contract §5). */
    val RetainedBudgetBytes: Int = 32 * 1024 * 1024

// ---------------------------------------------------------------- client frames

enum M2ClientFrame:
  /** Window request. `anchor = None` means TOP (newest root); a scrolled
   *  reader sends the shifted anchor (the retained top row). `folds` are
   *  per-view (≤64): a folded node stays visible, its subtree is hidden.
   *  Stage changes REPLACE the window via an advanced generation — there is
   *  no same-generation stage frame. */
  case Watch(
      subId: String,
      generation: Counter,
      anchor: Option[String],
      before: Int,
      after: Int,
      depth: Int,
      layout: String,
      stage: ZoomStage,
      folds: List[String],
      /** M4-F2 additive: the OPTIONAL client filter state to apply over the
       *  server-wide authorized window (seconds ranges only; no client time
       *  source). `None` = the frozen default (no filter routing). */
      view: Option[M4Filters.State] = None,
  )
  case Unwatch(subId: String, generation: Counter)
  /** Independent selected-history paging: separate subId AND generation from
   *  the window slot. `rich = true` requests the RICH history projection
   *  (`readRichHistory`) and is ONLY sent by a negotiated browser query;
   *  the default `false` keeps the frozen plain page. */
  case History(subId: String, generation: Counter, nodeId: String,
               cursor: Option[String], limit: Int, rich: Boolean = false)
  case Resolve(commandId: String, nodeId: String)
  /** Backpressure ACK of actual UTF-8 bytes after consuming EACH
   *  opened/chunk/patch (window slot); history-page ACKs use the history
   *  slot with `through = "0"`. */
  case Applied(subId: String, generation: Counter, through: Counter, bytes: Int)

// ---------------------------------------------------------------- server frames

enum M2ServerFrame:
  /** Negotiation: sent ONLY after `welcome`, ONLY for `m2:`-prefix clients. */
  case Supported(stages: List[ZoomStage], maxRows: Int, historyLimit: Int, budgetBytes: Int)
  /** Staged snapshot parts: geometry first, labels overlay the same slots,
   *  overscan adds surrounding slots. Edges are NOT sent — the client
   *  derives them from parent presence/clipping. */
  case Opened(subId: String, generation: Counter, seq: Int, total: Int,
              stage: ZoomStage, band: BandKind, watermark: Counter,
              nodes: List[M2NodeRecord])
  case Chunk(subId: String, generation: Counter, seq: Int, total: Int,
             stage: ZoomStage, band: BandKind, watermark: Counter,
             nodes: List[M2NodeRecord])
  /** Baseline complete. `anchorHit=false` + `anchorNeighbor` = the requested
   *  anchor is gone (deterministic nearest fallback). */
  case Ready(subId: String, generation: Counter, stage: ZoomStage,
             watermark: Counter, anchorHit: Boolean, anchorNeighbor: Option[String],
             hasMoreBefore: Boolean, hasMoreAfter: Boolean)
  /** Ordered delta. Projection counters: baseline is ZERO, independent of
   *  the DB watermark; `next` strictly > `base`; `through` nondecreasing. */
  case Patch(subId: String, generation: Counter, base: Counter, next: Counter,
             through: Counter, stage: ZoomStage, operations: List[M2PatchOp])
  /** Newest-first history page (history slot counters). */
  case HistoryPage(subId: String, generation: Counter, nodeId: String,
                   cursor: Option[String], rows: List[HistoryRow], hasMore: Boolean)
  case ResolveResult(commandId: String, status: ResolveStatus, nodeId: String,
                     conversationId: Option[String], observed: Option[ClaimBadge])
  /** Patch-time anchor move/loss; `neighbor=null` ⇒ client-side nearest
   *  fallback. */
  case AnchorLost(subId: String, generation: Counter, anchor: String,
                  neighbor: Option[String])
  case Reset(subId: String, generation: Counter, reason: M2ResetReason)

enum ResolveStatus:
  case Resolved, Unavailable

object ResolveStatus:
  def wireKey(status: ResolveStatus): String = status match
    case ResolveStatus.Resolved    => "resolved"
    case ResolveStatus.Unavailable => "unavailable"

  def fromWire(wire: String): Option[ResolveStatus] = wire match
    case "resolved"    => Some(Resolved)
    case "unavailable" => Some(Unavailable)
    case _             => None

enum M2ResetReason:
  case StaleBase, JournalGap, AccessRevoked, Oversize

object M2ResetReason:
  def wireKey(reason: M2ResetReason): String = reason match
    case M2ResetReason.StaleBase     => "staleBase"
    case M2ResetReason.JournalGap    => "journalGap"
    case M2ResetReason.AccessRevoked => "accessRevoked"
    case M2ResetReason.Oversize      => "oversize"

  def fromWire(wire: String): Option[M2ResetReason] = wire match
    case "staleBase"     => Some(StaleBase)
    case "journalGap"    => Some(JournalGap)
    case "accessRevoked" => Some(AccessRevoked)
    case "oversize"      => Some(Oversize)
    case _               => None

// ---------------------------------------------------------------- M2 data records

/**
 * Progressive node record: the M1 node shape plus depth, branch severity,
 * slot (row index in the page, 0…499), fold state and aggregate-band counts.
 * SEPARATE DTO from M1 `NodeRecord` (A's core domain evolution never touches
 * M2 wire shapes). Mapping from A's `WindowNode`: born←birth,
 * state←status, conversation←conversationId, aggregateRuns←descendantCount,
 * aggregateActivity←latestActivity. Claim observation follows the M1 rule.
 */
final case class M2NodeRecord(
    id: String,
    /** Creation instant, epoch MILLISECONDS (the storage unit: `nodes.birth`;
     *  the producer's epoch SECONDS are converted once at ingest by
     *  `IngestProjection.millisOf`, and the browser converts once more at its
     *  presentation boundary, `darkforest.browser.M6Time` — M6 REAL-1). */
    born: Double,
    state: String,
    parent: Option[String],
    conversation: Option[String],
    assignment: Option[String],
    badge: String,
    depth: Int,
    severity: Int,
    slot: Int,
    folded: Boolean,
    topLevelCanvas: Option[Boolean],
    aggregateRuns: Option[Int],
    aggregateActivity: Option[Int],
    claim: Option[ClaimBadge],
    /** M4-F2 additive: the OPTIONAL bounded public run summary
     *  ([[darkforest.core.RunInfo]] — ten bounded fields only, never parent/
     *  conversation/born/profile/transcripts/raw producer ids). `None` keeps
     *  the frozen record JSON. */
    info: Option[RunInfo] = None,
    /** M7 REOPEN-OPEN-CONVERSATION additive: the OPTIONAL AUTHORIZED READ-ONLY
     *  child-link override — a bounded node-id decoded/encoded with the SAME
     *  strict id codec as `conversation` ([[WireCodec.optNodeId]] /
     *  [[Validate.nodeId]]). READ-ONLY transport data ONLY: NEVER identity,
     *  NEVER a claim, NEVER an owner, NEVER a pin — no consumer may read it as
     *  authorisation or membership. `None` keeps the frozen record shape (the
     *  key is OMITTED on the wire; absent/null decodes to `None`). */
    linkConversation: Option[String] = None,
) extends ForestLayout.M2NodeRecordLike

enum M2PatchOp:
  case Upsert(node: M2NodeRecord)
  case Remove(nodeId: String)
  case Claim(nodeId: String, owner: ClaimOwner, claimRev: Counter)
  /** Child ordering / branch severity change. */
  case Reorder(nodeId: String, parent: Option[String], before: Option[String], severity: Int)
  case Fold(nodeId: String, folded: Boolean)
  /** Aggregate-band summary update without full cards. */
  case Summary(nodeId: String, runs: Int, activity: Int)
  /** Offscreen new top-level items (new-root indicator driver). */
  case NewRoots(count: Int)

/** Validates a client window request against the M2 bounds before sending. */
object M2WindowRequest:
  def validate(
      anchor: Option[String], before: Int, after: Int, depth: Int,
      layout: String, stage: ZoomStage, folds: List[String],
  ): Option[WindowSpec] =
    WindowSpec.of(anchor, before, after, depth, layout, stage)
      .filter(_ => folds.length <= M2Protocol.Limits.MaxFolds)
      .filter(_ => folds.distinct == folds)