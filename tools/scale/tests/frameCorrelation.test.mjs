// tests/frameCorrelation.test.mjs
//
// PURE, FAKE-ONLY tests for harness/frameCorrelation.mjs (item 2: LIVE watch/
// ready identity binding, arm convId, STRICT timestamps with NO fabricated
// fallback, synchronous onSend activation + pre-SEND rejection, first-wins).
// NO Playwright, NO real e2e helpers, NO load.mjs / main.mjs import — injected
// node:events EventEmitter fakes + string/Buffer payloads ONLY. The fakes are
// GENUINE: a framesent m2.watch -> framereceived m2.ready establishes the live
// subscription identity, onSend activates an action, then m2.patch frames are
// correlated. Retains ALL prior cases + adds pre-send / wrong sub / wrong gen /
// unready / missing-bad host clock / replacement / late / wrong conv /
// first-win controls.

import { test } from "node:test";
import assert from "node:assert";
import { EventEmitter } from "node:events";

import {
  parseM2Patch, parseM2Watch, parseM2Ready, validateExpected, findClaimOp,
  correlatePatchFrame, createPatchCorrelator, attachPatchCorrelation,
  attachPatchCorrelationToContext,
} from "../harness/frameCorrelation.mjs";

// ---- wire-frame builders (identity fields strict; window fields irrelevant) --
const SUB = "scale-win-claim";
const GEN = "1";
const watchFrame = (subId = SUB, gen = GEN) =>
  JSON.stringify({ v: 1, type: "m2.watch", subId, generation: gen });
const readyFrame = (subId = SUB, gen = GEN, wm = "0") =>
  JSON.stringify({ v: 1, type: "m2.ready", subId, generation: gen, watermark: wm });
const resetFrame = (subId = SUB, gen = GEN) =>
  JSON.stringify({ v: 1, type: "m2.reset", subId, generation: gen, reason: "x" });
const unwatchFrame = (subId = SUB, gen = GEN) =>
  JSON.stringify({ v: 1, type: "m2.unwatch", subId, generation: gen });
function patchFrame(operations, over = {}) {
  return JSON.stringify({
    v: 1, type: "m2.patch", subId: SUB, generation: GEN, base: "10",
    next: "11", through: "11", stage: "live", operations, ...over,
  });
}
const claimOp = (nodeId, owner, claimRev) => ({ op: "claim", nodeId, owner, claimRev });
const upsertClaimOp = (id, conversation, owner, claimRev) =>
  ({ op: "upsert", node: { id, conversation, claim: { owner, claimRev } } });

const EXPECT_CLAIM = { action: "claim", cycle: 1, nodeId: "n-1", convId: "c-1", owner: "ana", claimRev: "5" };
const EXPECT_RELEASE = { action: "release", cycle: 1, nodeId: "n-1", convId: "c-1", owner: null, claimRev: "6" };

// GENUINE live-watch setup: framesent m2.watch -> framereceived matching
// m2.ready makes the subscription identity READY (the only state arm binds to).
function liveWatch(corr, subId = SUB, gen = GEN) {
  corr.handleFramesent(watchFrame(subId, gen), 1000);
  corr.handleFramereceived(readyFrame(subId, gen, "0"), 1001);
}
// Full genuine setup: live watch + arm + onSend activation. sendAt defaults
// below every test frame's receivedAt so pre-SEND is not triggered accidentally.
function liveCorr(expected = EXPECT_CLAIM, action = "claim", sendAt = 2000) {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  assert.equal(corr.arm(expected), true);
  // REPAIR (final review): onSend now carries the ARMED cycle (action+cycle).
  assert.equal(corr.onSend(action, expected.cycle, sendAt), true);
  return corr;
}

