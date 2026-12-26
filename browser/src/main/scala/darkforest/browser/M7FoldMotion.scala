package darkforest.browser

/**
 * M7 fold motion (M7-RESTORE-FOLDS): the ORIGINAL dashboard's fold
 * animation — darkforest/web/static/js/forest.js `draw` (the
 * `paintedBranches` / `frame()` block) — rebuilt as a PURE parent-local
 * interpolation engine between two [[M6GraphScene.Result]] frames. The
 * sibling M6Window bridge drives it with the caller's rAF clock (ms), its
 * own reduced-motion bypass, anchor clearance and camera correction; this
 * class never touches GL, DOM, timing or state outside itself.
 *
 * REPRODUCED FROM THE ORIGINAL (forest.js):
 *  - smoothstep easing `t*t*(3-2t)` for EVERY track and for the overall
 *    geometry-width/height mix;
 *  - retained/entering tracks 390 ms, exiting tracks 290 ms;
 *  - the stagger cascade: scene nodes are ordered by depth; a node
 *    "changes" when it is NOT in the target scene OR it is entering
 *    (absent before, or painted with alpha < 1 mid-flight). Changing
 *    nodes get hop level `level = level(parent) + 1`;
 *    `depthDelay = min(48, 144 / max(1, maxLevel - 1))`;
 *    `delay = depthDelay * (hasTarget ? level - 1 : maxExit - level) +
 *    min(depthDelay / 2, siblingIndex * 10)`, the sibling index counting
 *    CHANGING siblings before this node under the same parent (the
 *    cascade spreads outward from the folded ancestor, staggered per
 *    sibling);
 *  - parent-relative tracks: `fromX/Y` = painted pose minus the PAINTED
 *    parent pose, `toX/Y` = target pose minus the TARGET parent pose;
 *    each frame a node sits at `parent(animated) + mix(from, to, ease)`,
 *    so a hidden branch starts/ends at its parent's center and follows
 *    that parent through the whole cascade. Parents are strictly
 *    shallower than children, so ONE depth-ordered pass per frame is
 *    exact (no second pass, no ordering hazard);
 *  - reverse mid-flight WITHOUT jumps: `before` is whatever was PAINTED
 *    last (pose AND alpha — an alpha < 1 card counts as entering), so a
 *    second toggle re-animates from exactly the current painted values;
 *  - connectors stay attached every frame: the cubic desktop bezier and
 *    the mobile orthogonal polyline are re-derived from the ANIMATED
 *    parent/child poses with the exact [[M6GraphLayout]] endpoint
 *    formulas (tuck 5, bendY = parentY + step/2, turnX = parentX - 4);
 *    a curve whose parent left the scene freezes its last painted
 *    geometry while its alpha still fades (original: the link element
 *    keeps its `d`, only opacity animates);
 *  - cards honour the top-vs-center convention: placement `y` is the
 *    vertical CENTER; the card quad sits at `-cardHeight/2`, the fold
 *    quad at `(cardWidth, -foldHeight/2)`;
 *  - the frame bounds grow so the slowest departing branch (which can
 *    outlive the resize easing) stays inside the canvas until it has
 *    folded away.
 *
 * M7 CONTRACT DEVIATIONS (deliberate, per the M7 assignment):
 *  - RETIRING IS NARROWED: only nodes absent from the target that are
 *    DESCENDANTS OF AN EXPLICIT COLLAPSED ANCESTOR (`collapsed` = only
 *    the explicit closed ancestors) fade out. Unrelated exits (window
 *    reflow, filter changes) are NOT animated — they simply leave ("no
 *    unrelated exits"). Candidate sets above [[M7FoldMotion.MaxRetiring]]
 *    (225 = the M2 window bound [[M6Window.MaxGraphRows]]) are capped
 *    deterministically by (y, x) draw order.
 *  - Retiring cards/folds carry `retiring = true` on the sibling-owned
 *    trailing fields so the GL owner keeps them PAINT-ONLY (inert: no
 *    card pick, no fold pick, no a11y target — the original strips
 *    data-node/tabindex/inert on retiring graphics). This class sets the
 *    flag; consuming it for picks is the GL owner's job.
 *  - `shiftX/shiftY` is the world translation APPLIED TO THE OLD POSES to
 *    account for the caller's camera correction (the anchor delta the
 *    bridge already compensated). It is applied EXACTLY ONCE to every old
 *    pose: parent-relative offsets are invariant under a uniform shift,
 *    so the whole painted cascade translates uniformly and the correction
 *    is never double-applied (the caller passes it once, roots included).
 *  - No atlas baking, no WebSocket, no second layout: text lines ride
 *    unchanged inside each card's detail; only geometry/alpha/flags are
 *    interpolated.
 *
 * TIMING: all times are MILLISECONDS supplied by the caller (`now`). The
 * engine is passive: [[start]] captures the transition, [[sample]]
 * projects it, [[active]] reports pending frames, [[clear]] drops
 * everything. Reduced-motion bypass, anchor selection and clearance
 * belong to the caller (M6Window/B), never here.
 *
 * PLANNER CARRY-THROUGH: the planner tile rides
 * `M6GraphScene.Result.planner` (SEPARATE from cards/rows/geometry) and
 * is interpolated INDEPENDENTLY of the node tracks: ONE shifted
 * previous pose (x, y) — `before.planner` IS the painted pose, so
 * reversal re-animates from exactly there — to `after.planner`'s
 * worldX/Y (top-left), NO depth delay, the SAME 390 ms retained
 * duration, exact endpoints (the finish returns the exact `after`, so
 * no jitter). Movement happens ONLY when BOTH frames carry the
 * planner: a revoked planner (after.planner None) is omitted
 * immediately, mid-tween included; an incoming planner without a
 * painted predecessor is simply shown. No invented alpha, ids,
 * geometry or selection; never a track.
 */
