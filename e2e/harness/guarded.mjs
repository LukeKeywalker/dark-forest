// DarkForest M4 guarded e2e case module (Pi-Base-Local Qwen4).
// M4-T2: promoted from the isolated corrected draft at
// target/verification/m4-T-draft/e2e/harness/guarded.mjs (M4-T1 STATIC),
// with the M4-C3 applied-delete receipt exception folded into the phase 12
// replay expectation (tools/engine/m4-management.md §2.4).
// Source lineage: e2e/harness/guarded.mjs (M4-G1). Every correction below is
// source-grounded, verified against the ACTUAL
// e2e/harness/{ingest,pg,main,server}.mjs APIs, the V9 schema,
// wire/m4-contract.md, server/{m4-contract,M4Session,M4Worker}.scala,
// postgres PgStore.scala, core {Validate,ProducerJson,Management,Decision,
// Policy,Explanation,ViewFilter,ForestLayout}.scala and the browser sources
// (ForestApp/M4JobsPanel/M4Selection/M4Controls/M2Stream.scala). Findings
// named in the header of each corrected phase (F1..F9).
// Owned file. Contract + evidence matrix: e2e/m4-guarded.md.
// STATIC-ONLY authoring: NOT executed in the writing slot (no node --check, no
// imports, no build/sbt/test/check script); the first live run belongs to the
// coordinator's authorized build/e2e slot.
//
// The `guarded` case: a REAL Playwright functional case against the OPTIMIZED
// app bundle served by the real Scala server with BOTH M4 synthetic switches
// enabled (DF_M4_MANAGE=synthetic, DF_M4_EXPLAIN=synthetic — dispatcher relay;
// see e2e/m4-guarded.md §relay). It COMPLEMENTS the frozen inventories:
// claim-lifetime owns the claim/reclaim lifecycle, access owns origin/spoof/
// reader basics, plant owns creation, legacy owns parity/filters — this case
// owns the M4 guarded surface: non-owner/spoof/foreign-workspace management
// refusal, observer-credential WS rejection, QUEUED authorization recheck
// (honest deterministic sync: SQL queued-job fixture + app stop + real grant
// loss + restart => Cancelled, zero dispatch), dispatched in-flight release
// rejection + explicit owner lifetime across the restart, real guarded multi
// Archive/Delete through the mounted UI (ordered per-target statuses, stale
// change-back via explicit re-review, idempotent replay, no cross-owner
// cascade), applied hide/history-deny/owner-revision preservation, tombstone
// terminality under replay, My-claims self-only + archived release via the
// REAL button, synthetic on-demand explanation (request-only, bounded report,
// wrong-user denial), disabled capabilities hidden/refused (grant-level +
// config-level negative control via the documented relay), and the live Read
// revocation purge of a populated peer tab (cards/counts/history/badges/GL/
// receipts + direct raw read/write denial, zero leak).
//
// Safety envelope (coordinator directive):
//   - server.origin is validated to be EXACTLY the run-owned
//     http://127.0.0.1:<ephemeral port> origin; anything else refuses to run;
//   - redirects are never followed (postIngest: redirect "manual"); no
//     endpoint is ever read from the environment;
//   - producerToken is ephemeral synthetic and flows ONLY through postIngest
//     headers (never argv, files, reports or recorded details);
//   - PgHarness: READ-ONLY verification plus SCOPED SYNTHETIC DML on the
//     disposable fixture only — two manage_jobs fixture rows (queued +
//     dispatched, test-owned), their terminal cleanup, the ana Manage-grant
//     revoke/restore pair and the ben full-grant revoke (all synthetic actors,
//     run-owned lifecycle DB; see e2e/m4-guarded.md §dml);
//   - every wait is deadline-bounded over OBSERVABLE state (SQL predicates,
//     DOM rows/attributes, GL hit metadata, HTTP statuses) — no sleeps, no
//     time-only positives; a condition that never converges records FAILED
//     (fail-closed, every evidence id always executed);
//   - NO body retention: the page capture records per received frame only
//     {type, fixture-hit boolean} and sent m4.* TYPE TAGS (never bodies);
//   - synthetic fixtures only; no real data, state, logs, env files, keys or
//     credentials; no external service is contacted.
import { makeContext, loginCookie, waitUntil, TARGET } from "./browser.mjs";
import {
  openM2App, domRowIds, clickRowById, connectRawM2, watchWindowRaw,
  readHistoryRaw, waitSql, wheelZoomOut, wheelPan, settleCamera,
} from "./m2.mjs";
import { RawWsClient, frameHello, frameCommand, frameClaim, frameRelease } from "./wsclient.mjs";
import { postIngest } from "./ingest.mjs";

export const FOREST = "main";
export const T0 = 1700000000; // fixed synthetic epoch seconds (stable fixtures)
const INGEST_MOUNT = "/dark-forest/ingest"; // mounted endpoint (assignment directive)

// The exact evidence-id inventory for the `guarded` case (integration list for
// e2e/coverage.json + the dispatcher; kept in EXECUTION order). Every id is
// recorded by a LITERAL Recorder.record call in this module (e2e/run
// attestation convention).
export const M4_GUARDED_EVIDENCE_IDS = Object.freeze([
  "guarded-fixture-baseline",
  "guarded-nonowner-manage-denied",
  "guarded-spoofed-actor-refused",
  "guarded-foreign-workspace-denied",
  "guarded-observer-ws-credential-rejected",
  "guarded-queued-recheck-cancelled",
  "guarded-inflight-dispatched-blocked",
  "guarded-ui-multi-archive",
  "guarded-applied-hide-preserve-owner",
  "guarded-stale-changeback-explicit",
  "guarded-delete-tombstone-terminal",
  "guarded-idempotent-replay",
  "guarded-no-cross-owner-cascade",
  "guarded-my-claims-owner-only",
  "guarded-archived-release-button",
  "guarded-explain-on-demand",
  "guarded-explain-wrong-user-denied",
  "guarded-capabilities-hidden-denied",
  "guarded-config-disabled-refusals",
  "guarded-read-revocation-purge",
]);

// ---------------------------------------------------------------------------
// Synthetic fixture constants (deterministic; canonical lowercase UUIDs).
// Node ids follow the frozen producer shapes (canvas:<uuid> roots, session:
// children). Event ids carry the `grd-` prefix and must NEVER appear in any
// wire frame, DOM text or history data (raw-producer-id non-disclosure).
// ---------------------------------------------------------------------------
const U_ARCH1 = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d";
const U_ARCH2 = "b2c3d4e5-f6a7-4b8c-9d0e-1f2a3b4c5d6e";
const U_HOLD = "c3d4e5f6-a7b8-4c9d-0e1f-2a3b4c5d6e7f";
const U_DELETE = "d4e5f6a7-b8c9-4d0e-1f2a-3b4c5d6e7f8a";
const U_STALE = "e5f6a7b8-c9d0-4e1f-2a3b-4c5d6e7f8a9b";
const U_FAILR = "f6a7b8c9-d0e1-4f2a-3b4c-5d6e7f8a9b0c";
const U_SIB = "a7b8c9d0-e1f2-4a3b-4c5d-6e7f8a9b0c1d";

// F3: the DOM band list keys rows by the NODE id ([data-m2-id]); the seeded
// conv-oak-target conversation is carried by the root node n-oak-a. UI row
// interactions must use the node id; conversation-level SQL/claims keep the
// conversation id.
const TARGET_NODE = "n-oak-a"; // the root row carrying conversation conv-oak-target

const ROOT_ARCH1 = `canvas:${U_ARCH1}`;   // ana-owned archive target A (UI batch)
const ROOT_ARCH2 = `canvas:${U_ARCH2}`;   // ana-owned archive target B (UI batch)
const ROOT_HOLD = `canvas:${U_HOLD}`;     // ana-owned: queued + in-flight fixture target
const ROOT_DELETE = `canvas:${U_DELETE}`; // ana-owned delete target (tombstone + replay)
const ROOT_STALE = `canvas:${U_STALE}`;   // ana-owned stale/change-back target
const ROOT_FAIL = `canvas:${U_FAILR}`;    // explanation root (failed outcome child)
const ROOT_SIB = `canvas:${U_SIB}`;       // BEN-owned sibling (cascade + peer claims)

const SESSION_ARCH1_CHILD = "session:synthetic-guard-arch1child"; // under ARCH1
const SESSION_DIAG = "session:synthetic-guard-diag";             // under ROOT_FAIL
const CONV_MAPLE = "conv-maple-1"; // seeded maple conversation (unauthorized for ana/ben)

const GUARD_LEAK_MARKER = "SYNTHETIC-GUARD-LEAK-3f8a"; // must NEVER reach wire/DOM
const GUARD_DIG = "e".repeat(64);

const ORIGIN_RE = /^http:\/\/127\.0\.0\.1:(\d+)$/;
const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;
const EVENT_ID_RE = /^grd-[a-z0-9\-]{1,64}$/;

/** Validate the run-owned origin: EXACTLY http://127.0.0.1:<ephemeral port>. */
function validatedRunOrigin(server) {
  const origin = server?.origin;
  if (typeof origin !== "string") {
    throw new Error("guarded: server.origin unavailable (server not started?) — refusing to run");
  }
  const m = ORIGIN_RE.exec(origin);
  if (!m) {
    throw new Error(`guarded: server.origin ${JSON.stringify(origin)} is not the run-owned ` +
      "http://127.0.0.1:<ephemeral port> origin — refusing (no env endpoints, no foreign hosts)");
  }
  const port = Number(m[1]);
  if (!(port >= 1024 && port <= 65535)) {
    throw new Error(`guarded: port ${port} is not an ephemeral run-owned port — refusing`);
  }
  if (typeof server.port === "number" && server.port !== port) {
    throw new Error(`guarded: server.port (${server.port}) disagrees with server.origin port (${port})`);
  }
  return origin;
}

function safeId(value) {
  if (!SAFE_ID_RE.test(value)) {
    throw new Error(`guarded: refusing to interpolate unsafe id: ${String(value).slice(0, 60)}`);
  }
  return value;
}

