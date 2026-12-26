// Pure tests for the passive browser WS telemetry (wsTelemetry.mjs).
// NO real Playwright import: the attachment is exercised with a FAKE event
// emitter (node:events EventEmitter), exactly mirroring how the harness wires
// context.on('page') -> page.on('websocket') -> ws.on('close'/'socketerror'/
// 'framesent'). Source pins prove the module stays PASSIVE (no Playwright
// import, no monkey patches); behavioural pins prove the evidence is bounded
// numeric/label only (no URL / payload / token / error string). No stack is
// touched.
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { EventEmitter } from "node:events";
import { createSocketTelemetry, attachSocketTelemetry, parseM2Applied } from "../harness/wsTelemetry.mjs";

const REPO = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");
const WS_SRC = fs.readFileSync(path.join(REPO, "tools/scale/harness/wsTelemetry.mjs"), "utf8");

// Fake Playwright surface (EventEmitter-based; NOT a Playwright import).
class FakePage extends EventEmitter {}
class FakeSocket extends EventEmitter {}
class FakeContext extends EventEmitter {}

function m2AppliedFrame(overrides = {}) {
  return JSON.stringify({
    v: 1, type: "m2.applied", subId: "s1", generation: "1", through: "5", bytes: 100,
    ...overrides,
  });
}

test("source pins: PASSIVE only — no Playwright import, no monkey patches", () => {
  // No real Playwright import (the module works on an INJECTED context).
  assert.doesNotMatch(WS_SRC, /from\s+["']playwright/);
  assert.doesNotMatch(WS_SRC, /require\(\s*["']playwright/);
  // No browser monkey patches / prototype wrapping / init-script injection.
  assert.doesNotMatch(WS_SRC, /WebSocket\.prototype/);
  assert.doesNotMatch(WS_SRC, /globalThis\.WebSocket/);
  assert.doesNotMatch(WS_SRC, /addInitScript/);
  // Passive event subscription only (the exact Playwright surface).
  assert.match(WS_SRC, /context\.on\("page"/);
  assert.match(WS_SRC, /page\.on\("websocket"/);
  assert.match(WS_SRC, /ws\.on\("close"/);
  assert.match(WS_SRC, /ws\.on\("socketerror"/);
  assert.match(WS_SRC, /ws\.on\("framesent"/);
});

test("parseM2Applied: STRICT exact-field-set + version + type validation", () => {
  assert.equal(parseM2Applied(m2AppliedFrame()), 100);
  // Wrong type:
  assert.equal(parseM2Applied(JSON.stringify({ v: 1, type: "m2.watch", subId: "s" })), null);
  // Wrong version:
  assert.equal(parseM2Applied(m2AppliedFrame({ v: 2 })), null);
  // Extra field (exact set violated):
  assert.equal(parseM2Applied(JSON.stringify({
    v: 1, type: "m2.applied", subId: "s", generation: "1", through: "5", bytes: 1, extra: 1,
  })), null);
  // Missing field:
  assert.equal(parseM2Applied(JSON.stringify({
    v: 1, type: "m2.applied", subId: "s", generation: "1", through: "5",
  })), null);
  // Non-canonical generation:
  assert.equal(parseM2Applied(m2AppliedFrame({ generation: "01" })), null);
  assert.equal(parseM2Applied(m2AppliedFrame({ generation: "-1" })), null);
  // Negative / unsafe bytes:
  assert.equal(parseM2Applied(m2AppliedFrame({ bytes: -1 })), null);
  assert.equal(parseM2Applied(m2AppliedFrame({ bytes: Number.MAX_SAFE_INTEGER + 1 })), null);
  // Non-JSON / empty / non-string / array:
  assert.equal(parseM2Applied("not json"), null);
  assert.equal(parseM2Applied(""), null);
  assert.equal(parseM2Applied(null), null);
  assert.equal(parseM2Applied(undefined), null);
  assert.equal(parseM2Applied("[1,2,3]"), null);
  // Buffer payload is decoded; bytes=0 is valid (non-negative):
  assert.equal(parseM2Applied(Buffer.from(m2AppliedFrame(), "utf8")), 100);
  assert.equal(parseM2Applied(m2AppliedFrame({ bytes: 0 })), 0);
});

test("parseM2Applied: subId TYPE + BOUND validation (not mere presence) per the wire grammar", () => {
  // subId must be a non-empty STRING of length <= MaxSubId (64) with NO control
  // characters (< 0x20 or == 0x7f) — mirrors M2Codec bounded(fields,"subId",64).
  // Non-string subId (type violation, NOT mere presence):
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: 123 })), null);
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: null })), null);
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: ["s"] })), null);
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: { toString: () => "s" } })), null);
  // Empty subId:
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: "" })), null);
  // Over-bound subId (> 64 chars) vs at-bound (exactly 64) which is VALID:
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: "s".repeat(65) })), null);
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: "s".repeat(64) })), 100);
  // Control characters inside subId (0x01, 0x7f, 0x09=tab):
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: "s\u0001" })), null);
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: "s\u007f" })), null);
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: "s\t" })), null);
  // A well-formed subId (identifier charset, under bound) passes:
  assert.equal(parseM2Applied(m2AppliedFrame({ subId: "m2:scale-ana-1.2_3" })), 100);
});

