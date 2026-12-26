// harness/frameCorrelation.mjs
//
// M2-F-SCALE-QUICK: PASSIVE correlation of INBOUND m2.patch frames observed in
// Ben's browser WebSocket (ws.on('framereceived', ({payload}) => ...)) against
// the EXPECTED claim/release operation armed BEFORE each send. PURE module —
// no Playwright, no I/O, no real socket; fully testable with an injected event
// emitter and string/Buffer payloads (the wsTelemetry attachment pattern).
//
// WIRE SHAPE (verified against server/M2Diff.scala:66 + wire/M2Codec.scala:526
// (the m2.patch render) + :562 (encodeOp for M2PatchOp.Claim)):
//   { v:1, type:"m2.patch", subId, generation, base, next, through, stage,
//     operations: [ {op:"claim", nodeId, owner:<actor|null>, claimRev:<decimal>},
//                    {op:"upsert", node:{id, conversation, claim:{owner,claimRev}}}, ... ] }
// MATCHING (per M2Codec.scala:560/581/595/599): a CLAIM matches the DEDICATED
// {op:"claim"} op OR an upsert node-claim {op:"upsert", node:{claim:{owner,
// claimRev}}}; when BOTH appear in the SAME patch the DEDICATED op is PREFERRED.
// A CLAIM carries owner=<actor> (ClaimOwner.Owned), a RELEASE owner=null
// (ClaimOwner.Unset — EXPLICITLY null, NEVER defaulted from undefined).
// claimRev is a DECIMAL STRING on the wire.
//
// PER-CYCLE (round-19 review #3): matches are keyed by (action, cycle); the
// FIRST match per (action, cycle) wins and a prior/late action's match is NEVER
// reused. Unrelated traffic is counted SEPARATELY (it is NOT a per-action miss).
//
// BOUNDED + SANITIZED: only bounded matched records (HOST receivedAt + the
// patch's numeric watermark fields + a SAFE sub identity + the matched op's
// identity) are ever returned/retained. Raw frames, URLs, errors, headers and
// secrets are NEVER captured. A missing match for an action is an EXPLICIT
// per-action miss reason (never a silent pass, never a raw payload).
//
// CLOCK DISCIPLINE: `receivedAt` is the HOST event clock (Date.now at frame
// reception). It is labelled `clock:"host-event"` and is NEVER mixed with, or
// substituted for, the page DOM clock (B's visible ts) or the server commit
// clock. Host-event vs page-DOM offsets are computed DISTINCTLY by the caller.

const WIRE_VERSION = 1;
const MAX_SUB_ID = 64; // M2Protocol.Limits.MaxSubId (wire/.../M2Protocol.scala:35)
const MAX_STAGE_LEN = 64; // generous bound for a ZoomStage wireKey label

// Canonical decimal counter (same discipline as load.mjs / wsTelemetry.mjs):
// digits only, no sign / leading zero / decimal / exponent / whitespace, safe
// integer. Returns null for ANY junk — never a coerced Number(null)->0.
function canonCounter(value) {
  if (typeof value !== "string" || !/^(0|[1-9]\d*)$/.test(value)) return null;
  const n = Number(value);
  return Number.isSafeInteger(n) ? n : null;
}

// SAFE sub identity: a non-empty STRING of length <= MaxSubId with NO control
// characters (mirrors the wire grammar's bounded(...) check). Returns the
// validated string (a bounded subscription LABEL, never a secret) or null.
function safeSubId(value) {
  if (typeof value !== "string") return null;
  if (value.length === 0 || value.length > MAX_SUB_ID) return null;
  if (/[\x00-\x1f\x7f]/.test(value)) return null;
  return value;
}

// REPAIR (item 2): STRICT host timestamp — a SAFE non-negative integer. NO
// fabricated fallback: a missing/invalid timestamp is REJECTED, NEVER replaced
// with Date.now() inside the correlator (the real Date.now() is taken ONLY at
// the actual Playwright event by attachPatchCorrelation).
function isSafeTimestamp(value) {
  // REPAIR (final review): timestamps must be POSITIVE (> 0) — never 0 /
  // negative / non-integer / non-number. NO fabricated fallback.
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0;
}

