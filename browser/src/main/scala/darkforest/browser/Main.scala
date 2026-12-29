package darkforest.browser

import org.scalajs.dom
import scala.scalajs.js
import scala.scalajs.js.annotation.*
import scala.util.{Random, Try}

/**
 * HMR boundary for the Scala.js ES module (rewrite plan §2, browser/contract.md §8).
 *
 * Vite calls `mount(root)` on accept and `dispose(root)` on hot replacement. Dispose
 * unmounts the Laminar owner, cancels animation callbacks, releases GPU resources and
 * saves the small versioned UI state (anchor, pinned observed revision, outstanding
 * command ids); the next mount restores them. An incompatible module shape falls back
 * to a page reload in `web/main.js`.
 *
 * M5 ISOLATED DEMO (server/m5-demo.md; [M5-DEMO-CREATOR-20261224-0859] decision 1):
 * when the server-rendered demo shell marker is present (AND the page is under
 * /dark-forest/demo/), the mount switches to the demo flow — tab-scoped sessionStorage
 * demo account picker, strict binding exchange, dedicated demo WS with the ephemeral
 * `Sec-WebSocket-Protocol` binding channel, and full teardown + REAL same-origin reload
 * on account switch. WITHOUT the marker (normal index, private index, Vite dev stack)
 * the frozen path below runs byte-identically: no picker, no demo request, no
 * subprotocol. The demo is NOT authentication (external IdP deferred; private
 * deployment stays fail-closed with no picker fallback).
 */
