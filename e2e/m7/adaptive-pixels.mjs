// DarkForest M7 adaptive-zoom pixel/geometry helpers ([M7-ADAPTIVE-ZOOM-20261226]).
// Owner: THIS FILE ONLY (coordinator M7 assignment; sibling executor owns
// runner registration in e2e/harness/main.mjs / CASES_ALL / CASE_MODULE /
// coverage ids / e2e/run attestation — NOT here).
//
// Pure helper module for e2e/m7/adaptive.mjs. NO recorder access, NO env, NO
// files written here, NO execution in the authoring slot. Every routine is a
// READ-ONLY measurement of REAL published state or REAL composited pixels:
//   * PNG decode/diff/ink helpers re-use the EXISTING harness codecs
//     (e2e/harness/png.mjs decodePng/sampleRegion; e2e/m6/pngcodec.mjs
//     decodePngRaw) — no new decoder, no fake pixels, ever.
//   * The camera inverse mirrors core/src/main/scala/screen/m2/Camera.scala
//     EXACTLY (world = screen/scale - offset; screen = (world + offset) *
//     scale; MinScale 0.05 / MaxScale 8.0) — the same formula motion.mjs and
//     real-wheel.mjs use against the published data-camera-* probes.
//   * The stage hysteresis mirrors core ZoomStage EXACTLY (thresholds 0.55 /
//     0.65 / 0.22 / 0.28; one settled level per evaluation).
//   * The CDP touch helpers mirror e2e/m6/motion.mjs enableTouch/touchPinch
//     (TWO DISTINCT fingers symmetric about the midpoint; bounded steps;
//     real Input.dispatchTouchEvent — never a synthetic DOM event).
//
// Static-only provenance: all constants below were read from the current
// checkout sources (Camera.scala, M2Screen.scala ZoomStage, ProgressiveScene
// card shader tank geometry, M6GraphLayout 300x105 desktop card, M6
// motion.mjs touch discipline). Nothing here is execution evidence.

import { decodePng, sampleRegion } from "../harness/png.mjs";
import { decodePngRaw } from "../m6/pngcodec.mjs";

// ---------------------------------------------------------------------------
// Contract constants (frozen; read from the REAL sources — see header).
// ---------------------------------------------------------------------------

// core Camera.scala: clamp bounds (the "full range 5..800%").
export const CAMERA_MIN_SCALE = 0.05;
export const CAMERA_MAX_SCALE = 8.0;

// core M2Screen.scala ZoomStage hysteresis (browser/m2-contract.md §4).
export const STAGE_FULL_TO_COMPACT_BELOW = 0.55;
export const STAGE_COMPACT_TO_FULL_ABOVE = 0.65;
export const STAGE_COMPACT_TO_AGGREGATE_BELOW = 0.22;
export const STAGE_AGGREGATE_TO_COMPACT_ABOVE = 0.28;
export const STAGES = Object.freeze(["aggregate", "compact", "full"]);

// M6GraphLayout desktop card: width 300, headerHeight 32 + tileHeight 71 + 2
// = 105 (the "fixed geometry 300x105" individual world design; C-REAL-2: ONE
// composition — variant 3.0 — at EVERY zoom, no morph).
export const CARD_WORLD_WIDTH = 300.0;
export const CARD_WORLD_HEIGHT = 105.0;
export const CARD_VARIANT = 3.0;
// Hit rects are published FLOATS (camera.screenOf * scale) — exact math, no
// rasterization: a 0.5 CSS px tolerance covers float drift only.
export const CARD_GEOMETRY_TOL_PX = 0.5;

// M6 established anchor budget (m6.md row 12 / motion.mjs / real-wheel.mjs):
// pointer-anchored zoom keeps the world point under the focus; drift after
// settling must stay <= 2 CSS px.
export const ANCHOR_BUDGET_PX = 2.0;

// ProgressiveScene clearColor * 255 (same constant m2.mjs exports).
export const CLEAR_BG = Object.freeze([10, 18, 13]);

