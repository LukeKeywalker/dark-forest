// M6 protocol tests — raw Node WebSocket client (no dependencies) against the
// fake server: the REAL M1/M2 wire shapes the compiled frontend speaks.
// Run: node --test e2e/m6/test-protocol.cjs
"use strict";
const test = require("node:test");
const assert = require("node:assert/strict");
const net = require("node:net");
const crypto = require("node:crypto");

async function loadServer() {
  const fx = await import("./fixture.mjs");
  const srv = await import("./fake-server.mjs");
  return { fx, srv };
}

/** Minimal masked-client WebSocket over a raw socket. */
function connect(port) {
  return new Promise((resolve, reject) => {
    const socket = net.connect(port, "127.0.0.1", () => {
      const key = crypto.randomBytes(16).toString("base64");
      socket.write(
        "GET /dark-forest/stream HTTP/1.1\r\n" +
        "Host: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
        `Sec-WebSocket-Key: ${key}\r\nSec-WebSocket-Version: 13\r\n\r\n`);
    });
    let handshook = false;
    let buf = Buffer.alloc(0);
    const messages = [];
    const waiters = [];
    let closed = false;
    socket.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      if (!handshook) {
        const end = buf.indexOf("\r\n\r\n");
        if (end === -1) return;
        const head = buf.subarray(0, end).toString();
        assert.match(head, /HTTP\/1\.1 101/);
        buf = buf.subarray(end + 4);
        handshook = true;
      }
      // Parse unmasked server frames.
      for (;;) {
        if (buf.length < 2) break;
        const opcode = buf[0] & 0x0f;
        let len = buf[1] & 0x7f;
        let off = 2;
        if (len === 126) { if (buf.length < off + 2) break; len = buf.readUInt16BE(off); off += 2; }
        else if (len === 127) { if (buf.length < off + 8) break; len = Number(buf.readBigUInt64BE(off)); off += 8; }
        if (buf.length < off + len) break;
        const payload = buf.subarray(off, off + len);
        buf = buf.subarray(off + len);
        if (opcode === 0x1) {
          const msg = JSON.parse(payload.toString("utf8"));
          messages.push(msg);
          for (const w of waiters.splice(0)) w();
        } else if (opcode === 0x8) {
          closed = true;
          for (const w of waiters.splice(0)) w();
          return;
        }
      }
    });
    socket.on("error", reject);
    socket.on("close", () => { closed = true; for (const w of waiters.splice(0)) w(); });
    const api = {
      messages,
      get closed() { return closed; },
      send(obj) {
        const payload = Buffer.from(JSON.stringify(obj), "utf8");
        const mask = crypto.randomBytes(4);
        const masked = Buffer.from(payload);
        for (let i = 0; i < masked.length; i++) masked[i] ^= mask[i & 3];
        const header = [0x81];
        if (payload.length < 126) header.push(0x80 | payload.length);
        else if (payload.length < 65536) header.push(0x80 | 126, (payload.length >> 8) & 0xff, payload.length & 0xff);
        else header.push(0x80 | 127, 0, 0, 0, 0, 0, 0, 0, 0);
        socket.write(Buffer.concat([Buffer.from(header), mask, masked]));
      },
      async waitFor(predicate, { timeoutMs = 5000, description = "frame" } = {}) {
        const deadline = Date.now() + timeoutMs;
        for (;;) {
          const found = messages.find(predicate);
          if (found) return found;
          if (closed) throw new Error(`socket closed while waiting for ${description}`);
          if (Date.now() > deadline) throw new Error(`timeout waiting for ${description}`);
          await new Promise((r) => {
            const w = r;
            waiters.push(w);
            setTimeout(r, 100);
          });
        }
      },
      destroy() { try { socket.destroy(); } catch { /* gone */ } },
    };
    socket.once("connect", () => resolve(api));
  });
}

