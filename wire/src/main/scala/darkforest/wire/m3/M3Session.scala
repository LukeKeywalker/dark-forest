package darkforest.wire.m3

import darkforest.wire.{M3ClientFrame, M3Choice, M3Phase, M3RejectionCode, M3ServerFrame}

/**
 * PURE M3 Plant session state machine (browser/m3-contract.md §4 — FROZEN
 * semantics; M3-G-R1 correction). JVM + JS cross-built; NO platform types —
 * the browser driver (`darkforest.browser.M3Plant`) is the thin socket/timer
 * side, exactly the M2Projection/M2Stream split.
 *
 * Session lifecycle pins (the R1 review corrections):
 *  - [[welcome]] binds the session actor: a pending command bound to a
 *    DIFFERENT actor is purged (no prior id/uuid leaks across a re-auth);
 *    stale choices and sensitive outcomes (canonical id, reason) NEVER
 *    survive a session — display clears on every [[sessionLost]]/[[welcome]];
 *    ONLY the pending command + drafts bound to the ORIGINAL actor persist;
 *  - [[sessionLost]] (socket loss / refusal / fatal auth loss): polling
 *    stops (derived [[State.polling]]), the form folds (derived
 *    [[State.visible]] false), the display (including the canonical id) and
 *    notices clear; the pending command and drafts are KEPT (actor-bound);
 *  - the immediate status lookup fires EXACTLY ONCE per session, from the
 *    FIRST `m3.choices` (the server's proof of M3 support — a server without
 *    a CreationStore never receives an `m3.*` frame), never from both
 *    welcome and choices;
 *  - choices are only accepted AFTER the actor is known (`welcome` first);
 *    a different actor purges everything (read-loss/actor-change rule);
 *  - outcomes apply AT MOST ONCE per command id (bounded settled-id set):
 *    delayed duplicates and nonmatching command ids are ignored without
 *    state change;
 *  - [[purge]] (access revoked) clears EVERYTHING; nothing replants.
 *
 * Every transition returns the new state plus its outbound frames and
 * notice kinds; the driver never sends anything while `sessionOpen` is
 * false (a mutation is never sent on a closed/non-OPEN socket, and never
 * resent — the lookup path is `m3.status` only).
 */
