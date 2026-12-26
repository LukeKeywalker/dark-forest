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
//
// CHILD-LIFECYCLE GUARANTEES (run-owned children ONLY — never anything else):
//  - `alive` recognizes ACTUAL signal exits: a child killed by SIGTERM/SIGKILL
//    keeps exitCode === null, so `exitCode === null` alone is NOT aliveness
//    (the old getter falsely reported signal-dead children as alive).
//  - ONE centralized bounded TERM+KILL sequence ends any captured child,
//    followed by a CONFIRMED exit observation (exitCode OR signalCode set).
//    If the exit is NOT observed, stop()/restart() REJECT — never a silent
//    orphan, never a resolve-after-SIGKILL-without-waiting.
//  - Spawn after stop is FORBIDDEN (sticky `stopRequested` barrier, set
//    synchronously BEFORE any await): start()/restart() refuse, including a
//    PENDING concurrent restart path — no overlapping replacement child.
//  - Concurrent stop() callers share ONE in-flight stop promise (never a
//    repeated kill sequence on the same captured child).
// The `spawner` / `waitAgentReady` / `grace` seams exist ONLY so isolated
// pure fake-child tests can exercise these paths; the defaults preserve the
// original dev/harness behavior byte-for-byte.
//
// openSync/closeSync are synchronous; rm/appendFile are used as PROMISE APIs
// (await rm(...), appendFile(...).catch(...)) and MUST come from node:fs/promises.
// Importing the callback-based node:fs rm/appendFile and awaiting them without a
// callback crashes Node's internal rimraf ("callback is not a function").

import { spawn } from "node:child_process";
import { openSync, closeSync } from "node:fs";
import { rm, appendFile } from "node:fs/promises";
import { waitUntilAgentReady } from "./agent-rpc.mjs";
import { delay } from "./wait.mjs";

const MAX_RESTARTS_PER_WINDOW = 3;
const RESTART_WINDOW_MS = 60000;
const DEFAULT_TERM_GRACE_MS = 5000;
const DEFAULT_KILL_GRACE_MS = 5000;

