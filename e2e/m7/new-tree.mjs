// DarkForest M7 new-tree acceptance e2e module (`e2e/m7/new-tree.mjs`).
// Owner: THIS FILE ONLY ([M7-NEW-TREE-WEBGL-20261226] coordinator assignment;
// the registration executor owns runner registration — main.mjs CASES +
// dispatch (ALREADY LANDED: `m7-new-tree`, dynamic import + runNewTree call),
// e2e/run CASES_ALL/CASE_MODULE and coverage.json ids — NOT here).
//
// CASE ROLE: the ADDITIVE independent canonical case `m7-new-tree` — a REAL
// synthetic demo server EXACTLY like m7-folds: fresh frozen fixture stock on
// the run-owned disposable PostgreSQL isolation, the same isolation vars as
// m7-folds (in-memory producer token, run-owned fake Canvas stub, fixture
// frozen clock DF_M4_NOW_SECONDS) PLUS DF_DEMO_MODE=synthetic for the ISOLATED
// ANA PICKER; NO manage switch (DF_M4_MANAGE stays absent — fail-closed; this
// case performs NO manage actions). Registration owns the env overlay; this
// module NEVER touches env, argv, files outside runDir or services. Synthetic
// fixtures only; fake external Canvas only. Fresh ingest + Ana picker graph
// exactly as m7-folds — NO shared login, NO mocks.
//
// SUBJECT: the NEW WebGL LOCAL CREATION ACTION (tree/New tile) painted by the
// progressive scene — 300x79 at world x=20 y31 (position tolerance <= 2px),
// forest fill #183629 with the #62ad85 frame, left activity tile (🌲 tree
// glyph + "New") + right mint plus — and its clipping behaviour under the
// REAL camera. The DOM planner button stays KEYBOARD-ONLY and visually
// clipped (<= 1px): NO visible DOM duplicate; the pixel no-duplicate proof
// is a BAND-UNIQUENESS check (exactly ONE distinctive 79px framed planner
// tile in the top 165px reserved band — #183629 is EVERY card's fill, so a
// fill scan proves nothing). Diagnostic `window.__dfPlanner` is a JSON
// *string* [x,y,w,h] (canvas-local CSS px, the __dfHits convention) IFF the
// tile intersects the canvas region, else the literal string 'null'; the
// tile is NOT published in __dfHits (every hit id must be a fixture node
// id). NO phantom nulls: 'null' is only acceptable when the CAMERA
// TRANSFORM places the expected rect fully outside the canvas.
//
// RECORDER: EXACTLY the 7 literal ids below, IN ORDER — no other ids, no
// skips, no aborts on missing features. Every phase is measured, bounded and
// wrapped: a fault records a strong FAIL-closed verdict with observations;
// only registration-contract faults (missing handles) propagate. An id that
// never gathered a single observation is a recorded FAIL — never a vacuous
// pass, never a skip-as-pass.
//
// SIBLING DEPENDENCIES (parallel workers; consumed HERE, owned ELSEWHERE).
// Each is called on a FRESH Page from this module's own `open` helper —
//   `async open({mobile = false, reduced = false, actor = "ana"} = {})`
//   -> a REAL Playwright Page (NOT a wrapper object), fresh context EVERY
//   call; mobile = 390x844 hasTouch context; reduced = reducedMotion:"reduce"
//   set on the CONTEXT; actor selects the demo account ("rae" = the read-only
//   reader). Args passed to EACH sibling: {open, runDir, rootId} with
//   rootId = fixture.selectedId.
//   * e2e/m7/tree-zoom.mjs   -> runTreeZoom({open, runDir, rootId})
//       -> {ok, detail}            (id m7-tree-zoom; mobile touch surface)
//   * e2e/m7/tree-motion.mjs -> runTreeMotion({open, runDir, rootId})
//       -> {motion:{ok,detail}, reversal:{ok,detail}}  (ids m7-tree-motion,
//          m7-tree-reversal; fresh normal-motion desktop page)
//   * e2e/m7/tree-access.mjs -> runTreeAccess({open, runDir, rootId})
//       -> {ok, detail}            (id m7-tree-access; reduced + "rae" reader)
// DEVIATION (deliberate, fail-closed discipline — the folds.mjs pattern): the
// siblings are consumed via DYNAMIC import inside try/catch rather than a
// static import, so a pending sibling records its ids FAIL-closed ("sibling
// did not complete") instead of killing module load and every other id. The
// called signatures are EXACTLY the assignment contract; `detail` is a string.
//
// PIXEL PROOFS: ACTUAL screenshots decoded with e2e/m6/pngcodec decodePngRaw
// (no fake pixels, never a DOM-only pass): frame #62ad85 border ink, fill
// #183629 ink, left tile glyph/"New" ink, right plus ink, and band
// UNIQUENESS (one framed 79px tile in the reserved band — no duplicate).
// Expected screen coords are compared against the CAMERA
// (data-camera-x/y, data-camera-scale on [data-region='progressive']):
// expected = (world + cam) * scale, world = (20, 31), tolerance <= 2 px.
//
// CLIFF (Mac top+1 -> -1): the REQUIRED real-wheel top sequence +1 -> -1 ->
// -77 -> -83. Pixels MUST remain until the LAST 2px slice (screenBottom >
// 0): __dfPlanner still published, surviving frame/fill pixels verified in
// the strip, and the toolbar `button[data-action="open-plant"]` stays HIDDEN
// while ANY slice is visible — it may appear only when the tile is FULLY
// gone (opener visible; a REAL click on it is the toolbar fallback that must
// open the plant dock). A REAL click on the surviving 2px strip must also
// open the plant dock (the WebGL tile IS the action). EVERY step demands
// its own screenshot — a missed screenshot is NEVER a pass. Restore from
// wholly-out states uses the REAL Reset control (button.zoom-reset
// [data-action="zoom-reset"] -> Camera.identity): panTileTopTo returns
// immediately once the rect is null and CANNOT restore. LEFT edge: partial
// -100 then fully out then Reset. RIGHT/BOTTOM: REAL 800% zoom via the
// slider's right end + pan back to the origin (real wheel feedback),
// forcing real right+bottom overflow clipping, compared to the camera
// transform, then Reset.
//
// BUDGET: soft cap SOFT_BUDGET_MS; over budget = recorded fail, never a
// skip. The whole case stays reliably inside the 300s watchdog.
import fs from "node:fs";
import path from "node:path";
import { waitUntil } from "../harness/browser.mjs";
import { postIngest } from "../harness/ingest.mjs";
import { decodePngRaw } from "../m6/pngcodec.mjs";
import { settleCamera, wheelAt } from "../harness/m2.mjs";

// The 7 literal evidence ids (dispatch order, IN ORDER).
const NEW_TREE_EVIDENCE_IDS = Object.freeze([
  "m7-tree-scene",
  "m7-tree-clip",
  "m7-tree-zoom",
  "m7-tree-motion",
  "m7-tree-reversal",
  "m7-tree-access",
  "m7-tree-health",
]);

const INGEST_BATCH_LIMIT = 20; // m6real bounded-batch discipline
const SOFT_BUDGET_MS = 185000; // bounded phases; over budget = recorded fail
const DESKTOP_VIEWPORT = Object.freeze({ width: 1440, height: 950 });
const MOBILE_VIEWPORT = Object.freeze({ width: 390, height: 844 });
// The new WebGL local creation action (assignment literals):
const TILE_W = 300, TILE_H = 79; // desktop width / height (CSS px at scale 1)
const WORLD_X = 20, WORLD_Y = 31; // world position (correction: x=20 y31)
const POS_TOL_PX = 2; // REQUIRED world->screen position tolerance (<= 2 px)
const SIZE_TOL_PX = 2;
// Exact original #plant-node colours (darkforest/web/static/style.css
// parity via browser/web/style.css --m6-planner-*): frame/fill/tile.
// NOTE: #183629 is the fill of EVERY canvas card — it proves NOTHING about
// duplicates; the no-duplicate proof is the band-uniqueness check below.
const FRAME = [0x62, 0xad, 0x85]; // #62ad85
const FILL = [0x18, 0x36, 0x29]; // #183629
const TILE_BG = [0x10, 0x27, 0x1e]; // #10271e (left activity tile)
const COLOR_TOL = 12; // TIGHT max-abs channel tolerance for colour matching
const INK_MIN_GLYPH = 60; // minimum non-bg pixels in the left tile rect
const INK_MIN_PLUS = 30; // minimum non-bg pixels in the plus zone
const BAND_H = 165; // world reserved band (ForestApp: 31+79+7+48 = 165)
const STRAY_FRAME_MAX = 12; // AA-tolerant stray frame px outside the tile in band
const PAN_STEP_PX = 120; // max CSS-px travel per wheel call (no overshoot)
const PAN_MAX_ITER = 40; // feedback-loop cap per target
const PAN_SETTLE_MS = 8000;
// The REQUIRED real-wheel top sequence (correction): +1 (one px INSIDE),
// -1 (the MAC CLIFF: one px past), -77 (the LAST 2px slice: -77+79=2),
// -83 (FULLY out: -83+79=-4). Left edge: partial -100 (200px of 300
// visible), then fully out. Right/bottom: REAL 800% zoom (slider right end;
// Camera.MaxScale 8.0 / M7Zoom MaxPct 800) + pan back to the origin — the
// tile becomes 2400x632 and overflows BOTH edges ((31+79)*8=880 > canvas
// height; 20*8+2400 > width) — forced real bottom+right clipping.
const TOP_PLUS1 = 1;
const TOP_MINUS1 = -1;
const TOP_MINUS77 = -77;
const TOP_MINUS83 = -83;
const LEFT_PARTIAL = -100;
const ZOOM_MAX_SCALE = 8.0;

const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const CANONICAL_CONVERSATION_RE = /^canvas:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

const err = (msg) => new Error(`new-tree: ${msg}`);
const clip = (s, n = 300) => String(s ?? "").slice(0, n);
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const round2 = (v) => (v === null || v === undefined ? null : Math.round(v * 100) / 100);