// ---------------------------------------------------------------------------
// Camera inverse (EXACT mirror of core Camera.scala; page/canvas-local space).
// ---------------------------------------------------------------------------

export function clampScale(scale) {
  if (!Number.isFinite(scale)) return CAMERA_MIN_SCALE;
  return Math.max(CAMERA_MIN_SCALE, Math.min(CAMERA_MAX_SCALE, scale));
}

export function clampPct(pct) {
  return clampScale(pct / 100.0) * 100.0;
}

// Alias-resolved camera parts: the REAL published probe (m2.mjs
// cameraProbes) carries cameraScale/cameraX/cameraY (`scale` is its alias)
// while helper callers historically pass offsetX/offsetY. Resolve BOTH
// families; a non-finite/absent camera fact yields null — NEVER NaN.
function camParts(cam) {
  if (!cam || typeof cam !== "object") return null;
  const scale = Number.isFinite(cam.scale) ? cam.scale
    : Number.isFinite(cam.cameraScale) ? cam.cameraScale : null;
  const offsetX = Number.isFinite(cam.offsetX) ? cam.offsetX
    : Number.isFinite(cam.cameraX) ? cam.cameraX : null;
  const offsetY = Number.isFinite(cam.offsetY) ? cam.offsetY
    : Number.isFinite(cam.cameraY) ? cam.cameraY : null;
  if (scale === null || offsetX === null || offsetY === null || scale === 0) return null;
  return { scale, offsetX, offsetY };
}

// world = screenLocal / scale - offset  (canvas-local screen space);
// null on non-finite inputs (never NaN).
export function cameraWorldAt(cam, localX, localY) {
  const c = camParts(cam);
  if (!c || !Number.isFinite(localX) || !Number.isFinite(localY)) return null;
  return { x: localX / c.scale - c.offsetX, y: localY / c.scale - c.offsetY };
}

// screen = (world + offset) * scale; null on non-finite inputs (never NaN).
export function cameraScreenOf(cam, worldX, worldY) {
  const c = camParts(cam);
  if (!c || !Number.isFinite(worldX) || !Number.isFinite(worldY)) return null;
  return { x: (worldX + c.offsetX) * c.scale, y: (worldY + c.offsetY) * c.scale };
}

// ---------------------------------------------------------------------------
// ZoomStage hysteresis (EXACT port of core ZoomStage.stageFor).
// ---------------------------------------------------------------------------

export function stageFor(scale, current) {
  const clamped = clampScale(scale);
  switch (current) {
    case "full":
      return clamped < STAGE_FULL_TO_COMPACT_BELOW ? "compact" : "full";
    case "compact":
      if (clamped < STAGE_COMPACT_TO_AGGREGATE_BELOW) return "aggregate";
      if (clamped > STAGE_COMPACT_TO_FULL_ABOVE) return "full";
      return "compact";
    case "aggregate":
      return clamped > STAGE_AGGREGATE_TO_COMPACT_ABOVE ? "compact" : "aggregate";
    default:
      return current;
  }
}

// The SETTLED stage for a scale given the stage at gesture start: repeated
// evaluation until fixed (one level per evaluation — the published stage after
// settling must equal this fixed point; never a skipped level).
export function stageFixedPoint(scale, startStage) {
  let s = STAGES.includes(startStage) ? startStage : "full";
  for (let i = 0; i < 8; i += 1) {
    const next = stageFor(scale, s);
    if (next === s) return s;
    s = next;
  }
  return s;
}