object M3Session:

  /** Bounds (browser/m3-contract.md §6): one pending per tab; bounded
   *  settled-id guard set. */
  val MaxChoices: Int = 16
  val MaxSettledIds: Int = 32

  /** One displayed outcome for the current (or last) command. */
  final case class Settled(
      commandId: String,
      phase: M3Phase,
      canvasId: String,
      workspace: String,
      profile: String,
      reason: Option[String],
      replayed: Boolean,
  )

  /** A transition's side effects: outbound frames (never sent by the pure
   *  machine) and notice kinds for the status area. */
  final case class Reply(
      out: List[M3ClientFrame] = Nil,
      notices: List[(String, Option[String])] = Nil,
  )

  object Reply:
    val empty: Reply = Reply()

  final case class State(
      /** The current session actor (from `welcome`); None before the first
       *  welcome of a session. */
      actor: Option[String] = None,
      /** The actor the pending command is bound to (set at submit). */
      pendingActor: Option[String] = None,
      choices: List[M3Choice] = Nil,
      workspace: Option[String] = None,
      profile: Option[String] = None,
      pending: Option[String] = None,
      settled: Option[Settled] = None,
      rejectedCode: Option[String] = None,
      /** A session is established (welcome received, socket open). */
      sessionOpen: Boolean = false,
      /** This session saw at least one m3 frame (server M3 support proven). */
      negotiated: Boolean = false,
      /** The ONE immediate lookup of this session was already sent. */
      lookupSent: Boolean = false,
      /** Command ids already settled in this session (bounded). */
      settledIds: Set[String] = Set.empty,
  ):
    /** The form is visible only in an open session with authorized choices. */
    def visible: Boolean = sessionOpen && choices.nonEmpty
    /** Polling is derived: a command is pending AND the session is open AND
     *  M3 support is PROVEN this session (`negotiated` — set by a fresh
     *  `m3.choices`/m3 frame, reset by welcome/sessionLost). The driver's
     *  status timer exists ONLY while this is true, so a welcome-only client
     *  or one on an M3-UNSUPPORTED server (no `m3.choices` ever) NEVER sends
     *  an `m3.status` poll (M3-G-R2). */
    def polling: Boolean = pending.isDefined && sessionOpen && negotiated
    def canSubmit: Boolean =
      pending.isEmpty && sessionOpen && actor.isDefined && choices.nonEmpty &&
        workspace.isDefined && profile.isDefined &&
        choices.exists(c => c.workspace == workspace.get && c.profile == profile.get)
    /** idle|pending|confirmed|failed|uncertain|rejected */
    def stateKey: String =
      if pending.isDefined then "pending"
      else settled.map(s => M3Phase.wireKey(s.phase)).getOrElse {
        if rejectedCode.isDefined then "rejected" else "idle"
      }

  def initial: State = State()

  // ------------------------------------------------------------------ session lifecycle

  /** `welcome`: bind the session actor. A pending command bound to a
   *  DIFFERENT actor is purged (actor-change rule); the display, choices and
   *  negotiation flags of the previous session clear; ONLY the pending
   *  command + drafts bound to the original actor survive. */
  def welcome(s: State, actor: String): (State, Reply) =
    // Purge when the pending command is NOT bound to EXACTLY this actor:
    // a DIFFERENT actor (re-auth) OR an UNKNOWN actor (pendingActor None —
    // legacy saved state without the plantActor key). Only an exact match
    // resumes; an unbindable pending command never leaks its id forward.
    val actorChanged = s.pending.isDefined && !s.pendingActor.contains(actor)
    if actorChanged then (purgeState.copy(actor = Some(actor), sessionOpen = true), Reply())
    else
      (s.copy(
        actor = Some(actor),
        // Stale choices and sensitive outcomes never survive a session.
        choices = Nil,
        settled = None,
        rejectedCode = None,
        sessionOpen = true,
        negotiated = false,
        lookupSent = false,
        settledIds = Set.empty,
      ), Reply())

  /** Socket loss / refusal / fatal auth loss: polling stops (derived), the
   *  form folds (derived), the display — INCLUDING the canonical id — and
   *  notices clear. The pending command and its actor-bound drafts are KEPT. */
  def sessionLost(s: State): State =
    s.copy(
      choices = Nil,
      settled = None,
      rejectedCode = None,
      sessionOpen = false,
      negotiated = false,
      lookupSent = false,
      settledIds = Set.empty,
    )

  /** Access revoked (m2.reset accessRevoked / purge path): clear EVERYTHING —
   *  pending command, drafts, choices, display. Nothing replants. */
  def purge(s: State): State = purgeState
  private val purgeState: State = State()

  // ------------------------------------------------------------------ input transitions

  /** `m3.choices` (server proof of M3 support): accepted ONLY in an open
   *  session with a known actor; enables/resumes the form; fires the ONE
   *  immediate status lookup of this session (never twice). */
  def choices(s: State, incoming: List[M3Choice]): (State, Reply) =
    if !s.sessionOpen || s.actor.isEmpty then (s, Reply()) // stale/early: ignored
    else
      val bounded = incoming.take(MaxChoices)
      val workspaces = bounded.map(_.workspace).distinct
      val keptWorkspace = s.workspace.filter(workspaces.contains)
      val keptProfile = s.profile.filter(p =>
        keptWorkspace.exists(ws => bounded.exists(c => c.workspace == ws && c.profile == p)))
      val base = s.copy(
        choices = bounded,
        negotiated = true,
        workspace = keptWorkspace.orElse(workspaces.headOption),
        profile = keptProfile.orElse(
          bounded.find(_.workspace == keptWorkspace.orElse(workspaces.headOption).getOrElse("")).map(_.profile)),
      )
      maybeLookup(base)

  /** Selection draft updates (guarded by the current choices). */
  def selectWorkspace(s: State, ws: String): State =
    if s.choices.exists(_.workspace == ws) then
      val profiles = s.choices.filter(_.workspace == ws).map(_.profile)
      s.copy(
        workspace = Some(ws),
        profile = if profiles.contains(s.profile.getOrElse("")) then s.profile
                  else profiles.headOption,
      )
    else s

  def selectProfile(s: State, p: String): State =
    if s.workspace.exists(ws => s.choices.exists(c => c.workspace == ws && c.profile == p)) then
      s.copy(profile = Some(p))
    else s

  /** Submit ONE plant (guarded: bounded one pending per tab, valid selection,
   *  open session with a known actor). The commandId is minted by the driver.
   *  The pending command is bound to the CURRENT session actor. */
  def submit(s: State, commandId: String): (State, Reply) =
    if !s.canSubmit then (s, Reply())
    else
      (s.copy(
        pending = Some(commandId),
        pendingActor = s.actor,
        settled = None,
        rejectedCode = None,
      ), Reply(out = List(M3ClientFrame.Plant(commandId, s.workspace.get, s.profile.get)),
        notices = List(("submitted", None))))

  /** One decoded M3 server frame. */
  def frame(s: State, frame: M3ServerFrame): (State, Reply) =
    val negotiated = s.copy(negotiated = true)
    frame match
      case M3ServerFrame.Choices(cs) => choices(negotiated, cs)
      case M3ServerFrame.Result(commandId, phase, canvasId, ws, prof, reason, replayed) =>
        if !negotiated.settledIds.contains(commandId) && negotiated.pending.contains(commandId) then
          if phase == M3Phase.Pending then
            // Still in flight: keep the pending row + polling; the canonical
            // id is shown to the author immediately (author-only).
            (negotiated.copy(settled = Some(Settled(commandId, phase, canvasId, ws, prof,
              reason, replayed))), Reply())
          else if M3Phase.isTerminal(phase) then
            // Settled EXACTLY once: the pending row clears, the display keeps
            // the outcome for explicit review (failed/uncertain never retry).
            (negotiated.copy(
              pending = None,
              settled = Some(Settled(commandId, phase, canvasId, ws, prof, reason, replayed)),
              settledIds = boundedIds(negotiated.settledIds + commandId),
            ), Reply(notices = List((M3Phase.wireKey(phase), Some(canvasId)))))
          else (negotiated, Reply())
        else (negotiated, Reply()) // delayed duplicate / nonmatching id: ignored
      case M3ServerFrame.Rejected(commandId, code) =>
        if !negotiated.settledIds.contains(commandId) && negotiated.pending.contains(commandId) then
          (negotiated.copy(
            pending = None,
            settled = None,
            rejectedCode = Some(M3RejectionCode.wireKey(code)),
            settledIds = boundedIds(negotiated.settledIds + commandId),
          ), Reply(notices = List(("rejected-" + M3RejectionCode.wireKey(code), None))))
        else (negotiated, Reply())

  // ------------------------------------------------------------------ internals

  /** The ONE immediate status lookup of a session: pending + proven support
   *  + open session + not yet sent. Never a resent mutation. */
  private def maybeLookup(s: State): (State, Reply) =
    if s.pending.isDefined && s.negotiated && s.sessionOpen && !s.lookupSent then
      (s.copy(lookupSent = true),
        Reply(out = List(M3ClientFrame.Status(s.pending.get))))
    else (s, Reply())

  private def boundedIds(ids: Set[String]): Set[String] =
    if ids.size <= MaxSettledIds then ids else ids.toList.take(MaxSettledIds / 2).toSet
