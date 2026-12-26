// Pure-logic self-tests for the window-equivalence module (no stack touched).
// The frame shape mirrors the ACTUAL production protocol (M2Session.buildParts):
//   [geometry chunk (seq 0) , labels chunk (seq 1) , ... , overscan chunks]
// — seq counts ALL parts; a geometry part is immediately followed by its
// labels overlay (seq = geometry seq + 1); a row's `slot` is its ABSOLUTE page
// index; the geometry part strips claims, labels/overscan carry full records.
// The old vacuous-pass bugs must stay dead: `.every` on an empty array,
// duplicated entities, missing/extra rows and a labels overlay mismatch are
// ALL failures.
import test from "node:test";
import assert from "node:assert/strict";
import {
  canonicalizeWindow, compareDfs, checkBadges, aggregateWindowChecks, overscanRows,
} from "../harness/windowcheck.mjs";

const part = (seq, total, band, nodes, type) => ({
  type: type ?? (seq === 0 ? "m2.opened" : "m2.chunk"),
  seq, total, band, watermark: "42",
  nodes: nodes.map(([slot, id, extra]) => ({
    id, slot,
    conversation: extra?.conv ?? null,
    claim: extra?.claim ?? null,
  })),
});
const geo = (seq, total, nodes) => part(seq, total, "geometry", nodes);
const lab = (seq, total, nodes) => part(seq, total, "labels", nodes, "m2.chunk");
const over = (seq, total, nodes) => part(seq, total, "overscan", nodes, "m2.chunk");

test("canonical slot order: geometry ∪ overscan slots, exact ids in DFS order", () => {
  // One geometry chunk (slots 0-1) + its labels overlay + one overscan part (slot 2).
  const frames = [
    geo(0, 3, [[0, "a"], [1, "b"]]),
    lab(1, 3, [[0, "a"], [1, "b"]]),
    over(2, 3, [[2, "c"]]),
  ];
  const r = canonicalizeWindow(frames);
  assert.equal(r.slotsComplete, true);
  assert.deepEqual(r.ids, ["a", "b", "c"]);
  assert.equal(r.seqOk, true);
  assert.equal(r.total, 3);
});

test("labels overlay: same slots/ids as geometry, claims only on labels/overscan", () => {
  const frames = [
    geo(0, 4, [[0, "a", { conv: "c1" }], [1, "b"]]),
    lab(1, 4, [[0, "a", { conv: "c1", claim: { owner: "ana", claimRev: "2" } }], [1, "b"]]),
    geo(2, 4, [[2, "c"]]),
    lab(3, 4, [[2, "c"]]),
  ];
  const r = canonicalizeWindow(frames);
  assert.deepEqual(r.ids, ["a", "b", "c"]); // labels never duplicate entities
  assert.equal(r.slotsComplete, true);
  assert.deepEqual(r.duplicateIds, []);
  assert.equal(r.geometryClaims, 0);
  // Badge source = labels + overscan records (geometry strips claims):
  assert.deepEqual(r.badgeRows.map((x) => x.id), ["a", "b", "c"]);
  assert.deepEqual(r.badgeRows[0].claim, { owner: "ana", claimRev: "2" });
});

test("overscan slots are disjoint from geometry and still contiguous", () => {
  const frames = [
    geo(0, 2, [[0, "a"], [1, "b"]]),
    lab(1, 2, [[0, "a"], [1, "b"]]),
    over(2, 2, []), // empty overscan part is allowed only if slots stay contiguous
  ];
  // With an empty overscan part the geometry slots 0-1 are still complete:
  const r = canonicalizeWindow(frames);
  assert.equal(r.slotsComplete, true);
  assert.deepEqual(r.ids, ["a", "b"]);
});

test("NEGATIVE: empty frames never pass (the vacuous .every bug)", () => {
  const r = canonicalizeWindow([]);
  assert.equal(r.slotsComplete, false);
  assert.equal(r.seqOk, false);
  assert.equal(canonicalizeWindow(null).slotsComplete, false);
});

