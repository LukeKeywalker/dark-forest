// DarkForest M7 [M7-RESTORE-FOLDS] — REAL browser INPUT regression for the
// restored fold controls (e2e/m7/fold-inputs.mjs). Owner: THIS FILE ONLY.
// The sibling executor owns e2e/m7/folds.mjs (the m7-folds case module, the
// 9 literal recorder.record ids, runner registration) — this module is the
// input-regression HELPER it dynamically imports:
//
//   import { exerciseFoldInputs } from "./fold-inputs.mjs";
//   const { zoomTouch, keys, reduced } = await exerciseFoldInputs({
//     browser, server, contexts, runDir, rootId,  // rootId = fixture.selectedId
//   });
//   // -> { zoomTouch: {ok, detail}, keys: {ok, detail}, reduced: {ok, detail} }
//
// INTEGRATION REQUEST (sibling folds.mjs): dynamic-import THIS module at
// dispatch (never gate startup), call exerciseFoldInputs with the frozen
// signature above AFTER the M6 REAL fixture (e2e/m6/real-fixture.mjs) is
// ingested (63 fixture nodes + 7 stock rows; #filter-summary "70 runs") —
// the fixture arrives via the registration-owned ordering, this module only
// WAITS for it (bounded) and derives the root's descendant set from the
// canonical fixture facts. Map the three verdicts onto the m7-fold-zoom-touch /
// m7-fold-keys / m7-fold-reduced ids with literal recorder.record calls.
//
// WHAT IS REAL HERE (no mocks, no forced state, no hidden test modes):
//   - the REAL fresh demo surface: browser.newContext with NO cookie (the
//     demo has no cookie path and no shared login — [M5-DEMO-CREATOR]
//     decision 1), the REAL Laminar picker at /dark-forest/demo
//     (data-testid="demo-account"; the initial card carries the UNSELECTED
//     placeholder option data-testid="demo-account-placeholder" so the first
//     choice is an ACTUAL change event), the REAL binding exchange + demo WS
//     performed BY the page (this module never touches the binding token:
//     no request interception, no storage scan, no credentials of any kind —
//     only a boolean "no cookie written" fact);
//   - the REAL painted GL fold triangles: ProgressiveScene publishes the
//     per-frame fold hit rects on window.__dfM6Folds (id/x/y/w/h in canvas
//     CSS px — M6Window pushes the EFFECTIVE coarse footprint via
//     M6GraphLayout.foldHitFootprint), cards on window.__dfHits. The hit
//     probe locates the triangle centre ONCE; both toggle clicks use the
//     SAME coordinates (never reacquired per click) — that is the regression
//     under test (the M7 fold anchor must keep the parent card, hence the
//     triangle, painted at the SAME spot across a fold->unfold cycle).
//   - the REAL slider (input[data-action="zoom-slider"], RAW 0..1000 step 1,
//     piecewise percent map per M7Zoom.scala) driven by REAL pointer drag
//     (desktop mouse / mobile CDP touch) for the 65% -> 35% descent; the
//     camera must AGREE with the raw value at the landing (pixel-justified
//     tolerance, adaptive.mjs discipline);
//   - the REAL list-view keyboard tree (ForestApp onBandListKeyDown, M4-U4
//     ARIA treeview convention: Left COLLAPSES an expanded foldable branch,
//     Right OPENS a collapsed one) and the REAL per-row fold button
//     (button.control.fold[data-action="fold"]) driven by REAL focused
//     keyboard Enter/Space presses — never a scripted click on a hidden
//     element;
//   - the REAL prefers-reduced-motion path: a reducedMotion:"reduce" context
//     (data-motion probe "reduced"; M6Window.draw skips the fold rAF track
//     entirely — the ORIGINAL forest.js `!reduceForestMotion.matches`
//     contract), sampled frame-by-frame for NO intermediate movement, NO
//     lingering retire paint and NO errors.
//
// SOURCE CONTRACT READ (static, this slot): darkforest/web/static/js/
// forest.js (the ORIGINAL: paintedBranches/foldAnchorId draw block, fold
// g[role=button] with transparent hit rect + fold-face polygon, fold.onkeydown
// Enter/Space -> fold.onclick, reduceForestMotion bypass), the Scala RESTORED
// surface (browser/src/main/scala/darkforest/browser/ForestApp.scala
// toggleFold/beginFold anchor + onBandListKeyDown + foldButton +
// progressivePicking hitTestFold-first; M6Window beginFold/animating/
// reducedMotion; M7FoldMotion 390/290ms tracks; M7Zoom piecewise slider;
// ProgressiveScene publishFoldHits/__dfM6Folds; M6GraphLayout
// foldHitFootprint coarse 44/zoom), e2e/harness/demo.mjs (picker selectors +
// no-cookie convention), e2e/harness/browser.mjs, e2e/harness/m2.mjs
// (settleCamera/wheelAt/domRowIds), e2e/m7/adaptive.mjs + adaptive-pixels.mjs
// (slider/touch/parseHits/ANCHOR_BUDGET_PX discipline), e2e/m6/real-fixture.mjs
// (canonical 63-node facts; selectedId = canvas:<oak uuid>, 5 direct leaf
// children + 2 grandchildren under session:r1-s3) and the REAL M6 decisions
// in docs/milestones/m6.md — [M6-REAL-FINAL-20261226] ACCEPTED status; the
// r16 table is SUPERSEDED historical synthetic evidence, so every fact here
// is re-measured live, never quoted from r16.
//
// SANDBOX / HONESTY: loopback + synthetic only; run-owned evidence under
// runDir ONLY (screenshots + fold-inputs-summary.json); every wait bounded
// and deterministic (observable state polls, no fixed sleeps beyond the
// bounded sampling intervals); failures record RED with their measurements
// (never aborted, never skipped, never a silent degrade, no false positives);
// global deadline 76s (< 80s assignment cap) — every wait is
// min(phase slice, remaining), and a phase that cannot run records an honest
// RED deadline fact. NO execution of this file happens in the authoring slot;
// the first live run belongs to the coordinator's exclusive M7-Impeccable
// slot. This module NEVER throws for case-level findings (verdicts only);
// only missing required parameters throw (registration contract).

import fs from "node:fs";
import path from "node:path";
import { waitUntil } from "../harness/browser.mjs";
import { domRowIds, settleCamera, wheelAt } from "../harness/m2.mjs";
import {
  ANCHOR_BUDGET_PX,
  rawToPercent, percentToRaw,
  sliderXForPct, sliderXForRaw, sliderPctForX, pctPerPxAt,
  enableTouch, touchDrag,
} from "./adaptive-pixels.mjs";

export const FOLD_INPUTS_MODULE = "fold-inputs";
// The three verdict keys (frozen sibling contract — map onto the
// m7-fold-zoom-touch / m7-fold-keys / m7-fold-reduced ids).
export const FOLD_INPUTS_VERDICTS = Object.freeze(["zoomTouch", "keys", "reduced"]);

const SLIDER_SELECTOR = 'input[data-action="zoom-slider"]';
const LIST_VIEW_SELECTOR = 'button[data-action="list-view"]';
const FIXED_FIXTURE_SUMMARY = 70; // 63 shared fixture nodes + 7 stock rows
const HARD_MS = 76000; // global deadline (< 80s assignment cap)
// The fold animation (M7FoldMotion): retained/entering 390ms, exiting 290ms
// plus the stagger cascade — settle budgets below cover the track PLUS the
// fold refetch round-trip with margin; reduced motion skips it entirely.
const FOLD_SETTLE_MS = 6000;
const DRIFT_BUDGET_PX = ANCHOR_BUDGET_PX; // 2.0 — the frozen anchor budget
const INSTANT_POS_TOL_PX = 0.5; // reduced-motion: no intermediate movement
const m7fiErr = (msg) => new Error(`fold-inputs: ${msg}`);
const clip = (s, n = 220) => String(s ?? "").slice(0, n);

function safeId(value) {
  const s = String(value ?? "");
  if (!/^[A-Za-z0-9:._-]{1,128}$/.test(s)) throw m7fiErr(`unsafe id rejected: ${clip(s, 40)}`);
  return s;
}

// ---------------------------------------------------------------------------
// Deadline bookkeeping: every wait is min(its slice, remaining); an exhausted
// deadline records an honest RED fact instead of running unbounded work.
// ---------------------------------------------------------------------------
function makeClock() {
  const t0 = Date.now();
  return {
    elapsed: () => Date.now() - t0,
    remainingMs: () => Math.max(0, HARD_MS - (Date.now() - t0)),
    // A usable wait timeout: at most the slice, never past the deadline
    // (minus a 300ms closing margin for the summary write). Past the
    // deadline the floor is 1ms — NEVER 0 (Playwright reads timeout:0 as
    // "no timeout"): every wait fails fast and the phase unwinds with an
    // honest RED fact instead of hanging.
    tFor: (capMs) => Math.max(1, Math.min(capMs, HARD_MS - (Date.now() - t0) - 300)),
    hit: () => HARD_MS - (Date.now() - t0) <= 300,
  };
}

// Bounded poll over observable state — adaptive.mjs boundedWait discipline
// (waitUntil wrapped into an ok/value/error result; never throws).
async function boundedPoll(fn, description, { timeoutMs = 8000, pollMs = 100 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (err) {
    return { ok: false, error: clip(err?.message ?? err) };
  }
}

// ---------------------------------------------------------------------------
// Verdict accumulator: many strong observations per phase, ONE honest verdict.
// A phase that never ran is RED (never a silent pass); details are bounded.
// ---------------------------------------------------------------------------
function makeVerdicts() {
  const state = {
    zoomTouch: { ran: false, ok: true, parts: [] },
    keys: { ran: false, ok: true, parts: [] },
    reduced: { ran: false, ok: true, parts: [] },
  };
  return {
    note(phase, ok, detail) {
      if (!state[phase]) throw m7fiErr(`unknown verdict phase: ${phase}`);
      state[phase].ok = state[phase].ok && !!ok;
      state[phase].parts.push(`${ok ? "OK" : "FAIL"} ${clip(detail, 900)}`);
    },
    finalize() {
      const out = {};
      for (const key of FOLD_INPUTS_VERDICTS) {
        const s = state[key];
        const ran = s.ran || s.parts.length > 0;
        out[key] = {
          ok: ran ? s.ok : false,
          detail: ran
            ? s.parts.join(" | ").slice(0, 1600)
            : "FAIL phase did not run (prerequisite failure or global deadline)",
        };
      }
      return out;
    },
    state,
  };
}

// Screenshots (bounded names, runDir/screenshots only — sanitized labels).
function makeShots(runDir) {
  const dir = path.join(runDir, "screenshots");
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  let n = 0;
  return async function shot(page, label) {
    n += 1;
    const name = `m7fi-${String(n).padStart(2, "0")}-${safeId(label)}.png`;
    try {
      const buf = await page.screenshot({ fullPage: false });
      fs.writeFileSync(path.join(dir, name), buf);
      return name;
    } catch (err) {
      return `screenshot ${name} unavailable: ${clip(err?.message ?? err, 80)}`;
    }
  };
}

// Per-page error collectors: pageerror (uncaught exceptions) gate every
// verdict; console "error" entries are recorded for every phase and additionally
// gate the reduced phase ("no errors"). Bounded text only — never bodies.
function attachErrors(page, bucket) {
  page.on("pageerror", (err) => {
    bucket.pageErrors.push(clip(err?.message ?? err, 200));
  });
  page.on("console", (msg) => {
    if (msg.type() === "error") bucket.consoleErrors.push(clip(msg.text(), 200));
  });
}
function errorDelta(bucket, before) {
  return {
    pageErrors: bucket.pageErrors.slice(before.pageErrors),
    consoleErrors: bucket.consoleErrors.slice(before.consoleErrors),
  };
}

// ---------------------------------------------------------------------------
// Page probes (read-only DOM/GL metadata — no script state writes).
// ---------------------------------------------------------------------------

// ONE evaluate per sample: the progressive region probes (data-folds,
// data-motion, camera) + BOTH published GL namespaces (__dfHits cards,
// __dfM6Folds fold footprints — canvas CSS px). Bounded, no secrets.
async function graphState(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-region='progressive']");
    const d = el ? el.dataset : {};
    const num = (v) => (v === undefined || v === null || v === "" ? null : Number(v));
    let hits = [];
    let foldRects = [];
    try { hits = JSON.parse(window.__dfHits ?? "[]"); } catch { hits = []; }
    try { foldRects = JSON.parse(window.__dfM6Folds ?? "[]"); } catch { foldRects = []; }
    return {
      regionFound: !!el,
      foldsAttr: d.folds ?? null,
      motion: d.motion ?? null,
      stage: d.stage ?? null,
      scale: num(d.cameraScale),
      worldTop: num(d.worldTop),
      cameraX: num(d.cameraX),
      cameraY: num(d.cameraY),
      hits: Array.isArray(hits) ? hits : [],
      foldRects: Array.isArray(foldRects) ? foldRects : [],
    };
  });
}

