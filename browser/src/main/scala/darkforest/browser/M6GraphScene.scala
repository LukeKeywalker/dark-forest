package darkforest.browser

import darkforest.screen.m4.Palette
import darkforest.wire.M2NodeRecord

/**
 * M6 graph scene assembly: wire records -> [[M6GraphLayout]] placement ->
 * the additive ProgressiveScene graph inputs (typed cards, curved
 * connectors, fold controls) — the "rich faithful detailed typed cards"
 * of the original dashboard (darkforest/web/static/js/forest.js `draw`,
 * darkforest/web/static/style.css and docs/images/themes/forest.png), drawn in
 * WebGL instead of SVG.
 *
 * COLOR FIDELITY: the six ORIGINAL theme palettes are mapped HERE
 * (browser-only table — core `screen/m4/M4Palette.scala` is not owned by
 * M6) from the `:root[data-theme=...]` blocks of style.css: node fills are
 * `--theme-toolbar` (forest: #183629 canvas / #1c3045 session / #352942
 * agent), frames are the per-type accents (forest: #62ad85 / #72a7d6 /
 * #bd93d3), plus text/muted/failure/warning/accent/dot-grid colors. The
 * viewport dot grid (`radial-gradient(var(--theme-line,#35473d) 1px,
 * transparent 1px) 0 0/24px 24px`) is reproduced by ProgressiveScene's
 * background pass. Curves and fold triangles paint the PARENT'S frame
 * color ("connectors in the background while sharing the fold's live
 * color").
 *
 * TEXT: lines carry size/weight/explicit RGB; ProgressiveScene renders
 * them through a bounded dynamic TEXT atlas (measured advances, real
 * emoji via the system emoji font (always real platform glyphs, C6), ASCII ellipsis, right/center alignment). All world
 * sizes come from the layout metrics' /zoom terms, so headings stay 14
 * screen px at every zoom level like the original.
 *
 * RUN TIME: the reported `runSeconds` is used AS REPORTED — never `born`
 * double-counted; no last-activity clock is known on the M2 record, so no
 * ticking is invented.
 */
