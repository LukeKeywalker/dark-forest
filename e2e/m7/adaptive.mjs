// DarkForest M7 adaptive-zoom e2e case ([M7-ADAPTIVE-ZOOM-20261226] —
// adaptive details SUPERSEDE the "no morph" stance for THIS work item: there
// is NO "no morph" directive here. What stays measured as STABILITY facts:
// the fixed 300x105 hit rects and the baked text lines never morph with
// zoom, and real activity stays rich unchanged at >=100%. Independent pixel
// forensics: followup later.
// Owner: THIS FILE ONLY (coordinator M7 assignment; sibling executor owns
// runner registration in e2e/harness/main.mjs / CASES_ALL / CASE_MODULE /
// coverage ids / e2e/run attestation — NOT here; the usability sibling that
// ingests the canonical M6 REAL fixture runs BEFORE this module in the SAME
// m7-impeccable case — registration-owned ordering).
//
// CASE: `m7-impeccable`, the canonical m6-real ANALOG (main.mjs): REAL Scala
// server + REAL isolated PgStore + REAL WebSocket + REAL optimized browser
// bundle; run-owned fake external Canvas stub ONLY (fake Canvas; NO real
// Canvas actions, NO manage actions beyond the case overlay); the fixture's
// exact frozen clock as the server clock. This module NEVER touches env,
// argv, files outside runDir, or services; producerToken/stub/seed/repoRoot/
// assetRoot are accepted for signature parity and deliberately UNUSED here
// (ingest belongs to the usability sibling; no HTTP body is built here).
//
// PRECONDITION (registration-owned ordering): the usability sibling has
// ingested the canonical M6 REAL fixture (e2e/m6/real-fixture.mjs
// buildRealFixture — 63 shared nodes; #filter-summary reaches 70) BEFORE
// runAdaptive is dispatched. This module WAITS (bounded) for that fact
// (#filter-summary "70 runs" OR the fixture selectedId row mounted). When
// absent: fixture-dependent observations record RED (fail-closed, explicit
// "fixture not ingested" detail) and the stock-only facts still run —
// NEVER an abort, NEVER a skip, NEVER a silent degrade.
//
// RECORDER: EXACTLY the 6 literal ids below — no other ids, no skips.
// Multiple strong observations accumulate per id; each id is recorded ONCE
// at the end via a LITERAL recorder.record call (e2e/run attests the
// literal call sites — no variable-id loop), ok = ALL observations true.
//
// RED BASELINE (honest, no weakening — the selection-claims discipline):
// the M7 slider IS wired (F3: native input[data-action=zoom-slider], RAW
// min 0 / max 1000 / step 1, piecewise percent map [0,150,850,1000] ->
// [5,20,130,800] per m7-drafts/M7Zoom.scala; accessible "Zoom" name;
// one-decimal aria-valuetext; keyboard/Home/End; zoomToScale direct centred
// snap). The adaptive detail bands ride the renderer's ADDITIVE per-hit
// `detail` field on graph-mode __dfHits (m7-drafts/renderer.md §3.2.8 — both
// name families + full geometry); until that publication lands, every band
// guard records RED explicitly. This driver NEVER early-aborts on a missing
// control or invalid UI: every probe is measured, screenshots are saved,
// slider-absent phases seek via the EXISTING zoom controls/wheel (adaptive
// ctrl-wheel, real-wheel.mjs discipline) and record RED for the slider/band
// contract — the case keeps running and every id still records a strong
// fail-closed verdict. Absence is never pretended to be success.
//
// SANDBOX: no secrets/tokens/cookies ever recorded (sanitized details only:
// ids, scales, percents, counts, geometry, stage names); screenshots under
// runDir/screenshots; bounded waits everywhere; NO execution of this file
// happens in the authoring slot — the first live run belongs to the
// coordinator's M7-Impeccable slot.

import fs from "node:fs";
import path from "node:path";
import {
  makeContext, waitUntil, loginCookie,
} from "../harness/browser.mjs";
import {
  openM2App, domRowIds, cameraProbes, settleCamera, canvasCenter,
  wheelAt, visibleHitCenters, dragPanRows,
} from "../harness/m2.mjs";
import {
  CAMERA_MIN_SCALE, CAMERA_MAX_SCALE, STAGES,
  CARD_WORLD_WIDTH, CARD_WORLD_HEIGHT, CARD_VARIANT, ANCHOR_BUDGET_PX,
  cameraWorldAt, cameraScreenOf, foldStage,
  rawToPercent, percentToRaw, formatPercentOneDecimal,
  expectedAdaptiveDetail, detailFromHit,
  decodeShot, shotDiffPct, parseHits, cardGeometryReport,
  enableTouch, touchPinch, sliderXForPct, sliderXForRaw, sliderPctForX, pctPerPxAt,
} from "./adaptive-pixels.mjs";

// ---------------------------------------------------------------------------
// Frozen contract: EXACTLY these 6 evidence ids (no others, no skips).
// ---------------------------------------------------------------------------
export const M7_ADAPTIVE_ZOOM_EVIDENCE_IDS = Object.freeze([
  "m7-zoom-drag",
  "m7-zoom-sync",
  "m7-zoom-pixels",
  "m7-zoom-reverse",
  "m7-zoom-bounds",
  "m7-zoom-mobile",
]);

// The adaptive-zoom level sweep (assignment: 25/30/35/50/65/70/85/100/115%,
// BOTH directions — a descending pass then an ascending pass; baseline fix:
// 30 added, driven by the SAME adaptive ctrl-wheel seek as the baseline).
const ZOOM_LEVELS = Object.freeze([25, 30, 35, 50, 65, 70, 85, 100, 115]);
// Keyboard precision probes inside the precise 20..130 window.
const PRECISE_PROBES = Object.freeze([20, 50, 85, 100, 115, 130]);
// Adaptive detail RAMPS (m7-drafts/AdaptiveDetail.scala / renderer.md §2):
// each band is an INDEPENDENT unitless 0..1 smoothstep reveal keyed ONLY on
// the projected CSS card width w — [a,b] are the smoothstep ramp edges, not
// width values. Guards compare the PUBLISHED per-hit `detail` fields against
// the exact mirror (expectedAdaptiveDetail); when the renderer publishes no
// `detail`, every band records RED explicitly (never fabricated).
const DETAIL_RAMPS = Object.freeze({
  title: [161, 182],
  meta: [225, 249],      // "metadata" band (assignment name)
  status: [95, 105],
  activity: [249, 300],
  stateMark: [74, 95],   // xmark slide band (centre -> tile/2)
});
const DETAIL_TOL = 0.02;    // ramp alpha tolerance (GLSL float vs JS double)
const DETAIL_GEOM_TOL_PX = 0.75; // published geometry tolerance (CSS px)
const METER_MIN_PX = 6;     // mW = max(6, 14z): meter column >= 6 CSS px
// Known status vocabulary (M6GraphScene.outcomeLabel + statusLabelOf —
// detailed outcome first; settled->Finished / failed->Failed; growing and
// unknown stay "Not reported" — never claimed either way).
const STATUS_VOCAB = Object.freeze([
  "Finished", "Failed", "Waiting for approval", "In progress",
  "Paused", "Idle", "Not reported",
]);
// Stock label facts (M6 REAL disposition 1 — exact, re-asserted here when
// the rows are mounted; absence of a mount is a fact, never a failure).
const STOCK_LABELS = Object.freeze({
  "n-oak-a": "Failed",
  "n-oak-b": "Not reported",
  "n-oak-old": "Finished",
});

const SLIDER_SELECTOR = 'input[data-action="zoom-slider"]';
const FIXED_FIXTURE_SUMMARY = 70; // 63 shared fixture nodes + 7 stock rows

const m7zErr = (msg) => new Error(`adaptive-zoom: ${msg}`);
const clip = (s, n = 220) => String(s ?? "").slice(0, n);

// Restricted id charset before ANY interpolation (harness convention).
function safeId(value) {
  const s = String(value ?? "");
  if (!/^[A-Za-z0-9:._-]{1,128}$/.test(s)) throw m7zErr(`unsafe id rejected: ${clip(s, 40)}`);
  return s;
}

async function boundedWait(fn, description, { timeoutMs = 15000, pollMs = 150 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (err) {
    return { ok: false, error: clip(err?.message ?? err) };
  }
}

// Normalize the REAL published camera probe (m2.mjs cameraProbes: the
// region dataset carries cameraScale/cameraX/cameraY + stage/worldTop;
// `scale` is an alias of cameraScale) into ONE shape with NaN guards —
// every downstream camera fact reads scale/offsetX/offsetY/stage/worldTop
// from here, never raw probe keys (baseline defect: offsetX/Y under
// cameraX/Y produced NaN identity checks).
function normalizeCam(p) {
  if (!p || typeof p !== "object") return null;
  const fin = (x) => (Number.isFinite(Number(x)) ? Number(x) : null);
  const scale = fin(p.cameraScale) ?? fin(p.scale);
  return {
    m2: p.m2 ?? "", generation: p.generation ?? null, phase: p.phase ?? null,
    stage: p.stage ?? null, retainedBytes: p.retainedBytes ?? null,
    worldTop: fin(p.worldTop),
    scale, offsetX: fin(p.cameraX), offsetY: fin(p.cameraY),
    anchor: p.anchor ?? null, motion: p.motion ?? null, folds: p.folds ?? null,
    pct: scale === null ? null : Math.round(scale * 100),
  };
}

async function settle(page, { timeoutMs = 6000 } = {}) {
  try {
    const cam = normalizeCam(await settleCamera(page, { timeoutMs, pollMs: 100 }));
    // A missing region probe is a bounded fault, never a null cam downstream.
    if (!cam) return { ok: false, error: "camera probe missing (region absent)" };
    return { ok: true, cam };
  } catch (err) {
    return { ok: false, error: clip(err?.message ?? err) };
  }
}

// ---------------------------------------------------------------------------
// Sibling caption-gap oracle (./zoom-oracle.mjs verifyCaptionGap, provided
// by the sibling executor): DYNAMICALLY imported ONCE and cached — a pending
// sibling module never gates this case (the usability real-fixture
// convention). A missing/failed oracle is a RED fact, never an abort and
// never a pretended success. Exactly TWO verifyCaptionGap call sites exist
// (the 100% baseline and the 65% baseline-wheel shot) — no duplicates.
// ---------------------------------------------------------------------------
let captionGapMod = null;
async function loadCaptionGapMod() {
  if (captionGapMod === null) captionGapMod = await import("./zoom-oracle.mjs");
  return captionGapMod;
}

// ---------------------------------------------------------------------------
// Observation accumulator: many strong observations per id, ONE literal
// recorder.record per id at the end (selection-claims discipline).
// ---------------------------------------------------------------------------
function makeLedger() {
  const ledger = new Map();
  const ensure = (id) => {
    if (!ledger.has(id)) ledger.set(id, { ok: true, details: [] });
    return ledger.get(id);
  };
  const entryFor = (id) => ledger.get(id) ?? {
    ok: false, details: ["phase did not run (prerequisite failure or early fault)"],
  };
  return {
    note(id, ok, detail) {
      const entry = ensure(id);
      entry.ok = entry.ok && !!ok;
      entry.details.push(`${ok ? "OK" : "FAIL"} ${detail}`);
    },
    detailFor(id) {
      return entryFor(id).details.join(" | ").slice(0, 1600);
    },
    finalize(recorder, runDir) {
      // EXACT LITERAL recorder.record calls for all six ids (e2e/run
      // attests the literal call sites — no variable-id loop here).
      recorder.record("m7-zoom-drag", entryFor("m7-zoom-drag").ok,
        this.detailFor("m7-zoom-drag"));
      recorder.record("m7-zoom-sync", entryFor("m7-zoom-sync").ok,
        this.detailFor("m7-zoom-sync"));
      recorder.record("m7-zoom-pixels", entryFor("m7-zoom-pixels").ok,
        this.detailFor("m7-zoom-pixels"));
      recorder.record("m7-zoom-reverse", entryFor("m7-zoom-reverse").ok,
        this.detailFor("m7-zoom-reverse"));
      recorder.record("m7-zoom-bounds", entryFor("m7-zoom-bounds").ok,
        this.detailFor("m7-zoom-bounds"));
      recorder.record("m7-zoom-mobile", entryFor("m7-zoom-mobile").ok,
        this.detailFor("m7-zoom-mobile"));
      const summary = {
        case: "m7-impeccable",
        module: "adaptive",
        ids: Object.fromEntries(M7_ADAPTIVE_ZOOM_EVIDENCE_IDS.map((id) => {
          const e = entryFor(id);
          return [id, { ok: e.ok, details: e.details }];
        })),
      };
      const summaryPath = path.join(runDir, "adaptive-summary.json");
      fs.writeFileSync(summaryPath, JSON.stringify(summary, null, 2));
      summary.summaryPath = summaryPath;
      return summary;
    },
  };
}

// ---------------------------------------------------------------------------
// Screenshots (bounded names, runDir only, sanitized — no page secrets).
// ---------------------------------------------------------------------------
function makeShots(runDir) {
  const dir = path.join(runDir, "screenshots");
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  let n = 0;
  return async function shot(page, label) {
    n += 1;
    const name = `m7z-${String(n).padStart(2, "0")}-${safeId(label)}.png`;
    try {
      const buf = await page.screenshot({ fullPage: false });
      fs.writeFileSync(path.join(dir, name), buf);
      return name;
    } catch (err) {
      return `screenshot ${name} unavailable: ${clip(err?.message ?? err, 80)}`;
    }
  };
}

// ---------------------------------------------------------------------------
// DOM probes (read-only; no script state writes, no forced state).
// ---------------------------------------------------------------------------

// The M7 slider contract probe: native input[data-action=zoom-slider] with
// RAW min 0 / max 1000 / step 1 (M7Zoom.scala piecewise percent map
// [0,150,850,1000] -> [5,20,130,800]), an accessible name containing
// "Zoom", a one-decimal percent aria-valuetext, the --m7-fill owner var and
// the visual thumb width (18px fine / 28px coarse — style.css) for the
// real-track geometry.
async function sliderProbe(page) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return { present: false };
    const r = el.getBoundingClientRect();
    const style = getComputedStyle(el);
    const label = document.querySelector(`label[for="${el.id}"]`);
    const namedFrom = el.getAttribute("aria-label")
      ?? (label ? label.textContent : "")
      ?? "";
    const coarse = window.matchMedia("(pointer: coarse)").matches;
    return {
      present: true,
      tag: el.tagName,
      type: el.getAttribute("type"),
      dataAction: el.getAttribute("data-action"),
      min: Number(el.min),
      max: Number(el.max),
      step: Number(el.step),
      value: Number(el.value),
      ariaLabel: String(namedFrom).trim(),
      ariaValueText: el.getAttribute("aria-valuetext"),
      fillVar: el.style.getPropertyValue("--m7-fill").trim(),
      coarsePointer: coarse,
      thumbPx: coarse ? 28 : 18,
      visible: r.width > 0 && r.height > 0
        && !el.hasAttribute("hidden")
        && style.display !== "none" && style.visibility !== "hidden",
      rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height), left: r.left, width: r.width },
    };
  }, SLIDER_SELECTOR);
}

async function sliderFocused(page) {
  return page.evaluate((sel) => document.activeElement === document.querySelector(sel), SLIDER_SELECTOR);
}

async function sliderGeo(page) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    const r = el.getBoundingClientRect();
    const coarse = window.matchMedia("(pointer: coarse)").matches;
    return {
      left: r.left, width: r.width,
      min: Number(el.min), max: Number(el.max), step: Number(el.step),
      value: Number(el.value),
      thumbPx: coarse ? 28 : 18,
    };
  }, SLIDER_SELECTOR);
}

// The #zoom-level readout as a percent number (ForestApp m6ZoomLevel:
// `${Math.max(1, Math.round(scale*100))}%`).
async function readoutPct(page) {
  return page.evaluate(() => {
    const out = document.querySelector("#zoom-level");
    if (!out) return null;
    const m = /^(\d+)%$/.exec((out.textContent ?? "").trim());
    return m !== null ? Number(m[1]) : null;
  });
}