/** Bounded wait that never throws (fail-closed recording at the call site). */
async function boundedWait(fn, description, { timeoutMs = 15000, pollMs = 150 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (err) {
    return { ok: false, error: String(err?.message ?? err).slice(0, 200) };
  }
}

// F3: the progressive band list mounts ONLY the viewport-visible slice
// (ForestLayout.visibleRange; ~5-11 DOM rows at the fixed 1280x900 viewport —
// the fixture roots occupy indices ~0-8, the seeded TARGET row n-oak-a sits
// near index ~11). Waiting for a row to appear WITHOUT moving the camera is a
// hang, and filtering is NOT a substitute (a filtered-empty window would make
// a purge assertion vacuous). Reveal is therefore a bounded camera action over
// OBSERVABLE state: wait mounted -> one zoom-out step (scale ~0.37 mounts
// ~20+ rows, content-clamped at the top) -> bounded pan-down fallback.
async function revealMountedRows(page, ids, description, { timeoutMs = 15000 } = {}) {
  const allMounted = async () => {
    const have = new Set(await domRowIds(page));
    return ids.every((id) => have.has(id)) ? ids : false;
  };
  let res = await boundedWait(allMounted, `${description}: rows already mounted`, { timeoutMs: 4000 });
  if (!res.ok) {
    await wheelZoomOut(page, 1);
    await settleCamera(page);
    res = await boundedWait(allMounted, `${description}: rows mounted after one zoom-out step`,
      { timeoutMs: 6000 });
  }
  for (let i = 0; i < 6 && !res.ok; i += 1) {
    await wheelPan(page, 320);
    await settleCamera(page);
    res = await boundedWait(allMounted, `${description}: rows mounted after pan ${i + 1}`,
      { timeoutMs: 2000 });
  }
  return res;
}

async function pgCount(pg, query) { return pg.count(query); }

async function pgBool(pg, query) {
  const out = (await pg.sql(query)).trim();
  if (out !== "t" && out !== "f") {
    throw new Error(`guarded: pgBool expected t/f, got: ${out.slice(0, 80)}`);
  }
  return out === "t";
}

async function pgInt(pg, query) {
  const out = (await pg.sql(query)).trim();
  const n = Number(out);
  if (!Number.isFinite(n)) throw new Error(`guarded: pgInt expected a number, got: ${out.slice(0, 80)}`);
  return n;
}

async function forestsHead(pg) {
  return pgInt(pg, `SELECT head FROM forests WHERE forest_id = '${FOREST}'`);
}

// --- durable M4 state readers (safe predicates; numeric evidence only) -------
const managedStateOf = (pg, convId) => pg.sqlRow(
  `SELECT state FROM managed_state WHERE conversation_id = '${safeId(convId)}'`)
  .then((row) => (row ? row[0] : null));
const jobStateOf = (pg, commandId, convId) => pg.sqlRow(
  `SELECT state FROM manage_jobs WHERE forest_id = '${FOREST}' AND command_id = '${safeId(commandId)}'` +
  ` AND conversation_id = '${safeId(convId)}'`).then((row) => (row ? row[0] : null));
const conversationFacts = (pg, convId) => pg.sqlRow(
  `SELECT coalesce(owner_id, ''), claim_rev FROM conversations WHERE conversation_id = '${safeId(convId)}'`);

// ---------------------------------------------------------------------------
// Synthetic fixture builder (real producer path ONLY).
// ---------------------------------------------------------------------------
function ev(id, node, t, kind, data, extra = {}) {
  if (!EVENT_ID_RE.test(id)) throw new Error(`guarded: event id ${id} violates the grd- convention`);
  return { id, node, t, kind, data, ...extra };
}

function fixtureBatch() {
  return [
    ev("grd-a1-create", ROOT_ARCH1, T0 + 2000, "create",
      { conversation: U_ARCH1, workspace: "oak" }),
    ev("grd-a1-child", SESSION_ARCH1_CHILD, T0 + 2010, "create", { parent: ROOT_ARCH1 }),
    ev("grd-a2-create", ROOT_ARCH2, T0 + 2020, "create",
      { conversation: U_ARCH2, workspace: "oak" }),
    ev("grd-hold-create", ROOT_HOLD, T0 + 2030, "create",
      { conversation: U_HOLD, workspace: "oak" }),
    ev("grd-del-create", ROOT_DELETE, T0 + 2040, "create",
      { conversation: U_DELETE, workspace: "oak" }),
    ev("grd-stale-create", ROOT_STALE, T0 + 2050, "create",
      { conversation: U_STALE, workspace: "oak" }),
    ev("grd-sib-create", ROOT_SIB, T0 + 2060, "create",
      { conversation: U_SIB, workspace: "oak" }),
    // Explanation root + approved diagnostic child (tool error / failed outcome).
    ev("grd-f-create", ROOT_FAIL, T0 + 2070, "create",
      { conversation: U_FAILR, workspace: "oak" }),
    ev("grd-diag-create", SESSION_DIAG, T0 + 2080, "create", { parent: ROOT_FAIL }),
    // F1: the transcript object has an EXACT closed key set
    // {call_key, tool, input, output, findings, is_command} (ProducerJson
    // .transcriptOf requireExactKeys) — a missing `findings` key rejects the
    // WHOLE batch (400, atomic). findings: [] is the empty closed list.
    ev("grd-diag-toolerr", SESSION_DIAG, T0 + 2081, "tool error", { progress: 1 },
      { transcript: {
        call_key: GUARD_DIG, tool: "Bash", input: GUARD_LEAK_MARKER, output: GUARD_LEAK_MARKER,
        findings: [], is_command: true,
      } }),
    ev("grd-diag-failed", SESSION_DIAG, T0 + 2082, "outcome", { state: "failed" }),
    // F2: Validate.checkDiagnostic requires failure_reason == the code's EXACT
    // fixed text (core FailureCode). The old free-text reason rejected the
    // whole batch; `timeout` carries the ASCII text "The request timed out."
    ev("grd-diag-failure", SESSION_DIAG, T0 + 2083, "diagnostic",
      { failure_code: "timeout", failure_reason: "The request timed out.", outcome_id: GUARD_DIG }),
  ];
}

// ---------------------------------------------------------------------------
// Raw M4-prefixed protocol client (hello clientId `m2:m3:m4:` — the mounted
// browser uses the same prefix; wire/m4-contract.md §1). Mirrors m2.mjs
// connectRawM2's handshake discipline (continuous observer BEFORE hello) plus
// the ONE m4.capabilities wait.
// ---------------------------------------------------------------------------
let guardedRawSeq = 0;
export async function connectM4(server, actor) {
  const cookie = await loginCookie(server, actor);
  const client = await RawWsClient.connect({
    port: server.port,
    origin: server.origin,
    cookie: `${cookie.name}=${cookie.value}`,
  });
  guardedRawSeq += 1;
  const clientId = `m2:m3:m4:guarded-${actor}-${process.pid}-${guardedRawSeq}-${Date.now() % 100000}`;
  const setup = { welcome: null, supported: null, caps: null };
  const obs = client.observeFrames({
    predicate: (o) => {
      const t = String(o.type ?? "");
      return t === "welcome" || t === "m2.supported" || t === "m4.capabilities";
    },
    onFrame: (o) => {
      if (o.type === "welcome" && o.actor === actor && !setup.welcome) setup.welcome = o;
      else if (o.type === "m2.supported" && !setup.supported) setup.supported = o;
      else if (o.type === "m4.capabilities" && !setup.caps) setup.caps = o;
    },
    maxPending: 256,
  });
  client.sendText(frameHello(clientId));
  const deadline = Date.now() + 10000;
  while ((!setup.welcome || !setup.supported || !setup.caps) && Date.now() < deadline) {
    await new Promise((r) => setTimeout(r, 20));
    if (client.closed) break;
  }
  obs.stop();
  if (!setup.welcome) throw new Error("connectM4: welcome frame not received");
  if (!setup.supported) throw new Error("connectM4: m2.supported frame not received");
  if (!setup.caps) {
    throw new Error("connectM4: m4.capabilities never announced — the server was NOT " +
      "started with the M4 synthetic switches / m2:m3:m4: negotiation (relay gap)");
  }
  return { client, welcome: setup.welcome, supported: setup.supported, caps: setup.caps };
}

/** Wait for one m4.* frame matching pred (parsed), or null on bounded timeout. */
async function nextM4(client, pred, timeoutMs = 10000) {
  try {
    const text = await client.nextText(pred, timeoutMs);
    return JSON.parse(text);
  } catch {
    return null;
  }
}

const isM4Reply = (commandId) => (o) =>
  (o.type === "m4.manageResult" || o.type === "m4.explainResult" || o.type === "m4.claims"
    || o.type === "m4.refused") && o.commandId === commandId;

async function manageSubmit(client, commandId, action, targets) {
  client.sendText(JSON.stringify({
    v: 1, type: "m4.manage", commandId, action,
    targets: targets.map((t) => ({ conversationId: t.conversationId, observedRev: String(t.observedRev) })),
  }));
  return nextM4(client, isM4Reply(commandId), 10000);
}

async function myClaimsSubmit(client, commandIdCorrelation, limit = 50) {
  client.sendText(JSON.stringify({ v: 1, type: "m4.myClaims", limit, correlation: commandIdCorrelation }));
  return nextM4(client, (o) => o.type === "m4.claims" && o.correlation === commandIdCorrelation, 10000);
}

async function explainSubmit(client, commandId, conversationId, nodeId, eventSeq) {
  client.sendText(JSON.stringify({
    v: 1, type: "m4.explain", commandId, conversationId, nodeId, eventSeq: String(eventSeq),
  }));
  return nextM4(client, isM4Reply(commandId), 10000);
}

async function explainStatusSubmit(client, commandId) {
  client.sendText(JSON.stringify({ v: 1, type: "m4.explainStatus", commandId }));
  return nextM4(client, isM4Reply(commandId), 10000);
}

/** One M1 claim/release over a fresh raw session; returns the parsed frame. */
async function claimViaRaw(server, actor, conversationId, observedRev, commandId, release = false) {
  const { client } = await connectRawM2(server, actor);
  try {
    const intent = release ? frameRelease(conversationId, observedRev) : frameClaim(conversationId, observedRev);
    // frameCommand ALREADY returns a JSON string (wsclient.mjs) — sending
    // JSON.stringify of it would double-encode into a quoted JSON literal.
    client.sendText(frameCommand(commandId, null, intent));
    const text = await client.nextText((f) => f.type === "result" && f.commandId === commandId, 10000);
    return JSON.parse(text);
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
}

// ---------------------------------------------------------------------------
// Page-level capture (test-only init script; NO body retention): per received
// frame only {type, fixture-hit boolean}; sent m4.* frames contribute the TYPE
// TAG ONLY. Never records bodies, cookies, headers or secrets.
// ---------------------------------------------------------------------------
const CAPTURE_MARKERS = [
  `canvas:${U_ARCH1}`, `canvas:${U_ARCH2}`, `canvas:${U_HOLD}`, `canvas:${U_DELETE}`,
  `canvas:${U_STALE}`, `canvas:${U_FAILR}`, `canvas:${U_SIB}`,
  "session:synthetic-guard", GUARD_LEAK_MARKER, CONV_MAPLE, "grd-",
];
function guardedCaptureInitScript() {
  const markers = JSON.stringify(CAPTURE_MARKERS);
  return `
(function () {
  window.__dfGuardedWire = [];
  window.__dfGuardedSentM4 = [];
  const MARKERS = ${markers};
  const OrigWS = window.WebSocket;
  function WrappedWS(url, protocols) {
    const ws = protocols === undefined ? new OrigWS(url) : new OrigWS(url, protocols);
    ws.addEventListener("message", function (ev) {
      try {
        const text = String(ev.data ?? "");
        let type = "?";
        try { type = String(JSON.parse(text).type ?? "?"); } catch (e) { /* unparseable: type stays ? */ }
        const hit = MARKERS.some((m) => text.indexOf(m) >= 0);
        if (window.__dfGuardedWire.length < 800) window.__dfGuardedWire.push({ type: type, hit: hit });
      } catch (e) { /* capture must never break the app */ }
    });
    const origSend = ws.send.bind(ws);
    ws.send = function (data) {
      try {
        const text = String(data ?? "");
        // TYPE TAG ONLY (never the body): proves request-only explain traffic.
        // F12: robust type extraction — the legacy fixed-offset slice started
        // AT the key-closing quote, so end === start and NO tag was ever
        // recorded (the sent-axis proof could never observe a send).
        const m = /^\{"v":1,"type":"([^"]+)"/.exec(text);
        if (m && window.__dfGuardedSentM4.length < 200) {
          window.__dfGuardedSentM4.push(m[1]);
        }
      } catch (e) { /* capture must never break the app */ }
      return origSend(data);
    };
    return ws;
  }
  WrappedWS.prototype = OrigWS.prototype;
  window.WebSocket = WrappedWS;
})();
`;
}

// [M7-ACCEPT-INVESTIGATE-NOW] ALTERNATIVE REVOCATION PATH — extension of the
// capture init script for the SECOND real Ben page ONLY. Adds (a) tracking of
// this page's CURRENT real ws, (b) a once-only closure that closes ONLY that
// socket (the closure body never reads message data — no frames/secrets), and
// (c) post-close Welcome observation exposing COUNT + Read-absence BOOL ONLY
// (never frame values/ids/private material). Composed AFTER
// guardedCaptureInitScript() so the two WebSocket wrappers stack cleanly.
function guardedSecondPageCloseScript() {
  return `
(function () {
  const TrackedOrig = window.WebSocket; // the capture wrapper from script 1
  window.__dfPostClose = { closed: false, welcomes: 0, readAbsentAll: null };
  let currentWs = null; // CLOSURE-PRIVATE current socket (reconnect updates it)
  function TrackedWS(url, protocols) {
    const ws = protocols === undefined ? new TrackedOrig(url) : new TrackedOrig(url, protocols);
    currentWs = ws; // closure-private; NEVER a window global
    ws.addEventListener("message", function (ev) {
      try {
        if (window.__dfPostClose.closed !== true) return; // post-mark only
        const text = String(ev.data ?? "");
        let type = "?";
        let grants = null;
        try {
          const parsed = JSON.parse(text);
          type = String(parsed.type ?? "?");
          grants = Array.isArray(parsed.grants) ? parsed.grants : null;
        } catch (e) { return; } // unparseable: never counts, never claims absence
        if (type !== "welcome") return;
        window.__dfPostClose.welcomes += 1;
        if (grants !== null) {
          const absent = grants.indexOf("Read") < 0;
          window.__dfPostClose.readAbsentAll =
            window.__dfPostClose.readAbsentAll === null ? absent
              : (window.__dfPostClose.readAbsentAll && absent);
        }
      } catch (e) { /* tracking must never break the app */ }
    });
    return ws;
  }
  TrackedWS.prototype = TrackedOrig.prototype;
  window.WebSocket = TrackedWS;
  // Close ONLY this page's current real ws, EXACTLY ONCE. Requires
  // readyState OPEN; a close THROW PROPAGATES (evaluate rejects -> setup
  // fails closed). The post-close mark is set only AFTER close() succeeds
  // (no false post-mark welcome counting on a failed close). No message
  // data is read or exposed here.
  window.__dfCloseWsOnce = function () {
    if (window.__dfPostClose.closed === true) return false;
    const ws = currentWs;
    if (!ws || ws.readyState !== 1) return false; // require READYSTATE OPEN
    ws.close(); // throw propagates -> fail closed (mark NOT set)
    window.__dfPostClose.closed = true; // mark AFTER successful close
    return true;
  };
})();
`;
}

// [M7-LEGACY-PARALLEL-INVESTIGATION] SHARED structural control probes —
// page-context functions shared by BOTH real pages (peer tab + second page)
// and by the PRE / badgesGone-instant POST / late-recheck evaluations.
// SAFETY: expected owner/rev are compared IN-PAGE (passed as evaluate args);
// ONLY booleans/counts leave the page — no owner/ID/text/secret/frame/attr
// values are returned or recorded. Pure DOM reads of frozen selectors — no
// product hooks, no test-only product surface.
function probeControls(args) {
  const { nodeId, expectedOwner, expectedRev } = args ?? {};
  // Hidden when: self hidden/attr, computed display/visibility hidden, OR
  // ANY ancestor hidden/display:none/visibility:hidden (a display:none
  // parent hides M7 buttons too — never "merely zero-size").
  const hiddenDeep = (el) => {
    for (let n = el; n && n.nodeType === Node.ELEMENT_NODE; n = n.parentElement) {
      if (n.hidden || n.hasAttribute("hidden")) return true;
      const cs = getComputedStyle(n);
      if (cs.display === "none" || cs.visibility === "hidden") return true;
    }
    return false;
  };
  // Visible = deep-not-hidden AND computed display/visibility OK AND nonzero
  // rect.
  const vis = (el) => {
    if (hiddenDeep(el)) return false;
    const r = el.getBoundingClientRect();
    return r.width > 0 && r.height > 0;
  };
  const q = (s) => [...document.querySelectorAll(s)];
  const btn = (action) => {
    const els = q(`[data-action="${action}"]`);
    return {
      total: els.length,
      visible: els.filter(vis).length,
      enabled: els.filter((e) => !e.disabled).length,
      enabledVisible: els.filter((e) => vis(e) && !e.disabled).length,
      hiddenEnabled: els.filter((e) => hiddenDeep(e) && !e.disabled).length,
      // FROZEN triplet contract: absent OR every mounted button EXPLICITLY
      // hidden (hiddenDeep — zero-size alone is NOT hidden) AND disabled.
      // enabled-even-hidden FAILS.
      ok: els.length === 0 || els.every((e) => hiddenDeep(e) && e.disabled),
      allHiddenDisabled: els.length >= 1 && els.every((e) => hiddenDeep(e) && e.disabled),
    };
  };
  const claim = btn("claim");
  const release = btn("release");
  const refresh = btn("refresh-selection");
  // PRE facts (only when args supplied): EXACT matches compared IN-PAGE.
  const pre = args ? (() => {
    const row = document.querySelector(`[data-m2-id='${nodeId}']`);
    const revEl = row ? row.querySelector("[data-claim-rev]") : null;
    const ownerEl = row ? row.querySelector("[data-claim-owner]") : null;
    const ownerVal = ownerEl ? (ownerEl.getAttribute("data-claim-owner") ?? "").trim() : "";
    const readout = document.querySelector("[data-m7-claim-owner]");
    return {
      rowMounted: row !== null,
      selected: row !== null && row.getAttribute("data-selected") === "true",
      // row revAttr AND text BOTH equal expected (nonempty expected).
      revMatches: revEl !== null && expectedRev !== undefined && expectedRev !== ""
        && (revEl.getAttribute("data-claim-rev") ?? "").trim() === expectedRev
        && (revEl.textContent ?? "").trim() === expectedRev,
      ownerMatches: expectedOwner !== undefined && expectedOwner !== ""
        && ownerVal === expectedOwner,
      historyPopulated: document.querySelectorAll("[data-history-row]").length >= 1,
      // readout: VISIBLE, attr AND text BOTH exact nonempty matches.
      readoutExact: readout !== null && vis(readout)
        && expectedOwner !== undefined && expectedOwner !== ""
        && (readout.getAttribute("data-m7-claim-owner") ?? "").trim() === expectedOwner
        && (readout.textContent ?? "").trim() === expectedOwner,
      // good connection: connected + M2 active + phase live.
      connectedOk: (document.querySelector("[data-connection]")?.getAttribute("data-connection") ?? "?") === "connected"
        && (document.querySelector("[data-m2]")?.getAttribute("data-m2") ?? "") === "active"
        && (document.querySelector("[data-region='progressive']")?.getAttribute("data-phase") ?? "") === "live",
      refreshActionable: refresh.visible >= 1 && refresh.enabledVisible >= 1,
      claimHiddenDisabled: claim.allHiddenDisabled,
      releaseHiddenDisabled: release.allHiddenDisabled,
    };
  })() : null;
  // POST facts: zero-residual strict counts (enabled vs visible separate).
  // Warning identity: DIRECT text nodes + aria-label ONLY (permanent button
  // captions are NOT metadata) — checked EVEN when hidden via ancestor.
  const warns = q('[data-testid="hidden-selection"]');
  const warnVisible = warns.filter(vis).length;
  const warnStale = warns.filter((el) => {
    if (!hiddenDeep(el)) return false;
    const directText = [...el.childNodes].some(
      (n) => n.nodeType === Node.TEXT_NODE && (n.textContent ?? "").trim() !== "");
    return directText || (el.getAttribute("aria-label") ?? "").trim() !== "";
  }).length;
  const manageReviewEls = q('[data-action="manage-review-archive"], [data-action="manage-review-delete"]');
  return {
    pre: pre,
    post: {
      revTotal: q("[data-claim-rev]").length, // hidden-inclusive
      revVisible: q("[data-claim-rev]").filter(vis).length,
      ownerNonEmpty: q("[data-claim-owner]").filter(
        (e) => (e.getAttribute("data-claim-owner") ?? "").trim() !== "").length,
      // no owner attr OR visible/hidden stale owner text
      ownerTextStale: q("[data-claim-owner]").filter(
        (e) => /owned by/i.test(e.textContent ?? "")).length,
      m7ReadoutNonEmpty: q("[data-m7-claim-owner]").filter((e) =>
        (e.getAttribute("data-m7-claim-owner") ?? "").trim() !== ""
        || (e.textContent ?? "").trim() !== "").length,
      selected: q("[data-selected='true']").length,
      historyRows: q("[data-history-row]").length,
      hintVisible: q("[data-m7-refresh-hint]").filter(vis).length,
      warnVisible: warnVisible,
      warnStale: warnStale,
      m6Identity: q(".m6-identity").length, // pinned-bar identity, hidden-inclusive
      // pinned-history shell PERSISTS (empty shell OK): its text must be EMPTY
      historyIdentityNonEmpty: q("[data-m6-history-identity]").filter(
        (e) => (e.textContent ?? "").trim() !== "").length,
      claimBadge: q(".claim-badge").length, // no claim-badge nodes remain
      manageTargets: q(".m4-manage-target").length,
      claimRelease: q('[data-action="claim-release"]').length,
      manageConfirm: q(".m4-manage-confirm").length,
      manageNotes: q(".m4-manage-note").length, // no manage-note metadata
      jobTargets: q("[data-m4-job-target]").length,
      m4Claims: q("[data-m4-claim]").length,
      manageReview: manageReviewEls.length,
      // manage-review-archive/delete: disabled OR absent EVEN IF hidden
      manageReviewOk: manageReviewEls.every((e) => e.disabled),
      claim: claim,
      release: release,
      refresh: refresh,
      tripletOk: claim.ok && release.ok && refresh.ok,
    },
  };
}

// Node-side predicates (records consume booleans ONLY).
function probePreOk(p) {
  return p !== null && p !== undefined
    && p.rowMounted === true && p.selected === true
    && p.revMatches === true && p.ownerMatches === true
    && p.historyPopulated === true && p.readoutExact === true
    && p.connectedOk === true && p.refreshActionable === true
    && p.claimHiddenDisabled === true && p.releaseHiddenDisabled === true;
}

function probePostOk(p) {
  return p !== null && p !== undefined
    && p.revTotal === 0 && p.ownerNonEmpty === 0 && p.ownerTextStale === 0
    && p.m7ReadoutNonEmpty === 0 && p.selected === 0 && p.historyRows === 0
    && p.warnVisible === 0 && p.warnStale === 0 && p.hintVisible === 0
    && p.m6Identity === 0 && p.historyIdentityNonEmpty === 0
    && p.claimBadge === 0 && p.manageNotes === 0
    && p.manageTargets === 0 && p.claimRelease === 0 && p.manageConfirm === 0
    && p.jobTargets === 0 && p.m4Claims === 0
    && p.manageReviewOk === true
    && p.tripletOk === true;
}

// ---------------------------------------------------------------------------
// Phase 1: fixtures ONLY through the real producer path + real M1 claims +
// read-only SQL projection/ownership checks (head baseline).
// ---------------------------------------------------------------------------
async function phaseFixture({ server, pg, recorder, producerToken }) {
  const status = await postIngest(server, producerToken, fixtureBatch(), { path: INGEST_MOUNT });
  const posted = status === 204;
  // Real M1 claim path: ana owns the guarded targets (rev 0 -> 1) + TARGET (7 -> 8);
  // ben owns the sibling (0 -> 1). Every claim is an explicit command frame.
  const claims = [
    ["ana", TARGET, 7, "grd-claim-target"],
    ["ana", ROOT_ARCH1, 0, "grd-claim-a1"],
    ["ana", ROOT_ARCH2, 0, "grd-claim-a2"],
    ["ana", ROOT_HOLD, 0, "grd-claim-hold"],
    ["ana", ROOT_DELETE, 0, "grd-claim-del"],
    ["ana", ROOT_STALE, 0, "grd-claim-stale"],
    ["ben", ROOT_SIB, 0, "grd-claim-sib"],
  ];
  const outcomes = [];
  for (const [actor, conv, rev, cmd] of claims) {
    const frame = await claimViaRaw(server, actor, conv, rev, cmd);
    outcomes.push(frame?.outcome ?? "missing");
  }
  const claimed = outcomes.every((o) => o === "claimed");
  const targetRow = await conversationFacts(pg, TARGET);
  const holdRow = await conversationFacts(pg, ROOT_HOLD);
  const sibRow = await conversationFacts(pg, ROOT_SIB);
  const ownershipOk = claimed
    && targetRow !== null && targetRow[0] === "ana" && targetRow[1] === "8"
    && holdRow !== null && holdRow[0] === "ana" && holdRow[1] === "1"
    && sibRow !== null && sibRow[0] === "ben" && sibRow[1] === "1";
  const projected = await pgCount(pg,
    `SELECT count(*) FROM conversations WHERE forest_id = '${FOREST}' AND workspace_id = 'oak'`);
  const diagProjected = await pgBool(pg,
    `SELECT count(*) = 1 FROM node_flat WHERE forest_id = '${FOREST}' AND node_id = '${SESSION_DIAG}'`);
  const head = await forestsHead(pg);
  recorder.record("guarded-fixture-baseline",
    posted && ownershipOk && projected >= 7 && diagProjected,
    `fixture batch via ${INGEST_MOUNT} -> ${status} (204 enforced); real M1 claims ${claims.length} ` +
    `(${outcomes.join("/")}); TARGET=${targetRow?.[0]}@${targetRow?.[1]} (expected ana@8), ` +
    `HOLD=${holdRow?.[0]}@${holdRow?.[1]} (ana@1), SIB=${sibRow?.[0]}@${sibRow?.[1]} (ben@1); ` +
    `oak conversations=${projected}, diagnostic child projected=${diagProjected}; head=${head} (baseline)`);
  if (!posted || !ownershipOk) {
    throw new Error(`guarded: fixture/claim setup failed (${status}; outcomes=${outcomes.join("/")}) — ` +
      "fail closed, no weakening");
  }
  return { head };
}
// ---------------------------------------------------------------------------
// Phase 2: non-owner management of the owner's rev-8 target (ben -> ana's
// TARGET) + the populated PEER TAB for the final revocation phase.
// ---------------------------------------------------------------------------
async function phaseNonOwner({ server, pg, browser, contexts, recorder }) {
  const { client } = await connectM4(server, "ben");
  let reply;
  try {
    reply = await manageSubmit(client, "grd-nb-1", "archive",
      [{ conversationId: TARGET, observedRev: 8 }]);
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  const notOwner = reply?.type === "m4.manageResult" && reply.action === "archive"
    && Array.isArray(reply.results) && reply.results.length === 1
    && reply.results[0].outcome === "notOwner" && reply.results[0].revision === "8"
    && !JSON.stringify(reply).match(/owner_id|actor/i);
  const jobs = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND command_id = 'grd-nb-1'`);
  const state = await managedStateOf(pg, TARGET);
  const facts = await conversationFacts(pg, TARGET);
  const audit = await pgCount(pg,
    `SELECT count(*) FROM audit WHERE forest_id = '${FOREST}' AND command_id = 'grd-nb-1'` +
    ` AND outcome_kind = 'notOwner'`);
  const noMovement = jobs === 0 && state === null && facts[0] === "ana" && facts[1] === "8"
    && audit === 1;
  recorder.record("guarded-nonowner-manage-denied", notOwner && noMovement,
    `ben manages ana's TARGET@8 -> outcome=${reply?.results?.[0]?.outcome} (notOwner with the ` +
    `current revision '8', no owner identity in the reply)=${notOwner}; ` +
    `zero jobs=${jobs === 0}, no managed_state=${state === null}, TARGET untouched ` +
    `(${facts[0]}@${facts[1]}), exactly one notOwner audit=${audit === 1} — ` +
    `no job/effect/claim movement for a non-owner`);
  // Peer tab: ben's own populated page (kept open until phase 20).
  // F3: the TARGET row is the root NODE n-oak-a (data-m2-id); the conversation
  // id alone never keys a mounted row. Reveal is bounded over the DOM.
  const ctxBen = await makeContext(browser, server, "ben");
  contexts.push(ctxBen);
  const pageBen = await openM2App(ctxBen, server, { initScript: guardedCaptureInitScript() });
  const reveal = await revealMountedRows(pageBen, [TARGET_NODE], `ben's peer tab reveals ${TARGET_NODE}`);
  const rowsOk = reveal;
  if (rowsOk.ok === true) await clickRowById(pageBen, TARGET_NODE);
  const historyOk = rowsOk.ok === true
    ? await boundedWait(async () =>
        (await pageBen.locator("[data-history-row]").count()) >= 1,
        `ben's peer tab loaded the authorized history`, { timeoutMs: 15000 })
    : { ok: false, error: "row never mounted; history never loaded" };
  return { pageBen, peerOk: rowsOk.ok === true && historyOk.ok === true };
}

// ---------------------------------------------------------------------------
// Phase 3: spoofed actor key — strict codec refusal at the frame boundary
// (M4Codec closed key set: a client-supplied `actor` is a protocol violation,
// M1-style refuse badRequest + close; NEVER an actor switch).
// ---------------------------------------------------------------------------
async function phaseSpoofedActor({ server, pg, recorder }) {
  const cookie = await loginCookie(server, "ben");
  const client = await RawWsClient.connect({
    port: server.port, origin: server.origin, cookie: `${cookie.name}=${cookie.value}`,
  });
  let refuse = null;
  let closeInfo = null;
  try {
    client.observeFrames({ predicate: (o) => o.type === "refuse", onFrame: (o) => { refuse = o; } });
    client.sendText(frameHello(`m2:m3:m4:guarded-spoof-${process.pid}-${Date.now() % 100000}`));
    await new Promise((r) => setTimeout(r, 500)); // handshake settles
    // Spoofed frame: ben's session carries an injected `actor: "ana"` key.
    client.sendText(JSON.stringify({
      v: 1, type: "m4.manage", commandId: "grd-spoof-1", action: "archive",
      actor: "ana", targets: [{ conversationId: TARGET, observedRev: "8" }],
    }));
    const deadline = Date.now() + 8000;
    while (refuse === null && !client.closed && Date.now() < deadline) {
      await new Promise((r) => setTimeout(r, 50));
    }
    // F8: the server emits refuse and THEN closes; bound the close as its own
    // observable wait instead of racing the in-flight close frame.
    const closed = await boundedWait(async () => (client.closed ? true : false),
      "the spoofed-actor socket closes after the refusal", { timeoutMs: 5000 });
    closeInfo = closed.ok === true ? "closed" : null;
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  const refused = refuse !== null && String(refuse.reason ?? "") === "badRequest";
  const jobs = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND command_id = 'grd-spoof-1'`);
  const receipts = await pgCount(pg,
    `SELECT count(*) FROM manage_receipts WHERE forest_id = '${FOREST}' AND command_id = 'grd-spoof-1'`);
  const facts = await conversationFacts(pg, TARGET);
  recorder.record("guarded-spoofed-actor-refused",
    refused && closeInfo === "closed" && jobs === 0 && receipts === 0 && facts[0] === "ana" && facts[1] === "8",
    `injected 'actor' key on m4.manage -> refuse=${refuse ? JSON.stringify(refuse.reason) : "none"} ` +
    `close=${closeInfo}; zero manage_jobs=${jobs === 0}, zero manage_receipts=${receipts === 0}; ` +
    `TARGET untouched (${facts[0]}@${facts[1]}) — the frame boundary never trusts a client actor`);
}

// ---------------------------------------------------------------------------
// Phase 4: foreign workspace (maple) — per-target closed `unavailable`, no
// owner identity, zero jobs, zero durable effect.
// ---------------------------------------------------------------------------
async function phaseForeignWorkspace({ server, pg, recorder }) {
  const { client } = await connectM4(server, "ana");
  let reply;
  try {
    reply = await manageSubmit(client, "grd-fw-1", "archive",
      [{ conversationId: CONV_MAPLE, observedRev: 0 }]);
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  const denied = reply !== null && (
    // (a) a per-target manageResult closed refusal, OR (b) the M4Session
    // post-store per-target probe: when the target's workspace is NOT among
    // the actor's current authorized workspaces, the wire answer is the
    // CLOSED m4.refused{unavailable} (codec-enforced exactly commandId+code,
    // no other keys) instead of a manageResult — both are closed, no owner,
    // no job and no revision disclosure on either shape.
    (reply.type === "m4.manageResult" && reply.results?.length === 1
      && reply.results[0].outcome === "unavailable" && reply.results[0].revision === undefined
      && reply.results[0].jobState === undefined)
    || (reply.type === "m4.refused" && reply.code === "unavailable")
  );
  const noLeak = reply !== null && !/owner|actor|revision|workspace/i.test(JSON.stringify(reply));
  const jobs = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND conversation_id = '${CONV_MAPLE}'`);
  const mapleState = await managedStateOf(pg, CONV_MAPLE);
  recorder.record("guarded-foreign-workspace-denied",
    denied && noLeak && jobs === 0 && mapleState === null,
    `ana manages ${CONV_MAPLE} (unauthorized workspace) -> closed answer ` +
    `${reply?.type}${reply?.type === "m4.refused" ? `/${reply?.code}` : ` outcome=${reply?.results?.[0]?.outcome}`} ` +
    `(no revision/jobState on either closed shape); owner identity never disclosed=${noLeak}; ` +
    `zero jobs=${jobs === 0}, no managed_state=${mapleState === null}`);
}

// ---------------------------------------------------------------------------
// Phase 5: the REAL synthetic observer credential (DF_INGEST_TOKEN) is refused
// on the WebSocket (producer credentials stay separate — the WS authenticates
// the individual session cookie, never the bearer token), while the SAME token
// stays valid for POST /ingest (exact duplicate is inert 204).
// ---------------------------------------------------------------------------
async function phaseObserverWs({ server, pg, recorder, producerToken }) {
  let upgradeRefused = null;
  let refuseFrame = null;
  let closeInfo = null;
  try {
    const client = await RawWsClient.connect({
      port: server.port,
      origin: server.origin,
      extraHeaders: { Authorization: `Bearer ${producerToken}` }, // NO session cookie
    });
    try {
      const obs = client.observeFrames({
        predicate: (o) => o.type === "refuse", onFrame: (o) => { refuseFrame = o; },
      });
      client.sendText(frameHello(`m2:guarded-observer-${process.pid}`));
      const deadline = Date.now() + 8000;
      while (refuseFrame === null && !client.closed && Date.now() < deadline) {
        await new Promise((r) => setTimeout(r, 50));
      }
      obs.stop();
      closeInfo = client.closed ? "closed" : null;
    } finally {
      try { client.close(); } catch { /* already closed */ }
    }
  } catch (err) {
    upgradeRefused = err?.status ?? String(err?.error ?? err).slice(0, 80);
  }
  const wsRefused = refuseFrame !== null && String(refuseFrame.reason ?? "") === "unauthenticated"
    || (upgradeRefused !== null && Number(upgradeRefused) >= 400);
  // The SAME token stays a valid PRODUCER credential: an exact duplicate of an
  // existing fixture event is inert 204 (no state movement).
  const dupStatus = await postIngest(server, producerToken,
    [ev("grd-a2-create", ROOT_ARCH2, T0 + 2020, "create",
      { conversation: U_ARCH2, workspace: "oak" })],
    { path: INGEST_MOUNT });
  const facts = await conversationFacts(pg, ROOT_ARCH2);
  recorder.record("guarded-observer-ws-credential-rejected",
    wsRefused && dupStatus === 204 && facts[0] === "ana" && facts[1] === "1",
    `observer Bearer credential on the WS (no session cookie) -> ` +
    `${refuseFrame ? `refuse=${refuseFrame.reason}` : `http=${upgradeRefused}`} ` +
    `(producer credentials stay separate; never a session); the SAME token on ` +
    `/dark-forest/ingest still answers ${dupStatus} (exact duplicate inert); ` +
    `ARCH2 untouched (${facts[0]}@${facts[1]})`);
}

// ---------------------------------------------------------------------------
// Phase 6: QUEUED authorization recheck with HONEST deterministic sync —
// an explicit SQL queued-job fixture (waiting at submit is NOT queued: the
// fixture row IS the queued job), then: stop the app, lose the Manage grant
// for real, restart, and observe the worker's dequeue guard recheck CANCEL
// the job with ZERO dispatch and ZERO effect. The claim survives the restart
// (explicit owner lifetime). The grant is restored afterwards (fixture DML).
// ---------------------------------------------------------------------------
const DISABLED_RELAY_GAP =
  "guarded: config-disabled phase needs the server.mjs relay (e2e/m4-guarded.md §relay): " +
  "ServerProcess.restartWithExtraEnv(overlayOrNull) with overlay keys DF_M4_MANAGE/DF_M4_EXPLAIN " +
  "accepting \"\" (empty string) meaning REMOVE the key from the merged spawn env (the current " +
  "allowlist rejects empty values). The current server.mjs freezes #extraEnv at construction.";

async function phaseQueuedRecheck({ server, pg, recorder }) {
  const cmdQ = "grd-qf-1";
  const beforeFacts = await conversationFacts(pg, ROOT_HOLD);

  // HONEST deterministic sync (e2e/m4-guarded.md §sync): the app is STOPPED
  // FIRST, then the explicit queued-job SQL fixture is prepared — no worker
  // poll can race between the fixture insert and the revocation (a live take
  // would dispatch the job and destroy the queued scenario). "Waiting at
  // submit" is NOT queued: the fixture row IS the queued durable job (the
  // state a submitted-then-queued command leaves behind on stop/crash).
  await server.stop();
  await pg.sql(
    `INSERT INTO manage_jobs (forest_id, actor_id, command_id, conversation_id, action,` +
    ` observed_rev, state, attempt, queued_at) VALUES ` +
    `('${FOREST}', 'ana', '${cmdQ}', '${ROOT_HOLD}', 'archive', 1, 'queued', 0,` +
    ` EXTRACT(EPOCH FROM now())::bigint * 1000)`);
  const queuedFirst = await pgBool(pg,
    `SELECT state = 'queued' AND dispatched_at IS NULL FROM manage_jobs` +
    ` WHERE command_id = '${cmdQ}' AND conversation_id = '${ROOT_HOLD}'`);
  // Real revocation during the downtime: drop ana's Manage grant.
  await pg.sql(
    `DELETE FROM membership_grants WHERE forest_id = '${FOREST}' AND actor_id = 'ana'` +
    ` AND permission = 'Manage'`);
  await server.restart();

  // Bounded poll over OBSERVABLE durable state: the worker's takeManageWork
  // guard recheck must CANCEL the job (reason accessRevoked) with NO dispatch.
  // A bounded timeout records FAILED (never throws away the evidence id).
  let cancelled = null;
  try {
    cancelled = await waitSql(pg,
      `the queued job is cancelled without dispatch after the grant loss`,
      async () => {
        const row = await pg.sqlRow(
          `SELECT state, coalesce(reason, ''), dispatched_at IS NULL FROM manage_jobs` +
          ` WHERE command_id = '${cmdQ}'`);
        return row !== null && row[0] === "cancelled" && row[1] === "accessRevoked" && row[2] === "t"
          ? row : false;
      }, { timeoutMs: 30000, pollMs: 250 });
  } catch {
    cancelled = null;
  }
  const cancelledOk = Array.isArray(cancelled) && cancelled[0] === "cancelled"
    && cancelled[1] === "accessRevoked" && cancelled[2] === "t";

  // Zero effect + explicit owner lifetime across the restart.
  const state = await managedStateOf(pg, ROOT_HOLD);
  const afterFacts = await conversationFacts(pg, ROOT_HOLD);
  const audit = await pgCount(pg,
    `SELECT count(*) FROM audit WHERE forest_id = '${FOREST}' AND command_id = '${cmdQ}'` +
    ` AND outcome_kind = 'cancelled'`);
  // F9 (effect-count audit): the queued fixture was cancelled WITHOUT ever
  // reserving a receipt or a second job row — the (forest, actor, commandId)
  // key space stays clean and the cancellation is the ONLY durable effect.
  const fixtureReceipts = await pgCount(pg,
    `SELECT count(*) FROM manage_receipts WHERE forest_id = '${FOREST}' AND command_id = '${cmdQ}'`);
  const fixtureJobRows = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND command_id = '${cmdQ}'`);
  const dispatchedEffects = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}'` +
    ` AND dispatched_at IS NOT NULL AND command_id = '${cmdQ}'`);
  // Restore the grant (fixture DML) and verify the capability re-announces.
  await pg.sql(
    `INSERT INTO membership_grants (forest_id, actor_id, workspace_id, permission)` +
    ` VALUES ('${FOREST}', 'ana', 'oak', 'Manage')`);
  let capsGranted = false;
  {
    const { client, caps } = await connectM4(server, "ana");
    capsGranted = caps.manageEnabled === true && caps.manageGranted === true;
    try { client.close(); } catch { /* already closed */ }
  }
  const lifetimeOk = afterFacts !== null && afterFacts[0] === beforeFacts[0]
    && afterFacts[1] === beforeFacts[1] && afterFacts[0] === "ana" && afterFacts[1] === "1";
  recorder.record("guarded-queued-recheck-cancelled",
    queuedFirst && cancelledOk && state === null && lifetimeOk
    && audit === 1 && dispatchedEffects === 0 && capsGranted
    && fixtureReceipts === 0 && fixtureJobRows === 1,
    `app stop -> SQL queued-job fixture (${cmdQ}) prepared queued=${queuedFirst} (no take race) + ` +
    `real Manage-grant loss during downtime + restart -> job state=cancelled ` +
    `reason=accessRevoked=${cancelledOk}, ` +
    `dispatched_at IS NULL=${Array.isArray(cancelled) ? cancelled[2] === "t" : "n/a"}, ` +
    `zero dispatched effects=${dispatchedEffects === 0}; ` +
    `zero managed_state=${state === null}; the claim SURVIVED the restart (${afterFacts?.[0]}@${afterFacts?.[1]}, ` +
    `explicit owner lifetime); audit cancelled=${audit === 1}; ` +
    `effect-count audit: fixture receipts=${fixtureReceipts === 0} (no reservation), ` +
    `single terminal job row=${fixtureJobRows === 1}; grant restored -> caps manageGranted=true=${capsGranted}`);
}

// ---------------------------------------------------------------------------
// Phase 7: strict dispatched in-flight release rejection — a SQL-dispatched
// job fixture on HOLD makes the claim family answer Blocked for the owner's
// own Release (transfers block while dispatched work is unresolved; QUEUED
// work does NOT block — phase 6 proved the queued path separately). Cleanup
// returns the fixture row to a terminal state (scoped DML).
// ---------------------------------------------------------------------------
async function phaseInflightBlocked({ server, pg, recorder }) {
  const cmdI = "grd-if-1";
  // dispatched_at is set FAR IN THE FUTURE on purpose: the read-only
  // abandoned-recovery pass selects dispatched_at <= now - callTimeout, so the
  // fixture job stays UNRESOLVED for the whole bounded phase (transfer blocking
  // is what under test) instead of being lookup-settled by a recovery tick;
  // the cleanup below returns it to a terminal state.
  await pg.sql(
    `INSERT INTO manage_jobs (forest_id, actor_id, command_id, conversation_id, action,` +
    ` observed_rev, state, attempt, queued_at, dispatched_at) VALUES ` +
    `('${FOREST}', 'ana', '${cmdI}', '${ROOT_HOLD}', 'archive', 1, 'dispatched', 1,` +
    ` EXTRACT(EPOCH FROM now())::bigint * 1000 - 60000,` +
    ` EXTRACT(EPOCH FROM now())::bigint * 1000 + 3600000)`);
  const before = await conversationFacts(pg, ROOT_HOLD);
  const frame = await claimViaRaw(server, "ana", ROOT_HOLD, 1, "grd-if-release-1", true);
  const blocked = frame?.outcome === "blocked";
  const after = await conversationFacts(pg, ROOT_HOLD);
  const unchanged = before !== null && after !== null && before[0] === after[0]
    && before[1] === after[1] && after[0] === "ana" && after[1] === "1";
  // Cleanup: terminal state for the fixture row only (scoped DML).
  await pg.sql(
    `UPDATE manage_jobs SET state = 'cancelled', reason = 'e2e-fixture-cleanup',` +
    ` settled_at = EXTRACT(EPOCH FROM now())::bigint * 1000` +
    ` WHERE forest_id = '${FOREST}' AND command_id = '${cmdI}'` +
    ` AND state IN ('dispatched', 'uncertain')`);
  const cleaned = await pgBool(pg,
    `SELECT state = 'cancelled' FROM manage_jobs WHERE command_id = '${cmdI}'`);
  recorder.record("guarded-inflight-dispatched-blocked",
    blocked && unchanged && cleaned,
    `dispatched-job fixture on HOLD: the owner's own Release at rev 1 answered ` +
    `outcome=${frame?.outcome} (Blocked — transfers block while dispatched work is ` +
    `unresolved); owner/rev unchanged (${after?.[0]}@${after?.[1]}); fixture cleaned=${cleaned}`);
}

// ---------------------------------------------------------------------------
// Phase 8: REAL guarded multi-archive through the mounted UI — pin two
// ana-owned top-level roots, explicit review (exact captured revisions),
// confirm ONE command; per-target ordered statuses queued -> applied with
// numeric SQL effect evidence.
// ---------------------------------------------------------------------------
async function phaseUiMultiArchive({ server, pg, browser, contexts, recorder }) {
  const ctxAna = await makeContext(browser, server, "ana");
  contexts.push(ctxAna);
  const pageAna = await openM2App(ctxAna, server, { initScript: guardedCaptureInitScript() });
  const rowsOk = await revealMountedRows(pageAna,
    [ROOT_ARCH1, ROOT_ARCH2], `ana's page renders the archive targets`);
  // Pins: primary first, then ctrl-click membership. (F3: both rows are
  // adjacent indices ~6-7; the reveal helper guarantees they are mounted.)
  if (rowsOk.ok === true) {
    await clickRowById(pageAna, ROOT_ARCH1);
    await pageAna.click(`[data-m2-id='${ROOT_ARCH2}']`, { modifiers: ["Control"] });
  }
  const pinsOk = await boundedWait(async () => {
    const sel = await pageAna.evaluate(() =>
      [...document.querySelectorAll("[data-m2-id][data-selected='true']")]
        .map((el) => el.getAttribute("data-m2-id")));
    return sel.length === 2 && sel.includes(ROOT_ARCH1) && sel.includes(ROOT_ARCH2) ? true : false;
  }, `two pinned roots (primary first)`, { timeoutMs: 10000 });
  // Explicit review: every target id + its EXACT displayed claim revision.
  const reviewVisible = await boundedWait(async () => {
    const el = await pageAna.$("[data-action='manage-review-archive']");
    if (!el) return false;
    // F3: the review button is DISABLED until the eligibility fold sees the
    // pinned depth-0 owned roots; wait for ENABLED before the explicit click
    // (a disabled click would only burn the Playwright actionability bound).
    return (await el.evaluate((b) => !b.disabled)) ? el : false;
  }, `the manage review control renders and enables (manageEnabled && manageGranted + eligible pins)`,
  { timeoutMs: 10000 });
  if (reviewVisible.ok === true) await pageAna.click("[data-action='manage-review-archive']");
  const reviewOk = await boundedWait(async () => {
    const targets = await pageAna.evaluate(() =>
      [...document.querySelectorAll("[data-region='m4-manage-review'] [data-manage-target]")]
        .map((el) => ({
          conv: el.getAttribute("data-conversation-id"),
          rev: el.getAttribute("data-observed-rev"),
        })));
    return targets.length === 2
      && targets.every((t) => [ROOT_ARCH1, ROOT_ARCH2].includes(t.conv) && t.rev === "1")
      ? targets : false;
  }, `the review list shows both targets with the exact captured revision '1'`, { timeoutMs: 10000 });
  // Confirm: ONE explicit command; job records render with per-target statuses.
  await pageAna.click("[data-action='manage-confirm']");
  const applied = await boundedWait(async () => {
    const states = await pageAna.evaluate(() =>
      [...document.querySelectorAll("[data-m4-job-target]")]
        .map((el) => el.getAttribute("data-job-state")));
    return states.length === 2 && states.every((s) => s === "applied") ? states : false;
  }, `both job targets reach jobState=applied (bounded poll, 2s driver cadence)`,
  { timeoutMs: 45000, pollMs: 500 });
  // Numeric durable evidence (the UI command id is app-generated; the durable
  // evidence is keyed by conversation).
  const appliedA1 = await boundedWait(async () =>
    (await pgCount(pg,
      `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}'`
      + ` AND conversation_id = '${ROOT_ARCH1}' AND state = 'applied'`)) === 1,
    `manage_jobs row for ARCH1 settles applied`, { timeoutMs: 20000, pollMs: 500 });
  const appliedA2 = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}'` +
    ` AND conversation_id = '${ROOT_ARCH2}' AND state = 'applied'`);
  const stateA1 = await managedStateOf(pg, ROOT_ARCH1);
  const stateA2 = await managedStateOf(pg, ROOT_ARCH2);
  const factsA1 = await conversationFacts(pg, ROOT_ARCH1);
  const audit = await pgCount(pg,
    `SELECT count(*) FROM audit WHERE forest_id = '${FOREST}' AND conversation_id = '${ROOT_ARCH1}'`);
  recorder.record("guarded-ui-multi-archive",
    rowsOk.ok === true && pinsOk.ok === true && reviewVisible.ok === true
    && reviewOk.ok === true && applied.ok === true && appliedA1.ok === true && appliedA2 === 1
    && stateA1 === "archived" && stateA2 === "archived" && factsA1[0] === "ana" && factsA1[1] === "1"
    && audit >= 2,
    `UI: 2 pins -> explicit review (exact rev '1' both) -> ONE confirm -> per-target ` +
    `jobState applied x2=${applied.ok === true}${applied.ok ? "" : ` (${applied.error})`}; ` +
    `manage_jobs applied x2=${appliedA1.ok === true}/${appliedA2 === 1}; ` +
    `managed_state archived x2=${stateA1 === "archived"}/${stateA2 === "archived"}; ` +
    `owner/rev preserved (${factsA1[0]}@${factsA1[1]}); audit rows=${audit} (>=2: queued+applied)`);
  return { pageAna };
}

