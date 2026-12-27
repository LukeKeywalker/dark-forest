#!/usr/bin/env node
// DarkForest scale/load harness entry (owned by executor E; ./verify scale).
//
// Real stack only: the actual darkforest.server.Main process on a random
// loopback port, the optimized Scala.js bundle via DF_ASSET_ROOT, real
// WebSocket sessions from synthetic test-session cookies, TWO real Playwright
// WebGL2 contexts, and the run-owned disposable PostgreSQL from
// tools/engine/pg-lifecycle.sh (opt-in scale profile).
//
// JRE-only constraint honoured: the installed Java 21 runtime has NO javac,
// so there is NO JVM launcher and NO in-JVM ProjectionOps rebuild. BOTH
// phases build the projection with the bounded-batch set-based SQL builder
// (seed.mjs), which mirrors the published ProjectionOps semantics exactly and
// is compared against independent expected order/aggregates — any mismatch is
// a hard failure.
//
// Usage (invoked by tools/scale/run):
//   node tools/scale/harness/main.mjs --profile full|quick --seed <n>
//     --run-dir <dir> --repo-root <dir> --classpath-file <file>
//     --pg-env-file <file> --asset-root <dir> [--pg-container-id <id>]
//     --deadline-epoch-ms <epoch-ms>   (the OVERALL foreground deadline;
//     defaults to now + WATCHDOG_BUDGET_MS when run standalone)
//
// Synthetic-only: no production URL, credential or external service; the
// suite refuses to run against anything but the run-owned fixture.
import fs from "node:fs";
import path from "node:path";

import { ServerProcess } from "../../../e2e/harness/server.mjs";
import { PgHarness } from "../../../e2e/harness/pg.mjs";
import { launchBrowser, makeContext, LIST_VIEW_SELECTOR } from "../../../e2e/harness/browser.mjs";
import { openM2App } from "../../../e2e/harness/m2.mjs";

import * as C from "./config.mjs";
import { evaluateRunGates, evaluatePhaseGates } from "./budgets.mjs";
import {
  RunDeadline, DeadlineExceededError, WATCHDOG_BUDGET_MS, HARD_TOOL_TIMEOUT_MS,
} from "./deadline.mjs";
import {
  buildSeedScript, buildRepeatScript, buildAnalyzeScript, buildSqlProjectionScript,
  expectedBaseCounts, expectedRepeatCounts, validateSeed,
  expectedDfsPrefix, expectedWindowDfsSql, expectedBadgeStateSql,
  postHoldActivityCheckSql, buildClaimEligibilityPreflight,
} from "./seed.mjs";
import { canonicalizeWindow, compareDfs, checkBadges, aggregateWindowChecks, overscanRows } from "./windowcheck.mjs";
import { IngestLoop, ScaleSocket, StalledReader, claimCycleOnce } from "./load.mjs";
import { attachSocketTelemetry } from "./wsTelemetry.mjs";
import { createPatchCorrelator, attachPatchCorrelationToContext } from "./frameCorrelation.mjs";
import { createAttempt, setStage, copyPendingStages, recordFinal, finalRecord } from "./attemptStage.mjs";
import {
  parseRoutingMetrics, routingInvariants, routingDelta, routingReport, sanitizeRoutingBody,
} from "./routingMetrics.mjs";
// B's PASSIVE VISIBLE claim-badge verifier (M2-B round-2, released hashes
// verified). Claim/release visibility is verified on the VISIBLE progressive
// badge with EXACT node/conv/owner/rev identity; the legacy installBadgeObserver
// measurement is RETAINED as ADDITIONAL required evidence (never an earlier
// timestamp to pass). timeoutMs is capped at B's 15000 ceiling.
import {
  armBadgeVisibility, awaitBadgeVisibility,
} from "./badgeVisibility.mjs";
import {
  MetricsPoller, ResourceSampler, RafMotionSampler, DiskMonitor, rendererInfo,
  retainedBytesProbe, loopbackRttMs, explainWindowSql, explainDeepAnchorSql,
  explainDenseSql, explainSparseSql, sampleDbContention, sampleClaimLocks,
  installBadgeObserver, readBadgeTimestamp, sleep, intervalStats,
} from "./sample.mjs";
import {
  writeMeta, writeMeasurements, writeGates, writeExplains, writeSqlEvidence, writeJunit,
  writeProgress, sanitizeProgressFailure, sanitize,
} from "./evidence.mjs";

// --- CLI ---------------------------------------------------------------------

const args = parseArgs(process.argv.slice(2));
const profileName = args["profile"] ?? "full";
const profile = C.resolveProfile(profileName);
const seed = parseInt(args["seed"] ?? "21627", 10);
const repoRoot = path.resolve(args["repo-root"] ?? ".");
const runDir = path.resolve(args["run-dir"] ?? "target/verification");
const classpathFile = path.resolve(args["classpath-file"] ?? "");
const pgEnvFile = path.resolve(args["pg-env-file"] ?? "");
const assetRoot = path.resolve(args["asset-root"] ?? "");
const pgContainerId = args["pg-container-id"] ?? "";
const pgBackingDir = args["pg-backing-dir"] ?? "";

for (const [name, value] of Object.entries({ classpathFile, pgEnvFile, assetRoot })) {
  if (!value) { console.error(`main.mjs: --${sanitize(String(name))} is required`); process.exit(2); }
}
// The scale disk monitor is MANDATORY (bounded df on the Docker backing fs):
// a missing backing dir fails closed rather than running unmonitored.
if (!pgBackingDir || pgBackingDir.startsWith("-")) {
  console.error("main.mjs: --pg-backing-dir is required (scale disk-usage monitor; fail closed)");
  process.exit(2);
}
if (!process.versions.node.startsWith("24.")) {
  console.error(`main.mjs: explicit Node v24.22.3 required (got ${sanitize(String(process.versions.node))})`);
  process.exit(2);
}
// Refuse anything that smells like an external target (run-script argv gating
// is the first line; this is the harness-side backstop — loopback-only).
for (const [key] of Object.entries(args)) {
  if (/^(url|host|uri|endpoint|token|password|credential)$/i.test(key)) {
    console.error(`main.mjs: refusing external/credential argument --${sanitize(String(key))}`);
    process.exit(2);
  }
}

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg.startsWith("--")) {
      const key = arg.slice(2);
      const next = argv[i + 1];
      if (next !== undefined && !next.startsWith("--")) { out[key] = next; i += 1; }
      else out[key] = "true";
    }
  }
  return out;
}

// --- run ---------------------------------------------------------------------

const pg = new PgHarness(repoRoot);
let server = null;
let browser = null;
let diskMonitor = null;
const phaseResults = [];
// INCOMPLETE-RUN evidence (crash path): per-phase gates are evaluated and
// retained AS EACH PHASE COMPLETES, so a later crash still reports the
// completed phases' REAL gates (+ JUnit) instead of an empty skeleton. Never
// weakens the normal path (which re-evaluates via evaluateRunGates at the end).
const completedPhaseGates = [];
let currentPhase = null; // phase running when a crash occurs (crash-gate home)
const explains = {};
const sqlEvidence = {};
// REPAIR (item 1): a bounded CURRENT-telemetry snapshot provider, installed
// after socket-telemetry attachment (see runPhase). The CRASH path invokes it
// BEFORE teardown so crash evidence carries telemetry state even on PRECLOCK /
// midhold / raw teardown error. It stays null if a crash precedes attachment
// (no telemetry exists yet).
let telemetrySnapshotProvider = null;
let exitCode = 0;
// Command ids are GLOBAL across phases: no state reuse between phases can
// launder errors (the server's per-command idempotency must never see a
// repeated id coming from a later phase).
let claimSeqGlobal = 0;
// Writes abandoned because the disk-abort guard won the race (recorded as
// honest evidence; the run-owned fixture teardown terminates them).
const abandonedWrites = [];
const ABORT_SETTLE_MS = 2000;

// Per-script caps for the populate scripts (worst-case bounds; the OVERALL
// foreground deadline is enforced SEPARATELY by RunDeadline — a stage that
// overruns the remaining budget fails closed at its checkpoint instead of
// consuming the cleanup reserve or the external hard kill).
const SCRIPT_BOUND_MS = {
  seed: 900_000, baseProjection: 600_000, analyze: 120_000,
  repeat: 600_000,
};
const TEARDOWN_CHILD_BOUND_MS = 30_000;
let teardownClean = true;

// --- overall MONOTONIC foreground deadline (strictly before the external kill)
// The tool invocation running this suite is killed EXTERNALLY at
// HARD_TOOL_TIMEOUT_MS (1800 s — the first live quick attempt died that way
// with the fixture cleanup blocked). The watchdog fires at WATCHDOG_BUDGET_MS
// (< 1650 s) from harness start INCLUDING startup, leaving the cleanup reserve
// untouched for the bounded monitored teardown + lifecycle stop. Elapsed time
// is measured MONOTONICALLY (deadline.mjs): wall-clock jumps cannot distort it.
const deadlineArg = args["deadline-epoch-ms"];
const deadlineEpochMs = deadlineArg !== undefined ? Number(deadlineArg)
  : Date.now() + WATCHDOG_BUDGET_MS;
if (!Number.isFinite(deadlineEpochMs) || deadlineEpochMs <= 0) {
  console.error(`main.mjs: --deadline-epoch-ms must be a positive finite epoch-ms (got '${sanitize(String(deadlineArg))}')`);
  process.exit(2);
}
const deadline = new RunDeadline(deadlineEpochMs);

// --- sanitized progress evidence (run-owned ONLY; written EARLY, at every
// stage boundary, on crash AND on timeout — stage durations, phase results
// and sanitized numeric failures ONLY; never raw stderr/env/PG state/headers/
// URL/session/user data/bodies/secrets).
const progress = {
  suite: "darkforest-m2-scale",
  profile: profileName,
  acceptance: profile.acceptance,
  deadlineEpochMs,
  watchdogBudgetMs: WATCHDOG_BUDGET_MS,
  hardKillMs: HARD_TOOL_TIMEOUT_MS,
  startedAtEpochMs: Date.now(),
  stages: [],
  phases: [],
  failure: null,
};
let currentStage = { name: "harness-start", at: Date.now() };
function persistProgress() {
  try { writeProgress(runDir, progress); } catch { /* evidence best effort */ }
}
/**
 * Sanitized short error text for CONSOLE logs and EVIDENCE strings: credential
 * material redacted, raw stderr fragments stripped (psql/docker stderr NEVER
 * travels into a log or an artifact), bounded single line. Raw error stacks
 * and raw error strings are never dumped anywhere.
 */
function shortErr(err, n = 200) {
  let s = sanitize(String((err && typeof err === "object" && "message" in err) ? err.message : (err ?? "")));
  // Raw stderr NEVER travels into a log/artifact: the shared PgHarness embeds
  // raw psql stderr in 'pg sql failed (rc=N):' / 'pg script failed (rc=N):'
  // messages, and the barrier helper in 'barrier holder did not confirm:' —
  // everything from those markers onward is stripped (the sanitized prefix
  // keeps the failure class).
  s = s.split(/stderr:/i)[0]
    .split(/pg (?:sql|script) failed \(rc=\d+\):/i)[0]
    .split(/barrier holder did not confirm:/i)[0];
  return s.replace(/\s+/g, " ").trim().slice(0, n);
}
const toIntOrNull = (s) => (/^-?\d+$/.test(String(s ?? "").trim()) ? parseInt(String(s).trim(), 10) : null);

// REPAIR (round-19 review #2): CANONICAL non-negative rev parse. STRICT
// non-negative safe-integer decimal ONLY — bare parseInt would accept junk
// like "1junk" -> 1. Throws on ANY non-canonical value (fail closed; the
// message carries only bounded identifiers, NEVER the raw cell). Module-scope
// so claimTick (inside runPhase) can use it.
function canonRevOrThrow(value, convId, cycleId) {
  // STRICT: the rev MUST ALREADY be a canonical non-negative decimal STRING
  // (typeof string). NO String() coercion and NO trim() — a padded / malformed
  // SQL cell (e.g. " 5", "5\n", "5 ", or a non-string) is malformed and must
  // FAIL LOUD here rather than be silently coerced/trimmed into acceptance.
  if (typeof value !== "string" || !/^(0|[1-9]\d*)$/.test(value)) {
    throw new Error(`conversation rev not a canonical non-negative decimal string (conv ${convId}, cycle ${cycleId})`);
  }
  const n = Number(value);
  if (!Number.isSafeInteger(n)) {
    throw new Error(`conversation rev not a safe integer (conv ${convId}, cycle ${cycleId})`);
  }
  return n;
}
// REPAIR (round-19 review): SAFE rev increment — the base MUST be a safe
// non-negative integer AND base+1 MUST remain a safe integer (fail closed
// BEFORE the +1..+4 rev ladder rather than overflowing into an unsafe value).
function safeRevPlusOne(value, convId, cycleId) {
  if (!Number.isSafeInteger(value) || value < 0 || !Number.isSafeInteger(value + 1)) {
    throw new Error(`claim rev increment would not be a safe integer (conv ${convId}, cycle ${cycleId})`);
  }
  return value + 1;
}
function markStage(name, status = "ok", failure = null) {
  progress.stages.push({ name: currentStage.name, status, durationMs: Date.now() - currentStage.at });
  currentStage = { name, at: Date.now() };
  if (failure) progress.failure = failure;
  persistProgress();
}

persistProgress(); // EARLY: the run dir carries progress metadata from t=0

const watchdog = setTimeout(async () => {
  console.error("main.mjs: overall foreground deadline exceeded — aborting (fail closed, before the external hard kill)");
  clearTimeout(watchdog);
  markStage("watchdog", "failed", {
    where: "watchdog", kind: "DeadlineExceeded",
    summary: `overall deadline (watchdog budget ${WATCHDOG_BUDGET_MS}ms incl. startup, ` +
      `hard kill at ${HARD_TOOL_TIMEOUT_MS}ms) exceeded — monitored teardown; cleanup reserve kept untouched`,
  });
  const clean = await teardownBounded();
  if (!clean) console.error("main.mjs: watchdog teardown did NOT complete cleanly");
  process.exit(2);
}, deadline.timerDelayMs());

// Signals: abort promptly, monitored teardown, NONZERO exit — never hang
// holding the lock/PG, never orphan resources.
for (const [sig, code] of [["SIGINT", 130], ["SIGTERM", 143]]) {
  process.on(sig, () => {
    console.error(`main.mjs: received ${sanitize(String(sig))} — aborting (fail closed; monitored teardown)`);
    clearTimeout(watchdog);
    markStage(sig, "failed", { where: sig, kind: "Signal", summary: `received ${sanitize(String(sig))} — aborting; monitored teardown` });
    teardownBounded().then((clean) => {
      if (!clean) console.error(`main.mjs: ${sanitize(String(sig))} teardown did NOT complete cleanly`);
      process.exit(code);
    });
  });
}

/**
 * UNCONDITIONAL monitored teardown: bounded, OWN-children-only cleanup.
 * A hung server child is SIGKILLed after the bound (own pid ONLY — never
 * foreign processes); every failure is RECORDED (fail closed) — cleanup
 * failures are never silently ignored.
 */
let teardownPromise = null;
async function teardownBounded() {
  // NEVER repeat or overlap the child teardown: ONE shared promise serves
  // every path (normal end, watchdog, signal, crash) — a second caller awaits
  // the SAME attempt; a failed attempt is never retried.
  if (teardownPromise !== null) return teardownPromise;
  teardownPromise = (async () => {
  // SAFETY: NO bare process.kill on a PID — cleanup uses the OWNED child's
  // stop method only. ServerProcess.stop() is already bounded internally
  // (SIGTERM -> bounded wait -> SIGKILL on its OWN child). Failures are
  // RECORDED (fail closed), never ignored, and STOP is never repeated.
  try {
    await server?.stop();
  } catch (err) {
    teardownClean = false;
    console.error(`main.mjs: server stop FAILED: ${shortErr(err)} (owned-child stop method; no bare kill, no retry)`);
  }
  try {
    // Browser close: awaited; bounded ONLY against a hung driver (playwright
    // owns its own browser children — we never kill foreign PIDs). A timeout
    // is a RECORDED failure, not a silent pass.
    const closed = await Promise.race([
      browser?.close() ?? Promise.resolve(true),
      sleep(TEARDOWN_CHILD_BOUND_MS).then(() => false),
    ]);
    if (closed === false) {
      teardownClean = false;
      console.error("main.mjs: browser close exceeded the bound — RECORDED as teardown failure");
    }
  } catch (err) {
    teardownClean = false;
    console.error(`main.mjs: browser close FAILED: ${shortErr(err)}`);
  }
  try { diskMonitor?.stop(); } catch { /* local monitor; nothing external */ }
  return teardownClean;
  })();
  return teardownPromise;
}

