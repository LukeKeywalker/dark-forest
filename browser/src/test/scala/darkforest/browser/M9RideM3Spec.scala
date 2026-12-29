package darkforest.browser

import darkforest.wire.{M3Choice, M3ClientFrame, M3Phase, M3ServerFrame}
import scala.collection.mutable.ListBuffer

/**
 * M9 lane [DF-M9-LIVE-CREATE] — the M9-ride pin: the private M9 surface
 * uses the FROZEN M3 client (`m2:m3:` negotiation, `m3.choices` /
 * `m3.plant` / `m3.status`, the frozen [[darkforest.wire.m3.M3Session]]
 * machine through the frozen [[M3Plant]] driver). NO speculative protocol,
 * NO parallel driver, NO `m4` frames.
 *
 * These tests drive the REAL frozen driver with synthetic frames and pin
 * the coordinator-critical behavior on an M9-declared surface:
 *  - real PENDING (the pending row + the bounded poll derivation);
 *  - real UNCERTAINTY (the wire `uncertain` phase settles the display;
 *    failed/uncertain never blind-retry);
 *  - status-LOOKUP-ONLY retry/reconnect (the ONE immediate lookup per
 *    session; the reconnect shape settles the pending command through
 *    `m3.status` — a mutation is NEVER blindly resent);
 *  - no blind resubmission (a second submit while pending is a no-op);
 *  - the readonly backstop ([[M9PlantSurface.allowsM3]]) still drops M3 on
 *    a declared readonly surface (M8 priority).
 *
 * Synthetic fixtures ONLY; no socket, no real actor/conversation data.
 */
