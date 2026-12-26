// Pure-logic self-tests for the gate evaluation (no stack touched).
// Every gate must FAIL CLOSED: missing/empty/zero/negative/NaN/malformed
// measurements, wrong counts, exceeded limits, shortened runs (measured from
// RAW telemetry, never trusted durations), protocol anomalies, unknown
// profiles — never a skip, never a laundered retry, never a zero-that-passes.
import test from "node:test";
import assert from "node:assert/strict";
import {
  evaluatePhaseGates, evaluateRepeatGate, evaluateRunGates, passingMeasurements,
} from "../harness/budgets.mjs";

const BASE_INGEST = 30_000; // 3000 batches x 10 events (full 600s hold)

function phase(name, m) { return { name, measurements: m }; }
function evalPhase(m, phaseName = "base", profileName = "full") {
  return evaluatePhaseGates({ name: phaseName, measurements: m }, { phaseName, profileName });
}
// A passing run-level disk-monitor summary (bounded df sampling of the Docker
// backing fs; >= floor free space; no prompt abort).
function passingDisk() {
  return {
    samples: 100, invalidSamples: 0,
    minFreeKb: 20 * 1024 * 1024, maxFreeKb: 21 * 1024 * 1024,
    belowFloorSamples: 0, aborted: false, abortFreeKb: null,
    spanMs: 1_200_000, startedAt: 0, endedAt: 1_200_000,
    backingDir: "/var/lib/docker", floorKb: 2 * 1024 * 1024, intervalMs: 5000,
    note: "bounded df sampling of the Docker backing fs only; no other-service inspection",
  };
}
function failedIds(r) { return r.gates.filter((g) => !g.ok).map((g) => g.id); }
function assertGateFailed(r, id) {
  assert.ok(failedIds(r).includes(id), `gate ${id} must fail; got failures: ${failedIds(r).join(",")}`);
}

test("a fully passing base phase passes every gate", () => {
  const r = evalPhase(passingMeasurements({ phase: "base" }));
  assert.equal(r.ok, true, JSON.stringify(r.gates.filter((g) => !g.ok)));
  assert.ok(r.gates.length >= 18);
});

test("NEGATIVE: missing phase / unknown phase name / unknown profile fail closed", () => {
  assert.equal(evaluatePhaseGates({ name: "base" }, { phaseName: "base", profileName: "full" }).ok, false);
  assert.equal(evaluatePhaseGates(null, { phaseName: "base", profileName: "full" }).ok, false);
  const wrongName = evaluatePhaseGates({ name: "x", measurements: passingMeasurements() },
    { phaseName: "other", profileName: "full" });
  assert.equal(wrongName.ok, false);
  assert.equal(wrongName.gates[0].id, "phase-name");
  const unknownProfile = evaluatePhaseGates({ name: "base", measurements: passingMeasurements() },
    { phaseName: "base", profileName: "turbo" });
  assert.equal(unknownProfile.ok, false);
  assert.equal(unknownProfile.gates[0].id, "phase-profile");
});

test("NEGATIVE: an empty measurements object fails EVERY gate (no vacuous passes)", () => {
  const r = evalPhase({});
  assert.equal(r.ok, false);
  for (const g of r.gates) assert.equal(g.ok, false, `${g.id} must fail when missing`);
});

test("NEGATIVE: zero, negative, NaN and malformed values fail their gates", () => {
  // Zero where a positive measurement is required.
  let m = passingMeasurements(); m.ingest.headDelta = 0;
  assertGateFailed(evalPhase(m), "ingest-atomic");
  m = passingMeasurements(); m.outstanding.serverPeakQueuedBytes = 0;
  assertGateFailed(evalPhase(m), "outstanding");
  m = passingMeasurements(); m.retained.browserMaxRetainedBytes = 0;
  assertGateFailed(evalPhase(m), "retained");
  m = passingMeasurements(); m.resources.serverRssPeakMb = 0;
  assertGateFailed(evalPhase(m), "resource-samples");
  // Negative values.
  m = passingMeasurements(); m.metrics.activeConnectionsMin = -1;
  assertGateFailed(evalPhase(m), "live-counts");
  m = passingMeasurements(); m.telemetry.ingestMs = -5;
  assertGateFailed(evalPhase(m), "hold-duration");
  m = passingMeasurements(); m.ingest.measuredRatePerSec = -3;
  assertGateFailed(evalPhase(m), "ingest-rate");
  // NaN / null / malformed (mixed invalid samples).
  m = passingMeasurements(); m.subscribe.samplesMs = [NaN, ...m.subscribe.samplesMs];
  // NaN filtered -> still enough valid samples; but ALL-NaN must fail:
  m = passingMeasurements(); m.subscribe.samplesMs = [NaN, null, "x"];
  assertGateFailed(evalPhase(m), "subscribe-p95");
  m = passingMeasurements(); m.geometryTotalBytes = [NaN];
  assertGateFailed(evalPhase(m), "geometry-total");
  m = passingMeasurements(); m.claim.badgeMs = [undefined];
  assertGateFailed(evalPhase(m), "commit-badge-p95");
  m = passingMeasurements(); m.metrics.ackMismatch = "0"; // string, not number
  assertGateFailed(evalPhase(m), "metrics-integrity");
  m = passingMeasurements(); m.sockets.anomalies = null;
  assertGateFailed(evalPhase(m), "sockets");
});

test("NEGATIVE: shortened runs fail — measured from RAW telemetry, not trusted fields", () => {
  // A phase claiming a long hold but with SHORT raw spans must fail:
  const m = passingMeasurements();
  m.telemetry = { ingestMs: 300_000, metricsMs: 601_000, resourceMs: 600_000 };
  assertGateFailed(evalPhase(m), "hold-duration");
  m.telemetry = { ingestMs: 600_500, metricsMs: 10_000, resourceMs: 600_000 };
  assertGateFailed(evalPhase(m), "hold-duration");
  m.telemetry = { ingestMs: 600_500, metricsMs: 601_000, resourceMs: 1_000 };
  assertGateFailed(evalPhase(m), "hold-duration");
  // The quick profile requires its own (shorter) duration — and a COHERENT
  // quick fixture (120s hold / 3 cycles), since the recorded hold must equal
  // the profile hold and the cycle set must cover the nominal ticks.
  const quick = evalPhase(passingMeasurements({ profileName: "quick" }), "base", "quick");
  assert.equal(quick.ok, true, JSON.stringify(failedIds(quick)));
});

test("NEGATIVE: wrong seed counts (vs CONFIG, not phase-provided) fail", () => {
  let m = passingMeasurements();
  m.seed.nodesActual = 99_999; // one short of the exact 100,000
  assertGateFailed(evalPhase(m), "seed-nodes");
  m.seed.nodesActual = 100_000; m.seed.conversationsActual = 8_751;
  assertGateFailed(evalPhase(m), "seed-conversations");
  m = passingMeasurements(); m.seed.nodesActual = 1_000_000; // base phase at repeat size
  assertGateFailed(evalPhase(m), "seed-nodes");
  // A phase-provided "expected" that disagrees with CONFIG must NOT rescue a
  // wrong count (the gate ignores phase expectations entirely):
  m.seed.nodesActual = 99_999; m.seed.nodesExpected = 99_999;
  assertGateFailed(evalPhase(m), "seed-nodes");
  // The SEED-PAYLOAD count must be EXACTLY 1M in both phases (the total can
  // mask a wrong seed when load events exist): missing/mismatched seed count,
  // nonzero load additions in the BASE phase, or unexpected payloads all fail.
  m = passingMeasurements();
  delete m.seed.eventsSeedActual;
  assertGateFailed(evalPhase(m), "seed-events");
  m = passingMeasurements(); m.seed.eventsSeedActual = 999_999; // one short
  assertGateFailed(evalPhase(m), "seed-events");
  m = passingMeasurements(); m.seed.eventsSeedActual = 1_000_000;
  m.seed.eventsLoadActual = 10; // base phase validates BEFORE ingest: no load yet
  assertGateFailed(evalPhase(m), "seed-events");
  m = passingMeasurements(); m.seed.eventsUnexpectedData = 1; // foreign payload
  assertGateFailed(evalPhase(m), "seed-events");
});

test("NEGATIVE: seed-validation requires the true-DFS/grants/visibility evidence (never counts alone)", () => {
  // Counts + sqlValidationOk + spot checks alone are NOT enough: the
  // independent true-DFS / grants / V5-visibility validation must be present
  // and EVERY check must report zero mismatch rows.
  let m = passingMeasurements();
  delete m.seed.trueDfs; // missing evidence fails (never a skip)
  assertGateFailed(evalPhase(m), "seed-validation");
  m = passingMeasurements(); m.seed.trueDfs = []; // empty never passes
  assertGateFailed(evalPhase(m), "seed-validation");
  m = passingMeasurements(); m.seed.trueDfs = m.seed.trueDfs.slice(0, 3); // too few checks
  assertGateFailed(evalPhase(m), "seed-validation");
  m = passingMeasurements(); m.seed.trueDfs[0].mismatches = 1; // a mismatch row
  assertGateFailed(evalPhase(m), "seed-validation");
  m = passingMeasurements(); m.seed.trueDfs[1].mismatches = "0"; // string, not number
  assertGateFailed(evalPhase(m), "seed-validation");
  // The full zero-mismatch set passes.
  assert.equal(evalPhase(passingMeasurements()).ok, true);
});

