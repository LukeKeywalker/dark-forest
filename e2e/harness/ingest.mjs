// DarkForest M3 ingest e2e case module (executor E; e2e/harness/ingest.mjs).
// Owned file. Contract + evidence matrix: e2e/m3-ingest.md.
// STATIC-ONLY authoring: NOT executed in the writing slot; the first live run
// belongs to the coordinator's authorized build/e2e slot (build owner C).
//
// Independent synthetic observer-compatibility `ingest` case:
//   - the REAL Python darkforest.observers.reporter.Reporter (UNMODIFIED) is
//     driven by e2e/harness/synthetic-reporter.py over the real urllib outbox
//     to the real Scala /ingest endpoint (isolated temp SQLite, fake key
//     injected IN MEMORY via a patched Path.read_text for one fake path);
//   - the raw HTTP producer matrix (postIngest) plus INDEPENDENT read-only SQL
//     against the planned ingest storage surface (ingest_events / ingest_nodes
//     / ingest_managed — real column names; values checked via safe predicates
//     returning counts/booleans, never raw JSON);
//   - the actual live mounted M2 browser projection/history of the confirmed
//     legacy root (canonical canvas:<lowercase-uuid>), claim-revision
//     invariance, archive hide/reactivate, hidden-history denial;
//   - leak assertions: synthetic transcript input/output markers must never
//     appear on the wire (WS frames), in the DOM, or in node_events data.
//
// Safety envelope (coordinator directive):
//   - server.origin is validated to be EXACTLY the run-owned
//     http://127.0.0.1:<ephemeral port> origin; anything else refuses to run;
//   - redirects are never followed (redirect: "manual"; any 3xx throws — the
//     producer contract has no redirect), proxies are never used (Node fetch
//     ignores env proxies; the Python child gets a from-scratch env), and NO
//     endpoint is ever read from the environment (DARKFOREST_INGEST_URL and
//     friends are ignored by construction);
//   - producerToken is ephemeral synthetic, passed IN MEMORY only: to the
//     server's DF_INGEST_TOKEN via the dispatcher (integration point), to this
//     module as a parameter, and to the Python child via a stdin pipe. It is
//     never placed in argv, files, reports, or recorded details;
//   - PgHarness is used READ-ONLY here: this case performs NO SQL mutation.
//     Every fixture row in the M2 world is created through the real producer
//     path (reporter / postIngest), never by harness DDL/DML;
//   - every wait is deadline-bounded over OBSERVABLE state (SQL predicates,
//     HTTP statuses, DOM, stdout phases) — no blind sleeps;
//   - synthetic fixtures only; no real data, state, logs, env files, keys or
//     credentials; no external service is contacted.
import fs from "node:fs";
import path from "node:path";
import os from "node:os";
import net from "node:net";
import { spawn } from "node:child_process";
import { makeContext, waitUntil } from "./browser.mjs";
import {
  openM2App, domRowIds, clickRowById, freshHistoryRead, freshWindowRead, waitSql, connectRawM2,
} from "./m2.mjs";

// ---------------------------------------------------------------------------
// Synthetic fixture constants (deterministic; canonical lowercase UUIDs).
// ---------------------------------------------------------------------------
export const FOREST = "main";
export const ROOT_UUID = "3f2b7c9e-1a4d-4e8b-9c2f-6d8a1e3b5c7d"; // oak legacy root
export const MAPLE_UUID = "7c1e9d3b-5a2f-4c8e-b6d4-9f1a3c5e7b92"; // unauthorized workspace
export const ROOT_NODE = `canvas:${ROOT_UUID}`;
export const MAPLE_NODE = `canvas:${MAPLE_UUID}`;
export const T0 = 1700000000; // fixed synthetic epoch seconds (integer-valued)

export const DIGEST_A = "a".repeat(64);
export const DIGEST_B = "b".repeat(64);
export const DIGEST_C = "c".repeat(64);

// Leak markers: synthetic transcript input/output text that must NEVER appear
// on the wire, in the DOM, or in node_events data. Byte-identical constants
// are used by e2e/harness/synthetic-reporter.py (ENRICH_TRANSCRIPT_INPUT).
export const ENRICH_INPUT_MARKER = "SYNTHETIC-ENRICH-INPUT-9f2c";
export const LEAK_INPUT_MARKER = "SYNTHETIC-TRANSCRIPT-LEAK-8a1b";
export const LEAK_OUTPUT_MARKER = "SYNTHETIC-TRANSCRIPT-OUTPUT-52e9";
export const LEAK_MARKERS = Object.freeze([
  ENRICH_INPUT_MARKER, LEAK_INPUT_MARKER, LEAK_OUTPUT_MARKER,
]);

const ONE_MIB = 1048576;
const INGEST_PATHS = new Set(["/ingest", "/dark-forest/ingest"]);
const ORIGIN_RE = /^http:\/\/127\.0\.0\.1:(\d+)$/;
const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;
const KINDS = Object.freeze([
  "step", "create", "turn", "outcome", "activity", "coordination", "wait timing",
  "heartbeat", "usage", "tool error", "tool diagnostic", "link", "metadata", "diagnostic",
]);

// The exact evidence-id inventory for the `ingest` case (integration list for
// e2e/coverage.json + the dispatcher; kept in execution order).
export const M3_INGEST_EVIDENCE_IDS = Object.freeze([
  "ing-http-preflight-token-wired",
  "ing-reporter-baseline-delivery",
  "ing-reporter-restart-persistence",
  "ing-reporter-local-duplicate-merge",
  "ing-reporter-server-enrichment",
  "ing-reporter-conflict-quarantine-400",
  "ing-reporter-server400-split-quarantine",
  "ing-reporter-wrong-key-retry",
  "ing-http-auth-missing-401",
  "ing-http-auth-wrong-401",
  "ing-http-auth-cookie-ignored-401",
  "ing-http-duplicate-auth-header-401",
  "ing-http-invalid-mix-atomic-400",
  "ing-http-conflict-replay-400",
  "ing-http-conflict-source-400",
  "ing-http-clock-tie-by-event-id",
  "ing-http-clock-late-older-born-min",
  "ing-http-clock-newer-wins",
  "ing-http-first-seen-enrichment",
  "ing-http-cycle-inbatch-rollback",
  "ing-http-cycle-crossbatch-both-directions",
  "ing-http-exact-duplicate-inert",
  "ing-http-batch-1-204",
  "ing-http-batch-500-204",
  "ing-http-batch-501-400",
  "ing-http-batch-empty-400",
  "ing-http-size-1mib-204",
  "ing-http-size-over-1mib-413",
  "ing-http-size-mount2-1mib-204",
  "ing-http-size-mount2-over-413",
  "ing-http-chunked-1mib-204",
  "ing-http-chunked-over-1mib-413",
  "ing-http-size-zero-cl-413",
  "ing-http-malformed-utf8-400",
  "ing-http-204-empty-body",
  "ing-m2-legacy-root-projection",
  "ing-m2-legacy-root-visible-browser",
  "ing-m2-legacy-root-history",
  "ing-m2-archive-hide",
  "ing-m2-archive-hidden-history-denied",
  "ing-m2-reactivate-visible",
  "ing-m2-maple-root-ineligible",
  "ing-m2-claim-rev-unaffected",
  "ing-leak-transcript-not-in-wire",
  "ing-leak-transcript-not-in-dom",
  "ing-leak-history-safe-data",
]);

// ---------------------------------------------------------------------------
// postIngest — the raw producer POST used by the HTTP matrix (and reusable by
// the later `plant` case worker). Returns the integer HTTP status and ENFORCES
// the 204-truly-empty contract. Accepts:
//   events: array (JSON-serialized) | string (sent verbatim) | Uint8Array
//           (raw bytes — malformed-UTF-8 / exact-size probes)
//   options: { path = "/ingest" (or "/dark-forest/ingest"), chunked = false
//              (stream body => no Content-Length), auth = true, headers = {} }
// ---------------------------------------------------------------------------
export async function postIngest(server, producerToken, events, { path = "/ingest", chunked = false, auth = true, headers = {} } = {}) {
  const origin = validatedRunOrigin(server);
  if (!INGEST_PATHS.has(path)) {
    throw new Error(`postIngest: path ${JSON.stringify(path)} is not a known ingest mount (${[...INGEST_PATHS].join(", ")})`);
  }
  if (typeof producerToken !== "string" || producerToken.length === 0
      || producerToken.length > 512 || /[\r\n]/.test(producerToken)) {
    throw new Error("postIngest: producerToken must be a non-empty synthetic string without newlines");
  }
  let body;
  if (Array.isArray(events)) body = JSON.stringify(events);
  else if (typeof events === "string") body = events;
  else if (events instanceof Uint8Array) body = events;
  else throw new Error("postIngest: events must be an array, a string, or a Uint8Array");

  const reqHeaders = { "Content-Type": "application/json", ...headers };
  if (auth) reqHeaders.Authorization = `Bearer ${producerToken}`;

  let fetchBody = body;
  if (chunked) {
    const bytes = typeof body === "string" ? Buffer.from(body, "utf8") : body;
    fetchBody = byteStream(bytes, 65536);
  }
  const fetchOpts = {
    method: "POST",
    headers: reqHeaders,
    body: fetchBody,
    redirect: "manual", // the producer contract has NO redirect; never follow one
    signal: AbortSignal.timeout(15000),
  };
  // A stream request body REQUIRES duplex:"half" in the Fetch standard
  // (genuine no-Content-Length chunked probes).
  if (chunked) fetchOpts.duplex = "half";
  const res = await fetch(`${origin}${path}`, fetchOpts);
  const status = res.status;
  if (status >= 300 && status < 400) {
    throw new Error(`postIngest: server answered ${status} (redirect) at ${path} — redirects must never occur (NoRedirect parity)`);
  }
  if (status === 204) {
    // fetch DISCARDS the body of a 204, so the HEADER check is the real proof:
    // Content-Length must be absent or exactly "0"; the (discarded) body is
    // still read defensively.
    const cl = res.headers.get("content-length");
    if (cl !== null && cl !== "0") {
      throw new Error(`postIngest: 204 carried Content-Length: ${cl} (must be absent or 0)`);
    }
    const text = await res.text();
    if (text.length !== 0) {
      throw new Error(`postIngest: 204 must be truly empty (got ${text.length} chars)`);
    }
  }
  return status;
}