test("m2 client: hello -> welcome + m2.supported -> watch -> opened/labels/ready", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  const ws = await connect(server.port);
  try {
    ws.send({ v: 1, type: "hello", clientId: "m2:m3:m4:client-m6test" });
    const welcome = await ws.waitFor((m) => m.type === "welcome", { description: "welcome" });
    assert.equal(welcome.v, 1);
    assert.equal(welcome.actor, "ana");
    assert.deepEqual(welcome.workspaces, [fixture.workspace]);
    assert.ok(Array.isArray(welcome.grants) && welcome.grants.includes("Claim"));
    const supported = await ws.waitFor((m) => m.type === "m2.supported", { description: "m2.supported" });
    assert.deepEqual(supported.stages, ["aggregate", "compact", "full"]);
    assert.equal(supported.maxRows, 499);

    ws.send({
      v: 1, type: "m2.watch", subId: "win-1", generation: "1", anchor: null,
      before: 60, after: 60, depth: 8, layout: "workspace-v1", stage: "full", folds: [],
    });
    const opened = await ws.waitFor((m) => m.type === "m2.opened", { description: "m2.opened" });
    assert.equal(opened.stage, "full");
    assert.equal(opened.band, "geometry");
    assert.equal(opened.seq, 0);
    assert.ok(opened.nodes.length >= 40 && opened.nodes.length <= 128);
    assert.equal(opened.nodes[0].slot, 0);
    const ready = await ws.waitFor((m) => m.type === "m2.ready", { description: "m2.ready" });
    assert.equal(ready.anchorHit, true);
    assert.equal(ready.hasMoreBefore, false);
    const labels = ws.messages.filter((m) => m.type === "m2.chunk" && m.band === "labels");
    assert.ok(labels.length >= 1, "labels band part expected");
    // Every record carries the M2 extras the client validator requires.
    for (const n of opened.nodes) {
      assert.ok(Number.isInteger(n.depth) && Number.isInteger(n.severity) && Number.isInteger(n.slot));
      assert.equal(n.folded, false);
    }
    const claimed = opened.nodes.find((n) => n.conversation);
    assert.ok(claimed && claimed.claim && /^\d+$/.test(claimed.claim.claimRev));

    ws.send({ v: 1, type: "m2.resolve", commandId: "cmd-1", nodeId: "canvas:oak-atlas" });
    const resolved = await ws.waitFor((m) => m.type === "m2.resolve" && m.commandId === "cmd-1", { description: "resolve" });
    assert.equal(resolved.status, "resolved");
    assert.equal(resolved.conversationId, "oak-atlas");
    assert.equal(resolved.observed.owner, "ana");

    ws.send({ v: 1, type: "m2.history", subId: "hist-1", generation: "1", nodeId: "canvas:oak-atlas", cursor: null, limit: 50 });
    const page = await ws.waitFor((m) => m.type === "m2.historyPage", { description: "historyPage" });
    // EXACT canonical values: the wire page must equal the fixture's own
    // history projection for this node, and the canonical enriched history
    // size is 12..24 events per node (J-owned fixture contract).
    const expectedRows = fx.m2HistoryRows(fixture, "canvas:oak-atlas");
    assert.deepEqual(page.rows, expectedRows, "wire history page must equal the canonical fixture projection");
    assert.ok(page.rows.length >= 12 && page.rows.length <= 24,
      `canonical history size ${page.rows.length} outside the 12..24 bound`);
    assert.equal(page.rows.length, fx.historyFor(fixture, "canvas:oak-atlas").length);
    for (const row of page.rows) {
      assert.ok(Number.isFinite(row.t) && row.t >= 0);
      assert.equal(typeof row.kind, "string");
      assert.equal(typeof row.data, "object"); // M2 wire: data is a JSON object
    }
    ws.send({ v: 1, type: "m2.applied", subId: "win-1", generation: "1", through: "0", bytes: 10 });
    ws.send({ v: 1, type: "m2.unwatch", subId: "win-1", generation: "1" });
  } finally {
    ws.destroy();
    await server.close();
  }
});

test("m1 client: hello -> welcome (no m2.supported) -> watch -> opened/ready", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  const ws = await connect(server.port);
  try {
    ws.send({ v: 1, type: "hello", clientId: "raw-m1-client" });
    await ws.waitFor((m) => m.type === "welcome", { description: "welcome" });
    await new Promise((r) => setTimeout(r, 150));
    assert.equal(ws.messages.filter((m) => m.type === "m2.supported").length, 0,
      "m2.supported must NEVER be sent to a non-m2 client");
    ws.send({ v: 1, type: "watch", subId: "m1-win", generation: "1", anchor: null, before: 10, after: 10 });
    const opened = await ws.waitFor((m) => m.type === "opened", { description: "opened" });
    assert.ok(opened.nodes.every((n) => n.id && n.state));
    const ready = await ws.waitFor((m) => m.type === "ready", { description: "ready" });
    assert.equal(ready.watermark, "0");
  } finally {
    ws.destroy();
    await server.close();
  }
});

