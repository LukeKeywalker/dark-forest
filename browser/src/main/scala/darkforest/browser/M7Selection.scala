package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import darkforest.core.ViewFilter
import darkforest.screen.m4.{M4Filters, M4Selection => M4Pure}
import darkforest.wire.M2NodeRecord

/** M7 F3 — hidden-selection state machine (draft: m7-drafts/M7Selection.scala).
 *
 *  Coordinator-mandated semantics (m7-drafts/forest.md §2 + M7 record):
 *
 *   1. A selection whose pins the CURRENT filters hide stays SELECTED
 *      (never silently dropped, never retargeted). A VISIBLE named inline
 *      warning renders — ForestApp owns the markup: `role="alert"`,
 *      `[data-testid="hidden-selection"]`, aria-label naming the target,
 *      direct child of `.m6-notices` OUTSIDE the graph-clipped notice
 *      element. This controller supplies the STATE only.
 *   2. GATING IS IMMEDIATE, including the 280 ms filter debounce:
 *      `gateProvisional` predicts membership from the CURRENT rows the
 *      moment `updateFilters` runs (pre-debounce, `provisional = true`);
 *      `reconcileConfirmed` is the authoritative pass over the FRESH
 *      server window. The provisional phase is gate + announce ONLY —
 *      NO selection/model mutation during pre-confirmation debounce.
 *      Stale target-scoped dialogs are dismissed via the `onActivate`
 *      hook (ForestApp closes the management review); native
 *      filter/settings dialogs are not target-scoped and stay with the
 *      user. Deactivation clears the frozen notice slot (AT-silent).
 *   3. Prediction mirrors the SERVER-AUTHORITATIVE fields via the SHARED
 *      predicate `ViewFilter.matches` over wire rows: id / owning
 *      conversation / workspace / canvas-run type label / lower-case
 *      lifecycle status (closed haystack). Assignment `nameOf`/summary/
 *      renderer display titles are NEVER used. Every wire-vs-domain
 *      asymmetry is documented and conservative (server stays
 *      authoritative).
 *   4. FILTER MEMBERSHIP vs OFFSCREEN EVICTED (§9.3): an absent row
 *      whose last-known record still MATCHES the criteria is merely
 *      evicted — offscreen-valid, no warning, no gate. An absent row
 *      whose last-known record does NOT match is hidden. A never-seen
 *      id under active filters is `unavailable` (Clear-only — no honest
 *      "no longer available" claim without a record).
 *   5. Reveal and explicit CLEAR act on the SAME named target(s):
 *      `M7Selection.removalState` removes primary + extras by presence
 *      via the SHARED non-promoting `M4Pure.reconcile` — no toggle
 *      collapse promotion, no `onPrimaryChange`, never a silent
 *      retarget to any other node. Reveal clears filters DELIBERATELY
 *      (announced — never silent); the reveal fires at the first fresh
 *      LIVE projection that renders the pin (ForestApp owns that).
 *   6. Purge: `clear()` drops all transient state on `onM2Purged` AND
 *      the M1 `AccessRevoked` branch — revoked identities never leak.
 *      Nothing here is persisted in UiState (transient view data).
 *   7. `isHidden` is the M6Inspector seam (inspect.md §7): the hidden
 *      inspected id suppresses identity/notes/copy/pinned-bar and the
 *      F6/F7 actions. `gatesPrimary` feeds F4's `hiddenPrimary` fact.
 *
 *  Bounds (§9.4): selection-derived state (<= 32), last-known cache
 *  capped at 512 with O(1) lookup, ancestor/claim-chain guards at 64 —
 *  no unbounded maps. Pure prediction/Facts-mirror helpers are
 *  companion-level and unit-testable without a DOM.
 */
