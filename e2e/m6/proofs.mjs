#!/usr/bin/env node
// M6 paired-evidence OFFLINE proof consumer (worker K, milestone 6).
//
// USAGE:
//   node e2e/m6/proofs.mjs <pairDir>
//   e.g. node e2e/m6/proofs.mjs target/verification/m6-pairs-20261225T100740Z-seed20261224
//
// <pairDir> (relative to the repo root, or absolute inside the checkout) must
// contain the four artifacts a matched m6-pairs run writes:
//   metrics.json, fixture.json, original-legacy.png, original-rewrite.png
// READ-ONLY consumer: it never writes files, never runs a browser/server,
// never touches anything outside the checkout, and refuses any path that
// escapes the repo (fail closed).
//
// OUTPUT: one bounded JSON document on stdout (redirect it yourself, e.g.
//   node e2e/m6/proofs.mjs <dir> > target/verification/<fresh>/proofs.json
// ). EXIT CODES: 0 = every check passed; 1 = at least one check failed;
// 2 = input error (missing/unreadable artifact, path escape, bad decode).
// Nothing here patches the harness or the renderers: it only measures the
// stored artifacts of an ALREADY completed pair run.
//
// WHAT IT PROVES (each check carries its measured values + threshold):
//   matched-config            1920x1080 desktop pair, dpr 1, zoom 100% both
//                             sides, same selection, frozen clocks, PNG sizes.
//   full-height-canvas        the rewrite WebGL canvas is a full-height
//                             branch surface (>=55% viewport height) with
//                             cards laid out down to its bottom edge.
//   inspector-aligned         a right-docked inspector exists, aligned with
//                             the legacy inspector column (<=64px edge delta).
//   multiple-columns          >=3 left-right depth columns on both sides
//                             spanning >=55% of the surface width.
//   parent-centered           every multi-child parent is vertically
//                             centered over its children's span (<=6px).
//   no-card-overlap           no two card rectangles overlap (>4px^2).
//   connector-ink             for the first 3 roots: real connector-line
//                             pixels exist in the parent-side corridor (child-
//                             end arrowhead triangles excluded), and >=15% of
//                             the legacy connector ink.
//   typed-frames              per-kind (canvas/session/agent) frame rings on
//                             FULLY VISIBLE cards only (edge-clipped cards
//                             would sample backdrop) have area, distinct
//                             colors and contrast vs the card interior.
//   card-ink                  per-card title/detail text ink and activity
//                             tiles on most cards, title text on EVERY fully
//                             visible card, per-tile chroma (identical hollow
//                             white rings fail), blank-white-ring guard.
//   geometry-parity           rewrite column x / card size / row pitch match
//                             the legacy DOM rects actually recorded.
//   ink-stats                 neither surface is blank; rewrite canvas-region
//                             ink is within [0.4x, 2.5x] of legacy; no
//                             all-white canvas.
//   healthy-pair              [M6-CONNECTION-GATE-20261225-1141] + K8
//                             tightened gate: metrics.health must carry REAL
//                             gate arrays per side covering readiness,
//                             post-select, pre-settle, post-settle and final
//                             (ok, matching side, state live/connected,
//                             everReady true, latched falsy, no fault,
//                             no skip/bypass), plus no failure.json, complete
//                             passing assertions, exact connection states and
//                             integer server stats (sseConnections>=1,
//                             wsConnections>=1) with zero unsafe counts.
// Thresholds are explicit constants (TH below) chosen from the recorded
// 1920x1080/100% matched pairs with headroom for renderer differences; they
// are NOT hardcoded outcomes — every value is measured from the artifacts.
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";
import { decodePngRaw } from "./pngcodec.mjs";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const TH = Object.freeze({
  canvasHeightRatio: 0.55,   // canvas/viewport height; measured 755/1080=0.70
  canvasBottomFill: 0.9,     // lowest card bottom / canvas height; 819/755=1.09
  inspectorEdgeDelta: 64,    // right-edge delta legacy vs rewrite inspector
  inspectorTop: 220,         // inspector must dock near the top
  inspectorMinH: 300,
  columnTol: 6,              // px to cluster card x into a column
  minColumns: 3,             // distinct depth columns required per side
  columnSpanRatio: 0.55,     // column span / surface width; 1392/1504=0.93
  centerTol: 6,              // parent-center vs children-span-center, px
  overlapMaxPx2: 4,          // tolerated rect overlap area per pair
  connectorInkDelta: 20,     // channel distance from canvas bg = "connector"
  triangleGuard: 16,         // px excluded at the PARENT's right edge: the
                             // parent->child arrowhead triangle sits there,
                             // so line ink starts after parentRight + guard
  minRun: 3,                 // min contiguous run (column or row) for an ink
                             // pixel to count: isolated dotted-grid dots (run
                             // 1) drop out while 1px connector lines WebGL
                             // clamps to survive (their segments run along it)
  connectorMinPx: 40,        // min connector-ink pixels per root corridor set
  connectorMinRatio: 0.008,  // min ink ratio of the corridor rect
  connectorVsLegacy: 0.15,   // rewrite ink / legacy ink floor (thin elbows)
  frameBand: 3,              // px ring thickness sampled at card edges
  frameSamplesMin: 400,      // ring pixels sampled per kind
  frameContrast: 15,         // ring vs interior channel distance per kind
  frameKindDelta: 24,        // distinct frame colors between kinds
  titleInkMin: 18, titleDetailInkMin: 12, activityInkMin: 20, inkDelta: 25,
  cardShareTitle: 0.6, cardShareDetail: 0.5, cardShareActivity: 0.6,
  whiteFillCap: 0.45,        // activity-zone white fill (blank-ring guard)
  tileChromaMin: 8,          // min chromatic (channel spread >= tileChromaSpread)
                             // bright px per activity tile: identical pure-white
                             // hollow rings have zero chroma and must fail
  tileChromaSpread: 18,
  activityTilesMin: 3,
  sizeTol: 2,                // card w/h parity legacy vs rewrite, px
  placementTol: 8,           // physical placement parity per shared card id
                             // (page x AND y delta), px
  minMatchedColumns: 3,      // columns present on BOTH in-viewport control sets
  minSharedCards: 3,         // shared fully-in-viewport card ids required
  pitchTol: 6,               // median row-pitch parity, px
  inkRatioMin: 0.03,         // per-surface non-blank canvas-region ink ratio
  inkVsLegacyMin: 0.4, inkVsLegacyMax: 2.5,
  regionWhiteCap: 0.02,      // near-white share of the canvas region
});