test("protocol violations close the socket; hello must be first", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  // Case 1: first frame is not hello.
  const ws1 = await connect(server.port);
  ws1.send({ v: 1, type: "watch", subId: "x", generation: "1" });
  await ws1.waitFor(() => false, { timeoutMs: 2000, description: "close" }).catch(() => {});
  // The client side only learns of closure via the close event; poll it.
  for (let i = 0; i < 40 && !ws1.closed; i++) await new Promise((r) => setTimeout(r, 50));
  assert.ok(ws1.closed, "socket must be closed after a non-hello first frame");
  ws1.destroy();
  // Case 2: bad version.
  const ws2 = await connect(server.port);
  ws2.send({ v: 2, type: "hello", clientId: "m2:x" });
  for (let i = 0; i < 40 && !ws2.closed; i++) await new Promise((r) => setTimeout(r, 50));
  assert.ok(ws2.closed, "socket must be closed after a version mismatch");
  ws2.destroy();
  await server.close();
  assert.ok(server.stats.protocolViolations >= 2, `violations recorded: ${server.stats.protocolViolations}`);
});

// ---------------------------------------------------------------- J2 additions

/** All DFS descendants of `id` (ids included), from the canonical fixture. */
function descendantsOf(fixture, id) {
  const out = new Set([id]);
  let grew = true;
  while (grew) {
    grew = false;
    for (const n of fixture.nodes) {
      if (n.parent !== null && out.has(n.parent) && !out.has(n.id)) { out.add(n.id); grew = true; }
    }
  }
  return out;
}

/** Geometry-band node rows of one (subId, generation), in wire arrival order. */
function geometryNodes(ws, subId, generation) {
  const nodes = [];
  for (const m of ws.messages) {
    if ((m.type === "m2.opened" || m.type === "m2.chunk") && m.subId === subId &&
      m.generation === generation && m.band === "geometry") {
      nodes.push(...m.nodes);
    }
  }
  return nodes;
}

/** The first SSE snapshot frame of /legacy/events (bounded, loopback). */
function readSseSnapshot(port) {
  const http = require("node:http");
  return new Promise((resolve, reject) => {
    const req = http.get({ host: "127.0.0.1", port, path: "/legacy/events" }, (res) => {
      let buf = "";
      res.on("data", (chunk) => {
        buf += chunk.toString();
        const idx = buf.indexOf("\n\n");
        if (idx === -1) return;
        req.destroy();
        try {
          const line = buf.slice(0, idx).split("\n").find((l) => l.startsWith("data: "));
          resolve(JSON.parse(line.slice("data: ".length)));
        } catch (err) { reject(err); }
      });
    });
    req.on("error", reject);
    const timer = setTimeout(() => { req.destroy(); reject(new Error("sse timeout")); }, 5000);
    timer.unref();
  });
}

