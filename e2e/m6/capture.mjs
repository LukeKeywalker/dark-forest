// M6 paired capture — drives BOTH real frontends against the synthetic
// isolated loopback server with ONE identical frozen configuration per pair:
// viewport, device pixel ratio, reduced motion, timezone, frozen clock,
// theme, dashboard font, selected node and settling rule. Owned by e2e/m6
// (worker A). Every check below MEASURES the live page (no guessed values):
// frozen clock, zoom readout, DPR, canvas buffer ratio, resolved font,
// theme attribute, selection state, connection state and page errors.
//
// REWRITE selection goes through the REAL visible GL card: the scene
// publishes per-frame pick rects as `window.__dfHits` (CSS pixels relative
// to .progressive-canvas — ProgressiveScene.publishHits). The harness waits
// for a STABLE hit rect for the selected node, clicks the REAL point inside
// the canvas and confirms selection through the app's own state (the row's
// data-selected attribute + .summary + [data-history-row] readiness) — the
// accessible band list is hidden by default and is NEVER used to select.
//
// The two surfaces are deliberately different renderers (the original
// dashboard draws SVG cards; the rewrite draws a real WebGL2 progressive
// scene), so pixel-identity is NOT the contract. The contract is:
//   - identical fixture data on both sides,
//   - identical capture configuration,
//   - structural agreement (same node ids, same selection, both connected,
//     both non-blank, zero page errors, zero external requests),
//   - saved originals + labeled full-width side-by-side + pixel diff as
//     EVIDENCE, with sampled graph landmarks in metrics.json.
import { chromium } from "playwright";
import { watchHealth, requireHealthy, PAGE_SIDE } from "./connection-gate.mjs";
// A17: motion.mjs (L) imports the gate symbols FROM capture.mjs — re-export.
export { watchHealth, requireHealthy };

// Software WebGL2 only (same argument set the shared e2e harness verified
// against the pinned Playwright Chromium; no GPU).
export const BROWSER_ARGS = [
  "--use-gl=angle",
  "--use-angle=swiftshader",
  "--enable-unsafe-swiftshader",
  "--disable-gpu",
  "--force-color-profile=srgb",
  "--disable-lcd-text",
];

export const THEMES = ["forest", "gruv-light", "gruv-dark", "paper", "ink", "crt"];
export const FONTS = ["proportional", "monospace"];

export const CAPTURE_DEFAULTS = Object.freeze({
  viewport: { width: 1920, height: 1080 }, // representative desktop baseline
  deviceScaleFactor: 1,
  reducedMotion: "reduce",
  timezoneId: "UTC",
  theme: "forest",
  font: "monospace",
});

/** Settling rule: min wait, then screenshots every intervalMs until `stable`
 *  consecutive buffers are byte-identical (bounded by maxWaitMs). Returns the
 *  settled buffer and the measured settle time. */
export async function settleScreenshot(page, {
  minWaitMs = 750, intervalMs = 250, maxWaitMs = 10000, stable = 3,
} = {}) {
  // A17 fix: an UNMARKED page is a harness error — every real caller marks
  // via watchHealth before goto. Silently skipping the gate on an unmarked
  // page would hide connection failures; fail closed instead.
  const side = PAGE_SIDE.get(page);
  if (!side) {
    throw new Error("settleScreenshot: page not marked by watchHealth (PAGE_SIDE missing) — refusing to settle an un-gated page");
  }
  const gateShot = async (when) => {
    const res = await requireHealthy(page, side, `settle-${when}`, { soft: true });
    if (!res.ok) {
      const err = new Error(`connection gate ${side}/settle-${when}: ${JSON.stringify(res)}`);
      err.health = res;
      throw err;
    }
  };
  const start = Date.now();
  await page.waitForTimeout(minWaitMs);
  let last = null;
  let stableCount = 0;
  for (;;) {
    await gateShot("before");
    const shot = await page.screenshot();
    await gateShot("after");
    if (last && shot.equals(last)) stableCount += 1;
    else stableCount = 1;
    last = shot;
    if (stableCount >= stable) {
      return { buffer: shot, settleMs: Date.now() - start, iterations: stableCount + 1 };
    }
    if (Date.now() - start > maxWaitMs) {
      throw new Error(`settle timeout: screenshots still changing after ${maxWaitMs}ms`);
    }
    await page.waitForTimeout(intervalMs);
  }
}

