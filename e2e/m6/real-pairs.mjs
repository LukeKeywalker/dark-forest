// DarkForest M6 REAL-2 — REAL paired capture driver (`real-pairs.mjs`).
// Owner: worker A. STATIC-ONLY in this round (no execution/checks/build).
//
// CONTRACT (REQUIRED, stable — F integrates through exactly this):
//   export async function runRealPairs({ server, browser, actor, fixture, outDir })
//     server   : real ServerProcess handle { origin } — F has ALREADY
//                POSTed the producer fixture and claimed it; this driver
//                performs NO SQL and NO ingest.
//     browser  : real pinned Playwright browser (already launched).
//     actor    : synthetic authorized actor (F passes 'ana').
//     fixture  : P's REAL fixture module:
//                  { events, selectedId, conversationId, frozenNowSeconds,
//                    expected, ... }
//     outDir   : EXISTING empty run-owned private directory (already
//                created by the e2e case) inside target/verification.
//                Case subdirectories are created HERE with mkdirSync
//                mode 0700 under validated safe ids (createFreshEvidenceDir
//                is deliberately NOT used — it forbids this nesting).
//   Returns { ok, cases: [{ id, ok, assertions, dir, ... }], wheel, proofs,
//             summaryPath, ... } and ALWAYS writes summary.json into outDir.
//   ANY fault (case failure, gate failure, missing K/W result, negative)
//   makes the run non-passing (ok=false, exit signal via the return).
//
// SIDE TOPOLOGY (no fake-server replay anywhere):
//   REFERENCE : P's real-reference backend — `startRealReference({fixture,
//               outDir})` (./real-reference.mjs) serves the ORIGINAL
//               dashboard; this driver navigates to `reference.origin +
//               "/legacy/"` (MANDATORY path). Closed in `finally`.
//   REWRITE   : the REAL guarded Scala server at `server.origin +
//               "/dark-forest/"`, authenticated through the REAL synthetic
//               test-session endpoint (loginCookie from ../harness/browser.mjs
//               returns { name, value }; the cookie is added with the SAME
//               shape makeContext uses: domain 127.0.0.1, path /dark-forest/,
//               httpOnly, sameSite Strict, session cookie).
//
// SCENARIOS (serialized, one pair at a time, desktop 1920x1080 DPR 1 except
// mobile-selected 390x844 coarse touch; @100 the selected/default pair IS
// the baseline — no separate zoom-100 case):
//   default            fresh pair, NO interaction; measured baseline; then
//                      W's wheel check on the rewrite page (untouched pair
//                      measured first; health RE-CHECKED after the wheel).
//   selected           REAL legacy card click + REAL GL hit click
//                      (__dfHits stable rect); inspector open on both sides.
//   history            selected, then REAL history-jump controls on both
//                      sides (#jump-history / [data-action=history-jump]).
//   mobile-selected    390x844 hasTouch/isMobile; REAL tap selection on both
//                      sides (touchscreen.tap at the stable hit point).
//   zoom-40/55/70/85/115/130   REAL +/− controls toward the target on both
//                      sides; the ACHIEVED readout is measured and must
//                      equal the target on BOTH sides (no weakening; an
//                      unreachable target fails the case honestly).
//
// HEALTH (fail-closed, both sides, connection-gate.mjs): watchHealth BEFORE
// goto on each side; gates at readiness / post-interactions / pre-settle /
// post-settle / final; settleScreenshot gates around EACH screenshot
// internally. This driver NEVER reopens a failed page and NEVER accepts an
// unhealthy metric as a pass. Reconnect handling and the preexisting five
// negatives live in F / the old harness — NOT here.
//
// K (./real-proofs.mjs): after settle, WHILE BOTH PAGES ARE OPEN:
//   await proveRealPair({ id, legacyPage: refPage, rewritePage: realPage,
//                         legacyPng: refShot.buffer, rewritePng: realShot.buffer,
//                         fixture, config, selectedId, zoomPct })
//   → { ok, assertions: [{name, ok, detail}], observations }; results are
//   embedded per case; an incomplete/absent K result FAILS the case.
//
// W (./real-wheel.mjs): after the untouched DEFAULT pair is measured:
//   await checkRealWheel({ page: realPage, outDir }) → { ok, assertions? }
//   wheel.ok is REQUIRED; results preserved in the summary; health is
//   re-checked (final gate) after the wheel.
//
// EVIDENCE per case dir (mkdir 0700, safe ids, never reused):
//   reference-real.png, rewrite-real.png (fresh individual designs),
//   side-by-side.png (renderSideBySide from compare.mjs — VISIBLE labels),
//   diff.png (diffImages over the RAW shot buffers), metrics.json
//   (assertions + observations + health phases), manifest.json (bundle
//   provenance SHA-256, fixture hash, server/reference origins, gate SHA),
//   paths.json; on failure ALSO failure.json + diagnostic-<side>.png
//   captured BEFORE the pages close. summary.json at outDir root always.
//
// DYNAMIC WS PROOF (no private data): the bounded connection-gate sample
// log (readHealthLog) plus everReady/latched facts are recorded per side —
// state tags and timestamps ONLY, never frame bodies or payloads.
//
// Loopback isolation: every context routes "**/*" allowing ONLY its side's
// origin; anything else is aborted and counted (`blockedRequests`, recorded;
// a nonzero count is an assertion failure).

import path from "node:path";
import fs from "node:fs";
import {
  freezeClock, settleScreenshot, waitForStableHit, measureEnvironment,
  attachDiagnostics, legacyLandmarks, CAPTURE_DEFAULTS,
} from "./capture.mjs";
import { watchHealth, requireHealthy, readHealthLog } from "./connection-gate.mjs";
import { renderSideBySide } from "./compare.mjs";
import { diffImages, sha256 } from "./pngcodec.mjs";
import { loginCookie } from "../harness/browser.mjs";
import { startRealReference } from "./real-reference.mjs";
import { proveRealPair } from "./real-proofs.mjs";
import { checkRealWheel } from "./real-wheel.mjs";
import { checkRealTime } from "./real-time.mjs";

const DESKTOP = Object.freeze({
  viewport: { width: 1920, height: 1080 },
  deviceScaleFactor: 1,
  reducedMotion: "reduce",
  timezoneId: "UTC",
  hasTouch: false,
  isMobile: false,
  theme: CAPTURE_DEFAULTS.theme ?? "forest",
  font: CAPTURE_DEFAULTS.font ?? "monospace",
});
const MOBILE = Object.freeze({ ...DESKTOP, viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true });

