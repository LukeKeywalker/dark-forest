// badgeVisibility.test.mjs — negative-fake tests for the VISIBLE claim-badge candidate.
// node:test + node:assert/strict (matches tools/scale/tests conventions). NO real browser,
// NO real DOM — the in-page observer is exercised against a minimal FAKE DOM, and the host
// API against a FAKE playwright-style page. Executed under the exclusive OFFLINE MOCK
// authorization (pinned Node v24.22.3): node --check + node --test; F re-runs on integration.
import test from "node:test";
import assert from "node:assert/strict";
import {
  checkBadgeVisibility,
  inPageObserveBadge,
  armBadgeVisibility,
  readBadgeVisibility,
  awaitBadgeVisibility,
  disposeBadgeVisibility,
  DEFAULT_TIMEOUT_MS,
} from "../harness/badgeVisibility.mjs";

const ARM_AT = 900;
const SENT_AT = 950;
const OWNED = "\u2014 owned by ana"; // "— owned by ana"
const FREE = "\u2014 free"; // "— free"

const goodVis = () => ({ connected: true, rendered: true, visibilityOk: true, opacityHidden: false, occluded: false, onScreen: true });

// Build a snapshot; patch top-level, content, or per-span visibility facts.
function snap({ content = {}, revVis = {}, ownerVis = {}, ...rest } = {}) {
  return {
    preexisting: false, ts: 1000, mono: 500,
    surfaceOk: true, found: true, rowCount: 1, rowConnected: true,
    identity: { m2id: "node-1", node: "conv-1" },
    content: { revPresent: true, revAttr: "7", revText: "7", ownerPresent: true, ownerAttr: "ana", ownerText: OWNED, ...content },
    revVis: { ...goodVis(), ...revVis },
    ownerVis: { ...goodVis(), ...ownerVis },
    ...rest,
  };
}
const claimSpec = (rev = 7, owner = "ana") => ({ nodeId: "node-1", convId: "conv-1", kind: "claim", owner, rev });
const releaseSpec = (rev = 8) => ({ nodeId: "node-1", convId: "conv-1", kind: "release", owner: null, rev });
const opts = (over = {}) => ({ armAtMs: ARM_AT, commandSentAt: SENT_AT, ...over });

// ============================== POSITIVE SANITY ==============================
test("valid VISIBLE claim passes with bounded evidence + latency at the visible match", () => {
  const v = checkBadgeVisibility(snap(), claimSpec(), opts());
  assert.equal(v.ok, true);
  assert.equal(v.ts, 1000);
  assert.equal(v.latencyMs, 50); // ts (1000) - commandSentAt (950)
  assert.deepEqual(v.evidence, { nodeId: "node-1", convId: "conv-1", kind: "claim", owner: "ana", rev: 7 });
});

test("valid VISIBLE release passes (explicit free)", () => {
  const s = snap({ content: { revAttr: "8", revText: "8", ownerAttr: "", ownerText: FREE } });
  const v = checkBadgeVisibility(s, releaseSpec(), opts());
  assert.equal(v.ok, true);
});

// ============================== NEGATIVE: absent =============================
test("ABSENT (null / undefined snapshot) fails, ts reported null (never 0)", () => {
  const a = checkBadgeVisibility(null, claimSpec(), opts());
  assert.equal(a.ok, false);
  assert.match(a.reason, /absent/);
  assert.equal(a.ts, null);
  const b = checkBadgeVisibility(undefined, claimSpec(), opts());
  assert.equal(b.ok, false);
  assert.equal(b.ts, null);
});

// ============================== NEGATIVE: timestamp ==========================
test("INVALID ts (NaN / negative / zero / string / missing) fails, reported null (no zero-that-passes)", () => {
  for (const bad of [NaN, -5, 0, "1000", undefined]) {
    const v = checkBadgeVisibility(snap({ ts: bad }), claimSpec(), opts());
    assert.equal(v.ok, false, `ts=${String(bad)} should fail`);
    assert.match(v.reason, /invalid timestamp/);
    assert.equal(v.ts, null);
  }
});