/** Validate the run-owned origin: EXACTLY http://127.0.0.1:<ephemeral port>. */
function validatedRunOrigin(server) {
  const origin = server?.origin;
  if (typeof origin !== "string") {
    throw new Error("ingest: server.origin unavailable (server not started?) — refusing to run");
  }
  const m = ORIGIN_RE.exec(origin);
  if (!m) {
    throw new Error(`ingest: server.origin ${JSON.stringify(origin)} is not the run-owned ` +
      "http://127.0.0.1:<ephemeral port> origin — refusing (no env endpoints, no foreign hosts)");
  }
  const port = Number(m[1]);
  if (!(port >= 1024 && port <= 65535)) {
    throw new Error(`ingest: port ${port} is not an ephemeral run-owned port — refusing`);
  }
  if (typeof server.port === "number" && server.port !== port) {
    throw new Error(`ingest: server.port (${server.port}) disagrees with server.origin port (${port})`);
  }
  return origin;
}

function byteStream(bytes, chunkSize) {
  let off = 0;
  return new ReadableStream({
    pull(controller) {
      if (off >= bytes.length) { controller.close(); return; }
      controller.enqueue(bytes.subarray(off, off + chunkSize));
      off += chunkSize;
    },
  });
}

/** Bounded wait that RECORDS a failure instead of throwing (fail-closed,
 *  but every evidence id is always executed/recorded — suite convention). */
