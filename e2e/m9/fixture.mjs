// DarkForest M9 integration lane — shared e2e fixtures (e2e/m9/fixture.mjs).
// Owner: THIS FILE ONLY (M9 integration assignment). Sibling-owned frozen harness
// modules under e2e/harness/** are IMPORTED, never edited.
//
// STATIC-ONLY authoring: NOT executed in the writing slot; the first live run
// belongs to the coordinator's authorized build/e2e slot. Every observation id
// below is recorded EXACTLY ONCE by its case module (first verdict wins).
//
// SAFETY ENVELOPE (same discipline as the frozen M3 plant case):
//   - synthetic disposable run-owned fixture ONLY (real server JVM + real
//     isolated PgStore + real WS + the run-owned fake Canvas stub); no
//     production URL, credential, external service, real conversation content
//     or identifying example anywhere;
//   - COUNT-ONLY evidence: every recorded verdict is over counts, phases,
//     closed vocabularies and revision numbers — never message bodies, raw
//     payloads, cookies or tokens;
//   - BOUNDED waits over OBSERVABLE state (SQL predicates, WS frames, stub
//     ledger): boundedWait polls; fixed sleeps are NEVER evidence;
//   - every wait/socket/child/timer the case creates is closed on every path
//     (case end, failure, watchdog); the stub is harness-owned (startPlantStub).
import { RawWsClient, frameHello, frameClaim, frameRelease, frameLookupReceipt } from "../harness/wsclient.mjs";
import { loginCookie } from "../harness/browser.mjs";

export const FOREST = "main";

// ---------------------------------------------------------------------------
// Frozen synthetic identities (SyntheticSeed parity; NEVER real users).
// ---------------------------------------------------------------------------
export const ACTORS = Object.freeze({ ana: "ana", ben: "ben", rae: "rae", maple: "maple" });
export const REGISTERED_WS = "oak";
export const REGISTERED_PROFILES = Object.freeze(["gardener", "scout"]);

// Fixed synthetic epoch SECONDS for observer ingest events (integer-valued).
export const T_OBS = 1700003000;

// Frozen M9 canonical lowercase UUIDs (8-4-4-4-12 hex) — synthetic ONLY.
export const M9_UUID_A = "a9b8c7d6-e5f4-43a2-b1c0-d9e8f7a6b5c4";
export const M9_UUID_B = "b8c7d6e5-f4a3-42b1-c0d9-e8f7a6b5c4d3";

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;

// ---------------------------------------------------------------------------
// Evidence-id inventories (frozen; each recorded EXACTLY ONCE by its case).
// ---------------------------------------------------------------------------
export const M9_TWO_USER_EVIDENCE_IDS = Object.freeze([
  "m9-two-user-optin-handshake",
  "m9-two-user-independent-plants",
  "m9-two-user-pending-privacy",
  "m9-two-user-pending-unclaimable",
  "m9-two-user-first-visible-creator-claim",
  "m9-two-user-teammate-read",
  "m9-two-user-release-reclaim",
  "m9-two-user-replay-no-resurrection",
  "m9-two-user-disconnect-lifetime",
  "m9-two-user-observation-first",
  "m9-two-user-new-root-discovery",
  "m9-two-user-direct-send-denial",
  "m9-two-user-effect-ledger-exact",
]);

export const M9_DENIAL_EVIDENCE_IDS = Object.freeze([
  "m9-denial-unauthenticated-ws",
  "m9-denial-foreign-origin",
  "m9-denial-unnegotiated-m3",
  "m9-denial-smuggled-actor-uuid",
  "m9-denial-invalid-workspace",
  "m9-denial-invalid-profile",
  "m9-denial-outsider-actor",
  "m9-denial-reader-no-plant",
  "m9-denial-stale-revision",
  "m9-denial-cross-family-reuse",
  "m9-denial-duplicate-replay",
  "m9-denial-terminal-no-visibility",
]);

