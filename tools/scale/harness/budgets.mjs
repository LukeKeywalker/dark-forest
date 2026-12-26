// DarkForest scale harness — gate evaluation (PURE module, no I/O).
// Fail-closed contract:
//   - MISSING, empty, zero, negative, NaN, null or malformed measurements are
//     gate FAILURES (never a skip, never a zero-that-passes, never a vacuous
//     `.every` on an empty array);
//   - durations are NEVER trusted from the phase: they are computed from RAW
//     telemetry timestamps (ingest batch span, metrics poll span, resource
//     sample span) and must reach the CONFIG-required hold;
//   - seed counts are compared against CONFIG constants (never against
//     phase-provided "expected" values); event growth between phases must be
//     EXACT (repeat seed events == base seed events + base ingest events);
//   - acceptance is DERIVED from the profile name: only "full" is accepted;
//     "quick" is a NON-ACCEPTANCE diagnostic that can never be accepted; an
//     unknown profile fails closed. Diagnostics and acceptance stay separate;
//   - phases must be exactly the ordered pair [base, 10x].
// Exercised by tools/scale/tests/budgets.test.mjs.
import { BUDGETS, LOAD, FIXTURE, FIXTURE_NODE_TOTAL, EVENT_TARGET, REPEAT, claimRootId, claimConvId } from "./config.mjs";
import { expectedBaseCounts, REQUIRED_VALIDATION_CHECK_IDS } from "./seed.mjs";
import { strictRoutingSnapshot, routingDelta, routingInvariants } from "./routingMetrics.mjs";

const isNum = (v) => typeof v === "number" && Number.isFinite(v);
const isArr = (v) => Array.isArray(v);
const finiteArr = (v) => isArr(v) ? v.filter(isNum) : [];
// SAFE non-negative integer (a bounded counter / duration / timestamp).
const isSafeNat = (v) => Number.isSafeInteger(v) && v >= 0;
// Canonical SAFE POSITIVE decimal STRING: digits only, NO leading zero, no
// sign / decimal / exponent / whitespace, value >= 1 and a safe integer. This
// is the claim-rev / claimRev identity discipline (the wire-side analogue is
// frameCorrelation.canonCounter); the gate additionally requires POSITIVE.
const isCanonPosRev = (v) => typeof v === "string" && /^[1-9]\d*$/.test(v) && Number.isSafeInteger(Number(v));
// SAFE sub identity — mirrors frameCorrelation.safeSubId / M2Protocol MaxSubId:
// a non-empty STRING of length <= 64 with NO control characters. The subId is
// a bounded subscription LABEL. (The previous `!isNum(rec.subId)` gate WRONGLY
// rejected the REAL string subId — a subId is NEVER a number on the wire.)
const MAX_SUB_ID_GATE = 64;
const isSafeSubId = (v) => typeof v === "string" && v.length > 0 && v.length <= MAX_SUB_ID_GATE
  && !/[\x00-\x1f\x7f]/.test(v);
// The claim target for a cycle is DERIVED from the cycle id via the CONFIG
// helpers (cycle % FIXTURE.claimRoots) — never a free-form node/conv id. The
// gate recomputes the EXPECTED identity independently of the record.
const claimTargetIndex = (cycle) => cycle % FIXTURE.claimRoots;
const expectedClaimNodeId = (cycle) => claimRootId(claimTargetIndex(cycle));
const expectedClaimConvId = (cycle) => claimConvId(claimTargetIndex(cycle));
// Nominal half-interval scheduled claim-tick count for a hold duration: the
// ticker's FIRST tick lands at floor(interval/2), then every `interval`,
// HALF-OPEN — a tick whose start falls AT/AFTER the hold end NEVER fires, so
// the count is ceil((hold - half) / interval). Derived from the RECORDED hold
// duration, so a real quick run (120s) yields 3 and a full run (600s) yields
// 13 at the 45s claim cadence. Returns -1 for an invalid/non-positive hold.
const nominalClaimTicks = (holdMs) => {
  if (!isSafeNat(holdMs)) return -1;
  const interval = LOAD.claimCycleIntervalMs;
  const half = Math.floor(interval / 2);
  if (holdMs <= half) return 0;
  return Math.ceil((holdMs - half) / interval);
};

const BASE_EVENTS = EVENT_TARGET; // 1,000,000 exact at seed
const BASE_CONVS = expectedBaseCounts().conversations; // config-derived
const REQUIRED_HOLD_MS = { full: 600_000, quick: 120_000 }; // from CONFIG profiles

/** A fully passing measurements object (tests mirror this shape). */
export function passingMeasurements({ phase = "base", baseIngestEvents = 0, profileName = "full" } = {}) {
  const holdMs = profileName === "quick" ? 120_000 : 600_000;
  // A COHERENT claim-cycle timeline. nCycles == the nominal half-interval tick
  // count for THIS profile's hold (full 13 / quick 3). Each cycle STARTS at
  // actualAt (scheduledAt + SIGNED drift); the CLAIM is sent AFTER the start;
  // the RELEASE is sent only AFTER BOTH the claim RESULT and the matching PATCH
  // (the client awaits both — result-vs-patch order is NOT assumed); the cycle
  // SETTLES (finalAtMs) after its last host result / matched receipt but NO
  // LATER than the actual hold cutoff. Visibility samples EQUAL the facts'
  // sendToVisibleMs; badgeMs stays an INDEPENDENT per-cycle distribution.
  const nCycles = nominalClaimTicks(holdMs);
  const HOLD_START = 1_000_000; // synthetic safe-positive epoch
  const half = Math.floor(LOAD.claimCycleIntervalMs / 2);
  const interval = LOAD.claimCycleIntervalMs;
  const timeline = Array.from({ length: nCycles }, (_, i) => {
    const c = i + 1;
    const scheduledAt = HOLD_START + half + i * interval;
    const driftMs = 5; // SIGNED — Node timers may fire early (negative allowed)
    const actualAt = scheduledAt + driftMs;
    const claimSend = actualAt + 10;
    const claimResult = claimSend + 40;
    const claimPatch = claimSend + 55;
    const claimVisible = claimSend + 70;
    const releaseSend = claimSend + 60; // AFTER claimResult (+40) AND claimPatch (+55)
    const releaseResult = releaseSend + 40;
    const releasePatch = releaseSend + 55;
    const releaseVisible = releaseSend + 70;
    const finalAtMs = releasePatch + 100; // settle after the last matched receipt
    return { c, scheduledAt, actualAt, driftMs, claimSend, claimResult, claimPatch, claimVisible, releaseSend, releaseResult, releasePatch, releaseVisible, finalAtMs };
  });
  const ingestEvents = 3_000 * 10;
  const seedEvents = phase === "base" ? BASE_EVENTS : BASE_EVENTS + baseIngestEvents;
  return {
    telemetry: { ingestMs: holdMs + 500, metricsMs: holdMs + 1_000, resourceMs: holdMs },
    seed: {
      nodesActual: phase === "base" ? FIXTURE_NODE_TOTAL : REPEAT.totalNodes,
      conversationsActual: phase === "base" ? BASE_CONVS : BASE_CONVS + REPEAT.extraRoots,
      // eventsActual = TOTAL scale-id events (seed 1M + paced-load additions);
      // eventsSeedActual = the EXACT 1M seed-payload count in BOTH phases;
      // eventsLoadActual/eventsUnexpectedData = independent validation fields.
      eventsActual: seedEvents,
      eventsSeedActual: BASE_EVENTS,
      eventsLoadActual: phase === "base" ? 0 : baseIngestEvents,
      eventsUnexpectedData: 0,
      projectionRowsActual: phase === "base" ? FIXTURE_NODE_TOTAL : REPEAT.totalNodes,
      sourceRowsActual: phase === "base" ? FIXTURE_NODE_TOTAL : REPEAT.totalNodes,
      projectionValidated: true,
      // Hard seed validation: sqlValidationOk + the independent spot checks
      // (5 base / 6 repeat) + the independent true-DFS / grants / V5
      // visibility validation — counts alone can pass a BAD projection.
      sqlValidationOk: true,
      spotChecks: Array.from({ length: phase === "base" ? 5 : 6 }, (_, i) => ({ id: `sc-${i}`, ok: true, value: "1" })),
      // NAMED checks (the gate requires EVERY required id present, not merely
      // a count of entries).
      trueDfs: REQUIRED_VALIDATION_CHECK_IDS.map((id) => ({ id, mismatches: 0, sample: [] })),
    },
    windowChecks: { ok: true, count: 5, detail: "top ok wide ok deep ok anchored ok badges ok" },
    subscribe: {
      samplesMs: Array.from({ length: 38 }, () => 200),
      samples: Array.from({ length: 38 }, () => ({ t: 0, ms: 200 })),
      totalSamples: 38,
      invalidSamples: 0,
      overruns: 0,
      overlapAttempts: 0,
      inFlightAtHoldEnd: 0,
    },
    claim: {
      // One legacy badge sample PER CYCLE — an INDEPENDENT distribution from
      // B's visibility (never pooled; the value need NOT equal sendToVisibleMs).
      badgeMs: Array.from({ length: nCycles }, () => 120),
      invalidSamples: 0,
      cycles: nCycles, dbEffectsOk: true,
      overlapAttempts: 0,
      inFlightAtHoldEnd: 0,
      // The OBSERVED claim actor. The gates require the CLAIM owner in BOTH the
      // patch record AND the action fact to EQUAL this (not merely non-empty);
      // the RELEASE owner is EXPLICITLY null.
      claimActorObserved: "ana",
      // B's VISIBLE claim/release latency — SEPARATE from badgeMs (never pooled).
      // EACH ordered sample EQUALS its cycle's ACTUAL actionFact.sendToVisibleMs
      // (the gate links sample index -> cycleTiming order). Failures retained
      // (never dropped); timeout <= 15000.
      visibilityMs: timeline.map((t) => t.claimVisible - t.claimSend),
      visibilityFailures: [],
      visibilityTimeoutMs: 15_000,
      releaseVisibilityMs: timeline.map((t) => t.releaseVisible - t.releaseSend),
      releaseVisibilityFailures: [],
      // EVERY failed attempt's sanitized metadata (count gated to ZERO).
      failedAttempts: [],
      failedAttemptsCount: 0,
      // M2-D scale-gates: bounded per-cycle ACTION FACTS (claim + first release)
      // on the COHERENT timeline. The gate CROSS-VALIDATES these against
      // patchCorrelation (same cycle: nodeId/convId identity, rev == claimRev,
      // release rev == claim rev + 1, receivedAt == matchedReceiptAtMs, exact
      // offsets, owner == the OBSERVED actor) AND the CONFIG-derived target
      // (cycle % FIXTURE.claimRoots). The RELEASE is sent AFTER both the claim
      // RESULT and the matching PATCH (result-vs-patch order NOT assumed).
      actionFacts: timeline.flatMap((t) => {
        const nodeId = claimRootId(t.c % FIXTURE.claimRoots);
        const convId = claimConvId(t.c % FIXTURE.claimRoots);
        return [
          { cycle: t.c, action: "claim", nodeId, convId, rev: String(t.c), owner: "ana",
            hostClock: "host-event", hostSendAtMs: t.claimSend, hostResultAtMs: t.claimResult, sendToResultMs: t.claimResult - t.claimSend,
            matchedReceiptAtMs: t.claimPatch, matchedClock: "host-event", sendToMatchingPatchMs: t.claimPatch - t.claimSend,
            domClock: "page-dom", domVisibleTsMs: t.claimVisible, sendToVisibleMs: t.claimVisible - t.claimSend },
          { cycle: t.c, action: "release", nodeId, convId, rev: String(t.c + 1), owner: null,
            hostClock: "host-event", hostSendAtMs: t.releaseSend, hostResultAtMs: t.releaseResult, sendToResultMs: t.releaseResult - t.releaseSend,
            matchedReceiptAtMs: t.releasePatch, matchedClock: "host-event", sendToMatchingPatchMs: t.releasePatch - t.releaseSend,
            domClock: "page-dom", domVisibleTsMs: t.releaseVisible, sendToVisibleMs: t.releaseVisible - t.releaseSend },
        ];
      }),
      // Cadence (M2-D scale-gates): SCHEDULED vs ACTUAL start per cycle. The
      // ticker's FIRST tick lands at floor(interval/2) then every interval
      // (half-open). F adds the per-cycle `cycle` identity; the gate RESPECTS
      // the existing scheduledAt/actualAt/driftMs keys (driftMs is SIGNED) and
      // requires the cadence to cover EVERY nominal half-interval scheduled tick.
      cycleTiming: timeline.map((t) => ({ cycle: t.c, scheduledAt: t.scheduledAt, actualAt: t.actualAt, driftMs: t.driftMs })),
      // M2-D scale-gates: PER-CYCLE passive inbound-patch correlation. The gate
      // CROSS-VALIDATES each matched record against the action facts (receivedAt
      // == matchedReceiptAtMs, claimRev == rev, nodeId == the CONFIG-derived
      // target, owner == the OBSERVED actor for a claim / EXPLICIT null for a
      // release) and against the cycle's WATCH identity (subId is a bounded
      // non-empty STRING equal to watchSubId; generation a positive safe integer
      // equal to watchGeneration). via is claim|upsert. The wire stage label is
      // 'full'. A matched record carrying a contradictory miss — or a miss with
      // NO explicit reason — FAILS. NO raw frames/payloads retained.
      patchCorrelation: {
        matches: nCycles * 2,
        unrelatedFrames: 3,
        cycles: timeline.map((t) => {
          const nodeId = claimRootId(t.c % FIXTURE.claimRoots);
          return {
            cycle: t.c,
            watchSubId: "scale-win-claim",
            watchGeneration: 1,
            claim: { matched: true, via: "claim", action: "claim", cycle: t.c, receivedAt: t.claimPatch, clock: "host-event", generation: 1, base: t.c - 1, next: t.c, through: t.c, subId: "scale-win-claim", stage: "full", nodeId, owner: "ana", claimRev: String(t.c) },
            release: { matched: true, via: "upsert", action: "release", cycle: t.c, receivedAt: t.releasePatch, clock: "host-event", generation: 1, base: t.c - 1, next: t.c, through: t.c, subId: "scale-win-claim", stage: "full", nodeId, owner: null, claimRev: String(t.c + 1) },
            claimMiss: null,
            releaseMiss: null,
          };
        }),
      },
    },
    // M2-D scale-gates: bounded attribution metadata — the ACTUAL hold window
    // + in-flight cutoff / eventual settlement. The gate requires the scheduled
    // hold to EQUAL the profile hold, the actual window to be internally coherent
    // (actual end >= scheduled end; safe-positive epochs; actual starts within the
    // hold), agreement with the per-family inFlightAtHoldEnd counts, a REQUIRED
    // pending action-fact snapshot, and settled.total == pending sum == fulfilled
    // + rejected with ZERO rejected.
    attribution: {
      clockDomain: {
        subscribePhases: "one client clock (watch send + phase arrivals) — offsets comparable",
        claim: "one client clock (send / result / other-browser visible) — offsets comparable",
        serverCommit: "NONCOMPARABLE, NOT claimed (commit start unobservable in-browser)",
      },
      holdWindow: {
        clockStart: HOLD_START,
        holdStartedAt: HOLD_START,
        holdEndsAt: HOLD_START + holdMs,
        holdLoopEndedAt: HOLD_START + holdMs + 50,
        holdMs: holdMs,
      },
      inFlightCutoffAndSettlement: {
        atHoldEnd: { subscribe: 0, claim: 0, retained: 0 },
        // Nothing pending at the cutoff: claimStages AND the REQUIRED
        // actionFacts snapshot are BOTH empty (one {cycle,claim,release} per
        // pending id when any exist; [] when none).
        pendingAtCutoff: { subscribe: 0, claim: 0, retained: 0, claimStages: [], actionFacts: [] },
        // One eventual terminal stage per cycle; finalAtMs is the ACTUAL
        // settlement time (>= the cycle's last host result / matched receipt,
        // <= the actual cutoff for a cycle completed at the cutoff).
        claimFinalStages: timeline.map((t) => ({
          cycle: t.c, outcome: "success", finalStage: "db-effects", finalAtMs: t.finalAtMs,
        })),
        settled: { total: 0, fulfilled: 0, rejected: 0 },
      },
    },
    geometryTotalBytes: [120_000, 130_000],
    windowTotalBytes: [400_000],
    geometryBandMissing: 0,
    outstanding: { serverPeakQueuedBytes: 500_000, metricsSamples: 300, invalidSamples: 0 },
    retained: { browserMaxRetainedBytes: 8_000_000, samples: 58, invalidSamples: 0, probeErrors: 0, overlapAttempts: 0, inFlightAtHoldEnd: 0 },
    teardown: { closeFailures: [] },
    metrics: {
      invalidSamples: 0,
      ackMismatch: 2, // explained by late superseded-generation ACKs (<= supersededAckTotal)
      acksCurrent: 400, supersededAckTotal: 3,
      resetStaleBase: 0, resetJournalGap: 0, resetAccessRevoked: 0, resetOversize: 0,
      activeConnectionsMin: 20, activeConnectionsMax: 21, activeConnectionsEnd: 20,
      activeWindowSubsMin: 20, activeWindowSubsEnd: 20,
      ackBytesDelta: 5_000_000, poolWaitCountDelta: 0, droppedGenerationsDelta: 0,
      supersededDroppedDelta: 3, queueBytesTotalDelta: 9_000_000,
    },
    sockets: {
      otherRawConnected: LOAD.otherRawSockets, setupLost: false,
      observerOverflow: false, observerErrors: 0,
      patchGapOverflow: 0,
      // REPAIR 3b: the gate RECOMPUTES the reconciliation from the ACTUAL
      // per-generation breakdown (NEVER the matches flag). The fixture's empty
      // breakdown (0 gaps) reconciles to the independent patchGap counter (0).
      patchGapByGeneration: [],
      patchGapReconciliation: { breakdownSum: 0, patchGapSum: 0, overflow: 0, matches: true },
      anomalies: {
        reset: 0, staleGeneration: 0, seqGap: 0, duplicate: 0, patchGap: 0,
        badTotal: 0, anchorLost: 0, closedUnexpectedly: 0, malformed: 0,
      },
    },
    // Routing metrics (REPAIR 3c): the gate FAILS CLOSED (no pending pass) and
    // requires EVERY routing activity counter POSITIVE per load hold. The
    // fixture carries valid monotone snapshots with positive deltas.
    routing: {
      available: true,
      start: {
        routingDecisions: 10, routingSkips: 4, routingRefreshes: 6, windowReadsAvoided: 4,
        journalProofQueries: 3, windowReads: 12, forcedRefreshes: 2,
        readWaitCount: 8, readWaitNanos: 1_000_000, windowReadNanos: 2_000_000,
      },
      end: {
        routingDecisions: 20, routingSkips: 8, routingRefreshes: 12, windowReadsAvoided: 8,
        journalProofQueries: 7, windowReads: 30, forcedRefreshes: 5,
        readWaitCount: 20, readWaitNanos: 5_000_000, windowReadNanos: 6_000_000,
      },
    },
    stalled: {
      disconnectedObserved: true, disconnectMs: 12_000,
      stalledDisconnectsDelta: 1, healthyBudgetsHeld: true,
    },
    ingest: {
      measuredRatePerSec: 50.1, batches: 3_000, events: ingestEvents,
      headBefore: 100, headEnd: 3200, headDelta: 3100,
      journalInRange: 3100, activityJournal: 3_000, otherJournal: 100,
      eventsSqlDelta: ingestEvents, eventsSqlDeltaExpected: ingestEvents,
      // Independent post-hold projection-activity equivalence (source-table
      // recomputation over the touched dense families).
      activityProjectionChecked: true,
      activityProjectionFamilies: 3_000,
      activityProjectionCheckedRows: 3_000 * (1 + FIXTURE.denseRunsPerRoot),
      activityProjectionMismatch: 0,
    },
    ackByteAudit: { serverDelta: 5_000_000, harnessSum: 5_000_000 },
    resources: {
      serverRssSamples: 120, pgSamples: 118, serverCpuSamples: 119,
      serverRssPeakMb: 400, serverCpuPeakPct: 90, pgRssPeakMb: 500,
      // PROVENANCE (honest): clkTck/pageSizeKb/cpuUnits/serverCpuSteadyPct are
      // SYNTHETIC stand-ins for the runtime calibration the real sampler
      // records (`getconf CLK_TCK` / PAGESIZE); steady=80 pairs with peak=90.
      // serverCpuPeakPct=90 means 90% of ONE logical CPU (100% = one core,
      // Docker convention) — NOT the old invalid raw-jiffies*100/2 figure
      // (which read e.g. 2830% / 1057% for what is really ~56% / ~21%).
      clkTck: 100, pageSizeKb: 4, cpuUnits: "percent-of-one-logical-cpu",
      serverCpuSteadyPct: 80,
    },
    raf: {
      intervals: 800, zoomGestures: 150, panGestures: 150,
      zoomMoved: 140, panMoved: 130, liveSamples: 300, readinessMisses: 4,
      // RAW completeness evidence (gated EXPLICITLY): the complete comparable
      // series + the omission accounting that must AGREE with it.
      intervalSamples: Array.from({ length: 800 }, () => 16.7),
      intervalOmissions: { nonPositive: 0, overBound: 0 },
      rawFrames: 801, rawInvalid: 0, rawReadFailed: false, omittedTotal: 0,
      renderer: "SwiftShader", webgl2: true, hardwareFrameBudgetVerified: false,
      rttP50Ms: 0.4,
      note: "software RAF/camera calibration; ctrl-wheel zoom + pan movement demonstrated via camera attributes; hardware frame budget NOT verified",
    },
    contention: { samples: 30, claimLockSamples: 60 },
  };
}