// Decode a framereceived/framesent payload (string | Buffer) to a JSON object,
// or null on junk. Shared by the passive watch/ready observers + the type peek.
function parsePayloadText(payload) {
  let text = payload;
  if (text !== null && typeof text === "object"
      && typeof Buffer !== "undefined" && Buffer.isBuffer(text)) {
    text = text.toString("utf8");
  }
  if (typeof text !== "string" || text.length === 0) return null;
  try { return JSON.parse(text); } catch { return null; }
}

// REPAIR (item 2): PASSIVELY observe the LIVE Ben subscription identity.
// m2.watch (client->server, framesent) and m2.ready (server->client,
// framereceived) both carry subId (a bounded STRING) + generation (a canonical
// decimal). The correlation identity is the READY-CONFIRMED (subId, generation);
// m2.ready additionally carries the watermark. We consume ONLY the bounded
// identity fields (STRICT on v/type/subId/generation[/watermark]); the other
// window-spec fields are irrelevant to identity and never retained.
export function parseM2Watch(payload) {
  const obj = parsePayloadText(payload);
  if (obj === null || typeof obj !== "object" || Array.isArray(obj)) return null;
  if (obj.v !== WIRE_VERSION || obj.type !== "m2.watch") return null;
  const subId = safeSubId(obj.subId);
  if (subId === null) return null;
  const generation = canonCounter(obj.generation);
  // REPAIR (final review): a subscription generation is POSITIVE (> 0).
  if (generation === null || generation <= 0) return null;
  return { subId, generation };
}
export function parseM2Ready(payload) {
  const obj = parsePayloadText(payload);
  if (obj === null || typeof obj !== "object" || Array.isArray(obj)) return null;
  if (obj.v !== WIRE_VERSION || obj.type !== "m2.ready") return null;
  const subId = safeSubId(obj.subId);
  if (subId === null) return null;
  const generation = canonCounter(obj.generation);
  const watermark = canonCounter(obj.watermark);
  // REPAIR (final review): a subscription generation is POSITIVE (> 0).
  if (generation === null || generation <= 0 || watermark === null) return null;
  return { subId, generation, watermark };
}
// REPAIR (final review): m2.unwatch (client->server, framesent) carries the SAME
// bounded subId + generation. A MATCHING unwatch INVALIDATES the live identity.
export function parseM2Unwatch(payload) {
  const obj = parsePayloadText(payload);
  if (obj === null || typeof obj !== "object" || Array.isArray(obj)) return null;
  if (obj.v !== WIRE_VERSION || obj.type !== "m2.unwatch") return null;
  const subId = safeSubId(obj.subId);
  if (subId === null) return null;
  const generation = canonCounter(obj.generation);
  if (generation === null) return null;
  return { subId, generation };
}
// Lightweight frame-type peek for passive routing (never throws; null on junk).
function peekFrameType(payload) {
  const obj = parsePayloadText(payload);
  if (obj === null || typeof obj !== "object" || Array.isArray(obj)) return null;
  return typeof obj.type === "string" ? obj.type : null;
}

// Exact field set of an m2.patch frame (M2Codec render: v + type + 7 fields).
const M2_PATCH_FIELDS = ["v", "type", "subId", "generation", "base", "next",
  "through", "stage", "operations"];

// Parse a framereceived payload (string | Buffer | null) as an m2.patch frame.
// STRICT: exact field set, v===1, type==="m2.patch", safe subId, canonical
// generation/base/next/through, a bounded stage label, and an operations array.
// Returns { subId, generation, base, next, through, stage, operations } or
// null. The raw payload is NEVER returned or retained.
export function parseM2Patch(payload) {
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
  if (keys.length !== M2_PATCH_FIELDS.length) return null; // exact set: no extra
  for (const k of M2_PATCH_FIELDS) {
    if (!Object.prototype.hasOwnProperty.call(obj, k)) return null; // no missing
  }
  if (obj.v !== WIRE_VERSION) return null;
  if (obj.type !== "m2.patch") return null;
  const subId = safeSubId(obj.subId);
  if (subId === null) return null;
  const generation = canonCounter(obj.generation);
  const base = canonCounter(obj.base);
  const next = canonCounter(obj.next);
  const through = canonCounter(obj.through);
  if (generation === null || base === null || next === null || through === null) return null;
  if (typeof obj.stage !== "string" || obj.stage.length === 0 || obj.stage.length > MAX_STAGE_LEN) return null;
  if (/[\x00-\x1f\x7f]/.test(obj.stage)) return null;
  if (!Array.isArray(obj.operations)) return null;
  return { subId, generation, base, next, through, stage: obj.stage, operations: obj.operations };
}

