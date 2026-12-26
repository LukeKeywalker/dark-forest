// DarkForest M7 tree-motion oracle ([M7-NEW-TREE-WEBGL-20261226]) — REAL e2e,
// owner THIS FILE ONLY. runTreeMotion({open, runDir, rootId}) ->
// {motion:{ok,detail}, reversal:{ok,detail}}. The PLANNER card RIDES root
// fold toggles: y 31->336 (+305) collapse, 336->31 expand, 390ms SMOOTH
// retained travel, ROOT stationary y478.5 (old DOM TELEPORTED endpoints).
// ACTUAL pixels: same-turn rAF gl.readPixels stripe x130 w12 (fill-only body,
// clear of tree/New tile x20..104); TOPMOST #62ad85 row, top-down raw row
// (h-1-y)*w, CSS y 0..440; diagnostic Y == pixels <=2. Gates: pre-ACK
// isolated; many distinct positions/direction; monotonic; ~390ms; no jump;
// root fixed; EARLY reclick once measured y>45 -> partial turn well before
// 336, smooth return, no blanks; reduced: separate page, actual click each
// direction, endpoints only. Idle draws no rAF -> baseline/endpoint shots via
// normal playwright screenshots. __dfHits/__dfM6Folds: JSON arrays of
// OBJECTS {id,x,y,w,h}. Fail closed; compact JSON; no app mods/hooks.
import fs from "node:fs";
import path from "node:path";

const BUDGET_MS = 38000;
const CAP_MS = 2600, POLL_MS = 30, RECLICK_POLL_MS = 25, SCAN_MAX_Y = 440;
const Y0 = 31, Y1 = 336, ROOT_Y = 478.5, TOL = 2, DP_TOL = 2, STRIPE_X = 130, STRIPE_W = 12;
const FRAME_RGB = [98, 173, 133], FRAME_TOL = 26; // #62ad85 forest frame
const RECICK_Y = 45, RECICK_MAX_Y = 300, RECICK_MIN_MS = 150, JUMP_PX = 80;
const DISTINCT_MIN = 6, DUR_MIN = 250, DUR_MAX = 700, MAX_FRAMES = 320, MAX_BYTES = 67108864;

