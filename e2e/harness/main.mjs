#!/usr/bin/env node
// DarkForest M1 end-to-end harness entry (one case per invocation; e2e/run
// loops cases over fresh disposable PostgreSQL fixtures).
//
// Real stack only: the actual darkforest.server.Main process on a random
// loopback port, the optimized Scala.js bundle served via DF_ASSET_ROOT, real
// WebSocket sessions from synthetic test-session cookies, and the run-owned
// disposable PostgreSQL from tools/engine/pg-lifecycle.sh. Synthetic fixtures
// only; no production endpoints or credentials are reachable from this suite.
//
// Usage: node e2e/harness/main.mjs --case <name> --seed <n> --run-dir <dir>
//        --repo-root <dir> --classpath-file <file> --pg-env-file <file>
//        --asset-root <dir> [--case-timeout <seconds>]
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

import { ServerProcess } from "./server.mjs";
import { PgHarness } from "./pg.mjs";
import { Recorder } from "./report.mjs";
// M3 (additive): the frozen ingest case module (E) and the new plant case
// module (I). Both are imported unconditionally (module load has no side
// effects); dispatch below decides per case.
import { runIngestCase } from "./ingest.mjs";
import { runPlantCase, startPlantStub } from "./plant.mjs";
// M4 (additive): the legacy parity case module (L) and the guarded management
// case module (M) (e2e/m4-legacy.md §3 / e2e/m4-guarded.md §relay). Both are
// imported unconditionally (module load has no side effects); dispatch below
// decides per case.
import { runLegacyCase } from "./legacy.mjs";
import { runGuardedCase } from "./guarded.mjs";
// M5 (additive): the isolated demo case module (M5-M; e2e/m5-demo.md). Imported
// unconditionally (module load has no side effects); dispatch below decides
// per case. The demo case runs ONLY with DF_DEMO_MODE=synthetic in the
// allowlisted in-memory overlay (server.mjs) and NEVER with the M3 fake-Canvas
// stub (the demo has NO Canvas integration; e2e/m5-demo.md §1).
import { runDemoCase } from "./demo.mjs";
import { runM6Real } from "./m6real.mjs";
import {
  launchBrowser, makeContext, openApp, selectNode, clickAction, isActionDisabled,
  actionLabel, badgeOf, noticeText, historyRowCount, inspectorSummary,
  connectionState, webglCardCheck, waitUntil, closeContexts,
  TARGET, OTHER_OAK, MAPLE_CONV,
} from "./browser.mjs";
import {
  RawWsClient, frameHello, frameWatch, frameCommand, frameClaim, frameRelease,
  frameHistory, frameLookupReceipt,
} from "./wsclient.mjs";
import {
  GROW_ROOTS, GROW_CONVERSATION, HIDDEN_IDS, SEED_DFS_ORDER, LONG_SUBTREES,
  growRootId, growConvId, growChildId, growBirth,
  growFixtureScript, severityScript, removeNodeScript, insertRootScript,
  historyEventsScript, pruneJournalScript, expectedDfsOrder, dfsPositions,
  expectedNeighborAfterRemoval,
  connectRawM2, watchWindowRaw, freshWindowRead, freshHistoryRead, readHistoryRaw,
  resolveRaw, assertNoHiddenIds, sqlWindowPage,
  openM2App, m2Probe, cameraProbes, domRowIds, domRows, clickRowById,
  indicatorState, m2NoticeOf, waitForPhase, waitForGenerationAtLeast,
  faultSummary, releaseFault, resetFault, armFault, disarmFault, m2FaultInitScript,
  regionCenter, dragPan, dragPanRows, wheelAt, wheelPan, wheelZoomStep,
  wheelZoomOut, wheelZoomIn, keyboardPress, settleCamera, panToExactWorldTop,
  canvasShot, glCounters, hitRects, hitRectFor, canvasVisibleRowIds, visibleHitCenter, visibleHitCenters,
  loseWebglContext, restoreWebglContext, clippedEdgeEvidence, GL_CLEAR_BG, rowScreenY,
  flatOrder, flatRow, nodeSeverity, nodeExists, journalCount, journalCommitHeads,
  journalEvidence, waitSql, errDetail, assertContiguousSlices, assertAdjacentWindowsAgree,
} from "./m2.mjs";

// --- CLI ---------------------------------------------------------------------

const args = parseArgs(process.argv.slice(2));
// M1 cases (unchanged) + M2 progressive-forest cases (window/zoom/stream-recovery)
// + M3 cases (plant: real creation e2e; ingest: E's frozen observer case module)
// + M4 cases (legacy: L's frozen parity module; guarded: M's frozen guarded
// module) + M5 case (demo: the isolated demo account picker surfaces,
// M5-M; e2e/m5-demo.md) + M6 case (m6-real: the REAL guarded case, executor F)
// + M7 case (m7-impeccable: the canonical m6-real ANALOG — clean stock, the
// EXACT m6-real server config PLUS DF_M4_MANAGE=synthetic; case logic in the
// sibling-owned e2e/m7 modules, DYNAMIC-imported SEQUENTIALLY at dispatch:
// selection-claims -> usability -> adaptive) + M7 FOLDS case (m7-folds:
// [M7-RESTORE-FOLDS] guard-compatible SEPARATE case — the SAME isolation vars
// as m6-real PLUS DF_DEMO_MODE=synthetic for the isolated Ana picker, NO
// manage; case logic in the sibling-owned e2e/m7/folds.mjs, DYNAMIC-imported)
// + M7 NEW-TREE case (m7-new-tree: [M7-NEW-TREE-WEBGL-20261226] ADDITIVE — an
// independent REAL synthetic demo server EXACTLY like m7-folds: the REAL Ana
// picker (DF_DEMO_MODE=synthetic) + fresh frozen fixture; case logic in the
// sibling-owned e2e/m7/new-tree.mjs, DYNAMIC-imported).
// Canonical
// --case names (used by e2e/run and coverage.json): the names below. Optional
// aliases map onto them (window/zoom/stream-recovery).
const CASES = [
  "claim-race", "claim-lifetime", "stale-owner", "access",
  "m2-window", "m2-zoom", "m2-stream-recovery",
  "plant", "ingest",
  "legacy", "guarded",
  "demo",
  "m6-real",
  "m7-impeccable",
  "m7-folds",
  "m7-new-tree",
  "m7-open-conversation",
];
const CASE_ALIASES = {
  "window": "m2-window",
  "zoom": "m2-zoom",
  "stream-recovery": "m2-stream-recovery",
};
const rawCaseName = args["case"] ?? "";
const caseName = CASE_ALIASES[rawCaseName] ?? rawCaseName;
if (!CASES.includes(caseName)) {
  console.error(`main.mjs: --case must be one of ${CASES.join(", ")} (aliases: ${Object.keys(CASE_ALIASES).join(", ")})`);
  process.exit(2);
}
const seed = parseInt(args["seed"] ?? "21627", 10);
const repoRoot = path.resolve(args["repo-root"] ?? ".");
const runDir = path.resolve(args["run-dir"] ?? "target/verification");
const classpathFile = path.resolve(args["classpath-file"] ?? "");
const pgEnvFile = path.resolve(args["pg-env-file"] ?? "");
const assetRoot = path.resolve(args["asset-root"] ?? "");
const caseTimeoutSec = parseInt(args["case-timeout"] ?? "300", 10);
for (const [name, value] of Object.entries({ classpathFile, pgEnvFile, assetRoot })) {
  if (!value) { console.error(`main.mjs: --${name} is required`); process.exit(2); }
}
const nodeVersion = process.versions.node;
if (!nodeVersion.startsWith("24.")) {
  console.error(`main.mjs: explicit Node v24.22.3 required (got ${nodeVersion})`);
  process.exit(2);
}

// Deterministic seed: recorded in meta.json and used only for bounded wait
// jitter (never for correctness). The suite itself is deterministic.
const rng = mulberry32(seed);
const jitter = (baseMs) => Math.round(baseMs * (0.9 + 0.2 * rng()));

// Watchdog: bounded case lifetime (coordinator directive). On breach, stop the
// run-owned processes and fail hard — never a skip.
const watchdog = setTimeout(async () => {
  console.error(`main.mjs: case ${caseName} exceeded ${caseTimeoutSec}s — aborting`);
  try { if (stub) await stub.close(); } catch { /* best effort */ }
  try { await server?.stop(); } catch { /* best effort */ }
  try { await browser?.close(); } catch { /* best effort */ }
  process.exit(2);
}, (caseTimeoutSec + 30) * 1000);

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

function mulberry32(a) {
  return function () {
    a |= 0; a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

// --- run ---------------------------------------------------------------------

const recorder = new Recorder(caseName, runDir);
const pg = new PgHarness(repoRoot);
let server = null;
let browser = null;
let stub = null; // M3 plant: the run-owned in-process fake Canvas stub (null elsewhere)

async function main() {
  // M3 (additive): tightly allowlisted IN-MEMORY per-run overlay. The producer
  // token and the fake-Canvas nonce are generated HERE, once per run, and flow
  // ONLY into the server process env (server.mjs extraEnv) — never argv, never
  // a file, never console, never a recorded detail. The plant case starts the
  // node:net fake Canvas stub BEFORE the JVM so the stub port can be passed in
  // the same overlay (server/m3-outbox.md §5/§6).
  // M4 (additive): the legacy (L) and guarded (M) parity cases need the SAME
  // in-memory producer token as ingest (postIngest Authorization header ONLY).
  const needsToken = caseName === "ingest" || caseName === "plant"
    || caseName === "legacy" || caseName === "guarded" || caseName === "m6-real"
    || caseName === "m7-impeccable" || caseName === "m7-folds"
    || caseName === "m7-new-tree" || caseName === "m7-open-conversation";
  const producerToken = needsToken ? crypto.randomBytes(32).toString("hex") : null;
  const extraEnv = {};
  if (needsToken) extraEnv.DF_INGEST_TOKEN = producerToken;
  // M4 (additive; e2e/m4-legacy.md §3 / e2e/m4-guarded.md §relay): both parity
  // cases run with the TWO independent synthetic switches enabled
  // (server/m4-contract.md §2 — absent = fail-closed disabled; ONLY "synthetic"
  // enables; neither enables the other). In memory ONLY — never argv, never a
  // file, never console, never a recorded detail. The main run must NOT set
  // DF_M4_NOW_SECONDS: the legacy frozen-clock phase restarts with an isolated
  // config via ServerProcess.restartWithExtraEnv (server.mjs relay).
  if (caseName === "legacy" || caseName === "guarded") {
    extraEnv.DF_M4_MANAGE = "synthetic";
    extraEnv.DF_M4_EXPLAIN = "synthetic";
  }
  // M5 (additive; e2e/m5-demo.md §2): the demo case runs ONLY with the explicit
  // isolated demo switch enabled (server/m5-demo.md §1 — absent = DISABLED
  // fail-closed; ONLY "synthetic" enables). In memory ONLY — never argv, never
  // a file, never console, never a recorded detail. The ONLY other cases that
  // set this key are M7's m7-folds ([M7-RESTORE-FOLDS]) and m7-new-tree
  // ([M7-NEW-TREE-WEBGL-20261226]) — the REAL Ana PICKER (see their own blocks
  // below); every other case runs against the frozen byte-identical default.
  // The demo case NEVER starts the M3 fake-Canvas stub:
  // the demo performs NO Canvas action (Canvas-side enforcement is the
  // independent BLOCKED N workstream; e2e/m5-demo.md §1). The mode-gate
  // negative control at the END of the demo case removes the key via
  // ServerProcess.restartWithExtraEnv("").
  if (caseName === "demo") {
    extraEnv.DF_DEMO_MODE = "synthetic";
  }
  // M6 REAL (additive; [M6-REOPEN-REAL-20261225] REAL-1/REAL-2 "guarded real
  // e2e harness"): the case runs with the in-memory producer token (above)
  // and the run-owned fake Canvas stub — fake external Canvas ONLY, NO real
  // Canvas actions, NO manage actions (REAL-2: the manage switch is NOT set
  // here). The fixture's exact frozen clock becomes the server clock (strict
  // synthetic decimal; server.mjs validation) BEFORE server start, for THIS
  // case only. DYNAMIC import of P's module: a pending
  // e2e/m6/real-fixture.mjs must NEVER gate startup of any other case.
  // In memory ONLY — never argv, never a file, never console, never recorded.
  if (caseName === "m6-real") {
    const { buildRealFixture } = await import("../m6/real-fixture.mjs");
    const fixture = buildRealFixture({ seed });
    if (typeof fixture?.frozenNowSeconds !== "number" || !Number.isFinite(fixture.frozenNowSeconds)) {
      throw new Error("main.mjs: m6-real fixture.frozenNowSeconds missing/invalid (P contract)");
    }
    extraEnv.DF_M4_NOW_SECONDS = String(fixture.frozenNowSeconds);
    stub = await startPlantStub();
    extraEnv.DF_M3_FAKE_CANVAS_PORT = String(stub.port);
    extraEnv.DF_M3_CANVAS_MODE = "synthetic";
    extraEnv.DF_M3_FAKE_CANVAS_NONCE = stub.nonce;
    extraEnv.DF_M3_CANVAS_TIMEOUT_MS = "10000";
  }
  // M7 IMPAECCABLE (additive; coordinator M7 registration): the canonical
  // m7-impeccable case is the m6-real ANALOG — clean stock, the EXACT same
  // server config as m6-real (in-memory producer token above, the run-owned
  // fake Canvas stub, and the fixture's exact frozen clock as the server
  // clock — strict synthetic decimal; server.mjs validation — for THIS case
  // only) PLUS the DF_M4_MANAGE synthetic switch (server/m4-contract.md §2 —
  // ONLY "synthetic" enables; DF_M4_EXPLAIN stays OFF), on the SAME run-owned
  // disposable PostgreSQL isolation (fresh per case; e2e/run). DYNAMIC import
  // of P's fixture module (same discipline as m6-real): a pending
  // e2e/m6/real-fixture.mjs must NEVER gate startup of any other case. The
  // sibling-owned case modules (selection-claims / usability / adaptive) are
  // likewise DYNAMIC-imported sequentially at dispatch. In memory ONLY — never
  // argv, never a file, never console, never recorded.
  if (caseName === "m7-impeccable") {
    const { buildRealFixture } = await import("../m6/real-fixture.mjs");
    const fixture = buildRealFixture({ seed });
    if (typeof fixture?.frozenNowSeconds !== "number" || !Number.isFinite(fixture.frozenNowSeconds)) {
      throw new Error("main.mjs: m7-impeccable fixture.frozenNowSeconds missing/invalid (P contract)");
    }
    extraEnv.DF_M4_NOW_SECONDS = String(fixture.frozenNowSeconds);
    extraEnv.DF_M4_MANAGE = "synthetic";
    stub = await startPlantStub();
    extraEnv.DF_M3_FAKE_CANVAS_PORT = String(stub.port);
    extraEnv.DF_M3_CANVAS_MODE = "synthetic";
    extraEnv.DF_M3_FAKE_CANVAS_NONCE = stub.nonce;
    extraEnv.DF_M3_CANVAS_TIMEOUT_MS = "10000";
  }
  // M7 FOLDS (additive; [M7-RESTORE-FOLDS] coordinator directive): the
  // guard-compatible SEPARATE canonical case m7-folds — fresh fixture stock on
  // the SAME run-owned disposable PostgreSQL isolation (fresh per case;
  // e2e/run). Isolation vars are the SAME as m6-real (in-memory producer token
  // above; the run-owned fake Canvas stub; the fixture's exact frozen clock as
  // the server clock — strict synthetic decimal; server.mjs validation — for
  // THIS case only) PLUS the DF_DEMO_MODE synthetic switch so the case can use
  // the ISOLATED ANA PICKER (server/m5-demo.md §1 — ONLY "synthetic" enables;
  // in memory ONLY — never argv, never a file, never console, never recorded).
  // NO manage switch: DF_M4_MANAGE stays ABSENT (fail-closed disabled; this
  // case performs NO manage actions). DYNAMIC import of P's fixture module
  // (same discipline as m6-real): a pending e2e/m6/real-fixture.mjs must NEVER
  // gate startup of any other case. The sibling-owned case module
  // e2e/m7/folds.mjs is likewise DYNAMIC-imported at dispatch.
  if (caseName === "m7-folds") {
    const { buildRealFixture } = await import("../m6/real-fixture.mjs");
    const fixture = buildRealFixture({ seed });
    if (typeof fixture?.frozenNowSeconds !== "number" || !Number.isFinite(fixture.frozenNowSeconds)) {
      throw new Error("main.mjs: m7-folds fixture.frozenNowSeconds missing/invalid (P contract)");
    }
    extraEnv.DF_M4_NOW_SECONDS = String(fixture.frozenNowSeconds);
    extraEnv.DF_DEMO_MODE = "synthetic";
    stub = await startPlantStub();
    extraEnv.DF_M3_FAKE_CANVAS_PORT = String(stub.port);
    extraEnv.DF_M3_CANVAS_MODE = "synthetic";
    extraEnv.DF_M3_FAKE_CANVAS_NONCE = stub.nonce;
    extraEnv.DF_M3_CANVAS_TIMEOUT_MS = "10000";
  }
  // M7 NEW-TREE (additive; [M7-NEW-TREE-WEBGL-20261226] coordinator directive):
  // the ADDITIVE canonical case m7-new-tree — an INDEPENDENT REAL synthetic
  // demo server EXACTLY like m7-folds: fresh frozen fixture stock on the SAME
  // run-owned disposable PostgreSQL isolation (fresh per case; e2e/run). The
  // isolation vars are EXACTLY m7-folds's (in-memory producer token above; the
  // run-owned fake Canvas stub; the fixture's exact frozen clock as the server
  // clock — strict synthetic decimal; server.mjs validation — for THIS case
  // only) INCLUDING the DF_DEMO_MODE synthetic switch for the REAL Ana PICKER
  // (server/m5-demo.md §1 — ONLY "synthetic" enables; in memory ONLY — never
  // argv, never a file, never console, never recorded).
  // NO manage switch: DF_M4_MANAGE stays ABSENT (fail-closed disabled; this
  // case performs NO manage actions). DYNAMIC import of P's fixture module
  // (same discipline as m6-real): a pending e2e/m6/real-fixture.mjs must NEVER
  // gate startup of any other case. The sibling-owned case module
  // e2e/m7/new-tree.mjs is likewise DYNAMIC-imported at dispatch.
  if (caseName === "m7-new-tree") {
    const { buildRealFixture } = await import("../m6/real-fixture.mjs");
    const fixture = buildRealFixture({ seed });
    if (typeof fixture?.frozenNowSeconds !== "number" || !Number.isFinite(fixture.frozenNowSeconds)) {
      throw new Error("main.mjs: m7-new-tree fixture.frozenNowSeconds missing/invalid (P contract)");
    }
    extraEnv.DF_M4_NOW_SECONDS = String(fixture.frozenNowSeconds);
    extraEnv.DF_DEMO_MODE = "synthetic";
    stub = await startPlantStub();
    extraEnv.DF_M3_FAKE_CANVAS_PORT = String(stub.port);
    extraEnv.DF_M3_CANVAS_MODE = "synthetic";
    extraEnv.DF_M3_FAKE_CANVAS_NONCE = stub.nonce;
    extraEnv.DF_M3_CANVAS_TIMEOUT_MS = "10000";
  }
  // M7 OPEN-CONVERSATION (additive; [M7-REOPEN-OPEN-CONVERSATION] coordinator
  // directive): the canonical case m7-open-conversation — ISOLATED REAL M2
  // SCALA STOCK like m7-impeccable: fresh frozen fixture stock on the SAME
  // run-owned disposable PostgreSQL isolation (fresh per case; e2e/run). The
  // isolation vars are the m7-impeccable set (in-memory producer token above;
  // the run-owned fake Canvas stub; the fixture's exact frozen clock as the
  // server clock — strict synthetic decimal; server.mjs validation — for THIS
  // case only) BUT the case STARTS NON-DEMO: DF_DEMO_MODE stays ABSENT at
  // start (server/m5-demo.md §1 — absent = DISABLED fail-closed). The
  // sibling-owned e2e/m7/open-config.mjs phase RESTARTS the server into
  // DF_DEMO_MODE=synthetic AT ITS END via the EXISTING
  // ServerProcess.restartWithExtraEnv interface (server.mjs: allowlisted
  // in-memory overlay key, same bound port, browsers reconnect; NEVER argv,
  // never a file, never console — no token leakage). NO other case is
  // affected. DYNAMIC import of P's fixture module (same discipline as
  // m6-real): a pending e2e/m6/real-fixture.mjs must NEVER gate startup of
  // any other case.
  if (caseName === "m7-open-conversation") {
    const { buildRealFixture } = await import("../m6/real-fixture.mjs");
    const fixture = buildRealFixture({ seed });
    if (typeof fixture?.frozenNowSeconds !== "number" || !Number.isFinite(fixture.frozenNowSeconds)) {
      throw new Error("main.mjs: m7-open-conversation fixture.frozenNowSeconds missing/invalid (P contract)");
    }
    extraEnv.DF_M4_NOW_SECONDS = String(fixture.frozenNowSeconds);
    extraEnv.DF_M4_MANAGE = "synthetic";
    stub = await startPlantStub();
    extraEnv.DF_M3_FAKE_CANVAS_PORT = String(stub.port);
    extraEnv.DF_M3_CANVAS_MODE = "synthetic";
    extraEnv.DF_M3_FAKE_CANVAS_NONCE = stub.nonce;
    extraEnv.DF_M3_CANVAS_TIMEOUT_MS = "10000";
  }
  if (caseName === "plant") {
    // M5-M draft2 (coordinator directive): the plant case additionally runs
    // with the M4 management switch so the NEW real M4 non-owner guarded
    // denial (plant-autoclaim-nonowner-manage-denied-m4) exercises the ACTUAL
    // management surface (guarded.mjs connectM4 precedent; the m4.manage
    // action must be ACTIONABLE for the notOwner denial to be the REAL
    // verdict). The m4.capabilities announcement is store-based (WsSession:
    // m2:m3:m4: prefix + both stores implemented) — the switch changes NO
    // other plant UI/protocol behavior. In memory ONLY — never argv, never a
    // file, never console, never a recorded detail. DF_M4_EXPLAIN stays OFF
    // (this id needs the manage family only).
    extraEnv.DF_M4_MANAGE = "synthetic";
    stub = await startPlantStub();
    extraEnv.DF_M3_FAKE_CANVAS_PORT = String(stub.port);
    extraEnv.DF_M3_CANVAS_MODE = "synthetic";
    extraEnv.DF_M3_FAKE_CANVAS_NONCE = stub.nonce;
    // 10000 ms per network phase (R1): wide enough for the two-creator
    // pending window (gated first reply + parallel privacy/claim probes) and
    // the crash window in the worker-crash scenario, bounded enough to keep
    // the timeout (~11 s) and unknown (~21 s) scenarios inside the 300 s case
    // budget (server/m3-outbox.md §5 range 100..120000).
    extraEnv.DF_M3_CANVAS_TIMEOUT_MS = "10000";
  }
  server = new ServerProcess({ classpathFile, pgEnvFile, assetRoot, logDir: path.join(runDir, "logs"), extraEnv });
  await server.start();
  browser = await launchBrowser();

  const contexts = [];
  try {
    switch (caseName) {
      case "claim-race": await caseClaimRace(contexts); break;
      case "claim-lifetime": await caseClaimLifetime(contexts); break;
      case "stale-owner": await caseStaleOwner(contexts); break;
      case "access": await caseAccess(contexts); break;
      case "m2-window": await caseM2Window(contexts); break;
      case "m2-zoom": await caseM2Zoom(contexts); break;
      case "m2-stream-recovery": await caseM2StreamRecovery(contexts); break;
      case "ingest":
        await runIngestCase({ server, pg, browser, contexts, recorder, repoRoot, producerToken });
        break;
      case "plant":
        await runPlantCase({ server, pg, browser, contexts, recorder, stub, producerToken });
        break;
      case "legacy":
        await runLegacyCase({ server, pg, browser, contexts, recorder, repoRoot, producerToken, runDir });
        break;
      case "guarded":
        await runGuardedCase({ server, pg, browser, contexts, recorder, repoRoot, producerToken });
        break;
      case "demo":
        await runDemoCase({ server, pg, browser, contexts, recorder });
        break;
      case "m6-real":
        await runM6Real({ server, pg, browser, contexts, recorder, repoRoot, producerToken, stub, seed, assetRoot, runDir });
        break;
      case "m7-impeccable": {
        // M7: DYNAMIC import — the sibling-owned modules must NEVER gate
        // startup of any other case (same discipline as m6-real's fixture
        // import). The modules own the 22 literal recorder.record calls
        // attested by e2e/run (CASE_MODULE maps the case to ALL THREE files).
        // SEQUENTIAL phases, EXACT same argument object for every phase:
        //   1. selection-claims — the 8 selection/claim ids;
        //   2. usability — ingests the M6 real fixture (list/inspector/copy/
        //      history/toolbar/mobile surfaces);
        //   3. adaptive — uses the ALREADY ingested state (zoom behavior).
        const m7Args = { server, pg, browser, contexts, recorder, runDir, stub, producerToken, seed, repoRoot, assetRoot };
        const { runSelectionClaims } = await import("../m7/selection-claims.mjs");
        await runSelectionClaims(m7Args);
        const { runUsability } = await import("../m7/usability.mjs");
        await runUsability(m7Args);
        const { runAdaptive } = await import("../m7/adaptive.mjs");
        await runAdaptive(m7Args);
        break;
      }
      case "m7-folds": {
        // M7 [M7-RESTORE-FOLDS]: DYNAMIC import — the sibling-owned folds
        // module must NEVER gate startup of any other case (same discipline
        // as m6-real's fixture import). The module owns the 9 literal
        // recorder.record calls attested by e2e/run (CASE_MODULE mapping).
        const { runFolds } = await import("../m7/folds.mjs");
        await runFolds({ server, pg, browser, contexts, recorder, runDir, stub, producerToken, seed, repoRoot, assetRoot });
        break;
      }
      case "m7-new-tree": {
        // M7 [M7-NEW-TREE-WEBGL-20261226]: DYNAMIC import — the sibling-owned
        // new-tree module must NEVER gate startup of any other case (same
        // discipline as m6-real's fixture import). The module owns the 7
        // literal recorder.record calls attested by e2e/run (CASE_MODULE
        // mapping). SAME args as runFolds.
        const { runNewTree } = await import("../m7/new-tree.mjs");
        await runNewTree({ server, pg, browser, contexts, recorder, runDir, stub, producerToken, seed, repoRoot, assetRoot });
        break;
      }
      case "m7-open-conversation": {
        // M7 [M7-REOPEN-OPEN-CONVERSATION]: DYNAMIC import — the sibling-owned
        // modules must NEVER gate startup of any other case (same discipline
        // as m6-real's fixture import). The modules own the 8 literal
        // recorder.record calls attested by e2e/run (CASE_MODULE maps the
        // case to BOTH files). SEQUENTIAL phases, EXACT same argument object:
        //   1. open-conversation (owner 6a85247e) — the 5 ids m7-open-root /
        //      m7-open-child-inherit / m7-open-child-own /
        //      m7-open-keyboard-mobile / m7-open-stale, against the NON-DEMO
        //      real M2 Scala stock;
        //   2. open-config (owner 11885f23) — the 3 ids m7-open-origin /
        //      m7-open-demo-map / m7-open-demo-unmapped; THAT module restarts
        //      the server into DF_DEMO_MODE=synthetic AT ITS END via the
        //      existing ServerProcess.restartWithExtraEnv interface (same
        //      bound port; in-memory allowlisted overlay ONLY — no token
        //      leakage).
        const openArgs = { server, pg, browser, contexts, recorder, runDir, repoRoot, producerToken };
        const { runOpenConversation } = await import("../m7/open-conversation.mjs");
        await runOpenConversation(openArgs);
        const { runOpenConfig } = await import("../m7/open-config.mjs");
        await runOpenConfig(openArgs);
        break;
      }
    }
  } finally {
    await closeContexts(contexts);
    try { await pg.dropBarrier(); } catch { /* barrier may never have been installed */ }
    if (stub) { try { await stub.close(); } catch { /* best effort */ } }
    await browser?.close().catch(() => {});
    await server?.stop().catch(() => {});
    clearTimeout(watchdog);
  }

  const summary = recorder.writeOutputs();
  console.log(`main.mjs: case=${caseName} observations=${summary.total} failed=${summary.failed}`);
  process.exit(summary.failed === 0 ? 0 : 1);
}

// --- shared flows --------------------------------------------------------------

async function workerContext(contexts, actor) {
  const context = await makeContext(browser, server, actor);
  contexts.push(context);
  return context;
}

async function badgeIs(page, expectedRev, expectedOwner) {
  return waitUntil(async () => {
    const badge = await badgeOf(page);
    if (!badge) return false;
    return badge.rev === expectedRev && (badge.owner ?? "") === expectedOwner;
  }, `badge rev=${expectedRev} owner='${expectedOwner}'`, { timeoutMs: jitter(20000) });
}

/**
 * M7 F4 single-shot control probe (claims-test-fix.md §7 discipline): the
 * ownership-aware action group keeps every frozen button MOUNTED and toggles
 * hidden+disabled when the action is not the valid one. A probe NEVER waits
 * on a control the contract says must be hidden — one read, no polling, no
 * forced state, no click. `mounted:false` also satisfies absence (the group
 * keeps buttons mounted today; tolerated defensively, never waited for).
 */
async function controlProbe(page, action) {
  return page.evaluate((act) => {
    const el = document.querySelector(`[data-action="${act}"]`);
    if (!el) return { mounted: false };
    const r = el.getBoundingClientRect();
    return {
      mounted: true,
      hidden: el.hidden === true || el.hasAttribute("hidden"),
      disabled: el.disabled === true,
      laidOut: r.width > 0 && r.height > 0,
    };
  }, action);
}

/** hidden+disabled (or absent) is the contract fact; visible+enabled+laid-out
 *  is the positive fact. */
const controlHidden = (p) => !p.mounted || (p.hidden && p.disabled);
const controlUsable = (p) => p.mounted && !p.hidden && !p.disabled && p.laidOut;

/** M7 F4 refresh-hint probe: the hint is visible ONLY for a stale pin whose
 *  ownership would otherwise be actionable (honest next step — never a false
 *  cause, never on a view-only teammate row). One read, no wait. */
async function refreshHintProbe(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-m7-refresh-hint]");
    if (!el) return { mounted: false };
    return {
      mounted: true,
      hidden: el.hidden === true || el.hasAttribute("hidden"),
      text: (el.textContent ?? "").trim(),
    };
  });
}
const hintShown = (h) => h.mounted && !h.hidden && h.text.length > 0;
const hintHidden = (h) => !h.mounted || h.hidden || h.text.length === 0;

/** Raw protocol session for a synthetic actor (real cookie, real upgrade). */
let harnessClientCounter = 0;
async function rawSession(actor, { unauthenticated = false, origin } = {}) {
  harnessClientCounter += 1;
  let cookie;
  if (!unauthenticated) {
    const login = await loginCookieValue(actor);
    cookie = `df_session=${login}`;
  }
  const client = await RawWsClient.connect({
    port: server.port,
    origin: origin ?? server.origin,
    cookie,
  });
  if (unauthenticated) return { client };
  client.sendText(frameHello(`harness-${actor}-${harnessClientCounter}`));
  const welcome = JSON.parse(await client.nextText(
    (f) => f.type === "welcome" && f.actor === actor, jitter(10000)));
  return { client, welcome };
}

const cookieCache = new Map();
async function loginCookieValue(actor) {
  if (cookieCache.has(actor)) return cookieCache.get(actor);
  const res = await fetch(`${server.origin}/dark-forest/test-session`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Origin: server.origin },
    body: JSON.stringify({ actor }),
  });
  if (res.status !== 200) throw new Error(`test-session ${actor} failed: HTTP ${res.status}`);
  const setCookie = res.headers.getSetCookie?.() ?? [];
  const header = setCookie.find((c) => c.startsWith("df_session="));
  if (!header) throw new Error("no df_session cookie");
  const value = header.split(";")[0].slice("df_session=".length);
  cookieCache.set(actor, value);
  return value;
}

/** Submit a claim/release through a raw session and await the result frame. */
/**
 * Submit a command frame and wait for its reply. Command intents reply with a
 * `result` frame; a history intent replies with a `history` frame (server
 * NEVER answers a HistoryRequested with a result) — pass expectType accordingly
 * (observed 2026-12-23, first live run: the result-only predicate starved the
 * maple-history probe into a nextText timeout).
 */
async function rawSubmit(client, commandId, intent, conversationId, { expectType = "result" } = {}) {
  client.sendText(frameCommand(commandId, null, intent));
  const text = await client.nextText(
    (f) => f.type === expectType && f.commandId === commandId, jitter(15000));
  return JSON.parse(text);
}

/**
 * dispose+mount through the PRODUCTION HMR boundary (browser/web/main.js
 * exports): the real UiState save/restore, reconnect and lookupReceipt path —
 * no test-only hooks involved. Returns a promise (errors surface to the case).
 */
function remountViaShim(page) {
  return page.evaluate(async () => {
    const shim = await import("/dark-forest/main.js");
    const root = document.getElementById("dark-forest-root");
    shim.dispose(root);
    shim.mount(root);
  });
}

/**
 * Page-level WebSocket interceptor, installed via addInitScript BEFORE the tab
 * first navigates so it wraps EVERY WebSocket the app creates (the current
 * socket and every remount reconnect). While `window.__dfHoldResults` is true
 * it holds — never delivers — server `result` frames for one conversation: a
 * deterministic stand-in for "the server COMMITTED the receipt but the client
 * never received the result." The held frame is dropped when the socket is
 * torn down; the still-outstanding command is recovered by lookupReceipt on the
 * reconnect. `receipt` frames (lookupReceipt answers) and all window frames are
 * never held. Mirrors the user directive: real WebSocket delivery delayed past
 * disconnect, then lookupReceipt consumption proven independently.
 */
function holdResultInitScript(convId) {
  return {
    content:
      "window.__dfHoldResults = false;\n" +
      `window.__dfHoldConvId = ${JSON.stringify(convId)};\n` +
      "window.__dfHeldFrames = [];\n" +
      "(() => {\n" +
      "  const Real = window.WebSocket;\n" +
      "  window.WebSocket = new Proxy(Real, {\n" +
      "    construct(target, args) {\n" +
      "      const ws = new target(...args);\n" +
      "      let inner = null;\n" +
      "      let added = false;\n" +
      "      Object.defineProperty(ws, 'onmessage', {\n" +
      "        configurable: true,\n" +
      "        get() { return inner; },\n" +
      "        set(handler) {\n" +
      "          inner = handler;\n" +
      "          if (added) return;\n" +
      "          added = true;\n" +
      "          ws.addEventListener('message', (event) => {\n" +
      "            if (window.__dfHoldResults && typeof event.data === 'string') {\n" +
      "              try {\n" +
      "                const obj = JSON.parse(event.data);\n" +
      "                if (obj && obj.type === 'result' &&\n" +
      "                    (window.__dfHoldConvId == null || obj.conversationId === window.__dfHoldConvId)) {\n" +
      "                  window.__dfHeldFrames.push({ type: obj.type, commandId: obj.commandId,\n" +
      "                    conversationId: obj.conversationId, outcome: obj.outcome });\n" +
      "                  return; // held: the app never sees this frame\n" +
      "                }\n" +
      "              } catch (e) { /* not JSON / not ours: deliver */ }\n" +
      "            }\n" +
      "            if (typeof inner === 'function') inner.call(ws, event);\n" +
      "          });\n" +
      "        },\n" +
      "      });\n" +
      "      return ws;\n" +
      "    },\n" +
      "  });\n" +
      "})();\n",
  };
}

// --- case: claim-race ------------------------------------------------------------

