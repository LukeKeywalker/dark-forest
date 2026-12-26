// M6 REAL-1 — ISOLATED ORIGINAL Python dashboard synthetic reference adapter
// (Node side, `real-reference.mjs`). Paired file: `e2e/m6/real-reference.py`
// — the ONLY two files this worker (R) owns under [M6-REOPEN-REAL-20261225].
//
// WHAT THIS IS
//   A SIMPLE loopback static+SSE server for the ORIGINAL dashboard frontend
//   (`darkforest/web/static`, served READ-ONLY) whose data comes EXCLUSIVELY
//   from the REAL Python reducer/ingestion/snapshot/history paths run by
//   `real-reference.py` over P's synthetic REAL-producer events
//   (`buildRealFixture().events` — the EXACT `POST /ingest` payloads). There
//   is NO replay rewrite, NO second fixture definition and NO fake data path:
//   Node only SERVES the Python artifact verbatim, so timing, topology and
//   refs stay equivalent to the REAL Scala data ingested from the same
//   producer records.
//
// EXPORTED CONTRACT (coordinator assignment, [M6-REOPEN-REAL-20261225])
//   startRealReference({ fixture, outDir }) -> Promise<{ origin, close, ... }>
//     fixture : P's buildRealFixture() result. REQUIRED fields consumed here:
//                 events            — the REAL producer HTTP JSON array
//                                     ({id,node,t,kind,data}; deep validation
//                                     belongs to the REAL ingestion.validate,
//                                     which runs inside real-reference.py);
//                 frozenNowSeconds  — the ONE known frozen wall clock (same
//                                     value capture.mjs freezeClock uses).
//               Other fields (selectedId, conversationId, expected, seed,
//               nowSeconds, ...) are passed through untouched; selection is
//               client-side in the ORIGINAL frontend and is not needed here.
//     outDir  : an EXISTING, FRESH, EMPTY, PRIVATE (mode exactly 0700) REAL
//               directory STRICTLY BENEATH the actual <repo>/target/
//               verification (nested children such as A's real-pairs/
//               reference are allowed). Symlink paths are REFUSED:
//               realpath(outDir) must EQUAL the resolved path (no symlink
//               component anywhere), a missing path fails (nothing is ever
//               created here) and parents are NEVER created recursively. The
//               disposable SQLite, the Python artifact and all child state
//               live under it — NEVER under the real dashboard state, /tmp or
//               any shared location.
//   Returns   { origin, close, legacyUrl, eventsUrl, snapshot, stats }.
//     origin    — `http://127.0.0.1:<ephemeral-port>` (loopback bind only).
//     legacyUrl — `origin + '/legacy/'`           REQUIRED page URL.
//     eventsUrl — `origin + '/legacy/events'`     REQUIRED SSE URL (the
//                 connection-gate transport backstop matches "/legacy/events").
//     close()   — tears down SSE timers, destroys live sockets (so the
//                 real-neg-reference-down negative latches the failure) and
//                 closes the listener; the Python child has already exited.
//
// ROUTES (all under /legacy/ — the ORIGINAL frontend resolves every URL
//   relatively, so the unmodified static sources work under the prefix;
//   `fetch("./events")` from a page at /legacy/ hits /legacy/events):
//     GET  /legacy            -> 301 /legacy/
//     GET  /legacy/           -> index.html (ORIGINAL static source)
//     GET  /legacy/<asset>    -> the server.py ASSETS whitelist ONLY
//                                 (mirrored below — never arbitrary paths)
//     GET  /legacy/events     -> SSE: ONE original snapshot data frame, then
//                                 ": keepalive" every 2s (the original
//                                 server.py cadence; the data is frozen so
//                                 the signature never changes)
//     GET  /legacy/snapshot   -> the original snapshot JSON (Python output)
//     GET  /legacy/history    -> original history rows for ?node=<id>
//                                 ([] for unknown nodes, mirroring
//                                 history.history's empty result)
//     POST /legacy/*          -> 404 (capabilities are all OFF in the
//                                 reference snapshot — the ORIGINAL frontend
//                                 never calls manage/plant/explanation, and
//                                 the original server answers 404 for them
//                                 while disabled; NO stubs fabricate data)
//   Everything else: 404. Loopback Host header required (fake-server
//   convention); violations are refused and counted.
//
// REAL-3 MATCHED PLANNER (purely synthetic capabilities config)
//   The rewrite side of the REAL pairs shows the authorized Plant tile for
//   the synthetic test user; the ORIGINAL side must show the SAME tile. That
//   is achieved with REAL original settings ONLY — the produced snapshot is
//   never modified, and the ORIGINAL frontend code decides everything from
//   `snapshot.capabilities` + `snapshot.canvas_origin` (state.js):
//     * the loopback listener is bound FIRST so `CANVAS_ORIGIN` is the
//       adapter's OWN exact origin `http://127.0.0.1:<port>` (never an
//       external address, never a path);
//     * `DARKFOREST_ENABLE_PLANT=1` and
//       `DARKFOREST_MANAGE_SOCKET` = a strictly NEW, never-created,
//       NON-EXISTENT sentinel path under outDir/reference-state (re-checked
//       with lexists in Python); NO socket is ever opened — the original
//       code connects to MANAGE_SOCKET ONLY inside the server's POST
//       handlers / explanation worker (server.py, __main__.py, never run
//       here) and management.dispatch (POST /manage only). snapshot(),
//       history(), ingest() and setup() are pure SQLite + settings —
//       verified statically, no connection on any snapshot/read path.
//     * explanations stay OFF (DARKFOREST_ENABLE_EXPLANATIONS=0). The
//       ORIGINAL settings semantics make `management` INEVITABLY true
//       alongside plant (management = bool(MANAGE_SOCKET)) — recorded in
//       the emitted config facts, not hidden.
//     * POST endpoints remain ALWAYS refused (404): the planner tile is
//       visible, but its `choices` fetch (only on an explicit planner
//       click) and every other POST are refused — NO events are ever
//       submitted, nothing is ever sent.
//   Evidence-safe settings facts (plant/management/explanations, loopback
//   canvas origin, sentinel path, socket-never-opened) are emitted on the
//   Python `config` phase, stored in the artifact `config` and returned on
//   the handle as `capabilities`.
//
// ISOLATION / BOUNDS (fail-closed)
//   * Python child env is built FROM SCRATCH (ingest.mjs convention): no
//     DARKFOREST_* inheritance, no proxies, HOME/TMPDIR pinned to outDir,
//     PYTHONPATH pinned to the repo; the child hard-times-out (SIGTERM then
//     SIGKILL) and its stderr tail is bounded (synthetic-only content).
//   * The child re-verifies inside Python that settings.DB/KEY_FILE live in
//     outDir and all capabilities are off (real-reference.py isolation phase).
//   * Bounded: <= 5000 events, 120s Python hard bound, one keep-alive timer
//     per SSE connection, all sockets/timers torn down by close().
//   * No access to the existing dashboard, its state/config, logs or
//     credentials; no network beyond the loopback listener; no /tmp.
import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
export const REPO_ROOT = path.resolve(HERE, "../..");
export const LEGACY_STATIC_DIR = path.join(REPO_ROOT, "darkforest/web/static");
const PYTHON_SCRIPT = path.join(HERE, "real-reference.py");

