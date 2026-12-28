package darkforest.browser

import com.raquo.laminar.api.L.{*, given}
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.nodes.ChildNode
import org.scalajs.dom

/**
 * M7 first wave — F4 ownership-aware claim controls (sibling of ForestApp;
 * landed per the signed-off draft m7-drafts/claim-policy.md). Pure policy
 * lives in [[M7ClaimPolicy]]; this file owns the DOM wiring ONLY.
 *
 * WHAT THIS OWNS (and only this):
 *  - the claim/action triplet of the inspector (claim, refresh-selection,
 *    release) as an OWNERSHIP-AWARE control group: the valid action is
 *    offered next to the live owner readout; invalid actions are HIDDEN *
 *    and* DISABLED — STAY MOUNTED (frozen selectors and the sibling's
 *    disabled/hidden negative probes still resolve them),
 *  - the owner readout `span.m7-claim-owner` ("Free" or the owner name,
 *    e.g. "ana", in every applicable case — adjacent to a valid control)
 *    and the stale prompt `span.m7-claim-refresh-hint`.
 *
 * IT NEVER OWNS (preserved untouched by design):
 *  - automatic creator claims (server/M3Plant — decision 2: first visible
 *    confirmed creation auto-claimed rev 1 exclusive, held until EXPLICIT
 *    release; no claims on pending/failed; no retroactive changes),
 *  - archived my-claims release (M4JobsPanel `data-action="claim-release"`
 *    — F3 sibling territory),
 *  - server authorization (the server re-checks every guard per command),
 *  - revision/pin semantics (the pinned observed revision is immutable
 *    until an explicit refresh or a deliberate re-selection; Model.settle
 *    never moves it),
 *  - teammate/reader VISIBILITY (row badges, inspector summary, authorized
 *    history, my-claims — all frozen surfaces; this group gates MUTATIONS
 *    only),
 *  - stale/refusal handling (settle/receipt/pendingResolves/refreshGate),
 *  - live updates (all rendered facts re-derive reactively via
 *    factsSignal — including the F3 hidden gate at filter-toggle time,
 *    BEFORE the 280 ms debounce).
 *
 * FROZEN SELECTORS / LABELS PRESERVED (contract §7 + e2e harnesses):
 *  - `button[data-action="claim"]`      label "Claim in DarkForest"
 *  - `button[data-action="release"]`    label "Release claim"
 *  - `button[data-action="refresh-selection"]` label "Refresh selection"
 *  - container `div.actions.m6-claim-actions`; button classes
 *    `.claim` / `.release` / `.refresh-selection`.
 *  NEW ADDITIVE selectors (sibling-test hooks, never collide):
 *  - `span.m7-claim-owner` (`data-m7-claim-owner`) — live owner readout;
 *  - `span.m7-claim-refresh-hint` (`data-m7-refresh-hint`) — stale prompt.
 *  `title` attributes carry the honest blocked reason when disabled (empty
 *  when enabled) — no false causes, no owner names.
 *
 * BEHAVIOR (see [[M7ClaimPolicy]] for the full matrix):
 *  - eligible free (pin == live revision)  -> Claim enabled; Release hidden;
 *  - self-owned (pin == live revision)     -> Release enabled; Claim hidden;
 *  - stale pin (any mismatch / no pin)     -> both closed; "Refresh
 *    selection" is the single valid action + the explicit prompt; the pin
 *    is NEVER re-captured automatically — an immutable stale pin must
 *    Refresh before any valid mutation;
 *  - teammate / reader / disconnected / refresh in flight / pending receipt
 *    / row not visible -> view only (both mutations hidden+disabled);
 *  - F3 filter-hidden primary (`hiddenPrimary`) -> ALL THREE families
 *    hidden+disabled; the visible hidden-selection alert is the surface;
 *  - after own explicit claim succeeds: badge updates (owner self, live
 *    N+1) while the pin stays N -> readout shows the actor's name, Release
 *    stays closed, the prompt directs the explicit Refresh; Refresh
 *    re-pins N+1 and Release opens (the sibling's ONE bounded
 *    "Release actionable after Refresh" enabled-wait, claims-test-fix.md
 *    §7, is exactly this ladder).
 *
 * INTEGRATION CONTRACT (the sole ForestApp integrator = M7 F3 executor,
 * m7-drafts/forest.md §3; apply order §1 slider -> §2 F3 -> §3 F4):
 *  - construct once (strict val; forest.md §3.1 with the two signed-off
 *    deltas), facts ride the LIVE projection row badge — NEVER the stale
 *    `model.nodes` fallback:
 *      new M7ClaimControls(
 *        facts = () => M7ClaimPolicy.facts(
 *          model.now(),
 *          m2Selection.now().flatMap { case (id, _) =>
 *            m2ProjectionVar.now().rows.find(_.id == id).flatMap(_.claim)
 *          },
 *          m2Selection.now().flatMap { case (id, _) =>
 *            renderRowsCache.exists(_.id == id)
 *          }.getOrElse(false),
 *          refreshGate.now().isDefined,
 *          m7PrimaryHidden),
 *        factsSignal =
 *          model.signal.combineWith(m2ProjectionVar.signal)
 *            .combineWith(refreshGate.signal)
 *            .combineWith(m7Hidden.signal).map(_ => ()),
 *        onClaim = () => submit(release = false),
 *        onRelease = () => submit(release = true),
 *        onRefresh = () => refreshSelection())
 *    Delta 1 (REQUIRED, signed off): `model.signal` MUST ride factsSignal —
 *    the resolve loop in onM2Projection applies `Model.applyResolvedTarget`
 *    (setting model.selection) AFTER `m2ProjectionVar.set` has fired, and
 *    Result/Receipt/Welcome/purge/multi-clear are model-only frames;
 *    without it the triplet stays hidden after EVERY selection until some
 *    later projection frame (indefinitely on a quiet window), and
 *    settle/pending/actor facts never refresh. Delta 2 (signed off): F3
 *    adds `m7Hidden.signal` so the provisional hidden gate fires at
 *    filter-toggle time (BEFORE the 280 ms debounce, forest.md §2.6) and
 *    the authoritative reconcile fires at the fresh window. Airstream
 *    tuplez: the chain yields a FLAT 4-tuple (the file's discipline); the
 *    map discards it.
 *  - host the group through the EXISTING `cachedControl`
 *    (`inspector:claim-actions:$includeRelease`) so element identity and
 *    focus behavior are unchanged (forest.md §3.2); the composed submit
 *    guard is forest.md §3.3: `claimGateClosed || m7PrimaryHidden ||
 *    !m7Claims.canSubmit(release)` — refresh-gate -> F3 hidden gate -> F4
 *    policy, all client-side defense in depth; server enforcement and
 *    auto-claim untouched.
 *  - sibling e2e contract (m7-drafts/claims-test-fix.md §7): hidden
 *    controls are single probes ("absent OR hidden"), never waits — this
 *    group keeps every button MOUNTED (hidden attribute) so probes resolve.
 *
 * Laminar 17.1.0 APIs used (the file's established idioms): button/span/div,
 * cls, hidden/disabled/title `<--` Signal bindings, child.text `<--`,
 * onClick, htmlAttr(name, StringAsIsCodec) for data-*, Seq[ChildNode.Base]
 * children (ForestApp's group idiom). Every `.now()` read happens INSIDE a
 * signal map body (or in the imperative canSubmit path from a click
 * handler) — all Vars are initialized there; no `Signal.now` on an
 * uninitialized signal anywhere.
 */