test("NEGATIVE: journal/head mismatch and event-count drift fail", () => {
  let m = passingMeasurements();
  m.ingest.journalInRange = 3099; // != headDelta
  assertGateFailed(evalPhase(m), "ingest-atomic");
  m = passingMeasurements(); m.ingest.activityJournal = 2999; // != batches
  assertGateFailed(evalPhase(m), "ingest-atomic");
  m = passingMeasurements(); m.ingest.eventsSqlDelta = 29_990;
  assertGateFailed(evalPhase(m), "ingest-events-exact");
  m = passingMeasurements(); m.ingest.batches = 0;
  assertGateFailed(evalPhase(m), "ingest-events-exact");
});

test("NEGATIVE: missing/mismatched independent post-hold activity equivalence fails", () => {
  // The ingest loop's own bookkeeping is NOT the expected side: the gate
  // requires the SOURCE-table recomputation evidence and zero mismatches.
  let m = passingMeasurements();
  delete m.ingest.activityProjectionChecked; // missing evidence fails (never a skip)
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  m = passingMeasurements(); m.ingest.activityProjectionChecked = false;
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  m = passingMeasurements(); m.ingest.activityProjectionMismatch = 1; // a mismatch row
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  m = passingMeasurements(); m.ingest.activityProjectionMismatch = "0"; // string, not number
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  m = passingMeasurements(); m.ingest.activityProjectionFamilies = 0; // nothing checked
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  // EXACT checked-row coverage: a vacuous/missing-rows pass is impossible —
  // the checked count must equal families x (1 + denseRunsPerRoot).
  m = passingMeasurements(); delete m.ingest.activityProjectionCheckedRows;
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  m = passingMeasurements(); m.ingest.activityProjectionCheckedRows = 10; // short coverage
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  m = passingMeasurements(); m.ingest.activityProjectionCheckedRows = "120"; // string, not number
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  m = passingMeasurements(); m.ingest.activityProjectionFamilies = 2; // coverage must scale with families
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  // The zero-mismatch evidence passes.
  assert.equal(evalPhase(passingMeasurements()).ok, true);
});

test("NEGATIVE: protocol anomalies (reset/stale/gap/dup/closure) fail the sockets gate", () => {
  for (const key of ["reset", "staleGeneration", "seqGap", "duplicate", "patchGap",
    "badTotal", "anchorLost", "closedUnexpectedly", "malformed"]) {
    const m = passingMeasurements();
    m.sockets.anomalies[key] = 1;
    assertGateFailed(evalPhase(m), "sockets");
  }
  const m = passingMeasurements();
  m.sockets.setupLost = true;
  assertGateFailed(evalPhase(m), "sockets");
  m.sockets.setupLost = false; m.sockets.observerOverflow = true;
  assertGateFailed(evalPhase(m), "sockets");
  m.sockets.observerOverflow = false; m.sockets.observerErrors = 2;
  assertGateFailed(evalPhase(m), "sockets");
  m.sockets.observerErrors = 0; m.sockets.otherRawConnected = 15; // silently fewer clients
  assertGateFailed(evalPhase(m), "sockets");
});

test("NEGATIVE: patch-gap generation-bound gate RECOMPUTES reconciliation — forged matches / bad arithmetic / mismatch fail (REPAIR 3b)", () => {
  // overflow > 0 -> the dedicated gate fails (explicit signal, never silent).
  let m = passingMeasurements();
  m.sockets.patchGapOverflow = 3;
  assertGateFailed(evalPhase(m), "patch-gap-generation-bound");
  // MISSING patchGapOverflow -> fails CLOSED (no vacuous pass on absent data).
  m = passingMeasurements();
  delete m.sockets.patchGapOverflow;
  assertGateFailed(evalPhase(m), "patch-gap-generation-bound");
  // FORGED matches=true: the flag CLAIMS reconciliation, but the ACTUAL
  // breakdown does NOT (entries total 3, the independent counter is 5). The
  // gate RECOMPUTES from the breakdown -> FAIL (the flag is NEVER trusted).
  m = passingMeasurements();
  m.sockets.patchGapReconciliation = { breakdownSum: 3, patchGapSum: 5, overflow: 0, matches: true };
  m.sockets.patchGapByGeneration = [
    { role: "ana", subId: "s1", generation: 1, patches: 2, baseBehind: 2, baseAhead: 0,
      nextNotBasePlus1: 1, throughDecrease: 0, totalPatchGap: 3 },
  ];
  m.sockets.anomalies.patchGap = 5; // independent counter disagrees with the breakdown (3)
  assertGateFailed(evalPhase(m), "patch-gap-generation-bound");
  // FORGED entry arithmetic: totalPatchGap (4) != the sum of the reasons (0),
  // even though the (false) total would EQUAL the independent counter (4).
  m = passingMeasurements();
  m.sockets.patchGapByGeneration = [
    { role: "ana", subId: "s1", generation: 1, patches: 1, baseBehind: 0, baseAhead: 0,
      nextNotBasePlus1: 0, throughDecrease: 0, totalPatchGap: 4 },
  ];
  m.sockets.anomalies.patchGap = 4;
  assertGateFailed(evalPhase(m), "patch-gap-generation-bound");
  // MISSING breakdown (not an array) -> fails CLOSED.
  m = passingMeasurements();
  delete m.sockets.patchGapByGeneration;
  assertGateFailed(evalPhase(m), "patch-gap-generation-bound");
  // VALID reconciliation: the per-entry reason totals sum to the independent
  // counter -> PASS (each entry's arithmetic is validated too).
  m = passingMeasurements();
  m.sockets.patchGapByGeneration = [
    { role: "ana", subId: "s1", generation: 1, patches: 2, baseBehind: 1, baseAhead: 0,
      nextNotBasePlus1: 1, throughDecrease: 0, totalPatchGap: 2 },
    { role: "ben", subId: "s2", generation: 2, patches: 1, baseBehind: 0, baseAhead: 1,
      nextNotBasePlus1: 0, throughDecrease: 1, totalPatchGap: 2 },
  ];
  m.sockets.anomalies.patchGap = 4; // 2 + 2
  assert.ok(evalPhase(m).gates.find((x) => x.id === "patch-gap-generation-bound").ok === true,
    "a valid recomputed reconciliation must pass");
  // zero overflow + the empty fixture breakdown -> the gate passes (fixture green).
  m = passingMeasurements();
  m.sockets.patchGapOverflow = 0;
  const g = evalPhase(m).gates.find((x) => x.id === "patch-gap-generation-bound");
  assert.ok(g !== undefined && g.ok === true,
    "patch-gap-generation-bound must pass at zero overflow");
});

test("NEGATIVE: routing-metrics gate FAILS CLOSED (no pending pass): missing/unavailable/invalid/regressed/inconsistent/zero", () => {
  const validStart = { routingDecisions: 10, routingSkips: 4, routingRefreshes: 6, windowReadsAvoided: 4, journalProofQueries: 3, windowReads: 12, forcedRefreshes: 2, readWaitCount: 8, readWaitNanos: 1_000_000, windowReadNanos: 2_000_000 };
  const validEnd = { routingDecisions: 20, routingSkips: 8, routingRefreshes: 12, windowReadsAvoided: 8, journalProofQueries: 7, windowReads: 30, forcedRefreshes: 5, readWaitCount: 20, readWaitNanos: 5_000_000, windowReadNanos: 6_000_000 };
  // The healthy fixture PASSES (valid strict snapshots, monotone, invariants, positive).
  assert.equal(evalPhase(passingMeasurements()).gates.find((x) => x.id === "routing-metrics").ok, true);
  // MISSING routing -> fail closed.
  let m = passingMeasurements();
  delete m.routing;
  assertGateFailed(evalPhase(m), "routing-metrics");
  // UNAVAILABLE (endpoint pending) -> NOW FAILS (the pending pass is REMOVED).
  m = passingMeasurements();
  m.routing = { available: false, start: null, end: null };
  assertGateFailed(evalPhase(m), "routing-metrics");
  // Snapshot with an EXTRA own key (not exact ten) -> fail.
  m = passingMeasurements();
  m.routing = { available: true, start: { ...validStart, extra: 1 }, end: validEnd };
  assertGateFailed(evalPhase(m), "routing-metrics");
  // Snapshot with a negative counter -> fail.
  m = passingMeasurements();
  m.routing = { available: true, start: { ...validStart, routingSkips: -1 }, end: validEnd };
  assertGateFailed(evalPhase(m), "routing-metrics");
  // REGRESSED counter (end < start) -> fail (strict deltas recomputed in gate).
  m = passingMeasurements();
  m.routing = { available: true, start: validStart, end: { ...validEnd, windowReads: 5 } };
  assertGateFailed(evalPhase(m), "routing-metrics");
  // Invariant violation (decisions != skips + refreshes) -> fail.
  m = passingMeasurements();
  m.routing = { available: true, start: { ...validStart, routingDecisions: 99 }, end: validEnd };
  assertGateFailed(evalPhase(m), "routing-metrics");
  // ZERO routing (decisions delta == 0) -> fail (decisions must be positive).
  m = passingMeasurements();
  m.routing = { available: true, start: validStart, end: { ...validStart } };
  assertGateFailed(evalPhase(m), "routing-metrics");
});