function failIo(message, detail) {
  process.stdout.write(JSON.stringify(
    { ok: false, error: message, detail: detail ?? null, results: [] }, null, 2) + "\n");
  process.exit(2);
}

const args = process.argv.slice(2);
if (args.length !== 1) failIo("usage: node e2e/m6/proofs.mjs <pairDir>",
  "exactly one paired-run directory inside the checkout is required");
const p = path.isAbsolute(args[0]) ? args[0] : path.resolve(REPO_ROOT, args[0]);
if (!p.startsWith(REPO_ROOT + path.sep)) failIo("pairDir escapes the checkout", p);
let pairDir;
try { pairDir = fs.realpathSync(p); } catch { failIo("pairDir not found", p); }
if (!pairDir.startsWith(REPO_ROOT + path.sep)) failIo("pairDir resolves outside the checkout", pairDir);

let metrics, fixture, legacyBuf, rewriteBuf;
try {
  metrics = JSON.parse(fs.readFileSync(path.join(pairDir, "metrics.json"), "utf8"));
  fixture = JSON.parse(fs.readFileSync(path.join(pairDir, "fixture.json"), "utf8"));
  legacyBuf = fs.readFileSync(path.join(pairDir, "original-legacy.png"));
  rewriteBuf = fs.readFileSync(path.join(pairDir, "original-rewrite.png"));
} catch (e) { failIo("required artifact missing or unreadable (fail closed)", String(e && e.message)); }
let legacyImg, rewriteImg;
try { legacyImg = decodePngRaw(legacyBuf); rewriteImg = decodePngRaw(rewriteBuf); }
catch (e) { failIo("PNG decode failed", String(e && e.message)); }

const sha = (b) => crypto.createHash("sha256").update(b).digest("hex");
const cfg = metrics.config || {};
const vw = cfg.viewport?.width, vh = cfg.viewport?.height;
const rl = (metrics.rewrite || {}).landmarks || {};
const ll = (metrics.legacy || {}).landmarks || {};
// NOTE: `dom` (rootIds/selected/detailsNode) lives on metrics.legacy, NOT on
// metrics.legacy.landmarks (negative-evidence lesson: ll.dom was always undefined).
const legacyDom = (metrics.legacy || {}).dom || {};
const canvasRect = rl.canvasRect || null;
const hits = (rl.hits || []).filter((h) => canvasRect && typeof h.x === "number");
const hitPage = hits.map((h) => ({ id: h.id, x: canvasRect.x + h.x, y: canvasRect.y + h.y, w: h.w, h: h.h }));
const hitById = new Map(hitPage.map((h) => [h.id, h]));
const nodes = fixture.nodes || [];
const kindOf = new Map(nodes.map((n) => [n.id, n.kind]));
const childrenOf = new Map();
for (const n of nodes) if (n.parent) {
  if (!childrenOf.has(n.parent)) childrenOf.set(n.parent, []);
  childrenOf.get(n.parent).push(n.id);
}
const legacyCards = ll.cards || [];
const visibleLegacy = legacyCards.filter((c) => c.rect.y >= -1 && c.rect.y + c.rect.height <= vh + 1);
// A rewrite card is only "fully visible" when its whole rect lies inside BOTH
// the image and the GL canvas rect — pixels below/right of canvasRect are page
// background, not the card (negative-evidence lesson: clipped agent cards put
// backdrop pixels into the frame-ring sample and corrupted the modal color).
const fullyVisible = (h) => h.x >= 0 && h.y >= 0 && h.x + h.w <= rewriteImg.width
  && h.y + h.h <= rewriteImg.height
  && (canvasRect ? h.y >= canvasRect.y && h.x >= canvasRect.x
    && h.x + h.w <= canvasRect.x + canvasRect.width
    && h.y + h.h <= canvasRect.y + canvasRect.height : true);

// ---- pixel helpers --------------------------------------------------------
const px = (img, x, y) => {
  const i = (y * img.width + x) * img.bpp;
  return [img.pixels[i], img.pixels[i + 1] ?? 0, img.pixels[i + 2] ?? 0];
};
const lum = (c) => 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
const cdist = (a, b) => Math.max(Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1]), Math.abs(a[2] - b[2]));
function clampRect(img, r) {
  const x0 = Math.max(0, Math.round(r.x)), y0 = Math.max(0, Math.round(r.y));
  const x1 = Math.min(img.width, Math.round(r.x + r.w)), y1 = Math.min(img.height, Math.round(r.y + r.h));
  return { x0, y0, x1, y1, area: Math.max(0, (x1 - x0) * (y1 - y0)) };
}
function modalColor(img, r) {
  const c = clampRect(img, r);
  if (!c.area) throw new Error(`empty sample rect ${JSON.stringify(r)}`);
  const counts = new Map();
  for (let y = c.y0; y < c.y1; y++) for (let x = c.x0; x < c.x1; x++) {
    const q = px(img, x, y);
    const k = (q[0] >> 2) * 4096 + (q[1] >> 2) * 64 + (q[2] >> 2);
    const e = counts.get(k);
    if (e) { e.n++; e.s[0] += q[0]; e.s[1] += q[1]; e.s[2] += q[2]; }
    else counts.set(k, { n: 1, s: q.slice() });
  }
  let best = null;
  for (const e of counts.values()) if (!best || e.n > best.n) best = e;
  return { color: best.s.map((v) => v / best.n), share: best.n / c.area, area: c.area };
}
function inkStats(img, r, bg, delta) {
  const c = clampRect(img, r);
  let ink = 0;
  for (let y = c.y0; y < c.y1; y++) for (let x = c.x0; x < c.x1; x++)
    if (cdist(px(img, x, y), bg) > delta) ink++;
  return { ink, area: c.area, ratio: c.area ? ink / c.area : 0 };
}
// Connector ink with dotted-grid suppression: an ink pixel counts only if it
// belongs to a contiguous run of >=TH.minRun ink pixels along its column OR
// row. Isolated grid dots (run 1) drop out; 1px connector lines survive
// because their segments run along the line. Same delta discipline as
// inkStats (thresholds not weakened).
function runInkStats(img, r, bg, delta) {
  const c = clampRect(img, r);
  const w = c.x1 - c.x0, h = c.y1 - c.y0;
  if (w <= 0 || h <= 0) return { ink: 0, area: Math.max(0, c.area), ratio: 0 };
  const mask = new Uint8Array(w * h);
  for (let y = c.y0; y < c.y1; y++) for (let x = c.x0; x < c.x1; x++)
    if (cdist(px(img, x, y), bg) > delta) mask[(y - c.y0) * w + (x - c.x0)] = 1;
  let ink = 0;
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    if (!mask[y * w + x]) continue;
    let v = 1; for (let k = y + 1; k < h && mask[k * w + x]; k++) v++;
    for (let k = y - 1; k >= 0 && mask[k * w + x]; k--) v++;
    let hRun = 1; for (let k = x + 1; k < w && mask[y * w + k]; k++) hRun++;
    for (let k = x - 1; k >= 0 && mask[y * w + k]; k--) hRun++;
    if (Math.max(v, hRun) >= TH.minRun) ink++;
  }
  return { ink, area: c.area, ratio: c.area ? ink / c.area : 0 };
}
function cluster(values, tol) {
  const s = [...values].sort((a, b) => a - b);
  const groups = [];
  for (const v of s) {
    const g = groups[groups.length - 1];
    if (g && v - g.last <= tol) { g.values.push(v); g.last = v; }
    else groups.push({ values: [v], last: v });
  }
  return groups.map((g) => ({ center: g.values.reduce((a, b) => a + b, 0) / g.values.length, n: g.values.length }));
}
const median = (xs) => {
  if (!xs.length) return NaN;
  const s = [...xs].sort((a, b) => a - b);
  return s.length % 2 ? s[(s.length - 1) / 2] : (s[s.length / 2 - 1] + s[s.length / 2]) / 2;
};
const steps = (ys) => {
  const u = [...new Set(ys.map((y) => Math.round(y * 2) / 2))].sort((a, b) => a - b);
  const d = [];
  for (let i = 1; i < u.length; i++) if (u[i] - u[i - 1] > 5) d.push(u[i] - u[i - 1]);
  return d;
};
// ---- checks ---------------------------------------------------------------
const results = [];
function check(name, explanation, fn) {
  try {
    const r = fn();
    results.push({ name, ok: !!r.ok, measured: r.measured ?? null, threshold: r.threshold ?? null, explanation, detail: r.detail ?? null });
  } catch (e) {
    results.push({ name, ok: false, measured: null, threshold: null, explanation, detail: `measurement error (fail closed): ${e && e.message}` });
  }
}
const r2 = (v) => Math.round(v * 100) / 100;

