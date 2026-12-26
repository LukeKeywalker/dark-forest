// M6 REAL-1 — REAL wheel/trackpad input battery on the ACTUAL connected
// Scala graph (worker L, [M6-REOPEN-REAL-20261225] REAL-1 assignment).
//
// OWNERSHIP / SCOPE
//   This module is L's: it owns NOTHING else in the checkout. It is a
//   LIBRARY called by the real driver (worker A's real-pairs flow):
//
//     import { checkRealWheel } from "./real-wheel.mjs";
//     const facts = await checkRealWheel({ page, outDir });
//
//   CONTRACT (coordinator assignment [M6-REOPEN-REAL-20261225]):
//   - checkRealWheel({ page, outDir }) runs on an ALREADY-CONNECTED real
//     Scala graph page (fresh desktop default configuration). It returns
//     { ok, assertions: [{name, ok, detail}], observations } and THROWS
//     when the page is not connected (connection-gate fail-closed).
//   - Every gesture is a REAL browser input (page.mouse.wheel with real
//     deltaX/deltaY, real pointer drags, real ctrl-wheel); every position
//     fact is MEASURED from the published camera probes
//     ([data-region="progressive"] data-camera-scale/x/y, data-world-top)
//     and the real per-frame pick rects (window.__dfHits). NO state is
//     forced, scripted or overridden anywhere.
//   - Direction contract (C-REAL-1, ForestCameraInput.onWheel — verified
//     against the source, NOT assumed): a POSITIVE deltaX (two fingers
//     right) moves the VIEWPORT right / the graph and cards LEFT
//     (offsetX decreases; card screen x decreases); negative reverses;
//     diagonal gestures pan BOTH axes; vertical keeps "wheel down reveals
//     content below" (worldTop increases); drag is grab-pan (content moves
//     WITH the pointer); ctrl-wheel (the trackpad-pinch path per
//     ForestCameraInput) is pointer-anchored zoom, factor exp(-deltaY*0.01),
//     the world point under the pointer stays fixed within <= 2 CSS px per
//     axis. Native two-finger TOUCH pinch is exercised on the mobile side
//     (motion.mjs case mobile-pinch-390x844); desktop cannot dispatch native
//     touch pinch without CDP touch emulation, which the real driver's
//     desktop context does not carry — ctrl-wheel IS the trackpad-pinch
//     semantics in the product itself.
//   - BOUNDS ARE ACCOUNTED FOR: pan is clamped by Camera.clampToContent
//     (the viewport anchor (-offsetX, -offsetY) stays inside the placed
//     graph extent, whose floor is world 0 on both axes — M6Window.bounds).
//     At the fresh-default identity camera the anchor sits exactly at the
//     floor, so a LEFT/UP wheel is legitimately clamped. The battery
//     therefore (a) PROBES both bounds clamps explicitly at identity, then
//     (b) runs a headroom-managed sequence (go d, come back d/2) that
//     guarantees REAL scroll movement in BOTH directions on every axis.
//     Anchor positions are recorded per step so a clamped step is visible
//     in the evidence, never masked.
//   - HEALTH: the connection gate (connection-gate.mjs) is fail-closed and
//     LATCHED. If the driver installed watchHealth(page, "rewrite") (the
//     real-pairs discipline), this module gates with requireHealthy at
//     pre/post phases and the IRREVERSIBLE firstFailure latch fails the
//     run. A standalone page without the watcher falls back to the exact
//     DOM connection facts (attr "connected" + visible text "Live"; refusal
//     text never ok) — same fail-closed semantics. On ANY failure a fresh
//     diagnostic screenshot is captured BEFORE outDir is written (the
//     diagnostic latch is never skipped).
//   - EVIDENCE (W REAL-2 strict): outDir must ALREADY exist as a PRIVATE
//     (no group/other permission bits), SYMLINK-FREE (realpath === path)
//     directory under <repo>/target/verification. This module writes
//     EXACTLY two files there, both with the wx (O_CREAT|O_EXCL) flag —
//     never an overwrite, never a reuse: real-wheel.json (assertions +
//     observations + failure facts + input pins) and, on failure,
//     diagnostic-real-wheel.png. Nothing else is created, deleted or
//     modified; a stale real-wheel.json refuses the run (harness fault).
//   - CONTINUOUS SCALING (W REAL-2): after the wheel battery and BEFORE
//     the final identity restore, the individual SELECTED newest root is
//     sampled under REAL pointer-anchored ctrl-wheel zoom-out at several
//     NON-discrete intermediate scales crossing 0.9 and 0.6. Every
//     measured sample verifies: card world size h.w/h.h over the measured
//     camera scale = 300/105 (±1), variant === 3, the EXACT same baked
//     `.lines` (never missing) including the @ana owner line, the
//     Finished status, the Reading activity and the title (inspector
//     heading, exact-or-deliberate-prefix), and the zoom anchor held
//     (<= 2 CSS px). Selection is a REAL card click (A's GL-hit-click
//     discipline); the inspector auto-open resize is accounted for (the
//     canvas box is re-measured before anything is judged); the whole
//     block is bounded under 12s. No state is ever written.
//
// STATIC-ONLY authoring round (W REAL-1 + W REAL-2): no build/check/test
// execution here; the first live run belongs to the coordinator's
// exclusive M6-real slot.

import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";
import { requireHealthy } from "./connection-gate.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(HERE, "../..");

/** Input pin for the evidence payload (manifest discipline; bounded). */
function sha256File(rel) {
  try {
    return crypto.createHash("sha256")
      .update(fs.readFileSync(path.join(REPO_ROOT, rel))).digest("hex");
  } catch { return null; }
}

// Tolerances (documented, never relaxed mid-run):
//   PAN_TOLERANCE_PX — measured card displacement may differ from the exact
//     camera-model prediction by DOM/float rounding only (the camera math
//     is exact; reduced-motion contexts snap).
//   ANCHOR_BUDGET_PX — the e2e `window`-case anchor budget (<= 2 CSS px).
//   STILL_EPS — "no movement" bound for the explicit bounds-clamp probes
//     (clamp is exact; only serialization noise is tolerated).
const PAN_TOLERANCE_PX = 2.5;
const ANCHOR_BUDGET_PX = 2;
const STILL_EPS = 1e-6;

// ---------------------------------------------------------------- helpers

/** The PUBLISHED camera (contract §10 rendered probes on the progressive
 *  region). Exact live state — never a guess. */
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
      stage: region.getAttribute("data-stage"),
      motion: region.getAttribute("data-motion"),
      zoomLevel: document.querySelector("#zoom-level")?.textContent?.trim() ?? null,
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

/** The published per-frame pick rects (CSS px relative to the canvas). */
async function hitsSnapshot(page) {
  return page.evaluate(() => {
    let hits = null;
    try { hits = JSON.parse(window.__dfHits ?? "null"); } catch { hits = null; }
    return Array.isArray(hits) ? hits : null;
  });
}

/** Bounded poll until __dfHits is a non-empty array (the scene published
 *  at least one card). Throws on timeout — the graph is not measurable. */
async function waitForHits(page, { timeoutMs = 15000, pollMs = 250 } = {}) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    const hits = await hitsSnapshot(page);
    if (Array.isArray(hits) && hits.length > 0) return hits;
    if (Date.now() > deadline) {
      throw new Error(`__dfHits did not publish any card rect within ${timeoutMs}ms`);
    }
    await page.waitForTimeout(pollMs);
  }
}

/** Pick a REAL gesture point that is NOT covered by any overlay (the plant
 *  dock mounts at the viewport top and must never receive gesture events):
 *  document.elementFromPoint must resolve to the progressive canvas itself.
 *  Tries `preferred` first, then a bounded row-major scan inside `rect`
 *  (canvas-local hit rect) or inside the whole canvas. */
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

/** The published camera inverse/forward (exact float math, mirroring core
 *  Camera.worldAt / Camera.screenOf), in canvas-local CSS px:
 *    world  = (screenLocal / scale) - offset
 *    screen = (world + offset) * scale */
function pageToWorld(cam, localX, localY) {
  return { x: localX / cam.scale - cam.offsetX, y: localY / cam.scale - cam.offsetY };
}
function worldToPage(cam, worldX, worldY) {
  return { x: (worldX + cam.offsetX) * cam.scale, y: (worldY + cam.offsetY) * cam.scale };
}

/** Selected ids through the app's OWN state (never forced). */
async function selectionIds(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")]
      .filter((el) => el.getAttribute("data-selected") === "true")
      .map((el) => el.getAttribute("data-m2-id")));
}

/** Common-card displacement between two __dfHits snapshots: pan is a RIGID
 *  translation, so every card present in both snapshots must move by the
 *  same delta. Cards that leave the visible band drop out of __dfHits —
 *  the intersection is the measurable set (never a forced re-mount). */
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

/** Exact connection facts: the latched watcher snapshot when the driver
 *  installed it, plus the raw DOM state (the refusal probe is the visible
 *  [data-connection] DIV text — never [data-notice]). */