test("parseM2Applied: bytes respects the BOUNDED Int range (Int.MaxValue), not just safe-integer", () => {
  // WireCodec.intField requires a JSON integer >= 0 WITHIN Scala's Int range.
  assert.equal(parseM2Applied(m2AppliedFrame({ bytes: 2147483647 })), 2147483647); // Int.MaxValue: valid
  assert.equal(parseM2Applied(m2AppliedFrame({ bytes: 2147483648 })), null); // Int.MaxValue+1: OVER bound
  assert.equal(parseM2Applied(m2AppliedFrame({ bytes: 4294967296 })), null); // 2^32: over bound
  assert.equal(parseM2Applied(m2AppliedFrame({ bytes: 1.5 })), null); // non-integer
  assert.equal(parseM2Applied(m2AppliedFrame({ bytes: "100" })), null); // string, not a number
});

test("attachSocketTelemetry: passive counts via a FAKE emitter (no Playwright)", () => {
  const ctx = new FakeContext();
  const tel = attachSocketTelemetry(ctx, "ana");
  assert.equal(tel.role, "ana");
  const page = new FakePage();
  const ws = new FakeSocket();
  ctx.emit("page", page); // pages=1 + page.on('websocket') wired
  assert.equal(tel.snapshot().pages, 1);
  page.emit("websocket", ws); // opens=1 + ws events wired
  assert.equal(tel.snapshot().opens, 1);
  assert.deepEqual(tel.anomalies("preclock"), []); // clean: exactly one socket
  // framesent: two valid m2.applied + one other frame.
  ws.emit("framesent", { payload: m2AppliedFrame({ bytes: 250 }) });
  ws.emit("framesent", { payload: m2AppliedFrame({ bytes: 50 }) });
  ws.emit("framesent", { payload: JSON.stringify({ v: 1, type: "m2.watch" }) });
  const snap = tel.snapshot();
  assert.equal(snap.m2AppliedCount, 2);
  assert.equal(snap.m2AppliedBytes, 300);
  assert.equal(snap.otherFrames, 1);
  // socketerror counts only (the string is NEVER kept):
  ws.emit("socketerror", "a private error string");
  assert.equal(tel.snapshot().errors, 1);
  assert.ok(tel.anomalies("preclock").some((a) => /1 socket error\(s\) observed/.test(a)));
  assert.ok(!JSON.stringify(tel.snapshot()).includes("a private error string"));
});

test("snapshot is bounded numeric/label only — no URL / payload / token field", () => {
  const ctx = new FakeContext();
  const tel = attachSocketTelemetry(ctx, "ana");
  const page = new FakePage();
  const ws = new FakeSocket();
  ctx.emit("page", page);
  page.emit("websocket", ws);
  ws.emit("framesent", { payload: m2AppliedFrame() });
  const keys = Object.keys(tel.snapshot()).sort();
  assert.deepEqual(keys, [
    "closeCode", "closes", "earlyCloses", "errors", "intentionalCloses",
    "m2AppliedBytes", "m2AppliedCount", "opens", "otherFrames", "pages",
    "role", "teardownStarted",
  ].sort());
  for (const forbidden of ["url", "payload", "token", "headers", "raw", "error"]) {
    assert.ok(!keys.includes(forbidden), `snapshot must not include '${forbidden}'`);
  }
});

