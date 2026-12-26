// DarkForest scale harness — PURE window-equivalence logic (no I/O).
//
// The server delivers a window as staged snapshot parts (M2Session.buildParts):
// each GEOMETRY chunk (≤128 nodes/part, labels STRIPPED) is IMMEDIATELY
// followed by a LABELS part carrying the SAME slots with the full records
// (claim badges); the remaining surrounding rows arrive as OVERSCAN parts
// (full records, disjoint slots). `total` is the number of PARTS (seq 0..total-1,
// each exactly once, seq 0 = m2.opened); a row's `slot` is its ABSOLUTE page
// index (stable DFS order over the EXTENDED read: before+overscan .. after+overscan).
// Entity identity therefore comes from the geometry ∪ overscan slots; the labels
// part must overlay the geometry slots 1:1 (no duplicated entities).
//
// Every check here is exact: `.every` over an EMPTY array must NOT pass (the
// old vacuous-pass bug), duplicates and ordering mismatches are failures, and
// a missing/extra row in the requested range fails. Exercised by
// tools/scale/tests/windowcheck.test.mjs.

import { MAX_WINDOW_READ_ROWS, MAX_OVERSCAN_ROWS } from "./config.mjs";

/**
 * Overscan prefetch depth per side — EXACT mirror of
 * M2Records.overscanRows (server/.../M2SessionState.scala):
 *   max(0, min(MaxOverscanRows, (MaxWindowReadRows - (before + after + 1)) / 2))
 * Integer division (Scala Int truncation == Math.floor for non-negative inputs).
 * The server-contract test pins this formula against the Scala source.
 */
export function overscanRows(before, after) {
  if (!Number.isInteger(before) || before < 0 || !Number.isInteger(after) || after < 0) {
    throw new Error("overscanRows: before/after must be non-negative integers");
  }
  return Math.max(0, Math.min(MAX_OVERSCAN_ROWS,
    Math.floor((MAX_WINDOW_READ_ROWS - (before + after + 1)) / 2)));
}

/**
 * Canonicalize the entities of one watch generation from the server frames.
 * Returns { ids, slotsComplete, slotMissing, slotExtra, duplicateSlots,
 *           duplicateIds, seqOk, seqGaps, total, inconsistentTotal,
 *           bandMissing, geometryClaims, labelsMismatch, overscanOverlap,
 *           badgeRows }.
 * `frames` are the parsed m2.opened/m2.chunk frames of ONE generation, in
 * arrival order (seq must be 0..total-1, each exactly once).
 * `badgeRows`: the full records that may carry claim badges — the LABELS part
 * (overlaying geometry) plus the OVERSCAN parts (the geometry part strips
 * claims, so it can never be the badge source).
 */
