package darkforest.server

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import darkforest.core.{ActorId, CommandId, CreationPhase, CreationStore, CreationView, ForestId, Plant, WorkspaceId}
import darkforest.wire.{M3ClientFrame, M3Choice, M3Phase, M3Protocol, M3RejectionCode, M3ServerFrame}

/**
 * One connection's M3 conversation-creation controller (browser/m3-contract.md §8 — FROZEN
 * wire; server/m3-session.md — this slot's integration record).
 *
 * SCOPE (deliberately narrow): this class maps the `m3.*` client family onto
 * [[darkforest.core.CreationStore]] and NOTHING else. It NEVER trusts an actor or a UUID from
 * a frame (the codec refuses both keys by construction; the session actor comes from the
 * authenticated upgrade, the reservation UUID is minted HERE from `java.util.UUID`, the clock
 * is the server's). It makes no effect/grant decisions of its own — authorization, replay,
 * refusal receipts and the shared command-key space are ALL the store's job; the server only
 * maps outcomes onto the closed wire vocabulary:
 *
 *   - view present            => `m3.result` (phase from the view, `replayed` from the outcome);
 *   - view = None             => `m3.rejected {unavailable}` (no phase/uuid/reason disclosure);
 *   - [[CommandIdReuse]]      => `m3.rejected {commandIdReuse}`;
 *   - any other store error   => logged (class name only) + internal-error close (no leak).
 *
 * NEGOTIATION IS EXPLICIT: a connection owns an [[M3Negotiation]] state. Only a `m2:m3:`-prefixed
 * hello on a progressive stack whose store IS a [[CreationStore]] ever reaches
 * [[M3Session]]; [[WsSession]] emits `welcome` THEN `m2.supported` THEN exactly ONE
 * `m3.choices` (this class's [[emitChoices]], guarded once-only by the state Ref). Raw `m2:`
 * and M1 clients never construct an M3Session, so their `m3.*` frames are protocol violations
 * at the [[WsSession]] router — no capability bypass, ever.
 *
 * LIFECYCLE: every store call runs as `dbPermits.permit.use(IO.blocking(...))` behind a LAZY
 * liveness gate that re-checks the CLOSED state AFTER the permit is held — an expired or
 * terminated session NEVER spends the author's database (the M1 commands/receipts share the
 * same gate in [[WsSession]]). Outbound M3 frames carry the reserved [[M3Session.QueuedTag]]
 * slot tag so grant revocation ([[M2Session]] `accessRevokedPurge`) and connection termination
 * ([[WsSession]].terminate) DROP queued creation frames instead of leaking stale scoped data.
 *
 * REVOCATION (M3-H-R1, server/m3-session.md §4): a scoped revocation NEVER leaves stale
 * creation data on the connection. (1) A REVOKED flag plus a SMALL serialization gate orders
 * purge-vs-emission: [[onM2Purge]] (R6 routing — the M2 lostRead/lostWorkspace purge, via
 * [[WsSession]]'s `dropQueued` on the reserved [[M3Session.QueuedTag]]; shares the gate purge
 * of [[onScopeRevoked]]) sets the flag and
 * drops the queued scoped frames under the SAME gate that every disclosure-bearing emission
 * ([[emitScoped]]) takes — an in-flight emission is either queued before the purge (then
 * DROPPED by it) or suppressed after it; no stale re-add is possible. NO DB runs under the
 * gate, and once revoked, scoped M3 content is NEVER re-opened on this connection (the M1/M2
 * surface of the SAME socket is untouched). (2) A disclosure-bearing plant/status RE-READS
 * current access AFTER the blocking store call and BEFORE emission: a revocation landing
 * between the store's authorization check and the reply can NEVER emit a stale result —
 * still authorized => the ORIGINAL reservation result; access lost => closed `unavailable`
 * rejection + purge. Rejections carry NO scoped data (closed vocabulary only) and are never
 * gated, so even a revoked connection gets its closed rejection.
 *
 * M3-H-R2 additions: (1) a REVOKED-SOCKET ENTRY GUARD — once the flag is set, a new
 * plant/status NEVER reaches the store (no mutation reserved to be silently suppressed,
 * not even after a grant is restored on this socket): the closed `unavailable` rejection is
 * the only answer. (2) A PROMPT SCOPE HOOK — [[recheckAccess]], routed from [[M2Session]]'s
 * VERIFIED scope change, re-checks the ANNOUNCED choices against current access so a
 * Plant-grant-only loss (invisible to M2's lostRead/lostWorkspace purge) purges scoped state
 * immediately instead of at the next m3 frame. (3) The post-store probes and the hook are
 * FAIL-CLOSED: a failing probe is treated as access lost (sanitized exception CLASS logging).
 * The purge gate never deadlocks against termination: terminate takes NO gate, and both gate
 * sections are pure Ref/buffer steps (no DB, no blocking, no lock ordering).
 *
 * M3-H-R6 additions (post-probe revocation on a STILL-OPEN socket): a closed rejection alone
 * does NOT clear the choices in the real UI, and the revoked flag alone would disable
 * [[recheckAccess]] permanently. So a POST-PROBE revocation (in-flight plant probe lost/failed,
 * or status re-check lost/failed) marks the socket ([[onM3ProbeLost]]): the NEXT verified M2
 * scope check — [[onScopeVerified]], fired even when the grants are UNCHANGED — terminates the
 * socket ONCE (Normal). PROVENANCE: the M2 lostRead/lostWorkspace purge takes precedence
 * ([[onM2Purge]] cancels any M3 pending close — Read-revocation reset semantics stay frozen);
 * an unchanged verified scope with no mark is INERT with ZERO database work (ordinary idle
 * readers, healthy sockets and non-negotiated traffic untouched). All marks run through the
 * same purge gate: pure Ref steps, NO DB, NO authGate.
 */
