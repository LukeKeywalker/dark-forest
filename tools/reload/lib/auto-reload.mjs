// Coordinated dev watcher for ./dev and ./verify reload (B-owned).
//
// ONE long-lived sbt session is driven through its stdin; this watcher owns WHEN it
// compiles. On any source change (browser/, wire/, core/, server/) it sends the single
// serialized sbt command line
//
//     browser/fastLinkJS; server/compile
//
// to that session (never a second sbt process, never an overlapping build) and waits
// for the session's own completion marker in its log. When — and only when — the
// compile SUCCEEDS, it diffs the server class directories against the last snapshot
// and drives the hot-swap agent automatically:
//
//   * changed loaded class  -> agent REDEFINE (method-body edits keep sockets open);
//   * STRUCTURAL/NOT_LOADED -> the supervisor's onStructural callback restarts the
//     child JVM (bounded); clients reconnect with fresh auth;
//   * failed compile        -> nothing is reloaded; the healthy app keeps running.
//
// Browser-side hot module replacement needs no agent: fastLinkJS rewrites
// browser/web/dist/main.js and the HMR boundary in web/main.js mounts the new module.
// A wire change recompiles both sides through the same serialized command, so the
// protocol is renegotiated on both ends.
//
// The watcher deliberately does NOT depend on any sbt alias or plugin (no devWatch,
// no sbt-revolver): the precise build hook it would prefer is requested in
// browser/contract.md §10, but the serialized-session design stands on its own.

import { watch, statSync } from "node:fs";
import { readdir, stat, readFile } from "node:fs/promises";
import path from "node:path";
import { redefine } from "./agent-rpc.mjs";

const DEBOUNCE_MS = 400; // (documented intent: rapid writes coalesce via the compiling flag)
const COMPILE_MARKER = "Total time:";
// ONE serialized sbt command line. sbt emits exactly ONE "Total time:" marker PER
// TASK in the `;` chain, so unambiguous end-of-command success evidence is
// COMPILE_TASKS markers (both tasks done); an [error] aborts the chain and is
// detected immediately rather than waiting for markers that will never come.
const COMPILE_COMMAND = "browser/fastLinkJS; server/compile";
const COMPILE_TASKS = 2;

export class CoordinatedWatcher {
  /**
   * @param opts.root            repo (or disposable copy) root
   * @param opts.sbtProc         the one long-lived sbt child (stdin writable, log tailed)
   * @param opts.sbtLogPath      path of the sbt session log
   * @param opts.classDirs       class directories to snapshot (server classes + any
   *                             project dependency classes dirs on the runtime classpath)
   * @param opts.agentSocket     run-owned Unix socket of the dev agent
   * @param opts.onStructural    async (detail) => void — restart the child JVM
   * @param opts.onEvent         async (event) => void — observability (evidence)
   */
  constructor({ root, sbtProc, sbtLogPath, classDirs, agentSocket, onStructural, onEvent }) {
    this.root = root;
    this.sbtProc = sbtProc;
    this.sbtLogPath = sbtLogPath;
    this.classDirs = classDirs;
    this.agentSocket = agentSocket;
    this.onStructural = onStructural;
    this.onEvent = onEvent ?? (() => {});
    this.watchers = [];
    this.events = [];
    this.snapshot = new Map(); // class rel-path -> "mtime:size"
    this.logOffset = 0;
    this.compiling = false;
    this.pendingChange = false;
    this.stopped = false;
    // Until start(): the INITIAL build only builds. No agent exists yet (server child
    // not started), so diffing/reloading during it would spam failing RPCs for every
    // class. start() arms reload actions and re-snapshots.
    this.armed = false;
  }