// Mirrors darkforest/web/server.py ASSETS EXACTLY — the whitelist, not a
// directory listing, is the served surface (fail-closed, no traversal).
const ASSETS = {
  "index.html": "text/html; charset=utf-8",
  "app.js": "text/javascript",
  "js/state.js": "text/javascript",
  "js/preferences.js": "text/javascript",
  "js/history-events.js": "text/javascript",
  "js/inspector.js": "text/javascript",
  "js/forest.js": "text/javascript",
  "js/filters.js": "text/javascript",
  "js/history.js": "text/javascript",
  "js/explanations.js": "text/javascript",
  "js/management.js": "text/javascript",
  "style.css": "text/css",
  "manifest.webmanifest": "application/manifest+json",
  "forest-192.png": "image/png",
  "forest-512.png": "image/png",
};
for (const theme of ["forest", "gruv-light", "gruv-dark", "paper", "ink", "crt"]) {
  ASSETS[`logos/darkforest/${theme}.png`] = "image/png";
}

// Producer-record shape bounds (the DEEP contract stays with the REAL
// darkforest.web.ingestion.validate inside the Python child — never looser
// checks here, only bounded early refusals).
const NODE_ID_RE = /^(canvas|session|agent):[a-zA-Z0-9._:-]{1,180}$/;
const PRODUCER_KINDS = new Set([
  "step", "create", "turn", "outcome", "activity", "coordination",
  "wait timing", "heartbeat", "usage", "tool error", "tool diagnostic",
  "link", "metadata", "diagnostic",
]);
const MAX_EVENTS = 5000;
const PYTHON_TIMEOUT_MS = 120_000;
const SSE_KEEPALIVE_MS = 2000; // the original server.py events cadence