check("matched-config",
  "A matched pair must be the same frozen 1920x1080 desktop config on both sides with one selection and frozen clocks; a preview/other-viewport run cannot pass.",
  () => {
    const sel = metrics.selectedId;
    const problems = [];
    if (vw !== 1920 || vh !== 1080) problems.push(`viewport=${vw}x${vh} != 1920x1080`);
    if (cfg.deviceScaleFactor !== 1) problems.push(`dpr=${cfg.deviceScaleFactor}`);
    if ((metrics.rewrite?.measured?.zoomLevel ?? "") !== "100%") problems.push("rewrite zoom != 100%");
    if ((legacyDom.detailsNode ?? "<missing>") !== sel) problems.push(`legacy detailsNode=${legacyDom.detailsNode ?? "<missing>"} != metrics.selectedId`);
    if (!Array.isArray(legacyDom.rootIds) || !legacyDom.rootIds.length) problems.push("legacy dom.rootIds missing/empty");
    if ((metrics.rewrite?.stableHit?.id ?? "") !== sel) problems.push("rewrite hit id != metrics.selectedId");
    if (!metrics.legacy?.measured?.clockFrozen || !metrics.rewrite?.measured?.clockFrozen) problems.push("clock not frozen on both sides");
    if (legacyImg.width !== vw || legacyImg.height !== vh) problems.push("legacy PNG != viewport");
    if (rewriteImg.width !== vw || rewriteImg.height !== vh) problems.push("rewrite PNG != viewport");
    return { ok: !problems.length, measured: { viewport: `${vw}x${vh}`, selectedId: sel, legacyZoom: metrics.legacy?.measured?.zoomLevel, rewriteZoom: metrics.rewrite?.measured?.zoomLevel }, threshold: "1920x1080, dpr1, 100%, same selection, frozen clocks, PNG=viewport", detail: problems.length ? problems : null };
  });

check("full-height-canvas",
  "The rewrite forest must be a full-height branching WebGL surface, not a stub strip: canvas >= 55% viewport height, real GL context, buffer == css size, and cards laid out down to the canvas bottom.",
  () => {
    if (!canvasRect) throw new Error("metrics.rewrite.landmarks.canvasRect missing");
    const gl = metrics.rewrite?.gl || {};
    const css = metrics.rewrite?.measured?.canvasCssSize, buf = metrics.rewrite?.measured?.canvasBuffer;
    if (!gl.hasContext) throw new Error("WebGL2 context not active");
    if (!css || !buf || css.width !== buf.width || css.height !== buf.height) throw new Error("canvas buffer != css size");
    const hRatio = canvasRect.height / vh;
    let bottomFill = 0;
    if (hitPage.length) bottomFill = Math.max(...hitPage.map((h) => h.y + h.h - canvasRect.y)) / canvasRect.height;
    const ok = hRatio >= TH.canvasHeightRatio && bottomFill >= TH.canvasBottomFill && (ll.workspaceRect?.height ?? 0) >= 0.5 * vh;
    return { ok, measured: { canvasH: canvasRect.height, heightRatio: r2(hRatio), bottomFill: r2(bottomFill), legacyWorkspaceH: ll.workspaceRect?.height ?? null, gl: { w: gl.width, h: gl.height } }, threshold: `hRatio>=${TH.canvasHeightRatio}, bottomFill>=${TH.canvasBottomFill}` };
  });

check("inspector-aligned",
  "Both shells must dock a right-side inspector: near the top, tall enough, and its right edge aligned with the legacy inspector column within 64px.",
  () => {
    const ri = rl.inspectorRect, li = ll.inspectorRect;
    if (!ri || !li) throw new Error("inspectorRect missing on one side");
    const rRight = ri.x + ri.width, lRight = li.x + li.width;
    const edgeDelta = Math.abs(rRight - lRight);
    const ok = edgeDelta <= TH.inspectorEdgeDelta && ri.y <= TH.inspectorTop && ri.height >= TH.inspectorMinH && rRight <= vw;
    return { ok, measured: { rewrite: ri, legacy: li, edgeDelta: r2(edgeDelta) }, threshold: `edgeDelta<=${TH.inspectorEdgeDelta}px, y<=${TH.inspectorTop}, h>=${TH.inspectorMinH}` };
  });