test("welcome roles/layout/real keys; m3.choices only for negotiated m2:m3 clients", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  // Negotiated m2:m3 client: welcome (exact frozen keys, canonical grant
  // vocabulary, registered layout), m2.supported, then EXACTLY ONE bounded
  // m3.choices (m3-contract §1).
  const ws = await connect(server.port);
  try {
    ws.send({ v: 1, type: "hello", clientId: "m2:m3:client-j2test" });
    const welcome = await ws.waitFor((m) => m.type === "welcome", { description: "welcome" });
    assert.deepEqual(Object.keys(welcome).sort(), ["actor", "grants", "layoutVersion", "type", "v", "workspaces"],
      "welcome must carry EXACTLY the frozen M1 welcome keys");
    assert.deepEqual(welcome.grants, ["Read", "Claim", "Plant"], "canonical grant vocabulary only");
    assert.equal(welcome.layoutVersion, "workspace-v1", "registered layout name only");
    assert.equal(welcome.actor, "ana");
    const supported = await ws.waitFor((m) => m.type === "m2.supported", { description: "m2.supported" });
    assert.deepEqual(Object.keys(supported).sort(), ["budgetBytes", "historyLimit", "maxRows", "stages", "type", "v"]);
    const choices = await ws.waitFor((m) => m.type === "m3.choices", { description: "m3.choices" });
    assert.deepEqual(Object.keys(choices).sort(), ["choices", "type", "v"]);
    assert.ok(Array.isArray(choices.choices));
    assert.ok(choices.choices.length >= 1 && choices.choices.length <= 16, "bounded choices set");
    for (const c of choices.choices) {
      assert.deepEqual(Object.keys(c).sort(), ["profile", "workspace"], "choice entries carry exactly workspace+profile");
      assert.equal(c.workspace, fixture.workspace);
      assert.match(c.profile, /^[A-Za-z0-9._:-]{1,32}$/);
    }
    // Server-sorted ascending (workspace, profile); no duplicates.
    const keys = choices.choices.map((c) => `${c.workspace}/${c.profile}`);
    assert.deepEqual([...keys].sort(), keys, "choices must arrive sorted ascending");
    assert.equal(new Set(keys).size, keys.length, "no duplicate choices");
    await new Promise((r) => setTimeout(r, 200));
    assert.equal(ws.messages.filter((m) => m.type === "m3.choices").length, 1,
      "EXACTLY ONE m3.choices per connection");
  } finally {
    ws.destroy();
  }
  // A raw m2: client (no m3 segment) NEVER receives any m3.* frame.
  const ws2 = await connect(server.port);
  try {
    ws2.send({ v: 1, type: "hello", clientId: "m2:client-j2test" });
    await ws2.waitFor((m) => m.type === "m2.supported", { description: "m2.supported" });
    await new Promise((r) => setTimeout(r, 200));
    assert.equal(ws2.messages.filter((m) => m.type.startsWith("m3.")).length, 0,
      "m3.* frames must NEVER reach a non-negotiated client");
  } finally {
    ws2.destroy();
  }
  await server.close();
});

test("m3 submissions are refused without disclosure; malformed m3 frames violate", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  const ws = await connect(server.port);
  try {
    ws.send({ v: 1, type: "hello", clientId: "m2:m3:client-j2reject" });
    await ws.waitFor((m) => m.type === "m3.choices", { description: "m3.choices" });
    // Valid m3.plant -> the closed no-disclosure refusal (panel-only fake:
    // nothing external is ever submitted).
    ws.send({ v: 1, type: "m3.plant", commandId: "cmd-j2-1", workspace: fixture.workspace, profile: "gardener" });
    const rejected = await ws.waitFor((m) => m.type === "m3.rejected", { description: "m3.rejected" });
    assert.deepEqual(Object.keys(rejected).sort(), ["code", "commandId", "type", "v"],
      "rejection carries EXACTLY commandId + code (no workspace/profile/reason/uuid)");
    assert.equal(rejected.commandId, "cmd-j2-1");
    assert.equal(rejected.code, "unavailable");
    // m3.status lookup -> the same closed refusal (distinct command id so
    // the second rejection is unambiguous on the wire).
    ws.send({ v: 1, type: "m3.status", commandId: "cmd-j2-lookup" });
    const status = await ws.waitFor((m) => m.type === "m3.rejected" && m.commandId === "cmd-j2-lookup", { description: "status rejection" });
    assert.equal(status.code, "unavailable");
    // Malformed m3 frame (client-supplied actor — the real codec refuses):
    // protocol violation, socket closed.
    ws.send({ v: 1, type: "m3.plant", commandId: "cmd-j2-2", workspace: fixture.workspace, profile: "gardener", actor: "ana" });
    for (let i = 0; i < 40 && !ws.closed; i++) await new Promise((r) => setTimeout(r, 50));
    assert.ok(ws.closed, "socket must be closed after a malformed m3 frame");
  } finally {
    ws.destroy();
  }
  await server.close();
  assert.ok(server.stats.m3Plant >= 1 && server.stats.m3Rejected >= 2);
});

