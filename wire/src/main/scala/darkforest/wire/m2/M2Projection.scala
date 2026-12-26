package darkforest.wire.m2

import darkforest.wire.*
import darkforest.screen.m2.BandKind

/**
 * Pure client-side projection state machine for the M2 progressive family
 * (browser/m2-contract.md, AMENDED; rewrite plan §4 "Protocol and recovery").
 *
 * No DOM, no socket, no timers: every transition is a pure function of
 * (state, frame, wireBytes), so JVM and JS run identical tests. The browser
 * (`M2Stream`) owns the socket and turns the returned state into sends.
 *
 * Invariants encoded here (coordinator integration decisions are mandatory):
 *  - ONE window subscription + ONE independent history subscription, each
 *    with its own subId and generation; EXACT generation match — older,
 *    newer and foreign-subId frames (including resets) are discarded before
 *    touching state;
 *  - readiness: exactly one `m2.opened` per generation, `seq` 0,1,2,… with a
 *    consistent `total`, consistent `stage`+`watermark` across parts; a
 *    missing final chunk never becomes ready; `m2.ready` is accepted ONLY
 *    when every part arrived AND its stage/watermark equal the parts' (the
 *    baseline is installed atomically — a mismatch fails closed and adopts
 *    NOTHING); pre-ready deltas are buffered with a bound (≤256 KiB / ≤256
 *    ops) or the client resyncs;
 *  - GENERATION SWITCHING: the previous scene is RETAINED (no blank seam)
 *    until the replacement is READY; at ready the projection holds EXACTLY
 *    the replacement window's records (previous-generation ids not placed by
 *    the current generation are dropped — no stale tail), the final slots
 *    are CONTIGUOUS 0..n-1, and rows are stable-ordered by `slot` (the
 *    geometry band paints nonzero slots, the labels band overlays the SAME
 *    ids/slots, overscan surrounds BOTH edges);
 *  - projection counters: the baseline counter is ZERO after ready
 *    (independent of the DB watermark); a patch's `base` must equal the
 *    RUNNING projection, `next` > `base`, `through` nondecreasing and the
 *    patch `stage` must equal the current stage — violations request a
 *    resnapshot, never apply; a STAGE CHANGE therefore replaces the window
 *    via an advanced generation;
 *  - the server's DFS row order is PRESERVED by `slot` (parts and patches);
 *    `reorder.before` is keyed by ID (the FOLLOWING row's id) — never by
 *    record identity;
 *  - claim observations never regress: an upsert/claim/snapshot record with
 *    a stale `claimRev` updates the internal max but never writes a stale
 *    badge; `maxClaimRev` is BOUNDED (pruned to the replaced rows'
 *    conversations at every ready — it cannot grow across 1000 windows);
 *  - ACK accounting is PER FRAME with the ACTUAL UTF-8 bytes of each
 *    consumed opened/chunk/patch (window slot) — a FIFO of pending ACKs the
 *    server's strict-FIFO exact-byte ledger can match ONE BY ONE (a summed
 *    cross-frame ACK matches nothing); history pages ACK on the history slot
 *    with through="0"; pre-ready patches credit their own bytes WHEN APPLIED
 *    at ready (replayed once, in order, per-link validated);
 *  - access revocation on ANY CURRENT slot (window OR history) purges
 *    EVERYTHING; a stale/foreign revocation purges nothing;
 *  - bounded state everywhere: history pages ≤4 nodes, resolve outcomes ≤64,
 *    queued deltas bounded, rows ≤ MaxSlot+1 — no unbounded accumulation.
 */
