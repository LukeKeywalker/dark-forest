package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.nodes.{ChildNode, RootNode}
import darkforest.screen.m2.{Camera, ForestLayout, ZoomStage}
import darkforest.screen.m4.{M4Filters, M4Screen, Palette}
import darkforest.screen.m4.{M4Selection => M4Pure}
import darkforest.core.{ManageAction, ManageOutcome, MyClaimState, RunInfo}
import darkforest.screen.{InspectorPane, Screen, ScreenExtensions, ToolbarControl}
import darkforest.wire.*
import darkforest.wire.m3.M3Session
import darkforest.wire.m2.M2Projection
import org.scalajs.dom
import scala.scalajs.js
import scala.scalajs.js.timers.{clearTimeout, setTimeout, SetTimeoutHandle}

/**
 * The M1 forest screen in Laminar (rewrite plan §2).
 *
 * - The server-selected layout name (welcome.layoutVersion) resolves through the
 *   closed `darkforest.screen` DSL; every control/layer/pane is rendered by an
 *   exhaustive match, so a new DSL case fails the build instead of being ignored.
 * - One immutable projection (Model.State) published through a single Var; patches
 *   never take focus and never silently replace a selection's observed revision.
 * - Rows are keyed by node id in the model; the WebGL canvas stays mounted;
 *   camera/selection pins, drafts and pending command ids stay separate from
 *   server data.
 * - Selectors follow browser/contract.md §7 exactly.
 * - The explicit action is labelled "Claim in DarkForest": DarkForest enforces its
 *   own mutations only, with no direct-Canvas guarantee (M0 assumption).
 *
 * Laminar 17.1.0 APIs used: htmlAttr/ariaAttr factories (no data-* bindings),
 * idAttr, role, hidden, tabIndex, title, disabled, cls, children/child receivers,
 * canvasTag, onMountCallback, onInput.mapToValue, render/RootNode.unmount.
 */
