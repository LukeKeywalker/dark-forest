// DarkForest scale harness — profile + budget configuration (PURE module).
// Budgets are transcribed from docs/dark-forest-e2e.md "Performance checks"
// (initial calibration targets) and browser/m2-contract.md §8 bounds. No I/O.
// This module is exercised by tools/scale/tests/config.test.mjs.

// --- deterministic fixture composition (full profile; exact counts) ------------

export const FOREST = "main"; // the server's configured forest id (ServerConfig.DefaultForestId)
export const SCALE_WS = "ws-scale";
export const BASE_BIRTH = 1_000_000; // all scale births sit far above the M1 seed births

export const FIXTURE = {
  claimRoots: 3, // n-scale-claim-{0,1,2} — newest births, own conversations
  wideChildren: 30_009, // n-scale-wide-root + this many direct runs
  deepDepth: 40, // n-scale-deep-root + a 40-deep chain
  failedRoots: 5, // Failed + Unclaimed roots (sparse predicate), 1 run each
  denseRoots: 8_742, // each: 1 root + 7 runs, own conversation
  denseRunsPerRoot: 7,
};

export const FIXTURE_NODE_TOTAL =
  FIXTURE.claimRoots +
  (1 + FIXTURE.wideChildren) +
  (1 + FIXTURE.deepDepth) +
  FIXTURE.failedRoots * (1 + 1) +
  FIXTURE.denseRoots * (1 + FIXTURE.denseRunsPerRoot);

// Hard composition invariant: the full profile is EXACTLY 100,000 nodes
// (3 + 30,010 + 41 + 10 + 69,936). Any composition drift fails here, loudly.
if (FIXTURE_NODE_TOTAL !== 100_000) {
  throw new Error(`scale fixture composition drift: ${FIXTURE_NODE_TOTAL} nodes != 100000`);
}

export const EVENT_TARGET = 1_000_000;

// --- server/wire protocol constants (MIRROR; pinned by server-contract tests) ------
// WATCH_DEPTH: the depth bound every scale watch uses. WindowSpec.MaxDepth = 64
// (core/.../M2Screen.scala). It MUST cover the deepest fixture row (the deep
// chain reaches depth 40) — a smaller bound would maxDepth-filter the anchor
// row itself and silently degrade the window to a neighbour fallback.
export const WATCH_DEPTH = 64;
export const SCREEN_ROWS = 32; // M2Session.ScreenRows — geometry-band width (~one screen)
export const MAX_NODES_PER_PART = 128; // M2Session.MaxNodesPerPart
export const MAX_WINDOW_READ_ROWS = 500; // M2Session.MaxWindowReadRows
export const MAX_OVERSCAN_ROWS = 32; // M2Session.MaxOverscanRows

// Fail-closed drift guard: the watch depth must cover the deepest fixture row.
if (WATCH_DEPTH < FIXTURE.deepDepth) {
  throw new Error(`scale watch depth drift: WATCH_DEPTH ${WATCH_DEPTH} < deepest fixture depth ${FIXTURE.deepDepth}`);
}

// 10x repeat: additional OFFSCREEN roots (oldest births, own conversations).
export const REPEAT = {
  extraRoots: 900_000, // total nodes at phase 2 = FIXTURE_NODE_TOTAL + extraRoots = 1_000_000
  totalNodes: FIXTURE_NODE_TOTAL + 900_000,
};

// Deterministic ids (single source of truth for seed + validation).
export const scaleNodeId = (i) => `n-scale-${i}`;
export const scaleConvId = (i) => `conv-scale-${i}`;
export const claimRootId = (i) => `n-scale-claim-${i}`;
export const claimConvId = (i) => `conv-scale-claim-${i}`;
export const wideRootId = () => `n-scale-wide-root`;
export const wideChildId = (i) => `n-scale-wide-${i}`;
export const deepRootId = () => `n-scale-deep-root`;
export const deepChainId = (d) => `n-scale-deep-${d}`;
export const failedRootId = (i) => `n-scale-failed-${i}`;
export const failedRunId = (i) => `n-scale-failed-${i}-run`;
export const denseRootId = (i) => `n-scale-dense-${i}`;
// The dense root's CONVERSATION id (journal rows must carry the conversation,
// never the node id).
export const denseConvId = (i) => `conv-scale-dense-${i}`;
export const denseRunId = (i, r) => `n-scale-dense-${i}-run-${r}`;
export const extraRootId = (i) => `n-scale-extra-${i}`;
export const extraConvId = (i) => `conv-scale-extra-${i}`;