async function caseClaimRace(contexts) {
  await pg.installBarrier();

  const anaCtx = await workerContext(contexts, "ana");
  const benCtx = await workerContext(contexts, "ben");
  const anaPage = await openApp(anaCtx, server);
  const benPage = await openApp(benCtx, server);

  // Baseline: free at revision 7 in both browsers and SQL.
  await badgeIs(anaPage, "7", "");
  await badgeIs(benPage, "7", "");
  const baseline = await pg.conversationRow(TARGET);
  recorder.record("race-baseline-free-rev7", baseline[0] === "" && baseline[1] === "7",
    `sql row owner='${baseline[0]}' rev=${baseline[1]}`);

  // Label + WebGL on the real selected card (ana, after her selection below).
  const label = await actionLabel(anaPage, "claim");
  recorder.record("claim-label-darkforest", label === "Claim in DarkForest",
    `claim button label='${label}'`);

  // ---- Phase A: deterministic concurrent race, Ana's update held open ----
  const holder = await pg.openBarrierHolder();
  await selectNode(anaPage, TARGET);
  await clickAction(anaPage, "claim");

  // Ana's submit is inside the test-only trigger, holding the row lock.
  const anaBackend = await pg.waitForBackends("ana-update-blocked",
    (r) => r[4].includes("UPDATE conversations") && r[2] === "Lock");
  const anaPid = parseInt(anaBackend[0][0], 10);

  // Ben submits while Ana holds the row lock: he must be observed WAITING.
  await selectNode(benPage, TARGET);
  await clickAction(benPage, "claim");
  const benBackend = await pg.waitForBackends("ben-rowlock-wait",
    (r) => r[4].includes("FOR UPDATE") && r[4].includes("conversations") && r[0] !== String(anaPid));
  const benPid = parseInt(benBackend[0][0], 10);
  const blockers = await pg.blockingPids(benPid);
  const blockedEvidence = blockers.includes(anaPid);
  recorder.record("race-commit-blocking-evidence", blockedEvidence,
    `pg_blocking_pids(${benPid})=[${blockers.join(",")}] expected to include ${anaPid}`);

  // Let Ana's transaction commit.
  await holder.release();

  // One winner at revision 8; both browsers see owner ana.
  await badgeIs(anaPage, "8", "ana");
  await badgeIs(benPage, "8", "ana");
  const anaNotice = await noticeText(anaPage);
  const benNotice = await noticeText(benPage);
  const rowAfterA = await pg.conversationRow(TARGET);
  recorder.record("race-commit-single-winner",
    rowAfterA[0] === "ana" && rowAfterA[1] === "8" && /claimed/i.test(anaNotice),
    `sql owner='${rowAfterA[0]}' rev=${rowAfterA[1]}; ana notice='${anaNotice}'; ben notice='${benNotice}'`);
  recorder.record("race-commit-both-see-owner-rev8",
    (await badgeOf(anaPage))?.owner === "ana" && (await badgeOf(benPage))?.owner === "ana",
    "both browsers show owner ana at rev 8");

  // Ben actually SEES the conflict (visible refusal, owner shown, draft kept —
  // the notice is the explicit-action requirement of browser/contract.md §4.2)
  // and can still read the authorized history of the conversation.
  // Ben's conflict NOTICE comes from his result frame while his badge comes
  // from a patch — poll for the notice instead of assuming frame order.
  await waitUntil(async () => /someone else claimed/i.test(await noticeText(benPage)),
    "ben sees the visible conflict notice", { timeoutMs: jitter(15000) });
  const benConflictNotice = await noticeText(benPage);
  // M7 F13 (additive, same frozen id): the conflict notice must ALSO carry
  // the actionable "Refresh selection" re-pin hint (Model.outcomeNotice),
  // the notice element must be REAL visible, in-viewport and UNCLIPPED, and
  // after the response settles the existing Refresh selection control must
  // be visible/enabled with its exact label. One real case screenshot under
  // runDir (page pixels only — no tokens/cookies; sanitized measurements
  // recorded in the detail). No new real actions: read-only probes + one
  // screenshot; every prior assertion and the race/barrier/SQL checks below
  // are untouched.
  const benRefreshHint = /refresh selection/i.test(benConflictNotice);
  await benPage.waitForTimeout(300); // bounded settle after the result frame
  const noticeGeom = await benPage.evaluate(() => {
    const el = document.querySelector(".notice:not(.m2-notice)");
    if (!el) return null;
    const r = el.getBoundingClientRect();
    const style = getComputedStyle(el);
    return {
      visible: r.width > 0 && r.height > 0
        && !el.hasAttribute("hidden")
        && style.display !== "none" && style.visibility !== "hidden",
      inViewport: r.top >= 0 && r.bottom <= window.innerHeight
        && r.left >= 0 && r.right <= window.innerWidth,
      unclipped: el.scrollWidth <= el.clientWidth + 1
        && el.scrollHeight <= el.clientHeight + 1,
      rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) },
      viewport: { w: window.innerWidth, h: window.innerHeight },
    };
  });
  const noticeGeomOk = !!noticeGeom && noticeGeom.visible && noticeGeom.inViewport
    && noticeGeom.unclipped;
  const refreshCtl = await benPage.evaluate(() => {
    const el = document.querySelector('[data-action="refresh-selection"]');
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return {
      visible: r.width > 0 && r.height > 0 && !el.hasAttribute("hidden")
        && getComputedStyle(el).display !== "none" && getComputedStyle(el).visibility !== "hidden",
      enabled: !el.disabled,
      label: (el.textContent ?? "").trim(),
    };
  });
  const refreshCtlOk = !!refreshCtl && refreshCtl.visible && refreshCtl.enabled
    && refreshCtl.label === "Refresh selection";
  let f13Shot = "screenshot unavailable";
  try {
    const shotPath = path.join(runDir, "m7-conflict-ben.png");
    fs.writeFileSync(shotPath, await benPage.screenshot({ fullPage: false }));
    f13Shot = `screenshot=${shotPath}`;
  } catch (err) {
    f13Shot = `screenshot unavailable: ${String(err?.message ?? err).slice(0, 80)}`;
  }
  recorder.record("race-commit-ben-conflict-visible",
    /someone else claimed/i.test(benConflictNotice)
      && benRefreshHint && noticeGeomOk && refreshCtlOk,
    `ben notice='${benConflictNotice}' refreshHint=${benRefreshHint} ` +
    `noticeGeom=${JSON.stringify(noticeGeom)} noticeGeomOk=${noticeGeomOk} ` +
    `refreshCtl=${JSON.stringify(refreshCtl)} refreshCtlOk=${refreshCtlOk} ${f13Shot}`);
  await waitUntil(async () => (await historyRowCount(benPage)) === 3,
    "ben sees the 3 authorized history rows after the conflict",
    { timeoutMs: jitter(15000) });
  recorder.record("race-commit-ben-authorized-history", true,
    "ben (Claim grant, losing the race) still reads the full synthetic history");

  const auditA = await pg.auditRows();
  const journalA = await pg.journalRows();
  const receiptsAna = await pg.receiptRows("ana");
  const receiptsBen = await pg.receiptRows("ben");
  const auditOk = auditA.length === 2
    && auditA[0][0] === "ana" && auditA[0][3] === "claimed" && auditA[0][4] === "7" && auditA[0][5] === "8"
    && auditA[1][0] === "ben" && auditA[1][3] === "conflict" && auditA[1][4] === "8" && auditA[1][5] === "8";
  const journalOk = journalA.length === 1
    && journalA[0][0] === TARGET && journalA[0][1] === "claim"
    && journalA[0][2] === "7" && journalA[0][3] === "8" && journalA[0][4] === "ana";
  const receiptsOk = receiptsAna.length === 1 && receiptsAna[0][1] === "claimed" && receiptsAna[0][3] === "8"
    && receiptsBen.length === 1 && receiptsBen[0][1] === "conflict" && receiptsBen[0][3] === "8";
  recorder.record("race-commit-sql-audit-journal-receipts", auditOk && journalOk && receiptsOk,
    `audit=${JSON.stringify(auditA)} journal=${JSON.stringify(journalA)} ` +
    `receipts(ana)=${JSON.stringify(receiptsAna)} receipts(ben)=${JSON.stringify(receiptsBen)}`);

  const unrelatedA = await pg.conversationRow(OTHER_OAK);
  const mapleA = await pg.conversationRow(MAPLE_CONV);
  recorder.record("race-commit-unrelated-unchanged",
    unrelatedA[0] === "" && unrelatedA[1] === "0" && mapleA[0] === "" && mapleA[1] === "0",
    `otherOak='${JSON.stringify(unrelatedA)}' maple='${JSON.stringify(mapleA)}'`);

  // Real WebGL2 nonblank rendered card (ana's selection is live).
  try {
    const gl = await webglCardCheck(anaPage);
    recorder.record("webgl2-nonblank-card", true,
      `distinct=${gl.distinct} ${gl.width}x${gl.height} top=${JSON.stringify(gl.top)}`);
  } catch (err) {
    await recorder.failWithDiagnostics("webgl2-nonblank-card", String(err), [anaPage]);
  }

  // ---- Phase B: same race, harness aborts Ana's transaction; Ben wins ----
  // Ana explicitly releases (refresh recaptures rev 8, then release -> 9 free).
  await clickAction(anaPage, "refresh-selection");
  await clickAction(anaPage, "release");
  await badgeIs(anaPage, "9", "");
  await badgeIs(benPage, "9", "");

  const holder2 = await pg.openBarrierHolder();
  await clickAction(anaPage, "refresh-selection"); // pin 9
  await clickAction(anaPage, "claim");             // blocked in the trigger
  const anaBackend2 = await pg.waitForBackends("ana-update-blocked-2",
    (r) => r[4].includes("UPDATE conversations") && r[2] === "Lock");
  const anaPid2 = parseInt(anaBackend2[0][0], 10);

  await clickAction(benPage, "refresh-selection"); // pin 9
  await clickAction(benPage, "claim");             // blocked on Ana's row lock
  const benBackend2 = await pg.waitForBackends("ben-rowlock-wait-2",
    (r) => r[4].includes("FOR UPDATE") && r[4].includes("conversations") && r[0] !== String(anaPid2));
  const benPid2 = parseInt(benBackend2[0][0], 10);

  // Blocking evidence BEFORE the abort, exactly as in the commit phase: Ben's
  // waiting backend is blocked by Ana's holding backend.
  const blockers2 = await pg.blockingPids(benPid2);
  recorder.record("race-rollback-blocking-evidence", blockers2.includes(anaPid2),
    `pg_blocking_pids(${benPid2})=[${blockers2.join(",")}] expected to include ${anaPid2}`);

  // DB harness abort: kill Ana's backend; her transaction rolls back.
  const terminated = await pg.terminateBackend(anaPid2);
  recorder.record("race-rollback-abort-evidence", terminated,
    `pg_terminate_backend(${anaPid2})=${terminated}`);
  // Release the barrier so Ben's winning UPDATE is not held by the trigger.
  await holder2.release();

  await badgeIs(benPage, "10", "ben");
  const rowAfterB = await pg.conversationRow(TARGET);
  recorder.record("race-rollback-ben-wins",
    rowAfterB[0] === "ben" && rowAfterB[1] === "10",
    `sql owner='${rowAfterB[0]}' rev=${rowAfterB[1]}`);

  // Ana's socket was terminated mid-command: the client reconnects (fresh
  // auth), looks up its unsettled command (receiptMissing — the aborted
  // transaction recorded nothing) and converges on Ben's ownership.
  await waitUntil(async () => {
    if ((await connectionState(anaPage)) !== "connected") return false;
    const badge = await badgeOf(anaPage);
    return badge?.owner === "ben" && badge?.rev === "10";
  }, "ana reconnects and sees owner ben rev 10", { timeoutMs: jitter(40000) });
  recorder.record("race-rollback-ana-reconnects", true,
    "ana reconnected after server-side close and shows owner ben rev 10");

  const auditB = await pg.auditRows();
  const journalB = await pg.journalRows();
  const headB = await pg.head();
  // Every DECIDED command is audited, including refusals and the explicit
  // release: ana claimed(7->8), ben conflict(8->8), ana released(8->9),
  // ben claimed(9->10) — four rows. Ana's ABORTED claim left no audit row.
  const auditOkB = auditB.length === 4
    && auditB[0][0] === "ana" && auditB[0][3] === "claimed" && auditB[0][4] === "7" && auditB[0][5] === "8"
    && auditB[1][0] === "ben" && auditB[1][3] === "conflict" && auditB[1][4] === "8" && auditB[1][5] === "8"
    && auditB[2][0] === "ana" && auditB[2][3] === "released" && auditB[2][4] === "8" && auditB[2][5] === "9"
    && auditB[3][0] === "ben" && auditB[3][3] === "claimed" && auditB[3][4] === "9" && auditB[3][5] === "10"
    && auditB.filter((r) => r[0] === "ana").length === 2;
  const journalOkB = journalB.length === 3
    && journalB[0][1] === "claim" && journalB[0][2] === "7" && journalB[0][3] === "8" && journalB[0][4] === "ana"
    && journalB[1][1] === "release" && journalB[1][2] === "8" && journalB[1][3] === "9"
    && journalB[2][1] === "claim" && journalB[2][2] === "9" && journalB[2][3] === "10" && journalB[2][4] === "ben";
  const unrelatedB = await pg.conversationRow(OTHER_OAK);
  recorder.record("race-rollback-sql", auditOkB && journalOkB && headB === 3
      && unrelatedB[0] === "" && unrelatedB[1] === "0",
    `audit=${JSON.stringify(auditB)} journal=${JSON.stringify(journalB)} head=${headB} ` +
    `otherOak='${JSON.stringify(unrelatedB)}'`);
}

// --- case: claim-lifetime ---------------------------------------------------------

async function caseClaimLifetime(contexts) {
  const anaCtx = await workerContext(contexts, "ana");
  const benCtx = await workerContext(contexts, "ben");
  const anaPage = await openApp(anaCtx, server);
  const benPage = await openApp(benCtx, server);

  // Ana claims; both see owner ana at rev 8.
  await selectNode(anaPage, TARGET);
  await clickAction(anaPage, "claim");
  await badgeIs(anaPage, "8", "ana");
  await badgeIs(benPage, "8", "ana");

  // Close the owner's tabs; let time pass (no lease exists — a claim lasts
  // until explicit release); restart the APP (not the DB) from the same classes.
  await anaPage.close();
  await new Promise((r) => setTimeout(r, 2500 + jitter(500)));
  await server.restart();

  // Ben's socket dies with the restart; the client reconnects with fresh
  // authorization (the synthetic session persists in PG across app restarts).
  await waitUntil(async () => (await connectionState(benPage)) === "connected",
    "ben reconnects after app restart", { timeoutMs: jitter(40000) });
  await badgeIs(benPage, "8", "ana");

  // Ana reopens in the same context (cookie still valid — reauth by session).
  const anaPage2 = await openApp(anaCtx, server);
  // The refresh/release controls need a live selection (a fresh mount restores
  // none — the closed tab's page teardown never ran the HMR dispose save).
  await selectNode(anaPage2, TARGET);
  await badgeIs(anaPage2, "8", "ana");
  const rowAfterRestart = await pg.conversationRow(TARGET);
  recorder.record("lifetime-owner-persists-restart",
    rowAfterRestart[0] === "ana" && rowAfterRestart[1] === "8",
    `sql owner='${rowAfterRestart[0]}' rev=${rowAfterRestart[1]} after app restart`);
  recorder.record("lifetime-reconnect-reauth", true,
    "ben auto-reconnected and ana reopened with the surviving synthetic session; both show owner ana rev 8");

  // Foreign release denied: Ben (not the owner) cannot release. M7 F4: the
  // teammate's Release is HIDDEN+DISABLED (no hidden invalid button is ever
  // clicked); the refusal is proven at the SERVER boundary over ben's REAL
  // raw WS session (real cookie, real upgrade — the same synthetic-identity
  // machinery as the access case; the server re-checks every command). His
  // Refresh (valid: a selection exists) is driven first, exactly as before.
  const journalBefore = (await pg.journalRows()).length;
  await selectNode(benPage, TARGET); // pins rev 8 (owner ana)
  await clickAction(benPage, "refresh-selection"); // valid action — re-pin, no mutation
  await badgeIs(benPage, "8", "ana"); // precise live teammate badge (read intact)
  const benClaim = await controlProbe(benPage, "claim");
  const benRelease = await controlProbe(benPage, "release");
  const benRefresh = await controlProbe(benPage, "refresh-selection");
  const benHint = await refreshHintProbe(benPage); // fresh pin + view-only -> no hint
  // The refusal over ben's REAL raw session: ReleaseClaim at his pinned rev 8
  // while owner ana holds rev 8 -> server notOwner; the owner is NEVER
  // disclosed to a non-owner (resultFrame: NotOwner carries owner null).
  const benRaw = await rawSession("ben");
  const benReleaseResult = await rawSubmit(
    benRaw.client, "harness-ben-foreign-release", frameRelease(TARGET, 8), TARGET);
  benRaw.client.close();
  const rowForeign = await pg.conversationRow(TARGET);
  const journalAfter = await pg.journalRows();
  const auditForeign = await pg.auditRows();
  const foreignOk = rowForeign[0] === "ana" && rowForeign[1] === "8"
    && journalAfter.length === journalBefore
    && auditForeign.some((r) => r[0] === "ben" && r[3] === "notOwner" && r[4] === "8" && r[5] === "8")
    && benReleaseResult.type === "result"
    && benReleaseResult.outcome === "notOwner"
    && benReleaseResult.observed?.owner === null // owner never disclosed
    && String(benReleaseResult.observed?.claimRev) === "8"
    && controlHidden(benClaim) && controlHidden(benRelease) && controlUsable(benRefresh)
    && hintHidden(benHint);
  recorder.record("lifetime-foreign-release-denied", foreignOk,
    `sql owner='${rowForeign[0]}' rev=${rowForeign[1]}; journal ${journalBefore}->${journalAfter.length}; ` +
    `audit notOwner rows=${auditForeign.filter((r) => r[3] === "notOwner").length}; ` +
    `rawOutcome=${benReleaseResult.outcome}; rawObserved=${JSON.stringify(benReleaseResult.observed ?? null)}; ` +
    `benControls claim=${JSON.stringify(benClaim)} release=${JSON.stringify(benRelease)} ` +
    `refresh=${JSON.stringify(benRefresh)} hint=${JSON.stringify(benHint)}; ` +
    `uiNotice=unreachable-by-contract (teammate Release hidden+disabled — refusal proven server-side)`);

  // Explicit owner release, then Ben reclaims.
  await clickAction(anaPage2, "refresh-selection"); // pin 8
  await clickAction(anaPage2, "release");
  await badgeIs(anaPage2, "9", "");
  await badgeIs(benPage, "9", "");

  await clickAction(benPage, "refresh-selection"); // pin 9
  await clickAction(benPage, "claim");
  await badgeIs(benPage, "10", "ben");
  await badgeIs(anaPage2, "10", "ben");
  const rowFinal = await pg.conversationRow(TARGET);
  recorder.record("lifetime-release-then-reclaim",
    rowFinal[0] === "ben" && rowFinal[1] === "10",
    `sql owner='${rowFinal[0]}' rev=${rowFinal[1]}`);
  recorder.record("lifetime-both-see-new-owner", true,
    "both browsers show owner ben rev 10 after the explicit release/reclaim cycle");

  try {
    const gl = await webglCardCheck(benPage);
    recorder.record("webgl2-nonblank-card", true,
      `distinct=${gl.distinct} ${gl.width}x${gl.height} top=${JSON.stringify(gl.top)}`);
  } catch (err) {
    await recorder.failWithDiagnostics("webgl2-nonblank-card", String(err), [benPage]);
  }
}

// --- case: stale-owner ----------------------------------------------------------------

async function caseStaleOwner(contexts) {
  const anaCtx = await workerContext(contexts, "ana");

  // tab2 drives the ownership lifecycle; tab1 is the OLD tab that holds a
  // stale pin. Ana first claims (7 -> 8): she OWNS the conversation at rev 8.
  const tab2 = await openApp(anaCtx, server);
  await selectNode(tab2, TARGET);              // pin 7 (free)
  await clickAction(tab2, "claim");            // 7 -> 8, owner ana
  await badgeIs(tab2, "8", "ana");

  // The old tab selects while Ana owns at revision 8: it pins revision 8.
  // The result-frame interceptor is installed BEFORE first navigation so it
  // wraps this tab's socket and every later remount reconnect.
  const tab1 = await openApp(anaCtx, server, { initScript: holdResultInitScript(TARGET) });
  await selectNode(tab1, TARGET);

  // release / reclaim / change-back, driven by tab2.
  await clickAction(tab2, "refresh-selection"); // pin 8
  await clickAction(tab2, "release");           // 8 -> 9 free
  await badgeIs(tab2, "9", "");
  await clickAction(tab2, "refresh-selection"); // pin 9
  await clickAction(tab2, "claim");             // 9 -> 10 owner ana (change-back)
  await badgeIs(tab2, "10", "ana");

  // tab1 converges on the badge via patches but keeps its pinned revision 8.
  await badgeIs(tab1, "10", "ana");
  const summary = await inspectorSummary(tab1);
  recorder.record("stale-pinned-revision", /observed revision 8/.test(summary),
    `tab1 inspector summary='${summary}' (badge is at 10; the stale pin stays 8 — ` +
    "the revision at which Ana owned, before release/reclaim)");

  // The stale tab's Release carries the pinned revision 8 while the current
  // revision is 10. M7 F4: a stale pin hides BOTH mutations (Refresh-only
  // ladder — honest next step, never a silent re-pin), so the Release button
  // is NEVER clicked and the stale pin is NEVER refreshed before the
  // negative: the refusal is proven at the SERVER boundary over ana's REAL
  // raw WS session at the stale rev 8 (fresh authorized view: owner shown,
  // revision untouched — a genuine Conflict, the frozen /someone else
  // claimed/ notice family is unreachable by contract without a button).
  const rowBefore = await pg.conversationRow(TARGET);
  await badgeIs(tab1, "10", "ana"); // precise live badge (converged via patches)
  const tab1Claim = await controlProbe(tab1, "claim");
  const tab1Release = await controlProbe(tab1, "release");
  const tab1Refresh = await controlProbe(tab1, "refresh-selection");
  const tab1Hint = await refreshHintProbe(tab1); // stale + actionable -> hint shown
  const journalBeforeStale = (await pg.journalRows()).length;
  const auditBeforeStale = await pg.auditRows();
  const staleRaw = await rawSession("ana");
  const staleResult = await rawSubmit(
    staleRaw.client, "harness-ana-stale-release", frameRelease(TARGET, 8), TARGET);
  staleRaw.client.close();
  await badgeIs(tab1, "10", "ana");
  const rowAfter = await pg.conversationRow(TARGET);
  const journalAfterStale = (await pg.journalRows()).length;
  const auditAfterStale = await pg.auditRows();
  const staleConflictBefore = auditBeforeStale.filter((r) => r[3] === "conflict").length;
  const staleConflictAfter = auditAfterStale.filter((r) => r[3] === "conflict").length;
  const staleOk = rowBefore[0] === "ana" && rowBefore[1] === "10"
    && rowAfter[0] === "ana" && rowAfter[1] === "10"
    && journalAfterStale === journalBeforeStale // NoChange refusal: no journal
    && staleResult.type === "result"
    && staleResult.outcome === "conflict"
    && staleResult.observed?.owner === "ana" // current owner IS shown (to ana)
    && String(staleResult.observed?.claimRev) === "10"
    && staleConflictAfter === staleConflictBefore + 1
    && auditAfterStale.some((r) => r[0] === "ana" && r[1] === TARGET
      && r[3] === "conflict" && r[4] === "10" && r[5] === "10")
    && controlHidden(tab1Claim) && controlHidden(tab1Release) && controlUsable(tab1Refresh)
    && hintShown(tab1Hint);
  recorder.record("stale-release-rejected", staleOk,
    `row before='${JSON.stringify(rowBefore)}' after='${JSON.stringify(rowAfter)}' (stale release at pinned rev 8); ` +
    `journal ${journalBeforeStale}->${journalAfterStale}; ` +
    `rawOutcome=${staleResult.outcome}; rawObserved=${JSON.stringify(staleResult.observed ?? null)}; ` +
    `auditConflictDelta=${staleConflictAfter - staleConflictBefore}; ` +
    `tab1Controls claim=${JSON.stringify(tab1Claim)} release=${JSON.stringify(tab1Release)} ` +
    `refresh=${JSON.stringify(tab1Refresh)} hint=${JSON.stringify(tab1Hint)}; ` +
    `uiNotice=unreachable-by-contract (stale-pin Release hidden+disabled — Refresh-only ladder)`);

  // Protocol-level historical receipt fidelity: Ana's FIRST claim receipt
  // (recorded at rev 8) is still faithfully replayed by the real server and
  // is older than the live state (rev 10). A Claimed receipt records the
  // owner (executor C's receipt fix): owner must be ana, never null-leak-free.
  const anaReceipts = await pg.receiptRows("ana");
  const historical = anaReceipts.find((r) => r[3] === "8");
  if (!historical) {
    recorder.record("stale-historical-receipt-faithful", false,
      `no rev-8 receipt found among ${JSON.stringify(anaReceipts)}`);
  } else {
    const [cmdOld] = historical;
    const { client } = await rawSession("ana");
    client.sendText(frameLookupReceipt(cmdOld));
    const text = await client.nextText(
      (f) => f.type === "receipt" && f.commandId === cmdOld, jitter(15000));
    client.close();
    const frame = JSON.parse(text);
    const historicalOlder = BigInt(frame.observed.claimRev) < BigInt("10");
    recorder.record("stale-historical-receipt-faithful",
      historicalOlder && frame.outcome === "claimed" && frame.observed.owner === "ana",
      `receipt=${JSON.stringify(frame)} — historical rev ${frame.observed.claimRev} < live 10; ` +
      "Claimed receipts record the acting owner (executor C fix)");
  }

  // ---- the REAL UI receives a delayed historical receipt -------------------
  // Deterministic receipt loss — no renderer blocking, no frame-order race.
  // A page-level WebSocket interceptor (installed via addInitScript BEFORE this
  // tab first navigated) holds the release's result frame, so the client never
  // delivers it to the app: the exact "server committed the receipt but the
  // client never received the result" loss the lookupReceipt path exists for.
  // tab1 issues a legitimate Release (pinned 10, owner ana) held open in the
  // test-only trigger; the barrier releases so the release COMMITS (receipt:
  // released rev 11 — the conversation becomes FREE) and its result frame is
  // intercepted (held, never delivered). BEN (a distinct real browser on a
  // distinct socket) then reclaims the freed conversation (11 -> 12): the LIVE
  // owner is BEN, not ana. A clean HMR-boundary remount then disposes (saving
  // the still-outstanding command C) and mounts: the reconnect issues
  // lookupReceipt — the actual mounted UI consumes the historical receipt
  // (released, rev 11 < live 12) and the badge must never regress below the
  // latest owner/revision: it converges on 12/ben, never on the free/11.
  const benCtx = await workerContext(contexts, "ben");
  const benTab = await openApp(benCtx, server);
  await selectNode(benTab, TARGET);            // pins the then-live revision (10/ana)

  await pg.installBarrier();
  const holder = await pg.openBarrierHolder();
  await clickAction(tab1, "refresh-selection"); // pin 10 (owner ana)
  await tab1.evaluate(() => { window.__dfHoldResults = true; }); // arm the interceptor
  await clickAction(tab1, "release");           // C: ReleaseClaim@10 -> blocked in trigger
  const anaBe = await pg.waitForBackends("tab1-release-blocked",
    (r) => r[4].includes("UPDATE conversations") && r[2] === "Lock");
  recorder.record("stale-delayed-receipt-setup", true,
    `tab1 release held in the test-only trigger (backend ${anaBe[0][0]}); result interceptor armed`);

  await holder.release();           // C commits: receipt released rev 11; result frame intercepted
  // Prove the loss is real: the server emitted the result and the interceptor
  // held it (the app never sees it), so command C stays outstanding.
  await waitUntil(async () => (await tab1.evaluate(() => (window.__dfHeldFrames ?? []).length)) > 0,
    "the release result frame was intercepted (client never delivered it)",
    { timeoutMs: jitter(15000) });

  // Advance to rev 12 through BEN's independent socket: Ben's badge first
  // converges on the freed conversation (free at rev 11, via patches), then an
  // explicit refresh pins 11 and the reclaim commits (11 -> 12, owner BEN).
  // The live owner after this step is ben — not ana.
  await badgeIs(benTab, "11", "");               // patch: free at rev 11
  await clickAction(benTab, "refresh-selection"); // pin 11
  await clickAction(benTab, "claim");             // 11 -> 12 owner BEN
  await badgeIs(benTab, "12", "ben");

  // Clean remount through the production HMR boundary: dispose saves the
  // still-outstanding command C, mount reconnects and issues lookupReceipt(C)
  // -> the real UI settles the historical receipt (released, rev 11; the notice
  // proves consumption). The Model no-regression guard (maxClaimRev) keeps the
  // badge on the LIVE 12/ben — the historical free/11 receipt never regresses it.
  await remountViaShim(tab1);
  await waitUntil(async () => {
    const badge = await badgeOf(tab1);
    if (!badge || badge.rev !== "12" || badge.owner !== "ben") return false;
    return /released/i.test(await noticeText(tab1));
  }, "tab1 remount consumed the historical receipt and shows rev 12/ben",
    {
      timeoutMs: jitter(35000),
      diagnostics: async () => ({
        badge: await badgeOf(tab1),
        notice: await noticeText(tab1),
        connection: await connectionState(tab1),
        mountCount: await tab1.evaluate(() => window.__dfMountCount ?? null),
        heldFrames: await tab1.evaluate(() => window.__dfHeldFrames ?? []),
        uiState: await tab1.evaluate(() => sessionStorage.getItem("darkforest.ui")),
      }),
    });
  const heldFrames = await tab1.evaluate(() => window.__dfHeldFrames ?? []);
  recorder.record("stale-owner-receipt-consumed-by-ui", true,
    `the mounted UI consumed the delayed historical receipt (released rev 11) via the real ` +
    `reconnect lookupReceipt path (HMR-boundary remount); the release result was intercepted and ` +
    `never delivered (held=${JSON.stringify(heldFrames)}); the live state is rev 12 owned by ` +
    `BEN and the badge converged on 12/ben — no regression to the historical free/11`);

  // Unrelated telemetry: synthetic observer/tool EVENT rows inserted through
  // the disposable PG harness — NOT ownership churn. Events never move a
  // claim: revision, owner, journal, head must stay put; the badges (stale
  // tab + Ben's tab) stay on the live 12/ben.
  const eventsBefore = await pg.eventCount(TARGET);
  const headBefore = await pg.head();
  await pg.insertSyntheticEvents(TARGET, 25);
  await new Promise((r) => setTimeout(r, 1200 + jitter(400)));
  const eventsAfter = await pg.eventCount(TARGET);
  const rowTelemetry = await pg.conversationRow(TARGET);
  const headAfter = await pg.head();
  recorder.record("stale-unrelated-telemetry-inert",
    eventsAfter === eventsBefore + 25 && rowTelemetry[0] === "ben" && rowTelemetry[1] === "12"
    && headAfter === headBefore,
    `events ${eventsBefore}->${eventsAfter}; row='${JSON.stringify(rowTelemetry)}'; ` +
    `head ${headBefore}->${headAfter} (synthetic tool events never touch a claim)`);

  const tab1Badge = await badgeOf(tab1);
  const benTabBadge = await badgeOf(benTab);
  const rowFinal = await pg.conversationRow(TARGET);
  recorder.record("stale-badge-no-regression",
    rowFinal[0] === "ben" && rowFinal[1] === "12"
    && tab1Badge?.rev === "12" && tab1Badge?.owner === "ben"
    && benTabBadge?.rev === "12" && benTabBadge?.owner === "ben",
    `row='${JSON.stringify(rowFinal)}' tab1(stale, ana)=${JSON.stringify(tab1Badge)} ` +
    `benTab=${JSON.stringify(benTabBadge)} (live owner is BEN; historical receipt never regressed)`);
}

// --- case: access ------------------------------------------------------------------------

async function caseAccess(contexts) {
  // 1. Foreign Origin on the WebSocket upgrade: 403 before any upgrade.
  let foreignWsStatus = 0;
  try {
    const client = await RawWsClient.connect({ port: server.port, origin: "http://evil.invalid" });
    client.close();
  } catch (err) {
    foreignWsStatus = err?.status ?? 0;
  }
  recorder.record("access-foreign-origin-ws-403", foreignWsStatus === 403,
    `foreign-origin WS upgrade answered HTTP ${foreignWsStatus}`);

  // 2. Foreign Origin on test-session.
  const foreignSession = await fetch(`${server.origin}/dark-forest/test-session`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Origin: "http://evil.invalid" },
    body: JSON.stringify({ actor: "ana" }),
  });
  recorder.record("access-foreign-origin-test-session-403", foreignSession.status === 403,
    `foreign-origin test-session answered HTTP ${foreignSession.status}`);

  // 3. Forwarded-proxy headers are rejected even on loopback.
  const forwarded = await fetch(`${server.origin}/dark-forest/test-session`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Forwarded-For": "203.0.113.9" },
    body: JSON.stringify({ actor: "ana" }),
  });
  recorder.record("access-forwarded-header-403", forwarded.status === 403,
    `forwarded-header test-session answered HTTP ${forwarded.status}`);

  // 4. Unknown synthetic actor: 4xx, never a default identity.
  const unknownActor = await fetch(`${server.origin}/dark-forest/test-session`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Origin: server.origin },
    body: JSON.stringify({ actor: "mallory" }),
  });
  recorder.record("access-unknown-actor-400", unknownActor.status === 400,
    `unknown actor answered HTTP ${unknownActor.status}`);

  // 5. Unauthenticated WebSocket: upgrade completes, refuse unauthenticated, close.
  const anon = await rawSession("anon", { unauthenticated: true });
  const refuseText = await anon.client.nextText((f) => f.type === "refuse", jitter(10000));
  const refuseFrame = JSON.parse(refuseText);
  const closeInfo = await anon.client.waitForClose(jitter(10000));
  anon.client.close();
  recorder.record("access-unauthenticated-ws-refused",
    refuseFrame.reason === "unauthenticated" && closeInfo !== null,
    `refuse=${JSON.stringify(refuseFrame)} close=${JSON.stringify(closeInfo)}`);

  // 6. Identity injection: an extra "actor" key in a client frame is a protocol
  //    violation — refuse badRequest + close, never an actor switch.
  const anaRaw = await rawSession("ana");
  const injected = JSON.stringify({
    v: 1, type: "command", commandId: "harness-inject-1", subId: null,
    intent: frameClaim(TARGET, 0), actor: "ben",
  });
  anaRaw.client.sendText(injected);
  const injectRefuse = JSON.parse(await anaRaw.client.nextText((f) => f.type === "refuse", jitter(10000)));
  const injectClose = await anaRaw.client.waitForClose(jitter(10000));
  anaRaw.client.close();
  recorder.record("access-actor-injection-rejected",
    injectRefuse.reason === "badRequest" && injectClose !== null,
    `refuse=${JSON.stringify(injectRefuse)} close=${JSON.stringify(injectClose)}`);

  // 7. Setup: Ana claims the target through the real protocol (owner ana rev 8),
  //    so the reader checks below run against an owned conversation.
  const anaClaim = await rawSession("ana");
  const claimResult = await rawSubmit(anaClaim.client, "harness-ana-claim", frameClaim(TARGET, 7), TARGET);
  anaClaim.client.close();
  recorder.record("access-setup-ana-claim", claimResult.outcome === "claimed",
    `result=${JSON.stringify(claimResult)}`);

  // 8. Rae (Read-only): authorized read of the owned conversation, disabled
  //    claim control, and full authorized history.
  const raeCtx = await workerContext(contexts, "rae");
  const raePage = await openApp(raeCtx, server);
  await badgeIs(raePage, "8", "ana");
  const claimDisabled = await isActionDisabled(raePage, "claim");
  recorder.record("access-rae-reader-view", claimDisabled,
    `rae sees owner ana rev 8; claim control disabled=${claimDisabled}`);
  await selectNode(raePage, TARGET);
  await waitUntil(async () => (await historyRowCount(raePage)) === 3,
    "rae sees the 3 authorized history rows", { timeoutMs: jitter(15000) });
  recorder.record("access-history-authorized-rae", true,
    "rae (Read grant) received the full synthetic history of the owned conversation");

  // 9. Rae through the protocol: a claim is Unavailable and NEVER identifies
  //    the owner (no leak of ana).
  const raeRaw = await rawSession("rae");
  const raeClaim = await rawSubmit(raeRaw.client, "harness-rae-claim", frameClaim(TARGET, 8), TARGET);
  raeRaw.client.close();
  recorder.record("access-rae-claim-unavailable-no-leak",
    raeClaim.outcome === "unavailable" && raeClaim.observed.owner === null,
    `result=${JSON.stringify(raeClaim)}`);

  // 10. Foreign workspace: maple is unauthorized for everybody in the seed —
  //     it never appears in a window, and direct history access yields nothing.
  const anaWatch = await rawSession("ana");
  anaWatch.client.sendText(frameWatch("harness-sub", 1));
  // ONE waiter for the whole opened/chunk*/ready sequence: a per-frame
  // nextText loop starves when frames arrive back-to-back between waiters
  // (missed-message race, observed 2026-12-23).
  const windowFrames = await anaWatch.client.nextFramesUntil(
    (f) => ["opened", "chunk", "ready"].includes(f.type) && f.subId === "harness-sub",
    (f) => f.type === "ready",
    jitter(15000));
  const nodeIds = [];
  for (const frame of windowFrames) {
    if (frame.type === "opened" || frame.type === "chunk") {
      for (const node of frame.nodes) nodeIds.push(node.id);
    }
  }
  const ready = windowFrames.some((f) => f.type === "ready");
  // Direct history access to the foreign workspace conversation (fresh session:
  // the rae claim session above was closed after its result).
  const raeRaw2 = await rawSession("rae");
  const mapleHistory = await rawSubmit(raeRaw2.client,
    "harness-maple-history", frameHistory(MAPLE_CONV), MAPLE_CONV, { expectType: "history" });
  raeRaw2.client.close();
  const mapleOk = ready && !nodeIds.includes(MAPLE_CONV) && nodeIds.includes(TARGET)
    && mapleHistory.type === "history" && mapleHistory.rows.length === 0;
  anaWatch.client.close();
  recorder.record("access-maple-forbidden", mapleOk,
    `window nodes=${JSON.stringify(nodeIds)}; maple history=${JSON.stringify(mapleHistory)}`);
}