function hitMap(hits) {
  const out = new Map();
  for (const h of hits ?? []) {
    if (h && typeof h.id === "string") out.set(h.id, h);
  }
  return out;
}

function foldMap(foldRects) {
  const out = new Map();
  for (const f of foldRects ?? []) {
    if (f && typeof f.id === "string") out.set(f.id, f);
  }
  return out;
}

// #filter-summary run count (m6real/adaptive summaryCount discipline).
async function summaryCount(page) {
  return page.evaluate(() => {
    const text = document.querySelector("#filter-summary")?.textContent ?? "";
    const m = /^(\d+) runs/.exec(text.trim());
    return m !== null ? Number(m[1]) : null;
  });
}

// Selected row ids (real DOM state — data-selected="true" on tree rows).
async function selectionIds(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")]
      .filter((el) => el.getAttribute("data-selected") === "true")
      .map((el) => el.getAttribute("data-m2-id")));
}

// The REAL canvas rect (ForestCameraInput/picking use the drawing surface).
async function canvasBox(page) {
  return page.evaluate(() => {
    const el = document.querySelector("canvas.progressive-canvas")
      || document.querySelector("[data-region='progressive'] canvas");
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return { left: r.left, top: r.top, width: r.width, height: r.height };
  });
}

// The REAL slider contract probe (adaptive.mjs sliderProbe, compact): native
// input[data-action=zoom-slider], RAW min/max/step, thumb width (18 fine /
// 28 coarse) for the real-track geometry.
async function sliderProbe(page) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return { present: false };
    const r = el.getBoundingClientRect();
    const coarse = window.matchMedia("(pointer: coarse)").matches;
    return {
      present: true,
      tag: el.tagName,
      type: el.getAttribute("type"),
      dataAction: el.getAttribute("data-action"),
      min: Number(el.min),
      max: Number(el.max),
      step: Number(el.step),
      value: Number(el.value),
      ariaValueText: el.getAttribute("aria-valuetext"),
      visible: r.width > 0 && r.height > 0 && !el.hasAttribute("hidden"),
      rect: { x: r.x, y: r.y, w: r.width, h: r.height },
      thumbPx: coarse ? 28 : 18,
      coarsePointer: coarse,
    };
  }, SLIDER_SELECTOR);
}

async function sliderGeo(page) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    const r = el.getBoundingClientRect();
    const coarse = window.matchMedia("(pointer: coarse)").matches;
    return {
      left: r.left, width: r.width,
      min: Number(el.min), max: Number(el.max), step: Number(el.step),
      value: Number(el.value),
      thumbPx: coarse ? 28 : 18,
    };
  }, SLIDER_SELECTOR);
}

// The #zoom-level readout as a percent number.
async function readoutPct(page) {
  return page.evaluate(() => {
    const out = document.querySelector("#zoom-level");
    if (!out) return null;
    const m = /^(\d+)%$/.exec((out.textContent ?? "").trim());
    return m !== null ? Number(m[1]) : null;
  });
}

// ---------------------------------------------------------------------------
// Surface helpers: graph-ready wait (list closed through the REAL toggle),
// fold-settle waits, real slider drags, the demo picker bind.
// ---------------------------------------------------------------------------

// Graph surface ready: if the list-view toggle is PRESSED, drive it closed
// through the REAL control; then require published variant-3 graph cards
// (adaptive closeListAndAwaitGraph discipline — a fabricated state is
// never accepted, a failed close/wait is a bounded fact).
async function ensureGraphSurface(page, clock, { timeoutMs = 10000 } = {}) {
  const toggle = page.locator(LIST_VIEW_SELECTOR);
  let pressed = null;
  try {
    pressed = await toggle.getAttribute("aria-pressed", { timeout: clock.tFor(1500) });
  } catch { pressed = null; }
  if (pressed === "true") {
    try {
      await toggle.click();
      await page.waitForFunction(
        (sel) => {
          const el = document.querySelector(sel);
          return !!el && el.getAttribute("aria-pressed") === "false";
        },
        LIST_VIEW_SELECTOR, { timeout: clock.tFor(timeoutMs) });
    } catch { /* fail-closed: the graph wait below decides */ }
  }
  const graph = await boundedPoll(async () => {
    const st = await graphState(page);
    const variant3 = st.hits.filter((h) => h && h.variant === 3);
    return variant3.length > 0 ? variant3.length : false;
  }, "graph surface: __dfHits variant-3 cards", { timeoutMs: clock.tFor(timeoutMs), pollMs: 120 });
  return { listWasClosedByDefault: pressed !== "true", graphOk: graph.ok,
    graphCards: graph.ok ? graph.value : 0, error: graph.ok ? null : graph.error };
}

// The REAL list-view toggle open (browser.mjs ensureListViewOpen discipline:
// the control ALWAYS wins; aria-pressed="true" REQUIRED before row waits).
async function openListView(page, clock, { timeoutMs = 10000 } = {}) {
  const toggle = page.locator(LIST_VIEW_SELECTOR);
  await toggle.waitFor({ state: "visible", timeout: clock.tFor(timeoutMs) });
  if ((await toggle.getAttribute("aria-pressed")) !== "true") await toggle.click();
  await page.waitForFunction(
    (sel) => {
      const el = document.querySelector(sel);
      return !!el && el.getAttribute("aria-pressed") === "true";
    },
    LIST_VIEW_SELECTOR, { timeout: clock.tFor(timeoutMs) });
  return true;
}

// Fold-settle wait: the region data-folds attribute equals the expected
// count AND the card namespace reflects the fold (descendants absent STRICTLY
// — a folded subtree is never drawn — and present per presentMode: "all"
// or "any"; the band list and the graph hit rects are BOTH virtualized to
// the visible range, so strict ALL-PRESENT could false-fail on viewport
// clipping — the unfold side uses "any" plus the exact data-folds identity)
// AND the camera probe is stable (settleCamera). Deterministic
// observable-state polls only — never a fixed sleep.
async function settleFoldState(page, clock, { folds, absentIds = [], presentIds = [], presentMode = "all", timeoutMs = FOLD_SETTLE_MS }) {
  const stateWait = await boundedPoll(async () => {
    const st = await graphState(page);
    if (String(st.foldsAttr) !== String(folds)) return false;
    const ids = new Set(st.hits.map((h) => h?.id));
    for (const id of absentIds) if (ids.has(id)) return false;
    if (presentMode === "any") {
      if (presentIds.length && !presentIds.some((id) => ids.has(id))) return false;
    } else {
      for (const id of presentIds) if (!ids.has(id)) return false;
    }
    return true;
  }, `fold state data-folds=${folds} absent=${absentIds.length} present=${presentIds.length}(${presentMode})`,
    { timeoutMs: clock.tFor(timeoutMs), pollMs: 90 });
  if (!stateWait.ok) return { ok: false, error: stateWait.error, camera: null };
  try {
    const cam = await settleCamera(page, { timeoutMs: clock.tFor(5000), pollMs: 100 });
    return { ok: true, camera: cam, error: null };
  } catch (err) {
    return { ok: false, error: clip(err?.message ?? err), camera: null };
  }
}

// REAL desktop slider drag: grab the thumb WHERE IT ACTUALLY IS (live raw
// value), move in real pixel steps, land on the piecewise percent target;
// the landing is pixel-justified (native step-1 snap) and the CAMERA must
// agree. Returns the measured facts; never throws for a miss.
async function dragSliderToPct(page, clock, targetPct, { steps = 6 } = {}) {
  const geo0 = await sliderGeo(page);
  if (!geo0 || !geo0.width) return { ok: false, error: "slider absent" };
  const y = await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    const r = el.getBoundingClientRect();
    return r.y + r.height / 2;
  }, SLIDER_SELECTOR);
  const startX = sliderXForRaw(geo0, geo0.value);
  const endX = sliderXForPct(geo0, targetPct);
  if (startX === null || endX === null) return { ok: false, error: "slider geometry unusable" };
  await page.mouse.move(startX, y);
  await page.mouse.down();
  for (let i = 1; i <= steps; i += 1) {
    await page.mouse.move(startX + (endX - startX) * (i / steps), y);
  }
  await page.mouse.up();
  await page.waitForTimeout(200); // bounded camera-publish + slider-sync window (adaptive release precedent)
  const after = await sliderProbe(page);
  const st = await graphState(page);
  const expRaw = Math.round(percentToRaw(targetPct));
  // PRECISION CONTRACT (coordinator fix): the landing is pixel-justified —
  // the browser snaps the pointer x to a raw integer, so the landing x may
  // sit within ~1 CSS px of the modelled thumb centre: the camera percent
  // must match the pixel-justified expectation AND the target within ONE
  // px of travel (pctPerPxAt). The CAMERA<->RAW SYNCHRONIZATION is EXACT —
  // the camera must equal rawToPercent(the ACTUAL slider raw value) to
  // float epsilon, with NO tolerance.
  const tol1px = pctPerPxAt(geo0, targetPct) ?? 0.25;
  const camPct = st.scale === null ? null : st.scale * 100;
  const expPct = sliderPctForX(geo0, endX);
  const rawLanded = after.present && Number.isFinite(after.value);
  const landingOk = rawLanded && camPct !== null && expPct !== null
    && Math.abs(camPct - expPct) <= tol1px
    && Math.abs(camPct - targetPct) <= tol1px;
  const syncExact = rawLanded && camPct !== null
    && Math.abs(camPct - rawToPercent(after.value)) <= 1e-6;
  const readout = await readoutPct(page);
  const readoutOk = readout === targetPct;
  return {
    ok: landingOk && syncExact && readoutOk,
    error: null,
    facts: {
      targetPct, rawBefore: geo0.value, rawAfter: after.present ? after.value : null,
      expectedRaw: expRaw, cameraPct: camPct, expectedPctFromX: expPct,
      landingTol1pxPct: tol1px, syncExactEpsilon: 1e-6,
      landingOk, syncExact, readoutOk,
      readoutPct: readout, ariaValueText: after.present ? after.ariaValueText : null,
    },
  };
}

