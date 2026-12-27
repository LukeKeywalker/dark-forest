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
// Checks (any missing check FAILS the run; SKIPS ARE IMPOSSIBLE: record() rejects
// skipped evidence, and finish() reconciles the c1..c10 inventory exactly once each):
//   c1  ONE active server stream + ONE active M2 window subscription per tab
//       (m2:-prefixed hello negotiated via m2.supported; real m2.watch/opened/ready
//       wire frames; NO legacy M1 subscription); login/health routes match C's API
//   c2  label-change HMR (the quoted BUTTON label in the ACTUAL Claim
//       button source M7ClaimControls.scala — not a doc comment) mounts the new
//       module in BOTH tabs without navigation; fresh M2 readiness after the remount
//   c3  selection anchor + EXACT pinned observed revision (7) survive the remount
//   c4  ana claims conv-oak-target while ben's ONE genuine outgoing claim is
//       held outbound UNMODIFIED (never sent/counted until released): exact
//       scoped revision 8 + owner ana, badge propagated to ben
//   c5  ben's released stale claim (pinned 7) genuinely conflicts pinned at 7;
//       the newer badge is never overwritten; then the REAL restore flow
//       (ana explicit Refresh + Release rev 8->9) leaves BOTH tabs free/9
//       with a valid visible enabled Claim
//   c6  server decision method BODY change automatically hot-swapped with sockets
//       active: the SAME WebSocket connections and the SAME M2 window subscription
//       survive; the new body is observable in the browser (refusal frame + close),
//       and ben's reconnect shows fresh M2 readiness; no server logs are read
//   c7  structural change: a GENUINE outbound claim (ben, exact free pin 9)
//       held while ana wins at EXACTLY 10, released unmodified; its ack is
//       held in flight and lost only to the restart — an OUTSTANDING command
//       issued BEFORE the restart loses only its ack (one incoming result
//       frame held in flight), the child JVM restarts
//       automatically, M2 window generations advance on reconnect, and the command
//       settles via lookupReceipt after reconnect — with wire evidence, no blind
//       replay, and the exact pins preserved
//   c8  failed compilation: ready stays 200 with the active M2 window subscription;
//       real recovery, then the REAL restore flow (ana Refresh + Release
//       rev 10 -> 11) leaves both tabs free/11 with valid visible enabled Claim
//   c9  bounded resources with REAL counts: M2 renderer GL allocated/freed and exact
//       live counts (5 buffers + 5 programs incl dots background + 1 atlas,
//       shaders netted), NO leaked M1
//       scene, PG container memory, JVM heap, browser contexts, software GL
//   c10 progressive surface: per-tab single active window slot with strictly
//       increasing generations, bounded probes, selection pin/anchor across HMR,
//       M2 GL accounting and M1 GL release
//
// Evidence lands under target/verification/reload/<run-id>/ (gitignored); cleanup
// touches only run-owned resources via the validated pg lifecycle.

import { spawn, execFileSync } from "node:child_process";
import { createRequire } from "node:module";
import { mkdtempSync, existsSync, mkdirSync, readFileSync, writeFileSync, openSync, readSync, rmSync, symlinkSync, statSync, realpathSync, appendFileSync } from "node:fs";
import { rm, appendFile } from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import { fileURLToPath } from "node:url";
import { waitFor, waitForHttp, freePort, delay } from "./lib/wait.mjs";
import { ping } from "./lib/agent-rpc.mjs";
import { startServerJVM } from "./lib/server-jvm.mjs";
import { CoordinatedWatcher } from "./lib/auto-reload.mjs";
import { createReloadPgGuard, copyRemovalAllowed } from "./lifecycle-guard.mjs";

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "..", "..");

const JAVA_BIN = process.env.DF_JAVA_BIN || "/usr/lib/jvm/java-21-openjdk-amd64/bin/java";
// The run-OWNED server JVM launch contract. The heap bound is part of the
// harness's own launch args (passed explicitly to the pinned server-jvm.mjs,
// which spawns the child with exactly these). c9's heap evidence is this owned
// contract — never a raw /proc/<pid>/cmdline read.
const SERVER_JVM_ARGS = ["-Xmx512m", "-XX:ActiveProcessorCount=2"];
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
// Runtime-owned state — assigned ONLY by startRuntime() under the explicit
// direct-invocation gate. The IMPORTED path stays side-effect-free: no temp
// copy allocation, no real pg guard, no FS lifecycle callback, no evidence IO
// and no runtime signal handlers on import. Pure/mock tests exercise the
// exported helpers with inert (null) runtime state — never real-tree IO.
let copyDir = null;
// Fail-closed ONE-SHOT PG lifecycle guard (tools/reload/lifecycle-guard.mjs; JS
// port of the tools/engine/pg-guard.sh semantics — that shared helper is never
// modified). Refuses the ORIGINAL tree's tracking (incl. dangling symlinks)
// under the original build lock BEFORE any reload work; refuses pre-existing
// COPY tracking before start; arms ONLY on a successful start with validated
// exact regular non-symlink default-profile tracking; performs a SINGLE
// bounded lifecycle stop for the verified OWNED copy fixture. It NEVER runs
// Docker directly, NEVER deletes/clears pointers, NEVER adopts or replaces
// state, and NEVER echoes identity values or error bodies (safe paths + states
// only). The original build flock (held by tools/reload/run for the WHOLE
// wrapper) covers this guard; NO nested locks are taken inside the copy.
// Created ONLY by startRuntime() (direct invocation) — tied to the run-owned
// temp copy, never to a real-tree FS lifecycle on the imported path.
let pgGuard = null;
let agentJar = null;
let DIST_BUNDLE = null;
const serverLog = path.join(evidenceDir, "server.log");
const agentSocket = path.join(evidenceDir, "agent.sock");

const checks = [];
let failures = 0;

// Evidence writing is enabled ONLY by startRuntime() under the direct-
// invocation gate. On the imported path (pure/mock tests) log() performs NO
// real-tree IO. The append is SYNCHRONOUS: a write failure is a caught
// synchronous throw — never an un-awaited fs/promises rejection that could
// feed the unhandledRejection handler and recurse (the old try/catch around
// the promise did NOT catch async rejections). Fail closed: a failed evidence
// write is reported once to stderr — no recursion, no IO retry.
let evidenceEnabled = false;
let evidenceWriteFailures = 0;
// STICKY evidence-write failure: increments `failures` so the run exits
// NONZERO — a failed evidence write can NEVER yield exit 0. Report is
// console-only and NEVER routes through log() (log() itself writes evidence;
// that would be rejection/log recursion). Synchronous => caught => no async
// rejection can feed the unhandledRejection handler.
function noteEvidenceWriteFailure(fileName, e) {
  evidenceWriteFailures += 1;
  failures += 1;
  console.error(`[reload] ${fileName} write failed (${safeErrorSummary(e)}) — evidence ` +
    `incomplete; run will FAIL (sticky)`);
}
function log(line) {
  const text = `[reload ${new Date().toISOString()}] ${line}`;
  console.log(text);
  if (!evidenceEnabled) return;
  try {
    appendFileSync(path.join(evidenceDir, "session.log"), text + "\n");
  } catch (e) {
    noteEvidenceWriteFailure("session.log", e);
  }
}

async function record(id, name, fn, diagProvider = null) {
  log(`check ${id}: ${name} ...`);
  const entry = { id, name, passed: false, evidence: null, error: null };
  try {
    entry.evidence = await fn();
    // A skipped check is NEVER a pass: a missing prerequisite must throw inside
    // fn() and fail the run. This is a belt-and-braces guard against a future
    // check returning {skipped: true} and being counted as success.
    if (entry.evidence !== null && typeof entry.evidence === "object"
        && entry.evidence.skipped === true) {
      throw new Error(`${id}: skipped evidence is forbidden — enforce the prerequisite`);
    }
    entry.passed = true;
    log(`check ${id}: PASS`);
  } catch (e) {
    // SAFE bounded reason only — no raw stack, no execFileSync stderr/stdout
    // body in evidence or logs (coordinator directive).
    entry.error = safeErrorSummary(e);
    // c7/c8 bounded SAFE diagnostic fallback (harness-owned closure): the check
    // supplies a provider (4th arg) — c7 re-reads the LIVE ws snapshot through
    // the SAME pure numeric/boolean allowlist (c7SafeDiagnostic), c8 returns a
    // structural stage/boolean/count allowlist — so a diagnostic is captured
    // EVEN for early assertion failures (not just proof
    // failures). Bounded (timeout), read-only (no mutation), best-effort (null
    // on any failure — never fails the run). We NEVER read error.c7Diagnostic,
    // NEVER persist arbitrary objects / raw IDs — only the allowlisted snapshot.
    // The pass/fail logic is UNCHANGED.
    if (typeof diagProvider === "function") {
      try {
        const diag = await withBound("c7 diagnostic fallback", diagProvider(), 6000);
        if (diag !== null && typeof diag === "object" && !Array.isArray(diag)) {
          entry.diagnostic = diag;
        }
      } catch { /* diagnostic is best-effort; never fail the run on it */ }
    }
    failures += 1;
    log(`check ${id}: FAIL — ${safeErrorSummary(e)}`);
  }
  checks.push(entry);
  // Synchronous + gated: no un-awaited fs/promises rejection (recursion-proof),
  // no real-tree IO on the imported path; fail closed with a one-line stderr
  // report (never a silent swallow, never a recursive handler feed).
  if (evidenceEnabled) {
    try {
      appendFileSync(path.join(evidenceDir, "evidence.jsonl"), JSON.stringify(entry) + "\n");
    } catch (e) {
      noteEvidenceWriteFailure("evidence.jsonl", e);
    }
  }
}

// Assertion errors are tagged so evidence/logging can keep the BOUNDED
// harness-authored reason, while foreign errors (execFileSync stderr bodies,
// raw stacks) are reduced to a safe code/name summary — no raw exposure.
function assert(cond, msg) {
  if (!cond) {
    const e = new Error(msg);
    e.harnessAssert = true;
    throw e;
  }
}

// SAFE bounded error summary — never a raw stack, never an execFileSync
// stderr/stdout body, never credentials (coordinator directive). Harness-
// authored assertion messages are bounded reasons and are kept; foreign
// errors reduce to name/code only.
function safeErrorSummary(e) {
  if (e && e.harnessAssert === true && typeof e.message === "string") {
    return e.message.slice(0, 500);
  }
  const code = (e && typeof e.code === "string") ? e.code : null;
  const name = (e && typeof e.name === "string") ? e.name : null;
  return [name ?? "error", code ? `(${code})` : null].filter(Boolean).join(" ");
}

// NO new child may spawn once teardown has started (an interrupted/unhandled
// flow must never overlap or orphan children). Set SYNCHRONOUSLY by
// cleanupOnce before cleanup runs.
let teardownStarted = false;
function assertNotTearingDown(what) {
  if (teardownStarted) {
    throw new Error(`teardown already started — refusing to ${what}`);
  }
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
  // Include names are BARE (not './'-prefixed), so archived members are
  // 'tools/...' and 'verification/...'. The stainless excludes MUST match those
  // member names — a './'-prefixed pattern never matches them and would leak the
  // fetched tooling / unrelated targets into the reload copy.
  "tools/engine/stainless-dist", "verification/stainless",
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
  // Fail closed if a private path slipped into the copy (top-level) OR a
  // fetched-tooling target nested under an included dir leaked in.
  for (const forbidden of ["state", ".env", "darkforest", "tests"]) {
    assert(!existsSync(path.join(copyDir, forbidden)), `copy must not contain ${forbidden}/`);
  }
  for (const nested of ["tools/engine/stainless-dist", "verification/stainless"]) {
    assert(!existsSync(path.join(copyDir, nested)), `copy must not contain nested ${nested}/`);
  }
  log(`copy ready at ${copyDir}`);
}

// The ONLY pg.env helper keys the pinned read will accept (pg-lifecycle.sh
// writes exactly these six). Any other key in pg.env is rejected — no arbitrary
// env passthrough. The password VALUE is never logged/echoed.
const PG_ENV_HELPER_KEYS = ["DF_PG_URL", "DF_PG_HOST", "DF_PG_PORT", "DF_PG_USER", "DF_PG_PASSWORD", "DF_PG_DB"];
const PG_ENV_MAX_BYTES = 64 * 1024;
// Read the copy's pg.env through the guard's IDENTITY-CHECKED pinned descriptor.
// The original readPgEnv reopened the PATH long after the guard armed (the
// classpath export / sbt / watcher run in between) — racing a possible
// replacement. This instead asks the guard to re-verify the held dir/pg.run/
// pg.env pins IMMEDIATELY and supplies the held env fd to a bounded synchronous
// callback, which reads it via position 0. The guard never reads or logs the
// contents; THIS callback parses + whitelists. Fail closed on any deviation
// (replacement, missing pin, unexpected key, missing required key).
function readPgEnvPinned(pgGuard) {
  const read = pgGuard.withOwnedEnvDescriptor((fd) => {
    const parts = [];
    let pos = 0;
    for (;;) {
      if (pos > PG_ENV_MAX_BYTES) throw Object.assign(new Error("pg.env exceeds bound"), { safeCode: "pgenv_over_bound" });
      const buf = Buffer.alloc(4096);
      const n = readSync(fd, buf, 0, 4096, pos);
      if (n === 0) break;
      parts.push(buf.subarray(0, n));
      pos += n;
    }
    const text = Buffer.concat(parts).toString("utf8");
    const props = {};
    for (const raw of text.split("\n")) {
      const t = raw.trim();
      if (t === "") continue; // blank line (e.g. the trailing newline) — not malformed
      // Malformed line: anything that is not exactly KEY=VALUE. write_env emits
      // only clean KEY=VALUE lines; a comment/garbage line is REJECTED, never
      // silently skipped.
      const eq = t.indexOf("=");
      if (eq <= 0) throw Object.assign(new Error("pg.env malformed line (rejected): expected KEY=VALUE"), { safeCode: "pgenv_malformed_line" });
      const k = t.slice(0, eq).trim();
      const v = t.slice(eq + 1).trim();
      if (!PG_ENV_HELPER_KEYS.includes(k)) {
        throw Object.assign(new Error("pg.env contains a non-helper key (rejected)"), { safeCode: "pgenv_non_helper_key" });
      }
      if (Object.prototype.hasOwnProperty.call(props, k)) {
        throw Object.assign(new Error("pg.env duplicate key (rejected)"), { safeCode: "pgenv_duplicate_key" });
      }
      props[k] = v;
    }
    // ALL six helper keys required, each present and NONEMPTY.
    for (const key of PG_ENV_HELPER_KEYS) {
      if (!Object.prototype.hasOwnProperty.call(props, key) || props[key] === "") {
        throw Object.assign(new Error(`pg.env missing or empty required helper key ${key} (rejected)`), { safeCode: "pgenv_missing_key" });
      }
    }
    // Loopback + EXACT URL/port/DB consistency (pg-lifecycle.sh write_env shape):
    // host is 127.0.0.1, port is a valid number, db is a simple identifier, and
    // the URL is exactly jdbc:postgresql://127.0.0.1:<port>/<db>. Error messages
    // name the KEY only — never a value — so nothing secret is ever surfaced.
    if (props.DF_PG_HOST !== "127.0.0.1") {
      throw Object.assign(new Error("pg.env DF_PG_HOST is not the loopback 127.0.0.1 (rejected)"), { safeCode: "pgenv_bad_host" });
    }
    const port = props.DF_PG_PORT;
    if (!/^\d+$/.test(port) || Number(port) < 1 || Number(port) > 65535) {
      throw Object.assign(new Error("pg.env DF_PG_PORT is not a valid port (rejected)"), { safeCode: "pgenv_bad_port" });
    }
    const db = props.DF_PG_DB;
    if (!/^[A-Za-z0-9_]+$/.test(db)) {
      throw Object.assign(new Error("pg.env DF_PG_DB is not a simple identifier (rejected)"), { safeCode: "pgenv_bad_db" });
    }
    if (props.DF_PG_URL !== `jdbc:postgresql://127.0.0.1:${port}/${db}`) {
      throw Object.assign(new Error("pg.env DF_PG_URL does not match the loopback host/port/db (rejected)"), { safeCode: "pgenv_url_mismatch" });
    }
    return props;
  });
  assert(read.ok, `pg env pinned read refused (identity-checked held descriptor): ${read.reason}`);
  return read.result;
}

function classDirsFromClasspath(classpath) {
  return classpath.split(path.delimiter)
    .map((p) => p.trim())
    .filter((p) => p.length > 0 && p.startsWith("/") && existsSync(p) && statSync(p).isDirectory());
}

// ------------------------------------------------------------------ wire instrumentation

/**
 * Init-script WebSocket wrapper (runs before the app's module scripts):
 *  - counts opens/closes and Watch sends; records BOUNDED PARSED command/lookup
 *    metadata (commandId + intent key/target/rev) — raw frames are NEVER stored;
 *  - counts received server frames by type and records BOUNDED PARSED
 *    result/receipt metadata (commandId, outcome, observed.owner/rev ONLY —
 *    never inputHash, never raw frames, never hashes or tokens);
 *  - records the subId from each server Opened frame;
 *  - m2 watch/opened/ready events carry ONE shared monotonic ordinal so
 *    cross-array epoch/order is provable (three separate arrays alone are not);
 *  - when delayResult is armed, holds the FIRST incoming result frame in flight for
 *    delayMs and delivers it only if the socket is still open (so a restart LOSES the
 *    ack deterministically via the close guard — never a manufactured drop).
 *  - when holdOutbound is armed, the FIRST outbound claimConversation frame is held
 *    UNTOUCHED (never sent, never counted) until release() sends the EXACT original
 *    bytes exactly once with the real send accounting (the genuine-conflict races of
 *    c4/c5 + c7); a hold still pending at a native close is counted as
 *    fail-closed evidence (heldOutboundClose) — never a silent send.
 * Pure observation + the one bounded ack delay + the one bounded outbound
 * hold; nothing else is altered. No URL,
 * error, or close-reason dumps anywhere: bounded numeric counters and parsed
 * metadata only.
 */