final class M7ClaimControls(
    facts: () => M7ClaimPolicy.Facts,
    factsSignal: Signal[Unit],
    onClaim: () => Unit,
    onRelease: () => Unit,
    onRefresh: () => Unit,
    readonly: Boolean = false,
):
  /** data-* attributes: Laminar 17 has no generated data bindings
   *  (the file's established helper). */
  private def dataAttr(name: String) = htmlAttr(name, StringAsIsCodec)

  /** Synchronous decision (defense-in-depth probe + reactive source). */
  private def decisionNow(): M7ClaimPolicy.Decision = M7ClaimPolicy.decide(facts())

  /** Reactive source: every rendered fact re-derives on each emission of
   *  factsSignal (model / projection / refresh gate / F3 hidden — the
   *  provider reads the fresh caches/Vars synchronously at emission time;
   *  they are published BEFORE the signals fire, the file's discipline). */
  private val decisionSignal: Signal[M7ClaimPolicy.Decision] =
    factsSignal.map(_ => decisionNow())

  /** Frozen: cls "claim", data-action "claim", label "Claim in DarkForest".
   *  Hidden AND disabled unless Claim is the valid action (eligible free
   *  row, fresh pin, all gates open). `title` carries the honest blocked
   *  reason only. Mounted always (disabled negative tests). */
  val claimButton: Button = button(
    cls := "claim",
    dataAttr("data-action") := "claim",
    "Claim in DarkForest",
    disabled <-- decisionSignal.map(d => readonly || !d.claimEnabled),
    hidden <-- decisionSignal.map(d => readonly || !d.claimEnabled),
    title <-- decisionSignal.map(d => d.blockedClaim.getOrElse("")),
    onClick --> ((_: dom.MouseEvent) => onClaim()),
  )

  /** Frozen: cls "refresh-selection", data-action "refresh-selection",
   *  label "Refresh selection". Enabled exactly when a selection exists AND
   *  the primary is not filter-hidden (frozen semantics + the F3 gate) —
   *  the single valid action whenever the pin is stale. Hidden AND disabled
   *  without a selection or while hidden (mounted). */
  val refreshButton: Button = button(
    cls := "refresh-selection",
    dataAttr("data-action") := "refresh-selection",
    "Refresh selection",
    disabled <-- decisionSignal.map(d => readonly || !d.refreshEnabled),
    hidden <-- decisionSignal.map(d => readonly || !d.refreshEnabled),
    title <-- decisionSignal.map(d => d.blockedRefresh.getOrElse("")),
    onClick --> ((_: dom.MouseEvent) => onRefresh()),
  )

  /** Frozen: cls "release", data-action "release", label "Release claim".
   *  Hidden AND disabled unless Release is the valid action (self-owned,
   *  fresh pin, all gates open — decision 2: claims are held until
   *  explicit release). */
  val releaseButton: Button = button(
    cls := "release",
    dataAttr("data-action") := "release",
    "Release claim",
    disabled <-- decisionSignal.map(d => readonly || !d.releaseEnabled),
    hidden <-- decisionSignal.map(d => readonly || !d.releaseEnabled),
    title <-- decisionSignal.map(d => d.blockedRelease.getOrElse("")),
    onClick --> ((_: dom.MouseEvent) => onRelease()),
  )

  /** Owner readout (NEW additive selector `.m7-claim-owner`): "Free" or the
   *  owner name (e.g. "ana") in every applicable case (Free/OwnedBySelf/
   *  OwnedByOther with a conversation), adjacent to a valid control —
   *  Refresh is valid whenever a selection exists, and with a fresh pin the
   *  valid mutation control sits beside it. Hidden while filter-hidden or
   *  without a live observation (never a guessed owner; the F3 alert is
   *  the hidden surface). */
  val ownerReadout: Span = span(
    cls := "m7-claim-owner",
    dataAttr("data-m7-claim-owner") <-- decisionSignal.map(d => d.ownerReadout.getOrElse("")),
    hidden <-- decisionSignal.map(d => readonly || d.ownerReadout.isEmpty),
    child.text <-- decisionSignal.map(d => d.ownerReadout.getOrElse("")),
  )

  /** Stale prompt (NEW additive selector `.m7-claim-refresh-hint`): shown
   *  ONLY when the immutable pin is stale and the ownership would otherwise
   *  be actionable (Free/OwnedBySelf) — an honest next step (explicit
   *  Refresh re-pin), never a false cause, never a retry directive. */
  val refreshHint: Span = span(
    cls := "m7-claim-refresh-hint",
    dataAttr("data-m7-refresh-hint") := "true",
    hidden <-- decisionSignal.map(readonly || !_.refreshPrompt),
    child.text <-- decisionSignal.map(d =>
      if d.refreshPrompt then
        "Refresh selection to re-pin the current revision before acting."
      else ""),
  )

  /** The group: frozen container class `actions m6-claim-actions`, frozen
   *  child order (claim, refresh, [release]) with the readout/hint placed
   *  between refresh and release — hidden siblings take no layout space, so
   *  the readout always sits beside the LAST visible (valid) control. The
   *  integrator hosts this through the existing `cachedControl`
   *  (`inspector:claim-actions:$includeRelease`) unchanged. */
  def actionsGroup(includeRelease: Boolean): Div =
    val buttons: Seq[ChildNode.Base] =
      Seq[ChildNode.Base](claimButton, refreshButton, ownerReadout, refreshHint) ++
        (if includeRelease then Seq[ChildNode.Base](releaseButton) else Nil)
    div(cls := "actions m6-claim-actions", buttons)

  /** Defense in depth (in addition to the `disabled`/`hidden` attributes
   *  and the integrator's composed guard): recompute the decision
   *  SYNCHRONOUSLY from the current facts and report whether the action
   *  may run at all. `release = false` -> Claim, `release = true` ->
   *  Release (matches ForestApp's `submit(release: Boolean)`). */
  def canSubmit(release: Boolean): Boolean =
    // M8 lane E: a DECLARED read-only surface offers NO claim/release action
    // (fail closed even with stale state — the buttons are hidden/disabled
    // and this gate closes the composed `submit` path).
    if readonly then false
    else
      val d = decisionNow()
      if release then d.releaseEnabled else d.claimEnabled