async function boundedWait(fn, description, { timeoutMs = 15000, pollMs = 150 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (e) {
    return { ok: false, error: clip(e?.message ?? e) };
  }
}

async function withTimeout(promise, ms, label) {
  let timer = null;
  try {
    return await Promise.race([
      promise,
      new Promise((resolve, reject) => {
        timer = setTimeout(() => reject(new Error(`${label} exceeded ${ms}ms`)), ms);
      }),
    ]);
  } finally {
    if (timer !== null) clearTimeout(timer);
  }
}

// ---------------------------------------------------------------------------
// Screenshots: fresh named shots under runDir/screenshots (bounded names,
// mode 0700, sanitized — synthetic UI only). A skipped PNG is noted in the
// observation detail; it never aborts a phase (the decoded pixels are proof).
// ---------------------------------------------------------------------------
function makeShots(runDir) {
  const dir = path.join(runDir, "screenshots");
  try { fs.mkdirSync(dir, { recursive: true, mode: 0o700 }); } catch { /* shot() records */ }
  let seq = 0;
  return async function shot(page, label) {
    seq += 1;
    const safe = /^[A-Za-z0-9._-]{1,40}$/.test(label) ? label : "x";
    const name = `m7-tree-${String(seq).padStart(2, "0")}-${safe}.png`;
    try {
      fs.writeFileSync(path.join(dir, name), await page.screenshot({ fullPage: false }));
      return name;
    } catch (e) {
      return `unavailable: ${clip(e?.message ?? e, 80)}`;
    }
  };
}

// ---------------------------------------------------------------------------
// The in-page WS counting probe (installed BEFORE the first navigation via
// addInitScript so it survives the demo-picker reload — the folds.mjs proven
// wrapper discipline). COUNTS/GRAMMAR ONLY: created sockets, watch
// generations, applied/refuse/close counts and a BOOLEAN binding-grammar
// scan. NEVER a payload, NEVER a token value.
// ---------------------------------------------------------------------------
function wsProbeInitScript() {
  return {
    content:
      "window.__dfTreeWsProbe = { created: 0, sent: { watch: [], applied: 0, other: 0 }, " +
      "recv: { total: 0 }, refuse: 0, closeCalls: 0, bindingHits: 0 };\n" +
      "(() => {\n" +
      "  const p = window.__dfTreeWsProbe;\n" +
      "  const BIND = /dfdemo-[0-9a-f]{32}/;\n" +
      "  const bumpBind = (s) => { if (typeof s === 'string' && BIND.test(s)) p.bindingHits += 1; };\n" +
      "  const Real = window.WebSocket;\n" +
      "  window.WebSocket = new Proxy(Real, {\n" +
      "    construct(target, args) {\n" +
      "      const ws = new target(...args);\n" +
      "      p.created += 1;\n" +
      "      const origSend = ws.send.bind(ws);\n" +
      "      ws.send = (data) => {\n" +
      "        try {\n" +
      "          bumpBind(data);\n" +
      "          if (typeof data === 'string') {\n" +
      "            const obj = JSON.parse(data);\n" +
      "            if (obj && obj.type === 'm2.watch') {\n" +
      "              if (p.sent.watch.length < 200) p.sent.watch.push(String(obj.generation ?? ''));\n" +
      "            } else if (obj && obj.type === 'm2.applied') { p.sent.applied += 1; }\n" +
      "            else { p.sent.other += 1; }\n" +
      "          }\n" +
      "        } catch (e) { /* not JSON / not a frame: counts stay */ }\n" +
      "        return origSend(data);\n" +
      "      };\n" +
      "      const origClose = ws.close.bind(ws);\n" +
      "      ws.close = (...a) => { p.closeCalls += 1; return origClose(...a); };\n" +
      "      ws.addEventListener('message', (event) => {\n" +
      "        try {\n" +
      "          bumpBind(event.data);\n" +
      "          p.recv.total += 1;\n" +
      "          if (typeof event.data === 'string') {\n" +
      "            const obj = JSON.parse(event.data);\n" +
      "            if (obj && obj.type === 'refuse') p.refuse += 1;\n" +
      "          }\n" +
      "        } catch (e) { /* undelivered/unparsed: the total still counts */ }\n" +
      "      });\n" +
      "      return ws;\n" +
      "    },\n" +
      "  });\n" +
      "  // WebGL context-loss counter (shader/context health — counts only).\n" +
      "  window.__dfTreeGlLoss = { lost: 0, restored: 0 };\n" +
      "  document.addEventListener('webglcontextlost', () => { window.__dfTreeGlLoss.lost += 1; }, true);\n" +
      "  document.addEventListener('webglcontextrestored', () => { window.__dfTreeGlLoss.restored += 1; }, true);\n" +
      "})();\n",
  };
}

async function readWsProbe(page) {
  try {
    return await page.evaluate(() => {
      const p = window.__dfTreeWsProbe;
      if (!p) return null;
      return {
        created: p.created,
        watchGens: p.sent.watch.slice(),
        applied: p.sent.applied,
        recvTotal: p.recv.total,
        refuse: p.refuse,
        closeCalls: p.closeCalls,
        bindingHits: p.bindingHits,
        glLost: window.__dfTreeGlLoss ? window.__dfTreeGlLoss.lost : null,
      };
    });
  } catch {
    return null; // execution context destroyed mid-navigation: honest null
  }
}

// ---------------------------------------------------------------------------
// Page fact readers (read-only measurements of the PUBLISHED probes; no
// script state writes, no forced state, no hidden test modes).
// ---------------------------------------------------------------------------
async function readHits(page) {
  return page.evaluate(() => {
    try { const a = JSON.parse(window.__dfHits || "[]"); return Array.isArray(a) ? a : []; } catch { return []; }
  });
}

/** Raw + parsed __dfPlanner. Contract: a JSON *string* — either 'null'
 *  (fully out) or '[x,y,w,h]' (canvas-local CSS px) when intersecting. */
async function readPlanner(page) {
  return page.evaluate(() => {
    const raw = window.__dfPlanner;
    if (typeof raw !== "string") return { type: typeof raw, raw: null, rect: null };
    let rect = null;
    try {
      const a = JSON.parse(raw);
      if (Array.isArray(a) && a.length === 4 && a.every((v) => typeof v === "number" && Number.isFinite(v))) {
        rect = { x: a[0], y: a[1], w: a[2], h: a[3] };
      }
    } catch { /* unparsable: rect stays null, raw kept for evidence */ }
    return { type: "string", raw, rect };
  });
}

async function readCanvasBox(page) {
  return page.evaluate(() => {
    const el = document.querySelector("canvas.progressive-canvas")
      || document.querySelector("[data-region='progressive'] canvas");
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return { left: r.left, top: r.top, width: r.width, height: r.height };
  });
}

async function readCamera(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-region='progressive']");
    if (!el) return null;
    const d = el.dataset;
    return {
      cameraX: d.cameraX !== undefined ? Number(d.cameraX) : null,
      cameraY: d.cameraY !== undefined ? Number(d.cameraY) : null,
      scale: d.cameraScale !== undefined ? Number(d.cameraScale) : null,
      motion: d.motion ?? null,
      connected: document.querySelector("[data-connection]")?.getAttribute("data-connection") ?? null,
    };
  });
}

/** The keyboard-only DOM planner button fact: it must EXIST for keyboard
 *  access but be visually clipped (<= 1px in a dimension, or hidden) —
 *  NEVER a visible duplicate of the WebGL tile. */
async function plannerDomFact(page) {
  return page.evaluate(() => {
    const els = [...document.querySelectorAll("button[data-action='open-planner'], .m6-planner")];
    return els.map((el) => {
      const r = el.getBoundingClientRect();
      const cs = getComputedStyle(el);
      const rendered = !el.hidden && cs.display !== "none" && cs.visibility !== "hidden"
        && Number(cs.opacity ?? "1") > 0.05;
      return {
        tag: el.tagName.toLowerCase(),
        hidden: !!el.hidden,
        display: cs.display,
        visibility: cs.visibility,
        w: Math.round(r.width * 100) / 100, h: Math.round(r.height * 100) / 100,
        clipped: rendered && (r.width <= 1 || r.height <= 1),
        visible: rendered && r.width > 1 && r.height > 1,
      };
    });
  });
}

/** Toolbar plant-dock opener visibility (data-action="open-plant"): the
 *  assignment gate — visible ONLY when the tile is FULLY gone. */
async function plantOpenerVisible(page) {
  return page.evaluate(() => {
    const b = document.querySelector('button[data-action="open-plant"]');
    if (!b || b.hidden) return false;
    const cs = getComputedStyle(b);
    if (cs.display === "none" || cs.visibility === "hidden") return false;
    const r = b.getBoundingClientRect();
    return r.width > 0 && r.height > 0;
  });
}

/** Plant-dock OPEN state — the ACTUAL RENDER, not the pressed flag:
 *  [data-region="plant"] (plantForm, ForestApp.scala ~2227) visible AND
 *  carrying visible child controls. aria-pressed and the #m3-plant strip
 *  state stay recorded as diagnostic facts only (never part of `open`). */
async function plantDockOpen(page) {
  return page.evaluate(() => {
    const b = document.querySelector('button[data-action="open-plant"]');
    const pressed = b ? b.getAttribute("aria-pressed") === "true" : false;
    const strip = document.querySelector("#m3-plant");
    const stripVisible = !!strip && !strip.hidden && strip.getBoundingClientRect().height > 0;
    const form = document.querySelector('[data-region="plant"]');
    let formVisible = false;
    let childControls = 0;
    if (form && !form.hidden) {
      const fr = form.getBoundingClientRect();
      if (fr.width > 0 && fr.height > 0) {
        formVisible = true;
        childControls = [...form.querySelectorAll("button, input, select, textarea, a, [data-action]")]
          .filter((el) => {
            const cs = getComputedStyle(el);
            const rr = el.getBoundingClientRect();
            return cs.display !== "none" && cs.visibility !== "hidden" && rr.width > 0 && rr.height > 0;
          }).length;
      }
    }
    return { pressed, stripVisible, formVisible, childControls, open: formVisible && childControls > 0 };
  });
}

/** The CAMERA-TRANSFORM expected rect: (world + camOffset) * scale.
 *  Every published rect must match this (tolerance <= POS_TOL_PX/SIZE),
 *  and a 'null' is only honest when this rect is fully outside the canvas
 *  — NO phantom nulls. */
async function cameraRect(page) {
  const cam = await readCamera(page);
  const scale = (cam && cam.scale) || 1;
  return {
    x: (WORLD_X + (cam?.cameraX ?? 0)) * scale,
    y: (WORLD_Y + (cam?.cameraY ?? 0)) * scale,
    w: TILE_W * scale,
    h: TILE_H * scale,
    scale,
    cam,
  };
}

/** REAL Reset: click button.zoom-reset [data-action="zoom-reset"] (the
 *  identity camera: scale 1, offsets 0) and wait for the tile to be
 *  republished. REQUIRED for restore from wholly-out states — the pan
 *  feedback loops cannot restore a null rect. */
async function resetView(page) {
  const clicked = await page.locator('button.zoom-reset[data-action="zoom-reset"]')
    .click({ timeout: 5000 }).then(() => true).catch(() => false);
  if (!clicked) return { ok: false, why: "zoom-reset control not clickable" };
  await settleCamera(page, { timeoutMs: PAN_SETTLE_MS }).catch(() => null);
  await sleep(250);
  const back = await boundedWait(async () => {
    const p = await readPlanner(page);
    return p.rect !== null;
  }, "planner republished after REAL Reset", { timeoutMs: 8000 });
  return { ok: back.ok, why: back.ok ? "" : clip(back.error ?? "") };
}

/** REAL 800% zoom: a REAL pointer click at the RIGHT end of the zoom slider
 *  (input[data-action="zoom-slider"], raw 0..1000 -> piecewise 5..800%,
 *  M7Zoom MaxPct 800 / Camera.MaxScale 8.0). Keyboard End on the focused
 *  slider is the bounded fallback ("Home/End jump to 5%/800%"). Returns the
 *  settled camera scale. */
async function zoomToMaxScale(page) {
  const slider = page.locator('input[data-action="zoom-slider"]');
  const sBox = await slider.boundingBox().catch(() => null);
  let how = "";
  if (sBox) {
    await page.mouse.click(sBox.x + sBox.width - 1, sBox.y + sBox.height / 2);
    how = "slider right-end click";
  } else {
    await slider.focus().catch(() => null);
    await page.keyboard.press("End");
    how = "slider End key";
  }
  await settleCamera(page, { timeoutMs: PAN_SETTLE_MS }).catch(() => null);
  await sleep(300);
  let cam = await readCamera(page);
  if (Math.abs((cam?.scale ?? 0) - ZOOM_MAX_SCALE) > 0.5 && sBox) {
    // bounded fallback: real End keypress on the focused slider
    await slider.focus().catch(() => null);
    await page.keyboard.press("End");
    await settleCamera(page, { timeoutMs: PAN_SETTLE_MS }).catch(() => null);
    await sleep(300);
    cam = await readCamera(page);
    how += " + End fallback";
  }
  return { ok: Math.abs((cam?.scale ?? 0) - ZOOM_MAX_SCALE) <= 0.5, scale: cam?.scale ?? null, how };
}

/** Pan the camera offsets back to the ORIGIN (0,0) with REAL wheel input.
 *  panTileBy is NOT usable here: after the 800% zoom journey the tile rect
 *  is NULL (wholly out), so there is no rect feedback — instead each
 *  iteration reads the ACTUAL camera offsets and issues ONE DIRECT wheel
 *  gesture for the full desired delta (dx = -offsetX*scale, dy =
 *  -offsetY*scale; wheelAt(page, -dx, -dy)), settles, and re-evaluates.
 *  Large direct deltas are fine (no 120px step limit for the origin pan);
 *  a camera clamp (no offset movement) stops honestly. */
