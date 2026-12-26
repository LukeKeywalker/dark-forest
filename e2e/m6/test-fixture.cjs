// M6 fixture determinism + shape tests. Run: node --test e2e/m6/test-fixture.cjs
"use strict";
const test = require("node:test");
const assert = require("node:assert/strict");

// The frozen M4ViewCodec `info` wire contract (decodeInfo/encodeInfo):
// exactly these ten keys, in this encoder order, all required.
const INFO_WIRE_KEYS = ["workspace", "state", "activity", "badge",
  "used", "capacity", "input", "output", "runSeconds", "waitUntil"];
const HISTORY_KINDS = new Set(["create", "turn", "activity", "step", "usage",
  "metadata", "link", "tool error", "diagnostic", "outcome"]);

test("fixture is byte-identical across identical builds (same seed)", async () => {
  const fx = await import("./fixture.mjs");
  const a = JSON.stringify(fx.buildFixture({ seed: 20261224 }));
  const b = JSON.stringify(fx.buildFixture({ seed: 20261224 }));
  assert.equal(a, b);
  fx.assertFixtureShape(JSON.parse(a));
});

test("different seeds produce different but valid fixtures", async () => {
  const fx = await import("./fixture.mjs");
  const base = JSON.stringify(fx.buildFixture({ seed: 1 }));
  for (const seed of [2, 3, 7, 42, 999]) {
    const other = JSON.stringify(fx.buildFixture({ seed }));
    assert.notEqual(other, base, `seed ${seed} collided with seed 1`);
    fx.assertFixtureShape(JSON.parse(other));
  }
});

test("fixture shape bounds hold across a seed sweep", async () => {
  const fx = await import("./fixture.mjs");
  for (let seed = 0; seed <= 30; seed++) {
    const shape = fx.assertFixtureShape(fx.buildFixture({ seed }));
    assert.ok(shape.nodeCount >= 40 && shape.nodeCount <= 128, `seed ${seed}: ${shape.nodeCount}`);
    assert.equal(shape.rootCount, 6);
    assert.equal(shape.maxDepth, 4);
    assert.ok(shape.widestBranch >= 9);
  }
});

test("children are born after their parent and inside the frozen window", async () => {
  const fx = await import("./fixture.mjs");
  const fixture = fx.buildFixture({});
  const byId = new Map(fixture.nodes.map((n) => [n.id, n]));
  for (const n of fixture.nodes) {
    assert.ok(n.born > 0 && n.born <= fixture.frozenNowSeconds);
    if (n.parent !== null) assert.ok(n.born > byId.get(n.parent).born, `${n.id} born before parent`);
  }
});

test("enriched canonical fields: activity vocabulary, badge ladder, usage bounds", async () => {
  const fx = await import("./fixture.mjs");
  const ACTIVITIES = new Set(["thinking", "tool", "writing", "reading", "web search", "waiting", "idle"]);
  for (let seed = 0; seed <= 10; seed++) {
    const fixture = fx.buildFixture({ seed });
    let withActivity = 0;
    for (const n of fixture.nodes) {
      // Activity: enriched on first-tree runs (idle, tool etc), closed vocab.
      if (n.activity !== null) {
        assert.ok(ACTIVITIES.has(n.activity), `seed ${seed}: bad activity ${n.activity} on ${n.id}`);
        withActivity += 1;
      }
      // Badge ladder: failed -> confirmed error; others in the closed set.
      if (n.state === "failed") assert.equal(n.badge, "confirmed error", `seed ${seed}: ${n.id}`);
      assert.ok(n.badge === null || ["stale", "possibly hung", "confirmed error"].includes(n.badge));
      if (n.badge === "possibly hung") {
        assert.notEqual(n.activity, "idle", `hung badge on a non-hung-eligible activity: ${n.id}`);
      }
      if (n.kind === "canvas") {
        // Canvas-only run interval total; no token usage on canvases.
        assert.ok(Number.isFinite(n.runSeconds) && n.runSeconds >= 0);
        assert.ok(n.runSeconds <= fixture.frozenNowSeconds - n.born);
        for (const key of ["used", "capacity", "input", "output"]) assert.equal(n[key], null);
      } else {
        // Non-canvas: token usage/context, no run seconds (RunClockFacts).
        assert.equal(n.runSeconds, null);
        for (const key of ["used", "capacity", "input", "output"]) {
          assert.ok(Number.isFinite(n[key]) && n[key] >= 0, `seed ${seed}: bad ${key} on ${n.id}`);
        }
        assert.ok(n.used <= n.capacity);
      }
    }
    // The enrichment is real: most runs carry an activity.
    assert.ok(withActivity >= fixture.nodes.length / 2, `seed ${seed}: only ${withActivity} activities`);
  }
});

