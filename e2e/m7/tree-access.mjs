// DarkForest M7 [M7-NEW-TREE-WEBGL-20261226] — TREE-ACCESS regression.
//
// INDEPENDENT real-browser inputs/permission regression for the WebGL
// planner ("Plant a new run") creation action. Standalone module: other M7
// modules own motion, clipping and zoom; nothing here depends on them.
//
// CONTRACT UNDER TEST (task + ForestApp.scala / m6/pngcodec.mjs survey):
//  * The planner tile is a WEBGL creation action drawn ON the canvas. Its
//    live position is the diagnostic `window.__dfPlanner`: a JSON STRING
//    "[x,y,w,h]" in CSS px RELATIVE TO THE CANVAS while the tile intersects
//    the viewport, else the string "null".
//  * `button[data-action="open-planner"]` (aria-label "Plant a new run") is
//    the NATIVE 1px VISUALLY-HIDDEN keyboard/AT proxy: NO pointer events
//    (real pointer input reaches the canvas GL), but in the TAB order and
//    natively activatable (Enter/Space).
//  * The focus ring is drawn in GL — proven with DECODED PIXEL DELTAS on
//    the tile EDGE band (decodePngRaw from ../m6/pngcodec.mjs), never on
//    compressed PNG byte sizes; the focused proxy is verified before the
//    focused pair.
//  * Activation opens the EXISTING plant panel: the `#m3-plant` WRAPPER
//    (toolbar strip) plus the `[data-region="plant"]` FORM inside it with
//    its child controls — wrapper AND form AND children asserted after
//    every activation; "previously closed" asserted before every one.
//  * The toolbar fallback `button[data-action="open-plant"]` is CSS
//    display:none WHILE THE TILE INTERSECTS — it is NEVER clicked while
//    hidden. It is exercised from states where the tile is OFFSCREEN:
//    (a) a REAL wheel past the tile over the canvas, (b) LIST view.
//    Closing after each activation uses the real List toggle (tile hides
//    -> fallback visible -> toolbar close -> toggle back) — no skipped
//    closes, no hidden-button clicks.
//  * PERMISSIONS inspected for real: Ana (creator) acts; the rae reader
//    gets NO plant action from the same coordinates (a legitimate card hit
//    at that point — rae has NO planner reservation — is recorded as
//    context, never conflated with a leak) and NO keyboard access (Tab
//    REACHABILITY only — never blind Enter/Space after a Tab sweep, which
//    could activate an arbitrary toolbar button or row).
//  * `__dfHits` exclusion is a DEDICATED RECT-INTERSECTION proof (the
//    planner tile rect overlaps NO card rect), not just an id-name check.
//
// HARD RULES: no submissions, no credentials, no tokens — the plant form
// is only observed OPEN/CLOSED, never filled or sent. Fail closed. Bounded
// waits everywhere. Fresh re-probes after every camera-moving drag. JSON +
// `tree-access*` screenshots saved under runDir.
//
// EXPORT: runTreeAccess({open, runDir, rootId}) -> {ok, detail}
//   open()                -> fresh ready desktop 1440x950 Ana graph
//   open({mobile:true})   -> 390x844 touch page
//   open({actor:'rae'})   -> real reader page

import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { decodePngRaw } from "../m6/pngcodec.mjs";

export const TREE_ACCESS_MODULE = "tree-access";

const PROXY_SEL = 'button[data-action="open-planner"]';
const PLANT_BTN_SEL = 'button[data-action="open-plant"]';
const PANEL_WRAP_SEL = "#m3-plant";
const PANEL_FORM_SEL = "[data-region='plant']";
const CANVAS_SEL = "canvas.progressive-canvas";
const LIST_SEL = 'button[data-action="list-view"]';
const PROXY_LABEL = "Plant a new run";
const READY_MS = 9000;
const ACTIVATE_MS = 2500;
const SETTLE_MS = 400;
const EDGE_BAND_PX = 8;   // focus ring lives on the tile edge band
const EDGE_THRESHOLD = 12; // per-channel delta above this counts as changed
const EDGE_MIN_STRONG = 8; // minimum changed edge pixels for a "strong" ring

// ---------------------------------------------------------------------------
// small bounded helpers (self-contained on purpose)
// ---------------------------------------------------------------------------

async function waitUntil(fn, timeoutMs, pollMs = 80) {
  const t0 = Date.now();
  for (;;) {
    let v = false;
    try { v = await fn(); } catch { v = false; }
    if (v) return { ok: true, value: v, ms: Date.now() - t0 };
    if (Date.now() - t0 >= timeoutMs) {
      return { ok: false, error: `not met within ${timeoutMs}ms`, ms: Date.now() - t0 };
    }
    await new Promise((r) => setTimeout(r, pollMs));
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function canvasBox(page) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return { left: r.left, top: r.top, width: r.width, height: r.height };
  }, CANVAS_SEL);
}

// Wrapper (#m3-plant strip) + FORM ([data-region=plant]) + child controls.
async function plantFacts(page) {
  return page.evaluate(([wrapSel, formSel]) => {
    const vis = (sel) => {
      const el = document.querySelector(sel);
      if (!el) return { exists: false, visible: false, hiddenAttr: true };
      const r = el.getBoundingClientRect();
      const cs = getComputedStyle(el);
      const hiddenAttr = el.hasAttribute("hidden");
      return { exists: true, hiddenAttr, display: cs.display,
        visible: !hiddenAttr && cs.display !== "none" && r.width > 0 && r.height > 0 };
    };
    const form = document.querySelector(formSel);
    let childControls = 0;
    if (form) {
      childControls = [...form.querySelectorAll("button, input, select, textarea")]
        .filter((el) => {
          const r = el.getBoundingClientRect();
          return r.width > 0 && r.height > 0 && getComputedStyle(el).display !== "none";
        }).length;
    }
    return { wrapper: vis(wrapSel), form: vis(formSel), childControls };
  }, [PANEL_WRAP_SEL, PANEL_FORM_SEL]);
}

const panelOpen = (p) => !!(p && p.wrapper && p.form
  && p.wrapper.visible && p.form.visible && p.childControls > 0);

// open-plant fallback: NEVER actionable while the tile intersects (CSS
// display:none) — `actionable` is the computed, real clickability fact.
async function plantBtnFacts(page) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return { exists: false, hiddenAttr: true, display: null, actionable: false };
    const cs = getComputedStyle(el);
    const r = el.getBoundingClientRect();
    const hiddenAttr = el.hasAttribute("hidden");
    return { exists: true, hiddenAttr, display: cs.display,
      pressed: el.getAttribute("aria-pressed"),
      actionable: !hiddenAttr && cs.display !== "none" && r.width > 0 && r.height > 0 };
  }, PLANT_BTN_SEL);
}

async function proxyFacts(page) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return { exists: false };
    const r = el.getBoundingClientRect();
    const cs = getComputedStyle(el);
    return { exists: true, tag: el.tagName,
      label: el.getAttribute("aria-label") ?? el.title ?? null,
      w: +r.width.toFixed(2), h: +r.height.toFixed(2),
      pointerEvents: cs.pointerEvents,
      hiddenAttr: el.hasAttribute("hidden"),
      displayNone: cs.display === "none", visibilityHidden: cs.visibility === "hidden",
      visible: cs.display !== "none" && cs.visibility !== "hidden" && r.width > 0 && r.height > 0 };
  }, PROXY_SEL);
}

