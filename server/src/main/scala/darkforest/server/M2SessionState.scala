package darkforest.server

import darkforest.core.{ConversationStatus, NodeId, NodeKind, Ownership, RoutingStamp, WindowDetail, WindowLayout, WindowNode, WindowPage, WindowRequest}
import darkforest.screen.m4.M4Filters
import darkforest.wire.{ClaimBadge, Counter, M2NodeRecord}
import darkforest.screen.m2.ZoomStage

/** One validated progressive window request (browser/m2-contract.md §3 `m2.watch`). */
private[server] final case class M2WindowParams(
    subId: String,
    generation: Counter,
    anchor: Option[String],
    before: Int,
    after: Int,
    depth: Int,
    layout: String,
    stage: ZoomStage,
    folds: List[String],
    /**
     * M4-J1 (wire/m4-contract.md §8.1, server/m4-reads.md §2): the OPTIONAL pure client
     * filter state decoded from `m2.watch.view`, HONORED ONLY for a negotiated
     * `m2:m3:m4:` hello (the [[M2Session]] gate) — every other client keeps `None`
     * regardless of the frame's optional key. Routed verbatim onto
     * [[darkforest.core.WindowRequest.view]]: the STORE applies the server-wide
     * authorized filter membership (context ancestors included) and fills the page rows'
     * trailing `info` — the session NEVER re-implements the predicates. View-private:
     * never a write or window precondition, never a client clock source. `None` = the
     * frozen default (unchanged fast path, byte-identical records).
     */
    view: Option[M4Filters.State] = None,
    /**
     * M4-J1: the TRUSTED injected sweep "now" (Unix seconds) from the explicit synthetic
     * `DF_M4_NOW_SECONDS` config — carried ONLY on M4-gated sessions when configured
     * (`None` = the store's fresh system reading). NEVER client-supplied; never an
     * auth/logout input. Routed verbatim onto [[darkforest.core.WindowRequest.nowSeconds]].
     */
    nowSeconds: Option[Double] = None,
)

