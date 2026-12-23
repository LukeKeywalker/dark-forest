// ./verify reload harness (B-owned): the real, fail-closed proof of the M1 reload paths
// (rewrite plan §2 "Proof of reload", docs/dark-forest-e2e.md).
//
// Everything runs on a DISPOSABLE COPY of the checkout under /tmp — checkout sources are
// never edited for verification, and the copy excludes state/, .env, private keys,
// generated targets, node_modules and proof artifacts. Two authenticated browsers
// (synthetic actors ana/ben) connect through the Vite same-origin shell (page/JS
// Vite-served; only test-session/login/API/WS/health proxied — C's actual routes).
//
// WebSocket truth is measured AT THE WIRE: an init-script wrapper counts opens/closes,
// Watch sends, server Opened/Receipt/Refuse frames, lookupReceipt sends, and can hold
// one incoming result frame in flight (ack loss for the restart test). Server-side
// "one active stream & subscription per tab" is proven by each tab's LIVE socket
// receiving its own server Opened frame whose subId matches the client's
// data-subscription, with exactly one live connection per tab — not by differing
// client-side labels.
//
// Checks (any missing/skipped check FAILS the run; skips are impossible by design):
//   c1  one active server stream + subscription per tab; login/health routes match C's API
//   c2  label-change HMR (the quoted BUTTON label, not the doc comment) mounts the new
//       module in BOTH tabs without navigation; WS tracked through the remount
//   c3  selection anchor + EXACT pinned observed revision (7) survive the remount
//   c4  ana claims conv-oak-target: exact scoped revision 8 + owner ana
//   c5  ben (selected before ana won, pinned at 7) sees the conflict pinned at 7;
//       the newer badge is never overwritten
//   c6  server decision method BODY change automatically hot-swapped with sockets
//       active: the SAME WebSocket connections survive; the new body is observable in
//       the browser (refusal frame + close); no server logs are read or printed
//   c7  structural change: an OUTSTANDING command issued BEFORE the restart loses only
//       its ack (one incoming result frame held in flight), the child JVM restarts
//       automatically, and the command settles via lookupReceipt after reconnect —
//       with wire evidence and no blind replay
//   c8  failed compilation: ready stays 200 with active subscription(s); real recovery
//   c9  bounded resources with REAL counts: live WebGL resources/allocations from the
//       renderer, PG container memory, JVM heap, browser contexts, software GL
//
// Evidence lands under target/verification/reload/<run-id>/ (gitignored); cleanup
// touches only run-owned resources via the validated pg lifecycle.

import { spawn, execFileSync } from "node:child_process";
import { createRequire } from "node:module";
import { mkdtempSync, existsSync, mkdirSync, readFileSync, writeFileSync, openSync, rmSync, symlinkSync, statSync } from "node:fs";
import { rm, readFile, appendFile } from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import { fileURLToPath } from "node:url";
import { waitFor, waitForHttp, freePort, delay } from "./lib/wait.mjs";
import { ping } from "./lib/agent-rpc.mjs";
import { startServerJVM } from "./lib/server-jvm.mjs";
import { CoordinatedWatcher } from "./lib/auto-reload.mjs";

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "..", "..");

const JAVA_BIN = process.env.DF_JAVA_BIN || "/usr/lib/jvm/java-21-openjdk-amd64/bin/java";
const SBT_BIN = process.env.DF_SBT_BIN ||
  path.join(process.env.HOME, ".sdkman/candidates/sbt/current/bin/sbt");
// Software rasterizer only: no GPU, bounded.
const CHROME_ARGS = [
  "--use-gl=angle", "--use-angle=swiftshader", "--enable-unsafe-swiftshader",
  "--disable-dev-shm-usage",
];

const runId = new Date().toISOString().replace(/[-:]/g, "").replace(/\..+/, "-") +
  `-${process.pid}`;
const evidenceDir = path.join(root, "target/verification/reload", runId);
const copyDir = mkdtempSync(path.join(os.tmpdir(), `df-reload-${runId}-`));
const serverLog = path.join(evidenceDir, "server.log");
const agentSocket = path.join(evidenceDir, "agent.sock");
const agentJar = path.join(copyDir, "tools/reload/agent/dist/dev-reload-agent.jar");
const DIST_BUNDLE = path.join(copyDir, "browser/web/dist/main.js");

const checks = [];
let failures = 0;

function log(line) {
  const text = `[reload ${new Date().toISOString()}] ${line}`;
  console.log(text);
  try { appendFile(path.join(evidenceDir, "session.log"), text + "\n"); } catch {}
}

async function record(id, name, fn) {
  log(`check ${id}: ${name} ...`);
  const entry = { id, name, passed: false, evidence: null, error: null };
  try {
    entry.evidence = await fn();
    entry.passed = true;
    log(`check ${id}: PASS`);
  } catch (e) {
    entry.error = e?.stack || String(e);
    failures += 1;
    log(`check ${id}: FAIL — ${e?.message || e}`);
  }
  checks.push(entry);
  try { appendFile(path.join(evidenceDir, "evidence.jsonl"), JSON.stringify(entry) + "\n"); } catch {}
}

function assert(cond, msg) {
  if (!cond) throw new Error(msg);
}

// ------------------------------------------------------------------ copy setup

// Sources + build definitions needed to build the copy. Excluded: VCS, state, env/secret
// files, generated targets, node_modules, proof artifacts, and everything not needed
// to build/run the M1 slice (docs, e2e, characterization, the legacy dashboard tree).
const COPY_INCLUDE = [
  "build.sbt", "project", "browser", "wire", "core", "server", "memory", "postgres",
  "laws", "verification", "tools", "package.json",
];
const COPY_EXCLUDE = [
  "./.git", "./target", "./node_modules", "./state", "./.env", "*/.env",
  "*/node_modules", "*/target", "*/dist",
  "./tools/engine/stainless-dist", "./verification/stainless",
  "./darkforest", "./tests", "./e2e", "./characterization", "./docs",
  "*.pem", "*.key", "*.sock",
];

async function copyCheckout() {
  const args = COPY_EXCLUDE.map((e) => `--exclude=${e}`);
  const quoted = COPY_INCLUDE.map((i) => `'${i}'`).join(" ");
  execFileSync("bash", ["-c",
    `set -euo pipefail; ` +
    `tar -C '${root}' -cf - ${args.join(" ")} ${quoted} | tar -C '${copyDir}' -xf -`],
    { encoding: "utf8", timeout: 300000 });
  // Playwright + locked Vite come from the checkout via symlinks (no reinstall,
  // read-only use).
  for (const [linkRel, target] of [
    ["node_modules", path.join(root, "node_modules")],
    ["tools/reload/node_modules", path.join(root, "tools/reload/node_modules")],
  ]) {
    const link = path.join(copyDir, linkRel);
    if (existsSync(link)) rmSync(link, { recursive: true, force: true });
    symlinkSync(target, link, "dir");
  }
  // Fail closed if a private path slipped into the copy.
  for (const forbidden of ["state", ".env", "darkforest", "tests"]) {
    assert(!existsSync(path.join(copyDir, forbidden)), `copy must not contain ${forbidden}/`);
  }
  log(`copy ready at ${copyDir}`);
}

