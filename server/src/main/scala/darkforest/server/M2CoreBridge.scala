package darkforest.server

import darkforest.core.{ActorId, ForestId, ForestReadStore, JournalEntry, RoutingStamp, RoutingUpdate, RoutingWatch, WindowNode, WindowPage, WindowRequest}

/**
 * The ONE seam between the server's M2 projection code and the core additions the
 * coordinator directed C to build against even though A had not landed them at authoring
 * time (docs/milestones/m2.md integration round; `tools/engine/m2-reads.md`):
 *
 *  1. `WindowNode.conversationId: ConversationId` — every window row carries its owning
 *     conversation, so roots map 1:1 to the canonical conversation (`n-oak-a` ↔
 *     `conv-oak-target`) and the server "sends the canonical conversation for roots"
 *     (browser/m2-contract.md §1).
 *  2. `WindowPage.topRoot: Option[NodeId]` — the newest authorized root INCLUDING on deep
 *     windows, used for offscreen new-root detection (M2PatchOp.NewRoots).
 *  3. `ForestReadStore.covers(forestId, afterHead, throughHead): Boolean` — verifies every
 *     journal `commit_head` in `(afterHead, throughHead]` is present, so a projection can
 *     detect journal pruning / gap BEFORE trusting a fresh head (plan §4 "close the
 *     snapshot race"; empty coverage after pruning also fails this check).
 *  4. `ForestReadStore.journalRange(forestId, afterHead, throughHead): Option[List[JournalEntry]]`
 *     (A's addition, slot m2-A-invalidation-1212) — the SHARED, head-bounded, immutable proof
 *     for conservative candidate routing (M2Invalidation). `Some(rows)` = a positive proof of the
 *     EXACT ordered one-row-per-committed-head slice over `(afterHead, throughHead]`; `None`
 *     (store default today; gap / pruned / oversize / foreign) = UNKNOWN ⇒ the caller must
 *     REFRESH. The WATCHER queries it ONCE per advancing head; the proof rides the signal and is
 *     shared across every socket (no per-socket journal query).
 *  5. `ForestReadStore.routingUpdate(forestId, previousHead, suffixHeads): Option[RoutingUpdate]`
 *     (A's addition, post-QUICK2 latency fix) — ONE ATOMIC routing update: a SINGLE consistent
 *     snapshot of `(head, coverage, stamp)` PLUS the bounded validated suffix proof for
 *     `(max(0, head - suffixHeads), head]` WHEN the head ADVANCES over `previousHead` (else
 *     `proof = None`). PgStore overrides with ONE SQL; the default is `None` (unsupported) so the
 *     watcher retains its legacy bracket path. Replaces the watcher's former THREE separate store
 *     calls (sample + journalRange proof + bracket sample) per advancing head.
 *  6. `ForestReadStore.windowWithCoverage(actor, forestId, request, afterHead): WindowPage` +
 *     `WindowPage.coverageProof: Option[WindowCoverage]` + top-level
 *     `WindowCoverage(forestId, afterHead, throughHead, covered)` (A's addition, post-QUICK2
 *     iteration 2) — the LIVE-refresh combined read: PgStore pays the EXACT per-cursor covers
 *     check for `(afterHead, page.head]` INSIDE the identical repeatable-read page snapshot and
 *     rides it on the page (`coverageProof`; NEVER a wire field). Default store = plain `window`
 *     (`coverageProof = None`) ⇒ the caller pays the authoritative separate covers read. Used for
 *     LIVE refresh ONLY (incl. forced); baseline/probes keep the plain window read.
 *  7. `darkforest.core.RoutingWatch` + `ForestReadStore.openRoutingWatch(forestId)` (A's
 *     storage-side addition) — ONE lightweight forest-bound handle per M2Runtime, acquired AFTER
 *     the bounded pool and BEFORE the watcher fibers. ONLY the sampler's `routingUpdate` +
 *     `awaitJournalChange` route THROUGH it: PgStore lazily owns ONE serialized dedicated
 *     fresh-autocommit LISTEN conn (a NOTIFY wake plus bounded poll), so a watcher wait and an
 *     atomic update REUSE one connection instead of REOPENING per call (the quick3 per-wait /
 *     per-update churn). The default handle is a forwarding wrapper over the SAME store's existing
 *     virtual methods (legacy/test overrides unchanged) with a no-op close. EVERY other read
 *     (sampleNow, the legacy bracket sample/journalRange, covers, window/windowWithCoverage)
 *     stays DIRECTLY on the store — unchanged.
 *
 * Keeping the calls in one file means the eventual integration fix (or a signature
 * adjustment) is a single-file change, and the compile risk is isolated and reportable.
 * If any of them is absent when the build slot runs, ONLY this file fails to compile.
 */