async function connectionFacts(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-connection]");
    const snap = window.__dfHealthWatch ? window.__dfHealthWatch.snapshot() : null;
    return {
      watched: !!(snap && snap.watched && snap.side === "rewrite"),
      dom: el ? {
        attr: el.getAttribute("data-connection"),
        text: (el.textContent ?? "").trim(),
      } : null,
      watcher: snap ? {
        everReady: snap.everReady,
        firstFailure: snap.firstFailure,
        current: snap.current,
      } : null,
    };
  });
}

/** Fail-closed connection gate for this module. With the driver's watcher
 *  installed (real-pairs discipline) the HARD requireHealthy runs — the
 *  irreversible firstFailure latch and the transport backstop are honored.
 *  Without a watcher the exact DOM facts carry the same semantics. Throws
 *  on anything but a healthy connected state (the assignment: "throw on no
 *  connection"). */
async function requireConnected(page, phase) {
  const facts = await connectionFacts(page);
  if (facts.watched) {
    await requireHealthy(page, "rewrite", `real-wheel-${phase}`); // throws unhealthy
    return facts;
  }
  const dom = facts.dom;
  const ok = !!dom && dom.attr === "connected" && dom.text === "Live"
    && !/refused|badRequest/i.test(dom.text);
  if (!ok) {
    const err = new Error(`real-wheel connection gate (${phase}): not connected — ${JSON.stringify(facts)}`);
    err.health = { ok: false, phase, detail: JSON.stringify(facts) };
    throw err;
  }
  return facts;
}

// ------------------------------------------------------------- battery

/**
 * One measured pan step: real gesture -> settled camera + published hits.
 * `gesture` is { kind: "wheel" | "drag", dx, dy } (CSS px; wheel deltas are
 * the REAL deltaX/deltaY the app receives). `expect` is the exact camera-
 * model prediction { cardDx, cardDy } (screen px — pan is a rigid
 * translation, so card displacement == the input delta at ANY scale).
 * Returns the step record; assertions are pushed through `record`.
 */
async function runPanStep(page, h, name, gesture, expect, { selBefore = null } = {}) {
  const rec = { name, gesture, expect };
  h.obs(name, rec);
  const cam0 = await settleCamera(page);
  const hits0 = await hitsSnapshot(page);
  if (!Array.isArray(hits0) || hits0.length === 0) {
    h.record(`${name}:hits-published`, false, `no __dfHits before the gesture (count=${hits0?.length ?? "null"})`);
    return rec;
  }
  const anchor0 = { x: -cam0.offsetX, y: -cam0.offsetY };

  if (gesture.kind === "wheel") {
    // The wheel event must target the REAL canvas (the handler is region-
    // scoped): move to the measured unobstructed point first.
    await page.mouse.move(h.gesturePoint.x, h.gesturePoint.y);
    await page.mouse.wheel(gesture.dx, gesture.dy);
  } else {
    // Grab-pan drag: pointer-down ARMS, the threshold turns it into a drag;
    // steps exceed the 4px threshold; capture keeps the pan alive.
    const box = await canvasBox(page);
    const start = h.gesturePoint;
    const endX = Math.min(Math.max(start.x + gesture.dx, box.x + 8), box.x + box.width - 8);
    const endY = Math.min(Math.max(start.y + gesture.dy, box.y + 8), box.y + box.height - 8);
    rec.actualPointerDelta = { dx: endX - start.x, dy: endY - start.y };
    expect = {
      cardDx: rec.actualPointerDelta.dx,
      cardDy: rec.actualPointerDelta.dy,
    };
    rec.expect = expect; // evidence must carry the REAL adjusted expectation
    rec.expectAdjustedToActualPointer = true;
    await page.mouse.move(start.x, start.y);
    await page.mouse.down();
    await page.mouse.move(endX, endY, { steps: 6 });
    await page.mouse.up();
  }

  const cam1 = await settleCamera(page);
  const hits1 = await hitsSnapshot(page);
  const anchor1 = { x: -cam1.offsetX, y: -cam1.offsetY };
  rec.cameraBefore = cam0;
  rec.cameraAfter = cam1;
  rec.anchorBefore = anchor0;
  rec.anchorAfter = anchor1;

  const dOffsetX = cam1.offsetX - cam0.offsetX;
  const dOffsetY = cam1.offsetY - cam0.offsetY;
  const dWorldTop = cam1.worldTop - cam0.worldTop;
  rec.dOffset = { x: dOffsetX, y: dOffsetY };
  rec.dWorldTop = dWorldTop;

  // --- card displacement (MEASURED real __dfHits positions) --------------
  const disp = commonCardDisplacement(hits0, hits1);
  rec.displacement = disp;
  if (!disp || disp.count < 2) {
    h.record(`${name}:measurable-cards`, false,
      `common visible cards=${disp?.count ?? "null"} (need >= 2; hits ${hits0.length} -> ${hits1?.length ?? "null"})`);
    return rec;
  }
  const clampProbe = expect.cardDx === 0 && expect.cardDy === 0;
  if (clampProbe) {
    // Explicit bounds probe: the anchor sits at the content floor (world 0
    // on both axes), so the clamp must hold EXACTLY — no movement anywhere.
    const still = Math.abs(dOffsetX) <= STILL_EPS && Math.abs(dOffsetY) <= STILL_EPS
      && Math.abs(disp.dx) <= STILL_EPS && Math.abs(disp.dy) <= STILL_EPS
      && disp.spreadX <= STILL_EPS && disp.spreadY <= STILL_EPS;
    h.record(`${name}:bounds-clamp-holds`, still,
      `anchor ${JSON.stringify(anchor0)} -> ${JSON.stringify(anchor1)}; dOffset=${JSON.stringify(rec.dOffset)}; card d=(${disp.dx}, ${disp.dy})`);
    return rec;
  }
  const dxOk = Math.abs(disp.dx - expect.cardDx) <= PAN_TOLERANCE_PX;
  const dyOk = Math.abs(disp.dy - expect.cardDy) <= PAN_TOLERANCE_PX;
  const dirXOk = expect.cardDx === 0 ? Math.abs(disp.dx) <= STILL_EPS : Math.sign(disp.dx) === Math.sign(expect.cardDx) && Math.abs(disp.dx) > STILL_EPS;
  const dirYOk = expect.cardDy === 0 ? Math.abs(disp.dy) <= STILL_EPS : Math.sign(disp.dy) === Math.sign(expect.cardDy) && Math.abs(disp.dy) > STILL_EPS;
  h.record(`${name}:cards-move-as-predicted`, dxOk && dyOk,
    `measured card d=(${disp.dx.toFixed(3)}, ${disp.dy.toFixed(3)}) expected (${expect.cardDx}, ${expect.cardDy}) tol ${PAN_TOLERANCE_PX}px; common=${disp.count}`);
  h.record(`${name}:card-direction`, dirXOk && dirYOk,
    `sign check: measured (${Math.sign(disp.dx)}, ${Math.sign(disp.dy)}) expected (${Math.sign(expect.cardDx)}, ${Math.sign(expect.cardDy)})`);
  const rigid = disp.spreadX <= PAN_TOLERANCE_PX && disp.spreadY <= PAN_TOLERANCE_PX;
  h.record(`${name}:rigid-translation`, rigid,
    `per-card spread=(${disp.spreadX.toFixed(3)}, ${disp.spreadY.toFixed(3)}) over ${disp.count} cards`);

  // --- camera cross-check (published state, exact model) ------------------
  const expOffsetX = expect.cardDx / cam0.scale;
  const expOffsetY = expect.cardDy / cam0.scale;
  h.record(`${name}:camera-offset-matches-model`,
    Math.abs(dOffsetX - expOffsetX) <= PAN_TOLERANCE_PX / cam0.scale
    && Math.abs(dOffsetY - expOffsetY) <= PAN_TOLERANCE_PX / cam0.scale,
    `dOffset=(${dOffsetX.toFixed(4)}, ${dOffsetY.toFixed(4)}) expected (${expOffsetX.toFixed(4)}, ${expOffsetY.toFixed(4)}) at scale ${cam0.scale}`);
  h.record(`${name}:world-top-consistent`, Math.abs(dWorldTop + dOffsetY) <= STILL_EPS,
    `dWorldTop=${dWorldTop} vs -dOffsetY=${-dOffsetY}`);

  // --- selection never changes from a pan (real-state discipline) ---------
  if (selBefore !== null) {
    const selAfter = await selectionIds(page);
    rec.selectionAfter = selAfter;
    const same = selAfter.length === selBefore.length
      && selBefore.every((id) => selAfter.includes(id));
    h.record(`${name}:selection-unchanged`, same,
      `selected before=[${selBefore.join(",")}] after=[${selAfter.join(",")}] (a pan/drag must never select)`);
  }
  return rec;
}

/** Ctrl-wheel (trackpad-pinch path) pointer-anchored zoom against the
 *  published camera inverse AND the real __dfHits pick rect. */