async function readPgEnv(file) {
  const text = await readFile(file, "utf8");
  const props = Object.fromEntries(text.split("\n")
    .map((l) => l.trim()).filter((l) => l && !l.startsWith("#") && l.includes("="))
    .map((l) => [l.slice(0, l.indexOf("=")).trim(), l.slice(l.indexOf("=") + 1).trim()]));
  for (const key of ["DF_PG_URL", "DF_PG_USER", "DF_PG_PASSWORD"]) {
    assert(props[key], `${file} missing ${key}`);
  }
  return props;
}

function classDirsFromClasspath(classpath) {
  return classpath.split(path.delimiter)
    .map((p) => p.trim())
    .filter((p) => p.length > 0 && p.startsWith("/") && existsSync(p) && statSync(p).isDirectory());
}

// ------------------------------------------------------------------ wire instrumentation

/**
 * Init-script WebSocket wrapper (runs before the app's module scripts):
 *  - counts opens/closes, Watch sends, command sends, lookupReceipt sends;
 *  - counts received server frames by type (opened/result/receipt/refuse/ready);
 *  - records the subId from each server Opened frame;
 *  - when delayResult is armed, holds the FIRST incoming result frame in flight for
 *    delayMs and delivers it only if the socket is still open (so a restart LOSES the
 *    ack deterministically).
 * Pure observation + the one bounded ack delay; nothing else is altered.
 */
const WS_WRAPPER = `(() => {
  const stats = {
    opens: 0, upgrades: 0, errors: 0, closes: 0, helloSends: 0, watchSends: 0, commandSends: [], lookupSends: [],
    welcomeFrames: 0, openedFrames: [], resultFrames: 0, receiptFrames: 0, refuseFrames: 0, readyFrames: 0,
    lastOpenedSubId: null, lastUrl: null, lastError: null, delayResult: false, delayed: 0, delayMs: 60000,
  };
  window.__dfWs = stats;
  const NativeWS = window.WebSocket;
  const STREAM_PATH = "/dark-forest/stream";
  function WrappedWS(url, protocols) {
    // Instrument ONLY the app's live stream socket. Vite's own HMR socket (any other
    // path) is returned untouched, so it is never counted in the live-socket stats —
    // the c1 assertion requires opens - closes == 1 for the app socket alone.
    let isStream = false;
    try { isStream = new URL(url, window.location.href).pathname === STREAM_PATH; } catch {}
    if (!isStream) {
      return protocols === undefined ? new NativeWS(url) : new NativeWS(url, protocols);
    }
    const ws = protocols === undefined ? new NativeWS(url) : new NativeWS(url, protocols);
    stats.opens += 1;
    try { stats.lastUrl = String(url); } catch {}
    ws.addEventListener("open", () => { stats.upgrades += 1; });
    ws.addEventListener("error", (ev) => {
      stats.errors += 1;
      try { stats.lastError = String(ev && ev.message ? ev.message : ev); } catch {}
    });
    ws.addEventListener("close", (ev) => {
      stats.closes += 1;
      try { stats.lastClose = { code: ev.code, reason: ev.reason }; } catch {}
    });
    // Inbound-frame observer, attached to the NATIVE socket EXACTLY ONCE. The app's
    // own onmessage handler (assigned through the Proxy) is stored on the socket and
    // read at call time, so re-assignment and null-cleanup are both correct: a null
    // or absent handler is simply not invoked. (The previous version stashed the
    // wrapper on a custom property and never attached it, so native message dispatch
    // never reached the Scala ProtocolClient — Welcome was swallowed, no Watch sent.)
    const messageObserver = (event) => {
      try {
        const d = event.data;
        if (typeof d === "string") {
          if (d.includes('"type":"welcome"')) stats.welcomeFrames += 1;
          else if (d.includes('"type":"opened"')) {
            stats.openedFrames.push(d);
            try { stats.lastOpenedSubId = JSON.parse(d).subId; } catch {}
          }
          else if (d.includes('"type":"ready"')) stats.readyFrames += 1;
          else if (d.includes('"type":"receipt"')) stats.receiptFrames += 1;
          else if (d.includes('"type":"refuse"')) stats.refuseFrames += 1;
          else if (d.includes('"type":"result"')) {
            stats.resultFrames += 1;
            if (stats.delayResult && stats.delayed < 1) {
              stats.delayed += 1;
              setTimeout(() => {
                // Deliver only if the socket survived; a restart drops the ack.
                if (ws.readyState === NativeWS.OPEN) {
                  const h = ws.__dfOrigOnMessage;
                  try { if (typeof h === "function") h.call(ws, event); } catch {}
                }
              }, stats.delayMs);
              return;
            }
          }
        }
      } catch {}
      const h = ws.__dfOrigOnMessage;
      if (typeof h === "function") return h.call(ws, event);
    };
    ws.__dfMessageObserver = messageObserver;
    ws.addEventListener("message", messageObserver);
    return new Proxy(ws, {
      get(target, prop) {
        if (prop === "onmessage") return target.__dfMessageObserver;
        if (prop === "send") {
          return (data) => {
            try {
              if (typeof data === "string") {
                if (data.includes('"type":"hello"')) stats.helloSends += 1;
                if (data.includes('"type":"watch"')) stats.watchSends += 1;
                if (data.includes('"type":"command"')) stats.commandSends.push(data);
                if (data.includes('"type":"lookupReceipt"')) stats.lookupSends.push(data);
              }
            } catch {}
            return target.send(data);
          };
        }
        const v = Reflect.get(target, prop);
        return typeof v === "function" ? v.bind(target) : v;
      },
      set(target, prop, value) {
        if (prop === "onmessage") {
          // Store the app handler; the native observer (attached once above) reads and
          // calls it. Null cleanup: the observer checks typeof === "function" first.
          target.__dfOrigOnMessage = value;
          return true;
        }
        target[prop] = value;
        return true;
      },
    });
  }
  // Preserve the native static readyState constants on the wrapper.
  WrappedWS.CONNECTING = NativeWS.CONNECTING;
  WrappedWS.OPEN = NativeWS.OPEN;
  WrappedWS.CLOSING = NativeWS.CLOSING;
  WrappedWS.CLOSED = NativeWS.CLOSED;
  window.WebSocket = WrappedWS;
})()`;

