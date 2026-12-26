// M6 paired smoke test — boots the fake server, captures BOTH real frontends
// once under the frozen baseline configuration, and asserts the paired
// contract (same fixture, same selection, both connected/rendered). Writes a
// FRESH private evidence directory under target/verification/m6-pairs-*.
// Run: node --test e2e/m6/test-pairs.cjs
"use strict";
const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");

test("paired baseline: both real frontends render the identical fixture", async () => {
  const { buildFixture, assertFixtureShape, defaultSelectedNode } = await import("./fixture.mjs");
  const { startFakeServer } = await import("./fake-server.mjs");
  const { captureLegacy, captureRewrite } = await import("./capture.mjs");
  const { census, decodePngRaw } = await import("./pngcodec.mjs");

  const fixture = buildFixture({ seed: 20261224 });
  assertFixtureShape(fixture);
  const selectedId = defaultSelectedNode(fixture);
  const server = await startFakeServer(fixture);
  const config = {
    viewport: { width: 1920, height: 1080 },
    deviceScaleFactor: 1,
    theme: "forest",
    font: "monospace",
    reducedMotion: "reduce",
    timezoneId: "UTC",
  };
  // A17: evidence dir prepared BEFORE capture so failures preserve
  // failure.json + diagnostic originals (never evidence-after-pass only).
  const stamp = new Date().toISOString().replace(/\.\d{3}Z$/, "Z").replace(/[-:]/g, "");
  const { createFreshEvidenceDir } = await import("./compare.mjs");
  const outDir = createFreshEvidenceDir(path.resolve(__dirname, "../../target/verification",
    `m6-pairs-${stamp}-seed20261224-selftest`), "selftest out");
  let legacy, rewrite;
  try {
    legacy = await captureLegacy({ server, fixture, config, selectedId });
    rewrite = await captureRewrite({ server, fixture, config, selectedId });
  } catch (err) {
    fs.writeFileSync(path.join(outDir, "failure.json"), JSON.stringify({
      at: new Date().toISOString(), selectedId,
      message: String(err?.message ?? err),
      health: err?.health ?? null,
      diagnosticPhase: err?.m6Diagnostic?.phase ?? null,
      diagnosticPng: err?.m6Diagnostic?.buffer ? "diagnostic.png" : null,
      serverStats: server.stats,
    }, null, 2) + "\n");
    if (err?.m6Diagnostic?.buffer) {
      fs.writeFileSync(path.join(outDir, "diagnostic.png"), err.m6Diagnostic.buffer);
    }
    await server.close();
    throw err;
  }
  await server.close();

  // Legacy: every fixture node is a card; the paired node is selected.
  assert.equal(legacy.cardCount, fixture.nodes.length);
  assert.equal(legacy.dom.detailsNode, selectedId);
  assert.equal(legacy.measured.theme, "forest");
  assert.equal(legacy.measured.fontAttr, "monospace");
  assert.equal(legacy.measured.zoomLevel, "100%");
  assert.ok(legacy.measured.clockFrozen);
  assert.ok(legacy.landmarks.historyReady && legacy.landmarks.historyRowCount > 0);
  assert.equal(legacy.blocked.length, 0);
  assert.ok(census(decodePngRaw(legacy.buffer)).distinct >= 8);

  // Rewrite: real WebGL2 scene, rows rendered, REAL GL hit click selected the
  // paired node, still connected (the badRequest regression guard), history
  // and summary ready, no protocol violations, no external requests.
  assert.ok(rewrite.gl.hasContext && rewrite.gl.width > 300);
  assert.ok(rewrite.landmarks.rowCount > 0);
  const selectedRow = rewrite.landmarks.rows.find((r) => r.selected === "true");
  assert.equal(selectedRow?.id, selectedId);
  assert.equal(rewrite.measured.connection, "connected");
  assert.equal(rewrite.measured.theme, "forest");
  assert.equal(rewrite.measured.fontAttr, "monospace");
  assert.equal(rewrite.measured.zoomLevel, "100%");
  assert.ok(rewrite.measured.clockFrozen);
  assert.ok(rewrite.landmarks.historyRowCount > 0);
  assert.ok((rewrite.landmarks.summary ?? "").length > 0);
  assert.ok(rewrite.landmarks.hitCount > 0);
  assert.equal(rewrite.blocked.length, 0);
  assert.equal(legacy.measured.fontFamily.split(",")[0].trim(),
    rewrite.measured.fontFamily.split(",")[0].trim());
  assert.ok(census(decodePngRaw(rewrite.buffer)).distinct >= 8);
  assert.equal(server.stats.protocolViolations, 0);
  assert.equal(server.stats.httpErrors, 0);
  assert.equal(server.stats.hostViolations, 0);
  // A16: the connection gate (measured + latched) passed EVERY phase on
  // BOTH real pages — no false green like the 095029Z badRequest pair.
  assert.ok(legacy.health.every((h) => h.ok), JSON.stringify(legacy.health));
  assert.ok(rewrite.health.every((h) => h.ok), JSON.stringify(rewrite.health));
  assert.ok(server.stats.m2Resolve >= 1 && server.stats.m2History >= 1,
    "selection must exercise resolve + history on the rewrite side");

  // Fresh private evidence (distinguishes this smoke run from full compare
  // runs; the directory name carries the selftest marker).
  fs.writeFileSync(path.join(outDir, "original-legacy.png"), legacy.buffer);
  fs.writeFileSync(path.join(outDir, "original-rewrite.png"), rewrite.buffer);
  fs.writeFileSync(path.join(outDir, "smoke.json"), JSON.stringify({
    at: new Date().toISOString(), selectedId,
    legacy: { cardCount: legacy.cardCount, settleMs: legacy.settleMs,
      zoomLevel: legacy.measured.zoomLevel, fontAttr: legacy.measured.fontAttr },
    rewrite: { rowCount: rewrite.landmarks.rowCount, settleMs: rewrite.settleMs, gl: rewrite.gl,
      clickPoint: rewrite.clickPoint, zoomLevel: rewrite.measured.zoomLevel },
    serverStats: server.stats,
  }, null, 2) + "\n");
  console.log(`[m6] selftest evidence -> ${outDir}`);
});