async function runAnchorStep(page, h) {
  const name = "ctrl-wheel-anchor";
  const rec = { name };
  h.obs(name, rec);
  const box = await canvasBox(page);
  // A STABLE real card rect (bounded poll: two consecutive identical
  // snapshots), fully inside the canvas — never a forced hit.
  let stable = null;
  let lastJson = null;
  const deadline = Date.now() + 15000;
  for (;;) {
    const hits = await hitsSnapshot(page);
    // Hit rects are CANVAS-LOCAL CSS px: fully visible == inside the
    // canvas box (0..width, 0..height).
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
  if (!stable) {
    h.record(`${name}:stable-card-found`, false,
      "no stable fully-visible __dfHits card rect within 15s");
    return rec;
  }
  h.record(`${name}:stable-card-found`, true, JSON.stringify(stable));
  rec.hitBefore = stable;
  // Hit rects are CANVAS-LOCAL; client coordinates add the canvas box
  // origin (preferred point + later containment check).
  const pick = await pickGesturePoint(page, box, {
    rect: { x: stable.x, y: stable.y, w: stable.w, h: stable.h },
    preferred: { x: box.x + stable.x + stable.w / 2, y: box.y + stable.y + stable.h / 2 },
  });
  if (!pick.point) {
    h.record(`${name}:point-unobstructed`, false,
      `no unobstructed point inside the card rect: obstruction=${pick.obstruction}`);
    return rec;
  }
  rec.anchorClient = pick.point;
  const cam0 = await settleCamera(page);
  const local0 = { x: pick.point.x - box.x, y: pick.point.y - box.y };
  const world = pageToWorld(cam0, local0.x, local0.y);
  rec.worldAnchor = world;
  rec.cameraBefore = cam0;
  await page.mouse.move(pick.point.x, pick.point.y);
  await page.keyboard.down("Control");
  await page.mouse.wheel(0, -30); // factor exp(0.3) ~= 1.3499 (zoom in)
  await page.keyboard.up("Control");
  const cam1 = await settleCamera(page);
  rec.cameraAfter = cam1;
  const scaleRatio = cam1.scale / cam0.scale;
  rec.scaleRatio = scaleRatio;
  h.record(`${name}:zooms-in`, cam1.scale > cam0.scale && scaleRatio > 1.2 && scaleRatio < 1.5,
    `scale ${cam0.scale} -> ${cam1.scale} (ratio ${scaleRatio.toFixed(4)}; expected exp(0.3) ~= 1.3499)`);
  // worldToPage yields CANVAS-LOCAL screen px; the pointer is CLIENT —
  // add the canvas box origin before comparing (same discipline as
  // motion.mjs case 5).
  const localAfter = worldToPage(cam1, world.x, world.y);
  const predicted = { x: box.x + localAfter.x, y: box.y + localAfter.y };
  const offX = Math.abs(predicted.x - pick.point.x);
  const offY = Math.abs(predicted.y - pick.point.y);
  rec.predictedClient = predicted;
  rec.offsetPx = { x: offX, y: offY };
  h.record(`${name}:anchor-x-within-2px`, offX <= ANCHOR_BUDGET_PX,
    `predicted ${predicted.x.toFixed(4)} vs pointer ${pick.point.x} (offset ${offX.toFixed(4)} px)`);
  h.record(`${name}:anchor-y-within-2px`, offY <= ANCHOR_BUDGET_PX,
    `predicted ${predicted.y.toFixed(4)} vs pointer ${pick.point.y} (offset ${offY.toFixed(4)} px)`);
  // Independent pick-rect cross-check: the SAME card must still contain the
  // pointer after the anchored zoom (exact by construction; budget = DOM
  // rounding only).
  const hits1 = await hitsSnapshot(page);
  const after = (Array.isArray(hits1) ? hits1 : []).find((c) => c && c.id === stable.id);
  rec.hitAfter = after ?? null;
  if (!after) {
    h.record(`${name}:card-still-published`, false,
      `card ${stable.id} left __dfHits after the zoom (count=${hits1?.length ?? "null"})`);
    return rec;
  }
  const inside = pick.point.x >= box.x + after.x - ANCHOR_BUDGET_PX
    && pick.point.x <= box.x + after.x + after.w + ANCHOR_BUDGET_PX
    && pick.point.y >= box.y + after.y - ANCHOR_BUDGET_PX
    && pick.point.y <= box.y + after.y + after.h + ANCHOR_BUDGET_PX;
  h.record(`${name}:pick-rect-still-contains-pointer`, inside,
    `hitAfter=${JSON.stringify(after)} pointer=${JSON.stringify(pick.point)} (canvas-local rect, __dfHits)`);
  return rec;
}

/** W REAL-2 — CONTINUOUS SCALING EVIDENCE on the individual SELECTED
 *  newest root. Runs after the wheel battery and BEFORE the final identity
 *  restore:
 *    1. returns to the EXACT identity via the REAL [data-action="zoom-reset"]
 *       control (r3: the anchor-step zoom moved the viewport anchor —
 *       zoomAt keeps the world point under the POINTER fixed, not the
 *       viewport top-left — so a fixed wheel delta cannot land the floor;
 *       the reset control is deterministic, like the battery's exit block)
 *       so the newest root — the first visible slot — is on screen;
 *    2. identifies the newest root WITHOUT the fixture: the fixture's ONLY
 *       grounded claim is the selected newest root owned by "ana", so the
 *       claimed card is the one whose baked title band carries the "@ana"
 *       owner line; cross-checked as the TOPMOST canvas: card (newest =
 *       first visible slot), never assumed;
 *    3. selects it with a REAL card click (A's GL-hit-click discipline —
 *       mouse.click at an unobstructed point of the published pick rect)
 *       and waits for the app's OWN published selection + inspector
 *       heading. No state is written anywhere.
 *    4. accounts for the inspector auto-open RESIZE (selection ALWAYS
 *       opens the inspector column -> the canvas is resized via the
 *       ResizeObserver): the canvas box is re-measured and the card hit
 *       re-stabilized before anything is judged;
 *    5. zooms OUT with REAL pointer-anchored ctrl-wheel events at ADAPTIVE
 *       deltas — each deltaY is computed from the MEASURED current scale
 *       (never a fixed step) — toward several NON-discrete intermediate
 *       target scales (each >= 0.012 off any 0.05 grid) crossing 0.9 and
 *       0.6, sampling EVERY step. The lowest target keeps a >= 0.027
 *       margin above the Full->Compact stage transition (scale < 0.55,
 *       ZoomStage.FullToCompactBelow) and every sample's published
 *       data-stage is asserted to stay "full".
 *  Every measured sample verifies: h.w/measured scale = 300 ± 1 and
 *  h.h/measured scale = 105 ± 1 (the ONE composition scales as a unit —
 *  C-REAL-1/C-REAL-2); variant === 3 exactly; the EXACT same baked
 *  `.lines` as the first sample (never missing, never re-baked/dropped
 *  mid-zoom) including "@ana" (owner), "Finished" (status), "Reading"
 *  (activity) and the title (inspector heading: exact or deliberate
 *  truncated prefix — the same headingMatch semantics as real-proofs);
 *  and the anchor held (world-under-pointer -> same canvas-local point
 *  <= 2 CSS px; pointer inside the published pick rect). Aggregate
 *  proofs: >= 6 fully measured samples (nonvacuous), pairwise-distinct
 *  scales off any 0.05 grid (non-discrete), crossings of 0.9 AND 0.6 on
 *  both sides, block duration < 12s. The block leaves camera + selection
 *  for the final identity restore that follows it. */
async function runContinuousScaling(page, h) {
  const name = "continuous-scaling";
  const rec = { name, samples: [] };
  h.obs(name, rec);
  const t0 = Date.now();
  let box = await canvasBox(page);

  // ---- (1) deterministic identity via the REAL reset control -------------
  // r3 lesson: the anchor-step zoom moved the viewport anchor (zoomAt keeps
  // the world point under the POINTER fixed, NOT the viewport top-left), so
  // a fixed wheel delta cannot land the anchor on the content floor. The
  // REAL [data-action="zoom-reset"] control returns the camera to the exact
  // identity (scale 1, anchor (0,0) = the bounds floor) — the same control
  // the battery's exit block uses. Deterministic, real, no state writes.
  const resetBtn = page.locator('[data-action="zoom-reset"]');
  const resetVisible = await resetBtn.isVisible().catch(() => false);
  if (resetVisible) {
    await resetBtn.click();
  }
  const camReset = await settleCamera(page);
  rec.cameraAfterReset = camReset;
  const atIdentity = Math.abs(camReset.scale - 1) < 1e-9
    && Math.abs(camReset.offsetX) < 1e-9
    && Math.abs(camReset.offsetY) < 1e-9;
  h.record(`${name}:reset-to-identity`, resetVisible && atIdentity,
    `reset control visible=${resetVisible}; camera scale=${camReset.scale} x=${camReset.offsetX} y=${camReset.offsetY} stage=${camReset.stage} (REAL zoom-reset control — deterministic floor for the block)`);
  if (!resetVisible || !atIdentity) return rec;

  // ---- (1b) hits contract: graph-mode publication carries lines+variant --
  // The block samples the baked text lines and the scene variant. If the
  // page published only id/x/y/w/h (the legacy compact path), fail CLEARLY
  // here instead of misattributing it to discovery.
  const contractHits = await hitsSnapshot(page);
  const contractArr = Array.isArray(contractHits) ? contractHits : [];
  const withLines = contractArr.filter((c) => c && Array.isArray(c.lines)).length;
  const withVariant = contractArr.filter((c) => c && typeof c.variant === "number").length;
  h.record(`${name}:hits-contract-lines-variant`,
    contractArr.length > 0 && withLines === contractArr.length && withVariant === contractArr.length,
    `${contractArr.length} published hits; carrying lines=${withLines}, variant=${withVariant} (the graph-mode __dfHits contract: id/x/y/w/h + lines/meter/variant — not only x/y/w/h)`);
  if (contractArr.length === 0 || withLines < contractArr.length
    || withVariant < contractArr.length) return rec;

  // ---- (2) identify the newest root WITHOUT the fixture -----------------
  // Stable (two consecutive identical snapshots), fully visible, the ONLY
  // @ana-claimed canvas: card. Roots are canvas:<uuid> ids; the newest
  // root is the FIRST VISIBLE slot (topmost among canvas: cards).
  let oakHit = null;
  let canvasRoots = [];
  let lastJson = null;
  const discDeadline = Date.now() + 10000;
  for (;;) {
    const hits = await hitsSnapshot(page);
    const arr = Array.isArray(hits) ? hits : [];
    canvasRoots = arr
      .filter((c) => c && typeof c.id === "string" && c.id.startsWith("canvas:"))
      .map((c) => ({ id: c.id, y: c.y }));
    const candidate = arr.find((c) =>
      c && typeof c.id === "string" && c.id.startsWith("canvas:")
      && Array.isArray(c.lines)
      && c.lines.some((l) => typeof l === "string" && l.includes("@ana"))
      && Number.isFinite(c.x) && Number.isFinite(c.y)
      && c.w > 4 && c.h > 4
      && c.x >= 0 && c.y >= 0
      && c.x + c.w <= box.width && c.y + c.h <= box.height);
    const json = candidate ? JSON.stringify(candidate) : null;
    if (json && json === lastJson) { oakHit = candidate; break; }
    lastJson = json;
    if (Date.now() > discDeadline) break;
    await page.waitForTimeout(250);
  }
  h.record(`${name}:newest-root-found`, !!oakHit,
    oakHit
      ? `id=${oakHit.id} hit=${JSON.stringify({ x: oakHit.x, y: oakHit.y, w: oakHit.w, h: oakHit.h })} lines=${Array.isArray(oakHit.lines) ? oakHit.lines.length : 0} (the ONLY @ana-claimed canvas: card, stable, fully visible)`
      : "no stable fully-visible @ana-claimed canvas: card within 10s (the newest root is the fixture's single claimed node)");
  if (!oakHit) return rec;
  rec.newestRoot = {
    id: oakHit.id,
    hit: { x: oakHit.x, y: oakHit.y, w: oakHit.w, h: oakHit.h },
  };
  const rootMinY = canvasRoots.length ? Math.min(...canvasRoots.map((c) => c.y)) : null;
  const isTopmost = rootMinY !== null && Math.abs(oakHit.y - rootMinY) <= 1;
  rec.canvasRootsVisible = canvasRoots;
  h.record(`${name}:newest-root-is-first-visible-slot`, isTopmost,
    `oak y=${oakHit.y} minCanvasY=${rootMinY} (${canvasRoots.length} canvas: cards visible; newest root = first visible slot)`);

  // ---- (3) REAL click to select (A's GL-hit-click discipline) -----------
  const pick = await pickGesturePoint(page, box, {
    rect: { x: oakHit.x, y: oakHit.y, w: oakHit.w, h: oakHit.h },
    preferred: { x: box.x + oakHit.x + oakHit.w / 2, y: box.y + oakHit.y + oakHit.h / 2 },
  });
  h.record(`${name}:click-point-unobstructed`, !!pick.point,
    pick.point ? JSON.stringify(pick.point) : `obstruction=${pick.obstruction}`);
  if (!pick.point) return rec;
  rec.clickPoint = pick.point;
  await page.mouse.click(pick.point.x, pick.point.y);

  // Selection through the app's OWN published state (bounded).
  let selIds = [];
  const selDeadline = Date.now() + 6000;
  for (;;) {
    selIds = await selectionIds(page);
    if (selIds.includes(oakHit.id)) break;
    if (Date.now() > selDeadline) break;
    await page.waitForTimeout(150);
  }
  const selected = selIds.includes(oakHit.id);
  h.record(`${name}:newest-root-selected`, selected,
    `selection=[${selIds.join(",")}] target=${oakHit.id} (REAL card click; app-published state only)`);
  // Inspector heading = the title source. The selection ALWAYS opens the
  // inspector column (ForestApp B11 policy: intentional actions open it).
  let heading = null;
  const headDeadline = Date.now() + 4000;
  for (;;) {
    heading = await page.evaluate(() => {
      const el = document.querySelector('[data-focus="run-heading"]')
        ?? document.querySelector(".m6-run-heading");
      return (el?.textContent ?? "").trim() || null;
    });
    if (heading) break;
    if (Date.now() > headDeadline) break;
    await page.waitForTimeout(150);
  }
  rec.heading = heading;
  h.record(`${name}:inspector-heading-present`, !!heading,
    `heading=${JSON.stringify(heading)} ([data-focus="run-heading"] / .m6-run-heading)`);
  if (!selected || !heading) return rec;

  // ---- (4) the inspector auto-open RESIZE: re-measure, re-stabilize -----
  // Hit rects are canvas-local, but the canvas box and the visibility band
  // changed: everything below is measured on the FRESH geometry.
  let oakAfterResize = null;
  let resizeLastJson = null;
  const rsDeadline = Date.now() + 8000;
  for (;;) {
    const hits = await hitsSnapshot(page);
    const hit = (Array.isArray(hits) ? hits : []).find((c) => c && c.id === oakHit.id);
    const json = hit ? JSON.stringify(hit) : null;
    if (json && json === resizeLastJson) { oakAfterResize = hit; break; }
    resizeLastJson = json;
    if (Date.now() > rsDeadline) break;
    await page.waitForTimeout(200);
  }
  box = await canvasBox(page);
  const camZoom0 = await settleCamera(page);
  rec.cameraBeforeZoom = camZoom0;
  rec.boxAfterResize = box;
  const freshVisible = !!oakAfterResize
    && oakAfterResize.x >= 0 && oakAfterResize.y >= 0
    && oakAfterResize.x + oakAfterResize.w <= box.width
    && oakAfterResize.y + oakAfterResize.h <= box.height;
  h.record(`${name}:card-stable-visible-after-resize`, freshVisible,
    oakAfterResize
      ? `hit=${JSON.stringify({ x: oakAfterResize.x, y: oakAfterResize.y, w: oakAfterResize.w, h: oakAfterResize.h })} box=${JSON.stringify(box)}`
      : `card ${oakHit.id} left __dfHits within 8s of the resize`);
  if (!freshVisible) return rec;

  // ---- (5) anchor from the FRESH state (exact camera inverse) -----------
  const localPointer = { x: pick.point.x - box.x, y: pick.point.y - box.y };
  const worldAnchor = pageToWorld(camZoom0, localPointer.x, localPointer.y);
  rec.worldAnchor = worldAnchor;
  rec.localPointer = localPointer;

  // ---- (6) ADAPTIVE real ctrl-wheel zoom-out sampling -------------------
  // Target scales: NON-discrete intermediates crossing 0.9 and 0.6. The
  // per-step deltaY is COMPUTED from the MEASURED current scale (never a
  // fixed step); every property is asserted on MEASURED values. Bounded:
  // stepping stops after 9.5s (the duration assertion stays honest).
  // Lowest target 0.58: landing error <= 0.5% keeps every sample >= 0.577 —
  // a >= 0.027 margin above the Full->Compact transition (scale < 0.55).
  const targets = [0.97, 0.863, 0.781, 0.712, 0.663, 0.612, 0.58];
  let current = camZoom0.scale;
  let baselineLines = null;
  const bad = { size: [], variant: [], lines: [], anchor: [], missing: [] };
  for (let i = 0; i < targets.length; i++) {
    if (Date.now() - t0 > 9500) { rec.truncatedAfterStep = i; break; }
    const target = targets[i];
    if (!Number.isFinite(current) || current <= 0) { bad.missing.push(i); break; }
    const dy = Math.round(-Math.log(target / current) / 0.01); // zoom-out: dy > 0
    await page.mouse.move(pick.point.x, pick.point.y);
    await page.keyboard.down("Control");
    await page.mouse.wheel(0, dy);
    await page.keyboard.up("Control");
    const cam = await settleCamera(page, { timeoutMs: 3000 });
    current = cam.scale;
    const hits = await hitsSnapshot(page);
    const hit = (Array.isArray(hits) ? hits : []).find((c) => c && c.id === oakHit.id);
    const sample = { i, targetScale: target, deltaY: dy, scale: cam.scale, stage: cam.stage };
    rec.samples.push(sample);
    if (!hit) {
      bad.missing.push(i);
      sample.cardMissing = true;
      continue;
    }
    sample.worldW = hit.w / cam.scale;
    sample.worldH = hit.h / cam.scale;
    sample.variant = hit.variant ?? null;
    const lines = Array.isArray(hit.lines) ? hit.lines : null;
    sample.linesCount = lines ? lines.length : 0;
    if (baselineLines === null) baselineLines = lines;
    sample.linesEqual = !!lines && !!baselineLines
      && JSON.stringify(lines) === JSON.stringify(baselineLines);
    const predLocal = worldToPage(cam, worldAnchor.x, worldAnchor.y);
    sample.anchorOffsetPx = {
      x: Math.abs(predLocal.x - localPointer.x),
      y: Math.abs(predLocal.y - localPointer.y),
    };
    sample.pointerInside = pick.point.x >= box.x + hit.x - ANCHOR_BUDGET_PX
      && pick.point.x <= box.x + hit.x + hit.w + ANCHOR_BUDGET_PX
      && pick.point.y >= box.y + hit.y - ANCHOR_BUDGET_PX
      && pick.point.y <= box.y + hit.y + hit.h + ANCHOR_BUDGET_PX;
    if (Math.abs(sample.worldW - 300) > 1 || Math.abs(sample.worldH - 105) > 1) bad.size.push(i);
    if (sample.variant !== 3) bad.variant.push(i);
    if (!lines || lines.length === 0 || !sample.linesEqual) bad.lines.push(i);
    if (sample.anchorOffsetPx.x > ANCHOR_BUDGET_PX
      || sample.anchorOffsetPx.y > ANCHOR_BUDGET_PX
      || !sample.pointerInside) bad.anchor.push(i);
  }

  // ---- aggregate proofs (MEASURED, nonvacuous) --------------------------
  rec.baselineLines = baselineLines; // W REAL-4: the prior stable hit's lines
  const measured = rec.samples.length >= 6 && bad.missing.length === 0;
  h.record(`${name}:samples-collected`, measured,
    `${rec.samples.length}/${targets.length} samples fully measured`
    + `${bad.missing.length ? `; missing steps [${bad.missing.join(",")}]` : ""}`
    + `${rec.truncatedAfterStep !== undefined ? `; time-guard truncated at step ${rec.truncatedAfterStep}` : ""}`);
  h.record(`${name}:card-world-size-300x105`, measured && bad.size.length === 0,
    `every sample: h.w/scale=300±1 AND h.h/scale=105±1 (bad steps [${bad.size.join(",")}]); measured scales=[${rec.samples.map((s) => Number(s.scale).toFixed(4)).join(", ")}]`);
  h.record(`${name}:variant-3-constant`, measured && bad.variant.length === 0,
    `every sample: variant === 3 exactly (bad steps [${bad.variant.join(",")}]); variants=[${rec.samples.map((s) => s.variant).join(",")}]`);
  // lines: exact same across samples + never missing + the four required
  // contents (owner @ana, status Finished, activity Reading, title).
  const hasAna = !!baselineLines && baselineLines.some((l) => typeof l === "string" && l.includes("@ana"));
  const hasFinished = !!baselineLines && baselineLines.some((l) => typeof l === "string" && l.includes("Finished"));
  const hasReading = !!baselineLines && baselineLines.some((l) => typeof l === "string" && l.includes("Reading"));
  // Title: the GL baked line is the inspector heading EXACTLY, or the
  // deliberate width-clipped prefix ending in the ASCII ellipsis "..."
  // (source-verified: "ASCII ellipsis: the atlas family may lack '…'" —
  // trailing whitespace is trimmed before the "..."; real-proofs
  // headingMatch semantics, observed=GL line, expected=heading).
  const titleOk = !!baselineLines && baselineLines.some((l) => {
    if (typeof l !== "string" || !l) return false;
    if (l === heading) return true;
    return l.endsWith("...") && l.slice(0, -3).length > 0 && heading.startsWith(l.slice(0, -3));
  });
  h.record(`${name}:lines-identical-complete`,
    measured && bad.lines.length === 0 && !!baselineLines && baselineLines.length >= 5
    && hasAna && hasFinished && hasReading && titleOk,
    `baseline lines=${JSON.stringify(baselineLines)}; @ana=${hasAna} Finished=${hasFinished} Reading=${hasReading} title=${titleOk} (heading=${JSON.stringify(heading)}); not-identical steps [${bad.lines.join(",")}]`);
  h.record(`${name}:anchor-maintained-every-sample`, measured && bad.anchor.length === 0,
    `every sample: world-under-pointer -> same canvas-local point (<= ${ANCHOR_BUDGET_PX}px/axis) AND pointer inside the published pick rect (bad steps [${bad.anchor.join(",")}])`);
  const scales = rec.samples.map((s) => s.scale).filter((s) => Number.isFinite(s));
  const above9 = scales.filter((s) => s > 0.9).length;
  const below9 = scales.filter((s) => s < 0.9).length;
  const above6 = scales.filter((s) => s > 0.6).length;
  const below6 = scales.filter((s) => s < 0.6).length;
  h.record(`${name}:scales-cross-0.9-and-0.6`,
    scales.length >= 6 && above9 > 0 && below9 > 0 && above6 > 0 && below6 > 0,
    `measured scales=[${scales.map((s) => s.toFixed(4)).join(", ")}]; >0.9:${above9} <0.9:${below9} >0.6:${above6} <0.6:${below6} (both sides of 0.9 AND 0.6 required; closest viable = the lowest measured scale when a bound prevents lower)`);
  let distinct = true;
  for (let a = 0; a < scales.length && distinct; a++) {
    for (let b = a + 1; b < scales.length; b++) {
      if (Math.abs(scales[a] - scales[b]) <= 1e-6) { distinct = false; break; }
    }
  }
  const gridDist = (s) => Math.abs(s / 0.05 - Math.round(s / 0.05)) * 0.05;
  const minGridDist = scales.length ? Math.min(...scales.map(gridDist)) : 0;
  h.record(`${name}:scales-non-discrete-distinct`,
    distinct && scales.length >= 6 && minGridDist > 0.004,
    `pairwise distinct (>1e-6)=${distinct}; min distance to the 0.05 grid=${minGridDist.toFixed(6)} (continuous ctrl-wheel must land OFF any coarse preset grid; adaptive deltas, never fixed steps)`);
  // Stage guard: the block must NEVER enter the Full->Compact transition
  // (scale < 0.55, ZoomStage.FullToCompactBelow) — every sample's published
  // data-stage must still be "full".
  const stages = rec.samples.map((s) => s.stage);
  const lowestScale = scales.length ? Math.min(...scales) : null;
  h.record(`${name}:stage-stays-full`,
    rec.samples.length >= 6 && stages.length > 0 && stages.every((st) => st === "full"),
    `per-sample data-stage=[${stages.join(",")}] (all must be "full"); lowest measured scale=${lowestScale === null ? "null" : lowestScale.toFixed(4)} (transition threshold 0.55)`);
  const durationMs = Date.now() - t0;
  rec.durationMs = durationMs;
  h.record(`${name}:duration-under-12s`, durationMs < 12000,
    `block duration ${durationMs}ms (bound < 12000ms; includes reset-to-identity, real selection click, resize settle and all zoom sampling)`);
  return rec;
}

/** W REAL-4 — compact/aggregate stage evidence after continuous-scaling:
 *  ctrl-wheel over the selected @ana root center -> ~0.49 (settled compact:
 *  same hit, variant 3, prior lines, 300x105, anchor <= 2px); zoom-reset +
 *  origin steps -> ~0.18 (settled aggregate: honest cluster lines only,
 *  meter null, .aggregate-info if mounted); REAL cluster click -> compact +
 *  labels, NO selection/claim. stageFor settles ONE level per evaluation
 *  (phase 2 steps BOTH thresholds). Polls bounded 5s/phase; descriptive. */
async function runAggregateStage(page, h, prior) {
  const name = "aggregate-stage";
  const rec = { name, anchorOffsets: [] };
  h.obs(name, rec);
  const stageOf = () => page.evaluate(() => document.querySelector('[data-region="progressive"]')?.getAttribute("data-stage") ?? null);
  const poll = async (read, ok, ms = 5000) => {
    const deadline = Date.now() + ms;
    let last = null;
    for (;;) { last = await read(); if (ok(last) || Date.now() > deadline) return last; await page.waitForTimeout(150); }
  };
  const wheelStep = async (pt, dy) => {
    await page.mouse.move(pt.x, pt.y);
    await page.keyboard.down("Control"); await page.mouse.wheel(0, dy); await page.keyboard.up("Control");
    return settleCamera(page, { timeoutMs: 3000 });
  };
  const pickAt = (b, r) => pickGesturePoint(page, b, { rect: r, preferred: { x: b.x + r.x + r.w / 2, y: b.y + r.y + r.h / 2 } });
  const oakId = prior?.newestRoot?.id ?? null;
  const priorLines = prior?.baselineLines ?? null;
  const usable = !!oakId && Array.isArray(priorLines) && priorLines.length > 0 && (prior?.samples?.length ?? 0) >= 6;
  h.record(`${name}:prior-state`, usable, usable ? `oak=${oakId}; prior stable lines=${priorLines.length}`
    : `continuous-scaling prior state unusable (oak=${oakId}; samples=${prior?.samples?.length ?? 0}) — no prior stable hit to compare against`);
  if (!usable) return rec;
  const box = await canvasBox(page);
  // Phase 1 — compact (~0.49) anchored over the oak root's screen center.
  const findOak = (hs) => Array.isArray(hs) && hs.some((c) => c && c.id === oakId);
  const oak0 = ((await poll(() => hitsSnapshot(page), findOak)) ?? []).find((c) => c && c.id === oakId);
  const pick = oak0 ? await pickAt(box, { x: oak0.x, y: oak0.y, w: oak0.w, h: oak0.h })
    : { point: null, obstruction: `oak hit ${oakId} not published within 5s` };
  if (!pick.point) {
    h.record(`${name}:compact-reached`, false, `cannot anchor over the oak root center: ${pick.obstruction}`);
    return rec;
  }
  const camA0 = await settleCamera(page);
  const localPointer = { x: pick.point.x - box.x, y: pick.point.y - box.y };
  const worldAnchor = pageToWorld(camA0, localPointer.x, localPointer.y);
  let current = camA0.scale;
  for (let step = 0; step < 3 && current > 0.495; step++) {
    const cam = await wheelStep(pick.point, Math.round(-Math.log(0.49 / current) / 0.01));
    current = cam.scale;
    const pred = worldToPage(cam, worldAnchor.x, worldAnchor.y);
    rec.anchorOffsets.push({ x: Math.abs(pred.x - localPointer.x), y: Math.abs(pred.y - localPointer.y) });
  }
  const stage1 = await poll(stageOf, (s) => s === "compact");
  const oak1 = ((await poll(() => hitsSnapshot(page), findOak)) ?? []).find((c) => c && c.id === oakId);
  const compactOk = current < 0.55 && stage1 === "compact" && !!oak1;
  h.record(`${name}:compact-reached`, compactOk, `scale=${current.toFixed(4)} (<0.55) data-stage=${stage1} (settled) same-hit=${!!oak1} (${oakId} republished)`);
  if (!compactOk) return rec;
  const linesSame = Array.isArray(oak1.lines) && JSON.stringify(oak1.lines) === JSON.stringify(priorLines);
  const anchorOk = rec.anchorOffsets.length > 0 && rec.anchorOffsets.every((o) => o.x <= ANCHOR_BUDGET_PX && o.y <= ANCHOR_BUDGET_PX);
  h.record(`${name}:compact-invariants`, oak1.variant === 3
    && Math.abs(oak1.w / current - 300) <= 1 && Math.abs(oak1.h / current - 105) <= 1 && linesSame && anchorOk,
    `variant=${oak1.variant}===3; h.w/scale=${(oak1.w / current).toFixed(3)}, h.h/scale=${(oak1.h / current).toFixed(3)} (300/105 ±1); lines==prior stable hit: ${linesSame} ${JSON.stringify(oak1.lines)}; anchor offsets=${JSON.stringify(rec.anchorOffsets)} (<= ${ANCHOR_BUDGET_PX}px/axis)`);
  // W REAL-6: MEASURE the selected root's individual inspector state BEFORE
  // entering Aggregate (real text, never spoofed) — the post-click
  // restoration check compares against THESE measured values.
  const readInspector = () => page.evaluate(() => {
    const root = document.querySelector(".m6-inspector-summary");
    const badge = root?.querySelector(".m6-status-badge");
    return {
      heading: root?.querySelector(".m6-run-heading")?.textContent?.trim() ?? null,
      chip: badge?.textContent?.trim() ?? null,
      state: badge?.getAttribute("data-state") ?? null,
    };
  });
  const preAgg = await poll(readInspector, (v) => !!v && !!v.heading && v.chip === "Finished" && v.state === "finished");
  const preOk = !!preAgg && !!preAgg.heading && preAgg.chip === "Finished" && preAgg.state === "finished";
  h.record(`${name}:pre-aggregate-inspector`, preOk,
    preOk ? `MEASURED pre-aggregate individual inspector: heading=${JSON.stringify(preAgg.heading)} chip=${JSON.stringify(preAgg.chip)} data-state=${JSON.stringify(preAgg.state)}`
      : `pre-aggregate inspector heading/chip/data-state missing within 5s — cannot establish the measured baseline`);
  rec.preAggregate = preOk ? preAgg : null;
  // Phase 2 — aggregate (~0.18) near the canvas origin: real zoom-reset,
  // then origin-anchored steps through BOTH hysteresis thresholds.
  const resetBtn = page.locator('[data-action="zoom-reset"]');
  const resetVisible = await resetBtn.isVisible().catch(() => false);
  if (resetVisible) await resetBtn.click();
  current = (await settleCamera(page)).scale;
  const originPick = await pickAt(box, { x: 0, y: 0, w: 140, h: 140 });
  if (!resetVisible || Math.abs(current - 1) >= 1e-9 || !originPick.point) {
    h.record(`${name}:aggregate-reached`, false, `zoom-reset identity=${Math.abs(current - 1) < 1e-9} (visible=${resetVisible}); origin point=${originPick.point ? "ok" : originPick.obstruction} — aggregate zoom cannot proceed deterministically`);
    return rec;
  }
  for (const t of [0.49, 0.18]) {
    current = (await wheelStep(originPick.point, Math.round(-Math.log(t / current) / 0.01))).scale;
  }
  const stage2 = await poll(stageOf, (s) => s === "aggregate");
  const isCluster = (c) => Array.isArray(c?.lines) && c.lines.length === 2
    && /^Cluster · \d+ descendants$/.test(c.lines[0]) && c.lines[1] === "Zoom in to inspect the cluster";
  const clusters = ((await poll(() => hitsSnapshot(page), (hs) => Array.isArray(hs) && hs.some(isCluster))) ?? []).filter(isCluster);
  const aggOk = stage2 === "aggregate" && current < 0.22 && clusters.length > 0;
  h.record(`${name}:aggregate-reached`, aggOk, `scale=${current.toFixed(4)} (<0.22) data-stage=${stage2} (settled) cluster hits=${clusters.length} (SOME real GL cluster required)`);
  if (!aggOk) return rec;
  // W REAL-5: EVERY actual graph hit at the aggregate stage (not just the
  // pattern-matching ones) must be an honest 2-line cluster with no owner/
  // status line and meter null. Planner tiles are NOT published in __dfHits
  // (publishHits publishes the scene's graph cards only) — source-verified.
  const allHits = ((await hitsSnapshot(page)) ?? []).filter((c) => c && typeof c === "object");
  const nonCluster = allHits.filter((c) => !isCluster(c));
  const ownerStatus = allHits.filter((c) => Array.isArray(c.lines) && c.lines.some((l) => typeof l === "string" && (l.includes("@ana") || l.includes("Finished") || l.includes("Reading"))));
  const metered = allHits.filter((c) => c.meter !== null && c.meter !== undefined);
  h.record(`${name}:aggregate-lines-honest`, allHits.length > 0 && nonCluster.length === 0 && ownerStatus.length === 0 && metered.length === 0,
    `ALL ${allHits.length} actual graph hits are honest 2-line clusters (planner not in __dfHits — source-verified); non-cluster=${nonCluster.length}, owner/status-line=${ownerStatus.length}, metered=${metered.length}: ${JSON.stringify(allHits.map((c) => ({ id: c.id, lines: c.lines, meter: c.meter })))}`);
  // W REAL-5: SOME actually-mounted .aggregate-info[data-aggregate-runs] must
  // match a GL cluster id (band rows mount aggregateInfo per row; roots carry
  // the count); verify the EXACT N. No mounted match is a FAILURE, not a pass.
  const aggInfos = await page.evaluate(() =>
    [...document.querySelectorAll(".aggregate-info[data-aggregate-runs]")].map((el) => ({
      rowId: el.closest("[data-m2-id]")?.getAttribute("data-m2-id") ?? null,
      runs: el.getAttribute("data-aggregate-runs"),
    })));
  const clusterById = new Map(clusters.map((c) => [c.id, c]));
  const mountedMatches = aggInfos.filter((a) => a.rowId && clusterById.has(a.rowId) && a.runs !== null && a.runs !== "");
  const mismatched = mountedMatches.filter((a) => a.runs !== clusterById.get(a.rowId).lines[0].match(/^Cluster · (\d+) descendants$/)[1]);
  h.record(`${name}:aggregate-info-matches`, mountedMatches.length > 0 && mismatched.length === 0,
    mountedMatches.length > 0
      ? `mounted matches=${JSON.stringify(mountedMatches)} vs GL cluster titles (exact N); mismatches=${mismatched.length}`
      : `NO mounted .aggregate-info[data-aggregate-runs] matched a GL cluster id (${aggInfos.length} aggregate-info elements, ${aggInfos.filter((a) => a.runs).length} nonempty) — must match SOME actual cluster`);
  // W REAL-6: at Aggregate the SELECTED root is a cluster and the inspector
  // shows the honest cluster state (E change): heading = the EXACT GL
  // cluster title (Cluster · 7 descendants per reference: 6 roots
  // [7,5,11,5,23,6]), status line = the zoom note, NO status badge, NO
  // run-timing values (tokenNodes usage rows are separate), child-runs
  // disclosure hidden (never a false "Direct child runs (0)").
  const insp = await page.evaluate(() => {
    const root = document.querySelector(".m6-inspector-summary");
    const disc = root?.querySelector('.m6-disclosure[data-disclosure="child-runs"]');
    return {
      heading: root?.querySelector(".m6-run-heading")?.textContent?.trim() ?? null,
      statusLine: root?.querySelector(".m6-status-line")?.textContent ?? "",
      badges: root ? root.querySelectorAll(".m6-status-badge").length : -1,
      runTiming: root ? root.querySelectorAll(".m6-run-timing .m6-timing-value").length : -1,
      childRunsHidden: disc ? disc.hidden === true : null,
    };
  });
  const oakGl = allHits.find((c) => c && c.id === oakId);
  const titleN = /^Cluster · (\d+) descendants$/.exec(insp.heading ?? "");
  const glOk = !!oakGl && isCluster(oakGl) && oakGl.lines[0] === insp.heading;
  h.record(`${name}:inspector-cluster-honest`,
    !!titleN && titleN[1] === "7" && glOk
    && insp.statusLine.includes("Zoom in to inspect the cluster")
    && insp.badges === 0 && insp.runTiming === 0 && insp.childRunsHidden === true,
    `heading=${JSON.stringify(insp.heading)} (Cluster · 7 descendants per reference [7,5,11,5,23,6]); GL oak ${oakGl ? `lines[0]==heading:${oakGl.lines[0] === insp.heading}` : "off-screen at aggregate camera (inspector heading validated)"}; status-line zoom note:${insp.statusLine.includes("Zoom in to inspect the cluster")}; .m6-status-badge=${insp.badges}(0); .m6-run-timing .m6-timing-value=${insp.runTiming}(0); child-runs hidden:${insp.childRunsHidden}`);
  // Phase 3 — REAL cluster click: compact + real labels. The ONLY measured
  // claim-check is the selection comparison (resolve/claim commands are NOT
  // measured; zoomToCluster is camera-focus + watchWindow only in source).
  const selBefore = await selectionIds(page);
  const vis = clusters.find((c) => c.x >= 0 && c.y >= 0 && c.x + c.w <= box.width && c.y + c.h <= box.height);
  const clickPick = vis ? await pickAt(box, { x: vis.x, y: vis.y, w: vis.w, h: vis.h }) : { point: null, obstruction: "no fully-visible cluster hit" };
  if (!clickPick.point) {
    h.record(`${name}:cluster-click`, false, `cannot click a safe visible cluster: ${clickPick.obstruction}`);
    return rec;
  }
  await page.mouse.click(clickPick.point.x, clickPick.point.y);
  const stage3 = await poll(stageOf, (s) => s === "compact");
  const realLabel = (c) => Array.isArray(c?.lines) && c.lines.length >= 3 && !isCluster(c);
  const labels = ((await poll(() => hitsSnapshot(page), (hs) => Array.isArray(hs) && hs.some(realLabel))) ?? []).filter(realLabel).length;
  const selAfter = await selectionIds(page);
  const selSame = selBefore.length === 1 && selBefore[0] === oakId && selAfter.length === 1 && selAfter[0] === oakId;
  h.record(`${name}:cluster-click`, stage3 === "compact" && labels > 0 && selSame,
    `clicked visible cluster ${vis.id} -> data-stage=${stage3} (compact), real-label hits=${labels} (labels back). MEASURED: selectionIds ([data-m2-id][data-selected=true]) before=[${selBefore.join(",")}] after=[${selAfter.join(",")}] -> ${selSame ? "unchanged" : "CHANGED"}. resolve/claim commands NOT measured (source context only: zoomToCluster = camera focus + watchWindow, "NOT a claim action")`);
  // W REAL-6: after the real cluster click returns to Compact, the selected
  // root's inspector must restore its MEASURED pre-aggregate individual state
  // (heading + chip text + data-state) — bounded poll against the baseline.
  const pre = rec.preAggregate;
  const restored = pre ? await poll(readInspector, (v) => !!v && v.heading === pre.heading && v.chip === pre.chip && v.state === pre.state) : null;
  const restOk = !!pre && !!restored && restored.heading === pre.heading && restored.chip === pre.chip && restored.state === pre.state;
  h.record(`${name}:inspector-restored`, restOk,
    restOk ? `post-click inspector restored to MEASURED pre-aggregate state: heading=${JSON.stringify(restored.heading)} chip=${JSON.stringify(restored.chip)} data-state=${JSON.stringify(restored.state)}`
      : !pre ? `no measured pre-aggregate baseline (phase 1 failed) — restoration cannot be verified`
        : `post-click inspector NOT restored within 5s: got ${JSON.stringify(restored)}; expected (measured pre-aggregate) heading=${JSON.stringify(pre.heading)} chip=${JSON.stringify(pre.chip)} data-state=${JSON.stringify(pre.state)}`);
  return rec;
}

// ----------------------------------------------------------------- export

/**
 * REAL wheel/trackpad/drag/anchor battery on the connected Scala graph.
 *
 *   const { ok, assertions, observations } = await checkRealWheel({ page, outDir });
 *
 * THROWS when the page is not connected (pre/post connection gate, with the
 * driver's latched watcher honored when installed). Assertion failures do
 * NOT throw — they return ok:false with the full assertion list.
 */
export async function checkRealWheel({ page, outDir } = {}) {
  if (!page || typeof page.evaluate !== "function") {
    throw new Error("checkRealWheel: a Playwright page is required");
  }
  if (typeof outDir !== "string" || !outDir.trim()) {
    throw new Error("checkRealWheel: outDir (non-empty string) is required");
  }
  const dir = path.resolve(outDir);
  // Evidence discipline (W REAL-2, STRICT): the evidence dir must ALREADY
  // exist (the driver creates it — this module never mkdirs), be a REAL
  // directory (never a symlink), be PRIVATE (no group/other permission
  // bits), resolve to itself under realpath (symlink-free chain — no /tmp
  // shortcut, no symlinked dir), and live under <repo>/target/verification.
  // Nothing else in the tree is ever touched.
  const verifyRoot = path.join(REPO_ROOT, "target", "verification");
  if (!dir.startsWith(verifyRoot + path.sep)) {
    throw new Error(`checkRealWheel: outDir must live under ${verifyRoot}; refusing ${dir}`);
  }
  let dirStat = null;
  try { dirStat = fs.lstatSync(dir); } catch (err) {
    if (err.code === "ENOENT") {
      throw new Error(`checkRealWheel: outDir must be an EXISTING private dir (the driver creates it); missing: ${dir}`);
    }
    throw err;
  }
  if (dirStat.isSymbolicLink() || !dirStat.isDirectory()) {
    throw new Error(`checkRealWheel: outDir exists and is not a real directory: ${dir}`);
  }
  if ((dirStat.mode & 0o077) !== 0) {
    throw new Error(`checkRealWheel: outDir is not private (mode ${(dirStat.mode & 0o777).toString(8)}; group/other bits must be clear): ${dir}`);
  }
  const realDir = fs.realpathSync(dir);
  if (realDir !== dir) {
    throw new Error(`checkRealWheel: outDir path is not symlink-free (${dir} resolves to ${realDir})`);
  }

  const assertions = [];
  const observations = { startedAt: new Date().toISOString(), steps: {} };
  let diagnosticBuffer = null; // FIRST failure wins — the latch is never skipped
  let diagnosticPromise = null;
  const record = (name, ok, detail) => {
    assertions.push({ name, ok: !!ok, detail: String(detail ?? "") });
    if (!ok && !diagnosticBuffer && !diagnosticPromise) {
      // Fresh diagnostic screenshot on the FIRST failing assertion, while
      // the page is still open (synthetic content only — no secrets).
      diagnosticPromise = page.screenshot()
        .then((buf) => { if (!diagnosticBuffer) diagnosticBuffer = buf; })
        .catch(() => { /* page gone */ });
    }
  };
  const obs = (key, value) => { observations.steps[key] = value; };
  const h = { record, obs, gesturePoint: null };

  const finish = async (thrown) => {
    // The first-failure diagnostic screenshot is awaited before the evidence
    // write — the latch can never be silently dropped.
    if (diagnosticPromise) await diagnosticPromise;
    observations.finishedAt = new Date().toISOString();
    const ok = !thrown && assertions.every((a) => a.ok);
    const payload = {
      ok,
      assertions,
      observations,
      failure: thrown
        ? { thrown: true, message: String(thrown?.message ?? thrown) }
        : null,
      inputs: {
        "e2e/m6/real-wheel.mjs": sha256File("e2e/m6/real-wheel.mjs"),
        "e2e/m6/connection-gate.mjs": sha256File("e2e/m6/connection-gate.mjs"),
      },
      note: "Synthetic-only REAL-server input evidence: real browser events on "
        + "the connected rewrite graph; measured __dfHits + published camera "
        + "only — no state overrides. No secrets, credentials, external logs "
        + "or live services.",
    };
    // Fresh evidence ONLY: wx (O_CREAT|O_EXCL) — never overwrite, never
    // reuse. A stale real-wheel.json is a harness fault (non-fresh dir) and
    // refuses the run; the diagnostic png is auxiliary — an existing file
    // there is recorded, never overwritten.
    fs.writeFileSync(path.join(dir, "real-wheel.json"), JSON.stringify(payload, null, 2) + "\n", { flag: "wx" });
    if (diagnosticBuffer) {
      try {
        fs.writeFileSync(path.join(dir, "diagnostic-real-wheel.png"), diagnosticBuffer, { flag: "wx" });
      } catch (err) {
        if (err?.code !== "EEXIST") throw err;
        observations.diagnosticNotWritten = "diagnostic-real-wheel.png already exists (wx: never overwritten)";
      }
    }
    return { ok, assertions, observations };
  };

  try {
    // ---- connection gate PRE (throws on no connection) ------------------
    const preFacts = await requireConnected(page, "pre");
    observations.connectionPre = preFacts;

    // ---- readiness: the REAL default graph, measured ---------------------
    const state = await page.evaluate(() => {
      const root = document.querySelector("#dark-forest-root .darkforest-screen");
      const region = document.querySelector('[data-region="progressive"]');
      return {
        listView: root?.getAttribute("data-list-view") ?? null,
        rows: document.querySelectorAll("[data-m2-id]").length,
        stage: region?.getAttribute("data-stage") ?? null,
        motion: region?.getAttribute("data-motion") ?? null,
        zoomLevel: document.querySelector("#zoom-level")?.textContent?.trim() ?? null,
        viewport: { w: window.innerWidth, h: window.innerHeight },
      };
    });
    observations.readiness = state;
    record("real-wheel-default-graph",
      state.listView === "false" && state.rows > 0,
      `data-list-view=${state.listView} rows=${state.rows} (the battery runs on the REAL graph, never the list workaround)`);
    const box = await canvasBox(page);
    observations.canvasBox = box;
    await waitForHits(page); // bounded: throws when no card ever publishes
    const sel0 = await selectionIds(page);

    // ---- normalize to the fresh-default identity via the REAL control ----
    // The driver may have zoomed before calling (real-pairs `zoom` scenario
    // clicks zoom-in first). An already-identity camera proceeds directly;
    // otherwise the REAL "Reset" toolbar control is clicked (a real user
    // action — no state is scripted). The bounds-aware battery REQUIRES the
    // identity camera (anchor at the content floor), so a missing/unusable
    // control fails the run honestly instead of guessing.
    const camPre = await settleCamera(page);
    observations.cameraAtEntry = camPre;
    const alreadyIdentity = Math.abs(camPre.scale - 1) < 1e-9
      && Math.abs(camPre.offsetX) < 1e-9
      && Math.abs(camPre.offsetY) < 1e-9;
    if (alreadyIdentity) {
      record("real-wheel-camera-identity", true,
        `entry camera already identity: scale=${camPre.scale} x=${camPre.offsetX} y=${camPre.offsetY} zoom-level=${camPre.zoomLevel}`);
    } else {
      const resetBtn = page.locator('[data-action="zoom-reset"]');
      const resetVisible = await resetBtn.isVisible().catch(() => false);
      record("real-wheel-reset-control-present", resetVisible,
        `[data-action="zoom-reset"] visible=${resetVisible} (entry camera was NOT identity: ${JSON.stringify(camPre)})`);
      if (resetVisible) {
        await resetBtn.click();
      }
      const camNorm = await settleCamera(page);
      observations.cameraNormalized = camNorm;
      const identity = Math.abs(camNorm.scale - 1) < 1e-9
        && Math.abs(camNorm.offsetX) < 1e-9
        && Math.abs(camNorm.offsetY) < 1e-9;
      record("real-wheel-camera-identity", identity,
        `after real reset control: scale=${camNorm.scale} x=${camNorm.offsetX} y=${camNorm.offsetY} zoom-level=${camNorm.zoomLevel}`);
      if (!identity) {
        // The headroom-managed sequence below assumes the identity camera;
        // continuing would produce misleading clamp results. Fail honestly.
        return finish(null);
      }
    }

    // ---- gesture point: REAL, unobstructed, on the canvas ----------------
    const pick = await pickGesturePoint(page, box, {
      preferred: { x: box.x + box.width / 2, y: box.y + box.height * 0.65 },
    });
    h.gesturePoint = pick.point;
    observations.gesturePoint = pick;
    record("real-wheel-gesture-point-unobstructed", !!pick.point,
      pick.point ? JSON.stringify(pick.point) : `obstruction=${pick.obstruction}`);
    if (!pick.point) return finish(null);

    // ---- BOUNDS-AWARE battery (scale 1; go d, come back d/2) -------------
    // Anchor accounting (world units, = -offset):
    //   start (0,0) = content floor on BOTH axes (M6Window.bounds floors at
    //   world 0) — a left/up wheel is legitimately clamped there:
    await runPanStep(page, h, "bounds-clamp-left", { kind: "wheel", dx: -240, dy: 0 }, { cardDx: 0, cardDy: 0 });
    await runPanStep(page, h, "bounds-clamp-top", { kind: "wheel", dx: 0, dy: -240 }, { cardDx: 0, cardDy: 0 });
    // Horizontal: +deltaX => viewport RIGHT / cards LEFT (C-REAL-1), then
    // the REVERSE at half magnitude (headroom guaranteed: anchor 240 > 0).
    await runPanStep(page, h, "horizontal-plus-deltax-view-right", { kind: "wheel", dx: 240, dy: 0 }, { cardDx: -240, cardDy: 0 }, { selBefore: sel0 });
    await runPanStep(page, h, "horizontal-minus-deltax-reverses", { kind: "wheel", dx: -120, dy: 0 }, { cardDx: 120, cardDy: 0 }, { selBefore: sel0 });
    // Diagonal: BOTH axes at once, then the reverse (anchor 280/160 -> 200/80).
    await runPanStep(page, h, "diagonal-both-axes", { kind: "wheel", dx: 160, dy: 160 }, { cardDx: -160, cardDy: -160 }, { selBefore: sel0 });
    await runPanStep(page, h, "diagonal-reverse", { kind: "wheel", dx: -80, dy: -80 }, { cardDx: 80, cardDy: 80 }, { selBefore: sel0 });
    // Vertical: wheel down reveals content BELOW (worldTop +), then up.
    await runPanStep(page, h, "vertical-down-reveals-below", { kind: "wheel", dx: 0, dy: 200 }, { cardDx: 0, cardDy: -200 }, { selBefore: sel0 });
    await runPanStep(page, h, "vertical-up-reveals-above", { kind: "wheel", dx: 0, dy: -100 }, { cardDx: 0, cardDy: 100 }, { selBefore: sel0 });
    // Mouse drag: grab semantics — content moves WITH the pointer
    // (anchor 200 -> 340 -> 270; both inside the content extent).
    await runPanStep(page, h, "mouse-drag-left-grab", { kind: "drag", dx: -140, dy: 0 }, { cardDx: 0, cardDy: 0 }, { selBefore: sel0 });
    await runPanStep(page, h, "mouse-drag-right-grab", { kind: "drag", dx: 70, dy: 0 }, { cardDx: 0, cardDy: 0 }, { selBefore: sel0 });
    // NOTE on the drag expectations: runPanStep recomputes the expected card
    // delta from the ACTUAL (canvas-clamped) pointer delta for drag kinds,
    // so the assertion always measures what the gesture really delivered.
    // Trackpad pinch on desktop = ctrl-wheel (pointer-anchored zoom).
    await runAnchorStep(page, h);

    // W REAL-2: continuous scaling evidence on the individual selected
    // newest root (real ctrl-wheel, non-discrete scales crossing 0.9/0.6)
    // — after ALL existing tests, BEFORE the final identity restore.
    const contRec = await runContinuousScaling(page, h);

    // W REAL-4: compact/aggregate stage evidence AFTER continuous-scaling,
    // BEFORE the exit reset (descriptive failures; prior 77 intact).
    await runAggregateStage(page, h, contRec);

    // ---- restore the fresh-default identity via the REAL control -------
    // The driver continues using this page after the wheel (post-wheel
    // gate, settle phases): leave it as found — a fresh-default page ends
    // the battery at the identity camera through a REAL user action.
    const exitResetBtn = page.locator('[data-action="zoom-reset"]');
    const exitResetVisible = await exitResetBtn.isVisible().catch(() => false);
    if (exitResetVisible) {
      await exitResetBtn.click();
    }
    const camExit = await settleCamera(page);
    observations.cameraAtExit = camExit;
    if (alreadyIdentity) {
      const restored = Math.abs(camExit.scale - 1) < 1e-9
        && Math.abs(camExit.offsetX) < 1e-9
        && Math.abs(camExit.offsetY) < 1e-9;
      record("real-wheel-restores-default-camera", restored && exitResetVisible,
        `reset control visible=${exitResetVisible}; exit camera scale=${camExit.scale} x=${camExit.offsetX} y=${camExit.offsetY} zoom-level=${camExit.zoomLevel}`);
    }

    // ---- connection gate POST (throws on latched failure / no connection)
    const postFacts = await requireConnected(page, "post");
    observations.connectionPost = postFacts;
    const latchClean = !postFacts.watcher || !postFacts.watcher.firstFailure;
    record("real-wheel-health-latch-clean", latchClean,
      postFacts.watcher
        ? `firstFailure=${JSON.stringify(postFacts.watcher.firstFailure)}`
        : "no watcher installed (DOM fallback gate passed)");
  } catch (err) {
    // Fail-closed: capture the diagnostic BEFORE writing evidence, then
    // rethrow (connection failures and harness-level faults THROW).
    try {
      const buf = await page.screenshot();
      if (!diagnosticBuffer) diagnosticBuffer = buf;
    } catch { /* page gone */ }
    observations.thrown = { message: String(err?.message ?? err), health: err?.health ?? null };
    return finish(err).then(() => { throw err; });
  }
  return finish(null);
}
