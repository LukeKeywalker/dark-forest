// DarkForest M7 NEW-TREE-WEBGL tree-zoom e2e case ([M7-NEW-TREE-WEBGL-20261226]).
// NEW independent file — no prior test is modified. Exports
//   runTreeZoom({ open, runDir, rootId }) -> { ok, detail }  (detail: string)
// where `open` is the harness opener returning a READY real page:
// 1440x950, Ana demo, 70 rows, default graph. FAIL CLOSED: any missing
// control, diagnostic, screenshot, decode or measurement is a RED fact;
// nothing is fabricated, skipped or pretended. MEASUREMENTS ARE WRITTEN
// ALWAYS — also on failure (partial facts + the failure).
//
// What this proves FROM ACTUAL RENDERED PIXELS + real input:
//  - the REAL slider (input[data-action=zoom-slider], raw 0..1000 step 1,
//    piecewise percent map — adaptive.mjs discipline) drives the camera to
//    100/65/35/25% in BOTH directions (descending then ascending pass),
//    camera settled at every step;
//  - the NEW WebGL local creation node (planner tile) rides the SAME canvas
//    transform: `window.__dfPlanner` is CANVAS-RELATIVE — a JSON string
//    [x,y,w,h] in canvas CSS px IFF it intersects the viewport, else the
//    string "null" (no page-box subtraction, no page-box intersection).
//    Full identity vs the settled camera after any re-pan:
//      x = (20 + offsetX)*scale,  y = (31 + offsetY)*scale,
//      w = 300*scale,             h = 79*scale
//    (sign source verified: ForestApp binds data-camera-x/y to
//    camera.offsetX/offsetY; Camera.screenOf = (world + offset) * scale);
//  - centered zoom can crop the planner: we PAN BACK with a real pointer
//    drag on the canvas until it intersects again, then RE-PROVE the full
//    identity against the post-pan settled camera;
//  - credible colors/ink measured in the canvas screenshot AT the published
//    rect: frame #62ad85 on the outer band, fill #183629 (fill EQUALS the
//    canvas background — the frame band restricted to the rect ring is the
//    transform proof, never the background). A pixel is frame only when it
//    is nearer #62ad85 than #183629 within tolerance (blend-safe, no false
//    greens);
//  - the tree glyph 🌲 is a TRUE COLORED platform emoji (renderer-confirmed,
//    NOT #84dbb1): detected by saturated-green dominance in the left region
//    (g > 70, g - r > 45, g - b > 25) at ALL levels; the light "+" is
//    #84dbb1 at ~60% of the width (small tolerance, frame-AA-safe);
//  - the FAR-RIGHT meter strip stays BLANK at all levels IN ITS ACTUAL
//    vertical meter area: the central span INSIDE the rightmost ~14% x
//    strip, excluding ONLY the renderer's real rounded corners. The
//    exclusion is DERIVED from the GL source, not hardcoded: every card
//    instance (planner included) paints with corner radius
//    ProgressiveScene.CardRadius = 8.0 WORLD units ("original shell
//    rx=8") and SDF edge AA = smoothstep(-0.5, 0.5, d) (±0.5 world), so
//    the corner zone = (8 + 0.5) world * scale * DPR + 1px raster margin;
//    the 3-unit INSIDE border arc runs through those corners (expected
//    Mac observation: non-fill 3-5px from both edges at 100%, 2px at
//    65% — correct renderer geometry, NOT a meter/state leak). Corner-
//    zone non-fill pixels are MEASURED (stripIgnored), never gated. No
//    meter bar in the central strip; no warning #f3cf83 / failure
//    #ffb1a2 state colors ANYWHERE in the rect (whole-rect scan, never
//    loosened by the corner exclusion). The border band and every subregion inset
//    exclude 3 WORLD units * scale of card border PLUS 1px AA;
//  - adaptive simplification via TARGETED subregions, not raw totals (a raw
//    ink drop from scale alone is NOT adaptive proof): the "New" caption is
//    theme.text near-white (#e2ece7: r > 105, |g-r| < 25, |b-r| < 25)
//    bottom-left when rich, and fades per
//    smoothstep(130, 165, css.x) on the projected card width — at 35%
//    (105px) and 25% (75px) it must be ABSENT in its subregion while the
//    tree/+ marks remain distinct.
//
// Screenshots + measurements are written under runDir with the tree-zoom*
// prefix. No test hooks, no mocks, no execution outside the guarded slot.