// THE PUBLISHED-SETTLE SIMULATION (ForestCameraInput.publishCamera: EVERY
// publish — wheel tick, lerp frame, reset, button snap, slider Home/End —
// settles to the FIXED POINT of the hysteresis map with `first = stageFor(
// scale, stage)` then `settled = stageFor(scale, first)`; three levels mean
// two evaluations always suffice, ONE stage callback per publish). Given the
// sequence of camera scales produced by a REAL gesture sequence (slider
// presses, wheel events, button clicks — each ONE publish) and the stage at
// gesture start, this folds the documented hysteresis exactly as the app
// does, publish by publish. The settled published stage MUST equal this
// result — path included, never a bare fixed point (the settle IS
// path-dependent inside the hysteresis bands).
export function foldStage(scales, startStage) {
  let s = STAGES.includes(startStage) ? startStage : "full";
  for (const scale of scales) {
    const c = clampScale(scale);
    const first = stageFor(c, s);
    s = stageFor(c, first);
  }
  return s;
}

// ---------------------------------------------------------------------------
// M7Zoom piecewise slider map (m7-drafts/M7Zoom.scala — the REAL F3 wiring:
// native input[type=range] RAW min 0 / max 1000 / step 1; percent 5..800
// piecewise [0,150,850,1000] -> [5,20,130,800]; arrows re-step +/-1 PERCENT
// (native 1-unit move suppressed); Home/End native raw 0/1000; slider input
// routes to ForestCameraInput.zoomToScale(pct/100) — direct centred snap).
// Exact mirrors + inverses for the tests.
// ---------------------------------------------------------------------------
export const SLIDER_RAW_MIN = 0;
export const SLIDER_RAW_MAX = 1000;
export const SLIDER_BREAK_LO = 150;  // raw 150 == 20%
export const SLIDER_BREAK_HI = 850;  // raw 850 == 130%
export const SLIDER_PCT_MIN = 5;
export const SLIDER_PCT_LO = 20;
export const SLIDER_PCT_HI = 130;
export const SLIDER_PCT_MAX = 800;

// Visual thumb widths (browser/web/style.css): 18px fine pointer, 28px
// coarse pointer ((pointer: coarse) block). The native thumb centre travels
// [thumb/2, width - thumb/2] across the element box (padding 0, border none).
export const THUMB_PX_FINE = 18;
export const THUMB_PX_COARSE = 28;

export function rawToPercent(raw) {
  const p = Number.isFinite(raw)
    ? Math.max(SLIDER_RAW_MIN, Math.min(SLIDER_RAW_MAX, raw))
    : SLIDER_RAW_MIN;
  if (p <= SLIDER_BREAK_LO) {
    return SLIDER_PCT_MIN + (SLIDER_PCT_LO - SLIDER_PCT_MIN) * (p / SLIDER_BREAK_LO);
  }
  if (p <= SLIDER_BREAK_HI) {
    return SLIDER_PCT_LO + (SLIDER_PCT_HI - SLIDER_PCT_LO)
      * ((p - SLIDER_BREAK_LO) / (SLIDER_BREAK_HI - SLIDER_BREAK_LO));
  }
  return SLIDER_PCT_HI + (SLIDER_PCT_MAX - SLIDER_PCT_HI)
    * ((p - SLIDER_BREAK_HI) / (SLIDER_RAW_MAX - SLIDER_BREAK_HI));
}

export function percentToRaw(pct) {
  const c = Number.isFinite(pct)
    ? Math.max(SLIDER_PCT_MIN, Math.min(SLIDER_PCT_MAX, pct))
    : 100;
  if (c <= SLIDER_PCT_LO) {
    return ((c - SLIDER_PCT_MIN) / (SLIDER_PCT_LO - SLIDER_PCT_MIN)) * SLIDER_BREAK_LO;
  }
  if (c <= SLIDER_PCT_HI) {
    return SLIDER_BREAK_LO + ((c - SLIDER_PCT_LO) / (SLIDER_PCT_HI - SLIDER_PCT_LO))
      * (SLIDER_BREAK_HI - SLIDER_BREAK_LO);
  }
  return SLIDER_BREAK_HI + ((c - SLIDER_PCT_HI) / (SLIDER_PCT_MAX - SLIDER_PCT_HI))
    * (SLIDER_RAW_MAX - SLIDER_BREAK_HI);
}

