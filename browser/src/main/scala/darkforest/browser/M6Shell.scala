package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.nodes.ChildNode
import org.scalajs.dom
import scala.scalajs.js

/**
 * M6 desktop shell chrome (milestone 6): static, stateless Laminar builders
 * for the branded desktop surface that brings the mounted screen to parity
 * with the ORIGINAL dashboard (darkforest/web/static/index.html; reference
 * image docs/images/themes/forest.png).
 *
 * Design rules (coordinator scope, M6):
 *  - every builder is STATELESS chrome: state (palette, font, filters,
 *    selection, connection) is injected by [[ForestApp]] through Signals and
 *    callbacks — this object owns no Var and no protocol state;
 *  - the Laminar eDSL is preserved end-to-end (no innerHTML, no manual DOM
 *    construction except the injected `<style>` in [[M6ShellStyles]]);
 *  - accessibility mirrors the original dashboard: the separator is a real
 *    `role="separator"` with keyboard resizing (original `#resize-details`
 *    contract), the settings dialog is a native `<dialog>` (modal focus
 *    containment + Escape), and the forest help is a native `<details>`;
 *  - the frozen e2e/test identities stay intact: the connection readout,
 *    search field, filter chips, summary and palette chips are the EXISTING
 *    M4 controls re-hosted here — never duplicated, never re-implemented.
 *
 * The companion stylesheets: the shell chrome CSS (`.m6-*` rules) is owned by
 * G and lives in `browser/web/style.css`; [[M6ShellStyles]] is a small
 * updater that serves the inspector stylesheet ([[M6Inspector]].css) into a
 * dedicated `<style>` element on mount/remount.
 */
