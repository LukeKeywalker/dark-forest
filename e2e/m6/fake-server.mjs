// M6 synthetic isolated loopback server — ONE process, TWO clearly separated
// fake routes, NO dependencies, NO external calls, NO database, NO real
// Canvas. Owned by e2e/m6 (worker J2, transferred from A).
//
//   /dark-forest/ready        — readiness probe (200).
//   /dark-forest/stream       — WebSocket: the REAL M1/M2/M3 wire family
//                               (browser/contract.md §3, browser/m2-contract.md,
//                               browser/m3-contract.md) spoken by a minimal
//                               deterministic Node fake that serves the M6
//                               fixture. This is the fake backend for the REAL
//                               compiled Scala.js frontend (browser/web) — not
//                               a mock render. Per-view m2.watch projection:
//                               folds collapse subtrees (folded rows stay
//                               visible/unfoldable), an optional view filter
//                               admits search hits + their ancestor context
//                               rows (core ViewFilter semantics) with slots
//                               RECOMPUTED over the DFS order; the aggregate
//                               stage serves roots-only aggregate rows.
//   /rewrite/**               — static serving of browser/web (index.html,
//                               main.js HMR shim, dist/main.js real bundle,
//                               style.css) exactly as the production server
//                               serves the compiled frontend.
//   /legacy/**                — static serving of darkforest/web/static (the
//                               ORIGINAL local dashboard frontend, read-only).
//   /legacy/events            — synthetic SSE stream (one deterministic
//                               snapshot, then keep-alives) for the original
//                               EventSource feed. The snapshot carries the
//                               SAME minimal plant-only capabilities the
//                               original frontend needs (management.js reads
//                               capabilities.plant + canvas_origin); the
//                               canvas_origin is this fake's own LOOPBACK
//                               origin — never an external endpoint.
//   /legacy/history?node=<id> — synthetic per-node history rows.
//   /legacy/plant             — POST-only synthetic Plant surface for the
//                               ORIGINAL frontend: `choices` answers with the
//                               bounded authorized (workspace, profile) set;
//                               real submissions (create_workspace /
//                               create_conversation) are REFUSED (403) — the
//                               panel may open, nothing external is ever
//                               submitted. The REWRITE side gets the same
//                               authorization as ONE bounded m3.choices per
//                               negotiated `m2:m3:` connection; its m3.plant /
//                               m3.status submissions receive the closed
//                               no-disclosure m3.rejected refusal.
//
// NEVER announced: unsupported operation capabilities (management,
// explanations stay OFF everywhere) and M4 jobs. Synthetic identities only.
//
// Bounds (e2e runbook §harness): loopback bind only (127.0.0.1, port 0 = OS
// allocated), 64 KiB inbound message cap (the M1 client cap), one bounded
// keep-alive timer per SSE connection, all sockets/timers torn down by
// close(). Protocol violations are counted and the offending socket closed —
// never silently ignored. Nothing is ever logged with payloads.
import http from "node:http";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { toM2Records, toLegacySnapshot, historyFor, m2HistoryRows } from "./fixture.mjs";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
export const REWRITE_WEB_DIR = path.join(REPO_ROOT, "browser/web");
export const LEGACY_STATIC_DIR = path.join(REPO_ROOT, "darkforest/web/static");

const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const MAX_INBOUND = 64 * 1024; // M1 client→server cap (browser/contract.md §1)
const PROTOCOL_VERSION = 1;
const MAX_NODES_PER_PART = 128; // wire M2Protocol.Limits.MaxNodesPerPart

// ---- frozen wire bounds (browser/m2-contract.md §8, browser/m3-contract.md
// §2-3, M4ViewCodec.Limits, M4Filters). The fake validates the SAME closed
// key sets and bounds the real codecs enforce — never looser, never tighter.
const NODE_ID_RE = /^[A-Za-z0-9._:-]{1,180}$/;
const CONTROL_RE = /[\x00-\x1f\x7f]/;
const MAX_FOLDS = 64; // M2Protocol.Limits.MaxFolds
const MAX_HISTORY_LIMIT = 200; // contract §8: history limit 1..200
const MAX_CURSOR = 512; // contract §8: history cursor ≤ 512
const MAX_WINDOW_ROWS = 499; // contract §8: before + after ≤ 499
const MAX_DEPTH = 64; // contract §8: depth 1..64
const MAX_SEARCH_CHARS = 180; // M4Filters.MaxSearchLength
const MAX_DURATION_SECONDS = 31536000; // M4ViewCodec.Limits.MaxDurationSeconds
const MAX_SAFE_MAGNITUDE = 9007199254740992; // 2^53 (M4ViewCodec)
const MAX_COMMAND_ID = 128; // M3Protocol.Limits.MaxCommandId
const MAX_WORKSPACE = 64; // M3Protocol.Limits.MaxWorkspace
const MAX_PROFILE = 32; // M3Protocol.Limits.MaxProfile
const MAX_M3_CHOICES = 16; // M3Protocol.Limits.MaxChoices
const WORKSPACE_ID_RE = /^[A-Za-z0-9._:-]{1,64}$/;
/** Synthetic authorized Plant profiles for the fake's CreationStore stand-in
 *  (m3-contract §1 synthetic baseline shape; kept ASCENDING — the server
 *  sorts, the client uses the server order as-is). */
const M3_PROFILES = Object.freeze(["gardener", "scout"]);

/** Exact key-set check: every key of `frame` must be in `allowed`, and every
 *  key of `required` must be present (the M2Codec exact/exactRequired
 *  discipline; unknown keys are refused). */
function checkKeys(frame, required, allowed) {
  const keys = Object.keys(frame);
  for (const key of required) if (!Object.prototype.hasOwnProperty.call(frame, key)) return false;
  return keys.every((k) => allowed.includes(k));
}

/** REGISTERED layout names — the SAME closed set the real server and the
 *  named tests pin: core `Screen.KnownNames` / `Screen.resolve`,
 *  `WsSession.LayoutName`, `WindowSpec.KnownLayouts`, and the wire specs
 *  (WsProtocolSpec, M2ProtocolSpec, M2TestSupport all use "workspace-v1").
 *  INVARIANT: the fake may ONLY ever announce/accept registered names — an
 *  unregistered layoutVersion silently suppresses the base layout's
 *  search/zoom/details controls in the real browser, so this list (not a
 *  simulation-local string) is the single source. No simulation-specific
 *  product code: the value comes from the product's closed declaration. */