// M7Zoom.oneDecimal: round to one decimal, ".0" dropped (Int division).
// aria-valuetext = formatPercent(camera scale) = oneDecimal(pct) + "%";
// --m7-fill = oneDecimal(raw/1000*100) + "%".
export function formatPercentOneDecimal(pct) {
  const x = Number.isFinite(pct)
    ? Math.max(SLIDER_PCT_MIN, Math.min(SLIDER_PCT_MAX, pct))
    : 100;
  const r = Math.round(x * 10);
  return r % 10 === 0 ? String(r / 10) : `${Math.floor(r / 10)}.${r % 10}`;
}

// ---------------------------------------------------------------------------
// Adaptive detail mirror (m7-drafts/AdaptiveDetail.scala — pure width-driven
// CSS-pixel geometry; the equations the renderer publishes per hit as the
// ADDITIVE `detail` field on graph-mode __dfHits entries, per
// m7-drafts/renderer.md §3.2.8). Exact JS mirror for the band guards; the
// ramps are unitless 0..1 reveal factors keyed ONLY on the projected CSS
// width w (never on the zoom percent — independent ramps).
// ---------------------------------------------------------------------------
function smoothstep(v, a, b) {
  const t = Math.max(0, Math.min(1, (v - a) / (b - a)));
  return t * t * (3 - 2 * t);
}

export function expectedAdaptiveDetail(w, h) {
  if (!Number.isFinite(w) || !Number.isFinite(h)) return null;
  const z = w / 300.0;
  const title = smoothstep(w, 161.0, 182.0);
  const meta = smoothstep(w, 225.0, 249.0);
  const status = smoothstep(w, 95.0, 105.0);
  const activity = smoothstep(w, 249.0, 300.0);
  const pad = Math.max(4.0, 8.0 * z);
  const mW = Math.max(6.0, 14.0 * z);
  const head = 32.0 * z * smoothstep(w, 121.0, 160.0);
  const mid = head + (h - head) / 2.0;
  const tile = Math.min(84.0 * z, w * 0.28);
  const tx = tile + pad;
  const tw = w - tx - mW - pad * 2.0;
  const xmark = tile / 2.0 + ((w - mW - pad - tile) / 2.0) * (1.0 - smoothstep(w, 74.0, 95.0));
  const icon = Math.min(h - head - 5.0, Math.max(16.0, 30.0 * z));
  const fs = Math.max(11.0, 14.0 * z);
  const mH = h - head - 10.0 * z;
  const dy = Math.min(21.0 * z, (h - head) * 0.285) * smoothstep(w, 194.0, 225.0);
  const stroke = Math.max(1.3, 2.1 * z);
  const rad = Math.min(9.0, 8.0 * z);
  const scale = Math.max(z, 0.82);
  return { title, meta, status, activity, head, pad, tile, tx, tw, xmark, icon, fs, mW, mH, mid, dy, stroke, rad, scale };
}

// The ADDITIVE per-hit `detail` field (renderer.md §3.2.8) carries BOTH name
// families: assignment names (titleA/metaA/statusA/activityA/mark/meterWidth)
// and e2e probe aliases (title/meta/status/metadata/stateMark/meterPx) plus
// full geometry (w,h,z,head,pad,tile,tx,tw,xmark,icon,fs,mW,mH,mid,dy,
// stroke,rad,scale,symbol). Returns the aligned view or null; `aligned`
// reports whether BOTH families agree wherever both are present (a
// disagreement is a real publication defect — fail-closed, never guessed).
export function detailFromHit(hit) {
  if (!hit || typeof hit !== "object") return null;
  const d = hit.detail;
  if (!d || typeof d !== "object") return null;
  const num = (x) => (typeof x === "number" && Number.isFinite(x) ? x : null);
  const entry = {
    id: hit.id,
    title: num(d.title) ?? num(d.titleA),
    meta: num(d.meta) ?? num(d.metaA) ?? num(d.metadata),
    status: num(d.status) ?? num(d.statusA),
    activity: num(d.activity) ?? num(d.activityA),
    stateMark: num(d.stateMark) ?? num(d.mark) ?? num(d.xmark),
    meterPx: num(d.meterPx) ?? num(d.meterWidth),
    w: num(d.w), h: num(d.h), xmark: num(d.xmark), mW: num(d.mW),
    symbol: num(d.symbol),
  };
  const agree = (a, b) => a === null || b === null || Math.abs(a - b) <= 1e-6;
  const aligned = agree(num(d.title), num(d.titleA))
    && agree(num(d.meta), num(d.metaA)) && agree(num(d.meta), num(d.metadata))
    && agree(num(d.status), num(d.statusA))
    && agree(num(d.stateMark), num(d.mark)) && agree(num(d.stateMark), num(d.xmark))
    && agree(num(d.meterPx), num(d.meterWidth));
  return { ...entry, aligned };
}