import fs from "node:fs";
import path from "node:path";
import { settleCamera } from "../harness/m2.mjs";
import { rawShot, percentToRaw } from "./adaptive-pixels.mjs";

// ---------------------------------------------------------------------------
// Contract constants (all tolerances pixel-justified; see comments).
// ---------------------------------------------------------------------------
const CASE_NAME = "m7-new-tree";
const MODULE_NAME = "tree-zoom";
const SLIDER_SELECTOR = 'input[data-action="zoom-slider"]';
const SLIDER_RAW_MAX = 1000;
const LEVELS_DESC = Object.freeze([100, 65, 35, 25]);
const LEVELS_ASC = Object.freeze([25, 35, 65, 100]);
const PLANNER_WORLD = Object.freeze({ x: 20, y: 31, w: 300, h: 79 }); // initial world rect
const SCALE_TOL_PCT = 1.5;        // settled camera scale vs target pct (slider px snap)
const RECT_TOL_PX = 2.5;          // published rect vs world-rect transform (CSS px)
const PAN_ATTEMPTS = 3;           // real drags to pan the planner back into view
// Forest theme (M6GraphScene ThemeColors defaults, verified in source):
const FRAME = Object.freeze([0x62, 0xad, 0x85]);   // planner/tree frame accent
const FILL = Object.freeze([0x18, 0x36, 0x29]);    // canvas + planner fill (SAME color)
const PLUS_GREEN = Object.freeze([0x84, 0xdb, 0xb1]); // the "+" glyph (theme accent light green)
const THEME_TEXT = Object.freeze([0xe2, 0xec, 0xe7]); // "New" caption ink (theme.text, near-white)
const FORBIDDEN = Object.freeze([                   // never in the planner: no state, no meter bar
  Object.freeze([0xf3, 0xcf, 0x83]), // warning amber
  Object.freeze([0xff, 0xb1, 0xa2]), // failure red
]);
const COLOR_TOL = 48;             // frame/fill classification (blend-safe nearest below)
const PLUS_TOL = 24;              // "+" vs frame #62ad85 incl AA: smaller tolerance + nearest
const BORDER_WORLD = 3;           // card border thickness in WORLD units (x scale x DPR in px)
const AA_PX = 1;                  // anti-aliasing margin beyond the border band
// Renderer-derived corner geometry (ProgressiveScene.scala, VERIFIED):
//   - every card instance pushes cardData(o+23) = CardRadius = 8.0 WORLD
//     units ("original shell rx=8"); the planner (variant-4) rides the
//     same instance path;
//   - planner edge AA: fillA = 1 - smoothstep(-0.5, 0.5, d) -> ±0.5 world;
//   - the 3-unit INSIDE border arc crosses each rounded corner (expected
//     non-fill 3-5px from the edges at 100%, ~2px at 65% — Mac-observed,
//     correct renderer geometry, not a product bug).
const CORNER_RADIUS_WORLD = 8.0;  // ProgressiveScene.CardRadius
const SDF_AA_WORLD = 0.5;         // smoothstep(-0.5, 0.5, d) edge AA
const ACCENT_TOL = 16;            // tighter: forbidden state colors must be ABSENT (exact paint)
// Per-level pixel floors (25% tile is only ~75x20 CSS px — floors scale down;
// the FIRST guarded run may tune these, they are deliberately conservative).
const LEVEL_FLOORS = Object.freeze({
  100: Object.freeze({ frame: 24, tree: 6, plus: 4, caption: 6 }),
  65: Object.freeze({ frame: 10, tree: 4, plus: 3, caption: 4 }), // 195px wide: caption full
  35: Object.freeze({ frame: 6, tree: 3, plus: 2, caption: 0 }),  // 105px < 130: caption ABSENT
  25: Object.freeze({ frame: 6, tree: 2, plus: 2, caption: 0 }),  //  75px < 130: caption ABSENT
});
const CAPTION_MAX_FADED = 1;      // AA residue allowed in the faded caption subregion
const STRIP_MAX_INK = 1;          // far-right meter strip: blank inside the border (AA residue)
const FILL_FRACTION_MIN = 0.5;    // interior must read as fill (ink/glyph allowed above)