async function plannerDiag(page) {
  return page.evaluate(() => {
    const v = window.__dfPlanner;
    if (typeof v !== "string") return { type: typeof v, raw: String(v), parsed: null };
    let parsed = null;
    try { parsed = JSON.parse(v); } catch { parsed = null; }
    return { type: "string", raw: v, parsed: Array.isArray(parsed) ? parsed : null };
  });
}

const selectionIds = (page) => page.evaluate(() =>
  [...document.querySelectorAll("[data-m2-id]")]
    .filter((el) => el.getAttribute("data-selected") === "true")
    .map((el) => el.getAttribute("data-m2-id")));

const foldsAttr = (page) => page.evaluate(() => {
  const el = document.querySelector("[data-region='progressive']");
  return el ? el.getAttribute("data-folds") : null;
});

const filterSummary = (page) => page.evaluate(() =>
  document.querySelector("#filter-summary")?.textContent?.trim() ?? null);

async function demoAccount(page) {
  return page.evaluate(() => {
    const el = document.querySelector('[data-testid="demo-account"]');
    return el ? (el.textContent ?? "").trim().slice(0, 60) : null;
  });
}

async function dragAcross(page, x0, y0, x1, y1, { shift = false, steps = 6 } = {}) {
  if (shift) await page.keyboard.down("Shift");
  await page.mouse.move(x0, y0);
  await page.mouse.down();
  for (let i = 1; i <= steps; i += 1) {
    await page.mouse.move(x0 + ((x1 - x0) * i) / steps, y0 + ((y1 - y0) * i) / steps);
    await sleep(16);
  }
  await page.mouse.up();
  if (shift) await page.keyboard.up("Shift");
}

async function tabToProxy(page, max = 60) {
  await page.evaluate(() => {
    if (document.activeElement && document.activeElement.blur) document.activeElement.blur();
  });
  for (let i = 1; i <= max; i += 1) {
    await page.keyboard.press("Tab");
    await sleep(15);
    const hit = await page.evaluate((sel) =>
      document.activeElement === document.querySelector(sel), PROXY_SEL);
    if (hit) return { ok: true, tabs: i };
  }
  return { ok: false, tabs: max, error: `proxy NOT reached within ${max} Tabs` };
}

// Fresh planner centre (page coords) — ALWAYS re-probed after a drag that
// may have moved the camera ("test fresh after drag when needed").
async function reprobeCentre(page) {
  const dg = await plannerDiag(page);
  const box = await canvasBox(page);
  if (!box || !Array.isArray(dg.parsed)) return null;
  return { x: box.left + dg.parsed[0] + dg.parsed[2] / 2,
    y: box.top + dg.parsed[1] + dg.parsed[3] / 2 };
}

// Close the plant panel WITHOUT ever clicking a hidden control: when the
// tile intersects, the toolbar fallback is CSS display:none; toggling to
// LIST hides the tile (fallback becomes actionable), the toolbar button
// closes the panel, toggling back restores the graph. Asserts the close.
async function closePanelViaList(page) {
  await page.locator(LIST_SEL).first().click({ timeout: 3000 }).catch(() => {});
  const listOn = await waitUntil(async () => {
    const dg = await plannerDiag(page);
    const btn = await plantBtnFacts(page);
    return dg.raw === "null" && btn.actionable ? true : false;
  }, ACTIVATE_MS, 90);
  if (!listOn.ok) return { ok: false, error: `list-mode fallback not actionable: ${listOn.error}` };
  await page.locator(PLANT_BTN_SEL).first().click({ timeout: 3000 });
  const closed = await waitUntil(async () => !panelOpen(await plantFacts(page)), ACTIVATE_MS, 90);
  await page.locator(LIST_SEL).first().click({ timeout: 3000 }).catch(() => {});
  await waitUntil(async () => Array.isArray((await plannerDiag(page)).parsed), ACTIVATE_MS, 90);
  return closed;
}

// Planner tile region (page coords) from the diagnostic, +margin, clamped.
function plannerClip(box, parsed, margin = 24) {
  if (!box || !Array.isArray(parsed) || parsed.length !== 4) return null;
  const [px, py, pw, ph] = parsed;
  const x = Math.max(0, box.left + px - margin);
  const y = Math.max(0, box.top + py - margin);
  const w = Math.min(box.width + margin * 2, pw + margin * 2);
  const h = Math.min(box.height + margin * 2, ph + margin * 2);
  if (w <= 0 || h <= 0) return null;
  return { x, y, width: w, height: h };
}

// DECODED pixel delta restricted to the tile EDGE band (the GL focus ring
// lives on the edges) — never compressed PNG byte sizes.
function edgeDiff(aBuf, bBuf, tileWH, margin, band = EDGE_BAND_PX, threshold = EDGE_THRESHOLD) {
  let a, b;
  try { a = decodePngRaw(aBuf); b = decodePngRaw(bBuf); }
  catch { return { ok: false, diff: -1, error: "decode" }; }
  if (a.width !== b.width || a.height !== b.height) return { ok: false, diff: -1, error: "size" };
  const [tw, th] = tileWH;
  const x0 = margin - band, y0 = margin - band;
  const x1 = margin + tw + band, y1 = margin + th + band;
  const ix0 = margin + band, iy0 = margin + band;
  const ix1 = margin + tw - band, iy1 = margin + th - band;
  let diff = 0;
  for (let y = 0; y < a.height; y += 1) {
    for (let x = 0; x < a.width; x += 1) {
      const inOuter = x >= x0 && x <= x1 && y >= y0 && y <= y1;
      const inInner = x >= ix0 && x <= ix1 && y >= iy0 && y <= iy1;
      if (!inOuter || inInner) continue;
      const oa = (y * a.width + x) * a.bpp;
      const ob = (y * b.width + x) * b.bpp;
      const d = Math.max(Math.abs(a.pixels[oa] - b.pixels[ob]),
        Math.abs((a.pixels[oa + 1] ?? 255) - (b.pixels[ob + 1] ?? 255)),
        Math.abs((a.pixels[oa + 2] ?? 255) - (b.pixels[ob + 2] ?? 255)));
      if (d > threshold) diff += 1;
    }
  }
  return { ok: true, diff };
}

// --- REAL camera / mode / focus probes (checkpoint recheck: verify actual
// camera VALUES from the published dataset — never rely only on the null
// __dfPlanner diagnostic).
async function cameraFacts(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-region='progressive']");
    if (!el) return null;
    const num = (a) => { const v = el.getAttribute(a); return v === null ? null : Number(v); };
    return { worldTop: num("data-world-top"), scale: num("data-camera-scale"),
      cameraX: num("data-camera-x"), cameraY: num("data-camera-y"),
      stage: el.getAttribute("data-stage") };
  });
}