/** Live state of ONE window subscription slot (exact generation; purged after reset). */
private[server] final case class M2WindowSlot(
    params: M2WindowParams,
    /**
     * The EXACT extended request the baseline was read with (one short REPEATABLE READ;
     * every refresh/diff re-reads with the SAME request — coordinator: "same exact
     * request on refresh").
     */
    extended: M2WindowParams,
    /**
     * The ENTIRE bounded baseline snapshot — visible geometry rows AND overscan rows,
     * absolute slots, DFS order (the diff base; coordinator: "keep entire bounded
     * snapshot for diffs incl overscan").
     */
    snapshot: List[M2NodeRecord],
    /**
     * Bounded newest-authorized-root HIGH-WATER KEY: the immutable `birth` of the newest
     * root accounted for — anchored at baseline (so pre-existing offscreen roots are NEVER
     * announced) and advanced to the newest root's birth ONLY when a NewRoots hint patch
     * actually ships. A root counts as NEW only when its birth is STRICTLY greater than the
     * key: pre-existing roots never inflate the count, deleting the newest root cannot
     * produce a hint (the fresh newest birth falls BELOW the key even as old roots enter
     * the probe), and a rescan is idempotent (birth == key is not new). `None` = not yet
     * anchored (detection is delayed until a probe succeeds). Bounded (one value) — never
     * an accumulating set.
     */
    newRootsHighWater: Option[Long],
    /** True while the baseline is in flight: NO polling/refresh until it is complete. */
    snapshotPending: Boolean,
    /** Projection counter: ZERO baseline, strictly +1 per emitted patch (never reused). */
    projCounter: Long,
    /** Last installed DB head watermark (`through` axis; nondecreasing). */
    lastThrough: Long,
    /** Journal coverage sampled WITH the baseline read (a wake hint, never a watermark). */
    lastCoverage: Long,
    /**
     * INDEPENDENT server-evaluated journal cursor (the skip-routing "eval head"): the DB head
     * at which this slot's view was last EVALUATED against the journal — advanced on EVERY
     * real read (baseline, forward refresh, no-op refresh) regardless of whether a patch was
     * DELIVERED. NEVER misrepresented as the client-delivered watermark: `lastThrough` stays
     * the honest delivered head (advanced ONLY on a real patch), while `journalEvalHead`
     * tracks journal evaluation independently. A skip advances `journalEvalHead` to the
     * proven `throughHead` WITHOUT touching `lastThrough` (no fake ACK/patch, no client
     * counter change). The signal-path skip gate is `signal.head > journalEvalHead` (never
     * `> lastThrough`); the regression guard compares the signal head against THIS cursor too.
     * Bounded (one scalar) — never an accumulating set.
     */
    journalEvalHead: Long,
    /**
     * The slot's last ADOPTED [[RoutingStamp]] `(viewEpoch, claimWrites)` — recorded from the
     * ACTUAL read page (`WindowPage.routingStamp`), NEVER from a lagging signal, on EVERY adopted
     * read (baseline / forward refresh / no-op). On a SKIP (no read) it adopts the signal's stamp.
     * The stamp axis of a skip ([[M2Invalidation.stampsAgree]]) compares THIS against the CURRENT
     * signal stamp: a `viewEpoch` mismatch (grants / visibility / topology / pruning) or a
     * `claimWrites` delta != the interval's well-formed claim/release count => NO skip. `None`
     * (no stamp sampled) disables the axis => no skip. Bounded (one value).
     */
    slotStamp: Option[RoutingStamp],
    /** A's `WindowPage.topRoot` at the last read (offscreen new-root detection). */
    lastTopRoot: Option[String],
    /** True after a reset: wait for the client's advanced-generation re-watch. */
    purged: Boolean,
    /**
     * True after a DELAYED roots probe (the probe read failed, or it STRADDLED the window
     * read): forces the NEXT refresh to re-probe even if the top root is unchanged, so a
     * delayed detection is never silently dropped by the top-unchanged guard. Cleared the
     * first time a consistent probe succeeds. Bounded: at most the straddle/failed-probe
     * storm's extra probes — never a per-refresh probe.
     */
    probeDelayed: Boolean,
)

/** Live state of the INDEPENDENT history slot (separate subId AND generation). */
private[server] final case class M2HistorySlot(
    subId: String,
    generation: Counter,
    nodeId: String,
    cursor: Option[String],
    limit: Int,
    lastCoverage: Long,
    /** Same-snapshot committed watermark of the last emitted page (HistoryPage.head). */
    lastHead: Long,
    /** Fingerprint of the last emitted page: an unchanged re-read is NEVER re-emitted. */
    lastFingerprint: Option[String],
    purged: Boolean,
    /** The `viewEpoch` of the last EMITTED page's signal. A same-head viewEpoch move can HIDE a
     *  history subject (grants / visibility) WITHOUT changing workspaces/grants/head, so an
     *  epoch move forces a history re-read / invalidate (never a silent idle). `None` = not yet
     *  established (the initial read also re-reads: the initial-snapshot race). Bounded. */
    lastViewEpoch: Option[Long] = None,
    /**
     * M4-J1 (wire/m4-contract.md §8.1, server/m4-reads.md §3): `true` ONLY for a negotiated
     * `m2:m3:m4:` client whose `m2.history` carried `rich = true` — the read routes through
     * [[darkforest.core.ForestReadStore.readRichHistory]] instead of `readHistory`. The flag
     * is the wire TRANSPORT only; the server enforces the policy (the default `false` keeps
     * the frozen plain page and the raw M2 behavior byte-identical). Bounded (one scalar).
     */
    rich: Boolean = false,
)

/** Credit kind of one outstanding frame (window parts/patches vs history pages). */
private[server] enum CreditKind:
  case Window, History

/**
 * One reserved-then-acked outbound entry (coordinator: "reserve actual encoded UTF8
 * credit atomically BEFORE enqueue ... strict FIFO validate one matching
 * bytes+through+sub+generation per part incl history (through=0)").
 */