// Births: newest first => claim roots top the forest; extra roots bottom (offscreen).
export function births() {
  const claim = [0, 1, 2].map((i) => BASE_BIRTH + 300_002 - i); // claim-0 newest
  const wideRoot = BASE_BIRTH + 200_000;
  const deepRoot = BASE_BIRTH + 190_000;
  const failed = [0, 1, 2, 3, 4].map((i) => BASE_BIRTH + 180_000 - i * 10);
  const dense = [];
  for (let i = 0; i < FIXTURE.denseRoots; i++) dense.push(BASE_BIRTH + 100_000 - i * 10);
  return { claim, wideRoot, deepRoot, failed, dense };
}

// --- load model ------------------------------------------------------------------

/**
 * The EXACT numeric field names of the safe metrics endpoint, transcribed
 * from server/src/main/scala/darkforest/server/M2Metrics.scala `snapshotJson`
 * (validated against that source by tools/scale/tests/server-contract.test.mjs
 * — a missing/renamed field fails the pure test, never a live run).
 * Every poll sample MUST carry all of them as finite numbers; any missing,
 * NaN or malformed field makes the sample invalid (fail closed).
 */
export const METRIC_FIELDS = Object.freeze([
  "activeConnections", "activeWindowSubs", "activeHistorySubs",
  "peakQueuedBytes", "partsEmitted", "patchesEmitted", "resnapshots",
  "droppedGenerations", "discardedLateFrames", "resetStaleBase",
  "resetJournalGap", "resetAccessRevoked", "resetOversize",
  "stalledDisconnects", "poolWaitCount", "poolWaitMaxNanos",
  "journalWakeups", "idleTicks", "projectionTicks", "ackMismatch",
  "supersededDropped", "readsTotal", "ackBytes", "queueBytesTotal",
]);

/** Fields that MUST be zero for healthy clients (ignored ACKs / resets). */
export const METRIC_ZERO_FOR_HEALTHY = Object.freeze([
  "ackMismatch", "resetStaleBase", "resetJournalGap",
  "resetAccessRevoked", "resetOversize",
]);

export const LOAD = {
  // 20 HEALTHY sockets total (the gate verifies live server socket/sub counts
  // throughout): 2 mounted real browsers + 1 warm-subscribe sampler +
  // 1 dedicated claim socket + 16 other authenticated load sockets.
  // The deliberate stalled reader is IN ADDITION to these 20.
  socketsTotal: 20,
  browserContexts: 2, // ana (viewer) + ben (other viewer — badge target)
  warmSockets: 1,
  claimSockets: 1,
  otherRawSockets: 16, // socketsTotal - browserContexts - warm - claim
  stalledReaders: 1, // deliberate; in ADDITION to the 20 healthy sockets
  ingestRatePerSec: 50,
  ingestBatchEvents: 10, // 10 events per 200 ms == 50/s
  ingestBatchIntervalMs: 200,
  // Stalled reader: the server's stall timeout defaults to 10s
  // (DF_M2_STALL_TIMEOUT_MS); the gate allows the timeout plus a bounded
  // observation margin, and requires the disconnect to be OBSERVED.
  stallDisconnectBudgetMs: 45_000,
  // Warm-subscribe sampling: re-watches at an advanced generation across the hold.
  subscribeSampleIntervalMs: 15_000,
  claimCycleIntervalMs: 45_000,
  metricsPollIntervalMs: 2_000,
  resourceSampleIntervalMs: 5_000,
  // Retained GL/data-bytes probing THROUGHOUT the hold (both browsers).
  retainedSampleIntervalMs: 10_000,
  // Continuous RAF/zoom-gesture sampling THROUGHOUT the hold (SwiftShader:
  // calibration + movement evidence only — never a hardware frame claim).
  gestureIntervalMs: 2_000,
  // Setup completes BEFORE the hold clock starts; bounded setup waits.
  setupTimeoutMs: 30_000,
  // Bounded settle after the last ACK before the final metrics fetch.
  metricsSettleMs: 2_000,
  // Bounded disk-usage monitor interval (scale profile): samples the Docker
  // backing filesystem (where the anonymous PGDATA volume lives) THROUGH the
  // whole run, INCLUDING populating (seed + projection). NO other-service
  // inspection — only `df` on the recorded backing dir.
  diskCheckIntervalMs: 5_000,
  // M1 test-session bucket is 20 burst / 20-per-60s PER PEER: the harness
  // logs in at most once per synthetic actor and REUSES the scoped session
  // across that actor's sockets (no identity mixing: every socket keeps its
  // own actor's session).
  actors: ["ana", "ben", "rae"],
};

