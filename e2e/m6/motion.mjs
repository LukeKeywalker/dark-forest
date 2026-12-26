#!/usr/bin/env node
// M6 MOTION acceptance CLI — independent bounded driver for the REAL
// compiled rewrite frontend (browser/web dist bundle) over the synthetic
// isolated loopback fake server (fake-server.mjs). Owned by worker L
// (M6 motion acceptance). Nothing else in this checkout is edited; the
// original dashboard, shared e2e harness, tools/ and infrastructure are
// untouched.
//
// CONTRACT (docs/dark-forest-e2e.md `zoom` / `window` / touch rows;
// docs/dark-forest-rewrite.md §4.4 "Window and camera"; browser/m2-contract.md §4):
//   - DEFAULT rewrite GRAPH mode (list view CLOSED, WebGL2 scene active —
//     never the accessible-list workaround) on a 1920x1080 desktop context:
//       * keyboard camera pan (arrows; region keydown handler),
//       * REAL mouse drag pan (threshold-based pointer drag) + wheel pan,
//       * inspector separator keyboard resize (#m6-resize-details arrows),
//       * ctrl-wheel pointer-anchored zoom: the world point under the
//         pointer stays fixed — measured against the PUBLISHED camera
//         (data-camera-scale/x/y on [data-region="progressive"]) with the
//         documented inverse  world = (screenLocal / scale) - offset,
//         screen = (world + offset) * scale. Budget: <= 2 CSS px per axis
//         (exact float model; DOM rounding only). Raw before/after camera
//         observations are recorded UNFILTERED — nothing is faked, and the
//         budget is asserted, never relaxed. A second, independent anchor
//         cross-check uses the published per-frame pick rects (__dfHits):
//         the card under the pointer before the zoom must still contain the
//         pointer after it (same <= 2 px budget; exact by construction).
//       * real selection + inspector history via a REAL GL card click
//         (stable __dfHits rect — never script-forced state),
//       * the accessible list opened via the REAL toolbar button by KEYBOARD
//         (focus + Enter), then roving arrow/focus traversal and Enter
//         selection.
//   - RAF frame-interval sampling UNDER gesture load (median/p95 + raw
//     bounded samples + retained-bytes bounds): DIAGNOSTIC ONLY on the
//     synthetic software renderer (SwiftShader is NOT GPU proof, carried
//     M4 limit) — recorded, never gated against the 60 fps target.
//   - REAL-1 input matrix (W REAL-1, [M6-REOPEN-REAL-20261225]; independent
//     synthetic twins of real-wheel.mjs): horizontal +deltaX => viewport
//     RIGHT / graph+cards LEFT (C-REAL-1, ForestCameraInput.onWheel) and
//     its reverse, diagonal both-axes pan, vertical both directions, the
//     explicit content-bounds clamp probes at the identity camera, horizontal
//     grab drags, and a selection-independent ctrl-wheel (trackpad-pinch)
//     anchor check — every step measured from the published camera + real
//     __dfHits card rects. Native touch pinch remains the mobile case below.
//   - Mobile 390x844 touch graph: touch drag pan and two-pointer pinch via
//     Chromium CDP Input.dispatchTouchEvent (pinch midpoint anchor
//     <= 2 CSS px, same published-camera inverse), plus NO horizontal
//     document overflow on either mobile case.
//   - WebGL-disabled fallback: a separate browser launched with
//     --disable-webgl (+ --disable-webgl2 belt-and-braces) must fall back
//     to the auto-revealed accessible list which stays FUNCTIONAL
//     (real row click selects, history lands), with zero page errors.
//   - Every case: zero pageerror, zero non-favicon console errors, zero
//     blocked (non-loopback) requests, frozen wall clock, fake-server
//     protocol/HTTP/host counters clean at exit.
//
// Evidence: ONE fresh unique target/verification/m6-motion-* directory
// (refused if it exists; never /tmp, never shared): summary.json (every
// case's raw observations + assertions), per-case settled proof PNGs,
// failure.json + diagnostic-<case>.png on any failure. Exit code is
// NONZERO on any failed assertion, thrown case or dirty server counter.
//
// Coordination: uses worker A's e2e/m6/capture.mjs exports (BROWSER_ARGS,
// freezeClock, openContext, waitForStableHit, settleScreenshot,
// attachDiagnostics) and the SAME buildFixture seed/clock as the paired
// A harness. The webgl-disabled case needs extra browser launch args that
// openContext does not yet accept, so it mirrors openContext's exact
// discipline (seeds + loopback-only routing) locally — see
// openContextWithArgs below.
//
// NO tests/browser/code execution happens at write time; this CLI is
// operated by the coordinator in the single verification slot.

import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath, pathToFileURL } from "node:url";
import { chromium } from "playwright";
import { buildFixture, assertFixtureShape, defaultSelectedNode } from "./fixture.mjs";
import { startFakeServer } from "./fake-server.mjs";
import { sha256 } from "./pngcodec.mjs";
import {
  BROWSER_ARGS,
  CAPTURE_DEFAULTS,
  freezeClock,
  openContext,
  waitForStableHit,
  settleScreenshot,
  attachDiagnostics,
  watchHealth,
  requireHealthy,
} from "./capture.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(HERE, "../..");
const VERIFICATION_ROOT = path.join(REPO_ROOT, "target/verification");

// Anchor budget from the assignment / e2e `window` case convention.
const ANCHOR_BUDGET_PX = 2;
// REAL-1 pan-matrix tolerances (same discipline as real-wheel.mjs — the
// camera model is exact float arithmetic; reduced-motion contexts snap):
//   PAN_TOLERANCE_PX — measured card displacement vs the exact model
//     prediction may differ by DOM/float rounding only.
//   STILL_EPS — "no movement" bound for the explicit bounds-clamp probes
//     (Camera.clampToContent holds exactly at the content floor).
const PAN_TOLERANCE_PX = 2.5;
const STILL_EPS = 1e-6;

// ---------------------------------------------------------------- CLI args

function parseArgs(argv) {
  const args = { seed: 20261224, out: null, only: null };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const next = () => {
      const v = argv[++i];
      if (v === undefined) throw new Error(`missing value for ${a}`);
      return v;
    };
    if (a === "--seed") args.seed = Number(next());
    else if (a === "--out") args.out = next();
    else if (a === "--only") args.only = next();
    else throw new Error(`unknown argument: ${a}`);
  }
  if (!Number.isInteger(args.seed) || args.seed < 0) {
    throw new Error("--seed must be a non-negative integer");
  }
  return args;
}

function utcStamp(date = new Date()) {
  return date.toISOString().replace(/\.\d{3}Z$/, "Z").replace(/[-:]/g, "");
}

// ------------------------------------------------------------- page helpers

/** Same readiness gate the paired capture harness uses for the rewrite. */
async function readiness(page, { timeoutMs = 20000 } = {}) {
  await page.waitForSelector("#dark-forest-root .darkforest-screen", { timeout: timeoutMs });
  await page.waitForSelector('[data-connection="connected"]', { timeout: timeoutMs });
  await page.waitForSelector('[data-m2="active"]', { timeout: timeoutMs });
  await page.waitForFunction(
    () => document.querySelectorAll("[data-m2-id]").length > 0,
    null, { timeout: timeoutMs },
  );
}

async function canvasBox(page) {
  const box = await page.evaluate(() => {
    const c = document.querySelector("canvas.progressive-canvas")
      ?? document.querySelector("canvas.forest-canvas");
    if (!c) return null;
    const r = c.getBoundingClientRect();
    return { x: r.x, y: r.y, width: r.width, height: r.height };
  });
  if (!box) throw new Error("no progressive canvas mounted");
  return box;
}

/** The PUBLISHED camera (contract §10 rendered probes on the progressive
 *  region): scale/offsetX/offsetY/worldTop/stage + retained accounting. */
async function cameraProbe(page) {
  return page.evaluate(() => {
    const region = document.querySelector('[data-region="progressive"]');
    if (!region) return null;
    const num = (a) => {
      const v = region.getAttribute(a);
      if (v === null) return null;
      const n = Number(v);
      return Number.isFinite(n) ? n : null;
    };
    return {
      scale: num("data-camera-scale"),
      offsetX: num("data-camera-x"),
      offsetY: num("data-camera-y"),
      worldTop: num("data-world-top"),
      retainedBytes: num("data-retained-bytes"),
      visibleSlots: num("data-visible-slots"),
      stage: region.getAttribute("data-stage"),
      motion: region.getAttribute("data-motion"),
    };
  });
}

/** Bounded settle: poll the camera probes until scale/x/y/worldTop repeat
 *  `stable` consecutive times (reduced-motion contexts snap; this also
 *  covers any interpolation). Never unbounded. */
async function settleCamera(page, { timeoutMs = 8000, pollMs = 100, stable = 3 } = {}) {
  const deadline = Date.now() + timeoutMs;
  let last = null;
  let repeats = 0;
  let probe = null;
  for (;;) {
    probe = await cameraProbe(page);
    if (probe && probe.scale !== null) {
      const key = `${probe.scale}|${probe.offsetX}|${probe.offsetY}|${probe.worldTop}`;
      if (key === last) repeats += 1;
      else { repeats = 1; last = key; }
      if (repeats >= stable) return probe;
    }
    if (Date.now() > deadline) {
      throw new Error(`camera did not settle within ${timeoutMs}ms (last=${JSON.stringify(probe)})`);
    }
    await page.waitForTimeout(pollMs);
  }
}

/** The published camera inverse, applied in PAGE space (exact float math,
 *  mirroring core Camera.worldAt / Camera.screenOf):
 *    world  = (screenLocal / scale) - offset
 *    screen = (world + offset) * scale
 *  screenLocal is relative to the CANVAS rect (ForestCameraInput.localPoint
 *  uses the drawing surface, never the mount container). */
function pageToWorld(cam, localX, localY) {
  return { x: localX / cam.scale - cam.offsetX, y: localY / cam.scale - cam.offsetY };
}
function worldToPage(cam, worldX, worldY) {
  return { x: (worldX + cam.offsetX) * cam.scale, y: (worldY + cam.offsetY) * cam.scale };
}

/** Bounded RAF-interval sampler (page space). Resolves on the time bound
 *  or the sample bound — never hangs. Raw deltas are retained by the
 *  caller (bounded) as diagnostic evidence. */
function sampleRaf(page, { durationMs = 2200, maxSamples = 400 } = {}) {
  return page.evaluate(({ durationMs, maxSamples }) => new Promise((resolve) => {
    const deltas = [];
    let last = null;
    const start = performance.now();
    function tick(t) {
      if (last !== null && deltas.length < maxSamples) deltas.push(t - last);
      last = t;
      if (t - start < durationMs && deltas.length < maxSamples) requestAnimationFrame(tick);
      else resolve({ deltas, sampledMs: t - start });
    }
    requestAnimationFrame(tick);
  }), { durationMs, maxSamples });
}

function median(values) {
  if (!values.length) return null;
  const s = [...values].sort((a, b) => a - b);
  const mid = s.length >> 1;
  return s.length % 2 ? s[mid] : (s[mid - 1] + s[mid]) / 2;
}
function p95(values) {
  if (!values.length) return null;
  const s = [...values].sort((a, b) => a - b);
  const idx = Math.min(s.length - 1, Math.ceil(0.95 * s.length) - 1);
  return s[idx];
}

/** CDP touch helpers (Chromium Input.dispatchTouchEvent — the ONLY touch
 *  path for this harness; Playwright's high-level touchscreen API does not
 *  expose multi-touch drag/pinch geometry). */
async function enableTouch(cdp) {
  try {
    await cdp.send("Emulation.setTouchEmulationEnabled", { enabled: true, maxTouchPoints: 5 });
  } catch { /* already enabled / unsupported: dispatch below is the gate */ }
}

