// Pure-logic self-tests for the EXPLAIN statement shapes and the evidence
// sanitization (no stack touched).
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  explainWindowSql, explainDeepAnchorSql, explainDenseSql, explainSparseSql,
  validateMetricsSnapshot, processCpuPercent,
} from "../harness/sample.mjs";
import { sanitize, writeGates, writeJunit, writeMeta, writeProgress, sanitizeProgressFailure } from "../harness/evidence.mjs";
import * as C from "../harness/config.mjs";

test("metrics snapshot validation: complete finite non-negative objects pass; anything else fails", () => {
  const good = Object.fromEntries(C.METRIC_FIELDS.map((f) => [f, 0]));
  assert.equal(validateMetricsSnapshot(good), null);
  assert.match(validateMetricsSnapshot(null), /not an object/);
  assert.match(validateMetricsSnapshot([]), /not an object/);
  const missing = { ...good }; delete missing.ackMismatch;
  assert.match(validateMetricsSnapshot(missing), /missing field ackMismatch/);
  const nan = { ...good, stalledDisconnects: NaN };
  assert.match(validateMetricsSnapshot(nan), /non-finite field stalledDisconnects/);
  const str = { ...good, activeConnections: "20" };
  assert.match(validateMetricsSnapshot(str), /non-finite field activeConnections/);
  const neg = { ...good, activeConnections: -1 };
  assert.match(validateMetricsSnapshot(neg), /negative field activeConnections/);
});

test("processCpuPercent: calibrated 100% = ONE logical CPU across CLK_TCK values", () => {
  // 100 Hz: 100 jiffies in 1000ms == one core fully busy == 100%.
  assert.equal(processCpuPercent({ deltaJiffies: 100, elapsedMs: 1000, clkTck: 100 }), 100);
  // Half a core over the interval == 50%.
  assert.equal(processCpuPercent({ deltaJiffies: 50, elapsedMs: 1000, clkTck: 100 }), 50);
  // NON-100 Hz (250): 250 jiffies in 1000ms == one core == 100%.
  assert.equal(processCpuPercent({ deltaJiffies: 250, elapsedMs: 1000, clkTck: 250 }), 100);
  assert.equal(processCpuPercent({ deltaJiffies: 125, elapsedMs: 1000, clkTck: 250 }), 50);
  // NON-100 Hz (1000): 1000 jiffies in 1000ms == one core == 100%.
  assert.equal(processCpuPercent({ deltaJiffies: 1000, elapsedMs: 1000, clkTck: 1000 }), 100);
  // Multi-core: 200 jiffies in 1000ms at 100Hz == two cores == 200% (NOT /2 —
  // ActiveProcessorCount is NOT an affinity mask, the old /2 was arbitrary).
  assert.equal(processCpuPercent({ deltaJiffies: 200, elapsedMs: 1000, clkTck: 100 }), 200);
  // Idle: a zero delta is a VALID 0% (never null).
  assert.equal(processCpuPercent({ deltaJiffies: 0, elapsedMs: 1000, clkTck: 100 }), 0);
});

test("processCpuPercent: zero/invalid/malformed inputs fail closed (null, never a number)", () => {
  // Unknown / non-positive / non-integer CLK_TCK -> null (uncalibrated).
  assert.equal(processCpuPercent({ deltaJiffies: 100, elapsedMs: 1000, clkTck: null }), null);
  assert.equal(processCpuPercent({ deltaJiffies: 100, elapsedMs: 1000, clkTck: 0 }), null);
  assert.equal(processCpuPercent({ deltaJiffies: 100, elapsedMs: 1000, clkTck: -100 }), null);
  assert.equal(processCpuPercent({ deltaJiffies: 100, elapsedMs: 1000, clkTck: 100.5 }), null);
  assert.equal(processCpuPercent({ deltaJiffies: 100, elapsedMs: 1000, clkTck: undefined }), null);
  // Zero / negative / non-finite elapsed -> null (no division by zero).
  assert.equal(processCpuPercent({ deltaJiffies: 100, elapsedMs: 0, clkTck: 100 }), null);
  assert.equal(processCpuPercent({ deltaJiffies: 100, elapsedMs: -1, clkTck: 100 }), null);
  assert.equal(processCpuPercent({ deltaJiffies: 100, elapsedMs: NaN, clkTck: 100 }), null);
  // Negative jiffies delta (counter reset / pid reuse) -> null, never negative load.
  assert.equal(processCpuPercent({ deltaJiffies: -5, elapsedMs: 1000, clkTck: 100 }), null);
  // Non-finite delta -> null.
  assert.equal(processCpuPercent({ deltaJiffies: NaN, elapsedMs: 1000, clkTck: 100 }), null);
  assert.equal(processCpuPercent({ deltaJiffies: Infinity, elapsedMs: 1000, clkTck: 100 }), null);
});