test("attachSocketTelemetry: reopen / reconnect / additional navigation / early close are anomalies", () => {
  const ctx = new FakeContext();
  const tel = attachSocketTelemetry(ctx, "ben");
  const p1 = new FakePage();
  const w1 = new FakeSocket();
  ctx.emit("page", p1);
  p1.emit("websocket", w1);
  assert.deepEqual(tel.anomalies("preclock"), []);
  // Second socket on the same page = reopen/reconnect:
  const w2 = new FakeSocket();
  p1.emit("websocket", w2);
  assert.ok(tel.anomalies("preclock").some((a) => /reopened\/reconnected: 2 sockets/.test(a)));
  // Additional page navigation:
  const p2 = new FakePage();
  ctx.emit("page", p2);
  assert.ok(tel.anomalies("preclock").some((a) => /additional page navigation: 2 pages/.test(a)));
  // Early close (before the teardown boundary):
  w1.emit("close");
  const snap = tel.snapshot();
  assert.equal(snap.earlyCloses, 1);
  assert.equal(snap.intentionalCloses, 0);
  assert.ok(tel.anomalies("preclock").some((a) => /early close/.test(a)));
});

test("attachSocketTelemetry: intentional final close is distinguished at the boundary", () => {
  const ctx = new FakeContext();
  const tel = attachSocketTelemetry(ctx, "ana");
  const page = new FakePage();
  const ws = new FakeSocket();
  ctx.emit("page", page);
  page.emit("websocket", ws);
  tel.startTeardown(); // the ACTUAL boundary
  ws.emit("close"); // intentional (teardown started)
  const snap = tel.snapshot();
  assert.equal(snap.closes, 1);
  assert.equal(snap.intentionalCloses, 1);
  assert.equal(snap.earlyCloses, 0);
  // Close code is honestly "unavailable" (Playwright exposes no code) — NOT a failure.
  assert.equal(snap.closeCode, "unavailable");
  // A single intentional close at the boundary is NOT an anomaly:
  assert.deepEqual(tel.anomalies("preteardown"), []);
});

test("attachSocketTelemetry: MISSING socket telemetry fails closed", () => {
  const ctx = new FakeContext();
  const tel = attachSocketTelemetry(ctx, "ana");
  // No page / socket ever emitted:
  assert.ok(tel.anomalies("preclock").some((a) => /MISSING socket telemetry \(0 sockets/.test(a)));
});

test("attachSocketTelemetry: defensive against malformed event payloads (never throws)", () => {
  const ctx = new FakeContext();
  const tel = attachSocketTelemetry(ctx, "ana");
  const page = new FakePage();
  const ws = new FakeSocket();
  ctx.emit("page", page);
  page.emit("websocket", ws);
  // framesent with junk / missing / null / absent payload — other, never throws:
  ws.emit("framesent", {});
  ws.emit("framesent", { payload: null });
  ws.emit("framesent", { payload: "{bad json" });
  ws.emit("framesent"); // no data at all
  assert.equal(tel.snapshot().m2AppliedCount, 0);
  assert.ok(tel.snapshot().otherFrames >= 1);
  // close / socketerror with no args:
  ws.emit("close");
  ws.emit("socketerror");
  assert.equal(tel.snapshot().errors, 1);
  assert.equal(tel.snapshot().earlyCloses, 1);
});

test("attachSocketTelemetry: rejects a context that does not expose .on", () => {
  assert.throws(() => attachSocketTelemetry({}, "ana"), /must expose \.on/);
  assert.throws(() => attachSocketTelemetry(null, "ana"), /must expose \.on/);
  assert.throws(() => attachSocketTelemetry(undefined, "ben"), /must expose \.on/);
});

test("createSocketTelemetry: standalone pure tracker (no context needed)", () => {
  const tel = createSocketTelemetry("rae");
  assert.equal(tel.role, "rae");
  tel.recordPage();
  tel.recordOpen();
  tel.recordFrameSent(m2AppliedFrame({ bytes: 7 }));
  assert.equal(tel.m2Applied.count, 1);
  assert.equal(tel.m2Applied.bytes, 7);
  assert.deepEqual(tel.anomalies("preclock"), []);
});