// ---------------------------------------------------------------------------
// Phase 9: applied archive HIDES the live projection + denies history, and
// PRESERVES the owner revision (independent raw reads + the mounted DOM).
// ---------------------------------------------------------------------------
async function phaseAppliedHide({ server, pg, recorder, pageAna }) {
  const { client } = await connectRawM2(server, "ana");
  let windowRows = [];
  let historyRows = null;
  try {
    const read = await watchWindowRaw(client, { generation: "950" });
    windowRows = read.rows;
    const hist = await readHistoryRaw(client, { nodeId: ROOT_ARCH1, limit: 50 });
    historyRows = Array.isArray(hist.rows) ? hist.rows.length : -1;
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  const hiddenFromWindow = !windowRows.includes(ROOT_ARCH1) && !windowRows.includes(ROOT_ARCH2)
    && !windowRows.includes(SESSION_ARCH1_CHILD);
  const historyDenied = historyRows === 0;
  const facts = await conversationFacts(pg, ROOT_ARCH1);
  const domOk = await boundedWait(async () => {
    const ids = await domRowIds(pageAna);
    return !ids.includes(ROOT_ARCH1) && !ids.includes(ROOT_ARCH2) ? true : false;
  }, `the mounted window drops the archived roots`, { timeoutMs: 15000 });
  recorder.record("guarded-applied-hide-preserve-owner",
    hiddenFromWindow && historyDenied && domOk.ok === true && facts[0] === "ana" && facts[1] === "1",
    `archived ARCH1/ARCH2 hidden from the live projection (raw window rows=${windowRows.length}, ` +
    `DOM drops both=${domOk.ok === true}); history of ARCH1 denied (rows=${historyRows}); ` +
    `owner revision PRESERVED on the conversations row (${facts[0]}@${facts[1]})`);
}

// ---------------------------------------------------------------------------
// Phase 10: stale pin -> conflict with the FRESH revision; the change-back is
// an EXPLICIT new command with the fresh revision (never a silent retry).
// ---------------------------------------------------------------------------
async function phaseStaleChangeback({ server, pg, recorder }) {
  const { client } = await connectM4(server, "ana");
  let stale;
  let fixed;
  try {
    stale = await manageSubmit(client, "grd-stale-1", "archive",
      [{ conversationId: ROOT_STALE, observedRev: 0 }]);
    fixed = await manageSubmit(client, "grd-stale-2", "archive",
      [{ conversationId: ROOT_STALE, observedRev: 1 }]);
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  const conflict = stale?.type === "m4.manageResult" && stale.results?.[0]?.outcome === "conflict"
    && stale.results[0].revision === "1";
  const accepted = fixed?.type === "m4.manageResult" && fixed.results?.[0]?.outcome === "accepted"
    && fixed.results[0].revision === "1";
  // The corrected attempt applies through the worker (bounded durable wait).
  const applied = await boundedWait(async () =>
    (await jobStateOf(pg, "grd-stale-2", ROOT_STALE)) === "applied",
    `the corrected command's job settles applied`, { timeoutMs: 20000, pollMs: 500 });
  const state = await managedStateOf(pg, ROOT_STALE);
  const auditConflict = await pgCount(pg,
    `SELECT count(*) FROM audit WHERE forest_id = '${FOREST}' AND command_id = 'grd-stale-1'` +
    ` AND outcome_kind = 'conflict'`);
  recorder.record("guarded-stale-changeback-explicit",
    conflict && accepted && applied.ok === true && state === "archived" && auditConflict === 1,
    `stale pin rev '0' on a rev-1 target -> outcome=${stale?.results?.[0]?.outcome} ` +
    `carrying the FRESH revision '${stale?.results?.[0]?.revision}' (audited=${auditConflict === 1}); ` +
    `the change-back is a NEW explicit command (grd-stale-2, rev '1') -> ` +
    `outcome=${fixed?.results?.[0]?.outcome}, job applied=${applied.ok === true}, ` +
    `managed_state=${state}; no silent retry anywhere`);
}

// ---------------------------------------------------------------------------
// Phase 11+12: guarded delete -> terminal tombstone (owner/rev preserved) +
// IDEMPOTENT REPLAY of the exact same command (recorded outcomes replayed,
// zero new jobs, tombstone stays terminal).
// ---------------------------------------------------------------------------
async function phaseDeleteAndReplay({ server, pg, recorder }) {
  const cmdD = "grd-del-1";
  const { client } = await connectM4(server, "ana");
  let first;
  try {
    first = await manageSubmit(client, cmdD, "delete",
      [{ conversationId: ROOT_DELETE, observedRev: 1 }]);
  } finally {
    // The socket stays closed; the worker settles independently.
    try { client.close(); } catch { /* already closed */ }
  }
  const accepted = first?.type === "m4.manageResult" && first.results?.[0]?.outcome === "accepted"
    && first.results[0].revision === "1";
  const applied = await boundedWait(async () =>
    (await jobStateOf(pg, cmdD, ROOT_DELETE)) === "applied",
    `the delete job settles applied`, { timeoutMs: 20000, pollMs: 500 });
  const stateAfterApply = await managedStateOf(pg, ROOT_DELETE);
  const factsAfterApply = await conversationFacts(pg, ROOT_DELETE);
  // Idempotent replay: identical commandId + identical input. C3 (§2.4, the
  // M4-C3 applied-delete receipt exception): the replay RE-AUTHORISES each
  // target, and a HIDDEN row is re-disclosed ONLY via the SCOPED exceptions.
  // THIS replay matches exception (b) EXACTLY: requester ana holds current
  // Read+Manage, the receipt is the ORIGINAL accepted Delete at rev '1', a
  // terminal Applied job exists for the same command+target+revision, and the
  // trusted Deleted tombstone preserves the SAME owner revision (ana@1) — so
  // the UI learns its own applied delete: the original Accepted result WITH
  // the applied jobState ONLY. Nothing else is disclosed and nothing mutates.
  const { client: replayClient } = await connectM4(server, "ana");
  let replay;
  try {
    replay = await manageSubmit(replayClient, cmdD, "delete",
      [{ conversationId: ROOT_DELETE, observedRev: 1 }]);
  } finally {
    try { replayClient.close(); } catch { /* already closed */ }
  }
  const replayOk = replay?.type === "m4.manageResult" && replay.replayed === true
    && Array.isArray(replay.results) && replay.results.length === 1
    && replay.results[0].conversationId === ROOT_DELETE
    && replay.results[0].outcome === "accepted"
    && replay.results[0].revision === "1"
    && replay.results[0].jobState === "applied";
  const jobsAfter = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND command_id = '${cmdD}'`);
  const stateAfterReplay = await managedStateOf(pg, ROOT_DELETE);
  const factsAfterReplay = await conversationFacts(pg, ROOT_DELETE);
  // Terminality over the CLOSED vocabulary (F4): after the applied delete the
  // conversation row is hidden=TRUE and the tombstone is terminal. ManageDecision
  // answers the GENERIC hidden refusal (Unavailable — no lifecycle vocabulary,
  // no revision, no revival) for BOTH a fresh archive and a fresh delete: the
  // archive-before-delete Ineligible and delete-Noop branches sit BEHIND the
  // hidden gate and are unreachable for a hidden tombstone. What is proven is
  // the security property: closed refusal, zero jobs, zero new effects.
  const { client: freshClient } = await connectM4(server, "ana");
  let freshArchive;
  let freshDelete;
  try {
    freshArchive = await manageSubmit(freshClient, "grd-del-arch", "archive",
      [{ conversationId: ROOT_DELETE, observedRev: 1 }]);
    freshDelete = await manageSubmit(freshClient, "grd-del-again", "delete",
      [{ conversationId: ROOT_DELETE, observedRev: 1 }]);
  } finally {
    try { freshClient.close(); } catch { /* already closed */ }
  }
  const closedRefusal = (r) => r?.type === "m4.manageResult"
    && r.results?.[0]?.outcome === "unavailable"
    && r.results[0].revision === undefined && r.results[0].jobState === undefined;
  const archiveClosed = closedRefusal(freshArchive);
  const deleteClosed = closedRefusal(freshDelete);
  const freshJobs = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}'` +
    ` AND command_id IN ('grd-del-arch', 'grd-del-again')`);
  const terminal = stateAfterApply === "deleted" && stateAfterReplay === "deleted"
    && factsAfterApply[0] === "ana" && factsAfterApply[1] === "1"
    && factsAfterReplay[0] === factsAfterApply[0] && factsAfterReplay[1] === factsAfterApply[1];
  recorder.record("guarded-delete-tombstone-terminal",
    accepted && applied.ok === true && terminal && archiveClosed && deleteClosed && freshJobs === 0,
    `delete of ${ROOT_DELETE} at rev '1' -> accepted=${accepted}, job applied=${applied.ok === true}, ` +
    `managed_state=deleted (TERMINAL); the tombstone PRESERVES owner/rev ` +
    `(${factsAfterApply[0]}@${factsAfterApply[1]}); fresh archive -> ${freshArchive?.results?.[0]?.outcome} ` +
    `and fresh delete -> ${freshDelete?.results?.[0]?.outcome} (BOTH the closed generic ` +
    `unavailable — the hidden tombstone never reaches the lifecycle vocabulary, no revival, ` +
    `no revision/jobState disclosed, zero jobs queued=${freshJobs === 0})`);
  recorder.record("guarded-idempotent-replay",
    replayOk && jobsAfter === 1 && stateAfterReplay === "deleted",
    `identical resubmit of ${cmdD} (same input) -> replayed=${replay?.replayed}; ` +
    `the M4-C3 applied-delete receipt exception discloses ONLY the original ` +
    `accepted result (rev '1') WITH the applied jobState to the owner's current ` +
    `Read+Manage=${replayOk}; ` +
    `zero new job rows (total=${jobsAfter}, expected 1); ` +
    `state stays deleted=${stateAfterReplay === "deleted"} — replay never re-queues or revives`);
  return { factsAfterApply };
}

// ---------------------------------------------------------------------------
// Phase 13: NO cross-owner cascade — the delete/archive touched ONLY the
// intended targets; ben's sibling and ana's other claims are untouched.
// ---------------------------------------------------------------------------
async function phaseCrossOwnerCascade({ server, pg, recorder }) {
  const sib = await conversationFacts(pg, ROOT_SIB);
  const target = await conversationFacts(pg, TARGET);
  const sibJobs = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND conversation_id = '${ROOT_SIB}'`);
  const sibState = await managedStateOf(pg, ROOT_SIB);
  const targetJobs = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND conversation_id = '${TARGET}'`);
  const managedRows = await pg.sql(
    `SELECT conversation_id, state FROM managed_state WHERE forest_id = '${FOREST}' ORDER BY conversation_id`);
  const rows = managedRows ? managedRows.split("\n").filter((l) => l.length > 0) : [];
  const expected = [
    [ROOT_ARCH1, "archived"], [ROOT_ARCH2, "archived"], [ROOT_DELETE, "deleted"],
    [ROOT_STALE, "archived"],
  ].map(([c, s]) => `${c}|${s}`).sort();
  const managedExact = JSON.stringify(rows.slice().sort()) === JSON.stringify(expected);
  recorder.record("guarded-no-cross-owner-cascade",
    sib[0] === "ben" && sib[1] === "1" && sibJobs === 0 && sibState === null
    && target[0] === "ana" && target[1] === "8" && targetJobs === 0 && managedExact,
    `ben's sibling untouched (${sib[0]}@${sib[1]}, zero jobs=${sibJobs === 0}, no managed_state); ` +
    `ana's TARGET claim untouched (${target[0]}@${target[1]}, zero jobs=${targetJobs === 0}); ` +
    `managed_state rows EXACTLY the four intended targets=${managedExact} ` +
    `(archived x3 + deleted x1); no cascade reached another owner`);
}