const WS_WRAPPER = `(() => {
  // ONE shared monotonic ordinal across ALL recorded events (m2 watch/opened/
  // ready AND command/result/close/lookup/receipt): separate arrays alone
  // cannot prove cross-array epoch/order, so every recorded event carries its
  // global position. Bounded: only ordinals + small parsed metadata.
  let m2Ord = 0;
  // Bounded cap for the close-event log: >> any plausible run's app-socket
  // count (HMR remounts + restarts), so the ordering proof is never truncated.
  const CLOSE_EVENT_CAP = 256;
  // Bounded cap for the per-conn ATTEMPT records: >> any plausible run's
  // per-tab app-socket count (HMR remounts + restarts + reconnect attempts),
  // so the constructor evidence is never truncated. Overflow sets a flag the
  // c7 proof FAILS on — records are NEVER silently dropped.
  const CONN_ATTEMPT_CAP = 64;
  const stats = {
    opens: 0, upgrades: 0, errors: 0, closes: 0, helloSends: 0,
    // Capability evidence as a BOUNDED BOOLEAN only — the random client id
    // token itself is never stored. helloVersion/welcomeVersion: the ACTUAL
    // top-level WireCodec version field 'v' (Protocol.Version = 1) as a bounded
    // safe integer ONLY.
    helloM2Prefix: false, helloVersion: null,
    watchSends: 0,
    // BOUNDED PARSED command metadata ONLY (WireCodec command shape:
    // commandId + intent{key, conversationId, observedRev}). Raw command and
    // lookupReceipt frames are NEVER stored.
    commandMeta: [], lookupMeta: [],
    welcomeFrames: 0, welcomeVersion: null, openedFrameCount: 0, resultFrames: 0, receiptFrames: 0,
    receiptIds: [], refuseFrames: 0, readyFrames: 0,
    // Bounded numeric close evidence only — no URL/error/reason dumps.
    lastOpenedSubId: null, lastCloseCode: null, delayResult: false, delayed: 0, delayMs: 60000,
    // M7 genuine-conflict OUTBOUND hold (c4/c5 + c7 races): arm BEFORE the
    // click; the FIRST claimConversation frame is held UNTOUCHED (never
    // sent, never counted) until release() sends the EXACT original bytes
    // once with the real send accounting. Fail closed on timeout/socket
    // close: a hold still pending at a native close is counted here.
    holdOutbound: false, heldOutbound: null,
    heldOutboundCount: 0, heldOutboundReleased: 0, heldOutboundClose: 0,
    heldOutboundMeta: null,
    // BOUNDED per-socket connection ordinals + close events on the SHARED
    // monotonic ordinal (numeric code only): c7 proves WHICH socket carried the
    // command/held result and the ACTUAL close + single close-guard loss.
    connSeq: 0, closeEvents: [],
    // BOUNDED per-conn ATTEMPT records — the constructor evidence, kept
    // uninterrupted. connOrd counts CONSTRUCTOR ATTEMPTS (stats.opens bumps on
    // CREATION), NOT native upgrades: a gap in connOrd does NOT imply any
    // upgrade happened. Each record carries the creation ordinal, the EXACT
    // native-open ordinal + sequential upgrade index, errors, close ordinal/
    // code, the correlated pending-drop ordinal + command id, inbound/outbound
    // frame counts, Hello/Welcome markers, and the ACTUAL live state.
    connAttempts: [], connAttemptOverflow: false, upgradeSeq: 0,
    // The held ack's ONE loss path: the close guard below. Counted, never faked.
    droppedByCloseGuard: 0,
    // BOUNDED PARSED result/receipt metadata ONLY: commandId, outcome,
    // observed.owner/rev. inputHash and raw frames are NEVER stored. 'delivered'
    // flips true ONLY when a frame actually reaches the app handler.
    resultMeta: [], receiptMeta: [],
    // M2 progressive family (browser/m2-contract.md): ACTUAL frame accounting,
    // not just counters — the window subscription identity and its generations
    // are tracked so c10 can assert ONE active window slot per tab.
    m2Supported: 0, m2WatchSends: 0, m2AppliedSends: 0, m2HistorySends: 0,
    m2ResolveSends: 0, m2UnwatchSends: 0, m2Opened: 0, m2Ready: 0, m2Reset: 0,
    m2AnchorLost: 0, m2HistoryPage: 0, m2ResolveResults: 0,
    m2WindowSubIds: [], m2WindowGens: [], m2LastWindowSubId: null, m2LastOpenedSubId: null,
    // ORDERED Watch/Open/Ready subId+generation metadata with the SHARED
    // monotonic ordinal: c7 proves a FRESH same-sub advanced reconnect; c2/c10
    // correlate each HMR checkpoint to the ACTUAL DOM. HMR subIds can change;
    // the UiState-persisted tab generation strictly advances. Both tabs.
    m2WatchEvents: [], m2OpenedEvents: [], m2ReadyEvents: [],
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
    // A BOUNDED connection ordinal for THIS app socket: every event observed
    // on it (command/result/close/lookup/receipt) carries it, so c7 can prove
    // WHICH socket a frame came from (old vs replacement).
    const connOrd = (stats.connSeq += 1);
    // BOUNDED per-conn ATTEMPT record — the constructor evidence. connOrd is
    // the constructor attempt id (creation order); createdOrd is its position
    // on the shared monotonic ordinal. Native open/error/close, frame counts,
    // Hello/Welcome markers and the live state are filled in by the listeners
    // below. Overflow is FLAGGED (the c7 proof fails on it) — records are never
    // silently dropped.
    const attempt = {
      connOrd, createdOrd: (m2Ord += 1),
      openOrd: null, upgradeIdx: null,
      // Per-socket auth markers (WireCodec): the ordinal at which THIS attempt
      // SENT Hello and RECEIVED Welcome, plus the bounded Welcome actor token
      // (a public synthetic actor id — never a credential or payload). The
      // ACTUAL top-level version field 'v' and the M2 clientId prefix are
      // captured PER-ATTEMPT (null until observed) so c7 can prove EACH socket
      // — not merely a global last-seen value.
      helloOrd: null, welcomeOrd: null, welcomeActor: null,
      helloVersion: null, welcomeVersion: null, helloM2Prefix: null,
      errorOrd: null, errorCount: 0,
      closeOrd: null, closeCode: null,
      // The ONE pending drop is attributed to THIS attempt's native close
      // (dropCloseOrd is recorded strictly AFTER the close ordinal, inside the
      // close handler — never from a timer or another socket).
      dropCloseOrd: null, dropCommandId: null,
      inFrames: 0, outFrames: 0, helloCount: 0, welcomeCount: 0,
      helloSent: false, welcomeRecv: false,
      live: false,
    };
    if (stats.connAttempts.length < CONN_ATTEMPT_CAP) stats.connAttempts.push(attempt);
    else stats.connAttemptOverflow = true;
    // The pending delayed-result holder for THIS socket (at most one).
    let pendingDelayed = null; // { meta, timer } | null
    ws.addEventListener("open", () => {
      stats.upgrades += 1;
      // EXACT native-open ordinal + the sequential upgrade index (1-based among
      // natively-upgraded sockets). A constructor attempt that NEVER fires this
      // keeps openOrd=null — it was created but NEVER upgraded (the ordinal was
      // skipped because the handshake failed, not because it upgraded).
      attempt.openOrd = (m2Ord += 1);
      attempt.upgradeIdx = (stats.upgradeSeq += 1);
      attempt.live = true;
    });
    // Bounded numeric counters ONLY — error/close payloads are never stored.
    ws.addEventListener("error", () => {
      stats.errors += 1;
      attempt.errorOrd = (m2Ord += 1);
      attempt.errorCount += 1;
    });
    ws.addEventListener("close", (ev) => {
      stats.closes += 1;
      try { stats.lastCloseCode = typeof ev.code === "number" ? ev.code : null; } catch {}
      // ONE ordinal for this NATIVE close event, SHARED by the attempt record
      // and the bounded closeEvents log (one ordinal per native event — never
      // two). Numeric code only — never a reason/URL/payload.
      const closeOrd = (m2Ord += 1);
      attempt.closeOrd = closeOrd;
      attempt.closeCode = typeof ev.code === "number" ? ev.code : null;
      attempt.live = false;
      if (stats.closeEvents.length < CLOSE_EVENT_CAP) {
        stats.closeEvents.push({ ord: closeOrd, connOrd,
          code: typeof ev.code === "number" ? ev.code : null });
      }
      // Resolve a PENDING delayed result on the ACTUAL native close — the loss
      // is counted exactly ONCE here, 'delivered' stays false, and the timer is
      // CLEARED so it can never fire again (no double-drop). The close is NEVER
      // simulated. The drop is correlated to THIS close for THIS command only:
      // dropCloseOrd is recorded strictly AFTER the close ordinal inside this
      // handler, so c7 can prove the loss belongs to this command at this close
      // — not another timer or socket. HOLD THE NATIVE CLOSE GUARD: the pending
      // drop is counted ONLY when the socket is ACTUALLY CLOSED at this native
      // close event (ws.readyState === NativeWS.CLOSED) — a non-CLOSED
      // readyState never counts a drop (c7 fails closed rather than claiming a
      // loss not observed on a genuinely closed socket).
      if (pendingDelayed !== null) {
        try { clearTimeout(pendingDelayed.timer); } catch {}
        if (ws.readyState === NativeWS.CLOSED) {
          attempt.dropCommandId = pendingDelayed.meta && typeof pendingDelayed.meta.commandId === "string"
            ? pendingDelayed.meta.commandId : null;
          attempt.dropCloseOrd = (m2Ord += 1);
          stats.droppedByCloseGuard += 1;
        }
        pendingDelayed = null;
      }
      // M7: an outbound hold STILL pending at THIS native close is
      // FAIL-CLOSED evidence — the held frame was never released; the
      // harness refuses to treat it as a send (heldOutboundClose > 0 fails
      // the owning check). Cleared so a late release can never send on a
      // dead socket.
      if (stats.heldOutbound !== null) {
        stats.heldOutboundClose += 1;
        stats.heldOutbound = null;
      }
    });
    // Inbound-frame observer, attached to the NATIVE socket EXACTLY ONCE. The app's
    // own onmessage handler (assigned through the Proxy) is stored on the socket and
    // read at call time, so re-assignment and null-cleanup are both correct: a null
    // or absent handler is simply not invoked. (The previous version stashed the
    // wrapper on a custom property and never attached it, so native message dispatch
    // never reached the Scala ProtocolClient — Welcome was swallowed, no Watch sent.)
    const messageObserver = (event) => {
      // Count EVERY inbound call (string OR not — Blob/ArrayBuffer): the frame
      // counts must be REAL, never a manufactured subset. No manufactured sends.
      attempt.inFrames += 1;
      try {
        const d = event.data;
        if (typeof d === "string") {
          if (d.includes('"type":"welcome"')) {
            // Cheap substring pre-filter; the STRICT gate is the PARSED .type
            // below — a frame is counted as a Welcome ONLY when it parses as
            // type "welcome" (never a payload that merely contains the token).
            try {
              const jw = JSON.parse(d);
              if (jw !== null && typeof jw === "object" && jw.type === "welcome") {
                stats.welcomeFrames += 1;
                attempt.welcomeRecv = true;
                attempt.welcomeCount += 1;
                attempt.welcomeOrd = (m2Ord += 1);
                // Parse the ACTUAL top-level actor + version per WireCodec — the
                // actor is a bounded public synthetic token ONLY and the version
                // is a bounded safe integer ONLY (Protocol.Version = 1); never a
                // payload/credential, never logged. BOTH are PER-ATTEMPT.
                if (typeof jw.actor === "string" && /^[a-z][a-z0-9_-]{0,31}$/.test(jw.actor)) {
                  attempt.welcomeActor = jw.actor;
                }
                if (typeof jw.v === "number" && Number.isSafeInteger(jw.v)) {
                  attempt.welcomeVersion = jw.v;
                  stats.welcomeVersion = jw.v; // keep the global gate too
                }
              }
            } catch {}
          }
          // M2 family inbound (type keys are m2.*-prefixed; they can never
          // collide with the M1 substrings checked below).
          else if (d.includes('"type":"m2.supported"')) stats.m2Supported += 1;
          else if (d.includes('"type":"m2.opened"')) {
            stats.m2Opened += 1;
            try {
              const j = JSON.parse(d);
              stats.m2LastOpenedSubId = j.subId;
              if (j.subId && !stats.m2WindowSubIds.includes(j.subId)) stats.m2WindowSubIds.push(j.subId);
              stats.m2OpenedEvents.push({ ord: (m2Ord += 1), connOrd, subId: j.subId ?? null, generation: j.generation ?? null });
            } catch {}
          }
          else if (d.includes('"type":"m2.ready"')) {
            stats.m2Ready += 1;
            try {
              const j = JSON.parse(d);
              stats.m2ReadyEvents.push({ ord: (m2Ord += 1), connOrd, subId: j.subId ?? null, generation: j.generation ?? null });
            } catch {}
          }
          else if (d.includes('"type":"m2.reset"')) stats.m2Reset += 1;
          else if (d.includes('"type":"m2.anchorLost"')) stats.m2AnchorLost += 1;
          else if (d.includes('"type":"m2.historyPage"')) stats.m2HistoryPage += 1;
          else if (d.includes('"type":"m2.resolve"')) stats.m2ResolveResults += 1;
          else if (d.includes('"type":"opened"')) {
            // Bounded counter only — the raw M1 opened frame is NEVER stored.
            stats.openedFrameCount += 1;
            try { stats.lastOpenedSubId = JSON.parse(d).subId; } catch {}
          }
          else if (d.includes('"type":"ready"')) stats.readyFrames += 1;
          else if (d.includes('"type":"receipt"')) {
            stats.receiptFrames += 1;
            try {
              const j = JSON.parse(d);
              if (typeof j.commandId === "string") stats.receiptIds.push(j.commandId);
              // BOUNDED parsed metadata ONLY: commandId, outcome, observed
              // owner/rev. The receipt inputHash is NEVER read or stored.
              const obs = j.observed ?? {};
              stats.receiptMeta.push({
                ord: (m2Ord += 1), connOrd,
                commandId: typeof j.commandId === "string" ? j.commandId : null,
                outcome: typeof j.outcome === "string" ? j.outcome : null,
                owner: typeof obs.owner === "string" ? obs.owner : null,
                rev: typeof obs.claimRev === "string" ? obs.claimRev : null,
              });
            } catch {}
          }
          else if (d.includes('"type":"refuse"')) stats.refuseFrames += 1;
          else if (d.includes('"type":"result"')) {
            stats.resultFrames += 1;
            // BOUNDED parsed metadata at OBSERVATION time — the held result's
            // own metadata is thereby captured even though it is never
            // delivered. 'delivered' flips true ONLY at actual hand-off.
            let meta = null;
            try {
              const j = JSON.parse(d);
              const obs = j.observed ?? {};
              meta = {
                ord: (m2Ord += 1), connOrd,
                commandId: typeof j.commandId === "string" ? j.commandId : null,
                outcome: typeof j.outcome === "string" ? j.outcome : null,
                owner: typeof obs.owner === "string" ? obs.owner : null,
                rev: typeof obs.claimRev === "string" ? obs.claimRev : null,
                delivered: false,
              };
              stats.resultMeta.push(meta);
            } catch {}
            if (stats.delayResult && stats.delayed < 1) {
              stats.delayed += 1;
              const timer = setTimeout(() => {
                // Timer fallback: if THIS socket is STILL open at fire time,
                // deliver (the real hand-off); otherwise count the loss through
                // the closed readyState guard. In the restart path the close
                // listener has already resolved + cleared this pending holder,
                // so the timer never fires again (no double-drop).
                if (pendingDelayed !== null && pendingDelayed.timer === timer) {
                  pendingDelayed = null;
                }
                if (ws.readyState === NativeWS.OPEN) {
                  if (meta) meta.delivered = true;
                  const h = ws.__dfOrigOnMessage;
                  try { if (typeof h === "function") h.call(ws, event); } catch {}
                } else {
                  stats.droppedByCloseGuard += 1;
                }
              }, stats.delayMs);
              pendingDelayed = { meta, timer };
              return;
            }
            if (meta) meta.delivered = true;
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
            // M7 genuine-conflict OUTBOUND hold: while armed, the FIRST
            // claimConversation frame is held UNTOUCHED — NEVER sent, NEVER
            // counted (hold evidence only). The stored release() sends the
            // EXACT original bytes exactly once with the real send
            // accounting (command metadata included).
            if (stats.holdOutbound && stats.heldOutbound === null
                && typeof data === "string" && data.includes('"type":"command"')) {
              let claimFrame = false;
              try {
                const jh = JSON.parse(data);
                claimFrame = (jh.intent ?? {}).key === "claimConversation";
              } catch {}
              if (claimFrame) {
                stats.heldOutboundCount += 1;
                // Bounded PARSED observation at hold time (never a send).
                try {
                  const j = JSON.parse(data);
                  const it = j.intent ?? {};
                  stats.heldOutboundMeta = {
                    commandId: typeof j.commandId === "string" ? j.commandId : null,
                    key: typeof it.key === "string" ? it.key : null,
                    conversationId: typeof it.conversationId === "string" ? it.conversationId : null,
                    observedRev: typeof it.observedRev === "string" ? it.observedRev : null,
                  };
                } catch {}
                stats.heldOutbound = {
                  connOrd, heldOrd: (m2Ord += 1),
                  release: () => {
                    if (stats.heldOutbound === null) return false;
                    stats.heldOutbound = null;
                    stats.heldOutboundReleased += 1;
                    // The release counts EXACTLY like any real outbound send.
                    attempt.outFrames += 1;
                    try {
                      const j = JSON.parse(data);
                      const it = j.intent ?? {};
                      stats.commandMeta.push({
                        ord: (m2Ord += 1), connOrd,
                        commandId: typeof j.commandId === "string" ? j.commandId : null,
                        key: typeof it.key === "string" ? it.key : null,
                        conversationId: typeof it.conversationId === "string" ? it.conversationId : null,
                        observedRev: typeof it.observedRev === "string" ? it.observedRev : null,
                      });
                    } catch {}
                    target.send(data);
                  },
                };
                return;
              }
            }
            // Count EVERY outbound call (string OR not): the frame counts must
            // be REAL, never a manufactured subset. No manufactured sends.
            attempt.outFrames += 1;
            try {
              if (typeof data === "string") {
                if (data.includes('"type":"hello"')) {
                  // Cheap substring pre-filter; the STRICT gate is the PARSED
                  // .type below — a frame is counted as a Hello ONLY when it
                  // parses as type "hello".
                  try {
                    const jh = JSON.parse(data);
                    if (jh !== null && typeof jh === "object" && jh.type === "hello") {
                      stats.helloSends += 1;
                      attempt.helloSent = true;
                      attempt.helloCount += 1;
                      attempt.helloOrd = (m2Ord += 1);
                      // Capability prefix (browser/m2-contract.md §1) as a
                      // BOUNDED PER-ATTEMPT boolean — the random client id token
                      // is never stored. The ACTUAL top-level version field 'v'
                      // (WireCodec, Protocol.Version = 1) is parsed PER-ATTEMPT
                      // as a bounded safe integer ONLY.
                      const cid = jh.clientId;
                      attempt.helloM2Prefix = typeof cid === "string" && cid.startsWith("m2:");
                      stats.helloM2Prefix = attempt.helloM2Prefix; // keep global gate
                      if (typeof jh.v === "number" && Number.isSafeInteger(jh.v)) {
                        attempt.helloVersion = jh.v;
                        stats.helloVersion = jh.v; // keep the global gate too
                      }
                    }
                  } catch {}
                }
                if (data.includes('"type":"watch"')) stats.watchSends += 1;
                if (data.includes('"type":"command"')) {
                  // BOUNDED parsed metadata ONLY (WireCodec command shape:
                  // commandId + intent{key, conversationId, observedRev}).
                  try {
                    const j = JSON.parse(data);
                    const it = j.intent ?? {};
                    stats.commandMeta.push({
                      ord: (m2Ord += 1), connOrd,
                      commandId: typeof j.commandId === "string" ? j.commandId : null,
                      key: typeof it.key === "string" ? it.key : null,
                      conversationId: typeof it.conversationId === "string" ? it.conversationId : null,
                      observedRev: typeof it.observedRev === "string" ? it.observedRev : null,
                    });
                  } catch {}
                }
                if (data.includes('"type":"lookupReceipt"')) {
                  try {
                    const j = JSON.parse(data);
                    stats.lookupMeta.push({ ord: (m2Ord += 1), connOrd, commandId: typeof j.commandId === "string" ? j.commandId : null });
                  } catch {}
                }
                // M2 family outbound: window watch generations are recorded
                // per subId so the single-active-slot assertion is real.
                if (data.includes('"type":"m2.watch"')) {
                  stats.m2WatchSends += 1;
                  try {
                    const j = JSON.parse(data);
                    if (j.subId) {
                      stats.m2LastWindowSubId = j.subId;
                      if (!stats.m2WindowSubIds.includes(j.subId)) stats.m2WindowSubIds.push(j.subId);
                    }
                    if (j.subId && j.generation !== undefined) {
                      stats.m2WindowGens.push(j.subId + ":" + j.generation);
                    }
                    stats.m2WatchEvents.push({ ord: (m2Ord += 1), connOrd, subId: j.subId ?? null, generation: j.generation ?? null });
                  } catch {}
                }
                if (data.includes('"type":"m2.applied"')) stats.m2AppliedSends += 1;
                if (data.includes('"type":"m2.history"')) stats.m2HistorySends += 1;
                if (data.includes('"type":"m2.resolve"')) stats.m2ResolveSends += 1;
                if (data.includes('"type":"m2.unwatch"')) stats.m2UnwatchSends += 1;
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

// M6 navigation (local copy of e2e/harness/browser.mjs ensureListViewOpen —
// this harness is deliberately standalone and imports nothing from e2e/):
// the default full-height WebGL graph renders WITHOUT the row list. The ONLY
// real UI that brings the accessible row list back is
// `button[data-action="list-view"]` (aria-pressed="true" while open; the state
// persists over reload — including the HMR remounts below). Every row/badge
// wait in this harness runs AFTER this via the REAL control. The control
// ALWAYS wins when present: early-await its VISIBLE state, click only while
// not pressed, then REQUIRE aria-pressed="true" (fail-closed: a
// missing/disabled control or a pressed state that never lands THROWS). The
// no-control fallback requires a VISIBLE row (non-empty bounding rect — count
// alone conflates mounted-with-hidden) and THROWS explicitly on timeout (no
// silent fall-through, no script state writes, no forced clicks, no assertion
// changes).
const LIST_VIEW_SELECTOR = 'button[data-action="list-view"]';

async function ensureListView(page, { rowSelector, timeoutMs, pollMs = 100 }) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    let probe;
    try {
      probe = await page.evaluate(([btnSel, rowSel]) => {
        const btn = document.querySelector(btnSel);
        let rowVisible = false;
        for (const el of document.querySelectorAll(rowSel)) {
          const r = el.getBoundingClientRect();
          if (r.width > 0 && r.height > 0) { rowVisible = true; break; }
        }
        return { button: !!btn, rowVisible };
      }, [LIST_VIEW_SELECTOR, rowSelector]);
    } catch {
      probe = null; // execution context destroyed mid-navigation: keep polling
    }
    if (probe) {
      if (probe.button) {
        const btn = page.locator(LIST_VIEW_SELECTOR);
        await btn.waitFor({ state: "visible", timeout: timeoutMs });
        if ((await btn.getAttribute("aria-pressed")) !== "true") await btn.click();
        await page.waitForFunction(
          (sel) => document.querySelector(sel)?.getAttribute("aria-pressed") === "true",
          LIST_VIEW_SELECTOR, { timeout: timeoutMs });
        return "open";
      }
      if (probe.rowVisible) return "rows-visible";
    }
    if (Date.now() > deadline) {
      throw new Error(`ensureListView timed out after ${timeoutMs}ms: no list-view ` +
        `control (${LIST_VIEW_SELECTOR}) and no VISIBLE rows (${rowSelector})`);
    }
    await new Promise((r) => setTimeout(r, pollMs));
  }
}

let viteProc = null;
let sbtProc = null;
let serverJvm = null;
let watcher = null;
let browser = null;
// Tracked chromium.launch promise: if teardown fires while the launch is
// PENDING, cleanup awaits + owns + closes the resolved browser (no orphan).
let browserLaunchPromise = null;
const contexts = [];

async function newBrowser(viteUrl, actor) {
  // No new context once teardown started; and if teardown lands WHILE the
  // context is being created, own+close it here (never orphan a late context).
  assertNotTearingDown(`create a browser context for ${actor}`);
  const ctx = await browser.newContext();
  if (teardownStarted) {
    try { await withBound("context close (teardown race)", ctx.close(), 15000); } catch {}
    throw new Error(`teardown started — ${actor} browser context closed (no new children)`);
  }
  // C's actual API: POST /dark-forest/test-session with {"actor": ...} -> 200 + df_session cookie.
  const res = await ctx.request.post(`${viteUrl}/dark-forest/test-session`,
    { data: { actor } });
  assert(res.status() === 200, `test-session for ${actor} failed: ${res.status()}`);
  // A teardown landing across the session-POST await must not leave a LATE
  // newPage creation behind: own+close the context, never orphan a page.
  if (teardownStarted) {
    try { await withBound("context close (post-session race)", ctx.close(), 15000); } catch {}
    throw new Error("teardown started — browser context closed before newPage (no new children)");
  }
  const page = await ctx.newPage();
  if (teardownStarted) {
    try { await withBound("context close (newPage race)", ctx.close(), 15000); } catch {}
    throw new Error("teardown started — browser context closed after newPage (no new children)");
  }
  let navigations = 0;
  page.on("framenavigated", (f) => { if (f === page.mainFrame()) navigations += 1; });
  // Bounded NUMERIC counters only — console text and page-error stacks are
  // never collected or dumped (no raw dumps on any timeout path).
  let consoleLineCount = 0;
  let pageErrorCount = 0;
  page.on("console", () => { consoleLineCount += 1; });
  page.on("pageerror", () => { pageErrorCount += 1; });
  await page.addInitScript(WS_WRAPPER);
  // The REAL dev-user landing (where the server login redirect lands): /dark-forest/.
  // The Vite shell middleware serves the shell here and strips the prefix for its
  // relative assets, so JS/CSS load fully (F3). Production /dark-forest/ is served
  // by the server's AssetServer and is untouched by this Vite-only middleware.
  await page.goto(`${viteUrl}/dark-forest/`);
  try {
    // M6 navigation: open the row list through the REAL control BEFORE the
    // row wait (races rows on surfaces that render them directly; inside the
    // existing try so any failure still carries the bounded numeric diag).
    await ensureListView(page, { rowSelector: "[data-node]", timeoutMs: 45000 });
    await page.waitForSelector("[data-node]", { timeout: 45000 });
  } catch (e) {
    // Bounded NUMERIC counters only on timeout — no console text, no page
    // body, no URLs, no error/close payloads, no stacks. The mount/connection
    // signal is carried by the counters themselves.
    const diag = await page.evaluate(async () => {
      const status = async (p) => {
        try { return (await fetch(p, { credentials: "include" })).status; } catch { return -1; }
      };
      const n = (v) => (typeof v === "number" && Number.isFinite(v) ? v : -1);
      const w = window.__dfWs;
      return {
        rootChildren: n(document.getElementById("dark-forest-root")?.children.length),
        mountCount: n(window.__dfMountCount ?? 0),
        ws: w ? {
          opens: n(w.opens), upgrades: n(w.upgrades), errors: n(w.errors), closes: n(w.closes),
          helloSends: n(w.helloSends), welcomeFrames: n(w.welcomeFrames),
          watchSends: n(w.watchSends), refuseFrames: n(w.refuseFrames), readyFrames: n(w.readyFrames),
          resultFrames: n(w.resultFrames), receiptFrames: n(w.receiptFrames),
          m2Supported: n(w.m2Supported), m2WatchSends: n(w.m2WatchSends),
          m2Opened: n(w.m2Opened), m2Ready: n(w.m2Ready), m2Reset: n(w.m2Reset),
          m2AppliedSends: n(w.m2AppliedSends),
        } : null,
        readyStatus: await status("/dark-forest/ready"),
        liveStatus: await status("/dark-forest/live"),
      };
    }).catch(() => ({ diagFailed: 1 }));
    throw new Error(`[data-node] timeout after 45s. diag=${JSON.stringify(diag)} ` +
      `consoleLineCount=${consoleLineCount} pageErrorCount=${pageErrorCount}`);
  }
  await page.waitForSelector("[data-connection='connected']", { timeout: 30000 });
  // The live socket must have negotiated M2 (m2:-prefixed hello -> m2.supported)
  // and received the server's m2.opened + m2.ready for this tab's WINDOW
  // subscription. The progressive surface has NO legacy M1 Opened frame — if
  // negotiation never happens, this wait FAILS the run (never silently falls
  // through to M1-era assertions).
  await waitFor(async () => {
    const sub = await page.getAttribute("[data-connection]", "data-subscription");
    if (!sub) return false;
    const ws = await page.evaluate(() => ({
      lastWindowSubId: window.__dfWs?.m2LastWindowSubId ?? null,
      opened: window.__dfWs?.m2Opened ?? 0,
      ready: window.__dfWs?.m2Ready ?? 0,
      live: window.__dfWs ? window.__dfWs.opens - window.__dfWs.closes : -1,
    }));
    return ws.lastWindowSubId === sub && ws.opened >= 1 && ws.ready >= 1 && ws.live === 1
      ? { sub, ws } : false;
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
    // M7 genuine-conflict outbound hold controls (c4/c5 + c7): arm before
    // the REAL enabled Claim click; the held frame is released UNMODIFIED.
    setHoldOutbound: (on) => page.evaluate((o) => {
      window.__dfWs.holdOutbound = o;
    }, on),
    holdPending: () => page.evaluate(() => window.__dfWs.heldOutbound !== null),
    releaseHeldOutbound: () => page.evaluate(() => {
      const h = window.__dfWs.heldOutbound;
      if (h === null) return false;
      h.release();
      return true;
    }),
  };
}

async function main() {
  mkdirSync(evidenceDir, { recursive: true });
  log(`run ${runId}; copy ${copyDir}; evidence ${evidenceDir}`);

  // Fail-closed preflight, UNDER the original build lock (held by
  // tools/reload/run for the whole wrapper) and BEFORE any reload work: refuse
  // the ORIGINAL tree's PG tracking (regular file, symlink OR dangling
  // symlink). Pre-existing state is LEFT ALONE — never adopted, never cleaned.
  const original = pgGuard.refuseOriginalTreeTracking();
  assert(original.ok, `reload refused before any work: ${original.reason}`);

  // PRE-COPY dir-pin checkpoint: the copy directory descriptor was pinned at
  // its verified owned creation (inside startRuntime, before this runs); it
  // must STILL hold before any copy. A replacement refuses here (fail closed;
  // never adopted, pin never re-established).
  const dirPreCopy = pgGuard.verifyOwnedCopyDir();
  assert(dirPreCopy.ok, `reload refused BEFORE copy (copy-dir pin): ${dirPreCopy.reason}`);

  await copyCheckout();

  // Refuse PRE-EXISTING copy tracking BEFORE start (the copy is freshly
  // created — this is the fail-closed net; never adopted, never cleaned).
  const prior = pgGuard.refusePriorCopyTracking();
  assert(prior.ok, `reload refused before start: ${prior.reason}`);

  // PRE-START dir-pin checkpoint: re-verify the held copy-dir descriptor right
  // before any start (the copy could have been replaced during checkout).
  const dirPreStart = pgGuard.verifyOwnedCopyDir();
  assert(dirPreStart.ok, `reload refused BEFORE start (copy-dir pin): ${dirPreStart.reason}`);

  // 1. Disposable PG (copy-owned lifecycle; run-owned container only).
  // The helper's stdout carries identity values (name/id/run) — NEVER echo
  // it; a safe bounded confirmation only. Guard IMMEDIATELY before the spawn:
  // copyCheckout is awaited, so teardown could have started during it — a PG
  // container must never be launched after cleanup began.
  assertNotTearingDown("start the disposable PG");
  execFileSync(path.join(copyDir, "tools/engine/pg-lifecycle.sh"), ["start"],
    { cwd: copyDir, timeout: 300000, stdio: ["ignore", "ignore", "ignore"] });
  log("pg start completed (helper output not echoed: identity values stay inside the guard)");
  // Arm ONLY on a successful start + validated exact regular non-symlink
  // default-profile tracking (identity captured for the replacement guard;
  // values never echoed). On ANY failure: halt — do NOT stop blindly, do NOT
  // remove the copy; the sticky teardown failure preserves run-owned state.
  const armed = pgGuard.recordOwnedRun();
  assert(armed.ok, `pg arming FAILED — halting (no blind stop, no copy removal): ${armed.reason}`);

  // 2. Dev-only agent jar (source mode; no sbt).
  execFileSync(JAVA_BIN,
    [path.join(copyDir, "tools/reload/agent/AgentBoot.java"), agentJar],
    { cwd: copyDir, encoding: "utf8", timeout: 120000 });

  // 3. Server classpath (one bounded sbt export, HARD 570s bound; FINISHES
  //    before the session below — the existing serialization is the wrapper
  //    lock; no overlapping sbt processes, no extra builds).
  const exportOut = execFileSync(SBT_BIN, ["-batch", "export server/runtime:fullClasspath"], {
    cwd: copyDir, encoding: "utf8", timeout: 570000,
    env: { ...process.env, SBT_OPTS: process.env.SBT_OPTS || "-Xmx1536m -XX:ActiveProcessorCount=2" },
    maxBuffer: 64 * 1024 * 1024,
  });
  const classpath = [...exportOut.split("\n").map((l) => l.trim()).filter(Boolean)]
    .reverse().find((l) => l.includes(".jar") || l.includes("/classes"));
  assert(classpath, "server classpath export produced no classpath");
  const allowedClassDirs = classDirsFromClasspath(classpath);

  // 4. THE one sbt session + coordinated watcher (initial build through the session).
  const sbtLogPath = path.join(evidenceDir, "sbt.log");
  assertNotTearingDown("spawn the sbt watch session");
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
      // An interrupted/unhandled flow must NEVER spawn new children after
      // cleanup started (no overlap, no orphan).
      if (teardownStarted) {
        log("structural change ignored — teardown already started (no new children)");
        return;
      }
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
  // Guard BEFORE the watcher starts monitoring (it drives structural JVM
  // restarts); compileOnce/start are awaited, so teardown could land here.
  assertNotTearingDown("start the coordinated watcher");
  await watcher.start();
  // Measurable evidence the arm decision is consistent: a stop() landing
  // DURING start()'s internal await must never leave a LATE arm (auto-reload
  // re-checks stopped before installing), and a normal start must have
  // installed its watchers.
  if (teardownStarted) {
    assert(watcher.watchers.length === 0, "watcher armed LATE after teardown started");
  } else {
    assert(watcher.watchers.length > 0, "watcher.start installed no watchers");
  }
  // The fresh build must have produced the real bundle (no stale artifact reuse).
  assert(existsSync(DIST_BUNDLE), `initial build did not produce ${DIST_BUNDLE}`);

  // 5. Server child JVM with the private agent.
  // Identity-checked pinned read through the guard's held env descriptor: the
  // guard re-verifies dir/pg.run/pg.env IMMEDIATELY before the fd is used; the
  // path is NEVER reopened. See readPgEnvPinned.
  const pgEnv = readPgEnvPinned(pgGuard);
  const serverPort = Number(process.env.DF_RELOAD_SERVER_PORT || await freePort());
  const vitePort = Number(process.env.DF_RELOAD_VITE_PORT || await freePort());
  assertNotTearingDown("start the server child JVM");
  serverJvm = startServerJVM({
    javaBin: JAVA_BIN,
    jvmArgs: SERVER_JVM_ARGS,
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
  assertNotTearingDown("spawn Vite");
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
  assertNotTearingDown("launch the browser");
  const { chromium } = require(path.join(root, "node_modules/playwright"));
  // Track the launch promise so cleanup can own+close a browser that resolves
  // AFTER teardown started (the old `browser = await launch` left it unassigned
  // and cleanup's `if (!browser) return` orphaned it). Each context is pushed
  // to `contexts` as soon as it exists, so a teardown racing the second
  // newBrowser still closes the first.
  // The launch bound is STRICTLY BELOW the cleanup settle bound (30s) so a
  // hung launch can never outlive the settle wait that owns it.
  browserLaunchPromise = chromium.launch({ headless: true, args: CHROME_ARGS, timeout: 25000 });
  browser = await browserLaunchPromise;
  const ana = await newBrowser(viteUrl, "ana");
  contexts.push(ana);
  const ben = await newBrowser(viteUrl, "ben");
  contexts.push(ben);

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
    helloSends: s.helloSends ?? 0, helloM2Prefix: s.helloM2Prefix ?? false,
    helloVersion: s.helloVersion ?? null,
    welcomeFrames: s.welcomeFrames ?? 0, welcomeVersion: s.welcomeVersion ?? null,
    watchSends: s.watchSends ?? 0, commandSends: (s.commandMeta ?? []).length,
    lookupSends: (s.lookupMeta ?? []).length, readyFrames: s.readyFrames ?? 0,
    commandMeta: s.commandMeta ?? [], lookupMeta: s.lookupMeta ?? [],
    resultMeta: s.resultMeta ?? [], receiptMeta: s.receiptMeta ?? [],
    droppedByCloseGuard: s.droppedByCloseGuard ?? 0, lastCloseCode: s.lastCloseCode ?? null,
    // M7 outbound-hold bounded counters (c4/c5 + c7 fail-closed evidence).
    heldOutboundCount: s.heldOutboundCount ?? 0,
    heldOutboundReleased: s.heldOutboundReleased ?? 0,
    heldOutboundClose: s.heldOutboundClose ?? 0,
    heldOutboundPending: s.heldOutbound !== null && s.heldOutbound !== undefined,
    connCount: s.connSeq ?? 0, closeEvents: s.closeEvents ?? [],
    // Bounded per-conn ATTEMPT records (constructor evidence) + the overflow
    // flag + the sequential upgrade counter. c7's pure proof consumes these.
    // The overflow flag is passed through AS-IS (never coerced to a boolean):
    // a missing/null/undefined flag must reach the proof as-is so its explicit
    // `=== false` gate fails closed instead of silently reading as "no overflow".
    connAttempts: s.connAttempts ?? [],
    connAttemptOverflow: s.connAttemptOverflow,
    upgradeSeq: s.upgradeSeq ?? 0,
    resultFrames: s.resultFrames ?? 0, receiptFrames: s.receiptFrames ?? 0,
    refuseFrames: s.refuseFrames ?? 0,
    lastOpenedSubId: s.lastOpenedSubId ?? null,
    openedFrameCount: s.openedFrameCount ?? 0,
    m2Supported: s.m2Supported ?? 0, m2WatchSends: s.m2WatchSends ?? 0,
    m2AppliedSends: s.m2AppliedSends ?? 0, m2HistorySends: s.m2HistorySends ?? 0,
    m2ResolveSends: s.m2ResolveSends ?? 0, m2UnwatchSends: s.m2UnwatchSends ?? 0,
    m2Opened: s.m2Opened ?? 0, m2Ready: s.m2Ready ?? 0, m2Reset: s.m2Reset ?? 0,
    m2AnchorLost: s.m2AnchorLost ?? 0, m2HistoryPage: s.m2HistoryPage ?? 0,
    m2ResolveResults: s.m2ResolveResults ?? 0,
    m2WindowSubIds: s.m2WindowSubIds ?? [], m2WindowGens: s.m2WindowGens ?? [],
    m2LastWindowSubId: s.m2LastWindowSubId ?? null,
    m2WatchEvents: s.m2WatchEvents ?? [], m2OpenedEvents: s.m2OpenedEvents ?? [],
    m2ReadyEvents: s.m2ReadyEvents ?? [],
  };
};

// REUSABLE window-subscription epoch proofs (c2/c7/c10) ------------------------
// windowEpochBaseline: the CURRENT sub/generation + per-array event offsets,
// captured BEFORE the triggering edit. Generation is the UiState-persisted,
// tab-monotonic window Counter (m2WindowGens entries are "subId:gen"). The
// generation is kept as a DECIMAL STRING — BigInt is NEVER placed in JSON
// evidence; comparisons parse to BigInt locally.
const windowEpochBaseline = (s) => {
  const gens = s.m2WindowGens ?? [];
  const last = gens.length ? gens[gens.length - 1] : null;
  const sep = last === null ? -1 : last.lastIndexOf(":");
  return {
    sub: s.m2LastWindowSubId ?? null,
    gen: last !== null && sep >= 0 ? last.slice(sep + 1) : "0",
    watchOff: (s.m2WatchEvents ?? []).length,
    openedOff: (s.m2OpenedEvents ?? []).length,
    readyOff: (s.m2ReadyEvents ?? []).length,
  };
};
// awaitFreshWindowTriple: await a STRICTLY LATER real watch -> opened -> ready
// TRIPLE sharing ONE subId+generation. The SHARED monotonic ordinals prove
// cross-array order (three separate arrays alone cannot): watch.ord <
// opened.ord < ready.ord, all after the baseline offsets. The triple must match
// the CURRENT connected LIVE DOM subscription (data-subscription) AND the
// progressive generation probe (data-generation); exactly 1 live stream, no
// legacy M1 subscription, no reset. The tab generation STRICTLY advances on
// every watch (UiState-persisted across HMR remounts), so gen > pre.gen holds
// uniformly; the subId MAY change on remount (requireSameSub=false, c2/c10) and
// MUST NOT change for a JVM restart without remount (requireSameSub=true, c7).
const awaitFreshWindowTriple = (b, pre, { requireSameSub = false, timeoutMs = 30000 } = {}) => {
  // The baseline must be VALID: a nonempty sub and a POSITIVE generation — an
  // empty/zero baseline could never prove a strictly-later epoch (fail closed
  // immediately; this is a programming error, not a polling state).
  if (typeof pre.sub !== "string" || pre.sub.length === 0) {
    throw new Error("awaitFreshWindowTriple: the baseline sub must be a nonempty string");
  }
  if (!/^[1-9]\d*$/.test(String(pre.gen))) {
    throw new Error("awaitFreshWindowTriple: the baseline generation must be a positive decimal");
  }
  return waitFor("fresh watch->opened->ready triple", async () => {
    const s = await wsSnapshot(b);
    if (s.live !== 1 || s.watchSends !== 0 || s.m2Reset !== 0) return false;
    // NO legacy M1 Opened/Ready on the progressive surface.
    if (s.openedFrameCount !== 0 || s.readyFrames !== 0 || s.lastOpenedSubId !== null) return false;
    const dom = await b.page.evaluate(() => {
      const conn = document.querySelector("[data-connection]");
      const region = document.querySelector("#forest[data-m2='active'] [data-region='progressive']");
      return conn === null ? null : {
        conn: conn.getAttribute("data-connection"),
        sub: conn.getAttribute("data-subscription"),
        phase: region === null ? null : region.getAttribute("data-phase"),
        gen: region === null ? null : region.getAttribute("data-generation"),
      };
    });
    if (dom === null || dom.conn !== "connected") return false;
    // The surface must be ACTUALLY LIVE (data-phase=live) — a pending
    // placeholder is never proof of a fresh epoch.
    if (dom.phase !== "live") return false;
    if (typeof dom.sub !== "string" || dom.sub.length === 0) return false;
    if (typeof dom.gen !== "string" || !/^[1-9]\d*$/.test(dom.gen)) return false;
    if (requireSameSub && dom.sub !== pre.sub) return false;
    if (BigInt(dom.gen) <= BigInt(pre.gen)) return false; // tab generation STRICTLY advanced
    const w = (s.m2WatchEvents ?? []).slice(pre.watchOff)
      .find((e) => e.subId === dom.sub && String(e.generation) === dom.gen);
    if (w === undefined || typeof w.ord !== "number") return false;
    const o = (s.m2OpenedEvents ?? []).slice(pre.openedOff)
      .find((e) => e.subId === dom.sub && String(e.generation) === dom.gen && e.ord > w.ord);
    if (o === undefined) return false;
    const r = (s.m2ReadyEvents ?? []).slice(pre.readyOff)
      .find((e) => e.subId === dom.sub && String(e.generation) === dom.gen && e.ord > o.ord);
    if (r === undefined) return false;
    // The ENTIRE Watch->Opened->Ready epoch must ride ONE socket: the three
    // events carry the SAME connOrd. A triple split across sockets is not a
    // single-connection epoch — fail closed by polling (never treat as fresh).
    if (typeof w.connOrd !== "number" || w.connOrd !== o.connOrd || o.connOrd !== r.connOrd) return false;
    return { sub: dom.sub, gen: dom.gen, watchOrd: w.ord, openedOrd: o.ord, readyOrd: r.ord, connOrd: w.connOrd };
  }, { timeoutMs, intervalMs: 500 });
};

// PURE allowlist diagnostic (extracted so the c7 proof AND the c7-only record()
// diagnostic fallback share ONE numeric/boolean allowlist). Bounded: capped
// attempts + allowlisted numeric/boolean ordinals/flags ONLY — never strings,
// payloads, getters, raw frames, URLs or raw IDs. Safe on partial records
// (missing fields degrade to null). NEVER throws; performs NO mutation.
function c7SafeDiagnostic(r) {
  try {
    const num = (x) => (typeof x === "number" && Number.isSafeInteger(x) ? x : null);
    const bool = (x) => (typeof x === "boolean" ? x : null);
    const src = (r === null || typeof r !== "object") ? {} : r;
    const at = Array.isArray(src.attempts) ? src.attempts : [];
    return {
      overflow: bool(src.overflow),
      opens: num(src.opens), upgrades: num(src.upgrades), upgradeSeq: num(src.upgradeSeq),
      connCount: num(src.connCount), attemptCount: num(at.length), dropDelta: num(src.dropDelta),
      commandOrd: num(src.command && src.command.ord),
      heldResultOrd: num(src.heldResult && src.heldResult.ord),
      lookupOrd: num(src.lookup && src.lookup.ord),
      receiptOrd: num(src.receipt && src.receipt.ord),
      preLiveConnOrds: Array.isArray(src.preLiveConnOrds)
        ? src.preLiveConnOrds.slice(0, 64).map(num) : null,
      attempts: at.slice(0, 64).map((a) => ({
        connOrd: num(a.connOrd), createdOrd: num(a.createdOrd), openOrd: num(a.openOrd),
        upgradeIdx: num(a.upgradeIdx), helloOrd: num(a.helloOrd), welcomeOrd: num(a.welcomeOrd),
        errorOrd: num(a.errorOrd), errorCount: num(a.errorCount), closeOrd: num(a.closeOrd),
        closeCode: num(a.closeCode), dropCloseOrd: num(a.dropCloseOrd),
        inFrames: num(a.inFrames), outFrames: num(a.outFrames),
        helloCount: num(a.helloCount), welcomeCount: num(a.welcomeCount),
        helloVersion: num(a.helloVersion), welcomeVersion: num(a.welcomeVersion),
        helloSent: bool(a.helloSent), welcomeRecv: bool(a.welcomeRecv), live: bool(a.live),
      })),
    };
  } catch { return null; }
}

// PURE c7 socket-sequence proof (no DOM/WS/timers — bounded data in, verdict
// out; unit-testable in isolation). It proves the REAL ProtocolClient.onOpen
// order (Hello THEN LookupReceipt synchronously, before the inbound Welcome;
// ForestApp drives Watch on Welcome):
//   OLD socket:  create < open < Hello < Welcome(actor) < command < held
//                < actual native close < correlated single drop (this command)
//   REPLACEMENT: create < open < Hello < lookup < Welcome(actor) < receipt,
//                and Welcome < watch < opened < ready on the SAME socket
//                (NO receipt-vs-window order is imposed)
// connOrd is a CONSTRUCTOR attempt id (creation order), NOT a native upgrade.
// Attempt ids must be UNBROKEN 1..connCount (=== opens): a gap, an extra
// socket, a non-live/reclosed replacement, an overlap, a fabricated id, a
// missing/unsafe ordinal or an unknown flag ALL fail closed. Evidence is a
// bounded SAFE diagnostic (allowlisted numeric/boolean ONLY — never
// strings/payloads/URLs/getters/raw frames) on BOTH success and failure.
function proveC7SocketSequence(records) {
  // Bounded SAFE diagnostic + comparison helpers. num/bool keep ONLY allowlisted
  // numeric/boolean values (null otherwise); pos/ordLess require POSITIVE safe
  // integers so a null/NaN/unknown NEVER coerces into a false ordering.
  const num = (x) => (typeof x === "number" && Number.isSafeInteger(x) ? x : null);
  const bool = (x) => (typeof x === "boolean" ? x : null);
  const pos = (x) => (typeof x === "number" && Number.isSafeInteger(x) && x > 0);
  const ordLess = (a, b) => pos(a) && pos(b) && a < b;
  // The PURE allowlist diagnostic is SHARED with the c7-only record() fallback
  // (extracted module-level c7SafeDiagnostic) so failure evidence is identical.
  const safeDiag = c7SafeDiagnostic;
  const fail = (reason, r) => ({ ok: false, reason, evidence: safeDiag(r) });
  const R = records;
  if (R === null || typeof R !== "object") {
    return { ok: false, reason: "c7 socket-sequence records missing", evidence: null };
  }
  const { attempts, overflow, opens, upgrades, upgradeSeq, connCount, preLiveConnOrds,
          command, heldResult, lookup, receipt, dropDelta, triple, expectedActor } = R;
  // expectedActor must be the STRICT scenario actor "ben" — never undefined/an
  // empty value/an arbitrary string, so the actor comparisons below can NEVER
  // pass vacuously against an unset (undefined) or wrong welcomeActor. The
  // non-empty-string gate fires FIRST (a structural reject); the strict "ben"
  // gate then pins the exact scenario actor.
  if (typeof expectedActor !== "string" || expectedActor.length === 0) {
    return fail("c7 expectedActor is not a non-empty string", R);
  }
  if (expectedActor !== "ben") {
    return fail("c7 expectedActor is not the strict scenario actor 'ben'", R);
  }
  // (0) bounded records: overflow => the constructor evidence was truncated;
  //     the attempt log is ALSO independently bounded (never trusts the wrapper).
  if (overflow !== false) return fail("c7 connAttemptOverflow must be an explicit false", R);
  if (!Array.isArray(attempts)) return fail("c7 conn-attempt records missing", R);
  if (attempts.length > 64) {
    return fail("c7 conn-attempt records exceed the bounded cap (64)", R);
  }
  // (1) counts are safe non-negative integers and MUTUALLY CONSISTENT: the
  //     unbroken attempt ids run 1..connCount and connCount === opens (the
  //     constructor-attempt count). A gap or an extra socket fails.
  for (const [k, v] of [["opens", opens], ["upgrades", upgrades], ["upgradeSeq", upgradeSeq],
                        ["connCount", connCount], ["dropDelta", dropDelta]]) {
    if (typeof v !== "number" || !Number.isSafeInteger(v) || v < 0) {
      return fail(`c7 count ${k} is not a safe non-negative integer`, R);
    }
  }
  if (attempts.length !== connCount || connCount !== opens) {
    return fail(`c7 attempt count ${attempts.length} / connCount ${connCount} / opens ${opens} differ (unbroken ids required)`, R);
  }
  // (2) every attempt id is present EXACTLY ONCE over 1..connCount (no gap, no
  //     duplicate). We NEVER prove a historical attempt from missing evidence.
  const byConn = new Map();
  for (const a of attempts) {
    if (a === null || typeof a !== "object") return fail("c7 conn-attempt record malformed", R);
    if (typeof a.connOrd !== "number" || !Number.isInteger(a.connOrd)
        || a.connOrd < 1 || a.connOrd > connCount) {
      return fail(`c7 conn attempt id out of range: ${String(a && a.connOrd)}`, R);
    }
    if (byConn.has(a.connOrd)) return fail(`c7 duplicate conn attempt id ${a.connOrd}`, R);
    byConn.set(a.connOrd, a);
  }
  for (let i = 1; i <= connCount; i++) {
    if (!byConn.has(i)) return fail(`c7 conn attempt id ${i} is missing (unbroken 1..connCount required)`, R);
  }
  // (3) EVERY ordinal/index field present is a POSITIVE safe integer; every
  //     count is a safe non-negative integer (null is never coerced).
  //     createdOrd is REQUIRED positive (every attempt IS created — a null /
  //     NaN / non-positive createdOrd is fabricated evidence and fails).
  const ORD_FIELDS = ["createdOrd", "openOrd", "upgradeIdx", "helloOrd", "welcomeOrd",
                      "errorOrd", "closeOrd", "closeCode", "dropCloseOrd"];
  const CNT_FIELDS = ["inFrames", "outFrames", "errorCount", "helloCount", "welcomeCount"];
  for (const a of attempts) {
    if (!pos(a.createdOrd)) {
      return fail(`c7 attempt ${a.connOrd} createdOrd is not a positive safe integer`, R);
    }
    for (const k of ORD_FIELDS) {
      if (a[k] !== null && !pos(a[k])) {
        return fail(`c7 attempt ${a.connOrd} field ${k} is not null or a positive safe integer`, R);
      }
    }
    for (const k of CNT_FIELDS) {
      if (typeof a[k] !== "number" || !Number.isSafeInteger(a[k]) || a[k] < 0) {
        return fail(`c7 attempt ${a.connOrd} count ${k} is not a safe non-negative integer`, R);
      }
    }
  }
  // (4) EXACT successful upgrade indices + counts against stats.upgrades /
  //     upgradeSeq: the number of natively-opened attempts equals upgrades and
  //     upgradeSeq, and their upgradeIdx are exactly 1..upgrades in open order.
  const opened = attempts.filter((a) => a.openOrd !== null)
                         .sort((x, y) => x.openOrd - y.openOrd);
  if (opened.length !== upgrades || upgrades !== upgradeSeq) {
    return fail(`c7 opened ${opened.length} / upgrades ${upgrades} / upgradeSeq ${upgradeSeq} differ`, R);
  }
  for (let i = 0; i < opened.length; i++) {
    if (opened[i].upgradeIdx !== i + 1) {
      return fail(`c7 upgrade index ${String(opened[i].upgradeIdx)} at open order ${i + 1} is not exact`, R);
    }
  }
  // (5) the four command records are present with MATCHING non-empty command ids
  //     and positive safe ordinals (fabricated / mismatched ids fail closed).
  const nonEmpty = (x) => typeof x === "string" && x.length > 0;
  for (const [nm, ev] of [["command", command], ["heldResult", heldResult],
                          ["lookup", lookup], ["receipt", receipt]]) {
    if (ev === null || typeof ev !== "object") return fail(`c7 ${nm} event missing`, R);
    if (!nonEmpty(ev.commandId)) return fail(`c7 ${nm} command id is missing or empty`, R);
    if (typeof ev.connOrd !== "number" || !Number.isInteger(ev.connOrd)) {
      return fail(`c7 ${nm} connOrd is not an integer`, R);
    }
    if (!pos(ev.ord)) return fail(`c7 ${nm} ord is not a positive safe integer`, R);
  }
  if (!(command.commandId === heldResult.commandId && command.commandId === lookup.commandId
        && command.commandId === receipt.commandId)) {
    return fail("c7 command ids do not match across command/heldResult/lookup/receipt", R);
  }
  // (6) BASELINE: the UNIQUE live native socket in the pre-command snapshot is
  //     the command's socket (the held result is lost on exactly that socket).
  if (!Array.isArray(preLiveConnOrds) || preLiveConnOrds.length !== 1) {
    return fail("c7 baseline: the pre-command snapshot must have EXACTLY ONE live native socket", R);
  }
  if (preLiveConnOrds[0] !== command.connOrd) {
    return fail(`c7 baseline: pre-command live socket ${String(preLiveConnOrds[0])} is not the command socket ${command.connOrd}`, R);
  }
  const old = byConn.get(command.connOrd);
  if (old === undefined || old.connOrd !== command.connOrd) {
    return fail(`c7 command socket attempt ${command.connOrd} missing`, R);
  }
  // (7) OLD socket: natively opened, then ACTUALLY closed, with the REAL
  //     ProtocolClient order create < open < Hello < Welcome(actor) < command <
  //     held < close < correlated single drop for THIS command only.
  if (!ordLess(old.createdOrd, old.openOrd)) return fail("c7 old: create is not before native open", R);
  if (!ordLess(old.openOrd, old.helloOrd)) return fail("c7 old: native open is not before Hello", R);
  if (!ordLess(old.helloOrd, old.welcomeOrd)) return fail("c7 old: Hello is not before Welcome", R);
  // EXACTLY ONE valid Hello and ONE Welcome (the expected actor) on the OLD
  // socket — verified here, NOT just on the last socket. helloSent/welcomeRecv
  // set AND each counted exactly once (a replayed Hello/Welcome fails).
  if (old.helloSent !== true || old.welcomeRecv !== true) {
    return fail("c7 old: Hello/Welcome marker is not set", R);
  }
  if (old.helloCount !== 1 || old.welcomeCount !== 1) {
    return fail(`c7 old: expected EXACTLY ONE Hello and ONE Welcome (hello=${old.helloCount}, welcome=${old.welcomeCount})`, R);
  }
  // PER-SOCKET wire proof on the OLD socket: the ACTUAL top-level version field
  // 'v' of BOTH the Hello and the Welcome is Protocol.Version (1), and the
  // Hello carried the m2: clientId prefix — each captured on THIS attempt
  // (never merely a global last-seen value).
  if (old.helloVersion !== 1 || old.welcomeVersion !== 1) {
    return fail(`c7 old: wire version is not Protocol.Version 1 (hello=${String(num(old.helloVersion))}, welcome=${String(num(old.welcomeVersion))})`, R);
  }
  if (old.helloM2Prefix !== true) {
    return fail("c7 old: Hello clientId does not carry the m2: prefix", R);
  }
  if (!ordLess(old.welcomeOrd, command.ord)) return fail("c7 old: Welcome is not before the command", R);
  if (!ordLess(command.ord, heldResult.ord)) return fail("c7 old: command is not before the held result", R);
  if (!ordLess(heldResult.ord, old.closeOrd)) return fail("c7 old: held result is not before the native close", R);
  if (heldResult.connOrd !== command.connOrd) {
    return fail("c7 old: the held result is not on the command socket", R);
  }
  if (heldResult.delivered !== false) {
    return fail("c7 old: the held result was DELIVERED (the loss must be the close guard)", R);
  }
  if (old.live !== false) return fail("c7 old: command socket still reported live (must have closed)", R);
  // The OLD socket ACTUALLY closed with a REAL numeric close code (positive).
  if (!pos(old.closeCode)) return fail("c7 old: close code is not a positive numeric code", R);
  if (old.dropCloseOrd === null || !pos(old.dropCloseOrd)) {
    return fail("c7 old: no pending drop recorded at the command socket's close", R);
  }
  if (old.dropCommandId !== command.commandId) {
    return fail("c7 old: the pending drop at that close was not for this command (actor mismatch)", R);
  }
  if (!(old.dropCloseOrd > old.closeOrd)) return fail("c7 old: pending drop ordinal is not after the close", R);
  if (dropDelta !== 1) return fail(`c7 close-guard loss is not exactly 1 (got ${dropDelta})`, R);
  if (old.welcomeActor !== expectedActor) return fail("c7 old: Welcome actor is not the expected actor", R);
  // (7b) PRIOR attempts (constructed BEFORE the command socket): created in
  //      ASCENDING conn-attempt-id order, each ACTUALLY CLOSED before the old
  //      command, and NON-LIVE at snapshot. HMR overlap before the command and
  //      an earlier auth refusal are ALLOWED (a prior socket may overlap old or
  //      another prior socket and may have errored/been refused — we do NOT
  //      require a clean upgrade of a prior socket).
  const prior = attempts.filter((a) => a.connOrd < old.connOrd)
                        .sort((x, y) => x.connOrd - y.connOrd);
  let prevCreatedOrd = 0;
  for (const a of prior) {
    if (!pos(a.createdOrd) || a.createdOrd <= prevCreatedOrd) {
      return fail(`c7 prior attempt ${a.connOrd}: created out of ascending id order`, R);
    }
    prevCreatedOrd = a.createdOrd;
    if (a.closeOrd === null || !pos(a.closeOrd) || !(a.closeOrd < command.ord)) {
      return fail(`c7 prior attempt ${a.connOrd}: not closed before the old command`, R);
    }
    if (a.live !== false) {
      return fail(`c7 prior attempt ${a.connOrd}: still live at snapshot`, R);
    }
  }
  // (8) the REPLACEMENT is the LAST attempt (connCount): the SOLE live,
  //     successful (opened), error-free, never-closed socket at snapshot time,
  //     and the FIRST (only) native open strictly after the old close.
  const repl = byConn.get(connCount);
  if (repl === undefined || repl.connOrd !== connCount) return fail("c7 last attempt (replacement) missing", R);
  if (repl === old) return fail("c7 the command socket is also the last attempt (no replacement)", R);
  if (!ordLess(old.closeOrd, repl.createdOrd)) {
    return fail("c7 repl: the replacement was created before the old close (overlap)", R);
  }
  if (repl.live !== true) return fail("c7 replacement is not live at snapshot", R);
  if (repl.openOrd === null || !pos(repl.openOrd)) return fail("c7 replacement never natively opened", R);
  if (repl.errorOrd !== null || repl.errorCount !== 0) return fail("c7 replacement recorded an error (must be clean)", R);
  if (repl.closeOrd !== null) return fail("c7 replacement already closed (must be the live socket)", R);
  // The replacement NEVER closed: its close code is null (it is the live socket).
  if (repl.closeCode !== null) return fail("c7 replacement recorded a close code (must be null — it never closed)", R);
  for (const a of attempts) {
    if (a !== repl && a.live !== false) {
      return fail(`c7 attempt ${a.connOrd} is live but is not the replacement`, R);
    }
  }
  if (!(repl.openOrd > old.closeOrd)) return fail("c7 replacement did not open after the old close", R);
  const upgradedAfter = attempts
    .filter((a) => a.openOrd !== null && a.openOrd > old.closeOrd)
    .sort((x, y) => x.openOrd - y.openOrd);
  if (upgradedAfter.length === 0 || upgradedAfter[0] !== repl) {
    return fail("c7 the replacement is not the FIRST native open after the old close (extra upgraded socket)", R);
  }
  // The replacement is the VERY NEXT upgrade after the command socket: its
  // sequential upgrade index is exactly old.upgradeIdx + 1 (no socket upgraded
  // between the command socket's open and the replacement's open).
  if (repl.upgradeIdx !== old.upgradeIdx + 1) {
    return fail(`c7 repl: upgrade index ${String(repl.upgradeIdx)} is not the command socket's ${String(old.upgradeIdx)} + 1`, R);
  }
  // (9) EVERY attempt strictly between old and the replacement must be a FAILED
  //     PRE-OPEN attempt: created < error < close < next creation, numeric close
  //     code, exactly one error, NO open/upgrade/Hello/Welcome, no frames, no
  //     drop, not live. Anything else (overlap / upgraded / reclosed) fails.
  const intermediates = attempts
    .filter((a) => a.connOrd > old.connOrd && a.connOrd < repl.connOrd)
    .sort((x, y) => x.connOrd - y.connOrd);
  for (let i = 0; i < intermediates.length; i++) {
    const a = intermediates[i];
    const next = i + 1 < intermediates.length ? intermediates[i + 1] : repl;
    if (!ordLess(old.closeOrd, a.createdOrd)) return fail(`c7 intermediate ${a.connOrd}: created before the old close (overlap)`, R);
    if (!ordLess(a.createdOrd, a.errorOrd)) return fail(`c7 intermediate ${a.connOrd}: create is not before error`, R);
    if (!ordLess(a.errorOrd, a.closeOrd)) return fail(`c7 intermediate ${a.connOrd}: error is not before close`, R);
    if (!ordLess(a.closeOrd, next.createdOrd)) return fail(`c7 intermediate ${a.connOrd}: did not close before the next attempt was created`, R);
    if (!pos(a.closeCode)) return fail(`c7 intermediate ${a.connOrd}: close code is not numeric`, R);
    if (a.errorCount !== 1) return fail(`c7 intermediate ${a.connOrd}: error count is not exactly 1`, R);
    if (a.openOrd !== null || a.upgradeIdx !== null || a.helloOrd !== null || a.welcomeOrd !== null) {
      return fail(`c7 intermediate ${a.connOrd}: openOrd/upgradeIdx/helloOrd/welcomeOrd must be exactly null`, R);
    }
    if (a.helloSent !== false || a.welcomeRecv !== false) {
      return fail(`c7 intermediate ${a.connOrd}: Hello/Welcome marker is set`, R);
    }
    // A failed pre-open attempt carries NO wire evidence: no version fields, no
    // m2: prefix, no Hello/Welcome counts (it never authenticated).
    if (a.helloVersion !== null || a.welcomeVersion !== null || a.helloM2Prefix !== null) {
      return fail(`c7 intermediate ${a.connOrd}: recorded wire version/prefix (must be null)`, R);
    }
    if (a.helloCount !== 0 || a.welcomeCount !== 0) {
      return fail(`c7 intermediate ${a.connOrd}: recorded Hello/Welcome counts (must be 0)`, R);
    }
    if (a.inFrames !== 0 || a.outFrames !== 0) return fail(`c7 intermediate ${a.connOrd}: carried app frames`, R);
    if (a.dropCloseOrd !== null || a.dropCommandId !== null) return fail(`c7 intermediate ${a.connOrd}: recorded a drop`, R);
    if (a.live !== false) return fail(`c7 intermediate ${a.connOrd}: still live`, R);
  }
  // (9b) The pending drop at the OLD close must strictly PRECEDE the creation of
  //      the FIRST subsequent attempt — even when there is NO intermediate (the
  //      replacement is then the first subsequent attempt). The drop is recorded
  //      inside the close handler; the next constructor (reconnect) happens only
  //      after it. Placed AFTER the overlap checks (8)/(9) so the more specific
  //      overlap reasons fire first for a genuinely-early creation.
  const afterOld = attempts
    .filter((a) => a.connOrd > old.connOrd)
    .sort((x, y) => x.connOrd - y.connOrd);
  const firstSubsequent = afterOld.length > 0 ? afterOld[0] : null;
  if (firstSubsequent !== null && !(old.dropCloseOrd < firstSubsequent.createdOrd)) {
    return fail("c7 old: pending drop ordinal is not before the first subsequent attempt creation", R);
  }
  // (10) REPLACEMENT real ProtocolClient order: create < open < Hello < lookup <
  //      Welcome(actor) < receipt. onOpen sends Hello THEN LookupReceipt
  //      SYNCHRONOUSLY, before the inbound Welcome — so the lookup PRECEDES the
  //      Welcome (we NEVER claim the Welcome precedes the lookup).
  if (!ordLess(repl.createdOrd, repl.openOrd)) return fail("c7 repl: create is not before native open", R);
  if (!ordLess(repl.openOrd, repl.helloOrd)) return fail("c7 repl: native open is not before Hello", R);
  if (!ordLess(repl.helloOrd, lookup.ord)) return fail("c7 repl: Hello is not before the lookup (onOpen sends Hello THEN LookupReceipt)", R);
  if (!ordLess(lookup.ord, repl.welcomeOrd)) return fail("c7 repl: the lookup is not before Welcome", R);
  if (!ordLess(repl.welcomeOrd, receipt.ord)) return fail("c7 repl: Welcome is not before the receipt", R);
  if (repl.helloSent !== true || repl.welcomeRecv !== true) {
    return fail("c7 repl: not Hello/Welcome authenticated", R);
  }
  // EXACTLY ONE valid Hello and ONE Welcome (the expected actor) on the
  // REPLACEMENT too — each counted exactly once (a replayed Hello/Welcome fails).
  if (repl.helloCount !== 1 || repl.welcomeCount !== 1) {
    return fail(`c7 repl: expected EXACTLY ONE Hello and ONE Welcome (hello=${repl.helloCount}, welcome=${repl.welcomeCount})`, R);
  }
  // PER-SOCKET wire proof on the REPLACEMENT: the ACTUAL top-level version field
  // 'v' of BOTH the Hello and the Welcome is Protocol.Version (1), and the
  // Hello carried the m2: clientId prefix — each captured on THIS attempt.
  if (repl.helloVersion !== 1 || repl.welcomeVersion !== 1) {
    return fail(`c7 repl: wire version is not Protocol.Version 1 (hello=${String(num(repl.helloVersion))}, welcome=${String(num(repl.welcomeVersion))})`, R);
  }
  if (repl.helloM2Prefix !== true) {
    return fail("c7 repl: Hello clientId does not carry the m2: prefix", R);
  }
  if (repl.welcomeActor !== expectedActor) return fail("c7 repl: Welcome actor is not the expected actor", R);
  // lookup + receipt on the EXACT SAME replacement socket.
  if (lookup.connOrd !== repl.connOrd) {
    return fail(`c7 lookup was not on the replacement socket (${String(lookup.connOrd)} != ${repl.connOrd})`, R);
  }
  if (receipt.connOrd !== repl.connOrd) {
    return fail(`c7 receipt was not on the replacement socket (${String(receipt.connOrd)} != ${repl.connOrd})`, R);
  }
  // (11) the replacement carried a fresh ordered Watch->Opened->Ready triple
  //      DRIVEN by the Welcome: Welcome < watch < opened < ready. The receipt's
  //      position vs the window triple is NOT imposed.
  if (triple === null || typeof triple !== "object") return fail("c7 replacement window triple missing", R);
  if (triple.connOrd !== repl.connOrd) {
    return fail(`c7 window triple was not on the replacement socket (${String(triple.connOrd)} != ${repl.connOrd})`, R);
  }
  if (!pos(triple.watchOrd) || !pos(triple.openedOrd) || !pos(triple.readyOrd)) {
    return fail("c7 window triple ordinals are not positive safe integers", R);
  }
  if (!ordLess(repl.welcomeOrd, triple.watchOrd)) return fail("c7 Welcome is not before the window watch", R);
  if (!ordLess(triple.watchOrd, triple.openedOrd) || !ordLess(triple.openedOrd, triple.readyOrd)) {
    return fail("c7 replacement window triple is not ordered watch < opened < ready", R);
  }
  // (12) the GLOBAL settlement order tying the two sockets: command < held
  //      result < old close < lookup < receipt (the loss precedes settlement).
  if (!(ordLess(command.ord, heldResult.ord) && ordLess(heldResult.ord, old.closeOrd)
        && ordLess(old.closeOrd, lookup.ord) && ordLess(lookup.ord, receipt.ord))) {
    return fail("c7 global ordinal order violated (command < result < close < lookup < receipt)", R);
  }
  // (13) NO ordinal collisions among the settlement events: even though the
  //      receipt's position vs the window triple is UNRESTRICTED, their ordinals
  //      must all be DISTINCT (the shared monotonic counter guarantees it; we
  //      verify it — a collision would make the order claim unsound).
  const settleOrds = [command.ord, heldResult.ord, lookup.ord, receipt.ord,
                      triple.watchOrd, triple.openedOrd, triple.readyOrd];
  if (new Set(settleOrds).size !== settleOrds.length) {
    return fail("c7 settlement ordinal collision (command/result/lookup/receipt/watch/opened/ready must be distinct)", R);
  }
  // SUCCESS — bounded SAFE evidence (allowlisted numeric/boolean ONLY; never
  // strings/payloads/URLs/getters/raw frames). The skipped constructor ordinals
  // and their numeric/boolean fields evidence WHY each was not upgraded.
  return {
    ok: true,
    reason: "c7 socket sequence proven: old live-open socket (create<open<Hello<Welcome(actor)<command<held<close<drop) -> first next native-open replacement (create<open<Hello<lookup>Welcome(actor)<receipt, Welcome<watch<opened<ready) -> lookup/receipt on the same replacement",
    evidence: {
      ...safeDiag(R),
      oldConnOrd: num(old.connOrd), oldUpgradeIdx: num(old.upgradeIdx),
      oldCloseOrd: num(old.closeOrd), oldCloseCode: num(old.closeCode),
      oldHelloOrd: num(old.helloOrd), oldWelcomeOrd: num(old.welcomeOrd),
      oldDropCloseOrd: num(old.dropCloseOrd),
      replacementConnOrd: num(repl.connOrd), replacementUpgradeIdx: num(repl.upgradeIdx),
      replacementOpenOrd: num(repl.openOrd),
      replacementHelloOrd: num(repl.helloOrd), replacementWelcomeOrd: num(repl.welcomeOrd),
      intermediateCount: num(intermediates.length),
      skippedOrdinals: intermediates.map((a) => ({
        connOrd: num(a.connOrd), createdOrd: num(a.createdOrd), errorOrd: num(a.errorOrd),
        errorCount: num(a.errorCount), closeOrd: num(a.closeOrd), closeCode: num(a.closeCode),
        openOrd: null, inFrames: num(a.inFrames), outFrames: num(a.outFrames),
        helloSent: bool(a.helloSent), welcomeRecv: bool(a.welcomeRecv), live: bool(a.live),
      })),
    },
  };
}