/** Frozen wall clock for a page — install BEFORE goto via
 *  `await freezeClock(page, fixture)` (exported for the later matrix).
 *
 *  A4 correction: Playwright's `page.clock.setFixedTime` installs FAKE
 *  TIMERS whose requestAnimationFrame id (1000000000000) makes the Scala.js
 *  debug runtime's requestDraw throw an Int ClassCastException BEFORE any
 *  WebSocket connects. This helper freezes ONLY the wall clock: a Proxy over
 *  the native Date that (a) forwards EVERY real constructor argument
 *  untouched (parse/UTC/prototype/instanceof semantics preserved — instances
 *  are native Dates), (b) returns the frozen instant for no-arg construction
 *  and for `Date()` function calls, (c) freezes `Date.now()`, while real
 *  requestAnimationFrame, setTimeout/setInterval and performance.now keep
 *  running natively. No app script or DOM is overridden. */
export async function freezeClock(page, fixture) {
  await page.addInitScript((frozenSeconds) => {
    const NativeDate = Date;
    const frozenMs = frozenSeconds * 1000;
    const Wrapped = new Proxy(NativeDate, {
      construct(target, args) {
        // All real arguments forward verbatim; only the no-arg form is frozen.
        return args.length === 0 ? new target(frozenMs) : new target(...args);
      },
      apply(target, thisArg, args) {
        // Date() as a function: frozen string for the no-arg call, native
        // behavior for anything else.
        return args.length === 0
          ? new NativeDate(frozenMs).toString()
          : Reflect.apply(target, thisArg, args);
      },
    });
    Wrapped.now = () => frozenMs;
    Wrapped.parse = NativeDate.parse.bind(NativeDate);
    Wrapped.UTC = NativeDate.UTC.bind(NativeDate);
    Object.defineProperty(window, "Date", {
      value: Wrapped, writable: true, configurable: true,
    });
  }, fixture.frozenNowSeconds);
}

export function attachDiagnostics(page, bucket, limit = 60) {
  page.on("console", (msg) => {
    if (bucket.length < limit) bucket.push({ kind: "console", type: msg.type(), text: msg.text().slice(0, 400) });
  });
  page.on("pageerror", (err) => {
    if (bucket.length < limit) bucket.push({ kind: "pageerror", text: String(err).slice(0, 400) });
  });
}

/** Measured frozen-configuration facts from the live page (no guessing). */
export async function measureEnvironment(page, fixture, config) {
  return page.evaluate((expected) => {
    const root = document.documentElement;
    const zoom = document.querySelector("#zoom-level");
    const canvas = document.querySelector("canvas.progressive-canvas")
      ?? document.querySelector("canvas.forest-canvas");
    const canvasBox = canvas ? canvas.getBoundingClientRect() : null;
    return {
      clockNowSeconds: Date.now() / 1000,
      clockFrozen: Date.now() / 1000 === expected.frozenNowSeconds,
      dpr: window.devicePixelRatio,
      dprExpected: expected.deviceScaleFactor,
      theme: root.getAttribute("data-theme"),
      fontAttr: root.getAttribute("data-font"),
      fontFamily: getComputedStyle(document.body).fontFamily,
      firaCodeAvailable: document.fonts?.check?.('16px "Fira Code"') ?? null,
      zoomLevel: zoom ? zoom.textContent.trim() : null,
      // A13: honest connection readout on BOTH sides — the rewrite carries
      // [data-connection]; the ORIGINAL carries #connection text ("Live").
      // Legacy value is lowercased so assertions compare "live".
      connection: document.querySelector("[data-connection]")?.getAttribute("data-connection")
        ?? (document.querySelector("#connection")?.textContent?.trim().toLowerCase() ?? null),
      canvasCssSize: canvasBox ? { width: canvasBox.width, height: canvasBox.height } : null,
      canvasBuffer: canvas ? { width: canvas.width, height: canvas.height } : null,
    };
  }, { frozenNowSeconds: fixture.frozenNowSeconds, deviceScaleFactor: config.deviceScaleFactor });
}