// Camera facts from the REAL published probes ([data-region=progressive]),
// normalized through normalizeCam (same shape as settle().cam).
async function cameraRead(page) {
  return normalizeCam(await cameraProbes(page));
}

// Fail-closed connection facts (real-wheel.mjs requireConnected DOM
// semantics: attr connected + text Live + no refusal remnants).
async function connectionFacts(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-connection]");
    return el ? {
      attr: el.getAttribute("data-connection"),
      text: (el.textContent ?? "").trim(),
    } : null;
  });
}

function connectionHealthy(facts) {
  const dom = facts;
  return !!dom && dom.attr === "connected" && dom.text === "Live"
    && !/refused|badRequest/i.test(dom.text);
}

// Selected row ids (real DOM state — never a model read).
async function selectionIds(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")]
      .filter((el) => el.getAttribute("data-selected") === "true")
      .map((el) => el.getAttribute("data-m2-id")));
}

// Mounted band-list rows: heading / status / aggregate facts.
async function rowStatuses(page) {
  return page.evaluate(() => {
    const out = [];
    for (const el of document.querySelectorAll("[data-m2-id]")) {
      out.push({
        id: el.getAttribute("data-m2-id"),
        selected: el.getAttribute("data-selected") === "true",
        heading: (el.querySelector(".card-heading")?.textContent ?? "").trim(),
        status: (el.querySelector(".m6-list-status")?.textContent ?? "").trim(),
        aggregateRuns: el.querySelector(".aggregate-info")?.getAttribute("data-aggregate-runs") ?? "",
        aggregateText: (el.querySelector(".aggregate-info")?.textContent ?? "").trim(),
        ariaLabel: el.getAttribute("aria-label") ?? "",
      });
    }
    return out;
  });
}

// Inspector context (selection context "where available"): the run heading
// + status line of the current selection.
async function inspectorContext(page) {
  return page.evaluate(() => {
    const heading = document.querySelector(".m6-run-heading");
    const statusLine = document.querySelector(".m6-status-line");
    return {
      heading: heading ? (heading.textContent ?? "").trim() : null,
      statusLine: statusLine ? (statusLine.textContent ?? "").trim() : null,
    };
  });
}

// Canvas box in page coordinates (pinch/anchor gestures need the REAL canvas
// rect — ForestCameraInput uses the drawing surface, never the mount box).
async function canvasBox(page) {
  return page.evaluate(() => {
    const el = document.querySelector("canvas.progressive-canvas")
      || document.querySelector("[data-region='progressive'] canvas");
    if (!el) return null;
    const r = el.getBoundingClientRect();
    return { x: r.x, y: r.y, width: r.width, height: r.height, left: r.left, top: r.top };
  });
}

// The published adaptive-detail surface per m7-drafts/renderer.md §3.2.8:
// the ADDITIVE `detail` field on graph-mode __dfHits entries (BOTH name
// families — assignment names titleA/metaA/statusA/activityA/mark/meterWidth
// AND probe aliases title/meta/status/metadata/stateMark/meterPx — plus the
// full honest geometry w,h,z,head,...,symbol). NO new window global exists:
// the old __dfCardDetail/__dfAdaptiveDetail namespace fallbacks stay null BY
// DESIGN. Returns {source, entries:[aligned detail views]} or null when
// NOTHING is published (bands record RED — never fabricated).
async function publishedDetailProbe(page) {
  const hits = parseHits(await page.evaluate(() => window.__dfHits));
  const entries = hits.map((h) => detailFromHit(h)).filter((d) => d !== null);
  if (entries.length === 0) return null;
  return { source: "hits-detail", entries };
}

// #filter-summary run count (m6real summaryCount discipline).
async function summaryCount(page) {
  return page.evaluate(() => {
    const text = document.querySelector("#filter-summary")?.textContent ?? "";
    const m = /^(\d+) runs/.exec(text.trim());
    return m !== null ? Number(m[1]) : null;
  });
}

// Adaptive ctrl-wheel seek to an EXACT percent (real-wheel.mjs discipline:
// deltaY = -ln(target/current)/0.01, clamped per event, settled each step).
// Bounded; returns the achieved percent AND the sequence of camera scales the
// REAL wheel events produced (one scale per event — the published-stage
// simulation folds exactly this sequence; ForestCameraInput publishes ONE
// stage evaluation per event under reduced motion).
async function seekPctWheel(page, targetPct, { budgetSteps = 20, timeoutMs = 6000 } = {}) {
  let cam = await settle(page, { timeoutMs });
  let steps = 0;
  const scales = [];
  while (cam.ok && Math.round((cam.cam.scale ?? 1) * 100) !== targetPct && steps < budgetSteps) {
    const current = cam.cam.scale ?? 1;
    const dy = Math.round(-Math.log((targetPct / 100) / current) / 0.01);
    if (!Number.isFinite(dy) || dy === 0) break;
    await wheelAt(page, 0, Math.max(-400, Math.min(400, dy)), { ctrl: true });
    cam = await settle(page, { timeoutMs });
    steps += 1;
    if (cam.ok) scales.push(cam.cam.scale ?? 1);
  }
  const achieved = cam.ok ? Math.round((cam.cam.scale ?? 1) * 100) : null;
  return { achieved, steps, settled: cam.ok, cam: cam.ok ? cam.cam : null, scales };
}

// Slider sync helpers — every slider-vs-camera comparison happens in
// PERCENT space through the EXACT piecewise map (raw units are never
// compared against percents), and the syncFromScale invariant is an EXACT
// integer identity: value === round(percentToRaw(cameraScale*100)).
function sliderPctOf(slider) {
  if (!slider || !slider.present || !Number.isFinite(slider.value)) return null;
  return rawToPercent(slider.value);
}

// The sync invariant (M7Zoom.syncFromScale, equality-guarded): the raw
// value MUST equal round(percentToRaw(cameraScale*100)) EXACTLY. Absence
// of the slider is a fact measured by the contract checks, not a sync
// failure here.
function sliderSyncedWith(slider, cam) {
  if (!slider || !slider.present) return true;
  if (!cam || !Number.isFinite(cam.scale)) return false;
  return slider.value === Math.round(percentToRaw(cam.scale * 100));
}

// openM2App opens the band List (320px slots, NOT the graph). The M6
// default desktop forest is the full-height WebGL graph: close the List
// through the REAL toggle (button[data-action=list-view], aria-pressed)
// when it is open, then wait for the GRAPH surface — published __dfHits
// carrying variant-3 cards (the K render-observation contract publishes
// lines/meter/variant ONLY in graph mode). Never a fabricated state; a
// failed close/wait is a bounded fact, never an abort.
async function closeListAndAwaitGraph(page, { timeoutMs = 15000 } = {}) {
  const toggle = 'button[data-action="list-view"]';
  let pressed = null;
  try {
    pressed = await page.locator(toggle).getAttribute("aria-pressed", { timeout: 2000 });
  } catch { pressed = null; }
  if (pressed === "true") {
    try {
      await page.locator(toggle).click();
      await page.waitForFunction(
        (sel) => {
          const el = document.querySelector(sel);
          return !!el && el.getAttribute("aria-pressed") === "false";
        },
        toggle, { timeout: timeoutMs });
    } catch { /* fail-closed: the graph wait below decides */ }
  }
  const graph = await boundedWait(async () => {
    const hits = parseHits(await page.evaluate(() => window.__dfHits));
    const variant3 = hits.filter((h) => h && h.variant === 3);
    return variant3.length > 0 ? variant3 : false;
  }, "visible graph: __dfHits variant-3 cards (graph mode)", { timeoutMs });
  return {
    listWasOpen: pressed === "true",
    graphOk: graph.ok,
    graphCards: graph.ok ? graph.value.length : 0,
  };
}

// REAL pick on an ACTUAL visible card centre — published hit geometry ->
// visible centre -> real mouse click -> selection wait. NEVER a random
// blank canvas centre (the graph may leave the centre blank).
async function pickVisibleCard(page) {
  const box = await canvasBox(page);
  const hits = parseHits(await page.evaluate(() => window.__dfHits));
  const centers = visibleHitCenters(hits, box.width, box.height, 3);
  if (!box || centers.length === 0) return null;
  const { hit, cx, cy } = centers[0];
  await page.mouse.click(box.left + cx, box.top + cy);
  const sel = await boundedWait(async () => {
    const ids = await selectionIds(page);
    return ids.includes(hit.id) ? ids : false;
  }, `pick visible card ${hit.id}`, { timeoutMs: 8000 });
  return { id: hit.id, selected: sel.ok };
}

// ---------------------------------------------------------------------------
// [M7 combined-r1] Transition evidence + WS-APPLIED waits.
// Significant transitions (stage crossings Home/End, Reset/0) record the
// PUBLISHED window facts — generation, phase, data-window-origin-y, camera,
// selected ids and diagnostic hit ids/positions — with before/after
// screenshots. After a switch we await the ACTUAL ws-applied live state
// (data-phase "live" per M2Projection.Phase + expected published stage +
// stable window origin/worldTop/generation across two consecutive polls),
// NOT just the camera settle: a settled camera can precede the window
// replacement, and measuring then reads a half-applied viewport.
// ---------------------------------------------------------------------------
async function windowFacts(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-region='progressive']");
    if (!el) return null;
    const d = el.dataset;
    const num = (v) => (v !== undefined && Number.isFinite(Number(v)) ? Number(v) : null);
    return {
      generation: d.generation ?? "",
      phase: d.phase ?? "",
      stage: d.stage ?? "",
      worldTop: num(d.worldTop),
      windowOriginY: num(d.windowOriginY),
    };
  });
}

async function transitionEvidence(page, camRes, label) {
  const wf = await windowFacts(page);
  const sel = await selectionIds(page);
  const hits = parseHits(await page.evaluate(() => window.__dfHits));
  const sample = hits.slice(0, 8)
    .map((h) => `${h.id}@(${Math.round(h.x ?? 0)},${Math.round(h.y ?? 0)},${Math.round(h.w ?? 0)}x${Math.round(h.h ?? 0)})`)
    .join(" ");
  const cam = camRes?.ok && camRes.cam
    ? `${(camRes.cam.scale ?? NaN).toFixed(4)},${camRes.cam.offsetX},${camRes.cam.offsetY},stage=${camRes.cam.stage}`
    : "?";
  return `${label}: gen="${wf?.generation ?? "?"}" phase=${wf?.phase ?? "?"} stage=${wf?.stage ?? "?"} ` +
    `winOriginY=${wf?.windowOriginY ?? "?"} worldTop=${wf?.worldTop ?? "?"} cam=[${cam}] ` +
    `selected=${clip(JSON.stringify(sel), 120)} hits=${hits.length}${hits.length > 8 ? "+…" : ""}[${sample}]`;
}

// The ACTUAL ws-applied live stage+viewport after a switch: data-phase
// "live" + expected published stage + window origin/worldTop/generation
// STABLE across two consecutive polls (no in-flight window swap) + camera
// settled. Bounded; never throws (boundedWait shape).
async function waitAppliedLive(page, { expectStage = null, timeoutMs = 10000 } = {}) {
  let prevKey = null;
  return boundedWait(async () => {
    const wf = await windowFacts(page);
    if (!wf || wf.phase !== "live") return false;
    if (expectStage !== null && wf.stage !== expectStage) return false;
    const cam = await settle(page, { timeoutMs: 2000 });
    if (!cam.ok) return false;
    const key = `${wf.generation}|${wf.windowOriginY}|${wf.worldTop}`;
    if (prevKey === null) { prevKey = key; return false; } // first poll: baseline
    if (key !== prevKey) { prevKey = key; return false; }  // mid window swap
    return { wf, cam };
  }, `ws-applied live stage=${expectStage ?? "*"}`, { timeoutMs, pollMs: 150 });
}