/** Race a long operation against the disk monitor's PROMPT abort guard. */
async function withDiskAbort(promise, where) {
  const guard = diskMonitor.raceAbort(where);
  // The operation's rejection stays HANDLED even if the abort guard wins the
  // race (the underlying psql child may still fail later — that must never
  // become an unhandled-rejection crash; the abort error is what surfaces).
  promise.catch(() => {});
  try {
    return await Promise.race([promise, guard.promise]);
  } catch (err) {
    if (diskMonitor.aborted && /disk monitor abort/.test(String(err?.message ?? err))) {
      // The ABORT guard won the race: the underlying write may still be in
      // flight. Give it a BOUNDED settle window so live-scoped writes end as
      // cleanly as possible; if it does not finish, the run-owned fixture is
      // torn down next (the lifecycle stop removes the container, terminating
      // the docker-exec psql client — no orphans beyond our own fixture).
      // NEVER retry a huge non-idempotent write.
      abandonedWrites.push(where);
      await Promise.race([promise.catch(() => {}), sleep(ABORT_SETTLE_MS)]);
    }
    throw err;
  } finally {
    guard.cancel(); // no dangling rejections when the op settles first
  }
}

/**
 * Interruptible sleep: checks the disk monitor every 500ms (PROMPT abort)
 * plus an optional EXTRA abort check (ingest failure/closure) — any failure
 * interrupts the hold promptly instead of running it out.
 */
async function sleepChecked(monitor, ms, where, extraCheck = null) {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    monitor.checkAborted(where);
    if (extraCheck) extraCheck();
    await sleep(Math.min(500, Math.max(1, end - Date.now())));
  }
  monitor.checkAborted(where);
  if (extraCheck) extraCheck();
}

/**
 * Schedules measurement ticks STRICTLY INSIDE a bounded window: the FIRST
 * tick fires at HALF the interval (phase shift), then every `intervalMs`
 * (fixed nominal cadence — no drift, no cadence change), and a tick only
 * fires while its nominal start is strictly BEFORE `windowEndsAt` (half-open
 * end). This removes the plain-setInterval BOUNDARY ARTIFACT for intervals
 * that divide the window evenly (e.g. 15s/10s over a 600s hold): the last
 * tick never starts EXACTLY at the window end — observations start INSIDE.
 * Holds and cadences are UNCHANGED. Returns { stop() }: stop() prevents any
 * FUTURE tick; already-started callbacks are NOT cancelled (the caller
 * settles their promises and records any overrun).
 */
function startHoldTicker(intervalMs, windowEndsAt, onTick) {
  let stopped = false;
  let timer = null;
  let nextAt = Date.now() + Math.floor(intervalMs / 2); // FIRST TICK: half interval in
  const loop = () => {
    if (stopped) return;
    if (Date.now() >= windowEndsAt) return; // half-open: never AT/after the end
    onTick(nextAt); // SCHEDULED tick time (scheduled-vs-actual capture; cadence UNCHANGED)
    nextAt += intervalMs;
    timer = setTimeout(loop, Math.max(0, nextAt - Date.now()));
  };
  timer = setTimeout(loop, Math.max(0, nextAt - Date.now()));
  return { stop() { stopped = true; clearTimeout(timer); } };
}

async function main() {
  server = new ServerProcess({ classpathFile, pgEnvFile, assetRoot, logDir: path.join(runDir, "logs") });
  await server.start();
  if (server.pid === null) throw new Error("server process pid unavailable — resource sampling impossible");
  writeMeta(runDir, {
    suite: "darkforest-m2-scale",
    profile: profileName,
    acceptance: profile.acceptance,
    acceptanceNote: profile.acceptance
      ? "full acceptance profile"
      : "NON-ACCEPTANCE diagnostic run (time-only shortened); cannot gate a release",
    seed,
    node: process.version,
    javaHome: process.env.JAVA_HOME ?? "",
    playwright: "root-locked (node_modules/playwright)",
    postgres: "postgres:16-alpine (run-owned disposable, scale profile, via tools/engine/pg-lifecycle.sh)",
    projectionBuild: "bounded-batch set-based SQL (JRE-only: no javac, no in-JVM rebuild)",
    syntheticOnly: true,
    loopbackOnly: true,
  });

  // --- bounded disk-usage monitor (WHOLE run, INCLUDING populating) -----------
  // Samples the Docker backing fs (where the anonymous PGDATA volume lives); the
  // run aborts PROMPTLY when headroom is exhausted. No other-service inspection.
  diskMonitor = new DiskMonitor({
    backingDir: pgBackingDir,
    floorKb: C.BUDGETS.diskHeadroomFloorMb * 1024,
    intervalMs: C.LOAD.diskCheckIntervalMs,
  });
  await diskMonitor.start();
  // FIRST disk sample is VERIFIED BEFORE any write is created/submitted: an
  // invalid or below-floor first sample fails IMMEDIATELY (no race needed,
  // no populate write ever submitted against unmeasured headroom).
  diskMonitor.checkAborted("pre-populate-first-sample");

  // --- phase 1: base fixture (100k nodes / 1M events) ------------------------
  // Populate writes are HUGE and NON-IDEMPOTENT: retries are EXPLICIT (0 for
  // seed/projection — a blind retry would duplicate rows; 1 for ANALYZE only,
  // which is idempotent). Every write races the disk monitor so the FIRST
  // invalid sample / floor exhaustion aborts PROMPTLY — mid-write, not at the
  // next checkpoint.
  // STAGE LABELS: markStage(name) opens stage `name` AND closes the PREVIOUS
  // stage with its ACTUAL elapsed time — so every call sits BEFORE the
  // operation it names: the duration stored against a stage name is that
  // stage's OWN elapsed time, never the next operation's.
  console.log("scale: phase base — seeding 100,000 nodes + 1,000,000 events (set-based SQL)");
  deadline.check("before-base-seed", 0);
  markStage("base-seed");
  await withDiskAbort(pg.sqlScript(buildSeedScript(), { timeoutMs: SCRIPT_BOUND_MS.seed, retries: 0 }), "base-seed");
  diskMonitor.checkAborted("after-base-seed");
  deadline.check("before-base-projection", 0);
  markStage("base-projection");
  await withDiskAbort(pg.sqlScript(buildSqlProjectionScript({ phase: "base" }), { timeoutMs: SCRIPT_BOUND_MS.baseProjection, retries: 0 }), "base-projection");
  diskMonitor.checkAborted("after-base-projection");
  deadline.check("before-base-analyze", 0);
  markStage("base-analyze");
  await withDiskAbort(pg.sqlScript(buildAnalyzeScript(), { timeoutMs: SCRIPT_BOUND_MS.analyze, retries: 1 }), "base-analyze");
  diskMonitor.checkAborted("after-base-analyze");
  deadline.check("before-base-validation", 0);
  markStage("base-validation");
  const baseValidation = await validateSeed(pg, expectedBaseCounts());
  sqlEvidence.baseSeed = baseValidation;
  if (!baseValidation.sqlValidationOk) {
    // FAIL BEFORE the expensive hold: an invalid seed can NEVER reach the
    // phase hold work — the crash path writes the sanitized evidence skeleton
    // and tears down EXACTLY ONCE (no repeated child teardown).
    console.error(`scale: base seed validation FAILED: ${sanitize(baseValidation.sqlValidationDetail)}`);
    throw new Error(`base seed validation FAILED: ${sanitize(baseValidation.sqlValidationDetail).slice(0, 160)}`);
  }
  markStage("base-explains");
  await collectExplains("base");

  // CLAIM-ELIGIBILITY PREFLIGHT (phase-1 boundary): independent NAMED SQL checks
  // (exact target/grant state + owner free) BEFORE the first claim cycles —
  // fail closed on any mismatch (separate function; not the validation suite).
  await runClaimEligibilityPreflight("phase-1-base-boundary");

  diskMonitor.checkAborted("before-phase-base");
  deadline.check("before-phase-base", 0);
  // PREFLIGHT before the FIRST expensive hold: BOTH phase holds + the
  // post-hold reserve must fit the remaining budget (checkHoldStart adds the
  // reserve internally). A sibling hold that cannot complete is never
  // started — holds are NEVER shortened.
  deadline.checkHoldStart("phase-base-both-holds", profile.holdSecondsPerPhase * 2000);
  markStage("phase-base");
  currentPhase = "base";
  const basePhase = await runPhaseTracked("base", () => runPhase("base", baseValidation));
  phaseResults.push(basePhase);
  // Retain the COMPLETED base phase's REAL gates for incomplete-run evidence.
  completedPhaseGates.push({ phase: "base", ...evaluatePhaseGates(basePhase, { phaseName: "base", profileName }) });
  // Base phase COMPLETE — clear currentPhase so a crash during the repeat-SETUP
  // stages below is NOT misattributed to "base" (which would DUPLICATE the
  // completed base gate in the crash report). null == no phase running; the
  // crash handler files the crash gate under the repeat slot instead.
  currentPhase = null;
  diskMonitor.checkAborted("after-phase-base");

  // --- phase 2: 10x repeat (1,000,000 nodes, SAME viewport) -------------------
  console.log("scale: phase 10x — adding 900,000 offscreen roots (same viewport)");
  deadline.check("before-repeat-seed", 0);
  // COMBINED repeat load: buildRepeatScript is now ONE statement per bounded
  // batch that seeds the extra conversations + nodes AND projects node_flat
  // together (INSERT ... RETURNING CTEs reusing the TRUE inserted flags — no
  // 2x900k base-table re-read). There is therefore NO separate projection pass
  // and NO fabricated "repeat-projection" stage. ONE honest stage label
  // ("repeat-seed-project") covers the combined work. Its bound is the
  // ORIGINAL REPEAT bound (SCRIPT_BOUND_MS.repeat = 600,000 ms), NOT the
  // 2,400,000 ms SUM of the two former stage bounds: that sum EXCEEDED the
  // entire foreground watchdog (WATCHDOG_BUDGET_MS), so the stage timeout could
  // only ever fire AFTER the overall deadline — wrong layering. The combined
  // statement is FASTER than the old seed+project split (it reuses the true
  // inserted source flags instead of re-reading 2x900k base rows), so the
  // single REPEAT bound comfortably covers it. NO retries (fail closed).
  markStage("repeat-seed-project"); // closes the base-phase stage with its ACTUAL span
  await withDiskAbort(pg.sqlScript(buildRepeatScript(), {
    timeoutMs: SCRIPT_BOUND_MS.repeat, retries: 0,
  }), "repeat-seed-project");
  diskMonitor.checkAborted("after-repeat-seed-project");
  deadline.check("before-repeat-analyze", 0);
  markStage("repeat-analyze");
  await withDiskAbort(pg.sqlScript(buildAnalyzeScript(), { timeoutMs: SCRIPT_BOUND_MS.analyze, retries: 1 }), "repeat-analyze");
  diskMonitor.checkAborted("after-repeat-analyze");
  deadline.check("before-repeat-validation", 0);
  markStage("repeat-validation");
  const repeatValidation = await validateSeed(pg, expectedRepeatCounts(), { repeat: true });
  sqlEvidence.repeatSeed = repeatValidation;
  if (!repeatValidation.sqlValidationOk) {
    // FAIL BEFORE the expensive repeat hold (same contract as the base phase).
    console.error(`scale: repeat seed validation FAILED: ${sanitize(repeatValidation.sqlValidationDetail)}`);
    throw new Error(`repeat seed validation FAILED: ${sanitize(repeatValidation.sqlValidationDetail).slice(0, 160)}`);
  }
  markStage("repeat-explains");
  await collectExplains("10x");

  // CLAIM-ELIGIBILITY PREFLIGHT (phase-2 boundary): the owner is FREE after the
  // base phase's successful full cycles (the revision has ADVANCED — phase 2
  // rev is NOT necessarily 0; only owner-freedom is enforced here).
  await runClaimEligibilityPreflight("phase-2-10x-boundary");

  diskMonitor.checkAborted("before-phase-10x");
  deadline.check("before-phase-10x", 0);
  markStage("phase-10x");
  currentPhase = "10x";
  const repeatPhase = await runPhaseTracked("10x", () => runPhase("10x", repeatValidation));
  phaseResults.push(repeatPhase);
  // Retain the COMPLETED 10x phase's REAL gates for incomplete-run evidence.
  completedPhaseGates.push({ phase: "10x", ...evaluatePhaseGates(repeatPhase, { phaseName: "10x", profileName }) });
  currentPhase = null; // 10x COMPLETE — gates-evidence below is not a phase
  diskMonitor.checkAborted("after-phase-10x");

  // --- gates + evidence --------------------------------------------------------
  markStage("gates-evidence"); // closes the 10x phase stage with its ACTUAL span
  diskMonitor.stop();
  const diskSummary = diskMonitor.summary();
  const gates = evaluateRunGates(phaseResults, { profileName, disk: diskSummary });
  writeMeasurements(runDir, { seed, phases: phaseResults, disk: diskSummary, aborts: { abandonedWrites } });
  writeGates(runDir, gates);
  writeJunit(runDir, gates);
  writeExplains(runDir, explains);
  writeSqlEvidence(runDir, sqlEvidence);

  clearTimeout(watchdog);
  if (!gates.gatesOk) {
    console.error("scale: GATES FAILED (fail closed; see gates.json). Missing measurements, " +
      "wrong counts, timeouts, protocol anomalies and exceeded limits are all failures — no retry laundering.");
    progress.failure = { where: "gates", kind: "GatesFailed", summary: `gates FAILED (gatesOk=false); evidence under ${runDir}` };
    persistProgress();
    exitCode = 1;
  } else if (!profile.acceptance) {
    console.log("scale: quick diagnostic run PASSED its budgets — NON-ACCEPTANCE " +
      "(time-only shortened; the full profile is the only acceptance path)");
  } else {
    console.log("scale: FULL acceptance profile PASSED; evidence under " + runDir);
  }

  // UNCONDITIONAL monitored teardown + deterministic exit: the process must
  // never hang holding the lock/PG (success OR gate failure), and any cleanup
  // failure forces a NONZERO exit (fail closed).
  markStage("teardown");
  const clean = await teardownBounded();
  if (!clean) {
    console.error("main.mjs: monitored teardown did NOT complete cleanly — failing closed");
    if (exitCode === 0) exitCode = 1;
  }
  markStage("teardown-done", clean ? "ok" : "failed",
    clean ? null : { where: "teardown", kind: "TeardownFailed", summary: "monitored teardown did NOT complete cleanly — failing closed (fixture may persist; resolve via the ownership-verified lifecycle stop)" });
  process.exit(exitCode);
}

/**
 * Run one phase with sanitized progress tracking. progress.phases carries
 * MEASURED spans and numeric counts (never only the configured requested
 * duration) and is persisted BEFORE the phase runs (running), on completion
 * and on failure — early evidence survives later failures, and the record is
 * updated before the NEXT population stage starts. No synthetic results:
 * every number comes from the phase's own telemetry/measurements.
 */
async function runPhaseTracked(name, fn) {
  const startedAt = Date.now();
  const entry = {
    name, status: "running", startedAtEpochMs: startedAt,
    holdSecondsRequested: profile.holdSecondsPerPhase,
  };
  progress.phases.push(entry);
  persistProgress(); // running-phase evidence is durable BEFORE any next population
  try {
    const result = await fn();
    const m = result?.measurements ?? {};
    const t = m.telemetry ?? {};
    const num = (v) => (typeof v === "number" && Number.isFinite(v) ? v : null);
    entry.status = "completed";
    entry.endedAtEpochMs = Date.now();
    entry.elapsedMs = entry.endedAtEpochMs - startedAt;
    entry.measuredSpans = {
      clockStart: num(t.clockStart), clockEnd: num(t.clockEnd),
      ingestSpanMs: num(t.ingestMs), metricsSpanMs: num(t.metricsMs),
      resourceSpanMs: num(t.resourceMs),
    };
    entry.measuredCounts = {
      ingestBatches: num(m.ingest?.batches), ingestEvents: num(m.ingest?.events),
      measuredRatePerSec: num(m.ingest?.measuredRatePerSec),
      subscribeSamples: num(m.subscribe?.totalSamples), claimCycles: num(m.claim?.cycles),
      subscribeOverruns: num(m.subscribe?.overruns),
      subscribeOverlapAttempts: num(m.subscribe?.overlapAttempts),
      claimOverlapAttempts: num(m.claim?.overlapAttempts),
      retainedOverlapAttempts: num(m.retained?.overlapAttempts),
      retainedProbeErrors: num(m.retained?.probeErrors),
      activityProjectionMismatch: num(m.ingest?.activityProjectionMismatch),
      activityProjectionCheckedRows: num(m.ingest?.activityProjectionCheckedRows),
    };
    persistProgress();
    return result;
  } catch (err) {
    const failure = sanitizeProgressFailure(err, `phase-${name}`);
    entry.status = "failed";
    entry.endedAtEpochMs = Date.now();
    entry.elapsedMs = entry.endedAtEpochMs - startedAt;
    entry.failure = failure;
    progress.failure = failure;
    persistProgress();
    throw err;
  }
}