final class M3Session private (
    connId: String,
    actor: ActorId,
    forestId: ForestId,
    deps: ServerDeps,
    creationStore: CreationStore,
    emitM3: M3ServerFrame => IO[Unit],
    /** [[WsSession]]'s lazy gate: false = closed or expired (an expiry ALSO terminates).
     *  Checked BEFORE the permit AND AGAIN after it is held (no DB spend on a dead session). */
    sessionLive: IO[Boolean],
    /** Drops the QUEUED scoped M3 frames (reserved tag) — run under the revocation gate. */
    dropScopedQueued: IO[Unit],
    /**
     * EXPLICIT termination callback — NEGOTIATED M3 ONLY (M3-H-R3): after the scoped purge
     * on a DETECTED loss of an announced choice (e.g. Plant-only loss with Read still valid,
     * invisible to M2's lostRead/lostWorkspace purge), the connection is ACTIVELY terminated
     * (Normal) so the idle browser FOLDS IMMEDIATELY — it must not keep displaying stale
     * choices/outcomes/UUIDs under silent suppression. The browser then reconnects,
     * re-authorizes and re-derives its choice set ([] while the grant is lost). Runs AFTER
     * the purge gate is released; terminate is a pure Ref/close transition (no DB, no
     * semaphore cycle) and takes NO authGate — no recursion into the M2 scope gate.
     */
    onM3Revoked: IO[Unit],
    onInternalError: IO[Unit],
    negotiation: Ref[IO, M3Negotiation],
    /** true once a scoped revocation landed: no scoped emission AND no new store effect on
     *  this connection, ever (the entry guard refuses BEFORE any mutation — even after a
     *  grant is later restored on this socket). */
    revoked: Ref[IO, Boolean],
    /** R6 provenance: true once the M2 lostRead/lostWorkspace purge fired on this socket. M2
     *  purge TAKES PRECEDENCE — a M2-purged socket is M2-owned (frozen Read-revocation reset
     *  semantics): no M3 pending close, and [[onScopeVerified]] stays inert. */
    m2Purged: Ref[IO, Boolean],
    /** R6: true once a POST-PROBE revocation (in-flight plant probe lost/failed, or status
     *  re-check lost/failed) suppressed scoped data on a STILL-OPEN socket. The closed
     *  rejection alone does NOT clear the choices in the real UI, so the NEXT verified M2
     *  scope check — [[onScopeVerified]], even with UNCHANGED grants — terminates this socket
     *  ONCE (Normal). */
    m3PendingClose: Ref[IO, Boolean],
    /** The `(workspace, profile)` pairs announced at hello — the set the prompt scope hook
     *  ([[recheckAccess]]) verifies against current access. */
    announcedChoices: Ref[IO, Option[List[(String, String)]]],
    /** ONE-permit gate serializing purge-vs-emission (flag read + buffer offer / flag set +
     *  queued drop). Small, fast critical sections; NO database under the gate. */
    gate: cats.effect.std.Semaphore[IO],
    /** M9 [DF-M9-LIVE-CREATE] plant sockets ONLY: the gateway session revalidation
     *  (exact current actor + expiry equality) threaded from [[WsSession]] via
     *  `ServerApp`. `None` is the frozen behavior (every other stack). When present it
     *  runs AFTER the db permit acquisition and IMMEDIATELY before every store call below
     *  — a revoked session NEVER spends the author's database nor performs any effect.
     *  The revalidation takes NO db permit and NO gate (its gateway lookup rides its own
     *  pool connection) — no pool recursion, no deadlock. ANY failure fails closed (the
     *  `None` outcome: callers emit nothing / treat it as access lost). */
    sessionRevalidate: Option[IO[Boolean]],
):

  // ------------------------------------------------------------------ negotiation

  /**
   * Exactly ONE `m3.choices` per connection (browser/m3-contract.md §1): the authorized
   * `(workspace, profile)` pairs from the store, re-sorted ascending defensively (the store
   * contract is already deterministic) and bounded to [[M3Protocol.Limits.MaxChoices]].
   * The once-only transition is atomic: a second call (impossible in practice — hello is
   * once-only — but never assumed) emits NOTHING.
   */
  def emitChoices: IO[Unit] =
    negotiation.modify {
      case M3Negotiation.NotNegotiated => (M3Negotiation.ChoicesSent, true)
      case M3Negotiation.ChoicesSent   => (M3Negotiation.ChoicesSent, false)
    }.flatMap {
      case false => IO.unit
      case true =>
        sessionLive.flatMap {
          case false => IO.unit // closed/expired at handshake: never queue content on a dead session
          case true =>
            withLiveStore(creationStore.plantChoices(actor, forestId)).flatMap {
              case None => IO.unit // session died between the gate and the permit: nothing to send
              case Some(choices) =>
                val sorted = choices
                  .map { case (workspace, profile) => M3Choice(workspace.value, profile) }
                  .sortBy(choice => (choice.workspace, choice.profile))
                  .take(M3Protocol.Limits.MaxChoices)
                // Record the ANNOUNCED set BEFORE emitting: the prompt scope hook
                // ([[recheckAccess]]) verifies it against current access.
                announcedChoices
                  .set(Some(choices.map { case (ws, profile) => (ws.value, profile) })) *>
                  // Gated emission: a revocation racing the handshake suppresses the choices.
                  emitScoped(M3ServerFrame.Choices(sorted))
            }
        }
    }

  // ------------------------------------------------------------------ frame handlers

  /**
   * `m3.plant`: reserve ONE creation. The server mints the canonical reservation UUID and
   * reads its own clock — the frame carries NEITHER (a client-supplied `actor`/`uuid` key is
   * an [[M3Codec]] strict-decode refusal by construction). The store owns the entire outcome:
   * replay, refusal receipts, the shared `(forest, actor, commandId)` key space.
   */
  def onPlant(frame: M3ClientFrame.Plant): IO[Unit] =
    val commandId = frame.commandId
    // REVOKED-SOCKET ENTRY GUARD (M3-H-R2): once scoped access was lost on this connection,
    // a NEW request NEVER reaches the store — in particular a plant NEVER reserves a
    // mutation whose result would then be silently suppressed (not even after a grant is
    // later restored on this socket). The client gets the closed `unavailable` rejection.
    revoked.get.flatMap {
      case true => emitRejection(commandId, M3RejectionCode.Unavailable)
      case false => plantFlow(frame, commandId)
    }

  private def plantFlow(frame: M3ClientFrame.Plant, commandId: String): IO[Unit] =
    withLiveStore(creationStore.plant(
      Plant(forestId, actor, CommandId(commandId), WorkspaceId(frame.workspace), frame.profile),
      java.util.UUID.randomUUID().toString,
      System.currentTimeMillis(),
    )).attempt.flatMap {
      case Right(Some(outcome)) =>
        outcome.view match
          case Some(view) =>
            // POST-STORE ACCESS RE-READ (M3-H-R1): the store call may have completed JUST
            // BEFORE a live revocation. Re-read CURRENT creation access before ANY
            // disclosure-bearing emission: still authorized => the ORIGINAL reservation
            // result; access lost => closed unavailable rejection + scoped-state purge.
            stillAuthorizedPlant(view.workspaceId.value, view.profile).flatMap {
              case true => emitScoped(resultFrame(commandId, view, outcome.replayed))
              case false =>
                // R6: post-probe loss on a STILL-OPEN socket — mark for the once-only close
                // on the next verified scope check (the rejection alone does not clear UI).
                onM3ProbeLost *> emitRejection(commandId, M3RejectionCode.Unavailable)
            }
          // None = authorization refusal / access lost: NO phase, uuid, revision or reason
          // disclosure — indistinguishable to the client (browser/m3-contract.md §3).
          case None => emitRejection(commandId, M3RejectionCode.Unavailable)
      case Right(None) =>
        IO.unit // session closed/expired after the permit: no frame on a dead session, no leak
      case Left(_: darkforest.core.CommandIdReuse) =>
        logRejection("commandIdReuse") *>
          emitRejection(commandId, M3RejectionCode.CommandIdReuse)
      case Left(err) =>
        // Unexpected store failure: log the exception CLASS only (no payload, no ids) and
        // close — never invent a phase or a second id.
        logError("plant", err) *> onInternalError
    }

  /**
   * `m3.status`: the requester's OWN command lookup (also the RECONNECT path — a mutation is
   * never blindly retried). A foreign or unknown command id yields `None` from the store:
   * `m3.rejected {unavailable}`, never a phase/uuid/reason leak.
   */
  def onStatus(frame: M3ClientFrame.Status): IO[Unit] =
    val commandId = frame.commandId
    // REVOKED-SOCKET ENTRY GUARD (M3-H-R2): same as plant — a revoked socket answers the
    // closed rejection WITHOUT any store effect (no read, no leak, no re-open).
    revoked.get.flatMap {
      case true => emitRejection(commandId, M3RejectionCode.Unavailable)
      case false => statusFlow(frame, commandId)
    }

  private def statusFlow(frame: M3ClientFrame.Status, commandId: String): IO[Unit] =
    // `withLiveStore` wraps the store's `Option[CreationView]`, so the attempt result nests:
    //   Right(Some(Some(view))) = a view;  Right(Some(None)) = unknown/foreign/lost access;
    //   Right(None)             = the session died after the permit: emit NOTHING.
    withLiveStore(creationStore.status(actor, forestId, CommandId(commandId))).attempt.flatMap {
      case Right(Some(Some(view))) =>
        // POST-STORE ACCESS RE-READ (M3-H-R1): the store re-checks access per call, so the
        // SECOND read IS the re-check — a revocation landing between the two reads can never
        // emit a stale scoped result. Still authorized => emit the FRESH view; lost => closed
        // unavailable rejection + scoped-state purge.
        stillAuthorizedStatus(view).flatMap {
          case Some(fresh) => emitScoped(resultFrame(commandId, fresh, replayed = false))
          // R6: post-probe loss on a STILL-OPEN socket — same once-only close mark as plant.
          case None => onM3ProbeLost *> emitRejection(commandId, M3RejectionCode.Unavailable)
        }
      case Right(Some(None)) =>
        emitRejection(commandId, M3RejectionCode.Unavailable)
      case Right(None) =>
        IO.unit // session closed/expired after the permit: no frame on a dead session, no leak
      case Left(err) => logError("status", err) *> onInternalError
    }

  // ------------------------------------------------------------------ store access

  /**
   * LAZY gated blocking store call: the liveness gate runs BEFORE the bounded DB permit and
   * AGAIN after it is held (a termination/expiry racing the permit must never spend the
   * author's database). M9 plant sockets ONLY: the gateway session revalidation runs AFTER
   * the permit acquisition and IMMEDIATELY before the store call — a revoked session never
   * reaches the store (no effect, no read, no frame; the outbound gate cuts the socket).
   * `call` is a SYNCHRONOUS store expression evaluated on the blocking executor. `None` =
   * the session is dead/revoked: the caller emits NOTHING.
   */
  private def withLiveStore[A](call: => A): IO[Option[A]] =
    sessionLive.flatMap {
      case false => IO.pure(None)
      case true =>
        deps.dbPermits.permit.use(_ =>
          sessionLive.flatMap {
            case false => IO.pure(None) // post-permit recheck (closed-state incl. expiry)
            case true =>
              sessionRevalidate match
                case None => IO.blocking(call).map(Some(_))
                case Some(revalidate) =>
                  // M9: no pool recursion — the revalidation owns its own pool connection
                  // and takes NO db permit/gate; ANY failure fails closed.
                  revalidate.attempt.map(_.getOrElse(false)).flatMap {
                    case false => IO.pure(None)
                    case true  => IO.blocking(call).map(Some(_))
                  }
          })
    }

  // ------------------------------------------------------------------ revocation gate (R1)

  /**
   * Current creation access probe (post-store re-read): the plant's `(workspace, profile)`
   * must STILL be among the actor's authorized choices (the Read+Plant axis the store
   * authorizes plants against). Bounded like every store call (lazy gate + permit).
   */
  private def stillAuthorizedPlant(workspace: String, profile: String): IO[Boolean] =
    withLiveStore(creationStore.plantChoices(actor, forestId)).attempt.flatMap {
      case Right(None) => IO.pure(false) // dead session: nothing is emitted anyway
      case Right(Some(choices)) =>
        IO.pure(choices.exists { case (ws, p) => ws.value == workspace && p == profile })
      case Left(err) =>
        // FAIL-CLOSED (M3-H-R2): a FAILING probe is treated as access lost — sanitized
        // exception CLASS only (logError), never the payload.
        logError("plantAccessProbe", err) *> IO.pure(false)
    }

  /** Status re-read (post-store re-read): the SECOND authorized read IS the access re-check;
   *  `None` = access lost between the two reads (the store re-checks access per call).
   *  FAIL-CLOSED: a failing re-read is treated as access lost (sanitized class logging). */
  private def stillAuthorizedStatus(view: CreationView): IO[Option[CreationView]] =
    withLiveStore(creationStore.status(actor, forestId, view.commandId)).attempt.flatMap {
      case Right(maybeView) => IO.pure(maybeView.flatten)
      case Left(err) =>
        logError("statusAccessRecheck", err) *> IO.pure(None)
    }

  /**
   * Prompt M3 access re-check on a VERIFIED M2 scope change (M3-H-R2 hook, routed from
   * [[M2Session]]'s doScopeCheck via [[WsSession]]): a Plant-grant-ONLY loss is INVISIBLE to
   * M2's lostRead/lostWorkspace purge (Read/workspace remain), so the negotiated M3 session
   * verifies its ANNOUNCED choices against current access HERE. Any announced pair no longer
   * authorized => scoped-state purge NOW (flag + queued drop): no idle scoped visibility, and
   * the revoked socket can NEVER mutate again (entry guard) even after a regrant. Bounded and
   * FAIL-CLOSED (a failing probe purges); sanitized exception CLASS logging only. NO DB under
   * the purge gate itself; the probe runs through the ordinary lazy-gated store path.
   */
  def recheckAccess: IO[Unit] =
    revoked.get.flatMap {
      case true =>
        // The M2 revocation path (lostRead/lostWorkspace purge) ALREADY purged the scoped
        // state — its reset slots/delivery are UNCHANGED by M3-H-R3: that path deliberately
        // adopts the new scope and stays open (M2 semantics), so NO additional close here.
        IO.unit
      case false =>
        announcedChoices.get.flatMap {
          case None => IO.unit // nothing announced yet: nothing to verify
          case Some(announced) =>
            withLiveStore(creationStore.plantChoices(actor, forestId)).attempt.flatMap {
              case Right(Some(current)) =>
                val currentSet = current.map { case (ws, p) => (ws.value, p) }.toSet
                if announced.exists(pair => !currentSet.contains(pair)) then
                  // LOSS OF AN ANNOUNCED CHOICE (M3-H-R3): Plant-only loss with Read still
                  // valid is INVISIBLE to M2's purge — silent suppression alone would leave
                  // the IDLE browser displaying stale choices/outcomes/UUIDs. After the
                  // scoped purge, ACTIVELY terminate (Normal): the browser folds immediately,
                  // reconnects, re-authorizes and gets [] while the grant is lost. The
                  // terminate runs AFTER the purge gate is released — pure Ref/close
                  // transition, no DB, no semaphore cycle, no recursion into the M2 gate.
                  onScopeRevoked *> onM3Revoked
                else IO.unit
              case Right(None) => IO.unit // session died: nothing is emitted anyway
              case Left(err) =>
                // FAIL-CLOSED (M3-H-R3): a FAILING probe is treated as access lost — purge +
                // terminate as well; sanitized exception CLASS only, never the payload.
                logError("recheckAccess", err) *> onScopeRevoked *> onM3Revoked
            }
        }
    }

  /**
   * Scoped-state purge (revocation): set the revoked flag and drop the QUEUED scoped frames,
   * BOTH serialized against emission through the small gate — an emission that took the gate
   * first is queued and then DROPPED here; a later one sees the flag and emits nothing. NO
   * stale re-add is possible. Idempotent; NO DB under the gate. Once this has run, scoped M3
   * content is NEVER re-opened on this connection (the M1/M2 surface is untouched).
   */
  def onScopeRevoked: IO[Unit] =
    gate.permit.use(_ => revoked.set(true) *> dropScopedQueued)

  /**
   * M2 revocation routing (Read/workspace loss — [[WsSession]] `purgeM3Scoped`): M2 purge
   * TAKES PRECEDENCE (R6). The same gate-serialized purge as [[onScopeRevoked]], PLUS the
   * provenance marks: any M3 pending post-probe close is CANCELLED (the socket is M2-owned;
   * its Read-revocation reset slots/delivery are frozen) and [[onScopeVerified]] stays inert.
   */
  def onM2Purge: IO[Unit] =
    gate.permit.use(_ =>
      revoked.set(true) *> m2Purged.set(true) *> m3PendingClose.set(false) *> dropScopedQueued)

  /**
   * POST-PROBE revocation (R6) — an in-flight plant probe lost/failed, or a status re-check
   * lost/failed, on a STILL-OPEN socket: the closed rejection alone does NOT clear the
   * choices in the real UI, so mark the socket for a once-only explicit Normal termination on
   * the NEXT verified M2 scope check — EVEN IF the grants are unchanged. M2 purge takes
   * precedence: if M2 already purged this socket (Read/workspace loss), nothing is marked
   * (M2-owned semantics frozen). Gate-serialized; pure Ref steps — NO DB, NO authGate.
   */
  def onM3ProbeLost: IO[Unit] =
    gate.permit.use(_ =>
      revoked.set(true) *>
        m2Purged.get.flatMap {
          case true  => IO.unit // M2 owns this socket: no M3 pending close
          case false => m3PendingClose.set(true)
        } *>
        dropScopedQueued)

  /**
   * VERIFIED M2 scope check callback (R6; [[M2Session]] fires it on EVERY verified check that
   * did NOT purge for lostRead/lostWorkspace — changed OR unchanged grants):
   *  - M2-purged socket: inert (frozen Read/workspace semantics);
   *  - M3 post-probe-marked socket: terminate NOW (once-only, Normal) — scope change or not;
   *    the purge already ran under the gate, so this is a pure close transition (NO DB);
   *  - otherwise: only an ACTUALLY CHANGED scope re-checks ([[recheckAccess]]); an UNCHANGED
   *    verified scope is inert with ZERO database work (ordinary idle readers and healthy
   *    sockets untouched; non-negotiated traffic never reaches this hook).
   */
  def onScopeVerified(scopeChanged: Boolean): IO[Unit] =
    m2Purged.get.flatMap {
      case true => IO.unit
      case false =>
        m3PendingClose.get.flatMap {
          case true  => onM3Revoked
          case false => if scopeChanged then recheckAccess else IO.unit
        }
    }

  /** Disclosure-bearing emission (choices/results): GATED — a revoked connection emits
   *  NOTHING scoped, ever. */
  private def emitScoped(frame: M3ServerFrame): IO[Unit] =
    gate.permit.use(_ => revoked.get.flatMap {
      case true => IO.unit
      case false => emitM3(frame)
    })

  /** Closed-vocabulary rejection: carries NO scoped data (no uuid/phase/reason text), so it
   *  is NEVER gated — even a revoked/unauthorized connection gets its closed rejection. */
  private def emitRejection(commandId: String, code: M3RejectionCode): IO[Unit] =
    emitM3(M3ServerFrame.Rejected(commandId, code))

  // ------------------------------------------------------------------ wire mapping

  /**
   * Stable result mapping (browser/m3-contract.md §3): EVERY phase carries the canonical
   * `canvas:<uuid>` (the store's `conversationId`; never re-minted) and the reserved input
   * echo. The reason passes ONLY through the closed worker/store whitelist — arbitrary
   * store text, owner identities or payload fragments are NEVER forwarded (a non-whitelisted
   * value degrades to `null`, never to raw data).
   */
  private def resultFrame(commandId: String, view: CreationView, replayed: Boolean): M3ServerFrame =
    M3ServerFrame.Result(
      commandId,
      phaseOf(view.phase),
      view.conversationId.value,
      view.workspaceId.value,
      view.profile,
      M3Session.whitelistReason(view.reason),
      replayed,
    )

  private def phaseOf(phase: CreationPhase): M3Phase = phase match
    case CreationPhase.Pending   => M3Phase.Pending
    case CreationPhase.Confirmed => M3Phase.Confirmed
    case CreationPhase.Failed    => M3Phase.Failed
    case CreationPhase.Uncertain => M3Phase.Uncertain

  // ------------------------------------------------------------------ logging (no untrusted payloads)

  private def logRejection(reason: String): IO[Unit] =
    IO(Console.err.println(s"[darkforest m3 ws] conn=$connId actor=$logActor reject=$reason"))

  private def logError(where: String, err: Throwable): IO[Unit] =
    IO(Console.err.println(s"[darkforest m3 ws] conn=$connId actor=$logActor $where failed: ${err.getClass.getSimpleName}"))

  /** M9 private-path logging discipline (plant mode ONLY): the session actor is NEVER
   *  rendered — no user data in logs on the M9 path; every other stack keeps the frozen
   *  format byte-identical. */
  private def logActor: String =
    if deps.privateRuntime.exists(_.mode == PrivateMode.Plant) then "<redacted>" else actor.value