async function touchDrag(page, cdp, from, to, { steps = 8, stepDelayMs = 16, id = 1 } = {}) {
  await cdp.send("Input.dispatchTouchEvent", {
    type: "touchStart", touchPoints: [{ x: from.x, y: from.y, id }],
  });
  for (let i = 1; i <= steps; i++) {
    const t = i / steps;
    await cdp.send("Input.dispatchTouchEvent", {
      type: "touchMove",
      touchPoints: [{
        x: from.x + (to.x - from.x) * t,
        y: from.y + (to.y - from.y) * t,
        id,
      }],
    });
    await page.waitForTimeout(stepDelayMs);
  }
  await cdp.send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
}

async function touchPinch(page, cdp, mid, d0, d1, { steps = 8, stepDelayMs = 16 } = {}) {
  // Two DISTINCT fingers symmetric about the midpoint: finger 1 left of
  // mid, finger 2 right (both coincident at one x would never produce a
  // two-pointer pinch — the distance ratio would stay 1).
  const pt = (d, id) => ({ x: mid.x + (id === 1 ? -d / 2 : d / 2), y: mid.y, id });
  await cdp.send("Input.dispatchTouchEvent", {
    type: "touchStart", touchPoints: [pt(d0, 1), pt(d0, 2)],
  });
  for (let i = 1; i <= steps; i++) {
    const d = d0 + (d1 - d0) * (i / steps);
    await cdp.send("Input.dispatchTouchEvent", {
      type: "touchMove", touchPoints: [pt(d, 1), pt(d, 2)],
    });
    await page.waitForTimeout(stepDelayMs);
  }
  await cdp.send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
}

/** Mobile overflow probe: no horizontal document overflow. */
async function horizontalOverflow(page) {
  return page.evaluate(() => ({
    docScrollWidth: document.documentElement.scrollWidth,
    docClientWidth: document.documentElement.clientWidth,
    bodyScrollWidth: document.body ? document.body.scrollWidth : null,
    innerWidth: window.innerWidth,
  }));
}

/** Pick a REAL gesture point that is NOT covered by any overlay (the plant
 *  dock mounts at the viewport top and must never receive gesture events):
 *  `document.elementFromPoint` must resolve to the progressive canvas
 *  itself. Tries `preferred` first, then a bounded row-major scan inside
 *  `rect` (canvas-local hit rect) or inside the whole canvas. Returns
 *  {point, obstruction}; obstruction names the covering element when
 *  nothing in the scan area is reachable (the case then fails with the raw
 *  observation — never clicks the backdrop). */
async function pickGesturePoint(page, box, { rect = null, preferred = null } = {}) {
  return page.evaluate(({ box, rect, preferred }) => {
    const canvas = document.querySelector("canvas.progressive-canvas");
    if (!canvas) return { point: null, obstruction: "no-canvas" };
    const inside = (p) => p.x >= box.x && p.x <= box.x + box.width
      && p.y >= box.y && p.y <= box.y + box.height;
    const clear = (p) => document.elementFromPoint(p.x, p.y) === canvas;
    if (preferred && inside(preferred) && clear(preferred)) {
      return { point: preferred, obstruction: null };
    }
    const x0 = rect ? box.x + rect.x : box.x;
    const y0 = rect ? box.y + rect.y : box.y;
    const x1 = rect ? x0 + rect.w : box.x + box.width;
    const y1 = rect ? y0 + rect.h : box.y + box.height;
    const step = 12;
    const margin = Math.min(step, (x1 - x0) / 2, (y1 - y0) / 2);
    let covered = null;
    for (let y = y0 + margin; y <= y1 - margin; y += step) {
      for (let x = x0 + margin; x <= x1 - margin; x += step) {
        const p = { x, y };
        const el = document.elementFromPoint(x, y);
        if (el === canvas) return { point: p, obstruction: null };
        if (!covered && el) covered = `${el.tagName.toLowerCase()}${el.className ? `.${String(el.className).split(" ")[0]}` : ""}`;
      }
    }
    return { point: preferred && inside(preferred) ? preferred : null, obstruction: covered ?? "none-found" };
  }, { box, rect, preferred });
}

/** Bounded poll for the focused roving row: waits until `document.activeElement`
 *  is a [data-m2-id] row DIFFERENT from `notId` (the RAF/paint that moves
 *  focus lands asynchronously). On timeout the LAST raw observation is
 *  retained and the caller's checks fail on it — no forced focus. */
async function pollFocusedRow(page, notId, { timeoutMs = 5000, pollMs = 100 } = {}) {
  const deadline = Date.now() + timeoutMs;
  let last = null;
  for (;;) {
    last = await page.evaluate(() => {
      const ae = document.activeElement;
      return ae && ae.matches && ae.matches("[data-m2-id]") ? ae.getAttribute("data-m2-id") : null;
    });
    if (last !== null && last !== notId) return { id: last, timedOut: false };
    if (Date.now() > deadline) return { id: last, timedOut: true };
    await page.waitForTimeout(pollMs);
  }
}

// ------------------------------------------- REAL-1 input-matrix helpers
// Independent synthetic-harness twins of real-wheel.mjs (L owns both).
// Everything is MEASURED: published camera probes + the real per-frame
// __dfHits pick rects. No state is forced anywhere.

/** The published per-frame pick rects (CSS px relative to the canvas). */
async function hitsSnapshot(page) {
  return page.evaluate(() => {
    let hits = null;
    try { hits = JSON.parse(window.__dfHits ?? "null"); } catch { hits = null; }
    return Array.isArray(hits) ? hits : null;
  });
}

/** Selected ids through the app's OWN state (never forced). */
async function selectionIds(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")]
      .filter((el) => el.getAttribute("data-selected") === "true")
      .map((el) => el.getAttribute("data-m2-id")));
}

/** Common-card displacement between two __dfHits snapshots: pan is a RIGID
 *  translation, so every card present in both snapshots moves by the same
 *  delta. Cards leaving the visible band drop out of __dfHits — the
 *  intersection is the measurable set (never a forced re-mount). */
function commonCardDisplacement(beforeHits, afterHits) {
  if (!Array.isArray(beforeHits) || !Array.isArray(afterHits)) return null;
  const before = new Map(beforeHits.map((h) => [h.id, h]));
  const pairs = [];
  for (const h of afterHits) {
    const b = before.get(h.id);
    if (b && Number.isFinite(h.x) && Number.isFinite(h.y)) {
      pairs.push({ id: h.id, dx: h.x - b.x, dy: h.y - b.y });
    }
  }
  if (!pairs.length) return { count: 0, dx: null, dy: null, spreadX: null, spreadY: null, pairs: [] };
  const dxs = pairs.map((p) => p.dx);
  const dys = pairs.map((p) => p.dy);
  return {
    count: pairs.length,
    dx: dxs.reduce((a, b) => a + b, 0) / dxs.length,
    dy: dys.reduce((a, b) => a + b, 0) / dys.length,
    spreadX: Math.max(...dxs) - Math.min(...dxs),
    spreadY: Math.max(...dys) - Math.min(...dys),
    pairs: pairs.slice(0, 12), // bounded retention
  };
}

/** One REAL wheel/drag step of the REAL-1 input matrix: gesture -> settled
 *  published camera + MEASURED __dfHits card displacement. Pan is a rigid
 *  translation: the expected card delta equals the input delta at ANY scale
 *  (screen = (world + offset) * scale; panBy changes offset by delta/scale).
 *  Drag expectations are adjusted to the ACTUAL (canvas-clamped) pointer
 *  delta. `clamp: true` steps assert the content-bounds clamp holds EXACTLY
 *  (the anchor sits at the world-0 floor at the identity camera). */
async function motionPanStep(page, h, gesturePoint, step, selBefore) {
  const { check, obs } = h;
  const name = step.name;
  const rec = { name, gesture: { kind: step.kind ?? "wheel", dx: step.dx, dy: step.dy } };
  obs(name, rec);
  const cam0 = await h.settleCamera(page);
  const hits0 = await hitsSnapshot(page);
  if (!Array.isArray(hits0) || hits0.length === 0) {
    check(`${name}:hits-published`, false, "no __dfHits before the gesture");
    return;
  }
  rec.anchorBefore = { x: -cam0.offsetX, y: -cam0.offsetY };
  let expect = step.expect;
  if ((step.kind ?? "wheel") === "wheel") {
    // The wheel event must target the REAL canvas (the handler is
    // region-scoped): move to the measured unobstructed point first.
    await page.mouse.move(gesturePoint.x, gesturePoint.y);
    await page.mouse.wheel(step.dx, step.dy);
  } else {
    const box = await h.canvasBox(page);
    const startX = gesturePoint.x;
    const startY = gesturePoint.y;
    const endX = Math.min(Math.max(startX + step.dx, box.x + 8), box.x + box.width - 8);
    const endY = Math.min(Math.max(startY + step.dy, box.y + 8), box.y + box.height - 8);
    rec.actualPointerDelta = { dx: endX - startX, dy: endY - startY };
    expect = { cardDx: rec.actualPointerDelta.dx, cardDy: rec.actualPointerDelta.dy };
    rec.expectAdjustedToActualPointer = true;
    await page.mouse.move(startX, startY);
    await page.mouse.down();
    await page.mouse.move(endX, endY, { steps: 6 });
    await page.mouse.up();
  }
  rec.expect = expect;
  const cam1 = await h.settleCamera(page);
  const hits1 = await hitsSnapshot(page);
  rec.cameraBefore = cam0;
  rec.cameraAfter = cam1;
  rec.anchorAfter = { x: -cam1.offsetX, y: -cam1.offsetY };
  const dOffsetX = cam1.offsetX - cam0.offsetX;
  const dOffsetY = cam1.offsetY - cam0.offsetY;
  rec.dOffset = { x: dOffsetX, y: dOffsetY };
  rec.dWorldTop = cam1.worldTop - cam0.worldTop;
  const disp = commonCardDisplacement(hits0, hits1);
  rec.displacement = disp;
  if (!disp || disp.count < 2) {
    check(`${name}:measurable-cards`, false,
      `common visible cards=${disp?.count ?? "null"} (need >= 2; hits ${hits0.length} -> ${hits1?.length ?? "null"})`);
    return;
  }
  if (step.clamp) {
    const still = Math.abs(dOffsetX) <= STILL_EPS && Math.abs(dOffsetY) <= STILL_EPS
      && Math.abs(disp.dx) <= STILL_EPS && Math.abs(disp.dy) <= STILL_EPS
      && disp.spreadX <= STILL_EPS && disp.spreadY <= STILL_EPS;
    check(`${name}:bounds-clamp-holds`, still,
      `anchor ${JSON.stringify(rec.anchorBefore)} -> ${JSON.stringify(rec.anchorAfter)}; dOffset=${JSON.stringify(rec.dOffset)}; card d=(${disp.dx}, ${disp.dy})`);
    return;
  }
  check(`${name}:cards-move-as-predicted`,
    Math.abs(disp.dx - expect.cardDx) <= PAN_TOLERANCE_PX
    && Math.abs(disp.dy - expect.cardDy) <= PAN_TOLERANCE_PX,
    `measured card d=(${disp.dx.toFixed(3)}, ${disp.dy.toFixed(3)}) expected (${expect.cardDx}, ${expect.cardDy}) tol ${PAN_TOLERANCE_PX}px; common=${disp.count}`);
  const dirXOk = expect.cardDx === 0 ? Math.abs(disp.dx) <= STILL_EPS
    : Math.sign(disp.dx) === Math.sign(expect.cardDx) && Math.abs(disp.dx) > STILL_EPS;
  const dirYOk = expect.cardDy === 0 ? Math.abs(disp.dy) <= STILL_EPS
    : Math.sign(disp.dy) === Math.sign(expect.cardDy) && Math.abs(disp.dy) > STILL_EPS;
  check(`${name}:card-direction`, dirXOk && dirYOk,
    `sign measured (${Math.sign(disp.dx)}, ${Math.sign(disp.dy)}) expected (${Math.sign(expect.cardDx)}, ${Math.sign(expect.cardDy)})`);
  check(`${name}:rigid-translation`,
    disp.spreadX <= PAN_TOLERANCE_PX && disp.spreadY <= PAN_TOLERANCE_PX,
    `per-card spread=(${disp.spreadX.toFixed(3)}, ${disp.spreadY.toFixed(3)}) over ${disp.count} cards`);
  const expOffsetX = expect.cardDx / cam0.scale;
  const expOffsetY = expect.cardDy / cam0.scale;
  check(`${name}:camera-offset-matches-model`,
    Math.abs(dOffsetX - expOffsetX) <= PAN_TOLERANCE_PX / cam0.scale
    && Math.abs(dOffsetY - expOffsetY) <= PAN_TOLERANCE_PX / cam0.scale,
    `dOffset=(${dOffsetX.toFixed(4)}, ${dOffsetY.toFixed(4)}) expected (${expOffsetX.toFixed(4)}, ${expOffsetY.toFixed(4)}) at scale ${cam0.scale}`);
  check(`${name}:world-top-consistent`, Math.abs(rec.dWorldTop + dOffsetY) <= STILL_EPS,
    `dWorldTop=${rec.dWorldTop} vs -dOffsetY=${-dOffsetY}`);
  if (selBefore) {
    const selAfter = await selectionIds(page);
    rec.selectionAfter = selAfter;
    check(`${name}:selection-unchanged`,
      selAfter.length === selBefore.length && selBefore.every((id) => selAfter.includes(id)),
      `selected before=[${selBefore.join(",")}] after=[${selAfter.join(",")}] (a pan/drag must never select)`);
  }
}

