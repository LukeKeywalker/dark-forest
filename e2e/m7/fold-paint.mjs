// DarkForest M7 fold-paint oracle — REAL e2e module ([M7-RESTORE-FOLDS]).
// Owner: THIS FILE ONLY. Independent real-browser PAINT regression oracle:
//   measureFoldMotion({page, runDir, rootId})
//     -> {motion:{ok,detail}, reversal:{ok,detail}, shots, summaryPath}
//
// GROUNDED STATIC READS: forest.js 304-335/399-413/481-519/652-691/738-847
// (smoothstep t*t*(3-2t); enter/retained 390ms, exit 290ms; stagger
// min(48,144/(maxLevel-1)) + min(depthDelay/2, sibling*10); retiring
// graphics paint-only inert); M7FoldMotion.scala (reversal re-animates from
// the LAST PAINTED pose incl. alpha<1); M6Window bridge (rAF-tick
// sample(now), one exact settle); ForestApp 1795-1830 (onClick ->
// canvas-local CSS -> hitTestFold FIRST -> toggleFold); ProgressiveScene
// (__dfHits viewport-clipped; __dfM6Folds footprints; folds NON-instanced,
// cards/text drawArraysInstanced).
//
// MEASUREMENT (real painted pixels, observation-only): wrap
// WebGL2RenderingContext.prototype.drawArraysInstanced (frame counter) +
// window.requestAnimationFrame; after the scene callback IN THE SAME rAF
// TURN (only valid readPixels window, preserveDrawingBuffer=false) capture
// a LIMITED crop around the folded subtree + hits filtered to interest ids.
// Full RGBA stays IN PAGE until all gestures complete (NO base64 streaming
// mid-gesture; only LIGHT metadata {t,hits,rootFold} is polled to schedule
// the reclick promptly ~70-100ms after children-gone — test latency).
// Originals restored in finally. No PNG encoding until gestures complete.
//
// PRE-ACK SEMANTICS (coordinator-measured): right after the fold click the
// first live-hit frames are PRE-ACK for the previous watch — children
// still live, NO movement; they must sit in the ORIGINAL pre-fold geometry
// and are NEVER counted as exit-inert failures. The inert assertion starts
// at the FIRST APPLIED no-child exit frame (first live rows replacement,
// exiting parent still ink) and covers EVERY frame thereafter.
//
// PIXEL TARGET: the TOPMOST BROAD purple border of upper child agent:r1-a2
// (#bd93d3 stroke over bg [18,30,25]: b>=60 catches ~0.25 alpha; 2-3px
// vertical strip PEAK row avoids half-ink edge subpixel; >=60 px/row
// excludes thin connectors). Displacement destination is the parent's TOP
// CENTER (rootHit.x + rootHit.w/2, rootHit.y) — scan and dest are both
// TOP CENTER (measured travel ~463px; preserve >=25%). Canonical explicit
// targets now restore the child: final X AND Y within 2px of the ORIGINAL
// pre-fold pose (observed (368,173.5)) for BOTH direct expand and reversal,
// plus the final PURPLE FRAME scan x/y within 2px of ORIGINAL; stability
// gates kept. Pre-ACK frames must hold ALL measured IDs at original poses;
// from the first disappearing painted pose NO descendant hit AND no nested
// retiring fold markers may remain. Reversal turnaround is tracked relative
// to the DEEPEST PAINTED INWARD scan across the reclick (inward frames may
// continue after the second click until the second WS reply), requiring
// multiple inward + outward samples and reversal BEFORE fully gone.
// Turn continuity is checked in ALL ACTUAL frames, NOT just filtered
// scans (r3 false-green: blank frames between scans counted as <=4):
// NO fully-absent child ink (no purple border AND no broad residual ink)
// inside the directional turn; a repeated HELD pose while awaiting the
// real WS is allowed (not a gap). Explicit gap counts are saved. The
// reclick is scheduled on WALL time (~65-80ms after the metadata first
// children-gone, never an extra full frame past 80ms) and the ACTUAL
// dispatch is captured in-page (capture-phase click listener +
// performance.now) to prove mid-exit. Cost control: captures keep typed
// arrays IN PAGE (cap-bounded); base64 conversion happens only in
// drainFull AFTER all gestures (no synchronous btoa stall inside rAF).
// No test-animation mock anywhere.
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import { buildRealFixture } from "../m6/real-fixture.mjs";

const HARD_BUDGET_MS = 38000;
const MOTION_WINDOW_MS = 900; // fixed real-time capture window per click
const REV_HOLD_MS = 800; // reversal hold after the single reclick
const REV_G1_CAP_MS = 600; // reclick cap (watch-applied latency headroom)
const RECICK_DELAY_MS = 70; // WALL deadline ~65-80ms after children-gone meta
const POLL_META_MS = 10; // light-metadata poll (prompt wall-clock reclick)
const RESIDUAL_BROAD_MIN = 10; // broad residual child-band ink (visible)
const PROBE_MAX_CAPTURES = 260; // in-page typed-array cap (honest drops)
const PROBE_MAX_BYTES = 268435456; // 256 MiB in-page RGBA budget
const CAP_THROTTLE_MS = 8;
const PURPLE_B_MIN = 60; // stroke #bd93d3 b=211 over bg b=25: ~0.25 alpha
const PURPLE_STRIP = 3; // 2-3px strip peak avoids half-ink edge subpixel
const PURPLE_BROAD_MIN = 60; // broad horizontal border row (px)
const INK_DMAX = 30;
const PARENT_STABLE_PX = 2;
const POS_TOL_PX = 2;
const GEOM_TOL_PX = 2; // pre-ACK "original geometry, NO movement"
const REQUIRED_KEYS = ["agent:r1-a2", "session:r1-s3"]; // r2 baseline visible

