package darkforest.browser

import darkforest.screen.m2.{Camera, ForestLayout, ZoomStage}
import darkforest.screen.m4.Palette
import darkforest.wire.M2NodeRecord
import org.scalajs.dom

/**
 * M6 window bridge: the typed seam between the app's retained window rows
 * (ForestApp `renderRowsCache`, bounded to ≤ [[M6Window.MaxGraphRows]] rows
 * by the M2 window contract) and the REAL M6 graph pipeline
 * ([[M6GraphScene]] + [[M6GraphLayout]] -> [[ProgressiveScene.setGraphScene]]
 * / `draw`, C2 revision incl. `curveColors`).
 *
 * There is NO second layout/renderer here: this class only adapts inputs,
 * retains the minimum state needed for stability, and delegates.
 *
 * Responsibility split (milestone 6):
 *  - B (ForestApp) owns the DOM/canvas lifecycle, the camera input, the
 *    window request/refetch policy and calls [[draw]] from BOTH the default
 *    desktop path and the narrow (mobile) WebGL draw/pan/refetch path;
 *  - C owns [[M6GraphScene]], [[M6GraphLayout]] and the ProgressiveScene GL
 *    passes; this class never touches GL directly.
 *
 * Stability rules implemented here:
 *  1. NO slot-index geometry. The old row path placed row `i` at
 *     `origin + i * 80`; that is invalid for the graph (compressed branches,
 *     folded subtrees, per-subtree row intervals). All positions come from
 *     the ACTUAL [[M6GraphLayout]] geometry, keyed by stable node id.
 *  2. Build ONLY on real scene changes, decided by a STRUCTURAL snapshot
 *     BEFORE layout (rows list equality + scalar visual state + width/mode
 *     equality): no string hashing of geometry per tick.
 *     A camera-only (pan) tick skips layout, build and `setGraphScene`
 *     entirely and re-draws with the caller's camera UNCHANGED (deliberate
 *     zoom/pan is never overridden, and the anchor is never applied twice).
 *     M7 CACHE FIX: world geometry is zoom-invariant (M6GraphLayout
 *     `Metrics.of`), so a ZOOM tick is a camera-only tick too — no rebuild
 *     per scale change. The single scale-sensitive piece is the coarse-
 *     pointer fold hit footprint, adjusted at PICK time (never in layout)
 *     and re-pushed only when its bucketed effective target changes.
 *  3. Rebase without jumping, only on real window/data reflow:
 *     - `previousY` is retained in WINDOW-LOCAL coordinates (placed Y minus
 *       the top inset) so an origin translation can never feed back a
 *       stale-inset relaxation target (that drifts);
 *     - anchor compensation runs ONLY when the rows list actually changed
 *       (reflow), NEVER at the top (a new root must simply become the new
 *       top) and exactly once per rebuild: the camera offset moves by the
 *       anchor's ACTUAL graph (dx, dy) delta via [[M6GraphLayout.anchorDelta]];
 *     - EXCEPTION — a DELIBERATE INDIVIDUAL FOLD TOGGLE (a single retained
 *       id whose ACTUAL `folded` row state flipped to the fold-set truth;
 *       the fold-set diff only registers the pending intent and survives
 *       the intermediate redraws while rows are still unfolded) keeps the
 *       TOGGLED node stationary on screen even at the top (original fold
 *       behavior); the compensated camera is published via [[lastCamera]]
 *       and B must persist it (camera lockstep) instead of adding its own
 *       origin compensation for that toggle;
 *     - preferred alternative for B: translating `windowOriginY` (the
 *       `topInset`) instead of snapping the camera is fully supported — an
 *       inset-only change TRANSLATES the retained scene in the bridge
 *       (cards/curves/folds/geometry Y shifted, re-pushed) and leaves the
 *       camera untouched.
 *  4. Near-edge refetch ranges come from GRAPH geometry (real placed Y ->
 *     row index map), not slot pitch, so [[visibleRange]] stays honest for
 *     compressed branches; a linear pitch fallback covers pre-first-draw.
 *  5. Bounded GL text: the 1024x1024 atlas cannot hold 225 labeled cards.
 *     Label lines are pushed ONLY for cards inside the visible band plus a
 *     small overscan; the band is re-dirtied ONLY when the viewport edge
 *     crosses the cached band (pan within the band pushes nothing). The
 *     atlas cache in ProgressiveScene makes re-pushes cheap.
 *  6. M7 [M7-RESTORE-FOLDS] fold motion: an EXPLICIT fold action
 *     ([[beginFold]]/[[cancelFold]]) may animate through the sibling
 *     [[M7FoldMotion]] engine — this bridge only schedules, samples and
 *     pushes poses through the SAME [[pushScene]] (NO structural relayout
 *     per tick, retiring paint is inert and never outlives the motion).
 *     The clicked id is pinned to its PAINTED position: anchor
 *     compensation AND the relaxation target both read the painted scene
 *     (mid-flight pose included), never the relaxed semantic geometry, so
 *     repeated toggles cannot accumulate drift on either axis. Any
 *     unrelated/filter/unsafe structural change, [[clear]] or
 *     [[invalidate]] cancels the motion and settles to the exact target
 *     at once. Zoom is untouched by all of the above.
 *
 * `matchedIds` is NEVER derived from selection: selecting one card must not
 * reorder/dim the rest (that is [[M6GraphScene.build]]'s matched-set
 * semantics). Default None; B may pass an explicit search/filter match set
 * via the optional [[draw]] parameter.
 *
 * App offsets: pass `topInset = windowOriginY` and the app camera; the
 * geometry lives in app-continuous world space, [[bounds]] feeds the camera
 * pan clamps (clamped so world 0 stays reachable) and [[pitch]] is the
 * honest graph row pitch. The camera actually used for the last frame is
 * published through [[lastCamera]].
 */
