// tests/routingMetrics.test.mjs
// Pure tests for the routing-metrics instrumentation (M2-INVALIDATION-1D).
// NO stack, NO endpoint: fake snapshots + REAL malformed/absent telemetry
// verify the STRICT parser, the LOGICAL invariants, the delta/regression
// guards and the bounded numeric report. C's endpoint class-path is PENDING —
// these test the FIXED INTERFACE (the exact counter set), not an implementation.
import test from "node:test";
import assert from "node:assert/strict";
import {
  ROUTING_COUNTERS, parseRoutingMetrics, strictRoutingSnapshot, sanitizeRoutingBody, routingInvariants, routingDelta, routingReport,
} from "../harness/routingMetrics.mjs";

// A valid fake snapshot satisfying BOTH logical invariants:
//   decisions == skips + refreshes  (10 == 4 + 6)
//   avoided   == skips              (4 == 4)
function fakeSnapshot(over = {}) {
  const skips = 4, refreshes = 6;
  return {
    routingDecisions: skips + refreshes, // 10
    routingSkips: skips, // 4
    routingRefreshes: refreshes, // 6
    windowReadsAvoided: skips, // == skips (4)
    journalProofQueries: 3,
    windowReads: 12,
    forcedRefreshes: 2,
    readWaitCount: 8,
    readWaitNanos: 1_000_000,
    windowReadNanos: 2_000_000,
    ...over,
  };
}

test("ROUTING_COUNTERS is the EXACT 10-counter interface", () => {
  assert.equal(ROUTING_COUNTERS.length, 10);
  assert.deepEqual(ROUTING_COUNTERS, [
    "routingDecisions", "routingSkips", "routingRefreshes", "windowReadsAvoided",
    "journalProofQueries", "windowReads", "forcedRefreshes",
    "readWaitCount", "readWaitNanos", "windowReadNanos",
  ]);
});

test("parseRoutingMetrics: a valid body parses to EXACTLY the 10 counters", () => {
  const snap = parseRoutingMetrics(fakeSnapshot());
  assert.ok(snap !== null);
  assert.deepEqual(Object.keys(snap).sort(), [...ROUTING_COUNTERS].sort());
  assert.equal(snap.routingDecisions, 10);
  assert.equal(snap.routingSkips, 4);
});

test("parseRoutingMetrics: ABSENT / malformed telemetry is null (never coerced)", () => {
  assert.equal(parseRoutingMetrics(null), null);
  assert.equal(parseRoutingMetrics(undefined), null);
  assert.equal(parseRoutingMetrics([]), null); // array
  assert.equal(parseRoutingMetrics("not json"), null); // string
  assert.equal(parseRoutingMetrics(42), null); // number
  // Missing a counter:
  const missing = fakeSnapshot();
  delete missing.routingDecisions;
  assert.equal(parseRoutingMetrics(missing), null);
  // Negative counter:
  assert.equal(parseRoutingMetrics(fakeSnapshot({ routingSkips: -1 })), null);
  // Non-integer counter:
  assert.equal(parseRoutingMetrics(fakeSnapshot({ windowReads: 1.5 })), null);
  // Non-number counter (string):
  assert.equal(parseRoutingMetrics(fakeSnapshot({ routingRefreshes: "6" })), null);
  // NaN / Infinity:
  assert.equal(parseRoutingMetrics(fakeSnapshot({ readWaitCount: NaN })), null);
  assert.equal(parseRoutingMetrics(fakeSnapshot({ readWaitCount: Infinity })), null);
});

test("parseRoutingMetrics: extra body fields are IGNORED for the bounded REPORT (exact counter extraction)", () => {
  // The REPORT path extracts ONLY the 10 counters. NOTE (round-19 review #1):
  // this stripping is for the bounded REPORT only — the FETCH path validates the
  // ORIGINAL body via sanitizeRoutingBody (strictRoutingSnapshot) and returns
  // null on ANY extra/malformed key, so an invalid payload is NEVER persisted
  // (see the guard test below).
  const snap = parseRoutingMetrics({ ...fakeSnapshot(), someExtra: "x", classPath: "Foo" });
  assert.ok(snap !== null);
  assert.equal(snap.someExtra, undefined);
  assert.equal(snap.classPath, undefined);
  assert.equal(Object.keys(snap).length, 10);
});

test("round-19 review #1 guard: sanitizeRoutingBody returns EXACTLY ten safe own counters or null — an extra SECRET key FAILS via null (never stripped)", () => {
  // An injected SECRET key in the endpoint body must FAIL via null (never be
  // silently stripped and persisted). sanitizeRoutingBody validates the
  // ORIGINAL via strictRoutingSnapshot, so an extra key rejects to null.
  const withSecret = { ...fakeSnapshot(), secretToken: "sk-evil", apiKey: "leak" };
  assert.equal(sanitizeRoutingBody(withSecret), null); // extra secret keys -> null
  assert.equal(strictRoutingSnapshot(withSecret), null); // the underlying guard agrees
  // A VALID body returns EXACTLY the ten safe OWN numeric counters (fresh object).
  const clean = sanitizeRoutingBody(fakeSnapshot());
  assert.notEqual(clean, null);
  assert.equal(Object.keys(clean).length, 10);
  for (const k of ROUTING_COUNTERS) {
    assert.equal(typeof clean[k], "number");
    assert.ok(Number.isSafeInteger(clean[k]) && clean[k] >= 0);
  }
  // Absent / malformed / missing-counter bodies all fail via null.
  assert.equal(sanitizeRoutingBody(null), null);
  assert.equal(sanitizeRoutingBody([]), null);
  const missing = { ...fakeSnapshot() };
  delete missing.routingSkips;
  assert.equal(sanitizeRoutingBody(missing), null);
  // The REPORT-path parse still strips extras for the bounded report, but the
  // FETCH/gate path never persists a stripped-and-laundered payload.
  const parsed = parseRoutingMetrics({ ...fakeSnapshot(), unexpectedCounter: 99 });
  assert.equal(Object.keys(parsed).length, 10);
  assert.equal(parsed.unexpectedCounter, undefined);
});

