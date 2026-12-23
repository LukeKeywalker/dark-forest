// ./dev orchestrator (B-owned): one coordinated session for human development.
//
//   ./dev  (bash wrapper pins the toolchain, starts the disposable PG fixture,
//           then runs this file; PG teardown happens in the wrapper's trap)
//
// What this starts, in order — with NO overlapping sbt processes:
//   1. the dev-only HotSwap agent jar (Java source mode + ToolProvider; no sbt),
//   2. ONE bounded `sbt export` of the server runtime classpath (finishes before the
//      session below starts),
//   3. the ONE long-lived sbt session: the initial `browser/fastLinkJS;
//      server/compile` runs through it, and the coordinated watcher (lib/auto-reload)
//      drives every later compile through the same session's stdin — serialized,
//      no alias/plugin dependency (an optional precise build hook is requested in
//      browser/contract.md §10, never required),
//   4. the server child JVM with the agent attached (run-owned Unix socket,
//      redefinition restricted to this run's class directories),
//   5. the locked Vite dev server (loopback; page/JS served by Vite for HMR; only
//      test-session/login/API/WS/health proxied — see tools/reload/vite.config.mjs).
//
// Reload behaviour while it runs (automatic, not manual):
//   - any source edit -> the watcher serializes `browser/fastLinkJS; server/compile`
//     through the one sbt session; on SUCCESS:
//       * browser bundle  -> the HMR boundary mounts the new module (anchors,
//         selection, pinned revision and pending ids restored; sockets reconnect);
//       * server classes  -> the agent redefines compatible method bodies (sockets
//         stay connected); STRUCTURAL/NOT_LOADED edits restart the child JVM
//         (bounded) and clients reconnect with fresh auth;
//   - failed compile -> nothing reloads; the healthy app keeps running.
//
// Synthetic-only: identities come from the seed (ana/ben/rae); no external Canvas;
// no public ports; agent access is a private Unix socket; logs stay under
// target/verification/ (gitignored).

import { spawn, execFileSync } from "node:child_process";
import { existsSync, mkdirSync, openSync, statSync } from "node:fs";
import { rm, readFile, appendFile } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { waitForHttp, freePort } from "./lib/wait.mjs";
import { ping } from "./lib/agent-rpc.mjs";
import { startServerJVM } from "./lib/server-jvm.mjs";
import { CoordinatedWatcher } from "./lib/auto-reload.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "..", "..");

const JAVA_BIN = process.env.DF_JAVA_BIN || "/usr/lib/jvm/java-21-openjdk-amd64/bin/java";
const SBT_BIN = process.env.DF_SBT_BIN ||
  path.join(process.env.HOME, ".sdkman/candidates/sbt/current/bin/sbt");

const stamp = new Date().toISOString().replace(/[-:]/g, "").replace(/\..+/, "");
const evidenceDir = path.join(root, "target/verification/reload-dev", stamp);
mkdirSync(evidenceDir, { recursive: true });
const logPath = path.join(evidenceDir, "session.log");
const agentJar = path.join(root, "tools/reload/agent/dist/dev-reload-agent.jar");
const agentSocket = path.join(evidenceDir, "agent.sock");
const pgEnvFile = path.join(root, "target/verification/pg.env");

function log(line) {
  const text = `[dev ${new Date().toISOString()}] ${line}`;
  console.log(text);
  appendFile(logPath, text + "\n").catch(() => {});
}

async function readPgEnv() {
  const text = await readFile(pgEnvFile, "utf8");
  const props = Object.fromEntries(text.split("\n")
    .map((l) => l.trim())
    .filter((l) => l && !l.startsWith("#") && l.includes("="))
    .map((l) => [l.slice(0, l.indexOf("=")).trim(), l.slice(l.indexOf("=") + 1).trim()]));
  for (const key of ["DF_PG_URL", "DF_PG_USER", "DF_PG_PASSWORD"]) {
    if (!props[key]) throw new Error(`${pgEnvFile} is missing ${key}; start ./dev via the wrapper (pg-lifecycle)`);
  }
  return props;
}

async function ensureAgentJar() {
  if (existsSync(agentJar)) return;
  log("building dev-only agent jar (Java source mode, ToolProvider)");
  await new Promise((resolve, reject) => {
    const child = spawn(JAVA_BIN, [path.join(root, "tools/reload/agent/AgentBoot.java"), agentJar],
      { cwd: root, stdio: "inherit" });
    child.on("exit", (code) => code === 0 ? resolve() : reject(new Error(`AgentBoot exit ${code}`)));
  });
}

/** ONE bounded sbt export of the server runtime classpath. Must FINISH before the
 *  watch session starts (no overlapping sbt processes). */
function exportClasspath() {
  log("exporting server runtime classpath (bounded sbt export; finishes before the session)");
  const out = execFileSync(SBT_BIN, ["-batch", "export server/runtime:fullClasspath"], {
    cwd: root,
    encoding: "utf8",
    timeout: 900000,
    env: { ...process.env, SBT_OPTS: process.env.SBT_OPTS || "-Xmx1536m -XX:ActiveProcessorCount=2" },
    maxBuffer: 64 * 1024 * 1024,
  });
  const lines = out.split("\n").map((l) => l.trim()).filter(Boolean);
  const cp = [...lines].reverse().find((l) => l.includes(".jar") || l.includes("/classes"));
  if (!cp) throw new Error("could not find the exported classpath in sbt output");
  return cp;
}