  async start() {
    await this.#snapshotClasses().then((fresh) => { this.snapshot = fresh; });
    // RE-CHECK stopped AFTER the await: stop() during the snapshot must never be
    // defeated by a LATE ARM (a watcher installed after stop() would fire forever
    // on a torn-down run).
    if (this.stopped) return;
    this.armed = true;
    const dirs = ["browser/src", "wire/src", "core/src", "server/src"]
      .map((d) => path.join(this.root, d))
      .filter((d) => existsSafe(d));
    for (const dir of dirs) {
      const w = watch(dir, { recursive: true }, () => this.#onChange());
      this.watchers.push(w);
    }
    // A stop() landing DURING the install loop must still close what was made.
    if (this.stopped) {
      for (const w of this.watchers) {
        try { w.close(); } catch {}
      }
      this.watchers = [];
    }
  }

  #onChange() {
    if (this.stopped) return;
    if (this.compiling) {
      this.pendingChange = true;
      return;
    }
    this.pendingChange = false;
    this.compileOnce().catch((e) => this.#event({ kind: "compile-driver-error", detail: String(e?.message || e) }));
  }

  /** Send ONE serialized sbt command line and wait for its completion marker.
   *  Public so the orchestrator can drive the INITIAL build through the same
   *  single sbt session (no overlapping builds, no second sbt process). */
  async compileOnce() {
    this.compiling = true;
    const before = await this.#logText().catch(() => "");
    // A stop() landing during the log read must prevent the LATE COMPILE WRITE:
    // never send a build command to a session that is being torn down.
    if (this.stopped) {
      this.compiling = false;
      return;
    }
    const baseline = countMarkers(before);
    try {
      this.sbtProc.stdin.write(`${COMPILE_COMMAND}\n`);
    } catch (e) {
      this.compiling = false;
      throw e;
    }
    const deadline = Date.now() + 600000; // bounded: a hung compile must not wedge dev forever
    let settled = false;
    let failed = false;
    let text = before;
    while (Date.now() < deadline && !settled) {
      await sleep(500);
      text = await this.#logText().catch(() => text);
      const fresh = text.slice(before.length);
      if (fresh.includes("[error]")) {
        // A task failed: sbt aborts the rest of the chain, so stop immediately.
        failed = true;
        settled = true;
      } else if (countMarkers(text) - baseline >= COMPILE_TASKS) {
        // Both tasks completed (one marker each) — unambiguous end of command.
        settled = true;
      }
    }
    // Keep compiling=true THROUGH the reload actions (redefine/restart) so a source
    // edit during them queues as pendingChange instead of starting an overlapping
    // compile; compiles stay strictly serialized against reload completion.
    try {
      if (this.stopped) {
        // Stopped mid-compile: NO late reload actions (redefine RPC, structural
        // restart) — the run is tearing down; the event is observability only.
        await this.#event({ kind: "compile-abandoned", detail: "stop landed mid-compile; no reload actions" });
      } else if (!settled) {
        await this.#event({ kind: "compile-timeout", detail: "no sbt completion sentinel within 600s" });
      } else if (failed) {
        // Failed compilation: the healthy app keeps running; nothing is reloaded.
        await this.#event({ kind: "compile-failed", detail: "sbt reported [error]; app untouched" });
      } else {
        await this.#afterSuccess();
      }
    } finally {
      this.compiling = false;
    }
    if (this.pendingChange && !this.stopped) {
      this.pendingChange = false;
      this.compileOnce().catch(() => {});
    }
  }

  async #afterSuccess() {
    const fresh = await this.#snapshotClasses();
    const changed = [];
    for (const [key, value] of fresh) {
      if (this.snapshot.get(key) !== value) changed.push(key);
    }
    const removed = [...this.snapshot.keys()].filter((k) => !fresh.has(k));
    this.snapshot = fresh;
    if (!this.armed) {
      // Initial build: snapshot updated, no reload actions (no agent/server yet).
      return;
    }
    if (changed.length === 0 && removed.length === 0) {
      await this.#event({ kind: "compile-ok-no-class-change", detail: "browser-only or no-op change" });
      return;
    }
    for (const key of changed) {
      const fqcn = keyToFqcn(key);
      if (!fqcn) continue;
      const result = await redefine(this.agentSocket, fqcn).catch((e) => ({
        ok: false, kind: "error", detail: String(e?.message || e),
      }));
      if (result.ok) {
        await this.#event({ kind: "redefined", detail: `${fqcn} (${result.detail})` });
      } else if (result.kind === "structural") {
        await this.#event({ kind: "structural", detail: `${fqcn}: ${result.detail}` });
        await this.onStructural(`${fqcn}: structural`);
        return; // one restart covers the whole change batch
      } else if (result.kind === "not_loaded") {
        // Not loaded in the running JVM: nothing stale in memory — the next load
        // picks up the fresh bytes from disk. No restart (would drop sockets needlessly).
        await this.#event({ kind: "skipped-not-loaded", detail: `${fqcn}: will load fresh on next use` });
      } else {
        await this.#event({ kind: "redefine-error", detail: `${fqcn}: ${result.detail}` });
      }
    }
    for (const key of removed) {
      // A removed class usually accompanies a structural edit; restart to be safe.
      await this.#event({ kind: "structural", detail: `class removed: ${key}` });
      await this.onStructural(`class removed: ${key}`);
      return;
    }
  }

  /** Snapshot class dirs: rel-path -> "mtimeMs:size" (bounded: metadata only). */
  async #snapshotClasses() {
    const fresh = new Map();
    for (const dir of this.classDirs) {
      const base = path.resolve(dir);
      try {
        await walkClasses(base, base, fresh);
      } catch {
        // Directory may not exist yet (pre-first-compile); treat as empty.
      }
    }
    return fresh;
  }

  async #event(event) {
    const entry = { at: new Date().toISOString(), ...event };
    this.events.push(entry);
    try { await this.onEvent(entry); } catch {}
  }

  async #logText() {
    try {
      const text = await readFile(this.sbtLogPath, "utf8");
      return text;
    } catch {
      return "";
    }
  }

  stop() {
    this.stopped = true;
    for (const w of this.watchers) {
      try { w.close(); } catch {}
    }
    this.watchers = [];
  }
}

function existsSafe(p) {
  try {
    return statSync(p).isDirectory();
  } catch {
    return false;
  }
}

function countMarkers(text) {
  let count = 0;
  let idx = 0;
  while ((idx = text.indexOf(COMPILE_MARKER, idx)) >= 0) {
    count += 1;
    idx += COMPILE_MARKER.length;
  }
  return count;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function walkClasses(base, dir, out) {
  const { readdir: rd, stat: st } = await import("node:fs/promises");
  const entries = await rd(dir);
  for (const name of entries) {
    const full = path.join(dir, name);
    const s = await st(full);
    if (s.isDirectory()) {
      await walkClasses(base, full, out);
    } else if (name.endsWith(".class")) {
      out.set(path.relative(base, full), `${s.mtimeMs}:${s.size}`);
    }
  }
}

/** "darkforest/server/Foo$.class" relative to a classes dir -> FQCN. */
function keyToFqcn(relPath) {
  const noExt = relPath.replace(/\.class$/, "");
  const fqcn = noExt.split(path.sep).join(".");
  return /^[A-Za-z_][A-Za-z0-9_$.]*$/.test(fqcn) ? fqcn : null;
}