// Selection pin parsing (c3/c10) ----------------------------------------------
// Parse the inspector summary into its EXACT parts: "Selected <id>
// [(conversation <c>)] at observed revision <rev>." The pin must be the SAME
// captured value across HMR — matching "any digits" is not proof.
const readSelectionState = (page) => page.evaluate(() => {
  const el = document.querySelector("[data-inspector='true'] .summary");
  const text = el ? el.textContent : null;
  if (text === null) return null;
  const m = text.match(/^Selected (.+?)(?: \(conversation (.+?)\))? at observed revision (\d+)\.$/);
  if (!m) return { raw: text, parsed: false };
  return { id: m[1], conversation: m[2] ?? null, pin: m[3], parsed: true };
});
// Wait for the pinned summary of the expected row (the inspector is fed by an
// async resolve; never read a transient "No conversation selected.").
// waitFor THROWS on timeout (fail closed); the label names the phase.
const waitSelectionState = (page, expectId, phase, timeoutMs = 30000) => waitFor(
  `pinned selection ${expectId} (${phase})`, async () => {
    const st = await readSelectionState(page);
    return st && st.parsed && st.id === expectId ? st : false;
  }, { timeoutMs, intervalMs: 500 });

// M7 claim-race helpers (c4/c5 + c7) ----------------------------------------
// Await the EXACT conv-oak-target row badge (owner attribute + revision) on
// one tab. The frozen badge contract: the owner attribute is EMPTY ("") for
// a free authorized row. Genuine propagation is AWAITED, never a transient
// read; waitFor THROWS on timeout (fail closed).
const waitBadge = (b, owner, rev, phase, timeoutMs = 30000) => waitFor(
  `badge ${owner === "" ? "free" : owner}/${rev} (${phase})`, async () => {
    const revText = await b.page
      .locator("[data-node='conv-oak-target'] [data-claim-rev]")
      .getAttribute("data-claim-rev").catch(() => null);
    const ownerText = await b.page
      .locator("[data-node='conv-oak-target'] [data-claim-owner]")
      .getAttribute("data-claim-owner").catch(() => null);
    return revText === rev && ownerText === owner ? true : false;
  }, { timeoutMs, intervalMs: 300 });

