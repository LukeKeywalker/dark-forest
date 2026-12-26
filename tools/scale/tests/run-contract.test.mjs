/**
 * run-contract.test.mjs — PURE source pins for the run script and harness
 * error sinks (NO execution of any tool, NO stack touched).
 *
 * Pins the fixture-safety + deadline contract:
 *  1. the overall monotonic clock starts BEFORE every waiting/prerequisite
 *     step — specifically before the build-slot flock wait (up to 600 s) — so
 *     the TOTAL whole duration INCLUDING lock acquisition is bounded;
 *  2. fixture safety uses the SHARED source-only guard (tools/engine/
 *     pg-guard.sh) EXACTLY like e2e/run: ROOT + LIFECYCLE absolute before
 *     sourcing; refuse_prior_pg_tracking AFTER the lock and again IMMEDIATELY
 *     before launch; the lifecycle `status` verb is NEVER used as an
 *     exclusivity probe; record_owned_run scale arms the verified teardown
 *     ONLY after a successful start; PG_CID comes from the guard-verified
 *     PG_OWNED_ID (12/64-hex); the stop goes through stop_owned_run_once
 *     (trap + main flow + signals) — ONE verified attempt, never retried,
 *     failure forces nonzero. NO own replacement-prone duplicate stop helper
 *     exists in the run script;
 *  3. the node backstop is deadline + 60 s with -k 20 (widened margin: ~100 s
 *     remain for the single verified PG stop before the 1800 s hard kill);
 *  4. a preflight AFTER the build verifies BOTH hold durations + the post-hold
 *     reserve fit the remaining budget BEFORE startup (holds are never
 *     shortened); prerequisites are BOUNDED;
 *  5. the harness NEVER dumps raw error stacks/strings to console or evidence
 *     (every sink goes through the sanitized short form, including the shared
 *     PgHarness stderr-carrying failure markers), and progress phases carry
 *     MEASURED spans + numeric counts with the running entry persisted first.
 *
 * Agent A's lifecycle START now refuses ANY prior tracking
 * (require_no_prior_tracking) and verify_run_ownership/verify_scale_mount gate
 * readiness + stop — those pins live in server-contract.test.mjs. D's guard
 * signal contract (INT -> 130, TERM -> 143 via the EXIT trap's single verified
 * stop) is preserved here.
 */
