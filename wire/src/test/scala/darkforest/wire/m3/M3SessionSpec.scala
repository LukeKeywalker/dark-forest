package darkforest.wire.m3

import darkforest.wire.{M3ClientFrame, M3Choice, M3Phase, M3RejectionCode, M3ServerFrame}

/**
 * PURE M3 session transition-guard tests (browser/m3-contract.md §4 —
 * M3-G-R1). Shared tree: runs under wireJVM AND wireJS. The browser driver
 * (`darkforest.browser.M3Plant`) is the thin socket/timer side; every rule
 * below is checked here on the pure machine.
 */
final class M3SessionSpec extends munit.FunSuite:

  private val oakChoices = List(M3Choice("oak", "gardener"), M3Choice("oak", "scout"))
  private val canvas = "canvas:6f9c1b2e-3a4d-4e5f-8a7b-9c0d1e2f3a4b"

  private def result(cid: String, phase: M3Phase, replayed: Boolean = false) =
    M3ServerFrame.Result(cid, phase, canvas, "oak", "gardener",
      if M3Phase.isTerminal(phase) && phase != M3Phase.Confirmed then Some("accessRevoked") else None,
      replayed)

  /** A fully open, authorized session: welcome + choices. */
  private def openSession(actor: String = "ana"): M3Session.State =
    val (s1, _) = M3Session.welcome(M3Session.initial, actor)
    val (s2, _) = M3Session.choices(s1, oakChoices)
    s2

  // ------------------------------------------------------------------ session lifecycle

  test("welcome binds the actor; choices enable the form with a valid draft") {
    val (s1, r1) = M3Session.welcome(M3Session.initial, "ana")
    assertEquals(s1.actor, Some("ana"))
    assert(s1.sessionOpen)
    assert(!s1.visible) // no choices yet: the form stays folded
    assertEquals(r1.out, Nil)
    val (s2, r2) = M3Session.choices(s1, oakChoices)
    assert(s2.visible)
    assertEquals(s2.workspace, Some("oak"))
    assertEquals(s2.profile, Some("gardener")) // server order as-is (gardener first)
    assert(s2.canSubmit)
    assertEquals(r2.out, Nil) // no pending command: no lookup
  }

  test("choices before welcome leave state unchanged") {
    val (s, r) = M3Session.choices(M3Session.initial, oakChoices)
    assertEquals(s, M3Session.initial)
    assertEquals(r.out, Nil)
  }

  test("sessionLost folds the form and clears the display, keeping the actor-bound pending") {
    val (s0, _) = M3Session.submit(openSession(), "cmd-1")
    val (s1, _) = M3Session.frame(s0, result("cmd-1", M3Phase.Pending))
    assert(s1.polling)
    val lost = M3Session.sessionLost(s1)
    assert(!lost.visible)
    assert(!lost.polling) // polling stops with the session
    assertEquals(lost.settled, None) // the canonical id clears
    assertEquals(lost.choices, Nil)
    assertEquals(lost.pending, Some("cmd-1")) // only the actor-bound pending survives
    assertEquals(lost.pendingActor, Some("ana"))
    assertEquals(lost.workspace, Some("oak")) // drafts survive
  }

  test("welcome with a DIFFERENT actor purges everything (no prior id leak)") {
    val (s0, _) = M3Session.submit(openSession("ana"), "cmd-1")
    val (s1, _) = M3Session.frame(s0, result("cmd-1", M3Phase.Pending))
    val (s2, _) = M3Session.welcome(s1, "ben")
    assertEquals(s2.pending, None)
    assertEquals(s2.pendingActor, None)
    assertEquals(s2.choices, Nil)
    assertEquals(s2.workspace, None)
    assertEquals(s2.settled, None)
    assert(s2.sessionOpen) // the new session is open, but EMPTY
  }

  test("welcome with the SAME actor resumes: stale choices clear, pending kept") {
    val (s0, _) = M3Session.submit(openSession("ana"), "cmd-1")
    val lost = M3Session.sessionLost(s0)
    val (s1, _) = M3Session.welcome(lost, "ana")
    assertEquals(s1.pending, Some("cmd-1"))
    assertEquals(s1.choices, Nil) // stale choices never survive a session
    assert(s1.sessionOpen && !s1.negotiated && !s1.lookupSent)
    // The lookup re-arms exactly once, from the first fresh choices.
    val (s2, r) = M3Session.choices(s1, oakChoices)
    assertEquals(r.out, List(M3ClientFrame.Status("cmd-1")))
  }

  test("welcome purges a pending command bound to an UNKNOWN actor (legacy saved state)") {
    // restore() can bind a pending command whose plantActor key is absent
    // (saved state written before the plantActor key existed). The command is
    // NOT bound to the original actor, so it must NOT resume: a welcome purges
    // it — no prior command id leaks forward to the new actor.
    val restored = M3Session.initial.copy(
      pending = Some("cmd-legacy"), pendingActor = None, workspace = Some("oak"))
    val (s, _) = M3Session.welcome(restored, "ana")
    assertEquals(s.pending, None)
    assertEquals(s.pendingActor, None)
    assertEquals(s.workspace, None)
    assert(s.sessionOpen)
    // An EXACT actor match still resumes (the normal same-actor remount).
    val bound = M3Session.initial.copy(
      pending = Some("cmd-1"), pendingActor = Some("ana"), workspace = Some("oak"))
    val (s2, _) = M3Session.welcome(bound, "ana")
    assertEquals(s2.pending, Some("cmd-1"))
  }

  test("exactly ONE immediate lookup per session (welcome + choices never double it)") {
    val (s0, _) = M3Session.submit(openSession(), "cmd-1")
    // welcome already happened in openSession; a second choices must not
    // re-fire the lookup (lookupSent guard).
    val (s1, r1) = M3Session.choices(s0, oakChoices)
    assertEquals(r1.out, List(M3ClientFrame.Status("cmd-1")))
    assert(s1.lookupSent)
    val (s2, r2) = M3Session.choices(s1, oakChoices)
    assertEquals(r2.out, Nil)
    // A Result arriving does not re-arm it either.
    val (s3, r3) = M3Session.frame(s2, result("cmd-1", M3Phase.Pending))
    assertEquals(r3.out, Nil)
  }

  test("status polling arms ONLY after fresh choices (welcome-only never polls)") {
    // Reconnect with an outstanding (restored) command: welcome RE-BINDS but
    // does NOT prove M3 support, so the poll timer must NOT start yet — an
    // M3-UNSUPPORTED server (no m3.choices ever) must never receive a poll.
    val restored = M3Session.initial.copy(
      pending = Some("cmd-1"), pendingActor = Some("ana"),
      workspace = Some("oak"), profile = Some("gardener"))
    val (welcomed, _) = M3Session.welcome(restored, "ana")
    // welcome-only: pending + open session, but NOT negotiated -> NO polling.
    assert(welcomed.pending.isDefined)
    assert(welcomed.sessionOpen)
    assert(!welcomed.negotiated)
    assert(!welcomed.polling)
    // A fresh m3.choices PROVES support: polling arms and the ONE immediate
    // lookup fires (pending + open + negotiated).
    val (afterChoices, r) = M3Session.choices(welcomed, oakChoices)
    assert(afterChoices.negotiated)
    assert(afterChoices.polling)
    assertEquals(r.out, List(M3ClientFrame.Status("cmd-1")))
    // sessionLost stops the derived polling again (pending kept, support unproven).
    val lost = M3Session.sessionLost(afterChoices)
    assert(!lost.polling)
    assert(lost.pending.isDefined)
  }

  test("no frames are produced while the session is closed") {
    val open = openSession()
    val (submitted, _) = M3Session.submit(open, "cmd-1")
    val lost = M3Session.sessionLost(submitted)
    // submit is guarded (session closed): no Plant frame on a dead socket.
    val (s1, r1) = M3Session.submit(lost, "cmd-2")
    assertEquals(r1.out, Nil)
    assertEquals(s1.pending, Some("cmd-1"))
    // choices on a closed session are ignored: no lookup frame.
    val (s2, r2) = M3Session.choices(lost, oakChoices)
    assertEquals(r2.out, Nil)
    assertEquals(s2.choices, Nil)
  }

  // ------------------------------------------------------------------ plant lifecycle

  test("submit is guarded: bounded one pending per tab, valid selection required") {
    val open = openSession()
    // No valid selection (choices auto-select, so clear them to test the guard):
    val noSel = open.copy(profile = None)
    val (s0, r0) = M3Session.submit(noSel, "cmd-x")
    assertEquals(r0.out, Nil)
    assertEquals(s0.pending, None)
    val (s1, r1) = M3Session.submit(open, "cmd-1")
    assertEquals(r1.out, List(M3ClientFrame.Plant("cmd-1", "oak", "gardener")))
    assertEquals(s1.pendingActor, Some("ana"))
    // A second submit while pending is ignored.
    val (s2, r2) = M3Session.submit(s1, "cmd-2")
    assertEquals(r2.out, Nil)
    assertEquals(s2.pending, Some("cmd-1"))
  }

  test("pending result keeps the command pending; terminal settles EXACTLY once") {
    val (s0, _) = M3Session.submit(openSession(), "cmd-1")
    val (s1, _) = M3Session.frame(s0, result("cmd-1", M3Phase.Pending))
    assertEquals(s1.pending, Some("cmd-1"))
    assertEquals(s1.stateKey, "pending")
    assertEquals(s1.settled.map(_.canvasId), Some(canvas)) // author sees the id immediately
    assert(s1.polling)
    val (s2, r2) = M3Session.frame(s1, result("cmd-1", M3Phase.Confirmed))
    assertEquals(s2.pending, None)
    assertEquals(s2.stateKey, "confirmed")
    assert(!s2.polling)
    assertEquals(r2.notices.map(_._1), List("confirmed"))
    // A delayed DUPLICATE terminal result is ignored (applied at most once).
    val (s3, r3) = M3Session.frame(s2, result("cmd-1", M3Phase.Confirmed))
    assertEquals(s3, s2)
    assertEquals(r3.out, Nil)
    assertEquals(r3.notices, Nil)
    // A delayed pending result after settle is ignored too.
    val (s4, r4) = M3Session.frame(s2, result("cmd-1", M3Phase.Pending))
    assertEquals(s4, s2)
    assertEquals(r4.notices, Nil)
  }

  test("nonmatching command ids leave state unchanged") {
    val (s0, _) = M3Session.submit(openSession(), "cmd-1")
    val (s1, r1) = M3Session.frame(s0, result("cmd-OTHER", M3Phase.Confirmed))
    assertEquals(s1.pending, Some("cmd-1"))
    assertEquals(r1.out, Nil)
    assertEquals(r1.notices, Nil)
  }

  test("replayed outcomes keep their flag; failed/uncertain are review-only") {
    val (s0, _) = M3Session.submit(openSession(), "cmd-1")
    val (s1, _) = M3Session.frame(s0, result("cmd-1", M3Phase.Confirmed, replayed = true))
    assertEquals(s1.settled.map(_.replayed), Some(true))
    val (s2, r2) = M3Session.frame(
      M3Session.sessionLost(s1), result("cmd-1", M3Phase.Confirmed))
    // After session loss the pending command is gone: the outcome is ignored.
    assertEquals(s2.settled, None)
    assertEquals(r2.notices, Nil)
    // uncertain keeps the reason for explicit review; never a retry.
    val open = openSession()
    val (s3, _) = M3Session.submit(open, "cmd-2")
    val (s4, r4) = M3Session.frame(s3, result("cmd-2", M3Phase.Uncertain))
    assertEquals(s4.settled.flatMap(_.reason), Some("accessRevoked"))
    assertEquals(r4.notices.map(_._1), List("uncertain"))
    assertEquals(s4.pending, None) // no automatic retry: nothing is re-submitted
  }

  test("rejected settles with the closed code and no disclosure") {
    val (s0, _) = M3Session.submit(openSession(), "cmd-1")
    val (s1, r1) = M3Session.frame(s0, M3ServerFrame.Rejected("cmd-1", M3RejectionCode.Unavailable))
    assertEquals(s1.pending, None)
    assertEquals(s1.rejectedCode, Some("unavailable"))
    assertEquals(s1.settled, None) // NO canonical id / uuid on a refusal
    assertEquals(r1.notices.map(_._1), List("rejected-unavailable"))
    val (s2, r2) = M3Session.frame(s1, M3ServerFrame.Rejected("cmd-1", M3RejectionCode.Unavailable))
    assertEquals(s2, s1) // duplicate rejection ignored
    assertEquals(r2.notices, Nil)
  }

  // ------------------------------------------------------------------ drafts, purge, bounds

  test("selection drafts are guarded by the authorized choices") {
    val open = openSession()
    assertEquals(M3Session.selectWorkspace(open, "maple"), open) // unauthorized
    assertEquals(M3Session.selectProfile(open, "scout").profile, Some("scout"))
    assertEquals(M3Session.selectProfile(open, "farmer"), open) // unauthorized profile
    val switched = M3Session.selectWorkspace(
      open.copy(workspace = Some("oak"), profile = Some("scout")), "oak")
    assertEquals(switched.profile, Some("scout")) // draft survives while authorized
  }

  test("purge clears everything (access revoked)") {
    val (s0, _) = M3Session.submit(openSession(), "cmd-1")
    val purged = M3Session.purge(s0)
    assertEquals(purged, M3Session.State())
  }

  test("after purge late frames cannot change state or replant") {
    // The pure machine's dispose analogue is purge. After it, every transition
    // is gated (no open session, no actor, no choices): the driver may still
    // receive frames on a re-opened socket, but a purged state re-arms ONLY
    // via a fresh welcome + choices — never by a bare frame or submit.
    val purged = M3Session.purge(openSession())
    // submit is gated: no Plant frame, no pending row.
    val (s1, r1) = M3Session.submit(purged, "cmd-x")
    assertEquals(r1.out, Nil)
    assertEquals(s1.pending, None)
    // a Result for an unknown command is ignored: no display, no out.
    val (s2, r2) = M3Session.frame(purged, result("cmd-1", M3Phase.Confirmed))
    assertEquals(s2.pending, None)
    assertEquals(s2.settled, None)
    assertEquals(r2.out, Nil)
    // a bare choices on the purged state is ignored (gated on sessionOpen).
    val (s3, r3) = M3Session.choices(purged, oakChoices)
    assertEquals(r3.out, Nil)
    assertEquals(s3.choices, Nil)
    // The ONLY re-arm path: a fresh welcome re-opens, then choices enable.
    val (s4, _) = M3Session.welcome(purged, "ana")
    val (s5, r5) = M3Session.choices(s4, oakChoices)
    assert(s5.visible)
    assertEquals(r5.out, Nil) // no pending command: no lookup
  }

  test("settled-id guard set stays bounded") {
    var s = openSession()
    for i <- 1 to (M3Session.MaxSettledIds + 8) do
      val cid = s"cmd-$i"
      val (a, _) = M3Session.submit(s, cid)
      val (b, _) = M3Session.frame(a, result(cid, M3Phase.Confirmed))
      s = b
    assert(s.settledIds.size <= M3Session.MaxSettledIds)
  }

  test("stateKey vocabulary is closed") {
    assertEquals(M3Session.initial.stateKey, "idle")
    val (s0, _) = M3Session.submit(openSession(), "cmd-1")
    assertEquals(s0.stateKey, "pending")
    val (s1, _) = M3Session.frame(s0, result("cmd-1", M3Phase.Failed))
    assertEquals(s1.stateKey, "failed")
    val (s2, _) = M3Session.frame(
      M3Session.submit(openSession(), "cmd-2")._1,
      M3ServerFrame.Rejected("cmd-2", M3RejectionCode.CommandIdReuse))
    assertEquals(s2.stateKey, "rejected")
  }
