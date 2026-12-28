package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.nodes.ChildNode
import darkforest.core.RunInfo
import darkforest.screen.m4.{M4Selection => M4Pure}
import darkforest.wire.{HistoryRow, M2NodeRecord, M4Capabilities}
import org.scalajs.dom
import scala.scalajs.js
import scala.scalajs.js.timers.{clearTimeout, setTimeout, SetTimeoutHandle}
import scala.util.{Success, Try}

/**
 * M6 — the compact, polished inspector DETAILS and interactive EVENT HISTORY
 * (rewrite plan §2: "Laminar owns the search, filters, … history … and
 * keyboard navigation"; the ORIGINAL dashboard's `#details` run panel and
 * `#run-history` log are the visual/behavior reference:
 * `darkforest/web/static/js/inspector.js`, `history.js`, `history-events.js`,
 * `docs/images/themes/forest.png`).
 *
 * INTEGRATION (B wires this; nothing here edits ForestApp):
 *
 *   1. Create ONE instance per ForestApp mount (the caches and the search
 *      draft are mount-scoped; HMR remounts must build a fresh instance):
 *
 *        private val m6 = new M6Inspector(
 *          onSelectChild = id => selectM2Node(id),
 *          onExplain = (conv, node, seq) => m4Jobs.requestExplain(conv, node, seq),
 *        )
 *
 *   2. InspectorPane.Summary body  ->  m6.summary(
 *        model.signal, m4Sel.signal, m2ProjectionVar.signal.map(_ => orderedRowsCache))
 *
 *   3. InspectorPane.History body  ->  m6.history(
 *        model.signal, historyPagingButtons, m4CapabilitiesVar.signal)
 *      (the existing `historyPagingButtons` lazy val is passed THROUGH
 *      unchanged — `[data-action="history-more"/"history-newer"]` and their
 *      disabled bindings stay exactly as they are).
 *
 *   4. Serve [[M6Inspector.css]] AFTER the shell stylesheet (it is scoped to
 *      `.m6-*` plus additive `.history-row-*`/`.history-details*` rules and
 *      consumes ONLY `--forest-*` tokens).
 *
 * FROZEN SELECTORS preserved byte-for-byte for the e2e/legacy readers:
 *  - `.summary` carries ONLY the exact selection sentence
 *    ("Selected <id> (conversation <cid>) at observed revision <n>." /
 *    "N runs selected." / "Selected <id>." / "No conversation selected.") —
 *    rendered sr-only so the polished header can differ visually;
 *  - `[data-run-info="true"]` pane with `.run-info-row` /
 *    `.run-info-label` / `.run-info-value` rows and the EXACT frozen labels
 *    (Workspace/State/Activity/Badge/Context/Direct/Runtime/Wait) and value
 *    formats (legacy `runInfoTexts` readers); rows are ABSENT (not hidden)
 *    while the selection has no resolved RunInfo — the pane-populated wait
 *    must not sample a pre-resolve pane;
 *  - `.history-row` + `data-history-row="<exact kind>"` + `.history-row-kind`
 *    (exact kind text) + `button.history-explain[data-action="explain"]`
 *    with `data-event-seq` / `data-conversation-id` on APPROVED rows only
 *    (wire kind `tool error`, or `outcome` whose data state is the closed
 *    `failed` label) carrying an opaque `eventSeq`;
 *  - one `.history-row` per rendered history row (no client-side truncation:
 *    paging stays server-side through the existing buttons), so the
 *    `win-history-multipage-live` page-size assertions hold.
 *
 * GUARDS retained (no invented data, no raw diagnostics):
 *  - every visible string is bounded safe text (control chars stripped,
 *    lengths capped; Laminar escapes — never innerHTML, never a raw JSON
 *    dump); event descriptions are the ported CLOSED vocabulary of
 *    `history-events.js` (`eventDescription`), unknown kinds fall back to
 *    "Run updated";
 *  - the Explain button is ABSENT from the DOM (never a hidden/disabled
 *    placeholder) unless the row is an APPROVED diagnostic (wire kind
 *    `tool error`, or `outcome` whose data state is the closed `failed`
 *    label) carrying a relayed opaque `eventSeq`, the selection resolved to
 *    a canonical conversation id AND `explainEnabled` is announced; the
 *    request remains an explicit click, never automatic;
 *  - claim owner/revision shown is the server-observed badge on the row —
 *    the PINNED observed revision stays exclusively in the `.summary`
 *    sentence (patches never move it);
 *  - nothing here sends a socket frame: selection of a child run and the
 *    explain request ride the callbacks B supplies (existing resolve /
 *    M4Jobs guarded paths).
 *
 * LIVE FOCUS STABILITY: row/child elements are cached by stable key and
 * reused across emissions (Laminar diffs by element identity), so typing in
 * the search box, toggling the filter or a live patch never re-creates the
 * focused element; when a focused row/child genuinely leaves the view,
 * focus falls back to the section heading on the next tick (the original
 * `restoreFocus` discipline). The search input, filter select, paging
 * buttons and `<details>` open state are persistent elements.
 *
 * KEYBOARD: "/" focuses the event search (outside any field); Escape inside
 * the search clears it (the original log shortcuts).
 *
 * M7 (coordinator-assigned F6/F7/F8/F14/F18 — draft: m7-drafts/inspect.md):
 * the constructor gains `isHidden: String => Boolean = _ => false` (F3
 * supplies the real hidden predicate; the default keeps the two-arg
 * ForestApp call compiling). A sticky pinned compact identity
 * (`[data-m6-history-identity="true"]`) shows the REAL heading / short-ID /
 * state / owner WHERE KNOWN (unknown pieces are omitted, never invented;
 * no duplicate id when the heading already shows it); the inspector scroll
 * resets to the summary ONLY on a selection-target change (never on a WS
 * refresh). ONE short opaque display id (`.m6-identity`, the pinned bar)
 * with `[data-action="copy-id"]` copying the FULL authorized id —
 * navigator.clipboard with a legacy execCommand fallback and an accessible
 * success/failure region `[data-m6-copy-status="true"]`; hidden ids expose
 * no identity, owner or copy action. Narrow inspector panes stack the
 * date label/value with trimmed margins and never mid-word-wrap dates;
 * each history row's details disclosure carries a DISTINCT accessible name
 * (event action + exact local clock). All new styling lives in
 * [[M6Inspector]].css — no external stylesheet hook required.
 *
 * M7: constructor gains `openConversation: Signal[Option[(String,
 * Boolean)]]` (URL, different-demo-example; supplied by ForestApp). A
 * native "Open conversation ↗" anchor (`.m7-open-conversation`,
 * `data-action="open-conversation"`, wrapper `.m7-conversation-action`,
 * status `.m7-conversation-note`; CSS owned separately) renders
 * immediately after the run-title header; linkless states remove the
 * link and href entirely (never a phantom link) and show "Conversation
 * link unavailable."; no selection renders nothing.
 */