import { describe, test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const RUN_SRC = readFileSync(path.join(HERE, "..", "run"), "utf8");
const MAIN_SRC = readFileSync(path.join(HERE, "..", "harness", "main.mjs"), "utf8");

describe("run script: deadline clock ordering", () => {
  test("START_EPOCH_S is assigned BEFORE the build-slot flock wait", () => {
    const clockIdx = RUN_SRC.indexOf("START_EPOCH_S=$(date +%s)");
    const flockIdx = RUN_SRC.indexOf("flock -x -w 600 9");
    assert.ok(clockIdx >= 0, "clock assignment missing");
    assert.ok(flockIdx >= 0, "flock wait missing");
    assert.ok(clockIdx < flockIdx,
      "the overall clock must start BEFORE the lock wait (total duration incl. lock is bounded)");
  });

  test("watchdog budget + cleanup reserve stay strictly under the 1800 s hard kill", () => {
    const watchdog = RUN_SRC.match(/RUN_WATCHDOG_S=(\d+)/);
    const reserve = RUN_SRC.match(/CLEANUP_RESERVE_S=(\d+)/);
    const hard = RUN_SRC.match(/HARD_KILL_S=(\d+)/);
    assert.ok(watchdog && reserve && hard);
    const w = Number(watchdog[1]), r = Number(reserve[1]), h = Number(hard[1]);
    assert.equal(h, 1800);
    assert.ok(w < 1650, "watchdog must fire strictly before the external kill window");
    assert.ok(w + r <= h, "watchdog + cleanup reserve must fit under the hard kill");
  });

  test("deadline re-check before launch fails closed when the total budget is consumed", () => {
    assert.match(RUN_SRC, /declare_deadline_remaining\(\)/);
    assert.match(RUN_SRC, /DEADLINE_REMAINING_S=\$\(declare_deadline_remaining\)/);
    assert.match(RUN_SRC, /if \[\[ \$DEADLINE_REMAINING_S -le 0 \]\]/);
    // The check must sit AFTER the lock and BEFORE the build.
    const lockIdx = RUN_SRC.indexOf("flock -x -w 600 9");
    const checkIdx = RUN_SRC.indexOf("DEADLINE_REMAINING_S=");
    const buildIdx = RUN_SRC.indexOf("sbt --batch");
    assert.ok(lockIdx >= 0 && checkIdx > lockIdx && buildIdx > checkIdx);
  });
});

describe("run script: shared pg-guard integration (same API as e2e/run)", () => {
  test("guard is sourced with ABSOLUTE ROOT + LIFECYCLE before the lock (source-only)", () => {
    const lifecycleIdx = RUN_SRC.indexOf('LIFECYCLE="$ROOT/tools/engine/pg-lifecycle.sh"');
    const sourceIdx = RUN_SRC.indexOf('source "$ROOT/tools/engine/pg-guard.sh"');
    const flockIdx = RUN_SRC.indexOf("flock -x -w 600 9");
    assert.ok(lifecycleIdx >= 0, "LIFECYCLE assignment missing");
    assert.ok(sourceIdx >= 0, "guard source missing");
    assert.ok(lifecycleIdx < sourceIdx, "LIFECYCLE must be set BEFORE sourcing (caller contract)");
    assert.ok(sourceIdx < flockIdx, "the guard must be sourced before the lock (side-effect-free API)");
    // ROOT is absolute by construction (cd + pwd at the top).
    assert.match(RUN_SRC, /ROOT="\$\(cd "\$\(dirname "\$\{BASH_SOURCE\[0\]\}"\)\/\.\.\/\.\." && pwd\)"/);
  });

  test("refuse_prior_pg_tracking runs AFTER the lock AND again immediately before launch", () => {
    const calls = RUN_SRC.match(/refuse_prior_pg_tracking \|\| die/g) ?? [];
    assert.equal(calls.length, 2, "exactly two guard preflight calls (after lock, before launch)");
    const flockIdx = RUN_SRC.indexOf("flock -x -w 600 9");
    const firstIdx = RUN_SRC.indexOf("refuse_prior_pg_tracking || die");
    const secondIdx = RUN_SRC.indexOf("refuse_prior_pg_tracking || die", firstIdx + 1);
    const startIdx = RUN_SRC.indexOf('"$LIFECYCLE" start --profile scale');
    assert.ok(flockIdx < firstIdx, "first preflight must be AFTER the lock");
    assert.ok(firstIdx < secondIdx && secondIdx < startIdx,
      "second preflight must sit between the first call and the fixture start");
  });

  test("the lifecycle status verb is NEVER used as an exclusivity probe", () => {
    assert.doesNotMatch(RUN_SRC, /pg-lifecycle\.sh" status/);
    assert.doesNotMatch(RUN_SRC, /"\$LIFECYCLE" status/);
    assert.doesNotMatch(RUN_SRC, /status 2>\/dev\/null/,
      "the unreliable status probe must be gone (retained state is not 'running')");
  });

  test("record_owned_run scale arms ownership ONLY after a successful start; PG_CID from PG_OWNED_ID", () => {
    const startIdx = RUN_SRC.indexOf('"$LIFECYCLE" start --profile scale');
    const recordIdx = RUN_SRC.indexOf("record_owned_run scale || die");
    const cidIdx = RUN_SRC.indexOf('PG_CID="$PG_OWNED_ID"');
    assert.ok(startIdx >= 0, "lifecycle start invocation missing");
    assert.ok(recordIdx > startIdx, "ownership must be recorded only after a successful start");
    assert.ok(cidIdx > recordIdx, "PG_CID must come from the guard-verified PG_OWNED_ID");
    // A failed/partial start exits (set -e) BEFORE any stop is armed.
    assert.doesNotMatch(RUN_SRC, /PG_STARTED_BY_US/,
      "the old manual arming flag is gone — the guard's record/stop API is the only path");
  });

  test("stop is the guard's SINGLE verified attempt (trap + main flow + signals); no own helper", () => {
    // Trap: on_exit calls stop_owned_run_once, preserves rc, fails on teardown failure.
    assert.match(RUN_SRC, /on_exit\(\) \{\n  local rc=\$\?\n  stop_owned_run_once \|\| true/);
    assert.match(RUN_SRC, /if \[\[ "\$TEARDOWN_FAILED" == "1" \]\]; then exit 1; fi/);
    // D's guard signals preserved: INT -> 130, TERM -> 143 via the EXIT trap.
    assert.match(RUN_SRC, /trap on_exit EXIT/);
    assert.match(RUN_SRC, /trap 'trap_signal 130' INT/);
    assert.match(RUN_SRC, /trap 'trap_signal 143' TERM/);
    // Main flow: one verified stop, failure dies NONZERO before the gates verdict.
    assert.match(RUN_SRC, /stop_owned_run_once \|\| die "fixture teardown FAILED after the harness/);
    // NO own replacement-prone duplicate stop helper; no manual tracking reads
    // of ID= for stop decisions; the guard verifies replacement internally.
    assert.doesNotMatch(RUN_SRC, /stop_recorded_fixture/);
    assert.doesNotMatch(RUN_SRC, /PG_STOP_TRIED/);
    assert.equal((RUN_SRC.match(/pg-lifecycle\.sh" stop/g) ?? []).length, 0,
      "no direct lifecycle stop call — only the guard's stop_owned_run_once");
    // The lifecycle stop is invoked ONLY through the guard helper (never here).
    assert.doesNotMatch(RUN_SRC, /docker\s+(rm|stop|kill)/);
    assert.doesNotMatch(RUN_SRC, /cat[^\n]*pg\.(run|env)/, "tracking contents are never printed");
  });

  test("node backstop widens the margin: deadline + 60 s with -k 20 (~100 s left for the PG stop)", () => {
    assert.match(RUN_SRC, /NODE_BOUND_S=\$\(\(DEADLINE_EPOCH_S \+ 60 - \$\(date \+%s\)\)\)/);
    assert.match(RUN_SRC, /timeout -k 20 "\$NODE_BOUND_S"/);
    // The old +120 backstop is gone.
    assert.doesNotMatch(RUN_SRC, /DEADLINE_EPOCH_S \+ 120/);
  });

  test("hold preflight AFTER the build verifies BOTH holds + post reserve fit before startup", () => {
    const buildIdx = RUN_SRC.indexOf("sbt --batch");
    const preflightIdx = RUN_SRC.indexOf("REQUIRED_S=$((2 * HOLD_S + POST_HOLD_RESERVE_S))");
    const startIdx = RUN_SRC.indexOf('"$LIFECYCLE" start --profile scale');
    assert.ok(buildIdx >= 0 && preflightIdx > buildIdx && startIdx > preflightIdx,
      "the preflight must sit between the build and the fixture start");
    assert.match(RUN_SRC, /HOLD_S=600/);
    assert.match(RUN_SRC, /\[\[ "\$QUICK" == "1" \]\] && HOLD_S=120/);
    assert.match(RUN_SRC, /POST_HOLD_RESERVE_S=90/);
    assert.match(RUN_SRC, /if \[\[ \$DEADLINE_REMAINING_S -lt \$REQUIRED_S \]\]/);
    // Holds are never shortened: the preflight REFUSES, it never adjusts.
    assert.match(RUN_SRC, /holds can never complete \(holds are never shortened\)/);
  });

  test("prerequisites are BOUNDED before start", () => {
    assert.match(RUN_SRC, /timeout 30 docker info/);
    assert.match(RUN_SRC, /timeout 30 docker image inspect postgres:16-alpine/);
    assert.match(RUN_SRC, /timeout 30 java -version/);
  });
});

describe("harness: no raw error dumps", () => {
  test("main.mjs never dumps err.stack or a raw error string to console/evidence", () => {
    assert.doesNotMatch(MAIN_SRC, /err\?\.stack/);
    // Every console.error/console.log sink that INTERPOLATES a value goes
    // through the sanitized helpers (static messages carry no raw strings).
    const allSinks = MAIN_SRC.match(/console\.(?:error|log)\([^\n]*/g) ?? [];
    assert.ok(allSinks.length > 0);
    const interpolated = allSinks.filter((s) => s.includes("${"));
    assert.ok(interpolated.length > 0);
    for (const sink of interpolated) {
      assert.ok(/shortErr\(|failure\.summary|sanitize\(/.test(sink),
        `unsanitized console sink: ${sink}`);
    }
    // The shortErr helper strips stderr fragments AND the shared PgHarness
    // stderr-carrying failure markers, and bounds the text.
    assert.match(MAIN_SRC, /function shortErr\(err, n = 200\)/);
    assert.match(MAIN_SRC, /\.split\(\/stderr:\/i\)\[0\]/);
    assert.match(MAIN_SRC, /pg \(\?:sql\|script\) failed/);
    assert.match(MAIN_SRC, /barrier holder did not confirm:/);
  });

  test("progress phases carry MEASURED spans and numeric counts", () => {
    assert.match(MAIN_SRC, /entry\.measuredSpans = \{/);
    assert.match(MAIN_SRC, /entry\.measuredCounts = \{/);
    assert.match(MAIN_SRC, /holdSecondsRequested: profile\.holdSecondsPerPhase/);
    // Running-phase evidence is persisted BEFORE the phase (early evidence
    // survives later failures) and updated before the next population stage.
    const runIdx = MAIN_SRC.indexOf('status: "running"');
    const persistIdx = MAIN_SRC.indexOf("persistProgress(); // running-phase");
    assert.ok(runIdx >= 0 && persistIdx > runIdx);
    // No synthetic results: every recorded number comes from telemetry.
    assert.match(MAIN_SRC, /ingestSpanMs: num\(t\.ingestMs\)/);
    assert.match(MAIN_SRC, /subscribeSamples: num\(m\.subscribe\?\.totalSamples\)/);
    // Hold-end overrun/error counters are persisted as numeric evidence.
    assert.match(MAIN_SRC, /subscribeOverruns: num\(m\.subscribe\?\.overruns\)/);
    assert.match(MAIN_SRC, /retainedProbeErrors: num\(m\.retained\?\.probeErrors\)/);
  });

  test("stage labels: markStage opens the stage BEFORE its operation (actual spans)", () => {
    // Every population stage call sits BEFORE the operation it names: the
    // duration stored against a stage name is that stage's OWN elapsed time.
    const seedMarkIdx = MAIN_SRC.indexOf('markStage("base-seed");');
    const seedOpIdx = MAIN_SRC.indexOf('buildSeedScript(), { timeoutMs: SCRIPT_BOUND_MS.seed');
    assert.ok(seedMarkIdx >= 0 && seedOpIdx > seedMarkIdx,
      "markStage('base-seed') must precede the seed operation");
    // The repeat phase is now ONE combined stage (seed + project in a single
    // statement per batch) — the honest label is "repeat-seed-project". Its
    // bound is the ORIGINAL REPEAT bound (SCRIPT_BOUND_MS.repeat), NOT the
    // 2,400,000 ms SUM of the two former bounds (which EXCEEDED the entire
    // foreground watchdog); NO retries (fail closed). Full pin: the
    // budget-regression test below.
    const repeatMarkIdx = MAIN_SRC.indexOf('markStage("repeat-seed-project");');
    const repeatOpIdx = MAIN_SRC.indexOf('buildRepeatScript(), {');
    assert.ok(repeatMarkIdx >= 0 && repeatOpIdx > repeatMarkIdx,
      "markStage('repeat-seed-project') must precede the combined repeat load operation");
    assert.match(MAIN_SRC, /timeoutMs: SCRIPT_BOUND_MS\.repeat, retries: 0/);
    // Invalid seed FAILS BEFORE the expensive hold (throw, not just a log).
    assert.match(MAIN_SRC, /throw new Error\(`base seed validation FAILED/);
    assert.match(MAIN_SRC, /throw new Error\(`repeat seed validation FAILED/);
    // Both-holds preflight before the first hold.
    assert.match(MAIN_SRC, /deadline\.checkHoldStart\("phase-base-both-holds", profile\.holdSecondsPerPhase \* 2000\)/);
  });

  test("budget regression: combined repeat-seed-project stage is capped at the REPEAT bound (no watchdog-exceeding sum)", () => {
    // The 2,400,000 ms SUM of the two former stage bounds EXCEEDED the entire
    // foreground watchdog (WATCHDOG_BUDGET_MS), so the stage timeout could only
    // ever fire AFTER the overall deadline (wrong layering). The combined stage
    // is now capped at the single ORIGINAL REPEAT bound, NO retries.
    assert.match(MAIN_SRC, /timeoutMs: SCRIPT_BOUND_MS\.repeat, retries: 0/);
    assert.doesNotMatch(MAIN_SRC, /SCRIPT_BOUND_MS\.repeat \+ SCRIPT_BOUND_MS\.repeatProjection/);
    assert.doesNotMatch(MAIN_SRC, /repeatProjection/);
    // The REPEAT bound itself is UNCHANGED (600,000 ms) — not weakened, and the
    // watchdog / reserves / holds / thresholds are untouched.
    assert.match(MAIN_SRC, /repeat: 600_000/);
    assert.match(MAIN_SRC, /WATCHDOG_BUDGET_MS/);
  });

  test("passive browser WS telemetry: attached before navigation, gated at preclock + EACH close boundary, evidence persisted before throw", () => {
    // Import + attachment BEFORE openM2App (context.on('page') captures the app page).
    assert.match(MAIN_SRC, /import \{ attachSocketTelemetry \} from "\.\/wsTelemetry\.mjs";/);
    const attachAna = MAIN_SRC.indexOf('attachSocketTelemetry(anaContext, "ana")');
    const attachBen = MAIN_SRC.indexOf('attachSocketTelemetry(benContext, "ben")');
    const openAna = MAIN_SRC.indexOf('openM2App(anaContext, server)');
    const openBen = MAIN_SRC.indexOf('openM2App(benContext, server)');
    assert.ok(attachAna >= 0 && attachBen >= 0, "telemetry must be attached for BOTH contexts");
    assert.ok(attachAna < openAna && attachBen < openBen,
      "telemetry must attach BEFORE openM2App navigation (both contexts)");
    // Pre-CLOCK gate: anomalies THROW (fail closed) before the hold.
    assert.match(MAIN_SRC, /anaTel\.anomalies\("preclock"\)/);
    assert.match(MAIN_SRC, /benTel\.anomalies\("preclock"\)/);
    // CLOSE-ANOMALY GATE AT EACH ACTUAL BOUNDARY (NOT both beforehand): the old
    // COMBINED pre-teardown gate is GONE; each role is gated IMMEDIATELY BEFORE
    // its OWN context close, AFTER the raw socket shutdown.
    assert.doesNotMatch(MAIN_SRC, /preTeardownTelAnomalies/);
    assert.doesNotMatch(MAIN_SRC, /anomalies\("preteardown"\)/);
    assert.match(MAIN_SRC, /anaTel\.anomalies\("boundary-ana"\)/);
    assert.match(MAIN_SRC, /benTel\.anomalies\("boundary-ben"\)/);
    // Ordering: preclock < raw-socket shutdown < ana boundary < ana startTeardown
    //   < anaContext.close < ben boundary < ben startTeardown < benContext.close.
    const preTelIdx = MAIN_SRC.indexOf('anaTel.anomalies("preclock")');
    const rawShutdownIdx = MAIN_SRC.indexOf('for (const s of allSockets) await tryClose("socket"');
    const anaBoundaryIdx = MAIN_SRC.indexOf('anaTel.anomalies("boundary-ana")');
    const anaStartTdIdx = MAIN_SRC.indexOf('anaTel.startTeardown()');
    const anaCloseIdx = MAIN_SRC.indexOf('tryClose("anaContext"');
    const benBoundaryIdx = MAIN_SRC.indexOf('benTel.anomalies("boundary-ben")');
    const benStartTdIdx = MAIN_SRC.indexOf('benTel.startTeardown()');
    const benCloseIdx = MAIN_SRC.indexOf('tryClose("benContext"');
    assert.ok(preTelIdx >= 0 && rawShutdownIdx > preTelIdx
      && anaBoundaryIdx > rawShutdownIdx && anaStartTdIdx > anaBoundaryIdx
      && anaCloseIdx > anaStartTdIdx && benBoundaryIdx > anaCloseIdx
      && benStartTdIdx > benBoundaryIdx && benCloseIdx > benStartTdIdx,
      "gates must run preclock < raw shutdown < ana boundary < ana startTeardown < ana close "
      + "< ben boundary < ben startTeardown < ben close");
    // A failing boundary gate PERSISTS sanitized telemetry evidence BEFORE throw.
    assert.match(MAIN_SRC, /persistBoundaryTelemetry/);
    assert.match(MAIN_SRC, /writeSqlEvidence\(runDir, sqlEvidence\)/);
    // The m2.applied diagnostic is recorded (start/end + delta) — NO equality gate.
    assert.match(MAIN_SRC, /m\.browserWs = \{/);
    assert.match(MAIN_SRC, /m2AppliedAtPreclock: anaM2Start/);
    assert.match(MAIN_SRC, /m2AppliedDelta/);
  });

  test("bounded passive per-sample attribution: subscribe phase offsets + claim send→result/visible; gated series untouched", () => {
    // Subscribe: per-sample phaseMs (opened/geometry/detail/ready) is recorded;
    // the GATED series (samplesMs from `s.ms`) is UNCHANGED.
    assert.match(MAIN_SRC, /const \{ subscribeMs, phaseMs \} = await warmSocket\.watchWindow\(\{\}\);/);
    assert.match(MAIN_SRC, /subscribeSamples\.push\(\{ t: Date\.now\(\), ms: subscribeMs, phaseMs \}\)/);
    assert.match(MAIN_SRC, /samplesMs: subValid\.map\(\(s\) => s\.ms\)/);
    assert.match(MAIN_SRC, /phaseAttribution: \{/);
    // Claim: a PARALLEL send→result + send→visible attribution series; the
    // gated badgeMs series is UNCHANGED.
    assert.match(MAIN_SRC, /claimAttributionSamples\.push\(\{/);
    assert.match(MAIN_SRC, /sendToResultMs: partial\.claimResultAt - partial\.commandSentAt/);
    assert.match(MAIN_SRC, /sendToVisibleMs: ts - partial\.commandSentAt/);
    assert.match(MAIN_SRC, /badgeMs: badgeSamples, badgeInvalidSamples: badgeInvalid/);
    assert.match(MAIN_SRC, /cycles: claimAttributionSamples\.length/);
    // Explicit clock domain (server/commit NONCOMPARABLE + NOT claimed) + the
    // in-flight cutoff/settlement metadata (additive diagnostics — no new gate).
    assert.match(MAIN_SRC, /m\.attribution = \{/);
    assert.match(MAIN_SRC, /NONCOMPARABLE, NOT claimed/);
    assert.match(MAIN_SRC, /inFlightCutoffAndSettlement/);
  });

  test("teardown is never repeated: one shared bounded promise serves every path", () => {
    assert.match(MAIN_SRC, /let teardownPromise = null;/);
    assert.match(MAIN_SRC, /if \(teardownPromise !== null\) return teardownPromise;/);
    // In-flight callback settling at the hold end (never laundered): the
    // settlement drains the SYNCHRONOUS cutoff snapshot (pendingAtCutoff), NOT
    // the live in-flight sets (which a late tick could still mutate).
    assert.match(MAIN_SRC, /await Promise\.allSettled\(\[\s*\n\s*\.\.\.pendingAtCutoff\.subscribe, \.\.\.pendingAtCutoff\.claim, \.\.\.pendingAtCutoff\.retained,\s*\n\s*\]\)/);
    // The in-flight cutoff counts are a `let` declaration (null on the error
    // path) then an ACTUAL assignment after the ticker stops — never a const.
    assert.match(MAIN_SRC, /let inFlightAtHoldEnd = null;/);
    assert.match(MAIN_SRC, /inFlightAtHoldEnd = \{\s*\n\s*subscribe: subscribeInFlight\.size,\s*\n\s*claim: inFlightClaims\.size,\s*\n\s*retained: retainedInFlight\.size,\s*\n\s*\};/);
  });

  test("pre-clock window validation: ALL named checks captured + THROW before the hold if bad", () => {
    // The pre-clock window validation captures a SAFE, BOUNDED summary of ALL
    // named checks (not only the aggregate text) and THROWS before the hold
    // starts on any bad check (fail closed — never burn the hold budget on an
    // invalid window). The summary is stored in sqlEvidence BEFORE the throw,
    // so the crash path persists it as diagnosable evidence.
    assert.ok(MAIN_SRC.includes("const checkSummaries = checks.map((c) => ({"));
    assert.ok(MAIN_SRC.includes("name: sanitize(String(c.name ?? \"\")),"));
    assert.match(MAIN_SRC, /detail: sanitize\(String\(c\.detail \?\? ""\)\)\.slice\(0, 200\),/);
    assert.ok(MAIN_SRC.includes("checks: checkSummaries,"));
    assert.ok(MAIN_SRC.includes("if (!result.ok) {"));
    assert.ok(MAIN_SRC.includes("throw new Error(`pre-clock window validation"));
    // Evidence stored BEFORE the throw (so it survives the crash path).
    const evidenceIdx = MAIN_SRC.indexOf("sqlEvidence[`windowValidation-${label}`] = result;");
    const throwIdx = MAIN_SRC.indexOf("throw new Error(`pre-clock window validation");
    assert.ok(evidenceIdx >= 0 && throwIdx > evidenceIdx,
      "window-validation evidence must be stored BEFORE the pre-clock throw");
  });
});

describe("hold measurement ticks: real-promise tracking, overlap recording, in-window scheduling", () => {
  test("subscribeInFlight tracks the ACTUAL promise (not a {} marker)", () => {
    // REGRESSION: the old code stored a plain {} entry, so allSettled never
    // awaited the subscribe callbacks. The tracking set must hold the promise.
    assert.doesNotMatch(MAIN_SRC, /const entry = \{\};/);
    assert.match(MAIN_SRC, /subscribeInFlight\.add\(p\)/);
    assert.match(MAIN_SRC, /subscribeInFlight\.delete\(p\)/);
    // Claim + retained sets track real promises too.
    assert.match(MAIN_SRC, /inFlightClaims\.add\(cyclePromise\)/);
    assert.match(MAIN_SRC, /retainedInFlight\.add\(probePromise\)/);
  });

  test("attempted overlaps are RECORDED for every cadence (never silently lost)", () => {
    assert.match(MAIN_SRC, /if \(subscribeInFlight\.size > 0\) subscribeOverlapAttempts \+= 1;/);
    assert.match(MAIN_SRC, /if \(inFlightClaims\.size > 0\) claimOverlapAttempts \+= 1;/);
    assert.match(MAIN_SRC, /if \(retainedInFlight\.size > 0\) retainedOverlapAttempts \+= 1;/);
    // Recorded into the measurement evidence AND the progress counts.
    assert.match(MAIN_SRC, /overlapAttempts: subscribeOverlapAttempts,/);
    assert.match(MAIN_SRC, /overlapAttempts: claimOverlapAttempts,/);
    assert.match(MAIN_SRC, /overlapAttempts: retainedOverlapAttempts,/);
    assert.match(MAIN_SRC, /subscribeOverlapAttempts: num\(m\.subscribe\?\.overlapAttempts\)/);
    assert.match(MAIN_SRC, /claimOverlapAttempts: num\(m\.claim\?\.overlapAttempts\)/);
    assert.match(MAIN_SRC, /retainedOverlapAttempts: num\(m\.retained\?\.overlapAttempts\)/);
  });

  test("ticks are scheduled STRICTLY INSIDE the hold (first tick half-interval, half-open end)", () => {
    // The helper exists with the phase shift + half-open end semantics.
    assert.match(MAIN_SRC, /function startHoldTicker\(intervalMs, windowEndsAt, onTick\)/);
    assert.match(MAIN_SRC, /Date\.now\(\) \+ Math\.floor\(intervalMs \/ 2\)/);
    assert.match(MAIN_SRC, /if \(Date\.now\(\) >= windowEndsAt\) return; \/\/ half-open/);
    // The hold window end is computed from the ACTUAL hold start + holdMs.
    assert.match(MAIN_SRC, /const holdEndsAt = holdStartedAt \+ holdMs;/);
    // All three measurement tickers use the in-window scheduler.
    assert.match(MAIN_SRC, /startHoldTicker\(C\.LOAD\.subscribeSampleIntervalMs, holdEndsAt, subscribeTick\)/);
    assert.match(MAIN_SRC, /startHoldTicker\(C\.LOAD\.claimCycleIntervalMs, holdEndsAt, claimTick\)/);
    assert.match(MAIN_SRC, /startHoldTicker\(C\.LOAD\.retainedSampleIntervalMs, holdEndsAt, retainedTick\)/);
    // REGRESSION: no plain setInterval for the measurement cadences (the
    // boundary artifact fired the LAST tick exactly at the hold end).
    assert.doesNotMatch(MAIN_SRC, /setInterval\(\(\) => \{ void subscribeTick/);
    assert.doesNotMatch(MAIN_SRC, /setInterval\([\s\S]{0,80}claimCycleIntervalMs\)/);
    assert.doesNotMatch(MAIN_SRC, /setInterval\([\s\S]{0,80}retainedSampleIntervalMs\)/);
  });

  test("tickers stop BEFORE the in-flight snapshot; promises settle before evidence", () => {
    // ORDER (source positions): the 3 ticker stops -> the in-flight count
    // assignment -> the synchronous pending-promise arrays + stage/action
    // copies -> the awaits (ingestPromise -> ingest.stop -> routingEnd) ->
    // settlement -> evidence. Nothing is reordered across an await.
    const subStop = MAIN_SRC.indexOf("subscribeTicker.stop();");
    const claimStop = MAIN_SRC.indexOf("claimTicker.stop();");
    const retStop = MAIN_SRC.indexOf("retainedTicker.stop();");
    const snap = MAIN_SRC.indexOf("inFlightAtHoldEnd = {");
    const arrays = MAIN_SRC.indexOf("subscribe: [...subscribeInFlight],");
    const stageCopy = MAIN_SRC.indexOf("claimStages: copyPendingStages([...claimAttempts]),");
    const actionCopy = MAIN_SRC.indexOf("actionFacts: [...claimAttempts]");
    const ingestAwait = MAIN_SRC.indexOf("await ingestPromise;");
    const ingestStop = MAIN_SRC.indexOf("await ingest.stop().catch");
    const routingEnd = MAIN_SRC.indexOf("const routingEnd = await fetchRoutingMetricsSafe();");
    const settle = MAIN_SRC.indexOf("await Promise.allSettled(");
    const evidence = MAIN_SRC.indexOf("m.attribution = {");
    assert.ok(subStop >= 0 && claimStop > subStop && retStop > claimStop,
      "all three measurement tickers stop, in order");
    assert.ok(snap > retStop,
      "the in-flight count assignment is AFTER the three stops");
    assert.ok(arrays > snap && stageCopy > arrays && actionCopy > stageCopy,
      "synchronous pending arrays + stage + action copies follow the assignment");
    assert.ok(ingestAwait > actionCopy && ingestStop > ingestAwait && routingEnd > ingestStop,
      "stage/action copies are ALL BEFORE the awaits (ingestPromise -> ingest.stop -> routingEnd)");
    assert.ok(settle > routingEnd && evidence > settle,
      "settlement is after routingEnd and BEFORE the evidence assembly");
    // The synchronous cutoff arrays are the LIVE in-flight sets (never {} marks).
    assert.match(MAIN_SRC, /subscribe: \[\.\.\.subscribeInFlight\],\s*\n\s*claim: \[\.\.\.inFlightClaims\],\s*\n\s*retained: \[\.\.\.retainedInFlight\],/);
    // stop() prevents FUTURE ticks without cancelling started callbacks.
    assert.match(MAIN_SRC, /return \{ stop\(\) \{ stopped = true; clearTimeout\(timer\); \} \};/);
  });
});

describe("incomplete-run evidence: completed-phase gates + JUnit on the crash path", () => {
  test("per-phase gates are evaluated and retained AS EACH PHASE COMPLETES", () => {
    assert.ok(MAIN_SRC.includes("import { evaluateRunGates, evaluatePhaseGates } from \"./budgets.mjs\";"));
    assert.ok(MAIN_SRC.includes("const completedPhaseGates = [];"));
    assert.ok(MAIN_SRC.includes("let currentPhase = null;"));
    assert.ok(MAIN_SRC.includes("currentPhase = \"base\";"));
    assert.ok(MAIN_SRC.includes("currentPhase = \"10x\";"));
    assert.ok(MAIN_SRC.includes(
      "completedPhaseGates.push({ phase: \"base\", ...evaluatePhaseGates(basePhase, { phaseName: \"base\", profileName }) });"));
    assert.ok(MAIN_SRC.includes(
      "completedPhaseGates.push({ phase: \"10x\", ...evaluatePhaseGates(repeatPhase, { phaseName: \"10x\", profileName }) });"));
  });

  test("currentPhase is CLEARED after each phase completes (no duplicate base crash entry)", () => {
    // base gate push -> currentPhase = null -> the COMBINED repeat stage opens.
    // A crash during repeat-SETUP must NOT be misattributed to "base" (which
    // would DUPLICATE the completed base gate in the crash report).
    const basePushIdx = MAIN_SRC.indexOf("completedPhaseGates.push({ phase: \"base\", ...evaluatePhaseGates(basePhase, { phaseName: \"base\", profileName }) });");
    const baseResetIdx = MAIN_SRC.indexOf("currentPhase = null;", basePushIdx);
    const repeatSeedIdx = MAIN_SRC.indexOf("markStage(\"repeat-seed-project\");");
    assert.ok(basePushIdx > 0 && baseResetIdx > basePushIdx && repeatSeedIdx > baseResetIdx,
      "currentPhase must be cleared after the base gate push and before the combined repeat stage opens");
    // 10x gate push -> currentPhase = null -> gates-evidence stage opens.
    const tenxPushIdx = MAIN_SRC.indexOf("completedPhaseGates.push({ phase: \"10x\", ...evaluatePhaseGates(repeatPhase, { phaseName: \"10x\", profileName }) });");
    const tenxResetIdx = MAIN_SRC.indexOf("currentPhase = null;", tenxPushIdx);
    const gatesIdx = MAIN_SRC.indexOf("markStage(\"gates-evidence\");");
    assert.ok(tenxPushIdx > 0 && tenxResetIdx > tenxPushIdx && gatesIdx > tenxResetIdx,
      "currentPhase must be cleared after the 10x gate push and before gates-evidence opens");
    // The crash handler files a no-phase-running crash under the repeat slot
    // as the UNIQUE failing gate; completed phases are preserved, never duped.
    assert.ok(MAIN_SRC.includes("No phase RUNNING (crash during setup, or between/after phases)"),
      "crash handler must document the no-phase-running case");
    assert.ok(MAIN_SRC.includes("crash gate under the repeat slot as the UNIQUE failing gate"),
      "no-phase-running crash files under the repeat slot as the unique failing gate");
  });

  test("the crash path writes the COMPLETED phases' REAL gates + a JUnit report", () => {
    assert.ok(MAIN_SRC.includes("const crashPhases = completedPhaseGates.slice();"));
    assert.ok(MAIN_SRC.includes("const crashReport = {"));
    assert.ok(MAIN_SRC.includes("phases: crashPhases,"));
    // The crash gate homes to the phase that was RUNNING (base or 10x/repeat).
    assert.ok(MAIN_SRC.includes("crashPhases.push({ phase: \"base\", ok: false, gates: [crashGate] });"));
    // JUnit is emitted from the SAME report on the crash path (was missing).
    assert.ok(MAIN_SRC.includes("try { writeJunit(runDir, crashReport); } catch { /* evidence best effort */ }"));
    assert.ok(MAIN_SRC.includes("try { writeGates(runDir, crashReport); } catch { /* evidence best effort */ }"));
    // CRASH-path DETAILED evidence (work item): the ACTUAL validators' SQL,
    // the explain plans and the detailed window/seed mismatch summaries are
    // persisted on the crash path TOO — not only the progress.json failure
    // string / gates+JUnit. sqlEvidence carries the window-validation results
    // (incl. badge-comparison problems + the DB exact-state SQL) and the
    // seed/preflight summaries; explains carries the captured plans. Whatever
    // was collected BEFORE the crash survives (partial evidence is honest).
    assert.ok(MAIN_SRC.includes("try { writeSqlEvidence(runDir, sqlEvidence); } catch { /* evidence best effort */ }"));
    assert.ok(MAIN_SRC.includes("try { writeExplains(runDir, explains); } catch { /* evidence best effort */ }"));
    // Fail closed: the crash report never claims gatesOk.
    assert.match(MAIN_SRC, /gatesOk: false,\s*acceptanceNote: profile\.acceptance \? "full acceptance profile" : "NON-ACCEPTANCE",\s*ok: false,\s*phases: crashPhases,/);
  });
});

describe("client-side close diagnosis: bounded per-socket evidence + first-failure metrics", () => {
  test("load sockets are role-labelled and wired to the first-failure capture", () => {
    assert.ok(MAIN_SRC.includes("const onFirstClosure = (ev) => {"));
    assert.ok(MAIN_SRC.includes("firstClosureEvidence = { trigger: ev, metrics: null, capturedAtMs: null };"));
    // Bounded numeric-subset metrics snapshot ONLY (never a body/secret).
    assert.ok(MAIN_SRC.includes(".filter(([, v]) => typeof v === \"number\" && Number.isFinite(v))"));
    assert.ok(MAIN_SRC.includes(".slice(0, 32),"));
    // Raw / warm / claim sockets all carry a role + the first-failure hook.
    assert.ok(MAIN_SRC.includes("new ScaleSocket(actors[i % actors.length], `raw-${i}`, { onClose: onFirstClosure });"));
    assert.ok(MAIN_SRC.includes("new ScaleSocket(\"ana\", \"warm\", { onClose: onFirstClosure });"));
    assert.ok(MAIN_SRC.includes("new ScaleSocket(\"ana\", \"claim\", { onClose: onFirstClosure });"));
  });

  test("close evidence is persisted bounded (UNEXPECTED closures only) + one first-failure snapshot", () => {
    // UNEXPECTED closures only (a close while NOT stopping) — normal teardown
    // closes are excluded, so the evidence reflects real anomalies (the
    // measured-vs-hypothesis distinction), never routine shutdown.
    assert.ok(MAIN_SRC.includes("closures: allSockets.map((s) => s.closeEvidence()).filter((e) => e.unexpected === true),"));
    assert.ok(MAIN_SRC.includes("firstClosure: firstClosureEvidence,"));
  });
});

describe("claim evidence: every failed attempt persisted; exact actor identity + stable session", () => {
  test("every failed claim attempt's sanitized metadata is persisted (not just the last)", () => {
    assert.ok(MAIN_SRC.includes("const claimFailedAttempts = [];"));
    assert.ok(MAIN_SRC.includes("claimFailedAttempts.push({"));
    assert.ok(MAIN_SRC.includes("failedAttempts: claimFailedAttempts,"));
    assert.ok(MAIN_SRC.includes("failedAttemptsCount: claimFailedAttempts.length,"));
    // The persisted detail is SANITIZED (never a raw stderr/body).
    assert.match(MAIN_SRC, /detail: sanitize\(dbEffectsDetail\),/);
  });

  test("exact actor identity is OBSERVED (not hardcoded) + stable separate session", () => {
    // The PROOF is the OBSERVED welcome actor, not the hardcoded constructor value.
    assert.ok(MAIN_SRC.includes("claimActorObserved: claimActorObserved,"));
    assert.ok(MAIN_SRC.includes("claimSessionSubId: claimSocket.subId,"));
    // Intended===observed enforced fail-closed at connect (distinct verified session).
    assert.ok(MAIN_SRC.includes("const claimActorObserved = claimSocket.observedActor;"));
    assert.ok(MAIN_SRC.includes("if (claimActorObserved !== claimSocket.actor) {"));
    // The claim cycle runs ONLY on the dedicated claim socket (never a reader),
    // and the observed actor drives BOTH the owner check and the visible badge.
    assert.ok(MAIN_SRC.includes("client: claimSocket.client, subId: claimSocket.subId,"));
    assert.ok(MAIN_SRC.includes("expectedOwner: claimActorObserved,"));
    assert.ok(MAIN_SRC.includes("owner: claimActorObserved"));
  });

  test("readers stay READ ONLY: raw sockets only connect + watch (no claim commands)", () => {
    // The raw reader loop connects and watches ONLY — it never sends commands.
    const rawLoop = MAIN_SRC.indexOf("for (let i = 0; i < C.LOAD.otherRawSockets; i++)");
    const rawLoopEnd = MAIN_SRC.indexOf("rawSockets.push(s);", rawLoop);
    assert.ok(rawLoop > 0 && rawLoopEnd > rawLoop, "raw reader loop must exist");
    const loopBody = MAIN_SRC.slice(rawLoop, rawLoopEnd);
    assert.ok(loopBody.includes("await s.connect(server);"));
    assert.ok(loopBody.includes("await s.watchWindow({});"));
    assert.ok(!loopBody.includes("frameClaim"), "reader sockets must never send claim commands");
    assert.ok(!loopBody.includes("claimCycleOnce"), "reader sockets must never run claim cycles");
  });
});

describe("claim-eligibility live preflight (independent named SQL checks at both boundaries)", () => {
  test("the preflight runs at BOTH phase boundaries and fails closed on mismatch", () => {
    assert.ok(MAIN_SRC.includes("buildClaimEligibilityPreflight,"));
    assert.ok(MAIN_SRC.includes("async function runClaimEligibilityPreflight(label)"));
    // Both phase boundaries run the preflight BEFORE the claim cycles.
    assert.ok(MAIN_SRC.includes("runClaimEligibilityPreflight(\"phase-1-base-boundary\")"));
    assert.ok(MAIN_SRC.includes("runClaimEligibilityPreflight(\"phase-2-10x-boundary\")"));
    // Phase-1 boundary precedes the base hold; phase-2 boundary precedes the 10x hold.
    const p1 = MAIN_SRC.indexOf("runClaimEligibilityPreflight(\"phase-1-base-boundary\")");
    const baseHold = MAIN_SRC.indexOf("runPhaseTracked(\"base\"");
    const p2 = MAIN_SRC.indexOf("runClaimEligibilityPreflight(\"phase-2-10x-boundary\")");
    const repHold = MAIN_SRC.indexOf("runPhaseTracked(\"10x\"");
    assert.ok(p1 > 0 && baseHold > p1, "phase-1 preflight must precede the base hold");
    assert.ok(p2 > 0 && repHold > p2, "phase-2 preflight must precede the 10x hold");
    // Fail closed: STRICT summary parse (NEVER bare parseInt junk — a bare
    // integer zero count AND an empty sample are required); a mismatch (or
    // error) THROWS (sanitized); zero-mismatch required.
    assert.ok(MAIN_SRC.includes("const count = toIntOrNull(bar === -1 ? \"\" : line.slice(0, bar));"));
    assert.ok(MAIN_SRC.includes("if (count === null || count !== 0 || sample.trim() !== \"\") {"));
    assert.ok(MAIN_SRC.includes("claim-eligibility preflight FAILED at"));
  });
});

// REPAIR (round-19 review #1): hold-loop ORDERING guard. Execution is DEFERRED
// until integration (this pins the SOURCE order in harness/main.mjs; it is part
// of the full selftest, NOT the private fake-only subset). Fail closed on any
// moved/renamed anchor — a missing statement is a failure, never a silent pass.
test("REPAIR (round-19 review #1): hold-loop ordering — routingStart BEFORE paced ingest; holdEndsAt + the three tickers contiguous; ticker stops + outstanding/action-stage/cutoff capture SYNCHRONOUS before ANY await (ingestPromise / ingest.stop / routingEnd); unconditional finally ingest.stop preserved", () => {
  const idx = (needle) => MAIN_SRC.indexOf(needle);
  const routingStart = idx("const routingStart = await fetchRoutingMetricsSafe()");
  const ingestStart = idx("ingest.startPaced(holdMs)");
  const holdStarted = idx("const holdStartedAt = Date.now()");
  const holdEnds = idx("const holdEndsAt = holdStartedAt + holdMs");
  const subTicker = idx("const subscribeTicker = startHoldTicker");
  const claimTicker = idx("const claimTicker = startHoldTicker");
  const retTicker = idx("const retainedTicker = startHoldTicker");
  const subStop = idx("subscribeTicker.stop()");
  const claimStop = idx("claimTicker.stop()");
  const retStop = idx("retainedTicker.stop()");
  const inFlight = idx("inFlightAtHoldEnd = {");
  const cutoff = idx("copyPendingStages([...claimAttempts])");
  const awaitIngest = idx("await ingestPromise");
  const finallyStop = idx("await ingest.stop().catch");
  const routingEnd = idx("const routingEnd = await fetchRoutingMetricsSafe()");

  // Every anchor must be present.
  for (const [name, i] of Object.entries({ routingStart, ingestStart, holdStarted, holdEnds, subTicker, claimTicker, retTicker, subStop, claimStop, retStop, inFlight, cutoff, awaitIngest, finallyStop, routingEnd })) {
    assert.ok(i >= 0, `hold-loop anchor missing: ${name}`);
  }
  // routingStart is awaited BEFORE the paced ingest starts.
  assert.ok(routingStart < ingestStart, "routingStart must be awaited BEFORE ingest.startPaced");
  // The hold window + the three tickers are laid down contiguously, in order,
  // with no I/O between (holdStartedAt < holdEndsAt < subscribe < claim < retained).
  assert.ok(holdStarted < holdEnds && holdEnds < subTicker && subTicker < claimTicker && claimTicker < retTicker,
    "holdStartedAt < holdEndsAt < subscribe < claim < retained tickers (contiguous, no await between)");
  // The SYNCHRONOUS cutoff capture (ticker stops + outstanding counts + the
  // decoupled action-stage copies) precedes EVERY await.
  assert.ok(retTicker < subStop, "ticker .stop() calls must follow the ticker starts");
  assert.ok(subStop < awaitIngest && claimStop < awaitIngest && retStop < awaitIngest,
    "ticker .stop() calls must be SYNCHRONOUS (before await ingestPromise)");
  assert.ok(inFlight < awaitIngest, "inFlightAtHoldEnd capture must be SYNCHRONOUS (before await ingestPromise)");
  assert.ok(cutoff < awaitIngest, "copyPendingStages cutoff snapshot must be SYNCHRONOUS (before await ingestPromise)");
  // routingEnd is fetched only AFTER the synchronous cutoff capture.
  assert.ok(inFlight < routingEnd && cutoff < routingEnd, "routingEnd must follow the synchronous cutoff capture");
  assert.ok(awaitIngest < routingEnd, "await ingestPromise must precede routingEnd");
  // The unconditional finally ingest.stop is preserved (no lost psql child).
  assert.ok(finallyStop >= 0, "finally { await ingest.stop() } must be preserved");
});