object M2CoreBridge:

  /** Owning conversation id of a window row (A's promised `WindowNode.conversationId`). */
  def conversationOf(node: WindowNode): String = node.conversationId.value

  /** Newest authorized root of a page, including on deep windows (A's promised `topRoot`). */
  def topRootOf(page: WindowPage): Option[String] = page.topRoot.map(_.value)

  /**
   * Journal coverage check for `(afterHead, throughHead]`. False (or an empty coverage
   * after pruning) means the journal no longer covers the projection's cursor ⇒ the
   * server must send `m2.reset` with reason `journalGap` and resnapshot (never partial).
   */
  def covers(store: ForestReadStore, forestId: ForestId, afterHead: Long, throughHead: Long): Boolean =
    store.covers(forestId, afterHead, throughHead)

  /**
   * The shared bounded journal-range PROOF for `(afterHead, throughHead]` (A's `journalRange`).
   * `Some(rows)` is a positive, immutable, head-bounded proof (empty range ⇒ `Some(Nil)`);
   * `None` is UNKNOWN (gap / pruned / legacy row / oversize / foreign) ⇒ conservative REFRESH.
   * Watcher-only: queried once per advancing head, carried on the signal, shared across sockets.
   */
  def journalRange(
      store: ForestReadStore,
      forestId: ForestId,
      afterHead: Long,
      throughHead: Long,
  ): Option[List[JournalEntry]] =
    store.journalRange(forestId, afterHead, throughHead)

  /**
   * The shared watcher's ONE-STEP sample (A/C/D FIXED safety API): `(head, coverage, stamp)`
   * from a SINGLE `store.routingSample` call — head/coverage/stamp are consistent BY CONSTRUCTION
   * (Pg overrides it with ONE atomic SQL). `stamp` is the OPTIONAL [[RoutingStamp]]
   * `(viewEpoch, claimWrites)`; `None` (store default) disables the stamp axis (no skip).
   * Routed through this seam so the core dependency stays isolated and single-file.
   */
  def routingSample(store: ForestReadStore, forestId: ForestId): (Long, Long, Option[RoutingStamp]) =
    store.routingSample(forestId)

  /**
   * The watcher's ONE atomic routing update (A's `routingUpdate`, post-QUICK2 latency fix):
   * head/coverage/stamp AND the bounded validated suffix proof (when the head ADVANCES over
   * `previousHead`) from a SINGLE consistent store read. `None` (store default) = unsupported
   * ⇒ the watcher retains its legacy bracket path. Routed through this seam so the core
   * dependency stays isolated and single-file.
   */
  def routingUpdate(
      store: ForestReadStore,
      forestId: ForestId,
      previousHead: Long,
      suffixHeads: Int,
  ): Option[RoutingUpdate] =
    store.routingUpdate(forestId, previousHead, suffixHeads)

  /**
   * The sampler's ONE atomic routing update THROUGH the per-runtime [[RoutingWatch]] handle
   * (A's storage addition; distinct 3-arg overload of the store-based seam above). PgStore backs
   * it with ONE serialized dedicated fresh-autocommit LISTEN connection, so an advancing head
   * REUSES that connection instead of REOPENING per update (the quick3 churn fix); the default
   * store's handle forwards over `ForestReadStore.routingUpdate` (legacy/test overrides
   * unchanged). `None` (unsupported) => the watcher retains its legacy bracket path. Routed
   * through this seam so the core dependency stays isolated and single-file.
   */
  def routingUpdate(watch: RoutingWatch, previousHead: Long, suffixHeads: Int): Option[RoutingUpdate] =
    watch.routingUpdate(previousHead, suffixHeads)

  /**
   * The sampler's journal-change await THROUGH the per-runtime [[RoutingWatch]] handle. PgStore
   * backs it with the SAME serialized dedicated LISTEN connection (a NOTIFY wake plus bounded
   * poll) so a watcher wait REUSES the connection instead of REOPENING per wait; the default
   * store's handle forwards over `ForestReadStore.awaitJournalChange`. The wake is a HINT ONLY:
   * readers re-read head/coverage in a fresh consistent snapshot before trusting anything. Routed
   * through this seam so the core dependency stays isolated and single-file.
   */
  def awaitJournalChange(watch: RoutingWatch, atLeastSeq: Long, timeoutMillis: Long): Boolean =
    watch.awaitJournalChange(atLeastSeq, timeoutMillis)

  /**
   * The LIVE-refresh combined window read (A's `windowWithCoverage`, post-QUICK2 iteration 2):
   * the window page PLUS the EXACT per-cursor coverage proof for `(afterHead, page.head]`, which
   * PgStore pays INSIDE the identical repeatable-read page snapshot (one consistent read; the
   * proof rides `WindowPage.coverageProof`, NEVER the wire). Default store = plain `window`
   * (`coverageProof = None`) ⇒ the caller pays the authoritative separate covers read. Routed
   * through this seam so the core dependency stays isolated and single-file.
   */
  def windowWithCoverage(
      store: ForestReadStore,
      actor: ActorId,
      forestId: ForestId,
      request: WindowRequest,
      afterHead: Long,
  ): WindowPage =
    store.windowWithCoverage(actor, forestId, request, afterHead)