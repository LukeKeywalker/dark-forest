// Passive WebSocket telemetry for the scale harness's TWO real browser
// contexts (ana, ben). PURE logic: the Playwright attachment is a thin wrapper
// over an INJECTED context object (context.on('page') -> page.on('websocket')
// -> ws.on(...)), so this module is fully testable with a fake event emitter
// and NEVER imports real Playwright.
//
// STRICTLY PASSIVE: only Playwright event subscription. NO browser monkey
// patches (no WebSocket prototype wrapping, no init-script injection), NO
// traffic alteration, NO dependency changes. Only bounded NUMERIC counters and
// a strictly validated m2.applied count/byte diagnostic are captured/logged —
// NEVER URLs, headers, tokens, or raw frame payloads, and never the
// socketerror string.
//
// Close code: Playwright's ws 'close' listener receives ONLY the WebSocket —
// no close code is exposed (verified against the installed
// node_modules/playwright-core/types/types.d.ts). The code is therefore
// labelled "unavailable" HONESTLY; its absence is NOT a failure condition.

// wire/src/main/scala/darkforest/wire/Protocol.scala:17 — Protocol.Version.
const WIRE_VERSION = 1;

// EXACT field set of an m2.applied client frame — mirrors the exact(...) set in
// M2Codec.decodeClient's "m2.applied" case: no extra fields, none missing.
const M2_APPLIED_FIELDS = ["v", "type", "subId", "generation", "through", "bytes"];

// M2Protocol.Limits.MaxSubId (wire/.../M2Protocol.scala:35) — the subId bound
// the server's bounded(...) check enforces for m2.applied.
const MAX_SUB_ID = 64;
// Scala Int.MaxValue — WireCodec.intField requires `bytes` within Int range.
const INT_MAX = 2147483647;

// Canonical decimal counter (same discipline as load.mjs canonCounter): digits
// only, no sign / leading zero / decimal / exponent / whitespace, safe integer.
// Returns null for ANY junk — never a coerced Number(null)->0.
function canonCounter(value) {
  if (typeof value !== "string" || !/^(0|[1-9]\d*)$/.test(value)) return null;
  const n = Number(value);
  return Number.isSafeInteger(n) ? n : null;
}

// Strictly validate an OUTBOUND framesent payload as an m2.applied frame.
// Returns the frame's validated `bytes` (a non-negative safe integer) ONLY when
// the payload is EXACTLY a well-formed current-protocol m2.applied frame;
// otherwise null. The raw payload is NEVER returned or retained — the caller
// consumes only the validated numeric bytes.
export function parseM2Applied(payload) {
  let text = payload;
  if (text !== null && typeof text === "object"
      && typeof Buffer !== "undefined" && Buffer.isBuffer(text)) {
    text = text.toString("utf8");
  }
  if (typeof text !== "string" || text.length === 0) return null;
  let obj;
  try { obj = JSON.parse(text); } catch { return null; }
  if (obj === null || typeof obj !== "object" || Array.isArray(obj)) return null;
  const keys = Object.keys(obj);
  if (keys.length !== M2_APPLIED_FIELDS.length) return null; // exact set: no extra
  for (const k of M2_APPLIED_FIELDS) {
    if (!Object.prototype.hasOwnProperty.call(obj, k)) return null; // no missing
  }
  if (obj.v !== WIRE_VERSION) return null;
  if (obj.type !== "m2.applied") return null;
  // subId: TYPE + BOUND validation per the wire grammar (M2Codec.decodeClient
  // uses bounded(fields, "subId", MaxSubId=64)): a non-empty STRING of length
  // <= 64 with NO control characters (< 0x20 or == 0x7f). Presence alone is
  // NOT sufficient. The value is validated but never captured (the diagnostic
  // consumes only the validated byte sum).
  if (typeof obj.subId !== "string") return null;
  if (obj.subId.length === 0 || obj.subId.length > MAX_SUB_ID) return null;
  if (/[\x00-\x1f\x7f]/.test(obj.subId)) return null;
  if (canonCounter(obj.generation) === null) return null;
  if (canonCounter(obj.through) === null) return null;
  // bytes: a BOUNDED Int per the wire grammar (WireCodec.intField requires a
  // JSON number that is an integer, >= 0 AND within Scala's Int range) —
  // respect the upper bound (Int.MaxValue), not merely "a safe integer".
  if (!Number.isSafeInteger(obj.bytes) || obj.bytes < 0 || obj.bytes > INT_MAX) return null;
  return obj.bytes;
}