const tzErr = (msg) => new Error(`tree-zoom: ${msg}`);
const clip = (s, n = 200) => String(s ?? "").slice(0, n);

function safeId(value) {
  const s = String(value ?? "");
  if (!/^[A-Za-z0-9:._-]{1,128}$/.test(s)) throw tzErr(`unsafe id rejected: ${clip(s, 40)}`);
  return s;
}

const dist = (r, g, b, [rr, gg, bb]) =>
  Math.max(Math.abs(r - rr), Math.abs(g - gg), Math.abs(b - bb));
const within = (r, g, b, c, tol) => dist(r, g, b, c) <= tol;

// ---------------------------------------------------------------------------
// Real-input helpers (slider drag, camera settle, canvas pan) — no hooks.
// ---------------------------------------------------------------------------
function normalizeCam(p) {
  if (!p || typeof p !== "object") return null;
  const fin = (x) => (Number.isFinite(Number(x)) ? Number(x) : null);
  const scale = fin(p.cameraScale) ?? fin(p.scale);
  // Sign source: ForestApp data-camera-x/y bind camera.offsetX/offsetY;
  // Camera.screenOf = (world + offset) * scale. cameraX IS offsetX.
  return { scale, offsetX: fin(p.cameraX), offsetY: fin(p.cameraY), stage: p.stage ?? null };
}

async function settle(page, { timeoutMs = 6000 } = {}) {
  try {
    const cam = normalizeCam(await settleCamera(page, { timeoutMs, pollMs: 100 }));
    if (!cam || cam.scale === null) return { ok: false, error: "camera probe missing/NaN" };
    return { ok: true, cam };
  } catch (err) {
    return { ok: false, error: clip(err?.message ?? err, 120) };
  }
}

async function sliderGeo(page) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    const r = el.getBoundingClientRect();
    const coarse = window.matchMedia("(pointer: coarse)").matches;
    return {
      left: r.left, top: r.top, width: r.width, height: r.height,
      min: Number(el.min), max: Number(el.max), step: Number(el.step),
      value: Number(el.value), thumbPx: coarse ? 28 : 18,
    };
  }, SLIDER_SELECTOR);
}

const sliderXForRaw = (geo, raw) => {
  const travel = Math.max(0, geo.width - geo.thumbPx);
  const v = Math.max(0, Math.min(SLIDER_RAW_MAX, raw));
  return geo.left + geo.thumbPx / 2 + (v / SLIDER_RAW_MAX) * travel;
};

// REAL pointer drag of the slider thumb to `pct` (piecewise map via
// percentToRaw), then camera settle. Fail-closed on an absent slider.
async function dragSliderTo(page, pct) {
  const geo = await sliderGeo(page);
  if (!geo || geo.width <= 0) throw tzErr("zoom slider absent (F3 integration expected RED)");
  const y = geo.top + geo.height / 2;
  const curX = sliderXForRaw(geo, geo.value);
  const tx = sliderXForRaw(geo, percentToRaw(pct));
  await page.mouse.move(curX, y);
  await page.mouse.down();
  const steps = 8;
  for (let i = 1; i <= steps; i += 1) {
    await page.mouse.move(curX + (tx - curX) * (i / steps), y);
  }
  await page.mouse.up();
  const cam = await settle(page);
  if (!cam.ok) throw tzErr(`camera did not settle after slider drag to ${pct}%: ${cam.error}`);
  return cam.cam;
}