test("ordering 0<=arm<=send: commandSentAt < armAtMs is non-comparable => fail", () => {
  const v = checkBadgeVisibility(snap(), claimSpec(), { armAtMs: 950, commandSentAt: 900 });
  assert.equal(v.ok, false);
  assert.match(v.reason, /commandSentAt/);
});

test("EARLY ts < commandSentAt fails even when ts >= armAtMs (per-action commandSentAt)", () => {
  // ts between armAtMs (900) and commandSentAt (950): armed before, but predates the send.
  const v = checkBadgeVisibility(snap({ ts: 920 }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /early.*commandSentAt/);
});

test("boundary: ts == commandSentAt / arm==send==ts are NOT early (inclusive)", () => {
  // ts exactly at commandSentAt (the earliest valid observation):
  const b = checkBadgeVisibility(snap({ ts: SENT_AT }), claimSpec(), { armAtMs: ARM_AT, commandSentAt: SENT_AT });
  assert.equal(b.ok, true, b.reason);
  // full equality arm == send == ts (ts > 0, all ordering inclusive):
  const c = checkBadgeVisibility(snap({ ts: ARM_AT }), claimSpec(), { armAtMs: ARM_AT, commandSentAt: ARM_AT });
  assert.equal(c.ok, true, c.reason);
});

test("armAtMs / commandSentAt are REQUIRED: absent / malformed / non-comparable fail closed", () => {
  const a = checkBadgeVisibility(snap(), claimSpec(), { armAtMs: ARM_AT }); // commandSentAt absent
  assert.equal(a.ok, false);
  assert.match(a.reason, /commandSentAt/);
  const b = checkBadgeVisibility(snap(), claimSpec(), { commandSentAt: SENT_AT }); // armAtMs absent
  assert.equal(b.ok, false);
  assert.match(b.reason, /armAtMs/);
  const c = checkBadgeVisibility(snap(), claimSpec(), {}); // both absent
  assert.equal(c.ok, false);
  assert.match(c.reason, /armAtMs/);
  const e = checkBadgeVisibility(snap(), claimSpec(), { armAtMs: "900", commandSentAt: SENT_AT }); // malformed
  assert.equal(e.ok, false);
  assert.match(e.reason, /armAtMs/);
});

// ============================== NEGATIVE: preexisting ========================
test("PREEXISTING target at arm fails (stale badge is never a fresh observation)", () => {
  const v = checkBadgeVisibility(snap({ preexisting: true }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /preexisting/);
});

// ============================== NEGATIVE: surface ============================
test("MISMATCHED surface (not the live progressive band-list) fails", () => {
  const v = checkBadgeVisibility(snap({ surfaceOk: false }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /mismatched surface/);
});

// ============================== NEGATIVE: row identity =======================
test("row NOT found (wrong node/conv => zero exact matches) fails", () => {
  const v = checkBadgeVisibility(snap({ found: false, rowCount: 0 }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /row not found/);
});

test("AMBIGUOUS (multiple rows match the identity) fails", () => {
  const v = checkBadgeVisibility(snap({ rowCount: 2 }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /ambiguous/);
});

test("row not connected fails", () => {
  const v = checkBadgeVisibility(snap({ rowConnected: false }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /row not connected/);
});

// ============================== NEGATIVE: rev content ========================
test("rev attribute missing fails", () => {
  const v = checkBadgeVisibility(snap({ content: { revPresent: false, revAttr: null, revText: "" } }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /rev attribute missing/);
});

test("rev attribute mismatch fails (exact attr required)", () => {
  const v = checkBadgeVisibility(snap({ content: { revAttr: "6" } }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /rev attribute missing or mismatched/);
});

test("displayed revision text mismatch fails (actual text, not just attr)", () => {
  const v = checkBadgeVisibility(snap({ content: { revText: "6" } }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /displayed revision mismatched/);
});

// ============================== NEGATIVE: owner content ======================
test("CLAIM owner attribute missing fails", () => {
  const v = checkBadgeVisibility(snap({ content: { ownerPresent: false, ownerAttr: null, ownerText: "" } }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /owner attribute missing/);
});

test("CLAIM owner attribute mismatch fails (exact owner, not contains)", () => {
  const v = checkBadgeVisibility(snap({ content: { ownerAttr: "ben", ownerText: "\u2014 owned by ben" } }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /owner attribute mismatched/);
});

test("CLAIM owner text must be EXACT '— owned by <owner>' (substring/suffix rejected)", () => {
  for (const badText of ["owned by ana", "\u2014 owned by ana2", "\u2014 free", "", "\u2014 owned by  ana"]) {
    const v = checkBadgeVisibility(snap({ content: { ownerText: badText } }), claimSpec(), opts());
    assert.equal(v.ok, false, `ownerText=${JSON.stringify(badText)} should fail`);
    assert.match(v.reason, /owner text mismatched \(claim\)/);
  }
});

test("RELEASE owner attribute must be '' (null/missing/owner-set all fail)", () => {
  const missing = checkBadgeVisibility(snap({ content: { ownerPresent: false, ownerAttr: null, ownerText: FREE } }), releaseSpec(7), opts());
  assert.equal(missing.ok, false);
  assert.match(missing.reason, /owner attribute missing/);
  const set = checkBadgeVisibility(snap({ content: { ownerAttr: "ana", ownerText: FREE } }), releaseSpec(7), opts());
  assert.equal(set.ok, false);
  assert.match(set.reason, /empty string for release/);
});

test("RELEASE text must be EXACT '— free' (explicit free, not owned/no-text)", () => {
  for (const badText of ["owned by ana", "\u2014 owned by ana", "", "\u2014  free", "\u2014FREE"]) {
    const v = checkBadgeVisibility(
      snap({ content: { revAttr: "8", revText: "8", ownerAttr: "", ownerText: badText } }),
      releaseSpec(), opts());
    assert.equal(v.ok, false, `ownerText=${JSON.stringify(badText)} should fail`);
    assert.match(v.reason, /owner text mismatched \(release\)/);
  }
});

// ============================== NEGATIVE: visibility =========================
test("rev span visibility failures are precise and separate from owner span", () => {
  const cases = [
    [{ connected: false }, /rev element not connected/],
    [{ rendered: false }, /rev element not rendered/],
    [{ visibilityOk: false }, /rev element hidden/],
    [{ opacityHidden: true }, /rev element or an ancestor has opacity:0/],
    [{ occluded: true }, /rev element occluded/],
    [{ onScreen: false }, /rev element off-screen/],
  ];
  for (const [patch, re] of cases) {
    const v = checkBadgeVisibility(snap({ revVis: patch }), claimSpec(), opts());
    assert.equal(v.ok, false, JSON.stringify(patch));
    assert.match(v.reason, re);
  }
});

test("owner span visibility failures are checked SEPARATELY (rev may be fine)", () => {
  const cases = [
    [{ connected: false }, /owner element not connected/],
    [{ rendered: false }, /owner element not rendered/],
    [{ visibilityOk: false }, /owner element hidden/],
    [{ opacityHidden: true }, /owner element or an ancestor has opacity:0/],
    [{ occluded: true }, /owner element occluded/],
    [{ onScreen: false }, /owner element off-screen/],
  ];
  for (const [patch, re] of cases) {
    const v = checkBadgeVisibility(snap({ ownerVis: patch }), claimSpec(), opts());
    assert.equal(v.ok, false, JSON.stringify(patch));
    assert.match(v.reason, re);
  }
});

test("rev checked BEFORE owner: rev failure reported first when both bad", () => {
  const v = checkBadgeVisibility(snap({ revVis: { occluded: true }, ownerVis: { occluded: true } }), claimSpec(), opts());
  assert.equal(v.ok, false);
  assert.match(v.reason, /^rev element occluded/);
});

// ============================== NEGATIVE: spec ===============================
test("invalid specs fail closed", () => {
  const bad = [
    [null, /invalid spec/],
    [{ nodeId: "", convId: "c", kind: "claim", owner: "ana", rev: 7 }, /invalid spec.nodeId/],
    [{ nodeId: "n", convId: "", kind: "claim", owner: "ana", rev: 7 }, /invalid spec.convId/],
    [{ nodeId: "n", convId: "c", kind: "foo", owner: "ana", rev: 7 }, /invalid spec.kind/],
    [{ nodeId: "n", convId: "c", kind: "claim", owner: "", rev: 7 }, /invalid claim spec.owner/],
    [{ nodeId: "n", convId: "c", kind: "release", owner: "ana", rev: 7 }, /release spec.owner must be/],
    [{ nodeId: "n", convId: "c", kind: "release", owner: undefined, rev: 7 }, /release spec.owner must be/],
    [{ nodeId: "n", convId: "c", kind: "claim", owner: "ana", rev: -1 }, /invalid spec\.rev/],
    [{ nodeId: "n", convId: "c", kind: "claim", owner: "ana", rev: 1.5 }, /invalid spec\.rev/],
  ];
  for (const [spec, re] of bad) {
    const v = checkBadgeVisibility(snap(), spec, opts());
    assert.equal(v.ok, false, JSON.stringify(spec));
    assert.match(v.reason, re);
  }
});

test("spec.rev is STRICT: bool/whitespace/exponent/sign/unsafe/leading-zero/absent rejected", () => {
  const bad = [
    true, false,                          // boolean
    " 7", "7 ", "7 7",                    // whitespace
    "1e3", "7.0", "0x7",                  // exponent / decimal / hex
    "+7", "-7",                           // signs
    2 ** 53, "9007199254740993",          // unsafe integers
    "05", "007", "-0",                    // leading zeros / signed zero
    undefined, null, {}, [],              // absent / non-primitive
  ];
  for (const rev of bad) {
    const spec = { nodeId: "node-1", convId: "conv-1", kind: "claim", owner: "ana", rev };
    const v = checkBadgeVisibility(snap(), spec, opts());
    assert.equal(v.ok, false, `rev=${String(rev)} should fail`);
    assert.match(v.reason, /invalid spec\.rev/);
  }
  // valid canonical revs pass (number or decimal string):
  for (const rev of [0, 7, "0", "7", "123456"]) {
    const spec = { nodeId: "node-1", convId: "conv-1", kind: "claim", owner: "ana", rev };
    const r = String(Number(rev));
    const v = checkBadgeVisibility(snap({ content: { revAttr: r, revText: r } }), spec, opts());
    assert.equal(v.ok, true, `rev=${String(rev)} should pass: ${v.reason}`);
  }
});

test("snapshot identity must MATCH the spec (stale observer / relabeled snapshot rejected)", () => {
  const a = checkBadgeVisibility(snap({ identity: { m2id: "node-OTHER", node: "conv-1" } }), claimSpec(), opts());
  assert.equal(a.ok, false);
  assert.match(a.reason, /identity mismatch/);
  const b = checkBadgeVisibility(snap({ identity: { m2id: "node-1", node: "conv-OTHER" } }), claimSpec(), opts());
  assert.equal(b.ok, false);
  assert.match(b.reason, /identity mismatch/);
  const c = checkBadgeVisibility(snap({ identity: undefined }), claimSpec(), opts());
  assert.equal(c.ok, false);
  assert.match(c.reason, /identity missing/);
  const d = checkBadgeVisibility(snap({ identity: "node-1" }), claimSpec(), opts());
  assert.equal(d.ok, false);
  assert.match(d.reason, /identity missing/);
});

test("non-string rev/owner text is invalid (fail closed, not coerced)", () => {
  const a = checkBadgeVisibility(snap({ content: { revText: 7 } }), claimSpec(), opts());
  assert.equal(a.ok, false);
  assert.match(a.reason, /rev text non-string/);
  const b = checkBadgeVisibility(snap({ content: { ownerText: null } }), claimSpec(), opts());
  assert.equal(b.ok, false);
  assert.match(b.reason, /owner text non-string/);
  const c = checkBadgeVisibility(snap({ content: { revText: undefined } }), claimSpec(), opts());
  assert.equal(c.ok, false);
  assert.match(c.reason, /rev text non-string/);
});

test("preexisting / opacityHidden / occluded flags must be EXPLICITLY false (missing fails closed)", () => {
  const a = checkBadgeVisibility(snap({ preexisting: undefined }), claimSpec(), opts());
  assert.equal(a.ok, false);
  assert.match(a.reason, /preexisting flag missing/);
  const b = checkBadgeVisibility(snap({ revVis: { opacityHidden: undefined } }), claimSpec(), opts());
  assert.equal(b.ok, false);
  assert.match(b.reason, /opacityHidden flag missing/);
  const c = checkBadgeVisibility(snap({ ownerVis: { occluded: undefined } }), claimSpec(), opts());
  assert.equal(c.ok, false);
  assert.match(c.reason, /occluded flag missing/);
});

test("default await timeout is capped at the original 15000ms scale deadline", () => {
  assert.equal(DEFAULT_TIMEOUT_MS, 15000);
  assert.ok(DEFAULT_TIMEOUT_MS <= 15000, `DEFAULT_TIMEOUT_MS=${DEFAULT_TIMEOUT_MS}`);
});
// ======================= MINIMAL FAKE DOM (no browser) =======================
// Supports ONLY the read-only APIs the in-page observer uses.
class FakeEl {
  constructor(attrs = {}, opts = {}) {
    this._attrs = new Map(Object.entries(attrs).map(([k, v]) => [k, String(v)]));
    this._id = opts.id || null;
    this._cls = opts.cls ? opts.cls.split(/\s+/) : [];
    this.children = [];
    this.parentElement = null;
    this.nodeType = 1;
    this._text = opts.text !== undefined ? opts.text : "";
    this.isConnected = opts.connected !== false;
    this._rects = opts.rects || [];
    this._style = Object.assign({ display: "block", visibility: "visible", opacity: "1" }, opts.style || {});
  }
  getAttribute(n) { return this._attrs.has(n) ? this._attrs.get(n) : null; }
  hasAttribute(n) { return this._attrs.has(n); }
  setAttribute(n, v) { this._attrs.set(n, String(v)); }
  get textContent() { return this._text; }
  set textContent(v) { this._text = String(v); }
  getClientRects() { return this._rects; }
  getBoundingClientRect() { return this._rects[0] || { top: 0, left: 0, width: 0, height: 0, right: 0, bottom: 0 }; }
  querySelector(sel) { return queryAll(this, sel)[0] || null; }
  querySelectorAll(sel) { return queryAll(this, sel); }
  contains(other) { let n = other; while (n) { if (n === this) return true; n = n.parentElement; } return false; }
  appendChild(c) { c.parentElement = this; this.children.push(c); return c; }
}

// Mini compound-selector matcher: #id / .class / [attr] / [attr='val'] (descendant traversal
// is done by the observer's nested querySelector calls, so no combinators appear here).
function parseCompound(sel) {
  const preds = [];
  const re = /(#[\w-]+)|(\.[\w-]+)|(\[[^\]]+\])/g;
  let m;
  while ((m = re.exec(sel)) !== null) {
    const tok = m[0];
    if (tok.startsWith("#")) { const id = tok.slice(1); preds.push((el) => el._id === id); }
    else if (tok.startsWith(".")) { const cls = tok.slice(1); preds.push((el) => el._cls.includes(cls)); }
    else {
      const inner = tok.slice(1, -1);
      const eq = inner.indexOf("=");
      if (eq === -1) preds.push((el) => el.hasAttribute(inner));
      else {
        const name = inner.slice(0, eq);
        const val = inner.slice(eq + 1).replace(/^['"]|['"]$/g, "");
        preds.push((el) => el.getAttribute(name) === val);
      }
    }
  }
  return preds;
}
function queryAll(root, sel) {
  const preds = parseCompound(sel);
  const out = [];
  const walk = (el) => { for (const c of el.children) { if (preds.every((p) => p(c))) out.push(c); walk(c); } };
  walk(root);
  return out;
}

// Build forest[data-m2] > region[progressive][phase] > band-list > row > claim-badge > spans.
function buildDom(o = {}) {
  const {
    nodeId = "node-1", convId = "conv-1", revAttr = "7", revText = "7",
    ownerAttr = "ana", ownerText = OWNED, phase = "live", m2 = "active", inBandList = true,
  } = o;
  const root = new FakeEl();
  const forest = new FakeEl({ "data-m2": m2 }, { id: "forest" });
  root.appendChild(forest);
  const region = new FakeEl({ "data-region": "progressive", "data-phase": phase });
  forest.appendChild(region);
  const bandList = new FakeEl({}, { cls: "band-list" });
  region.appendChild(bandList);
  const row = new FakeEl({ "data-m2-id": nodeId, "data-node": convId });
  if (inBandList) bandList.appendChild(row);
  const badge = new FakeEl({}, { cls: "claim-badge" });
  row.appendChild(badge);
  const revSpan = new FakeEl({ "data-claim-rev": revAttr }, { text: revText, rects: [{ top: 100, left: 0, width: 50, height: 20, right: 50, bottom: 120 }] });
  badge.appendChild(revSpan);
  const ownerSpan = new FakeEl({ "data-claim-owner": ownerAttr }, { text: ownerText, rects: [{ top: 100, left: 60, width: 120, height: 20, right: 180, bottom: 120 }] });
  badge.appendChild(ownerSpan);
  return { root, forest, region, bandList, row, badge, revSpan, ownerSpan };
}

// Install fake globals for the duration of fn; restore afterwards (tests are sequential).
function withFakeDom(dom, fn) {
  const saved = {
    document: globalThis.document, window: globalThis.window,
    getComputedStyle: globalThis.getComputedStyle, MutationObserver: globalThis.MutationObserver,
  };
  const doc = {
    body: dom.root,
    _forceHit: undefined,
    querySelector(sel) { return queryAll(dom.root, sel)[0] || null; },
    elementFromPoint(x, y) {
      if (doc._forceHit !== undefined) return doc._forceHit;
      let found = null;
      const walk = (el) => {
        for (const c of el.children) {
          const r = c._rects[0];
          if (r && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) found = c;
          walk(c);
        }
      };
      walk(dom.root);
      return found;
    },
  };
  const win = { innerWidth: 800, innerHeight: 600 };
  class FakeMO {
    constructor(cb) { this.cb = cb; this.disconnected = false; FakeMO.last = this; }
    observe(t, opts) { this.target = t; this.opts = opts; }
    disconnect() { this.disconnected = true; }
    trigger() { if (!this.disconnected) this.cb([]); }
  }
  globalThis.document = doc;
  globalThis.window = win;
  globalThis.getComputedStyle = (el) => el._style;
  globalThis.MutationObserver = FakeMO;
  try { return fn({ doc, win, FakeMO }); } finally {
    globalThis.document = saved.document;
    globalThis.window = saved.window;
    globalThis.getComputedStyle = saved.getComputedStyle;
    globalThis.MutationObserver = saved.MutationObserver;
  }
}

const armClaim = { nodeId: "node-1", convId: "conv-1", kind: "claim", owner: "ana" };
const armRelease = { nodeId: "node-1", convId: "conv-1", kind: "release", owner: null };

test("FAKE DOM round-trip: claim becomes visible => ok verdict (observer -> snapshot -> pure verdict)", () => {
  const dom = buildDom({ ownerAttr: "ben", ownerText: "\u2014 owned by ben" });
  withFakeDom(dom, () => {
    const res = inPageObserveBadge(armClaim); // initially ben => not preexisting
    assert.equal(res.armed, true);
    assert.equal(res.preexisting, false);
    assert.equal(globalThis.window.__dfBadgeVisSnapshot, null);
    dom.ownerSpan.setAttribute("data-claim-owner", "ana");
    dom.ownerSpan.textContent = OWNED;
    globalThis.MutationObserver.last.trigger();
    const snapshot = globalThis.window.__dfBadgeVisSnapshot;
    assert.ok(snapshot, "snapshot captured");
    assert.equal(snapshot.preexisting, false);
    const v = checkBadgeVisibility(snapshot, claimSpec(7, "ana"), opts());
    assert.equal(v.ok, true, v.reason);
  });
});

test("FAKE DOM: preexisting target at arm => preexisting flag, verdict fails", () => {
  const dom = buildDom({ ownerAttr: "ana", ownerText: OWNED }); // already ana
  withFakeDom(dom, () => {
    const res = inPageObserveBadge(armClaim);
    assert.equal(res.armed, false);
    assert.equal(res.preexisting, true);
    const v = checkBadgeVisibility(globalThis.window.__dfBadgeVisSnapshot, claimSpec(7, "ana"), opts());
    assert.equal(v.ok, false);
    assert.match(v.reason, /preexisting/);
  });
});

test("FAKE DOM: wrong conversation id => no exact match, never captured", () => {
  const dom = buildDom({ convId: "conv-OTHER" });
  withFakeDom(dom, () => {
    const res = inPageObserveBadge(armClaim); // spec conv-1, row conv-OTHER
    assert.equal(res.preexisting, false);
    assert.equal(res.armed, true);
    globalThis.MutationObserver.last.trigger();
    assert.equal(globalThis.window.__dfBadgeVisSnapshot, null);
  });
});

test("FAKE DOM: occluded rev span => occluded verdict (center hit not contained)", () => {
  const dom = buildDom({ ownerAttr: "ben", ownerText: "\u2014 owned by ben" });
  withFakeDom(dom, ({ doc }) => {
    doc._forceHit = new FakeEl(); // an overlay on top => every center hit is foreign
    inPageObserveBadge(armClaim);
    dom.ownerSpan.setAttribute("data-claim-owner", "ana");
    dom.ownerSpan.textContent = OWNED;
    globalThis.MutationObserver.last.trigger();
    const snapshot = globalThis.window.__dfBadgeVisSnapshot;
    assert.ok(snapshot);
    assert.equal(snapshot.revVis.occluded, true);
    const v = checkBadgeVisibility(snapshot, claimSpec(7, "ana"), opts());
    assert.equal(v.ok, false);
    assert.match(v.reason, /rev element occluded/);
  });
});

test("FAKE DOM: characterData text-only update (release explicit-free) triggers capture", () => {
  const dom = buildDom({ ownerAttr: "", ownerText: "\u2014 owned by ana", revAttr: "8", revText: "8" });
  withFakeDom(dom, () => {
    const res = inPageObserveBadge(armRelease); // attr '' but text not yet '— free' => not preexisting
    assert.equal(res.preexisting, false);
    dom.ownerSpan.textContent = FREE; // characterData change ONLY
    globalThis.MutationObserver.last.trigger();
    const snapshot = globalThis.window.__dfBadgeVisSnapshot;
    assert.ok(snapshot, "characterData change captured");
    const v = checkBadgeVisibility(snapshot, releaseSpec(8), opts());
    assert.equal(v.ok, true, v.reason);
  });
});

test("FAKE DOM: observer watches characterData + attributes + childList + subtree", () => {
  const dom = buildDom({ ownerAttr: "ben", ownerText: "\u2014 owned by ben" });
  withFakeDom(dom, () => {
    inPageObserveBadge(armClaim);
    const obs = globalThis.MutationObserver.last;
    assert.equal(obs.opts.characterData, true);
    assert.equal(obs.opts.attributes, true);
    assert.equal(obs.opts.childList, true);
    assert.equal(obs.opts.subtree, true);
    assert.ok(obs.opts.attributeFilter.includes("data-claim-owner"));
    assert.ok(obs.opts.attributeFilter.includes("data-claim-rev"));
  });
});

test("FAKE DOM: mismatched surface (M1 fallback / phase not live) => surfaceOk false", () => {
  // phase 'snapshot' => [data-phase=live] does not match.
  const dom = buildDom({ phase: "snapshot" });
  withFakeDom(dom, () => {
    inPageObserveBadge(armClaim);
    // no capture path exercised here; verify the surface scan directly via a manual trigger
    dom.ownerSpan.setAttribute("data-claim-owner", "ana");
    dom.ownerSpan.textContent = OWNED;
    globalThis.MutationObserver.last.trigger();
    // band-list not found under a non-live region => never captured.
    assert.equal(globalThis.window.__dfBadgeVisSnapshot, null);
  });
});

test("round-trip: snapshot survives JSON serialization (page.evaluate boundary)", () => {
  const dom = buildDom({ ownerAttr: "ben", ownerText: "\u2014 owned by ben" });
  withFakeDom(dom, () => {
    inPageObserveBadge(armClaim);
    dom.ownerSpan.setAttribute("data-claim-owner", "ana");
    dom.ownerSpan.textContent = OWNED;
    globalThis.MutationObserver.last.trigger();
    const round = JSON.parse(JSON.stringify(globalThis.window.__dfBadgeVisSnapshot));
    const v = checkBadgeVisibility(round, claimSpec(7, "ana"), opts());
    assert.equal(v.ok, true, v.reason);
  });
});

// ======================= HOST API against a FAKE page =======================
function fakePage({ snapshot = null, armResult = { armed: true, preexisting: false } } = {}) {
  const calls = [];
  return {
    calls,
    async evaluate(fn, arg) {
      calls.push({ name: fn.name || "anonymous", hasArg: arg !== undefined });
      if (fn.name === "inPageObserveBadge") return armResult;
      return snapshot; // read / dispose
    },
  };
}

test("armBadgeVisibility rejects a non-page / non-spec / bad spec (fail closed, no silent arm)", async () => {
  await assert.rejects(() => armBadgeVisibility(null, claimSpec()), /playwright-style `page`/);
  await assert.rejects(() => armBadgeVisibility(fakePage(), null), /spec object required/);
  await assert.rejects(() => armBadgeVisibility(fakePage(), { nodeId: "", convId: "c", kind: "claim", owner: "ana" }), /spec.nodeId/);
});

test("armBadgeVisibility returns a handle (armAtMs, armed, timeoutMs, dispose) and passes the spec", async () => {
  const page = fakePage();
  const h = await armBadgeVisibility(page, claimSpec(7, "ana"), { timeoutMs: 1234 });
  assert.equal(typeof h.armAtMs, "number");
  assert.equal(h.armed, true);
  assert.equal(h.preexisting, false);
  assert.equal(h.timeoutMs, 1234);
  assert.equal(typeof h.dispose, "function");
  assert.ok(page.calls.some((c) => c.name === "inPageObserveBadge" && c.hasArg), "spec passed to the page");
  await h.dispose();
});

test("readBadgeVisibility returns the page snapshot (null when never observed)", async () => {
  assert.deepEqual(await readBadgeVisibility(fakePage({ snapshot: snap() })), snap());
  assert.equal(await readBadgeVisibility(fakePage({ snapshot: null })), null);
});

test("awaitBadgeVisibility: observed visible claim => ok verdict", async () => {
  const v = await awaitBadgeVisibility(fakePage({ snapshot: snap() }), claimSpec(7, "ana"),
    { timeoutMs: 200, pollMs: 10, armAtMs: ARM_AT, commandSentAt: SENT_AT });
  assert.equal(v.ok, true, v.reason);
});

test("awaitBadgeVisibility: never observed => absent (bounded poll, no hang)", async () => {
  const v = await awaitBadgeVisibility(fakePage({ snapshot: null }), claimSpec(),
    { timeoutMs: 120, pollMs: 10, armAtMs: ARM_AT, commandSentAt: SENT_AT });
  assert.equal(v.ok, false);
  assert.match(v.reason, /absent/);
  assert.equal(v.ts, null);
});

test("disposeBadgeVisibility is a safe no-op on a non-page and evaluates on a real fake", async () => {
  await disposeBadgeVisibility(null); // no throw
  const page = fakePage();
  await disposeBadgeVisibility(page);
  assert.ok(page.calls.length >= 1, "dispose issued a page evaluate");
});