test("legacy projection keeps every canonical field the frontend reads", async () => {
  const fx = await import("./fixture.mjs");
  const fixture = fx.buildFixture({});
  const snap = fx.toLegacySnapshot(fixture);
  assert.equal(snap.time, fixture.frozenNowSeconds);
  assert.equal(snap.version, 1);
  assert.equal(snap.nodes.length, fixture.nodes.length);
  const ids = new Set(snap.nodes.map((n) => n.id));
  assert.equal(ids.size, fixture.nodes.length);
  for (const n of snap.nodes) {
    assert.match(n.id, /^[A-Za-z0-9._:-]+$/);
    assert.ok(["finished", "failed", "running", "waiting", "paused", "idle"].includes(n.state));
    if (n.parent !== undefined) assert.ok(ids.has(n.parent));
    if (n.topLevelCanvas) assert.equal(typeof n.conversation, "string");
    // Canvas-only run seconds; non-canvas-only token usage (snapshot.py).
    if (n.topLevelCanvas) {
      assert.ok(Number.isFinite(n.run_seconds) && n.run_seconds >= 0);
      assert.equal(n.used, undefined);
      assert.equal(n.capacity, undefined);
    } else {
      assert.equal(n.run_seconds, undefined);
      for (const key of ["used", "capacity", "input", "output"]) {
        assert.ok(Number.isFinite(n[key]) && n[key] >= 0, `bad ${key} on ${n.id}`);
      }
      assert.ok(n.used <= n.capacity);
    }
  }
  // Exactly one canvas per root carries the claimed-by-ana badge source.
  const claimed = snap.nodes.filter((n) => n.id.startsWith("canvas:") &&
    fixture.nodes.find((c) => c.id === n.id).claim.owner === "ana");
  assert.equal(claimed.length, 1);
});

test("M2 projection: DFS slot order, depths, claim revs as decimal strings", async () => {
  const fx = await import("./fixture.mjs");
  const fixture = fx.buildFixture({});
  const records = fx.toM2Records(fixture);
  assert.equal(records.length, fixture.nodes.length);
  records.forEach((r, i) => assert.equal(r.slot, i));
  assert.equal(records[0].depth, 0);
  const seenDepths = new Set(records.map((r) => r.depth));
  assert.ok([...seenDepths].every((d) => d >= 0 && d <= 4));
  assert.ok(seenDepths.has(4), "deep branch must reach depth 4");
  for (const r of records) {
    assert.equal(r.folded, false);
    assert.equal(typeof r.severity, "number");
    if (r.claim) assert.match(r.claim.claimRev, /^\d+$/);
    if (r.parent) assert.ok(records.some((x) => x.id === r.parent));
  }
  // DFS invariant: every child slot is greater than its parent's slot.
  const slotOf = new Map(records.map((r) => [r.id, r.slot]));
  for (const r of records) {
    if (r.parent) assert.ok(slotOf.get(r.id) > slotOf.get(r.parent), `${r.id} slot order`);
  }
});

