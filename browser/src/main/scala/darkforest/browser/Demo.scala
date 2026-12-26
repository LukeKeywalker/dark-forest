package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.nodes.ChildNode
import org.scalajs.dom
import scala.scalajs.js
import scala.util.Try

/**
 * M5 ISOLATED DEMO MODE (server/m5-demo.md; [M5-DEMO-CREATOR-20261224-0859] decision 1)
 * — worker L1. NOT authentication: an isolated dCFO-style demo account picker for the
 * Dark Forest demo only (external IdP deferred; Canvas-side enforcement is the
 * independent, BLOCKED [M5-CANVAS-OWNER-20261224-0901] workstream — the demo has NO
 * Canvas integration and performs NO Canvas action).
 *
 * Contract highlights (server/m5-demo.md §4):
 *  - the picker exists ONLY on the server-rendered demo shell, gated by the
 *    `darkforest-demo-mode` meta marker (absent on the normal/private/dev stack =>
 *    zero demo behavior, zero extra requests);
 *  - the selected account is TAB-SCOPED (`sessionStorage`) — two tabs of the same
 *    browser context are independent; NO localStorage, NO cookies, NO global storage;
 *  - the server-issued binding token is held IN MEMORY ONLY (never written to any
 *    storage) and rides the dedicated demo WS upgrade via `Sec-WebSocket-Protocol`;
 *  - switching: store the choice (tab-scoped) => discard persisted UI state =>
 *    FULL teardown => REAL same-origin page reload => fresh server rebind.
 */

/** One predefined demo account: choice value + display name + role label. */
final case class DemoAccountChoice(value: String, displayName: String, roleLabel: String)

/** The strict demo contract: marker, storage, endpoints, subprotocol grammar. */
object DemoContract:

  /** The server marker meta tag name / required content (mount gate). */
  val MarkerName: String = "darkforest-demo-mode"
  val MarkerContent: String = "synthetic"

  /** Tab-scoped sessionStorage key for the selected demo account. */
  val StorageKey: String = "darkforest.demo.account"

  /**
   * Tab-scoped OWNER marker for the persisted UI state (`darkforest.ui`): the demo
   * account the persisted state belongs to. A demo boot under a DIFFERENT (or an
   * ABSENT) owner discards the persisted state FIRST, so a tampered/corrupt stored
   * account or a prior non-demo session can never resurrect another identity's
   * state. Best effort: a refused write simply makes the NEXT boot discard again
   * (fail closed).
   */
  val UiOwnerKey: String = "darkforest.demo.uiOwner"

  /** Bind the persisted UI state to `account`: discard it when the recorded owner is
   *  absent or different, then record `account` as the owner (best effort). */
  def syncUiStateOwner(account: String): Unit =
    val owner =
      Try(js.Dynamic.global.sessionStorage.getItem(UiOwnerKey)).toOption
        .filter(v => js.typeOf(v) == "string")
        .map(_.asInstanceOf[String])
    if owner != Some(account) then UiState.clear()
    try js.Dynamic.global.sessionStorage.setItem(UiOwnerKey, account)
    catch case _: Throwable => ()

  /** The predefined allowlist (server-side it is the ONLY actor source). */
  val Accounts: List[DemoAccountChoice] = List(
    DemoAccountChoice("ana", "Ana", "worker"),
    DemoAccountChoice("ben", "Ben", "worker"),
    DemoAccountChoice("rae", "Rae", "read-only"),
  )

  /** The exchange endpoint (POST, same origin, strict `{"account": ...}` body). */
  val ExchangePath: String = "/dark-forest/demo/session"

  /** The dedicated demo WebSocket path (NOT the normal /dark-forest/stream). */
  val StreamPath: String = "/dark-forest/demo/stream"

  /** The distinct demo subprotocol namespace (server: `dfdemo-` + 32 lowercase hex). */
  val SubprotocolPrefix: String = "dfdemo-"

  private val HexDigits = "0123456789abcdef"

  /** The demo shell path prefix (defense in depth alongside the marker). */
  val ShellPathPrefix: String = "/dark-forest/demo"

  def isAllowed(choice: String): Boolean = Accounts.exists(_.value == choice)

  /** STRICT binding grammar: `dfdemo-` + 32 lowercase hex characters. */
  def isValidBinding(token: String): Boolean =
    token.startsWith(SubprotocolPrefix) &&
      {
        val body = token.drop(SubprotocolPrefix.length)
        body.length == 32 && body.forall(HexDigits.contains(_))
      }

  /**
   * The mount gate (server/m5-demo.md §4): the demo shell marker AND the demo path.
   * WITHOUT both (normal index, private index, Vite dev shell) NO demo code runs —
   * no picker, no demo request, no subprotocol.
   */
  def isDemoShell(): Boolean =
    val markerOk =
      Try(dom.document.querySelector(s"""meta[name="$MarkerName"]"""))
        .toOption
        .flatMap { node =>
          Option(node).map(el =>
            Try(el.asInstanceOf[dom.html.Element].getAttribute("content")).toOption
              .contains(MarkerContent))
        }
        .getOrElse(false)
    markerOk && dom.window.location.pathname.startsWith(ShellPathPrefix)

  /** The tab-scoped stored selection, validated against the allowlist on EVERY read
   *  (a corrupt/unknown stored value is treated as "no selection"). */
  def storedAccount(): Option[String] =
    Try(js.Dynamic.global.sessionStorage.getItem(StorageKey)).toOption
      .filter(v => js.typeOf(v) == "string")
      .map(_.asInstanceOf[String])
      .filter(isAllowed)

  /** Store the selection (tab-scoped ONLY). Invalid choices are refused. */
  def setStoredAccount(choice: String): Boolean =
    if !isAllowed(choice) then false
    else
      try
        js.Dynamic.global.sessionStorage.setItem(StorageKey, choice)
        true
      catch case _: Throwable => false

  /** The dedicated demo WS URL (same host/protocol as the page). */
  def streamUrl(): String =
    val protocol = if dom.window.location.protocol.startsWith("https") then "wss:" else "ws:"
    s"$protocol//${dom.window.location.host}$StreamPath"