// Integrated surface-mode probe: aria-pressed ALONE can be true while the
// actual surface is wrong — require the matching .darkforest-screen
// [data-list-view], real .band-list visible dimension vs hidden (the list
// is `hidden`/out-of-layout while closed), [data-region=progressive] tabIndex
// (0 graph / -1 list) and canvas present/rendered in Graph. FAIL CLOSED on
// missing measures.
async function surfaceMode(page) {
  return page.evaluate(() => {
    const screen = document.querySelector(".darkforest-screen");
    const listBtn = document.querySelector('button[data-action="list-view"]');
    const region = document.querySelector("[data-region='progressive']");
    const band = document.querySelector(".band-list");
    const canvas = document.querySelector("canvas.progressive-canvas");
    const dims = (el) => {
      if (!el) return null;
      const r = el.getBoundingClientRect();
      return { w: Math.round(r.width), h: Math.round(r.height) };
    };
    let bandVisible = false;
    if (band) {
      const cs = getComputedStyle(band);
      const r = band.getBoundingClientRect();
      bandVisible = !band.hasAttribute("hidden") && cs.display !== "none"
        && r.width > 0 && r.height > 0;
    }
    const cd = dims(canvas);
    return {
      screenAttr: screen ? screen.getAttribute("data-list-view") : null,
      aria: listBtn ? listBtn.getAttribute("aria-pressed") : null,
      tabIndex: region ? region.tabIndex : null,
      bandExists: !!band, bandVisible, bandDims: dims(band),
      canvasExists: !!canvas,
      canvasRendered: !!cd && cd.w > 0 && cd.h > 0,
      canvasDims: cd,
    };
  });
}

function modeConsistent(m, wantList) {
  if (!m) return { ok: false, why: "no measures" };
  const missing = [];
  if (m.aria === null) missing.push("aria-pressed");
  if (m.screenAttr === null) missing.push("screen[data-list-view]");
  if (m.tabIndex === null) missing.push("region tabIndex");
  if (!m.bandExists) missing.push("band-list");
  if (!wantList && !m.canvasExists) missing.push("canvas");
  if (missing.length) return { ok: false, why: `missing measures: ${missing.join(", ")}` };
  const why = `aria=${m.aria} screen=${m.screenAttr} tabIndex=${m.tabIndex} ` +
    `band(visible=${m.bandVisible} ${JSON.stringify(m.bandDims)}) ` +
    `canvas(rendered=${m.canvasRendered} ${JSON.stringify(m.canvasDims)})`;
  if (wantList) {
    return { ok: m.aria === "true" && m.screenAttr === "true" && m.tabIndex === -1
      && m.bandVisible, why };
  }
  return { ok: m.aria === "false" && m.screenAttr === "false" && m.tabIndex === 0
    && !m.bandVisible && m.canvasRendered, why };
}

async function focusFact(page) {
  return page.evaluate((proxySel) => {
    const el = document.activeElement;
    if (!el || el === document.body) return { tag: "BODY", action: null, proxy: false };
    return { tag: el.tagName ?? null, action: el.getAttribute?.("data-action") ?? null,
      proxy: el.matches?.(proxySel) ?? false };
  }, PROXY_SEL);
}

// Settle BEFORE gestures: the published camera must read stable across two
// consecutive polls (bounded); returns the settled reading.
async function settleCameraRead(page, timeoutMs = 2000) {
  const t0 = Date.now();
  let prev = null;
  for (;;) {
    const cur = await cameraFacts(page);
    if (cur && cur.worldTop !== null && prev
        && Math.abs(cur.worldTop - prev.worldTop) < 1e-9
        && Math.abs((cur.scale ?? 0) - (prev.scale ?? 0)) < 1e-12
        && Math.abs((cur.cameraX ?? 0) - (prev.cameraX ?? 0)) < 1e-9
        && Math.abs((cur.cameraY ?? 0) - (prev.cameraY ?? 0)) < 1e-9) {
      return { ok: true, cam: cur, ms: Date.now() - t0 };
    }
    prev = cur;
    if (Date.now() - t0 >= timeoutMs) {
      return { ok: false, error: `camera not stable within ${timeoutMs}ms`, cam: cur };
    }
    await sleep(90);
  }
}

const camNear = (a, b, tol = 0.5) => {
  const finite = (c) => !!c && Number.isFinite(c.worldTop) && Number.isFinite(c.scale)
    && Number.isFinite(c.cameraX) && Number.isFinite(c.cameraY);
  return !!(finite(a) && finite(b))
    && Math.abs(a.worldTop - b.worldTop) <= tol
    && Math.abs(a.cameraX - b.cameraX) <= tol
    && Math.abs(a.cameraY - b.cameraY) <= tol
    && Math.abs(a.scale - b.scale) <= 1e-6;
};

const fmtCam = (c) => c ? `worldTop=${c.worldTop} scale=${c.scale} x=${c.cameraX} y=${c.cameraY} stage=${c.stage}` : "cam=null";

// ---------------------------------------------------------------------------
// PHASE ana-desktop: proxy contract, GL diagnostic, rect-exclusion, real
// click activation, drag/marquee negatives (fresh re-probes), Tab + GL
// focus-ring decoded pixel proof, Enter/Space, wheel + List fallbacks.
// ---------------------------------------------------------------------------