// ---------------------------------------------------------------------------
// Phase 14: My-claims is SELF-ONLY and minimal — active + archived rows of
// the owner only; deleted tombstones are never disclosed; no owner key, no
// history; other actors never see the rows.
// ---------------------------------------------------------------------------
async function phaseMyClaims({ server, pg, recorder }) {
  const { client: anaClient } = await connectM4(server, "ana");
  let anaClaims;
  try { anaClaims = await myClaimsSubmit(anaClient, "g-ana-1"); }
  finally { try { anaClient.close(); } catch { /* already closed */ } }
  const rows = Array.isArray(anaClaims?.claims) ? anaClaims.claims : [];
  const byConv = new Map(rows.map((r) => [r.conversationId, r]));
  const expected = {
    [TARGET]: "active", [ROOT_HOLD]: "active",
    [ROOT_ARCH1]: "archived", [ROOT_ARCH2]: "archived", [ROOT_STALE]: "archived",
  };
  const exactSet = rows.length === Object.keys(expected).length
    && Object.entries(expected).every(([c, s]) =>
      byConv.get(c)?.state === s && typeof byConv.get(c)?.claimRev === "string");
  const noDeleted = !byConv.has(ROOT_DELETE);
  const minimal = rows.every((r) => r.owner === undefined && r.actor === undefined
    && Object.keys(r).sort().join(",") === "claimRev,conversationId,state,workspace");
  // Ben sees ONLY his own; rae (Read-only, no claims) sees NOTHING.
  const { client: benClient } = await connectM4(server, "ben");
  let benClaims;
  try { benClaims = await myClaimsSubmit(benClient, "g-ben-1"); }
  finally { try { benClient.close(); } catch { /* already closed */ } }
  const benRows = Array.isArray(benClaims?.claims) ? benClaims.claims : [];
  const benOnlyOwn = benRows.length === 1 && benRows[0].conversationId === ROOT_SIB
    && benRows[0].state === "active";
  const { client: raeClient } = await connectM4(server, "rae");
  let raeClaims;
  try { raeClaims = await myClaimsSubmit(raeClient, "g-rae-1"); }
  finally { try { raeClient.close(); } catch { /* already closed */ } }
  const raeEmpty = Array.isArray(raeClaims?.claims) && raeClaims.claims.length === 0;
  recorder.record("guarded-my-claims-owner-only",
    exactSet && noDeleted && minimal && benOnlyOwn && raeEmpty,
    `ana's page: ${rows.length} rows (expected 5: TARGET/HOLD active, ARCH1/ARCH2/STALE archived), ` +
    `exact self-only set=${exactSet}; deleted tombstone NOT disclosed=${noDeleted}; ` +
    `minimal row shape (no owner/actor, closed keys)=${minimal}; ` +
    `ben sees ONLY ${ROOT_SIB}=${benOnlyOwn}; rae (no claims) sees 0=${raeEmpty}`);
}