export const REGISTERED_LAYOUTS = Object.freeze(["workspace-v1"]);
const LAYOUT_NAME = "workspace-v1";
if (!REGISTERED_LAYOUTS.includes(LAYOUT_NAME)) {
  throw new Error(`fake-server invariant violated: layout ${LAYOUT_NAME} is not registered`);
}

const MIME = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".mjs": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".map": "application/json; charset=utf-8",
  ".png": "image/png",
  ".svg": "image/svg+xml",
  ".webmanifest": "application/manifest+json",
  ".ico": "image/x-icon",
};

/** The synthetic capabilities this fake implements (all three are real):
 *  server-side view filtering (m2.watch.view), the plant surfaces (m3.choices
 *  + the legacy choices endpoint) and per-view folds. matrix.mjs passes the
 *  requested subset and reads `server.features` back. */
const SUPPORTED_FEATURES = Object.freeze({ search: true, plant: true, folds: true });

/** A16 closed set of bounded, DEDICATED fault modes (opt-in isolated
 *  negatives for test coverage; never active in a normal supported run). */
export const FAULT_MODES = Object.freeze([
  "history-string",             // malformed HistoryRow.data (string) → badRequest refusal
  "ws-refusal",                 // WS refused before ready (explicit Refused never ok)
  "ws-disconnect-after-ready",  // healthy content first, transport dies after
  "sse-transient",              // legacy SSE dies once, then recovers (latched transient)
  "sse-stale",                  // legacy SSE never recovers (stale/disconnected persists)
]);