final class ForestApp(
    container: dom.html.Div,
    connection: ProtocolClient,
    initial: Model.State,
):
  private val model = Var(initial)
  private var commandCounter = 0L
  private var scene: Option[CardScene] = None
  private var animationFrame: Int = -1
  private var drawScheduled = false
  private var rootNode: Option[RootNode] = None
  private var savedSelection: Option[(String, Option[Counter])] = None
  private var restored = false

  // ------------------------------------------------------------------ M2 progressive state
  // Additive only: every M1 field, selector and flow above is untouched. The
  // progressive family activates solely on `m2.supported` (browser/m2-contract.md §1).

  private val progressive = Var(false)
  private val m2ProjectionVar = Var(M2Projection.State())
  private val cameraVar = Var(Camera.identity)
  private val stageVar = Var(ZoomStage.Full)
  private val m2NoticeVar = Var(("", "")) // (kind, text); kind drives [data-notice]
  private val newRootCount = Var(0)
  // In-window newly-arrived root ids (Upsert-derived), buffered from M2Stream
  // and resolved against the FRESH window in onM2Projection (viewport check:
  // count only when above the visible range AND scrolled; never at the top).
  private var pendingInWindowNewRoots: Set[String] = Set.empty
  private val m2Selection = Var(Option.empty[(String, Option[Counter])])

  private var orderedRowsCache: List[NodeRecordAlias] = Nil
  private var lastRootCount = 0
  private var progressiveScene: Option[ProgressiveScene] = None
  private var cameraInput: Option[ForestCameraInput] = None
  /** M7 adaptive zoom slider ([M7-ADAPTIVE-ZOOM-20261226]): percent input,
   *  scale output via the camera's zoomToScale. The M6 discrete ladder
   *  buttons, Reset and the camera stay intact. */
  private val m7Zoom = new M7ZoomSlider(pct => cameraInput.foreach(_.zoomToScale(pct / 100.0)))
  private var progressiveRegionEl: Option[dom.html.Div] = None
  private var progressiveCanvasEl: Option[dom.html.Canvas] = None
  private var m2DrawScheduled = false
  private var m2ResolveCounter = 0L
  /** Late-resolve guard: (commandId, nodeId) pairs, oldest first. An outcome
   *  is applied ONLY while it still correlates to the current selection
   *  (contract §9.3); stale correlations are dropped. */
  private var pendingResolves: List[(String, String)] = Nil
  /** Refresh gate (contract §9.3): (nodeId, commandId) of the in-flight
   *  refresh-selection resolve that has CLOSED the Claim/Release gate. It
   *  re-opens ONLY when this EXACT command's fresh outcome commits for THIS
   *  exact selection; a response superseded by a newer refresh or by a
   *  deliberate re-selection is dropped and never re-opens it. */
  private val refreshGate = Var(Option.empty[(String, String)])
  private var m2Restored = false
  private var m1FallbackTimer: SetTimeoutHandle = null
  /** Per-view fold set (contract §6): sent with every watch, ≤64 ids. */
  private val folds = Var(List.empty[String])
  private val anchorVar = Var(Option.empty[String])
  private val retainedBytesVar = Var(0)
  private val motionVar = Var("normal")
  private var savedFolds: List[String] = Nil
  /** Watch coalescing key: (stage, GLOBAL anchor id, fold-set hash). The
   *  anchor id never gets stuck after a replacement (no local region index);
   *  the fold hash makes a fold change force a fresh watch. */
  private var lastWatchKey: Option[(String, Option[String], Int)] = None
  private var savedCamera: Option[UiState.SavedCamera] = None
  /** TRUE view locator (UiState v5): (anchorId, appWorldY) of the top visible
   *  row at save time — SEPARATE from the pinned selection. A user-selected
   *  card is NOT a viewport anchor: anchoring the first window at the
   *  selection jumped it to worldTop and flipped offscreen/onscreen presence
   *  across the remount (the 08:11:15 receipt-after-remount failure). */
  private var savedViewAnchor: Option[(String, Double)] = None
  private val m2RowCache = scala.collection.mutable.Map.empty[String, Div]
  /** Replacement-window rebase: the window generation last seen and the rows
   *  the reader was seeing BEFORE the replacement arrived (in-generation
   *  patches move this baseline; a generation change freezes it). The rebase
   *  compares the ACTUAL stable-ID position delta of the anchor (or the top
   *  visible row) between baseline and new rows — never a blind count. */
  private var lastWindowGen: Option[darkforest.wire.Counter] = None
  /** App-continuous world coordinates: the world Y that local slot 0 of the
   *  CURRENT window maps to. Rows render at `windowOriginY + slot·pitch`, so
   *  the camera's worldTop stays STABLE across window replacements (a
   *  replacement moves the ORIGIN so the reference row keeps its app world
   *  position — content stays continuous and worldTop never resets). */
  private var windowOriginY: Double = 0.0
  /** Reactive mirror of `windowOriginY` for the honest `data-window-origin-y`
   *  diagnostic probe (Fix 2). Kept in sync by `setWindowOrigin` at EVERY write
   *  site — never a stale or guessed value. */
  private val windowOriginVar = Var(0.0)
  private def setWindowOrigin(y: Double): Unit =
    windowOriginY = y
    windowOriginVar.set(y)
  /** Bounded slot metadata for picking diagnostics (Fix 2): the visible slot
   *  range, pitch and current origin, published each drawn frame. */
  private val visibleSlotsVar = Var("")
  /** Reference captured when a replacement watch is committed:
   *  (refId, refAppY). On arrival the origin is recomputed so refId keeps its
   *  app world position. `None` = top window (anchor=None ⇒ origin 0). */
  private var pendingRefApp: Option[(String, Double)] = None
  /** scrollToTop requested: the next replacement window keeps the TOP at the
   *  top (origin 0). */
  private var topPending = false
  /** Previous rendered rows: the baseline for IN-GENERATION patch continuity
   *  (Remove/Reorder can shift slots; the origin moves with the anchor's
   *  delta so the anchor keeps its app world position). */
  private var prevRows: List[NodeRecordAlias] = Nil
  /** Aggregate-cluster zoom target; consumed by the settled stage change so
   *  the follow-up watch anchors exactly at the clicked root. */
  private var pendingClusterAnchor: Option[String] = None
  /** History paging cursor cache (nodeId, cursor): EVERY history request
   *  rides a fresh advanced generation whose projection re-begin PURGES the
   *  previous pages, so "Older history" must not read the purged projection
   *  state between request and response (a rapid second click would restart
   *  from the top). The cache holds the last cursor RECEIVED for a node;
   *  it is keyed by node id (selection changes never mix cursors), cleared
   *  when the final page (no cursor) lands, and cleared on revocation. */
  private var lastHistoryCursor: Option[(String, String)] = None
  /** Resolved command ids already applied: an outcome is applied at most once
   *  (no double-apply, no stale overwrite across projections). */
  private val resolveOutcomes = scala.collection.mutable.Set.empty[String]
  /** RESTORE resolve command ids: their outcomes preserve the EXACT saved
   *  pinned revision ([[restorePin]]) — a live resolve never silently
   *  replaces it, even when the live revision increased. */
  private var restoreCommands: Set[String] = Set.empty
  private var restorePin: Option[Counter] = None
  /** Explicit-refresh resolve command ids: their outcomes advance the pin
   *  ONLY when strictly newer (never regress an older pinned revision). */
  private var refreshCommands: Set[String] = Set.empty
  private var m2AnimationFrame = -1
  /** Dirty-scene signature: setScene (buffer uploads) runs ONLY when the
   *  visible scene actually changed — a camera tick must not churn GL
   *  buffers (camera lives in uniforms; draw() runs every tick). */
  private var lastSceneSignature: Option[String] = None
  /** Bounded retained band cache (32 MiB budget, core RetainedBands):
   *  overlap reuse across windows; GL + data bytes feed the probe. */
  private var bandCache: darkforest.screen.m2.RetainedBands.Cache =
    darkforest.screen.m2.RetainedBands.empty

  // ------------------------------------------------------------------ M4 controls state (additive)
  // browser/m4-controls.md: view-private search/workspace/time/failed/
  // unclaimed filtering over the AUTHORIZED retained window (the existing
  // M2 stream is the only data source — no new protocol), pinned
  // multi-selection, the six original palettes, the indented narrow mode
  // and the accessible keyboard/marquee layer. Pure logic lives in
  // `darkforest.screen.m4`; this section owns the DOM wiring only.

  /** View-private filter state (per view, like folds; never a server
   *  precondition — the window request is unchanged by filters). */
  private val m4Filters = Var(M4Filters.State())
  private val m4PaletteVar = Var(Palette.Forest)
  private val marqueeModeVar = Var(false)
  /** Authorized workspaces from `welcome` (never invented). */
  private val workspacesVar = Var(List.empty[String])
  /** Indented narrow-screen (mobile) mode. */
  private val narrowVar = Var(false)
  /** M4 announcements (role=status kinds, browser/m4-controls.md §5). */
  private val m4NoticeVar = Var(("", ""))
  /** The FILTERED rendered rows (server order preserved): every layout
   *  computation (visible range, rebase, locator, picking geometry) reads
   *  THIS list — the unfiltered `orderedRowsCache` stays the window truth
   *  for resolve/band/restore lookups. Updated synchronously BEFORE any
   *  signal fires (the band list must never read a stale cache). */
  private var renderRowsCache: List[NodeRecordAlias] = Nil
  /** Marquee gesture modifier state (add = ctrl/meta held at begin). */
  private var marqueeAddMode = false
  /** M7: one-shot suppression of the SPURIOUS click that pointer capture
   *  generates AFTER a real marquee drag ends. Set ONLY for an actual
   *  nonempty drag (the endMarquee Some path); consumed by the immediate
   *  progressivePicking; always re-armed by a fresh pointerdown/cancel.
   *  No timer, no sticky scope. */
  private var m7MarqueeClickSuppressed = false
  /** Canvas position inside the progressive region (marquee overlay offset). */
  private var marqueeOffset: (Double, Double) = (0.0, 0.0)
  /** M4 restore guard: UiState additive keys apply at most once per mount. */
  private var m4Restored = false
  /** Touch/keyboard multi-select MODE: while ON, plain taps/Enter toggle
   *  membership (original multi-selection without a modifier key). */
  private val multiSelectModeVar = Var(false)
  /** Pending roving-focus target: the row id whose element must receive DOM
   *  focus once mounted/painted (traversal across bounds keeps focus alive
   *  across pan + refetch; the retry loop below re-checks after patches). */
  private var pendingFocusId: Option[String] = None
  private var pendingFocusAttempts = 0
  /** Retry cap for the pending-focus loop (frames): a row that never mounts
   *  (filtered out mid-traversal) drops the pending focus instead of
   *  spinning forever. */
  private val PendingFocusMaxAttempts = 30
  /** Reveal-pan bound (M4-Y2 P1): one roving reveal / retry pan never moves
   *  more than this many rows (the camera's PageDown span), so a stale focus
   *  can never teleport the camera; the pending-focus retry loop converges the
   *  remainder page by page. */
  private val RevealPanMaxRows = 8
  /** Keys owned by roving treeitem traversal (M4-Y2): handled ONLY while a
   *  treeitem is focused — stopPropagation keeps the region camera handler from
   *  also acting on them (never double-handle). Zoom keys (+/-/0) are NOT in
   *  this set: the camera keeps owning them wherever focus sits. */
  private val RovingKeys: Set[String] =
    Set("ArrowDown", "ArrowUp", "PageDown", "PageUp", "Home", "End", "ArrowRight", "ArrowLeft")
  private var m4ResizeListener: js.Function1[dom.Event, Unit] = null
  private var m4KeydownListener: js.Function1[dom.Event, Unit] = null

  /** The M4 selection controller (pure machine + marquee geometry +
   *  announcements). The PRIMARY change re-enters the EXISTING resolve/
   *  pin/history flow ([[selectM2Node]]) — multi-selection never forks the
   *  claim path. */
  private lazy val m4Sel: M4SelectionController = new M4SelectionController(
    onPrimaryChange = (nodeId, observedRev) => selectM2Node(nodeId),
    onAnnounce = (kind, text) => setM4Notice(kind, text),
  )

  /** M7 F3 hidden-selection state (filter-hidden/unavailable pins).
   *  Transient view data — NOT persisted in UiState; a remount recomputes
   *  from fresh rows. The warning renders as a VISIBLE named inline
   *  element OUTSIDE the clipped notice (m7HiddenSelectionNotice). */
  private lazy val m7Hidden = new M7SelectionController(
    onAnnounce = (kind, text) => setM4Notice(kind, text),
    // Dismiss stale TARGET-SCOPED dialogs the moment gating activates.
    onActivate = () => closeManageReview(),
  )

  /** M7 F4 claim controls (sibling-owned M7ClaimControls/M7ClaimPolicy).
   *  Facts ride the LIVE M2 row badge — never the stale model.nodes
   *  fallback. FOUR observed signals: model, projection, refresh gate and
   *  the F3 hidden state (claim-policy.md §2.1 + coordinator 4-signal). */
  private lazy val m7Claims = new M7ClaimControls(
    facts = () =>
      if progressive.now() then
        // M2: STRICTLY authorized — the LIVE row claim via the ACTUAL
        // projection API (State.rows: List[M2NodeRecord], keyed by `id`,
        // claim: Option[ClaimBadge]); never stale M1 for M2.
        // M9 lane: the SAME live row supplies the resolve/row mismatch
        // gate (M9PlantSurface.resolveMismatch) — a resolved conversation
        // that is not the row's OWN fails the actions CLOSED (never a
        // substituted cached badge or root); the explicit Refresh ladder
        // stays. Undeclared surfaces: targetMismatch stays false — the
        // frozen policy is byte-identical.
        val selNow = m2Selection.now()
        val liveRow = selNow.flatMap { case (id, _) =>
          m2ProjectionVar.now().rows.find(_.id == id)
        }
        M7ClaimPolicy.facts(
          model.now(),
          liveRow.flatMap(_.claim),
          selNow.exists { case (id, _) =>
            renderRowsCache.exists(_.id == id)
          },
          refreshGate.now().isDefined,
          m7PrimaryHidden,
          M9PlantSurface.resolveMismatch(
            m9PlantDeclared, liveRow,
            model.now().selection.flatMap(_.conversationId),
          ),
        )
      else
        // M1 fallback: the authorized legacy selection row (model.nodes —
        // wire NodeRecord carrying its claim badge) supplies claim/visible.
        val legacy = model.now().selection
          .flatMap(sel => model.now().nodes.get(sel.nodeId))
        M7ClaimPolicy.facts(
          model.now(),
          legacy.flatMap(_.claim),
          legacy.isDefined,
          refreshGate.now().isDefined,
          m7PrimaryHidden,
        ),
    factsSignal = model.signal
      .combineWith(m2ProjectionVar.signal)
      .combineWith(refreshGate.signal)
      .combineWith(m7Hidden.signal)
      .map(_ => ()),
    onClaim = () => submit(release = false),
    onRelease = () => submit(release = true),
    onRefresh = () => refreshSelection(),
    // M8 lane E: the read-once data-readonly declaration (false on every
    // frozen surface => byte-identical claim controls).
    readonly = m8Readonly,
  )

  /** M7 F3: pending Reveal target — fires at the first fresh LIVE
   *  projection that renders the pin; never before. */
  private var m7PendingReveal: Option[String] = None

  /** M7 F3/F4: the resolved PRIMARY target is gated (hidden or
   *  unavailable) — claim/release/refresh all close. LIVE primary
   *  (never a stale publish-time snapshot). */
  private def m7PrimaryHidden: Boolean =
    m7Hidden.isPrimaryHidden(m2Selection.now().map(_._1))

  /** M7 F3: immediate hidden reconcile against the CURRENT window (no
   *  projection frame needed — e.g. a deliberate re-selection or a
   *  non-promoting multi-select toggle). */
  private def m7ReconcileHiddenNow(): Unit =
    m7Hidden.reconcileConfirmed(m4Sel.now().selectedIds, renderRowsCache, Nil,
      m4Filters.now())

  /** B REAL-8: shared human labels for the CLOSED filter vocabularies
   *  (graph/inspector parity via M6GraphScene); the two wait entries are
   *  distinguished (subagent wait => "Waiting for subagent", waiting =>
   *  "Waiting"); unknown/out-of-list values pass through VERBATIM. Raw
   *  filter selectors/wire behavior unchanged. */
  private def m6OutcomeDisplay(v: String): String =
    if M4Filters.LegacyOutcomes.contains(v) then M6GraphScene.outcomeLabel(v) else v

  private def m6ActivityDisplay(v: String): String = v match
    case "subagent wait" => "Waiting for subagent"
    case other if M4Filters.LegacyActivities.contains(other) =>
      M6GraphScene.activityLabel(Some(other))
    case other => other

  /** Live filter summary ("N runs · Search: … · …"), computed from the
   *  CURRENT caches (published before every signal). M4-B4: filtering is
   *  SERVER-SIDE (the `view` rides every watch and the retained window IS the
   *  filtered result), so the count is the filtered window size and the parts
   *  describe the ACTIVE criteria — there is no client-side "of M" total. */
  private def filterSummaryNow(): String =
    val f = m4Filters.now()
    val shown = renderRowsCache.length
    val parts = scala.collection.mutable.ListBuffer.empty[String]
    parts += s"$shown runs"
    if f.search.trim.nonEmpty then parts += s"Search: ${f.search.trim}"
    if f.failedOnly then parts += "Outcome: Failed"
    if f.unclaimedOnly then parts += "Unclaimed only"
    if f.excludedWorkspaces.nonEmpty then
      parts += s"Workspace: ${f.excludedWorkspaces.toList.sorted.mkString(", ")} hidden"
    if f.excludedOutcomes.nonEmpty then
      parts += s"Outcome: ${f.excludedOutcomes.toList.sorted.map(m6OutcomeDisplay).mkString(", ")} hidden"
    if f.excludedActions.nonEmpty then
      parts += s"Activity: ${f.excludedActions.toList.sorted.map(m6ActivityDisplay).mkString(", ")} hidden"
    f.time match
      case M4Filters.TimeRange.All => ()
      case M4Filters.TimeRange.Last(d) => parts += s"Canvas start: last ${formatDuration(d)}"
      case M4Filters.TimeRange.Custom(from, to) =>
        parts += s"Canvas start: ${formatEpoch(from)} – ${formatEpoch(to)}"
    parts.mkString(" · ")

  private def formatDuration(seconds: Long): String = seconds match
    case 600L => "10 minutes"
    case 3600L => "1 hour"
    case 86400L => "1 day"
    case 604800L => "1 week"
    case other => s"$other seconds"

  private def formatEpoch(seconds: Double): String =
    val d = new js.Date(seconds * 1000.0)
    s"${d.getFullYear()}-${pad2(d.getMonth().toInt + 1)}-${pad2(d.getDate().toInt)} " +
      s"${pad2(d.getHours().toInt)}:${pad2(d.getMinutes().toInt)}"

  private def pad2(v: Int): String = if v < 10 then s"0$v" else v.toString

  /** Summary signal: fires on projection AND filter changes (the caches
   *  are fresh at both points). */
  private lazy val m4SummarySignal: Signal[String] =
    m2ProjectionVar.signal.combineWith(m4Filters.signal).map(_ => filterSummaryNow())

  /** The M4 control strip translations (built ONCE; hosted by the named
   *  [[darkforest.screen.m4.M4Screen]] extension through the SAME
   *  exhaustive `toolbarControl` match for the closed ToolbarControl cases
   *  and by the closed M4Control vocabulary for the rest). */
  private lazy val m4Controls: M4Controls = new M4Controls(
    filters = m4Filters,
    paletteVar = m4PaletteVar,
    marqueeMode = marqueeModeVar,
    multiSelectMode = multiSelectModeVar,
    workspaces = workspacesVar,
    summary = m4SummarySignal,
    onSearch = q => setSearch(q),
    onToggleWorkspace = ws => toggleWorkspaceExclusion(ws),
    onToggleOutcome = o => toggleOutcomeExclusion(o),
    onToggleAction = a => toggleActionExclusion(a),
    onFailedOnly = () => setFailedOnly(!m4Filters.now().failedOnly),
    onUnclaimedOnly = () => setUnclaimedOnly(!m4Filters.now().unclaimedOnly),
    onTimeRange = tr => setTimeRange(tr),
    onPalette = p => applyPalette(p),
    onMarqueeMode = on => setMarqueeMode(on),
    onMultiSelectMode = on => setMultiSelectMode(on),
    onClearFilters = () => clearFilters(),
    outcomeDisplay = m6OutcomeDisplay,
    activityDisplay = m6ActivityDisplay,
    // M7: failed-in-view count for the filter dialog — the LIVE window's
    // failed rows (None outside Live / in Aggregate: never a stale count).
    failedInView = m2ProjectionVar.signal.map(st =>
      if st.phase == M2Projection.Phase.Live &&
        stageVar.now() != ZoomStage.Aggregate then
        Some(orderedRowsCache.count(r => M6GraphScene.statusLabelOf(r) == "Failed"))
      else None),
  )

  /** M2 window request shape (bounded; contract §8: before+after ≤ 499). */
  private val WindowRowsBefore = 80
  private val WindowRowsAfter = 80
  /** Depth cap allowed by contract §8 is 64 (`M2Protocol.Limits.MaxDepth`).
   *  M8 lane E (E5): the DECLARED READ-ONLY surface watches the FULL depth 64
   *  (deep rows must NOT be excluded); every other surface keeps the frozen 32.
   *  A `def`, NOT a `val`: `m8Readonly` is a LATER-initialized member, so a
   *  `val` here would capture it before initialization. */
  private def WindowDepth: Int = if m8Readonly || m9PlantDeclared then 64 else 32
  private val BandRows = 40
  /** Rows within which the viewport counts as "near a window edge" (the
   *  hasMore-gated refetch trigger). */
  private val EdgeMarginRows = 10
  /** Deep-indent cap: world/DOM indent stops growing past this depth (the
   *  card width must stay on screen however deep the window runs). */
  private val MaxIndentDepth = 12
  private val HistoryPageSize = 50
  /** Bounded wait for `m2.supported` before the exact M1 flow takes over
   *  (contract §1: never waits forever). */
  private val M1FallbackMillis = 1200.0

  type NodeRecordAlias = M2NodeRecord

  /** A persisted generation counter (UiState v4); absent/invalid starts at 0.
   *  Generations CONTINUE across HMR remounts: the fresh mount's first window
   *  is a NEW generation, never a reuse of an old one. */
  private def persistedGeneration(window: Boolean): Counter =
    val saved = UiState.load().map { s =>
      if window then s.windowGeneration else s.historyGeneration
    }.flatten
    saved.flatMap(Counter.of).getOrElse(Counter.of("0").get)

  /** The typed M2 subscription family on the SAME socket (one stream per tab). */
  private val m2Stream: M2Stream = new M2Stream(
    send = frame => connection.sendM2(frame),
    onActivated = support => onM2Activated(support),
    onProjection = state => onM2Projection(state),
    onResubscribe = _ => setM2Notice("resnapshot",
      "View gap or stale base detected; resubscribed to the current window."),
    onAnchorLost = (anchor, neighbor) => onM2AnchorLost(anchor, neighbor),
    onPurged = () => onM2Purged(),
    onNewRoots = count => onM2NewRoots(count),
    onInWindowNewRoots = ids => pendingInWindowNewRoots ++= ids,
    // M4-B4 (server/m4-reads.md §2): EVERY window watch carries the CURRENT
    // filter state as the server-wide authorized `view` — presence (even a
    // default State) is the run-info enrichment trigger, and the server
    // returns the filtered window WITH context ancestors as real rows. The
    // client never re-filters, never guesses workspaces, never double-narrows.
    viewProvider = () => Some(m4Filters.now()),
    initialWindowGeneration = persistedGeneration(window = true),
    initialHistoryGeneration = persistedGeneration(window = false),
  )
  connection.m2FrameHandler = Some((frame, bytes) => m2Stream.handleFrame(frame, bytes))

  // ------------------------------------------------------------------ M8 read-only surface
  // [M8-LIVE-READ-ONLY-FOREST] lane E: the trusted `data-readonly` declaration
  // on `#dark-forest-root`, read EXACTLY ONCE before mount (the server injects
  // it ONLY on the readonly live index — `ServerApp.PrivateReadonlyIndex`; the
  // demo shell, the synthetic dev/test stack and the private shadow/serve modes
  // never inject it => byte-identical frozen behavior). The readonly runtime has
  // NO Plant/Manage/Explain algebras — their `m3.*` / `m4.*` frames are protocol
  // violations (refused + CLOSED connection) — so a DECLARED surface drops every
  // m3/m4 socket frame at the send wrappers below and the M4 jobs panel never
  // offers the my-claims mutation/read surface. Read access (M2 window, rich
  // history), nested zoom, clipping, window navigation and the trusted "Open
  // conversation" links are UNAFFECTED; the server remains the ONLY enforcement.
  private val m8Readonly: Boolean = M8ReadonlySurface.fromRoot(container)

  // ------------------------------------------------------------------ M9 private plant declaration
  // [DF-M9-LIVE-CREATE] lane: the read-once `data-m9-plant="true"`
  // declaration (with the trusted `data-canvas-origin`) on
  // `#dark-forest-root`, read EXACTLY ONCE before mount — NEVER
  // simultaneous with `data-readonly` (a both-declared root fails closed
  // toward the frozen M8 readonly surface: no M9 gate is derived).
  // NO speculative protocol and NO parallel driver: the M9 private flow
  // RIDES the existing families — `m2:m3:`-only negotiation (Main drops
  // the `m4` segment), the FROZEN M3 creation frames/machine (real
  // pending, real uncertainty, status-LOOKUP-only retry/reconnect, never
  // a blind resubmission) and the standard M1 claims through the M7
  // controls. Capability = the server's authorized `m3.choices` PLUS this
  // declaration (M9PlantSurface.plantCapability); the server re-checks
  // every guard per command. Absent/other-value surfaces (demo shell,
  // synthetic dev/test stack, frozen runtimes) are byte-identical.
  private val m9PlantDeclared: Boolean = M9PlantSurface.fromRoot(container)

  /** M9 capability wiring (display-side; the server re-checks every guard
   *  per command). The M9 flow RIDES the frozen M3 family — on a DECLARED
   *  surface the form opens and a Plant frame rides ONLY under the full
   *  capability (declaration + server `m3.choices` + the Plant seed
   *  grant). Frozen (undeclared) surfaces short-circuit to the untouched
   *  frozen M3 gates. */
  private def m9PlantFormAllowed: Boolean =
    !m9PlantDeclared ||
      M9PlantSurface.plantCapability(
        declared = true, readonly = m8Readonly,
        plantGrant = model.now().canPlant,
        choicesPresent = plantState.now().choices.nonEmpty,
      )

  /** The Plant-FRAME backstop: on a declared M9 surface a `m3.plant`
   *  mutation rides ONLY under the full capability; status lookups (the
   *  reconnect/uncertain retry path) are never blocked by it. */
  private def m9PlantFrameAllowed(frame: M3ClientFrame): Boolean =
    frame match
      case _: M3ClientFrame.Plant => m9PlantFormAllowed
      case _ => true

  // ------------------------------------------------------------------ M3 plant state (additive)
  // The M3 Plant flow on the SAME socket (browser/m3-contract.md): the typed
  // ToolbarControl.Plant translation (declared by the NAMED typed extension
  // `darkforest.screen.ScreenExtensions.M3PlantToolbar`, rendered ONLY under
  // negotiated M3 support + authorization) renders the real form; the
  // M3Plant driver owns the socket/timer side over the PURE
  // `darkforest.wire.m3.M3Session` machine (choices, bounded one-pending,
  // bounded status poll, session lifecycle, single lookup). Hidden until the
  // server authorizes choices; folds/clears on session loss.
  private val plantState = Var(M3Session.initial)
  private val m3Plant: M3Plant = new M3Plant(
    // M8 lane E: a DECLARED read-only surface never emits `m3.*` frames (the
    // readonly runtime has NO plant algebra — an m3 frame is a protocol
    // violation). The plant controls are already hidden without authorized
    // choices; this wrapper is the fail-closed backstop (unreachable today).
    // M9 lane: the declared private surface RIDES this same M3 path
    // (M9PlantSurface.allowsM3 — the declaration never widens it, and the
    // readonly drop above keeps priority). The M9 capability backstop drops
    // a `m3.plant` mutation without the full capability; status lookups
    // (reconnect / explicit uncertain recheck) always ride.
    send = frame =>
      if M9PlantSurface.allowsM3(m9PlantDeclared, m8Readonly) && m9PlantFrameAllowed(frame) then
        connection.sendM3(frame),
    onState = s => {
      plantState.set(s)
      // B13: planner authorization / plant visibility flips firstRowY
      // (the graph top inset) — request a redraw on every flip.
      requestProgressiveDraw()
    },
    onNotice = (kind, canvasId) =>
      if kind.isEmpty then
        // Session loss: clear ONLY a plant notice (never an M2 one).
        if m2NoticeVar.now()._1 == "plant" then setM2Notice("", "")
      else setM2Notice("plant", plantNoticeText(kind, canvasId)),
    commandIdFactory = () => nextCommandId(),
  )
  connection.m3FrameHandler = Some(frame => m3Plant.handleFrame(frame))

  // ------------------------------------------------------------------ M4 family (transport)
  // wire/m4-contract.md §1: the `m2:m3:m4:` hello prefix earns ONE
  // `m4.capabilities` announcement per negotiated connection. M4-K1 wires
  // the family: the driver ([[M4Jobs]]) consumes the announcement and every
  // other `m4.*` frame; a routed-but-unconsumed frame is never a protocol
  // violation — only an UNROUTED `m4.*` frame is.
  private val m4CapabilitiesVar = Var(Option.empty[M4Capabilities])
  connection.m4FrameHandler = Some { frame =>
    frame match
      case M4ServerFrame.Capabilities(caps) =>
        m4CapabilitiesVar.set(Some(caps))
        // M4-K1: the driver consumes the announcement (guards + the
        // reconnect LOOKUP path) and every other family frame.
        m4Jobs.setCapabilities(caps)
        // A false manage axis (switch or grant) purges the manage side;
        // my-claims rides the Read axis and survives.
        if !caps.manageGranted then closeManageReview()
      case _ => m4Jobs.handleFrame(frame)
  }
  /** The capability announcement probe (data-m4-capabilities) — purely
   *  informational; the server re-checks every guard per command. */
  private def m4CapabilityProbe: String = m4CapabilitiesVar.now() match
    case Some(c) =>
      s"manage=${c.manageEnabled}/${c.manageGranted} explain=${c.explainEnabled}"
    case None => ""

  // ------------------------------------------------------------------ M4 jobs (M4-K1)
  // browser/m4-jobs.md: the guarded management + explanation + my-claims
  // surface on the LIVE B4 seam (capabilities, explain seam, m4Sel.pins,
  // ProtocolClient M4 routing). The driver owns the socket sends, the ONE
  // bounded poll timer and the scoped purge axes; the panel renders the
  // closed [[darkforest.screen.m4.M4JobsScreen]] vocabulary.

  /** Published driver state (bounded jobs / claim pages / explanation). */
  private val m4JobsState = Var(M4Jobs.State.empty)

  private lazy val m4Jobs: M4Jobs = new M4Jobs(
    // M8 lane E: a DECLARED read-only surface never emits `m4.*` frames (the
    // readonly runtime has NO manage/explain/my-claims algebra — an m4 frame
    // is a protocol violation). The panel gates are the primary surface; this
    // wrapper is the fail-closed backstop.
    // M9 lane: a DECLARED private surface NEVER sends an `m4.*` frame either
    // (NO M4 on M9 — Main already drops the negotiation segment; this is the
    // defense-in-depth backstop, M9PlantSurface.allowsM4).
    send = frame => if M9PlantSurface.allowsM4(m9PlantDeclared, m8Readonly) then connection.sendM4(frame),
    onState = s => m4JobsState.set(s),
    onAnnounce = (kind, text) => setM4JobsNotice(kind, text),
    commandIdFactory = () => nextCommandId(),
  )

  /** M4 jobs announcements (role=status; the closed M4JobsScreen.Notice
   *  kinds — a SEPARATE area so the M4 controls notice kinds stay frozen). */
  private val m4JobsNoticeVar = Var(("", ""))

  private def setM4JobsNotice(kind: String, text: String): Unit =
    m4JobsNoticeVar.set((kind, text))

  private def m4JobsNoticeArea: Div = div(
    // OWN class ONLY (no shared `.notice` base): the frozen legacy notice
    // selector `.notice:not(.m2-notice)` must resolve to EXACTLY the M1
    // notice area. The M4 announcement styling is carried by the dedicated
    // `.m4-jobs-notice` rule in style.css (layout-preserving).
    cls := "m4-jobs-notice",
    role := "status",
    dataAttr("data-notice") <-- m4JobsNoticeVar.signal.map(_._1),
    child.text <-- m4JobsNoticeVar.signal.map(_._2),
  )

  /** The open management review (explicit confirmation list: target ids +
   *  the EXACT displayed claim revisions). Closed on selection change,
   *  scope loss, manage-axis loss and after submit/cancel. */
  private val manageReview = Var(Option.empty[M4JobsPanel.ReviewState])

  /** Bounded side table of management facts per pinned node id: (depth,
   *  claim owner) captured at PIN time — the eligibility overlay for rows
   *  that scroll offscreen. The pin itself (canonical conversation +
   *  displayed revision) lives in the pure selection machine and is never
   *  reinterpreted; these facts never carry a revision. Bounded to 64 ids. */
  private var manageFacts: Map[String, (Int, Option[String])] = Map.empty

  private def recordManageFacts(node: NodeRecordAlias): Unit =
    if manageFacts.size >= 64 then manageFacts = manageFacts.take(32)
    manageFacts = manageFacts.updated(node.id, (node.depth, node.claim.flatMap(_.owner)))

  private def manageFactsFor(pin: M4Pure.Pin): Option[(Int, Option[String])] =
    orderedRowsCache.find(_.id == pin.nodeId)
      .map(n => (n.depth, n.claim.flatMap(_.owner)))
      .orElse(manageFacts.get(pin.nodeId))

  /** Eligible management targets of a pinned selection: TOP-LEVEL (depth 0)
   *  canonical roots owned by the CURRENT actor with a captured displayed
   *  revision — plus honest exclusion notes. The captured revision is the
   *  EXACT displayed one (never refreshed here; a stale pin is the server's
   *  `conflict` decision, re-reviewed EXPLICITLY). */
  private def manageTargetsFrom(
      pins: List[M4Pure.Pin],
      actor: Option[String],
  ): (List[M4JobsPanel.ReviewTarget], List[String]) =
    val targets = scala.collection.mutable.ListBuffer.empty[M4JobsPanel.ReviewTarget]
    val notes = scala.collection.mutable.ListBuffer.empty[String]
    // M7 F3: hidden pins NEVER become management targets — even when
    // manageFacts are cached. Named in the notes, never silently converted
    // to another selected target.
    pins.foreach { pin =>
      if m7Hidden.isHidden(pin.nodeId) then
        notes += s"${pin.nodeId}: hidden by the current filters; re-select or clear the hidden selection first."
    }
    pins.filterNot(p => m7Hidden.isHidden(p.nodeId)).foreach { pin =>
      (pin.conversationId, pin.observedRev) match
        case (Some(conv), Some(revStr)) if Counter.of(revStr).isDefined =>
          manageFactsFor(pin) match
            case Some((depth, owner)) =>
              if depth != 0 then
                notes += s"$conv: not a top-level run; management targets top-level roots only."
              else actor match
                case Some(a) if owner.contains(a) =>
                  targets += M4JobsPanel.ReviewTarget(pin.nodeId, conv, revStr, owner)
                case _ =>
                  notes += s"$conv: not owned by you; management requires ownership."
            case None =>
              notes += s"$conv: row not visible and no captured facts; re-select the row to verify eligibility."
        case (Some(conv), _) =>
          notes += s"$conv: no displayed claim revision captured; re-select the row."
        case _ =>
          notes += s"${pin.nodeId}: no canonical conversation captured; not a management target."
    }
    (targets.toList, notes.toList)

  private def currentManageTargets(): (List[M4JobsPanel.ReviewTarget], List[String]) =
    manageTargetsFrom(m4Sel.pins, model.now().actor)

  /** Reactive eligibility for the review buttons (reads the caches that are
   *  published synchronously BEFORE the projection signal fires — never a
   *  stale view). */
  private lazy val manageEligible: Signal[(List[M4JobsPanel.ReviewTarget], List[String])] =
    m4Sel.pinsSignal
      .combineWith(model.signal)
      .combineWith(m2ProjectionVar.signal)
      .combineWith(m7Hidden.signal)
      // Airstream 17 combineWith uses tuplez Composition: the chain yields a
      // FLAT (List[Pin], Model.State, M2Projection.State, hidden) tuple —
      // the same discipline as the progressive children binding in
      // layoutInspector. The hidden signal re-evaluates eligibility the
      // moment the F3 hidden state flips (manageTargetsFrom reads the
      // controller live — hidden pins never become targets).
      .map { case (pins, state, _, _) => manageTargetsFrom(pins, state.actor) }

  /** Explicit review button: open the confirmation list (target ids + the
   *  EXACT displayed revisions). Never submits anything by itself. */
  private def openManageReview(action: ManageAction): Unit =
    val (targets, notes) = currentManageTargets()
    if targets.isEmpty then
      setM4JobsNotice("manage",
        "No eligible management targets: select top-level runs you own (with a displayed revision) first.")
    else
      manageReview.set(Some(M4JobsPanel.ReviewState(action, targets, notes)))
      setM4JobsNotice("manage",
        s"Review open: ${targets.length} target(s) for ${ManageAction.wireKey(action)}.")

  /** Confirm: ONE explicit new command with the reviewed targets (the
   *  captured revisions ride EXACTLY; nothing is refreshed). */
  private def confirmManageReview(): Unit =
    // M8 lane E: a DECLARED read-only surface never submits a manage
    // command (archive/delete); fail closed even with stale state.
    if m8Readonly then ()
    else manageReview.now().foreach { rs =>
      // M7 F3: a hidden target dismisses the WHOLE review safely (named
      // notice) — never a partial submit that silently converts the
      // reviewed batch to other selected targets.
      val hiddenHits = rs.targets.filter(t => m7Hidden.isHidden(t.nodeId))
      if hiddenHits.nonEmpty then
        manageReview.set(None)
        setM4JobsNotice("manage",
          s"Review dismissed: ${hiddenHits.map(t => t.nodeId).mkString(", ")} " +
            "hidden by the current filters; re-select or clear the hidden selection first.")
      else
        val views = rs.targets.map(t =>
          M4Jobs.ManageTargetView(t.conversationId, t.observedRev))
        if m4Jobs.submitManage(rs.action, views) then manageReview.set(None)
    }

  private def closeManageReview(): Unit =
    if manageReview.now().isDefined then manageReview.set(None)

  /** Explicit RE-REVIEW of a batch with conflicts: re-capture the CURRENT
   *  displayed revision for the conflict targets that are still selected
   *  and owned (an explicit re-pin — never an automatic retry), then open a
   *  FRESH review; confirming submits a NEW command (new commandId). */
  private def reReviewJob(job: M4Jobs.JobRecord): Unit =
    val conflictIds: Set[String] = job.results.collect {
      case t if t.outcome.exists {
        case ManageOutcome.Conflict(_) => true
        case _                         => false
      } => t.conversationId
    }.toSet
    val targets = scala.collection.mutable.ListBuffer.empty[M4JobsPanel.ReviewTarget]
    val notes = scala.collection.mutable.ListBuffer.empty[String]
    m4Sel.pins.foreach { pin =>
      pin.conversationId.filter(conflictIds.contains).foreach { conv =>
        orderedRowsCache.find(_.id == pin.nodeId) match
          case _ if m7Hidden.isHidden(pin.nodeId) =>
            // M7 F3: hidden conflict pins never re-review (named note,
            // never silently converted to other targets).
            notes += s"${pin.nodeId}: hidden by the current filters; re-select or clear the hidden selection first."
          case Some(node) if node.depth == 0 =>
            val owner = node.claim.flatMap(_.owner)
            model.now().actor match
              case Some(a) if owner.contains(a) =>
                node.claim.map(_.claimRev.toString) match
                  case Some(rev) =>
                    targets += M4JobsPanel.ReviewTarget(pin.nodeId, conv, rev, owner)
                  case None =>
                    notes += s"$conv: no displayed revision to re-pin."
              case _ =>
                notes += s"$conv: not owned by you; re-review requires ownership."
          case _ =>
            notes += s"$conv: row not visible; re-select it to re-pin."
      }
    }
    if targets.isEmpty then
      setM4JobsNotice("manage",
        "Re-review: no conflict target is still selected and owned with a displayed revision.")
    else
      manageReview.set(Some(M4JobsPanel.ReviewState(job.action, targets.toList, notes.toList)))
      setM4JobsNotice("manage",
        s"Re-review open with freshly captured revisions for ${targets.length} target(s); confirming submits a NEW command.")

  /** Reactive set of conversation ids with an in-flight M1 release receipt
   *  (the archived-claim Release button folds while its receipt is out). */
  private lazy val releasePendingSignal: Signal[Set[String]] =
    model.signal.map(_.pending.collect {
      case (_, Model.PendingCommand(_, WireIntent.ReleaseClaim(t))) => t.conversationId
    }.toSet)

  /** M4-K1: explicit owner Release of an ARCHIVED my-claims row through the
   *  EXISTING M1 claim path (ClientFrame.Command + ReleaseClaim intent) with
   *  the SAME receipt tracking (Model.pending + Result/Receipt settle +
   *  reconnect lookupReceipt). Pinned EXACTLY as delivered; no hidden
   *  history, no delete disclosure — the claim family owns disclosure. */
  private def releaseArchivedClaim(row: M4ClaimRow): Unit =
    // M8 lane E: a DECLARED read-only surface never emits a claim mutation
    // (the archived-row Release is a claim control); fail closed.
    if m8Readonly then ()
    else if row.state == MyClaimState.Archived then
      val commandId = nextCommandId()
      model.update(s => Model.submitClaimForConversation(s, commandId, release = true,
        row.conversationId, row.claimRev))
      model.now().pending.get(commandId).foreach { pending =>
        connection.send(ClientFrame.Command(commandId,
          model.now().requested.map(_._1), pending.intent))
      }
      setM4JobsNotice("claims",
        s"Release requested for ${row.conversationId}; the receipt settles it.")

  private lazy val m4JobsPanel: M4JobsPanel = new M4JobsPanel(
    jobsState = m4JobsState.signal,
    caps = m4CapabilitiesVar.signal,
    progressive = progressive.signal,
    // M8 lane E: the read-once data-readonly declaration (false on every
    // frozen surface => byte-identical panel).
    readonly = m8Readonly,
    manageEligible = manageEligible,
    review = manageReview,
    releasePending = releasePendingSignal,
    onReview = openManageReview,
    onConfirmReview = () => confirmManageReview(),
    onCancelReview = () => closeManageReview(),
    onReReview = job => if !m8Readonly then reReviewJob(job),
    onLoadClaims = () => m4Jobs.loadClaims(),
    onClaimsMore = () => m4Jobs.moreClaims(),
    onClaimsPrev = () => m4Jobs.prevClaims(),
    onReleaseArchived = releaseArchivedClaim,
  )

  /** Explanation seam (browser/m4-controls.md §4, LIVE since M4-K1): the
   *  history pane renders an explicit "Explain" button on an approved
   *  diagnostic row (wire kind `tool error`, or `outcome` whose data state
   *  is the closed `failed` label) WHEN the row data carries the opaque
   *  string `eventSeq` AND the selection resolved to a canonical
   *  conversation id AND `explainEnabled` is announced. The callback
   *  `(conversationId, nodeId, eventSeq)` is wired to the [[M4Jobs]] driver
   *  (it sends `m4.explain` over [[ProtocolClient.sendM4]]); the request is
   *  always explicit — never an automatic external call. */
  private var onExplain: Option[(String, String, String) => Unit] = None
  // M4-K1: the reserved seam is LIVE — an explicit Explain click on an
  // eligible failure/tool row requests ONE bounded explanation via the
  // driver (gated by explainEnabled; never an automatic external call).
  onExplain = Some((conversationId, nodeId, eventSeq) =>
    m4Jobs.requestExplain(conversationId, nodeId, eventSeq))
  /** Cached M3 option controls (rebuilt ONLY when the choices set changes —
   *  selection changes bind reactively, never re-create, never drop focus). */
  private var plantWorkspaceOptionKey: Option[List[String]] = None
  private var plantWorkspaceOptions: Seq[ChildNode.Base] = Nil
  private var plantProfileOptionKey: Option[(Option[String], List[String])] = None
  private var plantProfileOptions: Seq[ChildNode.Base] = Nil

  /** Command ids are unique per click and across tabs/mounts: a random UUID
   *  component plus a local counter. Never reused, never replayed. */
  private def nextCommandId(): String =
    commandCounter += 1
    val uuid = js.Dynamic.global.crypto.randomUUID().toString
    s"cmd-$commandCounter-$uuid"

  def setSavedSelection(nodeId: Option[String], observedRev: Option[Counter]): Unit =
    savedSelection = nodeId.map((_, observedRev))

  /** Restore the saved M2 camera (versioned UI state, discarded if incompatible). */
  def setSavedCamera(camera: Option[UiState.SavedCamera]): Unit =
    savedCamera = camera

  /** Restore the saved M3 plant draft/pending (additive UI-state keys): the
   *  outstanding command is bound to its ORIGINAL actor (`savedActor`) and
   *  settled by its `m3.status` LOOKUP on connect — the mutation is never
   *  resent; a welcome with a DIFFERENT actor purges it (no prior id leaks
   *  across a re-auth, incl. saved state). */
  def setSavedPlant(pending: Option[String], workspace: Option[String],
                    profile: Option[String], savedActor: Option[String]): Unit =
    // M8 lane E: a DECLARED read-only surface NEVER restores a prior plant
    // draft/pending (plant is suppressed; no m3 mutation state is carried
    // into a read-only session — "do not persist prior commands").
    if m8Readonly then ()
    else m3Plant.restore(pending, workspace, profile, savedActor)

  /** Restore the saved per-view fold set (bounded). */
  def setSavedFolds(f: List[String]): Unit =
    savedFolds = f.take(64)

  /** Restore the saved visible view locator (UiState v5): the anchor id and
   *  its ACTUAL app-world Y. Never a pin, never a revision. */
  def setSavedViewAnchor(a: Option[(String, Double)]): Unit =
    savedViewAnchor = a

  def outstandingCommandIds: List[String] = Model.outstandingCommandIds(model.now())

  /** True while a refresh-selection resolve is in flight for the CURRENT
   *  selection — the Claim/Release gate is closed (contract §9.3). */
  private def claimGateClosed: Boolean =
    refreshGate.now().exists { case (gateNode, _) =>
      m2Selection.now().exists(_._1 == gateNode)
    }

  private def submit(release: Boolean): Unit =
    // Gate guard (contract §9.3): defense in depth behind the disabled
    // attribute — while a refresh is in flight for this selection, Claim and
    // Release are closed; no action may run on the pre-refresh pin.
    // M8 lane E: a DECLARED read-only surface never submits a claim/release
    // mutation — fail closed even with stale state.
    if m8Readonly || claimGateClosed || m7PrimaryHidden || !m7Claims.canSubmit(release) then
      () // M8 read-only gate + FROZEN M6 gate + F3 hidden gate + F4 policy
    else
      model.now() match
        case state if state.selection.isEmpty || state.selection.flatMap(_.conversationId).isEmpty =>
          model.update(_.copy(notice = Some("Select a conversation first.")))
        case state =>
          val commandId = nextCommandId()
          val updated = Model.submitClaim(state, commandId, release)
          // B11: claim/release job flow — open the inspector so the claim
          // result and history stay reachable.
          m6OpenDetails()
          updated.pending.get(commandId).foreach { pending =>
            connection.send(ClientFrame.Command(commandId, updated.requested.map(_._1), pending.intent))
            model.set(updated)
          }

  private def selectNode(nodeId: String): Unit =
    model.update(Model.select(_, nodeId))
    requestDraw()
    // Authorized read: history is requested independently of the visible window.
    if model.now().canReadHistory then
      val commandId = nextCommandId()
      connection.send(ClientFrame.Command(commandId, model.now().requested.map(_._1),
        WireIntent.HistoryRequested(nodeId)))
      model.update(s => s.copy(pending = s.pending.updated(commandId,
        Model.PendingCommand(commandId, WireIntent.HistoryRequested(nodeId)))))

  /** Explicit refresh ONLY (contract §9.3). On the progressive surface the
   *  model receives no live patches for M2 rows, so a refresh is an explicit
   *  re-resolve: the outcome advances the pinned revision ONLY when strictly
   *  newer — an older observation never regresses the pin, and the action
   *  (claim/release) always runs on the explicit latest pin. */
  private def refreshSelection(): Unit =
    if m7PrimaryHidden then
      () // M7 F3/F4: the gated primary is hidden — never refresh it
    else if progressive.now() && m2Stream.isActive then
      m2Selection.now().foreach { case (nodeId, _) =>
        m2ResolveCounter += 1
        val commandId = s"m2refresh-$m2ResolveCounter"
        // SYNCHRONOUSLY close the Claim/Release gate for this selection while
        // the re-resolve is in flight: the inspector and the pinned revision
        // stay intact, but NO action may run on the pre-refresh pin. The gate
        // re-opens ONLY when this exact command's fresh outcome commits (resolve
        // loop) — never on a stale or superseded response.
        refreshGate.set(Some((nodeId, commandId)))
        pendingResolves = (pendingResolves :+ (commandId, nodeId)).takeRight(64)
        refreshCommands += commandId
        m2Stream.resolve(nodeId, commandId)
        requestProgressiveDraw()
      }
    else
      model.update(Model.refreshSelection)
      requestDraw()

  private def sendWatch(): Unit =
    // Unique subscription id per client (and per resubscribe): the reload harness
    // asserts one distinct active subscription per tab.
    val subId = s"sub-${js.Dynamic.global.crypto.randomUUID().toString}"
    model.update(Model.requestSubscription(_, subId, Model.nextGeneration(model.now())))
    model.now().requested.foreach { case (subId, generation) =>
      connection.send(ClientFrame.Watch(subId, generation, None, 50, 10, "workspace-v1"))
    }

  // ------------------------------------------------------------------ attribute helpers

  /** data-* attributes: Laminar 17 has no generated data bindings. */
  private def dataAttr(name: String) = htmlAttr(name, StringAsIsCodec)
  private def ariaText(name: String) = aria.ariaAttr(name, StringAsIsCodec)

  // ------------------------------------------------------------------ M6 shell state (declared
  // BEFORE `view`: the view construction reads these Vars synchronously — the
  // file's established strict-val-before-view discipline).

  /** The dashboard-font preference (the ORIGINAL `darkforest.font`
   *  persistence key; `data-font` drives the shell font token). */
  private val m6FontVar = Var(M4Palette.savedFont())

  /** Inspector column width in CSS px (the separator drag/keyboard target).
   *  Initial: 24% of the viewport width (coordinator B4:
   *  math.round(innerWidth * .24)) clamped to the original separator range
   *  280..640; a restored width (when UiState carries one) would replace
   *  this at remount. */
  private def m6InitialInspectorWidth(): Double =
    math.max(280.0, math.min(640.0,
      math.round(dom.window.innerWidth * 0.24).toDouble))

  private val m6InspectorWidthVar = Var(m6InitialInspectorWidth())

  /** Collapsible filter-row state (the "Filters" toolbar toggle). Default
   *  CLOSED (coordinator: filters may open only on request — never default
   *  in graph view; the frozen e2e/legacy flows operate the chips after
   *  opening the row through the toggle). */
  /** Filter dialog open state (aria-expanded on the toolbar toggle; the
   *  native dialog's own `close` event — Done or Escape — drives it back to
   *  false). The #m6-filters body STAYS MOUNTED inside the dialog (a closed
   *  native dialog is merely display:none) — no unmount, no stale state. */
  private val m6FilterDialogOpen = Var(false)
  private var m6FilterDialogEl: Option[dom.HTMLDialogElement] = None
  private var m6FiltersToggleEl: Option[dom.html.Button] = None

  // ------------------------------------------- M6 list view / plant / graph state

  /** The accessible list-view preference (coordinator: a SEPARATE allowed UI
   *  preference — `localStorage darkforest.listView`, NOT account-tied;
   *  survives reload/HMR). Default CLOSED: the full-height branching WebGL
   *  graph is the desktop default — no duplicate desktop list. */
  private val M6ListViewKey = "darkforest.listView"

  private def m6ListViewSaved(): Boolean =
    scala.util.Try(dom.window.localStorage.getItem(M6ListViewKey))
      .toOption.exists(_ == "true")

  private val m6ListViewVar = Var(m6ListViewSaved())

  private def setM6ListView(on: Boolean): Unit =
    m6ListViewVar.set(on)
    // M7 RESTORE-FOLDS: a renderer switch is an UNSAFE change — cancel any
    // in-flight fold intent/anchor immediately.
    m6Window.cancelFold()
    // M7 NEW-TREE-WEBGL: List mode — the IN-GL planner is unavailable; the
    // toolbar fallback takes over (safe focus transfer when the hidden
    // accessible button held focus).
    if on then m7PlannerSetOnScreen(false)
    scala.util.Try(dom.window.localStorage.setItem(M6ListViewKey,
      if on then "true" else "false"))
    // Renderer switch: CLEAR the GL scene signature (the next frame re-pushes
    // the other scene — slot cards vs graph cards) and INVALIDATE the bridge;
    // the canvas rect changes too — repaint.
    lastSceneSignature = None
    m6Window.invalidate()
    requestProgressiveDraw()
    // B11: LIST MODE keeps the inspector OPEN (state-based trigger).
    if on then m6AutoOpenDetails()

  /** WebGL availability: the band list AUTO-REVEALS when the progressive
   *  canvas cannot be created (no WebGL — the list is the only forest). */
  private val m6WebglMissingVar = Var(false)

  /** The plant dock opens on request (the visible `open-plant` toolbar
   *  button) — never an always-expanded dock. */
  private val m6PlantOpen = Var(false)

  /** Renderer selection (NOT a constant — F's drivers rely on it): the M6
   *  graph bridge is the DEFAULT renderer; EXPLICITLY opening the list view
   *  (or WebGL being unavailable) switches to the real compact 80px slot
   *  rendering with the existing continuous zoom controls and the slot
   *  bounds/pitch (see drawProgressive / m6DrawSlots). */
  private def m6GraphDefault: Boolean =
    !m6ListViewVar.now() && !m6WebglMissingVar.now()

  /** Graph-mode Signal (list closed AND WebGL available) for VISUAL
   *  bindings: the announcement-area collapse and any graph-only chrome. */
  private lazy val m6GraphModeSignal: Signal[Boolean] =
    m6ListViewVar.signal.combineWith(m6WebglMissingVar.signal)
      .map { case (open, missing) => !open && !missing }

  /** M7 NEW-TREE-WEBGL: the IN-GL planner intersection Var — the POSITIVE
   *  visible intersection of the LAST painted frame (the scene
   *  `plannerRect`; fold/zoom/pan included). Updated ONLY on change; unsafe
   *  contexts (List / aggregate / GL loss) clear it so the toolbar fallback
   *  takes over with a safe focus transfer. Declared BEFORE `view` — the
   *  hidden button's + the toolbar fallback's bindings read it during tree
   *  construction (declaration order is load-bearing here). */
  private val m7PlannerOnScreen = Var(false)

  /** M7: the hidden planner button's focus state — the visible keyboard
   *  focus ring rides the scene API (`setPlannerFocus` BEFORE the graph
   *  draw); focus/blur request an ACTUAL graph redraw. */
  private val m7PlannerFocused = Var(false)

  /** M7-REBUILD-22: the ACTUAL List viewport height — an INVALIDATION
   *  trigger for the accessible band list's reactive row slice. The slice
   *  binds camera/rows/filters, but the height deciding how many rows fit
   *  changes on resize and on List/Graph switch WITHOUT any of those; the
   *  canvas ResizeObserver / window resize only requestProgressiveDraw (GL),
   *  so the slice stayed stale (seven rows stuck when more fit; stale rows
   *  linger when shrinking). drawProgressive republishes the measured height
   *  ONLY on a real change (never per-frame). Declared BEFORE `view` — the
   *  bandList children binding reads it during tree construction (declaration
   *  order is load-bearing). */
  private val m7ListHeight = Var(0.0)

  /** The M6 graph bridge (H-owned): typed graph geometry for the default
   *  forest rendering. B owns the DOM/canvas/camera/refetch calls; the
   *  bridge owns layout/build (see M6Window's header for the split). */
  private val m6Window = new M6Window()

  /** Coarse-pointer detection (touch): enlarges fold targets below zoom 1
   *  (M6Window.draw contract). */
  private val m6CoarsePointer: Boolean =
    scala.util.Try(dom.window.matchMedia("(pointer: coarse)").matches)
      .getOrElse(false)

  /** Inspector collapse/restore (original `#resize-details` sibling parity;
   *  `data-action="toggle-details"`). Session-local; the inspector column
   *  AND the separator leave layout while collapsed (inline bindings on the
   *  column/separator — G owns the expanded geometry). Declared BEFORE
   *  `view`: the view construction reads its Signal synchronously. */
  private val m6DetailsCollapsed = Var(!m6ListViewSaved())
  /** B11: an explicit user collapse is honoured until the next intentional
   *  selection/plant/job action; state-based auto-opens respect it. */
  private val m6DetailsExplicit = Var(false)

  /** B13: mount-scoped ResizeObserver on the ACTUAL progressive canvas —
   *  element size changes (inspector collapse/expand, split drag, layout)
   *  do NOT fire window resize; redraw. Attached once at canvas mount;
   *  disconnected in dispose() (no RAF loops, no double subscriptions). */
  private var m6CanvasResizeObserver: dom.ResizeObserver = null
  private def m6AttachCanvasResizeObserver(el: dom.html.Canvas): Unit =
    // B15: a remounted canvas (HMR/purge) gets a FRESH observer — the old
    // one is disconnected first (single observer, no leaks).
    if m6CanvasResizeObserver != null then
      scala.util.Try(m6CanvasResizeObserver.disconnect())
      m6CanvasResizeObserver = null
    try {
      val ro = new dom.ResizeObserver(
        (_: js.Array[dom.ResizeObserverEntry], _: dom.ResizeObserver) =>
          requestProgressiveDraw())
      ro.observe(el)
      m6CanvasResizeObserver = ro
    } catch case _: Throwable => ()

  // ------------------------------------------------------------------ rendering

  /**
   * M6 desktop shell composition (milestone 6; parity with the ORIGINAL
   * dashboard — darkforest/web/static/index.html — and the reference image
   * docs/images/themes/forest.png): branded masthead (logo + title + quote +
   * status pill + settings gear), then the full-height workspace: forest
   * column (compact control rows — toolbar / collapsible filter row / plant
   * dock / status row — ABOVE the forest surface, original .forest-panel
   * order; canvas + the request-opened accessible band list), a draggable
   * width separator, then the inspector column (summary / claim / release /
   * history panes and the jobs panel).
   *
   * FROZEN HOOKS PRESERVED (contract §7 + e2e harnesses): every existing
   * control/panel mounts EXACTLY ONCE somewhere in this tree (the cached
   * M4 controls are re-HOSTED, never duplicated); `#forest`,
   * `[data-m2]`, `[data-connection]`, `#run-search`, `#filter-summary`,
   * `#time-range`, the filter chips, `[data-history-row]`, the claim/release
   * buttons and every `data-region` probe keep their identities. The four
   * notice areas keep their frozen classes (`.notice:not(.m2-notice)` still
   * resolves to exactly the M1 area). Live collaboration (one socket), the
   * per-tab demo flow and the automatic creator ownership are untouched —
   * this is pure composition + styling.
   */
  val view: Div = div(
    cls := "darkforest-screen m6",
    // The separator width rides the workspace as a CSS custom property.
    htmlAttr("style", StringAsIsCodec) <-- m6InspectorWidthVar.signal
      .map(w => s"--m6-inspector-w:${w.round}px"),
    // The list-view state on the screen root: `true` while the list is
    // EXPLICITLY open (the persisted `darkforest.listView` preference) OR
    // auto-revealed because WebGL is unavailable — so the shell CSS never
    // clips the list in either visible case.
    dataAttr("data-list-view") <-- m6ListViewVar.signal
      .combineWith(m6WebglMissingVar.signal)
      .map { case (open, missing) => if open || missing then "true" else "false" },
    M6Shell.masthead(connectionStatus,
      Seq[ChildNode.Base](m6SettingsButton) ++ m8ReadonlyStatus),
    m6SettingsDialog,
    m6FilterDialog,
    div(
      cls <-- m6DetailsCollapsed.signal.map(c =>
        if c then "m6-workspace details-folded" else "m6-workspace"),
      // M7: idle state for CSS — no selection AND no plant flow open.
      dataAttr("data-m7-idle") <-- model.signal.combineWith(m6PlantOpen.signal)
        .map { case (s, plantOpen) =>
          if s.selection.isEmpty && !plantOpen then "true" else "false"
        },
      div(
        cls := "m6-forest-col",
        // Original layout: the control rows sit INSIDE the forest column,
        // BEFORE the forest surface (original .forest-panel order).
        div(
          cls := "m6-controls",
          m6Toolbar,
          m6StatusRow,
        ),
        div(
          idAttr := "forest",
          cls := "forest",
          dataAttr("data-m2") <-- progressive.signal.map(if _ then "active" else ""),
          canvasElement,
          nodeList,
          progressiveRegion,
        ),
        div(cls := "m6-notices", noticeArea, m2NoticeArea, m4NoticeArea,
          m4JobsNoticeArea, m7HiddenSelectionNotice),
      ),
      m6Resizer,
      asideTag(
        idAttr := "m6-inspector-col",
        cls := "m6-inspector-col",
        ariaText("label") := "Run details",
        // Collapse/restore (toolbar toggle-details): inline style so G's
        // sheet keeps ownership of the expanded geometry.
        htmlAttr("style", StringAsIsCodec) <-- m6DetailsCollapsed.signal
          .map(collapsed => if collapsed then "display:none;" else ""),
        div(
          cls := "m6-inspector-panel",
          // B8: the plant form lives ABOVE the run details (moved from the
          // graph toolbar area; G styles the strip); it self-hides when
          // closed, and the normal inspector contents hide while it is open.
          m3Controls,
          div(
            cls := "m6-inspector-body",
            htmlAttr("style", StringAsIsCodec) <-- m6PlantPanelOpenSignal
              .map(open => if open then "display:none;" else ""),
            div(
              cls := "m6-inspector-head",
              h2(cls := "m6-inspector-title", "Run details"),
              // B12: mobile-only Shrink lives in the head (the toolbar
              // toggle gives restore); gone with the collapsed column.
              m6NarrowDetailsToggle,
            ),
            layoutInspector,
          ),
          // M9 lane: a DECLARED private surface offers NO M4 jobs panel at
          // all (NO M4 frames on M9 — the send wrapper above is the
          // backstop). Undeclared surfaces render the panel byte-identically.
          m4JobsPanelSlot,
        ),
      ),
    ),
  )

  /** M9 lane: the M4 jobs panel slot — `Nil` on a declared private
   *  surface, the frozen panel view everywhere else (the same
   *  Seq[ChildNode.Base] insertion discipline as `m8ReadonlyStatus`). */
  private def m4JobsPanelSlot: Seq[ChildNode.Base] =
    if m9PlantDeclared then Nil else Seq(m4JobsPanel.view)

  /** M4 announcements (role=status; kinds per browser/m4-controls.md §5).
   *  Separate from the M2 notice area: filter/selection/marquee/palette/
   *  focus announcements never displace anchor-lost/resnapshot/revoked. */
  private def m4NoticeArea: Div = div(
    // OWN class ONLY (no shared `.notice` base): the frozen legacy notice
    // selector `.notice:not(.m2-notice)` must resolve to EXACTLY the M1
    // notice area. The M4 announcement styling is carried by the dedicated
    // `.m4-notice` rule in style.css (layout-preserving).
    cls := "m4-notice",
    role := "status",
    dataAttr("data-notice") <-- m4NoticeVar.signal.map(_._1),
    child.text <-- m4NoticeVar.signal.map(_._2),
    // Coordinator B4: in GRAPH mode the bottom announcement bar is
    // diagnostic visual space — collapse it out of layout while KEEPING the
    // element + role=status (screen readers still announce every change).
    // Real warnings live in the OTHER notice areas (M1/M2/jobs), which stay
    // visible; list mode / WebGL-missing keeps this area visible too.
    htmlAttr("style", StringAsIsCodec) <-- m6GraphModeSignal.map(graph =>
      if graph then
        "position:absolute;width:1px;height:1px;overflow:hidden;" +
          "clip-path:inset(50%);white-space:nowrap;"
      else ""),
  )

  private def setM4Notice(kind: String, text: String): Unit =
    m4NoticeVar.set((kind, text))

  /** M7 F3: VISIBLE inline hidden-selection warning — role=alert,
   *  aria-label + visible text NAMING the target, direct child of
   *  .m6-notices OUTSIDE the graph-clipped m4NoticeArea. Reveal clears
   *  filters DELIBERATELY (announced); Clear deselects. Never a silent
   *  retarget. */
  private def m7HiddenSelectionNotice: Div = div(
    cls := "m7-hidden-selection",
    dataAttr("data-testid") := "hidden-selection",
    role := "alert",
    ariaText("label") <-- m7Hidden.signal.map(_.map(_.text).getOrElse("")),
    hidden <-- m7Hidden.signal.map(_.isEmpty),
    child.text <-- m7Hidden.signal.map(_.map(_.text).getOrElse("")),
    button(
      cls := "m7-hidden-reveal",
      dataAttr("data-action") := "reveal-hidden",
      ariaText("label") := "Reveal the hidden selection",
      hidden <-- m7Hidden.signal.map(_.exists(!_.revealable)),
      "Reveal",
      onClick --> ((_: dom.MouseEvent) => m7RevealHidden()),
    ),
    button(
      cls := "m7-hidden-clear",
      dataAttr("data-action") := "clear-hidden",
      ariaText("label") := "Clear the hidden selection",
      "Clear",
      onClick --> ((_: dom.MouseEvent) => m7ClearHidden()),
    ),
  )

  /** M7 F3 Reveal: DELIBERATELY clears the filters (announced — never
   *  silent) so the EXACT pin re-enters the server window; the reveal
   *  fires at the fresh Live projection (bounded camera pan + focus). */
  private def m7RevealHidden(): Unit =
    m7Hidden.now().foreach { st =>
      // LIVE primary when still gated, else the first hidden pin —
      // never a stale publish-time snapshot, never a retarget.
      val target = m2Selection.now().map(_._1)
        .filter(st.hiddenIds.contains)
        .orElse(st.hiddenIds.headOption)
      target.foreach { id =>
        m7PendingReveal = Some(id)
        closeManageReview()
        clearFilters()
        setM4Notice("selection", s"Filters cleared to reveal $id.")
      }
    }

  /** M7 F3 Clear: EXPLICIT deselect of the named hidden pin(s) —
   *  NON-PROMOTING removal (shared M4Pure.reconcile: no collapse
   *  promotion, no onPrimaryChange, never a silent retarget). */
  private def m7ClearHidden(): Unit =
    m7Hidden.now().foreach { st =>
      val remove = (st.hiddenIds ++ st.unavailableIds).toSet
      if remove.nonEmpty then
        m4Sel.restore(M7Selection.removalState(m4Sel.now(), remove))
        syncMultiClaimGate()
        m7PendingReveal = None
        setM4Notice("selection", "Hidden selection cleared.")
        m7ReconcileHiddenNow()
    }

  /** M6 toolbar row (coordinator B4 order): Find run, Filters, Collapse
   *  all, Failed runs, List, Plant, the zoom group and the inspector
   *  toggle-details control. The DSL-driven groups are split so the order
   *  is explicit; G styles the classes. */
  private def m6Toolbar: Div = div(
    cls := "toolbar m4-controls m6-toolbar",
    dataAttr("data-region") := "toolbar",
    layoutToolbar,
    m4SearchControls,
    m6FiltersToggle,
    m6CollapseButton,
    m4FailedControls,
    m6ListViewButton,
    m6PlantButton,
    m2Controls,
    m6ToggleDetailsButton,
  )

  /** The DSL-driven primary controls of the named M4 extension, SPLIT by
   *  the B4 toolbar order (search before the toggles, failed runs after
   *  collapse-all; the workspace chips ride the filter row). Still hosted
   *  through the SAME exhaustive `toolbarControl` match — the closed
   *  ToolbarControl cases, never a placeholder. Visible only on the
   *  progressive surface (the filters apply to the rendered window). */
  private def m4SearchControls: Div = m4PrimaryGroup(Set(ToolbarControl.Search))

  private def m4FailedControls: Div = m4PrimaryGroup(Set(ToolbarControl.FailedOnly))

  private def m4PrimaryGroup(kinds: Set[ToolbarControl]): Div = div(
    cls := "m6-primary-controls",
    hidden <-- progressive.signal.map(!_),
    children <-- model.signal.map { state =>
      state.layoutVersion.flatMap(M4Screen.toolbarExtension) match
        case Some(toolbar) =>
          val items: Seq[ChildNode.Base] = toolbar.controls
            .filter(kinds.contains)
            .map(control => toolbarControl(control))
          items
        case None => Nil
    },
  )

  private def m6FiltersToggle: Button = button(
    cls := "control m6-filters-toggle",
    dataAttr("data-action") := "filters",
    ariaText("expanded") <-- m6FilterDialogOpen.signal
      .map(if _ then "true" else "false"),
    ariaText("controls") := "m6-filter-dialog",
    title := "Open the filter runs dialog",
    onMountCallback(ctx => m6FiltersToggleEl = Some(ctx.thisNode.ref)),
    "Filters",
    onClick --> ((_: dom.MouseEvent) =>
      m6FilterDialogOpen.set(true)
      try m6FilterDialogEl.foreach(_.showModal())
      catch
        case _: Throwable =>
          try m6FilterDialogEl.foreach(_.setAttribute("open", ""))
          catch case _: Throwable => ()),
  )

  /** The filter dialog (native `<dialog>`, mounted analogous to the
   *  settings dialog): original-style "Filter runs" title + short guidance,
   *  the grouped #m6-filters body, and a `.m6-filter-done` footer. Done or
   *  Escape closes via the native close event (focus returns to the toggle;
   *  no interaction is suppressed inside the dialog). */
  private lazy val m6FilterDialog: Div = div(
    cls := "m6-filter-host",
    dialogTag(
      idAttr := "m6-filter-dialog",
      cls := "m6-filter-dialog",
      ariaText("labelledby") := "m6-filter-title",
      onMountCallback(ctx =>
        m6FilterDialogEl = Some(ctx.thisNode.ref)
        ctx.thisNode.ref.addEventListener("close", (_: dom.Event) =>
          m6FilterDialogOpen.set(false)
          m6FiltersToggleEl.foreach(_.focus()))),
      h2(idAttr := "m6-filter-title", cls := "m6-filter-title", "Filter runs"),
      p(cls := "m6-filter-guidance",
        "Choose the runs to show. Outcome is the recorded result. Activity " +
          "is the current or last reported action."),
      m6FilterRow,
      div(
        cls := "m6-filter-footer",
        button(
          cls := "control m6-filter-show-all",
          dataAttr("data-action") := "show-all-filters",
          title := "Show all runs (clear the active filters)",
          "Show all",
          onClick --> ((_: dom.MouseEvent) => clearFilters()),
        ),
        button(
          cls := "m6-filter-done",
          "Done",
          onClick --> ((_: dom.MouseEvent) => closeFilterDialog()),
        ),
      ),
    ),
  )

  private def closeFilterDialog(): Unit =
    try m6FilterDialogEl.foreach(_.close())
    catch case _: Throwable => ()

  /** The list-view toggle (visible toolbar button; `data-action="list-view"`,
   *  `aria-pressed` while open; the screen root carries `data-list-view`).
   *  Opens the EXISTING accessible band list beside the graph — never a
   *  second/duplicate forest surface. */
  private def m6ListViewButton: Button = button(
    cls := "control m6-list-view",
    dataAttr("data-action") := "list-view",
    ariaText("pressed") <-- m6ListViewVar.signal.map(if _ then "true" else "false"),
    ariaText("label") := "List view",
    title := "Show or hide the accessible list view of the forest",
    // Only meaningful on the progressive surface (the band list mounts
    // there; the M1 tree is a separate surface).
    hidden <-- progressive.signal.map(!_),
    "List",
    onClick --> ((_: dom.MouseEvent) => setM6ListView(!m6ListViewVar.now())),
  )

  /** The plant-dock opener (visible toolbar button; `data-action="open-plant"`):
   *  toggles the M3 strip open on request. Hidden while the plant flow is
   *  unavailable; the strip keeps the plantForm's OWN visibility discipline
   *  (authorized `m3.choices` only) inside it. */
  private def m6PlantButton: Button = button(
    cls := "control m6-plant-open",
    dataAttr("data-action") := "open-plant",
    ariaText("pressed") <-- m6PlantOpen.signal.map(if _ then "true" else "false"),
    ariaText("controls") := "m3-plant",
    title := "Open the plant form",
    // M7 NEW-TREE-WEBGL: the toolbar open-plant FALLBACK — visible when the
    // hidden accessible GL planner button is hidden (authorized but the GL
    // tile is unavailable: offscreen / List / aggregate / GL loss). Hidden
    // while the GL path IS available, and when NOT authorized (role
    // revoked — no dead control).
    hidden <-- plantState.signal
      .combineWith(m7PlannerOnScreen.signal)
      .combineWith(model.signal)
      .map { case (plant, onScreen, m) =>
        m8Readonly || !plant.visible || onScreen || (m9PlantDeclared && !m.canPlant)
      },
    "Plant",
    onClick --> ((_: dom.MouseEvent) => m6TogglePlantPanel()),
  )

  // ------------------------------------------------------------------ B8 planner tile

  /** The plant panel open state: opened from the toolbar/planner AND the
   *  flow authorized. The inspector strip shows; the normal inspector
   *  contents hide while it is open (selection closes it and restores
   *  them — see [[selectM2Node]]). */
  private lazy val m6PlantPanelOpenSignal: Signal[Boolean] =
    m6PlantOpen.signal.combineWith(plantState.signal)
      .map { case (open, plant) => open && plant.visible }

  /** Open the plant panel from either entry point, ensuring the inspector
   *  column is EXPANDED (the form lives there now). */
  private def m6OpenPlantPanel(): Unit =
    // M8 lane E: a DECLARED read-only surface never opens the plant flow.
    if m8Readonly then ()
    else
      m6PlantOpen.set(true)
      m6OpenDetails()

  private def m6TogglePlantPanel(): Unit =
    // M8 lane E: a DECLARED read-only surface never toggles the plant flow.
    if m8Readonly then ()
    else
      val opening = !m6PlantOpen.now()
      m6PlantOpen.set(opening)
      if opening then m6OpenDetails()

  /** B11 inspector open/close policy: an INTENTIONAL action (selection,
   *  auto-restore, plant, claim/release job flow) ALWAYS opens and clears
   *  the explicit-collapse flag; state-based triggers (list mode,
   *  WebGL-missing fallback, M1 legacy) open only while no explicit
   *  collapse is in force. Every switch redraws camera + geometry. */
  private def m6SetDetailsCollapsed(collapsed: Boolean, explicit: Boolean): Unit =
    m6DetailsCollapsed.set(collapsed)
    if explicit then m6DetailsExplicit.set(collapsed)
    requestProgressiveDraw()

  private def m6OpenDetails(): Unit =
    m6DetailsCollapsed.set(false)
    m6DetailsExplicit.set(false)
    requestProgressiveDraw()

  private def m6AutoOpenDetails(): Unit =
    if !m6DetailsExplicit.now() then
      m6DetailsCollapsed.set(false)
      requestProgressiveDraw()

  /** The tile top (world): (treeGap + rowClearance) / 2 — desktop 31,
   *  mobile 20 at zoom 1. */
  private def m6PlannerTop(m: M6GraphLayout.Metrics): Double =
    (m.treeGap + (m.step - m.cardHeight - 3.0)) / 2.0

  /** The FIRST-ROW world Y the graph reserves for the planner tile;
   *  NOT authorized -> NO reservation (first row at plannerTop). Desktop
   *  total 165 at zoom 1 (31 + 79 + 7 + 48). */
  private def m6PlannerFirstRowY(m: M6GraphLayout.Metrics): Double =
    // M8 lane E: a DECLARED read-only surface reserves NO planner tile space
    // (no plant affordance at any scale, even with stale plant state).
    // M9 lane: a declared surface reserves it ONLY under the full
    // capability (no Plant grant => no reservation, no tile).
    m6PlannerTop(m) + (if plantState.now().visible && !m8Readonly && m9PlantFormAllowed then
      79.0 + (m.step - m.cardHeight - 3.0) / 2.0 + m.treeGap
    else 0.0)

  // M7 NEW-TREE-WEBGL: the old absolute planner DOM position/visibility
  // signals are OBSOLETE — the creation action lives IN GL now. The hidden
  // accessible button's visibility rides the scene `plannerRect`
  // intersection Var (m7PlannerOnScreen) below. The metrics helpers above
  // STAY: m6PlannerFirstRowY (the graph reservation) and the draw top inset
  // still use them.

  private def m7PlannerFocus(focused: Boolean): Unit =
    m7PlannerFocused.set(focused)
    requestProgressiveDraw()

  /** M7: set the GL intersection with a safe focus transfer when the
   *  hidden planner button loses the board while focused. */
  private def m7PlannerSetOnScreen(on: Boolean): Unit =
    if m7PlannerOnScreen.now() != on then
      val wasFocused = m7PlannerFocused.now()
      m7PlannerOnScreen.set(on)
      if !on && wasFocused then m7PlannerTransferFocus()

  /** M7: safe focus transfer — the hidden accessible button is `hidden`
   *  while focused; move keyboard focus to the visible toolbar fallback
   *  (shown exactly when the GL path is unavailable + authorized). When the
   *  plant flow is NOT authorized the fallback is hidden too, and the
   *  browser's blur on the hidden element releases focus to the document
   *  (no keyboard trap). */
  private def m7PlannerTransferFocus(): Unit =
    if plantState.now().visible then
      Option(dom.document.querySelector("[data-action=\"open-plant\"]")).foreach { el =>
        val b = el.asInstanceOf[dom.html.Button]
        // `.hidden` DOM-property availability is uncertain — use the proven
        // getAttribute probe (HTML `hidden` reflects attribute <-> IDL).
        if b.getAttribute("hidden") == null then b.focus()
      }

  /** M7 NEW-TREE-WEBGL: the creation action lives IN GL — NOT a DOM tile.
   *  This is the visually hidden REAL accessible button (CSS owner styles
   *  it: no pointer events, no layout footprint): native Tab + Enter/Space
   *  + AT, NO rendered children. `hidden` holds unless PROGRESSIVE (never
   *  M1) + AUTHORIZED + actual GRAPH + a positive rendered-GL intersection;
   *  the toolbar open-plant fallback is the visible keyboard path when this
   *  is hidden. A real canvas click on the GL tile routes through
   *  `hitTestPlanner` in progressivePicking (priority, explicit activation
   *  gate). */
  private def m6PlannerButton: Button = button(
    cls := "m6-planner",
    dataAttr("data-action") := "open-planner",
    ariaText("label") := "Plant a new run",
    ariaText("controls") := "m3-plant",
    ariaText("expanded") <-- m6PlantPanelOpenSignal
      .map(if _ then "true" else "false"),
    // FLAT combineWith chain (tuplez): PROGRESSIVE (never M1) + AUTHORIZED
    // + actual GRAPH + positive rendered-GL intersection. Aggregate keeps
    // parity (authorized planner at ALL graph scales, as the prior DOM tile).
    hidden <-- plantState.signal
      .combineWith(m6GraphModeSignal)
      .combineWith(m7PlannerOnScreen.signal)
      .combineWith(progressive.signal)
      .map { case (plant, graph, onScreen, active) =>
        m8Readonly || !(active && plant.visible && graph && onScreen) ||
          (m9PlantDeclared && !model.now().canPlant)
      },
    onFocus --> ((_: dom.FocusEvent) => m7PlannerFocus(true)),
    onBlur --> ((_: dom.FocusEvent) => m7PlannerFocus(false)),
    // Keyboard activation (native Enter/Space click); EXPLICIT activation
    // gate (graph && progressive && authorized && onScreen) — opening the
    // panel creates NO stored id.
    onClick --> ((_: dom.MouseEvent) =>
      if m6GraphDefault && progressive.now() &&
        plantState.now().visible && m7PlannerOnScreen.now() && m9PlantFormAllowed
      then m6OpenPlantPanel()),
  )

  /** The M6 filter row: the workspace chips + the remaining closed M4Control
   *  vocabulary + the M4 tool toggles, in a collapsible strip (the "Filters"
   *  toggle). The Palette control moved to the settings dialog (one palette
   *  UI — original #theme-dialog parity). Keeps the frozen `[data-region]
   *  = m4` + `[data-m4-capabilities]` probes. Visible only on the progressive
   *  surface. */
  private def m6FilterRow: Div = div(
    idAttr := "m6-filters",
    cls := "m6-filter-body",
    dataAttr("data-region") := "m4",
    // M4-B4: the ONE capability announcement per negotiated connection, held
    // by the safe receive holder (the job-UI owner consumes the algebras).
    // Purely informational — the server re-checks every guard per command.
    dataAttr("data-m4-capabilities") <-- m4CapabilitiesVar.signal.map(_ => m4CapabilityProbe),
    // B9: grouped, ordered filter controls (original dialog parity):
    // canvas start, workspace, outcome, activity, plus the additional
    // unclaimed-only / marquee / multi-select toggles. Empty groups render
    // no orphan heading; NOTHING hard-coded for unauthorized users — every
    // control is the existing DSL/M4 translation with its frozen selectors
    // and click operations.
    children <-- model.signal.map { state =>
      state.layoutVersion.flatMap(M4Screen.toolbarExtension) match
        case Some(toolbar) =>
          val canvasStart: Seq[ChildNode.Base] =
            if M4Screen.M4ControlOrder.contains(M4Screen.M4Control.TimeRange)
            then Seq(m4Control(M4Screen.M4Control.TimeRange)) else Nil
          val workspace: Seq[ChildNode.Base] = toolbar.controls
            .filter(_ == ToolbarControl.WorkspaceFilter)
            .map(control => toolbarControl(control))
          val outcome: Seq[ChildNode.Base] = Seq(m4Controls.outcomeControl)
          val activity: Seq[ChildNode.Base] = Seq(m4Controls.activityControl)
          val more: Seq[ChildNode.Base] =
            (if M4Screen.M4ControlOrder.contains(M4Screen.M4Control.UnclaimedOnly)
             then Seq(m4Control(M4Screen.M4Control.UnclaimedOnly)) else Nil) ++
              Seq(m4Controls.marqueeControl, m4Controls.multiSelectControl)
          val groups: Seq[(String, Seq[ChildNode.Base])] = Seq(
            "Canvas start" -> canvasStart,
            "Workspace" -> workspace,
            "Outcome" -> outcome,
            "Activity" -> activity,
            "More filters" -> more,
          )
          groups.filter { case (_, items) => items.nonEmpty }
            .map { case (title, items) =>
              div(cls := "m6-filter-group",
                h3(cls := "m6-filter-group-title", title),
                items,
              )
            }
        case None => Nil
    },
  )

  /** The status row: the live filter summary (frozen `#filter-summary`
   *  identity) + the forest-help disclosure (original `.forest-help`). */
  private def m6StatusRow: Div = div(
    cls := "m6-statusrow",
    m4Controls.summaryControl,
    M6Shell.forestHelp,
  )

  /** Exhaustive translation of the CLOSED M4 vocabulary (build fails on a
   *  missing case — no placeholder, ever). */
  private def m4Control(control: M4Screen.M4Control): Div = control match
    case M4Screen.M4Control.UnclaimedOnly => m4Controls.unclaimedOnlyControl
    case M4Screen.M4Control.TimeRange     => m4Controls.timeRangeControl
    case M4Screen.M4Control.Palette       => m4Controls.paletteControl

  // ------------------------------------------------------------------ M6 desktop shell state

  /** The width separator (original `#resize-details` parity): pointer drag
   *  with capture + arrow-key resizing; the width rides the workspace as a
   *  CSS custom property (see [[view]]). */
  private lazy val m6Resizer: Div = M6Shell.makeResizer(
    minPx = 260.0,
    maxPx = 640.0,
    width = m6InspectorWidthVar.signal,
    widthNow = () => m6InspectorWidthVar.now(),
    collapsed = m6DetailsCollapsed.signal,
    // Emit a resize redraw: the separator width changes the canvas rect.
    onWidth = w =>
      m6InspectorWidthVar.set(w)
      requestProgressiveDraw(),
  )

  /** The settings dialog element (registered on mount; the gear opens it
   *  through the native modal API). */
  private var m6SettingsDialogEl: Option[dom.HTMLDialogElement] = None

  private def m6SettingsButton: Button = M6Shell.settingsButton(
    // Native modal open, with a defensive `open`-attribute fallback so the
    // dialog can never be unreachable on a platform quirk.
    () =>
      try m6SettingsDialogEl.foreach(_.showModal())
      catch
        case _: Throwable =>
          try m6SettingsDialogEl.foreach(_.setAttribute("open", ""))
          catch case _: Throwable => ())

  /** The settings dialog: the frozen M4 palette chip group (single palette
   *  UI, hosted through the exhaustive [[m4Control]] match) + the original
   *  dashboard-font radios. */
  private lazy val m6SettingsDialog: Div = M6Shell.settingsDialog(
    paletteControl = m4Control(M4Screen.M4Control.Palette),
    fontSignal = m6FontVar.signal,
    onFont = f => m6FontVar.set(M4Palette.applyFont(f)),
    register = el => m6SettingsDialogEl = Some(el),
  )

  /** Collapse/expand ALL branches (original `#toggle-branches` parity): with
   *  no active folds, fold every row that HAS children in the current window
   *  (bounded to the 64-id fold set); with active folds, clear them. The
   *  changed fold set rides ONE fresh advanced-generation watch (the fold
   *  hash in the watch key forces the refetch — [[toggleFold]] discipline). */
  private def m6CollapseButton: Button = button(
    cls := "control m6-collapse",
    dataAttr("data-action") := "toggle-branches",
    ariaText("controls") := "forest",
    ariaText("label") <-- folds.signal.map(f =>
      if f.isEmpty then "Collapse all branches" else "Expand all branches"),
    title := "Collapse or expand every branch in the current window",
    child.text <-- folds.signal.map(f =>
      if f.isEmpty then "Collapse all" else "Expand all"),
    disabled <-- progressive.signal.map(!_),
    onClick --> ((_: dom.MouseEvent) => m6ToggleAllFolds()),
  )

  private def m6ToggleAllFolds(): Unit =
    // M7 RESTORE-FOLDS: the toolbar all-fold action carries NO bridge anchor
    // (original forest.js `foldAnchorId = undefined`) — the bridge re-lays
    // out without holding a fixed screen spot. The per-subtree fold sets
    // stay independent: later single toggles compose on top of this set.
    val next =
      if folds.now().nonEmpty then Nil
      else
        val parents = orderedRowsCache.flatMap(_.parent).toSet
        orderedRowsCache.filter(n => parents.contains(n.id)).map(_.id).take(64)
    // M7: the bridge fold intent is a GRAPH-only registration (List mode
    // bypasses the bridge entirely).
    if m6GraphDefault then m6Window.beginFold(None, next.toSet)
    folds.set(next)
    // M7 RESTORE-FOLDS: the toolbar watch anchor is a SURVIVING visible
    // ROOT (roots survive collapse) — NOT the top row: a top CHILD
    // disappears under the fold and would re-anchor the window onto
    // vanished geometry. No root in view -> the top-row fallback stands.
    val count = orderedRowsCache.length
    val range = m6GraphRange(cameraVar.now(), viewportHeight, count)
    val survivingRoot = orderedRowsCache
      .slice(range.from, range.until)
      .find(_.depth == 0)
      .orElse(orderedRowsCache.find(_.depth == 0))
    maybeRefetchWindow(anchorOverride = survivingRoot.map(_.id), force = true)

  /** Inspector collapse/restore button lives with the toolbar defs below
   *  (`m6ToggleDetailsButton`); the state Val is declared in the pre-view
   *  state block (view construction reads it synchronously). */

  private def m6ToggleDetailsButton: Button = button(
    cls := "control m6-toggle-details",
    dataAttr("data-action") := "toggle-details",
    ariaText("expanded") <-- m6DetailsCollapsed.signal
      .map(c => if c then "false" else "true"),
    ariaText("controls") := "m6-inspector-col",
    // B8: a small pane icon + accessible name instead of clipped text
    // (responsive: icon-only — no width clipping at any breakpoint).
    ariaText("label") <-- m6DetailsCollapsed.signal.map(c =>
      if c then "Show run details column" else "Hide run details column"),
    title <-- m6DetailsCollapsed.signal.map(c =>
      if c then "Show the run details column"
      else "Hide the run details column"),
    svg.svg(
      svg.viewBox := "0 0 24 24",
      svg.width := "16",
      svg.height := "16",
      svg.fill := "none",
      svg.stroke := "currentColor",
      svg.strokeWidth := "1.7",
      aria.hidden := true,
      svg.path(svg.d := "M4 5 h16 v14 h-16 Z M14 5 v14"),
    ),
    onClick --> ((_: dom.MouseEvent) =>
      m6SetDetailsCollapsed(!m6DetailsCollapsed.now(), explicit = true)),
  )

  /** B11 narrow inspector Expand/Shrink: a REAL button (small class) so on
   *  narrow the details — history/claims — stay reachable and returning to
   *  the graph is one tap; the graph stays reachable, nothing blank. */
  private def m6NarrowDetailsToggle: Button = button(
    cls := "control m6-inspector-toggle-narrow",
    dataAttr("data-action") := "toggle-details-narrow",
    ariaText("label") <-- m6DetailsCollapsed.signal.map(c =>
      if c then "Expand run details" else "Shrink run details"),
    child.text <-- m6DetailsCollapsed.signal.map(c =>
      if c then "Expand details" else "Shrink details"),
    hidden <-- narrowVar.signal.map(!_),
    onClick --> ((_: dom.MouseEvent) =>
      m6SetDetailsCollapsed(!m6DetailsCollapsed.now(), explicit = true)),
  )

  // ------------------------------------------------------------------ M2 progressive UI (additive)

  /** Real camera controls (contract §6: browser-owned, not layout commands).
   *  Present only while progressive mode is active. */
  /** The ORIGINAL discrete zoom ladder (percent): 40, 55, 70, 85, 100, then
   *  +15 steps (coordinator: the toolbar zoom buttons use the original
   *  discrete levels — 100 default; smooth pointer gestures keep their
   *  continuous factor, contract §6). */
  private val ZoomLadder = List(40.0, 55.0, 70.0, 85.0, 100.0)

  private def m6SnapScale(currentScale: Double, up: Boolean): Double =
    val pct = currentScale * 100.0
    val eps = 0.5
    if up then
      ZoomLadder.find(_ > pct + eps).getOrElse {
        val v = 100.0 + 15.0 * math.ceil((pct - 100.0) / 15.0)
        if v > pct + eps then v else v + 15.0
      }
    else
      ZoomLadder.reverse.find(_ < pct - eps).getOrElse {
        val v = 100.0 + 15.0 * math.floor((pct - 100.0) / 15.0)
        if v < pct - eps then v else v - 15.0
      }

  /** Toolbar zoom: ONE discrete ladder step, anchored at the TOP-LEFT (the
   *  world point under the forest's top-left corner stays fixed — the reader
   *  zooms toward where they read, not the centre). Snapped (no lerp): the
   *  camera input exposes no public anchored-smooth API yet (reported as a
   *  remaining need for C). Pointer gestures are untouched. */
  private def m6ToolbarZoom(up: Boolean): Unit =
    cameraInput.foreach { ci =>
      if m6GraphDefault then
        // Graph mode: ONE discrete ladder step, top-left anchored.
        val cam = ci.camera
        val factor = (m6SnapScale(cam.scale, up) / 100.0) / cam.scale
        if factor > 0 && math.abs(factor - 1.0) > 1e-6 then
          ci.snapTo(Camera.zoomAt(cam, factor, 0.0, 0.0))
      else
        // List mode: the EXISTING continuous step factors on the real 80px
        // compact slot rows (unchanged from the pre-M6 controls).
        ci.zoomBy(if up then 1.25 else 0.8)
    }

  /** Real camera controls (contract §5), built ONCE and shared by the M2
   *  toolbar strip and the closed-DSL Zoom control. */
  private lazy val zoomControlButtons: Seq[ChildNode.Base] = Seq(
    button(
      cls := "control zoom-in",
      dataAttr("data-action") := "zoom-in",
      ariaText("label") := "Zoom in",
      title := "Zoom in one discrete step (keyboard: +; ctrl-wheel/pinch to zoom at pointer)",
      "+",
      onClick --> ((_: dom.MouseEvent) => m6ToolbarZoom(up = true)),
    ),
    button(
      cls := "control zoom-out",
      dataAttr("data-action") := "zoom-out",
      ariaText("label") := "Zoom out",
      title := "Zoom out one discrete step (keyboard: -)",
      "−",
      onClick --> ((_: dom.MouseEvent) => m6ToolbarZoom(up = false)),
    ),
    button(
      cls := "control zoom-reset",
      dataAttr("data-action") := "zoom-reset",
      ariaText("label") := "Reset zoom",
      title := "Reset zoom (keyboard: 0)",
      "Reset",
      onClick --> ((_: dom.MouseEvent) => cameraInput.foreach(_.reset())),
    ),
  )

  private def m2Controls: Div = div(
    cls := "toolbar m2-controls m6-zoom",
    children <-- progressive.signal.map { active =>
      if !active then Nil
      // Original parity order: − [level] + Reset; the M7 adaptive zoom
      // slider ([M7-ADAPTIVE-ZOOM-20261226]) sits between + and Reset —
      // the M6 buttons, ladder and camera are unchanged.
      else Seq(zoomControlButtons(1), m6ZoomLevel, zoomControlButtons(0),
        m7Zoom.sliderNode, zoomControlButtons(2))
    },
  )

  /** Zoom-level readout (original `#zoom-level` identity): the live camera
   *  scale as a percentage (the M2 camera is browser-owned, contract §6). */
  private lazy val m6ZoomLevel = outputTag(
    idAttr := "zoom-level",
    cls := "m6-zoom-level",
    ariaText("label") := "Zoom level",
    child.text <-- cameraVar.signal.map(c =>
      s"${math.max(1L, math.round(c.scale * 100.0))}%"),
  )

  /** The progressive viewport region: indicators + canvas + accessible band
   *  list. Same bounded range as the canvas (accessibility rule, M1 §4.6).
   *  Content is mounted only while progressive mode is active. */
  private def progressiveRegion: Div = div(
    cls := "progressive",
    dataAttr("data-region") := "progressive",
    // B5 keyboard access: the region is the graph's keyboard target while
    // the ACTIVE GRAPH is the only renderer (tabbable); in list mode / when
    // WebGL is missing / when inactive the rows (or nothing) carry focus.
    // ForestCameraInput's keydown listener rides THIS element, so pan/zoom
    // keys route here without ever touching other UI's keys (the listener
    // is region-scoped, not document-scoped).
    tabIndex <-- progressive.signal.combineWith(m6GraphModeSignal)
      .map { case (active, graph) => if active && graph then 0 else -1 },
    role := "region",
    ariaText("label") := "Conversation forest",
    ariaText("description") :=
      "Arrow keys and PageUp/PageDown pan the forest; + and - zoom; 0 " +
        "resets the zoom. Press the List button to open the accessible " +
        "conversation list with row-by-row keyboard traversal.",
    // Rendered probes (contract §10): live e2e introspection of the window —
    // generation, phase, stage, retained bytes, world position, camera/anchor,
    // motion and fold count.
    dataAttr("data-generation") <-- m2ProjectionVar.signal.map(_.window.map(_._2.raw).getOrElse("")),
    dataAttr("data-phase") <-- m2ProjectionVar.signal.map(_.phase.toString.toLowerCase),
    dataAttr("data-stage") <-- stageVar.signal.map(ZoomStage.wireKey),
    dataAttr("data-retained-bytes") <-- retainedBytesVar.signal.map(_.toString),
    dataAttr("data-world-top") <-- cameraVar.signal.map(cam => (-cam.offsetY).toString),
    dataAttr("data-window-origin-y") <-- windowOriginVar.signal.map(_.toString),
    dataAttr("data-visible-slots") <-- visibleSlotsVar.signal,
    dataAttr("data-camera-scale") <-- cameraVar.signal.map(_.scale.toString),
    dataAttr("data-camera-x") <-- cameraVar.signal.map(_.offsetX.toString),
    dataAttr("data-camera-y") <-- cameraVar.signal.map(_.offsetY.toString),
    dataAttr("data-anchor") <-- anchorVar.signal.map(_.getOrElse("")),
    dataAttr("data-motion") <-- motionVar.signal,
    dataAttr("data-folds") <-- folds.signal.map(_.length.toString),
    onMountCallback(ctx => progressiveRegionEl = Some(ctx.thisNode.ref)),
    children <-- progressive.signal.map { active =>
      if !active then Nil
      else
        val items: Seq[ChildNode.Base] = Seq(indicators, progressiveCanvas,
          m6PlannerButton, bandList, marqueeOverlay)
        items
    },
  )

  /** M4 marquee overlay: the live selection rectangle (canvas-local CSS px
   *  plus the canvas offset inside the region). Purely visual — picking
   *  resolves through the drawn card rects on release. */
  private def marqueeOverlay: Div = div(
    cls := "marquee-box",
    dataAttr("data-marquee") <-- m4Sel.marqueeBoxSignal.map(box =>
      if box.isDefined then "true" else "false"),
    htmlAttr("style", StringAsIsCodec) <-- m4Sel.marqueeBoxSignal.map(marqueeOverlayStyle),
  )

  private def indicators: Div = div(
    cls := "indicators",
    // New-root indicator: appears when roots are inserted above the viewport
    // while scrolled; clicking scrolls to top and clears the count.
    children <-- newRootCount.signal.map { count =>
      if count <= 0 then Nil
      else
        val items: Seq[ChildNode.Base] = Seq(
          button(
            cls := "new-root",
            dataAttr("data-indicator") := "new-root",
            role := "status",
            s"$count new conversation${if count == 1 then "" else "s"} above — jump to top",
            onClick --> ((_: dom.MouseEvent) => scrollToTop()),
          ),
        )
        items
    },
    // Scrolled indicator: "true" while the viewport is not at the top.
    div(
      cls := "scrolled",
      dataAttr("data-indicator") := "scrolled",
      dataAttr("data-value") <-- cameraVar.signal.map { cam =>
        if -cam.offsetY > 1.0 then "true" else "false"
      },
    ),
  )

  private def progressiveCanvas = canvasTag(
    cls := "progressive-canvas",
    aria.hidden := true, // the accessible band list is the real representation
    onMountCallback(ctx =>
      progressiveCanvasEl = Some(ctx.thisNode.ref)
      // B13: observe the real canvas element size (see m6Attach…).
      m6AttachCanvasResizeObserver(ctx.thisNode.ref)
      initProgressiveScene(ctx.thisNode.ref)),
    // Real canvas picking wired to selection (contract §10), with the
    // ORIGINAL modifier semantics (ctrl/meta toggles membership).
    onClick --> ((e: dom.MouseEvent) => progressivePicking(e)),
    // M4 marquee: Shift+drag (or marquee mode) draws the selection
    // rectangle; the camera pan layer is suppressed for the gesture.
    onPointerDown --> ((e: dom.PointerEvent) => onCanvasPointerDown(e)),
    onPointerMove --> ((e: dom.PointerEvent) => onCanvasPointerMove(e)),
    onPointerUp --> ((e: dom.PointerEvent) => onCanvasPointerEnd(e)),
    onPointerCancel --> ((e: dom.PointerEvent) => onCanvasPointerEnd(e)),
  )

  private def progressivePicking(e: dom.MouseEvent): Unit =
    // M7: an actual marquee drag (pointer capture) generates a spurious
    // click AFTER marquee end — consume it (skip the ENTIRE pick; one-shot,
    // the next pointerdown re-arms). Sub-threshold plain/Shift clicks never
    // set the flag and keep their existing semantics.
    if m7MarqueeClickSuppressed then m7MarqueeClickSuppressed = false
    else
      for
        canvas <- progressiveCanvasEl
        scene <- progressiveScene
      do
        val rect = canvas.getBoundingClientRect()
        val x = e.clientX - rect.left
        val y = e.clientY - rect.top
        // M7 NEW-TREE-WEBGL: the IN-GL creation tile has PRIORITY for
        // actual canvas clicks (SAME real canvas metrics) — an EXPLICIT
        // activation gate (graph && progressive && authorized && onScreen)
        // opens the SAME plant panel; NO selection/marquee/drag side
        // effects, and opening it creates NO stored id.
        if scene.hitTestPlanner(x, y) then
          if m6GraphDefault && progressive.now() &&
            plantState.now().visible && m7PlannerOnScreen.now() then
            m6OpenPlantPanel()
        // Fold footprint (M6 graph): a fold-target click toggles the
        // branch instead of selecting the card behind it; the changed fold set
        // rides a fresh advanced-generation watch (toggleFold refetches, and
        // the reflowed geometry re-pushes on the next frame).
        else
          scene.hitTestFold(x, y) match
            case Some(foldId) => toggleFold(foldId, graph = true)
            case None =>
              scene.hitTest(x, y).foreach { id =>
                // M7: guard VANISHED ids — the scene geometry can lag the row
                // replacement by one frame (the replacement lands before the
                // next rAF redraw): only activate ids present in the current
                // rows (the fold path is guarded inside toggleFold).
                if orderedRowsCache.exists(_.id == id) ||
                  renderRowsCache.exists(_.id == id) then
                  activateRow(id, toggle = e.ctrlKey || e.metaKey)
              }

  private def bandList: Div = div(
    cls := "band-list",
    // Tree semantics (M4-B2): the accessible band list IS the forest tree;
    // rows are roving treeitems (level/expanded/selected bound live).
    role := "tree",
    ariaText("label") := "Conversation forest",
    dataAttr("data-band-stage") <-- stageVar.signal.map(ZoomStage.wireKey),
    // The ACTUAL rendered band kind: labels overlay the geometry at the full
    // stage once live; otherwise the band list renders geometry.
    dataAttr("data-band-kind") <-- stageVar.signal.combineWith(m2ProjectionVar.signal).map {
      case (stage, state) =>
        if stage == ZoomStage.Full && state.phase == M2Projection.Phase.Live then "labels"
        else "geometry"
    },
    // M4 keyboard traversal across the rendered rows (roving focus; arrows
    // cross the mounted slice by panning, extend the window at hasMore
    // edges, clamp only at the true window bounds; PageUp/Down, Home/End,
    // tree Right/Left; announced).
    onKeyDown --> ((e: dom.KeyboardEvent) => onBandListKeyDown(e)),
    // List-view visibility (coordinator): default CLOSED — the full-height
    // WebGL graph is the only desktop forest; the persisted `darkforest.listView`
    // preference opens it on request, and WebGL-unavailable auto-reveals it.
    // While closed the list is fully out of layout (no 1px click targets —
    // test drivers open the list before row clicks).
    hidden <-- m6ListViewVar.signal.combineWith(m6WebglMissingVar.signal)
      .map { case (open, missing) => !(open || missing) },
    htmlAttr("style", StringAsIsCodec) <-- m6ListViewVar.signal
      .combineWith(m6WebglMissingVar.signal)
      .map { case (open, missing) =>
        if open || missing then "overflow-y:auto;flex:0 0 auto;"
        else "" },
    children <-- cameraVar.signal
      .combineWith(m2ProjectionVar.signal)
      .combineWith(m4Filters.signal)
      .combineWith(m7ListHeight.signal)
      .combineWith(m6GraphModeSignal)
      // Airstream 17 combineWith uses tuplez Composition: the chain yields a
      // FLAT (Camera, M2Projection.State, M4Filters.State, Double, Boolean)
      // tuple. m7ListHeight + m6GraphModeSignal are INVALIDATION triggers:
      // the slice ALSO depends on the ACTUAL viewport height, which changes
      // on resize and on List/Graph switch WITHOUT camera/rows/filters — so
      // it can never stay stale. drawProgressive republishes the height only
      // on a real change; the renderer-mode flip re-runs the slice here.
      .map { case (cam, projection, filterState, _, _) =>
        // The ACCESSIBLE tree reads orderedRowsCache (Live-gated window truth):
        // the initial interactive band list publishes atomically at Live, while
        // the GL geometry (renderRowsCache) paints progressively from the first
        // snapshot chunk (M4-Y2).
        val rows = orderedRowsCache
        val height = viewportHeight
        // The ACTUAL graph range (M6Window — compressed branches) keeps the
        // accessible list SYNCHRONIZED with the drawn geometry; the linear
        // slot range is the fallback branch (pre-first-draw / non-M6).
        val range = m6GraphRange(cam, height, rows.length)
        val visible = rows.slice(range.from, range.until)
        val ids = visible.map(_.id).toSet
        m2RowCache.keysIterator.filterNot(ids.contains).toList.foreach(m2RowCache.remove)
        val items: Seq[ChildNode.Base] = visible.map(cachedM2Row)
        items
      },
  )

  private def cachedM2Row(node: NodeRecordAlias): Div =
    m2RowCache.getOrElseUpdate(node.id, m2CardRow(node))

  private def m2CardRow(node: NodeRecordAlias) = div(
    cls <-- narrowVar.signal.map(narrow => if narrow then "card narrow" else "card"),
    // M1-compatible row key: ROOTS carry their CANONICAL conversation id
    // (e.g. conv-oak-target); every other row carries its actual node id.
    // The actual stable node id is always on [data-m2-id] (contract §10).
    // LIVE binding: an upsert that reparents/renames a root updates the key
    // WITHOUT recreating the element — no stale captures, no focus loss.
    dataAttr("data-node") <-- m2ProjectionVar.signal.map { state =>
      state.node(node.id) match
        case Some(live) =>
          if live.depth == 0 then live.conversation.getOrElse(live.id) else live.id
        case None =>
          if node.depth == 0 then node.conversation.getOrElse(node.id) else node.id
    },
    dataAttr("data-m2-id") := node.id,
    // Selection: the PRIMARY pin (resolve/claim target) OR membership in
    // the pinned multi-selection set (M4, treeitem aria-selected plus the
    // original aria-pressed convention; at most MaxPinned pins).
    dataAttr("data-selected") <-- m2Selection.signal.combineWith(m4Sel.signal).map {
      case (sel, multi) =>
        if multi.isSelected(node.id) || sel.exists(_._1 == node.id) then "true" else "false"
    },
    // Roving tabindex: every row is tabbable until the keyboard traversal
    // seeds a focus (original focusedNode rule: selected row, else first).
    tabIndex <-- focusedRowId.signal.map { focused =>
      if focused.isEmpty || focused.contains(node.id) then 0 else -1
    },
    role := "treeitem",
    // Tree level (live: an upsert reparent moves the level, element stays).
    ariaText("level") <-- m2ProjectionVar.signal.map { state =>
      val depth = state.node(node.id).map(_.depth).getOrElse(node.depth)
      (math.min(depth, 64) + 1).toString
    },
    // M7 F11: aria-expanded ONLY on actual parent branches (foldable). Leaf
    // rows and aggregate ("unavailable") rows carry NO aria-expanded at all:
    // Laminar's documented codec contract drops the attribute when the
    // encoded value is null (DomApi.setAriaAttributeRaw). Reactive to
    // projection + folds + STAGE (an aggregate flip re-evaluates live); the
    // element is never rebuilt — the reactive cache, roving traversal and
    // the selection/pressed bindings are untouched. Foldability is the SAME
    // condition as the fold control's `hidden` binding (children in view OR
    // folded; never aggregate).
    ariaText("expanded") <-- m2ProjectionVar.signal
      .combineWith(folds.signal)
      .combineWith(stageVar.signal)
      .map { case (state, folded, stage) =>
        val foldable = stage != ZoomStage.Aggregate &&
          (state.rows.exists(_.parent.contains(node.id)) || folded.contains(node.id))
        if !foldable then null
        else if folded.contains(node.id) then "false" else "true"
      },
    ariaText("selected") <-- m2Selection.signal.combineWith(m4Sel.signal).map {
      case (sel, multi) =>
        if multi.isSelected(node.id) || sel.exists(_._1 == node.id) then "true" else "false"
    },
    ariaText("pressed") <-- m2Selection.signal.combineWith(m4Sel.signal).map {
      case (sel, multi) =>
        if multi.isSelected(node.id) || sel.exists(_._1 == node.id) then "true" else "false"
    },
    // LIVE label: B REAL-6 — exact human title + authoritative status +
    // canonical id (never captured/revoked stale data); aggregate rows
    // state the cluster EXPLICITLY with the zoom-in instruction and NO
    // fictitious non-aggregate status.
    ariaText("label") <-- m2ProjectionVar.signal.map { state =>
      state.node(node.id) match
        case Some(row) =>
          row.aggregateRuns match
            case Some(count) =>
              s"Cluster with $count descendants. Zoom in to inspect the runs. ${row.id}"
            case None =>
              val title = row.assignment.getOrElse(M6GraphScene.nameOf(row.id))
              s"$title — ${M6GraphScene.statusLabelOf(row)} — ${row.id}"
        case None => node.id
    },
    title := node.id,
    // LIVE indent: depth read from the fresh projection (reparents move the
    // indent; the element is never recreated).
    htmlAttr("style", StringAsIsCodec) <-- m2ProjectionVar.signal.map { state =>
      val depth = state.node(node.id).map(_.depth).getOrElse(node.depth)
      s"margin-left:${math.min(depth, MaxIndentDepth) * ForestLayout.IndentPerDepth}px"
    },
    onClick --> ((e: dom.MouseEvent) => activateRow(node.id, e.ctrlKey || e.metaKey)),
    onKeyDown --> ((e: dom.KeyboardEvent) =>
      // Space/Enter (original tree semantics): Enter selects (multi-select
      // mode or ctrl/meta toggles membership); Space toggles membership.
      if e.key == "Enter" then
        activateRow(node.id, e.ctrlKey || e.metaKey)
      else if e.key == " " then
        e.preventDefault()
        activateRow(node.id, toggle = true)),
    // Roving focus sync (M4-Y2): the app's roving base FOLLOWS DOM focus. The
    // harness and users focus rows directly; without this sync moveRowFocus
    // would pan from a stale app-side base instead of the focused treeitem.
    onFocus --> ((_: dom.FocusEvent) => focusedRowId.set(Some(node.id))),
    // LIVE heading: the assignment label updates on upsert (no stale text).
    div(
      cls := "card-heading",
      htmlAttr("style", StringAsIsCodec) :=
        "overflow:hidden;text-overflow:ellipsis;white-space:nowrap;",
      child.text <-- m2ProjectionVar.signal.map { state =>
        // B REAL-3/6: CURRENT authorized projection row only — a revocation
        // must not revert to a stale captured title; the id-derived name is
        // used ONLY where the authoritative row carries no human title.
        // B REAL-6: aggregate rows state the cluster EXPLICITLY (N
        // descendants, including 0) + the zoom-in instruction instead of a
        // fictitious non-aggregate status.
        state.node(node.id)
          .map { row =>
            row.aggregateRuns match
              case Some(count) =>
                s"Cluster with $count descendants — zoom in to inspect"
              case None =>
                row.assignment.getOrElse(M6GraphScene.nameOf(row.id))
          }
          .getOrElse("")
      },
    ),
    // B REAL-6: VISIBLE detailed human status (individual rows) — the exact
    // shared label (graph/inspector parity via M6GraphScene.statusLabelOf);
    // live projection row only (never captured/revoked stale text); inline
    // ellipsis keeps the compact 80px row overlap-free at narrow widths.
    // Aggregate rows show NO status (the heading carries the cluster wording).
    div(
      cls := "m6-list-status",
      htmlAttr("style", StringAsIsCodec) :=
        "overflow:hidden;text-overflow:ellipsis;white-space:nowrap;",
      child.text <-- m2ProjectionVar.signal.map { state =>
        state.node(node.id)
          .flatMap(row =>
            if row.aggregateRuns.isDefined then None
            else Some(M6GraphScene.statusLabelOf(row)))
          .getOrElse("")
      },
    ),
    aggregateInfo(node.id),
    foldButton(node),
    m2ClaimBadge(node.id),
  )

  /** Aggregate count (contract §5): aggregate rows carry NO GL label and NO
   *  claim badge, but the descendant count MUST be visible in the accessible
   *  band list (the real representation). The VISIBLE text states DESCENDANTS
   *  only; aggregateActivity (clamped latestActivity) rides ONLY the numeric
   *  [data-aggregate-activity] attribute — never as a visible count/clock.
   *  Empty unless the server sent a Summary for this root. */
  private def aggregateInfo(nodeId: String): Div = div(
    cls := "aggregate-info",
    dataAttr("data-aggregate-runs") <-- m2ProjectionVar.signal.map { state =>
      if stageVar.now() == ZoomStage.Aggregate then
        state.node(nodeId).flatMap(_.aggregateRuns).map(_.toString).getOrElse("")
      else ""
    },
    dataAttr("data-aggregate-activity") <-- m2ProjectionVar.signal.map { state =>
      if stageVar.now() == ZoomStage.Aggregate then
        state.node(nodeId).flatMap(_.aggregateActivity).map(_.toString).getOrElse("")
      else ""
    },
    child.text <-- m2ProjectionVar.signal.map { state =>
      if stageVar.now() == ZoomStage.Aggregate then
        state.node(nodeId) match
          case Some(n) if n.aggregateRuns.isDefined =>
            // B REAL-8: the visible count says DESCENDANTS (not runs); the
            // numeric attrs above stay unchanged and aggregateActivity
            // (clamped latestActivity) is never described as a count/clock.
            s"${n.aggregateRuns.getOrElse(0)} descendants"
          case _ => ""
      else ""
    },
  )

  /** Per-view fold control (contract §6): a row that has children can fold;
   *  aggregate rows never fold (roots only, no subtree). */
  private def foldButton(node: NodeRecordAlias): Div = div(
    cls := "fold-control",
    hidden <-- stageVar.signal.combineWith(m2ProjectionVar.signal)
      .combineWith(folds.signal)
      .map { case (stage, state, folded) =>
        // A FOLDED node has NO children in the projection BY DESIGN, so
        // "has children in rows" alone would HIDE the very control needed
        // to UNFOLD it: can-fold even with descendants absent (folded).
        // Only aggregate rows and true leaves (never folded, no children
        // in view) hide it. The fold set is observed REACTIVELY (the
        // folded case re-evaluates the moment the fold flips).
        val hasChildren = stage != ZoomStage.Aggregate &&
          (state.rows.exists(_.parent.contains(node.id)) ||
            folded.contains(node.id))
        !hasChildren
      },
    button(
      cls := "control fold",
      dataAttr("data-action") := "fold",
      ariaText("label") <-- folds.signal.map(f =>
        if f.contains(node.id) then s"Expand children of ${node.id}"
        else s"Collapse children of ${node.id}"),
      // M7 F11: the fold CONTROL exposes aria-expanded ONLY on actual
      // foldable branches (the SAME condition as its `hidden` binding);
      // leaves + aggregate rows carry none — null drops the attribute via
      // Laminar's documented codec contract. The Enter/Space consumption and
      // the click toggle below are unchanged (branch semantics preserved).
      ariaText("expanded") <-- stageVar.signal
        .combineWith(m2ProjectionVar.signal)
        .combineWith(folds.signal)
        .map { case (stage, state, folded) =>
          val foldable = stage != ZoomStage.Aggregate &&
            (state.rows.exists(_.parent.contains(node.id)) || folded.contains(node.id))
          if !foldable then null
          else if folded.contains(node.id) then "false" else "true"
        },
      title <-- folds.signal.map(f =>
        if f.contains(node.id) then "Expand subtree" else "Fold subtree"),
      child.text <-- folds.signal.map(f => if f.contains(node.id) then "▸" else "▾"),
      onKeyDown --> ((e: dom.KeyboardEvent) =>
        if e.key == "Enter" || e.key == " " then
          // M7: the fold button CONSUMES Enter/Space (the native button
          // click toggles the fold) — stop propagation so the row's
          // Enter/Space selection handlers do NOT also act. NO
          // preventDefault: the native button click must proceed.
          e.stopPropagation()
      ),
      onClick.stopPropagation --> ((_: dom.MouseEvent) => toggleFold(node.id)),
    ),
  )

  /** Claim badge on progressive rows: same frozen selector structure as M1
   *  ([data-claim-rev] decimal text, [data-claim-owner] sibling), reading the
   *  M2 projection. Free authorized rows show their revision with no owner.
   *  AGGREGATE rows carry NO claim badge and NO label (contract §5). */
  private def m2ClaimBadge(nodeId: String): Div =
    def live[A](f: Option[NodeRecordAlias] => A): Signal[A] =
      stageVar.signal.combineWith(m2ProjectionVar.signal).map { case (stage, state) =>
        if stage == ZoomStage.Aggregate then f(None) else f(state.node(nodeId))
      }
    val revSignal = live(_.flatMap(_.claim).map(_.claimRev.toString).getOrElse(""))
    val ownerSignal = live(_.flatMap(_.claim).flatMap(_.owner).getOrElse(""))
    val ownerText = live { case None => ""
      case Some(node) => node.claim match
        case None => ""
        case Some(badge) => badge.owner match
          case None => " — free"
          case Some(owner) => s" — owned by $owner"
    }
    div(
      cls := "claim-badge",
      span(
        dataAttr("data-claim-rev") <-- revSignal,
        child.text <-- revSignal,
      ),
      span(
        dataAttr("data-claim-owner") <-- ownerSignal,
        child.text <-- ownerText,
      ),
    )

  /** M2 announcements: anchor loss, resnapshot, resolve. role=status. */
  private def m2NoticeArea: Div = div(
    cls := "notice m2-notice",
    role := "status",
    dataAttr("data-notice") <-- m2NoticeVar.signal.map(_._1),
    child.text <-- m2NoticeVar.signal.map(_._2),
  )

  private def setM2Notice(kind: String, text: String): Unit =
    m2NoticeVar.set((kind, text))

  // ------------------------------------------------------------------ M3 plant form (additive)

  /** The real plant form (browser/m3-contract.md §5): a Laminar control built
   *  by the typed ToolbarControl.Plant translation — no hardcoded HTML. The
   *  options are the SERVER's authorized choices only (never invented);
   *  submit stays disabled until allowed (choices + valid selection + no
   *  pending — bounded one pending per tab). Option controls are cached per
   *  choices-set: selection changes bind reactively and never re-create the
   *  DOM, so focus and the draft selection survive every patch. Hidden until
   *  authorized (no m3.choices, or [], or after a purge). */
  private def plantForm: Div = div(
    cls := "control plant",
    dataAttr("data-region") := "plant",
    // M8 lane E: a DECLARED read-only surface never shows the plant form
    // (fail closed even with stale state — the authorized-choices gate alone
    // is not the only defence).
    // M9 lane: on a DECLARED private surface the form ALSO requires the
    // full capability (Plant seed grant + authorized choices — the choices
    // half rides `visible`); no choices / no Plant grant => the form stays
    // closed. Frozen surfaces: byte-identical.
    hidden <-- plantState.signal
      .combineWith(model.signal)
      .map { case (s, m) =>
        m8Readonly || !s.visible || (m9PlantDeclared && !m.canPlant)
      },
    dataAttr("data-m3-workspace") <-- plantState.signal.map(_.workspace.getOrElse("")),
    dataAttr("data-m3-profile") <-- plantState.signal.map(_.profile.getOrElse("")),
    div(cls := "plant-title", "Plant a conversation"),
    // B11: visible accessible labels around the existing chip options
    // (no wire changes — chips and data-m3-* probes stay identical).
    span(cls := "m6-plant-label", "Workspace"),
    div(cls := "plant-options plant-workspaces",
      ariaText("label") := "Workspace",
      children <-- plantState.signal.map(plantWorkspaceOptions)),
    span(cls := "m6-plant-label", "Agent profile"),
    div(cls := "plant-options plant-profiles",
      hidden <-- plantState.signal.map(s => plantProfilesOf(s).isEmpty),
      ariaText("label") := "Agent profile",
      children <-- plantState.signal.map(plantProfileOptions)),
    button(
      cls := "plant-submit",
      dataAttr("data-action") := "plant-submit",
      ariaText("label") := "Plant a conversation",
      title := "Reserve one new conversation (pending until Canvas confirms)",
      "Plant",
      disabled <-- plantState.signal.map(!_.canSubmit),
      // M8 lane E: a DECLARED read-only surface never submits a plant.
      // M9 lane: a declared surface submits ONLY under the full capability
      // (the send wrapper is the frame-level backstop).
      onClick --> ((_: dom.MouseEvent) =>
        if !m8Readonly && m9PlantFormAllowed then m3Plant.submit()),
    ),
    plantStatusPanel,
  )

  /** Status panel: the author's own outcome only (the pending canonical id
   *  is author-only; a confirmed creation becomes public through the ordinary
   *  confirmed projection — the panel adds no public visibility). The
   *  display — INCLUDING the canonical id — clears on session loss (the pure
   *  machine clears `settled`; only the actor-bound pending command survives). */
  private def plantStatusPanel: Div =
    val convSignal = plantState.signal.map(_.settled.map(_.canvasId).getOrElse(""))
    val reasonSignal = plantState.signal.map(_.settled.flatMap(_.reason).getOrElse(""))
    val replayedSignal = plantState.signal.map { s =>
      if s.settled.isDefined && s.settled.exists(_.replayed) then "true"
      else if s.settled.isDefined then "false" else ""
    }
    div(
      cls := "plant-status",
      role := "status",
      dataAttr("data-m3-state") <-- plantState.signal.map(_.stateKey),
      dataAttr("data-m3-poll") <-- plantState.signal.map { s => if s.polling then "true" else "false" },
      div(cls := "plant-conversation-id",
        dataAttr("data-m3-conversation-id") <-- convSignal,
        child.text <-- convSignal),
      div(cls := "plant-reason",
        dataAttr("data-m3-reason") <-- reasonSignal,
        child.text <-- reasonSignal),
      div(cls := "plant-replayed",
        dataAttr("data-m3-replayed") <-- replayedSignal,
        child.text <-- replayedSignal),
      // M9 lane [DF-M9-LIVE-CREATE]: the EXPLICIT recheck of an
      // uncertain/failed outcome — a status LOOKUP (`m3.status`) with the
      // SAME command id, NEVER a mutation and NEVER a replant (the M9
      // worker settles the creation server-side when the lookup succeeds;
      // the ordinary confirmed projection carries it). Rendered ONLY on a
      // declared M9 surface with a terminal uncertain/failed outcome —
      // every frozen surface stays byte-identical.
      button(
        cls := "plant-option",
        dataAttr("data-action") := "m9-recheck-status",
        ariaText("label") := "Recheck creation status",
        title := "Look up this command's status (never resubmits)",
        "Recheck status",
        hidden <-- plantState.signal.map { s =>
          !m9PlantDeclared || !s.settled.exists(t =>
            t.phase == M3Phase.Uncertain || t.phase == M3Phase.Failed)
        },
        onClick --> ((_: dom.MouseEvent) => m3Plant.recheckStatus()),
      ),
    )

  /** Workspace option controls: rebuilt ONLY when the choices set changes;
   *  the selected flag binds reactively (stable element identity). */
  private def plantWorkspaceOptions(s: M3Session.State): Seq[ChildNode.Base] =
    val workspaces = s.choices.map(_.workspace).distinct
    if plantWorkspaceOptionKey != Some(workspaces) then
      plantWorkspaceOptionKey = Some(workspaces)
      plantWorkspaceOptions = workspaces.map { ws =>
        button(
          cls := "plant-option",
          dataAttr("data-m3-workspace-option") := ws,
          dataAttr("data-selected") <-- plantState.signal.map(st =>
            if st.workspace.contains(ws) then "true" else "false"),
          ariaText("pressed") <-- plantState.signal.map(st =>
            if st.workspace.contains(ws) then "true" else "false"),
          ws,
          onClick.stopPropagation --> ((_: dom.MouseEvent) => m3Plant.selectWorkspace(ws)),
        )
      }
    plantWorkspaceOptions

  /** Profile option controls for the selected workspace: rebuilt when the
   *  workspace or the profile set changes (the workspace button owns focus
   *  at that moment; the selection draft is preserved by the controller). */
  private def plantProfileOptions(s: M3Session.State): Seq[ChildNode.Base] =
    val profiles = plantProfilesOf(s)
    val key = (s.workspace, profiles)
    if plantProfileOptionKey != Some(key) then
      plantProfileOptionKey = Some(key)
      plantProfileOptions = profiles.map { p =>
        button(
          cls := "plant-option",
          dataAttr("data-m3-profile-option") := p,
          dataAttr("data-selected") <-- plantState.signal.map(st =>
            if st.profile.contains(p) then "true" else "false"),
          ariaText("pressed") <-- plantState.signal.map(st =>
            if st.profile.contains(p) then "true" else "false"),
          p,
          onClick.stopPropagation --> ((_: dom.MouseEvent) => m3Plant.selectProfile(p)),
        )
      }
    plantProfileOptions

  /** The profile set for the currently selected workspace (view helper over
   *  the pure state). */
  private def plantProfilesOf(s: M3Session.State): List[String] =
    s.workspace.map(ws => s.choices.filter(_.workspace == ws).map(_.profile)).getOrElse(Nil)

  /** Plant announcements (role=status area; [data-notice="plant"]). Terminal
   *  failed/uncertain outcomes are explicit-review notices — never an
   *  automatic retry, never a second command id. */
  private def plantNoticeText(kind: String, canvasId: Option[String]): String = kind match
    case "submitted" => "Planting: reserving one new conversation…"
    case "restored" => "Restored an outstanding plant command — checking its status…"
    case "confirmed" =>
      // L2 fix ([M5-DEMO-CREATOR-20261224-0859] decision 2): a confirmed creation is
      // AUTOMATICALLY and EXCLUSIVELY claimed by its original requesting actor at
      // revision 1 — the old "unclaimed" copy was FALSE. The claim is held UNTIL an
      // explicit owner release (never implied held AFTER a release; no reclaim by
      // replay).
      s"Plant confirmed: ${canvasId.getOrElse("(id)")} entered the shared forest, " +
        "claimed by its creator until an explicit owner release."
    case "failed" =>
      "Plant failed — kept for explicit review; it will not be retried automatically."
    case "uncertain" =>
      "Plant outcome uncertain — kept for explicit review; it will not be retried automatically."
    case "rejected-unavailable" =>
      "Plant unavailable — no further action; a corrected attempt needs a NEW command id."
    case "rejected-commandIdReuse" =>
      "Command id reuse — this id was already used with different input; a corrected retry needs a NEW command id."
    case other => s"Plant: $other."

  /** History paging buttons, built ONCE (stable element identity, no focus
   *  loss across updates — the M1 cached-control discipline). */
  private lazy val historyPagingButtons: Seq[ChildNode.Base] = Seq(
    button(
      cls := "history-paging history-more",
      dataAttr("data-action") := "history-more",
      "Older history",
      disabled <-- m2Selection.signal.map(_.isEmpty),
      onClick --> ((_: dom.MouseEvent) => historyMore()),
    ),
    button(
      cls := "history-paging history-newer",
      dataAttr("data-action") := "history-newer",
      "Newer history",
      disabled <-- m2Selection.signal.map(_.isEmpty),
      onClick --> ((_: dom.MouseEvent) => historyNewer()),
    ),
  )

  private def connectionStatus: Div = div(
    cls := "connection",
    dataAttr("data-connection") <-- model.signal.map { state =>
      state.connection match
        case Model.ConnectionState.Connected => "connected"
        case Model.ConnectionState.Connecting => "reconnecting"
        case Model.ConnectionState.Reconnecting(_) => "reconnecting"
        case Model.ConnectionState.Disconnected => "disconnected"
        case Model.ConnectionState.Refused(_) => "disconnected"
    },
    // The active subscription id (reload harness asserts uniqueness per tab).
    // On the progressive surface this is the ACTUAL M2 window subscription.
    dataAttr("data-subscription") <-- progressive.signal.combineWith(model.signal).map {
      case (active, state) =>
        if active then m2Stream.windowSubscriptionId
        else state.requested.map(_._1).getOrElse("")
    },
    child.text <-- model.signal.map { state =>
      state.connection match
        // Fixed header: the ORIGINAL dashboard pill reads "Live"; the
        // [data-connection] attribute keeps the "connected" probe value.
        case Model.ConnectionState.Connected => "Live"
        case Model.ConnectionState.Connecting => "Connecting…"
        case Model.ConnectionState.Reconnecting(attempt) => s"Reconnecting (attempt $attempt)…"
        case Model.ConnectionState.Disconnected => "Disconnected"
        case Model.ConnectionState.Refused(code) => s"Connection refused: $code"
    },
  )

  /** The server-selected layout drives every control, via the closed DSL.
   *  Controls are built ONCE per kind and reused across updates, so the DOM keeps
   *  stable element identity (no re-creation, no dropped focus). */
  private val controlCache = scala.collection.mutable.Map.empty[String, Div]

  private def cachedControl(key: String)(build: => Div): Div =
    controlCache.getOrElseUpdate(key, build)

  private def layoutToolbar: Div = div(
    cls := "toolbar",
    children <-- model.signal.map { state =>
      state.layoutVersion.flatMap(Screen.resolve) match
        case Some(screen) => screen.toolbar.controls.map(control => toolbarControl(control))
        case None => Nil
    },
  )

  /** The ADDITIVE M3 strip (browser/m3-contract.md §5), next to the M2 camera
   *  controls: hosts the typed `ToolbarControl.Plant` translation declared by
   *  the NAMED typed extension `ScreenExtensions.M3PlantToolbar`, rendered
   *  through the SAME exhaustive `toolbarControl` DSL (never a static
   *  placeholder outside it).
   *
   *  The child set is STABLE (layout-version driven, NOT plant-visibility
   *  driven): the cached Plant control mounts EXACTLY ONCE (at the first
   *  welcome) and is NEVER re-added after an unmount — the Laminar cached-node
   *  discipline (cf. the row caches prune removed nodes rather than reuse an
   *  unmounted element). Visibility is the plantForm's OWN `hidden` binding
   *  (`plant.visible`): hidden until authorized (no `m3.choices`, `[]` for
   *  rae, or after a purge); it REAPPEARS on a fresh `m3.choices` — a
   *  reconnect cycle therefore only toggles `hidden`, never re-mounts the
   *  control. The base `workspace-v1` toolbar never declares Plant (M1 frozen
   *  contract — no M1 fixture changes), so this strip is the control's single
   *  mount point; the empty strip collapses (`.toolbar` min-height 0). */
  private def m3Controls: Div = div(
    cls := "toolbar m3-controls",
    idAttr := "m3-plant",
    // The plant dock opens on request (the toolbar `open-plant` button OR
    // the graph planner tile) — never an always-expanded dock. The
    // plantForm's OWN visibility binding (`plant.visible`: authorized
    // choices only) still governs the form inside the strip.
    hidden <-- m6PlantPanelOpenSignal.map(!_),
    children <-- model.signal.map { state =>
      state.layoutVersion.flatMap(ScreenExtensions.toolbarExtension)
        .map(_.controls.map(control => toolbarControl(control))).getOrElse(Nil)
    },
  )

  private def toolbarControl(control: ToolbarControl) = cachedControl(s"toolbar:${control.toString}") {
    // Exhaustive: every closed control has a translation. The M1 layout declares none
    // of these; the M4 named extension (browser/m4-controls.md) hosts the REAL
    // controls here — no placeholders, ever.
    control match
      case ToolbarControl.Search => m4Controls.searchControl
      case ToolbarControl.WorkspaceFilter => m4Controls.workspaceControl
      case ToolbarControl.FailedOnly => m4Controls.failedOnlyControl
      // The typed Plant control is the REAL M3 plant form (contract §5) — no
      // hardcoded HTML, server-selected options only. NOTE: workspace-v1 does
      // NOT declare Plant (M1 frozen contract), so this cached Div is hosted on
      // the additive M3 strip; a future layout declaring Plant must not mount
      // the same cached node twice (build a second translation then).
      case ToolbarControl.Plant => plantForm
      // Closed-DSL integration (contract §5): the Zoom control is REAL on the
      // progressive surface (the browser-owned camera); the M1 surface keeps
      // the inert placeholder.
      case ToolbarControl.Zoom => div(
        cls := "control zoom",
        children <-- progressive.signal.map { active =>
          if !active then Seq(div("Zoom"))
          else zoomControlButtons
        },
      )
  }

  private def canvasElement = canvasTag(
    cls := "forest-canvas",
    aria.hidden := true, // the accessible list is the real representation
    // M2 path: the M1 demo surface is torn down — one primary progressive
    // view, no separate M1 canvas/list on the M2 path (contract §1).
    hidden <-- progressive.signal,
    onMountCallback(ctx => initScene(ctx.thisNode.ref)),
  )

  private def initScene(element: dom.html.Canvas): Unit =
    // One progressive view: if progressive mode is already active (HMR
    // remount under an M2 server), the M1 demo scene is NOT created.
    if progressive.now() then ()
    else
      val created = CardScene(element.asInstanceOf[js.Dynamic])
      if created.available then scene = Some(created)
    // WebGL2 unavailable or not yet sized: the accessible list is the whole
    // representation. The canvas is drawn on demand, never in a permanent loop.
    requestDraw()

  /** Schedule exactly one animation frame; idle screens cost nothing. */
  private def requestDraw(): Unit =
    if !drawScheduled then
      drawScheduled = true
      val callback: js.Function1[Double, Unit] = _ =>
        drawScheduled = false
        val state = model.now()
        scene.foreach { s =>
          s.resize(container.clientWidth.toDouble, container.clientHeight.toDouble)
          state.selection.foreach { sel =>
            val node = state.nodes.get(sel.nodeId)
            // The card reflects the server-observed state + ownership, not a static quad.
            s.drawRow(0, container.clientHeight.toDouble,
              node.map(_.state).getOrElse(""),
              node.exists(_.claim.exists(_.owner.isDefined)))
          }
        }
      animationFrame = dom.window.requestAnimationFrame(callback)

  private def nodeList: Div = div(
    cls := "node-list",
    // M2 path: torn down together with the M1 canvas (contract §1).
    hidden <-- progressive.signal,
    // Rows are keyed by node id in a persistent cache: the same element is reused
    // across updates (reactive bindings stay attached), so updates never re-create
    // rows and never drop focus. Removed nodes are pruned from the cache.
    children <-- model.signal.map { state =>
      val nodes = state.visibleNodes
      val ids = nodes.map(_.id).toSet
      rowCache.keysIterator.filterNot(ids.contains).toList.foreach(rowCache.remove)
      val rows: Seq[ChildNode.Base] = nodes.map(cachedRow)
      rows
    },
  )

  private val rowCache = scala.collection.mutable.Map.empty[String, Div]

  private def cachedRow(node: NodeRecord): Div =
    rowCache.getOrElseUpdate(node.id, cardRow(node))

  private def cardRow(node: NodeRecord) = div(
    cls := "card",
    dataAttr("data-node") := node.id,
    dataAttr("data-selected") <-- model.signal.map { state =>
      state.selection match
        case Some(sel) if sel.nodeId == node.id => "true"
        case _ => "false"
    },
    tabIndex := 0,
    role := "button",
    ariaText("label") := s"${m6CoarseLabel(node.state)} conversation ${node.id}",
    onClick --> ((_: dom.MouseEvent) => selectNode(node.id)),
    onKeyDown.filter(_.key == "Enter") --> ((_: dom.KeyboardEvent) => selectNode(node.id)),
    div(cls := "card-heading", title := node.id, node.assignment.getOrElse(node.id)),
    claimBadge(node.id),
  )

  /** The badge reflects owner and revision; a free authorized row shows its revision.
   *  LIVE projection keyed by node id: the cached row element is reused across
   *  updates, so the badge must read the CURRENT model on every emission — never the
   *  node captured at row creation — or server patches would never reach the DOM.
   *  Structure (frozen selectors, browser/contract.md §7):
   *  - [data-claim-rev] carries ONLY the revision as decimal text;
   *  - [data-claim-owner] is a separate sibling element; its attribute is the owner
   *    name and is EMPTY for a free authorized row.
   *  Every element is persistent: attribute/text bindings update in place, so the
   *  cached row never re-creates DOM and focus is never dropped. The projection
   *  reads the guarded model state (maxClaimRev / historical-receipt guards in
   *  Model), so it can never regress a newer badge. */
  private def claimBadge(nodeId: String): Div =
    val revSignal = model.signal.map { state =>
      state.nodes.get(nodeId).flatMap(_.claim).map(_.claimRev.toString).getOrElse("")
    }
    val ownerSignal = model.signal.map { state =>
      state.nodes.get(nodeId).flatMap(_.claim).flatMap(_.owner).getOrElse("")
    }
    div(
      cls := "claim-badge",
      span(
        dataAttr("data-claim-rev") <-- revSignal,
        child.text <-- revSignal,
      ),
      span(
        dataAttr("data-claim-owner") <-- ownerSignal,
        child.text <-- model.signal.map { state =>
          state.nodes.get(nodeId).flatMap(_.claim) match
            case None => ""
            case Some(badge) => badge.owner match
              case None => " — free"
              case Some(owner) => s" — owned by $owner"
        },
      ),
    )

  // ------------------------------------------------------------------ M7 open conversation
  // [M7-REOPEN-OPEN-CONVERSATION] B ancestry — "Open conversation" canvas
  // links. The trusted resolver (M7CanvasLinks, 13a4d3c9) reads the
  // #dark-forest-root bootstrap attributes (data-canvas-origin /
  // data-canvas-links) EXACTLY ONCE, before mount; `container` IS that root
  // element (Main.mount passes the root div). `demo` is derived TRUTHFULLY
  // from the app (the demo-shell marker + path gate) — never inferred from
  // ids or row data. Neither resolver nor flag is ever rebuilt per frame.
  private val m7CanvasLinks = M7CanvasLinks.fromRoot(container)
  private val m7Demo: Boolean = DemoContract.isDemoShell()

  /** M8 lane E — a tasteful, SMALL READ-ONLY status indicator: the declared
   *  read-only mode is ALWAYS clear to the viewer. It is a STATUS (never a
   *  control — no click/disabled semantics) and is rendered ONLY on a
   *  declared surface; `Nil` on every frozen surface keeps the masthead
   *  byte-identical. */
  private def m8ReadonlyStatus: Seq[ChildNode.Base] =
    if m8Readonly then
      Seq(span(
        cls := "m6-readonly-status",
        dataAttr("data-readonly-status") := "true",
        role := "status",
        "Read-only",
      ))
    else Nil

  /** B ancestry → the trusted conversation URL, or None (the honest
   *  "Conversation link unavailable." state) for EVERY no-link condition:
   *  multi-select / non-singleton, non-Live phase (Snapshot/Idle/Resyncing),
   *  missing Read grant, a DISCONNECTED session, hidden primary, aggregate
   *  scale (view-level stage guard AND a per-row aggregateRuns guard), a
   *  stale or entirely absent selected row, an inspector active-id mismatch
   *  (an m4Sel primary left stale by onSelectChild, or a model selection
   *  that does not correlate), revoked (an access-revoked purge clears
   *  m2Selection), or unresolved — the resolved M2 outcome's RAW wire
   *  conversation id is consumed ONLY on genuine correlation to the current
   *  selection, NEVER invented from a run/node id and NEVER taken from
   *  Model.Selection.conversationId (which carries a legacy nodeId
   *  fallback). Reactive by construction: it recomputes on every selection /
   *  projection / grant / connection / stage / hidden / mode / m4-selection
   *  change, so the URL clears the moment any condition flips (an
   *  access-revoked disconnect purge included; unmount disposes the signal
   *  with the view). Claim/write are NOT required — a Read-authorized
   *  selection links. */
  private lazy val m7OpenConversation: Signal[Option[(String, Boolean)]] =
    m2Selection.signal
      .combineWith(m2ProjectionVar.signal)
      .combineWith(model.signal)
      .combineWith(multiSelectModeVar.signal)
      .combineWith(stageVar.signal)
      .combineWith(m7Hidden.signal)
      .combineWith(m4Sel.signal)
      .map { case (sel, proj, modelState, multi, stage, _, m4) =>
        val selectedId = sel.map(_._1)
        // The selected row AS LOADED in the current projection: a stale or
        // entirely absent selection has NO row, and an aggregate row
        // (aggregateRuns present) is never a link target.
        val selectedRow = selectedId.flatMap(id => proj.rows.find(_.id == id))
        // FINAL fail-closed eligibility — EVERY condition must hold, else
        // None (the honest "Conversation link unavailable." state). No link
        // for a stale/absent selected row, a snapshot/aggregate view, or a
        // disconnect.
        val eligible =
          selectedId.isDefined && !multi &&
            proj.phase == M2Projection.Phase.Live &&
            modelState.canReadHistory &&
            modelState.connection == Model.ConnectionState.Connected &&
            stage != ZoomStage.Aggregate && !proj.stage.contains(ZoomStage.Aggregate) &&
            !m7Hidden.isPrimaryHidden(selectedId) &&
            selectedRow.exists(_.aggregateRuns.isEmpty) &&
            // Effective inspector active id matches the selection: m4Sel
            // tracks the claim-target selection, and EVERY activation path
            // (plain click, List/Graph row, and the inspector child via
            // activateRow) keeps its primary in step with m2Selection — so a
            // present primary must MATCH selectedId and an absent primary
            // falls back to the model selection. count <= 1 keeps it
            // single / non-multi.
            m4.count <= 1 &&
            m4.primary.forall(p => selectedId.contains(p.nodeId)) &&
            (m4.primary.isDefined ||
              modelState.selection.exists(s => selectedId.contains(s.nodeId)))
        if !eligible then None
        else
          val id = selectedId.get
          // Resolved canonical conversation id — the RAW wire conversationId
          // of the MATCHING resolved M2 outcome, NEVER
          // Model.Selection.conversationId (which carries the legacy
          // getOrElse(nodeId) fallback and is therefore NOT a trusted
          // conversation id). Consumed ONLY on genuine correlation to the
          // CURRENT selection with the row still loaded; otherwise None, so
          // M7ConversationSelection falls back to the row's own / nearest
          // ancestor linkConversation override — never invented from a
          // run/node id.
          // M8 lane E: a DECLARED read-only surface NEVER falls back to the
          // correlated resolution (a STRUCTURAL claim root — never a trusted
          // direct-link target). The target is the server-authorized own
          // link / nearest authorized loaded ancestor ONLY (geometry-only
          // rows never source; fail closed where ambiguous).
          // M9 lane: the DECLARED private surface PRESERVES the SAME exact
          // direct links (trusted attribute only) at minimum zoom — a
          // presentation feature, never a write gate.
          val trustedLinksOnly = m8Readonly || m9PlantDeclared
          val resolved =
            if trustedLinksOnly then None
            else if modelState.selection.exists(_.nodeId == id) then
              proj.resolves.valuesIterator
                .find(o => o.nodeId == id && o.status == ResolveStatus.Resolved)
                .flatMap(_.conversationId)
            else None
          val selectedSource =
            if trustedLinksOnly then
              M7ConversationSelection.readonlySource(id, proj.rows)
            else
              M7ConversationSelection.source(id, proj.rows, resolved)
          selectedSource
            .flatMap(source => m7CanvasLinks.target(source, m7Demo))
      }

  /** The M6 inspector component host (E-owned): mount-scoped instance —
   *  fresh per HMR remount, disposed with the view (its header contract).
   *  Callbacks ride the EXISTING app seams: child jumps through the guarded
   *  M2 selection; explanations through the jobs driver. */
  private lazy val m6Inspector = new M6Inspector(
    onSelectChild = id => activateRow(id, toggle = false),
    onExplain = (conv, node, seq) =>
      // M7 F3: no explanation request while the target is hidden.
      // M8 lane E: a DECLARED read-only surface never requests an
      // explanation (an m4 mutation-family frame); fail closed.
      if !m8Readonly && !m7Hidden.isHidden(node) then
        m4Jobs.requestExplain(conv, node, seq),
    // M7 F6/F7 (inspect.md §7): the hidden inspected id suppresses
    // identity/notes/copy/pinned-bar — no hidden data, no actions.
    isHidden = id => m7Hidden.isHidden(id),
    // [M7-REOPEN-OPEN-CONVERSATION] B ancestry — the trusted conversation
    // URL seam (E-owned anchor renders ONLY when a URL is supplied; the
    // default truthful-unavailable state is replaced by this wiring).
    openConversation = m7OpenConversation,
  )

  private def layoutInspector: Div = div(
    cls := "inspector",
    dataAttr("data-inspector") := "true",
    children <-- model.signal.map { state =>
      val panes: Seq[ChildNode.Base] = state.layoutVersion.flatMap(Screen.resolve) match
        case Some(screen) =>
          // Coordinator: ACTIONS (claim/release/refresh) BEFORE HISTORY —
          // the event log must never bury the guarded actions. Presentation
          // order only: the closed pane vocabulary is unchanged, and every
          // declared pane still mounts exactly once.
          val all = screen.inspector.panes
          // Both action panes declared → ONE merged compact group (the
          // claim/action triplet); a single declaration renders alone.
          val mergedActions =
            all.contains(InspectorPane.Claim) && all.contains(InspectorPane.Release)
          val ordered: Seq[InspectorPane] =
            all.filter(_ == InspectorPane.Summary)
            ++ (if mergedActions then Seq(InspectorPane.Claim)
                else all.filter(p =>
                  p == InspectorPane.Claim || p == InspectorPane.Release))
            ++ all.filter(_ == InspectorPane.History)
            ++ all.filterNot(p =>
              p == InspectorPane.Summary || p == InspectorPane.Claim ||
              p == InspectorPane.Release || p == InspectorPane.History)
          ordered.map { pane =>
            if mergedActions && pane == InspectorPane.Claim then
              m6ClaimActionsGroup(includeRelease = true)
            else inspectorPane(pane)
          }
        case None => Nil
      panes
    },
  )

  private def inspectorPane(pane: InspectorPane) = cachedControl(s"inspector:${pane.toString}") {
    pane match
    // Exhaustive: every closed pane has a translation.
    case InspectorPane.Summary =>
      // M6: the E-owned inspector component renders the run-details pane —
      // the exact `.summary` selection sentence, the frozen
      // `[data-run-info="true"]` block (Workspace/State/Activity/Badge/
      // Context/Direct/Runtime/Wait) and the direct-child/token panes.
      // Rows ride the Live-gated window truth (orderedRowsCache).
      m6Inspector.summary(
        model.signal,
        m4Sel.signal,
        m2ProjectionVar.signal.map(_ => orderedRowsCache),
      )
    case InspectorPane.History =>
      // M6: the E-owned history pane — frozen `[data-history-row]` rows,
      // the guarded explain seam (data-event-seq / data-conversation-id on
      // approved rows only) and the INDEPENDENT paging buttons passed
      // through unchanged (stable element identity, no focus loss). The
      // paging buttons self-disable without an M2 selection, so the M1
      // surface renders them inert (the old progressive gate suppressed
      // them there — no action can fire either way).
      m6Inspector.history(model.signal, historyPagingButtons, m4CapabilitiesVar.signal)
    case InspectorPane.Claim =>
      // Claim-only layouts: the compact action group WITHOUT release (the
      // both-panes layout is merged into ONE group by layoutInspector).
      m6ClaimActionsGroup(includeRelease = false)
    case InspectorPane.Release =>
      // Release-only layouts: the single release action in the same compact
      // toolbar class.
      div(cls := "actions m6-claim-actions", m7Claims.releaseButton)
  }

  private def m6ClaimActionsGroup(includeRelease: Boolean): Div =
    cachedControl(s"inspector:claim-actions:$includeRelease") {
      // M7 F4: the sibling-owned controls own the triplet + frozen
      // selectors + disabled bindings; ForestApp keeps the cached group
      // shape and class.
      m7Claims.actionsGroup(includeRelease)
    }


  private def noticeArea: Div = div(
    cls := "notice",
    role := "status",
    child.text <-- model.signal.map(_.notice.getOrElse("")),
  )

  // ------------------------------------------------------------------ M2 behavior (additive)

  /** Progressive mode activated by `m2.supported`: attach the real camera
   *  input and request the first bounded window. The bounded M1 fallback
   *  timer (if any) is cancelled: progressive mode owns the surface. */
  private def onM2Activated(support: M2Stream.Support): Unit =
    if m1FallbackTimer != null then clearTimeout(m1FallbackTimer)
    m1FallbackTimer = null
    progressive.set(true)
    savedCamera.foreach { cam =>
      val restoredCamera = Camera(cam.scale, cam.offsetX, cam.offsetY)
      cameraVar.set(restoredCamera)
    }
    // Normalize old aggregate bookmarks before even the first watch. Give
    // the camera the same starting stage so zooming back in restores details.
    val previousStage = savedCamera.flatMap(cam => ZoomStage.fromWire(cam.stage))
      .getOrElse(stageVar.now())
    stageVar.set(ForestCameraInput.settledStage(cameraVar.now().scale, previousStage,
      m8Readonly || m9PlantDeclared))
    if savedFolds.nonEmpty then folds.set(savedFolds.take(64))
    // Fresh window activation (switch/profile): the graph bridge starts
    // clean — no stale geometry/rows/camera from a previous view.
    m6Window.clear()
    cameraInput = Some(new ForestCameraInput(
      element = progressiveRegionEl.getOrElse(container),
      initial = cameraVar.now(),
      initialStage = stageVar.now(),
      // M9 lane: the DECLARED private surface PRESERVES the M8 retained
      // individual nodes at minimum zoom (a presentation feature — not
      // write gating).
      keepIndividualNodes = m8Readonly || m9PlantDeclared,
      onCamera = cam => {
        cameraVar.set(cam)
        m7Zoom.syncFromScale(cam.scale)
        motionVar.set(if cameraInput.exists(_.isReducedMotion) then "reduced" else "normal")
        requestProgressiveDraw()
      },
      onStageChange = stage => onM2StageChange(stage),
      onViewportChanged = () => { maybeRefetchWindow(); requestProgressiveDraw() },
      onPanEnd = (_, _) => maybeRefetchWindow(),
      // Pan clamping: graph mode uses the ACTUAL placed graph extent
      // (M6Window.bounds — compressed branches, slot extent as the
      // pre-first-draw fallback); the explicitly open list mode clamps
      // against the real compact 80px slot extent. The reader can never
      // drag into blank space; the hasMore-gated refetch extends it.
      contentBounds = () =>
        val slotExtent =
          val count = renderRowsCache.length
          if count <= 0 then None
          else
            val pitch = ForestLayout.RowHeight + ForestLayout.RowGap
            Some((0.0, ForestLayout.CardWidth,
              windowOriginY, windowOriginY + (count - 1).toDouble * pitch))
        if m6GraphDefault then m6Window.bounds.orElse(slotExtent)
        else slotExtent,
      // The honest per-row distance for the edge/refetch heuristics: the
      // graph metrics step (compressed branches) in graph mode; the real
      // compact 80px slot pitch in the explicitly open list mode.
      rowPitch = () =>
        if m6GraphDefault then m6Window.pitch
        else ForestLayout.RowHeight + ForestLayout.RowGap,
      // Every gesture coordinate uses the ACTUAL canvas rect (never the
      // region box or the mount container).
      surface = () => progressiveCanvasEl,
    ))
    // The data-motion probe must reflect the REAL prefers-reduced-motion
    // state: register the change callback and seed the current value at
    // attach — motionVar must not sit at its initial "normal" until the
    // first camera move.
    cameraInput.foreach(_.onReducedMotionChange(reduced => {
      motionVar.set(if reduced then "reduced" else "normal")
      // M7 RESTORE-FOLDS: the change re-draws — an in-flight fold snaps on
      // the next frame under reduced motion (and resumes under normal).
      requestProgressiveDraw()
    }))
    cameraInput.foreach(_.attach())
    m7Zoom.syncFromScale(cameraVar.now().scale)
    cameraInput.foreach(ci =>
      motionVar.set(if ci.isReducedMotion then "reduced" else "normal"))
    // ONE progressive view: release the M1 demo GL scene on activation (the
    // M1 canvas/list are hidden; their GPU objects must not linger).
    if animationFrame != -1 then dom.window.cancelAnimationFrame(animationFrame)
    animationFrame = -1
    scene.foreach(_.dispose())
    scene = None
    // TRUE view locator first (UiState v5): the top visible row at save time
    // and its ACTUAL app-world Y restore the SAME view — a user-selected card
    // is NOT a viewport anchor (anchoring there jumped the selection to
    // worldTop and flipped presence across the remount). Legacy fallbacks:
    // the saved selection, then the current selection; without any anchor the
    // window is the TOP window (origin 0, the TOP stays at the top).
    val anchor = savedViewAnchor.map(_._1)
      .orElse(savedSelection.map(_._1))
      .orElse(m2Selection.now().map(_._1))
    // Respect the server-advertised row budget (contract §8: before+after ≤ 499).
    val rows = math.max(1, math.min(WindowRowsBefore, support.maxRows / 2))
    anchorVar.set(anchor)
    // App-continuous coordinates: the saved locator keeps the anchor at its
    // SAVED app world position (the selection is never used as the ref when a
    // locator exists — an on-screen selected card must not jump to the top).
    setWindowOrigin(0.0)
    prevRows = Nil
    pendingRefApp = savedViewAnchor match
      case Some((refId, refAppY)) => Some((refId, refAppY))
      case None => anchor.map(id => (id, -cameraVar.now().offsetY))
    m2Stream.watchWindow(anchor, rows, rows, WindowDepth, stageVar.now(), folds.now())
    requestProgressiveDraw()

  /** NewRoots signal (actual offscreen count from the server): the indicator
   *  COUNTS ONLY — the camera is NEVER shifted by the count (a deep watch's
   *  visible slots do not move on insertion). The position compensation
   *  happens in the replacement-window rebase, from the ACTUAL stable-ID
   *  position delta (contract §4). At the top the new root simply becomes the
   *  top — no shift, no count. */
  private def onM2NewRoots(count: Int): Unit =
    val scrolled = -cameraVar.now().offsetY > 1.0
    if scrolled then newRootCount.update(_ + count)

  /** Anchor loss: use the server neighbor when given; otherwise compute the
   *  ACTUAL nearest visible row (deterministic fallback) and RE-ANCHOR there —
   *  a real recovery watch, not just an announcement. */
  private def onM2AnchorLost(anchor: String, neighbor: Option[String]): Unit =
    val nearest = neighbor.orElse {
      val rows = renderRowsCache
      if rows.isEmpty then None
      else
        val range = m6GraphRange(cameraVar.now(), viewportHeight, rows.length)
        rows.slice(range.from, range.until).headOption
          .orElse(rows.headOption)
          .map(_.id)
    }
    nearest.foreach { id =>
      anchorVar.set(Some(id))
      lastWatchKey = None // the lost anchor's key must not coalesce recovery
    }
    setM2Notice("anchor-lost",
      s"Anchor $anchor is no longer retained. Nearest visible: ${nearest.getOrElse("none")}.")
    maybeRefetchWindow(nearest, force = true)

  /** Settled stage transition (hysteresis already applied): the window is
   *  REPLACED by an advanced-generation watch — there is no same-generation
   *  stage frame (contract §2). The watch key carries stage + global anchor +
   *  folds, so a settled change always produces a distinct key — no local
   *  region reset is needed (and none can get stuck after a replacement). */
  private def onM2StageChange(stage: ZoomStage): Unit =
    stageVar.set(stage)
    // M7 RESTORE-FOLDS: a settled stage change replaces the window — cancel
    // any in-flight fold intent/anchor immediately.
    m6Window.cancelFold()
    // M7: aggregate KEEPS the authorized planner (prior DOM-tile parity —
    // all GRAPH scales); the renderer gates identically via plannerEnabled,
    // so onScreen rides ONLY the painted-frame intersection (no transient
    // false/true fight across camera publishes).
    // Aim to keep the row under the pointer visible: it becomes the anchor.
    // The pointer position is the LATEST recorded one (never stale).
    val pointerAnchor = cameraInput.flatMap(_.lastPointerScreen).flatMap { case (_, py) =>
      val cam = cameraVar.now()
      val worldY = py / cam.scale - cam.offsetY // app world Y at the pointer
      val localY = worldY - windowOriginY       // window-local world Y
      val idx = ForestLayout.nearestRow(localY, renderRowsCache.length)
      renderRowsCache.slice(idx, idx + 1).headOption.map(_.id)
    }
    // An aggregate-cluster zoom in flight anchors exactly at the clicked root.
    val anchor = pendingClusterAnchor.orElse(pointerAnchor)
    pendingClusterAnchor = None
    // A settled stage change ALWAYS replaces the window (the stage shapes the
    // window) — force it even without a pointer/cluster anchor.
    maybeRefetchWindow(anchor, force = true)
    requestProgressiveDraw()

  /** Coalesced window refetch. Trigger (any of):
   *  - an explicit anchor override (stage change, cluster zoom, anchor-loss
   *    recovery);
   *  - the top visible row has moved [[BandRows]] away from the LAST
   *    refetch's anchor — band distance measured from the committed anchor
   *    (stable while panning), so a refetch fires once per band crossed, down
   *    AND back up, across arbitrarily many generations;
   *  - the viewport is within [[EdgeMarginRows]] of a window edge AND the
   *    server says more rows exist in that direction (hasMore gate — never
   *    refetch into a known edge).
   *  The key carries the GLOBAL anchor id + fold hash — never a local region
   *  that resets after each replacement (the old stuck-key failure mode).
   *  `force` bypasses the distance/edge gate for transitions that MUST
   *  replace the window (settled stage change, fold toggle, anchor loss). */
  private def maybeRefetchWindow(anchorOverride: Option[String] = None, force: Boolean = false): Unit =
    if m2Stream.isActive then
      val rows = renderRowsCache
      if rows.nonEmpty then
        val cam = cameraVar.now()
        // The ACTUAL graph range (M6Window: compressed branches) drives the
        // edge-margin/band heuristics — the linear slot range would
        // mis-place the bands on a compressed graph.
        val range = m6GraphRange(cam, viewportHeight, rows.length)
        val topIdx = range.from
        val topId = rows.slice(range.from, range.until).headOption
          .map(_.id).orElse(rows.headOption.map(_.id))
        // Band distance from the LAST refetch's anchor (the committed anchor
        // only moves when a refetch commits — panning never re-triggers per
        // row, and rapid reversals cost nothing).
        val anchorIdx = anchorVar.now()
          .flatMap(id => Some(rows.indexWhere(_.id == id)))
          .filter(_ >= 0).getOrElse(0)
        val moved = math.abs(topIdx - anchorIdx)
        val st = m2ProjectionVar.now()
        val nearTop = topIdx <= EdgeMarginRows
        val nearBottom = range.until >= rows.length - EdgeMarginRows
        // While a jump-to-top is in flight, the pan/edge triggers are
        // suppressed (the animation would otherwise re-watch every tick);
        // explicit overrides (stage change, cluster zoom, anchor loss) still
        // pass through.
        val wantRefetch = anchorOverride.isDefined || force
          || (!topPending && (moved >= BandRows
            || (nearTop && st.hasMoreBefore.contains(true))
            || (nearBottom && st.hasMoreAfter.contains(true))))
        if wantRefetch then
          val newAnchor = anchorOverride.orElse(topId)
          val key = (ZoomStage.wireKey(stageVar.now()), newAnchor, folds.now().hashCode)
          if Some(key) != lastWatchKey then
            lastWatchKey = Some(key)
            anchorVar.set(newAnchor)
            // Continuity is handled by rebaseOrigin on arrival (the anchor
            // keeps its app world position via its stable-ID slot delta) — no
            // reference capture needed here.
            m2Stream.watchWindow(newAnchor, WindowRowsBefore, WindowRowsAfter, WindowDepth,
              stageVar.now(), folds.now())

  /** Projection update: server DFS order preserved, replacement-window origin
   *  update (app-continuous coordinates), guarded resolve pins, history
   *  mirroring, scene refresh. Rows are published to Laminar BEFORE the
   *  signal fires (the band list must never read a stale cache). */
  private def onM2Projection(state: M2Projection.State): Unit =
    val gen = state.window.map(_._2)
    val genChanged = gen.isDefined && gen != lastWindowGen
    // Server DFS order is PRESERVED by slot; aggregate renders roots only
    // (no claim, no label). The client never re-sorts the page globally.
    val newRows = M2Projection.renderedRows(state)
    // GENERATION REPLACEMENT: retain the PREVIOUS scene until the replacement
    // is READY — no blank seam and NO mixing of old + new geometry (the
    // retained stale rows are replaced atomically at ready by the
    // projection). The INITIAL window (no previous scene) publishes its rows
    // ATOMICALLY at ready as well (see initialWindowPending below — the
    // snapshot parts are replaced by the ready set anyway). `prevRows`/
    // `lastWindowGen` are from the last LIVE publication, so a re-watch/
    // resubscribe of a NEW generation with a retained scene is correctly
    // treated as a replacement.
    val replacementInFlight =
      genChanged && prevRows.nonEmpty && state.phase == M2Projection.Phase.Snapshot
    // The INITIAL window (no previous scene) publishes its rows ATOMICALLY at
    // LIVE only: the snapshot parts are replaced by the ready set anyway
    // (onReady keeps EXACTLY the generation-placed ids — the projection's
    // atomic baseline install), so a mid-snapshot publication would flash
    // half-applied rows on a just-activated surface and race any reader
    // that sees rows mounted while the phase probe still reads snapshot.
    // A retained scene (prevRows.nonEmpty) keeps its previous rows through
    // a replacement snapshot (no blank seam) — that path is unchanged.
    val initialWindowPending =
      prevRows.isEmpty && state.phase != M2Projection.Phase.Live
    if !replacementInFlight && !initialWindowPending then orderedRowsCache = newRows // BEFORE publication (Laminar reads the cache)
    // M4-B4: the server applies the `view` filter and returns context
    // ancestors as real rows, so the rendered list IS the window — every
    // layout consumer (band list, GL frame, rebase, locator) reads the same
    // fresh, server-ordered list. No client-side re-filtering.
    //
    // GEOMETRY PAINTS PROGRESSIVELY (M4-Y2): renderRowsCache is the GL/layout
    // source and advances with EVERY current-generation snapshot chunk, so the
    // canvas paints the visible geometry at the FIRST chunk (the plan's "paint
    // the visible part immediately") instead of waiting for the atomic Live
    // publication. The ACCESSIBLE band list reads orderedRowsCache, which stays
    // Live-gated (initialWindowPending above): the initial interactive tree
    // publishes atomically at Live, never half-applied mid-snapshot. A
    // replacement (replacementInFlight) RETAINS the previous scene in BOTH
    // caches (no blank seam, no old/new mixing) — unchanged. Current-generation
    // only: newRows is always the live state's window, never a stale gen.
    if !replacementInFlight then renderRowsCache = newRows
    else renderRowsCache = orderedRowsCache
    // Origin rebase BEFORE publication: the reactive re-render triggered by
    // m2ProjectionVar.set reads windowOriginY for the app-continuous row
    // positions — rebasing AFTER set would publish a stale, WRONG accessible
    // slice. The reference row keeps its app world position (the origin moves
    // with it); content stays continuous and the camera never snaps back.
    if state.phase == M2Projection.Phase.Live then
      if genChanged then
        lastWindowGen = gen
        // A re-watch/baseline NEVER carries a new-root hint: a fresh window's
        // roots are not "newly arrived" (no initial-baseline/re-watch false
        // positives). Only same-generation live Upserts accumulate hints.
        pendingInWindowNewRoots = Set.empty
      rebaseOrigin(renderRowsCache, state.hasMoreBefore)
      prevRows = renderRowsCache
      // Roots that NEWLY ARRIVED via an in-window Upsert and sit ABOVE the
      // visible range: the server's NewRoots counts only roots OUTSIDE the
      // extended page, so these (inside the retained scrolled window) are
      // counted here — disjoint, no double count. Viewport is browser-side;
      // counted ONLY when scrolled (never at the top, never compensated).
      // renderRowsCache/windowOriginY are already FRESH (rebase ran above).
      if pendingInWindowNewRoots.nonEmpty then
        val above = ForestLayout.countNewRootsAboveViewport(
          pendingInWindowNewRoots, renderRowsCache.map(_.id),
          localCamera(cameraVar.now()), viewportHeight,
          scrolled = -cameraVar.now().offsetY > 1.0)
        if above > 0 then newRootCount.update(_ + above)
        pendingInWindowNewRoots = Set.empty
    // M4: the selection-hidden notice and the roving-focus seed follow the
    // fresh rendered rows (original reconcileSelection timing).
    announceSelectionHidden()
    // M7 F3: remember the fresh rows, then AUTHORITATIVE hidden reconcile
    // (filter membership only — eviction stays offscreen-valid §9.3).
    // `m2ProjectionVar` still holds the PREVIOUS state here.
    m7Hidden.remember(renderRowsCache)
    m7Hidden.reconcileConfirmed(m4Sel.now().selectedIds, renderRowsCache,
      M2Projection.renderedRows(m2ProjectionVar.now()), m4Filters.now())
    // M7 F3: pending Reveal — the pin renders again at LIVE: bounded
    // camera pan + focus (revealRow), announced; the warning clears.
    m7PendingReveal.foreach { id =>
      if state.phase == M2Projection.Phase.Live && renderRowsCache.exists(_.id == id) then
        m7PendingReveal = None
        orderedRowsCache.indexWhere(_.id == id) match
          case idx if idx >= 0 => revealRow(idx, announce = true)
          case _ => ()
        setM4Notice("selection", s"Revealed the selected run $id.")
    }
    ensureRowFocus()
    // Retained band admission (bounded 32 MiB cache; overlap reuse).
    admitBands()
    m2ProjectionVar.set(state)
    // Late-resolve guard: an outcome is applied AT MOST ONCE per command and
    // ONLY while it still correlates to the current selection; stale
    // correlations are dropped (contract §9.3). The resolved target feeds the
    // SAME inspector, selection and command path as M1 — even when the card
    // is OFFSCREEN (evicted or never rendered): the pin and command target
    // persist (contract §9.3).
    val currentSel = m2Selection.now().map(_._1)
    for
      (commandId, requestedNode) <- pendingResolves
      outcome <- state.resolves.get(commandId)
      if currentSel.contains(requestedNode) && outcome.nodeId == requestedNode
         && !resolveOutcomes.contains(commandId)
    do
      pendingResolves = pendingResolves.filterNot(_._1 == commandId)
      resolveOutcomes += commandId
      val isRestore = restoreCommands.contains(commandId)
      val isRefresh = refreshCommands.contains(commandId) || isRestore
      refreshCommands -= commandId
      restoreCommands -= commandId
      // MONOTONIC refresh-gate correlation (contract §9.3): a refresh outcome
      // commits the pin and RE-OPENs the Claim/Release gate ONLY while it is
      // still the CURRENT gate — same node AND same command id. A response
      // superseded by a newer refresh or by a deliberate re-selection is
      // dropped ENTIRELY: it can neither move the pin nor re-open the gate.
      val isRefreshOutcome = isRefresh && !isRestore
      val gateIsCurrent = isRefreshOutcome &&
        refreshGate.now().contains((outcome.nodeId, commandId))
      val isStaleRefresh = isRefreshOutcome && !gateIsCurrent
      if isStaleRefresh then
        ()
      else
        outcome.status match
          case ResolveStatus.Resolved =>
            // M9 lane [DF-M9-LIVE-CREATE]: the AUTHORITATIVE M9 store
            // exposes the exact child on resolve AND on the window; the
            // client NEVER silently substitutes a cached row badge or a
            // root for a different resolved conversation or a newer
            // revision — the frozen resolve facts ride verbatim, and a
            // resolve/row mismatch FAILS CLOSED in the claim policy
            // (M9PlantSurface.resolveMismatch -> the M7 targetMismatch
            // ladder) while the explicit Refresh ladder stays.
            val conversationId = outcome.conversationId.getOrElse(outcome.nodeId)
            val observed = outcome.observed
            // An EXPLICIT refresh advances the pin ONLY when strictly newer; a
            // RESTORE outcome preserves the EXACT saved revision (even when the
            // live revision increased); a plain selection pins the observed.
            val stale = isRefresh && !isRestore &&
              ((m2Selection.now().flatMap(_._2), observed.map(_.claimRev)) match
                case (Some(pin), Some(rev)) => darkforest.wire.Counter.compare(pin, rev) > 0
                case _ => false)
            if !stale then
              val pin = if isRestore then restorePin else None
              m2Selection.set(Some((outcome.nodeId, pin.orElse(observed.map(_.claimRev)))))
              val node = orderedRowsCache.find(_.id == outcome.nodeId)
              model.update(Model.applyResolvedTarget(_, outcome.nodeId, node,
                conversationId, observed, pin))
              requestDraw()
            if gateIsCurrent then refreshGate.set(None) // refresh settled: RE-OPEN gate
          case ResolveStatus.Unavailable =>
            if gateIsCurrent then refreshGate.set(None)
            // Claim stays disabled; no phantom selection. Clear the M2
            // selection AND the shared M1 model selection ATOMICALLY: leaving
            // model.selection set would RE-ENABLE Claim/Release on the
            // pre-refresh pin the moment the gate re-opens.
            m2Selection.set(None)
            model.update(_.copy(selection = None))
            setM2Notice("resolve", s"${outcome.nodeId} is not available for claiming.")
    // Bounded resolve bookkeeping (contract §9.4: no unbounded maps).
    if pendingResolves.length > 64 then pendingResolves = pendingResolves.takeRight(64)
    if resolveOutcomes.size > 256 then resolveOutcomes.clear()
    // Bound the command-id SETS to the live pending window: an outcome that
    // is never processed (guard-dropped, superseded by a re-selection, or
    // evicted from pendingResolves) would otherwise leak its id into
    // refreshCommands/restoreCommands forever.
    val livePendingIds = pendingResolves.map(_._1).toSet
    refreshCommands = refreshCommands.intersect(livePendingIds)
    restoreCommands = restoreCommands.intersect(livePendingIds)
    // Mirror the selected node's history page into the inspector rows
    // (bounded: Model.putHistory evicts oldest node pages, caps rows) and
    // refresh the paging-cursor cache from the RECEIVED page (the projection
    // purges pages on each request's re-begin — per-request generation).
    m2Selection.now().foreach { case (nodeId, _) =>
      M2Projection.historyPage(state, nodeId).foreach { page =>
        model.update(s => Model.putHistory(s, nodeId, page.rows))
        page.cursor match
          case Some(c) => lastHistoryCursor = Some((nodeId, c))
          case None =>
            if lastHistoryCursor.exists(_._1 == nodeId) then lastHistoryCursor = None
      }
    }
    // Restore the saved selection once the baseline is live (HMR/remount):
    // the SAVED pinned revision is restored EXACTLY — never recaptured by a
    // reselect or a reset, EVEN WHEN the live revision increased and EVEN
    // WHEN the selected card is not in the current page (the resolve works
    // offscreen; only an explicit refresh may advance the pin).
    if !m2Restored && state.phase == M2Projection.Phase.Live then
      m2Restored = true
      savedSelection.foreach { case (nodeId, savedRev) =>
        val row = orderedRowsCache.find(r => r.id == nodeId || r.conversation.contains(nodeId))
        restorePin = savedRev
        val targetId = row.map(_.id).getOrElse(nodeId)
        m2Selection.set(Some((targetId, savedRev.orElse(row.flatMap(_.claim).map(_.claimRev)))))
        // B12: auto-restore of a saved selection opens the inspector
        // (state-based trigger — an explicit collapse is respected).
        m6AutoOpenDetails()
        if m2Stream.isActive then
          m2ResolveCounter += 1
          val commandId = s"m2resolve-$m2ResolveCounter"
          pendingResolves = (pendingResolves :+ (commandId, targetId)).takeRight(64)
          restoreCommands += commandId // preserves the EXACT saved pin
          m2Stream.resolve(targetId, commandId)
          m2Stream.requestHistory(targetId, None, HistoryPageSize)
      }
    requestProgressiveDraw()

  /** Viewport height in CSS px: the ACTUAL canvas rect when mounted (never
   *  the mount container), so row bounds, gestures and hit rects match the
   *  drawn surface. */
  private def viewportHeight: Double =
    progressiveCanvasEl match
      case Some(canvas) =>
        val rect = canvas.getBoundingClientRect()
        if rect.height > 0 then rect.height else math.max(1, container.clientHeight).toDouble
      case None => math.max(1, container.clientHeight).toDouble

  /** The camera translated into window-local coordinates: rows live at
   *  slot·pitch, while the app-coordinate camera carries the window origin.
   *  Row-range computations (visibleRange) run on the LOCAL camera. */
  private def localCamera(cam: Camera): Camera =
    Camera(cam.scale, cam.offsetX, cam.offsetY + windowOriginY)

  /** The visible row range for the refetch/viewport heuristics: the ACTUAL
   *  graph range (M6Window — compressed branches; indexes into the LAST
   *  drawn rows) while the M6 graph bridge is the renderer; the linear slot
   *  range is the fallback branch (pre-first-draw / non-M6). All callers
   *  pass the APP camera; the fallback converts to window-local. */
  private def m6GraphRange(appCam: Camera, height: Double, count: Int): ForestLayout.Range =
    if m6GraphDefault then m6Window.visibleRange(appCam, height, count)
    else ForestLayout.visibleRange(localCamera(appCam), height, count).visible

  /** Bounded visible stable-ID locator + the anchor row's ACTUAL app-world Y
   *  (UiState v5): persisted SEPARATELY from the pinned selection so the
   *  remount restores the SAME camera/true anchor/offset — never a
   *  selection-anchored jump. IDs + numbers only; no whole rows. */
  private def viewLocatorNow(): Option[UiState.SavedViewAnchor] =
    if !progressive.now() || renderRowsCache.isEmpty then None
    else
      val ids = renderRowsCache.map(_.id)
      val range = m6GraphRange(cameraVar.now(), viewportHeight, ids.length)
      val visibleIds = ids.slice(range.from, range.until).take(16)
      val worldTop = -cameraVar.now().offsetY
      val slotPitch = ForestLayout.RowHeight + ForestLayout.RowGap
      if m6GraphDefault then
        // Graph locator (H): the top-nearest PLACED node + its ACTUAL world
        // center — the exact anchor the bridge's rebase retains (the linear
        // slot pitch is NOT valid for compressed branches).
        m6Window.nearestAnchor(cameraVar.now()) match
          case Some((anchorId, appWorldY)) =>
            Some(UiState.SavedViewAnchor(anchorId, appWorldY, worldTop,
              (anchorId +: visibleIds).distinct.take(16)))
          case None =>
            // Before the first draw: the honest slot-locator fallback.
            ForestLayout.viewAnchorOf(ids, range.from, range.until,
              windowOriginY, slotPitch, 16)
              .map { case (a, y, v) => UiState.SavedViewAnchor(a, y, worldTop, v) }
      else
        // Compact path (list mode): the linear slot locator, unchanged.
        ForestLayout.viewAnchorOf(ids, range.from, range.until,
          windowOriginY, slotPitch, 16)
          .map { case (a, y, v) => UiState.SavedViewAnchor(a, y, worldTop, v) }

  /** App-continuous origin rebase — runs on EVERY Live projection update
   *  (generation replacement, resubscribe, AND in-generation patches).
   *  The camera is NEVER shifted (worldTop stays monotonic); instead the
   *  window ORIGIN moves so the anchor row keeps its app world position —
   *  content stays continuous with no blank seams and no snap-back:
   *  - a pending jump-to-top (anchor=None) puts slot 0 at app 0 (TOP at top);
   *  - the INITIAL window (prevRows empty) places the saved anchor at the
   *    restored view position (pendingRefApp captures it at activation);
   *  - every CONTINUATION update moves the origin by the anchor's ACTUAL
   *    stable-ID slot delta (old vs new world slot, patches included), so the
   *    anchor — and every overlapping row — stays at its screen position;
   *  - an anchor LOST from the window keeps the origin (the nearest-fallback
   *    recovery watch re-anchors and continues from there);
   *  - a genuine NONEMPTY aggregate (roots-only) <-> individual representation
   *    crossing NEVER applies the cross-family slot delta: the two slot
   *    families are incomparable. A fully-loaded window including the TRUE top
   *    returns to the canonical origin 0; a scrolled window preserves its
   *    position (no blind jump to top). */
  private def rebaseOrigin(newRows: List[NodeRecordAlias],
      hasMoreBefore: Option[Boolean]): Unit =
    val pitch = ForestLayout.RowHeight + ForestLayout.RowGap
    // M7 combined-r1: representation-crossing detection — the REAL rows'
    // `aggregateRuns` flag (the SAME signal the M6Window bridge uses for its
    // complementary generic-compensation fix), NEVER the requested stage.
    // Aggregate (roots-only) and individual rows carry INCOMPARABLE slot
    // indices, so a cross-family (oldSlot-newSlot)*pitch is NOT a continuity
    // offset (it displaced the origin: r4 at the top instead of r1 after a
    // returned Home/End/Reset).
    val crossing = prevRows.nonEmpty && newRows.nonEmpty &&
      prevRows.exists(_.aggregateRuns.isDefined) !=
        newRows.exists(_.aggregateRuns.isDefined)
    if topPending then
      topPending = false
      setWindowOrigin(0.0) // top window: slot 0 at app 0 (top stays top)
    else if crossing then
      // Never apply the cross-family delta: canonical origin 0 for a
      // fully-loaded window including the TRUE top (hasMoreBefore == false);
      // a scrolled window PRESERVES windowOriginY (no blind jump to top).
      if hasMoreBefore == Some(false) then setWindowOrigin(0.0)
    else
      anchorVar.now().foreach { id =>
        if prevRows.isEmpty then
          // INITIAL window: the saved anchor keeps the restored view position.
          pendingRefApp.foreach { case (refId, refAppY) =>
            if refId == id then
              val newSlot = newRows.indexWhere(_.id == refId)
              if newSlot >= 0 then setWindowOrigin(refAppY - newSlot.toDouble * pitch)
          }
          pendingRefApp = None
        else
          // Continuation (replacement / resubscribe / patch): the anchor keeps
          // its app world position by moving the origin with its slot delta.
          val oldSlot = prevRows.indexWhere(_.id == id)
          val newSlot = newRows.indexWhere(_.id == id)
          if oldSlot >= 0 && newSlot >= 0 && oldSlot != newSlot then
            // At the TOP a new root sliding in must BECOME the new top: origin
            // compensation for an insertion ABOVE the anchor (newSlot >
            // oldSlot) would push that fresh row above the viewport and hide
            // it (the m2-stream-recovery tail never appearing at top). At the
            // top the origin stays put so the new root appears exactly once;
            // a stable anchor is preserved only at scrolled offsets.
            val atTop = -cameraVar.now().offsetY <= 1.0
            if !(atTop && newSlot > oldSlot) then
              setWindowOrigin(windowOriginY + (oldSlot - newSlot).toDouble * pitch)
      }

  /** Admit the current window rows into the bounded retained band cache
   *  (core RetainedBands: furthest-first eviction under 32 MiB). */
  private def admitBands(): Unit =
    val rows = orderedRowsCache
    if rows.nonEmpty then
      val stage = stageVar.now()
      val region = lastWatchKey.map(k => k._2.getOrElse("top")).getOrElse("top")
      val bytes = darkforest.screen.m2.RetainedBands.estimateListBytes(
        rows.map(n => (n.id, m6ProofBytes(n.assignment.getOrElse("")), m6ProofBytes(n.badge))))
      val band = darkforest.screen.m2.RetainedBands.Band(
        darkforest.screen.m2.RetainedBands.BandKey(stage,
          darkforest.screen.m2.BandKind.Geometry, region),
        rows.map(_.id), bytes, distance = 0)
      val (after, _) = darkforest.screen.m2.RetainedBands.admit(bandCache, band)
      bandCache = after

  /** Access revoked: purge all progressive data and close the region. */
  private def onM2Purged(): Unit =
    progressive.set(false)
    cameraInput.foreach(_.detach())
    cameraInput = None
    motionVar.set("normal")
    progressiveScene.foreach(_.dispose())
    progressiveScene = None
    // The graph bridge resets with the purged window (no stale geometry).
    m6Window.clear()
    // B15: the purged region recreates its canvas on re-authorization —
    // drop the observer here too (reattach happens at canvas mount).
    if m6CanvasResizeObserver != null then
      scala.util.Try(m6CanvasResizeObserver.disconnect())
      m6CanvasResizeObserver = null
    m2ProjectionVar.set(M2Projection.State())
    orderedRowsCache = Nil
    // M4: selection pins, the filtered render list and any live marquee
    // gesture are view data bound to the purged projection — gone. The
    // filter SET itself is view-private state with no row data (it survives;
    // the workspace exclusions reference authorized names only).
    renderRowsCache = Nil
    m4Sel.purge()
    // M7 F3: the hidden-selection warning + pending reveal are view data
    // bound to the purged window — gone (no revoked identity leaks).
    m7Hidden.clear()
    m7PendingReveal = None
    // M7 RESTORE-FOLDS: purge revokes the projection — cancel any in-flight
    // fold intent/anchor (never retain revoked geometry).
    m6Window.cancelFold()
    focusedRowId.set(None)
    m4Sel.setFocusIndex(-1)
    pendingFocusId = None
    pendingFocusAttempts = 0
    marqueeModeVar.set(false)
    multiSelectModeVar.set(false)
    lastRootCount = 0
    newRootCount.set(0)
    pendingInWindowNewRoots = Set.empty
    m2Selection.set(None)
    // Purge the SHARED model too: resolved targets, pins and history pages
    // must not survive an access revocation — and the SAVED selection/pin
    // must never be re-applied after a revocation (stale pin prevention).
    savedSelection = None
    // The visible locator must not survive a revocation either (it is view
    // state, not a pin — but a revoked access restores NOTHING).
    savedViewAnchor = None
    pendingResolves = Nil
    refreshCommands = Set.empty
    restoreCommands = Set.empty
    refreshGate.set(None)
    restorePin = None
    resolveOutcomes.clear()
    m2Restored = false
    lastWindowGen = None
    setWindowOrigin(0.0)
    pendingRefApp = None
    topPending = false
    prevRows = Nil
    pendingClusterAnchor = None
    lastWatchKey = None
    lastSceneSignature = None
    bandCache = darkforest.screen.m2.RetainedBands.empty
    lastHistoryCursor = None
    // M3: an access revocation purges the plant flow entirely — pending
    // command, canonical id, reason, selection, choices. Nothing replants
    // automatically; the control reappears only on a fresh m3.choices.
    m3Plant.purge()
    // M4-K1: full-scope purge clears EVERY M4 axis (management jobs, my
    // claims, explanation) and closes the open review / captured facts.
    m4Jobs.onScopePurged()
    closeManageReview()
    manageFacts = Map.empty
    model.update(_.copy(selection = None, historyRows = Map.empty,
      historyOrder = Nil, nodes = Map.empty))
    setM2Notice("revoked", "Access revoked; the progressive view was closed.")

  /** Select a progressive row: pin the observed revision exactly, resolve
   *  the canonical target (guarded), reset history paging, and feed the
   *  resolved target into the shared M1 inspector/command path once the
   *  resolve arrives. Aggregate rows are NEVER claim actions (contract §5). */
  private def selectM2Node(nodeId: String): Unit =
    // B8: selecting a run CLOSES the plant panel and restores the run
    // details — the plant panel yields the inspector to the selection.
    if m6PlantOpen.now() then m6PlantOpen.set(false)
    // B11: an intentional selection ALWAYS opens the inspector.
    m6OpenDetails()
    if stageVar.now() == ZoomStage.Aggregate then zoomToCluster(nodeId)
    else
      val node = orderedRowsCache.find(_.id == nodeId)
      m2Selection.set(Some((nodeId, node.flatMap(_.claim).map(_.claimRev))))
      // M4-K1: a selection change scopes out the previous selection's
      // explanation record and closes any open management review; the
      // captured management facts follow the newly selected row.
      m4Jobs.onSelectionChanged()
      closeManageReview()
      node.foreach(recordManageFacts)
      // Switching selection clears the inspector gate: claim/release stay
      // DISABLED until the new target resolves (no stale pin actions).
      model.update(_.copy(selection = None))
      // A deliberate re-selection SUPERSEDES any in-flight refresh: drop its
      // gate so a late refresh outcome can never re-open it or move the pin
      // (monotonic command correlation, including a same-id re-select).
      refreshGate.set(None)
      // M7 F3: immediate hidden reconcile for the NEW pin set (no
      // projection frame needed — a deliberate re-selection never leaves
      // a stale gate; the pin itself is NEVER moved here).
      m7ReconcileHiddenNow()
      if m2Stream.isActive then
        m2ResolveCounter += 1
        val commandId = s"m2resolve-$m2ResolveCounter"
        // A deliberate (re-)selection SUPERSEDES any in-flight resolve for the
        // SAME node id: drop the stale entries so a late ordinary/restore
        // outcome is never applied to the new selection (same-id re-select).
        // Their command-id set entries are bounded by the live-window
        // intersect in the resolve bookkeeping.
        pendingResolves =
          (pendingResolves.filterNot(_._2 == nodeId) :+ (commandId, nodeId)).takeRight(64)
        m2Stream.resolve(nodeId, commandId)
        m2Stream.requestHistory(nodeId, None, HistoryPageSize)
      requestProgressiveDraw()

  /** Aggregate click: zoom to that member cluster via a fresh compact/full
   *  Watch anchored at the root — NOT a claim action (contract §5). The
   *  coalescing key is pre-committed at (compact, root, folds) so the settled
   *  stage change re-enters maybeRefetchWindow at the SAME anchor and is
   *  coalesced: the cluster zoom costs exactly ONE advanced-generation watch. */
  private def zoomToCluster(nodeId: String): Unit =
    val index = renderRowsCache.indexWhere(_.id == nodeId)
    if index >= 0 then
      stageVar.set(ZoomStage.Compact)
      pendingClusterAnchor = Some(nodeId)
      anchorVar.set(Some(nodeId))
      lastWatchKey = Some((ZoomStage.wireKey(ZoomStage.Compact), Some(nodeId),
        folds.now().hashCode))
      val pitch = ForestLayout.RowHeight + ForestLayout.RowGap
      cameraInput.foreach(_.focusRow(windowOriginY + index.toDouble * pitch, ZoomStage.Compact))
      // Continuity is handled by rebaseOrigin on arrival (the cluster root
      // keeps its app world position via its stable-ID slot delta).
      m2Stream.watchWindow(Some(nodeId), WindowRowsBefore, WindowRowsAfter, WindowDepth,
        ZoomStage.Compact, folds.now())
      requestProgressiveDraw()

  /** Per-view fold control: a folded node stays visible, its subtree is
   *  hidden. Folds ride every watch at an advanced generation (contract §6);
   *  the fold-set hash rides the watch key, so the changed fold set forces a
   *  fresh watch at the current anchor. */
  private def toggleFold(nodeId: String, graph: Boolean = false): Unit =
    // M7 RESTORE-FOLDS: the fold intent + the EXACT clicked visible id ride
    // into the bridge BEFORE the fold set changes (original forest.js
    // `foldAnchorId = id`) — GRAPH actions only; List/keyboard toggles keep
    // the set update without bridge animation state. The server watch
    // re-anchors on the EXACT target id (never the top or a vanishing
    // child). Individual per-subtree toggles compose on top of the current
    // set (independent even after a toolbar all-fold).
    if stageVar.now() != ZoomStage.Aggregate then
      // Aggregate rows never fold (roots only, no subtree).
      val current = folds.now()
      val folded = current.contains(nodeId)
      // SOUND presence: the fold set can hold VANISHED nested descendant
      // ids (it survives window replacements) — require the ACTUAL
      // retained row id ALWAYS, even for a folded target: never toggle an
      // absent id (no action, no refetch).
      val targetPresent =
        orderedRowsCache.exists(_.id == nodeId) ||
        renderRowsCache.exists(_.id == nodeId)
      if !targetPresent then () // vanished target: no action, no refetch
      else if folded then m7FoldApply(current.filterNot(_ == nodeId), nodeId, graph)
      else if current.size >= 64 then () // reject: bounded fold set is full
      else m7FoldApply(current :+ nodeId, nodeId, graph)

  /** M7 RESTORE-FOLDS: apply ONE fold-set change — graph actions register
   *  the bridge fold intent + exact anchor; the forced watch re-anchors on
   *  the target id (fresh advanced-generation watch via the fold hash). */
  private def m7FoldApply(next: List[String], nodeId: String, graph: Boolean): Unit =
    if graph then m6Window.beginFold(Some(nodeId), next.toSet)
    folds.set(next)
    maybeRefetchWindow(anchorOverride = Some(nodeId), force = true)

  private def historyMore(): Unit =
    m2Selection.now().foreach { case (nodeId, _) =>
      // Prefer the projection's live cursor; fall back to the received-page
      // cache when a pending request's re-begin purged the pages (rapid
      // paging must continue from the LAST RECEIVED cursor, never restart).
      val cursor = m2ProjectionVar.now().historyPages.get(nodeId).flatMap(_.cursor)
        .orElse(lastHistoryCursor.filter(_._1 == nodeId).map(_._2))
      m2Stream.requestHistory(nodeId, cursor, HistoryPageSize)
    }

  private def historyNewer(): Unit =
    m2Selection.now().foreach { case (nodeId, _) =>
      m2Stream.requestHistory(nodeId, None, HistoryPageSize)
    }

  /** Jump to top (new-root indicator click): snap the camera, CLEAR the
   *  count, and re-watch the ACTUAL latest top (anchor=None) — never the
   *  local first retained row. The replacement window keeps the TOP at the
   *  top; hasMoreBefore/After edges are the server's call, and an anchor loss
   *  during the jump re-anchors at the real nearest row (not just announces). */
  private def scrollToTop(): Unit =
    newRootCount.set(0)
    if m2Stream.isActive then
      topPending = true // the replacement window keeps the TOP at the top
      cameraInput.foreach(_.scrollTop())
      // Re-watch the ACTUAL latest top (anchor=None), never the local first
      // retained row; commit the coalescing key at the anchor=None shape and
      // clear the captured reference (top window ⇒ origin 0 on arrival).
      anchorVar.set(None)
      pendingRefApp = None
      lastWatchKey = Some((ZoomStage.wireKey(stageVar.now()), None, folds.now().hashCode))
      m2Stream.watchWindow(None, WindowRowsBefore, WindowRowsAfter, WindowDepth,
        stageVar.now(), folds.now())

  // ------------------------------------------------------------------ M4 behavior (additive)

  /** Debounce window (ms) for filter-driven re-watches (M4-B4): search
   *  keystrokes and discrete toggles coalesce into ONE fresh-generation
   *  watch — the server re-reads with the EXACT current view (singleflight
   *  carries the view in the read identity), so a typing burst costs one
   *  window request, not one per keystroke. */
  private val FilterRefilterMillis = 280.0
  private var filterRefilterTimer: SetTimeoutHandle = null

  /** Apply a filter-state change (M4-B4 — SERVER-SIDE filtering): publish the
   *  state immediately (the live summary + aria feedback are instant) and
   *  schedule ONE debounced fresh-generation re-watch re-anchored at the TOP
   *  of the changed criteria. The server returns the filtered window WITH
   *  context ancestors as real rows — the client never re-filters, guesses
   *  workspaces or double-narrows. The inspector, selection and pins are
   *  PRESERVED (never cleared here). Search keystrokes never announce (the
   *  live summary is the feedback). */
  private def updateFilters(next: M4Filters.State, announce: Boolean): Unit =
    m4Filters.set(next)
    // M7 RESTORE-FOLDS: a filter/search change is an UNSAFE change — cancel
    // any in-flight fold intent/anchor immediately (the watch refetches).
    m6Window.cancelFold()
    // M7 F3: gate IMMEDIATELY (before the 280 ms debounce) — provisional
    // prediction over the CURRENT rows; the fresh server window is
    // authoritative. Gate + announce only: NO selection mutation during
    // the pre-confirmation debounce.
    m7Hidden.gateProvisional(m4Sel.now().selectedIds, renderRowsCache, next)
    scheduleRefilter()
    if announce then setM4Notice("filters", filterSummaryNow())

  private def scheduleRefilter(): Unit =
    if filterRefilterTimer != null then clearTimeout(filterRefilterTimer)
    filterRefilterTimer = setTimeout(FilterRefilterMillis) {
      filterRefilterTimer = null
      refilterWindow()
    }

  /** Re-anchor the window at the TOP on changed filter criteria: the old
   *  anchor row may not survive the filter, so the fresh advanced-generation
   *  watch (carrying the current view via [[M2Stream.viewProvider]]) starts
   *  from the TOP. The camera snaps to the top; the selection pins,
   *  multi-selection and the inspector are untouched. */
  private def refilterWindow(): Unit =
    if m2Stream.isActive then
      topPending = true
      cameraInput.foreach(_.scrollTop())
      anchorVar.set(None)
      pendingRefApp = None
      lastWatchKey = Some((ZoomStage.wireKey(stageVar.now()), None, folds.now().hashCode))
      m2Stream.watchWindow(None, WindowRowsBefore, WindowRowsAfter, WindowDepth,
        stageVar.now(), folds.now())

  private def setSearch(q: String): Unit =
    updateFilters(m4Filters.now().copy(search = q.take(M4Filters.MaxSearchLength)),
      announce = false)

  private def toggleWorkspaceExclusion(ws: String): Unit =
    val current = m4Filters.now().excludedWorkspaces
    val next =
      if current.contains(ws) then current.filterNot(_ == ws) else current + ws
    updateFilters(m4Filters.now().copy(excludedWorkspaces = next), announce = true)

  /** Outcome exclusion toggle (M4-B2 final): the row outcome (original
   *  outcomeOf rule) in the set is hidden; unknown values are allowed as
   *  entries by the pure model. */
  private def toggleOutcomeExclusion(outcome: String): Unit =
    val current = m4Filters.now().excludedOutcomes
    val next =
      if current.contains(outcome) then current.filterNot(_ == outcome) else current + outcome
    updateFilters(m4Filters.now().copy(excludedOutcomes = next), announce = true)

  /** Activity exclusion toggle (M4-B2 final): mirror of outcome exclusion
   *  over the row activity label ("unknown" when the feed provides none). */
  private def toggleActionExclusion(action: String): Unit =
    val current = m4Filters.now().excludedActions
    val next =
      if current.contains(action) then current.filterNot(_ == action) else current + action
    updateFilters(m4Filters.now().copy(excludedActions = next), announce = true)

  /** Multi-select mode toggle (touch/keyboard): announced; the bound is
   *  enforced by the pure machine (at most 32 pins). */
  private def setMultiSelectMode(on: Boolean): Unit =
    multiSelectModeVar.set(on)
    setM4Notice("selection",
      if on then "Multi-select mode on: taps add or remove runs (at most 32 pinned)."
      else "Multi-select mode off: taps select a single run.")

  private def setFailedOnly(on: Boolean): Unit =
    updateFilters(m4Filters.now().copy(failedOnly = on), announce = true)

  private def setUnclaimedOnly(on: Boolean): Unit =
    updateFilters(m4Filters.now().copy(unclaimedOnly = on), announce = true)

  private def setTimeRange(tr: M4Filters.TimeRange): Unit =
    updateFilters(m4Filters.now().copy(time = tr), announce = true)

  private def clearFilters(): Unit =
    updateFilters(M4Filters.State(), announce = true)
    m4Controls.setSearchValue("")

  /** Original selection notice (M4-B4): the selected run is no longer in the
   *  server-filtered window (the server applies the `view` filter and returns
   *  context ancestors; a pin whose row is absent from the filtered window is
   *  hidden by the filters). The PIN itself is preserved — only announced. */
  private def announceSelectionHidden(): Unit =
    val f = m4Filters.now()
    if !f.isDefault then
      val rendered = renderRowsCache.map(_.id).toSet
      val hidden = m4Sel.now().selectedIds.exists(id => !rendered.contains(id))
      if hidden then
        setM4Notice("selection-hidden",
          "The selected run is hidden by the current filters.")

  // ------------------------------------------------------------------ M4 palette

  /** Apply one of the six original palettes: CSS data-theme + persistence
   *  (the ORIGINAL `darkforest.theme` localStorage key) + the GL colors.
   *  The dirty-scene signature is invalidated so the next frame RE-PUSHES
   *  the scene (uniform-only; no buffer churn). */
  private def applyPalette(p: Palette): Unit =
    m4PaletteVar.set(p)
    M4Palette.apply(p)
    progressiveScene.foreach(_.setPalette(M4Palette.glColors(p)))
    lastSceneSignature = None
    requestProgressiveDraw()
    setM4Notice("palette", s"Palette: ${Palette.label(p)}.")

  /** Restore WITHOUT re-announcing (mount path). */
  private def applyPaletteSilent(p: Palette): Unit =
    m4PaletteVar.set(p)
    M4Palette.apply(p)
    progressiveScene.foreach(_.setPalette(M4Palette.glColors(p)))
    lastSceneSignature = None
    requestProgressiveDraw()

  // ------------------------------------------------------------------ M4 marquee

  private def setMarqueeMode(on: Boolean): Unit =
    marqueeModeVar.set(on)
    cameraInput.foreach(_.setMarqueeSuppressed(on))
    setM4Notice("marquee",
      if on then "Marquee mode on: drag on the forest to select; click Marquee again to pan."
      else "Marquee mode off: drag pans the forest.")

  private def canvasLocalPoint(e: dom.PointerEvent): Option[(Double, Double)] =
    for
      canvas <- progressiveCanvasEl
      region <- progressiveRegionEl
    yield
      val crect = canvas.getBoundingClientRect()
      val rrect = region.getBoundingClientRect()
      marqueeOffset = (crect.left - rrect.left, crect.top - rrect.top)
      (e.clientX - crect.left, e.clientY - crect.top)

  private def onCanvasPointerDown(e: dom.PointerEvent): Unit =
    // M7: a fresh gesture re-arms picking (incl. ordinary mobile taps —
    // they never set the flag).
    m7MarqueeClickSuppressed = false
    if m4Sel.shouldBeginMarquee(e.pointerType, e.shiftKey, marqueeModeVar.now()) then
      e.preventDefault()
      canvasLocalPoint(e).foreach { case (x, y) =>
        marqueeAddMode = e.ctrlKey || e.metaKey
        m4Sel.beginMarquee(e.pointerId, x, y, marqueeAddMode)
        cameraInput.foreach(_.setMarqueeSuppressed(true))
        // Capture so the rectangle survives leaving the canvas (the same
        // threshold discipline as the pan layer: below 4 px it is a click).
        try progressiveCanvasEl.foreach(c =>
          c.asInstanceOf[js.Dynamic].setPointerCapture(e.pointerId))
        catch case _: Throwable => ()
      }

  private def onCanvasPointerMove(e: dom.PointerEvent): Unit =
    if m4Sel.isMarqueeActive then
      canvasLocalPoint(e).foreach { case (x, y) =>
        if m4Sel.moveMarquee(e.pointerId, x, y) then e.preventDefault()
      }

  private def onCanvasPointerEnd(e: dom.PointerEvent): Unit =
    if m4Sel.isMarqueeActive then
      val add = marqueeAddMode
      canvasLocalPoint(e).foreach { case (x, y) =>
        endMarqueeAt(e.pointerId, x, y, add)
      }
      if !m4Sel.isMarqueeActive then
        // Gesture finished outside a local point (cancelled): release pan.
        cameraInput.foreach(_.setMarqueeSuppressed(marqueeModeVar.now()))
    // M7: a cancelled gesture never produces the spurious click — clear any
    // suppression so the next fresh tap picks normally.
    if e.`type` == "pointercancel" then m7MarqueeClickSuppressed = false

  private def endMarqueeAt(pointerId: Double, x: Double, y: Double, add: Boolean): Unit =
    m4Sel.endMarquee(pointerId, x, y).foreach { case (x1, y1, x2, y2) =>
      // M7: an ACTUAL nonempty drag gesture — suppress the spurious
      // post-capture click (consumed once by progressivePicking).
      m7MarqueeClickSuppressed = true
      val ids = progressiveScene.map(_.hitTestRect(x1, y1, x2, y2)).getOrElse(Nil)
      // ONE pin per SELECTABLE ROOT, built from the record the scene
      // ACTUALLY drew: canonical conversation + the displayed claim revision
      // (the projection is non-regression guarded, so the projection record
      // IS the displayed revision). Surviving pins are never reinterpreted.
      val pins = ids.flatMap(id => renderRowsCache.find(_.id == id).flatMap(selectableRootPin))
      // M4-K1: marquee pins are selectable ROOTS by construction; record
      // their facts and scope out the previous selection.
      pins.foreach(p => renderRowsCache.find(_.id == p.nodeId).foreach(recordManageFacts))
      m4Jobs.onSelectionChanged()
      closeManageReview()
      m4Sel.marquee(pins, add)
      syncMultiClaimGate()
    }
    cameraInput.foreach(_.setMarqueeSuppressed(marqueeModeVar.now()))

  /** A selectable root: a resolved conversation row at depth 0 (the
   *  claim/management target). Aggregate rows and unresolved rows are NOT
   *  selectable roots and never enter the pinned set. */
  private def selectableRootPin(n: NodeRecordAlias): Option[M4Pure.Pin] =
    if n.depth == 0 && n.conversation.isDefined then
      Some(M4Pure.Pin(n.id, n.conversation, n.claim.map(_.claimRev.toString)))
    else None

  /** Multi-selection has NO claim target (original: `selected` clears once
   *  several rows are pinned) — the M2 pin, the shared model selection and
   *  the refresh gate all close together, exactly as a deliberate
   *  re-selection would (contract §9.3: no action on a stale pin). */
  private def syncMultiClaimGate(): Unit =
    if m4Sel.now().primary.isEmpty then
      m2Selection.set(None)
      model.update(_.copy(selection = None))
      refreshGate.set(None)

  /** The marquee overlay rectangle (canvas-local CSS px + region offset). */
  private def marqueeOverlayStyle(box: Option[(Double, Double, Double, Double)]): String =
    box match
      case None => "display:none"
      case Some((x1, y1, x2, y2)) =>
        val loX = math.min(x1, x2) + marqueeOffset._1
        val loY = math.min(y1, y2) + marqueeOffset._2
        val w = math.abs(x2 - x1)
        val h = math.abs(y2 - y1)
        s"left:${loX}px;top:${loY}px;width:${w}px;height:${h}px"

  // ------------------------------------------------------------------ M4 keyboard traversal

  private val focusedRowId = Var(Option.empty[String])

  /** Roving focus move across the rendered rows. Traversal crosses the
   *  MOUNTED slice: the target row is REVEALED by panning the camera (scale
   *  and pointer anchor preserved — panRows only moves the world offset),
   *  and when the target crosses the RETAINED-WINDOW edge with the server
   *  reporting more rows that way (hasMore gate) the window is EXTENDED by
   *  a forced refetch anchored at the edge row — the existing slot-delta
   *  rebase keeps the focused row at its app position (offset preserved
   *  under patches) and focus never leaves the focused row. With nothing
   *  more beyond, traversal clamps at the true window edge (announced). */
  private def moveRowFocus(delta: Int): Unit =
    // Roving tracks the ACCESSIBLE tree (orderedRowsCache, Live-gated) — the
    // DOM rows the user actually traverses (M4-Y2).
    val rows = orderedRowsCache
    val count = rows.length
    if count > 0 then
      val base = focusedRowId.now()
        .flatMap(id => Some(rows.indexWhere(_.id == id)))
        .filter(_ >= 0)
        .getOrElse(0)
      m4Sel.setFocusIndex(base)
      val target = base + delta
      if target >= 0 && target < count then revealRow(target, announce = true)
      else if target < 0 then extendWindowUpward()
      else extendWindowDownward()

  /** Reveal row `idx` of the rendered list: set the roving focus, pan the
   *  camera toward it (scale-preserving), and focus the element as soon as
   *  it is mounted (the pending-focus retry loop — patches never steal the
   *  focus). */
  private def revealRow(idx: Int, announce: Boolean): Unit =
    val rows = orderedRowsCache
    if idx >= 0 && idx < rows.length then
      val id = rows(idx).id
      focusedRowId.set(Some(id))
      if announce then m4Sel.jumpFocus(idx, rows.length)
      val cam = cameraVar.now()
      // Graph-aware (B4): the ACTUAL graph range in graph mode (compact
      // slot range otherwise) — traversal stays correct on compressed
      // branches; the bounded pan still converges via the retry loop.
      val range = m6GraphRange(cam, viewportHeight, rows.length)
      if idx >= range.from && idx < range.until then
        focusPending(id)
      else
        // Pan toward the row; the viewport callback may trigger an edge
        // refetch (hasMore-gated) exactly like a manual pan. BOUNDED per call
        // (M4-Y2 P1): a single reveal never moves more than one viewport page
        // (the camera's own PageDown span). A stale far-off focus can no longer
        // teleport the camera dozens of rows in one press (the W1 regression);
        // the pending-focus retry loop converges the remainder.
        val rawDelta =
          if idx < range.from then idx - range.from
          else idx - (range.until - 1)
        val delta = math.max(-RevealPanMaxRows, math.min(RevealPanMaxRows, rawDelta))
        cameraInput.foreach(_.panRows(delta))
        focusPending(id)
        requestProgressiveDraw()

  /** Queue DOM focus for `id` and start the one-shot RAF retry loop. */
  private def focusPending(id: String): Unit =
    pendingFocusId = Some(id)
    pendingFocusAttempts = 0
    scheduleFocusRetry()

  private def scheduleFocusRetry(): Unit =
    val callback: js.Function1[Double, Unit] = _ => tryFocusPending()
    dom.window.requestAnimationFrame(callback)

  /** Try to focus the pending row. Element mounted → focus it. Row retained
   *  but offscreen → keep panning toward it. Row gone (filtered/evicted)
   *  or attempts exhausted → drop the pending focus (the next projection
   *  reseeds via ensureRowFocus; focus is never lost to a patch). */
  private def tryFocusPending(): Unit =
    pendingFocusId.foreach { id =>
      m2RowCache.get(id) match
        case Some(el) =>
          // preventScroll (M4-Y2 P3): revealing a row is the CAMERA's job (the
          // bounded panRows above); a bare focus() would scroll the OUTER page
          // to the row, displacing the canvas out from under pointer/wheel
          // gestures (the m2-zoom offscreen-canvas + pointer-anchoring drift
          // family). The camera pan — not the page — reveals the row.
          el.ref.asInstanceOf[js.Dynamic].applyDynamic("focus")(
            js.Dynamic.literal("preventScroll" -> true))
          pendingFocusId = None
        case None =>
          pendingFocusAttempts += 1
          val rows = orderedRowsCache
          val idx = rows.indexWhere(_.id == id)
          if idx >= 0 && pendingFocusAttempts < PendingFocusMaxAttempts then
            val cam = cameraVar.now()
            val range = m6GraphRange(cam, viewportHeight, rows.length)
            if idx < range.from || idx >= range.until then
              // Bounded per-attempt pan (M4-Y2 P1/P3): converge on the row page
              // by page, never a single teleporting jump.
              val rawDelta =
                if idx < range.from then idx - range.from
                else idx - (range.until - 1)
              val delta = math.max(-RevealPanMaxRows, math.min(RevealPanMaxRows, rawDelta))
              cameraInput.foreach(_.panRows(delta))
              requestProgressiveDraw()
            scheduleFocusRetry()
          else pendingFocusId = None
    }

  /** Extend the retained window UPWARD (focus moved past the top): forced
   *  refetch anchored at the top-most retained row. The slot-delta rebase
   *  keeps the anchor (and the focused row) at its app position; the new
   *  rows above are revealed by further traversal. Server says no more rows
   *  above → announce the true edge and hold the focus. */
  private def extendWindowUpward(): Unit =
    val st = m2ProjectionVar.now()
    if renderRowsCache.nonEmpty && st.hasMoreBefore.contains(true) then
      setM4Notice("focus",
        "Extending the window upward; focus stays on the top retained row.")
      maybeRefetchWindow(anchorOverride = renderRowsCache.headOption.map(_.id), force = true)
    else setM4Notice("focus", "Top of the authorized window reached.")

  /** Extend the retained window DOWNWARD (mirror of [[extendWindowUpward]]). */
  private def extendWindowDownward(): Unit =
    val st = m2ProjectionVar.now()
    if renderRowsCache.nonEmpty && st.hasMoreAfter.contains(true) then
      setM4Notice("focus",
        "Extending the window downward; focus stays on the bottom retained row.")
      maybeRefetchWindow(anchorOverride = renderRowsCache.lastOption.map(_.id), force = true)
    else setM4Notice("focus", "Bottom of the authorized window reached.")

  /** Seed/repair the roving focus after row changes (original focusedNode
   *  rule: the selected row, else the first row) and re-attempt the pending
   *  focus after every patch (focus is never lost across re-renders). */
  private def ensureRowFocus(): Unit =
    // Roving focus tracks the ACCESSIBLE tree (orderedRowsCache, Live-gated):
    // never seed focus from progressive GL rows that are not mounted yet
    // (M4-Y2 — a pre-Live seed would pan the camera toward unmounted rows).
    val rows = orderedRowsCache
    if rows.nonEmpty && !focusedRowId.now().exists(id => rows.exists(_.id == id)) then
      val sel = m4Sel.now().selectedIds.headOption
      // Seed NEAR THE VIEWPORT (M4-Y2 P2): the selected row when retained,
      // else the FIRST VISIBLE row (never rows(0) — a far-off seed made the
      // first traversal key press pan dozens of rows and trip a spurious
      // band-crossing refetch).
      val seedIdx = sel.flatMap(id => Some(rows.indexWhere(_.id == id))).filter(_ >= 0)
        .getOrElse {
          val range = m6GraphRange(cameraVar.now(), viewportHeight, rows.length)
          math.max(0, math.min(range.from, rows.length - 1))
        }
      focusedRowId.set(Some(rows(seedIdx).id))
    tryFocusPending()

  /** Whether the focused row can fold (children in view or folded; never in
   *  aggregate stage) — tree Right/Left semantics. */
  private def focusedRowCanFold: Boolean =
    focusedRowId.now().exists { id =>
      val st = m2ProjectionVar.now()
      stageVar.now() != ZoomStage.Aggregate &&
        (st.rows.exists(_.parent.contains(id)) || folds.now().contains(id))
    }

  private def focusedRowIsFolded: Boolean =
    focusedRowId.now().exists(id => folds.now().contains(id))

  /** M4-U4: the FIRST CHILD of the focused row in DFS order — the next
   *  retained row whose parent is the focused node — if any. Right on an
   *  OPEN branch descends here (ARIA treeview convention). */
  private def firstChildIdxOfFocused(rows: List[NodeRecordAlias]): Option[Int] =
    focusedRowId.now().flatMap { id =>
      val idx = rows.indexWhere(_.id == id)
      if idx < 0 then None
      else
        rows.iterator.zipWithIndex.drop(idx + 1)
          .collectFirst { case (r, i) if r.parent.contains(id) => i }
    }

  private def onBandListKeyDown(e: dom.KeyboardEvent): Unit =
    val rows = orderedRowsCache
    val count = rows.length
    // NEVER DOUBLE-HANDLE (M4-Y2): roving keys belong to the FOCUSED TREEITEM
    // only. stopPropagation keeps them from ALSO reaching the region's camera
    // keydown handler (which would pan the camera AND move roving focus on one
    // press). Zoom keys (+/-/0) are NOT roving keys: they fall through with no
    // stop so the camera keeps owning them wherever focus sits.
    if RovingKeys.contains(e.key) then e.stopPropagation()
    e.key match
      case "ArrowDown" => e.preventDefault(); moveRowFocus(1)
      case "ArrowUp" => e.preventDefault(); moveRowFocus(-1)
      case "PageDown" => e.preventDefault(); moveRowFocus(10)
      case "PageUp" => e.preventDefault(); moveRowFocus(-10)
      case "Home" =>
        e.preventDefault()
        if count > 0 then revealRow(0, announce = true)
      case "End" =>
        e.preventDefault()
        if count > 0 then revealRow(count - 1, announce = true)
      // M4-U4: ARIA TREEVIEW tree-key convention (the previous mapping was
      // INVERTED relative to this comment and to ARIA — Right folded, Left
      // unfolded). Now: Right OPENS a collapsed branch; Left COLLAPSES an
      // expanded one. Right on an OPEN branch descends to the FIRST child;
      // Left on a child returns to the retained parent. Leaves and roots
      // without a retained parent do NOT move unexpectedly — traversal stays
      // on Up/Down/PageUp/PageDown/Home/End.
      case "ArrowRight" =>
        e.preventDefault()
        if focusedRowCanFold then
          if focusedRowIsFolded then
            focusedRowId.now().foreach(id => toggleFold(id)) // OPEN the collapsed branch
          else
            firstChildIdxOfFocused(rows) match
              case Some(idx) => revealRow(idx, announce = true)
              case None => () // open branch, no retained child: no move
        // non-foldable (leaf): no unexpected move
      case "ArrowLeft" =>
        e.preventDefault()
        if focusedRowCanFold && !focusedRowIsFolded then
          focusedRowId.now().foreach(id => toggleFold(id)) // COLLAPSE the expanded branch
        else
          val parentIdx = focusedRowId.now().flatMap { id =>
            rows.find(_.id == id).flatMap(_.parent)
              .flatMap(p => Some(rows.indexWhere(_.id == p)))
          }.filter(_ >= 0)
          parentIdx match
            case Some(idx) => revealRow(idx, announce = true)
            case None => () // no retained parent (root): no unexpected move
      case _ => ()

  /** Global "/" shortcut: focus the search (original filters.js rule —
   *  never inside an input/textarea/contenteditable, never with
   *  modifiers). Attached once at start, removed at dispose. */
  private def onGlobalKeydown(e: dom.KeyboardEvent): Unit =
    if e.key == "/" && !e.ctrlKey && !e.metaKey && !e.altKey then
      val target = e.target
      val tag = target match
        case el: dom.Element => el.tagName.toLowerCase
        case _ => ""
      val el = target.asInstanceOf[js.Dynamic]
      val editable =
        scala.util.Try(el.isContentEditable.asInstanceOf[js.UndefOr[Boolean]].getOrElse(false))
          .getOrElse(false)
      if tag != "input" && tag != "textarea" && tag != "select" && !editable then
        e.preventDefault()
        m4Controls.focusSearch()

  // ------------------------------------------------------------------ M4 row activation

  /** Row activation with the ORIGINAL modifier semantics: plain click/Enter
   *  selects (replaces); ctrl/meta click or Ctrl+Enter toggles membership
   *  (set semantics with collapse). Aggregate rows are never selection
   *  actions — a click zooms to the cluster (contract §5). */
  private def activateRow(nodeId: String, toggle: Boolean): Unit =
    if m7Hidden.isHidden(nodeId) then
      () // M7 F3: no shortcut/action on a hidden target
    else if stageVar.now() == ZoomStage.Aggregate then zoomToCluster(nodeId)
    else
      val node = renderRowsCache.find(_.id == nodeId)
        .orElse(orderedRowsCache.find(_.id == nodeId))
      val rev = node.flatMap(_.claim).map(_.claimRev)
      val conv = node.flatMap(_.conversation)
      // M4-K1: capture the management facts of the activated row and scope
      // out the previous selection (explanation record + open review).
      node.foreach(recordManageFacts)
      m4Jobs.onSelectionChanged()
      closeManageReview()
      // Multi-select mode: plain activation toggles membership (the pure
      // machine bounds the set at 32 pins; a collapse to one promotes).
      if toggle || multiSelectModeVar.now() then
        m4Sel.toggle(nodeId, conv, rev)
        // A collapse to a single row promotes the primary INSIDE the
        // controller (onPrimaryChange re-resolves); anything else leaves
        // no primary — close the claim gate with the multi-selection.
        syncMultiClaimGate()
      else m4Sel.select(nodeId, conv, rev)
      // M7 F3: immediate hidden reconcile for the NEW pin set.
      m7ReconcileHiddenNow()

  // ------------------------------------------------------------------ M4 restore (HMR)

  /** Restore the M4 additive UiState keys (palette, filters, pinned
   *  multi-selection) AT MOST ONCE per mount. Main does not wire these
   *  (not owned this round); the app reads the same versioned state
   *  itself — idempotent, bounded, ids + numbers only. */
  private def restoreM4(): Unit =
    if !m4Restored then
      m4Restored = true
      UiState.load().foreach { s =>
        s.palette.flatMap(Palette.fromWire).foreach(applyPaletteSilent)
        s.filters.foreach(f => m4Filters.set(toFilterState(f)))
        s.multi.foreach(restoreMulti)
      }
      // Ensure the theme attribute is set even with no saved choice.
      applyPaletteSilent(m4PaletteVar.now())
      // M6: the ORIGINAL dashboard-font preference applies at mount (the
      // `data-font` attribute drives the shell font token; the saved value
      // is re-validated through the closed vocabulary).
      m6FontVar.set(M4Palette.applyFont(M4Palette.savedFont()))
      // M4-B4: no client-side render filtering — the restored filters ride the
      // FIRST watch as the server `view` (onM2Activated → viewProvider).

  private def toFilterState(f: UiState.SavedFilters): M4Filters.State =
    val time: M4Filters.TimeRange = f.timeMode match
      case "all" => M4Filters.TimeRange.All
      case "custom" =>
        (f.timeFrom, f.timeTo) match
          case (Some(from), Some(to)) if from.isFinite && to.isFinite && from <= to =>
            M4Filters.TimeRange.Custom(from, to)
          case _ => M4Filters.TimeRange.All
      case other =>
        other.toLongOption.filter(_ > 0)
          .map(d => M4Filters.TimeRange.Last(d))
          .getOrElse(M4Filters.TimeRange.All)
    scala.util.Try(
      M4Filters.State(
        excludedWorkspaces = f.excludedWorkspaces.toSet,
        excludedOutcomes = f.excludedOutcomes.toSet,
        excludedActions = f.excludedActions.toSet,
        failedOnly = f.failedOnly,
        unclaimedOnly = f.unclaimedOnly,
        time = time,
      )
    ).getOrElse(M4Filters.State())

  private def restoreMulti(m: UiState.SavedMulti): Unit =
    val primary = m.primary.map(p => M4Pure.Pin(p.nodeId, p.conversationId, p.observedRev))
    val extras = m.extras
      .filter(p => p.nodeId.nonEmpty && !primary.exists(_.nodeId == p.nodeId))
      .map(p => M4Pure.Pin(p.nodeId, p.conversationId, p.observedRev))
      .take(M4Pure.MaxPinned)
    scala.util.Try(m4Sel.restore(M4Pure.State(primary, extras))).getOrElse(())

  private def initProgressiveScene(element: dom.html.Canvas): Unit =
    // Context-restore redraw: the app schedules the frame after rebuild.
    // Context-loss/restore: invalidate the dirty-scene signature on BOTH
    // events so the next frame RE-PUSHES the current scene via setScene
    // (rebuilding GL buffers from the app's truth) instead of skipping it
    // against a stale signature — that stale skip left the restored canvas
    // blank (0 non-background pixels) despite present rows/counters.
    val created = new ProgressiveScene(
      element,
      // Context restore: re-push EVERYTHING — the GL signature AND the
      // graph bridge snapshot (invalidate keeps geometry, forces the re-push).
      onRestore = () =>
        lastSceneSignature = None
        m6Window.invalidate()
        requestProgressiveDraw(),
      onContextLost = () =>
        lastSceneSignature = None
        // M7 RESTORE-FOLDS: context loss is an UNSAFE change — cancel any
        // in-flight fold intent/anchor (restore repaints without it).
        m6Window.cancelFold()
        // M7 NEW-TREE-WEBGL: GL loss — no rendered planner intersection.
        m7PlannerSetOnScreen(false)
        m6Window.invalidate(),
    )
    if created.available then
      // M4: the GL scene starts on the ACTIVE palette (a palette applied
      // before the scene existed must still reach WebGL; the palette is
      // Scala-retained, so a context restore repaints with it too).
      created.setPalette(M4Palette.glColors(m4PaletteVar.now()))
      progressiveScene = Some(created)
      m6WebglMissingVar.set(false)
      created.attachContextHandlers()
      requestProgressiveDraw()
    else
      // No WebGL: the accessible band list is the ONLY forest — reveal it
      // automatically (coordinator: auto-reveal when WebGL unavailable).
      m6WebglMissingVar.set(true)
      // B11: WebGL-disabled fallback keeps the inspector OPEN.
      m6AutoOpenDetails()

  /** One RAF for progressive draws; idle screens cost nothing (M1 rule). */
  private def requestProgressiveDraw(): Unit =
    if progressive.now() && !m2DrawScheduled then
      m2DrawScheduled = true
      val callback: js.Function1[Double, Unit] = _ =>
        m2DrawScheduled = false
        m2AnimationFrame = -1
        drawProgressive()
      m2AnimationFrame = dom.window.requestAnimationFrame(callback)

  /** M1 legacy rows carry no RunInfo: map the coarse/detailed state string
   *  onto the SAME closed vocabulary (truthful, never fabricated). */
  private def m6CoarseLabel(state: String): String = state.trim.toLowerCase match
    case "failed"                         => "failed"
    case "settled" | "finished" | "done" => "finished"
    case "running" | "active"             => "running"
    case "waiting"                        => "waiting"
    case "paused"                         => "paused"
    case "idle"                           => "idle"
    case "growing"                        => "unknown"
    case other if other.nonEmpty          => other
    case _                                => "unknown"

  /** B REAL-3/5: conservative per-string proof bytes for the retained-band
   *  accounting: JSON field overhead + worst-case escape expansion
   *  (\uXXXX = 6 chars per unit); `String.length` IS the UTF-16 unit count. */
  private def m6ProofBytes(s: String): Int = 16 + 6 * s.length

  private def stateCodeOf(state: String, info: Option[RunInfo] = None): Float =
    info.flatMap(i => Option(i.state).map(_.trim.toLowerCase).filter(_.nonEmpty))
      .getOrElse(state.trim.toLowerCase) match
      case "failed" => 1.0f
      // B REAL-5: ambiguous Growing is NEVER claimed as running — it stays
      // unclaimed (0.0); the honest wording lives in the status labels.
      case "active" | "running" | "waiting" | "paused" | "idle" => 2.0f
      case "finished" | "done" | "settled" => 3.0f
      case _ => 0.0f

  private var firstLiveGraph = true

  private def drawProgressive(): Unit =
    // Size against the ACTUAL canvas rect (not the whole container): pointer
    // gestures and hit rects stay aligned with the drawn surface.
    val (width, height) = progressiveCanvasEl match
      case Some(canvas) =>
        val rect = canvas.getBoundingClientRect()
        if rect.width > 0 && rect.height > 0 then (rect.width, rect.height)
        else (container.clientWidth.toDouble, math.max(1, container.clientHeight).toDouble)
      case None =>
        (container.clientWidth.toDouble, math.max(1, container.clientHeight).toDouble)
    // M7-REBUILD-22: republish the ACTUAL List height to the band list's
    // row-slice invalidation trigger — OUTSIDE the scene foreach so the
    // WebGL-missing / list FALLBACK is covered too — and ONLY on a real
    // change (a draw at an unchanged size is a no-op; no per-frame feedback).
    if height != m7ListHeight.now() then m7ListHeight.set(height)
    progressiveScene.foreach { scene =>
      scene.resize(width, height)
      val cam = cameraVar.now()
      val rows = renderRowsCache
      val stage = stageVar.now()
      if m6GraphDefault then
        // ---- M6 GRAPH PATH (default): the typed bridge draws the graph ----
        // rows = renderRowsCache (NEVER the unfiltered orderedRowsCache);
        // camera = app-continuous coordinates; topInset = windowOriginY.
        // M7 NEW-TREE-WEBGL: the planner focus ring rides the scene API —
        // set BEFORE the graph draw; focus/blur request this very redraw.
        scene.setPlannerFocus(m7PlannerFocused.now())
        m6Window.draw(
          scene = scene,
          rows = rows,
          camera = cam,
          width = width,
          height = height,
          stage = stage,
          palette = m4PaletteVar.now(),
          selected = m2Selection.now().map(_._1),
          multi = m4Sel.now().selectedIds.toSet,
          folds = folds.now().toSet,
          mobile = narrowVar.now(),
          coarsePointer = m6CoarsePointer,
          // B8: the graph reserves the planner tile's band at the top when
          // the plant flow is authorized (original forest.js firstRowY);
          // NOT authorized -> first row at plannerTop (no reservation).
          topInset = windowOriginY + m6PlannerFirstRowY(
            M6GraphLayout.Metrics.of(cam.scale, narrowVar.now(),
              m6CoarsePointer, width)),
          // M7 RESTORE-FOLDS: the REAL prefers-reduced-motion state — an
          // in-flight fold animation snaps (no rAF track) under it.
          reducedMotion = cameraInput.exists(_.isReducedMotion),
          // M7 NEW-TREE-WEBGL: the IN-GL creation tile draws ONLY in the
          // authorized applicable mode (this graph path; every other
          // context falls back to the toolbar open-plant button).
          // M8 lane E: a DECLARED read-only surface draws NO planner tile.
          // M9 lane: a declared surface draws it ONLY under the full
          // capability (Plant grant + authorized choices).
          plannerEnabled = plantState.now().visible && !m8Readonly && m9PlantFormAllowed,
        )
        // M7 NEW-TREE-WEBGL: the planner intersection Var — updated ONLY
        // on change from the LAST painted frame's positive visible
        // intersection (fold/zoom/pan included in the scene rect).
        m7PlannerSetOnScreen(scene.plannerRect.isDefined)
        // Rebase stability: the bridge corrects the camera once per real
        // reflow under a retained anchor — publish the correction so the
        // app camera and the drawn geometry stay in lockstep.
        m6Window.lastCamera.foreach { settled =>
          // On a single deep tree the upper left can contain only whitespace.
          // Start at its root once, without changing searches, restores or later navigation.
          // M9 lane: the DECLARED private surface PRESERVES the M8 initial
          // camera centering (a presentation feature — not write gating).
          val initial = (m8Readonly || m9PlantDeclared) && firstLiveGraph && rows.nonEmpty &&
            m2ProjectionVar.now().phase == M2Projection.Phase.Live &&
            progressiveCanvasEl.exists { canvas =>
              val bounds = canvas.getBoundingClientRect()
              bounds.width > 0 && bounds.height > 0
            }
          if initial then firstLiveGraph = false
          val corrected =
            if initial && cam == Camera.identity && settled == cam && !scene.hasVisibleCards &&
                savedCamera.isEmpty && folds.now().isEmpty && m2Selection.now().isEmpty &&
                m4Filters.now() == M4Filters.State() then
              rows.find(_.depth == 0).flatMap(r => m6Window.worldY(r.id))
                .map(y => settled.copy(offsetY = math.min(0.0, height / (2 * settled.scale) - y)))
                .getOrElse(settled)
            else settled
          if corrected != cam then
            // M7 RESTORE-FOLDS: rebase the camera INPUT's internal state
            // (animation target/velocity) onto the corrected camera FIRST —
            // otherwise the next gesture/draw fights the stale state and
            // the fold triangle drifts across refetches. LOCAL-only: no WS
            // feedback (the corrected camera rides the existing watch).
            cameraInput.foreach(_.rebaseCamera(cam, corrected))
            cameraVar.set(corrected)
            if initial then requestProgressiveDraw()
        }
        // M7 RESTORE-FOLDS: an in-flight fold animation drives REAL rAF
        // frames (no WS per frame) until it settles.
        if m6Window.animating then requestProgressiveDraw()
        // Diagnostics kept (Fix 2 discipline): the ACTUAL graph range +
        // honest pitch + origin from the live frame.
        val range = m6Window.visibleRange(m6Window.lastCamera.getOrElse(cam), height, rows.length)
        visibleSlotsVar.set(
          s"${range.from}-${range.until}|pitch=${m6Window.pitch}|origin=$windowOriginY")
        // Probe: ACTUAL retained accounting — GL instance bytes + band cache.
        retainedBytesVar.set(scene.retainedByteEstimate + bandCache.totalBytes)
      else
        // ---- LIST MODE: the real compact 80px slot rendering ----
        m6DrawSlots(scene, cam, rows, stage, width, height)
    }

  /** LIST-MODE rendering (the [[drawProgressive]] non-default branch): the
   *  real compact 80px slot visible-slice scene with the dirty signature
   *  discipline. Active whenever the list view is explicitly open (or WebGL
   *  is unavailable) — the graph bridge is bypassed then.
   *
   *  Edges are DERIVED by the client from parent presence (contract §6):
   *  a node whose parent is inside the visible slice gets a normal edge;
   *  a node whose parent is outside the visible window — OR MISSING from
   *  the retained rows entirely — renders a CLIPPED edge to the window
   *  boundary (no blank seams, no dropped ancestry). No wire edges array. */
  private def m6DrawSlots(
      scene: ProgressiveScene,
      cam: Camera,
      rows: List[NodeRecordAlias],
      stage: ZoomStage,
      width: Double,
      height: Double,
  ): Unit =
    val range = ForestLayout.visibleRange(localCamera(cam), height, rows.length)
    val withLabels = stage == ZoomStage.Full
    val pitch = ForestLayout.RowHeight + ForestLayout.RowGap
    // Bounded slot diagnostics for picking (Fix 2): visible slot range +
    // pitch + current origin, honest values from the live frame.
    visibleSlotsVar.set(s"${range.visible.from}-${range.visible.until}|pitch=$pitch|origin=$windowOriginY")
    def positionOf(index: Int): (Double, Double) =
        (ForestLayout.indentX(math.min(rows(index).depth, MaxIndentDepth)),
          windowOriginY + index.toDouble * pitch)
    val visibleCards = (range.visible.from until range.visible.until).toList.map { index =>
      val n = rows(index)
      val (wx, wy) = positionOf(index)
      ProgressiveScene.SceneCard(
        id = n.id, worldX = wx, worldY = wy,
        width = ForestLayout.CardWidth, height = ForestLayout.RowHeight,
        stateCode = stateCodeOf(n.state, n.info),
        ownerFlag = if n.claim.exists(_.owner.isDefined) then 1.0f else 0.0f,
        selectedFlag = 0.0f,
        severityNorm = math.min(n.severity, 4).toFloat,
        label = if withLabels then n.assignment.getOrElse(n.badge).take(ProgressiveScene.MaxLabelChars) else "",
      )
    }
    // Edges are DERIVED by the client from parent presence (contract §6):
    // a node whose parent is inside the visible slice gets a normal edge;
    // a node whose parent is outside the visible window — OR MISSING from
    // the retained rows entirely — renders a CLIPPED edge to the window
    // boundary (no blank seams, no dropped ancestry). No wire edges array.
    val rowIndexOf = rows.zipWithIndex.map { case (n, i) => n.id -> i }.toMap
    val visibleEdges: List[ProgressiveScene.SceneEdge] =
      (range.visible.from until range.visible.until).toList.flatMap { i =>
        val n = rows(i)
        n.parent.map { parentId =>
          val (x1, y1) = positionOf(i)
          rowIndexOf.get(parentId) match
            case Some(pi) if pi >= range.visible.from && pi < range.visible.until =>
              val (x2, y2) = positionOf(pi)
              ProgressiveScene.SceneEdge(
                x1 + ForestLayout.CardWidth / 2, y1 + ForestLayout.RowHeight / 2,
                x2 + ForestLayout.CardWidth / 2, y2 + ForestLayout.RowHeight / 2, 0.0f)
            case _ =>
              // Parent outside the window or not retained: clipped segment
              // toward the boundary the ancestry lives beyond (upwards).
              ProgressiveScene.SceneEdge(
                x1 + 16.0, y1, x1 + 16.0, y1 - (ForestLayout.RowHeight + ForestLayout.RowGap), 1.0f)
        }
      }
    // DIRTY-RANGE discipline: instance buffers upload ONLY when the visible
    // scene actually changed (setScene); every camera tick re-draws with
    // uniform-only updates — no per-tick buffer churn.
    val selectedKey = m2Selection.now().map(_._1).getOrElse("")
    // Dirty-scene signature INCLUDES world geometry (Fix 2): a window rebase
    // moves worldY (origin shift) without changing id/state/label, so the
    // OLD signature would wrongly SKIP setScene and leave GL hit-rects (and
    // rendering) at STALE positions — picking would hit the wrong row.
    // worldX/worldY + edge coords force a re-push whenever geometry moves.
    // Bounded by the visible window (only visible cards/edges are hashed).
    val signature = s"${ZoomStage.wireKey(stage)}|$selectedKey|${visibleEdges.length}|" +
      visibleCards.map(c =>
        s"${c.id}:${c.worldX}:${c.worldY}:${c.stateCode}:${c.ownerFlag}:${c.severityNorm}:${c.label}").mkString(",") +
      "|E|" +
      visibleEdges.map(e =>
        s"${e.worldX1}:${e.worldY1}:${e.worldX2}:${e.worldY2}:${e.clipped}").mkString(",")
    if Some(signature) != lastSceneSignature then
      lastSceneSignature = Some(signature)
      scene.setScene(visibleCards, visibleEdges, m2Selection.now().map(_._1), withLabels)
    scene.draw(cam, width, height, stage)
    // Probe: ACTUAL retained accounting — GL instance bytes + band cache.
    retainedBytesVar.set(
      scene.retainedByteEstimate + bandCache.totalBytes)

  // ------------------------------------------------------------------ lifecycle

  /** Frame pipeline entry point used by the connection client. */
  def handleFrame(frame: ServerFrame): Unit =
    frame match
      case w: ServerFrame.Welcome =>
        // Capture the PRIOR scope BEFORE publishing the new one: a genuine
        // reconnect Welcome that LOST the previous Read grant, DROPPED an
        // authorized workspace, or bound a DIFFERENT actor is an AUTHORIZED
        // scope shrink — the retained window/history specs (stale pins) must
        // be hard-purged, NOT unconditionally re-watched. Server order is
        // Welcome then m2.emitSupported (WsSession.scala:546), so the fresh
        // Supported re-activates afterwards into an authorized-empty state.
        val prevGrants = model.now().grants
        val prevWorkspaces = workspacesVar.now()
        val prevActor = model.now().actor
        model.update(Model.applyFrame(_, w))
        // M4: the AUTHORIZED workspace set for the workspace filter (never
        // invented; a reconnect refreshes it).
        workspacesVar.set(w.workspaces)
        val scopeShrunk =
          (prevGrants.contains("Read") && !w.grants.contains("Read")) ||
          prevWorkspaces.exists(ws => !w.workspaces.contains(ws)) ||
          prevActor.exists(_ != w.actor)
        if m2Stream.isActive then
          if scopeShrunk then
            // Authorized scope shrink on reconnect: hard-purge BOTH slots, the
            // stale window/history specs and support via the SAME purge the
            // AccessRevoked reset path uses; onM2Purged clears the application.
            // Generations are NOT reset and NO stale request goes out; the fresh
            // Supported re-activates with NO stale pin (onM2Purged cleared
            // savedViewAnchor/selection, so the first watch anchors at TOP).
            m2Stream.purgeRescope()
          else
            // Reconnect under progressive mode: re-watch BOTH slots at fresh
            // generations; the M1 watch is NOT sent on the M2 path.
            m2Stream.reconnected()
        else scheduleM1Fallback()
        // M3: re-bind the session actor (the PURE machine decides purge vs
        // resume: a DIFFERENT actor purges the pending command — no prior id
        // leaks across a re-auth). The ONE immediate status lookup fires from
        // the first fresh m3.choices, never from both welcome and choices.
        m3Plant.onWelcome(w.actor)
        // M4-K1: re-bind the jobs driver actor — a DIFFERENT actor purges
        // EVERY M4 axis (no prior command id, job or claim page leaks
        // across a re-auth).
        m4Jobs.onWelcome(w.actor)
      case r: ServerFrame.Reset =>
        model.update(Model.applyFrame(_, frame))
        // Access revocation is a PURGE PATH (contract §4.6 — "any purge path"
        // clears the plant flow entirely). M2 revocations arrive via
        // M2Stream.onPurged -> onM2Purged; this is the M1-path equivalent for
        // a `m2:m3:` client whose revocation rides the M1 Reset. Additive:
        // the M1 resubscribe behaviour above is untouched, and purging an
        // idle M3 flow is a harmless publish.
        if r.reason == ResetReason.AccessRevoked then
          m3Plant.purge()
          m7Hidden.clear()
          m7PendingReveal = None
          // M7 RESTORE-FOLDS: revocation cancels any in-flight fold
          // intent/anchor (never retain revoked geometry).
          m6Window.cancelFold()
          // M4-K1: full-scope purge clears EVERY M4 axis (jobs, claims,
          // explanation) and closes the open review / captured facts.
          m4Jobs.onScopePurged()
          closeManageReview()
          manageFacts = Map.empty
        // Explicit resubscribe: on the M2 path the WINDOW slot is re-watched
        // (no M1 demo view on the M2 path); raw M1 clients keep the M1 watch.
        if m2Stream.isActive then m2Stream.resubscribeWindow()
        else sendWatch() // explicit resubscribe after a reset
      case _ =>
        model.update(Model.applyFrame(_, frame))
    restoreOnce()
    requestDraw()

  def handleConnection(state: Model.ConnectionState): Unit =
    model.update(_.copy(connection = state))
    // M3 session lifecycle (browser/m3-contract.md §4): socket loss, refusal
    // (incl. fatal) and reconnecting all end the session — the poll timer
    // stops, the form folds, the display (incl. the canonical id) and the
    // plant notice clear; ONLY the actor-bound pending command + drafts
    // survive until the next welcome re-binds (or purges) them.
    state match
      case Model.ConnectionState.Disconnected | Model.ConnectionState.Refused(_) |
           Model.ConnectionState.Reconnecting(_) =>
        m3Plant.sessionLost()
        // M4-K1: socket loss is LOOKUP ONLY — the tracked command ids survive
        // for the reconnect lookup; the poll timer stops.
        m4Jobs.onConnectionLost()
      case _ => ()

  /** Bounded M1 fallback (contract §1): this client announced the `m2:`
   *  capability prefix but the server never answered `m2.supported` — after
   *  a bounded wait the exact M1 flow takes over (one M1 watch, M1
   *  rendering). Never waits forever; `m2.supported` cancels the timer. */
  private def scheduleM1Fallback(): Unit =
    if m1FallbackTimer != null then clearTimeout(m1FallbackTimer)
    m1FallbackTimer = setTimeout(M1FallbackMillis) {
      m1FallbackTimer = null
      if !m2Stream.isActive then sendWatch()
      // B11: M1 legacy surface — the inspector must be OPEN there.
      m6AutoOpenDetails()
    }

  /** Restore the anchor/selection once the authorized projection actually contains it.
   *  The saved pinned revision is applied exactly — never silently recaptured.
   *  M1-path only: on the progressive surface the M2 restore block (and the
   *  guarded resolve pins) own the saved selection — this must never clear a
   *  resolved observedRev with a stale saved entry. */
  private def restoreOnce(): Unit =
    if !restored && !progressive.now() then
      savedSelection match
        case Some((nodeId, savedRev)) =>
          if model.now().nodes.contains(nodeId) then
            model.update(Model.restoreSelection(_, nodeId, savedRev))
            restored = true
            savedSelection = None
          else if model.now().baselineComplete then
            restored = true // the node is gone; stop trying
        case None => restored = true

  def start(): Unit =
    // M4: window resize drives the indented narrow-screen (mobile) mode;
    // the "/" shortcut focuses search. Both listeners are attached ONCE
    // and removed at dispose (no duplicates across HMR remounts).
    m4ResizeListener = (_: dom.Event) => {
      val narrow = M4Screen.isNarrow(container.clientWidth.toDouble)
      if narrow != narrowVar.now() then narrowVar.set(narrow)
      // B11: every resize redraws the camera scene — no stale frames.
      requestProgressiveDraw()
    }
    dom.window.addEventListener("resize", m4ResizeListener)
    narrowVar.set(M4Screen.isNarrow(container.clientWidth.toDouble))
    m4KeydownListener = (e: dom.Event) => e match
      case k: dom.KeyboardEvent => onGlobalKeydown(k)
      case _ => ()
    dom.document.addEventListener("keydown", m4KeydownListener)
    restoreM4()
    // M6: serve the inspector stylesheet into the shell style element on
    // EVERY mount/remount (idempotent: one element, current CSS each time).
    M6ShellStyles.refresh()
    rootNode = Some(render(container, view))

  def dispose(): Unit =
    if animationFrame != -1 then dom.window.cancelAnimationFrame(animationFrame)
    animationFrame = -1
    if m1FallbackTimer != null then clearTimeout(m1FallbackTimer)
    m1FallbackTimer = null
    // M4-B4: a pending debounced filter re-watch never fires after teardown.
    if filterRefilterTimer != null then clearTimeout(filterRefilterTimer)
    filterRefilterTimer = null
    // M7 RESTORE-FOLDS: teardown cancels any in-flight fold intent/anchor.
    m6Window.cancelFold()
    // M4 teardown: remove the once-attached listeners and purge the
    // selection state (the UiState snapshot below persists pins/ids only).
    if m4ResizeListener != null then
      dom.window.removeEventListener("resize", m4ResizeListener)
      m4ResizeListener = null
    // B13: disconnect the canvas observer at teardown.
    if m6CanvasResizeObserver != null then
      scala.util.Try(m6CanvasResizeObserver.disconnect())
      m6CanvasResizeObserver = null
    if m4KeydownListener != null then
      dom.document.removeEventListener("keydown", m4KeydownListener)
      m4KeydownListener = null
    m4Sel.purge()
    scene.foreach(_.dispose())
    scene = None
    // M2 teardown: cancel the pending progressive RAF, detach the real camera
    // input, release the progressive GPU resources and end the M2
    // subscription (one stream per tab ends with it).
    if m2AnimationFrame != -1 then dom.window.cancelAnimationFrame(m2AnimationFrame)
    m2AnimationFrame = -1
    cameraInput.foreach(_.detach())
    cameraInput = None
    motionVar.set("normal")
    progressiveScene.foreach(_.dispose())
    progressiveScene = None
    // M6: the inspector component releases its mount-scoped caches; the
    // graph bridge resets with the view.
    m6Inspector.dispose()
    m6Window.clear()
    // M3 teardown: stop the bounded poll timer and release the flow (clean
    // disposal on HMR — the pending command id persists via UiState).
    m3Plant.dispose()
    // M4-K1 teardown: stop the bounded jobs poll timer and release the
    // driver (jobs/claims are NOT persisted — no private persistence).
    m4Jobs.dispose()
    m2Stream.dispose()
    rootNode.foreach(_.unmount())
    rootNode = None
    // Persist the small versioned UI state (anchor, pinned revision, pending
    // ids, M2 camera, subscription generations). Version 4: old shapes are
    // discarded, never merged.
    val state = model.now()
    // On the progressive surface the saved anchor/pin is the M2 selection.
    val m2Sel = if progressive.now() then m2Selection.now() else None
    UiState.save(UiState.Saved(
      anchor = m2Sel.map(_._1).orElse(state.selection.map(_.nodeId)),
      selection = m2Sel
        .map { case (nodeId, rev) => UiState.SavedSelection(nodeId, rev.map(_.toString)) }
        .orElse(state.selection.map(sel => UiState.SavedSelection(
          sel.nodeId, sel.observedRev.map(_.toString)))),
      // M8 lane E: a DECLARED read-only surface NEVER persists prior
      // commands (claim/release/history pending ids) — the saved state
      // carries view state only, never mutation state.
      pending =
        if m8Readonly then Nil
        else outstandingCommandIds.map { commandId =>
          val pending = state.pending(commandId)
          val (key, cid, rev, nodeId) = pending.intent match
            case WireIntent.ClaimConversation(t) => ("claimConversation", Some(t.conversationId), Some(t.observedRev.toString), None)
            case WireIntent.ReleaseClaim(t) => ("releaseClaim", Some(t.conversationId), Some(t.observedRev.toString), None)
            case WireIntent.HistoryRequested(n) => ("historyRequested", None, None, Some(n))
          UiState.SavedPending(commandId, key, cid, rev, nodeId)
        },
      camera = Some(UiState.SavedCamera(
        scale = cameraVar.now().scale,
        offsetX = cameraVar.now().offsetX,
        offsetY = cameraVar.now().offsetY,
        stage = ZoomStage.wireKey(stageVar.now()),
      )),
      // TRUE view locator (v5): separate from the pinned selection above.
      viewAnchor = viewLocatorNow(),
      folds = folds.now(),
      // Generations persist across remounts (UiState v4): the fresh mount
      // CONTINUES them — its first window is a NEW generation, never a reuse.
      windowGeneration = Some(m2Stream.currentWindowGeneration),
      historyGeneration = Some(m2Stream.currentHistoryGeneration),
      // M3 additive keys: the outstanding plant command + draft selection,
      // BOUND to the actor that submitted it (a remount under a DIFFERENT
      // actor purges them — no prior id leaks across a re-auth).
      // M8 lane E: a DECLARED read-only surface NEVER persists the plant
      // draft/pending (no m3 mutation state survives into a read-only
      // remount — "do not persist prior commands").
      plantPending =
        if m8Readonly then None else m3Plant.currentState.pending,
      plantWorkspace =
        if m8Readonly then None else m3Plant.currentState.workspace,
      plantProfile =
        if m8Readonly then None else m3Plant.currentState.profile,
      plantActor =
        if m8Readonly then None else m3Plant.currentState.pendingActor,
      // M4 additive keys (browser/m4-controls.md): palette, view-private
      // filters (ids + booleans + time only — never the search text) and
      // the pinned multi-selection (ids + captured revisions only).
      palette = Some(Palette.wireKey(m4PaletteVar.now())),
      filters = Some(savedFiltersOf(m4Filters.now())),
      multi = Some(savedMultiOf(m4Sel.now())),
    ))

  private def savedFiltersOf(f: M4Filters.State): UiState.SavedFilters =
    val (mode, from, to) = f.time match
      case M4Filters.TimeRange.All => ("all", None, None)
      case M4Filters.TimeRange.Last(d) => (d.toString, None, None)
      case M4Filters.TimeRange.Custom(a, b) => ("custom", Some(a), Some(b))
    UiState.SavedFilters(
      excludedWorkspaces = f.excludedWorkspaces.toList.sorted,
      excludedOutcomes = f.excludedOutcomes.toList.sorted,
      excludedActions = f.excludedActions.toList.sorted,
      failedOnly = f.failedOnly,
      unclaimedOnly = f.unclaimedOnly,
      timeMode = mode,
      timeFrom = from,
      timeTo = to,
    )

  private def savedMultiOf(s: M4Pure.State): UiState.SavedMulti =
    def savedPin(p: M4Pure.Pin): UiState.SavedPin =
      UiState.SavedPin(p.nodeId, p.conversationId, p.observedRev)
    UiState.SavedMulti(
      primary = s.primary.map(savedPin),
      extras = s.extras.map(savedPin),
    )