// ------------------------------------------------------- context with args

/** openContext mirror for cases that need EXTRA browser launch args (the
 *  webgl-disabled fallback). Identical discipline to capture.mjs
 *  openContext: identical persistence seeds, loopback-only routing with
 *  blocked-request counting, and a close that also closes the browser. */
async function openContextWithArgs(config, server, { blocked, extraBrowserArgs, seedUiState = true }) {
  const browser = await chromium.launch({
    headless: true, args: [...BROWSER_ARGS, ...extraBrowserArgs],
  });
  const context = await browser.newContext({
    viewport: config.viewport ?? CAPTURE_DEFAULTS.viewport,
    deviceScaleFactor: config.deviceScaleFactor ?? CAPTURE_DEFAULTS.deviceScaleFactor,
    reducedMotion: config.reducedMotion ?? CAPTURE_DEFAULTS.reducedMotion,
    timezoneId: config.timezoneId ?? CAPTURE_DEFAULTS.timezoneId,
  });
  await context.addInitScript(({ theme, font, seedUiState }) => {
    try { window.localStorage.setItem("darkforest.theme", theme); } catch { /* optional */ }
    try { window.localStorage.setItem("darkforest.font", font); } catch { /* optional */ }
    if (seedUiState) {
      try {
        window.sessionStorage.setItem("darkforest.ui",
          JSON.stringify({ version: 5, palette: theme }));
      } catch { /* optional */ }
    }
  }, {
    theme: config.theme ?? CAPTURE_DEFAULTS.theme,
    font: config.font ?? CAPTURE_DEFAULTS.font,
    seedUiState,
  });
  const allowedOrigin = server.origin;
  await context.route("**/*", (route) => {
    const url = route.request().url();
    let origin = null;
    try { origin = new URL(url).origin; } catch { /* malformed */ }
    if (origin === allowedOrigin) { route.continue(); return; }
    if (blocked) blocked.push({ url: url.slice(0, 200) });
    route.abort();
  });
  const origClose = context.close.bind(context);
  context.close = async () => {
    try { await origClose(); } finally { await browser.close().catch(() => {}); }
  };
  return context;
}

// ---------------------------------------------------------------- case body

/**
 * One serial case: fresh isolated context + page, frozen clock, bounded
 * readiness, the gesture, raw observations, bounded settled proof
 * screenshot, failure evidence. Returns the case record; NEVER throws
 * past this boundary (the run aggregates).
 */
async function runCase(name, config, server, fixture, body, {
  extraBrowserArgs = null, seedUiState = true,
} = {}) {
  const rec = {
    name,
    ok: false,
    phase: "pre-open",
    observations: {},
    assertions: [],
    diagnostics: [],
    blocked: [],
    settledScreenshot: null,
    error: null,
  };
  const check = (assertName, ok, detail) => {
    rec.assertions.push({ name: assertName, ok: !!ok, detail: String(detail ?? "") });
  };
  const obs = (key, value) => { rec.observations[key] = value; };

  // [M6-CONNECTION-GATE-20261225-1141]: A's health API gates EVERY case on
  // the rewrite side. A gate failure is a FAILED assertion (never a pass),
  // propagates to rec.ok via the final verdict, and retains fresh diagnostic
  // screenshot evidence (first capture wins; the thrown-error path keeps it).
  const healthGate = async (phase) => {
    try {
      await requireHealthy(page, "rewrite", phase);
      check(`connection-health-${phase}`, true, "rewrite healthy at this gate");
    } catch (err) {
      check(`connection-health-${phase}`, false, String(err?.message ?? err));
      rec.ok = false;
      if (!rec.diagnosticBuffer) {
        try {
          rec.diagnosticBuffer = await page.screenshot();
        } catch { /* page gone */ }
      }
    }
  };

  let page = null;
  let context = null;
  try {
    context = extraBrowserArgs
      ? await openContextWithArgs(config, server, {
          blocked: rec.blocked, extraBrowserArgs, seedUiState,
        })
      : await openContext(config, server, { seedUiState, blocked: rec.blocked });
    page = await context.newPage();
    attachDiagnostics(page, rec.diagnostics);
    // Health watch arms on the FRESH page BEFORE any navigation (A's API).
    rec.phase = "watch-health";
    await watchHealth(page, "rewrite");
    rec.phase = "freeze-clock";
    await freezeClock(page, fixture);
    rec.phase = "goto";
    await page.goto(`${server.origin}/rewrite/`, { waitUntil: "domcontentloaded" });
    rec.phase = "readiness";
    await readiness(page);
    await healthGate("readiness");
    rec.phase = "body";
    await body(page, { check, obs, canvasBox, cameraProbe, settleCamera, settleScreenshot });
    await healthGate("post-interactions");
    rec.phase = "settle-proof";
    // Settled PROOF screenshot: identical settling rule as the paired
    // capture (bounded; the run refuses to fake stability). Health gates
    // bracket the proof settle (A also instruments settleScreenshot).
    await healthGate("pre-settle");
    const settled = await settleScreenshot(page);
    await healthGate("post-settle");
    rec.settledScreenshot = settled.buffer;
    obs("settleMs", settled.settleMs);
    obs("settleIterations", settled.iterations);
    rec.ok = rec.assertions.every((a) => a.ok);
  } catch (err) {
    rec.error = String(err?.message ?? err);
    rec.ok = false;
    // Fresh failure evidence: diagnostic screenshot + bounded console
    // excerpt (synthetic page content only — no secrets or private logs).
    if (page && rec.phase !== "pre-open" && rec.phase !== "goto") {
      try {
        rec.diagnosticBuffer = await page.screenshot();
      } catch { /* page gone */ }
    }
  } finally {
    if (context) await context.close().catch(() => {});
  }
  // Global per-case hygiene: zero page errors, zero non-favicon console
  // errors, zero blocked (external) requests. Favicon 404 noise is the
  // only tolerated console error class (the shell has no favicon link;
  // the fake server 404s it) — documented, not relaxed for app errors.
  const pageErrors = rec.diagnostics.filter((d) => d.kind === "pageerror");
  const consoleErrors = rec.diagnostics.filter(
    (d) => d.kind === "console" && d.type === "error"
      && !/favicon/i.test(d.text ?? ""),
  );
  check("no-page-errors", pageErrors.length === 0,
    JSON.stringify(pageErrors.slice(0, 3)));
  check("no-console-errors", consoleErrors.length === 0,
    JSON.stringify(consoleErrors.slice(0, 3)));
  check("no-external-requests", rec.blocked.length === 0,
    JSON.stringify(rec.blocked.slice(0, 3)));
  // Final verdict: EVERY assertion (case body + global hygiene) must pass.
  rec.ok = rec.assertions.every((a) => a.ok);
  return rec;
}

// ------------------------------------------------------------------- cases

/** 1. DEFAULT graph mode is the real WebGL2 graph — NOT the accessible
 *  list workaround (list view closed, GL context live, hits published). */
async function caseDefaultGraph(page, h) {
  const { check, obs } = h;
  const state = await page.evaluate(() => {
    const root = document.querySelector("#dark-forest-root .darkforest-screen");
    const canvas = document.querySelector("canvas.progressive-canvas");
    let gl2 = false;
    try { gl2 = !!canvas?.getContext("webgl2"); } catch { gl2 = false; }
    let hits = null;
    try { hits = JSON.parse(window.__dfHits ?? "null"); } catch { hits = null; }
    return {
      listView: root?.getAttribute("data-list-view") ?? null,
      webgl2: gl2,
      hitCount: Array.isArray(hits) ? hits.length : null,
      bandListHidden: document.querySelector(".band-list")?.hasAttribute("hidden") ?? null,
      zoomLevel: document.querySelector("#zoom-level")?.textContent?.trim() ?? null,
    };
  });
  obs("defaultGraphState", state);
  check("default-graph-list-view-closed", state.listView === "false",
    `data-list-view=${state.listView} (the DEFAULT must be the graph, never the list workaround)`);
  check("default-graph-webgl2-active", state.webgl2 === true,
    `webgl2=${state.webgl2} bandListHidden=${state.bandListHidden}`);
  check("default-graph-hits-published", state.hitCount !== null && state.hitCount > 0,
    `__dfHits entries=${state.hitCount}`);
  check("default-graph-band-list-out-of-layout", state.bandListHidden === true,
    `band-list hidden=${state.bandListHidden}`);
  check("default-graph-zoom-100", state.zoomLevel === "100%",
    `#zoom-level=${state.zoomLevel}`);
  const cam = await h.cameraProbe(page);
  obs("cameraAtLoad", cam);
  check("default-graph-camera-identity",
    cam && Math.abs(cam.scale - 1) < 1e-9 && Math.abs(cam.offsetX) < 1e-9 && Math.abs(cam.offsetY) < 1e-9,
    `scale=${cam?.scale} x=${cam?.offsetX} y=${cam?.offsetY}`);
  check("default-graph-reduced-motion-probe", cam?.motion === "reduced",
    `data-motion=${cam?.motion} (reducedMotion context snaps the camera)`);
  // USABLE FULL-WIDTH forest: the canvas must fill its forest column (no
  // empty gap) and, with the inspector collapsed by default (B), the forest
  // must span the workspace — never an empty column beside it.
  const layout = await page.evaluate(() => {
    const rect = (sel) => {
      const el = document.querySelector(sel);
      if (!el) return null;
      const r = el.getBoundingClientRect();
      return { x: r.x, y: r.y, width: r.width, height: r.height };
    };
    const sep = document.querySelector("#m6-resize-details");
    const sepRect = sep ? sep.getBoundingClientRect() : null;
    return {
      canvas: rect("canvas.progressive-canvas"),
      forestCol: rect(".m6-forest-col"),
      workspace: rect(".m6-workspace"),
      region: rect('[data-region="progressive"]'),
      separatorVisible: !!(sepRect && sepRect.width > 0 && sepRect.height > 0),
      inspectorCol: rect("#m6-inspector-col"),
    };
  });
  obs("defaultGraphLayout", layout);
  check("forest-column-nonempty",
    layout.forestCol !== null && layout.forestCol.width > 0 && layout.canvas !== null
      && layout.canvas.width > 0,
    `forestCol=${JSON.stringify(layout.forestCol)} canvas=${JSON.stringify(layout.canvas)}`);
  if (layout.forestCol && layout.canvas) {
    check("canvas-fills-forest-column",
      layout.canvas.width >= 0.9 * layout.forestCol.width,
      `canvas width ${layout.canvas.width} vs forest column ${layout.forestCol.width} (ratio ${(layout.canvas.width / layout.forestCol.width).toFixed(3)})`);
  }
  if (!layout.separatorVisible) {
    // Inspector collapsed (default): the forest must span the workspace.
    check("full-width-forest-when-inspector-collapsed",
      layout.canvas !== null && layout.workspace !== null
        && layout.canvas.width >= 0.9 * layout.workspace.width,
      `canvas width ${layout.canvas?.width} vs workspace ${layout.workspace?.width} (separator hidden, no empty inspector column)`);
  } else {
    // Inspector open: the forest column must still be usable (no empty
    // column) — the canvas fills it and the workspace is fully accounted.
    check("usable-forest-with-open-inspector",
      layout.canvas !== null && layout.forestCol !== null && layout.workspace !== null
        && layout.canvas.width >= 0.9 * layout.forestCol.width
        && layout.forestCol.width + (layout.inspectorCol?.width ?? 0) <= layout.workspace.width + 2,
      `forestCol=${layout.forestCol?.width} inspectorCol=${layout.inspectorCol?.width} workspace=${layout.workspace?.width}`);
  }
}

