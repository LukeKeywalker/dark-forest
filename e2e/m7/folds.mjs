// DarkForest M7 fold-restore acceptance e2e module (`e2e/m7/folds.mjs`).
// Owner: THIS FILE ONLY ([M7-RESTORE-FOLDS] coordinator assignment; the
// sibling registration executor owns runner registration — main.mjs CASES +
// dispatch, e2e/run CASES_ALL/CASE_MODULE and coverage.json ids — which is
// ALREADY LANDED for the canonical `m7-folds` case; NOT here).
//
// CASE ROLE: the SEPARATE guard-compatible canonical case `m7-folds` — a
// fresh fixture stock on the run-owned disposable PostgreSQL isolation with
// the SAME isolation vars as m6-real (in-memory producer token, run-owned
// fake Canvas stub, fixture frozen clock DF_M4_NOW_SECONDS) PLUS
// DF_DEMO_MODE=synthetic for the ISOLATED ANA PICKER; NO manage switch
// (DF_M4_MANAGE stays absent — fail-closed disabled; this case performs NO
// manage actions and NO Canvas actions). The registration executor owns the
// in-memory env overlay; this module NEVER touches env (read-only: the
// OPTIONAL M7_FOLD_REPRO_R2 diagnostic gate), argv, files outside runDir or
// services. Synthetic fixtures only; fake external Canvas only.
//
// FIXTURE: P's REAL module e2e/m6/real-fixture.mjs (DYNAMIC import — a
// pending module never gates startup) + bounded REAL producer ingest in
// batches of <= INGEST_BATCH_LIMIT (the m6real pattern: every batch a
// genuine authenticated POST answered 204) + READ-ONLY PG parity.
//
// SURFACE: REAL fresh demo Ana picker (1440x950 viewport, DEFAULT NORMAL
// motion — reducedMotion "no-preference", NO login cookie: the demo has no
// cookie path), REAL optimized bundle, REAL Scala server WS. The fold
// controls are the GL-painted triangles; their live screen footprints are
// published by ProgressiveScene as `window.__dfM6Folds` (the ACTUAL hook
// name — the assignment's `__dfFolds` was checked against the source and is
// `__dfM6Folds`; cards ride `window.__dfHits`). The triangle geometry is
// the ORIGINAL forest.js contract (darkforest/web/static/js/forest.js
// sections 304-335/399-413/481-519/652-691/738-847 + M6GraphScene.FoldQuad
// + ProgressiveScene fold pass): a 16x32 right-pointing triangle at the
// card's right edge, vertically centered, inside a 26x52 desktop touch
// footprint (hitInset 0). The click point is the triangle's INSIDE painted
// center — the centroid (foldWidth/3, foldHeight/2) — computed ONCE per
// control and reused for EVERY click of a cycle set ("NOT reacquired each
// click": the root same-pixel discipline).
//
// RECORDER: EXACTLY the 9 literal ids below — no other ids, no skips, no
// aborts on missing features. Every phase is measured, bounded and wrapped:
// a fault records a strong FAIL-closed verdict with observations; only
// registration-contract faults (missing handles) propagate. An id that
// never gathered a single observation is a recorded FAIL — never a vacuous
// pass, never a skip-as-pass.
//
// SIBLING DEPENDENCIES (parallel workers; consumed HERE, owned ELSEWHERE):
//   * e2e/m7/fold-paint.mjs  -> measureFoldMotion({page, runDir, rootId})
//     -> {motion:{ok,detail}, reversal:{ok,detail}}  (ids m7-fold-motion,
//     m7-fold-reversal; a FRESH normal-motion page is provided by this
//     module).
//   * e2e/m7/fold-inputs.mjs -> exerciseFoldInputs({browser, server,
//     contexts, runDir, rootId}) -> {zoomTouch:{ok,detail}, keys:{ok,detail},
//     reduced:{ok,detail}}  (ids m7-fold-zoom-touch, m7-fold-keys,
//     m7-fold-reduced).
// DEVIATION (deliberate, fail-closed discipline): the siblings are consumed
// via DYNAMIC import inside try/catch rather than a static import, so a
// pending sibling module records its ids FAIL-closed ("sibling did not
// complete") instead of killing module load and every other id. The called
// signatures are EXACTLY the assignment contract.
//
// OPTIONAL r2 DIAGNOSTIC (env M7_FOLD_REPRO_R2=1 ONLY; runs BEFORE the
// actual): reproduces the Mac baseline root drift (fixture.selectedId
// y765 -> 762.6 -> 808.9 -> 857 lost) against the PINNED candidate assets
// repoRoot/target/verification/m7-impeccable-zoom-candidate-r2 (dist/main.js
// + style.css routed LOCALLY at runtime; the sha256 of the routed bytes is
// verified against the directory's own assets.sha256; the real Server/WS/
// ingest are UNCHANGED). Measurements are recorded SEPARATELY
// (runDir/folds-r2-repro.json + the summary's r2Repro section); the
// expected red there is NOT counted as current green and NEVER touches the
// 9 verdicts.
//
// BUDGET: soft cap SOFT_BUDGET_MS; over budget = recorded fail, never a
// skip. The whole case stays reliably inside the 300s watchdog (< 250s).
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { waitUntil } from "../harness/browser.mjs";
import { postIngest } from "../harness/ingest.mjs";

// The 9 literal evidence ids (dispatch order attested by e2e/run).
const FOLDS_EVIDENCE_IDS = Object.freeze([
  "m7-fold-same-pixel",
  "m7-fold-nested",
  "m7-fold-all",
  "m7-fold-motion",
  "m7-fold-reversal",
  "m7-fold-zoom-touch",
  "m7-fold-keys",
  "m7-fold-reduced",
  "m7-fold-health",
]);

const INGEST_BATCH_LIMIT = 20; // m6real bounded-batch discipline
const SOFT_BUDGET_MS = 195000; // bounded phases; over budget = recorded fail
const VIEWPORT = Object.freeze({ width: 1440, height: 950 });
const PER_FRAME_PX = 2; // the M7 same-pixel contract (both axes, CSS px)
const SAMPLE_STABLE = 10; // identical consecutive samples => settled
const SAMPLE_MIN_MS = 700; // minimum collection window per click
const SAMPLE_CAP_MS = 3000; // hard sampler cap per click
const SAMPLE_CAP_N = 240;
// MAC-R1 cycle-set timing: baseline stabilize before the first click, ~1.8s
// click spacing, the >2.2s FINAL window (2350ms — catches late moves that
// plain WS metadata can trigger), and the ~900ms post-ROOT-click metadata
// refresh offset (candidate + r1 + r2 diagnostics).
const BASELINE_STABILIZE_MS = 800;
const CLICK_INTERVAL_MS = 1800;
const FINAL_CLICK_WAIT_MS = 2350;
const REFRESH_OFFSET_MS = 900;
// Original forest.js / M6GraphScene fold geometry (world units):
const TRI_W = 16, TRI_H = 32; // foldWidth x foldHeight
const FOOT_W = 26, FOOT_H = 52; // desktop touch footprint (hitInset 0)
const FOOT_TRI_OFFSET_Y = (FOOT_H - TRI_H) / 2; // triangle top inside footprint
const NESTED_PARENT = "session:r1-s3"; // REAL-5: the one nested branch
const MAC_BASELINE_Y = Object.freeze([765, 762.6, 808.9, 857]); // historical
const R2_DIR_REL = path.join("target", "verification", "m7-impeccable-zoom-candidate-r2");
const R1_DIR_REL = path.join("target", "verification", "m7-impeccable-folds-candidate-r1");

// Restricted id charset BEFORE any SQL interpolation (harness convention).
const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
// EXACT copy of e2e/harness/m6real.mjs:103 — 8-4-4-4-12 (strict).
const CANONICAL_CONVERSATION_RE = /^canvas:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