/** Sampled graph landmarks (SVG card rects, depths, parents) — legacy side. */
export async function legacyLandmarks(page) {
  return page.evaluate(() => {
    const rect = (el) => {
      const r = el.getBoundingClientRect();
      return { x: Math.round(r.x * 10) / 10, y: Math.round(r.y * 10) / 10,
        width: Math.round(r.width * 10) / 10, height: Math.round(r.height * 10) / 10 };
    };
    const cards = [...document.querySelectorAll("#forest [data-node]")];
    const viewport = document.querySelector("#viewport");
    const details = document.querySelector("#details");
    const zoom = document.querySelector("#zoom-level");
    const toolbar = zoom ? zoom.closest(".toolbar-actions, .toolbar, [role='group'], header, div") : null;
    return {
      workspaceHeight: viewport ? viewport.scrollHeight : null,
      workspaceRect: viewport ? rect(viewport) : null,
      inspectorRect: details ? rect(details) : null,
      toolbarRect: toolbar ? rect(toolbar) : null,
      cardCount: cards.length,
      cards: cards.slice(0, 80).map((el) => {
        const shell = el.querySelector(".shell") ?? el;
        return {
          id: el.dataset.node,
          depth: el.dataset.depth === undefined ? null : Number(el.dataset.depth),
          parent: el.dataset.parent ?? null,
          rect: rect(shell),
        };
      }),
      depthHistogram: cards.reduce((acc, el) => {
        const d = el.dataset.depth === undefined ? "none" : el.dataset.depth;
        acc[d] = (acc[d] ?? 0) + 1;
        return acc;
      }, {}),
      historyReady: /event[s]? · Newest first/.test(document.querySelector("#details")?.textContent ?? ""),
      historyRowCount: document.querySelectorAll("#details [data-history-key]").length,
    };
  });
}

/** Open one isolated context: frozen config + BOTH persistence seeds +
 *  loopback-only request routing (external calls are blocked and counted). */
export async function openContext(config, server, { seedUiState = false, blocked = null } = {}) {
  const browser = await chromium.launch({ headless: true, args: BROWSER_ARGS });
  const context = await browser.newContext({
    viewport: config.viewport ?? CAPTURE_DEFAULTS.viewport,
    deviceScaleFactor: config.deviceScaleFactor ?? CAPTURE_DEFAULTS.deviceScaleFactor,
    reducedMotion: config.reducedMotion ?? CAPTURE_DEFAULTS.reducedMotion,
    timezoneId: config.timezoneId ?? CAPTURE_DEFAULTS.timezoneId,
    // A7 matrix: coarse-touch mobile graphs (tap selection) — frozen config
    // fact supplied by the scenario, never guessed at run time.
    hasTouch: config.hasTouch ?? false,
    isMobile: config.isMobile ?? false,
  });
  await context.addInitScript(({ theme, font, seedUiState }) => {
    // The ORIGINAL persistence keys, read by preferences.js (legacy) and by
    // M4Palette saved()/savedFont() where the bundle supports them.
    try { window.localStorage.setItem("darkforest.theme", theme); } catch { /* optional */ }
    try { window.localStorage.setItem("darkforest.font", font); } catch { /* optional */ }
    if (seedUiState) {
      // UiState.Saved shape: version must equal UiState.Version (5); every
      // other key is optional with frozen defaults (palette only). The
      // rewrite applies the saved palette through its OWN restore path at
      // mount — the harness only seeds the persistence input, never the
      // rendered page.
      try {
        window.sessionStorage.setItem("darkforest.ui",
          JSON.stringify({ version: 5, palette: theme }));
      } catch { /* optional */ }
    }
    // NOTE: the dashboard FONT is seeded through the ORIGINAL localStorage
    // key only; a fresh link (rebuilt bundle) applies the saved font itself
    // at mount (M4Palette.savedFont). No rendered-page attribute overrides.
  }, { theme: config.theme ?? CAPTURE_DEFAULTS.theme, font: config.font ?? CAPTURE_DEFAULTS.font, seedUiState });

  // LOOPBACK-ONLY: every page request must target the synthetic server
  // origin; anything else is aborted and counted (the harness and the fake
  // server both refuse external traffic).
  const allowedOrigin = server.origin;
  await context.route("**/*", (route) => {
    const url = route.request().url();
    let origin = null;
    try { origin = new URL(url).origin; } catch { /* malformed */ }
    if (origin === allowedOrigin) { route.continue(); return; }
    if (blocked) blocked.push({ url: url.slice(0, 200) });
    route.abort();
  });

  const origClose = context.close.bind(context);
  context.close = async () => {
    try { await origClose(); } finally { await browser.close().catch(() => {}); }
  };
  return context;
}

