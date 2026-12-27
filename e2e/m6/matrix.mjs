#!/usr/bin/env node
/**
 * A7 — expanded PAIRED MATRIX harness for the M6 synthetic fixture.
 *
 * Runs the ORIGINAL dashboard frontend and the compiled rewrite frontend
 * side by side (real rendering, real interactions, loopback-only synthetic
 * fake server) across interaction scenarios, and writes a self-contained
 * evidence dir per case under ONE NEW root:
 *
 *   default        fresh pair, NO click at all
 *   selected       paired selection via the REAL controls (card click /
 *                  GL hit click through __dfHits)
 *   history        select, then jump to History on BOTH sides; row counts
 *                  measured against the fixture history rows
 *   fold           REAL fold of the selected canvas; descendant-count
 *                  reduction measured on BOTH sides
 *   filters        REAL Filters toggle/dialog opened on BOTH sides
 *   search         REAL search text ("oak-atlas"); narrowed matches verified
 *                  on BOTH sides (rewrite side gated on fake-server search
 *                  support — J-owned; skipped-unsupported otherwise)
 *   settings       gear opens the settings dialog on BOTH sides
 *   plant          plant controls OPENED ONLY (no submit); gated on
 *                  fake-server choices support (J-owned)
 *   mobile-graph   390x844 coarse-touch graph FIRST, unselected
 *   mobile-selected  separate true tap-selection interaction at mobile size
 *   zoom <pct>     SAME real +/- button clicks on both sides; wait for the
 *                  actual matched zoom readout (legacy discrete levels,
 *                  rewrite camera scale rounded; achieved values recorded)
 *   gallery        70% zoom + history across the six THEME gallery
 *
 * Rules honored:
 *  - SERIALIZED (one browser at a time, cases run one after another),
 *    bounded per case; standalone unique dir per case; summary.json is
 *    ALWAYS written at the end (completed including failures); failures are
 *    NEVER aggregated as passes (skipped-unsupported is its own status).
 *  - No override of rendered content: only persistence-input seeding
 *    (theme/font localStorage + UiState v5), real clicks/taps/typing.
 *  - Loopback-only: the fake server Host guard + per-context route abort.
 *  - Failure artifact per case: diagnostic-<side>.png + failure.json.
 *  - Baseline metrics keys are UNCHANGED from compare.mjs (K reads metrics
 *    + raw PNGs); scenario extras ride in separate keys.
 *
 * Exports for the coordinator: freezeClock, openContext, settleScreenshot,
 * waitForStableHit (all re-exported from capture.mjs).
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { execFileSync } from "node:child_process";
import { buildFixture, assertFixtureShape, toM2Records, toLegacySnapshot, defaultSelectedNode, historyFor } from "./fixture.mjs";
import { startFakeServer, FAULT_MODES } from "./fake-server.mjs";
import { watchHealth, requireHealthy } from "./connection-gate.mjs";
import { renderSideBySide, createFreshEvidenceDir } from "./compare.mjs";
import {
  THEMES, freezeClock, openContext, settleScreenshot, waitForStableHit,
  measureEnvironment, attachDiagnostics,
} from "./capture.mjs";
import {
  decodePngRaw, diffImages, census, sha256,
} from "./pngcodec.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(HERE, "../..");
const VERIFICATION_ROOT = path.join(REPO_ROOT, "target/verification");
const MOBILE_VIEWPORT = { width: 390, height: 844 };
const SEARCH_TEXT = "oak-atlas";
const CASE_TIMEOUT_MS = 240_000;
const ZOOM_LEVELS = [0.4, 0.55, 0.7, 0.85, 1, 1.15, 1.3, 1.45, 1.6, 1.75, 1.9, 2]; // legacy forest.js
// A13: scenarios that actually CLICK/SELECT. Every other scenario (default,
// zoom, filters, settings, search, mobile-graph, …) runs with selectedId
// null — the measured truth (no explicit selection) is asserted, not assumed.
const NEEDS_SELECT = new Set(["selected", "history", "fold", "gallery", "mobile-selected"]);

// ---------------------------------------------------------------- CLI

function parseArgs(argv) {
  const args = { scenario: "all", seed: 20261224, root: null, zoom: "70,85,100,115", font: "monospace", dpr: 1, fault: null };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const next = () => {
      const v = argv[++i];
      if (v === undefined) throw new Error(`missing value for ${a}`);
      return v;
    };
    if (a === "--scenario") args.scenario = next();
    else if (a === "--seed") args.seed = Number(next());
    else if (a === "--root") args.root = next();
    else if (a === "--zoom") args.zoom = next();
    else if (a === "--font") args.font = next();
    else if (a === "--dpr") args.dpr = Number(next());
    else if (a === "--fault") args.fault = next();
    else throw new Error(`unknown argument: ${a}`);
  }
  if (!Number.isInteger(args.seed) || args.seed < 0) throw new Error("--seed must be a non-negative integer");
  if (![1, 2].includes(args.dpr)) throw new Error("--dpr must be 1 or 2");
  if (args.fault !== null && !FAULT_MODES.includes(args.fault)) {
    throw new Error(`--fault must be one of ${FAULT_MODES.join(", ")} (bounded dedicated negatives)`);
  }
  if (!["proportional", "monospace"].includes(args.font)) throw new Error("--font vocabulary");
  args.zoomPcts = args.zoom.split(",").map((s) => {
    const n = Number(s);
    if (!Number.isFinite(n) || n <= 0) throw new Error(`--zoom entries must be positive percentages: ${s}`);
    return n;
  });
  return args;
}

function utcStamp(date = new Date()) {
  return date.toISOString().replace(/\.\d{3}Z$/, "Z").replace(/[-:]/g, "");
}
function gitCommit() {
  if (process.env.DF_NO_GIT === "1") return null;
  try {
    return execFileSync("git", ["rev-parse", "HEAD"], { cwd: REPO_ROOT, encoding: "utf8" }).trim();
  } catch { return null; }
}
function fileSha(rel) {
  try { return sha256(fs.readFileSync(path.join(REPO_ROOT, rel))); } catch { return null; }
}

// ---------------------------------------------------------------- cases

function caseList(args) {
  const want = args.scenario === "all" ? null : args.scenario.split(",").map((s) => s.trim()).filter(Boolean);
  const has = (name) => !want || want.includes(name);
  const cases = [];
  if (has("default")) cases.push({ id: "default", scenario: "default" });
  if (has("selected")) cases.push({ id: "selected", scenario: "selected" });
  if (has("history")) cases.push({ id: "history", scenario: "history" });
  if (has("fold")) cases.push({ id: "fold", scenario: "fold" });
  if (has("filters")) cases.push({ id: "filters", scenario: "filters" });
  if (has("search")) cases.push({ id: "search", scenario: "search" });
  if (has("settings")) cases.push({ id: "settings", scenario: "settings" });
  if (has("plant")) cases.push({ id: "plant", scenario: "plant" });
  if (has("mobile-graph")) cases.push({ id: "mobile-graph", scenario: "mobile-graph" });
  if (has("mobile-selected")) cases.push({ id: "mobile-selected", scenario: "mobile-selected" });
  if (has("zoom")) for (const pct of args.zoomPcts) cases.push({ id: `zoom-${pct}`, scenario: "zoom", zoomPct: pct });
  if (has("gallery")) for (const theme of THEMES) cases.push({ id: `gallery-${theme}`, scenario: "gallery", theme });
  return cases;
}

// ---------------------------------------------------------------- fixture math

function descendantsOf(fixture, id) {
  const children = new Map();
  for (const n of fixture.nodes) {
    if (n.parent) {
      if (!children.has(n.parent)) children.set(n.parent, []);
      children.get(n.parent).push(n.id);
    }
  }
  const out = new Set();
  const stack = [...(children.get(id) ?? [])];
  while (stack.length) {
    const c = stack.pop();
    if (out.has(c)) continue;
    out.add(c);
    stack.push(...(children.get(c) ?? []));
  }
  return out;
}

// ---------------------------------------------------------------- page helpers

async function clickFirstVisible(page, selectors) {
  for (const sel of selectors) {
    const loc = page.locator(sel).first();
    try {
      if (await loc.isVisible({ timeout: 500 })) { await loc.click(); return sel; }
    } catch { /* try next */ }
  }
  return null;
}

async function dialogOpen(page) {
  return page.evaluate(() => {
    const open = [...document.querySelectorAll("dialog")].some((d) => d.open);
    const aria = [...document.querySelectorAll('[role="dialog"], [data-dialog]')]
      .some((d) => !d.hidden && d.getBoundingClientRect().height > 0);
    return open || aria;
  });
}

async function visibleCountLegacy(page) {
  return page.locator("#forest [data-node]").count();
}
async function visibleCountRewrite(page) {
  return page.locator("[data-m2-id]").count();
}

/** Full RENDERED row total (NOT the visible band count): #filter-summary
 *  leads with "$shown runs" (ForestApp.filterSummaryNow over renderRowsCache,
 *  M4Controls.scala summaryControl identity). */
async function rewriteRenderedTotal(page) {
  return page.evaluate(() => {
    const m = /^(\d+)\s+runs/.exec(document.querySelector("#filter-summary")?.textContent ?? "");
    return m ? Number(m[1]) : null;
  });
}

/** True if the first element matching `selector` is laid out INSIDE the
 *  viewport (post-click "rows in view" check — no fake success). */
async function firstRowInViewport(page, selector) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return false;
    const r = el.getBoundingClientRect();
    return r.height > 0 && r.top >= -1 && r.bottom <= window.innerHeight + 1;
  }, selector);
}