function p95Or(values) {
  const sorted = [...values].sort((a, b) => a - b);
  const idx = Math.min(sorted.length - 1, Math.ceil(0.95 * sorted.length) - 1);
  return sorted[Math.max(0, idx)];
}

/**
 * Evaluate every gate over one phase's measurements. `phaseName` must be
 * "base" or "10x"; expected counts and the required hold come from CONFIG,
 * never from the phase object. Returns { ok, gates }.
 */
export function evaluatePhaseGates(phase, { phaseName, profileName }) {
  const gates = [];
  const add = (id, ok, budget, measured, detail = "") =>
    gates.push({ id, ok: ok === true, budget, measured: measured ?? null, detail });

  if (phaseName !== "base" && phaseName !== "10x") {
    add("phase-name", false, "phase named 'base' or '10x'", phaseName ?? null);
    return { ok: false, gates };
  }
  const requiredMs = REQUIRED_HOLD_MS[profileName];
  if (!isNum(requiredMs)) {
    add("phase-profile", false, "known profile (full|quick)", profileName ?? null);
    return { ok: false, gates };
  }

  const m = phase?.measurements ?? null;
  if (m === null || typeof m !== "object") {
    add("phase-present", false, "phase measurements present", null, "phase produced no measurements");
    return { ok: false, gates };
  }

  // 1. Independent telemetry: the RAW sample spans must reach the required
  //    hold. The ingest span (startedAt -> lastBatchAt) is measured from the
  //    pacing loop's own timestamps and is GUARANTEED to reach the deadline
  //    (the last batch completes after it) — no slack. The poller spans carry
    // only their own sampling-interval tolerance (metrics 2s, resources 5s).
  const tel = m.telemetry ?? {};
  add("hold-duration",
    isNum(tel.ingestMs) && isNum(tel.metricsMs) && isNum(tel.resourceMs) &&
    tel.ingestMs >= requiredMs &&
    tel.metricsMs >= requiredMs - 5_000 &&
    tel.resourceMs >= requiredMs - 10_000,
    `ingest span >= ${requiredMs}ms; poller spans within interval tolerance (raw telemetry)`,
    isNum(tel.ingestMs) ? `ingest=${tel.ingestMs} metrics=${tel.metricsMs} res=${tel.resourceMs}` : null);

  // 2. Seed counts vs CONFIG constants (exact; phase-provided values ignored).
  const seed = m.seed ?? {};
  const expNodes = phaseName === "base" ? FIXTURE_NODE_TOTAL : REPEAT.totalNodes;
  const expConvs = phaseName === "base" ? BASE_CONVS : BASE_CONVS + REPEAT.extraRoots;
  add("seed-nodes",
    isNum(seed.nodesActual) && seed.nodesActual === expNodes,
    `exactly ${expNodes} nodes (config)`, seed.nodesActual ?? null);
  add("seed-conversations",
    isNum(seed.conversationsActual) && seed.conversationsActual === expConvs,
    `exactly ${expConvs} conversations (config)`, seed.conversationsActual ?? null);
  if (phaseName === "base") {
    // Base phase validates BEFORE any ingest: the TOTAL scale-id events must
    // be exactly the 1M seed, AND the seed-payload count must be exactly 1M
    // (no load additions may exist yet — fail closed otherwise).
    add("seed-events",
      isNum(seed.eventsActual) && seed.eventsActual === BASE_EVENTS &&
      isNum(seed.eventsSeedActual) && seed.eventsSeedActual === BASE_EVENTS &&
      isNum(seed.eventsLoadActual) && seed.eventsLoadActual === 0 &&
      seed.eventsUnexpectedData === 0,
      `exactly ${BASE_EVENTS} total AND seed-payload events; zero load additions; zero unexpected payloads`,
      isNum(seed.eventsActual) ? `total=${seed.eventsActual} seed=${seed.eventsSeedActual} load=${seed.eventsLoadActual}` : null);
  } else {
    // Repeat-phase event growth is checked EXACTLY at run level; the SEED
    // payload count is still EXACTLY 1M here (the repeat adds nodes only) and
    // the load additions are the base-phase ingest (compared at run level).
    add("seed-events-present",
      isNum(seed.eventsActual) && seed.eventsActual >= BASE_EVENTS &&
      isNum(seed.eventsSeedActual) && seed.eventsSeedActual === BASE_EVENTS &&
      seed.eventsUnexpectedData === 0,
      ">= seed events present; seed payload exactly 1M; zero unexpected payloads (exact growth at run level)",
      isNum(seed.eventsActual) ? `total=${seed.eventsActual} seed=${seed.eventsSeedActual}` : null);
  }
  add("seed-projection",
    isNum(seed.projectionRowsActual) && isNum(seed.sourceRowsActual) &&
    seed.projectionRowsActual > 0 && seed.projectionRowsActual === seed.sourceRowsActual &&
    seed.projectionValidated === true,
    "node_flat rows == source rows (> 0)", seed.projectionRowsActual ?? null);

  // 2b. HARD seed validation (fail closed): flat-vs-src counts alone can pass
  //     a BAD projection — sqlValidationOk AND every independent spot check
  //     (deep depth/path, wide vdc, child rank/sort key, root sort key,
  //     [+ extra-root shape on repeat]) AND the independent true-DFS /
  //     grants / V5-visibility validation (>=5 checks, EVERY one with zero
  //     mismatch rows) must pass. Missing evidence fails (never a skip).
  const spotMin = phaseName === "10x" ? 6 : 5;
  const spot = isArr(seed.spotChecks) ? seed.spotChecks : [];
  const trueDfs = isArr(seed.trueDfs) ? seed.trueDfs : [];
  const trueDfsMin = REQUIRED_VALIDATION_CHECK_IDS.length;
  const trueDfsOk = trueDfs.length >= trueDfsMin &&
    trueDfs.every((t) => t !== null && typeof t === "object" &&
      Number.isFinite(t.mismatches) && t.mismatches === 0) &&
    // NAMED-check presence: a bare COUNT can pass with the WRONG checks —
    // every required named check must be present AND zero-mismatch.
    REQUIRED_VALIDATION_CHECK_IDS.every((id) => trueDfs.some(
      (t) => t !== null && typeof t === "object" && t.id === id &&
        Number.isFinite(t.mismatches) && t.mismatches === 0));
  add("seed-validation",
    seed.sqlValidationOk === true && spot.length >= spotMin &&
    spot.every((s) => s !== null && typeof s === "object" && s.ok === true) &&
    trueDfsOk,
    `sqlValidationOk AND >=${spotMin} independent spot checks AND ALL ${trueDfsMin} named true-DFS/grants/visibility checks present, zero-mismatch`,
    spot.length ? `${spot.filter((s) => s && s.ok === true).length}/${spot.length} spot ok; trueDfs=${trueDfs.length} (named+zero-mismatch: ${trueDfsOk})` : "no spot checks",
    seed.sqlValidationOk !== true
      ? "sqlValidationOk not true (counts/projection/spot mismatch)"
      : !spot.every((s) => s && s.ok === true) ? "independent spot check(s) failed"
      : !trueDfsOk ? `named true-DFS/grants/visibility validation missing or mismatched (need ALL of: ${REQUIRED_VALIDATION_CHECK_IDS.join(", ")})` : "");

  // 3. Independent window equivalence (canonical slot order, DB DFS order,
  //    badges; wide/deep/clipped/before-after coverage) — ALL checks pass.
  const wc = m.windowChecks ?? null;
  add("sql-validation",
    wc !== null && wc.ok === true && isNum(wc.count) && wc.count >= BUDGETS.windowChecksMin,
    `>=${BUDGETS.windowChecksMin} window checks, all exact`, wc?.count ?? null, wc?.detail ?? "");

  // 4. Warm subscribe -> first usable window p95 <= 500 ms.
  const sampleScale = requiredMs / 600_000;
  const subscribeSamplesMin = Math.max(2, Math.ceil(BUDGETS.subscribeSamplesMin * sampleScale));
  const sub = m.subscribe ?? {};
  const subRaw = isArr(sub.samplesMs) ? sub.samplesMs : [];
  // Invalid samples are rejected EVEN IF they were filtered away upstream:
  // the RAW latency array itself must contain no non-finite/negative values.
  const subRawInvalid = subRaw.filter((v) => !isNum(v) || v < 0).length;
  const subSamples = subRaw.filter((v) => isNum(v) && v >= 0);
  // The FULL retained series is checked too: every observation must be a
  // valid latency sample (null/missing ms is invalid).
  const subSeries = isArr(sub.samples) ? sub.samples : [];
  const subSeriesInvalid = subSeries.filter(
    (s) => s === null || typeof s !== "object" || !Number.isFinite(s.ms) || s.ms < 0).length;
  // EXPLICIT invalidSamples === 0 (missing evidence fails — never a skip);
  // hold-end overruns/in-flight callbacks are ZERO (never laundered).
  const subInvalid = sub.invalidSamples;
  add("subscribe-p95",
    subSamples.length >= subscribeSamplesMin && p95Or(subSamples) <= BUDGETS.subscribeP95Ms &&
    subInvalid === 0 && subRawInvalid === 0 && subSeriesInvalid === 0 &&
    isNum(sub.totalSamples) && sub.totalSamples === subSeries.length &&
    sub.overruns === 0 && sub.overlapAttempts === 0 && sub.inFlightAtHoldEnd === 0,
    `<=${BUDGETS.subscribeP95Ms}ms p95, >=${subscribeSamplesMin} samples, ZERO invalid samples, ZERO hold-end overruns/overlap attempts/in-flight`,
    subSamples.length ? `${p95Or(subSamples)}ms (n=${subSamples.length}, invalid=${subInvalid})` : null,
    subSamples.length < subscribeSamplesMin ? "insufficient warm samples"
      : subInvalid !== 0 ? `invalid/timeout subscribe samples: ${subInvalid} (retained, never filtered; MISSING evidence fails)`
      : subRawInvalid > 0 || subSeriesInvalid > 0 ? `invalid entries in the RAW latency array/series: raw=${subRawInvalid} series=${subSeriesInvalid}`
      : sub.overruns !== 0 ? `subscribe callbacks landed AFTER the hold loop ended: ${sub.overruns} (recorded, never laundered)`
      : sub.overlapAttempts !== 0 ? `ATTEMPTED subscribe tick overlaps recorded: ${sub.overlapAttempts ?? "missing"} (never silently lost)`
      : sub.inFlightAtHoldEnd !== 0 ? `subscribe callbacks still in flight at hold end: ${sub.inFlightAtHoldEnd}`
      : "");

  // 5. Claim commit -> ACTUAL badge change p95 <= 250 ms.
  const claimCyclesMin = Math.max(1, Math.ceil(BUDGETS.claimCyclesMin * sampleScale));
  const claim = m.claim ?? {};
  // Invalid badge samples are COUNTED, never silently dropped: only real
  // p95 over valid samples, and ANY invalid sample fails the gate.
  const badgeRaw = isArr(claim.badgeMs) ? claim.badgeMs : [];
  const badgeInvalid = badgeRaw.filter((v) => !isNum(v) || v < 0).length;
  const badgeSamples = badgeRaw.filter((v) => isNum(v) && v >= 0);
  // EXPLICIT invalidSamples === 0 (missing evidence fails) and ZERO claim
  // cycles still in flight at the hold end (overruns recorded, never laundered).
  add("commit-badge-p95",
    badgeSamples.length >= claimCyclesMin && p95Or(badgeSamples) <= BUDGETS.commitBadgeP95Ms &&
    badgeInvalid === 0 && claim.invalidSamples === 0 &&
    claim.overlapAttempts === 0 && claim.inFlightAtHoldEnd === 0,
    `<=${BUDGETS.commitBadgeP95Ms}ms p95, >=${claimCyclesMin} cycles, ZERO invalid samples, ZERO overlap attempts, ZERO hold-end in-flight cycles`,
    badgeSamples.length ? `${p95Or(badgeSamples)}ms (n=${badgeSamples.length}, invalid=${badgeInvalid})` : null,
    badgeInvalid > 0 ? `invalid/negative badge samples: ${badgeInvalid} (retained, never filtered)`
      : claim.invalidSamples !== 0 ? `explicit invalidSamples missing/nonzero: ${claim.invalidSamples ?? "missing"}`
      : claim.overlapAttempts !== 0 ? `ATTEMPTED claim tick overlaps recorded: ${claim.overlapAttempts ?? "missing"} (never silently lost)`
      : claim.inFlightAtHoldEnd !== 0 ? `claim cycles still in flight at hold end: ${claim.inFlightAtHoldEnd} (recorded, never laundered)`
      : claim.dbEffectsOk === false ? "DB audit effects failed" : "");
  // 5b. B's VISIBLE claim-badge p95 — a SEPARATE distribution from
  //     commit-badge-p95 (NEVER pooled). Fail-closed: a missing/invalid
  //     visibility measurement, ANY visibility failure, or timeoutMs > 15000
  //     FAILS. Invalid samples are counted, never dropped.
  const visRaw = isArr(claim.visibilityMs) ? claim.visibilityMs : [];
  const visInvalid = visRaw.filter((v) => !isNum(v) || v < 0).length;
  const visSamples = visRaw.filter((v) => isNum(v) && v >= 0);
  const visFailures = isArr(claim.visibilityFailures) ? claim.visibilityFailures.length : -1;
  add("claim-visibility-p95",
    visSamples.length >= claimCyclesMin && p95Or(visSamples) <= BUDGETS.commitBadgeP95Ms &&
    visInvalid === 0 && visFailures === 0 && isNum(claim.visibilityTimeoutMs) && claim.visibilityTimeoutMs <= 15_000,
    `B's VISIBLE claim-badge p95 <=${BUDGETS.commitBadgeP95Ms}ms (SEPARATE from commit-badge), >=${claimCyclesMin} samples, ZERO invalid, ZERO visibility failures, timeoutMs <=15000`,
    visSamples.length ? `${p95Or(visSamples)}ms (n=${visSamples.length}, invalid=${visInvalid}, failures=${visFailures})` : null,
    !isArr(claim.visibilityMs) ? "visibility measurement missing (fail closed)"
      : visFailures !== 0 ? `claim badge visibility failures: ${visFailures} (timeout/no-visibility/rejection — never laundered)`
      : visInvalid > 0 ? `invalid/negative visibility samples: ${visInvalid} (retained, never filtered)`
      : visSamples.length < claimCyclesMin ? "insufficient visibility samples"
      : p95Or(visSamples) > BUDGETS.commitBadgeP95Ms ? `visibility p95 ${p95Or(visSamples)}ms > ${BUDGETS.commitBadgeP95Ms}ms`
      : !isNum(claim.visibilityTimeoutMs) || claim.visibilityTimeoutMs > 15_000 ? `visibility timeoutMs ${claim.visibilityTimeoutMs ?? "missing"} > 15000 or missing`
      : "");
  // 5c. B's VISIBLE FIRST-RELEASE p95 — a SEPARATE distribution from BOTH
  //     commit-badge-p95 and claim-visibility-p95 (NEVER pooled). Fail-closed:
  //     a missing/invalid measurement, ANY failure, or timeoutMs > 15000 FAILS.
  const relVisRaw = isArr(claim.releaseVisibilityMs) ? claim.releaseVisibilityMs : [];
  const relVisInvalid = relVisRaw.filter((v) => !isNum(v) || v < 0).length;
  const relVisSamples = relVisRaw.filter((v) => isNum(v) && v >= 0);
  const relVisFailures = isArr(claim.releaseVisibilityFailures) ? claim.releaseVisibilityFailures.length : -1;
  add("release-visibility-p95",
    relVisSamples.length >= claimCyclesMin && p95Or(relVisSamples) <= BUDGETS.commitBadgeP95Ms &&
    relVisInvalid === 0 && relVisFailures === 0 && isNum(claim.visibilityTimeoutMs) && claim.visibilityTimeoutMs <= 15_000,
    `B's VISIBLE first-RELEASE p95 <=${BUDGETS.commitBadgeP95Ms}ms (SEPARATE distribution), >=${claimCyclesMin} samples, ZERO invalid, ZERO failures, timeoutMs <=15000`,
    relVisSamples.length ? `${p95Or(relVisSamples)}ms (n=${relVisSamples.length}, invalid=${relVisInvalid}, failures=${relVisFailures})` : null,
    !isArr(claim.releaseVisibilityMs) ? "release visibility measurement missing (fail closed)"
      : relVisFailures !== 0 ? `first-release visibility failures: ${relVisFailures} (timeout/no-visibility/rejection — never laundered)`
      : relVisInvalid > 0 ? `invalid/negative release visibility samples: ${relVisInvalid} (retained, never filtered)`
      : relVisSamples.length < claimCyclesMin ? "insufficient release visibility samples"
      : p95Or(relVisSamples) > BUDGETS.commitBadgeP95Ms ? `release visibility p95 ${p95Or(relVisSamples)}ms > ${BUDGETS.commitBadgeP95Ms}ms`
      : !isNum(claim.visibilityTimeoutMs) || claim.visibilityTimeoutMs > 15_000 ? `visibility timeoutMs ${claim.visibilityTimeoutMs ?? "missing"} > 15000 or missing`
      : "");
  // EVERY failed claim attempt is persisted (m.claim.failedAttempts) and its
  // COUNT gated to ZERO (additive evidence requirement — never a weakening):
  // missing count evidence fails closed, same as a missing DB-effect result.
  add("claim-db-effects",
    claim.dbEffectsOk === true && isNum(claim.cycles) && claim.cycles >= claimCyclesMin &&
    isNum(claim.failedAttemptsCount) && claim.failedAttemptsCount === 0,
    "attributed DB effects per cycle; ZERO failed claim attempts (per-attempt metadata persisted)",
    claim.cycles ?? null,
    !isNum(claim.failedAttemptsCount) ? "failedAttemptsCount evidence missing (fail closed)"
      : claim.failedAttemptsCount !== 0 ? `failed claim attempts: ${claim.failedAttemptsCount} (per-attempt sanitized metadata in m.claim.failedAttempts)`
      : claim.dbEffectsOk === false ? "DB audit effects failed" : "");

  // M2-D scale-gates: PER-CYCLE indices SHARED by the patch-correlation and
  // action-facts gates so each record is CROSS-VALIDATED against its
  // counterpart (NEVER validated in isolation — contradictory pseudo-success
  // must fail). Keys are the EXACT cycle ids; a duplicate/invalid id is caught
  // by the iterating gate, the index keeps the FIRST well-formed entry.
  const afByCycle = new Map(); // cycle -> { claim: fact|null, release: fact|null }
  if (isArr(claim.actionFacts)) {
    for (const f of claim.actionFacts) {
      const cyc = f?.cycle;
      if (!Number.isSafeInteger(cyc) || cyc < 1) continue;
      if (!afByCycle.has(cyc)) afByCycle.set(cyc, { claim: null, release: null });
      const slot = afByCycle.get(cyc);
      if (f.action === "claim" && slot.claim === null) slot.claim = f;
      else if (f.action === "release" && slot.release === null) slot.release = f;
    }
  }
  const pcByCycle = new Map(); // cycle -> cycle record
  if (isArr(claim.patchCorrelation?.cycles)) {
    for (const c of claim.patchCorrelation.cycles) {
      const cyc = c?.cycle;
      if (!Number.isSafeInteger(cyc) || cyc < 1) continue;
      if (!pcByCycle.has(cyc)) pcByCycle.set(cyc, c);
    }
  }

  // REPAIR (round-19 review #3) + M2-D scale-gates: PER-CYCLE passive inbound
  // m2.patch frame correlation, CROSS-VALIDATED against the action facts. EVERY
  // executed claim cycle must carry an inbound-patch match for BOTH the CLAIM
  // and the FIRST RELEASE (keyed by the EXACT cycle); a missing match is an
  // EXPLICIT failed gate with the per-cycle reason. A matched record is
  // validated IN CONTEXT: its subId is a bounded non-empty STRING equal to the
  // cycle's watchSubId (the old `!isNum(rec.subId)` gate WRONGLY rejected the
  // real string subId — a subId is NEVER a number on the wire), its generation
  // a positive safe integer equal to watchGeneration, its nodeId the
  // CONFIG-derived claim target, its claimRev the SAME canonical positive
  // decimal string as the action fact's rev, its receivedAt the SAME host
  // receipt time as the action fact's matchedReceiptAtMs, and via is
  // claim|upsert. A matched record carrying a contradictory miss reason — or a
  // missed action with NO explicit reason — FAILS. Unrelated traffic is counted
  // separately and is NEVER a failure. NO result-before-patch order is
  // asserted (commit is not observable). Only the bounded snapshot is read.
  {
    const pc = claim.patchCorrelation;
    const pcCycles = isArr(pc?.cycles) ? pc.cycles : null;
    const executed = isNum(claim.cycles) ? claim.cycles : null;
    let pcOk = true;
    let pcDetail = "";
    const pcMeasured = pcCycles ? pcCycles.length : null;
    if (pcCycles === null) {
      pcOk = false;
      pcDetail = "claim.patchCorrelation.cycles evidence missing (fail closed)";
    } else if (executed === null) {
      pcOk = false;
      pcDetail = "claim.cycles evidence missing (fail closed)";
    } else if (pcCycles.length !== executed) {
      pcOk = false;
      pcDetail = `correlated cycles ${pcCycles.length} != executed claim cycles ${executed}`;
    } else {
      const seen = new Set();
      const problems = [];
      for (const c of pcCycles) {
        const cyc = c?.cycle;
        if (!Number.isSafeInteger(cyc) || cyc < 1 || seen.has(cyc)) {
          problems.push(`cycle ${cyc ?? "?"}: invalid or DUPLICATE cycle id`);
          continue;
        }
        seen.add(cyc);
        // The cycle's WATCH identity — the subscription the patch must have
        // arrived on. subId is a bounded non-empty STRING (never a number).
        const watchSubId = c?.watchSubId;
        const watchGeneration = c?.watchGeneration;
        if (!isSafeSubId(watchSubId)) problems.push(`cycle ${cyc}: watchSubId is not a bounded non-empty string`);
        if (!isSafeNat(watchGeneration) || watchGeneration < 1) problems.push(`cycle ${cyc}: watchGeneration is not a positive safe integer (${watchGeneration ?? "missing"})`);
        const af = afByCycle.get(cyc); // the action facts for THIS cycle (cross-validation)
        for (const action of ["claim", "release"]) {
          const rec = c?.[action];
          const miss = c?.[`${action}Miss`];
          const matched = rec !== null && typeof rec === "object" && rec.matched === true;
          if (!matched) {
            // A miss is a FAILED cycle match; the reason is reported (explicit
            // reason expected, but the absence of a match fails regardless).
            problems.push(`cycle ${cyc} ${action}: no match (${miss ?? "missing"})`);
            continue;
          }
          // CONTRADICTION: a matched record must NOT carry a miss reason.
          if (miss !== null && miss !== undefined) problems.push(`cycle ${cyc} ${action}: matched record carries a contradictory miss reason (${miss})`);
          if (!isSafeNat(rec.receivedAt)) problems.push(`cycle ${cyc} ${action}: unsafe/missing host receipt time (${rec.receivedAt ?? "missing"})`);
          if (rec.clock !== "host-event") problems.push(`cycle ${cyc} ${action}: bad clock label (${rec.clock ?? "missing"})`);
          if (!isSafeNat(rec.generation) || rec.generation < 1) problems.push(`cycle ${cyc} ${action}: generation is not a positive safe integer (${rec.generation ?? "missing"})`);
          else if (isSafeNat(watchGeneration) && rec.generation !== watchGeneration) problems.push(`cycle ${cyc} ${action}: generation ${rec.generation} != watchGeneration ${watchGeneration} (stale/other watch)`);
          if (!isSafeNat(rec.base) || !isSafeNat(rec.next) || !isSafeNat(rec.through)) problems.push(`cycle ${cyc} ${action}: watermark not safe integers (base=${rec.base ?? "?"} next=${rec.next ?? "?"} through=${rec.through ?? "?"})`);
          else if (rec.next !== rec.base + 1) problems.push(`cycle ${cyc} ${action}: non-contiguous watermark (base=${rec.base} next=${rec.next})`);
          if (!isSafeSubId(rec.subId)) problems.push(`cycle ${cyc} ${action}: subId is not a bounded non-empty string (${JSON.stringify(rec.subId) ?? "missing"})`);
          else if (isSafeSubId(watchSubId) && rec.subId !== watchSubId) problems.push(`cycle ${cyc} ${action}: subId '${rec.subId}' != watchSubId '${watchSubId}' (other watch)`);
          if (rec.via !== "claim" && rec.via !== "upsert") problems.push(`cycle ${cyc} ${action}: via is not claim|upsert (${rec.via ?? "missing"})`);
          if (rec.cycle !== cyc) problems.push(`cycle ${cyc} ${action}: record cycle ${rec.cycle ?? "?"} != ${cyc}`);
          if (rec.action !== action) problems.push(`cycle ${cyc} ${action}: record action ${rec.action ?? "?"} != ${action}`);
          if (rec.nodeId !== expectedClaimNodeId(cyc)) problems.push(`cycle ${cyc} ${action}: nodeId '${rec.nodeId ?? "?"}' != CONFIG claim target '${expectedClaimNodeId(cyc)}'`);
          if (action === "claim" && (typeof claim.claimActorObserved !== "string" || claim.claimActorObserved.length === 0 || rec.owner !== claim.claimActorObserved)) problems.push(`cycle ${cyc} claim: owner '${rec.owner ?? "?"}' != OBSERVED actor '${claim.claimActorObserved ?? "?"}'`);
          if (action === "release" && rec.owner !== null) problems.push(`cycle ${cyc} release: owner is not EXPLICITLY null`);
          if (!isCanonPosRev(rec.claimRev)) problems.push(`cycle ${cyc} ${action}: claimRev is not a canonical positive decimal string (${rec.claimRev ?? "missing"})`);
          // CROSS-validation against the action facts (same cycle + action).
          const fact = af ? af[action] : null;
          if (fact === null || fact === undefined) {
            problems.push(`cycle ${cyc} ${action}: no matching action fact to cross-validate`);
          } else {
            if (fact.nodeId !== rec.nodeId) problems.push(`cycle ${cyc} ${action}: action fact nodeId '${fact.nodeId ?? "?"}' != patch nodeId '${rec.nodeId ?? "?"}'`);
            if (fact.rev !== rec.claimRev) problems.push(`cycle ${cyc} ${action}: action fact rev '${fact.rev ?? "?"}' != patch claimRev '${rec.claimRev ?? "?"}'`);
            if (!isSafeNat(fact.matchedReceiptAtMs) || fact.matchedReceiptAtMs !== rec.receivedAt) problems.push(`cycle ${cyc} ${action}: action fact matchedReceiptAtMs '${fact.matchedReceiptAtMs ?? "?"}' != patch receivedAt '${rec.receivedAt ?? "?"}'`);
          }
        }
      }
      if (problems.length > 0) {
        pcOk = false;
        pcDetail = `${problems.length} per-cycle evidence problem(s): ` + problems.slice(0, 5).join("; ");
      }
    }
    add("patch-frame-correlation", pcOk,
      "every executed cycle: CLAIM + FIRST-RELEASE inbound m2.patch match CROSS-VALIDATED against the action facts (string subId == watchSubId, generation == watchGeneration, claimRev == rev, receivedAt == matchedReceiptAtMs, CONFIG node target, via claim|upsert); explicit miss reason otherwise",
      pcMeasured, pcDetail);
  }

  // REPAIR (round-19 review #3) + M2-D scale-gates: the persisted per-cycle
  // ACTION FACTS (claim + first release) must be PRESENT with UNIQUE cycles,
  // EXACTLY one claim + one release per cycle, the CONFIG-derived node/conv
  // target (cycle % FIXTURE.claimRoots), a canonical SAFE POSITIVE decimal rev
  // (release EXACTLY claim + 1), SAFE non-negative host + page-DOM timestamps,
  // EXACT offsets (send→result, send→matching-patch, send→visible), the correct
  // clock labels (hostClock/matchedClock 'host-event', domClock 'page-dom') and
  // owner shape. Each fact is CROSS-VALIDATED against its patch record
  // (receivedAt == matchedReceiptAtMs, claimRev == rev, nodeId agrees). Host
  // and page-DOM clocks stay SEPARATE (never pooled) and NO result-before-match
  // order is required (only offset arithmetic). Fail closed on missing or
  // incoherent evidence.
  {
    const af = claim.actionFacts;
    const executed = isNum(claim.cycles) ? claim.cycles : null;
    let afOk = true;
    let afDetail = "";
    const afMeasured = isArr(af) ? af.length : null;
    if (!isArr(af)) {
      afOk = false; afDetail = "claim.actionFacts evidence missing (fail closed)";
    } else if (executed === null) {
      afOk = false; afDetail = "claim.cycles evidence missing (fail closed)";
    } else {
      const byCycle = new Map(); // cyc -> { claim, release, claimCount, releaseCount }
      const problems = [];
      for (const f of af) {
        const cyc = f?.cycle;
        if (!Number.isSafeInteger(cyc) || cyc < 1) { problems.push(`invalid cycle id ${cyc ?? "?"}`); continue; }
        if (!byCycle.has(cyc)) byCycle.set(cyc, { claim: null, release: null, claimCount: 0, releaseCount: 0 });
        const slot = byCycle.get(cyc);
        if (f.action === "claim") { slot.claimCount += 1; if (slot.claim === null) slot.claim = f; }
        else if (f.action === "release") { slot.releaseCount += 1; if (slot.release === null) slot.release = f; }
        else { problems.push(`cycle ${cyc}: unknown action ${f.action ?? "?"}`); continue; }
        // CONFIG-derived node/conv target for THIS cycle (never free-form).
        if (f.nodeId !== expectedClaimNodeId(cyc)) problems.push(`cycle ${cyc} ${f.action}: nodeId '${f.nodeId ?? "?"}' != CONFIG claim target '${expectedClaimNodeId(cyc)}'`);
        if (f.convId !== expectedClaimConvId(cyc)) problems.push(`cycle ${cyc} ${f.action}: convId '${f.convId ?? "?"}' != CONFIG claim conv '${expectedClaimConvId(cyc)}'`);
        // SAFE non-negative host + page-DOM timestamps.
        for (const k of ["hostSendAtMs", "hostResultAtMs", "matchedReceiptAtMs", "domVisibleTsMs"]) {
          if (!isSafeNat(f[k])) problems.push(`cycle ${cyc} ${f.action}: unsafe/missing ${k} (${f[k] ?? "missing"})`);
        }
        // EXACT offsets (arithmetic only — NO result-before-patch ORDER assumed).
        if (!isSafeNat(f.sendToResultMs)) problems.push(`cycle ${cyc} ${f.action}: sendToResultMs unsafe/missing`);
        else if (isSafeNat(f.hostSendAtMs) && isSafeNat(f.hostResultAtMs) && f.sendToResultMs !== f.hostResultAtMs - f.hostSendAtMs) problems.push(`cycle ${cyc} ${f.action}: sendToResultMs ${f.sendToResultMs} != hostResultAtMs - hostSendAtMs (${f.hostResultAtMs - f.hostSendAtMs})`);
        if (!isSafeNat(f.sendToMatchingPatchMs)) problems.push(`cycle ${cyc} ${f.action}: sendToMatchingPatchMs unsafe/missing`);
        else if (isSafeNat(f.hostSendAtMs) && isSafeNat(f.matchedReceiptAtMs) && f.sendToMatchingPatchMs !== f.matchedReceiptAtMs - f.hostSendAtMs) problems.push(`cycle ${cyc} ${f.action}: sendToMatchingPatchMs ${f.sendToMatchingPatchMs} != matchedReceiptAtMs - hostSendAtMs (${f.matchedReceiptAtMs - f.hostSendAtMs})`);
        if (!isSafeNat(f.sendToVisibleMs)) problems.push(`cycle ${cyc} ${f.action}: sendToVisibleMs unsafe/missing`);
        else if (isSafeNat(f.hostSendAtMs) && isSafeNat(f.domVisibleTsMs) && f.sendToVisibleMs !== f.domVisibleTsMs - f.hostSendAtMs) problems.push(`cycle ${cyc} ${f.action}: sendToVisibleMs ${f.sendToVisibleMs} != domVisibleTsMs - hostSendAtMs (${f.domVisibleTsMs - f.hostSendAtMs})`);
        // Clock labels: host + matched host-event, page-DOM 'page-dom'.
        if (f.hostClock !== "host-event") problems.push(`cycle ${cyc} ${f.action}: hostClock '${f.hostClock ?? "missing"}' != 'host-event'`);
        if (f.matchedClock !== "host-event") problems.push(`cycle ${cyc} ${f.action}: matchedClock '${f.matchedClock ?? "missing"}' != 'host-event'`);
        if (f.domClock !== "page-dom") problems.push(`cycle ${cyc} ${f.action}: domClock '${f.domClock ?? "missing"}' != 'page-dom'`);
        if (f.action === "claim" && (typeof claim.claimActorObserved !== "string" || claim.claimActorObserved.length === 0 || f.owner !== claim.claimActorObserved)) problems.push(`cycle ${cyc} claim: owner '${f.owner ?? "?"}' != OBSERVED actor '${claim.claimActorObserved ?? "?"}'`);
        if (f.action === "release" && f.owner !== null) problems.push(`cycle ${cyc} release: owner not EXPLICITLY null`);
        if (!isCanonPosRev(f.rev)) problems.push(`cycle ${cyc} ${f.action}: rev is not a canonical positive decimal string (${f.rev ?? "missing"})`);
        // CROSS-validation against the patch record (same cycle + action).
        const pcRec = pcByCycle.get(cyc)?.[f.action];
        if (pcRec === null || pcRec === undefined || pcRec.matched !== true) {
          problems.push(`cycle ${cyc} ${f.action}: no matched patch record to cross-validate`);
        } else {
          if (pcRec.cycle !== cyc) problems.push(`cycle ${cyc} ${f.action}: patch record cycle mismatch`);
          if (pcRec.nodeId !== f.nodeId) problems.push(`cycle ${cyc} ${f.action}: patch nodeId '${pcRec.nodeId ?? "?"}' != fact nodeId '${f.nodeId ?? "?"}'`);
          if (pcRec.claimRev !== f.rev) problems.push(`cycle ${cyc} ${f.action}: patch claimRev '${pcRec.claimRev ?? "?"}' != fact rev '${f.rev ?? "?"}'`);
          if (pcRec.receivedAt !== f.matchedReceiptAtMs) problems.push(`cycle ${cyc} ${f.action}: patch receivedAt '${pcRec.receivedAt ?? "?"}' != fact matchedReceiptAtMs '${f.matchedReceiptAtMs ?? "?"}'`);
        }
      }
      if (byCycle.size !== executed) problems.push(`action-fact cycles ${byCycle.size} != executed claim cycles ${executed}`);
      for (const [cyc, slot] of byCycle) {
        if (slot.claimCount !== 1 || slot.releaseCount !== 1) { problems.push(`cycle ${cyc}: claim=${slot.claimCount} release=${slot.releaseCount} (need exactly one each)`); continue; }
        // release rev EXACTLY claim rev + 1 (both canonical positive decimals).
        if (isCanonPosRev(slot.claim.rev) && isCanonPosRev(slot.release.rev)) {
          const cr = Number(slot.claim.rev);
          const rr = Number(slot.release.rev);
          if (Number.isSafeInteger(cr) && Number.isSafeInteger(rr) && rr !== cr + 1) {
            problems.push(`cycle ${cyc}: release rev '${slot.release.rev}' != claim rev '${slot.claim.rev}' + 1`);
          }
        }
        // The RELEASE is sent AFTER BOTH the claim RESULT and the matching
        // PATCH (the client awaits both). result-vs-patch order is NOT assumed
        // — only that the release send is later than EACH of them.
        if (isSafeNat(slot.claim.hostResultAtMs) && isSafeNat(slot.claim.matchedReceiptAtMs) && isSafeNat(slot.release.hostSendAtMs)) {
          if (slot.release.hostSendAtMs <= slot.claim.hostResultAtMs) problems.push(`cycle ${cyc}: release send ${slot.release.hostSendAtMs} NOT after claim result ${slot.claim.hostResultAtMs}`);
          if (slot.release.hostSendAtMs <= slot.claim.matchedReceiptAtMs) problems.push(`cycle ${cyc}: release send ${slot.release.hostSendAtMs} NOT after matching patch ${slot.claim.matchedReceiptAtMs}`);
        }
      }
      // One VISIBLE sample per cycle for BOTH claim and first release (the
      // distributions stay SEPARATE from the legacy badgeMs series).
      if (isArr(claim.visibilityMs) && claim.visibilityMs.length !== executed) problems.push(`claim visibility samples ${claim.visibilityMs.length} != executed cycles ${executed} (one per cycle)`);
      if (isArr(claim.releaseVisibilityMs) && claim.releaseVisibilityMs.length !== executed) problems.push(`release visibility samples ${claim.releaseVisibilityMs.length} != executed cycles ${executed} (one per cycle)`);
      // Link the ordered visibility samples to the cycleTiming ORDER: sample i
      // belongs to cycleTiming[i].cycle and must EQUAL that cycle's ACTUAL
      // actionFact.sendToVisibleMs (claim for visibilityMs, release for
      // releaseVisibilityMs).
      const ctOrder = isArr(claim.cycleTiming) ? claim.cycleTiming : null;
      if (ctOrder && isArr(claim.visibilityMs) && isArr(claim.releaseVisibilityMs)) {
        for (let i = 0; i < ctOrder.length; i++) {
          const cyc = ctOrder[i]?.cycle;
          const slot = byCycle.get(cyc);
          if (!slot || slot.claimCount !== 1 || slot.releaseCount !== 1) continue;
          if (i < claim.visibilityMs.length && claim.visibilityMs[i] !== slot.claim.sendToVisibleMs) problems.push(`claim visibility sample[${i}] (cycle ${cyc}) '${claim.visibilityMs[i]}' != actionFact sendToVisibleMs '${slot.claim.sendToVisibleMs}'`);
          if (i < claim.releaseVisibilityMs.length && claim.releaseVisibilityMs[i] !== slot.release.sendToVisibleMs) problems.push(`release visibility sample[${i}] (cycle ${cyc}) '${claim.releaseVisibilityMs[i]}' != actionFact sendToVisibleMs '${slot.release.sendToVisibleMs}'`);
        }
      }
      // One legacy badgeMs PER CYCLE — INDEPENDENT values (only the COUNT is
      // gated here; the badgeMs values are NOT tied to sendToVisibleMs).
      if (isArr(claim.badgeMs) && claim.badgeMs.length !== executed) problems.push(`legacy badgeMs samples ${claim.badgeMs.length} != executed cycles ${executed} (one per cycle)`);
      if (problems.length > 0) { afOk = false; afDetail = `${problems.length} action-fact problem(s): ` + problems.slice(0, 5).join("; "); }
    }
    add("claim-action-facts", afOk,
      "per-cycle claim + first-release action facts CROSS-VALIDATED against the patch records: unique cycles, one each, CONFIG node/conv target, canonical positive rev (release = claim+1), safe host+DOM times, EXACT offsets, correct clock labels, one visible sample per cycle",
      afMeasured, afDetail);
  }

  // M2-D scale-gates: claim-cycle CADENCE + eventual FINAL STAGES. The
  // half-open ticker (FIRST tick at floor(interval/2), then every interval)
  // fires ONE claim cycle per nominal scheduled tick over the hold, so the
  // recorded cadence (m.claim.cycleTiming) and the eventual settlement records
  // (m.attribution.inFlightCutoffAndSettlement.claimFinalStages) must EACH
  // cover EVERY nominal tick, carrying the SAME unique cycle identities as the
  // action facts and the patch correlation. F adds the per-cycle `cycle`
  // identity to cycleTiming; the existing scheduledAt/actualAt/driftMs
  // keys are RESPECTED. A failed cycle is NEVER hidden (every final stage must
  // be an explicit success). Fail closed on missing/incoherent evidence.
  {
    const ct = claim.cycleTiming;
    const holdWindow = m.attribution?.holdWindow;
    const holdMs = holdWindow?.holdMs;
    const nominal = nominalClaimTicks(holdMs);
    const finalStages = m.attribution?.inFlightCutoffAndSettlement?.claimFinalStages;
    let ccOk = true;
    let ccDetail = "";
    const ctMeasured = isArr(ct) ? ct.length : null;
    if (!isArr(ct)) {
      ccOk = false; ccDetail = "claim.cycleTiming evidence missing (fail closed)";
    } else if (nominal < 0) {
      ccOk = false; ccDetail = `attribution.holdWindow.holdMs is not a valid hold duration (${holdMs ?? "missing"}) — cannot derive the nominal tick schedule`;
    } else if (ct.length !== nominal) {
      ccOk = false; ccDetail = `cycleTiming entries ${ct.length} != nominal half-interval scheduled ticks ${nominal} (hold ${holdMs}ms at the ${LOAD.claimCycleIntervalMs}ms claim cadence)`;
    } else {
      const problems = [];
      const ctCycles = new Set();
      const interval = LOAD.claimCycleIntervalMs;
      let prevScheduled = null;
      for (const e of ct) {
        const cyc = e?.cycle;
        if (!Number.isSafeInteger(cyc) || cyc < 1 || ctCycles.has(cyc)) { problems.push(`invalid or DUPLICATE cycleTiming cycle id ${cyc ?? "?"}`); continue; }
        ctCycles.add(cyc);
        if (!isSafeNat(e.scheduledAt)) problems.push(`cycle ${cyc}: scheduledAt unsafe/missing`);
        if (!isSafeNat(e.actualAt)) problems.push(`cycle ${cyc}: actualAt unsafe/missing`);
        if (!Number.isSafeInteger(e.driftMs)) problems.push(`cycle ${cyc}: driftMs is not a safe integer (${e.driftMs ?? "missing"})`);
        else if (isSafeNat(e.scheduledAt) && isSafeNat(e.actualAt) && e.driftMs !== e.actualAt - e.scheduledAt) problems.push(`cycle ${cyc}: driftMs ${e.driftMs} != actualAt - scheduledAt (${e.actualAt - e.scheduledAt})`);
        if (prevScheduled !== null && isSafeNat(e.scheduledAt) && e.scheduledAt - prevScheduled !== interval) problems.push(`cycle ${cyc}: scheduledAt step ${e.scheduledAt - prevScheduled} != claim cadence ${interval}`);
        if (isSafeNat(e.scheduledAt)) prevScheduled = e.scheduledAt;
        // The ACTUAL start must fall WITHIN the hold window, and a cycle's
        // CLAIM host send can never precede its ACTUAL start.
        if (isSafeNat(holdWindow?.holdStartedAt) && isSafeNat(holdWindow?.holdLoopEndedAt)) {
          const hwStart = holdWindow.holdStartedAt;
          const hwEnd = holdWindow.holdLoopEndedAt;
          if (isSafeNat(e.scheduledAt) && (e.scheduledAt < hwStart || e.scheduledAt > hwEnd)) problems.push(`cycle ${cyc}: scheduledAt ${e.scheduledAt} outside hold [${hwStart}, ${hwEnd}]`);
          if (isSafeNat(e.actualAt) && (e.actualAt < hwStart || e.actualAt > hwEnd)) problems.push(`cycle ${cyc}: actualAt ${e.actualAt} outside hold [${hwStart}, ${hwEnd}]`);
        }
        const afSlot = afByCycle.get(cyc);
        if (isSafeNat(e.actualAt) && afSlot?.claim && isSafeNat(afSlot.claim.hostSendAtMs) && e.actualAt > afSlot.claim.hostSendAtMs) problems.push(`cycle ${cyc}: actual start ${e.actualAt} is AFTER the claim host send ${afSlot.claim.hostSendAtMs}`);
      }
      // claimFinalStages: EXACTLY one per cycle, explicit success, terminal
      // DB-effects stage, safe settlement time, SAME cycle identities.
      if (!isArr(finalStages)) {
        problems.push("attribution.inFlightCutoffAndSettlement.claimFinalStages evidence missing (fail closed)");
      } else {
        if (finalStages.length !== nominal) problems.push(`claimFinalStages ${finalStages.length} != nominal ticks ${nominal}`);
        const fsCycles = new Set();
        for (const fs of finalStages) {
          const cyc = fs?.cycle;
          if (!Number.isSafeInteger(cyc) || cyc < 1 || fsCycles.has(cyc)) { problems.push(`invalid or DUPLICATE claimFinalStage cycle id ${cyc ?? "?"}`); continue; }
          fsCycles.add(cyc);
          if (fs.outcome !== "success") problems.push(`cycle ${cyc}: final outcome '${fs.outcome ?? "missing"}' != 'success' (a failed cycle is NEVER hidden)`);
          if (fs.finalStage !== "db-effects") problems.push(`cycle ${cyc}: finalStage '${fs.finalStage ?? "missing"}' != 'db-effects'`);
          if (!isSafeNat(fs.finalAtMs)) problems.push(`cycle ${cyc}: finalAtMs unsafe/missing`);
          // finalAtMs >= the cycle's LAST host result / matched receipt, and
          // <= the ACTUAL cutoff (holdLoopEndedAt) for a completed cycle. (A
          // pending attempt may settle LATER — that is a different record.)
          const afSlot = afByCycle.get(cyc);
          if (isSafeNat(fs.finalAtMs) && afSlot && afSlot.claim && afSlot.release) {
            const lastEvent = Math.max(
              isSafeNat(afSlot.claim.hostResultAtMs) ? afSlot.claim.hostResultAtMs : -1,
              isSafeNat(afSlot.claim.matchedReceiptAtMs) ? afSlot.claim.matchedReceiptAtMs : -1,
              isSafeNat(afSlot.release.hostResultAtMs) ? afSlot.release.hostResultAtMs : -1,
              isSafeNat(afSlot.release.matchedReceiptAtMs) ? afSlot.release.matchedReceiptAtMs : -1);
            if (lastEvent >= 0 && fs.finalAtMs < lastEvent) problems.push(`cycle ${cyc}: finalAtMs ${fs.finalAtMs} < last host result/matched receipt ${lastEvent}`);
          }
          if (isSafeNat(fs.finalAtMs) && isSafeNat(holdWindow?.holdLoopEndedAt) && fs.finalAtMs > holdWindow.holdLoopEndedAt) problems.push(`cycle ${cyc}: finalAtMs ${fs.finalAtMs} > actual cutoff ${holdWindow.holdLoopEndedAt}`);
        }
        // The cycle identity sets must AGREE across cadence / final stages /
        // action facts / patch correlation (all the SAME unique cycles).
        const afCycles = new Set(afByCycle.keys());
        const pcCycSet = new Set(pcByCycle.keys());
        for (const cyc of ctCycles) {
          if (!fsCycles.has(cyc)) problems.push(`cycle ${cyc}: no claimFinalStage`);
          if (!afCycles.has(cyc)) problems.push(`cycle ${cyc}: no action facts`);
          if (!pcCycSet.has(cyc)) problems.push(`cycle ${cyc}: no patch correlation`);
        }
        if (fsCycles.size !== ctCycles.size) problems.push(`claimFinalStage cycles ${fsCycles.size} != cycleTiming cycles ${ctCycles.size}`);
        if (afCycles.size !== ctCycles.size) problems.push(`action-fact cycles ${afCycles.size} != cycleTiming cycles ${ctCycles.size}`);
        if (pcCycSet.size !== ctCycles.size) problems.push(`patch-correlation cycles ${pcCycSet.size} != cycleTiming cycles ${ctCycles.size}`);
      }
      if (problems.length > 0) { ccOk = false; ccDetail = `${problems.length} cadence problem(s): ` + problems.slice(0, 5).join("; "); }
    }
    add("claim-cycle-cadence", ccOk,
      "cycleTiming + claimFinalStages cover EVERY nominal half-interval scheduled tick (quick 3 / full 13 at the 45s cadence): unique cycle identities agreeing across cadence/final-stages/action-facts/patch-correlation, exact drift + cadence step, one terminal db-effects success per cycle",
      ctMeasured, ccDetail);
  }

  // M2-D scale-gates: ATTRIBUTION consistency — the ACTUAL hold window + the
  // in-flight cutoff / eventual settlement. The hold window must be internally
  // coherent (actual end >= scheduled end; the measured duration reaches the
  // profile hold). The cutoff counts (atHoldEnd / pendingAtCutoff) must EACH
  // agree with the per-family inFlightAtHoldEnd evidence (subscribe / claim /
  // retained) — a pending/settlement MISMATCH fails. The pending claim stage
  // snapshot must carry the ACTUAL pending ids (array, empty when none) and its
  // length must equal the pending claim count. settled.total must equal the
  // pending sum AND fulfilled + rejected with ZERO rejected, and
  // failedAttemptsCount must match the persisted failedAttempts array. The
  // in-flight NONZERO-fails budget is PRESERVED (the per-family gates still
  // fail on any nonzero in-flight); nothing here launders a failure.
  {
    const att = m.attribution;
    const hw = att?.holdWindow;
    const ifs = att?.inFlightCutoffAndSettlement;
    let acOk = true;
    let acDetail = "";
    if (hw === null || typeof hw !== "object") {
      acOk = false; acDetail = "attribution.holdWindow evidence missing (fail closed)";
    } else if (ifs === null || typeof ifs !== "object") {
      acOk = false; acDetail = "attribution.inFlightCutoffAndSettlement evidence missing (fail closed)";
    } else {
      const problems = [];
      // Hold window: five safe timestamps; end == start + holdMs; ACTUAL end >=
      // scheduled end; the measured duration reaches the profile hold.
      for (const k of ["clockStart", "holdStartedAt", "holdEndsAt", "holdLoopEndedAt", "holdMs"]) {
        if (!isSafeNat(hw[k])) problems.push(`holdWindow.${k} unsafe/missing (${hw[k] ?? "missing"})`);
      }
      if (isSafeNat(hw.holdStartedAt) && isSafeNat(hw.holdEndsAt) && isSafeNat(hw.holdMs) && hw.holdEndsAt !== hw.holdStartedAt + hw.holdMs) {
        problems.push(`holdWindow.holdEndsAt ${hw.holdEndsAt} != holdStartedAt + holdMs (${hw.holdStartedAt + hw.holdMs})`);
      }
      if (isSafeNat(hw.holdLoopEndedAt) && isSafeNat(hw.holdEndsAt) && hw.holdLoopEndedAt < hw.holdEndsAt) {
        problems.push(`holdWindow actual end ${hw.holdLoopEndedAt} < scheduled end ${hw.holdEndsAt}`);
      }
      if (isSafeNat(hw.holdStartedAt) && isSafeNat(hw.holdLoopEndedAt) && isNum(requiredMs) && (hw.holdLoopEndedAt - hw.holdStartedAt) < requiredMs) {
        problems.push(`holdWindow measured duration ${hw.holdLoopEndedAt - hw.holdStartedAt} < profile hold ${requiredMs}ms`);
      }
      // The SCHEDULED hold must EQUAL the profile hold, and the epoch timestamps
      // must be safe POSITIVE (not merely non-negative).
      if (isSafeNat(hw.holdMs) && isNum(requiredMs) && hw.holdMs !== requiredMs) {
        problems.push(`holdWindow.holdMs ${hw.holdMs} != profile required hold ${requiredMs}ms`);
      }
      for (const k of ["clockStart", "holdStartedAt", "holdEndsAt", "holdLoopEndedAt"]) {
        if (Number.isSafeInteger(hw[k]) && hw[k] <= 0) problems.push(`holdWindow.${k} ${hw[k]} is not a POSITIVE epoch`);
      }
      // Cutoff counts agree with the per-family inFlightAtHoldEnd evidence.
      const atHoldEnd = ifs.atHoldEnd;
      const pending = ifs.pendingAtCutoff;
      const settled = ifs.settled;
      if (atHoldEnd === null || typeof atHoldEnd !== "object") problems.push("inFlightCutoffAndSettlement.atHoldEnd missing");
      if (pending === null || typeof pending !== "object") problems.push("inFlightCutoffAndSettlement.pendingAtCutoff missing");
      if (settled === null || typeof settled !== "object") problems.push("inFlightCutoffAndSettlement.settled missing");
      if (atHoldEnd && pending && settled) {
        const fam = { subscribe: m.subscribe?.inFlightAtHoldEnd, claim: claim.inFlightAtHoldEnd, retained: m.retained?.inFlightAtHoldEnd };
        for (const k of ["subscribe", "claim", "retained"]) {
          if (!isSafeNat(atHoldEnd[k])) problems.push(`atHoldEnd.${k} unsafe/missing (${atHoldEnd[k] ?? "missing"})`);
          else if (!isSafeNat(fam[k])) problems.push(`m.${k}.inFlightAtHoldEnd unsafe/missing (${fam[k] ?? "missing"})`);
          else if (atHoldEnd[k] !== fam[k]) problems.push(`atHoldEnd.${k} ${atHoldEnd[k]} != m.${k}.inFlightAtHoldEnd ${fam[k]}`);
          // pendingAtCutoff counts agree with the SAME cutoff evidence.
          if (!isSafeNat(pending[k])) problems.push(`pendingAtCutoff.${k} unsafe/missing (${pending[k] ?? "missing"})`);
          else if (isSafeNat(atHoldEnd[k]) && pending[k] !== atHoldEnd[k]) problems.push(`pendingAtCutoff.${k} ${pending[k]} != atHoldEnd.${k} ${atHoldEnd[k]} (cutoff mismatch)`);
        }
        // The pending claim stage snapshot: ACTUAL pending ids (array, empty
        // when none); its length equals the pending claim count.
        if (!isArr(pending.claimStages)) {
          problems.push("pendingAtCutoff.claimStages missing or not an array (fail closed)");
        } else if (isSafeNat(pending.claim) && pending.claimStages.length !== pending.claim) {
          problems.push(`pendingAtCutoff.claimStages length ${pending.claimStages.length} != pending claim count ${pending.claim}`);
        } else {
          for (const s of pending.claimStages) {
            if (s === null || typeof s !== "object" || !Number.isSafeInteger(s.cycle) || s.cycle < 1) problems.push(`a pending claimStage carries an invalid cycle id (${s?.cycle ?? "missing"})`);
            else if (typeof s.stage !== "string" || s.stage.length === 0) problems.push(`pending claimStage cycle ${s.cycle}: stage is not a non-empty string`);
          }
        }
        // The REQUIRED pending action-fact snapshot: EXACTLY one
        // {cycle, claim, release} per pending claim id with the corresponding
        // stage cycle; NO duplicate and NO unknown cycle; [] when none pending.
        if (!isArr(pending.actionFacts)) {
          problems.push("pendingAtCutoff.actionFacts missing or not an array (fail closed)");
        } else {
          if (isSafeNat(pending.claim) && pending.actionFacts.length !== pending.claim) problems.push(`pendingAtCutoff.actionFacts length ${pending.actionFacts.length} != pending claim count ${pending.claim}`);
          const stageCycles = new Set(isArr(pending.claimStages) ? pending.claimStages.map((s) => s?.cycle).filter((c) => Number.isSafeInteger(c)) : []);
          const seenPending = new Set();
          for (const pf of pending.actionFacts) {
            const cyc = pf?.cycle;
            if (!Number.isSafeInteger(cyc) || cyc < 1) { problems.push(`a pending actionFact carries an invalid cycle id (${cyc ?? "missing"})`); continue; }
            if (seenPending.has(cyc)) problems.push(`pendingAtCutoff.actionFacts DUPLICATE cycle ${cyc}`);
            seenPending.add(cyc);
            if (isArr(pending.claimStages) && !stageCycles.has(cyc)) problems.push(`pendingAtCutoff.actionFacts cycle ${cyc} is UNKNOWN (no corresponding pending claimStage)`);
            if (pf === null || typeof pf !== "object" || pf.claim === undefined || pf.release === undefined) problems.push(`pending actionFact cycle ${cyc}: missing claim/release stage snapshot`);
          }
        }
        // settled.total == pending sum == fulfilled + rejected; NO rejected.
        const pendingSum = (isSafeNat(pending.subscribe) ? pending.subscribe : 0)
          + (isSafeNat(pending.claim) ? pending.claim : 0)
          + (isSafeNat(pending.retained) ? pending.retained : 0);
        if (!isSafeNat(settled.total)) problems.push(`settled.total unsafe/missing (${settled.total ?? "missing"})`);
        else {
          if (settled.total !== pendingSum) problems.push(`settled.total ${settled.total} != pending sum ${pendingSum}`);
          if (!isSafeNat(settled.fulfilled) || !isSafeNat(settled.rejected)) problems.push("settled.fulfilled/rejected unsafe/missing");
          else if (isSafeNat(settled.fulfilled) && isSafeNat(settled.rejected) && settled.total !== settled.fulfilled + settled.rejected) problems.push(`settled.total ${settled.total} != fulfilled + rejected (${settled.fulfilled + settled.rejected})`);
          if (settled.rejected !== 0 && isSafeNat(settled.rejected)) problems.push(`settled.rejected ${settled.rejected} != 0 (a rejected settlement is never tolerated)`);
        }
      }
      // failedAttemptsCount must MATCH the persisted failedAttempts array.
      if (!isNum(claim.failedAttemptsCount)) problems.push(`claim.failedAttemptsCount unsafe/missing (${claim.failedAttemptsCount ?? "missing"})`);
      else if (!isArr(claim.failedAttempts)) problems.push("claim.failedAttempts missing or not an array");
      else if (claim.failedAttemptsCount !== claim.failedAttempts.length) problems.push(`claim.failedAttemptsCount ${claim.failedAttemptsCount} != failedAttempts length ${claim.failedAttempts.length}`);
      if (problems.length > 0) { acOk = false; acDetail = `${problems.length} attribution problem(s): ` + problems.slice(0, 5).join("; "); }
    }
    add("attribution-consistency", acOk,
      "hold window internally coherent (actual end >= scheduled end; duration reaches the profile hold); atHoldEnd/pendingAtCutoff agree with the per-family inFlightAtHoldEnd; pending claimStages == pending claim count; settled.total == pending sum == fulfilled+rejected with ZERO rejected; failedAttemptsCount == failedAttempts",
      hw?.holdMs ?? null, acDetail);
  }

  // 6. Geometry: TOTAL geometry-band wire bytes per generation <= 256 KiB
  //    (not an arbitrary part); a missing geometry band is itself a failure.
  const geoRaw = isArr(m.geometryTotalBytes) ? m.geometryTotalBytes : [];
  const geoInvalid = geoRaw.filter((v) => !isNum(v) || v < 0).length;
  const geoTotals = geoRaw.filter((v) => isNum(v) && v >= 0);
  const maxGeo = geoTotals.length ? Math.max(...geoTotals) : NaN;
  add("geometry-total",
    geoTotals.length > 0 && Number.isFinite(maxGeo) && maxGeo <= BUDGETS.firstGeometryBytes &&
    geoInvalid === 0 && (m.geometryBandMissing ?? 1) === 0,
    `<=${BUDGETS.firstGeometryBytes}B TOTAL geometry bytes/generation, ZERO invalid samples`,
    geoTotals.length ? `${maxGeo}B (n=${geoTotals.length}, invalid=${geoInvalid})` : null,
    geoInvalid > 0 ? `invalid/negative geometry-byte samples: ${geoInvalid}`
      : (m.geometryBandMissing ?? 0) > 0 ? "geometry band key missing on some generations" : "");

  // 7. Transmitted DETAIL: all bytes per window within the absolute sanity
  //    bound (the base-vs-10x bounded comparison gates the growth).
  const detRaw = isArr(m.windowTotalBytes) ? m.windowTotalBytes : [];
  const detInvalid = detRaw.filter((v) => !isNum(v) || v < 0).length;
  const detTotals = detRaw.filter((v) => isNum(v) && v >= 0);
  const maxDet = detTotals.length ? Math.max(...detTotals) : NaN;
  add("window-detail",
    detTotals.length > 0 && Number.isFinite(maxDet) && detInvalid === 0 &&
    maxDet <= BUDGETS.windowDetailBytes,
    `<=${BUDGETS.windowDetailBytes}B per window, ZERO invalid samples`,
    detTotals.length ? `${maxDet}B (n=${detTotals.length}, invalid=${detInvalid})` : null,
    detInvalid > 0 ? `invalid/negative detail-byte samples: ${detInvalid}` : "");

  // 8. Outstanding/queued <= 1 MiB; metrics samples real and VALID.
  const out = m.outstanding ?? {};
  add("outstanding",
    isNum(out.serverPeakQueuedBytes) && out.serverPeakQueuedBytes > 0 &&
    out.serverPeakQueuedBytes <= BUDGETS.outstandingBytes &&
    isNum(out.metricsSamples) && out.metricsSamples > 0 &&
    out.invalidSamples === 0,
    `<=${BUDGETS.outstandingBytes}B, valid metrics samples only`,
    isNum(out.serverPeakQueuedBytes) ? `${out.serverPeakQueuedBytes}B (metrics n=${out.metricsSamples})` : null);

  // 9. Retained scene cache <= 32 MiB, sampled THROUGHOUT the hold.
  const retainedSamplesMin = Math.max(2, Math.ceil(BUDGETS.retainedSamplesMin * sampleScale));
  const ret = m.retained ?? {};
  // EXPLICIT invalidSamples === 0 (missing fails); THROWN probes are counted
  // (never silently swallowed); ZERO probes in flight at the hold end.
  add("retained",
    isNum(ret.browserMaxRetainedBytes) && ret.browserMaxRetainedBytes > 0 &&
    ret.browserMaxRetainedBytes <= BUDGETS.retainedBytes &&
    isNum(ret.samples) && ret.samples >= retainedSamplesMin &&
    ret.invalidSamples === 0 && ret.probeErrors === 0 &&
    ret.overlapAttempts === 0 && ret.inFlightAtHoldEnd === 0,
    `<=${BUDGETS.retainedBytes}B, >=${retainedSamplesMin} throughout-hold samples, ZERO invalid probes/errors/overlap attempts, ZERO hold-end in-flight`,
    isNum(ret.browserMaxRetainedBytes) ? `${ret.browserMaxRetainedBytes}B (n=${ret.samples}, invalid=${ret.invalidSamples}, errors=${ret.probeErrors})` : null,
    ret.invalidSamples !== 0 ? `invalid retained-byte probes: ${ret.invalidSamples ?? "missing"} (nulls never laundered to 0)`
      : ret.probeErrors !== 0 ? `THROWN retained probes recorded: ${ret.probeErrors ?? "missing"} (never silently swallowed)`
      : ret.overlapAttempts !== 0 ? `ATTEMPTED retained probe overlaps recorded: ${ret.overlapAttempts ?? "missing"} (never silently lost)`
      : ret.inFlightAtHoldEnd !== 0 ? `retained probes still in flight at hold end: ${ret.inFlightAtHoldEnd}`
      : "");

  // 9b. Teardown cleanliness: normal socket/browser closes are AWAITED and
  //     their failures RECORDED — never ignored, never repeated. Missing
  //     teardown evidence fails (fail closed).
  const closeFails = isArr(m.teardown?.closeFailures) ? m.teardown.closeFailures : null;
  add("teardown-clean",
    closeFails !== null && closeFails.length === 0,
    "all normal socket/browser closes awaited with zero failures",
    closeFails ? `${closeFails.length} failures` : null,
    closeFails === null ? "teardown close evidence missing" : `close failures: ${closeFails.slice(0, 3).join("; ")}`);

  // 10. Metrics integrity: no invalid samples; CURRENT-generation ACKs all
  //     matched (ackMismatch may only be explained by LATE legitimate
  //     superseded-generation ACKs — the server counts every unmatched ACK,
  //     and an in-flight frame ACKed after an advanced-generation re-watch
  //     legitimately misses its purged ledger entry); resets are ZERO for
  //     healthy clients; pool-wait/drop/reset/byte counters present.
  const met = m.metrics ?? {};
  const zeroFieldsOk = ["resetStaleBase", "resetJournalGap", "resetAccessRevoked", "resetOversize"]
    .every((f) => met[f] === 0);
  const mismatchExplained = isNum(met.ackMismatch) && isNum(met.supersededAckTotal) &&
    met.ackMismatch <= met.supersededAckTotal;
  add("metrics-integrity",
    met.invalidSamples === 0 && zeroFieldsOk && mismatchExplained &&
    isNum(met.acksCurrent) && met.acksCurrent > 0 &&
    isNum(met.ackBytesDelta) && isNum(met.poolWaitCountDelta) &&
    isNum(met.droppedGenerationsDelta) && isNum(met.queueBytesTotalDelta) &&
    isNum(met.supersededDroppedDelta),
    "valid samples only; ackMismatch <= superseded ACKs (current ACKs all match); resets == 0; counters present",
    met.invalidSamples ?? null,
    mismatchExplained ? "" : "ackMismatch exceeds the late superseded-ACK count (unexplained ignored ACK)");

  // 11. Live counts THROUGHOUT: 20 healthy connections in every valid sample
  //     (stalled reader adds at most 1 transiently); end state exactly 20.
  add("live-counts",
    met.activeConnectionsMin >= LOAD.socketsTotal &&
    met.activeConnectionsMax <= LOAD.socketsTotal + LOAD.stalledReaders &&
    met.activeConnectionsEnd === LOAD.socketsTotal &&
    met.activeWindowSubsMin >= LOAD.socketsTotal &&
    met.activeWindowSubsEnd >= LOAD.socketsTotal,
    `connections ${LOAD.socketsTotal}..${LOAD.socketsTotal + LOAD.stalledReaders} throughout, ${LOAD.socketsTotal} at end`,
    isNum(met.activeConnectionsMin) ? `min=${met.activeConnectionsMin} max=${met.activeConnectionsMax} end=${met.activeConnectionsEnd}` : null);

  // 12. Socket/observer integrity: every anomaly class ZERO; no setup loss;
  //     no observer overflow/errors; no silently fewer clients.
  const sk = m.sockets ?? {};
  const an = sk.anomalies ?? {};
  const anomalyKeys = ["reset", "staleGeneration", "seqGap", "duplicate", "patchGap",
    "badTotal", "anchorLost", "closedUnexpectedly", "malformed"];
  const anomaliesZero = anomalyKeys.every((k) => an[k] === 0);
  add("sockets",
    sk.otherRawConnected === LOAD.otherRawSockets &&
    sk.setupLost === false &&
    sk.observerOverflow === false &&
    sk.observerErrors === 0 &&
    anomaliesZero,
    "16 raw + 2 browsers + warm + claim; zero anomalies",
    sk.otherRawConnected ?? null,
    anomaliesZero ? "" : `anomalies: ${anomalyKeys.filter((k) => an[k] !== 0).map((k) => `${k}=${an[k]}`).join(",")}`);

  // 12b. Patch-gap breakdown generation bound (REPAIR): the per-(role/sub/gen)
  //      breakdown retains EVERY generation with patch activity up to the
  //      hold-profile-derived bound (MAX_PATCH_GAP_GENERATIONS). Overflow (a
  //      watch storm / bug) is an EXPLICIT failure — never silent, never
  //      unbounded. The aggregate patchGap counter (gate 12) still counts every
  //      gap; this gate is about the per-generation RETENTION bound.
  // REPAIR 3b: RECOMPUTE the reconciliation IN THE GATE from the ACTUAL
  // per-generation breakdown — NEVER trust the precomputed
  // patchGapReconciliation.matches flag (a FORGED matches=true must NOT pass).
  // For EVERY breakdown entry: validate the counter arithmetic
  // (totalPatchGap == baseBehind + baseAhead + nextNotBasePlus1 +
  // throughDecrease; every count a non-negative safe integer), then sum
  // totalPatchGap across every entry and reconcile the RECOMPUTED sum against
  // the INDEPENDENT aggregate patchGap anomaly counter (an.patchGap).
  const pgBreakdown = Array.isArray(sk.patchGapByGeneration) ? sk.patchGapByGeneration : null;
  const pgRecompute = (() => {
    if (pgBreakdown === null) return { ok: false, reason: "patchGapByGeneration is missing or not an array" };
    let breakdownSum = 0;
    for (const g of pgBreakdown) {
      if (g === null || typeof g !== "object" || Array.isArray(g)) {
        return { ok: false, reason: "a patch-gap breakdown entry is not an object" };
      }
      for (const k of ["patches", "baseBehind", "baseAhead", "nextNotBasePlus1",
        "throughDecrease", "totalPatchGap"]) {
        const v = g[k];
        if (!Number.isSafeInteger(v) || v < 0) {
          return { ok: false, reason: `a breakdown entry's ${k} is not a non-negative safe integer` };
        }
      }
      if (g.totalPatchGap !== g.baseBehind + g.baseAhead + g.nextNotBasePlus1 + g.throughDecrease) {
        return { ok: false, reason: "a breakdown entry's totalPatchGap != baseBehind + baseAhead + nextNotBasePlus1 + throughDecrease" };
      }
      breakdownSum += g.totalPatchGap;
    }
    const independent = an.patchGap;
    if (!Number.isSafeInteger(independent) || independent < 0) {
      return { ok: false, reason: "the independent patchGap anomaly counter is not a non-negative safe integer" };
    }
    return { ok: breakdownSum === independent, breakdownSum, independent };
  })();
  add("patch-gap-generation-bound",
    sk.patchGapOverflow === 0 && pgRecompute.ok === true,
    "every generation retained (hold-profile bound) + breakdown reason totals RECOMPUTED in gate + reconcile to the independent patchGap counter; zero overflow",
    sk.patchGapOverflow ?? null,
    sk.patchGapOverflow !== 0
      ? `patch-gap breakdown overflow=${sk.patchGapOverflow ?? "missing"} (must be 0)`
      : pgRecompute.ok === true ? ""
        : pgRecompute.reason ? `patch-gap breakdown invalid: ${pgRecompute.reason}`
          : `patch-gap breakdown recomputed total=${pgRecompute.breakdownSum} does NOT reconcile to the independent patchGap counter=${pgRecompute.independent}`);

  // 12c. Routing metrics (C's /dark-forest/m2-routing-metrics). CORRECTION:
  //      there is NO "endpoint pending" pass — the gate FAILS CLOSED on
  //      missing / unavailable / regressed / zero-routing. BOTH hold snapshots
  //      must be present + STRICTLY valid (EXACTLY the ten OWN counter keys,
  //      each a numeric safe non-negative integer). Deltas are STRICTLY
  //      RECOMPUTED in the gate (never trusting a precomputed delta); counters
  //      must be MONOTONE (no regression); the LOGICAL invariants must hold on
  //      BOTH snapshots (decisions == skips + refreshes; windowReadsAvoided ==
  //      routingSkips — LOGICAL suppressed refresh calls, NOT physical DB
  //      savings due to singleflight); decisions must be POSITIVE. The report
  //      (m.routing.report) exposes nanos + distinguishes logical vs physical.
  //      No hardware promises. The existing 24 keys are UNCHANGED.
  const rt = m.routing;
  const rtStart = rt == null ? null : strictRoutingSnapshot(rt.start);
  const rtEnd = rt == null ? null : strictRoutingSnapshot(rt.end);
  const rtDelta = rtStart !== null && rtEnd !== null ? routingDelta(rtStart, rtEnd) : null;
  const rtInvStart = rtStart !== null ? routingInvariants(rtStart) : { ok: false, violations: [] };
  const rtInvEnd = rtEnd !== null ? routingInvariants(rtEnd) : { ok: false, violations: [] };
  const rtViolations = [];
  if (rt == null) rtViolations.push("routing measurement missing");
  else if (rtStart === null) rtViolations.push("start snapshot missing/invalid (exact ten own keys, numeric safe nonneg)");
  else if (rtEnd === null) rtViolations.push("end snapshot missing/invalid (exact ten own keys, numeric safe nonneg)");
  if (rtDelta !== null && rtDelta.regression.length > 0) rtViolations.push(...rtDelta.regression);
  if (rtStart !== null && !rtInvStart.ok) rtViolations.push(...rtInvStart.violations);
  if (rtEnd !== null && !rtInvEnd.ok) rtViolations.push(...rtInvEnd.violations);
  // REPAIR 3c: EVERY routing activity counter must be POSITIVE per load hold
  // (not merely routingDecisions). A zero delta in ANY of these means the
  // routing path was not exercised under load (or the metrics are laundered) —
  // an explicit fail-closed signal. (readWaitNanos is timing, reported but not
  // required positive. The 24 public metrics are UNCHANGED.)
  const POSITIVE_ROUTING_COUNTERS = ["routingSkips", "windowReadsAvoided",
    "journalProofQueries", "routingRefreshes", "windowReads", "windowReadNanos",
    "forcedRefreshes", "readWaitCount"];
  if (rtDelta !== null) {
    if (!(rtDelta.delta.routingDecisions > 0)) rtViolations.push("zero-routing (routingDecisions delta must be positive)");
    for (const k of POSITIVE_ROUTING_COUNTERS) {
      if (!(rtDelta.delta[k] > 0)) rtViolations.push(`zero-routing (${k} delta must be positive per load hold)`);
    }
  }
  add("routing-metrics",
    rtViolations.length === 0,
    "both snapshots strict-valid + monotone + invariants hold + EVERY routing counter positive per hold (deltas recomputed in gate)",
    rtDelta !== null
      ? `decisions=${rtDelta.delta.routingDecisions} skips=${rtDelta.delta.routingSkips} avoided=${rtDelta.delta.windowReadsAvoided} proof=${rtDelta.delta.journalProofQueries} reads=${rtDelta.delta.windowReads}`
      : null,
    rtViolations.length === 0 ? "" : `routing-metrics: ${rtViolations.join("; ")}`);

  // 13. Stalled reader: disconnected within budget, counter >= 1, healthy kept.
  const st = m.stalled ?? {};
  add("stalled-reader",
    st.disconnectedObserved === true &&
    isNum(st.disconnectMs) && st.disconnectMs > 0 && st.disconnectMs <= LOAD.stallDisconnectBudgetMs &&
    isNum(st.stalledDisconnectsDelta) && st.stalledDisconnectsDelta >= 1 &&
    st.healthyBudgetsHeld === true,
    `disconnect <=${LOAD.stallDisconnectBudgetMs}ms + counter>=1 + healthy budgets hold`,
    st.disconnectedObserved === true ? `${st.disconnectMs}ms` : null, st.detail ?? "");

  // 14. Ingest: rate band + EXACT SQL deltas.
  const ing = m.ingest ?? {};
  const rateOk = isNum(ing.measuredRatePerSec) &&
    ing.measuredRatePerSec >= BUDGETS.ingestRateMin && ing.measuredRatePerSec <= BUDGETS.ingestRateMax;
  add("ingest-rate", rateOk, `${BUDGETS.ingestRateMin}-${BUDGETS.ingestRateMax}/s`,
    isNum(ing.measuredRatePerSec) ? `${ing.measuredRatePerSec}/s` : null);
  add("ingest-atomic",
    isNum(ing.headDelta) && ing.headDelta > 0 &&
    isNum(ing.journalInRange) && ing.journalInRange === ing.headDelta &&
    isNum(ing.activityJournal) && isNum(ing.batches) && ing.activityJournal === ing.batches &&
    isNum(ing.otherJournal) && ing.otherJournal === ing.headDelta - ing.batches,
    "journalInRange == headDelta; activity == batches; other == headDelta - batches",
    isNum(ing.journalInRange) ? `journal=${ing.journalInRange} head=${ing.headDelta} act=${ing.activityJournal}` : null);
  // Event-load count equality: the SQL delta, the expected delta AND the
  // harness's own event counter must ALL be equal (a divergent harness count
  // can never pass on the SQL delta alone).
  add("ingest-events-exact",
    isNum(ing.eventsSqlDelta) && isNum(ing.eventsSqlDeltaExpected) &&
    ing.eventsSqlDelta === ing.eventsSqlDeltaExpected &&
    ing.eventsSqlDelta === ing.batches * LOAD.ingestBatchEvents &&
    isNum(ing.events) && ing.events === ing.eventsSqlDelta &&
    ing.batches > 0,
    "SQL load-event delta == batches * batch size == harness event count", ing.eventsSqlDelta ?? null);
  // INDEPENDENT post-hold projection-activity equivalence: the expected
  // latest_activity of every touched dense-family node is recomputed from the
  // SOURCE tables (nodes + node_events) and must EQUAL node_flat exactly —
  // the ingest loop's own bookkeeping is never the expected side. Missing
  // evidence fails (never a skip).
  // Families == min(batches, denseRoots): the touched-family set is exactly
  // the dense roots the paced ingest could have reached (batch b -> root
  // b % denseRoots) — a wrong family count fails (never a narrower check).
  const expectedFamilies = isNum(ing.batches) ? Math.min(ing.batches, FIXTURE.denseRoots) : NaN;
  const expectedActivityRows = isNum(ing.activityProjectionFamilies)
    ? ing.activityProjectionFamilies * (1 + FIXTURE.denseRunsPerRoot) : NaN;
  add("ingest-activity-exact",
    ing.activityProjectionChecked === true &&
    isNum(ing.activityProjectionFamilies) && ing.activityProjectionFamilies > 0 &&
    ing.activityProjectionFamilies === expectedFamilies &&
    isNum(ing.activityProjectionCheckedRows) &&
    ing.activityProjectionCheckedRows === expectedActivityRows &&
    isNum(ing.activityProjectionMismatch) && ing.activityProjectionMismatch === 0 &&
    isNum(ing.batches) && ing.batches > 0,
    `independent source-table activity recomputation == 0 mismatches AND exact checked-row coverage ` +
    `(families == min(batches, ${FIXTURE.denseRoots}) x ${1 + FIXTURE.denseRunsPerRoot})`,
    isNum(ing.activityProjectionMismatch)
      ? `mismatches=${ing.activityProjectionMismatch} checked=${ing.activityProjectionCheckedRows}/${expectedActivityRows}`
      : null,
    ing.activityProjectionChecked !== true ? "activity equivalence evidence missing"
      : !isNum(ing.activityProjectionFamilies) || ing.activityProjectionFamilies !== expectedFamilies
        ? `touched families wrong: ${ing.activityProjectionFamilies ?? "missing"} != min(batches, ${FIXTURE.denseRoots}) = ${expectedFamilies}`
      : !isNum(ing.activityProjectionCheckedRows) || ing.activityProjectionCheckedRows !== expectedActivityRows
        ? `checked-row coverage wrong: ${ing.activityProjectionCheckedRows ?? "missing"} != ${expectedActivityRows} (vacuous/missing rows never pass)`
      : isNum(ing.activityProjectionMismatch) && ing.activityProjectionMismatch > 0
        ? `projection latest_activity mismatches: ${ing.activityProjectionMismatch} (source-table recomputation)`
        : "");

  // 15. Server recorded AT LEAST our application ACK bytes (the global
  //     counter also includes the two REAL browsers' ACKs, so exact equality
  //     is impossible — the STRICT check is: our full sum recorded + ZERO
  //     ackMismatch (strict FIFO matched every ACK; a wrong watermark/bytes
  //     value produces mismatches, never silent passes).
  const audit = m.ackByteAudit ?? {};
  add("server-ack-recorded",
    isNum(audit.serverDelta) && isNum(audit.harnessSum) &&
    audit.harnessSum > 0 && audit.serverDelta >= audit.harnessSum,
    "server ackBytes delta >= harness ACK bytes sum; ackMismatch == 0 (metrics-integrity)",
    isNum(audit.serverDelta) ? `server=${audit.serverDelta} harness>=${audit.harnessSum}` : null);

  // 16. Real resource samples (own-JVM RSS/CPU + PG container), scoped.
  const res = m.resources ?? {};
  const resSamplesMin = Math.max(2, Math.ceil(BUDGETS.resourceSamplesMin * sampleScale));
  add("resource-samples",
    isNum(res.serverRssSamples) && res.serverRssSamples >= resSamplesMin &&
    isNum(res.pgSamples) && res.pgSamples >= resSamplesMin &&
    isNum(res.serverCpuSamples) && res.serverCpuSamples >= resSamplesMin &&
    isNum(res.serverRssPeakMb) && res.serverRssPeakMb > 0 &&
    isNum(res.pgRssPeakMb) && res.pgRssPeakMb > 0,
    `>=${resSamplesMin} scoped samples per source, positive peaks`,
    isNum(res.serverRssSamples) ? `rss=${res.serverRssSamples} pg=${res.pgSamples} cpu=${res.serverCpuSamples}` : null);

  // 16b. CPU CALIBRATION evidence + finite non-negative calibrated CPU %.
  // 100% == one logical CPU (Docker convention). clkTck MUST be a positive
  // INTEGER (the jiffies->seconds divisor from `getconf CLK_TCK`); pageSizeKb
  // MUST be valid (the statm pages->KiB unit — the sampler has NO bytes-vs-KiB
  // fallback); cpuUnits MUST be the exact recorded string; BOTH peak AND
  // steady CPU must be finite and >= 0. Without calibration the historical
  // raw-jiffies math produced bogus values (e.g. serverCpuPeakPct=2830);
  // anything missing, mis-united, negative or non-finite FAILS closed. No
  // hardware claim is made or implied by this gate.
  add("resource-cpu-calibrated",
    Number.isInteger(res.clkTck) && res.clkTck > 0 &&
    isNum(res.pageSizeKb) && res.pageSizeKb > 0 &&
    res.cpuUnits === "percent-of-one-logical-cpu" &&
    res.serverCpuSamples > 0 &&
    isNum(res.serverCpuPeakPct) && res.serverCpuPeakPct >= 0 &&
    isNum(res.serverCpuSteadyPct) && res.serverCpuSteadyPct >= 0,
    "clkTck positive integer; valid pageSizeKb; exact cpuUnits; peak AND steady CPU finite >= 0 (100% = 1 logical CPU); >0 CPU samples",
    Number.isInteger(res.clkTck)
      ? `clkTck=${res.clkTck} pageSizeKb=${res.pageSizeKb} peak=${res.serverCpuPeakPct} steady=${res.serverCpuSteadyPct} cpuSamples=${res.serverCpuSamples}`
      : "clkTck MISSING/invalid (uncalibrated)");

  // 17. Honest software-RAF evidence: measured intervals, REAL ctrl-wheel
  //     ZOOM movement AND real PAN movement demonstrated via the CAMERA
  //     attributes at stable actual readiness (data-phase == "live"),
  //     renderer recorded, hardware budget explicitly NOT verified, RTT
  //     measured. Retained-byte/node-count signals are NOT movement proof.
  const raf = m.raf ?? {};
  const liveSamplesMin = Math.max(2, Math.ceil(3 * sampleScale));
  // RAW RAF completeness: the omission accounting must AGREE with the complete
  // raw sample series — every consecutive delta over the valid frames is
  // either a recorded interval or a recorded omission (nothing silently
  // dropped; a failed read-out or an invalid raw frame fails EXPLICITLY).
  const rafRaw = isArr(raf.intervalSamples) ? raf.intervalSamples : [];
  const rafRawInvalid = rafRaw.filter((v) => !isNum(v) || v <= 0).length;
  const rafOm = raf.intervalOmissions ?? {};
  const rafAccountingOk = raf.rawReadFailed === false && raf.rawInvalid === 0 &&
    isNum(raf.rawFrames) && raf.rawFrames >= 2 &&
    isNum(rafOm.nonPositive) && isNum(rafOm.overBound) &&
    raf.intervals === rafRaw.length &&
    rafRaw.length + rafOm.nonPositive + rafOm.overBound === raf.rawFrames - 1 &&
    isNum(raf.omittedTotal) &&
    raf.omittedTotal === rafOm.nonPositive + rafOm.overBound + raf.rawInvalid;
  add("evidence-honest",
    isNum(raf.intervals) && raf.intervals > 0 &&
    isNum(raf.zoomGestures) && raf.zoomGestures > 0 &&
    isNum(raf.panGestures) && raf.panGestures > 0 &&
    isNum(raf.zoomMoved) && raf.zoomMoved >= 1 &&
    isNum(raf.panMoved) && raf.panMoved >= 1 &&
    isNum(raf.liveSamples) && raf.liveSamples >= liveSamplesMin &&
    rafAccountingOk &&
    typeof raf.renderer === "string" && raf.renderer.length > 0 &&
    raf.webgl2 === true && /swiftshader/i.test(raf.renderer) &&
    raf.hardwareFrameBudgetVerified === false &&
    isNum(raf.rttP50Ms) &&
    typeof raf.note === "string" && /camera/.test(raf.note) && /NOT verified/i.test(raf.note),
    `software RAF measured; ctrl-zoom + pan movement via camera attributes at live readiness (>=${liveSamplesMin} samples); RAW timing complete + omission accounting agreeing; non-hardware marked; RTT measured`,
    raf.renderer ?? null,
    !rafAccountingOk ? "RAW RAF timing incomplete: read-out failure, invalid raw frames, or omission accounting disagreeing with the complete sample series" : "");

  // 18. Contention + claim-lock sampling real (not best-effort empty).
  const cont = m.contention ?? {};
  add("contention-sampled",
    isNum(cont.samples) && cont.samples >= BUDGETS.contentionSamplesMin &&
    isNum(cont.claimLockSamples) && cont.claimLockSamples >= 1,
    `>=${BUDGETS.contentionSamplesMin} contention + >=1 claim-lock samples`,
    cont.samples ?? null);

  return { ok: gates.every((g) => g.ok), gates };
}