/** Open the ORIGINAL dashboard frontend (darkforest/web/static) over the
 *  loopback route with the frozen configuration and the synthetic SSE feed. */
export async function captureLegacy({ server, fixture, config, selectedId }) {
  const blocked = [];
  const context = await openContext(config, server, { seedUiState: false, blocked });
  const diagnostics = [];
  let page = null;
  let phase = "pre-goto";
  try {
    page = await context.newPage();
    attachDiagnostics(page, diagnostics);
    // A4: frozen WALL clock only (real RAF/timers/performance.now preserved —
    // Playwright fake timers crash the Scala.js debug runtime pre-WS).
    await freezeClock(page, fixture);
    // A16: install the latched connection watcher BEFORE any navigation.
    await watchHealth(page, "legacy");
    PAGE_SIDE.set(page, "legacy");
    phase = "goto";
    await page.goto(`${server.origin}/legacy/`, { waitUntil: "domcontentloaded" });
    phase = "readiness";
    // The real EventSource feed delivers the deterministic snapshot.
    await page.waitForSelector("#forest [data-node]", { timeout: 15000 });
    await page.waitForFunction(
      () => document.querySelector("#connection")?.textContent?.trim() === "Live",
      null, { timeout: 10000 },
    );
    const health = [];
    await healthGate(health, page, "legacy", "readiness");
    phase = "select";
    const cardCount = await page.locator("#forest [data-node]").count();
    // A7 `default` scenario: NO click at all — selection/history phases are
    // skipped (not weakened: they still run for every selected capture).
    if (selectedId) {
      // Select the paired node exactly like the existing UI tests do.
      await page.click(`#forest [data-node="${cssSafe(selectedId)}"]`);
      await page.waitForSelector(`#details[data-node="${cssSafe(selectedId)}"]`, { timeout: 10000 });
      phase = "history-readiness";
      // History readiness is MEASURED: the inspector announces "N events ·
      // Newest first" once the synthetic history page has loaded.
      await page.waitForFunction(
        () => /event[s]? · Newest first/.test(document.querySelector("#details")?.textContent ?? ""),
        null, { timeout: 10000 },
      );
      await healthGate(health, page, "legacy", "post-select");
    }
    phase = "settle";
    await healthGate(health, page, "legacy", "pre-settle");
    const { buffer, settleMs, iterations } = await settleScreenshot(page);
    await healthGate(health, page, "legacy", "post-settle");
    phase = "measure";
    const measured = await measureEnvironment(page, fixture, config);
    const landmarks = await legacyLandmarks(page);
    const dom = await page.evaluate(() => ({
      rootIds: [...document.querySelectorAll('#forest [data-depth="0"]')]
        .map((el) => el.dataset.node),
      selected: document.querySelector("#forest .card.selected, #forest [data-node].selected")?.dataset.node ?? null,
      detailsNode: document.querySelector("#details")?.dataset.node ?? null,
    }));
    await healthGate(health, page, "legacy", "final");
    return { buffer, settleMs, iterations, cardCount, dom, measured, landmarks, blocked, diagnostics, health };
  } catch (err) {
    // A17: assess health on EVERY failure catch so transport facts survive
    // even when the throwing step was not a gate.
    if (!err.health && page) {
      try {
        err.health = await requireHealthy(page, "legacy", phase, { soft: true });
      } catch { /* page already gone */ }
    }
    await attachFailureDiagnostic(err, page, phase, diagnostics);
    throw err;
  } finally {
    await context.close().catch(() => {});
  }
}