test("M2 info: exactly the ten frozen M4ViewCodec wire keys, valid values", async () => {
  const fx = await import("./fixture.mjs");
  const fixture = fx.buildFixture({});
  const records = fx.toM2Records(fixture);
  for (const r of records) {
    const info = r.info;
    assert.ok(info, `missing info on ${r.id}`);
    // CLOSED key set in the encoder's frozen order (decodeInfo refuses
    // unknown AND missing keys alike).
    assert.deepEqual(Object.keys(info), INFO_WIRE_KEYS, `info key order on ${r.id}`);
    // workspace/state/badge: bounded text, empty allowed.
    assert.equal(typeof info.workspace, "string");
    assert.ok(info.workspace.length <= 64 && !info.workspace.match(/[\x00-\x1f\x7f]/));
    assert.equal(info.workspace, r.id.startsWith("canvas:") ? fixture.workspace : "");
    assert.equal(typeof info.state, "string");
    assert.ok(info.state.length <= 32);
    assert.equal(typeof info.badge, "string");
    assert.ok(info.badge.length <= 64);
    // activity: null or a NON-EMPTY bounded string.
    assert.ok(info.activity === null ||
      (typeof info.activity === "string" && info.activity.length > 0 && info.activity.length <= 64));
    // waitUntil: the fixture never synthesizes a wait clock.
    assert.equal(info.waitUntil, null);
    // Numerics: finite, non-negative, within the 2^53 bound (optSafeNumber).
    for (const key of ["used", "capacity", "input", "output", "runSeconds"]) {
      const v = info[key];
      assert.ok(v === null || (typeof v === "number" && Number.isFinite(v) &&
        v >= 0 && v <= 9007199254740992), `bad ${key} on ${r.id}: ${v}`);
    }
    // Canvas-only run seconds; non-canvas-only token usage (RunClockFacts).
    if (r.id.startsWith("canvas:")) {
      assert.ok(info.runSeconds !== null);
      for (const key of ["used", "capacity", "input", "output"]) assert.equal(info[key], null);
    } else {
      assert.equal(info.runSeconds, null);
      for (const key of ["used", "capacity", "input", "output"]) assert.ok(info[key] !== null);
      assert.ok(info.used <= info.capacity);
    }
  }
});

test("legacy and M2 projections carry IDENTICAL enriched values (no invented differences)", async () => {
  const fx = await import("./fixture.mjs");
  for (let seed = 0; seed <= 10; seed++) {
    const fixture = fx.buildFixture({ seed });
    const snapById = new Map(fx.toLegacySnapshot(fixture).nodes.map((n) => [n.id, n]));
    for (const r of fx.toM2Records(fixture)) {
      const legacy = snapById.get(r.id);
      assert.ok(legacy, `legacy row missing for ${r.id}`);
      const info = r.info;
      // State/activity/badge agree across surfaces (legacy omits nulls).
      assert.equal(info.state, legacy.state, `${r.id} state`);
      assert.equal(info.activity, legacy.activity ?? null, `${r.id} activity`);
      assert.equal(info.badge, legacy.badge ?? "", `${r.id} badge`);
      if (r.id.startsWith("canvas:")) {
        assert.equal(info.runSeconds, legacy.run_seconds, `${r.id} run seconds`);
      } else {
        for (const key of ["used", "capacity", "input", "output"]) {
          assert.equal(info[key], legacy[key], `${r.id} ${key}`);
        }
      }
    }
  }
});

