// M6 paired-baseline compare — CLI. Builds ONE deterministic fixture, serves
// it to BOTH real frontends on synthetic isolated loopback routes (fake
// Canvas only: no DB, no real Canvas, no external calls), captures paired
// desktop screenshots under a frozen configuration, and saves the evidence
// set under a FRESH private target/verification/m6-pairs-* directory:
//
//   fixture.json / legacy-snapshot.json / m2-records.json  (inputs, hashed)
//   original-legacy.png / original-rewrite.png             (both originals)
//   side-by-side.png                                       (labeled pair)
//   diff.png + diff metrics                                (pixel evidence)
//   metrics.json / manifest.json / paths.json              (run record)
//   failure.json                                           (only on failure)
//
// Owned by e2e/m6 (worker A). Read-only everywhere else: the original
// dashboard static assets and the compiled browser/web bundle are served,
// never modified. No sbt/compile/link jobs — the existing optimized bundle
// (browser/web/dist/main.js) is consumed as an available static asset and
// its SHA-256 is pinned in the manifest.
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { execFileSync } from "node:child_process";
import { buildFixture, assertFixtureShape, toM2Records, toLegacySnapshot, defaultSelectedNode } from "./fixture.mjs";
import { startFakeServer, FAULT_MODES } from "./fake-server.mjs";
import { captureLegacy, captureRewrite, THEMES } from "./capture.mjs";
import { census, diffImages, encodeRgbaPng, sha256 } from "./pngcodec.mjs";
import { decodePngRaw } from "./pngcodec.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(HERE, "../..");
const VERIFICATION_ROOT = path.join(REPO_ROOT, "target/verification");

function parseArgs(argv) {
  const args = { seed: 20261224, theme: "forest", font: "monospace", selected: null, viewport: "1920x1080", dpr: 1, out: null, scenario: "selected", fault: null };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const next = () => {
      const v = argv[++i];
      if (v === undefined) throw new Error(`missing value for ${a}`);
      return v;
    };
    if (a === "--seed") args.seed = Number(next());
    else if (a === "--theme") args.theme = next();
    else if (a === "--font") args.font = next();
    else if (a === "--selected") args.selected = next();
    else if (a === "--viewport") args.viewport = next();
    else if (a === "--dpr") args.dpr = Number(next());
    else if (a === "--out") args.out = next();
    else if (a === "--scenario") args.scenario = next();
    else if (a === "--fault") args.fault = next();
    else throw new Error(`unknown argument: ${a}`);
  }
  if (!Number.isInteger(args.seed) || args.seed < 0) throw new Error("--seed must be a non-negative integer");
  if (!THEMES.includes(args.theme)) throw new Error(`--theme must be one of ${THEMES.join(", ")}`);
  if (!["proportional", "monospace"].includes(args.font)) {
    throw new Error("--font must be 'proportional' or 'monospace' (the ORIGINAL darkforest.font vocabulary)");
  }
  const vp = /^(\d{3,4})x(\d{3,4})$/.exec(args.viewport);
  if (!vp) throw new Error("--viewport must be WxH (e.g. 1920x1080)");
  if (![1, 2].includes(args.dpr)) throw new Error("--dpr must be 1 or 2");
  if (!["selected", "default"].includes(args.scenario)) {
    throw new Error("--scenario must be 'selected' (baseline) or 'default' (no click)");
  }
  if (args.fault !== null && !FAULT_MODES.includes(args.fault)) {
    throw new Error(`--fault must be one of ${FAULT_MODES.join(", ")} (bounded dedicated negatives)`);
  }
  args.viewport = { width: Number(vp[1]), height: Number(vp[2]) };
  return args;
}

function utcStamp(date = new Date()) {
  return date.toISOString().replace(/\.\d{3}Z$/, "Z").replace(/[-:]/g, "");
}

function gitCommit() {
  if (process.env.DF_NO_GIT === "1") return null;
  try {
    return execFileSync("git", ["rev-parse", "HEAD"], { cwd: REPO_ROOT, encoding: "utf8" }).trim();
  } catch {
    return null; // evidence-only field; never fatal
  }
}

