package darkforest.browser

import darkforest.wire.{Counter, WireIntent}
import scala.scalajs.js
import scala.util.Try

/**
 * Small versioned UI state save/restore for HMR remounts (rewrite plan §2).
 *
 * Persists only the camera/selection anchor, the pinned observed revision and the
 * outstanding command ids (with the minimal intent needed to settle their receipts),
 * plus the additive M3 plant fields (outstanding plant command id + draft
 * selection — optional keys; absent = nothing pending, old shapes still load).
 * Never server data, never credentials. Incompatible stored shapes are discarded,
 * never merged. Bumping [[Version]] discards old shapes via the reload fallback.
 */
object UiState:
  private val StorageKey = "darkforest.ui"
  /** Version 5 (08:11:15 e2e corrections): adds the bounded VISIBLE view
   *  locator (anchor id + actual app-world Y + worldTop + visible stable ids)
   *  persisted SEPARATELY from the pinned selection — a user-selected card is
   *  NOT a viewport anchor, so the remount must restore the SAME camera /
   *  true anchor / offset instead of jumping the selection to worldTop (which
   *  also flipped offscreen/onscreen presence across the remount and broke
   *  exact receipt semantics). Version 4 shapes are discarded, never merged
   *  (generations persist the same way: a fresh mount CONTINUES them). */
  private val Version = 5

  final case class SavedSelection(nodeId: String, observedRev: Option[String])

  final case class SavedPending(commandId: String, key: String,
                                conversationId: Option[String], observedRev: Option[String],
                                nodeId: Option[String])

  /** M2 camera snapshot (pure [[darkforest.screen.m2.Camera]] values). */
  final case class SavedCamera(scale: Double, offsetX: Double, offsetY: Double, stage: String)

  /** Bounded VISIBLE view locator (UiState v5): the top-most visible stable
   *  id at save time, its ACTUAL app-world Y, the camera worldTop, and at
   *  most 24 visible stable ids. IDs + numbers ONLY — never rows. Restored
   *  separately from [[SavedSelection]]: the selection pins a revision, the
   *  locator restores the view (same camera, stage, true anchor and offset). */
  final case class SavedViewAnchor(anchorId: String, appWorldY: Double,
                                   worldTop: Double, visibleIds: List[String])

  /** M4 view-private filter state (browser/m4-controls.md §2): the search
   *  text is NOT persisted (a query is transient input); the filter SET and
   *  the time range are per-view state that survives HMR remounts. Bounded
   *  ids; additive optional key — absent = default filters. The outcome /
   *  activity exclusion sets are the FINAL M4 fields (M4-B2): plain bounded
   *  lower-case id lists; unknown values allowed; absent key = empty set
   *  (older shapes still load — the version stays 5). */
  final case class SavedFilters(
      excludedWorkspaces: List[String],
      excludedOutcomes: List[String] = Nil,
      excludedActions: List[String] = Nil,
      failedOnly: Boolean,
      unclaimedOnly: Boolean,
      timeMode: String, // "all" | "<seconds>" | "custom"
      timeFrom: Option[Double],
      timeTo: Option[Double],
  )

  /** One persisted selection pin (browser/m4-controls.md §3): the CANONICAL
   *  conversation id and the CAPTURED revision survive the remount EXACTLY —
   *  never recaptured. Bounded like the live machine (MaxPinned = 32). */
  final case class SavedPin(
      nodeId: String,
      conversationId: Option[String] = None,
      observedRev: Option[String] = None,
  )

  /** M4 pinned multi-selection: PINS (node + canonical conversation +
   *  captured revision) only, bounded to MaxPinned. The primary keeps its
   *  EXACT pinned revision across the remount. Legacy B1 shapes (bare id
   *  strings) load with conversation/rev None — additive within v5. */
  final case class SavedMulti(
      primary: Option[SavedPin] = None,
      extras: List[SavedPin] = Nil,
  )

  final case class Saved(
      anchor: Option[String],
      selection: Option[SavedSelection],
      pending: List[SavedPending],
      camera: Option[SavedCamera] = None,
      /** Bounded visible view locator (v5); separate from the pinned selection. */
      viewAnchor: Option[SavedViewAnchor] = None,
      /** M2 per-view fold set (contract §6); bounded, ids only. */
      folds: List[String] = Nil,
      /** Last window/history generation of the previous mount (decimal
       *  strings; absent = start from 0). The new mount CONTINUES them. */
      windowGeneration: Option[String] = None,
      historyGeneration: Option[String] = None,
      /** M3 (additive optional keys): the outstanding plant command id and
       *  the draft (workspace, profile) selection. A remount restores the
       *  pending row and its `m3.status` LOOKUP path (never a resent
       *  mutation); absent = nothing pending. Old shapes (no keys) load as
       *  None — the version stays 5 (additive, compatible). */
      plantPending: Option[String] = None,
      plantWorkspace: Option[String] = None,
      plantProfile: Option[String] = None,
      /** The actor the pending plant command is bound to: a restore under a
       *  DIFFERENT actor purges it (no prior command id leaks across a
       *  re-auth, incl. saved state). */
      plantActor: Option[String] = None,
      /** M4 (additive optional keys): the active palette wire key, the
       *  view-private filter set and the pinned multi-selection. Absent =
       *  defaults (forest palette, no filters, no multi-selection); old
       *  shapes still load — the version stays 5 (additive, compatible). */
      palette: Option[String] = None,
      filters: Option[SavedFilters] = None,
      multi: Option[SavedMulti] = None,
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
      camera = Try(obj.camera.asInstanceOf[js.Dynamic]).toOption.flatMap { cam =>
        for
          scale <- finiteDouble(cam, "scale")
          offsetX <- finiteDouble(cam, "offsetX")
          offsetY <- finiteDouble(cam, "offsetY")
          stage <- optString(cam, "stage")
        yield SavedCamera(scale, offsetX, offsetY, stage)
      },
      viewAnchor = Try(obj.viewAnchor.asInstanceOf[js.Dynamic]).toOption.flatMap { va =>
        for
          anchorId <- optString(va, "anchorId")
          appWorldY <- finiteDouble(va, "appWorldY")
          worldTop <- finiteDouble(va, "worldTop")
        yield SavedViewAnchor(anchorId, appWorldY, worldTop,
          boundedStrings(Try(va.visibleIds.asInstanceOf[js.Array[js.Any]].toList)
            .toOption.getOrElse(Nil), 24))
      },
      folds = boundedStrings(Try(obj.folds.asInstanceOf[js.Array[js.Any]].toList)
        .toOption.getOrElse(Nil), 64),
      windowGeneration = optString(obj, "windowGeneration").filter(isDecimal),
      historyGeneration = optString(obj, "historyGeneration").filter(isDecimal),
      plantPending = optString(obj, "plantPending"),
      plantWorkspace = optString(obj, "plantWorkspace"),
      plantProfile = optString(obj, "plantProfile"),
      plantActor = optString(obj, "plantActor"),
      palette = optString(obj, "palette").filter(s => s.length <= 32),
      filters = Try(obj.filters.asInstanceOf[js.Dynamic]).toOption.flatMap { f =>
        for
          timeMode <- optString(f, "timeMode")
        yield SavedFilters(
          excludedWorkspaces = boundedStrings(Try(f.excludedWorkspaces.asInstanceOf[js.Array[js.Any]].toList)
            .toOption.getOrElse(Nil), 64),
          excludedOutcomes = boundedStrings(Try(f.excludedOutcomes.asInstanceOf[js.Array[js.Any]].toList)
            .toOption.getOrElse(Nil), 64),
          excludedActions = boundedStrings(Try(f.excludedActions.asInstanceOf[js.Array[js.Any]].toList)
            .toOption.getOrElse(Nil), 64),
          failedOnly = optBoolean(f, "failedOnly").getOrElse(false),
          unclaimedOnly = optBoolean(f, "unclaimedOnly").getOrElse(false),
          timeMode = timeMode,
          timeFrom = optDouble(f, "timeFrom"),
          timeTo = optDouble(f, "timeTo"),
        )
      },
      multi = Try(obj.multi.asInstanceOf[js.Dynamic]).toOption.flatMap { m =>
        // New shape: pins (objects with nodeId). Legacy B1 shape (primaryId /
        // extras as bare strings) loads with conversation/rev None. EVERY
        // field is read defensively: an ABSENT key reads as undefined in JS
        // (never .length/.nonEmpty on it), and the legacy branch only runs
        // when the new shape does not resolve (e.g. primary: null).
        def pinFrom(d: js.Dynamic): Option[SavedPin] =
          for nodeId <- optString(d, "nodeId")
          yield SavedPin(
            nodeId = nodeId,
            conversationId = optString(d, "conversationId"),
            observedRev = optString(d, "observedRev").filter(isDecimal),
          )
        def pinsFrom(items: List[js.Dynamic]): List[SavedPin] =
          items.flatMap(d => pinFrom(d))
            .filter(p => p.nodeId.nonEmpty && p.nodeId.length <= 180).take(32)
        val newShape =
          for
            primary <- Try(m.primary.asInstanceOf[js.Dynamic]).toOption.flatMap(pinFrom)
            extras = pinsFrom(Try(m.extras.asInstanceOf[js.Array[js.Dynamic]].toList)
              .toOption.getOrElse(Nil))
          yield SavedMulti(Some(primary), extras)
        newShape.orElse {
          for
            primaryId <- optString(m, "primaryId")
          yield SavedMulti(
            primary = Some(SavedPin(
              primaryId,
              None,
              optString(m, "primaryRev").filter(isDecimal),
            )),
            extras = boundedStrings(Try(m.extras.asInstanceOf[js.Array[js.Any]].toList)
              .toOption.getOrElse(Nil), 32).map(id => SavedPin(id)),
          )
        }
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
      camera = state.camera.map(cam => js.Dynamic.literal(
        scale = cam.scale,
        offsetX = cam.offsetX,
        offsetY = cam.offsetY,
        stage = cam.stage,
      )).orNull,
      viewAnchor = state.viewAnchor.map(va => js.Dynamic.literal(
        anchorId = va.anchorId,
        appWorldY = va.appWorldY,
        worldTop = va.worldTop,
        visibleIds = js.Array(va.visibleIds*),
      )).orNull,
      folds = js.Array(state.folds*),
      windowGeneration = state.windowGeneration.orNull,
      historyGeneration = state.historyGeneration.orNull,
      plantPending = state.plantPending.orNull,
      plantWorkspace = state.plantWorkspace.orNull,
      plantProfile = state.plantProfile.orNull,
      plantActor = state.plantActor.orNull,
      palette = state.palette.orNull,
      filters = state.filters.map(f => js.Dynamic.literal(
        excludedWorkspaces = js.Array(f.excludedWorkspaces*),
        excludedOutcomes = js.Array(f.excludedOutcomes*),
        excludedActions = js.Array(f.excludedActions*),
        failedOnly = f.failedOnly,
        unclaimedOnly = f.unclaimedOnly,
        timeMode = f.timeMode,
        // Boxed explicitly: Option[Double].orNull yields Double | Null, which
        // is NOT a js.Any (only subtypes are); js.Any.fromDouble boxes it.
        timeFrom = f.timeFrom.map(js.Any.fromDouble).getOrElse(null),
        timeTo = f.timeTo.map(js.Any.fromDouble).getOrElse(null),
      )).orNull,
      multi = state.multi.map(m => js.Dynamic.literal(
        primary = m.primary.map(p => js.Dynamic.literal(
          nodeId = p.nodeId,
          conversationId = p.conversationId.orNull,
          observedRev = p.observedRev.orNull,
        )).orNull,
        extras = js.Array(m.extras.map(p => js.Dynamic.literal(
          nodeId = p.nodeId,
          conversationId = p.conversationId.orNull,
          observedRev = p.observedRev.orNull,
        ))*),
      )).orNull,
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
    // getItem returns String | null (undefined when storage is unavailable):
    // typeOf-string keeps ONLY real strings — never call .toString/.length on
    // the JS null/undefined of a fresh tab (fastLinkJS: fatal).
    Try(js.Dynamic.global.sessionStorage.getItem(StorageKey)).toOption
      .filter(v => js.typeOf(v) == "string")
      .map(_.asInstanceOf[String])
      .filter(s => s != "null" && s.nonEmpty)

  private def write(value: String): Unit =
    js.Dynamic.global.sessionStorage.setItem(StorageKey, value)

  private def optString(obj: js.Dynamic, key: String): Option[String] =
    // Defensive against EVERY wrong shape: an ABSENT key reads as undefined
    // (JS), a stored null/number/boolean/object is never a string. The
    // typeOf check runs BEFORE any .length/.nonEmpty/.forall — a persisted
    // shape can carry absent keys of older generations (M3-era saves lack
    // the M4/M2 keys entirely) and must load, never crash the mount.
    Try(obj.selectDynamic(key)).toOption
      .filter(v => js.typeOf(v) == "string")
      .map(_.asInstanceOf[String])
      .filter(_.nonEmpty)

  /** Finite-number guard for persisted coordinates (NaN/Inf never persist).
   *  Only ACTUAL JS numbers survive the typeOf check before the cast — a
   *  persisted string/boolean/object never reaches .isNaN/.isInfinite. */
  private def finiteDouble(obj: js.Dynamic, key: String): Option[Double] =
    Try(obj.selectDynamic(key)).toOption
      .filter(v => js.typeOf(v) == "number")
      .map(_.asInstanceOf[Double])
      .filter(d => !d.isNaN && !d.isInfinite)

  /** Optional finite double: a PERSISTED null/absent/wrong-typed stays None
   *  (never a silent 0.0 — an absent custom-range endpoint must not become a
   *  real epoch). typeOf-number BEFORE the Double cast. */
  private def optDouble(obj: js.Dynamic, key: String): Option[Double] =
    finiteDouble(obj, key)

  /** Optional boolean guard: only ACTUAL JS booleans survive; absent/null/
   *  wrong-typed values fall back to the caller's default (never a truthy
   *  string coerced into a filter toggle). */
  private def optBoolean(obj: js.Dynamic, key: String): Option[Boolean] =
    Try(obj.selectDynamic(key)).toOption
      .filter(v => js.typeOf(v) == "boolean")
      .map(_.asInstanceOf[Boolean])

  /** Bounded identifier list guard (ids only, length-capped, deduplicated —
   *  the persisted shape can never grow without bound across saves). ONLY
   *  actual bounded strings survive: list ELEMENTS of an older/wrong shape
   *  (undefined/null/numbers/objects) are dropped BEFORE .length/.nonEmpty —
   *  an undefined element would otherwise throw inside the (unguarded)
   *  filter and crash the whole mount. */
  private def boundedStrings(values: List[js.Any], max: Int): List[String] =
    values.iterator
      .filter(v => js.typeOf(v) == "string")
      .map(_.asInstanceOf[String])
      .filter(s => s.nonEmpty && s.length <= 180)
      .distinct
      .take(max)
      .toList

  /** Decimal-string guard for persisted generation counters. Defensive at
   *  the call boundary too: filter predicates receive the None placeholder
   *  under fastLinkJS short-circuits, so typeOf runs BEFORE .length/.forall
   *  (an undefined placeholder must never reach them). */
  private def isDecimal(s: String): Boolean =
    js.typeOf(s) == "string" && s.nonEmpty &&
      s.forall(c => c >= '0' && c <= '9')