// A7: matrix wiring + coordinator-use exports + the registered-layout
// contract (fake-server may only ever announce/accept registered layout
// names — the product's closed set, never a simulation-local string).
test("matrix wiring, coordinator exports, registered layout contract", async () => {
  const capture = await import("./capture.mjs");
  for (const name of ["freezeClock", "openContext", "settleScreenshot", "waitForStableHit"]) {
    assert.equal(typeof capture[name], "function", `capture.mjs must export ${name} for coordinator use`);
  }
  const { REGISTERED_LAYOUTS } = await import("./fake-server.mjs");
  assert.ok(REGISTERED_LAYOUTS.includes("workspace-v1"),
    "the registered layout name must be the product's workspace-v1 (Screen.KnownNames)");
  const matrix = await import("./matrix.mjs");
  assert.equal(typeof matrix.runCase, "function");
  assert.equal(typeof matrix.caseList, "function");
  const baseArgs = matrix.parseArgs(["--scenario", "default", "--zoom", "70", "--seed", "20261224"]);
  assert.deepEqual(matrix.caseList(baseArgs).map((c) => c.id), ["default"]);
  const stamp = new Date().toISOString().replace(/\.\d{3}Z$/, "Z").replace(/[-:]/g, "");
  const { createFreshEvidenceDir: freshDir } = await import("./compare.mjs");
  // A15: runCase expects its root MOUNTED (fresh, direct child of the actual
  // target/verification, non-recursive 0700) — prepare it here in the test.
  const root = freshDir(path.resolve(__dirname, "../../target/verification", `m6-matrix-${stamp}-selftest`), "selftest root");
  const entry = await matrix.runCase({ id: "default", scenario: "default" }, { ...baseArgs, root });
  assert.equal(entry.status, "completed", JSON.stringify(entry));
  assert.equal(entry.assertionsFailed, 0);
  const metrics = JSON.parse(fs.readFileSync(path.join(entry.dir, "metrics.json"), "utf8"));
  assert.equal(metrics.scenario, "default");
  assert.equal(metrics.selectedId, null, "default scenario performs NO click");
  assert.equal(metrics.legacy.measured.connection, "live");
  assert.equal(metrics.rewrite.measured.connection, "connected");
  assert.ok(metrics.legacy.census.distinct >= 8);
  assert.ok(metrics.rewrite.census.distinct >= 8);
  const healthAssertions = metrics.assertions.filter((a) => a.name.startsWith("health-"));
  assert.ok(healthAssertions.length >= 4, `expected per-phase health gates, got ${healthAssertions.length}`);
  assert.ok(healthAssertions.every((a) => a.ok), JSON.stringify(healthAssertions));
});