private[server] final case class CreditEntry(
    tag: SlotTag,
    kind: CreditKind,
    /** Frame watermark the entry was emitted under (window: page head; history: 0). */
    through: Long,
    /** Actual encoded UTF-8 byte count, reserved BEFORE enqueue. */
    bytes: Int,
)

/**
 * Result of ONE offscreen-new-root probe (plan §4.5), computed from a bounded roots-only
 * ordered aggregate probe + the slot's immutable-birth high-water key:
 *  - `count`: new OFFSCREEN roots (the `newRoots` hint count; 0 = no hint);
 *  - `highWater`: the newest authorized root's immutable birth (Some when the probe
 *    succeeded) — the candidate key value. It is ABSORBED into the slot key when a hint
 *    patch ships (count > 0) OR when in-page new roots (count == 0 because every new root
 *    is inside the retained window and is announced by their UPSERT) advance the newest
 *    birth past the current key — so a later displacement of an in-page-inserted root can
 *    never re-announce it. Never regressed (deletion/reorder lowers the newest birth).
 *  - `anchorNow`: true when the key was unanchored and must be SET this pass (anchoring
 *    emits NO hint — detection was delayed, not wrong).
 *  - `delayed`: true when this pass WANTED to probe but could NOT reach a consistent
 *    result (the probe read failed, or it STRADDLED the window read). The slot records
 *    this so the NEXT refresh re-probes even if the top root is unchanged — a delayed
 *    detection is never silently dropped by the top-unchanged guard. Bounded: the flag
 *    clears the first time a consistent probe succeeds.
 */
private[server] final case class OffscreenNewRoots(
    count: Int,
    highWater: Option[Long],
    anchorNow: Boolean,
    delayed: Boolean,
)