final class M6Inspector(
    /** Select a direct child run (rides the app's existing resolve/pin path). */
    onSelectChild: String => Unit,
    /** Explicit bounded explanation request (conversationId, nodeId, eventSeq). */
    onExplain: (String, String, String) => Unit,
    /** M7-F6/F7: integrator-supplied hidden predicate (F3, sole ForestApp
     *  integrator). Default `false` keeps the CURRENT two-arg ForestApp call
     *  compiling and behavior unchanged. Consulted on every emission: when
     *  true for the inspected id the inspector suppresses the status chip,
     *  `.m6-identity`, status notes, the Copy ID action and the pinned
     *  history identity bar — no hidden data, no hidden actions (copy
     *  included), no owner/id leak. Revoked claims need no handling here:
     *  the wire carries no claim observation at all for unauthorized/hidden
     *  rows (wire/Protocol.scala). */
    isHidden: String => Boolean = _ => false,
    /** Conversation-link seam — (URL, different-demo-example) for the
     *  inspected selection, supplied explicitly by the sole ForestApp
     *  construction site. The inspector never fabricates URLs or
     *  navigation. */
    openConversation: Signal[Option[(String, Boolean)]],
):

  import M6Inspector.*

  // data-* / aria-* attribute helpers (Laminar 17 has no generated data
  // bindings; same pattern as the shell's ForestApp helpers).
  private def dataAttr(name: String) = htmlAttr(name, StringAsIsCodec)
  private def ariaText(name: String) = aria.ariaAttr(name, StringAsIsCodec)
  // Laminar 17.1.0 HtmlAttrs ships `href` but NO prebuilt `target`/`rel`
  // (verified in the 17.1.0 sources) — same htmlAttr pattern as above.
  private def plainAttr(name: String) = htmlAttr(name, StringAsIsCodec)

  // ------------------------------------------------------------------ mount-scoped caches

  private val childCache = scala.collection.mutable.Map.empty[String, ChildNode.Base]
  private val rowCache = scala.collection.mutable.Map.empty[String, ChildNode.Base]
  private var historyNode: Option[String] = None
  private val queryVar = Var("")
  private val filterVar = Var("all")
  private val guideOpen = Var(false)
  private var summaryHeadingEl: Option[dom.HTMLHeadingElement] = None
  private var historyHeadingEl: Option[dom.HTMLHeadingElement] = None
  private var searchInputEl: Option[dom.html.Input] = None

  // M7-F6 scroll reset: the selection TARGET key + the summary root
  // element (scroll-port walk origin).
  private var summaryRootEl: Option[dom.HTMLDivElement] = None
  private var lastSelKey: Option[String] = None

  // M7-F7 copy feedback: "" idle | "success" | "failure" + the transient
  // auto-clear timer (cleared on target change and on unmount).
  private val copyStateVar = Var("")
  private var copyStatusTimer: SetTimeoutHandle = null
  private var copyButtonEl: Option[dom.html.Button] = None

  /** Release every cached node (call on unmount/dispose). */
  def dispose(): Unit =
    childCache.clear()
    rowCache.clear()
    historyNode = None
    queryVar.set("")
    filterVar.set("all")
    guideOpen.set(false)
    summaryHeadingEl = None
    historyHeadingEl = None
    searchInputEl = None
    summaryRootEl = None
    lastSelKey = None
    clearCopyState()
    copyButtonEl = None

  // ------------------------------------------------------------------ summary pane

  /** The run-details pane: header + jump, status line, identity, timing,
   *  the frozen run-info block, direct child runs and token usage. */
  def summary(
      model: Signal[Model.State],
      selection: Signal[M4Pure.State],
      rows: Signal[List[M2NodeRecord]],
  ): Div =
    val view: Signal[(Model.State, M4Pure.State, List[M2NodeRecord])] =
      model.combineWith(selection).combineWith(rows)

    div(
      cls := "inspector-summary m6-inspector-summary",
      dataAttr("data-m6-summary") := "true",
      // M7-F6: scroll reset on SELECTION TARGET changes only — an
      // independent observer, never part of a render binding, so a WS
      // refresh (patches with an unchanged selection) can never trip it.
      view.map { case (state, _, _) => selectionKey(state) } -->
        ((key: String) => onSelectionKeyChanged(key)),
      onMountCallback(ctx => summaryRootEl = Some(ctx.thisNode.ref)),
      // Laminar 17.1.0 MountHooks: onUnmountCallback takes the ELEMENT
      // directly (fn: El => Unit — NOT a MountContext like onMountCallback).
      onUnmountCallback(_ => clearCopyState()),
      // FROZEN exact selection sentence (sr-only; `.summary` text readers).
      div(cls := "summary summary-selection m6-sr-only",
        child.text <-- view.map { case (state, multi, _) =>
          selectionSentence(state, multi)
        },
      ),
      div(cls := "m6-run-header",
        h3(
          cls := "m6-run-heading",
          tabIndex := -1,
          dataAttr("data-focus") := "run-heading",
          title <-- view.map { case (state, multi, rowsList) => headingText(state, multi, rowsList) },
          child.text <-- view.map { case (state, multi, rowsList) => headingText(state, multi, rowsList) },
          onMountCallback(ctx => summaryHeadingEl = Some(ctx.thisNode.ref)),
        ),
        button(
          cls := "m6-history-jump",
          dataAttr("data-action") := "history-jump",
          ariaText("label") := "Go to event history",
          title := "Go to event history",
          "History",
          onClick --> ((_: dom.MouseEvent) => jumpToHistory()),
        ),
      ),
      // Conversation link action — immediately after the run-title header.
      conversationAction(view),
      div(cls := "m6-status-line",
        children <-- view.map { case (state, multi, rowsList) =>
          statusNodes(state, multi, rowsList)
        },
      ),
      dl(cls := "m6-run-timing",
        children <-- view.map { case (state, multi, rowsList) =>
          timingNodes(state, multi, rowsList)
        },
      ),
      detailsTag(
        cls := "m6-disclosure",
        dataAttr("data-disclosure") := "child-runs",
        // A cluster has NO direct-child list in the window: hide the
        // disclosure instead of claiming a false "Direct child runs (0)".
        hidden <-- view.map { case (state, multi, rowsList) =>
          clusterRow(state, multi, rowsList).isDefined
        },
        summaryTag(cls := "m6-disclosure-summary",
          child.text <-- view.map { case (state, multi, rowsList) =>
            childCountLabel(state, multi, rowsList)
          },
        ),
        ul(cls := "m6-child-runs",
          children <-- view.map { case (state, multi, rowsList) =>
            childListNodes(state, multi, rowsList, view)
          },
        ),
      ),
      // ONE collapsed disclosure carries the frozen run-info rows AND the
      // token/branch totals (the repeated state/usage/workspace block no
      // longer stacks two full panels): keyboard- and click-operable native
      // <details>, rows stay in the DOM for the frozen [data-run-info]
      // readers while collapsed.
      detailsTag(
        cls := "m6-disclosure",
        dataAttr("data-disclosure") := "usage",
        summaryTag(cls := "m6-disclosure-summary", "Usage & run details"),
        runInfoBlock(view),
        dl(cls := "m6-tokens",
          children <-- view.map { case (state, multi, rowsList) =>
            tokenNodes(state, multi, rowsList)
          },
        ),
      ),
    )

  /** The frozen M4 run-info block: EXACT labels/values, rows absent (not
   *  hidden) while the selected row carries no resolved RunInfo. */
  private def runInfoBlock(
      view: Signal[(Model.State, M4Pure.State, List[M2NodeRecord])],
  ): Div =
    val infoSignal: Signal[Option[RunInfo]] =
      view.map { case (state, _, rowsList) =>
        state.selection.flatMap(sel => rowsList.find(_.id == sel.nodeId).flatMap(_.info))
      }
    div(
      cls := "run-info",
      dataAttr("data-run-info") := "true",
      children <-- infoSignal.map(runInfoNodes),
    )

  private def runInfoNodes(info: Option[RunInfo]): Seq[ChildNode.Base] =
    info match
      case None => Nil
      case Some(r) =>
        val remaining = for (u <- r.used; c <- r.capacity) yield c - u
        Seq(
          infoRow("Workspace", boundedText(r.workspace)),
          infoRow("State", M6GraphScene.outcomeLabel(r.state)),
          infoRow("Activity", r.activity.flatMap(boundedTextOpt).getOrElse("—")),
          infoRow("Badge", if r.badge.trim.isEmpty then "none" else boundedText(r.badge)),
          infoRow("Context",
            s"used ${fmtAmount(r.used)} of ${fmtAmount(r.capacity)}" +
              remaining.map(v => s" (remaining ${fmtAmount(Some(v))}).").getOrElse(".")),
          infoRow("Direct",
            s"input ${fmtAmount(r.input)} · output ${fmtAmount(r.output)}"),
          infoRow("Runtime", fmtRunSeconds(r.runSeconds)),
          infoRow("Wait", r.waitUntil match
            case Some(w) if w.isFinite && w >= 0.0 =>
              s"until ${M6Time.dayTimeProducer(w)}"
            case _ => "—"),
        )

  private def infoRow(label: String, value: String): Div =
    div(cls := "run-info-row",
      span(cls := "run-info-label", label),
      span(cls := "run-info-value", value),
    )

  // ------------------------------------------------------------------ summary pieces

  private def headingText(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
  ): String =
    if multi.count > 1 then s"${multi.count} runs selected"
    else
      val activeId = activeIdOf(state, multi)
      activeId.flatMap(id => rowsList.find(_.id == id)) match
        case Some(row) =>
          // Clusters get the honest aggregate label (Cluster · N
          // descendants), never an individual-looking id heading.
          if row.aggregateRuns.isDefined then M6GraphScene.titleOf(row)
          else row.assignment.filter(_.trim.nonEmpty).getOrElse(M6GraphScene.nameOf(row.id))
        case None => activeId.getOrElse("Run details")

  /** The single inspected row id (multi-selection inspects nothing). */
  private def activeIdOf(state: Model.State, multi: M4Pure.State): Option[String] =
    if multi.count > 1 then None
    else multi.primary.map(_.nodeId).orElse(state.selection.map(_.nodeId))

  private def selectionSentence(state: Model.State, multi: M4Pure.State): String =
    if multi.count > 1 then s"${multi.count} runs selected."
    else state.selection match
      case None =>
        if multi.count == 1 then s"Selected ${multi.selectedIds.head}."
        else "No conversation selected."
      case Some(sel) =>
        val observed = sel.observedRev.map(_.toString).getOrElse("none")
        val canonical = sel.conversationId.map(c => s" (conversation $c)").getOrElse("")
        s"Selected ${sel.nodeId}$canonical at observed revision $observed."

  /** Cluster (aggregate) selection: `aggregateRuns.isDefined` — Some(0) IS a
   *  cluster (the field counts VISIBLE descendants), never an individual. */
  private def clusterRow(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
  ): Option[M2NodeRecord] =
    if multi.count > 1 then None
    else
      activeIdOf(state, multi)
        .flatMap(id => rowsList.find(_.id == id))
        .filter(_.aggregateRuns.isDefined)

  private def statusNodes(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
  ): Seq[ChildNode.Base] =
    if multi.count > 1 then Seq(p(cls := "m6-multi-note", s"${multi.count} runs selected."))
    else if clusterRow(state, multi, rowsList).isDefined then
      // A cluster selection is NOT an individual: no status badge, no
      // coarse state — just the honest zoom note.
      Seq(p(cls := "m6-status-note", "Zoom in to inspect the cluster"))
    else
      val identity = identityText(state, multi, rowsList)
      val identityNode =
        if identity.trim.isEmpty then Nil else Seq(span(cls := "m6-identity", identity))
      activeIdOf(state, multi) match
        case None =>
          if identity.trim.isEmpty then
            Seq(p(cls := "m6-muted", "Select a run to inspect it."))
          else identityNode
        case Some(id) if isHidden(id) =>
          // M7-F6/F7: a hidden inspected id exposes NO identity, status
          // chip or notes and NO hidden actions (Copy ID included).
          Nil
        case Some(id) =>
          val row = rowsList.find(_.id == id)
          val rawState = row.flatMap(_.info.map(_.state)).orElse(row.map(_.state)).getOrElse("")
          val badge = row.flatMap(_.info.map(_.badge)).getOrElse("")
          val chip =
            if rawState.trim.isEmpty then Nil
            else Seq(span(cls := "m6-status-badge",
              dataAttr("data-state") := rawState,
              // M6GraphScene status vocabulary (C-REAL-3): the DETAILED
              // outcomeLabel wins when a mapped state exists; the coarse
              // fallback claims ONLY settled -> Finished / failed -> Failed;
              // an ambiguous Growing (or unknown) state is never claimed
              // either way and stays "Not reported".
              row.map(M6GraphScene.statusLabelOf).getOrElse("Not reported")))
          val note = badge match
            case RunInfo.BadgeStale =>
              Seq(p(cls := "m6-status-note",
                "Stale connection. The dashboard has stopped receiving timely updates."))
            case RunInfo.BadgeHung =>
              Seq(p(cls := "m6-status-note",
                "Possibly stalled. The run has not reported progress recently."))
            case _ => Nil
          chip ++ identityNode ++ copyNodes(id) ++ note

  // ------------------------------------------------- M7-F6 scroll reset

  /** M7-F6: the selection TARGET key — WHICH run is inspected (id +
   *  conversation). Patches / WS refresh never move the selection
   *  (Model: "Patches never move it"), so only a target change resets the
   *  inspector scroll; an observedRev-only change (explicit
   *  refresh-selection) is NOT a target change and never scrolls. */
  private def selectionKey(state: Model.State): String =
    state.selection match
      case None => ""
      case Some(sel) => s"${sel.nodeId}\u0000${sel.conversationId.getOrElse("")}"

  private def onSelectionKeyChanged(key: String): Unit =
    if lastSelKey.contains(key) then ()
    else
      val first = lastSelKey.isEmpty
      lastSelKey = Some(key)
      // Copy feedback is never stale across a target change.
      clearCopyState()
      if !first && key.nonEmpty then setTimeout(0.0)(scrollInspectorToTop())

  /** M7-F6: return the inspector scroll to the summary. The scroll port is
   *  the NEAREST scrollable ancestor of the summary root — the shell's
   *  `.m6-inspector-col` (G-owned `overflow-y: auto`; never edited here).
   *  Walked, not hardcoded: the contract survives layout changes; absent
   *  a scrollable ancestor within 16 levels the call is a no-op. */
  private def scrollInspectorToTop(): Unit =
    // scalajs-dom 2.8: `parentElement` lives on HTMLElement ONLY (not
    // Element) — the walk is typed as HTMLElement throughout.
    var el: dom.HTMLElement = summaryRootEl.orNull
    var steps = 0
    while el != null && steps < 16 do
      if el.clientHeight > 0 && el.scrollHeight > el.clientHeight + 1 then
        el.scrollTop = 0
        el = null
      else
        el = el.parentElement
        steps += 1

  // ----------------------------------------------------- M7-F7 copy seam

  private def copyNodes(id: String): Seq[ChildNode.Base] =
    Seq(
      button(
        cls := "m6-copy-id",
        dataAttr("data-action") := "copy-id",
        // "" idle | "success" | "failure" — cleared on target change.
        dataAttr("data-copy-state") <-- copyStateVar.signal,
        ariaText("label") := "Copy the full run id to the clipboard",
        title := "Copy the full run id to the clipboard",
        "Copy ID",
        onMountCallback(ctx => copyButtonEl = Some(ctx.thisNode.ref)),
        onClick --> ((_: dom.MouseEvent) => copyFullId(id)),
      ),
      // Accessible success/failure — polite live region, hidden when idle.
      p(cls := "m6-copy-status", role := "status",
        dataAttr("data-m6-copy-status") := "true",
        child.text <-- copyStateVar.signal.map {
          case "success" => "Run id copied to clipboard"
          case "failure" => "Copy failed — the browser did not allow clipboard access"
          case _ => ""
        },
        hidden <-- copyStateVar.signal.map(_.isEmpty),
      ),
    )

  /** M7-F7: copy the FULL authorized id (opaque relay vocabulary — never a
   *  raw producer id, never the short display form). navigator.clipboard
   *  first; the legacy execCommand textarea fallback covers contexts
   *  WITHOUT navigator.clipboard (non-secure frames, older engines). A
   *  promise rejection (permission/focus) is an honest failure — the
   *  legacy path is NOT retried asynchronously (transient activation is
   *  usually gone). Omit-safe dynamic access: the file's established
   *  `isComposing` pattern — no typed clipboard surface is assumed. */
  private def copyFullId(id: String): Unit =
    // applyDynamic keeps the receiver's `this` binding (a detached method
    // value does not); typed js.Function1 handlers (Scala 3 SAM — no
    // js.Any.fromFunction). A JS-null clipboard throws on member access —
    // caught below and routed to the legacy fallback; undefined takes the
    // explicit branch.
    try
      val clip = dom.window.navigator.asInstanceOf[js.Dynamic]
        .selectDynamic("clipboard")
      if js.isUndefined(clip) || js.isUndefined(clip.selectDynamic("writeText")) then
        setCopyState(legacyCopy(id))
      else
        val fulfilled: js.Function1[js.Any, Unit] = (_: js.Any) => setCopyState(true)
        val rejected: js.Function1[js.Any, Unit] = (_: js.Any) => setCopyState(false)
        val _ = clip
          .applyDynamic("writeText")(id)
          .applyDynamic("then")(fulfilled, rejected)
    catch case _: Throwable => setCopyState(legacyCopy(id))

  /** Legacy fallback: a temporary hidden textarea + execCommand('copy').
   *  Deprecated but the only path without navigator.clipboard; true only
   *  when the browser confirms. Focus returns to the Copy button (the
   *  textarea steals it during select()). */
  private def legacyCopy(text: String): Boolean =
    val ta = dom.document.createElement("textarea").asInstanceOf[dom.html.TextArea]
    try
      ta.value = text
      ta.readOnly = true
      ta.style.position = "fixed"
      ta.style.opacity = "0"
      dom.document.body.appendChild(ta)
      ta.focus()
      ta.select()
      dom.document.execCommand("copy")
    catch case _: Throwable => false
    finally
      if ta.parentNode != null then dom.document.body.removeChild(ta)
      copyButtonEl.foreach(_.focus())

  private def setCopyState(ok: Boolean): Unit =
    if copyStatusTimer != null then
      clearTimeout(copyStatusTimer)
      copyStatusTimer = null
    copyStateVar.set(if ok then "success" else "failure")
    // Transient feedback auto-clears; the target-change handler clears it
    // immediately too (never stale). js.timers interval is MILLISECONDS.
    copyStatusTimer = setTimeout(5000.0)(copyStateVar.set(""))

  private def clearCopyState(): Unit =
    copyStateVar.set("")
    if copyStatusTimer != null then
      clearTimeout(copyStatusTimer)
      copyStatusTimer = null

  // ------------------------------------------------- conversation anchor

  /** "Open conversation ↗" — native anchor (exact label, target/rel,
   *  data-focus="conversation"); the fallback sentence and demo note are
   *  exact reference strings. Hidden / stale-SELECTION / aggregate gating
   *  belongs to the integrator (ForestApp supplies `None` upstream) — the
   *  inspector never fabricates URLs or navigation, and an old activity
   *  badge is NOT a selection problem. The combined signal is `.distinct`,
   *  so unrelated model/WS ticks never rebuild the anchor and cannot
   *  steal keyboard focus. No selection renders nothing. */
  private def conversationAction(
      view: Signal[(Model.State, M4Pure.State, List[M2NodeRecord])],
  ): Div =
    val activeId: Signal[Option[String]] =
      view.map { case (state, multi, _) => activeIdOf(state, multi) }
    div(cls := "m7-conversation-action",
      hidden <-- activeId.map(_.isEmpty),
      children <-- activeId.combineWith(openConversation).distinct.map {
        case (id, oc) => conversationNodes(id, oc)
      },
    )

  private def conversationNodes(
      activeId: Option[String],
      oc: Option[(String, Boolean)],
  ): Seq[ChildNode.Base] =
    if activeId.isEmpty then Nil
    else
      oc match
        case Some((url, demoExample)) =>
          val anchor = a(
            cls := "m7-open-conversation",
            dataAttr("data-action") := "open-conversation",
            dataAttr("data-focus") := "conversation",
            href := url,
            plainAttr("target") := "_blank",
            plainAttr("rel") := "noopener noreferrer",
            "Open conversation ↗",
          )
          if demoExample then Seq(anchor, conversationDemoNote) else Seq(anchor)
        case None => Seq(conversationNote)

  private def conversationNote =
    p(cls := "m7-conversation-note", "Conversation link unavailable.")

  private def conversationDemoNote =
    p(cls := "m7-conversation-note", "Linked demo example")

  private def identityText(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
  ): String =
    if multi.count > 1 then ""
    else
      activeIdOf(state, multi) match
        case None => ""
        case Some(id) =>
          val row = rowsList.find(_.id == id)
          val parts = scala.collection.mutable.ListBuffer.empty[String]
          // M7-F7: the ONE short opaque display id — the FULL id is never
          // repeated here (the Copy ID button carries it). When the heading
          // ALREADY shows the id — the nameOf fallback embeds the suffix /
          // raw id — the identity line does not DUPLICATE it (title
          // duplication incl. the ID fallback); the Copy ID action remains.
          val base = shortIdBase(id)
          val heading = headingText(state, multi, rowsList)
          if !heading.contains(base) then parts += shortIdOf(id)
          // A cluster is not an individual: id only — conversation/claim
          // segments describe individual runs, never folded clusters.
          if row.exists(_.aggregateRuns.isDefined) then parts.mkString(" · ")
          else
            // The canonical id is shown ONCE: a conversation identical to
            // the id, its bare suffix or the short display form is the
            // SAME identifier and never repeated; a genuinely different id
            // keeps its own segment.
            row.flatMap(_.conversation).foreach { c =>
              if c != id && c != base && c != shortIdOf(id) then
                parts += s"conversation $c"
            }
            // Claim/owner: real observations only. A child RUN never claims
            // (telemetry-only), so its structurally absent claim is neither
            // invented nor reported as an observation; canvases keep the
            // honest "no claim observation" wording when unclaimed. The
            // owner format is FROZEN — the REAL e2e proof requires
            // `.m6-identity` to contain EXACTLY "owned by <o> (revision
            // <n>)" (real-proofs.mjs); owner ACTIONS (claim/release/
            // refresh) are F3/F4 surfaces — the inspector exposes none.
            // M7-F18: long-owner wrap is CSS-only (.m6-identity
            // min-width/overflow-wrap) — this text shape stays frozen.
            row.flatMap(_.claim) match
              case Some(badge) =>
                val owner = badge.owner.fold("free")(o => s"owned by $o")
                parts += s"$owner (revision ${badge.claimRev})"
              case None if row.exists(_.topLevelCanvas.contains(true)) =>
                parts += "no claim observation"
              case None => ()
            parts.mkString(" · ")

  private def timingNodes(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
  ): Seq[ChildNode.Base] =
    val row = currentRow(state, multi, rowsList)
    val info = row.flatMap(_.info)
    // Clusters carry no individual run timing: no .m6-timing-value rows.
    if row.isEmpty || row.exists(_.aggregateRuns.isDefined) then Nil
    else
      timingRow("Last reported activity",
        activityLabel(info.flatMap(i => i.activity))) ++
      timingRow("First reported",
        row.filterNot(r => M6Time.isMissingInstant(r.born))
          .map(r => M6Time.dayTimeWire(r.born)).getOrElse("Unavailable")) ++
      // "Run time" (the graph's vocabulary): core `runSeconds` is the SUM of
      // measured ACTIVE intervals (the canvas run-time total), NOT a legacy
      // wall-span progress-minus-birth; no progress clock rides the wire, so
      // the wall span is never invented here. Missing stays truthful.
      timingRow("Run time", info.flatMap(i => fmtRunSecondsOpt(i.runSeconds)).getOrElse("Unavailable"))

  private def currentRow(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
  ): Option[M2NodeRecord] =
    activeIdOf(state, multi).flatMap(id => rowsList.find(_.id == id))

  private def timingRow(label: String, value: String): Seq[ChildNode.Base] =
    Seq(dt(cls := "m6-timing-label", label), dd(cls := "m6-timing-value", value))

  private def childCountLabel(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
  ): String =
    val n = directChildren(state, multi, rowsList).length
    s"Direct child runs ($n)"

  private def directChildren(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
  ): List[M2NodeRecord] =
    if multi.count > 1 then Nil
    else
      currentRow(state, multi, rowsList) match
        case None => Nil
        case Some(row) => rowsList.filter(_.parent.contains(row.id))

  private def childListNodes(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
      view: Signal[(Model.State, M4Pure.State, List[M2NodeRecord])],
  ): Seq[ChildNode.Base] =
    val children = directChildren(state, multi, rowsList)
    val ids = children.map(_.id).toSet
    // Prune removed children from the cache (same discipline as the band
    // list row cache): retained ids keep their element identity (focus).
    childCache.keysIterator.filterNot(ids.contains).toList.foreach(childCache.remove)
    // Original focus discipline: a focused child button that leaves the view
    // falls back to the run heading on the next tick.
    val activeKey = activeKeyOf(dom.document.activeElement)
    if activeKey.startsWith("child:") then
      val cid = activeKey.drop("child:".length)
      if !ids.contains(cid) then
        setTimeout(0.0)(summaryHeadingEl.foreach(_.focus()))
    children.map(childItem(view, _))

  private def childItem(
      view: Signal[(Model.State, M4Pure.State, List[M2NodeRecord])],
      childRow: M2NodeRecord,
  ): ChildNode.Base =
    // ONE live title signal shared by the tooltip AND the visible label: the
    // cached button never keeps a stale captured childTitle on update.
    val titleSig = view.map { case (_, _, rowsList) =>
      rowsList.find(_.id == childRow.id).map(childTitleOf).getOrElse("Unavailable")
    }
    childCache.getOrElseUpdate(childRow.id,
      li(cls := "m6-child",
        button(
          cls := "m6-child-run",
          dataAttr("data-focus") := s"child:${childRow.id}",
          title <-- titleSig,
          // LIVE binding: the cached button re-reads the CURRENT window rows
          // on every emission (a state patch reaches the label in place).
          // NOTE: the parameter is `childRow`, NEVER `child` — `child` is the
          // Laminar child-text receiver used below.
          child.text <-- titleSig,
          onClick --> ((_: dom.MouseEvent) => onSelectChild(childRow.id)),
        ),
        small(cls := "m6-child-total",
          child.text <-- view.map { case (_, _, rowsList) =>
            branchTotalsLabel(rowsList, childRow.id)
          }),
      ))

  private def childTitleOf(child: M2NodeRecord): String =
    // Absent heading falls back to the ORIGINAL name vocabulary
    // ("<Type> · id suffix"), never a bare UUID-like id.
    val title = child.assignment.filter(_.trim.nonEmpty)
      .getOrElse(M6GraphScene.nameOf(child.id))
    val state = child.info.map(_.state).filter(_.trim.nonEmpty).orElse(
      Option(child.state).filter(_.trim.nonEmpty)).getOrElse("")
    if state.isEmpty then boundedText(title)
    else s"${boundedText(title)} · ${M6GraphScene.outcomeLabel(state)}"

  private def branchTotalsLabel(rowsList: List[M2NodeRecord], rootId: String): String =
    branchTotals(rowsList, rootId) match
      case (None, None) => "Branch input / output tokens: Unavailable"
      case (inp, out) =>
        val (withValues, total) = branchMeasured(rowsList, rootId)
        val suffix = if withValues < total then " measured" else ""
        s"Branch input / output tokens: ${inp.map(fmtCount).getOrElse("Unavailable")} / " +
          s"${out.map(fmtCount).getOrElse("Unavailable")}$suffix"

  private def branchMeasured(rowsList: List[M2NodeRecord], rootId: String): (Int, Int) =
    val subtree = subtreeIds(rowsList, rootId)
    val withValues = rowsList.count(r => subtree.contains(r.id) &&
      (r.info.exists(i => i.input.isDefined || i.output.isDefined)))
    (withValues, subtree.count(rowsList.contains))

  private def subtreeIds(rowsList: List[M2NodeRecord], rootId: String): Set[String] =
    val byParent = rowsList.groupBy(_.parent)
    val seen = scala.collection.mutable.Set.empty[String]
    val stack = scala.collection.mutable.Stack(rootId)
    while stack.nonEmpty do
      val id = stack.pop()
      if !seen.contains(id) then
        seen += id
        byParent.getOrElse(Some(id), Nil).foreach(c => stack.push(c.id))
    seen.toSet

  private def branchTotals(
      rowsList: List[M2NodeRecord],
      rootId: String,
  ): (Option[Double], Option[Double]) =
    val subtree = subtreeIds(rowsList, rootId)
    var input: Option[Double] = None
    var output: Option[Double] = None
    rowsList.foreach { r =>
      if subtree.contains(r.id) then
        r.info.foreach { i =>
          i.input.foreach(v => input = Some(input.getOrElse(0.0) + v))
          i.output.foreach(v => output = Some(output.getOrElse(0.0) + v))
        }
    }
    (input, output)

  private def tokenNodes(
      state: Model.State,
      multi: M4Pure.State,
      rowsList: List[M2NodeRecord],
  ): Seq[ChildNode.Base] =
    val row = currentRow(state, multi, rowsList)
    if row.isEmpty then Nil
    else
      val info = row.flatMap(_.info)
      val direct = info match
        case Some(i) =>
          s"${i.input.map(fmtCount).getOrElse("Unavailable")} / ${i.output.map(fmtCount).getOrElse("Unavailable")}"
        case None => "Unavailable / Unavailable"
      Seq(
        dt(cls := "m6-timing-label", "Direct input (including cache) / output tokens"),
        dd(cls := "m6-timing-value", direct),
        dt(cls := "m6-timing-label", "Branch input / output tokens"),
        dd(cls := "m6-timing-value", branchTotalsLabel(rowsList, row.get.id)),
      )

  // ------------------------------------------------------------------ history pane

  /** The interactive event-history pane: heading, search + type filter,
   *  count, notices, keyed compact rows with day separators, expandable
   *  recorded details, the guarded explain seam and the existing paging. */
  def history(
      model: Signal[Model.State],
      paging: Seq[ChildNode.Base],
      caps: Signal[Option[M4Capabilities]],
  ): Div =
    val view: Signal[HistoryView] =
      model.combineWith(queryVar.signal).combineWith(filterVar.signal)
        .map { case (state, query, filter) => HistoryView.of(state, query, filter) }

    val kindsSignal: Signal[List[String]] = view.map(_.kinds)
    val effectiveFilter: Signal[String] = view.map(_.effectiveFilter)

    // M7-F6: the pinned compact identity pieces — REAL heading/short-ID/
    // state/owner WHERE KNOWN (see pinnedIdentityNodes); hidden when
    // nothing is selected or the id is hidden.
    val pinnedSignal: Signal[Seq[ChildNode.Base]] =
      model.combineWith(view).map { case (state, v) => pinnedIdentityNodes(state, v) }

    div(
      cls := "m6-history",
      dataAttr("data-m6-history") := "true",
      // M7-F6: the PINNED compact identity — sticks to the top of the
      // inspector scroll port whenever the history pane is in view,
      // INCLUDING immediately after the summary's History jump (the bar is
      // the first child of `.m6-history`, whose box spans the whole pane;
      // the jump target carries `scroll-margin-top` so the heading never
      // hides beneath it). Hidden ids expose no owner/id (F6/F7 seam).
      div(cls := "m6-history-identity",
        dataAttr("data-m6-history-identity") := "true",
        hidden <-- view.map(v => v.nodeId.isEmpty || v.nodeId.exists(isHidden)),
        children <-- pinnedSignal,
      ),
      onKeyDown --> ((e: dom.KeyboardEvent) => onHistoryKeyDown(e)),
      div(cls := "m6-history-title",
        h3(
          cls := "m6-history-heading",
          tabIndex := -1,
          dataAttr("data-focus") := "history-heading",
          "Event history",
          onMountCallback(ctx => historyHeadingEl = Some(ctx.thisNode.ref)),
        ),
        button(
          cls := "m6-history-guide",
          dataAttr("data-action") := "history-guide",
          ariaText("label") := "Log guide",
          ariaText("expanded") <-- guideOpen.signal.map(if _ then "true" else "false"),
          ariaText("controls") := "m6-history-guide-panel",
          title := "What this log shows and how to read it",
          "Log guide",
          onClick --> ((_: dom.MouseEvent) => guideOpen.update(!_)),
        ),
      ),
      div(cls := "m6-history-guide-panel", hidden <-- guideOpen.signal.map(!_),
        p(cls := "m6-history-guide-text",
          "Times use the local 24-hour clock. The log shows the selected run's " +
            "most recent events, newest first; the total counts every event " +
            "the server relayed for this run, including filtered-out ones."),
        p(cls := "m6-history-guide-text",
          "Press / in the log to find an event by text or time; Escape clears " +
            "the search. Open a row's recorded details for its bounded fields; " +
            "Warnings & failures covers tool errors and failed runs."),
      ),
      div(cls := "m6-history-tools",
        input(
          cls := "m6-history-search",
          `type` := "search",
          placeholder := "Find an event",
          ariaText("label") := "Find an event by text or time",
          ariaText("keyshortcuts") := "/",
          title := "Find an event by text or time (keyboard: /)",
          maxLength := 200,
          value <-- queryVar.signal,
          onInput.mapToValue --> ((text: String) => queryVar.set(text)),
          onKeyDown.filter(_.key == "Escape") --> ((_: dom.KeyboardEvent) =>
            if queryVar.now().nonEmpty then queryVar.set("")),
          onMountCallback(ctx => searchInputEl = Some(ctx.thisNode.ref)),
        ),
        select(
          cls := "m6-history-filter",
          ariaText("label") := "Filter event history",
          title := "Filter the event log",
          children <-- kindsSignal.map(kinds =>
            (option(value := "all", "All events") +:
              option(value := "issues", "Warnings & failures") +:
              kinds.map(k => option(value := k, k))).toSeq),
          // Declared AFTER the options so the first pass binds against a
          // populated select; later changes re-bind in place.
          value <-- effectiveFilter,
          onChange.mapToValue --> ((value: String) => filterVar.set(value)),
        ),
      ),
      p(cls := "m6-history-count", role := "status",
        child.text <-- view.map(_.countText),
        hidden <-- view.map(_.countText.isEmpty),
      ),
      div(cls := "m6-history-notice", role := "status",
        child.text <-- view.map(_.noticeText),
        hidden <-- view.map(_.noticeText.isEmpty),
      ),
      ul(cls := "m6-history-list",
        children <-- view.map(v => historyListNodes(v, caps)),
      ),
      paging,
    )

  private def onHistoryKeyDown(e: dom.KeyboardEvent): Unit =
    // scalajs-dom 2.8 exposes `isComposing` ONLY on InputEvent — read it
    // dynamically (omit-safe: absent/undefined counts as not composing).
    val ed = e.asInstanceOf[js.Dynamic]
    val composing = !js.isUndefined(ed.isComposing) &&
      ed.isComposing.asInstanceOf[Boolean]
    if !composing && !e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey then
      val inField =
        val td = e.target.asInstanceOf[js.Dynamic]
        val tagName = td.tagName
        !js.isUndefined(tagName) &&
          Set("INPUT", "SELECT", "TEXTAREA").contains(tagName.toString.toUpperCase)
      if e.key == "/" && !inField then
        e.preventDefault()
        searchInputEl.foreach(_.focus())

  /** M7-F6: the pinned compact identity — REAL heading, short ID, state and
   *  owner WHERE KNOWN from the model's own node records (the history pane
   *  has no M2 window rows; an unknown piece is OMITTED, never invented).
   *  Duplication discipline: the short ID is suppressed when the heading
   *  already shows it (the nameOf fallback embeds the suffix/raw id); the
   *  owner segment appears only for an observed claim owner. A hidden id
   *  renders nothing — no owner or id leak. */
  private def pinnedIdentityNodes(
      state: Model.State,
      v: HistoryView,
  ): Seq[ChildNode.Base] =
    v.nodeId.filterNot(id => isHidden(id)) match
      case None => Nil
      case Some(id) =>
        val base = shortIdBase(id)
        val rec = state.nodes.get(id)
        val heading = rec
          .flatMap(r => r.assignment.filter(_.trim.nonEmpty))
          .map(boundedText(_, 64))
        val segments = scala.collection.mutable.ListBuffer.empty[String]
        rec.foreach { r =>
          pinnedStateLabel(r.state).foreach(segments += _)
          r.claim.flatMap(_.owner).foreach(o => segments += s"owned by $o")
        }
        Seq(
          Seq(span(cls := "m6-history-identity-label", "Inspecting")),
          heading.toSeq.map(h => span(cls := "m6-history-identity-heading", h)),
          if heading.exists(_.contains(base)) then Nil
          else Seq(span(cls := "m6-history-identity-id", shortIdOf(id))),
          if segments.isEmpty then Nil
          else Seq(span(cls := "m6-history-identity-note", segments.mkString(" · "))),
        ).flatten

  /** M7-F6: recordless state label for the pinned bar — the M6GraphScene
   *  status vocabulary WITHOUT an M2 record (info.state is unavailable in
   *  the history pane): the detailed outcomeLabel wins, settled -> Finished
   *  / failed -> Failed; an ambiguous (growing/unknown) state stays
   *  "Not reported" and is OMITTED ("where known") — never invented. */
  private def pinnedStateLabel(state: String): Option[String] =
    val s = state.trim.toLowerCase
    val label = M6GraphScene.outcomeLabel(s)
    if label != "Not reported" then Some(label)
    else s match
      case "settled" => Some("Finished")
      case "failed" => Some("Failed")
      case _ => None

  private def historyListNodes(
      v: HistoryView,
      caps: Signal[Option[M4Capabilities]],
  ): Seq[ChildNode.Base] =
    // Cache scope: one selected node's page at a time (the model purges the
    // previous node's rows on selection; the cache follows the same bound).
    if historyNode != v.nodeId then
      rowCache.clear()
      historyNode = v.nodeId
    val visibleKeys = v.matches.map(m => rowKey(v.nodeId.getOrElse(""), m.row)).toSet
    // Original focus discipline: a focused row/explain button that the search
    // or filter just removed falls back to the history heading.
    val activeKey = activeKeyOf(dom.document.activeElement)
    if activeKey.startsWith("row:") || activeKey.startsWith("explain:") then
      val key = activeKey.substring(activeKey.indexOf(':') + 1)
      if !visibleKeys.contains(key) then
        setTimeout(0.0)(historyHeadingEl.foreach(_.focus()))
    val out = scala.collection.mutable.ListBuffer.empty[ChildNode.Base]
    var lastDay = ""
    v.matches.foreach { m =>
      val key = rowKey(v.nodeId.getOrElse(""), m.row)
      val day = dayKey(m.row.t)
      if day != lastDay then
        out += li(cls := "m6-history-day", dayLabel(m.row.t))
        lastDay = day
      out += historyRowElement(key, m, v.conversationId, caps)
    }
    out.toList

  private def historyRowElement(
      key: String,
      m: HistoryMatch,
      conversationId: Option[String],
      caps: Signal[Option[M4Capabilities]],
  ): ChildNode.Base =
    rowCache.getOrElseUpdate(key, {
      val pairs = detailPairs(parseHistoryData(m.row.data))
      li(
        cls := "history-row" + (if m.issue then " history-row-error" else ""),
        dataAttr("data-history-row") := m.row.kind,
        dataAttr("data-focus") := s"row:$key",
        tabIndex := -1,
        span(cls := "history-row-time", title := fullTime(m.row.t), formatClock(m.row.t)),
        span(cls := "history-row-kind", m.row.kind),
        strong(cls := "history-row-title", title := m.description,
          boundedText(m.description, 200)),
        // Expandable SAFE details ONLY when bounded scalar pairs exist.
        Option.when(pairs.nonEmpty)(
          detailsTag(cls := "history-details",
            summaryTag(cls := "history-details-summary",
              // M7-F14: DISTINCT accessible name per row — the event ACTION
              // (bounded description) + the event TIME (the row's exact
              // local clock): rows of the same kind are no longer
              // indistinguishable to assistive tech. Attribute-only — the
              // visible text and row textContent stay EXACT (frozen
              // history readers).
              title := s"Show the recorded details at ${formatClock(m.row.t)}",
              ariaText("label") :=
                s"Recorded details for ${boundedText(m.description, 120)} at ${formatClock(m.row.t)}",
              "Details"),
            div(cls := "history-details-body",
              pairs.map { case (k, v) =>
                div(cls := "history-details-pair",
                  span(cls := "history-details-key", k),
                  span(cls := "history-details-value", v))
              }))),
        // The explain seam is ABSENT from the DOM (not hidden) unless the
        // row is approved, the selection resolved to a canonical
        // conversation AND explainEnabled is announced — reactive, so a
        // late capability announcement adds it without rebuilding rows.
        explainSlot(key, m, conversationId, caps),
      )
    })

  private def explainSlot(
      key: String,
      m: HistoryMatch,
      conversationId: Option[String],
      caps: Signal[Option[M4Capabilities]],
  ): Span =
    span(cls := "history-explain-slot",
      children <-- caps.map { c =>
        (m.eventSeq, conversationId) match
          case (Some(seq), Some(cid)) if c.exists(_.explainEnabled) =>
            Seq(explainButton(key, m, cid, seq))
          case _ => Nil
      },
    )

  private def explainButton(
      key: String,
      m: HistoryMatch,
      conversationId: String,
      seq: String,
  ): Button =
    button(
      cls := "history-explain",
      dataAttr("data-action") := "explain",
      dataAttr("data-event-seq") := seq,
      dataAttr("data-conversation-id") := conversationId,
      dataAttr("data-focus") := s"explain:$key",
      ariaText("label") := s"Explain this ${m.row.kind}",
      title := "Request a bounded failure explanation",
      "Explain",
      // Guarded action: the pinned canonical conversation + the opaque
      // relayed eventSeq, exactly as captured; never automatic.
      onClick --> ((_: dom.MouseEvent) => onExplain(conversationId, m.nodeId, seq)),
    )

  // ------------------------------------------------------------------ history view model

  private def rowKey(nodeId: String, row: HistoryRow): String =
    val seq = ujsonStr(parseHistoryData(row.data), "eventSeq")
    seq.fold(s"$nodeId|${row.t}|${row.kind}|${row.data.hashCode}")(s => s"$nodeId|$s")

  private def activeKeyOf(el: dom.Element): String =
    Option(el.getAttribute("data-focus")).getOrElse("")

  // ------------------------------------------------------------------ jump

  private def jumpToHistory(): Unit =
    // scalajs-dom querySelector returns `Element` (NULL when absent, never
    // UndefOr) — Option(null) is None, so the walk is absent-safe.
    val found = Option(dom.document
      .querySelector("[data-m6-history=\"true\"] .m6-history-heading"))
    found.foreach { el =>
      // scalajs-dom 2.8 places HTMLElement in `org.scalajs.dom` (the `html`
      // package holds element TYPE ALIASES only) — no dom.html.HTMLElement.
      val target = el.asInstanceOf[dom.HTMLElement]
      target.scrollIntoView()
      val opts = new dom.FocusOptions {}
      opts.preventScroll = true
      target.focus(opts)
    }