function validateFixture(fixture) {
  if (!fixture || typeof fixture !== "object") {
    throw new Error("real-reference: fixture must be the P buildRealFixture() object");
  }
  const { events, frozenNowSeconds } = fixture;
  if (!Array.isArray(events) || events.length < 1 || events.length > MAX_EVENTS) {
    throw new Error(`real-reference: fixture.events must be an array of 1..${MAX_EVENTS} producer records`);
  }
  for (const [i, e] of events.entries()) {
    if (!e || typeof e !== "object"
        || typeof e.id !== "string" || e.id.length < 1 || e.id.length > 256
        || typeof e.node !== "string" || !NODE_ID_RE.test(e.node)
        || typeof e.t !== "number" || !Number.isFinite(e.t) || e.t <= 0
        || typeof e.kind !== "string" || !PRODUCER_KINDS.has(e.kind)
        || !e.data || typeof e.data !== "object" || Array.isArray(e.data)) {
      throw new Error(`real-reference: fixture.events[${i}] is not a valid producer HTTP JSON record`);
    }
  }
  if (typeof frozenNowSeconds !== "number" || !Number.isFinite(frozenNowSeconds) || frozenNowSeconds <= 0) {
    throw new Error("real-reference: fixture.frozenNowSeconds must be a finite positive epoch-seconds value");
  }
  return { events, frozenNowSeconds };
}

function validateOutDir(outDir) {
  if (typeof outDir !== "string" || !outDir.trim()) {
    throw new Error("real-reference: outDir is required (an EXISTING fresh empty private directory)");
  }
  const resolved = path.resolve(outDir);
  // The ACTUAL repository verification scope: strictly beneath the real
  // (symlink-free) <repo>/target/verification — nested descendants allowed.
  const realRepoRoot = fs.realpathSync(REPO_ROOT); // fails closed if the repo root itself is gone
  const verificationRoot = path.join(realRepoRoot, "target", "verification");
  if (resolved === verificationRoot || !resolved.startsWith(verificationRoot + path.sep)) {
    throw new Error(`real-reference: outDir must sit strictly beneath ${verificationRoot} (nested children allowed)`);
  }
  // A MISSING path fails — this validator never creates anything, and no
  // recursive parent creation happens anywhere for outDir.
  let lstat;
  try { lstat = fs.lstatSync(resolved); } catch {
    throw new Error(`real-reference: outDir does not exist and is never created here: ${resolved}`);
  }
  if (lstat.isSymbolicLink()) {
    throw new Error(`real-reference: outDir must be a real directory, not a symlink: ${resolved}`);
  }
  if (!lstat.isDirectory()) {
    throw new Error(`real-reference: outDir exists and is not a directory: ${resolved}`);
  }
  // No symlink component ANYWHERE in the path: realpath must equal resolved.
  const real = fs.realpathSync(resolved);
  if (real !== resolved) {
    throw new Error(`real-reference: outDir path contains a symlink component (realpath ${real} != resolved ${resolved})`);
  }
  // Private: mode exactly 0700 (owner rwx only).
  if ((lstat.mode & 0o777) !== 0o700) {
    throw new Error(`real-reference: outDir must be private mode 0700, got ${((lstat.mode & 0o777) | 0).toString(8)}: ${resolved}`);
  }
  // Fresh: an existing EMPTY directory only (the Python side re-verifies).
  if (fs.readdirSync(resolved).length > 0) {
    throw new Error(`real-reference: outDir must be FRESH and empty (non-empty directory refused): ${resolved}`);
  }
  return resolved;
}