const SAFE_CASE_ID = /^[a-z0-9][a-z0-9._-]*$/i;

/** Create a fresh private case dir under the (pre-validated) outDir. */
function freshCaseDir(outDir, caseId) {
  if (!SAFE_CASE_ID.test(caseId)) throw new Error(`real-pairs: unsafe case id: ${caseId}`);
  const dir = path.join(outDir, caseId);
  fs.mkdirSync(dir, { mode: 0o700 }); // non-recursive: throws if it exists
  return dir;
}

/** Validate the F-provided outDir. F passes an EMPTY run-owned path that
 *  may be NESTED inside the e2e run tree, e.g.
 *    target/verification/e2e-<run>/real-pairs
 *    target/verification/e2e-<run>/cases/m6-real/real-pairs
 * Permitted EXACTLY when: the leaf is `real-pairs`, the path is under
 * <repoRoot>/target/verification (every ancestor a real directory), the
 * verification root and the path itself are never symlinks
 * (fs.realpathSync(resolved) === resolved), the path is an existing EMPTY
 * directory. Case subdirs (incl. an eventual `reference`) are created ONLY
 * via freshCaseDir (safe id, mkdir 0700, never reused). */
function validateOutDir(outDir) {
  const repoRoot = path.resolve(import.meta.dirname, "..", "..");
  const resolved = path.resolve(outDir);
  const verificationRoot = path.join(repoRoot, "target", "verification");
  if (!resolved.startsWith(verificationRoot + path.sep)) {
    throw new Error(`real-pairs: outDir must live under target/verification: ${resolved}`);
  }
  if (path.basename(resolved) !== "real-pairs") {
    throw new Error(`real-pairs: outDir leaf must be exactly "real-pairs": ${resolved}`);
  }
  // EXACT e2e-* shape: relative to target/verification the path must be
  //   e2e-<run>/real-pairs            (or e2e-<run>/<nested>/real-pairs)
  // — first segment starts with "e2e-", leaf is "real-pairs".
  const relSegments = path.relative(verificationRoot, resolved).split(path.sep);
  if (relSegments.length < 2 || !/^e2e-/.test(relSegments[0])) {
    throw new Error(`real-pairs: outDir must match target/verification/e2e-*/…/real-pairs: ${resolved}`);
  }
  // The verification root itself must be a real, non-symlink directory.
  const rootSt = fs.lstatSync(verificationRoot);
  if (rootSt.isSymbolicLink() || !rootSt.isDirectory()) {
    throw new Error(`real-pairs: target/verification must be a real directory`);
  }
  // No symlink anywhere in the chain: realpath must equal the resolved path.
  if (fs.realpathSync(resolved) !== resolved) {
    throw new Error(`real-pairs: outDir path resolves through a symlink — refusing`);
  }
  const st = fs.lstatSync(resolved); // lstat: never follow symlinks
  if (st.isSymbolicLink()) throw new Error(`real-pairs: outDir is a symlink — refusing`);
  if (!st.isDirectory()) throw new Error(`real-pairs: outDir is not a directory`);
  if (fs.readdirSync(resolved).length !== 0) {
    throw new Error(`real-pairs: outDir must be EMPTY (fresh run-owned dir)`);
  }
  return resolved;
}

/** One context for one side: frozen config + persistence seeds + strict
 *  origin routing. Cookie (rewrite side) uses the makeContext shape. */
async function openSideContext(browser, config, allowedOrigin, { cookie = null, seedUiState = false } = {}) {
  const context = await browser.newContext({
    viewport: config.viewport,
    deviceScaleFactor: config.deviceScaleFactor,
    reducedMotion: config.reducedMotion,
    timezoneId: config.timezoneId,
    hasTouch: config.hasTouch,
    isMobile: config.isMobile,
  });
  await context.addInitScript(({ theme, font, seedUiState }) => {
    // Persistence INPUTS only — never rendered-page overrides.
    try { window.localStorage.setItem("darkforest.theme", theme); } catch { /* optional */ }
    try { window.localStorage.setItem("darkforest.font", font); } catch { /* optional */ }
    if (seedUiState) {
      try {
        window.sessionStorage.setItem("darkforest.ui",
          JSON.stringify({ version: 5, palette: theme }));
      } catch { /* optional */ }
    }
  }, { theme: config.theme, font: config.font, seedUiState });
  const blocked = [];
  await context.route("**/*", (route) => {
    const url = route.request().url();
    let origin = null;
    try { origin = new URL(url).origin; } catch { /* malformed */ }
    if (origin === allowedOrigin) { route.continue(); return; }
    if (blocked.length < 200) blocked.push({ url: url.slice(0, 160) });
    route.abort();
  });
  if (cookie) {
    await context.addCookies([{
      name: cookie.name, value: cookie.value,
      domain: "127.0.0.1", path: "/dark-forest/",
      httpOnly: true, sameSite: "Strict", expires: -1,
    }]);
  }
  return { context, blocked };
}

/** Loopback origin guard: EXACTLY http://127.0.0.1:<port> and nothing else
 *  (no other host forms, no paths, no schemes). */
const LOOPBACK_ORIGIN = /^http:\/\/127\.0\.0\.1:\d+$/;
function requireLoopbackOrigin(origin, what) {
  if (typeof origin !== "string" || !LOOPBACK_ORIGIN.test(origin)) {
    throw new Error(`real-pairs: ${what} must be exactly http://127.0.0.1:<port> (refusing: ${String(origin).slice(0, 80)})`);
  }
  return origin;
}

/** Bundle provenance: the ACTUAL optimized response body served at
 *  /dark-forest/dist/main.js — browser/web/main.js is only the HMR-boundary
 *  loader shim that `import * as ForestModule from "./dist/main.js"`, so the
 *  REAL bundle body is the dist segment under DF_ASSET_ROOT — compared
 *  against the local browser/web/dist/main.js. NEVER "unavailable": a
 *  missing body, a failed fetch or a mismatch is a recorded FAILURE. The
 *  session cookie is used ONLY against the validated server origin (never
 *  transmitted to any other origin) and NEVER recorded anywhere. */