// ---------------------------------------------------------------------------
// The REAL demo bind: fresh context WITHOUT any cookie, the REAL picker,
// the REAL ana choice, the REAL page-performed exchange/bind (this module
// never sees the binding token). Returns the bound page + picker facts.
// ---------------------------------------------------------------------------
async function bindDemoAna(browser, contexts, server, clock, errors, label, { timeoutMs = 14000, shotFn = null } = {}) {
  const context = await browser.newContext({
    viewport: { width: 1280, height: 900 },
    deviceScaleFactor: 1,
    ...(label === "reduced" ? { reducedMotion: "reduce" } : {}),
    ...(label === "mobile"
      ? { viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true }
      : {}),
  });
  contexts.push(context); // cleanup is the caller's (frozen signature)
  // Bound EVERY implicit locator/action wait in this context (Playwright
  // defaults to 30s) — the global deadline must never be breached by an
  // actionability wait.
  context.setDefaultTimeout(8000);
  context.setDefaultNavigationTimeout(15000);
  const page = await context.newPage();
  attachErrors(page, errors);
  const t = clock.tFor(timeoutMs);
  await page.goto(`${server.origin}/dark-forest/demo`, { waitUntil: "domcontentloaded", timeout: t });
  await page.waitForSelector('[data-testid="demo-account"]', { timeout: t });
  // The initial card carries the UNSELECTED placeholder (first choice is an
  // ACTUAL change event — browser/Demo.scala renderPicker).
  const placeholder = await page.evaluate(() => {
    const o = document.querySelector('[data-testid="demo-account-placeholder"]');
    return o ? o.value === "" : false;
  });
  if (shotFn) await shotFn(page, "demo-picker").catch(() => {});
  try {
    await page.selectOption('[data-testid="demo-account"]', "ana");
  } catch { /* the synchronous handler may begin the reload under the select;
    the app-live waits below are the authority */ }
  await page.waitForSelector('[data-region="progressive"]', { timeout: t });
  await page.waitForSelector('[data-connection="connected"]', { timeout: t });
  await page.waitForFunction(
    () => document.querySelectorAll("[data-m2-id]").length > 0,
    undefined, { timeout: t });
  // The picker PERSISTS as the top bar reflecting the CURRENT account.
  const bar = await page.evaluate(() => {
    const barEl = document.querySelector(".df-demo-bar");
    const sel = barEl ? barEl.querySelector('[data-testid="demo-account"]') : null;
    return {
      barPresent: !!barEl,
      value: sel ? sel.value : null,
      placeholderAbsent: sel ? ![...sel.options].some((o) => o.value === "") : false,
    };
  });
  // The demo path writes NO cookie (boolean only — never a value).
  const cookieEmpty = await page.evaluate(() => document.cookie.length === 0);
  return { page, context, placeholder, bar, cookieEmpty };
}

// The canonical fixture facts (dynamic import — a pending module never gates
// startup; absence is a recorded fact, never an abort). Descendant closure of
// rootId drives every child-absence/presence check.
async function loadFixtureFacts() {
  const facts = { available: false, selectedId: null, descendantIds: [], error: null };
  try {
    const mod = await import("../m6/real-fixture.mjs");
    if (typeof mod.buildRealFixture !== "function") {
      facts.error = "buildRealFixture export missing";
      return facts;
    }
    const fixture = mod.buildRealFixture({});
    facts.selectedId = fixture.selectedId ?? null;
    const nodes = Array.isArray(fixture.nodes) ? fixture.nodes : [];
    const childrenOf = new Map();
    for (const n of nodes) {
      if (n && n.parent) {
        if (!childrenOf.has(n.parent)) childrenOf.set(n.parent, []);
        childrenOf.get(n.parent).push(n.id);
      }
    }
    const closure = [];
    const queue = [facts.selectedId];
    const seen = new Set(queue);
    while (queue.length) {
      const id = queue.shift();
      for (const kid of childrenOf.get(id) ?? []) {
        closure.push(kid);
        if (!seen.has(kid)) { seen.add(kid); queue.push(kid); }
      }
    }
    facts.descendantIds = closure;
    facts.available = true;
  } catch (err) {
    facts.error = clip(err?.message ?? err);
  }
  return facts;
}

// Unfold settle with POSITIVE PROOF that survives horizontally-offscreen
// children (coordinator fix): the exact data-folds identity AND either
//   (a) GL proof — any descendant card published in __dfHits, or
//   (b) DOM/WS-fed proof — the root row's aria-expanded="true" with
//       descendant rows mounted in the accessible-list DOM (the band list
//       stays bound while hidden; the rows ride the WS-fed projection),
// so a mobile layout whose first child x exceeds the canvas width (all
// children horizontally offscreen) is NEVER a false RED. The proof path
// used is recorded.
async function settleUnfold(page, clock, { rootId, descendantIds, folds, timeoutMs = FOLD_SETTLE_MS }) {
  const stateWait = await boundedPoll(async () => {
    const st = await graphState(page);
    if (String(st.foldsAttr) !== String(folds)) return false;
    const ids = new Set(st.hits.map((h) => h?.id));
    if (descendantIds.some((id) => ids.has(id))) return { proof: "gl-any" };
    if (!descendantIds.length) return { proof: "gl-empty-fixture" };
    const dom = await rowFoldFacts(page, rootId, descendantIds);
    if (dom.rowFound && dom.expanded === "true" && dom.descendantRowsMounted > 0) {
      return { proof: `dom-row(aria-expanded=true,rows=${dom.descendantRowsMounted})` };
    }
    return false;
  }, `unfold data-folds=${folds} + positive proof (gl-any or dom-row)`,
    { timeoutMs: clock.tFor(timeoutMs), pollMs: 90 });
  if (!stateWait.ok) return { ok: false, error: stateWait.error, proof: null };
  try {
    await settleCamera(page, { timeoutMs: clock.tFor(5000), pollMs: 100 });
    return { ok: true, error: null, proof: stateWait.value.proof };
  } catch (err) {
    return { ok: false, error: clip(err?.message ?? err), proof: stateWait.value.proof };
  }
}

// ONE full same-point fold cycle at the CURRENT zoom (coordinator fix: the
// 65% level receives the full cycle too, not just the drag landing). The
// hit probe locates the painted triangle centre ONCE; BOTH clicks use the
// IDENTICAL coordinate (never reacquired per click). Measures the <=2px
// parent drift in BOTH directions against the original painted position,
// the triangle-centre delta (the same-coordinate proof) and the selection
// invariance. unfold proof via settleUnfold (gl-any or dom-row).
async function samePointFoldCycle(page, clock, rootId, descendantIds, label) {
  const box = await canvasBox(page);
  const st0 = await graphState(page);
  const fold0 = foldMap(st0.foldRects).get(rootId);
  const card0 = hitMap(st0.hits).get(rootId);
  if (!box || !fold0 || !card0) {
    return { ok: false,
      facts: `hit probe @${label}: box=${!!box} foldRect=${fold0 ? "found" : "ABSENT"} ` +
        `card=${card0 ? "found" : "ABSENT"} foldRects=${st0.foldRects.length} cards=${st0.hits.length} ` +
        `(rootId=${safeId(rootId)})`,
      measurements: null };
  }
  const cx = box.left + fold0.x + fold0.w / 2;
  const cy = box.top + fold0.y + fold0.h / 2;
  const baseline = { x: card0.x, y: card0.y, foldCx: fold0.x + fold0.w / 2, foldCy: fold0.y + fold0.h / 2 };
  const selBefore = await selectionIds(page);
  const foldsBefore = String(st0.foldsAttr);

  // CLICK 1 — fold at the probed coordinate.
  await page.mouse.click(cx, cy);
  const settle1 = await settleFoldState(page, clock, {
    folds: Number(foldsBefore) + 1, absentIds: descendantIds });
  // Folded-state painted geometry captured BEFORE click 2 (settled only).
  const stFolded = await graphState(page);
  const cardFolded = hitMap(stFolded.hits).get(rootId);

  // CLICK 2 — unfold at the IDENTICAL coordinate (no reacquire).
  await page.mouse.click(cx, cy);
  const settle2 = await settleUnfold(page, clock, {
    rootId, descendantIds, folds: Number(foldsBefore) });
  const stU = await graphState(page);
  const cardU = hitMap(stU.hits).get(rootId);
  const foldU = foldMap(stU.foldRects).get(rootId);

  const drift = (a, b) => (a && b ? Math.hypot(a.x - b.x, a.y - b.y) : null);
  const dFold = drift(cardFolded, { x: baseline.x, y: baseline.y });
  const dUnfold = drift(cardU, { x: baseline.x, y: baseline.y });
  const dCycle = drift(cardU, cardFolded);
  const foldCenterDelta = foldU ? Math.hypot(
    (foldU.x + foldU.w / 2) - baseline.foldCx, (foldU.y + foldU.h / 2) - baseline.foldCy) : null;
  const driftOk = dFold !== null && dUnfold !== null
    && dFold <= DRIFT_BUDGET_PX && dUnfold <= DRIFT_BUDGET_PX;
  const selAfter = await selectionIds(page);
  const noSelection = selBefore.length === 0 && selAfter.length === 0;
  const ok = settle1.ok && settle2.ok && driftOk && noSelection;
  return {
    ok,
    facts: `cycle@${label}: centre=(${cx.toFixed(1)},${cy.toFixed(1)}) ` +
      `fold=${settle1.ok ? "landed" : `UNMET ${settle1.error}`} ` +
      `unfold=${settle2.ok ? `landed(${settle2.proof})` : `UNMET ${settle2.error}`} ` +
      `drift foldDir=${dFold === null ? "?" : dFold.toFixed(2)} ` +
      `unfoldDir=${dUnfold === null ? "?" : dUnfold.toFixed(2)} ` +
      `cycle=${dCycle === null ? "?" : dCycle.toFixed(2)} ` +
      `triangleCentreDelta=${foldCenterDelta === null ? "?" : foldCenterDelta.toFixed(2)} ` +
      `budget=${DRIFT_BUDGET_PX}px ` +
      `selection before=${JSON.stringify(selBefore)} after=${JSON.stringify(selAfter)}`,
    measurements: { centre: { cx, cy }, foldDirectionPx: dFold, unfoldDirectionPx: dUnfold,
      cyclePx: dCycle, foldCenterDeltaPx: foldCenterDelta, budgetPx: DRIFT_BUDGET_PX,
      unfoldProof: settle2.proof, selectionBefore: selBefore, selectionAfter: selAfter },
  };
}