// ------------------------------------------------------------------ main

let viteProc = null;
let sbtProc = null;
let serverJvm = null;
let watcher = null;
let browser = null;
const contexts = [];

async function newBrowser(viteUrl, actor) {
  const ctx = await browser.newContext();
  // C's actual API: POST /dark-forest/test-session with {"actor": ...} -> 200 + df_session cookie.
  const res = await ctx.request.post(`${viteUrl}/dark-forest/test-session`,
    { data: { actor } });
  assert(res.status() === 200, `test-session for ${actor} failed: ${res.status()}`);
  const page = await ctx.newPage();
  let navigations = 0;
  page.on("framenavigated", (f) => { if (f === page.mainFrame()) navigations += 1; });
  const consoleLines = [];
  const pageErrors = [];
  page.on("console", (msg) => { try { consoleLines.push(`${msg.type()}: ${msg.text()}`); } catch {} });
  page.on("pageerror", (err) => {
    try { pageErrors.push(err && err.stack ? err.stack : String(err)); } catch {}
  });
  await page.addInitScript(WS_WRAPPER);
  // The REAL dev-user landing (where the server login redirect lands): /dark-forest/.
  // The Vite shell middleware serves the shell here and strips the prefix for its
  // relative assets, so JS/CSS load fully (F3). Production /dark-forest/ is served
  // by the server's AssetServer and is untouched by this Vite-only middleware.
  await page.goto(`${viteUrl}/dark-forest/`);
  try {
    await page.waitForSelector("[data-node]", { timeout: 45000 });
  } catch (e) {
    // Browser-side truth dump: did the app mount, what is the connection state,
    // did the WebSocket open/close (and why), and were there JS errors?
    const diag = await page.evaluate(async () => {
      const probe = async (p) => {
        try { const r = await fetch(p, { credentials: "include" }); return { p, status: r.status }; }
        catch (e) { return { p, error: String(e) }; }
      };
      const w = window.__dfWs;
      return {
        rootChildren: document.getElementById("dark-forest-root")?.children.length ?? -1,
        hasScreen: !!document.querySelector(".darkforest-screen"),
        connection: document.querySelector("[data-connection]")?.getAttribute("data-connection") ?? null,
        connectionText: document.querySelector("[data-connection]")?.textContent ?? null,
        ws: w ? {
          opens: w.opens, upgrades: w.upgrades, errors: w.errors, closes: w.closes,
          helloSends: w.helloSends, welcomeFrames: w.welcomeFrames,
          watchSends: w.watchSends, refuseFrames: w.refuseFrames, readyFrames: w.readyFrames,
          resultFrames: w.resultFrames, receiptFrames: w.receiptFrames,
          lastOpenedSubId: w.lastOpenedSubId, lastUrl: w.lastUrl, lastError: w.lastError,
          lastClose: w.lastClose ?? null,
        } : null,
        serverProbe: { ready: await probe("/dark-forest/ready"), live: await probe("/dark-forest/live") },
        mountCount: window.__dfMountCount ?? 0,
        bodyText: (document.body?.innerText || "").slice(0, 300),
        moduleScript: Array.from(document.scripts).map((s) => s.src).filter(Boolean),
      };
    }).catch((err) => ({ diagError: String(err) }));
    throw new Error(`[data-node] timeout after 45s. diag=${JSON.stringify(diag)} ` +
      `console=${JSON.stringify(consoleLines.slice(-25))} pageErrors=${JSON.stringify(pageErrors.slice(-8))}`);
  }
  await page.waitForSelector("[data-connection='connected']", { timeout: 30000 });
  // The live socket must have received the server's Opened for this tab's subscription.
  await waitFor(async () => {
    const sub = await page.getAttribute("[data-connection]", "data-subscription");
    if (!sub) return false;
    const ws = await page.evaluate(() => ({
      lastOpenedSubId: window.__dfWs?.lastOpenedSubId ?? null,
      live: window.__dfWs ? window.__dfWs.opens - window.__dfWs.closes : -1,
    }));
    return ws.lastOpenedSubId === sub && ws.live === 1 ? { sub, ws } : false;
  }, { timeoutMs: 30000, intervalMs: 500 });
  return {
    ctx, page, actor,
    navCount: () => navigations,
    mountCount: () => page.evaluate(() => window.__dfMountCount ?? 0),
    wsStats: () => page.evaluate(() => JSON.parse(JSON.stringify(window.__dfWs ?? {}))),
    setDelayResult: (on, delayMs) => page.evaluate(([o, d]) => {
      window.__dfWs.delayResult = o;
      if (d) window.__dfWs.delayMs = d;
    }, [on, delayMs ?? 0]),
  };
}