// ---------------------------------------------------------------------------
// Phase 15: archived-owner Release through the REAL button (the M1 claim
// path with the same receipt tracking): the archived row stays releasable
// WITHOUT exposing hidden history; the row leaves My-claims once released.
// ---------------------------------------------------------------------------
async function phaseArchivedRelease({ server, pg, recorder, pageAna }) {
  await pageAna.click("[data-action='my-claims']");
  const rowOk = await boundedWait(async () => {
    const row = await pageAna.$("[data-m4-claim][data-conversation-id='" + ROOT_ARCH1 + "']");
    if (!row) return false;
    return (await row.getAttribute("data-claim-state")) === "archived" ? row : false;
  }, `the archived ARCH1 row renders in My-claims (state=archived)`, { timeoutMs: 15000 });
  let released = false;
  if (rowOk.ok === true) {
    // ElementHandle has no .locator; the release button is clicked through a
    // page-scoped locator inside the archived row.
    await pageAna.locator(
      `[data-m4-claim][data-conversation-id='${ROOT_ARCH1}'] [data-action='claim-release']`,
    ).first().click();
    // Bounded durable wait: the explicit release settles (owner cleared, rev advances).
    released = await boundedWait(async () => {
      const facts = await conversationFacts(pg, ROOT_ARCH1);
      return facts !== null && facts[0] === "" && facts[1] === "2" ? true : false;
    }, `the archived release settles (owner NULL, claim_rev 1 -> 2)`,
    { timeoutMs: 20000, pollMs: 500 });
  }
  // The released row leaves the self-only page (re-load the first page).
  const gone = await boundedWait(async () => {
    await pageAna.click("[data-action='my-claims']").catch(() => {});
    const row = await pageAna.$("[data-m4-claim][data-conversation-id='" + ROOT_ARCH1 + "']");
    return row === null ? true : false;
  }, `the released row disappears from My-claims`, { timeoutMs: 15000 });
  recorder.record("guarded-archived-release-button",
    rowOk.ok === true && released.ok === true && gone.ok === true,
    `archived ARCH1 row visible owner-only in My-claims=${rowOk.ok === true}; ` +
    `REAL [data-action='claim-release'] button -> M1 release path settled ` +
    `(owner NULL, rev 2)=${released.ok === true}${released.ok ? "" : ` (${released.error})`}; ` +
    `row leaves the self-only page=${gone.ok === true}; hidden history stays hidden ` +
    `(the claim family owns all disclosure rules)`);
}

// ---------------------------------------------------------------------------
// Phase 16: synthetic on-demand explanation from the failure/tool row —
// REQUEST-ONLY (zero explanation_jobs before the explicit click, zero sent
// m4.explain tags), the REAL history-explain button drives it, the report is
// BOUNDED (piecewise + total) and scoped (evidence carries opaque seq only).
// ---------------------------------------------------------------------------
async function phaseExplainOnDemand({ server, pg, recorder, pageAna }) {
  const jobsBefore = await pgCount(pg,
    `SELECT count(*) FROM explanation_jobs WHERE forest_id = '${FOREST}'`);
  const sentBefore = await pageAna.evaluate(() =>
    (window.__dfGuardedSentM4 ?? []).filter((t) => t === "m4.explain").length);
  // F3 (navigation, NOT a purge-style emptiness proof): the SESSION_DIAG row
  // is a deep DFS row the initial band may never mount. The server-side
  // search haystack is the CLOSED public set {id, conversationId, workspaceId,
  // typeLabel, statusLabel} (core ViewFilter.haystack) — the needle
  // "synthetic-guard-diag" matches the row's OWN id, so the filtered
  // re-watch MOUNTS exactly that row (plus context ancestors) deterministically,
  // with no camera guesswork. The filter is cleared afterwards (the phase
  // asserts history/seam content, never filter-emptiness).
  await pageAna.fill("#run-search", "synthetic-guard-diag").catch(() => {});
  const diagReveal = await boundedWait(async () =>
    (await domRowIds(pageAna)).includes(SESSION_DIAG),
    `the filtered window mounts the diagnostic row`, { timeoutMs: 15000 });
  if (diagReveal.ok === true) await clickRowById(pageAna, SESSION_DIAG);
  const historyOk = await boundedWait(async () =>
    (await pageAna.locator("[data-history-row]").count()) >= 1,
    `the diagnostic row's history loads`, { timeoutMs: 15000 });
  // The seam: approved rows only (tool error / failed outcome) with an opaque
  // decimal eventSeq + the canonical conversation id.
  // F6: history pages are NEWEST-FIRST (source_time/seq DESC), so the FIRST
  // approved row is the failed-OUTCOME row (t+2082), not the tool error
  // (t+2081). The seam must be pinned to the TOOL ERROR row explicitly — the
  // SQL cross-check below reads that row's node_events.seq.
  const seam = await boundedWait(async () => {
    const btn = await pageAna.$("[data-history-row='tool error'] button.history-explain[data-action='explain']");
    if (!btn) return false;
    return {
      seq: await btn.getAttribute("data-event-seq"),
      conv: await btn.getAttribute("data-conversation-id"),
    };
  }, `the explain seam renders on the approved tool-error row`, { timeoutMs: 15000 });
  const seqRow = await pg.sqlRow(
    `SELECT seq FROM node_events WHERE node_id = '${SESSION_DIAG}' AND kind = 'tool error'` +
    ` ORDER BY seq LIMIT 1`);
  const seqMatches = seqRow !== null && seam.ok === true && String(seam.value.seq) === String(seqRow[0]);
  const convMatches = seam.ok === true && seam.value.conv === ROOT_FAIL;
  // Sanitized page-state diagnostics (fixture vocabulary only — counts and
  // kind labels; NO row bodies): they localize a seam failure without
  // weakening any assertion.
  const diagState = await pageAna.evaluate(() => {
    const rows = [...document.querySelectorAll("[data-history-row]")];
    const kinds = [...new Set(rows.map((r) => r.getAttribute("data-history-row")))]
      .filter((k) => typeof k === "string" && k.length <= 32).sort();
    return {
      historyRows: rows.length,
      kinds,
      toolErrRow: document.querySelector("[data-history-row='tool error']") !== null,
      explainButtons: document.querySelectorAll("button.history-explain").length,
    };
  });
  // The explicit click: ONE request, no automatic scheduling anywhere.
  if (seam.ok === true) {
    await pageAna.click("[data-history-row='tool error'] button.history-explain[data-action='explain']");
  }
  const ready = await boundedWait(async () => {
    const el = await pageAna.$("[data-region='explain'] [data-explain-report='summary']");
    if (!el) return false;
    const text = (await el.textContent())?.trim() ?? "";
    return text.length > 0 ? text.slice(0, 80) : false;
  }, `the explain section shows the bounded ready report`, { timeoutMs: 30000, pollMs: 500 });
  const sentAfter = await pageAna.evaluate(() =>
    (window.__dfGuardedSentM4 ?? []).filter((t) => t === "m4.explain").length);
  // Restore the unfiltered window for any later consumer of this page.
  await pageAna.fill("#run-search", "").catch(() => {});
  // Numeric durable evidence: one job, terminal ready, bounded report items.
  const jobRow = await pg.sqlRow(
    `SELECT state, attempt FROM explanation_jobs WHERE forest_id = '${FOREST}' AND actor_id = 'ana'` +
    ` ORDER BY created_at LIMIT 1`);
  const itemCounts = await pg.sql(
    `SELECT kind, count(*), coalesce(sum(length(text)), 0) FROM explanation_report_items` +
    ` WHERE forest_id = '${FOREST}' GROUP BY kind`);
  const items = itemCounts ? itemCounts.split("\n").filter((l) => l.length > 0)
    .map((l) => l.split("|")) : [];
  const summaryCount = Number(items.find((r) => r[0] === "summary")?.[1] ?? -1);
  const warningCount = Number(items.find((r) => r[0] === "warning")?.[1] ?? 0);
  const evidenceCount = Number(items.find((r) => r[0] === "evidence")?.[1] ?? 0);
  const totalChars = items.reduce((acc, r) => acc + Number(r[2] ?? 0), 0);
  const boundedReport = jobRow !== null && jobRow[0] === "ready"
    && summaryCount === 1 && warningCount <= 256 && evidenceCount <= 64 && totalChars <= 65536;
  const requestOnly = jobsBefore === 0 && sentBefore === 0 && sentAfter >= 1;
  recorder.record("guarded-explain-on-demand",
    historyOk.ok === true && seqMatches && convMatches && ready.ok === true && boundedReport
    && requestOnly,
    `request-only: explanation_jobs before the click=${jobsBefore} (expected 0 — nothing ever ` +
    `schedules or auto-retries), sent explain tags before=${sentBefore}/after=${sentAfter}; ` +
    `diagReveal=${diagReveal.ok === true}, history rows=${diagState.historyRows} ` +
    `kinds=[${diagState.kinds.join(",")}] toolErrRow=${diagState.toolErrRow} ` +
    `explainButtons=${diagState.explainButtons}; ` +
    `seam on the approved row with the SQL node_events.seq='${seam.value?.seq}'=${seqMatches}, ` +
    `conversation=${ROOT_FAIL}=${convMatches}; report ready=${ready.ok === true}; ` +
    `bounded items: summary=${summaryCount}, warnings=${warningCount} (<=256), ` +
    `evidence=${evidenceCount} (<=64), total=${totalChars} chars (<=65536); ` +
    `job state=${jobRow?.[0]}, attempt=${jobRow?.[1]}`);
}