check("multiple-columns",
  "Cards must form >=3 distinct left-right depth columns on BOTH surfaces spanning >=55% of the surface width (a stacked preview does not).",
  () => {
    if (!hitPage.length || !visibleLegacy.length && !legacyCards.length) throw new Error("no card geometry recorded");
    const rc = cluster(hitPage.map((h) => h.x), TH.columnTol);
    const lc = cluster(legacyCards.map((c) => c.rect.x), TH.columnTol);
    const span = canvasRect ? rc.length ? (rc[rc.length - 1].center - rc[0].center) / canvasRect.width : 0 : 0;
    const ok = rc.length >= TH.minColumns && lc.length >= TH.minColumns && span >= TH.columnSpanRatio;
    return { ok, measured: { rewriteColumns: rc.map((c) => r2(c.center)), legacyColumns: lc.map((c) => r2(c.center)), rewriteSpanRatio: r2(span) }, threshold: `>=${TH.minColumns} columns/side, span>=${TH.columnSpanRatio}` };
  });

check("parent-centered",
  "For every fixture parent with >=2 children visible as rewrite cards, the parent must be vertically centered over its children's span within 6px (the recorded layout invariant).",
  () => {
    const pairs = [];
    for (const [pid, kids] of childrenOf) {
      if (kids.length < 2) continue;
      const pr = hitById.get(pid);
      const kr = kids.map((k) => hitById.get(k)).filter(Boolean);
      if (!pr || kr.length < 2) continue;
      const spanMid = (Math.min(...kr.map((k) => k.y)) + Math.max(...kr.map((k) => k.y + k.h))) / 2;
      pairs.push({ parent: pid, delta: r2(Math.abs((pr.y + pr.h / 2) - spanMid)) });
    }
    if (pairs.length < 2) throw new Error(`only ${pairs.length} measurable multi-child parents (need >=2)`);
    const worst = Math.max(...pairs.map((q) => q.delta));
    return { ok: worst <= TH.centerTol, measured: { pairs: pairs.slice(0, 8), worst }, threshold: `<=${TH.centerTol}px, >=2 pairs` };
  });

check("no-card-overlap",
  "No two card rectangles may overlap on either surface (>4px^2 counts as a failure); branching layouts must keep cards distinct.",
  () => {
    const scan = (rects) => {
      let worst = 0, pairs = 0;
      for (let i = 0; i < rects.length; i++) for (let j = i + 1; j < rects.length; j++) {
        const a = rects[i], b = rects[j];
        const ox = Math.min(a.x + a.w, b.x + b.w) - Math.max(a.x, b.x);
        const oy = Math.min(a.y + a.h, b.y + b.h) - Math.max(a.y, b.y);
        if (ox > 1 && oy > 1) { pairs++; worst = Math.max(worst, ox * oy); }
      }
      return { pairs, worst: r2(worst) };
    };
    const rw = scan(hitPage);
    const lg = scan(legacyCards.map((c) => ({ ...c.rect })));
    return { ok: rw.worst <= TH.overlapMaxPx2 && lg.worst <= TH.overlapMaxPx2, measured: { rewrite: rw, legacy: lg }, threshold: `overlap<=${TH.overlapMaxPx2}px^2` };
  });
check("connector-ink",
  `For the first ${3} recorded roots with child geometry: the corridor between parent right edge and each child left edge must carry real connector pixels (>=${TH.connectorMinPx} px, >=${TH.connectorMinRatio} of corridor area, ink = channel distance >${TH.connectorInkDelta} from canvas bg) and >=${TH.connectorVsLegacy} of the legacy connector ink. A missing-lines render fails here.`,
  () => {
    const rootIds = legacyDom.rootIds || [];
    if (!canvasRect || !hitPage.length) throw new Error("no geometry to measure connectors");
    // Surface background = modal (dominant) color of the whole region: on both
    // surfaces the dark backdrop outnumbers card pixels, so this is robust
    // even where cards sit near the region edges (no hand-picked empty patch).
    const bg = modalColor(rewriteImg, { x: canvasRect.x, y: canvasRect.y, w: canvasRect.width, h: canvasRect.height }).color;
    const lBg = modalColor(legacyImg, { x: ll.workspaceRect?.x ?? 0, y: ll.workspaceRect?.y ?? 0, w: ll.workspaceRect?.width ?? vw, h: Math.min(vh, (ll.workspaceRect?.y ?? 0) + (ll.workspaceRect?.height ?? vh)) - (ll.workspaceRect?.y ?? 0) }).color;
    const legacyById = new Map(legacyCards.map((c) => [c.id, c.rect]));
    // A corridor is measurable only when BOTH endpoint centerlines (parent and
    // child card, vertical midpoints) are actually inside the respective
    // viewport of that surface — a root barely peeking into the bottom edge
    // has its connector OFFSCREEN and must not be judged on edge fragments.
    // Excluded corridors are still recorded with RAW ink counts + reason.
    const centerY = (r) => r.y + (r.h ?? r.height) / 2;
    const inViewY = (r, img) => centerY(r) >= 0 && centerY(r) <= img.height;
    const perRoot = [];
    const excluded = [];
    for (const rootId of rootIds) {
      if (perRoot.length >= 3) break;
      const kids = (childrenOf.get(rootId) || []).filter((k) => hitById.has(k));
      if (!kids.length) continue;
      const pr = hitById.get(rootId);
      const lr = legacyById.get(rootId);
      let rwInk = 0, rwArea = 0, lgInk = 0, lgArea = 0, visibleCorridors = 0;
      for (const kid of kids) {
        const cr = hitById.get(kid);
        // Corridor spans parent right edge -> child left edge, but the
        // triangleGuard px immediately after the PARENT's right edge are
        // excluded: the arrowhead triangle sits at the parent edge and is not
        // connector LINE ink. Run-based counting suppresses dotted-grid dots.
        const corridor = { x: pr.x + pr.w + 2 + TH.triangleGuard, y: Math.min(pr.y, cr.y), w: cr.x - 2 - (pr.x + pr.w + 2 + TH.triangleGuard), h: Math.max(pr.y + pr.h, cr.y + cr.h) - Math.min(pr.y, cr.y) };
        if (corridor.w <= 2 || corridor.h <= 2) throw new Error(`degenerate corridor ${rootId}->${kid}`);
        const rawRw = runInkStats(rewriteImg, corridor, bg, TH.connectorInkDelta);
        const lcr = legacyById.get(kid);
        let rawLg = null;
        if (lr && lcr) {
          const lcor = { x: lr.x + lr.width + 2 + TH.triangleGuard, y: Math.min(lr.y, lcr.y), w: lcr.x - 2 - (lr.x + lr.width + 2 + TH.triangleGuard), h: Math.max(lr.y + lr.height, lcr.y + lcr.height) - Math.min(lr.y, lcr.y) };
          if (lcor.w > 2 && lcor.h > 2) rawLg = runInkStats(legacyImg, lcor, lBg, TH.connectorInkDelta);
        }
        const rwInView = inViewY(pr, rewriteImg) && inViewY(cr, rewriteImg);
        const lgInView = rawLg !== null && inViewY(lr, legacyImg) && inViewY(lcr, legacyImg);
        if (!rwInView || !lgInView) {
          excluded.push({ root: rootId, child: kid,
            reason: !rwInView ? "endpoint centerline(s) offscreen in the rewrite viewport" : "endpoint centerline(s) offscreen in the legacy viewport",
            rewriteRawInk: rawRw.ink, legacyRawInk: rawLg ? rawLg.ink : null });
          continue;
        }
        rwInk += rawRw.ink; rwArea += rawRw.area;
        lgInk += rawLg.ink; lgArea += rawLg.area;
        visibleCorridors++;
      }
      if (!visibleCorridors) continue; // whole root offscreen: recorded in excluded
      const ratio = lgInk > 0 ? rwInk / lgInk : null;
      perRoot.push({ root: rootId, children: visibleCorridors, rewriteInk: rwInk, rewriteRatio: r2(rwInk / Math.max(1, rwArea) * 1000) / 1000, legacyInk: lgInk, ratioVsLegacy: ratio === null ? null : r2(ratio * 100) / 100 });
    }
    if (perRoot.length < 2) throw new Error(`only ${perRoot.length} roots with IN-VIEW connector corridors (need >=2); excluded: ${JSON.stringify(excluded.map((e) => e.root))}`);
    const ok = perRoot.every((q) => q.rewriteInk >= TH.connectorMinPx && q.rewriteRatio >= TH.connectorMinRatio && q.ratioVsLegacy !== null && q.ratioVsLegacy >= TH.connectorVsLegacy);
    return { ok, measured: { roots: perRoot, excludedOffscreen: excluded }, threshold: `per visible root: ink>=${TH.connectorMinPx}, ratio>=${TH.connectorMinRatio}, vsLegacy>=${TH.connectorVsLegacy}, >=2 visible roots` };
  });