test("m2.watch folds collapse the subtree; the folded row stays unfoldable", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  const ws = await connect(server.port);
  try {
    ws.send({ v: 1, type: "hello", clientId: "m2:client-j2fold" });
    await ws.waitFor((m) => m.type === "m2.supported", { description: "m2.supported" });
    // Baseline: the full canonical projection.
    ws.send({ v: 1, type: "m2.watch", subId: "win-fold", generation: "1", anchor: null,
      before: 60, after: 60, depth: 8, layout: "workspace-v1", stage: "compact", folds: [] });
    await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "1", { description: "ready gen 1" });
    const base = geometryNodes(ws, "win-fold", "1");
    assert.equal(base.length, fixture.nodes.length);
    // Fold a node that HAS children.
    const foldTarget = fixture.nodes.find((n) =>
      n.kind === "session" && fixture.nodes.some((c) => c.parent === n.id));
    assert.ok(foldTarget, "fixture must contain a foldable session");
    const hidden = descendantsOf(fixture, foldTarget.id);
    hidden.delete(foldTarget.id);
    ws.send({ v: 1, type: "m2.watch", subId: "win-fold", generation: "2", anchor: null,
      before: 60, after: 60, depth: 8, layout: "workspace-v1", stage: "compact", folds: [foldTarget.id] });
    await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "2", { description: "ready gen 2" });
    const folded = geometryNodes(ws, "win-fold", "2");
    assert.equal(folded.length, fixture.nodes.length - hidden.size, "folded subtree must be hidden");
    const foldedIds = new Set(folded.map((n) => n.id));
    assert.ok(foldedIds.has(foldTarget.id), "the folded row STAYS visible (unfold control)");
    for (const id of hidden) assert.ok(!foldedIds.has(id), `folded descendant leaked: ${id}`);
    const row = folded.find((n) => n.id === foldTarget.id);
    assert.equal(row.folded, true, "the folded record carries folded: true");
    // Slots RECOMPUTED: contiguous 0..n-1 in DFS arrival order.
    folded.forEach((n, i) => assert.equal(n.slot, i, `slot ${n.id}`));
    // Unfold (advanced generation, no folds): the subtree returns — no
    // stale/noop projection.
    ws.send({ v: 1, type: "m2.watch", subId: "win-fold", generation: "3", anchor: null,
      before: 60, after: 60, depth: 8, layout: "workspace-v1", stage: "compact", folds: [] });
    await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "3", { description: "ready gen 3" });
    const unfolded = geometryNodes(ws, "win-fold", "3");
    assert.equal(unfolded.length, fixture.nodes.length, "unfold must restore the full projection");
    assert.equal(unfolded.find((n) => n.id === foldTarget.id).folded, false);
    // Unknown fold ids are ignored, not violations.
    ws.send({ v: 1, type: "m2.watch", subId: "win-fold", generation: "4", anchor: null,
      before: 60, after: 60, depth: 8, layout: "workspace-v1", stage: "compact",
      folds: ["session:does-not-exist"] });
    const ready4 = await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "4", { description: "ready gen 4" });
    assert.equal(ready4.anchorHit, true);
    assert.equal(geometryNodes(ws, "win-fold", "4").length, fixture.nodes.length);
    assert.equal(server.stats.protocolViolations, 0);
  } finally {
    ws.destroy();
    await server.close();
  }
});