async function main() {
  mkdirSync(evidenceDir, { recursive: true });
  log(`run ${runId}; copy ${copyDir}; evidence ${evidenceDir}`);

  await copyCheckout();

  // 1. Disposable PG (copy-owned lifecycle; run-owned container only).
  const pgOut = execFileSync(path.join(copyDir, "tools/engine/pg-lifecycle.sh"), ["start"],
    { cwd: copyDir, encoding: "utf8", timeout: 300000 });
  log(`pg: ${pgOut.trim().split("\n").pop()}`);

  // 2. Dev-only agent jar (source mode; no sbt).
  execFileSync(JAVA_BIN,
    [path.join(copyDir, "tools/reload/agent/AgentBoot.java"), agentJar],
    { cwd: copyDir, encoding: "utf8", timeout: 120000 });

  // 3. Server classpath (one bounded sbt export; FINISHES before the session below —
  //    no overlapping sbt processes).
  const exportOut = execFileSync(SBT_BIN, ["-batch", "export server/runtime:fullClasspath"], {
    cwd: copyDir, encoding: "utf8", timeout: 900000,
    env: { ...process.env, SBT_OPTS: process.env.SBT_OPTS || "-Xmx1536m -XX:ActiveProcessorCount=2" },
    maxBuffer: 64 * 1024 * 1024,
  });
  const classpath = [...exportOut.split("\n").map((l) => l.trim()).filter(Boolean)]
    .reverse().find((l) => l.includes(".jar") || l.includes("/classes"));
  assert(classpath, "server classpath export produced no classpath");
  const allowedClassDirs = classDirsFromClasspath(classpath);

  // 4. THE one sbt session + coordinated watcher (initial build through the session).
  const sbtLogPath = path.join(evidenceDir, "sbt.log");
  const sbtLogFd = openSync(sbtLogPath, "a");
  sbtProc = spawn(SBT_BIN, [], {
    cwd: copyDir,
    stdio: ["pipe", sbtLogFd, sbtLogFd],
    env: { ...process.env, SBT_OPTS: process.env.SBT_OPTS || "-Xmx1536m -XX:ActiveProcessorCount=2" },
  });
  watcher = new CoordinatedWatcher({
    root: copyDir,
    sbtProc,
    sbtLogPath,
    classDirs: allowedClassDirs,
    agentSocket,
    onStructural: async (detail) => {
      log(`structural change (${detail}); restarting child JVM (bounded)`);
      await serverJvm.restart("structural reload");
      log("child JVM restarted");
    },
    onEvent: async (event) => {
      log(`reload: ${event.kind} — ${event.detail}`);
      await appendFile(path.join(evidenceDir, "reload-events.jsonl"),
        JSON.stringify(event) + "\n").catch(() => {});
    },
  });
  log("initial build via the sbt session (browser/fastLinkJS; server/compile)");
  await watcher.compileOnce();
  await watcher.start();
  // The fresh build must have produced the real bundle (no stale artifact reuse).
  assert(existsSync(DIST_BUNDLE), `initial build did not produce ${DIST_BUNDLE}`);

  // 5. Server child JVM with the private agent.
  const pgEnv = await readPgEnv(path.join(copyDir, "target/verification/pg.env"));
  const serverPort = Number(process.env.DF_RELOAD_SERVER_PORT || await freePort());
  const vitePort = Number(process.env.DF_RELOAD_VITE_PORT || await freePort());
  serverJvm = startServerJVM({
    javaBin: JAVA_BIN,
    agentJar,
    socketFile: agentSocket,
    allowedClassDirs,
    classpath,
    logPath: serverLog,
    env: {
      DF_BIND_HOST: "127.0.0.1",
      DF_PORT: String(serverPort),
      DF_ASSET_ROOT: path.join(copyDir, "browser/web"),
      DF_ALLOWED_HOSTS: "127.0.0.1,localhost",
      ...pgEnv,
    },
  });
  await serverJvm.start();
  await waitForHttp(`http://127.0.0.1:${serverPort}/dark-forest/ready`, { timeoutMs: 90000 });
  log(`server up (pid ${serverJvm.pid}, port ${serverPort}); vite port ${vitePort}`);

  // 6. Locked Vite dev shell (copy config; symlinked node_modules).
  const viteLogFd = openSync(path.join(evidenceDir, "vite.log"), "a");
  viteProc = spawn(path.join(copyDir, "tools/reload/node_modules/.bin/vite"),
    ["--config", path.join(copyDir, "tools/reload/vite.config.mjs")], {
    cwd: copyDir,
    stdio: ["ignore", viteLogFd, viteLogFd],
    env: { ...process.env, DF_SERVER_PORT: String(serverPort), DF_VITE_PORT: String(vitePort) },
  });
  const viteUrl = `http://127.0.0.1:${vitePort}`;
  await waitForHttp(`${viteUrl}/`, { timeoutMs: 60000 });
  await ping(agentSocket);
  log("vite shell up; agent live on private socket");

  // 7. Browsers: two isolated contexts, synthetic actors.
  const { chromium } = require(path.join(root, "node_modules/playwright"));
  browser = await chromium.launch({ headless: true, args: CHROME_ARGS });
  const ana = await newBrowser(viteUrl, "ana");
  const ben = await newBrowser(viteUrl, "ben");
  contexts.push(ana, ben);

  await runChecks({ ana, ben, viteUrl, serverPort });
}

// ------------------------------------------------------------------ checks

function waitForEvent(kind, filter, { timeoutMs = 150000, since = 0 } = {}) {
  return waitFor(`reload event ${kind}`, () => {
    const match = watcher.events
      .slice(since)
      .find((e) => e.kind === kind && (!filter || filter(e)));
    return match || false;
  }, { timeoutMs, intervalMs: 500 });
}

const wsSnapshot = async (b) => {
  const s = await b.wsStats();
  return {
    opens: s.opens ?? 0, closes: s.closes ?? 0, live: (s.opens ?? 0) - (s.closes ?? 0),
    upgrades: s.upgrades ?? 0, errors: s.errors ?? 0,
    helloSends: s.helloSends ?? 0, welcomeFrames: s.welcomeFrames ?? 0,
    watchSends: s.watchSends ?? 0, commandSends: (s.commandSends ?? []).length,
    lookupSends: (s.lookupSends ?? []).length, readyFrames: s.readyFrames ?? 0,
    resultFrames: s.resultFrames ?? 0, receiptFrames: s.receiptFrames ?? 0,
    refuseFrames: s.refuseFrames ?? 0,
    lastOpenedSubId: s.lastOpenedSubId ?? null,
  };
};

