package darkforest.browser

import darkforest.wire.{ClaimBadge, Counter, WireIntent}

/**
 * M7 first wave — F4 PURE claim policy (sibling of ForestApp; landed with
 * [[M7ClaimControls]] per the signed-off draft m7-drafts/claim-policy.md).
 *
 * WHAT THIS IS: the closed ownership/action derivation behind the inspector
 * claim triplet — no Laminar, no socket, no I/O, no state mutation. It
 * answers ONE question from guarded inputs: which action is valid for the
 * CURRENT selection, and what honest readout belongs beside it.
 *
 * WHAT IT NEVER DOES (frozen, by design):
 *  - it never performs or retries a mutation (server enforcement is the
 *    only enforcement; Model doc: "no mutation is ever retried blindly");
 *  - it never moves the pinned observed revision (the pin is immutable
 *    until an explicit refresh or a deliberate re-selection);
 *  - it never falls back to a stale `Model.nodes` record when the LIVE M2
 *    row is missing — a missing/absent observation fails CLOSED
 *    (`NoObservation`), never guessed from the `applyResolvedTarget`
 *    minimal offscreen record;
 *  - it never identifies an owner beyond what the authorized surfaces
 *    already show (the row badge), and never asserts a cause it did not
 *    observe.
 *
 * POLICY (signed off; see m7-drafts/claim-policy.md §1):
 *  - eligible FREE row (pin == live revision)  -> Claim is the valid
 *    action; Release is INVALID there (releasing a free row is not a
 *    mutation the contract offers).
 *  - SELF-owned row (pin == live revision)     -> Release is the valid
 *    action; Claim is INVALID there (M6 decision 2: a claim is held until
 *    EXPLICIT release — no reclaim over an existing owner).
 *  - TEAMMATE-owned (or unknown actor + owner) -> view only; no invalid
 *    mutation is offered.
 *  - READER (no Claim grant) / disconnected / refresh in flight / pending
 *    receipt for this conversation / row not visible or carrying no claim
 *    observation -> view only (fail closed).
 *  - STALE pin (pinned revision != live revision, or no pinned revision)
 *    -> BOTH mutations stay closed; "Refresh selection" is the single
 *    valid action and the prompt directs the explicit re-pin. The pin is
 *    NEVER re-captured automatically.
 *  - F3 filter-hidden primary (`hiddenPrimary`, forest.md §2) -> ALL THREE
 *    families close; the visible hidden-selection alert (role=alert) is
 *    the surface; Reveal/Clear stay F3's actions.
 *  - AFTER OWN EXPLICIT CLAIM SUCCEEDS: the settle path updates the badge
 *    (owner self, live revision N+1) but the pin stays N — facts then read
 *    OwnedBySelf + stale: readout shows the actor's name, Release stays
 *    closed, the prompt directs the explicit Refresh; Refresh re-pins N+1
 *    and Release opens. (Bounded transient: the Result frame can precede
 *    the broadcast claim patch reaching the projection row — a click in
 *    that window draws the server's genuine `alreadyClaimed` refusal, an
 *    honest no-name backstop; the patch then re-arms the stale ladder.)
 */