end M6Inspector

object M6Inspector:

  // ------------------------------------------------------------------ bounded pure helpers

  /** Defense in depth: collapse control chars, cap length (wire fields are
   *  already bounded; this never truncates a meaningful label silently —
   *  the cap is generous and the ellipsis is explicit). The cut is
   *  UTF-16-safe: [[takeSafe]] never splits a surrogate pair. */
  def boundedText(s: String, cap: Int = 64): String =
    val cleaned = s.filterNot(c => c < ' ' || c == '\u007f')
    if cleaned.length <= cap then cleaned else takeSafe(cleaned, cap) + "…"

  /** UTF-16-SAFE take: never cut between the halves of a surrogate pair —
   *  if the last kept unit is a HIGH surrogate, back off one unit (an
   *  unpaired surrogate would render as replacement garbage). */
  private def takeSafe(s: String, cap: Int): String =
    if cap <= 0 then ""
    else if s.length <= cap then s
    else if java.lang.Character.isHighSurrogate(s.charAt(cap - 1)) then s.take(cap - 1)
    else s.take(cap)

  def boundedTextOpt(s: String): Option[String] =
    val c = boundedText(s)
    if c.trim.isEmpty then None else Some(c)

  /** M7-F7: the pre-truncation base of the short display id — the id suffix
   *  after the LAST colon (the M6GraphScene.nameOf suffix vocabulary), or
   *  the raw id for colon-less ids (C-REAL-6 honesty: no invented type
   *  label). */
  def shortIdBase(id: String): String =
    val i = id.lastIndexOf(':')
    if i >= 0 then id.substring(i + 1) else id

  /** M7-F7: the ONE SHORT opaque display id. Colon-bearing ids reuse the
   *  nameOf suffix vocabulary (<= 12 chars, surrogate-safe); colon-less ids
   *  keep the honest raw id bounded the same way. Truncation is EXPLICIT
   *  (ellipsis, via boundedText). This display form is never the copy
   *  payload — the Copy ID button copies the FULL authorized id (opaque
   *  relay vocabulary; never a raw producer id). */
  def shortIdOf(id: String): String =
    val base = shortIdBase(id)
    if base.length <= 12 then base else boundedText(base, 12)

  def fmtAmount(o: Option[Double]): String = o match
    case Some(v) if v.isFinite && v >= 0.0 => f"$v%.2f"
    case _ => "—"

  def fmtRunSeconds(o: Option[Double]): String =
    o match
      case Some(v) if v.isFinite && v >= 0.0 => fmtRunSecondsValue(v)
      case _ => "—"

  def fmtRunSecondsOpt(o: Option[Double]): Option[String] =
    o match
      case Some(v) if v.isFinite && v >= 0.0 => Some(fmtRunSecondsValue(v))
      case _ => None

  private def fmtRunSecondsValue(v: Double): String = M6Time.durationHuman(v)

  /** Token counts with thousand separators (the original `toLocaleString`
   *  convention); non-integral values keep two decimals. */
  def fmtCount(v: Double): String =
    if !v.isFinite then "Unavailable"
    else
      val rounded = math.round(v)
      if (v - rounded).abs < 1e-9 then groupDigits(rounded.toLong)
      else f"$v%.2f"

  private def groupDigits(n: Long): String =
    val s = n.toString
    val sb = new StringBuilder
    val negative = s.startsWith("-")
    val digits = if negative then s.substring(1) else s
    digits.foreach { c =>
      if sb.length % 3 == 0 && sb.nonEmpty then sb.append(',')
      sb.append(c)
    }
    if negative then s"-${sb}" else sb.toString

  // ------------------------------------------------------------------ time formatting

  // ---- Timestamps: WIRE instants (`born`, `HistoryRow.t`) are epoch
  // MILLISECONDS (the storage unit); the ONE wire→instant conversion lives
  // in [[M6Time]], the documented presentation boundary. Producer-seconds
  // instants (`waitUntil`, `reset_at`) go through [[M6Time.dayTimeProducer]].
  // Call sites never multiply by 1000 again.

  /** Local 24-hour clock with milliseconds (the original history clock). */
  def formatClock(t: Double): String = M6Time.clock(t)

  def fullTime(t: Double): String = M6Time.full(t)

  /** Stable local-calendar-day key for a WIRE instant (grouping headers). */
  def dayKey(t: Double): String = M6Time.dayKey(t)

  /** "Dec 4, 2026, GMT+1" (the original day separator, compact). */
  def dayLabel(t: Double): String = M6Time.dayLabel(t)

  // ------------------------------------------------------------------ safe event data

  def parseHistoryData(data: String): Option[ujson.Obj] =
    Try(ujson.read(data)) match
      case Success(obj: ujson.Obj) => Some(obj)
      case _ => None

  private def ujsonStr(obj: Option[ujson.Obj], key: String): Option[String] =
    obj.flatMap(o => o.value.get(key)) match
      case Some(ujson.Str(s)) => Some(s)
      case _ => None

  private def ujsonNum(obj: Option[ujson.Obj], key: String): Option[Double] =
    obj.flatMap(o => o.value.get(key)) match
      case Some(ujson.Num(v)) if v.isFinite => Some(v)
      case _ => None

  private val ActivityLabels = Map(
    "thinking" -> "Thinking",
    "tool" -> "Using a tool",
    "writing" -> "Writing",
    "reading" -> "Reading",
    "web search" -> "Searching the web",
    "subagent wait" -> "Waiting",
    "waiting" -> "Waiting",
    "idle" -> "Idle",
    "unknown" -> "Unavailable",
  )

  def activityLabel(a: Option[String]): String =
    a.flatMap(ActivityLabels.get).getOrElse("Unavailable")

  private def failureDescription(data: Option[ujson.Obj]): Option[String] =
    ujsonStr(data, "failure_reason").map { reason =>
      ujsonNum(data, "reset_at")
        .map(r => s"$reason Resets at ${M6Time.dayTimeProducer(r)}.")
        .getOrElse(reason)
    }

  /** The ported CLOSED event-description vocabulary of the original
   *  `history-events.js` (safe bounded text; never a raw dump). */
  def eventDescription(kind: String, data: Option[ujson.Obj]): String =
    val title = eventTitle(kind, data)
    ujsonStr(data, "activity_summary")
      .map(as => s"$title · $as")
      .getOrElse(title)

  private def eventTitle(kind: String, data: Option[ujson.Obj]): String =
    val toolLabel = ujsonStr(data, "tool_label")
    if toolLabel.isDefined && kind != "tool error" then
      val name = toolLabel.get
      if kind == "step" && ujsonStr(data, "step").contains("tool result") then
        s"$name result"
      else
        val action = name.toLowerCase match
          case "read" | "read_file" => "Reading"
          case "edit" | "multiedit" => "Editing"
          case "write" | "write_file" => "Writing"
          case _ => ""
        if action.isEmpty then s"Using $name" else s"$action ($name)"
    else
      val state = ujsonStr(data, "state")
      val activity = ujsonStr(data, "activity")
      kind match
        case "step" =>
          ujsonStr(data, "step") match
            case Some("user message") => "User input received"
            case Some("agent response") => "Agent response recorded"
            case Some("tool action") => "Tool action requested"
            case Some("tool result") => "Tool result received"
            case _ => "Step recorded"
        case "coordination" =>
          val operation = ujsonStr(data, "operation")
          val target = ujsonStr(data, "target").getOrElse("the target")
          val phase = ujsonStr(data, "phase").getOrElse("")
          if operation.contains("wait") then
            val label = phase match
              case "completed" => "Wait ended for"
              case "failed" => "Wait failed for"
              case _ => "Waiting for"
            val duration = ujsonNum(data, "timeout_ms")
              .map(ms => s" (up to ${fmtCount(ms / 1000.0)} s)")
              .getOrElse("")
            s"$label $target$duration"
          else
            val label =
              if operation.contains("started") then "Start subagent"
              else "Contact subagent"
            s"$label $target · ${phase.replace('_', ' ')}"
        case "tool error" =>
          val tool = toolLabel.orElse(ujsonStr(data, "tool_name"))
          val label = tool
            .filter(t => t.trim.nonEmpty && t != "Unknown tool")
            .map(t => s"$t failed")
            .getOrElse("Tool reported an error")
          val exit = ujsonNum(data, "exit_code")
            .filter(v => v == math.floor(v))
            .map(v => s"Exit code ${v.toLong}")
          val reason = ujsonStr(data, "tool_reason")
            .filter(r => exit.isEmpty || r != "The command returned a nonzero exit code.")
          val parts = List(label) ++ reason.toList ++ exit.toList
          parts.mkString(" · ")
        case "diagnostic" =>
          failureDescription(data).getOrElse("Failure diagnostic recorded")
        case "outcome" =>
          state match
            case Some("failed") =>
              failureDescription(data)
                .map(fd => s"Run failed · $fd")
                .getOrElse("Run failed")
            case Some("finished") => "Run finished"
            case Some("paused") => "Run paused"
            case Some("waiting") => "Run began waiting for approval"
            case Some("running") => "Run resumed"
            case Some("idle") => "Run became idle"
            case _ => "Run outcome recorded"
        case "turn" =>
          if state.contains("running") then "A turn started or resumed"
          else "Turn recorded"
        case "activity" =>
          if state.contains("waiting") then "Run began waiting for approval"
          else if activity.contains("tool") then "Tool call · name unavailable"
          else activity.flatMap(ActivityLabels.get).getOrElse("Activity updated")
        case "create" => "Run first reported"
        case "usage" =>
          val measures = List(
            ("input", "input tokens total"),
            ("output", "output tokens total"),
            ("used", "context tokens used"),
            ("capacity", "token context window"),
            ("read_seconds", "s reading total"),
            ("tokens_per_second", "tokens/s"),
          ).flatMap { case (key, unit) =>
            ujsonNum(data, key).map(v => s"${fmtCount(v)} $unit")
          }
          if measures.isEmpty then "Usage recorded" else measures.mkString(" · ")
        case "metadata" => "Run details updated"
        case "link" => "Conversation or parent run linked"
        case _ => "Run updated"

  /** Bounded SAFE expandable details: scalar fields only, each value capped,
   *  the opaque relayed `eventSeq` excluded — plain escaped text. */
  def detailPairs(obj: Option[ujson.Obj]): List[(String, String)] =
    obj match
      case None => Nil
      case Some(o) =>
        o.value.toList.take(8).flatMap { case (k, v) =>
          val sv = v match
            case ujson.Str(s) => s
            case n: ujson.Num => n.value.toString
            case b: ujson.Bool => b.value.toString
            case _ => "" // nested/complex values are never dumped
          val cleaned = sv.filterNot(c => c < ' ' || c == '\u007f')
          if k.isEmpty || k == "eventSeq" || cleaned.trim.isEmpty then None
          else Some(k -> (if cleaned.length <= 120 then cleaned
                          else takeSafe(cleaned, 120) + "…"))
        }

  /** Approved diagnostic rows carry the explain seam (wire kind
   *  `tool error`, or `outcome` whose data state is the closed `failed`
   *  label) AND the row data carries the opaque relayed `eventSeq`. */
  def explainSeam(kind: String, data: Option[ujson.Obj]): Option[String] =
    val approved = kind == "tool error" ||
      (kind == "outcome" && ujsonStr(data, "state").contains("failed"))
    if approved then ujsonStr(data, "eventSeq") else None

  def isIssueRow(kind: String, data: Option[ujson.Obj]): Boolean =
    kind == "tool error" ||
      (kind == "outcome" && ujsonStr(data, "state").contains("failed"))

  // ------------------------------------------------------------------ history view model

  /** One rendered history row plus its derived SAFE display data. */
  final case class HistoryMatch(
      row: HistoryRow,
      nodeId: String,
      description: String,
      issue: Boolean,
      eventSeq: Option[String],
      searchText: String,
  )

  /** The derived, immutable history view for one emission. */
  final case class HistoryView(
      nodeId: Option[String],
      conversationId: Option[String],
      rows: List[HistoryRow],
      kinds: List[String],
      effectiveFilter: String,
      query: String,
      matches: List[HistoryMatch],
  ):
    def countText: String =
      if rows.isEmpty || matches.isEmpty then ""
      else if query.trim.nonEmpty || effectiveFilter != "all" then
        s"${matches.length} of ${rows.length} matching events · Newest first"
      else s"${rows.length} events · Newest first"

    def noticeText: String =
      if nodeId.isEmpty then "Select a run to inspect its event history."
      else if rows.isEmpty then "No events have been recorded for this run."
      else if matches.isEmpty then "No events match this view."
      else ""

  object HistoryView:
    def of(state: Model.State, query: String, filter: String): HistoryView =
      val nodeId = state.selection.map(_.nodeId)
      val conversationId = state.selection.flatMap(_.conversationId)
      val rows = nodeId.flatMap(id => state.historyRows.get(id)).getOrElse(Nil)
      val nodeIdStr = nodeId.getOrElse("")
      val enriched = rows.map { row =>
        val data = parseHistoryData(row.data)
        val description = eventDescription(row.kind, data)
        val issue = isIssueRow(row.kind, data)
        val seq = explainSeam(row.kind, data)
        val searchText = (description + " " + row.kind + " " + fullTime(row.t)).toLowerCase
        HistoryMatch(row, nodeIdStr, description, issue, seq, searchText)
      }
      val kinds = rows.map(_.kind).distinct
      val effectiveFilter =
        if filter == "all" || filter == "issues" || kinds.contains(filter) then filter
        else "all"
      val q = query.trim.toLowerCase
      val matches = enriched.filter { m =>
        val filterOk = effectiveFilter match
          case "all" => true
          case "issues" => m.issue
          case kind => m.row.kind == kind
        filterOk && (q.isEmpty || m.searchText.contains(q))
      }
      HistoryView(nodeId, conversationId, rows, kinds, effectiveFilter, query, matches)

  // ------------------------------------------------------------------ scoped CSS

  /** Scoped stylesheet for the M6 inspector/history. Consume ONLY
   *  `--forest-*` tokens (every theme recolors it completely); serve AFTER
   *  the shell stylesheet. Owns `.m6-*` classes plus additive rules for the
   *  frozen `.history-row*` structure and the new `.history-details*`. */
  val css: String =
    """.m6-sr-only {
        position: absolute;
        width: 1px;
        height: 1px;
        margin: -1px;
        padding: 0;
        overflow: hidden;
        clip: rect(0 0 0 0);
        clip-path: inset(50%);
        white-space: nowrap;
        border: 0;
      }

      .m6-inspector-summary {
        display: flex;
        flex-direction: column;
        gap: 8px;
        font-size: 13px;
        /* M7-F8: width-container for the narrow-column date stack (the
           inline size comes from the flex column, never from content). */
        container-type: inline-size;
      }

      .m6-run-header {
        display: flex;
        align-items: baseline;
        justify-content: space-between;
        gap: 8px;
      }

      .m6-run-heading {
        margin: 0;
        font-size: 15px;
        font-weight: 700;
        color: var(--forest-text);
        overflow-wrap: anywhere;
      }

      .m6-history-jump {
        flex: 0 0 auto;
        background: transparent;
        border: 1px solid transparent;
        border-radius: 6px;
        color: var(--forest-accent);
        font: inherit;
        font-size: 12px;
        padding: 4px 10px;
        cursor: pointer;
      }

      .m6-history-jump:hover { background: var(--forest-card); }
      .m6-history-jump:focus-visible {
        outline: 2px solid var(--forest-accent);
        outline-offset: 2px;
      }

      .m6-status-line {
        display: flex;
        flex-direction: row;
        flex-wrap: wrap;
        align-items: center;
        gap: 6px;
      }

      .m6-status-badge {
        align-self: flex-start;
        background: var(--forest-card);
        border: 1px solid var(--forest-edge);
        border-radius: 6px;
        padding: 2px 10px;
        font-size: 12px;
        font-weight: 600;
        color: var(--forest-text);
      }

      .m6-status-badge[data-state="failed"] {
        border-color: var(--forest-warn);
        color: var(--forest-warn);
      }

      .m6-status-badge[data-state="running"],
      .m6-status-badge[data-state="waiting"] { border-color: var(--forest-accent); }

      .m6-status-note,
      .m6-muted,
      .m6-multi-note {
        margin: 0;
        font-size: 12px;
        color: var(--forest-muted);
      }

      .m6-identity {
        font-size: 12px;
        color: var(--forest-muted);
        /* M7-F18: long owner names wrap; min-width: 0 lets the flex item
           shrink inside .m6-status-line instead of overflowing. TEXT shape
           stays frozen (real-proofs owner substring). */
        min-width: 0;
        overflow-wrap: anywhere;
      }

      .m6-run-timing,
      .m6-tokens {
        display: grid;
        grid-template-columns: auto 1fr;
        gap: 2px 12px;
        margin: 0;
        padding: 8px;
        background: var(--forest-card);
        border: 1px solid var(--forest-edge);
        border-radius: 8px;
        font-size: 12px;
      }

      .m6-timing-label { color: var(--forest-muted); }
      .m6-timing-value {
        color: var(--forest-text);
        /* M7-F8: date values wrap at SPACES only — never mid-word (every
           timing value is a bounded short-word string). */
        overflow-wrap: normal;
        font-variant-numeric: tabular-nums;
      }

      /* M7-F8: TRIM the UA `dd` inline-start indent (40px) on the stacked
         label/value rows. */
      .m6-run-timing dt, .m6-run-timing dd,
      .m6-tokens dt, .m6-tokens dd { margin: 0; }

      .m6-disclosure {
        border: 1px solid var(--forest-edge);
        border-radius: 8px;
        background: var(--forest-card);
        padding: 6px 10px;
      }

      .m6-disclosure-summary {
        cursor: pointer;
        font-size: 13px;
        font-weight: 600;
        color: var(--forest-accent);
      }

      .m6-disclosure-summary:focus-visible {
        outline: 2px solid var(--forest-accent);
        outline-offset: 2px;
      }

      .m6-child-runs,
      .m6-history-list {
        list-style: none;
        margin: 0;
        padding: 0;
        display: flex;
        flex-direction: column;
        gap: 4px;
      }

      .m6-child-runs { padding-top: 6px; }

      .m6-child { display: flex; flex-direction: column; gap: 2px; }

      .m6-child-run {
        background: var(--forest-panel);
        color: var(--forest-text);
        border: 1px solid var(--forest-edge);
        border-radius: 6px;
        padding: 6px 10px;
        font: inherit;
        font-size: 12px;
        text-align: left;
        cursor: pointer;
        overflow-wrap: anywhere;
      }

      .m6-child-run:hover { border-color: var(--forest-accent); }
      .m6-child-run:focus-visible {
        outline: 2px solid var(--forest-accent);
        outline-offset: 2px;
      }

      .m6-child-total { font-size: 11px; color: var(--forest-muted); }

      /* The single usage disclosure hosts the frozen run-info rows and the
         token totals: no duplicated bordered panel inside it. */
      .m6-disclosure .run-info {
        border-top: none;
        margin-top: 4px;
        padding-top: 0;
      }

      .m6-disclosure .m6-tokens { margin-top: 6px; }

      /* ---- event history ---- */

      .m6-history {
        display: flex;
        flex-direction: column;
        gap: 8px;
      }

      .m6-history-title {
        display: flex;
        align-items: center;
        justify-content: space-between;
        gap: 8px;
      }

      .m6-history-heading {
        margin: 0;
        font-size: 14px;
        font-weight: 700;
        color: var(--forest-text);
        /* M7-F6: the History-jump target clears the pinned identity bar. */
        scroll-margin-top: 32px;
      }

      .m6-history-heading:focus-visible {
        outline: 2px solid var(--forest-accent);
        outline-offset: 2px;
      }

      .m6-history-tools {
        display: flex;
        /* ONE row: find + filter side by side at every width (the
           coordinator's compressed-log requirement). */
        flex-wrap: nowrap;
        gap: 6px;
        align-items: center;
      }

      .m6-history-search {
        flex: 1 1 auto;
        min-width: 0;
        min-height: 32px;
        background: var(--forest-panel);
        color: var(--forest-text);
        border: 1px solid var(--forest-edge);
        border-radius: 6px;
        padding: 6px 10px;
        font: inherit;
        font-size: 12px;
      }

      .m6-history-search::placeholder { color: var(--forest-muted); }
      .m6-history-search:focus-visible {
        outline: 2px solid var(--forest-accent);
        outline-offset: 1px;
      }

      .m6-history-filter {
        flex: 0 0 auto;
        max-width: 168px;
        min-height: 32px;
        background: var(--forest-panel);
        color: var(--forest-text);
        border: 1px solid var(--forest-edge);
        border-radius: 6px;
        padding: 6px 10px;
        font: inherit;
        font-size: 12px;
      }

      .m6-history-filter:focus-visible {
        outline: 2px solid var(--forest-accent);
        outline-offset: 1px;
      }

      .m6-history-guide {
        flex: 0 0 auto;
        background: transparent;
        border: 1px solid transparent;
        border-radius: 6px;
        color: var(--forest-accent);
        font: inherit;
        font-size: 12px;
        padding: 4px 10px;
        cursor: pointer;
      }

      .m6-history-guide:hover { background: var(--forest-card); }
      .m6-history-guide:focus-visible {
        outline: 2px solid var(--forest-accent);
        outline-offset: 2px;
      }

      .m6-history-guide-panel {
        font-size: 12px;
        color: var(--forest-muted);
        background: var(--forest-card);
        border: 1px solid var(--forest-edge);
        border-radius: 6px;
        padding: 6px 10px;
      }

      .m6-history-guide-text { margin: 0 0 4px; }
      .m6-history-guide-text:last-child { margin-bottom: 0; }

      .m6-history-count {
        margin: 0;
        font-size: 12px;
        color: var(--forest-muted);
      }

      .m6-history-notice {
        font-size: 12px;
        color: var(--forest-warn);
      }

      .m6-history-day {
        list-style: none;
        font-size: 11px;
        font-weight: 600;
        color: var(--forest-muted);
        border-top: 1px solid var(--forest-edge);
        /* M7-F8: day labels wrap at spaces, never mid-word; TRIMMED
           margins (4px -> 2px). */
        overflow-wrap: normal;
        padding-top: 2px;
        margin-top: 2px;
      }

      /* The frozen `.history-row` structure keeps the shell's base rules;
         these are ADDITIVE (title emphasis, issue tone, expandable
         details, explain seam placement). */
      .m6-history .history-row {
        border-left: 2px solid var(--forest-edge);
      }

      .m6-history .history-row-error {
        border-left-color: var(--forest-warn);
      }

      .m6-history .history-row-error .history-row-title {
        color: var(--forest-warn);
      }

      .history-row-title {
        flex: 1 1 120px;
        min-width: 0;
        /* COMPACT single-line semantic row: time · kind · description
           ellipsis on one line (the original log's density). */
        white-space: nowrap;
        overflow: hidden;
        text-overflow: ellipsis;
        color: var(--forest-text);
        font-weight: 600;
      }

      .history-explain-slot { display: contents; }

      .history-details {
        flex: 0 0 auto;
        margin-top: 0;
      }

      .history-details-summary {
        cursor: pointer;
        font-size: 11px;
        color: var(--forest-muted);
      }

      .history-details-summary:focus-visible {
        outline: 2px solid var(--forest-accent);
        outline-offset: 2px;
      }

      .history-details-body {
        display: flex;
        flex-direction: column;
        gap: 2px;
        padding: 4px 0 2px 8px;
      }

      .history-details-pair {
        display: flex;
        gap: 6px;
        font-size: 11px;
        overflow-wrap: anywhere;
      }

      .history-details-key { color: var(--forest-accent); flex: 0 0 auto; }
      .history-details-value { color: var(--forest-muted); }

      @media (max-width: 640px) {
        .m6-history-tools { flex-basis: 100%; }
        .m6-run-timing,
        .m6-tokens {
          grid-template-columns: 1fr;
          gap: 1px;          /* M7-F8 trim (was 2px 12px) */
          padding: 6px 8px;  /* M7-F8 trim (was 8px) */
        }
      }

      /* ---- M7-F6: pinned compact identity (sticky within the history
         pane; the scroll port is the shell's .m6-inspector-col) ---- */
      .m6-history-identity {
        position: sticky;
        top: 0;
        z-index: 2;
        display: flex;
        flex-wrap: wrap;
        align-items: baseline;
        gap: 4px 6px;
        background: var(--forest-panel);
        border-bottom: 1px solid var(--forest-edge);
        padding: 4px 2px;
        font-size: 12px;
      }

      .m6-history-identity-label { color: var(--forest-muted); }

      .m6-history-identity-heading {
        color: var(--forest-text);
        font-weight: 600;
      }

      .m6-history-identity-id {
        color: var(--forest-text);
        font-family: ui-monospace, monospace;
        overflow-wrap: anywhere; /* bounded short token */
      }

      .m6-history-identity-note {
        color: var(--forest-muted);
        overflow-wrap: anywhere;
      }

      /* ---- M7-F7: Copy ID affordance + accessible feedback ---- */
      .m6-copy-id {
        flex: 0 0 auto;
        background: transparent;
        border: 1px solid transparent;
        border-radius: 6px;
        color: var(--forest-accent);
        font: inherit;
        font-size: 12px;
        padding: 4px 10px;
        cursor: pointer;
      }

      .m6-copy-id:hover { background: var(--forest-card); }
      .m6-copy-id:focus-visible {
        outline: 2px solid var(--forest-accent);
        outline-offset: 2px;
      }

      .m6-copy-status {
        margin: 0;
        font-size: 11px;
        color: var(--forest-muted);
      }

      /* M7-F8: stack the date label/value when the inspector PANE itself is
         narrow (280-307 px column -> pane ~248-275 px) at ANY viewport —
         the container is .m6-inspector-summary. Graceful degradation:
         without @container support the wrap rule still prevents mid-word
         breaks; only the stack is container-gated. */
      @container (max-width: 300px) {
        .m6-run-timing,
        .m6-tokens {
          grid-template-columns: 1fr;
          gap: 1px;
          padding: 6px 8px;
        }
      }

      @media (pointer: coarse) {
        .m6-history-jump,
        .m6-child-run,
        .m6-copy-id,
        .history-details-summary { min-height: 44px; min-width: 44px; }
        .m6-history-search,
        .m6-history-filter { min-height: 44px; }
      }
      """

end M6Inspector