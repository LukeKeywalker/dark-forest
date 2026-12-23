package darkforest.browser

import org.scalajs.dom
import scala.scalajs.js
import scala.scalajs.js.annotation.*
import scala.util.Random

/**
 * HMR boundary for the Scala.js ES module (rewrite plan §2, browser/contract.md §8).
 *
 * Vite calls `mount(root)` on accept and `dispose(root)` on hot replacement. Dispose
 * unmounts the Laminar owner, cancels animation callbacks, releases GPU resources and
 * saves the small versioned UI state (anchor, pinned observed revision, outstanding
 * command ids); the next mount restores them. An incompatible module shape falls back
 * to a page reload in `web/main.js`.
 */
object Mounts:
  /** Shape marker checked by web/main.js; bumping it forces the reload fallback. */
  @JSExportTopLevel("version")
  val moduleVersion: Int = 2

  private final class Instance(val app: ForestApp, val connection: ProtocolClient)
  private val instances = scala.collection.mutable.Map.empty[dom.html.Div, Instance]

  private def streamUrl: String =
    val protocol = if dom.window.location.protocol.startsWith("https") then "wss:" else "ws:"
    s"$protocol//${dom.window.location.host}/dark-forest/stream"

  private def newClientId(): String =
    "client-" + Random.alphanumeric.take(12).mkString

  @JSExportTopLevel("mount")
  def mount(root: dom.html.Div): Unit =
    if !instances.contains(root) then
      val saved = UiState.load()
      // The connection callbacks need the app; the app needs the connection.
      // Break the cycle with a holder that is filled before any frame arrives.
      var app: ForestApp = null
      val connection = new ProtocolClient(streamUrl,
        onFrame = frame => app.handleFrame(frame),
        onStateChange = state => app.handleConnection(state),
        random = Random())
      // Outstanding command ids survive the remount: reconnect looks their receipts
      // up instead of replaying mutations.
      val restoredPending = saved.map(_.pending.flatMap { entry =>
        UiState.toIntent(entry).map(intent => Model.PendingCommand(entry.commandId, intent))
      }).getOrElse(Nil)
      val initial = Model.restorePending(Model.State(), restoredPending)
      app = new ForestApp(root, connection, initial)
      val savedSel = saved.flatMap(_.selection)
      app.setSavedSelection(savedSel.map(_.nodeId),
        savedSel.flatMap(_.observedRev.flatMap(darkforest.wire.Counter.of)))
      connection.outstandingCommandIds = () => app.outstandingCommandIds
      instances.update(root, Instance(app, connection))
      app.start()
      // Dev-visible cumulative mount counter: the reload harness uses it to prove
      // the HMR boundary actually mounted the NEW module (and that a server-only
      // hot swap did NOT remount the browser). Harmless in production.
      val w = js.Dynamic.global.window
      val prev =
        if js.isUndefined(w.__dfMountCount) || w.__dfMountCount == null then 0.0
        else w.__dfMountCount.asInstanceOf[Double]
      w.__dfMountCount = prev + 1.0
      connection.connect(newClientId())

  @JSExportTopLevel("dispose")
  def dispose(root: dom.html.Div): Unit =
    instances.remove(root).foreach { instance =>
      instance.app.dispose()
      instance.connection.disconnect()
    }