async function panCameraToOrigin(page) {
  for (let i = 0; i < PAN_MAX_ITER; i += 1) {
    const cam = await readCamera(page);
    const scale = (cam?.scale) || 1;
    const dx = -(cam?.cameraX ?? 0) * scale; // screen px to bring offsets to 0
    const dy = -(cam?.cameraY ?? 0) * scale;
    if (Math.abs(dx) <= 2 && Math.abs(dy) <= 2) return { ok: true, cam };
    await wheelAt(page, -dx, -dy, { ctrl: false });
    await settleCamera(page, { timeoutMs: PAN_SETTLE_MS }).catch(() => null);
    await sleep(120);
    const now = await readCamera(page);
    const moved = Math.abs((now?.cameraX ?? 0) - (cam?.cameraX ?? 0)) * scale
      + Math.abs((now?.cameraY ?? 0) - (cam?.cameraY ?? 0)) * scale;
    if (moved < 0.5) return { ok: true, clamped: true, cam: now }; // clamp boundary
  }
  return { ok: false, why: "origin-pan iteration cap" };
}

// ---------------------------------------------------------------------------
// Pixel primitives (e2e/m6/pngcodec decodePngRaw — {width,height,bpp,pixels};
// rects in canvas-local CSS px scaled by ratio = img.width / cssWidth).
// ---------------------------------------------------------------------------
function imgFrom(buf, cssWidth) {
  const img = decodePngRaw(buf);
  img.ratio = cssWidth > 0 ? img.width / cssWidth : 1;
  return img;
}
const pxAt = (img, x, y) => {
  const o = (y * img.width + x) * img.bpp;
  return [img.pixels[o], img.pixels[o + 1] ?? 0, img.pixels[o + 2] ?? 0];
};
const dMax = (a, b) => Math.max(Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1]), Math.abs(a[2] - b[2]));
const rectBounds = (img, r) => ({
  X0: Math.max(0, Math.round(r.x * img.ratio)),
  X1: Math.min(img.width, Math.round((r.x + r.w) * img.ratio)),
  Y0: Math.max(0, Math.round(r.y * img.ratio)),
  Y1: Math.min(img.height, Math.round((r.y + r.h) * img.ratio)),
});
/** Count pixels inside rect (CSS px) whose max-channel distance to `color`
 *  is <= tol (tight match). */
function countColor(img, r, color, { tol = COLOR_TOL } = {}) {
  const bounds = rectBounds(img, r);
  let n = 0;
  for (let y = bounds.Y0; y < bounds.Y1; y += 1) {
    for (let x = bounds.X0; x < bounds.X1; x += 1) {
      if (dMax(pxAt(img, x, y), color) <= tol) n += 1;
    }
  }
  return n;
}
/** Count pixels that differ from ALL reference colours (text/glyph ink). */
function countInk(img, r, refs, { tol = COLOR_TOL } = {}) {
  const b = rectBounds(img, r);
  let n = 0;
  for (let y = b.Y0; y < b.Y1; y += 1) {
    for (let x = b.X0; x < b.X1; x += 1) {
      const px = pxAt(img, x, y);
      if (refs.every((c) => dMax(px, c) > tol)) n += 1;
    }
  }
  return n;
}
/** BAND-UNIQUENESS no-duplicate proof: EXACTLY ONE distinctive 79px framed
 *  planner tile in the top reserved band (BAND_H world px). #183629 is the
 *  fill of EVERY canvas card, so a fill scan proves nothing — instead:
 *  within the band, frame-colour (#62ad85) rows with a wide run (>= 40% of
 *  the tile width) must group into EXACTLY TWO contiguous border groups
 *  (top + bottom 3px borders) spanning ~79*scale vertically with ~300*scale
 *  wide runs; the side border columns must carry frame ink; and stray
 *  frame-colour pixels OUTSIDE the published rect (AA-tolerant) must be
 *  ~zero — a second painted tile would light any of these up. */
function bandTileFact(img, rect, scale) {
  const ratio = img.ratio;
  const bandH = Math.min(img.height, Math.round(BAND_H * scale * ratio));
  const minRun = Math.max(8, Math.round(TILE_W * scale * ratio * 0.4));
  const margin = Math.round(4 * ratio);
  const rectX0 = Math.round(rect.x * ratio), rectX1 = Math.round((rect.x + rect.w) * ratio);
  const rectY0 = Math.round(rect.y * ratio), rectY1 = Math.round((rect.y + rect.h) * ratio);
  const groups = [];
  let cur = null;
  let stray = 0;
  let sideLeft = 0, sideRight = 0;
  const sideW = Math.max(2, Math.round(3 * scale * ratio));
  for (let y = 0; y < bandH; y += 1) {
    let run = 0, best = 0, bestX0 = -1, x0 = -1, rowMax = 0;
    for (let x = 0; x < img.width; x += 1) {
      if (dMax(pxAt(img, x, y), FRAME) <= COLOR_TOL) {
        const inRectX = x >= rectX0 - margin && x < rectX1 + margin;
        const inRectY = y >= rectY0 - margin && y < rectY1 + margin;
        if (!inRectX || !inRectY) stray += 1;
        if (x0 < 0) x0 = x;
        run += 1;
        rowMax = Math.max(rowMax, run);
        if (run > best) { best = run; bestX0 = x0; }
        // side border columns (inside rect rows only)
        if (y >= rectY0 && y < rectY1) {
          if (x >= rectX0 && x < rectX0 + sideW) sideLeft += 1;
          if (x >= rectX1 - sideW && x < rectX1) sideRight += 1;
        }
      } else { x0 = -1; run = 0; }
    }
    const qualifies = best >= minRun && bestX0 >= rectX0 - margin && bestX0 <= rectX1;
    if (qualifies) {
      if (!cur) cur = { y0: y, y1: y, maxRun: rowMax };
      else { cur.y1 = y; cur.maxRun = Math.max(cur.maxRun, rowMax); }
    } else if (cur) { groups.push(cur); cur = null; }
  }
  if (cur) groups.push(cur);
  const spanPx = groups.length === 2 ? (groups[1].y1 - groups[0].y0 + 1) / ratio : 0;
  const fails = [];
  if (groups.length !== 2) fails.push(`expected EXACTLY 2 border-row groups (top+bottom) in the band, got ${groups.length}`);
  if (groups.length === 2) {
    if (Math.abs(spanPx - TILE_H * scale) > 4) fails.push(`border span ${round2(spanPx)}px != tile height ${round2(TILE_H * scale)}px (+-4)`);
    for (const g of groups) {
      if (g.maxRun < TILE_W * scale * ratio * 0.8) {
        fails.push(`border group (rows ${g.y0}..${g.y1}) max run ${round2(g.maxRun / ratio)}px < 80% of tile width ${round2(TILE_W * scale)}px`);
      }
    }
  }
  const sideMin = Math.max(8, Math.round(20 * scale * ratio));
  if (sideLeft < sideMin) fails.push(`left border column frame px=${sideLeft} < ${sideMin}`);
  if (sideRight < sideMin) fails.push(`right border column frame px=${sideRight} < ${sideMin}`);
  if (stray > STRAY_FRAME_MAX) fails.push(`stray frame-colour px OUTSIDE the tile in the band: ${stray} (max ${STRAY_FRAME_MAX}) — possible duplicate paint`);
  return {
    ok: fails.length === 0,
    detail: `band uniqueness: groups=${groups.length} span=${round2(spanPx)}px ` +
      `sideL=${sideLeft} sideR=${sideRight} stray=${stray} ` +
      (fails.length ? `FAILS: ${fails.join("; ")}` : "(one distinctive 79px framed planner tile — no duplicate)"),
  };
}

// ---------------------------------------------------------------------------
// REAL wheel-pan feedback loop: move the tile's painted screen position by
// the requested CSS-px delta (sign-corrected per axis) using REAL wheel
// input only, settling the camera between steps. Never scripts the camera.
// ---------------------------------------------------------------------------
async function panTileBy(page, { dx = 0, dy = 0 }) {
  // ONE real wheel gesture: the requested screen travel clamped to
  // ±PAN_STEP_PX. The CALLER (panTileTopTo/panTileLeftTo) is the feedback
  // loop that re-reads the ACTUAL rect each iteration — this helper NEVER
  // loops internally (no endless same-step repeats on a clamped camera).
  // Wheel semantics (e2e/harness/m2.mjs + ForestCameraInput.onWheel):
  // deltaY > 0 reveals content BELOW (screen y decreases); deltaX > 0
  // reveals content to the RIGHT (screen x decreases).
  const stepPx = (v) => Math.max(-PAN_STEP_PX, Math.min(PAN_STEP_PX, v));
  const wheelDy = dy !== 0 ? stepPx(-dy) : 0; // screen dy -> wheel sign flip
  const wheelDx = dx !== 0 ? stepPx(-dx) : 0;
  if (wheelDy === 0 && wheelDx === 0) return { ok: true };
  await wheelAt(page, wheelDx, wheelDy, { ctrl: false });
  await settleCamera(page, { timeoutMs: PAN_SETTLE_MS }).catch(() => null);
  await sleep(120);
  return { ok: true };
}

/** Pan so the tile top lands at screen `topTarget` (CSS px), bounded. The
 *  feedback loop lives HERE: each iteration re-reads the ACTUAL rect; a
 *  camera clamp (no movement between iterations) stops honestly. */
async function panTileTopTo(page, topTarget) {
  let prevTop = null;
  for (let iter = 0; iter < PAN_MAX_ITER; iter += 1) {
    const p = await readPlanner(page);
    if (!p.rect) return { ok: true, out: true, iter };
    const delta = topTarget - p.rect.y;
    // 0.5 CSS px landing precision (the +1 / -1 / -77 / -83 targets must
    // never be accepted for each other).
    if (Math.abs(delta) <= 0.5) return { ok: true, iter, landed: true };
    if (prevTop !== null && Math.abs(p.rect.y - prevTop) < 0.5) {
      return { ok: true, clamped: true, iter, top: round2(p.rect.y) };
    }
    prevTop = p.rect.y;
    const r = await panTileBy(page, { dy: delta });
    if (!r.ok) return { ok: false, why: r.why, iter };
  }
  return { ok: false, why: "top-target iteration cap" };
}

/** Pan so the tile left lands at screen `xTarget` (CSS px), bounded. Same
 *  caller-side feedback discipline as panTileTopTo. */
async function panTileLeftTo(page, xTarget) {
  let prevLeft = null;
  for (let iter = 0; iter < PAN_MAX_ITER; iter += 1) {
    const p = await readPlanner(page);
    if (!p.rect) return { ok: true, out: true, iter };
    const delta = xTarget - p.rect.x;
    if (Math.abs(delta) <= 1.5) return { ok: true, iter, landed: true };
    if (prevLeft !== null && Math.abs(p.rect.x - prevLeft) < 0.5) {
      return { ok: true, clamped: true, iter, left: round2(p.rect.x) };
    }
    prevLeft = p.rect.x;
    const r = await panTileBy(page, { dx: delta });
    if (!r.ok) return { ok: false, why: r.why, iter };
  }
  return { ok: false, why: "left-target iteration cap" };
}

