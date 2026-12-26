// harness/routingMetrics.mjs
//
// M2-INVALIDATION-1D: instrumentation for C's FIXED, separate synthetic
// loopback endpoint `GET /dark-forest/m2-routing-metrics`. This module is PURE
// (no fetch, no Playwright, no I/O) — fully testable with fake snapshots. The
// endpoint's class-name path may be PENDING; this module consumes the FIXED
// INTERFACE (the exact counter names below), NOT the implementation.
//
// Counters are CUMULATIVE (monotonic over a run). Per hold we take START and
// END snapshots and report END - START deltas. A counter must NOT REGRESS (a
// decrease signals a counter reset / inconsistency). TWO LOGICAL invariants
// hold on every snapshot:
//   routingDecisions      == routingSkips + routingRefreshes
//   windowReadsAvoided    == routingSkips
// `windowReadsAvoided == routingSkips` counts LOGICALLY SUPPRESSED refresh
// calls — it is NOT a claim of PHYSICAL DB-read savings (singleflight may
// coalesce physical reads, so physical savings can differ). NO hardware
// promises are made anywhere in this module.

// EXACT counter set of the routing-metrics endpoint (the stable interface).
export const ROUTING_COUNTERS = [
  "routingDecisions",
  "routingSkips",
  "routingRefreshes",
  "windowReadsAvoided",
  "journalProofQueries",
  "windowReads",
  "forcedRefreshes",
  "readWaitCount",
  "readWaitNanos",
  "windowReadNanos",
];

// Parse + validate a routing-metrics body. STRICT: EVERY counter must be a
// non-negative safe integer. Returns null for absent / invalid / malformed
// bodies (never coerces a value, never returns or logs the raw payload).
export function parseRoutingMetrics(body) {
  if (body === null || typeof body !== "object" || Array.isArray(body)) return null;
  const out = {};
  for (const k of ROUTING_COUNTERS) {
    const v = body[k];
    if (typeof v !== "number" || !Number.isSafeInteger(v) || v < 0) return null;
    out[k] = v;
  }
  return out;
}

// LOGICAL invariants over ONE parsed snapshot. Returns { ok, violations }.
// A missing snapshot is itself a violation ("missing").
export function routingInvariants(snap) {
  if (snap === null || snap === undefined) return { ok: false, violations: ["missing"] };
  const violations = [];
  if (snap.routingDecisions !== snap.routingSkips + snap.routingRefreshes) {
    violations.push(
      `decisions(${snap.routingDecisions}) != skips(${snap.routingSkips}) + refreshes(${snap.routingRefreshes})`);
  }
  if (snap.windowReadsAvoided !== snap.routingSkips) {
    violations.push(`avoided(${snap.windowReadsAvoided}) != skips(${snap.routingSkips})`);
  }
  return { ok: violations.length === 0, violations };
}

// Per-counter delta (end - start) + a REGRESSION guard. A counter that
// DECREASES between snapshots has regressed (reset / inconsistency). Returns
// { delta, regression } or null if either snapshot is missing.
export function routingDelta(start, end) {
  if (start === null || start === undefined
      || end === null || end === undefined) return null;
  const delta = {};
  const regression = [];
  for (const k of ROUTING_COUNTERS) {
    delta[k] = end[k] - start[k];
    if (delta[k] < 0) regression.push(`${k} regressed ${start[k]} -> ${end[k]}`);
  }
  return { delta, regression };
}

// Bounded numeric REPORT over a delta (the grant's required observations —
// numeric facts ONLY, never payloads). Summarizes: skips / avoided (> 0
// expected under load), journal proof queries, window reads, read-sample
// coverage (read waits observed), and forced refreshes + read/wait timings.
export function routingReport(delta) {
  if (delta === null) return null;
  return {
    decisions: delta.routingDecisions,
    skips: delta.routingSkips,
    refreshes: delta.routingRefreshes,
    windowReadsAvoided: delta.windowReadsAvoided,
    journalProofQueries: delta.journalProofQueries,
    windowReads: delta.windowReads,
    forcedRefreshes: delta.forcedRefreshes,
    readSampleCoverage: delta.readWaitCount, // read waits observed (coverage)
    readWaitNanos: delta.readWaitNanos,
    windowReadNanos: delta.windowReadNanos,
    hasSkips: delta.routingSkips > 0,
    hasAvoided: delta.windowReadsAvoided > 0,
  };
}

// STRICT snapshot validation for the GATE (correction round): a valid routing
// snapshot must have EXACTLY the ten OWN counter keys (no extra own key, none
// missing), each a numeric safe non-negative integer. Returns the snapshot
// (unchanged) or null. The routing-metrics gate uses this to FAIL CLOSED on any
// missing / extra / malformed / negative / non-integer counter — there is NO
// "endpoint pending" pass.
export function strictRoutingSnapshot(snap) {
  if (snap === null || typeof snap !== "object" || Array.isArray(snap)) return null;
  const keys = Object.keys(snap);
  if (keys.length !== ROUTING_COUNTERS.length) return null; // exact key count
  for (const k of ROUTING_COUNTERS) {
    if (!Object.prototype.hasOwnProperty.call(snap, k)) return null; // OWN key present
    const v = snap[k];
    if (typeof v !== "number" || !Number.isSafeInteger(v) || v < 0) return null;
  }
  return snap;
}

// REPAIR (round-19 review #1): validate the ORIGINAL endpoint body and return
// EXACTLY the ten safe own numeric counters as a FRESH object, or null. An
// extra / missing / malformed / negative / non-integer key FAILS via null
// (NEVER stripped, NEVER retained) — so an invalid payload (e.g. an injected
// secret key) can never reach the persisted evidence. Used by the fetch path
// (main.mjs) so the gate never sees a raw invalid field. PURE (no I/O).
export function sanitizeRoutingBody(raw) {
  const strict = strictRoutingSnapshot(raw); // exact 10-key set on the ORIGINAL
  if (strict === null) return null; // extra/missing/malformed -> null (not stripped)
  const out = {};
  for (const k of ROUTING_COUNTERS) out[k] = strict[k]; // fresh, own, numeric only
  return out;
}