async function anaDesktop(page, ctx) {
  const P = (name, ok, detail) => ctx.step(name, ok, detail);
  const t0 = Date.now();

  // --- readiness (fail closed).
  const ready = await waitUntil(async () => {
    const box = await canvasBox(page);
    const hits = await page.evaluate(() => {
      try { return JSON.parse(window.__dfHits ?? "[]"); } catch { return null; }
    });
    return box && box.width > 0 && Array.isArray(hits) && hits.length > 0
      ? { cards: hits.length } : false;
  }, READY_MS, 150);
  if (!ready.ok) {
    P("ana.ready", false, `graph surface not ready: ${ready.error}`);
    return;
  }
  P("ana.ready", true, `canvas+__dfHits ready cards=${ready.value.cards} rootId=${ctx.rootId ?? "?"}`);

  // --- proxy contract: native, labelled, 1px visually hidden, NO pointer events.
  const px = await proxyFacts(page);
  const proxyOk = px.exists && px.tag === "BUTTON" && px.label === PROXY_LABEL
    && px.w <= 2 && px.h <= 2 && px.pointerEvents === "none"
    && !px.hiddenAttr && !px.displayNone;
  P("ana.proxy-contract", proxyOk,
    `exists=${px.exists} tag=${px.tag ?? "?"} label=${JSON.stringify(px.label ?? null)} ` +
    `rect=${px.w ?? "?"}x${px.h ?? "?"} pointerEvents=${px.pointerEvents ?? "?"} ` +
    `hiddenAttr=${px.hiddenAttr} (need 1px visually hidden, no pointer events, in tab order)`);
  if (!px.exists) return;

  // --- GL diagnostic: __dfPlanner intersects while on the graph.
  const dg0 = await plannerDiag(page);
  const box0 = await canvasBox(page);
  const intersects = Array.isArray(dg0.parsed) && dg0.parsed.length === 4
    && dg0.parsed.every((n) => typeof n === "number" && Number.isFinite(n))
    && dg0.parsed[2] > 0 && dg0.parsed[3] > 0
    && dg0.parsed[0] < box0.width && dg0.parsed[0] + dg0.parsed[2] > 0
    && dg0.parsed[1] < box0.height && dg0.parsed[1] + dg0.parsed[3] > 0;
  ctx.anaPlanner = dg0.parsed;
  P("ana.gl-diagnostic", intersects,
    `__dfPlanner=${JSON.stringify(dg0.raw)} parsed=${JSON.stringify(dg0.parsed)} ` +
    `canvas=${box0.width.toFixed(0)}x${box0.height.toFixed(0)} intersects=${intersects}`);
  if (!intersects) return;

  // --- DEDICATED __dfHits exclusion: the planner tile RECT intersects NO
  // card rect (plus the id-name check as a secondary fact).
  const hits = await page.evaluate(() => {
    try { return JSON.parse(window.__dfHits ?? "[]"); } catch { return []; }
  });
  const [px_, py_, pw_, ph_] = dg0.parsed;
  const rectOverlap = hits.filter((h) => h && Number.isFinite(h.x) && Number.isFinite(h.y)
    && h.x < px_ + pw_ && h.x + h.w > px_
    && h.y < py_ + ph_ && h.y + h.h > py_).map((h) => h.id);
  const nameHits = hits.filter((h) => h && typeof h.id === "string"
    && h.id.toLowerCase().includes("planner")).map((h) => h.id);
  P("ana.absent-from-hits", rectOverlap.length === 0 && nameHits.length === 0,
    `rect-intersecting cards=${rectOverlap.length} ${JSON.stringify(rectOverlap).slice(0, 80)} ` +
    `planner-named ids=${nameHits.length} (cards=${hits.length}) — planner is NOT a hit target`);

  const cx = box0.left + dg0.parsed[0] + dg0.parsed[2] / 2;
  const cy = box0.top + dg0.parsed[1] + dg0.parsed[3] / 2;
  ctx.anaPlannerCentre = { x: cx, y: cy };
  const sel0 = await selectionIds(page);
  const folds0 = await foldsAttr(page);
  const sum0 = await filterSummary(page);
  ctx.baseline = { sel0, folds0, sum0 };
  await ctx.shot(page, "ana-graph");

  const sideEffects = async (label) => {
    const sel = await selectionIds(page);
    const folds = await foldsAttr(page);
    const sum = await filterSummary(page);
    const clean = JSON.stringify(sel) === JSON.stringify(sel0)
      && folds === folds0 && sum === sum0;
    P(`ana.no-side-effects(${label})`, clean,
      `selection ${JSON.stringify(sel0)}->${JSON.stringify(sel)} ` +
      `folds ${folds0}->${folds} summary ${JSON.stringify(sum0)}->${JSON.stringify(sum)}`);
    return clean;
  };
  const closedNow = async () => !panelOpen(await plantFacts(page));

  // --- REAL mouse click on the canvas planner -> plant panel (wrapper +
  // form + children) opens. Previously-closed asserted; close asserted.
  const preClick = await closedNow();
  P("ana.click.previously-closed", preClick,
    `panel closed before click: ${preClick ? "yes" : "NO — leaked open state (RED)"}`);
  await page.mouse.click(cx, cy);
  const opened = await waitUntil(async () => panelOpen(await plantFacts(page)), ACTIVATE_MS);
  const pf = await plantFacts(page);
  P("ana.real-click-opens", opened.ok,
    `click(${cx.toFixed(1)},${cy.toFixed(1)}): wrapper=${pf.wrapper.visible} ` +
    `form=${pf.form.visible} childControls=${pf.childControls} ${opened.ok ? "" : opened.error}`);
  await ctx.shot(page, "ana-click-panel");
  await sideEffects("click");
  const closed1 = await closePanelViaList(page);
  P("ana.click.close-asserted", closed1.ok && (await closedNow()),
    `closed via List-toggle fallback: ${closed1.ok ? "yes" : closed1.error}`);

  // --- Shift drag ACROSS the planner: no activation (fresh centre; the
  // marquee gesture suppresses pan, so the camera stays put).
  const cShift = (await reprobeCentre(page)) ?? { x: cx, y: cy };
  const preShift = await closedNow();
  await dragAcross(page, cShift.x - 34, cShift.y, cShift.x + 34, cShift.y, { shift: true });
  await sleep(SETTLE_MS);
  const panShift = await closedNow();
  P("ana.shift-drag-inert", preShift && panShift,
    `Shift+drag across planner: previouslyClosed=${preShift} panelStillClosed=${panShift} ` +
    `${panShift ? "" : "ACTIVATED — RED"}`);
  await sideEffects("shift-drag");

  // --- NORMAL drag ACROSS the planner: no activation. The drag PANSES the
  // camera — every later coordinate step re-probes fresh.
  const cPlain = (await reprobeCentre(page)) ?? cShift;
  const prePlain = await closedNow();
  await dragAcross(page, cPlain.x - 34, cPlain.y, cPlain.x + 34, cPlain.y, { shift: false });
  await sleep(SETTLE_MS);
  const panPlain = await closedNow();
  P("ana.normal-drag-inert", prePlain && panPlain,
    `plain drag across planner: previouslyClosed=${prePlain} panelStillClosed=${panPlain} ` +
    `${panPlain ? "" : "ACTIVATED — RED"}`);
  await sideEffects("normal-drag");

  // --- MARQUEE starting ON the planner (fresh centre): planner absent from
  // the marquee — no selection, no activation.
  const cMarq = (await reprobeCentre(page)) ?? cPlain;
  const preMarq = await closedNow();
  await dragAcross(page, cMarq.x, cMarq.y, cMarq.x + 44, cMarq.y + 44, { shift: true });
  await sleep(SETTLE_MS);
  const marqPanel = await closedNow();
  const marqSel = await selectionIds(page);
  const marqOk = preMarq && marqPanel && marqSel.length === 0;
  P("ana.marquee-absent", marqOk,
    `Shift+marquee from planner centre (fresh): previouslyClosed=${preMarq} ` +
    `panelStillClosed=${marqPanel} selection=${JSON.stringify(marqSel)} ` +
    `(planner must not be marquee-selectable)`);
  await sideEffects("marquee");

  // --- Tab keyboard access + GL focus ring DECODED PIXEL PROOF. The
  // unfocused noise-floor pair is captured HERE (fresh probe after the
  // drag steps moved the camera) so both pairs clip the SAME tile region.
  const dgU = await plannerDiag(page);
  const boxU = await canvasBox(page);
  const clipU = plannerClip(boxU, dgU.parsed);
  let U1 = null, U2 = null;
  if (clipU) {
    U1 = await page.screenshot({ clip: clipU });
    await sleep(120);
    U2 = await page.screenshot({ clip: clipU });
  }
  const tab = await tabToProxy(page, 60);
  P("ana.tab-access", tab.ok, `Tab to proxy: ${tab.ok ? `reached after ${tab.tabs} Tabs` : tab.error}`);
  if (tab.ok) {
    // VERIFY the focused proxy before the focused pair (re-acquire if the
    // shots somehow dropped focus) — the ring proof is only valid on it.
    let focusOk = await page.evaluate((sel) =>
      document.activeElement === document.querySelector(sel), PROXY_SEL);
    if (!focusOk) {
      await page.locator(PROXY_SEL).first().focus({ timeout: 3000 }).catch(() => {});
      focusOk = await page.evaluate((sel) =>
        document.activeElement === document.querySelector(sel), PROXY_SEL);
    }
    const dgF = await plannerDiag(page);
    const boxF = await canvasBox(page);
    const clip = plannerClip(boxF, dgF.parsed);
    let ringOk = false, ringDetail = "pixel proof not run";
    if (!clipU || !clip || !focusOk
        || JSON.stringify(dgF.parsed) !== JSON.stringify(dgU.parsed)) {
      ringDetail = `pixel proof INVALID: focusedProxy=${focusOk} ` +
        `tile dg ${JSON.stringify(dgU.parsed)} -> ${JSON.stringify(dgF.parsed)} (must be identical)`;
    } else {
      const F1 = await page.screenshot({ clip });
      const F2 = await page.screenshot({ clip });
      const tileWH = [dgU.parsed[2], dgU.parsed[3]];
      const noise = edgeDiff(U1, U2, tileWH, 24);
      const signal = edgeDiff(U2, F1, tileWH, 24);
      const stable = edgeDiff(F1, F2, tileWH, 24);
      ctx.saveBuf("ana-focus-unfocused", U2);
      ctx.saveBuf("ana-focus-focused", F1);
      const strong = signal.ok && signal.diff >= EDGE_MIN_STRONG;
      const aboveNoise = signal.ok && noise.ok && signal.diff > noise.diff;
      const stableRing = stable.ok && signal.ok && stable.diff <= signal.diff;
      ringOk = strong && aboveNoise && stableRing;
      ringDetail = `focusedProxy=${focusOk} DECODED edge-band diffs (band=${EDGE_BAND_PX}px, thr=${EDGE_THRESHOLD}): ` +
        `noise(U1,U2)=${noise.diff} signal(U2,F1)=${signal.diff} stability(F1,F2)=${stable.diff} ` +
        `strong(>=${EDGE_MIN_STRONG})=${strong} aboveNoise=${aboveNoise} stable=${stableRing} ` +
        `${ringOk ? "strong stable GL ring on tile edges" : "NO strong stable ring change (RED)"}`;
    }
    P("ana.gl-focus-ring", ringOk, ringDetail);

    // --- Enter activates; close asserted; Space activates; close asserted.
    const preEnter = await closedNow();
    await page.keyboard.press("Enter");
    const ent = await waitUntil(async () => panelOpen(await plantFacts(page)), ACTIVATE_MS);
    const pfE = await plantFacts(page);
    P("ana.enter-activates", preEnter && ent.ok,
      `previouslyClosed=${preEnter} Enter on focused proxy: wrapper=${pfE.wrapper.visible} ` +
      `form=${pfE.form.visible} children=${pfE.childControls} ${ent.ok ? "" : ent.error}`);
    await ctx.shot(page, "ana-enter-panel");
    await sideEffects("enter");
    const closedE = await closePanelViaList(page);
    P("ana.enter.close-asserted", closedE.ok && (await closedNow()),
      `closed via List-toggle fallback: ${closedE.ok ? "yes" : closedE.error}`);

    await page.locator(PROXY_SEL).first().focus({ timeout: 3000 }).catch(() => {});
    const spaFocus = await page.evaluate((sel) =>
      document.activeElement === document.querySelector(sel), PROXY_SEL);
    const preSpace = await closedNow();
    await page.keyboard.press(" ");
    const spa = await waitUntil(async () => panelOpen(await plantFacts(page)), ACTIVATE_MS);
    const pfS = await plantFacts(page);
    P("ana.space-activates", preSpace && spaFocus && spa.ok,
      `focusedProxy=${spaFocus} previouslyClosed=${preSpace} Space: wrapper=${pfS.wrapper.visible} ` +
      `form=${pfS.form.visible} children=${pfS.childControls} ${spa.ok ? "" : spa.error}`);
    await ctx.shot(page, "ana-space-panel");
    await sideEffects("space");
    const closedS = await closePanelViaList(page);
    P("ana.space.close-asserted", closedS.ok && (await closedNow()),
      `closed via List-toggle fallback: ${closedS.ok ? "yes" : closedS.error}`);
  }

  // --- FALLBACK (a): REAL wheel past the tile (tile offscreen -> the
  // toolbar fallback becomes visible/actionable) -> opens -> closes
  // directly (tile still offscreen) -> wheel back.
  const cWheel = await canvasBox(page);
  if (cWheel) {
    await page.mouse.move(cWheel.left + cWheel.width / 2, cWheel.top + cWheel.height / 2);
    await page.mouse.wheel(0, 420); // reveal content below -> top tile scrolls offscreen
    const off = await waitUntil(async () => {
      const dg = await plannerDiag(page);
      const btn = await plantBtnFacts(page);
      return dg.raw === "null" && btn.actionable ? true : false;
    }, ACTIVATE_MS, 90);
    const preWheel = await closedNow();
    let wheelOk = off.ok && preWheel;
    let wheelDetail = `wheel past tile: __dfPlanner null + fallback actionable=${off.ok ? "yes" : off.error} ` +
      `previouslyClosed=${preWheel}`;
    if (off.ok) {
      await page.locator(PLANT_BTN_SEL).first().click({ timeout: 3000 });
      const oW = await waitUntil(async () => panelOpen(await plantFacts(page)), ACTIVATE_MS);
      const pfW = await plantFacts(page);
      wheelOk = wheelOk && oW.ok;
      wheelDetail += ` | fallback click: wrapper=${pfW.wrapper.visible} form=${pfW.form.visible} ` +
        `children=${pfW.childControls} ${oW.ok ? "" : oW.error}`;
      await ctx.shot(page, "ana-fallback-wheel");
      await sideEffects("fallback-wheel");
      // tile still offscreen -> the SAME visible button closes directly.
      await page.locator(PLANT_BTN_SEL).first().click({ timeout: 3000 });
      const cW = await waitUntil(async () => !panelOpen(await plantFacts(page)), ACTIVATE_MS, 90);
      wheelOk = wheelOk && cW.ok;
      wheelDetail += ` | direct close=${cW.ok ? "yes" : "NO"}`;
    }
    P("ana.fallback-wheel-offscreen", wheelOk, wheelDetail);
    // RESTORE BEFORE LIST: the reverse wheel must fire over the ACTUAL
    // canvas — the fallback close left the mouse over the TOOLBAR (gate
    // finding: a toolbar-positioned wheel left the camera panned and the
    // planner correctly offscreen when returning from List).
    const cRestore = await canvasBox(page);
    if (cRestore) {
      await page.mouse.move(cRestore.left + cRestore.width / 2, cRestore.top + cRestore.height / 2);
      await sleep(SETTLE_MS);
      await page.mouse.wheel(0, -420);
    }
    const restored = await waitUntil(
      async () => Array.isArray((await plannerDiag(page)).parsed), ACTIVATE_MS, 90);
    P("ana.wheel-restore", restored.ok,
      `reverse wheel over FRESH canvas center: planner back on-screen=` +
      `${restored.ok ? "yes" : `NO (${restored.error}) — still offscreen before List`}`);
  } else {
    P("ana.fallback-wheel-offscreen", false, "canvas box unavailable — wheel fallback SKIPPED (RED)");
  }

  // --- CASE A: REAL Graph->List->Graph roundtrip at the RESTORED (near-top)
  // camera. Correct actual mode sequence, camera PRESERVATION (actual
  // published values), planner intersection + fallback state at the restored
  // camera, and correct focus (incl. the documented SAFE focus transfer when
  // the hidden proxy held focus entering list mode).
  {
    const settleA = await settleCameraRead(page);
    const camA0 = settleA.cam;
    const modeA0 = modeConsistent(await surfaceMode(page), false);
    // Hold focus on the proxy to exercise the documented safe transfer —
    // the hold MUST actually land on the proxy (required, never trivial).
    await page.locator(PROXY_SEL).first().focus({ timeout: 2000 }).catch(() => {});
    const focusHeld = await focusFact(page);
    // Graph -> List: matching surfaces + real band-list dimensions.
    await page.locator(LIST_SEL).first().click({ timeout: 3000 });
    const inList = await waitUntil(async () => {
      const c = modeConsistent(await surfaceMode(page), true);
      return c.ok && (await plannerDiag(page)).raw === "null" ? true : false;
    }, ACTIVATE_MS, 90);
    const settleAList = await settleCameraRead(page);
    const cInList = modeConsistent(await surfaceMode(page), true);
    const btnInListA = await plantBtnFacts(page); // fallback actionable at List
    const focusInList = await focusFact(page);
    // List -> Graph.
    await page.locator(LIST_SEL).first().click({ timeout: 3000 });
    const backGraph = await waitUntil(async () =>
      modeConsistent(await surfaceMode(page), false).ok, ACTIVATE_MS, 90);
    const settleA2 = await settleCameraRead(page);
    const camA1 = settleA2.cam;
    const boxA = await canvasBox(page);
    const dgA = await plannerDiag(page);
    const btnA = await plantBtnFacts(page);
    const focusBack = await focusFact(page);
    const settleOk = settleA.ok && settleAList.ok && settleA2.ok;
    const preserved = camNear(camA0, camA1);
    const modeOk = modeA0.ok && inList.ok && cInList.ok && backGraph.ok;
    // POSITIVE intersection of the actual array with the REAL canvas box at
    // the restored camera; fallback hidden while the tile is back in view.
    const pA = dgA.parsed;
    const intersectOk = Array.isArray(pA) && pA.length === 4 && !!boxA
      && pA[2] > 0 && pA[3] > 0
      && pA[0] < boxA.width && pA[0] + pA[2] > 0
      && pA[1] < boxA.height && pA[1] + pA[3] > 0;
    const fallbackHiddenOk = !btnA.actionable; // tile in view -> display:none
    const fallbackAtListOk = btnInListA.actionable; // tile hidden in list -> actionable
    // Focus: the hold MUST have landed on the proxy, and the safe transfer
    // must NOT leave focus on the hidden proxy; the real List click refocuses.
    const safeTransfer = focusHeld.proxy === true && focusInList.proxy === false;
    const focusOk = focusBack.tag === "BUTTON" && focusBack.action === "list-view";
    P("ana.roundtrip-top", settleOk && preserved && modeOk && intersectOk
        && fallbackHiddenOk && fallbackAtListOk && safeTransfer && focusOk,
      `mode graph(${modeA0.why})->list(${cInList.why})->graph=` +
      `${backGraph.ok ? "consistent" : "WRONG"} | settle ok=${settleOk} ` +
      `camera preserved=${preserved ? "yes" : "NO"} before(${fmtCam(camA0)}) after(${fmtCam(camA1)}) | ` +
      `planner@restored positive-intersect=${intersectOk ? "yes" : `NO dg=${JSON.stringify(dgA.raw)}`} ` +
      `fallback: atList=${fallbackAtListOk ? "actionable" : "NOT"} ` +
      `backInView=${fallbackHiddenOk ? "hidden" : `actionable=${btnA.actionable} display=${btnA.display}`} | ` +
      `focus: held=${JSON.stringify(focusHeld)} inList=${JSON.stringify(focusInList)} ` +
      `safeTransfer(held proxy + not stuck)=${safeTransfer ? "yes" : "NO (RED)"} ` +
      `back=${JSON.stringify(focusBack)} ${focusOk ? "(List button)" : "(NOT the List button)"}`);
    ctx.camTop = camA0;
  }

  // --- CASE B: explicit AWAY/OFFSCREEN roundtrip RETAINING the away camera
  // (the R1 regression scenario): wheel the camera past the tile over the
  // canvas, then Graph->List->Graph — the away camera and the offscreen
  // planner MUST be retained (actual values, not just null dg), the
  // fallback actionable, then restore over the canvas.
  {
    const settleB = await settleCameraRead(page);
    const camB0 = settleB.cam ?? ctx.camTop ?? null;
    const cB = await canvasBox(page);
    if (!cB) {
      P("ana.roundtrip-away", false, "canvas box unavailable — away roundtrip SKIPPED (RED)");
    } else {
      await page.mouse.move(cB.left + cB.width / 2, cB.top + cB.height / 2);
      await sleep(SETTLE_MS);
      await page.mouse.wheel(0, 420); // past the tile, over the ACTUAL canvas
      const away = await waitUntil(async () => (await plannerDiag(page)).raw === "null", ACTIVATE_MS, 90);
      const settleAway = await settleCameraRead(page);
      const camAway = settleAway.cam;
      const awayReal = !!(camB0 && camAway)
        && Number.isFinite(camB0.worldTop) && Number.isFinite(camAway.worldTop)
        && camAway.worldTop - camB0.worldTop >= 300; // real delta from the real 420px gesture
      // Graph -> List -> Graph RETAINING the away camera.
      await page.locator(LIST_SEL).first().click({ timeout: 3000 });
      const inList = await waitUntil(async () =>
        modeConsistent(await surfaceMode(page), true).ok, ACTIVATE_MS, 90);
      const settleListB = await settleCameraRead(page);
      const cListB = modeConsistent(await surfaceMode(page), true);
      const btnListB = await plantBtnFacts(page); // fallback actionable at List
      await page.locator(LIST_SEL).first().click({ timeout: 3000 });
      const backGraph = await waitUntil(async () =>
        modeConsistent(await surfaceMode(page), false).ok, ACTIVATE_MS, 90);
      const settleBack = await settleCameraRead(page);
      const camBack = settleBack.cam;
      const dgBack = await plannerDiag(page);
      const btnBack = await plantBtnFacts(page);
      const focusBack = await focusFact(page);
      const settleOk = settleB.ok && settleAway.ok && settleListB.ok && settleBack.ok;
      const retained = camNear(camAway, camBack);
      const modeOk = inList.ok && cListB.ok && backGraph.ok;
      // Offscreen planner RETAINED at the away camera (must NOT falsely
      // re-intersect); fallback actionable at List AND at the away graph;
      // focus on the List button after the real click.
      const dgNullOk = dgBack.raw === "null";
      const fallbackAtListOk = btnListB.actionable;
      const fallbackOk = btnBack.actionable; // tile offscreen at the away camera
      const focusOk = focusBack.tag === "BUTTON" && focusBack.action === "list-view";
      P("ana.roundtrip-away", settleOk && away.ok && awayReal && retained && modeOk
          && dgNullOk && fallbackAtListOk && fallbackOk && focusOk,
        `wheel away real=${awayReal ? "yes" : `NO (ΔworldTop=${camB0 && camAway && Number.isFinite(camB0.worldTop) && Number.isFinite(camAway.worldTop) ? (camAway.worldTop - camB0.worldTop).toFixed(1) : "?"})`} | ` +
        `settle ok=${settleOk} camera retained at away=${retained ? "yes" : "NO — LOST (R1 regression)"} ` +
        `away(${fmtCam(camAway)}) back(${fmtCam(camBack)}) | ` +
        `planner@awayCamera=${dgNullOk ? "still offscreen (correct)" : `FALSE INTERSECTION dg=${JSON.stringify(dgBack.raw)}`} | ` +
        `fallback: atList=${fallbackAtListOk ? "actionable" : "NOT"} atAwayGraph=${fallbackOk ? "actionable" : "NOT"} | ` +
        `mode=${modeOk ? "consistent" : "WRONG"} ` +
        `focus back=${JSON.stringify(focusBack)} ${focusOk ? "(List button)" : "(NOT the List button)"}`);
      // RESTORE over the ACTUAL canvas — FRESH box (the away camera is
      // retained until this point).
      const cRestoreB = await canvasBox(page);
      if (!cRestoreB) {
        P("ana.away-restore", false, "fresh canvas box unavailable — restore SKIPPED (RED)");
      } else {
        await page.mouse.move(cRestoreB.left + cRestoreB.width / 2, cRestoreB.top + cRestoreB.height / 2);
        await sleep(SETTLE_MS);
        await page.mouse.wheel(0, -420);
        const rest = await waitUntil(async () => Array.isArray((await plannerDiag(page)).parsed), ACTIVATE_MS, 90);
        const settleRest = await settleCameraRead(page);
        const camRest = settleRest.cam;
        const restNear = !!(camB0 && camRest)
          && Number.isFinite(camB0.worldTop) && Number.isFinite(camRest.worldTop)
          && Math.abs(camRest.worldTop - camB0.worldTop) <= 8;
        P("ana.away-restore", rest.ok && settleRest.ok && restNear,
          `restore wheel over FRESH canvas box: planner intersects=${rest.ok ? "yes" : "NO"} ` +
          `settle ok=${settleRest.ok} camera back near top=${restNear ? "yes" : "NO"} ` +
          `(${fmtCam(camRest)} vs ${fmtCam(camB0)})`);
      }
    }
  }

  // --- FALLBACK (b): LIST view (tile hidden -> fallback actionable) ->
  // opens -> closes directly -> List back to the graph.
  await page.locator(LIST_SEL).first().click({ timeout: 3000 }).catch(() => {});
  const listOn = await waitUntil(async () => {
    const dg = await plannerDiag(page);
    const btn = await plantBtnFacts(page);
    return dg.raw === "null" && btn.actionable ? true : false;
  }, ACTIVATE_MS, 90);
  const preList = await closedNow();
  let listOk = listOn.ok && preList;
  let listDetail = `list view: __dfPlanner null + fallback actionable=${listOn.ok ? "yes" : listOn.error} ` +
    `previouslyClosed=${preList}`;
  if (listOn.ok) {
    await page.locator(PLANT_BTN_SEL).first().click({ timeout: 3000 });
    const oL = await waitUntil(async () => panelOpen(await plantFacts(page)), ACTIVATE_MS);
    const pfL = await plantFacts(page);
    listOk = listOk && oL.ok;
    listDetail += ` | fallback click in list: wrapper=${pfL.wrapper.visible} form=${pfL.form.visible} ` +
      `children=${pfL.childControls} ${oL.ok ? "" : oL.error}`;
    await ctx.shot(page, "ana-fallback-list");
    await page.locator(PLANT_BTN_SEL).first().click({ timeout: 3000 });
    const cL = await waitUntil(async () => !panelOpen(await plantFacts(page)), ACTIVATE_MS, 90);
    listOk = listOk && cL.ok;
    listDetail += ` | direct close=${cL.ok ? "yes" : "NO"}`;
  }
  P("ana.fallback-list", listOk, listDetail);
  await page.locator(LIST_SEL).first().click({ timeout: 3000 }).catch(() => {});
  const back = await waitUntil(async () => Array.isArray((await plannerDiag(page)).parsed), ACTIVATE_MS, 90);
  P("ana.back-to-graph", back.ok, `graph restored: __dfPlanner intersects again=${back.ok}`);
  ctx.phaseMs = Date.now() - t0;
}