// ---------------------------------------------------------------------------
// The REAL isolated demo picker (folds.mjs discipline): NO cookie is ever
// added (the demo has no cookie path; this case performs NO shared login).
// The sentinel + mount-counter fresh-window barrier proves the REAL
// dispose+reload; then the REAL graph surface is awaited. Returns the
// Playwright Page DIRECTLY (not an object), fresh context EVERY call.
// ---------------------------------------------------------------------------
function makeOpenHelper({ server, browser, contexts, collector, rootIdOf }) {
  const opened = [];
  async function open({ mobile = false, reduced = false, actor = "ana" } = {}) {
    if (!["ana", "ben", "rae"].includes(actor)) throw err(`demo actor outside the allowlist: ${clip(actor, 20)}`);
    const context = await browser.newContext({
      viewport: mobile ? MOBILE_VIEWPORT : DESKTOP_VIEWPORT,
      deviceScaleFactor: 1,
      hasTouch: mobile === true,
      reducedMotion: reduced ? "reduce" : "no-preference",
    });
    contexts.push(context);
    const page = await context.newPage();
    await page.addInitScript(wsProbeInitScript());
    attachDiagnostics(page, collector); // health covers EVERY opened page
    const timeoutMs = 20000;
    await page.goto(`${server.origin}/dark-forest/demo`, { waitUntil: "domcontentloaded", timeout: timeoutMs });
    await page.waitForSelector('[data-testid="demo-account"]', { timeout: timeoutMs });
    await page.evaluate(() => {
      if (window.__dfDemoSentinel === undefined) window.__dfDemoSentinel = "pre-choose";
    });
    try {
      await page.selectOption('[data-testid="demo-account"]', actor);
    } catch { /* the synchronous handler may reload under the select: the barrier decides */ }
    await waitUntil(async () => {
      try {
        return await page.evaluate(() =>
          window.__dfDemoSentinel === undefined && window.__dfMountCount === 1);
      } catch {
        return false; // execution context destroyed mid-navigation: retry
      }
    }, "demo fresh-window navigation barrier (sentinel gone, mount counter 1)", { timeoutMs: 30000 });
    await page.waitForSelector('[data-region="progressive"]', { timeout: timeoutMs });
    const connected = await boundedWait(async () =>
      (await readCamera(page))?.connected === "connected", "demo app WS connected", { timeoutMs });
    if (!connected.ok) throw err(`demo picker: app never connected (${connected.error})`);
    const rootId = rootIdOf();
    if (rootId) {
      const strict = actor === "ana";
      const graph = await boundedWait(async () => {
        const hits = await readHits(page);
        return hits.some((h) => h && h.id === rootId);
      }, `graph ready: root ${clip(rootId, 40)} card published`, { timeoutMs: strict ? 25000 : 10000 });
      if (!graph.ok) {
        if (strict) throw err(`graph never became ready (${graph.error})`);
        // A reader WITHOUT permission on the root (e.g. 'rae') is NOT forced
        // onto the same root: require the REAL actor Live (connected proven
        // above + the fresh-window barrier) and ACTUAL hits published.
        const anyHits = await boundedWait(async () => {
          const hits = await readHits(page);
          return hits.length > 0;
        }, `reader '${actor}' live graph: actual hits published`, { timeoutMs: 12000 });
        if (!anyHits.ok) throw err(`reader '${actor}' never published actual hits (${anyHits.error})`);
      }
    }
    opened.push(page);
    return page;
  }
  return { open, opened };
}

/** Diagnostics collector per page (health id): pageerror + console errors.
 *  Text is CLIPPED and token-redacted at record time. */
function attachDiagnostics(page, collector) {
  page.on("pageerror", (e) => { collector.pageErrors.push(clip(e?.message ?? e, 200)); });
  page.on("console", (msg) => {
    if (msg.type() === "error") collector.consoleErrors.push(clip(msg.text(), 200));
  });
}

/** Canvas screenshot buffer + decoded image (ratio-corrected). */
async function canvasImage(page, cssWidth) {
  const buf = await page.locator("canvas.progressive-canvas")
    .or(page.locator("[data-region='progressive'] canvas").first())
    .first().screenshot();
  return imgFrom(buf, cssWidth);
}

// =======================================================================
// SCENE phase (m7-tree-scene): the baseline painted tree/New tile.
// =======================================================================
async function phaseScene(page, { nodeIds, note, shot, measurements }) {
  const planner = await readPlanner(page);
  const box = await readCanvasBox(page);
  const cam = await readCamera(page);
  const hits = await readHits(page);
  const dom = await plannerDomFact(page);
  if (!planner.rect || !box || !cam) {
    note("m7-tree-scene", false,
      `baseline unreadable: planner(type=${planner.type} raw='${clip(planner.raw ?? "", 40)}' rect=${planner.rect ? "yes" : "null"}) ` +
      `box=${!!box} camera=${!!cam} — fail-closed`);
    return;
  }
  const r = planner.rect;
  const scale = cam.scale || 1;
  const fails = [];
  // (a) diagnostic contract: JSON string, 4 finite numbers, NOT in __dfHits.
  note("m7-tree-scene", planner.type === "string" && planner.rect !== null,
    `__dfPlanner raw='${clip(planner.raw, 60)}' (type=${planner.type}) parsed rect=[${r.x},${r.y},${r.w},${r.h}] ` +
    `(contract: JSON *string* — 'null' or [x,y,w,h] of finite numbers)`);
  const foreignHits = hits.filter((h) => h && h.id && !nodeIds.has(h.id)).map((h) => h.id);
  note("m7-tree-scene", foreignHits.length === 0,
    `__dfHits ${hits.length} entries; non-fixture ids (planner must NOT ride hits): ${foreignHits.slice(0, 5).join(",") || "none"}`);
  // (b) size + camera-derived expected screen coords (world 20,31; tol <=2).
  const expX = (WORLD_X + (cam.cameraX ?? 0)) * scale;
  const expY = (WORLD_Y + (cam.cameraY ?? 0)) * scale;
  const dX = Math.abs(r.x - expX), dY = Math.abs(r.y - expY);
  const dW = Math.abs(r.w - TILE_W * scale), dH = Math.abs(r.h - TILE_H * scale);
  if (dW > SIZE_TOL_PX || dH > SIZE_TOL_PX) fails.push(`size ${r.w}x${r.h} vs expected ${round2(TILE_W * scale)}x${round2(TILE_H * scale)}`);
  if (dX > POS_TOL_PX || dY > POS_TOL_PX) {
    fails.push(`position (${round2(r.x)},${round2(r.y)}) vs camera-expected (${round2(expX)},${round2(expY)}) at scale ${round2(scale)} (cam=${cam.cameraX},${cam.cameraY})`);
  }
  note("m7-tree-scene", fails.length === 0,
    fails.length ? fails.join("; ")
      : `rect=[${round2(r.x)},${round2(r.y)},${round2(r.w)},${round2(r.h)}] ~ camera-expected ` +
        `[${round2(expX)},${round2(expY)},${round2(TILE_W * scale)},${round2(TILE_H * scale)}] ` +
        `(world ${WORLD_X},${WORLD_Y}; d=${round2(dX)},${round2(dY)}; tol ${POS_TOL_PX}/${SIZE_TOL_PX})`);
  // (c) ACTUAL pixels from the SCREENSHOT (decoded, never DOM-only).
  let img = null;
  try { img = await canvasImage(page, box.width); } catch (e) { note("m7-tree-scene", false, `canvas screenshot failed: ${clip(e?.message ?? e, 120)}`); }
  if (img) {
    const clipRect = { x: Math.max(0, r.x), y: Math.max(0, r.y), w: 0, h: 0 };
    clipRect.w = Math.min(box.width, r.x + r.w) - clipRect.x;
    clipRect.h = Math.min(box.height, r.y + r.h) - clipRect.y;
    const frameCount = countColor(img, clipRect, FRAME);
    const fillCount = countColor(img, clipRect, FILL);
    const glyphInk = countInk(img, { x: r.x, y: r.y, w: 84 * scale, h: r.h }, [TILE_BG, FRAME, FILL]);
    const plusInk = countInk(img, { x: r.x + 84 * scale, y: r.y, w: (r.w - 84) * scale, h: r.h }, [FILL, FRAME]);
    note("m7-tree-scene", frameCount >= 200 && fillCount >= 200,
      `frame #62ad85 px=${frameCount} (>=200), fill #183629 px=${fillCount} (>=200) inside rect`);
    note("m7-tree-scene", glyphInk >= INK_MIN_GLYPH && plusInk >= INK_MIN_PLUS,
      `left tile (🌲+New) ink=${glyphInk} (>=${INK_MIN_GLYPH}); right plus ink=${plusInk} (>=${INK_MIN_PLUS})`);
    // NO duplicate (#183629 is EVERY card's fill — a fill scan proves
    // nothing): the real proof is band uniqueness + the DOM clipping check.
    const band = bandTileFact(img, r, scale);
    note("m7-tree-scene", band.ok, band.detail);
    // (d) DOM duplicate: keyboard-only button clipped, never visible.
    const btn = dom.find((d) => d.tag === "button");
    note("m7-tree-scene", !!btn && (btn.clipped || (!btn.visible && (btn.hidden || btn.w <= 1 || btn.h <= 1 || btn.display === "none"))),
      `button[data-action=open-planner]: ${btn ? JSON.stringify(btn) : "ABSENT"} (keyboard-only; must be clipped/hidden)`);
    const visibleDup = dom.filter((d) => d.visible);
    note("m7-tree-scene", visibleDup.length === 0,
      `visible DOM planner duplicates: ${visibleDup.length} (${JSON.stringify(visibleDup.slice(0, 2))})`);
  }
  const shotName = await shot(page, "scene-baseline");
  note("m7-tree-scene", true, `baseline shot=${shotName} cam=(${cam.cameraX},${cam.cameraY}) scale=${round2(scale)} motion='${cam.motion}'`);
  if (measurements) {
    measurements.scene = {
      rect: { x: round2(r.x), y: round2(r.y), w: round2(r.w), h: round2(r.h) },
      cameraExpected: { x: round2(expX), y: round2(expY), w: round2(TILE_W * scale), h: round2(TILE_H * scale) },
      cam: { x: cam.cameraX, y: cam.cameraY, scale: round2(scale), motion: cam.motion },
      canvasBox: box, shot: shotName,
    };
  }
}