// Observation-only probe: drawArraysInstanced counter + rAF wrap; same-turn
// stripe readPixels while animating; per-frame diagnostic/hits string refs;
// capture-phase click log. In page until drain (post-gesture); restored.
const PROBE = `(function () {
  if (window.__dfTreeProbe) { try { window.__dfTreeProbe.restore(); } catch (e) {} }
  var P = { on: false, draws: 0, last: 0, lastCap: 0, frames: [], clicks: [], gl: null, ratio: 1, bytes: 0, dropped: 0 };
  var proto = window.WebGL2RenderingContext && window.WebGL2RenderingContext.prototype;
  var origDraw = proto ? proto.drawArraysInstanced : null;
  var origRaf = window.requestAnimationFrame.bind(window);
  var wrap = null;
  if (origDraw) { wrap = function (a, b, c, d) { P.draws += 1; return origDraw.call(this, a, b, c, d); }; proto.drawArraysInstanced = wrap; }
  var clickRec = function (ev) { try { P.clicks.push({ t: performance.now(), wall: Date.now(), x: ev.clientX, y: ev.clientY }); } catch (e0) {} };
  window.addEventListener("click", clickRec, true);
  function b64(u8) { var s = "", CH = 0x8000; for (var o = 0; o < u8.length; o += CH) s += String.fromCharCode.apply(null, u8.subarray(o, o + CH)); return btoa(s); }
  P.cap = function (t) {
    if (!P.on || !P.gl || P.draws === P.last || t - P.lastCap < 8) return;
    P.last = P.draws; P.lastCap = t;
    try {
      var g = P.gl, dw = Math.max(4, Math.round(${STRIPE_W} * P.ratio));
      var buf = new Uint8Array(dw * g.drawingBufferHeight * 4);
      g.readPixels(Math.round(${STRIPE_X} * P.ratio), 0, dw, g.drawingBufferHeight, g.RGBA, g.UNSIGNED_BYTE, buf);
      if (P.frames.length >= ${MAX_FRAMES} || P.bytes + buf.length > ${MAX_BYTES}) { P.dropped += 1; return; }
      P.bytes += buf.length;
      P.frames.push({ t: t, h: g.drawingBufferHeight, dw: dw, b: b64(buf), p: typeof window.__dfPlanner === "string" ? window.__dfPlanner : null, hits: typeof window.__dfHits === "string" ? window.__dfHits : JSON.stringify(window.__dfHits || []) });
    } catch (e1) {} };
  window.requestAnimationFrame = function (cb) { return origRaf(function (t) { var r = cb(t); try { P.cap(typeof t === "number" ? t : performance.now()); } catch (e2) {} return r; }); };
  P.setup = function (c) { P.gl = c.getContext("webgl2"); P.ratio = P.gl ? P.gl.drawingBufferWidth / Math.max(1, c.clientWidth) : 1; };
  P.drain = function () { var r = { frames: P.frames, dropped: P.dropped, clicks: P.clicks }; P.frames = []; P.bytes = 0; P.dropped = 0; P.clicks = []; return r; };
  P.restore = function () { P.on = false; if (wrap && proto) proto.drawArraysInstanced = origDraw; window.requestAnimationFrame = origRaf; window.removeEventListener("click", clickRec, true); };
  window.__dfTreeProbe = P; return P.ratio;
})()`;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const parseHits = (s) => { try { const a = typeof s === "string" ? JSON.parse(s) : s; return Array.isArray(a) ? a : []; } catch { return []; } };
const parsePlanner = (s) => { try { const v = typeof s === "string" ? JSON.parse(s) : s; return Array.isArray(v) && v.length === 4 ? v : null; } catch { return null; } };

