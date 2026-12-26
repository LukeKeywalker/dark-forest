package darkforest.server

import cats.effect.{IO, Ref}
import cats.effect.std.Semaphore
import cats.syntax.all.*
import darkforest.core.{
  ActorId,
  CommandId,
  CommandIdReuse,
  ConversationId,
  ForestId,
  ManageConfig,
  ManageRequest,
  ManageRequestError,
  ManagementStore,
}
import darkforest.core.ingest.EventId
import darkforest.core.management.{
  ExplanationConfig,
  ExplanationRequest,
  ExplanationRequestError,
  ExplanationStore,
  ExplanationView,
  ExplanationViewOrRefusal,
}
import darkforest.wire.{
  Counter,
  M4Capabilities,
  M4ClaimRow,
  M4ClientFrame,
  M4EvidenceItem,
  M4ExplainOutcome,
  M4ExplainReport,
  M4RejectionCode,
  M4ServerFrame,
  M4TargetResult,
}

/**
 * One connection's M4 management/explanation controller (LIVE — server/m4-contract.md; mirrors
 * the M3Session discipline of server/M3Session.scala and the live wire contract
 * wire/m4-contract.md).
 *
 * SCOPE: maps the `m4.*` client family onto [[darkforest.core.ManagementStore]] and
 * [[darkforest.core.management.ExplanationStore]] and NOTHING else. It NEVER trusts an actor
 * or a feature-switch state from a frame (the M4 codec refuses `actor`/`grant`/`enabled` keys
 * by construction; the session actor comes from the authenticated upgrade, the clock is the
 * server's). Authorization, replay, refusal receipts, the shared `(forest, actor, commandId)`
 * key space and per-target access re-authorization are ALL the stores' job; this class only
 * maps outcomes onto the closed wire vocabulary.
 *
 * GUARDS, in order, per command:
 *   1. SCOPED ENTRY GUARD — once scoped access was lost on this connection, a new command
 *      NEVER reaches the store (no mutation reserved to be silently suppressed, not even
 *      after a grant is later restored on this socket); the closed `unavailable` rejection
 *      is the only answer. TWO AXES (server/m4-contract.md §3): the FULL scope revoke
 *      (M2 lostRead/lostWorkspace purge) blocks EVERY M4 command INCLUDING `m4.myClaims`;
 *      a MANAGE-AXIS-ONLY loss (Manage-grant-ONLY revocation, detected by
 *      [[recheckManageAccess]] or a post-store manage probe) blocks the manage/explain
 *      commands ONLY — `m4.myClaims` rides the READ axis and stays available to an owner
 *      with Read (incl. archived rows) even after the Manage grant is lost. `m4.myClaims`
 *      carries NO commandId, so a blocked or unauthorized socket simply receives NOTHING
 *      (silent — no leak vector exists).
 *   2. DISABLED-BY-DEFAULT FEATURE SWITCHES — `ManageConfig` / `ExplanationConfig` are
 *      INJECTED (default disabled, fail-closed; the synthetic injections are the ONLY way to
 *      enable them, see server/m4-contract.md §2 config names). A disabled family refuses
 *      with the closed `disabled` code BEFORE any store call — no reservation, no receipt.
 *      The switches are independent of the ACTUAL grants: grant access is the actor's REAL
 *      Read+Manage membership in the SAME workspace (never a global union of grants), read
 *      through the injected EXACT-SET probes [[manageWorkspacesFor]] / [[readWorkspacesFor]]
 *      and the PER-TARGET probe [[manageTargetsAuthorized]] (production SQL in
 *      server/m4-contract.md §5; a failing probe FAILS CLOSED to "no access" / the empty
 *      set). Losing ANY announced workspace — even while OTHER Read+Manage workspaces
 *      remain — is a detectable Manage-axis loss (a Boolean any-workspace probe could NOT
 *      see it => stale scoped results).
 *   3. SESSION LIMIT — at most [[M4Session.MaxInFlightCommands]] outstanding M4 commands per
 *      connection; an overflow answers the closed `unavailable` rejection WITHOUT a store
 *      call (one connection can never pile up unbounded M4 work).
 *
 * REVOCATION / PURGE (mirrors M3Session R1/R2, server/m3-session.md §4): every
 * disclosure-bearing emission ([[emitScoped]]) takes the ONE-permit serialization gate and
 * re-checks the revoked flag INSIDE it; [[onScopeRevoked]] / [[onM2Purge]] take the SAME gate,
 * set the flag and drop the queued scoped frames under it — an in-flight emission is either
 * queued before the purge (then DROPPED) or suppressed after it; NO stale re-add is possible.
 * NO DB runs under the gate. Disclosed replies additionally PASS A POST-STORE ACCESS RE-READ
 * (the injected probes / a second authorized store read) AFTER the blocking store call and
 * BEFORE emission: a revocation landing between the store's authorization check and the reply
 * can NEVER emit a stale result — still authorized => the ORIGINAL (store-re-authorised)
 * result; access lost => scoped purge + closed rejection. The manage post-store probe
 * re-authorises the SAME TARGETS (per-conversation SQL), never a blanket any-workspace
 * check. A recheck-detected Manage-axis loss additionally TERMINATES the connection with
 * the normal-close code (M3 R3 precedent): the browser folds/reconnects and refreshes its
 * capabilities — a manage-axis loss must NOT leave a stale browser surface unnotified.
 * Closed rejections carry NO scoped data and are never gated, so even a revoked connection
 * gets its closed rejection.
 *
 * LAZY LIVENESS (mirrors server/m3-session.md §3): every store call runs as
 * `dbPermits.permit.use(IO.blocking(...))` behind a gate re-checked BEFORE the permit AND
 * AGAIN after it is held — a closed/expired session NEVER spends the author's database.
 *
 * NO PRIVATE REFUSAL DETAILS: inaccessible targets answer the store's closed per-target
 * vocabulary (`Unavailable`, never an owner identity); receipts and statuses are
 * requester-only (`None` from the store answers the generic closed `unavailable` /
 * `Unavailable` explain outcome — never a state, report or revision leak); hidden targets and
 * other actors' jobs are never disclosed; the wire NEVER grants anything (the capability
 * announcement is informational — every guard is re-checked server-side per command).
 *
 * NEGOTIATION: a connection owns an [[M4Negotiation]] state. Only an `m2:m3:m4:`-prefixed
 * hello on a progressive stack whose store implements BOTH [[ManagementStore]] and
 * [[ExplanationStore]] ever constructs an [[M4Session]]; [[WsSession]] then emits `welcome` →
 * `m2.supported` → `m3.choices` → exactly ONE `m4.capabilities` ([[emitCapabilities]],
 * guarded once-only by the negotiation Ref). Raw `m2:` clients, `m2:m3:` clients and M1
 * clients never construct one — their `m4.*` frames are protocol violations at the router.
 *
 * The WORKER side (synthetic adapters, take/settle, recovery) is [[M4Worker]], app-scoped
 * like [[CreationWorker]] — NOT per-connection. Outbound M4 frames carry the reserved
 * [[M4Session.QueuedTag]] slot tag so grant revocation and connection termination DROP
 * queued scoped frames instead of leaking stale data.
 */