// ---------------------------------------------------------------------------
// Phase 17: wrong-user denial — another actor's explain command answers the
// GENERIC closed unavailable (carries NOTHING), and an unauthorized
// conversation refuses closed (no state, no report, no revision).
// ---------------------------------------------------------------------------
async function phaseExplainWrongUser({ server, pg, recorder }) {
  const anaJob = await pg.sqlRow(
    `SELECT command_id FROM explanation_jobs WHERE forest_id = '${FOREST}' AND actor_id = 'ana'` +
    ` ORDER BY created_at LIMIT 1`);
  const { client: benClient } = await connectM4(server, "ben");
  let foreign;
  try {
    foreign = anaJob !== null ? await explainStatusSubmit(benClient, anaJob[0]) : null;
  } finally {
    try { benClient.close(); } catch { /* already closed */ }
  }
  const foreignDenied = foreign !== null
    && ((foreign.type === "m4.explainResult" && foreign.outcome === "unavailable"
        && foreign.state === undefined && foreign.report === undefined && foreign.refusal === undefined)
      || (foreign.type === "m4.refused" && foreign.code === "unavailable"));
  const { client: anaClient } = await connectM4(server, "ana");
  let mapleRefusal;
  try {
    mapleRefusal = await explainSubmit(anaClient, "grd-expl-maple", CONV_MAPLE, "n-maple-1", 1);
  } finally {
    try { anaClient.close(); } catch { /* already closed */ }
  }
  const refusalClosed = mapleRefusal?.type === "m4.explainResult"
    && mapleRefusal.outcome === "refused"
    && ["unauthorized", "conversationUnavailable"].includes(mapleRefusal.refusal)
    && mapleRefusal.state === undefined && mapleRefusal.report === undefined;
  recorder.record("guarded-explain-wrong-user-denied",
    foreignDenied && refusalClosed,
    `ben looking up ana's explain command -> ` +
    `${foreign?.type}/${foreign?.outcome ?? foreign?.code} carrying NOTHING=${foreignDenied}; ` +
    `ana explaining the unauthorized maple conversation -> refusal=${mapleRefusal?.refusal} ` +
    `(closed: no state/report)=${refusalClosed}; no disclosure of another actor's job ever`);
}