object Mounts:
  /** Shape marker checked by web/main.js; bumping it forces the reload fallback. */
  @JSExportTopLevel("version")
  val moduleVersion: Int = 2

  /**
   * One live mount: the app + connection (normal and demo boot), plus the demo-only
   * picker teardown (picker phase, boot-in-flight, or exchange-failed state). All
   * fields are cleared/replaced by the demo switch and HMR dispose paths.
   */
  private final class Instance(
      @volatile var app: Option[ForestApp],
      @volatile var connection: Option[ProtocolClient],
      @volatile var demoTeardown: Option[() => Unit],
  )

  private val instances = scala.collection.mutable.Map.empty[dom.html.Div, Instance]

  private def streamUrl: String =
    val protocol = if dom.window.location.protocol.startsWith("https") then "wss:" else "ws:"
    s"$protocol//${dom.window.location.host}/dark-forest/stream"

  /**
   * Client identification for the M1 hello (browser/m2-contract.md §1 +
   * browser/m3-contract.md §1 + wire/m4-contract.md §1): the `m2:` prefix is
   * the M2 capability signal — the server sends `welcome` then `m2.supported`
   * ONLY for this prefix. The `m2:m3:` segment ADDITIONALLY negotiates the M3
   * creation family: a CreationStore-backed server then sends `m3.choices`
   * (once per connection). The `m2:m3:m4:` segment ADDITIONALLY negotiates
   * the M4 family (server/m4-reads.md §1): the additive READ extensions
   * (`m2.watch.view`, `m2.history.rich`, `M2NodeRecord.info`) are honored and
   * exactly ONE `m4.capabilities` announcement arrives per connection. The
   * prefix is a capability signal, NEVER a grant source (the server
   * re-checks every guard). A client without the prefix never receives
   * `m2.supported` and stays on the pure M1 flow; the app's bounded fallback
   * covers an M2 server that never answers with support, and a missing
   * `m3.choices` keeps the plant control hidden.
   *
   * Harness note (M4-B4 inspection, NO harness edited): the reload harness
   * gates on `clientId.startsWith("m2:")` and the e2e/scale harnesses seed
   * their OWN raw clientIds, so the longer `m2:m3:m4:` prefix keeps every
   * existing assertion green while earning the M4 read extensions.
   *
   * M9 lane [DF-M9-LIVE-CREATE]: on a DECLARED private surface
   * (`data-m9-plant="true"`, never simultaneous with `data-readonly`) the
   * `m4` segment is DROPPED — the client negotiates `m2:m3:` ONLY, so no
   * `m4.capabilities` announcement and NO `m4.*` frame can ride the M9
   * connection. The M9 flow rides the EXISTING M3 creation family and the
   * standard M1 claims. Every undeclared surface (demo shell, synthetic
   * dev/test stack, frozen private/readonly runtimes) keeps the frozen
   * `m2:m3:m4:` prefix byte-identically.
   */
  private def newClientId(declaredM9: Boolean): String =
    M9PlantSurface.clientIdPrefix(declaredM9) + "client-" + Random.alphanumeric.take(12).mkString

  @JSExportTopLevel("mount")
  def mount(root: dom.html.Div): Unit =
    if !instances.contains(root) then
      if DemoContract.isDemoShell() then mountDemo(root)
      else mountNormal(root)

  /**
   * The FROZEN normal mount (byte-identical to the pre-M5 path): UiState restore, the
   * single socket on /dark-forest/stream, cookie-based authorization, NO subprotocols.
   * The demo marker gate above is the ONLY deviation; without it this is exactly the
   * old body.
   */
  private def mountNormal(root: dom.html.Div): Unit =
    startApp(root, streamUrl, Nil,
      (app, connection) =>
        instances.update(root, new Instance(Some(app), Some(connection), None)))

  /**
   * The DEMO mount (server/m5-demo.md §4): tab-scoped sessionStorage selection.
   *  - no stored account => the Laminar picker card ONLY (no socket, no app, no
   *    requests); a PLACEHOLDER option keeps the first real choice an actual change;
   *  - stored account => owner-sync the persisted UI state FIRST (a boot under a
   *    different/absent owner discards it — no cross-identity resurrection), then a
   *    boot exchange (strict binding); success mounts the FULL app AND keeps the
   *    picker as an INDEPENDENT, operable top bar reflecting the CURRENT account;
   *    failure shows the picker with an error — NEVER a fallback to the normal
   *    stream or a cookie.
   * The picker teardown is tracked on the instance so HMR dispose and the switch
   * path unmount it cleanly.
   */
  private def mountDemo(root: dom.html.Div): Unit =
    val instance = new Instance(None, None, None)
    instances.update(root, instance)
    var pickerTeardown: Option[() => Unit] = None
    // HMR guard: a dispose (hot swap) between mount and the async exchange answer
    // must never resurrect a picker into a torn-down mount.
    var disposed = false
    def clearPicker(): Unit =
      pickerTeardown.foreach(_())
      pickerTeardown = None
    def showPicker(
        container: dom.html.Div,
        current: Option[String],
        status: Option[String],
        error: Option[String],
        barMode: Boolean,
    ): Unit =
      clearPicker()
      pickerTeardown = Some(DemoShell.renderPicker(container, current,
        account => demoSwitch(root, account), status, error, barMode))
    instance.demoTeardown = Some(() => { disposed = true; clearPicker() })
    DemoContract.storedAccount() match
      case None =>
        // Unselected: the picker card fills the root; the placeholder option keeps
        // the FIRST real choice an ACTUAL change event (nothing pre-selected).
        showPicker(root, current = None, status = None, error = None, barMode = false)
      case Some(account) =>
        // Owner-sync BEFORE anything restores: a tampered/stale stored account or a
        // prior non-demo session can never resurrect another identity's state.
        DemoContract.syncUiStateOwner(account)
        // Boot: the picker stays visible (card in the root, CURRENT account
        // reflected) while the exchange runs.
        showPicker(root, current = Some(account), status = Some("binding…"),
          error = None, barMode = false)
        DemoExchange.exchange(account, { result =>
          if !disposed then
            result match
              case Right(binding) =>
                // The picker is NOT removed: it becomes the INDEPENDENT top bar
                // (labelled + noted + reflecting the CURRENT account, operable at
                // every width) that lives ALONGSIDE the full app; the app owns the
                // root. Clean disposer: bar element removal + Laminar unmount.
                clearPicker()
                mountPickerBar(root, instance, account)
                startDemoApp(root, instance, binding)
              case Left(_) =>
                // Fail closed: error + picker (placeholder: any choice is a real
                // change). No normal-stream fallback, no cookie login.
                showPicker(root, current = None, status = None,
                  error = Some("demo session exchange failed — choose a demo account again"),
                  barMode = false)
        })

  /**
   * The picker BAR: an independent element in NORMAL flow at the TOP of the document
   * body (never an overlay — non-obstructive at small AND large widths), carrying the
   * labelled select + the not-authentication note and reflecting the CURRENT demo
   * account (its option carries `selected`). Clean disposer: unmounts the bar's
   * Laminar owner AND removes the element from the body.
   */
  private def mountPickerBar(
      root: dom.html.Div,
      instance: Instance,
      account: String,
  ): Unit =
    val barEl = dom.document.createElement("div").asInstanceOf[dom.html.Div]
    barEl.classList.add("df-demo-bar")
    dom.document.body.insertBefore(barEl, dom.document.body.firstChild)
    val barTeardown = DemoShell.renderPicker(barEl, current = Some(account),
      a => demoSwitch(root, a), None, None, barMode = true)
    instance.demoTeardown = Some(() =>
      barTeardown()
      Option(barEl.parentNode).foreach(_.removeChild(barEl)))

  /**
   * The DEMO app mount: the SAME full app as the normal path (UiState restore kept —
   * HMR/session/Plant reconnect behavior is preserved), but on the dedicated demo WS
   * with the ephemeral binding subprotocol. The binding token is held in memory ONLY
   * (ProtocolClient.subprotocols; never written to any storage/URL/log).
   */
  private def startDemoApp(
      root: dom.html.Div,
      instance: Instance,
      binding: DemoBinding,
  ): Unit =
    startApp(root, DemoContract.streamUrl(), List(binding.token),
      (app, connection) =>
        instance.app = Some(app)
        instance.connection = Some(connection))

  /**
   * The shared app construction (normal + demo): the cycle-breaking connection (the
   * callbacks need the app; the app needs the connection — a holder is filled before
   * any frame arrives), UiState restore, pending-command rehydration, camera/view/
   * folds/plant restore, connect. Extracted so the demo boot keeps the EXACT frozen
   * restore behavior (the switch path cleared the persisted state beforehand, so a
   * switched tab restores nothing).
   */
  private def startApp(
      root: dom.html.Div,
      url: String,
      subprotocols: List[String],
      register: (ForestApp, ProtocolClient) => Unit,
  ): Unit =
    // Defensive remount: UiState.load is payload-defensive per key, and the
    // outer Try is the last resort — an unforeseen storage shape degrades to
    // a FRESH mount (saved = None), never a dead remount. Selection/pending
    // restore below simply restore nothing in that case.
    val saved = Try(UiState.load()).toOption.flatten
    // Outstanding command ids survive the remount: reconnect looks their receipts
    // up instead of replaying mutations.
    val restoredPending = saved.map(_.pending.flatMap { entry =>
      UiState.toIntent(entry).map(intent => Model.PendingCommand(entry.commandId, intent))
    }).getOrElse(Nil)
    val initial = Model.restorePending(Model.State(), restoredPending)
    var app: ForestApp = null
    val connection = new ProtocolClient(url,
      onFrame = frame => app.handleFrame(frame),
      onStateChange = state => app.handleConnection(state),
      random = Random())
    // EMPTY subprotocols on the frozen path (byte-identical construction); only the
    // dedicated demo socket offers the ephemeral binding subprotocol.
    if subprotocols.nonEmpty then connection.subprotocols = subprotocols
    app = new ForestApp(root, connection, initial)
    val savedSel = saved.flatMap(_.selection)
    app.setSavedSelection(savedSel.map(_.nodeId),
      savedSel.flatMap(_.observedRev.flatMap(darkforest.wire.Counter.of)))
    // M2 camera restore (versioned UI state; incompatible shapes are gone).
    app.setSavedCamera(saved.flatMap(_.camera))
    // TRUE view locator (UiState v5): the visible anchor id + its ACTUAL
    // app-world Y — separate from the pinned selection (a user-selected
    // card is NOT a viewport anchor). The remount restores the SAME
    // camera/stage/true anchor/offset; the selection keeps its relative
    // position and the pinned revision is never advanced silently.
    app.setSavedViewAnchor(saved.flatMap(_.viewAnchor).map(va => (va.anchorId, va.appWorldY)))
    app.setSavedFolds(saved.map(_.folds).getOrElse(Nil))
    // M3 additive keys: restore the outstanding plant command + draft
    // selection, BOUND to the submitting actor. The pending row settles via
    // its m3.status LOOKUP on connect (never a resent mutation); a restore
    // under a DIFFERENT actor purges it (no prior id leaks across re-auth).
    app.setSavedPlant(saved.flatMap(_.plantPending), saved.flatMap(_.plantWorkspace),
      saved.flatMap(_.plantProfile), saved.flatMap(_.plantActor))
    connection.outstandingCommandIds = () => app.outstandingCommandIds
    register(app, connection)
    app.start()
    // Dev-visible cumulative mount counter: the reload harness uses it to prove
    // the HMR boundary actually mounted the NEW module (and that a server-only
    // hot swap did NOT remount the browser). Harmless in production.
    val w = js.Dynamic.global.window
    val prev =
      if js.isUndefined(w.__dfMountCount) || w.__dfMountCount == null then 0.0
      else w.__dfMountCount.asInstanceOf[Double]
    w.__dfMountCount = prev + 1.0
    // M9 lane: the declaration is read EXACTLY ONCE before connect — the
    // hello prefix carries (or drops) the `m4` segment accordingly.
    connection.connect(newClientId(M9PlantSurface.fromRoot(root)))

  /**
   * The DEMO SWITCH (server/m5-demo.md §4.4): store the chosen account (tab-scoped
   * sessionStorage), FULLY tear down the previous mount, THEN discard the persisted
   * view state, then a REAL same-origin browser reload. The fresh page rebinds:
   * fresh exchange, fresh server binding — no stale frames/restores, no shared cookie
   * logout (there is no cookie), no auto claim release.
   *
   * ORDER IS CONTRACT (L2 fix): `ForestApp.dispose()` WRITES the persisted view state
   * at the end of teardown — clearing BEFORE dispose would let the teardown RESURRECT
   * the very state the switch discarded. Teardown runs FIRST; `UiState.clear()` runs
   * AFTER it (selection/pending incl. queued receipt reconnects/camera/view/folds/
   * generations/plant/palette/filters/multi/HMR saves). A refused store still leads
   * to teardown + clear + reload: with storage broken the boot page can restore
   * NOTHING (allowlist-validated reads), so the demo fails closed to the picker.
   */
  private def demoSwitch(root: dom.html.Div, account: String): Unit =
    DemoContract.setStoredAccount(account)
    dispose(root)
    UiState.clear()
    dom.window.location.reload()

  @JSExportTopLevel("dispose")
  def dispose(root: dom.html.Div): Unit =
    instances.remove(root).foreach { instance =>
      instance.app.foreach(_.dispose())
      instance.connection.foreach(_.disconnect())
      instance.demoTeardown.foreach(_())
    }