/** Run the REAL Python reference path over the fixture; resolve with the
 *  bounded artifact. Fail-closed: non-zero exit, timeout or a malformed /
 *  unfrozen artifact all reject (bounded stderr tail attached).
 *  canvasOrigin: the adapter's OWN exact loopback origin (REAL-3 matched
 *  planner) — validated here to be exactly http://127.0.0.1:<port>, never
 *  an external address and never a path. */
function runPythonReference({ resolvedOutDir, events, frozenNowSeconds, canvasOrigin }) {
  return new Promise((resolve, reject) => {
    if (typeof canvasOrigin !== "string" || !/^http:\/\/127\.0\.0\.1:\d+$/.test(canvasOrigin)) {
      reject(new Error("real-reference: canvasOrigin must be the exact loopback HTTP origin of the bound adapter"));
      return;
    }
    if (!fs.existsSync(PYTHON_SCRIPT)) {
      reject(new Error(`real-reference: python adapter script missing: ${PYTHON_SCRIPT}`));
      return;
    }
    // Direct-child ONLY: outDir already exists and is validated; NEVER a
    // recursive parent creation. Mode pinned to 0700 regardless of umask.
    const workDir = path.join(resolvedOutDir, "reference-state");
    fs.mkdirSync(workDir, { mode: 0o700 });
    fs.chmodSync(workDir, 0o700);
    let child;
    try {
      child = spawn("python3", ["-B", PYTHON_SCRIPT], {
        cwd: resolvedOutDir,          // run-owned cwd (no real workspace paths)
        env: {
          // Built FROM SCRATCH (ingest.mjs convention): no DARKFOREST_* /
          // proxy / user-state inheritance; the darkforest settings pin is
          // re-verified INSIDE the child (isolation phase).
          PATH: process.env.PATH ?? "/usr/local/bin:/usr/bin:/bin",
          PYTHONPATH: REPO_ROOT,
          PYTHONIOENCODING: "utf-8",
          LC_ALL: "C.UTF-8",
          HOME: resolvedOutDir,        // no real home state
          TMPDIR: resolvedOutDir,      // sqlite/temp files stay in the run dir
          DF_REAL_REFERENCE_OUT: resolvedOutDir,
          DF_REAL_REFERENCE_FROZEN: String(frozenNowSeconds),
          DF_REAL_REFERENCE_CANVAS_ORIGIN: canvasOrigin,
          DARKFOREST_STATE_DIR: workDir,
          DARKFOREST_DB: path.join(workDir, "dashboard.sqlite"),
          DARKFOREST_KEY_FILE: path.join(workDir, "ingest.key"),
          DARKFOREST_HOST: "127.0.0.1",
          DARKFOREST_PORT: "0",
          // REAL-3 matched planner: plant ON through a strictly NEW,
          // never-created, NON-EXISTENT sentinel path (re-checked with
          // lexists in Python; NO socket is ever opened — the original code
          // connects only from the never-run server POST handlers / worker).
          DARKFOREST_MANAGE_SOCKET: path.join(workDir, "manage-sentinel.sock"),
          CANVAS_ORIGIN: canvasOrigin,
          DARKFOREST_PUBLIC_ORIGIN: "",
          DARKFOREST_READ_CLIENTS: "",
          DARKFOREST_ENABLE_PLANT: "1",
          DARKFOREST_ENABLE_EXPLANATIONS: "0",
        },
        stdio: ["pipe", "pipe", "pipe"],
      });
    } catch (err) {
      reject(new Error(`real-reference: failed to spawn python3: ${err.code ?? err.message} — `
        + "python3 is a suite prerequisite; no install in this slot"));
      return;
    }
    let settled = false;
    let stdoutBuf = "";
    let stderrTail = "";
    const finish = (fn) => { if (!settled) { settled = true; fn(); } };
    const killer = setTimeout(() => {
      // Hard bound: SIGTERM then SIGKILL guarantees no child outlives the run.
      try { child.kill("SIGTERM"); } catch { /* already gone */ }
      setTimeout(() => { try { child.kill("SIGKILL"); } catch { /* already gone */ } }, 2000);
    }, PYTHON_TIMEOUT_MS);
    child.stdout.on("data", (d) => { stdoutBuf = (stdoutBuf + d.toString()).slice(-8192); });
    child.stderr.on("data", (d) => { stderrTail = (stderrTail + d.toString()).slice(-2000); });
    child.on("error", (err) => {
      clearTimeout(killer);
      finish(() => reject(new Error(`real-reference: python3 spawn failed (${err.code ?? err.message})`)));
    });
    child.on("close", (code) => {
      clearTimeout(killer);
      finish(() => {
        if (code !== 0) {
          const lastPhase = stdoutBuf.trim().split("\n").filter(Boolean).pop() ?? "";
          reject(new Error(`real-reference: python reference failed (exit ${code ?? "signal"}) `
            + `last=${lastPhase.slice(0, 200)} stderr=${stderrTail.slice(-400)}`));
          return;
        }
        try {
          const artifactPath = path.join(resolvedOutDir, "reference-output.json");
          const artifact = JSON.parse(fs.readFileSync(artifactPath, "utf8"));
          if (!artifact || !artifact.snapshot || !Array.isArray(artifact.snapshot.nodes)
              || !artifact.histories || typeof artifact.histories !== "object") {
            throw new Error("malformed reference artifact");
          }
          // The frozen-clock contract, re-verified on the Node side too.
          if (artifact.snapshot.time !== frozenNowSeconds
              || artifact.frozenNowSeconds !== frozenNowSeconds) {
            throw new Error("artifact clock is not the fixture frozen clock");
          }
          resolve({ artifact, workDir });
        } catch (err) {
          reject(new Error(`real-reference: artifact validation failed: ${err.message} `
            + `stderr=${stderrTail.slice(-400)}`));
        }
      });
    });
    try {
      child.stdin.write(JSON.stringify({ events, frozenNowSeconds }) + "\n");
      child.stdin.end();
    } catch (err) {
      clearTimeout(killer);
      try { child.kill("SIGKILL"); } catch { /* ignore */ }
      finish(() => reject(new Error(`real-reference: failed to write child stdin: ${err.message}`)));
    }
  });
}