// ------------------------------------------------------------- PNG (RGB)
let CRC_TABLE = null;
function crc32(buf) {
  if (!CRC_TABLE) {
    CRC_TABLE = new Int32Array(256);
    for (let n = 0; n < 256; n += 1) {
      let c = n;
      for (let k = 0; k < 8; k += 1) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
      CRC_TABLE[n] = c;
    }
  }
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i += 1) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}
function chunk(type, data) {
  const len = Buffer.alloc(4); len.writeUInt32BE(data.length);
  const body = Buffer.concat([Buffer.from(type, "ascii"), data]);
  const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(body));
  return Buffer.concat([len, body, crc]);
}
function pngEncodeRgb(width, height, rgb) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0); ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8; ihdr[9] = 2;
  const stride = width * 3;
  const raw = Buffer.alloc((stride + 1) * height);
  for (let y = 0; y < height; y += 1) {
    raw[y * (stride + 1)] = 0;
    rgb.copy(raw, y * (stride + 1) + 1, y * stride, (y + 1) * stride);
  }
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk("IHDR", ihdr),
    chunk("IDAT", zlib.deflateSync(raw, { level: 6 })),
    chunk("IEND", Buffer.alloc(0)),
  ]);
}

// ------------------------------------------------------------- page probe
// Full RGBA accumulates IN PAGE (drainFull once after all gestures);
// drainMeta returns LIGHT frames only (t/hits/rootFold) for scheduling.
const PROBE_INSTALL = `(function () {
  if (window.__dfFoldProbe) { try { window.__dfFoldProbe.restore(); } catch (e) {} }
  var P = { enabled: false, draws: 0, lastDraws: 0, lastCap: 0, metaSeen: 0,
            bytes: 0, dropped: 0, clicks: [],
            gl: null, ratio: 1, crop: null, ids: [], captures: [] };
  var clickRec = function (ev) {
    try { P.clicks.push({ t: performance.now(), wall: Date.now(), x: ev.clientX, y: ev.clientY }); } catch (e0) {}
  };
  window.addEventListener("click", clickRec, true); // capture phase, observation-only
  var proto = window.WebGL2RenderingContext && window.WebGL2RenderingContext.prototype;
  var origDraw = proto ? proto.drawArraysInstanced : null;
  var origRaf = window.requestAnimationFrame.bind(window);
  var drawWrap = null;
  if (origDraw) {
    drawWrap = function (a, b, c, d) { P.draws += 1; return origDraw.call(this, a, b, c, d); };
    proto.drawArraysInstanced = drawWrap;
  }
  P.capture = function (t) {
    if (!P.enabled || !P.crop || !P.gl) return;
    if (P.draws === P.lastDraws || t - P.lastCap < ${CAP_THROTTLE_MS}) return;
    P.lastDraws = P.draws; P.lastCap = t;
    try {
      var c = P.crop, g = P.gl;
      var dx0 = Math.max(0, Math.round(c.x0 * P.ratio));
      var dy0 = Math.max(0, Math.round(c.y0 * P.ratio));
      var dx1 = Math.min(g.drawingBufferWidth, Math.round(c.x1 * P.ratio));
      var dy1 = Math.min(g.drawingBufferHeight, Math.round(c.y1 * P.ratio));
      var w = dx1 - dx0, h = dy1 - dy0;
      if (w <= 0 || h <= 0) return;
      // Cap-bounded typed arrays IN PAGE; NO synchronous btoa inside rAF
      // (that stall distorted real frame cadence). base64 only in drainFull.
      if (P.captures.length >= ${PROBE_MAX_CAPTURES} || P.bytes + w * h * 4 > ${PROBE_MAX_BYTES}) {
        P.dropped += 1;
        return;
      }
      var buf = new Uint8Array(w * h * 4);
      g.readPixels(dx0, g.drawingBufferHeight - dy1, w, h, g.RGBA, g.UNSIGNED_BYTE, buf);
      P.bytes += buf.length;
      var hits = [];
      try {
        var raw = window.__dfHits;
        var arr = typeof raw === "string" ? JSON.parse(raw) : raw;
        if (Array.isArray(arr)) {
          for (var i = 0; i < arr.length; i += 1) {
            var e = arr[i];
            if (e && P.ids.indexOf(e.id) >= 0) hits.push([e.id, e.x, e.y, e.w, e.h]);
          }
        }
      } catch (e2) {}
      var foldIds = [];
      try {
        var fr = window.__dfM6Folds;
        var fa = typeof fr === "string" ? JSON.parse(fr) : fr;
        if (Array.isArray(fa)) for (var j = 0; j < fa.length; j += 1)
          if (fa[j] && P.ids.indexOf(fa[j].id) >= 0) foldIds.push(fa[j].id);
      } catch (e3) {}
      // GL NEW TREE planner area: sample the ACTUAL window.__dfPlanner
      // [x,y,w,h] CSS rect IFF it intersects this capture; bandInk skips
      // ONLY those exact pixels (the moving planner is NOT child ink).
      var plannerClip = null;
      try {
        var pr = window.__dfPlanner;
        var pa = typeof pr === "string" ? JSON.parse(pr) : pr;
        if (Array.isArray(pa) && pa.length >= 4 && typeof pa[0] === "number") {
          var plx = pa[0], ply = pa[1], plw = pa[2], plh = pa[3];
          if (plx < c.x1 && plx + plw > c.x0 && ply < c.y1 && ply + plh > c.y0) {
            plannerClip = [plx * P.ratio - dx0, ply * P.ratio - dy0,
              (plx + plw) * P.ratio - dx0, (ply + plh) * P.ratio - dy0];
          }
        }
      } catch (e6) {}
      P.captures.push({ t: t, w: w, h: h, buf: buf, ratio: P.ratio,
        hits: hits, foldIds: foldIds, rootFold: foldIds.indexOf(P.ids[0]) >= 0,
        planner: plannerClip });
    } catch (e4) { /* capture fault: silent; gates fail closed */ }
  };
  window.requestAnimationFrame = function (cb) {
    return origRaf(function (t) {
      var r = cb(t);
      try { P.capture(typeof t === "number" ? t : performance.now()); } catch (e5) {}
      return r;
    });
  };
  P.drainMeta = function () {
    var out = [];
    for (var i = P.metaSeen; i < P.captures.length; i += 1) {
      var c = P.captures[i];
      out.push({ t: c.t, hits: c.hits, rootFold: c.rootFold });
    }
    P.metaSeen = P.captures.length;
    return out;
  };
  // AFTER all gestures: convert typed arrays to base64 here (no rAF
  // stall), reset counters, return the captured click dispatches.
  P.drainFull = function () {
    var out = [];
    for (var i = 0; i < P.captures.length; i += 1) {
      var c = P.captures[i];
      var bin = "", CH = 0x8000;
      for (var o = 0; o < c.buf.length; o += CH)
        bin += String.fromCharCode.apply(null, c.buf.subarray(o, o + CH));
      out.push({ t: c.t, w: c.w, h: c.h, b64: btoa(bin), ratio: c.ratio,
        hits: c.hits, foldIds: c.foldIds, rootFold: c.rootFold,
        planner: c.planner || null });
    }
    var res = { caps: out, dropped: P.dropped, clicks: P.clicks };
    P.captures = []; P.bytes = 0; P.dropped = 0; P.metaSeen = 0; P.clicks = [];
    return res;
  };
  P.setGl = function (canvas) {
    P.gl = canvas.getContext("webgl2");
    P.ratio = P.gl ? P.gl.drawingBufferWidth / Math.max(1, canvas.clientWidth) : 1;
  };
  P.restore = function () {
    P.enabled = false;
    if (drawWrap && proto) proto.drawArraysInstanced = origDraw;
    window.requestAnimationFrame = origRaf;
    window.removeEventListener("click", clickRec, true);
  };
  window.__dfFoldProbe = P;
  return true;
})()`;