async function bundleProvenance(server, cookie) {
  requireLoopbackOrigin(server.origin, "server.origin");
  const localSha = sha256(await fs.promises.readFile(path.resolve(process.env.M9_GUARDED_WEB || "browser/web", "dist/main.js")));
  let servedSha = null;
  let bytes = 0;
  let status = null;
  try {
    const res = await fetch(`${server.origin}/dark-forest/dist/main.js`, {
      headers: { Cookie: `${cookie.name}=${cookie.value}` },
      redirect: "error", // redirects are refused, never followed
    });
    status = res.status;
    if (res.ok) {
      const buf = Buffer.from(await res.arrayBuffer());
      bytes = buf.length;
      servedSha = sha256(buf);
    }
  } catch { /* bounded: recorded as failure below */ }
  return { localSha, servedSha, bytes, status, equal: servedSha !== null && servedSha === localSha };
}

/** Count REAL WebSocket frames SAFELY: attach BEFORE navigation, count
 *  ONLY (never retain frame data/bodies). Playwright WebSocket emits
 *  'framereceived' (verified playwright-core types.d.ts:23977). */
function attachWsFrameCounter(page, counter) {
  page.on("websocket", (ws) => {
    ws.on("framereceived", () => { counter.received += 1; });
    ws.on("close", () => { counter.closed += 1; });
    ws.on("socketerror", () => { counter.errors += 1; });
  });
}

/** Legacy zoom: bounded REAL steps on #plus/#minus toward the target; stop
 *  at target or boundary (overshoot is not comparable). */
async function reachZoomLegacy(page, targetPct, budget = 12) {
  for (let i = 0; i < budget; i++) {
    const cur = await page.evaluate(() =>
      Number((document.querySelector("#zoom-level")?.textContent ?? "").replace("%", "")) || null);
    if (cur === targetPct) break;
    if (cur !== null && (targetPct < 100 ? cur < targetPct : cur > targetPct)) break;
    await page.click(targetPct < 100 ? "#minus" : "#plus");
    await page.waitForTimeout(150);
  }
  return page.evaluate(() => document.querySelector("#zoom-level")?.textContent?.trim() ?? null);
}

/** Rewrite zoom: matrix.mjs:832-868 style — bounded REAL steps reading
 *  data-camera-scale on [data-region="progressive"] (NOT the screen root),
 *  stop at target or boundary, then INSIST the #zoom-level readout equals
 *  round(scale*100) and the achieved scale equals the target exactly. */
async function reachZoomRewrite(page, targetPct, budget = 12) {
  let clicks = 0;
  for (; clicks < budget; clicks++) {
    const scale = await page.evaluate(() => {
      const r = document.querySelector('[data-region="progressive"]');
      return r ? Number(r.getAttribute("data-camera-scale")) : null;
    });
    const pct = scale === null ? 100 : Math.round(scale * 100);
    if (pct === targetPct) break;
    if (targetPct < 100 ? pct < targetPct : pct > targetPct) break;
    await page.click(`[data-action="${targetPct < 100 ? "zoom-out" : "zoom-in"}"]`);
    await page.waitForTimeout(150);
    clicks++;
  }
  await page.waitForFunction(() => {
    const out = document.querySelector("#zoom-level");
    const r = document.querySelector('[data-region="progressive"]');
    if (!out || !r) return false;
    const scale = Number(r.getAttribute("data-camera-scale"));
    if (!Number.isFinite(scale)) return false;
    return out.textContent.trim() === `${Math.max(1, Math.round(scale * 100))}%`;
  }, null, { timeout: 8000 });
  await page.waitForTimeout(250); // settle after zoom
  const readout = await page.evaluate(() => document.querySelector("#zoom-level")?.textContent?.trim() ?? null);
  const scale = await page.evaluate(() => {
    const r = document.querySelector('[data-region="progressive"]');
    return r ? Number(r.getAttribute("data-camera-scale")) : null;
  });
  return { readout, scale, achieved: scale === null ? null : Math.round(scale * 100), clicks };
}

/** Measure the zoom readouts on BOTH surfaces WITHOUT interacting (used for
 *  the default pair and as the baseline fact everywhere): legacy #zoom-level
 *  text vs rewrite round(data-camera-scale*100) on [data-region=progressive]. */
async function measureZoomBoth(refPage, realPage) {
  const legacy = await refPage.evaluate(() => document.querySelector("#zoom-level")?.textContent?.trim() ?? null);
  const rewrite = await realPage.evaluate(() => {
    const r = document.querySelector('[data-region="progressive"]');
    const scale = r ? Number(r.getAttribute("data-camera-scale")) : null;
    return Number.isFinite(scale) ? `${Math.max(1, Math.round(scale * 100))}%` : null;
  });
  return { legacy, rewrite };
}

