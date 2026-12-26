// DarkForest scale harness — OVERALL FOREGROUND DEADLINE (PURE module, no I/O).
//
// The tool invocation that runs `./verify scale` is killed EXTERNALLY at
// HARD_TOOL_TIMEOUT_MS (1800 s) — the first live quick attempt was killed at
// 1800 s WITH a disposable fixture still attached and cleanup blocked. The
// harness therefore enforces its own monotonic foreground deadline that is
// STRICTLY BEFORE the hard kill and covers the WHOLE run: sbt build + fixture
// populate + BOTH 600 s holds + the clean monitored shutdown.
//
// Contract:
//   - the watchdog fires at WATCHDOG_BUDGET_MS (< 1650 s) measured from harness
//     start, INCLUDING startup;
//   - CLEANUP_RESERVE_MS (>= 150 s) stays untouched for the bounded monitored
//     teardown + the ownership-verified lifecycle stop;
//   - a hold is NEVER cut to fit the budget and is NEVER left running at the
//     hard kill: checkHoldStart() FAILS CLOSED when the remaining budget
//     cannot cover the hold plus the post-hold reserve (post-hold SQL deltas,
//     metrics settle, evidence writes and teardown);
//   - elapsed time is measured MONOTONICALLY (injected clock for tests):
//     wall-clock jumps cannot extend or shorten the deadline.
//
// Exercised by tools/scale/tests/deadline.test.mjs.

/** External hard kill of the tool invocation (never reached by a well-behaved run). */
export const HARD_TOOL_TIMEOUT_MS = 1_800_000;
/** The harness watchdog budget: fires at this point from harness start (< 1650 s). */
export const WATCHDOG_BUDGET_MS = 1_620_000;
/** Reserved (untouched by the watchdog path) for bounded teardown + lifecycle stop. */
export const CLEANUP_RESERVE_MS = 150_000;
/** Post-hold reserve: SQL deltas + metrics settle + evidence + teardown start. */
export const POST_HOLD_RESERVE_MS = 90_000;

// Hard invariants (fail at module load, never silently drift):
if (WATCHDOG_BUDGET_MS >= 1_650_000) {
  throw new Error(`scale deadline drift: watchdog budget ${WATCHDOG_BUDGET_MS}ms must stay under 1650s`);
}
if (WATCHDOG_BUDGET_MS + CLEANUP_RESERVE_MS > HARD_TOOL_TIMEOUT_MS) {
  throw new Error("scale deadline drift: watchdog budget + cleanup reserve exceed the hard kill");
}

/** Thrown (fail closed) when the remaining budget cannot cover the need. */
export class DeadlineExceededError extends Error {
  constructor(where, remainingMs, neededMs) {
    super(`scale deadline exceeded at '${where}': remaining=${Math.round(remainingMs)}ms ` +
      `needed=${Math.round(neededMs)}ms — failing closed BEFORE the hard kill ` +
      `(hold/assertions are never cut to fit)`);
    this.name = "DeadlineExceededError";
    this.where = String(where);
    this.remainingMs = remainingMs;
    this.neededMs = neededMs;
  }
}

/**
 * Monotonic foreground deadline. `deadlineEpochMs` is the ABSOLUTE epoch-ms
 * instant at which the run must be finished (watchdog fire time); elapsed
 * time is measured with an injected MONOTONIC clock so wall-clock jumps
 * cannot distort the budget.
 */
export class RunDeadline {
  #deadlineEpochMs;
  #startEpochMs;
  #startMonoMs;
  #clock;
  #mono;

  constructor(deadlineEpochMs, { clock = () => Date.now(), mono = null } = {}) {
    if (!Number.isFinite(deadlineEpochMs) || deadlineEpochMs <= 0) {
      throw new Error("RunDeadline: deadlineEpochMs must be a positive finite number");
    }
    this.#deadlineEpochMs = deadlineEpochMs;
    this.#clock = clock;
    this.#mono = mono ?? (() => Number(process.hrtime.bigint() / 1_000_000n));
    this.#startEpochMs = this.#clock();
    this.#startMonoMs = this.#mono();
  }

  /** Elapsed monotonic milliseconds since construction. */
  elapsedMs() {
    return this.#mono() - this.#startMonoMs;
  }

  /** Remaining budget in monotonic milliseconds (may go negative). */
  remainingMs() {
    return this.#deadlineEpochMs - (this.#startEpochMs + this.elapsedMs());
  }

  /** Watchdog timer delay: fires exactly at the deadline (>= 1 ms). */
  timerDelayMs() {
    return Math.max(1, Math.ceil(this.remainingMs()));
  }

  /** Fail closed when the remaining budget is below `neededMs`. */
  check(where, neededMs = 0) {
    if (!Number.isFinite(neededMs) || neededMs < 0) {
      throw new Error(`RunDeadline.check: neededMs must be a non-negative finite number (got ${neededMs})`);
    }
    const remaining = this.remainingMs();
    if (remaining < neededMs) throw new DeadlineExceededError(where, remaining, neededMs);
  }

  /**
   * FAIL CLOSED when a hold of `holdMs` cannot COMPLETE inside the deadline
   * (hold + post-hold reserve). A hold is never shortened to fit and never
   * started when it would still be running at the watchdog/hard kill.
   */
  checkHoldStart(where, holdMs) {
    if (!Number.isFinite(holdMs) || holdMs <= 0) {
      throw new Error(`RunDeadline.checkHoldStart: holdMs must be positive (got ${holdMs})`);
    }
    this.check(where, holdMs + POST_HOLD_RESERVE_MS);
  }
}