async function collectExplains(label) {
  explains[`${label}-initial`] = await pg.sql(explainWindowSql({ before: 80, after: 160 }));
  // The anchored keyset seeks need the anchor's ACTUAL structural key from
  // node_flat (the production binds it; we never guess it).
  const deepKey = await anchorKeyOf(C.deepChainId(C.FIXTURE.deepDepth));
  explains[`${label}-deep-keyset`] = await pg.sql(explainDeepAnchorSql({ before: 10, after: 15 }, deepKey));
  const denseKey = await anchorKeyOf(C.denseRootId(0));
  explains[`${label}-dense`] = await pg.sql(explainDenseSql({ before: 80, after: 160 }, denseKey));
  explains[`${label}-sparse`] = await pg.sql(explainSparseSql({ after: 160 }));
}

/**
 * CLAIM-ELIGIBILITY live preflight runner: executes the independent NAMED checks
 * (buildClaimEligibilityPreflight — a SEPARATE function, not the validation
 * suite) via pg.sql at a phase boundary. Each check must return a zero-mismatch
 * `count|sample` summary; ANY mismatch (or an unparseable/missing/error result)
 * FAILS CLOSED (throws — sanitized). Precondition enforcement only.
 */
async function runClaimEligibilityPreflight(label) {
  const checks = buildClaimEligibilityPreflight();
  const failures = [];
  for (const check of checks) {
    let line = "";
    try {
      line = (await pg.sql(check.sql)).split("\n").filter(Boolean)[0] ?? "";
    } catch (err) {
      failures.push(`${check.id}=query-error:${shortErr(err, 80)}`);
      continue;
    }
    // STRICT summary parsing — NEVER bare parseInt (it would accept junk like
    // "0abc"/"0 " as 0). Require EXACTLY a zero count AND an EMPTY sample: the
    // count part must be a bare integer equal to 0 (toIntOrNull's strict regex
    // rejects any non-integer junk) and the sample part must be empty. A
    // non-zero count, a non-empty sample, or any malformed/missing line fails
    // closed.
    const bar = line.indexOf("|");
    const count = toIntOrNull(bar === -1 ? "" : line.slice(0, bar));
    const sample = bar === -1 ? line : line.slice(bar + 1);
    if (count === null || count !== 0 || sample.trim() !== "") {
      failures.push(`${check.id}=${line.trim() || "missing"}`);
    }
  }
  if (failures.length > 0) {
    throw new Error(`claim-eligibility preflight FAILED at ${label}: ${sanitize(failures.join(", ")).slice(0, 200)}`);
  }
  console.log(`scale: claim-eligibility preflight (${sanitize(String(label))}) PASSED — ${checks.length} named checks, zero mismatches`);
}

/** Fetch one node's production structural key (root_sort_key, root_id, path). */
async function anchorKeyOf(nodeId) {
  const row = await pg.sql(
    `SELECT root_sort_key || '|' || root_id || '|' || path FROM node_flat ` +
    `WHERE forest_id = '${C.FOREST}' AND node_id = '${nodeId}'`);
  const line = row.split("\n").filter(Boolean)[0];
  if (!line) throw new Error(`explain anchor key missing for ${nodeId} (fail closed)`);
  const [rk, rid, p] = line.split("|");
  return { rk: Number(rk), rid, path: p };
}

// --- independent window equivalence (BOTH phases, before each hold clock) ----

/**
 * Canonical slot order + true DB-authorized DFS comparison over FIVE windows
 * (top / wide-clipped / deep / anchored-before-after / badges). Uses a
 * dedicated validation socket that is DISCONNECTED before the hold clock
 * starts (the 20 healthy sockets are the load, not the checker).
 */
async function runWindowValidation(label) {
  const checks = [];
  const valSocket = new ScaleSocket("ana");
  try {
    await valSocket.connect(server);

    // (1) TOP window: canonical slot order + exact DFS prefix (independent).
    //     The start window sends the EXTENDED after bound + 1 rows (no rows
    //     exist before the first eligible row), so the expected count is
    //     computed from the production overscan formula — NOT from the server's
    //     own row count.
    const top = await valSocket.watchWindow({ before: 80, after: 160 });
    const topCanon = canonicalizeWindow(top.frames.filter(
      (f) => f.type === "m2.opened" || f.type === "m2.chunk"));
    const topExpected = expectedDfsPrefix(160 + overscanRows(80, 160) + 1);
    const topCmp = compareDfs(topCanon.ids, topExpected);
    checks.push({ name: "top", ok: topCanon.slotsComplete && topCmp.ok,
      detail: `slots=${topCanon.slotsComplete} rows=${topCanon.ids.length} cmp=${topCmp.ok}` +
        (topCmp.reason ? ` (${topCmp.reason})` : "") });

    // (2) WIDE window, CLIPPED: 201 rows > MaxNodesPerPart (multi-part).
    const wide = await valSocket.watchWindow({ anchor: C.wideRootId(), before: 0, after: 200 });
    const wideCanon = canonicalizeWindow(wide.frames.filter(
      (f) => f.type === "m2.opened" || f.type === "m2.chunk"));
    const wideExpected = await pg.sql(expectedWindowDfsSql({
      rootId: C.wideRootId(), anchorNodeId: C.wideRootId(), before: 0, after: 200,
      depth: C.WATCH_DEPTH }));
    const wideCmp = compareDfs(wideCanon.ids, wideExpected.split("\n").filter(Boolean));
    checks.push({ name: "wide-clipped", ok: wideCanon.slotsComplete && wideCmp.ok,
      detail: `slots=${wideCanon.slotsComplete} rows=${wideCanon.ids.length} cmp=${wideCmp.ok}` });

    // (3) DEEP window: anchored inside the 40-deep chain.
    const deep = await valSocket.watchWindow({ anchor: C.deepChainId(20), before: 10, after: 15 });
    const deepCanon = canonicalizeWindow(deep.frames.filter(
      (f) => f.type === "m2.opened" || f.type === "m2.chunk"));
    const deepExpected = await pg.sql(expectedWindowDfsSql({
      rootId: C.deepRootId(), anchorNodeId: C.deepChainId(20), before: 10, after: 15,
      depth: C.WATCH_DEPTH }));
    const deepCmp = compareDfs(deepCanon.ids, deepExpected.split("\n").filter(Boolean));
    checks.push({ name: "deep", ok: deepCanon.slotsComplete && deepCmp.ok,
      detail: `slots=${deepCanon.slotsComplete} rows=${deepCanon.ids.length} cmp=${deepCmp.ok}` });

    // (4) ANCHORED before/after window inside the wide tree (siblings).
    const anch = await valSocket.watchWindow({ anchor: C.wideChildId(100), before: 40, after: 40 });
    const anchCanon = canonicalizeWindow(anch.frames.filter(
      (f) => f.type === "m2.opened" || f.type === "m2.chunk"));
    const anchExpected = await pg.sql(expectedWindowDfsSql({
      rootId: C.wideRootId(), anchorNodeId: C.wideChildId(100), before: 40, after: 40,
      depth: C.WATCH_DEPTH }));
    const anchCmp = compareDfs(anchCanon.ids, anchExpected.split("\n").filter(Boolean));
    checks.push({ name: "anchored-before-after", ok: anchCanon.slotsComplete && anchCmp.ok,
      detail: `slots=${anchCanon.slotsComplete} rows=${anchCanon.ids.length} cmp=${anchCmp.ok}` });

    // (5) BADGES: every conversation row must show the DB-authorized claim
    //     state. A claim cycle always ends RELEASED (owner null), so the OWNER
    //     state is stable across phases — but the claim-target conversations'
    //     REVISION has ADVANCED (0->4 over the base phase's cycles), so an
    //     unclaimed root's wire badge carries the ACTUAL DB rev: checkBadges
    //     compares wire.claimRev against dbState.rev (NOT a hardcoded "0" —
    //     that raised a false positive in the 10x phase). The exact-state SQL
    //     below selects the ACTUAL owner_id + claim_rev per conversation.
    //     Badge source = the LABELS part (overlaying geometry — the geometry
    //     part strips claims) plus the OVERSCAN parts (full records).
    const rows = [...(topCanon.badgeRows ?? []), ...(wideCanon.badgeRows ?? [])]
      .filter((r) => r.conversation);
    const convIds = [...new Set(rows.map((r) => r.conversation))];
    const dbLines = convIds.length > 0 ? await pg.sql(expectedBadgeStateSql(convIds)) : "";
    const dbState = new Map();
    for (const line of dbLines.split("\n").filter(Boolean)) {
      const [cid, owner, rev] = line.split("|");
      dbState.set(cid, { owner: owner === "" ? null : owner, rev });
    }
    const badgeCmp = checkBadges(rows, dbState);
    checks.push({ name: "badges", ok: badgeCmp.ok && rows.length > 0,
      detail: `rows=${rows.length} problems=${badgeCmp.problems.slice(0, 3).join("; ") || "none"}` });
  } finally {
    await valSocket.stop();
  }
  const agg = aggregateWindowChecks(checks);
  // SAFE, BOUNDED summary of ALL named check results (top / wide-clipped /
  // deep / anchored-before-after / badges) — not only the aggregate text. Each
  // check's name, ok verdict, and a sanitized detail capped at 200 chars.
  // This is the pre-clock failure evidence: if any check is bad we throw
  // BEFORE the hold starts, and this exact summary is what gets persisted
  // (the crash handler writes sqlEvidence, so it survives a crash too).
  const checkSummaries = checks.map((c) => ({
    name: sanitize(String(c.name ?? "")),
    ok: c.ok === true,
    detail: sanitize(String(c.detail ?? "")).slice(0, 200),
  }));
  const result = {
    ok: agg.ok && checks.length >= C.BUDGETS.windowChecksMin,
    count: checks.length,
    detail: agg.detail,
    checks: checkSummaries,
  };
  sqlEvidence[`windowValidation-${label}`] = result;
  console.log(`scale: window validation (${label}): ${sanitize(result.detail)}`);
  if (!result.ok) {
    // FAIL CLOSED before the hold: a bad pre-clock window check must stop the
    // run NOW — never start a hold (and burn its budget) on an invalid window.
    // The full bounded per-check summary is already in sqlEvidence; the crash
    // handler persists it, so the failure is diagnosable from the run's OWN
    // evidence rather than only the progress.json failure string.
    throw new Error(`pre-clock window validation (${sanitize(label)}) FAILED: ${sanitize(result.detail)}`);
  }
  return result;
}

// ---------------------------------------------------------------------------
// M7/F5 view-state orchestration + GENUINE evidence (REAL UI + REAL layout).
//
// F5: the full-height List REPLACES the graph surface entirely (the frozen
// 320px canvas/list split is gone), so the two genuine proofs are mutually
// exclusive per page and each page must hold the state its evidence needs:
//   * GRAPH mode (anaPage): list CLOSED through the real control; the
//     progressive canvas is the ACTUALLY-VISIBLE surface the motion
//     sampler's real wheel/pan gestures land on (no gestures on a replaced
//     or hidden canvas — ever).
//   * LIST mode (benPage): list OPEN through the real control; the rows and
//     claim badges are genuinely onscreen and drive the viewport/badge
//     evidence. Row keyboard traversal lives in the e2e layer; the scale
//     harness never synthesises rows and never clicks hidden targets.
//
// F4 NOTE: claim/release/refresh button semantics (invalid mutation buttons
// hidden + disabled; free → Claim only; owner → Release only; stale pin →
// Refresh first) are UI-layer contracts exercised in e2e (e2e/m7). The scale
// claim evidence stays PROTOCOL-level (dedicated claim socket + passive
// visible-badge verification) and NEVER clicks a mutation button, so the F4
// states cannot alter claim/badge/live/SQL metrics here. The row badge DOM
// contract (div.claim-badge > span[data-claim-rev] + span[data-claim-owner])
// is unchanged and remains the verified surface.
//
// EVERY state change below goes through the REAL `button[data-action=
// "list-view"]` control (visible-only, actionability-checked). NO script
// state writes, NO forced/hidden clicks, NO navigation/reload (the exactly-
// one-socket-per-context + ACK-byte invariants stay untouched), NO arbitrary
// sleeps (bounded Playwright waits only). Fail closed with explicit reasons.
// ---------------------------------------------------------------------------

/** Drive the REAL list-view control CLOSED (graph mode). Clicks the visible
 *  control ONLY while aria-pressed="true" (no-op when already closed — the
 *  fresh-context default), then REQUIRES aria-pressed="false" AND the screen
 *  root's data-list-view="false" within the bounded budget. Never fakes
 *  state; a missing control or a pressed state that never lands THROWS. */
async function ensureListViewClosed(page, { timeoutMs = 10000 } = {}) {
  const btn = page.locator(LIST_VIEW_SELECTOR);
  await btn.waitFor({ state: "visible", timeout: timeoutMs });
  if ((await btn.getAttribute("aria-pressed")) === "true") {
    await btn.click(); // REAL click on the VISIBLE control only
  }
  await page.waitForFunction(
    ([btnSelector, rootSelector]) => {
      const b = document.querySelector(btnSelector);
      const root = document.querySelector(rootSelector);
      return b?.getAttribute("aria-pressed") === "false" &&
        root?.getAttribute("data-list-view") === "false";
    },
    [LIST_VIEW_SELECTOR, ".darkforest-screen.m6"], { timeout: timeoutMs });
  return "closed";
}

/** GENUINE view-state evidence for ONE page (REAL layout reads ONLY — no
 *  forcing, no synthetic DOM, no hidden clicks). expectedMode:
 *    "graph" — list CLOSED (real control + root attribute), canvas ACTUALLY
 *      VISIBLE (the genuine gesture surface), band list NOT a visible target
 *      (hidden attribute or not actually visible — no vacuous click target),
 *      projection phase live.
 *    "list"  — list OPEN (real control + root attribute), band list ACTUALLY
 *      VISIBLE with rows onscreen (the honest List evidence surface), canvas
 *      REPLACED per F5 (NOT actually visible: absent, hidden or zero-rect),
 *      projection phase live.
 *  Returns a bounded fact record; THROWS (fail closed) on any mismatch —
 *  a violated F5/List genuineness contract stops the phase before the hold.
 *  ADDITIVE: no existing gate, budget or assertion is touched. */
async function measurePageViewState(page, expectedMode, { timeoutMs = 10000 } = {}) {
  const btn = page.locator(LIST_VIEW_SELECTOR);
  await btn.waitFor({ state: "visible", timeout: timeoutMs });
  const pressed = await btn.getAttribute("aria-pressed");
  const rootState = await page.getAttribute(".darkforest-screen.m6", "data-list-view");
  const facts = await page.evaluate(() => {
    const region = document.querySelector('[data-region="progressive"]');
    const canvas = document.querySelector("canvas.progressive-canvas");
    const list = document.querySelector(".band-list");
    const actuallyVisible = (el) => {
      if (el === null) return false;
      // F5: a REPLACED canvas keeps a REAL laid-out rect (position:absolute;
      // inset:0) while `visibility:hidden`, so geometry ALONE is NOT proof of
      // visibility — a rect-only read would false-positive the hidden canvas
      // as the genuine gesture surface. Check COMPUTED visibility/display
      // FIRST (visibility is inherited, so an ancestor-hidden surface is
      // caught too), then normal geometry. Pure style/layout read — no
      // forcing, no synthetic state, no hidden clicks.
      const cs = getComputedStyle(el);
      if (cs.display === "none") return false;
      if (cs.visibility === "hidden" || cs.visibility === "collapse") return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    };
    const rect = (el) => {
      if (el === null) return null;
      const r = el.getBoundingClientRect();
      return { w: r.width, h: r.height, top: r.top, left: r.left };
    };
    const rows = [...document.querySelectorAll("[data-m2-id]")];
    const rowsOnscreen = rows.filter((row) => {
      const r = row.getBoundingClientRect();
      return r.width > 0 && r.height > 0 && r.bottom > 0 && r.top < window.innerHeight;
    }).length;
    return {
      phase: region?.dataset?.phase ?? null,
      canvasPresent: canvas !== null,
      canvasVisible: actuallyVisible(canvas),
      listPresent: list !== null,
      listVisible: actuallyVisible(list),
      listHiddenAttr: list === null ? null : list.hasAttribute("hidden"),
      listRect: rect(list),
      rowCount: rows.length,
      rowsOnscreen,
      viewportH: window.innerHeight,
      cameraScale: region?.dataset?.cameraScale ?? null,
      worldTop: region?.dataset?.worldTop ?? null,
    };
  });
  const wantOpen = expectedMode === "list";
  const problems = [];
  if (pressed !== (wantOpen ? "true" : "false")) {
    problems.push(`list-view aria-pressed=${pressed} (expected ${wantOpen ? "true" : "false"})`);
  }
  if (rootState !== (wantOpen ? "true" : "false")) {
    problems.push(`root data-list-view=${rootState} (expected ${wantOpen ? "true" : "false"})`);
  }
  if (facts.phase !== "live") {
    problems.push(`projection phase=${facts.phase} (expected live)`);
  }
  if (wantOpen) {
    // F5: the List REPLACES the graph — while the list is open the canvas
    // must NOT be actually visible (absent, hidden or zero-rect).
    if (facts.canvasVisible) {
      problems.push("canvas actually visible while list open (F5 replacement violated)");
    }
    if (!facts.listVisible) problems.push("band list not actually visible");
    if (facts.rowsOnscreen < 1) problems.push("no rows onscreen in the visible list");
  } else {
    // Graph mode: the canvas is the genuine surface; the list must NOT be a
    // visible click target (frozen closed contract: hidden attribute and/or
    // out of layout — no vacuous hidden clicks).
    if (!facts.canvasVisible) {
      problems.push("canvas not actually visible in graph mode");
    }
    if (facts.listHiddenAttr !== true && facts.listVisible) {
      problems.push(`band list visible in graph mode (hiddenAttr=${facts.listHiddenAttr} visible=${facts.listVisible})`);
    }
  }
  if (problems.length > 0) {
    throw new Error(`view-state evidence (${sanitize(expectedMode)}) FAILED: ${sanitize(problems.join("; "))}`);
  }
  return { expectedMode, pressed, rootState, ...facts };
}