test("history projections are deterministic, mixed and bounded for both frontends", async () => {
  const fx = await import("./fixture.mjs");
  const fixture = fx.buildFixture({});
  const selected = fx.defaultSelectedNode(fixture);
  assert.equal(selected, "canvas:oak-atlas", "the paired baseline selects oak-atlas");
  const node = fixture.nodes.find((n) => n.id === selected);

  // Determinism: same fixture build -> identical rows; same seed -> identical.
  assert.deepEqual(fx.historyFor(fixture, selected), fx.historyFor(fixture, selected));
  assert.deepEqual(fx.historyFor(fx.buildFixture({ seed: 20261224 }), selected),
    fx.historyFor(fixture, selected));

  const rows = fx.historyFor(fixture, selected);
  assert.ok(rows.length >= 12 && rows.length <= 24, `selected history ${rows.length} rows outside 12..24`);

  // NEWEST-FIRST, strictly decreasing, bounded by [born, frozenNow].
  for (let i = 1; i < rows.length; i++) {
    assert.ok(rows[i - 1][0] > rows[i][0], `row ${i} not newest-first`);
  }
  for (const [t, kind, data, evidence] of rows) {
    assert.ok(Number.isFinite(t) && t >= node.born && t <= fixture.frozenNowSeconds,
      `history time ${t} outside [${node.born}, ${fixture.frozenNowSeconds}]`);
    assert.ok(HISTORY_KINDS.has(kind), `unknown history kind ${kind}`);
    assert.equal(typeof data, "object");
    assert.ok(!Array.isArray(data));
    assert.equal(evidence.status, "available");
    assert.deepEqual(evidence.source_ref, { scope: "event" });
    assert.match(evidence.id, /^m6-evt-/);
  }
  // Realistic MIX, not a uniform run: several distinct kinds, the lifecycle
  // frame present, and evidence ids unique.
  const kinds = new Set(rows.map(([, kind]) => kind));
  assert.ok(kinds.size >= 4, `only ${kinds.size} distinct history kinds`);
  assert.ok(kinds.has("create") && kinds.has("turn") && kinds.has("outcome"));
  assert.equal(new Set(rows.map(([, , , ev]) => ev.id)).size, rows.length, "duplicate evidence ids");
  // The newest row is the outcome matching the node state.
  assert.equal(rows[0][1], "outcome");
  assert.equal(rows[0][2].state, node.state);

  // M2 mapping: {t, kind, data} of the SAME rows — `t` in WIRE MILLISECONDS
  // (exact rounding of the producer-seconds legacy row), object data on wire.
  const m2Rows = fx.m2HistoryRows(fixture, selected);
  assert.equal(m2Rows.length, rows.length);
  rows.forEach(([t, kind, data], i) => {
    assert.deepEqual(m2Rows[i], { t: fx.toWireMillis(t), kind, data });
    assert.equal(typeof m2Rows[i].data, "object"); // M2 wire contract: object data
    assert.equal(typeof m2Rows[i].kind, "string");
    assert.ok(m2Rows[i].kind.length <= 32);
    assert.ok(Number.isFinite(m2Rows[i].t) && m2Rows[i].t >= 0);
  });
});

test("failed runs carry the failure pair; histories hold bounds across every node", async () => {
  const fx = await import("./fixture.mjs");
  const fixture = fx.buildFixture({});
  const failed = fixture.nodes.filter((n) => n.state === "failed");
  assert.ok(failed.length >= 1, "fixture must exercise at least one failed run");
  for (const n of failed) {
    const kinds = fx.historyFor(fixture, n.id).map(([, kind]) => kind);
    assert.ok(kinds.includes("tool error"), `failed run ${n.id} lacks a tool error row`);
    assert.ok(kinds.includes("diagnostic"), `failed run ${n.id} lacks a diagnostic row`);
    const outcome = fx.historyFor(fixture, n.id).find(([, kind]) => kind === "outcome");
    assert.equal(outcome[2].state, "failed");
  }
  // Bounds + determinism for EVERY node (not just the selected one).
  for (const n of fixture.nodes) {
    const rows = fx.historyFor(fixture, n.id);
    assert.ok(rows.length >= 12 && rows.length <= 24, `${n.id}: ${rows.length} rows`);
    for (let i = 1; i < rows.length; i++) assert.ok(rows[i - 1][0] > rows[i][0], `${n.id} order`);
    for (const [t] of rows) {
      assert.ok(t >= n.born && t <= fixture.frozenNowSeconds, `${n.id}: time ${t} out of window`);
    }
    assert.deepEqual(rows, fx.historyFor(fx.buildFixture({ seed: fixture.seed }), n.id));
  }
});

test("wire instants: exact rounded millis on M2 born/history; seconds kept on legacy and durations", async () => {
  const fx = await import("./fixture.mjs");
  for (let seed = 0; seed <= 3; seed++) {
    const fixture = fx.buildFixture({ seed });
    const byId = new Map(fixture.nodes.map((n) => [n.id, n]));
    // M2 born: EXACT rounding of the producer-seconds canonical born.
    for (const r of fx.toM2Records(fixture)) {
      const n = byId.get(r.id);
      assert.equal(r.born, Math.round(n.born * 1000), `${r.id} born millis`);
      assert.ok(Number.isInteger(r.born), `${r.id} born not integer millis`);
      // Durations stay SECONDS (the same value the legacy surface reports).
      if (r.id.startsWith("canvas:")) assert.equal(r.info.runSeconds, n.runSeconds, `${r.id} run seconds unit`);
    }
    // Legacy snapshot stays SECONDS (legacy JS multiplies by 1000 at display).
    for (const s of fx.toLegacySnapshot(fixture).nodes) {
      assert.equal(s.born, byId.get(s.id).born, `${s.id} legacy born seconds`);
    }
    // M2 history rows: exact integer millis of the legacy seconds rows, same
    // order/kind/data (no invented differences, no dropped rows).
    for (const n of fixture.nodes) {
      const legacy = fx.historyFor(fixture, n.id);
      const m2 = fx.m2HistoryRows(fixture, n.id);
      assert.equal(m2.length, legacy.length, `${n.id} row count`);
      m2.forEach((row, i) => {
        assert.equal(row.t, Math.round(legacy[i][0] * 1000), `${n.id} row ${i} millis`);
        assert.ok(Number.isInteger(row.t), `${n.id} row ${i} integer millis`);
        assert.equal(row.kind, legacy[i][1]);
        assert.deepEqual(row.data, legacy[i][2]);
      });
      // Monotonic newest-first preserved under the unit conversion.
      for (let i = 1; i < m2.length; i++) assert.ok(m2[i - 1].t > m2[i].t, `${n.id} millis order`);
    }
  }
});