async function runChecks({ ana, ben, viteUrl, serverPort }) {
  const serverUrl = `http://127.0.0.1:${serverPort}`;

  // ---- c1: one ACTIVE server stream & subscription per tab; C's routes/statuses.
  await record("c1", "one active server stream + subscription per tab; routes match C's API", async () => {
    const subA = await ana.page.getAttribute("[data-connection]", "data-subscription");
    const subB = await ben.page.getAttribute("[data-connection]", "data-subscription");
    assert(subA && subB, `subscription ids missing (ana=${subA} ben=${subB})`);
    assert(subA !== subB, `subscriptions not unique: ${subA} == ${subB}`);
    // Wire truth: each tab's LIVE socket received the server's Opened for ITS subId.
    for (const [name, b, sub] of [["ana", ana, subA], ["ben", ben, subB]]) {
      const s = await wsSnapshot(b);
      assert(s.live === 1, `${name}: ${s.live} live WebSocket streams (expected exactly 1)`);
      assert(s.lastOpenedSubId === sub,
        `${name}: server Opened subId ${s.lastOpenedSubId} != client subscription ${sub}`);
      assert(s.watchSends >= 1, `${name}: no Watch frame sent on the live stream`);
      assert(s.readyFrames >= 1, `${name}: no Ready frame received (stream not active server-side)`);
    }
    // C's actual routes/statuses through the Vite shell.
    const ready = await fetch(`${viteUrl}/dark-forest/ready`).then((r) => r.status);
    const live = await fetch(`${viteUrl}/dark-forest/live`).then((r) => r.status);
    const login = await fetch(`${viteUrl}/dark-forest/login`).then((r) => r.status);
    const shell = await fetch(`${viteUrl}/dark-forest/`).then((r) => r.status);
    assert(ready === 200 && live === 200 && login === 200 && shell === 200,
      `route statuses: ready=${ready} live=${live} login=${login} shell=${shell}`);
    return { subA, subB, ana: await wsSnapshot(ana), ben: await wsSnapshot(ben),
             routes: { ready, live, login, shell } };
  });

  // Both people select BEFORE anyone wins (c5 needs ben pinned at 7 pre-claim).
  await ana.page.click("[data-node='conv-oak-target']");
  await ana.page.waitForSelector("[data-node='conv-oak-target'][data-selected='true']", { timeout: 10000 });
  await ben.page.click("[data-node='conv-oak-target']");
  await ben.page.waitForSelector("[data-node='conv-oak-target'][data-selected='true']", { timeout: 10000 });
  const summaryAna = await ana.page.textContent(".summary");
  assert(/observed revision 7\b/.test(summaryAna), `ana's pin is not 7: ${summaryAna}`);
  const summaryBen = await ben.page.textContent(".summary");
  assert(/observed revision 7\b/.test(summaryBen), `ben's pin is not 7: ${summaryBen}`);

  // ---- c2/c3: label-change HMR with anchor + EXACT pin preservation.
  const marker = `hmr-marker-${runId}`;
  const forestApp = path.join(copyDir, "browser/src/main/scala/darkforest/browser/ForestApp.scala");
  const originalApp = readFileSync(forestApp, "utf8");
  // Replace the QUOTED BUTTON LABEL only — the doc comment carries the same phrase
  // followed by a colon, so anchor on the comma-terminated string literal.
  const labelAnchor = '"Claim in DarkForest",';
  assert(originalApp.split(labelAnchor).length === 2,
    "button label anchor not unique in ForestApp.scala");
  writeFileSync(forestApp, originalApp.replace(labelAnchor, `"Claim in DarkForest ${marker}",`));

  await record("c2", "label-change HMR mounts the new module in BOTH tabs without navigation", async () => {
    const navBefore = { ana: ana.navCount(), ben: ben.navCount() };
    const mountsBefore = { ana: await ana.mountCount(), ben: await ben.mountCount() };
    const wsBefore = { ana: await wsSnapshot(ana), ben: await wsSnapshot(ben) };
    await ana.page.waitForSelector(`text=Claim in DarkForest ${marker}`, { timeout: 120000 });
    await ben.page.waitForSelector(`text=Claim in DarkForest ${marker}`, { timeout: 120000 });
    assert(ana.navCount() === navBefore.ana,
      `ana page navigated during HMR (${navBefore.ana} -> ${ana.navCount()})`);
    assert(ben.navCount() === navBefore.ben,
      `ben page navigated during HMR (${navBefore.ben} -> ${ben.navCount()})`);
    assert(await ana.mountCount() > mountsBefore.ana,
      `ana's new module was not mounted (${mountsBefore.ana} -> ${await ana.mountCount()})`);
    assert(await ben.mountCount() > mountsBefore.ben,
      `ben's new module was not mounted (${mountsBefore.ben} -> ${await ben.mountCount()})`);
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      await b.page.waitForSelector("[data-connection='connected']", { timeout: 30000 });
      const s = await wsSnapshot(b);
      assert(s.live === 1, `${name}: ${s.live} live streams after HMR remount`);
      assert(s.opens > wsBefore[name].opens, `${name}: no new WebSocket through the remount`);
      assert(s.watchSends > wsBefore[name].watchSends, `${name}: no fresh Watch after remount`);
    }
    return { marker, navBefore, navAfter: { ana: ana.navCount(), ben: ben.navCount() },
             mountsBefore, mountsAfter: { ana: await ana.mountCount(), ben: await ben.mountCount() },
             wsBefore, wsAfter: { ana: await wsSnapshot(ana), ben: await wsSnapshot(ben) } };
  });

  await record("c3", "selection anchor + EXACT pinned observed revision (7) survive HMR remount", async () => {
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      await b.page.waitForSelector("[data-node='conv-oak-target'][data-selected='true']", { timeout: 30000 });
      const summary = await b.page.textContent(".summary");
      assert(/observed revision 7\b/.test(summary),
        `${name}: pinned revision 7 lost after remount: ${summary}`);
    }
    return { anaSummary: (await ana.page.textContent(".summary")).trim(),
             benSummary: (await ben.page.textContent(".summary")).trim() };
  });

  // Restore the label source and wait for THAT HMR cycle to actually remount both
  // tabs (mount counter delta), so c4's claim click can never race the remount.
  writeFileSync(forestApp, originalApp);
  const mountsBeforeRestore = { ana: await ana.mountCount(), ben: await ben.mountCount() };
  await waitFor(async () =>
    (await ana.mountCount()) > mountsBeforeRestore.ana &&
    (await ben.mountCount()) > mountsBeforeRestore.ben ? true : false,
    { timeoutMs: 150000, intervalMs: 1000 });
  for (const b of [ana, ben]) {
    await b.page.waitForFunction(
      () => document.querySelectorAll("[data-action='claim']").length > 0, null, { timeout: 30000 });
    await b.page.waitForSelector("[data-connection='connected']", { timeout: 30000 });
  }

  // ---- c4: exact scoped revision 8 + owner.
  await record("c4", "ana claims conv-oak-target: exact scoped revision 8 + owner ana", async () => {
    await ana.page.click("[data-action='claim']");
    await ana.page.waitForSelector("[data-node='conv-oak-target'] [data-claim-owner='ana']", { timeout: 30000 });
    const rev = await ana.page.locator("[data-node='conv-oak-target'] [data-claim-rev]")
      .getAttribute("data-claim-rev");
    assert(rev === "8", `expected exact scoped revision 8, got ${rev}`);
    await ben.page.waitForSelector("[data-node='conv-oak-target'] [data-claim-owner='ana']", { timeout: 30000 });
    return { rev, owner: "ana", ownerSeenByBen: true };
  });

  // ---- c5: ben (pinned at 7 BEFORE ana won) sees the conflict, still pinned at 7.
  await record("c5", "ben's stale claim (pinned 7) conflicts without regressing the badge or his pin", async () => {
    await ben.page.click("[data-action='claim']");
    await waitFor(async () => {
      const notice = await ben.page.textContent(".notice");
      return notice && notice.trim().length > 0 ? notice : false;
    }, { timeoutMs: 30000 });
    const notice = (await ben.page.textContent(".notice")).trim();
    assert(/someone else claimed|conflict/i.test(notice), `unexpected ben notice: ${notice}`);
    // Ben's PIN stays at 7 (a conflict never recaptures it) and the badge stays ana/8.
    const summary = await ben.page.textContent(".summary");
    assert(/observed revision 7\b/.test(summary), `ben's pin moved after conflict: ${summary}`);
    const owner = await ana.page.locator("[data-node='conv-oak-target'] [data-claim-owner]")
      .getAttribute("data-claim-owner");
    const rev = await ana.page.locator("[data-node='conv-oak-target'] [data-claim-rev]")
      .getAttribute("data-claim-rev");
    assert(owner === "ana" && rev === "8", `badge regressed: owner=${owner} rev=${rev}`);
    return { notice, benPinAfter: summary.trim(), badgeOwner: owner, badgeRev: rev };
  });

  // ---- c6: compatible body hot swap, automatic, SAME sockets, browser-observable.
  await record("c6", "decision method body hot-swapped automatically: same sockets, new body observable in-browser", async () => {
    const src = path.join(copyDir, "server/src/main/scala/darkforest/server/SyntheticClaimRequests.scala");
    const original = readFileSync(src, "utf8");
    assert(original.includes("Validate.bounded(commandId, CommandIdMax)"),
      "validate body anchor not found");
    const eventsSince = watcher.events.length;
    const pidBefore = serverJvm.pid;
    const wsBefore = { ana: await wsSnapshot(ana), ben: await wsSnapshot(ben) };
    const mountsBefore = { ana: await ana.mountCount(), ben: await ben.mountCount() };
    // Lower the bound via `CommandIdMax - 120` (= 8) rather than inlining the literal
    // `8`. Keeping CommandIdMax REFERENCED makes this a pure method-BODY change; the
    // literal would leave the private val unused, let the compiler drop its field, and
    // turn the edit into a SCHEMA change the JVM rejects as structural (restart) —
    // exactly what c6 must NOT hit (it proves a compatible hot swap on the same pid).
    writeFileSync(src, original.replace("Validate.bounded(commandId, CommandIdMax)",
      "Validate.bounded(commandId, CommandIdMax - 120)"));

    const event = await waitForEvent("redefined",
      (e) => e.detail.includes("SyntheticClaimRequests"), { timeoutMs: 150000, since: eventsSince });

    // The SAME WebSocket connections survive a compatible edit (no new streams, no
    // remount, subscriptions unchanged) — measured at the wire, not via logs.
    await delay(1500);
    assert(serverJvm.pid === pidBefore, "child JVM restarted on a compatible edit");
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      const s = await wsSnapshot(b);
      assert(s.opens === wsBefore[name].opens && s.closes === wsBefore[name].closes,
        `${name}: WebSocket connections changed across the hot swap`);
      assert(s.live === 1, `${name}: ${s.live} live streams after hot swap`);
      assert(await b.mountCount() === mountsBefore[name],
        `${name}: browser remounted on a server-only edit`);
      const sub = await b.page.getAttribute("[data-connection]", "data-subscription");
      assert(sub === s.lastOpenedSubId, `${name}: subscription changed across hot swap`);
    }

    // The NEW body is observable IN THE BROWSER: ben's long command id (>8 chars) is
    // now rejected — a refuse frame arrives on the wire, then the server closes.
    const benBefore = await wsSnapshot(ben);
    await ben.page.click("[data-action='claim']");
    // The Refuse frame and the server's resulting close are causally ordered but not
    // simultaneous; await BOTH together rather than racing the close against the
    // refuse check (a close that has not landed yet would read as a false failure).
    await waitFor(async () => {
      const s = await wsSnapshot(ben);
      return s.refuseFrames > benBefore.refuseFrames && s.closes > benBefore.closes ? s : false;
    }, { timeoutMs: 30000 });
    const benAfter = await wsSnapshot(ben);
    assert(benAfter.closes > benBefore.closes,
      "no socket close after the in-browser-observable refusal");
    await ben.page.waitForSelector("[data-connection='connected']", { timeout: 60000 });
    // ana is untouched by ben's rejected command: same stream, still connected.
    const anaAfter = await wsSnapshot(ana);
    assert(anaAfter.opens === wsBefore.ana.opens && anaAfter.closes === wsBefore.ana.closes,
      "ana's connection changed due to ben's rejection");
    assert(await ana.page.getAttribute("[data-connection]", "data-connection") === "connected",
      "ana lost connection");

    // Restore the source AND return the healthy body decisively: a no-op recompile
    // may not rewrite class files, so waiting for a redefine-back would depend on
    // zinc's rewrite behavior. A trailing marker forces the recompile; then a
    // bounded restart (in-budget, second of max 3) guarantees the new child loads
    // the restored classes — no dependence on hot-restore timing.
    writeFileSync(src, `${original}\n// c6 restore marker\n`);
    const restoreEvents = watcher.events.length;
    // VERIFIED success only: a compile-failed here would restart onto unrestored
    // classes, so fail loudly (fast) instead of proceeding. Success is a redefine
    // (hot-swapped back) or compile-ok-no-class-change (disk already restored).
    const restoreDeadline = Date.now() + 150000;
    let restoreOk = null;
    while (Date.now() < restoreDeadline && !restoreOk) {
      const since = watcher.events.slice(restoreEvents);
      const failed = since.find((e) => e.kind === "compile-failed");
      if (failed) throw new Error(`c6 restore compile failed: ${failed.detail}`);
      restoreOk = since.find((e) => ["redefined", "compile-ok-no-class-change"].includes(e.kind));
      if (!restoreOk) await delay(500);
    }
    assert(restoreOk, "c6 restore: no verified compile success within 150s");
    await serverJvm.restart("restore healthy decision body after c6");
    await waitForHttp(`http://127.0.0.1:${serverPort}/dark-forest/ready`, { timeoutMs: 90000 });
    await delay(2000); // tabs reconnect with fresh auth before c7
    for (const b of [ana, ben]) {
      await b.page.waitForSelector("[data-connection='connected']", { timeout: 60000 });
    }

    return { event, pidBefore, pidAfterHotSwap: serverJvm.pid,
             anaStreamUnchanged: true, benRefuseObserved: true,
             benBefore, benAfter, anaAfter, healthyBodyRestored: true };
  });

  // ---- c7: structural restart with an outstanding command issued BEFORE it.
  await record("c7", "outstanding command loses only its ack; settles via lookupReceipt after automatic restart", async () => {
    const src = path.join(copyDir, "server/src/main/scala/darkforest/server/SyntheticClaimRequests.scala");
    const original = readFileSync(src, "utf8");
    // Scala 3 structural edit. SyntheticClaimRequests is an INDENTED object (no closing
    // brace); the file's LAST '}' closes a flatMap, NOT the object — inserting before
    // it would nest the def inside the flatMap. APPEND the new member at EOF with
    // member-level (2-space) indentation so it joins the object body.
    assert(original.includes("object SyntheticClaimRequests:"),
      "object anchor not found (expected a Scala 3 indented object)");
    const structural = `${original}\n  def structuralProbe: Int = 42\n`;
    assert(structural.includes("def structuralProbe"), "structural probe append failed");

    // The wire wrapper was installed before the first connection (newBrowser); arm
    // the ack delay now, then ISSUE the command BEFORE the restart. The server's
    // result frame is held in flight (60s > any bounded restart cycle).
    await ben.setDelayResult(true, 60000);
    const benPre = await wsSnapshot(ben);
    await ben.page.click("[data-action='claim']");
    await waitFor(async () => {
      const s = await wsSnapshot(ben);
      return s.resultFrames > benPre.resultFrames && (await ben.wsStats()).delayed === 1
        ? s : false;
    }, { timeoutMs: 30000 });
    const commandSends = await ben.page.evaluate(() => window.__dfWs.commandSends.slice());
    assert(commandSends.length >= 1, "no command frame was sent before the restart");
    const issued = JSON.parse(commandSends[commandSends.length - 1]);
    const outstandingId = issued.commandId;

    // Structural edit -> watcher compiles -> redefine reports STRUCTURAL -> automatic
    // restart. The held ack dies with the old socket (readyState guard in the wrapper).
    const eventsSince = watcher.events.length;
    const pidBefore = serverJvm.pid;
    writeFileSync(src, structural);
    const structuralEvent = await waitForEvent("structural", null,
      { timeoutMs: 150000, since: eventsSince });
    // The structural event fires BEFORE the watcher-driven restart completes; wait
    // for BOTH a new pid and a 200 ready (the old JVM answers ready until it dies).
    await waitFor(async () => {
      if (serverJvm.pid === pidBefore) return false;
      const r = await fetch(`http://127.0.0.1:${serverPort}/dark-forest/ready`)
        .then((res) => res.status).catch(() => 0);
      return r === 200 || false;
    }, { timeoutMs: 90000, intervalMs: 500 });
    assert(serverJvm.pid !== pidBefore, "child JVM pid did not change after restart");

    // Ben reconnects with fresh auth (sessions survive in PG) and the client looks up
    // the outstanding command instead of replaying it.
    await ben.page.waitForSelector("[data-connection='connected']", { timeout: 60000 });
    const benPost = await waitFor(async () => {
      const s = await wsSnapshot(ben);
      const lookups = await ben.page.evaluate(() => window.__dfWs.lookupSends.slice());
      const hasLookup = lookups.some((l) => l.includes(outstandingId));
      return hasLookup && s.receiptFrames > benPre.receiptFrames ? { s, lookups, hasLookup } : false;
    }, { timeoutMs: 120000, intervalMs: 500 });

    // Wire evidence: exactly one send of the claim command (pre-restart), one
    // lookupReceipt for it (post-reconnect), and NO replay of the command.
    const finalSends = await ben.page.evaluate(() => ({
      commands: window.__dfWs.commandSends.slice(),
      lookups: window.__dfWs.lookupSends.slice(),
    }));
    const claimSends = finalSends.commands.filter((c) => c.includes(outstandingId));
    assert(claimSends.length === 1,
      `command frame sent ${claimSends.length} times (expected exactly 1, no blind replay)`);
    const lookupForIt = finalSends.lookups.filter((l) => l.includes(outstandingId));
    assert(lookupForIt.length === 1, `expected exactly one lookupReceipt for the outstanding id, got ${lookupForIt.length}`);

    // The ack settled: a receipt frame arrived and the UI shows the outcome.
    const notice = await ben.page.textContent(".notice");
    assert(notice && notice.trim().length > 0, "no outcome notice after receipt settling");
    // The claim effect applied exactly once: ana still owns at EXACT revision 8
    // (wait for ana's post-restart reconnect + baseline first).
    await ana.page.waitForSelector("[data-node='conv-oak-target'] [data-claim-owner='ana']",
      { timeout: 60000 });
    const owner = await ana.page.locator("[data-node='conv-oak-target'] [data-claim-owner]")
      .getAttribute("data-claim-owner");
    const rev = await ana.page.locator("[data-node='conv-oak-target'] [data-claim-rev]")
      .getAttribute("data-claim-rev");
    assert(owner === "ana", `owner changed unexpectedly: ${owner}`);
    assert(rev === "8", `expected exact revision 8 after restart settling, got ${rev}`);

    await ben.setDelayResult(false, 0);
    // Do NOT restore the source here: deleting structuralProbe is itself a structural
    // change (method REMOVAL) and would fire a SECOND restart that races c8's start.
    // structuralProbe is valid, so keep it through c8 — c8 reads it as its own
    // pre-error source and restores to it. The disposable copy is discarded at end.
    return {
      structuralEvent: structuralEvent ?? { kind: "structural" },
      pidBefore, pidAfter: serverJvm.pid,
      outstandingId, claimSendCount: claimSends.length, lookupCount: lookupForIt.length,
      receiptFrames: benPost.s.receiptFrames, notice: notice.trim(), owner, rev,
    };
  });

  // ---- c8: failed compilation keeps ready 200 + active subscriptions; real recovery.
  await record("c8", "failed compile: ready stays 200 with active subscriptions; recovery is real", async () => {
    const src = path.join(copyDir, "server/src/main/scala/darkforest/server/SyntheticClaimRequests.scala");
    const original = readFileSync(src, "utf8");
    assert(original.includes("object SyntheticClaimRequests:"),
      "object anchor not found in SyntheticClaimRequests.scala");
    const pidBefore = serverJvm.pid;
    const eventsSince = watcher.events.length;
    const subBefore = await ana.page.getAttribute("[data-connection]", "data-subscription");
    writeFileSync(src, original.replace("object SyntheticClaimRequests:",
      "object SyntheticClaimRequests: def broken( : Int = "));

    const failedEvent = await waitForEvent("compile-failed", null,
      { timeoutMs: 150000, since: eventsSince });
    assert(serverJvm.pid === pidBefore, "child JVM restarted on a failed compile");
    // Ready stays 200 AND the active subscription survives the failed compile.
    const ready = await fetch(`${serverUrl}/dark-forest/ready`).then((r) => r.status);
    assert(ready === 200, `ready status during failed compile: ${ready}`);
    const subDuring = await ana.page.getAttribute("[data-connection]", "data-subscription");
    assert(subDuring === subBefore && subDuring,
      `active subscription lost during failed compile: ${subBefore} -> ${subDuring}`);
    const connDuring = await ana.page.getAttribute("[data-connection]", "data-connection");
    assert(["connected", "reconnecting"].includes(connDuring),
      `ana state during failed compile: ${connDuring}`);

    // Real recovery: restore; the watcher recompiles; the app returns to connected
    // with a live stream and a usable claim control. (Recovery is proven by behavior,
    // never by an event-kind race: the failed compile must leave the healthy app
    // running, and after restore everything must work again.)
    writeFileSync(src, `${original}\n// c8 restore marker\n`);
    await waitForHttp(`${serverUrl}/dark-forest/ready`, { timeoutMs: 60000 });
    await ana.page.waitForSelector("[data-connection='connected']", { timeout: 60000 });
    const readyAfter = await fetch(`${serverUrl}/dark-forest/ready`).then((r) => r.status);
    assert(readyAfter === 200, `ready after recovery: ${readyAfter}`);
    const claimEnabled = await ana.page.locator("[data-action='claim']").isEnabled();
    assert(claimEnabled, "claim control not usable after recovery");
    const wsAfter = await wsSnapshot(ana);
    assert(wsAfter.live === 1, `ana has ${wsAfter.live} live streams after recovery`);
    // The watcher itself recovered: a trivial recompile after the failure produces a
    // terminal success event again (fail closed if it does not).
    const recoveryEvents = watcher.events.length;
    writeFileSync(src, `${original}\n// c8 recovery probe\n`);
    await waitFor(async () => {
      const ev = watcher.events.slice(recoveryEvents)
        .find((e) => ["redefined", "compile-ok-no-class-change"].includes(e.kind));
      return ev || false;
    }, { timeoutMs: 150000, intervalMs: 500 });
    return { pidBefore, readyDuringFailure: ready, failedEvent,
             subDuring, readyAfter, claimEnabled, wsAfter };
  });

  // ---- c9: bounded resources with REAL live counts.
  await record("c9", "bounded resources: live WebGL counts, PG memory, JVM heap, contexts, software GL", async () => {
    // Live WebGL resources from the renderer itself (CardScene counts allocations).
    const gl = await ana.page.evaluate(() => window.__dfGl ?? null);
    assert(gl !== null, "no WebGL resource counters exposed (renderer did not initialize?)");
    const liveGl = (gl.buffers ?? 0) + (gl.programs ?? 0);
    assert(gl.buffers === 2 && gl.programs === 1,
      `expected live 2 buffers + 1 program, got buffers=${gl.buffers} programs=${gl.programs}`);
    assert((gl.allocated ?? 0) - (gl.freed ?? 0) === liveGl,
      `WebGL allocation leak: allocated=${gl.allocated} freed=${gl.freed} live=${liveGl}`);

    const runFile = path.join(copyDir, "target/verification/pg.run");
    const runText = await readFile(runFile, "utf8");
    const containerId = runText.match(/ID=([0-9a-f]+)/)?.[1];
    assert(containerId, `pg run file lacks container id: ${runText}`);
    const mem = parseInt(execFileSync("docker",
      ["inspect", "-f", "{{.HostConfig.Memory}}", containerId], { encoding: "utf8" }).trim(), 10);
    assert(mem > 0 && mem <= 512 * 1024 * 1024, `PG container memory not bounded: ${mem}`);
    const cmdline = readFileSync(`/proc/${serverJvm.pid}/cmdline`, "utf8");
    assert(cmdline.includes("-Xmx512m"), `server JVM heap unbounded: ${cmdline}`);
    assert(contexts.length === 2, `expected exactly 2 browser contexts, got ${contexts.length}`);
    return { glLive: liveGl, glAllocated: gl.allocated, glFreed: gl.freed,
             pgMemoryBytes: mem, jvm: "-Xmx512m", contexts: contexts.length,
             glArgs: CHROME_ARGS.filter((a) => a.includes("swiftshader")) };
  });
}