// ---- parse / validate -------------------------------------------------------
test("parseM2Patch: valid frame + exact field set; junk rejected", () => {
  const ok = parseM2Patch(patchFrame([claimOp("n-1", "ana", "5")]));
  assert.notEqual(ok, null);
  assert.equal(ok.through, 11);
  assert.equal(parseM2Patch("{not json"), null);
  assert.equal(parseM2Patch(JSON.stringify({ v: 2, type: "m2.patch" })), null);
  assert.notEqual(parseM2Patch(Buffer.from(patchFrame([claimOp("n-1", "ana", "5")]))), null);
});

test("parseM2Watch / parseM2Ready: identity fields validated strictly", () => {
  assert.deepEqual(parseM2Watch(watchFrame("s-9", "3")), { subId: "s-9", generation: 3 });
  assert.equal(parseM2Watch(readyFrame()), null); // wrong type
  assert.equal(parseM2Watch(JSON.stringify({ v: 1, type: "m2.watch", subId: "s", generation: "junk" })), null);
  assert.equal(parseM2Watch(JSON.stringify({ v: 1, type: "m2.watch", subId: "", generation: "1" })), null); // empty subId
  assert.deepEqual(parseM2Ready(readyFrame("s-9", "2", "7")), { subId: "s-9", generation: 2, watermark: 7 });
  assert.equal(parseM2Ready(watchFrame()), null); // wrong type
  assert.equal(parseM2Ready(JSON.stringify({ v: 1, type: "m2.ready", subId: "s", generation: "1" })), null); // missing watermark
});

test("validateExpected: arm convId REQUIRED; explicit null owner valid; undefined INVALID", () => {
  assert.notEqual(validateExpected(EXPECT_RELEASE), null); // owner:null release
  assert.notEqual(validateExpected(EXPECT_CLAIM), null);   // owner:"ana" claim
  assert.equal(validateExpected({ ...EXPECT_CLAIM, convId: undefined }), null); // convId required
  assert.equal(validateExpected({ ...EXPECT_CLAIM, convId: "" }), null);        // empty convId
  assert.equal(validateExpected({ ...EXPECT_CLAIM, owner: undefined }), null);  // undefined NOT defaulted
  assert.equal(validateExpected({ ...EXPECT_CLAIM, cycle: -1 }), null);
  assert.equal(validateExpected({ ...EXPECT_CLAIM, claimRev: "1junk" }), null);
  assert.equal(validateExpected({ ...EXPECT_CLAIM, action: "reclaim" }), null);
  // action/owner consistency: claim needs a non-null owner, release needs null
  assert.equal(validateExpected({ ...EXPECT_CLAIM, owner: null }), null);
  assert.equal(validateExpected({ ...EXPECT_RELEASE, owner: "ana" }), null);
});

// ---- pure correlatePatchFrame (no watch/send state — patch + op matching) ---
test("fake success: DEDICATED claim op matches (via=claim, host clock)", () => {
  const rec = correlatePatchFrame(patchFrame([claimOp("n-1", "ana", "5")]), EXPECT_CLAIM, 1000);
  assert.equal(rec.matched, true);
  assert.equal(rec.via, "claim");
  assert.equal(rec.action, "claim");
  assert.equal(rec.cycle, 1);
  assert.equal(rec.receivedAt, 1000);
  assert.equal(rec.clock, "host-event");
  assert.equal(rec.through, 11);
});

test("fake success: UPSERT node-claim matches ONLY on the EXACT armed convId", () => {
  assert.equal(correlatePatchFrame(patchFrame([upsertClaimOp("n-1", "c-1", "ana", "5")]), EXPECT_CLAIM, 1000).matched, true);
  // a WRONG conversation NEVER matches (item 2 exact-conv requirement)
  assert.equal(correlatePatchFrame(patchFrame([upsertClaimOp("n-1", "WRONG", "ana", "5")]), EXPECT_CLAIM, 1000).matched, false);
});

test("if BOTH dedicated claim AND upsert in the SAME patch, PREFER dedicated", () => {
  const rec = correlatePatchFrame(
    patchFrame([upsertClaimOp("n-1", "c-1", "ana", "5"), claimOp("n-1", "ana", "5")]),
    EXPECT_CLAIM, 1);
  assert.equal(rec.matched, true);
  assert.equal(rec.via, "claim");
});