/** Wait for a STABLE `__dfHits` entry for `nodeId` (per-frame pick rects,
 *  CSS px relative to .progressive-canvas) and return it plus the canvas box. */
export async function waitForStableHit(page, nodeId, { timeoutMs = 15000, intervalMs = 250 } = {}) {
  const deadline = Date.now() + timeoutMs;
  let lastJson = null;
  for (;;) {
    const state = await page.evaluate(() => {
      const canvas = document.querySelector("canvas.progressive-canvas")
        ?? document.querySelector("canvas.forest-canvas");
      if (!canvas) return null;
      const box = canvas.getBoundingClientRect();
      let hits = null;
      try { hits = JSON.parse(window.__dfHits ?? "null"); } catch { hits = null; }
      return { hits: Array.isArray(hits) ? hits : null, box: { x: box.x, y: box.y, width: box.width, height: box.height } };
    });
    if (state && state.hits) {
      const hit = state.hits.find((h) => h && h.id === nodeId);
      if (hit && Number.isFinite(hit.x) && Number.isFinite(hit.y)
          && Number.isFinite(hit.w) && Number.isFinite(hit.h) && hit.w > 0 && hit.h > 0) {
        const json = JSON.stringify(hit);
        if (lastJson === json) {
          return { hit, box: state.box, hitCount: state.hits.length };
        }
        lastJson = json;
      }
    }
    if (Date.now() > deadline) {
      throw new Error(`no stable __dfHits rect for ${nodeId} within ${timeoutMs}ms`);
    }
    await page.waitForTimeout(intervalMs);
  }
}

/** Open the REAL compiled Scala.js frontend (browser/web + dist bundle) over
 *  the loopback route against the fake wire server (real WebSocket, real
 *  WebGL2 scene — not a mocked render). Selection clicks the REAL visible GL
 *  card via __dfHits — never the (hidden-by-default) accessible list. */