test("NEGATIVE: routing-metrics gate requires EVERY activity counter POSITIVE per hold (REPAIR 3c)", () => {
  const validStart = { routingDecisions: 10, routingSkips: 4, routingRefreshes: 6, windowReadsAvoided: 4, journalProofQueries: 3, windowReads: 12, forcedRefreshes: 2, readWaitCount: 8, readWaitNanos: 1_000_000, windowReadNanos: 2_000_000 };
  const validEnd = { routingDecisions: 20, routingSkips: 8, routingRefreshes: 12, windowReadsAvoided: 8, journalProofQueries: 7, windowReads: 30, forcedRefreshes: 5, readWaitCount: 20, readWaitNanos: 5_000_000, windowReadNanos: 6_000_000 };
  // Zeroing ANY ONE activity counter's delta (invariants stay valid, monotone
  // holds) -> FAIL. These counters are NOT linked by the logical invariants,
  // so each can be zeroed independently while decisions == skips + refreshes
  // and avoided == skips still hold.
  for (const k of ["journalProofQueries", "windowReads", "windowReadNanos", "forcedRefreshes", "readWaitCount"]) {
    const m = passingMeasurements();
    m.routing = { available: true, start: validStart, end: { ...validEnd, [k]: validStart[k] } }; // delta = 0
    assertGateFailed(evalPhase(m), "routing-metrics");
  }
  // routingSkips / windowReadsAvoided are invariant-linked. A hold with a skips
  // delta of 0 (but decisions > 0 via refreshes) -> FAIL (skips must be positive).
  const m2 = passingMeasurements();
  m2.routing = { available: true, start: validStart,
    end: { routingDecisions: 16, routingSkips: 4, routingRefreshes: 12, windowReadsAvoided: 4,
      journalProofQueries: 7, windowReads: 30, forcedRefreshes: 5, readWaitCount: 20,
      readWaitNanos: 5_000_000, windowReadNanos: 6_000_000 } };
  // invariants at end: 16 == 4 + 12 AND 4 == 4 (valid); skips/avoided deltas are 0.
  assertGateFailed(evalPhase(m2), "routing-metrics");
  // The fully-positive fixture PASSES every routing counter.
  assert.equal(evalPhase(passingMeasurements()).gates.find((x) => x.id === "routing-metrics").ok, true);
});

test("claim-visibility-p95: PASS on a valid SEPARATE distribution; FAIL closed on missing/failure/invalid/over-budget/timeout>15000", () => {
  // The fully-passing fixture (visibilityMs 13x70 — one per cycle, equal to each
  // actionFact sendToVisibleMs — zero failures, timeout 15000) passes.
  assert.equal(evalPhase(passingMeasurements()).gates.find((x) => x.id === "claim-visibility-p95").ok, true);
  // MISSING visibility measurement -> fail closed (no vacuous pass).
  let m = passingMeasurements();
  delete m.claim.visibilityMs;
  assertGateFailed(evalPhase(m), "claim-visibility-p95");
  // A visibility FAILURE (timeout/no-visibility/rejection) -> fail (never laundered).
  m = passingMeasurements();
  m.claim.visibilityFailures = [{ cycle: 1, reason: "absent: badge never observed" }];
  assertGateFailed(evalPhase(m), "claim-visibility-p95");
  // INVALID (negative) visibility sample -> fail (counted, never dropped).
  m = passingMeasurements();
  m.claim.visibilityMs = [-5, ...m.claim.visibilityMs];
  assertGateFailed(evalPhase(m), "claim-visibility-p95");
  // p95 OVER budget -> fail.
  m = passingMeasurements();
  m.claim.visibilityMs = Array.from({ length: 13 }, () => 300);
  assertGateFailed(evalPhase(m), "claim-visibility-p95");
  // timeoutMs ABOVE the 15000 ceiling -> fail.
  m = passingMeasurements();
  m.claim.visibilityTimeoutMs = 15_001;
  assertGateFailed(evalPhase(m), "claim-visibility-p95");
  // MISSING timeoutMs -> fail closed.
  m = passingMeasurements();
  delete m.claim.visibilityTimeoutMs;
  assertGateFailed(evalPhase(m), "claim-visibility-p95");
});

test("release-visibility-p95: PASS on a valid SEPARATE distribution; FAIL closed on missing/failure/invalid/over-budget", () => {
  // The fully-passing fixture (releaseVisibilityMs 13x70 — one per cycle, equal
  // to each release actionFact sendToVisibleMs — zero failures) passes.
  assert.equal(evalPhase(passingMeasurements()).gates.find((x) => x.id === "release-visibility-p95").ok, true);
  // MISSING release visibility measurement -> fail closed.
  let m = passingMeasurements();
  delete m.claim.releaseVisibilityMs;
  assertGateFailed(evalPhase(m), "release-visibility-p95");
  // A release visibility FAILURE -> fail (never laundered).
  m = passingMeasurements();
  m.claim.releaseVisibilityFailures = [{ cycle: 1, reason: "absent: badge never observed" }];
  assertGateFailed(evalPhase(m), "release-visibility-p95");
  // INVALID (negative) release sample -> fail (counted, never dropped).
  m = passingMeasurements();
  m.claim.releaseVisibilityMs = [-5, ...m.claim.releaseVisibilityMs];
  assertGateFailed(evalPhase(m), "release-visibility-p95");
  // p95 OVER budget -> fail.
  m = passingMeasurements();
  m.claim.releaseVisibilityMs = Array.from({ length: 13 }, () => 300);
  assertGateFailed(evalPhase(m), "release-visibility-p95");
});

test("NEGATIVE: unexplained ignored ACKs / resets on healthy clients fail metrics-integrity", () => {
  // Late LEGITIMATE superseded-generation ACKs are tolerated, but only up to
  // the harness's own superseded-ACK count:
  let m = passingMeasurements();
  m.metrics.ackMismatch = m.metrics.supersededAckTotal + 1; // unexplained mismatch
  assertGateFailed(evalPhase(m), "metrics-integrity");
  m = passingMeasurements();
  m.metrics.acksCurrent = 0; // no current-generation ACKs at all
  assertGateFailed(evalPhase(m), "metrics-integrity");
  // Resets are never tolerated on healthy clients (any reason):
  for (const key of ["resetStaleBase", "resetJournalGap", "resetAccessRevoked", "resetOversize"]) {
    const r = passingMeasurements();
    r.metrics[key] = 1;
    assertGateFailed(evalPhase(r), "metrics-integrity");
  }
  const bad = passingMeasurements();
  bad.metrics.invalidSamples = 1; // hidden invalid metrics samples
  assertGateFailed(evalPhase(bad), "metrics-integrity");
  // The same invalid-sample count surfaces in the outstanding evidence too:
  const m2 = passingMeasurements();
  m2.outstanding.invalidSamples = 1;
  assertGateFailed(evalPhase(m2), "outstanding");
});

test("explained superseded ACKs (ackMismatch <= supersededAckTotal) pass", () => {
  const m = passingMeasurements();
  m.metrics.ackMismatch = 3; // == supersededAckTotal (3): every mismatch explained
  assert.equal(evalPhase(m).ok, true);
  m.metrics.ackMismatch = 0;
  assert.equal(evalPhase(m).ok, true);
});

test("NEGATIVE: live-count violations fail (min < 20, max > 21, wrong end)", () => {
  let m = passingMeasurements(); m.metrics.activeConnectionsMin = 19;
  assertGateFailed(evalPhase(m), "live-counts");
  m = passingMeasurements(); m.metrics.activeConnectionsMax = 22;
  assertGateFailed(evalPhase(m), "live-counts");
  m = passingMeasurements(); m.metrics.activeConnectionsEnd = 19;
  assertGateFailed(evalPhase(m), "live-counts");
  m = passingMeasurements(); m.metrics.activeWindowSubsMin = 19;
  assertGateFailed(evalPhase(m), "live-counts");
});