function fileSha(rel) {
  try {
    return sha256(fs.readFileSync(path.join(REPO_ROOT, rel)));
  } catch {
    return null;
  }
}

/** Labeled side-by-side composite rendered by the browser itself (real text
 *  labels): each ORIGINAL is shown at its FULL captured width side by side
 *  (no squeezing into half-size frames, no dead band under the pair). */
export async function renderSideBySide(legacyPng, rewritePng, labels, outPath, captureWidth) {
  const { chromium } = await import("playwright");
  const imgWidth = captureWidth;
  const gap = 24;
  const canvasWidth = imgWidth * 2 + gap * 3;
  const html = `<!doctype html><html><head><meta charset="utf-8"><style>
    body { margin: 0; background: #101012; color: #e8e8ea; font: 14px/1.45 ui-monospace, monospace; }
    .pair { display: flex; gap: ${gap}px; padding: ${gap}px; width: ${canvasWidth}px; }
    figure { margin: 0; flex: 0 0 ${imgWidth}px; }
    figcaption { padding: 8px 2px 12px; white-space: pre-wrap; }
    img { display: block; width: ${imgWidth}px; border: 1px solid #3a3a40; }
    h1 { font-size: 15px; font-weight: 600; margin: ${gap}px; }
  </style></head><body>
    <h1>${escapeHtml(labels.title)}</h1>
    <div class="pair">
      <figure><img src="data:image/png;base64,${legacyPng.toString("base64")}">
        <figcaption>${escapeHtml(labels.left)}</figcaption></figure>
      <figure><img src="data:image/png;base64,${rewritePng.toString("base64")}">
        <figcaption>${escapeHtml(labels.right)}</figcaption></figure>
    </div></body></html>`;
  const browser = await chromium.launch({ headless: true });
  try {
    const page = await browser.newPage({ viewport: { width: canvasWidth, height: 800 } });
    await page.setContent(html, { waitUntil: "load" });
    await page.waitForTimeout(200); // image decode + layout
    // Size the viewport to the actual content so the composite has no dead
    // band (scrollHeight never falls below the viewport, so measure the
    // content box directly). `gap` crosses into the page as a SERIALIZABLE
    // ARGUMENT — page callbacks are stringified, closures never travel.
    const contentHeight = await page.evaluate((gapPx) => {
      const pair = document.querySelector(".pair");
      return Math.ceil(pair.getBoundingClientRect().bottom + gapPx);
    }, gap);
    await page.setViewportSize({ width: canvasWidth, height: Math.max(200, contentHeight) });
    await page.waitForTimeout(50);
    const buf = await page.screenshot({ fullPage: true });
    fs.writeFileSync(outPath, buf);
  } finally {
    await browser.close();
  }
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
  })[c]);
}

/**
 * A15 safety: create a NEW private evidence directory as a DIRECT child of
 * the ACTUAL target/verification (realpath — symlinked ancestors can never
 * escape), refusing any existing path (directory, file, or broken symlink),
 * created non-recursively with mode 0700 (no clobber, private by default).
 */
export function createFreshEvidenceDir(candidate, label = "dir") {
  const abs = path.isAbsolute(candidate) ? candidate : path.resolve(REPO_ROOT, candidate);
  const parent = path.dirname(abs);
  const name = path.basename(abs);
  if (!name || name === "." || name === ".." || /[\\/]/.test(name)) {
    throw new Error(`${label}: unsafe leaf name: ${candidate}`);
  }
  let realVerif;
  try {
    realVerif = fs.realpathSync(path.join(REPO_ROOT, "target/verification"));
  } catch {
    throw new Error(`${label}: target/verification is missing; refusing any path outside the checkout`);
  }
  if (parent !== realVerif) {
    throw new Error(`${label}: must be a DIRECT child of the actual target/verification (${realVerif}); refusing ${abs}`);
  }
  if (fs.lstatSync(abs, { throwIfNoEntry: false }) !== undefined) {
    throw new Error(`${label}: refusing existing path (directory, file or broken symlink): ${abs}`);
  }
  fs.mkdirSync(abs, { mode: 0o700 }); // NON-recursive, private, never clobber
  return abs;
}