// ------------------------------------------------------------------ cleanup

async function cleanup() {
  for (const c of contexts) {
    try { await c.ctx.close(); } catch {}
  }
  try { await browser?.close(); } catch {}
  try { watcher?.stop(); } catch {}
  try { viteProc?.kill("SIGTERM"); } catch {}
  try { sbtProc?.stdin.end(); sbtProc?.kill("SIGTERM"); } catch {}
  try { await serverJvm?.stop(); } catch {}
  try {
    execFileSync(path.join(copyDir, "tools/engine/pg-lifecycle.sh"), ["stop"],
      { cwd: copyDir, encoding: "utf8", timeout: 120000 });
  } catch (e) {
    log(`pg stop failed: ${e.message}`);
  }
  try { await rm(copyDir, { recursive: true, force: true }); } catch {}
  log("cleanup done (only run-owned resources touched)");
}

let finished = false;
async function finish() {
  if (finished) return;
  finished = true;
  const summary = {
    runId,
    generatedAt: new Date().toISOString(),
    checks,
    passed: checks.filter((c) => c.passed).length,
    failed: checks.filter((c) => !c.passed).length,
    skipped: 0, // fail-closed: a missing check is a failure, never a skip
  };
  writeFileSync(path.join(evidenceDir, "summary.json"), JSON.stringify(summary, null, 2));
  log(`summary: ${summary.passed} passed, ${summary.failed} failed, ${summary.skipped} skipped`);
  log(`evidence: ${evidenceDir}`);
}