// REPAIR (round-19 review #3): validate + normalize an ARMED expected spec.
// expected = { action:"claim"|"release", cycle:<canonical non-negative int>,
// nodeId:<non-empty string>, owner:<EXPLICIT string|null>, claimRev:<canonical
// decimal STRING> }. The owner is EXPLICIT — `undefined` is INVALID and is
// NEVER defaulted to null (a missing owner is an arm error, not a release).
// Returns the normalized spec or null (invalid). Stale/malformed counters are
// rejected here (canonCounter), so a bad arm never silently matches.
export function validateExpected(expected) {
  if (expected === null || typeof expected !== "object" || Array.isArray(expected)) return null;
  const { action, cycle, nodeId, convId, owner, claimRev } = expected;
  if (action !== "claim" && action !== "release") return null;
  if (!Number.isSafeInteger(cycle) || cycle < 0) return null;
  if (typeof nodeId !== "string" || nodeId.length === 0) return null;
  // REPAIR (item 2): the arm carries the TRUE conversation id. An upsert node
  // must match it EXACTLY; the dedicated claim op carries NO conv field and is
  // matched via this validated arm mapping (nodeId -> convId).
  if (typeof convId !== "string" || convId.length === 0) return null;
  // owner: EXPLICIT null (release / ClaimOwner.Unset) OR a non-empty string
  // (claim / ClaimOwner.Owned). `undefined` / any other type is INVALID.
  if (owner !== null && typeof owner !== "string") return null;
  if (typeof owner === "string" && owner.length === 0) return null;
  // REPAIR (round-19 review #4): action/owner consistency — a CLAIM is OWNED
  // (owner a non-empty string, NEVER null); a RELEASE clears the owner
  // (owner EXPLICITLY null). A wrong-action owner is rejected at the arm.
  if (action === "claim" && owner === null) return null;
  if (action === "release" && owner !== null) return null;
  if (canonCounter(claimRev) === null) return null; // canonical decimal string
  return { action, cycle, nodeId, convId, owner, claimRev };
}

// Match ONE operation against the expected identity. Returns
// { via:"claim"|"upsert", nodeId, owner, claimRev } or null. TWO accepted wire
// shapes (verified M2Codec.scala encodeOp :560-:566 + encodeNode/encodeBadge
// :581-:599):
//   (a) DEDICATED claim op: {op:"claim", nodeId, owner:<actor|null>, claimRev}
//   (b) upsert node-claim:   {op:"upsert", node:{id, claim:{owner, claimRev}}}
// owner/claimRev must match EXACTLY (null===null for a release).
function matchOp(op, expected) {
  if (op === null || typeof op !== "object" || Array.isArray(op)) return null;
  if (op.op === "claim") {
    if (typeof op.nodeId !== "string" || op.nodeId !== expected.nodeId) return null;
    const opOwner = op.owner;
    if (opOwner !== null && typeof opOwner !== "string") return null; // malformed
    if (opOwner !== expected.owner) return null;
    if (typeof op.claimRev !== "string" || op.claimRev !== expected.claimRev) return null;
    return { via: "claim", nodeId: op.nodeId, owner: opOwner, claimRev: op.claimRev };
  }
  if (op.op === "upsert") {
    const node = op.node;
    if (node === null || typeof node !== "object" || Array.isArray(node)) return null;
    if (typeof node.id !== "string" || node.id !== expected.nodeId) return null;
    // REPAIR (item 2): an upsert node's conversation must match the ARMED
    // convId EXACTLY (a missing/mismatched conversation is NEVER matched).
    if (typeof node.conversation !== "string" || node.conversation !== expected.convId) return null;
    const claim = node.claim;
    if (claim === null || typeof claim !== "object" || Array.isArray(claim)) return null;
    const cOwner = claim.owner;
    if (cOwner !== null && typeof cOwner !== "string") return null;
    if (cOwner !== expected.owner) return null;
    if (typeof claim.claimRev !== "string" || claim.claimRev !== expected.claimRev) return null;
    return { via: "upsert", nodeId: node.id, owner: cOwner, claimRev: claim.claimRev };
  }
  return null;
}