// ---------------------------------------------------------------------------
// Phase 18: disabled capabilities are HIDDEN and REFUSED — rae (Read-only,
// no Manage) gets manageGranted=false: the manage sections never render, and
// a raw manage command answers the closed per-target vocabulary with zero
// jobs. (The config-switch level negative control is phase 19.)
// ---------------------------------------------------------------------------
async function phaseCapabilitiesHidden({ server, pg, browser, contexts, recorder }) {
  const { client, caps } = await connectM4(server, "rae");
  let reply;
  try {
    reply = await manageSubmit(client, "grd-rae-1", "archive",
      [{ conversationId: ROOT_ARCH1, observedRev: 1 }]);
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  const capsOk = caps.manageEnabled === true && caps.manageGranted === false
    && caps.explainEnabled === true;
  // rae holds NO Read+Manage workspace: the post-store per-target probe answers
  // the CLOSED m4.refused{unavailable} (never a manageResult) — either closed
  // shape is a valid no-disclosure answer (same discipline as phase 4).
  const perTargetDenied = reply !== null && (
    (reply.type === "m4.manageResult" && reply.results?.[0]?.outcome === "unavailable")
    || (reply.type === "m4.refused" && reply.code === "unavailable")
  );
  const jobs = await pgCount(pg,
    `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND command_id = 'grd-rae-1'`);
  const ctxRae = await makeContext(browser, server, "rae");
  contexts.push(ctxRae);
  const pageRae = await openM2App(ctxRae, server);
  const hidden = await boundedWait(async () => {
    // F10: the DOM checks run in the PAGE context — an ElementHandle has no
    // offsetParent/hasAttribute on the Node side; evaluate inside the page.
    return pageRae.evaluate(() => {
      const el = document.querySelector("[data-region='manage']");
      if (el === null) return true;
      return el.offsetParent === null || el.hasAttribute("hidden");
    });
  }, `rae's manage sections are HIDDEN (unconfigured grant, never a disabled placeholder)`,
  { timeoutMs: 15000 });
  const noReviewBtn = await pageRae.evaluate(() =>
    document.querySelector("[data-action='manage-review-archive']") === null);
  recorder.record("guarded-capabilities-hidden-denied",
    capsOk && perTargetDenied && jobs === 0 && hidden.ok === true && noReviewBtn,
    `rae caps: manageEnabled=${caps.manageEnabled}, manageGranted=${caps.manageGranted}, ` +
    `explainEnabled=${caps.explainEnabled} (the WIRE never grants; guards re-check per command); ` +
    `rae raw manage -> closed ${reply?.type}${reply?.type === "m4.refused" ? `/${reply?.code}` : ` outcome=${reply?.results?.[0]?.outcome}`}, zero jobs=${jobs === 0}; ` +
    `mounted UI: manage region hidden=${hidden.ok === true}, review control absent=${noReviewBtn}`);
}

// ---------------------------------------------------------------------------
// Phase 19: config-switch level negative control — restart with BOTH switches
// REMOVED (absent = disabled fail-closed): capabilities announce disabled,
// every manage/explain command answers the closed `disabled` code BEFORE any
// store call (no reservation, no receipt — the command key stays free), and
// the SAME commandId answers a FRESH result after the restore (not a replay).
// Requires the documented server.mjs relay (e2e/m4-guarded.md §relay); the
// phase FAILS CLOSED with the exact gap when the method is absent (never a
// skip, never a waiver) and CONTINUES so every other id still records.
// ---------------------------------------------------------------------------
async function phaseConfigDisabled({ server, pg, recorder }) {
  if (typeof server.restartWithExtraEnv !== "function") {
    recorder.record("guarded-config-disabled-refusals", false, DISABLED_RELAY_GAP);
    return;
  }
  let restarted = false;
  try {
    // "" = REMOVE the key from the merged spawn env (relay contract §relay).
    await server.restartWithExtraEnv({ DF_M4_MANAGE: "", DF_M4_EXPLAIN: "" });
    restarted = true;
    const { client, caps } = await connectM4(server, "ana");
    let manageReply;
    let explainReply;
    try {
      manageReply = await manageSubmit(client, "grd-dis-1", "archive",
        [{ conversationId: CONV_MAPLE, observedRev: 0 }]);
      explainReply = await explainSubmit(client, "grd-dis-2", CONV_MAPLE, "n-maple-1", 1);
    } finally {
      try { client.close(); } catch { /* already closed */ }
    }
    const capsDisabled = caps.manageEnabled === false && caps.explainEnabled === false;
    const manageRefused = manageReply?.type === "m4.refused" && manageReply.code === "disabled";
    const explainRefused = explainReply?.type === "m4.refused" && explainReply.code === "disabled";
    const receipts = await pgCount(pg,
      `SELECT count(*) FROM manage_receipts WHERE forest_id = '${FOREST}' AND command_id = 'grd-dis-1'`);
    const jobs = await pgCount(pg,
      `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND command_id = 'grd-dis-1'`);
    const explainJobs = await pgCount(pg,
      `SELECT count(*) FROM explanation_jobs WHERE forest_id = '${FOREST}' AND command_id = 'grd-dis-2'`);
    const refusals = await pgCount(pg,
      `SELECT count(*) FROM explanation_refusals WHERE forest_id = '${FOREST}' AND command_id = 'grd-dis-2'`);
    // Restore the base overlay on the SAME classes/port/DB.
    await server.restartWithExtraEnv(null);
    const { client: freshClient } = await connectM4(server, "ana");
    let fresh;
    try {
      fresh = await manageSubmit(freshClient, "grd-dis-1", "archive",
        [{ conversationId: CONV_MAPLE, observedRev: 0 }]);
    } finally {
      try { freshClient.close(); } catch { /* already closed */ }
    }
    // The command key stayed free: the identical resubmit is a FRESH closed
    // answer, never a replay of the disabled refusal. The target is foreign to
    // ana, so the fresh shape is the post-store closed refusal OR a fresh
    // manageResult — either proves the key was never reserved.
    const freshOk = fresh !== null && (
      (fresh.type === "m4.manageResult" && fresh.replayed === false)
      || (fresh.type === "m4.refused" && fresh.code === "unavailable")
    );
    const zeroReservation = receipts === 0 && jobs === 0 && explainJobs === 0 && refusals === 0;
    recorder.record("guarded-config-disabled-refusals",
      capsDisabled && manageRefused && explainRefused && zeroReservation && freshOk,
      `switches removed -> caps manageEnabled=${caps.manageEnabled}/explainEnabled=${caps.explainEnabled} ` +
      `(fail-closed); manage -> ${manageReply?.type}/${manageReply?.code}, ` +
      `explain -> ${explainReply?.type}/${explainReply?.code} (closed BEFORE any store call); ` +
      `zero reservations: receipts=${receipts}, jobs=${jobs}, explainJobs=${explainJobs}, ` +
      `refusals=${refusals}; after restore the SAME commandId answers replayed=${fresh?.replayed} ` +
      `(the command key stayed free — no reservation happened)`);
  } catch (err) {
    const detail = `config-disabled negative control failed: ${err?.constructor?.name ?? "Error"}: ` +
      `${String(err?.message ?? err).slice(0, 160)}; relay contract: e2e/m4-guarded.md §relay`;
    recorder.record("guarded-config-disabled-refusals", false, detail);
    if (restarted) {
      try { await server.restartWithExtraEnv(null); } catch { /* best effort */ }
    }
  }
}

// ---------------------------------------------------------------------------
// Phase 20: live Read revocation of the POPULATED peer tab — the scoped grant
// DELETE purges cards/counts/history/badges/GL and the receipt/status axes,
// denies direct raw reads AND writes with zero effects, and leaks nothing
// after the mark.
//
// F7 corrections (security-proof gaps in the M4-G1 draft):
//  - the purge trigger previously FILLED the search with a NON-MATCHING probe
//    string, so "rows empty" could pass VACUOUSLY through the client filter
//    instead of the revocation. The trigger is now a filter CLEAR (fill ""):
//    the debounced fresh-generation re-watch carries the EMPTY view, so the
//    only way rows can be empty is the server-side Read re-authorization;
//  - promptness is now MEASURED: the bounded purge wait is capped at 10 s and
//    the converged elapsed milliseconds are recorded (deadline-bounded over
//    observable state, never a sleep-only positive);
//  - the receipt/status axis may no longer pass on SILENCE over a live socket
//    (a manage command carries a commandId: a blocked socket answers the
//    closed m4.refused, a fresh socket the closed per-target vocabulary);
//    silence is only acceptable when the socket is provably closed;
//  - myClaims silence (no commandId exists for that frame type) counts only
//    over a LIVE socket — a dead socket proves nothing;
//  - direct raw READ is now denied explicitly (a fresh raw window read over
//    the revoked actor returns ZERO rows) alongside the raw write denial;
//  - zero effects is asserted over the durable facts (owner/rev of the
//    previously-visible conversations unchanged; no new jobs anywhere).
// ---------------------------------------------------------------------------
async function phaseReadRevocation({ server, pg, recorder, pageBen }) {
  // Zero-effect baseline over the conversations the peer tab had populated.
  const beforeTarget = await conversationFacts(pg, TARGET);
  const beforeHold = await conversationFacts(pg, ROOT_HOLD);
  const beforeJobs = await pgCount(pg, `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}'`);
  const wireMark = await pageBen.evaluate(() => (window.__dfGuardedWire ?? []).length);
  // [M7-LEGACY-PARALLEL-INVESTIGATION] PRE verification of the ORIGINAL peer
  // (selected by phaseNonOwner; survives the phase-19 server restart via ws
  // reconnect — client-side selection persists). Bounded OBSERVABLE settling
  // ONLY — NEVER re-select/click to mask a real failure. Expected row facts
  // come from the authorized synthetic SQL baseline (beforeTarget); the
  // comparison happens IN-PAGE (only booleans leave / are recorded).
  let preOriginal = null;
  const preOriginalWait = await boundedWait(async () => {
    preOriginal = (await pageBen.evaluate(probeControls, {
      nodeId: TARGET_NODE,
      expectedOwner: beforeTarget?.[0] ?? "?",
      expectedRev: beforeTarget?.[1] ?? "?",
    })).pre;
    return probePreOk(preOriginal);
  }, `original peer PRE: target row selected, row rev/owner match the `
    + `authorized SQL baseline, populated history, matching nonempty M7 `
    + `readout, actionable Refresh, hidden+disabled Claim/Release`,
  { timeoutMs: 5000, pollMs: 200 });
  // [M7-ACCEPT-INVESTIGATE-NOW] ALTERNATIVE REVOCATION PATH (ADDITIVE — the
  // original live-tab proof below stays byte-intact; SAME recorder id; NO new
  // id, NO sleeps, NO weakening). Mechanism under test: socket reconnect AFTER
  // grant DELETE -> fresh Welcome WITHOUT Read; suspicion: ForestApp's
  // unconditional m2Stream.reconnected retains model badges there. Setup:
  // SECOND real Ben page (same context allowed), genuine history/selection/
  // nonempty rev-marker preconditions (phaseNonOwner pattern), then its OWN
  // current ws closed EXACTLY ONCE just before the grant DELETE (the app
  // reconnects ~1s). Fail closed: any precondition miss -> phase diagnostic
  // + red record under the same id.
  const ctxBen2 = pageBen.context();
  const secondSetup = { ok: false, phase: "open", closedOnce: false,
    historyRows: -1, revMarkerNonEmpty: false, preOk: false };
  let pageBen2 = null;
  try {
    pageBen2 = await openM2App(ctxBen2, server,
      { initScript: guardedCaptureInitScript() + guardedSecondPageCloseScript() });
    secondSetup.phase = "reveal";
    const reveal2 = await revealMountedRows(pageBen2, [TARGET_NODE],
      `second page reveals ${TARGET_NODE} (pre-revocation)`, { timeoutMs: 15000 });
    if (reveal2.ok !== true) {
      secondSetup.phase = "reveal";
    } else {
      await clickRowById(pageBen2, TARGET_NODE);
      secondSetup.phase = "history";
      let histCount = -1; // GENUINE count (never a fabricated 1)
      const history2 = await boundedWait(async () => {
        histCount = await pageBen2.locator("[data-history-row]").count();
        return histCount >= 1;
      }, `second page loaded the authorized history`, { timeoutMs: 15000 });
      secondSetup.historyRows = histCount;
      if (history2.ok !== true) {
        secondSetup.phase = "history";
      } else {
        secondSetup.phase = "markers";
        // Genuine selection + NONEMPTY rev marker on TARGET (bool only — no
        // attribute/text values leave the page).
        const marker2 = await boundedWait(async () => pageBen2.evaluate((nodeId) => {
          const row = document.querySelector(`[data-m2-id='${nodeId}']`);
          const rev = row ? row.querySelector("[data-claim-rev]") : null;
          const revNonEmpty = rev !== null
            && ((rev.textContent ?? "").trim() !== ""
              || (rev.getAttribute("data-claim-rev") ?? "").trim() !== "");
          // EXACT row-scoped selection — never a global [data-selected]
          // shadow from another row.
          const selected = document.querySelector(
            `[data-m2-id='${nodeId}'][data-selected='true']`) !== null;
          return revNonEmpty && selected;
        }, TARGET_NODE),
        `second page shows genuine selection + nonempty TARGET rev marker`,
        { timeoutMs: 15000 });
        secondSetup.revMarkerNonEmpty = marker2.ok === true;
        if (marker2.ok !== true) {
          secondSetup.phase = "markers";
        } else {
          // [M7-LEGACY-PARALLEL-INVESTIGATION] PRE probe on the SECOND page —
          // BEFORE the socket close (same authorized SQL baseline; bounded
          // observable settling; NEVER re-select to mask a failure). No added
          // delay between close and DELETE.
          secondSetup.phase = "pre";
          let preSecond = null; // latest stored probe — individual checks
          const preSecondWait = await boundedWait(async () => {
            preSecond = (await pageBen2.evaluate(probeControls, {
              nodeId: TARGET_NODE,
              expectedOwner: beforeTarget?.[0] ?? "?",
              expectedRev: beforeTarget?.[1] ?? "?",
            })).pre;
            return probePreOk(preSecond);
          }, `second page PRE: control/fact preconditions before close`,
          { timeoutMs: 5000, pollMs: 200 });
          secondSetup.preOk = preSecondWait.ok === true;
          secondSetup.pre = preSecond;
          if (preSecondWait.ok !== true) {
            secondSetup.phase = "pre";
          } else {
            secondSetup.phase = "close";
            secondSetup.closedOnce = await pageBen2.evaluate(
              () => window.__dfCloseWsOnce() === true);
            if (secondSetup.closedOnce === true) {
              secondSetup.ok = true;
              secondSetup.phase = "armed";
            }
          }
        }
      }
    }
  } catch {
    // fail closed: keep the last phase diagnostic; ok stays false.
    // NO err.message in diagnostics (bounded safe counts only).
    secondSetup.exception = true;
  }
  // Scoped synthetic revocation: drop ben's grants (disposable fixture DB).
  const revokedAt = Date.now();
  // [M7-ACCEPT-INVESTIGATE-NOW] ALTERNATIVE PATH wait — created NOW (clock =
  // revokedAt: the SAME 10000ms deadline from revocation, NOT extended by
  // prior waits) and running CONCURRENTLY with the untouched original
  // immediate purge below. Awaited after the original sequence completes.
  let lastSecondState = null;
  let lastPostSecond = null; // second-path POST probe at convergence (evidence)
  let secondConvergedMs = -1; // elapsed (ms from revokedAt) AT convergence
  const secondPurgePromise = secondSetup.ok === true
    ? boundedWait(async () => {
        lastSecondState = await pageBen2.evaluate(() => {
          const nonEmptyText = (el) => (el?.textContent ?? "").trim() !== "";
          const revs = [...document.querySelectorAll("[data-claim-rev]")];
          const warns = [...document.querySelectorAll('[data-testid="hidden-selection"]')];
          const warnVisible = warns.filter((el) => {
            if (el.hasAttribute("hidden")) return false;
            const r = el.getBoundingClientRect();
            return r.width > 0 && r.height > 0;
          }).length;
          const warnStale = warns.filter((el) => {
            if (!el.hasAttribute("hidden")) return false;
            // DIRECT text nodes ONLY (Node.TEXT_NODE among childNodes with
            // nonempty trimmed text) plus aria-label as-is: el.textContent
            // would include the permanent button captions ("Reveal"/"Clear",
            // ForestApp 1166–1188), which are NOT metadata.
            const hasDirectText = [...el.childNodes].some(
              (n) => n.nodeType === Node.TEXT_NODE
                && (n.textContent ?? "").trim() !== "");
            return hasDirectText
              || (el.getAttribute("aria-label") ?? "").trim() !== "";
          }).length;
          return {
            closed: window.__dfPostClose?.closed === true,
            welcomes: window.__dfPostClose?.welcomes ?? 0,
            readAbsent: window.__dfPostClose?.readAbsentAll === true,
            live: (document.querySelector("[data-connection]")?.getAttribute("data-connection") ?? "?") === "connected",
            // EXACT supported gate (prevent premature success): M2 active
            // AND projection phase live.
            supported: (document.querySelector("[data-m2]")?.getAttribute("data-m2") ?? "") === "active"
              && (document.querySelector("[data-region='progressive']")?.getAttribute("data-phase") ?? "") === "live",
            rows: document.querySelectorAll("[data-m2-id]").length,
            // REAL GL hit JSON required — MISSING is a failure, never a
            // vacuous empty pass.
            hits: (() => {
              if (window.__dfHits == null) return -1;
              try {
                const h = JSON.parse(window.__dfHits);
                return Array.isArray(h) ? h.length : -1;
              } catch { return -1; }
            })(),
            revTotal: revs.length, // querySelectorAll INCLUDES hidden (never ignored)
            revVisible: revs.filter((el) => {
              const r = el.getBoundingClientRect();
              return r.width > 0 && r.height > 0 && !el.hidden;
            }).length,
            ownerNonEmpty: [...document.querySelectorAll("[data-claim-owner]")].filter(
              (el) => (el.getAttribute("data-claim-owner") ?? "").trim() !== "").length,
            selected: document.querySelectorAll("[data-selected='true']").length,
            m7ReadoutNonEmpty: [...document.querySelectorAll("[data-m7-claim-owner]")].filter(
              (el) => (el.getAttribute("data-m7-claim-owner") ?? "").trim() !== ""
                || nonEmptyText(el)).length,
            historyRows: document.querySelectorAll("[data-history-row]").length,
            // Hidden-selection container is ALWAYS mounted (a static hidden
            // empty control is NOT metadata): gate on VISIBLE warnings and
            // on STALE IDENTITY inside a hidden warning; report both.
            warningTotal: warns.length,
            warningVisible: warnVisible,
            warningStaleIdentity: warnStale,
          };
        });
        const st = lastSecondState;
        // [M7-LEGACY-PARALLEL-INVESTIGATION] strict control-level POST probe
        // on the SAME evaluation/deadline (unified probe, post subset):
        // triplet absent-or-hidden+disabled, no stale hint/identity/manage
        // residue. Captured for the compact AFTER-2nd evidence.
        const post = (await pageBen2.evaluate(probeControls, null)).post;
        lastPostSecond = post;
        const okCond = st.closed === true && st.welcomes >= 1 && st.readAbsent === true
          && st.live === true && st.supported === true
          && st.rows === 0 && st.hits === 0
          && st.revTotal === 0 && st.ownerNonEmpty === 0 && st.selected === 0
          && st.m7ReadoutNonEmpty === 0 && st.historyRows === 0
          && st.warningVisible === 0 && st.warningStaleIdentity === 0
          && probePostOk(post);
        if (okCond === true && secondConvergedMs < 0) {
          secondConvergedMs = Date.now() - revokedAt; // elapsed AT convergence
        }
        return okCond;
      }, `second page: reconnect-after-DELETE welcome without Read + fresh `
        + `authorized-empty surface + zero residual metadata`,
      { timeoutMs: 10000, pollMs: 200 })
    : Promise.resolve({ ok: false, error: `setup phase "${secondSetup.phase}" failed closed` });
  await pg.sql(
    `DELETE FROM membership_grants WHERE forest_id = '${FOREST}' AND actor_id = 'ben'`);
  // Prompt re-authorization trigger: CLEAR the search field so the debounced
  // fresh-generation re-watch re-reads the window with the EMPTY view (no
  // client filter). Emptiness of the result can then ONLY come from the
  // server-side Read re-authorization — never from a matching needle.
  // Bounded wake-up fill (never the 30s Playwright default); the poller
  // purge covers a miss.
  await pageBen.fill("#run-search", "", { timeout: 3000 })
    .catch(() => { /* the poller purge covers this */ });
  const purged = await boundedWait(async () => {
    const ids = await domRowIds(pageBen);
    return ids.length === 0 ? true : false;
  }, `every authorized row is purged after the Read loss (UNFILTERED re-watch)`,
  { timeoutMs: 10000, pollMs: 200 });
  const purgeElapsedMs = Date.now() - revokedAt;
  const hitsGone = await boundedWait(async () => {
    // FAIL CLOSED (like the second path): missing/null/malformed __dfHits
    // is a FAILURE, never a vacuous pass — require a PARSED [] on the
    // first peer.
    const hits = await pageBen.evaluate(() => window.__dfHits ?? null);
    if (hits === null) return false;
    let parsed;
    try { parsed = JSON.parse(hits); } catch { return false; }
    return Array.isArray(parsed) && parsed.length === 0;
  }, `the GL hit layer is purged (no drawn cards remain)`, { timeoutMs: 15000 });
  const historyGone = await boundedWait(async () =>
    (await pageBen.locator("[data-history-row]").count()) === 0,
    `the loaded history pane is purged`, { timeoutMs: 15000 });
  const badgesGone = await pageBen.evaluate(() =>
    document.querySelectorAll("[data-claim-rev]").length === 0);
  // [M7-LEGACY-PARALLEL-INVESTIGATION] LIVE one-shot POST probe at the SAME
  // badgesGone instant (no wait, no extended budget): strict control/marker
  // counts — enabled vs visible SEPARATE, hidden-inclusive. Triplet contract:
  // absent OR every mounted button individually hidden AND disabled
  // (enabled-even-hidden FAILS). Stale hint must not be visible; no stale
  // .m6-identity / manage / my-claims residue (static harmless disabled
  // shells only).
  const postOriginal = (await pageBen.evaluate(probeControls, null)).post;
  // [M7-COMPLETE-ACCEPTANCE-20261227] SUPPLEMENT — IMMEDIATE structural
  // snapshot of the remaining claim markers at the SAME badgesGone moment
  // (ONE-shot evaluate: never a wait, never ignores hidden elements —
  // visible and total are counted SEPARATELY; no blanket waiting). SAFETY:
  // tag + class vocabulary + closest parent class + COUNTS ONLY — no
  // element text, no attribute VALUES, no conversation ids, no actor
  // names, no credentials. Diagnostic only: the strict fail conditions
  // below are preserved EXACTLY (badgesGone stays the gate).
  const claimLeakSnapshot = await pageBen.evaluate(() => {
    const safeClasses = (el) => {
      const raw = el && typeof el.className === "string" ? el.className : "";
      return raw.trim().split(/\s+/)
        .filter((c) => /^[A-Za-z0-9_-]+$/.test(c)).slice(0, 6);
    };
    const isVisible = (el) => {
      if (el.hidden) return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    };
    const rev = [...document.querySelectorAll("[data-claim-rev]")];
    const bucket = (el) => {
      if (el.closest(".m4-claim")) return "m4-claim";
      if (el.closest("[data-m2-id]")) return "data-m2-id";
      if (el.closest("[data-node]")) return "data-node";
      return "other";
    };
    const revCounts = { m4Claim: 0, dataM2Id: 0, dataNode: 0, other: 0 };
    rev.forEach((el) => {
      const b = bucket(el);
      if (b === "m4-claim") revCounts.m4Claim += 1;
      else if (b === "data-m2-id") revCounts.dataM2Id += 1;
      else if (b === "data-node") revCounts.dataNode += 1;
      else revCounts.other += 1;
    });
    const revDetails = rev.slice(0, 8).map((el) => ({
      tag: el.tagName.toLowerCase(),
      classes: safeClasses(el),
      parentClass: safeClasses(el.parentElement)[0] ?? null,
      bucket: bucket(el),
    }));
    // Non-empty presence counts (COUNTS ONLY — never the values): legacy
    // owner attr (the frozen badge carries the name on the attribute; the
    // display text "— free" is not an owner leak), my-claims readout attr
    // OR text, rev attr value.
    const nonEmpty = (sel, useText) => {
      const els = [...document.querySelectorAll(sel)];
      // getAttribute takes the ATTRIBUTE name — derive it from the
      // selector by stripping the brackets (never pass the selector
      // itself: that would vacuously read null and MASK a leak).
      const attrName = sel.replace(/^\[|\]$/g, "");
      const hit = els.filter((el) => {
        const v = el.getAttribute(attrName);
        const attrHit = v !== null && v.trim() !== "";
        const textHit = useText && (el.textContent ?? "").trim() !== "";
        return attrHit || textHit;
      });
      return { total: hit.length, visible: hit.filter(isVisible).length };
    };
    const hiddenSel = [...document.querySelectorAll('[data-testid="hidden-selection"]')];
    return {
      revTotal: rev.length,
      revNonEmptyValue: rev
        .filter((el) => (el.getAttribute("data-claim-rev") ?? "").trim() !== "").length,
      revCounts,
      revDetails,
      ownerNonEmpty: nonEmpty("[data-claim-owner]", false),
      m7ReadoutNonEmpty: nonEmpty("[data-m7-claim-owner]", true),
      hiddenSelection: {
        total: hiddenSel.length, visible: hiddenSel.filter(isVisible).length,
      },
      dataSelectedTrue: document.querySelectorAll("[data-selected='true']").length,
      runInfo: document.querySelectorAll("[data-run-info]").length,
      historyRows: document.querySelectorAll("[data-history-row]").length,
    };
  });
  // [M7-ACCEPT-INVESTIGATE-NOW] the alternative-path wait ran CONCURRENTLY
  // with the original sequence above on the same revokedAt clock; collect it.
  const secondPurge = await secondPurgePromise;
  // Receipt/status axis over a FRESH revoked-actor socket.
  let statusReply = null;
  let silentClaims = false;
  let socketAlive = false;
  let socketAtCommand = false;
  let rawClaimOutcome = null;
  let rawFrames = [];
  let benClient = null;
  try {
    // F11: connectM4 returns the {client, welcome, supported, caps} WRAPPER —
    // the raw client MUST be destructured (the legacy assignment bound the
    // wrapper, so observeFrames/manageSubmit threw and every axis silently
    // degraded to null/false).
    const { client: benClientRaw } = await connectM4(server, "ben");
    benClient = benClientRaw;
    socketAlive = !benClient.closed;
    const obs = benClient.observeFrames({
      predicate: () => true,
      onFrame: (o, text) => {
        if (rawFrames.length < 200) {
          // The closed refusal ECHOES our own commandId by design — strip the
          // self-sent id before the producer-marker scan so the echo is never
          // mistaken for a raw-producer-id leak (every OTHER marker still
          // counts, including any other `grd-` producer id).
          const stripped = String(text).replaceAll("grd-nb-1", "");
          rawFrames.push({ type: String(o.type ?? "?"), hit: CAPTURE_MARKERS.some((m) => stripped.includes(m)) });
        }
      },
    });
    // F7 ORDER: myClaims FIRST — the manage command's post-store probe
    // termination (Manage-axis loss closes the connection, M3 R3 precedent)
    // would otherwise kill the socket before the myClaims silence could be
    // measured ON A LIVE SOCKET. m4.myClaims carries NO commandId: bounded
    // silence is the documented blocked-socket answer (server contract).
    const claimsReply = await myClaimsSubmit(benClient, "g-ben-revoked");
    silentClaims = claimsReply === null && !benClient.closed;
    // Socket state AT COMMAND TIME (the post-store termination may close it
    // right after the reply; the closed-answer proof must key on THIS state).
    socketAtCommand = !benClient.closed;
    statusReply = await manageSubmit(benClient, "grd-nb-1", "archive",
      [{ conversationId: TARGET, observedRev: 8 }]);
    obs.stop();
  } catch {
    // A scope-hook-terminated socket is itself an acceptable outcome: nothing
    // scoped was ever re-disclosed on it (statusReply stays null).
  } finally {
    try { benClient?.close(); } catch { /* already closed */ }
  }
  // F7 (strict): the manage command carries a commandId — a blocked socket
  // answers the closed m4.refused(unavailable); a fresh authorized socket
  // answers the closed per-target vocabulary. SILENCE over a live socket is
  // NOT an acceptable pass; it is only allowed when the socket was already
  // closed AT COMMAND TIME (the myClaims silence above already proved the
  // live-socket axis).
  const receiptDenied = socketAtCommand
    ? (statusReply !== null
      && ((statusReply.type === "m4.refused" && statusReply.code === "unavailable")
        || (statusReply.type === "m4.manageResult" && Array.isArray(statusReply.results)
          && statusReply.results.length > 0
          && statusReply.results.every((r) => r.outcome === "unavailable"
            && r.revision === undefined && r.jobState === undefined))))
    : statusReply === null;
  // Direct raw WRITE denial over a fresh M2 session (the revoked actor's own
  // login still authenticates; the claim family answers the closed vocabulary).
  {
    const { client } = await connectRawM2(server, "ben");
    try {
      const frame = await claimViaRawInline(client, TARGET, 8, "grd-ben-revoked-claim");
      rawClaimOutcome = frame?.outcome ?? null;
    } finally {
      try { client.close(); } catch { /* already closed */ }
    }
  }
  // F7: direct raw READ denial — the same fresh revoked session requests a
  // full window: the server-side eligibility filter (Read grant) yields ZERO
  // rows. A non-empty read would be a live scoped-frame leak on a new socket.
  let rawReadRows = -1;
  {
    const { client } = await connectRawM2(server, "ben");
    try {
      const read = await watchWindowRaw(client, { generation: "960" });
      rawReadRows = Array.isArray(read.rows) ? read.rows.length : -1;
    } catch {
      rawReadRows = -1; // a refused/failed read is recorded, never hidden
    } finally {
      try { client.close(); } catch { /* already closed */ }
    }
  }
  // [M7-LEGACY-PARALLEL-INVESTIGATION] AUTHORITATIVE LATE RECHECK — immediate
  // one-shot evaluates (NO wait, no extended budget): catch any repopulation
  // between the purge and the raw denials on BOTH pages. Fail closed.
  const lateOriginal = (await pageBen.evaluate(probeControls, null)).post;
  const lateOriginalOk = probePostOk(lateOriginal);
  let lateSecond = null;
  let lateSecondOk = false; // unarmed stays FALSE (never misleadingly true)
  if (secondSetup.ok === true) {
    lateSecond = (await pageBen2.evaluate(probeControls, null)).post;
    lateSecondOk = probePostOk(lateSecond);
  }
  // Zero durable effects of every denied operation above.
  const afterTarget = await conversationFacts(pg, TARGET);
  const afterHold = await conversationFacts(pg, ROOT_HOLD);
  const afterJobs = await pgCount(pg, `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}'`);
  const zeroEffects = afterTarget !== null && afterTarget[0] === beforeTarget?.[0]
    && afterTarget[1] === beforeTarget?.[1] && afterTarget[0] === "ana" && afterTarget[1] === "8"
    && afterHold !== null && afterHold[0] === beforeHold?.[0]
    && afterHold[1] === beforeHold?.[1] && afterHold[0] === "ana" && afterHold[1] === "1"
    && afterJobs === beforeJobs;
  // No leak after the mark: captured frames carry {type, hit} ONLY.
  const leakAfter = await pageBen.evaluate((mark) => {
    const wire = (window.__dfGuardedWire ?? []).slice(mark);
    return wire.every((f) => f.hit === false) ? wire.length : -1;
  }, wireMark);
  const rawLeak = rawFrames.every((f) => f.hit === false);
  // [M7-LEGACY-PARALLEL-INVESTIGATION] COUNT-ONLY live proof of a post-mark
  // m2.reset on the FIRST peer via the EXISTING type-only wire array (no new
  // body capture). The first peer never reconnects, so >=1 reset after the
  // in-session revocation distinguishes it from the second page's reconnect
  // path. wireMark + all frame checks preserved.
  const resetAfterMark = await pageBen.evaluate((mark) => {
    const wire = (window.__dfGuardedWire ?? []).slice(mark);
    return wire.filter((f) => f.type === "m2.reset").length;
  }, wireMark);
  // [M7-LEGACY-PARALLEL-INVESTIGATION] COMPACT record detail — a PASSING
  // probe targets <1800 chars (report.mjs sanitizes at 2000). Compact
  // labeled BEFORE/AFTER for BOTH pages; POST triplet counts (tot/vis/en)
  // from BOTH the original badgesGone instant AND the second path (within
  // the original deadline); late booleans (unarmed never says true); original
  // outcomes/timings. Rich diagnostics ONLY on failure.
  const yn = (b) => (b === true ? "y" : "n");
  const trip = (p) => (p == null ? "?"
    : [p.claim, p.release, p.refresh]
        .map((b) => `${b.total}/${b.visible}/${b.enabled}`).join(","));
  const preTxt = (p) => (p == null ? "?"
    : `sel${yn(p.selected)} rev${yn(p.revMatches)} own${yn(p.ownerMatches)}`
      + ` hist${yn(p.historyPopulated)} ro${yn(p.readoutExact)}`
      + ` conn${yn(p.connectedOk)} ref${yn(p.refreshActionable)}`
      + ` cl${yn(p.claimHiddenDisabled)} rel${yn(p.releaseHiddenDisabled)}`);
  // Compact per-page POST segment: badge-rev total, owner attr, stale owner
  // text, readout, selection, warning visible/stale, inspector/history,
  // manage metadata counts, tripletOk + manageReviewOk (COUNTS/BOOLEANS
  // ONLY — no secrets/attribute values).
  const postSeg = (label, p) => (p == null ? `${label} ?`
    : `${label} rev=${p.revTotal} ownA=${p.ownerNonEmpty}` +
      ` ownT=${p.ownerTextStale} ro=${p.m7ReadoutNonEmpty} sel=${p.selected}` +
      ` warn=${p.warnVisible}/${p.warnStale}` +
      ` insp=${p.m6Identity}/${p.historyIdentityNonEmpty} hist=${p.historyRows}` +
      ` mg=${p.manageTargets}/${p.claimRelease}/${p.manageConfirm}` +
      `/${p.manageNotes}/${p.jobTargets}/${p.m4Claims}` +
      ` tri=${yn(p.tripletOk)} mrY=${yn(p.manageReviewOk)}`);
  // (3) ONE positive full verdict — the actual recorder conjuncts incl. the
  // EXPLICIT deadline bounds (the clock starts BEFORE DELETE while the
  // boundedWaits start after SQL+fill) and the snapshot zero conditions.
  // Original IDs/checks preserved; no duplicated pass/fail expression.
  const ok = purged.ok === true && hitsGone.ok === true && historyGone.ok === true
    && badgesGone && receiptDenied && silentClaims
    && rawClaimOutcome === "unavailable" && rawReadRows === 0 && zeroEffects
    && leakAfter >= 0 && rawLeak
    && secondSetup.ok === true && secondPurge.ok === true
    && preOriginalWait.ok === true && secondSetup.preOk === true
    && probePostOk(postOriginal) === true
    && lateOriginalOk === true && lateSecondOk === true
    && resetAfterMark >= 1
    && purgeElapsedMs <= 10000
    && secondConvergedMs >= 0 && secondConvergedMs <= 10000
    && claimLeakSnapshot.revTotal === 0
    && claimLeakSnapshot.ownerNonEmpty.total === 0
    && claimLeakSnapshot.m7ReadoutNonEmpty.total === 0
    && claimLeakSnapshot.dataSelectedTrue === 0
    && claimLeakSnapshot.historyRows === 0;
  // Failure diagnostics ONLY (appended when !ok): phase + exception marker,
  // snapshot bucket counts, strict per-axis counts. Safe counts only.
  const failureDetails =
    `; FAIL ph=${secondSetup.phase} exc=${secondSetup.exception === true ? 1 : 0}` +
    ` purge=${yn(purged.ok)} second=${yn(secondPurge.ok)}` +
    ` snapB m4=${claimLeakSnapshot.revCounts.m4Claim}` +
    ` m2=${claimLeakSnapshot.revCounts.dataM2Id}` +
    ` node=${claimLeakSnapshot.revCounts.dataNode}` +
    ` other=${claimLeakSnapshot.revCounts.other}` +
    ` postOrig{rev=${postOriginal.revTotal} ownA=${postOriginal.ownerNonEmpty}` +
    ` ownT=${postOriginal.ownerTextStale} sel=${postOriginal.selected}` +
    ` m6i=${postOriginal.m6Identity} histId=${postOriginal.historyIdentityNonEmpty}` +
    ` warnV=${postOriginal.warnVisible} warnS=${postOriginal.warnStale}` +
    ` hintV=${postOriginal.hintVisible} cb=${postOriginal.claimBadge}` +
    ` note=${postOriginal.manageNotes} mgC=${postOriginal.manageConfirm}` +
    ` mgRev=${yn(postOriginal.manageReviewOk)} jobT=${postOriginal.jobTargets}` +
    ` m4c=${postOriginal.m4Claims} tri=${yn(postOriginal.tripletOk)}}` +
    ` late{rev=${lateOriginal.revTotal} own=${lateOriginal.ownerNonEmpty}` +
    ` sel=${lateOriginal.selected} tri=${yn(lateOriginal.tripletOk)}` +
    ` mgRev=${yn(lateOriginal.manageReviewOk)}}`;
  recorder.record("guarded-read-revocation-purge", ok,
    `purge ${yn(purged.ok)}/${purgeElapsedMs}ms hits ${yn(hitsGone.ok)}` +
    ` hist ${yn(historyGone.ok)} badges ${yn(badgesGone)}` +
    ` receipt ${yn(receiptDenied)} silent ${yn(silentClaims)}` +
    ` rawClaim ${rawClaimOutcome} rawRead ${rawReadRows}` +
    ` zeroEff ${yn(zeroEffects)} leak ${yn(leakAfter >= 0)}/${yn(rawLeak)}` +
    ` frames ${leakAfter >= 0 ? leakAfter : -1} reset ${resetAfterMark}; ` +
    `BEFORE orig ${preTxt(preOriginal)} | BEFORE 2nd ${yn(secondSetup.preOk)}` +
    `${secondSetup.preOk === true ? "" : ` ph=${secondSetup.phase}`}; ` +
    // Second PRE individual checks (latest stored probe).
    `pre2 sel=${yn(secondSetup.pre?.selected)}` +
    ` rev=${yn(secondSetup.pre?.revMatches)}` +
    ` own=${yn(secondSetup.pre?.ownerMatches)}` +
    ` hist=${yn(secondSetup.pre?.historyPopulated)}` +
    ` ro=${yn(secondSetup.pre?.readoutExact)}` +
    ` conn=${yn(secondSetup.pre?.connectedOk)}` +
    ` ref=${yn(secondSetup.pre?.refreshActionable)}` +
    ` cl=${yn(secondSetup.pre?.claimHiddenDisabled)}` +
    ` rel=${yn(secondSetup.pre?.releaseHiddenDisabled)}; ` +
    `AFTER orig trip(c,r/f tot-vis-en) ${trip(postOriginal)}; ` +
    `AFTER 2nd trip ${trip(lastPostSecond)} conv ${secondConvergedMs}ms; ` +
    `late orig ${yn(lateOriginalOk)} 2nd ${secondSetup.ok === true ? yn(lateSecondOk) : "unarmed"}; ` +
    postSeg("postOrig", postOriginal) + " " + postSeg("post2nd", lastPostSecond) + "; " +
    // Second-path setup + convergence facts (same original deadline).
    `2nd setup closed=${yn(secondSetup.closedOnce)}` +
    (lastSecondState === null ? " (unarmed)" :
      ` welc=${lastSecondState.welcomes}` +
      ` readAbsent=${yn(lastSecondState.readAbsent)}` +
      ` live=${yn(lastSecondState.live)} supp=${yn(lastSecondState.supported)}` +
      ` rows=${lastSecondState.rows} hits=${lastSecondState.hits}` +
      ` hist=${lastSecondState.historyRows}`) + "; " +
    // Snapshot zero conditions (verdict conjuncts above) — compact display.
    `snap rev=${claimLeakSnapshot.revTotal}` +
    ` own=${claimLeakSnapshot.ownerNonEmpty.total}` +
    ` m7=${claimLeakSnapshot.m7ReadoutNonEmpty.total}` +
    ` sel=${claimLeakSnapshot.dataSelectedTrue}` +
    ` hist=${claimLeakSnapshot.historyRows}` +
    (ok ? "" : failureDetails));
}

/** Inline claim over an EXISTING raw client (no fresh login — the revoked
 *  actor's own session): returns the parsed result frame or null. */
async function claimViaRawInline(client, conversationId, observedRev, commandId) {
  // frameCommand ALREADY returns a JSON string (wsclient.mjs) — no second
  // JSON.stringify (the legacy double-encoded frame was a protocol mismatch).
  client.sendText(frameCommand(commandId, null, frameClaim(conversationId, observedRev)));
  try {
    const text = await client.nextText((f) => f.type === "result" && f.commandId === commandId, 10000);
    return JSON.parse(text);
  } catch {
    return null;
  }
}

// ---------------------------------------------------------------------------
// runGuardedCase — the case entry point the dispatcher invokes.
//   { server, pg, browser, contexts, recorder, repoRoot, producerToken }
// producerToken: ephemeral SYNTHETIC value generated IN MEMORY by the Node
// harness for this run only; the dispatcher must pass the SAME value to the
// server process env as DF_INGEST_TOKEN (and DF_M4_MANAGE=synthetic /
// DF_M4_EXPLAIN=synthetic — server.mjs relay, e2e/m4-guarded.md §relay). It
// flows ONLY through postIngest headers / the observer-WS refusal probe —
// never argv, files, reports or recorded details.
// repoRoot is accepted for dispatcher-signature parity (this case spawns no
// child process of its own; the pg lifecycle script belongs to PgHarness).
// ---------------------------------------------------------------------------
export async function runGuardedCase({ server, pg, browser, contexts, recorder, repoRoot, producerToken }) {
  validatedRunOrigin(server);
  if (typeof producerToken !== "string" || producerToken.length === 0
      || producerToken.length > 512 || /[\r\n]/.test(producerToken)) {
    throw new Error("runGuardedCase: producerToken must be a non-empty synthetic in-memory string (no newlines)");
  }
  await phaseFixture({ server, pg, recorder, producerToken });

  const nonOwner = await phaseNonOwner({ server, pg, browser, contexts, recorder });
  await phaseSpoofedActor({ server, pg, recorder });
  await phaseForeignWorkspace({ server, pg, recorder });
  await phaseObserverWs({ server, pg, recorder, producerToken });
  await phaseQueuedRecheck({ server, pg, recorder });
  await phaseInflightBlocked({ server, pg, recorder });

  const ui = await phaseUiMultiArchive({ server, pg, browser, contexts, recorder });
  await phaseAppliedHide({ server, pg, recorder, pageAna: ui.pageAna });
  await phaseStaleChangeback({ server, pg, recorder });
  await phaseDeleteAndReplay({ server, pg, recorder });
  await phaseCrossOwnerCascade({ server, pg, recorder });
  await phaseMyClaims({ server, pg, recorder });
  await phaseArchivedRelease({ server, pg, recorder, pageAna: ui.pageAna });
  await phaseExplainOnDemand({ server, pg, recorder, pageAna: ui.pageAna });
  await phaseExplainWrongUser({ server, pg, recorder });
  await phaseCapabilitiesHidden({ server, pg, browser, contexts, recorder });
  await phaseConfigDisabled({ server, pg, recorder });
  await phaseReadRevocation({ server, pg, recorder, pageBen: nonOwner.pageBen });
  // Contexts are closed by the dispatcher (suite convention); the run-owned
  // server restarts inside phases 6/19 reuse the SAME classes/port/DB.
}