/** The in-memory demo binding received from the exchange (NEVER persisted). */
final case class DemoBinding(token: String, account: String, expiresInSeconds: Double)

/**
 * The strict binding exchange (server/m5-demo.md §3.2/§4.3): a same-origin POST with
 * the EXACT allowlisted choice; the response is parsed strictly (binding grammar,
 * account echo equality, positive expiry). Any failure is a LEFT — the caller shows the
 * picker with an error and NEVER falls back to the normal stream or a cookie login.
 */
object DemoExchange:

  def exchange(account: String, onResult: Either[String, DemoBinding] => Unit): Unit =
    if !DemoContract.isAllowed(account) then onResult(Left("unknown demo account"))
    else
      val xhr = new dom.XMLHttpRequest()
      try
        xhr.open("POST", DemoContract.ExchangePath, true)
        xhr.setRequestHeader("Content-Type", "application/json")
        xhr.onreadystatechange = (_: dom.Event) =>
          if xhr.readyState == 4 then
            if xhr.status == 200 then
              onResult(parseBindingResponse(xhr.responseText, account))
            else onResult(Left(s"demo exchange refused (status ${xhr.status})"))
        xhr.send(js.JSON.stringify(js.Dynamic.literal(account = account)))
      catch case _: Throwable => onResult(Left("demo exchange failed"))

  /** STRICT response parse: `binding` (grammar), `account` (must equal the request),
   *  `expiresIn` (finite number > 0). Anything else is a failure. */
  private def parseBindingResponse(text: String, requested: String): Either[String, DemoBinding] =
    Try(js.JSON.parse(text).asInstanceOf[js.Dynamic]) match
      case scala.util.Success(obj) =>
        (
          for
            token <- optString(obj, "binding").filter(DemoContract.isValidBinding)
            account <- optString(obj, "account")
            if account == requested
            expiresIn <- optFiniteDouble(obj, "expiresIn")
            if expiresIn > 0.0
          yield DemoBinding(token, account, expiresIn)
        ).toRight("malformed demo exchange response")
      case scala.util.Failure(_) => Left("malformed demo exchange response")

  private def optString(obj: js.Dynamic, key: String): Option[String] =
    Try(obj.selectDynamic(key)).toOption
      .filter(v => js.typeOf(v) == "string")
      .map(_.asInstanceOf[String])
      .filter(_.nonEmpty)

  private def optFiniteDouble(obj: js.Dynamic, key: String): Option[Double] =
    Try(obj.selectDynamic(key)).toOption
      .filter(v => js.typeOf(v) == "number")
      .map(v => v.asInstanceOf[Double])
      .filter(d => !d.isNaN && !d.isInfinite)