check("typed-frames",
  `Per node kind with >=2 visible cards (canvas/session/agent): the frame ring sampled at card edges must have area (>=${TH.frameSamplesMin}px/kind), a distinct modal color between kinds (>=${TH.frameKindDelta} channel distance) and contrast vs the card interior (>=${TH.frameContrast}). Untyped/blank cards fail here.`,
  () => {
    const b = TH.frameBand;
    const byKind = new Map();
    // ONLY fully visible cards: a card clipped by the image edge or the GL
    // canvas bottom would put page/canvas BACKGROUND pixels into its edge
    // strips and corrupt the modal frame color (seen on clipped agent cards).
    for (const h of hitPage) {
      if (!fullyVisible(h)) continue;
      const k = kindOf.get(h.id);
      if (!k) continue;
      if (!byKind.has(k)) byKind.set(k, []);
      byKind.get(k).push(h);
    }
    const kinds = [...byKind.keys()].filter((k) => byKind.get(k).length >= 2);
    if (kinds.length < 2) throw new Error(`fully-visible kinds with >=2 cards: [${kinds.join(",")}] (need >=2)`);
    const summary = {};
    for (const k of kinds) {
      let ringSamples = 0;
      const ringBuckets = new Map();
      const interior = { s: [0, 0, 0], n: 0 };
      for (const h of byKind.get(k)) {
        const strips = [
          { x: h.x + 10, y: h.y, w: h.w - 20, h: b }, { x: h.x + 10, y: h.y + h.h - b, w: h.w - 20, h: b },
          { x: h.x, y: h.y + 10, w: b, h: h.h - 20 }, { x: h.x + h.w - b, y: h.y + 10, w: b, h: h.h - 20 },
        ];
        for (const s of strips) {
          const c = clampRect(rewriteImg, s);
          for (let y = c.y0; y < c.y1; y++) for (let x = c.x0; x < c.x1; x++) {
            const q = px(rewriteImg, x, y);
            const key = `${q[0] >> 3},${q[1] >> 3},${q[2] >> 3}`;
            const e = ringBuckets.get(key);
            if (e) { e.n++; e.s[0] += q[0]; e.s[1] += q[1]; e.s[2] += q[2]; } else ringBuckets.set(key, { n: 1, s: q.slice() });
            ringSamples++;
          }
        }
        const im = modalColor(rewriteImg, { x: h.x + 14, y: h.y + 32, w: h.w - 28, h: h.h - 48 });
        interior.s[0] += im.color[0] * im.area; interior.s[1] += im.color[1] * im.area; interior.s[2] += im.color[2] * im.area;
        interior.n += im.area;
      }
      let best = null;
      for (const e of ringBuckets.values()) if (!best || e.n > best.n) best = e;
      const ring = best.s.map((v) => v / best.n);
      const inner = interior.s.map((v) => v / interior.n);
      summary[k] = { cards: byKind.get(k).length, ringSamples, ringColor: ring.map((v) => Math.round(v)), interiorLum: Math.round(lum(inner)), contrast: Math.round(cdist(ring, inner)) };
    }
    let minPairDelta = Infinity;
    for (let i = 0; i < kinds.length; i++) for (let j = i + 1; j < kinds.length; j++) {
      const a = summary[kinds[i]].ringColor, bb = summary[kinds[j]].ringColor;
      minPairDelta = Math.min(minPairDelta, cdist(a, bb));
    }
    const ok = Object.values(summary).every((s) => s.ringSamples >= TH.frameSamplesMin && s.contrast >= TH.frameContrast) && minPairDelta >= TH.frameKindDelta;
    return { ok, measured: { kinds: summary, minPairDelta: minPairDelta === Infinity ? null : Math.round(minPairDelta) }, threshold: `samples>=${TH.frameSamplesMin}, contrast>=${TH.frameContrast}, kindDelta>=${TH.frameKindDelta}` };
  });