main().catch(async (err) => {
  console.error(`main.mjs: case ${caseName} crashed: ${err?.stack ?? err}`);
  recorder.record("case-execution", false, errDetail(err));
  try {
    const summary = recorder.writeOutputs();
    console.log(`main.mjs: case=${caseName} observations=${summary.total} failed=${summary.failed}`);
  } catch { /* diagnostics best effort */ }
  try { if (stub) await stub.close(); } catch { /* best effort */ }
  try { await browser?.close(); } catch { /* best effort */ }
  try { await server?.stop(); } catch { /* best effort */ }
  clearTimeout(watchdog);
  process.exit(1);
});

// ===========================================================================
// M2 progressive-forest e2e cases (executor D; e2e/** owned).
//
// Mandatory real-browser scenarios: window, zoom, stream-recovery. The M1
// cases above keep their exact assertions; the M1-surface adaptations in
// browser.mjs (notice scoping, progressive canvas, bounded click wait) are
// documented in e2e/m2-contract.md. Synthetic fixture only.
//
// Current-behavior grounding (2026-12-24 re-read): ONE window subscription +
// ONE independent history subscription; stage changes REPLACE via advanced
// generation; snapshot segmented into geometry/labels/overscan bands with
// absolute slots; plain wheel = PAN (content-clamped to [0, contentHeight]),
// ctrl-wheel = pointer-anchored ZOOM; NewRoots indicator is server-driven
// (bounded roots probe + baseline set difference); strict per-frame ACK bytes;
// anchor-lost notice "Anchor <id> is no longer retained. Nearest visible:
// <id|none>."; resolve/history denials echo ONLY the requested id (no owner,
// revision, or labels). Fixture: 500 growth roots each with their OWN
// conversation, births < 50, 1751 visible rows, long subtrees (130/70/50
// children) crossing window boundaries.
// ===========================================================================

async function m2WorkerContext(contexts, actor, opts = {}) {
  const context = await makeContext(browser, server, actor, opts);
  contexts.push(context);
  return context;
}

// Fixture: seed (server auto-seeds SyntheticSeed) + growth (500 roots, own
// conversations, long subtrees). Verifies the committed flat order matches the
// authoritative DFS expectation exactly.
async function setupM2Fixture() {
  await pg.sqlScript(growFixtureScript());
  await waitSql(pg, "fixture growth committed", async () => (await pg.head()) >= 1,
    { timeoutMs: jitter(15000) });
  const expected = expectedDfsOrder();
  const flat = await flatOrder(pg, { actor: "ana" });
  if (flat.length !== expected.length) {
    throw new Error(`fixture flat order length ${flat.length} != expected ${expected.length}`);
  }
  for (let i = 0; i < expected.length; i++) {
    if (flat[i] !== expected[i]) {
      throw new Error(`fixture flat order diverges at ${i}: ${flat[i]} != ${expected[i]}`);
    }
  }
}

async function assertProgressiveActive(page, { where }) {
  const cam = await cameraProbes(page);
  return cam !== null && cam.m2 === "active" && cam.phase === "live" &&
    cam.stage === "full" && cam.scale === 1 && cam.motion === "reduced" &&
    cam.generation !== "" && cam.generation !== null;
}

async function focusRegionRow(page) {
  await page.evaluate(() => {
    // FOCUS THE PERSISTENT PROGRESSIVE REGION, never a row treeitem: the
    // band-list roving handler (ForestApp.onBandListKeyDown) stopPropagation's
    // EVERY RovingKey (ArrowUp/Down, PageUp/Down, Home/End, Left/Right), so a
    // focused treeitem INTERCEPTS the camera arrows instead of letting them
    // reach the region's ForestCameraInput keydown listener (which rides the
    // region element — see ForestApp's "keydown listener rides THIS element"
    // comment). The region is persistent (rows re-render/detach under it), so
    // focus cannot be lost to a re-render. Zoom keys (+/-/0) fall through
    // from anywhere, but the region is the documented camera surface (its
    // aria description owns arrows/PageUp/PageDown/0).
    const target = document.querySelector('[data-region="progressive"]');
    if (target) target.focus();
  });
}

async function page_history_first_row(page) {
  return page.evaluate(() => {
    const rows = document.querySelectorAll(".history-row");
    return rows.length > 0 ? (rows[0].textContent ?? "").trim() : null;
  });
}

async function page_history_last_row(page) {
  return page.evaluate(() => {
    const rows = document.querySelectorAll(".history-row");
    return rows.length > 0 ? (rows[rows.length - 1].textContent ?? "").trim() : null;
  });
}

async function page_evaluate_hits(page) {
  return page.evaluate(() => {
    try { return JSON.parse(window.__dfHits ?? "[]"); } catch { return []; }
  });
}

// Generation + anchor probe pair (for subscription-advance assertions).
async function windowSubProbes(page) {
  const cam = await cameraProbes(page);
  return { generation: cam?.generation ?? null, anchor: cam?.anchor ?? "", worldTop: cam?.worldTop ?? null };
}

// A traversal sample taken ONLY from a GENUINE live settled state: the camera
// has converged (settleCamera) AND the app is live, so any re-watch the gesture
// triggered has fully applied — never a stale pre-resubscribe snapshot. No
// artificial sleeps. Callers in an intentionally HELD phase must NOT use this
// (they must not wait for live); the bidirectional traversal has no holds.
async function settledLiveSample(page) {
  await settleCamera(page);
  await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
    "traverse sample live", { timeoutMs: jitter(15000) });
  const cam = await cameraProbes(page);
  const ids = await domRowIds(page);
  return {
    generation: cam?.generation ?? null,
    phase: cam?.phase ?? null,
    worldTop: cam?.worldTop ?? null,
    anchor: cam?.anchor ?? null,
    retainedBytes: cam?.retainedBytes ?? null,
    firstId: ids[0] ?? null,
    lastId: ids[ids.length - 1] ?? null,
    ids,
  };
}

// Pan so that n-oak-a AND both of its children (n-oak-a-2, n-oak-a-1) fit the
// 320px canvas BEFORE a severity mutation. The position is computed from the
// trusted SQL DFS order (pitch 80) — never hardcoded, no artificial sleeps.
async function panToShowOakSubtree(page, pg) {
  const order = await flatOrder(pg, { actor: "ana" });
  const ids = order.map((x) => (typeof x === "string" ? x : x.id));
  const iOak = ids.indexOf("n-oak-a");
  const worldTop = iOak >= 0 ? iOak * 80 : 0;
  await panToExactWorldTop(page, worldTop);
  await settleCamera(page);
}

// Passive metadata-only WebSocket frame counter, installed BEFORE the app (and
// concatenated AHEAD of the fault wrapper so its observe runs on every arriving
// frame). Counts frame types + max observed generation per slot (window/history
// by subId prefix). Reads ONLY metadata (type, subId, generation) — it never
// stores or inspects frame bodies, payloads, or credentials, and it is a real
// observer of ACTUAL server frames (no faked/manual acceptance counter).
const m2PassiveFrameCounter = `
(function () {
  const c = {
    window: { resets: 0, opened: 0, patches: 0, frames: 0, maxGen: 0,
      // DUAL-RESET ORDERING state (metadata only, O(1) — no eviction risk):
      // firstResetSeen/Gen/Reason = the ACTUAL reset (carries the slot's held
      // generation — M2Session journalGapReset emits slot.generation — and the
      // wire reason, e.g. "journalGap"); freshAfterReset/freshGen/freshFrameType
      // = the first NON-reset data frame at a STRICTLY HIGHER generation arriving
      // AFTER that reset (the resubscribe) and its wire type (window slot expects
      // m2.opened/chunk/ready/patch; history slot expects m2.historyPage). A
      // duplicate reset, a malformed (non-finite) generation, or prior (pre-reset)
      // / unrelated-slot data can NEVER satisfy this.
      firstResetSeen: false, firstResetGen: null, firstResetReason: null,
      firstResetSubId: null,
      freshAfterReset: false, freshGenAfterReset: null, freshFrameType: null },
    history: { resets: 0, opened: 0, patches: 0, frames: 0, maxGen: 0,
      firstResetSeen: false, firstResetGen: null, firstResetReason: null,
      firstResetSubId: null,
      freshAfterReset: false, freshGenAfterReset: null, freshFrameType: null },
  };
  window.__dfFrameCount = c;
  // Classify by subId PREFIX FIRST (BOTH slots, EVERY m2 frame type INCLUDING
  // m2.reset): the app's window subId starts "win" and its history subId
  // starts "hist" (M2Stream.scala newSubscriptionId). The old type-gated
  // routing dropped every history m2.reset (07:08:41 evidence: histFrames
  // all-zero despite manualReset(hist=1)).
  const slotOf = (f) => {
    const t = String(f.type ?? "");
    if (!t.startsWith("m2.") || t === "m2.supported") return null;
    const sub = String(f.subId ?? "");
    if (sub.startsWith("hist")) return "history";
    if (sub.startsWith("win")) return "window";
    return null;
  };
  const observe = (data) => {
    let f;
    try { f = JSON.parse(data); } catch (e) { return; }
    if (!f || typeof f !== "object") return;
    const slot = slotOf(f);
    if (!slot) return;
    const s = c[slot];
    s.frames += 1;
    const t = String(f.type ?? "");
    const isReset = t === "m2.reset";
    if (isReset) s.resets += 1;
    else if (t === "m2.opened") s.opened += 1;
    else if (t === "m2.patch") s.patches += 1;
    const g = Number(f.generation);
    if (Number.isFinite(g) && g > s.maxGen) s.maxGen = g;
    // Order-aware dual-reset bookkeeping: record the FIRST actual reset (its
    // generation is the slot's held generation; its wire reason must be
    // "journalGap"), then the first NON-reset data frame at a STRICTLY HIGHER
    // generation that arrives AFTER it, capturing the frame's wire type. A
    // MALFORMED (non-finite) reset generation leaves firstResetGen null and can
    // NEVER satisfy acceptance; anything before the reset (e.g. a prior gen-2
    // frame) or a second reset can never count as recovery — only fresh
    // higher-generation data of the slot's expected kind can.
    const isData = !isReset && t !== "m2.supported";
    if (isReset && !s.firstResetSeen) {
      s.firstResetSeen = true;
      s.firstResetGen = Number.isFinite(g) ? g : null;
      s.firstResetReason = String(f.reason ?? "");
      s.firstResetSubId = String(f.subId ?? "");
    }
    if (s.firstResetSeen && s.firstResetGen !== null && isData && Number.isFinite(g) &&
        g > s.firstResetGen && !s.freshAfterReset) {
      s.freshAfterReset = true;
      s.freshGenAfterReset = g;
      s.freshFrameType = t;
    }
  };
  const Orig = window.WebSocket;
  function CounterWS(url, protocols) {
    const ws = protocols === undefined ? new Orig(url) : new Orig(url, protocols);
    // REAL passive NATIVE message listener installed ONCE, directly, inside the
    // constructor BEFORE returning. Native listeners stack, so no later wrapper
    // can clobber this observation: the fault injector redefines the instance
    // 'onmessage' property (Object.defineProperty) and patches addEventListener
    // — the old counter chained through those rewrapped handlers and the
    // WrappedWS redefinition REPLACED it, losing every frame (07:08:41:
    // winFrames/histFrames all-zero). The counter NEVER wraps or replaces a
    // handler. Metadata only: type/subId/generation — never bodies, payloads,
    // or credentials. Counts frames ARRIVING at the socket (held-or-not is the
    // fault injector's delivery concern, not this observer's).
    const realAdd = ws.addEventListener.bind(ws);
    realAdd("message", function (ev) {
      try { observe(ev.data); } catch (e) {}
    });
    return ws;
  }
  CounterWS.prototype = Orig.prototype;
  window.WebSocket = CounterWS;
})();`;

// Passive metadata-only receipt+lookup observer. A DB receipt row does NOT
// prove client recovery — the row already existed before the disconnect; the
// client must ACTUALLY RECEIVE the lookupReceipt answer. This captures the
// server `receipt` frames with MINIMAL metadata (commandId, outcome, observed
// owner/claimRev) — never bodies, payloads, intents, or credentials. A real
// NATIVE listener installed once in the constructor (never rewraps/replaces a
// handler), so it survives any later WebSocket wrapper (it is concatenated
// AHEAD of the result-frame hold interceptor, whose native listener therefore
// registers second and both observe independently).
const m2ReceiptObserver = `
(function () {
  window.__dfReceipts = [];
  const Orig = window.WebSocket;
  function ObserverWS(url, protocols) {
    const ws = protocols === undefined ? new Orig(url) : new Orig(url, protocols);
    const realAdd = ws.addEventListener.bind(ws);
    realAdd("message", function (ev) {
      try {
        const f = JSON.parse(ev.data);
        if (!f || f.type !== "receipt") return;
        const obs = f.observed ?? {};
        window.__dfReceipts.push({
          commandId: String(f.commandId ?? ""),
          outcome: String(f.outcome ?? ""),
          owner: obs.owner === null || obs.owner === undefined ? null : String(obs.owner),
          claimRev: obs.claimRev === null || obs.claimRev === undefined ? null : Number(obs.claimRev),
        });
      } catch (e) { /* not JSON / not ours */ }
    });
    return ws;
  }
  ObserverWS.prototype = Orig.prototype;
  window.WebSocket = ObserverWS;
})();`;

// Passive patch-OPERATION observer (metadata only). For every m2.patch frame on
// ANY slot it records the NewRoots counts and the upserted node ids — never
// bodies, payloads, or assignments. Used by the deep off-window case to prove
// on the WIRE that the bounded high-water NewRoots(count=1) path fired per
// insert AND that NO in-window Upsert ever carried the deep root. A native
// listener is attached once in the constructor (Proxy preserves the real
// WebSocket's prototype/statics; it never rewraps/replaces a handler), so the
// app's own onmessage still receives every frame untouched. Bounded log.
const m2PatchOpLogger = `
(function () {
  window.__dfPatchOps = [];
  const Orig = window.WebSocket;
  window.WebSocket = new Proxy(Orig, {
    construct(target, args) {
      const ws = new target(...args);
      ws.addEventListener("message", function (ev) {
        try {
          const f = JSON.parse(ev.data);
          if (!f || f.type !== "m2.patch" || !Array.isArray(f.operations)) return;
          const entry = {
            subId: String(f.subId ?? ""),
            generation: Number(f.generation),
            newRoots: [],
            upserts: [],
          };
          for (const op of f.operations) {
            if (!op || typeof op !== "object") continue;
            if (op.op === "newRoots") entry.newRoots.push(Number(op.count));
            else if (op.op === "upsert" && op.node &&
                     op.node.id !== undefined && op.node.id !== null)
              entry.upserts.push(String(op.node.id));
          }
          window.__dfPatchOps.push(entry);
          if (window.__dfPatchOps.length > 300)
            window.__dfPatchOps.splice(0, window.__dfPatchOps.length - 300);
        } catch (e) { /* not JSON / not ours */ }
      });
      return ws;
    },
  });
})();`;

// Final-equivalence comparison: VISIBLE settled DOM + GL hit rects, protocol
// fresh read for the SAME request, and an independent bounded fresh SQL read.
// Never downloads the whole forest (bounded budgets everywhere).
async function assertFinalEquivalence(page, pgActor, where) {
  const cam = await cameraProbes(page);
  const anchor = cam.anchor && cam.anchor !== "" ? cam.anchor : null;
  const domIds = await domRowIds(page);
  const glIds = await canvasVisibleRowIds(page);
  const proto = await freshWindowRead(server, pgActor, {
    anchor, before: 80, after: 80, depth: 32, stage: "full",
  });
  const sql = await sqlWindowPage(pg, { anchor, before: 80, after: 80, actor: pgActor });
  const problems = [];
  // (1) bounded: both reads stay within the engine read cap (500); the app's
  // 80/80 watch reads an extended page (<= 225). NEVER the whole forest.
  if (proto.rows.length > 500) problems.push(`protocol page ${proto.rows.length} > 500`);
  if (sql.rows.length > 500) problems.push(`sql page ${sql.rows.length} > 500`);
  // (2) protocol and the independent SQL window are each NONEMPTY and UNIQUE —
  // an empty or duplicate-id window is never an equivalence pass.
  if (proto.rows.length === 0) problems.push("protocol window empty (vacuous)");
  if (sql.rows.length === 0) problems.push("sql window empty (vacuous)");
  if (new Set(proto.rows).size !== proto.rows.length) problems.push("protocol window has duplicate ids");
  if (new Set(sql.rows).size !== sql.rows.length) problems.push("sql window has duplicate ids");
  // (3) protocol rows == independent bounded SQL rows EXACTLY (same order).
  if (JSON.stringify(proto.rows) !== JSON.stringify(sql.rows)) {
    const onlyProto = proto.rows.filter((id) => !sql.rows.includes(id));
    const onlySql = sql.rows.filter((id) => !proto.rows.includes(id));
    problems.push(`protocol vs sql divergence: onlyProto=${JSON.stringify(onlyProto.slice(0, 5))} onlySql=${JSON.stringify(onlySql.slice(0, 5))}`);
  }
  // (4) DOM is a NONEMPTY CONTIGUOUS EXACT slice of the protocol window in the
  // same order — a scattered/vacuous subset, a duplicate id, or an order/gap
  // break is a failure (no mere overlap).
  if (domIds.length === 0) problems.push("dom slice empty (vacuous)");
  if (new Set(domIds).size !== domIds.length) problems.push("dom slice has duplicate ids");
  const protoPos = new Map(proto.rows.map((id, i) => [id, i]));
  let prevDom = null;
  for (const id of domIds) {
    const p = protoPos.get(id);
    if (p === undefined) { problems.push(`dom row ${id} not in protocol window`); continue; }
    if (prevDom !== null && p !== prevDom + 1) problems.push(`dom not a contiguous slice at ${id} (pos ${p}, expected ${prevDom + 1})`);
    prevDom = p;
  }
  // (5) GL is a NONEMPTY CONTIGUOUS EXACT slice of the DOM slice in the same
  // order; when the same cards are rendered (same length) GL must EQUAL DOM.
  if (glIds.length === 0) problems.push("gl slice empty (vacuous)");
  if (new Set(glIds).size !== glIds.length) problems.push("gl slice has duplicate ids");
  const domPos = new Map(domIds.map((id, i) => [id, i]));
  let prevGl = null;
  for (const id of glIds) {
    const p = domPos.get(id);
    if (p === undefined) { problems.push(`gl row ${id} not in dom slice`); continue; }
    if (prevGl !== null && p !== prevGl + 1) problems.push(`gl not a contiguous slice of dom at ${id} (pos ${p}, expected ${prevGl + 1})`);
    prevGl = p;
  }
  if (domIds.length > 0 && glIds.length === domIds.length &&
      JSON.stringify(glIds) !== JSON.stringify(domIds)) {
    problems.push("gl renders the same card count as dom but is not equal (content/order)");
  }
  // (6) no hidden ids ANYWHERE in the comparison surface (protocol, sql, dom, gl).
  assertNoHiddenIds([JSON.stringify(proto.rows), JSON.stringify(sql.rows),
    JSON.stringify(domIds), JSON.stringify(glIds)], where);
  return { ok: problems.length === 0, problems, domCount: domIds.length, glCount: glIds.length, protoCount: proto.rows.length, sqlCount: sql.rows.length };
}

// --- case: m2-window ---------------------------------------------------------