async function boundedWait(fn, description, { timeoutMs = 15000, pollMs = 150 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (err) {
    return { ok: false, error: String(err?.message ?? err).slice(0, 200) };
  }
}

/** postIngest wrapper for probes whose transport outcome is part of the
 *  observation (413-with-large-body may race a loopback connection reset;
 *  server spec §8.3). Returns {status} or {error}; never throws. */
async function tryPost(server, producerToken, events, opts = {}) {
  try {
    return { status: await postIngest(server, producerToken, events, opts) };
  } catch (err) {
    return { error: String(err?.message ?? err).slice(0, 200) };
  }
}

// ---------------------------------------------------------------------------
// Read-only SQL helpers (PgHarness; NO mutation from this module). Every query
// is built from fixed synthetic constants only; values are verified via safe
// predicates returning counts/booleans (never raw JSON in evidence).
// ---------------------------------------------------------------------------
function safeId(value) {
  if (!SAFE_ID_RE.test(value)) throw new Error(`ingest: refusing to interpolate unsafe id: ${String(value).slice(0, 60)}`);
  return value;
}

async function pgCount(pg, query) { return pg.count(query); }

async function pgBool(pg, query) {
  const out = (await pg.sql(query)).trim();
  if (out !== "t" && out !== "f") {
    throw new Error(`ingest: pgBool expected t/f, got: ${out.slice(0, 80)}`);
  }
  return out === "t";
}

async function pgInt(pg, query) {
  const out = (await pg.sql(query)).trim();
  const n = Number(out);
  if (!Number.isFinite(n)) throw new Error(`ingest: pgInt expected a number, got: ${out.slice(0, 80)}`);
  return n;
}

/** count(*) FROM ingest_events for one event id (synthetic constant). */
const evCount = (pg, id) =>
  pgCount(pg, `SELECT count(*) FROM ingest_events WHERE forest_id = '${FOREST}' AND event_id = '${safeId(id)}'`);

/** count(*) FROM ingest_events for an event-id prefix. */
const evCountPrefix = (pg, prefix) =>
  pgCount(pg, `SELECT count(*) FROM ingest_events WHERE forest_id = '${FOREST}' AND event_id LIKE '${safeId(prefix)}%'`);

/** One boolean predicate over the stored payload of one event (jsonb path). */
const evBool = (pg, id, pred) =>
  pgBool(pg, `SELECT coalesce((SELECT (${pred}) FROM ingest_events ` +
    `WHERE forest_id = '${FOREST}' AND event_id = '${safeId(id)}'), false)`);

/** One boolean predicate over the stored node record (canonical encodeNode JSON). */
const nodeBool = (pg, nodeId, pred) =>
  pgBool(pg, `SELECT coalesce((SELECT (${pred}) FROM ingest_nodes ` +
    `WHERE forest_id = '${FOREST}' AND node_id = '${safeId(nodeId)}'), false)`);

/** md5(record) of one node row (bounded hex evidence; never raw record text). */
async function nodeRecordMd5(pg, nodeId) {
  const out = (await pg.sql(
    `SELECT md5(record) FROM ingest_nodes WHERE forest_id = '${FOREST}' AND node_id = '${safeId(nodeId)}'`)).trim();
  return out || null;
}

async function forestsHead(pg) {
  return pgInt(pg, `SELECT head FROM forests WHERE forest_id = '${FOREST}'`);
}

async function claimRev(pg, conversationId) {
  const out = (await pg.sql(
    `SELECT coalesce(claim_rev::text, 'absent') FROM conversations WHERE conversation_id = '${safeId(conversationId)}'`)).trim();
  return out;
}

async function auditCount(pg) {
  return pgCount(pg, `SELECT count(*) FROM audit WHERE forest_id = '${FOREST}'`);
}

async function receiptCount(pg) {
  return pgCount(pg, `SELECT count(*) FROM receipts WHERE forest_id = '${FOREST}'`);
}

// Payload-shape predicates (canonical ProducerJson event JSON; keys sorted).
const payloadKindIs = (kind) => `payload::jsonb ->> 'kind' = '${kind}'`;
const payloadDataText = (field, value) => `payload::jsonb -> 'data' ->> '${field}' = '${value}'`;
const payloadHasSource = `payload::jsonb ? 'source_ref'`;
const payloadSourceCallKey = (digest) => `payload::jsonb -> 'source_ref' ->> 'call_key' = '${digest}'`;
const payloadTranscriptInput = (text) => `payload::jsonb -> 'transcript' ->> 'input' = '${text}'`;
const payloadTText = (t) => `payload::jsonb ->> 't' = '${t}'`;

// Node-record predicates (canonical encodeNode JSON: {born, fields:{key:{clock,t,value}}}).
// The field value is the TAGGED union {kind, value} — the payload lives ONE
// level deeper: -> 'fields' -> '<key>' -> 'value' ->> 'value' (never a bare
// ->> 'value' on the field wrapper, which would compare the tagged object).
const recordBornText = (born) => `record::jsonb ->> 'born' = '${born}'`;
const recordFieldClock = (field, tText, clockKey) =>
  `record::jsonb -> 'fields' -> '${field}' ->> 't' = '${tText}' ` +
  `AND record::jsonb -> 'fields' -> '${field}' ->> 'clock' = '${clockKey}'`;
const recordFieldValue = (field, valueKind, value) =>
  `record::jsonb -> 'fields' -> '${field}' -> 'value' ->> 'kind' = '${valueKind}' ` +
  `AND record::jsonb -> 'fields' -> '${field}' -> 'value' ->> 'value' = '${value}'`;
const recordFieldParent = (parentNodeId) =>
  `record::jsonb -> 'fields' -> 'parent' -> 'value' ->> 'kind' = 'node' ` +
  `AND record::jsonb -> 'fields' -> 'parent' -> 'value' ->> 'value' = '${safeId(parentNodeId)}'`;

// ---------------------------------------------------------------------------
// Synthetic event builders (deterministic; integer-valued clocks unless a
// fractional-clock assertion explicitly needs one).
// ---------------------------------------------------------------------------
function ev(id, node, t, kind, data, extra = {}) {
  return { id, node, t, kind, data, ...extra };
}

const SESSION_NODE = "session:synthetic-ingest";

function m2FixtureEvents() {
  return [
    ev("ing-m2-create-oak", ROOT_NODE, T0 + 1000, "create",
      { conversation: ROOT_UUID, workspace: "oak" }),
    ev("ing-m2-field-1", ROOT_NODE, T0 + 1001, "metadata",
      { model: "synthetic-model", branch: "synthetic-branch" }),
    ev("ing-m2-field-2", ROOT_NODE, T0 + 1002, "activity",
      { activity: "thinking", activity_summary: "SYNTHETIC-ACTIVITY-SUMMARY-OK" }),
    ev("ing-m2-create-maple", MAPLE_NODE, T0 + 900, "create",
      { conversation: MAPLE_UUID, workspace: "maple" }),
  ];
}

const ARCHIVE_EVENT = ev("ing-m2-archive-1", ROOT_NODE, T0 + 1100, "metadata", { archived: true });
const REACTIVATE_EVENT = ev("ing-m2-reactivate-1", ROOT_NODE, T0 + 1110, "metadata", { archived: false });

// Leak fixture (NON-VACUOUS): session:synthetic-leak is ATTACHED to the
// VISIBLE oak root (a `link` event claiming parent=ROOT_NODE) and then carries
// a real tool error whose transcript input/output markers must never reach
// wire/UI/node_events. The tool error row must EXIST in node_events and its
// history must be READ (raw socket) and MOUNTED (browser pane) BEFORE any
// redaction check — a disconnected session that is never projected would
// provide no evidence (e2e/m3-ingest.md §5.4).
const LEAK_NODE = "session:synthetic-leak";
const LEAK_ATTACH_EVENT = ev("ing-leak-attach", LEAK_NODE, T0 + 700, "link", { parent: ROOT_NODE });
const LEAK_TRANSCRIPT_EVENT = ev("ing-leak-transcript", LEAK_NODE, T0 + 701,
  "tool error", { progress: 1 }, {
    transcript: {
      call_key: DIGEST_C, tool: "Bash", input: LEAK_INPUT_MARKER, output: LEAK_OUTPUT_MARKER,
      findings: [["synthetic_leak_label", "output"]], is_command: false,
    },
  });

// ---------------------------------------------------------------------------
// Python child management (synthetic-reporter.py). The producer token travels
// ONLY on the stdin pipe (private channel): never argv, never a file, never a
// report. The child env is built FROM SCRATCH (no proxies, no DARKFOREST_*,
// no user state); the driver scrubs again defensively.
// ---------------------------------------------------------------------------
function spawnReporterChild({ repoRoot, workDir, mode, endpoint, token, hardTimeoutMs }) {
  return new Promise((resolve, reject) => {
    const scriptPath = path.join(repoRoot, "e2e", "harness", "synthetic-reporter.py");
    if (!fs.existsSync(scriptPath)) {
      reject(new Error(`ingest: synthetic reporter script missing: ${scriptPath}`));
      return;
    }
    let child;
    try {
      child = spawn("python3", ["-B", scriptPath], {
        cwd: workDir,          // run-owned cwd (no real workspace paths in child state)
        env: {
          PATH: process.env.PATH ?? "/usr/local/bin:/usr/bin:/bin",
          PYTHONPATH: repoRoot,
          PYTHONIOENCODING: "utf-8",
          LC_ALL: "C.UTF-8",
          HOME: workDir,          // no real home state
          TMPDIR: workDir,        // sqlite temp files stay in the run work dir
        },
        stdio: ["pipe", "pipe", "pipe"],
      });
    } catch (err) {
      reject(new Error(`ingest: failed to spawn python3: ${err}`));
      return;
    }
    const phases = [];
    let stdoutBuf = "";
    let stderrTail = "";
    let settled = false;
    const finish = (fn) => { if (!settled) { settled = true; fn(); } };
    const killer = setTimeout(() => {
      // Hard bound: the driver's os._exit should already have ended it; if a
      // daemon thread ever hung, SIGTERM then SIGKILL guarantees NO worker
      // daemon outlives the case.
      try { child.kill("SIGTERM"); } catch { /* already gone */ }
      setTimeout(() => { try { child.kill("SIGKILL"); } catch { /* already gone */ } }, 2000);
    }, hardTimeoutMs);
    child.stdout.on("data", (d) => {
      stdoutBuf += d.toString();
      let idx;
      while ((idx = stdoutBuf.indexOf("\n")) >= 0) {
        const line = stdoutBuf.slice(0, idx).trim();
        stdoutBuf = stdoutBuf.slice(idx + 1);
        if (!line) continue;
        try { phases.push(JSON.parse(line)); } catch { phases.push({ phase: "unparsable", ok: false, error: line.slice(0, 160) }); }
      }
    });
    child.stderr.on("data", (d) => {
      stderrTail = (stderrTail + d.toString()).slice(-2000); // bounded; synthetic-only content
    });
    child.on("error", (err) => {
      clearTimeout(killer);
      finish(() => reject(new Error(`ingest: python3 spawn failed (${err.code ?? err.message}) — ` +
        "python3 is a suite prerequisite (characterization/run.sh checks it); no install in this slot")));
    });
    child.on("close", (code) => {
      clearTimeout(killer);
      finish(() => resolve({ phases, stderrTail, code }));
    });
    try {
      child.stdin.write(JSON.stringify({ mode, endpoint, key: token, workDir }) + "\n");
      child.stdin.end();
    } catch (err) {
      clearTimeout(killer);
      try { child.kill("SIGKILL"); } catch { /* ignore */ }
      finish(() => reject(new Error(`ingest: failed to write child stdin: ${err}`)));
    }
  });
}

function findPhase(phases, name) {
  return phases.find((p) => p && p.phase === name);
}

function phaseOk(phase, name) {
  if (!phase) throw new Error(`reporter: phase ${name} never emitted (child died or hung; see bounded stderr)`);
  if (phase.ok !== true) throw new Error(`reporter: phase ${name} failed: ${String(phase.error ?? "unknown").slice(0, 200)}`);
  return phase;
}

/** Conservative redaction for child stderr / error strings: Bearer tokens,
 *  absolute paths (real workspace/home/tmp), long hex runs. Never echoes
 *  secrets, config lines, or unredacted exception text. */
function redactText(s) {
  return String(s)
    .replace(/Bearer\s+\S+/g, "Bearer <redacted>")
    .replace(/\/[A-Za-z0-9_.\-\/]+/g, "<path>")
    .replace(/\b[0-9a-fA-F]{16,}\b/g, "<hex>")
    .slice(0, 300);
}

/** Best diagnostic from a failed child: the driver's own error phase line
 *  plus the bounded REDACTED stderr tail (never unredacted stderr/err text,
 *  never secrets or real workspace paths). */
function childFailureDetail(result, label) {
  const errPhase = result.phases.find((p) => p && p.ok === false);
  const detail = errPhase
    ? `phase=${errPhase.phase} error=${redactText(errPhase.error ?? "unknown")}`
    : "no error phase emitted (crash/hang?)";
  return `reporter ${label} child exited code=${result.code}; ${detail}; stderr(tail, redacted): ${redactText(result.stderrTail)}`;
}

// ---------------------------------------------------------------------------
// Phase: real Python Reporter compatibility (7 evidence ids).
// ---------------------------------------------------------------------------
async function phaseReporter({ server, pg, recorder, repoRoot, producerToken }) {
  const origin = validatedRunOrigin(server);
  const endpoint = `${origin}/ingest`; // built ONLY from the validated run-owned origin
  // Run-owned temp root: the REAL tmp dir with symlinks resolved, so the
  // cleanup guard below can never mistake a foreign path for run-owned data.
  const tmpRoot = fs.realpathSync(os.tmpdir());
  const workDir = fs.mkdtempSync(path.join(tmpRoot, "df-ingest-reporter-"));
  let mainResult = null;
  let wrongKeyResult = null;
  try {
    // --- main run: baseline / restart / local-merge / server-enrichment / conflict / split
    mainResult = await spawnReporterChild({
      repoRoot, workDir, mode: "main", endpoint, token: producerToken, hardTimeoutMs: 120000,
    });
    if (mainResult.code !== 0) {
      throw new Error(childFailureDetail(mainResult, "main"));
    }
    const baseline = phaseOk(findPhase(mainResult.phases, "baseline"), "baseline");
    const restart = phaseOk(findPhase(mainResult.phases, "restart"), "restart");
    const enrich = phaseOk(findPhase(mainResult.phases, "enrichment"), "enrichment");
    const conflict = phaseOk(findPhase(mainResult.phases, "conflict"), "conflict");
    const split = phaseOk(findPhase(mainResult.phases, "split"), "split");

    // Independent SQL verification of the reporter-delivered rows (safe predicates).
    const baselineDelivered = (await pgCount(pg,
      `SELECT count(*) FROM ingest_events WHERE forest_id = '${FOREST}' AND event_id IN (${baseline.ids.map((id) => `'${safeId(id)}'`).join(", ")})`));
    recorder.record("ing-reporter-baseline-delivery",
      baselineDelivered === 3,
      `reporter emitted/queued 3, delivered via real urllib 204 (queue drained, rejected 0); ` +
      `ingest_events rows for the 3 synthetic ids = ${baselineDelivered} (expected 3)`);

    const restartDelivered = (await pgCount(pg,
      `SELECT count(*) FROM ingest_events WHERE forest_id = '${FOREST}' AND event_id IN (${restart.ids.map((id) => `'${safeId(id)}'`).join(", ")})`));
    recorder.record("ing-reporter-restart-persistence",
      restart.survived === 2 && restartDelivered === 2,
      `2 queued rows survived the Reporter restart over the same SQLite file ` +
      `(survived=${restart.survived}) and delivered after restart (rows=${restartDelivered})`);

    // local duplicate merge: ONE row delivered, FIRST-seen label kept server-side.
    const localId = enrich.ids[0];
    const localMerged = await evBool(pg, localId, payloadDataText("activity_summary", "local-first-label")
      + ` AND ` + payloadDataText("tool_label", "Bash"));
    const localCount = await evCount(pg, localId);
    recorder.record("ing-reporter-local-duplicate-merge",
      localMerged && localCount === 1,
      `same-id duplicate emitted twice pre-delivery merged in the queue (localRows=${enrich.localRows}); ` +
      `stored once (count=${localCount}) with first-seen label + filled tool_label=${localMerged}`);

    // server-side enrichment across two deliveries: source filled, transcript
    // filled, FIRST label kept; no second node effect.
    const enrichId = enrich.ids[1];
    const [enrichCount, hasSource, sourceKey, transcriptIn, firstLabel] = await Promise.all([
      evCount(pg, enrichId),
      evBool(pg, enrichId, payloadHasSource),
      evBool(pg, enrichId, payloadSourceCallKey(DIGEST_A)),
      evBool(pg, enrichId, payloadTranscriptInput(enrich.enrichInput)),
      evBool(pg, enrichId, payloadDataText("activity_summary", "enrich-first-label")
        + ` AND ` + payloadDataText("tool_label", "Bash")),
    ]);
    recorder.record("ing-reporter-server-enrichment",
      enrichCount === 1 && hasSource && sourceKey && transcriptIn && firstLabel,
      `reporter redelivery enriched the stored record: count=${enrichCount} source_ref=${hasSource} ` +
      `call_key=${sourceKey} transcript_input=${transcriptIn} first_label_kept=${firstLabel}`);

    // conflict quarantine is LOCAL (merge_replay ValueError -> rejected 400);
    // the server-side 400 counterparts are ing-http-conflict-* below.
    recorder.record("ing-reporter-conflict-quarantine-400",
      conflict.queue === 1 && conflict.rejected === 1 && conflict.rejectedStatus === 400,
      `conflicting replay quarantined locally at 400 mirroring server 400 semantics ` +
      `(queue=${conflict.queue} rejected=${conflict.rejected}/${conflict.rejectedStatus}); original kept`);

    // server 400 split/quarantine: the real delivery() halving path.
    const poisonAbsent = await evCount(pg, split.poisonId);
    const okDelivered = (await pgCount(pg,
      `SELECT count(*) FROM ingest_events WHERE forest_id = '${FOREST}' AND event_id IN (${split.okIds.map((id) => `'${safeId(id)}'`).join(", ")})`));
    recorder.record("ing-reporter-server400-split-quarantine",
      split.queue === 0 && split.rejected === 1 && split.rejectedStatus === 400
        && poisonAbsent === 0 && okDelivered === 3,
      `server 400 split the batch by halving until the single poison row quarantined ` +
      `(rejected=${split.rejected}/${split.rejectedStatus}); poison rows in ingest_events=${poisonAbsent}; ` +
      `valid rows delivered=${okDelivered}/3`);

    // --- wrong-key probe: 401 retries with backoff, NEVER quarantines.
    // Least privilege: the child gets an explicitly WRONG synthetic key; the
    // real producerToken is never handed to it (the driver also ignores it).
    wrongKeyResult = await spawnReporterChild({
      repoRoot, workDir, mode: "wrongkey", endpoint,
      token: "synthetic-wrong-key-not-the-run-token", hardTimeoutMs: 30000,
    });
    if (wrongKeyResult.code !== 0) {
      throw new Error(childFailureDetail(wrongKeyResult, "wrongkey"));
    }
    const wrongkey = phaseOk(findPhase(wrongKeyResult.phases, "wrongkey"), "wrongkey");
    recorder.record("ing-reporter-wrong-key-retry",
      wrongkey.queue === 1 && wrongkey.rejected === 0,
      `wrong synthetic key: row retried (queue=${wrongkey.queue}) and NEVER quarantined ` +
      `(rejected=${wrongkey.rejected}) within the bounded negative window; ` +
      `positive 401 proof is ing-http-auth-wrong-401`);
  } finally {
    // NARROW cleanup: remove ONLY this run's own mkdtemp dir under the
    // resolved run-owned tmp root (never a broad/prefix sweep of tmpdir).
    try {
      if (path.dirname(workDir) === tmpRoot
        && path.basename(workDir).startsWith("df-ingest-reporter-")
        && fs.realpathSync(workDir) === workDir) {
        fs.rmSync(workDir, { recursive: true, force: true });
      }
    } catch { /* bounded best effort */ }
  }
}

// ---------------------------------------------------------------------------
// Phase: raw HTTP producer matrix (postIngest) + independent SQL (safe
// predicates). Every status is an integer from postIngest; 204 emptiness is
// enforced inside postIngest itself.
// ---------------------------------------------------------------------------
async function phaseHttpMatrix({ server, pg, recorder, producerToken }) {
  const probe = () => ev("ing-probe", SESSION_NODE, T0 + 1, "activity", { activity: "idle" });

  // --- preflight: the run token must be wired into the server env ---------
  let preflightStatus;
  try {
    preflightStatus = await postIngest(server, producerToken,
      [ev("ing-preflight-probe", SESSION_NODE, T0, "activity", { activity: "idle" })]);
  } catch (err) {
    recorder.record("ing-http-preflight-token-wired", false, `preflight threw: ${String(err.message).slice(0, 160)}`);
    throw new Error(`ingest preflight failed (${err.message}) — cannot continue the matrix`);
  }
  recorder.record("ing-http-preflight-token-wired", preflightStatus === 204,
    preflightStatus === 204
      ? "single valid batch with the run producerToken answered 204 (DF_INGEST_TOKEN wired in-memory)"
      : `preflight status=${preflightStatus} (expected 204) — the dispatcher must pass producerToken ` +
        "to the server process env as DF_INGEST_TOKEN (integration point; token never touches disk/argv)");
  if (preflightStatus !== 204) {
    throw new Error(`ingest preflight status=${preflightStatus}: producer token not accepted by the server — ` +
      "wire DF_INGEST_TOKEN from the same in-memory producerToken before running the matrix");
  }

  // --- auth matrix ---------------------------------------------------------
  const authProbe = [probe()];
  const missing = await postIngest(server, producerToken, authProbe, { auth: false });
  recorder.record("ing-http-auth-missing-401", missing === 401, `no Authorization header -> ${missing} (expected 401)`);

  const wrong = await postIngest(server, "synthetic-wrong-token-not-the-run-token", authProbe);
  recorder.record("ing-http-auth-wrong-401", wrong === 401, `wrong synthetic Bearer token -> ${wrong} (expected 401)`);

  const cookieOnly = await postIngest(server, producerToken, authProbe, {
    auth: false, headers: { Cookie: "df_session=synthetic-cookie-value-not-a-session" },
  });
  recorder.record("ing-http-auth-cookie-ignored-401", cookieOnly === 401,
    `synthetic df_session cookie WITHOUT Authorization -> ${cookieOnly} (expected 401; cookies never authenticate on /ingest)`);

  const dupAuth = await rawDuplicateAuthProbe(server, producerToken);
  recorder.record("ing-http-duplicate-auth-header-401", dupAuth.status === 401,
    `duplicate Authorization headers via raw socket -> ${dupAuth.status} (expected 401; never guess which to compare)`);

  // --- invalid mix + atomicity ---------------------------------------------
  const mixBody = [
    ev("ing-mix-valid", SESSION_NODE, T0 + 10, "activity", { activity: "idle" }),
    ev("ing-mix-invalid", SESSION_NODE, T0 + 11, "activity", { state: "bogus-state" }),
  ];
  const mixStatus = await postIngest(server, producerToken, mixBody);
  // One wire-shape representative: duplicate JSON keys fail closed (duplicateKey).
  const dupKeyBody = '[{"id":"ing-mix-dupkey","node":"' + SESSION_NODE + '","t":' + (T0 + 12) +
    ',"kind":"activity","data":{"activity":"idle","activity":"writing"}}]';
  const dupKeyStatus = await postIngest(server, producerToken, dupKeyBody);
  const [mixValidRows, mixInvalidRows, dupKeyRows] = await Promise.all([
    evCount(pg, "ing-mix-valid"), evCount(pg, "ing-mix-invalid"), evCount(pg, "ing-mix-dupkey"),
  ]);
  recorder.record("ing-http-invalid-mix-atomic-400",
    mixStatus === 400 && dupKeyStatus === 400 && mixValidRows === 0 && mixInvalidRows === 0 && dupKeyRows === 0,
    `valid+invalid mix -> ${mixStatus}, duplicate-key wire shape -> ${dupKeyStatus} (both 400); ` +
    `atomicity: rows persisted = ${mixValidRows}/${mixInvalidRows}/${dupKeyRows} (all 0 — phase 1 precedes ALL application)`);

  // --- conflicting replay (data + immutable field) --------------------------
  const c1 = ev("ing-conflict-data", SESSION_NODE, T0 + 20, "activity", { activity: "reading" });
  const c1Status = await postIngest(server, producerToken, [c1]);
  const c1b = await postIngest(server, producerToken,
    [ev("ing-conflict-data", SESSION_NODE, T0 + 20, "activity", { activity: "writing" })]);
  const c1Still = await evBool(pg, "ing-conflict-data", payloadDataText("activity", "reading"));
  // Same-batch conflicting duplicate: whole batch rolls back.
  const sameBatch = await postIngest(server, producerToken, [
    ev("ing-conflict-samebatch", SESSION_NODE, T0 + 21, "activity", { activity: "thinking" }),
    ev("ing-conflict-samebatch", SESSION_NODE, T0 + 21, "activity", { activity: "tool" }),
  ]);
  const sameBatchRows = await evCount(pg, "ing-conflict-samebatch");
  recorder.record("ing-http-conflict-replay-400",
    c1Status === 204 && c1b === 400 && c1Still && sameBatch === 400 && sameBatchRows === 0,
    `cross-batch conflicting replay -> ${c1b} (original 'reading' preserved=${c1Still}); ` +
    `same-batch conflicting duplicate -> ${sameBatch} with rows=${sameBatchRows} (atomic rollback)`);

  // --- conflicting source + conflicting clock --------------------------------
  const s1 = ev("ing-conflict-source", SESSION_NODE, T0 + 30, "activity", { activity: "reading" },
    { source_ref: { scope: "tool", call_key: DIGEST_A } });
  const s1Status = await postIngest(server, producerToken, [s1]);
  const s1b = await postIngest(server, producerToken, [
    ev("ing-conflict-source", SESSION_NODE, T0 + 30, "activity", { activity: "reading" },
      { source_ref: { scope: "tool", call_key: DIGEST_B } }),
  ]);
  const s1SourceKept = await evBool(pg, "ing-conflict-source", payloadSourceCallKey(DIGEST_A));
  const s2Status = await postIngest(server, producerToken,
    [ev("ing-conflict-time", SESSION_NODE, T0 + 31, "activity", { activity: "reading" })]);
  const s2b = await postIngest(server, producerToken,
    [ev("ing-conflict-time", SESSION_NODE, T0 + 32, "activity", { activity: "reading" })]);
  const s2TimeKept = await evBool(pg, "ing-conflict-time", payloadTText(String(T0 + 31)));
  recorder.record("ing-http-conflict-source-400",
    s1Status === 204 && s1b === 400 && s1SourceKept && s2Status === 204 && s2b === 400 && s2TimeKept,
    `differing source_ref -> ${s1b} (stored call_key preserved=${s1SourceKept}); ` +
    `differing immutable clock t -> ${s2b} (stored t=${T0 + 31} preserved=${s2TimeKept})`);

  // --- field clocks: tie by event-id code point, late older born=min, newer wins.
  // NOTE: 'low' sorts HIGHER than 'high' by code point, so the tie pair uses
  // EXPLICIT a/z ids ('z' > 'a'); the winner must win on VALUE and CLOCK.
  const clockNode = "session:synthetic-clock";
  const tieStatus = await postIngest(server, producerToken, [
    ev("ing-clock-tie-a", clockNode, T0 + 100, "activity", { activity: "thinking" }),
    ev("ing-clock-tie-z", clockNode, T0 + 100, "activity", { activity: "tool" }),
  ]);
  const tieOk = await nodeBool(pg, clockNode,
    recordFieldClock("activity", String(T0 + 100), "ing-clock-tie-z") + ` AND ` +
    recordFieldValue("activity", "text", "tool") + ` AND ` + recordBornText(String(T0 + 100)));
  recorder.record("ing-http-clock-tie-by-event-id", tieStatus === 204 && tieOk,
    `equal-time clocks decided by event-id code point ('z' > 'a'): winner 'ing-clock-tie-z' ` +
    `recorded with its VALUE ('tool') and CLOCK (status=${tieStatus}); born=${T0 + 100}`);

  const lateStatus = await postIngest(server, producerToken,
    [ev("ing-clock-late-old", clockNode, T0 + 50, "activity", { activity: "idle" })]);
  const lateOk = await nodeBool(pg, clockNode,
    recordBornText(String(T0 + 50)) + ` AND ` +
    recordFieldClock("activity", String(T0 + 100), "ing-clock-tie-z") + ` AND ` +
    recordFieldValue("activity", "text", "tool"));
  recorder.record("ing-http-clock-late-older-born-min", lateStatus === 204 && lateOk,
    `late older t=${T0 + 50}: born=min survives (${lateOk}); the losing clock never displaces the winner`);

  const newerStatus = await postIngest(server, producerToken,
    [ev("ing-clock-newer", clockNode, T0 + 200, "activity", { activity: "reading" })]);
  const newerOk = await nodeBool(pg, clockNode,
    recordFieldClock("activity", String(T0 + 200), "ing-clock-newer") + ` AND ` +
    recordFieldValue("activity", "text", "reading") + ` AND ` + recordBornText(String(T0 + 50)));
  recorder.record("ing-http-clock-newer-wins", newerStatus === 204 && newerOk,
    `newer t=${T0 + 200} wins the field clock (value 'reading'); born stays ${T0 + 50} (${newerOk})`);

  // --- first-seen enrichment (source fill, transcript fill, first labels win) --
  const enrichNode = "session:synthetic-enrich";
  const transcriptEvidence = {
    call_key: DIGEST_A, tool: "", input: "", output: "exit 2", findings: [], is_command: false,
  };
  const transcriptComplete = {
    call_key: DIGEST_A, tool: "Bash", input: ENRICH_INPUT_MARKER, output: "exit 2",
    findings: [["synthetic_finding", "input"]], is_command: true,
  };
  const e1Status = await postIngest(server, producerToken, [
    ev("ing-enrich-1", enrichNode, T0 + 300, "tool error",
      { progress: 1, activity_summary: "enrich-first-label" }, { transcript: transcriptEvidence }),
  ]);
  const e1Record0 = await nodeRecordMd5(pg, enrichNode);
  const e2Status = await postIngest(server, producerToken, [
    ev("ing-enrich-1", enrichNode, T0 + 300, "tool error",
      { progress: 1, activity_summary: "enrich-second-label", tool_label: "Bash" },
      { source_ref: { scope: "tool", call_key: DIGEST_A }, transcript: transcriptComplete }),
  ]);
  const e1Record1 = await nodeRecordMd5(pg, enrichNode);
  const [e1Count, e1Source, e1Transcript, e1Labels] = await Promise.all([
    evCount(pg, "ing-enrich-1"),
    evBool(pg, "ing-enrich-1", payloadHasSource),
    evBool(pg, "ing-enrich-1", payloadTranscriptInput(ENRICH_INPUT_MARKER)),
    evBool(pg, "ing-enrich-1", payloadDataText("activity_summary", "enrich-first-label")
      + ` AND ` + payloadDataText("tool_label", "Bash")),
  ]);
  recorder.record("ing-http-first-seen-enrichment",
    e1Status === 204 && e2Status === 204 && e1Count === 1 && e1Source && e1Transcript && e1Labels
      && e1Record0 !== null && e1Record0 === e1Record1,
    `redelivery enriched in place: count=${e1Count} source filled=${e1Source} transcript filled=${e1Transcript} ` +
    `first label kept + tool_label filled=${e1Labels}; node record md5 stable across enrichment ` +
    `(no double node effect)=${e1Record0 === e1Record1}`);

  // --- parent cycles: in-batch and cross-batch, BOTH directions, atomic ---------
  const cycX = "session:synthetic-cyc-x";
  const cycY = "session:synthetic-cyc-y";
  const inBatch = await postIngest(server, producerToken, [
    ev("ing-cyc-in-a", cycX, T0 + 400, "create", { parent: cycY }),
    ev("ing-cyc-in-b", cycY, T0 + 400, "create", { parent: cycX }),
  ]);
  const inBatchRows = await pgCount(pg,
    `SELECT count(*) FROM ingest_nodes WHERE forest_id = '${FOREST}' AND node_id IN ('${cycX}', '${cycY}')`);
  recorder.record("ing-http-cycle-inbatch-rollback", inBatch === 400 && inBatchRows === 0,
    `in-batch cycle (X->Y then Y->X) -> ${inBatch}; node rows=${inBatchRows} (total atomic rollback)`);

  const cycX2 = "session:synthetic-cyc-x2";
  const cycY2 = "session:synthetic-cyc-y2";
  const cycZ = "session:synthetic-cyc-z";
  const dir1a = await postIngest(server, producerToken,
    [ev("ing-cyc-d1-a", cycX2, T0 + 410, "create", { parent: cycY2 })]);
  const dir1b = await postIngest(server, producerToken, [
    ev("ing-cyc-d1-b", cycY2, T0 + 411, "create", { parent: cycX2 }),
    ev("ing-cyc-d1-z", cycZ, T0 + 412, "activity", { activity: "idle" }),
  ]);
  const dir1Ok = (await nodeBool(pg, cycX2, recordFieldParent(cycY2)))
    && (await pgCount(pg,
      `SELECT count(*) FROM ingest_nodes WHERE forest_id = '${FOREST}' AND node_id = '${cycY2}'`)) === 0;
  const dir1Rows = await pgCount(pg,
    `SELECT count(*) FROM ingest_nodes WHERE forest_id = '${FOREST}' AND node_id IN ('${cycY2}', '${cycZ}')`);
  const zRows = await evCount(pg, "ing-cyc-d1-z");
  const cycX3 = "session:synthetic-cyc-x3";
  const cycY3 = "session:synthetic-cyc-y3";
  const dir2a = await postIngest(server, producerToken,
    [ev("ing-cyc-d2-a", cycY3, T0 + 420, "create", { parent: cycX3 })]);
  const dir2b = await postIngest(server, producerToken,
    [ev("ing-cyc-d2-b", cycX3, T0 + 421, "create", { parent: cycY3 })]);
  const dir2Ok = (await nodeBool(pg, cycY3, recordFieldParent(cycX3)))
    && (await pgCount(pg,
      `SELECT count(*) FROM ingest_nodes WHERE forest_id = '${FOREST}' AND node_id = '${cycX3}'`)) === 0;
  recorder.record("ing-http-cycle-crossbatch-both-directions",
    dir1a === 204 && dir1b === 400 && dir1Ok && dir1Rows === 0 && zRows === 0
      && dir2a === 204 && dir2b === 400 && dir2Ok,
    `direction 1 (X2->Y2 first, Y2->X2 closing): ${dir1a}/${dir1b}, first claim preserved=${await nodeBool(pg, cycX2, recordFieldParent(cycY2))}, ` +
    `Y2/Z rows=${dir1Rows}/${zRows} (atomic); direction 2 (Y3->X3 first, X3->Y3 closing): ${dir2a}/${dir2b}, ` +
    `first claim preserved=${dir2Ok}`);

  // --- exact duplicate: inert (no new row, no head change, no rev change) -------
  const dupNode = "session:synthetic-dup";
  const headBeforeDup = await forestsHead(pg);
  const dupEvent = ev("ing-dup-1", dupNode, T0 + 500, "activity", { progress: 1 });
  const dupFirst = await postIngest(server, producerToken, [dupEvent]);
  const recordAfterFirst = await nodeRecordMd5(pg, dupNode);
  const headAfterFirst = await forestsHead(pg);
  const dupSecond = await postIngest(server, producerToken, [dupEvent]);
  const [dupCount, headAfterDup, recordAfterDup] = await Promise.all([
    evCount(pg, "ing-dup-1"), forestsHead(pg), nodeRecordMd5(pg, dupNode),
  ]);
  recorder.record("ing-http-exact-duplicate-inert",
    dupFirst === 204 && dupSecond === 204 && dupCount === 1
      && headAfterDup === headAfterFirst && recordAfterFirst === recordAfterDup && recordAfterFirst !== null,
    `exact duplicate redelivered: ${dupFirst}/${dupSecond}; rows=${dupCount}; forest head ` +
    `before-first=${headBeforeDup} after-first=${headAfterFirst} after-dup=${headAfterDup} ` +
    `(duplicate advanced nothing); node record md5 stable=${recordAfterFirst === recordAfterDup}`);

  // --- batch bounds 1..500 / 501 / empty --------------------------------------
  const b1 = await postIngest(server, producerToken,
    [ev("ing-batch-1", SESSION_NODE, T0 + 600, "activity", { activity: "idle" })]);
  recorder.record("ing-http-batch-1-204", b1 === 204, `1-event batch -> ${b1} (expected 204)`);

  const batch500 = [];
  for (let i = 0; i < 500; i++) {
    batch500.push(ev(`ing-b500-${String(i).padStart(3, "0")}`, SESSION_NODE, T0 + 601 + i,
      "activity", { activity: "idle" }));
  }
  const b500 = await postIngest(server, producerToken, batch500);
  const b500Rows = await evCountPrefix(pg, "ing-b500-");
  recorder.record("ing-http-batch-500-204", b500 === 204 && b500Rows === 500,
    `500-event batch -> ${b500}; stored rows=${b500Rows} (expected 500; upper bound accepted)`);

  const batch501 = batch500.map((e) => ({ ...e, id: e.id.replace("ing-b500-", "ing-b501-") }));
  batch501.push(ev("ing-b501-500", SESSION_NODE, T0 + 1101, "activity", { activity: "idle" }));
  const b501 = await postIngest(server, producerToken, batch501);
  const b501Mount2 = await postIngest(server, producerToken, batch501.slice(0, 2), { path: "/dark-forest/ingest" });
  const b501Rows = await evCountPrefix(pg, "ing-b501-");
  recorder.record("ing-http-batch-501-400", b501 === 400 && b501Mount2 === 204 && b501Rows === 2,
    `501-event batch -> ${b501} (oversizedBatch, bound re-checked at the store); ` +
    `2-event control on the second mount -> ${b501Mount2}; stored rows=${b501Rows} (the 501 batch persisted nothing)`);

  const emptyBatch = await postIngest(server, producerToken, "[]");
  const emptyBatchMount2 = await postIngest(server, producerToken, "[]", { path: "/dark-forest/ingest" });
  recorder.record("ing-http-batch-empty-400", emptyBatch === 400 && emptyBatchMount2 === 400,
    `empty JSON array -> ${emptyBatch} on /ingest and ${emptyBatchMount2} on /dark-forest/ingest ` +
    `(emptyBatch rejected at the producer boundary; Python's silent no-op is deliberately NOT reproduced)`);

  // --- size bounds: exactly 1 MiB and 1 MiB + 1 on BOTH mounts -----------------
  const sizeEvent = () => ev("ing-size-pad", SESSION_NODE, T0 + 650, "activity", { activity: "idle" });
  const padded = (extra) => {
    const text = JSON.stringify([sizeEvent()]);
    const pad = ONE_MIB - Buffer.byteLength(text, "utf8") + extra;
    if (pad < 1) throw new Error("ingest: base batch unexpectedly >= 1 MiB");
    return text + " ".repeat(pad); // trailing JSON whitespace parses (server spec §6 pin)
  };
  const size1 = await postIngest(server, producerToken, padded(0));
  recorder.record("ing-http-size-1mib-204", size1 === 204,
    `exactly ${ONE_MIB} bytes (valid batch + trailing whitespace) on /ingest -> ${size1} (expected 204)`);
  const sizeOver = await tryPost(server, producerToken, padded(1));
  recorder.record("ing-http-size-over-1mib-413", sizeOver.status === 413,
    `${ONE_MIB + 1} bytes on /ingest -> ${sizeOver.status ?? `transport: ${sizeOver.error}`} (expected 413 without reading the body)`);
  const size1m2 = await postIngest(server, producerToken, padded(0), { path: "/dark-forest/ingest" });
  recorder.record("ing-http-size-mount2-1mib-204", size1m2 === 204,
    `exactly ${ONE_MIB} bytes on /dark-forest/ingest -> ${size1m2} (expected 204; mount parity)`);
  const sizeOverM2 = await tryPost(server, producerToken, padded(1), { path: "/dark-forest/ingest" });
  recorder.record("ing-http-size-mount2-over-413", sizeOverM2.status === 413,
    `${ONE_MIB + 1} bytes on /dark-forest/ingest -> ${sizeOverM2.status ?? `transport: ${sizeOverM2.error}`} (expected 413; mount parity)`);

  // --- chunked (no Content-Length) boundary on /ingest --------------------------
  const chunk1 = await postIngest(server, producerToken, padded(0), { chunked: true });
  recorder.record("ing-http-chunked-1mib-204", chunk1 === 204,
    `chunked stream of exactly ${ONE_MIB} bytes (no Content-Length) -> ${chunk1} (expected 204)`);
  const chunkOver = await tryPost(server, producerToken, padded(1), { chunked: true });
  recorder.record("ing-http-chunked-over-1mib-413", chunkOver.status === 413,
    `chunked stream of ${ONE_MIB + 1} bytes -> ${chunkOver.status ?? `transport: ${chunkOver.error}`} (expected 413)`);

  // --- zero Content-Length -------------------------------------------------------
  const zeroCl = await postIngest(server, producerToken, "");
  recorder.record("ing-http-size-zero-cl-413", zeroCl === 413,
    `Content-Length 0 -> ${zeroCl} (expected 413; Python 0 < size parity)`);

  // --- malformed UTF-8 -------------------------------------------------------------
  const utf8Prefix = Buffer.from('[{"id":"ing-utf8-bad","node":"' + SESSION_NODE + '","t":' + (T0 + 700) +
    ',"kind":"activity","data":{"activity":"', "utf8");
  const utf8Bad = Buffer.concat([utf8Prefix, Buffer.from([0x69, 0xc3, 0x28, 0x22, 0x7d, 0x5d])]);
  const utf8Status = await postIngest(server, producerToken, new Uint8Array(utf8Bad));
  const utf8Rows = await evCount(pg, "ing-utf8-bad");
  recorder.record("ing-http-malformed-utf8-400", utf8Status === 400 && utf8Rows === 0,
    `invalid UTF-8 bytes -> ${utf8Status} (strict CharsetDecoder REPORT before parsing); rows=${utf8Rows}`);

  // --- 204 truly empty (explicit; postIngest enforces it on EVERY 204) ------------
  const emptyCheck = await postIngest(server, producerToken,
    [ev("ing-204-empty-check", SESSION_NODE, T0 + 710, "activity", { activity: "idle" })]);
  recorder.record("ing-http-204-empty-body", emptyCheck === 204,
    `204 verified truly empty (Content-Length absent or 0 — fetch discards 204 bodies so the ` +
    `header check is the real proof — plus empty body; enforced inside postIngest on every 204); status=${emptyCheck}`);

  // NOTE: the leak fixture (attach + tool error + positive row assert + raw
  // read + browser mount) lives in phaseM2Projection, where the oak root is
  // actually projected and visible — a disconnected session proves nothing.
}

/** Raw-socket probe: duplicate Authorization headers (fetch cannot duplicate). */
function rawDuplicateAuthProbe(server, producerToken) {
  return new Promise((resolve, reject) => {
    const origin = validatedRunOrigin(server);
    const port = Number(ORIGIN_RE.exec(origin)[1]);
    const body = JSON.stringify([ev("ing-dup-auth-probe", SESSION_NODE, T0 + 2, "activity", { activity: "idle" })]);
    const request =
      `POST /ingest HTTP/1.1\r\n` +
      `Host: 127.0.0.1:${port}\r\n` +
      `Authorization: Bearer ${producerToken}\r\n` +
      `Authorization: Bearer ${producerToken}\r\n` +
      `Content-Type: application/json\r\n` +
      `Content-Length: ${Buffer.byteLength(body, "utf8")}\r\n` +
      `Connection: close\r\n\r\n${body}`;
    const socket = net.connect({ host: "127.0.0.1", port });
    let response = "";
    let settled = false;
    const finish = (fn, arg) => { if (!settled) { settled = true; socket.destroy(); fn(arg); } };
    const timer = setTimeout(() => finish(reject, new Error("raw duplicate-auth probe timed out (bounded 5s)")), 5000);
    socket.on("connect", () => socket.write(request));
    socket.on("data", (d) => { response += d.toString(); });
    socket.on("error", (err) => { clearTimeout(timer); finish(reject, new Error(`raw probe socket error: ${err.message}`)); });
    socket.on("close", () => {
      clearTimeout(timer);
      const m = /^HTTP\/1\.[01] (\d{3})/.exec(response);
      finish(resolve, {
        status: m ? Number(m[1]) : null,
        sawConnectionClose: /connection:\s*close/i.test(response),
      });
    });
  });
}

/** One m2.history read over a REAL socket, keeping the RAW frame text for
 *  marker checks (readHistoryRaw discards it). Mirrors readHistoryRaw's exact
 *  ACK (history slot ACKs through "0" with the frame's actual wire bytes).
 *  Returns {page (parsed), rawText}. */
async function readHistoryRawText(server, actor, nodeId) {
  const { client } = await connectRawM2(server, actor);
  try {
    const subId = `hhist-leak-${process.pid}`;
    const generation = "1";
    client.sendText(JSON.stringify({
      v: 1, type: "m2.history", subId, generation, nodeId, cursor: null, limit: 50,
    }));
    // nextText resolves with the RAW wire text (see readHistoryRaw).
    const rawText = await client.nextText(
      (o) => o.type === "m2.historyPage" && String(o.subId ?? "") === subId &&
        String(o.generation ?? "") === generation, 10000);
    const bytes = Buffer.byteLength(rawText, "utf8");
    client.sendText(JSON.stringify({
      v: 1, type: "m2.applied", subId, generation, through: "0", bytes,
    }));
    return { page: JSON.parse(rawText), rawText };
  } finally {
    // RawWsClient.close() is SYNCHRONOUS (freshWindowRead convention).
    try { client.close(); } catch { /* already closed */ }
  }
}

// ---------------------------------------------------------------------------
// Page-level WebSocket capture (test-only init script, installed BEFORE any
// page script on every navigation — the M1 stale-owner pattern). Captured
// frames are synthetic-only traffic; bounded at 500 frames.
// ---------------------------------------------------------------------------
function wireCaptureInitScript() {
  return `
(function () {
  window.__dfIngestWire = [];
  const OrigWS = window.WebSocket;
  function WrappedWS(url, protocols) {
    const ws = protocols === undefined ? new OrigWS(url) : new OrigWS(url, protocols);
    ws.addEventListener("message", function (ev) {
      if (window.__dfIngestWire.length < 500) window.__dfIngestWire.push(String(ev.data ?? ""));
    });
    return ws;
  }
  WrappedWS.prototype = OrigWS.prototype;
  window.WebSocket = WrappedWS;
})();
`;
}

// ---------------------------------------------------------------------------
// Phase: actual live mounted M2 browser projection/history of the confirmed
// legacy root + claim-rev invariance + archive hide/reactivate + hidden
// history denial + maple ineligibility.
//
// The legacy root is NEVER seeded by harness SQL: its conversations/nodes/
// node_flat rows come into existence through the REAL producer path (the
// create/field events below are ingested via postIngest and the ingest
// storage bridge writes the M2 projection rows with the SAME canonical id).
// This phase therefore doubles as the bridge contract check.
// ---------------------------------------------------------------------------
async function phaseM2Projection({ server, pg, browser, contexts, recorder, producerToken, baseline }) {
  // One person = one independent isolated browser context (suite convention).
  const ctx = await makeContext(browser, server, "ana");
  contexts.push(ctx);
  // Open the mounted page BEFORE ingesting the fixture: the root must reach
  // the live UI through the real projection path (journal/patch invalidation
  // per tools/engine/m3-ingest.md §6), not merely via a fresh read.
  const page = await openM2App(ctx, server, { initScript: wireCaptureInitScript() });

  const fixtureStatus = await postIngest(server, producerToken, m2FixtureEvents());
  if (fixtureStatus !== 204) {
    throw new Error(`ingest M2 fixture batch rejected: status=${fixtureStatus} (expected 204)`);
  }

  // --- 35: canonical projection in SQL (conversations/nodes/node_flat) -------
  const projectionPredicate = `
    (SELECT count(*) = 1 FROM conversations
      WHERE forest_id = '${FOREST}' AND conversation_id = '${ROOT_NODE}'
        AND workspace_id = 'oak' AND owner_id IS NULL AND claim_rev = 0)
    AND (SELECT count(*) = 1 FROM nodes
      WHERE forest_id = '${FOREST}' AND node_id = '${ROOT_NODE}' AND conversation_id = '${ROOT_NODE}')
    AND (SELECT count(*) = 1 FROM node_flat
      WHERE forest_id = '${FOREST}' AND node_id = '${ROOT_NODE}' AND conversation_id = '${ROOT_NODE}'
        AND workspace_id = 'oak' AND NOT chain_hidden)
    AND (SELECT count(*) = 1 FROM ingest_events
      WHERE forest_id = '${FOREST}' AND event_id = 'ing-m2-create-oak')`;
  await waitSql(pg, "legacy root canonical projection (conversations/nodes/node_flat)", async () => {
    const out = await pg.sql(`SELECT ${projectionPredicate}`);
    return out.trim() === "t";
  }, { timeoutMs: 20000 });
  const [convOk, nodeOk, flatOk] = await Promise.all([
    pgBool(pg, `SELECT count(*) = 1 FROM conversations WHERE forest_id = '${FOREST}' AND conversation_id = '${ROOT_NODE}' AND workspace_id = 'oak' AND owner_id IS NULL AND claim_rev = 0`),
    pgBool(pg, `SELECT count(*) = 1 FROM nodes WHERE forest_id = '${FOREST}' AND node_id = '${ROOT_NODE}' AND conversation_id = '${ROOT_NODE}'`),
    pgBool(pg, `SELECT count(*) = 1 FROM node_flat WHERE forest_id = '${FOREST}' AND node_id = '${ROOT_NODE}' AND conversation_id = '${ROOT_NODE}' AND workspace_id = 'oak' AND NOT chain_hidden`),
  ]);
  recorder.record("ing-m2-legacy-root-projection", convOk && nodeOk && flatOk,
    `canonical id ${ROOT_NODE} shared by conversations/nodes/node_flat (workspace oak, free, rev 0): ` +
    `conversations=${convOk} nodes=${nodeOk} node_flat=${flatOk}; rows created ONLY via the producer path`);

  // --- 36: the mounted M2 window shows the root (live convergence) -----------
  const visible = await boundedWait(async () =>
    ((await domRowIds(page)).includes(ROOT_NODE)) ? true : false,
  `mounted window shows legacy root ${ROOT_NODE}`, { timeoutMs: 20000 });
  recorder.record("ing-m2-legacy-root-visible-browser", visible.ok === true,
    visible.ok
      ? `ana's live mounted progressive window rendered the canonical root row (id ${ROOT_NODE})`
      : `root row never rendered in the live window: ${visible.error}`);

  // --- leak fixture (NON-VACUOUS, must precede every redaction check) -------
  // Attach the leak session to the VISIBLE oak root, give it a real tool
  // error, then positively assert the row exists, READ its history over a
  // REAL socket, and MOUNT it in the browser pane (the pane load travels the
  // page's own WS — captured by the wire init script).
  const leakAttach = await postIngest(server, producerToken, [LEAK_ATTACH_EVENT]);
  const leakEvent = await postIngest(server, producerToken, [LEAK_TRANSCRIPT_EVENT]);
  if (leakAttach !== 204 || leakEvent !== 204) {
    throw new Error(`ingest: leak fixture rejected (attach=${leakAttach} event=${leakEvent}; expected 204/204) — ` +
      "the leak assertions would be vacuous, failing closed before the leak phase");
  }
  // Positive: the tool error row EXISTS in node_events for the attached node.
  const leakRowPositive = await waitSql(pg, "leak node tool-error row exists in node_events", async () =>
    (await pgCount(pg, `SELECT count(*) FROM node_events WHERE node_id = '${LEAK_NODE}' AND kind = 'tool error'`)) >= 1,
  { timeoutMs: 15000 }).then(() => true, () => false);
  // Raw-socket history read (REAL socket; raw frame text checked for markers).
  const leakRaw = await readHistoryRawText(server, "ana", LEAK_NODE);
  const leakRawRows = Array.isArray(leakRaw.page.rows) ? leakRaw.page.rows.length : 0;
  const leakRawNoMarker = !LEAK_MARKERS.some((m) => leakRaw.rawText.includes(m));
  // Browser mount: the child row appears in the window band list, then the
  // mounted history pane loads it over the PAGE's socket.
  const leakRowVisible = await boundedWait(async () =>
    ((await domRowIds(page)).includes(LEAK_NODE)) ? true : false,
  `mounted window shows the attached leak node ${LEAK_NODE}`, { timeoutMs: 20000 });
  let leakPaneRows = 0;
  if (leakRowVisible.ok) {
    await clickRowById(page, LEAK_NODE);
    const pane = await boundedWait(async () => {
      const n = await page.evaluate(() => document.querySelectorAll(".history-row").length);
      return n >= 1 ? n : false;
    }, `mounted history pane shows rows for ${LEAK_NODE}`, { timeoutMs: 12000 });
    leakPaneRows = pane.ok ? pane.value : 0;
  }
  const leak = {
    rowPositive: leakRowPositive,
    rawRows: leakRawRows,
    rawNoMarker: leakRawNoMarker,
    rowVisible: leakRowVisible.ok === true,
    paneRows: leakPaneRows,
  };

  // --- 37: history (independent raw read + the mounted history pane) ---------
  const hist = await freshHistoryRead(server, "ana", ROOT_NODE);
  const histRowsOk = Array.isArray(hist.rows) && hist.rows.length >= 1;
  const histKindsOk = Array.isArray(hist.rows) && hist.rows.every((r) => KINDS.includes(String(r.kind ?? "")));
  const histLeakOk = !LEAK_MARKERS.some((m) => JSON.stringify(hist.rows ?? []).includes(m));
  await clickRowById(page, ROOT_NODE);
  const domHistory = await boundedWait(async () => {
    const n = await page.evaluate(() => document.querySelectorAll(".history-row").length);
    return n >= 1 ? n : false;
  }, "mounted history pane shows rows for the selected root", { timeoutMs: 12000 });
  const domHistoryRows = domHistory.ok ? domHistory.value : 0;
  recorder.record("ing-m2-legacy-root-history",
    histRowsOk && histKindsOk && histLeakOk && domHistory.ok,
    `raw history rows=${Array.isArray(hist.rows) ? hist.rows.length : "n/a"} (kinds in the closed 14-kind ` +
    `vocabulary=${histKindsOk}, no leak markers=${histLeakOk}); mounted pane rows=${domHistoryRows}` +
    (domHistory.ok ? "" : ` (DOM wait failed: ${domHistory.error})`));
  // (leak fixture evidence is folded into the phaseLeaks ids below)

  // --- 39: archive hide (metadata archived=true -> managed -> hidden) --------
  const archStatus = await postIngest(server, producerToken, [ARCHIVE_EVENT]);
  const managedArchiveOk = await waitSql(pg, "managed archive record", async () => pgBool(pg,
    `SELECT count(*) = 1 FROM ingest_managed WHERE forest_id = '${FOREST}' AND conversation_id = '${ROOT_UUID}'` +
    ` AND action = 'archive' AND changed = ${T0 + 1100} AND event_id = 'ing-m2-archive-1'`),
  { timeoutMs: 15000 }).then(() => true, () => false);
  const hiddenOk = await waitSql(pg, "archive hides the root (conversation hidden or projection chain_hidden)",
    async () => pgBool(pg,
      `SELECT coalesce((SELECT hidden FROM conversations WHERE conversation_id = '${ROOT_NODE}'), false)` +
      ` OR coalesce((SELECT chain_hidden FROM node_flat WHERE forest_id = '${FOREST}' AND node_id = '${ROOT_NODE}'), false)`),
    { timeoutMs: 15000 }).then(() => true, () => false);
  const winAfterHide = await freshWindowRead(server, "ana", {});
  const winExcludesRoot = !winAfterHide.rows.includes(ROOT_NODE);
  const domAbsent = await boundedWait(async () =>
    !((await domRowIds(page)).includes(ROOT_NODE)) ? true : false,
  `mounted window drops the archived root ${ROOT_NODE}`, { timeoutMs: 12000 });
  recorder.record("ing-m2-archive-hide",
    archStatus === 204 && managedArchiveOk && hiddenOk && winExcludesRoot && domAbsent.ok === true,
    `metadata archived=true -> ${archStatus}; managed record=${managedArchiveOk}; hidden propagation=${hiddenOk}; ` +
    `fresh authorized window excludes root=${winExcludesRoot}; live DOM drops root=${domAbsent.ok === true}` +
    (domAbsent.ok ? "" : ` (DOM wait failed: ${domAbsent.error})`));

  // --- 40: hidden history is denied (no leak of rows/revision) ---------------
  const histDenied = await freshHistoryRead(server, "ana", ROOT_NODE);
  recorder.record("ing-m2-archive-hidden-history-denied",
    Array.isArray(histDenied.rows) && histDenied.rows.length === 0,
    `history of the hidden root returns an empty page ` +
    `(rows=${Array.isArray(histDenied.rows) ? histDenied.rows.length : "n/a"}); denial carries no owner/revision`);

  // --- 41: reactivate (archived=false at a later clock) -----------------------
  const reStatus = await postIngest(server, producerToken, [REACTIVATE_EVENT]);
  const managedActiveOk = await waitSql(pg, "managed active record", async () => pgBool(pg,
    `SELECT count(*) = 1 FROM ingest_managed WHERE forest_id = '${FOREST}' AND conversation_id = '${ROOT_UUID}'` +
    ` AND action = 'active' AND changed = ${T0 + 1110} AND event_id = 'ing-m2-reactivate-1'`),
  { timeoutMs: 15000 }).then(() => true, () => false);
  const visibleAgainOk = await waitSql(pg, "reactivation unhides the root", async () => pgBool(pg,
    `SELECT NOT (coalesce((SELECT hidden FROM conversations WHERE conversation_id = '${ROOT_NODE}'), false)` +
    ` OR coalesce((SELECT chain_hidden FROM node_flat WHERE forest_id = '${FOREST}' AND node_id = '${ROOT_NODE}'), false))`),
    { timeoutMs: 15000 }).then(() => true, () => false);
  const domPresentAgain = await boundedWait(async () =>
    ((await domRowIds(page)).includes(ROOT_NODE)) ? true : false,
  `mounted window re-shows the reactivated root ${ROOT_NODE}`, { timeoutMs: 12000 });
  const histBack = await freshHistoryRead(server, "ana", ROOT_NODE);
  const histBackOk = Array.isArray(histBack.rows) && histBack.rows.length >= 1;
  recorder.record("ing-m2-reactivate-visible",
    reStatus === 204 && managedActiveOk && visibleAgainOk && domPresentAgain.ok === true && histBackOk,
    `metadata archived=false at t=${T0 + 1110} -> ${reStatus}; managed active=${managedActiveOk}; ` +
    `unhidden=${visibleAgainOk}; live DOM re-shows root=${domPresentAgain.ok === true}; history rows back=${histBackOk}` +
    (domPresentAgain.ok ? "" : ` (DOM wait failed: ${domPresentAgain.error})`));

  // --- 42: maple workspace is unauthorized for ana (grant gating) -------------
  const winIds = (await freshWindowRead(server, "ana", {})).rows;
  const mapleAbsentFromWindow = !winIds.includes(MAPLE_NODE);
  const mapleHist = await freshHistoryRead(server, "ana", MAPLE_NODE);
  const mapleHistDenied = Array.isArray(mapleHist.rows) && mapleHist.rows.length === 0;
  const mapleSqlDenied = await pgBool(pg,
    `SELECT NOT EXISTS (SELECT 1 FROM node_flat n WHERE n.forest_id = '${FOREST}' AND n.node_id = '${MAPLE_NODE}'` +
    ` AND NOT n.chain_hidden AND EXISTS (SELECT 1 FROM membership_grants mg` +
    ` WHERE mg.forest_id = n.forest_id AND mg.actor_id = 'ana' AND mg.workspace_id = n.workspace_id` +
    ` AND mg.permission = 'Read'))`);
  recorder.record("ing-m2-maple-root-ineligible",
    mapleAbsentFromWindow && mapleHistDenied && mapleSqlDenied,
    `workspace maple maps to an unauthorized workspace for ana: window excludes root=${mapleAbsentFromWindow}; ` +
    `direct history empty=${mapleHistDenied}; SQL eligibility denied=${mapleSqlDenied}`);

  // --- 38: SQL claim revision untouched by ALL ingest activity ---------------
  const targetRevNow = await claimRev(pg, "conv-oak-target");
  const rootRevNow = await claimRev(pg, ROOT_NODE);
  const auditNow = await auditCount(pg);
  const receiptsNow = await receiptCount(pg);
  recorder.record("ing-m2-claim-rev-unaffected",
    baseline.targetRev === "7" && targetRevNow === "7" && rootRevNow === "0"
      && auditNow === baseline.audit && receiptsNow === baseline.receipts,
    `run telemetry never increments the claim revision: conv-oak-target ${baseline.targetRev} -> ${targetRevNow} ` +
    `(seed rev 7 held), legacy root rev=${rootRevNow}; audit rows ${baseline.audit} -> ${auditNow}; ` +
    `receipts ${baseline.receipts} -> ${receiptsNow} (ingest writes neither)`);

  return { page, leak };
}

// ---------------------------------------------------------------------------
// Phase: no data leaks (transcript input/output markers absent from wire, DOM
// and node_events; history data bounded-safe JSON with closed kinds).
// ---------------------------------------------------------------------------
async function phaseLeaks({ pg, recorder, page, leak }) {
  // 43: wire — every frame the mounted page received over its real socket.
  // NON-VACUOUS: the leak node's tool error row positively EXISTS, its
  // history was READ over a real socket (raw frame checked for markers) and
  // MOUNTED in the browser pane — the pane load travels the page's own
  // captured socket. A disconnected, never-projected session proves nothing.
  const wire = await page.evaluate(() => (window.__dfIngestWire ?? []).join("\n"));
  const wireNonVacuous = wire.length > 0 && leak.rowPositive && leak.rawRows >= 1
    && leak.rowVisible && leak.paneRows >= 1;
  const wireLeak = LEAK_MARKERS.find((m) => wire.includes(m)) ?? null;
  recorder.record("ing-leak-transcript-not-in-wire",
    wireNonVacuous && wireLeak === null && leak.rawNoMarker,
    `wire non-vacuous=${wireNonVacuous} (captured ${wire.length} chars; leak row exists=${leak.rowPositive}; ` +
    `raw-socket history rows=${leak.rawRows}; mounted pane rows=${leak.paneRows}); ` +
    `marker in page wire=${wireLeak ?? "none"}; marker in raw history frame=${leak.rawNoMarker ? "none" : "FOUND"}`);

  // 44: DOM — rendered text (rows, inspector, history pane) carries no marker;
  // the mounted leak history pane itself is rendered (non-vacuous for the node).
  const domText = await page.evaluate(() => document.body?.innerText ?? "");
  const domLeak = LEAK_MARKERS.find((m) => domText.includes(m)) ?? null;
  recorder.record("ing-leak-transcript-not-in-dom", domLeak === null && leak.paneRows >= 1,
    `no transcript marker in the mounted page's rendered text=${domLeak === null}; ` +
    `leak history pane rows rendered=${leak.paneRows} (non-vacuous for the attached node)`);

  // 45: node_events — bounded safe per-event data only. The kind-vocabulary
  // check is scoped to THIS case's synthetic ingest nodes (seeded M1/M2 kinds
  // include values like 'observer' outside the producer 14-kind vocabulary)
  // and requires NONZERO rows (non-vacuous). The marker scan stays global
  // (the markers are unique synthetic strings).
  const SYNTHETIC_NODES = [
    SESSION_NODE, "session:synthetic-clock", "session:synthetic-enrich",
    "session:synthetic-cyc-x", "session:synthetic-cyc-y", "session:synthetic-cyc-x2",
    "session:synthetic-cyc-y2", "session:synthetic-cyc-z", "session:synthetic-cyc-x3",
    "session:synthetic-cyc-y3", "session:synthetic-dup", LEAK_NODE,
    "session:synthetic-ingest-a1", "agent:synthetic-ingest-a2",
    "session:synthetic-enrich-reporter", "session:synthetic-split",
    "session:synthetic-conflict-reporter", ROOT_NODE, MAPLE_NODE,
  ].map(safeId);
  const nodeInList = SYNTHETIC_NODES.map((n) => `'${n}'`).join(", ");
  const scopedRows = await pgCount(pg,
    `SELECT count(*) FROM node_events WHERE node_id IN (${nodeInList})`);
  const leakRows = await pgCount(pg,
    `SELECT count(*) FROM node_events WHERE data LIKE '%${ENRICH_INPUT_MARKER}%'` +
    ` OR data LIKE '%${LEAK_INPUT_MARKER}%' OR data LIKE '%${LEAK_OUTPUT_MARKER}%'`);
  const badKindRows = await pgCount(pg,
    `SELECT count(*) FROM node_events WHERE node_id IN (${nodeInList})` +
    ` AND kind NOT IN (${KINDS.map((k) => `'${k}'`).join(", ")})`);
  let jsonSafe = true;
  let jsonErr = "";
  try {
    // An invalid-JSON row makes this query fail loudly (fail-closed, never masked).
    const badJson = await pgCount(pg, `SELECT count(*) FROM node_events WHERE NOT (data::jsonb IS NOT NULL)`);
    jsonSafe = badJson === 0;
  } catch (err) {
    jsonSafe = false;
    jsonErr = String(err.message).slice(0, 120);
  }
  recorder.record("ing-leak-history-safe-data", leakRows === 0 && badKindRows === 0 && jsonSafe && scopedRows > 0,
    `node_events: leak-marker rows=${leakRows} (expected 0, global scan); ` +
    `scoped synthetic-node rows=${scopedRows} (expected > 0, non-vacuous); ` +
    `kinds outside the closed 14-vocabulary (scoped)=${badKindRows} (expected 0); ` +
    `data JSON-parseable=${jsonSafe}${jsonErr ? ` (${jsonErr})` : ""}`);
}

// ---------------------------------------------------------------------------
// runIngestCase — the case entry point the dispatcher invokes.
//   { server, pg, browser, contexts, recorder, repoRoot, producerToken }
// producerToken: ephemeral SYNTHETIC value generated IN MEMORY by the Node
// harness for this run only; the dispatcher must pass the SAME value to the
// server process env as DF_INGEST_TOKEN (integration point). It is used here
// exclusively via postIngest headers and the reporter child's stdin pipe —
// never argv, never a file, never a recorded detail.
// ---------------------------------------------------------------------------
export async function runIngestCase({ server, pg, browser, contexts, recorder, repoRoot, producerToken }) {
  // Fail fast on anything that is not the run-owned origin (no env endpoints).
  validatedRunOrigin(server);
  if (typeof producerToken !== "string" || producerToken.length === 0
      || producerToken.length > 512 || /[\r\n]/.test(producerToken)) {
    throw new Error("runIngestCase: producerToken must be a non-empty synthetic in-memory string (no newlines)");
  }

  // Baseline BEFORE any ingest: claim-revision invariance reference.
  const baseline = {
    targetRev: await claimRev(pg, "conv-oak-target"),
    audit: await auditCount(pg),
    receipts: await receiptCount(pg),
    head: await forestsHead(pg),
  };

  await phaseReporter({ server, pg, recorder, repoRoot, producerToken });
  await phaseHttpMatrix({ server, pg, recorder, producerToken });
  const { page, leak } = await phaseM2Projection({ server, pg, browser, contexts, recorder, producerToken, baseline });
  await phaseLeaks({ pg, recorder, page, leak });
  // Contexts are closed by the dispatcher (suite convention); nothing to clean
  // here beyond the run-owned temp work dirs handled inside each phase.
}