// The claim-owner attribute of the row with the given node id (null when the
// row or its claim badge is absent) — the FREE-root gate for c10's HMR proof.
const readRowOwner = (page, rowId) => page.evaluate((id) => {
  const row = document.querySelector(`[data-m2-id="${id}"]`);
  if (row === null) return null;
  const owner = row.querySelector("[data-claim-owner]");
  return owner === null ? null : owner.getAttribute("data-claim-owner");
}, rowId);

// Drive a tab to an EXACT pinned revision through REAL controls only: the
// explicit Refresh while it is the valid action, else re-select the row.
// Never a script-side pin write, never a forced click. Bounded; fail closed
// on timeout (waitFor-style polling; the action repeats every 3s).
async function ensurePinnedTo(b, expectedPin, phase, timeoutMs = 30000) {
  await ensureListView(b.page, { rowSelector: "[data-node]", timeoutMs });
  await b.page.waitForSelector("[data-node='conv-oak-target'][data-selected='true']",
    { timeout: timeoutMs });
  const deadline = Date.now() + timeoutMs;
  let nextAction = 0;
  for (;;) {
    const st = await readSelectionState(b.page);
    if (st && st.parsed && st.id === "n-oak-a" && st.pin === expectedPin) return st;
    if (Date.now() > deadline) {
      throw new Error(`${phase}: selection never reached pinned revision ${expectedPin}`);
    }
    if (Date.now() >= nextAction) {
      const refresh = b.page.locator("[data-action='refresh-selection']");
      const refreshUsable = (await refresh.isVisible().catch(() => false))
        && (await refresh.isEnabled().catch(() => false));
      if (refreshUsable) await refresh.click();
      else await b.page.click("[data-node='conv-oak-target']");
      nextAction = Date.now() + 3000;
    }
    await delay(500);
  }
}

// Arm ben's OUTBOUND hold and click his REAL enabled Claim button; await
// until the genuine frame is held (NEVER sent, NEVER counted). Bounded and
// fail closed: a missing/disabled control, a hold that never lands, or a
// hold counted as a send ALL throw. Disarms after the hold lands (exactly
// ONE frame is ever held per arming). Counters are DELTA-checked (the hold
// fields are cumulative across the run).
async function holdBenClaim(ben, phase, timeoutMs = 20000) {
  const claim = ben.page.locator("[data-action='claim']");
  assert(await claim.isVisible(), `${phase}: ben's Claim control is not VISIBLE`);
  assert(await claim.isEnabled(), `${phase}: ben's Claim control is not ENABLED`);
  const base = await ben.page.evaluate(() => ({
    claims: (window.__dfWs.commandMeta ?? [])
      .filter((c) => c.key === "claimConversation").length,
    held: window.__dfWs.heldOutboundCount,
    released: window.__dfWs.heldOutboundReleased,
    closed: window.__dfWs.heldOutboundClose,
  }));
  await ben.setHoldOutbound(true);
  await claim.click();
  await waitFor(`${phase}: ben's genuine claim frame held outbound`, async () => {
    const pending = await ben.holdPending();
    const now = await ben.page.evaluate(() =>
      (window.__dfWs.commandMeta ?? [])
        .filter((c) => c.key === "claimConversation").length);
    return pending && now === base.claims ? true : false;
  }, { timeoutMs, intervalMs: 200 });
  await ben.setHoldOutbound(false); // disarm: exactly ONE frame is held
  const ev = await ben.page.evaluate(() => ({
    held: window.__dfWs.heldOutboundCount,
    released: window.__dfWs.heldOutboundReleased,
    closed: window.__dfWs.heldOutboundClose,
    meta: window.__dfWs.heldOutboundMeta,
  }));
  assert(ev.held === base.held + 1,
    `${phase}: expected exactly ONE additionally held claim frame (${base.held} -> ${ev.held})`);
  assert(ev.released === base.released && ev.closed === base.closed,
    `${phase}: hold leaked before release (released=${ev.released} closed=${ev.closed})`);
  assert(ev.meta !== null && ev.meta.key === "claimConversation"
      && ev.meta.conversationId === "conv-oak-target",
    `${phase}: the held frame is not the genuine conv-oak-target claim`);
  return ev;
}

// Release the held bytes UNMODIFIED — exactly once, bounded. Fail closed
// when nothing is held or the release count moved more than once.
async function releaseHeldClaim(ben, phase) {
  const base = await ben.page.evaluate(() => window.__dfWs.heldOutboundReleased);
  const ok = await ben.releaseHeldOutbound();
  assert(ok, `${phase}: no held outbound claim frame to release`);
  const after = await ben.page.evaluate(() => window.__dfWs.heldOutboundReleased);
  assert(after === base + 1,
    `${phase}: hold released ${after - base} times (expected exactly 1)`);
}

// c10 visible-checkpoint helpers -----------------------------------------------
// readVisibleSnapshot: the MEASURED visible state of the SAME #forest active
// DOM window — ordered band-list ids + parsed visible-slots geometry + the
// live/full probes. Scoped to #forest[data-m2='active'] (never a stale or
// secondary surface). Numeric probes are parsed to real numbers in-page.
const readVisibleSnapshot = (page) => page.evaluate(() => {
  const forest = document.querySelector("#forest[data-m2='active']");
  const el = forest === null ? null : forest.querySelector("[data-region='progressive']");
  const bandList = forest === null ? null : forest.querySelector(".band-list");
  if (el === null || bandList === null) return null;
  const ids = Array.from(bandList.querySelectorAll(".card")).map((c) => c.getAttribute("data-m2-id"));
  const vs = el.getAttribute("data-visible-slots") || "";
  const m = vs.match(/^(\d+)-(\d+)\|pitch=([\d.eE+-]+)\|origin=([\d.eE+-]+)$/);
  const numOr = (v) => (v === null ? null : Number(v));
  return {
    ids, parsed: m !== null,
    generation: el.getAttribute("data-generation"),
    phase: el.getAttribute("data-phase"), stage: el.getAttribute("data-stage"),
    retained: el.getAttribute("data-retained-bytes"),
    worldTop: numOr(el.getAttribute("data-world-top")),
    windowOriginY: numOr(el.getAttribute("data-window-origin-y")),
    cameraScale: numOr(el.getAttribute("data-camera-scale")),
    cameraX: numOr(el.getAttribute("data-camera-x")),
    cameraY: numOr(el.getAttribute("data-camera-y")),
    visibleSlots: vs,
    bandKind: bandList.getAttribute("data-band-kind"),
    bandStage: bandList.getAttribute("data-band-stage"),
    from: m === null ? null : Number(m[1]), until: m === null ? null : Number(m[2]),
    pitch: m === null ? null : Number(m[3]), origin: m === null ? null : Number(m[4]),
  };
});
// assertVisibleCheckpoint: live/full with real labels, positive bounded
// retained, genuine finite measured camera numbers (scale > 0), a REAL
// nonempty visible range (until > from) rendered by a band list with EXACTLY
// that cardinality — unique, ordered, nonempty ids (first visible id
// included; no duplicates/placeholders) — and origin == window-origin-y
// within 2px. A transient remount placeholder never passes.
const assertVisibleCheckpoint = (vis, label) => {
  assert(vis !== null, `${label}: progressive probes missing`);
  assert(vis.phase === "live", `${label}: progressive surface not LIVE (phase=${vis.phase})`);
  assert(vis.stage === "full", `${label}: progressive surface not at full stage (stage=${vis.stage})`);
  assert(vis.bandKind === "labels", `${label}: band list not rendering full labels (band-kind=${vis.bandKind})`);
  assert(vis.bandStage === "full", `${label}: band list stage not full (band-stage=${vis.bandStage})`);
  const retained = Number(vis.retained);
  assert(Number.isFinite(retained) && retained > 0 && retained <= 32 * 1024 * 1024,
    `${label}: retained bytes must be positive and bounded <= 32 MiB: ${vis.retained}`);
  for (const k of ["worldTop", "windowOriginY", "cameraScale", "cameraX", "cameraY"]) {
    assert(Number.isFinite(vis[k]), `${label}: camera probe ${k} not a real finite number: ${vis[k]}`);
  }
  assert(vis.cameraScale > 0, `${label}: camera scale not positive: ${vis.cameraScale}`);
  assert(vis.parsed,
    `${label}: data-visible-slots is not the measured FROM-UNTIL|pitch|origin form: ${vis.visibleSlots}`);
  assert(vis.pitch !== null && Number.isFinite(vis.pitch) && vis.pitch > 0,
    `${label}: visible-slots pitch not positive: ${vis.visibleSlots}`);
  assert(vis.until > vis.from, `${label}: visible range empty (until=${vis.until} !> from=${vis.from})`);
  assert(Array.isArray(vis.ids) && vis.ids.length > 0, `${label}: band list rendered no rows`);
  assert(vis.ids.length === vis.until - vis.from,
    `${label}: band list rendered ${vis.ids.length} rows != visible range ${vis.until - vis.from}`);
  assert(vis.ids.every((id) => typeof id === "string" && id.length > 0),
    `${label}: band list has empty/non-string row ids`);
  assert(new Set(vis.ids).size === vis.ids.length,
    `${label}: band list has DUPLICATE row ids: ${JSON.stringify(vis.ids.slice(0, 8))}`);
  assert(Math.abs(vis.origin - vis.windowOriginY) <= 2,
    `${label}: visible-slots origin ${vis.origin} != window-origin-y ${vis.windowOriginY} (>2px)`);
};
// The measured screen offset of the FIRST visible slot (the codebase's
// localCamera model): (slot*pitch + origin - worldTop) * scale.
const visibleScreenOffset = (vis) =>
  (vis.from * vis.pitch + vis.origin - vis.worldTop) * vis.cameraScale;