test("NEGATIVE: missing/empty resource samples fail (pool-wait/drops/bytes/activity must be real)", () => {
  let m = passingMeasurements(); m.resources.serverRssSamples = 0;
  assertGateFailed(evalPhase(m), "resource-samples");
  m = passingMeasurements(); m.resources.pgSamples = null;
  assertGateFailed(evalPhase(m), "resource-samples");
  m = passingMeasurements(); m.resources.serverCpuSamples = 1;
  assertGateFailed(evalPhase(m), "resource-samples");
  // Metrics counters present-but-required fields missing:
  m = passingMeasurements(); delete m.metrics.poolWaitCountDelta;
  assertGateFailed(evalPhase(m), "metrics-integrity");
  m = passingMeasurements(); delete m.metrics.droppedGenerationsDelta;
  assertGateFailed(evalPhase(m), "metrics-integrity");
  m = passingMeasurements(); delete m.metrics.queueBytesTotalDelta;
  assertGateFailed(evalPhase(m), "metrics-integrity");
});

test("NEGATIVE: CPU calibration gate fails on invalid clkTck / pageSizeKb / cpuUnits / negative-NaN peak-or-steady / zero samples", () => {
  // The passing baseline (clkTck=100, serverCpuPeakPct=90, 119 samples) passes.
  assert.ok(!failedIds(evalPhase(passingMeasurements())).includes("resource-cpu-calibrated"),
    "calibrated baseline must pass resource-cpu-calibrated");
  // Missing / non-positive clkTck -> uncalibrated -> fail.
  let m = passingMeasurements(); delete m.resources.clkTck;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); m.resources.clkTck = 0;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); m.resources.clkTck = -100;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  // Negative or non-finite CPU peak -> fail (a wrong divisor / bad input must
  // never pass as load; 100% == one logical CPU, so the value is >= 0).
  m = passingMeasurements(); m.resources.serverCpuPeakPct = -1;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); m.resources.serverCpuPeakPct = NaN;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); m.resources.serverCpuPeakPct = null;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  // Fractional clkTck -> NOT a positive integer -> fail (the divisor is an
  // integer tick count; a float signals a mis-parsed calibration).
  m = passingMeasurements(); m.resources.clkTck = 100.5;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  // pageSizeKb must be VALID (the sampler has NO bytes-vs-KiB fallback): a
  // missing, zero, negative, or non-finite page size fails closed — a wrong
  // unit would be a 1024x RSS error.
  m = passingMeasurements(); delete m.resources.pageSizeKb;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); m.resources.pageSizeKb = 0;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); m.resources.pageSizeKb = -4;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); m.resources.pageSizeKb = NaN;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  // cpuUnits must be the EXACT recorded string (no misrepresented units).
  m = passingMeasurements(); m.resources.cpuUnits = "percent-of-host";
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); delete m.resources.cpuUnits;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  // STEADY CPU must be finite and >= 0 as well as the peak (a negative or
  // non-finite steady figure is as invalid as a negative peak).
  m = passingMeasurements(); m.resources.serverCpuSteadyPct = -1;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); m.resources.serverCpuSteadyPct = NaN;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  m = passingMeasurements(); delete m.resources.serverCpuSteadyPct;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
  // Zero CPU samples -> nothing calibrated -> fail.
  m = passingMeasurements(); m.resources.serverCpuSamples = 0;
  assertGateFailed(evalPhase(m), "resource-cpu-calibrated");
});

test("NEGATIVE: geometry TOTAL and detail bounds fail on overflow / missing band", () => {
  let m = passingMeasurements(); m.geometryTotalBytes = [300 * 1024];
  assertGateFailed(evalPhase(m), "geometry-total");
  m = passingMeasurements(); m.geometryBandMissing = 1;
  assertGateFailed(evalPhase(m), "geometry-total");
  m = passingMeasurements(); m.geometryTotalBytes = []; // empty never passes as 0
  assertGateFailed(evalPhase(m), "geometry-total");
  m = passingMeasurements(); m.windowTotalBytes = [5 * 1024 * 1024];
  assertGateFailed(evalPhase(m), "window-detail");
});

test("NEGATIVE: stalled reader without observed disconnect / counter / healthy proof fails", () => {
  for (const mutate of [
    (m) => { m.stalled.disconnectedObserved = false; },
    (m) => { m.stalled.stalledDisconnectsDelta = 0; },
    (m) => { m.stalled.healthyBudgetsHeld = false; },
    (m) => { m.stalled.disconnectMs = 999_000; },
    (m) => { m.stalled.disconnectMs = 0; },
  ]) {
    const m = passingMeasurements();
    mutate(m);
    assertGateFailed(evalPhase(m), "stalled-reader");
  }
});

test("NEGATIVE: missing server-ack or contention samples fail", () => {
  let m = passingMeasurements(); m.ackByteAudit.harnessSum = 0;
  assertGateFailed(evalPhase(m), "server-ack-recorded");
  m = passingMeasurements(); m.ackByteAudit.serverDelta = 100; // < harness sum
  assertGateFailed(evalPhase(m), "server-ack-recorded");
  m = passingMeasurements(); m.contention.samples = 0; // best-effort empty is not evidence
  assertGateFailed(evalPhase(m), "contention-sampled");
  m = passingMeasurements(); m.contention.claimLockSamples = 0;
  assertGateFailed(evalPhase(m), "contention-sampled");
});

test("NEGATIVE: dishonest or non-WebGL renderer / zero camera movement fails evidence-honest", () => {
  let m = passingMeasurements(); m.raf.hardwareFrameBudgetVerified = true; // NEVER allowed
  assertGateFailed(evalPhase(m), "evidence-honest");
  m = passingMeasurements(); m.raf.renderer = "unknown";
  assertGateFailed(evalPhase(m), "evidence-honest");
  m = passingMeasurements(); m.raf.webgl2 = false;
  assertGateFailed(evalPhase(m), "evidence-honest");
  // Camera-based movement must be DEMONSTRATED for BOTH gesture kinds:
  m = passingMeasurements(); m.raf.zoomMoved = 0;
  assertGateFailed(evalPhase(m), "evidence-honest");
  m = passingMeasurements(); m.raf.panMoved = 0;
  assertGateFailed(evalPhase(m), "evidence-honest");
  m = passingMeasurements(); m.raf.liveSamples = 0; // readiness never stable/live
  assertGateFailed(evalPhase(m), "evidence-honest");
  m = passingMeasurements(); m.raf.intervals = 0; // software RAF must be MEASURED
  assertGateFailed(evalPhase(m), "evidence-honest");
  m = passingMeasurements(); m.raf.note = "hardware verified"; // must say NOT verified
  assertGateFailed(evalPhase(m), "evidence-honest");
  m = passingMeasurements(); m.raf.note = "movement via retained bytes"; // no camera claim
  assertGateFailed(evalPhase(m), "evidence-honest");
});

test("minimum sample counts scale with hold time (quick stays exercisable)", () => {
  // A COHERENT quick fixture (120s / 3 cycles). The PURE sample-count arrays
  // scale down to the quick floors; the STRUCTURAL claim-cycle set stays at the
  // nominal count (ONE cycle per nominal tick), and the per-cycle visibility /
  // badge series stay at one sample PER CYCLE (= 3 for quick) — thinning them
  // would break integrated coherence, not just the latency floor.
  const m = passingMeasurements({ profileName: "quick" });
  m.subscribe.samplesMs = [180, 210]; // 2 samples (quick subscribe floor)
  m.retained.samples = 2;
  m.resources.serverRssSamples = 2; m.resources.pgSamples = 2; m.resources.serverCpuSamples = 2;
  const quick = evalPhase(m, "base", "quick");
  assert.equal(quick.ok, true, JSON.stringify(failedIds(quick)));
  // The same thin samples do NOT pass the full 600s profile.
  assert.equal(evalPhase(m, "base", "full").ok, false);
});

test("claim latency gate scaled lower bound: quick accepts ONE badge sample (SEPARATE from integrated coherence)", () => {
  // The LATENCY gate's floor scales with the hold: quick claimCyclesMin = 1
  // (full = 4). Assert commit-badge-p95 SPECIFICALLY accepts a single badge
  // sample under quick — the scaled lower-bound, tested IN ISOLATION. The
  // integrated coherence (claim-action-facts) separately requires one badge
  // sample PER CYCLE (= 3 for quick), so a 1-sample badgeMs passes the latency
  // floor while FAILING integrated coherence.
  const m = passingMeasurements({ profileName: "quick" });
  m.claim.badgeMs = [150]; // 1 sample (quick latency floor)
  const r = evalPhase(m, "base", "quick");
  assert.equal(r.gates.find((g) => g.id === "commit-badge-p95").ok, true, "latency gate 1-sample floor (quick)");
  assert.equal(r.gates.find((g) => g.id === "claim-action-facts").ok, false, "integrated coherence needs one badge per cycle (3)");
  // The FULL profile requires 4 cycles' worth — a single sample fails the floor.
  const mFull = passingMeasurements(); // full: 13 cycles
  mFull.claim.badgeMs = [150];
  assert.equal(evalPhase(mFull, "base", "full").gates.find((g) => g.id === "commit-badge-p95").ok, false, "full latency floor is 4");
});