test("wrong op / id / owner / rev NEVER matches (release owner:null is exact)", () => {
  assert.equal(correlatePatchFrame(patchFrame([claimOp("n-2", "ana", "5")]), EXPECT_CLAIM, 1).matched, false);
  assert.equal(correlatePatchFrame(patchFrame([claimOp("n-1", "ben", "5")]), EXPECT_CLAIM, 1).matched, false);
  assert.equal(correlatePatchFrame(patchFrame([claimOp("n-1", "ana", "6")]), EXPECT_CLAIM, 1).matched, false);
  assert.equal(correlatePatchFrame(patchFrame([claimOp("n-1", "ana", "6")]), EXPECT_RELEASE, 1).matched, false);
  assert.equal(correlatePatchFrame(patchFrame([{ op: "remove", nodeId: "n-1" }]), EXPECT_CLAIM, 1).matched, false);
});

test("STRICT host clock: a missing/non-safe receivedAt is REJECTED (NO fabricated fallback)", () => {
  const ok = correlatePatchFrame(patchFrame([claimOp("n-1", "ana", "5")]), EXPECT_CLAIM, 12345);
  assert.equal(ok.receivedAt, 12345);
  assert.equal(ok.clock, "host-event");
  // undefined / negative / non-number receivedAt -> explicit reject, never Date.now()
  for (const bad of [undefined, null, -5, 1.5, "1000", NaN, Infinity]) {
    const rec = correlatePatchFrame(patchFrame([claimOp("n-1", "ana", "5")]), EXPECT_CLAIM, bad);
    assert.equal(rec.matched, false, `bad ts ${String(bad)}`);
    assert.equal(rec.reason, "invalid-or-missing-timestamp");
  }
});

test("bad counters: malformed generation/through => malformed-or-non-patch-frame", () => {
  const rec = correlatePatchFrame(patchFrame([claimOp("n-1", "ana", "5")], { generation: "junk" }), EXPECT_CLAIM, 1);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "malformed-or-non-patch-frame");
  const rec2 = correlatePatchFrame(patchFrame([claimOp("n-1", "ana", "5")], { through: "-1" }), EXPECT_CLAIM, 1);
  assert.equal(rec2.reason, "malformed-or-non-patch-frame");
});

test("invalid patch watermark (generation<1 or gappy next!=base+1) rejected", () => {
  const g0 = correlatePatchFrame(patchFrame([claimOp("n-1", "ana", "5")], { generation: "0" }), EXPECT_CLAIM, 1);
  assert.equal(g0.matched, false);
  assert.equal(g0.reason, "invalid-patch-watermark");
  const gappy = correlatePatchFrame(patchFrame([claimOp("n-1", "ana", "5")], { base: "10", next: "13" }), EXPECT_CLAIM, 1);
  assert.equal(gappy.reason, "invalid-patch-watermark");
});

// ---- stateful correlator (genuine watch+ready+send setup) -------------------
test("stale prior cycle: cycle-1 match is NEVER reused for cycle-2; wait times out", async () => {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  corr.arm({ ...EXPECT_CLAIM, cycle: 1 });
  corr.onSend("claim", 1, 100);
  corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 200);
  assert.equal(corr.getMatch("claim", 1).matched, true);
  corr.arm({ ...EXPECT_CLAIM, cycle: 2 });
  corr.onSend("claim", 2, 300);
  assert.equal(corr.getMatch("claim", 2), null); // prior cycle NOT reused
  const m = await corr.waitForMatch("claim", 2, 25);
  assert.equal(m, null);
  assert.equal(corr.getMiss("claim", 2), "timeout-no-matching-frame");
});

test("missing per-action match: waitForMatch timeout records the EXPLICIT miss reason", async () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  const m = await corr.waitForMatch("claim", 1, 25);
  assert.equal(m, null);
  assert.equal(corr.getMiss("claim", 1), "timeout-no-matching-frame");
});