final class M4Session private (
    connId: String,
    actor: ActorId,
    forestId: ForestId,
    dbPermits: Semaphore[IO],
    manageStore: ManagementStore,
    explainStore: ExplanationStore,
    emitM4: M4ServerFrame => IO[Unit],
    /** [[WsSession]]'s lazy gate: false = closed or expired (an expiry ALSO terminates). */
    sessionLive: IO[Boolean],
    /** Drops the QUEUED scoped M4 frames (reserved tag) — run under the revocation gate. */
    dropScopedQueued: IO[Unit],
    /**
     * CURRENT exact authorized workspace SET probe (fail-closed): the workspaces in which
     * the actor holds an ACTUAL `Read` + `Manage` grant pair on the SAME `(actor,
     * workspaceId)` membership in this forest — NEVER a global union across workspaces
     * (production SQL in server/m4-contract.md §5). Used for the capability announcement
     * AND the announced-set tracking: losing ANY announced workspace (even while OTHER
     * Read+Manage workspaces remain) is a detectable Manage-axis loss — a Boolean
     * ANY-workspace probe could NOT see it (stale scoped results). The integrator injects
     * a bounded, liveness-gated implementation.
     */
    manageWorkspacesFor: IO[Set[String]],
    /**
     * CURRENT per-target re-authorization probe (fail-closed): true iff EVERY listed
     * conversation currently resolves to a workspace inside the actor's exact authorized
     * set ([[manageWorkspacesFor]]). The post-store disclosure guard for manage receipts/
     * jobs: the SAME targets are re-authorised (never a blanket any-workspace check), so a
     * grant lost mid-flight can never emit a stale scoped result for a newly unauthorized
     * target.
     */
    manageTargetsAuthorized: List[String] => IO[Boolean],
    /** Current Read-membership workspace SET probe (fail-closed): gates `m4.myClaims`
     *  pre-store (non-empty) and post-store (every disclosed row's workspace must STILL be
     *  in the set — a row in a newly unauthorized workspace is never emitted). */
    readWorkspacesFor: IO[Set[String]],
    manageConfig: ManageConfig,
    explainConfig: ExplanationConfig,
    onInternalError: IO[Unit],
    negotiation: Ref[IO, M4Negotiation],
    /** true once scoped access was lost (M2 lostRead/lostWorkspace purge): NO scoped
     *  emission AND no new store effect on this connection, ever (entry guard refuses
     *  BEFORE any mutation — even after a regrant). Gates the WHOLE M4 family INCLUDING
     *  `m4.myClaims` (a Read/workspace loss silences every axis). */
    revoked: Ref[IO, Boolean],
    /** true once the MANAGE axis alone was lost (Manage-grant-ONLY loss detected by
     *  [[recheckManageAccess]] or a post-store manage probe): gates the manage/explain
     *  COMMANDS and manage disclosures ONLY — `m4.myClaims` rides the READ axis and stays
     *  available to an owner with Read (incl. archived rows) even after the Manage grant is
     *  lost (server/m4-contract.md §3). Set under the SAME gate; never cleared on this
     *  connection (a regrant does not re-open it). */
    manageRevoked: Ref[IO, Boolean],
    /** The EXACT workspace set `m4.capabilities` announced as Read+Manage-authorized
     *  (empty = never granted): the scope hook ([[recheckManageAccess]]) re-probes ONLY on
     *  that signal and compares EXACT sets — a Manage-grant-ONLY loss (ANY announced
     *  workspace, even while others remain) is invisible to M2's lostRead/lostWorkspace
     *  purge AND to M2's Read/Claim/Plant vocabulary, so this bounded probe is the ONLY
     *  detection point (server/m4-contract.md §6). */
    announcedManageWorkspaces: Ref[IO, Set[String]],
    /** Runs AFTER a recheck-detected Manage-axis loss purges: terminates the connection with
     *  the normal-close code (M3 R3 precedent) so the browser folds/reconnects and refreshes
     *  its capabilities — a manage-axis loss must NOT leave a stale browser surface with no
     *  notification. NOT run on the post-store rejection path (the closed rejection IS the
     *  notification there). */
    onM4ManageRevoked: IO[Unit],
    /** Provenance: true once the M2 lostRead/lostWorkspace purge fired on this socket. */
    m2Purged: Ref[IO, Boolean],
    /** Outstanding M4 commands on this connection (bounded by [[M4Session.MaxInFlightCommands]]). */
    inFlight: Ref[IO, Int],
    /** ONE-permit gate serializing purge-vs-emission; NO database under the gate. */
    gate: Semaphore[IO],
):

  // ------------------------------------------------------------------ negotiation

  /**
   * Exactly ONE `m4.capabilities` per negotiated connection (wire draft §1): the injected
   * switch states plus the actor's ACTUAL Read+Manage grant (probe, fail-closed). Purely
   * informational — the announcement grants NOTHING and every guard is re-checked per
   * command. The once-only transition is atomic: a second call emits NOTHING.
   */
  def emitCapabilities: IO[Unit] =
    negotiation.modify {
      case M4Negotiation.NotNegotiated   => (M4Negotiation.CapabilitiesSent, true)
      case M4Negotiation.CapabilitiesSent => (M4Negotiation.CapabilitiesSent, false)
    }.flatMap {
      case false => IO.unit
      case true =>
        sessionLive.flatMap {
          case false => IO.unit // closed/expired at handshake: never queue content on a dead session
          case true =>
            probeSet(manageWorkspacesFor, "capabilityProbe").flatMap { announced =>
              // Record the ANNOUNCED SET before emitting: the scope hook
              // ([[recheckManageAccess]]) re-probes ONLY when the announced set is
              // non-empty, and compares EXACT sets (any lost workspace is a loss).
              val granted = announced.nonEmpty
              announcedManageWorkspaces.set(announced) *>
                emitScoped(scopeBlocked)(M4ServerFrame.Capabilities(M4Capabilities(
                  manageEnabled = manageConfig.enabled,
                  manageGranted = granted,
                  explainEnabled = explainConfig.enabled,
                )))
            }
        }
    }

  // ------------------------------------------------------------------ frame handlers

  /**
   * `m4.manage`: one management batch. The server reads its own clock; the frame carries
   * NEITHER an actor NOR a switch state. The store owns the entire outcome: per-target
   * decisions, replay, refusal receipts, the shared command-key space and per-target
   * access re-authorization (including on replay).
   */
  def onManage(frame: M4ClientFrame.Manage): IO[Unit] =
    withCommandGuards(frame.commandId, manageConfig.enabled, manageBlocked) {
      val request = ManageRequest(
        forestId = forestId,
        actor = actor,
        commandId = CommandId(frame.commandId),
        action = frame.action,
        targets = frame.targets.map { t =>
          darkforest.core.ManageTarget(
            ConversationId(t.conversationId),
            Counter.toLong(t.observedRev),
          )
        },
      )
      withLiveStore(manageStore.submitManage(request, System.currentTimeMillis())).attempt.flatMap {
        case Right(Some(reply)) =>
          // POST-STORE PER-TARGET RE-AUTHORIZATION: the SAME targets are re-checked against
          // the actor's CURRENT exact authorized workspace set (revocation racing the store
          // call can never emit a stale scoped result for a newly unauthorized target; a
          // blanket any-workspace check would NOT see a single-workspace loss).
          val targetIds = frame.targets.map(_.conversationId)
          probeBool(manageTargetsAuthorized(targetIds), "manageTargetsProbe").flatMap {
            case true => emitScoped(manageBlocked)(manageResultFrame(reply))
            case false =>
              onManageAccessLost *> emitRejection(frame.commandId, M4RejectionCode.Unavailable)
          }
        case Right(None) => IO.unit // session closed/expired after the permit: emit NOTHING
        case Left(_: CommandIdReuse) =>
          emitRejection(frame.commandId, M4RejectionCode.CommandIdReuse)
        case Left(_: ManageRequestError) =>
          // Shape error (unreachable behind the strict codec): closed refusal, no detail.
          emitRejection(frame.commandId, M4RejectionCode.Unavailable)
        case Left(err) => logError("manage", err) *> onInternalError
      }
    }

  /**
   * `m4.manageStatus`: requester-only receipt lookup (also the RECONNECT path — a mutation
   * is never blindly retried). A foreign or unknown command id answers the closed
   * `unavailable` rejection; a recorded reply is re-authorised PER TARGET by the store and
   * passes the same POST-STORE PER-TARGET re-authorization as [[onManage]] before emission.
   */
  def onManageStatus(frame: M4ClientFrame.ManageStatus): IO[Unit] =
    withCommandGuards(frame.commandId, manageConfig.enabled, manageBlocked) {
      withLiveStore(manageStore.manageReceipt(actor, forestId, CommandId(frame.commandId)))
        .attempt
        .flatMap {
          // withLiveStore wraps the store's `Option[ManageReply]`, so the attempt result
          // nests: Right(Some(Some(reply))) = a receipt; Right(Some(None)) = unknown/foreign/
          // lost access; Right(None) = the session died after the permit: emit NOTHING.
          case Right(Some(Some(reply))) =>
            // POST-STORE PER-TARGET RE-AUTHORIZATION of the SAME receipt targets (the
            // store already re-authorised per target inside its transaction; this guards
            // the race window between the store call and the emission).
            val targetIds = reply.results.map(_.target.conversationId.value)
            probeBool(manageTargetsAuthorized(targetIds), "manageStatusTargetsProbe").flatMap {
              case true => emitScoped(manageBlocked)(manageResultFrame(reply))
              case false =>
                onManageAccessLost *>
                  emitRejection(frame.commandId, M4RejectionCode.Unavailable)
            }
          case Right(Some(None)) => emitRejection(frame.commandId, M4RejectionCode.Unavailable)
          case Right(None) => IO.unit
          case Left(err) => logError("manageStatus", err) *> onInternalError
        }
    }

  /**
   * `m4.myClaims`: the actor's OWN active/archived claims page (store-side keyset
   * pagination; ≤100 rows). NO commandId exists on this frame, so a revoked socket, a lost
   * Read access or a store `None` all answer SILENTLY (nothing on the wire — the silent
   * answer is itself non-disclosing). Post-store: the same Read probe runs again before
   * emission (revocation racing the read can never emit a stale page).
   */
  def onMyClaims(frame: M4ClientFrame.MyClaims): IO[Unit] =
    revoked.get.flatMap {
      case true => IO.unit // silent: no leak vector, no rejection frame exists for this type
      case false =>
        probeSet(readWorkspacesFor, "myClaimsProbe").flatMap { readWorkspaces =>
          if readWorkspaces.isEmpty then IO.unit // silent: no Read membership, nothing disclosed
          else
            val after = frame.afterConversationId.map(ConversationId(_))
            withLiveStore(manageStore.myClaims(actor, forestId, after, frame.limit)).attempt.flatMap {
              case Right(Some(claims)) =>
                // POST-STORE RE-AUTHORIZATION OF THE SAME ROWS: every disclosed row's
                // workspace must STILL be inside the actor's current Read set — a row in a
                // newly unauthorized workspace is never emitted (no blanket-any staleness),
                // and the loss itself is a full-scope loss => purge (Read axis owns claims).
                probeSet(readWorkspacesFor, "myClaimsProbePost").flatMap { current =>
                  val allAuthorized = claims.forall(c => current.contains(c.workspaceId.value))
                  if !allAuthorized then onScopeRevoked *> IO.unit
                  else
                    emitScoped(scopeBlocked)(
                      M4ServerFrame.Claims(frame.correlation, claims.map(claimRow)))
                }
              case Right(None) => IO.unit // session died after the permit: emit NOTHING
              case Left(err) => logError("myClaims", err) *> onInternalError
            }
        }
    }

  /**
   * `m4.explain`: ONE explicit bounded failure-explanation request for
   * `(conversationId, nodeId, eventSeq)`. EXPLICIT ONLY: this is the ONLY path that can
   * ever create an explanation job (the stores are request-only; nothing schedules, polls
   * or auto-retries — a corrected attempt is ALWAYS a new command). The event key is the
   * OPAQUE DECIMAL `node_events.seq` string — never a raw producer id (codec-enforced).
   */
  def onExplain(frame: M4ClientFrame.Explain): IO[Unit] =
    withCommandGuards(frame.commandId, explainConfig.enabled, scopeBlocked) {
      val request = ExplanationRequest(
        forestId = forestId,
        actor = actor,
        commandId = CommandId(frame.commandId),
        conversationId = ConversationId(frame.conversationId),
        nodeId = darkforest.core.NodeId(frame.nodeId),
        eventSeq = EventId(frame.eventSeq),
      )
      withLiveStore(explainStore.requestExplanation(request, System.currentTimeMillis()))
        .attempt
        .flatMap {
          case Right(Some(ExplanationViewOrRefusal.Job(view))) =>
            // POST-STORE ACCESS RE-READ: the second authorized status read IS the re-check
            // (the store re-authorises per call). Lost => purge + generic Unavailable.
            recheckExplainStatus(view.commandId).flatMap {
              case Some(fresh) =>
                emitScoped(scopeBlocked)(explainFrame(frame.commandId, fresh, replayed = false))
              case None =>
                // Explain access lost (Read/conversation visibility): FAIL-CLOSED full
                // scoped purge — the explanation axis rides Read, so a loss here is a
                // genuine scope loss (over-purging the manage axis is safe, never a leak).
                onScopeRevoked *> emitExplainUnavailable(frame.commandId)
            }
          case Right(Some(ExplanationViewOrRefusal.Refused(refusal, replayed))) =>
            // Private refusal receipt RESERVED by the store (idempotent, re-authorised on
            // replay). The refusal is the requester's OWN closed vocabulary — no scoped
            // data — so it is never gated (same discipline as the closed rejections).
            emitExplainRefused(frame.commandId, refusal, replayed)
          case Right(None) => IO.unit // session closed/expired after the permit: emit NOTHING
          case Left(_: CommandIdReuse) =>
            emitRejection(frame.commandId, M4RejectionCode.CommandIdReuse)
          case Left(_: ExplanationRequestError) =>
            emitRejection(frame.commandId, M4RejectionCode.Unavailable)
          case Left(err) => logError("explain", err) *> onInternalError
        }
    }

  /**
   * `m4.explainStatus`: requester-only status lookup. `None` from the store (unknown,
   * foreign, or access lost) answers the GENERIC [[M4ExplainOutcome.Unavailable]] —
   * carrying NOTHING else: no state, no report, no revision, never a leak.
   */
  def onExplainStatus(frame: M4ClientFrame.ExplainStatus): IO[Unit] =
    withCommandGuards(frame.commandId, explainConfig.enabled, scopeBlocked) {
      withLiveStore(explainStore.explanationStatus(actor, forestId, CommandId(frame.commandId)))
        .attempt
        .flatMap {
          case Right(Some(Some(view))) =>
            emitScoped(scopeBlocked)(explainFrame(frame.commandId, view, replayed = false))
          case Right(Some(None)) =>
            emitExplainUnavailable(frame.commandId)
          case Right(None) => IO.unit // session died after the permit: emit NOTHING
          case Left(err) => logError("explainStatus", err) *> onInternalError
        }
    }

  // ------------------------------------------------------------------ guard plumbing

  /**
   * The shared per-command guard stack for commandId-bearing frames: scoped entry guard
   * (closed `unavailable`, never the store — the FAMILY-SPECIFIC blocked predicate: the
   * manage family is blocked by the manage axis OR the full scope; the explain family by
   * the full scope only), disabled-by-default switch (closed `disabled`, never the store),
   * then the bounded in-flight slot. The slot is ALWAYS released (`guarantee`) — a failed
   * or cancelled command can never leak a slot.
   */
  private def withCommandGuards(
      commandId: String,
      enabled: Boolean,
      blocked: IO[Boolean],
  )(body: IO[Unit]): IO[Unit] =
    blocked.flatMap {
      case true => emitRejection(commandId, M4RejectionCode.Unavailable)
      case false =>
        if !enabled then emitRejection(commandId, M4RejectionCode.Disabled)
        else
          acquireSlot.flatMap {
            case false => emitRejection(commandId, M4RejectionCode.Unavailable)
            case true  => body.guarantee(releaseSlot)
          }
    }

  /** The manage-axis blocked predicate: the full scope revoke OR the manage-axis-only loss. */
  private def manageBlocked: IO[Boolean] =
    revoked.get.flatMap { case true => IO.pure(true); case false => manageRevoked.get }

  /** The full-scope blocked predicate (explain/myClaims/capabilities axes). */
  private def scopeBlocked: IO[Boolean] = revoked.get

  private def acquireSlot: IO[Boolean] =
    inFlight.modify { n =>
      if n >= M4Session.MaxInFlightCommands then (n, false) else (n + 1, true)
    }

  private def releaseSlot: IO[Unit] = inFlight.update(_ - 1)

  /**
   * LAZY gated blocking store call: the liveness gate runs BEFORE the bounded DB permit and
   * AGAIN after it is held (a termination/expiry racing the permit must never spend the
   * author's database). `call` is a SYNCHRONOUS store expression on the blocking executor.
   * `None` = the session is dead: the caller emits NOTHING.
   */
  private def withLiveStore[A](call: => A): IO[Option[A]] =
    sessionLive.flatMap {
      case false => IO.pure(None)
      case true =>
        dbPermits.permit.use(_ =>
          sessionLive.flatMap {
            case false => IO.pure(None) // post-permit recheck (closed-state incl. expiry)
            case true  => IO.blocking(call).map(Some(_))
          })
    }

  /** Fail-closed probe: a FAILING probe is treated as "no access" (sanitized exception
   *  CLASS logging only — never the payload). */
  private def probeBool(probe: IO[Boolean], where: String): IO[Boolean] =
    probe.attempt.flatMap {
      case Right(value) => IO.pure(value)
      case Left(err) => logError(where, err) *> IO.pure(false)
    }

  /** Fail-closed SET probe: a FAILING probe is treated as the EMPTY set (sanitized
   *  exception CLASS logging only — never the payload). */
  private def probeSet(probe: IO[Set[String]], where: String): IO[Set[String]] =
    probe.attempt.flatMap {
      case Right(value) => IO.pure(value)
      case Left(err) => logError(where, err) *> IO.pure(Set.empty)
    }

  /** Second authorized status read (post-store re-check for an explanation reply);
   *  `None` = access lost between the two reads (the store re-authorises per call).
   *  FAIL-CLOSED: a failing re-read is treated as access lost. */
  private def recheckExplainStatus(commandId: CommandId): IO[Option[ExplanationView]] =
    withLiveStore(explainStore.explanationStatus(actor, forestId, commandId)).attempt.flatMap {
      case Right(maybeView) => IO.pure(maybeView.flatten)
      case Left(err) => logError("explainStatusRecheck", err) *> IO.pure(None)
    }

  // ------------------------------------------------------------------ revocation gate

  /**
   * Manage-grant re-check on a VERIFIED M2 scope change (routed from [[WsSession]]'s
   * combined scope hook): a Manage-grant-ONLY loss is invisible to M2's lostRead/lostWorkspace
   * purge AND to M2's Read/Claim/Plant grant vocabulary (Manage is NOT in it), so this
   * bounded probe is the ONLY detection point. INERT (zero database work) when Manage was
   * never announced granted or the socket is already purged; a lost announce grant purges NOW
   * (flag + queued drop under the gate): no idle scoped visibility, and the revoked socket can
   * NEVER mutate again (entry guard) even after a regrant. FAIL-CLOSED (a failing probe is
   * treated as access lost; sanitized exception CLASS logging only). NO DB under the purge
   * gate itself; the probe is one indexed same-workspace Read+Manage query.
   */
  def recheckManageAccess: IO[Unit] =
    announcedManageWorkspaces.get.flatMap { announced =>
      if announced.isEmpty then IO.unit // Manage never announced: nothing to lose (inert, zero DB work)
      else
        manageBlocked.flatMap {
          case true => IO.unit // already purged: the entry guard owns the rest
          case false =>
            probeSet(manageWorkspacesFor, "manageRecheck").flatMap { current =>
              // EXACT set comparison: losing ANY announced workspace is a loss — even
              // while OTHER Read+Manage workspaces remain (a Boolean any-workspace probe
              // could NOT see it => stale scoped results).
              if announced.subsetOf(current) then IO.unit // every announced workspace still authorized
              else
                onManageAccessLost *>
                  onM4ManageRevoked // normal-close: the browser folds/reconnects for fresh caps
            }
        }
    }

  /**
   * Scoped-state purge (revocation): set the revoked flag and drop the QUEUED scoped
   * frames, BOTH serialized against emission through the small gate — an emission that
   * took the gate first is queued and then DROPPED here; a later one sees the flag and
   * emits nothing. NO stale re-add is possible. Idempotent; NO DB under the gate. Once
   * this has run, scoped M4 content is NEVER re-opened on this connection (the M1/M2/M3
   * surface is untouched).
   */
  def onScopeRevoked: IO[Unit] =
    gate.permit.use(_ => revoked.set(true) *> dropScopedQueued)

  /**
   * MANAGE-AXIS-ONLY purge (Manage-grant-ONLY loss — [[recheckManageAccess]] or a
   * post-store manage probe): set the manage-axis flag and drop the QUEUED scoped frames
   * under the SAME gate (no stale re-add). The full scope stays OPEN: `m4.myClaims` rides
   * the READ axis and remains available to an owner with Read (incl. archived rows) — a
   * Manage-grant loss NEVER silences the claims axis (server/m4-contract.md §3). The
   * manage/explain commands are blocked by the entry guard from now on (never re-opened on
   * this connection, even after a regrant).
   */
  def onManageAccessLost: IO[Unit] =
    gate.permit.use(_ => manageRevoked.set(true) *> dropScopedQueued)

  /**
   * M2 revocation routing (Read/workspace loss — [[WsSession]] purge routing): M2 purge
   * TAKES PRECEDENCE (frozen Read-revocation reset semantics); the same gate-serialized
   * purge plus the provenance mark.
   */
  def onM2Purge: IO[Unit] =
    gate.permit.use(_ =>
      revoked.set(true) *> m2Purged.set(true) *> dropScopedQueued)

  /** Disclosure-bearing emission: GATED by the FAMILY-SPECIFIC blocked predicate — a
   *  blocked connection emits NOTHING scoped on that axis, ever. */
  private def emitScoped(blocked: IO[Boolean])(frame: M4ServerFrame): IO[Unit] =
    gate.permit.use(_ => blocked.flatMap {
      case true => IO.unit
      case false => emitM4(frame)
    })

  /** Closed-vocabulary rejection: carries NO scoped data, so it is NEVER gated — even a
   *  revoked/unauthorized connection gets its closed rejection. */
  private def emitRejection(commandId: String, code: M4RejectionCode): IO[Unit] =
    emitM4(M4ServerFrame.Refused(commandId, code))

  // ------------------------------------------------------------------ wire mapping

  private def manageResultFrame(reply: darkforest.core.ManageReply): M4ServerFrame =
    M4ServerFrame.ManageResult(
      reply.commandId.value,
      reply.action,
      reply.replayed,
      reply.results.map { r =>
        M4TargetResult(r.target.conversationId.value, r.outcome, r.jobState)
      },
    )

  private def claimRow(claim: darkforest.core.MyClaim): M4ClaimRow =
    M4ClaimRow(
      claim.conversationId.value,
      claim.workspaceId.value,
      Counter.of(claim.claimRev.toString).getOrElse(Counter.of("0").get),
      claim.state,
    )

  private def explainFrame(
      commandId: String,
      view: ExplanationView,
      replayed: Boolean,
  ): M4ServerFrame =
    // Closed combination rule (wire draft §3): Reserved ⇒ state present; report ONLY when
    // ready. The store guarantees report presence/absence per state; defensive here.
    val report =
      if view.state == darkforest.core.management.ExplanationState.Ready then
        view.report.map(r => M4ExplainReport(r.summary, r.warnings, r.evidence.map { e =>
          M4EvidenceItem(e.eventId.value, e.excerpt)
        }))
      else None
    M4ServerFrame.ExplainResult(
      commandId,
      M4ExplainOutcome.Reserved,
      replayed,
      state = Some(view.state),
      refusal = None,
      report = report,
    )

  private def emitExplainRefused(
      commandId: String,
      refusal: darkforest.core.management.ExplanationRefusal,
      replayed: Boolean,
  ): IO[Unit] =
    emitM4(M4ServerFrame.ExplainResult(
      commandId,
      M4ExplainOutcome.Refused,
      replayed,
      state = None,
      refusal = Some(refusal),
      report = None,
    ))

  private def emitExplainUnavailable(commandId: String): IO[Unit] =
    // GENERIC: carries NOTHING else (no state, no report, no revision) — a `None` store
    // lookup never leaks.
    emitM4(M4ServerFrame.ExplainResult(
      commandId,
      M4ExplainOutcome.Unavailable,
      replayed = false,
      state = None,
      refusal = None,
      report = None,
    ))

  // ------------------------------------------------------------------ logging (no untrusted payloads)

  private def logError(where: String, err: Throwable): IO[Unit] =
    IO(Console.err.println(
      s"[darkforest m4 ws] conn=$connId actor=${actor.value} $where failed: ${err.getClass.getSimpleName}"))

