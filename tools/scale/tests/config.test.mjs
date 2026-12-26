// Pure-logic self-tests for the scale harness configuration (no stack touched).
// Run: node --test tools/scale/tests/   (via ./verify scale --selftest)
import test from "node:test";
import assert from "node:assert/strict";
import * as C from "../harness/config.mjs";

test("fixture composition is EXACTLY 100,000 nodes", () => {
  assert.equal(C.FIXTURE_NODE_TOTAL, 100_000);
  assert.equal(C.FIXTURE.claimRoots + (1 + C.FIXTURE.wideChildren) + (1 + C.FIXTURE.deepDepth)
    + C.FIXTURE.failedRoots * 2 + C.FIXTURE.denseRoots * (1 + C.FIXTURE.denseRunsPerRoot), 100_000);
});

test("10x repeat reaches exactly 1,000,000 nodes", () => {
  assert.equal(C.REPEAT.totalNodes, 1_000_000);
  assert.equal(C.FIXTURE_NODE_TOTAL + C.REPEAT.extraRoots, 1_000_000);
});

test("event target is 1,000,000", () => {
  assert.equal(C.EVENT_TARGET, 1_000_000);
});

test("births order: claim roots newest, extra roots oldest (offscreen)", () => {
  const b = C.births();
  // Claim roots top the forest (newest births).
  assert.ok(b.claim[0] > b.wideRoot);
  assert.ok(b.wideRoot > b.deepRoot);
  assert.ok(b.deepRoot > b.failed[0]);
  assert.ok(b.failed[0] > b.dense[0]);
  assert.ok(b.dense[C.FIXTURE.denseRoots - 1] > C.BASE_BIRTH - 1000);
  // Every extra root birth sits strictly below the entire base fixture.
  const extraBirth = C.BASE_BIRTH - 1000; // first extra root
  assert.ok(extraBirth < b.dense[C.FIXTURE.denseRoots - 1]);
  assert.ok(extraBirth - (C.REPEAT.extraRoots - 1) >= 0, "extra births stay non-negative");
});

test("ids are deterministic and disjoint across fixture families", () => {
  const ids = new Set([
    C.claimRootId(0), C.wideRootId(), C.deepRootId(), C.failedRootId(0),
    C.denseRootId(0), C.extraRootId(0),
  ]);
  assert.equal(ids.size, 6);
  assert.equal(C.wideChildId(3), "n-scale-wide-3");
  assert.equal(C.denseRunId(5, 2), "n-scale-dense-5-run-2");
});

test("profiles: full is acceptance, quick is NON-ACCEPTANCE and time-only", () => {
  const full = C.resolveProfile("full");
  const quick = C.resolveProfile("quick");
  assert.equal(full.acceptance, true);
  assert.equal(quick.acceptance, false);
  assert.equal(full.holdSecondsPerPhase, 600);
  assert.ok(quick.holdSecondsPerPhase < full.holdSecondsPerPhase);
  // Time-only: the data profile and event target are identical.
  assert.equal(quick.eventTarget, full.eventTarget);
  assert.equal(quick.repeatExtraRoots, full.repeatExtraRoots);
  assert.throws(() => C.resolveProfile("nope"));
});

test("load model matches the documented performance checks", () => {
  // 20 healthy sockets TOTAL: 2 browsers + warm + claim + 16 other raw.
  assert.equal(C.LOAD.socketsTotal, 20);
  assert.equal(C.LOAD.browserContexts + C.LOAD.warmSockets + C.LOAD.claimSockets + C.LOAD.otherRawSockets,
    C.LOAD.socketsTotal);
  assert.equal(C.LOAD.otherRawSockets, 16);
  assert.equal(C.LOAD.stalledReaders, 1); // in addition to the 20
  assert.equal(C.LOAD.ingestRatePerSec, 50);
  assert.equal((C.LOAD.ingestBatchEvents * 1000) / C.LOAD.ingestBatchIntervalMs, 50);
  // M1 test-session bucket is per-peer and bounded: reuse one scoped session
  // per actor (3 actors), never one login per socket.
  assert.deepEqual(C.LOAD.actors, ["ana", "ben", "rae"]);
});