final class M6Window:

  import M6Window.*

  // ------------------------------------------------------------- retained state
  private var lastRows: List[M2NodeRecord] = Nil
  private var lastResult: Option[M6GraphScene.Result] = None
  private var lastRowIndex: Map[String, Int] = Map.empty
  private var lastMetrics: Option[M6GraphLayout.Metrics] = None
  private var lastPreviousYLocal: Map[String, Double] = Map.empty
  private var lastTopInset: Double = 0.0
  private var lastCameraValue: Option[Camera] = None
  private var lastAnchorShiftValue: Option[(Double, Double)] = None

  // Structural snapshot (compared with plain equality BEFORE any layout).
  private var snapStage: ZoomStage = ZoomStage.Full
  private var snapPalette: Palette = Palette.Forest
  private var snapSelected: Option[String] = None
  private var snapMulti: Set[String] = Set.empty
  private var snapFolds: Set[String] = Set.empty
  /** H8: a registered single fold-toggle INTENT, retained across the
   *  intermediate redraws while the server rows are still unfolded; only
   *  the APPLIED row state (below) anchors compensation. */
  private var pendingFoldToggle: Option[String] = None
  /** M7 [M7-RESTORE-FOLDS]: the registered EXPLICIT fold intent
   *  ([[beginFold]]) — (clicked anchor id, None for the toolbar-all
   *  action; the fold set the app is about to set). DURABLE across
   *  intermediate redraws (rows not yet applied) and late row
   *  replacements; consumed once the rows apply it, superseded by the
   *  next [[beginFold]], dropped by [[cancelFold]]. */
  private var foldActionIntent: Option[(Option[String], Set[String])] = None
  /** Sibling interpolation engine (M7FoldMotion owns the pose math and
   *  the inert retiring paint; this class only schedules, samples and
   *  pushes — no pose logic lives here). */
  private val motion = new M7FoldMotion
  /** True from [[motion.start]] until the exact settle push lands. */
  private var settling = false
  /** The latest PAINTED result (mid-flight pose included). The anchor,
   *  the reversal source and the relaxation pin are ALWAYS the PAINTED
   *  scene — never the relaxed semantic geometry (the r2 drift
   *  765->762.6->809->857.2 came from relaxing against retained
   *  positions instead of what the user sees). */
  private var lastPose: Option[M6GraphScene.Result] = None
  /** MAC-R2 (simplified): REVERSAL HOLD — a same-ID reclick mid-exit
   *  (opposite to the snapshotted fold set) while the explicit fold
   *  motion is active PAUSES timeline progression (bounded, ~420ms max)
   *  while the WS rows lag. The scene ALREADY retains the last painted
   *  pose, so the hold draws without pushing; release ([[releaseHold]])
   *  shifts the motion timeline past the held interval (sibling
   *  `motion.delayBy`) — the old motion resumes smoothly from the frozen
   *  progress (no jump, never zero). Cleared on apply / re-toggle /
   *  cancel / clear / invalidate / timeout / reduced motion. */
  private var holdSince: Option[Double] = None
  /** The explicit fold ID currently animating (same-ID reversal detect). */
  private var activeExplicitId: Option[String] = None
  /** MAC-R1: the layout-affecting shape key of the LAST laid-out frame.
   *  When a new draw has the SAME shape (ids/order/parent/depth/folded/
   *  dims/topInset/mode/matched set), the prior geometry is reused
   *  VERBATIM via [[M6GraphScene.build]]'s `retainedLayout` — the 80:20
   *  previousY relaxation is NOT rerun, so metadata/selection/theme/label
   *  updates cannot move cards (the +9.74px MAC-R1 drift). */
  private var lastShapeKey: Option[M6Window.ShapeKey] = None
  /** MAC-R1: the durable CLICKED fold pin (node id). Retained across
   *  later NON-USER structural updates while the target is still placed,
   *  compensated exactly against the painted pose. Cleared by a new
   *  toolbar-all intent, [[cancelFold]], [[clear]]/[[invalidate]], an
   *  aggregate/geometry-mode change, or a dropped target. */
  private var pinnedFoldAnchor: Option[String] = None
  private var snapMatched: Option[Set[String]] = None
  private var snapWidth: Double = -1.0
  private var snapMobile: Boolean = false
  /** [M7-NEW-TREE-WEBGL]: planner permission rides the snapshot. */
  private var snapPlannerEnabled: Boolean = false
  private var hasSnapshot = false
  /** M7: the fold-hit bucket key of the LAST pushed folds (base key when
   *  no coarse expansion rides them). Zoom-invariant geometry means the
   *  camera scale itself is NOT part of the structural snapshot. */
  private var lastFoldHitKey: Double = FoldHitBaseKey

  // Label-band bookkeeping (bounded atlas uploads).
  private var labelBand: Option[LabelBand] = None
  private var lastLabeledTextChars = 0
  private var lastLabeledCards = 0

  private var forcePush = false
  private var paletteApplied: Option[Palette] = None

  // ------------------------------------------------------------- public API

  /** True until the first draw has produced geometry. */
  def isEmpty: Boolean = lastResult.isEmpty

  /** MAC-R2 (simplified): release a reversal hold by SHIFTING the motion
   *  timeline past the held interval (sibling `motion.delayBy`) — the
   *  old motion resumes smoothly from the frozen progress (no jump,
   *  never zero). The motion itself is NEVER cleared here (teardown
   *  paths clear it themselves). */
  private def releaseHold(): Unit =
    holdSince.foreach { since =>
      val held = dom.window.performance.now() - since
      if held > 0.0 then motion.delayBy(held)
      holdSince = None
    }

  /** M7 [M7-RESTORE-FOLDS]: register an EXPLICIT fold action BEFORE the
   *  app's fold set changes. `anchor` is the clicked node id (None for
   *  the toolbar collapse/expand-all action); `nextFolds` is the fold set
   *  the app is about to set. Durable across intermediate redraws and
   *  late replacements until the rows apply it. */
  def beginFold(anchor: Option[String], nextFolds: Set[String]): Unit =
    // MAC-R2 (simplified): arm a reversal hold ONLY for a SAME-ID
    // reversal of the currently-animating explicit fold (nextFolds
    // opposite to snapFolds for that id) while the motion is active and
    // a painted pose exists. The hold pushes NOTHING (the scene already
    // retains the last painted pose) — it merely pauses timeline
    // progression (bounded) until the rows apply. ANY other action
    // releases the hold: the timeline shifts past the held interval and
    // the old motion keeps ticking SMOOTHLY (finished exits are never
    // resurrected).
    val reversalHold = anchor match
      case Some(id) =>
        activeExplicitId.contains(id) && settling && motion.active &&
          lastPose.isDefined &&
          nextFolds.contains(id) != snapFolds.contains(id)
      case None => false
    if reversalHold then
      holdSince = Some(dom.window.performance.now())
      foldActionIntent = Some((anchor, nextFolds))
    else
      releaseHold()
      // A return to the CURRENT folded truth (the retained rows already
      // agree with nextFolds) leaves an OBSOLETE pending intent: clear
      // it so the existing motion ticks smoothly to the real state.
      if lastRows.nonEmpty &&
        lastRows.forall(r => r.folded == nextFolds.contains(r.id)) then
        foldActionIntent = None
      else
        foldActionIntent = Some((anchor, nextFolds))
    // MAC-R1: a NEW toolbar-all intent (no anchor) clears the clicked pin.
    if anchor.isEmpty then pinnedFoldAnchor = None

  /** M7: cancel the pending fold intent and any in-flight fold motion
   *  (filter changes, unsafe state, anything non-explicit). The next
   *  draw settles to the exact target immediately. */
  def cancelFold(): Unit =
    foldActionIntent = None
    pendingFoldToggle = None
    pinnedFoldAnchor = None
    holdSince = None
    activeExplicitId = None
    motion.clear()
    settling = false
    lastPose = None
    // Dirty the label band: the next draw MUST push the settled, non-
    // retiring semantic target even when structureSame holds and the
    // band would otherwise cover (otherwise stale exits stay on screen).
    labelBand = None

  /** M7: true while fold motion is in flight (poses pending or an exact
   *  settle push outstanding) — F3 schedules requestProgressiveDraw via
   *  rAF while this is true. */
  def animating: Boolean = settling || motion.active || holdSince.isDefined

  /**
   * Build and draw ONE graph frame for `rows` (the retained window, in
   * server order; bounded to [[M6Window.MaxGraphRows]] rows).
   *
   *  - `rows`          — the renderRowsCache slice (NEVER the unfiltered
   *                     orderedRowsCache; layout reads THIS list for both
   *                     geometry and the refetch index map);
   *  - `camera`        — the app camera in app-continuous coordinates; a
   *                     camera-only tick draws it UNCHANGED;
   *  - `width/height`  — the ACTUAL canvas CSS size (hit rects and gestures
   *                     use the same rect);
   *  - `stage`         — settled semantic stage; labels ride only Full;
   *  - `selected/multi`— primary selection and multi-set membership (card
   *                     rings only — never ordering/dimming);
   *  - `folds`         — the app's fold set (rides the structural snapshot);
   *  - `matchedIds`    — OPTIONAL explicit match set for the ORIGINAL
   *                     descendant-priority ordering + ancestor dimming
   *                     (search/filter results). Default None; NEVER fed
   *                     from selection.
   *  - `mobile`        — indented narrow-screen mode (layout + metrics);
   *  - `coarsePointer` — enlarges fold touch targets below zoom 1;
   *  - `topInset`      — app world offset (pass `windowOriginY`); changing
   *                     it translates the retained scene without touching
   *                     the camera;
   *  - `reducedMotion` — M7: skip fold animation entirely (settle to the
   *                     exact target); the app passes the OS preference;
   *  - `plannerEnabled` — [M7-NEW-TREE-WEBGL-20261226]: the NEW local
   *                     creation action rides as a SEPARATE optional card
   *                     ([[M6GraphScene.Result]].planner, built by the
   *                     renderer at the existing topInset). It is part of
   *                     the structural snapshot: a permission grant/revoke
   *                     invalidates the snapshot even on an otherwise
   *                     same-shape/metadata frame, revokes IMMEDIATELY and
   *                     is NEVER held; it never touches geometry, bounds,
   *                     counts or ids.
   */
  def draw(
      scene: ProgressiveScene,
      rows: List[M2NodeRecord],
      camera: Camera,
      width: Double,
      height: Double,
      stage: ZoomStage,
      palette: Palette,
      selected: Option[String],
      multi: Set[String],
      folds: Set[String],
      matchedIds: Option[Set[String]] = None,
      mobile: Boolean = false,
      coarsePointer: Boolean = false,
      topInset: Double = 0.0,
      reducedMotion: Boolean = false,
      plannerEnabled: Boolean = false,
  ): Unit =
    if width <= 0 || height <= 0 then return // degenerate frame: nothing honest to draw
    val metrics = M6GraphLayout.Metrics.of(camera.scale, mobile, coarsePointer, width)
    // M7: geometry no longer depends on camera scale; the ONLY scale-
    // sensitive piece is the coarse fold hit footprint, bucketed so small
    // zoom increments never re-push.
    val foldHitKey =
      if coarsePointer && camera.scale > 0.0 && camera.scale < 1.0 then
        M6GraphLayout.foldHitBucket(camera.scale)
      else FoldHitBaseKey

    // Palette (incl. the ORIGINAL viewport dot color from the browser-only
    // theme table) is applied once per palette change, before any push.
    if paletteApplied != Some(palette) then
      scene.setPalette(Palette.glColors(palette),
        Some(M6GraphScene.themeOf(palette).dot))
      paletteApplied = Some(palette)

    // M7: `folds` is DELIBERATELY absent from the structural snapshot —
    // the ACTUAL folded state lives in the RECORDS (row.folded), so the
    // app's fold-set PARAMETER alone must never rebuild. An intermediate
    // redraw before WS application (rows == lastRows, folds changed) is a
    // no-op frame: geometry stays EXACT. Rebuilding there re-relaxed
    // previousY (y*0.8 + target*0.2 against a stale retained target) with
    // anchorId=None — an UNCOMPENSATED geometry shift (the observed
    // 2.4->46px drift). The pending intent is retained across it.
    // MAC-R1: a DELIBERATE camera change (user pan/zoom — offset or scale
    // differing from the last painted camera) makes the durable clicked
    // pin stale: drop it here, BEFORE the pose/structureSame fast paths.
    // The bridge's rebase publishes the CORRECTED camera through
    // [[lastCamera]] and B stores it back, so plain (non-user) updates
    // compare equal and never drop the pin. Pose/camera-only ticks keep
    // the camera they drew, hence equality there.
    if lastCameraValue.exists(_ != camera) then pinnedFoldAnchor = None

    // ---- MAC-R2 REVERSAL HOLD (simplified) ----
    // While holdSince is defined the scene ALREADY retains the last
    // painted pose (pushed by the last pose tick): the hold pushes
    // NOTHING, adds NO hits/content, and merely draws that retained pose
    // with the CURRENT camera while the WS rows lag — bounded by
    // [[M6Window.HoldMaxMs]]. Release ([[releaseHold]]) shifts the
    // motion timeline past the held interval (sibling `motion.delayBy`),
    // so the old motion resumes smoothly from the frozen progress; any
    // ineligible frame falls through to the EXISTING motion logic
    // (reducedMotion exact settle, reversal source lastPose, interrupt).
    if holdSince.isDefined then
      val now = dom.window.performance.now()
      // Hold ONLY while nothing material changed: bounded, no forced
      // push, no reduced motion, same planner/matched/stage/palette/
      // size/mode/topInset, AND (rows unchanged OR the exact shape is
      // unchanged) — changed/removed rows are NEVER hidden under a hold.
      val holdOk = now - holdSince.get < M6Window.HoldMaxMs &&
        !reducedMotion && !forcePush &&
        plannerEnabled == snapPlannerEnabled &&
        snapMatched == matchedIds && snapStage == stage &&
        snapPalette == palette && snapWidth == width && snapMobile == mobile &&
        topInset == lastTopInset &&
        // M7 combined-r1: an ACTUAL representation change (the REAL rows'
        // aggregateRuns flips) is NEVER held — changed rows must not hide
        // under the frozen pose.
        rows.exists(_.aggregateRuns.isDefined) ==
          lastRows.exists(_.aggregateRuns.isDefined) &&
        (rows == lastRows || lastShapeKey.contains(
          M6Window.shapeKeyOf(rows, topInset, mobile, width, matchedIds)))
      if holdOk then
        // Retained pose only — draw, NO push. A coarse fold-hit bucket
        // change re-pushes the retained pose ONCE so pick targets stay
        // honest (fold hit fields only; geometry untouched).
        if foldHitKey != lastFoldHitKey && lastPose.exists(_.folds.nonEmpty) then
          lastPose.foreach { p =>
            pushScene(scene,
              withFoldHits(p, metrics, foldHitKey, coarsePointer, camera.scale),
              bandFor(camera, width, height, metrics), selected, stage)
            lastFoldHitKey = foldHitKey
          }
        scene.draw(camera, width, height, stage)
        lastCameraValue = Some(camera)
        lastAnchorShiftValue = None
        forcePush = false
        return
      else
        releaseHold()
        // Fall through to the EXISTING motion logic below.

    // [M7-NEW-TREE-WEBGL]: plannerEnabled rides the structural snapshot —
    // a permission grant/revoke invalidates it EVEN on an otherwise
    // same-shape/metadata frame (revoke is immediate, never held).
    val structureSame = hasSnapshot && lastResult.isDefined &&
      rows == lastRows && stage == snapStage && palette == snapPalette &&
      selected == snapSelected && multi == snapMulti &&
      matchedIds == snapMatched &&
      width == snapWidth && mobile == snapMobile &&
      plannerEnabled == snapPlannerEnabled

    // ---- M7 FOLD MOTION TICKS (poses only — NO structural relayout per
    // tick). Only while the structure is UNCHANGED: a structural draw
    // falls through to the rebuild path below (reversal / interruption).
    // EXCEPTION: an intermediate redraw while the rows still LAG a
    // registered fold action (folds param changed, rows identical) keeps
    // the motion alive — the reversal restarts from the latest pose when
    // the rows actually arrive, never jumping to the target mid-flight.
    // The rows-lag exception additionally requires the frame-invariant
    // fields: a filter/stage/palette/geometry-mode change during flight
    // must fall through to the rebuild path and INTERRUPT (no animation
    // after filter/revoke).
    val settlePoseTick = settling && !forcePush && lastResult.isDefined &&
      (structureSame ||
        (rows == lastRows && foldActionIntent.isDefined &&
          stage == snapStage && palette == snapPalette &&
          matchedIds == snapMatched && width == snapWidth && mobile == snapMobile &&
          plannerEnabled == snapPlannerEnabled))
    if settlePoseTick then
      if reducedMotion then
        // Reduced motion: settle to the EXACT non-retiring semantic target
        // with an EXPLICIT GL push — a band-covered fallthrough would skip
        // the push and leave stale exiting paint on screen indefinitely.
        motion.clear()
        settling = false
        lastPose = None
        lastResult.foreach { base =>
          val settled =
            withFoldHits(base, metrics, foldHitKey, coarsePointer, camera.scale)
          pushScene(scene, settled, bandFor(camera, width, height, metrics),
            selected, stage)
          scene.draw(camera, width, height, stage)
        }
        lastCameraValue = Some(camera)
        lastAnchorShiftValue = None
        forcePush = false
        return
      else if topInset != lastTopInset then
        // An origin move cancels the motion; fall through to the
        // camera-only path, which translates and pushes (dInset != 0).
        // Dirty the band as a belt-and-braces push guarantee.
        motion.clear()
        settling = false
        lastPose = None
        labelBand = None
      else if motion.active then
        val now = dom.window.performance.now()
        val pose0 = motion.sample(now)
        // M7: recompute the coarse fold footprint at the CURRENT camera
        // scale on EVERY pose push — zoom can change mid-flight and the
        // pick target must always reflect the camera actually drawn.
        val pose =
          withFoldHits(pose0, metrics, foldHitKey, coarsePointer, camera.scale)
        lastPose = Some(pose) // latest painted: reversal source + pin
        pushScene(scene, pose, bandFor(camera, width, height, metrics),
          selected, stage)
        lastFoldHitKey = foldHitKey
        scene.draw(camera, width, height, stage) // deliberate camera: untouched
        lastCameraValue = Some(camera)
        lastAnchorShiftValue = None
        forcePush = false
        return
      else
        // Finished: settle to the EXACT target ONCE — retiring paint can
        // never outlive the animation (no stale exits past the end).
        settling = false
        motion.clear()
        lastPose = None
        activeExplicitId = None
        holdSince = None
        lastResult.foreach { base =>
          val settled =
            withFoldHits(base, metrics, foldHitKey, coarsePointer, camera.scale)
          pushScene(scene, settled, bandFor(camera, width, height, metrics),
            selected, stage)
          scene.draw(camera, width, height, stage)
        }
        lastCameraValue = Some(camera)
        lastAnchorShiftValue = None
        forcePush = false
        return

    if structureSame && !forcePush then
      // CAMERA-ONLY TICK (pan, ZOOM, inset): no layout, no build, no
      // signature hashing. Geometry is zoom-invariant (M7), so a scale
      // change lands here instead of forcing a rebuild.
      val dInset = topInset - lastTopInset
      var result = lastResult.get
      if dInset != 0.0 then
        // Origin translation IN THE BRIDGE (preferred over camera snap):
        // shift the retained geometry wholesale; previousY stays local so
        // no stale-inset relaxation can drift.
        result = translate(result, dInset)
        lastResult = Some(result)
        // MAC-R1: keep the shape key's topInset term IN SYNC with the
        // translation — the translated geometry IS layout(newTopInset) of
        // the same shape (window-local relaxation targets are inset-
        // invariant), so a same-structure metadata update next reuses the
        // translated geometry instead of rerunning relaxation against the
        // moved inset. (None stays None.)
        lastShapeKey = lastShapeKey.map { case (rowsPart, _, mode, w, matched) =>
          (rowsPart, topInset, mode, w, matched)
        }
      lastTopInset = topInset
      val band = bandFor(camera, width, height, metrics)
      // A fold-hit key change only warrants a re-push when there ARE
      // folds to re-bind (a leaf-only window has nothing to update).
      val foldKeyChanged = foldHitKey != lastFoldHitKey && result.folds.nonEmpty
      if dInset != 0.0 || foldKeyChanged ||
        !bandCovers(labelBand, visibleBand(camera, width, height)) then
        // Push triggers, each in EVERY stage (not only Full) — label
        // trimming still applies:
        //  - origin translation: the translated geometry is pushed wholesale;
        //  - coarse fold-hit bucket change: the PICK-time touch footprint
        //    is re-bound (fold hit fields only; geometry untouched);
        //  - label band edge crossed (C-REAL-3): the band is an atlas-
        //    capacity bound, never a stage gate, so a pan/zoom at 40% can
        //    never leave visible cards with stale/zero label lines. ALL
        //    hit geometry (cards, folds, curves) is retained unchanged;
        //    only atlas-bound text lines are re-bound.
        // Small zoom increments inside the band hysteresis and inside one
        // fold-hit bucket push NOTHING (no atlas texture churn).
        pushScene(scene,
          withFoldHits(result, metrics, foldHitKey, coarsePointer, camera.scale),
          band, selected, stage)
        lastFoldHitKey = foldHitKey
      scene.draw(camera, width, height, stage)
      lastCameraValue = Some(camera) // deliberate camera movement: untouched
      lastAnchorShiftValue = None
      forcePush = false
      return

    // ---- REAL CHANGE (first draw, data/window reflow, or visual state) ----
    forcePush = false
    val rowsChanged = hasSnapshot && lastResult.isDefined && rows != lastRows
    // M7 combined-r1: an ACTUAL aggregate <-> individual REPRESENTATION
    // change, read from the REAL rows' `aggregateRuns` — NEVER the
    // requested stage (rows arrive late). A representation transition is a
    // WHOLESALE target change: the frame must lay out the DETERMINISTIC
    // CANONICAL target (previousY = Map.empty, no retained-geometry reuse,
    // no stale anchor/pin compensation) — akin an explicit applied fold.
    val reprChanged = rowsChanged && rows.nonEmpty && lastRows.nonEmpty &&
      rows.exists(_.aggregateRuns.isDefined) !=
        lastRows.exists(_.aggregateRuns.isDefined)
    val atTop = -camera.offsetY <= 1.0
    // DELIBERATE INDIVIDUAL FOLD TOGGLE (H6/H8): the original keeps the
    // folded node STATIONARY on screen, even at the top. H8: the fold-set
    // diff is CONSUMED by the intermediate redraw that happens while the
    // server rows are still UNFOLDED, so it can never be the anchor by
    // itself — it only REGISTERS a pending intent. The anchor comes from
    // the ACTUAL row state: a single retained id whose `folded` flipped
    // versus the previous rows AND whose new state is the fold-set truth.
    // Mass collapse (several flips), unrelated pan/reflow, new roots and
    // filters never match, and intermediate empty/unchanged rows yield
    // no anchor (fail-safe: anchorDelta returns None for unknown ids).
    val appliedTruth: String => Boolean =
      id => rows.exists(r => r.id == id && r.folded == folds.contains(id))
    val foldIntent: Option[String] =
      if hasSnapshot then
        val d = (folds -- snapFolds) ++ (snapFolds -- folds)
        if d.size == 1 then Some(d.head) else None
      else None
    foldIntent.foreach { t =>
      // Register/clear the pending intent; an intermediate redraw (rows
      // not yet applied) must NOT consume it.
      if appliedTruth(t) then pendingFoldToggle = None
      else pendingFoldToggle = Some(t)
    }
    val flippedIds: List[String] =
      if rowsChanged then
        rows.filter(r =>
          lastRows.find(_.id == r.id).exists(_.folded != r.folded)).map(_.id)
      else Nil
    val appliedToggle: Option[String] =
      if rowsChanged && flippedIds.size == 1 && appliedTruth(flippedIds.head) then
        Some(flippedIds.head)
      else None
    // Fallback: the registered intent applied without the row-diff
    // heuristic catching it (e.g. wholesale window replacement — the id
    // is retained but its prior folded state is unknown to lastRows).
    val pendingApplied: Option[String] =
      pendingFoldToggle.filter { t =>
        appliedTruth(t) &&
          lastRows.exists(r => r.id == t && r.folded != folds.contains(t))
      }

    // ---- M7 [M7-RESTORE-FOLDS]: EXPLICIT fold-intent evaluation ----
    // Applied when EVERY row already agrees with the intended fold set:
    // intermediate redraws (rows lagging) keep the intent pending, and a
    // late wholesale replacement is caught by the same agreement test.
    val parentOf: String => Option[String] =
      id => rows.find(_.id == id).flatMap(_.parent)
    val (intentAnchorApplied, intentApplied, collapsedNew, intentExplicit) =
      foldActionIntent match
        case None => (None, false, Set.empty[String], false)
        case Some((anchor, next)) =>
          val applied =
            rows.nonEmpty && rows.forall(r => r.folded == next.contains(r.id))
          if !applied then (None, false, Set.empty[String], false)
          else
            // EXPLICIT scope: every flip is the clicked node itself or a
            // descendant of it (toolbar action None: any flip is explicit).
            val explicit = anchor.forall { a =>
              flippedIds.forall(f => f == a || M6Window.underAnchor(f, a, parentOf))
            }
            // ONLY newly-closed explicit ids ride the motion's collapsed
            // set (reopening flips animate as entering, not collapsing).
            val closed = flippedIds.filter(f =>
              rows.exists(r => r.id == f && r.folded)).toSet
            (anchor, true, closed, explicit)
    if intentApplied then
      foldActionIntent = None // consumed once applied
      // Lag CLEAR: a toolbar action (no anchor) consumes any stale
      // single-toggle registration — e.g. a rapid double click returning
      // to the old fold set must not leave a pending toggle behind.
      if intentAnchorApplied.isEmpty then pendingFoldToggle = None

    // Unrelated = anything that changes ORDERING, LABELS or the FRAME
    // (filter/matched set, stage, palette, geometry-affecting width/mode).
    // Selection/multi ride ONLY card rings (geometry-invariant, never
    // ordering/dimming per the class contract) and never cancel motion.
    val unrelatedChange =
      snapMatched != matchedIds || snapStage != stage ||
        snapPalette != palette || snapWidth != width || snapMobile != mobile ||
        plannerEnabled != snapPlannerEnabled

    // ---- MAC-R1: SHAPE-GATED LAYOUT REUSE ----
    // Shape = everything that determines PLACEMENT (the layout projection
    // of each record in row order + topInset + geometry mode/width +
    // matched ordering). Style-only inputs (selection rings, palette,
    // labels, conversation/assignment metadata) are deliberately absent:
    // when the shape is unchanged the prior geometry is reused VERBATIM
    // (retainedLayout) and the 80:20 previousY relaxation is NOT rerun, so
    // metadata/selection/theme updates leave every card EXACTLY put.
    val currentShapeKey =
      M6Window.shapeKeyOf(rows, topInset, mobile, width, matchedIds)
    val shapeSame = lastShapeKey.contains(currentShapeKey)
    // MAC-R1: protect an in-flight fold motion from a same-shape refresh.
    // Rebuild the retained target with the FRESH styles at EXACT retained
    // positions, update the retained state, but do NOT push or compensate
    // — the motion continues and settles onto the refreshed target. (A
    // revoke/filter is `unrelatedChange` and still interrupts above.)
    val animateFold =
      intentApplied && intentExplicit && flippedIds.nonEmpty &&
        !reducedMotion && !unrelatedChange
    val deferMotionRefresh = settling && shapeSame && !reprChanged &&
      !unrelatedChange && !intentApplied && !animateFold
    // MAC-R1: an aggregate/geometry-mode change drops the clicked pin.
    // M7 combined-r1: an ACTUAL representation change (real rows'
    // aggregateRuns flips) drops it too — a pin carried over from the
    // other representation would fight the canonical target.
    if stage != snapStage || mobile != snapMobile || reprChanged then
      pinnedFoldAnchor = None
    // M7: an in-flight motion is interrupted by ANY structural change
    // that is not a new safe explicit fold (a reversal restarts from the
    // latest painted pose instead); settle to the exact target at once.
    // MAC-R1 EXCEPTION: a same-shape style refresh is DEFERRED (the
    // motion continues and settles onto the refreshed target) — it is
    // never an interruption. A revoke/filter (`unrelatedChange`) still is.
    if settling && !deferMotionRefresh &&
      (!intentApplied || !intentExplicit || unrelatedChange) then
      motion.clear()
      settling = false
      lastPose = None
      holdSince = None
      activeExplicitId = None

    val foldAnchor: Option[String] =
      if intentApplied then intentAnchorApplied
      else appliedToggle.orElse(pendingApplied)
    foldAnchor.foreach { t =>
      if pendingFoldToggle.contains(t) then pendingFoldToggle = None
    }
    // Anchor compensation ONLY for real reflow, NEVER at the top for
    // ordinary changes (a new root must become the new top), and exactly
    // once per rebuild — except the deliberate fold toggle above.
    val anchorId: Option[String] =
      foldAnchor match
        case Some(t) => Some(t)
        case None if reprChanged =>
          // M7 combined-r1: a representation change gets NO generic reflow
          // compensation — the painted and result geometries are DIFFERENT
          // representations; a delta across them is meaningless (the stale
          // anchor/pin fight). The pin is dropped above as well.
          None
        case None =>
          // MAC-R1: the durable clicked pin (anchor ID, not camera coords)
          // survives later non-user structural updates while still placed;
          // it falls back to the generic reflow anchor otherwise.
          pinnedFoldAnchor.orElse(
            if rowsChanged && !atTop then
              lastResult.flatMap(r => chooseAnchor(r.geometry, camera))
            else None)

    // Relaxation targets are WINDOW-LOCAL: M6GraphLayout.layout relaxes
    // against the prior LOCAL y and applies topInset AFTERWARDS — feeding
    // back inset-shifted targets would misalign parents (H5: 30px at
    // firstRowY 165).
    // M7: the pin/anchor source is the PAINTED scene (mid-flight pose
    // included) — NEVER the relaxed semantic geometry. The clicked id's
    // relaxation target is pinned to its PAINTED window-local y, so
    // repeated toggles cannot accumulate drift, and no-op rebuilds keep
    // the painted target (no priorY drift). No compensation feedback:
    // the camera correction below never feeds back into geometry.
    val painted: Option[M6GraphScene.Result] =
      if settling then lastPose.orElse(lastResult) else lastResult
    // MAC-R2: an EXPLICIT APPLIED fold toggle — clicked fold, toolbar
    // all, reversal; desktop/mobile, reduced/normal alike — lays out
    // with previousY = Map.empty: the DETERMINISTIC CANONICAL target
    // placement, with NO 80:20 relaxation blend against retained
    // positions. User-validated: the blend was the residual drift that
    // left children at wrong positions and moved the root after a
    // nested toggle (r1-a2 y=173.5 reopening at 233.9; root 478.5 ->
    // 538.324). Ordinary NON-fold live reflow keeps the retained
    // window-local targets unchanged; the persistent pin and its
    // compensation against the CURRENT PAINTED geometry (current pose
    // for motion.start, exact target after) are untouched below.
    val explicitFoldApplied =
      intentApplied || appliedToggle.isDefined || pendingApplied.isDefined
    // M7 combined-r1: an ACTUAL representation change lays out the
    // DETERMINISTIC CANONICAL target too (previousY = Map.empty,
    // independent of lastPreviousYLocal) — akin an explicit applied fold.
    val previousY =
      if explicitFoldApplied || reprChanged then Map.empty[String, Double]
      else lastPreviousYLocal
    val result = M6GraphScene.build(
      records = rows,
      metrics = metrics,
      previousY = previousY,
      selection = selected,
      withLabels = stage == ZoomStage.Full,
      palette = palette,
      topInset = topInset,
      matchedIds = matchedIds, // NEVER derived from selection/multi
      // MAC-R1: same shape => reuse the prior geometry VERBATIM (layout
      // not rerun, no relaxation); cards/curves/folds still rebuild from
      // the fresh records (new styles/metadata). M7 combined-r1: a
      // representation change NEVER reuses the retained geometry — the
      // canonical target layout must be laid out FRESH.
      retainedLayout =
        if shapeSame && !reprChanged then lastResult.map(_.geometry) else None,
      // [M7-NEW-TREE-WEBGL]: the optional planner card (renderer-built at
      // the existing topInset). Shape-gated layout reuse is UNAFFECTED —
      // the planner is a separate card, never geometry/bounds/counts/ids.
      plannerEnabled = plannerEnabled,
    )
    // MAC-R1 pin lifecycle: an explicit fold sets/moves the pin; a dropped
    // target (no longer placed) removes it.
    foldAnchor.foreach(t => pinnedFoldAnchor = Some(t))
    pinnedFoldAnchor = pinnedFoldAnchor.filter(result.geometry.byId.contains)

    val anchorShift: Option[(Double, Double)] =
      if deferMotionRefresh then None // no compensation on a deferred refresh
      else anchorId match
        case Some(id) =>
          // M7: compensation measures against the PAINTED geometry (what
          // the user sees), not the relaxed semantic geometry — the
          // clicked node holds its screen position across cycles.
          painted.flatMap(r =>
            M6GraphLayout.anchorDelta(r.geometry, result.geometry, id))
        case None => None
    lastAnchorShiftValue = anchorShift
    val corrected = anchorShift match
      case Some((dx, dy)) =>
        Camera(camera.scale, camera.offsetX - dx, camera.offsetY - dy)
      case None => camera

    // Multi-selection rings (build marks only the primary `selection`).
    val marked = result.cards.map { c =>
      if multi.contains(c.id) then c.copy(selectedFlag = 1.0f) else c
    }
    val markedResult = result.copy(cards = marked)

    // C-REAL-2: NO stage-specific suppression or compact substitution for
    // individual graph nodes — every visible card carries its full
    // single-composition data at every zoom. The band trim inside
    // pushScene is a VISIBILITY bound (atlas capacity), not a stage gate,
    // and the atlas priority/overflow drop is the only text bound left.
    // M7: the coarse fold touch footprint is applied at PUSH/PICK time on
    // the retained folds (hit fields only — geometry untouched).
    val drawnResult =
      withFoldHits(markedResult, metrics, foldHitKey, coarsePointer, camera.scale)

    // Band from the CORRECTED camera (the frame actually drawn after any
    // anchor compensation), not the raw input camera.
    val band = bandFor(corrected, width, height, metrics)
    if deferMotionRefresh then
      // MAC-R1: deferred same-shape refresh — NO push this tick; the
      // in-flight motion continues and settles onto the refreshed target.
      ()
    else if animateFold then
      // M7: hand the sibling engine the previously PAINTED scene, the
      // target, ONLY the newly-closed explicit ancestors, and the world
      // shift aligning the painted geometry with the corrected camera
      // (oldCam offsets minus corrected offsets); draw the FIRST pose.
      val now = dom.window.performance.now()
      val (shiftX, shiftY) = lastCameraValue match
        case Some(c) => (c.offsetX - corrected.offsetX, c.offsetY - corrected.offsetY)
        case None => (0.0, 0.0)
      motion.start(painted.getOrElse(drawnResult), drawnResult, collapsedNew,
        shiftX, shiftY, now)
      settling = true
      // MAC-R2: track the animating explicit id (same-ID reversal detect);
      // the hold was already released (timeline shifted) — this motion
      // reverses FROM the held pose (lastPose).
      activeExplicitId = foldAnchor
      holdSince = None
      val pose = motion.sample(now)
      lastPose = Some(pose)
      // The push TRIMS label lines to the visible band (both axes) and
      // orders in-band cards first for atlas priority; geometry/hit
      // rects stay full.
      pushScene(scene, pose, band, selected, stage)
      scene.draw(corrected, width, height, stage)
    else
      // The push TRIMS label lines to the visible band (both axes) and
      // orders in-band cards first for atlas priority; geometry/hit
      // rects stay full.
      pushScene(scene, drawnResult, band, selected, stage)
      scene.draw(corrected, width, height, stage)

    // ---- retain state for the next tick ----
    // M7: retain the BASE-hit result (markedResult), NOT the pushed
    // drawnResult — a coarse footprint baked into the retained folds
    // would survive a return to zoom >= 1 (base key pushes unchanged and
    // the stale expansion would ride the pick rects). withFoldHits
    // re-derives the footprint from BASE fields on every push.
    lastRows = rows
    lastResult = Some(markedResult)
    lastRowIndex = rows.zipWithIndex.map { case (n, i) => n.id -> i }.toMap
    lastMetrics = Some(metrics)
    // Window-LOCAL relaxation targets (top inset excluded — an origin
    // translation must never feed back a stale-inset target).
    lastPreviousYLocal = markedResult.geometry.placed.map(p => p.id -> (p.y - topInset)).toMap
    lastTopInset = topInset
    lastCameraValue = Some(corrected)
    snapStage = stage; snapPalette = palette
    snapSelected = selected; snapMulti = multi; snapFolds = folds
    snapMatched = matchedIds
    snapWidth = width
    snapMobile = mobile
    snapPlannerEnabled = plannerEnabled
    lastFoldHitKey = foldHitKey
    lastShapeKey = Some(currentShapeKey)
    hasSnapshot = true

  /** Content bounds for the camera pan clamp ([[Camera.panBy]] /
   *  [[Camera.clampToContent]]): the ACTUAL placed graph extent in
   *  app-continuous world units, clamped so world 0 / the viewport top
   *  stays reachable (the reader can always return to the very top).
   *  None before the first draw or for an empty window. */
  def bounds: Option[(Double, Double, Double, Double)] =
    lastResult.flatMap { r =>
      if lastRows.isEmpty then None
      else
        val (minX, maxX, minY, maxY) = r.geometry.contentBounds
        Some((math.min(0.0, minX), maxX, math.min(0.0, minY), maxY))
    }

  /** The graph ROW pitch (metrics step) of the last build — the honest
   *  per-row distance for edge-margin/refetch heuristics; the linear slot
   *  pitch (80) is NOT valid for compressed branches. */
  def pitch: Double =
    lastMetrics.map(_.step).getOrElse(DefaultPitch)

  /** Force a re-push on the next [[draw]] (GL context restore, external
   *  scene reset). Geometry and state are kept; the palette/theme is
   *  re-applied on the next draw (GL state was lost with the context). */
  def invalidate(): Unit =
    forcePush = true
    paletteApplied = None
    // M7: a context restore drops any in-flight fold motion immediately;
    // the next draw re-pushes through the normal path. MAC-R1: the shape
    // key and clicked pin are dropped too (the GL scene is rebuilt fresh).
    motion.clear()
    settling = false
    lastPose = None
    lastShapeKey = None
    pinnedFoldAnchor = None
    holdSince = None
    activeExplicitId = None

  /** Full reset (window purge / view teardown): drop geometry, rows,
   *  camera history and snapshot; the palette is re-applied on the next
   *  draw. Drawing with an empty `rows` list also clears the GL scene
   *  through the normal path. */
  def clear(): Unit =
    lastRows = Nil
    lastResult = None
    lastRowIndex = Map.empty
    lastMetrics = None
    lastPreviousYLocal = Map.empty
    lastTopInset = 0.0
    lastCameraValue = None
    lastAnchorShiftValue = None
    pendingFoldToggle = None
    labelBand = None
    lastLabeledTextChars = 0
    lastLabeledCards = 0
    lastFoldHitKey = FoldHitBaseKey
    foldActionIntent = None
    pinnedFoldAnchor = None
    lastShapeKey = None
    holdSince = None
    activeExplicitId = None
    snapPlannerEnabled = false
    motion.clear()
    settling = false
    lastPose = None
    hasSnapshot = false
    forcePush = false
    paletteApplied = None

  /**
   * The row-index range around the viewport for the near-edge refetch
   * trigger (hasMore-gated, B's policy): indexes into the LAST drawn
   * `rows` list, mapped through the ACTUAL placed graph geometry (stable
   * id -> row index), extended by [[ForestLayout.OverscanRows]] on both
   * sides as prefetch margin. Falls back to a linear pitch estimate before
   * the first draw or when nothing is placed near the viewport. Offscreen
   * geometry is retained for exactly this purpose.
   */
  def visibleRange(camera: Camera, height: Double, count: Int): ForestLayout.Range =
    if count <= 0 || height <= 0 then ForestLayout.Range(0, 0)
    else
      val top = -camera.offsetY
      val bottom = top + height / camera.scale
      val margin = pitch
      lastResult match
        case Some(r) if r.geometry.placed.nonEmpty =>
          val near = r.geometry.placed.flatMap { p =>
            lastRowIndex.get(p.id).map(i => (i, p.y))
          }.filter { case (_, y) => y >= top - margin && y <= bottom + margin }
          if near.isEmpty then
            // Viewport between placed nodes: the nearest row by graph Y.
            r.geometry.placed.flatMap { p =>
              lastRowIndex.get(p.id).map(i => (i, math.abs(p.y - (top + bottom) / 2)))
            }.minByOption(_._2) match
              case Some((idx, _)) =>
                clampRange(ForestLayout.Range(
                  idx - ForestLayout.OverscanRows,
                  idx + 1 + ForestLayout.OverscanRows), count)
              case None => ForestLayout.Range(0, 0)
          else
            val from = near.map(_._1).min
            val until = near.map(_._1).max + 1
            clampRange(ForestLayout.Range(
              from - ForestLayout.OverscanRows,
              until + ForestLayout.OverscanRows), count)
        case _ =>
          // Linear fallback (pre-first-draw): graph pitch around the inset.
          val p = pitch
          val from = math.max(0, math.floor((top - lastTopInset) / p).toInt)
          val until = math.min(count,
            math.ceil((bottom - lastTopInset) / p).toInt + 1)
          ForestLayout.Range(from, math.max(from, until))

  /** The camera actually used for the last frame (compensated on reflow,
   *  untouched on camera-only ticks). B stores this back into `cameraVar`. */
  def lastCamera: Option[Camera] = lastCameraValue

  /** Graph locator: the world Y CENTER of the placed card for `id`
   *  (stable node id; None when the node is not in the last built window —
   *  e.g. folded away or outside the retained rows). For keyboard focus,
   *  anchor and saved-view restore. */
  def worldY(id: String): Option[Double] =
    lastResult.flatMap(_.geometry.byId.get(id)).map(_.y)

  /** Graph locator: the top-nearest node for `camera` — (id, world Y
   *  CENTER) of the placed node nearest the viewport top from below (or
   *  the bottom-most node when the viewport is above all content). The
   *  bridge's rebase anchor is exactly this node; B uses it for keyboard
   *  traversal and saved views. None before the first draw / empty window. */
  def nearestAnchor(camera: Camera): Option[(String, Double)] =
    lastResult.flatMap(r => chooseAnchorNode(r.geometry, camera))
      .map(p => (p.id, p.y))

  /** Diagnostics: the world (dx, dy) the anchor moved during the last
   *  REFLOW rebuild (the exact compensation applied). None when no
   *  compensation was warranted (first draw, camera-only tick, at top). */
  def lastAnchorShift: Option[(Double, Double)] = lastAnchorShiftValue

  /** Bounded-atlas diagnostics: cards that carried label lines into the
   *  last push and their total label characters (the 1024x1024 atlas
   *  budget proxy; ProgressiveScene.retainedByteEstimate counts the rest). */
  def labeledTextChars: Int = lastLabeledTextChars
  def labeledCardCount: Int = lastLabeledCards

  // ------------------------------------------------------------- internals

  /** Visible world band (+ modest overscan, BOTH axes): the ONLY cards
   *  whose label lines may ride the bounded 1024x1024 text atlas. */
  private final case class LabelBand(
      top: Double, bottom: Double, left: Double, right: Double)

  private def clampRange(r: ForestLayout.Range, count: Int): ForestLayout.Range =
    val from = math.max(0, math.min(count, r.from))
    val until = math.max(from, math.min(count, r.until))
    ForestLayout.Range(from, until)

  private def bandFor(
      camera: Camera, width: Double, height: Double,
      m: M6GraphLayout.Metrics,
  ): LabelBand =
    val v = visibleBand(camera, width, height)
    LabelBand(
      top = v.top - LabelOverscanRows * m.step,
      bottom = v.bottom + LabelOverscanRows * m.step,
      // Horizontal overscan: one card width (depth columns stay labeled
      // when a wide window spans several lanes).
      left = v.left - m.width,
      right = v.right + m.width)

  /** The VISIBLE-ONLY band (no overscan) — the hysteresis probe fed to
   *  [[bandCovers]] so small pans never re-push the atlas. */
  private def visibleBand(
      camera: Camera, width: Double, height: Double,
  ): LabelBand =
    LabelBand(
      top = -camera.offsetY,
      bottom = -camera.offsetY + height / camera.scale,
      left = -camera.offsetX,
      right = -camera.offsetX + width / camera.scale)

  /** Hysteresis test: the OLD (overscanned) band must CONTAIN the NEW
   *  VISIBLE-ONLY band. The overscan margin IS the tolerance (≥ 2 rows
   *  vertically, ≥ 1 card width horizontally — beyond the required ~1 row
   *  / 1/3 width), so a 1-2 px pan never re-pushes; a real edge crossing
   *  (visible content leaving the cached overscan) does. */
  private def bandCovers(old: Option[LabelBand], nowVisible: LabelBand): Boolean =
    old.exists(o =>
      o.top <= nowVisible.top && o.bottom >= nowVisible.bottom &&
        o.left <= nowVisible.left && o.right >= nowVisible.right)

  private def inBand(c: ProgressiveScene.SceneCard, b: LabelBand): Boolean =
    val cx = c.worldX + c.width / 2
    val cy = c.worldY + c.height / 2
    cx >= b.left && cx <= b.right && cy >= b.top && cy <= b.bottom

  /** Band trim + atlas priority order. Cards OUTSIDE the band keep full
   *  geometry (picking/hit rects complete) but lose their atlas-bound text
   *  lines; in-band cards come FIRST (atlas bake order = list order, so the
   *  visible cards win any atlas budget) while each group keeps the
   *  original (y, x) draw order from [[M6GraphScene]] (occlusion fidelity). */
  private def trimAndOrder(
      cards: List[ProgressiveScene.SceneCard], b: LabelBand,
  ): List[ProgressiveScene.SceneCard] =
    val (inb, out) = cards.partition(c => inBand(c, b))
    (inb ++ out).map { c =>
      if inBand(c, b) then c else c.copy(detail = c.detail.copy(lines = Nil))
    }

  /** Push one frame: bounded text only, full geometry, C2 curveColors. */
  private def pushScene(
      scene: ProgressiveScene, result: M6GraphScene.Result,
      band: LabelBand, selected: Option[String], stage: ZoomStage,
  ): Unit =
    // [M7-NEW-TREE-WEBGL]: the planner rides as a SEPARATE optional card
    // PREPENDED for the PUSH ONLY (first = highest atlas priority); it is
    // never geometry, bounds, row counts or ids.
    val trimmed = result.planner.toList ++ trimAndOrder(result.cards, band)
    // Bounded text accounting (atlas overflow guard): count the chars and
    // cards that will actually be baked/pushed this frame.
    lastLabeledTextChars = trimmed.foldLeft(0) { (acc, c) =>
      acc + c.detail.lines.foldLeft(0)((a, l) => a + l.text.length)
    }
    lastLabeledCards = trimmed.count(_.detail.lines.nonEmpty)
    labelBand = Some(band)
    scene.setGraphScene(
      newCards = trimmed,
      newEdges = Nil, // graph ancestry rides the CURVED connectors
      curves = result.curves,
      newFolds = result.folds,
      selection = selected,
      withLabels = stage == ZoomStage.Full,
      curveColors = result.curveColors, // C2: parent frame color per connector
      // C4: the ACTUAL selected palette's theme (background, dot grid,
      // meter colors). paletteApplied is always Some before any push:
      // draw() applies the palette up front, and invalidate() clears it
      // so a context-restore re-push re-applies it too.
      theme = paletteApplied.map(M6GraphScene.themeOf),
    )

  /** M7: apply the coarse-pointer fold touch footprint (a PICK-time
   *  adjustment via [[M6GraphLayout.foldHitFootprint]], never layout
   *  geometry) to the retained folds. Base key -> unchanged: the baked
   *  base hit fields ARE the base footprint. Within one bucket the exact
   *  zoom is used for the footprint (drift <= ~2 screen px per bucket). */
  private def withFoldHits(
      result: M6GraphScene.Result, m: M6GraphLayout.Metrics, key: Double,
      coarsePointer: Boolean, zoom: Double,
  ): M6GraphScene.Result =
    if key == FoldHitBaseKey then result
    else
      val (hx, hy, hw, hh) =
        M6GraphLayout.foldHitFootprint(m, zoom, coarsePointer)
      result.copy(folds = result.folds.map(f =>
        f.copy(hitX = hx, hitY = hy, hitW = hw, hitH = hh)))

  /** Wholesale world-Y translation of a retained result (origin move in
   *  the bridge; the camera is never snapped for this). The geometry's own
   *  curve list is translated too, so no stale curve coordinates survive. */
  private def translate(result: M6GraphScene.Result, d: Double): M6GraphScene.Result =
    val geom = result.geometry
    val placed = geom.placed.map(p => p.copy(y = p.y + d))
    val curves = result.curves.map(c =>
      c.copy(y1 = c.y1 + d, y2 = c.y2 + d, bendY = c.bendY + d))
    val folds = result.folds.map(f => f.copy(y = f.y + d))
    val cards = result.cards.map(c => c.copy(worldY = c.worldY + d))
    // [M7-NEW-TREE-WEBGL]: translate the planner with the inset shift too.
    val planner = result.planner.map(p => p.copy(worldY = p.worldY + d))
    result.copy(
      geometry = geom.copy(placed = placed, curves = curves, height = geom.height + d),
      cards = cards, curves = curves, folds = folds, planner = planner)