test("claim-db-effects gates ZERO failed attempts; missing count evidence fails closed", () => {
  // A RECORDED failed claim attempt fails the gate (per-attempt metadata persisted).
  let m = passingMeasurements();
  m.claim.failedAttempts = [{ cycle: 3, atMs: 1, kind: "cycle-error", detail: "cycle 3 failed: blocked" }];
  m.claim.failedAttemptsCount = 1;
  m.claim.dbEffectsOk = false;
  assertGateFailed(evalPhase(m), "claim-db-effects");
  // MISSING failedAttemptsCount evidence fails closed (never a zero-that-passes).
  m = passingMeasurements();
  delete m.claim.failedAttemptsCount;
  assertGateFailed(evalPhase(m), "claim-db-effects");
  // The passing baseline (zero failed attempts) still passes every gate.
  const pass = evalPhase(passingMeasurements());
  assert.equal(pass.ok, true, JSON.stringify(failedIds(pass)));
});

test("patch-frame-correlation: PASS when EVERY cycle has a CLAIM + RELEASE match; unrelated traffic is NOT a failure", () => {
  const pass = evalPhase(passingMeasurements());
  assert.equal(pass.gates.find((x) => x.id === "patch-frame-correlation").ok, true);
  // Unrelated frames counted separately never fail the gate.
  const m = passingMeasurements();
  m.claim.patchCorrelation.unrelatedFrames = 50;
  assert.equal(evalPhase(m).gates.find((x) => x.id === "patch-frame-correlation").ok, true);
});

test("patch-frame-correlation NEGATIVE: missing evidence / count mismatch / missing per-action match FAIL closed", () => {
  // MISSING patchCorrelation evidence fails closed (never a silent pass).
  let m = passingMeasurements();
  delete m.claim.patchCorrelation;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // cycles not an array fails closed.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles = "nope";
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // COUNT mismatch: correlated cycles != executed claim cycles.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles = m.claim.patchCorrelation.cycles.slice(0, 12); // 12 != 13
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // A cycle MISSING its CLAIM match fails closed with the per-cycle reason.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[4].claim = null;
  m.claim.patchCorrelation.cycles[4].claimMiss = "timeout-no-matching-frame";
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // A cycle MISSING its RELEASE match fails closed.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[7].release = null;
  m.claim.patchCorrelation.cycles[7].releaseMiss = "no-matching-claim-op";
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // A cycle whose release is a NON-match (matched:false) fails.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[2].release = { matched: false, reason: "no-matching-claim-op" };
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
});

test("patch-frame-correlation NEGATIVE #2: shallow pseudo-match / missing timing / stale generation / gappy watermark / duplicate cycle / swapped owner / bad rev FAIL closed", () => {
  // A SHALLOW {matched:true} (no real evidence) is NEVER accepted.
  let m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim = { matched: true };
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // MISSING host receipt timing.
  m = passingMeasurements();
  delete m.claim.patchCorrelation.cycles[0].claim.receivedAt;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // STALE generation (0).
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].release.generation = 0;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // NON-CONTIGUOUS watermark (next != base + 1).
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim.next = 99;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // DUPLICATE cycle id.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[1].cycle = m.claim.patchCorrelation.cycles[0].cycle;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // SWAPPED owner: a CLAIM record whose owner is null is invalid.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim.owner = null;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // INVALID claimRev (junk).
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].release.claimRev = "1junk";
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
});

test("claim-action-facts: PASS on coherent per-cycle facts; missing/duplicate/negative/owner/rev/count problems FAIL closed", () => {
  // The coherent fixture passes.
  const pass = evalPhase(passingMeasurements());
  assert.equal(pass.gates.find((x) => x.id === "claim-action-facts").ok, true);
  // MISSING actionFacts fails closed.
  let m = passingMeasurements();
  delete m.claim.actionFacts;
  assertGateFailed(evalPhase(m), "claim-action-facts");
  // A DUPLICATE claim fact for one cycle (two claims, same cycle) fails.
  m = passingMeasurements();
  m.claim.actionFacts.push({ ...m.claim.actionFacts[0] });
  assertGateFailed(evalPhase(m), "claim-action-facts");
  // A NEGATIVE offset fails.
  m = passingMeasurements();
  m.claim.actionFacts[0].sendToResultMs = -5;
  assertGateFailed(evalPhase(m), "claim-action-facts");
  // A claim fact with a null owner fails (owner must be a non-empty string).
  m = passingMeasurements();
  m.claim.actionFacts[0].owner = null;
  assertGateFailed(evalPhase(m), "claim-action-facts");
  // An INVALID rev (leading zero — not canonical) fails.
  m = passingMeasurements();
  m.claim.actionFacts[1].rev = "07";
  assertGateFailed(evalPhase(m), "claim-action-facts");
  // Cycle-count incoherence (facts for 13 cycles but 1 executed) fails.
  m = passingMeasurements();
  m.claim.cycles = 1;
  assertGateFailed(evalPhase(m), "claim-action-facts");
});

// ======================================================================
// M2-D scale-gates: CROSS-VALIDATION / CADENCE / ATTRIBUTION negative
// controls. Each mutation introduces exactly ONE incoherence; the matching
// gate must FAIL CLOSED (never a skip, never a laundered pass).
// ======================================================================

test("M2-D cross-validation NEGATIVE: swapped identity / wrong node target / stale watch / numeric subId / contradictory miss / malformed rev-through / missing timing FAIL closed", () => {
  // WRONG node identity: a patch nodeId that is NOT the CONFIG-derived claim
  // target (cycle % FIXTURE.claimRoots) fails the patch gate.
  let m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim.nodeId = "n-wrong-target";
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // SWAPPED owner: a CLAIM patch record carrying a null owner (release shape).
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim.owner = null;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // STALE WATCH: a patch subId that is NOT the cycle's watchSubId.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim.subId = "some-other-sub";
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // STALE WATCH (generation): a patch generation != watchGeneration.
  m = passingMeasurements();
  const c0 = m.claim.patchCorrelation.cycles[0];
  c0.release.generation = c0.watchGeneration + 1;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // NUMERIC subId: the OLD `!isNum(rec.subId)` bug ACCEPTED numbers and
  // REJECTED the real string; the strengthened gate REJECTS the number (a
  // subId is a bounded STRING on the wire) and the string fixture PASSES.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim.subId = 5;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // CONTRADICTORY MISS: a matched record that ALSO carries a miss reason.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claimMiss = "timeout-no-matching-frame";
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // MALFORMED rev (patch): a non-positive claimRev fails.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim.claimRev = "0";
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // MALFORMED rev (action fact): the fact rev must be canonical positive too.
  m = passingMeasurements();
  m.claim.actionFacts[0].rev = "0";
  assertGateFailed(evalPhase(m), "claim-action-facts");
  // MALFORMED through: a negative / non-numeric through fails.
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim.through = -1;
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].release.through = "x";
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // MISSING timing: dropping matchedReceiptAtMs breaks the exact-offset and
  // cross-validation coherence of the claim action fact.
  m = passingMeasurements();
  delete m.claim.actionFacts[0].matchedReceiptAtMs;
  assertGateFailed(evalPhase(m), "claim-action-facts");
  // The coherent fixture PASSES both gates (string subId accepted).
  const pass = evalPhase(passingMeasurements());
  assert.equal(pass.gates.find((x) => x.id === "patch-frame-correlation").ok, true);
  assert.equal(pass.gates.find((x) => x.id === "claim-action-facts").ok, true);
});

test("M2-D claim-cycle-cadence NEGATIVE: missing / count / duplicate / drift / cadence-step / final-stage / identity-divergence FAIL closed", () => {
  // MISSING cycleTiming fails closed.
  let m = passingMeasurements();
  delete m.claim.cycleTiming;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");
  // COUNT mismatch: cycleTiming entries != nominal ticks (13 at the hold).
  m = passingMeasurements();
  m.claim.cycleTiming = m.claim.cycleTiming.slice(0, 12);
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");
  // DUPLICATE cycle identity within cycleTiming.
  m = passingMeasurements();
  m.claim.cycleTiming[1].cycle = m.claim.cycleTiming[0].cycle;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");
  // DRIFT incoherence: driftMs != actualAt - scheduledAt.
  m = passingMeasurements();
  m.claim.cycleTiming[0].driftMs = 999;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");
  // CADENCE step broken: a scheduledAt gap != the claim interval.
  m = passingMeasurements();
  m.claim.cycleTiming[2].scheduledAt += 1_000;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");
  // MISSING claimFinalStages fails closed.
  m = passingMeasurements();
  delete m.attribution.inFlightCutoffAndSettlement.claimFinalStages;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");
  // A FAILED final outcome is NEVER hidden.
  m = passingMeasurements();
  m.attribution.inFlightCutoffAndSettlement.claimFinalStages[0].outcome = "failed";
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");
  // WRONG finalStage (not the terminal db-effects stage).
  m = passingMeasurements();
  m.attribution.inFlightCutoffAndSettlement.claimFinalStages[0].finalStage = "claim-result";
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");
  // IDENTITY divergence: a finalStage cycle with no matching cycle/action/patch.
  m = passingMeasurements();
  m.attribution.inFlightCutoffAndSettlement.claimFinalStages[0].cycle = 999;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");
  // The coherent fixture passes.
  assert.equal(evalPhase(passingMeasurements()).gates.find((x) => x.id === "claim-cycle-cadence").ok, true);
});

