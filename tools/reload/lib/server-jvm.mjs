// Dev server child-JVM lifecycle for ./dev and ./verify reload (B-owned).
//
// One child JVM runs darkforest.server.Main with the dev-only HotSwap agent attached.
// The supervisor (dev.mjs / harness.mjs) decides WHEN to restart:
//   - a STRUCTURAL redefine result  -> restart (new methods/fields cannot hot-swap);
//   - an unexpected child exit      -> restart, bounded (max 3 within 60s, then abort);
//   - a failed compilation          -> NO restart: the healthy child keeps running on
//     its loaded classes (rewrite plan §2: "failed compilation must leave healthy app
//     running").
// All child logs go to the run-owned evidence/log path, never to the repo sources.

import { spawn } from "node:child_process";
// openSync/closeSync are synchronous; rm/appendFile are used as PROMISE APIs
// (await rm(...), appendFile(...).catch(...)) and MUST come from node:fs/promises.
// Importing the callback-based node:fs rm/appendFile and awaiting them without a
// callback crashes Node's internal rimraf ("callback is not a function").
import { openSync, closeSync } from "node:fs";
import { rm, appendFile } from "node:fs/promises";
import { waitUntilAgentReady } from "./agent-rpc.mjs";

const MAX_RESTARTS_PER_WINDOW = 3;
const RESTART_WINDOW_MS = 60000;

export function startServerJVM({
  javaBin,
  agentJar,
  socketFile,
  allowedClassDirs,
  classpath,
  env = {},
  jvmArgs = ["-Xmx512m", "-XX:ActiveProcessorCount=2"],
  logPath,
  mainClass = "darkforest.server.Main",
  onUnexpectedExit = null,
}) {
  let child = null;
  let stoppedByUs = false;
  let restarts = [];

  const baseArgs = [
    `-javaagent:${agentJar}`,
    ...jvmArgs,
    "-cp", classpath,
    mainClass,
  ];

  function spawnOnce() {
    stoppedByUs = false;
    // Child logs go to the run-owned log path via a real fd (never to the repo).
    let logFd = "ignore";
    if (logPath) {
      try {
        logFd = openSync(logPath, "a");
      } catch {
        logFd = "ignore";
      }
    }
    child = spawn(javaBin, baseArgs, {
      env: {
        ...process.env,
        DF_AGENT_SOCKET: socketFile,
        DF_AGENT_ALLOWED_CLASSES: allowedClassDirs.join(":"),
        ...env,
      },
      stdio: ["ignore", logFd, logFd],
      detached: false,
    });
    if (logPath && logFd !== "ignore") {
      child.on("exit", () => { try { closeSync(logFd); } catch {} });
    }
    child.on("exit", (code, signal) => {
      if (stoppedByUs) return;
      if (logPath) {
        appendFile(logPath, `\n[server-jvm] child exited code=${code} signal=${signal}\n`).catch(() => {});
      }
      if (onUnexpectedExit) onUnexpectedExit(code, signal);
    });
    return child;
  }

  async function start() {
    spawnOnce();
    await waitUntilAgentReady(socketFile);
    return child.pid;
  }

  async function restart(reason) {
    const now = Date.now();
    restarts = restarts.filter((t) => now - t < RESTART_WINDOW_MS);
    if (restarts.length >= MAX_RESTARTS_PER_WINDOW) {
      throw new Error(`server JVM restart budget exhausted (${reason}); aborting instead of looping`);
    }
    restarts.push(now);
    stoppedByUs = true;
    if (child && child.exitCode === null) {
      child.kill("SIGTERM");
      await new Promise((resolve) => {
        const t = setTimeout(() => { try { child?.kill("SIGKILL"); } catch {} resolve(); }, 5000);
        child.once("exit", () => { clearTimeout(t); resolve(); });
      });
    }
    await rm(socketFile, { force: true });
    spawnOnce();
    await waitUntilAgentReady(socketFile);
    if (logPath) {
      await appendFile(logPath, `\n[server-jvm] restarted: ${reason}\n`).catch(() => {});
    }
    return child.pid;
  }

  async function stop() {
    stoppedByUs = true;
    if (child && child.exitCode === null) {
      child.kill("SIGTERM");
      await new Promise((resolve) => {
        const t = setTimeout(() => { try { child?.kill("SIGKILL"); } catch {} resolve(); }, 5000);
        child.once("exit", () => { clearTimeout(t); resolve(); });
      });
    }
  }

  return {
    start,
    restart,
    stop,
    get pid() { return child?.pid ?? null; },
    get alive() { return child !== null && child.exitCode === null; },
  };
}