// Pure per-role socket telemetry tracker (no Playwright dependency). Counters
// are NUMBERS (never unbounded arrays), so state is inherently bounded.
export function createSocketTelemetry(role) {
  const state = {
    role: String(role),
    pages: 0,             // context.on('page') events (pages created)
    opens: 0,             // page.on('websocket') events across ALL pages
    errors: 0,            // ws 'socketerror' events (count only; string never kept)
    closes: 0,            // ws 'close' events (total)
    intentionalCloses: 0, // closes at/after the teardown boundary
    earlyCloses: 0,       // closes BEFORE the teardown boundary (an anomaly)
    teardownStarted: false,
    m2AppliedCount: 0,    // strictly validated m2.applied frames sent (framesent)
    m2AppliedBytes: 0,    // sum of their validated `bytes` field
    otherFrames: 0,       // framesent frames that are NOT a valid m2.applied
  };
  // Playwright exposes NO close code on the ws 'close' event — honest label.
  const closeCode = "unavailable";

  function recordPage() { state.pages += 1; }
  function recordOpen() { state.opens += 1; }
  function recordError() { state.errors += 1; } // the error string is NEVER logged
  function recordClose() {
    state.closes += 1;
    if (state.teardownStarted) state.intentionalCloses += 1;
    else state.earlyCloses += 1;
  }
  function recordFrameSent(payload) {
    const bytes = parseM2Applied(payload);
    if (bytes === null) { state.otherFrames += 1; return; }
    state.m2AppliedCount += 1;
    state.m2AppliedBytes += bytes;
  }
  function startTeardown() { state.teardownStarted = true; }

  // Anomalies at a validation point: EXACTLY ONE socket per context, no errors,
  // no early closes, no reopens/reconnects, no additional page navigation. An
  // EMPTY array means clean. Missing telemetry (0 sockets) is itself a failure.
  function anomalies(point) {
    const out = [];
    const at = `browser WS telemetry [${state.role}] @ ${point}`;
    if (state.opens === 0) {
      out.push(`${at}: MISSING socket telemetry (0 sockets observed; expected exactly 1)`);
    } else if (state.opens > 1) {
      out.push(`${at}: socket reopened/reconnected: ${state.opens} sockets observed (expected exactly 1)`);
    }
    if (state.pages > 1) {
      out.push(`${at}: additional page navigation: ${state.pages} pages observed (expected 1)`);
    }
    if (state.errors > 0) {
      out.push(`${at}: ${state.errors} socket error(s) observed`);
    }
    if (state.earlyCloses > 0) {
      out.push(`${at}: ${state.earlyCloses} early close(s) before the intentional teardown boundary`);
    }
    return out;
  }

  // Bounded, sanitized snapshot for run evidence: NUMERIC only — no payload,
  // URL, token, or error string. closeCode is the honest "unavailable" label.
  function snapshot() {
    return {
      role: state.role,
      pages: state.pages,
      opens: state.opens,
      errors: state.errors,
      closes: state.closes,
      intentionalCloses: state.intentionalCloses,
      earlyCloses: state.earlyCloses,
      teardownStarted: state.teardownStarted,
      closeCode,
      m2AppliedCount: state.m2AppliedCount,
      m2AppliedBytes: state.m2AppliedBytes,
      otherFrames: state.otherFrames,
    };
  }

  return {
    role: state.role,
    recordPage, recordOpen, recordError, recordClose, recordFrameSent,
    startTeardown, anomalies, snapshot,
    // Read-only m2.applied diagnostic totals (for the start/end comparison —
    // NO equality claim across sampling skew; the raw ACK gates are separate).
    get m2Applied() { return { count: state.m2AppliedCount, bytes: state.m2AppliedBytes }; },
  };
}

// Attach passive telemetry to a browser-context-like object BEFORE page
// navigation. `context` only needs .on(event, listener) — Playwright's
// BrowserContext satisfies this; the fake-emitter tests use node:events'
// EventEmitter (no real Playwright import). Wiring (all passive):
//   context.on('page')   -> recordPage + page.on('websocket')
//   page.on('websocket') -> recordOpen + ws.on('close'/'socketerror'/'framesent')
// Returns the tracker. Handlers NEVER throw into the event loop (defensive).
export function attachSocketTelemetry(context, role) {
  const tel = createSocketTelemetry(role);
  if (context === null || context === undefined || typeof context.on !== "function") {
    throw new Error(`attachSocketTelemetry: context must expose .on(event, listener) (role=${tel.role})`);
  }
  context.on("page", (page) => {
    tel.recordPage();
    if (page === null || page === undefined || typeof page.on !== "function") return;
    page.on("websocket", (ws) => {
      tel.recordOpen();
      if (ws === null || ws === undefined || typeof ws.on !== "function") return;
      ws.on("close", () => { tel.recordClose(); });
      ws.on("socketerror", () => { tel.recordError(); }); // string NEVER captured
      ws.on("framesent", (data) => {
        // data.payload is string|Buffer; parseM2Applied validates strictly and
        // consumes only the validated numeric bytes (raw payload never kept).
        try { tel.recordFrameSent(data?.payload); } catch { /* never throw */ }
      });
    });
  });
  return tel;
}