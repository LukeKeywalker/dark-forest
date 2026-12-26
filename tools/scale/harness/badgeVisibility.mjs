// badgeVisibility.mjs — PASSIVE, fail-closed VISIBLE claim-badge verifier (candidate for F).
//
// Grant [M2-B round-2 correction]. STATIC scratch candidate ONLY (target/verification/
// m2-B-badge-1201/round2/candidate/); F owns integration into tools/scale/harness/.
//
// PURPOSE
//   The existing scale observer timestamps the CONTENT-CHANGE moment of the badge
//   (data-claim-rev / data-claim-owner). It does NOT prove the badge was actually
//   VISIBLE. This module verifies the observed claim/release is on the VISIBLE
//   progressive badge — not M1 fallback, not hidden / off-screen / occluded, not
//   revision-only — with an exact node + conversation identity and exact owner / revision text.
//
// DESIGN (lean, read-only, passive)
//   * in-page MutationObserver (subtree + childList + attributes + CHARACTERDATA),
//     armed BEFORE the command; first content match wins; snapshots ts (Date.now),
//     mono (performance.now), identity + per-span visibility facts.
//   * READ-ONLY: querySelector / getAttribute / hasAttribute / textContent /
//     getClientRects / getBoundingClientRect / getComputedStyle / isConnected /
//     elementFromPoint ONLY. NO page forcing, NO navigation, NO DOM writes, NO
//     timing relaxation, NO credentials, NO monkeypatch, NO server mutation.
//   * The pure verdict (checkBadgeVisibility) is the single source of truth and is
//     host-testable; the in-page observer mirrors only the CONTENT-MATCH gate.
//
// EXACT DOM (browser/src/main/scala/darkforest/browser/ForestApp.scala)
//   surface : #forest[data-m2="active"]  [data-region="progressive"][data-phase="live"]  .band-list
//   row     : [data-m2-id="<nodeId>"][data-node="<convId>"]   (ForestApp.scala:489; depth-0 roots
//             carry the CANONICAL conversation id on data-node). UNIQUE — no fallback.
//   badge   : div.claim-badge > span[data-claim-rev] (attr + text = rev decimal)
//                              + span[data-claim-owner] (attr = owner | "" ; text =
//             "— owned by <owner>" | "— free", em-dash U+2014).  ForestApp.scala:564.
//   The M1 badge (claimBadge, ForestApp.scala:775) lives in .node-list — a MISMATCHED
//   surface; this module never matches it.
//
// spec    = { nodeId, convId, kind: "claim"|"release", owner: string|null, rev }
//   claim   -> owner = the actor (non-empty string);  release -> owner EXPLICITLY null.
//   rev     = REQUIRED canonical non-negative safe-integer (number or decimal string);
//             bool / whitespace / exponent / sign / unsafe / leading zeros are rejected.
// opts    = { armAtMs, commandSentAt, timeoutMs?, pollMs? }
//   armAtMs + commandSentAt are REQUIRED safe numbers; 0 <= arm <= send <= ts and ts > 0
//   are enforced on every SUCCESS (absent / malformed / non-comparable values fail closed).
// verdict = { ok, reason, ts, mono, latencyMs?, evidence? }  — latencyMs = ts - commandSentAt
//   captured at the exact visible match; evidence is BOUNDED identity only.

const DEFAULT_TIMEOUT_MS = 15000; // keep <= the scale harness's original 15s deadline
const DEFAULT_POLL_MS = 25; // host poll of the page-captured snapshot (ts itself is event-driven)

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

// Exact badge text (em-dash U+2014), trimmed — must match ForestApp.m2ClaimBadge.
const OWNED_PREFIX = "\u2014 owned by "; // "— owned by "
const FREE_TEXT = "\u2014 free"; // "— free"

// STRICT rev: canonical decimal or safe integer >= 0. Rejects boolean, whitespace,
// exponent, signs, unsafe integers, and leading zeros (only "0" itself is allowed).
// Returns the numeric rev, or null when invalid.
function parseStrictRev(rev) {
  if (typeof rev === "boolean") return null;
  if (typeof rev === "number") return Number.isSafeInteger(rev) && rev >= 0 ? rev : null;
  if (typeof rev === "string" && /^(0|[1-9][0-9]*)$/.test(rev)) {
    const n = Number(rev);
    return Number.isSafeInteger(n) && n >= 0 ? n : null;
  }
  return null;
}

