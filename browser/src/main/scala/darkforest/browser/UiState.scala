package darkforest.browser

import darkforest.wire.{Counter, WireIntent}
import scala.scalajs.js
import scala.util.Try

/**
 * Small versioned UI state save/restore for HMR remounts (rewrite plan §2).
 *
 * Persists only the camera/selection anchor, the pinned observed revision and the
 * outstanding command ids (with the minimal intent needed to settle their receipts).
 * Never server data, never credentials. Incompatible stored shapes are discarded,
 * never merged. Bumping [[Version]] discards old shapes via the reload fallback.
 */
object UiState:
  private val StorageKey = "darkforest.ui"
  private val Version = 2

  final case class SavedSelection(nodeId: String, observedRev: Option[String])

  final case class SavedPending(commandId: String, key: String,
                                conversationId: Option[String], observedRev: Option[String],
                                nodeId: Option[String])

  final case class Saved(
      anchor: Option[String],
      selection: Option[SavedSelection],
      pending: List[SavedPending],
  )

  def load(): Option[Saved] =
    for
      raw <- read()
      obj <- Try(js.JSON.parse(raw).asInstanceOf[js.Dynamic]).toOption
      version <- Try(obj.version.asInstanceOf[Int]).toOption
      if version == Version
    yield Saved(
      anchor = optString(obj, "anchor"),
      selection = Try(obj.selection.asInstanceOf[js.Dynamic]).toOption.flatMap { sel =>
        for
          nodeId <- optString(sel, "nodeId")
        yield SavedSelection(nodeId, optString(sel, "observedRev"))
      },
      pending = Try(obj.pending.asInstanceOf[js.Array[js.Dynamic]].toList)
        .toOption.getOrElse(Nil).flatMap { item =>
        for
          commandId <- optString(item, "commandId")
          key <- optString(item, "key")
        yield SavedPending(
          commandId = commandId,
          key = key,
          conversationId = optString(item, "conversationId"),
          observedRev = optString(item, "observedRev"),
          nodeId = optString(item, "nodeId"),
        )
      },
    )

  def save(state: Saved): Unit =
    val payload = js.Dynamic.literal(
      version = Version,
      anchor = state.anchor.orNull,
      selection = state.selection.map(sel => js.Dynamic.literal(
        nodeId = sel.nodeId,
        observedRev = sel.observedRev.orNull,
      )).orNull,
      pending = js.Array(state.pending.map(p => js.Dynamic.literal(
        commandId = p.commandId,
        key = p.key,
        conversationId = p.conversationId.orNull,
        observedRev = p.observedRev.orNull,
        nodeId = p.nodeId.orNull,
      ))*),
    )
    try write(js.JSON.stringify(payload)) catch case _: Throwable => ()

  def clear(): Unit =
    try js.Dynamic.global.sessionStorage.removeItem(StorageKey) catch case _: Throwable => ()

  /** Rehydrate wire intents from a saved pending entry, when it is complete enough. */
  def toIntent(saved: SavedPending): Option[WireIntent] =
    def observed: Option[darkforest.screen.ObservedClaim] =
      for
        cid <- saved.conversationId
        rev <- saved.observedRev.flatMap(Counter.of)
      yield darkforest.screen.ObservedClaim(cid, rev.toLong)
    saved.key match
      case "claimConversation" => observed.map(WireIntent.ClaimConversation.apply)
      case "releaseClaim" => observed.map(WireIntent.ReleaseClaim.apply)
      case "historyRequested" => saved.nodeId.map(WireIntent.HistoryRequested.apply)
      case _ => None

  private def read(): Option[String] =
    // getItem returns String | null. Never call .toString on the JS null of a
    // fresh tab: under fastLinkJS that is a fatal UndefinedBehaviorError (and a
    // plain NPE elsewhere). Cast + null-check instead, mirroring optString.
    Try(js.Dynamic.global.sessionStorage.getItem(StorageKey).asInstanceOf[String]).toOption
      .filter(s => s != null && s != "null" && s.nonEmpty)

  private def write(value: String): Unit =
    js.Dynamic.global.sessionStorage.setItem(StorageKey, value)

  private def optString(obj: js.Dynamic, key: String): Option[String] =
    Try(obj.selectDynamic(key).asInstanceOf[String]).toOption.filter(s => s != null && s.nonEmpty)