final class M7SelectionController(
    /** Announce sink: ForestApp routes to the FROZEN notice channel
     *  `setM4Notice(kind, text)` (`[data-notice="selection-hidden"]`,
     *  role="status"). Empty text deactivates the slot silently. */
    onAnnounce: (String, String) => Unit,
    /** Gate ACTIVATION hook (ForestApp dismisses stale TARGET-SCOPED
     *  dialogs — management review). Fires on the empty -> active
     *  transition only. */
    onActivate: () => Unit,
):
  import M7Selection.KnownRowsCap

  final case class State(
      hiddenIds: List[String],
      unavailableIds: List[String],
      primaryId: Option[String],
      revealable: Boolean,
      gatesPrimary: Boolean,
      /** true between the provisional gate and the confirmed reconcile. */
      provisional: Boolean,
      text: String,
  )

  private val stateVar = Var(Option.empty[State])
  /** Last-known window rows (bounded; evicted-id classification only). */
  private val knownById =
    scala.collection.mutable.LinkedHashMap.empty[String, M2NodeRecord]

  def signal: Signal[Option[State]] = stateVar.signal
  def now(): Option[State] = stateVar.now()
  def isActive: Boolean = stateVar.now().isDefined

  /** TRUE iff `id` is filter-hidden or unavailable (the M6Inspector seam
   *  + gate probe). */
  def isHidden(id: String): Boolean =
    stateVar.now().exists { s =>
      s.hiddenIds.contains(id) || s.unavailableIds.contains(id)
    }

  /** LIVE primary-gating probe (F3/F4): the CURRENT primary id is hidden
   *  or unavailable — never a stale publish-time snapshot. */
  def isPrimaryHidden(primaryId: Option[String]): Boolean =
    primaryId.exists(id => isHidden(id))

  /** Remember the freshest rows (bounded; O(window) per call, O(1)
   *  lookups afterwards). Called on every confirmed projection. */
  def remember(rows: List[M2NodeRecord]): Unit =
    if rows.nonEmpty then
      rows.foreach(r => knownById.put(r.id, r))
      // Bound: drop oldest-inserted until within cap (O(1) per drop).
      while knownById.size > KnownRowsCap do
        knownById.remove(knownById.keysIterator.next())

  /** PROVISIONAL gate — call at `updateFilters` time (pre-debounce) with
   *  the CURRENT rows: gate + announce ONLY, no selection mutation. */
  def gateProvisional(
      selectedIds: List[String],
      rows: List[M2NodeRecord],
      filters: M4Filters.State,
  ): Unit =
    M7Selection.predict(selectedIds, rows, filters, knownById.get) match
      case (hidden, unavailable) =>
        publish(hidden, unavailable, selectedIds, provisional = true)

  /** AUTHORITATIVE reconcile over the FRESH window: `fresh` = the new
   *  server rows, `previous` = the previous window rows (still available
   *  at the call site), `filters` = the CURRENT filter state (explicit
   *  parameter — HMR-safe, no shared static). */
  def reconcileConfirmed(
      selectedIds: List[String],
      fresh: List[M2NodeRecord],
      previous: List[M2NodeRecord],
      filters: M4Filters.State,
  ): Unit =
    remember(fresh)
    val previousById = previous.iterator
      .map(r => (r.id, r))
      .toMap
    M7Selection.predict(selectedIds, fresh, filters, knownById.get,
      Some(previousById)) match
      case (hidden, unavailable) =>
        publish(hidden, unavailable, selectedIds, provisional = false)

  /** Purge (onM2Purged + AccessRevoked): no revoked identity leaks. */
  def clear(): Unit =
    if stateVar.now().isDefined then onAnnounce("selection-hidden", "")
    stateVar.set(None)
    knownById.clear()

  private def publish(
      hidden: List[String],
      unavailable: List[String],
      selectedIds: List[String],
      provisional: Boolean,
  ): Unit =
    val before = stateVar.now()
    if hidden.isEmpty && unavailable.isEmpty then
      if before.isDefined then
        stateVar.set(None)
        // Clear the frozen notice slot too (no stale named text lingers
        // when the row returns without a user action); empty text is
        // silent for assistive tech.
        onAnnounce("selection-hidden", "")
    else
      val primary = selectedIds.headOption
      val gates = primary.exists(id =>
        hidden.contains(id) || unavailable.contains(id))
      val st = State(
        hiddenIds = hidden,
        unavailableIds = unavailable,
        primaryId = primary,
        revealable = hidden.nonEmpty,
        gatesPrimary = gates,
        provisional = provisional,
        text = M7Selection.warningText(hidden, unavailable),
      )
      stateVar.set(Some(st))
      val activated = before.isEmpty && hidden.nonEmpty
      // FROZEN notice kind; the VISIBLE inline warning carries the named
      // text + role=alert (ForestApp owns the element).
      onAnnounce("selection-hidden", st.text)
      if activated then onActivate()