/** Base-vs-10x bounded comparison gate (per run, across phases). */
export function evaluateRepeatGate(base, repeat) {
  const gates = [];
  const add = (id, ok, budget, measured, detail = "") =>
    gates.push({ id, ok: ok === true, budget, measured: measured ?? null, detail });
  const f = BUDGETS.retainedGrowthFactor;
  const bm = base?.measurements ?? {};
  const rm = repeat?.measurements ?? {};

  const bound = (id, baseMax, repMax, absCap) => {
    const baseOk = isNum(baseMax) && baseMax > 0;
    const repOk = isNum(repMax) && repMax > 0 &&
      repMax <= baseMax * f && (absCap === undefined || repMax <= absCap);
    add(id, baseOk && repOk,
      `<= base x ${f}${absCap !== undefined ? ` and <= ${absCap}B` : ""}`,
      isNum(repMax) ? `${repMax} (base ${baseMax})` : null);
  };
  const bGeo = finiteArr(bm.geometryTotalBytes);
  const rGeo = finiteArr(rm.geometryTotalBytes);
  bound("repeat-geometry-bounded",
    bGeo.length ? Math.max(...bGeo) : NaN, rGeo.length ? Math.max(...rGeo) : NaN,
    BUDGETS.firstGeometryBytes);
  const bDet = finiteArr(bm.windowTotalBytes);
  const rDet = finiteArr(rm.windowTotalBytes);
  bound("repeat-detail-bounded",
    bDet.length ? Math.max(...bDet) : NaN, rDet.length ? Math.max(...rDet) : NaN,
    BUDGETS.windowDetailBytes);
  bound("repeat-retained-bounded",
    bm.retained?.browserMaxRetainedBytes, rm.retained?.browserMaxRetainedBytes,
    BUDGETS.retainedBytes);
  bound("repeat-outstanding-bounded",
    bm.outstanding?.serverPeakQueuedBytes, rm.outstanding?.serverPeakQueuedBytes);

  // The repeat phase must have ACTUALLY grown the forest to a TRUE 10x.
  const baseNodes = bm.seed?.nodesActual;
  const repNodes = rm.seed?.nodesActual;
  add("repeat-10x-actual",
    isNum(repNodes) && repNodes === REPEAT.totalNodes &&
    isNum(baseNodes) && repNodes >= baseNodes * 10,
    `exactly ${REPEAT.totalNodes} AND >= 10x base`, repNodes ?? null);

  return { ok: gates.every((g) => g.ok), gates };
}