test("M2 assignment mirrors the original state.js heading precedence (synthetic)", async () => {
  const fx = await import("./fixture.mjs");
  const mk = (id, kind, parent, extra) => ({ id, kind, parent, ...extra });
  const canvas = mk("canvas:c", "canvas", null, { assignment: "Canvas heading", summary: null });
  const ses = mk("session:s", "session", "canvas:c", { assignment: "Session task", summary: "Session summary" });
  const childSes = mk("session:s2", "session", "session:s", { assignment: null, summary: null });
  const agent = mk("agent:a", "agent", "session:s", { assignment: "Agent task", summary: null });
  const agentNoAs = mk("agent:a2", "agent", "canvas:c", { assignment: null, summary: null });
  const bare = mk("session:bare", "session", null, { assignment: null, summary: null });
  const byId = new Map([canvas, ses, childSes, agent, agentNoAs, bare].map((n) => [n.id, n]));
  // own recorded summary wins over every assignment source.
  assert.equal(fx.m2Assignment(canvas, byId), "Canvas heading");
  assert.equal(fx.m2Assignment(ses, byId), "Session summary");
  // a child SESSION takes the NEAREST CANVAS assignment, never its parent
  // session's summary or task.
  assert.equal(fx.m2Assignment(childSes, byId), "Canvas heading");
  // the agent's OWN assignment wins over the canvas heading.
  assert.equal(fx.m2Assignment(agent, byId), "Agent task");
  // an agent without its own assignment falls back to the canvas heading.
  assert.equal(fx.m2Assignment(agentNoAs, byId), "Canvas heading");
  // absent everywhere -> absent (the frontend falls back to its own names).
  assert.equal(fx.m2Assignment(bare, byId), null);
  // cycle-safe: a missing/cyclic parent chain terminates at absent.
  const cyclic = mk("session:loop", "session", "session:loop2", { assignment: null, summary: null });
  cyclic.parent = "session:loop2";
  const loop2 = mk("session:loop2", "session", "session:loop", { assignment: null, summary: null });
  const loopById = new Map([[cyclic.id, cyclic], [loop2.id, loop2]]);
  assert.equal(fx.m2Assignment(cyclic, loopById), null);
  // the projection mirrors the precedence on the REAL fixture too.
  const fixture = fx.buildFixture({});
  const fById = new Map(fixture.nodes.map((n) => [n.id, n]));
  for (const r of fx.toM2Records(fixture)) {
    const expected = fx.m2Assignment(fById.get(r.id), fById);
    assert.equal(r.assignment ?? null, expected, `${r.id} effective heading`);
  }
});

test("M2 history object-data gate holds across seeds (malformed stays an opt-in negative)", async () => {
  const fx = await import("./fixture.mjs");
  for (let seed = 0; seed <= 3; seed++) {
    const fixture = fx.buildFixture({ seed });
    for (const n of fixture.nodes) {
      for (const row of fx.m2HistoryRows(fixture, n.id)) {
        // OBJECT DATA GATE: plain object only (never string/array/null).
        assert.equal(typeof row.data, "object", `${n.id} data type`);
        assert.ok(!Array.isArray(row.data) && row.data !== null, `${n.id} data object`);
        assert.equal(typeof row.kind, "string");
      }
    }
  }
});
