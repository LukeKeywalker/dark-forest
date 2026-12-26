// tests/attemptStage.test.mjs — WHOLLY SELF-CONTAINED, fake-only, isolated pure
// helper. Imports ONLY attemptStage.mjs + node built-ins (NO main.mjs / load.mjs
// / real e2e helpers / Playwright).
import test from "node:test";
import assert from "node:assert/strict";
import {
  createAttempt, setStage, copyPendingStages, recordFinal, finalRecord,
} from "../harness/attemptStage.mjs";

test("createAttempt: a fresh mutable per-attempt object (pending, no stage)", () => {
  const a = createAttempt(7);
  assert.equal(a.cycle, 7);
  assert.equal(a.stage, null);
  assert.equal(a.outcome, null);
  assert.equal(a.finalStage, null);
  assert.equal(a.finalAtMs, null);
});

test("setStage: updates the stage IN PLACE (the onStage callback target)", () => {
  const a = createAttempt(1);
  setStage(a, "claim-send");
  assert.equal(a.stage, "claim-send");
  setStage(a, "release-send");
  assert.equal(a.stage, "release-send"); // mutated in place
  assert.equal(setStage(null, "x"), null); // safe no-op
  assert.equal(setStage(undefined, "x"), undefined);
});

test("copyPendingStages: SYNCHRONOUS copy, decoupled from later mutation (cutoff snapshot)", () => {
  const a1 = createAttempt(1); setStage(a1, "claim-send");
  const a2 = createAttempt(2); setStage(a2, "release-result");
  const snap = copyPendingStages([a1, a2]);
  assert.ok(Array.isArray(snap));
  assert.equal(snap.length, 2);
  assert.equal(snap[0].cycle, 1);
  assert.equal(snap[0].stage, "claim-send");
  assert.equal(snap[1].stage, "release-result");
  // later stage changes NEVER overwrite the cutoff snapshot
  setStage(a1, "reclaim-send");
  setStage(a2, "final-release-send");
  assert.equal(snap[0].stage, "claim-send"); // frozen at cutoff
  assert.equal(snap[1].stage, "release-result");
  assert.notEqual(snap[0], a1); // distinct objects, not references
  // the result is a plain array, NOT a promise (synchronous by construction)
  assert.equal(typeof snap.then, "undefined");
});

test("copyPendingStages: EXCLUDES settled attempts (outcome != null) — only pending", () => {
  const pending = createAttempt(1); setStage(pending, "claim-send");
  const settledOk = createAttempt(2); setStage(settledOk, "done"); recordFinal(settledOk, "success", 100);
  const settledFail = createAttempt(3); setStage(settledFail, "claim-send"); recordFinal(settledFail, "failed", 101);
  const snap = copyPendingStages([pending, settledOk, settledFail]);
  assert.equal(snap.length, 1); // only the pending one
  assert.equal(snap[0].cycle, 1);
  assert.equal(snap[0].stage, "claim-send");
});

test("recordFinal: tracks eventual success/failed stage SEPARATELY from the cutoff snapshot", () => {
  const a = createAttempt(1); setStage(a, "reclaim-result");
  const cutoff = copyPendingStages([a]); // snapshot at cutoff
  recordFinal(a, "success", 555);
  assert.equal(a.outcome, "success");
  assert.equal(a.finalStage, "reclaim-result"); // the stage at settlement
  assert.equal(a.finalAtMs, 555);
  // the cutoff snapshot is UNCHANGED by the eventual settlement
  assert.equal(cutoff[0].stage, "reclaim-result");
  assert.equal(cutoff[0].outcome, undefined); // the snapshot carries only cycle+stage
  // an invalid outcome is normalised to null
  const b = createAttempt(2); setStage(b, "x");
  recordFinal(b, "bogus", 1);
  assert.equal(b.outcome, null);
});

test("recordFinal + copyPendingStages: a settled attempt is dropped from a LATER cutoff copy", () => {
  const a = createAttempt(1); setStage(a, "claim-send");
  const first = copyPendingStages([a]);
  assert.equal(first.length, 1);
  recordFinal(a, "success", 10);
  const second = copyPendingStages([a]);
  assert.equal(second.length, 0); // now settled -> not pending
  assert.equal(first[0].stage, "claim-send"); // the earlier snapshot is intact
});

test("finalRecord: bounded eventual view", () => {
  const a = createAttempt(9); setStage(a, "final-release-result");
  recordFinal(a, "failed", 42);
  assert.deepEqual(finalRecord(a), {
    cycle: 9, outcome: "failed", finalStage: "final-release-result", finalAtMs: 42,
  });
  assert.equal(finalRecord(null), null);
});

test("copyPendingStages: non-array input -> empty (fail-safe)", () => {
  assert.deepEqual(copyPendingStages(null), []);
  assert.deepEqual(copyPendingStages(undefined), []);
  assert.deepEqual(copyPendingStages("x"), []);
});