// Strict spec validation (throws — used by the imperative host API).
function validateSpec(spec) {
  if (!spec || typeof spec !== "object") throw new TypeError("badgeVisibility: spec object required");
  if (typeof spec.nodeId !== "string" || spec.nodeId === "") throw new TypeError("badgeVisibility: spec.nodeId (non-empty string) required");
  if (typeof spec.convId !== "string" || spec.convId === "") throw new TypeError("badgeVisibility: spec.convId (non-empty string) required");
  if (spec.kind !== "claim" && spec.kind !== "release") throw new TypeError("badgeVisibility: spec.kind must be 'claim' or 'release'");
  if (spec.kind === "claim") {
    if (typeof spec.owner !== "string" || spec.owner === "") throw new TypeError("badgeVisibility: claim spec.owner (non-empty string) required");
  } else if (spec.owner !== null) {
    throw new TypeError("badgeVisibility: release spec.owner must be explicitly null (not undefined/string)");
  }
  if (spec.rev !== undefined && spec.rev !== null && parseStrictRev(spec.rev) === null) {
    throw new TypeError("badgeVisibility: spec.rev must be a canonical non-negative safe-integer decimal (no bool/whitespace/exponent/sign/leading zeros)");
  }
}

// BOUNDED identity evidence only (never the DOM, never unbounded payloads).
function identityEvidence(spec) {
  return {
    nodeId: spec.nodeId,
    convId: spec.convId,
    kind: spec.kind,
    owner: spec.owner === undefined ? null : spec.owner,
    rev: spec.rev === undefined || spec.rev === null ? null : Number(spec.rev),
  };
}