// ---------------------------------------------------------------------------
// PHASE zoomTouch (desktop part): REAL slider 65% -> 35% descent — and the
// FULL same-point fold cycle (probe once, identical-coordinate fold+unfold,
// <=2px parent drift in both directions, no unintended selection) runs at
// BOTH 65% and 35% (coordinator fix: 65% receives the full cycle too).
// ---------------------------------------------------------------------------
async function zoomTouchDesktop(page, clock, verdicts, evidence, rootId, descendantIds, shot) {
  const phaseStart = clock.elapsed();
  if (clock.hit()) {
    verdicts.state.zoomTouch.ran = true;
    verdicts.note("zoomTouch", false, "global deadline reached before the desktop zoom-touch phase — recorded RED, not run");
    return;
  }
  const before = { pageErrors: evidence.errors.pageErrors.length,
    consoleErrors: evidence.errors.consoleErrors.length };
  try {
    const graph = await ensureGraphSurface(page, clock);
    verdicts.state.zoomTouch.ran = true;
    verdicts.note("zoomTouch", graph.graphOk,
      `graph surface: listClosedByDefault=${graph.listWasClosedByDefault} ` +
      `variant3Cards=${graph.graphCards}${graph.error ? ` error=${graph.error}` : ""}`);
    if (!graph.graphOk) return;

    // Slider contract facts (the REAL control, RAW 0..1000 step 1).
    const slider = await sliderProbe(page);
    const contractOk = slider.present && slider.visible && slider.tag === "INPUT"
      && slider.type === "range" && slider.dataAction === "zoom-slider"
      && slider.min === 0 && slider.max === 1000 && slider.step === 1;
    verdicts.note("zoomTouch", contractOk,
      `slider contract: present=${slider.present} visible=${slider.visible} ` +
      `type=${slider.type ?? "?"} dataAction=${slider.dataAction ?? "?"} ` +
      `min=${slider.min ?? "?"} max=${slider.max ?? "?"} step=${slider.step ?? "?"} ` +
      `raw65=${Math.round(percentToRaw(65))} raw35=${Math.round(percentToRaw(35))}`);

    // --- NEGATIVE DRAG TESTS (coordinator, gate b9c2003f): independent
    // normal-motion REAL mouse gestures at the INITIAL fresh 100% camera,
    // BEFORE the slider descent. Gate finding: at 35% the lane right of the
    // triangle is only ~11 CSSpx wide (32 world px * 0.35) — the corridor
    // proof failed there (session:r1-s3 inside the swept box). At desktop
    // 100% the gap from the triangle centre (x=351) to the child lane left
    // (x=391) is ~40px, so the corridor geometry holds here. The pan restore
    // uses the REAL zoom Reset control (Camera.identity = scale 1, offsets 0)
    // — NEVER the inverse of a clamped/out-of-bounds pan (the gate's 250.8
    // CSSpx residual came from worldTop -718->160->0 clamping). Fault-
    // isolated; gated under zoomTouch; later phases start from the verified
    // identity camera.
    try {
      evidence.negativeDrags = {};
      const camOf = (st) => ({ worldTop: st.worldTop, cameraX: st.cameraX,
        cameraY: st.cameraY, scale: st.scale });
      const camEq = (a, b) => a.scale !== null && b.scale !== null
        && Math.abs((a.worldTop ?? 0) - (b.worldTop ?? 0)) <= 1e-6
        && Math.abs((a.cameraX ?? 0) - (b.cameraX ?? 0)) <= 1e-6
        && Math.abs((a.cameraY ?? 0) - (b.cameraY ?? 0)) <= 1e-6
        && Math.abs(a.scale - b.scale) <= 1e-9;

      const box0 = await canvasBox(page);
      const stN0 = await graphState(page);
      const foldN = foldMap(stN0.foldRects).get(rootId);
      if (!box0 || !foldN) {
        verdicts.note("zoomTouch", false,
          `negative drag probe @fresh 100%: box=${!!box0} rootFoldRect=${!!foldN} — SKIPPED (RED)`);
      } else {
        const cam0 = camOf(stN0);
        const triCx = foldN.x + foldN.w / 2; // canvas-CSS triangle centre
        const triCy = foldN.y + foldN.h / 2;
        const foldsBase = String(stN0.foldsAttr);
        const selBase = await selectionIds(page);

        // (1) Shift+drag MARQUEE: start in the FREE CORRIDOR 20px RIGHT and
        // 8px ABOVE the triangle centre, END OVER the actual triangle bbox
        // centre. Assert: no unintended fold (the post-marquee click must be
        // consumed even though it lands ON the triangle), no selection, no
        // camera movement (the marquee gesture suppresses the pan layer).
        const start = { x: box0.left + triCx + 20, y: box0.top + triCy - 8 };
        const end = { x: box0.left + triCx, y: box0.top + triCy };
        // Corridor proof FROM THE PUBLISHED CARD RECTS: the swept box must
        // contain NO card (at 100% the lane spans triangle-right..+48px).
        const loX = triCx - 0.5, hiX = triCx + 20.5;
        const loY = triCy - 8.5, hiY = triCy + 0.5;
        const inCorridor = stN0.hits.filter((h) => h && h.x < hiX && h.x + h.w > loX
          && h.y < hiY && h.y + h.h > loY).map((h) => h.id);
        if (inCorridor.length) {
          verdicts.note("zoomTouch", false,
            `negative marquee @100%: NO free corridor (cards in swept box: ` +
            `${clip(JSON.stringify(inCorridor), 120)}) — drag NOT run (RED)`);
        } else {
          await page.keyboard.down("Shift");
          await page.mouse.move(start.x, start.y);
          await page.mouse.down();
          for (let i = 1; i <= 6; i += 1) {
            await page.mouse.move(start.x + ((end.x - start.x) * i) / 6,
              start.y + ((end.y - start.y) * i) / 6);
            await page.waitForTimeout(16);
          }
          await page.mouse.up();
          await page.keyboard.up("Shift");
          await settleCamera(page, { timeoutMs: clock.tFor(3000), pollMs: 80 }).catch(() => {});
          await page.waitForTimeout(150);
          const stN1 = await graphState(page);
          const camN1 = camOf(stN1);
          const selN1 = await selectionIds(page);
          const noPan = camEq(cam0, camN1);
          const noFold = String(stN1.foldsAttr) === foldsBase;
          const noSel = JSON.stringify(selN1) === JSON.stringify(selBase);
          evidence.negativeDrags.marquee = { start, end, endOverTriangle: true,
            corridorEmpty: true, foldsBefore: foldsBase, foldsAfter: stN1.foldsAttr,
            worldTopBefore: cam0.worldTop, worldTopAfter: camN1.worldTop,
            noPan, noFold, noSel, selBefore: selBase, selAfter: selN1 };
          verdicts.note("zoomTouch", noPan && noFold && noSel,
            `negative Shift+drag marquee @fresh 100% (start 20px right/8px above ` +
            `triangle centre -> END OVER triangle bbox centre): ` +
            `no unintended fold=${noFold ? "yes" : `NO ${foldsBase}->${stN1.foldsAttr}`} ` +
            `NO-PAN=${noPan ? "camera unchanged" : `PAN LEAK worldTop ${cam0.worldTop}->${camN1.worldTop}`} ` +
            `selection ${JSON.stringify(selBase)}->${JSON.stringify(selN1)} ` +
            `no accidental activation=${noSel ? "yes" : "NO — RED"}`);
        }

        // (2) REAL PAN DRAG starting OVER the root triangle, moving UP 64
        // CSSpx (>40) at fresh 100%: worldTop 0 -> ~64 is IN BOUNDS (content
        // is ~8500 world px tall) — the camera must TRULY move; no fold, no
        // selection (a drag is not a click; GL fold toggles on click only).
        const boxP = await canvasBox(page);
        const stP0 = await graphState(page);
        const foldP = foldMap(stP0.foldRects).get(rootId);
        if (!boxP || !foldP) {
          verdicts.note("zoomTouch", false,
            `negative pan probe @fresh 100%: box=${!!boxP} rootFoldRect=${!!foldP} — SKIPPED (RED)`);
        } else {
          const sx = boxP.left + foldP.x + foldP.w / 2;
          const sy = boxP.top + foldP.y + foldP.h / 2;
          const camBefore = camOf(stP0);
          const foldsBefore = String(stP0.foldsAttr);
          const selBefore = await selectionIds(page);
          await page.mouse.move(sx, sy);
          await page.mouse.down();
          for (let i = 1; i <= 8; i += 1) {
            await page.mouse.move(sx, sy - (64 * i) / 8); // 64 CSSpx up (>40)
            await page.waitForTimeout(16);
          }
          await page.mouse.up();
          await settleCamera(page, { timeoutMs: clock.tFor(4000), pollMs: 90 }).catch(() => {});
          await page.waitForTimeout(150);
          const stP1 = await graphState(page);
          const camAfter = camOf(stP1);
          const dWorld = Math.abs((camAfter.worldTop ?? 0) - (camBefore.worldTop ?? 0));
          const dCssPx = dWorld * (camAfter.scale ?? 0);
          const moved = dCssPx >= 32; // 1:1 grab-pan of a 64px gesture, half-margin
          const foldsUnchanged = String(stP1.foldsAttr) === foldsBefore;
          const selAfter = await selectionIds(page);
          const selUnchanged = JSON.stringify(selAfter) === JSON.stringify(selBefore);
          evidence.negativeDrags.pan = { start: { x: sx, y: sy }, upPx: 64,
            worldTopBefore: camBefore.worldTop, worldTopAfter: camAfter.worldTop,
            deltaCssPx: dCssPx, moved, selBefore, selAfter };
          verdicts.note("zoomTouch", moved && foldsUnchanged && selUnchanged,
            `real pan drag from OVER the triangle up 64 CSSpx @fresh 100%: ` +
            `camera MOVED=${moved ? "yes" : `NO (Δ=${dCssPx.toFixed(1)} CSSpx)`} ` +
            `worldTop ${camBefore.worldTop}->${camAfter.worldTop} ` +
            `data-folds ${foldsBefore}->${stP1.foldsAttr} ` +
            `selection ${JSON.stringify(selBefore)}->${JSON.stringify(selAfter)}`);

          // (3) RESTORE via the REAL zoom Reset control (Camera.identity:
          // scale 1, offsets 0) — NOT a pan inverse (the gate's 250.8 CSSpx
          // residual came from clamped worldTop -718->160->0). Verify the
          // restored camera against the fresh-100% baseline BEFORE the
          // slider descent runs.
          await page.locator('button[data-action="zoom-reset"]').click();
          await settleCamera(page, { timeoutMs: clock.tFor(4000), pollMs: 90 }).catch(() => {});
          await page.waitForTimeout(150);
          const stP2 = await graphState(page);
          const camR = camOf(stP2);
          const resWorld = Math.abs((camR.worldTop ?? 0) - (cam0.worldTop ?? 0));
          const resX = Math.abs((camR.cameraX ?? 0) - (cam0.cameraX ?? 0));
          const resY = Math.abs((camR.cameraY ?? 0) - (cam0.cameraY ?? 0));
          const resScale = Math.abs((camR.scale ?? 0) - (cam0.scale ?? 0));
          const restored = resWorld <= 2 && resX <= 2 && resY <= 2 && resScale <= 0.005
            && String(stP2.foldsAttr) === foldsBefore
            && (await selectionIds(page)).length === 0;
          evidence.negativeDrags.reset = { worldTopAfter: camR.worldTop,
            scaleAfter: camR.scale, residualWorld: resWorld, residualX: resX,
            residualY: resY, residualScale: resScale, restored };
          verdicts.note("zoomTouch", restored,
            `REAL zoom Reset restore: worldTop ${camAfter.worldTop}->${camR.worldTop} ` +
            `scale ${camR.scale} residuals w=${resWorld.toFixed(2)} x=${resX.toFixed(2)} ` +
            `y=${resY.toFixed(2)} s=${resScale.toFixed(4)} ` +
            `data-folds=${stP2.foldsAttr} ` +
            `${restored ? "identity verified — slider descent starts clean" : "RESTORE UNMET — later phases may start off-baseline"}`);
        }
      }
    } catch (err) {
      verdicts.note("zoomTouch", false, `negative-drag block fault: ${clip(err?.message ?? err)}`);
    }

    // REAL drag to 65% (1px-justified landing + EXACT camera/raw sync).
    const d65 = await dragSliderToPct(page, clock, 65);
    await shot(page, "zoom-65");
    verdicts.note("zoomTouch", d65.ok, `slider drag 65%: ${JSON.stringify(d65.facts ?? d65.error)}`);

    // FULL same-point fold cycle at 65% (not just the drag landing).
    if (d65.ok) {
      const cyc65 = await samePointFoldCycle(page, clock, rootId, descendantIds, "65%");
      await shot(page, "cycle-65");
      verdicts.note("zoomTouch", cyc65.ok, cyc65.facts);
      evidence.cycles = evidence.cycles ?? {};
      evidence.cycles.at65 = cyc65.measurements;
    }

    // REAL drag to 35% (same precision contract).
    const d35 = await dragSliderToPct(page, clock, 35);
    await shot(page, "zoom-35");
    verdicts.note("zoomTouch", d35.ok, `slider drag 35%: ${JSON.stringify(d35.facts ?? d35.error)}`);

    // FULL same-point fold cycle at the reduced zoom (35%).
    if (d35.ok) {
      const cyc35 = await samePointFoldCycle(page, clock, rootId, descendantIds, "35%");
      await shot(page, "cycle-35");
      verdicts.note("zoomTouch", cyc35.ok, cyc35.facts);
      evidence.cycles = evidence.cycles ?? {};
      evidence.cycles.at35 = cyc35.measurements;
    }

    if (!d65.ok || !d35.ok) {
      verdicts.note("zoomTouch", false,
        "zoom descent incomplete — same-point fold cycles ran at the achieved " +
        "zoom levels only (probe-driven); recorded as measured RED");
    }

    const errs = errorDelta(evidence.errors, before);
    evidence.zoomTouchErrors = errs;
    verdicts.note("zoomTouch", errs.pageErrors.length === 0,
      `desktop phase errors: pageErrors=${errs.pageErrors.length} ` +
      `consoleErrors=${errs.consoleErrors.length}` +
      (errs.pageErrors.length ? ` ${clip(JSON.stringify(errs.pageErrors), 300)}` : ""));
  } catch (err) {
    verdicts.state.zoomTouch.ran = true;
    verdicts.note("zoomTouch", false, `desktop phase fault: ${clip(err?.message ?? err)}`);
    await shot(page, "zoomtouch-fault").catch(() => {});
  }
  evidence.phases = evidence.phases ?? {};
  evidence.phases.zoomTouchDesktopMs = clock.elapsed() - phaseStart;
}