final class M7FoldMotion:
  import M7FoldMotion.*

  // ------------------------------------------------------------- retained state
  private var target: Option[M6GraphScene.Result] = None
  private var startAt: Double = 0.0
  private var total: Double = 0.0
  private var running: Boolean = false
  /** Depth-ordered animation tracks (parents strictly before children). */
  private var tracks: List[Track] = Nil
  private var trackById: Map[String, Track] = Map.empty
  /** Scene order for OUTPUT lists: target placed order, then retiring. */
  private var sceneOrder: List[String] = Nil
  private var retiredIds: List[String] = Nil
  // Overall geometry mix (the original's oldWidth/oldHeight -> w/h).
  private var oldW: Double = 0.0
  private var oldH: Double = 0.0
  private var newW: Double = 0.0
  private var newH: Double = 0.0
  // Curve rebuild inputs (uniform per scene: mobile flag + row step/2).
  private var curveMobile: Boolean = false
  private var halfStep: Double = 0.0
  private var colorByChild: Map[String, (Float, Float, Float)] = Map.empty
  private var frozenCurveByChild: Map[String, M6GraphLayout.Curve] = Map.empty
  // Planner carry-through: the SINGLE shifted previous pose (x, y) used
  // ONLY when BOTH frames carry the planner (movement only then). None
  // -> the planner is shown/omitted exactly as `after` says (no
  // invented alpha, ids, or fades). Never rides geometry/cards/selection.
  private var plannerPrev: Option[(Double, Double)] = None

  // ------------------------------------------------------------- public API

  /** True while a transition is in flight (a frame is still pending). */
  def active: Boolean = running

  /**
   * Capture a fold transition.
   *
   *  - `before` — the CURRENT PAINTED scene, INCLUDING retiring graphics
   *    mid-flight (their poses and alphas are the animation source; a
   *    second toggle reverses from exactly these values, never a jump);
   *  - `after` — the target scene (the exact output at finish);
   *  - `collapsed` — ONLY the explicit closed ancestors of this toggle
   *    (the fade-out set is restricted to their descendants);
   *  - `shiftX/shiftY` — world translation applied to the OLD poses to
   *    account for the caller's camera correction (applied once, no
   *    double);
   *  - `now` — the current clock in ms.
   *
   * The planner tile moves ONLY when both frames carry it: painted pose
   * + shift -> target pose, no depth delay, retained duration, exact
   * endpoints; reversal re-animates from the painted planner pose.
   * Revoked (absent in `after`) -> omitted immediately; incoming without
   * a painted predecessor is simply shown.
   *
   * A transition with nothing to move (no retiring node, no pose/alpha
   * delta, no size delta, no planner movement) does NOT go active: [[sample]]
   * returns the exact `after` immediately.
   */
  def start(
      before: M6GraphScene.Result,
      after: M6GraphScene.Result,
      collapsed: Set[String],
      shiftX: Double,
      shiftY: Double,
      now: Double,
  ): Unit =
    target = Some(after)
    startAt = now
    oldW = before.geometry.width
    oldH = before.geometry.height
    newW = after.geometry.width
    newH = after.geometry.height
    val plan = buildTracks(before, after, collapsed, shiftX, shiftY)
    tracks = plan.tracks
    trackById = plan.tracks.iterator.map(t => t.id -> t).toMap
    sceneOrder = plan.sceneOrder
    retiredIds = plan.retiredIds
    curveMobile = plan.mobile
    halfStep = plan.halfStep
    colorByChild = plan.colors
    frozenCurveByChild = plan.frozen
    // Planner carry-through: movement ONLY when BOTH frames carry it.
    // `before.planner` IS the painted pose (the caller passes the last
    // painted frame), so a reversal re-animates from exactly there; the
    // shift accounts for the camera correction exactly once, like the
    // node poses. Revoked (after.planner None) -> None immediately,
    // mid-tween included; incoming without a painted predecessor is
    // simply shown. No invented alpha or ids.
    plannerPrev =
      (before.planner, after.planner) match
        case (Some(b), Some(_)) => Some((b.worldX + shiftX, b.worldY + shiftY))
        case _ => None
    val plannerMoving = plannerPrev.exists { case (px, py) =>
      after.planner.exists(a => a.worldX != px || a.worldY != py)
    }
    val trackTotal =
      if plan.tracks.isEmpty then 0.0
      else plan.tracks.map(t => t.delay + t.duration).max
    // The planner shares the RETAINED duration with no delay, and can
    // outlive shorter node cascades: the timeline covers both.
    total = math.max(trackTotal, if plannerMoving then RetainMs else 0.0)
    running = plan.retiredIds.nonEmpty ||
      plan.tracks.exists(t =>
        t.fromX != t.toX || t.fromY != t.toY || t.fromAlpha != t.toAlpha) ||
      oldW != newW || oldH != newH || plannerMoving

  /**
   * Project the transition at clock `now` (ms). While active this is the
   * interpolated frame; at/after the finish it returns the EXACT `after`
   * result (identity) and goes inactive, dropping every stale track.
   * Before [[start]] (or after [[clear]]) it returns an empty result —
   * callers gate on [[active]].
   */
  def sample(now: Double): M6GraphScene.Result =
    target match
      case None => EmptyResult
      case Some(after) =>
        if !running then after
        else
          val elapsed = now - startAt
          if elapsed >= total then
            running = false
            tracks = Nil
            trackById = Map.empty
            sceneOrder = Nil
            retiredIds = Nil
            plannerPrev = None
            after
          else project(after, math.max(0.0, elapsed))

  /** Drop all transition state (teardown / window purge). */
  def clear(): Unit =
    target = None
    running = false
    tracks = Nil
    trackById = Map.empty
    sceneOrder = Nil
    retiredIds = Nil
    plannerPrev = None
    startAt = 0.0
    total = 0.0
    oldW = 0.0; oldH = 0.0; newW = 0.0; newH = 0.0
    curveMobile = false
    halfStep = 0.0
    colorByChild = Map.empty
    frozenCurveByChild = Map.empty

  /**
   * Pause-clock support (third-reclick hold): accumulate a FINITE
   * POSITIVE delay into the transition clock, ONLY while a transition is
   * running (a no-op otherwise). Each call shifts `startAt` later by
   * `ms`, pausing the WHOLE timeline (node tracks AND planner) by that
   * much; repeated calls accumulate. Added per review request.
   */
  def delayBy(ms: Double): Unit =
    if running && ms.isFinite && ms > 0.0 then startAt += ms

  // ------------------------------------------------------------- interpolation

  /** One animated frame: the overall ease mixes the content size; every
   *  track eases parent-locally. Mirrors the original `frame()` body. */
  private def project(after: M6GraphScene.Result, elapsed: Double): M6GraphScene.Result =
    val overall = smoothstep(elapsed / total)
    var frameW = mix(oldW, newW, overall)
    var frameH = mix(oldH, newH, overall)
    // Depth-ordered single pass: a parent is strictly shallower than its
    // children, so one pass updates parents before children exactly.
    for t <- tracks do
      val progress = clamp01((elapsed - t.delay) / t.duration)
      val ease = smoothstep(progress)
      val par = t.parentId.flatMap(trackById.get)
      val px = par.map(_.x).getOrElse(0.0)
      val py = par.map(_.y).getOrElse(0.0)
      t.x = px + mix(t.fromX, t.toX, ease)
      t.y = py + mix(t.fromY, t.toY, ease)
      t.alpha = mix(t.fromAlpha, t.toAlpha, ease)
      // The slowest departing branch can outlive the resize easing: keep
      // its visible paint inside the canvas until it has folded away.
      if t.alpha > 0.0 then
        frameW = math.max(frameW,
          t.x + t.cardW + (if t.hasFold then FoldWidth else 0.0) + 2.0)
        frameH = math.max(frameH, t.y + t.cardH / 2.0 + 2.0)
    // Planner: movement ONLY (both frames carried it — `plannerPrev` is
    // None otherwise); same smoothstep, retained duration, NO depth
    // delay. Alpha and all card data ride the exact target card —
    // nothing invented, no fades.
    val plannerOut = plannerPrev match
      case Some((px, py)) =>
        val ease = smoothstep(clamp01(elapsed / RetainMs))
        after.planner.map { a =>
          a.copy(
            worldX = mix(px, a.worldX, ease),
            worldY = mix(py, a.worldY, ease))
        }
      case None => after.planner
    assemble(after, frameW, frameH, plannerOut)

  /** Build the animated frame from the current track poses. Output list
   *  orders: the RETIRING tail first (forest.js paints retiring graphics
   *  before the live cards, so they never obscure a parent mid-fade),
   *  then the target order — the FINISH returns the exact `after`
   *  object, so mid-flight order only affects GL draw order. */
  private def assemble(
      after: M6GraphScene.Result, frameW: Double, frameH: Double,
      plannerOut: Option[ProgressiveScene.SceneCard],
  ): M6GraphScene.Result =
    // Cards: the RETIRING tail paints FIRST (forest.js inserts the
    // retiring group before the cards: `runNodes.insertBefore(retiring,
    // cards...)`), so a near-end fade can never obscure its parent; then
    // the target cards animated (pose/alpha/flags, top-vs-center honoured).
    val animCards = after.cards.map { c =>
      trackById.get(c.id) match
        case Some(t) => c.copy(
          worldX = t.x, worldY = t.y - c.height / 2.0,
          alpha = t.alphaFloat, retiring = false)
        case None => c
    }
    val retireCards = retiredIds.flatMap { id =>
      trackById.get(id).flatMap { t =>
        t.baseCard.map(_.copy(
          worldX = t.x, worldY = t.y - t.cardH / 2.0,
          alpha = t.alphaFloat, retiring = true))
      }
    }
    // Folds: target folds animated, then retiring folds (inert paint).
    val animFolds = after.folds.map { f =>
      trackById.get(f.id) match
        case Some(t) => f.copy(
          x = t.x + t.cardW, y = t.y - f.h / 2.0,
          alpha = t.alphaFloat, retiring = false)
        case None => f
    }
    val retireFolds = retiredIds.flatMap { id =>
      trackById.get(id).flatMap { t =>
        t.baseFold.map { bf =>
          bf.copy(
            x = t.x + t.cardW, y = t.y - bf.h / 2.0,
            alpha = t.alphaFloat, retiring = true)
        }
      }
    }
    val (curves, colors) = buildCurves()
    val placedAnim = sceneOrder.flatMap(id => trackById.get(id).map(_.placedOut))
    val geom = after.geometry.copy(
      placed = placedAnim, curves = curves, width = frameW, height = frameH)
    M6GraphScene.Result(
      geom, retireCards ++ animCards, curves, colors,
      animFolds ++ retireFolds, after.retainedBytes, plannerOut)

  /** Re-attach every connector to the ANIMATED poses with the exact
   *  [[M6GraphLayout]] endpoint formulas; a curve whose parent left the
   *  scene freezes its last painted geometry while its alpha fades.
   *  `colors` stays PARALLEL to `curves` (the C2 curveColors contract). */
  private def buildCurves(): (List[M6GraphLayout.Curve], List[(Float, Float, Float)]) =
    val out = scala.collection.mutable.ListBuffer.empty[M6GraphLayout.Curve]
    val cols = scala.collection.mutable.ListBuffer.empty[(Float, Float, Float)]
    for id <- sceneOrder do
      trackById.get(id).foreach { t =>
        t.parentId.foreach { pid =>
          trackById.get(pid) match
            case Some(p) =>
              val sourceX = p.x + p.cardW + FoldWidth - 5.0
              out += M6GraphLayout.Curve(
                sourceX, p.y, t.x, t.y, curveMobile,
                bendY = p.y + halfStep, turnX = p.x - 4.0,
                // Attached connectors fade WITH the child (both directions,
                // including a mid-flight reversal): never a default-opaque
                // curve over a fading branch.
                alpha = t.alphaFloat)
              cols += colorByChild.getOrElse(id, DefaultCurveColor)
            case None =>
              frozenCurveByChild.get(id).foreach { c =>
                out += c.copy(alpha = if t.retiring then t.alphaFloat else 1.0f)
                cols += colorByChild.getOrElse(id, DefaultCurveColor)
              }
        }
      }
    (out.toList, cols.toList)

  // ------------------------------------------------------------- track planning

  /** Capture-time plan: tracks (depth order), output scene order, the
   *  retiring tail and the uniform curve-rebuild inputs. PURE. */
  private def buildTracks(
      before: M6GraphScene.Result,
      after: M6GraphScene.Result,
      collapsed: Set[String],
      shiftX: Double,
      shiftY: Double,
  ): Plan =
    val beforePlaced = before.geometry.placed.map(p => p.id -> p).toMap
    val afterPlaced = after.geometry.placed.map(p => p.id -> p).toMap
    val afterIds = afterPlaced.keySet
    val beforeCard = before.cards.map(c => c.id -> c).toMap
    val afterCard = after.cards.map(c => c.id -> c).toMap
    val beforeFold = before.folds.map(f => f.id -> f).toMap

    // Painted old poses; the camera-correction shift is applied EXACTLY
    // ONCE here (parent-relative offsets are shift-invariant, so the
    // cascade translates uniformly and the correction never doubles).
    val oldPose =
      scala.collection.mutable.Map.empty[String, (Double, Double, Double)]
    for p <- before.geometry.placed do
      val a = beforeCard.get(p.id).map(_.alpha.toDouble).getOrElse(1.0)
      oldPose(p.id) = (p.x + shiftX, p.y + shiftY, a)

    // RETIRING (M7-narrowed): absent from the target AND a descendant of
    // an EXPLICIT collapsed ancestor; capped by the window bound.
    def underCollapsed(id: String): Boolean =
      val seen = scala.collection.mutable.Set.empty[String]
      var cur = beforePlaced.get(id).flatMap(_.parentId)
      var hit = false
      while cur.isDefined && !seen.contains(cur.get) && !hit do
        if collapsed.contains(cur.get) then hit = true
        else
          seen += cur.get
          cur = beforePlaced.get(cur.get).flatMap(_.parentId)
      hit
    val candidates = before.geometry.placed.iterator
      .map(_.id)
      .filter(id => !afterIds.contains(id) && underCollapsed(id))
      .toList
    val retired =
      if candidates.length <= MaxRetiring then candidates
      else candidates
        .sortBy(id => (beforePlaced(id).y, beforePlaced(id).x))
        .take(MaxRetiring)

    // Scene order for OUTPUT lists: target placed order, then the tail.
    val sceneOrder = after.geometry.placed.map(_.id) ++ retired
    def parentOf(id: String): Option[String] =
      afterPlaced.get(id).flatMap(_.parentId)
        .orElse(beforePlaced.get(id).flatMap(_.parentId))
    def depthOf(id: String): Int =
      afterPlaced.get(id).map(_.depth)
        .orElse(beforePlaced.get(id).map(_.depth)).getOrElse(0)

    // Stagger cascade (original: hops/levels over the depth-ordered scene;
    // `entering` includes a mid-flight alpha < 1 so a reverse re-enters).
    val ordered = sceneOrder.sortBy(depthOf) // stable: scene order breaks ties
    val hops = scala.collection.mutable.Map.empty[String, Int]
    val siblingCounts = scala.collection.mutable.Map.empty[String, Int]
    var maxLevel = 0
    var maxExit = 0
    for id <- ordered do
      // A parentless node keys under "" — the original's `undefined` key
      // (all childless roots share one sibling counter).
      val pidKey = parentOf(id).getOrElse("")
      val entering = !oldPose.contains(id) || oldPose(id)._3 < 1.0
      val hasTarget = afterIds.contains(id)
      val changing = !hasTarget || entering
      val level = if changing then hops.getOrElse(pidKey, 0) + 1 else 0
      hops(id) = level
      if level > maxLevel then maxLevel = level
      if !hasTarget && level > maxExit then maxExit = level
    val depthDelay =
      math.min(48.0, 144.0 / math.max(1.0, (maxLevel - 1).toDouble))

    val ts = ordered.map { id =>
      val pid = parentOf(id)
      val hasTarget = afterIds.contains(id)
      val level = hops(id)
      val pidKey = pid.getOrElse("")
      val sibling = siblingCounts.getOrElse(pidKey, 0)
      if level > 0 then siblingCounts(pidKey) = sibling + 1
      val delay =
        if level == 0 then 0.0
        else
          depthDelay *
            (if hasTarget then (level - 1).toDouble
             else (maxExit - level).toDouble) +
            math.min(depthDelay / 2.0, sibling * 10.0)
      val old = oldPose.get(id)
      val oldParent = pid.flatMap(oldPose.get)
      val newP =
        if hasTarget then Some((afterPlaced(id).x, afterPlaced(id).y))
        else None
      val newParent = pid.flatMap { p =>
        if afterIds.contains(p) then Some((afterPlaced(p).x, afterPlaced(p).y))
        else None
      }
      val src = if hasTarget then afterPlaced(id) else beforePlaced(id)
      val cardH =
        (if hasTarget then afterCard.get(id).map(_.height)
         else beforeCard.get(id).map(_.height)).getOrElse(0.0)
      Track(
        id = id,
        parentId = pid,
        depth = depthOf(id),
        cardW = src.cardW,
        cardH = cardH,
        hasFold = src.hasChildren,
        retiring = !hasTarget,
        placedSrc = src,
        baseCard = if hasTarget then None else beforeCard.get(id),
        baseFold = if hasTarget then None else beforeFold.get(id),
        fromX = old.map(o => o._1 - oldParent.map(_._1).getOrElse(0.0))
          .getOrElse(0.0),
        fromY = old.map(o => o._2 - oldParent.map(_._2).getOrElse(0.0))
          .getOrElse(0.0),
        toX = newP.map(t => t._1 - newParent.map(_._1).getOrElse(0.0))
          .getOrElse(0.0),
        toY = newP.map(t => t._2 - newParent.map(_._2).getOrElse(0.0))
          .getOrElse(0.0),
        fromAlpha = old.map(_._3).getOrElse(0.0),
        toAlpha = if hasTarget then 1.0 else 0.0,
        delay = delay,
        duration = if hasTarget then RetainMs else ExitMs,
        x0 = old.map(_._1).getOrElse(0.0),
        y0 = old.map(_._2).getOrElse(0.0),
        a0 = old.map(_._3).getOrElse(0.0),
      )
    }

    // Uniform curve-rebuild inputs (one scene = one mobile flag + step).
    val firstCurve = after.curves.headOption.orElse(before.curves.headOption)
    val mobile = firstCurve.exists(_.mobile)
    val hs = firstCurve.map(c => c.bendY - c.y1).getOrElse(0.0)
    // Colors PARALLEL to curves (M6GraphScene: curveColors aligns with the
    // placed-order parent list). Target wins; the painted scene covers
    // retiring children.
    def colorMap(
        res: M6GraphScene.Result,
        placed: Map[String, M6GraphLayout.Placed],
    ): Map[String, (Float, Float, Float)] =
      val children =
        res.geometry.placed.filter(p => p.parentId.exists(placed.contains))
      children.map(_.id).zip(res.curveColors).toMap
    val colors =
      colorMap(before, beforePlaced) ++ colorMap(after, afterPlaced)
    // Frozen curves for children whose parent left the scene entirely.
    val beforeChildren =
      before.geometry.placed.filter(p => p.parentId.exists(beforePlaced.contains))
    val frozen = beforeChildren.map(_.id).zip(before.curves).toMap
    Plan(ts, sceneOrder, retired, mobile, hs, colors, frozen)