// PURE verdict — single source of truth (host-testable). Fail-closed, precise reason.
export function checkBadgeVisibility(snapshot, spec, opts = {}) {
  const fail = (reason, extra) => Object.assign({ ok: false, reason, ts: null, mono: null }, extra);

  // 1. Strict spec.
  if (!spec || typeof spec !== "object") return fail("invalid spec: object required");
  if (typeof spec.nodeId !== "string" || spec.nodeId === "") return fail("invalid spec.nodeId");
  if (typeof spec.convId !== "string" || spec.convId === "") return fail("invalid spec.convId");
  if (spec.kind !== "claim" && spec.kind !== "release") return fail("invalid spec.kind (claim|release)");
  if (spec.kind === "claim" && (typeof spec.owner !== "string" || spec.owner === "")) return fail("invalid claim spec.owner (non-empty string)");
  if (spec.kind === "release" && spec.owner !== null) return fail("release spec.owner must be explicitly null (not undefined/string)");
  const revNum = parseStrictRev(spec.rev);
  if (revNum === null) return fail("invalid spec.rev (canonical non-negative safe-integer decimal required; absent/malformed rejected)");
  const revStr = String(revNum);

  // 2. Absent / malformed snapshot.
  if (snapshot === null || snapshot === undefined) return fail("absent: badge never observed");
  if (typeof snapshot !== "object") return fail("invalid snapshot");

  // 3. Preexisting target at arm must FAIL; the flag must be EXPLICITLY false (missing fails closed).
  if (snapshot.preexisting === true) return fail("preexisting target at arm (stale badge)", { evidence: identityEvidence(spec) });
  if (snapshot.preexisting !== false) return fail("preexisting flag missing (fail closed)", { evidence: identityEvidence(spec) });

  // 4. Timestamps: ts, armAtMs AND commandSentAt are ALL required safe numbers on every
  //    SUCCESS. Ordering 0 <= armAtMs <= commandSentAt <= ts, ts strictly positive.
  //    Absent / malformed / non-comparable values are rejected (fail closed) — never masked.
  const ts = snapshot.ts;
  const mono = snapshot.mono;
  const monoOut = typeof mono === "number" && Number.isFinite(mono) ? mono : null;
  if (typeof ts !== "number" || !Number.isFinite(ts) || ts <= 0) return fail("invalid timestamp (positive finite number required)", { mono: monoOut });
  const arm = opts.armAtMs;
  if (typeof arm !== "number" || !Number.isFinite(arm) || arm < 0) return fail("invalid/absent armAtMs (finite number >= 0 required)", { ts });
  const sent = opts.commandSentAt;
  if (typeof sent !== "number" || !Number.isFinite(sent) || sent < arm) return fail("invalid/absent commandSentAt (finite number >= armAtMs required)", { ts });
  if (ts < sent) return fail("early: ts before commandSentAt (observation predates the command)", { ts });

  // 5. Surface must be the progressive LIVE band-list (mismatched surface fails).
  if (snapshot.surfaceOk !== true) {
    return fail("mismatched surface: not under #forest[data-m2=active] [data-region=progressive][data-phase=live] .band-list", { ts });
  }

  // 6. UNIQUE row with EXACT data-m2-id + data-node (no generic fallback).
  if (snapshot.rowCount !== 1) {
    return fail(snapshot.rowCount === 0
      ? "row not found under surface (exact data-m2-id + data-node)"
      : "ambiguous: multiple rows match the identity", { ts });
  }
  if (snapshot.found !== true) return fail("row not found", { ts });
  if (snapshot.rowConnected !== true) return fail("row not connected", { ts });
  // Snapshot must carry the identity it OBSERVED (bounded) and it must MATCH the spec —
  // this rejects a relabeled / stale-observer snapshot, not just a spec echo.
  const ident = snapshot.identity;
  if (!ident || typeof ident !== "object") return fail("snapshot identity missing (fail closed)", { ts });
  if (ident.m2id !== spec.nodeId || ident.node !== spec.convId) return fail("identity mismatch: snapshot observed a different node/conversation (stale observer / relabeled snapshot)", { ts });

  // 7. Content: exact rev attr + ACTUAL displayed revision; exact owner attr + trimmed text.
  const c = snapshot.content || {};
  if (c.revPresent !== true || c.revAttr !== revStr) return fail("rev attribute missing or mismatched", { ts });
  if (typeof c.revText !== "string") return fail("rev text non-string (invalid)", { ts });
  if (c.revText.trim() !== revStr) return fail("displayed revision mismatched (actual text)", { ts });
  if (c.ownerPresent !== true) return fail("owner attribute missing", { ts });
  if (typeof c.ownerText !== "string") return fail("owner text non-string (invalid)", { ts });
  const ownerText = c.ownerText.trim();
  if (spec.kind === "claim") {
    if (c.ownerAttr !== spec.owner) return fail("owner attribute mismatched (claim)", { ts });
    if (ownerText !== OWNED_PREFIX + spec.owner) return fail(`owner text mismatched (claim): expected '${OWNED_PREFIX + spec.owner}'`, { ts });
  } else {
    if (c.ownerAttr !== "") return fail("owner attribute must be the empty string for release (not null/missing)", { ts });
    if (ownerText !== FREE_TEXT) return fail(`owner text mismatched (release): expected '${FREE_TEXT}' (explicit free)`, { ts });
  }

  // 8. Visibility — rev span and owner span checked SEPARATELY.
  for (const [name, v] of [["rev", snapshot.revVis], ["owner", snapshot.ownerVis]]) {
    if (!v || typeof v !== "object") return fail(`${name} visibility facts missing`, { ts });
    if (v.connected !== true) return fail(`${name} element not connected`, { ts });
    if (v.rendered !== true) return fail(`${name} element not rendered (display:none / no boxes)`, { ts });
    if (v.visibilityOk !== true) return fail(`${name} element hidden (visibility)`, { ts });
    if (v.opacityHidden === true) return fail(`${name} element or an ancestor has opacity:0`, { ts });
    if (v.opacityHidden !== false) return fail(`${name} opacityHidden flag missing (fail closed)`, { ts });
    if (v.occluded === true) return fail(`${name} element occluded (center hit not contained)`, { ts });
    if (v.occluded !== false) return fail(`${name} occluded flag missing (fail closed)`, { ts });
    if (v.onScreen !== true) return fail(`${name} element off-screen (outside viewport)`, { ts });
  }

  // 9. Visible — capture the latency at the EXACT visible match; bounded identity evidence.
  return { ok: true, reason: "visible", ts, mono: monoOut, latencyMs: ts - sent, evidence: identityEvidence(spec) };
}
// ---------------------------------------------------------------------------
// In-page observer — SELF-CONTAINED (serialized into the page by page.evaluate;
// references NO module-scope identifiers). Read-only + passive.
// ---------------------------------------------------------------------------
export function inPageObserveBadge(spec) {
  // Disconnect any PREVIOUS observer and clear any stale snapshot FIRST, so a new arm
  // can never be late-replaced by an old observation (stale-observer defense).
  if (typeof window !== "undefined") {
    const prevObs = window.__dfBadgeVisObserver;
    if (prevObs && typeof prevObs.disconnect === "function") { try { prevObs.disconnect(); } catch (e) { /* already gone */ } }
    window.__dfBadgeVisObserver = null;
    window.__dfBadgeVisSnapshot = null;
  }

  const OWNED_PREFIX = "\u2014 owned by "; // "— owned by "
  const FREE_TEXT = "\u2014 free"; // "— free"
  const nodeId = spec.nodeId;
  const convId = spec.convId;
  const kind = spec.kind;
  const owner = spec.owner;

  function findBandList() {
    const forest = document.querySelector("#forest[data-m2='active']");
    if (!forest) return null;
    const region = forest.querySelector("[data-region='progressive'][data-phase='live']");
    if (!region) return null;
    return region.querySelector(".band-list");
  }

  function findRows(bandList) {
    const all = bandList.querySelectorAll("[data-m2-id]");
    const out = [];
    for (let i = 0; i < all.length; i += 1) {
      const r = all[i];
      if (r.getAttribute("data-m2-id") === nodeId && r.getAttribute("data-node") === convId) out.push(r);
    }
    return out;
  }

  function visFacts(el) {
    const empty = { connected: false, rendered: false, visibilityOk: false, opacityHidden: true, occluded: true, onScreen: false };
    if (!el || typeof el.getClientRects !== "function") return empty;
    const connected = el.isConnected === true;
    const rects = el.getClientRects();
    const cs = getComputedStyle(el);
    const rendered = rects.length > 0 && cs.display !== "none";
    const visibilityOk = cs.visibility !== "hidden" && cs.visibility !== "collapse";
    const r = el.getBoundingClientRect();
    const w = window.innerWidth;
    const h = window.innerHeight;
    const onScreen = r.width > 0 && r.height > 0 && r.bottom > 0 && r.top < h && r.right > 0 && r.left < w;
    let occluded = true;
    const cx = r.left + r.width / 2;
    const cy = r.top + r.height / 2;
    if (cx >= 0 && cy >= 0 && cx < w && cy < h && typeof document.elementFromPoint === "function") {
      const hit = document.elementFromPoint(cx, cy);
      occluded = !(hit && (hit === el || el.contains(hit)));
    }
    let opacityHidden = false;
    let n = el;
    while (n && n.nodeType === 1) {
      if (getComputedStyle(n).opacity === "0") { opacityHidden = true; break; }
      n = n.parentElement;
    }
    return { connected, rendered, visibilityOk, opacityHidden, occluded, onScreen };
  }

  function scan() {
    const bandList = findBandList();
    if (!bandList) return { surfaceOk: false, found: false, rowCount: 0, rowConnected: false, identity: null, content: null, revVis: null, ownerVis: null };
    const rows = findRows(bandList);
    const rowCount = rows.length;
    if (rowCount !== 1) return { surfaceOk: true, found: false, rowCount, rowConnected: false, identity: null, content: null, revVis: null, ownerVis: null };
    const row = rows[0];
    const badge = row.querySelector(".claim-badge");
    const revSpan = badge ? badge.querySelector("[data-claim-rev]") : null;
    const ownerSpan = badge ? badge.querySelector("[data-claim-owner]") : null;
    const revPresent = !!(revSpan && revSpan.hasAttribute("data-claim-rev"));
    const ownerPresent = !!(ownerSpan && ownerSpan.hasAttribute("data-claim-owner"));
    const content = {
      revPresent,
      revAttr: revPresent ? revSpan.getAttribute("data-claim-rev") : null,
      revText: revSpan ? revSpan.textContent : null,
      ownerPresent,
      ownerAttr: ownerPresent ? ownerSpan.getAttribute("data-claim-owner") : null,
      ownerText: ownerSpan ? ownerSpan.textContent : null,
    };
    return {
      surfaceOk: true, found: true, rowCount, rowConnected: row.isConnected === true,
      identity: { m2id: row.getAttribute("data-m2-id"), node: row.getAttribute("data-node") },
      content, revVis: visFacts(revSpan), ownerVis: visFacts(ownerSpan),
    };
  }

  function ownerMatches(c) {
    if (!c) return false;
    if (kind === "claim") return c.ownerPresent === true && c.ownerAttr === owner;
    return c.ownerPresent === true && c.ownerAttr === "" && (c.ownerText || "").trim() === FREE_TEXT;
  }

  // ARM: a preexisting target must FAIL — never pre-accept a stale badge.
  const initial = scan();
  if (ownerMatches(initial.content)) {
    window.__dfBadgeVisSnapshot = Object.assign({ preexisting: true, ts: Date.now(), mono: performance.now() }, initial);
    return { armed: false, preexisting: true };
  }

  window.__dfBadgeVisSnapshot = null;
  let done = false;
  const obs = new MutationObserver(() => {
    if (done) return;
    const s = scan();
    if (ownerMatches(s.content)) {
      done = true;
      obs.disconnect();
      window.__dfBadgeVisObserver = null;
      window.__dfBadgeVisSnapshot = Object.assign({ preexisting: false, ts: Date.now(), mono: performance.now() }, s);
    }
  });
  obs.observe(document.body, {
    subtree: true,
    childList: true,
    attributes: true,
    characterData: true, // rev / owner text are child.text bindings
    attributeFilter: ["data-claim-rev", "data-claim-owner", "data-node", "data-m2-id", "class", "style", "hidden"],
  });
  window.__dfBadgeVisObserver = obs;
  return { armed: true, preexisting: false };
}