const foldsErr = (msg) => new Error(`folds: ${msg}`);
const clip = (s, n = 300) => String(s ?? "").slice(0, n);
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function boundedWait(fn, description, { timeoutMs = 15000, pollMs = 150 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (err) {
    return { ok: false, error: clip(err?.message ?? err) };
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
// observation detail; it never aborts a phase (the DOM/GL facts are proof).
// ---------------------------------------------------------------------------
function makeShots(runDir) {
  const dir = path.join(runDir, "screenshots");
  try { fs.mkdirSync(dir, { recursive: true, mode: 0o700 }); } catch { /* shot() records */ }
  return async function shot(page, label) {
    const name = `m7-folds-${clip(label, 48)}.png`;
    try {
      fs.writeFileSync(path.join(dir, name), await page.screenshot({ fullPage: false }));
      return name;
    } catch (err) {
      return `unavailable: ${clip(err?.message ?? err, 80)}`;
    }
  };
}

// ---------------------------------------------------------------------------
// The in-page WS counting probe (installed BEFORE the first navigation via
// addInitScript so it survives the demo-picker reload — the demo.mjs proven
// wrapper discipline). COUNTS/GRAMMAR ONLY: frame types, watch generations
// (synthetic counters), close/refuse/creation counts and a BOOLEAN-only scan
// for the demo binding grammar in frame strings. NEVER a payload, NEVER a
// token value.
// ---------------------------------------------------------------------------
function wsProbeInitScript(anchorId) {
  // The anchor id is embedded as a JSON string literal (the id charset is
  // [A-Za-z0-9._:-] per SAFE_ID_RE; JSON.stringify quotes it safely). An
  // empty/absent anchor simply never matches — capture stays inert.
  const anchorLiteral = JSON.stringify(String(anchorId ?? ""));
  return {
    content:
      "window.__dfFoldWsProbe = { created: 0, sent: { watch: [], applied: 0, other: 0 }, " +
      "recv: { total: 0, byType: {} }, refuse: 0, closeCalls: 0, bindingHits: 0, anchorUsed: [] };\n" +
      "(() => {\n" +
      "  const p = window.__dfFoldWsProbe;\n" +
      "  const ANCHOR = " + anchorLiteral + ";\n" +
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
      "            } else if (obj && obj.type === 'm2.applied') {\n" +
      "              p.sent.applied += 1;\n" +
      "            } else {\n" +
      "              p.sent.other += 1;\n" +
      "            }\n" +
      "          }\n" +
      "        } catch (e) { /* not JSON / not a frame: undelivered counts stay */ }\n" +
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
      "            const type = (obj && typeof obj.type === 'string') ? obj.type : 'unknown';\n" +
      "            p.recv.byType[type] = (p.recv.byType[type] || 0) + 1;\n" +
      "            if (type === 'refuse') p.refuse += 1;\n" +
      "            // Patch proof capture: on m2.patch, for upsert ops whose\n" +
      "            // node id IS the anchor, capture ONLY the synthetic\n" +
      "            // numeric node.info.used (bounded). NEVER other fields.\n" +
      "            if (type === 'm2.patch') {\n" +
      "              const ops = Array.isArray(obj.operations) ? obj.operations\n" +
      "                : (Array.isArray(obj.ops) ? obj.ops : []);\n" +
      "              for (let i = 0; i < ops.length; i += 1) {\n" +
      "                const op = ops[i];\n" +
      "                if (!op || op.op !== 'upsert' || !op.node || op.node.id !== ANCHOR) continue;\n" +
      "                const used = (op.node.info && typeof op.node.info.used === 'number') ? op.node.info.used : null;\n" +
      "                if (used !== null && p.anchorUsed.length < 40) {\n" +
      "                  p.anchorUsed.push({ used: used, t: Math.round(performance.now()) });\n" +
      "                }\n" +
      "              }\n" +
      "            }\n" +
      "          }\n" +
      "        } catch (e) { /* undelivered/unparsed: the total still counts */ }\n" +
      "      });\n" +
      "      return ws;\n" +
      "    },\n" +
      "  });\n" +
      "})();\n",
  };
}

async function readWsProbe(page) {
  try {
    return await page.evaluate(() => {
      const p = window.__dfFoldWsProbe;
      if (!p) return null;
      return {
        created: p.created,
        watchGens: p.sent.watch.slice(),
        applied: p.sent.applied,
        recvTotal: p.recv.total,
        refuse: p.refuse,
        closeCalls: p.closeCalls,
        bindingHits: p.bindingHits,
        anchorUsed: Array.isArray(p.anchorUsed) ? p.anchorUsed.slice() : [],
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

async function readFoldHits(page) {
  return page.evaluate(() => {
    try { const a = JSON.parse(window.__dfM6Folds || "[]"); return Array.isArray(a) ? a : []; } catch { return []; }
  });
}

/** Progressive-region published probes: generation, fold count, motion. */
async function readRegion(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-region='progressive']");
    if (!el) return null;
    return {
      gen: el.getAttribute("data-generation"),
      folds: el.getAttribute("data-folds"),
      motion: el.getAttribute("data-motion"),
      anchor: el.getAttribute("data-anchor"),
      cameraX: el.getAttribute("data-camera-x"),
      cameraY: el.getAttribute("data-camera-y"),
    };
  });
}

/** Selected rows (band-list treeitems carry data-selected). */
async function selectionIds(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")]
      .filter((el) => el.getAttribute("data-selected") === "true")
      .map((el) => el.getAttribute("data-m2-id")));
}

/** Band-list row fact for one node id (presence + aria-expanded). */
async function rowFact(page, id) {
  return page.evaluate((nid) => {
    const el = document.querySelector(`[data-m2-id="${nid}"]`);
    if (!el) return null;
    return {
      expanded: el.getAttribute("aria-expanded"),
      selected: el.getAttribute("data-selected"),
    };
  }, id);
}

async function canvasBox(page) {
  return page.evaluate(() => {
    const el = document.querySelector("canvas.progressive-canvas")
      || document.querySelector("[data-region='progressive'] canvas");
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return { left: r.left, top: r.top, width: r.width, height: r.height };
  });
}

/** One consolidated state snapshot (baseline/post for every phase). */
async function readState(page, ids) {
  const [hits, foldHits, region, selection, probe, box] = await Promise.all([
    readHits(page), readFoldHits(page), readRegion(page), selectionIds(page),
    readWsProbe(page), canvasBox(page),
  ]);
  const hitIds = new Set(hits.filter((h) => h && h.id).map((h) => h.id));
  const foldIds = new Set(foldHits.filter((f) => f && f.id).map((f) => f.id));
  return {
    hits, foldHits, region, selection, probe, box,
    hitIds, foldIds,
    visible: ids.filter((id) => hitIds.has(id)),
    foldVisible: ids.filter((id) => foldIds.has(id)),
  };
}

/** Per-frame sampler: records the anchor node's painted card/fold rect plus
 *  the region probes EVERY animation frame until settled (10 identical
 *  samples after >= SAMPLE_MIN_MS) or the hard cap. Observation ONLY.
 *  `autoDone: false` disables the self-termination (stability/cap) — used
 *  by runFoldCycleSet, whose ONE continuous sampler spans baseline + ALL
 *  clicks + the final >2.2s wait and is stopped externally. Samples carry
 *  position, camera x/y, gen, hits count n, and the anchor `hit` flag. */
async function startFoldSampler(page, anchorId, { autoDone = true } = {}) {
  await page.evaluate(([id, stableNeed, minMs, capMs, capN, auto]) => {
    window.__dfFoldProbe = {
      anchorId: id, samples: [], events: [],
      done: false, stable: false, startedAt: performance.now(),
    };
    const parse = (s) => { try { const a = JSON.parse(s || "[]"); return Array.isArray(a) ? a : []; } catch { return []; } };
    const r100 = (v) => (v == null ? null : Math.round(v * 100) / 100);
    const tick = () => {
      const p = window.__dfFoldProbe;
      if (!p || p.done) return;
      const hits = parse(window.__dfHits);
      const foldHits = parse(window.__dfM6Folds);
      const regionEl = document.querySelector("[data-region='progressive']");
      const card = hits.find((h) => h && h.id === p.anchorId) || null;
      const fold = foldHits.find((f) => f && f.id === p.anchorId) || null;
      p.samples.push({
        t: Math.round(performance.now() - p.startedAt),
        x: card ? card.x : null, y: card ? card.y : null,
        fx: fold ? fold.x : null, fy: fold ? fold.y : null,
        folds: regionEl ? regionEl.getAttribute("data-folds") : null,
        gen: regionEl ? regionEl.getAttribute("data-generation") : null,
        camX: regionEl ? regionEl.getAttribute("data-camera-x") : null,
        camY: regionEl ? regionEl.getAttribute("data-camera-y") : null,
        n: hits.length,
        hit: card ? 1 : 0,
      });
      const n = p.samples.length;
      if (n >= stableNeed) {
        const key = (s) => [r100(s.x), r100(s.y), r100(s.fx), r100(s.fy), s.folds, s.gen].join("|");
        const lastKey = key(p.samples[n - 1]);
        let stable = true;
        for (let i = n - stableNeed; i < n; i += 1) {
          if (key(p.samples[i]) !== lastKey) { stable = false; break; }
        }
        p.stable = stable;
        if (auto) {
          if (stable && performance.now() - p.startedAt >= minMs) p.done = true;
          if (performance.now() - p.startedAt > capMs || n >= capN) p.done = true;
        }
      }
      if (!p.done) requestAnimationFrame(tick);
    };
    requestAnimationFrame(tick);
  }, [anchorId, SAMPLE_STABLE, SAMPLE_MIN_MS, SAMPLE_CAP_MS, SAMPLE_CAP_N, autoDone]);
}

/** Collect + clear a continuously-running sampler WITHOUT waiting for any
 *  self-termination (the cycle set stops it externally after the final
 *  window). Returns { samples, events }. */
async function stopFoldSampler(page) {
  return page.evaluate(() => {
    const p = window.__dfFoldProbe;
    const out = { samples: p ? p.samples.slice() : [], events: p ? p.events.slice() : [] };
    window.__dfFoldProbe = null;
    return out;
  });
}

/** Wait for the sampler to finish (bounded), then collect + clear it.
 *  `done` and `stable` are SEPARATE: a cap hit alone is NOT settled — the
 *  caller must require done && stable. */
async function collectFoldSamples(page) {
  await page.waitForFunction(
    () => window.__dfFoldProbe === null || window.__dfFoldProbe.done === true,
    undefined, { timeout: SAMPLE_CAP_MS + 1500 },
  ).catch(() => { /* bounded: the cap analysis below decides */ });
  return page.evaluate(() => {
    const p = window.__dfFoldProbe;
    const out = { done: !!(p && p.done), stable: !!(p && p.stable), samples: p ? p.samples.slice() : [] };
    window.__dfFoldProbe = null;
    return out;
  });
}

/** The fold triangle's ACTUAL CENTER in CLIENT (page viewport) CSS px —
 *  computed ONCE per control and REUSED for EVERY click of that control's
 *  cycle set. Formula (coordinator quick-fix): `card.x + card.w +
 *  (TRI_W/2)*scale` at `card.y + card.h/2` — the bounding-box center of
 *  the painted 16x32 triangle (+8 CSS px at desktop 100% zoom; scale =
 *  card.w/300). NOT the foldWidth/3 centroid. The `__dfM6Folds` footprint
 *  is the r2-diagnostic fallback only. */
async function foldCentroidClient(page, id, { allowCardFallback = false } = {}) {
  return page.evaluate(([foldId, triW, footW, footOffY, triH, allowFallback]) => {
    const parse = (s) => { try { const a = JSON.parse(s || "[]"); return Array.isArray(a) ? a : []; } catch { return []; } };
    const canvas = document.querySelector("canvas.progressive-canvas")
      || document.querySelector("[data-region='progressive'] canvas");
    if (!canvas) return { ok: false, why: "no progressive canvas" };
    const cRect = canvas.getBoundingClientRect();
    const card = parse(window.__dfHits).find((h) => h && h.id === foldId);
    if (card && card.w > 0 && card.h > 0) {
      // ACTUAL triangle center (coordinator quick-fix): card right edge +
      // HALF the fold width (+8 CSS px at desktop 100% zoom), at the card's
      // vertical center — the triangle bounding-box center, INSIDE the
      // painted 16x32 triangle. NOT the foldWidth/3 centroid.
      const scale = card.w / 300; // world card width at desktop layout
      const ox = card.x + card.w + (triW / 2) * scale;
      const oy = card.y + card.h / 2;
      return { ok: true, x: cRect.left + ox, y: cRect.top + oy, source: "card-rect", scale };
    }
    if (allowFallback) {
      const fold = parse(window.__dfM6Folds).find((f) => f && f.id === foldId);
      if (fold && fold.w > 0 && fold.h > 0) {
        const scale = fold.w / footW;
        const ox = fold.x + (triW / 2) * scale;
        const oy = fold.y + (footOffY + triH / 2) * scale;
        return { ok: true, x: cRect.left + ox, y: cRect.top + oy, source: "__dfM6Folds", scale };
      }
    }
    return { ok: false, why: "card rect (or fold footprint) not published for id" };
  }, [id, TRI_W, FOOT_W, FOOT_TRI_OFFSET_Y, TRI_H, allowCardFallback === true]);
}

// ---------------------------------------------------------------------------
// The REAL isolated demo Ana picker (demo.mjs discipline): NO cookie is ever
// added (the demo has no cookie path; this case performs NO shared login).
// The sentinel + mount-counter fresh-window barrier proves the REAL
// dispose+reload; then the REAL graph surface is awaited.
// ---------------------------------------------------------------------------
async function openAnaGraphPage(context, server, { timeoutMs = 20000, rootId = null, requireFold = true, pageSetup = null } = {}) {
  const page = await context.newPage();
  await page.setViewportSize(VIEWPORT);
  await page.addInitScript(wsProbeInitScript(rootId));
  if (pageSetup) await pageSetup(page); // BEFORE the first goto (r2 routing)
  await page.goto(`${server.origin}/dark-forest/demo`, { waitUntil: "domcontentloaded", timeout: timeoutMs });
  await page.waitForSelector('[data-testid="demo-account"]', { timeout: timeoutMs });
  await page.evaluate(() => {
    if (window.__dfDemoSentinel === undefined) window.__dfDemoSentinel = "pre-choose";
  });
  try {
    await page.selectOption('[data-testid="demo-account"]', "ana");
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
  const connected = await boundedWait(async () => {
    const state = await page.evaluate(() =>
      document.querySelector("[data-connection]")?.getAttribute("data-connection") ?? null);
    return state === "connected" ? true : false;
  }, "demo app WS connected", { timeoutMs });
  if (!connected.ok) throw foldsErr(`demo picker: app never connected (${connected.error})`);
  if (rootId) {
    const graph = await boundedWait(async () => {
      const hits = await readHits(page);
      const hasRoot = hits.some((h) => h && h.id === rootId);
      if (!hasRoot) return false;
      if (!requireFold) return true;
      const foldHits = await readFoldHits(page);
      return foldHits.some((f) => f && f.id === rootId) ? true : false;
    }, `graph ready: root ${clip(rootId, 40)} card + fold published`, { timeoutMs: 25000 });
    if (!graph.ok) throw foldsErr(`graph never became ready (${graph.error})`);
  }
  return page;
}

/** Diagnostics collector per page (health id): pageerror + console errors.
 *  Text is CLIPPED and token-redacted at record time. */
function attachDiagnostics(page, collector) {
  page.on("pageerror", (err) => {
    collector.pageErrors.push(clip(err?.message ?? err, 200));
  });
  page.on("console", (msg) => {
    if (msg.type() === "error") collector.consoleErrors.push(clip(msg.text(), 200));
  });
}

// ---------------------------------------------------------------------------
// Fold CYCLE SET (MAC-R1 discipline) — ONE continuous rAF sampler spanning
// baseline + ALL clicks + the final wait. Applies to the ROOT set, the
// NESTED set, and the toolbar expand-one/reclose PAIR:
//  - 800ms BASELINE STABILIZE (sampler armed; the baseline itself must be
//    stable: anchor present + <= PER_FRAME_PX every frame, settled);
//  - the SAME fixed original pointer for EVERY click at ~1.8s spacing;
//  - after the FINAL click: sampling CONTINUES >2.2s (2350ms final window —
//    plain WS metadata can trigger late moves after ~850/1179ms on Mac);
//  - EVERY rAF sampled INCLUDING late moves; per window: NO drift
//    (<= PER_FRAME_PX both axes, every frame), NO disappearance (anchor
//    present every frame), settled by window end. The 3s settle budget
//    applies ONLY with enough frames (>= SAMPLE_STABLE); NO >4s extra waits
//    on expected old-diagnostic misses — windows are FIXED and misses fail
//    fast inside them;
//  - per window end: folds attr, branch control, children visibility,
//    selection unchanged, and EXACTLY ONE acknowledged WS watch per fold
//    click (the ~900ms refresh must NOT add watches — verified here, never
//    skipped);
//  - refreshFn (optional) awaited ~900ms after each ROOT click; status
//    recorded per click; refreshRequired => the set FAILS if the refresh is
//    unavailable or any refresh fails (fail closed, never skipped).
// Returns { ok, detail, results[], refreshStatuses[], samples, events,
// baseline, allSamples }.
// ---------------------------------------------------------------------------
async function runFoldCycleSet(page, {
  labelPrefix, point, anchorId, baseRect, allIds,
  clicks, refreshFn = null, refreshRequired = false, shotFn = null, onEnd = null,
  patchStrict = false, exemplarIds = [], geomPhase = "expand",
}) {
  const results = [];
  const refreshStatuses = [];
  const patchChecks = [];
  const patchFaults = [];
  const geomPerCycle = [];
  const emptySet = (detail) => ({
    ok: false, detail, results, refreshStatuses, patchChecks, patchFaults,
    samples: [], events: [], baseline: null, allSamples: [],
    geomPerCycle, baseExemplarY: null,
  });
  if (!point.ok) return emptySet(`fixed point unavailable (${point.why}) — cycle set not run (fail-closed)`);
  if (refreshRequired && !refreshFn) {
    return emptySet("metadata refresh REQUIRED for the candidate but unavailable — fail closed, never skipped");
  }

  await startFoldSampler(page, anchorId, { autoDone: false });
  // --- baseline stabilize 800ms (sampler running) ---
  await sleep(BASELINE_STABILIZE_MS);
  const baseState = await readState(page, allIds);
  const baseSelection = baseState.selection.slice().sort();
  let prevProbe = baseState.probe;
  // Patch-proof cursor: anchor upserts captured BEFORE the first click are
  // baseline traffic; only entries AFTER a click's marker are that click's.
  let prevUsedN = Array.isArray(baseState.probe?.anchorUsed) ? baseState.probe.anchorUsed.length : 0;
  // Baseline SCREEN geometry: hit rects are camera-mapped screen space
  // (ProgressiveScene.hitRects: screenOf + width*camera.scale). EVERY
  // pre-cycle visible card + fold marker must restore to the SAME x,y,w,h
  // within PER_FRAME_PX on every completed re-expand, at the SAME camera
  // (the canonical explicit fold-target contract — catches residual
  // child/ancestor drift such as child y 173.5->233.9, root y 478.5->538.3).
  const baseGeom = new Map(baseState.hits.filter((h) => h && h.id).map((h) => [h.id, h]));
  const baseFoldGeom = new Map(baseState.foldHits.filter((f) => f && f.id).map((f) => [f.id, f]));
  const baseCam = { x: baseState.region?.cameraX ?? null, y: baseState.region?.cameraY ?? null };
  const baseExemplarY = {};
  for (const ex of exemplarIds) {
    const h = baseState.hits.find((x) => x && x.id === ex);
    baseExemplarY[ex] = h ? round2(h.y) : null;
  }

  const endFacts = [];
  for (let i = 0; i < clicks.length; i += 1) {
    const c = clicks[i];
    const label = `${labelPrefix}-c${i + 1}-${c.phase}`;
    // window-start marker (page clock) immediately before the REAL click
    await page.evaluate((lb) => {
      const p = window.__dfFoldProbe;
      if (p) p.events.push({ t: Math.round(performance.now() - p.startedAt), label: lb });
    }, label);
    const clickStart = Date.now();
    await page.mouse.click(point.x, point.y);

    // ~900ms after a ROOT click: force realistic metadata changes (status
    // recorded per click; never skipped when refreshFn is provided).
    let refreshStatus = null;
    if (refreshFn && c.withRefresh) {
      const waitMs = Math.max(0, REFRESH_OFFSET_MS - (Date.now() - clickStart));
      if (waitMs > 0) await sleep(waitMs);
      try {
        const r = await refreshFn();
        refreshStatus = (r && typeof r === "object")
          ? { ok: r.ok === true, detail: clip(String(r.detail ?? ""), 300),
              used: (typeof r.used === "number") ? r.used : null }
          : { ok: false, detail: "refresh returned a non-object", used: null };
      } catch (err) {
        refreshStatus = { ok: false, detail: `refresh threw: ${clip(String(err?.message ?? err), 200)}`, used: null };
      }
      refreshStatuses.push({ click: i + 1, phase: c.phase, ...refreshStatus });
    }

    // window length: until the NEXT click, or the FINAL >2.2s wait
    const windowMs = i === clicks.length - 1 ? FINAL_CLICK_WAIT_MS : CLICK_INTERVAL_MS;
    const elapsed = Date.now() - clickStart;
    if (elapsed < windowMs) await sleep(windowMs - elapsed);

    // window-end facts (read BETWEEN windows — before the next click)
    const fails = [];
    const post = await readState(page, allIds);
    const anchorNow = post.hits.find((h) => h && h.id === anchorId);
    if (c.expectedFoldsAttr !== null && post.region?.folds !== c.expectedFoldsAttr) {
      fails.push(`data-folds='${post.region?.folds ?? "?"}' expected '${c.expectedFoldsAttr}' at window end`);
    }
    const row = await rowFact(page, anchorId);
    if (!row) fails.push(`branch control row for ${clip(anchorId, 40)} disappeared`);
    else if (row.expanded !== c.expectedExpanded) {
      fails.push(`row aria-expanded='${row.expanded}' expected '${c.expectedExpanded}'`);
    }
    if (!post.foldIds.has(anchorId)) fails.push("fold footprint no longer published for the anchor");
    const hiddenIds = allIds.filter((id) => c.expectHiddenAfter.includes(id) && post.hitIds.has(id));
    if (hiddenIds.length > 0) fails.push(`still visible at window end: ${hiddenIds.slice(0, 6).join(",")}`);
    const visMissing = c.expectVisibleAfter.filter((id) => !post.hitIds.has(id));
    if (visMissing.length > 0) fails.push(`not restored by window end: ${visMissing.slice(0, 6).join(",")}`);
    const selectionSame = JSON.stringify(post.selection.slice().sort()) === JSON.stringify(baseSelection);
    if (!selectionSame) fails.push(`selection changed: ${JSON.stringify(post.selection)} -> ${JSON.stringify(baseSelection)}`);
    // EXACTLY ONE acknowledged watch per fold click — the refresh must NOT
    // add watches (verified here, never skipped).
    let watchDelta = null;
    if (!prevProbe || !post.probe) {
      fails.push("ws probe unreadable (prev/window-end)");
    } else {
      watchDelta = post.probe.watchGens.length - prevProbe.watchGens.length;
      const appliedDelta = post.probe.applied - prevProbe.applied;
      const recvDelta = post.probe.recvTotal - prevProbe.recvTotal;
      const lastGen = Number.parseInt(post.probe.watchGens.at(-1) ?? "", 10);
      const prevLastGen = Number.parseInt(prevProbe.watchGens.at(-1) ?? "", 10);
      if (watchDelta !== 1) fails.push(`watch frames delta=${watchDelta} expected exactly 1 (no excess — refresh must not watch)`);
      if (Number.isFinite(lastGen) && Number.isFinite(prevLastGen) && lastGen <= prevLastGen) {
        fails.push(`watch generation did not advance (${prevLastGen} -> ${lastGen})`);
      }
      if (appliedDelta < 1) fails.push(`no m2.applied ack after the watch (delta=${appliedDelta})`);
      if (recvDelta < 1) fails.push(`no server reply frames after the watch (delta=${recvDelta})`);
      if (post.probe.refuse !== 0) fails.push(`server refused frames: ${post.probe.refuse}`);
      if (post.probe.closeCalls !== 0) fails.push(`ws close() calls: ${post.probe.closeCalls}`);
    }
    prevProbe = post.probe;
    if (refreshStatus && !refreshStatus.ok) {
      fails.push(`refresh at ~${REFRESH_OFFSET_MS}ms FAILED: ${refreshStatus.detail}`);
    }
    // Patch proof (NO extra waits): when the refresh SUCCEEDED, its upsert
    // must have been RECEIVED on the real page — an anchor numeric
    // info.used captured since the previous window end must EXACTLY equal
    // r.used (1000+n). Candidate (patchStrict): mismatch is RED mandatory.
    // Diagnostic: recorded in patchFaults — never silently skipped.
    let patchCheck = null;
    if (refreshStatus && refreshStatus.ok && refreshStatus.used !== null) {
      const usedNow = Array.isArray(post.probe?.anchorUsed) ? post.probe.anchorUsed : [];
      const fresh = usedNow.slice(prevUsedN);
      const match = fresh.some((e) => e && e.used === refreshStatus.used);
      patchCheck = {
        expected: refreshStatus.used,
        captured: fresh.length ? (fresh[fresh.length - 1].used ?? null) : null,
        freshN: fresh.length, match,
      };
      patchChecks.push({ click: i + 1, phase: c.phase, ...patchCheck });
      if (!match) {
        const msg = `patch proof: expected used=${refreshStatus.used} received=${patchCheck.captured ?? "none"} (fresh=${fresh.length})`;
        if (patchStrict) fails.push(msg);
        else patchFaults.push(msg);
      }
    }
    prevUsedN = Array.isArray(post.probe?.anchorUsed) ? post.probe.anchorUsed.length : prevUsedN;
    // Geometry restoration on the return to the cycle's ORIGINAL state
    // (geomPhase): root/nested originals are EXPANDED (check expand); the
    // toolbar pair's original is COLLAPSED (check the reclose — open-one
    // legitimately reflows). Screen space: every pre-cycle visible card +
    // fold marker back to the SAME x,y,w,h <= PER_FRAME_PX at the SAME
    // camera; NO missing; quantitative per cycle — concise ACTUAL failure
    // FIRST incl. child facts. All other checks stay pinned on EVERY click.
    let geom = null;
    if (c.phase === geomPhase) {
      let maxDisp = 0, missing = 0, worst = null;
      const geomFails = [];
      if (baseGeom.size === 0 || baseFoldGeom.size === 0) {
        geomFails.push(`baseline geometry EMPTY (cards=${baseGeom.size} folds=${baseFoldGeom.size}) — restoration unverifiable (fail-closed)`);
      }
      const checkRects = (baseMap, postList, kind) => {
        const postMap = new Map(postList.filter((h) => h && h.id).map((h) => [h.id, h]));
        for (const [id, b] of baseMap) {
          const p = postMap.get(id);
          if (!p) { missing += 1; continue; }
          const dx = Math.abs(p.x - b.x), dy = Math.abs(p.y - b.y);
          const dw = Math.abs((p.w ?? 0) - (b.w ?? 0)), dh = Math.abs((p.h ?? 0) - (b.h ?? 0));
          const d = Math.max(dx, dy, dw, dh);
          if (d > maxDisp) { worst = { id, kind, dx: round2(dx), dy: round2(dy), dw: round2(dw), dh: round2(dh) }; maxDisp = d; }
          if (d > PER_FRAME_PX) {
            geomFails.push(`${kind}:${id} d=${round2(d)} (dx=${round2(dx)} dy=${round2(dy)} dw=${round2(dw)} dh=${round2(dh)})`);
          }
        }
      };
      checkRects(baseGeom, post.hits, "card");
      checkRects(baseFoldGeom, post.foldHits, "fold");
      if (missing > 0) {
        geomFails.push(`${missing} baseline-visible card(s)/fold marker(s) MISSING at window end`);
      }
      const camSame = (post.region?.cameraX ?? null) === baseCam.x
        && (post.region?.cameraY ?? null) === baseCam.y;
      if (!camSame) {
        geomFails.push(`camera moved: baseline=(${baseCam.x},${baseCam.y}) end=(${post.region?.cameraX ?? "?"},${post.region?.cameraY ?? "?"})`);
      }
      const exemplarY = {};
      for (const ex of exemplarIds) {
        const h = post.hits.find((x) => x && x.id === ex);
        exemplarY[ex] = h ? round2(h.y) : null;
      }
      geom = { maxDisp: round2(maxDisp), missing, worst, camSame, exemplarY, failN: geomFails.length };
      geomPerCycle.push({ label, ...geom });
      if (geomFails.length > 0) {
        fails.push(`GEOM ${label}: maxDisp=${geom.maxDisp}px missing=${missing} camera=${camSame ? "same" : "MOVED"} ` +
          `worst=${worst ? `${worst.kind}:${worst.id}(dx=${worst.dx} dy=${worst.dy} dw=${worst.dw} dh=${worst.dh})` : "none"} ` +
          geomFails.slice(0, 4).join("; "));
      }
    }
    // optional per-window-end independence hook (nested: lane/root x-drift)
    let extraDetail = "";
    if (onEnd) {
      try {
        const extra = await onEnd(post, anchorNow, watchDelta, c);
        if (extra && Array.isArray(extra.fails)) fails.push(...extra.fails.map((m) => clip(m)));
        if (extra && extra.detail) extraDetail = clip(String(extra.detail), 300);
      } catch (err) {
        fails.push(`onEnd hook threw: ${clip(String(err?.message ?? err), 200)}`);
      }
    }
    endFacts.push({ label, fails, watchDelta, post, anchorNow, extraDetail, patchCheck, geom });
  }

  const collected = await stopFoldSampler(page);
  const events = collected.events;
  const samples = collected.samples;
  const lastT = samples.length ? samples[samples.length - 1].t : 0;
  const analyzeWindow = (start, end) => {
    let frames = 0, missing = 0, maxDX = 0, maxDY = 0;
    const win = [];
    for (const s of samples) {
      if (s.t < start || s.t >= end) continue;
      frames += 1;
      win.push(s);
      if (s.x === null || s.y === null) { missing += 1; continue; }
      maxDX = Math.max(maxDX, Math.abs(s.x - baseRect.x));
      maxDY = Math.max(maxDY, Math.abs(s.y - baseRect.y));
    }
    let stable = false;
    if (win.length >= SAMPLE_STABLE) {
      const key = (s) => [round2(s.x), round2(s.y), round2(s.fx), round2(s.fy), s.folds, s.gen].join("|");
      const lastKey = key(win[win.length - 1]);
      stable = true;
      for (let i = win.length - SAMPLE_STABLE; i < win.length; i += 1) {
        if (key(win[i]) !== lastKey) { stable = false; break; }
      }
    }
    return { frames, missing, maxDX, maxDY, stable, win };
  };

  // baseline window: [0, first click marker)
  const baseWin = analyzeWindow(0, events.length ? events[0].t : lastT);
  const baselineOk = baseWin.frames >= SAMPLE_STABLE && baseWin.missing === 0
    && baseWin.maxDX <= PER_FRAME_PX && baseWin.maxDY <= PER_FRAME_PX && baseWin.stable;

  // per-click windows: [marker_i, marker_{i+1}) — final: [marker_n, lastT]
  for (let i = 0; i < clicks.length; i += 1) {
    const start = events[i] ? events[i].t : lastT;
    const end = i + 1 < events.length ? events[i + 1].t : lastT;
    const win = analyzeWindow(start, end);
    const ef = endFacts[i];
    const fails = [...ef.fails];
    if (win.frames < SAMPLE_STABLE) {
      fails.push(`only ${win.frames} frames in window (<${SAMPLE_STABLE}) — cannot settle (fixed window, no extra wait; fail-closed)`);
    }
    if (win.missing > 0) fails.push(`anchor vanished in ${win.missing}/${win.frames} frames`);
    if (!(win.maxDX <= PER_FRAME_PX && win.maxDY <= PER_FRAME_PX)) {
      fails.push(`drift dx=${win.maxDX.toFixed(2)} dy=${win.maxDY.toFixed(2)} exceeds ${PER_FRAME_PX}px both axes`);
    }
    if (!win.stable) fails.push("not settled by window end (late moves within the window)");
    const ok = fails.length === 0;
    let shotName = "";
    if (!ok && shotFn) {
      shotName = await shotFn(page, `${ef.label}-failure`).catch(() => "");
    }
    const detail = `${ef.label} frames=${win.frames} missing=${win.missing} `
      + `drift=${win.maxDX.toFixed(2)}/${win.maxDY.toFixed(2)} settled=${win.stable} `
      + `watch+${ef.watchDelta ?? "?"} folds='${ef.post.region?.folds ?? "?"}' `
      + `anchorY=${ef.anchorNow ? round1(ef.anchorNow.y) : "gone"}`
      + (ef.extraDetail ? ` ${ef.extraDetail}` : "")
      + (ef.fails.length ? ` FAILS: ${ef.fails.join("; ")}` : "")
      + (shotName ? ` shot=${shotName}` : "");
    results.push({
      label: ef.label, ok, detail,
      facts: {
        frames: win.frames, missing: win.missing,
        maxDX: win.maxDX, maxDY: win.maxDY, settled: win.stable,
        watchDelta: ef.watchDelta,
        anchorY: ef.anchorNow ? ef.anchorNow.y : null,
        cameraX: ef.post.region?.cameraX ?? null,
        cameraY: ef.post.region?.cameraY ?? null,
        hitsN: ef.post.hits.length, anchor: anchorId,
        patchCheck: ef.patchCheck,
      },
      shotName,
    });
  }

  const ok = baselineOk && results.every((r) => r.ok);
  const detail = `cycle set ${labelPrefix}: baseline=${baselineOk ? "stable" : "UNSTABLE"} `
    + `clicks=${results.filter((r) => r.ok).length}/${results.length} ok`
    + (refreshStatuses.length ? ` refresh=${refreshStatuses.filter((r) => r.ok).length}/${refreshStatuses.length} ok` : "");
  return {
    ok, detail, results, refreshStatuses, patchChecks, patchFaults, samples, events,
    geomPerCycle, baseExemplarY,
    baseline: {
      frames: baseWin.frames, missing: baseWin.missing,
      maxDX: baseWin.maxDX, maxDY: baseWin.maxDY, stable: baseWin.stable,
    },
    allSamples: samples,
  };
}

/** A toolbar/all-fold action (NO fold anchor — the root may legitimately
 *  move, so per-frame pixels are NOT asserted): settled verdict, fold-set
 *  expectation, ONE acknowledged watch, no selection change, visibility. */
async function measureToolbarAction(page, {
  label, action, anchorId,
  expectedFoldsMin = null, expectFoldsAfter = undefined,
  expectHiddenAfter = [], expectVisibleAfter = [],
  allIds,
}) {
  const facts = [];
  let ok = true;
  const fail = (m) => { ok = false; facts.push(`FAIL ${clip(m)}`); };

  const pre = await readState(page, allIds);
  const preGen = Number.parseInt(pre.region?.gen ?? "", 10);

  await startFoldSampler(page, anchorId);
  await action();
  const collected = await collectFoldSamples(page);
  const post = await readState(page, allIds);
  const postProbe = post.probe;
  const postGen = Number.parseInt(post.region?.gen ?? "", 10);

  const settled = collected.done && collected.stable;
  if (!settled) fail(`not settled (done=${collected.done} stable=${collected.stable} samples=${collected.samples.length})`);
  if (expectFoldsAfter !== undefined && post.region?.folds !== expectFoldsAfter) {
    fail(`data-folds='${post.region?.folds ?? "?"}' expected '${expectFoldsAfter}'`);
  }
  if (expectedFoldsMin !== null) {
    const n = Number.parseInt(post.region?.folds ?? "", 10);
    if (!Number.isFinite(n) || n < expectedFoldsMin) {
      fail(`data-folds='${post.region?.folds ?? "?"}' below the minimum ${expectedFoldsMin}`);
    }
  }
  const genDelta = postGen - preGen;
  if (!(genDelta >= 1)) fail(`window generation did not advance (delta=${genDelta}) — no watch replacement observed`);
  if (!pre.probe || !postProbe) {
    fail("ws probe unreadable (pre/post)");
  } else {
    const watchDelta = postProbe.watchGens.length - pre.probe.watchGens.length;
    if (watchDelta !== 1) fail(`watch frames sent: delta=${watchDelta} expected exactly 1 (no excess)`);
    if (postProbe.applied - pre.probe.applied < 1) fail("no m2.applied ack after the watch");
    if (postProbe.recvTotal - pre.probe.recvTotal < 1) fail("no server reply frames after the watch");
    if (postProbe.refuse !== 0) fail(`server refused frames: ${postProbe.refuse}`);
    if (postProbe.closeCalls !== 0) fail(`ws close() calls: ${postProbe.closeCalls}`);
  }
  const selectionSame = JSON.stringify(pre.selection.slice().sort())
    === JSON.stringify(post.selection.slice().sort());
  if (!selectionSame) fail(`selection changed: ${JSON.stringify(pre.selection)} -> ${JSON.stringify(post.selection)}`);
  const hiddenIds = allIds.filter((id) => expectHiddenAfter.includes(id) && post.hitIds.has(id));
  if (hiddenIds.length > 0) fail(`still visible: ${hiddenIds.slice(0, 6).join(",")}`);
  if (expectVisibleAfter.length > 0) {
    const restored = await boundedWait(async () => {
      const hits = await readHits(page);
      const hitIds = new Set(hits.filter((h) => h && h.id).map((h) => h.id));
      return expectVisibleAfter.every((id) => hitIds.has(id)) ? true : false;
    }, `visible set restored after ${label}`, { timeoutMs: 4000 });
    if (!restored.ok) fail(`visible set not restored (${restored.error})`);
  }
  const detail = `${label} settled=${settled} folds='${post.region?.folds ?? "?"}' gen+${genDelta} selSame=${selectionSame} ${facts.join("; ")}`;
  return { ok, detail, foldsAfter: post.region?.folds ?? null, facts: {
    settled, stable: collected.stable, done: collected.done,
    cameraX: post.region?.cameraX ?? null, cameraY: post.region?.cameraY ?? null,
    hitsN: post.hits.length, anchor: anchorId,
  } };
}

// ---------------------------------------------------------------------------
// OPTIONAL candidate diagnostic (M7_FOLD_REPRO_R2=1 gates BOTH; runs BEFORE
// the actual). kind "r1" pins the archived
// target/verification/m7-impeccable-folds-candidate-r1 assets; kind "r2"
// pins target/verification/m7-impeccable-zoom-candidate-r2. ONLY
// dist/main.js + style.css are routed LOCALLY at runtime (the routed
// bytes' sha256 is verified against that directory's own assets.sha256;
// the HMR shim /dark-forest/main.js stays the REAL server's); the real
// Server/WS/ingest/fake Canvas are UNCHANGED. MAC-R1 discipline applies:
// 800ms baseline stabilize, ~1.8s spacing x6 at the SAME fixed point,
// >2.2s FINAL wait, EVERY rAF sampled, and the ~900ms metadata refresh
// after EACH ROOT click (status recorded per click; a missing/failed
// refresh FAULTS the artifact — fail closed, never silently skipped).
// Measurements are recorded SEPARATELY — the expected red is NOT counted
// as current green and never touches the 9 verdicts. Never throws
// (artifact is best-effort).
// ---------------------------------------------------------------------------
async function runCandidateReproDiagnostic({
  kind, server, browser, contexts, runDir, repoRoot,
  refresh, refreshLoadError, rootId, descendantIds,
}) {
  const dirRel = kind === "r1" ? R1_DIR_REL : R2_DIR_REL;
  const artifactName = kind === "r1" ? "folds-r1-repro.json" : "folds-r2-repro.json";
  const artifact = {
    gate: "M7_FOLD_REPRO_R2",
    kind,
    assetsDir: dirRel,
    purpose: `Mac baseline root drift reproduction on the pinned ${kind} candidate (diagnostic ONLY)`,
    verdictNote: "expected red is NOT counted as current green; never part of the 9 m7-fold-* verdicts",
    macBaselineReference: MAC_BASELINE_Y.slice(),
  };
  let context = null;
  try {
    const candDir = path.join(repoRoot, dirRel);
    const shaPath = path.join(candDir, "assets.sha256");
    const declared = new Map();
    for (const line of fs.readFileSync(shaPath, "utf8").split("\n")) {
      const m = /^([0-9a-f]{64})\s+(\S+)\s*$/.exec(line.trim());
      if (m) declared.set(m[2], m[1]);
    }
    const sha256Of = (p) => crypto.createHash("sha256").update(fs.readFileSync(p)).digest("hex");
    const mainPath = path.join(candDir, "dist", "main.js");
    const cssPath = path.join(candDir, "style.css");
    const actual = { main: sha256Of(mainPath), css: sha256Of(cssPath) };
    const verified = declared.get(path.join("dist", "main.js")) === actual.main
      && declared.get("style.css") === actual.css;
    artifact.sha256 = { expected: { main: declared.get("dist/main.js") ?? null, css: declared.get("style.css") ?? null }, actual, verified };
    if (!verified) {
      artifact.fault = `${kind} assets.sha256 mismatch/missing — diagnostic NOT run (fail-closed)`;
      return artifact;
    }
    const mainBytes = fs.readFileSync(mainPath);
    const cssBytes = fs.readFileSync(cssPath);
    // Route ONLY the REAL bundle + stylesheet: /dark-forest/main.js is the
    // HMR SHIM (browser/web/main.js) that imports ./dist/main.js — the
    // actual bundle URL is /dark-forest/dist/main.js (Scala asset route
    // `dark-forest :: rest` serves browser/web; confirmed in the shim's
    // `import * as ForestModule from "./dist/main.js"`). The shim itself
    // stays the REAL server's; only dist/main.js + style.css are pinned.
    artifact.routed = ["dist/main.js (via **/dark-forest/dist/main.js)", "style.css (via **/dark-forest/style.css)"];
    artifact.wrapperUnpinned = "/dark-forest/main.js (HMR shim) served by the REAL server — unchanged";
    artifact.unchanged = "real Server process, real WS, real ingest, fake Canvas stub, stock PG — untouched";
    const fulfilledCounts = { "dist/main.js": 0, "style.css": 0 };

    context = await browser.newContext({
      viewport: VIEWPORT, deviceScaleFactor: 1, reducedMotion: "no-preference",
    });
    contexts.push(context);
    const page = await openAnaGraphPage(context, server, {
      rootId,
      requireFold: false, // the archived candidate may not publish __dfM6Folds
      pageSetup: async (p) => {
        await p.route("**/dark-forest/dist/main.js", (route) => {
          fulfilledCounts["dist/main.js"] += 1;
          return route.fulfill({ status: 200, contentType: "application/javascript", body: mainBytes });
        });
        await p.route("**/dark-forest/style.css", (route) => {
          fulfilledCounts["style.css"] += 1;
          return route.fulfill({ status: 200, contentType: "text/css", body: cssBytes });
        });
      },
    });
    artifact.fulfilledCounts = { ...fulfilledCounts };
    // EACH asset must have been fulfilled at least once (not merely the sum).
    if (fulfilledCounts["dist/main.js"] === 0 || fulfilledCounts["style.css"] === 0) {
      artifact.fault = `zero fulfilled assets (dist/main.js=${fulfilledCounts["dist/main.js"]}, style.css=${fulfilledCounts["style.css"]}) — the route never matched; diagnostic NOT run (fail-closed)`;
      return artifact;
    }

    // Baseline + the triangle-center point ONCE (card-rect formula; the
    // __dfM6Folds derivation stays an archived-candidate fallback).
    const base = await readState(page, [rootId, ...descendantIds]);
    const rootCard = base.hits.find((h) => h && h.id === rootId);
    if (!rootCard) throw foldsErr(`${kind}: root card never published`);
    const point = await foldCentroidClient(page, rootId, { allowCardFallback: true });
    if (!point.ok) throw foldsErr(`${kind}: fold centroid unavailable (${point.why})`);
    artifact.centroidSource = point.source;
    artifact.viewport = VIEWPORT;
    artifact.motion = "normal (no-preference)";

    const baseRect = { x: rootCard.x, y: rootCard.y };
    // Viewport-honest visibility: only the baseline-ON-SCREEN descendants
    // can be asserted restored after expand (the graph is viewport-bounded).
    const visDesc = descendantIds.filter((id) => base.hitIds.has(id));
    const allIds = [rootId, ...descendantIds];
    const clicks = [];
    for (let cycle = 1; cycle <= 3; cycle += 1) {
      clicks.push(
        { phase: "collapse", withRefresh: true, expectedFoldsAttr: "1", expectedExpanded: "false",
          expectHiddenAfter: descendantIds, expectVisibleAfter: [] },
        { phase: "expand", withRefresh: true, expectedFoldsAttr: "0", expectedExpanded: "true",
          expectHiddenAfter: [], expectVisibleAfter: visDesc },
      );
    }
    // MAC-R1 cycle set: 800ms baseline, ~1.8s spacing, >2.2s final wait,
    // EVERY rAF sampled; ~900ms metadata refresh after EACH ROOT click.
    const set = await runFoldCycleSet(page, {
      labelPrefix: kind, point, anchorId: rootId, baseRect, allIds,
      clicks, refreshFn: refresh, refreshRequired: false,
    });
    // Refresh contract: never skipped — a missing/failed refresh FAULTS the
    // artifact (fail closed); the diagnostic red still never touches the 9.
    if (!refresh) {
      artifact.fault = `metadata refresh unavailable (${clip(String(refreshLoadError ?? "unknown"), 200)}) — diagnostic fault-closed; refresh never silently skipped`;
    } else if (set.refreshStatuses.some((r) => !r.ok)) {
      artifact.fault = "metadata refresh failed during the diagnostic — recorded, never skipped";
    }
    // Patch proof: recorded per click; mismatches FAULT the artifact too
    // (never silently skipped); the diagnostic red still never touches the 9.
    artifact.patchChecks = set.patchChecks;
    artifact.patchFaults = set.patchFaults;
    if (set.patchFaults.length > 0) {
      artifact.fault = `${artifact.fault ? `${artifact.fault}; ` : ""}patch proof mismatch recorded (${set.patchFaults.length}) — never silently skipped`;
    }
    artifact.baseline = set.baseline;
    artifact.events = set.events;
    artifact.clickResults = set.results.map((r) => ({ label: r.label, ok: r.ok, detail: r.detail }));
    artifact.refreshStatuses = set.refreshStatuses;
    const yTrajectory = [round1(baseRect.y)];
    const perCycleDrift = [];
    const settledFlags = [];
    for (const r of set.results) {
      if (r.facts.anchorY !== null) yTrajectory.push(round1(r.facts.anchorY));
      perCycleDrift.push(round2(Math.max(r.facts.maxDX, r.facts.maxDY)));
      settledFlags.push(r.facts.settled);
    }
    artifact.pointTrajectory = set.results.map((r, i) => ({
      cycle: Math.floor(i / 2) + 1, phase: i % 2 === 0 ? "collapse" : "expand",
      point: { x: round2(point.x), y: round2(point.y) },
      cameraX: r.facts.cameraX, cameraY: r.facts.cameraY,
      hitsN: r.facts.hitsN, anchor: r.facts.anchor,
    }));
    artifact.baselineY = yTrajectory[0];
    artifact.yAfterEachClick = yTrajectory.slice(1);
    artifact.perClickMaxDriftPx = perCycleDrift;
    artifact.settledPerClick = settledFlags;
    // ACTUAL per-frame samples (position/camera/gen/n/hit) — bounded JSON.
    const r2n = (v) => (v === null || v === undefined ? null : round2(v));
    artifact.frameSamples = set.samples.map((s) => ({
      t: s.t, x: r2n(s.x), y: r2n(s.y), fx: r2n(s.fx), fy: r2n(s.fy),
      folds: s.folds, gen: s.gen, camX: s.camX, camY: s.camY, n: s.n, hit: s.hit,
    }));
    const probe = await readWsProbe(page);
    artifact.wsSanity = probe ? { created: probe.created, refuse: probe.refuse, closeCalls: probe.closeCalls } : null;
    artifact.measurements = {
      yTrajectory,
      driftVsBaseline: yTrajectory.map((y) => round1(y - yTrajectory[0])),
      note: "recorded separately; red here is the EXPECTED historical fault, not a current verdict",
    };
    if (kind === "r2") artifact.measurementsR2 = artifact.measurements; // preserve the r2 field
  } catch (err) {
    artifact.fault = clip(err?.message ?? err);
  } finally {
    if (context) await context.close().catch(() => { /* already gone */ });
    try {
      fs.writeFileSync(path.join(runDir, artifactName),
        JSON.stringify(artifact, null, 2) + "\n", { mode: 0o600 });
    } catch { /* artifact is best-effort; verdicts live in the Recorder */ }
  }
  return artifact;
}

const round1 = (v) => (v === null || v === undefined ? null : Math.round(v * 10) / 10);
const round2 = (v) => Math.round(v * 100) / 100;

// ---------------------------------------------------------------------------
// Main entry. Signature is the frozen registration contract (sibling
// parity with selection-claims/usability/adaptive):
//   runFolds({server, pg, browser, contexts, recorder, runDir, stub,
//             producerToken, seed, repoRoot, assetRoot})
// -> { ok, ids }; ALWAYS writes folds-summary.json under runDir.
// NEVER throws for case-level findings (fail-closed via recorded verdicts);
// only registration-contract faults (missing handles) propagate.
// ---------------------------------------------------------------------------
export async function runFolds({
  server, pg, browser, contexts, recorder, runDir,
  stub, producerToken, seed, repoRoot, assetRoot,
} = {}) {
  for (const [name, value] of Object.entries({ server, pg, browser, contexts, recorder, runDir })) {
    if (value == null) throw foldsErr(`required parameter missing: ${name}`);
  }
  if (typeof runDir !== "string" || !runDir.length) throw foldsErr("runDir must be a non-empty path");
  // stub/assetRoot: accepted per the same-config-as-m6-real contract; NO
  // Canvas action happens in this case (fake external Canvas lifecycle is
  // owned by the registration executor). repoRoot: the r2 diagnostic pin.
  void stub; void assetRoot;

  const startedAt = Date.now();
  const deadline = startedAt + SOFT_BUDGET_MS;
  const budgetLeft = () => Date.now() < deadline;

  // Per-id observation accumulator: many strong observations per id; the 9
  // LITERAL recorder.record calls below run ONCE at finalize (first verdict
  // wins in report.mjs Recorder).
  const facts = new Map(FOLDS_EVIDENCE_IDS.map((id) => [id, { ok: true, details: [] }]));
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
    for (const id of FOLDS_EVIDENCE_IDS) note(id, ok, detail);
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
  // ACTUAL per-frame samples of the cycle sets (root/nested/toolbar-pair),
  // written to folds-frame-samples.json at finalize (best-effort).
  const frameSamples = {};
  const contextFacts = { seed, viewport: VIEWPORT, motion: "normal (no-preference)", cookie: false };

  const finalize = () => {
    // Fail-closed guard BEFORE any recorder call: an id that never gathered
    // a single observation (phase did not run / unreachable fact) is a
    // recorded FAIL — never a vacuous pass, never a skip.
    for (const id of FOLDS_EVIDENCE_IDS) {
      const entry = facts.get(id);
      if (entry.details.length === 0) {
        entry.ok = false;
        entry.details.push("FAIL phase did not run — no observations recorded (fail-closed, never a skip)");
      }
    }
    const ids = {};
    let allOk = true;

    // Actionable-first detail ordering: note() prefixes every detail with
    // "OK "/"FAIL ", so FAIL details sort FIRST — the 1600-char clip must
    // never hide the actual failure (concise child geometry facts, or a
    // sibling FAIL) behind verbose passes/context.
    const orderedDetails = (id) => {
      const ds = facts.get(id).details;
      const fails = ds.filter((d) => d.startsWith("FAIL"));
      const rest = ds.filter((d) => !d.startsWith("FAIL"));
      return [...fails, ...rest].join(" | ").slice(0, 1600);
    };

    // EXACTLY 9 literal recorder.record calls — the frozen evidence ids.
    recorder.record("m7-fold-same-pixel", facts.get("m7-fold-same-pixel").ok, orderedDetails("m7-fold-same-pixel"));
    recorder.record("m7-fold-nested", facts.get("m7-fold-nested").ok, orderedDetails("m7-fold-nested"));
    recorder.record("m7-fold-all", facts.get("m7-fold-all").ok, orderedDetails("m7-fold-all"));
    recorder.record("m7-fold-motion", facts.get("m7-fold-motion").ok, orderedDetails("m7-fold-motion"));
    recorder.record("m7-fold-reversal", facts.get("m7-fold-reversal").ok, orderedDetails("m7-fold-reversal"));
    recorder.record("m7-fold-zoom-touch", facts.get("m7-fold-zoom-touch").ok, orderedDetails("m7-fold-zoom-touch"));
    recorder.record("m7-fold-keys", facts.get("m7-fold-keys").ok, orderedDetails("m7-fold-keys"));
    recorder.record("m7-fold-reduced", facts.get("m7-fold-reduced").ok, orderedDetails("m7-fold-reduced"));
    recorder.record("m7-fold-health", facts.get("m7-fold-health").ok, orderedDetails("m7-fold-health"));

    for (const id of FOLDS_EVIDENCE_IDS) {
      const entry = facts.get(id);
      ids[id] = { ok: entry.ok, details: entry.details };
      allOk = allOk && entry.ok;
    }
    const summary = {
      case: "m7-folds",
      ids,
      context: contextFacts,
      measurements,
      durationMs: Date.now() - startedAt,
    };
    // Best-effort artifact (verdicts live in the Recorder; a runDir fault
    // must never abort the case).
    try {
      fs.writeFileSync(path.join(runDir, "folds-summary.json"),
        JSON.stringify(summary, null, 2) + "\n", { mode: 0o600 });
    } catch { /* summary artifact is best-effort */ }
    // ACTUAL per-frame samples (position/camera/gen/n/hit) — best-effort
    // separate artifact for the candidate cycle sets.
    try {
      const r2n = (v) => (v === null || v === undefined ? null : Math.round(v * 100) / 100);
      const out = {};
      for (const [key, set] of Object.entries(frameSamples)) {
        out[key] = {
          events: set.events,
          samples: set.samples.map((s) => ({
            t: s.t, x: r2n(s.x), y: r2n(s.y), fx: r2n(s.fx), fy: r2n(s.fy),
            folds: s.folds, gen: s.gen, camX: s.camX, camY: s.camY, n: s.n, hit: s.hit,
          })),
        };
      }
      fs.writeFileSync(path.join(runDir, "folds-frame-samples.json"),
        JSON.stringify(out, null, 2) + "\n", { mode: 0o600 });
    } catch { /* samples artifact is best-effort */ }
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

  // Fixture facts hoisted to function scope (the dynamic-import guard must
  // never gate a phase on TDZ).
  let fixture = null;
  let allNodeIds = [];
  let rootDescendants = [];
  let nestedChildIds = [];

  try {
    // --- P's REAL fixture (dynamic import: a pending module never gates
    // startup of any other case) + contract validation (m6real discipline).
    const fixtureMod = await import("../m6/real-fixture.mjs");
    if (typeof fixtureMod.buildRealFixture !== "function") {
      throw foldsErr("e2e/m6/real-fixture.mjs must export buildRealFixture({seed})");
    }
    fixture = fixtureMod.buildRealFixture({ seed });
    for (const key of ["events", "selectedId", "conversationId", "frozenNowSeconds", "nodes", "expected"]) {
      if (fixture[key] === undefined) throw foldsErr(`fixture.${key} is missing (P contract)`);
    }
    const events = fixture.events;
    allNodeIds = [...new Set(events.map((e) => e.node))];
    const nodeIds = allNodeIds;
    for (const id of [...nodeIds, ...events.map((e) => e.id)]) {
      if (!SAFE_ID_RE.test(id)) throw foldsErr(`id outside the restricted charset: '${clip(id, 40)}'`);
    }
    if (!UUID_RE.test(fixture.conversationId)
        || fixture.selectedId !== `canvas:${fixture.conversationId}`
        || !CANONICAL_CONVERSATION_RE.test(fixture.selectedId)) {
      throw foldsErr(`fixture ids violate the P contract (canvas:<uuid> selectedId)`);
    }
    if (!SAFE_ID_RE.test(fixture.selectedId)) throw foldsErr("selectedId outside the charset");

    // Structure facts (REAL-5): the selected root carries EXACTLY 5 direct
    // children and the nested branch session:r1-s3 EXACTLY 2 children.
    const childMap = new Map();
    for (const n of fixture.nodes) {
      if (n.parent) {
        if (!childMap.has(n.parent)) childMap.set(n.parent, []);
        childMap.get(n.parent).push(n.id);
      }
    }
    const descendantsOf = (id) => {
      const out = [];
      const stack = [...(childMap.get(id) ?? [])];
      while (stack.length) {
        const cur = stack.pop();
        out.push(cur);
        stack.push(...(childMap.get(cur) ?? []));
      }
      return out;
    };
    rootDescendants = descendantsOf(fixture.selectedId);
    nestedChildIds = childMap.get(NESTED_PARENT) ?? [];
    if (rootDescendants.length !== 7) {
      throw foldsErr(`selected root must carry 7 descendants (REAL-5), got ${rootDescendants.length}`);
    }
    if (nestedChildIds.length !== 2) {
      throw foldsErr(`${NESTED_PARENT} must carry 2 nested children (REAL-5), got ${nestedChildIds.length}`);
    }
    for (const id of [...rootDescendants, ...nestedChildIds]) {
      if (!SAFE_ID_RE.test(id)) throw foldsErr(`descendant id outside the charset: '${clip(id, 40)}'`);
    }
    contextFacts.fixture = {
      events: events.length, nodeIds: nodeIds.length,
      rootDescendants: rootDescendants.length, nestedChildren: nestedChildIds.slice(),
      frozenNowSeconds: fixture.frozenNowSeconds,
    };

    // --- Bounded REAL producer ingest (m6real pattern): batches of <= 20,
    // every batch a genuine authenticated POST answered 204 + READ-ONLY PG
    // parity. A fault is a prerequisite failure: EVERY id records fail-closed
    // with the detail — never an abort, never a skip-as-pass.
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
      && producerNodeRows === 63 && nodeIds.length === 63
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
        `ingest_events=${ingestEventCount}/${uniqueEventIds.length} ingest_nodes=${producerNodeRows}/63 ` +
        `selected=(${selectedConv}/${selectedKind}/${selectedStatus}) — downstream phases not measured`);
      return finalize();
    }
  } catch (infraErr) {
    // NO abort ever escapes this module: every id records fail-closed and
    // the run RETURNS normally with the sanitized fault preserved.
    noteAll(false, `prerequisite/infrastructure fault: ${clip(infraErr?.message ?? infraErr)}`);
    return finalize();
  }

  // ---------------------------------------------------------------------------
  // Realistic metadata refresh (fold-refresh sibling) — defined ONCE for the
  // WHOLE run: the candidate's 6 ROOT clicks + the r1 + r2 diagnostics (6
  // each = 18 refreshes total), each awaited ~900ms after its ROOT click.
  // The candidate REQUIRES it (mandatory success — any failure fails
  // m7-fold-same-pixel; NEVER skipped). Diagnostics record its status and
  // fault-close if the evidence cannot ingest.
  // ---------------------------------------------------------------------------
  let refresh = null;
  let refreshLoadError = null;
  try {
    const { makeFoldRefresh } = await import("./fold-refresh.mjs");
    refresh = await makeFoldRefresh({ server, producerToken, fixture, pg });
    if (typeof refresh !== "function") {
      refresh = null;
      refreshLoadError = "fold-refresh.mjs makeFoldRefresh did not return a function";
    }
  } catch (err) {
    refreshLoadError = `fold-refresh sibling unavailable: ${clip(String(err?.message ?? err), 200)}`;
  }
  contextFacts.refresh = refreshLoadError ? { loadError: refreshLoadError } : { loaded: true };

  // --- OPTIONAL diagnostics (BEFORE the actual; env M7_FOLD_REPRO_R2=1
  // gates BOTH r1 and r2; SEPARATE measurements; never touch the 9
  // verdicts). r1 = archived folds-candidate-r1 assets; r2 = archived
  // zoom-candidate-r2 assets. Both route ONLY dist/main.js + style.css and
  // both inject the ~900ms metadata refresh after each ROOT click.
  if (process.env.M7_FOLD_REPRO_R2 === "1") {
    for (const kind of ["r1", "r2"]) {
      try {
        const repro = await runCandidateReproDiagnostic({
          kind, server, browser, contexts, runDir, repoRoot,
          refresh, refreshLoadError,
          rootId: fixture.selectedId,
          descendantIds: rootDescendants,
        });
        measurements[`${kind}Repro`] = repro;
        contextFacts[`${kind}ReproRun`] = true;
      } catch (err) {
        // The diagnostic must NEVER break the actual case.
        measurements[`${kind}Repro`] = { fault: clip(err?.message ?? err) };
        contextFacts[`${kind}ReproRun`] = true;
      }
    }
  }

  // =======================================================================
  // MAIN SURFACE: REAL fresh demo Ana picker, 1440x950, default normal
  // motion, NO cookie. Then the ROOT SAME-PIXEL discipline: 3 collapse ->
  // expand cycles clicking the EXACT SAME original triangle-centroid point
  // (computed ONCE, never reacquired).
  // =======================================================================
  let mainPage = null;
  let mainContext = null;
  try {
    mainContext = await browser.newContext({
      viewport: VIEWPORT, deviceScaleFactor: 1, reducedMotion: "no-preference",
    });
    contexts.push(mainContext);
    mainPage = await openAnaGraphPage(mainContext, server, {
      rootId: fixture.selectedId,
      pageSetup: async (p) => attachDiagnostics(p, collector),
    });

    const baseProbe = await readWsProbe(mainPage);
    measurements.rootBaselineProbe = baseProbe
      ? { created: baseProbe.created, watchGens: baseProbe.watchGens.length, refuse: baseProbe.refuse }
      : null;

    const base = await readState(mainPage, allNodeIds);
    const rootCard = base.hits.find((h) => h && h.id === fixture.selectedId);
    if (!rootCard) throw foldsErr("root card never published on the graph");
    if (!base.foldIds.has(fixture.selectedId)) throw foldsErr("root fold footprint never published");
    const rootRect = { x: rootCard.x, y: rootCard.y };
    const dOn = rootDescendants.filter((id) => base.hitIds.has(id));
    contextFacts.root = {
      rect: { x: round1(rootRect.x), y: round1(rootRect.y) },
      onScreenDescendants: dOn.length, of: rootDescendants.length,
      foldsAttr: base.region?.folds ?? null, motion: base.region?.motion ?? null,
      selection: base.selection.slice(),
    };
    note("m7-fold-same-pixel", base.region?.motion === "normal",
      `context: data-motion='${base.region?.motion ?? "?"}' (normal motion required); ` +
      `folds='${base.region?.folds ?? "?"}' at baseline; on-screen descendants ${dOn.length}/${rootDescendants.length}`);

    // The triangle-center point ONCE — every one of the 6 clicks reuses
    // THIS fixed original pointer (never reacquired).
    const point = await foldCentroidClient(mainPage, fixture.selectedId);
    if (!point.ok) throw foldsErr(`fold centroid unavailable (${point.why})`);
    measurements.rootClickPoint = {
      x: round2(point.x), y: round2(point.y), source: point.source,
      formula: "card.x + card.w + (TRI_W/2)*scale, card.y + card.h/2 (triangle bbox center; +8 CSS px at 100%)",
      note: "computed once; reused for ALL 6 clicks (never reacquired)",
    };

    if (budgetGuard("m7-fold-same-pixel")) {
      // MAC-R1 cycle set: 800ms baseline stabilize, ~1.8s spacing x6 at the
      // SAME point, >2.2s FINAL wait, EVERY rAF sampled; ~900ms metadata
      // refresh after EACH ROOT click — refresh is REQUIRED for the
      // candidate (mandatory success; fail closed, never skipped).
      const rootClicks = [];
      for (let cycle = 1; cycle <= 3; cycle += 1) {
        rootClicks.push(
          { phase: "collapse", withRefresh: true, expectedFoldsAttr: "1", expectedExpanded: "false",
            expectHiddenAfter: rootDescendants, expectVisibleAfter: [] },
          { phase: "expand", withRefresh: true, expectedFoldsAttr: "0", expectedExpanded: "true",
            expectHiddenAfter: [], expectVisibleAfter: dOn },
        );
      }
      const rootSet = await runFoldCycleSet(mainPage, {
        labelPrefix: "root", point, anchorId: fixture.selectedId,
        baseRect: rootRect, allIds: allNodeIds,
        clicks: rootClicks, refreshFn: refresh, refreshRequired: true, shotFn: shot,
        patchStrict: true, // candidate: patch-proof mismatch is RED mandatory
        exemplarIds: [fixture.selectedId, "agent:r1-a2"],
      });
      measurements.rootBaseline = rootSet.baseline;
      measurements.rootRefreshStatuses = rootSet.refreshStatuses;
      measurements.rootPatchChecks = rootSet.patchChecks;
      measurements.rootGeom = {
        perCycle: rootSet.geomPerCycle, baselineExemplarY: rootSet.baseExemplarY,
      };
      frameSamples.root = { events: rootSet.events, samples: rootSet.allSamples };
      measurements.rootYTrajectory = [round1(rootRect.y)];
      measurements.rootClickTrajectory = [];
      measurements.rootCycleFacts = [];
      for (let i = 0; i < rootSet.results.length; i += 1) {
        const r = rootSet.results[i];
        const cycle = Math.floor(i / 2) + 1;
        const phase = i % 2 === 0 ? "collapse" : "expand";
        note("m7-fold-same-pixel", r.ok, r.detail);
        if (r.facts.anchorY !== null) measurements.rootYTrajectory.push(round1(r.facts.anchorY));
        measurements.rootClickTrajectory.push({
          cycle, phase,
          point: { x: round2(point.x), y: round2(point.y) },
          cameraX: r.facts.cameraX, cameraY: r.facts.cameraY,
          hitsN: r.facts.hitsN, anchor: r.facts.anchor,
        });
        measurements.rootCycleFacts.push({
          cycle, phase, ok: r.ok,
          maxDrift: { x: round2(r.facts.maxDX), y: round2(r.facts.maxDY) },
          settled: r.facts.settled, watchDelta: r.facts.watchDelta,
          frames: r.facts.frames, missing: r.facts.missing,
        });
      }
      note("m7-fold-same-pixel", rootSet.ok, rootSet.detail);

      // Cumulative no-excess: EXACTLY one watch per fold click across all 6
      // (the ~900ms refresh must add NO watches — verified, never skipped).
      const finalProbe = await readWsProbe(mainPage);
      const totalWatches = finalProbe && baseProbe
        ? finalProbe.watchGens.length - baseProbe.watchGens.length : null;
      note("m7-fold-same-pixel", totalWatches === 6,
        `cumulative watch frames across 6 clicks=${totalWatches} (expected exactly 6 — no excess, no storm); ` +
        `refuse=${finalProbe?.refuse ?? "?"} closeCalls=${finalProbe?.closeCalls ?? "?"}`);
      measurements.rootYTrajectoryNote =
        "baseline + one y per click (collapse/expand x3); the Mac baseline drift y765->762.6->808.9->857 is the historical VIOLATION";
    } else {
      note("m7-fold-same-pixel", false, "root cycle set not run — soft budget exceeded (fail-closed)");
    }

    // ---------------------------------------------------------------------
    // RAPID STRESS (MAC-R2; same-ID WS reversal hold in M6Window): 10 REAL
    // root clicks at the SAME point ~120ms apart — ALWAYS in flight
    // (superseded gens); samples >2.2s past the last. REQUIRE anchor present
    // + <=2px original EVERY frame; eventual EXACT full pre-fast baseline
    // geometry (children, fold marker, camera); selection/folds/connected
    // unchanged; exactly 10 watches, no refusal/close/storm (10 APPLIES NOT
    // required). Separate from the 6x tests; ADDITIONAL mandatory
    // m7-fold-same-pixel gate — never removes/weakens existing checks.
    // ---------------------------------------------------------------------
    if (budgetGuard("m7-fold-same-pixel")) {
      const readConn = () => mainPage.evaluate(() =>
        document.querySelector("[data-connection]")?.getAttribute("data-connection") ?? null);
      const preFast = await readState(mainPage, allNodeIds);
      const preFastRoot = preFast.hits.find((h) => h && h.id === fixture.selectedId);
      const connPre = await readConn();
      const preFastProbe = await readWsProbe(mainPage);
      if (!preFastRoot) {
        note("m7-fold-same-pixel", false, "rapid stress: root card not published at pre-fast baseline (fail-closed)");
      } else {
        const preFastGeom = new Map(preFast.hits.filter((h) => h && h.id).map((h) => [h.id, h]));
        const preFastFold = new Map(preFast.foldHits.filter((f) => f && f.id).map((f) => [f.id, f]));
        const preFastCam = { x: preFast.region?.cameraX ?? null, y: preFast.region?.cameraY ?? null };
        const preFastSel = JSON.stringify(preFast.selection.slice().sort());
        await startFoldSampler(mainPage, fixture.selectedId, { autoDone: false });
        const clickTimes = [];
        const t0 = Date.now();
        for (let k = 0; k < 10; k += 1) {
          const waitMs = (t0 + k * 120) - Date.now(); // ~120ms spacing, in flight
          if (waitMs > 0) await sleep(waitMs);
          clickTimes.push(Date.now() - t0);
          await mainPage.mouse.click(point.x, point.y);
        }
        await sleep(FINAL_CLICK_WAIT_MS); // >2.2s after the last click
        const rapid = await stopFoldSampler(mainPage);
        const postFast = await readState(mainPage, allNodeIds);
        const connPost = await readConn();
        // (a) anchor present + <=2px original on EVERY frame (incl. late moves).
        let frames = 0, aMissing = 0, aDX = 0, aDY = 0;
        for (const s of rapid.samples) {
          frames += 1;
          if (s.x === null || s.y === null) { aMissing += 1; continue; }
          aDX = Math.max(aDX, Math.abs(s.x - preFastRoot.x));
          aDY = Math.max(aDY, Math.abs(s.y - preFastRoot.y));
        }
        // (b) eventual EXACT full original geometry (children, fold marker, camera).
        let maxDisp = 0, gMissing = 0, worst = null;
        const gFails = [];
        const checkR = (baseMap, list, kind) => {
          const postMap = new Map(list.filter((h) => h && h.id).map((h) => [h.id, h]));
          for (const [id, b] of baseMap) {
            const p = postMap.get(id);
            if (!p) { gMissing += 1; continue; }
            const d = Math.max(Math.abs(p.x - b.x), Math.abs(p.y - b.y),
              Math.abs((p.w ?? 0) - (b.w ?? 0)), Math.abs((p.h ?? 0) - (b.h ?? 0)));
            if (d > maxDisp) { worst = { id, kind, d: round2(d) }; maxDisp = d; }
            if (d > PER_FRAME_PX) gFails.push(`${kind}:${id} d=${round2(d)}`);
          }
        };
        checkR(preFastGeom, postFast.hits, "card");
        checkR(preFastFold, postFast.foldHits, "fold");
        if (gMissing > 0) gFails.push(`${gMissing} baseline card(s)/marker(s) MISSING`);
        const camSame = (postFast.region?.cameraX ?? null) === preFastCam.x
          && (postFast.region?.cameraY ?? null) === preFastCam.y;
        if (!camSame) gFails.push(`camera moved (${preFastCam.x},${preFastCam.y})->(${postFast.region?.cameraX ?? "?"},${postFast.region?.cameraY ?? "?"})`);
        // (c) selection/folds/connected unchanged. (d) exactly 10 watches, no refusal/close/storm.
        const selSame = JSON.stringify(postFast.selection.slice().sort()) === preFastSel;
        const foldsSame = (postFast.region?.folds ?? null) === (preFast.region?.folds ?? null);
        const connSame = connPost === connPre;
        const postFastProbe = await readWsProbe(mainPage);
        const watches = postFastProbe && preFastProbe
          ? postFastProbe.watchGens.length - preFastProbe.watchGens.length : null;
        const noRefuseClose = !!postFastProbe && postFastProbe.refuse === 0 && postFastProbe.closeCalls === 0;
        const ok = aMissing === 0 && aDX <= PER_FRAME_PX && aDY <= PER_FRAME_PX
          && gFails.length === 0 && frames >= SAMPLE_STABLE
          && selSame && foldsSame && connSame && watches === 10 && noRefuseClose;
        const detail = `rapid-stress 10x@~120ms: frames=${frames} anchorMissing=${aMissing} anchorDrift=(${round2(aDX)},${round2(aDY)}) ` +
          `geom maxDisp=${round2(maxDisp)} missing=${gMissing} worst=${worst ? `${worst.kind}:${worst.id}(${worst.d})` : "none"} camera=${camSame ? "same" : "MOVED"} ` +
          `sel=${selSame} folds=${foldsSame} conn=${connSame}(${connPre}->${connPost}) watches=${watches} refuse=${postFastProbe?.refuse ?? "?"} close=${postFastProbe?.closeCalls ?? "?"}` +
          (gFails.length ? ` FAILS: ${gFails.slice(0, 4).join("; ")}` : "");
        note("m7-fold-same-pixel", ok, detail);
        const rapidShot = ok ? "" : await shot(mainPage, "rapid-stress-failure");
        // timing + geometry + watches (summary artifact)
        measurements.rapid = {
          ok, clicks: 10, spacingMs: 120, clickTimesMs: clickTimes.map((t) => round2(t)),
          postLastWaitMs: FINAL_CLICK_WAIT_MS, frames, baselineRect: { x: round2(preFastRoot.x), y: round2(preFastRoot.y) },
          anchor: { missing: aMissing, driftX: round2(aDX), driftY: round2(aDY) },
          geom: { maxDisp: round2(maxDisp), missing: gMissing, worst, camSame, fails: gFails },
          selectionSame: selSame, foldsSame, connectedSame: connSame,
          watches, refuse: postFastProbe?.refuse ?? null, closeCalls: postFastProbe?.closeCalls ?? null,
          shot: rapidShot || undefined,
        };
        frameSamples.rapid = { events: [], samples: rapid.samples };
      }
    }

    // ---------------------------------------------------------------------
    // NESTED: session:r1-s3 (REAL-5) toggled >= 3 cycles (>= 6 toggles) at
    // the SAME fixed original pointer point, compared to the ORIGINAL
    // baseline EVERY cycle — exactly the root discipline (point computed
    // ONCE, never reacquired). Independence: lane x-stability, root x
    // stability, fold-set exclusivity, and restoration.
    // ---------------------------------------------------------------------
    if (budgetGuard("m7-fold-nested")) {
      const nestedBase = await readState(mainPage, allNodeIds);
      const nestedCard = nestedBase.hits.find((h) => h && h.id === NESTED_PARENT);
      const nestedRow = await rowFact(mainPage, NESTED_PARENT);
      const nOn = nestedChildIds.filter((id) => nestedBase.hitIds.has(id));
      measurements.nested = {
        controlPublished: nestedBase.foldIds.has(NESTED_PARENT),
        cardPublished: !!nestedCard, rowPublished: !!nestedRow,
        onScreenChildren: nOn, of: nestedChildIds.length,
      };
      if (!nestedCard || !nestedBase.foldIds.has(NESTED_PARENT)) {
        note("m7-fold-nested", false,
          `nested control not published at baseline (card=${!!nestedCard} fold=${nestedBase.foldIds.has(NESTED_PARENT)}) — cycles not run (fail-closed, never a skip)`);
      } else {
        const laneX = new Map(nestedBase.hits.filter((h) => h && h.id).map((h) => [h.id, h.x]));
        // SAME fixed original pointer point + ORIGINAL baseline rect for
        // ALL cycles (just like root): computed ONCE here, never reacquired.
        const nPoint = await foldCentroidClient(mainPage, NESTED_PARENT);
        const nestedRect = { x: nestedCard.x, y: nestedCard.y };
        measurements.nested.point = nPoint.ok
          ? { x: round2(nPoint.x), y: round2(nPoint.y), source: nPoint.source } : null;
        measurements.nested.pointTrajectory = [];
        let laneMaxDrift = 0;
        const nestedClicks = [];
        for (let cycle = 1; cycle <= 3; cycle += 1) {
          nestedClicks.push(
            { phase: "collapse", withRefresh: true, expectedFoldsAttr: "1", expectedExpanded: "false",
              expectHiddenAfter: nestedChildIds, expectVisibleAfter: [] },
            { phase: "expand", withRefresh: true, expectedFoldsAttr: "0", expectedExpanded: "true",
              expectHiddenAfter: [], expectVisibleAfter: nOn },
          );
        }
        // MAC-R2 cycle set: the nested cycles inject the SAME late real
        // ~900ms metadata patches as root (same refresh function,
        // patchStrict + refreshRequired — patch proof RED mandatory here
        // too). 800ms baseline, ~1.8s spacing x6 at the SAME point, >2.2s
        // final wait, EVERY rAF sampled. Independence via the onEnd hook:
        // lane x-stability + root x-stability per window (exclusivity = the
        // standard folds-attr check: only r1-s3 folded).
        const nestedSet = await runFoldCycleSet(mainPage, {
          labelPrefix: "nested", point: nPoint, anchorId: NESTED_PARENT,
          baseRect: nestedRect, allIds: allNodeIds, clicks: nestedClicks,
          shotFn: shot, exemplarIds: [fixture.selectedId, "agent:r1-a2"],
          refreshFn: refresh, refreshRequired: true, patchStrict: true,
          onEnd: async (post) => {
            const fails = [];
            let commonDrift = 0;
            for (const h of post.hits) {
              if (!h || !h.id) continue;
              const bx = laneX.get(h.id);
              if (bx !== undefined) commonDrift = Math.max(commonDrift, Math.abs(h.x - bx));
            }
            laneMaxDrift = Math.max(laneMaxDrift, commonDrift);
            const rootNow = post.hits.find((h) => h && h.id === fixture.selectedId);
            const rootDX = rootNow ? Math.abs(rootNow.x - rootRect.x) : null;
            if (commonDrift > PER_FRAME_PX) fails.push(`lane x-drift ${commonDrift.toFixed(2)}px > ${PER_FRAME_PX}px`);
            if (rootDX !== null && rootDX > PER_FRAME_PX) fails.push(`root x-drift ${rootDX.toFixed(2)}px > ${PER_FRAME_PX}px`);
            return { fails, detail: `laneDrift=${commonDrift.toFixed(2)}px rootDX=${rootDX === null ? "gone" : rootDX.toFixed(2)}px` };
          },
        });
        measurements.nested.baseline = nestedSet.baseline;
        measurements.nested.geom = {
          perCycle: nestedSet.geomPerCycle, baselineExemplarY: nestedSet.baseExemplarY,
        };
        measurements.nestedRefreshStatuses = nestedSet.refreshStatuses;
        measurements.nestedPatchChecks = nestedSet.patchChecks;
        frameSamples.nested = { events: nestedSet.events, samples: nestedSet.allSamples };
        for (let i = 0; i < nestedSet.results.length; i += 1) {
          const r = nestedSet.results[i];
          const cycle = Math.floor(i / 2) + 1;
          const phase = i % 2 === 0 ? "collapse" : "expand";
          note("m7-fold-nested", r.ok, r.detail);
          measurements.nested.pointTrajectory.push({
            cycle, phase,
            point: nPoint.ok ? { x: round2(nPoint.x), y: round2(nPoint.y) } : null,
            cameraX: r.facts.cameraX, cameraY: r.facts.cameraY,
            hitsN: r.facts.hitsN, anchor: r.facts.anchor,
          });
        }
        note("m7-fold-nested", nestedSet.ok, nestedSet.detail);
        // Restoration: fold set empty, on-screen children back, root x-
        // stable; root y drift RECORDED honestly (layout relaxation under a
        // nested anchor is layout, not a violation).
        const finalNested = await readState(mainPage, allNodeIds);
        const restored = await boundedWait(async () => {
          const hits = await readHits(mainPage);
          const hitIds = new Set(hits.filter((h) => h && h.id).map((h) => h.id));
          return nOn.every((id) => hitIds.has(id)) ? true : false;
        }, "nested children restored after final expand", { timeoutMs: 4000 });
        const rootFinal = finalNested.hits.find((h) => h && h.id === fixture.selectedId);
        const rootYDrift = rootFinal ? Math.abs(rootFinal.y - rootRect.y) : null;
        note("m7-fold-nested", nestedSet.results.length >= 6 && restored.ok
          && finalNested.region?.folds === "0" && laneMaxDrift <= PER_FRAME_PX,
          `clicksRun=${nestedSet.results.length} (>=6 required); restored=${restored.ok} folds='${finalNested.region?.folds ?? "?"}'; ` +
          `max lane x-drift=${laneMaxDrift.toFixed(2)}px; root y-drift=${rootYDrift === null ? "gone" : rootYDrift.toFixed(2)}px (recorded)`);
        measurements.nested.clicksRun = nestedSet.results.length;
        measurements.nested.maxLaneDriftPx = round2(laneMaxDrift);
        measurements.nested.rootYDriftPx = rootYDrift === null ? null : round2(rootYDrift);
      }
    }

    // ---------------------------------------------------------------------
    // TOOLBAR: Collapse all -> expand one -> reclose -> expand all (the
    // original #toggle-branches parity, [data-action="toggle-branches"]).
    // ---------------------------------------------------------------------
    if (budgetGuard("m7-fold-all")) {
      const toolbarButton = mainPage.locator('button[data-action="toggle-branches"]');
      const labelOf = async () => (await toolbarButton.textContent().catch(() => "")).trim();
      const preToolbar = await readState(mainPage, allNodeIds);
      const preRoot = preToolbar.hits.find((h) => h && h.id === fixture.selectedId);
      const preRect = preRoot ? { x: preRoot.x, y: preRoot.y } : rootRect;
      let label0 = await labelOf();
      note("m7-fold-all", label0 === "Collapse all",
        `toolbar label at baseline='${label0}' (expected 'Collapse all')`);

      // 1. Collapse all (NO anchor: root may legitimately move — state and
      //    watch are the assertions, not per-frame pixels).
      const collapseAll = await measureToolbarAction(mainPage, {
        label: "toolbar-collapse-all",
        action: async () => { await toolbarButton.click(); },
        anchorId: fixture.selectedId,
        expectedFoldsMin: 1,
        expectHiddenAfter: rootDescendants,
        allIds: allNodeIds,
      });
      note("m7-fold-all", collapseAll.ok, collapseAll.detail + ` shot=${await shot(mainPage, "toolbar-collapse-all")}`);
      label0 = await labelOf();
      note("m7-fold-all", label0 === "Expand all",
        `toolbar label after collapse-all='${label0}' (expected 'Expand all')`);

      // 2+3. Expand one (the root) + reclose — the SAME single fixed
      //    midPoint/midRoot, MAC-R1 discipline: 800ms baseline stabilize,
      //    ~1.8s spacing, >2.2s FINAL wait after the reclose, EVERY rAF
      //    sampled. The GRANDCHILDREN (nestedChildIds) are STILL FOLDED by
      //    collapse-all: assert they stay ABSENT on expand-one; they
      //    restore only on the final expand-all (step 4). The folds attr
      //    after expand-one/reclose must return to the collapse-all count
      //    (decrease-by-one then reclose).
      const midState = await readState(mainPage, allNodeIds);
      const midRoot = midState.hits.find((h) => h && h.id === fixture.selectedId);
      const midPoint = await foldCentroidClient(mainPage, fixture.selectedId);
      const midRect = midRoot ? { x: midRoot.x, y: midRoot.y } : preRect;
      const foldsF = Number.parseInt(collapseAll.foldsAfter ?? "", 10);
      const pairClicks = [
        { phase: "expand", withRefresh: false,
          expectedFoldsAttr: Number.isFinite(foldsF) ? String(foldsF - 1) : null,
          expectedExpanded: "true",
          expectHiddenAfter: nestedChildIds,
          expectVisibleAfter: dOn.filter((id) => !nestedChildIds.includes(id)) },
        { phase: "collapse", withRefresh: false,
          expectedFoldsAttr: Number.isFinite(foldsF) ? String(foldsF) : null,
          expectedExpanded: "false",
          expectHiddenAfter: dOn,
          expectVisibleAfter: [] },
      ];
      const pairSet = midPoint.ok
        ? await runFoldCycleSet(mainPage, {
            labelPrefix: "toolbar-pair", point: midPoint, anchorId: fixture.selectedId,
            baseRect: midRect, allIds: allNodeIds, clicks: pairClicks, shotFn: shot,
            geomPhase: "collapse", // pair original is COLLAPSED: geometry restores on the reclose
          })
        : { ok: false, detail: "midPoint unavailable — pair not run (fail-closed)",
            results: [], refreshStatuses: [], baseline: null, allSamples: [], events: [] };
      frameSamples.toolbarPair = { events: pairSet.events, samples: pairSet.allSamples };
      for (const r of pairSet.results) {
        const stepName = r.label === "toolbar-pair-c1-expand" ? "expand-one" : "reclose";
        note("m7-fold-all", r.ok, `${stepName}: ${r.detail}`);
      }
      if (pairSet.results.length === 0) {
        note("m7-fold-all", false, pairSet.detail);
      } else {
        note("m7-fold-all", pairSet.ok, `${pairSet.detail} shot=${await shot(mainPage, "toolbar-pair")}`);
      }
      measurements.toolbarPair = {
        ok: pairSet.ok, baseline: pairSet.baseline,
        point: midPoint.ok ? { x: round2(midPoint.x), y: round2(midPoint.y) } : null,
        foldsAfterCollapseAll: collapseAll.foldsAfter ?? null,
      };

      // 4. Toolbar expand all -> everything restored.
      const expandAll = await measureToolbarAction(mainPage, {
        label: "toolbar-expand-all",
        action: async () => { await toolbarButton.click(); },
        anchorId: fixture.selectedId,
        expectedFoldsMin: null,
        expectHiddenAfter: [],
        allIds: allNodeIds,
        expectFoldsAfter: "0",
        expectVisibleAfter: [...rootDescendants.filter((id) => preToolbar.hitIds.has(id)), ...nestedChildIds.filter((id) => preToolbar.hitIds.has(id))],
      });
      note("m7-fold-all", expandAll.ok, expandAll.detail + ` shot=${await shot(mainPage, "toolbar-final")}`);
      label0 = await labelOf();
      const postFinal = await readState(mainPage, allNodeIds);
      const rootFinal = postFinal.hits.find((h) => h && h.id === fixture.selectedId);
      const rootDX = rootFinal ? Math.abs(rootFinal.x - preRect.x) : null;
      note("m7-fold-all", label0 === "Collapse all" && (rootDX === null || rootDX <= PER_FRAME_PX),
        `label after expand-all='${label0}' (expected 'Collapse all'); root x-drift=${rootDX === null ? "gone" : rootDX.toFixed(2)}px; ` +
        `root y-drift=${rootFinal ? round2(Math.abs(rootFinal.y - preRect.y)) : "gone"}px (recorded)`);
      // Toolbar all-final: RELATIVE geometry — the toolbar may intentionally
      // move the camera, so offsets vs the ROOT card must be preserved
      // <=2px even when absolute screen positions shift; the explicit
      // individual folds stay ABSOLUTE <=2px (cycle sets).
      const preGeom = new Map(preToolbar.hits.filter((h) => h && h.id).map((h) => [h.id, h]));
      let maxRelDrift = 0, relMissing = 0, relWorst = null;
      if (preRoot && rootFinal) {
        for (const h of postFinal.hits) {
          if (!h || !h.id) continue;
          const b = preGeom.get(h.id);
          if (!b) continue;
          const d = Math.max(Math.abs((h.x - rootFinal.x) - (b.x - preRoot.x)),
            Math.abs((h.y - rootFinal.y) - (b.y - preRoot.y)));
          if (d > maxRelDrift) { maxRelDrift = d; relWorst = h.id; }
        }
        for (const id of preGeom.keys()) {
          if (!postFinal.hitIds.has(id)) relMissing += 1;
        }
      }
      const relRequired = !!preRoot && !!rootFinal; // BOTH anchors required — no vacuous pass
      note("m7-fold-all", relRequired && maxRelDrift <= PER_FRAME_PX && relMissing === 0,
        `toolbar all-final RELATIVE geometry (camera-independent): maxRelDrift=${round2(maxRelDrift)}px (<=${PER_FRAME_PX} required) missing=${relMissing}${relWorst ? ` worst=${relWorst}` : ""}${relRequired ? "" : ` FAIL: preRoot=${!!preRoot} rootFinal=${!!rootFinal} — both required`}`);
      measurements.toolbar = { expandAllOk: expandAll.ok, maxRelDriftPx: round2(maxRelDrift), relMissing };
    }
  } catch (mainErr) {
    // Main-surface/infrastructure fault: every remaining id records
    // fail-closed (never a skip), the run continues to the siblings/health.
    noteAll(false, `main-surface/infrastructure fault: ${clip(mainErr?.message ?? mainErr)}`);
  }

  // =======================================================================
  // SIBLINGS (parallel workers; DYNAMIC import + fail-closed — a pending
  // sibling records its ids red instead of killing module load).
  // =======================================================================
  // --- fold-paint: measureFoldMotion on a FRESH normal-motion page.
  const motionPages = [];
  let motionResult = null;
  let motionLoadErr = null;
  try {
    const mod = await import("./fold-paint.mjs");
    if (typeof mod.measureFoldMotion !== "function") {
      throw foldsErr("e2e/m7/fold-paint.mjs does not export measureFoldMotion({page, runDir, rootId})");
    }
    if (!mainContext) throw foldsErr("main context unavailable (fresh motion page could not be created)");
    const freshPage = await openAnaGraphPage(mainContext, server, {
      rootId: fixture.selectedId,
      pageSetup: async (p) => attachDiagnostics(p, collector),
    });
    motionPages.push(freshPage);
    motionResult = await withTimeout(
      mod.measureFoldMotion({ page: freshPage, runDir, rootId: fixture.selectedId }),
      50000, "measureFoldMotion");
  } catch (err) {
    motionLoadErr = clip(err?.message ?? err);
  }
  const motionOk = !!motionResult
    && typeof motionResult.motion?.ok === "boolean"
    && typeof motionResult.reversal?.ok === "boolean";
  note("m7-fold-motion", motionOk ? motionResult.motion.ok : false,
    motionOk ? clip(motionResult.motion.detail ?? "")
      : `FAIL sibling did not complete (import/call/shape fault): ${motionLoadErr ?? "malformed result"}`);
  note("m7-fold-reversal", motionOk ? motionResult.reversal.ok : false,
    motionOk ? clip(motionResult.reversal.detail ?? "")
      : `FAIL sibling did not complete (import/call/shape fault): ${motionLoadErr ?? "malformed result"}`);
  for (const p of motionPages) await p.close().catch(() => { /* already gone */ });

  // --- fold-inputs: exerciseFoldInputs (zoom-touch / keys / reduced).
  let inputsResult = null;
  let inputsLoadErr = null;
  try {
    const mod = await import("./fold-inputs.mjs");
    if (typeof mod.exerciseFoldInputs !== "function") {
      throw foldsErr("e2e/m7/fold-inputs.mjs does not export exerciseFoldInputs({browser, server, contexts, runDir, rootId})");
    }
    inputsResult = await withTimeout(
      mod.exerciseFoldInputs({ browser, server, contexts, runDir, rootId: fixture.selectedId }),
      70000, "exerciseFoldInputs");
  } catch (err) {
    inputsLoadErr = clip(err?.message ?? err);
  }
  const inputsOk = !!inputsResult
    && typeof inputsResult.zoomTouch?.ok === "boolean"
    && typeof inputsResult.keys?.ok === "boolean"
    && typeof inputsResult.reduced?.ok === "boolean";
  note("m7-fold-zoom-touch", inputsOk ? inputsResult.zoomTouch.ok : false,
    inputsOk ? clip(inputsResult.zoomTouch.detail ?? "")
      : `FAIL sibling did not complete (import/call/shape fault): ${inputsLoadErr ?? "malformed result"}`);
  note("m7-fold-keys", inputsOk ? inputsResult.keys.ok : false,
    inputsOk ? clip(inputsResult.keys.detail ?? "")
      : `FAIL sibling did not complete (import/call/shape fault): ${inputsLoadErr ?? "malformed result"}`);
  note("m7-fold-reduced", inputsOk ? inputsResult.reduced.ok : false,
    inputsOk ? clip(inputsResult.reduced.detail ?? "")
      : `FAIL sibling did not complete (import/call/shape fault): ${inputsLoadErr ?? "malformed result"}`);

  // =======================================================================
  // HEALTH: WS + page errors + no auth/token leaks (this module's pages;
  // sibling-internal contexts are recorded as an honest limitation).
  // =======================================================================
  try {
    budgetGuard("m7-fold-health");
    const connFinal = mainPage
      ? await mainPage.evaluate(() =>
          document.querySelector("[data-connection]")?.getAttribute("data-connection") ?? null)
          .catch(() => null)
      : null;
    let readyOk = false;
    try {
      const res = await fetch(`${server.origin}/dark-forest/ready`, { signal: AbortSignal.timeout(8000) });
      readyOk = res.ok;
    } catch { readyOk = false; }
    const probeFinal = mainPage ? await readWsProbe(mainPage) : null;
    const bodyTexts = [];
    for (const p of [mainPage, ...motionPages]) {
      if (!p) continue;
      try { bodyTexts.push(await p.evaluate(() => document.body?.innerText ?? "")); } catch { /* page gone */ }
    }
    const tokenLeak = bodyTexts.some((t) => t.includes(producerToken))
      || collector.pageErrors.some((t) => t.includes(producerToken))
      || collector.consoleErrors.some((t) => t.includes(producerToken));
    const bindingLeak = probeFinal ? probeFinal.bindingHits > 0 : false;
    const regionFinal = mainPage ? await readRegion(mainPage) : null;
    const motionNormal = regionFinal?.motion === "normal";
    const healthOk = collector.pageErrors.length === 0
      && collector.consoleErrors.length === 0
      && connFinal === "connected"
      && readyOk
      && !!probeFinal && probeFinal.refuse === 0 && probeFinal.closeCalls === 0 && probeFinal.created >= 1
      && !tokenLeak && !bindingLeak && motionNormal;
    note("m7-fold-health", healthOk,
      `pageErrors=${collector.pageErrors.length} consoleErrors=${collector.consoleErrors.length} conn='${connFinal}' ready=${readyOk} ` +
      `ws(created=${probeFinal?.created ?? "?"} refuse=${probeFinal?.refuse ?? "?"} close=${probeFinal?.closeCalls ?? "?"} bindingHits=${probeFinal?.bindingHits ?? "?"}) ` +
      `tokenLeak=${tokenLeak} bindingLeak=${bindingLeak} motionNormal=${motionNormal}; ` +
      `sibling-internal pages (fold-inputs contexts) not observed by this module`);
    if (collector.pageErrors.length > 0) {
      note("m7-fold-health", false, `pageErrors: ${collector.pageErrors.slice(0, 3).join(" | ")}`);
    }
    if (collector.consoleErrors.length > 0) {
      note("m7-fold-health", false, `consoleErrors: ${collector.consoleErrors.slice(0, 3).join(" | ")}`);
    }
    if (!healthOk && mainPage) {
      const failureShot = await shot(mainPage, "health-failure");
      note("m7-fold-health", false, `failure shot=${failureShot}`);
    }
  } catch (healthErr) {
    note("m7-fold-health", false, `health phase fault: ${clip(healthErr?.message ?? healthErr)}`);
  }

  return finalize();
}