// =======================================================================
// CLIP phase (m7-tree-clip): the REQUIRED real-wheel top sequence
// +1 -> -1 (Mac cliff) -> -77 (last 2px slice) -> -83 (fully out), the
// left-edge partial (-100) -> out, and RIGHT/BOTTOM via REAL 800% zoom +
// pan-to-origin overflow — every step camera-transform-checked, pixel-
// verified, screenshot-mandatory, restored via the REAL Reset control.
// =======================================================================
async function phaseClip(page, { note, shot, measurements }) {
  const clipFacts = { baseline: null, steps: [], left: null, zoom: null, resets: [] };
  let box = await readCanvasBox(page);
  if (!box) { note("m7-tree-clip", false, "canvas box unreadable — cliff phase not run (fail-closed)"); return; }

  // A missed screenshot is NEVER a pass: every step demands its own shot.
  const reqShot = async (label) => {
    const name = await shot(page, label);
    const missed = String(name).startsWith("unavailable");
    note("m7-tree-clip", !missed, `${label}: screenshot ${missed ? "MISSED — step cannot pass" : "captured"} (${clip(name, 80)})`);
    return !missed;
  };

  // ONE clipped-top step: land the tile top at `targetTop` with REAL wheel
  // input, then verify (a) the camera-transform relation (NO phantom null —
  // 'null' only when the camera rect is fully outside), (b) surviving
  // frame/fill pixels in the visible strip, (c) the toolbar open-plant gate
  // (hidden while ANY slice is visible; visible ONLY when fully gone), and
  // (d) its own screenshot.
  const topStep = async (label, targetTop, { slice }) => {
    const pan = await panTileTopTo(page, targetTop);
    const p = await readPlanner(page);
    const cam = await cameraRect(page);
    const rect = p.rect;
    const fails = [];
    if (!pan.ok) fails.push(`pan to top=${targetTop} failed: ${clip(pan.why)}`);
    // 0.5 CSS px landing precision — +1 must never be accepted for -1 (or
    // any other target) and vice versa.
    if (rect && Math.abs(rect.y - targetTop) > 0.5) {
      fails.push(`landed top=${round2(rect.y)} missed target ${targetTop} by more than 0.5 CSS px`);
    }
    if (rect) {
      if (Math.abs(rect.y - cam.y) > POS_TOL_PX || Math.abs(rect.x - cam.x) > POS_TOL_PX) {
        fails.push(`published [${round2(rect.x)},${round2(rect.y)}] != camera-transform [${round2(cam.x)},${round2(cam.y)}] (cam=(${cam.cam?.cameraX ?? "?"},${cam.cam?.cameraY ?? "?"}) scale=${round2(cam.scale)})`);
      }
      const visibleH = Math.min(box.height, rect.y + rect.h) - Math.max(0, rect.y);
      if (visibleH <= 0) fails.push("published rect has no visible rows");
    } else {
      if (p.raw !== "null") fails.push(`rect null but raw='${clip(p.raw, 30)}' (contract: 'null' string)`);
      // EVEN WHEN null, the landing is proven by the CAMERA TRANSFORM: the
      // expected rect top must sit at the target within 0.5 CSS px (the
      // null-rect landing proof — no cross-target acceptance).
      if (Math.abs(cam.y - targetTop) > 0.5) {
        fails.push(`camera-transform top=${round2(cam.y)} missed target ${targetTop} by more than 0.5 CSS px (null-rect landing proof)`);
      }
      const camOut = cam.y >= box.height || cam.y + cam.h <= 0 || cam.x >= box.width || cam.x + cam.w <= 0;
      if (!camOut) {
        fails.push(`PHANTOM null: camera-transform rect [${round2(cam.x)},${round2(cam.y)},${round2(cam.w)},${round2(cam.h)}] still intersects but __dfPlanner is null`);
      }
    }
    // surviving pixels: EVERY visible (non-outside) step must carry
    // POSITIVE REAL frame ink; the counts are RECORDED in clipFacts.steps,
    // not just failures. Slice steps (the last 2px) gate EACH surviving row
    // individually (>50% of its width in actual frame colour); full steps
    // (+1, -1) keep the separate frame-border AND body-interior-fill gates.
    let img = null;
    let framePx = 0, fillPx = 0, bodyFill = null, sliceRows = null;
    try { img = await canvasImage(page, box.width); } catch (e) { fails.push(`canvas screenshot failed: ${clip(e?.message ?? e, 100)}`); }
    if (img && rect && rect.y + rect.h > 0 && rect.y < box.height) {
      const visTop = Math.max(0, rect.y);
      const visH = Math.min(box.height, rect.y + rect.h) - visTop;
      const stripH = Math.min(visH, 3);
      const stripX = Math.max(0, rect.x);
      framePx = countColor(img, { x: stripX, y: visTop, w: rect.w, h: stripH }, FRAME);
      const fillX = Math.max(stripX, rect.x + 84 * cam.scale);
      fillPx = countColor(img, { x: fillX, y: visTop, w: Math.max(0, rect.x + rect.w - fillX), h: stripH }, FILL);
      if (framePx <= 0) {
        fails.push(`no positive REAL frame pixels in the visible rows (frame=${framePx}) — a visible step must paint its border`);
      }
      if (slice) {
        // The -77 surviving rows are the tile's BOTTOM 3px FRAME border rows
        // (canvas rows 0-1 are tile rows 77-78 of the 79px tile): ZERO fill
        // there is CORRECT (R1 raw count: 292/286 frame px, zero fill) —
        // fillPx is RECORDED but never gated here. Instead EACH surviving
        // row must carry >50% of its DEVICE pixels in actual frame colour
        // (imgFrom sets img.ratio = img.width / cssWidth — the device scale).
        const dpr = img.ratio;
        if (!(Number.isFinite(dpr) && dpr > 0)) {
          fails.push(`slice row gate fail-closed: img.ratio='${img.ratio}' is not a finite positive DPR`);
        } else {
          const visRows = Math.round(visH);
          if (visRows !== 2) {
            fails.push(`slice step expected EXACTLY 2 surviving rows, got ${visRows} (visH=${round2(visH)})`);
          }
          sliceRows = [];
          for (let ry = 0; ry < visRows; ry += 1) {
            const rowY = visTop + ry;
            const rowFrame = countColor(img, { x: Math.max(0, rect.x), y: rowY, w: rect.w, h: 1 }, FRAME);
            // countColor reads EVERY device row that this single CSS px row
            // represents (Y0..Y1 via ratio rounding), so the threshold scales
            // by that actual device-row count.
            const devRows = Math.max(1, Math.round((rowY + 1) * dpr) - Math.round(rowY * dpr));
            const rowDevW = Math.max(1, Math.round(rect.w * dpr)) * devRows;
            sliceRows.push(rowFrame);
            if (!(rowFrame > 0.5 * rowDevW)) {
              fails.push(`surviving row ${rowY}: frame=${rowFrame} <= 50% of device pixels (${rowDevW} at dpr=${round2(dpr)}, devRows=${devRows}) — the border row must stay painted`);
            }
          }
        }
      } else {
        // FULL frame gate kept: the first visible rows must carry the frame
        // border (>= 20 px). At top=+1/-1 those first rows are mostly/fully
        // border (fill=0 there is CORRECT), so the BODY fill is measured
        // SEPARATELY in the interior rows ~5-10 BELOW the border (when
        // visible) — never in the first 3px.
        if (framePx < 20) fails.push(`top-edge frame border weak (frame=${framePx} < 20 in the first visible rows)`);
        const bodyY = visTop + Math.round(4 * cam.scale); // below the 3px border
        const bodyH = Math.min(Math.round(10 * cam.scale), visTop + visH - bodyY);
        if (bodyH >= 2) {
          const bodyFillX = Math.max(stripX, rect.x + 84 * cam.scale);
          bodyFill = countColor(img, { x: bodyFillX, y: bodyY, w: Math.max(0, rect.x + rect.w - bodyFillX), h: bodyH }, FILL);
          if (bodyFill < 20) {
            fails.push(`interior body fill weak (fill=${bodyFill} < 20 in rows ${round2(bodyY)}..${round2(bodyY + bodyH)} below the border)`);
          }
        }
      }
    }
    // toolbar gate
    const opener = await plantOpenerVisible(page);
    const fullyOut = !rect;
    if (fullyOut ? opener !== true : opener !== false) {
      fails.push(`toolbar open-plant visible=${opener} but tile ${fullyOut ? "FULLY gone (must be visible)" : "still has visible rows (must be hidden)"}`);
    }
    const shotOk = await reqShot(label);
    const ok = fails.length === 0 && shotOk;
    note("m7-tree-clip", ok,
      `${label} target=${targetTop}: ${ok ? "verified" : fails.join("; ")} ` +
      `raw='${clip(p.raw, 40)}' top=${rect ? round2(rect.y) : "null"} camY=${cam.cam?.cameraY ?? "?"} scale=${round2(cam.scale)} opener=${opener}`);
    // counts RECORDED per step (not just failures)
    clipFacts.steps.push({ label, targetTop, ok, top: rect ? round2(rect.y) : null,
      raw: p.raw === "null" ? "null" : clip(p.raw, 40), opener,
      framePx, fillPx, bodyFill, sliceRows });
    return { p, rect, ok };
  };

  // --- Baseline: fully inside.
  const base = await readPlanner(page);
  if (!base.rect) { note("m7-tree-clip", false, `baseline __dfPlanner '${clip(base.raw ?? "", 20)}' — tile not intersecting at rest (fail-closed)`); return; }
  clipFacts.baseline = { rect: { x: round2(base.rect.x), y: round2(base.rect.y), w: round2(base.rect.w), h: round2(base.rect.h) } };

  // REQUIRED real-wheel top sequence: +1 (one px INSIDE) -> -1 (the MAC
  // CLIFF: one px past) -> -77 (the LAST 2px slice) -> -83 (FULLY out).
  // Camera Y + surviving frame/pixels verified at each; screenshot at each
  // (a missed screenshot never passes).
  await topStep("clip-top-plus1", TOP_PLUS1, { slice: false });
  // -1: 78px remain — the FULL gate (frame border + BODY interior fill)
  // applies here, not just the surviving-strip gate.
  await topStep("clip-top-minus1", TOP_MINUS1, { slice: false });
  const sliceStep = await topStep("clip-top-minus77", TOP_MINUS77, { slice: true });

  // Top partial -> OPEN at the visible strip: a REAL click on the surviving
  // 2px slice must open the plant dock (the WebGL tile IS the action; the
  // product routes it via scene.hitTestPlanner — VISIBLE-PIXEL intersection
  // — in progressivePicking, confirmed in ProgressiveScene.scala / ForestApp
  // .scala). FRESH geometry IMMEDIATELY before the click: locator(canvas)
  // .screenshot() AUTOSCROLLS the canvas within the page (page top 234 ->
  // 194 observed at the gate; the STALE 235 vs actual 195 was the R1 root
  // cause — the app itself uses the LIVE canvas rect at click time). The
  // camera must be SETTLED first (Mac: the dock opened only AFTER
  // settling), then the canvas box AND the freshly published rect are
  // re-read, the TRULY CLIPPED surviving slice is asserted (top <= -1 with
  // rows still below), the prior dock state is checked closed, and
  // elementFromPoint is verified to hit the canvas at the click point —
  // only then the true mouse click.
  // settleCamera MUST actually SUCCEED before the real click — it throws on
  // non-convergence; that failure aborts the click fail-closed (never a
  // silently swallowed settle).
  let settleErr = "";
  try {
    await settleCamera(page, { timeoutMs: PAN_SETTLE_MS });
  } catch (e) {
    settleErr = clip(e?.message ?? e, 120);
  }
  const freshBox = await readCanvasBox(page);
  const freshP = await readPlanner(page);
  const vpSize = page.viewportSize();
  const stripBottom = freshP.rect ? freshP.rect.y + freshP.rect.h : null;
  const localY = 1; // INTERIOR row of the surviving slice (0 <= y < bottom)
  if (settleErr) {
    note("m7-tree-clip", false,
      `strip click ABORTED fail-closed: settleCamera did not converge before the real click (${settleErr}); ` +
      `fresh rect top=${freshP.rect ? round2(freshP.rect.y) : "null"} bottom=${stripBottom !== null ? round2(stripBottom) : "null"}`);
  } else if (freshBox && freshP.rect && freshP.rect.y <= -1
      && stripBottom !== null && Math.abs(stripBottom - 2) <= 0.5 && localY < stripBottom) {
    box = freshBox; // no stale geometry for the later phases either
    const rect = freshP.rect;
    // prior dock state MUST be closed before the strip activation
    const priorDock = await plantDockOpen(page);
    note("m7-tree-clip", !priorDock.open,
      `prior dock state before strip activation: closed=${!priorDock.open} ` +
      `(form=${priorDock.formVisible} children=${priorDock.childControls} strip=${priorDock.stripVisible} pressed=${priorDock.pressed})`);
    const localX = Math.max(1, Math.min(freshBox.width - 1, rect.x + rect.w / 2));
    const pageX = freshBox.left + localX;
    const pageY = freshBox.top + localY;
    const hitsCanvas = await page.evaluate(([x, y]) => {
      const el = document.elementFromPoint(x, y);
      return !!el && (el.tagName.toLowerCase() === "canvas" || !!el.closest("canvas"));
    }, [pageX, pageY]);
    if (!hitsCanvas) {
      note("m7-tree-clip", false,
        `strip click ABORTED fail-closed: elementFromPoint(${round2(pageX)},${round2(pageY)}) does NOT hit the canvas ` +
        `(fresh box=(${round2(freshBox.left)},${round2(freshBox.top)},${round2(freshBox.width)}x${round2(freshBox.height)}) ` +
        `fresh rect=[${round2(rect.x)},${round2(rect.y)},${round2(rect.w)},${round2(rect.h)}] viewport=${vpSize ? `${vpSize.width}x${vpSize.height}` : "?"})`);
    } else {
      await page.mouse.click(pageX, pageY);
      await sleep(600);
      const dock = await plantDockOpen(page);
      note("m7-tree-clip", dock.open,
        `REAL click on the visible 2px strip (page x=${round2(pageX)}, y=${round2(pageY)}; fresh canvas-local x=${round2(localX)}, y=${localY} INTERIOR; ` +
        `fresh top=${round2(rect.y)} bottom=${round2(stripBottom)}px (=2 +- 0.5 required); viewport=${vpSize ? `${vpSize.width}x${vpSize.height}` : "?"}) ` +
        `-> plant dock open=${dock.open} (form=${dock.formVisible} children=${dock.childControls} strip=${dock.stripVisible} pressed=${dock.pressed}) ` +
        `— the tile is the action even clipped`);
    }
  } else {
    note("m7-tree-clip", false,
      `strip-click step skipped: fresh geometry is NOT a 2px interior slice — ` +
      `fresh box=${freshBox ? `${round2(freshBox.left)},${round2(freshBox.top)} ${round2(freshBox.width)}x${round2(freshBox.height)}` : "null"} ` +
      `fresh rect top=${freshP.rect ? round2(freshP.rect.y) : "null"} bottom=${stripBottom !== null ? round2(stripBottom) : "null"}; ` +
      `required top <= -1, bottom = 2 +- 0.5, interior localY=${localY} < bottom (fail-closed, never a vacuous pass)`);
  }

  // -83: FULLY gone (bottom = -4). NO phantom null: the camera transform
  // must place the expected rect fully above the canvas.
  const outStep = await topStep("clip-top-minus83", TOP_MINUS83, { slice: false });

  // Toolbar fallback sequence: the strip click TOGGLED the dock ON. Once
  // the tile is FULLY gone, a REAL toolbar click must CLOSE it (toggle);
  // require closed, then open again with the real fallback, then close
  // again — the dock must NEVER be left open altering the canvas for the
  // later phases.
  if (outStep.p.raw === "null") {
    const clickOpener = async () => {
      // the REAL click must land — a swallowed locator error is a FAIL fact,
      // never a silent skip.
      const clicked = await page.locator('button[data-action="open-plant"]').click({ timeout: 5000 })
        .then(() => true).catch(() => false);
      await sleep(600);
      const dock = await plantDockOpen(page);
      return { clicked, ...dock };
    };
    const dockClosed = await clickOpener();
    note("m7-tree-clip", dockClosed.clicked && !dockClosed.open,
      `toolbar click while the strip-toggled dock is open -> clicked=${dockClosed.clicked} dock CLOSED=${!dockClosed.open} ` +
      `(pressed=${dockClosed.pressed} strip=${dockClosed.stripVisible} form=${dockClosed.formVisible}) — the toggle must close`);
    // FULLY-OUTSIDE NON-ACTIVATION: with the tile WHOLLY gone (scene
    // publishes None; hitTestPlanner is false), a REAL canvas click where
    // the tile used to be must NOT activate the dock — it must stay closed.
    {
      const nb = await readCanvasBox(page);
      const np = await readPlanner(page);
      if (nb && np.raw === "null") {
        const nx = nb.left + Math.max(1, Math.min(nb.width - 1, WORLD_X + TILE_W / 2));
        const ny = nb.top + 1;
        const hitN = await page.evaluate(([x, y]) => {
          const el = document.elementFromPoint(x, y);
          return !!el && (el.tagName.toLowerCase() === "canvas" || !!el.closest("canvas"));
        }, [nx, ny]);
        if (hitN === true) {
          await page.mouse.click(nx, ny);
          await sleep(600);
        }
        const dockAfter = await plantDockOpen(page);
        note("m7-tree-clip", hitN === true && !dockAfter.open,
          `fully-outside non-activation: REAL canvas click at page (${round2(nx)},${round2(ny)}) ` +
          `(canvas hit=${hitN === true}) with the tile wholly gone -> dock open=${dockAfter.open} (must stay CLOSED); ` +
          `raw='${clip(np.raw, 20)}'`);
      } else {
        note("m7-tree-clip", false,
          `fully-outside non-activation not run: box=${!!nb} raw='${clip(np.raw, 20)}' (expected 'null' — fail-closed)`);
      }
    }
    const dockReopen = await clickOpener();
    note("m7-tree-clip", dockReopen.clicked && dockReopen.open,
      `toolbar fallback REOPEN (tile fully gone) -> clicked=${dockReopen.clicked} dock open=${dockReopen.open} ` +
      `(pressed=${dockReopen.pressed} strip=${dockReopen.stripVisible} form=${dockReopen.formVisible})`);
    const dockFinal = await clickOpener();
    note("m7-tree-clip", dockFinal.clicked && !dockFinal.open,
      `toolbar FINAL close -> clicked=${dockFinal.clicked} dock closed=${!dockFinal.open}; the open dock is never left altering the canvas`);
    // refresh the canvas box: dock toggles may have resized the canvas
    const boxNow = await readCanvasBox(page);
    if (boxNow) box = boxNow;
  } else {
    note("m7-tree-clip", false, "toolbar fallback not run: tile not fully out at top=-83 (fail-closed)");
  }

  // Restore via the REAL Reset control (button.zoom-reset -> identity
  // camera). panTileTopTo returns immediately once the rect is null and
  // CANNOT restore from a wholly-out state.
  const resetTop = await resetView(page);
  const afterTopReset = await readPlanner(page);
  const camTopReset = await readCamera(page);
  note("m7-tree-clip", resetTop.ok && afterTopReset.rect !== null
    && Math.abs(afterTopReset.rect.y - WORLD_Y) <= POS_TOL_PX
    && Math.abs((camTopReset?.scale ?? 0) - 1) <= 0.05,
    `Reset restore (top-out): clicked=${resetTop.ok}${resetTop.why ? ` (${clip(resetTop.why, 60)})` : ""} ` +
    `top=${afterTopReset.rect ? round2(afterTopReset.rect.y) : "null"} (expected ${WORLD_Y} +- ${POS_TOL_PX}) scale=${round2(camTopReset?.scale ?? null)}`);
  await reqShot("clip-after-top-reset");
  clipFacts.resets.push({ phase: "top", ok: resetTop.ok });

  // LEFT edge: partial -100 (200px of 300 visible) via REAL wheel, then
  // fully out, then REAL Reset.
  const leftPan = await panTileLeftTo(page, LEFT_PARTIAL);
  const leftP = await readPlanner(page);
  const leftCam = await cameraRect(page);
  const leftRect = leftP.rect;
  const leftFails = [];
  if (!leftPan.ok) leftFails.push(`pan to x=${LEFT_PARTIAL} failed: ${clip(leftPan.why)}`);
  if (!leftRect) {
    leftFails.push(`__dfPlanner null at left partial x=${LEFT_PARTIAL} — 200px must still be visible (fail-closed)`);
  } else {
    if (Math.abs(leftRect.x - leftCam.x) > POS_TOL_PX) {
      leftFails.push(`published x=${round2(leftRect.x)} != camera-transform ${round2(leftCam.x)} (cam x=${leftCam.cam?.cameraX ?? "?"} scale=${round2(leftCam.scale)})`);
    }
    const visibleW = Math.min(box.width, leftRect.x + leftRect.w) - Math.max(0, leftRect.x);
    if (visibleW <= 0) leftFails.push("published rect has no visible columns");
    let img = null;
    try { img = await canvasImage(page, box.width); } catch (e) { leftFails.push(`screenshot failed: ${clip(e?.message ?? e, 100)}`); }
    if (img && leftRect) {
      const visX = Math.max(0, leftRect.x);
      const visRight = Math.min(box.width, leftRect.x + leftRect.w);
      const framePx = countColor(img, { x: visX, y: Math.max(0, leftRect.y), w: visRight - visX, h: leftRect.h }, FRAME);
      const fillX = visX + 84 * leftCam.scale;
      const fillPx = countColor(img, { x: fillX, y: Math.max(0, leftRect.y), w: Math.max(0, visRight - fillX), h: leftRect.h }, FILL);
      if (framePx < 20 || fillPx < 20) leftFails.push(`left-partial pixels weak (frame=${framePx} fill=${fillPx})`);
    }
  }
  const leftOpener = await plantOpenerVisible(page);
  if (leftOpener !== false) leftFails.push(`toolbar open-plant visible=${leftOpener} while the left edge still shows a slice (must be hidden)`);
  const leftShotOk = await reqShot("clip-left-partial");
  note("m7-tree-clip", leftFails.length === 0 && leftShotOk,
    `left partial x=${LEFT_PARTIAL}: ${leftFails.length === 0 ? "verified" : leftFails.join("; ")} raw='${clip(leftP.raw, 40)}' x=${leftRect ? round2(leftRect.x) : "null"}`);
  clipFacts.left = { partialX: leftRect ? round2(leftRect.x) : null, partialOk: leftFails.length === 0 && leftShotOk };

  // left fully out, then REAL Reset (no phantom null)
  const leftOutPan = await panTileLeftTo(page, -(TILE_W + 4));
  const leftOut = await readPlanner(page);
  const leftOutCam = await cameraRect(page);
  const leftOutFails = [];
  if (!leftOutPan.ok) leftOutFails.push(`pan fully-out-left failed: ${clip(leftOutPan.why)}`);
  if (leftOut.raw !== "null") leftOutFails.push(`raw='${clip(leftOut.raw, 30)}' expected 'null' when fully out left`);
  else {
    const camOut = leftOutCam.x >= box.width || leftOutCam.x + leftOutCam.w <= 0
      || leftOutCam.y >= box.height || leftOutCam.y + leftOutCam.h <= 0;
    if (!camOut) leftOutFails.push(`PHANTOM null: camera rect [${round2(leftOutCam.x)},${round2(leftOutCam.y)}] still intersects`);
  }
  if ((await plantOpenerVisible(page)) !== true) leftOutFails.push("toolbar open-plant not visible when fully out left");
  const leftOutShotOk = await reqShot("clip-left-out");
  note("m7-tree-clip", leftOutFails.length === 0 && leftOutShotOk,
    `left fully-out: ${leftOutFails.length === 0 ? "verified" : leftOutFails.join("; ")} raw='${clip(leftOut.raw, 40)}'`);
  const resetLeft = await resetView(page);
  const afterLeftReset = await readPlanner(page);
  note("m7-tree-clip", resetLeft.ok && afterLeftReset.rect !== null
    && Math.abs(afterLeftReset.rect.x - WORLD_X) <= POS_TOL_PX,
    `Reset restore (left-out): clicked=${resetLeft.ok} x=${afterLeftReset.rect ? round2(afterLeftReset.rect.x) : "null"} (expected ${WORLD_X} +- ${POS_TOL_PX})`);
  await reqShot("clip-after-left-reset");
  clipFacts.resets.push({ phase: "left", ok: resetLeft.ok });

  // RIGHT/BOTTOM via REAL high zoom: 800% (slider right end; Camera.MaxScale
  // 8.0 / M7Zoom MaxPct 800) makes the tile 2400x632; panned back to the
  // ORIGIN with REAL wheel feedback it overflows BOTH edges
  // ((31+79)*8=880 > canvas height; 20*8+2400 > width) — forced real
  // right+bottom clipping, compared to the camera transform.
  const zoom = await zoomToMaxScale(page);
  clipFacts.zoom = { ok: zoom.ok, scale: round2(zoom.scale), how: zoom.how };
  if (!zoom.ok) {
    note("m7-tree-clip", false,
      `800% zoom not reached (scale=${round2(zoom.scale)} via ${clip(zoom.how ?? "?")}) — right/bottom edge phase not run (fail-closed, never a vacuous pass)`);
  } else {
    const origin = await panCameraToOrigin(page);
    const p = await readPlanner(page);
    const cam = await cameraRect(page);
    const rect = p.rect;
    const fails = [];
    if (!origin.ok) fails.push(`pan-to-origin failed: ${clip(origin.why)}`);
    if (!rect) {
      fails.push(`__dfPlanner null at 800% origin — camera rect [${round2(cam.x)},${round2(cam.y)},${round2(cam.w)},${round2(cam.h)}] must intersect the canvas`);
    } else {
      if (Math.abs(rect.x - cam.x) > POS_TOL_PX || Math.abs(rect.y - cam.y) > POS_TOL_PX
          || Math.abs(rect.w - cam.w) > SIZE_TOL_PX || Math.abs(rect.h - cam.h) > SIZE_TOL_PX) {
        fails.push(`rect [${round2(rect.x)},${round2(rect.y)},${round2(rect.w)},${round2(rect.h)}] != camera-transform [${round2(cam.x)},${round2(cam.y)},${round2(cam.w)},${round2(cam.h)}]`);
      }
      if (rect.x + rect.w <= box.width) {
        fails.push(`no right-edge overflow: rect right=${round2(rect.x + rect.w)} <= canvas width=${round2(box.width)} at scale ${round2(cam.scale)}`);
      }
      if (rect.y + rect.h <= box.height) {
        fails.push(`no bottom-edge overflow: rect bottom=${round2(rect.y + rect.h)} <= canvas height=${round2(box.height)} at scale ${round2(cam.scale)}`);
      }
      // pixels in the visible corner zone (frame borders + fill)
      let img = null;
      try { img = await canvasImage(page, box.width); } catch (e) { fails.push(`screenshot failed: ${clip(e?.message ?? e, 100)}`); }
      if (img) {
        const vis = { x: Math.max(0, rect.x), y: Math.max(0, rect.y), w: 0, h: 0 };
        vis.w = Math.min(box.width, rect.x + rect.w) - vis.x;
        vis.h = Math.min(box.height, rect.y + rect.h) - vis.y;
        const framePx = countColor(img, vis, FRAME);
        const fillPx = countColor(img, vis, FILL);
        if (framePx < 40 || fillPx < 40) fails.push(`800% visible-zone pixels weak (frame=${framePx} fill=${fillPx})`);
      }
    }
    const zoomShotOk = await reqShot("clip-800-right-bottom");
    note("m7-tree-clip", fails.length === 0 && zoomShotOk,
      `800% right+bottom clipping: ${fails.length === 0 ? "verified" : fails.join("; ")} ` +
      `scale=${round2(cam.scale)} originClamped=${!!origin.clamped} raw='${clip(p.raw, 40)}'`);
    clipFacts.zoom.cam = { x: cam.cam?.cameraX ?? null, y: cam.cam?.cameraY ?? null, scale: round2(cam.scale) };
    clipFacts.zoom.rect = rect ? { x: round2(rect.x), y: round2(rect.y), w: round2(rect.w), h: round2(rect.h) } : null;
    clipFacts.zoom.overflow = rect ? { right: round2(rect.x + rect.w - box.width), bottom: round2(rect.y + rect.h - box.height) } : null;
  }
  // Reset from 800% back to the identity camera.
  const resetZoom = await resetView(page);
  const afterZoomReset = await readPlanner(page);
  const camZoomReset = await readCamera(page);
  note("m7-tree-clip", resetZoom.ok && afterZoomReset.rect !== null
    && Math.abs((camZoomReset?.scale ?? 0) - 1) <= 0.05
    && Math.abs(afterZoomReset.rect.y - WORLD_Y) <= POS_TOL_PX,
    `Reset restore (800%): clicked=${resetZoom.ok} scale=${round2(camZoomReset?.scale ?? null)} ` +
    `top=${afterZoomReset.rect ? round2(afterZoomReset.rect.y) : "null"} (expected ~${WORLD_Y})`);
  await reqShot("clip-after-zoom-reset");
  clipFacts.resets.push({ phase: "zoom", ok: resetZoom.ok });

  if (measurements) measurements.clip = clipFacts;
}