// ---------------------------------------------------------------------------
// PNG / pixel helpers (EXISTING codecs only).
// ---------------------------------------------------------------------------

// Composited shot summary via the harness decoder: {width,height,distinct,top}.
export function decodeShot(buf) {
  return decodePng(buf);
}

// Raw pixels via the M6 codec: {width,height,bpp,pixels}.
export function rawShot(buf) {
  return decodePngRaw(buf);
}

// Percent of pixels differing between two same-size shots beyond `threshold`
// (per-channel max difference). null when the dimensions differ (a dimension
// change between two shots of the SAME surface is itself a finding — the
// caller records it; never silently compared).
export function shotDiffPct(bufA, bufB, { threshold = 12 } = {}) {
  const a = decodePngRaw(bufA);
  const b = decodePngRaw(bufB);
  if (a.width !== b.width || a.height !== b.height) return null;
  let diff = 0;
  const total = a.width * a.height;
  for (let i = 0; i < total; i += 1) {
    const oa = i * a.bpp;
    const ob = i * b.bpp;
    const d = Math.max(
      Math.abs(a.pixels[oa] - b.pixels[ob]),
      Math.abs((a.pixels[oa + 1] ?? 0) - (b.pixels[ob + 1] ?? 0)),
      Math.abs((a.pixels[oa + 2] ?? 0) - (b.pixels[ob + 2] ?? 0)),
    );
    if (d > threshold) diff += 1;
  }
  return (diff / total) * 100.0;
}

// Ink in a rect (harness sampleRegion): {nonBg,total,maxDiff,samples}.
export function regionInk(buf, x0, y0, x1, y1, bg = CLEAR_BG, opts = {}) {
  return sampleRegion(buf, x0, y0, x1, y1, bg, opts);
}

// Longest consecutive run of non-background pixels on ONE scanline
// (x0..x1 at row y). Used for meter-band width facts; returns
// {run, startX, endX} (run 0 when the scanline is all background).
export function longestInkRun(buf, y, x0, x1, bg = CLEAR_BG, { threshold = 12 } = {}) {
  const { width, height, bpp, pixels } = decodePngRaw(buf);
  if (y < 0 || y >= height) return { run: 0, startX: -1, endX: -1 };
  let best = 0;
  let bestStart = -1;
  let cur = 0;
  let curStart = -1;
  for (let x = Math.max(0, x0); x < Math.min(width, x1); x += 1) {
    const o = y * width * bpp + x * bpp;
    const d = Math.max(
      Math.abs(pixels[o] - bg[0]),
      Math.abs((pixels[o + 1] ?? 0) - bg[1]),
      Math.abs((pixels[o + 2] ?? 0) - bg[2]),
    );
    if (d > threshold) {
      if (cur === 0) curStart = x;
      cur += 1;
      if (cur > best) { best = cur; bestStart = curStart; }
    } else {
      cur = 0;
    }
  }
  return { run: best, startX: bestStart, endX: bestStart >= 0 ? bestStart + best - 1 : -1 };
}