test("budgets match docs/dark-forest-e2e.md performance checks", () => {
  assert.equal(C.BUDGETS.subscribeP95Ms, 500);
  assert.equal(C.BUDGETS.commitBadgeP95Ms, 250);
  assert.equal(C.BUDGETS.firstGeometryBytes, 256 * 1024);
  assert.ok(C.BUDGETS.windowDetailBytes > C.BUDGETS.firstGeometryBytes);
  assert.equal(C.BUDGETS.outstandingBytes, 1024 * 1024);
  assert.equal(C.BUDGETS.retainedBytes, 32 * 1024 * 1024);
  assert.ok(C.BUDGETS.retainedSamplesMin >= 2);
  assert.ok(C.BUDGETS.contentionSamplesMin >= 1);
  assert.ok(C.BUDGETS.resourceSamplesMin >= 2);
  assert.ok(C.BUDGETS.windowChecksMin >= 4);
});

test("metric field contract: the harness list is non-empty and unique", () => {
  assert.ok(C.METRIC_FIELDS.length >= 20);
  assert.equal(new Set(C.METRIC_FIELDS).size, C.METRIC_FIELDS.length);
  // The zero-for-healthy set is a subset of the published fields.
  for (const f of C.METRIC_ZERO_FOR_HEALTHY) assert.ok(C.METRIC_FIELDS.includes(f));
  // Continuous-sampling intervals are bounded and positive.
  assert.ok(C.LOAD.gestureIntervalMs > 0);
  assert.ok(C.LOAD.metricsSettleMs > 0);
  assert.ok(C.LOAD.setupTimeoutMs > 0);
});

test("p95/p50/mean are deterministic and correct on fixed inputs", () => {
  const v = [10, 20, 30, 40, 50, 60, 70, 80, 90, 100];
  assert.equal(C.p95(v), 100); // nearest-rank: ceil(0.95*10)-1 = 9 -> 100
  assert.equal(C.p50(v), 60);  // floor(10/2)=5 -> 60
  assert.equal(C.p95([]), null);
  assert.equal(C.p50([]), null);
  assert.equal(C.mean([1, 2, 3]), 2);
  assert.equal(C.mean([]), null);
  assert.equal(C.mean([1, NaN, 3]), 2); // finite values only
});

test("protocol mirror constants pin the server bounds and cover the fixture depth", () => {
  // WATCH_DEPTH = WindowSpec.MaxDepth (core/.../M2Screen.scala) and MUST cover
  // the deepest fixture row (the deep chain) — a smaller bound would
  // maxDepth-filter the anchor row and silently degrade the window.
  assert.equal(C.WATCH_DEPTH, 64);
  assert.ok(C.WATCH_DEPTH >= C.FIXTURE.deepDepth,
    `WATCH_DEPTH ${C.WATCH_DEPTH} must cover deepest fixture depth ${C.FIXTURE.deepDepth}`);
  assert.equal(C.SCREEN_ROWS, 32);          // M2Session.ScreenRows
  assert.equal(C.MAX_NODES_PER_PART, 128);  // M2Session.MaxNodesPerPart
  assert.equal(C.MAX_WINDOW_READ_ROWS, 500); // M2Session.MaxWindowReadRows
  assert.equal(C.MAX_OVERSCAN_ROWS, 32);     // M2Session.MaxOverscanRows
});

test("disk monitor configuration is bounded and fail-closed", () => {
  assert.ok(C.LOAD.diskCheckIntervalMs > 0 && C.LOAD.diskCheckIntervalMs <= 10_000);
  assert.equal(C.BUDGETS.diskHeadroomFloorMb, 2048); // 2 GiB prompt-abort floor
  assert.ok(C.BUDGETS.diskSamplesMin >= 1);
});