// Stable ordered visible ids across HMR (first visible id included).
const assertStableVisibleIds = (vis, pre, label) => {
  assert(vis.ids.length === pre.ids.length
      && vis.ids.every((id, i) => id === pre.ids[i]),
    `${label}: ordered visible ids changed across HMR: ${JSON.stringify(pre.ids)} -> ${JSON.stringify(vis.ids)}`);
};
// Stable first-slot screen offset across HMR within the codebase's own
// "<=2px DOM rounding" budget.
const assertScreenOffsetStable = (vis, pre, label, tolPx = 2) => {
  const offPre = visibleScreenOffset(pre);
  const off = visibleScreenOffset(vis);
  assert(Number.isFinite(off) && Math.abs(off - offPre) <= tolPx,
    `${label}: first-visible-slot screen offset drifted ${Math.abs(off - offPre)}px (> ${tolPx}): ${offPre} -> ${off}`);
};

async function runChecks({ ana, ben, viteUrl, serverPort }) {
  const serverUrl = `http://127.0.0.1:${serverPort}`;

  // ---- c1: one ACTIVE server stream & subscription per tab; C's routes/statuses.
  await record("c1", "one active server stream + ONE active M2 window subscription per tab; routes match C's API", async () => {
    const subA = await ana.page.getAttribute("[data-connection]", "data-subscription");
    const subB = await ben.page.getAttribute("[data-connection]", "data-subscription");
    assert(subA && subB, `window subscription ids missing (ana=${subA} ben=${subB})`);
    assert(subA !== subB, `window subscriptions not unique: ${subA} == ${subB}`);
    // Capability + wire truth per tab: m2:-prefixed hello negotiated via
    // m2.supported; the LIVE socket received real m2.opened/m2.ready frames for
    // the tab's window subId; NO legacy M1 subscription exists on the
    // progressive surface (no M1 watch, no M1 opened/ready).
    for (const [name, b, sub] of [["ana", ana, subA], ["ben", ben, subB]]) {
      const s = await wsSnapshot(b);
      assert(s.live === 1, `${name}: ${s.live} live WebSocket streams (expected exactly 1)`);
      assert(s.helloM2Prefix === true,
        `${name}: hello clientId lacks the m2: capability prefix (bounded boolean evidence)`);
      assert(s.m2Supported >= 1, `${name}: no m2.supported received after welcome`);
      assert(s.m2WatchSends >= 1, `${name}: no m2.watch sent on the live stream`);
      assert(s.m2Opened >= 1, `${name}: no m2.opened frame received`);
      assert(s.m2Ready >= 1, `${name}: no m2.ready frame received (window not active server-side)`);
      assert(s.m2LastWindowSubId === sub,
        `${name}: m2 window subId ${s.m2LastWindowSubId} != client subscription ${sub}`);
      assert(s.watchSends === 0 && s.openedFrameCount === 0
        && s.lastOpenedSubId === null,
        `${name}: legacy M1 subscription present on the progressive surface ` +
        `(watch=${s.watchSends} opened=${s.openedFrameCount} lastOpened=${s.lastOpenedSubId})`);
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
  // The M2 row's data-selected is driven by m2Selection (set SYNCHRONOUSLY on
  // click), but the inspector .summary is driven by model.selection, which
  // selectM2Node CLEARS and only refills when the async m2.resolve round-trip
  // applies the resolved target — so a one-shot .summary read right after
  // data-selected races the resolve and captures the transient "No conversation
  // selected.". AWAIT the EXACT resolved pin on BOTH tabs (bounded
  // waitSelectionState: the parsed summary must be EXACTLY id n-oak-a +
  // conversation conv-oak-target + pin "7") BEFORE the HMR marker edit — never
  // a one-shot read.
  await ana.page.click("[data-node='conv-oak-target']");
  await ana.page.waitForSelector("[data-node='conv-oak-target'][data-selected='true']", { timeout: 10000 });
  await ben.page.click("[data-node='conv-oak-target']");
  await ben.page.waitForSelector("[data-node='conv-oak-target'][data-selected='true']", { timeout: 10000 });
  const selAna = await waitSelectionState(ana.page, "n-oak-a", "pre-c2-setup");
  assert(selAna.conversation === "conv-oak-target",
    `ana: canonical conversation mismatch: ${selAna.conversation}`);
  assert(selAna.pin === "7", `ana's pin is not 7: ${selAna.pin}`);
  const selBen = await waitSelectionState(ben.page, "n-oak-a", "pre-c2-setup");
  assert(selBen.conversation === "conv-oak-target",
    `ben: canonical conversation mismatch: ${selBen.conversation}`);
  assert(selBen.pin === "7", `ben's pin is not 7: ${selBen.pin}`);

  // ---- c2/c3: label-change HMR with anchor + EXACT pin preservation.
  const marker = `hmr-marker-${runId}`;
  // M7: the HMR label anchor is the ACTUAL Claim button source —
  // M7ClaimControls.scala (the frozen `button[data-action="claim"]` label),
  // NOT ForestApp.scala (the phrase lives in a doc comment there only).
  const claimControls = path.join(copyDir, "browser/src/main/scala/darkforest/browser/M7ClaimControls.scala");
  const originalApp = readFileSync(claimControls, "utf8");
  // Replace the QUOTED BUTTON LABEL only — the doc comments carry the same
  // phrase with different terminators (no comma), so anchor on the
  // comma-terminated string literal.
  const labelAnchor = '"Claim in DarkForest",';
  assert(originalApp.split(labelAnchor).length === 2,
    "button label anchor not unique in M7ClaimControls.scala");
  // Baselines MUST be measured BEFORE the marker edit kicks off the HMR cycle,
  // so navBefore/mountsBefore/wsBefore are the true pre-change state. Capturing
  // them after the write races the rebuild/remount the edit triggers (a fast
  // rebuild could already have replaced the module, poisoning the baseline).
  const navBefore = { ana: ana.navCount(), ben: ben.navCount() };
  const mountsBefore = { ana: await ana.mountCount(), ben: await ben.mountCount() };
  const wsBefore = { ana: await wsSnapshot(ana), ben: await wsSnapshot(ben) };
  // Pre-edit window epoch baselines (CURRENT sub/gen + per-array event offsets)
  // — the HMR remount below must produce a strictly-later ordered triple.
  const epochBefore = { ana: windowEpochBaseline(wsBefore.ana), ben: windowEpochBaseline(wsBefore.ben) };
  writeFileSync(claimControls, originalApp.replace(labelAnchor, `"Claim in DarkForest ${marker}",`));

  await record("c2", "label-change HMR mounts the new module in BOTH tabs without navigation", async () => {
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
      const pre = wsBefore[name];
      // AWAIT the fresh live state after the real HMR remount (waitFor, not a
      // one-shot assert — old-socket-closed / new-socket-opening is a transition):
      // exactly one live stream and a NEW WebSocket (the remount creates a new
      // M2Stream instance; the old socket is closed, never reused).
      await waitFor(async () => {
        const s = await wsSnapshot(b);
        return s.live === 1 && s.opens > pre.opens && s.m2WatchSends > pre.m2WatchSends
          && s.m2Opened > pre.m2Opened && s.m2Ready > pre.m2Ready ? s : false;
      }, { timeoutMs: 30000, intervalMs: 500 });
      // The REUSABLE epoch proof: a STRICTLY LATER real watch->opened->ready
      // TRIPLE (shared monotonic ordinals, SAME sub+generation) matching the
      // live DOM subscription AND the progressive generation probe; the tab
      // generation strictly advanced; the HMR subId may have changed.
      const triple = await awaitFreshWindowTriple(b, epochBefore[name], { timeoutMs: 30000 });
      const s = await wsSnapshot(b);
      assert((s.m2WindowSubIds ?? []).includes(triple.sub),
        `${name}: proven triple subId ${triple.sub} is not a recorded window subId`);
      assert(s.watchSends === 0, `${name}: legacy M1 Watch appeared on the progressive surface`);
    }
    return { marker, navBefore, navAfter: { ana: ana.navCount(), ben: ben.navCount() },
             mountsBefore, mountsAfter: { ana: await ana.mountCount(), ben: await ben.mountCount() },
             wsBefore, wsAfter: { ana: await wsSnapshot(ana), ben: await wsSnapshot(ben) } };
  });

  await record("c3", "selection anchor + EXACT pinned observed revision (7) survive HMR remount", async () => {
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      // M6 navigation: the c2 HMR remount above rebuilt the surface — ensure
      // the row list is open through the REAL control (persisted state; no-op
      // when rows render directly) BEFORE the selected-row wait.
      await ensureListView(b.page, { rowSelector: "[data-node]", timeoutMs: 30000 });
      await b.page.waitForSelector("[data-node='conv-oak-target'][data-selected='true']", { timeout: 30000 });
      // The progressive surface pins the selection immediately but feeds the
      // inspector from the async resolve: wait for the PINNED summary, never a
      // transient "No conversation selected.". EXACT parts required — the
      // selected root node id (n-oak-a), its canonical conversation
      // (conv-oak-target) and pinned revision 7 — a revision regex alone is
      // NOT proof.
      const sel = await waitSelectionState(b.page, "n-oak-a", "c3");
      assert(sel.conversation === "conv-oak-target",
        `${name}: canonical conversation mismatch: ${sel.conversation}`);
      assert(sel.pin === "7", `${name}: pinned revision mismatch (expected exact 7): ${sel.pin}`);
    }
    const anaSummary = (await ana.page.textContent(".summary")).trim();
    const benSummary = (await ben.page.textContent(".summary")).trim();
    const expectedSummary = "Selected n-oak-a (conversation conv-oak-target) at observed revision 7.";
    assert(anaSummary === expectedSummary, `ana summary mismatch: ${anaSummary}`);
    assert(benSummary === expectedSummary, `ben summary mismatch: ${benSummary}`);
    return { anaSummary, benSummary };
  });

  // Restore the label source and wait for THAT HMR cycle to actually remount both
  // tabs (mount counter delta), so c4's claim click can never race the remount.
  // The restore baseline is measured BEFORE the restore edit kicks off that HMR
  // cycle, so it is the true pre-restore-remount mount count.
  const mountsBeforeRestore = { ana: await ana.mountCount(), ben: await ben.mountCount() };
  writeFileSync(claimControls, originalApp);
  await waitFor(async () =>
    (await ana.mountCount()) > mountsBeforeRestore.ana &&
    (await ben.mountCount()) > mountsBeforeRestore.ben ? true : false,
    { timeoutMs: 150000, intervalMs: 1000 });
  for (const b of [ana, ben]) {
    await b.page.waitForFunction(
      () => document.querySelectorAll("[data-action='claim']").length > 0, null, { timeout: 30000 });
    await b.page.waitForSelector("[data-connection='connected']", { timeout: 30000 });
    // M6 navigation: the restore HMR remount rebuilt the surface — ensure the
    // row list is open through the REAL control (persisted state) BEFORE the
    // c4/c5 badge waits read rows.
    await ensureListView(b.page, { rowSelector: "[data-node]", timeoutMs: 30000 });
  }
  // The restore remount re-resolves the selection ASYNCHRONOUSLY (the same
  // m2Selection-vs-model.selection flow as the initial setup): AWAIT the EXACT
  // resolved pins on BOTH tabs (id n-oak-a + conversation conv-oak-target +
  // pin "7") BEFORE Ana's c4 mutation, so Ben is truly pinned at 7 before the
  // c5 claim race — plus the existing connected/button checks above — never a
  // one-shot .summary read.
  const selAnaRestore = await waitSelectionState(ana.page, "n-oak-a", "post-c3-restore");
  assert(selAnaRestore.conversation === "conv-oak-target",
    `ana: canonical conversation mismatch after restore: ${selAnaRestore.conversation}`);
  assert(selAnaRestore.pin === "7", `ana: pin is not 7 after restore: ${selAnaRestore.pin}`);
  const selBenRestore = await waitSelectionState(ben.page, "n-oak-a", "post-c3-restore");
  assert(selBenRestore.conversation === "conv-oak-target",
    `ben: canonical conversation mismatch after restore: ${selBenRestore.conversation}`);
  assert(selBenRestore.pin === "7", `ben: pin is not 7 after restore: ${selBenRestore.pin}`);

  // ---- c4/c5: the GENUINE enabled-Claim conflict at conv-oak-target
  // rev 7 -> 8. Ben's ONE real outgoing claim frame (his REAL enabled
  // Claim button, pinned 7) is held temporarily UNTOUCHED by the wire
  // wrapper — never sent, never counted — while Ana's real claim wins and
  // the EXACT ana/8 badge propagates to BOTH tabs; the held bytes are then
  // released UNMODIFIED, so Ben's stale claim genuinely conflicts. No
  // forced click, no mock, no synthetic replacement.
  await record("c4", "ana claims conv-oak-target while ben's genuine claim is held outbound: exact scoped revision 8 + owner ana", async () => {
    // Ben's REAL enabled claim, held outbound (bounded; fail closed; the
    // frame is never sent/counted while held).
    const holdEv = await holdBenClaim(ben, "c4");
    // Ana's REAL enabled claim wins.
    const anaClaim = ana.page.locator("[data-action='claim']");
    assert(await anaClaim.isVisible(), "c4: ana's Claim control is not visible");
    assert(await anaClaim.isEnabled(), "c4: ana's Claim control is not enabled");
    await anaClaim.click();
    // EXACT ana/8 badge on ana's tab, then PROPAGATED to ben's tab.
    await waitBadge(ana, "ana", "8", "c4 ana badge");
    await waitBadge(ben, "ana", "8", "c4 propagated badge");
    // Release the held bytes IMMEDIATELY, UNMODIFIED — exactly once.
    await releaseHeldClaim(ben, "c4");
    // The released frame counted EXACTLY like a real send (one command,
    // observedRev 7 — ben's stale pin), on ben's live socket.
    const benCmds = await ben.page.evaluate(() => window.__dfWs.commandMeta.slice());
    const releasedCmd = benCmds[benCmds.length - 1];
    assert(releasedCmd.key === "claimConversation",
      `c4: released frame is not a claim: ${releasedCmd.key}`);
    assert(releasedCmd.conversationId === "conv-oak-target",
      `c4: released frame target mismatch: ${releasedCmd.conversationId}`);
    assert(releasedCmd.observedRev === "7",
      `c4: released frame pin mismatch (expected the stale 7): ${releasedCmd.observedRev}`);
    // Ben's socket was NOT closed by the hold/release (genuine race on one
    // live stream, never a manufactured reconnect).
    const benSnap = await wsSnapshot(ben);
    assert(benSnap.live === 1, `c4: ben has ${benSnap.live} live streams after the race`);
    return { rev: "8", owner: "ana", ownerSeenByBen: true,
             heldMeta: holdEv.meta };
  });

  // ---- c5: ben (pinned at 7 BEFORE ana won) sees the conflict from his
  // RELEASED genuine stale claim, still pinned at 7. Then the REAL restore
  // flow: ana explicit Refresh + REAL Release rev 8 -> 9 on the same target;
  // BOTH tabs must see free 9; then re-select/Refresh BOTH to 9 and require
  // a VALID VISIBLE ENABLED Claim (free target, fresh pin). Only these
  // genuine mutations run until c7 — every later exact revision is +1 from
  // here (the c7 race adds the only further +1).
  await record("c5", "ben's released stale claim (pinned 7) genuinely conflicts without regressing the badge or his pin; real Release flow leaves both tabs free/9", async () => {
    // Ben's released stale claim (observedRev 7 vs live ana/8) settles as
    // a GENUINE conflict on his LIVE socket (no reconnect involved).
    const benPre = await wsSnapshot(ben);
    await waitFor(async () => {
      const notice = await ben.page.textContent(".notice:not(.m2-notice)");
      return notice && notice.trim().length > 0 ? notice : false;
    }, { timeoutMs: 30000 });
    const notice = (await ben.page.textContent(".notice:not(.m2-notice)")).trim();
    assert(/someone else claimed|conflict/i.test(notice), `unexpected ben notice: ${notice}`);
    // Ben's PIN stays at 7 (a conflict never recaptures it) and the badge stays ana/8.
    const summary = await ben.page.textContent(".summary");
    assert(/observed revision 7\b/.test(summary), `ben's pin moved after conflict: ${summary}`);
    const owner = await ana.page.locator("[data-node='conv-oak-target'] [data-claim-owner]")
      .getAttribute("data-claim-owner");
    const rev = await ana.page.locator("[data-node='conv-oak-target'] [data-claim-rev]")
      .getAttribute("data-claim-rev");
    assert(owner === "ana" && rev === "8", `badge regressed: owner=${owner} rev=${rev}`);
    // The conflict rode ben's LIVE socket (no close, one stream) — a
    // genuine wire conflict, never a manufactured reconnect.
    const benAfter = await wsSnapshot(ben);
    assert(benAfter.live === 1 && benAfter.closes === benPre.closes,
      `ben's socket churned during the genuine conflict (closes ${benPre.closes} -> ${benAfter.closes})`);
    // ---- REAL restore flow: ana explicit Refresh, then REAL Release.
    const anaRefresh = ana.page.locator("[data-action='refresh-selection']");
    assert(await anaRefresh.isVisible() && await anaRefresh.isEnabled(),
      "c5 restore: ana's explicit Refresh is not a valid action");
    await anaRefresh.click();
    // Await the RESOLVED re-pin (the resolve is async; a one-shot read could
    // still see the stale pin 7): poll until the summary shows pin EXACT 8.
    const selAnaRefresh = await waitFor("c5 restore ana re-pin to 8", async () => {
      const st = await readSelectionState(ana.page);
      return st && st.parsed && st.id === "n-oak-a" && st.pin === "8" ? st : false;
    }, { timeoutMs: 30000, intervalMs: 300 });
    const anaRelease = ana.page.locator("[data-action='release']");
    assert(await anaRelease.isVisible() && await anaRelease.isEnabled(),
      "c5 restore: ana's Release is not a valid action (self-owned fresh pin)");
    await anaRelease.click();
    // BOTH tabs see free 9 (owner attribute EMPTY, revision EXACT 9).
    await waitBadge(ana, "", "9", "c5 restore ana free9");
    await waitBadge(ben, "", "9", "c5 restore ben free9");
    // Re-select / explicit Refresh BOTH to pin 9; valid visible enabled Claim.
    await ensurePinnedTo(ana, "9", "c5 restore ana to 9");
    await ensurePinnedTo(ben, "9", "c5 restore ben to 9");
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      const claim = b.page.locator("[data-action='claim']");
      assert(await claim.isVisible(),
        `c5 restore: ${name}'s Claim is not VISIBLE on the free target`);
      assert(await claim.isEnabled(),
        `c5 restore: ${name}'s Claim is not ENABLED on the free target`);
    }
    return { notice, benPinAfter: summary.trim(), badgeOwner: owner, badgeRev: rev,
             restoredTo: "free/9", pinsAfterRestore: { ana: "9", ben: "9" },
             claimValidAfterRestore: true };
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
    // Capture the pid AT the same-pid assertion: a compatible body edit must hot-swap
    // on the SAME pid. Reading serverJvm.pid only at the end would capture the pid
    // AFTER the bounded restore restart below and falsely imply the swap restarted.
    const pidAfterHotSwap = serverJvm.pid;
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      const s = await wsSnapshot(b);
      assert(s.opens === wsBefore[name].opens && s.closes === wsBefore[name].closes,
        `${name}: WebSocket connections changed across the hot swap`);
      assert(s.live === 1, `${name}: ${s.live} live streams after hot swap`);
      assert(await b.mountCount() === mountsBefore[name],
        `${name}: browser remounted on a server-only edit`);
      const sub = await b.page.getAttribute("[data-connection]", "data-subscription");
      assert(sub === s.m2LastWindowSubId,
        `${name}: M2 window subscription changed across hot swap: ${sub} != ${s.m2LastWindowSubId}`);
      assert(s.m2Reset === 0, `${name}: unexpected m2.reset across hot swap`);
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
    // Fresh M2 readiness on ben's reconnect: the SAME M2Stream instance re-watches
    // (same window subId, NEW generation) and receives fresh m2.opened/m2.ready.
    await waitFor(async () => {
      const s = await wsSnapshot(ben);
      return s.m2Ready > benBefore.m2Ready && s.m2WatchSends > benBefore.m2WatchSends
        ? s : false;
    }, { timeoutMs: 30000 });
    const benReconnected = await wsSnapshot(ben);
    assert(benReconnected.live === 1, `ben: ${benReconnected.live} live streams after reconnect`);
    assert(benReconnected.m2Reset === 0, `ben: unexpected m2.reset after reconnect`);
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
    // The restore baseline MUST be captured BEFORE the restore write: the write
    // itself kicks off the HMR/compile cycle whose events are the baseline.
    const restoreEvents = watcher.events.length;
    writeFileSync(src, `${original}\n// c6 restore marker\n`);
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
    assertNotTearingDown("restart the server JVM after c6");
    await serverJvm.restart("restore healthy decision body after c6");
    await waitForHttp(`http://127.0.0.1:${serverPort}/dark-forest/ready`, { timeoutMs: 90000 });
    await delay(2000); // tabs reconnect with fresh auth before c7
    for (const b of [ana, ben]) {
      await b.page.waitForSelector("[data-connection='connected']", { timeout: 60000 });
    }

    const pidAfterRestore = serverJvm.pid;
    return { event, pidBefore, pidAfterHotSwap, pidAfterRestore,
             anaStreamUnchanged: true, benRefuseObserved: true,
             benBefore, benAfter, anaAfter, healthyBodyRestored: true };
  });

  // ---- c7: structural restart with an outstanding command issued BEFORE it.
  // Local closure variable: once seqProof is REACHED inside the check below it
  // holds EXACTLY seqProof's allowlisted numeric diagnostic (the ACTUAL
  // command/held/lookup/receipt ordinals). The failure-only provider returns it
  // VERBATIM; it falls back to a fresh wsSnapshot ONLY on EARLIER failures
  // (seqProof not yet reached). Declared here (outside both closures) so the
  // check and the provider share the SAME binding.
  let seqEvidence = null;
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

    // M7 GENUINE RACE (repeat on the SAME conv, both tabs at the EXACT
    // free pin 9 — explicit reselect if needed): ben's REAL enabled claim
    // (pinned 9) is held outbound UNTOUCHED, the existing incoming
    // delayResult is armed, Ana's real claim wins at EXACTLY rev 10, then
    // the ORIGINAL held bytes are released UNMODIFIED. Only the extra
    // genuine Release (8->9, c5 restore) + Claim (9->10, here) advance the
    // revision — every exact pin below is +2 from c5.
    await ensurePinnedTo(ana, "9", "c7 ana free pin 9");
    await ensurePinnedTo(ben, "9", "c7 ben free pin 9");
    // Ben's genuine outbound claim, held (never sent/counted while held).
    await holdBenClaim(ben, "c7");
    // The wire wrapper was installed before the first connection (newBrowser);
    // arm the ack delay now. The server's result frame for ben's released
    // claim will be held in flight (60s > any bounded restart cycle).
    await ben.setDelayResult(true, 60000);
    const benPre = await wsSnapshot(ben);
    // Ana's REAL enabled claim wins at EXACTLY 10 (her pin 9 is fresh, the
    // target free) — required BEFORE the held bytes are released.
    const anaClaim = ana.page.locator("[data-action='claim']");
    assert(await anaClaim.isVisible() && await anaClaim.isEnabled(),
      "c7: ana's Claim is not valid/visible/enabled on the free target");
    await anaClaim.click();
    await waitBadge(ana, "ana", "10", "c7 ana owns exactly 10");
    await waitBadge(ben, "ana", "10", "c7 propagated ana/10");
    // Release the ORIGINAL outbound bytes — unmodified, exactly once.
    await releaseHeldClaim(ben, "c7");
    // ben's stale claim (observedRev 9 vs live ana/10) genuinely conflicts;
    // its result frame is held in flight by the armed delayResult.
    await waitFor(async () => {
      const s = await wsSnapshot(ben);
      return s.resultFrames > benPre.resultFrames && (await ben.wsStats()).delayed === 1
        ? s : false;
    }, { timeoutMs: 30000 });
    const commandMeta = await ben.page.evaluate(() => window.__dfWs.commandMeta.slice());
    assert(commandMeta.length >= 1, "no command frame was sent before the restart");
    // EXACT prior outstanding command target/rev (bounded parsed metadata,
    // WireCodec command shape): ben's stale claim targets conv-oak-target at
    // observed revision 9. Raw frames are never stored or re-parsed here.
    const issued = commandMeta[commandMeta.length - 1];
    assert(issued.key === "claimConversation",
      `c7: expected a claimConversation intent, got ${issued.key}`);
    assert(issued.conversationId === "conv-oak-target",
      `c7: claim target mismatch: ${issued.conversationId}`);
    assert(issued.observedRev === "9",
      `c7: claim observedRev mismatch (expected the stale pin 9): ${issued.observedRev}`);
    const outstandingId = issued.commandId;
    assert(typeof outstandingId === "string" && outstandingId.length > 0,
      "c7: command id missing from the parsed command metadata");

    // Capture BOTH tabs' wire baseline + EXACT pinned revision BEFORE the structural
    // edit. ana's visible selected node could otherwise be stale DOM from the prior
    // window after the socket closes — not proof she reconnected. m2Ready gives the
    // wire-level reconnect signal (a fresh m2.ready frame); the exact pin must be
    // preserved across the restart, and the window generations must advance.
    const preReconnect = {};
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      const s = await wsSnapshot(b);
      const summary = await b.page.evaluate(() => {
        const el = document.querySelector(".summary");
        return el ? el.textContent : "";
      });
      const pinMatch = summary.match(/observed revision (\d+)/);
      assert(pinMatch, `${name}: no pinned observed revision before restart: ${summary}`);
      // M7: BOTH tabs must sit at the EXACT free pin 9 entering the race.
      assert(pinMatch[1] === "9",
        `${name}: c7 pre-race pin is not the exact free 9: ${pinMatch[1]}`);
      assert(s.m2Ready >= 1, `${name}: no M2 readiness before the restart`);
      // The PRIOR notice must NOT already be a matching conflict: c6's refusal
      // overwrote any older conflict notice, so a conflict text observed AFTER
      // the receipt is provably caused by THIS settlement — never stale.
      const priorNotice = await b.page.textContent(".notice:not(.m2-notice)");
      assert(priorNotice === null || !/Someone else claimed this conversation/.test(priorNotice),
        `${name}: a conflict notice already matched BEFORE the restart — post-receipt ` +
        `conflict text would not be proof of this settlement`);
      const wSub = s.m2LastWindowSubId;
      preReconnect[name] = { m2Ready: s.m2Ready, m2Gens: s.m2WindowGens.slice(),
                             windowSub: wSub, pin: pinMatch[1],
                             // Pre-edit window epoch (sub/gen + per-array event
                             // offsets) for the reusable strictly-later triple.
                             triple: windowEpochBaseline(s) };
    }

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

    // BOTH tabs must be verifiably reconnected before ANY assertion — a stale DOM node
    // from the prior window is not proof of a fresh stream (this exact race let ana's
    // late reconnect bleed into c8 and change her subscription mid-compile). M2
    // wire-level proof per tab: a NEW m2.ready frame (m2Ready > pre-restart), connected
    // state, exactly one live stream, the DOM subscription equal to the CURRENT window
    // subId, and the window's generations strictly advanced (fresh readiness on the
    // same subscription — never a blind replay). c8 then starts from a settled sub.
    // benTriple: ben's DOM-matched fresh window epoch (with its connOrd) — fed to
    // the PURE c7 socket-sequence proof so the replacement socket and the live
    // DOM subscription are tied to the SAME socket.
    let benTriple = null;
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      const pre = preReconnect[name];
      // EXACT pre baseline for the CURRENT sub ONLY. pre.m2Gens holds EVERY
      // sub's gens (all prior HMR remounts), so comparing the sub-specific post
      // gens against that whole count is a category error. Filter BOTH sides to
      // the current sub and require a STRICTLY ADVANCED generation.
      const preGens = pre.m2Gens.filter((g) => g.startsWith(pre.windowSub + ":"));
      const genOf = (g) => BigInt(g.slice(pre.windowSub.length + 1));
      const preMaxGen = preGens.reduce((m, g) => (genOf(g) > m ? genOf(g) : m), 0n);
      // c7 is a JVM restart WITHOUT a browser remount: the window subId must
      // STAY SAME while the UiState-persisted generation STRICTLY advances —
      // proven by the reusable STRICTLY LATER ordered triple (shared monotonic
      // ordinals) matching the live DOM subscription + progressive generation.
      const triple = await awaitFreshWindowTriple(b, pre.triple, { requireSameSub: true, timeoutMs: 90000 });
      if (name === "ben") benTriple = triple;
      const s = await wsSnapshot(b);
      assert(s.live === 1, `${name}: ${s.live} live streams after the restart reconnect`);
      assert(s.m2Ready > pre.m2Ready, `${name}: no fresh m2.ready after the restart`);
      const dom = await b.page.evaluate(() => {
        const el = document.querySelector("[data-connection]");
        return el ? { conn: el.getAttribute("data-connection"), sub: el.getAttribute("data-subscription") } : null;
      });
      assert(dom !== null && dom.conn === "connected" && dom.sub === triple.sub
          && s.m2LastWindowSubId === dom.sub,
        `${name}: DOM subscription/connected state mismatch after the restart reconnect`);
      const gens = s.m2WindowGens.filter((g) => g.startsWith(pre.windowSub + ":"));
      const postMaxGen = gens.reduce((m, g) => (genOf(g) > m ? genOf(g) : m), 0n);
      assert(gens.length > preGens.length && postMaxGen > preMaxGen,
        `${name}: window generations did not strictly advance for ${pre.windowSub}`);
    }
    // Ben reconnects with fresh auth (sessions survive in PG) and the client looks up
    // the outstanding command instead of replaying it. EXACT command-id matching
    // on the BOUNDED parsed metadata (a raw substring test would let a shorter
    // id like "cmd-1" falsely match "cmd-12"); raw frames are never stored.
    const benPost = await waitFor(async () => {
      const s = await wsSnapshot(ben);
      const lookups = await ben.page.evaluate(() => window.__dfWs.lookupMeta.slice());
      const hasLookup = lookups.some((l) => l.commandId === outstandingId);
      return hasLookup && s.receiptFrames > benPre.receiptFrames ? { s, lookups, hasLookup } : false;
    }, { timeoutMs: 120000, intervalMs: 500 });

    // Wire evidence: exactly one send of the claim command (the ORIGINAL
    // held bytes, released pre-restart), one lookupReceipt for it
    // (post-reconnect), and NO replay of the command.
    const finalSends = await ben.page.evaluate(() => ({
      commands: window.__dfWs.commandMeta.slice(),
      lookups: window.__dfWs.lookupMeta.slice(),
    }));
    const claimSends = finalSends.commands.filter((c) => c.commandId === outstandingId);
    assert(claimSends.length === 1,
      `command frame sent ${claimSends.length} times (expected exactly 1, no blind replay)`);
    const lookupForIt = finalSends.lookups.filter((l) => l.commandId === outstandingId);
    assert(lookupForIt.length === 1, `expected exactly one lookupReceipt for the outstanding id, got ${lookupForIt.length}`);

    // The ack settled: the RECEIPT is for the ACTUAL outstanding command id (not a
    // stale frame from an earlier check), and the UI shows its outcome.
    const receiptIds = await ben.page.evaluate(() => (window.__dfWs.receiptIds ?? []).slice());
    assert(receiptIds.includes(outstandingId),
      `no receipt for the outstanding command id: receipts=${JSON.stringify(receiptIds)} outstanding=${outstandingId}`);
    // EXACT settlement correlation on the replacement socket: exactly ONE
    // receipt for the outstanding id carrying the benign CONFLICT outcome with
    // observed owner ana at revision 8 — bounded parsed metadata ONLY (never
    // the inputHash, never raw frames).
    const receiptMeta = await ben.page.evaluate(() => window.__dfWs.receiptMeta.slice());
    const receiptsFor = receiptMeta.filter((r) => r.commandId === outstandingId);
    assert(receiptsFor.length === 1,
      `expected exactly one receipt for the outstanding id, got ${receiptsFor.length}`);
    assert(receiptsFor[0].outcome === "conflict",
      `receipt outcome mismatch: ${receiptsFor[0].outcome}`);
    assert(receiptsFor[0].owner === "ana" && receiptsFor[0].rev === "10",
      `receipt observed mismatch: owner=${receiptsFor[0].owner} rev=${receiptsFor[0].rev}`);
    // The HELD in-flight result: observed exactly once on the wire (its bounded
    // metadata captured at observation), NEVER delivered — the ONE loss path is
    // the wrapper's close guard (readyState on the restart-closed socket),
    // never a manufactured drop.
    const resultMeta = await ben.page.evaluate(() => window.__dfWs.resultMeta.slice());
    const resultsFor = resultMeta.filter((r) => r.commandId === outstandingId);
    assert(resultsFor.length === 1,
      `expected exactly one observed result for the outstanding id, got ${resultsFor.length}`);
    assert(resultsFor[0].delivered === false,
      "the held ack result was DELIVERED — it must be lost via the close guard only");
    assert(resultsFor[0].outcome === "conflict" && resultsFor[0].owner === "ana"
        && resultsFor[0].rev === "10",
      `held result metadata mismatch: outcome=${resultsFor[0].outcome} ` +
      `owner=${resultsFor[0].owner} rev=${resultsFor[0].rev}`);
    // THE ORDERED WIRE PROOF — a PURE, isolated socket-sequence proof. Ben's
    // command + the undelivered held result were observed on the OLD live-open
    // socket; that socket ACTUALLY natively closed with the ONE pending drop
    // correlated to THIS close for THIS command only; the REPLACEMENT is the
    // FIRST NEXT successful native open after that close (the next sequential
    // upgrade ordinal, a distinct/later attempt id); intermediate constructor
    // attempts are excused ONLY as failed pre-open attempts with direct ordered
    // evidence; lookup + receipt ride the EXACT SAME replacement carrying a
    // fresh ordered Watch->Opened->Ready triple, Hello/Welcome authenticated
    // before the lookup. No close or loss is ever simulated — every link is an
    // actually-observed event, and connOrd (a CONSTRUCTOR attempt id) is never
    // confused with a native upgrade (stats.opens bumps on CREATION).
    const sOrd = await wsSnapshot(ben);
    const cmdEv = finalSends.commands.find((c) => c.commandId === outstandingId);
    const resEv = sOrd.resultMeta.find((r) => r.commandId === outstandingId);
    const lookupEv = finalSends.lookups.find((l) => l.commandId === outstandingId);
    const receiptEv = sOrd.receiptMeta.find((r) => r.commandId === outstandingId);
    assert(cmdEv !== undefined && resEv !== undefined && lookupEv !== undefined
        && receiptEv !== undefined,
      "ordered wire proof: missing command/result/lookup/receipt events for the outstanding id");
    const dropDelta = sOrd.droppedByCloseGuard - benPre.droppedByCloseGuard;
    assert(benTriple !== null, "c7: ben's fresh window triple was not captured");
    // BASELINE: the UNIQUE live native socket in the pre-command snapshot is
    // the command's socket. benPre.connAttempts is a FROZEN deep copy captured
    // BEFORE the claim click (wsStats JSON-round-trips), so its live flags are
    // exactly the state at benPre time.
    const preLiveConnOrds = (benPre.connAttempts ?? [])
      .filter((a) => a.live === true).map((a) => a.connOrd);
    // expectedActor must be the STRICT scenario actor "ben" (never undefined/an
    // arbitrary string) so the helper's Welcome-actor comparison can NEVER pass
    // vacuously; the GLOBAL wire-version gate below is preserved, while the
    // PER-SOCKET version proof now rides the pure helper (old AND replacement).
    assert(ben.actor === "ben",
      "c7: ben's actor id is not the strict scenario actor 'ben' (expectedActor must be strict)");
    assert(sOrd.helloVersion === 1 && sOrd.welcomeVersion === 1,
      `c7: wire version is not Protocol.Version (1): hello=${String(sOrd.helloVersion)} welcome=${String(sOrd.welcomeVersion)}`);
    // The PURE proof decides the socket sequence. On failure record()'s c7-only
    // diagnostic fallback (the provider closing this check) captures a bounded
    // SAFE snapshot through the SAME allowlist — EVEN for the earlier assertions
    // in this check (not just this proof failure). pass/fail is unchanged.
    const seqProof = proveC7SocketSequence({
      attempts: sOrd.connAttempts, overflow: sOrd.connAttemptOverflow,
      opens: sOrd.opens, upgrades: sOrd.upgrades, upgradeSeq: sOrd.upgradeSeq,
      connCount: sOrd.connCount, preLiveConnOrds,
      command: cmdEv, heldResult: resEv, lookup: lookupEv, receipt: receiptEv,
      dropDelta, triple: benTriple, expectedActor: ben.actor,
    });
    // seqProof REACHED — retain EXACTLY its allowlisted numeric diagnostic (the
    // ACTUAL command/held/lookup/receipt ordinals) in the shared local closure
    // variable, so the failure-only provider returns it INSTEAD of overwriting
    // the real ordinals with a re-polled late snapshot.
    seqEvidence = seqProof.evidence;
    if (!seqProof.ok) {
      const e = new Error(`c7 socket sequence not proven: ${seqProof.reason}`);
      e.harnessAssert = true;
      throw e; // record()'s c7 diagnostic fallback captures the safe snapshot
    }
    // The outcome notice must CORRESPOND to the settled receipt: ben's claim at
    // his stale pin conflicted with the newer owner (ana, rev 10), so the notice
    // is the benign CONFLICT outcome (Model.outcomeNotice) — NOT merely any
    // nonempty (possibly stale) notice. The ACTUAL selector is .notice
    // (noticeArea renders model.notice; .m2-notice is the separate M2 notice and
    // is excluded). AWAIT the conflict text. textContent is inert plain text —
    // true inert serialization (no HTML/script interpretation).
    const notice = await waitFor(async () => {
      const t = await ben.page.textContent(".notice:not(.m2-notice)");
      return t && /Someone else claimed this conversation/.test(t) ? t.trim() : false;
    }, { timeoutMs: 30000, intervalMs: 500 });
    assert(notice, "no conflict outcome notice corresponding to the settled receipt");
    // The claim effect applied exactly once: ana still owns at EXACT revision 10
    // (wait for ana's post-restart reconnect + baseline first).
    await ana.page.waitForSelector("[data-node='conv-oak-target'] [data-claim-owner='ana']",
      { timeout: 60000 });
    const owner = await ana.page.locator("[data-node='conv-oak-target'] [data-claim-owner]")
      .getAttribute("data-claim-owner");
    const rev = await ana.page.locator("[data-node='conv-oak-target'] [data-claim-rev]")
      .getAttribute("data-claim-rev");
    assert(owner === "ana", `owner changed unexpectedly: ${owner}`);
    assert(rev === "10", `expected exact revision 10 after restart settling, got ${rev}`);

    // The EXACT pinned revision must survive the restart — the same digits captured
    // before the structural edit, not merely "some revision". (live === 1 and a fresh
    // Opened-matching subscription were already proven per tab in the reconnect loop.)
    const pinsAfter = {};
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      const pre = preReconnect[name];
      let post = null;
      const deadline = Date.now() + 30000;
      while (post === null && Date.now() < deadline) {
        const state = await b.page.evaluate(() => {
          const sel = document.querySelectorAll("[data-node='conv-oak-target'][data-selected='true']").length;
          const sum = document.querySelector(".summary");
          return { sel, summary: sum ? sum.textContent : "" };
        });
        if (state.sel > 0) {
          const m = state.summary.match(/observed revision (\d+)/);
          if (m) post = m[1];
        }
        if (post === null) await delay(500);
      }
      assert(post === pre.pin,
        `${name}: pinned revision changed across restart: pre=${pre.pin} post=${post}`);
      pinsAfter[name] = { pre: pre.pin, post };
    }

    // M7 hold evidence: the c7 race held exactly ONE genuine outbound claim
    // on this tab and released it UNMODIFIED exactly once; NEVER dropped at
    // a close (fail closed). Cumulative counters: released must be 2 (the
    // c4 race + this one); closed must be 0. heldOutboundMeta carries the
    // bounded parsed frame metadata observed at hold time (the c7 race's).
    const holdEvidence = await ben.page.evaluate(() => ({
      held: window.__dfWs.heldOutboundCount,
      released: window.__dfWs.heldOutboundReleased,
      closed: window.__dfWs.heldOutboundClose,
      meta: window.__dfWs.heldOutboundMeta,
    }));
    assert(holdEvidence.closed === 0,
      `c7: an outbound hold was dropped at a socket close (fail closed): ${holdEvidence.closed}`);
    assert(holdEvidence.released === 2,
      `c7: expected the cumulative release count 2 (c4 + c7), got ${holdEvidence.released}`);
    assert(holdEvidence.meta !== null && holdEvidence.meta.observedRev === "9",
      `c7: held frame pin mismatch (expected the stale 9): ${JSON.stringify(holdEvidence.meta)}`);
    await ben.setDelayResult(false, 0);
    // Do NOT restore the source here: deleting structuralProbe is itself a structural
    // change (method REMOVAL) and would fire a SECOND restart that races c8's start.
    // structuralProbe is valid, so keep it through c8 — c8 reads it as its own
    // pre-error source and restores to it. The disposable copy is discarded at end.
    return {
      structuralEvent: structuralEvent ?? { kind: "structural" },
      pidBefore, pidAfter: serverJvm.pid,
      outstandingId, claimSendCount: claimSends.length, lookupCount: lookupForIt.length,
      receiptIds, receiptFrames: benPost.s.receiptFrames,
      receiptOutcome: { outcome: receiptsFor[0].outcome, owner: receiptsFor[0].owner, rev: receiptsFor[0].rev },
      heldResult: { outcome: resultsFor[0].outcome, owner: resultsFor[0].owner, rev: resultsFor[0].rev,
                    delivered: resultsFor[0].delivered },
      dropDelta,
      holdEvidence,
      // Restored classic wire-order evidence (ordinals + connOrds) IN ADDITION
      // to the bounded SAFE socket-sequence diagnostic (ordinals/counts/
      // booleans — including the skipped constructor ordinals and WHY they
      // were skipped).
      wireOrder: {
        cmdOrd: cmdEv.ord, resultOrd: resEv.ord,
        closeOrd: seqProof.evidence.oldCloseOrd,
        lookupOrd: lookupEv.ord, receiptOrd: receiptEv.ord,
        oldConnOrd: seqProof.evidence.oldConnOrd,
        replacementConnOrd: seqProof.evidence.replacementConnOrd,
        closeCode: seqProof.evidence.oldCloseCode,
      },
      socketSequence: seqProof.evidence,
      notice: notice.trim(), owner, rev,
      pins: pinsAfter,
    };
  }, async () => {
    // Harness-owned SAFE diagnostic closure (c7 ONLY). If seqProof was REACHED,
    // return EXACTLY its allowlisted numeric diagnostic (the ACTUAL
    // command/held/lookup/receipt ordinals) — do NOT overwrite them with a
    // re-polled late snapshot. ONLY on EARLIER failures (seqProof not reached)
    // fall back to a fresh wsSnapshot through the SAME pure numeric/boolean
    // allowlist (c7SafeDiagnostic). Bounded (record() wraps it); read-only;
    // best-effort (null on any failure). dropDelta is null here: NO observed
    // baseline is known on an early failure (the delta needs benPre), and the
    // RAW cumulative close-guard count is deliberately NOT mislabelled as a
    // delta — it is omitted entirely (a distinct numeric field would require a
    // helper allowlist change, which this narrow correction must not make).
    if (seqEvidence !== null) return seqEvidence;
    try {
      const snap = await wsSnapshot(ben);
      return c7SafeDiagnostic({
        attempts: snap.connAttempts, overflow: snap.connAttemptOverflow,
        opens: snap.opens, upgrades: snap.upgrades, upgradeSeq: snap.upgradeSeq,
        connCount: snap.connCount, dropDelta: null,
      });
    } catch { return null; }
  });

  // ---- c8: failed compilation keeps ready 200 + active subscriptions; real recovery.
  // M7 c8 diagnostic closure (SHARED binding between the check and the record
  // fallback provider — the same pattern as c7's seqEvidence). The provider is
  // SAFE and STRUCTURAL: stage name + child active/same-pid booleans + counts
  // only — never an event detail string, never raw text.
  let c8StageName = "pre";
  let c8RestoreMark = null;
  let c8PidBase = null;
  await record("c8", "failed compile: ready stays 200 with active subscriptions; recovery is real", async () => {
    const src = path.join(copyDir, "server/src/main/scala/darkforest/server/SyntheticClaimRequests.scala");
    const original = readFileSync(src, "utf8");
    assert(original.includes("object SyntheticClaimRequests:"),
      "object anchor not found in SyntheticClaimRequests.scala");
    const pidBefore = serverJvm.pid;
    c8PidBase = pidBefore;
    c8StageName = "broken-write";
    const eventsSince = watcher.events.length;
    const subBefore = await ana.page.getAttribute("[data-connection]", "data-subscription");
    writeFileSync(src, original.replace("object SyntheticClaimRequests:",
      "object SyntheticClaimRequests: def broken( : Int = "));

    const failedEvent = await waitForEvent("compile-failed", null,
      { timeoutMs: 150000, since: eventsSince });
    c8StageName = "failed-compile-asserts";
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
    //
    // M7 SYNCHRONIZATION (reload-r1 c8 generic Error -> c9 JVM not active ->
    // c10 zero streams): ready can answer 200 from the OLD loaded classes
    // while sbt is STILL rewriting class files in the disposable copy — the
    // first post-restart claim traffic (Refresh/Release below) would then race
    // the class-file rewrite (the fresh JVM's first SyntheticClaimRequests
    // load can hit half-rewritten output, and the watcher's redefine RPCs can
    // land on a dying agent socket). So: capture the restore mark BEFORE the
    // write, AWAIT the watcher's terminal success for that compile, then
    // verify SAME-pid + actually-alive + ready + connected subscription
    // DEFINITIVELY before ANY mutation. Every failure mode is CALL-SPECIFIC
    // (compile failure / redefinition error / structural surprise / watcher
    // abnormality / dead or changed JVM) — never a generic timeout.
    c8StageName = "restore-write";
    const restoreEvents = watcher.events.length;
    c8RestoreMark = restoreEvents;
    writeFileSync(src, `${original}\n// c8 restore marker\n`);
    c8StageName = "restore-settle";
    const restoreDeadline = Date.now() + 150000;
    let restoreOk = null;
    while (Date.now() < restoreDeadline && restoreOk === null) {
      const since = watcher.events.slice(restoreEvents);
      const failed = since.find((e) => e.kind === "compile-failed");
      if (failed) throw new Error("c8: restore compile failed (watcher compile-failed)");
      const redefErr = since.find((e) => e.kind === "redefine-error");
      if (redefErr) throw new Error("c8: watcher redefinition error during restore settle");
      const structural = since.find((e) => e.kind === "structural");
      if (structural) {
        throw new Error("c8: structural change during restore settle " +
          "(a comment-only restore must never be structural)");
      }
      const abnormal = since.find((e) => ["compile-timeout", "compile-driver-error",
        "compile-abandoned"].includes(e.kind));
      if (abnormal) {
        throw new Error(`c8: watcher compile abnormality during restore settle (${abnormal.kind})`);
      }
      if (!serverJvm.alive) throw new Error("c8: server JVM died during restore settle");
      if (serverJvm.pid !== pidBefore) {
        throw new Error("c8: server JVM pid changed during restore settle");
      }
      // Terminal success: the compile settled with an actionable reload
      // outcome. skipped-not-loaded counts too — nothing stale in memory, the
      // next use picks up the fresh (STABLE) bytes, which is exactly the safe
      // state the mutations below require. COMPLETION IS GATED ON THE WATCHER
      // ITSELF BEING IDLE (lib/auto-reload.mjs): `compiling` stays TRUE
      // THROUGH the whole reload batch (redefine RPCs / structural restart),
      // and a change landing mid-cycle sets `pendingChange`, which kicks the
      // next cycle immediately. A terminal EVENT alone can therefore still
      // have sibling RPCs in flight — only compiling===false AND no queued
      // pendingChange means the cycle is fully finished. (find() yields
      // undefined, NEVER null: coerce with !== undefined / ?? so the loop
      // condition and the failure below can never false-early-success or
      // busy-loop.)
      const terminal = since.find((e) => ["redefined", "compile-ok-no-class-change",
        "skipped-not-loaded"].includes(e.kind));
      restoreOk = (terminal !== undefined && watcher.compiling === false
        && !watcher.pendingChange) ? terminal : null;
      if (restoreOk === null) await delay(500); // BOUNDED poll — never busy
    }
    if (restoreOk === null) {
      throw new Error("c8: no verified terminal restore success within 150s");
    }
    // Idle-gated completion: the watcher finished the ENTIRE cycle (nothing
    // compiling, nothing queued), so every event of the cycle is ALREADY
    // recorded — this final rescan is complete without any grace delay, and a
    // redefinition error (or any other settle failure) is NEVER missed.
    // Call-specific, never generic.
    const finalSince = watcher.events.slice(restoreEvents);
    const finalErr = finalSince.find((e) => ["compile-failed", "redefine-error",
      "structural", "compile-timeout", "compile-driver-error",
      "compile-abandoned"].includes(e.kind));
    if (finalErr) {
      throw new Error(`c8: watcher failure during restore settle (${finalErr.kind})`);
    }
    if (!serverJvm.alive) throw new Error("c8: server JVM died during restore settle");
    if (serverJvm.pid !== pidBefore) {
      throw new Error("c8: server JVM pid changed during restore settle");
    }
    // DEFINITIVE post-settle health: same pid, ACTUALLY alive (signal-aware),
    // ready 200, ana connected with the SURVIVING subscription — all BEFORE
    // any mutation runs.
    c8StageName = "post-settle-health";
    assert(serverJvm.alive, "c8: server JVM not alive after restore settle");
    assert(serverJvm.pid === pidBefore, "c8: server JVM pid changed during restore settle");
    await waitForHttp(`${serverUrl}/dark-forest/ready`, { timeoutMs: 60000 });
    await ana.page.waitForSelector("[data-connection='connected']", { timeout: 60000 });
    const readyAfter = await fetch(`${serverUrl}/dark-forest/ready`).then((r) => r.status);
    assert(readyAfter === 200, `ready after recovery: ${readyAfter}`);
    const subAfterSettle = await ana.page.getAttribute("[data-connection]", "data-subscription");
    assert(subAfterSettle === subBefore && subAfterSettle,
      `active subscription not definitive after restore settle: ${subBefore} -> ${subAfterSettle}`);
    // M7 RESTORE: at c8 entry ana owns EXACT rev 10 with a STALE pin (c7
    // preserved pin 9 across the restart). Drive the target to a GENUINELY
    // FREE rev 11 through REAL controls only: ana explicit Refresh (re-pin
    // to 10) -> REAL Release (10 -> 11, free) -> re-select/Refresh BOTH to
    // 11. Only these genuine mutations run — every later exact revision is
    // +1 from here (c10's free-root proof starts from free 11).
    c8StageName = "free11-mutations";
    await ensurePinnedTo(ana, "10", "c8 ana re-pin to 10");
    const anaRelease = ana.page.locator("[data-action='release']");
    assert(await anaRelease.isVisible() && await anaRelease.isEnabled(),
      "c8: ana's Release is not a valid action (self-owned fresh pin 10)");
    await anaRelease.click();
    await waitBadge(ana, "", "11", "c8 ana free11");
    await waitBadge(ben, "", "11", "c8 ben free11");
    await ensurePinnedTo(ana, "11", "c8 ana to 11");
    await ensurePinnedTo(ben, "11", "c8 ben to 11");
    // VALID VISIBLE ENABLED Claim on the ACTUALLY FREE target (both tabs).
    const claimEnabled = await ana.page.locator("[data-action='claim']").isEnabled();
    assert(claimEnabled, "claim control not usable after recovery");
    assert(await ana.page.locator("[data-action='claim']").isVisible(),
      "ana's Claim is not VISIBLE on the free target after recovery");
    const benClaim = ben.page.locator("[data-action='claim']");
    assert(await benClaim.isVisible() && await benClaim.isEnabled(),
      "ben's Claim is not valid/visible/enabled on the free target after recovery");
    const wsAfter = await wsSnapshot(ana);
    assert(wsAfter.live === 1, `ana has ${wsAfter.live} live streams after recovery`);
    // The watcher itself recovered: a trivial recompile after the failure produces a
    // terminal success event again (fail closed if it does not).
    c8StageName = "recovery-probe";
    const recoveryEvents = watcher.events.length;
    writeFileSync(src, `${original}\n// c8 recovery probe\n`);
    await waitFor(async () => {
      const ev = watcher.events.slice(recoveryEvents)
        .find((e) => ["redefined", "compile-ok-no-class-change"].includes(e.kind));
      return ev || false;
    }, { timeoutMs: 150000, intervalMs: 500 });
    return { pidBefore, readyDuringFailure: ready, failedEvent,
             subDuring, readyAfter, claimEnabled, wsAfter,
             restoreSettledAs: restoreOk.kind };
  }, async () => {
    // M7 c8-only bounded SAFE diagnostic fallback (the SAME record() mechanism
    // as c7's provider): STRUCTURAL stage name + child active/same-pid
    // booleans + event counts ONLY. NO values, frames, paths, secrets or logs
    // — never an event detail string, never raw text. Best-effort: null on any
    // failure (never fails the run on the diagnostic).
    try {
      const since = c8RestoreMark === null ? [] : watcher.events.slice(c8RestoreMark);
      const count = (k) => since.filter((e) => e.kind === k).length;
      const readyStatus = await fetch(`${serverUrl}/dark-forest/ready`,
        { signal: AbortSignal.timeout(3000) }).then((r) => r.status).catch(() => 0);
      const anaConn = await ana.page.getAttribute("[data-connection]", "data-connection")
        .catch(() => null);
      const anaSnap = await wsSnapshot(ana).catch(() => null);
      return {
        stage: c8StageName,
        restoreMarkReached: c8RestoreMark !== null,
        eventsSinceMark: since.length,
        compileFailedCount: count("compile-failed"),
        redefineErrorCount: count("redefine-error"),
        structuralCount: count("structural"),
        redefinedCount: count("redefined"),
        noClassChangeCount: count("compile-ok-no-class-change"),
        skippedNotLoadedCount: count("skipped-not-loaded"),
        childAlive: serverJvm.alive,
        samePid: c8PidBase !== null && serverJvm.pid === c8PidBase,
        readyStatus,
        anaConnected: anaConn === "connected",
        anaLiveStreams: anaSnap === null ? null : anaSnap.live,
      };
    } catch { return null; }
  });

  // ---- c9: bounded resources with REAL live counts.
  await record("c9", "bounded resources: M2 GL allocated/freed + exact live counts, no leaked M1, PG memory, JVM heap, contexts, software GL", async () => {
    // Live GL from the PROGRESSIVE renderer itself (ProgressiveScene counts ACTUAL
    // GL create/delete calls in the window-scoped __dfGlM2 namespace so the M1
    // counter stays exact across HMR). Live surface: 5 buffers (corner quad,
    // card, line, text, fold) + 5 programs (card, line, text, fold, DOTS
    // background) + 1 atlas texture; shaders are disposed right after the link
    // and netted to zero. allocated - freed must equal exactly 11 live objects
    // — catching an undisposed shader AND a leaked buffer/program/texture
    // across every HMR remount. The M1 demo scene must be RELEASED on
    // progressive activation: its counter shows zero live objects and a
    // positive free count (or is absent if activation beat its first frame).
    const glByTab = {};
    const m1ByTab = {};
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      // page.evaluate SERIALIZES the return value: the hybrid freed object's
      // valueOf FUNCTION does NOT survive transport, so coerce to a plain numeric
      // freedTotal IN THE PAGE (where valueOf still exists) and copy the per-category
      // counts as a plain function-free object. Node then does exact arithmetic.
      const gl = await b.page.evaluate(() => {
        const g = window.__dfGlM2;
        if (g == null) return null;
        const fr = g.freed ?? {};
        const al = g.allocations ?? {};
        const num = (v) => Number(v);
        return {
          buffers: num(g.buffers), programs: num(g.programs),
          textures: num(g.textures), shaders: num(g.shaders),
          allocated: num(g.allocated),
          freedTotal: Number(g.freed),
          freed: { buffer: num(fr.buffer), program: num(fr.program),
                   texture: num(fr.texture), shader: num(fr.shader) },
          allocations: { buffer: num(al.buffer), program: num(al.program),
                         texture: num(al.texture), shader: num(al.shader) },
        };
      });
      assert(gl !== null, `${name}: no M2 WebGL counters exposed (progressive renderer did not initialize?)`);
      glByTab[name] = gl;
      const samples = [gl.buffers, gl.programs, gl.textures, gl.shaders, gl.allocated,
        gl.freedTotal, gl.freed.buffer, gl.freed.program, gl.freed.texture, gl.freed.shader,
        gl.allocations.buffer, gl.allocations.program, gl.allocations.texture, gl.allocations.shader];
      assert(samples.every(Number.isFinite),
        `${name}: non-finite GL counter after page-side serialization: ${JSON.stringify(gl)}`);
      assert(gl.buffers === 5 && gl.programs === 5 && gl.textures === 1,
        `${name}: expected live 5 buffers + 5 programs (incl dots background) + 1 atlas texture, got buffers=${gl.buffers} programs=${gl.programs} textures=${gl.textures}`);
      assert(gl.shaders === 0
        && gl.allocations.shader === gl.freed.shader
        && gl.allocations.shader > 0,
        `${name}: shaders not created-and-netted (shader alloc=${gl.allocations.shader} free=${gl.freed.shader})`);
      assert(gl.allocations.buffer + gl.allocations.program + gl.allocations.texture + gl.allocations.shader === gl.allocated,
        `${name}: allocation categories must sum to allocated: ${JSON.stringify(gl.allocations)} vs ${gl.allocated}`);
      assert(gl.freed.buffer + gl.freed.program + gl.freed.texture + gl.freed.shader === gl.freedTotal,
        `${name}: freed categories must sum to freedTotal: ${JSON.stringify(gl.freed)} vs ${gl.freedTotal}`);
      const liveGl = gl.buffers + gl.programs + gl.textures;
      assert(gl.allocated - gl.freedTotal === liveGl && liveGl === 11,
        `${name}: M2 GL allocation leak: allocated=${gl.allocated} freedTotal=${gl.freedTotal} live=${liveGl}`);
      assert(gl.freedTotal >= gl.allocations.shader + 11,
        `${name}: no GL frees observed across HMR (freedTotal=${gl.freedTotal}) - prior scenes leaked`);
      const m1Gl = await b.page.evaluate(() => window.__dfGl ?? null);
      m1ByTab[name] = m1Gl;
      assert(m1Gl === null
        || ((m1Gl.buffers ?? 0) + (m1Gl.programs ?? 0) === 0 && (m1Gl.freed ?? 0) > 0),
        `${name}: M1 demo GL leaked on the progressive surface: ${JSON.stringify(m1Gl)}`);
    }

    // The memory observation looks up ONLY the GUARD-VERIFIED exact run:
    // pending state + both pointers re-verified (regular non-symlink, pinned
    // dev/ino, exact default identity) + copy identity. No broad Docker — a
    // single narrow read-only inspect of that one id; the id is never
    // logged/echoed and the inspect's stderr is never captured.
    const containerId = pgGuard.ownedRunId();
    assert(containerId, "c9: pg run identity not guard-verified (replaced/symlinked/missing) " +
      "— memory observation refused");
    const mem = parseInt(execFileSync("docker",
      ["inspect", "-f", "{{.HostConfig.Memory}}", containerId],
      { encoding: "utf8", timeout: 15000, stdio: ["ignore", "pipe", "ignore"] }).trim(), 10);
    assert(mem > 0 && mem <= 512 * 1024 * 1024, `PG container memory not bounded: ${mem}`);
    // Owned-server heap evidence: the ACTUAL spawned child's spawnargs (read by
    // the run-owned server-jvm helper), NOT the caller-side SERVER_JVM_ARGS
    // constant. Proves the child really spawned with exactly ONE -Xmx bound (no
    // competing -Xmx) and is active. NEVER a raw /proc/<pid>/cmdline read.
    const heap = serverJvm.heapEvidence;
    assert(heap !== null, "c9: server JVM child not captured (no heap evidence)");
    assert(heap.heapBoundOk === true,
      `c9: spawned child heap bound not exactly one -Xmx512m (xmxCount=${heap.xmxCount})`);
    assert(heap.active === true, "c9: server JVM child not active at measurement");
    assert(typeof heap.pid === "number" && heap.pid > 0, "c9: server JVM pid missing");
    assert(contexts.length === 2, `expected exactly 2 browser contexts, got ${contexts.length}`);
    return { glByTab, m1ByTab, pgMemoryBytes: mem, jvmHeap: heap, contexts: contexts.length,
             glArgs: CHROME_ARGS.filter((a) => a.includes("swiftshader")) };
  });

  // ---- c10: M2 progressive surface — REAL stream accounting, ONE active
  // window slot per tab, selection pin/anchor across HMR, M2 GL accounting
  // (allocated-minus-freed incl. atlas/shaders) and M1 GL release.
  // UNCONDITIONAL: the server implements the M2 family (server-side
  // M2Session/M2Runtime), so progressive negotiation is a PREREQUISITE — a
  // tab without the progressive surface FAILS this check. The skip branch is
  // gone: missing negotiation throws, never records a vacuous pass.
  await record("c10", "M2 progressive: one active window slot per tab, real watch/opened/ready/ACK accounting, pin+anchor across HMR, GL accounting", async () => {
    // Read the contract §10 live probes. data-band-kind / data-band-stage are
    // rendered by the .band-list element (NOT the progressive region); the
    // camera / anchor / visible-slot / motion probes live on the region.
    const readProgressiveProbes = (page) => page.evaluate(() => {
      const el = document.querySelector("[data-region='progressive']");
      if (!el) return null;
      const bandList = document.querySelector(".band-list");
      return {
        generation: el.getAttribute("data-generation"),
        phase: el.getAttribute("data-phase"),
        stage: el.getAttribute("data-stage"),
        retained: el.getAttribute("data-retained-bytes"),
        motion: el.getAttribute("data-motion"),
        worldTop: el.getAttribute("data-world-top"),
        windowOriginY: el.getAttribute("data-window-origin-y"),
        visibleSlots: el.getAttribute("data-visible-slots"),
        cameraScale: el.getAttribute("data-camera-scale"),
        cameraX: el.getAttribute("data-camera-x"),
        cameraY: el.getAttribute("data-camera-y"),
        anchor: el.getAttribute("data-anchor"),
        bandKind: bandList ? bandList.getAttribute("data-band-kind") : null,
        bandStage: bandList ? bandList.getAttribute("data-band-stage") : null,
      };
    });
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      const isProgressive = await b.page.evaluate(
        () => document.querySelector("#forest[data-m2='active']") !== null);
      assert(isProgressive,
        `${name}: progressive surface absent — m2.supported was never negotiated; ` +
        `M2 assertions are a prerequisite of this run, not an optional extra`);
    }
    const evidence = { progressiveTabs: ["ana", "ben"], perTab: {} };
    for (const [name, b] of [["ana", ana], ["ben", ben]]) {
      const s = await wsSnapshot(b);
      // Negotiation + real frame accounting (not just counters).
      assert(s.m2Supported >= 1, `${name}: no m2.supported received despite m2: hello prefix`);
      assert(s.m2WatchSends >= 1, `${name}: no m2.watch sent on the live stream`);
      assert(s.m2Opened >= 1 && s.m2Ready >= 1,
        `${name}: snapshot incomplete (opened=${s.m2Opened} ready=${s.m2Ready})`);
      assert(s.m2AppliedSends >= 1, `${name}: no m2.applied ACK sent (per-frame UTF-8 accounting absent)`);
      assert(s.m2Reset === 0, `${name}: unexpected m2.reset frames (${s.m2Reset})`);
      // "connected 1": exactly ONE live server stream per tab — the progressive
      // surface holds a single connected WebSocket (no leaked/duplicate stream).
      assert(s.live === 1, `${name}: expected exactly 1 live stream, got ${s.live}`);
      // ONE ACTIVE window subscription per tab: exactly one CURRENT window
      // subId (the DOM shows it), and EVERY subId's watch generations strictly
      // advance (a newer generation cancels superseded work — no same-
      // generation stage frames). Earlier HMR remounts legitimately produced
      // earlier window subIds — each is fully superseded; what must hold is
      // that exactly one is live, and NO legacy M1 subscription exists.
      assert(s.m2WindowSubIds.length >= 1,
        `${name}: no window subscription ids recorded`);
      const windowSub = s.m2WindowSubIds[s.m2WindowSubIds.length - 1];
      const gensBySub = {};
      for (const sub of s.m2WindowSubIds) {
        const gens = s.m2WindowGens.filter((g) => g.startsWith(sub + ":"))
          .map((g) => BigInt(g.slice(sub.length + 1)));
        assert(gens.length >= 1, `${name}: window ${sub} has no watch generations recorded`);
        for (let i = 1; i < gens.length; i++) {
          assert(gens[i] > gens[i - 1],
            `${name}: window generations not strictly increasing for ${sub}: ${gens[i - 1]} -> ${gens[i]}`);
        }
        gensBySub[sub] = gens.map(String);
      }
      // data-subscription shows the ACTUAL, CURRENT M2 window id.
      const subAttr = await b.page.getAttribute("[data-connection]", "data-subscription");
      assert(subAttr === windowSub,
        `${name}: data-subscription ${subAttr} != actual window subId ${windowSub}`);
      assert(s.watchSends === 0 && s.lastOpenedSubId === null,
        `${name}: legacy M1 subscription present on the progressive surface`);
      // M6 navigation: rendered probes read the .band-list rows — ensure the
      // row list is open through the REAL control BEFORE measuring.
      await ensureListView(b.page, { rowSelector: "[data-m2-id]", timeoutMs: 30000 });
      // Rendered probes are live and bounded.
      const probes = await readProgressiveProbes(b.page);
      assert(probes !== null, `${name}: progressive region probes missing`);
      assert(/^\d+$/.test(probes.generation || ""), `${name}: data-generation not a decimal: ${probes.generation}`);
      // The progressive surface must be ACTIVE and LIVE at the FULL stage with
      // REAL full labels — not an idle/snapshot placeholder or an aggregate view.
      assert(probes.phase === "live",
        `${name}: progressive surface not LIVE (phase=${probes.phase})`);
      assert(probes.stage === "full",
        `${name}: progressive surface not at full stage (stage=${probes.stage})`);
      // data-band-kind / data-band-stage come from the .band-list element: full
      // stage + live phase must render real labels (not geometry).
      assert(probes.bandKind === "labels",
        `${name}: band list not rendering full labels (band-kind=${probes.bandKind})`);
      assert(probes.bandStage === "full",
        `${name}: band list stage not full (band-stage=${probes.bandStage})`);
      // Retained bytes: an ACTUAL positive value, bounded by the 32 MiB budget.
      const retainedBytes = Number(probes.retained);
      assert(Number.isFinite(retainedBytes) && retainedBytes > 0 && retainedBytes <= 32 * 1024 * 1024,
        `${name}: retained bytes must be positive and bounded <= 32 MiB: ${probes.retained}`);
      assert(["reduced", "normal"].includes(probes.motion || ""),
        `${name}: unexpected motion ${probes.motion}`);
      // Selection pin across TWO HMR remounts (marker + restore): capture the
      // EXACT stable selected id, canonical conversation AND pinned revision
      // BEFORE the marker edit, then require byte-equality after the marker
      // remount AND after the restore remount. Matching "any digits" is not
      // proof — the pin must be the SAME captured value (never recaptured).
      // waitSelectionState THROWS on timeout (waitFor fails closed).
      // M7: the HMR pin/anchor proof selects a FREE ROOT row (a depth-0 row —
      // data-node carries the canonical conversation id, distinct from the
      // node id — whose claim-owner attribute is EMPTY) for BOTH marker
      // remounts; a claimed row is never the pin subject.
      const rowSel = await b.page.evaluate(() => {
        const rows = Array.from(document.querySelectorAll("[data-m2-id]"));
        const freeRoot = rows.find((r) => {
          if (r.getAttribute("data-node") === r.getAttribute("data-m2-id")) return false;
          const owner = r.querySelector("[data-claim-owner]");
          return owner !== null && owner.getAttribute("data-claim-owner") === "";
        });
        return freeRoot ? freeRoot.getAttribute("data-m2-id") : null;
      });
      assert(rowSel !== null, `${name}: no FREE root row rendered for the HMR pin proof`);
      await b.page.click(`[data-m2-id="${rowSel}"]`);
      await b.page.waitForSelector(`[data-m2-id="${rowSel}"][data-selected='true']`, { timeout: 15000 });
      // Baseline selection + camera state BEFORE the HMR marker edit (the true
      // pre-edit state — captured before the edit triggers its rebuild/remount).
      const selBefore = await waitSelectionState(b.page, rowSel, "pre-marker");
      // A GENUINE nonempty canonical conversation is part of the proof.
      assert(typeof selBefore.conversation === "string" && selBefore.conversation.length > 0,
        `${name}: selected row has no genuine canonical conversation: ${JSON.stringify(selBefore)}`);
      // CHECKPOINT 1 (pre-marker): the measured visible state of the SAME
      // #forest active DOM window (ordered visible ids + screen-offset
      // geometry) + the pre-edit window epoch baseline — captured BEFORE the
      // marker edit triggers its rebuild/remount.
      const visPre = await readVisibleSnapshot(b.page);
      assertVisibleCheckpoint(visPre, `${name} pre-marker`);
      const epochPre = windowEpochBaseline(await wsSnapshot(b));
      const cameraBefore = await readProgressiveProbes(b.page);
      assert(cameraBefore !== null, `${name}: progressive probes missing at pre-marker baseline`);
      const mountsBefore = await b.mountCount();
      const m2Marker = `hmr-m2-${runId}-${name}`;
      // M7: the HMR label anchor is the ACTUAL Claim button source —
      // M7ClaimControls.scala (the frozen button label), not ForestApp.scala.
      const appText = readFileSync(claimControls, "utf8");
      const anchorCount = appText.split('"Claim in DarkForest",').length;
      assert(anchorCount === 2, `label anchor not unique for ${name}`);
      writeFileSync(claimControls, appText.replace('"Claim in DarkForest",', `"Claim in DarkForest ${m2Marker}",`));
      await b.page.waitForSelector(`text=Claim in DarkForest ${m2Marker}`, { timeout: 120000 });
      // After-marker readiness (the remount happened) BEFORE the restore edit.
      await b.page.waitForFunction((n) => window.__dfMountCount > n, mountsBefore, { timeout: 30000 });
      // CHECKPOINT 2 (post-marker): WAIT for the restored surface (live/full
      // with labels, ordered nonempty ids) — a transient placeholder is not
      // measured — then compare ordered visible ids AND the first-visible-slot
      // screen offset to the pre-marker state (<=2px DOM-rounding budget).
      // M6 navigation: the marker HMR remount rebuilt the surface — ensure the
      // row list is open through the REAL control (persisted state) BEFORE the
      // visible-snapshot wait.
      await ensureListView(b.page, { rowSelector: "[data-m2-id]", timeoutMs: 30000 });
      const visMarker = await waitFor(`visible snapshot after marker (${name})`, async () => {
        const v = await readVisibleSnapshot(b.page);
        return v !== null && v.parsed && v.ids.length > 0 ? v : false;
      }, { timeoutMs: 30000, intervalMs: 500 });
      assertVisibleCheckpoint(visMarker, `${name} post-marker`);
      assertStableVisibleIds(visMarker, visPre, `${name}: across the marker HMR`);
      assertScreenOffsetStable(visMarker, visPre, `${name}: across the marker HMR`);
      // AFTER the marker remount: the exact selection (id + conversation + pin)
      // must persist unchanged — the pin is restored, never recaptured.
      const selAfterMarker = await waitSelectionState(b.page, rowSel, "post-marker");
      assert(selAfterMarker.id === selBefore.id
          && selAfterMarker.conversation === selBefore.conversation
          && selAfterMarker.pin === selBefore.pin,
        `${name}: selection changed across the marker HMR: ${JSON.stringify(selBefore)} -> ${JSON.stringify(selAfterMarker)}`);
      // M7: the HMR pin row must STILL be the FREE root after the marker remount.
      const freeAfterMarker = await readRowOwner(b.page, rowSel);
      assert(freeAfterMarker === "",
        `${name}: the HMR pin row is not FREE after the marker remount (owner=${freeAfterMarker})`);
      // The REUSABLE epoch proof for the marker remount: a STRICTLY LATER real
      // watch->opened->ready TRIPLE (shared monotonic ordinals) with the SAME
      // sub+generation as the live DOM subscription; the generation strictly
      // advanced (the HMR subId may have changed).
      const tripleMarker = await awaitFreshWindowTriple(b, epochPre, { timeoutMs: 30000 });
      // Capture the post-marker mount count BEFORE the restore write — the
      // restore edit triggers its OWN HMR cycle, so reading it afterwards would
      // race (and could already include the restore remount).
      const mountsAfterMarker = await b.mountCount();
      const epochMarker = windowEpochBaseline(await wsSnapshot(b));
      writeFileSync(claimControls, appText); // restore source; the next HMR cycle reverts it
      // Wait for the RESTORE remount specifically (mount counter must exceed the
      // post-marker value), never reuse the pre-marker baseline.
      await b.page.waitForFunction((n) => window.__dfMountCount > n, mountsAfterMarker,
        { timeout: 150000 });
      // M6 navigation: the restore HMR remount rebuilt the surface — ensure the
      // row list is open through the REAL control (persisted state) BEFORE the
      // selected-row and band-list waits.
      await ensureListView(b.page, { rowSelector: "[data-m2-id]", timeoutMs: 30000 });
      await b.page.waitForSelector("#forest[data-m2='active']", { timeout: 30000 });
      await b.page.waitForSelector(`[data-m2-id="${rowSel}"][data-selected='true']`, { timeout: 30000 });
      // Wait for the RESTORED surface to be LIVE at the FULL stage with a
      // rendered, ordered band list (a transient remount placeholder is NOT
      // proof) BEFORE measuring selection/geometry. waitFor THROWS on timeout.
      await waitFor(`progressive live/full with band list after restore (${name})`, async () => {
        const p = await readProgressiveProbes(b.page);
        if (!p || p.phase !== "live" || p.stage !== "full"
            || p.bandKind !== "labels" || p.bandStage !== "full") return false;
        const bandCount = await b.page.evaluate(() =>
          document.querySelectorAll(".band-list .card").length);
        return bandCount > 0 ? p : false;
      }, { timeoutMs: 30000, intervalMs: 500 });
      // AFTER the restore remount: the exact selection must STILL be unchanged.
      const selAfterRestore = await waitSelectionState(b.page, rowSel, "post-restore");
      assert(selAfterRestore.id === selBefore.id
          && selAfterRestore.conversation === selBefore.conversation
          && selAfterRestore.pin === selBefore.pin,
        `${name}: selection changed across the restore HMR: ${JSON.stringify(selBefore)} -> ${JSON.stringify(selAfterRestore)}`);
      // M7: the HMR pin row must STILL be the FREE root after the restore remount.
      const freeAfterRestore = await readRowOwner(b.page, rowSel);
      assert(freeAfterRestore === "",
        `${name}: the HMR pin row is not FREE after the restore remount (owner=${freeAfterRestore})`);
      // CHECKPOINT 3 (post-restore): the measured visible state of the SAME
      // #forest active DOM window must match the pre-marker state — ordered
      // visible ids AND the first-visible-slot screen offset — within the
      // codebase's own <=2px DOM-rounding budget.
      const visRestore = await waitFor(`visible snapshot after restore (${name})`, async () => {
        const v = await readVisibleSnapshot(b.page);
        return v !== null && v.parsed && v.ids.length > 0 ? v : false;
      }, { timeoutMs: 30000, intervalMs: 500 });
      assertVisibleCheckpoint(visRestore, `${name} post-restore`);
      assertStableVisibleIds(visRestore, visPre, `${name}: across the restore HMR`);
      assertScreenOffsetStable(visRestore, visPre, `${name}: across the restore HMR`);
      // HMR correlation with the ACTUAL DOM: the reusable strictly-later ordered
      // triple (shared monotonic ordinals) proven against the post-marker epoch
      // — the HMR subId may change, the generation must strictly advance.
      const tripleRestore = await awaitFreshWindowTriple(b, epochMarker, { timeoutMs: 30000 });
      // Viewport geometry consistency (the codebase's own "<=2px DOM rounding"
      // budget): localCamera offsetY = cam.offsetY + windowOriginY, so the
      // viewport top in window-local coords is (worldTop - origin) and the top
      // visible slot MUST equal max(0, floor((worldTop - origin) / pitch)). The
      // band list renders exactly the visible slice [from, until), and the top
      // row's screen offset sits at/above the viewport top within 2px.
      const expectedFrom = Math.max(0, Math.floor((visRestore.worldTop - visRestore.origin) / visRestore.pitch));
      assert(visRestore.from === expectedFrom,
        `${name}: visible from=${visRestore.from} != camera-derived ${expectedFrom} (worldTop=${visRestore.worldTop} origin=${visRestore.origin} pitch=${visRestore.pitch})`);
      // (band-list cardinality vs the visible range is enforced by
      // assertVisibleCheckpoint at EVERY checkpoint.)
      const topRowScreenY = visibleScreenOffset(visRestore);
      assert(Number.isFinite(topRowScreenY) && topRowScreenY <= 2
          && topRowScreenY > -visRestore.pitch * visRestore.cameraScale - 2,
        `${name}: top visible row screen Y outside the viewport-top budget: ${topRowScreenY}`);
      // M2 GL accounting: own namespace, allocated-minus-freed == live objects
      // (5 buffers + 5 programs incl dots background + 1 atlas texture); shaders
      // net zero (disposed right after link). M1 GL (if it existed before
      // activation) released.
      // Same page-side serialization as c9: valueOf does not survive page.evaluate,
      // so coerce freed to a plain numeric freedTotal in the page before transport.
      const gl = await b.page.evaluate(() => {
        const g = window.__dfGlM2;
        if (g == null) return null;
        const fr = g.freed ?? {};
        const al = g.allocations ?? {};
        const num = (v) => Number(v);
        return {
          buffers: num(g.buffers), programs: num(g.programs),
          textures: num(g.textures), shaders: num(g.shaders),
          allocated: num(g.allocated),
          freedTotal: Number(g.freed),
          freed: { buffer: num(fr.buffer), program: num(fr.program),
                   texture: num(fr.texture), shader: num(fr.shader) },
          allocations: { buffer: num(al.buffer), program: num(al.program),
                         texture: num(al.texture), shader: num(al.shader) },
        };
      });
      assert(gl !== null, `${name}: no __dfGlM2 counters (progressive renderer absent)`);
      const samples = [gl.buffers, gl.programs, gl.textures, gl.shaders, gl.allocated, gl.freedTotal];
      assert(samples.every(Number.isFinite),
        `${name}: non-finite GL counter after page-side serialization: ${JSON.stringify(gl)}`);
      const liveGl = gl.buffers + gl.programs + gl.textures;
      // ACTUAL live counts (not just the allocation identity): after the HMR
      // cycles the progressive renderer holds exactly 5 buffers (corner quad,
      // card, line, text, fold) + 5 programs (card, line, text, fold, DOTS
      // background) + 1 atlas texture = 11 live objects; shaders are disposed
      // right after link and net to zero.
      assert(gl.buffers === 5 && gl.programs === 5 && gl.textures === 1,
        `${name}: expected live 5 buffers + 5 programs (incl dots background) + 1 atlas texture, got buffers=${gl.buffers} programs=${gl.programs} textures=${gl.textures}`);
      assert(gl.allocated - gl.freedTotal === liveGl && liveGl === 11,
        `${name}: M2 GL leak: allocated=${gl.allocated} freedTotal=${gl.freedTotal} live=${liveGl}`);
      assert(gl.shaders === 0,
        `${name}: M2 shader objects not netted to zero: ${gl.shaders}`);
      const m1Gl = await b.page.evaluate(() => window.__dfGl ?? null);
      if (m1Gl !== null) {
        assert((m1Gl.buffers ?? 0) + (m1Gl.programs ?? 0) === 0 && (m1Gl.freed ?? 0) > 0,
          `${name}: M1 demo GL not released on progressive activation: ${JSON.stringify(m1Gl)}`);
      }
      evidence.perTab[name] = { windowSub, windowSubIds: s.m2WindowSubIds.slice(),
        generationsBySub: gensBySub,
        m2: { supported: s.m2Supported, watch: s.m2WatchSends, opened: s.m2Opened,
              ready: s.m2Ready, applied: s.m2AppliedSends, reset: s.m2Reset },
        probes, cameraBeforeMarker: cameraBefore,
        checkpoints: { preMarker: visPre, postMarker: visMarker, postRestore: visRestore },
        selection: { before: selBefore, afterMarker: selAfterMarker, afterRestore: selAfterRestore },
        triples: { marker: tripleMarker, restore: tripleRestore },
        bandIds: visPre.ids, exactTopVisibleId: visPre.ids[0],
        visibleSlots: visRestore.visibleSlots,
        glM2: gl, glM1: m1Gl, selectedAfterHmr: rowSel };
    }
    return evidence;
  });
}