test("NEGATIVE: missing part (seq gap) fails", () => {
  const frames = [
    geo(0, 4, [[0, "a"]]),
    lab(2, 4, [[0, "a"]]), // seq 1 missing
    over(3, 4, [[1, "b"]]),
  ];
  const r = canonicalizeWindow(frames);
  assert.equal(r.seqOk, false);
  assert.equal(r.slotsComplete, false);
});

test("NEGATIVE: duplicate frame (same seq twice) fails", () => {
  const frames = [
    geo(0, 2, [[0, "a"]]),
    geo(0, 2, [[0, "a"]]),
  ];
  const r = canonicalizeWindow(frames);
  assert.equal(r.seqOk, false);
  assert.ok(r.duplicateSlots.length > 0);
});

test("NEGATIVE: first frame not Opened / multiple Opened fails", () => {
  const r1 = canonicalizeWindow([
    part(1, 1, "geometry", [[0, "a"]], "m2.chunk"),
  ]);
  assert.equal(r1.seqOk, false);
  const r2 = canonicalizeWindow([
    geo(0, 2, [[0, "a"]]),
    { type: "m2.opened", seq: 1, total: 2, band: "labels", watermark: "1", nodes: [] },
  ]);
  assert.equal(r2.seqOk, false);
});

test("NEGATIVE: inconsistent totals fail", () => {
  const frames = [
    geo(0, 2, [[0, "a"]]),
    lab(1, 3, [[0, "a"]]), // total changed mid-stream
  ];
  const r = canonicalizeWindow(frames);
  assert.equal(r.inconsistentTotal, true);
  assert.equal(r.slotsComplete, false);
});

test("NEGATIVE: a slot hole in geometry ∪ overscan fails", () => {
  const frames = [
    geo(0, 2, [[0, "a"], [2, "c"]]), // slot 1 missing
    lab(1, 2, [[0, "a"], [2, "c"]]),
  ];
  const r = canonicalizeWindow(frames);
  assert.equal(r.slotsComplete, false);
  assert.deepEqual(r.slotMissing, [1]);
});

test("NEGATIVE: a claim on the geometry part is a protocol violation", () => {
  const frames = [
    geo(0, 2, [[0, "a", { claim: { owner: "ana", claimRev: "1" } }]]),
    lab(1, 2, [[0, "a"]]),
  ];
  const r = canonicalizeWindow(frames);
  assert.equal(r.geometryClaims, 1);
  assert.equal(r.slotsComplete, false);
});

test("NEGATIVE: labels overlay mismatch (missing overlay / different ids) fails", () => {
  // Geometry part with NO following labels part:
  const r1 = canonicalizeWindow([geo(0, 1, [[0, "a"]])]);
  assert.ok(r1.labelsMismatch.length > 0);
  assert.equal(r1.slotsComplete, false);
  // Labels part with DIFFERENT ids than its geometry part:
  const r2 = canonicalizeWindow([
    geo(0, 2, [[0, "a"]]),
    lab(1, 2, [[0, "z"]]),
  ]);
  assert.ok(r2.labelsMismatch.length > 0);
  assert.equal(r2.slotsComplete, false);
  // Labels part NOT immediately after its geometry part (wrong seq pairing):
  const r3 = canonicalizeWindow([
    geo(0, 3, [[0, "a"]]),
    over(1, 3, [[1, "b"]]),
    lab(2, 3, [[0, "a"]]),
  ]);
  assert.ok(r3.labelsMismatch.length > 0);
  assert.equal(r3.slotsComplete, false);
});

test("NEGATIVE: overscan slot overlapping geometry fails", () => {
  const frames = [
    geo(0, 2, [[0, "a"]]),
    lab(1, 2, [[0, "a"]]),
    over(2, 2, [[0, "a"]]), // same slot re-sent in overscan
  ];
  const r = canonicalizeWindow(frames);
  assert.ok(r.overscanOverlap.length > 0);
  assert.equal(r.slotsComplete, false);
});