// PURE signal-aware exit observation: a child has exited when EITHER exitCode
// OR signalCode is set. Both null => still running (or never started).
function hasExited(c) {
  return c !== null && c !== undefined && (c.exitCode !== null || c.signalCode !== null);
}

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
  // Injection seams for isolated PURE fake-child tests (defaults preserve the
  // original behavior; production callers never pass these).
  spawner = null,
  waitAgentReady = null,
  grace = {},
}) {
  const spawnChild = spawner ?? ((bin, args, opts) => spawn(bin, args, opts));
  const agentReady = waitAgentReady ?? ((socket) => waitUntilAgentReady(socket));
  const termMs = grace.termMs ?? DEFAULT_TERM_GRACE_MS;
  const killMs = grace.killMs ?? DEFAULT_KILL_GRACE_MS;
  // The heap bound this instance intends to spawn with (the -Xmx passed in
  // jvmArgs). heapEvidence compares the ACTUAL spawned child's spawnargs
  // against it — proving the real launch, not a caller-side constant.
  const intendedXmx = jvmArgs.find((a) => typeof a === "string" && a.startsWith("-Xmx")) ?? null;

  let child = null;
  let stoppedByUs = false;
  let stopRequested = false; // STICKY: no spawn after stop (incl. pending restart)
  let stopping = null;       // shared in-flight stop promise (one-shot)
  let restarts = [];
  // SERIALIZE captured-child transitions (restart/stop). Without this, two
  // concurrent restart() calls can BOTH pass terminateCapturedChild (same
  // captured child, both confirm) and spawn TWO JVMs — an overlap orphan.
  // The chain is FIFO and never breaks on a rejected transition; the
  // synchronous stopRequested barrier still blocks late spawns regardless.
  let transitionChain = Promise.resolve();
  function serializeTransition(fn) {
    const run = transitionChain.then(fn, fn);
    transitionChain = run.then(() => undefined, () => undefined);
    return run;
  }

  const baseArgs = [
    `-javaagent:${agentJar}`,
    ...jvmArgs,
    "-cp", classpath,
    mainClass,
  ];

  // TRUE aliveness: signal-aware (the old `exitCode === null` getter falsely
  // reported signal-killed children as alive). Run-owned child only.
  function childAlive() {
    return child !== null && !hasExited(child);
  }

  // CENTRALIZED bounded TERM+KILL with CONFIRMED exit on the CAPTURED child.
  // Recognizes actual signal exits (exitCode OR signalCode). Resolves TRUE
  // only when the exit was observed; FALSE when the child is still alive
  // after the bounded escalation — the caller then REJECTS (fail closed;
  // never a silent orphan, never a resolve-without-confirmation).
  async function terminateCapturedChild(c) {
    if (c === null || c === undefined) return true; // nothing captured
    if (hasExited(c)) return true;                  // already exited (any reason)
    let onExit;
    const exited = new Promise((resolve) => { onExit = resolve; });
    try { c.once("exit", onExit); } catch {}
    try { c.kill("SIGTERM"); } catch {}
    const termClean = await Promise.race([exited.then(() => true), delay(termMs).then(() => false)]);
    if (termClean) return hasExited(c);
    try { c.kill("SIGKILL"); } catch {}
    const killClean = await Promise.race([exited.then(() => true), delay(killMs).then(() => false)]);
    return hasExited(c);
  }

  function spawnOnce() {
    // FORBID spawn after stop — including a PENDING concurrent restart path:
    // stopRequested is set SYNCHRONOUSLY by stop() before any await, so a
    // restart that was already in flight can never spawn an overlapping
    // replacement over a stopped run.
    if (stopRequested) {
      throw new Error("server JVM: spawn after stop is forbidden (run-owned child lifecycle)");
    }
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
    child = spawnChild(javaBin, baseArgs, {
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
    await agentReady(socketFile);
    return child.pid;
  }

  async function restart(reason) {
    // The WHOLE transition is serialized: concurrent restarts run FIFO, so
    // only one transition ever holds/terminates/spawns the captured child.
    return serializeTransition(async () => {
      // FORBID after an explicit stop (sticky barrier), even mid-pending.
      if (stopRequested) {
        throw new Error(`server JVM: restart after stop is forbidden (${reason})`);
      }
      const now = Date.now();
      restarts = restarts.filter((t) => now - t < RESTART_WINDOW_MS);
      if (restarts.length >= MAX_RESTARTS_PER_WINDOW) {
        throw new Error(`server JVM restart budget exhausted (${reason}); aborting instead of looping`);
      }
      restarts.push(now);
      stoppedByUs = true;
      // Bounded TERM+KILL with CONFIRMED exit on the captured child; REJECT if
      // the exit was not observed — never spawn an overlapping replacement.
      const confirmed = await terminateCapturedChild(child);
      if (!confirmed) {
        throw new Error(`server JVM: previous child did not exit after bounded TERM+KILL (${reason}); ` +
          "refusing to spawn an overlapping replacement");
      }
      await rm(socketFile, { force: true });
      spawnOnce(); // re-checks stopRequested (a concurrent stop may have landed)
      await agentReady(socketFile);
      if (logPath) {
        await appendFile(logPath, `\n[server-jvm] restarted: ${reason}\n`).catch(() => {});
      }
      return child.pid;
    });
  }

  async function stop() {
    // SYNCHRONOUS sticky barrier: from this instant NO spawn may happen
    // (including a pending concurrent restart path) — set BEFORE any await
    // and OUTSIDE the serialized chain so it blocks late spawns regardless
    // of transition ordering.
    stopRequested = true;
    // ONE shared in-flight stop per instance (never a repeated kill
    // sequence); the terminate itself is serialized with restarts.
    if (stopping !== null) return stopping;
    stopping = serializeTransition(async () => {
      stoppedByUs = true;
      const confirmed = await terminateCapturedChild(child);
      if (!confirmed) {
        throw new Error("server JVM: child did not exit after bounded TERM+KILL — " +
          "run-owned child lifecycle FAILED CLOSED");
      }
    });
    return stopping;
  }

  return {
    start,
    restart,
    stop,
    get pid() { return child?.pid ?? null; },
    get alive() { return childAlive(); },
    // BOUNDED OWNED-CHILD heap evidence: reads the ACTUAL ChildProcess.spawnargs
    // (what Node really passed to spawn) — NEVER a raw /proc/<pid>/cmdline.
    // Exposes only the heap-bound verdict, the pid and liveness; the command
    // line and environment are never read, returned or printed.
    get heapEvidence() {
      if (child === null) return null;
      const sa = Array.isArray(child.spawnargs) ? child.spawnargs : [];
      const xmx = sa.filter((a) => typeof a === "string" && a.startsWith("-Xmx"));
      return {
        pid: child.pid ?? null,
        xmxCount: xmx.length,
        heapBoundOk: xmx.length === 1 && xmx[0] === intendedXmx,
        active: !hasExited(child),
      };
    },
  };
}