// ---------------------------------------------------------------------------
// PHASE zoomTouch (mobile part): 390x844 hasTouch context, REAL
// touchscreen.tap on the painted triangle at 100% AND at the reduced zoom
// (35% — the coarse-pointer fold footprint enlarges below zoom 1 via
// M6GraphLayout.foldHitFootprint); every tap round-trip must toggle the fold
// with NO unintended selection (the fold footprint must never activate the
// card behind it).
// ---------------------------------------------------------------------------
async function mobileTapRoundTrip(page, clock, rootId, descendantIds, label) {
  // HIT PROBE (once per zoom level): the published triangle centre.
  const box = await canvasBox(page);
  const st = await graphState(page);
  const fold = foldMap(st.foldRects).get(rootId);
  if (!box || !fold) {
    return { ok: false, facts: `hit probe: box=${!!box} foldRect=${fold ? "found" : "ABSENT"} ` +
      `foldRects=${st.foldRects.length} cards=${st.hits.length}` };
  }
  const cx = box.left + fold.x + fold.w / 2;
  const cy = box.top + fold.y + fold.h / 2;
  const footprint = { w: fold.w, h: fold.h };
  const foldsBefore = String(st.foldsAttr);
  const selBefore = await selectionIds(page);
  await page.touchscreen.tap(cx, cy);
  const s1 = await settleFoldState(page, clock, {
    folds: Number(foldsBefore) + 1, absentIds: descendantIds });
  await page.touchscreen.tap(cx, cy); // SAME coordinates — no reacquire
  // Positive unfold proof survives horizontally-offscreen children (the
  // mobile 100% layout may push every child past the canvas width): gl-any
  // OR the WS-fed dom-row proof (aria-expanded + mounted descendant rows).
  const s2 = await settleUnfold(page, clock, {
    rootId, descendantIds, folds: Number(foldsBefore) });
  const selAfter = await selectionIds(page);
  const ok = s1.ok && s2.ok && selBefore.length === 0 && selAfter.length === 0;
  return { ok, facts: `tap(${label}) centre=(${cx.toFixed(1)},${cy.toFixed(1)}) ` +
    `footprintPx=${footprint.w.toFixed(1)}x${footprint.h.toFixed(1)} ` +
    `fold=${s1.ok ? "landed" : `UNMET ${s1.error}`} ` +
    `unfold=${s2.ok ? `landed(${s2.proof})` : `UNMET ${s2.error}`} ` +
    `selection before=${JSON.stringify(selBefore)} after=${JSON.stringify(selAfter)}` };
}

async function zoomTouchMobile(browser, contexts, server, clock, verdicts, evidence, rootId, descendantIds, fixtureAvailable, shot) {
  const phaseStart = clock.elapsed();
  if (clock.hit()) {
    verdicts.state.zoomTouch.ran = true;
    verdicts.note("zoomTouch", false, "global deadline reached before the mobile zoom-touch phase — recorded RED, not run");
    return;
  }
  const before = { pageErrors: evidence.errors.pageErrors.length,
    consoleErrors: evidence.errors.consoleErrors.length };
  let mpage = null;
  try {
    const bind = await bindDemoAna(browser, contexts, server, clock, evidence.errors, "mobile");
    mpage = bind.page;
    verdicts.state.zoomTouch.ran = true;
    verdicts.note("zoomTouch", bind.placeholder && bind.bar.value === "ana" && bind.cookieEmpty,
      `mobile demo bind: placeholder=${bind.placeholder} barValue=${bind.bar.value ?? "?"} ` +
      `barPresent=${bind.bar.barPresent} cookieEmpty=${bind.cookieEmpty}`);
    const graph = await ensureGraphSurface(mpage, clock);
    verdicts.note("zoomTouch", graph.graphOk,
      `mobile graph surface: variant3Cards=${graph.graphCards}${graph.error ? ` error=${graph.error}` : ""}`);
    await shot(mpage, "mobile-graph-390x844");
    if (!graph.graphOk) return;

    // Round-trip 1: at identity (100%).
    const cam0 = await graphState(mpage);
    verdicts.note("zoomTouch", cam0.scale !== null && Math.abs(cam0.scale - 1) < 1e-6,
      `mobile identity camera: scale=${cam0.scale}`);
    const rt100 = await mobileTapRoundTrip(mpage, clock, rootId, descendantIds, "100%");
    await shot(mpage, "mobile-100-toggled");
    verdicts.note("zoomTouch", rt100.ok, rt100.facts);

    // Reduce to 35%: REAL CDP touch drag on the slider thumb (the REAL
    // control); fallback = the existing ctrl-wheel seek (real-wheel.mjs
    // discipline) when the control is absent — recorded, never faked.
    let seekFacts = null;
    const mSlider = await sliderProbe(mpage);
    if (mSlider.present && mSlider.visible) {
      const mGeo = await sliderGeo(mpage);
      const cdp = await bind.context.newCDPSession(mpage);
      await enableTouch(cdp);
      const ty = await mpage.evaluate((sel) => {
        const el = document.querySelector(sel);
        const r = el.getBoundingClientRect();
        return r.y + r.height / 2;
      }, SLIDER_SELECTOR);
      const thumbX = sliderXForRaw(mGeo, mGeo.value);
      const targetX = sliderXForPct(mGeo, 35);
      await touchDrag(mpage, cdp, { x: thumbX, y: ty }, { x: targetX, y: ty }, { steps: 8, stepDelayMs: 16 });
      await mpage.waitForTimeout(150);
      const after = await sliderProbe(mpage);
      const cam = await graphState(mpage);
      const camPct = cam.scale === null ? null : cam.scale * 100;
      // Same precision contract as desktop: 1px-justified native landing
      // tolerance + EXACT camera/raw synchronization (no tolerance).
      const tol1px = pctPerPxAt(mGeo, 35) ?? 0.25;
      const rawLanded = after.present && Number.isFinite(after.value);
      const landingOk = rawLanded && camPct !== null && Math.abs(camPct - 35) <= tol1px;
      const syncExact = rawLanded && camPct !== null
        && Math.abs(camPct - rawToPercent(after.value)) <= 1e-6;
      seekFacts = { path: "cdp-touch-drag", rawAfter: after.present ? after.value : null,
        expectedRaw: Math.round(percentToRaw(35)), cameraPct: camPct,
        landingTol1pxPct: tol1px, landingOk, syncExact };
      verdicts.note("zoomTouch", landingOk && syncExact,
        `mobile 35% via REAL CDP touch slider drag: ${JSON.stringify(seekFacts)}`);
    } else {
      // Fallback: bounded ctrl-wheel seek (adaptive seekPctWheel discipline).
      let cam = await graphState(mpage);
      let steps = 0;
      while (cam.scale !== null && Math.round(cam.scale * 100) !== 35 && steps < 12) {
        const dy = Math.round(-Math.log((35 / 100) / cam.scale) / 0.01);
        if (!Number.isFinite(dy) || dy === 0) break;
        await wheelAt(mpage, 0, Math.max(-400, Math.min(400, dy)), { ctrl: true });
        cam = await graphState(mpage);
        steps += 1;
      }
      seekFacts = { path: "ctrl-wheel-fallback", steps, cameraPct: cam.scale === null ? null : cam.scale * 100 };
      verdicts.note("zoomTouch", false,
        `mobile slider ABSENT — fallback wheel seek recorded RED: ${JSON.stringify(seekFacts)}`);
    }
    await shot(mpage, "mobile-35");

    // Round-trip 2: at the reduced zoom (coarse fold footprint enlarged).
    const rt35 = await mobileTapRoundTrip(mpage, clock, rootId, descendantIds, "35%");
    await shot(mpage, "mobile-35-toggled");
    verdicts.note("zoomTouch", rt35.ok, rt35.facts);
    if (!fixtureAvailable) {
      verdicts.note("zoomTouch", false,
        "fixture facts unavailable — descendant absence/presence could not be " +
        "verified in the mobile round-trips (fold-count facts only)");
    }
  } catch (err) {
    verdicts.state.zoomTouch.ran = true;
    verdicts.note("zoomTouch", false, `mobile phase fault: ${clip(err?.message ?? err)}`);
    if (mpage) await shot(mpage, "mobile-fault").catch(() => {});
  }
  evidence.phases = evidence.phases ?? {};
  evidence.phases.zoomTouchMobileMs = clock.elapsed() - phaseStart;
}

