package darkforest.browser

import darkforest.screen.m2.{WindowSpec, ZoomStage}
import darkforest.screen.m4.M4Filters
import darkforest.wire.*
import darkforest.wire.m2.M2Projection
import scala.scalajs.js

/**
 * The typed M2 subscription family controller (browser/m2-contract.md,
 * AMENDED).
 *
 * Rides the SAME socket as M1 (one stream per tab): `ProtocolClient` remains
 * the only socket owner and routes `m2.*` frames here by type prefix. The
 * controller owns TWO subscription slots, each with its own subId and
 * generation:
 *  - the ONE active window subscription (watch / resubscribe after gap,
 *    stale base or reset; stage changes REPLACE via an advanced generation —
 *    there is no same-generation stage frame);
 *  - the independent history subscription (separate subId AND generation;
 *    re-watched on reconnect/gap; pages ACK with through="0").
 *
 * Activation: progressive mode starts only when the server sends
 * `m2.supported` after `welcome` — and the server sends it ONLY for clients
 * whose M1 `hello` clientId carries the `m2:` prefix. Without it the client
 * stays on the exact M1 flow and this controller never sends anything.
 *
 * All pure state transitions live in [[M2Projection]] (tested on both
 * platforms); this class is the thin socket-side driver. Mutations stay on
 * the M1 family: this controller never sends a mutation and never retries one.
 */