// ---------------------------------------------------------------------------
// Bounded helpers (NO fixed sleeps as evidence; every wait is deadline-bounded
// over observable state).
// ---------------------------------------------------------------------------
export function safeId(value) {
  if (typeof value !== "string" || !SAFE_ID_RE.test(value)) {
    throw syntheticErr("m9: refusing to interpolate an unsafe id");
  }
  return value;
}

export function syntheticErr(message) {
  const e = new Error(message);
  e.synthetic = true; // own bounded messages are evidence-safe (no SQL/payloads)
  return e;
}

const errClass = (e) => (e && e.constructor && e.constructor.name) || typeof e;
/** Evidence-safe error brief: synthetic own-errors keep their bounded message;
 *  EVERYTHING else is reduced to class + numeric/enum-safe fields ONLY (never
 *  raw backend text — psql stderr, Playwright dumps, frame payloads). */
export function safeErrBrief(e) {
  if (e && e.synthetic === true && typeof e.message === "string") {
    return e.message.slice(0, 200);
  }
  const bits = [errClass(e)];
  if (e && typeof e.status === "number") bits.push(`status=${e.status}`);
  if (e && typeof e.code === "string" && /^[A-Za-z0-9_.\-]{1,64}$/.test(e.code)) bits.push(`code=${e.code}`);
  return bits.join(" ");
}

/** Bounded polling wait over a synchronous predicate (SQL counts, ledger, flags).
 *  Resolves true once `predicate()` holds; false on timeout. Never hangs. */
export async function boundedWait(predicate, { timeoutMs = 15000, pollMs = 100 } = {}) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    let ok = false;
    try { ok = predicate(); } catch { ok = false; }
    if (ok) return true;
    if (Date.now() >= deadline) return false;
    await new Promise((r) => setTimeout(r, pollMs));
  }
}

/** Bounded async-predicate wait (async SQL probes). */
export async function boundedWaitAsync(predicate, { timeoutMs = 15000, pollMs = 100 } = {}) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    let ok = false;
    try { ok = await predicate(); } catch { ok = false; }
    if (ok) return true;
    if (Date.now() >= deadline) return false;
    await new Promise((r) => setTimeout(r, pollMs));
  }
}

// ---------------------------------------------------------------------------
// Raw WS sessions (protocol level — direct sends, NOT UI-driven).
// ---------------------------------------------------------------------------
let m3Seq = 0;

/** Connect an authenticated raw WS client and complete the FULL `m2:m3:`
 *  handshake with strict ORDER enforcement: welcome < m2.supported < EXACTLY
 *  ONE m3.choices; no m3.result/m3.rejected before choices. Returns the client
 *  plus the captured choices. Throws a synthetic bounded error on violation. */
export async function connectM9(server, actor, { expectChoices = true } = {}) {
  const cookie = await loginCookie(server, actor);
  m3Seq += 1;
  const client = await RawWsClient.connect({
    port: server.port,
    path: "/dark-forest/stream",
    cookie: `${cookie.name}=${cookie.value}`,
    origin: server.origin,
  });
  const captured = { welcome: null, supported: null, choices: null, order: [] };
  const record = (o) => {
    captured.order.push(String(o.type ?? "?"));
    if (o.type === "welcome") captured.welcome = o;
    else if (o.type === "m2.supported") captured.supported = o;
    else if (o.type === "m3.choices") captured.choices = o;
  };
  const frames = client.observeFrames({ onFrame: (o) => record(o) });
  client.sendText(frameHello(`m2:m3:m9-harness-${actor}-${process.pid}-${m3Seq}`));
  const ok = await boundedWaitAsync(
    async () => captured.choices !== null || captured.order.length >= 3,
    { timeoutMs: 10000 });
  if (!ok) {
    client.close();
    throw syntheticErr(`m9: handshake incomplete for ${actor}: order=${captured.order.join(",")}`);
  }
  // ORDER enforcement (frozen M3 contract): welcome FIRST, then supported,
  // then choices; and NO result/rejected before choices.
  const iW = captured.order.indexOf("welcome");
  const iS = captured.order.indexOf("m2.supported");
  const iC = captured.order.indexOf("m3.choices");
  const iR = captured.order.findIndex((t) => t === "m3.result" || t === "m3.rejected");
  if (iW < 0 || (iS >= 0 && iS < iW) || (iC >= 0 && iC < iS) || (iR >= 0 && (iC < 0 || iR < iC))) {
    client.close();
    throw syntheticErr(`m9: handshake order violated for ${actor}: ${captured.order.join(",")}`);
  }
  if (expectChoices && !captured.choices) {
    client.close();
    throw syntheticErr(`m9: m3.choices missing for ${actor}`);
  }
  return { client, choices: captured.choices ? captured.choices.choices : null,
    order: captured.order, frames };
}