// REAL pointer-drag pan on the canvas (content follows the pointer).
async function panCanvas(page, box, dx, dy) {
  const cx = box.x + box.width / 2;
  const cy = box.y + box.height / 2;
  await page.mouse.move(cx, cy);
  await page.mouse.down();
  const steps = 10;
  for (let i = 1; i <= steps; i += 1) {
    await page.mouse.move(cx + (dx * i) / steps, cy + (dy * i) / steps);
  }
  await page.mouse.up();
  return settle(page);
}

async function canvasBox(page) {
  return page.evaluate(() => {
    const el = document.querySelector("canvas.progressive-canvas");
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return { x: r.left, y: r.top, width: r.width, height: r.height };
  });
}

// The app diagnostic: CANVAS-RELATIVE JSON string [x,y,w,h] in canvas CSS px
// IFF the planner intersects the viewport, else the STRING "null". Missing /
// unknown shapes are RED facts (fail closed — the publisher is app-side,
// [M7-NEW-TREE-WEBGL]).
async function plannerRect(page) {
  const raw = await page.evaluate(() => window.__dfPlanner ?? null);
  if (typeof raw !== "string") {
    return { ok: false, error: `__dfPlanner diagnostic missing/not a string (got ${typeof raw})` };
  }
  if (raw.trim() === "null") return { ok: true, rect: null };
  let v;
  try { v = JSON.parse(raw); } catch { return { ok: false, error: `__dfPlanner unparseable: ${clip(raw, 60)}` }; }
  if (!Array.isArray(v) || v.length !== 4 || !v.every((n) => Number.isFinite(Number(n)))) {
    return { ok: false, error: `__dfPlanner bad shape: ${clip(raw, 60)}` };
  }
  const [x, y, w, h] = v.map(Number);
  return { ok: true, rect: { x, y, w, h } };
}

// CANVAS-LOCAL intersection (the rect is canvas-relative — the page box is
// NEVER subtracted and NEVER used here).
const intersectsCanvas = (r, box) =>
  r && r.x < box.width && r.x + r.w > 0 && r.y < box.height && r.y + r.h > 0;