test("m2.watch view search projects hits + ancestor context rows in slot order", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  const ws = await connect(server.port);
  try {
    ws.send({ v: 1, type: "hello", clientId: "m2:client-j2search" });
    await ws.waitFor((m) => m.type === "m2.supported", { description: "m2.supported" });
    const view = (search) => ({
      search,
      excludedWorkspaces: [], excludedOutcomes: [], excludedActions: [],
      failedOnly: false, unclaimedOnly: false, time: { kind: "all" },
    });
    // Search "oak-atlas": every oak-subtree id contains the slug, so the
    // projection is exactly the oak subtree (root + descendants).
    ws.send({ v: 1, type: "m2.watch", subId: "win-search", generation: "1", anchor: null,
      before: 60, after: 60, depth: 8, layout: "workspace-v1", stage: "compact", folds: [],
      view: view("oak-atlas") });
    await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "1", { description: "ready" });
    const rows = geometryNodes(ws, "win-search", "1");
    const expected = [...descendantsOf(fixture, "canvas:oak-atlas")].sort();
    assert.deepEqual(rows.map((n) => n.id).sort(), expected, "search projection = matching subtree");
    assert.ok(rows.length > 0 && rows.length < fixture.nodes.length, "search must actually narrow the window");
    rows.forEach((n, i) => assert.equal(n.slot, i), "slots recomputed 0..n-1");
    // DFS invariant within the filtered page.
    const slotOf = new Map(rows.map((n) => [n.id, n.slot]));
    for (const n of rows) {
      if (n.parent && slotOf.has(n.parent)) assert.ok(n.slot > slotOf.get(n.parent), `${n.id} after parent`);
    }
    // Ancestor context: a deep LEAF needle admits the leaf + its ancestors
    // as real rows, nothing else (the leaf's descendants do NOT match).
    const leaf = "session:birch-signal-1";
    assert.ok(fixture.nodes.some((n) => n.id === leaf));
    ws.send({ v: 1, type: "m2.watch", subId: "win-search", generation: "2", anchor: null,
      before: 60, after: 60, depth: 8, layout: "workspace-v1", stage: "compact", folds: [],
      view: view(leaf) });
    await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "2", { description: "ready gen 2" });
    const leafRows = geometryNodes(ws, "win-search", "2");
    assert.deepEqual(leafRows.map((n) => n.id), ["canvas:birch-signal", leaf],
      "hits plus ancestor context rows, DFS order");
    assert.deepEqual(leafRows.map((n) => n.slot), [0, 1]);
    // failedOnly over the same surface: every failed run survives as a hit;
    // ancestor context rows may ride along (ViewFilter CONTEXT ANCESTORS).
    ws.send({ v: 1, type: "m2.watch", subId: "win-search", generation: "3", anchor: null,
      before: 60, after: 60, depth: 8, layout: "workspace-v1", stage: "compact", folds: [],
      view: { ...view(""), failedOnly: true } });
    await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "3", { description: "ready gen 3" });
    const failedRows = geometryNodes(ws, "win-search", "3");
    const failedIds = new Set(fixture.nodes.filter((n) => n.state === "failed").map((n) => n.id));
    assert.ok(failedRows.length >= 1, "fixture must exercise failedOnly");
    for (const id of failedIds) {
      assert.ok(failedRows.some((n) => n.id === id), `failed run ${id} must survive failedOnly`);
    }
    // Malformed view (unknown key) is a protocol violation.
    ws.send({ v: 1, type: "m2.watch", subId: "win-search", generation: "4", anchor: null,
      before: 60, after: 60, depth: 8, layout: "workspace-v1", stage: "compact", folds: [],
      view: { ...view(""), inventedKey: true } });
    for (let i = 0; i < 40 && !ws.closed; i++) await new Promise((r) => setTimeout(r, 50));
    assert.ok(ws.closed, "socket must be closed after a malformed view");
  } finally {
    ws.destroy();
    await server.close();
  }
});