export function canonicalizeWindow(frames) {
  const out = {
    ids: [], slotsComplete: false, slotMissing: [], slotExtra: [],
    duplicateSlots: [], duplicateIds: [], seqOk: true,
    total: null, inconsistentTotal: false, bandMissing: false,
    geometryClaims: 0, labelsMismatch: [], overscanOverlap: [],
    badgeRows: [],
  };
  if (!Array.isArray(frames) || frames.length === 0) {
    out.seqOk = false; // no frames at all is a failure, never a vacuous pass
    return out;
  }
  const seenSeq = new Set();
  const geoSlotToId = new Map(); // absolute slot -> id (geometry part; claims stripped)
  const overSlotToId = new Map(); // absolute slot -> id (overscan parts; disjoint)
  const idsSeen = new Set();
  let firstIsOpened = false;
  let openedSeen = 0;
  let lastSeq = -1;
  let seqGaps = 0;
  // Pairing state: a geometry part must be IMMEDIATELY followed by a labels
  // part with the SAME seq pairing (M2Session.buildParts interleaves them) and
  // the SAME slot->id mapping; overscan parts come after all geometry/labels.
  let pendingGeo = null; // { seq, slots: Map } awaiting its labels overlay
  let sawOverscan = false;
  for (const f of frames) {
    const t = String(f.type ?? "");
    if (t !== "m2.opened" && t !== "m2.chunk") { out.bandMissing = true; continue; }
    const seq = Number(f.seq);
    const total = Number(f.total);
    if (!Number.isFinite(seq) || seq < 0 || !Number.isFinite(total) || total <= 0) {
      out.seqOk = false;
      continue;
    }
    if (out.total === null) out.total = total;
    else if (out.total !== total) out.inconsistentTotal = true;
    if (seenSeq.has(seq)) { out.duplicateSlots.push(seq); out.seqOk = false; continue; }
    seenSeq.add(seq);
    // Strictly ascending seq with no gaps: seq must be lastSeq + 1.
    if (seq !== lastSeq + 1) { seqGaps += 1; out.seqOk = false; }
    lastSeq = seq;
    if (t === "m2.opened") {
      openedSeen += 1;
      if (openedSeen > 1) { out.seqOk = false; }
      if (seq !== 0) firstIsOpened = false;
      else firstIsOpened = true;
    }
    const band = String(f.band ?? "");
    const nodes = Array.isArray(f.nodes) ? f.nodes : [];
    const slotMap = new Map();
    for (const n of nodes) {
      const slot = Number(n.slot);
      const id = String(n.id ?? "");
      if (!Number.isFinite(slot) || slot < 0 || !id) { out.bandMissing = true; continue; }
      slotMap.set(slot, id);
    }
    if (band === "geometry") {
      if (pendingGeo !== null) { // a geometry part without its labels overlay
        out.labelsMismatch.push(pendingGeo.seq);
      }
      if (sawOverscan) { out.seqOk = false; } // overscan must come after all geometry/labels
      for (const [slot, id] of slotMap) {
        if (geoSlotToId.has(slot)) {
          out.duplicateSlots.push(slot);
          if (geoSlotToId.get(slot) !== id) out.duplicateIds.push(id);
        } else {
          geoSlotToId.set(slot, id);
        }
        if (idsSeen.has(id)) out.duplicateIds.push(id);
        idsSeen.add(id);
      }
      // The geometry part carries NO labels: a claim badge here is a protocol
      // violation (toGeometryRecord strips badge/assignment/claim).
      for (const n of nodes) if (n.claim !== null && n.claim !== undefined) out.geometryClaims += 1;
      pendingGeo = { seq, slots: slotMap };
    } else if (band === "labels") {
      // The labels part is the part IMMEDIATELY after its geometry part, so
      // its seq is exactly the geometry seq + 1 (seq counts ALL parts).
      if (pendingGeo === null || pendingGeo.seq + 1 !== seq) {
        out.labelsMismatch.push(seq); // labels must overlay its geometry part
      } else {
        // Overlay equivalence: the labels part must carry the SAME slots with
        // the SAME ids (the client places by slot — no duplicated entities).
        if (pendingGeo.slots.size !== slotMap.size) {
          out.labelsMismatch.push(seq);
        } else {
          for (const [slot, id] of slotMap) {
            if (pendingGeo.slots.get(slot) !== id) { out.labelsMismatch.push(seq); break; }
          }
        }
        pendingGeo = null;
      }
      // Badge source: labels records are FULL records (claims present).
      for (const n of nodes) {
        out.badgeRows.push({
          id: String(n.id ?? ""), conversation: n.conversation ?? null,
          claim: n.claim ?? null,
        });
      }
    } else if (band === "overscan") {
      if (pendingGeo !== null) { out.labelsMismatch.push(pendingGeo.seq); pendingGeo = null; }
      sawOverscan = true;
      for (const [slot, id] of slotMap) {
        if (geoSlotToId.has(slot)) { out.overscanOverlap.push(slot); continue; } // disjoint bands
        if (overSlotToId.has(slot)) {
          out.duplicateSlots.push(slot);
          if (overSlotToId.get(slot) !== id) out.duplicateIds.push(id);
        } else {
          overSlotToId.set(slot, id);
        }
        if (idsSeen.has(id)) out.duplicateIds.push(id);
        idsSeen.add(id);
      }
      for (const n of nodes) {
        out.badgeRows.push({
          id: String(n.id ?? ""), conversation: n.conversation ?? null,
          claim: n.claim ?? null,
        });
      }
    } else {
      out.bandMissing = true; // unknown band kind
    }
  }
  if (pendingGeo !== null) out.labelsMismatch.push(pendingGeo.seq); // trailing geometry without overlay
  if (!firstIsOpened || openedSeen !== 1) out.seqOk = false;
  out.seqGaps = seqGaps;
  // Canonical entity set: geometry ∪ overscan slots must be CONTIGUOUS
  // 0..maxSlot (the extended read is one contiguous DFS run), no duplicates.
  const allSlots = [...geoSlotToId.keys(), ...overSlotToId.keys()];
  const maxSlot = allSlots.length > 0 ? Math.max(...allSlots) : -1;
  for (let s = 0; s <= maxSlot; s++) {
    if (!geoSlotToId.has(s) && !overSlotToId.has(s)) out.slotMissing.push(s);
  }
  out.ids = [];
  const bySlot = new Map([...geoSlotToId, ...overSlotToId]);
  for (let s = 0; s <= maxSlot; s++) out.ids.push(bySlot.get(s) ?? null);
  out.slotsComplete = out.slotMissing.length === 0 && out.slotExtra.length === 0 &&
    out.duplicateSlots.length === 0 && out.duplicateIds.length === 0 &&
    out.overscanOverlap.length === 0 && !out.inconsistentTotal && out.seqOk &&
    out.ids.every((id) => id !== null) && out.labelsMismatch.length === 0 &&
    out.geometryClaims === 0;
  return out;
}