// ---------------------------------------------------------------------------
// Host API (playwright-style `page`).
// ---------------------------------------------------------------------------
export async function armBadgeVisibility(page, spec, opts = {}) {
  if (!page || typeof page.evaluate !== "function") throw new TypeError("badgeVisibility: a playwright-style `page` is required");
  validateSpec(spec);
  const armAtMs = Date.now();
  const res = await page.evaluate(inPageObserveBadge, {
    nodeId: spec.nodeId,
    convId: spec.convId,
    kind: spec.kind,
    owner: spec.owner,
  });
  const r = res || {};
  return {
    armAtMs,
    armed: r.armed === true,
    preexisting: r.preexisting === true,
    timeoutMs: opts.timeoutMs === undefined ? DEFAULT_TIMEOUT_MS : opts.timeoutMs,
    dispose() { return disposeBadgeVisibility(page); },
  };
}

export async function readBadgeVisibility(page) {
  if (!page || typeof page.evaluate !== "function") throw new TypeError("badgeVisibility: a playwright-style `page` is required");
  return await page.evaluate(() => (typeof window.__dfBadgeVisSnapshot === "undefined" ? null : window.__dfBadgeVisSnapshot));
}

export async function disposeBadgeVisibility(page) {
  if (!page || typeof page.evaluate !== "function") return; // safe no-op
  await page.evaluate(() => {
    const obs = window.__dfBadgeVisObserver;
    if (obs && typeof obs.disconnect === "function") { try { obs.disconnect(); } catch (e) { /* already gone */ } }
    window.__dfBadgeVisObserver = null;
    window.__dfBadgeVisSnapshot = null;
  });
}

export async function awaitBadgeVisibility(page, spec, opts = {}) {
  if (!page || typeof page.evaluate !== "function") throw new TypeError("badgeVisibility: a playwright-style `page` is required");
  validateSpec(spec);
  const timeoutMs = opts.timeoutMs === undefined ? DEFAULT_TIMEOUT_MS : opts.timeoutMs;
  const pollMs = opts.pollMs === undefined ? DEFAULT_POLL_MS : opts.pollMs;
  const deadline = Date.now() + timeoutMs;
  let snap = await readBadgeVisibility(page);
  while ((snap === null || snap === undefined) && Date.now() < deadline) {
    await sleep(pollMs);
    snap = await readBadgeVisibility(page);
  }
  return checkBadgeVisibility(snap, spec, opts);
}

export { DEFAULT_TIMEOUT_MS, DEFAULT_POLL_MS };