test("page-size calibration FAILS CLOSED: no numeric fallback; RSS stays absent when page size unknown", () => {
  const src = fs.readFileSync(new URL("../harness/sample.mjs", import.meta.url), "utf8");
  // The old `getPageSizeKb() ?? 4096` fallback is a bytes-vs-KiB 1024x error
  // (4096 would mean 4 MiB per page instead of 4 KiB) — GONE, pinned out.
  assert.ok(!src.includes("?? 4096"), "no numeric page-size fallback allowed");
  assert.ok(!src.includes("getPageSizeKb() ??"), "constructor must not fall back on a missing page size");
  // The constructor stores the raw lookup result (null = UNKNOWN).
  assert.ok(src.includes("this.#pageSizeKb = getPageSizeKb();"),
    "page size must be stored as-is (null = unknown)");
  // BOTH RSS reads guard on a VALID page size: unknown => RSS samples ABSENT
  // (gates fail honestly instead of recording a 1024x-wrong unit).
  const guards = src.match(/if \(stat && Number\.isFinite\(this\.#pageSizeKb\) && this\.#pageSizeKb > 0\) \{/g) ?? [];
  assert.equal(guards.length, 2, "server + browser RSS reads must both guard on a valid page size");
});

test("EXPLAIN mirrors the PRODUCTION shape: eligibility + row-value keyset (A0.3)", () => {
  const sql = explainWindowSql({ before: 80, after: 160 });
  assert.match(sql, /EXPLAIN \(ANALYZE, BUFFERS\)/);
  assert.match(sql, /ORDER BY n\.root_sort_key, n\.root_id, n\.path/);
  // startPage limit = EXTENDED after + 1 (160 + overscanRows(80,160)=32 + 1):
  assert.match(sql, /LIMIT 193/);
  // Production eligibility fragments (PgStore.eligibility):
  assert.match(sql, /AND NOT n\.chain_hidden/);
  // The LIVE ancestry-visibility path subplan (A's addition):
  assert.match(sql, /unnest\(string_to_array\(n\.path_ids, '\/'\)\)/);
  assert.match(sql, /JOIN conversations pc ON pc\.conversation_id = pn\.conversation_id/);
  assert.match(sql, /WHERE pc\.hidden\)/);
  // The Read grant check and the depth bound:
  assert.match(sql, /FROM membership_grants mg/);
  assert.match(sql, new RegExp(`n\\.depth >= 0 AND n\\.depth <= ${C.WATCH_DEPTH}`));
  // flatFrom: Root-status mirror is a LEFT JOIN gated on kind='Root':
  assert.match(sql, /LEFT JOIN conversations c ON c\.conversation_id = n\.conversation_id AND n\.kind = 'Root'/);
  // Anchored form: the TWO bounded keyset seeks with the row-value comparison
  // (the btree-driving shape, not OR-expanded), literal anchor key:
  const anchored = explainDeepAnchorSql(
    { before: 10, after: 15 },
    { rk: -999, rid: "n-scale-deep-root", path: "0000000001.0000000040" });
  assert.match(anchored, /\(n\.root_sort_key, n\.root_id, n\.path\) < \(-999, 'n-scale-deep-root', '0000000001\.0000000040'\)/);
  assert.match(anchored, /\(n\.root_sort_key, n\.root_id, n\.path\) > \(-999, 'n-scale-deep-root', '0000000001\.0000000040'\)/);
  assert.doesNotMatch(anchored, /OR n\.root_sort_key/);
  // Two statements: backward (before+1, DESC) then forward (after+1, ASC):
  assert.match(anchored, /ORDER BY n\.root_sort_key DESC, n\.root_id DESC, n\.path DESC\nLIMIT 43;/);
  assert.match(anchored, /ORDER BY n\.root_sort_key ASC, n\.root_id ASC, n\.path ASC\nLIMIT 48;/);
  // A malformed anchor key is rejected (never guessed).
  assert.throws(() => explainDeepAnchorSql({ before: 1, after: 1 }, { rk: "x", rid: "r", path: "p" }));
  assert.throws(() => explainDeepAnchorSql({ before: 1, after: 1 }, null));
});

test("deep/dense/sparse evidence statements target the documented fixtures", () => {
  const key = { rk: -999, rid: "x", path: "p" };
  const deep = explainDeepAnchorSql({ before: 10, after: 15 }, key);
  const dense = explainDenseSql({ before: 80, after: 160 }, { ...key, rid: "n-scale-dense-0" });
  const sparse = explainSparseSql({ after: 160 });
  // Production M2 windows carry NO predicates — none of these may invent any:
  for (const sql of [deep, dense, sparse]) {
    assert.doesNotMatch(sql, /c\.status = /);
    assert.match(sql, new RegExp(`forest_id = '${C.FOREST}'`));
    assert.match(sql, /EXPLAIN \(ANALYZE, BUFFERS\)/);
  }
  // Sparse = the aggregate-band ROOT-LEVEL production statement:
  assert.match(sparse, /AND n\.kind = 'Root'/);
  assert.match(sparse, /ORDER BY n\.root_sort_key, n\.root_id ASC/);
  // rootStartPage reads after+2 (the production limit shape): 160 + 32 + 2:
  assert.match(sparse, /LIMIT 194/);
});

test("sanitization redacts cookie/header/credential material", () => {
  const dirty = "x df_session=abc123 authorization: Bearer zz cookie: a=b PGPASSWORD=hunter2 end";
  const clean = sanitize(dirty);
  assert.doesNotMatch(clean, /abc123/);
  // The cookie rule redacts to end-of-line, which also covers the trailing
  // PGPASSWORD material — either way, no secret material survives.
  assert.doesNotMatch(clean, /hunter2/);
  assert.match(clean, /df_session=<redacted>/);
  const dirty2 = "PGPASSWORD=hunter2 alone on a line";
  assert.match(sanitize(dirty2), /PGPASSWORD=<redacted>/);
  assert.doesNotMatch(sanitize(dirty2), /hunter2/);
});

test("evidence writers produce parseable JSON/JUnit in the run dir", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "scale-evidence-"));
  try {
    writeMeta(dir, { suite: "test", acceptance: false });
    writeGates(dir, {
      acceptance: false, ok: false,
      phases: [{ phase: "base", ok: false, gates: [{ id: "g1", ok: true }, { id: "g2", ok: false, detail: "boom <xml>" }] }],
      repeat: { ok: false, gates: [{ id: "r1", ok: false, detail: "missing" }] },
    });
    writeJunit(dir, {
      acceptance: false,
      phases: [{ phase: "base", gates: [{ id: "g1", ok: true, detail: "" }, { id: "g2", ok: false, detail: "boom <xml>" }] }],
      repeat: { gates: [{ id: "r1", ok: false, detail: "missing" }] },
    });
    const meta = JSON.parse(fs.readFileSync(path.join(dir, "meta.json"), "utf8"));
    assert.equal(meta.acceptance, false);
    const gates = JSON.parse(fs.readFileSync(path.join(dir, "gates.json"), "utf8"));
    assert.equal(gates.ok, false);
    const junit = fs.readFileSync(path.join(dir, "junit.xml"), "utf8");
    assert.match(junit, /failures="2"/);
    assert.match(junit, /&lt;xml&gt;/); // XML-escaped
    assert.match(junit, /NON-ACCEPTANCE/);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("progress evidence: atomic sanitized progress.json (stage durations, phase results, failures)", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "scale-progress-"));
  try {
    const progress = {
      suite: "test", profile: "quick", acceptance: false,
      stages: [{ name: "base-seed", status: "ok", durationMs: 1234 }],
      phases: [{ name: "base", status: "failed", failure: { where: "phase-base", kind: "Error", summary: "ingest batch 3 failed" } }],
      failure: { where: "phase-base", kind: "Error", summary: "ingest batch 3 failed" },
    };
    writeProgress(dir, progress);
    const parsed = JSON.parse(fs.readFileSync(path.join(dir, "progress.json"), "utf8"));
    assert.equal(parsed.profile, "quick");
    assert.equal(parsed.stages[0].durationMs, 1234);
    assert.equal(parsed.phases[0].status, "failed");
    // Atomic replace: no temp file is left behind.
    assert.equal(fs.existsSync(path.join(dir, "progress.json.tmp")), false);
    // Rewriting is idempotent (crash/timeout paths rewrite the record).
    writeProgress(dir, { ...progress, failure: null });
    const again = JSON.parse(fs.readFileSync(path.join(dir, "progress.json"), "utf8"));
    assert.equal(again.failure, null);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("sanitizeProgressFailure: numeric/sanitized only — never raw stderr, env or secrets", () => {
  // Raw stderr material (everything after a 'stderr:' marker) is stripped.
  const err = new Error("ingest batch 7 failed: psql: ERROR: relation \"x\" does not exist\n  at detail stderr: df_session=secretvalue PGPASSWORD=hunter2");
  const rec = sanitizeProgressFailure(err, "hold");
  assert.equal(rec.kind, "Error");
  assert.equal(rec.where, "hold");
  assert.doesNotMatch(rec.summary, /hunter2/);
  assert.doesNotMatch(rec.summary, /secretvalue/);
  assert.doesNotMatch(rec.summary, /stderr:/);
  // Bounded + single-line.
  const long = sanitizeProgressFailure(new Error("x".repeat(5000)), "w");
  assert.ok(long.summary.length <= 200);
  assert.doesNotMatch(long.summary, /\n/);
  // Non-error values and missing constructors are handled.
  assert.equal(sanitizeProgressFailure(null, "?").kind, "Error");
  assert.equal(sanitizeProgressFailure("plain", "w").summary, "plain");
  // A class name survives as the failure kind (numeric/sanitized taxonomy).
  class Timeout extends Error {}
  assert.equal(sanitizeProgressFailure(new Timeout("t"), "w").kind, "Timeout");
});

test("disk monitor: pure df parsing, headroom verdict, prompt-abort checkpoint", async () => {
  const { parseDfFreeKb, headroomVerdict, DiskMonitor } = await import("../harness/sample.mjs");
  // df -Pk parsing (header line + one data row; free = 4th column).
  assert.equal(parseDfFreeKb(
    "Filesystem 1024-blocks Used Available Capacity Mounted on\n" +
    "/dev/sda1 30832896 10000000 20000000 34% /\n"), 20000000);
  assert.equal(parseDfFreeKb(""), null);
  assert.equal(parseDfFreeKb("only a header line"), null);
  assert.equal(parseDfFreeKb("hdr\nbroken row"), null);
  // Verdict: invalid input is never a pass; abort strictly below the floor.
  assert.deepEqual(headroomVerdict(null, 100), { valid: false, abort: false });
  assert.deepEqual(headroomVerdict(-5, 100), { valid: false, abort: false });
  assert.deepEqual(headroomVerdict(200, 100), { valid: true, abort: false });
  assert.deepEqual(headroomVerdict(50, 100), { valid: true, abort: true });
  assert.deepEqual(headroomVerdict(100, 100), { valid: true, abort: false }); // equal is NOT abort
  // Monitor construction validation (no I/O until start()).
  assert.throws(() => new DiskMonitor({ backingDir: "", floorKb: 1, intervalMs: 1 }), /backingDir/);
  assert.throws(() => new DiskMonitor({ backingDir: "-x", floorKb: 1, intervalMs: 1 }), /backingDir/);
  assert.throws(() => new DiskMonitor({ backingDir: "/x", floorKb: 0, intervalMs: 1 }), /floorKb/);
  assert.throws(() => new DiskMonitor({ backingDir: "/x", floorKb: 1, intervalMs: 0 }), /intervalMs/);
  // Unstarted monitor: no abort; summary honest (zero samples, null min).
  const mon = new DiskMonitor({ backingDir: "/nonexistent-test-dir", floorKb: 1024, intervalMs: 5000 });
  mon.checkAborted("test"); // must not throw
  const s = mon.summary();
  assert.equal(s.samples, 0);
  assert.equal(s.minFreeKb, null);
  assert.equal(s.aborted, false);
  assert.match(s.note, /no other-service inspection/);
  mon.stop(); // idempotent
});

test("intervalStats: pure p95/max/min evidence; empty is honest (null, never fake)", async () => {
  const { intervalStats } = await import("../harness/sample.mjs");
  const s = intervalStats([10, 20, 30, 40, 50]);
  assert.equal(s.count, 5);
  assert.equal(s.minMs, 10);
  assert.equal(s.maxMs, 50);
  assert.ok(s.p95Ms >= 40 && s.p95Ms <= 50);
  const e = intervalStats([]);
  assert.equal(e.count, 0);
  assert.equal(e.p95Ms, null);
  assert.equal(e.maxMs, null);
  assert.deepEqual(intervalStats(null), { count: 0, p95Ms: null, maxMs: null, minMs: null });
});

test("DiskMonitor.raceAbort: pending guard on a live monitor; cancel detaches safely", async () => {
  // Pure/isolated: no df I/O — the monitor is never started, so no real
  // sampling happens; we pin the guard CONTRACT (pending while live, cancel
  // removes the waiter, no dangling rejection).
  const { DiskMonitor } = await import("../harness/sample.mjs");
  const mon = new DiskMonitor({ backingDir: "/nonexistent-test-dir", floorKb: 1024, intervalMs: 5000 });
  const g = mon.raceAbort("unit-test");
  // A live (non-aborted) monitor returns a PENDING guard: racing it against
  // an already-resolved value yields the resolved value (guard ignored).
  const winner = await Promise.race([Promise.resolve("op-done"), g.promise]);
  assert.equal(winner, "op-done");
  g.cancel(); // detaches the waiter — no dangling rejection possible
  mon.checkAborted("unit-test"); // must not throw (never aborted)
  mon.stop();
});

test("badge observer verifies the EXACT visible owner (data-claim-owner) + revision", () => {
  const src = fs.readFileSync(new URL("../harness/sample.mjs", import.meta.url), "utf8");
  // The observer takes an expected OWNER and checks the badge's data-claim-owner
  // sibling equals it (EMPTY for a free row) — the visible owner is verified
  // DURING the claim hold, not just the revision.
  assert.ok(src.includes("owner = null"));
  assert.ok(src.includes("ownerEl.getAttribute(\"data-claim-owner\") !== String(owner)"));
  assert.ok(src.includes("badge.getAttribute(\"data-claim-rev\") !== String(rev)"));
  // The MutationObserver watches data-claim-owner changes too.
  assert.ok(src.includes("\"data-claim-owner\", \"data-node\", \"data-m2-id\""));
  // Both rev AND owner must match before the badge-change moment is recorded.
  assert.ok(src.includes("window.__dfScaleBadgeAt = Date.now();"));
});