test("stage handling: aggregate roots-only without labels; compact/full geometry+labels", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  const ws = await connect(server.port);
  try {
    ws.send({ v: 1, type: "hello", clientId: "m2:client-j2stage" });
    await ws.waitFor((m) => m.type === "m2.supported", { description: "m2.supported" });
    const watch = (stage, generation) => ws.send({ v: 1, type: "m2.watch", subId: `win-${stage}`, generation,
      anchor: null, before: 60, after: 60, depth: 8, layout: "workspace-v1", stage, folds: [] });
    // AGGREGATE: roots only, aggregate counts, NO badge, geometry band ONLY
    // (aggregate rows carry no GL label — m2-contract §5).
    watch("aggregate", "1");
    const readyAgg = await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "1", { description: "ready agg" });
    assert.equal(readyAgg.stage, "aggregate", "ready stage must equal the snapshot parts");
    const aggParts = ws.messages.filter((m) => (m.type === "m2.opened" || m.type === "m2.chunk") &&
      m.subId === "win-aggregate" && m.generation === "1");
    assert.ok(aggParts.length >= 1);
    for (const p of aggParts) {
      assert.equal(p.band, "geometry", "aggregate stage serves the geometry band only");
      assert.equal(p.stage, "aggregate");
    }
    const aggNodes = geometryNodes(ws, "win-aggregate", "1");
    assert.equal(aggNodes.length, 6, "aggregate rows are ROOTS only");
    for (const n of aggNodes) {
      assert.equal(n.topLevelCanvas, true);
      assert.equal(n.badge, undefined, "aggregate rows carry no badge");
      assert.ok(Number.isInteger(n.aggregateRuns) && n.aggregateRuns >= 0);
      assert.ok(Number.isInteger(n.aggregateActivity) && n.aggregateActivity >= 0);
    }
    // The wide root carries the largest descendant count.
    const cedar = aggNodes.find((n) => n.id === "canvas:cedar-relay");
    assert.ok(cedar.aggregateRuns >= 9, "cedar-relay aggregateRuns must cover its wide branch");
    // COMPACT + FULL: individual nodes, geometry AND labels bands on the
    // SAME slots, stage echoed on every part and on ready.
    watch("compact", "2");
    const readyCompact = await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "2", { description: "ready compact" });
    assert.equal(readyCompact.stage, "compact");
    const compactParts = ws.messages.filter((m) => (m.type === "m2.opened" || m.type === "m2.chunk") &&
      m.subId === "win-compact" && m.generation === "2");
    assert.deepEqual([...new Set(compactParts.map((p) => p.band))].sort(), ["geometry", "labels"]);
    const compactNodes = geometryNodes(ws, "win-compact", "2");
    assert.equal(compactNodes.length, fixture.nodes.length, "compact serves individual nodes");
    const labelsNodes = [];
    for (const m of compactParts) if (m.band === "labels") labelsNodes.push(...m.nodes);
    assert.deepEqual(labelsNodes.map((n) => n.id), compactNodes.map((n) => n.id),
      "labels overlay the SAME ids/slots as geometry");
    assert.deepEqual(labelsNodes.map((n) => n.slot), compactNodes.map((n) => n.slot));
    watch("full", "3");
    const readyFull = await ws.waitFor((m) => m.type === "m2.ready" && m.generation === "3", { description: "ready full" });
    assert.equal(readyFull.stage, "full");
    assert.equal(geometryNodes(ws, "win-full", "3").length, fixture.nodes.length);
    // Unregistered layout / bad stage are violations.
    ws.send({ v: 1, type: "m2.watch", subId: "win-bad", generation: "1", anchor: null,
      before: 60, after: 60, depth: 8, layout: "made-up-layout", stage: "compact", folds: [] });
    for (let i = 0; i < 40 && !ws.closed; i++) await new Promise((r) => setTimeout(r, 50));
    assert.ok(ws.closed, "unregistered layout must violate");
  } finally {
    ws.destroy();
    await server.close();
  }
});

test("m2.history honors limit and cursor pagination; rows stay newest-first", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  const ws = await connect(server.port);
  try {
    ws.send({ v: 1, type: "hello", clientId: "m2:client-j2hist" });
    await ws.waitFor((m) => m.type === "m2.supported", { description: "m2.supported" });
    const nodeId = "canvas:oak-atlas";
    const canonical = fx.m2HistoryRows(fixture, nodeId);
    // WIRE unit check (M6 REAL-1/REAL-2): instants are integer epoch
    // MILLISECONDS (producer seconds rounded exactly once by the fixture).
    for (const row of canonical) {
      assert.ok(Number.isInteger(row.t) && row.t > 0, `wire t must be integer millis: ${row.t}`);
    }
    assert.ok(canonical.length >= 12 && canonical.length <= 24);
    // Page 1: limit 5.
    ws.send({ v: 1, type: "m2.history", subId: "hist-j2", generation: "1", nodeId, cursor: null, limit: 5 });
    const page1 = await ws.waitFor((m) => m.type === "m2.historyPage" && m.cursor !== undefined && m.rows.length > 0, { description: "page 1" });
    assert.equal(page1.rows.length, 5, "the server must honor the client limit");
    assert.deepEqual(page1.rows, canonical.slice(0, 5));
    assert.equal(page1.hasMore, canonical.length > 5);
    assert.equal(page1.cursor, page1.hasMore ? "5" : null);
    // Walk the cursor to the end; the concatenated pages equal the canonical
    // newest-first projection exactly. Each next page is identified by its
    // first row's unique timestamp (waitFor re-evaluates every stored
    // message, so index/cursor-count predicates would re-match old pages).
    const collected = [...page1.rows];
    let cursor = page1.cursor;
    let guard = 0;
    while (cursor !== null && guard++ < 10) {
      const offset = collected.length;
      ws.send({ v: 1, type: "m2.history", subId: "hist-j2", generation: "1", nodeId, cursor, limit: 5 });
      const page = await ws.waitFor((m) => m.type === "m2.historyPage" && m.nodeId === nodeId &&
        m.rows.length > 0 && m.rows[0].t === canonical[offset].t, { description: "page" });
      assert.ok(page.rows.length <= 5);
      collected.push(...page.rows);
      cursor = page.cursor;
    }
    assert.deepEqual(collected, canonical, "paginated history must equal the canonical projection");
    for (let i = 1; i < collected.length; i++) {
      assert.ok(collected[i - 1].t > collected[i].t, "rows must stay newest-first across pages");
    }
    // Unknown node: empty page, no violation (bounded fallback).
    ws.send({ v: 1, type: "m2.history", subId: "hist-j2", generation: "1", nodeId: "session:nope-0", cursor: null, limit: 10 });
    const empty = await ws.waitFor((m) => m.type === "m2.historyPage" && m.nodeId === "session:nope-0", { description: "empty page" });
    assert.deepEqual(empty.rows, []);
    assert.equal(empty.hasMore, false);
    // Out-of-bounds limit is a protocol violation.
    ws.send({ v: 1, type: "m2.history", subId: "hist-j2", generation: "1", nodeId, cursor: null, limit: 0 });
    for (let i = 0; i < 40 && !ws.closed; i++) await new Promise((r) => setTimeout(r, 50));
    assert.ok(ws.closed, "limit 0 must violate");
  } finally {
    ws.destroy();
    await server.close();
  }
});