test("overscanRows: exact mirror of M2Records.overscanRows (production formula)", () => {
  // max(0, min(32, floor((500 - (before + after + 1)) / 2)))
  assert.equal(overscanRows(80, 160), 32);
  assert.equal(overscanRows(0, 200), 32);
  assert.equal(overscanRows(10, 15), 32);
  assert.equal(overscanRows(40, 40), 32);
  assert.equal(overscanRows(0, 0), 32); // floor(499/2) = 249 -> min 32
  // The extended read must stay <= 500 rows: the formula collapses to 0:
  assert.equal(overscanRows(249, 249), 0); // floor((500-499)/2) = 0
  assert.equal(overscanRows(250, 249), 0); // floor((500-500)/2) = 0
  assert.equal(overscanRows(300, 300), 0); // negative -> max(0, ...)
  // Integer division (Scala Int truncation): (500-242)/2 = 129 -> min 32:
  assert.equal(overscanRows(120, 121), 32);
  assert.throws(() => overscanRows(-1, 5), /non-negative/);
  assert.throws(() => overscanRows(1.5, 5), /non-negative/);
});

test("compareDfs: exact order, no missing/extra; empty is a failure", () => {
  assert.equal(compareDfs(["a", "b", "c"], ["a", "b", "c"]).ok, true);
  assert.equal(compareDfs(["a", "c", "b"], ["a", "b", "c"]).ok, false); // order
  assert.equal(compareDfs(["a", "b"], ["a", "b", "c"]).ok, false); // missing
  assert.equal(compareDfs(["a", "b", "z"], ["a", "b", "c"]).ok, false); // extra
  const empty = compareDfs([], ["a"]);
  assert.equal(empty.ok, false);
  assert.match(empty.reason, /empty/);
  assert.equal(compareDfs([], []).ok, false); // BOTH empty is still a failure
});