// ---------------------------------------------------------------------------
// __dfHits parsing (ProgressiveScene publishes a JSON STRING; m2.mjs hitRects
// parses defensively — same discipline, plus the K render-observation fields).
// ---------------------------------------------------------------------------

export function parseHits(raw) {
  if (raw == null) return [];
  if (Array.isArray(raw)) return raw;
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

// Per-card geometry report for the FIXED 300x105 design: every published hit
// must satisfy |w - 300*scale| <= tol && |h - 105*scale| <= tol (the card
// size NEVER morphs with zoom — C-REAL-2 single composition). Returns
// {count, ok, worstW, worstH, offenders:[{id,w,h}]}.
export function cardGeometryReport(hits, scale, tol = CARD_GEOMETRY_TOL_PX) {
  const list = Array.isArray(hits) ? hits : [];
  let worstW = 0;
  let worstH = 0;
  const offenders = [];
  for (const h of list) {
    if (!h || typeof h.id !== "string") continue;
    const ew = CARD_WORLD_WIDTH * scale;
    const eh = CARD_WORLD_HEIGHT * scale;
    const dw = Math.abs((h.w ?? 0) - ew);
    const dh = Math.abs((h.h ?? 0) - eh);
    if (dw > worstW) worstW = dw;
    if (dh > worstH) worstH = dh;
    if (dw > tol || dh > tol) offenders.push({ id: h.id, w: h.w, h: h.h });
  }
  return { count: list.length, ok: list.length > 0 && offenders.length === 0, worstW, worstH, offenders: offenders.slice(0, 5) };
}

// ---------------------------------------------------------------------------
// CDP real-touch helpers (EXACT discipline from e2e/m6/motion.mjs — two
// DISTINCT fingers symmetric about the midpoint; bounded steps; REAL
// Input.dispatchTouchEvent. No synthetic DOM events, no forced state).
// ---------------------------------------------------------------------------

export async function enableTouch(cdp) {
  try {
    await cdp.send("Emulation.setTouchEmulationEnabled", { enabled: true, maxTouchPoints: 5 });
  } catch { /* already enabled / unsupported: dispatch below is the gate */ }
}

export async function touchPinch(page, cdp, mid, d0, d1, { steps = 8, stepDelayMs = 16 } = {}) {
  // finger 1 left of mid, finger 2 right (coincident x would never produce a
  // two-pointer pinch — the distance ratio would stay 1).
  const pt = (d, id) => ({ x: mid.x + (id === 1 ? -d / 2 : d / 2), y: mid.y, id });
  await cdp.send("Input.dispatchTouchEvent", {
    type: "touchStart", touchPoints: [pt(d0, 1), pt(d0, 2)],
  });
  for (let i = 1; i <= steps; i += 1) {
    const d = d0 + (d1 - d0) * (i / steps);
    await cdp.send("Input.dispatchTouchEvent", {
      type: "touchMove", touchPoints: [pt(d, 1), pt(d, 2)],
    });
    await page.waitForTimeout(stepDelayMs);
  }
  await cdp.send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
}

export async function touchDrag(page, cdp, from, to, { steps = 8, stepDelayMs = 16, id = 1 } = {}) {
  await cdp.send("Input.dispatchTouchEvent", {
    type: "touchStart", touchPoints: [{ x: from.x, y: from.y, id }],
  });
  for (let i = 1; i <= steps; i += 1) {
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

// ---------------------------------------------------------------------------
// Slider geometry (native input[type=range], RAW 0..1000 step 1):
// thumb-centre x <-> raw value <-> percent. REAL element geometry only —
// never a computed fake. The native thumb centre travels [thumb/2,
// width - thumb/2] across the element box (style.css: 18px fine, 28px
// coarse); geo: {left, width, thumbPx}.
// ---------------------------------------------------------------------------

export function sliderTrack(geo) {
  if (!geo || !(geo.width > 0)) return null;
  const thumb = Number.isFinite(geo.thumbPx) ? Math.max(0, geo.thumbPx) : THUMB_PX_FINE;
  const travel = Math.max(1, geo.width - thumb);
  return { left: geo.left, thumb, travel };
}

// x of the thumb centre for a PERCENT target (piecewise percent -> raw ->
// travel; the native step-1 snap is applied by the BROWSER, not here).
export function sliderXForPct(geo, pct) {
  const t = sliderTrack(geo);
  if (!t || !Number.isFinite(pct)) return null;
  const raw = percentToRaw(pct);
  return t.left + t.thumb / 2 + (raw / SLIDER_RAW_MAX) * t.travel;
}

// x of the thumb centre for a RAW value (the drag START point: the thumb is
// grabbed where it ACTUALLY is, from the live raw value).
export function sliderXForRaw(geo, raw) {
  const t = sliderTrack(geo);
  if (!t || !Number.isFinite(raw)) return null;
  const v = Math.max(SLIDER_RAW_MIN, Math.min(SLIDER_RAW_MAX, raw));
  return t.left + t.thumb / 2 + (v / SLIDER_RAW_MAX) * t.travel;
}

// PERCENT implied by a pointer x, INCLUDING the native step-1 integer snap
// (the browser maps x -> raw integer; the piecewise map then yields the
// percent). This is the pixel-justified expectation for a real drag.
export function sliderPctForX(geo, x) {
  const t = sliderTrack(geo);
  if (!t || !Number.isFinite(x)) return null;
  const frac = Math.max(0, Math.min(1, (x - t.left - t.thumb / 2) / t.travel));
  const raw = Math.round(frac * SLIDER_RAW_MAX);
  return rawToPercent(raw);
}

// Pixels-per-percent local slope at a percent target (for drag tolerance):
// dRaw/dPct in the piecewise segment, converted through the thumb travel.
// A 1 CSS px pointer error moves the raw value by SLIDER_RAW_MAX/travel
// units; this returns the PERCENT error that implies (segment slope).
export function pctPerPxAt(geo, pct) {
  const t = sliderTrack(geo);
  if (!t) return null;
  const c = Number.isFinite(pct) ? Math.max(SLIDER_PCT_MIN, Math.min(SLIDER_PCT_MAX, pct)) : 100;
  let pctPerRaw;
  if (c <= SLIDER_PCT_LO) pctPerRaw = (SLIDER_PCT_LO - SLIDER_PCT_MIN) / SLIDER_BREAK_LO;
  else if (c <= SLIDER_PCT_HI) pctPerRaw = (SLIDER_PCT_HI - SLIDER_PCT_LO) / (SLIDER_BREAK_HI - SLIDER_BREAK_LO);
  else pctPerRaw = (SLIDER_PCT_MAX - SLIDER_PCT_HI) / (SLIDER_RAW_MAX - SLIDER_BREAK_HI);
  return pctPerRaw * (SLIDER_RAW_MAX / t.travel);
}

export default {
  CAMERA_MIN_SCALE, CAMERA_MAX_SCALE, STAGES,
  CARD_WORLD_WIDTH, CARD_WORLD_HEIGHT, CARD_VARIANT,
  ANCHOR_BUDGET_PX, CLEAR_BG,
  clampScale, clampPct, cameraWorldAt, cameraScreenOf,
  stageFor, stageFixedPoint, foldStage,
  SLIDER_RAW_MIN, SLIDER_RAW_MAX, SLIDER_BREAK_LO, SLIDER_BREAK_HI,
  SLIDER_PCT_MIN, SLIDER_PCT_LO, SLIDER_PCT_HI, SLIDER_PCT_MAX,
  THUMB_PX_FINE, THUMB_PX_COARSE,
  rawToPercent, percentToRaw, formatPercentOneDecimal,
  expectedAdaptiveDetail, detailFromHit,
  decodeShot, rawShot, shotDiffPct, regionInk, longestInkRun,
  parseHits, cardGeometryReport,
  enableTouch, touchPinch, touchDrag,
  sliderTrack, sliderXForPct, sliderXForRaw, sliderPctForX, pctPerPxAt,
};