/** Mapping + bound helpers shared by the snapshot builder and the live diff. */
private[server] object M2Records:

  /** Core rows for a stage: aggregate bands are ROOTS ONLY (coordinator decision). */
  def coreRows(page: WindowPage, stage: ZoomStage): List[WindowNode] =
    if stage == ZoomStage.Aggregate then page.nodes.filter(_.kind == NodeKind.Root)
    else page.nodes

  /**
   * Overscan prefetch depth per side: the extended read stays inside the 500-row engine
   * bound (`before + after + 1 <= maxRows`) while adding surrounding rows on both sides.
   */
  def overscanRows(params: M2WindowParams): Int =
    math.max(0, math.min(M2Session.MaxOverscanRows,
      (M2Session.MaxWindowReadRows - (params.before + params.after + 1)) / 2))

  /** M9 [DF-M9-LIVE-CREATE]: the OWN-claim-facts predicate for a Run record — the node's
   *  conversation is EXACTLY a canonical canvas conversation (`canvas:<canonical lowercase
   *  uuid>` — the same definition [[darkforest.core.Creation.validateUuid]] uses) AND the
   *  store-provided claim facts are PRESENT (owned, or a non-zero revision). The frozen core
   *  default for Run rows (Unowned/0) is NOT "present": synthetic/legacy stacks keep the
   *  frozen no-badge wire byte-identically. Never a root fact — the caller maps the node's
   *  OWN [[darkforest.core.WindowNode.owner]]/`claimRev`. */
  def ownClaimFactsPresent(node: darkforest.core.WindowNode): Boolean =
    (node.owner != Ownership.Unowned || node.claimRev != 0L) &&
      isCanonicalCanvasConversation(node.conversationId)

  /** M9: EXACT canonical canvas conversation id check (prefix + canonical lowercase UUID
   *  suffix, nothing more). */
  def isCanonicalCanvasConversation(conversationId: darkforest.core.ConversationId): Boolean =
    val value = conversationId.value
    value.startsWith(darkforest.core.Creation.CanonicalPrefix) &&
      darkforest.core.ingest.Validate.isCanonicalUuid(
        value.drop(darkforest.core.Creation.CanonicalPrefixLength))

  /** The extended request for ONE bounded read (geometry + overscan in a single snapshot). */
  def extendedParams(params: M2WindowParams): M2WindowParams =
    val extra = overscanRows(params)
    params.copy(before = params.before + extra, after = params.after + extra)

  def toWindowRequest(params: M2WindowParams): WindowRequest =
    WindowRequest(
      anchor = params.anchor.map(NodeId(_)),
      before = params.before,
      after = params.after,
      maxDepth = Some(params.depth),
      // The closed wire layout name maps to the core indented layout (m2-contract.md §7).
      layout = WindowLayout.Indented,
      detail = params.stage match
        case ZoomStage.Aggregate => WindowDetail.Aggregate
        case ZoomStage.Compact   => WindowDetail.Compact
        case ZoomStage.Full      => WindowDetail.Full,
      folds = params.folds.map(NodeId(_)).toSet,
      maxRows = M2Session.MaxWindowReadRows,
      // M4-J1: the view state and the trusted sweep clock ride the request VERBATIM — the
      // store applies the filter membership + enrichment + shared clock, and the full
      // request identity (view/nowSeconds included) is what the singleflight coalescing
      // key carries: reads with different views or clocks are NEVER shared.
      view = params.view,
      nowSeconds = params.nowSeconds,
    )

  /**
   * WindowNode -> M2NodeRecord (m2-contract.md §4 mapping). The conversation id is sent
   * ONLY on root records (coordinator: "send conversation only on root records — else
   * selector duplicate"); roots carry the canonical conversation via A's
   * `WindowNode.conversationId`. Aggregate rows carry no claim and no labels.
   */
  def toRecord(node: WindowNode, slot: Int, params: M2WindowParams): M2NodeRecord =
    val aggregate = params.stage == ZoomStage.Aggregate
    M2NodeRecord(
      id = node.id.value,
      born = node.birth.toDouble,
      // B REAL-2: the wire `state` carries the AUTHORITATIVE detailed status
      // when enrichment ran (view + non-Aggregate); the historical coarse
      // lifecycle, the aggregate path and M1 stay byte-identical.
      state = if !aggregate && node.info.isDefined then M6RunStatus.labelOf(node)
              else node.status.toString,
      parent = node.parentId.map(_.value),
      conversation = if node.kind == NodeKind.Root then Some(M2CoreBridge.conversationOf(node)) else None,
      // B REAL-2/3: human card title via the shared M6RunTitle precedence
      // (H REAL-2 contract: WindowNode.displayTitle); geometry strips it
      // (toGeometryRecord), so no leak.
      assignment = if !aggregate && node.info.isDefined then M6RunTitle.label(node) else None,
      badge = "",
      depth = node.depth,
      severity = clampToInt(node.severity),
      slot = slot,
      folded = params.folds.contains(node.id.value),
      topLevelCanvas = None,
      aggregateRuns = if aggregate then Some(node.descendantCount) else None,
      aggregateActivity = if aggregate then Some(clampToInt(node.latestActivity)) else None,
      claim =
        if node.kind == NodeKind.Root && !aggregate then
          Some(ClaimBadge(
            owner = node.owner match
              case Ownership.Owned(by) => Some(by.value)
              case Ownership.Unowned   => None,
            claimRev = WsSession.counterOf(node.claimRev),
          ))
        else if !aggregate && M2Records.ownClaimFactsPresent(node) then
          // M9 [DF-M9-LIVE-CREATE]: a REAL Run node whose conversation is EXACTLY a canonical
          // canvas conversation carries its OWN store-provided claim facts when PRESENT —
          // the badge is the node's OWN owner/revision, NEVER the root's (no root fallback),
          // and M2Diff's per-node claim diff ships the updates keyed by the node id. An
          // UNCLAIMED canonical Run node (Unowned/0 — the frozen core default for Run rows)
          // keeps the frozen no-badge wire byte-identically, so every synthetic/legacy stack
          // is unchanged; only store-provided non-default facts become visible.
          Some(ClaimBadge(
            owner = node.owner match
              case Ownership.Owned(by) => Some(by.value)
              case Ownership.Unowned   => None,
            claimRev = WsSession.counterOf(node.claimRev),
          ))
        else None,
      // M4-J1: the bounded public run summary rides the LABELS band only (the store fills it
      // ONLY when the request carries a view and the detail is non-Aggregate). Aggregate
      // rows NEVER carry info/labels; the geometry projection strips it (toGeometryRecord).
      info = if aggregate then None else node.info,
      // M7 REOPEN-OPEN-CONVERSATION: OPTIONAL authorized READ-ONLY child-link override
      // (transport data ONLY — never identity/claim/owner/pin). This record mapping emits
      // it ONLY for a real (non-Root, non-Aggregate) row whose DIRECT PARENT is OUTSIDE
      // this bounded page (`edgeClipped`): the client cannot infer the conversation from a
      // visible parent, so the row's OWN already-authorized binding rides along. Sourced
      // from the authorized WindowNode.conversationId ONLY: no extra fetch, no store
      // mutation. A Run's conversationId is its OWN stored conversation and MAY differ from
      // its parent's; the DISTINCT-ownership in-page case is decided at the PAGE level
      // (M2Session partition compares the authorized rows of the same bounded page), not
      // here. In-page rows whose conversation equals their parent's are NOT emitted
      // (ordinary inheritance — the client already resolves it from the visible parent).
      linkConversation =
        if !aggregate && node.kind != NodeKind.Root && node.edgeClipped then
          Some(node.conversationId.value)
        else None,
    )

  /**
   * Geometry-band projection of a record: NO labels (coordinator: "geometry MUST NOT
   * contain labels"). The labels band overlays the SAME slots with the full record
   * (badge/claim/assignment); the client places records by slot, so no row is duplicated
   * in the projection — the labels band REPLACES the geometry row of the same id.
   */
  def toGeometryRecord(record: M2NodeRecord): M2NodeRecord =
    // M4-J1: the geometry band carries NO labels AND NO run info — the info rides the
    // labels band overlay of the SAME slot (the client places by slot, so no row is
    // duplicated in the projection).
    // M7 REOPEN: the geometry band ALSO carries NO child-link override (`linkConversation`
    // rides the labels band / delta Upserts only — NO link fields on geometry).
    record.copy(badge = "", assignment = None, claim = None, info = None, linkConversation = None)

  def clampToInt(value: Long): Int =
    if value > Int.MaxValue.toLong then Int.MaxValue
    else if value < Int.MinValue.toLong then Int.MinValue
    else value.toInt

  /**
   * Conservative per-record byte estimate for the first-geometry bound (≤256 KiB per
   * part): JSON punctuation/quotes/commas + id/parent/conversation/state lengths + a
   * claim-badge allowance. The chunker keeps a safety margin under the bound.
   */
  def estimateRecordBytes(record: M2NodeRecord): Int =
    120 + record.id.length +
      record.conversation.fold(0)(_.length) +
      // M7 REOPEN: the child-link override key+value when present (`"linkConversation":`).
      record.linkConversation.fold(0)(c => 20 + c.length) +
      record.parent.fold(0)(_.length) +
      record.state.length +
      // B REAL-2/3/5: escaped human-title bytes — JSON field overhead +
      // worst case escape expansion (\uXXXX = 6 chars per unit); `String.
      // length` IS the UTF-16 unit count on JVM and Scala.js. Limits
      // unchanged.
      record.assignment.fold(0)(a => 16 + 6 * a.length) +
      record.badge.length +
      record.claim.fold(64)(_ => 64) +
      // M4-J1: the bounded public run summary estimate (ten closed fields: the text fields
      // by length + a fixed allowance for the six optional numerics) — the chunker keeps
      // the part bound honest for info-bearing records.
      record.info.fold(0) { info =>
        96 + info.workspace.length + info.state.length + info.badge.length +
          info.activity.fold(0)(_.length) + 64
      }

  /**
   * Greedy chunking: ≤ maxNodes rows AND ≤ maxBytes estimated per part. foldRight with
   * `record :: current` accumulates IN ORDER (the rightmost record seeds the last part and
   * each earlier record is prepended) — NO post-reverse: reversing here flipped every part
   * and shipped snapshot rows in reverse DFS order.
   */
  def chunk(records: List[M2NodeRecord], maxNodes: Int, maxBytes: Int): List[List[M2NodeRecord]] =
    records
      .foldRight(List.empty[List[M2NodeRecord]]: List[List[M2NodeRecord]]) { (record, acc) =>
        acc match
          case Nil => List(List(record))
          case current :: rest =>
            val nodeCount = current.length
            val byteCount = current.map(estimateRecordBytes).sum
            val extraBytes = estimateRecordBytes(record)
            if nodeCount + 1 > maxNodes || byteCount + extraBytes > maxBytes then
              List(record) :: acc
            else (record :: current) :: rest
      }

  /** Stable fingerprint of an emitted history page (unchanged re-reads are never re-emitted). */
  def historyFingerprint(
      rows: List[darkforest.wire.HistoryRow],
      cursor: Option[String],
      hasMore: Boolean,
  ): String =
    val rowPart = rows.map(row => s"${row.t}|${row.kind}|${row.data}").mkString(",")
    s"$hasMore|${cursor.getOrElse("")}|$rowPart"