test("M2-D attribution-consistency NEGATIVE: hold-window / cutoff-settlement / pending / failedAttempts mismatch FAIL closed", () => {
  // MISSING attribution fails closed.
  let m = passingMeasurements();
  delete m.attribution;
  assertGateFailed(evalPhase(m), "attribution-consistency");
  // Hold window: ACTUAL end BEFORE the scheduled end.
  m = passingMeasurements();
  m.attribution.holdWindow.holdLoopEndedAt = m.attribution.holdWindow.holdEndsAt - 1;
  assertGateFailed(evalPhase(m), "attribution-consistency");
  // Hold window: holdEndsAt != holdStartedAt + holdMs.
  m = passingMeasurements();
  m.attribution.holdWindow.holdEndsAt += 1;
  assertGateFailed(evalPhase(m), "attribution-consistency");
  // Hold window: measured duration below the profile hold.
  m = passingMeasurements();
  m.attribution.holdWindow.holdStartedAt = m.attribution.holdWindow.holdLoopEndedAt - 1_000;
  assertGateFailed(evalPhase(m), "attribution-consistency");
  // Cutoff disagreement: atHoldEnd.claim != m.claim.inFlightAtHoldEnd.
  m = passingMeasurements();
  m.attribution.inFlightCutoffAndSettlement.atHoldEnd.claim = 1;
  assertGateFailed(evalPhase(m), "attribution-consistency");
  // PENDING/SETTLEMENT mismatch: settled.total != pending sum.
  m = passingMeasurements();
  m.attribution.inFlightCutoffAndSettlement.settled.total = 5;
  assertGateFailed(evalPhase(m), "attribution-consistency");
  // A rejected settlement is never tolerated.
  m = passingMeasurements();
  m.attribution.inFlightCutoffAndSettlement.settled = { total: 0, fulfilled: 0, rejected: 1 };
  assertGateFailed(evalPhase(m), "attribution-consistency");
  // pendingAtCutoff.claimStages length != pending claim count.
  m = passingMeasurements();
  m.attribution.inFlightCutoffAndSettlement.pendingAtCutoff.claimStages = [{ cycle: 1, stage: "claim-send" }];
  assertGateFailed(evalPhase(m), "attribution-consistency");
  // failedAttemptsCount != failedAttempts array length.
  m = passingMeasurements();
  m.claim.failedAttemptsCount = 1; // the persisted array stays empty
  assertGateFailed(evalPhase(m), "attribution-consistency");
  // The coherent fixture passes.
  assert.equal(evalPhase(passingMeasurements()).gates.find((x) => x.id === "attribution-consistency").ok, true);
});

test("M2-D finalization NEGATIVE: owner / visibility / badge-count / release-order / timing / hold / pending-actionFacts mismatches FAIL closed", () => {
  // (A) A CLAIM patch owner must EQUAL the OBSERVED actor (not merely be non-empty).
  let m = passingMeasurements();
  m.claim.patchCorrelation.cycles[0].claim.owner = "ben"; // != claimActorObserved "ana"
  assertGateFailed(evalPhase(m), "patch-frame-correlation");
  // (B) The CLAIM action-fact owner must also equal the observed actor.
  m = passingMeasurements();
  m.claim.actionFacts.find((f) => f.cycle === 1 && f.action === "claim").owner = "ben";
  assertGateFailed(evalPhase(m), "claim-action-facts");
  // A MISSING observed actor fails closed (the owner can no longer be cross-checked).
  m = passingMeasurements();
  delete m.claim.claimActorObserved;
  assertGateFailed(evalPhase(m), "claim-action-facts");

  // (C) One legacy badgeMs sample PER CYCLE (count gated; values independent).
  m = passingMeasurements();
  m.claim.badgeMs = m.claim.badgeMs.slice(0, 12); // 12 != 13 cycles
  assertGateFailed(evalPhase(m), "claim-action-facts");

  // (D) Each ordered visibility sample EQUALS its cycle's sendToVisibleMs.
  m = passingMeasurements();
  m.claim.visibilityMs[3] = 999; // != cycle 4 sendToVisibleMs (70)
  assertGateFailed(evalPhase(m), "claim-action-facts");
  m = passingMeasurements();
  m.claim.releaseVisibilityMs[5] = 888; // != cycle 6 release sendToVisibleMs (70)
  assertGateFailed(evalPhase(m), "claim-action-facts");

  // (E) The RELEASE send must be AFTER both the claim result and the claim patch.
  m = passingMeasurements();
  const cf1 = m.claim.actionFacts.find((f) => f.cycle === 1 && f.action === "claim");
  const rf1 = m.claim.actionFacts.find((f) => f.cycle === 1 && f.action === "release");
  rf1.hostSendAtMs = cf1.hostResultAtMs - 1; // release send BEFORE the claim result
  assertGateFailed(evalPhase(m), "claim-action-facts");

  // (F) driftMs must be a SAFE INTEGER (signed; negative allowed, non-integer fails).
  m = passingMeasurements();
  m.claim.cycleTiming[0].driftMs = 1.5;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");

  // (G) A cycle's ACTUAL start must fall WITHIN the hold window.
  m = passingMeasurements();
  m.claim.cycleTiming[0].actualAt = m.attribution.holdWindow.holdStartedAt - 1; // before the hold
  m.claim.cycleTiming[0].driftMs = m.claim.cycleTiming[0].actualAt - m.claim.cycleTiming[0].scheduledAt;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");

  // (H) A cycle's actual start can never be AFTER its claim host send.
  m = passingMeasurements();
  m.claim.cycleTiming[0].actualAt = m.claim.actionFacts.find((f) => f.cycle === 1 && f.action === "claim").hostSendAtMs + 1;
  m.claim.cycleTiming[0].driftMs = m.claim.cycleTiming[0].actualAt - m.claim.cycleTiming[0].scheduledAt;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");

  // (I) finalAtMs must be >= the cycle's last host result / matched receipt.
  m = passingMeasurements();
  m.attribution.inFlightCutoffAndSettlement.claimFinalStages[0].finalAtMs = 1;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");

  // (J) finalAtMs must be <= the ACTUAL cutoff for a completed-at-cutoff cycle.
  m = passingMeasurements();
  m.attribution.inFlightCutoffAndSettlement.claimFinalStages[0].finalAtMs = m.attribution.holdWindow.holdLoopEndedAt + 1;
  assertGateFailed(evalPhase(m), "claim-cycle-cadence");

  // (K) The SCHEDULED hold must EQUAL the profile hold.
  m = passingMeasurements();
  m.attribution.holdWindow.holdMs = 601_000; // != requiredMs 600000
  assertGateFailed(evalPhase(m), "attribution-consistency");

  // (L) The epoch timestamps must be POSITIVE.
  m = passingMeasurements();
  m.attribution.holdWindow.holdStartedAt = 0;
  assertGateFailed(evalPhase(m), "attribution-consistency");

  // (M) The pending action-fact snapshot is REQUIRED (missing fails closed).
  m = passingMeasurements();
  delete m.attribution.inFlightCutoffAndSettlement.pendingAtCutoff.actionFacts;
  assertGateFailed(evalPhase(m), "attribution-consistency");

  // The coherent fixture passes all four reworked gates.
  const pass = evalPhase(passingMeasurements());
  for (const id of ["patch-frame-correlation", "claim-action-facts", "claim-cycle-cadence", "attribution-consistency"]) {
    assert.equal(pass.gates.find((g) => g.id === id).ok, true, `${id} must pass on the coherent fixture`);
  }
});

test("repeat gate: bounded buffers, TRUE 10x growth (not >=9x)", () => {
  const base = phase("base", passingMeasurements({ phase: "base" }));
  const repM = passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST });
  const rep = phase("10x", repM);
  assert.equal(evaluateRepeatGate(base, rep).ok, true);

  // Retained growth beyond the factor fails.
  const rep2 = phase("10x", passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST }));
  rep2.measurements.retained.browserMaxRetainedBytes = 8_000_000 * 1.5;
  assertGateFailed(evaluateRepeatGate(base, rep2), "repeat-retained-bounded");
  // Detail bytes growth beyond the factor fails.
  const rep3 = phase("10x", passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST }));
  rep3.measurements.windowTotalBytes = [400_000 * 2];
  assertGateFailed(evaluateRepeatGate(base, rep3), "repeat-detail-bounded");
  // NOT a true 10x (only 9x) fails.
  const rep4 = phase("10x", passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST }));
  rep4.measurements.seed.nodesActual = 900_000;
  assertGateFailed(evaluateRepeatGate(base, rep4), "repeat-10x-actual");
});