// ---------------------------------------------------------------------------
// Main entry. Signature is the frozen registration contract:
//   runAdaptive({server, pg, browser, contexts, recorder, runDir, stub,
//                producerToken, seed, repoRoot, assetRoot})
// -> { ok, ids, summary } ; ALWAYS writes adaptive-summary.json.
// NEVER throws for case-level findings (fail-closed via recorded verdicts);
// only infrastructure faults (server/context death) propagate.
// ---------------------------------------------------------------------------
export async function runAdaptive({
  server, pg, browser, contexts, recorder, runDir,
  stub, producerToken, seed, repoRoot, assetRoot,
} = {}) {
  for (const [name, value] of Object.entries({ server, pg, browser, contexts, recorder, runDir })) {
    if (value == null) throw m7zErr(`required parameter missing: ${name}`);
  }
  if (typeof runDir !== "string" || !runDir.length) throw m7zErr("runDir must be a non-empty path");
  // stub/producerToken/seed/repoRoot/assetRoot: accepted per the same-config
  // as m6-real contract; UNUSED here (ingest is the usability sibling's; no
  // HTTP body, no Canvas action, no env touch in this module).
  void stub; void producerToken; void seed; void repoRoot; void assetRoot; void pg;

  const ledger = makeLedger();
  const shot = makeShots(runDir);
  const pages = [];
  let anaPage = null;
  let mobilePage = null;
  // [combined-r1] Known card WORLD rects captured at exact identity (phase 2
  // start) — the reference for the phase-5 empty-area proof and the 800%
  // real-wheel pan target — plus the anchor's ORIGINAL screen placement
  // (post-aggregate and post-bounds restoration checks). Both start empty;
  // every consumer bounds.
  let knownCards = [];
  let anchorHit0 = null;

  // Fixture facts (dynamic import — a pending module NEVER gates this case).
  let fixture = null;
  try {
    const mod = await import("../m6/real-fixture.mjs");
    if (typeof mod.buildRealFixture === "function") {
      fixture = mod.buildRealFixture({ seed: Number.isFinite(seed) ? seed : undefined });
    }
  } catch { fixture = null; }
  const fixtureSelectedId = fixture?.selectedId ?? null;

  try {
    // ---- Phase 0: baseline (REAL open, Live, rows, selection, fixture wait).
    const ctx = await makeContext(browser, server, "ana");
    contexts.push(ctx);
    anaPage = await openM2App(ctx, server, { timeoutMs: 20000 });
    pages.push(anaPage);
    // openM2App opens the band List; close it through the REAL toggle and
    // wait for the graph surface BEFORE any measurement (BLOCKING baseline).
    await closeListAndAwaitGraph(anaPage);

    // Fixture-ingest precondition (bounded; registration-owned ordering).
    const fixtureWait = await boundedWait(async () => {
      const n = await summaryCount(anaPage);
      if (n === FIXED_FIXTURE_SUMMARY) return { summary: n };
      if (fixtureSelectedId) {
        const rows = await domRowIds(anaPage);
        if (rows.includes(fixtureSelectedId)) return { selectedRow: true, summary: n };
      }
      return false;
    }, "canonical M6 REAL fixture visible (summary 70 or selectedId row)", { timeoutMs: 20000 })
      .then((r) => r.ok ? r.value : null);
    const fixtureIngested = fixtureWait !== null;

    const cam0 = await settle(anaPage, { timeoutMs: 10000 });
    const rows0 = await rowStatuses(anaPage);
    const readout0 = await readoutPct(anaPage);
    const conn0 = await connectionFacts(anaPage);
    const baseline = {
      fixtureIngested,
      fixtureSummary: fixtureWait?.summary ?? await summaryCount(anaPage),
      rowsMounted: rows0.length,
      scale: cam0.ok ? cam0.cam.scale : null,
      stage: cam0.ok ? cam0.cam.stage : null,
      readout: readout0,
      connected: connectionHealthy(conn0),
    };
    await shot(anaPage, "baseline");

    // Caption-gap oracle at the ORIGINAL 100% baseline (sibling
    // ./zoom-oracle.mjs) — call site 1 of exactly 2, BEFORE the pick.
    try {
      const capMod = await loadCaptionGapMod();
      const capRes = await capMod.verifyCaptionGap({ page: anaPage, runDir });
      ledger.note("m7-zoom-pixels", capRes.ok,
        `caption-gap@100% baseline: ${capRes.details.join("; ")}`);
      fs.writeFileSync(path.join(runDir, "caption-gap-100.json"),
        JSON.stringify(capRes.samples ?? null, null, 2), { mode: 0o600 });
    } catch (err) {
      ledger.note("m7-zoom-pixels", false,
        `caption-gap@100% baseline: oracle unavailable/failed: ${clip(err?.message ?? err)}`);
    }

    // Selection anchor: REAL pick on an ACTUAL visible card centre (never a
    // random blank canvas centre) — the picked id is the selection/pick
    // survival anchor for every later phase.
    const pickRes = await pickVisibleCard(anaPage);
    const pickedId = pickRes ? pickRes.id : null;
    const inspectorBase = pickedId ? await inspectorContext(anaPage) : null;

    // Baseline zoom-level shots via the EXISTING ctrl-wheel path (adaptive
    // exact seek — real-wheel discipline): 25/35/65/85/100%, each with a
    // real screenshot under runDir; then reset to identity so phase 1
    // starts clean. Evidence shots only — no ledger id change.
    for (const pct of [25, 35, 65, 85, 100]) {
      await seekPctWheel(anaPage, pct, { budgetSteps: 12 });
      await shot(anaPage, `baseline-wheel-${pct}`);
      if (pct === 65) {
        // Caption-gap oracle at 65% (baseline-wheel-65) — call site 2 of
        // exactly 2, no duplicates.
        try {
          const capMod = await loadCaptionGapMod();
          const capRes = await capMod.verifyCaptionGap({ page: anaPage, runDir });
          ledger.note("m7-zoom-pixels", capRes.ok,
            `caption-gap@65% baseline-wheel: ${capRes.details.join("; ")}`);
          fs.writeFileSync(path.join(runDir, "caption-gap-65.json"),
            JSON.stringify(capRes.samples ?? null, null, 2), { mode: 0o600 });
        } catch (err) {
          ledger.note("m7-zoom-pixels", false,
            `caption-gap@65% baseline-wheel: oracle unavailable/failed: ${clip(err?.message ?? err)}`);
        }
      }
    }
    await anaPage.locator('[data-action="zoom-reset"]').click();
    await settle(anaPage, { timeoutMs: 6000 });
    if (!connectionHealthy(conn0)) {
      for (const id of M7_ADAPTIVE_ZOOM_EVIDENCE_IDS) {
        ledger.note(id, false, `baseline connection unhealthy: ${clip(JSON.stringify(conn0))}`);
      }
    }

    // =====================================================================
    // PHASE 1 — m7-zoom-drag: REAL slider drag with intermediate screenshots
    // and REAL WebGL pixels between intermediates. Slider absent: seek via
    // the EXISTING controls/wheel and record RED (never abort).
    // =====================================================================
    try {
      const slider = await sliderProbe(anaPage);
      const sliderOk = slider.present && slider.visible
        && slider.tag === "INPUT" && slider.type === "range"
        && slider.dataAction === "zoom-slider";
      ledger.note("m7-zoom-drag", sliderOk,
        sliderOk
          ? `native slider present: min=${slider.min} max=${slider.max} step=${slider.step} value=${slider.value} label="${clip(slider.ariaLabel, 40)}"`
          : `M7 slider contract UNMET (expected RED baseline — F3 integration pending): probe=${clip(JSON.stringify(slider))}`);
      if (!sliderOk) {
        // Fallback drag-equivalent: adaptive-wheel seek 100 -> 25 -> 65 -> 115
        // with intermediate shots; the sync/precision ids stay measured.
        const s1 = await seekPctWheel(anaPage, 25, {});
        await shot(anaPage, "drag-fallback-25");
        const s2 = await seekPctWheel(anaPage, 65, {});
        const midShot = await shot(anaPage, "drag-fallback-65");
        const s3 = await seekPctWheel(anaPage, 115, {});
        ledger.note("m7-zoom-drag", false,
          `slider absent — fallback wheel seek measured instead: 25=${s1.achieved} 65=${s2.achieved} 115=${s3.achieved} shot=${midShot}`);
      } else {
        // Accessible name contains "Zoom".
        const named = /zoom/i.test(slider.ariaLabel);
        ledger.note("m7-zoom-drag", named, `accessible name "${clip(slider.ariaLabel, 60)}" contains Zoom=${named}`);

        // RAW contract: min 0 / max 1000 / step 1 plus the EXACT piecewise
        // percent map [0,150,850,1000] -> [5,20,130,800] (M7Zoom.scala).
        const rawOk = slider.min === 0 && slider.max === 1000 && slider.step === 1
          && rawToPercent(0) === 5 && rawToPercent(150) === 20
          && rawToPercent(850) === 130 && rawToPercent(1000) === 800;
        ledger.note("m7-zoom-drag", rawOk,
          `raw slider contract: min=${slider.min} max=${slider.max} step=${slider.step} ` +
          `map 0->${rawToPercent(0)}% 150->${rawToPercent(150)}% 850->${rawToPercent(850)}% 1000->${rawToPercent(1000)}% exact=${rawOk}`);

        const camPctOf = (c) => (c.ok && c.cam && Number.isFinite(c.cam.scale) ? c.cam.scale * 100 : null);
        // REAL drag: grab the thumb WHERE IT ACTUALLY IS (live raw value ->
        // thumb-centre x, accounting the 18px fine / 28px coarse thumb),
        // move in real pixel steps, SAMPLE DURING the drag (value + camera
        // at every sample — zoomToScale snaps the camera directly per input
        // event, so value/camera must agree at ANY point, never only at the
        // end), release OUTSIDE the start thumb position. Tolerances are
        // pixel-justified (pctPerPxAt: 2 CSS px of pointer travel).
        const geo = await sliderGeo(anaPage);
        const y = slider.rect.y + slider.rect.h / 2;
        const startX = sliderXForRaw(geo, geo.value);
        await anaPage.mouse.move(startX, y);
        await anaPage.mouse.down();
        const focusAfterDown = await sliderFocused(anaPage);
        ledger.note("m7-zoom-drag", focusAfterDown,
          `pointer-down on the thumb (raw=${geo.value}, x=${startX === null ? "?" : startX.toFixed(1)}, thumb=${geo.thumbPx}px) focuses the slider: ${focusAfterDown}`);

        const intermediates = [25, 65]; // 115 is the release target
        // Baseline shots BEFORE the drag (at the start value) so the first
        // intermediate has a REAL predecessor to diff against.
        let prevCanvasBuf = await anaPage.locator("canvas.progressive-canvas")
          .screenshot().catch(() => null);
        let prevPageBuf = await anaPage.screenshot({ fullPage: false }).catch(() => null);
        let dragOk = true;
        let curX = startX;
        let prevValue = geo.value;
        for (const target of intermediates) {
          const tx = sliderXForPct(geo, target);
          const tolPct = 2 * (pctPerPxAt(geo, target) ?? 0.25);
          const steps = 8;
          let agreeOk = true;
          let movedOk = false;
          for (let i = 1; i <= steps; i += 1) {
            const x = curX + (tx - curX) * (i / steps);
            await anaPage.mouse.move(x, y);
            // SAMPLE DURING DRAG at every step: camera === rawToPercent(value)
            // at ANY sample point (direct snap per input event).
            const s = await sliderProbe(anaPage);
            const cam = await settle(anaPage, { timeoutMs: 1200 });
            const camPct = camPctOf(cam);
            const valPct = sliderPctOf(s);
            if (!s.present || valPct === null || camPct === null
              || Math.abs(camPct - valPct) > 0.05) agreeOk = false;
            if (s.present && s.value !== prevValue) movedOk = true;
            prevValue = s.present ? s.value : prevValue;
          }
          const endS = await sliderProbe(anaPage);
          const endCam = await settle(anaPage, { timeoutMs: 3000 });
          const endPct = camPctOf(endCam);
          const expPct = sliderPctForX(geo, tx); // pixel-justified expectation (native step-1 snap)
          const landsOk = endPct !== null && expPct !== null
            && Math.abs(endPct - target) <= tolPct && Math.abs(endPct - expPct) <= tolPct;
          const tracks = agreeOk && movedOk && landsOk;
          dragOk = dragOk && tracks;
          // Intermediate REAL screenshots (page + canvas) and pixel delta.
          const pageBuf = await anaPage.screenshot({ fullPage: false }).catch(() => null);
          const canvasBuf = await anaPage.locator("canvas.progressive-canvas")
            .screenshot().catch(() => null);
          let diffPct = null;
          if (prevCanvasBuf && canvasBuf) diffPct = shotDiffPct(prevCanvasBuf, canvasBuf);
          if (prevPageBuf && pageBuf) {
            const pageDiff = shotDiffPct(prevPageBuf, pageBuf);
            if (pageDiff === null || pageDiff <= 0) dragOk = false;
          }
          ledger.note("m7-zoom-drag", tracks && diffPct !== null && diffPct > 0,
            `intermediate ${target}%: raw=${endS.value ?? "?"} valuePct=${(sliderPctOf(endS) ?? -1).toFixed(2)} ` +
            `cameraPct=${endPct === null ? "?" : endPct.toFixed(2)} pixelTol=±${tolPct.toFixed(2)} ` +
            `midDragAgreement=${agreeOk} moved=${movedOk} lands=${landsOk} ` +
            `canvasPixelDiffPct=${diffPct === null ? "dimension-change" : diffPct.toFixed(2)}`);
          if (pageBuf) await shot(anaPage, `drag-mid-${target}`);
          prevCanvasBuf = canvasBuf;
          prevPageBuf = pageBuf;
          curX = tx;
        }
        // Release at 115 — drag from the CURRENT thumb position (the last
        // intermediate), never a stale jump; pointerup OUTSIDE the start
        // thumb position.
        const endX = sliderXForPct(geo, 115);
        const steps = 8;
        for (let i = 1; i <= steps; i += 1) {
          const x = curX + (endX - curX) * (i / steps);
          await anaPage.mouse.move(x, y);
        }
        await anaPage.mouse.up();
        await anaPage.waitForTimeout(250);
        const endSlider = await sliderProbe(anaPage);
        const endCam = await settle(anaPage, { timeoutMs: 6000 });
        const endPctRelease = camPctOf(endCam);
        const focusAfterDrag = await sliderFocused(anaPage);
        const expRaw = Math.round(percentToRaw(115)); // native step-1 snap target
        const tolRelease = 2 * (pctPerPxAt(geo, 115) ?? 0.25);
        const releaseOk = endSlider.present
          && Math.abs((endSlider.value ?? -1) - expRaw) <= 1 // raw landing ±1 unit
          && endPctRelease !== null
          && Math.abs(endPctRelease - 115) <= tolRelease // pixel-justified
          && focusAfterDrag === true;
        ledger.note("m7-zoom-drag", releaseOk && dragOk,
          `release 115%: raw=${endSlider.value ?? "?"} (expected ${expRaw}±1) cameraPct=${endPctRelease === null ? "?" : endPctRelease.toFixed(2)} ` +
          `pixelTol=±${tolRelease.toFixed(2)} focusKept=${focusAfterDrag} dragOk=${dragOk} shot=${await shot(anaPage, "drag-end-115")}`);

        // Release OUTSIDE the track: grab the thumb again, drag PAST the
        // right edge, release outside — the value clamps to raw 1000 (800%)
        // and STAYS clamped after the out-of-bounds pointerup (no snap-back).
        const reGeo = await sliderGeo(anaPage);
        const reStart = sliderXForRaw(reGeo, reGeo.value);
        await anaPage.mouse.move(reStart, y);
        await anaPage.mouse.down();
        await anaPage.mouse.move(geo.left + geo.width + 12, y);
        await anaPage.mouse.up();
        await anaPage.waitForTimeout(200);
        const clampSlider = await sliderProbe(anaPage);
        const clampCam = await settle(anaPage, { timeoutMs: 4000 });
        const clampPct = camPctOf(clampCam);
        const clampOk = clampSlider.present && clampSlider.value === 1000
          && clampPct !== null && Math.abs(clampPct - 800) < 1e-6;
        ledger.note("m7-zoom-drag", clampOk,
          `out-of-bounds release (x past right edge): raw=${clampSlider.value ?? "?"} cameraPct=${clampPct ?? "?"} clamped800=${clampOk}`);
        // Return to identity for the next phase (REAL reset control).
        await anaPage.locator('[data-action="zoom-reset"]').click();
        await settle(anaPage, { timeoutMs: 6000 });
      }
      // Selection survives the drag phase (pick/selection loss check).
      const selAfterDrag = await selectionIds(anaPage);
      if (pickedId && !selAfterDrag.includes(pickedId)) {
        ledger.note("m7-zoom-drag", false,
          `selection anchor ${pickedId} lost during drag phase (selected=${clip(JSON.stringify(selAfterDrag))})`);
      }
    } catch (err) {
      ledger.note("m7-zoom-drag", false, `phase fault: ${clip(err?.message ?? err)}`);
      await shot(anaPage, "drag-fault").catch(() => {});
    }

    // =====================================================================
    // PHASE 2 — m7-zoom-sync: slider-centered sync across EVERY control path
    // (slider keyboard/drag, ctrl-wheel, buttons, keyboard +/−, Reset, pinch
    // on mobile), full range 5..800, precise 20..130, keyboard/Home/End,
    // pointer anchor <= 2 CSS px, reset-to-identity exact.
    // =====================================================================
    try {
      // Return to identity first (REAL reset control).
      await anaPage.locator('[data-action="zoom-reset"]').click();
      const idCam = await settle(anaPage, { timeoutMs: 8000 });
      const identityExact = idCam.ok
        && Math.abs((idCam.cam.scale ?? 0) - 1) < 1e-6
        && Math.abs(idCam.cam.offsetX ?? 99) < 1e-6
        && Math.abs(idCam.cam.offsetY ?? 99) < 1e-6;
      ledger.note("m7-zoom-sync", identityExact,
        `zoom-reset returns to EXACT identity: scale=${idCam.ok ? idCam.cam.scale : "?"} ` +
        `x=${idCam.ok ? idCam.cam.offsetX : "?"} y=${idCam.ok ? idCam.cam.offsetY : "?"} exact=${identityExact}`);

      // [combined-r1] Fresh-top-fixture reference at EXACT identity: known
      // card world rects (phase-5 empty-area proof + wheel-pan target), the
      // anchor's ORIGINAL screen placement (post-aggregate Reset/0 <=2px
      // requirement), and transition evidence BEFORE every significant
      // switch below. Pure measurement — no reselect, no masking.
      const idEvidence = await transitionEvidence(anaPage, idCam, "sync/identity(before Home)");
      ledger.note("m7-zoom-sync", true, idEvidence);
      await shot(anaPage, "sync-identity-before-home");
      const identityHits = parseHits(await anaPage.evaluate(() => window.__dfHits));
      anchorHit0 = idCam.ok && pickedId
        ? (identityHits.find((h) => h.id === pickedId) ?? null) : null;
      knownCards = idCam.ok ? identityHits.map((h) => {
        const a = cameraWorldAt(idCam.cam, h.x ?? 0, h.y ?? 0);
        const b = cameraWorldAt(idCam.cam, (h.x ?? 0) + (h.w ?? 0), (h.y ?? 0) + (h.h ?? 0));
        if (!a || !b) return null;
        return {
          id: h.id ?? "",
          x0: Math.min(a.x, b.x), y0: Math.min(a.y, b.y),
          x1: Math.max(a.x, b.x), y1: Math.max(a.y, b.y),
        };
      }).filter(Boolean) : [];
      ledger.note("m7-zoom-sync", knownCards.length > 0,
        `identity reference: knownCards=${knownCards.length} ` +
        `anchorHit0=${anchorHit0 ? `${anchorHit0.id}@(${anchorHit0.x},${anchorHit0.y})` : "ABSENT"} ` +
        `(first visible hits: ${identityHits.slice(0, 4).map((h) => h.id).join(",") || "none"})`);

      const slider = await sliderProbe(anaPage);
      const sliderPresent = slider.present && slider.visible;

      // Range attributes: RAW 0..1000 (M7Zoom.scala); the PERCENT range
      // 5..800 comes from the EXACT piecewise map, not the attributes.
      const rangeOk = sliderPresent && slider.min === 0 && slider.max === 1000
        && rawToPercent(0) === 5 && rawToPercent(1000) === 800;
      ledger.note("m7-zoom-sync", rangeOk,
        rangeOk ? `slider raw min=0 max=1000 step=${slider.step}; piecewise map 0->5% 150->20% 850->130% 1000->800% (full range 5..800%)`
          : `slider raw range contract UNMET: min=${slider.min ?? "?"} max=${slider.max ?? "?"} present=${sliderPresent}`);

      // Step: RAW 1 unit (arrows re-step +/-1 PERCENT via the M7Zoom
      // keydown handler; native Home/End jump raw 0/1000).
      const stepOk = sliderPresent && slider.step === 1;
      ledger.note("m7-zoom-sync", stepOk,
        stepOk ? `slider step=1 raw unit (precision band 20..130 = 700 raw units; arrows step +/-1%)`
          : `slider step contract UNMET: step=${slider.step ?? "?"} present=${sliderPresent}`);

      if (sliderPresent) {
        // REAL focus on the slider (pointer-down on the thumb AT ITS LIVE
        // RAW POSITION — thumb-aware track geometry).
        const geo = await sliderGeo(anaPage);
        const y = slider.rect.y + slider.rect.h / 2;
        await anaPage.mouse.move(sliderXForRaw(geo, geo.value), y);
        await anaPage.mouse.down();
        await anaPage.mouse.up();
        const focused = await sliderFocused(anaPage);
        ledger.note("m7-zoom-sync", focused, `slider focusable by REAL pointer: ${focused}`);

        // Home -> raw 0 (5%), End -> raw 1000 (800%): EXACT + camera/readout
        // follow + aria-valuetext one-decimal percent.
        // [combined-r1 fix] Generation baseline: the live window switch MUST
        // change the published generation (fresh data read before the press).
        const genBeforeHome = (await windowFacts(anaPage))?.generation ?? "";
        await anaPage.keyboard.press("Home");
        await anaPage.waitForTimeout(200);
        const home = await sliderProbe(anaPage);
        const homeCam = await settle(anaPage, { timeoutMs: 6000 });
        const homePct = homeCam.ok && Number.isFinite(homeCam.cam.scale) ? homeCam.cam.scale * 100 : null;
        const homeReadout = await readoutPct(anaPage);
        const homeOk = home.value === 0
          && homePct !== null && Math.abs(homePct - 5) < 1e-9
          && homeReadout === 5
          && home.ariaValueText === formatPercentOneDecimal(5) + "%";
        ledger.note("m7-zoom-sync", homeOk,
          `Home: raw=${home.value} cameraPct=${homePct === null ? "?" : homePct.toFixed(4)} readout=${homeReadout} valuetext="${home.ariaValueText}" exact=${homeOk}`);
        // [combined-r1] SIGNIFICANT TRANSITION: Home crosses into AGGREGATE.
        // Await the ACTUAL ws-applied live stage+viewport (not just camera),
        // then evidence + after-shot.
        const homeApplied = await waitAppliedLive(anaPage, { expectStage: "aggregate" });
        ledger.note("m7-zoom-sync", homeApplied.ok,
          `Home applied: ${homeApplied.ok ? `live aggregate (winOriginY=${homeApplied.value.wf.windowOriginY} gen="${homeApplied.value.wf.generation}")` : homeApplied.error}`);
        // [combined-r1 fix] REQUIRE the live generation change with FRESH
        // data (read after the applied wait, never the pre-press baseline):
        const homeWf = await windowFacts(anaPage);
        const homeGenChanged = homeApplied.ok
          && (homeWf?.generation ?? "") !== genBeforeHome
          && homeWf?.phase === "live";
        ledger.note("m7-zoom-sync", homeGenChanged,
          `Home live generation change: "${genBeforeHome}" -> "${homeWf?.generation ?? "?"}" phase=${homeWf?.phase ?? "?"} changed=${homeGenChanged}`);
        ledger.note("m7-zoom-sync", true,
          await transitionEvidence(anaPage, homeApplied.ok ? homeApplied.value.cam : homeCam, "sync/after-Home"));
        await shot(anaPage, "sync-after-home");

        // [combined-r1 fix] Generation baseline for the End transition (the
        // generation AS OF the applied Home window — fresh, not stale).
        const genBeforeEnd = (await windowFacts(anaPage))?.generation ?? "";
        await anaPage.keyboard.press("End");
        await anaPage.waitForTimeout(200);
        const end = await sliderProbe(anaPage);
        const endCam = await settle(anaPage, { timeoutMs: 6000 });
        const endPct = endCam.ok && Number.isFinite(endCam.cam.scale) ? endCam.cam.scale * 100 : null;
        const endReadout = await readoutPct(anaPage);
        const endOk = end.value === 1000
          && endPct !== null && Math.abs(endPct - 800) < 1e-9
          && endReadout === 800
          && end.ariaValueText === formatPercentOneDecimal(800) + "%";
        ledger.note("m7-zoom-sync", endOk,
          `End: raw=${end.value} cameraPct=${endPct === null ? "?" : endPct.toFixed(4)} readout=${endReadout} valuetext="${end.ariaValueText}" exact=${endOk}`);
        // [combined-r1] SIGNIFICANT TRANSITION: End -> 800% (full stage).
        const endApplied = await waitAppliedLive(anaPage, { expectStage: "full" });
        ledger.note("m7-zoom-sync", endApplied.ok,
          `End applied: ${endApplied.ok ? `live full (winOriginY=${endApplied.value.wf.windowOriginY} gen="${endApplied.value.wf.generation}")` : endApplied.error}`);
        // [combined-r1 fix] REQUIRE the live generation change with FRESH
        // data (read after the applied wait).
        const endWf = await windowFacts(anaPage);
        const endGenChanged = endApplied.ok
          && (endWf?.generation ?? "") !== genBeforeEnd
          && endWf?.phase === "live";
        ledger.note("m7-zoom-sync", endGenChanged,
          `End live generation change: "${genBeforeEnd}" -> "${endWf?.generation ?? "?"}" phase=${endWf?.phase ?? "?"} changed=${endGenChanged}`);
        ledger.note("m7-zoom-sync", true,
          await transitionEvidence(anaPage, endApplied.ok ? endApplied.value.cam : endCam, "sync/after-End"));
        await shot(anaPage, "sync-after-end");

        // Keyboard precision inside the 20..130 band: EXACT targets via the
        // adaptive ctrl-wheel (the SAME path as the baseline), then a
        // PER-PRESS arrow visibility audit — ArrowRight/ArrowLeft must EACH
        // visibly advance the percent by +/-1 with NO stale value (inside
        // the band each press moves the raw value ~6-7 units and the camera
        // snaps +1/-1 per press).
        for (const target of PRECISE_PROBES) {
          const seek = await seekPctWheel(anaPage, target, { budgetSteps: 14 });
          await anaPage.waitForTimeout(150);
          const probe = await sliderProbe(anaPage);
          const probeCam = await settle(anaPage, { timeoutMs: 4000 });
          const probePct = probeCam.ok && Number.isFinite(probeCam.cam.scale) ? probeCam.cam.scale * 100 : null;
          const probeReadout = await readoutPct(anaPage);
          const valuetextOk = probePct !== null
            && probe.ariaValueText === formatPercentOneDecimal(probePct) + "%";
          const ok = seek.settled && probePct !== null && Math.round(probePct) === target
            && probeReadout === target && valuetextOk
            && sliderSyncedWith(probe, probeCam.ok ? probeCam.cam : null);
          ledger.note("m7-zoom-sync", ok,
            `precision ${target}%: cameraPct=${probePct === null ? "?" : probePct.toFixed(2)} readout=${probeReadout} ` +
            `valuetext="${probe.ariaValueText}" raw=${probe.present ? probe.value : "absent"} ok=${ok}`);
        }

        // Per-press arrow visibility (no stale): focus the slider (REAL
        // pointer click on the thumb), seek into the band interior (30%),
        // then 3x ArrowRight + 3x ArrowLeft — EVERY press must move the raw
        // value AND the camera percent by +/-1.
        const arrowGeo = await sliderGeo(anaPage);
        const arrowY = slider.rect.y + slider.rect.h / 2;
        await anaPage.mouse.move(sliderXForRaw(arrowGeo, arrowGeo.value), arrowY);
        await anaPage.mouse.down();
        await anaPage.mouse.up();
        await seekPctWheel(anaPage, 30, { budgetSteps: 14 });
        await anaPage.waitForTimeout(150);
        let arrowOk = true;
        const arrowFacts = [];
        for (const key of ["ArrowRight", "ArrowRight", "ArrowRight", "ArrowLeft", "ArrowLeft", "ArrowLeft"]) {
          const before = await sliderProbe(anaPage);
          const beforeCam = await settle(anaPage, { timeoutMs: 3000 });
          await anaPage.keyboard.press(key);
          await anaPage.waitForTimeout(120);
          const after = await sliderProbe(anaPage);
          const afterCam = await settle(anaPage, { timeoutMs: 3000 });
          const dir = key === "ArrowRight" ? 1 : -1;
          const bPct = beforeCam.ok && Number.isFinite(beforeCam.cam.scale) ? beforeCam.cam.scale * 100 : null;
          const aPct = afterCam.ok && Number.isFinite(afterCam.cam.scale) ? afterCam.cam.scale * 100 : null;
          const rawMoved = before.present && after.present && after.value !== before.value;
          const pctAdvanced = bPct !== null && aPct !== null && Math.abs((aPct - bPct) - dir) <= 0.05;
          const pressOk = rawMoved && pctAdvanced;
          arrowOk = arrowOk && pressOk;
          arrowFacts.push(`${key}: raw ${before.present ? before.value : "?"}->${after.present ? after.value : "?"} ` +
            `pct ${bPct === null ? "?" : bPct.toFixed(2)}->${aPct === null ? "?" : aPct.toFixed(2)} ` +
            `rawMoved=${rawMoved} advanced${dir > 0 ? "+" : "-"}1=${pctAdvanced}`);
        }
        ledger.note("m7-zoom-sync", arrowOk,
          `arrow precision per-press (no stale): ${arrowFacts.join(" | ")}`);

        // aria-valuetext percent shape on the live value: the one-decimal
        // formatPercent(camera scale) — NOT the raw value.
        const vt = await sliderProbe(anaPage);
        const vtCam = await settle(anaPage, { timeoutMs: 3000 });
        const vtPct = vtCam.ok && Number.isFinite(vtCam.cam.scale) ? vtCam.cam.scale * 100 : null;
        const vtOk = vtPct !== null && vt.ariaValueText === formatPercentOneDecimal(vtPct) + "%";
        ledger.note("m7-zoom-sync", vtOk,
          `aria-valuetext percent shape: "${vt.ariaValueText}" vs camera ${vtPct === null ? "?" : vtPct.toFixed(2)}% (oneDecimal)`);
      } else {
        ledger.note("m7-zoom-sync", false,
          "slider absent — Home/End/precision/valuetext contract UNMET (expected RED baseline); "
          + "camera-path sync below is measured on the existing controls");
      }

      // --- camera -> slider sync (ALL control paths converge on the slider).
      // (a) ctrl-wheel at a REAL hit centre: pointer-anchored, <= 2 CSS px.
      await anaPage.locator('[data-action="zoom-reset"]').click();
      const preCam = await settle(anaPage, { timeoutMs: 8000 });
      const box = await canvasBox(anaPage);
      const hits0 = parseHits(await anaPage.evaluate(() => window.__dfHits));
      const centers = visibleHitCenters(hits0, box.width, box.height, 3);
      if (preCam.ok && centers.length > 0 && box) {
        const { hit, cx, cy } = centers[0];
        const world0 = cameraWorldAt(preCam.cam, cx, cy);
        await wheelAt(anaPage, 0, -100, { x: box.left + cx, y: box.top + cy, ctrl: true });
        const postCam = await settle(anaPage, { timeoutMs: 6000 });
        const anchorScreen = postCam.ok && world0 ? cameraScreenOf(postCam.cam, world0.x, world0.y) : null;
        const driftPx = anchorScreen
          ? Math.hypot(anchorScreen.x - cx, anchorScreen.y - cy) : null;
        const anchorOk = driftPx !== null && driftPx <= ANCHOR_BUDGET_PX;
        const scaleUp = postCam.ok && Number.isFinite(postCam.cam.scale)
          && Number.isFinite(preCam.cam.scale) && postCam.cam.scale > preCam.cam.scale;
        const sliderAfterWheel = await sliderProbe(anaPage);
        const syncPct = postCam.ok && Number.isFinite(postCam.cam.scale) ? postCam.cam.scale * 100 : null;
        const sliderSynced = sliderSyncedWith(sliderAfterWheel, postCam.ok ? postCam.cam : null);
        ledger.note("m7-zoom-sync", anchorOk && scaleUp && sliderSynced,
          `ctrl-wheel anchor: card=${hit.id} driftPx=${driftPx === null ? "?" : driftPx.toFixed(2)} ` +
          `budget=${ANCHOR_BUDGET_PX} scaleUp=${scaleUp} cameraPct=${syncPct === null ? "?" : syncPct.toFixed(2)} ` +
          `sliderRaw=${sliderAfterWheel.value ?? "absent"} synced=${sliderSynced}`);
      } else {
        ledger.note("m7-zoom-sync", false,
          `ctrl-wheel anchor not measurable: cam=${preCam.ok} centers=${centers.length} box=${!!box}`);
      }

      // (b) buttons: ONE discrete ladder step, anchored at the canvas
      // TOP-LEFT (ForestApp m6ToolbarZoom snaps zoomAt(cam, factor, 0, 0):
      // the world point under SCREEN (0,0) stays fixed), slider syncs;
      // Reset syncs to 100.
      await anaPage.locator('[data-action="zoom-reset"]').click();
      await settle(anaPage, { timeoutMs: 6000 });
      const preBtn = await settle(anaPage, { timeoutMs: 6000 });
      // The anchor is the world point CURRENTLY at screen (0,0) — not world
      // (0,0) itself.
      const tlAnchorWorld = preBtn.ok ? cameraWorldAt(preBtn.cam, 0, 0) : null;
      await anaPage.locator('[data-action="zoom-out"]').click();
      await anaPage.waitForTimeout(200);
      await anaPage.locator('[data-action="zoom-out"]').click();
      const postBtnCam = await settle(anaPage, { timeoutMs: 6000 });
      const btnPct = postBtnCam.ok ? Math.round((postBtnCam.cam.scale ?? 1) * 100) : null;
      const tlScreen = postBtnCam.ok && tlAnchorWorld
        ? cameraScreenOf(postBtnCam.cam, tlAnchorWorld.x, tlAnchorWorld.y) : null;
      const tlDrift = tlScreen ? Math.hypot(tlScreen.x, tlScreen.y) : null;
      const btnSlider = await sliderProbe(anaPage);
      const btnSynced = sliderSyncedWith(btnSlider, postBtnCam.ok ? postBtnCam.cam : null);
      // Ladder facts: from 100, two zoom-out steps land on 70 (85 -> 70).
      const ladderOk = btnPct === 70;
      ledger.note("m7-zoom-sync", ladderOk && btnSynced && (tlDrift === null || tlDrift <= ANCHOR_BUDGET_PX),
        `buttons: 100->out->out pct=${btnPct} (ladder 70 exact=${ladderOk}) topLeftDrift=${tlDrift === null ? "?" : tlDrift.toFixed(2)} ` +
        `sliderRaw=${btnSlider.value ?? "absent"} synced=${btnSynced}`);
      await anaPage.locator('[data-action="zoom-in"]').click();
      await anaPage.waitForTimeout(200);
      const zinCam = await settle(anaPage, { timeoutMs: 6000 });
      const zinPct = zinCam.ok ? Math.round((zinCam.cam.scale ?? 1) * 100) : null;
      const zinSlider = await sliderProbe(anaPage);
      ledger.note("m7-zoom-sync", zinPct === 85 && sliderSyncedWith(zinSlider, zinCam.ok ? zinCam.cam : null),
        `zoom-in: 70->85 pct=${zinPct} sliderRaw=${zinSlider.value ?? "absent"}`);

      // (c) keyboard + / 0 on the REAL graph surface: the ACTUAL canvas
      // element when it is tabbable, else the progressive REGION element —
      // the element ForestCameraInput's region-scoped keydown listener
      // rides (tabbable in graph mode; the canvas is its descendant, so
      // keys bubble either way). NEVER a band-list row (row traversal
      // would swallow the keys).
      const focusFacts = await anaPage.evaluate(() => {
        const region = document.querySelector('[data-region="progressive"]');
        const canvas = region ? region.querySelector("canvas") : null;
        if (canvas && canvas.tabIndex >= 0) canvas.focus();
        else if (region) region.focus();
        const ae = document.activeElement;
        return {
          canvasFound: !!canvas,
          canvasTabindex: canvas ? canvas.tabIndex : null,
          activeIsCanvas: ae === canvas,
          activeIsRegion: ae === region,
          regionTabindex: region ? region.tabIndex : null,
        };
      });
      ledger.note("m7-zoom-sync", focusFacts.activeIsCanvas || focusFacts.activeIsRegion,
        `keyboard focus on the REAL graph surface: ${clip(JSON.stringify(focusFacts))}`);
      await anaPage.keyboard.press("+");
      await anaPage.waitForTimeout(200);
      const kPlus = await settle(anaPage, { timeoutMs: 6000 });
      const kPlusPct = kPlus.ok && Number.isFinite(kPlus.cam.scale) ? kPlus.cam.scale * 100 : null;
      const kPlusSlider = await sliderProbe(anaPage);
      const kPlusOk = kPlusPct !== null && kPlusPct > 100
        && sliderSyncedWith(kPlusSlider, kPlus.ok ? kPlus.cam : null);
      ledger.note("m7-zoom-sync", kPlusOk,
        `keyboard +: pct=${kPlusPct === null ? "?" : kPlusPct.toFixed(2)} (1.25x centred step from 85) ` +
        `sliderRaw=${kPlusSlider.value ?? "absent"} synced=${kPlusOk}`);
      await anaPage.keyboard.press("0");
      const kZero = await settle(anaPage, { timeoutMs: 8000 });
      const kZeroExact = kZero.ok && kZero.cam !== null
        && Math.abs((kZero.cam.scale ?? 0) - 1) < 1e-6
        && Math.abs(kZero.cam.offsetX ?? 99) < 1e-6
        && Math.abs(kZero.cam.offsetY ?? 99) < 1e-6;
      const kZeroSlider = await sliderProbe(anaPage);
      ledger.note("m7-zoom-sync", kZeroExact && sliderSyncedWith(kZeroSlider, kZero.ok ? kZero.cam : null),
        `keyboard 0: identity exact=${kZeroExact} sliderRaw=${kZeroSlider.value ?? "absent"} (659 = 100% raw)`);
      // [combined-r1] SIGNIFICANT TRANSITION: 0/Reset AFTER the aggregate
      // crossing (Home). Await the ws-applied live full stage+viewport, then
      // REQUIRE the EXACT same selected id and the ORIGINAL card placement
      // (<= 2 CSS px) at this fresh top fixture. NO reselect, NO masking —
      // pure measurement; a lost anchor or drifted placement stays RED.
      const zeroApplied = await waitAppliedLive(anaPage, { expectStage: "full" });
      ledger.note("m7-zoom-sync", zeroApplied.ok,
        `0 applied: ${zeroApplied.ok ? `live full (winOriginY=${zeroApplied.value.wf.windowOriginY} gen="${zeroApplied.value.wf.generation}")` : zeroApplied.error}`);
      ledger.note("m7-zoom-sync", true,
        await transitionEvidence(anaPage, zeroApplied.ok ? zeroApplied.value.cam : kZero, "sync/after-0(reset)"));
      await shot(anaPage, "sync-after-zero");
      const selZero = await selectionIds(anaPage);
      const zeroHits = parseHits(await anaPage.evaluate(() => window.__dfHits));
      const zeroHit = pickedId ? (zeroHits.find((h) => h.id === pickedId) ?? null) : null;
      const placementDelta = anchorHit0 && zeroHit
        ? Math.max(Math.abs((zeroHit.x ?? 0) - (anchorHit0.x ?? 0)),
          Math.abs((zeroHit.y ?? 0) - (anchorHit0.y ?? 0)))
        : null;
      const sameIdOk = pickedId !== null && selZero.includes(pickedId);
      const placementOk = placementDelta !== null && placementDelta <= 2;
      ledger.note("m7-zoom-sync", sameIdOk && placementOk,
        `post-aggregate 0/Reset: selected=${clip(JSON.stringify(selZero), 120)} sameId=${sameIdOk} ` +
        `anchor=${pickedId ?? "none"} placementDeltaPx=${placementDelta === null ? "?" : placementDelta.toFixed(2)} ` +
        `(<=2 required; NO reselect, NO masking; hits=${zeroHits.length} ` +
        `first=[${zeroHits.slice(0, 4).map((h) => h.id).join(",")}]`);

      // Selection anchor survived phase 2 (zoom paths never touch selection;
      // a LOST selection is a fail-closed finding).
      const selNow = await selectionIds(anaPage);
      const anchorAlive = pickedId ? selNow.includes(pickedId) : selNow.length > 0;
      ledger.note("m7-zoom-sync", selNow.length > 0 && anchorAlive,
        `selection after sync paths: ${clip(JSON.stringify(selNow))} anchorAlive=${anchorAlive}`);
      ledger.note("m7-zoom-sync", true,
        await transitionEvidence(anaPage, await settle(anaPage, { timeoutMs: 3000 }), "sync/phase2-end"));
    } catch (err) {
      ledger.note("m7-zoom-sync", false, `phase fault: ${clip(err?.message ?? err)}`);
      await shot(anaPage, "sync-fault").catch(() => {});
    }

    // =====================================================================
    // PHASE 3 — m7-zoom-pixels: the level sweep 25/35/50/65/70/85/100/115%
    // in BOTH directions with REAL WebGL pixels per level, FIXED 300x105
    // card geometry, bounded stages, honest-cluster lines, the adaptive
    // detail bands via the layered published probe, and the >=100% rich
    // activity unchanged regression. Unknown/known status shape on rows.
    // =====================================================================
    try {
      const visits = []; // per-visit facts for cross-level comparisons
      const levelShots = [];

      // One visit at `target` — the SAME adaptive ctrl-wheel seek as the
      // baseline (exact landing; the per-event scale sequence is recorded
      // for the published-stage simulation). A REAL screenshot is saved for
      // EVERY visit in BOTH directions. The settled stage is checked against
      // the PUBLISHED-SETTLE SIMULATION of the real event sequence (foldStage
      // — publishCamera settles to the hysteresis fixed point on EVERY
      // publish), NOT a bare fixed point: inside the hysteresis bands the
      // settle IS path-dependent.
      const visit = async (target, direction) => {
        const preCam = await cameraRead(anaPage);
        const preStage = preCam?.stage ?? "full";
        const seek = await seekPctWheel(anaPage, target, { budgetSteps: 16 });
        const scales = seek.scales;
        const method = "wheel-adaptive";
        const camRes = await settle(anaPage, { timeoutMs: 6000 });
        const cam = camRes.ok ? camRes.cam : null;
        const pct = cam && Number.isFinite(cam.scale) ? Math.round(cam.scale * 100) : null;
        const readout = await readoutPct(anaPage);
        const s = await sliderProbe(anaPage);
        const hits = parseHits(await anaPage.evaluate(() => window.__dfHits));
        const details = hits.map((h) => detailFromHit(h)).filter((d) => d !== null);
        const geo = cardGeometryReport(hits, cam?.scale ?? 1);
        // REAL screenshot per visit (BOTH directions saved under runDir).
        const shotName = await shot(anaPage, `sweep-${direction}-${target}`);
        const canvasBuf = await anaPage.locator("canvas.progressive-canvas")
          .screenshot().catch(() => null);
        let pix = null;
        let diffPct = null;
        if (canvasBuf) {
          pix = decodeShot(canvasBuf);
          const prev = levelShots[levelShots.length - 1];
          if (prev) diffPct = shotDiffPct(prev, canvasBuf);
          levelShots.push(canvasBuf);
        }
        const variantOk = hits.every((h) => h.variant === CARD_VARIANT);
        const meterOk = hits.every((h) => h.meter === null
          || (typeof h.meter === "number" && h.meter >= 0 && h.meter <= 1));
        const linesOk = hits.every((h) => Array.isArray(h.lines) && h.lines.length >= 1);
        const expectedStage = foldStage(scales, preStage);
        const stageOk = cam !== null && STAGES.includes(cam.stage)
          && cam.stage === expectedStage;
        const exactOk = pct === target;
        const readoutOk = readout === pct;
        const sliderSynced = sliderSyncedWith(s, cam);
        const nonBlank = pix !== null && pix.distinct >= 2 && pix.width > 300;
        // Pixel adaptation is required between DIFFERENT levels; the ascending
        // pass re-visits the descending pass's endpoint (25%) — a same-level
        // revisit legitimately renders identical pixels (measured, exempt).
        const prevTarget = visits.length > 0 ? visits[visits.length - 1].target : null;
        const adapts = diffPct === null || target === prevTarget || diffPct > 0.2;
        const v = {
          target, direction, achieved: pct, method, stage: cam?.stage ?? null,
          scale: cam?.scale ?? null, hits, details, geo, pix, diffPct, readout,
          shot: shotName, sliderValue: s.present ? s.value : null,
          ok: exactOk && readoutOk && sliderSynced && stageOk && geo.ok && hits.length > 0
            && variantOk && meterOk && linesOk && nonBlank && adapts,
        };
        visits.push(v);
        ledger.note("m7-zoom-pixels", v.ok,
          `${direction} ${target}%: achieved=${pct} method=${method} stage=${v.stage}(expected ${expectedStage} via ${scales.length} events) ` +
          `cards=${hits.length} geo(|dw|=${geo.worstW.toFixed(2)} |dh|=${geo.worstH.toFixed(2)}) ` +
          `variant3=${variantOk} meterRange=${meterOk} lines=${linesOk} ` +
          `nonBlank=${nonBlank} pixelDiff=${diffPct === null ? "first" : diffPct.toFixed(2)} ` +
          `readout=${readout} sliderRaw=${s.present ? s.value : "absent"} shot=${shotName} exact=${exactOk}`);
        return v;
      };

      // Descending pass from 100 (reset first), then ascending from 25.
      await anaPage.locator('[data-action="zoom-reset"]').click();
      await settle(anaPage, { timeoutMs: 8000 });
      for (const target of [...ZOOM_LEVELS].reverse()) {
        await visit(target, "down");
      }
      for (const target of ZOOM_LEVELS) {
        await visit(target, "up");
      }

      // ---- no-morph regression across the whole sweep (M6 disposition 5 /
      // F-matrix item 20): variant 3.0 everywhere + identical published
      // lines for every card visible at two consecutive levels.
      let morphOk = true;
      let morphDetail = "no consecutive common cards";
      for (let i = 1; i < visits.length; i += 1) {
        const a = visits[i - 1];
        const b = visits[i];
        const mapA = new Map(a.hits.map((h) => [h.id, h]));
        let common = 0;
        for (const h of b.hits) {
          const prev = mapA.get(h.id);
          if (!prev) continue;
          common += 1;
          const same = prev.variant === h.variant
            && JSON.stringify(prev.lines) === JSON.stringify(h.lines);
          if (!same) morphOk = false;
        }
        if (common > 0) morphDetail = `last pair common=${common} (a=${a.target} b=${b.target})`;
      }
      // Fixed geometry + baked lines STABILITY facts — NOT a "no morph"
      // directive (M7 adaptive detail supersedes the M6 disposition-5
      // framing per [M7-ADAPTIVE-ZOOM]); the hit rects and the baked text
      // lines are nevertheless stable across the sweep, and that is what is
      // measured here. Independent pixel forensics: followup later.
      const allVariant3 = visits.every((v) => v.hits.every((h) => h.variant === CARD_VARIANT));
      ledger.note("m7-zoom-pixels", morphOk && allVariant3,
        `stability: variant3-everywhere=${allVariant3} bakedLinesStable=${morphOk} ${morphDetail} ` +
        `(fixed 300x105 hit rects + stable baked lines across the sweep)`);

      // ---- rich activity unchanged >= 100%: meter presence + value + lines
      // identical for common measured cards between the 100% and 115%
      // visits. Fixture-dependent (stock carries NO measured non-canvas
      // runs); bounded pans search for measured cards when none is visible.
      const v100 = visits.find((v) => v.target === 100 && v.direction === "up")
        ?? visits.find((v) => v.target === 100);
      const v115 = visits.find((v) => v.target === 115);
      const meterCards = (v) => v.hits.filter((h) => h.meter !== null);
      let rich100 = meterCards(v100);
      if (fixtureIngested && rich100.length === 0) {
        // Bounded search: pan down through the window looking for measured
        // cards (real drag pan; max 2 pans, settled each).
        for (let p = 0; p < 2 && rich100.length === 0; p += 1) {
          await dragPanRows(anaPage, 6);
          await settle(anaPage, { timeoutMs: 4000 });
          const panHits = parseHits(await anaPage.evaluate(() => window.__dfHits));
          rich100 = panHits.filter((h) => h.meter !== null);
        }
        await anaPage.locator('[data-action="zoom-reset"]').click();
        await settle(anaPage, { timeoutMs: 6000 });
      }
      if (!fixtureIngested) {
        ledger.note("m7-zoom-pixels", false,
          "rich-activity-unchanged>=100%: fixture NOT ingested — stock carries no measured "
          + "non-canvas runs; the rich comparison is unconfirmable (fail-closed RED)");
      } else if (rich100.length === 0) {
        ledger.note("m7-zoom-pixels", false,
          "rich-activity-unchanged>=100%: no measured-run card visible after bounded pans — "
          + "unconfirmable in the bounded window (fail-closed RED)");
      } else {
        const map100 = new Map(rich100.map((h) => [h.id, h]));
        let compared = 0;
        let richOk = true;
        for (const h of meterCards(v115)) {
          const prev = map100.get(h.id);
          if (!prev) continue;
          compared += 1;
          if (prev.meter !== h.meter || JSON.stringify(prev.lines) !== JSON.stringify(h.lines)) {
            richOk = false;
          }
        }
        ledger.note("m7-zoom-pixels", compared > 0 && richOk,
          `rich>=100%: measuredCards@100=${rich100.length} commonWith115=${compared} unchanged=${richOk} ` +
          `(meter values + baked lines identical — real activity rich unchanged at >=100%)`);
      }

      // ---- adaptive detail bands: the PUBLISHED per-hit `detail` fields
      // (renderer.md §3.2.8) guarded against the EXACT INDEPENDENT ramps
      // (expectedAdaptiveDetail mirror — title 161..182, meta 225..249,
      // status 95..105, activity 249..300, stateMark slide 74..95, meter
      // column >= 6 CSS px). RED when nothing is published — never
      // fabricated, never a "no morph" directive.
      const detailProbe = await publishedDetailProbe(anaPage);
      if (detailProbe === null) {
        ledger.note("m7-zoom-pixels", false,
          "detail bands: __dfHits carries NO additive `detail` field on current sources — "
          + `ramp guards (title ${DETAIL_RAMPS.title.join("..")} / meta ${DETAIL_RAMPS.meta.join("..")} / `
          + `status ${DETAIL_RAMPS.status.join("..")} / activity ${DETAIL_RAMPS.activity.join("..")} / `
          + `stateMark slide ${DETAIL_RAMPS.stateMark.join("..")} / meterWidth >= ${METER_MIN_PX}px) `
          + "UNMEASURABLE until the renderer lands the publication (expected RED baseline; "
          + "independent pixels followup later)");
      } else {
        const alignedOk = detailProbe.entries.every((e) => e.aligned);
        ledger.note("m7-zoom-pixels", alignedOk,
          `detail field alignment (both name families agree where both published): `
          + `${detailProbe.entries.length} entries aligned=${alignedOk}`);
        for (const v of visits) {
          const scale = Number.isFinite(v.scale) ? v.scale : 1;
          let rampOk = true;
          let markOk = true;
          let meterBandOk = true;
          let worstRamp = 0;
          let worstMark = 0;
          for (const d of v.details) {
            const w = Number.isFinite(d.w) ? d.w : CARD_WORLD_WIDTH * scale;
            const h = Number.isFinite(d.h) ? d.h : CARD_WORLD_HEIGHT * scale;
            const exp = expectedAdaptiveDetail(w, h);
            if (!exp) { rampOk = false; continue; }
            const pairs = [
              ["title", d.title, exp.title],
              ["meta", d.meta, exp.meta],
              ["status", d.status, exp.status],
              ["activity", d.activity, exp.activity],
            ];
            for (const [, got, want] of pairs) {
              if (got === null || Math.abs(got - want) > DETAIL_TOL) rampOk = false;
              worstRamp = Math.max(worstRamp, got === null ? 9 : Math.abs(got - want));
            }
            if (d.stateMark !== null) {
              worstMark = Math.max(worstMark, Math.abs(d.stateMark - exp.xmark));
              if (worstMark > DETAIL_GEOM_TOL_PX) markOk = false;
            } else {
              markOk = false;
            }
            // meter column: >= 6 CSS px whenever a meter is present on the hit.
            const hitMeter = v.hits.find((x) => x.id === d.id);
            if (hitMeter && hitMeter.meter !== null
              && (d.meterPx === null || d.meterPx < METER_MIN_PX)) meterBandOk = false;
          }
          ledger.note("m7-zoom-pixels", rampOk && markOk && meterBandOk && v.details.length > 0,
            `${v.direction} ${v.target}%: rampGuards(title/meta/status/activity vs independent `
            + `smoothsteps)=${rampOk} stateMarkSlide=${markOk} meterMinPx>=${METER_MIN_PX}=${meterBandOk} `
            + `entries=${v.details.length} worstRamp=${worstRamp.toFixed(3)} worstMarkPx=${worstMark.toFixed(2)}`);
        }
      }

      // ---- unknown/known status shape on the mounted rows ("where
      // available"): vocabulary membership everywhere; the three EXACT stock
      // labels when mounted; aggregate rows carry NO status.
      const rows = await rowStatuses(anaPage);
      const vocabOk = rows.every((r) => r.status === "" || STATUS_VOCAB.includes(r.status));
      const stockSeen = {};
      let stockExactOk = true;
      for (const [nodeId, label] of Object.entries(STOCK_LABELS)) {
        const row = rows.find((r) => r.id === nodeId);
        if (row) {
          stockSeen[nodeId] = row.status;
          if (row.status !== label) stockExactOk = false;
        }
      }
      ledger.note("m7-zoom-pixels", vocabOk && stockExactOk,
        `status shape: rows=${rows.length} vocabOk=${vocabOk} stockExact=${stockExactOk} seen=${clip(JSON.stringify(stockSeen))} ` +
        `(unknown stays "Not reported"; settled->Finished; failed->Failed — M6 disposition 1)`);

      // ---- pick survival at 115%: REAL click on a visible card centre
      // selects THAT card (pick not lost through the zoom phases).
      const v115b = visits[visits.length - 1]; // the last visit is 115 (up)
      await anaPage.locator('[data-action="zoom-reset"]').click();
      await settle(anaPage, { timeoutMs: 6000 });
      // Re-approach 115 for the pick test (bounded).
      await seekPctWheel(anaPage, 115, { budgetSteps: 12 });
      const box = await canvasBox(anaPage);
      const hitsNow = parseHits(await anaPage.evaluate(() => window.__dfHits));
      const centers = visibleHitCenters(hitsNow, box.width, box.height, 1);
      if (box && centers.length > 0) {
        const { hit, cx, cy } = centers[0];
        await anaPage.mouse.click(box.left + cx, box.top + cy);
        const sel = await boundedWait(async () => {
          const ids = await selectionIds(anaPage);
          return ids.includes(hit.id) ? ids : false;
        }, `click picks card ${hit.id}`, { timeoutMs: 8000 });
        ledger.note("m7-zoom-pixels", sel.ok,
          `pick@115%: clicked visible card ${hit.id} selected=${sel.ok} (${clip(JSON.stringify(sel.ok ? sel.value : []))})`);
      } else {
        ledger.note("m7-zoom-pixels", false,
          `pick@115%: no visible hit centre to click (box=${!!box} centers=${centers.length})`);
      }
      void v115b;
    } catch (err) {
      ledger.note("m7-zoom-pixels", false, `phase fault: ${clip(err?.message ?? err)}`);
      await shot(anaPage, "pixels-fault").catch(() => {});
    }

    // =====================================================================
    // PHASE 4 — m7-zoom-reverse: reversible RAPID REVERSALS driven between
    // KNOWN TARGET PAIRS (baseline fix: the discrete ladder is NOT
    // reversible via arbitrary click sequences — m6SnapScale is
    // path-dependent off-ladder), reset returns to EXACT identity, and the
    // selection/pick/inspector context survive the whole burst.
    // =====================================================================
    try {
      await anaPage.locator('[data-action="zoom-reset"]').click();
      const start = await settle(anaPage, { timeoutMs: 8000 });
      const selBefore = await selectionIds(anaPage);
      const inspBefore = await inspectorContext(anaPage);

      const pctOf = (c) => (c.ok && c.cam && Number.isFinite(c.cam.scale) ? c.cam.scale * 100 : null);

      // (1) KNOWN ladder pair 100 <-> 115 (snapTo, top-left anchored, EXACT
      // ladder steps): in -> 115, out -> 100, each step verified against
      // its KNOWN target.
      await anaPage.locator('[data-action="zoom-in"]').click();
      const ladderIn = await settle(anaPage, { timeoutMs: 6000 });
      const ladderInPct = pctOf(ladderIn);
      const ladderInOk = ladderInPct !== null && Math.abs(ladderInPct - 115) < 1e-6;
      await anaPage.locator('[data-action="zoom-out"]').click();
      const ladderOut = await settle(anaPage, { timeoutMs: 6000 });
      const ladderOutPct = pctOf(ladderOut);
      const ladderOutOk = ladderOutPct !== null && Math.abs(ladderOutPct - 100) < 1e-6;
      ledger.note("m7-zoom-reverse", ladderInOk && ladderOutOk,
        `known ladder pair: 100->in ${ladderInPct === null ? "?" : ladderInPct.toFixed(4)} (115 exact=${ladderInOk}) ` +
        `->out ${ladderOutPct === null ? "?" : ladderOutPct.toFixed(4)} (100 exact=${ladderOutOk})`);

      // (2) RAPID burst over the SAME known pair — NO settling between
      // clicks (60ms waits, real events mid-flight); the snap ladder is
      // deterministic per click, so the net-zero pair (in,out,in,out) must
      // land on the KNOWN start target 100.
      for (let i = 0; i < 4; i += 1) {
        await anaPage.locator(i % 2 === 0 ? '[data-action="zoom-in"]' : '[data-action="zoom-out"]').click();
        await anaPage.waitForTimeout(60);
      }
      const burstCam = await settle(anaPage, { timeoutMs: 10000 });
      const burstPct = pctOf(burstCam);
      const burstOk = burstPct !== null && Math.abs(burstPct - 100) < 1e-6;

      // (3) KNOWN wheel pair at the SAME focus (region centre): ctrl-wheel
      // in then out with no settle between — the multiplicative inverse
      // returns to the start scale (2% margin for float drift).
      await wheelAt(anaPage, 0, -100, { ctrl: true });
      await wheelAt(anaPage, 0, 100, { ctrl: true });
      const wheelCam = await settle(anaPage, { timeoutMs: 8000 });
      const wheelPct = pctOf(wheelCam);
      const startScale = start.ok && start.cam && Number.isFinite(start.cam.scale) ? start.cam.scale : 1;
      const wheelSym = wheelCam.ok && Number.isFinite(wheelCam.cam.scale)
        && Math.abs(wheelCam.cam.scale - startScale) / startScale <= 0.02;

      // (4) KNOWN keyboard pair: + (x1.25 centred) then 0 (identity reset)
      // — exact identity. Focus the REAL graph surface (canvas when
      // tabbable, else the region — the ForestCameraInput listener host).
      await anaPage.evaluate(() => {
        const region = document.querySelector('[data-region="progressive"]');
        const canvas = region ? region.querySelector("canvas") : null;
        if (canvas && canvas.tabIndex >= 0) canvas.focus();
        else if (region) region.focus();
      });
      await anaPage.keyboard.press("+");
      await anaPage.waitForTimeout(120);
      await anaPage.keyboard.press("0");
      const keyCam = await settle(anaPage, { timeoutMs: 8000 });
      const keyExact = keyCam.ok && keyCam.cam !== null
        && Math.abs((keyCam.cam.scale ?? 0) - 1) < 1e-6
        && Math.abs(keyCam.cam.offsetX ?? 99) < 1e-6
        && Math.abs(keyCam.cam.offsetY ?? 99) < 1e-6;

      // Reset to EXACT identity after the burst (REAL reset control).
      await anaPage.locator('[data-action="zoom-reset"]').click();
      const resetCam = await settle(anaPage, { timeoutMs: 10000 });
      const identityExact = resetCam.ok && resetCam.cam !== null
        && Math.abs((resetCam.cam.scale ?? 0) - 1) < 1e-6
        && Math.abs(resetCam.cam.offsetX ?? 99) < 1e-6
        && Math.abs(resetCam.cam.offsetY ?? 99) < 1e-6;

      // Selection / pick / context survival.
      const selAfter = await selectionIds(anaPage);
      const selAlive = selBefore.length > 0 && selAfter.includes(selBefore[0]);
      const inspAfter = await inspectorContext(anaPage);
      const ctxAlive = inspBefore && inspAfter
        && inspBefore.heading === inspAfter.heading;
      // Hits still published (pick surface intact) after the burst.
      const hitsAfter = parseHits(await anaPage.evaluate(() => window.__dfHits));
      const hitsAlive = hitsAfter.length > 0;
      // No stuck camera: every settle above CONVERGED (settle() would have
      // thrown inside the bounded waits); assert convergence facts.
      const settled = ladderOut.ok && burstCam.ok && wheelCam.ok && keyCam.ok && resetCam.ok;

      ledger.note("m7-zoom-reverse",
        ladderInOk && ladderOutOk && burstOk && wheelSym && keyExact && identityExact
        && selAlive && ctxAlive && hitsAlive && settled,
        `known-pair reversals: ladder 100->115->100 exact=${ladderInOk && ladderOutOk} ` +
        `rapidBurst(in,out,in,out no settle) ->${burstPct === null ? "?" : burstPct.toFixed(2)} netZero100=${burstOk} ` +
        `wheelSym(in+out same focus) ->${wheelPct === null ? "?" : wheelPct.toFixed(2)} within2pct=${wheelSym} ` +
        `keyboard(+ then 0) identityExact=${keyExact} resetIdentity=${identityExact} ` +
        `selectionAlive=${selAlive} (${clip(JSON.stringify(selAfter))}) ` +
        `inspectorContextAlive=${ctxAlive} hitsPublished=${hitsAlive} allSettled=${settled}`);
      await shot(anaPage, "reverse-end");
    } catch (err) {
      ledger.note("m7-zoom-reverse", false, `phase fault: ${clip(err?.message ?? err)}`);
      await shot(anaPage, "reverse-fault").catch(() => {});
    }

    // =====================================================================
    // PHASE 5 — m7-zoom-bounds: the CLAMPED range (Camera 0.05..8.0 ==
    // 5..800%), overshoot attempts stay clamped, bounded STAGES (the
    // published-settle simulation of the REAL event sequence), the HONEST
    // CLUSTER at the aggregate stage (no invented status/meter/badge), and
    // fail-closed health throughout.
    // =====================================================================
    try {
      const slider = await sliderProbe(anaPage);
      const sliderPresent = slider.present && slider.visible;
      const boundsPreCam = await cameraRead(anaPage);
      const boundsPreStage = boundsPreCam?.stage ?? "full";

      // --- FLOOR: to 5% (slider Home when present — ONE event; else bounded
      // zoom-out clicks on the existing ladder 100->85->70->55->40->25->10->5).
      // The camera-scale sequence each REAL event produced is collected for
      // the published-stage simulation.
      let floorScales = [];
      if (sliderPresent) {
        const geo = await sliderGeo(anaPage);
        const y = slider.rect.y + slider.rect.h / 2;
        await anaPage.mouse.move(sliderXForRaw(geo, geo.value), y);
        await anaPage.mouse.down();
        await anaPage.mouse.up();
        await anaPage.keyboard.press("Home"); // ONE keyboard event -> raw 0 -> 0.05
        floorScales = [CAMERA_MIN_SCALE];
      } else {
        let clicks = 0;
        for (;;) {
          const c = await settle(anaPage, { timeoutMs: 4000 });
          const pct = c.ok ? Math.round((c.cam.scale ?? 1) * 100) : 0;
          if (pct <= 5 || clicks >= 10) break;
          await anaPage.locator('[data-action="zoom-out"]').click();
          await anaPage.waitForTimeout(120);
          clicks += 1;
          const after = await settle(anaPage, { timeoutMs: 4000 });
          if (after.ok) floorScales.push(after.cam.scale ?? 1);
        }
      }
      const floorCam = await settle(anaPage, { timeoutMs: 8000 });
      const floorScale = floorCam.ok ? floorCam.cam.scale : null;
      const floorExact = floorScale !== null && Math.abs(floorScale - CAMERA_MIN_SCALE) < 1e-6;
      // settle() shape: {ok:true, cam} — the stage rides cam.stage.
      const floorStage = floorCam.ok && floorCam.cam ? floorCam.cam.stage : null;
      const floorExpectedStage = foldStage(floorScales, boundsPreStage);
      const floorStageOk = floorStage === floorExpectedStage;
      ledger.note("m7-zoom-bounds", floorExact && floorStageOk,
        `floor: scale=${floorScale} (Camera.MinScale=${CAMERA_MIN_SCALE} exact=${floorExact}) ` +
        `stage=${floorStage} expected=${floorExpectedStage} via ${floorScales.length} events ok=${floorStageOk}`);

      // Overshoot at the floor: extra real zoom-out attempts stay clamped.
      for (let i = 0; i < 3; i += 1) {
        await anaPage.locator('[data-action="zoom-out"]').click();
      }
      await wheelAt(anaPage, 0, 400, { ctrl: true });
      await wheelAt(anaPage, 0, 400, { ctrl: true });
      const overFloor = await settle(anaPage, { timeoutMs: 6000 });
      const floorHeld = overFloor.ok && Math.abs((overFloor.cam.scale ?? 0) - CAMERA_MIN_SCALE) < 1e-6;
      ledger.note("m7-zoom-bounds", floorHeld,
        `overshoot at floor: scale stays ${overFloor.ok ? overFloor.cam.scale : "?"} == ${CAMERA_MIN_SCALE} held=${floorHeld}`);

      // --- HONEST CLUSTER at the aggregate stage (scale 0.05 < 0.22):
      // GL cards state the cluster honestly (no status, no meter, no run
      // time); DOM aggregate rows say DESCENDANTS with NO status text.
      const hitsAgg = parseHits(await anaPage.evaluate(() => window.__dfHits));
      const glClusterOk = hitsAgg.length > 0 && hitsAgg.every((h) =>
        Array.isArray(h.lines) && h.lines.length >= 1
        && /^Cluster · \d+ descendants$/.test(h.lines[0] ?? "")
        && (h.lines[1] ?? "") === "Zoom in to inspect the cluster"
        && h.meter === null);
      const rowsAgg = await rowStatuses(anaPage);
      const domClusterRows = rowsAgg.filter((r) => r.aggregateRuns !== "");
      const domClusterOk = domClusterRows.length > 0 && domClusterRows.every((r) =>
        r.status === ""
        && /^\d+ descendants$/.test(r.aggregateText)
        && /^Cluster with \d+ descendants/.test(r.heading));
      ledger.note("m7-zoom-bounds", glClusterOk && domClusterOk,
        `honest cluster@5%: glCards=${hitsAgg.length} glClusterOk=${glClusterOk} ` +
        `domAggregateRows=${domClusterRows.length} domClusterOk=${domClusterOk} ` +
        `(no invented status/meter/badge — M6 disposition 5 re-asserted at the bounded stage)`);
      await shot(anaPage, "bounds-aggregate-5pct");

      // --- CEILING: to 800% (slider End when present — re-focus the slider
      // with a REAL thumb click first (the floor overshoot clicked buttons,
      // which moved focus); ONE event; else the adaptive wheel for the
      // bounded ascent). The stage is checked against the published-settle
      // simulation of the REAL event sequence.
      let ceilScales = [];
      let ceilPreStage = (await cameraRead(anaPage))?.stage ?? boundsPreStage;
      if (sliderPresent) {
        const geo = await sliderGeo(anaPage);
        const y = slider.rect.y + slider.rect.h / 2;
        await anaPage.mouse.move(sliderXForRaw(geo, geo.value), y);
        await anaPage.mouse.down();
        await anaPage.mouse.up();
        await anaPage.keyboard.press("End"); // ONE keyboard event -> raw 1000 -> 8.0
        ceilScales = [CAMERA_MAX_SCALE];
      } else {
        const seek = await seekPctWheel(anaPage, 800, { budgetSteps: 12 });
        ceilScales = seek.scales;
      }
      // [combined-r1 fix] The ceiling read must NOT be a premature PRE-LIVE
      // snapshot: await the ws-applied live full stage+viewport with a
      // NONEMPTY generation and FINITE window origin/worldTop BEFORE the
      // measurement. The immediate ceiling gate itself (exact scale,
      // published stage, ceilGeo.ok over the 300x105 design) is PRESERVED
      // on the fresh post-applied read.
      const ceilApplied = await waitAppliedLive(anaPage, { expectStage: "full" });
      const ceilWf = await windowFacts(anaPage);
      const ceilAppliedOk = ceilApplied.ok
        && (ceilWf?.generation ?? "").length > 0
        && Number.isFinite(ceilWf?.windowOriginY) && Number.isFinite(ceilWf?.worldTop);
      ledger.note("m7-zoom-bounds", ceilAppliedOk,
        `End applied before ceiling read: ${ceilAppliedOk
          ? `live gen="${ceilWf?.generation}" winOriginY=${ceilWf?.windowOriginY} worldTop=${ceilWf?.worldTop}`
          : (ceilApplied.ok
            ? `unapplied facts: gen="${ceilWf?.generation ?? "?"}" winOriginY=${ceilWf?.windowOriginY} worldTop=${ceilWf?.worldTop}`
            : ceilApplied.error)}`);
      const ceilCam = await settle(anaPage, { timeoutMs: 8000 });
      const ceilScale = ceilCam.ok ? ceilCam.cam.scale : null;
      const ceilExact = ceilScale !== null && Math.abs(ceilScale - CAMERA_MAX_SCALE) < 1e-6;
      // settle() shape: {ok:true, cam} — the stage rides cam.stage.
      const ceilStage = ceilCam.ok && ceilCam.cam ? ceilCam.cam.stage : null;
      const ceilExpectedStage = foldStage(ceilScales, ceilPreStage);
      const ceilStageOk = ceilStage === ceilExpectedStage;
      const ceilGeo = cardGeometryReport(
        parseHits(await anaPage.evaluate(() => window.__dfHits)), ceilScale ?? 1);
      ledger.note("m7-zoom-bounds", ceilExact && ceilStageOk && ceilGeo.ok,
        `ceiling: scale=${ceilScale} (Camera.MaxScale=${CAMERA_MAX_SCALE} exact=${ceilExact}) ` +
        `stage=${ceilStage} expected=${ceilExpectedStage} via ${ceilScales.length} events ok=${ceilStageOk} ` +
        `cards@800%=${ceilGeo.count} geoOk=${ceilGeo.ok} (fixed 300x105 world design holds at the clamp)`);

      // [combined-r1] cards@800% == 0: the CENTRED End zoom can project an
      // EMPTY world area. Prove that honestly (visible world rect from the
      // settled camera vs the identity-captured known card world rects).
      // Product issues are REPORTED in the facts, never masked: if cards
      // INTERSECT the visible area but publish no hits, that is a fail.
      const boxC = await canvasBox(anaPage);
      if ((ceilGeo.count ?? 0) === 0) {
        const v0 = ceilCam.ok && boxC ? cameraWorldAt(ceilCam.cam, 0, 0) : null;
        const v1 = ceilCam.ok && boxC ? cameraWorldAt(ceilCam.cam, boxC.width, boxC.height) : null;
        const hitKnown = v0 && v1 ? knownCards.filter((k) =>
          k.x0 < v1.x && k.x1 > v0.x && k.y0 < v1.y && k.y1 > v0.y) : [];
        const emptyProven = !!v0 && !!v1 && knownCards.length > 0 && hitKnown.length === 0;
        ledger.note("m7-zoom-bounds", emptyProven,
          `empty-area proof@800%: visible world rect ` +
          `[${v0 ? `${v0.x.toFixed(0)},${v0.y.toFixed(0)}` : "?"}..${v1 ? `${v1.x.toFixed(0)},${v1.y.toFixed(0)}` : "?"}] ` +
          `vs ${knownCards.length} known card world rects — intersecting=${hitKnown.length} emptyProven=${emptyProven}` +
          (hitKnown.length > 0
            ? " PRODUCT ISSUE (report to coordinator): cards EXIST in the visible world area but publish no hits"
            : ""));
        await shot(anaPage, "bounds-800-centered");
      }

      // [combined-r1 fix] At 800% the pan requirement is UNCONDITIONAL —
      // whether initially empty or not: a REAL wheel pan (no ctrl = PAN;
      // ForestCameraInput panBy(target, -deltaX, -deltaY), so to move
      // content by S screen px the wheel delta is -S; axes x<->deltaX,
      // y<->deltaY) to the SELECTED known card, then require real card
      // hits, accurate 300x105 geometry, panApplied.ok, ACTUAL scale 8
      // (Camera.MaxScale exact) and the CORRECT target id. The loop
      // re-derives the delta from the LIVE camera each bounded step (no
      // blind accumulation, no random clicks, no re-measure-away).
      const target = pickedId
        ? (knownCards.find((k) => k.id === pickedId) ?? null)
        : (knownCards[0] ?? null);
      if (!target || !ceilCam.ok || !boxC) {
        ledger.note("m7-zoom-bounds", false,
          `wheel-pan@800%: selected known card target unavailable (pickedId=${pickedId ?? "none"} ` +
          `knownCards=${knownCards.length} cam=${ceilCam.ok} box=${!!boxC}) — REQUIRED at 800%`);
      } else {
        const tcx = (target.x0 + target.x1) / 2;
        const tcy = (target.y0 + target.y1) / 2;
        let cur = cameraScreenOf(ceilCam.cam, tcx, tcy);
        const wx = boxC.left + boxC.width / 2;
        const wy = boxC.top + boxC.height / 2;
        for (let step = 0; step < 3 && cur; step += 1) {
          const dx = boxC.width / 2 - cur.x;
          const dy = boxC.height / 2 - cur.y;
          if (Math.hypot(dx, dy) <= 2) break;
          await wheelAt(anaPage, -dx, -dy, { x: wx, y: wy });
          const c2 = await settle(anaPage, { timeoutMs: 5000 });
          if (!c2.ok) break;
          cur = cameraScreenOf(c2.cam, tcx, tcy);
        }
        const panCam = await settle(anaPage, { timeoutMs: 8000 });
        const panApplied = await waitAppliedLive(anaPage, { expectStage: "full" });
        const panHits = parseHits(await anaPage.evaluate(() => window.__dfHits));
        const panGeo = cardGeometryReport(panHits, panCam.ok ? (panCam.cam.scale ?? 1) : 1);
        const targetVisible = panHits.some((h) => h.id === target.id);
        const panScaleExact = panCam.ok
          && Math.abs((panCam.cam.scale ?? 0) - CAMERA_MAX_SCALE) < 1e-6;
        const panScreen = panCam.ok && cur ? cameraScreenOf(panCam.cam, tcx, tcy) : null;
        const centeredDelta = panScreen
          ? Math.hypot(panScreen.x - boxC.width / 2, panScreen.y - boxC.height / 2) : null;
        ledger.note("m7-zoom-bounds",
          panHits.length > 0 && panGeo.ok && targetVisible && panApplied.ok && panScaleExact,
          `wheel-pan@800% to ${target.id}: realCardHits=${panHits.length} targetVisible=${targetVisible} ` +
          `centeredDeltaPx=${centeredDelta === null ? "?" : centeredDelta.toFixed(1)} geoOk=${panGeo.ok} ` +
          `scale=${panCam.ok ? panCam.cam.scale : "?"} actualScale8=${panScaleExact} applied=${panApplied.ok} ` +
          `(REAL wheel pan panBy semantics; no clicks, no random probes)`);
        ledger.note("m7-zoom-bounds", true,
          await transitionEvidence(anaPage, panCam, "bounds/after-wheel-pan"));
        await shot(anaPage, "bounds-800-panned");
      }

      // Overshoot at the ceiling: extra real zoom-in attempts stay clamped.
      for (let i = 0; i < 3; i += 1) {
        await anaPage.locator('[data-action="zoom-in"]').click();
      }
      await wheelAt(anaPage, 0, -400, { ctrl: true });
      const overCeil = await settle(anaPage, { timeoutMs: 6000 });
      const ceilHeld = overCeil.ok && Math.abs((overCeil.cam.scale ?? 0) - CAMERA_MAX_SCALE) < 1e-6;
      ledger.note("m7-zoom-bounds", ceilHeld,
        `overshoot at ceiling: scale stays ${overCeil.ok ? overCeil.cam.scale : "?"} == ${CAMERA_MAX_SCALE} held=${ceilHeld}`);

      // Reset back to identity; health after the bounds phase.
      // [combined-r1 fix] After bounds TOO: await the ws-applied live full
      // stage+viewport, then verify the NORMAL camera is restored (EXACT
      // identity: scale AND offsets), the EXACT selected id and the ORIGINAL
      // card placement (<=2 CSS px vs the identity reference). No reselect,
      // no masking.
      await anaPage.locator('[data-action="zoom-reset"]').click();
      const resetApplied = await waitAppliedLive(anaPage, { expectStage: "full" });
      const resetCam = await settle(anaPage, { timeoutMs: 8000 });
      const backExact = resetCam.ok
        && Math.abs((resetCam.cam.scale ?? 0) - 1) < 1e-6
        && Math.abs(resetCam.cam.offsetX ?? 99) < 1e-6
        && Math.abs(resetCam.cam.offsetY ?? 99) < 1e-6;
      const selBack = await selectionIds(anaPage);
      const backHits = parseHits(await anaPage.evaluate(() => window.__dfHits));
      const backHit = pickedId ? (backHits.find((h) => h.id === pickedId) ?? null) : null;
      const backPlacement = anchorHit0 && backHit
        ? Math.max(Math.abs((backHit.x ?? 0) - (anchorHit0.x ?? 0)),
          Math.abs((backHit.y ?? 0) - (anchorHit0.y ?? 0)))
        : null;
      const backSelOk = pickedId !== null && selBack.includes(pickedId);
      const backPlaceOk = backPlacement !== null && backPlacement <= 2;
      const conn = await connectionFacts(anaPage);
      ledger.note("m7-zoom-bounds", resetApplied.ok && backExact && backSelOk && backPlaceOk && connectionHealthy(conn),
        `post-bounds: identity(scale+offsets)=${backExact} applied=${resetApplied.ok} ` +
        `selected=${clip(JSON.stringify(selBack), 120)} sameId=${backSelOk} anchor=${pickedId ?? "none"} ` +
        `placementDeltaPx=${backPlacement === null ? "?" : backPlacement.toFixed(2)} (<=2 required; NO reselect/masking) ` +
        `connection=${clip(JSON.stringify(conn))} healthy=${connectionHealthy(conn)}`);
      ledger.note("m7-zoom-bounds", true,
        await transitionEvidence(anaPage, resetCam, "bounds/after-reset"));
    } catch (err) {
      ledger.note("m7-zoom-bounds", false, `phase fault: ${clip(err?.message ?? err)}`);
      await shot(anaPage, "bounds-fault").catch(() => {});
    }

    // =====================================================================
    // PHASE 6 — m7-zoom-mobile: 390x844 coarse-pointer context (M6 mobile
    // convention), REAL two-finger CDP pinch (motion.mjs discipline), pinch
    // midpoint anchor <= 2 CSS px, mobile clamp bounds, slider sync where
    // the control exists, no horizontal overflow, fail-closed health.
    // =====================================================================
    try {
      const cookie = await loginCookie(server, "ana");
      const mctx = await browser.newContext({
        viewport: { width: 390, height: 844 },
        deviceScaleFactor: 1,
        reducedMotion: "reduce",
        isMobile: true,
        hasTouch: true,
      });
      contexts.push(mctx);
      await mctx.addCookies([{
        name: cookie.name,
        value: cookie.value,
        domain: "127.0.0.1",
        path: "/dark-forest/",
        httpOnly: true,
        sameSite: "Strict",
        expires: -1,
      }]);
      mobilePage = await openM2App(mctx, server, { timeoutMs: 20000 });
      // Close the List through the REAL toggle + wait for the graph surface
      // before any pinch measurement (same blocking discipline as desktop).
      await closeListAndAwaitGraph(mobilePage);

      // Mobile 390x844 GRAPH screenshot BEFORE any pinch + the measured
      // canvas-top / viewport geometry (m7-zoom-mobile evidence).
      const mGraphShot = await shot(mobilePage, "mobile-graph-390x844");
      const mViewport = await mobilePage.evaluate(() => {
        const canvas = document.querySelector('[data-region="progressive"] canvas');
        const r = canvas ? canvas.getBoundingClientRect() : null;
        return {
          innerWidth: window.innerWidth,
          innerHeight: window.innerHeight,
          devicePixelRatio: window.devicePixelRatio,
          canvasFound: !!canvas,
          canvasTop: r ? r.top : null,
          canvasLeft: r ? r.left : null,
          canvasWidth: r ? r.width : null,
          canvasHeight: r ? r.height : null,
        };
      });
      ledger.note("m7-zoom-mobile", mViewport.canvasFound,
        `mobile 390x844 graph BEFORE pinch: shot=${mGraphShot} ` +
        `viewport=${mViewport.innerWidth}x${mViewport.innerHeight} dpr=${mViewport.devicePixelRatio} ` +
        `canvasTop=${mViewport.canvasTop} canvasRect=(left=${mViewport.canvasLeft} top=${mViewport.canvasTop} ` +
        `${mViewport.canvasWidth}x${mViewport.canvasHeight}) found=${mViewport.canvasFound}`);

      // r2 followup layout assertions (owner: display:contents on the zoom
      // group flows row 3 onto ONE row; r2 measured graph top 339, details
      // orphan y155, +/- y203): graph top <= 320, the details toggle shares
      // the y row with the +/- controls, the slider keeps its available
      // width (>=120 — the mobile min-inline-size), input padding is zero;
      // the percent box geometry is RECORDED as measured.
      const mLayout = await mobilePage.evaluate(() => {
        const rect = (sel) => {
          const el = document.querySelector(sel);
          if (!el) return null;
          const r = el.getBoundingClientRect();
          return { x: r.x, y: r.y, w: r.width, h: r.height, cy: r.y + r.height / 2 };
        };
        const slider = document.querySelector('input[data-action="zoom-slider"]');
        // r3 fix: getComputedStyle(slider) ITSELF — the .padding shorthand
        // is a STRING with no paddingTop member (the old pad.paddingTop was
        // undefined -> parseFloat NaN).
        const pad = slider ? getComputedStyle(slider) : null;
        return {
          details: rect('[data-action="toggle-details"]'),
          zoomIn: rect('[data-action="zoom-in"]'),
          zoomOut: rect('[data-action="zoom-out"]'),
          zoomReset: rect('[data-action="zoom-reset"]'),
          percent: rect("#zoom-level"),
          slider: slider ? {
            w: slider.getBoundingClientRect().width,
            paddingTop: pad ? parseFloat(pad.paddingTop) : null,
            paddingRight: pad ? parseFloat(pad.paddingRight) : null,
            paddingBottom: pad ? parseFloat(pad.paddingBottom) : null,
            paddingLeft: pad ? parseFloat(pad.paddingLeft) : null,
          } : null,
        };
      });
      const rowShared = !!(mLayout.details && mLayout.zoomIn && mLayout.zoomOut
        && Math.abs(mLayout.details.cy - mLayout.zoomIn.cy) <= 10
        && Math.abs(mLayout.details.cy - mLayout.zoomOut.cy) <= 10);
      const layoutOk = mViewport.canvasTop !== null && mViewport.canvasTop <= 320
        && rowShared
        && mLayout.slider !== null && mLayout.slider.w >= 120
        && mLayout.slider.paddingTop === 0 && mLayout.slider.paddingRight === 0
        && mLayout.slider.paddingBottom === 0 && mLayout.slider.paddingLeft === 0
        && mLayout.percent !== null;
      ledger.note("m7-zoom-mobile", layoutOk,
        `r2 layout: graphTop=${mViewport.canvasTop} (<=320) detailsShareRow=${rowShared} ` +
        `detailsCy=${mLayout.details ? mLayout.details.cy.toFixed(1) : "?"} ` +
        `zoomInCy=${mLayout.zoomIn ? mLayout.zoomIn.cy.toFixed(1) : "?"} ` +
        `zoomOutCy=${mLayout.zoomOut ? mLayout.zoomOut.cy.toFixed(1) : "?"} ` +
        `sliderW=${mLayout.slider ? mLayout.slider.w.toFixed(1) : "?"} (>=120) ` +
        `inputPadding=${mLayout.slider ? [mLayout.slider.paddingTop, mLayout.slider.paddingRight, mLayout.slider.paddingBottom, mLayout.slider.paddingLeft].join(",") : "?"} (zero) ` +
        `percentBox=${mLayout.percent ? `x=${mLayout.percent.x.toFixed(1)} y=${mLayout.percent.y.toFixed(1)} ${mLayout.percent.w.toFixed(1)}x${mLayout.percent.h.toFixed(1)}` : "absent"}`);

      // Phone shots at 65% and 100% (r2 followup evidence).
      const m65Seek = await seekPctWheel(mobilePage, 65, { budgetSteps: 12 });
      const m65Shot = await shot(mobilePage, "mobile-65");
      await mobilePage.locator('[data-action="zoom-reset"]').click();
      await settle(mobilePage, { timeoutMs: 6000 });
      const m100Shot = await shot(mobilePage, "mobile-100");
      const mShotsOk = m65Seek.achieved === 65
        && /^m7z-\d+-mobile-65\.png$/.test(String(m65Shot))
        && /^m7z-\d+-mobile-100\.png$/.test(String(m100Shot));
      ledger.note("m7-zoom-mobile", mShotsOk,
        `phone shots: 65% achieved=${m65Seek.achieved} shot=${m65Shot} 100% shot=${m100Shot} ok=${mShotsOk}`);

      const mBox = await canvasBox(mobilePage);
      const cdp = await mctx.newCDPSession(mobilePage);
      await enableTouch(cdp);
      const mid = mBox
        ? { x: mBox.left + mBox.width / 2, y: mBox.top + mBox.height * 0.55 }
        : { x: 195, y: 400 };

      // POINTERCANCEL release discipline (r3 fix): drive a REAL
      // touchStart/touchMove on the slider thumb toward the mid precision
      // band (raw 500 == 75%, track centre) — ASSERT the gesture REALLY
      // moves the thumb and the camera AGREES before touchCancel — then
      // touchCancel. The drag must NOT go stale: REAL Reset -> EXACT
      // camera->thumb sync, and REAL keyboard focus + arrows still ride the
      // slider after the cancel. Fail-closed throughout; no workarounds.
      const pcSlider0 = await sliderProbe(mobilePage);
      const pcGeo = await sliderGeo(mobilePage);
      let pcOk = false;
      let pcFacts = "mobile slider ABSENT — pointerCancel sync contract UNMET (expected RED baseline)";
      if (pcSlider0.present && pcGeo) {
        const ty = pcSlider0.rect.y + pcSlider0.rect.h / 2;
        const thumbX = sliderXForRaw(pcGeo, pcGeo.value);
        const midX = sliderXForRaw(pcGeo, 500); // raw 500 == 75% (mid band)
        await cdp.send("Input.dispatchTouchEvent", {
          type: "touchStart", touchPoints: [{ x: thumbX, y: ty, id: 1 }],
        });
        await cdp.send("Input.dispatchTouchEvent", {
          type: "touchMove", touchPoints: [{ x: midX, y: ty, id: 1 }],
        });
        await mobilePage.waitForTimeout(80);
        // ASSERT the drag really moved the thumb and the camera AGREES
        // (zoomToScale direct snap: camera === rawToPercent(value)) BEFORE
        // the cancel — a dead gesture is a fail-closed fact.
        const pcMid = await sliderProbe(mobilePage);
        const pcMidCam = await settle(mobilePage, { timeoutMs: 2000 });
        const midMoved = pcMid.present && pcMid.value !== pcGeo.value;
        const midPct = pcMid.present ? rawToPercent(pcMid.value) : null;
        const midCamPct = pcMidCam.ok && pcMidCam.cam && Number.isFinite(pcMidCam.cam.scale)
          ? pcMidCam.cam.scale * 100 : null;
        const midAgree = midPct !== null && midCamPct !== null
          && Math.abs(midCamPct - midPct) <= 0.05;
        await cdp.send("Input.dispatchTouchEvent", { type: "touchCancel", touchPoints: [] });
        await mobilePage.waitForTimeout(150);
        // REAL Reset -> identity; camera->thumb sync EXACT (no stale drag).
        await mobilePage.locator('[data-action="zoom-reset"]').click();
        const pcCam = await settle(mobilePage, { timeoutMs: 8000 });
        const pcAfter = await sliderProbe(mobilePage);
        const syncExact = sliderSyncedWith(pcAfter, pcCam.ok ? pcCam.cam : null);
        // REAL keyboard focus after the cancel: the TAP focus is recorded
        // separately, then locator.focus() + a VERIFIED sliderFocused —
        // real arrows must still work post-cancel (no stale drag state).
        await mobilePage.touchscreen.tap(thumbX, ty);
        const tapFocus = await sliderFocused(mobilePage);
        await mobilePage.locator(SLIDER_SELECTOR).focus();
        const kbFocus = await sliderFocused(mobilePage);
        const kbBefore = await sliderProbe(mobilePage);
        await mobilePage.keyboard.press("ArrowRight");
        await mobilePage.waitForTimeout(150);
        const kbAfter = await sliderProbe(mobilePage);
        const kbCam = await settle(mobilePage, { timeoutMs: 4000 });
        const kbMoved = kbBefore.present && kbAfter.present && kbAfter.value !== kbBefore.value;
        const kbSync = sliderSyncedWith(kbAfter, kbCam.ok ? kbCam.cam : null);
        pcOk = midMoved && midAgree && syncExact && kbFocus && kbMoved && kbSync;
        pcFacts = `pointerCancel: rawBefore=${pcGeo.value} rawMid=${pcMid.present ? pcMid.value : "?"} ` +
          `midMoved=${midMoved} midCameraAgrees=${midAgree} ` +
          `(midPct=${midPct === null ? "?" : midPct.toFixed(2)} camPct=${midCamPct === null ? "?" : midCamPct.toFixed(2)}) ` +
          `resetSyncExact=${syncExact} tapFocus=${tapFocus} locatorFocusVerified=${kbFocus} ` +
          `arrowRaw ${kbBefore.present ? kbBefore.value : "?"}->${kbAfter.present ? kbAfter.value : "?"} rawMoved=${kbMoved} syncExact=${kbSync}`;
      }
      ledger.note("m7-zoom-mobile", pcSlider0.present ? pcOk : false, pcFacts);

      // Ensure IDENTITY before the pinch (the cancel test left the camera
      // off-identity via the keyboard step): REAL reset + exact check.
      await mobilePage.locator('[data-action="zoom-reset"]').click();
      const prePinch = await settle(mobilePage, { timeoutMs: 8000 });
      const prePinchIdentity = prePinch.ok && prePinch.cam !== null
        && Math.abs((prePinch.cam.scale ?? 0) - 1) < 1e-6;
      ledger.note("m7-zoom-mobile", prePinchIdentity,
        `identity before pinch: scale=${prePinch.ok && prePinch.cam ? prePinch.cam.scale : "?"} exact=${prePinchIdentity}`);

      const mCam0 = await settle(mobilePage, { timeoutMs: 10000 });

      // Pinch OUT (zoom in): scale rises, midpoint anchor <= 2 CSS px.
      const worldMid0 = mCam0.ok ? cameraWorldAt(mCam0.cam, mBox ? mBox.width / 2 : 195,
        mBox ? mBox.height * 0.55 : 400) : null;
      await touchPinch(mobilePage, cdp, mid, 60, 220, { steps: 8 });
      const mCam1 = await settle(mobilePage, { timeoutMs: 8000 });
      const pinchInOk = mCam1.ok && mCam0.ok && (mCam1.cam.scale ?? 0) > (mCam0.cam.scale ?? 1) * 1.5;
      const worldMid1 = mCam1.ok && worldMid0
        ? cameraWorldAt(mCam1.cam, mBox ? mBox.width / 2 : 195, mBox ? mBox.height * 0.55 : 400) : null;
      const sMid0 = mCam1.ok && worldMid0 ? cameraScreenOf(mCam1.cam, worldMid0.x, worldMid0.y) : null;
      const sMid1 = mCam1.ok && worldMid1 ? cameraScreenOf(mCam1.cam, worldMid1.x, worldMid1.y) : null;
      const anchorDrift = sMid0 && sMid1 ? Math.hypot(sMid0.x - sMid1.x, sMid0.y - sMid1.y) : null;
      const anchorOk = anchorDrift !== null && anchorDrift <= ANCHOR_BUDGET_PX;
      // Mobile card geometry: height 105 world px fixed; width = viewport-
      // derived (390 - 2*8 inset - 26 = 348 world px at this viewport).
      const mHits = parseHits(await mobilePage.evaluate(() => window.__dfHits));
      const mScale = mCam1.ok ? mCam1.cam.scale ?? 1 : 1;
      const mGeoOk = mHits.length > 0 && mHits.every((h) =>
        Math.abs((h.h ?? 0) - CARD_WORLD_HEIGHT * mScale) <= 0.5
        && (h.w ?? 0) > 0 && (h.w ?? 0) <= 348.5 * mScale);
      ledger.note("m7-zoom-mobile", pinchInOk && anchorOk && mGeoOk,
        `pinch-out: scale ${mCam0.ok ? mCam0.cam.scale : "?"} -> ${mCam1.ok ? mCam1.cam.scale : "?"} ` +
        `riseOk=${pinchInOk} anchorDriftPx=${anchorDrift === null ? "?" : anchorDrift.toFixed(2)} ` +
        `budget=${ANCHOR_BUDGET_PX} mobileGeo(348x105 world)=${mGeoOk} cards=${mHits.length}`);

      // Slider sync on mobile where the control exists.
      const mSlider = await sliderProbe(mobilePage);
      const mPct = mCam1.ok && Number.isFinite(mCam1.cam.scale) ? mCam1.cam.scale * 100 : null;
      const mSynced = sliderSyncedWith(mSlider, mCam1.ok ? mCam1.cam : null);
      ledger.note("m7-zoom-mobile", mSlider.present ? mSynced : false,
        mSlider.present
          ? `mobile slider sync: raw=${mSlider.value} cameraPct=${mPct === null ? "?" : mPct.toFixed(2)} synced=${mSynced}`
          : "mobile slider ABSENT — sync contract UNMET on mobile (expected RED baseline)");

      // Mobile clamp bounds: hard pinch-in attempts stay at the floor, hard
      // pinch-out attempts stay at the ceiling (bounded, real touch).
      for (let i = 0; i < 4; i += 1) {
        await touchPinch(mobilePage, cdp, mid, 240, 40, { steps: 6 });
      }
      const mFloor = await settle(mobilePage, { timeoutMs: 8000 });
      const floorHeld = mFloor.ok && Math.abs((mFloor.cam.scale ?? 0) - CAMERA_MIN_SCALE) < 1e-6;
      for (let i = 0; i < 4; i += 1) {
        await touchPinch(mobilePage, cdp, mid, 40, 260, { steps: 6 });
      }
      const mCeil = await settle(mobilePage, { timeoutMs: 8000 });
      const ceilHeld = mCeil.ok && Math.abs((mCeil.cam.scale ?? 0) - CAMERA_MAX_SCALE) < 1e-6;
      ledger.note("m7-zoom-mobile", floorHeld && ceilHeld,
        `mobile clamp: floorPinch scale=${mFloor.ok ? mFloor.cam.scale : "?"} held=${floorHeld} ` +
        `ceilingPinch scale=${mCeil.ok ? mCeil.cam.scale : "?"} held=${ceilHeld} ` +
        `(Camera ${CAMERA_MIN_SCALE}..${CAMERA_MAX_SCALE})`);

      // No horizontal overflow (motion.mjs horizontalOverflow discipline).
      const overflow = await mobilePage.evaluate(() => ({
        docScrollWidth: document.documentElement.scrollWidth,
        innerWidth: window.innerWidth,
      }));
      const noOverflow = overflow.docScrollWidth <= overflow.innerWidth + 2;
      ledger.note("m7-zoom-mobile", noOverflow,
        `overflow: scrollWidth=${overflow.docScrollWidth} innerWidth=${overflow.innerWidth} ok=${noOverflow}`);

      // Reset + health on mobile.
      await mobilePage.locator('[data-action="zoom-reset"]').click();
      const mReset = await settle(mobilePage, { timeoutMs: 8000 });
      const mConn = await connectionFacts(mobilePage);
      ledger.note("m7-zoom-mobile",
        mReset.ok && Math.abs((mReset.cam.scale ?? 0) - 1) < 1e-6 && connectionHealthy(mConn),
        `mobile post: identity=${mReset.ok ? mReset.cam.scale : "?"} connection=${clip(JSON.stringify(mConn))} ` +
        `healthy=${connectionHealthy(mConn)} shot=${await shot(mobilePage, "mobile-end")}`);
      await mctx.close().catch(() => {});
      mobilePage = null;
    } catch (err) {
      ledger.note("m7-zoom-mobile", false, `phase fault: ${clip(err?.message ?? err)}`);
      if (mobilePage) await shot(mobilePage, "mobile-fault").catch(() => {});
      // The mobile context stays in `contexts` — main.mjs's closeContexts is
      // the final backstop (double-close is caught there). Never touch any
      // other context from here.
      mobilePage = null;
    }

    // ---- Final fail-closed health sweep: every open page must be
    // connected/Live; ANY unhealthy page fails ALL six ids (a disconnected
    // phase result is never a pass).
    try {
      for (const [who, page] of [["ana", anaPage], ["mobile", mobilePage]]) {
        if (!page) continue;
        const facts = await connectionFacts(page).catch(() => null);
        if (!connectionHealthy(facts)) {
          for (const id of M7_ADAPTIVE_ZOOM_EVIDENCE_IDS) {
            ledger.note(id, false, `health sweep: ${who} not connected/Live: ${clip(JSON.stringify(facts))}`);
          }
        }
      }
    } catch { /* best-effort diagnostics only */ }
  } catch (infraErr) {
    // Infrastructure fault (server/context/page death): record every id
    // fail-closed ("phase did not run") and WRITE the summary before
    // rethrowing — never a silent skip, never a swallowed fault.
    ledger.finalize(recorder, runDir);
    throw infraErr;
  }
  return ledger.finalize(recorder, runDir);
}

export default runAdaptive;