check("card-ink",
  `Per-card title/detail text ink and activity tiles must exist on most cards (title>=${TH.titleInkMin}px on >=${TH.cardShareTitle}, detail>=${TH.titleDetailInkMin}px on >=${TH.cardShareDetail}, activity>=${TH.activityInkMin}px on >=${TH.cardShareActivity} of cards, >=${TH.activityTilesMin} tiles total). EVERY fully visible card must carry title text ink (a blank card fails). Activity tiles need >=${TH.tileChromaMin} chromatic (channel spread >=${TH.tileChromaSpread}) bright pixels each — identical pure-white hollow rings have zero chroma and fail — and no tile may be a blank white fill (white <=${TH.whiteFillCap} of the zone).`,
  () => {
    if (!hitPage.length) throw new Error("no card hits");
    let titleOk = 0, detailOk = 0, activityOk = 0, tiles = 0;
    let maxWhiteFill = 0;
    const sample = [];
    const missingText = [];
    const tileSigs = new Map();
    for (const h of hitPage) {
      const inner = modalColor(rewriteImg, { x: h.x + 6, y: h.y + 6, w: h.w - 12, h: h.h - 12 }).color;
      const innerL = lum(inner);
      const title = inkStats(rewriteImg, { x: h.x + 8, y: h.y + 4, w: h.w - 16, h: 22 }, inner, TH.inkDelta).ink;
      const detail = inkStats(rewriteImg, { x: h.x + 8, y: h.y + 64, w: h.w - 16, h: 32 }, inner, TH.inkDelta).ink;
      if (title < TH.titleInkMin && fullyVisible(h)) missingText.push({ id: h.id, title });
      const zone = { x: h.x + 16, y: h.y + 28, w: 60, h: 50 };
      const zc = clampRect(rewriteImg, zone);
      let bright = 0, white = 0, chroma = 0;
      let sigN = 0; const sigs = new Map();
      for (let y = zc.y0; y < zc.y1; y++) for (let x = zc.x0; x < zc.x1; x++) {
        const q = px(rewriteImg, x, y);
        const spread = Math.max(...q) - Math.min(...q);
        if (lum(q) > innerL + 28) {
          bright++;
          if (spread >= TH.tileChromaSpread) {
            chroma++;
            const key = `${q[0] >> 4},${q[1] >> 4},${q[2] >> 4}`;
            const e = sigs.get(key); if (e) e.n++; else sigs.set(key, { n: 1 });
            sigN++;
          }
        }
        if (lum(q) >= 235 && spread <= 14) white++;
      }
      // per-tile dominant chromatic signature feeds the variety census
      let dom = null;
      for (const e of sigs.values()) if (!dom || e.n > dom.n) dom = e;
      if (dom) {
        const top = [...sigs.entries()].sort((a, b) => b[1].n - a[1].n)[0][0];
        tileSigs.set(top, (tileSigs.get(top) ?? 0) + 1);
      }
      const whiteFill = zc.area ? white / zc.area : 0;
      maxWhiteFill = Math.max(maxWhiteFill, whiteFill);
      if (title >= TH.titleInkMin) titleOk++;
      if (detail >= TH.titleDetailInkMin) detailOk++;
      // an activity tile only counts when it has real ink AND real chroma:
      // a hollow white ring (spread ~0) is not a valid activity tile.
      if (bright >= TH.activityInkMin && chroma >= TH.tileChromaMin) { activityOk++; tiles++; }
      const sampleEntry = { id: h.id, title, detail, bright, chroma, whiteFill: r2(whiteFill * 100) / 100 };
      if (sample.length < 6) sample.push(sampleEntry);
    }
    const n = hitPage.length;
    const distinctTileSigs = tileSigs.size;
    const ok = titleOk / n >= TH.cardShareTitle && detailOk / n >= TH.cardShareDetail
      && activityOk / n >= TH.cardShareActivity && tiles >= TH.activityTilesMin
      && maxWhiteFill <= TH.whiteFillCap && missingText.length === 0 && distinctTileSigs >= 1;
    return { ok, measured: { cards: n, titleOk, detailOk, activityOk, tiles, maxWhiteFill: r2(maxWhiteFill * 100) / 100, missingText, distinctTileSigs, tileSigCounts: [...tileSigs.entries()].slice(0, 8).map(([k, v]) => ({ sig: k, tiles: v })), sample }, threshold: `title>=${TH.cardShareTitle}, detail>=${TH.cardShareDetail}, activity>=${TH.cardShareActivity}, tiles>=${TH.activityTilesMin}, per-tile chroma>=${TH.tileChromaMin}, whiteFill<=${TH.whiteFillCap}, missingText=0 on fully visible` };
  });