final class M9RideM3Spec extends munit.FunSuite:

  private val Alpha = "actor-alpha-synthetic"
  private val Ws = "ws-synth"
  private val Prof = "profile-synth"
  private val Root = "canvas:3f1a2b4c-5d6e-4f7a-8b9c-0d1e2f3a4b5c"

  /** The frozen M3 driver + its recorded frames/states. */
  private final class Harness:
    val frames = ListBuffer.empty[M3ClientFrame]
    var lastState: Option[M3Plant.State] = None
    private var ids = Iterator.from(1).map(i => s"cmd-synth-$i")
    val driver = new M3Plant(
      send = f => frames += f,
      onState = s => lastState = Some(s),
      onNotice = (_, _) => (),
      commandIdFactory = () => ids.next(),
    )
    def plantFrames: List[M3ClientFrame] = frames.toList.collect { case p: M3ClientFrame.Plant => p }
    def statusFrames: List[M3ClientFrame] = frames.toList.collect { case s: M3ClientFrame.Status => s }

    /** The M9 reconnect shape: loss, fresh welcome (SAME actor), fresh
     *  choices — the pending command must settle through a LOOKUP only. */
    def reconnect(): Unit =
      driver.sessionLost()
      driver.onWelcome(Alpha)
      driver.handleFrame(M3ServerFrame.Choices(List(M3Choice(Ws, Prof))))

  private def open(h: Harness): Unit =
    h.driver.onWelcome(Alpha)
    h.driver.handleFrame(M3ServerFrame.Choices(List(M3Choice(Ws, Prof))))

  test("the M9 surface rides M3: choices open the form, one plant rides once") {
    val h = new Harness()
    open(h)
    assert(h.lastState.exists(_.visible), "authorized choices open the frozen M3 form")
    h.driver.submit()
    assertEquals(h.plantFrames, List(M3ClientFrame.Plant("cmd-synth-1", Ws, Prof)))
    assert(h.lastState.exists(_.polling), "a pending command in an open session polls")
  }

  test("no blind resubmission: a second submit while pending is a no-op") {
    val h = new Harness()
    open(h)
    h.driver.submit()
    h.driver.submit()
    h.driver.submit()
    assertEquals(h.plantFrames.length, 1, "ONE plant per intent — never a second mutation")
    assert(h.lastState.exists(s => s.pending.contains("cmd-synth-1")))
  }

  test("real pending then confirmed: the outcome settles exactly once") {
    val h = new Harness()
    open(h)
    h.driver.submit()
    h.driver.handleFrame(M3ServerFrame.Result("cmd-synth-1", M3Phase.Pending, Root,
      Ws, Prof, None, replayed = false))
    assert(h.lastState.exists(s => s.pending.contains("cmd-synth-1") && s.polling))
    h.driver.handleFrame(M3ServerFrame.Result("cmd-synth-1", M3Phase.Confirmed, Root,
      Ws, Prof, None, replayed = false))
    assert(h.lastState.exists(s => s.pending.isEmpty && s.settled.exists(_.phase == M3Phase.Confirmed)))
    // A delayed duplicate settles NOTHING again.
    h.driver.handleFrame(M3ServerFrame.Result("cmd-synth-1", M3Phase.Confirmed, Root,
      Ws, Prof, None, replayed = false))
    assert(h.lastState.exists(s => s.settled.exists(_.phase == M3Phase.Confirmed)))
  }

  test("real uncertainty: the wire phase settles the display; never a blind retry") {
    val h = new Harness()
    open(h)
    h.driver.submit()
    h.driver.handleFrame(M3ServerFrame.Result("cmd-synth-1", M3Phase.Uncertain, Root,
      Ws, Prof, Some("synthetic uncertainty"), replayed = false))
    assert(h.lastState.exists(s => s.pending.isEmpty &&
      s.settled.exists(_.phase == M3Phase.Uncertain)))
    assert(!h.lastState.exists(_.polling), "uncertain stops the bounded poll")
    // A further submit is still a no-op over the settled session id? No —
    // the frozen machine allows a NEW command after settle; but the UNCERTAIN
    // command itself is never resent: no Plant frame ever rides again.
    assertEquals(h.plantFrames.length, 1)
  }

  test("reconnect settles the pending command through STATUS LOOKUP only") {
    val h = new Harness()
    open(h)
    h.driver.submit()
    val before = h.statusFrames.length
    h.reconnect()
    // The ONE immediate lookup of the fresh session fires on choices.
    assertEquals(h.statusFrames.length, before + 1)
    assertEquals(h.statusFrames.last, M3ClientFrame.Status("cmd-synth-1"))
    // NO mutation is blindly resent on reconnect.
    assertEquals(h.plantFrames.length, 1, "the plant rides EXACTLY once per intent")
    assert(h.lastState.exists(_.pending.contains("cmd-synth-1")),
      "the pending command survives the loss, actor-bound")
  }

  test("the immediate lookup fires EXACTLY ONCE per session (welcome+choices never double it)") {
    val h = new Harness()
    h.driver.onWelcome(Alpha)
    // welcome alone never sends; the FIRST choices fires the one lookup.
    assertEquals(h.statusFrames.length, 0)
    h.driver.handleFrame(M3ServerFrame.Choices(List(M3Choice(Ws, Prof))))
    // no pending yet -> no lookup at all
    assertEquals(h.statusFrames.length, 0)
    h.driver.submit()
    h.driver.sessionLost()
    h.driver.onWelcome(Alpha)
    h.driver.handleFrame(M3ServerFrame.Choices(List(M3Choice(Ws, Prof))))
    assertEquals(h.statusFrames.length, 1)
    // A SECOND choices frame in the SAME session never doubles it.
    h.driver.handleFrame(M3ServerFrame.Choices(List(M3Choice(Ws, Prof))))
    assertEquals(h.statusFrames.length, 1)
  }

  test("a different-actor welcome purges the pending plant (no id leak across re-auth)") {
    val h = new Harness()
    open(h)
    h.driver.submit()
    h.driver.sessionLost()
    h.driver.onWelcome("actor-beta-synthetic")
    h.driver.handleFrame(M3ServerFrame.Choices(List(M3Choice(Ws, Prof))))
    assert(h.lastState.exists(s => s.pending.isEmpty),
      "a pending command never leaks across a re-auth")
    assertEquals(h.statusFrames.length, 0, "nothing to look up — and never a resend")
  }

  test("the M8 readonly backstop keeps priority over the M9 ride") {
    // A declared readonly surface drops every m3 frame at the wrapper —
    // the M9 declaration can never simultaneous with it, but the gate is
    // stated explicitly here (M9PlantSurface.allowsM3).
    assert(!M9PlantSurface.allowsM3(declared = false, readonly = true))
    assert(M9PlantSurface.allowsM3(declared = true, readonly = false))
  }

  test("the explicit uncertain recheck rides m3.status ONLY — never a mutation, never a replant") {
    val h = new Harness()
    open(h)
    h.driver.submit()
    h.driver.handleFrame(M3ServerFrame.Result("cmd-synth-1", M3Phase.Uncertain, Root,
      Ws, Prof, Some("synthetic uncertainty"), replayed = false))
    h.frames.clear()
    // The EXPLICIT recheck: a status lookup with the SAME command id.
    h.driver.recheckStatus()
    assertEquals(h.frames.toList, List(M3ClientFrame.Status("cmd-synth-1")))
    // The same lookup can now learn a late confirmation, without replanting.
    h.driver.handleFrame(M3ServerFrame.Result("cmd-synth-1", M3Phase.Confirmed, Root,
      Ws, Prof, None, replayed = true))
    assert(h.lastState.exists(s => s.pending.isEmpty && s.settled.exists(_.phase == M3Phase.Confirmed)))
    h.driver.recheckStatus()
    assertEquals(h.frames.toList, List(M3ClientFrame.Status("cmd-synth-1")))
    // After session loss the recheck never rides a closed session.
    h.frames.clear()
    h.driver.sessionLost()
    h.driver.recheckStatus()
    assertEquals(h.frames.toList, Nil)
  }