// ------------------------------------------------------------------ teardown

/** STICKY teardown-failure bookkeeping: each distinct failure increments
 *  `failures` ONCE, so a fully-passing c1..c10 run STILL exits nonzero with a
 *  failed summary. Reasons are safe strings (states/paths only) — never error
 *  bodies, never credentials, never private log contents. */
let teardownFailures = 0;
function markTeardown(why) {
  teardownFailures += 1;
  failures += 1;
  log(`teardown FAILED (sticky): ${why}`);
}

/** BOUNDED, MONITORED stop of ONE run-owned child process: SIGTERM, then WAIT
 *  for a clean exit within the bound; escalate to SIGKILL only after the bound
 *  and wait again; if it is still alive, record a sticky failure (no orphan,
 *  no silent pass, no overlap with the next run). Children only — this never
 *  touches Docker or tracking. */
async function stopChildProc(name, proc, termMs = 15000, killMs = 10000) {
  if (proc === null || proc === undefined) return;
  if (proc.exitCode !== null || proc.signalCode !== null) return; // already exited
  let onExit;
  const exited = new Promise((resolve) => { onExit = resolve; });
  try { proc.once("exit", onExit); } catch {}
  try { proc.kill("SIGTERM"); } catch {}
  const cleanTerm = await Promise.race([exited.then(() => true), delay(termMs).then(() => false)]);
  if (cleanTerm) { log(`${name}: clean exit observed (bounded)`); return; }
  log(`${name}: no clean exit within ${termMs}ms — escalating SIGKILL (bounded)`);
  try { proc.kill("SIGKILL"); } catch {}
  const cleanKill = await Promise.race([exited.then(() => true), delay(killMs).then(() => false)]);
  if (!cleanKill) markTeardown(`${name}: child still alive after SIGKILL — possible orphan (sticky)`);
  else log(`${name}: exited after SIGKILL`);
}

