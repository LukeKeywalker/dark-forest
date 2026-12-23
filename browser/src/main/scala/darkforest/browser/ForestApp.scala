package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.nodes.{ChildNode, RootNode}
import darkforest.screen.{InspectorPane, Screen, ToolbarControl}
import darkforest.wire.*
import org.scalajs.dom
import scala.scalajs.js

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

  /** Command ids are unique per click and across tabs/mounts: a random UUID
   *  component plus a local counter. Never reused, never replayed. */
  private def nextCommandId(): String =
    commandCounter += 1
    val uuid = js.Dynamic.global.crypto.randomUUID().toString
    s"cmd-$commandCounter-$uuid"

  def setSavedSelection(nodeId: Option[String], observedRev: Option[Counter]): Unit =
    savedSelection = nodeId.map((_, observedRev))

  def outstandingCommandIds: List[String] = Model.outstandingCommandIds(model.now())

  private def submit(release: Boolean): Unit =
    model.now() match
      case state if state.selection.isEmpty || state.selection.flatMap(_.conversationId).isEmpty =>
        model.update(_.copy(notice = Some("Select a conversation first.")))
      case state =>
        val commandId = nextCommandId()
        val updated = Model.submitClaim(state, commandId, release)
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

  private def refreshSelection(): Unit =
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

  // ------------------------------------------------------------------ rendering

  val view: Div = div(
    cls := "darkforest-screen",
    connectionStatus,
    layoutToolbar,
    div(
      idAttr := "forest",
      cls := "forest",
      canvasElement,
      nodeList,
    ),
    layoutInspector,
    noticeArea,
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
    dataAttr("data-subscription") <-- model.signal.map(_.requested.map(_._1).getOrElse("")),
    child.text <-- model.signal.map { state =>
      state.connection match
        case Model.ConnectionState.Connected => "Connected"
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
      val controls: Seq[ChildNode.Base] = state.layoutVersion.flatMap(Screen.resolve) match
        case Some(screen) => screen.toolbar.controls.map(control => toolbarControl(control))
        case None => Nil
      controls
    },
  )

  private def toolbarControl(control: ToolbarControl) = cachedControl(s"toolbar:${control.toString}") {
    // Exhaustive: every closed control has a translation. The M1 layout declares none
    // of these yet; future milestones add real behavior here, never placeholders.
    control match
      case ToolbarControl.Search => div(cls := "control search", "Search")
      case ToolbarControl.WorkspaceFilter => div(cls := "control workspace-filter", "Workspace")
      case ToolbarControl.FailedOnly => div(cls := "control failed-only", "Failed only")
      case ToolbarControl.Plant => div(cls := "control plant", "Plant")
      case ToolbarControl.Zoom => div(cls := "control zoom", "Zoom")
  }

  private def canvasElement = canvasTag(
    cls := "forest-canvas",
    aria.hidden := true, // the accessible list is the real representation
    onMountCallback(ctx => initScene(ctx.thisNode.ref)),
  )

  private def initScene(element: dom.html.Canvas): Unit =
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
    ariaText("label") := s"${node.state} conversation ${node.id}",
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

  private def layoutInspector: Div = div(
    cls := "inspector",
    dataAttr("data-inspector") := "true",
    children <-- model.signal.map { state =>
      val panes: Seq[ChildNode.Base] = state.layoutVersion.flatMap(Screen.resolve) match
        case Some(screen) => screen.inspector.panes.map(pane => inspectorPane(pane))
        case None => Nil
      panes
    },
  )

  private def inspectorPane(pane: InspectorPane) = cachedControl(s"inspector:${pane.toString}") {
    pane match
    // Exhaustive: every closed pane has a translation.
    case InspectorPane.Summary =>
      div(cls := "summary", child.text <-- model.signal.map { state =>
        state.selection match
          case None => "No conversation selected."
          case Some(sel) =>
            val observed = sel.observedRev.map(_.toString).getOrElse("none")
            s"Selected ${sel.nodeId} at observed revision $observed."
      })
    case InspectorPane.History =>
      div(
        cls := "history",
        children <-- model.signal.map { state =>
          val rows: Seq[ChildNode.Base] = state.selection match
            case None => Nil
            case Some(sel) =>
              state.historyRows.getOrElse(sel.nodeId, Nil).map { row =>
                div(cls := "history-row", dataAttr("data-history-row") := row.kind,
                  s"${row.t} ${row.kind} ${row.data}")
              }
          rows
        },
      )
    case InspectorPane.Claim =>
      div(
        cls := "actions",
        button(
          cls := "claim",
          dataAttr("data-action") := "claim",
          "Claim in DarkForest",
          disabled <-- model.signal.map(s =>
            s.selection.flatMap(_.conversationId).isEmpty || !s.canClaim),
          onClick --> ((_: dom.MouseEvent) => submit(release = false)),
        ),
        button(
          cls := "refresh-selection",
          dataAttr("data-action") := "refresh-selection",
          "Refresh selection",
          disabled <-- model.signal.map(_.selection.isEmpty),
          onClick --> ((_: dom.MouseEvent) => refreshSelection()),
        ),
      )
    case InspectorPane.Release =>
      div(
        cls := "actions",
        button(
          cls := "release",
          dataAttr("data-action") := "release",
          "Release claim",
          disabled <-- model.signal.map(s =>
            s.selection.flatMap(_.conversationId).isEmpty || !s.canClaim),
          onClick --> ((_: dom.MouseEvent) => submit(release = true)),
        ),
      )
  }

  private def noticeArea: Div = div(
    cls := "notice",
    role := "status",
    child.text <-- model.signal.map(_.notice.getOrElse("")),
  )

  // ------------------------------------------------------------------ lifecycle

  /** Frame pipeline entry point used by the connection client. */
  def handleFrame(frame: ServerFrame): Unit =
    frame match
      case _: ServerFrame.Welcome =>
        // Subscribe only after authentication succeeded; fresh authorization on
        // every (re)connect means a fresh watch, never a replayed mutation.
        model.update(Model.applyFrame(_, frame))
        sendWatch()
      case _: ServerFrame.Reset =>
        model.update(Model.applyFrame(_, frame))
        sendWatch() // explicit resubscribe after a reset
      case _ =>
        model.update(Model.applyFrame(_, frame))
    restoreOnce()
    requestDraw()

  def handleConnection(state: Model.ConnectionState): Unit =
    model.update(_.copy(connection = state))

  /** Restore the anchor/selection once the authorized projection actually contains it.
   *  The saved pinned revision is applied exactly — never silently recaptured. */
  private def restoreOnce(): Unit =
    if !restored then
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
    rootNode = Some(render(container, view))

  def dispose(): Unit =
    if animationFrame != -1 then dom.window.cancelAnimationFrame(animationFrame)
    animationFrame = -1
    scene.foreach(_.dispose())
    scene = None
    rootNode.foreach(_.unmount())
    rootNode = None
    // Persist the small versioned UI state (anchor, pinned revision, pending ids).
    val state = model.now()
    UiState.save(UiState.Saved(
      anchor = state.selection.map(_.nodeId),
      selection = state.selection.map(sel => UiState.SavedSelection(
        sel.nodeId, sel.observedRev.map(_.toString))),
      pending = outstandingCommandIds.map { commandId =>
        val pending = state.pending(commandId)
        val (key, cid, rev, nodeId) = pending.intent match
          case WireIntent.ClaimConversation(t) => ("claimConversation", Some(t.conversationId), Some(t.observedRev.toString), None)
          case WireIntent.ReleaseClaim(t) => ("releaseClaim", Some(t.conversationId), Some(t.observedRev.toString), None)
          case WireIntent.HistoryRequested(n) => ("historyRequested", None, None, Some(n))
        UiState.SavedPending(commandId, key, cid, rev, nodeId)
      },
    ))