// ---------------------------------------------------------------------------
// PHASE mobile: 390x844 touch — a REAL tap on the GL planner opens the
// panel (wrapper + form + children asserted); close via the List-toggle
// fallback path (never a hidden button).
// ---------------------------------------------------------------------------

async function mobileTap(page, ctx) {
  const P = (name, ok, detail) => ctx.step(name, ok, detail);
  const t0 = Date.now();
  const ready = await waitUntil(async () => {
    const box = await canvasBox(page);
    return box && box.width > 0 ? true : false;
  }, READY_MS, 150);
  if (!ready.ok) { P("mobile.ready", false, `canvas not ready: ${ready.error}`); return; }

  const dg = await plannerDiag(page);
  const box = await canvasBox(page);
  const ok4 = Array.isArray(dg.parsed) && dg.parsed.length === 4
    && dg.parsed[2] > 0 && dg.parsed[3] > 0
    && dg.parsed[0] < box.width && dg.parsed[0] + dg.parsed[2] > 0
    && dg.parsed[1] < box.height && dg.parsed[1] + dg.parsed[3] > 0;
  P("mobile.gl-diagnostic", ok4,
    `__dfPlanner=${JSON.stringify(dg.raw)} canvas=${box.width.toFixed(0)}x${box.height.toFixed(0)} ` +
    `(390x844 touch viewport)`);
  if (!ok4) return;

  const cx = box.left + dg.parsed[0] + dg.parsed[2] / 2;
  const cy = box.top + dg.parsed[1] + dg.parsed[3] / 2;
  const sel0 = await selectionIds(page);
  const folds0 = await foldsAttr(page);
  const pre = !panelOpen(await plantFacts(page));
  P("mobile.previously-closed", pre,
    `panel closed before tap: ${pre ? "yes" : "NO (RED)"}`);
  await page.touchscreen.tap(cx, cy);
  const opened = await waitUntil(async () => panelOpen(await plantFacts(page)), ACTIVATE_MS);
  const pf = await plantFacts(page);
  const sel1 = await selectionIds(page);
  const folds1 = await foldsAttr(page);
  const clean = JSON.stringify(sel1) === JSON.stringify(sel0) && folds1 === folds0;
  P("mobile.tap-opens", pre && opened.ok && clean,
    `tap(${cx.toFixed(1)},${cy.toFixed(1)}): wrapper=${pf.wrapper.visible} form=${pf.form.visible} ` +
    `children=${pf.childControls} ${opened.ok ? "" : opened.error} ` +
    `selection ${JSON.stringify(sel0)}->${JSON.stringify(sel1)} folds ${folds0}->${folds1}`);
  await ctx.shot(page, "mobile-tap-panel");
  const closed = await closePanelViaList(page);
  P("mobile.close-asserted", closed.ok && !panelOpen(await plantFacts(page)),
    `closed via List-toggle fallback: ${closed.ok ? "yes" : closed.error}`);
  ctx.phaseMs = Date.now() - t0;
}