// Find the operation matching the expected identity. IF BOTH shapes appear in
// the SAME patch, the DEDICATED claim op is PREFERRED (returned immediately);
// otherwise the first upsert node-claim match is used. Returns the matched
// bounded identity { via, nodeId, owner, claimRev } or null. The raw op / frame
// is never returned.
export function findClaimOp(operations, expected) {
  const v = validateExpected(expected);
  if (!Array.isArray(operations) || v === null) return null;
  let upsertMatch = null;
  for (const op of operations) {
    const m = matchOp(op, v);
    if (m === null) continue;
    if (m.via === "claim") return m; // PREFER the dedicated claim op
    if (upsertMatch === null) upsertMatch = m; // remember the first upsert match
  }
  return upsertMatch;
}

// Correlate ONE framereceived payload against the armed expected spec.
// receivedAt is the HOST event time (passed in so tests control it) — labelled
// `clock:"host-event"`; NEVER mixed with the page DOM clock. Returns a BOUNDED
// record:
//   { matched:true, receivedAt, clock:"host-event", subId, generation, base,
//     next, through, stage, via:"claim"|"upsert", action, cycle, nodeId, owner,
//     claimRev }
// or a NON-match { matched:false, receivedAt, clock:"host-event", reason }.
// The raw payload is NEVER included.
export function correlatePatchFrame(payload, expected, receivedAt) {
  // REPAIR (item 2): STRICT host timestamp — a missing/non-safe receivedAt is
  // REJECTED explicitly; NO fabricated Date.now() fallback inside this module.
  if (!isSafeTimestamp(receivedAt)) {
    return { matched: false, reason: "invalid-or-missing-timestamp", clock: "host-event" };
  }
  const host = { receivedAt, clock: "host-event" };
  const v = validateExpected(expected);
  if (v === null) {
    // NOT armed — or an INVALID arm (e.g. owner `undefined`, bad cycle/rev):
    // an explicit miss, NEVER a silent default (owner undefined is NOT null).
    return { matched: false, reason: "not-armed", ...host };
  }
  const patch = parseM2Patch(payload);
  if (patch === null) {
    return { matched: false, reason: "malformed-or-non-patch-frame", ...host };
  }
  // REPAIR (round-19 review #4): a non-positive generation or a gappy patch
  // (next != base + 1) is NOT a reliable match target — reject it explicitly
  // (a stale / pre-SEND frame typically carries a stale generation here).
  if (patch.generation < 1 || patch.next !== patch.base + 1) {
    return { matched: false, reason: "invalid-patch-watermark", ...host,
      subId: patch.subId, generation: patch.generation };
  }
  const matched = findClaimOp(patch.operations, v);
  if (matched === null) {
    // A valid patch but NO operation matches the armed identity — UNRELATED
    // traffic for this action (possibly a late / different-subscription frame),
    // NOT a per-action miss (it never fails the gate on its own).
    return { matched: false, reason: "no-matching-claim-op", ...host,
      subId: patch.subId, generation: patch.generation };
  }
  return {
    matched: true, ...host,
    subId: patch.subId, generation: patch.generation,
    base: patch.base, next: patch.next, through: patch.through, stage: patch.stage,
    via: matched.via, action: v.action, cycle: v.cycle,
    nodeId: matched.nodeId, owner: matched.owner, claimRev: matched.claimRev,
  };
}

// REPAIR (round-19 review #3): the correlator now tracks a BOUNDED PER-CYCLE
// record (claim + first release) instead of only the LAST match overall. A
// frame matching the ARMED expected is recorded under its (action, cycle); a
// frame matching NOTHING armed is UNRELATED traffic (counted for bounded
// diagnostics, NEVER a per-action miss / failed gate). `waitForMatch` gives a
// BOUNDED wait for a possibly-late passive frame; on timeout the per-action
// miss reason is recorded EXPLICITLY. A stale / prior cycle's match is NEVER
// reused (per-(action, cycle) keying + a fresh arm clears nothing it must not).
const MAX_CORRELATION_CYCLES = 256; // bounded per-cycle retention (explicit overflow)
const WAIT_BOUND_MS = 15_000;       // ceiling for a bounded late-frame wait