async function zoomReadout(page) {
  return page.evaluate(() => document.querySelector("#zoom-level")?.textContent?.trim() ?? null);
}

// ---------------------------------------------------------------- legacy side

async function runLegacySide({ server, fixture, config, caseDef, selectedId, features, serverStats }) {
  const blocked = [];
  const diagnostics = [];
  const obs = {};
  const assertions = [];
  const record = (name, ok, detail) => assertions.push({ name, ok: !!ok, detail });
  // A16: measured + latched connection gate per phase (fail-closed).
  const gate = async (phase) => {
    const res = await requireHealthy(page, "legacy", phase, { soft: true });
    record(`health-legacy-${phase}`, res.ok, JSON.stringify(res));
    if (!res.ok) {
      const err = new Error(`connection gate legacy/${phase}`);
      err.health = res;
      throw err;
    }
  };
  let page = null;
  let buffer = null;
  let phase = "pre-open";
  // A17 fix: context is HOISTED so the SINGLE try/catch/finally below keeps
  // the page ALIVE inside catch (diagnostic screenshot + exact err.health
  // facts captured BEFORE close); the bare block preserves the former
  // nesting indentation. finally closes only after catch has run.
  let context = null;
  try {
    context = await openContext(config, server, { seedUiState: false, blocked });
    {
      page = await context.newPage();
      attachDiagnostics(page, diagnostics);
      await freezeClock(page, fixture);
      await watchHealth(page, "legacy");
      phase = "goto";
      await page.goto(`${server.origin}/legacy/`, { waitUntil: "domcontentloaded" });
      phase = "readiness";
      await page.waitForSelector("#forest [data-node]", { timeout: 15000 });
      await page.waitForFunction(
        () => document.querySelector("#connection")?.textContent?.trim() === "Live",
        null, { timeout: 10000 });
      await gate("readiness");
      const before = await visibleCountLegacy(page);
      obs.cardsBefore = before;

      const sc = caseDef.scenario;
      if (sc === "mobile-selected") {
        // A10: the LEGACY side must also perform a true selection at mobile
        // size — a real coarse-pointer TAP on the card (matching the rewrite
        // side's tap), never a script-forced click.
        phase = "select";
        const box = await page.locator(`#forest [data-node="${CSS_ESC(selectedId)}"]`).boundingBox();
        if (!box) throw new Error("legacy card has no bounding box for tap selection");
        await page.touchscreen.tap(box.x + box.width / 2, box.y + box.height / 2);
        await page.waitForSelector(`#details[data-node="${CSS_ESC(selectedId)}"]`, { timeout: 10000 });
        record("legacy-selected-matches-tap", true,
          `tap at card center selected ${selectedId}`);
      } else if (sc === "selected" || sc === "history" || sc === "fold" || sc === "gallery") {
        phase = "select";
        await page.click(`#forest [data-node="${CSS_ESC(selectedId)}"]`);
        await page.waitForSelector(`#details[data-node="${CSS_ESC(selectedId)}"]`, { timeout: 10000 });
        record("legacy-selected-matches", true, `details=${selectedId}`);
      }
      if (sc === "history" || sc === "gallery") {
        phase = "history-jump";
        await page.waitForFunction(
          () => /event[s]? · Newest first/.test(document.querySelector("#details")?.textContent ?? ""),
          null, { timeout: 10000 });
        // A12: the REAL control is #jump-history (index.html:157, OUTSIDE
        // #details) — require it VISIBLE, click it, then require the event
        // rows INSIDE the viewport. No fallback, no fake success.
        const ctrl = page.locator("#jump-history");
        const ctrlVisible = await ctrl.isVisible({ timeout: 5000 }).catch(() => false);
        obs.historyJumpSelector = ctrlVisible ? "#jump-history" : null;
        record("legacy-history-jump-control-visible", ctrlVisible, "#jump-history");
        if (ctrlVisible) await ctrl.click();
        const rowsInView = await page.waitForFunction(
          () => {
            const rows = [...document.querySelectorAll("[data-history-key]")];
            if (!rows.length) return false;
            const r = rows[0].getBoundingClientRect();
            return r.height > 0 && r.top >= -1 && r.bottom <= window.innerHeight + 1;
          }, null, { timeout: 8000 },
        ).then(() => true).catch(() => false);
        record("legacy-history-rows-in-view", rowsInView, "first [data-history-key] row inside viewport");
        const rows = await page.locator("[data-history-key]").count();
        // The ORIGINAL history feed filters `usage` rows out (history.js:33
        // `row[1] !== "usage"`), so the legacy expectation is the fixture
        // history MINUS usage kinds — NOT the raw M2 row count (18 vs 22).
        const expected = historyFor(fixture, selectedId).filter((r) => r[1] !== "usage").length;
        obs.historyRows = rows;
        record("legacy-history-rows-match-fixture", rows === expected,
          `rows=${rows} expected=${expected} (fixture history minus usage kinds per history.js)`);
      }
      if (sc === "fold") {
        phase = "fold";
        const descIds = [...descendantsOf(fixture, selectedId)];
        const desc = descIds.length;
        // A22: PRE-fold real visible root box (after selection settled).
        const rootBoxBefore = await page.evaluate((id) => {
          const el = document.querySelector(`#forest [data-node="${id}"]`);
          if (!el) return null;
          const r = el.getBoundingClientRect();
          return { x: r.x, y: r.y, cx: r.x + r.width / 2, cy: r.y + r.height / 2 };
        }, selectedId);
        await page.click(`[data-fold="${CSS_ESC(selectedId)}"]`);
        await page.waitForFunction(
          (n) => document.querySelectorAll("#forest [data-node]").length === n,
          before - desc, { timeout: 10000 });
        // Settle the fold animation before measuring.
        await page.waitForTimeout(400);
        const after = await visibleCountLegacy(page);
        const descendantsAbsent = await page.evaluate((ids) =>
          ids.every((id) => !document.querySelector(`#forest [data-node="${id}"]`)), descIds);
        const rootRetained = await page.evaluate((id) =>
          !!document.querySelector(`#forest [data-node="${id}"]`), selectedId);
        obs.fold = { before, after, descendants: desc, reduction: before - after,
          descendantsAbsent, rootRetained };
        record("legacy-fold-descendant-reduction", before - after === desc,
          `before=${before} after=${after} descendants=${desc}`);
        record("legacy-fold-descendants-absent", descendantsAbsent,
          "every descendant [data-node] gone after fold");
        record("legacy-fold-root-retained", rootRetained,
          `fold root ${selectedId} still rendered`);
        // A22: POST-fold settled root box; center displacement <= 2 CSS px.
        const rootBoxAfter = await page.evaluate((id) => {
          const el = document.querySelector(`#forest [data-node="${id}"]`);
          if (!el) return null;
          const r = el.getBoundingClientRect();
          return { x: r.x, y: r.y, cx: r.x + r.width / 2, cy: r.y + r.height / 2 };
        }, selectedId);
        const rootDisp = rootBoxBefore && rootBoxAfter ? {
          dx: Math.round((rootBoxAfter.cx - rootBoxBefore.cx) * 100) / 100,
          dy: Math.round((rootBoxAfter.cy - rootBoxBefore.cy) * 100) / 100,
        } : null;
        obs.fold = { ...obs.fold, rootBefore: rootBoxBefore, rootAfter: rootBoxAfter, rootDisplacement: rootDisp };
        record("legacy-fold-root-stationary",
          !!rootDisp && Math.abs(rootDisp.dx) <= 2 && Math.abs(rootDisp.dy) <= 2,
          `root center displacement ${JSON.stringify(rootDisp)} px (<=2 required; no weakening)`);
      }
      if (sc === "filters") {
        phase = "filters";
        const sel = await clickFirstVisible(page, ["#filters", "[data-action='filters']"]);
        // A21: real legacy selector wait (the Node dialogOpen helper must
        // NEVER be serialized into the page); no catch — fail-closed.
        await page.locator("#filter-dialog[open]").waitFor({ state: "visible", timeout: 5000 });
        obs.filters = { selector: sel, dialog: await dialogOpen(page) };
        record("legacy-filters-opened", !!sel && obs.filters.dialog, `selector=${sel}`);
      }
      if (sc === "search") {
        phase = "search";
        const fixtureHasTarget = fixture.nodes.some((n) => (n.id ?? "").includes(SEARCH_TEXT));
        if (!fixtureHasTarget) {
          return { ok: false, skipped: true, skipReason: `fixture contains no ${SEARCH_TEXT} node`, obs, assertions, blocked, diagnostics, buffer };
        }
        await page.fill("#run-search", SEARCH_TEXT);
        await page.waitForFunction(
          (ctx) => {
            const cards = [...document.querySelectorAll("#forest [data-node]")];
            return cards.length > 0 && cards.length < ctx.before &&
              cards.every((c) => (c.dataset.node ?? "").includes(ctx.txt));
          }, { txt: SEARCH_TEXT, before }, { timeout: 10000 });
        const after = await visibleCountLegacy(page);
        obs.search = { before, after, text: SEARCH_TEXT };
        record("legacy-search-narrowed", after > 0 && after < before, `before=${before} after=${after}`);
      }
      if (sc === "settings") {
        phase = "settings";
        const sel = await clickFirstVisible(page, ["#theme-settings", "[data-action='settings']"]);
        // A21: real legacy selector wait; no catch — fail-closed.
        await page.locator("#theme-dialog[open]").waitFor({ state: "visible", timeout: 5000 });
        obs.settings = { selector: sel, dialog: await dialogOpen(page) };
        record("legacy-settings-opened", !!sel && obs.settings.dialog, `selector=${sel}`);
      }
      if (sc === "plant") {
        phase = "plant";
        if (!features || !features.plant) {
          return { ok: false, skipped: true, skipReason: "fake-server plant capabilities/choices absent (J-owned)", obs, assertions, blocked, diagnostics, buffer };
        }
        // A12: the REAL matched control is #plant-node (index.html:140);
        // require it visible, open the panel, require the FORM visible —
        // never a fallback.
        const ctrl = page.locator("#plant-node");
        const ctrlVisible = await ctrl.isVisible({ timeout: 5000 }).catch(() => false);
        record("legacy-plant-control-visible", ctrlVisible, "#plant-node");
        if (ctrlVisible) await ctrl.click();
        const panelOpen = await page.evaluate(() => {
          const p = document.querySelector("#plant-panel");
          return !!p && !p.hidden && p.getBoundingClientRect().height > 0;
        });
        // A13: the ORIGINAL visible surface is #plant-panel holding the named
        // controls #plant-workspaces / #plant-profile / button#plant-submit
        // (index.html:166-180) — NOT a nested hidden <form>.
        const controlsVisible = await page.evaluate(() => {
          const vis = (sel) => {
            const el = document.querySelector(sel);
            if (!el) return false;
            const r = el.getBoundingClientRect();
            return r.height > 0 && !el.hidden;
          };
          return {
            workspaces: vis("#plant-workspaces"),
            profile: vis("#plant-profile"),
            submit: vis("#plant-submit"),
          };
        });
        obs.plant = { selector: ctrlVisible ? "#plant-node" : null, panelOpen, controlsVisible };
        record("legacy-plant-controls-opened", ctrlVisible && panelOpen,
          `selector=#plant-node panel=${panelOpen}`);
        record("legacy-plant-named-controls-visible",
          controlsVisible.workspaces && controlsVisible.profile && controlsVisible.submit,
          JSON.stringify(controlsVisible));
        record("legacy-plant-no-submit-stats", serverStats.m3Plant === 0 && serverStats.plantRejected === 0,
          `m3Plant=${serverStats.m3Plant} plantRejected=${serverStats.plantRejected} (measured, no submit fired)`);
      }
      if (sc === "zoom" || sc === "gallery") {
        const target = sc === "zoom" ? caseDef.zoomPct : 70;
        const idx = ZOOM_LEVELS.findIndex((l) => Math.round(l * 100) === target);
        phase = "zoom";
        if (idx < 0) throw new Error(`zoom target ${target}% is not a legacy level`);
        const delta = idx - 4; // default zoomIndex = 4 (100%)
        const btn = delta < 0 ? "#minus" : "#plus";
        for (let i = 0; i < Math.abs(delta); i++) {
          await page.click(btn);
          await page.waitForTimeout(120);
        }
        // Wait for the ACTUAL matched readout after the zoom clicks, then
        // settle before any further interaction (gallery jumps history).
        await page.waitForFunction(
          (pct) => document.querySelector("#zoom-level")?.textContent?.trim() === pct,
          `${target}%`, { timeout: 8000 });
        await page.waitForTimeout(250);
        const readout = await zoomReadout(page);
        obs.zoom = { target, readout, clicks: Math.abs(delta), button: btn };
        record("legacy-zoom-readout-matched", readout === `${target}%`,
          `readout=${readout} target=${target}% — exact legacy level`);
      }
      phase = "settle";
      await gate("post-interactions");
      await gate("pre-settle");
      const settled = await settleScreenshot(page);
      buffer = settled.buffer;
      await gate("post-settle");
      // A23: mobile facts measured AFTER post-settle (GL fully painted,
      // inspector open on the actual selected capture — no first-hit race).
      if (caseDef.scenario === "mobile-graph" || caseDef.scenario === "mobile-selected") {
        const targetId = selectedId ?? defaultSelectedNode(fixture);
        obs.mobile = await page.evaluate((id) => {
          const card = document.querySelector(`#forest [data-node="${id}"]`);
          const cr = card ? card.getBoundingClientRect() : null;
          const plant = document.querySelector("#plant-node");
          const pr = plant && plant.getBoundingClientRect().height > 0
            ? plant.getBoundingClientRect() : null;
          // A23/F17: the ACTUAL forest origin (NOT fitted) — the #forest svg
          // bounding rect — so the mobile comparison measures in-forest
          // (origin-relative) displacement separately from page coords (the
          // compacted header shifts the page origin, not the forest layout).
          const forest = document.querySelector("#forest");
          const fr = forest ? forest.getBoundingClientRect() : null;
          return {
            targetId: id,
            cardTopLeft: cr ? { x: cr.x, y: cr.y, w: cr.width, h: cr.height } : null,
            plannerTopLeft: pr ? { x: pr.x, y: pr.y, w: pr.width, h: pr.height } : null,
            forestTopLeft: fr ? { x: fr.x, y: fr.y } : null,
          };
        }, targetId);
      }
      phase = "measure";
      obs.settleMs = settled.settleMs;
      obs.iterations = settled.iterations;
      obs.measured = await measureEnvironment(page, fixture, config);
      // A13: honest measured truth on the ORIGINAL side (connection readout
      // now flows through measureEnvironment; selection truth recorded).
      // A14: the ORIGINAL #details carries data-node="" (EMPTY STRING) when
      // nothing is selected — normalize empty AND null to null so the
      // exact selection / no-selection assertions compare truthfully.
      obs.selectedTruth = await page.evaluate(() => ({
        selected: document.querySelector("#forest [data-node].selected, #forest [data-node][aria-selected='true']")?.dataset.node || null,
        details: document.querySelector("#details")?.dataset.node || null,
      }));
      record("legacy-connected", obs.measured.connection === "live",
        `connection=${obs.measured.connection}`);
      record("legacy-clock-frozen", obs.measured.clockFrozen === true, "");
      record("legacy-dpr-measured", obs.measured.dpr === config.deviceScaleFactor,
        `dpr=${obs.measured.dpr}`);
      record("legacy-theme-measured", obs.measured.theme === (config.theme ?? "forest"),
        `theme=${obs.measured.theme}`);
      record("legacy-no-page-errors",
        diagnostics.filter((d) => d.kind === "pageerror").length === 0,
        JSON.stringify(diagnostics.filter((d) => d.kind === "pageerror").slice(0, 3)));
      record("legacy-no-blocked-requests", blocked.length === 0,
        JSON.stringify(blocked.slice(0, 3)));
      await gate("final");
      return { ok: true, buffer, obs, assertions, blocked, diagnostics, settleMs: settled.settleMs, iterations: settled.iterations };
    }
  } catch (err) {
    // A17 fix: the page is STILL ALIVE here (finally closes after catch):
    // fresh diagnostic screenshot + exact err.health facts on every catch.
    let diagnosticBuffer = null;
    if (page) {
      diagnosticBuffer = await page.screenshot().catch(() => null);
      if (!err.health) {
        try { err.health = await requireHealthy(page, "legacy", phase, { soft: true }); } catch { /* gone */ }
      }
    }
    return { ok: false, phase, error: String(err?.message ?? err), buffer, diagnosticBuffer, obs, assertions, blocked, diagnostics, health: err?.health ?? null };
  } finally {
    if (context) await context.close().catch(() => {});
  }
}

