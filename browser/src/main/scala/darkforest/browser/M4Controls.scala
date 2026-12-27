package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.nodes.ChildNode
import darkforest.screen.m4.{M4Filters, Palette}
import org.scalajs.dom

/**
 * M4 toolbar controls (browser/m4-controls.md): the REAL functional
 * controls for authorized search, workspace / failed / unclaimed filtering,
 * the time range, the six palettes and the marquee toggle.
 *
 * Typed eDSL discipline:
 *  - the three cases the closed `ToolbarControl` enum carries (Search,
 *    WorkspaceFilter, FailedOnly) are hosted by ForestApp's EXHAUSTIVE
 *    `toolbarControl` match through the named [[darkforest.screen.m4.M4Screen]]
 *    extension — this class only builds the translations;
 *  - the remaining cases ride the CLOSED [[darkforest.screen.m4.M4Screen.M4Control]]
 *    vocabulary, translated exhaustively in [[m4Control]];
 *  - no arbitrary layout HTML or actions: every control is a Laminar element
 *    with a stable `data-action` selector and an aria label.
 *
 * Controls are built ONCE (stable element identity — the cached-control
 * discipline of ForestApp); all state binds reactively, so patches never
 * re-create DOM and never drop focus.
 */
final class M4Controls(
    /** View-private filter state (owned by the app). */
    filters: Var[M4Filters.State],
    paletteVar: Var[Palette],
    marqueeMode: Var[Boolean],
    /** Touch/keyboard multi-select MODE: while ON, plain taps toggle
     *  membership (original multi-selection without a modifier key). */
    multiSelectMode: Var[Boolean],
    /** Authorized workspaces from `welcome` (never invented). */
    workspaces: Var[List[String]],
    /** Live filter summary text ("N of M runs · Search: … · …"). */
    summary: Signal[String],
    onSearch: String => Unit,
    onToggleWorkspace: String => Unit,
    onToggleOutcome: String => Unit,
    onToggleAction: String => Unit,
    onFailedOnly: () => Unit,
    onUnclaimedOnly: () => Unit,
    onTimeRange: M4Filters.TimeRange => Unit,
    onPalette: Palette => Unit,
    onMarqueeMode: Boolean => Unit,
    onMultiSelectMode: Boolean => Unit,
    onClearFilters: () => Unit,
    /** B REAL-8: shared human labels for the CLOSED outcome/activity
     *  vocabularies (graph/inspector parity); out-of-list values pass
     *  through verbatim. Raw data-value/data-filter/aria-checked and
     *  onToggle(v) are unchanged. */
    outcomeDisplay: String => String,
    activityDisplay: String => String,
    /** M7 F10 (OPTIONAL — the default keeps every existing call site
     *  source-compatible): the live failed-run count inside the LOADED
     *  AUTHORIZED WINDOW — the scope the browser actually has. F3 supplies
     *  Some(N) ONLY when the window is Live and individual (a bounded or
     *  partial window never pretends a total); None = unknown, and the
     *  button then shows NO number (never a pretend 0). This count is the
     *  loaded-window scope, NOT a global forest total. */
    failedInView: Signal[Option[Int]] = Val[Option[Int]](None),
):

  import scala.scalajs.js

  private var searchInput: Option[dom.html.Input] = None
  private var clearFiltersEl: Option[dom.html.Button] = None
  private var customFromInput: Option[dom.html.Input] = None
  private var customToInput: Option[dom.html.Input] = None

  /** Custom-range picker visibility: selecting "custom" in the closed
   *  select shows the two datetime fields (original `#time-custom`);
   *  they hide again when a preset or All time is chosen. */
  private val customPicked = Var(false)

  /** Validation error for the custom range (role=alert; empty = none). */
  private val customError = Var("")

  // ------------------------------------------------------------------ helpers
  // (class-private: companion-object members are NOT in scope here)

  private val TimeAll = "all"
  private val TimeCustom = "custom"

  /** data-* attribute helper (Laminar 17 has no generated data bindings). */
  private def dataAttr(name: String) = htmlAttr(name, StringAsIsCodec)
  private def ariaText(name: String) = aria.ariaAttr(name, StringAsIsCodec)
  private def forIdAttr = htmlAttr("for", StringAsIsCodec)

  private def parseTime(value: String): M4Filters.TimeRange =
    if value == TimeAll then M4Filters.TimeRange.All
    else
      value.toLongOption match
        case Some(d) if d > 0 => M4Filters.TimeRange.Last(d)
        case _ => M4Filters.TimeRange.All

  /** The select's displayed value for a range: presets round-trip; a custom
   *  range displays as "custom" (the fields carry the exact bounds). */
  private def timeToValue(range: M4Filters.TimeRange): String = range match
    case M4Filters.TimeRange.All => TimeAll
    case M4Filters.TimeRange.Last(d) =>
      if M4Filters.PresetSeconds.contains(d) then d.toString else TimeAll
    case M4Filters.TimeRange.Custom(_, _) => TimeCustom

  /** Parse a datetime-local value into EPOCH SECONDS with the ORIGINAL
   *  validation (filters.js custom-time rule): the wall-clock value must
   *  round-trip through the instant (a DST-ambiguous/nonexistent wall time
   *  fails the round-trip and is rejected), and the value must be present.
   *  Returns None when invalid. */
  private def parseLocalDateTime(el: dom.html.Input): Option[Double] =
    val value = el.value
    if value.isEmpty then None
    else
      val d = new js.Date(value)
      val t = d.getTime()
      if t.isNaN then None
      else if t - d.getTimezoneOffset() * 60000 != el.valueAsNumber then None
      else Some(t / 1000.0)

  /** Apply the custom range after validation: from <= to, both parseable;
   *  failures surface as a role=alert message and never touch the filter. */
  private def applyCustomRange(): Unit =
    for
      fromEl <- customFromInput
      toEl <- customToInput
    do
      (parseLocalDateTime(fromEl), parseLocalDateTime(toEl)) match
        case (Some(from), Some(to)) if from <= to =>
          customError.set("")
          onTimeRange(M4Filters.TimeRange.Custom(from, to))
        case (Some(_), Some(_)) =>
          customError.set("The end of the custom range must not be before its start.")
        case _ =>
          customError.set("Enter a valid start and end for the custom range.")

  /** Focus the search field (the "/" shortcut and the clear action). */
  def focusSearch(): Unit =
    searchInput.foreach(_.focus())

  /** Reset the visible search text (Escape / clear) WITHOUT firing the
   *  input event (the app already updated its state). */
  def setSearchValue(text: String): Unit =
    searchInput.foreach(el => el.value = text)

  // ------------------------------------------------------------------ build
  //
  // Every control is a public val built ONCE (stable element identity —
  // the cached-control discipline). ForestApp's m4Strip composes them
  // through the exhaustive toolbarControl / m4Control matches; the nodes
  // are NEVER mounted twice.

  /** Search field + clear button (original `#run-search` / `#clear-search`
   *  identity; "/" focuses, Escape clears while focused). */
  val searchControl: Div = div(
    cls := "control m4-search",
    label(
      cls := "m4-search-label",
      forIdAttr := "run-search",
      "Find run",
    ),
    input(
      idAttr := "run-search",
      cls := "m4-search-input",
      `type` := "search",
      ariaText("keyshortcuts") := "/",
      title := "Search by ID, workspace, type or status (keyboard: /)",
      // M7 F9: the SERVER haystack is CLOSED (core.ViewFilter): node id,
      // owning conversation, workspace, type label, status label — title,
      // assignment and summary are UNREPRESENTABLE and never searchable.
      // The placeholder names the real fields, SHORT for narrow toolbars;
      // the legacy identity (#run-search, "Find run" label, / shortcut,
      // Escape clear, clear-search button) is unchanged.
      placeholder := "ID, workspace, status",
      maxLength := M4Filters.MaxSearchLength,
      value <-- filters.signal.map(_.search),
      onInput.mapToValue --> ((text: String) => onSearch(text)),
      onKeyDown.filter(_.key == "Escape") --> ((_: dom.KeyboardEvent) =>
        if filters.now().search.nonEmpty then onSearch("") else focusSearch()),
      onMountCallback(ctx => searchInput = Some(ctx.thisNode.ref)),
    ),
    button(
      idAttr := "clear-search",
      cls := "control m4-clear-search",
      dataAttr("data-action") := "clear-search",
      ariaText("label") := "Clear run search",
      title := "Clear the search query",
      hidden <-- filters.signal.map(_.search.isEmpty),
      "Clear",
      // F15: activating Clear HIDES this button (the search is now empty)
      // and would strand focus on body — return it to the always-visible
      // input via the existing focusSearch(). Escape, the "/" shortcut and
      // the debounced refilter path are unchanged.
      onClick --> ((_: dom.MouseEvent) =>
        onSearch("")
        focusSearch()),
    ),
  )

  /** Workspace filter: one toggle per AUTHORIZED workspace (welcome),
   *  rebuilt ONLY when the set changes (cached-control discipline). */
  private var workspaceKey: Option[List[String]] = None
  private var workspaceButtons: Seq[ChildNode.Base] = Nil

  val workspaceControl: Div = div(
    cls := "control m4-workspaces",
    dataAttr("data-action") := "workspace-filter",
    children <-- workspaces.signal.map { ws =>
      val items: Seq[ChildNode.Base] =
        if ws.isEmpty then Nil
        else
          if workspaceKey != Some(ws) then
            workspaceKey = Some(ws)
            workspaceButtons = ws.map { w =>
              button(
                cls := "control m4-workspace",
                dataAttr("data-workspace") := w,
                ariaText("pressed") <-- filters.signal.map(f =>
                  if f.excludedWorkspaces.contains(w) then "true" else "false"),
                title := s"Show or hide workspace $w",
                w,
                onClick --> ((_: dom.MouseEvent) => onToggleWorkspace(w)),
              )
            }
          workspaceButtons
      items
    },
  )

  /** Outcome filter: the CLOSED lower-case legacy outcome vocabulary
   *  (M4Filters.LegacyOutcomes) as role=checkbox toggles; each entry is an
   *  EXCLUSION (checked = shown). Unknown outcomes are allowed as entries
   *  by the pure model — the control offers the closed list only. */
  private def filterCheckboxGroup(
      groupAction: String,
      values: List[String],
      label: String,
      excluded: M4Filters.State => Set[String],
      onToggle: String => Unit,
      display: String => String,
  ): Div = div(
    cls := s"control m4-filter-group m4-$groupAction",
    dataAttr("data-action") := groupAction,
    role := "group",
    ariaText("label") := label,
    values.map { v =>
      button(
        cls := "control m4-filter-option",
        dataAttr("data-filter") := groupAction,
        dataAttr("data-value") := v,
        role := "checkbox",
        ariaText("checked") <-- filters.signal.map(f =>
          if !excluded(f).contains(v) then "true" else "false"),
        title := s"Show or hide runs with $label ${display(v)}",
        display(v),
        onClick --> ((_: dom.MouseEvent) => onToggle(v)),
      )
    }
  )

  val outcomeControl: Div = filterCheckboxGroup(
    "outcome-filter",
    M4Filters.LegacyOutcomes,
    "outcome",
    _.excludedOutcomes,
    onToggleOutcome,
    outcomeDisplay,
  )

  val activityControl: Div = filterCheckboxGroup(
    "activity-filter",
    M4Filters.LegacyActivities,
    "activity",
    _.excludedActions,
    onToggleAction,
    activityDisplay,
  )

  val failedOnlyControl: Div = div(
    cls := "control m4-failed-only",
    dataAttr("data-action") := "failed-only",
    button(
      cls := "control",
      dataAttr("data-action") := "failed-only",
      ariaText("pressed") <-- filters.signal.map(f =>
        if f.failedOnly then "true" else "false"),
      // M7 F10: the FILTER applies server-wide to the authorized forest;
      // only the badge NUMBER reflects the loaded authorized window, never
      // a global total — the tooltip says so. The compact badge shows ONLY
      // when F3 supplies Some(N) (Live + individual window); None renders
      // an empty span — no number, never a pretend 0. Width-friendly: a
      // leading space + digits only (style hook: .m4-failed-count).
      title := "Show only failed runs — the filter applies server-wide; the badge number reflects the loaded authorized window, not a global total",
      // Original dashboard label parity ("Failed runs").
      "Failed runs",
      span(
        cls := "m4-failed-count",
        // Laminar 17.1.0: failedInView is ALREADY a Signal — no .signal
        // accessor (that is Var/Val-only); map directly.
        child.text <-- failedInView.map {
          case Some(n) => s" $n"
          case None => ""
        },
      ),
      onClick --> ((_: dom.MouseEvent) => onFailedOnly()),
    ),
  )

  val unclaimedOnlyControl: Div = div(
    cls := "control m4-unclaimed-only",
    dataAttr("data-action") := "unclaimed-only",
    button(
      cls := "control",
      dataAttr("data-action") := "unclaimed-only",
      ariaText("pressed") <-- filters.signal.map(f =>
        if f.unclaimedOnly then "true" else "false"),
      title := "Show only unclaimed conversations",
      "Unclaimed only",
      onClick --> ((_: dom.MouseEvent) => onUnclaimedOnly()),
    ),
  )

  /** Time range: the closed rolling presets PLUS the original custom range
   *  (two datetime-local fields, validated on apply — the original
   *  `#time-custom` rule: DST round-trip check, start <= end). Choosing
   *  "custom" reveals the fields; Apply validates and applies. */
  val timeRangeControl: Div = div(
    cls := "control m4-time-range",
    dataAttr("data-action") := "time-range",
    label(cls := "m4-time-label", forIdAttr := "time-range", "Canvas start"),
    select(
      idAttr := "time-range",
      cls := "m4-time-select",
      title := "Filter by conversation start time",
      // Reflect the ACTIVE range (restored filters must show, not just act).
      value <-- filters.signal.map(f => timeToValue(f.time)),
      onChange.mapToValue --> ((value: String) =>
        if value == TimeCustom then
          // Reveal the fields WITHOUT applying (apply validates first).
          customPicked.set(true)
          customError.set("")
        else
          customPicked.set(false)
          customError.set("")
          onTimeRange(parseTime(value))),
      option(value := TimeAll, "All time"),
      option(value := "600", "Last 10 minutes"),
      option(value := "3600", "Last hour"),
      option(value := "86400", "Last day"),
      option(value := "604800", "Last week"),
      option(value := TimeCustom, "Custom range"),
    ),
    div(
      cls := "m4-time-custom",
      dataAttr("data-region") := "time-custom",
      // Visible only while a custom range is being composed/active.
      hidden <-- filters.signal.combineWith(customPicked.signal).map {
        case (f, picked) =>
          val isCustom = f.time match
            case M4Filters.TimeRange.Custom(_, _) => true
            case _ => false
          !(picked || isCustom)
      },
      label(cls := "m4-time-custom-label", forIdAttr := "time-custom-from", "From"),
      input(
        idAttr := "time-custom-from",
        cls := "m4-time-input",
        `type` := "datetime-local",
        title := "Custom range start (conversation start time)",
        onMountCallback(ctx => customFromInput = Some(ctx.thisNode.ref)),
        // Original rule: the end cannot precede the start.
        onChange --> ((_: dom.Event) =>
          customFromInput.foreach { from =>
            customToInput.foreach(to => to.setAttribute("min", from.value))
          }),
      ),
      label(cls := "m4-time-custom-label", forIdAttr := "time-custom-to", "To"),
      input(
        idAttr := "time-custom-to",
        cls := "m4-time-input",
        `type` := "datetime-local",
        title := "Custom range end (conversation start time)",
        onMountCallback(ctx => customToInput = Some(ctx.thisNode.ref)),
      ),
      button(
        cls := "control m4-time-apply",
        dataAttr("data-action") := "apply-custom-time",
        "Apply range",
        onClick --> ((_: dom.MouseEvent) => applyCustomRange()),
      ),
      div(
        cls := "m4-time-error",
        dataAttr("data-indicator") := "time-error",
        role := "alert",
        child.text <-- customError.signal,
      ),
    ),
  )

  /** The six ORIGINAL palettes (closed [[Palette]] declaration). Toggle
   *  buttons with aria-pressed — the same accessible pattern as the plant
   *  options; no invented palette, no radio-group semantics beyond the
   *  closed set. */
  val paletteControl: Div = div(
    cls := "control m4-palette",
    dataAttr("data-action") := "palette",
    role := "group",
    ariaText("label") := "Color theme",
    children <-- paletteVar.signal.map { current =>
      val items: Seq[ChildNode.Base] = Palette.all.map { p =>
        button(
          cls := "control m4-palette-option",
          dataAttr("data-palette") := Palette.wireKey(p),
          ariaText("pressed") <-- paletteVar.signal.map(c =>
            if c == p then "true" else "false"),
          // B9: ORIGINAL friendly display names; wire values (`data-palette`),
          // the buttons and aria-pressed semantics are unchanged.
          ariaText("label") := friendlyPaletteName(p),
          title := s"Use the ${friendlyPaletteName(p)} palette",
          friendlyPaletteName(p),
          onClick --> ((_: dom.MouseEvent) => onPalette(p)),
        )
      }
      items
    },
  )

  /** Original friendly theme names (darkforest theme picker parity).
   *  Display-only: wire keys and selection semantics stay [[Palette]]. */
  private def friendlyPaletteName(p: Palette): String = p match
    case Palette.Forest    => "Dark Forest (default)"
    case Palette.GruvLight => "Gruvbox Light"
    case Palette.GruvDark  => "Gruvbox Dark"
    case Palette.Paper     => "2 bit black on white"
    case Palette.Ink       => "2 bit white on black"
    case Palette.Crt       => "2 bit green on black"

  /** Marquee mode toggle: while ON, a pointer drag on the canvas draws the
   *  selection rectangle instead of panning (Shift+drag works without the
   *  toggle; mouse pointers only — touch keeps tap/pinch). */
  val marqueeControl: Div = div(
    cls := "control m4-marquee",
    dataAttr("data-action") := "marquee",
    button(
      cls := "control",
      dataAttr("data-action") := "marquee",
      ariaText("pressed") <-- marqueeMode.signal.map(on =>
        if on then "true" else "false"),
      title := "Marquee selection (or hold Shift and drag)",
      "Marquee",
      onClick --> ((_: dom.MouseEvent) => onMarqueeMode(!marqueeMode.now())),
    ),
  )

  /** Multi-select MODE (touch and keyboard): while ON, plain taps/Enter
   *  TOGGLE membership instead of replacing the selection — the original
   *  multi-selection semantics without a modifier key. Bounded to
   *  M4Selection.MaxPinned pins by the pure machine. */
  val multiSelectControl: Div = div(
    cls := "control m4-multi-select",
    dataAttr("data-action") := "multi-select",
    button(
      cls := "control",
      dataAttr("data-action") := "multi-select",
      ariaText("pressed") <-- multiSelectMode.signal.map(on =>
        if on then "true" else "false"),
      title := "Multi-select mode: taps add or remove runs from the selection",
      "Multi-select",
      onClick --> ((_: dom.MouseEvent) => onMultiSelectMode(!multiSelectMode.now())),
    ),
  )

  /** Live filter summary + reset (original `#filter-summary` /
   *  `#clear-filters` identity). */
  val summaryControl: Div = div(
    cls := "m4-summary",
    outputTag(
      idAttr := "filter-summary",
      cls := "m4-filter-summary",
      ariaText("live") := "polite",
      dataAttr("data-indicator") := "filter-summary",
      child.text <-- summary,
    ),
    button(
      idAttr := "clear-filters",
      cls := "control m4-clear-filters",
      dataAttr("data-action") := "clear-filters",
      "Clear filters",
      hidden <-- filters.signal.map(_.isDefault),
      onMountCallback(ctx => clearFiltersEl = Some(ctx.thisNode.ref)),
      // F15: clearing returns the filters to default, which HIDES this
      // button and would strand focus on body. Capture focus ownership
      // BEFORE clearing (the hide can blur the button synchronously), then
      // return focus to the always-visible search field — ONLY when this
      // button held focus. Other paths that clear filters (the dialog's
      // "Show all", toolbar resets) never steal focus.
      onClick --> ((_: dom.MouseEvent) =>
        val heldFocus = clearFiltersEl.exists(_ == dom.document.activeElement)
        onClearFilters()
        if heldFocus then focusSearch()),
    ),
  )