/**
 * Explicit per-connection negotiation state (server/m3-session.md §1):
 *  - [[NotNegotiated]] — the connection has NOT earned the M3 family (no `m2:m3:` prefix,
 *    non-progressive stack, or a store without [[CreationStore]]): any `m3.*` frame is a
 *    protocol violation and NO `m3.*` frame is ever sent;
 *  - [[ChoicesSent]] — the `m2:m3:` hello was accepted on a CreationStore stack and the ONE
 *    `m3.choices` has been emitted (or the session died before it could be).
 */
private[server] enum M3Negotiation:
  case NotNegotiated, ChoicesSent

object M3Session:

  /**
   * Reserved outbound slot tag for M3 frames (server/m3-session.md §4). M3 frames ride the
   * SAME depth-bounded outbound buffer as M1/M2 traffic, tagged so that grant revocation
   * ([[M2Session]] `accessRevokedPurge`) and connection termination ([[WsSession]].terminate)
   * can DROP queued creation frames instead of leaking stale scoped data. The subId starts
   * with NUL: `WireCodec`'s `Validate.bounded` refuses control characters, so a CLIENT can
   * never forge this tag (no M1/M2 subId collision is possible), and the generation is the
   * fixed zero counter (M3 frames carry no generations).
   */
  private[server] val QueuedTag: SlotTag = SlotTag("\u0000m3", WsSession.zeroCounter)

  /**
   * Closed whitelist of terminal reason codes (server/m3-outbox.md §2 worker-settled codes +
   * the store-side `accessRevoked` cancellation). ONLY these pass onto the wire; every
   * other value degrades to `null` (the KEY stays present — browser/m3-contract.md §3). All
   * whitelisted codes are ≤ 200 chars and control-char-free by construction, so the wire
   * bound holds without a second check.
   */
  private val ReasonWhitelist: Set[String] = Set(
    "accessRevoked",      // store-side dispatch cancellation (takeWork grant recheck)
    "bindingInvalid",     // worker pre-send binding failure (definite)
    "unreachable",        // worker pre-send connect failure (definite)
    "handshakeFailed",    // synthetic handshake failure (definite)
    "unknownWorkspace",   // adapter definite refusal (passed through)
    "unknownProfile",     // adapter definite refusal (passed through)
    "uuidMismatch",       // adapter definite refusal (passed through)
    "refused",            // generic adapter refusal fallback (definite)
    "lookupUnresolved",   // ambiguous outcome that lookup could not establish (uncertain)
  )

  private def whitelistReason(reason: Option[String]): Option[String] =
    reason.filter(ReasonWhitelist.contains)

  def create(
      connId: String,
      actor: ActorId,
      forestId: ForestId,
      deps: ServerDeps,
      creationStore: CreationStore,
      emitM3: M3ServerFrame => IO[Unit],
      sessionLive: IO[Boolean],
      dropScopedQueued: IO[Unit],
      onM3Revoked: IO[Unit],
      onInternalError: IO[Unit],
      // M9 [DF-M9-LIVE-CREATE]: the gateway session revalidation is threaded ONLY into
      // plant-socket M3 sessions (WsSession passes it there); EVERY other construction
      // site keeps the frozen `None` composition byte-identical.
      sessionRevalidate: Option[IO[Boolean]] = None,
  ): IO[M3Session] =
    for
      negotiation <- Ref.of[IO, M3Negotiation](M3Negotiation.NotNegotiated)
      revoked <- Ref.of[IO, Boolean](false)
      m2Purged <- Ref.of[IO, Boolean](false)
      m3PendingClose <- Ref.of[IO, Boolean](false)
      announced <- Ref.of[IO, Option[List[(String, String)]]](None)
      gate <- cats.effect.std.Semaphore[IO](1)
    yield new M3Session(connId, actor, forestId, deps, creationStore, emitM3,
      sessionLive, dropScopedQueued, onM3Revoked, onInternalError,
      negotiation, revoked, m2Purged, m3PendingClose, announced, gate, sessionRevalidate)