test("run gates: full acceptance passes; quick is NON-ACCEPTANCE and never accepted", () => {
  const fullPhases = [
    phase("base", passingMeasurements({ phase: "base" })),
    phase("10x", passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST })),
  ];
  const full = evaluateRunGates(fullPhases, { profileName: "full", disk: passingDisk() });
  assert.equal(full.gatesOk, true, JSON.stringify(full.phases.map((p) => failedIds(p))));
  assert.equal(full.ok, true);
  assert.equal(full.acceptance, true);

  // The quick run uses a COHERENT quick fixture (120s hold / 3 cycles) — the
  // recorded hold must equal the profile hold and the cycle set the nominal.
  const quickPhases = [
    phase("base", passingMeasurements({ phase: "base", profileName: "quick" })),
    phase("10x", passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST, profileName: "quick" })),
  ];
  const quick = evaluateRunGates(quickPhases, { profileName: "quick", disk: passingDisk() });
  assert.equal(quick.gatesOk, true, "quick budgets may pass: " + JSON.stringify(quick.phases.map((p) => failedIds(p))));
  assert.equal(quick.acceptance, false);
  assert.equal(quick.ok, false, "a NON-ACCEPTANCE run is NEVER accepted");
  assert.match(quick.acceptanceNote, /NON-ACCEPTANCE/);
});

test("run gates: disk-headroom fails closed (missing / aborted / low / short)", () => {
  const phases = [
    phase("base", passingMeasurements({ phase: "base" })),
    phase("10x", passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST })),
  ];
  // Missing disk evidence entirely: the gate fails (never a skip).
  const noDisk = evaluateRunGates(phases, { profileName: "full" });
  assert.equal(noDisk.gatesOk, false);
  const noDiskGates = noDisk.phases[1].extraGates ?? [];
  assert.ok(noDiskGates.some((g) => g.id === "disk-headroom" && g.ok === false),
    "disk-headroom must be present and failing without evidence");
  // Prompt abort: headroom exhausted mid-run.
  const aborted = passingDisk();
  aborted.aborted = true; aborted.abortFreeKb = 1024;
  const r1 = evaluateRunGates(phases, { profileName: "full", disk: aborted });
  assert.equal(r1.gatesOk, false);
  assert.ok((r1.phases[1].extraGates ?? []).some((g) => g.id === "disk-headroom" && !g.ok && /exhausted/.test(g.detail)));
  // Min free below the floor.
  const low = passingDisk();
  low.minFreeKb = 1024 * 1024; // 1 GiB < 2 GiB floor
  assert.equal(evaluateRunGates(phases, { profileName: "full", disk: low }).gatesOk, false);
  // Too few samples for the profile.
  const few = passingDisk();
  few.samples = 1;
  assert.equal(evaluateRunGates(phases, { profileName: "full", disk: few }).gatesOk, false);
  // Zero span (monitor never really ran).
  const nospan = passingDisk();
  nospan.spanMs = 0;
  assert.equal(evaluateRunGates(phases, { profileName: "full", disk: nospan }).gatesOk, false);
  // ANY invalid disk sample fails closed (an unmeasured window is evidence
  // of nothing — the old <= samples tolerance launders it away).
  const invalidDisk = passingDisk();
  invalidDisk.invalidSamples = 1;
  const rInv = evaluateRunGates(phases, { profileName: "full", disk: invalidDisk });
  assert.equal(rInv.gatesOk, false);
  assert.ok((rInv.phases[1].extraGates ?? []).some((g) => g.id === "disk-headroom" && !g.ok && /invalid disk samples/.test(g.detail)));
  const missingInvalid = passingDisk();
  delete missingInvalid.invalidSamples;
  assert.equal(evaluateRunGates(phases, { profileName: "full", disk: missingInvalid }).gatesOk, false);
});

test("NEGATIVE: unknown profile fails closed at run level", () => {
  const r = evaluateRunGates([phase("base", passingMeasurements())], { profileName: "turbo" });
  assert.equal(r.ok, false);
  assert.equal(r.acceptance, false);
  assert.match(r.acceptanceNote, /FAIL CLOSED/);
  // A missing profile argument also fails closed (no acceptance by default).
  const r2 = evaluateRunGates([phase("base", passingMeasurements())], {});
  assert.equal(r2.ok, false);
});

test("NEGATIVE: phases must be the ordered pair [base, 10x]", () => {
  const good = [
    phase("base", passingMeasurements({ phase: "base" })),
    phase("10x", passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST })),
  ];
  assert.equal(evaluateRunGates(good.slice().reverse(), { profileName: "full" }).ok, false);
  assert.equal(evaluateRunGates(good.slice(0, 1), { profileName: "full" }).ok, false);
  assert.equal(evaluateRunGates(good.concat(good), { profileName: "full" }).ok, false);
  const dupNames = evaluateRunGates([
    phase("base", passingMeasurements({ phase: "base" })),
    phase("base", passingMeasurements({ phase: "base" })),
  ], { profileName: "full" });
  assert.equal(dupNames.ok, false);
});

test("NEGATIVE: event growth must be EXACT (base seed + base ingest == repeat seed)", () => {
  const base = phase("base", passingMeasurements({ phase: "base" }));
  // Repeat seed events off by one (or events multiplied — the old bug):
  const repOff = passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST });
  repOff.seed.eventsActual = 1_000_000 + BASE_INGEST + 1;
  const r = evaluateRunGates([base, phase("10x", repOff)], { profileName: "full" });
  assert.equal(r.ok, false);
  const g = r.phases[1].extraGates.find((x) => x.id === "event-growth-exact");
  assert.equal(g.ok, false);
  // Events multiplied by 10x must fail:
  const repTen = passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST });
  repTen.seed.eventsActual = 10_000_000;
  assert.equal(evaluateRunGates([base, phase("10x", repTen)], { profileName: "full" }).ok, false);
});

test("NEGATIVE: a failing phase fails the run even when acceptance is true", () => {
  const bad = passingMeasurements({ phase: "base" });
  bad.telemetry.ingestMs = 10_000; // shortened run
  const r = evaluateRunGates([
    phase("base", bad),
    phase("10x", passingMeasurements({ phase: "10x", baseIngestEvents: BASE_INGEST })),
  ], { profileName: "full" });
  assert.equal(r.gatesOk, false);
  assert.equal(r.ok, false);
});

test("NEGATIVE: invalid/timeout subscribe samples fail the gate explicitly (never filtered)", () => {
  const m = passingMeasurements();
  // Every observation is retained; invalidity is gated EXPLICITLY — the old
  // silent .filter(Number.isFinite) laundering must fail closed.
  m.subscribe = {
    ...m.subscribe,
    samples: m.subscribe.samplesMs.map((ms) => ({ t: 0, ms })),
    totalSamples: m.subscribe.samplesMs.length + 2,
    invalidSamples: 2,
  };
  const r = evalPhase(m);
  assertGateFailed(r, "subscribe-p95");
  // EXPLICIT invalidSamples === 0 is required: MISSING evidence fails (never
  // a skip that launders invalidity away by omission).
  const m2 = passingMeasurements();
  delete m2.subscribe.invalidSamples;
  assertGateFailed(evalPhase(m2), "subscribe-p95");
  const m3 = passingMeasurements();
  assert.equal(evalPhase(m3).ok, true);
});