/** 2. Desktop KEYBOARD camera pan (arrows) in the DEFAULT graph.
 *  The camera keydown handler lives on [data-region="progressive"]; it
 *  receives events from focused descendants. Reachability is MEASURED:
 *  the region is only keyboard-reachable if a focusable node exists inside
 *  it (rows only exist with the list open). If focus cannot land inside
 *  the region, this case FAILS with the raw activeElement observation —
 *  no state is forced to make it pass. */
async function caseKeyboardPan(page, h) {
  const { check, obs } = h;
  const focusProbe = await page.evaluate(() => {
    const region = document.querySelector('[data-region="progressive"]');
    if (!region) return { regionFound: false };
    region.focus();
    const ae = document.activeElement;
    const inside = ae === region || region.contains(ae);
    return {
      regionFound: true,
      regionTabbable: region.tabIndex >= 0,
      focusLandedInsideRegion: inside,
      activeElement: ae ? `${ae.tagName.toLowerCase()}${ae.id ? `#${ae.id}` : ""}${ae.className ? `.${String(ae.className).split(" ")[0]}` : ""}` : null,
      activeIsRow: !!(ae && ae.hasAttribute && ae.hasAttribute("data-m2-id")),
    };
  });
  obs("keyboardReachability", focusProbe);
  if (!focusProbe.regionFound || !focusProbe.focusLandedInsideRegion) {
    check("keyboard-camera-pan-reachable", false,
      `region focus did NOT land inside [data-region="progressive"]: ${JSON.stringify(focusProbe)} — ` +
      `the DEFAULT graph mounts no focusable node inside the region (band list closed), so arrow-key ` +
      `camera pan is unreachable by real user actions; reported as a product gap, not forced`);
    return;
  }
  check("keyboard-camera-pan-reachable", true, JSON.stringify(focusProbe));
  const cam0 = await settleCamera(page);
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("ArrowDown");
  const cam1 = await settleCamera(page);
  await page.keyboard.press("ArrowUp");
  const cam2 = await settleCamera(page);
  obs("keyboardPanCameras", { before: cam0, down3: cam1, up1: cam2 });
  const downDelta = cam1.worldTop - cam0.worldTop;
  const upDelta = cam2.worldTop - cam1.worldTop;
  check("keyboard-arrowdown-pans-into-content", downDelta > 0,
    `worldTop ${cam0.worldTop} -> ${cam1.worldTop} (delta ${downDelta}; 3 presses)`);
  check("keyboard-arrowup-pans-back", upDelta < 0,
    `worldTop ${cam1.worldTop} -> ${cam2.worldTop} (delta ${upDelta}; 1 press)`);
  check("keyboard-pan-scale-preserving",
    Math.abs(cam1.scale - cam0.scale) < 1e-9 && Math.abs(cam2.scale - cam0.scale) < 1e-9,
    `scale ${cam0.scale} -> ${cam1.scale} -> ${cam2.scale}`);
}

/** 3. REAL mouse drag pan (threshold pointer drag) + wheel pan, desktop. */
async function caseMouseDragWheel(page, h) {
  const { check, obs } = h;
  const box = await h.canvasBox(page);
  const cx = box.x + box.width / 2;
  // Gesture points must land on the REAL unobstructed canvas — never the
  // plant-dock backdrop at the viewport top (B's overlay).
  const base = await pickGesturePoint(page, box, {
    preferred: { x: cx, y: box.y + box.height * 0.65 },
  });
  obs("dragWheelPointPick", base);
  if (!base.point) {
    check("gesture-point-unobstructed", false,
      `no canvas point reachable for the drag: obstruction=${base.obstruction}`);
    return;
  }
  check("gesture-point-unobstructed", true, JSON.stringify(base));
  const sx = base.point.x;
  const sy = base.point.y;
  const cam0 = await settleCamera(page);
  // Real pointer drag UPWARD (reveals content below; grab semantics move
  // content WITH the pointer). Steps exceed the 4px drag threshold.
  await page.mouse.move(sx, sy);
  await page.mouse.down();
  await page.mouse.move(sx, sy - 60, { steps: 6 });
  await page.mouse.move(sx, sy - 140, { steps: 6 });
  await page.mouse.up();
  const cam1 = await settleCamera(page);
  // The wheel fires where the pointer ends: if the drag end is covered by
  // an overlay, move (real mouse action) to a fresh unobstructed point.
  const endClear = await page.evaluate(({ x, y }) =>
    document.elementFromPoint(x, y) === document.querySelector("canvas.progressive-canvas"),
  { x: sx, y: sy - 140 });
  let wheelPoint = { x: sx, y: sy - 140 };
  if (!endClear) {
    const repick = await pickGesturePoint(page, box, {});
    if (repick.point) {
      wheelPoint = repick.point;
      await page.mouse.move(wheelPoint.x, wheelPoint.y);
    }
  }
  obs("wheelPoint", { wheelPoint, dragEndClear: endClear });
  // Real wheel DOWN: wheel down reveals content below.
  await page.mouse.wheel(0, 240);
  const cam2 = await settleCamera(page);
  obs("dragWheelCameras", { before: cam0, afterDrag: cam1, afterWheel: cam2 });
  const dragDelta = cam1.worldTop - cam0.worldTop;
  const wheelDelta = cam2.worldTop - cam1.worldTop;
  check("mouse-drag-pans-content", dragDelta > 0,
    `worldTop ${cam0.worldTop} -> ${cam1.worldTop} (delta ${dragDelta} for a 140px upward drag)`);
  check("wheel-pans-content", wheelDelta > 0,
    `worldTop ${cam1.worldTop} -> ${cam2.worldTop} (delta ${wheelDelta} for wheel +240)`);
  check("vertical-gestures-keep-x",
    Math.abs(cam1.offsetX - cam0.offsetX) < 1e-6 && Math.abs(cam2.offsetX - cam1.offsetX) < 1e-6,
    `offsetX ${cam0.offsetX} -> ${cam1.offsetX} -> ${cam2.offsetX}`);
  // A >threshold drag must NOT click-select (threshold discipline).
  const selected = await page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")]
      .filter((el) => el.getAttribute("data-selected") === "true")
      .map((el) => el.getAttribute("data-m2-id")));
  obs("selectedAfterDragWheel", selected);
  check("drag-does-not-select", selected.length === 0,
    `selected=[${selected.join(",")}] (a 140px drag must never become a click)`);
}

/** 4. Inspector separator (#m6-resize-details) KEYBOARD resize. */
async function caseSliderResizeKeyboard(page, h) {
  const { check, obs } = h;
  // B closes the unselected graph inspector by default (original parity):
  // the separator leaves layout while collapsed. Open it through the REAL
  // toolbar toggle first; if the toggle is not clickable, FAIL with the raw
  // observation — never mask an unclickable control.
  const sepState = () => page.evaluate(() => {
    const el = document.querySelector("#m6-resize-details");
    if (!el) return { found: false, visible: false };
    const r = el.getBoundingClientRect();
    return { found: true, visible: r.width > 0 && r.height > 0,
      rect: { x: r.x, y: r.y, width: r.width, height: r.height } };
  });
  let sep = await sepState();
  if (!sep.visible) {
    const toggle = await page.evaluate(() => {
      const b = document.querySelector('[data-action="toggle-details"]');
      if (!b) return { found: false };
      const r = b.getBoundingClientRect();
      const st = getComputedStyle(b);
      return {
        found: true,
        visible: r.width > 0 && r.height > 0 && st.display !== "none" && st.visibility !== "hidden",
        disabled: b.hasAttribute("disabled"),
        rect: { x: r.x, y: r.y, width: r.width, height: r.height },
      };
    });
    obs("inspectorCollapsedProbe", { separator: sep, toggle });
    check("inspector-openable-by-real-toggle", toggle.found === true && toggle.visible === true && toggle.disabled === false,
      `separator hidden (inspector collapsed by default); toggle-details button: ${JSON.stringify(toggle)}`);
    if (!(toggle.found && toggle.visible && !toggle.disabled)) return;
    await page.click('[data-action="toggle-details"]');
    await page.waitForFunction(() => {
      const el = document.querySelector("#m6-resize-details");
      if (!el) return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    }, null, { timeout: 10000 });
    sep = await sepState();
    obs("separatorAfterToggle", sep);
    check("separator-visible-after-real-toggle-click", sep.visible === true,
      JSON.stringify(sep));
    if (!sep.visible) return;
  } else {
    obs("inspectorCollapsedProbe", { separator: sep, note: "separator already visible" });
  }
  const read = () => page.evaluate(() => {
    const el = document.querySelector("#m6-resize-details");
    const canvas = document.querySelector("canvas.progressive-canvas");
    const root = document.querySelector("#dark-forest-root .darkforest-screen");
    return {
      valueNow: el ? Number(el.getAttribute("aria-valuenow")) : null,
      valueMin: el ? Number(el.getAttribute("aria-valuemin")) : null,
      valueMax: el ? Number(el.getAttribute("aria-valuemax")) : null,
      canvasWidth: canvas ? canvas.getBoundingClientRect().width : null,
      inspectorVar: root ? root.getAttribute("style") : null,
    };
  });
  const r0 = await read();
  await page.focus("#m6-resize-details");
  await page.keyboard.press("ArrowLeft"); // expand: separator moves left
  const r1 = await read();
  await page.keyboard.press("ArrowRight"); // shrink back
  const r2 = await read();
  obs("resizeObservations", { before: r0, afterLeft: r1, afterRight: r2 });
  check("separator-keyboard-expand", r1.valueNow === r0.valueNow + 16,
    `aria-valuenow ${r0.valueNow} -> ${r1.valueNow} (ArrowLeft step 16)`);
  check("separator-keyboard-expand-shrinks-canvas",
    r1.canvasWidth !== null && r0.canvasWidth !== null
      && Math.abs((r0.canvasWidth - r1.canvasWidth) - 16) <= 2,
    `canvas width ${r0.canvasWidth} -> ${r1.canvasWidth}`);
  check("separator-keyboard-restore", Math.abs(r2.valueNow - r0.valueNow) <= 1,
    `aria-valuenow ${r1.valueNow} -> ${r2.valueNow} (ArrowRight restores)`);
  check("separator-bounds", r0.valueMin === 260 && r0.valueMax === 640,
    `valuemin=${r0.valueMin} valuemax=${r0.valueMax}`);
}