test("unrelated traffic is NOT a per-action miss (counted separately, gate-safe)", () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  corr.handleFramereceived(patchFrame([claimOp("n-999", "ana", "5")]), 3000); // different node
  const snap = corr.snapshot();
  assert.equal(snap.matches, 0);
  assert.equal(snap.unrelatedFrames, 1); // unrelated, NOT a miss
  assert.equal(corr.getMiss("claim", 1), null);
});

test("failure NOT reported success: a non-matching frame leaves getMatch null", () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  corr.handleFramereceived(patchFrame([claimOp("n-1", "ben", "5")]), 3000); // wrong owner
  assert.equal(corr.getMatch("claim", 1), null); // never a fake success
});

test("per-cycle: claim + first RELEASE of the SAME cycle each recorded (one sample each)", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  corr.arm({ ...EXPECT_CLAIM, cycle: 7 });
  corr.onSend("claim", 7, 100);
  corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 200);
  corr.arm({ ...EXPECT_RELEASE, cycle: 7 });
  corr.onSend("release", 7, 300);
  corr.handleFramereceived(patchFrame([upsertClaimOp("n-1", "c-1", null, "6")]), 400);
  const cyc = corr.snapshot().cycles.find((c) => c.cycle === 7);
  assert.equal(cyc.claim.matched, true);
  assert.equal(cyc.release.matched, true);
  assert.equal(cyc.claim.receivedAt, 200);
  assert.equal(cyc.release.receivedAt, 400);
  assert.equal(cyc.claimMiss, null);
  assert.equal(cyc.releaseMiss, null);
  assert.equal(cyc.watchSubId, SUB);
  assert.equal(cyc.watchGeneration, 1);
});

test("waitForMatch resolves immediately when the match already arrived", async () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  const m = await corr.waitForMatch("claim", 1, 5000);
  assert.equal(m.matched, true); // no wait needed
});

test("invalid arm (owner undefined) is rejected => frame is not-armed (never defaulted)", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  const ok = corr.arm({ action: "release", cycle: 1, nodeId: "n-1", convId: "c-1", owner: undefined, claimRev: "6" });
  assert.equal(ok, false); // invalid arm rejected, NOT defaulted to a release
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", null, "6")]), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "not-armed");
});

test("attachPatchCorrelation: fake ws emitter delivers framesent m2.watch AND framereceived", () => {
  const corr = createPatchCorrelator();
  const ws = new EventEmitter();
  attachPatchCorrelation(ws, corr);
  ws.emit("framesent", { payload: watchFrame() });        // genuine watch SENT
  ws.emit("framereceived", { payload: readyFrame() });   // matching ready
  assert.equal(corr.arm(EXPECT_CLAIM), true);
  assert.equal(corr.onSend("claim", 1, 2000), true);
  ws.emit("framereceived", { payload: patchFrame([claimOp("n-1", "ana", "5")]) });
  assert.equal(corr.getMatch("claim", 1).matched, true);
});

test("attachPatchCorrelationToContext: null/malformed ws is a no-op (never throws into the loop)", () => {
  const corr = createPatchCorrelator();
  const context = new EventEmitter();
  attachPatchCorrelationToContext(context, corr);
  const page = new EventEmitter();
  context.emit("page", page);
  assert.doesNotThrow(() => {
    page.emit("websocket", null);   // null ws
    page.emit("websocket", {});     // ws without .on
  });
  assert.equal(typeof corr.snapshot, "function");
});

// ---- item-3 NEW controls ---------------------------------------------------
test("PRE-SEND: a frame received BEFORE the exact commandSentAt is rejected", () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 1500); // 1500 < 2000
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "pre-send-or-not-activated");
  assert.equal(corr.getMatch("claim", 1), null);
});

test("a frame BEFORE onSend activation is rejected (action not activated yet)", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  assert.equal(corr.arm(EXPECT_CLAIM), true);
  // NO onSend -> sendAt.claim is null -> a matching frame is pre-SEND.
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "pre-send-or-not-activated");
});