async function caseM2Window(contexts) {
  await setupM2Fixture();
  const expected = expectedDfsOrder();

  const anaCtx = await m2WorkerContext(contexts, "ana");
  const anaPage = await openM2App(anaCtx, server);

  // 1. Progressive activation: real m2.supported gate, live phase, probes.
  const active = await assertProgressiveActive(anaPage, { where: "window activation" });
  recorder.record("win-progressive-active", active,
    `probes=${JSON.stringify(await cameraProbes(anaPage))}`);

  // 2. Hand order: the initial visible slice is the authoritative DFS prefix.
  const s0 = await domRowIds(anaPage);
  const handOk = s0.length >= 4 &&
    JSON.stringify(s0) === JSON.stringify(expected.slice(0, s0.length));
  recorder.record("win-hand-order", handOk,
    `dom=${JSON.stringify(s0)}; expectedPrefix=${JSON.stringify(expected.slice(0, s0.length))}`);

  // 3. SQL baseline: node_flat order == expected DFS (actor-filtered), key
  //    structural facts (vdc / latest_activity / depth), commit head alignment.
  const flat = await flatOrder(pg, { actor: "ana" });
  const flatOk = JSON.stringify(flat) === JSON.stringify(expected);
  const rowA = await flatRow(pg, "n-oak-a");
  const rowB = await flatRow(pg, "n-oak-b");
  const rowG0 = await flatRow(pg, "n-win-g000");
  const head = await pg.head();
  const heads = await journalCommitHeads(pg);
  const baselineOk = flatOk &&
    rowA !== null && rowA.vdc === 3 && rowA.latestActivity === 3000 && rowA.depth === 0 &&
    rowB !== null && rowB.vdc === 1 && rowB.latestActivity === 4200 &&
    rowG0 !== null && rowG0.vdc === 130 && rowG0.birth === 49 &&
    head >= 1 && heads.length >= 1 && heads[heads.length - 1] === head;
  recorder.record("win-sql-baseline-flat", baselineOk,
    `flat=${flat.length} rows (match=${flatOk}); n-oak-a=${JSON.stringify(rowA)}; ` +
    `n-oak-b=${JSON.stringify(rowB)}; n-win-g000=${JSON.stringify(rowG0)}; head=${head}; commitHeads=${JSON.stringify(heads)}`);

  // 4. Bidirectional traversal across SEVERAL real subscription generations +
  //    anchor advances each direction (pan gestures crossing window boundaries,
  //    NOT just zoom transitions). worldTops tracked per gesture (the old
  //    worldTops[4] reference had only four pushes — fixed here). SQL ID
  //    positions asserted at every sample; no blank seams or duplicates; never
  //    relies on unbounded retained rows (every sample is a contiguous slice of
  //    the authoritative order, bounded by the band capacity).
  const samples = [s0];
  const worldTops = [];
  const gens = [];
  const anchors = [];
  const traverseDetails = [];
  const sub0 = await windowSubProbes(anaPage);
  gens.push(sub0.generation);
  anchors.push(sub0.anchor);

  // Down 1: pan 100 rows past the window edge (anchor ~0, covered [-80,80]).
  await dragPanRows(anaPage, 100);
  let smp = await settledLiveSample(anaPage);
  worldTops.push(smp.worldTop);
  samples.push(smp.ids);
  traverseDetails.push(smp);
  gens.push(smp.generation); anchors.push(smp.anchor);

  // Down 2: pan 100 more rows (into the g001 long-subtree region).
  await dragPanRows(anaPage, 100);
  smp = await settledLiveSample(anaPage);
  worldTops.push(smp.worldTop);
  samples.push(smp.ids);
  traverseDetails.push(smp);
  gens.push(smp.generation); anchors.push(smp.anchor);
  const scrolledMid = await indicatorState(anaPage);

  // Keyboard participation (arrows + PageDown bubble to the region).
  await focusRegionRow(anaPage);
  await keyboardPress(anaPage, "ArrowDown", 3);
  await keyboardPress(anaPage, "PageDown", 2);
  smp = await settledLiveSample(anaPage);
  worldTops.push(smp.worldTop);
  samples.push(smp.ids);
  traverseDetails.push(smp);

  // Plain wheel = PAN (current input model): wheel down reveals content below.
  await wheelPan(anaPage, 400);
  smp = await settledLiveSample(anaPage);
  worldTops.push(smp.worldTop);
  samples.push(smp.ids);
  traverseDetails.push(smp);

  // Capture the anchor at the LAST downward position (after the wheel pan) as a
  // clean baseline so the up-200 anchor advance is attributed to the UP gesture
  // (not conflated with the intermediate keyboard/wheel downward movement).
  const preUpAnchor = (await windowSubProbes(anaPage)).anchor;

  // Up: pan back up 200 rows (a NEW generation + anchor advance each time).
  await dragPanRows(anaPage, -200);
  smp = await settledLiveSample(anaPage);
  worldTops.push(smp.worldTop);
  samples.push(smp.ids);
  traverseDetails.push(smp);
  gens.push(smp.generation); anchors.push(smp.anchor);

  // Keyboard-up as an INDEPENDENT sample BEFORE the past-top drag: the up-200
  // must NOT have saturated at the top, so this gesture pans into REAL content
  // above (it must not clamp at 0). Captured separately so the past-top drag is
  // unambiguously the gesture that reaches the top.
  await focusRegionRow(anaPage);
  await keyboardPress(anaPage, "ArrowUp", 5);
  smp = await settledLiveSample(anaPage);
  worldTops.push(smp.worldTop); // [5]: keyboard-up (independent, NOT saturated)
  samples.push(smp.ids);
  traverseDetails.push(smp);

  // Past-top drag: pan is content-CLAMPED, worldTop lands exactly at 0.
  await dragPanRows(anaPage, -300);
  smp = await settledLiveSample(anaPage);
  worldTops.push(smp.worldTop); // [6]: past-top drag (clamped to 0)
  samples.push(smp.ids);
  traverseDetails.push(smp);
  const scrolledEnd = await indicatorState(anaPage);

  // worldTops (7 entries, one per gesture):
  //   [0] down 100, [1] down 100 more, [2] keyboard down, [3] wheel pan,
  //   [4] up 200, [5] keyboard up (independent), [6] past-top drag (clamped 0).
  const forwardOk = worldTops[0] > 1 && worldTops[1] > worldTops[0];
  const keyboardOk = worldTops[2] > worldTops[1];
  const wheelPanOk = worldTops[3] > worldTops[2];
  // Up direction: up-200 AND keyboard-up each move up. The keyboard-up must NOT
  // saturate at the top — up-200 must leave > 5 rows (400px) above so ArrowUp x5
  // pans into REAL content instead of clamping — and the keyboard-up itself must
  // not be at the top; only the past-top drag clamps. Guards against a false
  // positive where the up traversal saturates BEFORE the keyboard-up (which
  // would make the keyboard-up sample meaningless).
  const backwardOk = worldTops[4] < worldTops[3] && worldTops[4] > 400 &&
    worldTops[5] < worldTops[4] && worldTops[5] > 0;
  const clampOk = Math.abs(worldTops[6]) <= 1;
  // Every pan advance that crossed a window boundary must have produced a NEW
  // subscription generation and a changed anchor (not only zoom transitions),
  // in BOTH directions: the two downward pans and the upward pan each advance.
  const genAdvances = gens.slice(1).every((g, i) => Number(g) > Number(gens[i]));
  // Each pan must move the anchor to a DIFFERENT row (real anchor advance, not
  // just a generation bump). The up-200 anchor advance is attributed against the
  // pre-up baseline (captured after the wheel pan) for clean directionality.
  const anchorChanged = anchors.length >= 3 &&
    anchors[1] !== anchors[0] && anchors[2] !== anchors[1] &&
    anchors[3] !== preUpAnchor &&
    anchors[1] !== "" && anchors[2] !== "" && anchors[3] !== "" && preUpAnchor !== "";
  const scrolledOk = scrolledMid.scrolled === "true" && scrolledEnd.scrolled === "false";
  const traverseOk = forwardOk && keyboardOk && wheelPanOk && backwardOk && clampOk &&
    genAdvances && anchorChanged && scrolledOk;
  recorder.record("win-traverse-bidirectional", traverseOk,
    `worldTops=${JSON.stringify(worldTops)}; gens=${JSON.stringify(gens)}; anchors=${JSON.stringify(anchors)}; ` +
    `scrolled=${JSON.stringify(scrolledMid)}->${JSON.stringify(scrolledEnd)}; ` +
    `samples=${JSON.stringify(traverseDetails.map((d) => ({ g: d.generation, ph: d.phase, wt: d.worldTop, anchor: d.anchor, rb: d.retainedBytes, first: d.firstId, last: d.lastId })))}`);

  // 5. DFS overlap: every sample is a contiguous, correctly ordered slice of
  //    the authoritative order; no duplicates; no hidden ids.
  let overlapOk = true;
  let overlapDetail = "";
  try {
    // `samples` is an ARRAY OF SAMPLES: each element is ONE gesture's visible
    // row-id array (domRowIds). assertContiguousSlices takes ONE flat array of
    // ids, so run it per sample — every sample must be a contiguous, correctly
    // ordered slice of the authoritative order (no duplicates, no hidden ids).
    for (const sample of samples) {
      assertContiguousSlices(sample, expected, { where: "m2-window traversal" });
    }
    overlapDetail = `${samples.length} samples, all contiguous slices`;
  } catch (err) {
    overlapOk = false;
    overlapDetail = errDetail(err);
  }
  recorder.record("win-dfs-overlap-no-duplicates", overlapOk, overlapDetail);

  // 6. SQL ID positions: every sampled row's position in the authoritative
  //    SQL order is found and strictly increasing within each sample.
  let posOk = true;
  let posDetail = "";
  try {
    for (const [si, sample] of samples.entries()) {
      const positions = dfsPositions(expected, sample).map((p) => p.position);
      if (positions.some((p) => p === null)) {
        throw new Error(`sample ${si} has unknown ids`);
      }
      for (let i = 1; i < positions.length; i++) {
        if (positions[i] <= positions[i - 1]) {
          throw new Error(`sample ${si} position break at index ${i}`);
        }
      }
    }
    posDetail = `${samples.length} samples, SQL positions increasing`;
  } catch (err) {
    posOk = false;
    posDetail = errDetail(err);
  }
  recorder.record("win-sql-id-positions", posOk, posDetail);

  // 7. Explicit adjacent-window overlap comparison across REAL windows: two
  //    consecutive protocol windows (anchors 100 rows apart) must share a
  //    substantial overlap with agreeing relative order, and their union must
  //    cover a contiguous span (no seam gap).
  let adjOk = true;
  let adjDetail = "";
  try {
    const w1 = await freshWindowRead(server, "ana", { anchor: "n-win-g000-c050", before: 80, after: 80 });
    const w2 = await freshWindowRead(server, "ana", { anchor: "n-win-g000-c120", before: 80, after: 80 });
    const agreement = assertAdjacentWindowsAgree(w1, w2, { where: "adjacent windows" });
    if (agreement.overlapCount < 10) {
      throw new Error(`adjacent overlap too small: ${agreement.overlapCount}`);
    }
    // Union contiguity: the combined row set must be a contiguous DFS span.
    const union = [...w1.rows, ...w2.rows.filter((id) => !w1.rows.includes(id))];
    const unionOrdered = expected.filter((id) => union.includes(id));
    if (unionOrdered.length !== union.length) {
      throw new Error("union contains ids outside expected order");
    }
    const span = dfsPositions(expected, unionOrdered).map((p) => p.position);
    for (let i = 1; i < span.length; i++) {
      if (span[i] !== span[i - 1] + 1) {
        throw new Error(`adjacent union seam gap at ${unionOrdered[i]}`);
      }
    }
    adjDetail = `overlap=${agreement.overlapCount}; union=${unionOrdered.length} contiguous`;
  } catch (err) {
    adjOk = false;
    adjDetail = errDetail(err);
  }
  recorder.record("win-adjacent-window-overlap", adjOk, adjDetail);

  // 8. Clipped-edge pixel evidence from a parent OUTSIDE the window: pan into
  //    the g000 long subtree so the first visible row's parent (g000) is
  //    outside the window; the clipped bottom-edge card really paints (no
  //    blank seam), the gap control stays clean, and the parent-outside row
  //    renders (DOM + pixels at its screen position).
  await panToExactWorldTop(anaPage, 8600);
  // worldTop=8600 starts at ix≈107; the first FULLY visible row is ix=ceil(8600/
  // 80)=108. Choose the actual visible child from the trusted expected order by
  // pitch=80 (not a hardcoded id), then prove its parent (the g000 root,
  // scrolled off above the window) is OUTSIDE and pixel-test the child.
  const clipIx = Math.ceil(8600 / 80);
  const clipChild = expected[clipIx];
  const clip = await clippedEdgeEvidence(anaPage, {
    worldTop: 8600, parentId: clipChild, expectedIndex: clipIx, minEdgeFill: 40,
  });
  const clipVisibleRows = await domRowIds(anaPage);
  const clipParentOutside = !clipVisibleRows.includes("n-win-g000");
  const clipOk = clip.ok && clip.clipped && clip.gap.clean && clip.gap.total > 0 &&
    clip.parentOutside !== null && clip.parentOutside.inDom === true &&
    clip.parentOutside.hit !== null && clip.parentOutside.hitDrift !== null &&
    clip.parentOutside.hitDrift <= 4 &&
    clip.parentOutside.rowPixels !== null && clip.parentOutside.rowPixels.nonBg > 0 &&
    clipParentOutside;
  recorder.record("win-clipped-edge-pixels", clipOk,
    `clip=${JSON.stringify(clip)}; clipChild=${clipChild}; parentOutside=${clipParentOutside}`);

  // 9. Severity reorder: a committed severity mutation re-orders the window
  //    via a patch (DOM order changes; SQL + journal agree). Then revert.
  // The 320px canvas shows only ~4-5 rows; at worldTop=0 the oak subtree's
  // deepest visible row is n-oak-a-1 (ix4) and n-oak-a-1-1 (ix5) is OFFSCREEN,
  // so the reorder assertion could never see it. Position ana at worldTop=160
  // (ix2..6) so n-oak-a, n-oak-a-2, n-oak-a-1 and n-oak-a-1-1 are all visible.
  await panToExactWorldTop(anaPage, 160);
  await settleCamera(anaPage);
  const sevBefore = await flatRow(pg, "n-oak-a-1");
  await pg.sqlScript(severityScript("n-oak-a-1", 12, { convId: "conv-oak-target" }));
  await waitSql(pg, "severity committed", async () => (await nodeSeverity(pg, "n-oak-a-1")) === 12,
    { timeoutMs: jitter(10000) });
  // Wait for the patch to reach the DOM (order changes: a-1 before a-2).
  await waitUntil(async () => {
    const rows = await domRowIds(anaPage);
    const ia = rows.indexOf("n-oak-a");
    const i1 = rows.indexOf("n-oak-a-1");
    const i2 = rows.indexOf("n-oak-a-2");
    return ia >= 0 && i1 >= 0 && i2 >= 0 && i1 < i2 && rows[i1 + 1] === "n-oak-a-1-1";
  }, "severity reorder visible", { timeoutMs: jitter(15000) });
  const rowsAfterSev = await domRowIds(anaPage);
  const iA = rowsAfterSev.indexOf("n-oak-a");
  const reorderOk = rowsAfterSev[iA + 1] === "n-oak-a-1" &&
    rowsAfterSev[iA + 2] === "n-oak-a-1-1" && rowsAfterSev[iA + 3] === "n-oak-a-2";
  const jev = await journalEvidence(pg);
  const sevJournalOk = jev.ok && jev.rows.some((r) => r.op === "severity");
  // Revert.
  await pg.sqlScript(severityScript("n-oak-a-1", sevBefore.severity, { convId: "conv-oak-target" }));
  await waitSql(pg, "severity reverted", async () => (await nodeSeverity(pg, "n-oak-a-1")) === sevBefore.severity,
    { timeoutMs: jitter(10000) });
  recorder.record("win-severity-reorder", reorderOk && sevJournalOk,
    `rows=${JSON.stringify(rowsAfterSev.slice(iA, iA + 4))}; journalOk=${sevJournalOk}; jev=${JSON.stringify({ ok: jev.ok, badCauses: jev.badCauses, revDrift: jev.revDrift })}`);

  // 10. Fold/unfold: REAL UI disappearance + re-expansion + unaffected teammate.
  const benCtx = await m2WorkerContext(contexts, "ben");
  // Passive patch-op logger attached for the deep off-window case (13b): it
  // proves ON THE WIRE that NewRoots(count=1) fires per insert and that NO
  // in-window Upsert ever carries a deep root. Purely passive (native listener
  // in the constructor); the app's frames are untouched for every other window
  // case that shares this page.
  const benPage = await openM2App(benCtx, server, { initScript: { content: m2PatchOpLogger } });
  // worldTop=160 (ix2..6): the whole oak subtree (a, a-2, a-1, a-1-1) is
  // visible, so folding it makes their disappearance MEANINGFUL (at worldTop=0
  // n-oak-a-1-1 was never on screen, trivially "disappearing").
  await panToExactWorldTop(anaPage, 160);
  await settleCamera(anaPage);
  // Fold n-oak-a (its children a-2, a-1, a-1-1 must disappear from ana's DOM).
  await clickRowById(anaPage, "n-oak-a"); // focus/resolve first (full stage: pin, not claim)
  const foldBtn = anaPage.locator("[data-m2-id='n-oak-a'] [data-action='fold']");
  if (await foldBtn.count() > 0) await foldBtn.first().click();
  else await anaPage.click("[data-m2-id='n-oak-a'] [data-action='fold']");
  await waitUntil(async () => (await m2Probe(anaPage, "folds")) === "1",
    "fold registered", { timeoutMs: jitter(15000) });
  await waitUntil(async () => {
    const rows = await domRowIds(anaPage);
    return !rows.includes("n-oak-a-2") && !rows.includes("n-oak-a-1") && !rows.includes("n-oak-a-1-1");
  }, "folded subtree disappeared", { timeoutMs: jitter(15000) });
  const foldedRows = await domRowIds(anaPage);
  const foldDisappeared = !foldedRows.includes("n-oak-a-2") &&
    !foldedRows.includes("n-oak-a-1") && !foldedRows.includes("n-oak-a-1-1");
  // Teammate unaffected: ben never folded, still sees the full subtree.
  const benRows = await domRowIds(benPage);
  const teammateOk = benRows.includes("n-oak-a-2") && benRows.includes("n-oak-a-1");
  // Unfold: re-expansion restores the rows.
  const foldBtn2 = anaPage.locator("[data-m2-id='n-oak-a'] [data-action='fold']");
  if (await foldBtn2.count() > 0) await foldBtn2.first().click();
  else await anaPage.click("[data-m2-id='n-oak-a'] [data-action='fold']");
  await waitUntil(async () => (await m2Probe(anaPage, "folds")) === "0",
    "unfold registered", { timeoutMs: jitter(15000) });
  await waitUntil(async () => {
    const rows = await domRowIds(anaPage);
    return rows.includes("n-oak-a-2") && rows.includes("n-oak-a-1") && rows.includes("n-oak-a-1-1");
  }, "unfolded subtree restored", { timeoutMs: jitter(15000) });
  const unfoldedRows = await domRowIds(anaPage);
  const unfoldOk = unfoldedRows.includes("n-oak-a-2") && unfoldedRows.includes("n-oak-a-1") &&
    unfoldedRows.includes("n-oak-a-1-1");
  recorder.record("win-fold-unfold", foldDisappeared && teammateOk && unfoldOk,
    `foldedRows=${JSON.stringify(foldedRows.slice(0, 8))}; benRows=${JSON.stringify(benRows.slice(0, 8))}; unfoldOk=${unfoldOk}`);

  // 11. New root at TOP (ana scrolled to top): the new root appears at the top
  //     of the list; NO new-items indicator is needed (it is visible).
  await panToExactWorldTop(anaPage, 0);
  await settleCamera(anaPage);
  await pg.sqlScript(insertRootScript("n-new-top", 500, { convId: "conv-new-top" }));
  await waitSql(pg, "new top root committed", async () => (await nodeExists(pg, "n-new-top")),
    { timeoutMs: jitter(10000) });
  await waitUntil(async () => {
    const rows = await domRowIds(anaPage);
    return rows.length > 0 && rows[0] === "n-new-top";
  }, "new root at top visible", { timeoutMs: jitter(15000) });
  const topRows = await domRowIds(anaPage);
  const topIndicator = await indicatorState(anaPage);
  const newRootTopOk = topRows[0] === "n-new-top" && !topIndicator.present;
  recorder.record("win-newroot-top", newRootTopOk,
    `topRows=${JSON.stringify(topRows.slice(0, 4))}; indicator=${JSON.stringify(topIndicator)}`);

  // 12. New root while SCROLLED (ben): server-driven NewRoots indicator.
  //     Wait the ACTUAL committed generation/live + scrolled state BEFORE the
  //     insert: the hint must be attributed to a COMMITTED anchored watch — an
  //     unanchored/top wake silently ABSORBS the newest birth as anchorNow
  //     (M2Session.offscreenNewRoots) and no hint ever ships. At row 100 with
  //     the 80+32 margin a brand-new root sorting at the top may sit ABOVE the
  //     viewport; retention there is B's concern — this observation asserts
  //     the INDICATOR, never row visibility (Ben 8000/501 kept).
  await panToExactWorldTop(benPage, 8000);
  await settleCamera(benPage);
  const benCommitted = await settledLiveSample(benPage);
  let benScroll = await indicatorState(benPage);
  if (benScroll.scrolled !== "true") {
    await waitUntil(async () => {
      benScroll = await indicatorState(benPage);
      return benScroll.scrolled === "true";
    }, "scrolled state before insert", { timeoutMs: jitter(10000) });
  }
  await pg.sqlScript(insertRootScript("n-new-scrolled", 501, { convId: "conv-new-scrolled" }));
  await waitSql(pg, "scrolled new root committed", async () => (await nodeExists(pg, "n-new-scrolled")),
    { timeoutMs: jitter(10000) });
  await waitUntil(async () => {
    const ind = await indicatorState(benPage);
    return ind.present && ind.count >= 1;
  }, "new-root indicator while scrolled", { timeoutMs: jitter(15000) });
  const scrolledIndicator = await indicatorState(benPage);
  const indicatorOk = benScroll.scrolled === "true" && scrolledIndicator.present &&
    scrolledIndicator.count >= 1;
  recorder.record("win-newroot-scrolled-indicator", indicatorOk,
    `benScroll=${JSON.stringify(benScroll)}; committed(gen=${benCommitted?.generation},phase=${benCommitted?.phase}); indicator=${JSON.stringify(scrolledIndicator)}`);

  // 13. Anchor drift after scrolled insertion: a retained canvas-visible card
  //     must not drift more than 2 CSS px, and its SQL flat-order position must
  //     move BEFORE -> AFTER by EXACTLY +1 (one new root sorted above it) once
  //     the NewRoots patch is ACTUALLY APPLIED — the indicator count advancing
  //     proves the patch landed; never merely "committed", never pos > 0.
  //     Sampled only AFTER settled repaint (settleCamera + a repaint poll).
  const benCam = await cameraProbes(benPage);
  const benHits = await hitRects(benPage);
  const retainedId = benHits.length > 2 ? benHits[2].id : (await domRowIds(benPage))[2];
  const retainedBefore = await hitRectFor(benPage, retainedId);
  const flatPreDrift = await flatOrder(pg, { actor: "ben" });
  const posBeforeDrift = flatPreDrift.indexOf(retainedId);
  const indPreDrift = await indicatorState(benPage);
  await pg.sqlScript(insertRootScript("n-new-drift", 502, { convId: "conv-new-drift" }));
  await waitSql(pg, "drift new root committed", async () => (await nodeExists(pg, "n-new-drift")),
    { timeoutMs: jitter(10000) });
  // Wait the patch ACTUALLY APPLIED (indicator count advanced) before measuring.
  let patchApplied = false;
  try {
    await waitUntil(async () => {
      const ind = await indicatorState(benPage);
      return ind.present && ind.count > indPreDrift.count;
    }, "drift patch applied (indicator advanced)", { timeoutMs: jitter(15000) });
    patchApplied = true;
  } catch (e) { /* recorded honestly below — never swallowed silently */ }
  await settleCamera(benPage);
  // Wait for the compensation repaint to settle (bounded poll on the hit rect).
  let driftOk = false;
  let driftDetail = "";
  const driftDeadline = Date.now() + jitter(15000);
  while (Date.now() < driftDeadline) {
    const retainedAfter = await hitRectFor(benPage, retainedId);
    if (retainedAfter !== null && retainedBefore !== null) {
      const drift = Math.abs(retainedAfter.y - retainedBefore.y);
      driftOk = drift <= 2;
      driftDetail = `retained=${retainedId}; before=${JSON.stringify(retainedBefore)}; after=${JSON.stringify(retainedAfter)}; drift=${drift}`;
      if (driftOk) break;
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  // SQL position: EXACTLY +1 (one new root sorted above the retained row).
  const flatAfterDrift = await flatOrder(pg, { actor: "ben" });
  const posAfterDrift = flatAfterDrift.indexOf(retainedId);
  const posShiftOk = posBeforeDrift >= 0 && posAfterDrift === posBeforeDrift + 1;
  recorder.record("win-anchor-drift-2px", patchApplied && driftOk && posShiftOk,
    `${driftDetail}; patchApplied=${patchApplied}; posBefore=${posBeforeDrift}; posAfter=${posAfterDrift}`);

  // 13b. Deep FULLY off-window NewRoots path: genuinely scroll far enough that
  //      consecutive inserts are OUTSIDE the subscription window (anchor±80 +
  //      32 margin) — the server's bounded high-water NewRoots path (per-patch
  //      count 1, high-water advances only when a hint ships), NOT window
  //      patches — and verify the indicator carries the EXACT cumulative count
  //      after EACH consecutive insert (the client accumulates onM2NewRoots
  //      until a jump-to-top clears it). Row 200 (worldTop 16000): window
  //      ~[120,280]; the top-sorting inserts (births 1701-1703, strictly above
  //      every seed/earlier birth) land at rows 0-2 — fully off-window ABOVE
  //      the subscription. Ben stays anchored (never jump-to-top).
  await panToExactWorldTop(benPage, 200 * 80);
  await settleCamera(benPage);
  const deepCommitted = await settledLiveSample(benPage);
  // COMMITTED SUBSCRIPTION ANCHOR: DOM absence alone is NOT off-page proof (a
  // render bug could hide an in-window row). The window is anchored at a real
  // row; the SQL index diff below (relative to this anchor) is the ACTUAL
  // positional proof that the deep roots are outside the subscription window.
  const deepAnchorCam = await cameraProbes(benPage);
  const deepAnchorId = deepAnchorCam !== null && deepAnchorCam.anchor !== null &&
    deepAnchorCam.anchor !== "" ? deepAnchorCam.anchor : null;
  const deepBase = await indicatorState(benPage);
  const deepBaseCount = deepBase.present ? deepBase.count : 0;
  // NON-DISTURBANCE baseline: ben's rendered row set + the SQL flat order of
  // the EXISTING rows before the deep inserts. Off-window NewRoots must NOT
  // touch the subscription window (the high-water path ships a COUNT, never a
  // window patch), so both must be identical after the inserts — the deep case
  // is purely additive and must not disturb later proofs or fixture comparisons.
  const deepVisibleBefore = await domRowIds(benPage);
  const deepFlatBefore = await flatOrder(pg, { actor: "ben" });
  // Passive patch-op baseline (logger installed on benPage at creation): only
  // entries AFTER this base belong to the deep inserts.
  const deepPatchBase = await benPage.evaluate(() => (window.__dfPatchOps ?? []).length);
  const deepNotes = [];
  const deepOffPage = [];
  const deepWire = [];
  let deepOk = deepCommitted.phase === "live";
  for (let i = 1; i <= 3; i++) {
    await pg.sqlScript(insertRootScript(`n-deep-${i}`, 1700 + i, { convId: `conv-deep-${i}` }));
    await waitSql(pg, `deep root ${i} committed`, async () => (await nodeExists(pg, `n-deep-${i}`)),
      { timeoutMs: jitter(10000) });
    let incOk = false;
    try {
      await waitUntil(async () => {
        const ind = await indicatorState(benPage);
        return ind.present && ind.count === deepBaseCount + i;
      }, `deep off-window exact count ${deepBaseCount + i}`, { timeoutMs: jitter(15000) });
      incOk = true;
    } catch (e) {
      deepNotes.push(`insert ${i}: ${errDetail(e)}`);
    }
    deepOk = deepOk && incOk;
    // WIRE proof (passive patch-op log): the bounded high-water NewRoots path
    // fired for this insert (cumulative window-slot NewRoots count >= i) AND no
    // in-window Upsert ever carried a deep root. Off-window roots ride the
    // high-water COUNT path (M2Session offscreenNewRoots), never a window Upsert.
    let wireOk = false;
    try {
      await waitUntil(async () => {
        const ops = await benPage.evaluate((base) => (window.__dfPatchOps ?? []).slice(base), deepPatchBase);
        const winOps = ops.filter((o) => String(o.subId).startsWith("win"));
        const newRootsTotal = winOps.reduce((acc, o) =>
          acc + (o.newRoots ?? []).reduce((a, c) => a + (Number.isFinite(c) ? c : 0), 0), 0);
        const deepUpserts = winOps.flatMap((o) => o.upserts ?? []).filter((id) => /^n-deep-/.test(id));
        return newRootsTotal >= i && deepUpserts.length === 0;
      }, `wire NewRoots cumulative>=${i}, no deep upsert`, { timeoutMs: jitter(10000) });
      wireOk = true;
    } catch (e) {
      deepNotes.push(`insert ${i} wire: ${errDetail(e)}`);
    }
    deepWire.push(`n-deep-${i}:${wireOk ? "wire-ok" : "WIRE-FAIL"}`);
    deepOk = deepOk && wireOk;
    // TRULY OFF-PAGE proof: the inserted root must NOT be rendered ANYWHERE in
    // the DOM (card rows OR the accessible band list) — it is announced only
    // via the bounded NewRoots high-water count, never added to the window.
    // (root_sort_key = -birth, so births 1701-1703 sort ABOVE every existing
    // root; ben stays anchored at row 200, far below.)
    const offPage = !(await domRowIds(benPage)).includes(`n-deep-${i}`);
    deepOffPage.push(`n-deep-${i}:${offPage ? "off-page" : "RENDERED"}`);
    deepOk = deepOk && offPage;
  }
  await settleCamera(benPage);
  // NON-DISTURBANCE: ben's rendered window identical to baseline, and the
  // EXISTING SQL flat order (deep rows filtered out) unchanged — proving the
  // deep inserts reordered nothing and the window subscription was untouched.
  const deepVisibleAfter = await domRowIds(benPage);
  const deepFlatAfter = await flatOrder(pg, { actor: "ben" });
  const existingAfter = deepFlatAfter.filter((id) => !id.startsWith("n-deep-"));
  const windowUnchanged = JSON.stringify(deepVisibleBefore) === JSON.stringify(deepVisibleAfter);
  const orderUnchanged = JSON.stringify(existingAfter) === JSON.stringify(deepFlatBefore);
  deepOk = deepOk && windowUnchanged && orderUnchanged;
  // SQL INDEX DIFF > 112: each deep root's flat-order index must sit MORE THAN
  // 112 rows away from the committed subscription anchor (80 anchor margin + 32
  // overscan = the subscription window boundary). This is the ACTUAL positional
  // proof the roots are outside the window — DOM absence alone could be a render
  // bug. root_sort_key = -birth puts births 1701-1703 at rows 0-2, far above the
  // anchor near row 200.
  const anchorIdx = deepAnchorId !== null ? deepFlatAfter.indexOf(deepAnchorId) : -1;
  const deepIndexDiffs = [];
  let deepIndexOk = anchorIdx >= 0;
  for (let i = 1; i <= 3; i++) {
    const idx = deepFlatAfter.indexOf(`n-deep-${i}`);
    const diff = idx >= 0 && anchorIdx >= 0 ? anchorIdx - idx : -1;
    deepIndexDiffs.push(`n-deep-${i}@${idx}(diff=${diff})`);
    deepIndexOk = deepIndexOk && idx >= 0 && diff > 112;
  }
  deepOk = deepOk && deepAnchorId !== null && deepIndexOk;
  const deepFinal = await indicatorState(benPage);
  recorder.record("win-newroot-deep-offwindow-counts", deepOk,
    `committed(gen=${deepCommitted.generation},phase=${deepCommitted.phase},anchor=${JSON.stringify(deepAnchorId)},anchorIdx=${anchorIdx}); ` +
    `baseCount=${deepBaseCount}; final=${JSON.stringify(deepFinal)}; expect=${deepBaseCount + 3}; ` +
    `offPage=[${deepOffPage.join(",")}]; wire=[${deepWire.join(",")}]; indexDiff=[${deepIndexDiffs.join(",")}]; ` +
    `windowUnchanged=${windowUnchanged}; orderUnchanged=${orderUnchanged}; ` +
    `notes=${JSON.stringify(deepNotes)}`);

  // 14. Anchor-lost fallback: remove the current anchor node; the announcement
  //     must pick the EXACT nearest neighbor from the previous SQL order
  //     (preceding preferred, then following). Newroot insertions in earlier
  //     steps shift ranks, so compute n-oak-a-2's CURRENT rank and pan so it
  //     is the first visible row (the anchor).
  const flatPreAnchor = await flatOrder(pg, { actor: "ben" });
  const a2Rank = flatPreAnchor.indexOf("n-oak-a-2");
  if (a2Rank < 0) throw new Error("n-oak-a-2 not found in flat order");
  // TOP visible != SUBSCRIPTION anchor: maybeRefetchWindow only re-anchors after
  // >= BandRows(40) rows moved, a hasMore EDGE, or an explicit force — and the
  // §12/§13 inserts happened while ben was SCROLLED, so the slot origin
  // (data-window-origin-y) is no longer 0 and rank*80 alone is NOT the app-world
  // target. A ~9-row pan back is also below the 40-row gate (brittle). So:
  //   (a) use the REAL new-root jump-to-top control (the indicator button is
  //       present after §13b) to establish the true SQL top — scrollToTop() sets
  //       anchor=None + topPending, re-watches the top, and rebaseOrigin puts
  //       origin at 0 on arrival. Require anchor=None / advanced gen / live / real ids.
  //   (b) pan to n-oak-a-2's exact app position using the MEASURED origin
  //       translation (target = a2Rank*80 + origin), not a brittle 9-row assumption.
  //   (c) M7 STABLE FOLD (R3 correction): folding n-oak-a-1 re-anchors the
  //       watch at the EXACT CLICKED id — toggleFold -> m7FoldApply ->
  //       maybeRefetchWindow(anchorOverride = Some(nodeId), force=true)
  //       ("never the top or a vanishing child") — so the fold/unfold pair
  //       proves the genuine fold on n-oak-a-1 ITSELF (fresh generations,
  //       exact anchor n-oak-a-1, real child disappearance/reappearance,
  //       restored order). The old assumption (fold anchors at topId, the
  //       top-visible row) is INVALID on this build.
  //   (d) The n-oak-a-2 ANCHOR required by the removal/nearest-neighbour
  //       proof is then forced by a REAL pointer-aligned ctrl-wheel stage
  //       round trip (ForestApp.onM2StageChange anchors the forced watch at
  //       the row nearest lastPointerScreen): compact, then back to the
  //       initial 100% full stage at the SAME physical point — never
  //       aggregate, never state injection. The preceding neighbour (n-oak-a)
  //       and the SQL order are unaffected.
  const indPreJump = await indicatorState(benPage);
  const genPreJump = parseGenStrict((await windowSubProbes(benPage)).generation);
  if (!indPreJump.present) {
    throw new Error(`new-root jump-to-top control not present after deep proofs: ${JSON.stringify(indPreJump)}`);
  }
  await benPage.locator("[data-indicator='new-root']").first().click();
  await waitUntil(async () => {
    const sub = await windowSubProbes(benPage);
    const ph = await m2Probe(benPage, "phase");
    const rows = await domRowIds(benPage);
    const g = parseGenStrict(sub.generation);
    return sub.anchor === "" && ph === "live" && Number.isFinite(g) &&
      Number.isFinite(genPreJump) && g > genPreJump && rows.length > 0;
  }, "jump-to-top: anchor=None, advanced generation, live, real rows", { timeoutMs: jitter(15000) });
  await settleCamera(benPage);
  // (b) MEASURED trusted translation: read the actual slot origin (≈0 after a
  //     jump-to-top, but never assumed) and pan n-oak-a-2's app row to the top.
  const originMeasured = await benPage.evaluate(() => {
    const el = document.querySelector("[data-window-origin-y]");
    const n = el ? Number(el.getAttribute("data-window-origin-y")) : NaN;
    return Number.isFinite(n) ? n : null;
  });
  if (originMeasured === null) {
    throw new Error("data-window-origin-y not finite after jump-to-top (measured translation unavailable)");
  }
  // FIX 2: prove the jump-to-top truly landed at the SQL TOP before trusting the
  // rank translation below — the slot origin must be ~0 AND the DOM's top ids
  // must BE the SQL top ids. A vacuous anchor=None over a stale/non-zero origin
  // (or a window not actually at the top) is NOT a jump-to-top and would make
  // the a2Rank*80 translation silently wrong.
  if (Math.abs(originMeasured) > 0.5) {
    throw new Error(`jump-to-top: slot origin not ~0 after jump-to-top: ${JSON.stringify(originMeasured)}`);
  }
  const sqlTop = (await flatOrder(pg, { actor: "ben" })).slice(0, 3);
  const domTop = (await domRowIds(benPage)).slice(0, 3);
  if (sqlTop.length < 3 || !sqlTop.every((id, i) => domTop[i] === id)) {
    throw new Error(`jump-to-top: DOM top ids ${JSON.stringify(domTop)} != SQL top ids ${JSON.stringify(sqlTop)}`);
  }
  await panToExactWorldTop(benPage, a2Rank * 80 + originMeasured);
  await settleCamera(benPage);
  // (c) GENUINE fold/unfold of n-oak-a-1 with the CORRECT M7 stable-fold
  //     anchor expectation: the forced watch anchors at the EXACT CLICKED id
  //     (n-oak-a-1), with fresh generations and real child
  //     disappearance/reappearance + restored order.
  await waitUntil(async () => {
    const rows = await domRowIds(benPage);
    return rows.includes("n-oak-a-1") && rows.includes("n-oak-a-1-1");
  }, "n-oak-a-1 and its child visible for the genuine fold", { timeoutMs: jitter(15000) });
  const genBeforeFold = parseGenStrict((await windowSubProbes(benPage)).generation);
  await benPage.click("[data-m2-id='n-oak-a-1'] [data-action='fold']");
  // FOLD: fresh generation, live, EXACT anchor n-oak-a-1 (the clicked id),
  // the child n-oak-a-1-1 GENUINELY DISAPPEARS, the folded target stays
  // rendered (its fold control rides the folded row) and the order holds.
  await waitUntil(async () => {
    const sub = await windowSubProbes(benPage);
    const ph = await m2Probe(benPage, "phase");
    const rows = await domRowIds(benPage);
    const g = parseGenStrict(sub.generation);
    return sub.anchor === "n-oak-a-1" && ph === "live" &&
      Number.isFinite(g) && Number.isFinite(genBeforeFold) && g > genBeforeFold &&
      rows.includes("n-oak-a-2") && rows.includes("n-oak-a-1") &&
      !rows.includes("n-oak-a-1-1") &&
      rows.indexOf("n-oak-a-2") < rows.indexOf("n-oak-a-1");
  }, "fold n-oak-a-1: fresh generation, live, exact anchor n-oak-a-1, child disappeared, order restored", { timeoutMs: jitter(15000) });
  const foldEv = await windowSubProbes(benPage); // bounded evidence for the §14 record
  // UNFOLD (the SAME [data-action='fold'] control — it stays rendered while
  // folded): fresh generation, live, exact anchor n-oak-a-1, the child
  // GENUINELY REAPPEARS, full DFS order restored — BEFORE the removal, so the
  // lingering fold cannot corrupt the later final-equivalence (a folded
  // subtree stays absent from the DOM by design).
  const genBeforeUnfold = parseGenStrict((await windowSubProbes(benPage)).generation);
  await benPage.click("[data-m2-id='n-oak-a-1'] [data-action='fold']"); // toggle back = unfold
  await waitUntil(async () => {
    const sub = await windowSubProbes(benPage);
    const ph = await m2Probe(benPage, "phase");
    const rows = await domRowIds(benPage);
    const g = parseGenStrict(sub.generation);
    return sub.anchor === "n-oak-a-1" && ph === "live" &&
      Number.isFinite(g) && Number.isFinite(genBeforeUnfold) && g > genBeforeUnfold &&
      rows.includes("n-oak-a-2") && rows.includes("n-oak-a-1") && rows.includes("n-oak-a-1-1") &&
      rows.indexOf("n-oak-a-2") < rows.indexOf("n-oak-a-1") &&
      rows.indexOf("n-oak-a-1") < rows.indexOf("n-oak-a-1-1");
  }, "unfold n-oak-a-1: fresh generation, live, exact anchor n-oak-a-1, child restored, order restored", { timeoutMs: jitter(15000) });
  const unfoldEv = await windowSubProbes(benPage); // bounded evidence for the §14 record
  // (d) Force the NEW real window watch anchored EXACTLY n-oak-a-2 (required
  //     by the removal/nearest-neighbour proof below) via a REAL pointer-
  //     aligned ctrl-wheel stage round trip — NEVER aggregate, NEVER state
  //     injection. The pointer rides n-oak-a-2's REAL row rect; onM2StageChange
  //     anchors the forced watch at the row nearest lastPointerScreen (the
  //     LATEST recorded pointer position).
  // Ensure n-oak-a-2 is visible first (bounded re-pan on the MEASURED origin —
  // the fold/unfold watches re-anchored at n-oak-a-1, so the origin may have
  // shifted since step (b)).
  for (let leg = 0; leg < 2; leg++) {
    if ((await domRowIds(benPage)).includes("n-oak-a-2")) break;
    const originNow = await benPage.evaluate(() => {
      const el = document.querySelector("[data-window-origin-y]");
      const n = el ? Number(el.getAttribute("data-window-origin-y")) : NaN;
      return Number.isFinite(n) ? n : null;
    });
    if (originNow === null) {
      throw new Error("data-window-origin-y not finite while re-aiming at n-oak-a-2");
    }
    await panToExactWorldTop(benPage, a2Rank * 80 + originNow);
    await settleCamera(benPage);
  }
  const a2Box = await benPage.locator("[data-m2-id='n-oak-a-2']").boundingBox();
  if (a2Box === null) {
    throw new Error("n-oak-a-2 row has no box — cannot aim the pointer-aligned ctrl-wheel at it");
  }
  // AIM POINT: NOT the row-box centre — nearestRow ROUNDS worldY/80, so a
  // centre aim (py≈40 into an 80px slot) sits ON the 0.5 rounding boundary and
  // can snap the NEXT row. Aim 14px (bounded 12..16) into the row's TOP slot
  // instead, measured against the REAL region box.
  const AIM_INSET_PX = 14;
  const regionBox14 = await benPage.locator("[data-region='progressive']").first().boundingBox();
  if (regionBox14 === null) {
    throw new Error("progressive region has no box — cannot measure the pointer aim surface");
  }
  const aimX = a2Box.x + a2Box.width / 2;
  const aimY = a2Box.y + AIM_INSET_PX;
  // PROVE the pointer really rides the progressive surface (List mode: the
  // row element inside the region — the canvas is pointer-events:none).
  const onSurface = await benPage.evaluate(([x, y]) => {
    const el = document.elementFromPoint(x, y);
    if (!el) return { found: false };
    const region = el.closest ? el.closest("[data-region='progressive']") : null;
    return { found: true, tag: el.tagName ?? null, onForest: region !== null };
  }, [aimX, aimY]);
  if (!onSurface.found || !onSurface.onForest) {
    throw new Error(`pointer aim (${aimX},${aimY}) is NOT on the progressive surface: ${JSON.stringify(onSurface)}`);
  }
  // TRUSTED CAMERA TOP MATCH: map the aim point through the MEASURED camera +
  // origin into window-local world Y and require it to sit safely INSIDE the
  // aimed row's 80px slot band (fraction in [0.1, 0.9] — ≥8px from every slot
  // edge and far from the Math.round 0.5 boundary nearestRow would snap on).
  const camAim = await cameraProbes(benPage);
  const originAim = await benPage.evaluate(() => {
    const el = document.querySelector("[data-window-origin-y]");
    const n = el ? Number(el.getAttribute("data-window-origin-y")) : NaN;
    return Number.isFinite(n) ? n : null;
  });
  if (camAim === null || !Number.isFinite(camAim.cameraScale) || !Number.isFinite(camAim.cameraY) || originAim === null) {
    throw new Error(`aim-point camera/origin not measurable: cam=${JSON.stringify(camAim)} origin=${JSON.stringify(originAim)}`);
  }
  const worldYAt = (cam) => (aimY - regionBox14.y) / cam.cameraScale - (cam.cameraY ?? 0);
  const worldY1 = worldYAt(camAim);
  const localY1 = worldY1 - originAim;
  const slotFrac1 = (localY1 / 80.0) - Math.floor(localY1 / 80.0);
  if (!(slotFrac1 >= 0.1 && slotFrac1 <= 0.9)) {
    throw new Error(`aim point is NOT safely inside the aimed row's slot band: worldY=${worldY1.toFixed(2)} localY=${localY1.toFixed(2)} slotFrac=${slotFrac1.toFixed(3)} (need [0.1,0.9]; nearestRow rounds worldY/80)`);
  }
  // OUT: full -> compact at the n-oak-a-2-aligned point (ONE step; exp(-1)
  // lands inside the Compact band, never Aggregate). Require settled live,
  // fresh generation, stage compact, EXACT anchor n-oak-a-2, order restored.
  const genBeforeZoomOut = parseGenStrict((await windowSubProbes(benPage)).generation);
  await wheelAt(benPage, 0, 100, { x: aimX, y: aimY, ctrl: true });
  await settleCamera(benPage);
  await waitUntil(async () => {
    const sub = await windowSubProbes(benPage);
    const ph = await m2Probe(benPage, "phase");
    const stage = await m2Probe(benPage, "stage");
    const rows = await domRowIds(benPage);
    const g = parseGenStrict(sub.generation);
    return sub.anchor === "n-oak-a-2" && ph === "live" && stage === "compact" &&
      Number.isFinite(g) && Number.isFinite(genBeforeZoomOut) && g > genBeforeZoomOut &&
      rows.includes("n-oak-a-2") && rows.includes("n-oak-a-1") &&
      rows.indexOf("n-oak-a-2") < rows.indexOf("n-oak-a-1");
  }, "ctrl-wheel out: compact watch anchored n-oak-a-2, fresh generation, order restored", { timeoutMs: jitter(15000) });
  // ZOOM INVARIANT (out): the pointed WORLD point must be preserved by the
  // pointer-anchored zoom — same physical point, same world Y within 2px.
  const camOut = await cameraProbes(benPage);
  if (camOut === null || !Number.isFinite(camOut.cameraScale) || !Number.isFinite(camOut.cameraY)) {
    throw new Error(`camera not measurable after ctrl-wheel out: ${JSON.stringify(camOut)}`);
  }
  const worldY2 = worldYAt(camOut);
  if (Math.abs(worldY2 - worldY1) > 2.0) {
    throw new Error(`pointed world point NOT invariant across ctrl-wheel out: ${worldY1.toFixed(2)} -> ${worldY2.toFixed(2)} (Δ>2px)`);
  }
  const zoomOutEv = await windowSubProbes(benPage); // bounded evidence
  const zoomOutStage = await m2Probe(benPage, "stage");
  // IN: compact -> full at the SAME physical point (pointer-anchored zoom keeps
  // the pointer's world point fixed, so n-oak-a-2 stays the nearest row). Back
  // to the INITIAL 100% scale + full stage; fresh generation; exact anchor.
  const genBeforeZoomIn = parseGenStrict((await windowSubProbes(benPage)).generation);
  await wheelAt(benPage, 0, -100, { x: aimX, y: aimY, ctrl: true });
  await settleCamera(benPage);
  await waitUntil(async () => {
    const sub = await windowSubProbes(benPage);
    const ph = await m2Probe(benPage, "phase");
    const stage = await m2Probe(benPage, "stage");
    const cam = await cameraProbes(benPage);
    const rows = await domRowIds(benPage);
    const g = parseGenStrict(sub.generation);
    return sub.anchor === "n-oak-a-2" && ph === "live" && stage === "full" &&
      cam !== null && Number.isFinite(cam.cameraScale) && Math.abs(cam.cameraScale - 1) < 1e-6 &&
      Number.isFinite(g) && Number.isFinite(genBeforeZoomIn) && g > genBeforeZoomIn &&
      rows.includes("n-oak-a-2") && rows.includes("n-oak-a-1") &&
      rows.indexOf("n-oak-a-2") < rows.indexOf("n-oak-a-1");
  }, "ctrl-wheel in: full/100% watch anchored n-oak-a-2, fresh generation, order restored", { timeoutMs: jitter(15000) });
  // ZOOM INVARIANT (in): the round trip must return the SAME pointed world
  // point (≤2px), and the exact 100% scale must hold post-gate.
  const camIn = await cameraProbes(benPage);
  if (camIn === null || !Number.isFinite(camIn.cameraScale) || !Number.isFinite(camIn.cameraY)) {
    throw new Error(`camera not measurable after ctrl-wheel in: ${JSON.stringify(camIn)}`);
  }
  const worldY3 = worldYAt(camIn);
  if (Math.abs(worldY3 - worldY1) > 2.0) {
    throw new Error(`pointed world point NOT invariant across the ctrl-wheel round trip: ${worldY1.toFixed(2)} -> ${worldY3.toFixed(2)} (Δ>2px)`);
  }
  const zoomInEv = await windowSubProbes(benPage); // bounded evidence
  const zoomInStage = await m2Probe(benPage, "stage");
  const zoomInScale = (await cameraProbes(benPage)).cameraScale;
  // Settle/pan to the EXACT trusted worldTop for the removal proof (the
  // pointer-anchored round trip may have moved the camera): re-read the
  // measured origin, pan n-oak-a-2's row to the top, require the anchor and
  // order to hold at the trusted position.
  const originFinal = await benPage.evaluate(() => {
    const el = document.querySelector("[data-window-origin-y]");
    const n = el ? Number(el.getAttribute("data-window-origin-y")) : NaN;
    return Number.isFinite(n) ? n : null;
  });
  if (originFinal === null) {
    throw new Error("data-window-origin-y not finite after the ctrl-wheel round trip");
  }
  await panToExactWorldTop(benPage, a2Rank * 80 + originFinal);
  await settleCamera(benPage);
  await waitUntil(async () => {
    const sub = await windowSubProbes(benPage);
    const rows = await domRowIds(benPage);
    return sub.anchor === "n-oak-a-2" &&
      rows.includes("n-oak-a-2") && rows.includes("n-oak-a-1") &&
      rows.indexOf("n-oak-a-2") < rows.indexOf("n-oak-a-1");
  }, "trusted worldTop: n-oak-a-2 top-visible, anchor n-oak-a-2 holds, order restored", { timeoutMs: jitter(15000) });
  const flatBeforeRemove = await flatOrder(pg, { actor: "ben" });
  const expectedNeighbor = expectedNeighborAfterRemoval(flatBeforeRemove, "n-oak-a-2");
  await pg.sqlScript(removeNodeScript("n-oak-a-2", "conv-oak-target"));
  await waitSql(pg, "n-oak-a-2 removed", async () => !(await nodeExists(pg, "n-oak-a-2")),
    { timeoutMs: jitter(10000) });
  await waitUntil(async () => {
    const notice = await m2NoticeOf(benPage);
    return notice !== null && notice.includes("n-oak-a-2");
  }, "anchor-lost announcement", { timeoutMs: jitter(15000) });
  const lostNotice = await m2NoticeOf(benPage);
  const neighborOk = lostNotice !== null &&
    lostNotice.includes(`Nearest visible: ${expectedNeighbor.neighbor}.`) &&
    lostNotice.includes("Anchor n-oak-a-2 is no longer retained.");
  const removedFromDom = !(await domRowIds(benPage)).includes("n-oak-a-2");
  // V4 grave trust (deny-by-default): the removed anchor's grave MUST carry
  // explicit scope (hidden=false + non-null own/root conversation) recorded
  // from ACTUAL pre-delete ancestry — otherwise the read-side trust filter
  // REDACTS it (NULL scope = deny) and the neighbor is never served. Assert
  // the scope directly in the DB, INDEPENDENT of the server and the browser
  // notice, so the visible-position fallback is proven from the source of truth.
  const graveScope = await pg.sqlRow(
    `SELECT (NOT hidden)::int, (own_conversation_id IS NOT NULL)::int,
            (root_conversation_id IS NOT NULL)::int
     FROM node_graves WHERE node_id = 'n-oak-a-2'`);
  const graveScoped = graveScope !== null && graveScope.length === 3 &&
    graveScope[0] === "1" && graveScope[1] === "1" && graveScope[2] === "1";
  recorder.record("win-anchor-lost-fallback", neighborOk && removedFromDom && graveScoped,
    `notice=${JSON.stringify(lostNotice)}; expectedNeighbor=${JSON.stringify(expectedNeighbor.neighbor)}; removedFromDom=${removedFromDom}; graveScope[notHidden,ownConv,rootConv]=${JSON.stringify(graveScope)}; ` +
    `§14evidence{fold{anchor=${foldEv.anchor},gen=${foldEv.generation}(>gen${genBeforeFold})}, ` +
    `unfold{anchor=${unfoldEv.anchor},gen=${unfoldEv.generation}(>gen${genBeforeUnfold})}, ` +
    `zoomOut{anchor=${zoomOutEv.anchor},stage=${zoomOutStage},gen=${zoomOutEv.generation}(>gen${genBeforeZoomOut})}, ` +
    `zoomIn{anchor=${zoomInEv.anchor},stage=${zoomInStage},scale=${zoomInScale},gen=${zoomInEv.generation}(>gen${genBeforeZoomIn})}, ` +
    `pointedWorld{${worldY1.toFixed(2)}->${worldY2.toFixed(2)}->${worldY3.toFixed(2)},maxΔ=${Math.max(Math.abs(worldY2 - worldY1), Math.abs(worldY3 - worldY1)).toFixed(2)}px<=2}, ` +
    `aim{inset=${AIM_INSET_PX}px,slotFrac=${slotFrac1.toFixed(3)},onSurface=${onSurface.onForest}}}`);

  // 15. Resolve canonical pin: clicking a row resolves to its canonical
  //     conversation; the inspector shows the resolved target.
  //     After the §14 removal + earlier inserts n-oak-a is no longer at SQL rank 0
  //     and the slot origin is no longer 0, so a bare panToExactWorldTop(0) is not
  //     reliable. Verify n-oak-a is genuinely RENDERED before clicking (pan to its
  //     measured app position in bounded legs if it is not yet in the committed
  //     retained window) — never click an absent row.
  await ensureRowRendered(benPage, "n-oak-a", pg, "ben");
  await clickRowById(benPage, "n-oak-a");
  await waitUntil(async () => {
    const summary = await inspectorSummary(benPage);
    return summary !== null && summary.includes("n-oak-a") && summary.includes("conv-oak-target");
  }, "canonical pin in inspector", { timeoutMs: jitter(15000) });
  const pinSummary = await inspectorSummary(benPage);
  const selectedRow = await domRows(benPage);
  const selRow = selectedRow.find((r) => r.id === "n-oak-a");
  const pinOk = pinSummary !== null && pinSummary.includes("Selected n-oak-a") &&
    pinSummary.includes("(conversation conv-oak-target)") &&
    selRow !== undefined && selRow.selected === "true";
  recorder.record("win-resolve-canonical-pin", pinOk,
    `summary=${JSON.stringify(pinSummary)}; selected=${selRow?.selected}`);

  // 16. Selection + inspector/history SURVIVE VERIFIED EVICTION: after several
  //     true replacement windows the selected id is absent from the DOM, the
  //     inspector pin persists, and history changes stay live.
  //     Verify n-oak-a is rendered before the (re-)pin click (the second of the
  //     two n-oak-a clicks; never click an absent row).
  await ensureRowRendered(benPage, "n-oak-a", pg, "ben");
  await clickRowById(benPage, "n-oak-a"); // (re)resolve to pin n-oak-a
  const evictGen0 = parseInt((await windowSubProbes(benPage)).generation, 10);
  let evicted = false;
  for (let i = 0; i < 6 && !evicted; i++) {
    await dragPanRows(benPage, 120);
    await settleCamera(benPage);
    const rows = await domRowIds(benPage);
    evicted = !rows.includes("n-oak-a");
  }
  // Several MORE true replacement windows after eviction (bounded), so the
  // eviction is proven across multiple generations, not a single refetch.
  for (let i = 0; i < 2; i++) {
    await dragPanRows(benPage, 120);
    await settleCamera(benPage);
  }
  const evictSub = await windowSubProbes(benPage);
  const evictGens = parseInt(evictSub.generation, 10) - evictGen0;
  const summaryAfterEvict = await inspectorSummary(benPage);
  const pinPersists = summaryAfterEvict !== null && summaryAfterEvict.includes("n-oak-a");
  // History changes stay live: the history slot is INDEPENDENT of the window,
  // so a fresh authorized history read for the (evicted) selected node must
  // include a newly committed event, and the UI history pane must still be
  // present with its paging control enabled (selection pin persists).
  await pg.sqlScript(historyEventsScript("n-oak-a", 1, { startSourceTime: 90000, marker: "evict-live", convId: "conv-oak-target" }));
  await waitSql(pg, "evict-live event committed", async () => {
    const out = await pg.sql(`SELECT count(*) FROM node_events WHERE node_id = 'n-oak-a' AND kind = 'evict-live'`);
    return Number(out.trim()) >= 1;
  }, { timeoutMs: jitter(10000) });
  const freshHist = await freshHistoryRead(server, "ben", "n-oak-a");
  const freshHasNewEvent = Array.isArray(freshHist.rows) &&
    freshHist.rows.some((r) => String(r.kind ?? "") === "evict-live");
  const histRowsVisible = await benPage.evaluate(() => document.querySelectorAll(".history-row").length);
  const pagingEnabled = await benPage.evaluate(() => {
    const b = document.querySelector("[data-action='history-newer']");
    return b !== null && !b.disabled;
  });
  const historyLive = freshHasNewEvent && histRowsVisible > 0 && pagingEnabled;
  recorder.record("win-selection-eviction-survival",
    evicted && evictGens >= 3 && pinPersists && historyLive,
    `evicted=${evicted}; genAdvances=${evictGens}; pinPersists=${pinPersists}; freshHasNewEvent=${freshHasNewEvent}; histRows=${histRowsVisible}; pagingEnabled=${pagingEnabled}`);

  // 17. History multi-page + live: a node with > 50 events pages through the
  //     history slot (the inspector shows ONE page at a time; paging REPLACES).
  //     Totals are computed from SQL (robust to prior steps); a newly committed
  //     event is then proven retrievable (history changes stay live).
  //     The §16 eviction drags leave ben far below the top; a bare
  //     panToExactWorldTop(0) would exceed the 40×300=12000 gesture budget and
  //     stall. Return with a BOUNDED MEASURED pan to n-oak-a's real position and
  //     verify it is rendered before clicking (the anchored true slot, not a
  //     vacuous DOM check).
  await ensureRowRendered(benPage, "n-oak-a", pg, "ben");
  // Measure the ACTUAL pre-existing node_events count for n-oak-a. The SQL
  // fixture (growFixtureScript) seeds conversations/nodes/node_flat but NOT
  // node_events — the in-memory SyntheticForest.nodeEvents (3 for n-oak-a) is the
  // M1 model and never reaches the M2 SQL fixture. Never assume a seeded count:
  // measure the real SQL before, then require the +60 append to be EXACT (base+60).
  const histBase = await waitSql(pg, "history base count readable", async () => {
    const out = await pg.sql(`SELECT count(*) FROM node_events WHERE node_id = 'n-oak-a'`);
    const n = Number(out.trim());
    return Number.isSafeInteger(n) && n >= 0 ? n : false;
  }, { timeoutMs: jitter(10000) });
  await pg.sqlScript(historyEventsScript("n-oak-a", 60, { startSourceTime: 10000, marker: "multipage", convId: "conv-oak-target" }));
  const expectedHistTotal = await waitSql(pg, "multipage events committed (+60 exact)", async () => {
    const out = await pg.sql(`SELECT count(*) FROM node_events WHERE node_id = 'n-oak-a'`);
    const n = Number(out.trim());
    return n === histBase + 60 ? n : false;
  }, { timeoutMs: jitter(10000) });
  await clickRowById(benPage, "n-oak-a");
  const pageSize = 50; // HistoryPageSize
  const page1Expected = Math.min(pageSize, expectedHistTotal);
  await waitUntil(async () => {
    const n = await benPage.evaluate(() => document.querySelectorAll(".history-row").length);
    return n === page1Expected;
  }, `history page 1 (${page1Expected} rows)`, { timeoutMs: jitter(15000) });
  const moreBtn = benPage.locator("[data-action='history-more']");
  const hasMore = await moreBtn.count() > 0 && !(await moreBtn.first().isDisabled());
  const page2Expected = expectedHistTotal - page1Expected;
  let pagedOk = false;
  if (hasMore && page2Expected > 0) {
    await moreBtn.first().click();
    pagedOk = await waitUntil(async () => {
      const n = await benPage.evaluate(() => document.querySelectorAll(".history-row").length);
      return n === page2Expected;
    }, `history page 2 (${page2Expected} rows)`, { timeoutMs: jitter(15000) }).then(() => true).catch(() => false);
  }
  // Live: a newly committed (newest) event is retrievable through the history
  // slot — click history-newer (newest page) and the marker must appear.
  await pg.sqlScript(historyEventsScript("n-oak-a", 1, { startSourceTime: 95000, marker: "multipage-live", convId: "conv-oak-target" }));
  await waitSql(pg, "multipage-live event committed", async () => {
    const out = await pg.sql(`SELECT count(*) FROM node_events WHERE node_id = 'n-oak-a' AND kind = 'multipage-live'`);
    return Number(out.trim()) >= 1;
  }, { timeoutMs: jitter(10000) });
  const newerBtn = benPage.locator("[data-action='history-newer']");
  if (await newerBtn.count() > 0) await newerBtn.first().click();
  const liveOk = await waitUntil(async () => {
    const texts = await benPage.evaluate(() =>
      [...document.querySelectorAll(".history-row")].map((el) => el.textContent ?? ""));
    return texts.some((t) => t.includes("multipage-live"));
  }, "new history event visible", { timeoutMs: jitter(15000) }).then(() => true).catch(() => false);
  const histTotal = await benPage.evaluate(() => document.querySelectorAll(".history-row").length);
  const multipageOk = expectedHistTotal > pageSize && hasMore && pagedOk && liveOk;
  recorder.record("win-history-multipage-live", multipageOk,
    `expectedTotal=${expectedHistTotal}; page1=${page1Expected}; page2=${page2Expected}; histTotal=${histTotal}; hasMore=${hasMore}; paged=${pagedOk}; live=${liveOk}`);

  // 18. Final equivalence: VISIBLE settled DOM + GL, protocol fresh read for
  //     the same request, and an independent bounded fresh SQL read.
  //     The §17 history inspector (selectM2Node) plus history-more/newer paging
  //     can leave the CANVAS out of the measured viewport. The raw grab-pan/wheel
  //     aim at canvasCenter/regionCenter via getBoundingClientRect with NO
  //     scroll-into-view and NO on-canvas proof, so the pointer events land
  //     off-canvas and the camera never moves: the 09:37:29Z run stalled at
  //     worldTop 640 (= n-oak-a flat rank 8, exactly where ensureRowRendered
  //     left it) for all 40 gestures. selectM2Node/historyMore/historyNewer have
  //     NO camera or re-anchor side-effect (ForestApp.scala:1359/1419/1429), so
  //     windowOriginY stays ~0 — this is NOT a product clamp, it is pointer
  //     input missing the surface. Scroll the VISIBLE progressive region / List
  //     surface back into view and PROVE it is inside the measured viewport
  //     BEFORE panning (List mode: the canvas is visibility:hidden +
  //     pointer-events:none — F5, the List replaces the graph — so the REGION
  //     is the real persistent camera surface; row pointer events bubble to
  //     its ForestCameraInput listeners), then pan. Bounded diagnostics if it
  //     still fails, and NEVER
  //     abort the case: win-bounded-window-reads below is an independent
  //     protocol/SQL read and must still record.
  let finalEq = null;
  let finalEqErr = null;
  let windowTopOk = false;
  let windowTopDiag = "";
  try {
    await benPage.locator("[data-region='progressive']").first().scrollIntoViewIfNeeded();
    // POSITIVE MEASURED viewport — never a fabricated fallback.
    const eqVp = benPage.viewportSize();
    if (eqVp === null || !Number.isFinite(eqVp.width) || !Number.isFinite(eqVp.height) ||
        eqVp.width <= 0 || eqVp.height <= 0) {
      throw new Error(`final-equivalence: measured viewport is not positive: ${JSON.stringify(eqVp)}`);
    }
    const eqRegionBox = await benPage.locator("[data-region='progressive']").first().boundingBox();
    const eqRegionInViewport = eqRegionBox !== null && eqRegionBox.x >= 0 && eqRegionBox.y >= 0 &&
      eqRegionBox.y + eqRegionBox.height <= eqVp.height;
    if (!eqRegionInViewport) {
      throw new Error(`progressive region not inside the measured viewport after scrollIntoViewIfNeeded: box=${JSON.stringify(eqRegionBox)} vp=${JSON.stringify(eqVp)}`);
    }
    // PROVE the gesture point hits the VISIBLE forest surface (the region's
    // own centre: a row in List mode — the expected surface, the canvas is
    // pointer-events:none there — or the canvas in Graph mode) and is NOT
    // hidden or covered by a foreign overlay BEFORE any gesture. A row hit is
    // valid (rows live inside the region and their pointer events bubble to
    // the region's camera listeners); the inspector panel is not.
    const eqHit = await benPage.evaluate(() => {
      const region = document.querySelector("[data-region='progressive']");
      if (!region) return { found: false, reason: "region-not-found" };
      const r = region.getBoundingClientRect();
      const cx = r.x + r.width / 2;
      const cy = r.y + r.height / 2;
      const el = document.elementFromPoint(cx, cy);
      if (!el) return { found: true, cx, cy, tag: null, onForest: false };
      const inside = el.closest ? el.closest("[data-region='progressive']") : null;
      return { found: true, cx, cy, tag: el.tagName ?? null, onForest: inside !== null };
    });
    if (!eqHit.found || !eqHit.onForest) {
      throw new Error(`final-equivalence: elementFromPoint at the region centre does not hit the visible progressive forest surface (hidden/covered): ${JSON.stringify(eqHit)}`);
    }
    await panToExactWorldTop(benPage, 0);
    await settleCamera(benPage);
    finalEq = await assertFinalEquivalence(benPage, "ben", "m2-window final");
    // Settled at the TRUE top (worldTop ~ 0): require the SQL ACTUAL top card to
    // be visible — not merely some interior subrange.
    const eqWorldTop = (await settleCamera(benPage)).worldTop;
    if (!Number.isFinite(eqWorldTop) || Math.abs(eqWorldTop) >= 0.5) {
      throw new Error(`window final not settled at the true top (worldTop ${JSON.stringify(eqWorldTop)})`);
    }
    const sqlTopFlat = await flatOrder(pg, { actor: "ben" });
    const sqlTop = sqlTopFlat.length > 0 ? sqlTopFlat[0] : null;
    const domIdsNow = await domRowIds(benPage);
    windowTopOk = sqlTop !== null && domIdsNow.includes(sqlTop);
    windowTopDiag = `worldTop=${eqWorldTop}; sqlTop=${JSON.stringify(sqlTop)}; firstVisible=${JSON.stringify(domIdsNow[0] ?? null)}; sqlTopVisible=${windowTopOk}`;
  } catch (err) {
    finalEqErr = err;
  }
  let finalEqDiag = "";
  if (finalEqErr !== null || finalEq === null || !finalEq.ok || !windowTopOk) {
    try {
      const eqOrigin = await readOriginY(benPage);
      const eqCam = await settleCamera(benPage);
      const eqProbe = await windowSubProbes(benPage);
      const eqBox = await benPage.locator("canvas.progressive-canvas").boundingBox();
      const eqSqlTop = (await flatOrder(pg, { actor: "ben" }))[0] ?? null;
      finalEqDiag = `origin=${JSON.stringify(eqOrigin)}; worldTop=${JSON.stringify(eqCam?.worldTop)}; generation=${JSON.stringify(eqProbe?.generation)}; anchor=${JSON.stringify(eqProbe?.anchor)}; canvasBox=${JSON.stringify(eqBox)}; sqlTop=${JSON.stringify(eqSqlTop)}`;
    } catch (diagErr) {
      finalEqDiag = `diagnostics-unavailable=${diagErr?.message ?? String(diagErr)}`;
    }
  }
  const winFinalOk = finalEq !== null && finalEq.ok && windowTopOk;
  recorder.record("win-final-fresh-read", winFinalOk,
    finalEqErr !== null
      ? `ERROR=${finalEqErr?.message ?? String(finalEqErr)}; ${windowTopDiag}; ${finalEqDiag}`
      : `dom=${finalEq.domCount}; gl=${finalEq.glCount}; proto=${finalEq.protoCount}; sql=${finalEq.sqlCount}; problems=${JSON.stringify(finalEq.problems)}; ${windowTopDiag}; ${finalEqDiag}`);

  // 19. Bounded window reads: no whole-forest download in the window case.
  const boundedProto = await freshWindowRead(server, "ana", { anchor: null, before: 80, after: 80 });
  const boundedSql = await sqlWindowPage(pg, { anchor: null, before: 80, after: 80, actor: "ana" });
  // Bounded by the engine read cap (MaxWindowReadRows 500); the app's 80/80
  // watch reads an extended page (80+80+1+2*32 = 225). NEVER the whole forest.
  const boundedOk = boundedProto.rows.length <= 500 && boundedSql.rows.length <= 500 &&
    boundedProto.rows.length < expected.length;
  recorder.record("win-bounded-window-reads", boundedOk,
    `proto=${boundedProto.rows.length}; sql=${boundedSql.rows.length}; forest=${expected.length}`);
}

// Strict decimal generation parse. data-generation is a counter rendered as a
// plain non-negative integer string ("" until first publish). parseInt ALONE is
// UNSAFE: parseInt("2junk", 10) === 2 and Number.isFinite(2) is TRUE, so a
// junk/NaN generation would silently pass a finite check. Require a PURE decimal
// string that is a safe non-negative integer; anything else is NaN (fail closed).
function parseGenStrict(raw) {
  const s = String(raw ?? "").trim();
  if (!/^\d+$/.test(s)) return NaN;
  const n = Number(s);
  return Number.isSafeInteger(n) && n >= 0 ? n : NaN;
}

// Passive OUTGOING M2 observer (additive). Installed at CONTEXT level so it runs
// alongside — and is ORDER-INDEPENDENT of — the fault injector: the fault script
// sets WrappedWS.prototype = OrigWS.prototype, so wrapping WebSocket.prototype.send
// always wraps the very prototype the app's socket instances inherit (whether this
// runs before or after the fault script). Records ONLY the m2.watch frames'
// type/subId/generation/stage (NEVER payloads). It deliberately does NOT record
// the other m2.* CLIENT frames (m2.applied ACKs, m2.unwatch, m2.resolve, …):
// those would crowd out the bounded watch buffer and evict the very watches this
// evidence depends on. This is the GENUINE outgoing-watch evidence:
// data-generation is the last PUBLISHED generation (DOM), which does NOT advance
// while a generation's frames are held before publish.
const OUT_WATCH_OBSERVER = `
(function () {
  try {
    const proto = window.WebSocket.prototype;
    const origSend = proto.send;
    proto.send = function (data) {
      try {
        if (typeof data === "string" && data.length < 8192) {
          const f = JSON.parse(data);
          if (f && typeof f === "object" && f.type === "m2.watch") {
            const arr = window.__dfOutWatch || (window.__dfOutWatch = []);
            if (arr.length < 80) {
              arr.push({
                type: String(f.type), subId: f.subId == null ? "" : String(f.subId),
                generation: f.generation == null ? null : String(f.generation),
                stage: f.stage == null ? null : String(f.stage),
              });
            }
          }
        }
      } catch (e) { /* passive: never throw, never block the send */ }
      return origSend.apply(this, arguments);
    };
  } catch (e) { /* passive: never throw */ }
})();
`;

// Read the app's current slot origin (data-window-origin-y): the trusted
// translation between a SQL flat rank and its app-world Y (a row at flat rank r
// sits at the viewport top when worldTop = r*pitch + origin). Fail closed
// (null) when absent / non-finite.
async function readOriginY(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-window-origin-y]");
    const n = el ? Number(el.getAttribute("data-window-origin-y")) : NaN;
    return Number.isFinite(n) ? n : null;
  });
}

