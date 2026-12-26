// M6 CONNECTION GATE suite (A16) — deterministic positive + NEGATIVE
// coverage using the REAL synthetic frontends over the loopback fake server.
// Negatives are opt-in isolated fault modes (fake-server FAULT_MODES): the
// original malformed HistoryRow.data (double-serialized string), WS refusal,
// disconnect AFTER healthy content, legacy SSE stale/transient.
// Run: node --test e2e/m6/test-connection.cjs
"use strict";
const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const { spawnSync } = require("node:child_process");

const HERE = __dirname;
const REPO = path.resolve(HERE, "../..");

async function boot(fixtureOpts = {}, fault = null) {
  const { buildFixture } = await import("./fixture.mjs");
  const { startFakeServer } = await import("./fake-server.mjs");
  const fixture = buildFixture({ seed: 20261224, ...fixtureOpts });
  const server = await startFakeServer(fixture, { fault });
  return { fixture, server };
}

const CONFIG = {
  viewport: { width: 1280, height: 800 },
  deviceScaleFactor: 1,
  theme: "forest",
  font: "monospace",
  reducedMotion: "reduce",
  timezoneId: "UTC",
};

test("positive: both real frontends pass every connection gate phase", async () => {
  const { fixture, server } = await boot();
  const { captureLegacy, captureRewrite } = await import("./capture.mjs");
  const { defaultSelectedNode } = await import("./fixture.mjs");
  const selectedId = defaultSelectedNode(fixture);
  try {
    const legacy = await captureLegacy({ server, fixture, config: CONFIG, selectedId });
    const rewrite = await captureRewrite({ server, fixture, config: CONFIG, selectedId });
    assert.ok(legacy.health.length >= 4, JSON.stringify(legacy.health));
    assert.ok(legacy.health.every((h) => h.ok), JSON.stringify(legacy.health));
    assert.ok(rewrite.health.length >= 4, JSON.stringify(rewrite.health));
    assert.ok(rewrite.health.every((h) => h.ok), JSON.stringify(rewrite.health));
    assert.ok(legacy.health.every((h) => !h.latched));
    assert.ok(rewrite.health.every((h) => !h.latched));
  } finally {
    await server.close();
  }
});

test("negative history-string: rewrite refuses badRequest while legacy stays healthy", async () => {
  const { fixture, server } = await boot({}, "history-string");
  const { captureLegacy, captureRewrite } = await import("./capture.mjs");
  const { defaultSelectedNode } = await import("./fixture.mjs");
  const selectedId = defaultSelectedNode(fixture);
  try {
    // The ORIGINAL feed is unaffected by the M2-only negative: healthy.
    const legacy = await captureLegacy({ server, fixture, config: CONFIG, selectedId });
    assert.ok(legacy.health.every((h) => h.ok), JSON.stringify(legacy.health));
    // The rewrite side must FAIL CLOSED on the malformed HistoryRow.data.
    await assert.rejects(
      captureRewrite({ server, fixture, config: CONFIG, selectedId }),
      (err) => {
        assert.ok(err.health, "health fact attached to the failure");
        assert.equal(err.health.side, "rewrite");
        assert.equal(err.health.ok, false);
        assert.match(err.health.detail ?? "", /refused|badRequest|notice/i);
        return true;
      },
    );
  } finally {
    await server.close();
  }
});

test("negative ws-refusal: explicit refusal before ready is never ok", async () => {
  const { fixture, server } = await boot({}, "ws-refusal");
  const { captureRewrite } = await import("./capture.mjs");
  try {
    await assert.rejects(
      captureRewrite({ server, fixture, config: CONFIG, selectedId: null }),
      (err) => {
        assert.ok(err.health, "health fact attached");
        assert.equal(err.health.side, "rewrite");
        assert.equal(err.health.ok, false);
        return true;
      },
    );
  } finally {
    await server.close();
  }
});

test("negative ws-disconnect-after-ready: healthy content first, then latched failure", async () => {
  const { fixture, server } = await boot({}, "ws-disconnect-after-ready");
  const { captureRewrite } = await import("./capture.mjs");
  const { defaultSelectedNode } = await import("./fixture.mjs");
  const selectedId = defaultSelectedNode(fixture);
  try {
    await assert.rejects(
      captureRewrite({ server, fixture, config: CONFIG, selectedId }),
      (err) => {
        assert.ok(err.health, "health fact attached");
        assert.equal(err.health.side, "rewrite");
        assert.equal(err.health.ok, false);
        // Rows stayed on screen (stale rendered cards) — the gate still fails.
        return true;
      },
    );
  } finally {
    await server.close();
  }
});

test("negative sse-transient: legacy latches the transient despite recovery", async () => {
  // J's fake (sse-transient) sends `retry: 50` and ends the SSE stream at
  // +300ms; EventSource reconnects and the DOM recovers to Live — the gate
  // must STILL fail: state live yet LATCHED (irreversible firstFailure).
  const { fixture, server } = await boot({}, "sse-transient");
  const { captureLegacy } = await import("./capture.mjs");
  const { defaultSelectedNode } = await import("./fixture.mjs");
  const selectedId = defaultSelectedNode(fixture);
  try {
    await assert.rejects(
      captureLegacy({ server, fixture, config: CONFIG, selectedId }),
      (err) => {
        assert.ok(err.health, "health fact attached");
        assert.equal(err.health.side, "legacy");
        assert.equal(err.health.ok, false);
        assert.ok(err.health.everReady, "side was ready first");
        assert.ok(err.health.latched, "transient after ready is LATCHED even after recovery");
        // The DOM recovered to Live, yet the latch keeps this a failure:
        assert.equal(err.health.state, "live");
        return true;
      },
    );
  } finally {
    await server.close();
  }
});

test("negative sse-stale: legacy stale/disconnected never counts as healthy", async () => {
  const { fixture, server } = await boot({}, "sse-stale");
  const { captureLegacy } = await import("./capture.mjs");
  try {
    await assert.rejects(
      captureLegacy({ server, fixture, config: CONFIG, selectedId: null }),
      (err) => {
        assert.ok(err.health, "health fact attached");
        assert.equal(err.health.ok, false);
        return true;
      },
    );
  } finally {
    await server.close();
  }
});

test("actual compare CLI path exits nonzero and preserves diagnostic evidence on fault", () => {
  const stamp = new Date().toISOString().replace(/\.\d{3}Z$/, "Z").replace(/[-:]/g, "");
  const out = path.join(REPO, "target/verification", `m6-neg-sse-stale-${stamp}-selftest`);
  const res = spawnSync(process.execPath, [
    path.join(HERE, "compare.mjs"), "--fault", "sse-stale", "--scenario", "default", "--out", out,
  ], { cwd: REPO, encoding: "utf8", timeout: 240000 });
  assert.notEqual(res.status, 0, `compare must exit nonzero on unhealthy pair; stdout=${res.stdout}`);
  const failurePath = path.join(out, "failure.json");
  assert.ok(fs.existsSync(failurePath), "failure.json preserved");
  const failure = JSON.parse(fs.readFileSync(failurePath, "utf8"));
  const legacyFail = (failure.failedSides ?? []).find((s) => s.side === "legacy");
  assert.ok(legacyFail, "legacy side named as failed");
  assert.ok(legacyFail.health, "health fact in failure.json");
  assert.ok(fs.existsSync(path.join(out, "diagnostic-legacy.png")),
    "diagnostic screenshot preserved even with stale rendered cards");
});