export async function captureRewrite({ server, fixture, config, selectedId }) {
  // The rewrite restores the saved palette through the versioned UiState
  // (sessionStorage "darkforest.ui", version 5) at mount; the ORIGINAL
  // dashboard reads the localStorage key directly. Seed BOTH persistence
  // paths so the SAME saved theme applies to both frontends (the
  // fresh-mount localStorage->rewrite carryover gap is reported separately).
  const blocked = [];
  const context = await openContext(config, server, { seedUiState: true, blocked });
  const diagnostics = [];
  const health = [];
  let page = null;
  let phase = "pre-goto";
  try {
    page = await context.newPage();
    attachDiagnostics(page, diagnostics);
    // A4: frozen WALL clock only (real RAF/timers/performance.now preserved —
    // Playwright fake timers crash the Scala.js debug runtime pre-WS).
    await freezeClock(page, fixture);
    await watchHealth(page, "rewrite");
    PAGE_SIDE.set(page, "rewrite");
    phase = "goto";
    await page.goto(`${server.origin}/rewrite/`, { waitUntil: "domcontentloaded" });
    phase = "readiness";
    await page.waitForSelector("#dark-forest-root .darkforest-screen", { timeout: 20000 });
    // A16: wait for CONNECTED **or** an explicit refusal/notice — a refusal
    // must reach the fail-closed gate immediately instead of timing out
    // silently (the 095029Z false-green shape).
    await Promise.race([
      page.waitForSelector('[data-connection="connected"]', { timeout: 20000 }),
      // A17: refusal probe is the [data-connection] VISIBLE DIV text (exact
      // refusal surface), never [data-notice] (unrelated notices).
      page.waitForFunction(
        () => /refused|badRequest/i.test(
          document.querySelector("[data-connection]")?.textContent ?? ""),
        null, { timeout: 20000 }),
    ]);
    // A17: gate BEFORE expecting M2 rows — the first latched/refusal fact
    // surfaces during readiness instead of after a rows wait that never ends.
    await healthGate(health, page, "rewrite", "readiness");
    await page.waitForSelector('[data-m2="active"]', { timeout: 20000 });
    // Interrupt a rows wait on a malformed row: refusal notice wins the race
    // so history-string yields err.health.detail (badRequest), not a timeout.
    await Promise.race([
      page.waitForFunction(
        () => document.querySelectorAll("[data-m2-id]").length > 0,
        null, { timeout: 20000 }),
      page.waitForFunction(
        () => /refused|badRequest/i.test(
          (document.querySelector("[data-connection]")?.textContent ?? "") +
          (document.querySelector("[data-notice]")?.textContent ?? "")),
        null, { timeout: 20000 }),
    ]);
    phase = "gl-hit";
    let point = null;
    let stableHit = null;
    let hitCount = null;
    // A7 `default` scenario: NO click — selection/history phases skipped.
    if (selectedId) {
      // REAL GL card click: stable hit rect -> real mouse point inside the
      // canvas -> the app's own picking selects the node.
      const hit = await waitForStableHit(page, selectedId);
      stableHit = hit.hit;
      hitCount = hit.hitCount;
      phase = "select";
      // The pick rect lives on `hit.hit` (== stableHit); `hit` itself is the
      // {hit, box, hitCount} wrapper — using hit.x directly yields NaN.
      point = {
        x: hit.box.x + stableHit.x + stableHit.w / 2,
        y: hit.box.y + stableHit.y + stableHit.h / 2,
      };
      await page.mouse.click(point.x, point.y);
      await page.waitForFunction(
        (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
        selectedId, { timeout: 10000 },
      );
      phase = "history-readiness";
      // A17: readiness RACES the health watch — a malformed history page
      // yields health facts promptly instead of a blind timeout, and no
      // timeout is ever success. Success STILL requires the real summary
      // and real [data-history-row] rows.
      const healthFailed = () =>
        window.__dfHealthWatch?.firstFailure != null ||
        /refused|badRequest/i.test(
          document.querySelector("[data-connection]")?.textContent ?? "");
      await Promise.race([
        page.waitForFunction(
          () => (document.querySelector(".summary")?.textContent ?? "").trim().length > 0,
          null, { timeout: 10000 },
        ),
        page.waitForFunction(healthFailed, null, { timeout: 10000 }),
      ]);
      await Promise.race([
        page.waitForFunction(
          () => document.querySelectorAll("[data-history-row]").length > 0,
          null, { timeout: 10000 },
        ),
        page.waitForFunction(healthFailed, null, { timeout: 10000 }),
      ]);
      // Measured visible history rows: success fact AND failure evidence.
      const visibleHistoryRows = await page.evaluate(() =>
        [...document.querySelectorAll("[data-history-row]")]
          .filter((r) => r.getBoundingClientRect().height > 0).length);
      // Explicit gate BEFORE any further interaction; the measured count
      // rides any failure detail.
      try {
        await healthGate(health, page, "rewrite", "post-select");
      } catch (err) {
        err.message = `${err.message} (visibleHistoryRows=${visibleHistoryRows})`;
        throw err;
      }
      if (visibleHistoryRows === 0) {
        throw new Error("history readiness: no visible [data-history-row] after the health race (fail closed)");
      }
    }
    phase = "gl-check";
    // Real WebGL2 nonblank check on the progressive canvas (shared-harness
    // semantics: active context + resized drawing buffer + >= 2 colors).
    const gl = await page.evaluate(() => {
      const c = document.querySelector('[data-m2="active"] canvas.progressive-canvas')
        ?? document.querySelector("canvas.forest-canvas");
      if (!c) return { found: false };
      return {
        found: true,
        hasContext: !!c.getContext("webgl2"),
        width: c.width,
        height: c.height,
      };
    });
    if (!gl.found || !gl.hasContext || gl.width <= 300) {
      throw new Error(`rewrite WebGL2 scene not active: ${JSON.stringify(gl)}`);
    }
    phase = "settle";
    await healthGate(health, page, "rewrite", "pre-settle");
    const { buffer, settleMs, iterations } = await settleScreenshot(page);
    await healthGate(health, page, "rewrite", "post-settle");
    phase = "measure";
    const measured = await measureEnvironment(page, fixture, config);
    const landmarks = await page.evaluate(() => {
      const rect = (el) => {
        if (!el) return null;
        const r = el.getBoundingClientRect();
        return { x: Math.round(r.x * 10) / 10, y: Math.round(r.y * 10) / 10,
          width: Math.round(r.width * 10) / 10, height: Math.round(r.height * 10) / 10 };
      };
      let hits = null;
      try { hits = JSON.parse(window.__dfHits ?? "null"); } catch { hits = null; }
      const canvas = document.querySelector("canvas.progressive-canvas");
      const rows = [...document.querySelectorAll("[data-m2-id]")];
      const reset = document.querySelector('[data-action="zoom-reset"]');
      const region = document.querySelector('[data-region="progressive"]');
      return {
        canvasRect: rect(canvas),
        regionRect: rect(region),
        toolbarRect: reset ? rect(reset.closest(".toolbar, .m2-controls, div")) : null,
        inspectorRect: rect(document.querySelector('[data-inspector]')) ?? rect(region),
        hitCount: Array.isArray(hits) ? hits.length : null,
        hits: Array.isArray(hits) ? hits.slice(0, 80) : null,
        rowCount: rows.length,
        rows: rows.slice(0, 20).map((el) => ({
          id: el.getAttribute("data-m2-id"),
          selected: el.getAttribute("data-selected"),
          rect: rect(el),
        })),
        summary: (document.querySelector(".summary")?.textContent ?? "").trim().slice(0, 300),
        historyRowCount: document.querySelectorAll("[data-history-row]").length,
        cameraScale: region?.getAttribute("data-camera-scale") ?? null,
        stage: region?.getAttribute("data-stage") ?? null,
      };
    });
    await healthGate(health, page, "rewrite", "final");
    return {
      buffer, settleMs, iterations, gl, clickPoint: point, stableHit, hitCount,
      measured, landmarks, blocked, diagnostics, health,
    };
  } catch (err) {
    if (!err.health && page) {
      try {
        err.health = await requireHealthy(page, "rewrite", phase, { soft: true });
      } catch { /* page already gone */ }
    }
    await attachFailureDiagnostic(err, page, phase, diagnostics);
    throw err;
  } finally {
    await context.close().catch(() => {});
  }
}

/** Diagnostic screenshot for failures AFTER page.goto (readiness/select/
 *  settle/measure phases): synthetic page content only — no secrets,
 *  credentials or logs; bounded console/pageerror excerpt attached. */
async function attachFailureDiagnostic(err, page, phase, diagnostics) {
  if (!page || phase === "pre-goto" || phase === "goto") return;
  err.m6Diagnostic = { phase, consoleExcerpt: diagnostics.slice(0, 20) };
  try {
    err.m6Diagnostic.buffer = await page.screenshot();
  } catch { /* page already gone */ }
}

function cssSafe(id) {
  // Fixture ids are [A-Za-z0-9._:-]; inside a quoted attribute selector
  // value none of those characters need escaping. Refuse anything else.
  if (!/^[A-Za-z0-9._:-]{1,180}$/.test(id)) throw new Error(`unsafe selector id: ${id}`);
  return id;
}

/** A16 connection gate: measured + latched health fact at a named phase.
 *  Fail-closed — an unhealthy side throws with err.health attached so the
 *  caller records side/phase/reason evidence instead of a false green. */
async function healthGate(health, page, side, phase) {
  const res = await requireHealthy(page, side, phase, { soft: true });
  health.push(res);
  if (!res.ok) {
    const err = new Error(`connection gate ${side}/${phase}: ${JSON.stringify(res)}`);
    err.health = res;
    throw err;
  }
  return res;
}