/** B1 REAL-1: the single authoritative DETAILED run-status derivation for the
 *  real (PgStore ingest) path. Mirrors the core ViewFilter Labels rules
 *  (m4-filters.md §4) at the WindowNode level so server consumers
 *  (patch/reconnect builders, history, tests) and every browser surface agree
 *  on one vocabulary. PRECEDENCE:
 *   1. RunInfo present (enrichment ran: view + non-Aggregate detail):
 *      outcome = the winning `state` clock text (RunInfo default `idle`);
 *      activity = the winning `activity` clock text;
 *   2. NO RunInfo (Aggregate / no view / store not opted in / synthetic):
 *      a ROOT mirrors its public lifecycle (Failed => "failed", Settled =>
 *      "finished"; Growing is ambiguous upstream => "unknown"); a RUN carries
 *      no state of its own => None — TRUTHFUL MISSING, never fabricated.
 *  The wire `state` FIELD set stays schema-frozen; its VALUE is the enriched
 *  detailed label for non-Aggregate records carrying RunInfo, and the coarse
 *  lifecycle name otherwise (no view / aggregate / M1) — consumers may still
 *  prefer outcome/activity and fall back truthfully.
 */
object M6RunStatus:
  /** The closed "unknown" fallback (ambiguous lifecycle / anonymous run). */
  val UnknownOutcome: String = "unknown"

  private def trimmedLower(value: String): Option[String] =
    Option(value).map(_.trim.toLowerCase).filter(_.nonEmpty)

  /** The authoritative detailed outcome (lower-case closed vocabulary), or
   *  None for a run without ingest data (truthful missing). */
  def outcomeOf(node: WindowNode): Option[String] =
    node.info.flatMap(info => trimmedLower(info.state))
      .orElse(rootLifecycleOutcome(node))

  private def rootLifecycleOutcome(node: WindowNode): Option[String] =
    if node.kind != NodeKind.Root then None
    else
      Some(node.status match
        case ConversationStatus.Failed  => "failed"
        case ConversationStatus.Settled => "finished"
        case ConversationStatus.Growing => UnknownOutcome)

  /** The detailed activity clock text (lower-case) when present. */
  def activityOf(node: WindowNode): Option[String] =
    node.info.flatMap(_.activity).flatMap(trimmedLower)

  /** Display label: the detailed outcome when authoritative, else the
   *  truthful coarse lifecycle (root only), else "unknown". */
  def labelOf(node: WindowNode): String =
    outcomeOf(node).getOrElse(UnknownOutcome)