// --- budgets (gates; fail closed on missing measurements) -------------------------

export const BUDGETS = {
  subscribeP95Ms: 500, // warm subscribe -> first usable window
  commitBadgeP95Ms: 250, // claim commit -> visible badge (conservative command ts)
  firstGeometryBytes: 256 * 1024, // TOTAL geometry-band wire bytes per generation
  windowDetailBytes: 4 * 1024 * 1024, // transmitted DETAIL: all bytes per window
  outstandingBytes: 1024 * 1024, // queued/in-flight application data per socket (incl. reserve)
  retainedBytes: 32 * 1024 * 1024, // browser retained scene cache
  ingestRateMin: 45, // events/s
  ingestRateMax: 55,
  retainedGrowthFactor: 1.25, // base vs 10x bounded-buffer comparison
  subscribeSamplesMin: 8, // enough warm samples for a p95 to be meaningful
  claimCyclesMin: 4,
  retainedSamplesMin: 6, // periodic retained-bytes samples across the hold
  contentionSamplesMin: 10, // DB contention sampling must produce real samples
  resourceSamplesMin: 10, // own-JVM + PG-container resource samples across the hold
  windowChecksMin: 4, // independent window equivalence checks per phase
  // Scale disk-usage monitor (bounded; fail closed): the run ABORTS PROMPTLY
  // when free space on the Docker backing fs drops below this floor (the
  // pre-start guard requires 16 GiB; this is the during-run abort floor).
  diskHeadroomFloorMb: 2048,
  diskSamplesMin: 4, // minimum valid disk samples across the whole run
};

// --- profiles ----------------------------------------------------------------------

export const PROFILES = {
  full: {
    name: "full",
    acceptance: true,
    holdSecondsPerPhase: 600, // ten minutes per phase (base + 10x repeat)
    eventTarget: EVENT_TARGET,
    repeatExtraRoots: REPEAT.extraRoots,
  },
  quick: {
    name: "quick",
    acceptance: false, // DIAGNOSTIC ONLY — never an acceptance run
    holdSecondsPerPhase: 120, // TIME ONLY differs from full; data + budgets identical
    eventTarget: EVENT_TARGET,
    repeatExtraRoots: REPEAT.extraRoots,
  },
};

export function resolveProfile(name) {
  const p = PROFILES[name];
  if (!p) throw new Error(`unknown scale profile: ${name}`);
  return p;
}

// --- pure statistics ----------------------------------------------------------------

/** p95 of a non-empty numeric array (nearest-rank, deterministic). */
export function p95(values) {
  if (!Array.isArray(values) || values.length === 0) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const idx = Math.min(sorted.length - 1, Math.ceil(0.95 * sorted.length) - 1);
  return sorted[Math.max(0, idx)];
}

export function p50(values) {
  if (!Array.isArray(values) || values.length === 0) return null;
  const sorted = [...values].sort((a, b) => a - b);
  return sorted[Math.floor(sorted.length / 2)];
}

/** Mean of a numeric series (finite values only; null when empty). */
export function mean(values) {
  const finite = (values ?? []).filter((v) => Number.isFinite(v));
  if (finite.length === 0) return null;
  return finite.reduce((a, b) => a + b, 0) / finite.length;
}