object M2Projection:

  /** Lifecycle of the window subscription. */
  enum Phase:
    case Idle, Snapshot, Live, Resyncing

  /** History row page for one node (newest-first). */
  final case class HistoryPage(
      nodeId: String,
      rows: List[HistoryRow],
      cursor: Option[String],
      hasMore: Boolean,
  )

  final case class ResolveOutcome(
      commandId: String,
      status: ResolveStatus,
      nodeId: String,
      conversationId: Option[String],
      observed: Option[ClaimBadge],
  )

  final case class State(
      phase: Phase = Phase.Idle,
      /** The ONE active window subscription: (subId, generation). */
      window: Option[(String, Counter)] = None,
      /** The independent history subscription: (subId, generation). */
      history: Option[(String, Counter)] = None,
      stage: Option[ZoomStageAlias] = None,
      // ---- snapshot bookkeeping (one generation at a time) ----
      openedThisGeneration: Boolean = false,
      expectedSeq: Int = 0,
      total: Option[Int] = None,
      snapWatermark: Option[Counter] = None,
      snapStage: Option[ZoomStageAlias] = None,
      // ---- consumed projection ----
      watermark: Option[Counter] = None,
      /** Projection counter of the applied delta chain; ZERO after baseline. */
      projection: Option[Counter] = None,
      /** Server DFS order, placed by `slot`. Never globally re-sorted. */
      rows: List[M2NodeRecord] = Nil,
      /** Ids placed by the CURRENT generation's parts: at ready the retained
       *  previous-generation rows are replaced by EXACTLY these records. */
      genPlacedIds: Set[String] = Set.empty,
      /** Ids placed by the CURRENT generation's GEOMETRY band. The labels band
       *  must overlay a geometry id from the SAME generation at the SAME slot
       *  — an alien id (no geometry), a forged overlay or a slot that drifted
       *  from the geometry row is rejected; a geometry id reused by an later
       *  geometry chunk of the same generation is a cross-chunk duplicate. */
      genGeometryIds: Set[String] = Set.empty,
      maxClaimRev: Map[String, Counter] = Map.empty,
      // ---- bounded side state ----
      historyPages: Map[String, HistoryPage] = Map.empty,
      historyOrder: List[String] = Nil,
      resolves: Map[String, ResolveOutcome] = Map.empty,
      resolveOrder: List[String] = Nil,
      // ---- pre-ready delta buffer (bounded); each entry carries the frame's
      //      ACTUAL wire bytes so the per-frame ACK is exact at ready ----
      queuedPatches: List[(M2ServerFrame.Patch, Int)] = Nil,
      queuedOps: Int = 0,
      queuedBytes: Int = 0,
      // ---- ACK accounting: FIFO of PENDING per-frame ACKs (actual UTF-8
      //      bytes). The server's credit ledger matches strict-FIFO with
      //      EXACT bytes, so each consumed frame is ACKed ONE BY ONE — a
      //      summed cross-frame total matches nothing. ----
      pendingWindowAcks: List[(Counter, Int)] = Nil,
      pendingHistoryAcks: List[(String, Counter, Int)] = Nil,
      // ---- announcements ----
      offscreenRoots: Int = 0,
      /** Top-level roots that NEWLY ARRIVED via an in-window UPSERT (depth 0,
       *  not previously retained). DISJOINT from `offscreenRoots`: the server's
       *  NewRoots high-water probe excludes in-window roots
       *  (`newRootIds -- freshWindowIds`), so those arrive here as Upserts and
       *  are never double-counted. Tracked by ID, ADDITIONS ONLY (a Remove never
       *  inflates it; a re-Upsert of a retained root is not new). Consumed by
       *  [[takeInWindowNewRoots]]; the browser owns the viewport decision
       *  (count only when above the visible range AND scrolled, never at top). */
      inWindowNewRoots: Set[String] = Set.empty,
      resnapshotNeeded: Option[String] = None,
      historyResubscribe: Boolean = false,
      lastAnchorLost: Option[(String, Option[String])] = None,
      anchorHit: Option[Boolean] = None,
      anchorNeighbor: Option[String] = None,
      hasMoreBefore: Option[Boolean] = None,
      hasMoreAfter: Option[Boolean] = None,
  ):
    def node(id: String): Option[M2NodeRecord] = rows.find(_.id == id)

  /** Alias kept short; the wire/screen enum is the real type. */
  type ZoomStageAlias = darkforest.screen.m2.ZoomStage

  private val MaxHistoryNodes = 4
  private val MaxResolveOutcomes = 64
  private val Zero: Counter = Counter.of("0").get

  // ------------------------------------------------------------------ subscriptions

  /** Begin (or re-begin) the window subscription at a fresh generation.
   *  A COMMITTED (Live) previous scene SURVIVES (no blank seam between
   *  windows/stages) and is REPLACED at ready by exactly the current
   *  generation's records (`genPlacedIds`). An INCOMPLETE previous generation
   *  (Snapshot/Resyncing/Idle) holds only partial rows — they are DROPPED so
   *  rapid generation switches that never reach Ready cannot accumulate
   *  unbounded rows. `maxClaimRev` is pruned to the retained rows'
   *  conversations (the same bound); the generation's placement bookkeeping
   *  (`genPlacedIds` / `genGeometryIds`) starts fresh, and in-window new-root
   *  hints NEVER leak across generations (a fresh window's baseline is not an
   *  arrival). */
  def beginWindow(state: State, subId: String, generation: Counter): State =
    val retainedRows = if state.phase == Phase.Live then state.rows else Nil
    val retainedConversations = retainedRows.flatMap(_.conversation).toSet
    state.copy(
      phase = Phase.Snapshot,
      window = Some((subId, generation)),
      rows = retainedRows,
      maxClaimRev = state.maxClaimRev.filter { (cid, _) => retainedConversations.contains(cid) },
      openedThisGeneration = false,
      expectedSeq = 0,
      total = None,
      snapWatermark = None,
      snapStage = None,
      projection = None,
      queuedPatches = Nil,
      queuedOps = 0,
      queuedBytes = 0,
      genPlacedIds = Set.empty,
      genGeometryIds = Set.empty,
      // A replacement window starts fresh: in-window new-root hints never
      // leak across generations (displaced PRE-EXISTING roots are already
      // excluded per-Upsert by the prior-retention check in the op handler).
      inWindowNewRoots = Set.empty,
      pendingWindowAcks = Nil,
      resnapshotNeeded = None,
      lastAnchorLost = None,
      anchorHit = None,
      anchorNeighbor = None,
      hasMoreBefore = None,
      hasMoreAfter = None,
    )

  /** Begin the independent history subscription. Reset/reconnect purges
   *  history pages and any pending history ACKs (contract §9.4). */
  def beginHistory(state: State, subId: String, generation: Counter): State =
    state.copy(
      history = Some((subId, generation)),
      historyPages = Map.empty,
      historyOrder = Nil,
      pendingHistoryAcks = Nil,
      historyResubscribe = false,
    )

  // ------------------------------------------------------------------ guards

  private def windowCurrent(state: State, subId: String, generation: Counter): Boolean =
    state.window.contains((subId, generation))

  private def historyCurrent(state: State, subId: String, generation: Counter): Boolean =
    state.history.contains((subId, generation))

  // ------------------------------------------------------------------ transitions

  /**
   * Apply one server frame. `wireBytes` is the frame's actual UTF-8 length
   * (ACK accounting); 0 for frames the server did not send (tests).
   */
  def apply(state: State, frame: M2ServerFrame, wireBytes: Int = 0): State = frame match
    case _: M2ServerFrame.Supported => state // the stream handles activation

    case f: M2ServerFrame.Opened => onPart(state, f.subId, f.generation, f.seq, f.total,
      f.stage, f.band, f.watermark, f.nodes, wireBytes, first = true)

    case f: M2ServerFrame.Chunk => onPart(state, f.subId, f.generation, f.seq, f.total,
      f.stage, f.band, f.watermark, f.nodes, wireBytes, first = false)

    case f: M2ServerFrame.Ready => onReady(state, f)

    case f: M2ServerFrame.Patch => onPatch(state, f, wireBytes)

    case f: M2ServerFrame.HistoryPage =>
      if !historyCurrent(state, f.subId, f.generation) then state
      else
        val pages = state.historyPages.updated(f.nodeId,
          HistoryPage(f.nodeId, f.rows, f.cursor, f.hasMore))
        // Bounded: keep the newest MaxHistoryNodes nodes' pages.
        val order = (f.nodeId :: state.historyOrder.filterNot(_ == f.nodeId)).take(MaxHistoryNodes)
        val kept = order.flatMap(id => pages.get(id).map(p => (id, p))).toMap
        state.copy(historyPages = kept, historyOrder = order,
          pendingHistoryAcks = state.pendingHistoryAcks :+ (f.subId, f.generation, wireBytes))

    case f: M2ServerFrame.ResolveResult =>
      val resolves = state.resolves.updated(f.commandId,
        ResolveOutcome(f.commandId, f.status, f.nodeId, f.conversationId, f.observed))
      val order = (f.commandId :: state.resolveOrder.filterNot(_ == f.commandId)).take(MaxResolveOutcomes)
      state.copy(resolves = order.flatMap(id => resolves.get(id).map(r => (id, r))).toMap, resolveOrder = order)

    case f: M2ServerFrame.AnchorLost =>
      if !windowCurrent(state, f.subId, f.generation) then state
      else state.copy(lastAnchorLost = Some((f.anchor, f.neighbor)))

    case f: M2ServerFrame.Reset =>
      if f.reason == M2ResetReason.AccessRevoked then
        // Revocation on ANY CURRENT slot (window OR history) purges EVERYTHING
        // (both subscriptions, all retained rows/pages); a stale-generation or
        // foreign-subId revocation is discarded and purges NOTHING.
        if windowCurrent(state, f.subId, f.generation) ||
          historyCurrent(state, f.subId, f.generation) then State()
        else state
      else if windowCurrent(state, f.subId, f.generation) then
        state.copy(phase = Phase.Resyncing, resnapshotNeeded = Some(M2ResetReason.wireKey(f.reason)))
      else if historyCurrent(state, f.subId, f.generation) then
        // History-side reset: purge pages; the stream re-watches the history slot.
        state.copy(historyPages = Map.empty, historyOrder = Nil,
          pendingHistoryAcks = Nil, historyResubscribe = true)
      else state // unexpected/stale/foreign: never accepted

  /** Snapshot part bookkeeping: single open, exact seq, consistent total /
   *  stage / watermark, per-part record validation (duplicate ids/slots,
   *  slot range — NO silent clamping, label-overlay consistency), slot-ordered
   *  placement, generation placement tracking and per-frame byte accounting. */
  private def onPart(state: State, subId: String, generation: Counter,
                     seq: Int, total: Int, stage: ZoomStageAlias, band: BandKind,
                     watermark: Counter, nodes: List[M2NodeRecord], wireBytes: Int,
                     first: Boolean): State =
    if !windowCurrent(state, subId, generation) then state
    else if state.phase == Phase.Live then
      // A part after the baseline is complete is unexpected: resnapshot.
      state.copy(resnapshotNeeded = Some("unexpectedPart"))
    else if first then
      if state.openedThisGeneration then
        // Second open in one generation: never accepted.
        state.copy(resnapshotNeeded = Some("doubleOpen"))
      else if seq != 0 then
        state.copy(resnapshotNeeded = Some("seqGap"))
      else
        validatePart(state, band, nodes) match
          case Some(reason) => state.copy(resnapshotNeeded = Some(reason))
          case None =>
            placeWithGeometryTracking(state, nodes, band)
              .copy(
                openedThisGeneration = true,
                expectedSeq = 1,
                total = Some(total),
                snapWatermark = Some(watermark),
                snapStage = Some(stage),
                stage = Some(stage),
                watermark = Some(watermark),
                pendingWindowAcks = state.pendingWindowAcks :+ (watermark, wireBytes),
              )
    else
      // Continuation part: exact seq, consistent total/stage/watermark, no
      // excess beyond the declared total.
      if !state.openedThisGeneration then
        state.copy(resnapshotNeeded = Some("seqGap"))
      else if seq != state.expectedSeq then
        // A gap (missing part) or a jump past the expected seq.
        state.copy(resnapshotNeeded = Some("seqGap"))
      else if !state.total.contains(total) then
        state.copy(resnapshotNeeded = Some("inconsistentSnapshot"))
      else if !state.snapWatermark.contains(watermark) then
        // The snapshot watermark is IMMUTABLE across parts.
        state.copy(resnapshotNeeded = Some("inconsistentSnapshot"))
      else if !state.snapStage.contains(stage) then
        // The snapshot stage is IMMUTABLE across parts.
        state.copy(resnapshotNeeded = Some("inconsistentSnapshot"))
      else if seq >= total then
        // More parts than the declared total: excess, never accepted.
        state.copy(resnapshotNeeded = Some("excessPart"))
      else
        validatePart(state, band, nodes) match
          case Some(reason) => state.copy(resnapshotNeeded = Some(reason))
          case None =>
            placeWithGeometryTracking(state, nodes, band)
              .copy(
                expectedSeq = seq + 1,
                pendingWindowAcks = state.pendingWindowAcks :+ (watermark, wireBytes),
              )

  /** Per-part record validation — explicit rejection, NO silent clamping:
   *   - duplicate ids OR slots WITHIN one part are inconsistent;
   *   - a slot outside 0..MaxSlot is rejected (never clamped);
   *   - a GEOMETRY-band id already placed by an EARLIER geometry chunk of the
   *     SAME generation is a cross-chunk duplicate (the server emits each node
   *     in EXACTLY one geometry chunk);
   *   - a LABELS-band record MUST overlay a geometry record of the SAME
   *     generation at the SAME slot: an id with no geometry (alien), a forged
   *     overlay, or a slot that drifted from the geometry row is rejected. */
  private def validatePart(state: State, band: BandKind, nodes: List[M2NodeRecord]): Option[String] =
    val ids = nodes.map(_.id)
    val slots = nodes.map(_.slot)
    if ids.distinct.size != ids.length || slots.distinct.size != slots.length then
      Some("duplicateRecord")
    else if nodes.exists(n => n.slot < 0 || n.slot > M2Protocol.Limits.MaxSlot) then
      Some("slotOutOfRange")
    else if band == BandKind.Geometry then
      // Cross-chunk duplicate: this id was already placed by an earlier
      // geometry chunk of the same generation.
      if nodes.exists(n => state.genGeometryIds.contains(n.id)) then Some("duplicateRecord")
      else None
    else if band == BandKind.Labels then
      // Every label MUST match a SAME-generation geometry record at the SAME
      // slot: no alien ids (no geometry at all), no forged/shifted overlays.
      val invalid = nodes.exists { rec =>
        !state.genGeometryIds.contains(rec.id) ||
          !state.node(rec.id).exists(_.slot == rec.slot)
      }
      if invalid then Some("labelMismatch") else None
    else None // Overscan: disjoint surrounding rows, placed directly

  /** Ready: only with a COMPLETE snapshot (incl. the final chunk), consistent
   *  immutable stage/watermark and contiguous final slots; the retained
   *  previous scene is REPLACED by exactly the current generation's records;
   *  baseline projection counter is ZERO; the bounded queued chain replays
   *  ONCE, in order, per-link validated, each patch credited its own bytes. */
  private def onReady(state: State, f: M2ServerFrame.Ready): State =
    if !windowCurrent(state, f.subId, f.generation) then state
    else if !state.openedThisGeneration then
      state.copy(resnapshotNeeded = Some("readyWithoutOpen"))
    else if state.expectedSeq < state.total.getOrElse(-1) then
      // Missing final chunk(s): never ready.
      state.copy(resnapshotNeeded = Some("incompleteSnapshot"))
    else if !state.snapStage.contains(f.stage) then
      // Ready's stage MUST equal the snapshot's immutable stage.
      state.copy(resnapshotNeeded = Some("inconsistentSnapshot"))
    else if !state.snapWatermark.contains(f.watermark) then
      // Ready's watermark MUST equal the parts' (atomic baseline install).
      // A mismatch fails closed and ADOPTS NOTHING.
      state.copy(resnapshotNeeded = Some("inconsistentSnapshot"))
    else
      // REPLACE the retained stale rows: hold EXACTLY the replacement
      // window's records (previous-generation ids not placed by this
      // generation are dropped — no stale tail, even when smaller).
      val replaced = state.copy(rows = state.rows.filter(r => state.genPlacedIds.contains(r.id)))
      // `place` keeps the row list in server DFS (slot) order via sorted
      // insertion, so the ACTUAL list order must BE the contiguous run
      // 0..n-1 — not merely a contiguous multiset (a `.sorted` comparison
      // would admit an unsorted list). A gap, a duplicate slot or an
      // out-of-order list all fail closed here.
      val slotsOk = replaced.rows.map(_.slot) == (0 until replaced.rows.size).toList
      if !slotsOk then
        replaced.copy(resnapshotNeeded = Some("nonContiguousSlots"))
      else
        val live = replaced.copy(
          phase = Phase.Live,
          projection = Some(Zero),
          watermark = Some(f.watermark),
          stage = Some(f.stage),
          anchorHit = Some(f.anchorHit),
          anchorNeighbor = f.anchorNeighbor,
          hasMoreBefore = Some(f.hasMoreBefore),
          hasMoreAfter = Some(f.hasMoreAfter),
        )
        // Replay the queued chain ONCE, in order, with per-link validation
        // against the RUNNING projection (NOT zero-relative): base == the
        // running projection, next > base, through nondecreasing, stage ==
        // the current stage. The FIRST failing link stops the queue (the
        // rest is dropped — no partial application after a violation). Each
        // applied patch is credited its OWN exact bytes (per-frame ACK).
        val (afterQueue, _) = state.queuedPatches.foldLeft((live, false)) { case ((acc, stop), (patch, bytes)) =>
          if stop then (acc, stop)
          else if !acc.stage.contains(patch.stage) then
            (acc.copy(resnapshotNeeded = Some("stageDrift")), true)
          else if Counter.compare(patch.base, acc.projection.getOrElse(Zero)) != 0 then
            (acc.copy(resnapshotNeeded = Some("staleBase")), true)
          else if Counter.compare(patch.next, patch.base) <= 0 then
            (acc.copy(resnapshotNeeded = Some("invalidPatch")), true)
          else if acc.watermark.exists(w => Counter.compare(w, patch.through) > 0) then
            (acc.copy(resnapshotNeeded = Some("journalGap")), true)
          else
            (applyPatchOps(acc.copy(watermark = Some(patch.through), projection = Some(patch.next),
              pendingWindowAcks = acc.pendingWindowAcks :+ (patch.through, bytes)),
              patch, countAck = true), false)
        }
        // Bound maxClaimRev to the conversations present in the replaced
        // rows: it cannot grow across generations/windows (1000-window test).
        // (`afterQueue` is the fold's final State; the stop flag is ignored.)
        val pruned = afterQueue.copy(maxClaimRev =
          afterQueue.maxClaimRev.filter { case (cid, _) =>
            afterQueue.rows.exists(_.conversation.contains(cid))
          })
        // Bound rows in-generation after the queued chain too (≤ MaxSlot+1).
        if pruned.rows.size > M2Protocol.Limits.MaxSlot + 1 then
          pruned.copy(resnapshotNeeded = Some("rowOverflow"))
        else pruned

  /** Ordered delta: exact generation, base == the RUNNING projection (0 at
   *  baseline), next > base, through nondecreasing, stage == current; any
   *  violation ⇒ resnapshot, never apply. */
  private def onPatch(state: State, f: M2ServerFrame.Patch, wireBytes: Int): State =
    if !windowCurrent(state, f.subId, f.generation) then state
    else if state.phase != Phase.Live then
      // Pre-ready: buffer with a bound (bytes AND ops) — carrying the frame's
      // ACTUAL wire bytes for the per-frame ACK at ready — else resync.
      val opCount = state.queuedOps + f.operations.length
      val bytes = state.queuedBytes + wireBytes
      if opCount > M2Protocol.Limits.MaxPatchOps || bytes > M2Protocol.Limits.MaxQueuedDeltaBytes then
        state.copy(resnapshotNeeded = Some("queuedOverflow"))
      else
        state.copy(queuedPatches = state.queuedPatches :+ (f, wireBytes),
          queuedOps = opCount, queuedBytes = bytes)
    else if !state.stage.contains(f.stage) then
      // A stage change WITHOUT a new generation fails closed: stage changes
      // REPLACE the window via an advanced-generation watch.
      state.copy(resnapshotNeeded = Some("stageDrift"))
    else
      val baseOk = state.projection.exists(p => Counter.compare(p, f.base) == 0)
      val nextOk = Counter.compare(f.next, f.base) > 0
      val throughOk = state.watermark.forall(w => Counter.compare(w, f.through) <= 0)
      if !baseOk then state.copy(resnapshotNeeded = Some("staleBase"))
      else if !nextOk then state.copy(resnapshotNeeded = Some("invalidPatch"))
      else if !throughOk then state.copy(resnapshotNeeded = Some("journalGap"))
      else
        val applied = applyPatchOps(state.copy(watermark = Some(f.through), projection = Some(f.next),
          stage = Some(f.stage),
          pendingWindowAcks = state.pendingWindowAcks :+ (f.through, wireBytes)),
          f, countAck = true)
        // Bound rows in-generation after a patch too (≤ MaxSlot+1): an upsert
        // flood can never grow the row list without bound.
        if applied.rows.size > M2Protocol.Limits.MaxSlot + 1 then
          applied.copy(resnapshotNeeded = Some("rowOverflow"))
        else applied

  /** Apply one patch's operations with the non-regression and keyed-order
   *  guards. The result is validated by the caller's invariants (unique
   *  slots are enforced for snapshot parts; patch upserts may transiently
   *  overlap slots until the next full snapshot). */
  private def applyPatchOps(state: State, patch: M2ServerFrame.Patch, countAck: Boolean): State =
    patch.operations.foldLeft(state) { (acc, op) =>
      op match
        case M2PatchOp.Upsert(node) =>
          val existing = acc.node(node.id)
          val seen = node.conversation.flatMap(acc.maxClaimRev.get)
          // Non-regression: a stale observation updates the max but NEVER
          // writes a stale badge over the current one.
          val claim = node.claim match
            case None => existing.flatMap(_.claim) // never regress to "no badge"
            case Some(badge) =>
              seen match
                case Some(seenRev) if Counter.compare(seenRev, badge.claimRev) > 0 =>
                  existing.flatMap(_.claim)
                case _ => Some(badge)
          val merged = node.copy(claim = claim)
          val maxRev = (node.claim, node.conversation) match
            case (Some(badge), Some(cid)) =>
              seen match
                case Some(seenRev) if Counter.compare(seenRev, badge.claimRev) >= 0 => acc.maxClaimRev
                case _ => acc.maxClaimRev.updated(cid, badge.claimRev)
            case _ => acc.maxClaimRev
          // A ROOT that newly arrived via THIS in-window Upsert (depth 0, not
          // previously retained) is an in-window new-root hint. Disjoint from
          // offscreenRoots (the server probe excludes in-window roots); ADDITIONS
          // only — a delete never inflates, a re-Upsert of a retained root is not
          // new. The browser filters by viewport (above visible + scrolled).
          val isNewRoot = existing.isEmpty && node.depth == 0
          place(
            acc.copy(
              maxClaimRev = maxRev,
              inWindowNewRoots =
                if isNewRoot then acc.inWindowNewRoots + node.id
                else acc.inWindowNewRoots),
            List(merged), trackGeneration = false)
        case M2PatchOp.Remove(nodeId) =>
          acc.copy(rows = acc.rows.filterNot(_.id == nodeId))
        case M2PatchOp.Claim(nodeId, owner, rev) =>
          acc.node(nodeId) match
            case None => acc
            case Some(node) =>
              val seen = node.conversation.flatMap(acc.maxClaimRev.get)
              val regresses = seen.exists(s => Counter.compare(s, rev) > 0)
              if regresses then acc // stale: no badge write, no max change
              else
                val badge = Some(ClaimBadge(owner match
                  case ClaimOwner.Unset => None
                  case ClaimOwner.Owned(actor) => Some(actor), rev))
                val maxRev = (node.conversation, seen) match
                  case (Some(cid), Some(seenRev)) if Counter.compare(seenRev, rev) >= 0 => acc.maxClaimRev
                  case (Some(cid), _) => acc.maxClaimRev.updated(cid, rev)
                  case (None, _) => acc.maxClaimRev
                val rows = acc.rows.map { r =>
                  if r.id == nodeId then r.copy(claim = badge) else r
                }
                acc.copy(rows = rows, maxClaimRev = maxRev)
        case M2PatchOp.Reorder(nodeId, parent, before, severity) =>
          acc.rows.find(_.id == nodeId) match
            case None => acc
            case Some(node) =>
              val updated = node.copy(parent = parent.orElse(node.parent), severity = severity)
              val without = acc.rows.filterNot(_.id == nodeId)
              // KEYED BY ID: insert immediately before the record whose ID
              // equals `before` (the server's M2Diff emits the FOLLOWING row's
              // id in the NEW DFS order). The previous `without.indexOf(b)`
              // compared a String against M2NodeRecord records (always -1) and
              // appended LAST — wrong for displaced rows and reversed siblings.
              val rows = before.flatMap(b => Some(without.indexWhere(_.id == b))) match
                case Some(idx) if idx >= 0 => (without.take(idx) :+ updated) ++ without.drop(idx)
                case _ => without :+ updated
              acc.copy(rows = rows)
        case M2PatchOp.Fold(nodeId, folded) =>
          acc.copy(rows = acc.rows.map { r =>
            if r.id == nodeId then r.copy(folded = folded) else r
          })
        case M2PatchOp.Summary(nodeId, runs, activity) =>
          acc.copy(rows = acc.rows.map { r =>
            if r.id == nodeId then
              r.copy(aggregateRuns = Some(runs), aggregateActivity = Some(activity))
            else r
          })
        case M2PatchOp.NewRoots(count) =>
          acc.copy(offscreenRoots = acc.offscreenRoots + count)
    }

  /** Place snapshot-part nodes and track geometry ids: a GEOMETRY-band record
   *  joins `genGeometryIds` (the labels band must overlay those ids at the
   *  same slot within the same generation); labels/overscan records do not. */
  private def placeWithGeometryTracking(state: State, nodes: List[M2NodeRecord], band: BandKind): State =
    val placed = place(state, nodes, trackGeneration = true)
    if band == BandKind.Geometry then
      placed.copy(genGeometryIds = placed.genGeometryIds ++ nodes.map(_.id))
    else placed

  /** Place nodes into the row list by `slot` with SORTED INSERTION (insert
   *  before the first record with a LARGER slot) so the list stays in server
   *  DFS (slot) order — the labels overlaying a geometry row and overscan
   *  surrounding both edges all keep it sorted (a min-slot append would NOT).
   *  NO clamping: snapshot slots are validated by `validatePart` before
   *  placement; patch upserts place by the codec-validated slot. A None claim
   *  (geometry strips claims) or a STALE observation never overwrites the
   *  retained latest badge — matching the Upsert op handler. `trackGeneration`
   *  records the placed ids for the ready-time replacement (snapshot parts). */
  private def place(state: State, nodes: List[M2NodeRecord], trackGeneration: Boolean): State =
    nodes.foldLeft(state) { (acc, node) =>
      val slot = node.slot
      val without = acc.rows.filterNot(_.id == node.id)
      // Insert BEFORE the first record with slot >= this one: the list stays
      // in non-decreasing slot order, and a freshly upserted row lands ahead
      // of any existing row sharing its slot (a DFS move to an occupied slot).
      val afterIdx = without.indexWhere(_.slot >= slot)
      val idx = if afterIdx < 0 then without.length else afterIdx
      // Non-regressing claim: keep the retained latest badge on None/stale.
      val existing = acc.node(node.id)
      val seen = node.conversation.flatMap(acc.maxClaimRev.get)
      val claim = node.claim match
        case None => existing.flatMap(_.claim)
        case Some(badge) =>
          seen match
            case Some(seenRev) if Counter.compare(seenRev, badge.claimRev) > 0 =>
              existing.flatMap(_.claim)
            case _ => Some(badge)
      val merged = node.copy(claim = claim)
      val rows = (without.take(idx) :+ merged) ++ without.drop(idx)
      val genPlacedIds =
        if trackGeneration then acc.genPlacedIds + node.id else acc.genPlacedIds
      val maxRev = (node.claim, node.conversation) match
        case (Some(badge), Some(cid)) =>
          acc.maxClaimRev.get(cid) match
            case Some(seenRev) if Counter.compare(seenRev, badge.claimRev) >= 0 => acc.maxClaimRev
            case _ => acc.maxClaimRev.updated(cid, badge.claimRev)
        case _ => acc.maxClaimRev
      acc.copy(rows = rows, maxClaimRev = maxRev, genPlacedIds = genPlacedIds)
    }

  // ------------------------------------------------------------------ queries / consumption

  def resnapshotReason(state: State): Option[String] = state.resnapshotNeeded

  def clearResnapshot(state: State): State = state.copy(resnapshotNeeded = None)

  /** Consume the anchor-lost announcement (exactly once). */
  def takeAnchorLost(state: State): (State, Option[(String, Option[String])]) =
    (state.copy(lastAnchorLost = None), state.lastAnchorLost)

  /** Window-slot ACK: pop the OLDEST pending per-frame ACK (through, exact
   *  UTF-8 bytes). Callers drain until None so each consumed frame is ACKed
   *  ONE BY ONE — the server's strict-FIFO exact-byte ledger releases credit
   *  per entry (a summed total matches nothing). */
  def takeWindowAck(state: State): (State, Option[(Counter, Int)]) =
    state.pendingWindowAcks match
      case Nil => (state, None)
      case (through, bytes) :: rest =>
        (state.copy(pendingWindowAcks = rest), Some((through, bytes)))

  /** History-slot ACK: through is always "0" (contract §3). Pop the oldest
   *  pending history ACK; returns (subId, generation, through, bytes). */
  def takeHistoryAck(state: State): (State, Option[(String, Counter, Counter, Int)]) =
    state.pendingHistoryAcks match
      case Nil => (state, None)
      case (subId, gen, bytes) :: rest =>
        (state.copy(pendingHistoryAcks = rest), Some((subId, gen, Zero, bytes)))

  /** Consume the offscreen new-root count (indicator driver). */
  def takeOffscreenRoots(state: State): (State, Int) =
    (state.copy(offscreenRoots = 0), state.offscreenRoots)

  /** Consume the in-window newly-arrived root IDs (indicator driver for roots
   *  that arrived via Upsert INSIDE the retained window). Disjoint from
   *  [[takeOffscreenRoots]]: the server's NewRoots probe counts only roots
   *  outside the extended page (`newRootIds -- freshWindowIds`), so in-window
   *  arrivals surface here and never double-count. The browser owns the
   *  viewport decision (count only when above the visible range AND scrolled;
   *  never at the top). Additions only — a Remove never inflates this set. */
  def takeInWindowNewRoots(state: State): (State, Set[String]) =
    (state.copy(inWindowNewRoots = Set.empty), state.inWindowNewRoots)

  /** Rendered rows for the current stage: aggregate shows ROOTS ONLY (no
   *  claim, no label); compact/full show every row in server DFS order. */
  def renderedRows(state: State): List[M2NodeRecord] =
    if state.stage.contains(darkforest.screen.m2.ZoomStage.Aggregate) then
      state.rows.filter(_.depth == 0)
    else state.rows

  def historyPage(state: State, nodeId: String): Option[HistoryPage] = state.historyPages.get(nodeId)

  def resolveOutcome(state: State, commandId: String): Option[ResolveOutcome] = state.resolves.get(commandId)