test("WRONG subId: a patch on a DIFFERENT subscription is rejected (stale-or-other-watch)", () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")], { subId: "other-sub" }), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "stale-or-other-watch");
  assert.equal(corr.getMatch("claim", 1), null);
});

test("WRONG generation: a patch on a DIFFERENT generation is rejected (stale-or-other-watch)", () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")], { generation: "2" }), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "stale-or-other-watch");
  assert.equal(corr.getMatch("claim", 1), null);
});

test("UNREADY: an arm with no READY watch is explicitly rejected (no false success)", () => {
  const corr = createPatchCorrelator();
  corr.handleFramesent(watchFrame(), 1000); // watch SENT, NO ready yet
  assert.equal(corr.arm(EXPECT_CLAIM), false); // not ready -> explicit reject
  corr.handleFramereceived(readyFrame(), 1001); // now ready
  assert.equal(corr.arm(EXPECT_CLAIM), true);
});

test("correlator STRICT clock: a missing/bad receivedAt is rejected (NO fabricated fallback)", () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  for (const bad of [undefined, null, -1, "3000", NaN]) {
    const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), bad);
    assert.equal(rec.matched, false, `bad ts ${String(bad)}`);
    assert.equal(rec.reason, "invalid-or-missing-timestamp");
  }
  const corr2 = createPatchCorrelator();
  assert.equal(corr2.handleFramesent(watchFrame(), undefined).handled, false); // bad sentAt
});

test("REPLACEMENT watch: a higher-generation watch replaces the identity (unready until its ready)", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr); // gen 1 ready
  assert.equal(corr.arm(EXPECT_CLAIM), true); // cycle 1 binds gen 1
  corr.handleFramesent(watchFrame(SUB, "2"), 2000); // NEW watch gen 2 (unready)
  assert.equal(corr.arm({ ...EXPECT_CLAIM, cycle: 2 }), false); // unready -> reject
  corr.handleFramereceived(readyFrame(SUB, "2", "0"), 2001); // gen 2 ready
  assert.equal(corr.arm({ ...EXPECT_CLAIM, cycle: 2 }), true);
  const c2 = corr.snapshot().cycles.find((c) => c.cycle === 2);
  assert.equal(c2.watchGeneration, 2);
  // a STALE gen-1 patch for cycle 2 is rejected (identity is now gen 2)
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")], { generation: "1" }), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "stale-or-other-watch");
});

test("LATE frame after a FINAL miss is NEVER reused (first-wins; a miss is final)", async () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  const m = await corr.waitForMatch("claim", 1, 25); // timeout, no frame
  assert.equal(m, null);
  assert.equal(corr.getMiss("claim", 1), "timeout-no-matching-frame");
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "late-frame-after-final-miss");
  assert.equal(corr.getMatch("claim", 1), null); // still no match
});

test("upsert with a WRONG conversation NEVER matches at the correlator (exact convId)", () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  corr.handleFramereceived(patchFrame([upsertClaimOp("n-1", "WRONG", "ana", "5")]), 3000);
  assert.equal(corr.getMatch("claim", 1), null); // wrong conv -> unrelated, no match
  corr.handleFramereceived(patchFrame([upsertClaimOp("n-1", "c-1", "ana", "5")]), 3100);
  assert.equal(corr.getMatch("claim", 1).matched, true); // correct conv matches
});

test("FIRST match wins; a duplicate after the first is ignored (never overwritten)", () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  const r1 = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  assert.equal(r1.matched, true);
  const r2 = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3100);
  assert.equal(r2.matched, false);
  assert.equal(r2.reason, "duplicate-after-first-match");
  assert.equal(corr.getMatch("claim", 1).receivedAt, 3000); // still the FIRST
});