// Pan to an exact worldTop in BOUNDED measured legs. panToExactWorldTop carries
// a 40-gesture × 300px = 12000 world budget; a long return (e.g. after the §16
// eviction drags) would stall short of the target. Each leg stays within budget
// and re-reads the settled position; a bounded leg count keeps it honest.
async function panWorldTopBounded(page, target, { maxLegs = 10 } = {}) {
  for (let leg = 0; leg < maxLegs; leg++) {
    const cur = (await settleCamera(page)).worldTop;
    if (!Number.isFinite(cur)) {
      throw new Error(`worldTop not finite during bounded pan: ${JSON.stringify(cur)}`);
    }
    if (Math.abs(target - cur) < 0.5) return cur;
    const legTarget = cur + Math.max(-9000, Math.min(9000, target - cur));
    await panToExactWorldTop(page, legTarget);
  }
  const fin = (await settleCamera(page)).worldTop;
  if (Math.abs(fin - target) >= 0.5) {
    throw new Error(`panWorldTopBounded: could not reach ${target} (at ${fin})`);
  }
  return fin;
}

// Verify `id` is genuinely RENDERED before it is clicked (NEVER click an absent
// row). A GLOBAL flat rank only composes with the slot origin when the window is
// at the TRUE top (origin ~0, the window starting at global rank 0); pairing a
// global rank with a NON-ZERO local retained-slot origin (the prior bug) mis-
// translates the row. So: return to the top in realistic bounded legs FIRST, then
// pan to the row's app position, and REQUIRE the row — THROW if it is still
// absent (NEVER return false for a caller to ignore, which would click a row
// that is not in the DOM). panWorldTopBounded's bounded legs keep every gesture
// inside the 12000 world budget (no single-gesture cap stall).
async function ensureRowRendered(page, id, pg, actor) {
  if ((await domRowIds(page)).includes(id)) return true;
  // Return to the TRUE top via realistic bounded legs so the GLOBAL rank and the
  // slot origin compose correctly (origin ~0 at the top).
  await panWorldTopBounded(page, 0);
  await settleCamera(page);
  if ((await domRowIds(page)).includes(id)) return true;
  const flat = await flatOrder(pg, { actor });
  const rank = flat.indexOf(id);
  if (rank < 0) throw new Error(`ensureRowRendered: ${id} not in flat order (cannot pan to it)`);
  const origin = await readOriginY(page);
  if (origin === null) throw new Error(`ensureRowRendered: data-window-origin-y not finite while locating ${id}`);
  // Bounded measured legs avoid the single-gesture 12000 budget cap.
  await panWorldTopBounded(page, rank * 80 + origin);
  await settleCamera(page);
  // REQUIRE the row or THROW — a silent false would let the caller click absent.
  if (!(await domRowIds(page)).includes(id)) {
    const at = (await settleCamera(page)).worldTop;
    throw new Error(`ensureRowRendered: ${id} still not rendered after bounded pan to flat rank ${rank} (worldTop ${JSON.stringify(at)})`);
  }
  return true;
}

// --- case: m2-zoom -----------------------------------------------------------

