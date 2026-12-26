package darkforest.browser

import darkforest.wire.*

/**
 * Client projection state for the M1 forest screen.
 *
 * Rules encoded here (browser/contract.md §4):
 *  - a selection pins the immutable observed revision; only an explicit refresh or a
 *    reselection recaptures it, and the pin survives remount/reconnect (UiState);
 *  - a historical receipt settles a pending command but never overwrites a newer badge;
 *  - frames from an older generation or another subscription are discarded before
 *    touching state; the first Opened is accepted because the requested subscription
 *    is recorded at watch() time, not at welcome time;
 *  - an authorized conversation row always carries its claim revision, free or owned;
 *    unauthorized rows carry no claim observation;
 *  - no mutation is ever retried blindly: reconnect issues lookupReceipt instead.
 */
object Model:

  final case class Selection(nodeId: String, conversationId: Option[String], observedRev: Option[Counter])

  final case class PendingCommand(commandId: String, intent: WireIntent)

  enum ConnectionState:
    case Connecting
    case Connected
    case Reconnecting(attempt: Int)
    case Disconnected
    case Refused(code: String)

  final case class State(
      connection: ConnectionState = ConnectionState.Connecting,
      actor: Option[String] = None,
      /** Layout name selected by the server at welcome time (closed DSL set). */
      layoutVersion: Option[String] = None,
      /** Seed grant vocabulary: "Read", "Claim", "Plant" (tools/engine/contract.md §5). */
      grants: Set[String] = Set.empty,
      nodes: Map[String, NodeRecord] = Map.empty,
      /** Highest claim revision seen per conversation id; badges never regress below this. */
      maxClaimRev: Map[String, Counter] = Map.empty,
      /** The subscription this client requested: (subId, generation). */
      requested: Option[(String, Counter)] = None,
      baselineComplete: Boolean = false,
      queuedPatches: List[PatchOp] = Nil,
      watermark: Option[Counter] = None,
      selection: Option[Selection] = None,
      pending: Map[String, PendingCommand] = Map.empty,
      outcomes: Map[String, (Outcome, ClaimBadge)] = Map.empty,
      /** Rendered history rows per node id, from authorized `history` frames.
       *  BOUNDED: at most [[Model.MaxHistoryNodes]] node ids (oldest evicted
       *  first, tracked by [[historyOrder]]) and at most [[MaxHistoryRowsPerNode]]
       *  rows each — an evicted selected node's page is simply re-requested. */
      historyRows: Map[String, List[HistoryRow]] = Map.empty,
      /** Insertion order of [[historyRows]] keys (oldest first). */
      historyOrder: List[String] = Nil,
      notice: Option[String] = None,
  ):
    def canClaim: Boolean = grants.contains("Claim")
    def canPlant: Boolean = grants.contains("Plant")
    def canReadHistory: Boolean = grants.contains("Read")

    /** Characterization ordering: newest born first, ties broken by id. */
    def visibleNodes: List[NodeRecord] =
      nodes.values.toList.sortBy(n => (-n.born, n.id))

  /** Bounds for the shared model maps (contract §9.4: no unbounded maps). */
  val MaxHistoryNodes = 4
  val MaxHistoryRowsPerNode = 200
  val MaxOutcomes = 128
  val MaxPending = 128

  // ------------------------------------------------------------------ frames

  def applyFrame(state: State, frame: ServerFrame): State = frame match
    case ServerFrame.Welcome(actor, _, layoutVersion, grants) =>
      state.copy(connection = ConnectionState.Connected, actor = Some(actor),
        layoutVersion = Some(layoutVersion), grants = grants.toSet)

    case ServerFrame.Refuse(code) =>
      state.copy(
        connection = ConnectionState.Refused(darkforest.screen.RefusalCode.wireKey(code)),
        notice = Some(refusalNotice(code)),
      )

    case f: ServerFrame.Opened => beginSnapshot(state, f.subId, f.generation, f.nodes)
    case f: ServerFrame.Chunk  => appendChunk(state, f.subId, f.generation, f.nodes)

    case f: ServerFrame.Ready =>
      if !isCurrent(state, f.subId, f.generation) then state
      else
        val (nodes, maxRev) = state.queuedPatches.foldLeft((state.nodes, state.maxClaimRev)) {
          case ((ns, m), op) => applyOp(ns, op, m)
        }
        state.copy(
          nodes = nodes,
          maxClaimRev = maxRev,
          baselineComplete = true,
          queuedPatches = Nil,
          watermark = Some(f.watermark),
        )

    case f: ServerFrame.Patch =>
      if !isCurrent(state, f.subId, f.generation) then state
      else if !state.baselineComplete then state.copy(queuedPatches = state.queuedPatches ++ f.operations)
      else
        val (nodes, maxRev) = f.operations.foldLeft((state.nodes, state.maxClaimRev)) {
          case ((ns, m), op) => applyOp(ns, op, m)
        }
        state.copy(nodes = nodes, maxClaimRev = maxRev, watermark = Some(f.through))

    case f: ServerFrame.Result =>
      settle(state, f.commandId, f.outcome, f.observed, Some(f.conversationId))

    case f: ServerFrame.Receipt =>
      // A historical receipt can settle a pending command but never overwrite a newer badge.
      val conversation = state.pending.get(f.commandId).flatMap {
        case PendingCommand(_, WireIntent.ClaimConversation(target)) => Some(target.conversationId)
        case PendingCommand(_, WireIntent.ReleaseClaim(target)) => Some(target.conversationId)
        case PendingCommand(_, WireIntent.HistoryRequested(_)) => None
      }
      settle(state, f.commandId, f.outcome, f.observed, conversation)

    case f: ServerFrame.ReceiptMissing =>
      state.copy(
        pending = state.pending - f.commandId,
        notice = Some(s"Command ${f.commandId} was not recorded; review before acting again. Refresh selection to re-pin the current revision before acting again."),
      )

    case f: ServerFrame.History =>
      state.pending.get(f.commandId).flatMap {
        case PendingCommand(_, WireIntent.HistoryRequested(nodeId)) => Some(nodeId)
        case _ => None
      } match
        case Some(nodeId) =>
          putHistory(state, nodeId, f.rows)
        case None => state

    case f: ServerFrame.Reset =>
      if !isCurrent(state, f.subId, f.generation) then state
      else state.copy(baselineComplete = false, nodes = Map.empty, queuedPatches = Nil,
        notice = Some(s"View reset (${darkforest.wire.ResetReason.wireKey(f.reason)}); resubscribing."))

  private def beginSnapshot(state: State, subId: String, generation: Counter,
                            nodes: List[NodeRecord]): State =
    if !isCurrent(state, subId, generation) then state
    else
      val (nodeMap, maxRev) = nodes.foldLeft((Map.empty[String, NodeRecord], state.maxClaimRev)) {
        case ((acc, m), n) => (acc + (n.id -> n), mergeRev(m, n))
      }
      state.copy(nodes = nodeMap, maxClaimRev = maxRev, baselineComplete = false, queuedPatches = Nil)

  private def appendChunk(state: State, subId: String, generation: Counter,
                          nodes: List[NodeRecord]): State =
    if !isCurrent(state, subId, generation) then state
    else
      val (nodeMap, maxRev) = nodes.foldLeft((state.nodes, state.maxClaimRev)) {
        case ((acc, m), n) => (acc + (n.id -> n), mergeRev(m, n))
      }
      state.copy(nodes = nodeMap, maxClaimRev = maxRev)

  /**
   * Discard anything that is not the subscription this client requested, at a
   * generation it has already seen. The requested subscription is recorded at
   * watch() time, so the first Opened of a fresh subscription is never rejected.
   */
  private def isCurrent(state: State, subId: String, generation: Counter): Boolean =
    state.requested match
      case Some((requestedId, requestedGen)) =>
        subId == requestedId && Counter.compare(generation, requestedGen) >= 0
      case None => false

  private def mergeRev(maxRev: Map[String, Counter], node: NodeRecord): Map[String, Counter] =
    (node.claim, node.conversation) match
      case (Some(badge), Some(cid)) =>
        maxRev.get(cid) match
          case Some(seen) if Counter.compare(seen, badge.claimRev) >= 0 => maxRev
          case _ => maxRev.updated(cid, badge.claimRev)
      case _ => maxRev

  /** Apply one patch op; returns nodes and the updated max-revision map. */
  def applyOp(nodes: Map[String, NodeRecord], op: PatchOp, maxRev: Map[String, Counter]): (Map[String, NodeRecord], Map[String, Counter]) =
    op match
      case PatchOp.Upsert(node) =>
        (nodes + (node.id -> node), mergeRev(maxRev, node))
      case PatchOp.Remove(nodeId) =>
        (nodes - nodeId, maxRev)
      case PatchOp.Claim(nodeId, owner, rev) =>
        nodes.get(nodeId) match
          case None => (nodes, maxRev)
          case Some(node) =>
            // Free is a real state of an authorized row: owner null, revision kept.
            val badge = Some(ClaimBadge(owner match
              case ClaimOwner.Unset => None
              case ClaimOwner.Owned(actor) => Some(actor), rev))
            val nextRev = node.conversation.map(cid =>
              maxRev.get(cid) match
                case Some(seen) if Counter.compare(seen, rev) >= 0 => maxRev
                case _ => maxRev.updated(cid, rev)
            ).getOrElse(maxRev)
            (nodes.updated(nodeId, node.copy(claim = badge)), nextRev)

  /**
   * Settle a pending command. When the target card is visible and the observed revision
   * in the receipt/result is older than the newest revision we have seen, the badge is
   * left untouched — a historical receipt can never regress a newer owner. Outcomes that
   * must not identify an owner (Unavailable/Blocked/RevisionExhausted) never touch the
   * badge at all.
   */
  private def settle(state: State, commandId: String, outcome: Outcome,
                     observed: ClaimBadge, conversationId: Option[String]): State =
    val target = conversationId.flatMap(cid => state.nodes.values.find(_.conversation.contains(cid)))
    val newer = conversationId.flatMap(state.maxClaimRev.get)
      .exists(seen => Counter.compare(seen, observed.claimRev) > 0)
    val nodes = (target, newer) match
      case (Some(node), false) if outcomeChangesBadge(outcome) =>
        state.nodes.updated(node.id, node.copy(claim = observedBadge(outcome, observed, node)))
      case _ => state.nodes
    state.copy(
      nodes = nodes,
      pending = state.pending - commandId,
      outcomes = boundedOutcomes(state.outcomes.updated(commandId, (outcome, observed))),
      notice = Some(outcomeNotice(outcome)),
    )

  /** Bounded outcomes map (newest retained; contract §9.4). */
  private def boundedOutcomes(
      outcomes: Map[String, (Outcome, ClaimBadge)],
  ): Map[String, (Outcome, ClaimBadge)] =
    if outcomes.size <= MaxOutcomes then outcomes
    else outcomes.take(MaxOutcomes / 2)

  /** Bounded per-node history pages: at most [[MaxHistoryNodes]] node ids
   *  (oldest evicted first) and at most [[MaxHistoryRowsPerNode]] rows each.
   *  An identical page for the current node never re-notifies (no render
   *  churn on every projection tick). */
  def putHistory(state: State, nodeId: String, rows: List[HistoryRow]): State =
    val bounded = rows.take(MaxHistoryRowsPerNode)
    if state.historyRows.get(nodeId).contains(bounded) &&
        state.historyOrder.headOption.contains(nodeId) then state
    else
      val order = (state.historyOrder.filterNot(_ == nodeId) :+ nodeId)
      val kept = if order.length <= MaxHistoryNodes then order
                 else order.takeRight(MaxHistoryNodes)
      val keptRows = kept
        .flatMap(id => state.historyRows.get(id).map(id -> _))
        .toMap
        .updated(nodeId, bounded)
      state.copy(
        historyRows = keptRows,
        historyOrder = kept,
        pending = state.pending --
          state.pending.collect {
            case (id, PendingCommand(_, WireIntent.HistoryRequested(n))) if n == nodeId => id
          },
      )

  private def outcomeChangesBadge(outcome: Outcome): Boolean = outcome match
    case Outcome.Claimed | Outcome.Released | Outcome.Unchanged | Outcome.Conflict |
         Outcome.AlreadyClaimed | Outcome.NotOwner => true
    case Outcome.Unavailable | Outcome.Blocked | Outcome.RevisionExhausted => false

  private def observedBadge(outcome: Outcome, observed: ClaimBadge, node: NodeRecord): Option[ClaimBadge] =
    outcome match
      // Release keeps the row authorized and its revision; only the owner disappears.
      case Outcome.Released => Some(ClaimBadge(None, observed.claimRev))
      case Outcome.Claimed => Some(observed)
      case Outcome.Conflict | Outcome.AlreadyClaimed | Outcome.NotOwner | Outcome.Unchanged =>
        node.claim.orElse(Some(observed))
      // Guarded by outcomeChangesBadge and unreachable; these outcomes must never
      // identify an owner, so the row keeps exactly what it had.
      case Outcome.Unavailable | Outcome.Blocked | Outcome.RevisionExhausted => node.claim

  /** M7 F13 (signed off; append-only): refusal notices gain ONLY honest
   *  next-step hints — "Refresh selection" is the explicit re-pin ladder
   *  (never a blind retry, never a false cause, never an owner name: the
   *  authorized badge is the owner surface and guarded outcomes stay
   *  owner-free). Frozen e2e substrings are preserved verbatim
   *  (`/someone else claimed/i`, `/only the owner/i`, `/claimed/i`; the
   *  generic "Claim action: $other." keeps its wire-key word, so
   *  `/released/i` and unknown keys are untouched). */
  private def outcomeNotice(outcome: Outcome): String = darkforest.wire.Outcome.wireKey(outcome) match
    case "conflict" => "Someone else claimed this conversation. The current owner is shown; review before acting again. Refresh selection to re-pin the current revision before acting again."
    case "alreadyClaimed" => "This conversation is already claimed. Refresh selection to re-pin the current revision before acting again."
    case "notOwner" => "Only the owner can perform this action. Refresh selection to review the current owner and revision before acting again."
    case "unavailable" => "This conversation is not available. Refresh selection to re-check the row before acting again."
    case "blocked" => "This conversation cannot accept the action right now. Refresh selection before acting again."
    case "revisionExhausted" => "The claim revision counter is exhausted."
    case other => s"Claim action: $other."

  private def refusalNotice(code: darkforest.screen.RefusalCode): String = code match
    case darkforest.screen.RefusalCode.ProtocolMismatch =>
      "Protocol mismatch: this build and the server disagree on the wire protocol. Reload the page to pick up the new bundle."
    case darkforest.screen.RefusalCode.Unauthenticated =>
      "Session missing or expired. Sign in again at /dark-forest/login."
    case darkforest.screen.RefusalCode.ForbiddenWorkspace =>
      "This workspace is not available for your session."
    case darkforest.screen.RefusalCode.RateLimited =>
      "Too many sessions from this peer; wait a moment and retry."
    case darkforest.screen.RefusalCode.BadRequest =>
      "The server rejected a request as malformed."

  // ------------------------------------------------------------------ subscription

  /** Record a fresh watch request; the generation must be advanced by the caller. */
  def requestSubscription(state: State, subId: String, generation: Counter): State =
    state.copy(requested = Some((subId, generation)), baselineComplete = false,
      nodes = Map.empty, queuedPatches = Nil, notice = None)

  def nextGeneration(state: State): Counter =
    state.requested match
      case Some((_, gen)) => Counter.next(gen)
      case None => Counter.of("1").get

  // ------------------------------------------------------------------ selection

  /** Capture the observed revision at selection time. Patches never move it. */
  def select(state: State, nodeId: String): State =
    state.nodes.get(nodeId).map { node =>
      state.copy(selection = Some(Selection(nodeId, node.conversation, node.claim.map(_.claimRev))),
        historyRows = state.historyRows - nodeId)
    }.getOrElse(state)

  /** The only way to move a pinned observed revision: an explicit refresh. */
  def refreshSelection(state: State): State =
    state.selection.flatMap { sel =>
      state.nodes.get(sel.nodeId).map { node =>
        state.copy(selection = Some(sel.copy(observedRev = node.claim.map(_.claimRev))))
      }
    }.getOrElse(state)

  /**
   * Restore a saved selection once its node is present. The saved pinned revision
   * wins; it is never silently recaptured from the current row.
   */
  def restoreSelection(state: State, nodeId: String, savedRev: Option[Counter]): State =
    state.nodes.get(nodeId).map { node =>
      state.copy(selection = Some(Selection(nodeId, node.conversation,
        savedRev.orElse(node.claim.map(_.claimRev)))))
    }.getOrElse(state)

  /**
   * M2 (contract §9.3): feed a RESOLVED progressive target into the SAME
   * selection/inspector/command path as M1 — never a no-op selection on a
   * missing M1 id. `nodeId` is the resolved M2 node id (the row key); `node`
   * is the retained row when the resolved target is CURRENTLY on screen;
   * `None` (the target was evicted or never rendered — a saved selection
   * restored offscreen) builds the minimal record from the resolve outcome
   * alone, so the inspector, pin and command target persist while the card
   * is offscreen. `pin` overrides the observed revision — the HMR restore
   * path passes the EXACT saved revision here (a live resolve may never
   * silently replace it); `None` pins the observed revision.
   */
  def applyResolvedTarget(
      state: State,
      nodeId: String,
      node: Option[M2NodeRecord],
      conversationId: String,
      observed: Option[ClaimBadge],
      pin: Option[Counter] = None,
  ): State =
    val rowId = node.map(_.id).getOrElse(nodeId)
    val row = node match
      case Some(n) => NodeRecord(
        id = n.id,
        born = n.born,
        state = n.state,
        parent = n.parent,
        conversation = Some(conversationId),
        assignment = n.assignment,
        badge = n.badge,
        topLevelCanvas = n.topLevelCanvas,
        claim = observed,
      )
      case None => NodeRecord(
        id = rowId,
        born = 0.0,
        state = "",
        parent = None,
        conversation = Some(conversationId),
        assignment = None,
        badge = "",
        topLevelCanvas = None,
        claim = observed,
      )
    state.copy(
      nodes = boundedNodes(state.nodes.updated(row.id, row)),
      selection = Some(Selection(row.id, Some(conversationId),
        pin.orElse(observed.map(_.claimRev)))),
      historyRows = state.historyRows - row.id,
      historyOrder = state.historyOrder.filterNot(_ == row.id),
    )

  /** Bounded resolved-target node map (contract §9.4). */
  private def boundedNodes(nodes: Map[String, NodeRecord]): Map[String, NodeRecord] =
    if nodes.size <= 256 then nodes else nodes.take(128)

  // ------------------------------------------------------------------ commands

  def submitClaim(state: State, commandId: String, release: Boolean): State =
    (for
      sel <- state.selection
      cid <- sel.conversationId
      rev <- sel.observedRev
    yield
      val intent =
        if release then WireIntent.ReleaseClaim(darkforest.screen.ObservedClaim(cid, rev.toLong))
        else WireIntent.ClaimConversation(darkforest.screen.ObservedClaim(cid, rev.toLong))
      val pending = state.pending.updated(commandId, PendingCommand(commandId, intent))
      state.copy(
        pending = if pending.size > MaxPending then pending.take(MaxPending / 2) else pending,
        outcomes = state.outcomes - commandId,
      )).getOrElse(state)

  /** M4-K1 (additive): submit a claim/release command for an EXPLICIT
   *  pinned target WITHOUT a model selection — the archived "My claims"
   *  release rides the SAME M1 claim path with the SAME receipt tracking
   *  (the row is archived/hidden, so no selection exists for it). The
   *  pinned conversation + revision are used EXACTLY as captured; the
   *  settle/receipt path ([[applyFrame]] Result/Receipt) is untouched. */
  def submitClaimForConversation(
      state: State,
      commandId: String,
      release: Boolean,
      conversationId: String,
      observedRev: Counter,
  ): State =
    val intent =
      if release then WireIntent.ReleaseClaim(
        darkforest.screen.ObservedClaim(conversationId, observedRev.toLong))
      else WireIntent.ClaimConversation(
        darkforest.screen.ObservedClaim(conversationId, observedRev.toLong))
    val pending = state.pending.updated(commandId, PendingCommand(commandId, intent))
    state.copy(
      pending = if pending.size > MaxPending then pending.take(MaxPending / 2) else pending,
      outcomes = state.outcomes - commandId,
    )

  def outstandingCommandIds(state: State): List[String] =
    state.pending.values.toList.map(_.commandId).sortBy(identity)

  // ------------------------------------------------------------------ HMR persistence

  /** Rehydrate pending commands (ids + minimal intent) after a remount. */
  def restorePending(state: State, entries: List[PendingCommand]): State =
    state.copy(pending = state.pending ++ entries.map(p => p.commandId -> p))