// ---------------------------------------------------------------------------
// PHASE keys (desktop page, accessible List): REAL row keyboard tree keys
// (ForestApp onBandListKeyDown / M4-U4: Left COLLAPSES an expanded foldable
// branch, Right OPENS a collapsed one), REAL per-row fold-button Enter/Space
// activation, reversibility of every round-trip, and the GRAPH matching the
// fold set after the list<->graph mode change. Focus is placed on REAL
// visible controls (locator.focus on a laid-out element); nothing hidden is
// ever clicked or focused.
// ---------------------------------------------------------------------------

async function rowFoldFacts(page, rootId, descendantIds) {
  return page.evaluate(([rowId, descIds]) => {
    const row = document.querySelector(`[data-m2-id="${rowId}"]`);
    const mounted = new Set([...document.querySelectorAll("[data-m2-id]")]
      .map((el) => el.getAttribute("data-m2-id")));
    return {
      rowFound: !!row,
      expanded: row ? row.getAttribute("aria-expanded") : null,
      pressed: row ? row.getAttribute("aria-pressed") : null,
      selected: row ? row.getAttribute("data-selected") : null,
      descendantRowsMounted: descIds.filter((id) => mounted.has(id)).length,
      foldBtnText: row ? (row.querySelector(".fold-control button[data-action='fold']")?.textContent ?? "").trim() : null,
    };
  }, [rootId, descendantIds]);
}

async function focusVisible(page, selector) {
  // REAL visible-control focus only: require a laid-out rect BEFORE focus
  // (never focus/click a hidden element), then verify the DOM focus landed.
  const laid = await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return { found: false };
    const r = el.getBoundingClientRect();
    return { found: true, laid: r.width > 0 && r.height > 0 && !el.hasAttribute("hidden") };
  }, selector);
  if (!laid.found || !laid.laid) return { ok: false, error: `not visible/laid out: ${selector}` };
  await page.locator(selector).focus();
  const focused = await page.evaluate((sel) => document.activeElement === document.querySelector(sel), selector);
  return { ok: focused, error: focused ? null : `focus did not land on ${selector}` };
}

// Focus stability guard (coordinator): the real window may REPLACE the
// focused element (row/button re-render during a fold refetch), silently
// dropping DOM focus. Re-verify focus immediately before EVERY real
// keypress and RE-ACQUIRE via the real locator focus when lost; the
// held/re-acquired facts ride the keys evidence.
async function ensureFocusBefore(page, selector, key) {
  let st = await page.evaluate((sel) => {
    const el = document.querySelector(sel);
    return { hasEl: !!el, isActive: !!el && document.activeElement === el };
  }, selector);
  let reacquired = false;
  if (!st.isActive) {
    const f = await focusVisible(page, selector);
    reacquired = f.ok;
    st = { hasEl: st.hasEl || f.ok, isActive: f.ok };
  }
  return { key, ok: st.isActive, reacquired, hadElement: st.hasEl };
}