test("routingInvariants: decisions == skips + refreshes AND avoided == skips", () => {
  const ok = routingInvariants(parseRoutingMetrics(fakeSnapshot()));
  assert.equal(ok.ok, true);
  assert.deepEqual(ok.violations, []);
  // decisions inconsistency:
  const r1 = routingInvariants(parseRoutingMetrics(fakeSnapshot({ routingDecisions: 99 })));
  assert.equal(r1.ok, false);
  assert.ok(r1.violations.some((v) => /decisions/.test(v)));
  // avoided != skips:
  const r2 = routingInvariants(parseRoutingMetrics(fakeSnapshot({ windowReadsAvoided: 0 })));
  assert.equal(r2.ok, false);
  assert.ok(r2.violations.some((v) => /avoided/.test(v)));
  // missing snapshot:
  const r3 = routingInvariants(null);
  assert.equal(r3.ok, false);
  assert.deepEqual(r3.violations, ["missing"]);
});

test("routingDelta: per-counter end-start + regression guard", () => {
  const start = parseRoutingMetrics(fakeSnapshot());
  const end = parseRoutingMetrics(fakeSnapshot({
    routingDecisions: 20, routingSkips: 8, routingRefreshes: 12,
    windowReadsAvoided: 8, journalProofQueries: 7, windowReads: 30,
    forcedRefreshes: 5, readWaitCount: 20, readWaitNanos: 5_000_000, windowReadNanos: 6_000_000,
  }));
  const d = routingDelta(start, end);
  assert.equal(d.delta.routingDecisions, 10); // 20 - 10
  assert.equal(d.delta.routingSkips, 4); // 8 - 4
  assert.equal(d.delta.windowReads, 18); // 30 - 12
  assert.deepEqual(d.regression, []); // no counter decreased
  // regression: a counter that DECREASES between snapshots:
  const reg = routingDelta(start, parseRoutingMetrics(fakeSnapshot({ windowReads: 5 }))); // 5 < 12
  assert.ok(reg.regression.some((r) => /windowReads regressed/.test(r)));
  // missing snapshot -> null:
  assert.equal(routingDelta(start, null), null);
  assert.equal(routingDelta(null, end), null);
});

test("routingReport: bounded numeric facts (skips/avoided/proof/reads/coverage/forced)", () => {
  const start = parseRoutingMetrics(fakeSnapshot());
  const end = parseRoutingMetrics(fakeSnapshot({
    routingDecisions: 15, routingSkips: 9, routingRefreshes: 6, windowReadsAvoided: 9,
    journalProofQueries: 7, windowReads: 30, forcedRefreshes: 5, readWaitCount: 20,
  }));
  // routingDelta returns { delta, regression }; routingReport consumes the DELTA
  // (exactly as main.mjs does: routingReport(routingDeltaResult?.delta ?? null)).
  const rep = routingReport(routingDelta(start, end).delta);
  assert.equal(rep.skips, 5); // 9 - 4
  assert.equal(rep.windowReadsAvoided, 5); // 9 - 4 (LOGICAL, not physical savings)
  assert.equal(rep.journalProofQueries, 4); // 7 - 3
  assert.equal(rep.windowReads, 18); // 30 - 12
  assert.equal(rep.readSampleCoverage, 12); // 20 - 8
  assert.equal(rep.forcedRefreshes, 3); // 5 - 2
  assert.equal(rep.hasSkips, true);
  assert.equal(rep.hasAvoided, true);
  assert.equal(routingReport(null), null);
});

test("strictRoutingSnapshot: EXACTLY the ten OWN keys, each numeric safe nonneg (gate validation)", () => {
  const snap = {
    routingDecisions: 10, routingSkips: 4, routingRefreshes: 6, windowReadsAvoided: 4,
    journalProofQueries: 3, windowReads: 12, forcedRefreshes: 2,
    readWaitCount: 8, readWaitNanos: 1_000, windowReadNanos: 2_000,
  };
  assert.deepEqual(strictRoutingSnapshot(snap), snap); // valid -> returned unchanged
  assert.equal(strictRoutingSnapshot(null), null);
  assert.equal(strictRoutingSnapshot(undefined), null);
  assert.equal(strictRoutingSnapshot([]), null);
  // EXTRA own key -> null (the EXACT ten are required — no laundering).
  assert.equal(strictRoutingSnapshot({ ...snap, extra: 1 }), null);
  // MISSING key -> null.
  const missing = { ...snap };
  delete missing.routingDecisions;
  assert.equal(strictRoutingSnapshot(missing), null);
  // negative / non-integer / non-number / NaN -> null.
  assert.equal(strictRoutingSnapshot({ ...snap, routingSkips: -1 }), null);
  assert.equal(strictRoutingSnapshot({ ...snap, windowReads: 1.5 }), null);
  assert.equal(strictRoutingSnapshot({ ...snap, routingRefreshes: "6" }), null);
  assert.equal(strictRoutingSnapshot({ ...snap, readWaitCount: NaN }), null);
});