/**
 * The Laminar demo picker (server/m5-demo.md §4.1). A REAL Laminar `select` with the
 * label 'Demo account', `data-testid="demo-account"`, one `<option>` per predefined
 * account carrying the name AND the role, and the explicit 'demo only/not
 * authentication' note.
 *
 * Two presentations:
 *  - CARD mode (`barMode = false`): the centred card filling the mount root — used
 *    while NO account is selected and on exchange failure;
 *  - BAR mode (`barMode = true`): the slim INDEPENDENT top bar (normal document
 *    flow, never an overlay — non-obstructive at small AND large widths) that lives
 *    ALONGSIDE the full app once a demo account is bound.
 *
 * `current` drives the ACTUAL selection: `None` renders a PLACEHOLDER option (so the
 * FIRST real choice is an ACTUAL change event — nothing pre-selected equals it);
 * `Some(account)` reflects the CURRENT account after a rebind (the option carries
 * `selected`). Returns the teardown closure (unmounts the root).
 */
object DemoShell:

  private def dataAttr(name: String) = htmlAttr(name, StringAsIsCodec)
  private def forIdAttr = htmlAttr("for", StringAsIsCodec)
  private val TestId = dataAttr("data-testid")

  def renderPicker(
      root: dom.html.Div,
      current: Option[String],
      onChoose: String => Unit,
      status: Option[String],
      error: Option[String],
      barMode: Boolean = false,
  ): () => Unit =
    // Laminar 17 single-list syntax (the established codebase pattern: every child
    // rides the SAME varargs list — elements are Modifiers via ChildNode, Strings via
    // the text conversion, Option/Seq children via the Implicits conversions).
    // CONDITIONAL children carry an EXPLICIT `Option[ChildNode.Base]` type: a bare
    // `None` in a Modifier position is AMBIGUOUS between `nodeOptionToModifier` and
    // `optionToSetter` (L17 Implicits) — the typed val resolves it.
    val rootCls =
      if barMode then "df-demo-picker df-demo-picker--bar" else "df-demo-picker"
    val titleChild: Option[ChildNode.Base] =
      // The title is card-mode only: the bar is a slim control strip.
      if !barMode then Some(h1(cls := "df-demo-title", "DarkForest — isolated demo")) else None
    val placeholderChild: Option[ChildNode.Base] =
      // UNSELECTED: a PLACEHOLDER option keeps the first real choice an ACTUAL
      // change event. BOUND: the current account's option carries `selected`.
      if current.isEmpty then
        Some(option(value := "", selected := true,
          TestId := "demo-account-placeholder", "Choose a demo account"))
      else None
    val view = div(
      cls := rootCls,
      titleChild,
      p(cls := "df-demo-note", TestId := "demo-account-note",
        "demo only / not authentication"),
      error.map(msg => p(cls := "df-demo-error", TestId := "demo-account-error", msg)),
      status.map(msg => p(cls := "df-demo-status", TestId := "demo-account-status", msg)),
      div(
        cls := "df-demo-field",
        label(cls := "df-demo-label", forIdAttr := "demo-account-select",
          "Demo account"),
        select(
          idAttr := "demo-account-select",
          cls := "df-demo-select",
          TestId := "demo-account",
          // The choice is validated AGAINST THE ALLOWLIST before it is stored/switched
          // (defense in depth: a tampered DOM event can never inject an account).
          onChange.mapToValue --> ((value: String) =>
            if DemoContract.isAllowed(value) then onChoose(value)),
          placeholderChild,
          // One <option> per predefined account: the value is the strict choice, the
          // text carries the name AND the role, data-role mirrors the role label.
          DemoContract.Accounts.map { choice =>
            option(
              value := choice.value,
              selected := current.contains(choice.value),
              dataAttr("data-role") := choice.roleLabel,
              s"${choice.displayName} — ${choice.roleLabel}",
            )
          },
        ),
      ),
    )
    val rootNode = render(root, view)
    () => rootNode.unmount()
