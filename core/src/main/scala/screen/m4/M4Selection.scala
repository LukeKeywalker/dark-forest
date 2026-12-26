package darkforest.screen.m4

/**
 * Pure pinned multi-selection state machine (milestone 4; browser/
 * m4-controls.md §3). Mirrors the ORIGINAL selection semantics
 * (darkforest/web/static/js/forest.js `select`/`selectCanvases`/
 * `reconcileSelection`) with the M4 pin shape:
 *
 *  - a PLAIN select replaces everything with one PRIMARY row;
 *  - a CTRL/META (or keyboard/Space, or touch multi-select mode) toggle
 *    recomputes the selected SET (original rule): removing the only
 *    remaining id clears the selection; collapsing to one id promotes it to
 *    primary; several ids sit pinned with NO primary (claim stays disabled
 *    until a row is plain-selected again);
 *  - every pin captures (nodeId, CANONICAL conversationId, the ACTUAL
 *    DISPLAYED claim revision) at capture time. Surviving ids KEEP their
 *    captured pin — a newer badge, an eviction or a later projection never
 *    reinterprets it; only an explicit re-select/refresh re-captures;
 *  - a MARQUEE (via picking) replaces the selection with the picked pins
 *    (no modifier) or adds them (with modifier);
 *  - the pinned set is bounded to [[MaxPinned]] (32) entries, oldest
 *    first evicted deterministically;
 *  - selection survives eviction: ids + pins ONLY — an evicted card remains
 *    selectable by ID and an evicted pin keeps its captured values.
 *
 * M4 management commands (a later task) consume [[State.pins]] — the
 * primary first, then the insertion-ordered extras — one pin per selected
 * row; the pure machine never invents a conversation id or a revision.
 *
 * Pure: no DOM, no wire, no I/O.
 */
object M4Selection:

  /** Bound on the TOTAL pinned set (primary + extras): at most 32 pins
   *  (M4-B2 grant; the M2 window row budget is ≤499 — a pinned management
   *  selection beyond 32 is not a real selection). */
  val MaxPinned = 32

  /** One captured selection pin. `conversationId` is the CANONICAL
   *  conversation of the row (a root's; None for non-selectable rows);
   *  `observedRev` is the ACTUAL DISPLAYED claim revision as a decimal
   *  string (None for a free/unobserved row). Captured once, never
   *  silently refreshed. */
  final case class Pin(
      nodeId: String,
      conversationId: Option[String],
      observedRev: Option[String],
  )

  /** `extras` is INSERTION ORDERED (oldest first) so the bound evicts the
   *  oldest pin deterministically; the primary is never in `extras`. */
  final case class State(primary: Option[Pin] = None, extras: List[Pin] = Nil):
    require(extras.map(_.nodeId).distinct == extras.map(_.nodeId),
      "duplicate pinned id")
    require(primary.forall(p => !extras.exists(_.nodeId == p.nodeId)),
      s"primary id must not be duplicated in extras: $primary")
    require(pins.length <= MaxPinned, s"pinned set exceeds $MaxPinned")

    /** Every selected id, primary first (announcements, DOM bindings). */
    def selectedIds: List[String] =
      primary.map(_.nodeId).toList ::: extras.map(_.nodeId)

    /** The pinned set in command order (primary first) — the EXACT shape
     *  M4 management commands consume. Never reinterpreted: surviving pins
     *  keep their captured conversation/revision. */
    def pins: List[Pin] = primary.toList ::: extras

    def pinOf(id: String): Option[Pin] = pins.find(_.nodeId == id)

    def isSelected(id: String): Boolean = pins.exists(_.nodeId == id)

    def count: Int = selectedIds.length

    def isSingle: Boolean = primary.isDefined && extras.isEmpty

  val empty: State = State()

  /** A plain select: ONE primary row, no extras (original plain click). */
  def select(pin: Pin): State = State(Some(pin), Nil)

  /** Rebuild the set from an id list: EVERY surviving id keeps its captured
   *  pin ([[State.pinOf]] first — no reinterpretation on newer badges or
   *  eviction); only genuinely NEW ids take the supplied fresh pin. One
   *  remaining id promotes to primary (the captured pin travels with it);
   *  several ids sit primary-less; empty clears. Bounded to [[MaxPinned]]. */
  private def rebuild(state: State, ids: Seq[String], fresh: String => Pin): State =
    val distinct = ids.distinct.take(MaxPinned)
    def pinFor(id: String): Pin = state.pinOf(id).getOrElse(fresh(id))
    if distinct.isEmpty then empty
    else if distinct.length == 1 then State(Some(pinFor(distinct.head)), Nil)
    else State(None, distinct.map(pinFor).toList)

  /** Toggle membership of `pin` (ctrl/meta click, Space, touch multi-select
   *  mode). Original set semantics: the selected set is recomputed from
   *  scratch — removing the last id clears, collapsing to one promotes.
   *  A surviving id keeps its captured pin; the toggled id contributes its
   *  captured values when newly added. */
  def toggle(state: State, pin: Pin): State =
    val ids = state.selectedIds
    val next =
      if ids.contains(pin.nodeId) then ids.filterNot(_ == pin.nodeId)
      else ids :+ pin.nodeId
    rebuild(state, next, _ => pin)

  /** A marquee pick (pins come from hit-testing the drawn cards — the app
   *  builds ONE pin per SELECTABLE ROOT from the ACTUAL displayed record:
   *  canonical conversation + displayed revision). `add` false REPLACES
   *  (original marquee without modifier); true ADDS to the current set.
   *  Surviving pins are never reinterpreted. */
  def marquee(state: State, pins: Seq[Pin], add: Boolean): State =
    val ids =
      if add then (state.selectedIds ++ pins.map(_.nodeId)).distinct
      else pins.map(_.nodeId).distinct
    rebuild(state, ids, id => pins.find(_.nodeId == id).getOrElse(Pin(id, None, None)))

  /** Build a state from pins (restore path): one pin becomes the primary;
   *  several become primary-less multi-selection (original: `selected`
   *  clears, everything sits in `picked`). Bounded to [[MaxPinned]]. */
  def fromPins(pins: Seq[Pin]): State =
    rebuild(empty, pins.map(_.nodeId), id => pins.find(_.nodeId == id).get)

  /** Drop ids that were REMOVED server-side (explicit reconciliation, the
   *  original "The selected run is no longer available." case). EVICTION is
   *  NOT removal: an evicted card remains selectable by ID and its pin
   *  survives untouched — the app simply never calls this for eviction. */
  def reconcile(state: State, present: String => Boolean): State =
    val primary = state.primary.filter(p => present(p.nodeId))
    val extras = state.extras.filter(p => present(p.nodeId))
    if primary == state.primary && extras == state.extras then state
    else State(primary, extras)