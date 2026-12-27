// DarkForest scale harness — measurement samplers (metrics endpoint, host
// resources, browser RAF/renderer/RTT, EXPLAIN evidence). All loopback-only,
// synthetic-only; nothing secret is recorded (numbers, fixture ids, plan text).
//
// Trust model: gates consume RAW sample timestamps and raw per-sample values,
// never a caller-supplied summary duration. A missing, NaN or malformed value
// invalidates the sample (counted, never hidden); empty series fail their
// gates (never a vacuous pass).
import { execFile, spawnSync } from "node:child_process";
import { promisify } from "node:util";
import * as C from "./config.mjs";
import { overscanRows } from "./windowcheck.mjs";

const execFileAsync = promisify(execFile);
function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

// ---------------------------------------------------------------------------
// 0. Pure metrics-snapshot validation (field names transcribed from
//    server/.../M2Metrics.scala snapshotJson; pinned by
//    tools/scale/tests/server-contract.test.mjs against the source).
// ---------------------------------------------------------------------------

/** Returns null when the snapshot is valid, else the reason (fail closed). */
export function validateMetricsSnapshot(json) {
  if (json === null || typeof json !== "object" || Array.isArray(json)) return "not an object";
  for (const f of C.METRIC_FIELDS) {
    const v = json[f];
    if (v === undefined || v === null) return `missing field ${f}`;
    if (typeof v !== "number" || !Number.isFinite(v)) return `non-finite field ${f}=${String(v)}`;
    if (v < 0) return `negative field ${f}=${v}`;
  }
  return null;
}

// ---------------------------------------------------------------------------
// 1. Safe numeric metrics endpoint (server/m2-contract.md §9). Every sample
//    is validated; invalid samples are counted and EXCLUDED from deltas (the
//    invalid count itself is a gate input — a run with invalid samples fails).
// ---------------------------------------------------------------------------

export class MetricsPoller {
  #server;
  #timer = null;
  #series = [];
  #invalid = 0;
  #invalidReasons = [];
  #running = false;
  #firstAt = 0;
  #lastAt = 0;