// --- the phase (setup BEFORE the clock; paced ingest overlapping the hold) ---

async function runPhase(name, seedValidation) {
  const holdMs = profile.holdSecondsPerPhase * 1000;
  const phase = { name, holdSeconds: profile.holdSecondsPerPhase, measurements: {} };
  const m = phase.measurements;

  // ---- SETUP (NOT counted by the hold clock; in-flight commands awaited) ----
  console.log(`scale: phase ${sanitize(name)} — setup (20 healthy sockets + 2 browsers + window validation)`);

  // 16 other authenticated load sockets (setup must COMPLETE before the clock).
  // FIRST-FAILURE metrics evidence (bounded, sanitized): capture ONE server
  // metrics snapshot at the moment the FIRST load socket closes, correlated
  // with that socket's close evidence — client-side diagnosis input for the
  // unexpected closures (server-side cause is C's domain; we only OBSERVE).
  // Bounded numeric subset only; never a body/secret; no reconnect/dummy traffic.
  let firstClosureCaptured = false;
  let firstClosureEvidence = null;
  const onFirstClosure = (ev) => {
    if (firstClosureCaptured) return;
    firstClosureCaptured = true;
    firstClosureEvidence = { trigger: ev, metrics: null, capturedAtMs: null };
    fetchMetricsSafe().then((metrics) => {
      firstClosureEvidence.capturedAtMs = Date.now();
      firstClosureEvidence.metrics = Object.fromEntries(
        Object.entries(metrics ?? {})
          .filter(([, v]) => typeof v === "number" && Number.isFinite(v))
          .slice(0, 32),
      );
    }).catch(() => { firstClosureEvidence.capturedAtMs = Date.now(); });
  };
  const rawSockets = [];
  const actors = C.LOAD.actors;
  for (let i = 0; i < C.LOAD.otherRawSockets; i++) {
    const s = new ScaleSocket(actors[i % actors.length], `raw-${i}`, { onClose: onFirstClosure });
    await s.connect(server); // throws on setup loss / failure — fail closed
    await s.watchWindow({});
    rawSockets.push(s);
  }

  // 2 real optimized WebGL2 Playwright contexts (SwiftShader only).
  browser = await launchBrowser();
  const anaContext = await makeContext(browser, server, "ana");
  const benContext = await makeContext(browser, server, "ben");
  // PASSIVE browser WS telemetry attached BEFORE navigation: context.on('page')
  // captures the app page openM2App creates (context.newPage) AND ANY later
  // page/reopen, so EVERY socket is counted. Strictly passive (no monkey
  // patches); only bounded numeric counters + a validated m2.applied diagnostic.
  const anaTel = attachSocketTelemetry(anaContext, "ana");
  const benTel = attachSocketTelemetry(benContext, "ben");
  // REPAIR (item 1): PASSIVE inbound m2.patch correlation in BEN's browser
  // WebSocket. Registered BEFORE the page opens (so the 'page'/'websocket'
  // events reach the correlator). STRICTLY passive: only bounded matched
  // records (host receivedAt + the patch watermark fields + a safe sub
  // identity) are kept — NEVER raw frames / URLs / errors / headers / secrets.
  const patchCorrelator = createPatchCorrelator();
  attachPatchCorrelationToContext(benContext, patchCorrelator);
  // REPAIR (item 1): install the bounded CURRENT-telemetry snapshot provider
  // AFTER attachment. Bounded: socket-telemetry counters + m2.applied + the
  // patch-correlation snapshot (NO raw frames / payloads / URLs / errors /
  // headers). The crash path invokes it BEFORE teardown.
  telemetrySnapshotProvider = () => ({
    capturedAtMs: Date.now(),
    ana: anaTel.snapshot(),
    ben: benTel.snapshot(),
    patchCorrelation: patchCorrelator.snapshot(),
  });
  const anaPage = await openM2App(anaContext, server);
  const benPage = await openM2App(benContext, server);

  // M7/F5 orchestration (REAL control only — see the orchestration block
  // above): anaPage holds GRAPH mode (list CLOSED; genuine canvas gestures
  // for the motion sampler), benPage keeps LIST mode (openM2App already
  // drove the real control open; rows + badges genuinely visible for the
  // viewport/badge evidence). The genuine view-state facts are captured
  // HERE (pre-clock, fail closed) and persisted additively as m.listView.
  await ensureListViewClosed(anaPage);
  const listViewEvidence = {
    capturedAtMs: Date.now(),
    graph: await measurePageViewState(anaPage, "graph"),
    list: await measurePageViewState(benPage, "list"),
  };

  // Warm-subscribe sampler socket + dedicated claim socket.
  const warmSocket = new ScaleSocket("ana", "warm", { onClose: onFirstClosure });
  await warmSocket.connect(server);
  await warmSocket.watchWindow({});
  const claimSocket = new ScaleSocket("ana", "claim", { onClose: onFirstClosure });
  await claimSocket.connect(server);
  await claimSocket.watchWindow({});
  // ACTOR IDENTITY is enforced from the OBSERVED welcome frame (the PROOF),
  // never the hardcoded constructor value: the claim session must be the intended
  // actor AS OBSERVED from the server. A missing/mismatched observed identity
  // fails closed (a distinct, verified actor session).
  const claimActorObserved = claimSocket.observedActor;
  if (claimActorObserved !== claimSocket.actor) {
    throw new Error(`claim session actor identity mismatch: observed '${sanitize(claimActorObserved)}' != intended '${sanitize(claimSocket.actor)}'`);
  }

  // Independent window equivalence (validation socket; DISCONNECTED before
  // the clock — the 20 healthy sockets are the load).
  const windowChecks = await runWindowValidation(name);

  // PRE-CLOCK MONITOR: settle, then snapshot the safe metrics endpoint. This
  // baseline (a) verifies the live counts are exactly the 20 healthy sockets
  // + window subs, and (b) anchors the server-side ACK-byte audit so setup
  // ACKs are excluded from the in-clock delta.
  await sleep(C.LOAD.metricsSettleMs);
  const preClockMetrics = await fetchMetricsSafe();
  if (preClockMetrics.activeConnections !== C.LOAD.socketsTotal ||
      (preClockMetrics.activeWindowSubs ?? 0) < C.LOAD.socketsTotal) {
    throw new Error(`phase ${name}: pre-clock live counts wrong: ` +
      `connections=${preClockMetrics.activeConnections} subs=${preClockMetrics.activeWindowSubs}`);
  }
  const preClockAckBytes = Number.isFinite(preClockMetrics.ackBytes) ? preClockMetrics.ackBytes : null;
  if (preClockAckBytes === null) {
    throw new Error(`phase ${name}: pre-clock metrics ackBytes missing/invalid — ACK audit impossible (fail closed)`);
  }

  // PASSIVE browser WS telemetry: EXACTLY ONE socket per real context, no
  // errors/reopens/early closes/reconnects/additional navigation — fail closed
  // BEFORE the hold. Missing telemetry (0 sockets) is itself a failure.
  const preTelAnomalies = [...anaTel.anomalies("preclock"), ...benTel.anomalies("preclock")];
  if (preTelAnomalies.length > 0) {
    throw new Error(`phase ${name}: ${sanitize(preTelAnomalies.join("; "))}`);
  }
  // m2.applied diagnostic START anchor (browser-only; recorded for the start/end
  // comparison with NO equality claim across sampling skew — the raw server-side
  // ACK byte gates remain the authoritative audit and are UNCHANGED).
  const anaM2Start = { ...anaTel.m2Applied };
  const benM2Start = { ...benTel.m2Applied };

  // PRE-CLOCK GENUINE page scroll: keep ALL claim targets in the viewport &
  // viable BEFORE the hold — B's VISIBLE verifier requires the badge element
  // ON-SCREEN, so an off-screen target would (correctly) fail the visibility
  // verdict. GENUINE scroll ONLY (scrollIntoView) — NO camera/state/DOM
  // forcing. Fail CLOSED if any target row is missing or the targets cannot
  // all be brought into the viewport (a real signal, never laundered).
  const claimTargetNodeIds = Array.from({ length: C.FIXTURE.claimRoots }, (_, t) => C.claimRootId(t));
  const viewportCheck = await benPage.evaluate((nodeIds) => {
    const forest = document.querySelector("#forest[data-m2='active']");
    if (!forest) return { ok: false, reason: "forest surface missing" };
    const rows = nodeIds.map((id) => forest.querySelector(`[data-m2-id="${id}"]`));
    const missing = rows.filter((r) => !r).length;
    if (missing > 0) return { ok: false, reason: `${missing} claim target row(s) missing in DOM` };
    rows[0].scrollIntoView({ block: "center", inline: "nearest" }); // GENUINE scroll
    const w = window.innerWidth;
    const h = window.innerHeight;
    // REPAIR (item 1): require BOTH the rev + owner badge spans of EVERY target
    // RENDERED (B's frozen contract: div.claim-badge > span[data-claim-rev] +
    // sibling span[data-claim-owner]) PLUS a CENTER HIT on each row (the row —
    // or a descendant — is the topmost element at its center: a FULLY visible
    // row, NOT a partial/clipped/covered one). GENUINE layout inspection ONLY
    // (getClientRects / getBoundingClientRect / elementFromPoint) — NO
    // camera/state/DOM forcing. Fail closed with a per-target reason.
    for (let i = 0; i < rows.length; i += 1) {
      const row = rows[i];
      const rev = row.querySelector("span[data-claim-rev]");
      const owner = row.querySelector("span[data-claim-owner]");
      if (!rev || !owner) {
        return { ok: false, reason: `claim target ${i}: rev/owner badge span MISSING (badge not rendered)` };
      }
      if (rev.getClientRects().length === 0 || owner.getClientRects().length === 0) {
        return { ok: false, reason: `claim target ${i}: rev/owner badge span NOT rendered (zero rects)` };
      }
      const r = row.getBoundingClientRect();
      if (!(r.width > 0 && r.height > 0 && r.bottom > 0 && r.top < h && r.right > 0 && r.left < w)) {
        return { ok: false, reason: `claim target ${i}: row not onscreen after genuine scroll` };
      }
      const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
      if (!hit || (hit !== row && !row.contains(hit))) {
        return { ok: false, reason: `claim target ${i}: CENTER HIT failed (row is not the topmost element at its center — partial/covered)` };
      }
      // REPAIR (final review): BOTH actual badge spans must INDIVIDUALLY center
      // hit (the topmost element at each span's center is that span) IN ADDITION
      // to the row — a clipped/covered/overlapping span is a real failure.
      for (const [label, span] of [["rev", rev], ["owner", owner]]) {
        const sr = span.getBoundingClientRect();
        if (!(sr.width > 0 && sr.height > 0)) {
          return { ok: false, reason: `claim target ${i}: ${label} span has zero area` };
        }
        const sh = document.elementFromPoint(sr.left + sr.width / 2, sr.top + sr.height / 2);
        if (!sh || (sh !== span && !span.contains(sh))) {
          return { ok: false, reason: `claim target ${i}: ${label} span CENTER HIT failed (not topmost at its center)` };
        }
      }
    }
    return {
      ok: true,
      reason: "all claim targets: rev+owner spans rendered + row AND both spans individually center-hit after genuine scroll",
    };
  }, claimTargetNodeIds);
  if (viewportCheck.ok !== true) {
    throw new Error(`phase ${name}: pre-clock viewport scroll FAILED: ${sanitize(viewportCheck.reason ?? "unknown")}`);
  }

  // ---- THE CLOCK: paced ingest starts with ALL 20 healthy mounted and
  //      window-subscribed; the full overlap is sustained per phase. --------
  // FAIL CLOSED if too late: a hold that cannot COMPLETE inside the overall
  // foreground deadline (hold + post-hold reserve) is NEVER started — the
  // hold is never cut to fit the budget and never left running at the
  // watchdog/external hard kill (the first live quick attempt was killed at
  // 1800 s mid-run with cleanup blocked; this gate makes that impossible).
  deadline.checkHoldStart(`phase-${name}-hold-start`, holdMs);
  const clockStart = Date.now();
  const metrics = new MetricsPoller(server);
  const ingest = new IngestLoop();
  const sampler = new ResourceSampler({
    serverPid: server.pid, pgContainerId,
    browserPid: browser.process?.()?.pid ?? null,
  });
  const subscribeSamples = [];
  const ackBaseline = [...rawSockets, warmSocket, claimSocket]
    .reduce((a, s) => a + s.measurements.ackBytes, 0); // ACKs before the clock are excluded

  metrics.start();
  sampler.start();
  const headBeforeIngest = await pg.head(C.FOREST);
  const loadEventsBefore = await pg.count(
    `SELECT count(*) FROM node_events WHERE data = '{"synthetic":"load"}'`);

  // REPAIR (round-19 review #1): ingestError + ingestPromise (the PACED INGEST)
  // are MOVED down to the hold-start block so pacing aligns IMMEDIATELY with
  // holdStartedAt/holdEndsAt + the half-open tickers (NO I/O in between), and
  // routingStart is fetched BEFORE paced ingest starts.

  // Warm-subscribe sampler (advanced-generation re-watches; observer ACKs).
  // EVERY tick is tracked by its ACTUAL promise (the previous code stored a
  // plain {} marker — allSettled then NEVER awaited the callbacks). An
  // ATTEMPTED overlap (a tick firing while a previous re-watch is still in
  // flight) is RECORDED as an error/overrun count — never silently lost —
  // and the new observation STILL runs and is tracked.
  const subscribeInFlight = new Set();
  let subscribeOverlapAttempts = 0;
  const subscribeTick = () => {
    if (subscribeInFlight.size > 0) subscribeOverlapAttempts += 1;
    const p = (async () => {
      try {
        const { subscribeMs, phaseMs } = await warmSocket.watchWindow({});
        // Per-sample passive attribution: phaseMs = arrival offsets (opened /
        // geometry / detail / ready) from the watch SEND time, on the SAME
        // client clock (mutually comparable; NOT a server/commit clock). purely
        // ADDITIVE — the subscribe gate still reads `ms` ONLY (unchanged).
        subscribeSamples.push({ t: Date.now(), ms: subscribeMs, phaseMs });
      } catch (err) {
        subscribeSamples.push({ t: Date.now(), ms: null, phaseMs: null, error: shortErr(err, 120) });
      } finally {
        subscribeInFlight.delete(p);
      }
    })();
    subscribeInFlight.add(p);
    return p;
  };

  // Claim cycles: badge measured by the IN-PAGE observer at the ACTUAL badge
  // change in the OTHER active browser (ben), armed BEFORE the command.
  const badgeSamples = [];
  // Bounded per-cycle claim attribution. send→result is a HOST-to-HOST offset
  // (commandSentAt -> claimResultAt, both host-event); send→visible is a
  // CROSS-clock conservative bound (HOST commandSentAt -> other-browser
  // page-DOM visible ts), NOT one clock — the two are NEVER pooled/compared as
  // same-clock. badgeSamples (send→visible) remains the GATED series (UNCHANGED);
  // this parallel series is DIAGNOSTIC.
  const claimAttributionSamples = [];
  // B's VISIBLE claim-badge latency series (SEND commandSentAt -> visible ts), SEPARATE
  // from the legacy badgeSamples distribution (never pooled). Failures are
  // recorded (never dropped) and fail the cycle.
  const claimVisibilitySamples = [];
  const claimVisibilityFailures = [];
  // B's VISIBLE FIRST-RELEASE latency series (release SEND commandSentAt -> visible ts),
  // a SEPARATE distribution from BOTH claimVisibilitySamples and badgeMs (never
  // pooled). The release verdict is REQUIRED (awaited) before reclaim;
  // failures are recorded (never dropped) and fail the cycle.
  const releaseVisibilitySamples = [];
  const releaseVisibilityFailures = [];
  let dbEffectsOk = true;
  let dbEffectsDetail = "";
  let cycles = 0;
  // EVERY failed claim attempt's sanitized metadata is persisted (not just the
  // LAST cycle): one bounded entry per failure, sanitized (no raw stderr/body).
  const claimFailedAttempts = [];
  // EVERY claim cycle is tracked by its ACTUAL promise (the previous code
  // kept only the LAST cycle promise — overlapping cycles were never awaited
  // at the hold end). An ATTEMPTED overlap is RECORDED (never silently lost).
  const inFlightClaims = new Set();
  // REPAIR (item 2): mutable per-attempt ACTION-STAGE objects (one per claim
  // tick, created at tick start) + their bounded eventual records. The cutoff
  // copies pending stages SYNCHRONOUSLY; settlement records outcomes SEPARATELY.
  const claimAttempts = new Set();
  const claimFinalStages = []; // bounded by the (profile-bounded) cycle count
  // REPAIR (round-19 review #3): bounded per-cycle ACTION FACTS (claim + first
  // release) with SEPARATE host vs page-DOM clock labels — persisted evidence.
  const claimActionFacts = [];
  // REPAIR (round-19 review): synchronous per-cycle action STATE (cycle ->
  // {claim, release}) captured at the cutoff for PENDING cycles ONLY.
  const cycleActionState = new Map();
  // Cadence capture (M2-INVALIDATION-1D): SCHEDULED vs ACTUAL start per claim
  // cycle. The cadence itself (startHoldTicker: first tick at half interval,
  // then every interval, half-open) is UNCHANGED — this only OBSERVES it.
  const claimCycleTiming = [];
  let claimOverlapAttempts = 0;
  const claimTick = (scheduledAt) => {
    // REPAIR (round-19 review #2): the mutable per-attempt stage object AND the
    // cycle id are snapshotted ONCE at tick start (BEFORE any await). The
    // MUTABLE claimSeqGlobal is incremented synchronously here and snapshotted
    // into the CONST cycleId — the mutable value is NEVER read again after an
    // await (an overlapping tick could otherwise have advanced it).
    claimSeqGlobal += 1;
    const cycleId = claimSeqGlobal;
    // REPAIR (round-19 review): EVERY cycleTiming record carries its cycle id;
    // keys coordinated to the shared schema {cycle, scheduledAt, actualAt, driftMs}.
    const actualAt = Date.now();
    claimCycleTiming.push({ cycle: cycleId, scheduledAt, actualAt, driftMs: actualAt - scheduledAt });
    if (inFlightClaims.size > 0) claimOverlapAttempts += 1;
    const attempt = createAttempt(cycleId);
    claimAttempts.add(attempt);
    const cyclePromise = (async () => {
      const target = cycleId % C.FIXTURE.claimRoots;
      const nodeId = C.claimRootId(target);
      const convId = C.claimConvId(target);
      let cycleOk = true; // EXPLICIT truthful result — success is NEVER assumed
      try {
        // REPAIR (round-19 review #2): the INITIAL action stage is set BEFORE
        // the FIRST pg.conversationRow / observer arming / internal initial SQL.
        setStage(attempt, "db-initial");
        const row = await pg.conversationRow(convId);
        // REPAIR (round-19 review #2): CANONICAL observed rev — strict
        // non-negative safe-integer decimal ONLY (bare parseInt accepts junk
        // like "1junk" -> 1). Throws on ANY non-canonical value.
        const observedRev = canonRevOrThrow(row[1], convId, cycleId);
        // REPAIR (round-19 review): explicit stage BEFORE the observer install;
        // SAFE rev increment (guard before the +1..+4 rev ladder — never an
        // unguarded observedRev + 1 that could overflow to an unsafe value).
        setStage(attempt, "observer-install");
        const claimExpectedRev = safeRevPlusOne(observedRev, convId, cycleId);
        await installBadgeObserver(benPage, { nodeId, convId, rev: claimExpectedRev, owner: claimActorObserved });
        // B's PASSIVE VISIBLE verifier: ARM before the command (armAtMs <=
        // commandSentAt). The legacy observer above is RETAINED as additional
        // evidence — NOT replaced, and its timestamp is never used to pass B's
        // check earlier. The actual canonical expected rev is passed at ARM.
        setStage(attempt, "claim-arm");
        const visSpec = { nodeId, convId, kind: "claim", owner: claimActorObserved, rev: claimExpectedRev };
        const visArm = await armBadgeVisibility(benPage, visSpec);
        // Release-observer handle/spec — armed at the END of onClaimed (which is
        // awaited BEFORE the release send) and consumed by onReleased.
        let releaseVisArm = null;
        let releaseVisSpec = null;
        // REPAIR (item 1): ARM the expected inbound m2.patch observation BEFORE
        // the CLAIM send (arm <= send). The DEDICATED claim op is matched on the
        // EXACT canonical rev + owner (the observed actor).
        // REPAIR (item 2): an INVALID arm (no live READY Ben watch identity, or
        // a replaced-watch mismatch) is an EXPLICIT failure — NEVER a success.
        if (!patchCorrelator.arm({ action: "claim", cycle: cycleId, nodeId, convId, owner: claimActorObserved, claimRev: String(claimExpectedRev) })) {
          throw new Error(`claim correlator arm rejected (cycle ${cycleId}): no live ready Ben watch identity`);
        }
        const cycle = await claimCycleOnce({
          server, pg, client: claimSocket.client, subId: claimSocket.subId,
          convId, commandSeq: cycleId, expectedOwner: claimActorObserved,
          // REPAIR (item 2): mutate the attempt's stage IN PLACE before each
          // action/send/result/SQL/visibility (NOT a Promise restructuring).
          onStage: (s) => setStage(attempt, s),
          // REPAIR (item 2): SYNCHRONOUS send/result hooks. onSend activates the
          // correlator with the EXACT commandSentAt/releaseCommandSentAt (the SAME
          // values actionFacts record — NOT a second Date.now()) BEFORE sendText;
          // onSend/onResult persist each instant AS IT OCCURS into the per-cycle
          // pending state (NOT after the matching awaits), so a cycle pending at
          // the cutoff carries them. NO asynchronous work in either hook.
          onSend: (action, sendAt) => {
            // REPAIR (final review): the correlator activation is FAIL-LOUD — a
            // rejected activation (unarmed / wrong action+cycle / duplicate /
            // watch no longer ready / invalidated) THROWS instead of being
            // silently ignored. cycleId is the ARMED cycle (arm <= send).
            if (!patchCorrelator.onSend(action, cycleId, sendAt)) {
              throw new Error(`correlator activation rejected (${action}, cycle ${cycleId})`);
            }
            const st = cycleActionState.get(cycleId) ?? {};
            st[action] = { ...(st[action] ?? {}), sendAt };
            cycleActionState.set(cycleId, st);
          },
          onResult: (action, resultAt) => {
            const st = cycleActionState.get(cycleId) ?? {};
            st[action] = { ...(st[action] ?? {}), resultAt };
            cycleActionState.set(cycleId, st);
          },
          onClaimed: async (partial) => {
            // REPAIR (round-19 review): explicit stage BEFORE the legacy
            // observer wait (the readBadgeTimestamp poll).
            setStage(attempt, "legacy-visible-wait");
            const deadline = Date.now() + 15000;
            let ts = null;
            while (ts === null && Date.now() < deadline) {
              ts = await readBadgeTimestamp(benPage);
              if (ts === null) await sleep(25);
            }
            if (ts === null) throw new Error("badge change never observed in the other browser");
            badgeSamples.push(ts - partial.commandSentAt);
            // Passive attribution: send→result (claim RESULT frame, HOST-event
            // clock) AND send→visible (HOST send -> other-browser page-DOM
            // visible — a CROSS-clock conservative bound, NOT one clock). The
            // inbound-patch→DOM-visible sub-segment in the OTHER browser is NOT
            // separately timed here; send→visible is its conservative bound.
            claimAttributionSamples.push({
              sendToResultMs: partial.claimResultAt - partial.commandSentAt,
              sendToVisibleMs: ts - partial.commandSentAt,
            });
            // B's VISIBLE verdict on the ACTUAL commandSentAt + the arm time,
            // timeoutMs capped at 15000. Fail-closed: timeout / no visibility /
            // callback rejection FAILS the cycle (recorded, never laundered).
            setStage(attempt, "claim-visible-wait");
            const visVerdict = await awaitBadgeVisibility(benPage, visSpec, {
              armAtMs: visArm.armAtMs, commandSentAt: partial.commandSentAt, timeoutMs: 15_000,
            });
            if (visVerdict.ok === true) {
              claimVisibilitySamples.push(visVerdict.latencyMs);
              // REPAIR (item 2): persist the VISIBLE instant AS IT OCCURS (B's
              // ACTUAL verdict ts) — NOT after the patch-waiting await below.
              const visState = cycleActionState.get(cycleId) ?? {};
              visState.claim = { ...(visState.claim ?? {}), visibleAt: visVerdict.ts };
              cycleActionState.set(cycleId, visState);
            } else {
              claimVisibilityFailures.push({
                cycle: cycleId, reason: sanitize(String(visVerdict.reason ?? "not-visible")),
              });
              throw new Error(`claim badge not verified VISIBLE (cycle ${cycleId}): ${visVerdict.reason}`);
            }
            // ARM the RELEASE observer BEFORE claimCycleOnce proceeds to the
            // release send (onClaimed is awaited before the release). The
            // release advances rev to claimedRev+1 and clears the owner; the
            // genuine expected rev + owner:null are passed at ARM.
            setStage(attempt, "release-arm");
            const releaseExpectedRev = safeRevPlusOne(partial.claimedRev, convId, cycleId);
            releaseVisSpec = { nodeId, convId, kind: "release", owner: null, rev: releaseExpectedRev };
            releaseVisArm = await armBadgeVisibility(benPage, releaseVisSpec);
            // REPAIR (round-19 review #3): CAPTURE the CLAIM inbound-patch match
            // BEFORE re-arming for the RELEASE (bounded wait if the passive
            // event callback is delivered later). Keyed by the EXACT cycle, so a
            // prior/late action's match is NEVER reused for this action.
            setStage(attempt, "claim-patch-wait");
            const claimMatch = await patchCorrelator.waitForMatch("claim", cycleId, 5000);
            // REPAIR (round-19 review #3): persist the bounded CLAIM ACTION
            // FACTS — host send/result + matched host receipt + send→result /
            // send→matching-patch offsets (HOST clock); page-DOM visible ts +
            // conservative send→visible (PAGE clock). SEPARATE labels; commit is
            // NOT observable and NO result-before-match order is assumed. A
            // missing match is recorded null — the gate fails it explicitly.
            claimActionFacts.push({
              cycle: cycleId, action: "claim", nodeId, convId,
              // REPAIR (round-19 review): the CLAIMED rev (NOT the PRE-claim
              // observedRev); B's ACTUAL visible-verdict ts + latency (NOT the
              // legacy observer ts). Legacy badge samples stay SEPARATE.
              rev: String(partial.claimedRev), owner: claimActorObserved,
              hostClock: "host-event",
              hostSendAtMs: partial.commandSentAt, hostResultAtMs: partial.claimResultAt,
              sendToResultMs: partial.claimResultAt - partial.commandSentAt,
              matchedReceiptAtMs: claimMatch === null ? null : claimMatch.receivedAt,
              matchedClock: claimMatch === null ? null : claimMatch.clock,
              sendToMatchingPatchMs: claimMatch === null ? null : claimMatch.receivedAt - partial.commandSentAt,
              domClock: "page-dom",
              domVisibleTsMs: visVerdict.ts, sendToVisibleMs: visVerdict.latencyMs,
            });
            // REPAIR (item 2): the per-cycle ACTION STATE is persisted AS IT
            // OCCURS (sendAt via onSend, resultAt via onResult, visibleAt when B's
            // verdict arrives — above); the matched receipt is read via getMatch
            // AT THE CUTOFF (no retrospective values). NO post-await overwrite.
            // REPAIR (item 1): ARM the expected inbound m2.patch observation for
            // the RELEASE BEFORE claimCycleOnce proceeds to the release send
            // (onClaimed is awaited before the release). owner is EXPLICITLY null
            // (ClaimOwner.Unset); claimRev is the genuine advanced rev.
            // REPAIR (item 2): an INVALID release arm is an EXPLICIT failure.
            if (!patchCorrelator.arm({ action: "release", cycle: cycleId, nodeId, convId, owner: null, claimRev: String(releaseExpectedRev) })) {
              throw new Error(`release correlator arm rejected (cycle ${cycleId}): no live ready Ben watch identity`);
            }
          },
          onReleased: async (partial) => {
            // B's VISIBLE verdict for the FIRST RELEASE: real arm + send +
            // result + visible timestamps; REQUIRED (awaited) before reclaim.
            // Fail-closed: timeout / no-visibility / rejection FAILS the cycle.
            setStage(attempt, "release-visible-wait");
            const relVerdict = await awaitBadgeVisibility(benPage, releaseVisSpec, {
              armAtMs: releaseVisArm.armAtMs, commandSentAt: partial.releaseCommandSentAt, timeoutMs: 15_000,
            });
            if (relVerdict.ok === true) {
              releaseVisibilitySamples.push(relVerdict.latencyMs);
              // REPAIR (item 2): persist the RELEASE VISIBLE instant AS IT
              // OCCURS (B's ACTUAL verdict ts) — NOT after the patch wait below.
              const relState = cycleActionState.get(cycleId) ?? {};
              relState.release = { ...(relState.release ?? {}), visibleAt: relVerdict.ts };
              cycleActionState.set(cycleId, relState);
            } else {
              releaseVisibilityFailures.push({
                cycle: cycleId, reason: sanitize(String(relVerdict.reason ?? "not-visible")),
              });
              throw new Error(`release badge not verified VISIBLE (cycle ${cycleId}): ${relVerdict.reason}`);
            }
            // REPAIR (round-19 review #3): CAPTURE the RELEASE inbound-patch
            // match (bounded wait) BEFORE the next cycle re-arms. Keyed by the
            // EXACT cycle — a prior/late action's match is NEVER reused.
            setStage(attempt, "release-patch-wait");
            const relMatch = await patchCorrelator.waitForMatch("release", cycleId, 5000);
            // REPAIR (round-19 review): persist the bounded FIRST-RELEASE
            // ACTION FACTS — the RELEASED rev (NOT the PRE-release claimedRev);
            // B's ACTUAL visible-verdict ts + latency (NOT a derived value);
            // host fields stay on the host clock. owner is EXPLICITLY null.
            claimActionFacts.push({
              cycle: cycleId, action: "release", nodeId, convId,
              rev: String(partial.releasedRev), owner: null,
              hostClock: "host-event",
              hostSendAtMs: partial.releaseCommandSentAt, hostResultAtMs: partial.releaseResultAt,
              sendToResultMs: partial.releaseResultAt - partial.releaseCommandSentAt,
              matchedReceiptAtMs: relMatch === null ? null : relMatch.receivedAt,
              matchedClock: relMatch === null ? null : relMatch.clock,
              sendToMatchingPatchMs: relMatch === null ? null : relMatch.receivedAt - partial.releaseCommandSentAt,
              domClock: "page-dom",
              domVisibleTsMs: relVerdict.ts, sendToVisibleMs: relVerdict.latencyMs,
            });
            // REPAIR (item 2): per-cycle ACTION STATE is persisted AS IT OCCURS
            // (see onSend/onResult + the visibleAt record above); the matched
            // receipt is read via getMatch AT THE CUTOFF. NO post-await overwrite.
          },
        });
        cycles += 1;
        if (!cycle.dbEffectsOk) {
          // REPAIR (round-19 review #2): a DB-effects MISMATCH is a FAILED cycle
          // (truthful result) — NEVER an assumed success.
          cycleOk = false;
          dbEffectsOk = false;
          dbEffectsDetail = `cycle ${cycleId}: attributed DB effects mismatch ` +
            `(audit=${cycle.auditLines} journal=${cycle.journalLines} receipts=${cycle.receiptLines})`;
          claimFailedAttempts.push({
            cycle: cycleId, atMs: Date.now(), kind: "db-effects-mismatch",
            detail: sanitize(dbEffectsDetail),
          });
        }
      } catch (err) {
        // REPAIR (round-19 review #2): a THROWN/CAUGHT error is a FAILED cycle
        // (truthful result). The result is returned EXPLICITLY (not swallowed
        // into a fulfilled promise) so settlement records "failed".
        cycleOk = false;
        dbEffectsOk = false;
        dbEffectsDetail = `cycle ${cycleId} failed: ${shortErr(err)}`;
        claimFailedAttempts.push({
          cycle: cycleId, atMs: Date.now(), kind: "cycle-error",
          detail: sanitize(dbEffectsDetail),
        });
      }
      // REPAIR (round-19 review #2): return an EXPLICIT TRUTHFUL result. The
      // promise ALWAYS fulfills with {ok} — a thrown/caught/db-mismatch cycle
      // carries ok:false, so settlement NEVER records an assumed "success".
      return { ok: cycleOk };
    })();
    inFlightClaims.add(cyclePromise);
    cyclePromise.then(
      // REPAIR (round-19 review #2): the eventual outcome is the TRUTHFUL
      // result — "failed" on thrown / caught / db mismatch (NEVER an assumed
      // "success"); atMs is the ACTUAL settlement time.
      (result) => {
        const outcome = (result !== null && result !== undefined && result.ok === true) ? "success" : "failed";
        recordFinal(attempt, outcome, Date.now());
        claimFinalStages.push(finalRecord(attempt));
        inFlightClaims.delete(cyclePromise);
      },
      () => {
        recordFinal(attempt, "failed", Date.now());
        claimFinalStages.push(finalRecord(attempt));
        inFlightClaims.delete(cyclePromise);
      },
    ); // both outcomes settle the tracking entry; no unhandled rejection
  };

  // Stalled reader at ~30% of the hold; healthy load stays up, disconnect proven.
  const stalled = { disconnectedObserved: false, disconnectMs: null, stalledDisconnectsDelta: 0,
    healthyBudgetsHeld: false, detail: "not injected" };
  const stalledTimer = setTimeout(async () => {
    const reader = new StalledReader();
    const stallStart = Date.now();
    try {
      await reader.connect(server);
      const metricsBefore = await fetchMetricsSafe();
      const obs = await reader.observeDisconnect(C.LOAD.stallDisconnectBudgetMs);
      stalled.disconnectedObserved = obs.disconnectedObserved;
      stalled.disconnectMs = obs.disconnectMs;
      await sleep(2000);
      const metricsAfter = await fetchMetricsSafe();
      stalled.stalledDisconnectsDelta =
        (metricsAfter.stalledDisconnects ?? 0) - (metricsBefore.stalledDisconnects ?? 0);
      const nearby = subscribeSamples.filter((s) =>
        s.t >= stallStart - 15000 && s.t <= stallStart + (obs.disconnectMs ?? 0) + 30000);
      const window = nearby.length > 0 ? nearby : subscribeSamples.slice(-2);
      stalled.healthyBudgetsHeld = window.length > 0 &&
        window.every((s) => Number.isFinite(s.ms) && s.ms <= C.BUDGETS.subscribeP95Ms);
      stalled.detail = `observed=${stalled.disconnectedObserved} ms=${stalled.disconnectMs} ` +
        `counterDelta=${stalled.stalledDisconnectsDelta} healthySamples=${window.length}`;
    } catch (err) {
      stalled.detail = `injection failed: ${shortErr(err)}`;
    } finally {
      await reader.stop();
    }
  }, Math.floor(holdMs * 0.3));

  // Retained-bytes probing THROUGHOUT (both browsers). EVERY probe result is
  // recorded — nulls are NEVER silently dropped (invalidity is counted and
  // gated EXPLICITLY), and a THROWN probe is RECORDED (never swallowed).
  const retainedSamples = [];
  const retainedInFlight = new Set();
  let retainedProbeErrors = 0;
  let retainedProbeErrorDetail = "";
  let retainedOverlapAttempts = 0;
  const retainedTick = () => {
    if (retainedInFlight.size > 0) retainedOverlapAttempts += 1;
    let probePromise;
    probePromise = (async () => {
      try {
        const a = await retainedBytesProbe(anaPage);
        const b = await retainedBytesProbe(benPage);
        retainedSamples.push({ t: Date.now(), ana: a, ben: b });
      } catch (err) {
        retainedProbeErrors += 1;
        retainedProbeErrorDetail = shortErr(err, 160);
      } finally {
        retainedInFlight.delete(probePromise);
      }
    })();
    retainedInFlight.add(probePromise);
  };

  // CONTINUOUS RAF + real zoom/pan motion throughout the hold (both browsers
  // stay active; movement is DEMONSTRATED, not assumed).
  const rafSampler = new RafMotionSampler(anaPage);
  await rafSampler.start();

  // DB contention + claim-lock sampling (real samples required, not best-effort).
  const contentionPromise = sampleDbContention(pg, { durationMs: Math.min(30000, holdMs / 4) });
  const claimLockPromise = sleep(30000).then(() =>
    sampleClaimLocks(pg, { durationMs: Math.min(60000, holdMs / 2) }));

  // Healthy closed-socket watch + full overlap for the whole hold.
  const healthyWatch = setInterval(() => {
    for (const s of [...rawSockets, warmSocket, claimSocket]) s.checkClosed();
  }, 5000);

  // MEASUREMENT TICKS are scheduled STRICTLY INSIDE the hold window: first
  // tick at HALF the interval, then every interval while the tick start is
  // strictly before the half-open hold end. Plain setInterval fires its LAST
  // tick EXACTLY at the hold end for intervals that divide the hold evenly
  // (15s/10s over 600s) — a timing boundary artifact where observations
  // start at the END instead of INSIDE. Holds and cadences are UNCHANGED;
  // every started observation is retained and invalid/overrun fails closed.
  // REPAIR (round-19 review #1): routingStart is fetched FIRST — BEFORE paced
  // ingest starts and BEFORE the tickers — so NO I/O sits between the hold
  // window scheduling and the half-open tickers. (C's /dark-forest/m2-routing-
  // metrics; the class-path may be PENDING — consumed via the FIXED interface.
  // ADDITIVE: a NEW measurement; NO existing key touched. null when
  // unavailable.)
  const routingStart = await fetchRoutingMetricsSafe();
  // ONE explicit AWAITED readiness (psql session + ingest-ready marker) runs
  // BEFORE the paced start + half-open tickers, so the measurement window opens
  // on a TRULY READY ingest and ACTUAL pacing aligns with the tickers. start()
  // is IDEMPOTENT (guarded by #child) so startPaced's internal start() is a
  // no-op — NO duplicate psql. A readiness failure is RECORDED (never thrown
  // past the hold) so the `finally` stop still runs and NO child is lost. After
  // readiness, hold window + tickers + paced start are ALIGNED with NO further
  // I/O between them (the half-open window matches ACTUAL pacing).
  let ingestError = null;
  await ingest.start().catch((err) => { ingestError = err; });
  // Startup-failure protection: if readiness FAILED, do NOT start pacing — the
  // hold `try` re-throws IMMEDIATELY (guard below) so the UNCONDITIONAL
  // `finally { ingest.stop() }` runs and the psql child is stopped on EVERY
  // path (startup failure included). NO lost child, NO pacing on a dead session.
  const ingestPromise = ingestError === null
    ? ingest.startPaced(holdMs).catch((err) => { ingestError = err; })
    : Promise.resolve(null);
  const holdStartedAt = Date.now();
  const holdEndsAt = holdStartedAt + holdMs;
  const subscribeTicker = startHoldTicker(C.LOAD.subscribeSampleIntervalMs, holdEndsAt, subscribeTick);
  const claimTicker = startHoldTicker(C.LOAD.claimCycleIntervalMs, holdEndsAt, claimTick);
  const retainedTicker = startHoldTicker(C.LOAD.retainedSampleIntervalMs, holdEndsAt, retainedTick);

  // REPAIR (round-19 review #1): the cutoff capture is SYNCHRONOUS and runs
  // BEFORE ANY await (ingestPromise / ingest.stop / routingEnd). The captured
  // variables are declared OUTSIDE the try so they stay in scope after it; on
  // the error path they remain null (the hold did not complete) and the error
  // propagates. The `finally` ingest.stop is preserved UNCONDITIONALLY (error
  // path included) — NO LOST CHILDREN.
  let holdLoopEndedAt = null;
  let inFlightAtHoldEnd = null;
  let pendingAtCutoff = null;
  // The hold wait is INTERRUPTIBLE: the disk monitor is checked every 500ms so
  // headroom exhaustion aborts PROMPTLY (fail closed), never after the full
  // hold — AND an ingest failure/closure interrupts the hold just as promptly
  // (no fabricated continuation).
  try {
    // Startup-failure guard: an ingest readiness failure re-throws HERE (inside
    // the try) so the unconditional `finally { ingest.stop() }` ALWAYS runs —
    // the psql child is stopped even when startup itself failed.
    if (ingestError) throw new Error(`ingest startup failed: ${ingestError.message}`);
    await sleepChecked(diskMonitor, holdMs, "hold", () => {
      if (ingestError) throw new Error(`ingest failed during hold: ${ingestError.message}`);
      if (ingest.closed) throw new Error("ingest session closed during hold");
    });
    // SYNCHRONOUS half-open cutoff capture — BEFORE any await. Stop the samplers
    // (no NEW tick can launch), then capture the outstanding counts + promises +
    // action-stage copies + the actual cutoff NOW. A delayed capture (after an
    // await) would miss callbacks that settle in the meantime.
    holdLoopEndedAt = Date.now();
    subscribeTicker.stop();
    claimTicker.stop();
    retainedTicker.stop();
    clearInterval(healthyWatch);
    clearTimeout(stalledTimer);
    inFlightAtHoldEnd = {
      subscribe: subscribeInFlight.size,
      claim: inFlightClaims.size,
      retained: retainedInFlight.size,
    };
    // Snapshot the PENDING promises per family AT the cutoff (eventual-settlement
    // evidence incl pending stage per attempt), THEN the awaits are safe.
    pendingAtCutoff = {
      subscribe: [...subscribeInFlight],
      claim: [...inFlightClaims],
      retained: [...retainedInFlight],
      // REPAIR (item 2): SYNCHRONOUSLY copy the ACTION-STAGE of every PENDING
      // claim attempt at the cutoff — BEFORE any await. Decoupled from the live
      // attempt objects: later setStage / recordFinal / settlement NEVER overwrite.
      claimStages: copyPendingStages([...claimAttempts]),
      // REPAIR (item 2): SYNCHRONOUS bounded copy of the per-cycle ACTION STATE
      // for PENDING cycles ONLY (empty if none) — one {cycle,claim,release} per
      // pending cycle, each instant AS IT OCCURRED (sendAt/resultAt/visibleAt)
      // plus the ALREADY-MATCHED receipt via getMatch (NO retrospective values,
      // NO waiting for a late frame). null for anything unobserved. NO payloads.
      // Claim/release stay SEPARATE (their revisions/owners live in the
      // completed m.claim.actionFacts). A cycle still awaiting a result/patch
      // keeps its truthful stage in claimStages.
      actionFacts: [...claimAttempts]
        .filter((a) => a !== null && a !== undefined && a.outcome === null)
        .map((a) => {
          const st = cycleActionState.get(a.cycle) ?? {};
          const claimMatch = patchCorrelator.getMatch("claim", a.cycle);
          const releaseMatch = patchCorrelator.getMatch("release", a.cycle);
          return {
            cycle: a.cycle,
            claim: {
              sendAt: st.claim?.sendAt ?? null,
              resultAt: st.claim?.resultAt ?? null,
              patchAt: claimMatch !== null ? claimMatch.receivedAt : null,
              visibleAt: st.claim?.visibleAt ?? null,
            },
            release: {
              sendAt: st.release?.sendAt ?? null,
              resultAt: st.release?.resultAt ?? null,
              patchAt: releaseMatch !== null ? releaseMatch.receivedAt : null,
              visibleAt: st.release?.visibleAt ?? null,
            },
          };
        }),
    };
    // NOW (and only now) the awaits are safe: drain ingest. The finally below
    // stops the persistent psql session UNCONDITIONALLY (error path included).
    await ingestPromise; // resolves only after the last in-flight batch is ACKed
    if (ingestError) throw ingestError;
  } finally {
    await ingest.stop().catch(() => {}); // no lost psql child on any path
  }
  // Routing END snapshot (an await) — AFTER the synchronous cutoff capture.
  const routingEnd = await fetchRoutingMetricsSafe();
  // EVENTUAL SETTLEMENT: settle every callback pending at the cutoff; record
  // the ACTUAL outcome (NO fake "settled" flag).
  const settleResults = await Promise.allSettled([
    ...pendingAtCutoff.subscribe, ...pendingAtCutoff.claim, ...pendingAtCutoff.retained,
  ]);
  const subscribeOverruns = subscribeSamples.filter((s) => s.t > holdLoopEndedAt).length;
  const raf = await rafSampler.stop();
  const contention = await contentionPromise.catch(() => null);
  const claimLocks = await claimLockPromise.catch(() => null);

  // ---- post-hold: exact SQL deltas + live counts + strict ACK audit --------
  const ingestStats = ingest.stats();
  // REPAIR (round-19 review item 2): the persistent psql session is stopped
  // EXACTLY ONCE — UNCONDITIONALLY in the `finally` above (error path included).
  // The former SECOND `await ingest.stop()` here was REDUNDANT (stop() is
  // idempotent) and is removed; NO lost child on any path.
  const headEnd = await pg.head(C.FOREST);
  const journalInRange = await pg.count(
    `SELECT count(*) FROM journal WHERE forest_id = '${C.FOREST}' AND commit_head IS NOT NULL
     AND commit_head > ${headBeforeIngest} AND commit_head <= ${headEnd}`);
  const activityJournal = await pg.count(
    `SELECT count(*) FROM journal WHERE forest_id = '${C.FOREST}' AND op = 'activity'
     AND commit_head IS NOT NULL AND commit_head > ${headBeforeIngest} AND commit_head <= ${headEnd}`);
  const loadEventsAfter = await pg.count(
    `SELECT count(*) FROM node_events WHERE data = '{"synthetic":"load"}'`);
  // INDEPENDENT post-hold projection-activity equivalence: the expected
  // latest_activity of every node in the touched dense families is recomputed
  // from the SOURCE tables only (nodes + node_events) and compared with
  // node_flat — ANY mismatch fails the ingest-activity-exact gate (never the
  // ingest loop's own bookkeeping). Bounded summary `mismatch|checked|sample`;
  // the checked-row count must EQUAL the exact expected coverage (no vacuous
  // pass on missing rows).
  const activitySummary = (await pg.sql(
    postHoldActivityCheckSql({ batches: Math.max(1, ingestStats.batches) })))
    .split("\n").filter(Boolean)[0] ?? "";
  const [amStr, acStr] = activitySummary.split("|");
  const activityMismatch = toIntOrNull(amStr);
  const activityCheckedRows = toIntOrNull(acStr);
  const touchedFamilies = Math.min(Math.max(1, ingestStats.batches), C.FIXTURE.denseRoots);

  // Bounded settle, then the final metrics fetch (strict ACK-byte audit
  // anchored at the PRE-CLOCK baseline).
  await sleep(C.LOAD.metricsSettleMs);
  const endMetrics = await fetchMetricsSafe();
  metrics.stop();
  const metricsDeltas = metrics.deltas();
  const resources = sampler.summary();
  sampler.stop();

  const allSockets = [...rawSockets, warmSocket, claimSocket];
  const observerOverflow = allSockets.some((s) => s.observerHealth().overflow);
  const observerErrors = allSockets.reduce((a, s) => a + s.observerHealth().errors, 0);
  const setupLost = allSockets.some((s) => s.measurements.setupLost);
  const anomalies = {
    reset: allSockets.reduce((a, s) => a + s.measurements.anomalies.reset, 0),
    resetReasons: allSockets.flatMap((s) => s.measurements.anomalies.resetReasons),
    staleGeneration: allSockets.reduce((a, s) => a + s.measurements.anomalies.staleGeneration, 0),
    seqGap: allSockets.reduce((a, s) => a + s.measurements.anomalies.seqGap, 0),
    duplicate: allSockets.reduce((a, s) => a + s.measurements.anomalies.duplicate, 0),
    patchGap: allSockets.reduce((a, s) => a + s.measurements.anomalies.patchGap, 0),
    badTotal: allSockets.reduce((a, s) => a + s.measurements.anomalies.badTotal, 0),
    anchorLost: allSockets.reduce((a, s) => a + s.measurements.anomalies.anchorLost, 0),
    closedUnexpectedly: allSockets.reduce((a, s) => a + s.measurements.anomalies.closedUnexpectedly, 0),
    malformed: allSockets.reduce((a, s) => a + s.measurements.anomalies.malformed, 0),
  };
  const finalAckSum = allSockets.reduce((a, s) => a + s.measurements.ackBytes, 0);
  const harnessAckDelta = finalAckSum - ackBaseline; // only during the clock+settle
  const acksCurrentTotal = allSockets.reduce((a, s) => a + s.measurements.acksCurrent, 0);
  const supersededAckTotal = allSockets.reduce((a, s) => a + s.measurements.acksSuperseded, 0);

  const renderer = await rendererInfo(anaPage).catch(() => ({ renderer: "unknown", webgl2: false }));
  const rtt = await loopbackRttMs(server);

  // Normal socket/browser closes are AWAITED and their failures RECORDED —
  // never silently ignored, never repeated (teardown-clean gate).
  const closeFailures = [];
  const tryClose = async (label, fn) => {
    try { await fn(); } catch (err) {
      closeFailures.push(`${label}: ${shortErr(err, 160)}`);
    }
  };
  // RAW socket shutdown FIRST: the raw ScaleSockets' closes are EXPECTED
  // (intentional) and are NOT browser telemetry — the browser WS anomaly gates
  // below fire AFTER this, at each context's OWN close boundary.
  for (const s of allSockets) await tryClose("socket", () => s.stop());

  // CLOSE-ANOMALY GATE AT EACH ACTUAL BOUNDARY (per-boundary, NOT both
  // beforehand): Ana's gate fires IMMEDIATELY BEFORE anaContext.close(), Ben's
  // IMMEDIATELY BEFORE benContext.close(). Exactly one socket per context, no
  // errors / reopens / reconnects / additional page navigation / early closes.
  // A failing gate PERSISTS the sanitized telemetry evidence (bounded numeric
  // ONLY — no URL / payload / token / error string) BEFORE throwing, so the
  // failure stays diagnosable from the run's OWN artifacts.
  const persistBoundaryTelemetry = (boundary, anomalyList, m2End) => {
    try {
      sqlEvidence[`browserWsTelemetry-${name}-${boundary}`] = {
        phase: name, boundary,
        anomalies: anomalyList.map((a) => sanitize(String(a))),
        ana: anaTel.snapshot(), ben: benTel.snapshot(),
        m2AppliedEnd: m2End ?? null,
      };
      writeSqlEvidence(runDir, sqlEvidence); // best-effort durable evidence
    } catch { /* evidence best effort — the throw below IS the gate */ }
  };

  // ---- Ana boundary (immediately before anaContext.close()) ----
  const anaBoundaryAnomalies = anaTel.anomalies("boundary-ana");
  const anaM2End = { ...anaTel.m2Applied }; // m2.applied END anchor (start/end only — NO equality claim)
  if (anaBoundaryAnomalies.length > 0) {
    persistBoundaryTelemetry("ana", anaBoundaryAnomalies, anaM2End);
    throw new Error(`phase ${name}: ana ${sanitize(anaBoundaryAnomalies.join("; "))}`);
  }
  anaTel.startTeardown(); // INTENTIONAL final close boundary for ana (context.close here)
  await tryClose("anaContext", () => anaContext.close());

  // ---- Ben boundary (immediately before benContext.close()) ----
  const benBoundaryAnomalies = benTel.anomalies("boundary-ben");
  const benM2End = { ...benTel.m2Applied }; // m2.applied END anchor (start/end only — NO equality claim)
  if (benBoundaryAnomalies.length > 0) {
    persistBoundaryTelemetry("ben", benBoundaryAnomalies, benM2End);
    throw new Error(`phase ${name}: ben ${sanitize(benBoundaryAnomalies.join("; "))}`);
  }
  benTel.startTeardown(); // INTENTIONAL final close boundary for ben (context.close here)
  await tryClose("benContext", () => benContext.close());

  await tryClose("browser", () => browser?.close());
  browser = null;

  // ---- measurements ----------------------------------------------------------
  m.teardown = { closeFailures }; // normal socket/browser close failures: RECORDED, gated
  // Passive browser WS telemetry evidence (bounded numeric only — no URL /
  // payload / token / error string). The m2.applied start (preclock) vs end
  // (captured at each context's OWN close boundary) comparison is a browser-only
  // DIAGNOSTIC recorded with NO equality claim across sampling skew; the raw
  // server-side ACK byte gates are UNCHANGED and remain the authoritative audit.
  m.browserWs = {
    ana: { ...anaTel.snapshot(), m2AppliedAtPreclock: anaM2Start },
    ben: { ...benTel.snapshot(), m2AppliedAtPreclock: benM2Start },
    m2AppliedDelta: {
      ana: { count: anaM2End.count - anaM2Start.count, bytes: anaM2End.bytes - anaM2Start.bytes },
      ben: { count: benM2End.count - benM2Start.count, bytes: benM2End.bytes - benM2Start.bytes },
    },
  };
  const telemetry = {
    ingestMs: ingestStats.lastBatchAt > 0 ? ingestStats.lastBatchAt - ingestStats.startedAt : 0,
    metricsMs: metrics.telemetry().lastAt && metrics.telemetry().firstAt
      ? metrics.telemetry().lastAt - metrics.telemetry().firstAt : 0,
    resourceMs: sampler.telemetry().lastAt && sampler.telemetry().firstAt
      ? sampler.telemetry().lastAt - sampler.telemetry().firstAt : 0,
    clockStart, clockEnd: Date.now(),
  };
  m.telemetry = telemetry;
  m.seed = {
    nodesActual: seedValidation.nodesActual,
    conversationsActual: seedValidation.conversationsActual,
    eventsActual: seedValidation.eventsActual,
    projectionRowsActual: seedValidation.projectionRowsActual,
    sourceRowsActual: seedValidation.sourceRowsActual,
    projectionValidated: seedValidation.projectionValidated,
    // HARD validation evidence: counts alone can pass a BAD projection —
    // sqlValidationOk AND every independent spot check are gated explicitly.
    sqlValidationOk: seedValidation.sqlValidationOk,
    spotChecks: seedValidation.spotChecks,
    // Independent true-DFS + grants/V5-visibility validation evidence (each
    // entry: { id, mismatches, sample }); the gate requires ALL of them zero.
    trueDfs: seedValidation.trueDfs,
    // Independent event counts: TOTAL scale-id events (seed + paced load),
    // the exact 1M seed-payload count and the load additions (the run-level
    // event-growth-exact gate compares against MEASURED ingest events).
    eventsSeedActual: seedValidation.eventsSeedActual,
    eventsLoadActual: seedValidation.eventsLoadActual,
    eventsUnexpectedData: seedValidation.eventsUnexpectedData,
  };
  m.windowChecks = windowChecks;
  // M7/F5 GENUINE view-state evidence (ADDITIVE — recorded, never gated;
  // no existing gate/budget/assertion reads or changes it): the REAL
  // control state + REAL layout facts proving anaPage held GRAPH mode and
  // benPage held LIST mode (F5: the full-height List replaces the graph).
  m.listView = listViewEvidence;
  // NO filtering of invalid/timeout subscribe samples: EVERY observation is
  // retained (comparable), and invalidity is gated EXPLICITLY (fail closed).
  const subValid = subscribeSamples.filter((s) => Number.isFinite(s.ms) && s.ms >= 0);
  m.subscribe = {
    samplesMs: subValid.map((s) => s.ms),
    samples: subscribeSamples,
    totalSamples: subscribeSamples.length,
    invalidSamples: subscribeSamples.length - subValid.length,
    // Overrun evidence: callbacks that landed AFTER the hold loop ended are
    // RECORDED (never laundered); ATTEMPTED overlaps (a tick firing while a
    // previous re-watch was still in flight) are RECORDED too; the gate
    // requires ZERO overruns, ZERO in-flight callbacks and ZERO overlap
    // attempts at the hold end.
    overruns: subscribeOverruns,
    overlapAttempts: subscribeOverlapAttempts,
    inFlightAtHoldEnd: inFlightAtHoldEnd.subscribe,
    // Bounded per-sample phase attribution (passive, DIAGNOSTIC): arrival
    // offsets (opened/geometry/detail/ready) from the watch SEND time on ONE
    // client clock; per-sample values live in `samples[].phaseMs`. The summary
    // counts how many VALID samples observed each phase. ADDITIVE — gates read
    // `samplesMs` ONLY (unchanged).
    phaseAttribution: {
      validSamples: subValid.length,
      observed: {
        opened: subValid.filter((s) => Number.isFinite(s.phaseMs?.opened)).length,
        geometry: subValid.filter((s) => Number.isFinite(s.phaseMs?.geometry)).length,
        detail: subValid.filter((s) => Number.isFinite(s.phaseMs?.detail)).length,
        ready: subValid.filter((s) => Number.isFinite(s.phaseMs?.ready)).length,
      },
    },
  };
  const badgeInvalid = badgeSamples.filter((v) => !Number.isFinite(v) || v < 0).length;
  m.claim = {
    badgeMs: badgeSamples, badgeInvalidSamples: badgeInvalid,
    invalidSamples: badgeInvalid, // explicit gate field (ZERO required)
    cycles, dbEffectsOk, dbEffectsDetail,
    // EVERY failed attempt's sanitized metadata (not just the last cycle).
    failedAttempts: claimFailedAttempts,
    failedAttemptsCount: claimFailedAttempts.length,
    // REPAIR (round-19 review #3): bounded per-cycle ACTION FACTS (claim +
    // first release): host send/result + matched host receipt + send→result /
    // send→matching-patch offsets (HOST clock); page-DOM visible ts +
    // conservative send→visible (PAGE clock). SEPARATE clock labels — never
    // pooled. Commit is NOT observable; NO result-before-match invariant.
    actionFacts: claimActionFacts,
    // EXACT actor identity from the OBSERVED welcome frame (the PROOF — the
    // intended===observed match was enforced fail-closed at connect). Stable
    // separate session for the dedicated claim socket (never shared with the
    // warm/raw reader sockets).
    claimActorObserved: claimActorObserved,
    claimSessionSubId: claimSocket.subId,
    // Cycles still running when the hold loop ended (overrun evidence);
    // ATTEMPTED overlaps recorded (never silently lost).
    overlapAttempts: claimOverlapAttempts,
    inFlightAtHoldEnd: inFlightAtHoldEnd.claim,
    // Cadence: SCHEDULED vs ACTUAL start per cycle (driftMs = actual -
    // scheduled). inFlightAtHoldEnd.claim above is the PENDING-at-cutoff count;
    // the post-hold allSettled is the EVENTUAL SETTLEMENT of those cycles.
    cycleTiming: claimCycleTiming,
    // B's VISIBLE claim-badge latency (SEND commandSentAt -> visible), a SEPARATE
    // distribution from badgeMs (never pooled). Failures are retained (never
    // dropped) and fail the cycle; the gate requires ZERO failures + p95 <=
    // budget over valid samples. timeoutMs is capped at B's 15000 ceiling.
    visibilityMs: claimVisibilitySamples,
    visibilityFailures: claimVisibilityFailures,
    visibilityTimeoutMs: 15_000,
    // B's VISIBLE FIRST-RELEASE latency — a SEPARATE distribution (never pooled
    // with claim visibility or badgeMs). Required (awaited) before reclaim;
    // gated by release-visibility-p95 (p95 <= 250, ZERO failures, <=15000).
    releaseVisibilityMs: releaseVisibilitySamples,
    releaseVisibilityFailures: releaseVisibilityFailures,
    // REPAIR (round-19 review #3): PASSIVE inbound m2.patch correlation (BEN's
    // browser WS), PER CYCLE. Bounded snapshot: total matches + unrelatedFrames
    // + a per-cycle list (capped at MAX_CORRELATION_CYCLES) where each cycle
    // carries the CLAIM and FIRST-RELEASE bounded matched records (host
    // receivedAt + the patch's actual through/base/next/generation + a safe sub
    // identity + the matched op identity + via claim/upsert) OR an explicit
    // per-action miss reason. The host-event receivedAt is NEVER substituted
    // for the page-DOM visible ts (the distributions above) — the two clocks
    // stay DISTINCT and are never pooled. A missing match for an action is an
    // EXPLICIT per-cycle miss reason (never a silent pass). No raw frames/URLs/
    // errors/headers/secrets are saved.
    patchCorrelation: patchCorrelator.snapshot(),
    // Conservative SEND-to-visible bound: commandSentAt (client SEND) -> badge
    // change visible in the other browser. The actual in-browser COMMIT START
    // is unavailable, so this is an UPPER bound on commit->visible — never a
    // commit-time measurement. Budgets are NOT lowered.
    timerBound: "send-to-visible (conservative upper bound; commit start unavailable in-browser)",
    // Bounded per-cycle passive attribution (DIAGNOSTIC — badgeMs stays the
    // GATED series, UNCHANGED): send→result (claim RESULT frame, HOST-event
    // clock) AND send→visible (HOST send -> other-browser page-DOM visible — a
    // CROSS-clock conservative bound, NOT one clock). The commit clock is NOT
    // claimed; the other-browser inbound-patch→DOM-visible sub-segment is
    // conservatively bounded by send→visible (not separately timed in this slot).
    attribution: {
      cycles: claimAttributionSamples.length,
      samples: claimAttributionSamples,
      clockDomain: "host-event send/result/receipt vs page-dom visible — CROSS-clock conservative bound; commit NOT claimed",
    },
  };
  // Bounded attribution metadata (passive, ADDITIVE diagnostics — no new gate):
  // EXPLICIT clock domain + in-flight cutoff/settlement + actual hold window.
  m.attribution = {
    clockDomain: {
      subscribePhases: "host-event clock (watch send + frame arrivals) — offsets comparable",
      claim: "host-event send/result/receipt vs page-dom visible — CROSS-clock conservative bound; commit NOT claimed",
      serverCommit: "NONCOMPARABLE, NOT claimed (commit start unobservable in-browser)",
    },
    // ACTUAL hold-window timestamps; holdMs is the SCHEDULED duration (no
    // fabricated scheduled-start epoch — the actual window is what is measured).
    holdWindow: { clockStart, holdStartedAt, holdEndsAt, holdLoopEndedAt, holdMs },
    inFlightCutoffAndSettlement: {
      atHoldEnd: inFlightAtHoldEnd,
      // Pending stage per family AT the cutoff (captured with NO await before).
      pendingAtCutoff: {
        subscribe: pendingAtCutoff.subscribe.length,
        claim: pendingAtCutoff.claim.length,
        retained: pendingAtCutoff.retained.length,
        // REPAIR (item 2): the per-attempt ACTION-STAGE snapshot captured
        // SYNCHRONOUSLY at the cutoff (never overwritten by later mutation).
        claimStages: pendingAtCutoff.claimStages,
        // REPAIR (round-19 review): bounded per-cycle action-fact copy for
        // PENDING cycles only (known send/result/patch/visible; null unknown).
        actionFacts: pendingAtCutoff.actionFacts,
      },
      // REPAIR (item 2): the EVENTUAL success/failed stage per claim attempt,
      // tracked SEPARATELY from the cutoff snapshot (bounded by cycle count).
      claimFinalStages,
      // ACTUAL eventual settlement (NO fake flag): the post-cutoff allSettled
      // outcome. Scheduled/actual STARTS per claim cycle are in m.claim.cycleTiming.
      settled: {
        total: settleResults.length,
        fulfilled: settleResults.filter((r) => r.status === "fulfilled").length,
        rejected: settleResults.filter((r) => r.status === "rejected").length,
      },
    },
  };
  // Routing-metrics instrumentation (C's /dark-forest/m2-routing-metrics; the
  // class-path may be PENDING — consumed via the FIXED interface). ADDITIVE: a
  // NEW measurements key; NO existing key changed. Deltas per hold + guards for
  // missing/invalid/regressing/inconsistent counters. windowReadsAvoided ==
  // routingSkips counts LOGICAL suppressed refresh calls (NOT physical DB
  // savings — singleflight). NO hardware promises.
  // REPAIR (round-19 review #1): routingStart/routingEnd are the VALIDATED
  // snapshots from fetchRoutingMetricsSafe (EXACTLY the ten safe own numeric
  // counters, or null) — an extra-keyed / malformed body was already rejected
  // to null at fetch, so NO raw invalid field is persisted here. The gate
  // re-validates independently; the REPORT/delta/invariants parse these.
  const routingStartParsed = parseRoutingMetrics(routingStart);
  const routingEndParsed = parseRoutingMetrics(routingEnd);
  const routingDeltaResult = routingDelta(routingStartParsed, routingEndParsed);
  const routingInvStart = routingInvariants(routingStartParsed);
  const routingInvEnd = routingInvariants(routingEndParsed);
  m.routing = {
    available: routingStart !== null && routingEnd !== null,
    start: routingStart, // validated ten-counter snapshot (or null)
    end: routingEnd, // validated ten-counter snapshot (or null)
    delta: routingDeltaResult?.delta ?? null,
    regression: routingDeltaResult?.regression ?? [],
    invariants: { start: routingInvStart, end: routingInvEnd, ok: routingInvStart.ok && routingInvEnd.ok },
    report: routingReport(routingDeltaResult?.delta ?? null),
    note: "windowReadsAvoided == routingSkips is LOGICAL suppressed refresh calls, NOT physical DB savings (singleflight); no hardware promises",
  };
  m.geometryTotalBytes = allSockets.flatMap((s) => s.measurements.geometryTotalBytes);
  m.windowTotalBytes = allSockets.flatMap((s) => s.measurements.windowTotalBytes);
  m.geometryBandMissing = allSockets.reduce((a, s) => a + s.measurements.geometryBandMissing, 0);
  m.outstanding = {
    serverPeakQueuedBytes: metricsDeltas?.peakQueuedBytesObserved ?? null,
    metricsSamples: metricsDeltas?.samples ?? 0,
    invalidSamples: metricsDeltas?.invalidSamples ?? metrics.invalidSamples,
  };
  // Retained bytes: invalid probes (null/negative/non-finite) are COUNTED,
  // never laundered to 0; max is computed over REAL observations only.
  const retValid = retainedSamples
    .map((r) => [r.ana, r.ben])
    .filter((pair) => pair.every((v) => Number.isFinite(v) && v >= 0));
  m.retained = {
    browserMaxRetainedBytes: retValid.length
      ? Math.max(...retValid.map(([a, b]) => Math.max(a, b))) : null,
    samples: retainedSamples.length,
    invalidSamples: retainedSamples.length - retValid.length,
    // THROWN probes are RECORDED (never silently swallowed); probes still in
    // flight at the hold end are overrun evidence (gated ZERO).
    probeErrors: retainedProbeErrors,
    probeErrorDetail: retainedProbeErrorDetail || null,
    overlapAttempts: retainedOverlapAttempts,
    inFlightAtHoldEnd: inFlightAtHoldEnd.retained,
    series: retainedSamples,
  };
  m.metrics = {
    invalidSamples: metrics.invalidSamples,
    invalidReasons: metrics.invalidReasons,
    ackMismatch: metricsDeltas?.ackMismatch ?? null,
    // ACK classification: current-generation ACKs (must all match) vs late
    // legitimate superseded-generation ACKs (expected mismatches).
    acksCurrent: acksCurrentTotal,
    supersededAckTotal,
    resetStaleBase: metricsDeltas?.resetStaleBase ?? null,
    resetJournalGap: metricsDeltas?.resetJournalGap ?? null,
    resetAccessRevoked: metricsDeltas?.resetAccessRevoked ?? null,
    resetOversize: metricsDeltas?.resetOversize ?? null,
    activeConnectionsMin: metricsDeltas?.activeConnectionsMin ?? null,
    activeConnectionsMax: metricsDeltas?.activeConnectionsMax ?? null,
    activeConnectionsEnd: endMetrics.activeConnections ?? null,
    activeWindowSubsMin: metricsDeltas?.activeWindowSubsMin ?? null,
    activeWindowSubsEnd: endMetrics.activeWindowSubs ?? null,
    ackBytesDelta: metricsDeltas?.ackBytes ?? null,
    poolWaitCountDelta: metricsDeltas?.poolWaitCount ?? null,
    poolWaitMaxNanosDelta: metricsDeltas?.poolWaitMaxNanos ?? null,
    droppedGenerationsDelta: metricsDeltas?.droppedGenerations ?? null,
    supersededDroppedDelta: metricsDeltas?.supersededDropped ?? null,
    queueBytesTotalDelta: metricsDeltas?.queueBytesTotal ?? null,
    stalledDisconnectsDelta: metricsDeltas?.stalledDisconnects ?? null,
  };
  m.sockets = {
    otherRawConnected: rawSockets.length,
    setupLost, observerOverflow, observerErrors,
    anomalies,
    // Bounded sanitized patch-gap FACTS (first few PER socket, role-labelled):
    // observed base, expected base, next, through, prev through, generation,
    // reason — numeric/protocol fields ONLY, never payloads. Aggregated across
    // all load sockets; the per-socket cap keeps this small regardless of gap
    // volume. The anomaly COUNTER (above) still counts EVERY gap.
    patchGapFacts: allSockets.flatMap((s) =>
      (s.measurements.patchGapFacts ?? []).map((f) => ({ role: s.role, ...f }))),
    // PER-(role/sub/generation) patch-event breakdown (REPAIR): the aggregate
    // patchGap counter ALONE cannot be reconstructed per role/sub/gen, so each
    // socket's per-generation patch activity + gap reasons (base BEHIND vs
    // AHEAD, next-not-base+1, through-decrease) + FIRST/LAST counter summaries
    // are exposed HERE (role + subId labelled). EVERY generation with patch
    // activity is retained (bounded; overflow is a distinct fail-closed gate).
    // This MIRRORS the independent per-condition patchGap increments (no
    // laundering); the first-five facts above are UNCHANGED.
    patchGapByGeneration: allSockets.flatMap((s) =>
      Object.values(s.measurements.patchGapByGeneration ?? {}).map((g) => ({
        role: s.role, subId: s.subId, ...g,
      }))),
    patchGapOverflow: allSockets.reduce((a, s) => a + (s.measurements.patchGapOverflow ?? 0), 0),
    // Strict reconciliation (correction): the per-(role/subId/generation)
    // breakdown reason totals MUST equal the INDEPENDENT patchGap anomaly
    // counter (no laundering). breakdownSum == sum of totalPatchGap across every
    // socket's generations; patchGapSum == the independent counter. Holds when
    // overflow == 0; overflow (dropped generations) fails the gate.
    patchGapReconciliation: (() => {
      const breakdownSum = allSockets.reduce((a, s) =>
        a + Object.values(s.measurements.patchGapByGeneration ?? {})
          .reduce((b, g) => b + (g.totalPatchGap ?? 0), 0), 0);
      const patchGapSum = allSockets.reduce((a, s) => a + s.measurements.anomalies.patchGap, 0);
      const overflow = allSockets.reduce((a, s) => a + (s.measurements.patchGapOverflow ?? 0), 0);
      return { breakdownSum, patchGapSum, overflow, matches: breakdownSum === patchGapSum };
    })(),
    // Bounded per-socket CLOSE evidence (sanitized: timing / protocol close
    // code / idle span / counters ONLY — never a body) for the sockets that
    // closed UNEXPECTEDLY (NOT normal teardown closes), plus ONE first-failure
    // metrics snapshot. Socket IDENTITY (role / observedActor / subId) is
    // recorded so each closure is attributable per socket — the initial live
    // evidence recorded NO socket ids, so "all 16 were idle" remained a
    // HYPOTHESIS; this evidence is what confirms/refutes it next run.
    closures: allSockets.map((s) => s.closeEvidence()).filter((e) => e.unexpected === true),
    // Observed actor identity per load socket (distinct actor sessions; observed
    // from the welcome frame, never assumed). Bounded (<= 19), sanitized.
    observedActors: allSockets.map((s) => ({ role: s.role, observedActor: s.observedActor })),
    firstClosure: firstClosureEvidence,
    detail: `endMetrics connections=${endMetrics.activeConnections ?? "?"} subs=${endMetrics.activeWindowSubs ?? "?"}`,
  };
  m.stalled = stalled;
  m.ingest = {
    ...ingestStats,
    headBefore: headBeforeIngest, headEnd,
    headDelta: headEnd - headBeforeIngest,
    journalInRange,
    activityJournal,
    otherJournal: journalInRange - activityJournal,
    eventsSqlDelta: loadEventsAfter - loadEventsBefore,
    eventsSqlDeltaExpected: ingestStats.batches * C.LOAD.ingestBatchEvents,
    // Independent post-hold projection-activity equivalence (source-table
    // recomputation over the touched dense families; zero mismatches AND the
    // exact checked-row coverage required).
    activityProjectionChecked: true,
    activityProjectionFamilies: touchedFamilies,
    activityProjectionCheckedRows: activityCheckedRows,
    activityProjectionMismatch: activityMismatch,
    activityProjectionSample: activitySummary.includes("|")
      ? activitySummary.split("|").slice(2).join("|").split(",").filter(Boolean).slice(0, 3) : [],
  };
  m.ackByteAudit = {
    // Server delta anchored at the PRE-CLOCK baseline (setup ACKs excluded).
    serverDelta: Number.isFinite(endMetrics.ackBytes) ? endMetrics.ackBytes - preClockAckBytes : null,
    harnessSum: harnessAckDelta,
  };
  m.resources = resources;
  const rafIntervalStats = intervalStats(raf.intervals);
  m.raf = {
    intervals: raf.count, // count kept for gate compatibility
    intervalSamples: raf.intervals, // FULL comparable observations (no omissions)
    intervalP95Ms: rafIntervalStats.p95Ms,
    intervalMaxMs: rafIntervalStats.maxMs,
    intervalOmissions: raf.intervalOmissions ?? { nonPositive: null, overBound: null },
    // RAW completeness evidence (gated EXPLICITLY): the omission accounting
    // must AGREE with the complete raw sample series — nothing silently dropped.
    rawFrames: raf.rawFrames ?? null,
    rawInvalid: raf.rawInvalid ?? null,
    rawReadFailed: raf.rawReadFailed === true,
    omittedTotal: raf.omittedTotal ?? null,
    zoomGestures: raf.zoomGestures, panGestures: raf.panGestures,
    zoomMoved: raf.zoomMoved, panMoved: raf.panMoved,
    liveSamples: raf.liveSamples, readinessMisses: raf.readinessMisses,
    // Additive targeting/execution diagnostics — persist the proof in
    // measurements.json. ZERO budget/verdict change (gates read only the
    // criteria above; these fields are recorded, never gated here).
    wheelHovers: raf.wheelHovers, actionMisses: raf.actionMisses, missDiagnostics: raf.missDiagnostics,
    // M7/F5 additive diagnostic: gestures skipped because the progressive
    // canvas was NOT actually visible (graph mode required). Never a gate
    // criterion; movement credit is still fail-closed without it.
    canvasMisses: raf.canvasMisses,
    movementEvidence: raf.movementEvidence,
    renderer: renderer.renderer, webgl2: renderer.webgl2 === true,
    hardwareFrameBudgetVerified: raf.hardwareFrameBudgetVerified === true,
    note: raf.note,
    rttP50Ms: rtt?.p50 ?? null, rtt,
  };
  m.contention = {
    samples: contention?.samples ?? 0, waits: contention?.waits ?? null,
    claimLockSamples: claimLocks?.samples ?? 0, claimLocks,
  };

  console.log(`scale: phase ${sanitize(name)} held ~${Math.round((Date.now() - clockStart) / 1000)}s — ` +
    `sockets=${rawSockets.length}+2+2 subscribe p95=${C.p95(m.subscribe.samplesMs)} ` +
    `badge p95=${C.p95(m.claim.badgeMs)} ingest=${ingestStats.measuredRatePerSec}/s ` +
    `anomalies=${JSON.stringify(Object.fromEntries(Object.entries(anomalies).filter(([, v]) => v !== 0 && v.length !== 0)))}`);
  return phase;
}