object M7Selection:
  /** Bound on the last-known window-row cache (memory safety; §9.4). */
  val KnownRowsCap: Int = 512

  /** Non-promoting removal of `hiddenIds` from the PURE selection state:
   *  drops the ids BY PRESENCE via the shared `M4Pure.reconcile` —
   *  toggle-collapse promotion never fires, so Clear/Reveal can NEVER
   *  silently select a different node. ForestApp applies the result via
   *  `m4Sel.restore(...)` (no `onPrimaryChange` side effects). */
  def removalState(s: M4Pure.State, hiddenIds: Set[String]): M4Pure.State =
    M4Pure.reconcile(s, id => !hiddenIds.contains(id))

  /** Pure prediction: (hiddenIds, unavailableIds) for the selection.
   *  `byId` resolves an id to its last-known record (O(1) map lookup);
   *  `previousById` (optional) carries the previous window rows for
   *  eviction-vs-hidden classification. Bounded: O(|selection| x 64)
   *  guarded walks + O(1) per-id lookups — no window-wide passes. */
  def predict(
      selectedIds: List[String],
      rows: List[M2NodeRecord],
      filters: M4Filters.State,
      byId: String => Option[M2NodeRecord],
      previousById: Option[Map[String, M2NodeRecord]] = None,
  ): (List[String], List[String]) =
    if selectedIds.isEmpty || filters == M4Filters.State() then (Nil, Nil)
    else
      val nowSeconds = System.currentTimeMillis() / 1000.0
      val rowsById = rows.iterator.map(r => (r.id, r)).toMap
      val factsCache =
        scala.collection.mutable.Map.empty[String, Option[ViewFilter.Facts]]
      def factsFor(id: String): Option[ViewFilter.Facts] =
        factsCache.getOrElseUpdate(id, byId(id).map(factsOf(_, byId)))
      val hidden = scala.collection.mutable.ListBuffer.empty[String]
      val unavailable = scala.collection.mutable.ListBuffer.empty[String]
      selectedIds.foreach { id =>
        if rowsById.contains(id) then
          // Fresh window row: hidden iff NOT a criteria match (the
          // server window is authoritative).
          if !factsFor(id).exists(ViewFilter.matches(_, filters, nowSeconds)) then
            hidden += id
        else
          // Absent: classify against last-known records only (O(1) map
          // lookups; the bounded cache covers evicted rows, the previous
          // window covers cache evictions).
          val last = byId(id).orElse(previousById.flatMap(_.get(id)))
          last match
            case Some(_) =>
              // Evicted: hidden iff the last-known record does NOT match
              // the criteria; a matching record is offscreen-valid (§9.3).
              if !factsFor(id).exists(ViewFilter.matches(_, filters, nowSeconds)) then
                hidden += id
            case None =>
              unavailable += id // never seen: Clear-only, no false claim
      }
      (hidden.toList.distinct, unavailable.toList.distinct)

  /** Wire row -> server-predicate facts (pure; mirrors the SERVER's own
   *  derivation — WindowEngine `ViewFilter.Facts(...)` + `labelsOf` — with
   *  the documented conservative wire deviations). */
  def factsOf(row: M2NodeRecord, byId: String => Option[M2NodeRecord]): ViewFilter.Facts =
    val depth = math.max(0, row.depth)
    val isRoot = depth == 0
    // ONE guarded root walk shared by conversation/birth/claim resolution
    // (server parity: WindowEngine resolves the OWNING root per node).
    val rootRec = if isRoot then Some(row) else rootOf(row.id, byId)
    // Owning conversation: the wire carries it on ROOT records only; a
    // Run resolves the nearest Root ancestor's (WindowNode parity).
    val convId = row.conversation
      .orElse(rootRec.flatMap(_.conversation))
      .getOrElse("")
    // Workspace: the wire exposes it ONLY via the bounded run summary;
    // a record-less root mirrors "" (conservative: an empty workspaceId
    // never matches an exclusion substring — the server stays
    // authoritative).
    val ws = row.info.map(_.workspace).filter(_.nonEmpty).getOrElse("")
    val typeLabel = if isRoot then "canvas" else "run"
    // Status label: the wire `state` carries the coarse enum name
    // ("Growing"/"Failed"/"Settled") when enrichment did not run — exact
    // parity with the server's statusLabel; when it carries the detailed
    // outcome label, map it conservatively to the closest lifecycle name.
    val st = row.state.trim.toLowerCase
    val statusLabel = st match
      case "growing" | "failed" | "settled" => st
      case "finished" | "done" | "success"  => "settled"
      case _                                => "growing"
    val outcome = derivedOutcome(row)
    val activity = row.info.flatMap(_.activity)
    // Birth seconds: the server's TIME predicate runs over the ROOT's
    // birth (ms -> s); a run whose root is outside the window uses its
    // own born (documented conservative deviation).
    val rootSeconds = rootRec.map(r => r.born / 1000.0).getOrElse(row.born / 1000.0)
    // UNCLAIMED resolves the claim through the ROOT owner (WindowEngine
    // `claimOf(root)` parity — a run under a claimed conversation is NOT
    // unclaimed); an unknown root conservatively checks the row itself.
    val unclaimed = rootRec
      .map(r => r.claim.flatMap(_.owner).isEmpty)
      .getOrElse(row.claim.flatMap(_.owner).isEmpty)
    ViewFilter.Facts(
      id = row.id,
      conversationId = convId,
      workspaceId = ws,
      typeLabel = typeLabel,
      statusLabel = statusLabel,
      outcome = outcome,
      activity = activity,
      rootBirthSeconds = rootSeconds,
      rootUnclaimed = unclaimed,
    )

  /** Root ancestor of `id` (guard 64; None when the chain breaks or the
   *  id is already the root). */
  def rootOf(id: String, byId: String => Option[M2NodeRecord]): Option[M2NodeRecord] =
    var cur = byId(id)
    var guard = 0
    while cur.exists(_.depth != 0) && guard < 64 do
      guard += 1
      cur = cur.flatMap(_.parent).flatMap(byId)
    cur.filter(_.depth == 0)

  /** Outcome mirror of the server's `labelsOf` (NO chain walk — the
   *  server derives the outcome per record, failed-marker precedence
   *  included): an enriched row uses the RunInfo winning state clock text
   *  (RunInfo already applies rule 2: `failed` wins; default "idle"); a
   *  record-less Root mirrors its public lifecycle (Failed -> "failed",
   *  Settled -> "finished", Growing -> "unknown"); a record-less Run
   *  ALWAYS falls back to "unknown" (M4-I2 parity pin). */
  private def derivedOutcome(row: M2NodeRecord): String =
    row.info match
      case Some(info) => info.state
      case None =>
        if row.depth == 0 then
          row.state.trim.toLowerCase match
            case "failed"  => "failed"
            case "settled" => "finished"
            case _         => "unknown"
        else "unknown"

  /** Visible + aria text NAMING every hidden/unavailable target. */
  def warningText(hidden: List[String], unavailable: List[String]): String =
    val names = (hidden ++ unavailable).map(boundedId).mkString(", ")
    if hidden.isEmpty then
      s"The selected run(s) $names ${if unavailable.length == 1 then "is" else "are"} no longer available — clear the selection to continue."
    else
      val base =
        s"The selected run(s) $names ${if hidden.length == 1 then "is" else "are"} hidden by the current filters."
      if unavailable.isEmpty then base
      else s"$base The selected run(s) ${unavailable.map(boundedId).mkString(", ")} ${if unavailable.length == 1 then "is" else "are"} no longer available."

  /** Bounded, safe id text for the warning (no raw diagnostics — §1.2). */
  def boundedId(id: String): String =
    val cleaned = id.filter(c => !Character.isISOControl(c))
    if cleaned.length <= 180 then cleaned
    else
      val head = cleaned.take(90)
      val tail = cleaned.takeRight(88)
      s"$head…$tail"