test("legacy Plant surface: bounded choices, refused submissions, plant-only capabilities", async () => {
  const { fx, srv } = await loadServer();
  const fixture = fx.buildFixture({});
  const server = await srv.startFakeServer(fixture);
  try {
    // The original frontend's snapshot carries the SAME minimal plant-only
    // capability (state.js shows the planner only when capabilities.plant ===
    // true && canvas_origin); management/explanations stay OFF; the origin is
    // loopback-only.
    const snap = await readSseSnapshot(server.port);
    assert.deepEqual(snap.capabilities, { plant: true, management: false, explanations: false });
    assert.match(snap.canvas_origin, /^http:\/\/127\.0\.0\.1:\d+$/, "canvas_origin must stay loopback");
    // choices: bounded authorized set in the ORIGINAL frontend's shape.
    const ok = await fetch(`${server.origin}/legacy/plant`, {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ action: "choices" }),
    });
    assert.equal(ok.status, 200);
    const choices = await ok.json();
    assert.ok(Array.isArray(choices.workspaces) && choices.workspaces.length >= 1);
    assert.equal(choices.workspaces[0].path, fixture.workspace);
    assert.ok(typeof choices.workspaces[0].name === "string");
    assert.ok(Array.isArray(choices.profiles) && choices.profiles.length >= 1 && choices.profiles.length <= 16);
    for (const p of choices.profiles) {
      assert.ok(typeof p.id === "string" && p.id.length >= 1 && p.id.length <= 32);
      assert.ok(typeof p.name === "string" && p.name.length >= 1);
    }
    assert.ok(choices.profiles.some((p) => p.id === choices.active_agent_profile_id));
    assert.equal(choices.active_workspace_path, fixture.workspace);
    // Real submissions are REFUSED (panel-only harness; nothing external).
    for (const action of ["create_conversation", "create_workspace"]) {
      const refused = await fetch(`${server.origin}/legacy/plant`, {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action, conversation_id: "00000000-0000-4000-8000-000000000000", workspace: fixture.workspace, profile: "gardener", path: "/new" }),
      });
      assert.equal(refused.status, 403, `${action} must be refused`);
    }
    const unknown = await fetch(`${server.origin}/legacy/plant`, {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ action: "invented" }),
    });
    assert.equal(unknown.status, 400);
    const wrongType = await fetch(`${server.origin}/legacy/plant`, {
      method: "POST", headers: { "Content-Type": "text/plain" },
      body: JSON.stringify({ action: "choices" }),
    });
    assert.equal(wrongType.status, 415);
    assert.ok(server.stats.plantChoices >= 1 && server.stats.plantRejected >= 2);
    assert.equal(server.stats.httpErrors, 0, "the plant route must not pollute the error budget");
  } finally {
    await server.close();
  }
});