end M7FoldMotion

object M7FoldMotion:

  /** Fold width (world units) — a FIXED constant of [[M6GraphLayout.Metrics]]. */
  private val FoldWidth: Double = 16.0

  /** Retiring cap: the M2 window bound ([[M6Window.MaxGraphRows]]). */
  private val MaxRetiring: Int = 225

  /** ORIGINAL track durations (ms): retained/entering 390, exit 290. */
  private val RetainMs: Double = 390.0
  private val ExitMs: Double = 290.0

  /** Fallback connector color (unreachable in practice: every emitted
   *  curve has a resolved parent color). */
  private val DefaultCurveColor: (Float, Float, Float) = (1.0f, 1.0f, 1.0f)

  /** Result returned by [[M7FoldMotion.sample]] before any start/clear. */
  private val EmptyResult = M6GraphScene.Result(
    M6GraphLayout.Geometry(Nil, Nil, 0.0, 0.0), Nil, Nil, Nil, Nil, 0)

  /** ORIGINAL easing: smoothstep `t*t*(3-2t)` (forest.js `easeInOut`). */
  private def smoothstep(t: Double): Double = t * t * (3.0 - 2.0 * t)

  /** ORIGINAL linear mix (forest.js `mix`). */
  private def mix(a: Double, b: Double, t: Double): Double = a + (b - a) * t

  private def clamp01(t: Double): Double =
    if t < 0.0 then 0.0 else if t > 1.0 then 1.0 else t

  /** Capture-time plan (see [[M7FoldMotion.buildTracks]]). */
  private final case class Plan(
      tracks: List[Track],
      sceneOrder: List[String],
      retiredIds: List[String],
      mobile: Boolean,
      halfStep: Double,
      colors: Map[String, (Float, Float, Float)],
      frozen: Map[String, M6GraphLayout.Curve],
  )

  /** One animated node: parent-local track state plus everything the
   *  output assembly needs (source placement, painted retiring quads). */
  private final class Track(
      val id: String,
      val parentId: Option[String],
      val depth: Int,
      val cardW: Double,
      val cardH: Double,
      val hasFold: Boolean,
      val retiring: Boolean,
      val placedSrc: M6GraphLayout.Placed,
      val baseCard: Option[ProgressiveScene.SceneCard],
      val baseFold: Option[M6GraphScene.FoldQuad],
      val fromX: Double, val fromY: Double,
      val toX: Double, val toY: Double,
      val fromAlpha: Double, val toAlpha: Double,
      val delay: Double, val duration: Double,
      x0: Double, y0: Double, a0: Double,
  ):
    var x: Double = x0
    var y: Double = y0
    var alpha: Double = a0
    def alphaFloat: Float = alpha.toFloat
    def placedOut: M6GraphLayout.Placed = placedSrc.copy(x = x, y = y)