object M6Shell:

  private def dataAttr(name: String) = htmlAttr(name, StringAsIsCodec)
  private def ariaText(name: String) = aria.ariaAttr(name, StringAsIsCodec)

  /** The ORIGINAL masthead quote (darkforest/web/static/index.html — the
   *  Berkeley line rendered under the brand title in every theme image). */
  private val BrandQuote =
    "\u201CIf a tree falls in a forest and no one is around to hear it, " +
      "does it make a sound?\u201D \u2014 George Berkeley."

  /**
   * The brand logo slot: a decorative `<span class="m6-logo">` whose
   * background image is supplied by the shell stylesheet (G owns the
   * `.m6-logo` rule in style.css — the ORIGINAL per-theme logo artwork).
   * Decorative: hidden from the accessibility tree (the adjacent title
   * carries the brand name).
   */
  private def brandLogo: ChildNode.Base =
    span(cls := "m6-logo", aria.hidden := true)

  /**
   * The branded top bar (original `.masthead` parity): logo + DarkForest
   * title + the Berkeley quote on the left; the app-injected status slot
   * (the frozen `[data-connection]` readout, restyled as the original "Live"
   * pill) and the settings gear on the right.
   */
  def masthead(statusSlot: ChildNode.Base, actions: Seq[ChildNode.Base]): Div =
    div(
      cls := "m6-masthead",
      role := "banner",
      div(
        cls := "m6-brand",
        brandLogo,
        div(
          cls := "m6-brand-text",
          h1(cls := "m6-brand-title", "DarkForest"),
          p(cls := "m6-brand-quote", BrandQuote),
        ),
      ),
      div(cls := "m6-masthead-actions", statusSlot +: actions),
    )

  /**
   * The settings gear button (original `#theme-settings` parity): opens the
   * native settings dialog registered through [[settingsDialog]]. The glyph
   * is the ORIGINAL inline gear SVG from darkforest/web/static/index.html.
   */
  def settingsButton(onOpen: () => Unit): Button =
    button(
      cls := "m6-icon-btn",
      dataAttr("data-action") := "settings",
      idAttr := "m6-settings-button",
      ariaText("label") := "Settings",
      title := "Settings",
      ariaText("haspopup") := "dialog",
      ariaText("controls") := "m6-settings-dialog",
      onClick --> ((_: dom.MouseEvent) => onOpen()),
      svg.svg(
        svg.viewBox := "0 0 24 24",
        svg.width := "20",
        svg.height := "20",
        svg.fill := "none",
        svg.stroke := "currentColor",
        svg.strokeWidth := "1.7",
        aria.hidden := true,
        svg.path(svg.d :=
          "m9.5 3 .6-1h3.8l.6 2.4 2 .9 2.2-.8 2 3.3-1.6 1.8.2 2.4 1.6 1.7-1.9 3.4-2.3-.5-2 1.2-.5 2.3h-4l-.6-2.3-2-1.1-2.3.6-2-3.4 1.6-1.8v-2.3L3.3 8l2-3.4 2.3.7 1.8-1z"),
        svg.circle(svg.cx := "12", svg.cy := "11.4", svg.r := "3.1"),
      ),
    )

  /**
   * The settings dialog (original `#theme-dialog` parity): the six-theme
   * picker — hosted as the EXISTING frozen M4 palette chip group (single
   * palette UI, one source of truth: [[M4Palette]]) — plus the dashboard
   * font radios (the ORIGINAL `darkforest.font` preference vocabulary).
   * `register` receives the dialog element once (the gear opens it through
   * the native modal API); the Done button (and Escape) close it.
   */
  def settingsDialog(
      paletteControl: ChildNode.Base,
      fontSignal: Signal[String],
      onFont: String => Unit,
      register: dom.HTMLDialogElement => Unit,
  ): Div =
    var dialogEl: Option[dom.HTMLDialogElement] = None
    // Native close with a defensive fallback (the `open` attribute path) so
    // the dialog can never be stranded open on a platform quirk.
    def closeDialog(): Unit =
      try dialogEl.foreach(_.close())
      catch
        case _: Throwable =>
          try dialogEl.foreach(_.removeAttribute("open"))
          catch case _: Throwable => ()
    div(
      cls := "m6-settings-host",
      dialogTag(
        idAttr := "m6-settings-dialog",
        cls := "m6-settings",
        ariaText("labelledby") := "m6-settings-title",
        onMountCallback(ctx =>
          dialogEl = Some(ctx.thisNode.ref)
          register(ctx.thisNode.ref)),
        h2(idAttr := "m6-settings-title", cls := "m6-settings-title", "Settings"),
        fieldSet(
          legend("Color theme"),
          paletteControl,
        ),
        fieldSet(
          legend("Dashboard font"),
          fontRadio(M4Palette.FontProportional, "Proportional", fontSignal, onFont),
          fontRadio(M4Palette.FontMonospace, "Monospace", fontSignal, onFont),
        ),
        div(
          cls := "m6-settings-footer",
          button(
            cls := "m6-settings-done",
            "Done",
            onClick --> ((_: dom.MouseEvent) => closeDialog()),
          ),
        ),
      ),
    )

  /** One dashboard-font radio (original preferences.js vocabulary). */
  private def fontRadio(
      fontValue: String,
      text: String,
      current: Signal[String],
      onSelect: String => Unit,
  ): ChildNode.Base =
    label(
      cls := "m6-font-option",
      input(
        `type` := "radio",
        nameAttr := "m6-font",
        value := fontValue,
        checked <-- current.map(_ == fontValue),
        // Only the ACTIVATED radio commits (a click on the checked one is a
        // no-op; the frozen preference is never rewritten with a stale value).
        onChange.filter(e => e.target match
          case i: dom.html.Input => i.checked
          case _ => false) -->
          ((_: dom.Event) => onSelect(fontValue)),
      ),
      text,
    )

  /**
   * The forest-help disclosure (original `.forest-help` details parity):
   * the navigation/keyboard/filter guidance text. M7 (F9): the text now
   * describes THIS surface's real behaviour — plain wheel pans and
   * Ctrl+wheel/pinch zoom (ForestCameraInput.onWheel), + / - / 0 act while
   * the graph region is focused (region-scoped keydown), box selection is
   * Shift-drag or Marquee mode (M4Selection.shouldBeginMarquee), touch
   * multi-select rides Multi-select mode (no hold gesture exists), tree
   * Right/Left follow the M4-U4 fold convention, search covers the CLOSED
   * server haystack (no title), and the retry claim carries the fail-closed
   * refusal exception. Static text only — no state.
   */
  def forestHelp = detailsTag(
    cls := "m6-forest-help",
    summaryTag(cls := "m6-forest-help-summary", "Forest help"),
    div(
      cls := "m6-help-content",
      p("Follow the lines from canvases through sessions to their agents. " +
        "The newest canvases appear first. Scroll, swipe, or drag to " +
        "explore. Zoom with a two-finger pinch, Ctrl + wheel, or the zoom " +
        "slider (5% to 800%). With the graph focused, + and - zoom and 0 " +
        "resets. Select a card for run details. Shift-drag from the forest " +
        "background, or turn on Marquee, to select top-level canvases. Hold " +
        "Command or Control to add to a box selection or toggle a canvas " +
        "with a click or Space. On touchscreens, turn on Multi-select mode; " +
        "taps add or remove runs."),
      p("Use Find run to search by ID, workspace, type or status. Press / " +
        "to focus the search field. Filters narrow the authorized forest by " +
        "workspace, outcome, activity and canvas start time; Failed runs " +
        "and Unclaimed only focus the list further. The window re-reads " +
        "from the server with the active criteria."),
      p("Tab to a card, then use Up and Down to move through the cards in " +
        "top-to-bottom order. Right opens a collapsed branch or moves to " +
        "its first child; Left collapses an expanded branch or returns to " +
        "its parent. Home and End go to the first and last row of the " +
        "loaded window. Enter selects the focused card; Space toggles it."),
      p("When disconnected, the dashboard retries automatically and keeps " +
        "the last received data visible. If the server refuses the " +
        "connection, it stops retrying and offers a fresh login."),
    ),
  )

  /**
   * The inspector width separator (original `#resize-details` parity): a
   * `role="separator"` that drags with the pointer (capture-based, so the
   * gesture survives leaving the 6px strip) and resizes with the arrow keys
   * (Shift for a coarse step). Width is reported through `onWidth`, clamped
   * to `[minPx, maxPx]`; the aria value mirrors the live width. `widthNow`
   * is a plain read function (Signal.now() is protected in Laminar) used by
   * the drag/keyboard paths; `width` feeds the aria binding only.
   */
  def makeResizer(
      minPx: Double,
      maxPx: Double,
      width: Signal[Double],
      widthNow: () => Double,
      collapsed: Signal[Boolean],
      onWidth: Double => Unit,
  ): Div =
    var dragging = false
    var startX = 0.0
    var startWidth = 0.0
    def clamp(w: Double): Double = math.max(minPx, math.min(maxPx, w))
    val Step = 16.0
    val CoarseStep = 64.0
    // Named handlers (no multi-line lambda bodies inside the element list —
    // the file's established single-expression-per-modifier discipline).
    def beginDrag(e: dom.PointerEvent): Unit =
      dragging = true
      startX = e.clientX
      startWidth = widthNow()
      // Capture so the drag survives leaving the 6px strip; a refused
      // capture only degrades to per-element move events. The capture API
      // is invoked dynamically (the repo's established pattern — cf.
      // ForestCameraInput).
      try
        e.currentTarget.asInstanceOf[js.Dynamic].setPointerCapture(e.pointerId)
      catch case _: Throwable => ()
    // The inspector column sits RIGHT of the separator: dragging LEFT (or
    // pressing ArrowLeft) GROWS the details width — the separator moves
    // against the pointer, so the width is the NEGATIVE of the x delta.
    def dragTo(e: dom.PointerEvent): Unit =
      if dragging then onWidth(clamp(startWidth - (e.clientX - startX)))
    def endDrag(): Unit = dragging = false
    def resizeKey(e: dom.KeyboardEvent): Unit =
      val dir = e.key match
        case "ArrowLeft"  => 1.0   // expand (separator moves left)
        case "ArrowRight" => -1.0  // shrink
        case _            => 0.0
      if dir != 0.0 then
        e.preventDefault()
        onWidth(clamp(widthNow() + dir * (if e.shiftKey then CoarseStep else Step)))
    div(
      cls := "m6-resizer",
      idAttr := "m6-resize-details",
      role := "separator",
      // Collapse/restore (toolbar toggle-details): the separator leaves
      // layout together with the inspector column (inline style — G's sheet
      // owns the expanded geometry).
      htmlAttr("style", StringAsIsCodec) <-- collapsed
        .map(c => if c then "display:none;" else ""),
      ariaText("orientation") := "vertical",
      ariaText("label") := "Run details width",
      ariaText("valuenow") <-- width.map(w => w.round.toString),
      ariaText("valuemin") := minPx.round.toString,
      ariaText("valuemax") := maxPx.round.toString,
      tabIndex := 0,
      title := "Drag to resize details, or use the arrow keys",
      onPointerDown --> ((e: dom.PointerEvent) => beginDrag(e)),
      onPointerMove --> ((e: dom.PointerEvent) => dragTo(e)),
      onPointerUp --> ((_: dom.PointerEvent) => endDrag()),
      onPointerCancel --> ((_: dom.PointerEvent) => endDrag()),
      onKeyDown --> ((e: dom.KeyboardEvent) => resizeKey(e)),
    )