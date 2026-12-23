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
import { fileURLToPath } from "node:url";

import { ServerProcess } from "./server.mjs";
import { PgHarness } from "./pg.mjs";
import { Recorder } from "./report.mjs";
import {
  launchBrowser, makeContext, openApp, selectNode, clickAction, isActionDisabled,
  actionLabel, badgeOf, noticeText, historyRowCount, inspectorSummary,
  connectionState, webglCardCheck, waitUntil, closeContexts,
  TARGET, OTHER_OAK, MAPLE_CONV,
} from "./browser.mjs";
import {
  RawWsClient, frameHello, frameWatch, frameCommand, frameClaim,
  frameHistory, frameLookupReceipt,
} from "./wsclient.mjs";

// --- CLI ---------------------------------------------------------------------

const args = parseArgs(process.argv.slice(2));
const CASES = ["claim-race", "claim-lifetime", "stale-owner", "access"];
const caseName = args["case"] ?? "";
if (!CASES.includes(caseName)) {
  console.error(`main.mjs: --case must be one of ${CASES.join(", ")}`);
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

async function main() {
  server = new ServerProcess({ classpathFile, pgEnvFile, assetRoot, logDir: path.join(runDir, "logs") });
  await server.start();
  browser = await launchBrowser();

  const contexts = [];
  try {
    switch (caseName) {
      case "claim-race": await caseClaimRace(contexts); break;
      case "claim-lifetime": await caseClaimLifetime(contexts); break;
      case "stale-owner": await caseStaleOwner(contexts); break;
      case "access": await caseAccess(contexts); break;
    }
  } finally {
    await closeContexts(contexts);
    try { await pg.dropBarrier(); } catch { /* barrier may never have been installed */ }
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
  recorder.record("race-commit-ben-conflict-visible",
    /someone else claimed/i.test(benConflictNotice),
    `ben notice='${benConflictNotice}'`);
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

  // Foreign release denied: Ben (not the owner) tries to release.
  const journalBefore = (await pg.journalRows()).length;
  await selectNode(benPage, TARGET); // pins rev 8 (owner ana)
  await clickAction(benPage, "refresh-selection");
  await clickAction(benPage, "release");
  await waitUntil(async () => /only the owner/i.test(await noticeText(benPage)),
    "ben sees the notOwner refusal", { timeoutMs: jitter(15000) });
  const rowForeign = await pg.conversationRow(TARGET);
  const journalAfter = await pg.journalRows();
  const auditForeign = await pg.auditRows();
  const foreignOk = rowForeign[0] === "ana" && rowForeign[1] === "8"
    && journalAfter.length === journalBefore
    && auditForeign.some((r) => r[0] === "ben" && r[3] === "notOwner" && r[4] === "8" && r[5] === "8");
  recorder.record("lifetime-foreign-release-denied", foreignOk,
    `sql owner='${rowForeign[0]}' rev=${rowForeign[1]}; journal ${journalBefore}->${journalAfter.length}; ` +
    `audit notOwner rows=${auditForeign.filter((r) => r[3] === "notOwner").length}`);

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
  // revision is 10: rejected as a conflict, owner and revision untouched.
  const rowBefore = await pg.conversationRow(TARGET);
  await clickAction(tab1, "release");
  await waitUntil(async () => /someone else claimed/i.test(await noticeText(tab1)),
    "tab1 sees the stale-release conflict", { timeoutMs: jitter(15000) });
  await badgeIs(tab1, "10", "ana");
  const rowAfter = await pg.conversationRow(TARGET);
  recorder.record("stale-release-rejected",
    rowBefore[0] === "ana" && rowBefore[1] === "10" && rowAfter[0] === "ana" && rowAfter[1] === "10",
    `row before='${JSON.stringify(rowBefore)}' after='${JSON.stringify(rowAfter)}' (stale release at pinned rev 8)`);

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
  recorder.record("case-execution", false, String(err?.message ?? err));
  try {
    const summary = recorder.writeOutputs();
    console.log(`main.mjs: case=${caseName} observations=${summary.total} failed=${summary.failed}`);
  } catch { /* diagnostics best effort */ }
  try { await browser?.close(); } catch { /* best effort */ }
  try { await server?.stop(); } catch { /* best effort */ }
  clearTimeout(watchdog);
  process.exit(1);
});