// ---------------------------------------------------------------------------
// PHASE reader (rae): PERMISSIONS inspected for real. NO plant action from
// the same coordinates (a legitimate card hit at that point — rae has NO
// planner reservation — is recorded as context, never conflated with a
// leak) and NO keyboard access proven by Tab REACHABILITY ONLY — never
// blind Enter/Space after a Tab sweep (focus could sit on an arbitrary
// toolbar button or row and the keypress would act on THAT).
// ---------------------------------------------------------------------------

async function readerRae(page, ctx) {
  const P = (name, ok, detail) => ctx.step(name, ok, detail);
  const t0 = Date.now();
  const ready = await waitUntil(async () => {
    const box = await canvasBox(page);
    return box && box.width > 0 ? true : false;
  }, READY_MS, 150);
  if (!ready.ok) { P("rae.ready", false, `canvas not ready: ${ready.error}`); return; }

  // --- inspect the ACTUAL permission surfaces.
  const btn = await plantBtnFacts(page);
  const px = await proxyFacts(page);
  const dg = await plannerDiag(page);
  const acct = await demoAccount(page);
  const permOk = btn.exists && !btn.actionable && dg.raw === "null"
    && (!px.exists || px.hiddenAttr || px.displayNone || !px.visible);
  P("rae.permissions-inspected", permOk,
    `account=${JSON.stringify(acct)} open-plant actionable=${btn.actionable} ` +
    `(display=${btn.display ?? "?"} hiddenAttr=${btn.hiddenAttr}) ` +
    `__dfPlanner=${JSON.stringify(dg.raw)} proxy exists=${px.exists} ` +
    `hiddenAttr=${px.hiddenAttr ?? "?"} displayNone=${px.displayNone ?? "?"} visible=${px.visible ?? "?"} ` +
    `(reader: plant flow unavailable -> planner + fallback both inert)`);

  const sel0 = await selectionIds(page);
  const folds0 = await foldsAttr(page);

  // --- SAME coordinates as Ana's planner. rae has NO planner reservation,
  // so the point may legitimately cover a first-row card; the PERMISSION
  // assertion is that the PLANT action never fires (panel never opens,
  // folds unchanged). A legitimate card activation there is context.
  const c = ctx.anaPlannerCentre;
  if (!c) {
    P("rae.same-coords", false, "Ana planner centre unavailable — coordinate check SKIPPED (RED)");
  } else {
    const hitsR = await page.evaluate(() => {
      try { return JSON.parse(window.__dfHits ?? "[]"); } catch { return []; }
    });
    // rect test in canvas-CSS coords:
    const boxR = await canvasBox(page);
    const lx = boxR ? c.x - boxR.left : NaN;
    const ly = boxR ? c.y - boxR.top : NaN;
    const cardAtPoint = boxR ? hitsR.filter((h) => h && Number.isFinite(h.x)
      && lx >= h.x && lx <= h.x + h.w && ly >= h.y && ly <= h.y + h.h).map((h) => h.id) : [];
    await page.mouse.click(c.x, c.y);
    await sleep(700);
    const pf = await plantFacts(page);
    const panelLeak = panelOpen(pf);
    const folds1 = await foldsAttr(page);
    const sel1 = await selectionIds(page);
    const selUnchanged = JSON.stringify(sel1) === JSON.stringify(sel0);
    // Empty point -> selection must be untouched; card point -> a
    // legitimate activation is recorded, never counted as a leak.
    const inert = !panelLeak && folds1 === folds0
      && (cardAtPoint.length > 0 || selUnchanged);
    P("rae.same-coords", inert,
      `click at Ana planner coords (${c.x.toFixed(1)},${c.y.toFixed(1)}): ` +
      `panelOpen=${panelLeak ? "YES — PERMISSION LEAK (RED)" : "no"} ` +
      `folds ${folds0}->${folds1} cardAtPoint=${JSON.stringify(cardAtPoint).slice(0, 80)} ` +
      `selection ${JSON.stringify(sel0)}->${JSON.stringify(sel1)} ` +
      `${cardAtPoint.length > 0 ? "(card point: legitimate hit is context)" : "(empty point: selection required unchanged)"}`);
    await ctx.shot(page, "rae-noclick");
  }

  // --- KEYBOARD: Tab REACHABILITY only (Tab never activates — safe). The
  // proxy is hidden for the reader, so a real Tab sweep must NEVER land on
  // it. No blind Enter/Space afterwards.
  const tab = await tabToProxy(page, 60);
  const pf = await plantFacts(page);
  const inert = !tab.ok && !panelOpen(pf);
  P("rae.keyboard-inert", inert,
    `real Tab sweep (${tab.tabs} tabs): proxyFocused=${tab.ok ? `YES (${tab.tabs}) — LEAK (RED)` : "never"} ` +
    `panelOpen=${panelOpen(pf) ? "YES — LEAK (RED)" : "no"} ` +
    `(reachability only — no blind keypresses after the sweep)`);
  await ctx.shot(page, "rae-nokey");
  ctx.phaseMs = Date.now() - t0;
}