/**
 * Exact DFS-order comparison: the server's canonical slot-ordered ids must
 * EQUAL the independently computed DB order with NO missing or extra rows.
 * Empty-on-both-sides is a FAILURE (the requested range must produce rows).
 */
export function compareDfs(serverIds, expectedIds) {
  if (!Array.isArray(serverIds) || !Array.isArray(expectedIds)) {
    return { ok: false, missing: null, extra: null, reason: "non-array input" };
  }
  if (serverIds.length === 0 || expectedIds.length === 0) {
    return { ok: false, missing: expectedIds.length, extra: serverIds.length, reason: "empty comparison is a failure" };
  }
  const serverSet = new Set(serverIds);
  const expectedSet = new Set(expectedIds);
  const missing = expectedIds.filter((id) => !serverSet.has(id));
  const extra = serverIds.filter((id) => !expectedSet.has(id));
  let orderOk = serverIds.length === expectedIds.length;
  if (orderOk) {
    for (let i = 0; i < serverIds.length; i++) {
      if (serverIds[i] !== expectedIds[i]) { orderOk = false; break; }
    }
  }
  return { ok: missing.length === 0 && extra.length === 0 && orderOk, missing, extra, reason: "" };
}

/**
 * Claim-badge equivalence — PRODUCTION SEMANTICS (M2SessionState.toRecord):
 * in an M2 window a conversation row IS a ROOT record, and roots ALWAYS carry
 * the claim STATE badge — badge PRESENCE is not "claimed". The equivalence is
 * on badge STATE, not presence:
 *   - conversation row without a badge  -> violation (roots always carry state);
 *   - DB claimed   -> wire owner/rev must match the DB exactly;
 *   - DB unclaimed -> wire must show owner null + the ACTUAL DB claimRev.
 * A released/unowned root keeps its ADVANCED revision (a claim cycle ends
 * RELEASED at rev 4: claim 0->1, release 1->2, reclaim 2->3, final release
 * 3->4), so the unclaimed wire badge is `{owner: null, claimRev: "<db.rev>"}`
 * — NOT a hardcoded "0". The first-run observation of `{owner:null, claimRev:"0"}`
 * was a FRESH (never-claimed) conversation at rev 0; after any claim cycle the
 * same unclaimed root is at its advanced rev. Comparing against the ACTUAL SQL
 * revision (dbState.rev) is correct for BOTH fresh and released-unowned roots.
 * `rows`: [{ id, conversation, claim }]; `dbState`: Map convId -> { owner, rev }.
 *
 * STRICTNESS (genuine source vs SQL — neither side is laundered): the wire
 * owner for an UNCLAIMED root must be EXPLICITLY `null` (a missing/undefined
 * field is NOT an explicit null and is never normalized via `??` into a
 * pass); every claimRev compared is a STRICT canonical decimal (a missing or
 * malformed revision never matches); and the SQL side must be GENUINE (owner
 * a non-empty string or an explicit null, rev a canonical decimal) — a
 * missing DB owner/rev is a failure, never silently treated as unclaimed.
 */