/** Class directories on the runtime classpath that exist on disk: the agent may
 *  redefine classes found ONLY there (private to this run). */
function classDirsFromClasspath(classpath) {
  return classpath.split(path.delimiter)
    .map((p) => p.trim())
    .filter((p) => p.length > 0 && p.startsWith("/") && existsSync(p) && statSync(p).isDirectory());
}

let viteProc = null;
let sbtProc = null;
let serverJvm = null;
let watcher = null;
let shuttingDown = false;

async function shutdown(code = 0) {
  if (shuttingDown) return;
  shuttingDown = true;
  try { watcher?.stop(); } catch {}
  try { viteProc?.kill("SIGTERM"); } catch {}
  try { sbtProc?.stdin.end(); sbtProc?.kill("SIGTERM"); } catch {}
  try { await serverJvm?.stop(); } catch {}
  try { await rm(agentSocket, { force: true }); } catch {}
  log("dev session stopped (PG fixture is stopped by the ./dev wrapper)");
  process.exit(code);
}

async function main() {
  const serverPort = Number(process.env.DF_SERVER_PORT || await freePort());
  const vitePort = Number(process.env.DF_VITE_PORT || await freePort());
  log(`server port ${serverPort}, vite port ${vitePort}, evidence ${evidenceDir}`);

  await ensureAgentJar();
  const pg = await readPgEnv();
  const classpath = exportClasspath();
  const allowedClassDirs = classDirsFromClasspath(classpath);
  log(`agent allowed class dirs: ${allowedClassDirs.length}`);

  // THE one sbt session (stdout/stderr to the run-owned log; stdin drives compiles).
  const sbtLogFd = openSync(path.join(evidenceDir, "sbt.log"), "a");
  sbtProc = spawn(SBT_BIN, [], {
    cwd: root,
    stdio: ["pipe", sbtLogFd, sbtLogFd],
    env: { ...process.env, SBT_OPTS: process.env.SBT_OPTS || "-Xmx1536m -XX:ActiveProcessorCount=2" },
  });
  const sbtLogPath = path.join(evidenceDir, "sbt.log");

  watcher = new CoordinatedWatcher({
    root,
    sbtProc,
    sbtLogPath,
    classDirs: allowedClassDirs,
    agentSocket,
    onStructural: async (detail) => {
      log(`structural change (${detail}); restarting child JVM (bounded)`);
      try {
        await serverJvm.restart("structural reload");
        log("child JVM restarted; clients reconnect with fresh auth");
      } catch (e) {
        log(`restart failed: ${e.message}`);
        await shutdown(1);
      }
    },
    onEvent: async (event) => log(`reload: ${event.kind} — ${event.detail}`),
  });

  // Initial build THROUGH the session (no separate sbt process, no overlap).
  log("initial build via the sbt session (browser/fastLinkJS; server/compile)");
  await watcher.compileOnce();
  await watcher.start(); // snapshot AFTER the initial build; begin watching sources
  log("coordinated watcher active (browser/src, wire/src, core/src, server/src)");

  serverJvm = startServerJVM({
    javaBin: JAVA_BIN,
    agentJar,
    socketFile: agentSocket,
    allowedClassDirs,
    classpath,
    logPath: path.join(evidenceDir, "server.log"),
    env: {
      DF_BIND_HOST: "127.0.0.1",
      DF_PORT: String(serverPort),
      DF_ASSET_ROOT: path.join(root, "browser/web"),
      DF_ALLOWED_HOSTS: "127.0.0.1,localhost",
      ...pg,
    },
    onUnexpectedExit: (code, signal) => {
      log(`server child exited unexpectedly (code=${code} signal=${signal}); restarting (bounded)`);
      serverJvm.restart("unexpected exit")
        .then(() => log("server JVM restarted"))
        .catch((e) => { log(`restart failed: ${e.message}`); shutdown(1); });
    },
  });
  await serverJvm.start();
  await waitForHttp(`http://127.0.0.1:${serverPort}/dark-forest/ready`, { timeoutMs: 90000 });
  log(`server JVM up (pid ${serverJvm.pid}); agent ready on private socket`);

  // Locked Vite dev shell: page + JS served by Vite (HMR); only the API surface
  // (test-session, login, stream/WS, live/ready health, ingest) is proxied.
  const viteBin = path.join(root, "tools/reload/node_modules/.bin/vite");
  const viteLogFd = openSync(path.join(evidenceDir, "vite.log"), "a");
  viteProc = spawn(viteBin, ["--config", path.join(root, "tools/reload/vite.config.mjs")], {
    cwd: root,
    stdio: ["ignore", viteLogFd, viteLogFd],
    env: { ...process.env, DF_SERVER_PORT: String(serverPort), DF_VITE_PORT: String(vitePort) },
  });
  await waitForHttp(`http://127.0.0.1:${vitePort}/`, { timeoutMs: 60000 });
  await ping(agentSocket);

  log(`dev shell: http://127.0.0.1:${vitePort}/ (login: /dark-forest/login -> HMR shell)`);
  log("synthetic identities: ana / ben (Read+Claim+Plant on oak), rae (Read). Ctrl-C stops everything.");

  process.on("SIGINT", () => shutdown(0));
  process.on("SIGTERM", () => shutdown(0));
  setInterval(() => {}, 1 << 30); // keep alive; compiles/reloads are event-driven
}

main().catch(async (e) => {
  log(`fatal: ${e.stack || e.message}`);
  await shutdown(1);
});