// ---------------------------------------------------------------------------
// orchestration — fail closed.
// ---------------------------------------------------------------------------

export async function runTreeAccess({ open, runDir, rootId }) {
  const t0 = Date.now();
  const steps = [];
  const facts = { module: TREE_ACCESS_MODULE, rootId: rootId ?? null };
  const screenshots = [];
  let shotN = 0;
  const ctx = {
    rootId,
    step(name, ok, detail) {
      steps.push({ name, ok: !!ok, detail: String(detail ?? "") });
    },
    async shot(page, name) {
      shotN += 1;
      const file = join(runDir, `tree-access-${String(shotN).padStart(2, "0")}-${name}.png`);
      try {
        await page.screenshot({ path: file });
        screenshots.push(file);
      } catch { /* screenshot failure must not mask the verdict */ }
    },
    saveBuf(name, buf) {
      shotN += 1;
      const file = join(runDir, `tree-access-${String(shotN).padStart(2, "0")}-${name}.png`);
      try {
        if (buf && buf.length) { writeFileSync(file, buf); screenshots.push(file); }
      } catch { /* ignore */ }
    },
    anaPlanner: null,
    anaPlannerCentre: null,
    baseline: null,
  };

  const finish = (ok, detail) => {
    facts.anaPlanner = ctx.anaPlanner;
    facts.anaPlannerCentre = ctx.anaPlannerCentre;
    facts.baseline = ctx.baseline;
    const report = {
      module: TREE_ACCESS_MODULE, ok: !!ok, detail, elapsedMs: Date.now() - t0,
      steps, facts, screenshots,
    };
    try {
      mkdirSync(runDir, { recursive: true });
      writeFileSync(join(runDir, "tree-access.json"), JSON.stringify(report, null, 2));
    } catch { /* JSON save failure is reported through the verdict only */ }
    return { ok: !!ok, detail };
  };

  try {
    mkdirSync(runDir, { recursive: true });

    // ---- Ana desktop.
    const page = await open();
    const readyWait = await waitUntil(async () => {
      const box = await canvasBox(page);
      return box && box.width > 0 ? true : false;
    }, READY_MS, 150);
    if (!readyWait.ok) {
      ctx.step("ana.ready", false, `desktop graph not ready: ${readyWait.error}`);
      return finish(false, ctx.steps.map((s) => `${s.name}:${s.ok ? "OK" : "RED"}(${s.detail})`).join(" | "));
    }
    await anaDesktop(page, ctx);

    // ---- Mobile touch.
    try {
      const mpage = await open({ mobile: true });
      await mobileTap(mpage, ctx);
    } catch (err) {
      ctx.step("mobile.phase", false, `mobile page fault: ${String(err?.message ?? err)}`);
    }

    // ---- Reader rae (permissions).
    try {
      const rpage = await open({ actor: "rae" });
      await readerRae(rpage, ctx);
    } catch (err) {
      ctx.step("rae.phase", false, `rae page fault: ${String(err?.message ?? err)}`);
    }

    const failed = steps.filter((s) => !s.ok);
    const detail = `${steps.length - failed.length}/${steps.length} steps OK` +
      (failed.length ? ` — RED: ${failed.map((s) => s.name).join(", ")}` : "") +
      ` | ${steps.map((s) => `${s.name}:${s.ok ? "OK" : "RED"}`).join(" ")}`;
    return finish(failed.length === 0, detail);
  } catch (err) {
    ctx.step("fatal", false, String(err?.message ?? err));
    return finish(false, `fatal fault — fail closed: ${String(err?.message ?? err)}`);
  }
}