export async function runPair(args, { commandLine }) {
  const runId = `m6-pairs-${utcStamp()}-seed${args.seed}`;
  // A15: CHECKOUT-ONLY private evidence — direct child of the ACTUAL
  // target/verification, fresh (never existing incl. broken symlink),
  // non-recursive 0700; never /tmp, never shared paths.
  const outDir = createFreshEvidenceDir(args.out ?? path.join(VERIFICATION_ROOT, runId), "--out");
  const startedAt = new Date().toISOString();

  // 1. Fixture: build TWICE, require byte-identical JSON (reproducibility
  //    gate), validate shape, save the inputs as evidence.
  const fixtureA = buildFixture({ seed: args.seed });
  const fixtureB = buildFixture({ seed: args.seed });
  const jsonA = JSON.stringify(fixtureA);
  if (jsonA !== JSON.stringify(fixtureB)) {
    throw new Error("fixture is not deterministic across identical builds — refusing to run");
  }
  const shape = assertFixtureShape(fixtureA);
  const fixture = fixtureA;
  // A7: `--scenario default` = fresh paired run with NO click at all; the
  // selection/history assertions below are skipped (never weakened — they
  // still run for every selected capture).
  const selectedId = args.scenario === "default" ? null : (args.selected ?? defaultSelectedNode(fixture));
  if (selectedId && !fixture.nodes.some((n) => n.id === selectedId)) {
    throw new Error(`--selected ${selectedId} is not in the fixture`);
  }
  fs.writeFileSync(path.join(outDir, "fixture.json"), JSON.stringify(fixture, null, 2) + "\n");
  fs.writeFileSync(path.join(outDir, "legacy-snapshot.json"), JSON.stringify(toLegacySnapshot(fixture), null, 2) + "\n");
  fs.writeFileSync(path.join(outDir, "m2-records.json"), JSON.stringify(toM2Records(fixture), null, 2) + "\n");

  const config = {
    viewport: args.viewport,
    deviceScaleFactor: args.dpr,
    theme: args.theme,
    font: args.font,
    reducedMotion: "reduce",
    timezoneId: "UTC",
  };

  const server = await startFakeServer(fixture, { fault: args.fault });
  let legacy = null;
  let rewrite = null;
  const failWithEvidence = (err) => {
    try {
      const failurePath = path.join(outDir, "failure.json");
      if (!fs.existsSync(failurePath)) {
        fs.writeFileSync(failurePath, JSON.stringify({
          runId, startedAt, fault: args.fault, message: String(err?.message ?? err),
          stack: err?.stack ?? null,
          legacyDiagnostics: legacy?.diagnostics ?? null,
          rewriteDiagnostics: rewrite?.diagnostics ?? null,
          health: { legacy: legacy?.health ?? null, rewrite: rewrite?.health ?? null },
          serverStats: server?.stats ?? null,
        }, null, 2) + "\n");
      }
    } catch { /* best-effort evidence only */ }
    return err;
  };

  // 2. Capture both real frontends under the frozen configuration. Each
  //    side is captured INDEPENDENTLY: a failed side contributes its phase,
  //    bounded console excerpt and (post-goto) diagnostic screenshot to the
  //    evidence, and any SUCCESSFUL side keeps its raw original; failure.json
  //    names the failed side(s). No diff/side-by-side is produced unless both
  //    sides succeeded.
  try {
  const captures = {};
  for (const [side, fn] of [["legacy", captureLegacy], ["rewrite", captureRewrite]]) {
    try {
      captures[side] = { ok: true, result: await fn({ server, fixture, config, selectedId }) };
    } catch (err) {
      captures[side] = {
        ok: false,
        phase: err?.m6Diagnostic?.phase ?? null,
        message: String(err?.message ?? err),
        consoleExcerpt: err?.m6Diagnostic?.consoleExcerpt ?? null,
        diagnosticBuffer: err?.m6Diagnostic?.buffer ?? null,
        health: err?.health ?? null,
      };
    }
  }
  legacy = captures.legacy.ok ? captures.legacy.result : null;
  rewrite = captures.rewrite.ok ? captures.rewrite.result : null;
  const failedSides = Object.entries(captures).filter(([, c]) => !c.ok);
  if (failedSides.length) {
    for (const [side, c] of failedSides) {
      if (c.diagnosticBuffer) {
        fs.writeFileSync(path.join(outDir, `diagnostic-${side}.png`), c.diagnosticBuffer);
      }
    }
    if (legacy) fs.writeFileSync(path.join(outDir, "original-legacy.png"), legacy.buffer);
    if (rewrite) fs.writeFileSync(path.join(outDir, "original-rewrite.png"), rewrite.buffer);
    fs.writeFileSync(path.join(outDir, "failure.json"), JSON.stringify({
      runId, startedAt, fault: args.fault,
      failedSides: failedSides.map(([side, c]) => ({
        side, phase: c.phase, message: c.message, consoleExcerpt: c.consoleExcerpt,
        health: c.health,
        diagnosticPng: c.diagnosticBuffer ? `diagnostic-${side}.png` : null,
      })),
      preservedSides: [legacy ? "legacy" : null, rewrite ? "rewrite" : null].filter(Boolean),
      serverStats: server.stats,
      note: "Synthetic-only evidence (fixture data on loopback); no secrets, credentials or external logs.",
    }, null, 2) + "\n");
    throw new Error(`paired capture failed on: ${failedSides.map(([s, c]) => `${s} (${c.phase ?? "pre-goto"}): ${c.message}`).join("; ")}`);
  }

  try {
    // 3. Save originals.
    fs.writeFileSync(path.join(outDir, "original-legacy.png"), legacy.buffer);
    fs.writeFileSync(path.join(outDir, "original-rewrite.png"), rewrite.buffer);

    // 4. Labeled side-by-side (full captured width per side).
    await renderSideBySide(legacy.buffer, rewrite.buffer, {
      title: `DarkForest M6 paired baseline · seed ${args.seed} · ${fixture.frozenNowSeconds} frozen clock · ` +
        `${args.viewport.width}x${args.viewport.height} @${args.dpr}x · theme ${args.theme} · font ${args.font} · scenario ${args.scenario} · selected ${selectedId ?? "(none)"}`,
      left: `ORIGINAL — darkforest/web/static (SVG dashboard) · ${legacy.cardCount} cards · settle ${legacy.settleMs}ms`,
      right: `REWRITE — browser/web dist bundle (Scala.js + WebGL2, GL hit click) · settle ${rewrite.settleMs}ms`,
    }, path.join(outDir, "side-by-side.png"), args.viewport.width);

    // 5. Pixel diff + metrics.
    const diff = diffImages(legacy.buffer, rewrite.buffer, { threshold: 12 });
    fs.writeFileSync(path.join(outDir, "diff.png"), diff.diffPng);

    // 6. Structural assertions (the paired-baseline contract). Every frozen
    //    configuration fact is MEASURED from the live pages (no guessed
    //    values); any mismatch or page error fails the run.
    const assertions = [];
    const record = (name, ok, detail) => assertions.push({ name, ok: !!ok, detail });
    const lm = legacy.landmarks;
    const rw = rewrite.landmarks;
    const legacyMeasured = legacy.measured;
    const rewriteMeasured = rewrite.measured;
    // A17: the ORIGINAL connection readout is EXACTLY "live" (lowercased
    // "Live") — no tolerance of stale/unknown states here either.
    record("legacy-connected-exactly-live", legacyMeasured.connection === "live",
      `connection=${legacyMeasured.connection}`);
    const rewriteSelectedRow = rw.rows.find((r) => r.selected === "true")?.id ?? null;

    record("legacy-renders-all-fixture-nodes", legacy.cardCount === fixture.nodes.length,
      `cards=${legacy.cardCount} expected=${fixture.nodes.length}`);
    record("legacy-roots-match-fixture",
      JSON.stringify([...legacy.dom.rootIds].sort()) ===
      JSON.stringify(fixture.nodes.filter((n) => n.kind === "canvas").map((n) => n.id).sort()),
      `rootIds=${JSON.stringify(legacy.dom.rootIds)}`);
    if (selectedId) {
      record("legacy-history-ready", lm.historyReady && lm.historyRowCount > 0,
        `ready=${lm.historyReady} rows=${lm.historyRowCount}`);
      record("legacy-selected-matches", legacy.dom.detailsNode === selectedId,
        `details=${legacy.dom.detailsNode} expected=${selectedId}`);
    }
    record("legacy-zoom-readout-100", legacyMeasured.zoomLevel === "100%",
      `zoom-level=${legacyMeasured.zoomLevel}`);
    record("legacy-clock-frozen", legacyMeasured.clockFrozen === true,
      `clockNow=${legacyMeasured.clockNowSeconds} frozen=${fixture.frozenNowSeconds}`);
    record("legacy-dpr-measured", legacyMeasured.dpr === config.deviceScaleFactor,
      `dpr=${legacyMeasured.dpr} expected=${config.deviceScaleFactor}`);
    record("legacy-theme-measured", legacyMeasured.theme === args.theme,
      `theme=${legacyMeasured.theme}`);
    record("legacy-font-measured", legacyMeasured.fontAttr === args.font,
      `data-font=${legacyMeasured.fontAttr} family=${legacyMeasured.fontFamily}`);
    record("legacy-no-page-errors",
      legacy.diagnostics.filter((d) => d.kind === "pageerror").length === 0,
      JSON.stringify(legacy.diagnostics.filter((d) => d.kind === "pageerror").slice(0, 3)));
    record("legacy-no-external-requests", legacy.blocked.length === 0,
      JSON.stringify(legacy.blocked.slice(0, 3)));

    record("rewrite-rows-nonblank", rw.rowCount > 0, `rows=${rw.rowCount}`);
    record("rewrite-webgl2-active", rewrite.gl.hasContext && rewrite.gl.width > 300, JSON.stringify(rewrite.gl));
    if (selectedId) {
      record("rewrite-gl-hit-click-selected", rewriteSelectedRow === selectedId,
        `selectedRow=${rewriteSelectedRow} expected=${selectedId} (real GL point click, not script forcing)`);
      record("rewrite-hit-inside-canvas",
        rewrite.stableHit && rw.canvasRect &&
        rewrite.stableHit.x >= 0 && rewrite.stableHit.y >= 0 &&
        rewrite.stableHit.x + rewrite.stableHit.w <= rw.canvasRect.width + 1 &&
        rewrite.stableHit.y + rewrite.stableHit.h <= rw.canvasRect.height + 1,
        `hit=${JSON.stringify(rewrite.stableHit)} canvas=${JSON.stringify(rw.canvasRect)}`);
      record("rewrite-click-point-in-canvas",
        rw.canvasRect &&
        rewrite.clickPoint.x >= rw.canvasRect.x && rewrite.clickPoint.y >= rw.canvasRect.y &&
        rewrite.clickPoint.x <= rw.canvasRect.x + rw.canvasRect.width &&
        rewrite.clickPoint.y <= rw.canvasRect.y + rw.canvasRect.height,
        `point=${JSON.stringify(rewrite.clickPoint)} canvas=${JSON.stringify(rw.canvasRect)}`);
      record("rewrite-history-ready", rw.historyRowCount > 0 && (rw.summary ?? "").length > 0,
        `historyRows=${rw.historyRowCount} summary=${JSON.stringify(rw.summary)}`);
    }
    record("rewrite-zoom-readout-100", rewriteMeasured.zoomLevel === "100%",
      `zoom-level=${rewriteMeasured.zoomLevel} cameraScale=${rw.cameraScale}`);
    record("rewrite-clock-frozen", rewriteMeasured.clockFrozen === true,
      `clockNow=${rewriteMeasured.clockNowSeconds} frozen=${fixture.frozenNowSeconds}`);
    record("rewrite-dpr-measured", rewriteMeasured.dpr === config.deviceScaleFactor,
      `dpr=${rewriteMeasured.dpr} expected=${config.deviceScaleFactor}`);
    record("rewrite-canvas-buffer-dpr", rewriteMeasured.canvasBuffer && rewriteMeasured.canvasCssSize &&
      Math.abs(rewriteMeasured.canvasBuffer.width - rewriteMeasured.canvasCssSize.width * config.deviceScaleFactor) <= 1,
      `buffer=${JSON.stringify(rewriteMeasured.canvasBuffer)} css=${JSON.stringify(rewriteMeasured.canvasCssSize)}`);
    record("rewrite-theme-measured", rewriteMeasured.theme === args.theme,
      `theme=${rewriteMeasured.theme}`);
    record("rewrite-font-measured", rewriteMeasured.fontAttr === args.font,
      `data-font=${rewriteMeasured.fontAttr} family=${rewriteMeasured.fontFamily}`);
    record("font-family-matches-across-sides",
      legacyMeasured.fontFamily.split(",")[0].trim() === rewriteMeasured.fontFamily.split(",")[0].trim(),
      `legacy=${legacyMeasured.fontFamily} rewrite=${rewriteMeasured.fontFamily}`);
    record("rewrite-connected", rewriteMeasured.connection === "connected",
      `connection=${rewriteMeasured.connection} (a Refused/badRequest regression would fail here)`);
    record("rewrite-no-page-errors",
      rewrite.diagnostics.filter((d) => d.kind === "pageerror").length === 0,
      JSON.stringify(rewrite.diagnostics.filter((d) => d.kind === "pageerror").slice(0, 3)));
    record("rewrite-no-external-requests", rewrite.blocked.length === 0,
      JSON.stringify(rewrite.blocked.slice(0, 3)));
    record("fake-protocol-clean", server.stats.protocolViolations === 0 && server.stats.httpErrors === 0 &&
      (server.stats.hostViolations ?? 0) === 0,
      JSON.stringify({ violations: server.stats.protocolViolations, httpErrors: server.stats.httpErrors,
        hostViolations: server.stats.hostViolations ?? 0 }));
    record("legacy-census-distinct", census(decodePngRaw(legacy.buffer)).distinct >= 8,
      String(census(decodePngRaw(legacy.buffer)).distinct));
    record("rewrite-census-distinct", census(decodePngRaw(rewrite.buffer)).distinct >= 8,
      String(census(decodePngRaw(rewrite.buffer)).distinct));

    // A16/A17: the pair is healthy ONLY if the EXACT expected per-phase gate
    // set is present (non-vacuous) and every gate ok on BOTH sides.
    const pairHealth = { legacy: legacy?.health ?? null, rewrite: rewrite?.health ?? null };
    const EXPECTED_HEALTH_PHASES = selectedId
      ? ["readiness", "post-select", "pre-settle", "post-settle", "final"]
      : ["readiness", "pre-settle", "post-settle", "final"];
    const healthSetOk = (h) => {
      if (!Array.isArray(h) || h.length === 0) return false;
      const names = h.map((x) => x.phase);
      return EXPECTED_HEALTH_PHASES.every((p) => names.includes(p)) && h.every((x) => x.ok);
    };
    record("pair-healthy-both", healthSetOk(pairHealth.legacy) && healthSetOk(pairHealth.rewrite),
      JSON.stringify({ expected: EXPECTED_HEALTH_PHASES, ...pairHealth }));

    const metrics = {
      seed: args.seed,
      scenario: args.scenario,
      fault: args.fault,
      frozenNowSeconds: fixture.frozenNowSeconds,
      selectedId,
      config,
      shape,
      fixtureDeterministic: true,
      fixtureSha256: sha256(Buffer.from(jsonA)),
      legacy: {
        cardCount: legacy.cardCount,
        settleMs: legacy.settleMs,
        settleIterations: legacy.iterations,
        dom: legacy.dom,
        measured: legacyMeasured,
        landmarks: lm,
        census: census(decodePngRaw(legacy.buffer)),
      },
      rewrite: {
        rowCount: rw.rowCount,
        settleMs: rewrite.settleMs,
        settleIterations: rewrite.iterations,
        gl: rewrite.gl,
        clickPoint: rewrite.clickPoint,
        stableHit: rewrite.stableHit,
        hitCount: rewrite.hitCount,
        measured: rewriteMeasured,
        landmarks: rw,
        census: census(decodePngRaw(rewrite.buffer)),
      },
      diff: {
        threshold: diff.threshold,
        pixelsCompared: diff.pixelsCompared,
        diffPixels: diff.diffPixels,
        diffRatio: diff.diffRatio,
        meanChannelDiff: diff.meanChannelDiff,
        maxChannelDiff: diff.maxChannelDiff,
        samples: diff.samples,
      },
      serverStats: server.stats,
      health: { legacy: legacy?.health ?? null, rewrite: rewrite?.health ?? null },
      pairHealth,
      assertions,
      note: "Pixel identity between the SVG dashboard and the WebGL2 rewrite is NOT expected; " +
        "diff.png is comparative evidence, structural assertions above are the contract.",
    };
    fs.writeFileSync(path.join(outDir, "metrics.json"), JSON.stringify(metrics, null, 2) + "\n");

    const manifest = {
      runId,
      startedAt,
      finishedAt: new Date().toISOString(),
      commandLine,
      gitCommit: gitCommit(),
      versions: await versions(),
      inputs: {
        "e2e/m6/fixture.mjs": fileSha("e2e/m6/fixture.mjs"),
        "e2e/m6/fake-server.mjs": fileSha("e2e/m6/fake-server.mjs"),
        "e2e/m6/capture.mjs": fileSha("e2e/m6/capture.mjs"),
        "e2e/m6/connection-gate.mjs": fileSha("e2e/m6/connection-gate.mjs"),
        "e2e/m6/compare.mjs": fileSha("e2e/m6/compare.mjs"),
        "browser/web/dist/main.js": fileSha("browser/web/dist/main.js"),
        "browser/web/main.js": fileSha("browser/web/main.js"),
        "browser/web/index.html": fileSha("browser/web/index.html"),
        "darkforest/web/static/index.html": fileSha("darkforest/web/static/index.html"),
        "darkforest/web/static/app.js": fileSha("darkforest/web/static/app.js"),
        "darkforest/web/static/js/forest.js": fileSha("darkforest/web/static/js/forest.js"),
        "darkforest/web/static/style.css": fileSha("darkforest/web/static/style.css"),
      },
      fakeCanvas: "none — the fake server exposes NO Canvas route at all (fake Canvas = absence)",
      database: "none — no PostgreSQL, no SQLite; fixture is pure in-memory JSON",
      network: "loopback 127.0.0.1 ephemeral port only; no external calls",
    };
    fs.writeFileSync(path.join(outDir, "manifest.json"), JSON.stringify(manifest, null, 2) + "\n");

    const artifacts = fs.readdirSync(outDir).sort();
    fs.writeFileSync(path.join(outDir, "paths.json"),
      JSON.stringify({ runDir: outDir, artifacts, metricsSha256: sha256(fs.readFileSync(path.join(outDir, "metrics.json"))) }, null, 2) + "\n");

    const failed = assertions.filter((a) => !a.ok);
    console.log(`[m6] run ${runId}: ${artifacts.length} artifacts -> ${outDir}`);
    console.log(`[m6] assertions: ${assertions.length - failed.length}/${assertions.length} passed`);
    for (const a of assertions) console.log(`[m6]   ${a.ok ? "PASS" : "FAIL"} ${a.name} — ${a.detail}`);
    console.log(`[m6] diff ratio ${diff.diffRatio.toFixed(4)} (mean channel diff ${diff.meanChannelDiff.toFixed(2)})`);
    return { runId, outDir, metrics, failed };
  } catch (err) {
    throw failWithEvidence(err);
  } finally {
    await server.close();
  }
  } finally {
    await server.close().catch(() => {});
  }
}

async function versions() {
  const out = { node: process.version };
  try {
    const pkg = JSON.parse(fs.readFileSync(path.join(REPO_ROOT, "node_modules/playwright/package.json"), "utf8"));
    out.playwright = pkg.version;
  } catch { out.playwright = null; }
  try {
    const { chromium } = await import("playwright");
    const browser = await chromium.launch({ headless: true });
    out.chromium = browser.version();
    await browser.close();
  } catch { out.chromium = null; }
  return out;
}

const isMain = process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url;
if (isMain) {
  const args = parseArgs(process.argv.slice(2));
  runPair(args, { commandLine: process.argv.join(" ") })
    .then(({ failed }) => {
      if (failed.length) {
        console.error(`[m6] ${failed.length} assertion(s) FAILED`);
        process.exitCode = 1;
      }
    })
    .catch((err) => {
      console.error(`[m6] FAILED: ${err?.stack ?? err}`);
      process.exitCode = 1;
    });
}