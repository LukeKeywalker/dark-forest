// harness/attemptStage.mjs
//
// M2-F-SCALE-QUICK (item 2): a mutable, per-attempt ACTION-STAGE tracker for
// the claim cycles. PURE + ISOLATED (no load.mjs / main.mjs / Playwright /
// e2e import) so it is fully unit-testable on its own (a wholly self-contained
// fake-only test).
//
// DESIGN (per the review finding — explicitly NOT a Promise restructuring):
//   * At tick start a small MUTABLE per-attempt object is created
//     (createAttempt).
//   * claimCycleOnce's onStage callback calls setStage() BEFORE each
//     action/send/result/SQL/visibility step, updating attempt.stage IN PLACE.
//   * At the hold cutoff, copyPendingStages() SYNCHRONOUSLY copies the fields
//     of EVERY pending attempt into a NEW snapshot BEFORE any await — so the
//     snapshot reflects the stage at cutoff time and can NEVER be overwritten
//     by a later setStage / recordFinal.
//   * The EVENTUAL success/failed outcome + the stage at settlement are
//     recorded SEPARATELY (recordFinal) from the cutoff snapshot — the promise
//     fulfillment path never mutates the cutoff snapshot.
//
// "Pending" == an attempt whose eventual outcome is still null (not settled).

// Create a mutable per-attempt stage object (called at tick start).
export function createAttempt(cycle) {
  return {
    cycle,           // the cycle's sequence id (identity)
    stage: null,     // current action stage (mutated in place by setStage)
    outcome: null,   // eventual outcome: "success" | "failed" | null (pending)
    finalStage: null,// the stage at settlement (recorded SEPARATELY)
    finalAtMs: null, // settlement time (host clock)
  };
}

// Update the attempt's current stage IN PLACE (the onStage callback target).
// claimCycleOnce calls this BEFORE each action/send/result/SQL/visibility step.
export function setStage(attempt, stage) {
  if (attempt === null || attempt === undefined) return attempt;
  attempt.stage = stage;
  return attempt;
}

// SYNCHRONOUSLY copy the fields of every PENDING attempt (outcome === null)
// into a NEW snapshot (a new array of NEW objects carrying only the bounded
// identity + stage). Call this at the cutoff BEFORE any await: the returned
// snapshot is decoupled from the live attempt objects, so a later setStage /
// recordFinal / promise settlement can NEVER overwrite or mutate it.
export function copyPendingStages(attempts) {
  if (!Array.isArray(attempts)) return [];
  return attempts
    .filter((a) => a !== null && a !== undefined && a.outcome === null)
    .map((a) => ({ cycle: a.cycle, stage: a.stage }));
}

// Record the EVENTUAL outcome ("success" | "failed") + the stage at settlement
// + the settlement time. Tracked SEPARATELY from the cutoff snapshot
// (copyPendingStages) — this NEVER mutates that snapshot. Invoked from the
// attempt's promise-settlement handler, not the cutoff path.
export function recordFinal(attempt, outcome, atMs) {
  if (attempt === null || attempt === undefined) return attempt;
  attempt.outcome = (outcome === "success" || outcome === "failed") ? outcome : null;
  attempt.finalStage = attempt.stage; // the stage at settlement
  attempt.finalAtMs = atMs;
  return attempt;
}

// A bounded, sanitized view of an attempt's EVENTUAL record (for evidence).
export function finalRecord(attempt) {
  if (attempt === null || attempt === undefined) return null;
  return {
    cycle: attempt.cycle,
    outcome: attempt.outcome,
    finalStage: attempt.finalStage,
    finalAtMs: attempt.finalAtMs,
  };
}