final class M2Stream(
    send: M2ClientFrame => Unit,
    onActivated: M2Stream.Support => Unit,
    onProjection: M2Projection.State => Unit,
    onResubscribe: M2Projection.State => Unit,
    onAnchorLost: (String, Option[String]) => Unit,
    onPurged: () => Unit,
    onNewRoots: Int => Unit,
    // In-window newly-arrived root IDS (Upsert-derived; DISJOINT from the
    // server's offscreen NewRoots count, whose probe excludes in-window
    // roots). The app owns the viewport decision (above visible + scrolled).
    onInWindowNewRoots: Set[String] => Unit = _ => (),
    // M4-B4 (wire/m4-contract.md §8.1, server/m4-reads.md §2): the provider of
    // the CURRENT view-filter state carried on EVERY window watch. In M4 the
    // app supplies `Some(M4Filters.State)` ALWAYS (presence — even a default
    // State — is the server's run-info enrichment trigger); the server applies
    // the server-wide authorized filter membership and returns context
    // ancestors as REAL rows, so the client never re-filters. Default `None`
    // keeps the frozen no-view behavior for any non-M4 consumer.
    viewProvider: () => Option[M4Filters.State] = () => None,
    // Generations CONTINUE across HMR remounts (UiState-persisted): a fresh
    // mount's first window is a NEW generation, never a reuse — the window
    // generation probe is monotonic for the whole tab, and a stale frame from
    // a previous mount can never be confused with a current one.
    initialWindowGeneration: Counter = Counter.of("0").get,
    initialHistoryGeneration: Counter = Counter.of("0").get,
):
  import M2Stream.*

  private var projection: M2Projection.State = M2Projection.State()
  private var support: Option[Support] = None
  private var disposed = false

  // Window slot: one subId per session, generations advance per watch.
  private val windowSubId: String = newSubscriptionId("win")
  private var windowGeneration: Counter = initialWindowGeneration
  private var windowSpec: Option[WindowRequest] = None

  // History slot: independent subId AND generation.
  private val historySubId: String = newSubscriptionId("hist")
  private var historyGeneration: Counter = initialHistoryGeneration
  /** This mount opened the history slot yet? (a remount with a persisted
   *  generation must OPEN it again at a CONTINUED advanced generation). */
  private var historyOpened: Boolean = false
  private var historyRequest: Option[(String, Option[String], Int)] = None

  def isActive: Boolean = support.isDefined
  def state: M2Projection.State = projection
  /** The ONE active window subscription id (data-subscription probe). */
  def windowSubscriptionId: String = windowSubId
  /** Current generations (UiState persistence across remounts). */
  def currentWindowGeneration: String = windowGeneration.raw
  def currentHistoryGeneration: String = historyGeneration.raw

  /** Server capabilities (m2.supported); activates progressive mode.
   *  Only the FIRST supported frame of the session activates; a reconnect
   *  re-sends it but the app re-subscribes via [[reconnected]]. */
  private def handleSupported(stages: List[ZoomStage], maxRows: Int, historyLimit: Int, budgetBytes: Int): Unit =
    if !disposed && support.isEmpty then
      support = Some(Support(stages.toSet, maxRows, historyLimit, budgetBytes))
      onActivated(support.get)

  /** Handle one decoded M2 server frame; `wireBytes` is its actual UTF-8
   *  length (ACK accounting). */
  def handleFrame(frame: M2ServerFrame, wireBytes: Int): Unit =
    if !disposed then
      frame match
        case s: M2ServerFrame.Supported =>
          handleSupported(s.stages, s.maxRows, s.historyLimit, s.budgetBytes)
        case other =>
          if support.isDefined then applyServerFrame(other, wireBytes)

  private def applyServerFrame(frame: M2ServerFrame, wireBytes: Int): Unit =
    // Whether an access-revoked reset targets a CURRENT slot is decided by
    // the PRE-apply state: a stale-generation or foreign-subId revocation is
    // discarded by the projection and must NOT purge anything (stale frames
    // never mutate state or cause an unintended reload/close).
    val revocationCurrent = frame match
      case M2ServerFrame.Reset(subId, generation, M2ResetReason.AccessRevoked) =>
        projection.window.contains((subId, generation)) ||
          projection.history.contains((subId, generation))
      case _ => false
    projection = M2Projection.apply(projection, frame, wireBytes)
    // Anchor loss is announced exactly once (contract §4).
    val (afterLoss, lost) = M2Projection.takeAnchorLost(projection)
    projection = afterLoss
    lost.foreach { case (anchor, neighbor) => onAnchorLost(anchor, neighbor) }
    // Offscreen new top-level items: the actual count from the server's
    // NewRoots signal drives the indicator (NOT a local root-count diff).
    val (afterRoots, newRoots) = M2Projection.takeOffscreenRoots(projection)
    projection = afterRoots
    if newRoots > 0 then onNewRoots(newRoots)
    // In-window newly-arrived roots (Upsert-derived): DISJOINT from the
    // server's offscreen count (its high-water probe excludes in-window
    // roots via `newRootIds -- freshWindowIds`). Passed as ids; the app
    // decides "above visible range + scrolled" (viewport is browser-side)
    // and NEVER counts at the top. Additions only — a Remove never inflates.
    val (afterInWin, inWinRoots) = M2Projection.takeInWindowNewRoots(projection)
    projection = afterInWin
    if inWinRoots.nonEmpty then onInWindowNewRoots(inWinRoots)
    // Reset with revoked access purges EVERYTHING (window + history slots and
    // the app's model cache) and closes the region — but ONLY when the reset
    // targets a current slot (see revocationCurrent above).
    if revocationCurrent then
      // Revocation purges EVERYTHING (contract §4): reset the projection to a
      // clean slate (both slots) so a later reauthorization re-subscribes
      // from scratch. Generations are NOT reset (monotonic for the tab).
      // Shared helper with the scope-shrink re-Welcome purge (purgeRescope);
      // it ALSO clears the retained window/history specs so nothing stale
      // re-fires after the purge.
      purgeLocalSlots()
      return // the region is closed; nothing else applies to this frame
    // Gap / stale base / unexpected frame: resubscribe the affected slot at a
    // fresh generation. Newer/foreign generations were already discarded by
    // the projection before touching state.
    if M2Projection.resnapshotReason(projection).isDefined then
      projection = M2Projection.clearResnapshot(projection)
      resubscribeWindow()
    else if projection.historyResubscribe then
      // History-side reset: purge happened in the projection; re-request the
      // current page from the top at a fresh advanced generation
      // (requestHistory advances the generation per request).
      historyRequest.foreach { case (nodeId, _, limit) =>
        requestHistory(nodeId, None, limit)
      }
    else
      // ACK consumed frames PER FRAME: drain the FIFO of pending per-frame
      // ACKs. Each consumed opened/chunk/patch was credited its OWN exact
      // UTF-8 bytes; a ready that replays a queued chain credits SEVERAL at
      // once, so drain until empty. The server's strict-FIFO exact-byte
      // ledger releases credit per entry — a summed cross-frame ACK would
      // match nothing. History pages ACK with through="0" on the history slot.
      var winDrain = true
      while winDrain do
        val (afterWinAck, winAck) = M2Projection.takeWindowAck(projection)
        projection = afterWinAck
        winAck.foreach { case (through, bytes) =>
          send(M2ClientFrame.Applied(windowSubId, windowGeneration, through, bytes))
        }
        winDrain = winAck.isDefined
      var histDrain = true
      while histDrain do
        val (afterHistAck, histAck) = M2Projection.takeHistoryAck(projection)
        projection = afterHistAck
        histAck.foreach { case (subId, gen, through, bytes) =>
          send(M2ClientFrame.Applied(subId, gen, through, bytes))
        }
        histDrain = histAck.isDefined
      onProjection(projection)

  /** Request (or re-request) the window at a FRESH generation. Coalescing is
   *  the caller's job: the app only calls this near band boundaries, on
   *  settled stage changes or on cluster zoom. Stage changes REPLACE the
   *  window this way — never a same-generation stage frame. */
  def watchWindow(
      anchor: Option[String], before: Int, after: Int, depth: Int,
      stage: ZoomStage, folds: List[String],
  ): Unit =
    if !disposed then
      val validated = M2WindowRequest.validate(anchor, before, after, depth, "workspace-v1", stage, folds)
      validated.foreach { _ =>
        windowSpec = Some(WindowRequest(anchor, before, after, depth, stage, folds))
        windowGeneration = Counter.next(windowGeneration)
        projection = M2Projection.beginWindow(projection, windowSubId, windowGeneration)
        // M4-B4: EVERY watch (first, debounced filter change, reset,
        // reconnect, zoom, fold, resubscribe) carries the CURRENT view state
        // at a FRESH advanced generation — the server re-reads with the exact
        // request (singleflight carries the view in the read identity).
        send(M2ClientFrame.Watch(windowSubId, windowGeneration, anchor, before, after,
          depth, "workspace-v1", stage, folds, viewProvider()))
        onProjection(projection)
      }

  /** Resubscribe the window after a gap/stale base/reset/reconnect: same
   *  request, advanced generation (retained rows survive until the
   *  replacement geometry arrives — no blank seam). */
  def resubscribeWindow(): Unit =
    windowSpec.foreach { spec =>
      watchWindow(spec.anchor, spec.before, spec.after, spec.depth, spec.stage, spec.folds)
      onResubscribe(projection)
    }

  /** Reconnect: re-watch BOTH slots at fresh generations (the old
   *  generations are cancelled; frames from them are discarded). The history
   *  slot re-requests the current page — requestHistory advances the
   *  generation per request, so a single call re-opens it correctly. */
  def reconnected(): Unit =
    if support.isDefined then
      resubscribeWindow()
      historyRequest.foreach { case (nodeId, cursor, limit) =>
        requestHistory(nodeId, cursor, limit)
      }

  /** Independently page selected-history on the history slot. EVERY request —
   *  a same-node page forward AND a new selection — rides a FRESH advanced
   *  generation: the server replaces its slot for newer-or-equal generations
   *  and releases the old credit, and a late page from the previous request
   *  can never be confused with the new one (exact-generation discard). The
   *  projection-side re-begin purges the previous pages — safe: the app's
   *  model accumulates the pages (bounded), and the next cursor is re-
   *  established when the new page lands. */
  def requestHistory(nodeId: String, cursor: Option[String], limit: Int): Unit =
    if !disposed && support.isDefined then
      historyRequest = Some((nodeId, cursor, limit))
      if !historyOpened then
        historyOpened = true
        historyGeneration =
          if initialHistoryGeneration.raw == "0" then Counter.of("0").get
          else initialHistoryGeneration
      // Advance per request (the first request lands on generation 1 from a
      // cold start; a remount CONTINUES the persisted generation).
      historyGeneration = Counter.next(historyGeneration)
      projection = M2Projection.beginHistory(projection, historySubId, historyGeneration)
      // M4-B4 (server/m4-reads.md §3): the browser is the negotiated M4
      // client — EVERY selected-history request (independent selection,
      // replacement AND paging) is RICH, so approved diagnostic rows carry
      // the opaque `eventSeq` bridge. A non-gated store degrades to the plain
      // page by default; the flag is never a grant.
      send(M2ClientFrame.History(historySubId, historyGeneration, nodeId, cursor, limit,
        rich = true))

  /** Resolve a node (possibly a child run) to its canonical conversation and
   *  the observed claim revision at resolve time. */
  def resolve(nodeId: String, commandId: String): Unit =
    if !disposed && support.isDefined then send(M2ClientFrame.Resolve(commandId, nodeId))

  /** Explicitly end both subscription slots (tab teardown / mode switch). */
  def unwatch(): Unit =
    if support.isDefined then
      if windowGeneration.raw != "0" then
        send(M2ClientFrame.Unwatch(windowSubId, windowGeneration))
      if historyOpened && historyGeneration.raw != "0" then
        send(M2ClientFrame.Unwatch(historySubId, historyGeneration))
    projection = M2Projection.State()
    windowSpec = None
    historyRequest = None
    historyOpened = false
    // NOTE: the generation counters are NOT reset here — UiState persists
    // them across remounts (read by ForestApp.dispose BEFORE this runs).

  /** Local hard purge shared by the AccessRevoked reset path and the
   *  scope-shrunk re-Welcome ([[purgeRescope]]): clear BOTH slots, the retained
   *  window/history specs (stale pins) and support, then notify the app via
   *  [[onPurged]]. Sends NO wire frames and does NOT reset the generation
   *  counters (monotonic for the tab; stale-generation frames are discarded by
   *  the revocationCurrent guard). */
  private def purgeLocalSlots(): Unit =
    projection = M2Projection.State()
    windowSpec = None
    historyRequest = None
    historyOpened = false
    support = None
    onPurged()

  /** AUTHORIZED scope shrink on a genuine reconnect Welcome (previous Read
   *  grant lost, an authorized workspace dropped, or actor changed — while M2
   *  is active): hard-purge BOTH slots, the stale window/history specs and
   *  support BEFORE reauthorization, reusing the AccessRevoked purge
   *  ([[purgeLocalSlots]]). The server re-emits Supported right after Welcome
   *  (WsSession.scala:546), so `support = None` lets the fresh Supported
   *  re-activate into an authorized-empty state with NO stale-pin rewatch.
   *  Generations are preserved (continuity); no stale request goes out. */
  def purgeRescope(): Unit =
    if !disposed then purgeLocalSlots()

  def dispose(): Unit =
    unwatch()
    disposed = true

object M2Stream:
  final case class Support(
      stages: Set[ZoomStage],
      maxRows: Int,
      historyLimit: Int,
      budgetBytes: Int,
  )

  /** The retained window request shape (re-sent on resubscribe/reconnect). */
  final case class WindowRequest(
      anchor: Option[String],
      before: Int,
      after: Int,
      depth: Int,
      stage: ZoomStage,
      folds: List[String],
  )

  /** One subscription id per stream session per slot; generations advance
   *  within it (a newer generation cancels superseded work). */
  def newSubscriptionId(slot: String): String =
    slot + "-" + js.Dynamic.global.crypto.randomUUID().toString