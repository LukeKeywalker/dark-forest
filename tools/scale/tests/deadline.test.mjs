// Pure-logic self-tests for the overall foreground deadline (no stack, no I/O).
// The deadline is the ONLY thing standing between a runaway run and the
// external 1800 s hard kill that destroyed the first live quick attempt's
// cleanup — every contract here is fail-closed.
import test from "node:test";
import assert from "node:assert/strict";
import {
  RunDeadline, DeadlineExceededError,
  HARD_TOOL_TIMEOUT_MS, WATCHDOG_BUDGET_MS, CLEANUP_RESERVE_MS, POST_HOLD_RESERVE_MS,
} from "../harness/deadline.mjs";

// A fully injectable clock pair: wall clock + monotonic clock.
function fakeClocks(startEpoch = 1_000_000, startMono = 0) {
  const state = { epoch: startEpoch, mono: startMono };
  return {
    state,
    clock: () => state.epoch,
    mono: () => state.mono,
    advance(epochMs, monoMs = epochMs) { state.epoch += epochMs; state.mono += monoMs; },
  };
}

test("budget constants: watchdog strictly under 1650s; reserve fits before the hard kill", () => {
  assert.equal(HARD_TOOL_TIMEOUT_MS, 1_800_000); // the external kill (first-live fact)
  assert.ok(WATCHDOG_BUDGET_MS < 1_650_000, "watchdog must fire under 1650s incl. startup");
  assert.ok(WATCHDOG_BUDGET_MS + CLEANUP_RESERVE_MS <= HARD_TOOL_TIMEOUT_MS);
  assert.ok(CLEANUP_RESERVE_MS >= 150_000, "~150s cleanup reserve");
  assert.ok(POST_HOLD_RESERVE_MS > 0);
});

test("RunDeadline: remaining shrinks MONOTONICALLY (wall-clock jumps cannot distort it)", () => {
  const fc = fakeClocks();
  const d = new RunDeadline(fc.state.epoch + 1000, { clock: fc.clock, mono: fc.mono });
  assert.equal(d.remainingMs(), 1000);
  fc.advance(400);
  assert.equal(d.remainingMs(), 600);
  // A wall-clock JUMP FORWARD cannot shorten the deadline; the monotonic
  // clock alone drives elapsed time.
  fc.advance(100_000, 100); // +100s wall, +100ms monotonic
  assert.equal(d.remainingMs(), 500);
  // A wall-clock jump BACKWARD cannot extend it either.
  fc.advance(-50_000, 50);
  assert.equal(d.remainingMs(), 450);
  // Monotonic elapsed = 400 + 100 + 50 = 550 (the wall jumps contribute
  // NOTHING — consistent with remaining = 1000 - 550 = 450 above).
  assert.equal(d.elapsedMs(), 550);
});

test("RunDeadline.check: fails closed with NUMERIC sanitized detail below the need", () => {
  const fc = fakeClocks();
  const d = new RunDeadline(fc.state.epoch + 1000, { clock: fc.clock, mono: fc.mono });
  d.check("ok-stage", 0); // exactly zero remaining need passes
  d.check("ok-stage", 1000);
  fc.advance(1);
  // remaining is now 999ms: a need ABOVE it (1000ms) fails closed with the
  // numeric sanitized detail (remaining/needed are real numbers, never
  // laundered). The need must EXCEED the remaining budget to throw — 999ms
  // remaining cannot be "below" a 1ms need.
  // NOTE: assert.throws returns undefined — capture the thrown error
  // explicitly so the instance + numeric-detail assertions still run.
  let err = null;
  try {
    d.check("late-stage", 1000);
  } catch (e) { err = e; }
  assert.ok(err !== null, "check must fail closed");
  assert.ok(err instanceof DeadlineExceededError);
  assert.match(err.message, /late-stage/);
  assert.match(err.message, /remaining=999ms/);
  assert.match(err.message, /needed=1000ms/);
  assert.match(err.message, /never cut to fit/);
  // Invalid needs fail loudly (never silently 0).
  assert.throws(() => d.check("bad", -1));
  assert.throws(() => d.check("bad", NaN));
});

test("RunDeadline.checkHoldStart: a hold that cannot COMPLETE is never started", () => {
  const fc = fakeClocks();
  const d = new RunDeadline(fc.state.epoch + 10_000_000, { clock: fc.clock, mono: fc.mono });
  const hold = 600_000;
  // Enough budget: hold + post-hold reserve fits.
  d.checkHoldStart("phase-base-hold-start", hold);
  // Exactly at the boundary: hold + reserve == remaining -> passes.
  const fc2 = fakeClocks();
  const d2 = new RunDeadline(fc2.state.epoch + hold + POST_HOLD_RESERVE_MS,
    { clock: fc2.clock, mono: fc2.mono });
  d2.checkHoldStart("boundary", hold);
  // One millisecond short: FAIL CLOSED (the hold is never cut to fit and
  // never left running at the watchdog/hard kill).
  const fc3 = fakeClocks();
  const d3 = new RunDeadline(fc3.state.epoch + hold + POST_HOLD_RESERVE_MS - 1,
    { clock: fc3.clock, mono: fc3.mono });
  let err = null;
  try {
    d3.checkHoldStart("phase-10x-hold-start", hold);
  } catch (e) { err = e; }
  assert.ok(err !== null, "the hold must be refused");
  assert.ok(err instanceof DeadlineExceededError);
  assert.match(err.message, /phase-10x-hold-start/);
  // Invalid holds fail loudly.
  assert.throws(() => d.checkHoldStart("bad", 0));
  assert.throws(() => d.checkHoldStart("bad", -5));
});

test("RunDeadline.timerDelayMs: the watchdog fires exactly at the deadline", () => {
  const fc = fakeClocks();
  const d = new RunDeadline(fc.state.epoch + 5000, { clock: fc.clock, mono: fc.mono });
  assert.equal(d.timerDelayMs(), 5000);
  fc.advance(4999);
  assert.equal(d.timerDelayMs(), 1); // never 0 or negative
  fc.advance(10); // past the deadline
  assert.equal(d.timerDelayMs(), 1); // still fires immediately, never negative
});

test("RunDeadline construction: invalid deadlines fail loudly (fail closed)", () => {
  assert.throws(() => new RunDeadline(0), /deadlineEpochMs/);
  assert.throws(() => new RunDeadline(-1), /deadlineEpochMs/);
  assert.throws(() => new RunDeadline(NaN), /deadlineEpochMs/);
  // Default clocks work (monotonic hrtime + Date.now).
  const d = new RunDeadline(Date.now() + 60_000);
  assert.ok(d.remainingMs() > 59_000 && d.remainingMs() <= 60_000);
});