test("onSend rejects unarmed / wrong action / wrong cycle / bad timestamp / duplicate (NO false activation)", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  // UNARMED: onSend before any arm is explicitly rejected.
  assert.equal(corr.onSend("claim", 1, 2000), false);
  assert.equal(corr.arm(EXPECT_CLAIM), true); // arm cycle 1 claim
  // wrong action (armed = claim)
  assert.equal(corr.onSend("reclaim", 1, 2000), false);
  assert.equal(corr.onSend("release", 1, 2000), false);
  // bad / NON-POSITIVE timestamp
  assert.equal(corr.onSend("claim", 1, undefined), false);
  assert.equal(corr.onSend("claim", 1, -5), false);
  assert.equal(corr.onSend("claim", 1, 1.5), false);
  assert.equal(corr.onSend("claim", 1, 0), false); // zero is NOT positive
  // wrong cycle (armed = cycle 1)
  assert.equal(corr.onSend("claim", 2, 2000), false);
  // VALID activation (arms first — the positive path)
  assert.equal(corr.onSend("claim", 1, 2000), true);
  // DUPLICATE: a SECOND activation for the SAME arm is rejected (single activation)
  assert.equal(corr.onSend("claim", 1, 2100), false);
});

test("m2.reset INVALIDATES the live watch identity (a later arm is rejected)", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  assert.equal(corr.arm(EXPECT_CLAIM), true);
  corr.handleFramereceived(resetFrame(), 2000); // reset -> watch invalidated
  assert.equal(corr.arm({ ...EXPECT_CLAIM, cycle: 2 }), false); // no live ready watch
});

test("snapshot persists cycle-level watchSubId/watchGeneration from the LIVE watch", () => {
  const corr = liveCorr(EXPECT_CLAIM, "claim", 2000);
  corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  const c = corr.snapshot().cycles.find((x) => x.cycle === 1);
  assert.equal(c.watchSubId, SUB);
  assert.equal(c.watchGeneration, 1);
  assert.equal(c.claim.subId, c.watchSubId);           // rec.subId == watchSubId
  assert.equal(c.claim.generation, c.watchGeneration); // rec.generation == watchGeneration
});

// ---- FINAL-REVIEW negative controls (state leakage / invalidation / sockets) --
test("PRIOR-CYCLE send leakage: a new arm RESETS activation (cycle-2 cannot reuse cycle-1's send)", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  assert.equal(corr.arm({ ...EXPECT_CLAIM, cycle: 1 }), true);
  assert.equal(corr.onSend("claim", 1, 1000), true); // cycle-1 activated at t=1000
  // cycle 2 arms -> activation RESET (sendAt cleared)
  assert.equal(corr.arm({ ...EXPECT_CLAIM, cycle: 2 }), true);
  // a cycle-2 claim frame BEFORE its own onSend is NOT accepted via cycle-1's t=1000
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 2000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "pre-send-or-not-activated");
  assert.equal(corr.getMatch("claim", 2), null);
});

test("cross-socket fake events: only the FIRST attached socket is bound; a LATER socket's frames are rejected", () => {
  const corr = createPatchCorrelator();
  const first = new EventEmitter();
  const second = new EventEmitter();
  attachPatchCorrelation(first, corr);   // binds FIRST
  attachPatchCorrelation(second, corr);  // LATER socket -> data REJECTED
  // The LATER socket tries to establish a watch + ready (all ignored).
  second.emit("framesent", { payload: watchFrame() });
  second.emit("framereceived", { payload: readyFrame() });
  assert.equal(corr.arm(EXPECT_CLAIM), false); // no ready watch (second socket ignored)
  // The FIRST socket works normally.
  first.emit("framesent", { payload: watchFrame() });
  first.emit("framereceived", { payload: readyFrame() });
  assert.equal(corr.arm(EXPECT_CLAIM), true);
  assert.equal(corr.onSend("claim", 1, 2000), true);
  first.emit("framereceived", { payload: patchFrame([claimOp("n-1", "ana", "5")]) });
  assert.equal(corr.getMatch("claim", 1).matched, true);
});

