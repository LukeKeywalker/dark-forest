package darkforest.browser

import darkforest.wire.*
import darkforest.wire.m3.M3Session
import scala.scalajs.js.timers.{clearInterval, setInterval, SetIntervalHandle}

/**
 * The M3 Plant socket/timer driver (browser/m3-contract.md §4 — FROZEN;
 * M3-G-R1 correction).
 *
 * ALL pure transitions live in [[darkforest.wire.m3.M3Session]] (cross-built,
 * transition-guard tested on JVM + JS); this class is the thin side that
 * owns the socket, the ONE bounded poll timer and the render publishing —
 * exactly the M2Stream/M2Projection split.
 *
 * Session discipline (the R1 review corrections):
 *  - the timer exists ONLY while `State.polling` (a command pending in an
 *    OPEN session) — it is stopped on every transition that clears polling
 *    (settle, rejection, session loss, purge, dispose), so a frame can never
 *    be sent on a closed/non-OPEN socket;
 *  - the driver re-publishes AFTER the timer sync (the derived `polling`
 *    flag the view reads is never stale);
 *  - `sessionLost` (socket loss / refusal / fatal auth loss) folds the form,
 *    clears the display (including the canonical id) and the plant notice;
 *    ONLY the pending command + actor-bound drafts survive ([[M3Session]]);
 *  - `welcome(actor)` re-binds the session: a DIFFERENT actor purges
 *    everything (no prior id leaks across a re-auth, incl. saved state —
 *    the driver's restore binds `pendingActor` and the machine purges on
 *    mismatch);
 *  - the immediate status lookup fires EXACTLY ONCE per session (the pure
 *    machine's `lookupSent` guard — welcome + choices can never double it);
 *  - the driver never sends while `sessionOpen` is false.
 */
final class M3Plant(
    send: M3ClientFrame => Unit,
    onState: M3Plant.State => Unit,
    onNotice: (String, Option[String]) => Unit,
    commandIdFactory: () => String,
):
  import M3Plant.*

  private var state: M3Session.State = M3Session.initial
  private var pollTimer: SetIntervalHandle = null
  private var disposed = false
  /** The last plant notice kind, so a session loss can clear IT only. */
  private var lastNotice: Option[String] = None

  def currentState: M3Session.State = state

  /** `welcome`: re-bind the session actor (pure machine decides purge vs
   *  resume); then sync the timer and publish. */
  def onWelcome(actor: String): Unit =
    if !disposed then
      val (next, reply) = M3Session.welcome(state, actor)
      apply(next, reply)

  /** Socket loss / refusal / fatal auth loss: stop polling, fold the form,
   *  clear the display + plant notice. Pending + drafts are actor-bound and
   *  survive (the machine keeps them). */
  def sessionLost(): Unit =
    if !disposed then
      apply(M3Session.sessionLost(state), M3Session.Reply())
      if lastNotice.contains("plant") then onNotice("", None)
      lastNotice = None

  /** Full purge (access revoked / m2 reset): everything clears — state AND the
   *  displayed plant notice (M3-G-R4: mirror `sessionLost` so the M1-path
   *  `Reset(accessRevoked)` — which does not overwrite the notice like the M2
   *  `onM2Purged` "revoked" notice does — never leaves a stale "Plant
   *  confirmed: canvas:…" announcement behind a folded, revoked form). */
  def purge(): Unit =
    if !disposed then
      apply(M3Session.purge(state), M3Session.Reply())
      if lastNotice.contains("plant") then onNotice("", None)
      lastNotice = None

  /** Restore persisted state (HMR remount / server restart): the pending
   *  command is bound to its ORIGINAL actor; a welcome with a different
   *  actor purges it (the machine's rule) — the lookup never replants. */
  def restore(savedPending: Option[String], savedWorkspace: Option[String],
              savedProfile: Option[String], savedActor: Option[String]): Unit =
    if !disposed then
      state = state.copy(
        pending = savedPending,
        pendingActor = savedActor,
        workspace = savedWorkspace,
        profile = savedProfile,
      )
      publish()
      if savedPending.isDefined then notice("restored", None)

  def submit(): Unit =
    if !disposed then
      val (next, reply) = M3Session.submit(state, commandIdFactory())
      apply(next, reply)

  def selectWorkspace(ws: String): Unit =
    if !disposed then apply(M3Session.selectWorkspace(state, ws), M3Session.Reply())

  def selectProfile(p: String): Unit =
    if !disposed then apply(M3Session.selectProfile(state, p), M3Session.Reply())

  /** One decoded M3 server frame (the socket routes `m3.*` here). */
  def handleFrame(frame: M3ServerFrame): Unit =
    if !disposed then
      val (next, reply) = M3Session.frame(state, frame)
      apply(next, reply)

  /** M9 only: an uncertain effect can still be established by the worker.
   *  Reopen only this actor's status lookup, never issue a second Plant. */
  def recheckStatus(): Unit =
    if !disposed && state.sessionOpen && state.negotiated && state.pending.isEmpty && state.actor.nonEmpty then
      state.settled.filter(_.phase == M3Phase.Uncertain).foreach { last =>
        val id = last.commandId
        apply(state.copy(pending = Some(id), pendingActor = state.actor, lookupSent = true,
          settledIds = state.settledIds - id), M3Session.Reply(out = List(M3ClientFrame.Status(id))))
      }

  def dispose(): Unit =
    if !disposed then
      stopPolling()
      disposed = true

  // ------------------------------------------------------------------ internals

  /** Apply one transition: send the outbound frames (only while the session
   *  is open — never on a closed/non-OPEN socket), sync the timer, announce,
   *  THEN publish (the derived polling flag is never stale). */
  private def apply(next: M3Session.State, reply: M3Session.Reply): Unit =
    state = next
    if state.sessionOpen then reply.out.foreach(send)
    // A closed session never sends (no frame rides a closed/non-OPEN socket).
    syncTimer()
    reply.notices.foreach { case (kind, canvasId) => notice(kind, canvasId) }
    publish()

  private def notice(kind: String, canvasId: Option[String]): Unit =
    if kind.nonEmpty then
      lastNotice = Some("plant")
      onNotice(kind, canvasId)

  /** The timer exists ONLY while polling (pending in an open session). */
  private def syncTimer(): Unit =
    if state.polling then startPolling() else stopPolling()

  private def startPolling(): Unit =
    if pollTimer == null && !disposed then
      pollTimer = setInterval(StatusPollMillis) {
        // Bounded cadence; the timer only ever exists while a command is
        // pending in an OPEN session. The pure state is re-read each tick;
        // a settle/reject/session-loss transition stops it before the next
        // tick can fire.
        state match
          case s if s.polling =>
            s.pending.foreach(cid => if s.sessionOpen then send(M3ClientFrame.Status(cid)))
          case _ => stopPolling()
      }

  private def stopPolling(): Unit =
    if pollTimer != null then
      clearInterval(pollTimer)
      pollTimer = null

  private def publish(): Unit = onState(state)

object M3Plant:
  /** Bounded status-poll cadence (contract §6): pending only. */
  val StatusPollMillis: Int = 2000

  /** The PURE session state (re-exported for the view layer; the driver and
   *  the Laminar view speak [[darkforest.wire.m3.M3Session.State]] directly). */
  type State = M3Session.State

  /** One displayed outcome (re-exported for the view layer). */
  type Settled = M3Session.Settled