// Topmost #62ad85 row in CSS px. Buffer row j (0 = BOTTOM); top-down screen
// index = h-1-j; raw offset j*dw*4 == (h-1-y)*dw*4 with y = h-1-j. ONE inversion only.
function plannerPixY(rec, ratio) {
  const raw = Buffer.from(rec.b, "base64");
  const w = rec.dw, h = rec.h;
  for (let j = h - 1; j >= 0; j -= 1) {
    const yCss = (h - 1 - j) / ratio;
    if (yCss > SCAN_MAX_Y) break;
    let f = 0;
    const off = j * w * 4;
    for (let x = 0; x < w; x += 1) {
      const i = off + x * 4;
      if (Math.abs(raw[i] - FRAME_RGB[0]) <= FRAME_TOL && Math.abs(raw[i + 1] - FRAME_RGB[1]) <= FRAME_TOL && Math.abs(raw[i + 2] - FRAME_RGB[2]) <= FRAME_TOL) f += 1;
    }
    if (f >= Math.max(3, Math.floor(w * 0.5))) return yCss;
  }
  return null;
}
export async function runTreeMotion({ open, runDir, rootId } = {}) {
  const t0 = Date.now();
  const expired = () => Date.now() - t0 > BUDGET_MS;
  const details = { motion: [], reversal: [] };
  const shots = [];
  const data = { rootId, shots };
  let shotN = 0;
  const ok = (ph, c, txt) => { details[ph].push(`${c ? "OK  " : "FAIL"} ${txt}`); return !!c; };
  const finish = () => {
    const allOk = (a) => a.length > 0 && a.every((d) => d.startsWith("OK"));
    try {
      fs.mkdirSync(runDir, { recursive: true, mode: 0o700 });
      fs.writeFileSync(path.join(runDir, "tree-motion-summary.json"),
        JSON.stringify({ ...data, elapsedMs: Date.now() - t0, details }), { mode: 0o600 });
    } catch { /* evidence best effort */ }
    return { motion: { ok: allOk(details.motion), detail: details.motion.join(" | ") },
      reversal: { ok: allOk(details.reversal), detail: details.reversal.join(" | ") }, shots };
  };
  if (typeof open !== "function" || typeof rootId !== "string" || !rootId || typeof runDir !== "string" || !runDir) {
    ok("motion", false, `params (open=${typeof open}, rootId=${typeof rootId}, runDir=${typeof runDir})`);
    ok("reversal", false, "not run — params fail closed");
    return finish();
  }
  let page = null, page2 = null;
  try {
    const shot = async (pg, tag) => {
      const name = `tree-motion-${String(shotN).padStart(2, "0")}-${tag}.png`;
      shotN += 1;
      await pg.screenshot({ path: path.join(runDir, name) });
      shots.push(name);
    };
    const setup = async (pg, rid) => {
      const st = await pg.evaluate((id) => {
        const canvas = document.querySelector("canvas.progressive-canvas") || document.querySelector("[data-region='progressive'] canvas");
        if (!canvas) return null;
        const r = canvas.getBoundingClientRect();
        const hits = typeof window.__dfHits === "string" ? JSON.parse(window.__dfHits) : (window.__dfHits || []);
        const folds = typeof window.__dfM6Folds === "string" ? JSON.parse(window.__dfM6Folds) : (window.__dfM6Folds || []);
        const root = hits.find((h) => h && h.id === id) || null, fold = folds.find((f) => f && f.id === id) || null;
        return { left: r.left, top: r.top, rows: hits.length, rootY: root ? root.y : null, fold: fold ? { x: fold.x, y: fold.y, w: fold.w, h: fold.h } : null, planner: typeof window.__dfPlanner === "string" ? window.__dfPlanner : null };
      }, rid);
      if (!st) return null;
      await pg.evaluate(PROBE);
      st.ratio = await pg.evaluate((sel) => { const c = document.querySelector(sel) || document.querySelector("[data-region='progressive'] canvas"); window.__dfTreeProbe.setup(c); return window.__dfTreeProbe.ratio; }, "canvas.progressive-canvas");
      return st;
    };
    const poll = (pg, rid) => pg.evaluate((id) => {
      const hits = typeof window.__dfHits === "string" ? JSON.parse(window.__dfHits) : (window.__dfHits || []);
      const root = hits.find((h) => h && h.id === id);
      return { p: typeof window.__dfPlanner === "string" ? window.__dfPlanner : null, ry: root ? root.y : null };
    }, rid);
    // One gesture: click fold centroid (x+8, y+h/2), poll diagnostic, optional
    // EARLY reclick once measured y > RECICK_Y (genuine mid-travel).
    const runToggle = async (pg, rid, pt, capMs, opts) => {
      const d0 = parsePlanner((await poll(pg, rid)).p);
      const yStart = d0 ? d0[1] : null;
      await pg.evaluate(() => { window.__dfTreeProbe.on = true; });
      await pg.mouse.click(pt.x, pt.y);
      const start = Date.now();
      let movedAt = null, settledAt = null, reclickAt = null, reclickY = null, lastY = yStart, stable = 0;
      while (settledAt === null && Date.now() - start < capMs && !expired()) {
        await sleep(opts.reclick && reclickAt === null ? RECLICK_POLL_MS : POLL_MS);
        const el = Date.now() - start;
        const d = parsePlanner((await poll(pg, rid)).p);
        const y = d ? d[1] : null;
        if (y === null) continue;
        if (movedAt === null && yStart !== null && Math.abs(y - yStart) > 2) movedAt = el;
        if (opts.reclick && reclickAt === null && movedAt !== null && el >= RECICK_MIN_MS && y > RECICK_Y && y < RECICK_MAX_Y) {
          reclickAt = el; reclickY = y; stable = 0; lastY = y;
          await pg.mouse.click(pt.x, pt.y);
        }
        if (movedAt !== null) {
          stable = Math.abs(y - lastY) <= 1 ? stable + 1 : 0;
          const endY = reclickAt !== null ? Y0 : opts.settleY;
          if (stable >= 3 && el >= (reclickAt !== null ? reclickAt : movedAt) + 200 && (endY === null || Math.abs(y - endY) <= 4)) settledAt = el;
        }
        lastY = y;
      }
      await sleep(170); // final animated frames land (idle will not redraw)
      const res = await pg.evaluate(() => window.__dfTreeProbe.drain());
      await pg.evaluate(() => { window.__dfTreeProbe.on = false; });
      return { movedAt, settledAt, reclickAt, reclickY, frames: res.frames, dropped: res.dropped, clicks: res.clicks };
    };
    const analyze = (cyc, ratio, rid, startY) => {
      const rows = cyc.frames.map((f) => {
        const root = parseHits(f.hits).find((h) => h && h.id === rid);
        const d = parsePlanner(f.p);
        return { t: f.t, y: plannerPixY(f, ratio), dy: d ? d[1] : null, ry: root ? root.y : null };
      });
      // First moving frame relative to THIS cycle's initial endpoint.
      let first = -1;
      for (let i = 0; i < rows.length; i += 1) if (rows[i].y !== null && Math.abs(rows[i].y - startY) > 2) { first = i; break; }
      return { rows, first, dropped: cyc.dropped };
    };
    const frameTable = (an) => an.rows.map((r) => [Math.round(r.t * 10) / 10, r.y === null ? null : Math.round(r.y * 10) / 10, r.dy, r.ry]);
    // EVERY captured frame (INCLUDING pre-ACK) must carry BOTH a pixel
    // measurement and a diagnostic; zero dropped frames; root fixed.
    const commonGates = (rows, label, gates, dropped) => {
      const both = rows.filter((r) => r.y !== null && r.dy !== null);
      const dBad = both.filter((r) => Math.abs(r.y - r.dy) > DP_TOL).length;
      const rBad = rows.filter((r) => r.ry === null || Math.abs(r.ry - ROOT_Y) > TOL).length;
      gates.push([rows.length > 0 && both.length === rows.length && dBad === 0,
        `${label}: diagnostic Y == ACTUAL pixels within ${DP_TOL} on EVERY frame incl pre-ACK (${both.length}/${rows.length} frames have pixel+diag, viol=${dBad})`],
        [rBad === 0, `${label}: root stationary y${ROOT_Y} in all ${rows.length} frames (viol=${rBad})`],
        [dropped === 0, `${label}: probe dropped===0 (all frames captured, got ${dropped})`]);
    };
    // Travel duration = LAST start-pose frame before motion -> FIRST frame
    // arriving at the target (excludes pre-ACK frames and idle tail).
    const travelDur = (rows, first, startY, targetY) => {
      if (first < 0 || rows.length === 0) return 0;
      const t0 = rows[first > 0 ? first - 1 : 0].t;
      for (let j = first; j < rows.length; j += 1)
        if (rows[j].y !== null && Math.abs(rows[j].y - targetY) <= TOL) return rows[j].t - t0;
      return rows[rows.length - 1].t - t0;
    };
    const checkMove = (an, ph, dir, label, extra) => {
      const { rows, first } = an;
      const startY = dir === "down" ? Y0 : Y1, target = dir === "down" ? Y1 : Y0;
      const gates = [[first >= 0, `${label}: planner motion observed on pixels (first moving frame=${first}, start pose ${startY})`]];
      if (first >= 0) {
        const pre = rows.slice(0, first).filter((r) => r.y !== null && Math.abs(r.y - startY) > TOL).length;
        const ys = rows.slice(first).filter((r) => r.y !== null).map((r) => r.y);
        let mono = 0, jump = 0;
        for (let i = 1; i < ys.length; i += 1) {
          const d = ys[i] - ys[i - 1];
          if (dir === "down" ? d < -1 : d > 1) mono += 1;
          if (Math.abs(d) > JUMP_PX) jump += 1;
        }
        const firstStep = rows[first].y !== null ? Math.abs(rows[first].y - startY) : Infinity;
        const inner = ys.filter((y) => y > Y0 + 3 && y < Y1 - 3).length;
        const distinct = new Set(ys.map((y) => Math.round(y))).size;
        const dur = travelDur(rows, first, startY, target);
        gates.push([pre === 0, `${label}: pre-ACK isolated (${first} frames pre-motion, planner held ${startY}±${TOL}, viol=${pre})`],
          [firstStep <= JUMP_PX, `${label}: first step from start pose ${firstStep.toFixed(1)}px <= ${JUMP_PX}px (no first-entry jump)`],
          [mono === 0 && jump === 0, `${label}: monotonic ${startY}->${target}, no teleport (viol=${mono}/${jump}, bound ${JUMP_PX}px)`],
          [inner >= DISTINCT_MIN && distinct >= DISTINCT_MIN, `${label}: many distinct positions (${inner} interior, ${distinct} distinct 1px, >=${DISTINCT_MIN})`],
          [dur >= DUR_MIN && dur <= DUR_MAX, `${label}: 390ms smooth retained travel ${dur.toFixed(0)}ms start-pose->first-arrival (band ${DUR_MIN}-${DUR_MAX})`],
          [ys.length > 0 && Math.abs(ys[ys.length - 1] - target) <= TOL, `${label}: endpoint y=${ys.length ? ys[ys.length - 1].toFixed(1) : "?"} ~ ${target}`]);
        commonGates(rows, label, gates, an.dropped);
        data[label] = { ys: ys.map((y) => Math.round(y * 10) / 10), durMs: Math.round(dur), inner, distinct, ...extra, frames: frameTable(an) };
      }
      for (const [c, t] of gates) ok(ph, c, t);
    };
    // ---- Phase A: desktop page (1440x950, 70 rows) ----
    page = await open();
    const stA = await setup(page, rootId);
    const dA = stA ? parsePlanner(stA.planner) : null;
    ok("motion", !!stA && stA.fold !== null && stA.rootY !== null, `desktop page ready, root + fold published (rows=${stA ? stA.rows : "?"})`);
    ok("motion", !!dA && Math.abs(dA[0] - 20) <= 2 && Math.abs(dA[1] - Y0) <= TOL && Math.abs(dA[2] - 300) <= 2 && Math.abs(dA[3] - 79) <= 2, `planner diagnostic initial x20 y31 w300 h79 (got ${stA ? stA.planner : "?"})`);
    ok("motion", stA !== null && stA.rootY !== null && Math.abs(stA.rootY - ROOT_Y) <= TOL, `root baseline y${ROOT_Y} (got ${stA ? stA.rootY : "?"})`);
    if (!stA || !stA.fold || !dA || stA.rootY === null) { ok("reversal", false, "not run — preconditions failed closed"); return finish(); }
    const pt = { x: stA.left + stA.fold.x + 8, y: stA.top + stA.fold.y + stA.fold.h / 2 };
    data.clickPoint = { x: Math.round(pt.x * 10) / 10, y: Math.round(pt.y * 10) / 10 }; // desktop ref (351,765)
    await shot(page, "baseline");
    const cA = await runToggle(page, rootId, pt, CAP_MS, { reclick: false, settleY: Y1 });
    checkMove(analyze(cA, stA.ratio, rootId, Y0), "motion", "down", "collapse", { settledAt: cA.settledAt, dropped: cA.dropped });
    await shot(page, "collapse-endpoint");
    const cB = await runToggle(page, rootId, pt, CAP_MS, { reclick: false, settleY: Y0 });
    checkMove(analyze(cB, stA.ratio, rootId, Y1), "motion", "up", "expand", { settledAt: cB.settledAt, dropped: cB.dropped });
    await shot(page, "expand-endpoint");
    // ---- Reversal: collapse + early genuine reclick at measured y>45 ----
    const cC = await runToggle(page, rootId, pt, CAP_MS, { reclick: true, settleY: Y0 });
    const anC = analyze(cC, stA.ratio, rootId, Y0);
    const clicks = cC.clicks || [];
    const rc = clicks.length >= 2 ? clicks[1] : null;
    const gates = [];
    const { rows, first } = anC;
    gates.push([cC.reclickAt !== null && cC.reclickY !== null && cC.reclickY > RECICK_Y && cC.reclickY < RECICK_MAX_Y,
      `early genuine reclick once at measured planner y=${cC.reclickY !== null ? cC.reclickY.toFixed(1) : "?"} (> ${RECICK_Y}, well before ${RECICK_MAX_Y}) at ${cC.reclickAt}ms, dispatch wall=${rc ? rc.wall : "?"}`],
    [clicks.length === 2, `exactly two clicks total (got ${clicks.length})`],
    [first >= 0, "reversal: outbound planner motion observed"]);
    if (first >= 0) {
      const turn = rows.slice(first);
      const ysAll = turn.map((r) => r.y).filter((v) => v !== null);
      const peak = ysAll.length ? Math.max(...ysAll) : -1;
      const rise = turn.filter((r) => rc && r.t < rc.t && r.y !== null).map((r) => r.y);
      const back = turn.filter((r) => rc && r.t >= rc.t && r.y !== null);
      const bys = back.map((r) => r.y);
      const blanks = turn.filter((r) => r.y === null).length;
      let riseMono = 0, mono = 0, jump = 0;
      for (let i = 1; i < rise.length; i += 1) if (rise[i] - rise[i - 1] < -1) riseMono += 1;
      for (let i = 1; i < bys.length; i += 1) {
        const d = bys[i] - bys[i - 1];
        if (d > 1) mono += 1;
        if (Math.abs(d) > JUMP_PX) jump += 1;
      }
      const inner = bys.filter((y) => y > Y0 + 3 && y < peak - 3).length;
      const distinct = new Set(bys.map((y) => Math.round(y))).size;
      // Return travel: last turn-pose frame before descent -> FIRST arrival.
      let descend = -1, arrive = -1;
      for (let j = 1; j < back.length; j += 1)
        if (back[j].y !== null && back[j - 1].y !== null && back[j - 1].y - back[j].y > 2) { descend = j; break; }
      for (let j = 0; j < back.length; j += 1)
        if (back[j].y !== null && Math.abs(back[j].y - Y0) <= TOL) { arrive = j; break; }
      const dur = descend > 0 && arrive >= 0 ? back[arrive].t - back[descend - 1].t : 0;
      const firstStep = rows[first].y !== null ? Math.abs(rows[first].y - Y0) : Infinity;
      gates.push([blanks === 0, `no blanks: planner #62ad85 detected in ALL ${turn.length} turn frames (viol=${blanks}; held pose while a second ACK lags still paints)`],
        [firstStep <= JUMP_PX, `first step from start pose ${firstStep.toFixed(1)}px <= ${JUMP_PX}px (no first-entry jump)`],
        [peak > RECICK_Y && peak < RECICK_MAX_Y, `partial turn well before ${Y1}: peak y=${peak.toFixed(1)}`],
        [riseMono === 0, `outbound leg monotonic 31->peak (viol=${riseMono})`],
        [mono === 0 && jump === 0, `smooth return, no jump across reclick (viol=${mono}/${jump})`],
        [inner >= DISTINCT_MIN && distinct >= DISTINCT_MIN, `return leg many distinct positions (${inner} interior, ${distinct} distinct)`],
        [dur >= 200 && dur <= 1200, `smooth return to ${Y0} ${dur.toFixed(0)}ms turn-pose->first-arrival (band 200-1200)`],
        [bys.length > 0 && Math.abs(bys[bys.length - 1] - Y0) <= TOL, `return endpoint y=${bys.length ? bys[bys.length - 1].toFixed(1) : "?"} ~ ${Y0}`]);
      commonGates(rows, "reversal", gates, cC.dropped);
      data.reversal = { reclickAt: cC.reclickAt, reclickY: cC.reclickY, peak: Math.round(peak * 10) / 10, settledAt: cC.settledAt, durMs: Math.round(dur), frames: frameTable(anC) };
    }
    for (const [c, t] of gates) ok("reversal", c, t);
    // ---- Phase B: OS reduced motion, separate fresh page ----
    page2 = await open({ reduced: true });
    const stB = await setup(page2, rootId);
    ok("reversal", !!stB && stB.fold !== null, "reduced-motion page ready (separate fresh OS page)");
    if (stB && stB.fold) {
      const pt2 = { x: stB.left + stB.fold.x + 8, y: stB.top + stB.fold.y + stB.fold.h / 2 };
      await shot(page2, "reduced-baseline");
      const rA = await runToggle(page2, rootId, pt2, 900, { reclick: false, settleY: Y1 });
      const anRA = analyze(rA, stB.ratio, rootId, Y0);
      const eA = parsePlanner((await poll(page2, rootId)).p);
      ok("reversal", eA !== null && Math.abs(eA[1] - Y1) <= TOL, `reduced collapse: actual click, instant endpoint-only y=${eA ? eA[1].toFixed(1) : "?"} ~ ${Y1} (endpoint screenshot corroborates)`);
      await shot(page2, "reduced-collapse-endpoint");
      const rB = await runToggle(page2, rootId, pt2, 900, { reclick: false, settleY: Y0 });
      const anRB = analyze(rB, stB.ratio, rootId, Y1);
      const eB = parsePlanner((await poll(page2, rootId)).p);
      ok("reversal", eB !== null && Math.abs(eB[1] - Y0) <= TOL, `reduced expand: actual click, instant endpoint-only y=${eB ? eB[1].toFixed(1) : "?"} ~ ${Y0} (endpoint screenshot corroborates)`);
      await shot(page2, "reduced-expand-endpoint");
      data.reduced = { collapseEnd: eA ? eA[1] : null, expandEnd: eB ? eB[1] : null,
        collapse: frameTable(anRA), expand: frameTable(anRB),
        collapseDropped: rA.dropped, expandDropped: rB.dropped };
      // No intermediate pixel OR diagnostic frames either direction; root stable.
      const noIntermediate = (an, startY, endY, label, dropped) => {
        const bad = an.rows.filter((r) => r.y === null || r.dy === null
          || !(Math.abs(r.y - startY) <= TOL || Math.abs(r.y - endY) <= TOL)
          || !(Math.abs(r.dy - startY) <= TOL || Math.abs(r.dy - endY) <= TOL)).length;
        const rBad = an.rows.filter((r) => r.ry === null || Math.abs(r.ry - ROOT_Y) > TOL).length;
        return [[an.rows.length > 0 && bad === 0, `${label}: NO intermediate frames — every captured frame at ${startY} or ${endY}±${TOL} in BOTH pixel and diagnostic (viol=${bad}, frames=${an.rows.length})`],
        [rBad === 0, `${label}: root stationary y${ROOT_Y} (viol=${rBad})`],
        [dropped === 0, `${label}: probe dropped===0 (got ${dropped})`]];
      };
      for (const [c, t] of [...noIntermediate(anRA, Y0, Y1, "reduced-collapse", rA.dropped), ...noIntermediate(anRB, Y1, Y0, "reduced-expand", rB.dropped)]) ok("reversal", c, t);
    }
  } catch (err) {
    ok("motion", false, `fault: ${String(err?.message ?? err).slice(0, 200)}`);
    ok("reversal", false, "not completed — fault above (fail closed)");
  } finally {
    // Pages stay OPEN for the main runner (health read + close); restore only.
    for (const pg of [page, page2]) {
      try { await pg.evaluate(() => { if (window.__dfTreeProbe) window.__dfTreeProbe.restore(); }); } catch { /* best effort */ }
    }
  }
  return finish();
}

export default runTreeMotion;