/** Start the fake server on an ephemeral loopback port. Resolves once bound. */
export async function startFakeServer(fixture, { assetRoots = {}, features = SUPPORTED_FEATURES, fault = null } = {}) {
  // A16: bounded, DEDICATED fault modes — opt-in isolated negatives only.
  // Never active in a normal supported run; validated against the closed set.
  if (fault !== null && !FAULT_MODES.includes(fault)) {
    throw new Error(`unknown fault mode: ${fault} (closed set: ${FAULT_MODES.join(", ")})`);
  }
  const enabled = {
    search: features?.search === true,
    plant: features?.plant === true,
    folds: features?.folds === true,
  };
  const records = toM2Records(fixture);
  // The legacy snapshot JSON is finalized AFTER bind (canvas_origin carries
  // the bound loopback port); the SSE route reads it at request time.
  let snapshotJson = "";
  const stats = {
    wsConnections: 0, wsClosed: 0, protocolViolations: 0,
    hello: 0, welcome: 0, m2Supported: 0, m2Watch: 0, m2Resolve: 0,
    m2History: 0, applied: 0, unwatch: 0, sseConnections: 0,
    staticRequests: 0, httpErrors: 0, hostViolations: 0,
    m3Choices: 0, m3Plant: 0, m3Rejected: 0,
    plantChoices: 0, plantRejected: 0,
  };
  // LOOPBACK-ONLY enforcement: once bound, every request must carry a
  // loopback Host header (bare 127.0.0.1 for raw clients, 127.0.0.1:<port>
  // for browsers); anything else is refused and counted (the fake server
  // never serves or proxies anything off this machine).
  const isLoopbackHost = (h) => typeof h === "string" && /^127\.0\.0\.1(:\d+)?$/.test(h);
  let expectedHost = null;
  const sseTimers = new Set();
  let sseRequests = 0;
  const sockets = new Set();

  const server = http.createServer((req, res) => {
    const url = new URL(req.url, "http://127.0.0.1");
    const route = url.pathname;
    if (expectedHost !== null && !isLoopbackHost(req.headers.host)) {
      stats.hostViolations += 1;
      res.writeHead(421, { "Content-Type": "text/plain" });
      res.end("misdirected request");
      return;
    }
    try {
      if (req.method === "GET" && route === "/dark-forest/ready") {
        res.writeHead(200, { "Content-Type": "text/plain" });
        res.end("ok");
        return;
      }
      if (req.method === "GET" && route === "/legacy/events") {
        res.writeHead(200, {
          "Content-Type": "text/event-stream",
          "Cache-Control": "no-store",
          Connection: "keep-alive",
        });
        stats.sseConnections += 1;
        sseRequests += 1;
        // A16 sse-transient: the doomed FIRST connection announces a 50ms
        // reconnect window via the SSE retry field, so EventSource's
        // automatic recovery lands INSIDE the capture window instead of the
        // browser default (~3s — after the screenshot). sse-stale gets no
        // retry field: it never recovers, exactly as now.
        if (fault === "sse-transient" && sseRequests === 1) res.write("retry: 50\n\n");
        res.write(`data: ${snapshotJson}\n\n`);
        // A16 negative modes: the ORIGINAL SSE feed dies after the first
        // snapshot. sse-transient kills ONLY the first connection (EventSource
        // reconnects → healthy recovery → the harness LATCHES the transient);
        // sse-stale kills every connection (stale/disconnected persists).
        const killSse = fault === "sse-stale" || (fault === "sse-transient" && sseRequests === 1);
        if (killSse) {
          const t = setTimeout(() => { try { res.end(); } catch { /* closed */ } }, 300);
          sseTimers.add(t);
          const cleanup = () => {
            clearTimeout(t);
            sseTimers.delete(t);
            res.removeListener("close", cleanup);
          };
          res.on("close", cleanup);
          return;
        }
        const timer = setInterval(() => {
          try { res.write(": m6-keepalive\n\n"); } catch { /* closed */ }
        }, 4000);
        sseTimers.add(timer);
        const cleanup = () => {
          clearInterval(timer);
          sseTimers.delete(timer);
          res.removeListener("close", cleanup);
        };
        res.on("close", cleanup);
        return;
      }
      if (req.method === "GET" && route === "/legacy/history") {
        const nodeId = url.searchParams.get("node");
        const node = fixture.nodes.find((n) => n.id === nodeId);
        if (!node) {
          stats.httpErrors += 1;
          res.writeHead(404, { "Content-Type": "application/json" });
          res.end(JSON.stringify({ error: "unknown node" }));
          return;
        }
        res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" });
        res.end(JSON.stringify(historyFor(fixture, nodeId)));
        return;
      }
      // Synthetic Plant surface for the ORIGINAL frontend (management.js):
      // POST-only, bounded body, JSON content type (the real server's plant
      // route discipline). `choices` opens the panel with the bounded
      // authorized set; real submissions are REFUSED — nothing external.
      if (req.method === "POST" && route === "/legacy/plant") {
        handleLegacyPlant(req, res);
        return;
      }
      // Static routes: /rewrite/** -> browser/web, /legacy/** -> darkforest/web/static.
      for (const [prefix, dir] of [
        ["/rewrite/", assetRoots.rewrite ?? REWRITE_WEB_DIR],
        ["/legacy/", assetRoots.legacy ?? LEGACY_STATIC_DIR],
      ]) {
        if (!route.startsWith(prefix)) continue;
        stats.staticRequests += 1;
        let rel = decodeURIComponent(route.slice(prefix.length));
        if (rel === "" || rel.endsWith("/")) rel += "index.html";
        const resolved = path.resolve(dir, rel);
        if (!resolved.startsWith(path.resolve(dir) + path.sep) && resolved !== path.resolve(dir)) {
          stats.httpErrors += 1;
          res.writeHead(403, { "Content-Type": "text/plain" });
          res.end("forbidden");
          return;
        }
        let stat = null;
        try { stat = fs.statSync(resolved); } catch { /* below */ }
        if (!stat || !stat.isFile()) {
          stats.httpErrors += 1;
          res.writeHead(404, { "Content-Type": "text/plain" });
          res.end("not found");
          return;
        }
        res.writeHead(200, {
          "Content-Type": MIME[path.extname(resolved).toLowerCase()] ?? "application/octet-stream",
          "Content-Length": String(stat.size),
          "Cache-Control": "no-store",
        });
        fs.createReadStream(resolved).pipe(res);
        return;
      }
      stats.httpErrors += 1;
      res.writeHead(404, { "Content-Type": "text/plain" });
      res.end("not found");
    } catch (err) {
      stats.httpErrors += 1;
      try {
        res.writeHead(500, { "Content-Type": "text/plain" });
        res.end("internal error");
      } catch { /* socket gone */ }
    }
  });

  // ---- WebSocket upgrade (the fake DarkForest backend) -------------------
  server.on("upgrade", (req, socket, head) => {
    const url = new URL(req.url, "http://127.0.0.1");
    if (expectedHost !== null && !isLoopbackHost(req.headers.host)) {
      stats.hostViolations += 1;
      socket.destroy();
      return;
    }
    if (req.method !== "GET" || url.pathname !== "/dark-forest/stream") {
      stats.httpErrors += 1;
      socket.destroy();
      return;
    }
    const key = req.headers["sec-websocket-key"];
    if (!key) { socket.destroy(); return; }
    const accept = crypto.createHash("sha1").update(key + WS_GUID).digest("base64");
    socket.write(
      "HTTP/1.1 101 Switching Protocols\r\n" +
      "Upgrade: websocket\r\n" +
      "Connection: Upgrade\r\n" +
      `Sec-WebSocket-Accept: ${accept}\r\n\r\n`,
    );
    socket.on("error", () => {}); // bounded: teardown only
    sockets.add(socket);
    stats.wsConnections += 1;
    const conn = createConnection(socket, fixture, records, stats, sockets, enabled, fault);
    // ws-refusal: the refusal is a REAL schema-compliant WireCodec server
    // frame sent in response to hello (see createConnection) — never a raw
    // invalid WS close frame. A buffered hello is fed like any connection.
    if (head && head.length) conn.feed(head);
  });

  /** POST /legacy/plant — the original frontend's plant endpoint (its
   *  fetch("./plant") resolves under /legacy/). Bounded exactly like the
   *  real route: JSON content type, ≤ 8 KiB body, closed action set. */
  function handleLegacyPlant(req, res) {
    const contentType = (req.headers["content-type"] ?? "").split(";")[0].trim().toLowerCase();
    const finish = (status, body) => {
      res.writeHead(status, { "Content-Type": "application/json", "Cache-Control": "no-store" });
      res.end(JSON.stringify(body));
    };
    if (contentType !== "application/json") { finish(415, { error: "json body required" }); return; }
    const chunks = [];
    let size = 0;
    let done = false;
    const reply = (status, body) => { if (!done) { done = true; finish(status, body); } };
    req.on("data", (chunk) => {
      size += chunk.length;
      if (size > 8192) {
        stats.httpErrors += 1;
        reply(413, { error: "body too large" });
        try { req.destroy(); } catch { /* gone */ }
        return;
      }
      chunks.push(chunk);
    });
    req.on("error", () => { try { res.destroy(); } catch { /* gone */ } });
    req.on("end", () => {
      if (done) return;
      let payload;
      try { payload = JSON.parse(Buffer.concat(chunks).toString("utf8")); } catch { reply(400, { error: "bad json" }); return; }
      if (!payload || typeof payload !== "object" || Array.isArray(payload)) { reply(400, { error: "bad payload" }); return; }
      const action = payload.action;
      if (action === "choices") {
        if (!enabled.plant) { reply(403, { error: "plant is not enabled" }); return; }
        stats.plantChoices += 1;
        reply(200, {
          workspaces: [{ name: "Forest demo", path: fixture.workspace }],
          profiles: M3_PROFILES.map((id) => ({ id, name: id[0].toUpperCase() + id.slice(1) })),
          active_agent_profile_id: M3_PROFILES[0],
          active_workspace_path: fixture.workspace,
        });
        return;
      }
      if (action === "create_workspace" || action === "create_conversation") {
        // REFUSED: the harness never submits externally (panel-only).
        stats.plantRejected += 1;
        reply(403, { error: "plant submissions are refused by the synthetic harness" });
        return;
      }
      reply(400, { error: "unknown plant action" });
    });
  }

  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => {
      server.removeListener("error", reject);
      resolve();
    });
  });
  const address = server.address();
  expectedHost = `127.0.0.1:${address.port}`;
  // Legacy Plant surface: the SAME minimal plant-only capability on the
  // original frontend (state.js: the planner slot shows only when
  // capabilities.plant === true && canvas_origin; management.js reads the
  // choices shape above). Management/explanations stay OFF — never announced
  // as unsupported capabilities. canvas_origin is this fake's own LOOPBACK
  // origin (the conversation link is unreachable anyway: submissions 403).
  const legacySnapshot = toLegacySnapshot(fixture);
  // capabilities.plant mirrors the enabled plant feature; management and
  // explanations stay OFF unconditionally (never announced).
  legacySnapshot.capabilities = { plant: enabled.plant, management: false, explanations: false };
  legacySnapshot.canvas_origin = enabled.plant ? `http://127.0.0.1:${address.port}` : null;
  snapshotJson = JSON.stringify(legacySnapshot);

  return {
    origin: `http://127.0.0.1:${address.port}`,
    port: address.port,
    features: enabled,
    stats,
    async close() {
      for (const t of sseTimers) clearInterval(t);
      sseTimers.clear();
      for (const s of sockets) { try { s.destroy(); } catch { /* gone */ } }
      sockets.clear();
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

// ---------------------------------------------------------------- WebSocket

/** Minimal RFC 6455 text-frame channel over a raw socket (server side). */
class WsChannel {
  constructor(socket) {
    this.socket = socket;
    this.buffer = Buffer.alloc(0);
    this.closed = false;
  }
  feed(chunk) {
    this.buffer = Buffer.concat([this.buffer, chunk]);
    const frames = [];
    for (;;) {
      if (this.buffer.length < 2) break;
      const b0 = this.buffer[0], b1 = this.buffer[1];
      const fin = (b0 & 0x80) !== 0;
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let len = b1 & 0x7f;
      let offset = 2;
      if (len === 126) {
        if (this.buffer.length < offset + 2) break;
        len = this.buffer.readUInt16BE(offset); offset += 2;
      } else if (len === 127) {
        if (this.buffer.length < offset + 8) break;
        const big = this.buffer.readBigUInt64BE(offset);
        if (big > BigInt(MAX_INBOUND)) throw new Error("frame too large");
        len = Number(big); offset += 8;
      }
      if (len > MAX_INBOUND) throw new Error("frame too large");
      const maskLen = masked ? 4 : 0;
      if (this.buffer.length < offset + maskLen + len) break;
      const mask = masked ? this.buffer.subarray(offset, offset + 4) : null;
      offset += maskLen;
      let payload = Buffer.from(this.buffer.subarray(offset, offset + len));
      if (mask) for (let i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
      this.buffer = this.buffer.subarray(offset + len);
      if (fin) frames.push({ opcode, payload });
      // Continuation frames are not produced by any DarkForest client; a
      // fragmented control/data frame is a protocol violation (caller closes).
    }
    return frames;
  }
  sendText(text) {
    if (this.closed) return;
    const payload = Buffer.from(text, "utf8");
    const header = [0x81]; // FIN + text
    if (payload.length < 126) header.push(payload.length);
    else if (payload.length < 65536) {
      header.push(126, (payload.length >> 8) & 0xff, payload.length & 0xff);
    } else {
      header.push(127, 0, 0, 0, 0);
      for (let i = 0; i < 4; i++) header.push(Number((payload.length >> BigInt(8 * (3 - i))) & 0xff));
    }
    try {
      this.socket.write(Buffer.concat([Buffer.from(header), payload]));
    } catch { this.closed = true; }
  }
  sendClose(code = 1000) {
    if (this.closed) return;
    const body = Buffer.alloc(2);
    body.writeUInt16BE(code, 0);
    try { this.socket.write(Buffer.concat([Buffer.from([0x88, 2]), body])); } catch { /* gone */ }
    this.closed = true;
  }
  destroy() {
    this.closed = true;
    try { this.socket.destroy(); } catch { /* gone */ }
  }
}

/** Per-connection protocol state machine (M1 hello/welcome + M2/M3 family). */
/** Server→client WebSocket CLOSE frame — schema-valid RFC 6455: opcode 8,
 *  unmasked, payload = 2-BYTE status code followed by an optional bounded
 *  reason (the first two bytes ARE the code — never raw text). Used ONLY by
 *  the opt-in A16 fault modes (bounded, loopback, synthetic). */
function writeWsCloseFrame(socket, code, reason = "") {
  try {
    const reasonBuf = Buffer.from(reason, "utf8");
    const payload = Buffer.alloc(2 + reasonBuf.length);
    payload.writeUInt16BE(code, 0);
    reasonBuf.copy(payload, 2);
    socket.write(Buffer.concat([Buffer.from([0x88, payload.length]), payload]));
    socket.end();
  } catch { /* teardown only */ }
}

function createConnection(socket, fixture, records, stats, sockets, enabled, fault = null) {
  const ch = new WsChannel(socket);
  let greeted = false;
  let m2 = false;
  let m3 = false;
  let disconnectScheduled = false;
  const timers = new Set(); // bounded per-connection timers; cleared on teardown
  const finish = () => {
    for (const t of timers) clearTimeout(t);
    timers.clear();
    sockets.delete(socket);
    stats.wsClosed += 1;
  };
  socket.on("close", finish);
  socket.on("error", finish);

  const violation = () => {
    stats.protocolViolations += 1;
    ch.sendClose(1002);
    ch.destroy();
  };

  const conn = {
    feed(chunk) {
      let frames;
      try { frames = ch.feed(chunk); } catch { violation(); return; }
      for (const { opcode, payload } of frames) {
        if (opcode === 0x8) { ch.sendClose(1000); ch.destroy(); return; }
        if (opcode === 0x9) { // ping -> pong
          try { socket.write(Buffer.concat([Buffer.from([0x8a, payload.length]), payload])); } catch { /* gone */ }
          continue;
        }
        if (opcode !== 0x1) { violation(); return; } // binary/continuation refused
        let frame;
        try { frame = JSON.parse(payload.toString("utf8")); } catch { violation(); return; }
        try {
          if (!handle(frame)) { violation(); return; }
        } catch { violation(); return; }
      }
    },
  };

  function send(obj) { ch.sendText(JSON.stringify(obj)); }

  function handle(frame) {
    if (!frame || typeof frame !== "object" || Array.isArray(frame)) return false;
    if (frame.v !== PROTOCOL_VERSION || typeof frame.type !== "string") return false;
    if (!greeted) {
      // hello must be the FIRST frame (browser/contract.md §3).
      if (frame.type !== "hello") return false;
      if (typeof frame.clientId !== "string" || frame.clientId.length === 0 || frame.clientId.length > 128) return false;
      greeted = true;
      stats.hello += 1;
      m2 = frame.clientId.startsWith("m2:");
      // M3 negotiation (browser/m3-contract.md §1): ONLY a clientId with the
      // `m2:m3:` prefix may ever receive m3.* frames.
      m3 = frame.clientId.startsWith("m2:m3:");
      if (fault === "ws-refusal") {
        // A16 ws-refusal: a REAL schema-compliant WireCodec server refusal
        // in response to hello — {v, type:"refuse", reason} (WireCodec
        // encode "refuse"; RefusalCode wire keys, browser/contract.md §5).
        // badRequest is NON-fatal (ProtocolClient.isFatalRefusal), so the
        // client latches Refused("badRequest") and may retry; the fault
        // persists on every connection, so the UI never goes healthy.
        // hello itself was VALID: refusal, NOT a protocol violation.
        send({ v: PROTOCOL_VERSION, type: "refuse", reason: "badRequest" });
        ch.sendClose(1000);
        ch.destroy();
        return true;
      }
      send({
        v: 1, type: "welcome", actor: "ana", workspaces: [fixture.workspace],
        layoutVersion: LAYOUT_NAME,
        // Grant vocabulary is the product's canonical wire list
        // (server ForestReads.GrantVocabulary.Ordered = Read, Claim, Plant);
        // NO extra/invented grants are announced.
        grants: ["Read", "Claim", "Plant"],
      });
      stats.welcome += 1;
      if (m2) {
        send({
          v: 1, type: "m2.supported",
          stages: ["aggregate", "compact", "full"],
          maxRows: 499, historyLimit: 200, budgetBytes: 32 * 1024 * 1024,
        });
        stats.m2Supported += 1;
      }
      // m3.choices — EXACTLY ONE per negotiated connection, immediately
      // after m2.supported (m3-contract §1): the fake's synthetic
      // CreationStore stand-in authorizes `ana` in the fixture workspace;
      // bounded (≤16 pairs), sorted (workspace, profile) ASCENDING.
      // Only announced when the plant feature is enabled (never a
      // phantom authorization).
      if (m3 && enabled.plant) {
        const choices = M3_PROFILES.slice(0, MAX_M3_CHOICES)
          .map((profile) => ({ workspace: fixture.workspace, profile }))
          .sort((a, b) => (a.workspace < b.workspace ? -1 : a.workspace > b.workspace ? 1 : a.profile < b.profile ? -1 : a.profile > b.profile ? 1 : 0));
        send({ v: 1, type: "m3.choices", choices });
        stats.m3Choices += 1;
      }
      // Management/explanation capabilities stay deliberately OFF on every
      // surface (no M4 jobs, no unsupported operation announcements).
      return true;
    }
    if (!m2) return handleM1(frame);
    // Route by TOP-LEVEL type prefix (m3-contract §1): an m3.* frame on a
    // non-negotiated connection is refused like any unknown type.
    if (m3 && frame.type.startsWith("m3.")) return handleM3(frame);
    return handleM2(frame);
  }

  /** M3 family: the synthetic harness NEVER submits externally — every
   *  plant/status submission gets the closed no-disclosure refusal
   *  (m3-contract §3: exactly commandId + code, no workspace/profile/
   *  reason/uuid leakage). Malformed frames are protocol violations. */
  function handleM3(frame) {
    if (frame.type === "m3.plant") {
      if (!checkKeys(frame, ["commandId", "profile", "type", "v", "workspace"],
        ["commandId", "profile", "type", "v", "workspace"])) return false;
      if (typeof frame.commandId !== "string" || frame.commandId.length < 1 ||
        frame.commandId.length > MAX_COMMAND_ID || CONTROL_RE.test(frame.commandId)) return false;
      if (typeof frame.workspace !== "string" || !WORKSPACE_ID_RE.test(frame.workspace)) return false;
      if (typeof frame.profile !== "string" || frame.profile.length < 1 ||
        frame.profile.length > MAX_PROFILE || CONTROL_RE.test(frame.profile)) return false;
      stats.m3Plant += 1;
      send({ v: 1, type: "m3.rejected", commandId: frame.commandId, code: "unavailable" });
      stats.m3Rejected += 1;
      return true;
    }
    if (frame.type === "m3.status") {
      if (!checkKeys(frame, ["commandId", "type", "v"], ["commandId", "type", "v"])) return false;
      if (typeof frame.commandId !== "string" || frame.commandId.length < 1 ||
        frame.commandId.length > MAX_COMMAND_ID || CONTROL_RE.test(frame.commandId)) return false;
      send({ v: 1, type: "m3.rejected", commandId: frame.commandId, code: "unavailable" });
      stats.m3Rejected += 1;
      return true;
    }
    return false; // unknown m3 type: the real prefix router refuses too
  }

  function handleM1(frame) {
    switch (frame.type) {
      case "watch": {
        if (typeof frame.layout === "string" && !REGISTERED_LAYOUTS.includes(frame.layout)) return false;
        const nodes = records.map((r) => toM1Record(r));
        const parts = chunked(nodes);
        const sub = typeof frame.subId === "string" ? frame.subId : "m6";
        const gen = typeof frame.generation === "string" ? frame.generation : "1";
        parts.forEach((partNodes, i) => {
          send({
            v: 1, type: i === 0 ? "opened" : "chunk", subId: sub, generation: gen,
            seq: i, total: parts.length, watermark: "0", nodes: partNodes,
          });
        });
        send({ v: 1, type: "ready", subId: sub, generation: gen, watermark: "0" });
        return true;
      }
      case "unwatch":
        stats.unwatch += 1;
        return true;
      case "applied":
        stats.applied += 1;
        return true;
      default:
        return false; // unknown M1 type after hello: the real codec refuses too
    }
  }

  function handleM2(frame) {
    switch (frame.type) {
      case "m2.watch": {
        // Frozen key set (M2Codec.decodeClient exactRequired): view is the
        // only optional key (M4-F2 additive).
        if (!checkKeys(frame,
          ["after", "anchor", "before", "depth", "folds", "generation", "layout", "stage", "subId", "type", "v"],
          ["after", "anchor", "before", "depth", "folds", "generation", "layout", "stage", "subId", "type", "v", "view"])) return false;
        if (typeof frame.subId !== "string" || frame.subId.length < 1 || frame.subId.length > 64) return false;
        if (typeof frame.generation !== "string" || frame.generation.length < 1) return false;
        if (!REGISTERED_LAYOUTS.includes(frame.layout)) return false; // registered layouts only
        if (!["aggregate", "compact", "full"].includes(frame.stage)) return false;
        if (!Number.isInteger(frame.before) || frame.before < 0) return false;
        if (!Number.isInteger(frame.after) || frame.after < 0) return false;
        if (frame.before + frame.after > MAX_WINDOW_ROWS) return false;
        if (!Number.isInteger(frame.depth) || frame.depth < 1 || frame.depth > MAX_DEPTH) return false;
        if (frame.anchor !== null && (typeof frame.anchor !== "string" || !NODE_ID_RE.test(frame.anchor))) return false;
        let view;
        try {
          view = frame.view === undefined || frame.view === null ? null : parseView(frame.view);
        } catch { return false; } // malformed view: the real codec refuses too
        if (!enabled.search) view = null; // feature-gated: an absent feature
        // simply does not announce server-side filtering (the client keeps
        // its local filter) — an ENABLED request is never a silent noop.
        const rawFolds = frame.folds ?? [];
        if (!Array.isArray(rawFolds) || rawFolds.length > MAX_FOLDS) return false;
        if (!rawFolds.every((id) => typeof id === "string" && NODE_ID_RE.test(id))) return false;
        const folds = enabled.folds ? rawFolds : [];
        stats.m2Watch += 1;
        const sub = frame.subId, gen = frame.generation, stage = frame.stage;
        // Per-view projection: folds collapse subtrees, the optional view
        // filter admits hits + ancestor context rows, slots RECOMPUTED over
        // the DFS order of the projected page (never stale/noop).
        const projected = projectWindow(fixture, records, {
          stage, folds, view, nowSeconds: fixture.frozenNowSeconds,
        });
        const parts = chunked(projected);
        // Geometry band first (the real rows); compact/full overlay the
        // labels band on the SAME ids/slots in the SAME generation
        // (m2-contract §onPart). Aggregate rows carry NO GL label, so the
        // aggregate stage serves the geometry band ONLY.
        const bands = stage === "aggregate" ? ["geometry"] : ["geometry", "labels"];
        let seq = 0;
        const total = parts.length * bands.length;
        for (const band of bands) {
          parts.forEach((partNodes, i) => {
            send({
              v: 1, type: seq === 0 ? "m2.opened" : "m2.chunk",
              subId: sub, generation: gen, seq: seq++, total,
              stage, band, watermark: "0", nodes: partNodes,
            });
          });
        }
        const anchor = typeof frame.anchor === "string" ? frame.anchor : null;
        const anchorHit = anchor === null || projected.some((r) => r.id === anchor);
        send({
          v: 1, type: "m2.ready", subId: sub, generation: gen, stage, watermark: "0",
          anchorHit, anchorNeighbor: null, hasMoreBefore: false, hasMoreAfter: false,
        });
        return true;
      }
      case "m2.unwatch":
        stats.unwatch += 1;
        return true;
      case "m2.applied":
        stats.applied += 1;
        return true;
      case "m2.resolve": {
        if (typeof frame.commandId !== "string" || typeof frame.nodeId !== "string") return false;
        stats.m2Resolve += 1;
        const rec = records.find((r) => r.id === frame.nodeId);
        if (!rec) {
          send({
            v: 1, type: "m2.resolve", commandId: frame.commandId, status: "unavailable",
            nodeId: frame.nodeId, conversationId: null, observed: null,
          });
          return true;
        }
        const conv = rec.conversation ?? nearestConversation(rec);
        send({
          v: 1, type: "m2.resolve", commandId: frame.commandId, status: "resolved",
          nodeId: rec.id, conversationId: conv,
          observed: rec.claim ? { owner: rec.claim.owner, claimRev: rec.claim.claimRev } : null,
        });
        return true;
      }
      case "m2.history": {
        // Frozen key set (M2Codec.decodeClient): `rich` optional (M4-F2).
        if (!checkKeys(frame,
          ["cursor", "generation", "limit", "nodeId", "subId", "type", "v"],
          ["cursor", "generation", "limit", "nodeId", "rich", "subId", "type", "v"])) return false;
        if (typeof frame.subId !== "string" || frame.subId.length < 1 || frame.subId.length > 64) return false;
        if (typeof frame.generation !== "string" || frame.generation.length < 1) return false;
        if (typeof frame.nodeId !== "string" || !NODE_ID_RE.test(frame.nodeId)) return false;
        if (frame.cursor !== null && (typeof frame.cursor !== "string" ||
          frame.cursor.length < 1 || frame.cursor.length > MAX_CURSOR)) return false;
        if (!Number.isInteger(frame.limit) || frame.limit < 1 || frame.limit > MAX_HISTORY_LIMIT) return false;
        if (frame.rich !== undefined && frame.rich !== null && typeof frame.rich !== "boolean") return false;
        stats.m2History += 1;
        // Rows are newest-first already (fixture contract); the page honors
        // the client `limit` and advances by a bounded decimal OFFSET cursor
        // (hasMore/cursor per m2-contract: cursor = next cursor or null).
        const all = fixture.nodes.some((n) => n.id === frame.nodeId)
          ? m2HistoryRows(fixture, frame.nodeId) : [];
        let start = 0;
        if (frame.cursor !== null && frame.cursor !== undefined) {
          if (!/^\d+$/.test(frame.cursor)) return false;
          start = Number(frame.cursor);
        }
        const page = all.slice(start, start + frame.limit);
        const hasMore = start + frame.limit < all.length;
        // A16 negative mode history-string: REINTRODUCE the original malformed
        // HistoryRow.data (double-serialized JSON STRING) on the fake ONLY —
        // wire M2Codec.decodeHistoryRow requires a JSON object (NotObject), so
        // the rewrite side must fail closed with Connection refused: badRequest.
        // Isolated: only this opt-in mode emits the malformed row.
        const rows = fault === "history-string"
          ? page.map((r) => ({ ...r, data: typeof r.data === "string" ? r.data : JSON.stringify(r.data) }))
          : page;
        send({
          v: 1, type: "m2.historyPage", subId: frame.subId, generation: frame.generation,
          nodeId: frame.nodeId,
          cursor: hasMore ? String(start + frame.limit) : null,
          rows, hasMore,
        });
        if (fault === "ws-disconnect-after-ready" && !disconnectScheduled) {
          // Healthy content rendered FIRST, then the transport dies: the
          // latch must keep this a failure even though rows remain on
          // screen (the stale UI IS the diagnostic). Schema-valid close:
          // opcode 8, 2-byte status 1001 (going away) + bounded reason.
          // BOUNDED timer: registered per-connection and cleared on socket
          // teardown, so no pending write outlives the connection.
          disconnectScheduled = true;
          const t = setTimeout(() => writeWsCloseFrame(socket, 1001, "synthetic-disconnect"), 300);
          timers.add(t);
        }
        return true;
      }
      default:
        return false;
    }
  }

  function nearestConversation(rec) {
    let cur = rec;
    const byId = new Map(records.map((r) => [r.id, r]));
    const seen = new Set();
    while (cur && !cur.conversation && cur.parent && !seen.has(cur.id)) {
      seen.add(cur.id);
      cur = byId.get(cur.parent);
    }
    return cur?.conversation ?? rec.id;
  }

  socket.on("data", (chunk) => conn.feed(chunk));
  return conn;
}

function chunked(list) {
  const parts = [];
  for (let i = 0; i < list.length; i += MAX_NODES_PER_PART) {
    parts.push(list.slice(i, i + MAX_NODES_PER_PART));
  }
  return parts.length ? parts : [[]];
}

/** Validate ONE m2.watch `view` against the frozen M4ViewCodec shape
 *  (exact key set, bounded values — M4ViewCodec.decodeView discipline).
 *  Throws on any deviation (caller counts a protocol violation); returns
 *  the plain filter state. Never looser than the real decoder. */
function parseView(value) {
  if (typeof value !== "object" || value === null || Array.isArray(value)) throw new Error("view");
  // The nested view shape (M4ViewCodec.decodeView exact set — v/type are
  // FRAME-level keys, never inside `view`).
  const expected = ["excludedActions", "excludedOutcomes", "excludedWorkspaces",
    "failedOnly", "search", "time", "unclaimedOnly"];
  const keys = Object.keys(value).sort();
  if (keys.length !== expected.length || keys.some((k, i) => k !== expected[i])) throw new Error("view keys");
  if (typeof value.search !== "string" || value.search.length > MAX_SEARCH_CHARS || CONTROL_RE.test(value.search)) throw new Error("search");
  for (const key of ["excludedWorkspaces", "excludedOutcomes", "excludedActions"]) {
    const set = value[key];
    if (!Array.isArray(set) || set.length > 64) throw new Error(key);
    if (!set.every((s) => typeof s === "string" && s.length > 0 && s.length <= 64 && !CONTROL_RE.test(s))) throw new Error(key);
  }
  if (typeof value.failedOnly !== "boolean" || typeof value.unclaimedOnly !== "boolean") throw new Error("view bools");
  const time = value.time;
  if (typeof time !== "object" || time === null || Array.isArray(time)) throw new Error("time");
  if (time.kind === "all") {
    if (Object.keys(time).length !== 1) throw new Error("time");
  } else if (time.kind === "last") {
    if (Object.keys(time).sort().join(",") !== "kind,seconds") throw new Error("time");
    if (!Number.isInteger(time.seconds) || time.seconds < 1 || time.seconds > MAX_DURATION_SECONDS) throw new Error("time");
  } else if (time.kind === "custom") {
    if (Object.keys(time).sort().join(",") !== "from,kind,to") throw new Error("time");
    for (const k of ["from", "to"]) {
      if (typeof time[k] !== "number" || !Number.isFinite(time[k]) || time[k] < 0 || time[k] > MAX_SAFE_MAGNITUDE) throw new Error("time");
    }
    if (time.from > time.to) throw new Error("time");
  } else {
    throw new Error("time kind");
  }
  return {
    search: value.search,
    excludedWorkspaces: value.excludedWorkspaces,
    excludedOutcomes: value.excludedOutcomes,
    excludedActions: value.excludedActions,
    failedOnly: value.failedOnly,
    unclaimedOnly: value.unclaimedOnly,
    time,
  };
}

/** Does ONE row's closed public haystack + predicates pass the view?
 *  Mirrors core ViewFilter.matches over the synthetic fixture facts: the
 *  haystack is CLOSED over stable public labels only (id, owning
 *  conversation, workspace, type label, status label) — assignment/summary
 *  are UNREPRESENTABLE; time runs over the ROOT birth; unclaimed resolves
 *  through the root claim. */
function viewMatches(f, view, nowSeconds) {
  if (view) {
    const needle = view.search.trim().toLowerCase();
    if (needle.length > 0) {
      const haystack = [f.id, f.conversation, f.workspace, f.typeLabel, f.statusLabel];
      if (!haystack.some((h) => h.toLowerCase().includes(needle))) return false;
    }
    if (view.excludedWorkspaces.some((ws) => f.workspace.includes(ws))) return false;
    if (view.excludedOutcomes.includes(f.outcome)) return false;
    if (view.excludedActions.includes(f.activity)) return false;
    if (view.failedOnly && f.outcome !== "failed") return false;
    if (view.unclaimedOnly && !f.rootUnclaimed) return false;
    if (view.time.kind === "last") {
      if (!(f.rootBirth >= nowSeconds - view.time.seconds && f.rootBirth <= nowSeconds)) return false;
    } else if (view.time.kind === "custom") {
      if (!(f.rootBirth >= view.time.from && f.rootBirth <= view.time.to)) return false;
    }
  }
  return true;
}

/** Project the canonical records for ONE m2.watch (pure — the shared
 *  `records` array is never mutated; per-watch copies carry the new slots):
 *   1. folds: a folded node STAYS VISIBLE (folded: true — the client keeps
 *      its unfold control, m2-contract §6) and its ENTIRE subtree is hidden;
 *   2. view: a node is a row iff it is structurally eligible AND (it matches
 *      the view OR some node in its subtree matches) — hits plus their
 *      ancestor context rows as REAL rows (core ViewFilter CONTEXT
 *      ANCESTORS); an absent/default view admits every eligible node;
 *   3. aggregate stage: ROOTS ONLY as aggregate rows (aggregateRuns =
 *      descendant count, aggregateActivity = active-descendant count, NO
 *      badge — m2-contract §5); compact/full keep individual nodes;
 *   4. DFS order (severity/born/id — the rewrite treeOrder) with slots
 *      RECOMPUTED 0..n-1 over the projected page.
 *  Unknown fold ids are ignored (the client sends its current fold set). */
function projectWindow(fixture, records, { stage, folds, view, nowSeconds }) {
  const byId = new Map(records.map((r) => [r.id, r]));
  const childrenOf = new Map();
  const roots = [];
  for (const r of records) {
    if (!r.parent) roots.push(r);
    else {
      if (!childrenOf.has(r.parent)) childrenOf.set(r.parent, []);
      childrenOf.get(r.parent).push(r);
    }
  }
  const rootOf = (rec) => {
    let cur = rec;
    const seen = new Set();
    while (cur.parent && !seen.has(cur.id)) {
      seen.add(cur.id);
      cur = byId.get(cur.parent);
      if (!cur) break;
    }
    return cur;
  };
  // Closed public facts per row (ViewFilter.haystack + predicate inputs).
  const facts = new Map();
  for (const r of records) {
    const root = rootOf(r);
    facts.set(r.id, {
      id: r.id,
      conversation: r.conversation ?? "",
      workspace: root.info?.workspace ?? "",
      typeLabel: r.topLevelCanvas === true ? "canvas" : "run",
      statusLabel: (r.state ?? "").toLowerCase(),
      outcome: (r.badge === "confirmed error" ? "failed" : r.state ?? "").toLowerCase(),
      activity: r.info?.activity ?? "unknown",
      // WIRE born is epoch MILLISECONDS (fixture toWireMillis); the view time
      // filter mirrors core ViewFilter, which runs in SECONDS
      // (`ViewFilter.rootBirthSeconds`) — convert EXACTLY ONCE, here.
      rootBirth: root.born / 1000,
      rootUnclaimed: root.claim ? root.claim.owner === null : true,
    });
  }
  // 1. hidden = strict descendants of every EXISTING folded id.
  const foldedSet = new Set(folds);
  const hidden = new Set();
  const markHidden = (id) => {
    for (const child of childrenOf.get(id) ?? []) {
      if (!hidden.has(child.id)) {
        hidden.add(child.id);
        markHidden(child.id);
      }
    }
  };
  for (const id of foldedSet) if (byId.has(id)) markHidden(id);
  // 2. hits over eligible (non-hidden) nodes; rows = hits ∪ ancestors(hits).
  const hits = new Set();
  for (const r of records) {
    if (hidden.has(r.id)) continue;
    if (viewMatches(facts.get(r.id), view, nowSeconds)) hits.add(r.id);
  }
  const rowIds = new Set(hits);
  for (const id of hits) {
    // Ancestor context rows: walk UP from each hit, adding parents until
    // one is already a row (an already-present ancestor's own chain was
    // completed when it was added — induction over insertion order).
    let cur = byId.get(id);
    while (cur && cur.parent && !rowIds.has(cur.parent)) {
      rowIds.add(cur.parent);
      cur = byId.get(cur.parent);
    }
  }
  // 3. aggregate stage: roots only.
  if (stage === "aggregate") {
    for (const id of rowIds) if (byId.get(id)?.parent) rowIds.delete(id);
  }
  // 4. DFS order + recomputed slots on per-watch copies.
  const order = (a, b) => (b.born - a.born) || a.id.localeCompare(b.id);
  roots.sort(order);
  for (const list of childrenOf.values()) list.sort(order);
  const ordered = [];
  (function walk(list) {
    for (const r of list) {
      if (rowIds.has(r.id)) ordered.push(r);
      walk(childrenOf.get(r.id) ?? []);
    }
  })(roots);
  const descendantCounts = new Map();
  const activeCounts = new Map();
  const countSubtree = (id) => {
    let total = 0, active = 0;
    const stack = [...(childrenOf.get(id) ?? [])];
    while (stack.length) {
      const n = stack.pop();
      total += 1;
      if (n.info?.activity) active += 1;
      stack.push(...(childrenOf.get(n.id) ?? []));
    }
    descendantCounts.set(id, total);
    activeCounts.set(id, active);
    return total;
  };
  for (const r of records) countSubtree(r.id);
  return ordered.map((r, slot) => {
    const out = { ...r, slot, folded: foldedSet.has(r.id) };
    if (stage === "aggregate") {
      delete out.badge; // aggregate rows carry no badge (m2-contract §5)
      out.aggregateRuns = descendantCounts.get(r.id) ?? 0;
      out.aggregateActivity = activeCounts.get(r.id) ?? 0;
    }
    return out;
  });
}

/** M2 record -> M1 NodeRecord subset (for raw M1 clients; badge "" default). */
function toM1Record(rec) {
  const out = { id: rec.id, born: rec.born, state: rec.state };
  if (rec.parent) out.parent = rec.parent;
  if (rec.conversation) out.conversation = rec.conversation;
  if (rec.assignment) out.assignment = rec.assignment;
  if (rec.badge) out.badge = rec.badge;
  out.topLevelCanvas = rec.topLevelCanvas === true;
  if (rec.claim) out.claim = { owner: rec.claim.owner, claimRev: rec.claim.claimRev };
  return out;
}