async function keysPhase(page, clock, verdicts, evidence, rootId, descendantIds, fixtureAvailable, shot) {
  const phaseStart = clock.elapsed();
  if (clock.hit()) {
    verdicts.state.keys.ran = true;
    verdicts.note("keys", false, "global deadline reached before the keys phase — recorded RED, not run");
    return;
  }
  const before = { pageErrors: evidence.errors.pageErrors.length,
    consoleErrors: evidence.errors.consoleErrors.length };
  const rowSel = `[data-m2-id="${rootId}"]`;
  const btnSel = `${rowSel} .fold-control button[data-action="fold"]`;
  try {
    verdicts.state.keys.ran = true;
    // REAL list-view toggle open (the control ALWAYS wins; aria-pressed gate).
    await openListView(page, clock);
    const rows = await domRowIds(page);
    if (!rows.includes(rootId)) {
      verdicts.note("keys", false,
        `rootId row ${safeId(rootId)} not mounted in the accessible list ` +
        `(rows=${rows.length}); fixture=${fixtureAvailable ? "available" : "UNAVAILABLE"}`);
      return;
    }
    const base = await rowFoldFacts(page, rootId, descendantIds);
    // The band list is VIRTUALIZED to the graph visible range — the baseline
    // requires the subtree to be mounted (>0), never a clipping-fragile strict all.
    verdicts.note("keys", base.expanded === "true" && base.descendantRowsMounted > 0,
      `list baseline: expanded=${base.expanded} descendantRows=${base.descendantRowsMounted}/${descendantIds.length} ` +
      `foldBtnText=${base.foldBtnText ?? "?"}`);
    await shot(page, "keys-list");

    // --- fold button: REAL focused Enter round-trip (reversible).
    // SELECTION INVARIANCE IS REQUIRED (coordinator): fold-button
    // activation must not change the selection — original forest.js
    // semantics (the fold g's onkeydown never reaches the sibling card g).
    // A changed selection is measured RED, never excused.
    const focusLog = [];
    const fBtn = await focusVisible(page, btnSel);
    verdicts.note("keys", fBtn.ok, `fold button focus: ${fBtn.ok ? "landed" : fBtn.error}`);
    if (fBtn.ok) {
      const selBeforeEnter = await selectionIds(page);
      focusLog.push(await ensureFocusBefore(page, btnSel, "enter-1"));
      await page.keyboard.press("Enter");
      const e1 = await boundedPoll(async () => {
        const f = await rowFoldFacts(page, rootId, descendantIds);
        const g = await graphState(page);
        return f.expanded === "false" && String(g.foldsAttr) === "1"
          && f.descendantRowsMounted === 0 ? f : false;
      }, "fold-button Enter: row collapsed + descendants gone", { timeoutMs: clock.tFor(FOLD_SETTLE_MS), pollMs: 90 });
      focusLog.push(await ensureFocusBefore(page, btnSel, "enter-2"));
      await page.keyboard.press("Enter");
      const e2 = await boundedPoll(async () => {
        const f = await rowFoldFacts(page, rootId, descendantIds);
        const g = await graphState(page);
        return f.expanded === "true" && String(g.foldsAttr) === "0"
          && f.descendantRowsMounted > 0 ? f : false;
      }, "fold-button Enter: row expanded + descendants back", { timeoutMs: clock.tFor(FOLD_SETTLE_MS), pollMs: 90 });
      const selAfterEnter = await selectionIds(page);
      const selUnchangedEnter = JSON.stringify(selAfterEnter) === JSON.stringify(selBeforeEnter);
      await shot(page, "keys-btn-enter");
      verdicts.note("keys", e1.ok && e2.ok && selUnchangedEnter,
        `fold-button Enter round-trip: collapse=${e1.ok ? "landed" : `UNMET ${e1.error}`} ` +
        `expand=${e2.ok ? "landed" : `UNMET ${e2.error}`} ` +
        `selection REQUIRED unchanged: ${JSON.stringify(selBeforeEnter)} -> ${JSON.stringify(selAfterEnter)} ` +
        `${selUnchangedEnter ? "unchanged" : "CHANGED — measured RED (fold-button activation must not select; original forest.js fold onkeydown never reaches the card handler)"}`);
    }

    // --- fold button: REAL focused Space attempt (measured, honest).
    // The original forest.js fold onkeydown folds on Space; the Scala row
    // treeitem handler preventDefaults Space (membership toggle) — if the
    // native button activation is suppressed the fold does NOT happen and
    // that RED fact is recorded (never faked, never weakened). Selection
    // invariance is REQUIRED here too.
    const fBtn2 = await focusVisible(page, btnSel);
    if (fBtn2.ok) {
      const selBeforeSpace = await selectionIds(page);
      const s0 = await rowFoldFacts(page, rootId, descendantIds);
      focusLog.push(await ensureFocusBefore(page, btnSel, "space-1"));
      await page.keyboard.press(" ");
      await page.waitForTimeout(650); // bounded activation window (native keyup activation)
      const s1 = await rowFoldFacts(page, rootId, descendantIds);
      const selAfterSpace1 = await selectionIds(page);
      let spaceFolded = s1.expanded === "false" && s1.descendantRowsMounted === 0;
      if (spaceFolded) {
        focusLog.push(await ensureFocusBefore(page, btnSel, "space-2"));
        await page.keyboard.press(" ");
        const s2 = await boundedPoll(async () => {
          const f = await rowFoldFacts(page, rootId, descendantIds);
          return f.expanded === "true" && f.descendantRowsMounted > 0 ? f : false;
        }, "fold-button Space: unfold landed", { timeoutMs: clock.tFor(FOLD_SETTLE_MS), pollMs: 90 });
        const selAfterSpace = await selectionIds(page);
        const selUnchangedSpace = JSON.stringify(selAfterSpace) === JSON.stringify(selBeforeSpace);
        verdicts.note("keys", s2.ok && selUnchangedSpace,
          `fold-button Space round-trip: collapse=landed expand=${s2.ok ? "landed" : `UNMET ${s2.error}`} ` +
          `pressed before=${s0.pressed} after=${s1.pressed} ` +
          `selection REQUIRED unchanged: ${JSON.stringify(selBeforeSpace)} -> ${JSON.stringify(selAfterSpace)} ` +
          `${selUnchangedSpace ? "unchanged" : "CHANGED — measured RED"}`);
      } else {
        const selUnchangedSpace = JSON.stringify(selAfterSpace1) === JSON.stringify(selBeforeSpace);
        verdicts.note("keys", false,
          `fold-button Space did NOT fold (measured RED — original forest.js fold.onkeydown ` +
          `Enter/Space folds; the row treeitem handler intercepted Space): ` +
          `expanded ${s0.expanded}->${s1.expanded} descendantRows ${s0.descendantRowsMounted}->${s1.descendantRowsMounted} ` +
          `pressed=${s1.pressed} selected=${s1.selected} ` +
          `selection REQUIRED unchanged: ${JSON.stringify(selBeforeSpace)} -> ${JSON.stringify(selAfterSpace1)} ` +
          `${selUnchangedSpace ? "unchanged" : "CHANGED — measured RED"}`);
      }
    } else {
      verdicts.note("keys", false, `fold-button Space: focus UNMET (${fBtn2.error})`);
    }

    // --- row tree keys: REAL focused ArrowLeft (collapse) / ArrowRight
    // (open) round-trip — M4-U4 ARIA treeview convention.
    const fRow = await focusVisible(page, rowSel);
    verdicts.note("keys", fRow.ok, `row focus: ${fRow.ok ? "landed" : fRow.error}`);
    if (fRow.ok) {
      focusLog.push(await ensureFocusBefore(page, rowSel, "ArrowLeft-1"));
      await page.keyboard.press("ArrowLeft");
      const k1 = await boundedPoll(async () => {
        const f = await rowFoldFacts(page, rootId, descendantIds);
        const g = await graphState(page);
        return f.expanded === "false" && String(g.foldsAttr) === "1"
          && f.descendantRowsMounted === 0 ? f : false;
      }, "ArrowLeft: collapse landed (row + graph)", { timeoutMs: clock.tFor(FOLD_SETTLE_MS), pollMs: 90 });
      focusLog.push(await ensureFocusBefore(page, rowSel, "ArrowRight-1"));
      await page.keyboard.press("ArrowRight");
      const k2 = await boundedPoll(async () => {
        const f = await rowFoldFacts(page, rootId, descendantIds);
        const g = await graphState(page);
        return f.expanded === "true" && String(g.foldsAttr) === "0"
          && f.descendantRowsMounted > 0 ? f : false;
      }, "ArrowRight: open landed (row + graph)", { timeoutMs: clock.tFor(FOLD_SETTLE_MS), pollMs: 90 });
      await shot(page, "keys-arrows");
      verdicts.note("keys", k1.ok && k2.ok,
        `row ArrowLeft/ArrowRight round-trip: collapse=${k1.ok ? "landed" : `UNMET ${k1.error}`} ` +
        `open=${k2.ok ? "landed" : `UNMET ${k2.error}`} (graph __dfHits checked inside each wait)`);
    }

    // --- graph matches after the mode change (folded state): collapse via
    // ArrowLeft, drive the REAL toggle to the graph surface, require the
    // graph to reflect the fold set (descendants absent, fold control present).
    focusLog.push(await ensureFocusBefore(page, rowSel, "ArrowLeft-2"));
    await page.keyboard.press("ArrowLeft");
    const k3 = await boundedPoll(async () => {
      const f = await rowFoldFacts(page, rootId, descendantIds);
      return f.expanded === "false" && f.descendantRowsMounted === 0 ? f : false;
    }, "ArrowLeft pre-mode-change collapse", { timeoutMs: clock.tFor(FOLD_SETTLE_MS), pollMs: 90 });
    const toggle = page.locator(LIST_VIEW_SELECTOR);
    let modeOk = false;
    let modeFacts = "";
    if (k3.ok) {
      await toggle.click();
      await page.waitForFunction(
        (sel) => {
          const el = document.querySelector(sel);
          return !!el && el.getAttribute("aria-pressed") === "false";
        },
        LIST_VIEW_SELECTOR, { timeout: clock.tFor(6000) }).catch(() => {});
      const graph = await boundedPoll(async () => {
        const st = await graphState(page);
        const ids = new Set(st.hits.map((h) => h?.id));
        const absent = descendantIds.every((id) => !ids.has(id));
        const variant3 = st.hits.filter((h) => h && h.variant === 3).length;
        const foldRect = foldMap(st.foldRects).has(rootId);
        const card = ids.has(rootId);
        return (absent && variant3 > 0 && foldRect && card && String(st.foldsAttr) === "1")
          ? { absent, cards: st.hits.length, foldRect, card, foldsAttr: st.foldsAttr } : false;
      }, "graph matches folded state after list->graph mode change",
        { timeoutMs: clock.tFor(FOLD_SETTLE_MS), pollMs: 120 });
      modeOk = graph.ok;
      modeFacts = graph.ok
        ? `graph@folded: descendantsAbsent=${graph.value.absent} cards=${graph.value.cards} ` +
          `rootFoldControl=${graph.value.foldRect} rootCard=${graph.value.card} data-folds=${graph.value.foldsAttr}`
        : `graph@folded UNMET: ${graph.error}`;
      await shot(page, "keys-graph-folded");
    } else {
      modeFacts = `pre-mode-change collapse UNMET: ${k3.error}`;
    }
    verdicts.note("keys", modeOk, modeFacts);

    // Restore the unfolded state through the REAL controls (leave the surface
    // clean), then record the bonus unfolded graph match when budget allows.
    await openListView(page, clock, { timeoutMs: 5000 }).catch(() => {});
    const fRow2 = await focusVisible(page, rowSel);
    if (fRow2.ok) {
      focusLog.push(await ensureFocusBefore(page, rowSel, "ArrowRight-restore"));
      await page.keyboard.press("ArrowRight");
      await boundedPoll(async () => {
        const f = await rowFoldFacts(page, rootId, descendantIds);
        return f.expanded === "true" && f.descendantRowsMounted > 0 ? f : false;
      }, "restore: ArrowRight expand", { timeoutMs: clock.tFor(FOLD_SETTLE_MS), pollMs: 90 });
    }
    if (clock.remainingMs() > 5000) {
      const toggle2 = page.locator(LIST_VIEW_SELECTOR);
      await toggle2.click().catch(() => {});
      const gUn = await boundedPoll(async () => {
        const st = await graphState(page);
        const ids = new Set(st.hits.map((h) => h?.id));
        const variant3 = st.hits.filter((h) => h && h.variant === 3).length;
        return (variant3 > 0 && String(st.foldsAttr) === "0" && foldMap(st.foldRects).has(rootId)
          && ids.has(rootId)) ? { cards: st.hits.length } : false;
      }, "bonus: graph matches unfolded state after graph->list->graph",
        { timeoutMs: clock.tFor(5000), pollMs: 120 });
      verdicts.note("keys", gUn.ok,
        gUn.ok ? `graph@unfolded (bonus): cards=${gUn.value.cards} data-folds=0 rootFoldControl=present`
          : `graph@unfolded (bonus) UNMET: ${gUn.error}`);
    } else {
      verdicts.note("keys", true,
        "bonus unfolded graph match skipped: global deadline budget (< 5s remaining) — recorded, not gated");
    }

    // FOCUS STABILITY GATE: every real key was preceded by a verified (and
    // re-acquired when the real window had replaced the element) focus.
    const focusAllOk = focusLog.length > 0 && focusLog.every((f) => f.ok);
    evidence.focusLog = focusLog;
    verdicts.note("keys", focusAllOk,
      `focus stability (re-verified/re-acquired before every REAL key): ` +
      focusLog.map((f) => `${f.key}=${f.ok ? "held" : "LOST"}${f.reacquired ? "(re-acquired)" : ""}`).join(" ") +
      (focusAllOk ? "" : " — focus could not be held/re-acquired before a key"));
  } catch (err) {
    verdicts.state.keys.ran = true;
    verdicts.note("keys", false, `keys phase fault: ${clip(err?.message ?? err)}`);
    await shot(page, "keys-fault").catch(() => {});
  }
  const errs = errorDelta(evidence.errors, before);
  evidence.keysErrors = errs;
  verdicts.note("keys", errs.pageErrors.length === 0,
    `keys phase errors: pageErrors=${errs.pageErrors.length} consoleErrors=${errs.consoleErrors.length}`);
  evidence.phases = evidence.phases ?? {};
  evidence.phases.keysMs = clock.elapsed() - phaseStart;
}