// ---------------------------------------------------------------------------
// Pixel measurement of the ACTUAL canvas screenshot at the CANVAS-RELATIVE
// published rect. rawShot -> {width, height, bpp, pixels} (pngcodec subset).
// ---------------------------------------------------------------------------
function measurePlannerPixels(img, rect, box, pct) {
  // Canvas-screenshot CSS px -> image px (DPR-safe: derive the scale). The
  // rect is ALREADY canvas-relative: no page-box offset is subtracted.
  const k = img.width / Math.max(1, box.width);
  const x0 = Math.max(0, Math.round(rect.x * k));
  const y0 = Math.max(0, Math.round(rect.y * k));
  const x1 = Math.min(img.width, Math.round((rect.x + rect.w) * k));
  const y1 = Math.min(img.height, Math.round((rect.y + rect.h) * k));
  const W = x1 - x0; const H = y1 - y0;
  if (W < 3 || H < 3) {
    return { ok: false, error: `planner rect degenerate in image space (${W}x${H})` };
  }
  // Border band = 3 WORLD units * scale * DPR, PLUS 1px AA; every subregion
  // inset uses t + AA_PX so no border/AA pixel can ever be counted as ink.
  const worldScale = rect.w / PLANNER_WORLD.w; // == camera scale (300-world tile)
  const t = Math.max(1, Math.round(BORDER_WORLD * worldScale * k));
  const ins = t + AA_PX;
  const floors = LEVEL_FLOORS[pct];
  if (!floors) return { ok: false, error: `no pixel floors for level ${pct}` };
  // Subregions (image px), all INSIDE border + AA:
  //  - tree LEFT: left 30% x top 60% (the 🌲 emoji sits above "New");
  //  - plus: #84dbb1 at ~60% of the width (52%..68% window);
  //  - caption bottom-left: left 50% x bottom 34% ("New", theme.text);
  //  - meter strip FAR-RIGHT (~14% width): gated ONLY in its ACTUAL
  //    vertical meter area — the central span between the renderer's real
  //    rounded corners, DERIVED (not hardcoded) from CardRadius 8 world +
  //    SDF AA ±0.5 world * scale * DPR + 1px raster; corner-zone non-fill
  //    is measured (stripIgnored), never gated. The whole-rect forbidden
  //    state scan is untouched by this exclusion.
  const treeX1 = x0 + Math.round(W * 0.30);
  const treeY1 = y0 + Math.round(H * 0.60);
  const plusX0 = x0 + Math.round(W * 0.52);
  const plusX1 = x0 + Math.round(W * 0.68);
  const capX1 = x0 + Math.round(W * 0.50);
  const capY0 = y1 - ins - Math.round(H * 0.34);
  const stripX0 = x1 - ins - Math.max(2, Math.round(W * 0.14));
  // Corner zone in image px: (radius + AA) world * scale * DPR + raster.
  const radZone = Math.max(1,
    Math.round((CORNER_RADIUS_WORLD + SDF_AA_WORLD) * worldScale * k) + AA_PX);
  const stripY0 = y0 + radZone;
  const stripY1 = y1 - radZone;
  const stripDegenerate = stripY1 - stripY0 < 1; // tiny rect: no central meter area
  const px = (x, y) => {
    const o = (y * img.width + x) * img.bpp;
    return [img.pixels[o], img.pixels[o + 1] ?? 0, img.pixels[o + 2] ?? 0];
  };
  let frame = 0, fill = 0, accent = 0, treeLeft = 0, plusRight = 0, captionInk = 0, stripInk = 0, stripIgnored = 0;
  let interior = 0, interiorFill = 0;
  for (let y = y0; y < y1; y += 1) {
    for (let x = x0; x < x1; x += 1) {
      const [r, g, b] = px(x, y);
      // Forbidden state colors must NEVER appear (tight tolerance).
      if (FORBIDDEN.some((a) => within(r, g, b, a, ACCENT_TOL))) accent += 1;
      // Blend-safe classification: frame only when NEARER the frame color
      // than the fill within tolerance (the fill EQUALS the canvas
      // background — no false greens from background blends).
      const dFrame = dist(r, g, b, FRAME);
      const dFill = dist(r, g, b, FILL);
      const isFrame = dFrame <= COLOR_TOL && dFrame < dFill;
      const isFill = !isFrame && dFill <= COLOR_TOL;
      // 🌲 TRUE-COLORED platform emoji: saturated-green dominance (not a
      // palette color — any platform render qualifies).
      const isTreeEmoji = g > 70 && g - r > 45 && g - b > 25;
      // "+" glyph: #84dbb1 with a SMALL tolerance, and NEARER the plus green
      // than the frame green (AA blends between #84dbb1 and #62ad85 stay
      // classified as frame).
      const dPlus = dist(r, g, b, PLUS_GREEN);
      const isPlus = dPlus <= PLUS_TOL && dPlus < dFrame;
      // "New" caption: ACTUAL measured near-neutral BRIGHT channels — the
      // pixel's OWN g,b compared to the pixel's r (NOT the theme constants)
      // — PLUS nearness to theme.text #e2ece7 (threshold kept, not relaxed).
      const isCaptionInk = r > 105 && Math.abs(g - r) < 25 && Math.abs(b - r) < 25
        && dist(r, g, b, THEME_TEXT) <= COLOR_TOL;
      const onBorder = x - x0 < t || x1 - 1 - x < t || y - y0 < t || y1 - 1 - y < t;
      if (onBorder && isFrame) frame += 1;
      // Tree: TRUE interior (ins = 3-world border + AA + 1px raster), LEFT
      // corners excluded via the derived radZone, and FRAME pixels REJECTED:
      // the frame rgb (98,173,133) ITSELF satisfies green dominance
      // (g>70, g-r=75>45, g-b=40>25), so dFrame must exceed COLOR_TOL —
      // frame/emoji and frame/fill AA blends stay within tol and are out.
      // Area stays ample: at 25% the region is ~20x9px (real gate observed
      // 66 hits pre-exclusion; floor 2 keeps a wide margin).
      if (x >= x0 + ins && x < treeX1 && y >= y0 + radZone && y < treeY1
        && isTreeEmoji && dFrame > COLOR_TOL) treeLeft += 1;
      if (x >= plusX0 && x < plusX1 && !onBorder && isPlus) plusRight += 1;
      if (x < capX1 && y >= capY0 && !onBorder && isCaptionInk) captionInk += 1;
      if (x >= stripX0 && !onBorder) {
        if (y >= stripY0 && y < stripY1) { if (!isFill) stripInk += 1; }
        else if (!isFill) stripIgnored += 1; // corner/top-bottom zone: measured, not gated
      }
      const inner = x - x0 >= ins && x1 - 1 - x >= ins
        && y - y0 >= ins && y1 - 1 - y >= ins;
      if (inner) { interior += 1; if (isFill) interiorFill += 1; }
    }
  }
  return {
    ok: true,
    frame, treeLeft, plusRight, captionInk, stripInk, stripIgnored, accent, interior,
    stripDegenerate, radZonePx: radZone,
    fillFraction: interior > 0 ? interiorFill / interior : 0,
    floors,
    rectImage: { x: x0, y: y0, w: W, h: H },
    subregions: {
      borderPx: t, aaPx: AA_PX,
      treeLeft: { x: x0 + ins, y: y0 + radZone, w: treeX1 - x0 - ins, h: treeY1 - y0 - radZone },
      plusRight: { x: plusX0, y: y0 + ins, w: plusX1 - plusX0, h: H - 2 * ins },
      caption: { x: x0 + ins, y: capY0, w: capX1 - x0 - ins, h: y1 - ins - capY0 },
      meterStrip: { x: stripX0, y: stripY0, w: x1 - ins - stripX0, h: Math.max(0, stripY1 - stripY0),
        cornerZonePx: radZone, degenerate: stripDegenerate,
        ignoredZones: { topY: y0 + ins, bottomY: stripY1 } },
    },
  };
}