async function caseM2Zoom(contexts) {
  await setupM2Fixture();
  const expected = expectedDfsOrder();

  const anaCtx = await m2WorkerContext(contexts, "ana");
  // Passive outgoing-watch observer (context-level; order-independent of the
  // fault injector). Installed BEFORE navigation so it wraps the app's socket.
  await anaCtx.addInitScript(OUT_WATCH_OBSERVER);
  // Passive fault wrapper installed BEFORE navigation so section 10 can arm it
  // at runtime via armFault. m2FaultInitScript({}) builds the slots with
  // armed=false, so the WebSocket wrapper is transparent until armed and the
  // native static constants (camera limits, layout, protocol) are untouched.
  const anaPage = await openM2App(anaCtx, server, { initScript: m2FaultInitScript({}) });
  const active = await assertProgressiveActive(anaPage, { where: "zoom activation" });
  if (!active) throw new Error("progressive app not active for zoom case");

  // 1. Real wheel + ctrl-wheel stage transitions. Current input model:
  //    plain wheel = PAN (content-clamped); ctrl-wheel = pointer-anchored
  //    ZOOM (factor exp(-deltaY * 0.01)). Stage changes REPLACE the window at
  //    an advanced generation.
  const gen0 = parseInt((await windowSubProbes(anaPage)).generation, 10);
  // Plain wheel pans (worldTop changes, scale stays 1).
  await wheelPan(anaPage, 400);
  await settleCamera(anaPage);
  let cam = await cameraProbes(anaPage);
  const panOk = cam.worldTop > 1 && cam.scale === 1;
  // Reset (keyboard "0").
  await focusRegionRow(anaPage);
  await keyboardPress(anaPage, "0");
  await settleCamera(anaPage);
  // ctrl-wheel out: full -> compact -> aggregate.
  await wheelZoomStep(anaPage, { out: true, times: 1 });
  await settleCamera(anaPage);
  const stageCompact = await m2Probe(anaPage, "stage");
  await wheelZoomStep(anaPage, { out: true, times: 1 });
  await settleCamera(anaPage);
  const stageAggregate = await m2Probe(anaPage, "stage");
  // ctrl-wheel in: aggregate -> compact -> full.
  await wheelZoomStep(anaPage, { out: false, times: 1 });
  await settleCamera(anaPage);
  const stageCompact2 = await m2Probe(anaPage, "stage");
  await wheelZoomStep(anaPage, { out: false, times: 1 });
  await settleCamera(anaPage);
  const stageFull = await m2Probe(anaPage, "stage");
  const genAfter = parseInt((await windowSubProbes(anaPage)).generation, 10);
  const wheelOk = panOk && stageCompact === "compact" && stageAggregate === "aggregate" &&
    stageCompact2 === "compact" && stageFull === "full" && genAfter > gen0;
  recorder.record("zoom-real-wheel-stage", wheelOk,
    `panOk=${panOk}; stages=${stageCompact}->${stageAggregate}->${stageCompact2}->${stageFull}; gen ${gen0}->${genAfter}`);

  // 2. Measured actual aggregate counts: at the aggregate stage the window
  //    carries roots only, and each root's aggregateRuns is the MEASURED
  //    descendant count (SQL vdc) — not a fabricated number.
  await wheelZoomStep(anaPage, { out: true, times: 2 });
  await settleCamera(anaPage);
  const aggStage = await m2Probe(anaPage, "stage");
  const aggProto = await freshWindowRead(server, "ana", { anchor: null, before: 80, after: 80, stage: "aggregate" });
  const aggRows = aggProto.nodes.filter((n) => n.depth === 0);
  const vdcA = (await flatRow(pg, "n-oak-a")).vdc;
  const vdcB = (await flatRow(pg, "n-oak-b")).vdc;
  const vdcG0 = (await flatRow(pg, "n-win-g000")).vdc;
  const runsA = aggRows.find((n) => n.id === "n-oak-a")?.aggregateRuns;
  const runsB = aggRows.find((n) => n.id === "n-oak-b")?.aggregateRuns;
  const runsG0 = aggRows.find((n) => n.id === "n-win-g000")?.aggregateRuns;
  const domAgg = await domRowIds(anaPage);
  const aggDepthOk = aggRows.every((n) => n.depth === 0);
  const measuredOk = aggStage === "aggregate" && aggDepthOk &&
    runsA === vdcA && runsB === vdcB && runsG0 === vdcG0 && domAgg.length > 0;
  recorder.record("zoom-aggregate-measured-count", measuredOk,
    `stage=${aggStage}; aggRows=${aggRows.length}; runsA=${runsA}/${vdcA}; runsB=${runsB}/${vdcB}; runsG0=${runsG0}/${vdcG0}; dom=${domAgg.length}`);

  // 3. Expand members (no claim): clicking an aggregate row zooms to that
  //    cluster via a fresh compact Watch — NEVER a claim action. The no-claim
  //    property is proven with EXACT SQL (conversation owner/rev), scoped
  //    audit/journal/receipts, the inspector, and each stage's OWN badge read
  //    from the progressive row — NOT a cross-stage badgeOf() comparison
  //    (aggregate roots carry no claim badge by design, contract §5, and
  //    badgeOf() defaults to the unrelated M1 TARGET card).
  const convsBefore = await pg.sql(
    `SELECT conversation_id, owner_id, claim_rev FROM conversations ORDER BY conversation_id`);
  const targetConvBefore = await pg.conversationRow("conv-oak-target");
  const auditBefore = await pg.auditRows();
  const journalBefore = await pg.journalRows();
  const receiptsBefore = await pg.receiptRows("ana");
  // Aggregate stage: the clicked root carries NO claim badge by design (§5).
  // B's m2ClaimBadge ALWAYS emits the (empty) [data-claim-rev]/[data-claim-owner]
  // spans, so tag absence is NOT the signal — check there is no DISPLAYED
  // value and no owner instead.
  const aggRootBadge = await anaPage.evaluate(() => {
    const row = document.querySelector('[data-m2-id="n-win-g000"]');
    if (!row) return { present: false };
    const rev = row.querySelector("[data-claim-rev]");
    const owner = row.querySelector("[data-claim-owner]");
    return {
      present: true,
      revText: rev ? rev.textContent.trim() : null,
      ownerAttr: owner ? (owner.getAttribute("data-claim-owner") ?? "") : null,
    };
  });

  await clickRowById(anaPage, "n-win-g000"); // aggregate click -> zoomToCluster
  await waitUntil(async () => (await m2Probe(anaPage, "stage")) === "compact",
    "aggregate expansion to compact", { timeoutMs: jitter(15000) });
  await waitUntil(async () => {
    const rows = await domRowIds(anaPage);
    return rows.includes("n-win-g000-c000") && rows.includes("n-win-g000-c001");
  }, "cluster members rendered", { timeoutMs: jitter(15000) });
  const expandedRows = await domRowIds(anaPage);

  const convsAfter = await pg.sql(
    `SELECT conversation_id, owner_id, claim_rev FROM conversations ORDER BY conversation_id`);
  const targetConvAfter = await pg.conversationRow("conv-oak-target");
  const auditAfter = await pg.auditRows();
  const journalAfter = await pg.journalRows();
  const receiptsAfter = await pg.receiptRows("ana");
  const inspectorAfterExpand = await inspectorSummary(anaPage);
  // Compact stage: the unclaimed cluster members show no claim value/owner.
  const memberBadges = await anaPage.evaluate(() => {
    const out = {};
    for (const id of ["n-win-g000-c000", "n-win-g000-c001"]) {
      const row = document.querySelector(`[data-m2-id="${id}"]`);
      if (!row) { out[id] = { present: false }; continue; }
      const rev = row.querySelector("[data-claim-rev]");
      const owner = row.querySelector("[data-claim-owner]");
      out[id] = {
        present: true,
        revText: rev ? rev.textContent.trim() : null,
        ownerAttr: owner ? (owner.getAttribute("data-claim-owner") ?? "") : null,
      };
    }
    return out;
  });

  // Real member IDs rendered (the cluster's actual children).
  const membersReal = expandedRows.includes("n-win-g000-c000") &&
    expandedRows.includes("n-win-g000-c001");
  // NO claim side-effect: conversation owner/rev byte-identical, the target
  // conversation untouched, and audit/journal/receipts unchanged.
  const noClaimSql = convsBefore === convsAfter &&
    JSON.stringify(targetConvBefore) === JSON.stringify(targetConvAfter) &&
    JSON.stringify(auditBefore) === JSON.stringify(auditAfter) &&
    JSON.stringify(journalBefore) === JSON.stringify(journalAfter) &&
    JSON.stringify(receiptsBefore) === JSON.stringify(receiptsAfter);
  // No inspector conversation selected by the expand click.
  const noInspectorSelection = inspectorAfterExpand === "" ||
    /No conversation selected/i.test(inspectorAfterExpand);
  // Stage-specific OWN badge (no displayed value, no owner — NOT tag absence):
  // the aggregate root and the compact members must all show an EMPTY claim
  // rev and no owner (B's m2ClaimBadge always emits the spans, empty).
  const badgeEmpty = (b) => b.present === true && b.revText === "" &&
    (b.ownerAttr === "" || b.ownerAttr === null);
  const badgesOk = badgeEmpty(aggRootBadge) &&
    Object.values(memberBadges).every(badgeEmpty);
  const expandOk = membersReal && noClaimSql && noInspectorSelection && badgesOk;
  recorder.record("zoom-expand-members-no-claim", expandOk,
    `members=${expandedRows.filter((r) => r.startsWith("n-win-g000-c")).length}; ` +
    `noClaimSql=${noClaimSql}; inspector=${JSON.stringify(inspectorAfterExpand)}; ` +
    `aggRootBadge=${JSON.stringify(aggRootBadge)}; memberBadges=${JSON.stringify(memberBadges)}`);

  // 4. Compact -> full transition.
  await wheelZoomStep(anaPage, { out: false, times: 1 });
  await settleCamera(anaPage);
  const fullStage = await m2Probe(anaPage, "stage");
  const fullRows = await domRowIds(anaPage);
  const compactFullOk = fullStage === "full" && fullRows.length > 0;
  recorder.record("zoom-compact-full", compactFullOk, `stage=${fullStage}; rows=${fullRows.length}`);

  // 5. Reduced motion: the context is created with prefers-reduced-motion:
  //    reduce; the camera SNAPS (no interpolation). Assert the motion probe and
  //    that a zoom gesture converges immediately.
  const motion = await m2Probe(anaPage, "motion");
  await wheelZoomStep(anaPage, { out: true, times: 1 });
  const snapCam = await settleCamera(anaPage, { timeoutMs: 3000 });
  const reducedOk = motion === "reduced" && snapCam !== null;
  recorder.record("zoom-reduced-motion", reducedOk, `motion=${motion}; settled=${JSON.stringify(snapCam)}`);
  // Back to full.
  await wheelZoomStep(anaPage, { out: false, times: 1 });
  await settleCamera(anaPage);

  // 6. (MOVED into §7b) The REAL GL hit-selection click no longer runs here:
  //    in List mode the canvas is visibility:hidden + pointer-events:none
  //    (F5 — the List replaces the graph), so a coordinate click at canvas
  //    coordinates lands on an OVERLAPPING List row — that is NOT a real GL
  //    click. §7b performs it on the VISIBLE Graph after entry (elementFrom
  //    Point-proven canvas under the pointer, fresh visible hit, exact
  //    singleton), and the ORIGINAL `zoom-gl-hit-selection` observation is
  //    recorded there — after §7b, before §8 — followed by `zoom-active-
  //    picking` (pickingOk AND graphPickOk, both details, ONE original id).
  //    The existing inventory and record order are preserved; no extra ID.
  let hits = [];
  // Real GL hit-selection flags (set by §7b on the visible Graph).
  let glHitOk = false;
  let glHitDetail = "";

  // 7. Proper active picking on the LIVE LIST surface: 3 DISTINCT ACTIVE
  //    canvas hits that are TRUSTED expected-order rows, each REALLY picked
  //    through its ACCESSIBLE band-list row click (List mode: the canvas is
  //    visibility:hidden + pointer-events:none — F5 — so coordinate clicks
  //    there are NOT real picks), each requiring an exact singleton selection.
  //    Geometry is checked against the origin-aware prediction: the
  //    render origin is READ from B's bounded picking diagnostics
  //    (data-window-origin-y / data-visible-slots, contract §10) and asserted
  //    VALID against stable-id/projection and top history — NEVER inferred
  //    from, or fit to, GL hit coordinates (a hit-fitted origin cannot catch a
  //    common bad offset; the previous reference-median / fallback-mutual
  //    approaches are REJECTED). Expected screen top of a trusted row:
  //    (origin + idx*pitch - worldTop) * scale, gated at <= 4 CSS px. Unknown
  //    visible ids are NOT silently filtered away: ANY unexpected hit id is
  //    explicitly rejected before the 3 distinct selections. The below-canvas
  //    .band-list DOM rows are never used as the reference.
  let pickingOk = true;
  let pickingDetail = "";
  try {
    // LIVE LIST-MODE prerequisite: this strict gate (pitch 80, slot world)
    // IS the List surface geometry — closing the List switches the ACTUAL
    // layout to M6GraphLayout (300x105 cards, parent-centered, step 122),
    // so §7 runs BEFORE any mode switch, on the live List. The REAL toolbar
    // toggle only (openM2App normally leaves it open; re-assert, never a DOM
    // override).
    const listBtn7 = anaPage.locator('button[data-action="list-view"]');
    await listBtn7.waitFor({ state: "visible", timeout: jitter(10000) });
    if ((await listBtn7.getAttribute("aria-pressed")) !== "true") {
      await listBtn7.click();
    }
    await waitUntil(async () => {
      const aria = await listBtn7.getAttribute("aria-pressed");
      const attr = await anaPage.evaluate(() =>
        document.querySelector(".darkforest-screen")?.getAttribute("data-list-view") ?? null);
      return aria === "true" && attr === "true";
    }, "live List-mode surface before the strict picking gate", { timeoutMs: jitter(10000) });
    hits = await hitRects(anaPage);
    // Do NOT filter away unknown visible ids: ANY hit id outside the trusted
    // expected order is an explicit rejection (fail the observation), checked
    // BEFORE the 3 distinct selections and the 4px geometry gate.
    const unexpected = hits.filter((h) => !expected.includes(h.id));
    if (unexpected.length > 0) {
      throw new Error(`unexpected hit ids not in trusted expected order: ${unexpected.map((h) => h.id).join(",")}`);
    }
    // FRESH List-mode canvas box for the visible-hit sampling: in List mode
    // the canvas keeps a REAL laid-out rect (F5 inset:0) even though it is
    // visibility:hidden — the sample uses its SIZE only, never clicks it.
    const canvasBox = await anaPage.locator("canvas.progressive-canvas").boundingBox();
    const sample = canvasBox
      ? visibleHitCenters(hits, canvasBox.width, canvasBox.height, 3)
      : [];
    if (sample.length < 3) {
      throw new Error(`need 3 distinct visible hits, got ${sample.length} (hits=${hits.length})`);
    }
    // PRE-selection stable-id anchor + stage + origin metadata: the selections
    // must NOT rebase the view. Re-read POST-selection; any anchor/stage/origin
    // change invalidates a single-origin prediction and is recorded.
    // Read from the element that ACTUALLY CARRIES [data-window-origin-y] (the
    // progressive region binds data-window-origin-y / data-visible-slots /
    // data-anchor / data-stage together), never a guessed container. A missing
    // element yields found=false and fails closed below.
    const readPickDiag = () => anaPage.evaluate(() => {
      const el = document.querySelector("[data-window-origin-y]");
      const d = el ? el.dataset : {};
      return {
        found: el !== null,
        region: el ? (el.getAttribute("data-region") ?? "") : null,
        originY: d.windowOriginY !== undefined && d.windowOriginY !== "" ? Number(d.windowOriginY) : null,
        visibleSlots: d.visibleSlots ?? null,
        anchor: d.anchor ?? "",
        stage: d.stage ?? null,
      };
    });
    const preDiag = await readPickDiag();
    // GEOMETRY PRE-READ for the pre/post comparison: the sampled ids' hit
    // rects BEFORE any pick (the strict prediction stays valid only if the
    // picks never moved the slot world).
    const rectPre = new Map();
    for (const { hit } of sample) rectPre.set(hit.id, { x: hit.x, y: hit.y, w: hit.w, h: hit.h });
    for (const { hit } of sample) {
      // REAL pick on the ACCESSIBLE row (List mode: rows are the visible,
      // clickable forest surface). Each pick must yield the EXACT singleton
      // selection: this row selected, nothing else.
      await clickRowById(anaPage, hit.id);
      await waitUntil(async () => {
        const rows = await domRows(anaPage);
        const sel = rows.filter((r) => r.selected === "true").map((r) => r.id);
        return sel.length === 1 && sel[0] === hit.id;
      }, `active picking ${hit.id} (exact singleton selection)`, { timeoutMs: jitter(10000) });
    }
    // Geometry — origin-aware, NEVER fit to GL coordinates. The app's render
    // origin moves with window rebases (ForestApp.rebaseOrigin: rows render at
    // `origin + slot*pitch`; the camera worldTop is NEVER shifted), so
    // rowScreenY(idx, cam) alone is wrong after any rebase (07:08:41 evidence:
    // EXACTLY -4 slots = -320 world px at scale 1.630969 => 521.9 px). B's
    // bounded picking diagnostics (contract §10) give the ACTUAL origin:
    //   data-window-origin-y  and  data-visible-slots='<from>-<until>|pitch=<p>|origin=<o>'
    // The origin is READ from those diagnostics and asserted VALID against
    // stable-id/projection and top history — NEVER inferred from, or fit to,
    // GL hit coordinates (a hit-fitted origin cannot catch a common bad
    // offset; the previous reference-median / fallback-mutual is REJECTED).
    const cam = await cameraProbes(anaPage);
    const diag = await readPickDiag();
    if (!diag.found || diag.originY === null || diag.visibleSlots === null) {
      throw new Error(`picking diagnostics missing (element carrying [data-window-origin-y] / data-visible-slots required; B contract §10): ${JSON.stringify(diag)}`);
    }
    const vsMatch = /^(\d+)-(\d+)\|pitch=([0-9.]+)\|origin=(-?[0-9.eE+]+)$/.exec(String(diag.visibleSlots).trim());
    if (!vsMatch) {
      throw new Error(`data-visible-slots malformed: '${diag.visibleSlots}'`);
    }
    const visFrom = parseInt(vsMatch[1], 10);
    const visUntil = parseInt(vsMatch[2], 10);
    const visPitch = Number(vsMatch[3]);
    const visOrigin = Number(vsMatch[4]);
    // FAIL-CLOSED finite validation: EVERY numeric input to the prediction must
    // be finite. A NaN/Infinity would silently PASS the <=4px gate
    // (Math.abs(NaN) > 4 is false), so non-finite pitch/range/scale/origin MUST
    // fail the observation instead of slipping through.
    if (!Number.isFinite(visFrom) || !Number.isFinite(visUntil)) {
      throw new Error(`visible slot range not finite: '${diag.visibleSlots}'`);
    }
    if (!Number.isFinite(visPitch)) {
      throw new Error(`visible pitch not finite: '${vsMatch[3]}'`);
    }
    if (!Number.isFinite(visOrigin) || !Number.isFinite(diag.originY)) {
      throw new Error(`origin not finite: data-window-origin-y='${diag.originY}', visible-slots origin='${vsMatch[4]}'`);
    }
    if (cam === null || !Number.isFinite(cam.worldTop) || !Number.isFinite(cam.cameraScale)) {
      throw new Error(`camera diagnostics not finite (worldTop/cameraScale): ${JSON.stringify(cam)}`);
    }
    const geomNotes = [];
    // --- STRUCTURAL VALIDATION of the origin (independent of GL hits) ---
    // (1) internal consistency: the two origin renderings must agree.
    if (Math.abs(visOrigin - diag.originY) > 1e-6) {
      throw new Error(`origin mismatch: data-window-origin-y=${diag.originY} vs data-visible-slots origin=${visOrigin}`);
    }
    // (2) trusted layout pitch (ForestLayout RowHeight 72 + RowGap 8).
    if (visPitch !== 80) {
      throw new Error(`visible pitch ${visPitch} != trusted layout pitch 80`);
    }
    const origin = diag.originY;
    // (3) TOP HISTORY: at the top (no anchor) the origin is 0 — the hard
    //     rebase invariant (topPending/anchor-None puts slot 0 at app 0).
    const atTop = diag.anchor === "";
    if (atTop && Math.abs(origin) > 1e-6) {
      throw new Error(`top history violated: anchor='' but origin=${origin} (must be 0)`);
    }
    // (4) STABLE-ID/PROJECTION: WHEN AN ANCHOR EXISTS, its TRUSTED DFS slot
    //     must lie within the drawn slot range (the watch anchor is drawn),
    //     within the ForestLayout overscan tolerance; the range must be valid.
    //     At the TOP (anchor === "") there is no anchor to project — the top
    //     invariant (3) is the oracle there — so this check is skipped.
    const anchorId = diag.anchor !== "" ? diag.anchor : null;
    const anchorSlot = anchorId !== null ? expected.indexOf(anchorId) : -1;
    if (visUntil < visFrom) {
      throw new Error(`visible slot range inverted: ${visFrom}-${visUntil}`);
    }
    const OVERSCAN = 32; // ForestLayout OverscanRows
    if (anchorId !== null) {
      if (anchorSlot < 0) {
        throw new Error(`anchor '${anchorId}' not in trusted DFS order`);
      }
      if (anchorSlot < visFrom - OVERSCAN || anchorSlot > visUntil + OVERSCAN) {
        throw new Error(`anchor slot ${anchorSlot} outside drawn range ${visFrom}-${visUntil} (±${OVERSCAN} overscan) — origin/window inconsistent with projection`);
      }
    }
    geomNotes.push(`origin=${origin}(validated:consistent+pitch+top+anchor-drawn); vis=${visFrom}-${visUntil}; anchor=${anchorId ?? "none"}(slot=${anchorSlot})`);
    // --- derive the expected translation (validated origin + trusted slot + camera) ---
    const expectedTop = (idx) => (origin + idx * visPitch - cam.worldTop) * cam.cameraScale;
    // SQL cross-check: the sampled ids' relative order must match the trusted
    // DFS order (increasing trusted indices) — hand/SQL DFS, not app state.
    let orderOk = true;
    for (let i = 1; i < sample.length; i++) {
      if (expected.indexOf(sample[i].hit.id) <= expected.indexOf(sample[i - 1].hit.id)) orderOk = false;
    }
    if (!orderOk) {
      throw new Error(`sampled hits violate trusted DFS order: ${sample.map((v) => v.hit.id).join(",")}`);
    }
    // Final gate: each SELECTED hit within <= 4 CSS px of the predicted top.
    for (const { hit } of sample) {
      const idx = expected.indexOf(hit.id);
      const predictedTop = expectedTop(idx);
      const drift = Math.abs(predictedTop - hit.y);
      geomNotes.push(`${hit.id}:pred=${predictedTop.toFixed(1)},y=${hit.y.toFixed(1)},drift=${drift.toFixed(1)},idx=${idx}`);
      if (drift > 4) {
        throw new Error(`hit ${hit.id} y=${hit.y} drifts ${drift.toFixed(1)}px from predicted ${predictedTop.toFixed(1)} (idx=${idx}, worldTop=${cam.worldTop}, scale=${cam.cameraScale}, origin=${origin}, vis=${visFrom}-${visUntil})`);
      }
    }
    // POST-selection re-read: the selections must NOT have rebased the view. A
    // pre->post geometry change (anchor/stage/origin, or the diagnostics going
    // missing/non-finite) INVALIDATES the single-origin prediction the gate
    // above used, so it is REJECTED (fail the observation) — never merely logged.
    const postDiag = await readPickDiag();
    if (postDiag.anchor !== preDiag.anchor || postDiag.stage !== preDiag.stage ||
        !postDiag.found || postDiag.originY === null || !Number.isFinite(postDiag.originY) ||
        Math.abs(postDiag.originY - origin) > 1e-6) {
      throw new Error(`REBASE during picking — geometry changed pre->post, single-origin prediction invalid: anchor ${preDiag.anchor}->${postDiag.anchor}, stage ${preDiag.stage}->${postDiag.stage}, origin ${origin}->${postDiag.originY}`);
    }
    // GEOMETRY POST-READ: the sampled ids' hit rects must be STABLE across
    // the row picks (<= 4 CSS px per axis/extent) — compare pre/post, never
    // refit anything.
    const hitsPostSel = await hitRects(anaPage);
    for (const { hit } of sample) {
      const before = rectPre.get(hit.id);
      const after = hitsPostSel.find((h) => h.id === hit.id);
      if (!after) {
        throw new Error(`hit ${hit.id} vanished post-pick (pre=${JSON.stringify(before)})`);
      }
      const driftSel = Math.max(Math.abs(after.x - before.x), Math.abs(after.y - before.y),
        Math.abs(after.w - before.w), Math.abs(after.h - before.h));
      if (driftSel > 4) {
        throw new Error(`hit ${hit.id} drifted ${driftSel.toFixed(1)}px across the picks: ${JSON.stringify(before)} -> ${JSON.stringify(after)}`);
      }
    }
    pickingDetail = `picked=${sample.map((v) => v.hit.id).join(",")}; worldTop=${cam.worldTop}; scale=${cam.cameraScale}; ` +
      `anchor=${anchorId ?? "none"}(slot=${anchorSlot}); stage=${preDiag.stage}; geom=${geomNotes.join("|")}`;
  } catch (err) {
    pickingOk = false;
    pickingDetail = errDetail(err);
  }
  // (The zoom-active-picking record is DEFERRED until after §7b: it records
  // pickingOk AND graphPickOk under the ONE original id — see below.)

  // 7b. INDEPENDENT active-picking proof in the VISIBLE WebGL GRAPH (separate
  //    from §7's List-mode slot gate): closing the List switches the ACTUAL
  //    layout from compact slots (pitch 80) to M6GraphLayout (300x105 cards,
  //    parent-centered, step 122) — so this proof runs on GRAPH geometry and
  //    NEVER reuses §7's pitch-80 prediction, and NO origin is ever fitted
  //    from hits. Enter Graph via the REAL list-view toggle, reset to the
  //    normal 100% view via the real "0" key, require a genuinely NONBLANK
  //    graph, then pick THREE distinct trusted actually-visible ids in trusted
  //    DFS order (rejecting EVERY unexpected hit id): fresh geometry per
  //    bounded re-derivation ATTEMPT (3; every published hit must be the
  //    variant===3 graph card), real mouse clicks at real canvas
  //    centers, exact singleton MOUNTED selection after each pick, no
  //    anchor/origin/camera change and <=4px per-hit drift across the
  //    sequence, plus one negative click (an empty-world point derived from
  //    real hit rects — a no-op by app semantics). The case continues on
  //    failure (independent try/catch).
  let graphPickOk = false;
  let graphPickDetail = "";
  let gAttempt = 0;
  try {
    const { sampleRegion } = await import("./png.mjs");
    // Enter GRAPH via the REAL toolbar toggle (never a DOM/style override).
    const gBtn = anaPage.locator('button[data-action="list-view"]');
    await gBtn.waitFor({ state: "visible", timeout: jitter(10000) });
    if ((await gBtn.getAttribute("aria-pressed")) === "true") await gBtn.click();
    await waitUntil(async () => {
      const aria = await gBtn.getAttribute("aria-pressed");
      const attr = await anaPage.evaluate(() =>
        document.querySelector(".darkforest-screen")?.getAttribute("data-list-view") ?? null);
      const rendered = await anaPage.evaluate(() => {
        const c = document.querySelector("canvas.progressive-canvas");
        if (!c) return false;
        const r = c.getBoundingClientRect();
        const cs = getComputedStyle(c);
        // VISIBLE computed style: the List-mode canvas is visibility:hidden +
        // pointer-events:none (F5) — the Graph proof requires the real thing.
        return r.width > 0 && r.height > 0 &&
          cs.visibility !== "hidden" && cs.display !== "none";
      });
      return aria === "false" && attr === "false" && rendered;
    }, "GRAPH surface via the real list-view toggle", { timeoutMs: jitter(10000) });
    // Reset to the normal 100% view via the REAL "0" key (the region owns
    // camera keys; focusRegionRow focuses the persistent region, never a
    // roving treeitem). As needed for 3 distinct cards: bounded re-derivation
    // (3 ATTEMPTS) with ONE viewport pan of real content between attempts —
    // never fabricated coordinates.
    await focusRegionRow(anaPage);
    await keyboardPress(anaPage, "0");
    await settleCamera(anaPage);
    let gBox = null;
    let chosen = [];
    // Bounded re-derivation: THREE fresh ATTEMPTS (attempt 1..3 — the loop
    // index is an ATTEMPT count, NOT the published card type). Each attempt
    // re-reads FRESH geometry and requires: nonempty hits, EVERY published
    // hit to be the real variant===3 graph card (M6GraphScene variant 3;
    // the planner is the variant-4 sentinel and is never hit-testable), and
    // ALL unexpected ids rejected (never filtered). The graph PUBLISH order
    // for branches is NOT DFS order, so the 3 picks are chosen by sorting
    // the visible trusted hits by their TRUSTED DFS rank, and the ACTUAL
    // selection order is verified by the per-click singleton gates (clicks
    // happen in trusted DFS order) plus the end-state check below.
    for (let attempt = 1; attempt <= 3; attempt++) {
      gAttempt = attempt;
      gBox = await anaPage.locator("canvas.progressive-canvas").boundingBox();
      if (!gBox) throw new Error("graph canvas has no bounding box");
      const gHits = await hitRects(anaPage);
      if (gHits.length === 0) {
        throw new Error(`fresh graph hit read is EMPTY at attempt ${attempt} (after the real 100% reset)`);
      }
      const gUnexpected = gHits.filter((h) => !expected.includes(h.id));
      if (gUnexpected.length > 0) {
        throw new Error(`unexpected graph hit ids not in trusted expected order: ${gUnexpected.map((h) => h.id).join(",")}`);
      }
      const gBadVariant = gHits.filter((h) => h.variant !== 3);
      if (gBadVariant.length > 0) {
        throw new Error(`non-graph-card hits published at attempt ${attempt} (every hit must be the real variant===3 graph card): ${JSON.stringify(gBadVariant.map((h) => ({ id: h.id, variant: h.variant })))}`);
      }
      const centers = visibleHitCenters(gHits, gBox.width, gBox.height, 8);
      // Trusted DFS-sorted visible hits: sort by trusted rank, take the first
      // three DISTINCT ids (publish order is irrelevant here).
      const seenIds = new Set();
      const dfsSorted = [];
      for (const c of centers.slice()
        .sort((a, b) => expected.indexOf(a.hit.id) - expected.indexOf(b.hit.id))) {
        if (seenIds.has(c.hit.id)) continue;
        seenIds.add(c.hit.id);
        dfsSorted.push(c);
        if (dfsSorted.length === 3) break;
      }
      if (dfsSorted.length === 3) { chosen = dfsSorted; break; }
      if (attempt < 3) {
        await wheelPan(anaPage, 400);
        await settleCamera(anaPage);
      }
    }
    if (chosen.length < 3) {
      throw new Error(`need 3 distinct visible trusted graph hits (DFS-sorted, variant===3) after reset + 3 fresh attempts, got ${chosen.length}`);
    }
    // GENUINELY nonblank graph BEFORE any pick (real pixels, not counters).
    const shotG0 = await canvasShot(anaPage);
    const regionG0 = sampleRegion(shotG0, 0, 0, shotG0.length, shotG0.length, GL_CLEAR_BG, { threshold: 12 });
    if (regionG0 === null || regionG0.nonBg <= 500) {
      throw new Error(`graph scene not genuinely rendered (nonBg=${regionG0 ? regionG0.nonBg : null} <= 500)`);
    }
    // Pre-state: camera + window diagnostics (origin/anchor) for the
    // invariance gate; per-hit rects for the drift gate.
    const camGPre = await cameraProbes(anaPage);
    if (camGPre === null || !Number.isFinite(camGPre.worldTop) || !Number.isFinite(camGPre.cameraScale)) {
      throw new Error(`graph camera diagnostics not finite: ${JSON.stringify(camGPre)}`);
    }
    const readGraphDiag = () => anaPage.evaluate(() => {
      const el = document.querySelector("[data-window-origin-y]");
      const d = el ? el.dataset : {};
      return {
        found: el !== null,
        originY: d.windowOriginY !== undefined && d.windowOriginY !== "" ? Number(d.windowOriginY) : null,
        anchor: d.anchor ?? "",
      };
    });
    const diagGPre = await readGraphDiag();
    if (!diagGPre.found || !Number.isFinite(diagGPre.originY)) {
      throw new Error(`graph picking diagnostics missing: ${JSON.stringify(diagGPre)}`);
    }
    // The M7 planner tile has click PRIORITY over cards (ForestApp
    // progressivePicking hitTestPlanner first). Its rect comes from the
    // app's OWN published diagnostic — window.__dfPlanner: the [x,y,w,h]
    // full canvas-local CSS rect when the planner positively intersects the
    // viewport, else "null" (ProgressiveScene.publishPlanner). NEVER a
    // hardcoded world position (which may be wrong/stale). No rect published
    // => no planner on screen => no special shift for real hit centers.
    const plannerRaw = await anaPage.evaluate(() => window.__dfPlanner ?? null);
    let plannerRect = null;
    if (plannerRaw !== null && plannerRaw !== "null") {
      try {
        const arr = JSON.parse(plannerRaw);
        if (Array.isArray(arr) && arr.length === 4 && arr.every((v) => Number.isFinite(v))) {
          plannerRect = { x: arr[0], y: arr[1], w: arr[2], h: arr[3] };
        }
      } catch { /* malformed diagnostic: treated as no planner rect */ }
    }
    const inPlanner = (px, py) => plannerRect !== null &&
      px >= plannerRect.x && px <= plannerRect.x + plannerRect.w &&
      py >= plannerRect.y && py <= plannerRect.y + plannerRect.h;
    const rectGPre = new Map(chosen.map(({ hit }) => [hit.id, { x: hit.x, y: hit.y, w: hit.w, h: hit.h }]));
    for (const { hit, cx, cy } of chosen) {
      // FRESH page-space box per click; the point is REAL canvas-local hit
      // geometry. If the planner tile covers the visible centre, shift
      // WITHIN the hit's own visible rect to the nearest planner-free band
      // (real geometry only — never a point outside the hit).
      const box = await anaPage.locator("canvas.progressive-canvas").boundingBox();
      if (!box) throw new Error("graph canvas box vanished before pick click");
      let px = cx;
      let py = cy;
      if (inPlanner(cx, cy) && plannerRect !== null) {
        const x0 = Math.max(0, hit.x);
        const x1 = Math.min(gBox.width, hit.x + hit.w);
        const y0 = Math.max(0, hit.y);
        const y1 = Math.min(gBox.height, hit.y + hit.h);
        const belowY = Math.max(plannerRect.y + plannerRect.h, y0);
        if (belowY < y1) {
          py = (belowY + y1) / 2;
        } else {
          const aboveY = Math.min(plannerRect.y, y1);
          if (aboveY > y0) py = (y0 + aboveY) / 2;
          else throw new Error(`hit ${hit.id} visible region is fully covered by the planner tile`);
        }
        px = (x0 + x1) / 2;
      }
      await anaPage.mouse.click(box.x + px, box.y + py);
      await waitUntil(async () => {
        const rows = await domRows(anaPage);
        const sel = rows.filter((r) => r.selected === "true").map((r) => r.id);
        return sel.length === 1 && sel[0] === hit.id;
      }, `graph picking ${hit.id} (exact singleton mounted selection)`, { timeoutMs: jitter(10000) });
    }
    // POST-state invariance: anchor/origin/camera unchanged, per-hit drift
    // <= 4 CSS px. Pure pre/post comparison — NO origin fitting anywhere.
    const camGPost = await cameraProbes(anaPage);
    const diagGPost = await readGraphDiag();
    const hitsGPost = await hitRects(anaPage);
    if (camGPost === null || !Number.isFinite(camGPost.worldTop) || !Number.isFinite(camGPost.cameraScale)) {
      throw new Error(`graph camera diagnostics not finite post-pick: ${JSON.stringify(camGPost)}`);
    }
    if (!diagGPost.found || !Number.isFinite(diagGPost.originY)) {
      throw new Error(`graph picking diagnostics missing post-pick: ${JSON.stringify(diagGPost)}`);
    }
    if (diagGPost.anchor !== diagGPre.anchor) {
      throw new Error(`anchor changed across graph picks: ${JSON.stringify(diagGPre.anchor)} -> ${JSON.stringify(diagGPost.anchor)}`);
    }
    if (Math.abs(diagGPost.originY - diagGPre.originY) > 1e-6) {
      throw new Error(`origin changed across graph picks: ${diagGPre.originY} -> ${diagGPost.originY}`);
    }
    for (const k of ["worldTop", "cameraScale", "cameraX", "cameraY"]) {
      const a = camGPre[k];
      const b = camGPost[k];
      if (!Number.isFinite(a) || !Number.isFinite(b) || Math.abs(b - a) > 1e-6) {
        throw new Error(`camera ${k} changed across graph picks: ${a} -> ${b}`);
      }
    }
    const driftNotes = [];
    for (const { hit } of chosen) {
      const before = rectGPre.get(hit.id);
      const after = hitsGPost.find((h) => h.id === hit.id);
      if (!after) throw new Error(`hit ${hit.id} vanished post-pick (pre=${JSON.stringify(before)})`);
      const drift = Math.max(Math.abs(after.x - before.x), Math.abs(after.y - before.y),
        Math.abs(after.w - before.w), Math.abs(after.h - before.h));
      driftNotes.push(`${hit.id}:drift=${drift.toFixed(2)}`);
      if (drift > 4) {
        throw new Error(`hit ${hit.id} drifted ${drift.toFixed(1)}px across graph picks: ${JSON.stringify(before)} -> ${JSON.stringify(after)}`);
      }
    }
    // ACTUAL selection order end-state: the clicks happened in trusted DFS
    // order and each per-click gate proved its singleton — the FINAL standing
    // singleton must be the LAST chosen id.
    const selOrderEnd = (await domRows(anaPage)).filter((r) => r.selected === "true").map((r) => r.id);
    if (selOrderEnd.length !== 1 || selOrderEnd[0] !== chosen[chosen.length - 1].hit.id) {
      throw new Error(`actual selection order end-state mismatch: ${JSON.stringify(selOrderEnd)} (expected [${chosen[chosen.length - 1].hit.id}])`);
    }
    // NEGATIVE CLICK: a canvas point intersecting NO published hit rect AND
    // not the planner tile (real geometry) must be a NO-OP — the selection
    // singleton, camera, origin and anchor all unchanged (ForestApp
    // progressivePicking: an empty hitTest is a no-op).
    const negBox = await anaPage.locator("canvas.progressive-canvas").boundingBox();
    if (!negBox) throw new Error("graph canvas box vanished before negative pick");
    const negHits = await hitRects(anaPage);
    const camGPreNeg = await cameraProbes(anaPage);
    const diagGPreNeg = await readGraphDiag();
    const selGPreNeg = (await domRows(anaPage)).filter((r) => r.selected === "true").map((r) => r.id);
    let negPoint = null;
    for (const frac of [[0.5, 0.05], [0.05, 0.5], [0.95, 0.5], [0.5, 0.95]]) {
      const px = negBox.width * frac[0];
      const py = negBox.height * frac[1];
      if (negHits.some((h) => px >= h.x && px <= h.x + h.w && py >= h.y && py <= h.y + h.h)) continue;
      if (inPlanner(px, py)) continue;
      negPoint = { px, py };
      break;
    }
    if (negPoint === null) {
      throw new Error("no empty graph point found for a negative pick (hits/planner cover every probe)");
    }
    await anaPage.mouse.click(negBox.x + negPoint.px, negBox.y + negPoint.py);
    await settleCamera(anaPage);
    const selGPostNeg = (await domRows(anaPage)).filter((r) => r.selected === "true").map((r) => r.id);
    const camGPostNeg = await cameraProbes(anaPage);
    const diagGPostNeg = await readGraphDiag();
    if (JSON.stringify(selGPostNeg) !== JSON.stringify(selGPreNeg)) {
      throw new Error(`negative graph pick changed selection: ${JSON.stringify(selGPreNeg)} -> ${JSON.stringify(selGPostNeg)}`);
    }
    if (camGPreNeg === null || camGPostNeg === null ||
        !Number.isFinite(camGPostNeg.worldTop) || !Number.isFinite(camGPostNeg.cameraScale) ||
        Math.abs(camGPostNeg.worldTop - camGPreNeg.worldTop) > 1e-6 ||
        Math.abs(camGPostNeg.cameraScale - camGPreNeg.cameraScale) > 1e-6) {
      throw new Error(`negative graph pick moved the camera: ${JSON.stringify(camGPreNeg)} -> ${JSON.stringify(camGPostNeg)}`);
    }
    if (!diagGPostNeg.found || !Number.isFinite(diagGPostNeg.originY) ||
        Math.abs(diagGPostNeg.originY - diagGPreNeg.originY) > 1e-6 ||
        diagGPostNeg.anchor !== diagGPreNeg.anchor) {
      throw new Error(`negative graph pick changed origin/anchor: ${JSON.stringify(diagGPreNeg)} -> ${JSON.stringify(diagGPostNeg)}`);
    }
    // THE REAL GL hit-selection click (original §6, moved here): on the
    // VISIBLE Graph. A SEPARATE fresh visible hit (not one of the 3 picks),
    // PREFERRED different from the previously selected id, clicked at its
    // real visible centre with the canvas PROVEN under the pointer
    // (elementFromPoint), then the exact singleton selection required. Its
    // failure fails ONLY the original zoom-gl-hit-selection observation.
    const selBeforeGl = (await domRows(anaPage)).filter((r) => r.selected === "true").map((r) => r.id);
    const glBox = await anaPage.locator("canvas.progressive-canvas").boundingBox();
    const glHits = glBox ? await hitRects(anaPage) : [];
    // The SAME hit contract as the picks: fresh nonempty, EVERY published
    // hit the real variant===3 graph card, ALL unexpected ids rejected.
    const glUnexpected = glHits.filter((h) => !expected.includes(h.id));
    if (!glBox || glHits.length === 0 || glUnexpected.length > 0) {
      glHitDetail = `fail closed — no usable fresh graph hits for the GL selection click ` +
        `(box=${glBox === null ? "none" : "ok"}; hits=${glHits.length}; unexpected=${glUnexpected.map((h) => h.id).join(",") || "none"}); NO click attempted`;
    } else {
      const glBadVariant = glHits.filter((h) => h.variant !== 3);
      const glCenters = visibleHitCenters(glHits, glBox.width, glBox.height, 8);
      const selId = selBeforeGl.length === 1 ? selBeforeGl[0] : null;
      if (glBadVariant.length > 0) {
        glHitDetail = `fail closed — non-graph-card hits published for the GL selection click ` +
          `(every hit must be the real variant===3 graph card): ${JSON.stringify(glBadVariant.map((h) => ({ id: h.id, variant: h.variant })))}; NO click attempted`;
      } else if (glCenters.length < 3) {
        // Fail closed: with fewer than THREE distinct visible choices a
        // choice DIFFERENT from the previously selected id cannot be
        // guaranteed — never fall back to re-clicking the same card.
        glHitDetail = `fail closed — only ${glCenters.length} distinct visible graph hit choice(s) ` +
          `(<3) for the GL selection click; cannot differ from the previous selection (${selId ?? "none"}); NO click attempted`;
      } else {
        const pick = glCenters.find((c) => c.hit.id !== selId);
        if (pick === undefined) {
          glHitDetail = `fail closed — no visible graph hit choice differs from the previously selected id (${selId}); NO click attempted`;
        } else {
          const px = glBox.x + pick.cx;
          const py = glBox.y + pick.cy;
          let glErr = null;
          try {
            // The canvas must genuinely be UNDER the pointer at the click point.
            const underPointer = await anaPage.evaluate(([x, y]) => {
              const canvas = document.querySelector("canvas.progressive-canvas");
              if (!canvas) return false;
              const el = document.elementFromPoint(x, y);
              return el !== null && (el === canvas || canvas.contains(el));
            }, [px, py]);
            if (!underPointer) {
              throw new Error(`canvas not under the pointer at (${px},${py}) — not a real GL click point`);
            }
            await anaPage.mouse.click(px, py);
            await waitUntil(async () => {
              const rows = await domRows(anaPage);
              const sel = rows.filter((r) => r.selected === "true").map((r) => r.id);
              return sel.length === 1 && sel[0] === pick.hit.id;
            }, `gl hit selection ${pick.hit.id} (exact singleton)`, { timeoutMs: jitter(10000) });
            glHitOk = true;
          } catch (err) {
            glErr = errDetail(err);
          }
          // Context is APPENDED — a caught error is never overwritten by a
          // generic (e.g. under-pointer) claim.
          const glCtx = `hit=${JSON.stringify(pick.hit)}; visibleCentre=(${pick.cx},${pick.cy}); viewport=(${px},${py}); ` +
            `differentFromPrevious=true(prev=${selId ?? "none"}); elementFromPoint=canvas-under-pointer; ok=${glHitOk}`;
          glHitDetail = glErr !== null ? `${glErr}; ${glCtx}` : glCtx;
        }
      }
    }
    graphPickOk = true;
    graphPickDetail = `picked=${chosen.map((c) => c.hit.id).join(",")}; dfsOrder=ok; unexpected=0; ` +
      `nonBgBefore=${regionG0.nonBg}; drift(${driftNotes.join(",")})<=4; ` +
      `anchor=${diagGPre.anchor === "" ? "none" : diagGPre.anchor}(unchanged); origin=${diagGPre.originY}(unchanged); ` +
      `camera(scale=${camGPre.cameraScale},worldTop=${camGPre.worldTop})(unchanged); ` +
      `negative=(${negPoint.px.toFixed(1)},${negPoint.py.toFixed(1)})(no-op)`;
  } catch (err) {
    graphPickOk = false;
    const gErr = errDetail(err);
    graphPickDetail = gErr;
    // Fail closed: if this failure prevented the real GL hit click, the
    // ORIGINAL zoom-gl-hit-selection observation carries the reason —
    // never an empty "no click attempted" detail.
    if (!glHitOk && glHitDetail === "") {
      glHitDetail = `no graph click attempted (§7b failed first): ${gErr}`;
    }
  }
  // Record the ORIGINAL inventory in the existing order, after §7b and before
  // §8: the real GL hit selection (proven on the visible Graph above), then
  // active picking as the AND of the List-mode (§7) and Graph-mode (§7b)
  // proofs under the ONE original observation id — both details in the same
  // record. NO extra recorder ID: a failed Graph check MUST fail
  // zoom-active-picking.
  recorder.record("zoom-gl-hit-selection", glHitOk, glHitDetail);
  recorder.record("zoom-active-picking", pickingOk && graphPickOk,
    `list-mode: ${pickingDetail} | graph-mode(attempt=${gAttempt}): ${graphPickDetail}`);

  // 8. GL context loss/restore: independently prove the REAL
  //    webglcontextlost / webglcontextrestored events fire, the scene is
  //    GENUINELY redrawn after restore (real pixels — NOT just counters), and
  //    the SELECTED CARD is re-rendered. B's numeric window-scoped diagnostics
  //    (contract §10) — __dfGlM2Redraws (frames that rendered geometry),
  //    __dfGlM2ContextLosses / __dfGlM2ContextRestores (event counts) —
  //    corroborate the DOM events + pixels. The 07:08:41 evidence (restore
  //    fired but nonBg stayed 0) is localized by the before/after numeric pair.
  //    The screenshot target is proven to be the RIGHT canvas (nonzero drawing
  //    buffer). Requirements retained + STRENGTHENED: real events, >500 real
  //    pixels, selection retained, selected-card evidence (its GL hit rect
  //    re-rendered if it was drawn before the loss).
  let ctxOk = false;
  let ctxDetail = "";
  let region = null;
  let ctxEvents = null;
  let regionBefore = null;
  let geomBefore = null;
  let geomAfter = null;
  let countersBefore = null;
  let countersAfter = null;
  let glDiagBefore = null;
  let glDiagAfter = null;
  let selHitBefore = null;
  let selHitAfter = null;
  let selectedBefore = null;
  let selectedAfter = null;
  let cardPixelsBefore = null;
  let cardPixelsAfter = null;
  let telemetry = null;
  const readCanvasGeom = () => anaPage.evaluate(() => {
    const c = document.querySelector("canvas.progressive-canvas");
    if (!c) return null;
    const r = c.getBoundingClientRect();
    return { cssW: Math.round(r.width), cssH: Math.round(r.height), bufW: c.width, bufH: c.height };
  });
  const readGlDiag = () => anaPage.evaluate(() => ({
    redraws: window.__dfGlM2Redraws === undefined ? null : Number(window.__dfGlM2Redraws),
    losses: window.__dfGlM2ContextLosses === undefined ? null : Number(window.__dfGlM2ContextLosses),
    restores: window.__dfGlM2ContextRestores === undefined ? null : Number(window.__dfGlM2ContextRestores),
    draws: window.__dfGlM2DrawAttempts === undefined ? null : Number(window.__dfGlM2DrawAttempts),
    programBuilds: window.__dfGlM2ProgramBuilds === undefined ? null : Number(window.__dfGlM2ProgramBuilds),
    programFailures: window.__dfGlM2ProgramFailures === undefined ? null : Number(window.__dfGlM2ProgramFailures),
  }));
  // Failure telemetry: camera + visible-hit/row counts ONLY (synthetic ids,
  // never payloads). Read on failure to localise the GL defect.
  const readTelemetry = () => anaPage.evaluate(() => {
    let hitCount = 0;
    try { hitCount = JSON.parse(window.__dfHits ?? "[]").length; } catch { hitCount = -1; }
    const rows = [...document.querySelectorAll("[data-m2-id]")];
    const d = (document.querySelector("[data-region='progressive']") ?? { dataset: {} }).dataset;
    return {
      worldTop: d.worldTop ?? null, cameraScale: d.cameraScale ?? null,
      stage: d.stage ?? null, generation: d.generation ?? null,
      hitCount, rowCount: rows.length,
      selectedCount: rows.filter((r) => r.getAttribute("data-selected") === "true").length,
    };
  }).catch(() => null);
  try {
    const { sampleRegion, decodePng } = await import("./png.mjs");
    // GUARANTEE a stable selected real card at the actual zoom/camera. Active
    // picking leaves its last pick selected; if that selection is absent, click
    // a visible card now. The grant forbids a selectedBefore===null escape, so
    // fail closed below if none can be established.
    if (!(await domRows(anaPage)).some((r) => r.selected === "true")) {
      const fbBox = await anaPage.locator("canvas.progressive-canvas").boundingBox();
      const vc = fbBox ? visibleHitCenters(await hitRects(anaPage), fbBox.width, fbBox.height, 1) : [];
      if (vc.length > 0) {
        await anaPage.mouse.click(fbBox.x + vc[0].cx, fbBox.y + vc[0].cy);
        await waitUntil(async () => {
          const rows = await domRows(anaPage);
          const r = rows.find((x) => x.id === vc[0].hit.id);
          return r !== undefined && r.selected === "true";
        }, `gl selected-card fallback ${vc[0].hit.id}`, { timeoutMs: jitter(10000) });
      }
    }
    selectedBefore = (await domRows(anaPage)).find((r) => r.selected === "true")?.id ?? null;
    if (selectedBefore === null) {
      throw new Error("no stable selected card could be established for the GL context-loss test");
    }
    // §8 runs on the VISIBLE GRAPH (the graph-picking section closed the List
    // and it stays closed until the restore before §9): prove the screenshot
    // target canvas is genuinely ON-SCREEN before any measurement — scroll the
    // REAL canvas into the viewport (the established pattern) and require a
    // real box inside the measured viewport. A hidden/offscreen canvas is the
    // "invisible canvas screenshot" failure class.
    const shotCanvas8 = anaPage.locator("canvas.progressive-canvas");
    await shotCanvas8.scrollIntoViewIfNeeded();
    const visBox8 = await shotCanvas8.boundingBox();
    const vp8 = anaPage.viewportSize();
    if (!visBox8 || visBox8.width <= 0 || visBox8.height <= 0 || vp8 === null) {
      throw new Error(`progressive canvas not visible for the GL test: box=${JSON.stringify(visBox8)} vp=${JSON.stringify(vp8)}`);
    }
    if (visBox8.x < -1 || visBox8.y < -1 ||
        visBox8.x + visBox8.width > vp8.width + 1 || visBox8.y + visBox8.height > vp8.height + 1) {
      throw new Error(`progressive canvas outside the measured viewport: box=${JSON.stringify(visBox8)} vp=${JSON.stringify(vp8)}`);
    }
    // Correct-canvas proof + bounded numeric BEFORE measurements.
    geomBefore = await readCanvasGeom();
    if (geomBefore === null || geomBefore.bufW <= 0 || geomBefore.bufH <= 0) {
      throw new Error(`progressive canvas geometry invalid (screenshot target wrong): ${JSON.stringify(geomBefore)}`);
    }
    countersBefore = await glCounters(anaPage);
    if (countersBefore === null) throw new Error("GL numeric counters missing before loss (__dfGlM2Counters)");
    glDiagBefore = await readGlDiag();
    // Baseline pixels BEFORE the loss: the scene must have GENUINELY rendered
    // (>500 non-background px) — a blank scene cannot prove a later redraw.
    const shotBefore = await canvasShot(anaPage);
    regionBefore = sampleRegion(shotBefore, 0, 0, shotBefore.length, shotBefore.length, GL_CLEAR_BG, { threshold: 12 });
    if (regionBefore === null || regionBefore.nonBg <= 500) {
      throw new Error(`scene did not genuinely render BEFORE the loss (nonBg=${regionBefore ? regionBefore.nonBg : null} <= 500)`);
    }
    // Selected-card evidence BEFORE the loss: its GL hit rect must be present,
    // WITHIN the canvas viewport, and carry REAL pixels inside its bounds.
    selHitBefore = await hitRectFor(anaPage, selectedBefore);
    if (selHitBefore === null) {
      throw new Error(`selected card ${selectedBefore} has no GL hit rect BEFORE the loss`);
    }
    const hitInViewBefore = selHitBefore.x < geomBefore.cssW && selHitBefore.y < geomBefore.cssH &&
      selHitBefore.x + selHitBefore.w > 0 && selHitBefore.y + selHitBefore.h > 0;
    if (!hitInViewBefore) {
      throw new Error(`selected card ${selectedBefore} hit ${JSON.stringify(selHitBefore)} is outside the ${geomBefore.cssW}x${geomBefore.cssH} viewport BEFORE the loss`);
    }
    const pixB = decodePng(shotBefore);
    const sxB = pixB.width / geomBefore.cssW;
    const syB = pixB.height / geomBefore.cssH;
    const clipB = {
      x0: Math.max(0, selHitBefore.x), y0: Math.max(0, selHitBefore.y),
      x1: Math.min(geomBefore.cssW, selHitBefore.x + selHitBefore.w),
      y1: Math.min(geomBefore.cssH, selHitBefore.y + selHitBefore.h),
    };
    cardPixelsBefore = sampleRegion(shotBefore,
      Math.floor(clipB.x0 * sxB), Math.floor(clipB.y0 * syB),
      Math.ceil(clipB.x1 * sxB), Math.ceil(clipB.y1 * syB),
      GL_CLEAR_BG, { threshold: 12 });
    if (cardPixelsBefore === null || cardPixelsBefore.nonBg <= 0) {
      throw new Error(`selected card ${selectedBefore} has no real pixels inside its bounds BEFORE the loss (nonBg=${cardPixelsBefore ? cardPixelsBefore.nonBg : null})`);
    }
    // One-shot context-event capture installed BEFORE losing (additive; the
    // app's own rebuild listeners are untouched).
    await anaPage.evaluate(() => {
      const canvas = document.querySelector("canvas.progressive-canvas");
      if (!canvas) throw new Error("progressive canvas not found");
      window.__dfCtxEvents = { lost: 0, restored: 0 };
      canvas.addEventListener("webglcontextlost", () => { window.__dfCtxEvents.lost += 1; });
      canvas.addEventListener("webglcontextrestored", () => { window.__dfCtxEvents.restored += 1; });
    });
    await loseWebglContext(anaPage);
    await waitUntil(async () => (await anaPage.evaluate(() => window.__dfCtxEvents?.lost ?? 0)) > 0,
      "webglcontextlost fired", { timeoutMs: jitter(8000) });
    await restoreWebglContext(anaPage);
    await waitUntil(async () => (await anaPage.evaluate(() => window.__dfCtxEvents?.restored ?? 0)) > 0,
      "webglcontextrestored fired", { timeoutMs: jitter(8000) });
    // Await the GENUINE post-restore redraw: real pixels (>500 non-background)
    // AND a genuine advance of B's redraw counter (a frame actually rendered
    // geometry) — not a fixed sleep, not counters alone, and NEVER a null
    // counter escape (a missing counter is a failure, not a pass).
    await waitUntil(async () => {
      const shot = await canvasShot(anaPage);
      region = sampleRegion(shot, 0, 0, shot.length, shot.length, GL_CLEAR_BG, { threshold: 12 });
      if (region === null || region.nonBg <= 500) return false;
      const diag = await readGlDiag();
      if (glDiagBefore === null || diag === null) return false;
      if (glDiagBefore.redraws === null || diag.redraws === null) return false;
      return diag.redraws > glDiagBefore.redraws;
    }, "scene genuinely redrawn after restore (pixels + redraw counter)",
      { timeoutMs: jitter(10000), pollMs: 250 });
    await settleCamera(anaPage);
    ctxEvents = await anaPage.evaluate(() => window.__dfCtxEvents ?? null);
    countersAfter = await glCounters(anaPage);
    glDiagAfter = await readGlDiag();
    geomAfter = await readCanvasGeom();
    const rowsAfterLoss = await domRowIds(anaPage);
    selectedAfter = (await domRows(anaPage)).find((r) => r.selected === "true")?.id ?? null;
    // Selected-card evidence AFTER: hit rect present, WITHIN the viewport, and
    // REAL pixels inside its bounds (the selected card survives the rebuild).
    selHitAfter = await hitRectFor(anaPage, selectedBefore);
    const hitInViewAfter = selHitAfter !== null && geomAfter !== null &&
      selHitAfter.x < geomAfter.cssW && selHitAfter.y < geomAfter.cssH &&
      selHitAfter.x + selHitAfter.w > 0 && selHitAfter.y + selHitAfter.h > 0;
    if (selHitAfter !== null && geomAfter !== null) {
      const shotAfter = await canvasShot(anaPage);
      const pixA = decodePng(shotAfter);
      const sxA = pixA.width / geomAfter.cssW;
      const syA = pixA.height / geomAfter.cssH;
      const clipA = {
        x0: Math.max(0, selHitAfter.x), y0: Math.max(0, selHitAfter.y),
        x1: Math.min(geomAfter.cssW, selHitAfter.x + selHitAfter.w),
        y1: Math.min(geomAfter.cssH, selHitAfter.y + selHitAfter.h),
      };
      cardPixelsAfter = sampleRegion(shotAfter,
        Math.floor(clipA.x0 * sxA), Math.floor(clipA.y0 * syA),
        Math.ceil(clipA.x1 * sxA), Math.ceil(clipA.y1 * syA),
        GL_CLEAR_BG, { threshold: 12 });
    }
    // Numeric deltas — EVERY required field must be present (no null escape)
    // and move in the required direction. A reset/fallback that zeroes the
    // counters yields a non-positive delta and is caught (not recovery).
    const numDelta = (a, b) => (Number.isFinite(a) && Number.isFinite(b)) ? a - b : null;
    const redrawDelta = numDelta(glDiagAfter?.redraws, glDiagBefore?.redraws);
    const drawDelta = numDelta(glDiagAfter?.draws, glDiagBefore?.draws);
    const buildDelta = numDelta(glDiagAfter?.programBuilds, glDiagBefore?.programBuilds);
    const failDelta = numDelta(glDiagAfter?.programFailures, glDiagBefore?.programFailures);
    const lossDelta = numDelta(glDiagAfter?.losses, glDiagBefore?.losses);
    const restoreDelta = numDelta(glDiagAfter?.restores, glDiagBefore?.restores);
    const allocDelta = numDelta(countersAfter?.allocated, countersBefore?.allocated);
    const glDiagComplete = glDiagAfter !== null && glDiagBefore !== null &&
      [glDiagAfter.redraws, glDiagAfter.draws, glDiagAfter.programBuilds,
       glDiagAfter.programFailures, glDiagAfter.losses, glDiagAfter.restores]
        .every((v) => Number.isFinite(v));
    ctxOk = (ctxEvents?.lost ?? 0) > 0 && (ctxEvents?.restored ?? 0) > 0 &&
      glDiagComplete && countersAfter !== null &&
      redrawDelta !== null && redrawDelta > 0 &&
      drawDelta !== null && drawDelta > 0 &&
      buildDelta !== null && buildDelta > 0 &&
      failDelta !== null && failDelta === 0 &&
      lossDelta !== null && lossDelta > 0 &&
      restoreDelta !== null && restoreDelta > 0 &&
      allocDelta !== null && allocDelta > 0 &&
      regionBefore !== null && regionBefore.nonBg > 500 &&
      region !== null && region.nonBg > 500 &&
      selHitBefore !== null && hitInViewBefore &&
      selHitAfter !== null && hitInViewAfter &&
      cardPixelsBefore !== null && cardPixelsBefore.nonBg > 0 &&
      cardPixelsAfter !== null && cardPixelsAfter.nonBg > 0 &&
      rowsAfterLoss.length > 0 && selectedAfter === selectedBefore;
    ctxDetail = `ctxEvents=${JSON.stringify(ctxEvents)}; glDiagBefore=${JSON.stringify(glDiagBefore)}; glDiagAfter=${JSON.stringify(glDiagAfter)}; ` +
      `deltas{redraw=${redrawDelta},draw=${drawDelta},build=${buildDelta},fail=${failDelta},loss=${lossDelta},restore=${restoreDelta},alloc=${allocDelta}}; ` +
      `nonBgBefore=${regionBefore ? regionBefore.nonBg : null}; nonBg=${region ? region.nonBg : null}; ` +
      `cardNonBgBefore=${cardPixelsBefore ? cardPixelsBefore.nonBg : null}; cardNonBgAfter=${cardPixelsAfter ? cardPixelsAfter.nonBg : null}; ` +
      `hitBefore=${JSON.stringify(selHitBefore)}(inView=${hitInViewBefore}); hitAfter=${JSON.stringify(selHitAfter)}(inView=${hitInViewAfter}); ` +
      `geomBefore=${JSON.stringify(geomBefore)}; geomAfter=${JSON.stringify(geomAfter)}; ` +
      `countersBefore=${JSON.stringify(countersBefore)}; countersAfter=${JSON.stringify(countersAfter)}; ` +
      `rows=${rowsAfterLoss.length}; selection=${selectedBefore}->${selectedAfter}`;
  } catch (err) {
    // Measure the AFTER state even on failure (bounded, best-effort) so the
    // diagnostics are never empty, plus failure telemetry (camera + hit/row
    // counts only — synthetic ids, never payloads).
    try {
      if (glDiagAfter === null) glDiagAfter = await readGlDiag();
      if (countersAfter === null) countersAfter = await glCounters(anaPage);
      if (geomAfter === null) geomAfter = await readCanvasGeom();
      telemetry = await readTelemetry();
    } catch { /* best-effort */ }
    ctxDetail = `${errDetail(err)}; nonBgBefore=${regionBefore ? regionBefore.nonBg : null}; ` +
      `selected=${selectedBefore}->${selectedAfter}; ` +
      `geomBefore=${JSON.stringify(geomBefore)}; countersBefore=${JSON.stringify(countersBefore)}; ` +
      `glDiagBefore=${JSON.stringify(glDiagBefore)}; glDiagAfter=${JSON.stringify(glDiagAfter)}; ` +
      `geomAfter=${JSON.stringify(geomAfter)}; countersAfter=${JSON.stringify(countersAfter)}; ` +
      `telemetry=${JSON.stringify(telemetry)}`;
  }
  recorder.record("zoom-gl-context-loss-restore", ctxOk, ctxDetail);

  // Restore the List surface BEFORE §9 (identical prerequisites as before
  // §§6–8: openM2App opened the List; §§7b–8 ran on the visible Graph). The
  // REAL toolbar toggle only; a failure here is folded into the §9
  // observation detail (inventory unchanged) and NEVER aborts the case.
  let listRestored = "pending";
  try {
    const btnR = anaPage.locator('button[data-action="list-view"]');
    if ((await btnR.getAttribute("aria-pressed")) !== "true") await btnR.click();
    await waitUntil(async () => {
      const aria = await btnR.getAttribute("aria-pressed");
      const attr = await anaPage.evaluate(() =>
        document.querySelector(".darkforest-screen")?.getAttribute("data-list-view") ?? null);
      return aria === "true" && attr === "true";
    }, "List surface restored before §9", { timeoutMs: jitter(8000) });
    listRestored = "ok";
  } catch (err) {
    listRestored = `FAILED: ${errDetail(err)}`;
  }

  // 9. Rapid reversals: alternating ctrl-wheel steps never notify a spurious
  //    stage change; the FINAL settled stage is deterministic (full).
  const genBeforeRev = parseInt((await windowSubProbes(anaPage)).generation, 10);
  for (let i = 0; i < 6; i++) {
    await wheelZoomStep(anaPage, { out: i % 2 === 0, times: 1 });
  }
  await settleCamera(anaPage);
  const finalStage = await m2Probe(anaPage, "stage");
  const noticeAfterRev = await m2NoticeOf(anaPage);
  const reversalsOk = finalStage === "full" &&
    (noticeAfterRev === null || !noticeAfterRev.includes("resubscribed")) &&
    // The List restore before §9 is a REAL gate: a failed restore fails this
    // observation too (the surface prerequisites were not preserved).
    listRestored === "ok";
  recorder.record("zoom-rapid-reversals", reversalsOk,
    `finalStage=${finalStage}; notice=${JSON.stringify(noticeAfterRev)}; genBefore=${genBeforeRev}; listRestored=${listRestored}`);

  // Bounded held-frame METADATA (type/subId/generation/seq ONLY — never
  // payloads) from the window fault slot. A PATCH, a Reset or a lone Opened is
  // NOT evidence a CHUNK was held, so the hold is proven by reading the ACTUAL
  // held frames and requiring real m2.chunk(s) + m2.ready at the intended
  // generation (see the held-wait below).
  const readHeldMeta = async () => anaPage.evaluate(() => {
    const s = window.__dfFault?.slots?.window;
    if (!s || !Array.isArray(s.held)) return null;
    const out = [];
    for (let i = 0; i < s.held.length && i < 12; i++) {
      try {
        const f = JSON.parse(s.held[i].ev.data);
        out.push({
          type: String(f.type ?? ""), subId: String(f.subId ?? ""),
          generation: f.generation ?? null, seq: typeof f.seq === "number" ? f.seq : null,
        });
      } catch { out.push({ type: "<unparseable>", subId: "", generation: null, seq: null }); }
    }
    return out;
  }).catch(() => null);

  // 10. Hold the OBSOLETE chunk: arm a generation-(base+1) window PARTS hold
  //     (opened/chunk/ready — NOT patch/reset), drive a REAL settled stage
  //     transition (hysteresis full->compact: scale 1 -> ~0.368 < 0.55) so the
  //     window is REPLACED by an advanced-generation watch whose snapshot
  //     CHUNKS are genuinely HELD; advance to a HIGHER generation via a REAL
  //     ctrl-wheel Compact->Full transition that COMMITS LIVE with valid data,
  //     and only THEN replay (release) the stale held parts — the generation
  //     guard must DISCARD them (the harness REPLAYS them; a manual reset is
  //     NEVER a pass) and the app stays consistent (same ids/order/gen/stage/
  //     phase). Every precondition is MEASURED (identity scale, settled Full
  //     stage, real canvas scrolled into the viewport, valid LIVE generation —
  //     no NaN/parseInt escape) and the whole block is crash-resistant: a
  //     timeout is an honest failure WITH scoped passive metadata AND a safe
  //     discard+disarm of the test-owned held stale frames so the observations
  //     below still run (the 08:11 run lost zoom-pointer-anchoring/-fallback/-
  //     bounded to this one crash).
  let obsoleteOk = false;
  let obsoleteDetail = "";
  let heldEvidence = null;
  let heldMeta = null;
  try {
    // Scroll the REAL canvas into the viewport BEFORE the zoom-reset click and
    // the ctrl-wheel (the grant: scrollIntoViewIfNeeded + a proper viewport,
    // NOT "just fail if the canvas is offscreen after the button click").
    await anaPage.locator("canvas.progressive-canvas").first().scrollIntoViewIfNeeded();
    // Force the stage change from a KNOWN full scale: zoom-reset sets
    // Camera.identity. Wait for a VALID LIVE generation FIRST — data-generation
    // defaults to "" (ForestApp.scala:392), so a ""/NaN generation would arm a
    // filter that can never match and held would stay 0 forever. A SINGLE settle
    // after reset/wheel does NOT guarantee the right generation, so this waits
    // for phase=live AND a finite generation (fail-closed below on NaN).
    await anaPage.locator("[data-action='zoom-reset']").first().click();
    await settleCamera(anaPage);
    await waitUntil(async () => {
      const ph = await m2Probe(anaPage, "phase");
      const g = parseGenStrict((await windowSubProbes(anaPage)).generation);
      return ph === "live" && Number.isFinite(g);
    }, "live with a valid generation after zoom-reset", { timeoutMs: jitter(15000) });
    const camFull = await cameraProbes(anaPage);
    const stageFull = await m2Probe(anaPage, "stage");
    const genBaseRaw = (await windowSubProbes(anaPage)).generation;
    const genBase = parseGenStrict(genBaseRaw);
    // Re-assert the canvas is in the viewport AFTER the button click (the grant:
    // scroll, NOT "just fail if offscreen after the button click"), then measure
    // it for the ctrl-wheel precondition.
    await anaPage.locator("canvas.progressive-canvas").first().scrollIntoViewIfNeeded();
    const canvasBoxPre = await anaPage.locator("canvas.progressive-canvas").boundingBox();
    const vp = anaPage.viewportSize() ?? { width: 1280, height: 900 };
    const canvasInViewport = canvasBoxPre !== null && canvasBoxPre.x >= 0 && canvasBoxPre.y >= 0 &&
      canvasBoxPre.y + canvasBoxPre.height <= vp.height;
    if (!Number.isFinite(genBase)) {
      throw new Error(`generation not finite after zoom-reset: ${JSON.stringify(genBaseRaw)}`);
    }
    if (!Number.isFinite(camFull.cameraScale) || Math.abs(camFull.cameraScale - 1) >= 0.01) {
      throw new Error(`zoom-reset did not set identity scale (or scale non-finite): cameraScale=${camFull.cameraScale}`);
    }
    if (stageFull !== "full") {
      throw new Error(`zoom-reset did not settle the Full stage: stage=${stageFull}`);
    }
    if (!canvasInViewport) {
      throw new Error(`progressive canvas not safely in viewport after zoom-reset: box=${JSON.stringify(canvasBoxPre)} vp=${JSON.stringify(vp)}`);
    }
    // Arm a PARTS hold at gen (base+1): opened/chunk/ready ONLY. A patch, a
    // reset or a lone opened must NEVER satisfy the hold.
    await armFault(anaPage, "window", { generation: String(genBase + 1), only: "parts" });
    // Real settled stage transition -> gen (base+1) watch; its snapshot CHUNKS
    // are held. settleCamera (as in the working wheel-stage observation) lets
    // the camera converge so the settled stage transition + replacement watch
    // actually fire. Do NOT wait for "live" while the hold is intentional.
    await wheelZoomStep(anaPage, { out: true, times: 1 });
    await settleCamera(anaPage);
    // Scoped passive metadata: the OUTGOING watch's stage + generation. No
    // NaN/parseInt-junk escape — the generation must be finite.
    const stageAfterWheel = await m2Probe(anaPage, "stage");
    const genAfterWheelRaw = (await windowSubProbes(anaPage)).generation;
    const genAfterWheel = parseGenStrict(genAfterWheelRaw);
    if (!Number.isFinite(genAfterWheel)) {
      throw new Error(`generation not finite after the stage wheel: ${JSON.stringify(genAfterWheelRaw)}`);
    }
    // GENUINE OUTGOING-watch evidence (passive observer). genAfterWheel above is
    // the last PUBLISHED generation (DOM); it does NOT advance while the
    // gen-(base+1) frames are held before publish. The observer recorded the
    // ACTUAL outgoing m2.watch the app sent for the stage transition.
    const outWatches = await anaPage.evaluate(() => (window.__dfOutWatch ?? []).slice()).catch(() => []);
    // (outWatchCompact / outWatchFull below correlate the SENT watches with the
    // held + live parts; the raw buffer is read once here and re-read post-wheel.)
    // Wait until the held set contains an ACTUAL m2.chunk AND m2.ready at the
    // INTENDED generation (base+1) with a window subId — a held count alone (or
    // a lone opened / patch / reset) is NOT evidence a chunk was held.
    let heldWaitErr = null;
    try {
      await waitUntil(async () => {
        const meta = await readHeldMeta();
        if (!meta) return false;
        const g = String(genBase + 1);
        const isWin = (m) => m.subId.startsWith("win");
        // EXACTLY ONE held subId at the intended generation: a chunk and a ready
        // riding DIFFERENT subIds (or a stray second generation) is NOT one
        // coherent held chunk set — fail closed.
        const winAtGen = meta.filter((m) => isWin(m) && String(m.generation ?? "") === g);
        const subIds = [...new Set(winAtGen.map((m) => m.subId))];
        const chunks = winAtGen.filter((m) => m.type === "m2.chunk");
        const ready = winAtGen.filter((m) => m.type === "m2.ready");
        return subIds.length === 1 && chunks.length > 0 && ready.length > 0;
      }, "gen-(base+1) actual m2.chunk + m2.ready held", { timeoutMs: jitter(15000) });
    } catch (e) { heldWaitErr = errDetail(e); }
    heldMeta = await readHeldMeta();
    heldEvidence = await faultSummary(anaPage);
    const heldCount = heldEvidence?.window?.held ?? 0;
    if (heldWaitErr !== null || heldCount <= 0) {
      throw new Error(`gen-(base+1) window parts NOT held: ${heldWaitErr ?? "held=0"}; ` +
        `stage ${stageFull}->${stageAfterWheel}; gen ${genBase}->${genAfterWheel}; ` +
        `heldMeta=${JSON.stringify(heldMeta)}; fault=${JSON.stringify(heldEvidence)}`);
    }
    // FIX 4b: correlate the SENT watch with the RECEIVED held parts. The held set
    // has EXACTLY ONE win subId at gen base+1 (enforced above); the outgoing
    // m2.watch for the Compact transition must carry that SAME subId + generation
    // AND the COMPACT stage. The window slot keeps ONE subId per session, so the
    // sent watch and the held frames share it — this makes the correlation
    // explicit rather than assuming it.
    const heldWinAtGen = (heldMeta ?? []).filter((m) =>
      String(m.subId ?? "").startsWith("win") && String(m.generation ?? "") === String(genBase + 1));
    const heldSubIds = [...new Set(heldWinAtGen.map((m) => m.subId))];
    const heldSubId = heldSubIds.length === 1 ? heldSubIds[0] : null;
    const outWatchCompact = outWatches.filter((w) =>
      w.generation === String(genBase + 1) && w.stage === "compact");
    const outWatchCompactOk = outWatchCompact.length > 0 && heldSubId !== null &&
      outWatchCompact.every((w) => w.subId === heldSubId);
    // Advance to a HIGHER generation via a REAL ctrl-wheel Compact->Full
    // transition (NOT dragPanRows: 60 rows at compact scale ~0.368 is
    // 4800/0.368 ~= 13048 world units — beyond the 12000 pan budget, which can
    // blank the viewport and race the refetch). The SETTLED stage change forces
    // a DISTINCT advanced-generation watch: the watch key carries the stage
    // (ForestApp.maybeRefetchWindow), so the Compact->Full watch is NEVER
    // coalesced with the prior Compact watch. One bounded real wheel step
    // crosses the hysteresis (0.368 * exp(1) ~= 1.0 > 0.65); settle after it.
    await wheelZoomStep(anaPage, { out: false, times: 1 });
    await settleCamera(anaPage);
    // Prove the higher generation is LIVE WITH VALID DATA before the stale
    // release (the release must be proven against a committed higher gen — not
    // inferred from the delta alone).
    await waitForGenerationAtLeast(anaPage, genBase + 2, jitter(15000));
    await waitUntil(async () => {
      const ph = await m2Probe(anaPage, "phase");
      const rows = await domRowIds(anaPage);
      return ph === "live" && rows.length > 0;
    }, "higher generation live with valid data before obsolete release", { timeoutMs: jitter(15000) });
    // FIX 4b: the Compact->Full transition must have SENT a NEW full-stage watch
    // at a generation past the held one — the "successful new full live watch"
    // (its liveness is proven by the wait above). Re-read the outgoing-watch
    // buffer: the wheel-in watch is now present.
    const outWatchesFull = await anaPage.evaluate(() => (window.__dfOutWatch ?? []).slice()).catch(() => []);
    const outWatchFull = outWatchesFull.filter((w) => {
      const g = parseGenStrict(w.generation);
      return w.stage === "full" && Number.isFinite(g) && g >= genBase + 2;
    });
    const outWatchFullOk = outWatchFull.length > 0;
    const stageBeforeRelease = await m2Probe(anaPage, "stage");
    const genBeforeReleaseRaw = (await windowSubProbes(anaPage)).generation;
    const genBeforeRelease = parseGenStrict(genBeforeReleaseRaw);
    const rowsBeforeRelease = await domRowIds(anaPage);
    if (!Number.isFinite(genBeforeRelease)) {
      throw new Error(`generation not finite before release: ${JSON.stringify(genBeforeReleaseRaw)}`);
    }
    // NOW replay (release) the held, obsolete gen-(base+1) parts. The harness
    // DELIVERS them; the APP's generation guard must DISCARD them as stale. A
    // manual reset is NEVER a pass. `released` MUST equal heldCount (every held
    // frame replayed) AND the slot's `delivered` counter must advance by exactly
    // `released` (delivered only increments in the release path) — proving the
    // frames were genuinely held and REPLAYED, not discarded by the harness.
    const deliveredBefore = heldEvidence?.window?.delivered ?? 0;
    const released = await releaseFault(anaPage, "window");
    await settleCamera(anaPage);
    const faultAfterRelease = await faultSummary(anaPage);
    const deliveredDelta = (faultAfterRelease?.window?.delivered ?? 0) - deliveredBefore;
    const phaseAfter = await m2Probe(anaPage, "phase");
    const rowsAfterObsolete = await domRowIds(anaPage);
    const stageAfter = await m2Probe(anaPage, "stage");
    const genFinalRaw = (await windowSubProbes(anaPage)).generation;
    const genFinal = parseGenStrict(genFinalRaw);
    if (!Number.isFinite(genFinal)) {
      throw new Error(`generation not finite after release: ${JSON.stringify(genFinalRaw)}`);
    }
    // SAME ids/order, gen, stage and phase after replay: the stale parts were
    // REPLAYED but DISCARDED by the app, so the committed higher-gen window is
    // identical to the pre-release window.
    const sameRows = rowsAfterObsolete.length === rowsBeforeRelease.length &&
      rowsAfterObsolete.every((id, i) => id === rowsBeforeRelease[i]);
    // Strengthened per grant: released === heldCount (ALL held replayed) AND the
    // delivered delta === released; the stage is Full BEFORE release and Full
    // after (replaying stale must NOT change the settled stage); genFinal ===
    // genBeforeRelease (replaying stale parts must NOT advance the generation —
    // the app discards them), with genBeforeRelease genuinely past base+1 (a real
    // positive frozen-generation exercise, never a zero-advance vacuity).
    obsoleteOk = released === heldCount && heldCount > 0 &&
      deliveredDelta === released &&
      phaseAfter === "live" && rowsAfterObsolete.length > 0 &&
      genBeforeRelease >= genBase + 2 && genFinal === genBeforeRelease &&
      stageAfterWheel === "compact" && stageBeforeRelease === "full" &&
      stageAfter === "full" && sameRows &&
      outWatchCompactOk && outWatchFullOk;
    obsoleteDetail = `camFullScale=${camFull.cameraScale}; stage ${stageFull}->${stageAfterWheel}->${stageBeforeRelease}->${stageAfter}; ` +
      `gen ${genBase}->${genAfterWheel}(dom)->${genBeforeRelease}->${genFinal}; ` +
      `held=${heldCount}; released=${released}; deliveredDelta=${deliveredDelta}; resetCount=${heldEvidence?.window?.resetCount ?? null}; ` +
      `outWatchCompact(gen${genBase + 1})=${outWatchCompactOk}; heldSub=${JSON.stringify(heldSubId)}; sentCompact=${JSON.stringify(outWatchCompact)}; ` +
      `outWatchFull(gen>=${genBase + 2})=${outWatchFullOk}; sentFull=${JSON.stringify(outWatchFull)}; ` +
      `phase=${phaseAfter}; rows=${rowsAfterObsolete.length}; sameRows=${sameRows}; ` +
      `heldMeta=${JSON.stringify(heldMeta)}; fault=${JSON.stringify(heldEvidence)}`;
  } catch (err) {
    // Crash-resistant: honest failure + scoped passive metadata (never a case
    // crash that starves the observations below). SAFELY discard ONLY the
    // test-owned held stale frames (resetFault) and DISARM (disarmFault) so any
    // later matching frames flow and zoom-pointer-anchoring / -fallback /
    // -bounded still run. obsoleteOk stays false — a reset is NEVER a pass.
    let tele = null;
    try { tele = await readTelemetry(); } catch { /* best-effort */ }
    let metaOnFail = heldMeta;
    try { metaOnFail = (await readHeldMeta()) ?? metaOnFail; } catch { /* best-effort */ }
    try { await resetFault(anaPage, "window"); } catch { /* best-effort */ }
    try { await disarmFault(anaPage, "window"); } catch { /* best-effort */ }
    obsoleteDetail = `${errDetail(err)}; heldEvidence=${JSON.stringify(heldEvidence)}; ` +
      `heldMeta=${JSON.stringify(metaOnFail)}; telemetry=${JSON.stringify(tele)}`;
  }
  recorder.record("zoom-held-obsolete-chunk", obsoleteOk, obsoleteDetail);

  // 11. Pointer anchoring: the world point under the pointer stays fixed across
  //     a ctrl-wheel zoom — measured in BOTH screen space (CSS px = world drift
  //     x the NEW scale) and world units, on BOTH axes. The zoom anchors on the
  //     CANVAS surface (ForestCameraInput surfaceRect), so BOTH the pointer and
  //     the world<->screen formula are canvas-relative — NOT region-relative.
  //     NEVER test at the TOP boundary: worldTop <= 1.0 is the app's "at top"
  //     special case (rebaseOrigin atTop, the nearTop refetch gate, scrolled=
  //     false), and zooming OUT (~exp(-1)) anchored at the canvas centre pulls
  //     the visible world top UP by ~centreY*(1/scaleNew - 1/scaleOld) world
  //     units (~275 at scale 1 -> 0.368) — from worldTop=0 that requests
  //     NEGATIVE worldTop (boundary/clamp), which would invalidate (or falsely
  //     satisfy) the anchor measurement. panToExactWorldTop(0) ALSO stalls when
  //     windowOriginY > 0 (pan is content-clamped). So pan DOWN a real, bounded
  //     amount to a genuine INTERIOR position first. X needs no pan: Camera
  //     .zoomAt clamps only the SCALE (never the offsets), so the X anchor is
  //     unaffected by any content boundary.
  const camPointerPre = await settleCamera(anaPage);
  if (!Number.isFinite(camPointerPre?.worldTop) || !Number.isFinite(camPointerPre?.cameraScale)) {
    throw new Error(`camera probes not finite before pointer-anchoring: ${JSON.stringify(camPointerPre)}`);
  }
  const worldTopPointerPre = camPointerPre.worldTop;
  // Real small grab-pan DOWN (~8 rows = 640 world px at scale ~1, well under the
  // BandRows=40 refetch gate) off the top boundary; verify it genuinely advanced.
  await dragPan(anaPage, -640);
  const camInterior = await settleCamera(anaPage);
  if (!Number.isFinite(camInterior?.worldTop)) {
    throw new Error(`worldTop not finite after the interior pan: ${JSON.stringify(camInterior)}`);
  }
  if (camInterior.worldTop <= worldTopPointerPre + 1) {
    throw new Error(`interior pan did not advance worldTop (${worldTopPointerPre} -> ${camInterior.worldTop}); may be at a clamp boundary`);
  }
  const pointer = await anaPage.evaluate(() => {
    const c = document.querySelector("canvas.progressive-canvas");
    const r = c.getBoundingClientRect();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2 };
  });
  // Canvas-relative world point: world = worldTop + (y - canvasTop) / scale.
  const worldFromCanvasPoint = ([x, y]) => {
    const c = document.querySelector("canvas.progressive-canvas");
    const r = c.getBoundingClientRect();
    const d = document.querySelector("[data-region='progressive']").dataset;
    const wt = Number(d.worldTop);
    const sc = Number(d.cameraScale);
    return { worldY: wt + (y - r.top) / sc, worldX: Number(d.cameraX) * -1 + (x - r.left) / sc };
  };
  const readScale = () => anaPage.evaluate(() =>
    Number(document.querySelector("[data-region='progressive']").dataset.cameraScale));
  const worldBefore = await anaPage.evaluate(worldFromCanvasPoint, [pointer.x, pointer.y]);
  const scaleBefore = await readScale();
  await wheelAt(anaPage, 0, 100, { x: pointer.x, y: pointer.y, ctrl: true });
  await settleCamera(anaPage);
  const worldAfter = await anaPage.evaluate(worldFromCanvasPoint, [pointer.x, pointer.y]);
  const scaleAfter = await readScale();
  // Fail closed on non-finite geometry AND scales (a NaN drift would silently
  // pass the <= 2 gates).
  const worldFinite = Number.isFinite(worldBefore?.worldY) && Number.isFinite(worldBefore?.worldX) &&
    Number.isFinite(worldAfter?.worldY) && Number.isFinite(worldAfter?.worldX);
  const scaleFinite = Number.isFinite(scaleBefore) && Number.isFinite(scaleAfter);
  const worldDriftY = Math.abs(worldAfter.worldY - worldBefore.worldY);
  const worldDriftX = Math.abs(worldAfter.worldX - worldBefore.worldX);
  // ACTUAL screen-space (CSS) drift = world drift x the NEW scale, BOTH axes.
  const cssDriftY = worldDriftY * scaleAfter;
  const cssDriftX = worldDriftX * scaleAfter;
  const driftsFinite = Number.isFinite(worldDriftY) && Number.isFinite(worldDriftX) &&
    Number.isFinite(cssDriftY) && Number.isFinite(cssDriftX);
  // Non-vacuous: the ctrl-wheel gesture must have actually changed the zoom scale
  // (a zero scale change would make the drift trivially / meaninglessly 0).
  const zoomApplied = scaleFinite && Math.abs(scaleAfter - scaleBefore) > 1e-6;
  // BOTH gates on BOTH axes: <= 2 CSS px (screen space) AND the preserved
  // <= 2 world-unit drift, all finite, and genuinely exercised.
  const pointerOk = worldFinite && scaleFinite && zoomApplied && driftsFinite &&
    worldDriftY <= 2 && worldDriftX <= 2 && cssDriftY <= 2 && cssDriftX <= 2;
  recorder.record("zoom-pointer-anchoring", pointerOk,
    `before=${JSON.stringify(worldBefore)}; after=${JSON.stringify(worldAfter)}; ` +
    `scale=${scaleBefore}->${scaleAfter}; worldTop=${worldTopPointerPre}->${camInterior.worldTop}; ` +
    `worldDrift=(Y=${worldDriftY},X=${worldDriftX}); cssDrift=(Y=${cssDriftY},X=${cssDriftX}); ` +
    `worldFinite=${worldFinite}; scaleFinite=${scaleFinite}; zoomApplied=${zoomApplied}`);

  // 12. Non-WebGL fallback (separately tested): a second browser with WebGL
  //     disabled still renders the accessible band list and supports selection.
  const noGlBrowser = await launchBrowser(["--disable-webgl", "--disable-webgl2"]);
  try {
    const noGlCtx = await makeContext(noGlBrowser, server, "ana");
    contexts.push(noGlCtx);
    const noGlPage = await openM2App(noGlCtx, server);
    const glAvailable = await noGlPage.evaluate(() => {
      const c = document.createElement("canvas");
      return { webgl2: c.getContext("webgl2") !== null, webgl: c.getContext("webgl") !== null };
    });
    const glM2 = await noGlPage.evaluate(() => typeof window.__dfGlM2);
    const noGlRows = await domRowIds(noGlPage);
    // Selection still works without GL.
    let noGlSelectOk = false;
    if (noGlRows.length > 0) {
      await clickRowById(noGlPage, noGlRows[0]);
      noGlSelectOk = await waitUntil(async () => {
        const rows = await domRows(noGlPage);
        const r = rows.find((x) => x.id === noGlRows[0]);
        return r !== undefined && r.selected === "true";
      }, "non-webgl selection", { timeoutMs: jitter(10000) }).then(() => true).catch(() => false);
    }
    const fallbackOk = !glAvailable.webgl2 && glM2 === "undefined" &&
      noGlRows.length >= 4 && noGlSelectOk;
    recorder.record("zoom-fallback-non-webgl", fallbackOk,
      `gl=${JSON.stringify(glAvailable)}; glM2=${glM2}; rows=${noGlRows.length}; select=${noGlSelectOk}`);
  } finally {
    await noGlBrowser.close().catch(() => {});
  }

  // 13. Bounded window reads: no whole-forest download in the zoom case.
  const boundedProto = await freshWindowRead(server, "ana", { anchor: null, before: 80, after: 80 });
  const boundedSql = await sqlWindowPage(pg, { anchor: null, before: 80, after: 80, actor: "ana" });
  // Bounded by the engine read cap (MaxWindowReadRows 500); the app's 80/80
  // watch reads an extended page (80+80+1+2*32 = 225). NEVER the whole forest.
  const boundedOk = boundedProto.rows.length <= 500 && boundedSql.rows.length <= 500 &&
    boundedProto.rows.length < expected.length;
  recorder.record("zoom-bounded-window-reads", boundedOk,
    `proto=${boundedProto.rows.length}; sql=${boundedSql.rows.length}; forest=${expected.length}`);
}