// LOOPBACK-ONLY enforcement (fake-server convention): once bound, every
// request must carry a loopback Host header; anything else is refused.
const isLoopbackHost = (h) => typeof h === "string" && /^127\.0\.0\.1(:\d+)?$/.test(h);

/**
 * Start the isolated ORIGINAL-dashboard reference for the REAL round.
 * REAL-3: the loopback listener binds FIRST so CANVAS_ORIGIN can be the
 * adapter's OWN exact origin (matched synthetic planner tile); the Python
 * phase then runs and fills `state`, which the handler reads.
 * @param {{ fixture: object, outDir: string }} opts
 * @returns {Promise<{ origin: string, close: () => Promise<void>,
 *   legacyUrl: string, eventsUrl: string, snapshot: object, stats: object,
 *   capabilities: object }>}
 */
export async function startRealReference({ fixture, outDir } = {}) {
  const { events, frozenNowSeconds } = validateFixture(fixture);
  const resolvedOutDir = validateOutDir(outDir);

  const stats = {
    sseConnections: 0, staticRequests: 0, historyRequests: 0,
    snapshotRequests: 0, httpErrors: 0, hostViolations: 0,
  };
  const sseTimers = new Set();
  const sockets = new Set();
  // Filled by the Python phase AFTER bind; requests before readiness are
  // refused 503 (fail-closed, never a partial snapshot).
  const state = { artifact: null, snapshotJson: "" };

  const server = http.createServer((req, res) => {
    let url;
    try { url = new URL(req.url, "http://127.0.0.1"); } catch { /* fallthrough */ }
    if (!url) {
      stats.httpErrors += 1;
      res.writeHead(400, { "Content-Type": "text/plain" });
      res.end("bad request");
      return;
    }
    if (!isLoopbackHost(req.headers.host)) {
      stats.hostViolations += 1;
      res.writeHead(421, { "Content-Type": "text/plain" });
      res.end("misdirected request");
      return;
    }
    const route = url.pathname;
    const noStore = { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" };
    try {
      if (req.method !== "GET" && req.method !== "HEAD") {
        // The original server answers 404 for manage/plant/explanation while
        // their capabilities are off — mirrored exactly, never stubbed.
        stats.httpErrors += 1;
        res.writeHead(404, { ...noStore, "Content-Type": "text/plain" });
        res.end("not found");
        return;
      }
      if (route === "/legacy") {
        res.writeHead(301, { Location: "/legacy/", ...noStore });
        res.end();
        return;
      }
      if (!route.startsWith("/legacy/")) {
        stats.httpErrors += 1;
        res.writeHead(404, { ...noStore, "Content-Type": "text/plain" });
        res.end("not found");
        return;
      }
      const rel = route.slice("/legacy/".length);

      if (!state.artifact) {
        // Bind happened but the Python reference phase has not completed:
        // refuse every data route (fail-closed; no partial snapshot).
        stats.httpErrors += 1;
        res.writeHead(503, { ...noStore, "Content-Type": "text/plain" });
        res.end("reference not ready");
        return;
      }

      if (rel === "events" && req.method === "GET") {
        // SSE: ONE original snapshot frame, then keep-alives at the original
        // 2s cadence. The frozen fixture never changes, so the original
        // server's signature check would only ever emit keep-alives here.
        res.writeHead(200, {
          "Content-Type": "text/event-stream",
          "Cache-Control": "no-store",
          "X-Accel-Buffering": "no",
          Connection: "keep-alive",
        });
        stats.sseConnections += 1;
        res.write(`data: ${state.snapshotJson}\n\n`);
        const timer = setInterval(() => {
          try { res.write(": keepalive\n\n"); } catch { /* closed */ }
        }, SSE_KEEPALIVE_MS);
        sseTimers.add(timer);
        const cleanup = () => {
          clearInterval(timer);
          sseTimers.delete(timer);
          res.removeListener("close", cleanup);
        };
        res.on("close", cleanup);
        return;
      }
      if (rel === "snapshot" && req.method === "GET") {
        stats.snapshotRequests += 1;
        res.writeHead(200, { ...noStore, "Content-Type": "application/json" });
        res.end(state.snapshotJson);
        return;
      }
      if (rel === "history" && req.method === "GET") {
        stats.historyRequests += 1;
        const nodeId = url.searchParams.get("node") ?? "";
        // history.history returns [] for unknown/hidden nodes; mirror that.
        const rows = Object.prototype.hasOwnProperty.call(state.artifact.histories, nodeId)
          ? state.artifact.histories[nodeId] : [];
        res.writeHead(200, { ...noStore, "Content-Type": "application/json" });
        res.end(JSON.stringify(rows));
        return;
      }
      // Static: the server.py ASSETS whitelist under the read-only ORIGINAL
      // static directory (never a directory listing, never traversal).
      stats.staticRequests += 1;
      const assetRel = rel === "" || rel.endsWith("/") ? "index.html" : rel;
      const mime = ASSETS[assetRel];
      if (!mime) {
        stats.httpErrors += 1;
        res.writeHead(404, { ...noStore, "Content-Type": "text/plain" });
        res.end("not found");
        return;
      }
      const resolved = path.resolve(LEGACY_STATIC_DIR, assetRel);
      if (resolved !== path.join(LEGACY_STATIC_DIR, assetRel)) {
        stats.httpErrors += 1;
        res.writeHead(403, { ...noStore, "Content-Type": "text/plain" });
        res.end("forbidden");
        return;
      }
      let data;
      try { data = fs.readFileSync(resolved); } catch { /* below */ }
      if (!data) {
        stats.httpErrors += 1;
        res.writeHead(404, { ...noStore, "Content-Type": "text/plain" });
        res.end("not found");
        return;
      }
      res.writeHead(200, { ...noStore, "Content-Type": mime, "Content-Length": String(data.length) });
      if (req.method === "HEAD") res.end();
      else res.end(data);
      return;
    } catch {
      stats.httpErrors += 1;
      try {
        res.writeHead(500, { "Content-Type": "text/plain" });
        res.end("internal error");
      } catch { /* socket gone */ }
    }
  });
  server.on("connection", (socket) => {
    sockets.add(socket);
    socket.on("close", () => sockets.delete(socket));
  });

  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => {
      server.removeListener("error", reject);
      resolve();
    });
  });
  const { port } = server.address();
  const origin = `http://127.0.0.1:${port}`;

  // Bind-first (REAL-3): NOW run the REAL Python reference with the adapter's
  // own exact loopback origin as CANVAS_ORIGIN. On failure the already-bound
  // listener is torn down before rethrowing (nothing lingers).
  let artifact;
  try {
    artifact = (await runPythonReference({
      resolvedOutDir, events, frozenNowSeconds, canvasOrigin: origin,
    })).artifact;
  } catch (err) {
    for (const socket of sockets) {
      try { socket.destroy(); } catch { /* already gone */ }
    }
    sockets.clear();
    await new Promise((resolveTeardown) => server.close(() => resolveTeardown()));
    throw err;
  }
  state.artifact = artifact;
  state.snapshotJson = JSON.stringify(artifact.snapshot);
  const workDir = path.join(resolvedOutDir, "reference-state");

  const close = () => new Promise((resolveClose) => {
    // 1) stop every SSE keep-alive timer, 2) DESTROY live sockets (the
    // real-neg-reference-down negative needs the SSE transport to die so the
    // connection gate latches the failure), 3) close the listener.
    for (const timer of sseTimers) clearInterval(timer);
    sseTimers.clear();
    for (const socket of sockets) {
      try { socket.destroy(); } catch { /* already gone */ }
    }
    sockets.clear();
    server.close(() => resolveClose());
  });

  return {
    origin,
    close,
    legacyUrl: `${origin}/legacy/`,
    eventsUrl: `${origin}/legacy/events`,
    snapshot: artifact.snapshot,
    stats,
    // REAL-3 evidence-safe settings facts (synthetic-only): the ORIGINAL
    // snapshot() produced these capabilities from the pinned env — plant ON
    // for the matched planner tile, management INEVITABLY true with the
    // sentinel (original settings semantics), explanations OFF, canvas
    // origin = this adapter's own loopback origin, sentinel never created.
    capabilities: artifact.config ?? null,
    canvasOrigin: origin,
    // Run-owned bookkeeping (private dir + where the Python artifact lives);
    // informational only — consumers must treat it as synthetic-only.
    outDir: resolvedOutDir,
    workDir,
    frozenNowSeconds,
  };
}