// ---------------------------------------------------------------------------
// The case.
// ---------------------------------------------------------------------------
export async function runTreeZoom({ open, runDir, rootId } = {}) {
  const facts = [];
  const measurements = { case: CASE_NAME, module: MODULE_NAME, rootId: null, levels: [] };
  let ok = true;
  const note = (good, detail) => {
    ok = ok && !!good;
    facts.push(`${good ? "OK" : "FAIL"} ${detail}`);
  };
  try {
    if (typeof open !== "function") throw tzErr("open() required");
    if (typeof runDir !== "string" || runDir.length === 0) throw tzErr("runDir required");
    const rid = safeId(rootId);
    measurements.rootId = rid;
    fs.mkdirSync(runDir, { recursive: true, mode: 0o700 });

    const page = await open();
    if (!page || typeof page.evaluate !== "function") throw tzErr("open() did not return a page");

    const box = await canvasBox(page);
    if (!box || box.width <= 0 || box.height <= 0) throw tzErr("canvas.progressive-canvas absent");

    const shotPath = (name) => path.join(runDir, `tree-zoom-${safeId(name)}.png`);
    const capture = async (name) => {
      const buf = await page.locator("canvas.progressive-canvas").screenshot();
      const p = shotPath(name);
      fs.writeFileSync(p, buf);
      return { buf, p, img: rawShot(buf) };
    };

    // Pan the planner back into view with REAL drags (centered zoom can crop
    // it). Canvas-relative intersection; returns {rect, cam} where cam is the
    // POST-PAN settled camera (the transform is re-proven against it).
    const plannerVisible = async (dir, pct) => {
      let pr = await plannerRect(page);
      if (!pr.ok) throw tzErr(`${dir} ${pct}%: ${pr.error}`);
      if (pr.rect && intersectsCanvas(pr.rect, box)) {
        const cam = await settle(page);
        if (!cam.ok) throw tzErr(`${dir} ${pct}%: settle failed: ${cam.error}`);
        return { rect: pr.rect, cam: cam.cam };
      }
      for (let attempt = 1; attempt <= PAN_ATTEMPTS; attempt += 1) {
        // Drag DOWN by half a viewport: the planner sits at the world top
        // (y31), so a downward content drag reveals it; bounded retries.
        const pan = await panCanvas(page, box, 0, box.height / 2);
        if (!pan.ok) throw tzErr(`${dir} ${pct}%: pan settle failed: ${pan.error}`);
        pr = await plannerRect(page);
        if (!pr.ok) throw tzErr(`${dir} ${pct}%: ${pr.error}`);
        if (pr.rect && intersectsCanvas(pr.rect, box)) {
          note(true, `${dir} ${pct}%: planner cropped by centered zoom — panned back (drag ${attempt})`);
          return { rect: pr.rect, cam: pan.cam };
        }
      }
      throw tzErr(`${dir} ${pct}%: planner still not intersecting after ${PAN_ATTEMPTS} real pans`);
    };

    const runLevel = async (dir, pct) => {
      const cam = await dragSliderTo(page, pct);
      const achieved = cam.scale * 100;
      note(Math.abs(achieved - pct) <= SCALE_TOL_PCT,
        `${dir} ${pct}%: settled scale=${achieved.toFixed(2)}% (stage=${cam.stage ?? "?"})`);
      if (Math.abs(achieved - pct) > SCALE_TOL_PCT) {
        throw tzErr(`${dir} ${pct}%: camera scale ${achieved.toFixed(2)}% off target`);
      }
      const { rect, cam: cam2 } = await plannerVisible(dir, pct);
      // SAME canvas transform — FULL identity vs the (post-pan) settled
      // camera: x/y AND size. Canvas-relative; sign source verified above.
      const ex = (PLANNER_WORLD.x + cam2.offsetX) * cam2.scale;
      const ey = (PLANNER_WORLD.y + cam2.offsetY) * cam2.scale;
      const ew = PLANNER_WORLD.w * cam2.scale;
      const eh = PLANNER_WORLD.h * cam2.scale;
      const d = Math.max(Math.abs(rect.x - ex), Math.abs(rect.y - ey),
        Math.abs(rect.w - ew), Math.abs(rect.h - eh));
      note(d <= RECT_TOL_PX,
        `${dir} ${pct}%: planner [${rect.x.toFixed(1)},${rect.y.toFixed(1)},${rect.w.toFixed(1)},${rect.h.toFixed(1)}] ` +
        `vs world-transform [${ex.toFixed(1)},${ey.toFixed(1)},${ew.toFixed(1)},${eh.toFixed(1)}] ` +
        `(scale ${cam2.scale.toFixed(3)}, maxDelta ${d.toFixed(2)}px)`);
      const shot = await capture(`${dir}-${pct}`);
      const m = measurePlannerPixels(shot.img, rect, box, pct);
      if (!m.ok) throw tzErr(`${dir} ${pct}%: ${m.error}`);
      note(m.frame >= m.floors.frame, `${dir} ${pct}%: frame #62ad85 band hits=${m.frame} (floor ${m.floors.frame})`);
      note(m.fillFraction >= FILL_FRACTION_MIN,
        `${dir} ${pct}%: interior fill #183629 fraction=${m.fillFraction.toFixed(2)}`);
      note(m.treeLeft >= m.floors.tree,
        `${dir} ${pct}%: 🌲 emoji saturated-green LEFT hits=${m.treeLeft} (floor ${m.floors.tree})`);
      note(m.plusRight >= m.floors.plus,
        `${dir} ${pct}%: "+" #84dbb1 at ~60% body hits=${m.plusRight} (floor ${m.floors.plus})`);
      if (pct >= 65) {
        note(m.captionInk >= m.floors.caption,
          `${dir} ${pct}%: "New" caption theme.text near-white bottom-left hits=${m.captionInk} (floor ${m.floors.caption}, rich)`);
      } else {
        // Adaptive fade: smoothstep(130,165,css.x) — 105px/75px are BELOW 130,
        // so the caption subregion must be (near-)EMPTY. Targeted proof, not
        // a raw total-ink drop (scale alone would also drop totals).
        note(m.captionInk <= CAPTION_MAX_FADED,
          `${dir} ${pct}%: "New" caption FADED/absent bottom-left hits=${m.captionInk} ` +
          `(cap ${CAPTION_MAX_FADED}; projected width ${(300 * cam2.scale).toFixed(0)}px < 130)`);
      }
      note(m.accent === 0, `${dir} ${pct}%: no warning/failure state colors in planner (hits=${m.accent})`);
      if (m.stripDegenerate) {
        // NO VACUOUS GREENS: a degenerate (<1px) central meter area means
        // there were NO nonzero strip pixels to gate — that is a RED fact,
        // never an automatic pass. The whole-rect forbidden-state scan
        // stays active regardless.
        note(false, `${dir} ${pct}%: meter strip central area degenerate (<1px) — ` +
          `no nonzero strip pixels to gate; VACUOUS GATE REJECTED ` +
          `(whole-rect forbidden-state scan still active, accent hits=${m.accent}; ` +
          `strip area/rect too small at this level)`);
      } else {
        note(m.stripInk <= STRIP_MAX_INK,
          `${dir} ${pct}%: far-right meter strip blank in ACTUAL vertical meter area ` +
          `(central span inside rightmost ~14% x, corners excluded via derived radius ` +
          `${m.radZonePx}px = (8+0.5)world*scale*dpr+raster; ink=${m.stripInk}, cap ${STRIP_MAX_INK}; ` +
          `corner-zone ignored non-fill=${m.stripIgnored})`);
      }
      measurements.levels.push({
        direction: dir, targetPct: pct, achievedPct: achieved,
        camera: { scale: cam2.scale, offsetX: cam2.offsetX, offsetY: cam2.offsetY, stage: cam2.stage },
        plannerRect: rect, shot: path.basename(shot.p), pixels: m,
      });
      return m;
    };

    // Descending pass 100 -> 65 -> 35 -> 25, then ascending 25 -> ... -> 100.
    // `seen` indexing: numeric keys = DESCENDING passes (seen[100]/seen[25]
    // are the desc shots); "asc<pct>" keys = ascending passes (no clobber).
    const seen = {};
    for (const pct of LEVELS_DESC) seen[pct] = await runLevel("desc", pct);
    for (const pct of LEVELS_ASC) seen[`asc${pct}`] = await runLevel("asc", pct);
    // Adaptive simplification SUMMARY (targeted subregions at both ENDS of
    // the descending pass — seen[100] desc-rich vs seen[25] desc-faded):
    const rich = seen[100]; const faded = seen[25];
    note(rich.captionInk >= rich.floors.caption && faded.captionInk <= CAPTION_MAX_FADED,
      `adaptive: caption ${rich.captionInk}px (rich 100%) -> ${faded.captionInk}px (faded 25%) ` +
      `while tree ${faded.treeLeft}px and + ${faded.plusRight}px stay distinct`);

    note(true, `levels measured: ${measurements.levels.length} (4 descending + 4 ascending)`);
  } catch (err) {
    ok = false;
    facts.push(`FAIL ${clip(err?.message ?? err, 200)}`);
  }
  // Measurements ALWAYS written — also on failure (partial facts + failure).
  try {
    if (typeof runDir === "string" && runDir.length > 0) {
      fs.mkdirSync(runDir, { recursive: true, mode: 0o700 });
      const mPath = path.join(runDir, "tree-zoom-measurements.json");
      fs.writeFileSync(mPath, JSON.stringify({ ...measurements, ok, facts }, null, 2));
      facts.push(`OK measurements written: ${path.basename(mPath)}`);
    }
  } catch (err) {
    ok = false;
    facts.push(`FAIL measurements write failed: ${clip(err?.message ?? err, 120)}`);
  }
  return { ok, detail: facts.join(" | ").slice(0, 4000) };
}

export default runTreeZoom;