/**
 * Explicit per-connection negotiation state (server/m4-contract.md §3):
 *  - [[NotNegotiated]] — the connection has NOT earned the M4 family (no `m2:m3:m4:` prefix,
 *    non-progressive stack, or a store without BOTH algebras): any `m4.*` frame is a
 *    protocol violation and NO `m4.*` frame is ever sent;
 *  - [[CapabilitiesSent]] — the hello was accepted and the ONE `m4.capabilities` has been
 *    emitted (or the session died before it could be).
 */
private[server] enum M4Negotiation:
  case NotNegotiated, CapabilitiesSent

object M4Session:

  /** Session limit: at most this many outstanding M4 commands per connection; an overflow
   *  answers the closed `unavailable` rejection WITHOUT a store call. */
  val MaxInFlightCommands: Int = 4

  /**
   * Reserved outbound slot tag for M4 frames (server/m4-contract.md §6). M4 frames ride the
   * SAME depth-bounded outbound buffer as M1/M2/M3 traffic, tagged so that grant revocation
   * and connection termination can DROP queued scoped frames instead of leaking stale data.
   * The subId starts with NUL: `WireCodec`'s `Validate.bounded` refuses control characters,
   * so a CLIENT can never forge this tag (no M1/M2/M3 subId collision is possible).
   */
  private[server] val QueuedTag: SlotTag = SlotTag("\u0000m4", WsSession.zeroCounter)

  def create(
      connId: String,
      actor: ActorId,
      forestId: ForestId,
      dbPermits: Semaphore[IO],
      manageStore: ManagementStore,
      explainStore: ExplanationStore,
      emitM4: M4ServerFrame => IO[Unit],
      sessionLive: IO[Boolean],
      dropScopedQueued: IO[Unit],
      manageWorkspacesFor: IO[Set[String]],
      manageTargetsAuthorized: List[String] => IO[Boolean],
      readWorkspacesFor: IO[Set[String]],
      manageConfig: ManageConfig,
      explainConfig: ExplanationConfig,
      onInternalError: IO[Unit],
      onM4ManageRevoked: IO[Unit],
  ): IO[M4Session] =
    for
      negotiation <- Ref.of[IO, M4Negotiation](M4Negotiation.NotNegotiated)
      revoked <- Ref.of[IO, Boolean](false)
      manageRevoked <- Ref.of[IO, Boolean](false)
      announcedManageWorkspaces <- Ref.of[IO, Set[String]](Set.empty)
      m2Purged <- Ref.of[IO, Boolean](false)
      inFlight <- Ref.of[IO, Int](0)
      gate <- Semaphore[IO](1)
    yield new M4Session(connId, actor, forestId, dbPermits, manageStore, explainStore,
      emitM4, sessionLive, dropScopedQueued, manageWorkspacesFor, manageTargetsAuthorized,
      readWorkspacesFor, manageConfig, explainConfig, onInternalError,
      negotiation, revoked, manageRevoked, announcedManageWorkspaces, onM4ManageRevoked,
      m2Purged, inFlight, gate)