/** Bounded await: teardown can never hang; a timeout is a STICKY failure
 *  (safe bounded reason only — never the error body). */
async function withBound(name, promise, ms) {
  let timer = null;
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => {
      const e = new Error(`${name} exceeded ${ms}ms`);
      e.code = "EBOUND";
      reject(e);
    }, ms);
  });
  try { return await Promise.race([promise, timeout]); }
  finally { if (timer !== null) clearTimeout(timer); }
}

/** Bounded exit observation for the server JVM: the helper escalates
 *  SIGTERM->SIGKILL itself; a child STILL alive after that plus this final
 *  bounded observation is an orphan — sticky. */
async function jvmExitObserved(jvm, ms) {
  const deadline = Date.now() + ms;
  while (jvm.alive && Date.now() < deadline) await delay(100);
  return !jvm.alive;
}

/** Each child-cleanup step is CONTAINED: an error in ANY child step must
 *  NEVER prevent the single guarded PG stop (coordinator directive). */
async function stepTeardown(name, fn) {
  try { await fn(); }
  catch (e) { markTeardown(`${name} step failed (${safeErrorSummary(e)})`); }
}

let copyPreserved = false;
async function cleanup() {
  // 1. Browsers: BOUNDED context/browser close; errors are recorded (never
  //    silently dropped) but never mask the PG verdict.
  await stepTeardown("browser contexts", async () => {
    for (const c of contexts) {
      try { await withBound("browser context close", c.ctx.close(), 15000); }
      catch (e) { markTeardown(`browser context close failed (${safeErrorSummary(e)})`); }
    }
  });
  await stepTeardown("browser", async () => {
    // Settle a PENDING chromium.launch (bounded) so the resolved browser is
    // OWNED and closed here — never an orphan. Then close (bounded).
    let launched = null;
    if (browserLaunchPromise !== null) {
      try { launched = await withBound("browser launch settle", browserLaunchPromise, 30000); }
      catch (e) { markTeardown(`browser launch settle failed (${safeErrorSummary(e)})`); }
    }
    const b = launched ?? browser;
    if (!b) return;
    try { await withBound("browser close", b.close(), 15000); }
    catch (e) { markTeardown(`browser close failed (${safeErrorSummary(e)})`); }
  });
  // 2. Watcher FIRST (it must never restart the JVM mid-teardown), then the
  //    run-owned children in a BOUNDED, MONITORED way: wait for clean exit,
  //    avoid orphans and overlap.
  await stepTeardown("watcher", async () => {
    try { await withBound("watcher stop", Promise.resolve(watcher?.stop()), 10000); }
    catch (e) { markTeardown(`watcher stop failed (${safeErrorSummary(e)})`); }
  });
  await stepTeardown("vite", () => stopChildProc("vite", viteProc));
  await stepTeardown("sbt stdin", () => {
    try { sbtProc?.stdin?.end(); }
    catch (e) { markTeardown(`sbt stdin end failed (${safeErrorSummary(e)})`); }
  });
  await stepTeardown("sbt watch", () => stopChildProc("sbt watch", sbtProc, 30000, 10000));
  await stepTeardown("server JVM", async () => {
    if (!serverJvm) return;
    try {
      await withBound("server JVM stop", serverJvm.stop(), 20000);
      // VERIFIED exit: a still-alive child after the bounded stop + bounded
      // observation is a sticky orphan failure (never silently dropped).
      if (serverJvm.alive && !(await jvmExitObserved(serverJvm, 5000))) {
        markTeardown("server JVM still alive after bounded stop — possible orphan (sticky)");
      }
    } catch (e) {
      markTeardown(`server JVM stop failed (${safeErrorSummary(e)})`);
    }
  });
  // 3. PG: a SINGLE bounded lifecycle stop for the VERIFIED OWNED default copy
  //    fixture ONLY (guard state machine; never a blind stop, never direct
  //    Docker, never pointer clearing, never adoption/replacement). Every
  //    child step above is CONTAINED, so THIS stop always runs.
  // Inert in import/test mode (no guard was allocated — nothing to stop and
  // nothing to remove); the real guard exists ONLY under direct invocation.
  if (pgGuard !== null) {
    const pg = pgGuard.stopOwnedRunOnce();
    if (!pg.ok && pgGuard.state().stopState !== "none") {
      markTeardown(`pg lifecycle: ${pg.reason}`);
    }
  }
  const st = pgGuard !== null ? pgGuard.state() : { stopState: "none", teardownFailed: false };
  // 4. Remove ONLY our OWN created copy on an INCONTESTABLY CLEAN teardown:
  //    the guard's pure decision AND NO sticky failure ANYWHERE (a child
  //    failure/timeout counts too — combined state). IMMEDIATELY before rm,
  //    the guard re-checks copy-directory identity (path-root substitution)
  //    and pointer absence (late tracking). ANY uncertainty PRESERVES the
  //    run-owned copy + recovery tracking: safe path + reason, NEVER
  //    contents, NEVER rm of uncertain state.
  const combined = {
    stopState: st.stopState,
    teardownFailed: st.teardownFailed || teardownFailures > 0,
  };
  if (copyRemovalAllowed(combined)) {
    const removable = pgGuard.verifyRemovable();
    if (!removable.ok) {
      copyPreserved = true;
      markTeardown(`copy removal refused: ${removable.reason}`);
    } else {
      try {
        await rm(copyDir, { recursive: true, force: true });
        log("copy removed (verified clean teardown; run-owned only)");
      } catch (e) {
        copyPreserved = true;
        markTeardown(`copy removal failed (${safeErrorSummary(e)}); copy preserved at ${copyDir}`);
      }
    }
  } else {
    copyPreserved = true;
    log(`copy PRESERVED at ${copyDir} — teardown uncertain (stopState=${st.stopState}, ` +
      `combinedTeardownFailed=${combined.teardownFailed}); recovery tracking intact; ` +
      `safe path reported, contents never printed`);
  }
  // Release the guard's lifetime-pinned descriptors EXPLICITLY and idempotently
  // on the final teardown branch. Bounded (each close is individually guarded),
  // never deletes anything, never masks; a no-op if pins were already released
  // by a sticky failure or never armed. Called AFTER the copy rm/removal decision
  // so the directory descriptor is held through the immediate pre-rm check.
  if (pgGuard !== null) {
    pgGuard.close();
  }
  log("cleanup done (only run-owned resources touched)");
}