check("geometry-parity",
  `Physical card placement parity on the SAME in-viewport control set: only cards fully inside the viewport on a side enter the comparison (GL __dfHits are clipped to the canvas; legacy DOM rects include offscreen scroll rows — comparing those is invalid). Requires >=${TH.minMatchedColumns} columns present on BOTH sides and >=${TH.minSharedCards} shared fully-visible card ids; per shared id the page x/y placement delta must be <=${TH.placementTol}px and w/h <=${TH.sizeTol}px; median row pitch parity <=${TH.pitchTol}px. Missing/offscreen cards are reported, never silently dropped.`,
  () => {
    if (!canvasRect || !hitPage.length || !legacyCards.length) throw new Error("geometry missing on one side");
    // In-viewport controls: fully visible on each side (no clipped/partial).
    const rwVis = hitPage.filter(fullyVisible);
    const lgVis = legacyCards.filter((c) => c.rect.x >= 0 && c.rect.y >= 0
      && c.rect.x + c.rect.width <= legacyImg.width
      && c.rect.y + c.rect.height <= legacyImg.height);
    if (!rwVis.length || !lgVis.length) throw new Error("no fully in-viewport cards on one side");
    const legacyById = new Map(legacyCards.map((c) => [c.id, c.rect]));
    const shared = rwVis.filter((h) => legacyById.has(h.id)).map((h) => {
      const l = legacyById.get(h.id);
      return { id: h.id, dx: r2(h.x - l.x), dy: r2(h.y - l.y), dw: r2(h.w - l.width), dh: r2(h.h - l.height), rw: { x: r2(h.x), y: r2(h.y) }, lg: { x: r2(l.x), y: r2(l.y) } };
    });
    // offscreen/coverage debug: cards visible on only one side are reported,
    // not compared — hiding them would fake parity.
    const rwOnly = hitPage.filter((h) => !legacyById.has(h.id)).map((h) => h.id);
    const lgVisIds = new Set(lgVis.map((c) => c.id));
    const lgOnly = lgVis.filter((c) => !hitById.has(c.id)).map((c) => c.id);
    if (shared.length < TH.minSharedCards) throw new Error(`only ${shared.length} shared fully-in-viewport cards (need >=${TH.minSharedCards}); rwVis=${rwVis.length} lgVis=${lgVis.length}`);
    // columns from the SAME shared control set on both sides:
    const rc = cluster(shared.map((s) => s.rw.x), TH.columnTol);
    const lc = cluster(shared.map((s) => s.lg.x), TH.columnTol);
    const matchedColumns = rc.filter((rcg) => lc.some((lcg) => Math.abs(rcg.center - lcg.center) <= TH.columnTol)).length;
    const worstPlacement = shared.reduce((m, s) => Math.max(m, Math.abs(s.dx), Math.abs(s.dy)), 0);
    const sizeDelta = shared.reduce((m, s) => Math.max(m, Math.abs(s.dw), Math.abs(s.dh)), 0);
    const rPitch = median(steps(rwVis.map((h) => h.y)));
    const lPitch = median(steps(lgVis.map((c) => c.rect.y)));
    const pitchDelta = Number.isFinite(rPitch) && Number.isFinite(lPitch) && lPitch > 0 ? Math.abs(rPitch - lPitch) : Infinity;
    const ok = matchedColumns >= TH.minMatchedColumns && worstPlacement <= TH.placementTol
      && sizeDelta <= TH.sizeTol && pitchDelta <= TH.pitchTol;
    return { ok,
      measured: { sharedCards: shared.slice(0, 16), sharedCount: shared.length, matchedColumns, rewriteColumns: rc.map((c) => r2(c.center)), legacyColumns: lc.map((c) => r2(c.center)), worstPlacement: r2(worstPlacement), sizeDelta: r2(sizeDelta), rewritePitch: r2(rPitch), legacyPitch: r2(lPitch), pitchDelta: pitchDelta === Infinity ? null : r2(pitchDelta), debug: { rwVisOnly: rwOnly, lgVisOnly: lgOnly, rwVisCount: rwVis.length, lgVisCount: lgVis.length } },
      threshold: `matchedColumns>=${TH.minMatchedColumns}, per-card dx/dy<=${TH.placementTol}px, w/h<=${TH.sizeTol}px, pitch<=${TH.pitchTol}px, shared>=${TH.minSharedCards}` };
  });

check("ink-stats",
  `Neither surface may be blank: canvas-region ink ratio >=${TH.inkRatioMin} each; rewrite ink within [${TH.inkVsLegacyMin}x, ${TH.inkVsLegacyMax}x] of legacy (different renderers, same content); no all-white canvas (near-white share <=${TH.regionWhiteCap}).`,
  () => {
    if (!canvasRect || !ll.workspaceRect) throw new Error("surface rects missing");
    const rwR = clampRect(rewriteImg, { x: canvasRect.x, y: canvasRect.y, w: canvasRect.width, h: canvasRect.height });
    const lR = clampRect(legacyImg, { x: ll.workspaceRect.x, y: Math.max(0, ll.workspaceRect.y), w: ll.workspaceRect.width, h: Math.min(vh, ll.workspaceRect.y + ll.workspaceRect.height) - Math.max(0, ll.workspaceRect.y) });
    if (!rwR.area || !lR.area) return { ok: false, measured: { rewriteRegion: rwR, legacyRegion: lR }, detail: "degenerate surface region (empty after clamping to the image)" };
    const rwBg = modalColor(rewriteImg, { x: rwR.x0, y: rwR.y0, w: rwR.x1 - rwR.x0, h: rwR.y1 - rwR.y0 });
    const lBg = modalColor(legacyImg, { x: lR.x0, y: lR.y0, w: lR.x1 - lR.x0, h: lR.y1 - lR.y0 });
    const rwInk = inkStats(rewriteImg, { x: rwR.x0, y: rwR.y0, w: rwR.x1 - rwR.x0, h: rwR.y1 - rwR.y0 }, rwBg.color, TH.connectorInkDelta);
    const lInk = inkStats(legacyImg, { x: lR.x0, y: lR.y0, w: lR.x1 - lR.x0, h: lR.y1 - lR.y0 }, lBg.color, TH.connectorInkDelta);
    const ratio = lInk.ratio > 0 ? rwInk.ratio / lInk.ratio : Infinity;
    const zc = clampRect(rewriteImg, { x: rwR.x0, y: rwR.y0, w: rwR.x1 - rwR.x0, h: rwR.y1 - rwR.y0 });
    let white = 0;
    for (let y = zc.y0; y < zc.y1; y += 2) for (let x = zc.x0; x < zc.x1; x += 2) {
      const q = px(rewriteImg, x, y);
      if (lum(q) >= 235 && Math.max(...q) - Math.min(...q) <= 14) white++;
    }
    const whiteShare = (zc.area / 4) ? white / (zc.area / 4) : 0;
    const ok = rwInk.ratio >= TH.inkRatioMin && lInk.ratio >= TH.inkRatioMin && ratio >= TH.inkVsLegacyMin && ratio <= TH.inkVsLegacyMax && whiteShare <= TH.regionWhiteCap;
    return { ok, measured: { rewriteInkRatio: r2(rwInk.ratio * 1000) / 1000, legacyInkRatio: r2(lInk.ratio * 1000) / 1000, ratio: r2(ratio * 100) / 100, rewriteWhiteShare: r2(whiteShare * 1000) / 1000 }, threshold: `ink>=${TH.inkRatioMin} each, ratio in [${TH.inkVsLegacyMin},${TH.inkVsLegacyMax}], white<=${TH.regionWhiteCap}` };
  });