  constructor(server) { this.#server = server; }

  get series() { return this.#series; }
  get invalidSamples() { return this.#invalid; }
  get invalidReasons() { return this.#invalidReasons.slice(0, 5); }

  /** Independent telemetry span of the VALID samples (gate input). */
  telemetry() {
    return { firstAt: this.#firstAt || null, lastAt: this.#lastAt || null, samples: this.#series.length };
  }

  start() {
    if (this.#running) return;
    this.#running = true;
    const tick = async () => {
      if (!this.#running) return;
      try {
        const res = await fetch(`${this.#server.origin}/dark-forest/m2-metrics`,
          { signal: AbortSignal.timeout(3000) });
        if (res.status === 200) {
          const json = await res.json();
          const bad = validateMetricsSnapshot(json);
          if (bad === null) {
            this.#series.push({ t: Date.now(), ...json });
            if (this.#firstAt === 0) this.#firstAt = Date.now();
            this.#lastAt = Date.now();
          } else {
            this.#invalid += 1;
            if (this.#invalidReasons.length < 5) this.#invalidReasons.push(bad);
          }
        } else {
          this.#invalid += 1;
          if (this.#invalidReasons.length < 5) this.#invalidReasons.push(`status ${res.status}`);
        }
      } catch {
        // A missed poll is recorded as an invalid sample (never silently
        // skipped): the invalid count gates the run.
        this.#invalid += 1;
        if (this.#invalidReasons.length < 5) this.#invalidReasons.push("fetch error");
      }
      if (this.#running) this.#timer = setTimeout(tick, C.LOAD.metricsPollIntervalMs);
    };
    tick();
  }

  stop() {
    this.#running = false;
    if (this.#timer) clearTimeout(this.#timer);
  }

  /** Deltas of the safe counters between the first and last VALID samples. */
  deltas() {
    if (this.#series.length < 2) return null;
    const first = this.#series[0];
    const last = this.#series[this.#series.length - 1];
    const out = {};
    for (const f of C.METRIC_FIELDS) out[f] = last[f] - first[f];
    out.samples = this.#series.length;
    out.invalidSamples = this.#invalid;
    out.invalidReasons = this.#invalidReasons.slice(0, 5);
    out.peakQueuedBytesObserved = Math.max(...this.#series.map((s) => s.peakQueuedBytes));
    out.activeConnectionsMax = Math.max(...this.#series.map((s) => s.activeConnections));
    out.activeConnectionsMin = Math.min(...this.#series.map((s) => s.activeConnections));
    out.activeWindowSubsMin = Math.min(...this.#series.map((s) => s.activeWindowSubs));
    out.activeWindowSubsMax = Math.max(...this.#series.map((s) => s.activeWindowSubs));
    return out;
  }
}

// ---------------------------------------------------------------------------
// 2. Resource sampling — CORRECTLY SCOPED to the run-owned processes only:
//    the server JVM via its DIRECT child pid (ServerProcess.pid — never a
//    global process search), the PG container via its run-owned container id,
//    and (when available) the run-owned browser process. Missing samples are
//    recorded as absent (null), never faked; the sample COUNT and span are
//    gate inputs.
// ---------------------------------------------------------------------------

/**
 * Bounded, dependency-free CLK_TCK (user Hz) lookup via `getconf CLK_TCK`.
 * /proc/<pid>/stat utime+stime are counted in CLOCK TICKS, so converting a
 * jiffies delta to CPU-seconds REQUIRES dividing by CLK_TCK. It is commonly
 * 100 but NOT guaranteed (kernels/containers may report 250 or 1000).
 * FAIL CLOSED: returns null when getconf is missing, errors, times out, or
 * yields a non-positive / non-integer value. The caller then leaves CPU
 * samples ABSENT rather than emitting a miscalibrated percentage.
 */
export function getClkTck(timeoutMs = 2000) {
  try {
    const r = spawnSync("getconf", ["CLK_TCK"], { encoding: "utf8", timeout: timeoutMs });
    if (r.status !== 0 || r.error != null) return null;
    const n = Number(String(r.stdout ?? "").trim());
    return Number.isInteger(n) && n > 0 ? n : null;
  } catch {
    return null;
  }
}

/**
 * Bounded page-size lookup (bytes -> KiB) via `getconf PAGESIZE`, guarding the
 * RSS unit assumption instead of hardcoding 4 KiB. Returns null when
 * unavailable — the caller MUST fail closed (RSS samples stay ABSENT); a
 * numeric fallback is FORBIDDEN: a bytes-vs-KiB confusion would be a 1024x
 * RSS error (e.g. fallback 4096 would mean 4 MiB per page instead of 4 KiB).
 */
export function getPageSizeKb(timeoutMs = 2000) {
  try {
    const r = spawnSync("getconf", ["PAGESIZE"], { encoding: "utf8", timeout: timeoutMs });
    if (r.status !== 0 || r.error != null) return null;
    const n = Number(String(r.stdout ?? "").trim());
    return Number.isInteger(n) && n > 0 ? n / 1024 : null;
  } catch {
    return null;
  }
}

/**
 * Calibrated process CPU percent from a /proc/<pid>/stat jiffies delta.
 * 100% == ONE logical CPU (Docker/container convention): one saturated core
 * reports ~100, two ~200, etc. This replaces the old `raw jiffies/sec * 100 /
 * 2` math, which (a) OMITTED the CLK_TCK division (jiffies are ticks, not
 * seconds — a ~100x inflation at CLK_TCK=100) and (b) divided by 2 on a false
 * "2 cores pinned" premise: ActiveProcessorCount is NOT an affinity mask, so
 * the /2 was arbitrary. Returns null (sample stays ABSENT) for any invalid
 * input — non-finite/zero/negative elapsed, unknown/non-integer/non-positive
 * clkTck, or a negative jiffies delta (counter reset / pid reuse) — so a
 * miscalibrated or impossible value is never recorded as load.
 */
export function processCpuPercent({ deltaJiffies, elapsedMs, clkTck }) {
  if (!Number.isFinite(deltaJiffies) || !Number.isFinite(elapsedMs) || elapsedMs <= 0) return null;
  if (!Number.isInteger(clkTck) || clkTck <= 0) return null;
  if (deltaJiffies < 0) return null;
  const pct = ((deltaJiffies / clkTck) / (elapsedMs / 1000)) * 100;
  return Number.isFinite(pct) && pct >= 0 ? pct : null;
}

export class ResourceSampler {
  #serverPid;
  #pgContainerId;
  #browserPid = null;
  #timer = null;
  #samples = [];
  #running = false;
  #lastCpu = null; // { t, jiffies } for own-JVM CPU delta
  #firstAt = 0;
  #lastAt = 0;
  #clkTck = null; // clock-tick divisor (jiffies per second per core); null = UNCALIBRATED
  #pageSizeKb = null; // RSS page size in KiB; null = UNKNOWN => RSS samples stay ABSENT (fail closed)

  constructor({ serverPid, pgContainerId, browserPid = null }) {
    this.#serverPid = serverPid;
    this.#pgContainerId = pgContainerId;
    this.#browserPid = browserPid;
    // Calibration is fetched ONCE, bounded, fail-closed: CLK_TCK drives the
    // jiffies->seconds conversion and the page size converts statm pages to
    // KiB. BOTH fail closed with NO numeric fallback: a bytes-vs-KiB fallback
    // would be a 1024x RSS error, so a missing page size leaves RSS samples
    // ABSENT (gates fail honestly) instead of fabricating a wrong unit.
    this.#clkTck = getClkTck();
    this.#pageSizeKb = getPageSizeKb(); // null => page size UNKNOWN => RSS ABSENT
  }

  get samples() { return this.#samples; }

  telemetry() {
    return { firstAt: this.#firstAt || null, lastAt: this.#lastAt || null, samples: this.#samples.length };
  }

  start() {
    if (this.#running) return;
    this.#running = true;
    const tick = async () => {
      if (!this.#running) return;
      const sample = { t: Date.now() };
      if (this.#firstAt === 0) this.#firstAt = Date.now();
      this.#lastAt = Date.now();
      try {
        const stat = await readFileOrNull(`/proc/${this.#serverPid}/statm`);
        if (stat && Number.isFinite(this.#pageSizeKb) && this.#pageSizeKb > 0) {
          const pages = parseInt(stat.split(" ")[1], 10);
          if (Number.isFinite(pages)) sample.serverRssKb = pages * this.#pageSizeKb; // KiB
        }
      } catch { /* missing sample is recorded as absent, never faked */ }
      // Own-JVM CPU: utime+stime jiffies delta over the sample interval,
      // scoped to the run-owned server child pid ONLY.
      if (this.#serverPid !== null) {
        try {
          const stat = await readFileOrNull(`/proc/${this.#serverPid}/stat`);
          if (stat) {
            // comm may contain spaces/parens: fields after the last ')' are fixed.
            const after = stat.slice(stat.lastIndexOf(")") + 1).trim().split(/\s+/);
            // after[0] is state (field 3); utime is field 14, stime field 15.
            const jiffies = parseInt(after[11], 10) + parseInt(after[12], 10);
            const now = Date.now();
            if (this.#lastCpu && Number.isFinite(jiffies) && now > this.#lastCpu.t) {
              const elapsedMs = now - this.#lastCpu.t;
              const cpuPct = processCpuPercent({
                deltaJiffies: jiffies - this.#lastCpu.jiffies,
                elapsedMs,
                clkTck: this.#clkTck,
              });
              if (cpuPct !== null) sample.serverCpuPct = cpuPct;
            }
            this.#lastCpu = { t: now, jiffies };
          }
        } catch { /* bounded miss */ }
      }
      if (this.#browserPid !== null) {
        try {
          const stat = await readFileOrNull(`/proc/${this.#browserPid}/statm`);
          if (stat && Number.isFinite(this.#pageSizeKb) && this.#pageSizeKb > 0) {
            const pages = parseInt(stat.split(" ")[1], 10);
            if (Number.isFinite(pages)) sample.browserRssKb = pages * this.#pageSizeKb;
          }
        } catch { /* bounded miss */ }
      }
      try {
        const { stdout } = await execFileAsync("docker",
          ["stats", "--no-stream", "--format", "{{.MemUsage}}\t{{.CPUPerc}}", this.#pgContainerId],
          { timeout: 8000 });
        const [mem, cpu] = stdout.trim().split("\t");
        const m = /([0-9.]+)([GM]iB)/.exec(mem ?? "");
        if (m) sample.pgRssMb = parseFloat(m[1]) * (m[2] === "GMiB" ? 1024 : 1);
        const c = /([0-9.]+)%/.exec(cpu ?? "");
        if (c) sample.pgCpuPct = parseFloat(c[1]);
      } catch { /* bounded miss */ }
      this.#samples.push(sample);
      if (this.#running) this.#timer = setTimeout(tick, C.LOAD.resourceSampleIntervalMs);
    };
    tick();
  }

  stop() {
    this.#running = false;
    if (this.#timer) clearTimeout(this.#timer);
  }

  summary() {
    const rss = this.#samples.map((s) => s.serverRssKb).filter(Number.isFinite);
    const pg = this.#samples.map((s) => s.pgRssMb).filter(Number.isFinite);
    const cpu = this.#samples.map((s) => s.serverCpuPct).filter(Number.isFinite);
    const pgCpu = this.#samples.map((s) => s.pgCpuPct).filter(Number.isFinite);
    const bro = this.#samples.map((s) => s.browserRssKb).filter(Number.isFinite);
    const steadyCut = Math.floor(this.#samples.length / 2);
    const steadyRss = this.#samples.slice(steadyCut).map((s) => s.serverRssKb).filter(Number.isFinite);
    const steadyCpu = this.#samples.slice(steadyCut).map((s) => s.serverCpuPct).filter(Number.isFinite);
    return {
      samples: this.#samples.length,
      serverPid: this.#serverPid,
      pgContainerId: this.#pgContainerId,
      // Calibration + units evidence (gated): clkTck is the jiffies->seconds
      // divisor; cpuPct is percent-of-ONE-logical-CPU (100% = one core, Docker
      // convention); pageSizeKb is the RSS unit. clkTck null => uncalibrated;
      // pageSizeKb null => page size UNKNOWN => RSS samples stay ABSENT
      // (fail closed — never a bytes-vs-KiB fallback).
      clkTck: this.#clkTck,
      pageSizeKb: this.#pageSizeKb,
      cpuUnits: "percent-of-one-logical-cpu",
      serverRssPeakMb: rss.length ? Math.max(...rss) / 1024 : null,
      serverRssSteadyMb: steadyRss.length ? steadyRss.reduce((a, b) => a + b, 0) / steadyRss.length / 1024 : null,
      serverCpuPeakPct: cpu.length ? Math.max(...cpu) : null,
      serverCpuSteadyPct: steadyCpu.length ? steadyCpu.reduce((a, b) => a + b, 0) / steadyCpu.length : null,
      browserRssPeakMb: bro.length ? Math.max(...bro) / 1024 : null,
      pgRssPeakMb: pg.length ? Math.max(...pg) : null,
      pgCpuPeakPct: pgCpu.length ? Math.max(...pgCpu) : null,
      serverRssSamples: rss.length,
      pgSamples: pg.length,
      serverCpuSamples: cpu.length,
    };
  }
}

async function readFileOrNull(file) {
  try {
    const { readFile } = await import("node:fs/promises");
    return (await readFile(file, "utf8")).trim();
  } catch {
    return null;
  }
}

// ---------------------------------------------------------------------------
// 3. Browser-side measurements: CONTINUOUS RAF sampling during REAL zoom/pan
//    motion throughout the hold, renderer string, retained-bytes probe, RTT.
//    SwiftShader is behavior/calibration ONLY — the hardware frame budget is
//    NEVER claimed verified (evidence is explicitly marked non-hardware).
//    Plain wheel is PAN; ctrl-wheel is the pointer-anchored ZOOM gesture.
//
//    Movement proof (coordinator directive): camera/scale attributes
//    (data-camera-scale/x/y, data-world-top — reactive in ForestApp), a
//    STABLE ACTUAL READINESS marker (data-phase == "live", the app's own
//    projection phase) and ACTIVE DOM samples (the current [data-m2-id] row
//    ids). Retained-byte / node-COUNT signals are NOT used as movement
//    proof: they can legitimately stay constant across a zoom.
// ---------------------------------------------------------------------------

/**
 * Continuous RAF + motion sampler. `start()` installs the RAF recorder and a
 * gesture driver that runs until `stop()`; `result()` returns the collected
 * intervals, per-kind gesture/movement counts, readiness samples, movement
 * evidence and telemetry span. Movement is counted ONLY from samples where
 * the app reports the ACTUAL readiness phase ("live") both before and after
 * the gesture, and the EXPECTED camera attribute changed:
 *   - ctrl-wheel / zoom-button gestures => data-camera-scale must change;
 *   - plain-wheel pan gestures => data-camera-x/y/world-top must change
 *     (pan direction alternates so content-clamping cannot mask every pan).
 * Zero zoom-movement or zero pan-movement fails the gate (no fake motion).
 *
 * M7/F5 GENUINE-SURFACE gate (additive; gate criteria unchanged): graph
 * mode requires the progressive canvas to be ACTUALLY VISIBLE — while the
 * full-height List is open it REPLACES the graph, so a gesture on a hidden
 * or replaced canvas would be incidental. Iterations where the canvas is
 * not actually visible earn NO gesture/movement/live-sample credit and are
 * recorded as bounded structural misses (canvasMisses). The gesture mix,
 * deltas, cadence and every gate-facing key are UNCHANGED.
 */
export class RafMotionSampler {
  #page;
  #gesturing = false;
  #zoomGestures = 0;
  #panGestures = 0;
  #zoomMoved = 0;
  #panMoved = 0;
  #liveSamples = 0;
  #readinessMisses = 0;
  // Targeting/execution evidence (additive; the gate criteria are unchanged).
  #canvasMisses = 0; // M7/F5: canvas not actually visible (graph mode required)
  #wheelHovers = 0;
  #actionMisses = 0;
  #missDiagnostics = [];
  #motionDetails = [];
  #startedAt = 0;
  #endedAt = 0;

  constructor(page) { this.#page = page; }

  async start() {
    this.#startedAt = Date.now();
    await this.#page.evaluate(() => {
      window.__dfScaleRaf = [];
      window.__dfScaleRafStop = false;
      const tick = (t) => {
        if (window.__dfScaleRafStop) return;
        window.__dfScaleRaf.push(t);
        requestAnimationFrame(tick);
      };
      requestAnimationFrame(tick);
    });
    this.#gesturing = true;
    this.#gestureLoop().catch(() => { this.#gesturing = false; });
  }

  /**
   * Camera/readiness/active-DOM sample (the movement-proof signals).
   * Returns null when the region is absent (recorded as a readiness miss).
   */
  async #snapshot() {
    return this.#page.evaluate(() => {
      const el = document.querySelector('[data-region="progressive"]');
      if (!el) return null;
      const d = el.dataset;
      const num = (k) => (d[k] !== undefined ? Number(d[k]) : null);
      const rows = [...document.querySelectorAll("[data-m2-id]")];
      // M7/F5 GENUINE-SURFACE fact: the progressive canvas must be ACTUALLY
      // VISIBLE for graph-mode gestures (the full-height List REPLACES the
      // graph while open). VISIBILITY-AWARE: under F5 a replaced canvas keeps
      // a REAL laid-out rect (position:absolute; inset:0) while
      // `visibility:hidden`, so a rect-only read would FALSE-POSITIVE it as
      // the gesture surface. Check COMPUTED visibility/display FIRST
      // (visibility is inherited, so an ancestor-hidden canvas is caught too),
      // then normal geometry. Pure style/layout read — no forcing, no
      // synthetic state, no dispatched events.
      const canvas = document.querySelector("canvas.progressive-canvas");
      let canvasVisible = false;
      if (canvas !== null) {
        const cs = getComputedStyle(canvas);
        const cr = canvas.getBoundingClientRect();
        canvasVisible = cs.display !== "none"
          && cs.visibility !== "hidden" && cs.visibility !== "collapse"
          && cr.width > 0 && cr.height > 0;
      }
      return {
        phase: d.phase ?? null, // ACTUAL readiness: the app's projection phase
        scale: num("cameraScale"),
        x: num("cameraX"),
        y: num("cameraY"),
        worldTop: num("worldTop"),
        canvasVisible,
        rowCount: rows.length,
        // ACTIVE DOM sample: the current row identities (stable per window).
        domSample: rows.slice(0, 8).map((r) => r.getAttribute("data-m2-id")),
      };
    }).catch(() => null);
  }

  static #sameCamera(a, b) {
    if (a === null || b === null) return false;
    return a.scale === b.scale && a.x === b.x && a.y === b.y && a.worldTop === b.worldTop;
  }

  /** Bounded FAIL-CLOSED miss record (structural diagnostics only). The
   *  category is a SHORT enum derived from the error class — never a raw
   *  message, URL, coordinate, nonce or any sensitive/runtime payload.
   *  `kind`+`stage` show which gesture and which targeting step failed (the
   *  ACTUAL target that could not be acted on). Capped array (no growth). */
  #recordMiss(kind, stage, err) {
    this.#actionMisses += 1;
    if (this.#missDiagnostics.length < 10) {
      const msg = String((err && err.message) || err).toLowerCase();
      const category =
        /timeout/.test(msg) ? "timeout"
        : /not visible|hidden/.test(msg) ? "not-visible"
        : /not actionable|intercept/.test(msg) ? "not-actionable"
        : /detached/.test(msg) ? "detached"
        : /disabled/.test(msg) ? "disabled"
        : "error";
      this.#missDiagnostics.push({ kind, stage, category });
    }
  }

  async #gestureLoop() {
    let i = 0;
    while (this.#gesturing) {
      const before = await this.#snapshot();
      if (before === null || before.phase !== "live") {
        this.#readinessMisses += 1; // not live: gesture skipped, never counted as movement
        await sleep(C.LOAD.gestureIntervalMs);
        i += 1;
        continue;
      }
      // Alternate gesture kinds; pan direction alternates so content-clamped
      // edges cannot mask every pan.
      const kind = ["ctrlZoomIn", "ctrlZoomOut", "zoomButton", "panDown", "panUp"][i % 5];
      // M7/F5 GENUINE-SURFACE gate: graph mode requires the progressive
      // canvas to be ACTUALLY VISIBLE (the open List replaces it). FAIL
      // CLOSED: no gesture, no movement, no live-sample credit; a bounded
      // structural miss is recorded. Never a forced/hidden click, never a
      // retry, never movement credit on a replaced canvas.
      if (before.canvasVisible !== true) {
        this.#canvasMisses += 1;
        this.#recordMiss(kind, "canvas-visibility",
          new Error("progressive canvas not visible (graph mode required; open list replaces the graph)"));
        await sleep(C.LOAD.gestureIntervalMs);
        i += 1;
        continue;
      }
      this.#liveSamples += 1;
      // TARGET the live progressive surface before EVERY wheel gesture: a real
      // Playwright hover onto the actual visible canvas (bounded, regular, NO
      // force, NO simulated state, NO dispatched events). The toolbar zoom
      // click parks the pointer AWAY from the wheel-listener surface, so
      // without this re-target the wheel lands off-canvas and any movement is
      // incidental. FAIL CLOSED when the surface cannot be targeted or the
      // gesture cannot be executed: record a bounded structural miss,
      // DISQUALIFY this sample's evidence (no gesture / movement credit),
      // never retry, never count a skipped attempt.
      const isWheel = kind !== "zoomButton";
      let actionOk = true;
      if (isWheel) {
        try {
          await this.#page.locator("canvas.progressive-canvas").hover({ timeout: 2000 });
          this.#wheelHovers += 1;
        } catch (err) {
          actionOk = false;
          this.#recordMiss(kind, "hover-target", err);
        }
      }
      if (actionOk) {
        try {
          if (kind === "ctrlZoomIn") {
            await this.#page.keyboard.down("Control");
            try { await this.#page.mouse.wheel(0, 240); }
            finally { await this.#page.keyboard.up("Control"); } // release even on failure
          } else if (kind === "ctrlZoomOut") {
            await this.#page.keyboard.down("Control");
            try { await this.#page.mouse.wheel(0, -240); }
            finally { await this.#page.keyboard.up("Control"); }
          } else if (kind === "zoomButton") {
            await this.#page.click('[data-action="zoom-in"]', { timeout: 1500 });
          } else {
            // Plain wheel = PAN (content follows scroll); direction alternates.
            await this.#page.mouse.wheel(0, kind === "panDown" ? 160 : -160);
          }
        } catch (err) {
          actionOk = false;
          this.#recordMiss(kind, kind === "zoomButton" ? "click" : "wheel", err);
        }
      }
      // Post-gesture settle cadence is preserved EVEN ON A MISS (it runs on
      // both paths), so the loop rhythm matches the original sampler.
      await sleep(Math.max(250, C.LOAD.gestureIntervalMs / 3));
      if (!actionOk) {
        // FAIL CLOSED: no real targeted action ran — this sample earns no
        // gesture / movement credit and the miss is recorded for diagnostics.
        await sleep(C.LOAD.gestureIntervalMs);
        i += 1;
        continue;
      }
      const after = await this.#snapshot();
      if (after === null || after.phase !== "live") {
        this.#readinessMisses += 1;
        await sleep(C.LOAD.gestureIntervalMs);
        i += 1;
        continue;
      }
      const isZoom = kind !== "panDown" && kind !== "panUp";
      if (isZoom) this.#zoomGestures += 1;
      else this.#panGestures += 1;
      // Movement proof: the EXPECTED camera attribute actually changed while
      // readiness stayed "live" (stable actual readiness, both samples).
      const moved = !RafMotionSampler.#sameCamera(before, after);
      const expectedMoved = isZoom
        ? (before.scale !== null && after.scale !== null && before.scale !== after.scale)
        : (before.x !== after.x || before.y !== after.y || before.worldTop !== after.worldTop);
      if (isZoom && expectedMoved) this.#zoomMoved += 1;
      if (!isZoom && expectedMoved) this.#panMoved += 1;
      if (moved && this.#motionDetails.length < 20) {
        this.#motionDetails.push({
          gesture: this.#zoomGestures + this.#panGestures, kind,
          scale: [before.scale, after.scale], x: [before.x, after.x], y: [before.y, after.y],
          worldTop: [before.worldTop, after.worldTop],
          domChanged: JSON.stringify(before.domSample) !== JSON.stringify(after.domSample),
          retainedBytes: null, // NOT a movement signal (can stay constant)
        });
      }
      await sleep(C.LOAD.gestureIntervalMs);
      i += 1;
    }
  }

  async stop() {
    this.#gesturing = false;
    this.#endedAt = Date.now();
    // Let an in-flight gesture finish its snapshot pair before reading out.
    await sleep(C.LOAD.gestureIntervalMs + 500);
    const rawResult = await this.#page.evaluate(() => {
      window.__dfScaleRafStop = true;
      return window.__dfScaleRaf ?? [];
    }).catch(() => null);
    // RAW completeness: a FAILED read-out is RECORDED (never a silent empty
    // array) and every non-finite frame is counted as an invalid raw sample
    // (never silently dropped).
    const rawReadFailed = rawResult === null;
    const frames = Array.isArray(rawResult) ? rawResult : [];
    const validFrames = frames.filter((v) => typeof v === "number" && Number.isFinite(v));
    const rawInvalid = frames.length - validFrames.length;
    const intervals = [];
    let nonPositive = 0;
    let overBound = 0;
    for (let k = 1; k < validFrames.length; k++) {
      const d = validFrames[k] - validFrames[k - 1];
      if (d > 0 && d < 5000) intervals.push(d);
      // Omissions are RECORDED, never silent: a stalled/slow frame (>= 5000ms)
      // or a non-positive delta is counted and reported as evidence.
      else if (d <= 0) nonPositive += 1;
      else overBound += 1;
    }
    return {
      intervals,
      count: intervals.length,
      intervalOmissions: { nonPositive, overBound },
      // RAW timing evidence: the complete comparable series plus the omission
      // accounting that must AGREE with it — every consecutive delta over the
      // valid frames is either an interval or a recorded omission; nothing is
      // silently dropped (gated EXPLICITLY in budgets.mjs).
      rawFrames: frames.length,
      rawInvalid,
      rawReadFailed,
      omittedTotal: nonPositive + overBound + rawInvalid,
      zoomGestures: this.#zoomGestures,
      panGestures: this.#panGestures,
      zoomMoved: this.#zoomMoved,
      panMoved: this.#panMoved,
      liveSamples: this.#liveSamples,
      readinessMisses: this.#readinessMisses,
      // Targeting/execution evidence (ADDITIVE diagnostics; every gate
      // criterion is UNCHANGED and still fails CLOSED when real movement is
      // absent — only gesture targeting/execution changed, never the verdict).
      wheelHovers: this.#wheelHovers,
      actionMisses: this.#actionMisses,
      missDiagnostics: this.#missDiagnostics,
      // M7/F5 additive: iterations skipped because the canvas was not
      // actually visible (graph mode required). Recorded, never gated.
      canvasMisses: this.#canvasMisses,
      movementEvidence: this.#motionDetails,
      startedAt: this.#startedAt,
      endedAt: this.#endedAt,
      // Software rendering: NON-HARDWARE evidence only (SwiftShader).
      hardwareFrameBudgetVerified: false,
      note: "software RAF/camera calibration; ctrl-wheel zoom + pan movement demonstrated via camera attributes; hardware frame budget NOT verified",
    };
  }
}

// ---------------------------------------------------------------------------
// 3b. Bounded DISK-USAGE monitor (scale profile). The anonymous PGDATA volume
//     lives on the Docker backing filesystem, so free disk THERE is the fixture
//     lifeline: the monitor samples it at a bounded interval for the WHOLE run
//     — INCLUDING populating (seed + projection build) — and the run ABORTS
//     PROMPTLY when headroom falls below the floor (fail closed with the
//     measured numbers; never a silent fixture truncation). Scoped strictly:
//     only `df` on the recorded backing dir — NO inspection of other services,
//     NO inventories, bounded child timeout, timer unref'd so it can never keep
//     the process alive alone.
// ---------------------------------------------------------------------------

/** Pure: parse the free-space column (4th) of `df -Pk` output (header line 1). */
export function parseDfFreeKb(stdout) {
  const lines = String(stdout ?? "").split("\n");
  const line = lines.length > 1 ? lines[1] : "";
  const cols = line.trim().split(/\s+/);
  if (cols.length < 4) return null;
  const kb = parseInt(cols[3], 10);
  return Number.isFinite(kb) && kb >= 0 ? kb : null;
}

/** Pure: headroom verdict — abort when free < floor; invalid input is never a pass. */
export function headroomVerdict(freeKb, floorKb) {
  if (!Number.isFinite(freeKb) || freeKb < 0 || !Number.isFinite(floorKb) || floorKb < 0) {
    return { valid: false, abort: false };
  }
  return { valid: true, abort: freeKb < floorKb };
}

export class DiskMonitor {
  #backingDir;
  #floorKb;
  #intervalMs;
  #timer = null;
  #running = false;
  #samples = 0;
  #invalid = 0;
  #minFreeKb = Infinity;
  #maxFreeKb = -Infinity;
  #belowFloor = 0;
  #aborted = false;
  #abortAt = 0;
  #abortFreeKb = null;
  #abortReason = null;
  #abortWaiters = [];
  #startedAt = 0;
  #endedAt = 0;

  constructor({ backingDir, floorKb, intervalMs }) {
    if (typeof backingDir !== "string" || backingDir.length === 0 || backingDir.startsWith("-")) {
      throw new Error("DiskMonitor: backingDir must be a non-empty path");
    }
    if (!Number.isFinite(floorKb) || floorKb <= 0) throw new Error("DiskMonitor: floorKb must be positive");
    if (!Number.isFinite(intervalMs) || intervalMs <= 0) throw new Error("DiskMonitor: intervalMs must be positive");
    this.#backingDir = backingDir;
    this.#floorKb = floorKb;
    this.#intervalMs = intervalMs;
  }

  async #sample() {
    try {
      const { stdout } = await execFileAsync("df", ["-Pk", this.#backingDir], { timeout: 5000 });
      const freeKb = parseDfFreeKb(stdout);
      const v = headroomVerdict(freeKb, this.#floorKb);
      if (!v.valid) {
        // FIRST INVALID SAMPLE aborts promptly (fail closed): an unparseable/
        // failed df means the fixture lifeline is UNMEASURABLE — never keep
        // populating blind, never blind-retry a huge non-idempotent write.
        this.#invalid += 1;
        this.#triggerAbort(`invalid disk sample (unmeasurable headroom on ${this.#backingDir})`);
        return;
      }
      this.#samples += 1;
      this.#minFreeKb = Math.min(this.#minFreeKb, freeKb);
      this.#maxFreeKb = Math.max(this.#maxFreeKb, freeKb);
      if (v.abort) {
        this.#belowFloor += 1;
        this.#triggerAbort(`headroom exhausted: ${freeKb}kB < floor ${this.#floorKb}kB on ${this.#backingDir}`);
      }
    } catch {
      // A FAILED df sample is also an INVALID sample: counted AND aborting
      // (never laundered, never blind-retried during a huge populate write).
      this.#invalid += 1;
      this.#triggerAbort(`disk sample failed on ${this.#backingDir} (df error/timeout)`);
    }
  }

  #triggerAbort(reason) {
    if (this.#aborted) return;
    this.#aborted = true;
    this.#abortAt = Date.now();
    this.#abortReason = reason;
    // Reject every in-flight race guard NOW (prompt abort DURING a long
    // populate write — not delayed until the next script/checkpoint).
    const waiters = this.#abortWaiters.splice(0);
    for (const w of waiters) {
      w.reject(new Error(`disk monitor abort at '${w.where}': ${reason} — aborting promptly (fail closed)`));
    }
  }

  /**
   * A guard promise that REJECTS the moment the monitor aborts (first invalid
   * sample or floor exhaustion). Race it against a long operation (e.g.
   * pg.sqlScript) so populate writes abort PROMPTLY. `cancel()` removes the
   * waiter when the raced operation settles first (no dangling rejections).
   */
  raceAbort(where) {
    if (this.#aborted) {
      return { promise: Promise.reject(new Error(`disk monitor abort at '${where}': ${this.#abortReason ?? "already aborted"}`)), cancel() {} };
    }
    let rejectFn = null;
    const promise = new Promise((_, reject) => { rejectFn = reject; });
    const waiter = { where, reject: rejectFn };
    this.#abortWaiters.push(waiter);
    return {
      promise,
      // ARROW function: `this` must stay lexically bound to the DiskMonitor.
      // (A plain method would bind `this` to the guard object, which declares
      // no #abortWaiters — every cancel() would throw.)
      cancel: () => {
        const i = this.#abortWaiters.indexOf(waiter);
        if (i >= 0) this.#abortWaiters.splice(i, 1);
      },
    };
  }

  async start() {
    if (this.#running) return;
    this.#running = true;
    this.#startedAt = Date.now();
    await this.#sample(); // immediate first sample (pre-population baseline)
    this.#timer = setInterval(() => { this.#sample().catch(() => {}); }, this.#intervalMs);
    if (typeof this.#timer.unref === "function") this.#timer.unref();
  }

  stop() {
    this.#running = false;
    this.#endedAt = Date.now();
    if (this.#timer) { clearInterval(this.#timer); this.#timer = null; }
  }

  get aborted() { return this.#aborted; }

  /** Prompt-abort checkpoint: throws the moment headroom is exhausted. */
  checkAborted(where) {
    if (this.#aborted) {
      throw new Error(
        `disk monitor abort on ${this.#backingDir} at '${where}': ` +
        `${this.#abortReason ?? "aborted"} — aborting promptly (fail closed)`);
    }
  }

  summary() {
    return {
      backingDir: this.#backingDir,
      floorKb: this.#floorKb,
      intervalMs: this.#intervalMs,
      samples: this.#samples,
      invalidSamples: this.#invalid,
      minFreeKb: Number.isFinite(this.#minFreeKb) ? this.#minFreeKb : null,
      maxFreeKb: Number.isFinite(this.#maxFreeKb) ? this.#maxFreeKb : null,
      belowFloorSamples: this.#belowFloor,
      aborted: this.#aborted,
      abortFreeKb: this.#abortFreeKb,
      abortReason: this.#abortReason,
      startedAt: this.#startedAt,
      endedAt: this.#endedAt,
      spanMs: this.#endedAt > this.#startedAt ? this.#endedAt - this.#startedAt : null,
      note: "bounded df sampling of the Docker backing fs only; no other-service inspection",
    };
  }
}

/** Pure interval evidence: p95/max/min over the recorded comparable samples. */
export function intervalStats(intervals) {
  if (!Array.isArray(intervals) || intervals.length === 0) {
    return { count: 0, p95Ms: null, maxMs: null, minMs: null };
  }
  const sorted = [...intervals].sort((a, b) => a - b);
  const idx = Math.min(sorted.length - 1, Math.floor(0.95 * sorted.length));
  return {
    count: sorted.length,
    p95Ms: sorted[idx],
    maxMs: sorted[sorted.length - 1],
    minMs: sorted[0],
  };
}

export async function rendererInfo(page) {
  return page.evaluate(() => {
    try {
      const canvas = document.createElement("canvas");
      const gl = canvas.getContext("webgl2") ?? canvas.getContext("webgl");
      if (!gl) return { renderer: "unavailable", webgl2: false };
      const dbg = gl.getExtension("WEBGL_debug_renderer_info");
      const renderer = dbg ? gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL) : gl.getParameter(gl.RENDERER);
      return { renderer: String(renderer ?? "unknown"), webgl2: !!canvas.getContext("webgl2") };
    } catch (err) {
      return { renderer: `error:${String(err).slice(0, 80)}`, webgl2: false };
    }
  });
}

export async function retainedBytesProbe(page) {
  const v = await page.getAttribute('[data-region="progressive"]', "data-retained-bytes");
  const n = v === null ? NaN : parseInt(v, 10);
  return Number.isFinite(n) ? n : null;
}

/** Loopback RTT: bounded fetch timing against the ready endpoint. */
export async function loopbackRttMs(server, { samples = 10 } = {}) {
  const out = [];
  for (let i = 0; i < samples; i++) {
    const t0 = process.hrtime.bigint();
    try {
      const res = await fetch(`${server.origin}/dark-forest/ready`, { signal: AbortSignal.timeout(2000) });
      await res.text();
      const ms = Number(process.hrtime.bigint() - t0) / 1e6;
      if (Number.isFinite(ms)) out.push(ms);
    } catch { /* bounded miss */ }
    await sleep(50);
  }
  if (out.length === 0) return null;
  out.sort((a, b) => a - b);
  return { p50: out[Math.floor(out.length / 2)], max: out[out.length - 1], samples: out.length };
}

// ---------------------------------------------------------------------------
// 4. EXPLAIN (ANALYZE, BUFFERS) evidence — the REAL production statement
//    shapes (m2-reads.md A0.3 row-value keyset seeks) for initial / deep
//    keyset / dense / sparse windows, plus journal-contention and claim-lock
//    sampling. NOT best-effort: sample counts are gate inputs.
// ---------------------------------------------------------------------------

// ---------------------------------------------------------------------------
// PRODUCTION-SHAPE EXPLAIN evidence.
// Every statement below mirrors the ACTUAL current production keyset from
// postgres/.../PgStore.scala (flatCols/flatFrom + the shared eligibility
// fragment INCLUDING the live ancestry-visibility path subplan A added, plus
// the row-value keyset comparisons) so the measured plan IS the real plan:
//   * flatFrom: node_flat n LEFT JOIN conversations c ON ... AND n.kind='Root'
//   * eligibility: forest_id, NOT chain_hidden, the LIVE ancestry walk
//     (unnest path_ids -> nodes -> conversations, WHERE pc.hidden — a row is
//     excluded when ANY conversation on its path is hidden RIGHT NOW), the
//     membership_grants Read check, and the depth bound (min 0, max WATCH_DEPTH)
//   * keyset: ROW-VALUE comparison (n.root_sort_key, n.root_id, n.path) op (?, ?, ?)
//     — the form PG 16 plans as one bounded btree range scan (PgStore.keyCmp).
// Production M2 windows carry NO workspace scope and NO predicates
// (M2Records.toWindowRequest leaves both at defaults), so none appear here.
// The aggregate-band statement (root-level, 2-column row-value) is the
// production far-zoom shape (PgStore.rootStartPage/rootKeysetPage).
// ---------------------------------------------------------------------------

const FLAT_COLS = `n.node_id, n.kind, n.depth, n.parent_id, n.birth, n.severity, n.status, n.archived,
       n.workspace_id, n.conversation_id, n.path_ids, n.vdc, n.latest_activity,
       n.root_sort_key, n.root_id, n.path, n.hidden, n.chain_hidden,
       COALESCE(c.status, n.status) AS eff_status,
       COALESCE(c.archived, n.archived) AS eff_archived,
       c.owner_id AS eff_owner, c.claim_rev AS eff_claim_rev`;

const FLAT_FROM = `FROM node_flat n
       LEFT JOIN conversations c ON c.conversation_id = n.conversation_id AND n.kind = 'Root'`;

/** The shared production eligibility fragment (PgStore.eligibility), literal-bound. */
function productionEligibility(actor = "ana") {
  return `n.forest_id = '${C.FOREST}'
    AND NOT n.chain_hidden
    AND NOT EXISTS (SELECT 1
                    FROM unnest(string_to_array(n.path_ids, '/')) AS p(pid)
                    JOIN nodes pn ON pn.node_id = p.pid
                    JOIN conversations pc ON pc.conversation_id = pn.conversation_id
                    WHERE pc.hidden)
    AND EXISTS (SELECT 1 FROM membership_grants mg
                 WHERE mg.forest_id = n.forest_id AND mg.actor_id = '${actor}'
                   AND mg.workspace_id = n.workspace_id AND mg.permission = 'Read')
    AND n.depth >= 0 AND n.depth <= ${C.WATCH_DEPTH}`;
}

/** Anchor structural key for a row-value keyset seek (fetched from node_flat). */
function keyLiteral(k) {
  if (!k || !Number.isFinite(Number(k.rk)) || typeof k.rid !== "string" || typeof k.path !== "string") {
    throw new Error("explain keyset: anchorKey must be { rk: number, rid: string, path: string }");
  }
  return `(${Number(k.rk)}, '${k.rid}', '${k.path}')`;
}

/**
 * Top/start window (PgStore.startPage): production SELECT + eligibility,
 * DFS order, LIMIT = the EXTENDED after bound + 1 (the server reads the
 * extended window: after + overscan, then sends after+1 rows at start).
 */
export function explainWindowSql({ before = 80, after = 160 } = {}) {
  const limit = after + overscanRows(before, after) + 1;
  return `EXPLAIN (ANALYZE, BUFFERS)
SELECT ${FLAT_COLS}
${FLAT_FROM}
WHERE ${productionEligibility()}
ORDER BY n.root_sort_key, n.root_id, n.path ASC
LIMIT ${limit};`;
}

/**
 * Deep-anchor window (PgStore.regularWindow): the TWO bounded keyset seeks
 * around the anchor's structural key — backward (before+1, DESC) then forward
 * (after+1, ASC) — with the anchor's ACTUAL (root_sort_key, root_id, path)
 * literals, exactly as the production binds them. `anchorKey` is fetched
 * from node_flat by the caller (never guessed).
 */
export function explainDeepAnchorSql({ before, after }, anchorKey) {
  const preLimit = before + overscanRows(before, after) + 1;
  const postLimit = after + overscanRows(before, after) + 1;
  const key = keyLiteral(anchorKey);
  const base = `SELECT ${FLAT_COLS}\n${FLAT_FROM}\nWHERE ${productionEligibility()}`;
  return `EXPLAIN (ANALYZE, BUFFERS)
${base}
  AND (n.root_sort_key, n.root_id, n.path) < ${key}
ORDER BY n.root_sort_key DESC, n.root_id DESC, n.path DESC
LIMIT ${preLimit};
EXPLAIN (ANALYZE, BUFFERS)
${base}
  AND (n.root_sort_key, n.root_id, n.path) > ${key}
ORDER BY n.root_sort_key ASC, n.root_id ASC, n.path ASC
LIMIT ${postLimit};`;
}

/**
 * Dense-region window: the SAME production dual keyset seek anchored inside
 * the dense band (many rows per keyset range) — production shape, dense data.
 */
export function explainDenseSql({ before, after }, anchorKey) {
  return explainDeepAnchorSql({ before, after }, anchorKey);
}

/**
 * Sparse (aggregate/far-zoom) band: the production ROOT-LEVEL statement
 * (PgStore.rootStartPage — roots only, 2-column key order), the sparse shape
 * of the same eligibility/keyset algebra.
 */
export function explainSparseSql({ after = 160 } = {}) {
  const limit = after + overscanRows(0, after) + 2; // rootStartPage reads after+2
  return `EXPLAIN (ANALYZE, BUFFERS)
SELECT ${FLAT_COLS}
${FLAT_FROM}
WHERE ${productionEligibility()}
  AND n.kind = 'Root'
ORDER BY n.root_sort_key, n.root_id ASC
LIMIT ${limit};`;
}

/** Journal-contention + claim-lock sampling during the hold (pg_stat_activity).
 *  NOT best-effort: the caller requires a non-zero sample count (gate). */
export async function sampleDbContention(pg, { durationMs = 30000 } = {}) {
  const out = { samples: 0, waits: [], lockWaits: [], startedAt: Date.now(), endedAt: 0 };
  const end = Date.now() + durationMs;
  while (Date.now() < end) {
    try {
      const rows = await pg.backends();
      out.samples += 1;
      for (const r of rows) {
        const [, state, waitType, waitEvent, query] = r;
        if (waitType && waitType !== "Client") {
          out.waits.push({ state, waitType, waitEvent, q: (query ?? "").slice(0, 120) });
        }
        if (/FOR UPDATE|advisory/i.test(query ?? "")) {
          out.lockWaits.push({ state, waitType: waitType ?? "", waitEvent: waitEvent ?? "", q: (query ?? "").slice(0, 120) });
        }
      }
    } catch { /* bounded miss */ }
    await sleep(1000);
  }
  out.endedAt = Date.now();
  // Trim: keep at most 200 evidence rows (sanitized, bounded).
  out.waits = out.waits.slice(0, 200);
  out.lockWaits = out.lockWaits.slice(0, 200);
  out.waitCount = out.waits.length;
  out.lockWaitCount = out.lockWaits.length;
  return out;
}

/**
 * Claim-lock evidence: sample pg_stat_activity/pg_locks WHILE claim cycles
 * run, capturing row-lock waits on the conversations authority row and any
 * blocking pairs. Bounded; empty is recorded (the caller gates on samples).
 */
export async function sampleClaimLocks(pg, { durationMs = 30000 } = {}) {
  const out = { samples: 0, lockWaits: [], blocking: [], startedAt: Date.now(), endedAt: 0 };
  const end = Date.now() + durationMs;
  while (Date.now() < end) {
    try {
      const rows = await pg.backends();
      out.samples += 1;
      for (const r of rows) {
        const [pid, state, waitType, waitEvent, query] = r;
        if (/conversations/i.test(query ?? "") && waitType === "Lock") {
          out.lockWaits.push({ pid, state, waitEvent: waitEvent ?? "", q: (query ?? "").slice(0, 120) });
          const blockers = await pg.blockingPids(parseInt(pid, 10));
          if (blockers.length > 0) out.blocking.push({ waiting: parseInt(pid, 10), blockers });
        }
      }
    } catch { /* bounded miss */ }
    await sleep(500);
  }
  out.endedAt = Date.now();
  out.lockWaits = out.lockWaits.slice(0, 100);
  out.blocking = out.blocking.slice(0, 100);
  return out;
}

/**
 * In-page badge-change observer (installed BEFORE the claim command is sent):
 * watches the progressive surface for the target root's claim badge reaching
 * the expected revision and records the wall-clock moment of the ACTUAL badge
 * change (page-side Date.now(); same machine clock as the host). The latency
 * is computed host-side against the conservative command timestamp — never
 * after slow SQL round-trips.
 */
export async function installBadgeObserver(page, { nodeId, convId, rev, owner = null, timeoutMs = 20000 }) {
  await page.evaluate(({ nodeId, convId, rev, owner, timeoutMs }) => {
    if (window.__dfScaleBadgeTimer) clearTimeout(window.__dfScaleBadgeTimer);
    if (window.__dfScaleBadgeObs) { try { window.__dfScaleBadgeObs.disconnect(); } catch { /* ok */ } }
    window.__dfScaleBadgeAt = null;
    const scan = () => {
      if (window.__dfScaleBadgeAt !== null) return true;
      const row = document.querySelector(`[data-m2-id="${nodeId}"]`)
        ?? document.querySelector(`[data-node="${convId}"]`);
      if (!row) return false;
      const badge = row.querySelector("[data-claim-rev]")
        ?? document.querySelector(`[data-node="${convId}"] [data-claim-rev]`);
      if (!badge || badge.getAttribute("data-claim-rev") !== String(rev)) return false;
      // EXACT visible OWNER (not just the revision): the badge's data-claim-owner
      // sibling must equal the claim actor (it is EMPTY for a free row). This
      // pins the visible state DURING the claim hold — the owner is the actor
      // that claimed, at the exact target revision.
      if (owner !== undefined && owner !== null) {
        const ownerEl = row.querySelector("[data-claim-owner]")
          ?? document.querySelector(`[data-node="${convId}"] [data-claim-owner]`);
        if (!ownerEl || ownerEl.getAttribute("data-claim-owner") !== String(owner)) return false;
      }
      window.__dfScaleBadgeAt = Date.now(); // actual badge-change moment
      return true;
    };
    window.__dfScaleBadgeObs = new MutationObserver(() => { scan(); });
    window.__dfScaleBadgeObs.observe(document.body, {
      subtree: true, childList: true, attributes: true,
      attributeFilter: ["data-claim-rev", "data-claim-owner", "data-node", "data-m2-id"],
    });
    scan(); // in case the badge is already at the target revision
    window.__dfScaleBadgeTimer = setTimeout(() => {
      try { window.__dfScaleBadgeObs?.disconnect(); } catch { /* ok */ }
    }, timeoutMs);
  }, { nodeId, convId, rev, owner, timeoutMs });
}

/** Read the observer-captured badge-change timestamp (null when never seen). */
export async function readBadgeTimestamp(page) {
  return page.evaluate(() => window.__dfScaleBadgeAt ?? null);
}

export { sleep };