// Strict canonical decimal revision: a plain non-negative integer string
// (digits only, no leading zeros except the single "0", no sign/decimal/
// exponent/whitespace). A missing or malformed revision is NEVER normalized.
const canonRev = (v) => typeof v === "string" && /^(0|[1-9]\d*)$/.test(v);

export function checkBadges(rows, dbState) {
  const problems = [];
  if (!Array.isArray(rows) || rows.length === 0) return { ok: false, problems: ["no rows to check"] };
  for (const r of rows) {
    const conv = r.conversation ?? null;
    if (conv === null) continue; // non-conversation rows carry no badge
    const db = dbState instanceof Map ? dbState.get(conv) : undefined;
    if (db === undefined) { problems.push(`${r.id}: conversation ${conv} absent from DB state`); continue; }
    // GENUINE SQL side: owner a non-empty string (claimed) or an explicit
    // null (unclaimed); rev a strict canonical decimal. A MISSING owner
    // (undefined) or a malformed/missing rev is a failure — never normalized
    // into "unclaimed at rev 0" or matched loosely.
    const dbOwnerGenuine = (typeof db.owner === "string" && db.owner !== "") || db.owner === null;
    if (!dbOwnerGenuine || !canonRev(db.rev)) {
      problems.push(`${r.id}: DB state for ${conv} not genuine (owner=${JSON.stringify(db.owner)} rev=${JSON.stringify(db.rev)})`);
      continue;
    }
    const claimed = db.owner !== null;
    const wire = r.claim ?? null;
    if (wire === null) {
      problems.push(`${r.id}: conversation row without claim badge (roots always carry the claim state)`);
    } else if (claimed) {
      // Claimed: the wire owner must EQUAL the DB owner (strict) and the wire
      // claimRev must be a strict canonical decimal EQUAL to the DB rev.
      if (wire.owner !== db.owner || !canonRev(wire.claimRev) || wire.claimRev !== db.rev) {
        problems.push(`${r.id}: wire badge ${JSON.stringify(wire)} != DB ${db.owner}@${db.rev}`);
      }
    } else {
      // Unclaimed: the wire owner must be EXPLICITLY null — a missing/
      // undefined field is NOT an explicit null and must never be normalized
      // (via ??) into a pass — and the wire claimRev must be a strict
      // canonical decimal EQUAL to the ACTUAL DB rev. A released/unowned root
      // keeps its ADVANCED rev (e.g. "4" after a claim-release cycle), NOT a
      // hardcoded "0"; a fresh never-claimed root is at rev 0.
      if (wire.owner !== null || !canonRev(wire.claimRev) || wire.claimRev !== db.rev) {
        problems.push(`${r.id}: unclaimed in DB (rev ${db.rev}) but wire badge ${JSON.stringify(wire)}`);
      }
    }
  }
  return { ok: problems.length === 0, problems };
}

/**
 * Aggregate a list of per-window check results into one verdict. A missing,
 * empty or malformed check is a failure; ALL windows must pass.
 */
export function aggregateWindowChecks(checks) {
  if (!Array.isArray(checks) || checks.length === 0) return { ok: false, detail: "no window checks" };
  const bad = checks.filter((c) => c === null || c === undefined || c.ok !== true);
  const detail = checks.map((c) => `${c?.name ?? "?"}:${c?.ok === true ? "ok" : `BAD(${c?.detail ?? "missing"})`}`).join(" ");
  return { ok: bad.length === 0, detail };
}