/** 5. Ctrl-wheel POINTER-ANCHORED zoom against the published camera.
 *  Semantics (explicit, per core Camera + ForestCameraInput):
 *    - the camera probe (data-camera-scale/x/y) is the LIVE camera;
 *    - screen coordinates are CANVAS-LOCAL CSS px (surface rect, never the
 *      mount container);
 *    - inverse: world = (screenLocal / scale) - offset;
 *    - forward: screen = (world + offset) * scale;
 *    - ctrl-wheel factor = exp(-deltaY * 0.01) per event;
 *  the world point under the pointer before/after must stay within
 *  <= 2 CSS px per axis. Raw before/after observations are recorded.
 *  Independent cross-check: the published __dfHits pick rect of the card
 *  under the pointer must still contain the pointer after the zoom. */
async function caseCtrlWheelAnchor(page, h, fixture, selectedId) {
  const { check, obs } = h;
  const stable = await waitForStableHit(page, selectedId);
  const box = await h.canvasBox(page);
  // Anchor INSIDE the card's pick rect, on the real unobstructed canvas
  // (never the plant-dock backdrop): bounded scan inside the hit rect.
  const anchorPick = await pickGesturePoint(page, box, {
    rect: { x: stable.hit.x, y: stable.hit.y, w: stable.hit.w, h: stable.hit.h },
    preferred: {
      x: box.x + stable.hit.x + stable.hit.w / 2,
      y: box.y + stable.hit.y + stable.hit.h / 2,
    },
  });
  obs("anchorPointPick", anchorPick);
  if (!anchorPick.point) {
    check("anchor-point-unobstructed", false,
      `no unobstructed point inside the hit rect: obstruction=${anchorPick.obstruction} hit=${JSON.stringify(stable.hit)}`);
    return;
  }
  const anchorClient = anchorPick.point;
  const cam0 = await settleCamera(page);
  const local0 = { x: anchorClient.x - box.x, y: anchorClient.y - box.y };
  const world = pageToWorld(cam0, local0.x, local0.y);
  obs("anchorSetup", { selectedId, stableHit: stable.hit, canvasBox: box, anchorClient, cameraBefore: cam0, worldPoint: world });

  // Real ctrl-wheel at the pointer: hold Control, wheel one notch, release.
  await page.mouse.move(anchorClient.x, anchorClient.y);
  await page.keyboard.down("Control");
  await page.mouse.wheel(0, -30);
  await page.keyboard.up("Control");
  const cam1 = await settleCamera(page);
  const localAfter = worldToPage(cam1, world.x, world.y);
  const predictedClient = { x: box.x + localAfter.x, y: box.y + localAfter.y };
  const offX = Math.abs(predictedClient.x - anchorClient.x);
  const offY = Math.abs(predictedClient.y - anchorClient.y);
  obs("anchorZoomCameras", { cameraAfter: cam1, predictedClient, anchorClient, offsetPx: { x: offX, y: offY } });
  const scaleRatio = cam1.scale / cam0.scale;
  check("ctrl-wheel-zooms-in", cam1.scale > cam0.scale,
    `scale ${cam0.scale} -> ${cam1.scale} (ratio ${scaleRatio})`);
  check("ctrl-wheel-anchor-x-within-2px", offX <= ANCHOR_BUDGET_PX,
    `measured offset x=${offX.toFixed(4)} px (predicted ${JSON.stringify(predictedClient)} vs anchor ${JSON.stringify(anchorClient)})`);
  check("ctrl-wheel-anchor-y-within-2px", offY <= ANCHOR_BUDGET_PX,
    `measured offset y=${offY.toFixed(4)} px`);
  // Independent pick-rect cross-check: the SAME card must still contain
  // the pointer (exact by construction: same camera, same world point).
  const stable2 = await waitForStableHit(page, selectedId);
  const hit2 = stable2.hit;
  const inside = anchorClient.x >= box.x + hit2.x
    && anchorClient.x <= box.x + hit2.x + hit2.w
    && anchorClient.y >= box.y + hit2.y
    && anchorClient.y <= box.y + hit2.y + hit2.h;
  obs("anchorPickRectCrossCheck", { hitAfter: hit2, pointerStillInsideCard: inside });
  check("ctrl-wheel-pick-rect-still-contains-pointer", inside === true,
    `hitAfter=${JSON.stringify(hit2)} pointer=${JSON.stringify(anchorClient)} (canvas-local rect, __dfHits)`);
}