export function createPatchCorrelator() {
  const state = {
    expected: null,      // current validated armed spec {action,cycle,nodeId,convId,owner,claimRev}
    watch: null,         // LIVE Ben subscription identity {subId, generation, watermark, ready}
    sendAt: { claim: null, release: null }, // onSend activation (exact commandSentAt)
    activated: false,    // REPAIR: SINGLE activation per arm (onSend once until the next arm)
    boundSocket: null,   // REPAIR: FIRST attached socket ONLY; a LATER socket's data is REJECTED
    invalidated: false,  // REPAIR: set on close/error — NO frame is accepted afterwards
    perCycle: new Map(), // cycle -> { watchSubId, watchGeneration, claim, release, claimMiss, releaseMiss }
    matches: 0,          // total RECORDED matches (bounded counter)
    unrelatedFrames: 0,  // frames matching NOTHING armed (NOT a per-action miss)
    waiters: [],         // [{action, cycle, resolve, timer}]
  };
  // REPAIR (item 2): arm BINDS to the LIVE READY Ben subscription identity. An
  // arm with no ready watch is an EXPLICIT invalid arm (NEVER a false success).
  // The cycle-level watchSubId/watchGeneration (D's gating schema) is persisted
  // from the LIVE watch — NEVER from the claimed patch alone.
  function arm(expected) {
    const v = validateExpected(expected);
    if (v === null) { state.expected = null; return false; } // explicit invalid arm
    // A LIVE ready watch identity is REQUIRED to bind the arm (and the socket
    // must NOT have been invalidated by a close/error).
    if (state.invalidated || state.watch === null || state.watch.ready !== true) {
      state.expected = null;
      return false; // not ready / no watch / invalidated — explicit reject
    }
    // Bounded per-cycle retention: a NEW cycle beyond the bound is an explicit
    // overflow (fail loud) — never silent unbounded growth.
    if (!state.perCycle.has(v.cycle) && state.perCycle.size >= MAX_CORRELATION_CYCLES) {
      state.expected = null;
      return false;
    }
    const wSub = state.watch.subId;
    const wGen = state.watch.generation;
    const existing = state.perCycle.get(v.cycle);
    if (existing === undefined) {
      state.perCycle.set(v.cycle, { watchSubId: wSub, watchGeneration: wGen, claim: null, release: null, claimMiss: null, releaseMiss: null });
    } else if (existing.watchSubId !== wSub || existing.watchGeneration !== wGen) {
      // Re-arming the SAME cycle under a REPLACED watch identity is an explicit
      // reject (claim + release must share ONE watch identity).
      state.expected = null;
      return false;
    }
    // REPAIR (final review): RESET the activation at EVERY new arm — a PRIOR
    // cycle's send instant can NEVER leak into / activate a later cycle, and
    // onSend is a SINGLE activation until the next arm.
    state.sendAt = { claim: null, release: null };
    state.activated = false;
    state.expected = v;
    return true;
  }
  // REPAIR (item 2): SYNCHRONOUS activation. load.claimCycleOnce calls
  // onSend(action, EXACT commandSentAt/releaseCommandSentAt) — the SAME values
  // actionFacts records (NOT a second Date.now()) — BEFORE client.sendText. An
  // invalid action/timestamp is explicitly rejected (no false activation).
  function onSend(action, cycle, sendAt) {
    if (action !== "claim" && action !== "release") return false;
    if (!Number.isSafeInteger(cycle) || cycle < 0) return false;
    if (!isSafeTimestamp(sendAt)) return false; // POSITIVE, explicit invalid activation
    // REPAIR (final review): onSend requires the SAME ARMED action+cycle, the
    // STILL-SAME ready watch, and a SINGLE activation per arm. An UNARMED,
    // wrong-action, wrong-cycle, DUPLICATE, or post-invalidation onSend is
    // explicitly REJECTED (never a false activation).
    if (state.invalidated) return false;
    if (state.expected === null) return false; // unarmed
    if (state.expected.action !== action) return false; // wrong action
    if (state.expected.cycle !== cycle) return false; // wrong cycle
    if (state.activated) return false; // duplicate (single activation per arm)
    if (state.watch === null || state.watch.ready !== true) return false; // watch no longer ready
    state.sendAt[action] = sendAt;
    state.activated = true;
    return true;
  }
  // REPAIR (item 2): PASSIVE framesent m2.watch observation. A REPLACEMENT
  // watch (higher generation) installs a NEW identity that is NOT ready until a
  // matching m2.ready arrives; a stale/superseded watch is ignored. A
  // missing/invalid sentAt is rejected (NO fabricated fallback).
  function handleFramesent(payload, sentAt) {
    if (state.invalidated) return { handled: false, reason: "socket-invalidated" };
    if (!isSafeTimestamp(sentAt)) return { handled: false, reason: "invalid-or-missing-timestamp" };
    const type = peekFrameType(payload);
    if (type === "m2.unwatch") {
      // REPAIR (final review): a MATCHING unwatch INVALIDATES the live identity
      // + the current arm/send (the subscription is gone).
      const un = parseM2Unwatch(payload);
      if (un !== null && state.watch !== null
          && un.subId === state.watch.subId && un.generation === state.watch.generation) {
        state.watch = null;
        state.expected = null;
        state.sendAt = { claim: null, release: null };
        state.activated = false;
      }
      return { handled: true, reason: "unwatch", subId: un === null ? null : un.subId };
    }
    const watch = parseM2Watch(payload);
    if (watch === null) return { handled: false, reason: "non-watch-frame" };
    if (state.watch !== null && watch.generation <= state.watch.generation) {
      return { handled: false, reason: "stale-watch-ignored", subId: watch.subId, generation: watch.generation };
    }
    // REPLACEMENT (or first) watch: install the NEW pending identity AND
    // INVALIDATE the existing arm/send (the OLD arm was bound to the OLD watch —
    // it must NEVER match between this watch and the next arm).
    const replacing = state.watch !== null;
    state.watch = { subId: watch.subId, generation: watch.generation, watermark: null, ready: false };
    if (replacing) {
      state.expected = null;
      state.sendAt = { claim: null, release: null };
      state.activated = false;
    }
    return { handled: true, reason: "watch-pending-ready", subId: watch.subId, generation: watch.generation };
  }
  function slotFor(cycle) {
    const slot = state.perCycle.get(cycle);
    return slot === undefined ? null : slot;
  }
  function resolveWaiters(action, cycle, rec) {
    for (let i = state.waiters.length - 1; i >= 0; i -= 1) {
      const w = state.waiters[i];
      if (w.action === action && w.cycle === cycle) {
        clearTimeout(w.timer);
        state.waiters.splice(i, 1);
        w.resolve(rec);
      }
    }
  }
  // REPAIR (item 2): PASSIVE framereceived ROUTING. STRICT timestamp (NO
  // fallback). m2.ready CONFIRMS a pending watch (same subId+generation); an
  // m2.reset INVALIDATES the live identity; an m2.patch is correlated against
  // the armed expected + the cycle's watch identity + the onSend activation
  // (pre-SEND rejection). FIRST match wins; a recorded miss is FINAL (a late
  // frame is NEVER reused; an earlier match is NEVER overwritten).
  function handleFramereceived(payload, receivedAt) {
    // REPAIR (final review): after close/error invalidation NO frame is accepted
    // — even one carrying the OLD identity.
    if (state.invalidated) {
      return { matched: false, reason: "socket-invalidated", clock: "host-event" };
    }
    if (!isSafeTimestamp(receivedAt)) {
      return { matched: false, reason: "invalid-or-missing-timestamp", clock: "host-event" };
    }
    const host = { receivedAt, clock: "host-event" };
    const type = peekFrameType(payload);
    if (type === "m2.ready") {
      const ready = parseM2Ready(payload);
      if (ready !== null && state.watch !== null && state.watch.ready !== true
          && ready.subId === state.watch.subId && ready.generation === state.watch.generation) {
        state.watch.ready = true;
        state.watch.watermark = ready.watermark;
      }
      return { matched: false, reason: "ready-frame", ...host };
    }
    if (type === "m2.reset") {
      // REPAIR (final review): reset INVALIDATES the live identity AND the
      // current arm/send (the subscription is gone — an OLD frame must NEVER
      // match afterwards without a fresh arm).
      state.watch = null;
      state.expected = null;
      state.sendAt = { claim: null, release: null };
      state.activated = false;
      return { matched: false, reason: "reset-invalidates-watch", ...host };
    }
    if (type !== "m2.patch") {
      return { matched: false, reason: "non-correlation-frame", ...host };
    }
    if (state.expected === null) {
      // NOT armed — unrelated traffic, NEVER a per-action miss.
      state.unrelatedFrames += 1;
      return { matched: false, reason: "not-armed", ...host };
    }
    const rec = correlatePatchFrame(payload, state.expected, receivedAt);
    if (!rec.matched) {
      // A valid patch with no matching op (or malformed / bad watermark) is
      // UNRELATED traffic — counted for diagnostics ONLY, NEVER a miss.
      state.unrelatedFrames += 1;
      return rec;
    }
    const { action, cycle } = state.expected;
    const slot = slotFor(cycle);
    if (slot === null) { state.unrelatedFrames += 1; return rec; }
    // WATCH-IDENTITY binding: the patch subId/generation MUST equal the cycle's
    // LIVE watch identity (NEVER accepted from the claimed patch alone).
    if (rec.subId !== slot.watchSubId || rec.generation !== slot.watchGeneration) {
      state.unrelatedFrames += 1; // stale / other watch — NOT a per-action miss
      return { matched: false, reason: "stale-or-other-watch", ...host, subId: rec.subId, generation: rec.generation };
    }
    // PRE-SEND rejection: the action must be ACTIVATED (onSend) and the frame
    // must NOT have arrived before the EXACT command send instant.
    const sent = state.sendAt[action];
    if (sent === null || receivedAt < sent) {
      state.unrelatedFrames += 1; // pre-SEND / not activated — NOT a per-action miss
      return { matched: false, reason: "pre-send-or-not-activated", ...host };
    }
    // FIRST match per (action, cycle) WINS. A recorded (timed-out) miss is
    // FINAL — a LATE frame is NEVER accepted/reused; an earlier match is NEVER
    // overwritten.
    const existing = action === "claim" ? slot.claim : slot.release;
    const alreadyMissed = action === "claim" ? slot.claimMiss !== null : slot.releaseMiss !== null;
    if (existing !== null) {
      return { matched: false, reason: "duplicate-after-first-match", ...host, subId: rec.subId, generation: rec.generation };
    }
    if (alreadyMissed) {
      return { matched: false, reason: "late-frame-after-final-miss", ...host, subId: rec.subId, generation: rec.generation };
    }
    slot[action] = rec;
    state.matches += 1;
    resolveWaiters(action, cycle, rec);
    return rec;
  }
  function getMatch(action, cycle) {
    const slot = slotFor(cycle);
    if (slot === null) return null;
    return action === "claim" ? slot.claim : slot.release;
  }
  function getMiss(action, cycle) {
    const slot = slotFor(cycle);
    if (slot === null) return null;
    return action === "claim" ? slot.claimMiss : slot.releaseMiss;
  }
  // BOUNDED wait for a (possibly late) passive frame matching (action, cycle).
  // Resolves with the match immediately if already recorded; otherwise waits up
  // to `timeoutMs` (capped at WAIT_BOUND_MS). On timeout the per-action miss
  // reason is recorded EXPLICITLY and null is returned. A prior cycle's match
  // is NEVER returned (keyed by the EXACT cycle).
  function waitForMatch(action, cycle, timeoutMs) {
    const existing = getMatch(action, cycle);
    if (existing !== null) return Promise.resolve(existing);
    const bound = (typeof timeoutMs === "number" && timeoutMs > 0)
      ? Math.min(timeoutMs, WAIT_BOUND_MS) : WAIT_BOUND_MS;
    return new Promise((resolve) => {
      const w = { action, cycle, resolve, timer: null };
      w.timer = setTimeout(() => {
        const idx = state.waiters.indexOf(w);
        if (idx >= 0) state.waiters.splice(idx, 1);
        const slot = slotFor(cycle);
        if (slot !== null) {
          const reason = "timeout-no-matching-frame";
          if (action === "claim") slot.claimMiss = reason; else slot.releaseMiss = reason;
        }
        resolve(null);
      }, bound);
      state.waiters.push(w);
    });
  }
  function snapshot() {
    const cycles = [];
    for (const [cycle, slot] of state.perCycle) {
      cycles.push({
        cycle,
        watchSubId: slot.watchSubId,
        watchGeneration: slot.watchGeneration,
        claim: slot.claim, release: slot.release,
        claimMiss: slot.claimMiss, releaseMiss: slot.releaseMiss,
      });
    }
    return {
      matches: state.matches, unrelatedFrames: state.unrelatedFrames,
      cycles, // bounded by MAX_CORRELATION_CYCLES
    };
  }
  // REPAIR (final review): FIRST-socket binding + close/error invalidation.
  // bindSocket returns true ONLY for the FIRST socket attached to this
  // correlator; a LATER (different) socket is rejected. invalidateSocket (wired
  // to close/error) clears the identity + arm + activation so NO frame is
  // accepted afterwards — even with the OLD identity.
  function bindSocket(socket) {
    if (state.boundSocket === null) { state.boundSocket = socket; return true; }
    return state.boundSocket === socket;
  }
  function invalidateSocket() {
    state.invalidated = true;
    state.watch = null;
    state.expected = null;
    state.sendAt = { claim: null, release: null };
    state.activated = false;
  }
  function isInvalidated() { return state.invalidated; }
  return {
    arm, onSend, handleFramesent, handleFramereceived, getMatch, getMiss,
    waitForMatch, snapshot, bindSocket, invalidateSocket, isInvalidated,
  };
}