// CSS.escape equivalent for attribute selectors (node-side).
function CSS_ESC(id) {
  return id.replace(/\\/g, "\\\\").replace(/"/g, "\\\"");
}

// ---------------------------------------------------------------- rewrite side

async function runRewriteSide({ server, fixture, config, caseDef, selectedId, features, serverStats }) {
  const blocked = [];
  const diagnostics = [];
  const obs = {};
  const assertions = [];
  const record = (name, ok, detail) => assertions.push({ name, ok: !!ok, detail });
  // A16: measured + latched connection gate per phase (fail-closed).
  const gate = async (phase) => {
    const res = await requireHealthy(page, "rewrite", phase, { soft: true });
    record(`health-rewrite-${phase}`, res.ok, JSON.stringify(res));
    if (!res.ok) {
      const err = new Error(`connection gate rewrite/${phase}`);
      err.health = res;
      throw err;
    }
  };
  let page = null;
  let buffer = null;
  let phase = "pre-open";
  // A17 fix: context is HOISTED so the SINGLE try/catch/finally below keeps
  // the page ALIVE inside catch (diagnostic screenshot + exact err.health
  // facts captured BEFORE close); the bare block preserves the former
  // nesting indentation. finally closes only after catch has run.
  let context = null;
  try {
    context = await openContext(config, server, { seedUiState: true, blocked });
    {
      page = await context.newPage();
      attachDiagnostics(page, diagnostics);
      await freezeClock(page, fixture);
      await watchHealth(page, "rewrite");
      phase = "goto";
      await page.goto(`${server.origin}/rewrite/`, { waitUntil: "domcontentloaded" });
      phase = "readiness";
      await page.waitForSelector("#dark-forest-root .darkforest-screen", { timeout: 20000 });
      // A16: CONNECTED or explicit refusal — refusal reaches the gate fast.
      await Promise.race([
        page.waitForSelector('[data-connection="connected"]', { timeout: 20000 }),
        page.waitForFunction(
          () => /refused|badRequest/i.test(
            document.querySelector("[data-connection]")?.textContent ?? ""),
          null, { timeout: 20000 }),
      ]);
      // A17: gate BEFORE expecting M2 rows; interrupt a rows wait on a
      // malformed row so history-string yields health facts, not a timeout.
      await gate("readiness");
      await page.waitForSelector('[data-m2="active"]', { timeout: 20000 });
      await Promise.race([
        page.waitForFunction(() => document.querySelectorAll("[data-m2-id]").length > 0,
          null, { timeout: 20000 }),
        page.waitForFunction(
          () => /refused|badRequest/i.test(
            (document.querySelector("[data-connection]")?.textContent ?? "") +
            (document.querySelector("[data-notice]")?.textContent ?? "")),
          null, { timeout: 20000 }),
      ]);
      const before = await visibleCountRewrite(page);
      obs.rowsBefore = before;

      const sc = caseDef.scenario;
      const needsSelect = ["selected", "history", "fold", "gallery", "mobile-selected"].includes(sc);
      if (needsSelect) {
        phase = "gl-hit";
        const hit = await waitForStableHit(page, selectedId);
        phase = "select";
        const box = hit.box;
        const point = { x: box.x + hit.hit.x + hit.hit.w / 2, y: box.y + hit.hit.y + hit.hit.h / 2 };
        if (sc === "mobile-selected") {
          await page.touchscreen.tap(point.x, point.y);
        } else {
          await page.mouse.click(point.x, point.y);
        }
        await page.waitForFunction(
          (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
          selectedId, { timeout: 10000 });
        record("rewrite-selection-real-click", true, `point=${JSON.stringify(point)}`);
        obs.clickPoint = point;
        obs.stableHit = hit.hit;
      }
      if (sc === "mobile-graph") {
        // GRAPH-FIRST, unselected: the graph itself is the measured fact.
        const canvas = await page.evaluate(() => {
          const c = document.querySelector("canvas.progressive-canvas");
          return c ? { w: c.width, h: c.height } : null;
        });
        obs.canvas = canvas;
        record("rewrite-mobile-graph-first-unselected", !!canvas && canvas.w > 300 &&
          (await page.locator('[data-m2-id][data-selected="true"]').count()) === 0,
          `canvas=${JSON.stringify(canvas)}`);
      }
      if (sc === "history" || sc === "gallery") {
        phase = "history-jump";
        // A17: rows readiness RACES the health watch — a malformed history
        // yields health facts promptly instead of a blind timeout; no
        // timeout is ever success and nothing is skipped. Success STILL
        // requires real rows.
        const healthFailed = () =>
          window.__dfHealthWatch?.firstFailure != null ||
          /refused|badRequest/i.test(
            document.querySelector("[data-connection]")?.textContent ?? "");
        await Promise.race([
          page.waitForFunction(() => document.querySelectorAll("[data-history-row]").length > 0,
            null, { timeout: 10000 }),
          page.waitForFunction(healthFailed, null, { timeout: 10000 }),
        ]);
        // Measured visible rows: success fact AND failure evidence.
        const visibleHistoryRows = await page.evaluate(() =>
          [...document.querySelectorAll("[data-history-row]")]
            .filter((r) => r.getBoundingClientRect().height > 0).length);
        obs.historyRowsVisible = visibleHistoryRows;
        record("rewrite-history-rows-real", visibleHistoryRows > 0,
          `visible [data-history-row]=${visibleHistoryRows} (measured after health race)`);
        // Explicit gate BEFORE any further interaction; the measured count
        // rides any failure detail.
        try {
          await gate("history-rows");
        } catch (err) {
          err.message = `${err.message} (visibleHistoryRows=${visibleHistoryRows})`;
          throw err;
        }
        if (visibleHistoryRows === 0) {
          throw new Error("history readiness: no visible [data-history-row] after the health race (fail closed)");
        }
        // A12: the REAL control is the inspector's [data-action=history-jump]
        // button (M6Inspector.scala:164-165) — require VISIBLE, click it,
        // then require event rows INSIDE the viewport. No fallback.
        const ctrl = page.locator('[data-action="history-jump"]');
        const ctrlVisible = await ctrl.isVisible({ timeout: 5000 }).catch(() => false);
        obs.historyJumpSelector = ctrlVisible ? '[data-action="history-jump"]' : null;
        record("rewrite-history-jump-control-visible", ctrlVisible, '[data-action="history-jump"]');
        if (ctrlVisible) await ctrl.click();
        const rowsInView = await page.waitForFunction(
          () => {
            const rows = [...document.querySelectorAll("[data-history-row]")];
            if (!rows.length) return false;
            const r = rows[0].getBoundingClientRect();
            return r.height > 0 && r.top >= -1 && r.bottom <= window.innerHeight + 1;
          }, null, { timeout: 8000 },
        ).then(() => true).catch(() => false);
        record("rewrite-history-rows-in-view", rowsInView,
          "first [data-history-row] inside viewport after real jump click");
        obs.historyRows = await page.locator("[data-history-row]").count();
      }
      if (sc === "fold") {
        phase = "fold";
        const descIds = [...descendantsOf(fixture, selectedId)];
        const desc = descIds.length;
        const totalBefore = await rewriteRenderedTotal(page);
        const foldHit = await page.waitForFunction((id) => {
          try {
            const arr = JSON.parse(window.__dfM6Folds ?? "null");
            const h = Array.isArray(arr) ? arr.find((f) => f.id === id) : null;
            return h ?? null;
          } catch { return null; }
        }, selectedId, { timeout: 10000 });
        const h = await foldHit.jsonValue();
        const box = await page.evaluate(() => {
          const c = document.querySelector("canvas.progressive-canvas");
          const r = c.getBoundingClientRect();
          return { x: r.x, y: r.y };
        });
        // A22: PRE-fold real visible root center from the ACTUAL __dfHits
        // + canvas origin (page CSS coords), before the click.
        const rootBefore = await page.evaluate((id) => {
          const canvas = document.querySelector("canvas.progressive-canvas");
          const c = canvas ? canvas.getBoundingClientRect() : null;
          let hits = null;
          try { hits = JSON.parse(window.__dfHits ?? "null"); } catch { hits = null; }
          const h = Array.isArray(hits) ? hits.find((x) => x.id === id) : null;
          if (!c || !h) return null;
          return { x: c.left + h.x, y: c.top + h.y, cx: c.left + h.x + h.w / 2, cy: c.top + h.y + h.h / 2 };
        }, selectedId);
        await page.mouse.click(box.x + h.x + h.w / 2, box.y + h.y + h.h / 2);
        // Wait for the SETTLED generation: data-folds announces the fold and
        // __dfHits must stop changing (no band-count illusion).
        await page.waitForFunction(() => {
          const region = document.querySelector('[data-region="progressive"]');
          const folds = Number(region?.getAttribute("data-folds") ?? "0");
          if (folds < 1) return false;
          try {
            const hits = JSON.parse(window.__dfHits ?? "[]");
            return Array.isArray(hits) && hits.length > 0;
          } catch { return false; }
        }, null, { timeout: 10000 });
        await page.waitForTimeout(400);
        const totalAfter = await rewriteRenderedTotal(page);
        const hitsAfter = await page.evaluate(() => {
          try { return JSON.parse(window.__dfHits ?? "[]"); } catch { return []; }
        });
        const hitIds = new Set(hitsAfter.map((x) => x.id));
        const descendantsGone = descIds.every((id) => !hitIds.has(id));
        const rootRetained = hitIds.has(selectedId);
        obs.fold = { totalBefore, totalAfter, descendants: desc, reduction: (totalBefore ?? 0) - (totalAfter ?? 0), descendantsGone, rootRetained, folds: await page.evaluate(() => document.querySelector('[data-region="progressive"]')?.getAttribute("data-folds")) };
        record("rewrite-fold-exact-count-drop", totalAfter === totalBefore - desc,
          `fullRendered ${totalBefore} -> ${totalAfter} descendants=${desc} (#filter-summary runs)`);
        record("rewrite-fold-descendant-hits-gone", descendantsGone,
          "every descendant absent from __dfHits after settled generation");
        record("rewrite-fold-root-retained", rootRetained,
          `fold root ${selectedId} still in __dfHits`);
        // A22: POST-fold settled root center; displacement <= 2 CSS px.
        const rootAfter = await page.evaluate((id) => {
          const canvas = document.querySelector("canvas.progressive-canvas");
          const c = canvas ? canvas.getBoundingClientRect() : null;
          let hits = null;
          try { hits = JSON.parse(window.__dfHits ?? "null"); } catch { hits = null; }
          const h = Array.isArray(hits) ? hits.find((x) => x.id === id) : null;
          if (!c || !h) return null;
          return { x: c.left + h.x, y: c.top + h.y, cx: c.left + h.x + h.w / 2, cy: c.top + h.y + h.h / 2 };
        }, selectedId);
        const rootDisp = rootBefore && rootAfter ? {
          dx: Math.round((rootAfter.cx - rootBefore.cx) * 100) / 100,
          dy: Math.round((rootAfter.cy - rootBefore.cy) * 100) / 100,
        } : null;
        obs.fold = { ...obs.fold, rootBefore, rootAfter, rootDisplacement: rootDisp };
        record("rewrite-fold-root-stationary",
          !!rootDisp && Math.abs(rootDisp.dx) <= 2 && Math.abs(rootDisp.dy) <= 2,
          `root center displacement ${JSON.stringify(rootDisp)} px (<=2 required; no weakening)`);
      }
      if (sc === "filters") {
        phase = "filters";
        await page.click("[data-action='filters']");
        await page.waitForFunction(
          () => document.querySelector("[data-action='filters']")?.getAttribute("aria-expanded") === "true",
          null, { timeout: 5000 });
        const rowVisible = await page.evaluate(() => {
          const r = document.querySelector("#m6-filters");
          return !!r && r.getBoundingClientRect().height > 0;
        });
        obs.filters = { rowVisible };
        record("rewrite-filters-opened", rowVisible, `row=${JSON.stringify(obs.filters)}`);
      }
      if (sc === "search") {
        phase = "search";
        const fixtureHasTarget = fixture.nodes.some((n) => (n.id ?? "").includes(SEARCH_TEXT));
        if (!features || !features.search || !fixtureHasTarget) {
          return { ok: false, skipped: true, skipReason: !features || !features.search
            ? "fake-server search support absent (J-owned)"
            : `fixture contains no ${SEARCH_TEXT} node`, obs, assertions, blocked, diagnostics, buffer };
        }
        const beforeTotal = await rewriteRenderedTotal(page);
        await page.fill("#run-search", SEARCH_TEXT);
        await page.waitForFunction(
          (txt) => {
            const m = /^(\d+)\s+runs/.exec(document.querySelector("#filter-summary")?.textContent ?? "");
            if (!m) return false;
            const shown = Number(m[1]);
            if (!(shown > 0)) return false;
            const rows = [...document.querySelectorAll("[data-m2-id]")];
            return rows.every((r) => (r.getAttribute("data-m2-id") ?? "").includes(txt));
          }, SEARCH_TEXT, { timeout: 10000 });
        // A12: compare FULL rendered totals (#filter-summary runs), not the
        // visible band count.
        const after = await rewriteRenderedTotal(page);
        obs.search = { before: beforeTotal, after, text: SEARCH_TEXT };
        record("rewrite-search-narrowed", after !== null && beforeTotal !== null && after > 0 && after < beforeTotal,
          `fullRendered before=${beforeTotal} after=${after}`);
      }
      if (sc === "settings") {
        phase = "settings";
        await page.click("#m6-settings-button");
        await page.waitForFunction(() => {
          const d = document.querySelector("#m6-settings-dialog");
          return !!d && (d.open === true || d.getBoundingClientRect().height > 0);
        }, null, { timeout: 5000 });
        obs.settings = { dialog: true };
        record("rewrite-settings-opened", true, "#m6-settings-dialog open");
      }
      if (sc === "plant") {
        phase = "plant";
        if (!features || !features.plant) {
          return { ok: false, skipped: true, skipReason: "fake-server plant choices absent (J-owned)", obs, assertions, blocked, diagnostics, buffer };
        }
        // A13: the rewrite plant surface is div[data-region=plant] (ForestApp
        // :1824) with [data-m3-workspace-option] (:1883),
        // [data-m3-profile-option] (:1905) and button[data-action=plant-submit]
        // (:1836) — NOT a <form> element.
        // A17 fix: G hides the toolbar button while the planner is visible.
        // M7-NEW-TREE-WEBGL-20261226: the graph planner tile is a REAL canvas
        // intersection published via window.__dfPlanner ([x,y,w,h] in
        // canvas.progressive-canvas CSS px; 'null' offscreen/not visible);
        // button[data-action=open-planner] is now a visually hidden 1px
        // keyboard proxy with pointer-events:none — NEVER pointer-clicked.
        // Activation: ACTUAL topmost-verified canvas click on the visible
        // intersection, else the visible toolbar open-plant (tile offscreen /
        // list surface); the visible DOM tile path is kept ONLY for frozen JS
        // that publishes no __dfPlanner metadata. No submits (stats below).
        const plannerAct = await page.evaluate(() => {
          const canvas = document.querySelector("canvas.progressive-canvas");
          if (!canvas) return { available: false, reason: "no-canvas" };
          const raw = window.__dfPlanner;
          if (typeof raw !== "string") return { available: false, reason: "no-metadata" };
          let rect = null;
          try { rect = JSON.parse(raw); } catch { rect = null; }
          if (!Array.isArray(rect) || rect.length !== 4
              || !rect.every((v) => Number.isFinite(v)) || rect[2] <= 0 || rect[3] <= 0) {
            return { available: false, reason: "planner-null" };
          }
          const cr = canvas.getBoundingClientRect();
          const [x, y, w, h] = rect;
          const ix = Math.max(x, 0), iy = Math.max(y, 0);
          const iw = Math.min(x + w, cr.width) - ix;
          const ih = Math.min(y + h, cr.height) - iy;
          if (iw <= 0 || ih <= 0) return { available: false, reason: "offscreen" };
          const cx = cr.left + ix + iw / 2, cy = cr.top + iy + ih / 2;
          if (cx < 0 || cy < 0 || cx > window.innerWidth || cy > window.innerHeight) {
            return { available: false, reason: "outside-viewport" };
          }
          // TOPMOST verification — never force, never programmatic.
          const top = document.elementFromPoint(cx, cy);
          if (top !== canvas) return { available: false, reason: "not-topmost" };
          return { available: true, x: cx, y: cy, rect };
        });
        const toolbar = page.locator('button[data-action="open-plant"]:visible');
        const toolbarVisible = await toolbar.first().isVisible({ timeout: 5000 }).catch(() => false);
        // Legacy frozen-JS DOM path ONLY when no __dfPlanner metadata exists.
        const legacyTileVisible = plannerAct.reason === "no-metadata"
          ? await page.locator('button[data-action="open-planner"]:visible').first()
              .isVisible({ timeout: 1000 }).catch(() => false)
          : false;
        const ctrlVisible = plannerAct.available || toolbarVisible || legacyTileVisible;
        record("rewrite-plant-control-visible", ctrlVisible,
          `canvasIntersection=${JSON.stringify(plannerAct)} toolbarOpenPlant=${toolbarVisible} legacyTile=${legacyTileVisible}`);
        if (plannerAct.available) {
          await page.mouse.click(plannerAct.x, plannerAct.y); // ACTUAL canvas click
        } else if (toolbarVisible) {
          await toolbar.first().click();
        } else if (legacyTileVisible) {
          await page.locator('button[data-action="open-planner"]:visible').first().click();
        }
        const surface = await page.evaluate(() => {
          const vis = (sel) => {
            const el = document.querySelector(sel);
            if (!el) return false;
            const r = el.getBoundingClientRect();
            return r.height > 0 && !el.hidden;
          };
          return {
            region: vis('[data-region="plant"]'),
            workspaceOption: vis("[data-m3-workspace-option]"),
            profileOption: vis("[data-m3-profile-option]"),
            submit: vis('button[data-action="plant-submit"]'),
          };
        });
        obs.plant = { controlVisible: ctrlVisible, surface };
        record("rewrite-plant-controls-opened", ctrlVisible,
          "real plant control clicked (no submit)");
        record("rewrite-plant-named-surface-visible",
          surface.region && surface.workspaceOption && surface.profileOption && surface.submit,
          JSON.stringify(surface));
        record("rewrite-plant-no-submit-stats", serverStats.m3Plant === 0 && serverStats.plantRejected === 0,
          `m3Plant=${serverStats.m3Plant} plantRejected=${serverStats.plantRejected} (measured, no submit fired)`);
      }
      if (sc === "zoom" || sc === "gallery") {
        const target = sc === "zoom" ? caseDef.zoomPct : 70;
        phase = "zoom";
        const dir = target < 100 ? "zoom-out" : "zoom-in";
        let clicks = 0;
        for (; clicks < 8; clicks++) {
          const scale = await page.evaluate(() => {
            const r = document.querySelector('[data-region="progressive"]');
            return r ? Number(r.getAttribute("data-camera-scale")) : null;
          });
          const pct = scale === null ? 100 : Math.round(scale * 100);
          // INSIST on the EXACT requested percentage: stop only at target or
          // on overshoot/boundary (115 vs 125 are NOT comparable).
          if (pct === target) break;
          if (target < 100 ? pct < target : pct > target) break;
          await page.click(`[data-action="${dir}"]`);
          await page.waitForTimeout(150);
          clicks++;
        }
        // Wait for the ACTUAL matched readout: #zoom-level == round(scale*100).
        await page.waitForFunction(() => {
          const out = document.querySelector("#zoom-level");
          const r = document.querySelector('[data-region="progressive"]');
          if (!out || !r) return false;
          const scale = Number(r.getAttribute("data-camera-scale"));
          if (!Number.isFinite(scale)) return false;
          return out.textContent.trim() === `${Math.max(1, Math.round(scale * 100))}%`;
        }, null, { timeout: 8000 });
        await page.waitForTimeout(250); // settle after zoom before further interaction
        const readout = await zoomReadout(page);
        const scale = await page.evaluate(() => {
          const r = document.querySelector('[data-region="progressive"]');
          return r ? Number(r.getAttribute("data-camera-scale")) : null;
        });
        const achieved = scale === null ? null : Math.round(scale * 100);
        obs.zoom = { target, readout, achievedScale: scale, achieved, clicks, button: dir };
        record("rewrite-zoom-readout-matched-scale", readout === `${achieved}%`,
          `readout=${readout} scale=${scale}`);
        record("rewrite-zoom-exact-target", achieved === target,
          `achieved=${achieved}% target=${target}% — exact match insisted (115 vs 125 not comparable)`);
      }
      phase = "settle";
      await gate("post-interactions");
      await gate("pre-settle");
      const settled = await settleScreenshot(page);
      buffer = settled.buffer;
      await gate("post-settle");
      // A23: mobile facts measured AFTER post-settle (GL fully painted,
      // inspector open on the actual selected capture — no first-hit race).
      if (caseDef.scenario === "mobile-graph" || caseDef.scenario === "mobile-selected") {
        const targetId = selectedId ?? defaultSelectedNode(fixture);
        obs.mobile = await page.evaluate((id) => {
          const canvas = document.querySelector("canvas.progressive-canvas");
          const c = canvas ? canvas.getBoundingClientRect() : null;
          let hits = null;
          try { hits = JSON.parse(window.__dfHits ?? "null"); } catch { hits = null; }
          const h = Array.isArray(hits) ? hits.find((x) => x.id === id) : null;
          // A23 + M7-NEW-TREE-WEBGL-20261226: the planner box is published by
          // ProgressiveScene as window.__dfPlanner ([x,y,w,h] in
          // canvas.progressive-canvas CSS pixels; 'null' offscreen/not
          // visible) — measure the REAL tile box converted to page
          // coordinates. The pointer-events:none 1px keyboard proxy is NEVER
          // measured; the previous DOM rect path is kept ONLY for frozen JS
          // that publishes no __dfPlanner metadata (never the first hidden
          // toolbar button either).
          let plannerBox = null;
          if (typeof window.__dfPlanner === "string") {
            try {
              const arr = JSON.parse(window.__dfPlanner);
              if (Array.isArray(arr) && arr.length === 4
                  && arr.every((v) => Number.isFinite(v)) && arr[2] > 0 && arr[3] > 0 && c) {
                plannerBox = { x: c.left + arr[0], y: c.top + arr[1], w: arr[2], h: arr[3] };
              }
            } catch { plannerBox = null; }
          } else {
            const plant = document.querySelector('[data-action="open-planner"]');
            const pr = plant && plant.getBoundingClientRect().height > 0
              ? plant.getBoundingClientRect() : null;
            plannerBox = pr ? { x: pr.x, y: pr.y, w: pr.width, h: pr.height } : null;
          }
          // A23/F17: the ACTUAL forest origin (NOT fitted) — the
          // canvas.progressive-canvas bounding rect — plus a canvas-visible
          // fact, so the mobile comparison measures in-forest (origin-
          // relative) displacement separately from page coords.
          const cs = canvas ? window.getComputedStyle(canvas) : null;
          return {
            targetId: id,
            cardTopLeft: c && h ? { x: c.left + h.x, y: c.top + h.y, w: h.w, h: h.h } : null,
            plannerTopLeft: plannerBox,
            forestTopLeft: c ? { x: c.left, y: c.top } : null,
            canvasVisible: !!(canvas && c && c.width > 0 && c.height > 0 && cs
              && cs.visibility !== "hidden" && cs.display !== "none"),
          };
        }, targetId);
      }
      phase = "measure";
      obs.settleMs = settled.settleMs;
      obs.iterations = settled.iterations;
      obs.measured = await measureEnvironment(page, fixture, config);
      // A13: active nonblank WebGL2 + measured selection truth + error/blocked facts.
      obs.gl = await page.evaluate(() => {
        const c = document.querySelector('[data-m2="active"] canvas.progressive-canvas')
          ?? document.querySelector("canvas.forest-canvas");
        if (!c) return { found: false };
        return { found: true, hasContext: !!c.getContext("webgl2"), width: c.width, height: c.height };
      });
      obs.selectedTruth = await page.evaluate(() => ({
        selectedRow: [...document.querySelectorAll("[data-m2-id]")]
          .find((r) => r.getAttribute("data-selected") === "true")?.getAttribute("data-m2-id") ?? null,
      }));
      record("rewrite-active-gl-nonzero",
        obs.gl.found && obs.gl.hasContext && obs.gl.width > 300, JSON.stringify(obs.gl));
      record("rewrite-connected", obs.measured.connection === "connected",
        `connection=${obs.measured.connection}`);
      record("rewrite-clock-frozen", obs.measured.clockFrozen === true, "");
      record("rewrite-dpr-measured", obs.measured.dpr === config.deviceScaleFactor,
        `dpr=${obs.measured.dpr}`);
      record("rewrite-theme-measured", obs.measured.theme === (config.theme ?? "forest"),
        `theme=${obs.measured.theme}`);
      record("rewrite-no-page-errors",
        diagnostics.filter((d) => d.kind === "pageerror").length === 0,
        JSON.stringify(diagnostics.filter((d) => d.kind === "pageerror").slice(0, 3)));
      record("rewrite-no-blocked-requests", blocked.length === 0,
        JSON.stringify(blocked.slice(0, 3)));
      await gate("final");
      return { ok: true, buffer, obs, assertions, blocked, diagnostics, settleMs: settled.settleMs, iterations: settled.iterations };
    }
  } catch (err) {
    // A17 fix: the page is STILL ALIVE here (finally closes after catch):
    // fresh diagnostic screenshot + exact err.health facts on every catch.
    let diagnosticBuffer = null;
    if (page) {
      diagnosticBuffer = await page.screenshot().catch(() => null);
      if (!err.health) {
        try { err.health = await requireHealthy(page, "rewrite", phase, { soft: true }); } catch { /* gone */ }
      }
    }
    return { ok: false, phase, error: String(err?.message ?? err), buffer, diagnosticBuffer, obs, assertions, blocked, diagnostics, health: err?.health ?? null };
  } finally {
    if (context) await context.close().catch(() => {});
  }
}

// ---------------------------------------------------------------- case runner

async function runCase(caseDef, args) {
  // A12: ONE fresh root per CLI run — main() initializes it once and every
  // case lands as a child dir; runCase never invents its own timestamp.
  if (!args.root) throw new Error("runCase requires args.root (main initializes ONE fresh root)");
  const root = args.root;
  // A15: case ids are harness-generated slugs; reject any path escape.
  if (!/^[a-z0-9][a-z0-9._-]*$/i.test(caseDef.id)) {
    throw new Error(`unsafe case id (path escape): ${caseDef.id}`);
  }
  const dir = path.join(root, caseDef.id);
  fs.mkdirSync(dir, { mode: 0o700 }); // non-recursive inside the fresh root; EEXIST = clobber refused
  const fixture = buildFixture({ seed: args.seed });
  const shape = assertFixtureShape(fixture);
  const selectedId = NEEDS_SELECT.has(caseDef.scenario) ? defaultSelectedNode(fixture) : null;
  const theme = caseDef.theme ?? "forest";
  const mobile = caseDef.scenario === "mobile-graph" || caseDef.scenario === "mobile-selected";
  const config = {
    viewport: mobile ? MOBILE_VIEWPORT : { width: 1920, height: 1080 },
    deviceScaleFactor: args.dpr,
    theme,
    font: args.font,
    reducedMotion: "reduce",
    timezoneId: "UTC",
    hasTouch: mobile,
    isMobile: mobile,
  };
  fs.writeFileSync(path.join(dir, "fixture.json"), JSON.stringify(fixture, null, 2) + "\n");
  fs.writeFileSync(path.join(dir, "legacy-snapshot.json"), JSON.stringify(toLegacySnapshot(fixture), null, 2) + "\n");
  fs.writeFileSync(path.join(dir, "m2-records.json"), JSON.stringify(toM2Records(fixture), null, 2) + "\n");

  const server = await startFakeServer(fixture, {
    features: {
      // REQUEST only — the ACTUAL support gates read `server.features` from
      // the (J-owned) fake instance, never this request object.
      search: true, plant: true, folds: true,
      // fixture-derived paths so J's fake narrows/folds on REAL facts:
      searchText: SEARCH_TEXT,
      foldTargetId: selectedId,
      selectedId,
    },
    fault: args.fault,
  });
  const features = server.features ?? null;
  const startedAt = new Date().toISOString();
  let legacy = null;
  let rewrite = null;
  try {
    legacy = await runLegacySide({ server, fixture, config, caseDef, selectedId, features, serverStats: server.stats });
    rewrite = await runRewriteSide({ server, fixture, config, caseDef, selectedId, features, serverStats: server.stats });
  } finally {
    await server.close().catch(() => {});
  }
  const assertions = [...(legacy?.assertions ?? []), ...(rewrite?.assertions ?? [])];
  // A13: FINAL matched assertions across BOTH real pages — measured zoom,
  // clock/DPR, font stack, theme, actual selection truth (or its explicit
  // absence for no-click scenarios), zero page errors / blocked requests /
  // server violations, fired capabilities and a nonzero active GL scene.
  // A mismatch here can never count as a pass.
  const lm = legacy?.obs?.measured;
  const rm = rewrite?.obs?.measured;
  const frec = (name, ok, detail) => assertions.push({ name, ok: !!ok, detail });
  if (lm && rm) {
    frec("final-clock-frozen-both", lm.clockFrozen === true && rm.clockFrozen === true,
      `legacy=${lm.clockFrozen} rewrite=${rm.clockFrozen}`);
    frec("final-dpr-measured-both",
      lm.dpr === config.deviceScaleFactor && rm.dpr === config.deviceScaleFactor,
      `legacy=${lm.dpr} rewrite=${rm.dpr} expected=${config.deviceScaleFactor}`);
    frec("final-font-stack-matches",
      (lm.fontFamily ?? "").split(",")[0].trim() === (rm.fontFamily ?? "").split(",")[0].trim(),
      `legacy=${lm.fontFamily} rewrite=${rm.fontFamily}`);
    frec("final-theme-measured-both", lm.theme === theme && rm.theme === theme,
      `legacy=${lm.theme} rewrite=${rm.theme} expected=${theme}`);
    const lt = legacy.obs.selectedTruth ?? {};
    const rt = rewrite.obs.selectedTruth ?? {};
    if (selectedId) {
      frec("final-selected-both", lt.details === selectedId && rt.selectedRow === selectedId,
        `legacy=${JSON.stringify(lt)} rewrite=${JSON.stringify(rt)} expected=${selectedId}`);
    } else {
      frec("final-no-explicit-selection",
        lt.selected === null && lt.details === null && rt.selectedRow === null,
        `measured truth legacy=${JSON.stringify(lt)} rewrite=${JSON.stringify(rt)} (scenario ${caseDef.scenario} clicks nothing)`);
    }
    const lErr = (legacy.diagnostics ?? []).filter((d) => d.kind === "pageerror").length;
    const rErr = (rewrite.diagnostics ?? []).filter((d) => d.kind === "pageerror").length;
    frec("final-zero-page-errors", lErr === 0 && rErr === 0, `legacy=${lErr} rewrite=${rErr}`);
    frec("final-zero-blocked-requests",
      (legacy.blocked ?? []).length === 0 && (rewrite.blocked ?? []).length === 0,
      `legacy=${(legacy.blocked ?? []).length} rewrite=${(rewrite.blocked ?? []).length}`);
    const st = server.stats;
    frec("final-server-clean",
      st.protocolViolations === 0 && st.httpErrors === 0 && st.hostViolations === 0,
      `protocol=${st.protocolViolations} http=${st.httpErrors} host=${st.hostViolations}`);
    frec("final-capabilities-fired", st.hello >= 1 && st.m2Supported >= 1 && st.sseConnections >= 1,
      `hello=${st.hello} m2Supported=${st.m2Supported} sse=${st.sseConnections}`);
    if (caseDef.scenario === "zoom" || caseDef.scenario === "gallery") {
      const t = caseDef.scenario === "zoom" ? caseDef.zoomPct : 70;
      const lz = legacy.obs.zoom ?? {};
      const rz = rewrite.obs.zoom ?? {};
      frec("final-zoom-matched-both",
        lz.readout === `${t}%` && rz.readout === `${rz.achieved}%` && rz.achieved === t,
        `legacy=${lz.readout} rewrite=${rz.readout} achieved=${rz.achieved} target=${t}% (exact)`);
    }
  }
  // A23/F17: mobile root-origin gate ENFORCED for both mobile scenarios. Both
  // sides must have captured card AND planner rects with the SAME target id,
  // PLUS the ACTUAL forest origins (#forest on legacy, canvas.progressive-
  // canvas on rewrite — MEASURED, never fitted). The comparison measures BOTH
  // page coordinates AND in-forest (origin-relative) displacement. ROOT keeps
  // x<=8, y<=16, size<=2, same target, presence; an EQUIVALENT planner gate
  // is added. The full RAW x bound is preserved; relative x/y are enforced;
  // the RAW y displacement is bounded as EITHER the old <=16 OR precisely the
  // deliberate F17 header compaction (measured forest-top diff -52 +/-2 AND
  // raw dy within 16 of -52) — NO blanket allowance for upward drift. Canvas
  // must be visible, forest top <=320, origins finite; all deltas recorded.
  // Missing facts record FALSE (no throw, no silent skip).
  if (caseDef.scenario === "mobile-graph" || caseDef.scenario === "mobile-selected") {
    const mobL = legacy?.obs?.mobile ?? null;
    const mobR = rewrite?.obs?.mobile ?? null;
    const COMPACTION = -52; // the deliberate F17 mobile header compaction
    const fin = (v) => typeof v === "number" && Number.isFinite(v);
    const rect = (r) => !!r && fin(r.x) && fin(r.y) && fin(r.w) && fin(r.h);
    const point = (r) => !!r && fin(r.x) && fin(r.y);
    const okCard = rect(mobL?.cardTopLeft) && rect(mobR?.cardTopLeft);
    const okPlanner = rect(mobL?.plannerTopLeft) && rect(mobR?.plannerTopLeft);
    const okOrigins = point(mobL?.forestTopLeft) && point(mobR?.forestTopLeft);
    const sameTarget = !!mobL && !!mobR && mobL.targetId === mobR.targetId;
    const canvasVisible = mobR?.canvasVisible === true;
    // measured forest-top displacement (rewrite minus legacy); the deliberate
    // F17 header compaction is -52 +/-2. This VALIDATES the compaction is the
    // expected one — it is NOT a blanket allowance for arbitrary drift.
    const forestTopDiff = okOrigins ? mobR.forestTopLeft.y - mobL.forestTopLeft.y : null;
    const compactionExpected = forestTopDiff !== null && Math.abs(forestTopDiff - COMPACTION) <= 2;
    const forestTopOk = okOrigins && mobR.forestTopLeft.y <= 320;
    // Per-element gate (root AND planner): full RAW x bound (<=8); relative
    // x/y enforced (<=8 / <=16) against the MEASURED forest origins; RAW y
    // bounded as the old <=16 OR precisely the compaction (validated
    // forest-top diff AND raw dy within 16 of -52); size agreement <=2.
    const elementGate = (lR, rR) => {
      if (!rect(lR) || !rect(rR)) return { ok: false, missing: true };
      const dx = rR.x - lR.x, dy = rR.y - lR.y;
      const dxRel = okOrigins ? (rR.x - mobR.forestTopLeft.x) - (lR.x - mobL.forestTopLeft.x) : null;
      const dyRel = okOrigins ? (rR.y - mobR.forestTopLeft.y) - (lR.y - mobL.forestTopLeft.y) : null;
      const sizeOk = Math.abs(lR.w - rR.w) <= 2 && Math.abs(lR.h - rR.h) <= 2;
      const rawXOk = Math.abs(dx) <= 8;
      const relOk = dxRel !== null && dyRel !== null && Math.abs(dxRel) <= 8 && Math.abs(dyRel) <= 16;
      const compactionTracked = compactionExpected && Math.abs(dy - COMPACTION) <= 16;
      const rawYOk = Math.abs(dy) <= 16 || compactionTracked;
      const rr = (v) => (v === null ? null : Math.round(v * 100) / 100);
      return {
        ok: sizeOk && rawXOk && relOk && rawYOk,
        dx: rr(dx), dy: rr(dy), dxRel: rr(dxRel), dyRel: rr(dyRel),
        sizeOk, rawXOk, relOk, rawYOk, compactionTracked,
      };
    };
    const cardGate = elementGate(mobL?.cardTopLeft, mobR?.cardTopLeft);
    const plannerGate = elementGate(mobL?.plannerTopLeft, mobR?.plannerTopLeft);
    const ok = okCard && okPlanner && okOrigins && sameTarget && canvasVisible
      && forestTopOk && cardGate.ok && plannerGate.ok;
    assertions.push({
      name: "mobile-root-origin-aligned",
      ok,
      detail: JSON.stringify({
        legacy: mobL, rewrite: mobR, sameTarget, canvasVisible,
        forestTopDiff: forestTopDiff === null ? null : Math.round(forestTopDiff * 100) / 100,
        compactionExpected, forestTopOk, card: cardGate, planner: plannerGate,
      }),
    });
  }
  const skipped = (legacy?.skipped || rewrite?.skipped);
  const skipReasons = [legacy?.skipReason, rewrite?.skipReason].filter(Boolean);
  const failed = assertions.filter((a) => !a.ok);
  const stepError = (!legacy?.ok && !legacy?.skipped) ? legacy : (!rewrite?.ok && !rewrite?.skipped) ? rewrite : null;

  // Artifacts: originals + labeled pair + diff + metrics + manifest + paths.
  let diff = null;
  if (legacy?.buffer) fs.writeFileSync(path.join(dir, "original-legacy.png"), legacy.buffer);
  if (rewrite?.buffer) fs.writeFileSync(path.join(dir, "original-rewrite.png"), rewrite.buffer);
  if (legacy?.buffer && rewrite?.buffer) {
    // VISIBLE labels exactly like the baseline composite (browser-rendered
    // text over the ORIGINAL pixels — shared with compare.mjs).
    await renderSideBySide(legacy.buffer, rewrite.buffer, {
      title: `DarkForest M6 matrix · ${caseDef.id} · seed ${args.seed} · ` +
        `${config.viewport.width}x${config.viewport.height} @${args.dpr}x · theme ${theme}`,
      left: `ORIGINAL — darkforest/web/static (SVG dashboard) · theme ${theme}`,
      right: `REWRITE — browser/web dist bundle (Scala.js + WebGL2) · theme ${theme}`,
    }, path.join(dir, "side-by-side.png"), config.viewport.width);
    diff = diffImages(legacy.buffer, rewrite.buffer, { threshold: 12 });
    fs.writeFileSync(path.join(dir, "diff.png"), diff.diffPng);
  }
  for (const [side, res] of [["legacy", legacy], ["rewrite", rewrite]]) {
    if (res && !res.ok && res.diagnosticBuffer) {
      // A17: the diagnostic ORIGINAL (stale/failed page) is preserved as its
      // own artifact — never mistaken for successful evidence.
      fs.writeFileSync(path.join(dir, `diagnostic-${side}.png`), res.diagnosticBuffer);
    }
    if (res && !res.ok && res.diagnostics?.length) {
      fs.writeFileSync(path.join(dir, `diagnostic-${side}.log.json`), JSON.stringify(res.diagnostics, null, 2) + "\n");
    }
  }

  const metrics = {
    seed: args.seed,
    scenario: caseDef.scenario,
    fault: args.fault,
    caseId: caseDef.id,
    frozenNowSeconds: fixture.frozenNowSeconds,
    selectedId,
    config,
    shape,
    fixtureDeterministic: true,
    fixtureSha256: sha256(fs.readFileSync(path.join(dir, "fixture.json"))),
    legacy: legacy?.buffer ? {
      cardCount: legacy.obs.cardsBefore,
      settleMs: legacy.settleMs,
      settleIterations: legacy.iterations,
      dom: null,
      measured: legacy.obs.measured,
      landmarks: null,
      census: census(decodePngRaw(legacy.buffer)),
    } : null,
    rewrite: rewrite?.buffer ? {
      rowCount: rewrite.obs.rowsBefore,
      settleMs: rewrite.settleMs,
      settleIterations: rewrite.iterations,
      gl: null,
      clickPoint: rewrite.obs.clickPoint ?? null,
      stableHit: rewrite.obs.stableHit ?? null,
      hitCount: null,
      measured: rewrite.obs.measured,
      landmarks: null,
      census: census(decodePngRaw(rewrite.buffer)),
    } : null,
    diff: diff ? {
      threshold: diff.threshold,
      pixelsCompared: diff.pixelsCompared,
      diffPixels: diff.diffPixels,
      diffRatio: diff.diffRatio,
      meanChannelDiff: diff.meanChannelDiff,
      maxChannelDiff: diff.maxChannelDiff,
      samples: diff.samples,
    } : null,
    serverStats: server.stats,
    scenarioObservations: { legacy: legacy?.obs ?? null, rewrite: rewrite?.obs ?? null },
    assertions,
    note: "Pixel identity between the SVG dashboard and the WebGL2 rewrite is NOT expected; " +
      "diff.png is comparative evidence, structural assertions above are the contract. " +
      "Baseline metric keys match compare.mjs; scenario extras ride in scenarioObservations.",
  };
  fs.writeFileSync(path.join(dir, "metrics.json"), JSON.stringify(metrics, null, 2) + "\n");

  const manifest = {
    runId: `m6-matrix/${caseDef.id}`,
    startedAt,
    finishedAt: new Date().toISOString(),
    gitCommit: gitCommit(),
    inputs: {
      "e2e/m6/fixture.mjs": fileSha("e2e/m6/fixture.mjs"),
      "e2e/m6/fake-server.mjs": fileSha("e2e/m6/fake-server.mjs"),
      "e2e/m6/capture.mjs": fileSha("e2e/m6/capture.mjs"),
      "e2e/m6/compare.mjs": fileSha("e2e/m6/compare.mjs"),
      "e2e/m6/matrix.mjs": fileSha("e2e/m6/matrix.mjs"),
      "e2e/m6/pngcodec.mjs": fileSha("e2e/m6/pngcodec.mjs"),
      "browser/web/dist/main.js": fileSha("browser/web/dist/main.js"),
    },
    config,
  };
  fs.writeFileSync(path.join(dir, "manifest.json"), JSON.stringify(manifest, null, 2) + "\n");
  fs.writeFileSync(path.join(dir, "paths.json"), JSON.stringify({
    originalLegacy: "original-legacy.png",
    originalRewrite: "original-rewrite.png",
    sideBySide: "side-by-side.png",
    diff: "diff.png",
    metrics: "metrics.json",
    manifest: "manifest.json",
    fixture: "fixture.json",
  }, null, 2) + "\n");

  let status = "completed";
  if (skipped && !stepError && failed.length === 0) {
    // A side requires fake-server support the (J-owned) fake does not
    // expose: recorded as its OWN status — never counted as a pass.
    status = "skipped-unsupported";
  } else if (stepError || failed.length > 0) {
    status = "failed";
  }
  if (status === "failed") {
    fs.writeFileSync(path.join(dir, "failure.json"), JSON.stringify({
      caseId: caseDef.id,
      scenario: caseDef.scenario,
      failedAssertions: failed,
      legacyError: legacy?.ok ? null : { phase: legacy?.phase, error: legacy?.error, health: legacy?.health ?? null, diagnosticPng: legacy?.diagnosticBuffer ? `diagnostic-legacy.png` : null },
      rewriteError: rewrite?.ok ? null : { phase: rewrite?.phase, error: rewrite?.error, health: rewrite?.health ?? null, diagnosticPng: rewrite?.diagnosticBuffer ? `diagnostic-rewrite.png` : null },
      preservedSides: [legacy?.buffer ? "legacy" : null, rewrite?.buffer ? "rewrite" : null].filter(Boolean),
    }, null, 2) + "\n");
  }
  return {
    id: caseDef.id, scenario: caseDef.scenario, theme, zoomPct: caseDef.zoomPct ?? null,
    status, dir: path.relative(REPO_ROOT, dir),
    assertionsFailed: failed.length, skippedReasons: skipReasons,
  };
}

/**
 * A9 serialization safety: NEVER advance to the next case while a previous
 * runCase still holds a browser. The deadline races for REPORTING only — on
 * expiry we record the case as aborted/missing and then AWAIT the pending
 * runCase so its `finally` blocks close contexts/servers before we return.
 * Returns { entry, timedOut }.
 */
async function runCaseBounded(caseDef, args, ms) {
  let timedOut = false;
  const pending = runCase(caseDef, args).catch((err) => ({
    id: caseDef.id, scenario: caseDef.scenario, theme: caseDef.theme ?? "forest",
    zoomPct: caseDef.zoomPct ?? null, status: "failed", dir: null,
    assertionsFailed: null, skippedReasons: [`harness error: ${String(err?.message ?? err)}`],
  }));
  let timer = null;
  const deadline = new Promise((resolve) => { timer = setTimeout(() => resolve(true), ms); });
  const settled = await Promise.race([pending.then((e) => ({ e, raced: true })), deadline.then(() => ({ e: null, raced: false }))]);
  clearTimeout(timer);
  if (settled.raced) return { entry: settled.e, timedOut: false };
  timedOut = true;
  // Deadline hit: WAIT for the pending run to settle (its finally closes the
  // browsers/server) before returning — no orphaned browser may overlap the
  // next case.
  try { await pending; } catch { /* settle observed; entry already aborted */ }
  return {
    timedOut,
    entry: {
      id: caseDef.id, scenario: caseDef.scenario, theme: caseDef.theme ?? "forest",
      zoomPct: caseDef.zoomPct ?? null, status: "failed", dir: null,
      assertionsFailed: null,
      skippedReasons: [`aborted: case timeout (${ms}ms); pending run awaited to close before advance`],
    },
  };
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const cases = caseList(args);
  if (cases.length === 0) throw new Error("no cases selected");
  const stamp = utcStamp();
  const root = createFreshEvidenceDir(args.root ?? path.join(VERIFICATION_ROOT, `m6-matrix-${stamp}`), "--root");
  const runArgs = { ...args, root };
  const summary = {
    runRoot: path.relative(REPO_ROOT, root),
    startedAt: new Date().toISOString(),
    seed: args.seed,
    cases: [],
    counts: { completed: 0, failed: 0, skippedUnsupported: 0, missing: 0 },
  };
  // SERIALIZED: one case at a time, one browser pair at a time (each side
  // opens and closes its own context before the next side/case starts).
  // On a case timeout the pending run is AWAITED to close first, then the
  // remainder is recorded as MISSING (never a pass) and the run breaks.
  for (let ci = 0; ci < cases.length; ci++) {
    const caseDef = cases[ci];
    const { entry, timedOut } = await runCaseBounded(caseDef, runArgs, CASE_TIMEOUT_MS);
    summary.cases.push(entry);
    if (entry.status === "completed") summary.counts.completed++;
    else if (entry.status === "skipped-unsupported") summary.counts.skippedUnsupported++;
    else if (entry.status === "missing") summary.counts.missing++;
    else summary.counts.failed++;
    console.log(`[m6-matrix] ${entry.id}: ${entry.status}${entry.dir ? ` -> ${entry.dir}` : ""}`);
    if (timedOut) {
      for (const rest of cases.slice(ci + 1)) {
        summary.cases.push({
          id: rest.id, scenario: rest.scenario, theme: rest.theme ?? "forest",
          zoomPct: rest.zoomPct ?? null, status: "missing", dir: null,
          assertionsFailed: null,
          skippedReasons: ["not run: previous case aborted at timeout; serialization guard held (no parallel browsers)"],
        });
        summary.counts.missing++;
      }
      break;
    }
  }
  summary.finishedAt = new Date().toISOString();
  fs.writeFileSync(path.join(root, "summary.json"), JSON.stringify(summary, null, 2) + "\n");
  console.log(`[m6-matrix] summary -> ${path.join(summary.runRoot, "summary.json")} ` +
    `(completed=${summary.counts.completed} failed=${summary.counts.failed} ` +
    `skipped=${summary.counts.skippedUnsupported} missing=${summary.counts.missing})`);
  if (summary.counts.failed > 0 || summary.counts.missing > 0 || summary.counts.skippedUnsupported > 0) process.exitCode = 1;
}

// Direct-execution guard: importing matrix.mjs (e.g. from tests) must NOT
// start a matrix run.
const isDirectRun = process.argv[1] &&
  path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isDirectRun) {
  main().catch((err) => {
    console.error("[m6-matrix] fatal:", err?.message ?? err);
    process.exitCode = 2;
  });
}

export { runCase, caseList, parseArgs };