object M6GraphScene:

  private def rgb(hex: String): (Float, Float, Float) =
    val v = Integer.parseUnsignedInt(hex, 16)
    (
      ((v >> 16) & 0xff) / 255.0f,
      ((v >> 8) & 0xff) / 255.0f,
      (v & 0xff) / 255.0f)

  private def darken(c: (Float, Float, Float), amount: Float): (Float, Float, Float) =
    (c._1 * (1.0f - amount), c._2 * (1.0f - amount), c._3 * (1.0f - amount))

  /** The ORIGINAL node/card color roles of one theme (style.css). */
  final case class ThemeColors(
      dot: (Float, Float, Float),
      text: (Float, Float, Float),
      muted: (Float, Float, Float),
      failure: (Float, Float, Float),
      warning: (Float, Float, Float),
      accent: (Float, Float, Float),
      owner: (Float, Float, Float),
      canvasFill: (Float, Float, Float),
      canvasFrame: (Float, Float, Float),
      sessionFill: (Float, Float, Float),
      sessionFrame: (Float, Float, Float),
      agentFill: (Float, Float, Float),
      agentFrame: (Float, Float, Float),
      tankBg: (Float, Float, Float),
      tankStroke: (Float, Float, Float),
      fuel: (Float, Float, Float),
      // ORIGINAL #viewport background (style.css): forest #121e19 etc. The
      // GL clear color follows this in graph mode (C6).
      canvasBg: (Float, Float, Float),
      // ORIGINAL .action-square fill: var(--theme-canvas, #000) at 27% —
      // forest falls back to BLACK (#000), every other theme uses its own
      // --canvas (C11: paper's tile must be light/white, not dark grey).
      tileColor: (Float, Float, Float),
      // themedGlyph (preferences.js): non-forest themes NEVER show color
      // emoji. Gruv themes quantize each glyph pixel to the nearest color
      // of the 13-entry gruvbox palette; mono themes (paper/ink/crt) tint
      // the glyph with the theme --text ink, keeping the emoji shading as
      // continuous alpha (alpha *= 0.12 + 0.88 * luminance). Forest: both
      // empty -> native color emoji.
      glyphPalette: Option[List[(Float, Float, Float)]] = None,
      monoGlyph: Boolean = false,
  ):
    def fillOf(nodeType: String): (Float, Float, Float) = nodeType match
      case "canvas" => canvasFill
      case "session" => sessionFill
      case "agent" => agentFill
      case _ => canvasFill
    def frameOf(nodeType: String): (Float, Float, Float) = nodeType match
      case "canvas" => canvasFrame
      case "session" => sessionFrame
      case "agent" => agentFrame
      case _ => canvasFrame

  /** Browser-only mapping of the six original themes (style.css values). */
  // gruvboxGlyphColors (preferences.js): per-pixel nearest-color quantization
  // palettes for the gruv themes' activity glyphs.
  private val GruvLightGlyphPalette: List[(Float, Float, Float)] = List(
    rgb("282828"), rgb("665c54"), rgb("928374"), rgb("d5c4a1"), rgb("fbf1c7"),
    rgb("9d0006"), rgb("af3a03"), rgb("b57614"), rgb("79740e"), rgb("427b58"),
    rgb("076678"), rgb("8f3f71"), rgb("d79921"))
  private val GruvDarkGlyphPalette: List[(Float, Float, Float)] = List(
    rgb("282828"), rgb("504945"), rgb("928374"), rgb("bdae93"), rgb("ebdbb2"),
    rgb("fbf1c7"), rgb("fb4934"), rgb("fe8019"), rgb("fabd2f"), rgb("b8bb26"),
    rgb("8ec07c"), rgb("83a598"), rgb("d3869b"))

  def themeOf(p: Palette): ThemeColors = p match
    case Palette.Forest => ThemeColors(
      dot = rgb("35473d"), text = rgb("e2ece7"), muted = rgb("c9d8d0"),
      failure = rgb("ffb1a2"), warning = rgb("f3cf83"),
      accent = rgb("84dbb1"), owner = rgb("84dbb1"),
      canvasFill = rgb("183629"), canvasFrame = rgb("62ad85"),
      sessionFill = rgb("1c3045"), sessionFrame = rgb("72a7d6"),
      agentFill = rgb("352942"), agentFrame = rgb("bd93d3"),
      tankBg = rgb("0a1411"), tankStroke = rgb("8da69a"), fuel = rgb("84dbb1"),
      canvasBg = rgb("121e19"), tileColor = rgb("000000"))
    case Palette.GruvLight =>
      val toolbar = rgb("ebdbb2"); val canvas = rgb("fbf1c7")
      ThemeColors(
        dot = rgb("928374"), text = rgb("282828"), muted = rgb("504945"),
        failure = rgb("9d0006"), warning = rgb("8f3f00"),
        accent = rgb("427b58"), owner = rgb("427b58"),
        canvasFill = toolbar, canvasFrame = rgb("427b58"),
        sessionFill = toolbar, sessionFrame = rgb("076678"),
        agentFill = toolbar, agentFrame = rgb("8f3f71"),
        tankBg = darken(canvas, 0.15f), tankStroke = rgb("504945"),
        fuel = rgb("427b58"), canvasBg = canvas,
        tileColor = canvas, glyphPalette = Some(GruvLightGlyphPalette))
    case Palette.GruvDark =>
      val toolbar = rgb("3c3836"); val canvas = rgb("282828")
      ThemeColors(
        dot = rgb("665c54"), text = rgb("ebdbb2"), muted = rgb("bdae93"),
        failure = rgb("fb4934"), warning = rgb("fabd2f"),
        accent = rgb("b8bb26"), owner = rgb("b8bb26"),
        canvasFill = toolbar, canvasFrame = rgb("b8bb26"),
        sessionFill = toolbar, sessionFrame = rgb("83a598"),
        agentFill = toolbar, agentFrame = rgb("d3869b"),
        tankBg = darken(canvas, 0.2f), tankStroke = rgb("bdae93"),
        fuel = rgb("b8bb26"), canvasBg = canvas,
        tileColor = canvas, glyphPalette = Some(GruvDarkGlyphPalette))
    case Palette.Paper =>
      val toolbar = rgb("ffffff"); val canvas = rgb("ffffff")
      ThemeColors(
        dot = rgb("555555"), text = rgb("000000"), muted = rgb("555555"),
        failure = rgb("000000"), warning = rgb("000000"),
        accent = rgb("000000"), owner = rgb("000000"),
        canvasFill = toolbar, canvasFrame = rgb("000000"),
        sessionFill = toolbar, sessionFrame = rgb("000000"),
        agentFill = toolbar, agentFrame = rgb("000000"),
        tankBg = darken(canvas, 0.12f), tankStroke = rgb("555555"),
        fuel = rgb("000000"), canvasBg = canvas,
        tileColor = canvas, monoGlyph = true)
    case Palette.Ink =>
      val toolbar = rgb("000000"); val canvas = rgb("000000")
      ThemeColors(
        dot = rgb("555555"), text = rgb("ffffff"), muted = rgb("aaaaaa"),
        failure = rgb("ffffff"), warning = rgb("ffffff"),
        accent = rgb("ffffff"), owner = rgb("ffffff"),
        canvasFill = toolbar, canvasFrame = rgb("ffffff"),
        sessionFill = toolbar, sessionFrame = rgb("ffffff"),
        agentFill = toolbar, agentFrame = rgb("ffffff"),
        tankBg = darken(canvas, 0.0f), tankStroke = rgb("aaaaaa"),
        fuel = rgb("ffffff"), canvasBg = canvas,
        tileColor = canvas, monoGlyph = true)
    case Palette.Crt =>
      val toolbar = rgb("061009"); val canvas = rgb("061009")
      ThemeColors(
        dot = rgb("345733"), text = rgb("9dfb85"), muted = rgb("72bd66"),
        failure = rgb("9dfb85"), warning = rgb("9dfb85"),
        accent = rgb("9dfb85"), owner = rgb("9dfb85"),
        canvasFill = toolbar, canvasFrame = rgb("9dfb85"),
        sessionFill = toolbar, sessionFrame = rgb("9dfb85"),
        agentFill = toolbar, agentFrame = rgb("9dfb85"),
        tankBg = darken(canvas, 0.0f), tankStroke = rgb("72bd66"),
        fuel = rgb("9dfb85"), canvasBg = canvas,
        tileColor = canvas, monoGlyph = true)

  // ------------------------------------------------------------- text vocabulary
  // (darkforest/web/static/js/state.js `outcomes`/`activityEmoji`,
  //  history-events.js `activities`, forest.js `status`/`name`/`canvasRunTime`)

  def outcomeLabel(state: String): String = state match
    case "failed" => "Failed"
    case "waiting" => "Waiting for approval"
    case "running" => "In progress"
    case "finished" => "Finished"
    case "paused" => "Paused"
    case "idle" => "Idle"
    case _ => "Not reported"

  /** C-REAL-2/3 status resolution: a present `info.state` wins, else the
   *  record's own state; case-normalized EXACT matching only (detailed
   *  outcomeLabel, then settled -> Finished / failed -> Failed). An
   *  AMBIGUOUS lifecycle (growing, unknown) is never claimed either way:
   *  it stays "Not reported" rather than inventing a settlement or an
   *  in-progress claim. `info.badge` folds into health at the call site. */
  def statusLabelOf(n: M2NodeRecord): String =
    // C-REAL-3: presence-based resolution — the detailed info.state wins
    // when non-empty, ELSE the record's own state; a coarse label never
    // overrides an actually-present one. Case-normalized EXACT matching
    // only: detailed outcomeLabel first, then exact lowercase
    // settled -> Finished / failed -> Failed; growing and unknown stay
    // "Not reported" (growing is ambiguous — never claimed either way).
    // No substring heuristics.
    val s =
      n.info.map(_.state).filter(_.nonEmpty).getOrElse(n.state).trim.toLowerCase
    outcomeLabel(s) match
      case "Not reported" =>
        s match
          case "settled" => "Finished"
          case "failed" => "Failed"
          case _ => "Not reported"
      case label => label

  /** Tile activity codes (the shader tints the square; the atlas paints the
   *  real platform emoji). */
  object Activity:
    val None = 0
    val Thinking = 1
    val Tool = 2
    val Writing = 3
    val Reading = 4
    val WebSearch = 5
    val Waiting = 6
    val Idle = 7
    val Failed = 8

  def activityCode(activity: Option[String], state: String): Int =
    if state == "failed" then Activity.Failed
    else activity match
      case Some("thinking") => Activity.Thinking
      case Some("tool") => Activity.Tool
      case Some("writing") => Activity.Writing
      case Some("reading") => Activity.Reading
      case Some("web search") => Activity.WebSearch
      case Some("waiting") | Some("subagent wait") => Activity.Waiting
      case Some("idle") => Activity.Idle
      case _ => Activity.None

  /** Original `activityEmoji` + the failed skull (state.js/forest.js). */
  def activityEmoji(code: Int): String = code match
    case Activity.Thinking => "\uD83E\uDD14" // 🤔
    case Activity.Tool => "\uD83D\uDEE0\uFE0F" // 🛠️
    case Activity.Writing => "\uD83D\uDD8B\uFE0F" // 🖋️
    case Activity.Reading => "\uD83D\uDC40" // 👀
    case Activity.WebSearch => "\uD83D\uDD78\uFE0F" // 🕸️
    case Activity.Waiting => "\u23F3" // ⏳
    case Activity.Idle => "\uD83D\uDE34" // 😴
    case Activity.Failed => "\uD83D\uDC80" // 💀
    case _ => ""

  def activityLabel(activity: Option[String]): String = activity match
    case Some("thinking") => "Thinking"
    case Some("tool") => "Using a tool"
    case Some("writing") => "Writing"
    case Some("reading") => "Reading"
    case Some("web search") => "Web search"
    case Some("waiting") | Some("subagent wait") => "Waiting"
    case Some("idle") => "Idle"
    case _ => "Unavailable"

  /** Original `name(n)`: "<Type> · <id suffix, 12 chars>" for colon-bearing
   *  ids (canvas:/agent:/session:... etc., unchanged). C-REAL-6: a NON
   *  producer id WITHOUT a colon renders simply the raw id — no
   *  auto-generated type label; the old path invented a duplicated,
   *  confusing "N-oak-a · n-oak-a". Authoritative titles and the
   *  aggregate cluster label keep precedence over this fallback. */
  def nameOf(id: String): String =
    val i = id.lastIndexOf(':')
    if i < 0 then
      // No colon: the raw id IS the honest name — never a label built
      // from the id itself.
      id
    else
      val t = M6GraphLayout.nodeType(id)
      val label = t match
        case "canvas" => "Canvas"
        case "session" => "Session"
        case "agent" => "Agent"
        case other => if other.isEmpty then id else other.capitalize
      val raw = id.substring(i + 1)
      // Surrogate-safe (C-REAL-5): arbitrary ids may carry any Unicode.
      label + " \u00b7 " + safeTake(raw, 12)

  /** C-REAL-2 title contract: the SERVER pre-resolves the effective title
   *  into `assignment` for EVERY node — sessions included (the root summary
   *  is NOT a child's title, so no ancestor walk remains) — so
   *  `assignment` wins outright and the fallback is the node name.
   *  Aggregate records get their honest cluster label ('Cluster · N
   *  descendants')
   *  instead of an individual/agent title; `aggregateActivity` is never
   *  rendered as a count or a timestamp. */
  def titleOf(n: M2NodeRecord): String =
    // Some(0) IS still a cluster (the field counts VISIBLE DESCENDANTS, not
    // total agents) — isDefined semantics, never `> 0`.
    n.aggregateRuns match
      case Some(runs) => "Cluster \u00b7 " + runs + " descendants"
      case _ => n.assignment.getOrElse(nameOf(n.id))

  /** Original `elapsedTime` (history-events.js), seconds -> "N s" /
   *  "N min M s" / "N h M min". */
  def elapsedTime(seconds: Double): String =
    if !seconds.isFinite then "Run time unavailable"
    else
      val s = math.max(0.0, math.floor(seconds))
      if s < 60 then s.toLong.toString + " s"
      else if s < 3600 then
        (s / 60).toLong.toString + " min " + (s % 60).toLong.toString + " s"
      else
        (s / 3600).toLong.toString + " h " + ((s % 3600) / 60).toLong.toString + " min"

  /** Surrogate-safe prefix (C-REAL-3): never cut a UTF-16 pair in half. */
  private def safeTake(s: String, n: Int): String =
    var end = math.min(n, s.length)
    while end > 0 && Character.isHighSurrogate(s.charAt(end - 1)) do end -= 1
    s.take(end)

  // ------------------------------------------------------------- fold quads

  /** One fold control (triangle) in world units; the hit footprint is the
   *  original's enlarged touch rect around the triangle. */
  final case class FoldQuad(
      id: String,
      x: Double, y: Double, // triangle top-left (translate origin)
      w: Double, h: Double, // foldWidth x foldHeight (16 x 32)
      color: (Float, Float, Float),
      // Hit footprint offsets from the triangle origin (the original taps
      // the FULL footprint around the triangle, not just the face).
      hitX: Double = 0.0, hitY: Double = -10.0,
      hitW: Double = 26.0, hitH: Double = 52.0,
      // M7 RESTORE-FOLDS: additive continuous-fade state (interpolation
      // engine). alpha multiplies the FINAL painted alpha; retiring marks
      // paint-only fade-out graphics that are ALWAYS omitted from
      // hits/marquee/publication (forest.js retiring model: data-node,
      // tabindex and pointer-events removed mid-flight).
      alpha: Float = 1.0f,
      retiring: Boolean = false,
  ):
    /** Fold hit rect in world units (original: full-footprint tap target). */
    def hitRect: (Double, Double, Double, Double) =
      (x + hitX, y + hitY, hitW, hitH)

  // ------------------------------------------------------------- build result

  /** One assembled frame: geometry + the ProgressiveScene graph inputs.
   *  `curveColors` is aligned with `geometry.curves` (the PARENT's frame
   *  color per connector). */
  final case class Result(
      geometry: M6GraphLayout.Geometry,
      cards: List[ProgressiveScene.SceneCard],
      curves: List[M6GraphLayout.Curve],
      curveColors: List[(Float, Float, Float)],
      folds: List[FoldQuad],
      retainedBytes: Int,
      // M7 NEW TREE WEBGL: the planner card — OUTSIDE result.cards /
      // geometry (the M6Window owner prepends result.planner.toList to the
      // trimmed cards in pushScene; motions interpolate it). None when the
      // planner is not enabled.
      planner: Option[ProgressiveScene.SceneCard] = None,
  ):
    def previousY: Map[String, Double] =
      geometry.placed.map(p => p.id -> p.y).toMap

  // ------------------------------------------------------------- assembly

  def layoutNodes(records: List[M2NodeRecord]): List[M6GraphLayout.Node] =
    records.map(r => M6GraphLayout.Node(
      id = r.id, parent = r.parent, depth = r.depth, born = r.born,
      severity = r.severity, state = r.state, badge = r.badge,
      folded = r.folded))

  private def stateCodeOf(state: String): Float = state match
    case "failed" => 1.0f
    case "active" | "running" => 2.0f
    case "finished" | "done" => 3.0f
    case _ => 0.0f

  /**
   * Build one graph frame.
   *  - `previousY` retains the last painted positions (fold-animation
   *    relaxation target — forest.js `previousY`);
   *  - `matchedIds` (None = ALL records match) drives the ORIGINAL
   *    descendant-priority propagation AND the ancestor-only dimming set;
   *  - C-REAL-1 single composition: the 100% node design ALWAYS renders
   *    (state/activity/context bar whenever available — no empty cards at
   *    any zoom). `withLabels` is kept for API/legacy compatibility only;
   *    it no longer suppresses graph labels.
   */
  def build(
      records: List[M2NodeRecord],
      metrics: M6GraphLayout.Metrics,
      previousY: Map[String, Double] = Map.empty,
      selection: Option[String] = None,
      withLabels: Boolean = true,
      palette: Palette = Palette.Forest,
      topInset: Double = 0.0,
      matchedIds: Option[Set[String]] = None,
      // MAC-R1: the caller (M6Window owner) guarantees the structural key
      // is unchanged (same records set, no movement, same metrics/topInset)
      // and passes the LAST geometry verbatim — layout is NOT rerun; card
      // data/text/state/rings/curves still rebuild from the fresh records.
      retainedLayout: Option[M6GraphLayout.Geometry] = None,
      // M7 NEW TREE WEBGL: build the first-class planner card when enabled
      // (EVEN IF THERE ARE NO ROWS); the caller (M6Window owner) prepends
      // result.planner.toList to the trimmed cards in pushScene.
      plannerEnabled: Boolean = false,
  ): Result =
    val m = metrics
    val theme = themeOf(palette)
    val nodes = layoutNodes(records)
    val priority = M6GraphLayout.propagatePriority(nodes, matchedIds)
    val geom = retainedLayout.getOrElse(
      M6GraphLayout.layout(nodes, m, previousY, topInset, priority))
    val byId = records.map(r => r.id -> r).toMap

    // Draw order: the original paints cards sorted by (y, x) so lower cards
    // overlap higher ones deterministically.
    val drawOrder = geom.placed.sortBy(p => (p.y, p.x))

    var retained = 0
    val cards = drawOrder.flatMap { p =>
      byId.get(p.id).map { n =>
        val ntype = M6GraphLayout.nodeType(n.id)
        val isCanvas = ntype == "canvas"
        // Aggregate records are an HONEST cluster overview, never an
        // individual/empty agent card: cluster title + count, no run-time
        // line, no context meter; aggregateActivity stays unrendered.
        val isAggregate = n.aggregateRuns.isDefined
        val info = n.info
        val activity = info.flatMap(_.activity)
        // Health badge: the record badge wins, else the run summary's.
        val health = M6GraphLayout.healthLabel(
          if n.badge.nonEmpty then n.badge else info.map(_.badge).getOrElse(""))
        val width = m.cardWidth(p.depth)
        val cardX = p.x
        val cardY = p.y - m.cardHeight / 2

        // Context meter (measured non-canvas runs; original contextRemaining).
        val meterOpt: Option[(Float, Float)] =
          if !isCanvas && !isAggregate then
            for u <- info.flatMap(_.used); c <- info.flatMap(_.capacity)
              if c > 0 && u.isFinite && c.isFinite yield
                (1.0f, math.max(0.0, math.min(1.0, 1.0 - u / c)).toFloat)
          else None
        val (meterPresentF, meterF) = meterOpt.getOrElse((0.0f, 0.0f))

        // C-REAL-2 single composition: ONE design (the 100% node design)
        // at every zoom — no icon-only/compact/expanded variants.
        val variant = 3.0f

        // Tile geometry (original drawActivityTile layout).
        val tileTop = m.headerHeight
        val measured = meterPresentF > 0.5f
        val tileRight = if measured then width - 24.0 else width
        val tileWidth = 84.0
        val bodyX = 2.0 + tileWidth + 10.0
        val contentRight = if measured then width - 24.0 - 8.0 else width - 10.0
        val detailWidth = contentRight - bodyX

        val ownerName = n.claim.flatMap(_.owner).map(safeTake(_, 10)).getOrElse("")
        val dimmed =
          if matchedIds.exists(!_.contains(n.id)) then 1.0f else 0.0f

        // ---- text lines: ONE composition at every zoom (C-REAL-1). The
        //  iconOnly escape hatch is dead (Metrics fixes it false); labels
        //  are part of the scaled composition, never suppressed.
        // M7 honest state code (aFill.w, card instance index 19) — derived
        // from the AUTHORITATIVE statusLabelOf label only; aggregates stay
        // distinct with a NEGATIVE code (no mark, no glyph, no tile, no
        // meter; the true descendant count stays in the title).
        val statusBase = statusLabelOf(n)
        val symbolCode =
          if isAggregate then M7AdaptiveGL.Symbol.Aggregate
          else M7AdaptiveGL.symbolCodeOf(statusBase)
        val actCode = activityCode(activity, n.state)
        val lines: List[ProgressiveScene.M6TextLine] =
          if isAggregate then
            // Aggregate cluster overview: the ACTUAL descendant count
            // (title) plus a zoom-in instruction ONLY — no fake activity
            // glyph, identity or status line; aggregateActivity stays
            // unrendered (never a count, never a timestamp).
            List(
              ProgressiveScene.M6TextLine(
                text = titleOf(n), x = 12.0, y = m.headerHeight / 2.0,
                size = m.labelSize, weight = 600, color = theme.text,
                maxWidth = width - 24.0),
              ProgressiveScene.M6TextLine(
                text = "Zoom in to inspect the cluster", x = 12.0,
                y = m.headerHeight + 15.0,
                size = m.subSize, weight = 400, color = theme.muted,
                maxWidth = width - 24.0))
          else
            val sb = scala.collection.mutable.ListBuffer.empty[ProgressiveScene.M6TextLine]
            def line(text: String, x: Double, y: Double, size: Double,
                     weight: Int, color: (Float, Float, Float),
                     maxWidth: Double = 0.0,
                     role: Double = 0.0, alignMode: Double = 0.0,
                     relX: Double = 0.0, relY: Double = 0.0): Unit =
              if text.nonEmpty then
                sb += ProgressiveScene.M6TextLine(
                  text = text, x = x, y = y, size = size, weight = weight,
                  color = color, maxWidth = maxWidth,
                  role = role, alignMode = alignMode,
                  relX = relX, relY = relY)
            // Title band heading (weight 600, original card-heading). Title
            // resolution follows the ORIGINAL context()/summary: canvas
            // assignment inherited by sessions/agents (titleOf).
            val ownerText = if ownerName.nonEmpty then "@" + ownerName else ""
            val ownerReserve =
              if ownerName.nonEmpty then ownerText.length * m.subSize * 0.62 + 14.0
              else 0.0
            // M7: relX carries the OWNER RESERVE (world) so the title
            // vertex fit can cap at the projected owner width + gap when
            // the owner is visible (0.0 = no owner).
            line(titleOf(n), 12.0, m.headerHeight / 2.0,
              m.labelSize, 600, theme.text, width - 24.0 - ownerReserve,
              role = M7AdaptiveGL.Role.Title, relX = ownerReserve)
            // Owner indication: concise @handle in the accent color at the
            // title band's right edge (collaborative ownership).
            if ownerName.nonEmpty then
              val ol = ProgressiveScene.M6TextLine(
                text = ownerText, x = 0.0, y = m.headerHeight / 2.0,
                size = m.subSize, weight = 600, color = theme.owner,
                alignRightOf = width - 10.0, maxWidth = ownerReserve,
                role = M7AdaptiveGL.Role.Owner,
                alignMode = M7AdaptiveGL.Align.Right)
              sb += ol
            // Status row (weight 700; canvas merges health, others a
            // separate warning row; tone colors per forest.js `status`).
            // statusBase was hoisted above: the M7 honest symbol code and
            // the compact short label share the SAME authoritative label —
            // one source, no second opinion.
            val statusOff = 15.0
            val healthOff = 32.0
            val meterFlag = if measured then 1.0 else 0.0
            val toneColor =
              if n.state == "failed" then theme.failure
              else if health.isDefined || n.state == "waiting" then theme.warning
              else theme.text
            val statusLabel =
              if isCanvas then health.fold(statusBase)(h => statusBase + " \u00b7 " + h)
              else statusBase
            line(statusLabel, bodyX, m.headerHeight + statusOff,
              m.labelSize, 700, toneColor, detailWidth,
              role = M7AdaptiveGL.Role.Status, relX = meterFlag,
              relY = statusOff)
            // M7 compact state label: the ACTUAL short form of the SAME
            // authoritative status label ("Waiting", "Running", ...) — what
            // fits the compact text column (tw) at the 95..105+ CSS status
            // band without overflow or cut-off. Complementary alpha with
            // the full status line (statusA*(1-metaA) vs statusA*metaA):
            // they crossfade, never overlap; the full label keeps the exact
            // M6 row when the meta band is in.
            line(M7AdaptiveGL.shortStatusLabelOf(statusBase), bodyX, 0.0,
              m.labelSize, 700, toneColor, M7AdaptiveGL.ShortStatusBudget,
              role = M7AdaptiveGL.Role.ShortStatus, relX = meterFlag,
              relY = 0.0)
            if !isCanvas then health.foreach { h =>
              line(h, bodyX, m.headerHeight + healthOff,
                m.labelSize, 700, theme.warning, detailWidth,
                role = M7AdaptiveGL.Role.Health, relX = meterFlag,
                relY = healthOff)
            }
            if m.showDetails then
              val separateWarning = !isCanvas && health.isDefined
              // Identity line (sub 12px, muted).
              val identityY = m.headerHeight +
                (if separateWarning then 37.0 else 20.0) +
                (if separateWarning then 14.0 else 23.0) - 5.0
              line(nameOf(n.id), bodyX, identityY, m.subSize, 400, theme.muted, detailWidth,
                role = M7AdaptiveGL.Role.Identity, relX = meterFlag,
                relY = identityY - m.headerHeight)
              // Bottom detail row: reported run time (canvas) or context.
              // MISSING values are never masked: run time states itself
              // unavailable; an absent used/capacity pair simply leaves the
              // context bar out (meterPresent = 0) — honest emptiness.
              val detailY = m.headerHeight + m.bodyHeight - 10.0
              if isCanvas && !isAggregate then
                info.flatMap(_.runSeconds) match
                  case Some(s) if s.isFinite =>
                    line("Run time " + elapsedTime(s), bodyX, detailY,
                      m.subSize, 400, theme.muted, detailWidth,
                      role = M7AdaptiveGL.Role.Detail, relX = meterFlag,
                      relY = m.bodyHeight - 10.0)
                  case _ =>
                    line("Run time unavailable", bodyX, detailY,
                      m.subSize, 400, theme.muted, detailWidth,
                      role = M7AdaptiveGL.Role.Detail, relX = meterFlag,
                      relY = m.bodyHeight - 10.0)
              else if measured then
                line(math.round(meterF * 100).toInt.toString + "% context remaining",
                  bodyX, detailY, m.subSize, 400, theme.muted, detailWidth,
                  role = M7AdaptiveGL.Role.Detail, relX = meterFlag,
                  relY = m.bodyHeight - 10.0)
              // Activity label under the tile glyph (11px, weight 600,
              // centered on the tile — original drawActivityTile label).
              val actLabel = activityLabel(activity)
              if actLabel.nonEmpty then
                sb += ProgressiveScene.M6TextLine(
                  text = actLabel, x = 0.0,
                  y = tileTop + m.tileHeight - 12.0,
                  size = 11.0, weight = 600, color = theme.text,
                  alignCenterOf = 2.0 + tileWidth / 2.0, maxWidth = tileWidth,
                  role = M7AdaptiveGL.Role.ActivityLabel,
                  alignMode = M7AdaptiveGL.Align.Center,
                  relX = 2.0 + tileWidth / 2.0,
                  // M7: ABSOLUTE world Y (center semantics, equal to the
                  // y field: tileTop + tileHeight - 12 = 91) — the role 6
                  // shader reads it exactly once (rel.y * uScale).
                  relY = tileTop + m.tileHeight - 12.0)
            sb.toList

        // Tile glyph: REAL platform emoji via the text atlas (no detection,
        // no placeholder — C6). Single-composition geometry (C-REAL-1):
        // glyph size 40 WORLD units, top offset tileTop +
        // (tileHeight - size)/2 - 7, all in world units — the same design
        // at every scale. The atlas quad y is the glyph CENTER.
        val emoji = activityEmoji(actCode)
        val emojiSize = 40.0
        val emojiTop = tileTop + (m.tileHeight - emojiSize) / 2.0 - 7.0
        val emojiY = emojiTop + emojiSize / 2.0
        val allLines =
          if emoji.nonEmpty && !isAggregate then
            // EXACT activity glyph: the emoji flag is explicit (C9) — no
            // codepoint scan, so headings with "·"/punctuation/non-English
            // text stay on the normal dashboard font stack.
            ProgressiveScene.M6TextLine(
              text = emoji, x = 0.0, y = emojiY,
              size = emojiSize, weight = 400, color = theme.text,
              alignCenterOf = 2.0 + tileWidth / 2.0, emoji = true,
              role = M7AdaptiveGL.Role.Glyph,
              alignMode = M7AdaptiveGL.Align.Center,
              relX = 2.0 + tileWidth / 2.0, relY = emojiY) :: lines
          else lines

        retained += 64 + n.id.length + allLines.foldLeft(0)((a, l) => a + l.text.length)

        ProgressiveScene.SceneCard(
          id = n.id,
          worldX = cardX, worldY = cardY,
          width = width, height = m.cardHeight,
          stateCode = stateCodeOf(n.state),
          ownerFlag = if ownerName.nonEmpty then 1.0f else 0.0f,
          selectedFlag = if selection.contains(n.id) then 1.0f else 0.0f,
          severityNorm = math.min(n.severity, 4).toFloat,
          label = "",
          detail = ProgressiveScene.M6CardDetail(
            activity = actCode.toFloat,
            variant = variant,
            meter = meterF,
            meterPresent = meterPresentF,
            dimmed = dimmed,
            headerHeight = m.headerHeight.toFloat,
            tileHeight = m.tileHeight.toFloat,
            tileWidth = tileWidth.toFloat,
            fill = theme.fillOf(ntype),
            frame = theme.frameOf(ntype),
            symbolCode = symbolCode,
            lines = allLines,
          ),
        )
      }
    }

    val folds = geom.placed.flatMap { p =>
      if p.hasChildren then
        Some(FoldQuad(p.id,
          x = p.x + m.cardWidth(p.depth),
          y = p.y - m.foldHeight / 2,
          w = m.foldWidth, h = m.foldHeight,
          color = theme.frameOf(M6GraphLayout.nodeType(p.id)),
          hitX = m.hitInset, hitY = (m.foldHeight - m.hitHeight) / 2,
          hitW = m.hitWidth, hitH = m.hitHeight))
      else None
    }
    retained += folds.length * 48

    // M7 NEW TREE WEBGL: the first-class themed planner ("Plant new
    // tree"). Identified by the variant=4f SENTINEL — never by id: the
    // empty id is honest (no fake node id leaks to data) and id collisions
    // are impossible by construction. No activity/state/meter: nothing
    // bogus is claimed. Geometry verbatim: W m.width, H 79, X m.inset,
    // worldY = topInset - (79 + (step - cardHeight - 3)/2 + treeGap).
    val planner =
      if plannerEnabled then
        val plannerH = 79.0
        Some(ProgressiveScene.SceneCard(
          id = "",
          worldX = m.inset,
          worldY = topInset -
            (plannerH + (m.step - m.cardHeight - 3.0) / 2.0 + m.treeGap),
          width = m.width,
          height = plannerH,
          stateCode = 0.0f, ownerFlag = 0.0f, selectedFlag = 0.0f,
          severityNorm = 0.0f,
          label = "",
          detail = ProgressiveScene.M6CardDetail(
            variant = 4.0f, // THE planner sentinel (NOT 3 = M6 typed card)
            headerHeight = 0.0f,
            tileHeight = 71.0f,
            tileWidth = 84.0f,
            fill = theme.canvasFill, // --theme-toolbar (forest #183629)
            frame = theme.canvasFrame, // #62ad85 inside border (NOT accent)
            symbolCode = 0.0f,
            // Forest tile rect [3,87]x[4,75] (84x71 centred inside the
            // 3-unit border); y = line CENTRE (worldQuadFor semantics).
            lines = List(
              // Tree 🌲 — 71px left tile, ABOVE "New" (role 11: bounded
              // natural-scale compensation — a little over the bare scaled
              // size at 25/35%, natural at 100%+; drops DOWN to the tile
              // middle once the caption fades out — never fades itself).
              ProgressiveScene.M6TextLine(
                text = "🌲", x = 0.0, y = 32.5, size = 40.0, weight = 400,
                color = theme.text, emoji = true,
                role = M7AdaptiveGL.Role.PlannerTree,
                alignMode = M7AdaptiveGL.Align.Center,
                relX = 45.0, relY = 32.5),
              // "New" — action label under the tree (11px/600); role 10
              // fades it when the projected card width is cramped.
              ProgressiveScene.M6TextLine(
                text = "New", x = 0.0, y = 63.0, size = 11.0, weight = 600,
                color = theme.text, alignCenterOf = 45.0,
                role = M7AdaptiveGL.Role.PlannerLabel,
                alignMode = M7AdaptiveGL.Align.Center,
                relX = 45.0, relY = 63.0),
              // "+" — prominent (58px), themed accent ink (NOT white);
              // role 12: the ACTUAL centre proportional to the available
              // width right of the tile (shader — any m.width, mobile
              // included; same bounded boost as the tree).
              ProgressiveScene.M6TextLine(
                text = "+", x = 0.0, y = 39.5, size = 58.0, weight = 400,
                color = theme.accent,
                role = M7AdaptiveGL.Role.PlannerPlus,
                alignMode = M7AdaptiveGL.Align.Center,
                relY = 39.5),
            ),
          ),
        ))
      else None
    planner.foreach { p =>
      retained += 64 + p.id.length +
        p.detail.lines.foldLeft(0)((a, l) => a + l.text.length)
    }

    // Curves paint the PARENT's frame color (original: the fold's live
    // branch color shared with the connector). geom.curves is built by
    // iterating geom.placed in order, so the parallel parent list aligns.
    val placedById = geom.byId
    val curveColors: List[(Float, Float, Float)] =
      geom.placed.flatMap { p =>
        p.parentId.filter(placedById.contains).map(pid =>
          theme.frameOf(M6GraphLayout.nodeType(pid)))
      }.toList

    Result(geom, cards, geom.curves, curveColors, folds, retained, planner)
end M6GraphScene