/** A SHORT quiet bound over the observer record: true when NO further frame
 *  was delivered within the window (exactly-one-choices / no-leak assertions).
 *  Bounded; absence within the bound is the ONLY claim it supports. */
export async function m9Quiet(frames, ms = 600) {
  const before = frames.delivered;
  await new Promise((r) => setTimeout(r, ms));
  return frames.delivered === before && !frames.overflow;
}

// M3 frame builders (frozen wire shape; M3Codec requires the "v" key on EVERY
// client frame — exact-key decode, unexpected keys refused).
export const m3PlantFrame = (commandId, workspace, profile) =>
  JSON.stringify({ v: 1, type: "m3.plant", commandId: safeId(commandId), workspace: safeId(workspace), profile: safeId(profile) });
export const m3StatusFrame = (commandId) =>
  JSON.stringify({ v: 1, type: "m3.status", commandId: safeId(commandId) });

// M1 command frames (harness builders; claim/release intents).
export const m1ClaimFrame = (commandId, conversationId, observedRev) =>
  JSON.stringify({ v: 1, type: "command", commandId: safeId(commandId), subId: "m9", intent: frameClaim(conversationId, observedRev) });
export const m1ReleaseFrame = (commandId, conversationId, observedRev) =>
  JSON.stringify({ v: 1, type: "command", commandId: safeId(commandId), subId: "m9", intent: frameRelease(conversationId, observedRev) });
export const m1LookupFrame = (commandId) => frameLookupReceipt(safeId(commandId));

// ---------------------------------------------------------------------------
// Read-only SQL evidence helpers (PgHarness; the M9 cases perform NO DDL/DML
// of their own). Every query is built from fixed synthetic constants/safeIds.
// ---------------------------------------------------------------------------
export const pgCount = (pg, query) => pg.count(query);

export const creationCount = (pg, actor) =>
  pgCount(pg, `SELECT count(*) FROM creations WHERE forest_id = '${FOREST}' AND actor_id = '${safeId(actor)}'`);

export const refusalCount = (pg, actor, commandId) =>
  pgCount(pg, `SELECT count(*) FROM creation_refusals WHERE forest_id = '${FOREST}' ` +
    `AND actor_id = '${safeId(actor)}' AND command_id = '${safeId(commandId)}'`);

export const conversationCount = (pg, conversationId) =>
  pgCount(pg, `SELECT count(*) FROM conversations WHERE conversation_id = '${safeId(conversationId)}'`);

/** Owner/rev row as [ownerOrEmpty, revText] (claim_rev serialized as text; owner_id
 *  coalesced to "" when unowned) or null when the conversation row does not exist. */
export const conversationOwnerRev = async (pg, conversationId) => {
  const row = await pg.sqlRow(
    `SELECT coalesce(owner_id, ''), claim_rev::text FROM conversations WHERE conversation_id = '${safeId(conversationId)}'`);
  return row ? [row[0], row[1]] : null;
};