// ---------------------------------------------------------------------------
// PHASE reduced: a REAL prefers-reduced-motion context (data-motion probe
// "reduced"; M6Window.draw skips the fold rAF track — the original
// forest.js `!reduceForestMotion.matches` bypass). The SAME-COORDINATE
// triangle click is sampled frame-by-frame (bounded 30ms polls): NO
// intermediate movement (child cards never leave their painted position),
// NO lingering retire paint after the settle, an instant live camera change,
// and NO errors (pageerror AND console gate).
// ---------------------------------------------------------------------------
async function reducedPhase(browser, contexts, server, clock, verdicts, evidence, rootId, descendantIds, shot) {
  const phaseStart = clock.elapsed();
  if (clock.hit()) {
    verdicts.state.reduced.ran = true;
    verdicts.note("reduced", false, "global deadline reached before the reduced-motion phase — recorded RED, not run");
    return;
  }
  const before = { pageErrors: evidence.errors.pageErrors.length,
    consoleErrors: evidence.errors.consoleErrors.length };
  let rpage = null;
  try {
    const bind = await bindDemoAna(browser, contexts, server, clock, evidence.errors, "reduced");
    rpage = bind.page;
    verdicts.state.reduced.ran = true;
    verdicts.note("reduced", bind.placeholder && bind.bar.value === "ana" && bind.cookieEmpty,
      `reduced demo bind: placeholder=${bind.placeholder} barValue=${bind.bar.value ?? "?"} cookieEmpty=${bind.cookieEmpty}`);
    const graph = await ensureGraphSurface(rpage, clock);
    const stMotion = await graphState(rpage);
    verdicts.note("reduced", graph.graphOk && stMotion.motion === "reduced",
      `reduced surface: graph=${graph.graphOk} data-motion=${stMotion.motion ?? "?"} ` +
      `(REAL prefers-reduced-motion: reduce context; M7FoldMotion track must be skipped)`);
    if (!graph.graphOk || stMotion.motion !== "reduced") return;

    // HIT PROBE (once) + baseline painted geometry.
    const box = await canvasBox(rpage);
    const st0 = await graphState(rpage);
    const fold0 = foldMap(st0.foldRects).get(rootId);
    const card0 = hitMap(st0.hits).get(rootId);
    const baseHits = hitMap(st0.hits);
    if (!box || !fold0 || !card0) {
      verdicts.note("reduced", false,
        `hit probe: box=${!!box} foldRect=${fold0 ? "found" : "ABSENT"} card=${card0 ? "found" : "ABSENT"} ` +
        `foldRects=${st0.foldRects.length} cards=${st0.hits.length}`);
      return;
    }
    const cx = box.left + fold0.x + fold0.w / 2;
    const cy = box.top + fold0.y + fold0.h / 2;

    // REAL click at the probed coordinate, then bounded frame sampling
    // (30ms polls — no fixed sleeps) until the fold lands.
    await rpage.mouse.click(cx, cy);
    const tClick = Date.now();
    const samples = [];
    let landedMs = null;
    const sampleDeadline = Date.now() + clock.tFor(5000);
    while (Date.now() < sampleDeadline) {
      const st = await graphState(rpage);
      const ids = new Set(st.hits.map((h) => h?.id));
      const t = Date.now() - tClick;
      samples.push({ t, st });
      if (String(st.foldsAttr) === "1" && descendantIds.every((id) => !ids.has(id))) {
        landedMs = t;
        break;
      }
      await rpage.waitForTimeout(30);
    }
    await shot(rpage, "reduced-instant");
    verdicts.note("reduced", landedMs !== null,
      landedMs !== null
        ? `fold landed under reduced motion: ${landedMs}ms after click (samples=${samples.length}) — the M7FoldMotion track must never paint here`
        : `fold NEVER landed within the sampling budget (samples=${samples.length}) — RED`);
    if (landedMs === null) return;

    // NO intermediate movement: every child card must sit at its ORIGINAL
    // painted position in EVERY sample (a fold animation would move it);
    // the anchored parent stays within the 2px anchor budget.
    let maxChildDelta = 0;
    let childSamples = 0;
    let maxRootDelta = 0;
    for (const s of samples) {
      const hm = hitMap(s.st.hits);
      const root = hm.get(rootId);
      if (root) {
        maxRootDelta = Math.max(maxRootDelta, Math.hypot(root.x - card0.x, root.y - card0.y));
      }
      for (const id of descendantIds) {
        const h = hm.get(id);
        const b = baseHits.get(id);
        if (h && b) {
          maxChildDelta = Math.max(maxChildDelta, Math.hypot(h.x - b.x, h.y - b.y));
          childSamples += 1;
        }
      }
    }
    const noMotion = maxChildDelta <= INSTANT_POS_TOL_PX && maxRootDelta <= DRIFT_BUDGET_PX;
    verdicts.note("reduced", noMotion,
      `no intermediate movement: maxChildDelta=${maxChildDelta.toFixed(3)}px (tol ${INSTANT_POS_TOL_PX}) ` +
      `maxRootDelta=${maxRootDelta.toFixed(3)}px (budget ${DRIFT_BUDGET_PX}) childSamples=${childSamples}`);

    // NO lingering paint: after a bounded settle the descendants stay absent
    // AND their fold controls are gone (retire paint never outlives the end).
    await rpage.waitForTimeout(800);
    const stAfter = await graphState(rpage);
    const idsAfter = new Set(stAfter.hits.map((h) => h?.id));
    const foldIdsAfter = new Set(stAfter.foldRects.map((f) => f?.id));
    const lingering = descendantIds.filter((id) => idsAfter.has(id) || foldIdsAfter.has(id));
    const rootAfter = hitMap(stAfter.hits).get(rootId);
    const rootDriftAfter = rootAfter ? Math.hypot(rootAfter.x - card0.x, rootAfter.y - card0.y) : null;
    verdicts.note("reduced", lingering.length === 0 && String(stAfter.foldsAttr) === "1"
      && rootDriftAfter !== null && rootDriftAfter <= DRIFT_BUDGET_PX,
      `no lingering paint after settle(+800ms): lingering=${JSON.stringify(lingering.slice(0, 5))} ` +
      `data-folds=${stAfter.foldsAttr} rootDriftAfter=${rootDriftAfter === null ? "?" : rootDriftAfter.toFixed(3)}px`);

    // Instant LIVE change: a REAL ctrl-wheel step snaps the camera with no
    // animation tail (the sample at +60ms equals the sample at +460ms).
    const scaleBefore = stAfter.scale;
    await wheelAt(rpage, 0, 100, { ctrl: true });
    await rpage.waitForTimeout(60);
    const s1 = (await graphState(rpage)).scale;
    await rpage.waitForTimeout(400);
    const s2 = (await graphState(rpage)).scale;
    const liveInstant = scaleBefore !== null && s1 !== null && s2 !== null
      && Math.abs(s1 - s2) < 1e-6 && Math.abs(s1 - scaleBefore) > 1e-9;
    verdicts.note("reduced", liveInstant,
      `live camera change under reduced motion: scale ${scaleBefore} -> ${s1} (t+60ms) -> ${s2} (t+460ms) ` +
      `instantEnd=${liveInstant} (no intermediate movement)`);
    await shot(rpage, "reduced-settled");

    const errs = errorDelta(evidence.errors, before);
    evidence.reducedErrors = errs;
    verdicts.note("reduced", errs.pageErrors.length === 0 && errs.consoleErrors.length === 0,
      `reduced phase errors (gate): pageErrors=${errs.pageErrors.length} consoleErrors=${errs.consoleErrors.length}` +
      (errs.consoleErrors.length ? ` ${clip(JSON.stringify(errs.consoleErrors.slice(0, 3)), 300)}` : ""));
  } catch (err) {
    verdicts.state.reduced.ran = true;
    verdicts.note("reduced", false, `reduced phase fault: ${clip(err?.message ?? err)}`);
    if (rpage) await shot(rpage, "reduced-fault").catch(() => {});
  }
  evidence.phases = evidence.phases ?? {};
  evidence.phases.reducedMs = clock.elapsed() - phaseStart;
}

// ---------------------------------------------------------------------------
// Main entry (frozen sibling contract):
//   exerciseFoldInputs({browser, server, contexts, runDir, rootId})
//   -> { zoomTouch: {ok, detail}, keys: {ok, detail}, reduced: {ok, detail} }
// rootId = fixture.selectedId (the M6 REAL fixture is ALREADY ingested by the
// registration-owned ordering; this module only WAITS for the fact and
// derives the descendant set from the canonical fixture). Contexts created
// here are pushed onto `contexts` (caller-owned cleanup). NEVER throws for
// case-level findings — verdicts only; always writes fold-inputs-summary.json
// under runDir with the measured evidence INCLUDING failures.
// ---------------------------------------------------------------------------
export async function exerciseFoldInputs({ browser, server, contexts, runDir, rootId } = {}) {
  for (const [name, value] of Object.entries({ browser, server, contexts, runDir, rootId })) {
    if (value == null) throw m7fiErr(`required parameter missing: ${name}`);
  }
  if (typeof rootId !== "string" || !rootId.length) throw m7fiErr("rootId must be a non-empty string");
  rootId = safeId(rootId); // harness id-charset gate before ANY interpolation

  const clock = makeClock();
  const verdicts = makeVerdicts();
  const shot = makeShots(runDir);
  const evidence = {
    module: FOLD_INPUTS_MODULE,
    case: "m7-folds",
    rootId: safeId(rootId),
    startedAt: new Date().toISOString(),
    errors: { pageErrors: [], consoleErrors: [] },
    phases: {},
  };

  const fixtureFacts = await loadFixtureFacts();
  const rootMatchesFixture = fixtureFacts.selectedId === rootId;
  evidence.fixture = {
    available: fixtureFacts.available,
    selectedId: fixtureFacts.selectedId,
    rootIdMatchesFixture: rootMatchesFixture,
    descendantCount: fixtureFacts.descendantIds.length,
    error: fixtureFacts.error,
  };
  const descendantIds = fixtureFacts.available && rootMatchesFixture
    ? fixtureFacts.descendantIds : [];

  try {
    // ---- Phase 0: REAL fresh desktop demo bind (no cookie) + fixture wait.
    const bind = await bindDemoAna(browser, contexts, server, clock, evidence.errors, "desktop", { shotFn: shot });
    const page = bind.page;
    verdicts.note("zoomTouch", bind.placeholder && bind.bar.value === "ana" && bind.cookieEmpty,
      `desktop demo bind: placeholder=${bind.placeholder} barValue=${bind.bar.value ?? "?"} ` +
      `barPresent=${bind.bar.barPresent} placeholderAbsentAfterBind=${bind.bar.placeholderAbsent} ` +
      `cookieEmpty=${bind.cookieEmpty}`);
    await shot(page, "bound-100");

    const fxWait = await boundedPoll(async () => {
      const n = await summaryCount(page);
      if (n === FIXED_FIXTURE_SUMMARY) return { summary: n };
      const rows = await domRowIds(page);
      if (rows.includes(rootId)) return { selectedRow: true, summary: n };
      return false;
    }, "canonical M6 REAL fixture visible (summary 70 or rootId row)",
      { timeoutMs: clock.tFor(10000), pollMs: 200 });
    evidence.fixture.wait = fxWait.ok ? fxWait.value : { error: fxWait.error };
    if (!fxWait.ok || !rootMatchesFixture) {
      // Fail-closed for ALL THREE ids: the fold-target facts cannot be
      // measured without the ingested fixture / matching root. Explicit RED,
      // never an abort, never a silent degrade.
      const why = !rootMatchesFixture
        ? `rootId ${safeId(rootId)} does not match fixture.selectedId ${fixtureFacts.selectedId ?? "?"} ` +
          `(fixture available=${fixtureFacts.available} error=${fixtureFacts.error ?? "none"})`
        : `fixture not ingested within the budget: ${fxWait.error}`;
      for (const key of FOLD_INPUTS_VERDICTS) {
        verdicts.note(key, false, `fixture precondition FAILED — ${why}`);
      }
      return verdicts.finalize();
    }

    // ---- Phase order maximises deadline fairness: the shared desktop page
    // serves zoomTouch(desktop) + keys; the two extra contexts (reduced,
    // mobile) run after, each inside its remaining budget.
    await zoomTouchDesktop(page, clock, verdicts, evidence, rootId, descendantIds, shot);
    await keysPhase(page, clock, verdicts, evidence, rootId, descendantIds, fixtureFacts.available, shot);
    await reducedPhase(browser, contexts, server, clock, verdicts, evidence, rootId, descendantIds, shot);
    await zoomTouchMobile(browser, contexts, server, clock, verdicts, evidence, rootId, descendantIds, fixtureFacts.available, shot);
  } catch (err) {
    // Infrastructure-level fault (browser/context death): every unmeasured
    // phase records an honest RED with the fault text.
    for (const key of FOLD_INPUTS_VERDICTS) {
      verdicts.note(key, false, `exercise-level fault: ${clip(err?.message ?? err)}`);
    }
  } finally {
    evidence.elapsedMs = clock.elapsed();
    evidence.deadlineHit = clock.hit();
    evidence.deadlineMs = HARD_MS;
    evidence.errors = {
      pageErrorCount: evidence.errors.pageErrors.length,
      consoleErrorCount: evidence.errors.consoleErrors.length,
      pageErrors: evidence.errors.pageErrors.slice(0, 10),
      consoleErrors: evidence.errors.consoleErrors.slice(0, 10),
    };
    const result = verdicts.finalize();
    evidence.verdicts = result;
    evidence.verdictParts = Object.fromEntries(FOLD_INPUTS_VERDICTS.map((key) => [
      key, verdicts.state[key].parts.slice(),
    ]));
    try {
      fs.writeFileSync(path.join(runDir, "fold-inputs-summary.json"),
        JSON.stringify(evidence, null, 2), { mode: 0o600 });
    } catch { /* evidence write is best-effort; the verdicts still return */ }
  }
  return verdicts.finalize();
}