/** 6. REAL selection + inspector history via a real GL card click. */
async function caseSelectionHistory(page, h, fixture, selectedId) {
  const { check, obs } = h;
  const stable = await waitForStableHit(page, selectedId);
  const box = await h.canvasBox(page);
  // Click INSIDE the card's pick rect on the real unobstructed canvas.
  const pointPick = await pickGesturePoint(page, box, {
    rect: { x: stable.hit.x, y: stable.hit.y, w: stable.hit.w, h: stable.hit.h },
    preferred: {
      x: box.x + stable.hit.x + stable.hit.w / 2,
      y: box.y + stable.hit.y + stable.hit.h / 2,
    },
  });
  obs("selectionPointPick", pointPick);
  if (!pointPick.point) {
    check("selection-point-unobstructed", false,
      `no unobstructed point inside the hit rect: obstruction=${pointPick.obstruction} hit=${JSON.stringify(stable.hit)}`);
    return;
  }
  const point = pointPick.point;
  await page.mouse.click(point.x, point.y);
  await page.waitForFunction(
    (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
    selectedId, { timeout: 10000 },
  );
  await page.waitForFunction(
    () => (document.querySelector(".summary")?.textContent ?? "").trim().length > 0,
    null, { timeout: 10000 },
  );
  await page.waitForFunction(
    () => document.querySelectorAll("[data-history-row]").length > 0,
    null, { timeout: 10000 },
  );
  const state = await page.evaluate((id) => ({
    selectedRow: document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") ?? null,
    summary: (document.querySelector(".summary")?.textContent ?? "").trim().slice(0, 200),
    historyRows: document.querySelectorAll("[data-history-row]").length,
  }), selectedId);
  obs("selectionObservations", { clickPoint: point, stableHit: stable.hit, state });
  check("gl-card-click-selects", state.selectedRow === "true",
    `data-selected=${state.selectedRow} for ${selectedId} (real point click at ${JSON.stringify(point)})`);
  check("inspector-summary-ready", state.summary.length > 0,
    `summary=${JSON.stringify(state.summary.slice(0, 80))}`);
  check("history-rows-land", state.historyRows > 0,
    `history rows=${state.historyRows}`);
}

/** 7. The accessible list opened via the REAL toolbar button by KEYBOARD,
 *  then roving arrow/focus traversal + Enter selection. */
async function caseListKeyboard(page, h, fixture) {
  const { check, obs } = h;
  // Keyboard-open the list: focus the REAL button, press Enter.
  await page.focus('[data-action="list-view"]');
  await page.keyboard.press("Enter");
  await page.waitForFunction(() =>
    document.querySelector("#dark-forest-root .darkforest-screen")?.getAttribute("data-list-view") === "true",
    null, { timeout: 10000 });
  const openState = await page.evaluate(() => {
    const btn = document.querySelector('[data-action="list-view"]');
    const list = document.querySelector(".band-list");
    const rows = [...document.querySelectorAll(".band-list [data-m2-id]")];
    const box = list?.getBoundingClientRect() ?? null;
    return {
      pressed: btn?.getAttribute("aria-pressed") ?? null,
      listHidden: list?.hasAttribute("hidden") ?? null,
      listVisibleHeight: box ? box.height : null,
      rowCount: rows.length,
      firstRowId: rows.length ? rows[0].getAttribute("data-m2-id") : null,
      firstRowText: rows.length ? (rows[0].textContent ?? "").trim().slice(0, 80) : null,
    };
  });
  obs("listOpenState", openState);
  check("list-button-keyboard-opens-list", openState.pressed === "true" && openState.listHidden === false,
    `aria-pressed=${openState.pressed} hidden=${openState.listHidden}`);
  check("list-is-useful-visible", openState.listVisibleHeight > 40 && openState.rowCount > 0,
    `height=${openState.listVisibleHeight} rows=${openState.rowCount} first="${openState.firstRowText}"`);

  // Tab from the button until a roving treeitem row has focus (bounded).
  let rowId = null;
  for (let i = 0; i < 40 && rowId === null; i++) {
    await page.keyboard.press("Tab");
    rowId = await page.evaluate(() => {
      const ae = document.activeElement;
      return ae && ae.matches && ae.matches("[data-m2-id]") ? ae.getAttribute("data-m2-id") : null;
    });
  }
  obs("tabReachRow", { rowId, tabsUsed: rowId !== null });
  check("keyboard-reaches-a-row", rowId !== null,
    `first focused [data-m2-id] via Tab=${rowId} (bounded 40 tabs)`);
  if (rowId === null) return;

  // Roving ArrowDown: focus moves to the NEXT row in DOM order. The focus
  // move lands asynchronously (RAF/paint), so AWAIT it with a bounded poll;
  // on timeout the last raw observation is retained and the checks fail on
  // it — no forced focus, no relaxed expectation.
  await page.keyboard.press("ArrowDown");
  const polled = await pollFocusedRow(page, rowId);
  obs("arrowDownPoll", polled);
  const after = await page.evaluate(() => {
    const ae = document.activeElement;
    const rows = [...document.querySelectorAll(".band-list [data-m2-id]")];
    const id = ae && ae.matches && ae.matches("[data-m2-id]") ? ae.getAttribute("data-m2-id") : null;
    const idx = id === null ? -1 : rows.findIndex((r) => r.getAttribute("data-m2-id") === id);
    return { id, index: idx, total: rows.length };
  });
  obs("arrowDownFocus", { before: rowId, after, timedOut: polled.timedOut });
  check("arrowdown-moves-row-focus",
    !polled.timedOut && after.id !== null && after.id !== rowId && after.index > 0,
    `focus ${rowId} -> ${after.id} (index ${after.index} of ${after.total}, timedOut=${polled.timedOut}, lastPolled=${polled.id})`);
  // The focused row MUST be the next sibling in DOM order (traversal is
  // ordered, never a jump): recompute the expected index from the live list.
  const expectedNext = await page.evaluate((id) => {
    const rows = [...document.querySelectorAll(".band-list [data-m2-id]")];
    const i = rows.findIndex((r) => r.getAttribute("data-m2-id") === id);
    return i >= 0 && i + 1 < rows.length ? rows[i + 1].getAttribute("data-m2-id") : null;
  }, rowId);
  obs("arrowDownExpectedNext", { rowId, expectedNext });
  check("arrowdown-moves-to-next-row", after.id === expectedNext,
    `focused=${after.id} expected next=${expectedNext}`);

  // Enter on the focused row selects it (real keyboard activation).
  await page.keyboard.press("Enter");
  await page.waitForFunction(
    (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
    after.id, { timeout: 10000 },
  ).catch(() => { /* asserted below */ });
  const selected = await page.evaluate((id) => ({
    selected: document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") ?? null,
    summary: (document.querySelector(".summary")?.textContent ?? "").trim().slice(0, 120),
    historyRows: document.querySelectorAll("[data-history-row]").length,
  }), after.id);
  obs("rowEnterSelection", { id: after.id, selected });
  check("row-enter-selects", selected.selected === "true",
    `data-selected=${selected.selected} for ${after.id} (the NEXT row, real Enter activation)`);
  // The real DOM focus must REMAIN on the activated row after selection
  // (patches never steal focus) — measured, not assumed.
  const focusAfterEnter = await page.evaluate(() => {
    const ae = document.activeElement;
    return ae && ae.matches && ae.matches("[data-m2-id]") ? ae.getAttribute("data-m2-id") : null;
  });
  obs("rowEnterFocusRetention", { focusAfterEnter, expected: after.id });
  check("row-enter-keeps-real-focus", focusAfterEnter === after.id,
    `activeElement row after Enter=${focusAfterEnter} (expected the selected row ${after.id})`);
  check("row-enter-history", selected.historyRows > 0 && selected.summary.length > 0,
    `historyRows=${selected.historyRows} summary=${JSON.stringify(selected.summary.slice(0, 60))}`);
}

/** 8. RAF frame intervals UNDER gesture load — DIAGNOSTIC ONLY (synthetic
 *  software renderer; SwiftShader is NOT GPU proof — carried M4 limit).
 *  Records median/p95 + raw bounded samples + retained-bytes bounds; no
 *  fps gate is applied. */
async function caseRafGestureLoad(page, h) {
  const { check, obs } = h;
  const box = await h.canvasBox(page);
  const retained0 = (await h.cameraProbe(page))?.retainedBytes ?? null;
  // Start the sampler, then drive a REAL gesture burst underneath it.
  // Gesture points stay on the real unobstructed canvas (never the plant
  // dock backdrop at the viewport top).
  const basePick = await pickGesturePoint(page, box, {
    preferred: { x: box.x + box.width / 2, y: box.y + box.height * 0.65 },
  });
  obs("rafGesturePointPick", basePick);
  if (!basePick.point) {
    check("raf-gesture-point-unobstructed", false,
      `no canvas point reachable for the gesture burst: obstruction=${basePick.obstruction}`);
    return;
  }
  const sampling = sampleRaf(page, { durationMs: 2200, maxSamples: 400 });
  const cx = basePick.point.x;
  const cy = basePick.point.y;
  for (let i = 0; i < 6; i++) {
    await page.mouse.move(cx, cy);
    await page.mouse.wheel(0, i % 2 === 0 ? 120 : -60);
    await page.mouse.move(cx, cy - 40, { steps: 3 });
    await page.mouse.down();
    await page.mouse.move(cx, cy - 90, { steps: 3 });
    await page.mouse.up();
    await page.waitForTimeout(60);
  }
  const { deltas, sampledMs } = await sampling;
  const retained1 = (await h.cameraProbe(page))?.retainedBytes ?? null;
  const finite = deltas.filter((d) => Number.isFinite(d) && d > 0);
  obs("rafGestureLoad", {
    sampledMs,
    sampleCount: deltas.length,
    finiteCount: finite.length,
    medianMs: median(finite),
    p95Ms: p95(finite),
    minMs: finite.length ? Math.min(...finite) : null,
    maxMs: finite.length ? Math.max(...finite) : null,
    rawSamples: deltas.slice(0, 400), // bounded retention of raw timings
    retainedBytesBefore: retained0,
    retainedBytesAfter: retained1,
    note: "diagnostic only: synthetic software WebGL (SwiftShader), single desktop viewport, "
      + "NOT the full-scale performance target; no fps gate applied",
  });
  check("raf-sampler-collected", finite.length >= 30,
    `finite positive deltas=${finite.length} of ${deltas.length} sampled over ${sampledMs.toFixed(0)}ms`);
  check("retained-bytes-bounded-probe",
    retained0 !== null && retained1 !== null && retained1 >= 0 && retained1 < 32 * 1024 * 1024,
    `data-retained-bytes ${retained0} -> ${retained1} (32 MiB scene-cache ceiling, diagnostic)`);
}

/** 9/10 shared mobile observations. */
async function mobileOverflowCheck(page, check, obs, key) {
  const o = await horizontalOverflow(page);
  obs(key, o);
  check(`${key}-no-horizontal-overflow`,
    o.docScrollWidth <= o.innerWidth && (o.bodyScrollWidth === null || o.bodyScrollWidth <= o.innerWidth),
    `docScrollWidth=${o.docScrollWidth} bodyScrollWidth=${o.bodyScrollWidth} innerWidth=${o.innerWidth}`);
}

/** 9. Mobile 390x844: touch DRAG pan via CDP Input.dispatchTouchEvent. */
async function caseMobileTouchDrag(page, h) {
  const { check, obs } = h;
  const box = await h.canvasBox(page);
  const cdp = await page.context().newCDPSession(page);
  await enableTouch(cdp);
  const cx = box.x + box.width / 2;
  // Touch-drag start on the real unobstructed canvas (never the plant-dock
  // backdrop overlay at the viewport top).
  const basePick = await pickGesturePoint(page, box, {
    preferred: { x: cx, y: box.y + box.height * 0.6 },
  });
  obs("mobileTouchDragPointPick", basePick);
  if (!basePick.point) {
    check("mobile-touch-point-unobstructed", false,
      `no canvas point reachable for the touch drag: obstruction=${basePick.obstruction}`);
    return;
  }
  const cy = basePick.point.y;
  const startX = basePick.point.x;
  const cam0 = await settleCamera(page);
  await touchDrag(page, cdp, { x: startX, y: cy }, { x: startX, y: cy - 160 });
  const cam1 = await settleCamera(page);
  obs("mobileTouchDragCameras", { before: cam0, after: cam1 });
  check("mobile-touch-drag-pans", cam1.worldTop > cam0.worldTop,
    `worldTop ${cam0.worldTop} -> ${cam1.worldTop} (160px upward touch drag)`);
  check("mobile-touch-drag-scale-preserving",
    Math.abs(cam1.scale - cam0.scale) < 1e-9,
    `scale ${cam0.scale} -> ${cam1.scale}`);
  await mobileOverflowCheck(page, check, obs, "mobileTouchDragOverflow");
}

/** 10. Mobile 390x844: two-pointer PINCH via CDP — scale change + pinch
 *  midpoint anchor <= 2 CSS px against the published camera inverse. */
async function caseMobilePinch(page, h) {
  const { check, obs } = h;
  const box = await h.canvasBox(page);
  const cdp = await page.context().newCDPSession(page);
  await enableTouch(cdp);
  let mid = { x: box.x + box.width / 2, y: box.y + box.height / 2 };
  // Both pinch fingers must START on the real unobstructed canvas (never
  // the plant-dock backdrop): shift the midpoint down (bounded) until both
  // finger start points hit the canvas itself.
  const midPick = await page.evaluate(({ box, mid, d0 }) => {
    const canvas = document.querySelector("canvas.progressive-canvas");
    const clear = (x, y) => document.elementFromPoint(x, y) === canvas;
    let y = mid.y;
    for (let i = 0; i < 24; i++) {
      if (clear(mid.x - d0 / 2, y) && clear(mid.x + d0 / 2, y)) {
        return { y, shifted: y !== mid.y, unobstructed: true };
      }
      y += 24;
      if (y > box.y + box.height - 8) break;
    }
    return { y: mid.y, shifted: false, unobstructed: false };
  }, { box, mid, d0: 90 });
  obs("pinchMidpointPick", midPick);
  check("pinch-fingers-unobstructed", midPick.unobstructed === true,
    JSON.stringify(midPick));
  if (!midPick.unobstructed) return;
  mid = { x: mid.x, y: midPick.y };
  const cam0 = await settleCamera(page);
  const localMid = { x: mid.x - box.x, y: mid.y - box.y };
  const world = pageToWorld(cam0, localMid.x, localMid.y);
  await touchPinch(page, cdp, mid, 90, 220);
  const cam1 = await settleCamera(page);
  const localAfter = worldToPage(cam1, world.x, world.y);
  const predicted = { x: box.x + localAfter.x, y: box.y + localAfter.y };
  const offX = Math.abs(predicted.x - mid.x);
  const offY = Math.abs(predicted.y - mid.y);
  obs("mobilePinch", {
    cameraBefore: cam0, cameraAfter: cam1,
    midpointClient: mid, worldMidpoint: world, predictedClient: predicted,
    offsetPx: { x: offX, y: offY },
    distanceRatio: 220 / 90,
    scaleRatio: cam1.scale / cam0.scale,
  });
  check("mobile-pinch-zooms", cam1.scale > cam0.scale,
    `scale ${cam0.scale} -> ${cam1.scale} (ratio ${(cam1.scale / cam0.scale).toFixed(4)} for distance ratio ${(220 / 90).toFixed(4)})`);
  check("mobile-pinch-midpoint-anchor-x-within-2px", offX <= ANCHOR_BUDGET_PX,
    `measured offset x=${offX.toFixed(4)} px`);
  check("mobile-pinch-midpoint-anchor-y-within-2px", offY <= ANCHOR_BUDGET_PX,
    `measured offset y=${offY.toFixed(4)} px`);
  await mobileOverflowCheck(page, check, obs, "mobilePinchOverflow");
}

/** 11. WebGL-disabled fallback: --disable-webgl browser must auto-reveal
 *  the accessible list and keep it FUNCTIONAL (real row click selects,
 *  history lands) — zero page errors. */
async function caseWebglDisabledFallback(page, h, fixture, selectedId) {
  const { check, obs } = h;
  const state = await page.evaluate(() => {
    const root = document.querySelector("#dark-forest-root .darkforest-screen");
    const canvas = document.querySelector("canvas.progressive-canvas");
    let gl2 = "error";
    try { gl2 = canvas ? !!canvas.getContext("webgl2") : null; } catch (e) { gl2 = `error:${e?.message ?? e}`; }
    const list = document.querySelector(".band-list");
    const box = list?.getBoundingClientRect() ?? null;
    return {
      listView: root?.getAttribute("data-list-view") ?? null,
      webgl2: gl2,
      listHidden: list?.hasAttribute("hidden") ?? null,
      listHeight: box ? box.height : null,
      rowCount: document.querySelectorAll(".band-list [data-m2-id]").length,
    };
  });
  obs("webglDisabledState", state);
  check("webgl2-unavailable", state.webgl2 === false || String(state.webgl2).startsWith("error"),
    `canvas.getContext("webgl2") -> ${JSON.stringify(state.webgl2)} under --disable-webgl`);
  check("fallback-auto-reveals-list", state.listView === "true" && state.listHidden === false && state.listHeight > 40,
    `data-list-view=${state.listView} hidden=${state.listHidden} height=${state.listHeight}`);
  check("fallback-list-has-rows", state.rowCount > 0, `rows=${state.rowCount}`);
  // REAL row click (mouse) selects + history lands — functional fallback.
  const rowId = await page.evaluate(() => {
    const rows = [...document.querySelectorAll(".band-list [data-m2-id]")];
    return rows.length ? rows[0].getAttribute("data-m2-id") : null;
  });
  obs("fallbackRowPicked", { rowId, selectedIdHint: selectedId });
  if (rowId === null) {
    check("fallback-row-click-selects", false, "no row mounted to click");
    return;
  }
  await page.click(`.band-list [data-m2-id="${rowId}"]`);
  await page.waitForFunction(
    (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
    rowId, { timeout: 10000 },
  );
  await page.waitForFunction(
    () => document.querySelectorAll("[data-history-row]").length > 0,
    null, { timeout: 10000 },
  );
  const after = await page.evaluate((id) => ({
    selected: document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") ?? null,
    historyRows: document.querySelectorAll("[data-history-row]").length,
  }), rowId);
  obs("fallbackSelection", after);
  check("fallback-row-click-selects", after.selected === "true",
    `data-selected=${after.selected} for ${rowId} (real mouse click on the revealed list row)`);
  check("fallback-history-lands", after.historyRows > 0, `history rows=${after.historyRows}`);
}

/** 12. REAL-1 trackpad PAN MATRIX (desktop; independent synthetic twin of
 *  real-wheel.mjs). Direction contract verified against ForestCameraInput
 *  (C-REAL-1): +deltaX => viewport RIGHT / graph+cards LEFT, negative
 *  reverses, diagonal pans BOTH axes, vertical keeps "wheel down reveals
 *  content below". BOUNDS ARE ACCOUNTED FOR: the identity camera puts the
 *  viewport anchor exactly at the content floor (world 0 on both axes —
 *  M6Window.bounds), so the two explicit clamp probes FIRST prove the clamp
 *  holds, then a headroom-managed go-d/come-back-d/2 sequence guarantees
 *  REAL scroll movement in BOTH directions on every axis. Every step is
 *  measured (published camera + __dfHits rigid card translation); the
 *  selection never changes. Native touch pinch stays on the mobile side
 *  (case 10 mobile-pinch-390x844); desktop ctrl-wheel is the trackpad-pinch
 *  path (cases 5 + 14). */
async function caseTrackpadPanMatrix(page, h) {
  const { check, obs } = h;
  const cam00 = await h.settleCamera(page);
  obs("trackpadMatrixCameraAtStart", cam00);
  const identity = !!cam00 && Math.abs(cam00.scale - 1) < 1e-9
    && Math.abs(cam00.offsetX) < 1e-9 && Math.abs(cam00.offsetY) < 1e-9;
  check("trackpad-matrix-identity-start", identity,
    `scale=${cam00?.scale} x=${cam00?.offsetX} y=${cam00?.offsetY} (fresh default camera; the bounds design assumes identity)`);
  if (!identity) return;
  const box = await h.canvasBox(page);
  const pick = await pickGesturePoint(page, box, {
    preferred: { x: box.x + box.width / 2, y: box.y + box.height * 0.65 },
  });
  obs("trackpadMatrixGesturePoint", pick);
  if (!pick.point) {
    check("trackpad-matrix-gesture-point", false, `obstruction=${pick.obstruction}`);
    return;
  }
  const sel0 = await selectionIds(page);
  await motionPanStep(page, h, pick.point, { name: "bounds-clamp-left", kind: "wheel", dx: -240, dy: 0, expect: { cardDx: 0, cardDy: 0 }, clamp: true }, sel0);
  await motionPanStep(page, h, pick.point, { name: "bounds-clamp-top", kind: "wheel", dx: 0, dy: -240, expect: { cardDx: 0, cardDy: 0 }, clamp: true }, sel0);
  // Horizontal: +deltaX => viewport RIGHT / cards LEFT, then the REVERSE
  // at half magnitude (anchor 240 > 0 => headroom guaranteed).
  await motionPanStep(page, h, pick.point, { name: "horizontal-plus-deltax-view-right", kind: "wheel", dx: 240, dy: 0, expect: { cardDx: -240, cardDy: 0 } }, sel0);
  await motionPanStep(page, h, pick.point, { name: "horizontal-minus-deltax-reverses", kind: "wheel", dx: -120, dy: 0, expect: { cardDx: 120, cardDy: 0 } }, sel0);
  // Diagonal: BOTH axes at once, then the reverse (anchor 280/160 -> 200/80).
  await motionPanStep(page, h, pick.point, { name: "diagonal-both-axes", kind: "wheel", dx: 160, dy: 160, expect: { cardDx: -160, cardDy: -160 } }, sel0);
  await motionPanStep(page, h, pick.point, { name: "diagonal-reverse", kind: "wheel", dx: -80, dy: -80, expect: { cardDx: 80, cardDy: 80 } }, sel0);
  // Vertical: wheel down reveals content BELOW (worldTop +), then up.
  await motionPanStep(page, h, pick.point, { name: "vertical-down-reveals-below", kind: "wheel", dx: 0, dy: 200, expect: { cardDx: 0, cardDy: -200 } }, sel0);
  await motionPanStep(page, h, pick.point, { name: "vertical-up-reveals-above", kind: "wheel", dx: 0, dy: -100, expect: { cardDx: 0, cardDy: 100 } }, sel0);
}

/** 13. REAL-1 horizontal MOUSE DRAG (desktop): grab semantics — content
 *  moves WITH the pointer (panBy(dx, dy)). From the identity camera a RIGHT
 *  drag is clamped at the content floor (anchor 0), so the sequence goes
 *  LEFT first (creates headroom 0 -> 140), then RIGHT (140 -> 70), then
 *  LEFT again (70 -> 140) — real movement in BOTH directions, every step
 *  measured, selection never changes, scale/worldTop preserved. */
async function caseMouseDragHorizontal(page, h) {
  const { check, obs } = h;
  const cam00 = await h.settleCamera(page);
  obs("dragHorizontalCameraAtStart", cam00);
  const identity = !!cam00 && Math.abs(cam00.scale - 1) < 1e-9
    && Math.abs(cam00.offsetX) < 1e-9 && Math.abs(cam00.offsetY) < 1e-9;
  check("drag-horizontal-identity-start", identity,
    `scale=${cam00?.scale} x=${cam00?.offsetX} y=${cam00?.offsetY}`);
  if (!identity) return;
  const box = await h.canvasBox(page);
  const pick = await pickGesturePoint(page, box, {
    preferred: { x: box.x + box.width * 0.4, y: box.y + box.height * 0.55 },
  });
  obs("dragHorizontalGesturePoint", pick);
  if (!pick.point) {
    check("drag-horizontal-gesture-point", false, `obstruction=${pick.obstruction}`);
    return;
  }
  const sel0 = await selectionIds(page);
  await motionPanStep(page, h, pick.point, { name: "drag-left-140", kind: "drag", dx: -140, dy: 0 }, sel0);
  await motionPanStep(page, h, pick.point, { name: "drag-right-70", kind: "drag", dx: 70, dy: 0 }, sel0);
  await motionPanStep(page, h, pick.point, { name: "drag-left-70-again", kind: "drag", dx: -70, dy: 0 }, sel0);
  const camEnd = await h.settleCamera(page);
  check("drag-horizontal-scale-preserved", Math.abs(camEnd.scale - cam00.scale) < 1e-9,
    `scale ${cam00.scale} -> ${camEnd.scale}`);
  check("drag-horizontal-world-top-untouched", Math.abs(camEnd.worldTop - cam00.worldTop) <= STILL_EPS,
    `worldTop ${cam00.worldTop} -> ${camEnd.worldTop} (horizontal drags never move y)`);
}

/** 14. REAL-1 ctrl-wheel (trackpad-pinch path) POINTER-ANCHORED zoom at a
 *  MEASURED card point, INDEPENDENT of the selected-node case 5: a stable
 *  __dfHits card rect (any fully-visible card, bounded poll), an
 *  unobstructed point inside it, real ctrl-wheel -30 (factor exp(0.3));
 *  the world point under the pointer stays fixed (<= 2 CSS px per axis,
 *  published inverse) and the card's pick rect must still contain the
 *  pointer after the zoom. Native two-finger touch pinch is the mobile
 *  case (mobile-pinch-390x844) — desktop cannot dispatch native touch
 *  pinch without CDP touch emulation. */
async function caseCtrlWheelAnchorIndependent(page, h) {
  const { check, obs } = h;
  const box = await h.canvasBox(page);
  let stable = null;
  let lastJson = null;
  const deadline = Date.now() + 15000;
  for (;;) {
    const hits = await hitsSnapshot(page);
    // Hit rects are CANVAS-LOCAL: fully visible == inside the canvas box.
    const candidate = (Array.isArray(hits) ? hits : []).find((c) =>
      c && Number.isFinite(c.x) && Number.isFinite(c.y)
      && c.w > 4 && c.h > 4
      && c.x >= 0 && c.y >= 0
      && c.x + c.w <= box.width && c.y + c.h <= box.height);
    const json = candidate ? JSON.stringify(candidate) : null;
    if (json && json === lastJson) { stable = candidate; break; }
    lastJson = json;
    if (Date.now() > deadline) break;
    await page.waitForTimeout(250);
  }
  obs("anchorIndependentHitPick", { stable });
  if (!stable) {
    check("anchor-independent-stable-card", false, "no stable fully-visible __dfHits card rect within 15s");
    return;
  }
  // Hit rects are CANVAS-LOCAL; client coordinates add the box origin.
  const pick = await pickGesturePoint(page, box, {
    rect: { x: stable.x, y: stable.y, w: stable.w, h: stable.h },
    preferred: { x: box.x + stable.x + stable.w / 2, y: box.y + stable.y + stable.h / 2 },
  });
  obs("anchorIndependentPointPick", pick);
  if (!pick.point) {
    check("anchor-independent-point", false, `obstruction=${pick.obstruction}`);
    return;
  }
  const cam0 = await h.settleCamera(page);
  const local0 = { x: pick.point.x - box.x, y: pick.point.y - box.y };
  const world = pageToWorld(cam0, local0.x, local0.y);
  await page.mouse.move(pick.point.x, pick.point.y);
  await page.keyboard.down("Control");
  await page.mouse.wheel(0, -30);
  await page.keyboard.up("Control");
  const cam1 = await h.settleCamera(page);
  // worldToPage yields CANVAS-LOCAL screen px; the pointer is CLIENT —
  // add the canvas box origin before comparing (case 5 discipline).
  const localAfter = worldToPage(cam1, world.x, world.y);
  const predicted = { x: box.x + localAfter.x, y: box.y + localAfter.y };
  const offX = Math.abs(predicted.x - pick.point.x);
  const offY = Math.abs(predicted.y - pick.point.y);
  const ratio = cam1.scale / cam0.scale;
  obs("anchorIndependent", { cam0, cam1, world, predicted, offX, offY, ratio, hitBefore: stable });
  check("anchor-independent-zooms-in", cam1.scale > cam0.scale && ratio > 1.2 && ratio < 1.5,
    `scale ${cam0.scale} -> ${cam1.scale} (ratio ${ratio.toFixed(4)}; expected exp(0.3) ~= 1.3499)`);
  check("anchor-independent-anchor-x-within-2px", offX <= ANCHOR_BUDGET_PX,
    `predicted ${predicted.x.toFixed(4)} vs pointer ${pick.point.x} (offset ${offX.toFixed(4)} px)`);
  check("anchor-independent-anchor-y-within-2px", offY <= ANCHOR_BUDGET_PX,
    `predicted ${predicted.y.toFixed(4)} vs pointer ${pick.point.y} (offset ${offY.toFixed(4)} px)`);
  const hits1 = await hitsSnapshot(page);
  const after = (Array.isArray(hits1) ? hits1 : []).find((c) => c && c.id === stable.id);
  if (!after) {
    check("anchor-independent-card-still-published", false, `card ${stable.id} left __dfHits (count=${hits1?.length ?? "null"})`);
    return;
  }
  const inside = pick.point.x >= box.x + after.x - ANCHOR_BUDGET_PX
    && pick.point.x <= box.x + after.x + after.w + ANCHOR_BUDGET_PX
    && pick.point.y >= box.y + after.y - ANCHOR_BUDGET_PX
    && pick.point.y <= box.y + after.y + after.h + ANCHOR_BUDGET_PX;
  check("anchor-independent-pick-rect-still-contains-pointer", inside,
    `hitAfter=${JSON.stringify(after)} pointer=${JSON.stringify(pick.point)} (canvas-local rect, __dfHits)`);
}

// --------------------------------------------------------------- runner

async function versions() {
  const out = { node: process.version };
  try {
    const pkg = JSON.parse(fs.readFileSync(path.join(REPO_ROOT, "node_modules/playwright/package.json"), "utf8"));
    out.playwright = pkg.version;
  } catch { out.playwright = null; }
  try {
    const browser = await chromium.launch({ headless: true });
    out.chromium = browser.version();
    await browser.close();
  } catch { out.chromium = null; }
  return out;
}

function fileSha(rel) {
  try {
    return sha256(fs.readFileSync(path.join(REPO_ROOT, rel)));
  } catch {
    return null;
  }
}

export async function runMotion(args, { commandLine }) {
  const runId = `m6-motion-${utcStamp()}-seed${args.seed}-${crypto.randomBytes(3).toString("hex")}`;
  // SAFETY (L4): the output directory — default runId OR --out — must be a
  // FRESH *DIRECT* CHILD of <repo>/target/verification:
  //   - exactly one level deep (dirname === VERIFICATION_ROOT),
  //   - no symlink escape: the ancestor chain's REAL path must equal the
  //     repo-realpath-joined target/verification (realpathSync resolves
  //     every symlink component),
  //   - an existing OR dangling entry is refused (lstat catches dangling
  //     symlinks that existsSync misses),
  //   - mkdirSync is NON-RECURSIVE with mode 0700 (private evidence); a
  //     concurrent mkdir wins the race and this run refuses on EEXIST.
  const outDir = args.out ? path.resolve(args.out) : path.join(VERIFICATION_ROOT, runId);
  if (path.dirname(outDir) !== VERIFICATION_ROOT) {
    throw new Error(`--out must be a DIRECT child of ${VERIFICATION_ROOT}; refusing ${outDir}`);
  }
  // Ancestor symlink-escape check: ensure target/verification exist (both
  // NON-RECURSIVE, mode 0700) and that their real path is exactly the
  // repo-realpath-joined chain — a symlinked ancestor pointing elsewhere
  // fails closed.
  const realRepo = fs.realpathSync(REPO_ROOT);
  try {
    fs.mkdirSync(path.join(realRepo, "target"), { mode: 0o700 });
  } catch (err) {
    if (err.code !== "EEXIST") throw err;
  }
  try {
    fs.mkdirSync(VERIFICATION_ROOT, { mode: 0o700 });
  } catch (err) {
    if (err.code !== "EEXIST") throw err;
  }
  const realVerification = fs.realpathSync(VERIFICATION_ROOT);
  const expectedReal = path.join(realRepo, "target", "verification");
  if (realVerification !== expectedReal) {
    throw new Error(`refusing: ${VERIFICATION_ROOT} resolves to ${realVerification} ` +
      `(symlink escape; expected ${expectedReal})`);
  }
  // Fresh-or-dangling refusal: lstat sees dangling symlinks too.
  let entry = null;
  try {
    entry = fs.lstatSync(outDir);
  } catch (err) {
    // ENOENT = absent (fresh); anything else fails closed.
    if (err.code !== "ENOENT") throw err;
  }
  if (entry) {
    throw new Error(`refusing to reuse an existing evidence directory (or dangling symlink): ${outDir}`);
  }
  // NON-RECURSIVE private create; EEXIST = another run won the race → refuse.
  fs.mkdirSync(outDir, { mode: 0o700 });

  // SAME fixture builder + frozen clock as the paired A harness.
  const fixture = buildFixture({ seed: args.seed });
  const shape = assertFixtureShape(fixture);
  const selectedId = defaultSelectedNode(fixture);
  fs.writeFileSync(path.join(outDir, "fixture.json"), JSON.stringify(fixture, null, 2) + "\n");

  const desktopConfig = {
    viewport: { width: 1920, height: 1080 },
    deviceScaleFactor: 1,
    reducedMotion: "reduce", // camera snaps: deterministic gesture measurement
    timezoneId: "UTC",
    theme: "forest",
    font: "monospace",
  };
  const mobileConfig = {
    ...desktopConfig,
    viewport: { width: 390, height: 844 },
  };

  const allCases = [
    { name: "desktop-default-graph", config: desktopConfig, body: (page, h) => caseDefaultGraph(page, h) },
    { name: "desktop-keyboard-pan", config: desktopConfig, body: (page, h) => caseKeyboardPan(page, h) },
    { name: "desktop-mouse-drag-wheel", config: desktopConfig, body: (page, h) => caseMouseDragWheel(page, h) },
    { name: "desktop-slider-resize-keyboard", config: desktopConfig, body: (page, h) => caseSliderResizeKeyboard(page, h) },
    { name: "desktop-ctrl-wheel-anchor", config: desktopConfig, body: (page, h) => caseCtrlWheelAnchor(page, h, fixture, selectedId) },
    { name: "desktop-selection-history", config: desktopConfig, body: (page, h) => caseSelectionHistory(page, h, fixture, selectedId) },
    { name: "desktop-list-keyboard", config: desktopConfig, body: (page, h) => caseListKeyboard(page, h, fixture) },
    { name: "desktop-raf-gesture-load", config: desktopConfig, body: (page, h) => caseRafGestureLoad(page, h) },
    // REAL-1 ([M6-REOPEN-REAL-20261225], worker L wheel line): independent
    // synthetic input-matrix cases — see real-wheel.mjs for the REAL-server
    // counterpart the real driver calls.
    { name: "desktop-trackpad-pan-matrix", config: desktopConfig, body: (page, h) => caseTrackpadPanMatrix(page, h) },
    { name: "desktop-mouse-drag-horizontal", config: desktopConfig, body: (page, h) => caseMouseDragHorizontal(page, h) },
    { name: "desktop-ctrl-wheel-anchor-independent", config: desktopConfig, body: (page, h) => caseCtrlWheelAnchorIndependent(page, h) },
    { name: "mobile-touch-drag-390x844", config: mobileConfig, body: (page, h) => caseMobileTouchDrag(page, h) },
    { name: "mobile-pinch-390x844", config: mobileConfig, body: (page, h) => caseMobilePinch(page, h) },
    {
      name: "webgl-disabled-fallback",
      config: desktopConfig,
      // --disable-webgl per the assignment; --disable-webgl2 as
      // belt-and-braces (the scene requires webgl2; either flag alone may
      // leave the other enabled depending on the Chromium build).
      extraBrowserArgs: ["--disable-webgl", "--disable-webgl2"],
      body: (page, h) => caseWebglDisabledFallback(page, h, fixture, selectedId),
    },
  ];
  const wanted = args.only
    ? new Set(args.only.split(",").map((s) => s.trim()).filter(Boolean))
    : null;
  const cases = wanted
    ? allCases.filter((c) => wanted.has(c.name))
    : allCases;
  if (wanted) {
    const missing = [...wanted].filter((n) => !allCases.some((c) => c.name === n));
    if (missing.length) throw new Error(`--only names unknown case(s): ${missing.join(", ")}`);
  }

  const server = await startFakeServer(fixture);
  const startedAt = new Date().toISOString();
  const results = [];
  try {
    // SERIAL cases: one isolated context per case, no concurrency.
    for (const c of cases) {
      console.log(`[m6-motion] case ${c.name} ...`);
      const rec = await runCase(c.name, c.config, server, fixture, c.body, {
        extraBrowserArgs: c.extraBrowserArgs ?? null,
      });
      results.push(rec);
      if (rec.settledScreenshot) {
        fs.writeFileSync(path.join(outDir, `${c.name}-settled.png`), rec.settledScreenshot);
      }
      if (rec.diagnosticBuffer) {
        fs.writeFileSync(path.join(outDir, `diagnostic-${c.name}.png`), rec.diagnosticBuffer);
      }
      const failed = rec.assertions.filter((a) => !a.ok);
      console.log(`[m6-motion]   ${rec.ok ? "PASS" : "FAIL"} ${c.name}` +
        ` (${rec.assertions.length - failed.length}/${rec.assertions.length} assertions)` +
        (rec.error ? ` error=${rec.error}` : ""));
      for (const a of failed) console.log(`[m6-motion]     FAIL ${a.name} — ${a.detail}`);
    }
  } finally {
    await server.close().catch(() => {});
  }

  // Global counters: the fake server must have stayed clean for the WHOLE
  // run (protocol violations / HTTP errors / host violations all zero).
  const globalAssertions = [
    {
      name: "fake-server-clean",
      ok: server.stats.protocolViolations === 0 && server.stats.httpErrors === 0
        && (server.stats.hostViolations ?? 0) === 0,
      detail: JSON.stringify({
        protocolViolations: server.stats.protocolViolations,
        httpErrors: server.stats.httpErrors,
        hostViolations: server.stats.hostViolations ?? 0,
      }),
    },
    {
      name: "fixture-shape-valid",
      ok: true, // assertFixtureShape already threw otherwise
      detail: JSON.stringify(shape),
    },
  ];

  const failedAssertions = [
    ...globalAssertions.filter((a) => !a.ok),
    ...results.flatMap((r) => r.assertions.filter((a) => !a.ok)
      .map((a) => ({ case: r.name, ...a }))),
  ];
  const caseErrors = results.filter((r) => r.error);
  const ok = failedAssertions.length === 0 && caseErrors.length === 0;

  const summary = {
    runId,
    startedAt,
    finishedAt: new Date().toISOString(),
    commandLine,
    seed: args.seed,
    frozenNowSeconds: fixture.frozenNowSeconds,
    selectedId,
    shape,
    versions: await versions(),
    inputs: {
      "e2e/m6/motion.mjs": fileSha("e2e/m6/motion.mjs"),
      "e2e/m6/fixture.mjs": fileSha("e2e/m6/fixture.mjs"),
      "e2e/m6/fake-server.mjs": fileSha("e2e/m6/fake-server.mjs"),
      "e2e/m6/capture.mjs": fileSha("e2e/m6/capture.mjs"),
      "browser/web/dist/main.js": fileSha("browser/web/dist/main.js"),
    },
    configs: { desktopConfig, mobileConfig },
    anchorBudgetPx: ANCHOR_BUDGET_PX,
    globalAssertions,
    serverStats: server.stats,
    cases: results.map((r) => ({
      name: r.name,
      ok: r.ok,
      phase: r.phase,
      error: r.error,
      observations: r.observations,
      assertions: r.assertions,
      diagnostics: r.diagnostics.slice(0, 20),
      settledScreenshot: r.settledScreenshot ? `${r.name}-settled.png` : null,
      diagnosticScreenshot: r.diagnosticBuffer ? `diagnostic-${r.name}.png` : null,
    })),
    failedAssertions,
    ok,
    note: "Synthetic-only evidence: deterministic fixture on a loopback fake server; "
      + "no secrets, credentials, external logs or live services. RAF numbers are "
      + "diagnostic software-renderer observations, not the full-scale performance target.",
  };
  fs.writeFileSync(path.join(outDir, "summary.json"), JSON.stringify(summary, null, 2) + "\n");
  if (!ok) {
    fs.writeFileSync(path.join(outDir, "failure.json"), JSON.stringify({
      runId,
      failedAssertions,
      caseErrors: caseErrors.map((r) => ({ case: r.name, phase: r.phase, error: r.error })),
      serverStats: server.stats,
      note: "Fresh failure evidence retained; a retry is diagnostic and cannot turn "
        + "a first failure into a pass.",
    }, null, 2) + "\n");
  }
  const artifacts = fs.readdirSync(outDir).sort();
  fs.writeFileSync(path.join(outDir, "paths.json"),
    JSON.stringify({ runDir: outDir, artifacts }, null, 2) + "\n");

  console.log(`[m6-motion] run ${runId}: ${artifacts.length} artifacts -> ${outDir}`);
  console.log(`[m6-motion] ${ok ? "OK" : "FAILED"}: ` +
    `${results.length - results.filter((r) => !r.ok).length}/${results.length} cases, ` +
    `${failedAssertions.length} failed assertion(s)`);
  return { runId, outDir, summary, ok };
}

const isMain = process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url;
if (isMain) {
  const args = parseArgs(process.argv.slice(2));
  runMotion(args, { commandLine: process.argv.join(" ") })
    .then(({ ok }) => {
      if (!ok) process.exitCode = 1; // nonzero on ANY failed assertion/case
    })
    .catch((err) => {
      console.error(`[m6-motion] FAILED: ${err?.stack ?? err}`);
      process.exitCode = 1;
    });
}