end M6Window

object M6Window:

  /** The retained window bound (M2 window contract; renderRowsCache is
   *  bounded to this size — this class never slices or pads it). */
  val MaxGraphRows: Int = 225

  /** Small label overscan (rows beyond the viewport kept labeled so a
   *  sub-band pan never needs an atlas re-push mid-glitch; modest — the
   *  1024x1024 atlas cannot afford wide bands). */
  private val LabelOverscanRows = 2

  /** Fallback pitch before the first build (desktop metrics at zoom 1). */
  private val DefaultPitch: Double =
    M6GraphLayout.Metrics.of(1.0).step

  /** Sentinel fold-hit key: no coarse expansion rides the pushed folds. */
  private val FoldHitBaseKey: Double = -1.0

  /** MAC-R2: the reversal hold is bounded — at most this many ms of
   *  frozen last-painted pose while the WS rows lag. */
  private val HoldMaxMs: Double = 420.0

  /** MAC-R1: the layout-affecting SHAPE of a frame — the ordered
   *  projection of each record onto the fields [[M6GraphLayout.layout]]
   *  actually reads (id, parent, depth, born, severity, state, badge,
   *  folded), plus topInset, geometry mode/width and the matched ordering
   *  set. Style-only inputs (selection, palette, labels, conversation /
   *  assignment metadata) are NOT part of the shape: a frame with an
   *  unchanged shape may reuse the prior geometry verbatim. PURE. */
  type ShapeKey =
    (List[(String, Option[String], Int, Double, Int, String, String, Boolean)],
      Double, Boolean, Double, Option[Set[String]])

  def shapeKeyOf(
      rows: List[M2NodeRecord], topInset: Double,
      mobile: Boolean, width: Double, matchedIds: Option[Set[String]],
  ): ShapeKey =
    (rows.map(r =>
      (r.id, r.parent, r.depth, r.born, r.severity, r.state, r.badge,
        r.folded)), topInset, mobile, width, matchedIds)

  /** M7: `id` is a DESCENDANT of `anchor` (bounded walk — the WindowSpec
   *  depth limit — cycle-safe). PURE. */
  private def underAnchor(
      id: String, anchor: String, parentOf: String => Option[String],
  ): Boolean =
    var cur = parentOf(id)
    var guard = 0
    while cur.isDefined && cur.get != anchor && guard < 64 do
      cur = parentOf(cur.get)
      guard += 1
    cur.contains(anchor)

  /** The retained anchor NODE: the placed node nearest the viewport top
   *  from below; when the viewport sits above all content, the bottom-most
   *  node. `(x, y)` — y is the card's vertical CENTER (layout convention). */
  private def chooseAnchorNode(
      geom: M6GraphLayout.Geometry,
      camera: Camera,
  ): Option[M6GraphLayout.Placed] =
    if geom.placed.isEmpty then None
    else
      val top = -camera.offsetY
      geom.placed.filter(_.y >= top).minByOption(_.y)
        .orElse(Some(geom.placed.maxBy(_.y)))

  private def chooseAnchor(
      geom: M6GraphLayout.Geometry,
      camera: Camera,
  ): Option[String] =
    chooseAnchorNode(geom, camera).map(_.id)