async function fetchMetricsSafe() {
  try {
    const res = await fetch(`${server.origin}/dark-forest/m2-metrics`, { signal: AbortSignal.timeout(3000) });
    return res.status === 200 ? await res.json() : {};
  } catch {
    return {};
  }
}

// Routing-metrics fetch (C's FIXED synthetic loopback endpoint). REPAIR
// (round-19 review #1): validate the ORIGINAL body via sanitizeRoutingBody
// (strictRoutingSnapshot on the original) and return EXACTLY the ten safe own
// numeric counters, or null. An extra / missing / malformed / negative /
// non-integer key FAILS via null (NEVER stripped) — so an invalid payload (e.g.
// an injected secret key) can never reach the persisted evidence. NEVER throws;
// the validated counters are not secrets (no frames / URLs / errors / headers).
async function fetchRoutingMetricsSafe() {
  try {
    const res = await fetch(`${server.origin}/dark-forest/m2-routing-metrics`, { signal: AbortSignal.timeout(3000) });
    if (res.status !== 200) return null;
    const raw = await res.json();
    return sanitizeRoutingBody(raw); // exact ten safe own counters, or null
  } catch {
    return null;
  }
}

main().catch(async (err) => {
  // NO raw stacks / raw error strings in any console log or artifact: the
  // failure is logged through the sanitized short form ONLY.
  const failure = sanitizeProgressFailure(err, "main");
  if (err instanceof DeadlineExceededError) failure.kind = "DeadlineExceeded";
  console.error(`main.mjs: scale run FAILED (${failure.kind}): ${failure.summary}`);
  clearTimeout(watchdog);
  // Sanitized progress evidence on the CRASH path (stage durations, phase
  // results, sanitized numeric failure ONLY — never raw stderr/env/bodies).
  markStage("crash", "failed", failure);
  // REPAIR (item 1): capture the bounded CURRENT telemetry snapshot into the
  // crash evidence BEFORE teardown. The provider is installed after socket
  // telemetry attachment, so this works on PRECLOCK / midhold / raw teardown
  // error (a crash preceding attachment leaves the provider null — no telemetry
  // exists yet). Bounded: counters + m2.applied + patch correlation ONLY (no
  // raw frames / payloads / URLs / errors / headers). Each intentional close
  // boundary RETAINS its own checks (persistBoundaryTelemetry is unchanged).
  if (telemetrySnapshotProvider !== null) {
    try { sqlEvidence["crashTelemetrySnapshot"] = telemetrySnapshotProvider(); } catch { /* best effort */ }
  }
  const clean = await teardownBounded();
  if (!clean) console.error("main.mjs: crash-path teardown did NOT complete cleanly");
  // Fail closed: even a crash writes the evidence skeleton (missing gates fail).
  try {
    if (diskMonitor !== null) {
      writeMeasurements(runDir, {
        seed,
        phases: phaseResults,
        disk: diskMonitor.summary(), // honest partial evidence incl. disk state
        aborts: { abandonedWrites },
      });
    }
  } catch { /* evidence best effort */ }
  // CRASH-path DETAILED evidence: retain the ACTUAL validators' SQL, the
  // explain plans and the detailed window/seed mismatch summaries — NOT only
  // the progress.json failure string. sqlEvidence carries the window
  // validation results (incl. the badge-comparison problems and the DB
  // exact-state SQL) + the seed/preflight validation summaries; explains
  // carries the captured plans. Whatever was collected BEFORE the crash is
  // persisted (partial evidence is honest; nothing is laundered). This is what
  // makes a pre-clock bad-window-check or a repeat-phase crash diagnosable
  // from the run's OWN evidence rather than a bare error string.
  try { writeSqlEvidence(runDir, sqlEvidence); } catch { /* evidence best effort */ }
  try { writeExplains(runDir, explains); } catch { /* evidence best effort */ }
  // INCOMPLETE-RUN evidence: keep the COMPLETED phases' REAL per-phase gates
  // (evaluated as each phase finished) instead of an empty skeleton, plus the
  // crash gate for the phase that was RUNNING — and emit JUnit from the SAME
  // report. Fail closed: gatesOk stays false; nothing is laundered.
  const crashPhases = completedPhaseGates.slice();
  const crashGate = { id: "crash", ok: false, budget: "no crash", measured: failure.kind, detail: failure.summary };
  let crashRepeat;
  if (currentPhase === "base") {
    crashPhases.push({ phase: "base", ok: false, gates: [crashGate] });
    crashRepeat = { ok: false, gates: [] };
  } else if (currentPhase === "10x") {
    crashRepeat = { ok: false, gates: [crashGate] };
  } else {
    // No phase RUNNING (crash during setup, or between/after phases): file the
    // crash gate under the repeat slot as the UNIQUE failing gate; the COMPLETED
    // phases are preserved verbatim in crashPhases (never duplicated, never
    // laundered). gatesOk stays false regardless.
    crashRepeat = { ok: false, gates: [crashGate] };
  }
  const crashReport = {
    acceptance: profile.acceptance === true,
    gatesOk: false,
    acceptanceNote: profile.acceptance ? "full acceptance profile" : "NON-ACCEPTANCE",
    ok: false,
    phases: crashPhases,
    repeat: crashRepeat,
  };
  try { writeGates(runDir, crashReport); } catch { /* evidence best effort */ }
  try { writeJunit(runDir, crashReport); } catch { /* evidence best effort */ }
  process.exit(1);
});