// Thin passive attachment: ws.on('framereceived', ({payload}) => ...). `ws`
// only needs .on(event, listener) (a Playwright WebSocket or a fake emitter).
// Handlers NEVER throw into the event loop (defensive).
export function attachPatchCorrelation(ws, correlator) {
  if (ws === null || ws === undefined || typeof ws.on !== "function") {
    throw new Error("attachPatchCorrelation: ws must expose .on(event, listener)");
  }
  // REPAIR (final review): bind the FIRST attached socket ONLY. A LATER
  // (different) socket's data is NEVER accepted (otherwise all sockets share ONE
  // correlator state and a different ws could supply Ready/patch).
  const bound = typeof correlator.bindSocket === "function" ? correlator.bindSocket(ws) : true;
  ws.on("framereceived", (data) => {
    if (!bound) return; // a LATER socket's frame is REJECTED
    // Capture the HOST time at the ACTUAL Playwright event instant (NEVER a
    // fake / back-filled timestamp); the handler labels it clock:"host-event".
    try { correlator.handleFramereceived(data?.payload, Date.now()); } catch { /* never throw */ }
  });
  // PASSIVELY observe the SAME socket's OUTBOUND m2.watch (framesent) to
  // establish the LIVE subscription identity. The real Date.now() is captured
  // at the ACTUAL event instant (NEVER fabricated in the correlator).
  ws.on("framesent", (data) => {
    if (!bound) return; // a LATER socket's frame is REJECTED
    try { correlator.handleFramesent(data?.payload, Date.now()); } catch { /* never throw */ }
  });
  // REPAIR (final review): close/socketerror INVALIDATES the correlator
  // (telemetry independently fails reconnect; the correlator never re-binds).
  // Playwright's REAL WebSocket error event is 'socketerror' (NOT 'error' —
  // playwright-core/types/types.d.ts:23997). The listener IGNORES the error
  // string argument (NO raw payload / error text retention).
  if (bound && typeof correlator.invalidateSocket === "function") {
    ws.on("close", () => { try { correlator.invalidateSocket(); } catch { /* never throw */ } });
    ws.on("socketerror", () => { try { correlator.invalidateSocket(); } catch { /* never throw */ } });
  }
}

// Context-level passive attachment: context.on('page') -> page.on('websocket')
// -> attachPatchCorrelation(ws, correlator). MUST be registered BEFORE the page
// is opened (so the 'page'/'websocket' events reach the correlator — the same
// ordering attachSocketTelemetry requires). Handlers NEVER throw into the loop.
export function attachPatchCorrelationToContext(context, correlator) {
  if (context === null || context === undefined || typeof context.on !== "function") {
    throw new Error("attachPatchCorrelationToContext: context must expose .on(event, listener)");
  }
  context.on("page", (page) => {
    if (page === null || page === undefined || typeof page.on !== "function") return;
    page.on("websocket", (ws) => {
      // attachPatchCorrelation rejects a non-emitter ws by throwing; NEVER let
      // that propagate into the event loop (a null/malformed ws is a no-op).
      try { attachPatchCorrelation(ws, correlator); } catch { /* never throw */ }
    });
  });
}