object M7ClaimPolicy:

  /** What the CURRENT selection's live row says about ownership. */
  enum Ownership:
    /** No selection (or no conversation) — nothing is selectable here. */
    case NoSelection
    /** The row is not visible / carries no claim observation: fail closed,
     *  never guess from a stale M1-resolved record. */
    case NoObservation
    /** Authorized row, no owner (free): Claim is the valid action. */
    case Free
    /** The CURRENT actor owns the claim: Release is the valid action. */
    case OwnedBySelf
    /** Someone else owns it (or the actor is unknown): view only. */
    case OwnedByOther

  /** Everything the derivation needs — derived ONLY from these inputs.
   *  `pinnedRev` is the immutable observed pin; `liveRev` the live badge
   *  revision; a mismatch means "Refresh selection first". */
  final case class Facts(
      hasSelection: Boolean,
      hasConversation: Boolean,
      grantClaim: Boolean,
      connected: Boolean,
      actor: Option[String],
      owner: Option[String],
      pinnedRev: Option[Counter],
      liveRev: Option[Counter],
      visible: Boolean,
      refreshing: Boolean,
      pending: Boolean,
      /** M7 F3 composition (forest.md §2): the resolved PRIMARY selection
       *  is filter-hidden. All three families gate; the visible
       *  hidden-selection alert (role=alert) is the surface. */
      hiddenPrimary: Boolean,
      /** M9 lane [DF-M9-LIVE-CREATE] (ADDITIVE, default false — every
       *  frozen caller and spec is byte-identical): the RESOLVED
       *  conversation of the current selection does NOT match the loaded
       *  row's OWN conversation. The client never substitutes a cached
       *  badge or a root for a different resolved conversation: the
       *  actions FAIL CLOSED and the explicit Refresh ladder stays. */
      targetMismatch: Boolean = false,
  )

  /** The offered actions + honest readouts. `blockedClaim`/`blockedRelease`/
   *  `blockedRefresh` are reasons (tooltip/a11y) — never false causes,
   *  never owner names beyond the authorized badge surface. */
  final case class Decision(
      claimEnabled: Boolean,
      releaseEnabled: Boolean,
      refreshEnabled: Boolean,
      ownership: Ownership,
      stale: Boolean,
      /** "Free" or the owner name when a readout applies (adjacent to a
       *  valid control); None = hidden. */
      ownerReadout: Option[String],
      /** True only when the pin is stale AND the ownership would otherwise
       *  be actionable (Free/OwnedBySelf): the explicit next step is
       *  Refresh selection. */
      refreshPrompt: Boolean,
      blockedClaim: Option[String],
      blockedRelease: Option[String],
      blockedRefresh: Option[String],
  )

  /** Derive Facts from the guarded model state + the LIVE row observation.
   *
   *  `live` is the live window row's claim badge (authorized rows always
   *  carry one — free rows included: owner None, revision kept). `visible`
   *  says the row is present in the LIVE window; when it is false (or the
   *  badge is absent) ownership is UNKNOWN — callers must NOT fall back to
   *  stale `s.nodes` records here. `refreshing` is the refresh-selection
   *  gate in flight for the current selection. `hiddenPrimary` is the F3
   *  filter-hidden gate over the resolved primary (forest.md §2). */
  def facts(
      s: Model.State,
      live: Option[ClaimBadge],
      visible: Boolean,
      refreshing: Boolean,
      hiddenPrimary: Boolean,
      targetMismatch: Boolean = false,
  ): Facts =
    val sel = s.selection
    val conv = sel.flatMap(_.conversationId)
    Facts(
      hasSelection = sel.isDefined,
      hasConversation = conv.isDefined,
      grantClaim = s.canClaim,
      connected = s.connection == Model.ConnectionState.Connected,
      actor = s.actor,
      owner = if visible then live.flatMap(_.owner) else None,
      pinnedRev = sel.flatMap(_.observedRev),
      liveRev = if visible then live.map(_.claimRev) else None,
      visible = visible,
      refreshing = refreshing,
      hiddenPrimary = hiddenPrimary,
      targetMismatch = targetMismatch,
      pending = conv.exists { cid =>
        s.pending.values.exists {
          case Model.PendingCommand(_, WireIntent.ClaimConversation(t)) =>
            t.conversationId == cid
          case Model.PendingCommand(_, WireIntent.ReleaseClaim(t)) =>
            t.conversationId == cid
          case Model.PendingCommand(_, WireIntent.HistoryRequested(_)) =>
            false
        }
      },
    )

  /** Pure decision from Facts. Exhaustive ownership match; every disabled
   *  action carries the FIRST honest blocking reason in a fixed order. */
  def decide(f: Facts): Decision =
    val ownership: Ownership =
      if !f.hasConversation then Ownership.NoSelection
      else if !f.visible || f.liveRev.isEmpty then Ownership.NoObservation
      else f.owner match
        case None => Ownership.Free
        case Some(o) =>
          // actor None (pre-welcome) with an owner fails closed to
          // OwnedByOther — never guessed as self.
          if f.actor.contains(o) then Ownership.OwnedBySelf
          else Ownership.OwnedByOther

    // Base gates: a mutation can only be valid when the surface can act at
    // all (conversation, connected, grant) AND nothing is in flight
    // (refresh gate, pending receipt for THIS conversation).
    val gatesPass =
      f.hasConversation && f.connected && f.grantClaim &&
        !f.refreshing && !f.pending && !f.targetMismatch

    // Stale: the immutable pin does not match the live revision (or no pin
    // was captured) while the ownership would otherwise be actionable.
    // ANY mismatch requires an explicit Refresh — never an auto re-pin.
    val actionableOwnership =
      ownership == Ownership.Free || ownership == Ownership.OwnedBySelf
    // Hoisted (link prep): the tuple match is its own val — no infix
    // `&&`/`match` precedence ambiguity; any mismatch (or a missing pin)
    // is a stale revision.
    val differentRevision: Boolean =
      (f.pinnedRev, f.liveRev) match
        case (Some(pinned), Some(liveRev)) =>
          Counter.compare(pinned, liveRev) != 0
        case _ => true // no pinned revision: cannot act; Refresh first
    val stale = gatesPass && actionableOwnership && differentRevision

    // F3 gate: a filter-hidden primary closes ALL THREE families (the
    // visible hidden-selection alert is the surface; never act on it).
    val claimEnabled =
      gatesPass && ownership == Ownership.Free && !stale && !f.hiddenPrimary
    val releaseEnabled =
      gatesPass && ownership == Ownership.OwnedBySelf && !stale && !f.hiddenPrimary
    // Frozen semantics: Refresh is enabled exactly when a selection exists
    // (plus the F3 hidden gate).
    val refreshEnabled = f.hasSelection && !f.hiddenPrimary

    // No readout while hidden: no claim about a filter-hidden target (the
    // F3 alert names it, bounded and explicit — Reveal/Clear are F3's).
    val ownerReadout: Option[String] =
      if f.hiddenPrimary then None
      else ownership match
        case Ownership.Free => Some("Free")
        case Ownership.OwnedBySelf | Ownership.OwnedByOther => f.owner
        case Ownership.NoSelection | Ownership.NoObservation => None

    val refreshPrompt = stale && !f.hiddenPrimary

    def blocked(release: Boolean): Option[String] =
      if f.hiddenPrimary then
        Some("the selection is filter-hidden — Reveal or Clear it first")
      else if !f.hasConversation then Some("no conversation selected")
      else if !f.connected then Some("not connected to the server")
      else if !f.grantClaim then Some("this session has no Claim grant")
      else if f.refreshing then
        Some("a refresh-selection resolve is in flight for this selection")
      else if f.pending then
        Some("a claim/release receipt for this conversation is still pending")
      else if f.targetMismatch then
        Some("the resolved conversation does not match the selected row — Refresh selection first")
      else ownership match
        case Ownership.NoObservation =>
          Some("the selected row carries no live claim observation")
        case Ownership.OwnedByOther =>
          if release then Some("only the owner can release — view only")
          else Some("the conversation is owned by someone else — view only")
        case Ownership.Free =>
          if release then Some("the conversation is free — Claim is the valid action")
          else if stale then
            Some("the pinned revision differs from the live revision — Refresh selection first")
          else None
        case Ownership.OwnedBySelf =>
          if release then
            if stale then
              Some("the pinned revision differs from the live revision — Refresh selection first")
            else None
          else Some("you already own this claim — Release is the valid action")
        case Ownership.NoSelection => None // unreachable: caught above

    Decision(
      claimEnabled = claimEnabled,
      releaseEnabled = releaseEnabled,
      refreshEnabled = refreshEnabled,
      ownership = ownership,
      stale = stale,
      ownerReadout = ownerReadout,
      refreshPrompt = refreshPrompt,
      blockedClaim = if claimEnabled then None else blocked(release = false),
      blockedRelease = if releaseEnabled then None else blocked(release = true),
      blockedRefresh =
        if refreshEnabled then None
        else Some("the selection is filter-hidden — Reveal or Clear it first"),
    )