// --- case: m2-stream-recovery -------------------------------------------------

async function caseM2StreamRecovery(contexts) {
  await setupM2Fixture();
  const expected = expectedDfsOrder();

  // 1. Snapshot hold + tail commit: the initial bounded snapshot is HELD at the
  //    delivery boundary (slot verifiably active), a real commit lands during
  //    the hold, then the held snapshot is released and the commit arrives as a
  //    patch. No duplicate effect; final view consistent.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server, {
      initScript: m2FaultInitScript({ holdWindow: {} }),
      expectLive: false,
    });
    await waitUntil(async () => {
      const f = await faultSummary(page);
      return f && f.window && f.window.held > 0;
    }, "snapshot held (slot active)", { timeoutMs: jitter(15000) });
    const heldEvidence = await faultSummary(page);
    // Commit during the hold.
    await pg.sqlScript(insertRootScript("n-sr-tail", 500, { convId: "conv-sr-tail" }));
    await waitSql(pg, "tail commit landed", async () => (await nodeExists(pg, "n-sr-tail")),
      { timeoutMs: jitter(10000) });
    // Release the held snapshot.
    const released = await releaseFault(page, "window");
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live after release", { timeoutMs: jitter(15000) });
    // Wait for the tail commit to arrive as a patch (new root appears once).
    await waitUntil(async () => {
      const rows = await domRowIds(page);
      return rows.filter((r) => r === "n-sr-tail").length === 1;
    }, "tail commit applied exactly once", { timeoutMs: jitter(15000) });
    const finalRows = await domRowIds(page);
    const dupFree = finalRows.filter((r) => r === "n-sr-tail").length === 1 &&
      new Set(finalRows).size === finalRows.length;
    const flatNow = await flatOrder(pg, { actor: "ana" });
    assertContiguousSlices(finalRows, flatNow, { where: "sr snapshot-hold final" });
    recorder.record("sr-snapshot-hold-tail-commit",
      (heldEvidence?.window?.held ?? 0) > 0 && released > 0 && dupFree,
      `held=${heldEvidence?.window?.held}; released=${released}; tailCount=${finalRows.filter((r) => r === "n-sr-tail").length}`);
    await ctx.close().catch(() => {});
  }

  // 2. BOTH slots active and reset on gap: window slot holds the initial
  //    snapshot (active), history slot holds the first page (active); a journal
  //    gap resets BOTH slots (server reset + client resubscribe), and the
  //    injector's reset evidence confirms the stale held frames were discarded.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server, {
      initScript: { content: m2PassiveFrameCounter + m2FaultInitScript({ holdWindow: { generation: "1" }, holdHistory: {} }).content },
      expectLive: false,
    });
    await waitUntil(async () => {
      const f = await faultSummary(page);
      return f && f.window && f.window.held > 0;
    }, "window slot active", { timeoutMs: jitter(15000) });
    const winHeldEvidence = await faultSummary(page);
    await releaseFault(page, "window");
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live after window release", { timeoutMs: jitter(15000) });
    // Select a node -> history request -> history page HELD (history active).
    await clickRowById(page, "n-oak-a");
    await waitUntil(async () => {
      const f = await faultSummary(page);
      return f && f.history && f.history.held > 0;
    }, "history slot active", { timeoutMs: jitter(15000) });
    const histEvidence = await faultSummary(page);
    // SAFELY disarm the history slot and DISCARD the stale held gen-1 frames
    // BEFORE the gap: the armed no-filter slot would otherwise hold the gap's
    // history reset AND every gen-2 resubscribe frame (the app could never
    // observe a history reset/gen>=2), and stale gen-1 pages would replay
    // after the gap. Disarm FIRST (no new holds), THEN reset (discard stale).
    await disarmFault(page, "history");
    const histStaleReset = await resetFault(page, "history");
    // Journal gap: exhaust coverage -> server resets both slots -> resubscribe.
    await pg.sqlScript(pruneJournalScript());
    await waitForGenerationAtLeast(page, 2, jitter(20000));
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live after gap resubscribe", { timeoutMs: jitter(15000) });
    // DUAL-RESET PROOF — ordered, NOT cumulative: each slot must receive an
    // ACTUAL journalGap reset (tied to the HELD subscription by its subId; the
    // reset frame carries the slot's held generation — M2Session
    // journalGapReset emits slot.generation — and reason "journalGap"), and
    // THEN fresh NON-reset data of the slot's EXPECTED kind at a STRICTLY
    // HIGHER generation AFTER that reset: the WINDOW slot re-delivers window
    // data (m2.opened/chunk/ready/patch); the HISTORY slot re-delivers
    // m2.historyPage. A duplicate reset, a malformed (non-finite) generation,
    // prior/pre-reset data, or unrelated-slot data can NEVER be accepted as
    // recovery. The app must be healthy/LIVE at acceptance. The manual
    // resetFault counters are harness bookkeeping only (diagnostics); they are
    // NEVER acceptance proof. Targeted catches: a timeout is recorded honestly
    // with the full evidence — never swallowed, never blanket.
    const WIN_FRESH = ["m2.opened", "m2.chunk", "m2.ready", "m2.patch"];
    const slotResetOk = (s, freshTypes) => !!s && s.firstResetSeen &&
      s.firstResetReason === "journalGap" && s.firstResetGen !== null &&
      s.freshAfterReset && s.freshGenAfterReset !== null &&
      s.freshGenAfterReset > s.firstResetGen && freshTypes.includes(s.freshFrameType);
    let dualResetSeen = false;
    let dualResetErr = null;
    try {
      await waitUntil(async () => {
        const fc = await page.evaluate(() => window.__dfFrameCount ?? null);
        return slotResetOk(fc?.window ?? null, WIN_FRESH) &&
          slotResetOk(fc?.history ?? null, ["m2.historyPage"]);
      }, "both slots: journalGap reset THEN fresh higher-gen slot-kind data (ordered)",
        { timeoutMs: jitter(25000) });
      dualResetSeen = true;
    } catch (e) { dualResetErr = errDetail(e); }
    // Healthy/live state REQUIRED at acceptance (not just frame counts).
    let liveAtAcceptance = false;
    try {
      await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
        "live at dual-reset acceptance", { timeoutMs: jitter(15000) });
      liveAtAcceptance = true;
    } catch (e) { /* recorded honestly below */ }
    // Current baseline at acceptance time (counters + app generation/phase).
    const frameCount = await page.evaluate(() => window.__dfFrameCount ?? null);
    const winF = frameCount?.window ?? null;
    const histF = frameCount?.history ?? null;
    const baseSub = await windowSubProbes(page);
    const basePhase = await m2Probe(page, "phase");
    // Manual resets: diagnostics ONLY (never proof).
    const winReset = await resetFault(page, "window");
    const seqOf = (s) => s === null || s === undefined ? null : {
      reset: !!s.firstResetSeen, resetGen: s.firstResetGen, resetReason: s.firstResetReason,
      resetSubId: s.firstResetSubId,
      fresh: !!s.freshAfterReset, freshGen: s.freshGenAfterReset, freshType: s.freshFrameType,
    };
    const winSeq = seqOf(winF);
    const histSeq = seqOf(histF);
    const slotsOk = (histEvidence?.history?.held ?? 0) > 0 &&
      dualResetSeen && liveAtAcceptance &&
      slotResetOk(winF, WIN_FRESH) &&
      slotResetOk(histF, ["m2.historyPage"]);
    recorder.record("sr-fault-slots-active-reset", slotsOk,
      `winHeld=${winHeldEvidence?.window?.held}; histHeld=${histEvidence?.history?.held}; ` +
      `staleHistReset=${histStaleReset}; dualResetSeen=${dualResetSeen}${dualResetErr ? `(${dualResetErr})` : ""}; ` +
      `liveAtAcceptance=${liveAtAcceptance}; ` +
      `winSeq=${JSON.stringify(winSeq)}; histSeq=${JSON.stringify(histSeq)}; ` +
      `winFrames=${JSON.stringify({ resets: winF?.resets, maxGen: winF?.maxGen })}; ` +
      `histFrames=${JSON.stringify({ resets: histF?.resets, maxGen: histF?.maxGen })}; ` +
      `baseline(gen=${baseSub?.generation},phase=${basePhase}); manualReset(win=${winReset},hist=${histStaleReset})`);
    await ctx.close().catch(() => {});
  }

  // 3. Delayed notify: a patch is HELD at the delivery boundary (slot active),
  //    then released; the DOM applies it.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server, {
      initScript: m2FaultInitScript({ holdWindow: { only: "patch" } }),
    });
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live baseline", { timeoutMs: jitter(15000) });
    // Show n-oak-a and BOTH children inside the 320px canvas BEFORE mutation.
    await panToShowOakSubtree(page, pg);
    const orderBefore = await domRowIds(page);
    await pg.sqlScript(severityScript("n-oak-a-1", 12, { convId: "conv-oak-target" }));
    await waitSql(pg, "severity committed", async () => (await nodeSeverity(pg, "n-oak-a-1")) === 12,
      { timeoutMs: jitter(10000) });
    await waitUntil(async () => {
      const f = await faultSummary(page);
      return f && f.window && f.window.held > 0;
    }, "patch held (slot active)", { timeoutMs: jitter(15000) });
    const patchHeld = await faultSummary(page);
    const released = await releaseFault(page, "window");
    await waitUntil(async () => {
      const rows = await domRowIds(page);
      const i1 = rows.indexOf("n-oak-a-1");
      const i2 = rows.indexOf("n-oak-a-2");
      return i1 >= 0 && i2 >= 0 && i1 < i2;
    }, "delayed patch applied", { timeoutMs: jitter(15000) });
    await pg.sqlScript(severityScript("n-oak-a-1", 5, { convId: "conv-oak-target" }));
    const delayedOk = (patchHeld?.window?.held ?? 0) > 0 && released > 0;
    recorder.record("sr-delayed-notify-patch", delayedOk,
      `held=${patchHeld?.window?.held}; released=${released}; orderBefore=${orderBefore.slice(0, 6)}`);
    await ctx.close().catch(() => {});
  }

  // 4. Absent notify: a commit with NO pg_notify wake hint. The server's bounded
  //    polling detects the head advance and pushes the patch; the DOM updates.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server);
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live baseline", { timeoutMs: jitter(15000) });
    // Show n-oak-a and BOTH children inside the 320px canvas BEFORE mutation.
    await panToShowOakSubtree(page, pg);
    const headBefore = await pg.head();
    await pg.sqlScript(severityScript("n-oak-a-1", 12, { notify: false, convId: "conv-oak-target" }));
    await waitSql(pg, "severity committed (no notify)", async () => (await pg.head()) > headBefore,
      { timeoutMs: jitter(10000) });
    // No notify: the patch must still arrive via the server's bounded polling.
    await waitUntil(async () => {
      const rows = await domRowIds(page);
      const i1 = rows.indexOf("n-oak-a-1");
      const i2 = rows.indexOf("n-oak-a-2");
      return i1 >= 0 && i2 >= 0 && i1 < i2;
    }, "absent-notify patch applied via polling", { timeoutMs: jitter(20000) });
    await pg.sqlScript(severityScript("n-oak-a-1", 5, { convId: "conv-oak-target" }));
    recorder.record("sr-absent-notify-patch", true,
      `headBefore=${headBefore}; headAfter=${await pg.head()}`);
    await ctx.close().catch(() => {});
  }

  // 5. Omit chunk -> resnapshot: the FINAL chunk of the initial snapshot is
  //    dropped at release (never delivered). The app sees an incomplete
  //    snapshot, requests a resnapshot, and recovers at a new generation.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server, {
      initScript: m2FaultInitScript({ holdWindow: { generation: "1", dropLast: true } }),
      expectLive: false,
    });
    await waitUntil(async () => {
      const f = await faultSummary(page);
      return f && f.window && f.window.held > 0;
    }, "snapshot parts held", { timeoutMs: jitter(15000) });
    const held = (await faultSummary(page))?.window?.held ?? 0;
    await releaseFault(page, "window"); // drops the final chunk
    await waitUntil(async () => {
      const cam = await cameraProbes(page);
      return cam !== null && parseInt(cam.generation, 10) >= 2;
    }, "resnapshot generation", { timeoutMs: jitter(20000) });
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live after resnapshot", { timeoutMs: jitter(15000) });
    const notice = await m2NoticeOf(page);
    const after = await faultSummary(page);
    const omitOk = held > 0 && (after?.window?.discardedStale ?? 0) > 0 &&
      notice !== null && notice.includes("resubscribed");
    recorder.record("sr-omit-chunk-resnapshot", omitOk,
      `held=${held}; discarded=${after?.window?.discardedStale}; notice=${JSON.stringify(notice)}`);
    await ctx.close().catch(() => {});
  }

  // 6. Bad base -> resnapshot: a patch is held, then released with its base
  //    CORRUPTED (base+1). The app rejects the stale base and resnapshots.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server, {
      initScript: m2FaultInitScript({ holdWindow: { only: "patch", corruptBase: true } }),
    });
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live baseline", { timeoutMs: jitter(15000) });
    // Show n-oak-a and BOTH children inside the 320px canvas BEFORE mutation.
    await panToShowOakSubtree(page, pg);
    const genBefore = parseInt((await windowSubProbes(page)).generation, 10);
    await pg.sqlScript(severityScript("n-oak-a-1", 12, { convId: "conv-oak-target" }));
    await waitUntil(async () => {
      const f = await faultSummary(page);
      return f && f.window && f.window.held > 0;
    }, "patch held", { timeoutMs: jitter(15000) });
    const released = await releaseFault(page, "window"); // corrupts base
    await waitUntil(async () => {
      const cam = await cameraProbes(page);
      return cam !== null && parseInt(cam.generation, 10) > genBefore;
    }, "resnapshot after bad base", { timeoutMs: jitter(20000) });
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live after bad-base resnapshot", { timeoutMs: jitter(15000) });
    const notice = await m2NoticeOf(page);
    await pg.sqlScript(severityScript("n-oak-a-1", 5, { convId: "conv-oak-target" }));
    const badBaseOk = released > 0 && notice !== null && notice.includes("resubscribed");
    recorder.record("sr-bad-base-resnapshot", badBaseOk,
      `released=${released}; genBefore=${genBefore}; notice=${JSON.stringify(notice)}`);
    await ctx.close().catch(() => {});
  }

  // 7. Journal gap exhausted (no holds): coverage regresses to empty; the
  //    server resets both slots; the app resubscribes and the final view is
  //    consistent with a fresh authorized read.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server);
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live baseline", { timeoutMs: jitter(15000) });
    const genBefore = parseInt((await windowSubProbes(page)).generation, 10);
    await pg.sqlScript(pruneJournalScript());
    await waitSql(pg, "journal exhausted", async () => (await journalCount(pg)) === 0,
      { timeoutMs: jitter(10000) });
    await waitForGenerationAtLeast(page, genBefore + 1, jitter(20000));
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live after gap", { timeoutMs: jitter(15000) });
    const finalEq = await assertFinalEquivalence(page, "ana", "sr gap final");
    const gapOk = finalEq.ok;
    recorder.record("sr-journal-gap-exhausted", gapOk,
      `genBefore=${genBefore}; problems=${JSON.stringify(finalEq.problems)}`);
    await ctx.close().catch(() => {});
  }

  // 8. Lost real command ack + reconnect offscreen. The DOM band list is
  //    VISIBLE-ONLY (07:08:41 evidence: clickRowById after dragPanRows(20)
  //    timed out — an off-window row has no clickable element), so the order
  //    is: (1) RESOLVE/SELECT the target WHILE VISIBLE (initial viewport),
  //    (2) scroll TRULY offscreen RETAINING the inspector+pin (the app
  //    restores camera/pin across the HMR boundary, ForestApp.scala:861),
  //    (3) SUBMIT while the target row is ABSENT, (4) keep it absent through
  //    settlement, (5) prove the REAL recovery — a passive metadata-only
  //    observer must capture the lookupReceipt answer for the EXACT held
  //    command (a DB receipt row alone does NOT prove recovery: it already
  //    existed before the disconnect) — AND the actual UI settled while the
  //    node is still absent (M1 stale-owner style: receipt consumed + live +
  //    pin retained) + EXACTLY ONE SQL receipt/audit/rev change, and only
  //    THEN (6) return visible for the EXACT M2-row claim badge (owner and
  //    rev — never substring). The owner is verified on the WIRE receipt
  //    frame and the badge: a Claimed DB receipt stores NO observed_owner
  //    (ReplyKind.observedOwner records owners only for refusal outcomes;
  //    WsSession derives it from the lookup actor for the wire frame only).
  //    conv-oak-target seeds FREE at rev 7, so the claim is Claimed(8)/ana.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server, {
      // Passive metadata-only receipt+lookup observer FIRST (native listener,
      // never rewraps a handler), then the result-frame hold interceptor.
      initScript: { content: m2ReceiptObserver + holdResultInitScript(TARGET).content },
    });
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live baseline", { timeoutMs: jitter(15000) });
    // Crash-resistant recording: any bounded wait that times out is recorded
    // as an honest observation failure WITH the evidence collected so far —
    // never a case crash that starves the sections below (the 07:08:41 run
    // lost every downstream m2-stream-recovery observation to one crash).
    let offscreenOk = false;
    let absentAtSettle = false;
    let absentAfterRemount = false;
    let receiptFrameOk = false;
    let outcomeNoticeOk = false;
    let outcomeNoticeText = null;
    let settledWhileAbsent = false;
    let singleSqlChange = false;
    let auditOk = false;
    let journalOk = false;
    let journalDelta = null;
    let badgeOk = false;
    let targetReachable = false;
    let receiptsBefore = [];
    let receiptsAfter = null;
    let auditDelta = null;
    let revDelta = null;
    let heldCmdId = "";
    let receiptFrame = null;
    let newReceipt = false;
    let expectedRev = null;
    let badgeAfter = null;
    let srErr = null;
    let noticeDiag = null;
    try {
      // (1) SELECT/RESOLVE WHILE VISIBLE: the initial viewport (worldTop 0)
      //     renders the oak subtree rows; n-oak-a is reachable here.
      await clickRowById(page, "n-oak-a");
      await waitUntil(async () => {
        const summary = await inspectorSummary(page);
        return summary !== null && summary.includes("n-oak-a");
      }, "resolve while visible", { timeoutMs: jitter(15000) });
      // SQL baselines for the exactly-one-change proof (receipts diffed by
      // command_id — no ORDER BY; audit/journal diffed by the appended seq tail).
      receiptsBefore = await pg.receiptRows("ana");
      const auditsBefore = await pg.auditRows();
      const journalBefore = await pg.journalRows();
      const convBefore = await pg.conversationRow("conv-oak-target");
      // (2) SCROLL TRULY OFFSCREEN (inspector+pin retained: the resolution is
      //     app state, not DOM state).
      await dragPanRows(page, 20);
      await settleCamera(page);
      const offscreenCam = await cameraProbes(page);
      const offscreenRows = await domRowIds(page);
      const absentOffscreen = !offscreenRows.includes("n-oak-a");
      offscreenOk = offscreenCam.worldTop > 1 && absentOffscreen;
      // (3) ARM the result hold BEFORE the command, then SUBMIT while the target
      //     row is ABSENT (claim acts on the resolved node, not the DOM row).
      await page.evaluate(() => { window.__dfHoldResults = true; });
      await clickAction(page, "claim");
      // The result frame is HELD by the init script: the ack is genuinely lost.
      await waitUntil(async () => {
        const held = await page.evaluate(() => (window.__dfHeldFrames ?? []).length);
        return held >= 1;
      }, "command ack held", { timeoutMs: jitter(15000) });
      const heldFrame = await page.evaluate(() =>
        (window.__dfHeldFrames ?? [])[0] ?? null);
      heldCmdId = heldFrame !== null ? String(heldFrame.commandId ?? "") : "";
      // (4) KEEP IT ABSENT THROUGH SETTLEMENT (camera restored across the HMR
      //     boundary per ForestApp.scala:861-914 — assert it, never assume).
      const settleCam = await cameraProbes(page);
      const settleRows = await domRowIds(page);
      absentAtSettle = settleCam.worldTop > 1 && !settleRows.includes("n-oak-a");
      // (5) Real reconnect through the production HMR boundary: the camera/pin
      //     are restored (still offscreen), the pending command is recovered.
      await remountViaShim(page);
      await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
        "live after reconnect", { timeoutMs: jitter(20000) });
      const remountRows = await domRowIds(page);
      absentAfterRemount = !remountRows.includes("n-oak-a");
      // (5b) REAL RECOVERY PROOF (client-side): the passive metadata-only
      //      observer captured the lookupReceipt answer for the EXACT held
      //      command. The DB row alone does NOT prove recovery (it existed
      //      before the disconnect); the client must ACTUALLY RECEIVE it.
      //      waitSql/waitUntil here return the FOUND receipt (truthy) or throw
      //      on timeout — the caught error is recorded, never swallowed.
      receiptFrame = await waitUntil(async () => {
        const receipts = await page.evaluate(() => window.__dfReceipts ?? []);
        return receipts.find((r) => r.commandId === heldCmdId) ?? null;
      }, "receipt frame for the exact command observed (client recovery)",
        { timeoutMs: jitter(20000) });
      // The conversation rev after the claim = the expected badge/receipt rev.
      const convAfter = await pg.conversationRow("conv-oak-target");
      expectedRev = convAfter !== null ? Number(convAfter[1]) : null;
      receiptFrameOk = receiptFrame !== null &&
        receiptFrame.outcome === "claimed" &&
        receiptFrame.owner === "ana" &&
        receiptFrame.claimRev === expectedRev;
      // (5c) UI SETTLED WHILE THE NODE IS ABSENT — receipt CONSUMPTION proof.
      //      Passive receipt arrival + a retained pin alone do NOT prove the UI
      //      CONSUMED the receipt. Model.settle ALWAYS sets
      //      notice = outcomeNotice(outcome) — Claimed => "Claim action:
      //      claimed." — rendered by noticeArea (cls "notice", role "status",
      //      DISTINCT from the m2-notice announcement area, so the selector is
      //      .notice:not(.m2-notice)). settle sets the notice UNCONDITIONALLY
      //      even when the target node is absent (only the badge update is
      //      skipped), so the mounted notice must appear WHILE the node is still
      //      absent (the offscreen scenario is preserved). Combined with the
      //      exact held/wire command/owner/rev (receiptFrameOk) and the retained
      //      selection pin, this is the consumption proof.
      const settleSummary = await inspectorSummary(page);
      const pinRetained = settleSummary !== null && settleSummary.includes("n-oak-a");
      try {
        outcomeNoticeText = await waitUntil(async () => {
          const [noticeText, rows] = await Promise.all([
            page.evaluate(() => {
              const el = document.querySelector(".notice:not(.m2-notice)");
              return el === null ? null : (el.textContent ?? "").trim();
            }),
            domRowIds(page),
          ]);
          const absent = !rows.includes("n-oak-a");
          return typeof noticeText === "string" && noticeText.length > 0 && absent
            ? noticeText : false;
        }, "mounted outcome notice (receipt consumed) while node still absent",
          { timeoutMs: jitter(15000) });
      } catch (e) {
        // Bounded, metadata-only diagnostics: distinguish "node genuinely
        // absent but the outcome notice never mounted (or mounted in the
        // m2-notice announcement area)" from "node not actually absent".
        // Captured on failure only; the rethrow keeps the honest srErr record.
        noticeDiag = await page.evaluate(() => {
          const notices = [...document.querySelectorAll(".notice")].map((el) => ({
            cls: el.className ?? "",
            text: (el.textContent ?? "").trim().slice(0, 100),
          }));
          const ids = [...document.querySelectorAll("[data-m2-id]")].map((el) =>
            el.getAttribute("data-m2-id"));
          return { notices, nOakAMounted: ids.includes("n-oak-a"), rowCount: ids.length };
        }).catch(() => null);
        throw e;
      }
      outcomeNoticeOk = outcomeNoticeText === "Claim action: claimed.";
      settledWhileAbsent = receiptFrameOk && absentAfterRemount && pinRetained &&
        outcomeNoticeOk;
      // (5d) EXACTLY ONE SQL change, FULLY ATTRIBUTED: one new receipt row
      //      (no duplicate from recovery) with command_id === the held command,
      //      outcome_kind "claimed", observed_rev === the conversation rev, and
      //      observed_owner COALESCED TO EMPTY — a Claimed receipt stores NO
      //      observed_owner (NULL, never 'ana'; ReplyKind.observedOwner records
      //      owners only for refusal outcomes); ONE new audit row attributed to
      //      actor "ana" for the EXACT command with the EXACT rev pair
      //      (before -> after); ONE journal owner/rev transition (op "claim",
      //      owner_after "ana", same rev pair). receiptRows has NO ORDER BY: diff
      //      by command_id, never by position. audit/journal are ORDER BY seq:
      //      the appended tail is the new row. The claim transaction is atomic,
      //      so once the receipt exists the audit/journal rows do too.
      const beforeIds = new Set(receiptsBefore.map((r) => r[0]));
      newReceipt = await waitSql(pg, "exactly one receipt after recovery", async () => {
        const rows = await pg.receiptRows("ana");
        if (rows.length !== receiptsBefore.length + 1) return false;
        const fresh = rows.find((r) => !beforeIds.has(r[0]));
        return fresh ?? false;
      }, { timeoutMs: jitter(15000) });
      receiptsAfter = (await pg.receiptRows("ana")).length;
      const convBeforeRev = convBefore !== null ? Number(convBefore[1]) : Number.NaN;
      const auditsAfter = await pg.auditRows();
      auditDelta = auditsAfter.length - auditsBefore.length;
      const journalAfter = await pg.journalRows();
      journalDelta = journalAfter.length - journalBefore.length;
      revDelta = convAfter !== null && convBefore !== null
        ? Number(convAfter[1]) - Number(convBefore[1]) : Number.NaN;
      // Receipt: exact command, claimed, observed_rev, observed_owner EMPTY.
      const receiptMetaOk = Array.isArray(newReceipt) && newReceipt.length === 4 &&
        String(newReceipt[0]) === heldCmdId &&
        newReceipt[1] === "claimed" &&
        newReceipt[2] === "" &&
        Number(newReceipt[3]) === expectedRev;
      // Audit: the single new row is ana's, the exact command, "claimed", with
      // the exact rev pair (before -> expectedRev).
      const newAudit = heldCmdId !== ""
        ? auditsAfter.find((r) => String(r[2]) === heldCmdId) : undefined;
      auditOk = auditDelta === 1 && newAudit !== undefined &&
        newAudit[0] === "ana" &&
        newAudit[1] === "conv-oak-target" &&
        newAudit[3] === "claimed" &&
        Number(newAudit[4]) === convBeforeRev &&
        Number(newAudit[5]) === expectedRev;
      // Journal: exactly one appended owner/rev transition (op "claim",
      // owner_after "ana", the same rev pair).
      const freshJournal = journalDelta === 1 ? journalAfter[journalBefore.length] : null;
      journalOk = freshJournal !== null &&
        freshJournal[0] === "conv-oak-target" &&
        freshJournal[1] === "claim" &&
        Number(freshJournal[2]) === convBeforeRev &&
        Number(freshJournal[3]) === expectedRev &&
        freshJournal[4] === "ana";
      singleSqlChange = revDelta === 1 && receiptMetaOk && auditOk && journalOk;
      // (6) RETURN VISIBLE FOR THE EXACT BADGE ONLY AFTER THE PROOF. Disarm
      //     the hold FIRST: its purpose (the genuinely lost ack) is proven; a
      //     lingering arm could hold the re-resolve's result frame. EXACT
      //     owner (=== "ana", never substring) and EXACT badge rev. NEVER
      //     select an absent row: the target must ACTUALLY be rendered by the
      //     trusted real camera (back at the top) before the click.
      await page.evaluate(() => { window.__dfHoldResults = false; });
      await panToExactWorldTop(page, 0);
      await settleCamera(page);
      try {
        await waitUntil(async () => (await domRowIds(page)).includes("n-oak-a"),
          "target row reachable for the badge (not absent)", { timeoutMs: jitter(10000) });
        targetReachable = true;
      } catch (e) { targetReachable = false; }
      if (targetReachable) await clickRowById(page, "n-oak-a");
      const readRowBadge = () => page.evaluate(() => {
        const row = document.querySelector("[data-m2-id='n-oak-a']");
        if (!row) return null;
        const owner = row.querySelector("[data-claim-owner]");
        const rev = row.querySelector("[data-claim-rev]");
        return {
          ownerAttr: owner ? (owner.getAttribute("data-claim-owner") ?? "") : null,
          revText: rev ? rev.textContent.trim() : null,
        };
      });
      await waitUntil(async () => {
        badgeAfter = await readRowBadge();
        return badgeAfter !== null && badgeAfter.ownerAttr === "ana" &&
          (expectedRev === null || badgeAfter.revText === String(expectedRev));
      }, "M2-row claim badge (EXACT owner+rev) after proof", { timeoutMs: jitter(20000) });
      badgeOk = badgeAfter !== null && badgeAfter.ownerAttr === "ana" &&
        (expectedRev === null || badgeAfter.revText === String(expectedRev));
    } catch (err) {
      srErr = errDetail(err);
    }
    recorder.record("sr-cmd-ack-lost-offscreen",
      srErr === null && offscreenOk && absentAtSettle && absentAfterRemount &&
      receiptFrameOk && settledWhileAbsent && singleSqlChange && targetReachable && badgeOk,
      `offscreen=${offscreenOk}/${absentAtSettle}/${absentAfterRemount}; ` +
      `receiptFrame=${JSON.stringify(receiptFrame)}; outcomeNotice=${JSON.stringify(outcomeNoticeText)}; ` +
      `settledWhileAbsent=${settledWhileAbsent}; ` +
      `receipts=${receiptsBefore.length}->${receiptsAfter}; audits+${auditDelta}(attributed=${auditOk}); ` +
      `journal+${journalDelta}(transition=${journalOk}); rev+${revDelta}; ` +
      `heldCmd=${heldCmdId}; expectedRev=${expectedRev}; receipt=${JSON.stringify(newReceipt)}; ` +
      `targetReachable=${targetReachable}; badge=${JSON.stringify(badgeAfter)}` +
      `${srErr !== null ? `; error=${srErr}` : ""}` +
      `${noticeDiag !== null ? `; noticeDiag=${JSON.stringify(noticeDiag)}` : ""}`);
    await ctx.close().catch(() => {});
  }

  // 9. Real reconnect with fresh auth: a genuine reconnect produces a NEW
  //    welcome + m2.supported and a NEW window generation that becomes ready.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server);
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live baseline", { timeoutMs: jitter(15000) });
    const genBefore = parseInt((await windowSubProbes(page)).generation, 10);
    await remountViaShim(page);
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live after reconnect", { timeoutMs: jitter(20000) });
    const genAfter = parseInt((await windowSubProbes(page)).generation, 10);
    const cam = await cameraProbes(page);
    const rows = await domRowIds(page);
    const reconnectOk = genAfter > genBefore && cam.phase === "live" && rows.length > 0;
    recorder.record("sr-reconnect-fresh-auth", reconnectOk,
      `gen ${genBefore}->${genAfter}; phase=${cam.phase}; rows=${rows.length}`);
    await ctx.close().catch(() => {});
  }

  // 10-12. Denials echo ONLY the requested id (no labels, owners, revisions).
  {
    const { client } = await connectRawM2(server, "ana");
    try {
      // History denied: maple (outside grants).
      const mapleHist = await readHistoryRaw(client, { nodeId: "n-maple-1", limit: 50 });
      const mapleDenied = Array.isArray(mapleHist.rows) && mapleHist.rows.length === 0;
      const mapleLeak = JSON.stringify(mapleHist).match(/owner|claimRev|revision|conv-maple/i);
      // History denied: hidden conversation.
      const hiddenHist = await readHistoryRaw(client, { nodeId: "n-oak-secret", limit: 50 });
      const hiddenDenied = Array.isArray(hiddenHist.rows) && hiddenHist.rows.length === 0;
      const hiddenLeak = JSON.stringify(hiddenHist).match(/owner|claimRev|revision|conv-oak-secret/i);
      // Resolve denied: maple + hidden -> Unavailable, no conversation/owner/rev.
      const mapleResolve = await resolveRaw(client, "denied-maple-1", "n-maple-1");
      const hiddenResolve = await resolveRaw(client, "denied-hidden-1", "n-oak-secret");
      const resolveDenied = mapleResolve.status === "unavailable" && mapleResolve.conversationId == null &&
        mapleResolve.badge == null && hiddenResolve.status === "unavailable" &&
        hiddenResolve.conversationId == null && hiddenResolve.badge == null;
      const resolveLeak = JSON.stringify([mapleResolve, hiddenResolve]).match(/owner|claimRev|conv-maple|conv-oak-secret/i);
      recorder.record("sr-history-denied-maple", mapleDenied && !mapleLeak,
        `rows=${mapleHist.rows?.length}; leak=${mapleLeak ? mapleLeak[0] : "none"}`);
      recorder.record("sr-history-denied-hidden", hiddenDenied && !hiddenLeak,
        `rows=${hiddenHist.rows?.length}; leak=${hiddenLeak ? hiddenLeak[0] : "none"}`);
      recorder.record("sr-resolve-denied-no-leak", resolveDenied && !resolveLeak,
        `maple=${JSON.stringify(mapleResolve)}; hidden=${JSON.stringify(hiddenResolve)}`);
    } finally {
      // E's RawWsClient.close() is SYNCHRONOUS (returns undefined) — calling
      // .catch on its result throws "Cannot read properties of undefined"
      // (the 08:11 crash). try/catch matches m2.mjs freshWindowRead/freshHistoryRead.
      try { client.close(); } catch { /* already closed */ }
    }
  }

  // 13. Resolve child canonical: resolving a CHILD node pins its canonical
  //     conversation (conv-oak-target), not the child's own id.
  {
    const { client } = await connectRawM2(server, "ana");
    try {
      const childResolve = await resolveRaw(client, "child-canonical-1", "n-oak-a-1");
      const canonicalOk = childResolve.status === "resolved" &&
        childResolve.conversationId === "conv-oak-target";
      recorder.record("sr-resolve-child-canonical", canonicalOk,
        `resolve=${JSON.stringify(childResolve)}`);
    } finally {
      try { client.close(); } catch { /* synchronous close; already closed */ }
    }
  }

  // 14. Reader full read: rae (Read grant, no Claim) reads window + history;
  //     claim is unavailable; no maple/hidden leak.
  {
    const ctx = await m2WorkerContext(contexts, "rae");
    const page = await openM2App(ctx, server);
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "rae live", { timeoutMs: jitter(15000) });
    const raeRows = await domRowIds(page);
    const raeHiddenLeak = raeRows.some((r) => HIDDEN_IDS.includes(r));
    // Claim unavailable for a reader.
    await clickRowById(page, "n-oak-a");
    await waitUntil(async () => {
      const summary = await inspectorSummary(page);
      return summary !== null && summary.includes("n-oak-a");
    }, "rae resolve", { timeoutMs: jitter(15000) });
    const claimDisabled = await isActionDisabled(page, "claim");
    // History readable for an authorized node.
    const raeHist = await freshHistoryRead(server, "rae", "n-oak-a");
    const histOk = Array.isArray(raeHist.rows) && raeHist.rows.length > 0;
    const readerOk = !raeHiddenLeak && claimDisabled && histOk && raeRows.length > 0;
    recorder.record("sr-reader-full-read", readerOk,
      `rows=${raeRows.length}; hiddenLeak=${raeHiddenLeak}; claimDisabled=${claimDisabled}; hist=${raeHist.rows?.length}`);
    await ctx.close().catch(() => {});
  }

  // 15. Bounded window: no whole-forest download.
  {
    const bounded = await freshWindowRead(server, "ana", { anchor: null, before: 200, after: 200 });
    const boundedSql = await sqlWindowPage(pg, { anchor: null, before: 80, after: 80, actor: "ana" });
    // Bounded by the engine read cap (500); NEVER the whole forest.
    const boundedOk = bounded.rows.length <= 500 && boundedSql.rows.length <= 500 &&
      bounded.rows.length < expected.length;
    recorder.record("sr-bounded-window-no-forest-download", boundedOk,
      `proto=${bounded.rows.length}; sql=${boundedSql.rows.length}; forest=${expected.length}`);
  }

  // 16. Final equivalence: VISIBLE settled DOM + GL, protocol fresh read for
  //     the same request, and an independent bounded fresh SQL read.
  {
    const ctx = await m2WorkerContext(contexts, "ana");
    const page = await openM2App(ctx, server);
    await waitUntil(async () => (await m2Probe(page, "phase")) === "live",
      "live baseline", { timeoutMs: jitter(15000) });
    await panToExactWorldTop(page, 0);
    await settleCamera(page);
    const finalEq = await assertFinalEquivalence(page, "ana", "sr final");
    recorder.record("sr-final-fresh-read", finalEq.ok,
      `dom=${finalEq.domCount}; gl=${finalEq.glCount}; proto=${finalEq.protoCount}; sql=${finalEq.sqlCount}; problems=${JSON.stringify(finalEq.problems)}`);
    await ctx.close().catch(() => {});
  }
}