/** One scenario: both sides, gates, interactions, settle, K proofs, evidence. */
async function runCase(ctx, caseId, config, selectedId, zoomPct) {
  const { server, browser, actor, fixture, outDir } = ctx;
  const dir = freshCaseDir(outDir, caseId);
  const assertions = [];
  const record = (name, ok, detail) => assertions.push({ name, ok: !!ok, detail: String(detail ?? "") });
  const diagnostics = { legacy: [], rewrite: [] };
  const phases = { legacy: [], rewrite: [] };
  const gate = async (side, page, phase) => {
    phases[side].push(phase);
    const res = await requireHealthy(page, side, phase, { soft: true });
    record(`health-${side}-${phase}`, res.ok, JSON.stringify(res));
    if (!res.ok) {
      const err = new Error(`real connection gate ${side}/${phase}`);
      err.health = res;
      throw err;
    }
  };

  // Producer-node inventory (fixture-derived; used by the default
  // no-selection check, the badge totals and the inventory measurement).
  const producerInventory = Array.isArray(fixture.nodes)
    ? fixture.nodes
    : (Array.isArray(fixture.events) ? fixture.events : []);
  const producerIds = producerInventory
    .map((n) => (typeof n === "string" ? n : (n?.id ?? n?.nodeId ?? null)))
    .filter((id) => typeof id === "string" && id.length > 0);

  let refContext = null;
  let realContext = null;
  let refPage = null;
  let realPage = null;
  let wheel = null;
  let proofs = null;
  try {
    // ---- REFERENCE (ORIGINAL) side: P's backend, /legacy/ mandatory ----
    const refSide = await openSideContext(browser, config, ctx.referenceOrigin);
    refContext = refSide.context;
    refPage = await refContext.newPage();
    attachDiagnostics(refPage, diagnostics.legacy);
    await freezeClock(refPage, fixture);
    await watchHealth(refPage, "legacy");
    await refPage.goto(`${ctx.referenceOrigin}/legacy/`, { waitUntil: "domcontentloaded" });
    await refPage.waitForSelector("#forest [data-node]", { timeout: 20000 });
    await gate("legacy", refPage, "readiness");

    // ---- REWRITE side: REAL server, REAL session cookie ----------------
    const cookie = await loginCookie(server, actor); // { name, value } — measured
    const realSide = await openSideContext(browser, config, server.origin, { cookie, seedUiState: true });
    realContext = realSide.context;
    realPage = await realContext.newPage();
    attachDiagnostics(realPage, diagnostics.rewrite);
    // SAFE real-WS frame counts ONLY (attached BEFORE navigation; never any
    // frame data).
    const wsCounter = { received: 0, closed: 0, errors: 0 };
    attachWsFrameCounter(realPage, wsCounter);
    await freezeClock(realPage, fixture);
    await watchHealth(realPage, "rewrite");
    await realPage.goto(`${server.origin}/dark-forest/`, { waitUntil: "domcontentloaded" });
    await realPage.waitForSelector("#dark-forest-root .darkforest-screen", { timeout: 20000 });
    // matrix:559-580 pattern: CONNECTED (or an explicit refusal reaching the
    // gate fast) BEFORE expecting rows; then [data-m2="active"] and REAL
    // mounted hits — never merely the shell (prevents initial timing fails).
    await Promise.race([
      realPage.waitForSelector('[data-connection="connected"]', { timeout: 20000 }),
      realPage.waitForFunction(
        () => /refused|badRequest/i.test(
          document.querySelector("[data-connection]")?.textContent ?? ""),
        null, { timeout: 20000 }),
    ]);
    await gate("rewrite", realPage, "readiness");
    await realPage.waitForSelector('[data-m2="active"]', { timeout: 20000 });
    await Promise.race([
      realPage.waitForFunction(() => document.querySelectorAll("[data-m2-id]").length > 0,
        null, { timeout: 20000 }),
      realPage.waitForFunction(
        () => /refused|badRequest/i.test(
          (document.querySelector("[data-connection]")?.textContent ?? "") +
          (document.querySelector("[data-notice]")?.textContent ?? "")),
        null, { timeout: 20000 }),
    ]);

    // ---- interactions: REAL controls only ------------------------------
    if (selectedId) {
      // Legacy: REAL card click (touchscreen tap on coarse touch); the
      // inspector (#details) must open on it.
      if (config.isMobile) {
        const cardBox = await refPage.locator(`#forest [data-node="${selectedId}"]`).boundingBox();
        if (!cardBox) throw new Error(`real-pairs: no bounding box for legacy card ${selectedId}`);
        await refPage.touchscreen.tap(cardBox.x + cardBox.width / 2, cardBox.y + cardBox.height / 2);
      } else {
        await refPage.click(`#forest [data-node="${selectedId}"]`);
      }
      const refSel = await refPage.waitForFunction((id) => {
        const el = document.querySelector("#details");
        return (el?.getAttribute("data-node") || null) === id ? true : null;
      }, selectedId, { timeout: 10000 }).then(() => selectedId).catch(() => null);
      // Rewrite: REAL GL hit click at the STABLE __dfHits rect (tap on
      // coarse touch). The selected-row wait is the capture.mjs:451
      // waitForFunction ATTRIBUTE check — the accessible list is hidden by
      // default, so a default-visible selector would never match.
      const stable = await waitForStableHit(realPage, selectedId, { timeoutMs: 20000 });
      if (config.isMobile) {
        await realPage.touchscreen.tap(
          stable.box.x + stable.hit.x + stable.hit.w / 2,
          stable.box.y + stable.hit.y + stable.hit.h / 2);
      } else {
        await realPage.mouse.click(
          stable.box.x + stable.hit.x + stable.hit.w / 2,
          stable.box.y + stable.hit.y + stable.hit.h / 2);
      }
      await realPage.waitForFunction(
        (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
        selectedId, { timeout: 10000 },
      );
      await gate("rewrite", realPage, "post-select");
      record("real-selection-matched-both", refSel === selectedId,
        `reference inspector data-node=${refSel} rewrite exact [data-m2-id=${selectedId}][data-selected=true] mounted; target=${selectedId}`);
      if (caseId === "history") {
        const lctrl = refPage.locator("#jump-history");
        const rctrl = realPage.locator('[data-action="history-jump"]');
        record("real-history-controls-visible",
          await lctrl.isVisible() && await rctrl.isVisible(),
          "#jump-history / [data-action=history-jump]");
        await lctrl.click();
        await rctrl.click();
        await refPage.waitForFunction(() =>
          document.querySelectorAll("#details [data-history-key]").length > 0,
          undefined, { timeout: 10000 });
        await realPage.waitForFunction(() =>
          document.querySelectorAll("[data-history-row]").length > 0,
          undefined, { timeout: 10000 });
        record("real-history-rows-both", true,
          `legacy rows=${await refPage.evaluate(() => document.querySelectorAll("#details [data-history-key]").length)} rewrite rows=${await realPage.evaluate(() => document.querySelectorAll("[data-history-row]").length)}`);
      }
    } else {
      // Paired DEFAULT: NONE — measured EXACTLY: only real row selections
      // count ([data-m2-id][data-selected=true]); unrelated selected
      // controls (toolbar etc.) are EXCLUDED; no aria-selected row; the
      // LEGACY inspector carries no run-heading (collapsed/empty). K's
      // proofs independently prove the default has no actual selected runs.
      const realRowSel = await realPage.evaluate(() =>
        document.querySelectorAll("[data-m2-id][data-selected='true']").length);
      const realAriaSel = await realPage.evaluate(() =>
        document.querySelectorAll("[aria-selected='true'][data-m2-id]").length);
      const refInspector = await refPage.evaluate((ids) => {
        const el = document.querySelector("#details");
        const node = el?.getAttribute("data-node") || "";
        // The static "Run details" heading is NOT a selection (the user page
        // carries it always); the fact is whether ANY producer run id is
        // present in the inspector text (= a selected run shown).
        const text = el?.textContent ?? "";
        const hasSelectedId = ids.some((id) => text.includes(id));
        return { node, hasSelectedId };
      }, producerIds);
      record("real-default-no-selection",
        realRowSel === 0 && realAriaSel === 0 && refInspector.node === "" && !refInspector.hasSelectedId,
        `rewrite exact [data-m2-id][data-selected=true]=${realRowSel} (unrelated selected controls EXCLUDED), [aria-selected=true][data-m2-id]=${realAriaSel}; LEGACY inspector data-node="${refInspector.node}" anyProducerIdInInspector=${refInspector.hasSelectedId} (static Run details heading is not a selection)`);
    }
    if (zoomPct !== null && zoomPct !== undefined) {
      const legacyReadout = await reachZoomLegacy(refPage, zoomPct);
      const rz = await reachZoomRewrite(realPage, zoomPct);
      record(`real-zoom-${zoomPct}-matched-both`,
        legacyReadout === `${zoomPct}%` && rz.readout === `${zoomPct}%` && rz.achieved === zoomPct,
        `legacy=${legacyReadout} rewrite readout=${rz.readout} achieved=${rz.achieved}% clicks=${rz.clicks} target=${zoomPct}% (exact on BOTH; readout==scale; no weakening)`);
    }
    // Zoom facts on BOTH surfaces even for the untouched default pair.
    const zoomBoth = await measureZoomBoth(refPage, realPage);
    record(`real-zoom-readouts-${caseId}`,
      zoomBoth.legacy !== null && zoomBoth.rewrite !== null &&
      zoomBoth.legacy === zoomBoth.rewrite,
      `legacy=${zoomBoth.legacy} rewrite=${zoomBoth.rewrite} (#zoom-level vs round(data-camera-scale*100) on [data-region=progressive])`);
    await gate("legacy", refPage, "post-interactions");
    await gate("rewrite", realPage, "post-interactions");

    // ---- measured frozen facts (clock/theme/DPR/zoom/selection) --------
    const refMeas = await measureEnvironment(refPage, fixture, config);
    const realMeas = await measureEnvironment(realPage, fixture, config);
    record("real-clock-frozen-both", refMeas.clockFrozen && realMeas.clockFrozen,
      `ref=${refMeas.clockNowSeconds} real=${realMeas.clockNowSeconds} frozen=${fixture.frozenNowSeconds}`);
    record("real-dpr-both", refMeas.dpr === config.deviceScaleFactor && realMeas.dpr === config.deviceScaleFactor,
      `ref dpr=${refMeas.dpr} real dpr=${realMeas.dpr} expected=${config.deviceScaleFactor}`);
    record("real-theme-both", refMeas.theme === config.theme && realMeas.theme === config.theme,
      `ref data-theme=${refMeas.theme} real data-theme=${realMeas.theme} expected=${config.theme} (BOTH)`);
    const fontToken = (s) => (s ?? "").split(",")[0].trim().replace(/['"]/g, "");
    record("real-font-stack-both",
      refMeas.fontAttr === config.font && realMeas.fontAttr === config.font &&
      fontToken(refMeas.fontFamily) !== "" && fontToken(refMeas.fontFamily) === fontToken(realMeas.fontFamily),
      `chosen=${config.font} ref data-font=${refMeas.fontAttr} real data-font=${realMeas.fontAttr} ref stack=${refMeas.fontFamily} real stack=${realMeas.fontFamily} (attr==chosen AND first stack token equal)`);

    // ---- settle + screenshots (gate runs around EACH shot internally) --
    await gate("legacy", refPage, "pre-settle");
    await gate("rewrite", realPage, "pre-settle");
    const refShot = await settleScreenshot(refPage);
    const realShot = await settleScreenshot(realPage);
    // Buffers are HELD in memory: success artifacts (pair PNGs, side-by-side,
    // diff, manifest, metrics, paths) are written ONLY after the FINAL
    // health gates below pass — a health error after K/W must never leave
    // success artifacts. Nothing is ever deleted; diagnostic-* files are
    // preserved on every failure path.

    // ---- K: field/geometry proofs WHILE BOTH PAGES ARE OPEN ------------
    proofs = await proveRealPair({
      id: caseId,
      legacyPage: refPage,
      rewritePage: realPage,
      legacyPng: refShot.buffer,
      rewritePng: realShot.buffer,
      fixture, config, selectedId: selectedId ?? null,
      zoomPct: zoomPct ?? null,
    });
    const proofsOk = !!proofs && proofs.ok === true &&
      Array.isArray(proofs.assertions) && proofs.assertions.length > 0 &&
      proofs.assertions.every((a) => a.ok);
    // ALL proof assertion details are ALWAYS recorded (never hidden behind
    // the first failure); a separate proofs-complete record carries the
    // aggregate verdict.
    if (Array.isArray(proofs?.assertions)) {
      for (const a of proofs.assertions) {
        record(`proof/${a.name}`, a.ok, a.detail);
      }
    }
    record(`real-${caseId}-proofs-complete`, proofsOk,
      proofsOk ? "K proveRealPair ok===true with all assertions passing"
        : `K proveRealPair incomplete or failed (ok=${proofs?.ok ?? "absent"}, assertions=${proofs?.assertions?.length ?? 0}) — never a pass`);

    // ---- NEGATIVE CONTROLS (SELECTED ONLY): 3 INDEPENDENT false-green
    // controls, each on a FRESH structuredClone of fixture.expected, calling
    // proveRealPair with id EXACTLY caseId ('selected' — K rejects unknown
    // case ids) on the SAME unmodified pages + buffers. Facts mutated per
    // K's REAL shape: expected.perNode[selectedId].title.cardTitle (title),
    // .state (status — 'failed'), .born (time). EXACT failed-name
    // requirements; a throw is NEVER a green.
    if (caseId === "selected" && selectedId) {
      for (const kind of ["title", "state", "born"]) {
        let neg = null;
        let negThrew = null;
        try {
          const clone = structuredClone(fixture.expected ?? {});
          const np = clone.perNode?.[selectedId];
          if (!np) throw new Error(`fixture.expected.perNode[${selectedId}] absent — control cannot run`);
          if (kind === "title") np.title.cardTitle = "WRONG";
          if (kind === "state") np.state = "failed";
          if (kind === "born") np.born += 86400 * 30;
          neg = await proveRealPair({
            id: caseId,
            legacyPage: refPage,
            rewritePage: realPage,
            legacyPng: refShot.buffer,
            rewritePng: realShot.buffer,
            fixture: { ...fixture, expected: clone },
            config, selectedId, zoomPct: null,
          });
        } catch (err) { negThrew = String(err?.message ?? err); }
        const failedNames = Array.isArray(neg?.assertions)
          ? neg.assertions.filter((a) => !a.ok).map((a) => String(a.name)) : [];
        let ok = false;
        let detail = "";
        if (negThrew) {
          detail = `THREW — a throw is NOT an accepted rejection: ${negThrew.slice(0, 160)}`;
        } else if (kind === "born") {
          ok = !!neg && neg.ok === false && failedNames.includes("first-reported-born-exact");
          detail = `ok=${neg?.ok} failedNames=[${failedNames.join(", ")}] (require ok===false + first-reported-born-exact)`;
        } else {
          ok = !!neg && neg.ok !== true &&
            failedNames.includes("gl-selected-line-facts") &&
            failedNames.includes("inspector-selected-facts");
          detail = `ok=${neg?.ok} failedNames=[${failedNames.join(", ")}] (require BOTH gl-selected-line-facts AND inspector-selected-facts)`;
        }
        record(`real-selected-negative-control-${kind}`, ok, detail);
      }
    }

    // ---- W: wheel check after the UNTOUCHED default pair is measured ---
    if (caseId === "default") {
      wheel = await checkRealWheel({ page: realPage, outDir: dir });
      record("real-wheel-ok", !!wheel && wheel.ok === true,
        `checkRealWheel result: ${JSON.stringify(wheel ?? null)}`.slice(0, 400));
      await gate("rewrite", realPage, "post-wheel"); // health RE-CHECKED after wheel
    }

    // ---- dynamic WS proof: bounded state log + SAFE real frame counts ---
    const refLog = await readHealthLog(refPage);
    const realLog = await readHealthLog(realPage);
    record("real-ws-dynamic-proof",
      Array.isArray(refLog) && Array.isArray(realLog) && refLog.length > 0 && realLog.length > 0 &&
      wsCounter.received > 0 && wsCounter.errors === 0,
      `bounded connection samples: legacy=${refLog?.length ?? 0} rewrite=${realLog?.length ?? 0}; real WS frames received=${wsCounter.received} closed=${wsCounter.closed} errors=${wsCounter.errors} (counts only, never data)`);

    await gate("legacy", refPage, "post-settle");
    await gate("rewrite", realPage, "post-settle");
    record("real-no-page-errors",
      diagnostics.legacy.every((d) => d.kind !== "pageerror") &&
      diagnostics.rewrite.every((d) => d.kind !== "pageerror"),
      `pageerrors: legacy=${diagnostics.legacy.filter((d) => d.kind === "pageerror").length} rewrite=${diagnostics.rewrite.filter((d) => d.kind === "pageerror").length}`);
    record("real-bounded-requests",
      refSide.blocked.length === 0 && realSide.blocked.length === 0,
      `blocked external requests: legacy=${refSide.blocked.length} rewrite=${realSide.blocked.length}`);

    // ---- FINAL page observations (static after settle — measured
    //      DIRECTLY, no huge waits; rendered rows are NEVER the count).
    // (producerInventory/producerIds computed at the top of runCase.)
    // Matched producer-node inventory: direct measurement of the STATIC
    // post-settle SVG. If not all producer nodes are mounted, the record
    // carries the comparison against the Python snapshot output (reference
    // contract) + SQL assertion reference F — NEVER an estimate.
    const mountedIds = new Set(await refPage.evaluate(() =>
      [...document.querySelectorAll("#forest [data-node]")].map((el) => el.getAttribute("data-node"))));
    const inventoryMeasured = producerIds.length > 0
      ? producerIds.filter((id) => mountedIds.has(id)).length : null;
    record("real-producer-inventory-matched",
      producerIds.length > 0 && inventoryMeasured === producerIds.length,
      inventoryMeasured === producerIds.length && producerIds.length > 0
        ? `all ${producerIds.length} producer nodes measured present on the LEGACY surface (direct post-settle measurement)`
        : `direct measurement found ${inventoryMeasured ?? "n/a"} of ${producerIds.length} — compare against the Python snapshot output (reference contract) + SQL assertion reference F (run-owned PgStore); rendered rows are NOT the count; NO estimate`);
    // BOTH totals come from #filter-summary ('63 of 63 runs' legacy,
    // '70 runs' rewrite) via /(\d+)\s+runs?/ — .summary is a selection
    // sentence, NOT a total. Stock = rewrite - legacy EXACTLY 7 (the
    // rendered [data-m2-id] count is NEVER the total).
    const legacyBadgeTotal = await refPage.evaluate(() => {
      const m = (document.querySelector("#filter-summary")?.textContent ?? "").match(/(\d+)\s+runs?/);
      return m ? Number(m[1]) : null;
    });
    const rewriteBadgeTotal = await realPage.evaluate(() => {
      const m = (document.querySelector("#filter-summary")?.textContent ?? "").match(/(\d+)\s+runs?/);
      return m ? Number(m[1]) : null;
    });
    const stockRows = (Number.isFinite(legacyBadgeTotal) && Number.isFinite(rewriteBadgeTotal))
      ? rewriteBadgeTotal - legacyBadgeTotal : null;
    record("real-total-badges-exact",
      legacyBadgeTotal === producerIds.length &&
      rewriteBadgeTotal === legacyBadgeTotal + 7 &&
      stockRows === 7,
      `LEGACY #filter-summary=${legacyBadgeTotal} (producer=${producerIds.length}) REWRITE #filter-summary=${rewriteBadgeTotal} stock=rewrite-legacy=${stockRows} (exact ${producerIds.length}/${legacyBadgeTotal === producerIds.length ? legacyBadgeTotal + 7 : "?"}; .summary is a selection sentence, NOT a total)`);
    // Viewport size / locale timezone / DPR verification on BOTH surfaces.
    const envFacts = await (async (page) => page.evaluate((tz) => ({
      innerWidth: window.innerWidth,
      innerHeight: window.innerHeight,
      timezone: Intl.DateTimeFormat().resolvedOptions().timeZone,
      dpr: window.devicePixelRatio,
    }), config.timezoneId))(refPage);
    const realEnvFacts = await (async (page) => page.evaluate((tz) => ({
      innerWidth: window.innerWidth,
      innerHeight: window.innerHeight,
      timezone: Intl.DateTimeFormat().resolvedOptions().timeZone,
      dpr: window.devicePixelRatio,
    }), config.timezoneId))(realPage);
    record("real-viewport-locale-timezone-both",
      envFacts.innerWidth === config.viewport.width && envFacts.innerHeight === config.viewport.height &&
      realEnvFacts.innerWidth === config.viewport.width && realEnvFacts.innerHeight === config.viewport.height &&
      envFacts.timezone === config.timezoneId && realEnvFacts.timezone === config.timezoneId &&
      envFacts.dpr === config.deviceScaleFactor && realEnvFacts.dpr === config.deviceScaleFactor,
      `LEGACY ${envFacts.innerWidth}x${envFacts.innerHeight} ${envFacts.timezone} dpr=${envFacts.dpr} · REWRITE ${realEnvFacts.innerWidth}x${realEnvFacts.innerHeight} ${realEnvFacts.timezone} dpr=${realEnvFacts.dpr} · expected ${config.viewport.width}x${config.viewport.height} ${config.timezoneId} dpr=${config.deviceScaleFactor}`);

    // ---- FINAL health gates: AFTER ALL page observations ----------------
    await gate("legacy", refPage, "final");
    await gate("rewrite", realPage, "final");

    // ---- success artifacts: written ONLY after the final health gates ---
    fs.writeFileSync(path.join(dir, "reference-real.png"), refShot.buffer);
    fs.writeFileSync(path.join(dir, "rewrite-real.png"), realShot.buffer);

    const envShort = `${config.viewport.width}x${config.viewport.height} DPR${config.deviceScaleFactor} ${config.timezoneId} ${config.theme} ${config.font}`;
    await renderSideBySide(refShot.buffer, realShot.buffer, {
      title: `DarkForest M6 REAL · ${caseId} · ${producerIds.length || "?"} shared producer runs · rewrite adds ${stockRows ?? 7} stock + ${actor} claim · ${envShort} ${zoomPct ?? 100}%`,
      left: `LEGACY · ${envShort} · settle ${refShot.settleMs}ms`,
      right: `REWRITE · ${envShort} · settle ${realShot.settleMs}ms`,
    }, path.join(dir, "side-by-side.png"), config.viewport.width);
    const diff = diffImages(refShot.buffer, realShot.buffer); // RAW buffers
    fs.writeFileSync(path.join(dir, "diff.png"), diff.diffPng);
    const diffMetrics = {
      pixelsCompared: diff.pixelsCompared,
      diffPixels: diff.diffPixels,
      diffRatio: diff.diffRatio,
      meanChannelDiff: diff.meanChannelDiff,
      maxChannelDiff: diff.maxChannelDiff,
      threshold: diff.threshold,
      width: diff.width,
      height: diff.height,
    };

    // ---- evidence: manifest + metrics + paths ---------------------------
    const gateSha = sha256(fs.readFileSync(new URL("./connection-gate.mjs", import.meta.url)));
    fs.writeFileSync(path.join(dir, "manifest.json"), JSON.stringify({
      driver: "real-pairs.mjs REAL-2",
      caseId,
      serverOrigin: server.origin,
      referenceOrigin: ctx.referenceOrigin,
      actor,
      conversationId: fixture.conversationId ?? null,
      frozenNowSeconds: fixture.frozenNowSeconds,
      fixtureSha: sha256(Buffer.from(JSON.stringify(fixture.events ?? []))),
      bundleProvenance: ctx.provenance ?? null, // served-body SHA == local dist SHA
      connectionGateSha: gateSha,
      blockedRequests: { legacy: refSide.blocked.length, rewrite: realSide.blocked.length },
      wsFrames: wsCounter,
      settleMs: { legacy: refShot.settleMs, rewrite: realShot.settleMs },
    }, null, 2));
    fs.writeFileSync(path.join(dir, "metrics.json"), JSON.stringify({
      caseId, assertions, phases,
      observations: {
        refMeas, realMeas,
        refLandmarks: await legacyLandmarks(refPage),
        wsLog: { legacy: refLog, rewrite: realLog },
        proofs: proofs ?? null,
        wheel: caseId === "default" ? wheel : undefined,
        diffMetrics,
        producerInventory: { count: producerIds.length, measured: inventoryMeasured },
        badgeTotals: { legacy: legacyBadgeTotal, rewrite: rewriteBadgeTotal },
        stockRows,
        envFacts: { legacy: envFacts, rewrite: realEnvFacts },
      },
    }, null, 2));
    fs.writeFileSync(path.join(dir, "paths.json"), JSON.stringify({
      dir,
      referenceReal: path.join(dir, "reference-real.png"),
      rewriteReal: path.join(dir, "rewrite-real.png"),
      sideBySide: path.join(dir, "side-by-side.png"),
      diff: path.join(dir, "diff.png"),
    }, null, 2));

    const ok = assertions.every((a) => a.ok);
    if (!ok) {
      // Assertion failures ALSO preserve failure.json (with diagnostics
      // taken BEFORE the pages close below in the caller's finally path).
      try {
        fs.writeFileSync(path.join(dir, "failure.json"), JSON.stringify({
          caseId,
          reason: "assertion failures",
          failed: assertions.filter((a) => !a.ok).map((a) => a.name),
          health: null,
          phases,
        }, null, 2));
      } catch { /* bounded */ }
      for (const [side, page] of [["legacy", refPage], ["rewrite", realPage]]) {
        if (!page) continue;
        try { fs.writeFileSync(path.join(dir, `diagnostic-${side}.png`), await page.screenshot()); } catch { /* bounded */ }
      }
    }
    return { id: caseId, ok, dir, assertions, phases, proofs, diffMetrics, producerInventoryCount: producerIds.length, inventoryMeasured, stockRows, badgeTotals: { legacy: legacyBadgeTotal, rewrite: rewriteBadgeTotal }, envFacts: { legacy: envFacts, rewrite: realEnvFacts }, wheel: caseId === "default" ? wheel : undefined };
  } catch (err) {
    const failure = {
      caseId,
      reason: String(err?.message ?? err),
      health: err?.health ?? null,
      phases,
    };
    try { fs.writeFileSync(path.join(dir, "failure.json"), JSON.stringify(failure, null, 2)); } catch { /* bounded */ }
    for (const [side, page] of [["legacy", refPage], ["rewrite", realPage]]) {
      if (!page) continue;
      try { fs.writeFileSync(path.join(dir, `diagnostic-${side}.png`), await page.screenshot()); } catch { /* bounded */ }
    }
    return { id: caseId, ok: false, dir, assertions, phases, error: String(err?.message ?? err), proofs, wheel };
  } finally {
    await refContext?.close().catch(() => {});
    await realContext?.close().catch(() => {});
  }
}

/** Exported driver entry — F calls exactly this. */
export async function runRealPairs({ server, browser, actor, fixture, outDir }) {
  if (!server?.origin || !browser || !actor || !fixture || !outDir) {
    throw new Error("real-pairs: runRealPairs requires { server, browser, actor, fixture, outDir }");
  }
  if (!Number.isFinite(fixture.frozenNowSeconds)) {
    throw new Error("real-pairs: fixture.frozenNowSeconds must be a finite number");
  }
  const root = validateOutDir(outDir);
  requireLoopbackOrigin(server.origin, "server.origin");
  const gateSha = sha256(fs.readFileSync(new URL("./connection-gate.mjs", import.meta.url)));

  // Bundle provenance FIRST — BEFORE starting P's reference backend — so a
  // provenance failure can never leave the reference running (nothing to
  // close yet; the fetch itself refuses redirects and never transmits the
  // session to any other origin).
  const provenanceCookie = await loginCookie(server, actor);
  const provenance = await bundleProvenance(server, provenanceCookie);
  if (!provenance.equal) {
    throw new Error(`real-pairs: bundle provenance mismatch — served dist/main.js SHA ${provenance.servedSha ?? "(missing)"} != local dist SHA ${provenance.localSha} (HTTP ${provenance.status ?? "fetch-failed"})`);
  }

  // P's REAL reference backend — started into its OWN fresh private case
  // dir (closed in finally; /legacy/ mandatory).
  const reference = await startRealReference({ fixture, outDir: freshCaseDir(root, "reference") });
  if (!reference?.origin) throw new Error("real-pairs: startRealReference returned no origin");
  requireLoopbackOrigin(reference.origin, "reference.origin");

  const config = { ...DESKTOP };
  const selectedId = fixture.selectedId ?? null;
  const casePlan = [
    { id: "default", config: DESKTOP, selectedId: null, zoomPct: null },
    { id: "selected", config: DESKTOP, selectedId, zoomPct: null },
    { id: "history", config: DESKTOP, selectedId, zoomPct: null },
    { id: "mobile-selected", config: MOBILE, selectedId, zoomPct: null },
    { id: "zoom-40", config: DESKTOP, selectedId, zoomPct: 40 },
    { id: "zoom-55", config: DESKTOP, selectedId, zoomPct: 55 },
    { id: "zoom-70", config: DESKTOP, selectedId, zoomPct: 70 },
    { id: "zoom-85", config: DESKTOP, selectedId, zoomPct: 85 },
    { id: "zoom-115", config: DESKTOP, selectedId, zoomPct: 115 },
    { id: "zoom-130", config: DESKTOP, selectedId, zoomPct: 130 },
  ];

  const cases = [];
  let wheel = null;
  const started = Date.now();
  let aborted = false; // first-fatal guard: never repeat the same setup defect
  try {
    for (const plan of casePlan) {
      if (aborted) {
        // Unfinished cases are recorded MISSING — NEVER a pass — instead of
        // re-waiting 20s x N on the same setup defect.
        cases.push({
          id: plan.id, ok: false, status: "missing", dir: null, assertions: [],
          error: "aborted: a prior case failed (setup-defect guard); never counted as a pass",
        });
        continue;
      }
      // Serialized: one case at a time; never abandoned on error.
      const result = await runCase(
        { server, browser, actor, fixture, outDir: root, referenceOrigin: reference.origin, provenance },
        plan.id, plan.config, plan.selectedId, plan.zoomPct);
      if (plan.id === "default") wheel = result.wheel ?? null;
      cases.push(result);
      // Abort/missing ONLY after a THROWN exception (setup/connection
      // failure). Pure assertion failures (proofs/wheel) keep running the
      // remaining planned pairs for feedback — without marking success.
      if (!result.ok && result.error) aborted = true;
    }
  } finally {
    await reference.close().catch(() => {});
  }

  // ---- H's REAL-time check: invoked ONCE, only after ALL ten real pairs
  // passed. Its own evidence lives in a fresh private 'time' dir (never
  // lost on failure). Before ten complete, time is marked INCOMPLETE —
  // never a success.
  const tenComplete = cases.length === casePlan.length && cases.every((c) => c.ok);
  let time;
  if (tenComplete) {
    try {
      time = await checkRealTime({ browser, server, actor, fixture, outDir: freshCaseDir(root, "time") });
    } catch (err) {
      // Failure evidence is preserved by checkRealTime's own dir; the
      // driver only records the bounded error — nothing is deleted.
      time = { ok: false, assertions: [], error: String(err?.message ?? err) };
    }
  } else {
    time = { ok: false, assertions: [], error: "incomplete: not all ten real pairs passed — time check NOT run (never a success)" };
  }
  const timeOk = !!time && time.ok === true && Array.isArray(time.assertions) &&
    time.assertions.length > 0 && time.assertions.every((a) => a.ok);

  const ok = cases.every((c) => c.ok) && !!wheel && wheel.ok === true && timeOk;
  const summary = {
    driver: "real-pairs.mjs REAL-2",
    ok,
    serverOrigin: server.origin,
    actor,
    conversationId: fixture.conversationId ?? null,
    frozenNowSeconds: fixture.frozenNowSeconds,
    bundleProvenance: provenance, // served-body SHA == local dist SHA (throw-checked)
    connectionGateSha: gateSha,
    durationMs: Date.now() - started,
    cases: cases.map((c) => ({ id: c.id, ok: c.ok, status: c.status ?? (c.ok ? "completed" : "failed"), dir: c.dir, assertionCount: c.assertions.length, error: c.error ?? null, diffMetrics: c.diffMetrics ?? null, producerInventoryCount: c.producerInventoryCount ?? null, inventoryMeasured: c.inventoryMeasured ?? null, stockRows: c.stockRows ?? null, badgeTotals: c.badgeTotals ?? null })),
    wheel,
    time: { invoked: tenComplete, ok: timeOk, assertions: time.assertions ?? [], error: time.error ?? null },
    proofsComplete: cases.every((c) => !!c.proofs && c.proofs.ok === true &&
      Array.isArray(c.proofs.assertions) && c.proofs.assertions.length > 0),
  };
  fs.writeFileSync(path.join(root, "summary.json"), JSON.stringify(summary, null, 2));
  return { ...summary, summaryPath: path.join(root, "summary.json"), cases, wheel, time };
}