/**
 * Whole-run verdict. Acceptance is DERIVED from the profile name (only "full"
 * is accepted; "quick" is a NON-ACCEPTANCE diagnostic; an unknown profile
 * fails closed). Phases must be exactly the ordered pair [base, 10x]. Event
 * growth between phases must be EXACT. No caller-supplied acceptance flag is
 * trusted — diagnostics and acceptance stay separate.
 */
export function evaluateRunGates(phases, { profileName, disk }) {
  const acceptance = profileName === "full";
  const knownProfile = profileName === "full" || profileName === "quick";
  if (!knownProfile) {
    return {
      acceptance: false, gatesOk: false, ok: false,
      acceptanceNote: `FAIL CLOSED: unknown profile '${String(profileName)}'`,
      phases: [], repeat: { ok: false, gates: [] },
    };
  }

  // Ordered named phases, exactly two.
  const names = (phases ?? []).map((p) => p?.name);
  const phasesOk = phases !== null && Array.isArray(phases) && phases.length === 2 &&
    names[0] === "base" && names[1] === "10x";
  if (!phasesOk) {
    return {
      acceptance, gatesOk: false, ok: false,
      acceptanceNote: acceptance ? "full acceptance profile" : "NON-ACCEPTANCE diagnostic run",
      phases: [],
      repeat: { ok: false, gates: [{ id: "phases-ordered", ok: false, budget: "[base, 10x] exactly", measured: JSON.stringify(names) }] },
    };
  }

  const base = phases[0];
  const rep = phases[1];
  const basePhase = evaluatePhaseGates(base, { phaseName: "base", profileName });
  const repPhase = evaluatePhaseGates(rep, { phaseName: "10x", profileName });

  // EXACT event growth: repeat seed events == base seed events + base ingest
  // events (the repeat adds NODES only — never events).
  const growthGates = [];
  const addG = (id, ok, budget, measured, detail = "") =>
    growthGates.push({ id, ok: ok === true, budget, measured: measured ?? null, detail });
  const baseSeedEvents = base?.measurements?.seed?.eventsActual;
  const baseIngestEvents = base?.measurements?.ingest?.events;
  const repSeedEvents = rep?.measurements?.seed?.eventsActual;
  const expectedGrowth = isNum(baseSeedEvents) && isNum(baseIngestEvents)
    ? baseSeedEvents + baseIngestEvents : NaN;
  addG("event-growth-exact",
    isNum(repSeedEvents) && isNum(expectedGrowth) && repSeedEvents === expectedGrowth &&
    baseSeedEvents === BASE_EVENTS,
    `repeat seed events == base seed (${BASE_EVENTS}) + base ingest (${baseIngestEvents ?? "?"})`,
    repSeedEvents ?? null);

  // Bounded DISK-USAGE monitor (run-level, fail closed): real samples across the
  // WHOLE run INCLUDING populating, a PROMPT abort is a run failure, and the
  // minimum free headroom must have stayed >= the floor. Missing/empty disk
  // evidence fails (never a skip).
  const diskFloorKb = BUDGETS.diskHeadroomFloorMb * 1024;
  const requiredMsRun = REQUIRED_HOLD_MS[profileName];
  const diskSampleScale = isNum(requiredMsRun) ? requiredMsRun / 600_000 : 1;
  const diskSamplesMin = Math.max(2, Math.ceil(BUDGETS.diskSamplesMin * diskSampleScale));
  const d = disk ?? {};
  // ZERO invalid disk samples are allowed (a failed df sample is evidence of
  // an unmeasured window — fail closed, never an tolerated exception).
  addG("disk-headroom",
    isNum(d.samples) && d.samples >= diskSamplesMin &&
    isNum(d.minFreeKb) && d.minFreeKb >= diskFloorKb &&
    d.aborted === false &&
    isNum(d.spanMs) && d.spanMs > 0 &&
    isNum(d.invalidSamples) && d.invalidSamples === 0,
    `>=${diskSamplesMin} samples over the whole run; min free >= ${BUDGETS.diskHeadroomFloorMb}MB; ZERO invalid samples; no prompt abort`,
    d.samples ?? null,
    d.aborted === true
      ? `disk headroom exhausted (${d.abortFreeKb ?? "?"}kB < floor ${diskFloorKb}kB) — run aborted promptly`
      : d.invalidSamples !== 0 ? `invalid disk samples: ${d.invalidSamples ?? "missing"} (unmeasured windows fail closed)`
      : "");

  const repeat = evaluateRepeatGate(base, rep);
  const gatesOk = basePhase.ok && repPhase.ok && repeat.ok &&
    growthGates.every((g) => g.ok);
  return {
    acceptance,
    gatesOk,
    acceptanceNote: acceptance
      ? "full acceptance profile"
      : "NON-ACCEPTANCE diagnostic run (time-only shortened); cannot gate a release",
    phases: [
      { phase: "base", ...basePhase },
      { phase: "10x", ...repPhase, extraGates: growthGates },
    ],
    repeat,
    ok: gatesOk && acceptance,
  };
}