let finished = false;
// PURE inventory reconciliation (REAL helpers — isolated tests exercise
// THESE, never reimplementations): c1..c10 must EACH have run exactly once;
// skipped evidence can never count as a pass.
const EXPECTED_IDS = ["c1", "c2", "c3", "c4", "c5", "c6", "c7", "c8", "c9", "c10"];
export function isSkippedEvidence(c) {
  return c.passed && c.evidence !== null && typeof c.evidence === "object"
    && c.evidence.skipped === true;
}
export function inventoryViolations(checks, expectedIds = EXPECTED_IDS) {
  return {
    missing: expectedIds.filter((id) => !checks.some((c) => c.id === id)),
    duplicated: expectedIds.filter((id) => checks.filter((c) => c.id === id).length > 1),
    skipped: checks.filter(isSkippedEvidence),
  };
}
// PURE exit decision: ANY failure (checks, inventory OR sticky teardown)
// exits nonzero — a 10/10-green run with a teardown failure STILL fails.
export function exitCodeForFailures(failures) {
  return failures === 0 ? 0 : 1;
}
// PURE summary construction (the REAL helper finish() uses; tests exercise
// it directly — never a reimplementation). Identity values are NEVER
// recorded (states/paths only).
export function buildSummary({ runId, generatedAt, checks, teardownFailures,
                               evidenceWriteFailures = 0, guardState,
                               copyPreserved, copyDir, failures }) {
  const { missing, duplicated, skipped } = inventoryViolations(checks);
  const realPasses = checks.filter((c) => c.passed && !isSkippedEvidence(c)).length;
  const teardownBad = teardownFailures > 0 || guardState.teardownFailed;
  return {
    runId,
    generatedAt,
    checks,
    inventory: {
      expected: EXPECTED_IDS, missing,
      duplicated, skipped: skipped.map((c) => c.id),
      complete: missing.length === 0 && duplicated.length === 0 && skipped.length === 0,
    },
    passed: realPasses,
    failed: checks.length - realPasses,
    skipped: skipped.length, // fail-closed: must be 0 — a skip is a failure
    // Teardown verdict (sticky): explicit, even with 10/10 checks green.
    teardown: {
      stopState: guardState.stopState,
      guardTeardownFailed: guardState.teardownFailed,
      stickyFailures: teardownFailures,
      copyPreserved,
      copyDir: copyPreserved ? copyDir : null, // safe path only
    },
    teardownFailed: teardownBad,
    // Sticky evidence-write verdict: ANY failed evidence write (session.log /
    // evidence.jsonl / summary.json) increments `failures` => exit is nonzero.
    evidenceWriteFailures,
    exitCode: exitCodeForFailures(failures),
  };
}

async function finish() {
  if (finished) return;
  finished = true;
  // Inventory reconciliation: c1..c10 must EACH have run exactly once, every
  // check must have passed with MEASURED evidence, and a "skipped" evidence
  // object can never count as a pass (record() already rejects it; this is
  // the final fail-closed net). Any violation increments failures -> exit 1.
  // The summary is built AFTER, so its exitCode reflects the violations.
  const { missing, duplicated, skipped } = inventoryViolations(checks);
  if (missing.length || duplicated.length || skipped.length) {
    failures += missing.length + duplicated.length + skipped.length;
    log(`inventory FAIL: missing=[${missing.join(",")}] duplicated=[${duplicated.join(",")}] ` +
      `skipped=[${skipped.map((c) => c.id).join(",")}]`);
  }
  const summary = buildSummary({
    runId, generatedAt: new Date().toISOString(), checks,
    teardownFailures, evidenceWriteFailures,
    guardState: pgGuard !== null ? pgGuard.state() : { stopState: "none", teardownFailed: false },
    copyPreserved, copyDir, failures,
  });
  // A summary.json write failure is STICKY (failures incremented via
  // noteEvidenceWriteFailure) and finish() NEVER throws here — the exit code
  // is still computed from `failures`, so this can NEVER result in exit 0.
  // The summary line below still reaches the console via log()'s first step.
  try {
    writeFileSync(path.join(evidenceDir, "summary.json"), JSON.stringify(summary, null, 2));
  } catch (e) {
    noteEvidenceWriteFailure("summary.json", e);
  }
  log(`summary: ${summary.passed} passed, ${summary.failed} failed, ${summary.skipped} skipped, ` +
    `teardown=${summary.teardownFailed ? "FAILED (sticky)" : "clean"}, exit=${summary.exitCode}`);
  log(`evidence: ${evidenceDir}`);
}

// Robust teardown: cleanup MUST run exactly once however the process ends — normal
// completion, a caught fatal, SIGINT/SIGTERM, or an UNCAUGHT exception. The
// SHARED cleanup promise guarantees concurrent signals/errors/finally all AWAIT
// THE SAME cleanup: the stop is never repeated and the process never exits
// prematurely while teardown is still running (the old boolean flag returned
// immediately for late callers, exiting mid-cleanup). finish is guarded against
// double-write; cleanup is TOTAL (an unexpected rejection is NET-RECORDED as a
// sticky failure — never silently passed).
let cleanupPromise = null;
function cleanupOnce() {
  if (cleanupPromise === null) {
    // SYNCHRONOUS: from this point NO new child may spawn (an interrupted or
    // unhandled flow must never continue spawning after cleanup started).
    teardownStarted = true;
    cleanupPromise = cleanup().catch((e) => {
      markTeardown(`cleanup rejected unexpectedly (${safeErrorSummary(e)})`);
    });
  }
  return cleanupPromise;
}

// Runtime handlers are registered ONLY under the direct-invocation gate —
// the imported path installs NO signal/unhandled handlers (the isolated pure
// tests prove the import inert). log() is synchronous + evidence-gated, so a
// handler can NEVER feed a rejection back into itself.
function registerRuntimeHandlers() {
  process.on("SIGINT", () => {
    // Await the SAME cleanup promise; never repeat the stop; never exit early.
    cleanupOnce().then(() => process.exit(130), () => process.exit(130));
  });
  process.on("SIGTERM", () => {
    cleanupOnce().then(() => process.exit(143), () => process.exit(143));
  });
  process.on("uncaughtException", (err) => {
    // SAFE bounded reason only — no raw stack in logs or evidence.
    const reason = safeErrorSummary(err);
    log(`uncaught exception (tearing down): ${reason}`);
    checks.push({ id: "fatal", name: "uncaught exception", passed: false,
                  evidence: null, error: reason });
    failures += 1;
    cleanupOnce().then(async () => { await finish(); process.exit(1); },
                      async () => { await finish(); process.exit(1); });
  });
  process.on("unhandledRejection", (reason) => {
    // NEVER masked (coordinator directive): a SAFE bounded reason is recorded
    // and counted as a failure, so the run fails at exit; bounded check
    // timeouts still decide the rest. Raw stacks/bodies are never logged.
    failures += 1;
    log(`unhandled rejection recorded (run will fail at exit; SAFE bounded reason only): ` +
      `${safeErrorSummary(reason)}`);
  });
}

// Run ONLY when executed directly (node tools/reload/harness.mjs via
// tools/reload/run). IMPORTS — isolated pure tests — NEVER start the harness;
// they exercise the REAL helpers exported below (never reimplementations).
function isDirectInvocation() {
  if (typeof process.argv[1] !== "string") return false;
  try { return fileURLToPath(import.meta.url) === realpathSync(process.argv[1]); }
  catch { return false; }
}
// Allocate ALL run-owned resources (temp copy, real pg guard, copy-derived
// paths) and enable evidence writing. Called ONLY here under the gate — the
// imported path allocates nothing and touches no real FS lifecycle.
function startRuntime() {
  copyDir = mkdtempSync(path.join(os.tmpdir(), `df-reload-${runId}-`));
  pgGuard = createReloadPgGuard({
    root, copyDir,
    lifecycle: {
      // Bounded, single-attempt stop through the COPY's own lifecycle helper
      // ONLY; output is never read or printed (it may carry container detail).
      stop() {
        execFileSync(path.join(copyDir, "tools/engine/pg-lifecycle.sh"), ["stop"],
          { cwd: copyDir, timeout: 120000, stdio: ["ignore", "ignore", "ignore"] });
      },
    },
    log,
  });
  agentJar = path.join(copyDir, "tools/reload/agent/dist/dev-reload-agent.jar");
  DIST_BUNDLE = path.join(copyDir, "browser/web/dist/main.js");
  evidenceEnabled = true;
}
if (isDirectInvocation()) {
  startRuntime();
  registerRuntimeHandlers();
  main()
    .catch(async (e) => {
      // SAFE bounded reason only — no raw stack, no execFileSync stderr/stdout
      // body in fatal logs or evidence (coordinator directive).
      const reason = safeErrorSummary(e);
      log(`fatal: ${reason}`);
      checks.push({ id: "fatal", name: "harness error", passed: false,
                    evidence: null, error: reason });
      failures += 1;
    })
    .then(async () => {
      // AWAIT THE SAME shared cleanup promise (never a second stop, never a
      // premature exit); cleanup is total — the catch NET-RECORDS rather than
      // silently passing an unexpected rejection.
      await cleanupOnce().catch((e) => {
        markTeardown(`cleanup rejected unexpectedly (${safeErrorSummary(e)})`);
      });
      await finish();
      // Propagate teardown failures even when every check passed.
      process.exit(exitCodeForFailures(failures));
    });
}

// TEST SURFACE — the REAL helpers (isolated pure tests exercise THESE, never
// reimplementations): sticky teardown bookkeeping, bounded child stop, the
// shared cleanup promise, the summary/exit decision, the spawn barrier and
// the guard state machine.
export const __teardownTestSurface = {
  readPgEnvPinned,
  proveC7SocketSequence,
  c7SafeDiagnostic,
  markTeardown,
  noteEvidenceWriteFailure,
  stopChildProc,
  cleanupOnce,
  withBound,
  stepTeardown,
  safeErrorSummary,
  exitCodeForFailures,
  inventoryViolations,
  isSkippedEvidence,
  buildSummary,
  assertNotTearingDown,
  pgGuard,
  get failures() { return failures; },
  get teardownFailures() { return teardownFailures; },
  get evidenceWriteFailures() { return evidenceWriteFailures; },
  get teardownStarted() { return teardownStarted; },
  get copyPreserved() { return copyPreserved; },
  get copyDir() { return copyDir; },
};