// ------------------------------------------------------------- helpers
function descendantsOf(rootId) {
  const fx = buildRealFixture({});
  const kids = new Map();
  for (const n of fx.nodes) {
    if (n.parent) {
      if (!kids.has(n.parent)) kids.set(n.parent, []);
      kids.get(n.parent).push(n.id);
    }
  }
  const subtree = (id) => {
    const out = [];
    const stack = [...(kids.get(id) || [])];
    while (stack.length) {
      const x = stack.pop();
      out.push(x);
      for (const k of kids.get(x) || []) stack.push(k);
    }
    return out;
  };
  return { descendants: subtree(rootId), required: [...REQUIRED_KEYS, ...REQUIRED_KEYS.flatMap(subtree)] };
}
const dmaxPx = (r, g, b, bg) =>
  Math.max(Math.abs(r - bg[0]), Math.abs(g - bg[1]), Math.abs(b - bg[2]));

// RGBA (GL bottom-up rows) -> top-down RGB.
function cropStats(cap) {
  const raw = Buffer.from(cap.b64, "base64");
  const w = cap.w, h = cap.h;
  const rgb = Buffer.alloc(w * h * 3);
  for (let y = 0; y < h; y += 1) {
    const src = (h - 1 - y) * w * 4;
    for (let x = 0; x < w; x += 1) {
      const i = (y * w + x) * 3;
      rgb[i] = raw[src + x * 4];
      rgb[i + 1] = raw[src + x * 4 + 1];
      rgb[i + 2] = raw[src + x * 4 + 2];
    }
  }
  return { rgb, w, h };
}
function dominantBg(stats) {
  const counts = new Map();
  const { rgb, w, h } = stats;
  for (let i = 0; i < w * h; i += 7) {
    const key = ((rgb[i * 3] >> 3) << 10) | ((rgb[i * 3 + 1] >> 3) << 5) | (rgb[i * 3 + 2] >> 3);
    counts.set(key, (counts.get(key) || 0) + 1);
  }
  let best = 0, bestKey = 0;
  for (const [k, n] of counts) if (n > best) { best = n; bestKey = k; }
  return [(bestKey >> 10) << 3, ((bestKey >> 5) & 31) << 3, (bestKey & 31) << 3];
}
// Topmost BROAD purple border via 2-3px strip PEAK (avoids half-ink edge
// subpixel): stroke #bd93d3 over bg -> b>=60 (~0.25 alpha), b>r>g; peak row
// of the strip carries x-center + mean RGB; >=60 px excludes thin lines.
function topPurpleScanline(stats, cap) {
  const { rgb, w, h } = stats;
  const isPurple = (i) => {
    const r = rgb[i], g = rgb[i + 1], b = rgb[i + 2];
    return b >= PURPLE_B_MIN && b > r && r > g;
  };
  for (let y = 0; y + PURPLE_STRIP <= h; y += 1) {
    let bestN = 0, bestY = -1;
    for (let dy = 0; dy < PURPLE_STRIP; dy += 1) {
      const row = (y + dy) * w;
      let n = 0;
      for (let x = 0; x < w; x += 1) if (isPurple((row + x) * 3)) n += 1;
      if (n > bestN) { bestN = n; bestY = y + dy; }
    }
    if (bestN >= PURPLE_BROAD_MIN) {
      const row = bestY * w;
      let n = 0, sx = 0, sr = 0, sg = 0, sb = 0;
      for (let x = 0; x < w; x += 1) {
        const i = (row + x) * 3;
        if (isPurple(i)) { n += 1; sx += x; sr += rgb[i]; sg += rgb[i + 1]; sb += rgb[i + 2]; }
      }
      return { y: bestY / cap.ratio, x: (sx / n) / cap.ratio, n, rgb: [sr / n, sg / n, sb / n] };
    }
  }
  return null;
}
// Child-band ink (excludes root card rows) vs the frame's dominant bg.
// `plannerClip` (optional, crop-local device-px [x0,y0,x1,y1] from the
// capture's __dfPlanner sample): ONLY those exact pixels are skipped — the
// moving GL New-tree planner area is NOT child ink; every other band pixel
// still counts.
function bandInk(stats, bg, devY0, devY1, plannerClip) {
  const { rgb, w, h } = stats;
  let n = 0;
  const y0 = Math.max(0, Math.floor(devY0));
  const y1 = Math.min(h - 1, Math.ceil(devY1));
  const skip = plannerClip && plannerClip.length >= 4
    ? [Math.floor(plannerClip[0]), Math.floor(plannerClip[1]),
      Math.ceil(plannerClip[2]), Math.ceil(plannerClip[3])] : null;
  for (let y = y0; y <= y1; y += 1) {
    for (let x = 0; x < w; x += 1) {
      if (skip && x >= skip[0] && x <= skip[2] && y >= skip[1] && y <= skip[3]) continue;
      const i = (y * w + x) * 3;
      if (dmaxPx(rgb[i], rgb[i + 1], rgb[i + 2], bg) > INK_DMAX) n += 1;
    }
  }
  return n;
}
async function measureFoldMotion({ page, runDir, rootId } = {}) {
  const t0 = Date.now();
  const details = { motion: [], reversal: [] };
  const shots = [];
  const samples = { motion: [], reversal: [] };
  let shotSeq = 0;
  const ok = (phase, cond, text) => {
    details[phase].push(`${cond ? "OK  " : "FAIL"} ${text}`);
    return !!cond;
  };
  const expired = () => Date.now() - t0 > HARD_BUDGET_MS;
  const finish = () => {
    const motionOk = details.motion.length > 0 && details.motion.every((d) => d.startsWith("OK"));
    const reversalOk = details.reversal.length > 0 && details.reversal.every((d) => d.startsWith("OK"));
    let summaryPath = null;
    try {
      fs.mkdirSync(runDir, { recursive: true, mode: 0o700 });
      summaryPath = path.join(runDir, "fold-summary.json");
      fs.writeFileSync(summaryPath, JSON.stringify(
        { rootId, budgetMs: HARD_BUDGET_MS, elapsedMs: Date.now() - t0, details, samples }, null, 2),
        { mode: 0o600 });
    } catch { summaryPath = null; }
    return {
      motion: { ok: motionOk, detail: details.motion.join(" | ") },
      reversal: { ok: reversalOk, detail: details.reversal.join(" | ") },
      shots, summaryPath,
    };
  };
  if (typeof rootId !== "string" || !rootId || !page || typeof runDir !== "string" || !runDir) {
    ok("motion", false, `params (rootId=${typeof rootId}, runDir=${typeof runDir}, page=${!!page})`);
    ok("reversal", false, "not run — params fail closed");
    return finish();
  }

  try {
    const shotDir = path.join(runDir, "screenshots");
    fs.mkdirSync(shotDir, { recursive: true, mode: 0o700 });
    const { descendants, required } = descendantsOf(rootId);
    await page.evaluate(PROBE_INSTALL);
    const pre = await page.evaluate((list) => {
      const canvas = document.querySelector("canvas.progressive-canvas")
        || document.querySelector("[data-region='progressive'] canvas");
      if (!canvas) return null;
      const r = canvas.getBoundingClientRect();
      window.__dfFoldProbe.ids = list;
      window.__dfFoldProbe.setGl(canvas);
      const raw = window.__dfHits;
      const hits = typeof raw === "string" ? JSON.parse(raw) : (raw || []);
      const fr = window.__dfM6Folds;
      const folds = typeof fr === "string" ? JSON.parse(fr) : (fr || []);
      return {
        rect: { left: r.left, top: r.top, width: r.width, height: r.height },
        hits: hits.map((h) => [h.id, h.x, h.y, h.w, h.h]),
        fold: folds.find((f) => f && f.id === list[0]) || null,
      };
    }, [rootId, ...descendants]);
    ok("motion", !!pre, "progressive canvas present");
    if (!pre) {
      ok("reversal", false, "not run — no canvas");
      return finish();
    }
    const preHits = new Map(pre.hits.map((h) => [h[0], h]));
    const rootHit = preHits.get(rootId);
    ok("motion", !!rootHit, `root ${rootId} hit published before fold`);
    const missingReq = required.filter((id) => !preHits.has(id));
    ok("motion", missingReq.length === 0,
      `required pre-visible keys (${required.join(",")}): all live`
      + (missingReq.length ? ` — MISSING ${missingReq.join(",")}` : ""));
    const measureDesc = descendants.filter((id) => id !== rootId && preHits.has(id));
    ok("motion", measureDesc.length > 0,
      `pre-visible descendants for measurement: ${measureDesc.length}/${descendants.length} (viewport-clipped set)`);
    const trackInSubtree = measureDesc.includes(REQUIRED_KEYS[0]);
    ok("motion", trackInSubtree, `pixel-track target ${REQUIRED_KEYS[0]} is inside ${rootId}'s pre-visible subtree`);
    ok("motion", !!pre.fold, `fold control footprint published for ${rootId}`);
    if (!rootHit || missingReq.length || measureDesc.length === 0 || !trackInSubtree || !pre.fold) {
      ok("reversal", false, "not run — precondition failed closed");
      return finish();
    }
    const clickX = pre.rect.left + pre.fold.x + pre.fold.w / 2;
    const clickY = pre.rect.top + pre.fold.y + pre.fold.h / 2;
    // Destination = parent's TOP CENTER (scan and dest are both TOP CENTER;
    // measured travel ~463px — NOT left edge + center Y).
    const destX = rootHit[1] + rootHit[3] / 2;
    const destY = rootHit[2];
    const rootCenterY = rootHit[2] + rootHit[4] / 2;
    const childTops = measureDesc.map((id) => preHits.get(id)[2]);
    const crop = {
      x0: rootHit[1],
      y0: Math.max(0, Math.min(...childTops) - 12),
      x1: Math.min(pre.rect.width, 700),
      y1: rootCenterY,
    };
    const bandDev = (ratio) => [0, (rootHit[2] - 4 - crop.y0) * ratio];
    const baseChild = preHits.get(REQUIRED_KEYS[0]);
    await page.evaluate((c) => { window.__dfFoldProbe.crop = c; }, crop);
    await page.evaluate(() => { window.__dfFoldProbe.enabled = true; });

    const drainFull = () => page.evaluate(() => window.__dfFoldProbe.drainFull());
    const drainMeta = () => page.evaluate(() => window.__dfFoldProbe.drainMeta());
    const nowPage = () => page.evaluate(() => performance.now());
    const idleWindow = async (ms) => {
      const start = Date.now();
      while (Date.now() - start < ms && !expired()) {
        await new Promise((r) => setTimeout(r, POLL_META_MS));
      }
    };

    // ---- MOTION gestures: full RGBA stays IN PAGE (no mid-gesture
    // streaming); streams are split afterwards by page-clock timestamps.
    await page.mouse.click(clickX, clickY);
    await idleWindow(MOTION_WINDOW_MS);
    const tEnterClick = await nowPage();
    await page.mouse.click(clickX, clickY);
    await idleWindow(MOTION_WINDOW_MS);

    // ---- REVERSAL: collapse; schedule the SINGLE reclick on WALL time
    // ~65-80ms after the metadata first children-gone (watch applied =
    // animation start; PRE-ACK frames are NOT the start). The deadline is
    // checked BEFORE each meta drain: never wait an extra full frame past
    // the wall deadline. The ACTUAL dispatch is captured in-page.
    await drainMeta(); // drop stale metas; metaSeen = current length
    const tRevClick = await nowPage();
    await page.mouse.click(clickX, clickY);
    let firstGoneT = null, goneWall0 = null, goneCount = 0, reclickFired = false, trigger = "cap";
    const g1Start = Date.now();
    // Poll LIGHT metas ONLY until the FIRST children-gone observation
    // (watch applied = animation start; PRE-ACK frames are NOT the start).
    while (goneWall0 === null && Date.now() - g1Start < REV_G1_CAP_MS && !expired()) {
      await new Promise((r) => setTimeout(r, POLL_META_MS));
      for (const m of await drainMeta()) {
        const present = measureDesc.filter((id) => m.hits.some((h) => h[0] === id)).length;
        if (present === 0) {
          goneCount += 1;
          if (firstGoneT === null) { firstGoneT = m.t; goneWall0 = Date.now(); }
        }
      }
    }
    if (goneWall0 !== null) {
      // ONE actual setTimeout for the remaining ~RECICK_DELAY_MS, then
      // click IMMEDIATELY — NO nowPage await in between (the capture-phase
      // click listener is the actual-dispatch proof; no stall past deadline).
      const remaining = Math.max(0, RECICK_DELAY_MS - (Date.now() - goneWall0));
      trigger = `children-gone-wall+${RECICK_DELAY_MS}ms`;
      await new Promise((r) => setTimeout(r, remaining));
      reclickFired = true;
    }
    const dispatchWall0 = Date.now();
    await page.mouse.click(clickX, clickY); // the SINGLE reclick (no nowPage await)
    const dispatchWall1 = Date.now();
    await idleWindow(REV_HOLD_MS);

    // ---- Process ONCE after ALL gestures (PNG only here): base64 was
    // converted IN PAGE by drainFull (no rAF stall). Split streams by the
    // CAPTURED actual reclick dispatch (fallback: intent clock).
    const drainRes = await drainFull();
    const allCaps = drainRes.caps;
    const capturedClicks = drainRes.clicks || [];
    const reclickEntry = capturedClicks.length ? capturedClicks[capturedClicks.length - 1] : null;
    const splitT = reclickEntry ? reclickEntry.t
      : (firstGoneT !== null ? firstGoneT + RECICK_DELAY_MS : tRevClick);
    const exitCaps = allCaps.filter((c) => c.t < tEnterClick);
    const enterCaps = allCaps.filter((c) => c.t >= tEnterClick && c.t < tRevClick);
    const revCaps = allCaps.filter((c) => c.t >= tRevClick);
    const revExitCaps = revCaps.filter((c) => c.t <= splitT);
    const revHoldCaps = revCaps.filter((c) => c.t > splitT);

    const process = (caps, phase) => caps.map((c) => {
      const stats = cropStats(c);
      const bg = dominantBg(stats);
      const scan = topPurpleScanline(stats, c);
      const [by0, by1] = bandDev(c.ratio);
      const hitIds = new Set(c.hits.map((h) => h[0]));
      const childHit = c.hits.find((h) => h[0] === REQUIRED_KEYS[0]) || null;
      const rootH = c.hits.find((h) => h[0] === rootId) || null;
      let name = null;
      try {
        name = `fold-${String(shotSeq).padStart(2, "0")}-${phase}.png`;
        shotSeq += 1;
        fs.writeFileSync(path.join(shotDir, name), pngEncodeRgb(stats.w, stats.h, stats.rgb), { mode: 0o600 });
        shots.push(name);
      } catch { name = null; }
      const foldSet = new Set(c.foldIds || []);
      // ALL measured IDs at their ORIGINAL pre-fold poses (missing counts).
      const offPose = measureDesc.reduce((n, id) => {
        const h = c.hits.find((x) => x[0] === id);
        const b = preHits.get(id);
        if (!h || !b) return n + 1;
        return n + (Math.abs(h[1] - b[1]) > GEOM_TOL_PX || Math.abs(h[2] - b[2]) > GEOM_TOL_PX ? 1 : 0);
      }, 0);
      return {
        t: c.t, shot: name,
        present: measureDesc.filter((id) => hitIds.has(id)).length,
        descFolds: measureDesc.filter((id) => foldSet.has(id)).length,
        offPose,
        ink: bandInk(stats, bg, by0, by1, c.planner),
        scan: scan && { y: scan.y + crop.y0, x: scan.x + crop.x0, n: scan.n, rgb: scan.rgb.map((v) => Math.round(v)) },
        childX: childHit ? childHit[1] : null, childY: childHit ? childHit[2] : null,
        rootX: rootH ? rootH[1] : null, rootY: rootH ? rootH[2] : null,
        rootFold: c.rootFold,
      };
    });

    const exitS = process(exitCaps, "exit");
    const enterS = process(enterCaps, "enter");
    const revExitS = process(revExitCaps, "rev-exit");
    const revHoldS = process(revHoldCaps, "rev-hold");
    const dist = (s) => (s ? Math.hypot(s.x - destX, s.y - destY) : Infinity);

    // ================= MOTION gates =================
    const firstGoneIdx = exitS.findIndex((s) => s.present === 0);
    const preAck = firstGoneIdx > 0 ? exitS.slice(0, firstGoneIdx) : [];
    const applied = firstGoneIdx >= 0 ? exitS.slice(firstGoneIdx) : [];
    ok("motion", firstGoneIdx >= 0,
      `first applied no-child exit frame at index ${firstGoneIdx} (pre-ACK frames=${preAck.length}, applied frames=${applied.length})`);
    const base = applied.find((s) => s.ink > 0) || applied[0] || null;
    ok("motion", !!base, "baseline = first applied no-child exit frame with visible ink");
    const baseInk = base ? base.ink : 0;
    const baseB = base && base.scan ? base.scan.rgb[2] : null;
    // Pre-ACK frames: ORIGINAL pre-fold geometry, NO movement — NEVER
    // counted as exit-inert failures.
    const preAckMoved = preAck.filter((s) => {
      if (s.offPose > 0) return true; // ALL measured IDs must sit at ORIGINAL poses
      if (s.scan && base && base.scan
        && (Math.abs(s.scan.y - base.scan.y) > GEOM_TOL_PX || Math.abs(s.scan.x - base.scan.x) > GEOM_TOL_PX)) return true;
      return false;
    });
    ok("motion", preAckMoved.length === 0,
      `pre-ACK frames (${preAck.length}): ALL ${measureDesc.length} measured IDs at ORIGINAL poses + scanline NO movement (never counted as inert failures); violations=${preAckMoved.length}`);
    const leak = applied.filter((s) => s.present > 0 || s.descFolds > 0);
    ok("motion", applied.length > 0 && leak.length === 0,
      `INERT: EVERY frame from the first disappearing painted pose onward has NO descendant hits AND no nested retiring fold markers (frames=${applied.length}, violations=${leak.length})`);
    const exitScans = applied.filter((s) => s.scan);
    const lastScan = exitScans.length ? exitScans[exitScans.length - 1] : null;
    const travel = base && base.scan ? dist(base.scan) : 0;
    const moved = lastScan && base ? travel - dist(lastScan.scan) : -1;
    ok("motion", !!lastScan && travel > 20 && moved >= 0.25 * travel,
      `exit DISPLACEMENT (dest=parent TOP CENTER ${destX.toFixed(1)},${destY.toFixed(1)}): (${base && base.scan ? base.scan.x.toFixed(1) + "," + base.scan.y.toFixed(1) : "?"}) -> (${lastScan && lastScan.scan ? lastScan.scan.x.toFixed(1) + "," + lastScan.scan.y.toFixed(1) : "?"}); moved ${moved.toFixed(1)} of ${travel.toFixed(1)}px (>=25%)`);
    const fadingFrames = baseB !== null ? exitScans.filter((s) => s.scan.rgb[2] <= baseB - 10) : [];
    const lastB = lastScan && lastScan.scan ? lastScan.scan.rgb[2] : null;
    ok("motion", fadingFrames.length >= 1 && baseB !== null && lastB !== null && lastB <= baseB - 30,
      `exit FADE proof: stroke b ${baseB} -> ${lastB} (drop ${baseB !== null && lastB !== null ? baseB - lastB : "?"}); ${fadingFrames.length} intermediate faded frame(s) (b<=base-10, strip-peak RGB, noise avoided)`);
    const lastExit = applied.length ? applied[applied.length - 1] : null;
    ok("motion", !!lastExit && lastExit.ink < 0.35 * Math.max(1, baseInk),
      `exit fade ink: child-band ${lastExit ? lastExit.ink : "?"} < 35% of baseline ${baseInk}`);
    const enterScans = enterS.filter((s) => s.scan);
    ok("motion", enterScans.length >= 1, `enter: purple frame detected in ${enterScans.length} frame(s)`);
    const firstEnterScan = enterScans.length ? enterScans[0] : null;
    const lastEnterScan = enterScans.length ? enterScans[enterScans.length - 1] : null;
    ok("motion", enterScans.length >= 2 && baseB !== null
      && firstEnterScan.scan.rgb[2] <= baseB - 10
      && lastEnterScan.scan.rgb[2] >= firstEnterScan.scan.rgb[2] + 30,
      `enter FADE proof: stroke b rises ${firstEnterScan ? firstEnterScan.scan.rgb[2] : "?"} -> ${lastEnterScan ? lastEnterScan.scan.rgb[2] : "?"} (>=+30; first fainter than baseline ${baseB})`);
    ok("motion", enterScans.length >= 2 && lastEnterScan.scan.y <= firstEnterScan.scan.y - 8,
      `enter displacement away from parent: y ${firstEnterScan ? firstEnterScan.scan.y.toFixed(1) : "?"} -> ${lastEnterScan ? lastEnterScan.scan.y.toFixed(1) : "?"} (>=8px)`);
    const enterLast = enterS.length ? enterS[enterS.length - 1] : null;
    const childHitsLate = enterS.filter((s) => s.childY !== null);
    const yStable = childHitsLate.length >= 2
      && Math.abs(childHitsLate[childHitsLate.length - 1].childY - childHitsLate[childHitsLate.length - 2].childY) <= PARENT_STABLE_PX;
    ok("motion", !!enterLast && enterLast.present === measureDesc.length,
      `enter settles: ${enterLast ? enterLast.present : "?"}/${measureDesc.length} hits restored`);
    ok("motion", !!enterLast && enterLast.childX !== null && enterLast.childY !== null
      && Math.abs(enterLast.childX - baseChild[1]) <= POS_TOL_PX
      && Math.abs(enterLast.childY - baseChild[2]) <= POS_TOL_PX,
      `child final X AND Y within ${POS_TOL_PX}px of ORIGINAL (${baseChild[1]},${baseChild[2]}): final=(${enterLast ? enterLast.childX : "?"},${enterLast ? enterLast.childY : "?"})`);
    ok("motion", !!lastEnterScan && !!base && !!base.scan
      && Math.abs(lastEnterScan.scan.x - base.scan.x) <= POS_TOL_PX
      && Math.abs(lastEnterScan.scan.y - base.scan.y) <= POS_TOL_PX,
      `final PURPLE FRAME scan within ${POS_TOL_PX}px of ORIGINAL (base=${base && base.scan ? base.scan.x.toFixed(1) + "," + base.scan.y.toFixed(1) : "?"} final=${lastEnterScan ? lastEnterScan.scan.x.toFixed(1) + "," + lastEnterScan.scan.y.toFixed(1) : "?"})`);
    ok("motion", yStable,
      `child final Y stability gate kept: delta=${childHitsLate.length >= 2 ? Math.abs(childHitsLate[childHitsLate.length - 1].childY - childHitsLate[childHitsLate.length - 2].childY).toFixed(1) : "?"}`);

    // ================= REVERSAL gates =================
    ok("reversal", reclickFired,
      `single reclick fired DURING inward travel by '${trigger}' (children-gone frames=${goneCount}, firstGoneT=${firstGoneT === null ? "?" : firstGoneT.toFixed(1)}, rev-exit=${revExitCaps.length} hold=${revHoldCaps.length})`);
    ok("reversal", reclickFired,
      `reclick fired (trigger='${trigger}', children-gone meta frames=${goneCount}, firstGoneT=${firstGoneT === null ? "?" : firstGoneT.toFixed(1)} page, goneWall0=${goneWall0 === null ? "?" : goneWall0})`);
    // ACTUAL dispatch proof (capture-phase click listener): wall target
    // 65-80ms after first children-gone metadata, never an extra full
    // frame past 80ms; page clock AFTER animation start = mid-exit.
    const dispatchWallMs = reclickEntry && goneWall0 !== null ? reclickEntry.wall - goneWall0 : null;
    ok("reversal", reclickFired && !!reclickEntry && dispatchWallMs !== null
      && dispatchWallMs >= 55 && dispatchWallMs <= 110
      && firstGoneT !== null && reclickEntry.t > firstGoneT,
      `reclick ACTUAL dispatch ${dispatchWallMs === null ? "?" : dispatchWallMs.toFixed(0)}ms wall after first children-gone metadata (target 65-80, audit band 55-110; Node dispatch window ${(dispatchWall1 - dispatchWall0).toFixed(0)}ms); page t=${reclickEntry ? reclickEntry.t.toFixed(1) : "?"} > firstGoneT=${firstGoneT === null ? "?" : firstGoneT.toFixed(1)} — mid-exit proven by captured dispatch`);
    const revAll = revExitS.concat(revHoldS);
    // Visible = STRICTLY the primary broad purple child stroke (s.scan).
    // Broad residual ink is NO LONGER a pass signal: ordinary background
    // AND the GL New tree sliding into the crop inflate it (r3 #34-37
    // blank frames carried ink=1456 with NO child) — RESIDUAL_BROAD_MIN
    // is retired and cannot pass no-gap.
    const isVisible = (s) => s.scan !== null;
    let deepestIdx = -1;
    for (let i = 0; i < revAll.length; i += 1) {
      if (!revAll[i].scan) continue;
      if (deepestIdx < 0 || dist(revAll[i].scan) < dist(revAll[deepestIdx].scan)) deepestIdx = i;
    }
    const deepest = deepestIdx >= 0 ? revAll[deepestIdx] : null;
    let firstOutIdx = -1;
    if (deepest) {
      for (let i = deepestIdx + 1; i < revAll.length; i += 1) {
        if (revAll[i].scan && dist(revAll[i].scan) > dist(deepest.scan) + 2) { firstOutIdx = i; break; }
      }
    }
    const baseDist = revExitS.length && revExitS[0].scan
      ? dist(revExitS[0].scan) : (base && base.scan ? dist(base.scan) : Infinity);
    // DISTINCT scan positions (1px-quantized) genuinely moving >2px from
    // the baseline (inward) / from the deepest (outward); HELD duplicate
    // poses collapse to ONE — not counted per frame.
    const distinctMovingCount = (frames, refDist, inward) => {
      const seen = new Set();
      for (const s of frames) {
        if (!s.scan) continue;
        const d = dist(s.scan);
        if (inward ? !(d < refDist - 2) : !(d > refDist + 2)) continue;
        seen.add(`${Math.round(s.scan.x)},${Math.round(s.scan.y)}`);
      }
      return seen.size;
    };
    const inwardSamples = deepest ? distinctMovingCount(revAll.slice(0, deepestIdx + 1), baseDist, true) : 0;
    const outwardSamples = deepest ? distinctMovingCount(revAll.slice(deepestIdx + 1), dist(deepest.scan), false) : 0;
    const revScanFrames = revAll.filter((s) => s.scan);
    const finalDist = revScanFrames.length ? dist(revScanFrames[revScanFrames.length - 1].scan) : Infinity;
    ok("reversal", inwardSamples >= 2 && outwardSamples >= 2 && !!deepest
      && finalDist > dist(deepest.scan) + 8,
      `turnaround vs DEEPEST PAINTED INWARD scan (frame ${deepestIdx}, y=${deepest ? deepest.scan.y.toFixed(1) : "?"} d=${deepest ? dist(deepest.scan).toFixed(1) : "?"}): inward=${inwardSamples} (>=2 distinct), outward=${outwardSamples} (>=2 distinct), final d=${finalDist.toFixed(1)} > deepest+8 — reversed BEFORE fully gone`);
    // Continuity in ALL ACTUAL frames of the directional turn (NOT filtered
    // scans): no fully-absent child ink; held pose allowed; explicit counts.
    const turnWin = deepest && firstOutIdx > deepestIdx ? revAll.slice(deepestIdx, firstOutIdx + 1) : [];
    const gapCount = turnWin.filter((s) => !isVisible(s)).length;
    const absentTotal = revAll.filter((s) => !isVisible(s)).length;
    let gapCrossings = 0; // scan pairs separated by absent frame(s) anywhere
    let prevScanIdx = -1;
    for (let i = 0; i < revAll.length; i += 1) {
      if (!revAll[i].scan) continue;
      if (prevScanIdx >= 0) {
        let absentBetween = 0;
        for (let j = prevScanIdx + 1; j < i; j += 1) if (!isVisible(revAll[j])) absentBetween += 1;
        if (absentBetween > 0) gapCrossings += 1;
      }
      prevScanIdx = i;
    }
    ok("reversal", firstOutIdx > deepestIdx && gapCount === 0,
      `turn continuity IN ALL ${turnWin.length} ACTUAL frames (deepest idx ${deepestIdx} -> first outward idx ${firstOutIdx}): gapCount=${gapCount} fully-absent child frames — blank frames between scans are NO LONGER filtered out (r3 false-green pattern)`);
    ok("reversal", gapCrossings === 0,
      `no scan pair straddles an absent frame anywhere in reversal: gapCrossings=${gapCrossings}, absentTotal=${absentTotal} of ${revAll.length} frames (held pose while awaiting real WS is visible, NOT a gap)`);
    ok("reversal", absentTotal === 0 && drainRes.dropped === 0,
      `STRICT no-gap (r3 #34-37 fix): absentTotal=${absentTotal}/${revAll.length} — isVisible is STRICTLY s.scan!=null (broad residual ink + GL New tree in crop NO LONGER pass; RESIDUAL_BROAD_MIN retired); dropped=${drainRes.dropped} (0 required, fail-closed)`);
    let maxJump = 0;
    for (let i = 1; i < revAll.length; i += 1) {
      if (revAll[i].scan && revAll[i - 1].scan)
        maxJump = Math.max(maxJump, Math.abs(revAll[i].scan.y - revAll[i - 1].scan.y));
    }
    ok("reversal", maxJump === 0 || (baseDist !== Infinity && maxJump < 0.5 * baseDist),
      `continuity vs LATEST PAINTED (adjacent actual frames only): max scanline jump ${maxJump.toFixed(1)}px < 50% of travel (${baseDist === Infinity ? "?" : baseDist.toFixed(1)}px)`);
    const allRev = revExitS.concat(revHoldS).filter((s) => s.rootY !== null);
    const rx = allRev.map((s) => s.rootX).filter((v) => v !== null);
    const ry = allRev.map((s) => s.rootY).filter((v) => v !== null);
    const stable = rx.length > 0 && ry.length > 0
      && Math.max(...rx) - Math.min(...rx) <= PARENT_STABLE_PX
      && Math.max(...ry) - Math.min(...ry) <= PARENT_STABLE_PX;
    ok("reversal", stable,
      `parent stable <=${PARENT_STABLE_PX}px across ${allRev.length} frames both phases (x span=${rx.length ? (Math.max(...rx) - Math.min(...rx)).toFixed(1) : "?"} y span=${ry.length ? (Math.max(...ry) - Math.min(...ry)).toFixed(1) : "?"})`);
    const revLast = revHoldS.length ? revHoldS[revHoldS.length - 1] : null;
    const revChildLate = revHoldS.filter((s) => s.childY !== null);
    const revYStable = revChildLate.length >= 2
      && Math.abs(revChildLate[revChildLate.length - 1].childY - revChildLate[revChildLate.length - 2].childY) <= PARENT_STABLE_PX;
    ok("reversal", !!revLast && revLast.present === measureDesc.length
      && revLast.childX !== null && revLast.childY !== null
      && Math.abs(revLast.childX - baseChild[1]) <= POS_TOL_PX
      && Math.abs(revLast.childY - baseChild[2]) <= POS_TOL_PX,
      `finish RESTORED: ${revLast ? revLast.present : "?"}/${measureDesc.length} hits live, child X AND Y within ${POS_TOL_PX}px of ORIGINAL (${baseChild[1]},${baseChild[2]}), no stale targets`);
    const revHoldScans = revHoldS.filter((s) => s.scan);
    const revLastScan = revHoldScans.length ? revHoldScans[revHoldScans.length - 1] : null;
    ok("reversal", !!revLastScan && !!base && !!base.scan
      && Math.abs(revLastScan.scan.x - base.scan.x) <= POS_TOL_PX
      && Math.abs(revLastScan.scan.y - base.scan.y) <= POS_TOL_PX,
      `reversal final PURPLE scan within ${POS_TOL_PX}px of ORIGINAL (base=${base && base.scan ? base.scan.x.toFixed(1) + "," + base.scan.y.toFixed(1) : "?"} final=${revLastScan ? revLastScan.scan.x.toFixed(1) + "," + revLastScan.scan.y.toFixed(1) : "?"})`);
    ok("reversal", revYStable,
      `restored child Y stability gate kept: delta=${revChildLate.length >= 2 ? Math.abs(revChildLate[revChildLate.length - 1].childY - revChildLate[revChildLate.length - 2].childY).toFixed(1) : "?"}`);
    ok("reversal", !!revLast && revLast.rootFold !== false,
      `root fold control still published after restore (rootFold=${revLast ? revLast.rootFold : "?"})`);
    samples.motion = { baseline: base, preAck, exit: exitS, enter: enterS };
    samples.reversal = {
      trigger, firstGoneT, goneWall0,
      reclickDispatchWall: reclickEntry ? reclickEntry.wall : null,
      reclickDispatchT: reclickEntry ? reclickEntry.t : null,
      reclickDispatchWallMs: dispatchWallMs,
      dropped: drainRes.dropped, gapCount, absentTotal, gapCrossings,
      exit: revExitS, hold: revHoldS,
    };
    await page.evaluate(() => { window.__dfFoldProbe.restore(); });
  } catch (err) {
    ok("motion", false, `fault: ${String(err?.message ?? err).slice(0, 200)}`);
    ok("reversal", false, "not completed — fault above (fail closed)");
    try { await page.evaluate(() => { if (window.__dfFoldProbe) window.__dfFoldProbe.restore(); }); } catch { /* best effort */ }
  }
  return finish();
}

export default measureFoldMotion;
export { measureFoldMotion };