test("checkBadges: wire badge STATE must equal DB-authorized claim state (roots always carry the badge)", () => {
  const db = new Map([
    ["c1", { owner: null, rev: "0" }],          // fresh, never-claimed root
    ["c2", { owner: "ana", rev: "3" }],         // claimed root
    ["c3", { owner: null, rev: "4" }],          // RELEASED/UNOWNED after a claim cycle (rev advanced 0->4)
  ]);
  // PRODUCTION (M2SessionState.toRecord): conversation rows ARE roots and
  // ALWAYS carry the claim STATE badge. An unclaimed root's wire claimRev is
  // the ACTUAL DB revision: "0" for a fresh never-claimed root, the ADVANCED
  // rev (e.g. "4") for a released/unowned root after a claim-release cycle.
  assert.equal(checkBadges([
    { id: "n1", conversation: "c1", claim: { owner: null, claimRev: "0" } },
    { id: "n2", conversation: "c2", claim: { owner: "ana", claimRev: "3" } },
    { id: "n3", conversation: "c3", claim: { owner: null, claimRev: "4" } },
  ], db).ok, true);
  // POSITIVE (regression): a released/unowned root at rev 4 wires
  // {owner:null, claimRev:"4"} and MUST pass (the old hardcoded rev-0 check
  // raised a FALSE POSITIVE here in the 10x phase after the base claim cycle).
  assert.equal(checkBadges([
    { id: "n3", conversation: "c3", claim: { owner: null, claimRev: "4" } },
  ], db).ok, true);
  // Unclaimed in DB but wire badge shows a DIFFERENT owner:
  const bad1 = checkBadges([{ id: "n1", conversation: "c1", claim: { owner: "x", claimRev: "1" } }], db);
  assert.equal(bad1.ok, false);
  // Unclaimed (fresh, rev 0) but wire rev is not "0":
  const bad1b = checkBadges([{ id: "n1", conversation: "c1", claim: { owner: null, claimRev: "5" } }], db);
  assert.equal(bad1b.ok, false);
  // NEGATIVE: released/unowned root at rev 4 but wire claimRev is the stale
  // hardcoded "0" (the old check's expectation) — MUST fail (wire != actual rev):
  const bad1c = checkBadges([{ id: "n3", conversation: "c3", claim: { owner: null, claimRev: "0" } }], db);
  assert.equal(bad1c.ok, false);
  // NEGATIVE: released/unowned root at rev 4 but wire claimRev is "5":
  const bad1d = checkBadges([{ id: "n3", conversation: "c3", claim: { owner: null, claimRev: "5" } }], db);
  assert.equal(bad1d.ok, false);
  // Conversation row WITHOUT a badge (roots always carry the state):
  const badNoBadge = checkBadges([{ id: "n1", conversation: "c1", claim: null }], db);
  assert.equal(badNoBadge.ok, false);
  // Claimed in DB but no wire badge:
  const bad2 = checkBadges([{ id: "n2", conversation: "c2", claim: null }], db);
  assert.equal(bad2.ok, false);
  // Owner/rev mismatch:
  const bad3 = checkBadges([{ id: "n2", conversation: "c2", claim: { owner: "ben", claimRev: "3" } }], db);
  assert.equal(bad3.ok, false);
  // Conversation absent from DB state:
  const bad4 = checkBadges([{ id: "n9", conversation: "cX", claim: null }], db);
  assert.equal(bad4.ok, false);
  // STRICT (genuine source vs SQL): a MISSING wire owner field is NOT an
  // explicit null — it must never be normalized (via ??) into a pass.
  const badMissingOwner = checkBadges([
    { id: "n3", conversation: "c3", claim: { claimRev: "4" } }, // owner field absent
  ], db);
  assert.equal(badMissingOwner.ok, false);
  // STRICT: a wire claimRev that is not a canonical decimal fails even when
  // the DB rev would otherwise match (leading zero, numeric type, missing).
  assert.equal(checkBadges([
    { id: "n1", conversation: "c1", claim: { owner: null, claimRev: "00" } },
  ], db).ok, false);
  assert.equal(checkBadges([
    { id: "n1", conversation: "c1", claim: { owner: null, claimRev: 0 } }, // number, not string
  ], db).ok, false);
  assert.equal(checkBadges([
    { id: "n1", conversation: "c1", claim: { owner: null } }, // claimRev absent
  ], db).ok, false);
  // STRICT: a MISSING / malformed DB owner is a failure — never normalized to
  // "unclaimed at rev 0".
  const dbMissingOwner = new Map([["c1", { rev: "0" }]]); // owner field absent
  assert.equal(checkBadges([
    { id: "n1", conversation: "c1", claim: { owner: null, claimRev: "0" } },
  ], dbMissingOwner).ok, false);
  // STRICT: a malformed (non-canonical) DB revision is a failure.
  const dbBadRev = new Map([["c1", { owner: null, rev: "04" }]]);
  assert.equal(checkBadges([
    { id: "n1", conversation: "c1", claim: { owner: null, claimRev: "04" } },
  ], dbBadRev).ok, false);
  // Claimed DB row but the wire shows owner null (unclaimed) -> mismatch.
  assert.equal(checkBadges([
    { id: "n2", conversation: "c2", claim: { owner: null, claimRev: "3" } },
  ], db).ok, false);
  // Empty rows never pass:
  assert.equal(checkBadges([], db).ok, false);
});

test("aggregateWindowChecks: missing/failed check fails the aggregate", () => {
  assert.equal(aggregateWindowChecks([
    { name: "a", ok: true }, { name: "b", ok: true },
  ]).ok, true);
  assert.equal(aggregateWindowChecks([{ name: "a", ok: true }, null]).ok, false);
  assert.equal(aggregateWindowChecks([{ name: "a", ok: false, detail: "bad" }]).ok, false);
  assert.equal(aggregateWindowChecks([]).ok, false); // empty never passes
});