test("close/error INVALIDATES the correlator: NO frame accepted afterwards (even the OLD identity)", () => {
  const corr = createPatchCorrelator();
  const ws = new EventEmitter();
  attachPatchCorrelation(ws, corr);
  ws.emit("framesent", { payload: watchFrame() });
  ws.emit("framereceived", { payload: readyFrame() });
  assert.equal(corr.arm(EXPECT_CLAIM), true);
  assert.equal(corr.onSend("claim", 1, 2000), true);
  ws.emit("close"); // invalidate
  assert.equal(corr.isInvalidated(), true);
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "socket-invalidated");
  assert.equal(corr.getMatch("claim", 1), null);
  // arm is also rejected after invalidation
  assert.equal(corr.arm({ ...EXPECT_CLAIM, cycle: 2 }), false);
});

test("socketerror (Playwright's REAL WS error event, NOT 'error') INVALIDATES: old frames rejected, re-arm invalid, NO raw payload retention", () => {
  const corr = createPatchCorrelator();
  const ws = new EventEmitter();
  attachPatchCorrelation(ws, corr);
  ws.emit("framesent", { payload: watchFrame() });
  ws.emit("framereceived", { payload: readyFrame() });
  assert.equal(corr.arm(EXPECT_CLAIM), true);
  assert.equal(corr.onSend("claim", 1, 2000), true);
  // Playwright fires 'socketerror' (types.d.ts:23997) WITH the error STRING —
  // the listener must invalidate but IGNORE / retain NO raw payload.
  const SECRET = "RAW_WS_ERROR_PAYLOAD_MUST_NOT_BE_RETAINED";
  ws.emit("socketerror", SECRET);
  assert.equal(corr.isInvalidated(), true);
  // An OLD frame after the socket error is REJECTED (even the OLD identity).
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "socket-invalidated");
  assert.equal(corr.getMatch("claim", 1), null);
  // Re-arm is INVALID after the socket error.
  assert.equal(corr.arm({ ...EXPECT_CLAIM, cycle: 2 }), false);
  // NO raw payload / error string is retained anywhere in the snapshot.
  assert.ok(!JSON.stringify(corr.snapshot()).includes(SECRET),
    "the raw socketerror payload must NEVER be retained");
});

test("reset INVALIDATES arm/send: an OLD-identity frame WITHOUT re-arm is rejected", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  assert.equal(corr.arm(EXPECT_CLAIM), true);
  assert.equal(corr.onSend("claim", 1, 2000), true);
  corr.handleFramereceived(resetFrame(), 2500); // reset -> invalidate identity+arm+send
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "not-armed"); // expected cleared by reset
  assert.equal(corr.getMatch("claim", 1), null);
});

test("replacement watch INVALIDATES the current arm: an OLD frame WITHOUT re-arm is rejected", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr); // gen 1 ready
  assert.equal(corr.arm(EXPECT_CLAIM), true); // cycle 1 bound to gen 1
  assert.equal(corr.onSend("claim", 1, 2000), true);
  corr.handleFramesent(watchFrame(SUB, "2"), 2500); // REPLACEMENT gen 2 -> invalidate arm+send
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "not-armed"); // expected cleared by replacement
  assert.equal(corr.getMatch("claim", 1), null);
});

test("matching m2.unwatch INVALIDATES the live identity + arm (a later arm is rejected)", () => {
  const corr = createPatchCorrelator();
  liveWatch(corr);
  assert.equal(corr.arm(EXPECT_CLAIM), true);
  assert.equal(corr.onSend("claim", 1, 2000), true);
  corr.handleFramesent(unwatchFrame(), 2500); // matching unwatch -> invalidate
  assert.equal(corr.arm({ ...EXPECT_CLAIM, cycle: 2 }), false); // no live ready watch
  const rec = corr.handleFramereceived(patchFrame([claimOp("n-1", "ana", "5")]), 3000);
  assert.equal(rec.matched, false);
  assert.equal(rec.reason, "not-armed");
});