// ---- output ---------------------------------------------------------------
// [M6-CONNECTION-GATE-20261225-1141] + K8 health gate: offline geometry proof
// is NEVER accepted as a healthy pair unless the run itself carries real
// health facts. Fail closed on: failure.json present; assertion set
// missing/empty or any failed assertion; legacy.measured.connection not
// exactly "live"; rewrite.measured.connection not exactly "connected";
// metrics.health.{legacy,rewrite} missing or lacking a REAL gate (ok=true,
// matching side, correct state, everReady===true, latched falsy, no fault,
// no skip/bypass) at EACH of readiness / post-select / pre-settle /
// post-settle / final; non-integer or missing server stats; wsConnections or
// sseConnections below 1; unsafe counts that are not exactly zero. Old pre-gate evidence (e.g. the 103229Z r8
// visual checkpoint) stays old and fails here, as expected. The 11 earlier
// independent proof checks and thresholds are untouched.
const HEALTH_PHASES = ["readiness", "post-select", "pre-settle", "post-settle", "final"];
check("healthy-pair",
  "[M6-CONNECTION-GATE-20261225-1141/K8] The pair run must be provably healthy at READINESS, POST-SELECT, PRE-SETTLE, POST-SETTLE and FINAL on BOTH sides: real gates only (ok=true, matching side, state live for legacy / connected for rewrite, everReady=true, latched falsy, no fault, no skipped/bypassed gate), no failure.json, complete all-passing assertion set, exact measured connection states, integer server stats with wsConnections>=1 and exactly-zero unsafe counts. Offline geometry alone is never accepted as healthy.",
  () => {
    const problems = [];
    const failurePath = path.join(pairDir, "failure.json");
    let failure = null;
    if (fs.existsSync(failurePath)) {
      try { failure = JSON.parse(fs.readFileSync(failurePath, "utf8")); } catch { failure = "<unreadable>"; }
      problems.push("failure.json present — the pair run itself failed");
    }
    const assertions = metrics.assertions;
    if (!Array.isArray(assertions) || !assertions.length) problems.push("assertion set missing or empty");
    else {
      const failedA = assertions.filter((a) => !a || a.ok !== true).map((a) => (a && a.name) || "<unnamed>");
      if (failedA.length) problems.push(`failed assertions: ${failedA.slice(0, 8).join(", ")}`);
    }
    const lConn = metrics.legacy?.measured?.connection;
    const rConn = metrics.rewrite?.measured?.connection;
    if (lConn !== "live") problems.push(`legacy.measured.connection=${JSON.stringify(lConn ?? null)} != "live"`);
    if (rConn !== "connected") problems.push(`rewrite.measured.connection=${JSON.stringify(rConn ?? null)} != "connected"`);
    // REAL gates per side at readiness/post-select/pre-settle/post-settle/final.
    const health = metrics.health || {};
    const gateSummary = {};
    for (const side of ["legacy", "rewrite"]) {
      const expectedState = side === "legacy" ? "live" : "connected";
      const gates = health[side];
      if (!Array.isArray(gates) || !gates.length) {
        problems.push(`metrics.health.${side} missing or not a non-empty array of real gates`);
        gateSummary[side] = { found: [] };
        continue;
      }
      const phasesFound = [];
      for (const g of gates) {
        const ph = g && typeof g === "object" ? g.phase : "<malformed>";
        if (!g || typeof g !== "object") { problems.push(`metrics.health.${side}: non-object gate entry`); continue; }
        if (ph && HEALTH_PHASES.includes(ph)) phasesFound.push(ph);
        if (g.ok !== true) problems.push(`${side} gate(${ph}) ok!==true`);
        if (g.side !== side) problems.push(`${side} gate(${ph}) side=${JSON.stringify(g.side ?? null)} mismatch`);
        if (g.state !== expectedState) problems.push(`${side} gate(${ph}) state=${JSON.stringify(g.state ?? null)} != "${expectedState}"`);
        if (g.everReady !== true) problems.push(`${side} gate(${ph}) everReady!==true`);
        if (g.latched) problems.push(`${side} gate(${ph}) latched truthy`);
        if (g.fault) problems.push(`${side} gate(${ph}) fault truthy`);
        if (g.skipped === true || g.bypassed === true) problems.push(`${side} gate(${ph}) skipped/bypassed`);
      }
      for (const phase of HEALTH_PHASES) {
        if (!phasesFound.includes(phase)) problems.push(`${side}: no real gate at phase "${phase}"`);
      }
      gateSummary[side] = { gateCount: gates.length, phasesFound };
    }
    const ss = metrics.serverStats || {};
    if (typeof ss.sseConnections !== "number" || !Number.isInteger(ss.sseConnections) || ss.sseConnections < 1) problems.push("serverStats.sseConnections missing, non-integer or <1");
    if (typeof ss.wsConnections !== "number" || !Number.isInteger(ss.wsConnections) || ss.wsConnections < 1) problems.push("serverStats.wsConnections missing, non-integer or <1");
    for (const k of ["protocolViolations", "httpErrors", "hostViolations"]) {
      if (typeof ss[k] !== "number" || !Number.isInteger(ss[k])) problems.push(`serverStats.${k} missing or non-integer`);
      else if (ss[k] > 0) problems.push(`serverStats.${k}=${ss[k]} (must be exactly zero)`);
    }
    return { ok: !problems.length,
      measured: { legacyConnection: lConn ?? null, rewriteConnection: rConn ?? null,
        assertionCount: Array.isArray(assertions) ? assertions.length : 0,
        healthGates: gateSummary, phasesRequired: HEALTH_PHASES,
        serverStats: { sseConnections: ss.sseConnections ?? null, wsConnections: ss.wsConnections ?? null, protocolViolations: ss.protocolViolations ?? null, httpErrors: ss.httpErrors ?? null, hostViolations: ss.hostViolations ?? null },
        failure: failure === null ? null : (typeof failure === "string" ? failure : JSON.stringify(failure).slice(0, 300)) },
      threshold: `no failure.json; assertions present+all ok; legacy "live" / rewrite "connected"; real gates at ${HEALTH_PHASES.join(", ")} per side (ok, side, state, everReady, !latched, !fault, !skipped); integer sseConnections>=1 + integer wsConnections>=1; zero unsafe counts` };
  });

const failed = results.filter((r) => !r.ok).length;
const out = {
  tool: "e2e/m6/proofs.mjs", schema: 1, pairDir,
  inputs: {
    metricsSha256: sha(fs.readFileSync(path.join(pairDir, "metrics.json"))),
    fixtureSha256: sha(fs.readFileSync(path.join(pairDir, "fixture.json"))),
    legacyPngSha256: sha(legacyBuf), rewritePngSha256: sha(rewriteBuf),
    legacyPng: `${legacyImg.width}x${legacyImg.height}`, rewritePng: `${rewriteImg.width}x${rewriteImg.height}`,
  },
  summary: { total: results.length, passed: results.length - failed, failed },
  ok: failed === 0,
  results,
};
process.stdout.write(JSON.stringify(out, null, 2) + "\n");
process.exit(failed === 0 ? 0 : 1);