// Robust teardown: cleanup MUST run exactly once however the process ends — normal
// completion, a caught fatal, SIGINT/SIGTERM, or an UNCAUGHT exception / unhandled
// rejection. The latter two bypass main().catch entirely; without these handlers a
// crash (e.g. the restart path) leaks the child JVM, sbt, vite, esbuild and the PG
// container. cleanupOnce is idempotent; finish is guarded against double-write.
let cleanupStarted = false;
async function cleanupOnce() {
  if (cleanupStarted) return;
  cleanupStarted = true;
  await cleanup();
}

process.on("SIGINT", () => { cleanupOnce().catch(() => {}).then(() => process.exit(130)); });
process.on("SIGTERM", () => { cleanupOnce().catch(() => {}).then(() => process.exit(143)); });
process.on("uncaughtException", (err) => {
  log(`uncaught exception (tearing down): ${err?.stack || err}`);
  checks.push({ id: "fatal", name: "uncaught exception", passed: false,
                evidence: null, error: String(err?.stack || err) });
  failures += 1;
  cleanupOnce().catch(() => {}).then(async () => { await finish(); process.exit(1); });
});
process.on("unhandledRejection", (reason) => {
  // Non-fatal: log and let bounded check timeouts decide. Exiting here could kill a
  // healthy run over a transient watcher hiccup; the main flow still cleans up.
  log(`unhandled rejection (run continues): ${reason?.stack || reason}`);
});

main()
  .catch(async (e) => {
    log(`fatal: ${e?.stack || e}`);
    checks.push({ id: "fatal", name: "harness error", passed: false,
                  evidence: null, error: String(e?.stack || e) });
    failures += 1;
  })
  .then(async () => {
    await cleanupOnce();
    await finish();
    process.exit(failures === 0 ? 0 : 1);
  });