test("NEGATIVE: RAW latency arrays reject invalid values even when filtered upstream", () => {
  // A non-finite/negative entry in the RAW samplesMs array fails even though
  // p95 could be computed over the filtered subset (no laundering).
  let m = passingMeasurements();
  m.subscribe.samplesMs = [...m.subscribe.samplesMs, NaN];
  assertGateFailed(evalPhase(m), "subscribe-p95");
  m = passingMeasurements();
  m.subscribe.samplesMs = [...m.subscribe.samplesMs, -1];
  assertGateFailed(evalPhase(m), "subscribe-p95");
  // The FULL retained series is checked too: a null-ms observation fails.
  m = passingMeasurements();
  m.subscribe.samples[5] = { t: 0, ms: null };
  assertGateFailed(evalPhase(m), "subscribe-p95");
  // Hold-end overrun/in-flight evidence must be ZERO (never laundered).
  m = passingMeasurements();
  m.subscribe.overruns = 1;
  assertGateFailed(evalPhase(m), "subscribe-p95");
  m = passingMeasurements();
  m.subscribe.inFlightAtHoldEnd = 2;
  assertGateFailed(evalPhase(m), "subscribe-p95");
  // Claim: explicit invalidSamples + hold-end in-flight cycles.
  m = passingMeasurements();
  m.claim.invalidSamples = 1;
  assertGateFailed(evalPhase(m), "commit-badge-p95");
  m = passingMeasurements();
  delete m.claim.invalidSamples; // missing explicit evidence fails
  assertGateFailed(evalPhase(m), "commit-badge-p95");
  m = passingMeasurements();
  m.claim.inFlightAtHoldEnd = 1;
  assertGateFailed(evalPhase(m), "commit-badge-p95");
  // Retained: THROWN probes + hold-end in-flight probes fail explicitly.
  m = passingMeasurements();
  m.retained.probeErrors = 1;
  assertGateFailed(evalPhase(m), "retained");
  m = passingMeasurements();
  m.retained.inFlightAtHoldEnd = 1;
  assertGateFailed(evalPhase(m), "retained");
  m = passingMeasurements();
  delete m.retained.probeErrors; // missing evidence fails (never a skip)
  assertGateFailed(evalPhase(m), "retained");
});

test("NEGATIVE: attempted tick overlaps fail every cadence gate (never silently lost)", () => {
  // An ATTEMPTED overlap (a measurement tick firing while a previous
  // callback is still in flight) is RECORDED as an error/overrun count and
  // must be ZERO — for subscribe, claim AND retained alike. Missing
  // evidence fails too (never a skip).
  let m = passingMeasurements();
  m.subscribe.overlapAttempts = 1;
  assertGateFailed(evalPhase(m), "subscribe-p95");
  m = passingMeasurements();
  delete m.subscribe.overlapAttempts; // missing evidence fails
  assertGateFailed(evalPhase(m), "subscribe-p95");
  m = passingMeasurements();
  m.claim.overlapAttempts = 2;
  assertGateFailed(evalPhase(m), "commit-badge-p95");
  m = passingMeasurements();
  delete m.claim.overlapAttempts;
  assertGateFailed(evalPhase(m), "commit-badge-p95");
  m = passingMeasurements();
  m.retained.overlapAttempts = 1;
  assertGateFailed(evalPhase(m), "retained");
  m = passingMeasurements();
  delete m.retained.overlapAttempts;
  assertGateFailed(evalPhase(m), "retained");
  // The passing fixture itself must carry explicit ZERO overlap evidence.
  const ok = evalPhase(passingMeasurements());
  assert.equal(ok.ok, true);
});

test("NEGATIVE: event-load equality incl. harness counter; families == min(batches, denseRoots)", () => {
  // The harness's own event count must EQUAL the SQL delta.
  let m = passingMeasurements();
  m.ingest.events = m.ingest.eventsSqlDelta + 1;
  assertGateFailed(evalPhase(m), "ingest-events-exact");
  m = passingMeasurements();
  delete m.ingest.events;
  assertGateFailed(evalPhase(m), "ingest-events-exact");
  // Touched families must equal min(batches, denseRoots) exactly.
  m = passingMeasurements();
  m.ingest.activityProjectionFamilies = 2_999; // one family short
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
  m = passingMeasurements();
  m.ingest.batches = 20_000; // families must now cap at denseRoots
  assertGateFailed(evalPhase(m), "ingest-activity-exact");
});

test("NEGATIVE: seed-validation requires NAMED checks (a bare count can pass the wrong checks)", () => {
  // Same COUNT of entries but the WRONG ids: every required named check must
  // be present and zero-mismatch.
  const m = passingMeasurements();
  m.seed.trueDfs = ["true-dfs-deep-chain", "true-dfs-branching", "grants-read-eligible",
    "visibility-flags", "chain-hidden-recursive"].map((id, i) => ({ id: `wrong-${i}`, mismatches: 0, sample: [] }));
  assertGateFailed(evalPhase(m), "seed-validation");
  // One named check MISSING entirely (four wrong entries + one real).
  const m2 = passingMeasurements();
  m2.seed.trueDfs = [
    { id: "true-dfs-deep-chain", mismatches: 0, sample: [] },
    { id: "true-dfs-branching", mismatches: 0, sample: [] },
    { id: "grants-read-eligible", mismatches: 0, sample: [] },
    { id: "visibility-flags", mismatches: 0, sample: [] },
    { id: "bogus-check", mismatches: 0, sample: [] },
  ];
  assertGateFailed(evalPhase(m2), "seed-validation");
  // A named check present but with a mismatch fails.
  const m3 = passingMeasurements();
  m3.seed.trueDfs[4].mismatches = 1;
  assertGateFailed(evalPhase(m3), "seed-validation");
});

test("NEGATIVE: RAF raw timing completeness — omissions must agree, nothing dropped", () => {
  // Failed read-out: raw frames are NOT silently an empty array.
  let m = passingMeasurements();
  m.raf.rawReadFailed = true;
  assertGateFailed(evalPhase(m), "evidence-honest");
  // Invalid raw frames (nulls/non-finite) fail explicitly.
  m = passingMeasurements();
  m.raf.rawInvalid = 1;
  assertGateFailed(evalPhase(m), "evidence-honest");
  // Omission accounting DISAGREEING with the complete series fails.
  m = passingMeasurements();
  m.raf.intervalOmissions = { nonPositive: 1, overBound: 0 }; // 800 + 1 != 801 - 1
  assertGateFailed(evalPhase(m), "evidence-honest");
  // Missing the complete raw sample series entirely fails.
  m = passingMeasurements();
  delete m.raf.intervalSamples;
  assertGateFailed(evalPhase(m), "evidence-honest");
  // omittedTotal disagreeing with the counter sum fails.
  m = passingMeasurements();
  m.raf.omittedTotal = 5;
  assertGateFailed(evalPhase(m), "evidence-honest");
  // A fully consistent accounting passes.
  assert.equal(evalPhase(passingMeasurements()).ok, true);
});

test("NEGATIVE: seed-validation fails closed (bad sqlValidationOk / failed / missing spot checks)", () => {
  // Counts pass but sqlValidationOk false -> a BAD projection can never pass.
  const m1 = passingMeasurements();
  m1.seed.sqlValidationOk = false;
  assertGateFailed(evalPhase(m1), "seed-validation");
  // One independent spot check failed.
  const m2 = passingMeasurements();
  m2.seed.spotChecks[2] = { id: "wide-vdc", ok: false, value: "0" };
  assertGateFailed(evalPhase(m2), "seed-validation");
  // Spot checks MISSING entirely: no evidence -> fail (never a skip).
  const m3 = passingMeasurements();
  delete m3.seed.spotChecks;
  assertGateFailed(evalPhase(m3), "seed-validation");
  // 10x requires 6 spot checks (extra-root shape included).
  const m4 = passingMeasurements({ phase: "10x" });
  m4.seed.spotChecks = m4.seed.spotChecks.slice(0, 5);
  assertGateFailed(evalPhase(m4, "10x", "full"), "seed-validation");
  // The fully valid fixture passes.
  assert.equal(evalPhase(passingMeasurements()).ok, true);
});

test("NEGATIVE: invalid/negative samples fail latency/bytes gates explicitly (no finiteArr laundering)", () => {
  // Badge: non-finite/negative samples are COUNTED and fail the gate.
  const m1 = passingMeasurements();
  m1.claim.badgeMs = [...m1.claim.badgeMs, -5, NaN];
  assertGateFailed(evalPhase(m1), "commit-badge-p95");
  // Geometry bytes: invalid entries fail (never silently dropped).
  const m2 = passingMeasurements();
  m2.geometryTotalBytes = [...m2.geometryTotalBytes, null, -1];
  assertGateFailed(evalPhase(m2), "geometry-total");
  // Window detail bytes: invalid entries fail.
  const m3 = passingMeasurements();
  m3.windowTotalBytes = [...m3.windowTotalBytes, "x"];
  assertGateFailed(evalPhase(m3), "window-detail");
  // Retained: invalid probes are never laundered to 0.
  const m4 = passingMeasurements();
  m4.retained.invalidSamples = 3;
  assertGateFailed(evalPhase(m4), "retained");
  // Subscribe: invalid/timeout samples fail (retained, never filtered).
  const m5 = passingMeasurements();
  m5.subscribe.invalidSamples = 1;
  assertGateFailed(evalPhase(m5), "subscribe-p95");
});

test("NEGATIVE: teardown-clean fails on close failures or missing evidence", () => {
  const m1 = passingMeasurements();
  m1.teardown = { closeFailures: ["socket: boom"] };
  assertGateFailed(evalPhase(m1), "teardown-clean");
  const m2 = passingMeasurements();
  delete m2.teardown; // missing evidence fails closed
  assertGateFailed(evalPhase(m2), "teardown-clean");
  const m3 = passingMeasurements();
  m3.teardown = { closeFailures: [] };
  assert.equal(evalPhase(m3).ok, true);
});