// =======================================================================
// Main entry. Signature is the frozen registration contract (main.mjs
// dispatch — the SAME args as m7-folds):
//   runNewTree({server, pg, browser, contexts, recorder, runDir, stub,
//               producerToken, seed, repoRoot, assetRoot})
// -> { ok, ids }; ALWAYS writes tree-summary.json under runDir.
// NEVER throws for case-level findings (fail-closed via recorded verdicts);
// only registration-contract faults (missing handles) propagate.
// =======================================================================
export async function runNewTree({
  server, pg, browser, contexts, recorder, runDir,
  stub, producerToken, seed, repoRoot, assetRoot,
} = {}) {
  for (const [name, value] of Object.entries({ server, pg, browser, contexts, recorder, runDir })) {
    if (value == null) throw err(`required parameter missing: ${name}`);
  }
  if (typeof runDir !== "string" || !runDir.length) throw err("runDir must be a non-empty path");
  // stub/assetRoot: accepted per the same-config-as-m6-real contract; NO
  // Canvas action happens in this case beyond the registration-owned stub
  // lifecycle. repoRoot: accepted for parity; this module pins NO assets.
  void stub; void assetRoot; void repoRoot;

  const startedAt = Date.now();
  const deadline = startedAt + SOFT_BUDGET_MS;
  const budgetLeft = () => Date.now() < deadline;

  // Per-id observation accumulator: many strong observations per id; the 7
  // LITERAL recorder.record calls below run ONCE at finalize (first verdict
  // wins in report.mjs Recorder).
  const facts = new Map(NEW_TREE_EVIDENCE_IDS.map((id) => [id, { ok: true, details: [] }]));
  const redact = (s) => {
    let out = String(s ?? "");
    if (typeof producerToken === "string" && producerToken.length > 0) {
      out = out.split(producerToken).join("[TOKEN-REDACTED]");
    }
    return out;
  };
  const note = (id, ok, detail) => {
    const entry = facts.get(id);
    entry.ok = entry.ok && !!ok;
    entry.details.push(`${ok ? "OK" : "FAIL"} ${clip(redact(detail), 400)}`);
  };
  const noteAll = (ok, detail) => {
    for (const id of NEW_TREE_EVIDENCE_IDS) note(id, ok, detail);
  };
  const budgetGuard = (id) => {
    if (!budgetLeft()) {
      note(id, false, "soft budget exceeded before this phase — recorded fail, never a skip");
      return false;
    }
    return true;
  };
  const shot = makeShots(runDir);
  const collector = { pageErrors: [], consoleErrors: [] };
  const measurements = {};
  const contextFacts = {
    seed, desktopViewport: DESKTOP_VIEWPORT, mobileViewport: MOBILE_VIEWPORT,
    motion: "normal (no-preference) for scene/clip; per-sibling variants via open()",
    cookie: false, manage: "absent (fail-closed)",
  };

  let fixtureRootId = null;
  const rootIdOf = () => fixtureRootId;
  const { open, opened } = makeOpenHelper({ server, browser, contexts, collector, rootIdOf });
  // Owned-page evidence snapshots taken BEFORE the page closes (health
  // aggregates these + whatever sibling pages are still open).
  const ownedSnapshots = [];
  const snapshotOwned = async (page, label) => {
    try {
      const probe = await readWsProbe(page);
      const body = await page.evaluate(() => document.body?.innerText ?? "");
      ownedSnapshots.push({ label, probe, body });
    } catch { /* page gone mid-snapshot: honest absence */ }
  };

  const finalize = () => {
    // Fail-closed guard BEFORE any recorder call: an id that never gathered
    // a single observation (phase did not run / unreachable fact) is a
    // recorded FAIL — never a vacuous pass, never a skip.
    for (const id of NEW_TREE_EVIDENCE_IDS) {
      const entry = facts.get(id);
      if (entry.details.length === 0) {
        entry.ok = false;
        entry.details.push("FAIL phase did not run — no observations recorded (fail-closed, never a skip)");
      }
    }
    const ids = {};
    let allOk = true;
    // Actionable-first ordering: FAIL details sort FIRST so the clip never
    // hides the actual failure behind verbose passes.
    const orderedDetails = (id) => {
      const ds = facts.get(id).details;
      const fails = ds.filter((d) => d.startsWith("FAIL"));
      const rest = ds.filter((d) => !d.startsWith("FAIL"));
      return [...fails, ...rest].join(" | ").slice(0, 1600);
    };
    // EXACTLY 7 literal recorder.record calls — the frozen ids, IN ORDER.
    recorder.record("m7-tree-scene", facts.get("m7-tree-scene").ok, orderedDetails("m7-tree-scene"));
    recorder.record("m7-tree-clip", facts.get("m7-tree-clip").ok, orderedDetails("m7-tree-clip"));
    recorder.record("m7-tree-zoom", facts.get("m7-tree-zoom").ok, orderedDetails("m7-tree-zoom"));
    recorder.record("m7-tree-motion", facts.get("m7-tree-motion").ok, orderedDetails("m7-tree-motion"));
    recorder.record("m7-tree-reversal", facts.get("m7-tree-reversal").ok, orderedDetails("m7-tree-reversal"));
    recorder.record("m7-tree-access", facts.get("m7-tree-access").ok, orderedDetails("m7-tree-access"));
    recorder.record("m7-tree-health", facts.get("m7-tree-health").ok, orderedDetails("m7-tree-health"));
    for (const id of NEW_TREE_EVIDENCE_IDS) {
      const entry = facts.get(id);
      ids[id] = { ok: entry.ok, details: entry.details };
      allOk = allOk && entry.ok;
    }
    const summary = {
      case: "m7-new-tree",
      ids,
      context: contextFacts,
      measurements,
      durationMs: Date.now() - startedAt,
    };
    // Best-effort artifact (verdicts live in the Recorder; a runDir fault
    // must never abort the case). No private data: tokens redacted at note().
    try {
      fs.writeFileSync(path.join(runDir, "tree-summary.json"),
        JSON.stringify(summary, null, 2) + "\n", { mode: 0o600 });
    } catch { /* summary artifact is best-effort */ }
    return { ok: allOk, ids };
  };

  // Registration-contract check AFTER the accumulator exists: a missing
  // producer token / invalid seed records EVERY id fail-closed and RETURNS
  // normally — never an abort before the remaining ids are recorded.
  if (typeof producerToken !== "string" || producerToken.length === 0
      || !Number.isInteger(seed) || seed < 0) {
    noteAll(false, "registration-contract fault: bounded REAL ingest requires the in-memory " +
      "producer token (m6-real config) and a non-negative integer seed — no phase measured");
    return finalize();
  }

  let fixture = null;
  let nodeIds = new Set();
  try {
    // --- P's REAL fixture (dynamic import: a pending module never gates
    // startup) + contract validation (m6real discipline).
    const fixtureMod = await import("../m6/real-fixture.mjs");
    if (typeof fixtureMod.buildRealFixture !== "function") {
      throw err("e2e/m6/real-fixture.mjs must export buildRealFixture({seed})");
    }
    fixture = fixtureMod.buildRealFixture({ seed });
    for (const key of ["events", "selectedId", "conversationId", "frozenNowSeconds", "nodes", "expected"]) {
      if (fixture[key] === undefined) throw err(`fixture.${key} is missing (P contract)`);
    }
    const events = fixture.events;
    nodeIds = new Set([...new Set(events.map((e) => e.node))]);
    for (const id of [...nodeIds, ...events.map((e) => e.id)]) {
      if (!SAFE_ID_RE.test(id)) throw err(`id outside the restricted charset: '${clip(id, 40)}'`);
    }
    if (!UUID_RE.test(fixture.conversationId)
        || fixture.selectedId !== `canvas:${fixture.conversationId}`
        || !CANONICAL_CONVERSATION_RE.test(fixture.selectedId)) {
      throw err("fixture ids violate the P contract (canvas:<uuid> selectedId)");
    }
    if (!SAFE_ID_RE.test(fixture.selectedId)) throw err("selectedId outside the charset");
    fixtureRootId = fixture.selectedId;
    contextFacts.fixture = {
      events: events.length, nodeIds: nodeIds.size,
      frozenNowSeconds: fixture.frozenNowSeconds,
    };

    // --- Bounded REAL producer ingest (m6real pattern): batches of <= 20,
    // every batch a genuine authenticated POST answered 204 + READ-ONLY PG
    // parity (the fresh demo graph: 63 fixture nodes + the demo's 7 stock
    // rows = the "70 runs" surface, exactly as m7-folds).
    const preProducerRows = Number((await pg.sql(
      `SELECT count(*) FROM ingest_nodes WHERE forest_id = 'main'`)).trim());
    const batches = [];
    for (let i = 0; i < events.length; i += INGEST_BATCH_LIMIT) {
      batches.push(events.slice(i, i + INGEST_BATCH_LIMIT));
    }
    const statuses = [];
    for (const batch of batches) statuses.push(await postIngest(server, producerToken, batch));
    const ingestOk = preProducerRows === 0
      && statuses.length === batches.length
      && statuses.every((s) => s === 204)
      && batches.every((b) => b.length > 0 && b.length <= INGEST_BATCH_LIMIT);
    const uniqueEventIds = [...new Set(events.map((e) => e.id))];
    const evIdList = uniqueEventIds.map((id) => `'${id}'`).join(", ");
    const ingestEventCount = Number((await pg.sql(
      `SELECT count(*) FROM ingest_events WHERE forest_id = 'main' AND event_id IN (${evIdList})`)).trim());
    const producerNodeRows = Number((await pg.sql(
      `SELECT count(*) FROM ingest_nodes WHERE forest_id = 'main'`)).trim());
    const selectedRow = await pg.sqlRow(
      `SELECT conversation_id, kind, status FROM nodes WHERE node_id = '${fixture.selectedId}'`);
    const [selectedConv, selectedKind, selectedStatus] = selectedRow ?? [null, null, null];
    const parityOk = ingestEventCount === uniqueEventIds.length
      && producerNodeRows === nodeIds.size && nodeIds.size === 63
      && selectedConv === fixture.selectedId
      && selectedKind === "Root"
      && selectedStatus === "Settled";
    contextFacts.ingest = {
      preProducerRows, events: events.length, batches: batches.length,
      batchLimit: INGEST_BATCH_LIMIT, allStatuses204: statuses.every((s) => s === 204),
      statuses: statuses.slice(0, 25),
      parity: {
        ingestEvents: `${ingestEventCount}/${uniqueEventIds.length}`,
        producerNodeRows, selectedConv, selectedKind, selectedStatus,
      },
    };
    if (!ingestOk || !parityOk) {
      noteAll(false, `bounded ingest/parity failed: preRows=${preProducerRows} statuses=${JSON.stringify(statuses.slice(0, 25))} ` +
        `ingest_events=${ingestEventCount}/${uniqueEventIds.length} ingest_nodes=${producerNodeRows}/${nodeIds.size} ` +
        `selected=(${selectedConv}/${selectedKind}/${selectedStatus}) — downstream phases not measured`);
      return finalize();
    }
  } catch (infraErr) {
    // NO abort ever escapes this module: every id records fail-closed and
    // the run RETURNS normally with the sanitized fault preserved.
    noteAll(false, `prerequisite/infrastructure fault: ${clip(infraErr?.message ?? infraErr)}`);
    return finalize();
  }

  // =====================================================================
  // MAIN SURFACE (scene + clip): REAL fresh demo Ana picker, 1440x950,
  // default normal motion, NO cookie — a fresh page per owned phase.
  // =====================================================================
  if (budgetGuard("m7-tree-scene")) {
    let page = null;
    try {
      page = await open();
      await phaseScene(page, { nodeIds, note, shot, measurements });
    } catch (e) {
      note("m7-tree-scene", false, `scene phase fault: ${clip(e?.message ?? e)}`);
    } finally {
      if (page) {
        await snapshotOwned(page, "scene");
        await page.close().catch(() => { /* already gone */ });
      }
    }
  }

  if (budgetGuard("m7-tree-clip")) {
    let page = null;
    try {
      page = await open();
      await phaseClip(page, { note, shot, measurements });
    } catch (e) {
      note("m7-tree-clip", false, `clip phase fault: ${clip(e?.message ?? e)}`);
    } finally {
      if (page) {
        await snapshotOwned(page, "clip");
        await page.close().catch(() => { /* already gone */ });
      }
    }
  }

  // =====================================================================
  // SIBLINGS (parallel workers; DYNAMIC import + fail-closed — a pending
  // sibling records its ids red instead of killing module load). EACH runs
  // on a FRESH Page from THIS module's open() helper; args to each are
  // {open, runDir, rootId} with rootId = fixture.selectedId.
  // =====================================================================
  // --- tree-zoom: runTreeZoom({open, runDir, rootId}) -> {ok, detail}.
  // Surface: the MOBILE (390x844 touch) picker via open({mobile:true}).
  {
    let res = null;
    let loadErr = null;
    try {
      const mod = await import("./tree-zoom.mjs");
      if (typeof mod.runTreeZoom !== "function") {
        throw err("e2e/m7/tree-zoom.mjs does not export runTreeZoom({open, runDir, rootId})");
      }
      res = await withTimeout(
        mod.runTreeZoom({ open, runDir, rootId: fixture.selectedId }),
        60000, "runTreeZoom");
    } catch (e) {
      loadErr = clip(e?.message ?? e);
    }
    const shapeOk = !!res && typeof res.ok === "boolean" && typeof res.detail === "string";
    note("m7-tree-zoom", shapeOk ? res.ok : false,
      shapeOk ? clip(res.detail, 380)
        : `FAIL sibling did not complete (import/call/shape fault): ${loadErr ?? "malformed result"}`);
  }

  // --- tree-motion: runTreeMotion({open, runDir, rootId}) ->
  // {motion:{ok,detail}, reversal:{ok,detail}}; fresh NORMAL-motion page.
  {
    let res = null;
    let loadErr = null;
    try {
      const mod = await import("./tree-motion.mjs");
      if (typeof mod.runTreeMotion !== "function") {
        throw err("e2e/m7/tree-motion.mjs does not export runTreeMotion({open, runDir, rootId})");
      }
      res = await withTimeout(
        mod.runTreeMotion({ open, runDir, rootId: fixture.selectedId }),
        70000, "runTreeMotion");
    } catch (e) {
      loadErr = clip(e?.message ?? e);
    }
    const shapeOk = !!res
      && typeof res.motion?.ok === "boolean" && typeof res.motion?.detail === "string"
      && typeof res.reversal?.ok === "boolean" && typeof res.reversal?.detail === "string";
    note("m7-tree-motion", shapeOk ? res.motion.ok : false,
      shapeOk ? clip(res.motion.detail, 380)
        : `FAIL sibling did not complete (import/call/shape fault): ${loadErr ?? "malformed result"}`);
    note("m7-tree-reversal", shapeOk ? res.reversal.ok : false,
      shapeOk ? clip(res.reversal.detail, 380)
        : `FAIL sibling did not complete (import/call/shape fault): ${loadErr ?? "malformed result"}`);
  }

  // --- tree-access: runTreeAccess({open, runDir, rootId}) -> {ok, detail}.
  // Surface: the REDUCED-MOTION + "rae" read-only reader via
  // open({reduced:true, actor:'rae'}) — the sibling decides its page usage
  // through the SAME open() contract.
  {
    let res = null;
    let loadErr = null;
    try {
      const mod = await import("./tree-access.mjs");
      if (typeof mod.runTreeAccess !== "function") {
        throw err("e2e/m7/tree-access.mjs does not export runTreeAccess({open, runDir, rootId})");
      }
      res = await withTimeout(
        mod.runTreeAccess({ open, runDir, rootId: fixture.selectedId }),
        65000, "runTreeAccess");
    } catch (e) {
      loadErr = clip(e?.message ?? e);
    }
    const shapeOk = !!res && typeof res.ok === "boolean" && typeof res.detail === "string";
    note("m7-tree-access", shapeOk ? res.ok : false,
      shapeOk ? clip(res.detail, 380)
        : `FAIL sibling did not complete (import/call/shape fault): ${loadErr ?? "malformed result"}`);
  }

  measurements.siblingPagesOpened = opened.length;

  // =====================================================================
  // HEALTH (m7-tree-health): browser errors, shader/WebGL context health,
  // WS bounds, ready endpoint, no auth/token/binding leaks. Covers EVERY
  // page opened through open() (including sibling pages via the shared
  // collector) — honest limitation: sibling-INTERNAL contexts created by
  // the sibling directly (never through open()) are not observed here.
  // =====================================================================
  try {
    budgetGuard("m7-tree-health");
    let readyOk = false;
    try {
      const res = await fetch(`${server.origin}/dark-forest/ready`, { signal: AbortSignal.timeout(8000) });
      readyOk = res.ok;
    } catch { readyOk = false; }
    // Aggregate: owned-page snapshots (taken before close) + ALL opened
    // pages — health must cover EVERY live page. A LIVE opened page whose
    // probe is unreadable (init script missing) is itself a health fault;
    // a closed page reads as null honestly.
    const probes = ownedSnapshots.map((s) => s.probe).filter(Boolean);
    const liveProbeFaults = [];
    for (const p of opened) {
      const probe = await readWsProbe(p).catch(() => null);
      if (probe) probes.push(probe);
      else if (!p.isClosed()) liveProbeFaults.push("a LIVE opened page has no readable WS probe (init script missing)");
    }
    const probeFinal = probes.at(-1) ?? null;
    const refuse = probes.reduce((a, p) => a + (p.refuse ?? 0), 0);
    const closeCalls = probes.reduce((a, p) => a + (p.closeCalls ?? 0), 0);
    const glLost = probes.reduce((a, p) => a + (p.glLost ?? 0), 0);
    const bindingHits = probes.reduce((a, p) => a + (p.bindingHits ?? 0), 0);
    const created = probes.reduce((a, p) => a + (p.created ?? 0), 0);
    // Watch-generation bound: no watch storm (<= 40 per page — the owned
    // phases click NO fold controls; the budget is generous by design).
    const watchMax = Math.max(0, ...probes.map((p) => p.watchGens.length));
    const bodyTexts = ownedSnapshots.map((s) => s.body ?? "");
    for (const p of opened) {
      try { bodyTexts.push(await p.evaluate(() => document.body?.innerText ?? "")); } catch { /* page gone */ }
    }
    const allErrors = [...collector.pageErrors, ...collector.consoleErrors];
    const tokenLeak = bodyTexts.some((t) => t.includes(producerToken))
      || allErrors.some((t) => t.includes(producerToken));
    const healthOk = allErrors.length === 0
      && readyOk
      && probeFinal !== null && created >= 1
      && refuse === 0 && closeCalls === 0 && glLost === 0
      && watchMax <= 40 && !tokenLeak && bindingHits === 0
      && liveProbeFaults.length === 0;
    note("m7-tree-health", healthOk,
      `pageErrors=${collector.pageErrors.length} consoleErrors=${collector.consoleErrors.length} ready=${readyOk} ` +
      `pages=${opened.length} ws(created=${created} refuse=${refuse} close=${closeCalls} watchMax=${watchMax} bindingHits=${bindingHits}) ` +
      `glContextLost=${glLost} tokenLeak=${tokenLeak} liveProbeFaults=${liveProbeFaults.length}`);
    if (liveProbeFaults.length > 0) {
      note("m7-tree-health", false, liveProbeFaults.slice(0, 3).join(" | "));
    }
    if (collector.pageErrors.length > 0) {
      note("m7-tree-health", false, `pageErrors: ${collector.pageErrors.slice(0, 3).join(" | ")}`);
    }
    if (collector.consoleErrors.length > 0) {
      note("m7-tree-health", false, `consoleErrors: ${collector.consoleErrors.slice(0, 3).join(" | ")}`);
    }
    if (!healthOk) {
      const failureShot = await shot(opened.at(-1) ?? { screenshot: async () => Buffer.alloc(0) }, "health-failure")
        .catch(() => "unavailable");
      note("m7-tree-health", false, `failure shot=${failureShot}`);
    }
  } catch (healthErr) {
    note("m7-tree-health", false, `health phase fault: ${clip(healthErr?.message ?? healthErr)}`);
  }

  return finalize();
}