export const auditCount = async (pg, { outcomeKind = null, conversationId = null, actorId = null } = {}) => {
  const conds = [`forest_id = '${FOREST}'`];
  if (outcomeKind) conds.push(`outcome_kind = '${safeId(outcomeKind)}'`);
  if (conversationId) conds.push(`conversation_id = '${safeId(conversationId)}'`);
  if (actorId) conds.push(`actor_id = '${safeId(actorId)}'`);
  return pgCount(pg, `SELECT count(*) FROM audit WHERE ${conds.join(" AND ")}`);
};

export const journalCount = async (pg, { op = null, conversationId = null } = {}) => {
  const conds = [`forest_id = '${FOREST}'`];
  if (op) conds.push(`op = '${safeId(op)}'`);
  if (conversationId) conds.push(`conversation_id = '${safeId(conversationId)}'`);
  return pgCount(pg, `SELECT count(*) FROM journal WHERE ${conds.join(" AND ")}`);
};

export const receiptCount = async (pg, actorId, commandId) =>
  pgCount(pg, `SELECT count(*) FROM receipts WHERE forest_id = '${FOREST}' ` +
    `AND actor_id = '${safeId(actorId)}' AND command_id = '${safeId(commandId)}'`);

export const nodeEventCount = async (pg, nodeId) =>
  pgCount(pg, `SELECT count(*) FROM node_events WHERE node_id = '${safeId(nodeId)}'`);

export const headCount = (pg, forestId = FOREST) => pg.head(forestId);

/** Creation row as { uuid, phase, dispatchState, attempts, outcome, reason } or null. */
export const creationRowByUuid = async (pg, uuid) => {
  const row = await pg.sqlRow(
    `SELECT uuid, phase, dispatch_state, attempts, coalesce(settle_outcome, ''), ` +
    `coalesce(settle_reason, '') FROM creations WHERE forest_id = '${FOREST}' AND uuid = '${safeId(uuid)}'`);
  if (!row) return null;
  return { uuid: row[0], phase: row[1], dispatchState: row[2], attempts: parseInt(row[3], 10),
    outcome: row[4], reason: row[5] };
};

// ---------------------------------------------------------------------------
// Synthetic observer event builders (canonical ProducerJson shape; the event
// wire data is a FLAT fields object — parent is a bare node string).
// ---------------------------------------------------------------------------
export const obsCanvasRootEvent = (uuid, eventId, t) => ({
  id: safeId(eventId), node: `canvas:${safeId(uuid)}`, t, kind: "create",
  data: { conversation: safeId(uuid) },
});

export const obsSessionEvent = (uuid, sessionId, eventId, t, state = "running") => ({
  id: safeId(eventId), node: `session:${safeId(sessionId)}`, t, kind: "activity",
  data: { parent: `canvas:${safeId(uuid)}`, state: safeId(state) },
});

export const obsAgentEvent = (uuid, agentId, eventId, t) => ({
  id: safeId(eventId), node: `agent:${safeId(agentId)}`, t, kind: "heartbeat",
  data: { parent: `canvas:${safeId(uuid)}`, state: "idle" },
});

/** Per-run nonce sanity (the harness stub generates it; cases NEVER log it). */
export function nonceLooksSynthetic(nonce) {
  return typeof nonce === "string" && /^[0-9a-f]{32,256}$/.test(nonce);
}

/** Deterministic per-run synthetic command ids (bounded charset; no randomness
 *  that could collide across cases — cases namespace by prefix). */
export function m9CommandId(prefix, suffix) {
  const id = `m9-${safeId(prefix)}-${safeId(suffix)}`;
  if (id.length > 128) throw syntheticErr("m9: command id exceeds the wire bound");
  return id;
}

/** UUID shape guard (canonical lowercase; the store refuses anything else). */
export function assertCanonicalUuid(uuid) {
  if (!UUID_RE.test(uuid)) throw syntheticErr("m9: refusing a non-canonical uuid");
  return uuid;
}