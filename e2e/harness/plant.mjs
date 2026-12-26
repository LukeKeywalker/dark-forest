// DarkForest M3 `plant` e2e case module (M3 executor I; e2e/** owned EXCEPT
// E's frozen e2e/harness/{ingest.mjs,synthetic-reporter.py} and e2e/m3-ingest.md).
// Contract + evidence matrix + decisions: e2e/m3-plant.md.
//
// STATIC-ONLY authoring: NOT executed in the writing slot; the first live run
// belongs to the coordinator's authorized build/e2e slot.
//
// R1 (M3-I-R1 static review) changes in this revision:
//   - DETERMINISTIC stub manual gates replace every fragile fixed delay: the
//     first create reply is HELD until the harness's positive SQL/ledger/UI
//     conditions are met, then explicitly released (no 3500 ms races, no
//     missed instantaneous replies — refused & response-first rows are held
//     until the exact row+uuid is captured, then released).
//   - the worker processes ONE job at a time: the overlap scenario never waits
//     for the second dispatch while the first reply is held.
//   - a refusal records effect=false (a refusal is NOT a remote effect) and a
//     late observation after refusal must leave the conversation private and
//     unclaimable.
//   - crash preconditions are ALL checked (dispatched, author UI pending for
//     the EXACT uuid, stub effect recorded for the same uuid, creates=1,
//     lookups=0, no response held, zero public rows, first mutation count=1)
//     BEFORE the owned child is signaled; a browser frame-metadata probe is
//     armed BEFORE submit: same commandId status after restart, terminal exact
//     UI id, NO blind resubmit. Each evidence id is recorded EXACTLY ONCE.
//   - barrier evidence: exactly TWO simultaneously blocked pids + exact lock
//     type/wait + exact blocker containment — NEVER raw pg_stat_activity text
//     or error messages containing queries/SQL payloads/nonce/cookies.
//   - handshake order enforced on every raw M3 session (welcome <
//     m2.supported < m3.choices; no m3.result/m3.rejected before choices).
//   - synthetic cookies are logged in ONCE per actor (test-session per-peer
//     budget: 20 burst / 20 per 60s sustained — server/RateLimiter.scala).
//
// The REAL stack in this case:
//   - the actual darkforest.server.Main JVM (with the REAL M3 outbox worker +
//     loopback Canvas adapter selected via DF_M3_FAKE_CANVAS_* — server/m3-outbox.md §5/§6),
//   - the REAL optimized Scala.js browser bundle in three isolated Playwright
//     contexts (ana gardener + ben scout + rae reader) on the mounted M2 surface
//     with the additive M3 plant strip (browser/m3-contract.md §5),
//   - the REAL PostgreSQL creation store (V7 creations/creation_refusals; PgStore
//     plant/settle/confirm; topology advisory lock namespace),
//   - the REAL authenticated POST /ingest for observer-first events (E's
//     postIngest, frozen — imported read-only),
//   - a test-owned synthetic fake Canvas: an IN-PROCESS node:net stub bound to
//     an ephemeral 127.0.0.1 port implementing server/m3-outbox.md §6 wire
//     contract v2 EXACTLY (nonce hello-ok, per-action create/lookup, effect
//     ledger, manual reply gates, refuse/silent fault injection). The stub lives
//     in THIS harness process, so it survives a JVM crash/restart untouched.
//
// Safety envelope (coordinator directive):
//   - the stub binds 127.0.0.1:0 ONLY; it never connects anywhere, never probes
//     ports it does not own, and every socket/child/timer it creates is closed
//     on EVERY path (scenario end, case end, watchdog, crash handler);
//   - DF_INGEST_TOKEN / DF_M3_FAKE_CANVAS_PORT / DF_M3_CANVAS_MODE /
//     DF_M3_FAKE_CANVAS_NONCE flow ONLY through the server.mjs tightly
//     allowlisted in-memory per-run overlay — never argv, never a file, never
//     console, never a recorded detail;
//   - the worker crash targets ONLY the run-owned exact Java child pid
//     (ServerProcess.crash(): SIGKILL on the child, no process-group signal);
//   - every wait is deadline-bounded over OBSERVABLE state (SQL predicates,
//     pg_locks/pg_blocking_pids, DOM, stub ledger); no fixed sleeps as
//     synchronization, no retry masking;
//   - recorded evidence details carry synthetic facts ONLY (ids, counts, enum
//     codes, error CLASS names): never query/SQL text, never pg_stat_activity
//     rows, never request/response payloads, never nonces or cookies.
// R2 live-run corrections and the M3-I static-review corrections are all
// PRESERVED verbatim below. REVISED for M5-M (decision-2 revalidation, static
// draft target/verification/m5-M-draft2/, superseding m5-M-draft1): the
// creator auto-claim of
// [M5-DEMO-CREATOR-20261224-0859] decision 2 (retained by
// [M5-CANVAS-OWNER-20261224-0901]; CreationAutoClaim in core/) changes the
// acceptance of EVERY confirmed creation: the conversation is born owner =
// the ORIGINAL requester at rev 1 (ONE confirmed audit 0->1; the single
// `create` journal row carries rev_before 0 / rev_after 1 / owner_after the
// creator; NO synthetic claim receipt/audit; ONE head bump per creation).
//   - the OBSOLETE id `plant-claim-confirmed-rev0` (a rev-0 claim on a
//     confirmed creation no longer exists) is REPLACED by the superset
//     `plant-autoclaim-rev1-release-replay-reclaim`;
//   - three NEW ids: `plant-autoclaim-first-visible-owner-rev1`,
//     `plant-autoclaim-nonowner-denied-zero-effects`,
//     `plant-autoclaim-teammate-view-history`;
//   - DRAFT2 (coordinator review): `plant-autoclaim-first-visible-owner-rev1`
//     is STRENGTHENED — the FIRST PUBLISHED owner/rev of BOTH newly visible
//     roots is captured from the REAL initial projection/window updates (a
//     passive per-page wire capture installed BEFORE any submit: first-seen
//     `canvas:` root rows carry owner = the creator at rev 1; NO transient
//     free/unowned window; restricted synthetic metadata only) IN ADDITION
//     to the DOM badge and SQL evidence;
//   - DRAFT2 (coordinator review): ONE NEW id
//     `plant-autoclaim-nonowner-manage-denied-m4` — a REAL M4 non-owner
//     GUARDED action (m4.manage archive by ben on ana's auto-claimed
//     creation) through the guarded case's ACTUAL protocol controls
//     (connectM4 from e2e/harness/guarded.mjs; the case runs with
//     DF_M4_MANAGE=synthetic via the main.mjs in-memory overlay): notOwner at
//     the current revision, zero manage jobs, zero effects, normal read
//     access intact. No skip.
//   - the overlap / timeout / response-first / telemetry / observer-first /
//     crash ids keep their names and ALL prior assertions and GAIN the
//     decision-2 assertions (owner=creator rev 1, audit/journal 0->1, no
//     claim receipt, one head bump, original requester HELD across delayed
//     lookup and crash/restart recovery — no implicit takeover/lease).
// Every prior race/duplicate/unknown/denial/crash check is preserved in full;
// no skips, no loosened bounds. See e2e/m3-plant.md rev-M5.
import net from "node:net";
import crypto from "node:crypto";
import { makeContext, waitUntil, loginCookie, badgeOf } from "./browser.mjs";
import { openM2App, domRowIds, freshHistoryRead, indicatorState, dragPanRows, settleCamera } from "./m2.mjs";
import { postIngest } from "./ingest.mjs";
import { RawWsClient, frameHello, frameCommand, frameClaim, frameRelease } from "./wsclient.mjs";
// DRAFT2: the guarded case's REAL M4 protocol controls (same m2:m3:m4:
// negotiation + m4.manage frame shape as e2e/harness/guarded.mjs phase 2).
import { connectM4 } from "./guarded.mjs";

export const FOREST = "main";

// The exact evidence-id inventory for the `plant` case (coverage.json list;
// kept in execution order). Every id MUST be recorded EXACTLY ONCE in this
// module (R1: no late re-records — verdicts fold every observation first).
export const M3_PLANT_EVIDENCE_IDS = Object.freeze([
  "plant-overlap-two-blocked-backends",
  "plant-pending-canonical-author-only",
  "plant-pending-unclaimable-no-public-row",
  "plant-overlap-distinct-uuids-effects",
  "plant-autoclaim-first-visible-owner-rev1",
  "plant-timeout-lookup-same-uuid-confirmed",
  "plant-response-first-observer-post",
  "plant-autoclaim-rev1-release-replay-reclaim",
  "plant-telemetry-preserves-rev-owner",
  "plant-observer-first-history-after-confirm",
  "plant-autoclaim-nonowner-denied-zero-effects",
  "plant-autoclaim-nonowner-manage-denied-m4",
  "plant-autoclaim-teammate-view-history",
  "plant-teammate-live-dom",
  "plant-reader-no-choices-denied",
  "plant-unauthorized-refusal-receipt",
  "plant-duplicate-identical-replayed",
  "plant-duplicate-different-input-reuse",
  "plant-cross-family-command-reuse",
  "plant-unknown-timeout-uncertain",
  "plant-terminal-no-public-visibility",
  "plant-definite-refusal-failed",
  "plant-crash-after-remote-success-recovery",
  "plant-crash-sql-unique-effects",
  "plant-crash-ui-settles-after-restart",
  "plant-effect-ledger-exact",
]);

// ---------------------------------------------------------------------------
// Synthetic fixture constants (deterministic).
// ---------------------------------------------------------------------------
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;
const T_OBS = 1700002000; // fixed synthetic epoch seconds for observer ingest events
const REGISTERED_WS = "oak";
const REGISTERED_PROFILES = new Set(["gardener", "scout"]);

function safeId(value) {
  if (typeof value !== "string" || !SAFE_ID_RE.test(value)) {
    throw syntheticErr(`plant: refusing to interpolate unsafe id`);
  }
  return value;
}
function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }
function syntheticErr(message) {
  const e = new Error(message);
  e.synthetic = true; // own bounded messages are evidence-safe (no SQL/payloads)
  return e;
}
const errClass = (e) => (e && e.constructor && e.constructor.name) || typeof e;
/** Evidence-safe error brief: synthetic own-errors keep their bounded message;
 *  EVERYTHING else is reduced to class + numeric/enum-safe fields ONLY (never
 *  raw backend text — psql stderr, Playwright dumps, frame payloads). */
function safeErrBrief(e) {
  if (e && e.synthetic === true && typeof e.message === "string") {
    return e.message.slice(0, 200);
  }
  const bits = [errClass(e)];
  if (e && typeof e.status === "number") bits.push(`status=${e.status}`);
  if (e && typeof e.code === "string" && /^[A-Za-z0-9_.\-]{1,64}$/.test(e.code)) bits.push(`code=${e.code}`);
  if (e && typeof e.safeDetail === "string" && /^[A-Za-z0-9=.\-]{1,32}$/.test(e.safeDetail)) bits.push(e.safeDetail);
  return bits.join(" ");
}

// ---------------------------------------------------------------------------
// Synthetic fake Canvas stub (server/m3-outbox.md §6 wire contract v2).
// IN-PROCESS: node:net server on 127.0.0.1:0; per-run nonce; effect ledger;
// MANUAL reply gates (hold until releaseHeld()); refuse/silent directives.
// NEVER connects outward; NEVER probes a port it does not own. close()
// destroys every socket and waits for the server close.
// ---------------------------------------------------------------------------
export async function startPlantStub() {
  const nonce = crypto.randomBytes(32).toString("hex"); // 64 lowercase hex chars
  const sockets = new Set();
  // uuid -> { creates, lookups, effect, refused, effectBinding }
  const perUuid = new Map();
  // Manual gates (R1): replies HELD here until releaseHeld() — deterministic
  // pending windows with NO fixed delays and NO missed instantaneous replies.
  const heldReplies = []; // { socket, uuid, payload }
  const directives = {
    create: { times: 0, mode: "accept", code: null }, // accept | hold | refuse
    lookupSilent: false,
  };
  let violations = 0;
  const timers = new Set();
  const boundedTimeout = (fn, ms) => {
    const t = setTimeout(() => { timers.delete(t); fn(); }, ms);
    timers.add(t);
    return t;
  };

  const exactKeys = (obj, keys) => {
    const have = Object.keys(obj).sort();
    const want = [...keys].sort();
    return have.length === want.length && have.every((k, i) => k === want[i]);
  };
  // Duplicate top-level key scan on the RAW line (bounded, synthetic inputs):
  // JSON.parse would silently keep the last of duplicate keys; the stub refuses
  // them (the JVM never emits them — defensive parity with the strict client).
  const duplicateTopLevelKeys = (line) => {
    const counts = new Map();
    const re = /"((?:[^"\\]|\\.)*)"\s*:/g;
    let m;
    while ((m = re.exec(line)) !== null) {
      counts.set(m[1], (counts.get(m[1]) ?? 0) + 1);
    }
    for (const n of counts.values()) if (n > 1) return true;
    return false;
  };
  const ledgerEntry = (uuid) => {
    if (!perUuid.has(uuid)) {
      perUuid.set(uuid, { creates: 0, lookups: 0, effect: false, refused: false, effectBinding: null });
    }
    return perUuid.get(uuid);
  };

  const server = net.createServer((socket) => {
    sockets.add(socket);
    socket.on("close", () => sockets.delete(socket));
    socket.on("error", () => { try { socket.destroy(); } catch { /* gone */ } });
    let buf = "";
    let handshook = false;
    const send = (obj) => {
      try { socket.write(JSON.stringify(obj) + "\n"); } catch { /* peer gone */ }
    };
    socket.on("data", (chunk) => {
      buf += chunk.toString("utf8");
      if (buf.length > 64 * 1024) { violations += 1; socket.destroy(); return; }
      let idx;
      while ((idx = buf.indexOf("\n")) >= 0) {
        const line = buf.slice(0, idx);
        buf = buf.slice(idx + 1);
        if (line.length === 0) continue;
        if (line.length > 4096) { violations += 1; socket.destroy(); return; }
        let msg;
        try { msg = JSON.parse(line); } catch { violations += 1; socket.end(); return; }
        if (duplicateTopLevelKeys(line)) { violations += 1; socket.end(); return; }
        if (!handshook) {
          // §6: the client NEVER sends the nonce; hello = {kind, protocol, synthetic}.
          if (!msg || typeof msg !== "object" || msg.kind !== "hello" || msg.protocol !== 1
              || msg.synthetic !== true || !exactKeys(msg, ["kind", "protocol", "synthetic"])) {
            violations += 1; socket.end(); return;
          }
          handshook = true;
          send({ kind: "hello-ok", protocol: 1, synthetic: true, nonce });
          return;
        }
        if (msg.kind === "create") {
          if (!msg || msg.protocol !== 1
              || !exactKeys(msg, ["kind", "protocol", "uuid", "conversationId", "workspaceId", "profile"])
              || typeof msg.uuid !== "string" || !UUID_RE.test(msg.uuid)
              || msg.conversationId !== `canvas:${msg.uuid}`
              || msg.workspaceId !== REGISTERED_WS
              || !REGISTERED_PROFILES.has(msg.profile)) {
            // Registration/binding check parity with the in-process fake (§3).
            violations += 1; socket.end(); return;
          }
          const entry = ledgerEntry(msg.uuid);
          entry.creates += 1;
          entry.effectBinding = { workspaceId: msg.workspaceId, profile: msg.profile };
          const d = directives.create;
          const replyAccepted = {
            kind: "create-result", protocol: 1, uuid: msg.uuid, result: "accepted",
            workspaceId: msg.workspaceId, profile: msg.profile,
          };
          if (d.times > 0 && d.mode === "hold") {
            // Remote effect RECORDED; the ack is gated until releaseHeld().
            d.times -= 1;
            entry.effect = true;
            heldReplies.push({ socket, uuid: msg.uuid, payload: replyAccepted });
            return;
          }
          if (d.times > 0 && d.mode === "refuse") {
            // A DEFINITE refusal records NO remote effect (R1): effect stays
            // false; the refusal reply is gated like every other directive.
            d.times -= 1;
            entry.refused = true;
            heldReplies.push({
              socket, uuid: msg.uuid,
              payload: {
                kind: "create-result", protocol: 1, uuid: msg.uuid, result: "refused",
                code: d.code ?? "refused",
              },
            });
            return;
          }
          entry.effect = true;
          send(replyAccepted);
          return;
        }
        if (msg.kind === "lookup") {
          if (!msg || msg.protocol !== 1
              || !exactKeys(msg, ["kind", "protocol", "uuid"])
              || typeof msg.uuid !== "string" || !UUID_RE.test(msg.uuid)) {
            violations += 1; socket.end(); return;
          }
          const entry = ledgerEntry(msg.uuid);
          entry.lookups += 1;
          if (directives.lookupSilent) return; // ambiguous: never answer
          if (entry.effect) {
            send({
              kind: "lookup-result", protocol: 1, uuid: msg.uuid, result: "found",
              workspaceId: entry.effectBinding.workspaceId, profile: entry.effectBinding.profile,
            });
          } else {
            // Refused/never-effect uuids are NEVER "found" (no remote effect).
            send({ kind: "lookup-result", protocol: 1, uuid: msg.uuid, result: "not-found" });
          }
          return;
        }
        violations += 1; socket.end();
      }
    });
  });

  const port = await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => {
      server.removeListener("error", reject);
      resolve(server.address().port);
    });
  });

  const handle = {
    port,
    nonce,
    /** Fault directive for the next `times` creates (test injection only; the
     *  default path performs the §3 registration checks on EVERY create).
     *  mode: accept (default) | hold (gate the ack) | refuse (definite refusal,
     *  effect=false). Gates are released with releaseHeld(). */
    armCreate({ times = 1, mode = "accept", code = null } = {}) {
      directives.create = { times, mode, code };
    },
    setLookupSilent(v) { directives.lookupSilent = !!v; },
    clearDirectives() {
      directives.create = { times: 0, mode: "accept", code: null };
      directives.lookupSilent = false;
      heldReplies.length = 0; // drop any held replies (sockets may already be gone)
    },
    /** Release ALL held replies (the deterministic gate opening). Returns the
     *  number released; dead sockets are ignored (peer gone is normal after a
     *  worker phase timeout). */
    releaseHeld() {
      const n = heldReplies.length;
      for (const h of heldReplies) {
        try { h.socket.write(JSON.stringify(h.payload) + "\n"); } catch { /* peer gone */ }
      }
      heldReplies.length = 0;
      return n;
    },
    heldUuids() { return heldReplies.map((h) => h.uuid); },
    ledger() {
      const out = { creates: 0, lookups: 0, violations, perUuid: {} };
      for (const [uuid, e] of perUuid) {
        out.creates += e.creates;
        out.lookups += e.lookups;
        out.perUuid[uuid] = {
          creates: e.creates, lookups: e.lookups, effect: e.effect, refused: e.refused,
          binding: e.effectBinding ? e.effectBinding.profile : null,
        };
      }
      return out;
    },
    entry(uuid) {
      const e = perUuid.get(uuid);
      return e
        ? {
            creates: e.creates, lookups: e.lookups, effect: e.effect, refused: e.refused,
            binding: e.effectBinding ? e.effectBinding.profile : null,
          }
        : null;
    },
    assertAlive(where) {
      if (!server.listening) throw syntheticErr(`plant: stub not listening at ${where}`);
    },
    close: async () => {
      for (const t of timers) clearTimeout(t);
      timers.clear();
      for (const s of sockets) { try { s.destroy(); } catch { /* gone */ } }
      sockets.clear();
      await new Promise((resolve) => {
        if (!server.listening) { resolve(); return; }
        server.close(() => resolve());
        // Bounded: destroy-then-close above makes this instant in practice.
        boundedTimeout(resolve, 5000);
      });
    },
  };
  return handle;
}
// ---------------------------------------------------------------------------
// SQL evidence helpers (PgHarness; read-only — the plant case performs no
// DDL/DML of its own; the barrier holder is pg.mjs's session lock).
// Every query is built from fixed synthetic constants / safeIds only.
// ---------------------------------------------------------------------------
async function pgCount(pg, query) { return pg.count(query); }

/** One creation row as { uuid, phase, dispatchState, attempts, outcome, reason,
 *  ws, profile } or null. */
async function creationRowByUuid(pg, uuid) {
  const row = await pg.sqlRow(
    `SELECT uuid, phase, dispatch_state, attempts, coalesce(settle_outcome, ''), ` +
    `coalesce(settle_reason, ''), workspace_id, profile ` +
    `FROM creations WHERE forest_id = '${FOREST}' AND uuid = '${safeId(uuid)}'`);
  if (!row) return null;
  return {
    uuid: row[0], phase: row[1], dispatchState: row[2], attempts: parseInt(row[3], 10),
    outcome: row[4], reason: row[5], ws: row[6], profile: row[7],
  };
}

/** The actor's single UNSETTLED creation (phase pending), or null. Sequential
 *  scenarios guarantee at most one per actor at a time. */
async function pendingCreationRow(pg, actor) {
  const row = await pg.sqlRow(
    `SELECT uuid, phase, dispatch_state, attempts, coalesce(settle_outcome, ''), ` +
    `coalesce(settle_reason, ''), workspace_id, profile ` +
    `FROM creations WHERE forest_id = '${FOREST}' AND actor_id = '${safeId(actor)}' ` +
    `AND phase = 'pending' ORDER BY planted_at DESC LIMIT 1`);
  if (!row) return null;
  return {
    uuid: row[0], phase: row[1], dispatchState: row[2], attempts: parseInt(row[3], 10),
    outcome: row[4], reason: row[5], ws: row[6], profile: row[7],
  };
}

const commandIdForUuid = async (pg, uuid) => (await pg.sqlRow(
  `SELECT command_id FROM creations WHERE forest_id = '${FOREST}' AND uuid = '${safeId(uuid)}'`))?.[0] ?? null;

const creationCount = (pg, actor) =>
  pgCount(pg, `SELECT count(*) FROM creations WHERE forest_id = '${FOREST}' AND actor_id = '${safeId(actor)}'`);
const creationCountForCommand = (pg, actor, cmd) =>
  pgCount(pg, `SELECT count(*) FROM creations WHERE forest_id = '${FOREST}' AND actor_id = '${safeId(actor)}' ` +
    `AND command_id = '${safeId(cmd)}'`);
const refusalCount = (pg, actor, cmd) =>
  pgCount(pg, `SELECT count(*) FROM creation_refusals WHERE forest_id = '${FOREST}' ` +
    `AND actor_id = '${safeId(actor)}' AND command_id = '${safeId(cmd)}'`);
const conversationCount = (pg, cid) =>
  pgCount(pg, `SELECT count(*) FROM conversations WHERE conversation_id = '${safeId(cid)}'`);
const conversationOwnerRev = async (pg, cid) => {
  const row = await pg.sqlRow(
    `SELECT coalesce(owner_id, ''), claim_rev::text FROM conversations WHERE conversation_id = '${safeId(cid)}'`);
  return row ? { owner: row[0], rev: row[1] } : null;
};
const nodeCount = (pg, nodeId) =>
  pgCount(pg, `SELECT count(*) FROM nodes WHERE forest_id = '${FOREST}' AND node_id = '${safeId(nodeId)}'`);
const nodeFlatCount = (pg, nodeId) =>
  pgCount(pg, `SELECT count(*) FROM node_flat WHERE forest_id = '${FOREST}' AND node_id = '${safeId(nodeId)}'`);
const childOfCount = (pg, parentId) =>
  pgCount(pg, `SELECT count(*) FROM nodes WHERE forest_id = '${FOREST}' AND parent_id = '${safeId(parentId)}'`);
const auditCountForCommand = (pg, cmd, kinds = null) =>
  pgCount(pg, `SELECT count(*) FROM audit WHERE forest_id = '${FOREST}' AND command_id = '${safeId(cmd)}'` +
    (kinds ? ` AND outcome_kind IN (${kinds.map((k) => `'${k}'`).join(", ")})` : ""));
const auditKindsForConversation = async (pg, cid) => {
  const out = await pg.sql(
    `SELECT outcome_kind FROM audit WHERE forest_id = '${FOREST}' AND conversation_id = '${safeId(cid)}'`);
  return out ? out.split("\n").filter((l) => l.length > 0) : [];
};
const journalCountFor = (pg, cid, op) =>
  pgCount(pg, `SELECT count(*) FROM journal WHERE forest_id = '${FOREST}' ` +
    `AND conversation_id = '${safeId(cid)}'` + (op ? ` AND op = '${op}'` : ""));

/** M5 decision-2: the ONE `create` journal row for a cid as
 *  { revBefore, revAfter, ownerAfter } or null (auto-claim: 0 -> 1, creator). */
const journalCreateRow = async (pg, cid) => {
  const row = await pg.sqlRow(
    `SELECT rev_before::text, rev_after::text, coalesce(owner_after, '') FROM journal ` +
    `WHERE forest_id = '${FOREST}' AND conversation_id = '${safeId(cid)}' AND op = 'create'`);
  return row ? { revBefore: row[0], revAfter: row[1], ownerAfter: row[2] } : null;
};

/** M5 decision-2: the audit row for one (command, outcome kind) as
 *  [outcomeKind, revBefore, revAfter] or null. */
const auditRowForCommandKind = (pg, cmd, kind) => pg.sqlRow(
  `SELECT outcome_kind, rev_before::text, rev_after::text FROM audit ` +
  `WHERE forest_id = '${FOREST}' AND command_id = '${safeId(cmd)}' AND outcome_kind = '${kind}'`);

/** Count of audit rows for one cid whose outcome_kind is in the list. */
const auditKindCountForConversation = async (pg, cid, kinds) =>
  pgCount(pg, `SELECT count(*) FROM audit WHERE forest_id = '${FOREST}' ` +
    `AND conversation_id = '${safeId(cid)}' AND outcome_kind IN (${kinds.map((k) => `'${k}'`).join(", ")})`);
const receiptsCount = (pg) => pgCount(pg, `SELECT count(*) FROM receipts WHERE forest_id = '${FOREST}'`);
const nodeEventCount = (pg, nodeId) =>
  pgCount(pg, `SELECT count(*) FROM node_events WHERE node_id = '${safeId(nodeId)}'`);
const forestsHead = (pg) => pg.count(`SELECT head FROM forests WHERE forest_id = '${FOREST}'`);
const publicRowCount = async (pg, cid) =>
  (await conversationCount(pg, cid)) + (await nodeCount(pg, cid))
  + (await nodeFlatCount(pg, cid)) + (await journalCountFor(pg, cid));

/** Bounded wait that RECORDS a failure instead of throwing (fail-closed, but
 *  every evidence id is always executed/recorded — suite convention). R1: the
 *  returned error brief NEVER carries raw backend text — only the synthetic
 *  description plus the last fn failure's error CLASS/enum fields. */
async function boundedWait(fn, description, { timeoutMs = 15000, pollMs = 150 } = {}) {
  let lastErr = null;
  const wrapped = async () => {
    try {
      const v = await fn();
      lastErr = null;
      return v;
    } catch (err) {
      lastErr = err;
      return false;
    }
  };
  try {
    const value = await waitUntil(wrapped, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch {
    return {
      ok: false,
      error: `${description}: timed out${lastErr ? ` (last: ${safeErrBrief(lastErr)})` : ""}`,
    };
  }
}

// ---------------------------------------------------------------------------
// Raw protocol sessions. M3 family: clientId prefix "m2:m3:" (browser/m3-contract.md §1).
// Frame order per connection (WsSession.sendHello, verified): welcome ->
// m2.supported -> EXACTLY ONE m3.choices — enforced here (R1).
// Synthetic cookies are logged in ONCE per actor by the caller's cookieFor
// cache (test-session per-peer budget: 20 burst / 20 per 60s sustained).
// ---------------------------------------------------------------------------
let m3Seq = 0;
async function m3Session(server, actor, cookieFor, { handshakeMs = 10000 } = {}) {
  m3Seq += 1;
  const cookie = await cookieFor(actor);
  const client = await RawWsClient.connect({
    port: server.port,
    origin: server.origin,
    cookie: `${cookie.name}=${cookie.value}`,
  });
  // Observer-first capture: welcome/supported/choices can arrive back-to-back
  // before a sequential waiter registers. `order` records arrival order.
  const order = [];
  const captured = { welcome: null, supported: null, choices: null };
  const obs = client.observeFrames({
    predicate: (o) => {
      const t = String(o.type ?? "");
      return t === "welcome" || t === "m2.supported" || t.startsWith("m3.");
    },
    onFrame: (o) => {
      const t = String(o.type ?? "");
      if (order.length < 64) order.push(t);
      if (o.type === "welcome" && o.actor === actor && !captured.welcome) captured.welcome = o;
      else if (o.type === "m2.supported" && !captured.supported) captured.supported = o;
      else if (o.type === "m3.choices" && !captured.choices) captured.choices = o;
    },
    maxPending: 256,
  });
  client.sendText(frameHello(`m2:m3:plant-harness-${actor}-${process.pid}-${m3Seq}-${Date.now()}`));
  const deadline = Date.now() + handshakeMs;
  while ((!captured.welcome || !captured.supported || !captured.choices) && Date.now() < deadline) {
    await sleep(20);
    if (client.closed) break;
  }
  obs.stop();
  const fail = (why) => {
    try { client.close(); } catch { /* gone */ }
    throw syntheticErr(`plant: m3 ${actor}: ${why}`);
  };
  if (!captured.welcome) fail("welcome not received");
  if (!captured.supported) fail("m2.supported not received");
  if (!captured.choices) fail("m3.choices not received");
  // Handshake ORDER enforcement (R1): welcome < m2.supported < m3.choices, and
  // NO m3.result/m3.rejected may arrive before m3.choices (errors mid-handshake
  // are protocol violations — fail closed, synthetic message only).
  const iW = order.indexOf("welcome");
  const iS = order.indexOf("m2.supported");
  const iC = order.indexOf("m3.choices");
  if (!(iW < iS && iS < iC)) fail(`handshake order violation: ${order.join(",")}`);
  if (order.slice(0, iC).some((t) => t === "m3.result" || t === "m3.rejected")) {
    fail(`m3 result/rejected before m3.choices: ${order.join(",")}`);
  }
  return { client, choices: captured.choices.choices ?? [], order };
}

/** Send one M3 client frame and await its m3.result/m3.rejected reply. */
async function m3Request(client, frame, commandId, { timeoutMs = 10000 } = {}) {
  client.sendText(JSON.stringify({ v: 1, ...frame }));
  const text = await client.nextText(
    (f) => (f.type === "m3.result" || f.type === "m3.rejected") && f.commandId === commandId,
    timeoutMs);
  return JSON.parse(text);
}

const m3PlantFrame = (commandId, workspace, profile) =>
  ({ type: "m3.plant", commandId, workspace, profile });
const m3StatusFrame = (commandId) => ({ type: "m3.status", commandId });

/** Minimal M1 session (plain hello) for claim-family probes. */
let m1Seq = 0;
async function m1Session(server, actor, cookieFor) {
  m1Seq += 1;
  const cookie = await cookieFor(actor);
  const client = await RawWsClient.connect({
    port: server.port,
    origin: server.origin,
    cookie: `${cookie.name}=${cookie.value}`,
  });
  client.sendText(frameHello(`plant-m1-${actor}-${process.pid}-${m1Seq}-${Date.now()}`));
  const welcome = JSON.parse(await client.nextText(
    (f) => f.type === "welcome" && f.actor === actor, 10000));
  return { client, welcome };
}

/** Submit a claim through an M1 session and await the result frame. */
async function m1Claim(client, commandId, conversationId, observedRev = "0", { timeoutMs = 10000 } = {}) {
  client.sendText(frameCommand(commandId, null, frameClaim(conversationId, observedRev)));
  const text = await client.nextText(
    (f) => f.type === "result" && f.commandId === commandId, timeoutMs);
  return JSON.parse(text);
}

/** M5 (additive): one M1 claim/release-family frame over an open session; awaits
 *  the result frame for the exact commandId. frameCommand ALREADY returns a JSON
 *  string (wsclient.mjs) — never double-encode. */
async function m1Command(client, commandId, intent, { timeoutMs = 10000 } = {}) {
  client.sendText(frameCommand(commandId, null, intent));
  const text = await client.nextText(
    (f) => f.type === "result" && f.commandId === commandId, timeoutMs);
  return JSON.parse(text);
}

// ---------------------------------------------------------------------------
// Mounted-UI helpers (browser/m3-contract.md §5 selectors; attribute locations
// verified against browser/ForestApp.scala: data-m3-state / data-m3-poll /
// data-m3-conversation-id / data-m3-reason on the plant strip).
// ---------------------------------------------------------------------------
const plantRegion = (page) => page.locator('[data-region="plant"]');

// M7-NEW-TREE-WEBGL-20261226: the graph planner tile is NO LONGER a
// pointer-clickable DOM element. ProgressiveScene publishes
// window.__dfPlanner as a JSON string [x,y,w,h] in canvas.progressive-canvas
// CSS pixels WHILE the tile intersects ('null' when offscreen/not visible),
// and button[data-action="open-planner"] is a visually hidden 1px keyboard
// proxy with pointer-events:none — NEVER pointer-clicked. Activation order:
//   1. ACTUAL canvas click on the visible intersection (topmost-verified via
//      document.elementFromPoint — never forced, never programmatic);
//   2. the NORMAL toolbar button[data-action="open-plant"] when visible
//      (GL tile offscreen / list surface etc.);
//   3. the PREVIOUS frozen-JS DOM path (visible open-planner tile) ONLY when
//      the bundle publishes NO __dfPlanner metadata at all.
async function plantCanvasActivation(page) {
  return page.evaluate(() => {
    const canvas = document.querySelector("canvas.progressive-canvas");
    if (!canvas) return { available: false, reason: "no-canvas" };
    const raw = window.__dfPlanner;
    if (typeof raw !== "string") return { available: false, reason: "no-metadata" };
    let rect = null;
    try { rect = JSON.parse(raw); } catch { rect = null; }
    if (!Array.isArray(rect) || rect.length !== 4
        || !rect.every((v) => Number.isFinite(v)) || rect[2] <= 0 || rect[3] <= 0) {
      return { available: false, reason: "planner-null" };
    }
    const cr = canvas.getBoundingClientRect();
    const [x, y, w, h] = rect;
    // Visible intersection with the canvas surface (CSS pixels).
    const ix = Math.max(x, 0);
    const iy = Math.max(y, 0);
    const iw = Math.min(x + w, cr.width) - ix;
    const ih = Math.min(y + h, cr.height) - iy;
    if (iw <= 0 || ih <= 0) return { available: false, reason: "offscreen" };
    const cx = cr.left + ix + iw / 2;
    const cy = cr.top + iy + ih / 2;
    if (cx < 0 || cy < 0 || cx > window.innerWidth || cy > window.innerHeight) {
      return { available: false, reason: "outside-viewport" };
    }
    // TOPMOST verification: the real click point must hit the canvas itself
    // (never the keyboard proxy or any overlay); anything else fails closed.
    const top = document.elementFromPoint(cx, cy);
    if (top !== canvas) return { available: false, reason: "not-topmost" };
    return { available: true, x: cx, y: cy, rect };
  });
}

async function waitForPlantFormVisible(page, { timeoutMs = 20000 } = {}) {
  // M6: the plant form stays MOUNTED but hidden while collapsed ([data-region=
  // plant] presence is NOT a visibility proof), and the permission-gated
  // opener may not be actionable until the async m3.choices lands — so the
  // opener decision is a BOUNDED RACE, never a single pre-check: the
  // permission-gated form may become visible on its own, OR activation comes
  // from the M7 canvas intersection / the visible toolbar open-plant / the
  // legacy DOM tile (frozen JS without metadata ONLY). Activation happens at
  // most ONCE per entry (no force, no programmatic clicks; the pointer-events:
  // none keyboard proxy is never clicked). An absent/never-actionable source
  // leaves the exact waits below to fail closed exactly as before;
  // post-reload/reconnect callers re-enter this helper and race again.
  const form = page.locator('[data-region="plant"]');
  const toolbar = page.locator('button[data-action="open-plant"]:visible');
  const legacyOpener = page.locator('button[data-action="open-planner"]:visible');
  const deadline = Date.now() + timeoutMs;
  const remaining = () => Math.max(1, deadline - Date.now());
  let activated = false;
  let activationDetail = "none";
  while (Date.now() < deadline) {
    if (await form.isVisible().catch(() => false)) break;
    if (!activated) {
      const act = await plantCanvasActivation(page);
      if (act.available) {
        // ACTUAL canvas click on the visible, topmost-verified intersection.
        await page.mouse.click(act.x, act.y);
        activated = true;
        activationDetail = `canvas-click@${Math.round(act.x)},${Math.round(act.y)} rect=${JSON.stringify(act.rect)}`;
      } else if (act.reason === "no-metadata") {
        // Previous frozen JS without __dfPlanner: the visible DOM tile path.
        if (await legacyOpener.first().isVisible().catch(() => false)) {
          await legacyOpener.first().click({ timeout: remaining() });
          activated = true;
          activationDetail = "legacy-dom-tile";
        }
      } else if (await toolbar.first().isVisible().catch(() => false)) {
        // Normal toolbar control (GL tile offscreen / list surface etc.).
        await toolbar.first().click({ timeout: remaining() });
        activated = true;
        activationDetail = "toolbar-open-plant";
      }
    }
    await page.waitForTimeout(100);
  }
  await form.waitFor({ state: "visible", timeout: remaining() });
  await page.locator('[data-m3-workspace-option="oak"]').waitFor({ state: "visible", timeout: remaining() });
  void activationDetail; // diagnostics only; verdicts stay on the waits below
}

async function selectPlant(page, workspace, profile) {
  await page.locator(`[data-m3-workspace-option="${workspace}"]`).click();
  await page.waitForFunction(
    (ws) => document.querySelector('[data-region="plant"]')
      ?.getAttribute("data-m3-workspace") === ws,
    workspace, { timeout: 10000 });
  await page.locator(`[data-m3-profile-option="${profile}"]`).click();
  await page.waitForFunction(
    (p) => document.querySelector('[data-region="plant"]')
      ?.getAttribute("data-m3-profile") === p,
    profile, { timeout: 10000 });
}

async function submitPlant(page) {
  // M6: selecting a row (selectM2Node) CLOSES the plant form (ForestApp
  // m6PlantOpen) — the submit control would be hidden. Reopen it first via
  // the REAL visible opener (bounded, never forced; the draft selection is
  // app state and survives the reopen untouched).
  await waitForPlantFormVisible(page, { timeoutMs: 10000 });
  const button = page.locator('[data-action="plant-submit"]');
  await button.waitFor({ state: "visible", timeout: 10000 });
  await page.waitForFunction(
    () => { const el = document.querySelector('[data-action="plant-submit"]'); return !!el && !el.disabled; },
    undefined, { timeout: 15000 });
  await button.click();
}

const m3ConvId = (page) =>
  page.locator('[data-m3-conversation-id]').textContent().then((t) => (t ?? "").trim());
const m3Reason = (page) =>
  page.locator('[data-m3-reason]').textContent().then((t) => (t ?? "").trim());

async function waitPendingUi(page, { timeoutMs = 10000 } = {}) {
  await page.waitForFunction(
    () => document.querySelector('[data-m3-state]')?.getAttribute("data-m3-state") === "pending",
    undefined, { timeout: timeoutMs });
  return boundedWait(async () => {
    const id = await m3ConvId(page);
    return UUID_RE.test((id.match(/canvas:([0-9a-f-]{36})/) ?? [])[1] ?? "") ? id : false;
  }, "pending canonical id visible", { timeoutMs, pollMs: 100 });
}

async function waitStateUi(page, state, { timeoutMs = 15000 } = {}) {
  await page.waitForFunction(
    (s) => document.querySelector('[data-m3-state]')?.getAttribute("data-m3-state") === s,
    state, { timeout: timeoutMs });
}

// ---------------------------------------------------------------------------
// DRAFT2 (coordinator directive): the decision-2 FIRST-PUBLISHED wire capture.
// Installed via addInitScript BEFORE any submit, then the page is reloaded so
// the capture wraps the app's WebSocket from the very first frame. It records
// the FIRST SEEN row of every `canvas:` root from the REAL initial
// projection/window updates (opened/chunk node records AND patch upsert/claim
// ops — wire/M2Protocol.scala shapes): owner + claimRev ONLY, plus bounded
// counters. Restricted synthetic metadata ONLY (canvas:<uuid> row ids, actor
// names, rev strings, counts) — never payloads, never cookies, never nonces.
// The auto-claim contract: the first published row of a confirmed creation
// root ALREADY carries owner = the creator at rev 1 — there is NO transient
// free/unowned window (freeSeen counts any first-seen that violates it).
// ---------------------------------------------------------------------------
function autoclaimCaptureScript() {
  const MAX = 512;
  window.__dfAutoClaimFirst = {};
  window.__dfAutoClaimFreeSeen = 0;
  window.__dfAutoClaimSamples = 0;
  const note = (nodeId, owner, rev) => {
    if (window.__dfAutoClaimSamples >= MAX) return;
    window.__dfAutoClaimSamples += 1;
    if (nodeId in window.__dfAutoClaimFirst) return;
    window.__dfAutoClaimFirst[nodeId] = { owner: owner, rev: rev };
    if (owner === "" || rev !== "1") window.__dfAutoClaimFreeSeen += 1;
  };
  const scan = (obj) => {
    if (!obj || window.__dfAutoClaimSamples >= MAX) return;
    const rows = [];
    if (Array.isArray(obj.nodes)) rows.push.apply(rows, obj.nodes);
    const ops = Array.isArray(obj.operations) ? obj.operations : [];
    for (const op of ops) {
      if (op && op.op === "upsert" && op.node) rows.push(op.node);
    }
    for (const node of rows) {
      if (!node || typeof node.id !== "string" || node.id.indexOf("canvas:") !== 0) continue;
      const c = node.claim;
      const owner = c && typeof c.owner === "string" ? c.owner : "";
      const rev = c && c.claimRev != null ? String(c.claimRev) : "";
      note(node.id, owner, rev);
    }
    for (const op of ops) {
      if (op && op.op === "claim" && typeof op.nodeId === "string"
          && op.nodeId.indexOf("canvas:") === 0) {
        const owner = typeof op.owner === "string" ? op.owner : "";
        const rev = op.claimRev != null ? String(op.claimRev) : "";
        note(op.nodeId, owner, rev);
      }
    }
  };
  const Real = window.WebSocket;
  window.WebSocket = new Proxy(Real, {
    construct(target, args) {
      const ws = new target(...args);
      // PASSIVE observation only (never drops/delivers): a plain construction-
      // time listener — NO onmessage-setter wrapper, so it can NEVER collide
      // with the R1 m3 frame probe's setter wrapper on the same socket (the
      // setter trick is only needed for delivery-holding, which this probe
      // never does). addEventListener listeners registered here fire for EVERY
      // message regardless of how the app receives frames.
      ws.addEventListener("message", (event) => {
        if (typeof event.data === "string") {
          try { scan(JSON.parse(event.data)); } catch (e) { /* not JSON: ignored */ }
        }
      });
      return ws;
    },
  });
}

// ---------------------------------------------------------------------------
// Browser M3 frame-metadata probe (R1 crash evidence). Installed via
// addInitScript BEFORE the page's first socket, then the page is reloaded so
// the probe wraps the app's WebSocket from the very first frame. METADATA
// ONLY: dir/type/commandId/phase — never payloads, never cookies, never
// nonces. commandIds are browser-minted "cmd-N-<uuid>" (ForestApp
// nextCommandId) — synthetic-safe; every read filters by exact commandId.
// ---------------------------------------------------------------------------
function m3FrameProbeScript() {
  const MAX = 512;
  window.__dfM3Frames = [];
  const push = (rec) => { if (window.__dfM3Frames.length < MAX) window.__dfM3Frames.push(rec); };
  const meta = (o, dir) => {
    if (!o || typeof o !== "object") return null;
    const t = typeof o.type === "string" ? o.type : null;
    if (!t || t.indexOf("m3.") !== 0) return null;
    return {
      dir,
      type: t.slice(0, 32),
      commandId: typeof o.commandId === "string" ? o.commandId.slice(0, 80) : null,
      phase: typeof o.phase === "string" ? o.phase.slice(0, 32) : null,
    };
  };
  const Orig = window.WebSocket;
  if (typeof Orig !== "function") return;
  function Wrapped(url, protocols) {
    const ws = protocols === undefined ? new Orig(url) : new Orig(url, protocols);
    ws.addEventListener("message", (ev) => {
      try {
        const rec = meta(JSON.parse(ev.data), "in");
        if (rec) push(rec);
      } catch (e) { /* non-JSON frame — ignore */ }
    });
    const origSend = ws.send.bind(ws);
    ws.send = function (data) {
      try {
        if (typeof data === "string") {
          const rec = meta(JSON.parse(data), "out");
          if (rec) push(rec);
        }
      } catch (e) { /* non-JSON frame — ignore */ }
      return origSend(data);
    };
    return ws;
  }
  Wrapped.prototype = Orig.prototype;
  // Statics (WebSocket.OPEN etc.) — the app reads them off the global.
  for (const k of Object.getOwnPropertyNames(Orig)) {
    if (k === "prototype") continue;
    try { Wrapped[k] = Orig[k]; } catch (e) { /* read-only static — ignore */ }
  }
  window.WebSocket = Wrapped;
}

async function m3FrameCount(page, dir, type, commandId, phase = null) {
  return page.evaluate(
    ([d, t, c, p]) => (Array.isArray(window.__dfM3Frames) ? window.__dfM3Frames : []).filter(
      (f) => f.dir === d && f.type === t && f.commandId === c
        && (p === null || f.phase === p)).length,
    [dir, type, commandId, phase]);
}

// ---------------------------------------------------------------------------
// Topology-lock overlap barrier (test-only; NO DDL — pg.mjs owns the session
// holder). Evidence predicate: EXACTLY TWO backends with a NON-granted advisory
// lock request in PgStore's exact topology namespace (two-argument form ->
// objsubid=2, classid/objid = the hashtext keys), each blocked by the holder
// per pg_blocking_pids. R1: evidence = pids + exact wait type/event + exact
// blocker containment ONLY — never raw pg_stat_activity rows or query text.
// M5-P2 (review fix — FAIL-CLOSED): M4 management is MANDATORY and ON for this
// case (DF_M4_MANAGE=synthetic), so the M4 worker's IDLE takeManageWork poll
// (-> lockTopology, PgStore:5020) is the ONLY possible pre-submit waiter in
// this namespace (recovery manageAbandoned does NOT take it; DF_M4_EXPLAIN is
// OFF). The baseline is therefore REQUIRED to be EXACTLY ONE stable PID —
// confirmed across TWO consecutive reads, holder-blocked, wait type=Lock /
// event=advisory — and ANY ambiguity (>1 distinct waiter) or TIMEOUT fails
// closed (NEVER returns [] or the current set). During overlap the SAME
// baseline PID must REMAIN and EXACTLY TWO NEW distinct creator backends must
// appear, each holder-blocked with type=Lock / event=advisory, for EXACTLY
// THREE total waiters — NO unknown waiter is tolerated. Overlap proof strength
// UNCHANGED (two creators provably contend on the EXACT lock); the baseline is
// excluded by its CAPTURED PID, never by assumption. No gate weakened.
// ---------------------------------------------------------------------------
function safeForest(value) {
  if (typeof value !== "string" || !/^[a-z0-9-]{1,64}$/.test(value)) {
    throw syntheticErr("plant: refusing unsafe forest id");
  }
  return value;
}

async function topologyWaiters(pg, forest) {
  const out = await pg.sql(
    `SELECT a.pid, coalesce(a.wait_event_type, ''), coalesce(a.wait_event, '') ` +
    `FROM pg_stat_activity a JOIN pg_locks l ON l.pid = a.pid ` +
    `WHERE a.datname = current_database() AND a.pid <> pg_backend_pid() ` +
    `AND l.locktype = 'advisory' AND NOT l.granted AND l.objsubid = 2 ` +
    `AND l.classid = hashtext('darkforest-topology')::oid ` +
    `AND l.objid = hashtext('${safeForest(forest)}')::oid`);
  if (!out.trim()) return [];
  return out.split("\n").filter((l) => l.length > 0).map((l) => l.split("|"));
}

// M5-P2 (FAIL-CLOSED): capture the PRE-SUBMIT topology-waiter baseline. M4
// management is MANDATORY and ON, and the ONLY possible pre-submit waiter in
// this namespace is the M4 worker's idle takeManageWork poll (the worker loop
// is SEQUENTIAL — one poll in flight — so once it blocks on the held lock it
// is STABLE until the holder releases; recovery does NOT take this namespace).
// REQUIRED: EXACTLY ONE baseline PID, confirmed across TWO consecutive reads,
// holder-blocked, wait type=Lock / event=advisory. FAILS CLOSED on ambiguity
// (>1 distinct waiter) or on TIMEOUT — NEVER returns [] or the current set.
async function captureTopologyBaseline(pg, forest, holderPid, { timeoutMs = 10000, pollMs = 150 } = {}) {
  const deadline = Date.now() + timeoutMs;
  let candidate = null; // { pid } confirmed by the PREVIOUS read (two-read stability)
  for (;;) {
    const rows = await topologyWaiters(pg, forest);
    const unique = [...new Set(rows.map((r) => parseInt(r[0], 10)).filter((p) => p > 0 && p !== holderPid))];
    if (unique.length > 1) {
      // >1 pre-submit waiter is structurally impossible with M4 management ON
      // (only the sequential takeManageWork poll takes this namespace). Fail
      // closed on ambiguity rather than guessing which one is the baseline.
      throw syntheticErr(
        `plant: ambiguous topology baseline — ${unique.length} distinct pre-submit waiters ` +
        `(holder=${holderPid}); M4 management is mandatory ON, EXACTLY ONE poll expected`);
    }
    if (unique.length === 1) {
      const pid = unique[0];
      const row = rows.find((r) => parseInt(r[0], 10) === pid);
      if (row && row[1] === "Lock" && row[2] === "advisory") {
        const blockers = await pg.blockingPids(pid);
        if (blockers.includes(holderPid)) {
          if (candidate && candidate.pid === pid) return pid; // TWO consecutive reads: stable
          candidate = { pid };
        } else {
          candidate = null; // present but NOT holder-blocked yet — not a valid baseline
        }
      } else {
        candidate = null; // unexpected wait type/event on the namespace
      }
    } else {
      candidate = null; // 0 waiters — the M4 poll has not blocked yet; keep waiting
    }
    if (Date.now() > deadline) {
      throw syntheticErr(
        `plant: topology baseline never resolved to EXACTLY ONE stable holder-blocked ` +
        `Lock/advisory waiter within ${timeoutMs}ms (holder=${holderPid}; lastDistinct=${unique.length}); ` +
        `M4 management is mandatory ON — refusing to proceed (no timeout acceptance)`);
    }
    await sleep(pollMs);
  }
}

async function waitTwoTopologyBlocked(pg, holderPid, forest, baselinePid, { timeoutMs = 20000, pollMs = 150 } = {}) {
  const deadline = Date.now() + timeoutMs;
  let lastDistinct = 0;
  for (;;) {
    const rows = await topologyWaiters(pg, forest);
    const unique = [...new Set(rows.map((r) => parseInt(r[0], 10)).filter((p) => p > 0 && p !== holderPid))];
    lastDistinct = unique.length;
    // EXACTLY baseline + TWO NEW creators = THREE distinct waiters; the SAME
    // baseline PID must REMAIN; NO unknown waiter is tolerated.
    if (unique.length === 3 && unique.includes(baselinePid)) {
      const creators = unique.filter((p) => p !== baselinePid); // exactly the TWO NEW
      if (creators.length === 2) {
        const allPids = [baselinePid, ...creators];
        const allRows = allPids.map((p) => rows.find((r) => parseInt(r[0], 10) === p));
        // exact wait type=Lock / event=advisory on the baseline AND both creators
        if (allRows.every((r) => r && r[1] === "Lock" && r[2] === "advisory")) {
          const blockers = await Promise.all(allPids.map((p) => pg.blockingPids(p)));
          // holder in EVERY blocker set: baseline + both creators held-blocked
          if (blockers.every((b) => b.includes(holderPid))) {
            const creatorRows = creators.map((p) => rows.find((r) => parseInt(r[0], 10) === p));
            return {
              baselinePid,
              pids: creators,
              waitTypes: creatorRows.map((r) => r[1]),
              waitEvents: creatorRows.map((r) => r[2]),
              blockers: creators.map((_, i) => blockers[i + 1].join("/")), // the TWO creators
              baselineBlockers: blockers[0].join("/"),
            };
          }
        }
      }
    }
    if (Date.now() > deadline) {
      throw syntheticErr(
        `plant: overlap never resolved to EXACTLY baseline(${baselinePid}) + TWO NEW creator backends ` +
        `(holder=${holderPid}; distinctWaitersSeen=${lastDistinct}); unknown waiters are NOT tolerated`);
    }
    await sleep(pollMs);
  }
}

// ---------------------------------------------------------------------------
// Observer ingest events (REAL authenticated POST via E's frozen postIngest;
// DF_INGEST_TOKEN is wired by the dispatcher's in-memory overlay). Shapes
// follow e2e/m3-ingest.md §4 / server/m3-ingest.md §3 (canonical ProducerJson).
// ---------------------------------------------------------------------------
const ev = (id, node, t, kind, data, extra = {}) => ({ id, node, t, kind, data, ...extra });

function observerEvents(cid, uuid, prefix, { child = null, tool = false } = {}) {
  const events = [
    ev(`${prefix}-activity`, cid, T_OBS, "activity",
      { activity: "thinking", activity_summary: `SYNTHETIC-PLANT-OBS-${prefix.toUpperCase()}` }),
  ];
  if (child) {
    events.push(ev(`${prefix}-link`, child, T_OBS + 1, "link", { parent: cid }));
    events.push(ev(`${prefix}-child-activity`, child, T_OBS + 2, "activity",
      { activity: "thinking", activity_summary: "SYNTHETIC-PLANT-CHILD-ACTIVITY" }));
    if (tool) {
      events.push(ev(`${prefix}-child-tool`, child, T_OBS + 3, "tool error", { progress: 1 }, {
        transcript: {
          call_key: "d".repeat(64), tool: "Bash", input: "SYNTHETIC-PLANT-TOOL-IN",
          output: "SYNTHETIC-PLANT-TOOL-OUT", findings: [], is_command: false,
        },
      }));
    }
  }
  return events;
}

// ---------------------------------------------------------------------------
// The case.
// ---------------------------------------------------------------------------
export async function runPlantCase({ server, pg, browser, contexts, recorder, stub, producerToken }) {
  if (!stub || typeof stub.port !== "number") {
    throw syntheticErr("plant: runPlantCase requires the started fake-Canvas stub handle");
  }
  if (typeof server.pid !== "number") {
    throw syntheticErr("plant: server.pid unavailable (server not started?)");
  }
  // The SAME in-memory run token the dispatcher wired as DF_INGEST_TOKEN
  // (never ambient, never argv, never a file — e2e/m3-ingest.md §2.2 parity).
  if (typeof producerToken !== "string" || producerToken.length === 0
      || producerToken.length > 512 || /[\r\n]/.test(producerToken)) {
    throw syntheticErr("runPlantCase: producerToken must be a non-empty synthetic in-memory string (no newlines)");
  }

  // Synthetic cookies logged in ONCE per actor (R1: test-session per-peer
  // budget is 20 burst / 20 per 60s sustained — server/RateLimiter.scala).
  const cookieCache = new Map();
  const cookieFor = async (actor) => {
    if (!cookieCache.has(actor)) cookieCache.set(actor, await loginCookie(server, actor));
    return cookieCache.get(actor);
  };
  // uuid -> expected remote profile (positive binding evidence for S10).
  const expectedBinding = new Map();

  // --- setup: three isolated mounted contexts (ana/ben workers, rae reader) ---
  const anaCtx = await makeContext(browser, server, "ana");
  contexts.push(anaCtx);
  const benCtx = await makeContext(browser, server, "ben");
  contexts.push(benCtx);
  const raeCtx = await makeContext(browser, server, "rae");
  contexts.push(raeCtx);
  const anaPage = await openM2App(anaCtx, server);
  const benPage = await openM2App(benCtx, server);
  const raePage = await openM2App(raeCtx, server);
  // Arm the M3 frame-metadata probe BEFORE any submit (R1 crash evidence):
  // init-script installed, then reload so the probe wraps the app's WebSocket
  // from the very first frame of this page's life.
  await anaPage.addInitScript(m3FrameProbeScript);
  // DRAFT2: the decision-2 first-published wire capture is armed on BOTH
  // creator windows BEFORE any submit (init-script + reload: the capture
  // wraps the app's WebSocket from the very first frame of this page's life).
  await anaPage.addInitScript(autoclaimCaptureScript);
  await anaPage.reload({ waitUntil: "domcontentloaded" });
  await waitForPlantFormVisible(anaPage);
  await benPage.addInitScript(autoclaimCaptureScript);
  await benPage.reload({ waitUntil: "domcontentloaded" });
  await waitForPlantFormVisible(benPage);
  stub.assertAlive("setup");

  // =========================================================================
  // S1 — two simultaneous creators under the topology advisory lock barrier.
  // Deterministic gates (R1): the FIRST create reply is held until every
  // pending-window probe below completes; the worker processes ONE job at a
  // time, so the second creation stays QUEUED while the first reply is held.
  // The first author may be EITHER (assertions are per-actor).
  // =========================================================================
  const headBeforeOverlap = await forestsHead(pg);
  const holder = await pg.openTopologyHolder(FOREST);
  let overlapBlockedDetail = "";
  try {
    // M5-P2 (FAIL-CLOSED): capture the PRE-SUBMIT baseline FIRST — REQUIRED to
    // be EXACTLY ONE stable holder-blocked Lock/advisory waiter (the M4 idle
    // poll; M4 management is mandatory ON). Fails closed on ambiguity/timeout.
    const baselinePid = await captureTopologyBaseline(pg, FOREST, holder.pid);
    // Both workers select (ana gardener, ben scout) BEFORE the barrier.
    await selectPlant(anaPage, "oak", "gardener");
    await selectPlant(benPage, "oak", "scout");
    stub.armCreate({ times: 1, mode: "hold" }); // gate the FIRST create reply
    await submitPlant(anaPage);
    await submitPlant(benPage);
    // PROVE actual overlap: the SAME baseline PID REMAINS and EXACTLY TWO NEW
    // creator backends wait on the EXACT topology advisory lock, each held-
    // blocked by the holder with type=Lock/event=advisory, THREE total waiters,
    // NO unknown waiter — BEFORE the release.
    const blocked = await waitTwoTopologyBlocked(pg, holder.pid, FOREST, baselinePid, { timeoutMs: 20000 });
    overlapBlockedDetail =
      `blockedPids=[${blocked.pids.join(",")}]; baselinePid=${blocked.baselinePid}; ` +
      `baselineBlockers=[${blocked.baselineBlockers}]; ` +
      `waitTypes=[${blocked.waitTypes.join(",")}]; ` +
      `waitEvents=[${blocked.waitEvents.join(",")}]; blockers=[${blocked.blockers.join(",")}]; holder=${holder.pid}`;
    // Release the barrier; both reservations commit.
    await holder.release();
  } catch (err) {
    try { await holder.terminate(); } catch { /* best effort */ }
    recorder.record("plant-overlap-two-blocked-backends", false, safeErrBrief(err));
    throw err; // fail-closed: the overlap evidence is mandatory
  }
  // Recorded EXACTLY ONCE (R1): the success detail is recorded only AFTER the
  // barrier release succeeded (a release failure takes the catch path instead).
  recorder.record("plant-overlap-two-blocked-backends", true, overlapBlockedDetail);

  // Both pending rows + UI pendings (canonical ids), then the first create
  // dispatched with the gate holding. Positive per-UUID ledger/SQL conditions
  // are checked BEFORE the gate opens (R1).
  const anaRowRes = await boundedWait(async () => (await pendingCreationRow(pg, "ana")) || false,
    "ana pending creation reserved", { timeoutMs: 15000 });
  const benRowRes = await boundedWait(async () => (await pendingCreationRow(pg, "ben")) || false,
    "ben pending creation reserved", { timeoutMs: 15000 });
  const anaPending = anaRowRes.ok ? anaRowRes.value : null;
  const benPending = benRowRes.ok ? benRowRes.value : null;
  const anaUiRes = await waitPendingUi(anaPage, { timeoutMs: 6000 }).then((v) => v, (e) => ({ ok: false, error: safeErrBrief(e) }));
  const benUiRes = await waitPendingUi(benPage, { timeoutMs: 6000 }).then((v) => v, (e) => ({ ok: false, error: safeErrBrief(e) }));
  const dispatched = await boundedWait(async () => {
    const anaP = await pendingCreationRow(pg, "ana");
    const benP = await pendingCreationRow(pg, "ben");
    const first = (anaP && anaP.dispatchState === "dispatched") ? anaP
      : (benP && benP.dispatchState === "dispatched") ? benP : null;
    return first && stub.heldUuids().includes(first.uuid) ? { first, anaP, benP } : false;
  }, "first create dispatched and gate holding", { timeoutMs: 8000 });

  let authorOnlyOk = false;
  let authorOnlyDetail = "";
  let claimPendingOk = false;
  let claimPendingDetail = "";
  let preReleaseOk = false;
  {
    let anaClient = null;
    let benClient = null;
    let raeClient = null;
    let m1Client = null;
    try {
      const anaS = await m3Session(server, "ana", cookieFor, { handshakeMs: 5000 });
      const benS = await m3Session(server, "ben", cookieFor, { handshakeMs: 5000 });
      const raeS = await m3Session(server, "rae", cookieFor, { handshakeMs: 5000 });
      const m1S = await m1Session(server, "ana", cookieFor);
      anaClient = anaS.client; benClient = benS.client; raeClient = raeS.client; m1Client = m1S.client;
      const anaCmd = anaPending ? await commandIdForUuid(pg, anaPending.uuid) : null;
      // All four probes run WHILE the first reply is gated (parallel, bounded
      // tight enough to finish inside DF_M3_CANVAS_TIMEOUT_MS).
      const [anaOwn, benForeign, raeForeign, claimRes] = await Promise.all([
        anaCmd
          ? m3Request(anaS.client, m3StatusFrame(anaCmd), anaCmd, { timeoutMs: 5000 })
              .then((f) => f, () => ({ type: "probe-error" }))
          : Promise.resolve(null),
        anaCmd
          ? m3Request(benS.client, m3StatusFrame(anaCmd), anaCmd, { timeoutMs: 5000 })
              .then((f) => f, () => ({ type: "probe-error" }))
          : Promise.resolve(null),
        anaCmd
          ? m3Request(raeS.client, m3StatusFrame(anaCmd), anaCmd, { timeoutMs: 5000 })
              .then((f) => f, () => ({ type: "probe-error" }))
          : Promise.resolve(null),
        anaPending
          ? m1Claim(m1S.client, "plant-pending-claim-1", `canvas:${anaPending.uuid}`, "0", { timeoutMs: 5000 })
              .then((f) => f, () => ({ outcome: "probe-error" }))
          : Promise.resolve(null),
      ]);
      const rejectedExact = (f) => !!f && f.type === "m3.rejected" && f.code === "unavailable"
        && JSON.stringify(Object.keys(f).sort()) === JSON.stringify(["code", "commandId", "type", "v"]);
      // Author sees its OWN pending phase + canonical id.
      const ownOk = !!anaOwn && anaPending !== null && anaOwn.type === "m3.result"
        && anaOwn.phase === "pending" && anaOwn.canvasId === `canvas:${anaPending.uuid}`;
      // Foreign (ben) and reader (rae) see NOTHING about ana's command.
      const foreignOk = rejectedExact(benForeign) && rejectedExact(raeForeign);
      const noDisclosure = anaPending !== null
        && !JSON.stringify([benForeign, raeForeign]).includes(anaPending.uuid);
      const publicRows = anaPending ? await publicRowCount(pg, `canvas:${anaPending.uuid}`) : -1;
      const uiOk = anaUiRes.ok && benUiRes.ok
        && (anaPending === null || anaUiRes.value === `canvas:${anaPending.uuid}`)
        && (benPending === null || benUiRes.value === `canvas:${benPending.uuid}`);
      authorOnlyOk = ownOk && foreignOk && noDisclosure && publicRows === 0 && uiOk;
      authorOnlyDetail = `own=${anaOwn ? anaOwn.type : "n/a"}; phase=${anaOwn?.phase ?? "n/a"}; ` +
        `foreignRejected=${rejectedExact(benForeign) && rejectedExact(raeForeign)}; ` +
        `noDisclosure=${noDisclosure}; publicRows=${publicRows}; uiOk=${uiOk}; ` +
        `anaUuid=${anaPending?.uuid ?? "n/a"}; benUuid=${benPending?.uuid ?? "n/a"}`;

      // Claim attempt on the PENDING canonical id through the REAL M1 socket.
      const claimAudit = await auditCountForCommand(pg, "plant-pending-claim-1");
      const claimConvs = anaPending ? await conversationCount(pg, `canvas:${anaPending.uuid}`) : -1;
      claimPendingOk = !!claimRes && claimRes.outcome === "unavailable" && claimAudit === 0
        && anaPending !== null && claimConvs === 0;
      claimPendingDetail = `outcome=${claimRes?.outcome ?? "n/a"}; audit=${claimAudit}; conversations=${claimConvs}`;

      // Positive per-UUID conditions BEFORE the gate opens (R1): both pending
      // rows distinct; ONLY the first job dispatched (creates=1, lookups=0);
      // exactly one reply gated.
      const ledgerAtGate = stub.ledger();
      preReleaseOk = dispatched.ok && anaPending !== null && benPending !== null
        && anaPending.uuid !== benPending.uuid
        && ledgerAtGate.creates === 1 && ledgerAtGate.lookups === 0
        && stub.heldUuids().length === 1
        && stub.heldUuids().includes(dispatched.value.first.uuid);
      if (anaPending) expectedBinding.set(anaPending.uuid, "gardener");
      if (benPending) expectedBinding.set(benPending.uuid, "scout");
    } catch (err) {
      authorOnlyDetail = `author-only probe phase failed: ${safeErrBrief(err)}`;
      claimPendingDetail = `pending-claim phase failed: ${safeErrBrief(err)}`;
    } finally {
      // The gate ALWAYS opens (no deadlocked worker on any path); verdicts
      // above were computed against the held state.
      stub.releaseHeld();
      try { anaClient?.close(); } catch { /* synchronous close */ }
      try { benClient?.close(); } catch { /* synchronous close */ }
      try { raeClient?.close(); } catch { /* synchronous close */ }
      try { m1Client?.close(); } catch { /* synchronous close */ }
    }
  }
  recorder.record("plant-pending-canonical-author-only", authorOnlyOk, authorOnlyDetail);
  recorder.record("plant-pending-unclaimable-no-public-row", claimPendingOk, claimPendingDetail);

  // Both creations settle: the first via the released accept, the second
  // dispatched AFTER the first settles (worker ONE job at a time) and accepted
  // normally. UI settle folds into the SINGLE record (R1: no late re-records).
  const anaSettled = await boundedWait(async () => {
    const r = await creationRowByUuid(pg, anaPending?.uuid ?? "0");
    return r && r.phase === "confirmed" ? r : false;
  }, "ana creation confirmed", { timeoutMs: 25000 });
  const benSettled = await boundedWait(async () => {
    const r = await creationRowByUuid(pg, benPending?.uuid ?? "0");
    return r && r.phase === "confirmed" ? r : false;
  }, "ben creation confirmed", { timeoutMs: 25000 });
  const anaUiConfirmed = await waitStateUi(anaPage, "confirmed", { timeoutMs: 15000 }).then(() => true, () => false);
  const benUiConfirmed = await waitStateUi(benPage, "confirmed", { timeoutMs: 15000 }).then(() => true, () => false);
  const overlapLedger = stub.ledger();
  const anaCid = anaPending ? `canvas:${anaPending.uuid}` : null;
  const benCid = benPending ? `canvas:${benPending.uuid}` : null;
  const distinct = anaPending !== null && benPending !== null && anaPending.uuid !== benPending.uuid
    && UUID_RE.test(anaPending.uuid) && UUID_RE.test(benPending.uuid);
  const overlapSql = distinct
    && (await conversationCount(pg, anaCid)) === 1
    && (await conversationCount(pg, benCid)) === 1
    && (await nodeCount(pg, anaCid)) === 1 && (await nodeFlatCount(pg, anaCid)) === 1
    && (await nodeCount(pg, benCid)) === 1 && (await nodeFlatCount(pg, benCid)) === 1;
  const anaCmdId = anaPending ? await commandIdForUuid(pg, anaPending.uuid) : null;
  const benCmdId = benPending ? await commandIdForUuid(pg, benPending.uuid) : null;
  // M5 decision-2: EVERY confirmed creation is born owner=creator at rev 1 —
  // ONE confirmed audit 0->1 per command, the single `create` journal row
  // carries rev_before 0 / rev_after 1 / owner_after the creator, NO synthetic
  // claim audit/receipt exists, and the head advanced EXACTLY +2 (one bump per
  // creation — folded into the overlap verdict below, recorded ONCE).
  const anaAutoRev = await conversationOwnerRev(pg, anaCid ?? "0");
  const benAutoRev = await conversationOwnerRev(pg, benCid ?? "0");
  const anaJournalRow = await journalCreateRow(pg, anaCid ?? "0");
  const benJournalRow = await journalCreateRow(pg, benCid ?? "0");
  const anaConfirmedAudit = anaCmdId ? await auditRowForCommandKind(pg, anaCmdId, "confirmed") : null;
  const benConfirmedAudit = benCmdId ? await auditRowForCommandKind(pg, benCmdId, "confirmed") : null;
  const anaClaimedAudits = anaCmdId ? await auditCountForCommand(pg, anaCmdId, ["claimed"]) : -1;
  const benClaimedAudits = benCmdId ? await auditCountForCommand(pg, benCmdId, ["claimed"]) : -1;
  const autoClaimSql = anaAutoRev?.owner === "ana" && anaAutoRev?.rev === "1"
    && benAutoRev?.owner === "ben" && benAutoRev?.rev === "1"
    && anaJournalRow?.revBefore === "0" && anaJournalRow?.revAfter === "1"
    && anaJournalRow?.ownerAfter === "ana"
    && benJournalRow?.revBefore === "0" && benJournalRow?.revAfter === "1"
    && benJournalRow?.ownerAfter === "ben"
    && JSON.stringify(anaConfirmedAudit) === JSON.stringify(["confirmed", "0", "1"])
    && JSON.stringify(benConfirmedAudit) === JSON.stringify(["confirmed", "0", "1"])
    && anaClaimedAudits === 0 && benClaimedAudits === 0;
  const overlapOk = distinct && overlapSql && anaSettled.ok && benSettled.ok
    && anaUiConfirmed && benUiConfirmed && preReleaseOk && autoClaimSql
    && overlapLedger.perUuid[anaPending?.uuid]?.creates === 1
    && overlapLedger.perUuid[benPending?.uuid]?.creates === 1
    && overlapLedger.perUuid[anaPending?.uuid]?.lookups === 0
    && overlapLedger.perUuid[benPending?.uuid]?.lookups === 0
    && overlapLedger.perUuid[anaPending?.uuid]?.effect === true
    && overlapLedger.perUuid[benPending?.uuid]?.effect === true
    && (await auditCountForCommand(pg, anaCmdId ?? "0", ["planted"])) === 1
    && (await auditCountForCommand(pg, anaCmdId ?? "0", ["confirmed"])) === 1
    && (await auditCountForCommand(pg, benCmdId ?? "0", ["planted"])) === 1
    && (await auditCountForCommand(pg, benCmdId ?? "0", ["confirmed"])) === 1
    && (await journalCountFor(pg, anaCid ?? "0", "create")) === 1
    && (await journalCountFor(pg, benCid ?? "0", "create")) === 1
    && (await forestsHead(pg)) === headBeforeOverlap + 2;
  recorder.record("plant-overlap-distinct-uuids-effects", !!overlapOk,
    `ana=${anaPending?.uuid ?? "n/a"}; ben=${benPending?.uuid ?? "n/a"}; ` +
    `ledger(ana)=${JSON.stringify(overlapLedger.perUuid[anaPending?.uuid] ?? null)}; ` +
    `ledger(ben)=${JSON.stringify(overlapLedger.perUuid[benPending?.uuid] ?? null)}; ` +
    `head=${headBeforeOverlap}->${await forestsHead(pg)}; preRelease=${preReleaseOk}; ` +
    `uiConfirmed=${anaUiConfirmed}/${benUiConfirmed}; settled=${anaSettled.ok}/${benSettled.ok}; ` +
    `autoClaimSql=${autoClaimSql}; anaOwnerRev=${JSON.stringify(anaAutoRev)}; ` +
    `benOwnerRev=${JSON.stringify(benAutoRev)}; anaJournal=${JSON.stringify(anaJournalRow)}; ` +
    `benJournal=${JSON.stringify(benJournalRow)}`);

  // =========================================================================
  // M5 decision-2 (NEW id): FIRST-VISIBLE live owner/rev evidence — the actual
  // mounted UI, not only SQL. In BEN's window (a DIFFERENT user from the ana-side
  // creator) both confirmed creation roots render as real DOM rows (bounded
  // virtualization-aware PAN, same discipline as plant-teammate-live-dom: each
  // step << BandRows=40, no window refetch, no fixed sleeps); each root is then
  // SELECTED and its LIVE owner badge read: creator's own root shows owner =
  // the creator at rev 1 (distinct creators; auto-claim, no rev-0 window).
  // DRAFT2 (coordinator directive): the draft1 "first-visible" used only LATER
  // DOM sampling — the FIRST PUBLISHED owner/rev of BOTH newly visible roots
  // is now ALSO captured from the REAL initial projection/window updates: the
  // passive per-page wire capture (armed in setup, BEFORE any submit) records
  // the first-seen row of every `canvas:` root on BOTH creator windows: the
  // first published record ALREADY carries owner = the creator at rev 1 — no
  // transient free/unowned window exists (freeSeen === 0). Restricted
  // synthetic metadata only (canvas:<uuid> row ids, actor names, rev strings,
  // bounded counts) — never sensitive material. DOM + SQL evidence is kept.
  // =========================================================================
  {
    let firstVisibleOk = false;
    let firstVisibleDetail = "";
    try {
      let found = false;
      for (let step = 0; step < 6 && !found; step++) {
        const ids = await domRowIds(benPage);
        if (ids.includes(anaCid) && ids.includes(benCid)) { found = true; break; }
        if (step < 5) { await dragPanRows(benPage, 2); await settleCamera(benPage); }
      }
      const liveBadge = async (cid) => {
        if (!cid) return null;
        await benPage.click(`[data-node="${safeId(cid)}"]`);
        const r = await boundedWait(async () => {
          const b = await badgeOf(benPage, cid);
          return b && b.rev !== null ? b : false;
        }, `live badge rendered for the creation root`, { timeoutMs: 10000 });
        return r.ok ? r.value : null;
      };
      const anaBadge = found ? await liveBadge(anaCid) : null;
      const benBadge = found ? await liveBadge(benCid) : null;
      // DRAFT2: the first-published wire capture (bounded wait: both roots' 
      // first-seen records must exist on BOTH windows by now — the DOM badge
      // reads already converged on the same projection).
      const captureOf = async (page) => {
        const r = await boundedWait(async () => {
          const cap = await page.evaluate(() => ({
            first: window.__dfAutoClaimFirst ?? {},
            freeSeen: window.__dfAutoClaimFreeSeen ?? -1,
            samples: window.__dfAutoClaimSamples ?? 0,
          }));
          return cap.first && cap.first[anaCid] && cap.first[benCid] ? cap : false;
        }, "first-published wire capture for both creation roots", { timeoutMs: 10000 });
        return r.ok ? r.value : null;
      };
      const anaCap = await captureOf(anaPage);
      const benCap = await captureOf(benPage);
      const wireOwnerRev = (cap, cid, owner) =>
        !!cap && cap.first?.[cid]?.owner === owner && cap.first?.[cid]?.rev === "1";
      const wireOk = wireOwnerRev(anaCap, anaCid, "ana") && wireOwnerRev(anaCap, benCid, "ben")
        && wireOwnerRev(benCap, anaCid, "ana") && wireOwnerRev(benCap, benCid, "ben")
        && anaCap?.freeSeen === 0 && benCap?.freeSeen === 0;
      firstVisibleOk = found && anaBadge?.rev === "1" && anaBadge?.owner === "ana"
        && benBadge?.rev === "1" && benBadge?.owner === "ben"
        && anaAutoRev?.owner === "ana" && anaAutoRev?.rev === "1"
        && benAutoRev?.owner === "ben" && benAutoRev?.rev === "1"
        && wireOk;
      firstVisibleDetail = `found=${found}; anaBadge=${JSON.stringify(anaBadge)}; ` +
        `benBadge=${JSON.stringify(benBadge)}; sqlOwnerRev=${JSON.stringify(anaAutoRev)}/` +
        `${JSON.stringify(benAutoRev)}; wireFirstSeen(ana)=${JSON.stringify(anaCap?.first?.[anaCid] ?? null)}/` +
        `${JSON.stringify(benCap?.first?.[anaCid] ?? null)}; ` +
        `wireFirstSeen(ben)=${JSON.stringify(anaCap?.first?.[benCid] ?? null)}/` +
        `${JSON.stringify(benCap?.first?.[benCid] ?? null)}; ` +
        `wireFreeSeen=${anaCap?.freeSeen ?? "n/a"}/${benCap?.freeSeen ?? "n/a"}; wireOk=${wireOk}`;
    } catch (err) {
      firstVisibleDetail = `first-visible phase failed: ${safeErrBrief(err)}`;
    }
    recorder.record("plant-autoclaim-first-visible-owner-rev1", firstVisibleOk, firstVisibleDetail);
  }

  // =========================================================================
  // S2 — timeout AFTER remote success: the stub RECORDS the create and GATES
  // the ack (never released); the worker's action phase times out
  // (DF_M3_CANVAS_TIMEOUT_MS), then the read-only lookup by the SAME uuid
  // finds the recorded effect and settles Confirmed. NO second create, ever.
  // =========================================================================
  {
    stub.armCreate({ times: 1, mode: "hold" });
    stub.setLookupSilent(false);
    const receiptsBeforeTimeout = await receiptsCount(pg);
    await submitPlant(anaPage);
    const row = await boundedWait(async () => {
      const r = await pendingCreationRow(pg, "ana");
      return r && r.dispatchState === "dispatched" ? r : false;
    }, "timeout-scenario creation dispatched", { timeoutMs: 8000 });
    const uuid = row.ok ? row.value.uuid : null;
    if (uuid) expectedBinding.set(uuid, "gardener");
    const dispatchedAttempts = row.ok ? row.value.attempts : null;
    const settled = await boundedWait(async () => {
      const r = await creationRowByUuid(pg, uuid ?? "0");
      return r && r.phase === "confirmed" ? r : false;
    }, "timeout creation confirmed via lookup", { timeoutMs: 25000 });
    // Author UI settles to confirmed through the bounded status poll — folded
    // into the single record (R1).
    const uiOk = await waitStateUi(anaPage, "confirmed", { timeoutMs: 15000 }).then(() => true, () => false);
    const entry = stub.entry(uuid);
    // M5 decision-2: the DELAYED (lookup-reconciled) confirmation lands the
    // SAME exclusive auto-claim for the ORIGINAL requester: owner=creator
    // rev 1, confirmed audit 0->1, journal create 0->1 owner_after creator,
    // NO synthetic claim receipt (`claimed` audit 0; receipts unchanged by
    // the recovery). The original requester is HELD — no implicit takeover
    // or lease by the worker, the lookup or any other actor.
    const cidTimeout = uuid ? `canvas:${uuid}` : "0";
    const cmdTimeout = uuid ? await commandIdForUuid(pg, uuid) : null;
    const convTimeout = await conversationOwnerRev(pg, cidTimeout);
    const journalTimeout = await journalCreateRow(pg, cidTimeout);
    const confirmedAuditTimeout = cmdTimeout
      ? await auditRowForCommandKind(pg, cmdTimeout, "confirmed") : null;
    const claimedAuditsTimeout = cmdTimeout
      ? await auditCountForCommand(pg, cmdTimeout, ["claimed"]) : -1;
    const receiptsAfterTimeout = await receiptsCount(pg);
    const autoClaimTimeout = settled.ok
      && convTimeout?.owner === "ana" && convTimeout?.rev === "1"
      && journalTimeout?.revBefore === "0" && journalTimeout?.revAfter === "1"
      && journalTimeout?.ownerAfter === "ana"
      && JSON.stringify(confirmedAuditTimeout) === JSON.stringify(["confirmed", "0", "1"])
      && claimedAuditsTimeout === 0
      && receiptsAfterTimeout === receiptsBeforeTimeout;
    const ok = row.ok && dispatchedAttempts === 1 && settled.ok && uiOk
      && entry?.creates === 1 && entry?.lookups === 1 && entry?.effect === true
      && autoClaimTimeout;
    recorder.record("plant-timeout-lookup-same-uuid-confirmed", ok,
      `uuid=${uuid}; attempts=${dispatchedAttempts}; stub=${JSON.stringify(entry)}; ` +
      `settled=${settled.ok}; uiOk=${uiOk}; autoClaim=${autoClaimTimeout}; ` +
      `ownerRev=${JSON.stringify(convTimeout)}; journal=${JSON.stringify(journalTimeout)}; ` +
      `receipts=${receiptsBeforeTimeout}->${receiptsAfterTimeout}`);
    stub.clearDirectives();
  }

  // =========================================================================
  // S3 — response-first, then observer POST (ben): the accept reply is GATED
  // until the exact row+uuid is captured (R1: no missed instantaneous reply),
  // then released; ONLY THEN do the real authenticated ingest events arrive.
  // =========================================================================
  const receiptsBeforeObs = await receiptsCount(pg);
  {
    stub.armCreate({ times: 1, mode: "hold" });
    await submitPlant(benPage);
    const row = await boundedWait(async () => {
      const r = await pendingCreationRow(pg, "ben");
      return r && r.dispatchState === "dispatched" && stub.heldUuids().includes(r.uuid) ? r : false;
    }, "response-first creation dispatched and gated", { timeoutMs: 8000 });
    const uuid = row.ok ? row.value.uuid : null;
    if (uuid) expectedBinding.set(uuid, "scout");
    const cid = `canvas:${uuid}`;
    // Gate opens ONLY after the exact row+uuid was captured: the accepted
    // reply goes out NOW, strictly BEFORE any ingest POST (ordering proof).
    stub.releaseHeld();
    const confirmed = await boundedWait(async () => {
      const r = await creationRowByUuid(pg, uuid ?? "0");
      return r && r.phase === "confirmed" ? r : false;
    }, "response-first creation confirmed", { timeoutMs: 20000 });
    const postStatus = confirmed.ok
      ? await postIngest(server, producerToken, observerEvents(cid, uuid, "plg-rsp"), { auth: true })
      : null;
    const obsRows = confirmed.ok
      ? await boundedWait(async () => {
          const n = await nodeEventCount(pg, cid);
          return n >= 1 ? n : false;
        }, "response-first observer rows materialized", { timeoutMs: 15000 })
      : { ok: false };
    const conv = confirmed.ok ? await conversationOwnerRev(pg, cid) : null;
    const ledger = stub.entry(uuid);
    // M5 decision-2: the response-first confirmation lands the SAME exclusive
    // auto-claim for the ORIGINAL requester (ben) — owner=creator rev 1 (the
    // earlier "owner NULL rev 0" acceptance is superseded; every other
    // assertion of this id is preserved verbatim).
    const ok = confirmed.ok && postStatus === 204 && obsRows.ok
      && conv?.owner === "ben" && conv?.rev === "1"
      && ledger?.creates === 1 && ledger?.lookups === 0 && ledger?.effect === true;
    recorder.record("plant-response-first-observer-post", ok,
      `uuid=${uuid}; post=${postStatus}; nodeEvents=${obsRows.ok ? obsRows.value : "n/a"}; ` +
      `conv=${JSON.stringify(conv)}; stub=${JSON.stringify(ledger)}; settled=${confirmed.ok}`);

    // =========================================================================
    // M5 decision-2 SUPERSET (replaces the OBSOLETE plant-claim-confirmed-rev0;
    // e2e/m3-plant.md rev-M5): the confirmed creation is born EXCLUSIVELY
    // claimed by the ORIGINAL requester (ben) at rev 1 — ONE confirmed audit
    // 0->1, the single create journal row 0->1 owner_after=creator, NO
    // synthetic claim submission (no receipt, no `claimed` audit), ONE head
    // bump. Then the ORDINARY rules at the fresh revision, all under one
    // recorded verdict: explicit owner release -> rev 2 (owner cleared);
    // same-input replay under the original command id must NEVER re-claim and
    // must NEVER duplicate a remote effect; a fresh claim by ANOTHER actor
    // (ana) at rev 2 -> rev 3. No implicit takeover/lease anywhere in the
    // cycle; a release is the ONLY path off an owned revision.
    // =========================================================================
    let cycleOk = false;
    let cycleDetail = "";
    let m1Ben = null;
    let m1Ana = null;
    let m3Ben = null;
    try {
      const cmdId = await commandIdForUuid(pg, uuid);
      // (1) The auto-claim record itself: audit 0->1, journal 0->1 creator,
      //     no `claimed` audit, and NO receipt written by the auto-claim
      //     (receipts unchanged since the scenario start).
      const confirmedAudit = cmdId ? await auditRowForCommandKind(pg, cmdId, "confirmed") : null;
      const claimedAudits = cmdId ? await auditCountForCommand(pg, cmdId, ["claimed"]) : -1;
      const journalRow = await journalCreateRow(pg, cid);
      const receiptsAtConfirm = await receiptsCount(pg);
      const autoOk = confirmed.ok
        && conv?.owner === "ben" && conv?.rev === "1"
        && JSON.stringify(confirmedAudit) === JSON.stringify(["confirmed", "0", "1"])
        && claimedAudits === 0
        && journalRow?.revBefore === "0" && journalRow?.revAfter === "1"
        && journalRow?.ownerAfter === "ben"
        && receiptsAtConfirm === receiptsBeforeObs; // auto-claim + ingest wrote NO receipt
      // (2) EXPLICIT owner release by the owner at rev 1 -> rev 2, cleared.
      const sBen = await m1Session(server, "ben", cookieFor);
      m1Ben = sBen.client;
      const release = await m1Command(m1Ben, "plg-m5-release-1", frameRelease(cid, "1"));
      const afterRelease = await conversationOwnerRev(pg, cid);
      const releaseAudit = await auditRowForCommandKind(pg, "plg-m5-release-1", "released");
      const releaseOk = release.outcome === "released"
        && afterRelease?.owner === "" && afterRelease?.rev === "2"
        && JSON.stringify(releaseAudit) === JSON.stringify(["released", "1", "2"]);
      // (3) Same-input replay under the ORIGINAL creation command id: the
      //     recorded outcome replays; NO re-claim (owner stays cleared at
      //     rev 2), NO new job (attempts unchanged), NO duplicate remote
      //     effect (stub ledger frozen).
      const ledgerBeforeReplay = stub.ledger();
      const s3Ben = await m3Session(server, "ben", cookieFor);
      m3Ben = s3Ben.client;
      const replay = await m3Request(m3Ben, m3PlantFrame(cmdId ?? "0", "oak", "scout"), cmdId ?? "0");
      const afterReplay = await conversationOwnerRev(pg, cid);
      const ledgerAfterReplay = stub.ledger();
      const attemptsAfterReplay = uuid ? (await creationRowByUuid(pg, uuid))?.attempts : -1;
      const replayOk = replay.type === "m3.result" && replay.replayed === true
        && replay.phase === "confirmed" && replay.canvasId === cid
        && afterReplay?.owner === "" && afterReplay?.rev === "2"
        && ledgerAfterReplay.creates === ledgerBeforeReplay.creates
        && ledgerAfterReplay.lookups === ledgerBeforeReplay.lookups
        && attemptsAfterReplay === 1;
      // (4) A FRESH claim by ANOTHER actor at rev 2 -> rev 3 (ordinary rules
      //     at the fresh revision; NEVER a replay-driven reclaim).
      const sAna = await m1Session(server, "ana", cookieFor);
      m1Ana = sAna.client;
      const claim = await m1Command(m1Ana, "plg-m5-reclaim-1", frameClaim(cid, "2"));
      const afterClaim = await conversationOwnerRev(pg, cid);
      const claimAudit = await auditRowForCommandKind(pg, "plg-m5-reclaim-1", "claimed");
      const claimOk = claim.outcome === "claimed"
        && afterClaim?.owner === "ana" && afterClaim?.rev === "3"
        && JSON.stringify(claimAudit) === JSON.stringify(["claimed", "2", "3"]);
      cycleOk = autoOk && releaseOk && replayOk && claimOk;
      cycleDetail = `auto=${autoOk} (audit=${JSON.stringify(confirmedAudit)}, ` +
        `journal=${JSON.stringify(journalRow)}, receiptsAtConfirm=${receiptsAtConfirm}); ` +
        `release=${releaseOk} (owner='${afterRelease?.owner ?? "n/a"}' rev=${afterRelease?.rev ?? "n/a"}); ` +
        `replay=${replayOk} (replayed=${String(replay.replayed ?? "n/a")}, attempts=${attemptsAfterReplay}); ` +
        `claim=${claimOk} (rev=${afterClaim?.rev ?? "n/a"})`;
    } catch (err) {
      cycleDetail = `auto-claim cycle failed: ${safeErrBrief(err)}`;
    } finally {
      try { m1Ben?.close(); } catch { /* synchronous close */ }
      try { m1Ana?.close(); } catch { /* synchronous close */ }
      try { m3Ben?.close(); } catch { /* synchronous close */ }
    }
    recorder.record("plant-autoclaim-rev1-release-replay-reclaim", cycleOk, cycleDetail);

    // Telemetry invariance: ingest NEVER writes owner/claim_rev/receipts/claim
    // audit, and the decision-2 auto-claim NEVER writes a receipt. The overlap
    // (ana) creation keeps its confirmation-time auto-claim state (owner ana
    // rev 1 — telemetry must not move it); the receipts delta is EXACTLY the
    // two explicit M1 commands of the cycle above (ben release + ana reclaim):
    // the auto-claim and the replayed plant wrote NO receipt.
    const anaConv = await conversationOwnerRev(pg, anaCid ?? "0");
    const anaAuditKinds = await auditKindsForConversation(pg, anaCid ?? "0");
    const receiptsAfterObs = await receiptsCount(pg);
    const telemetryOk = anaConv?.owner === "ana" && anaConv?.rev === "1"
      && receiptsAfterObs === receiptsBeforeObs + 2 // ben release + ana reclaim ONLY
      && anaAuditKinds.every((k) => k === "planted" || k === "confirmed");
    recorder.record("plant-telemetry-preserves-rev-owner", telemetryOk,
      `anaOwner=${anaConv?.owner ?? "n/a"}; anaRev=${anaConv?.rev ?? "n/a"}; ` +
      `receipts ${receiptsBeforeObs}->${receiptsAfterObs}; anaAuditKinds=${JSON.stringify(anaAuditKinds)}`);
    stub.clearDirectives();
  }

  // =========================================================================
  // S4 — observer-FIRST (ana): the stub HOLDS the create; real authenticated
  // POST events (matching UUID + linked child) land while the create is gated;
  // the gate opens ONLY after the staged count is exact (R1) — the accept then
  // confirms. History + linked child must be visible AFTER confirmation.
  // =========================================================================
  {
    stub.armCreate({ times: 1, mode: "hold" });
    stub.setLookupSilent(false);
    await submitPlant(anaPage);
    const row = await boundedWait(async () => {
      const r = await pendingCreationRow(pg, "ana");
      return r && r.dispatchState === "dispatched" && stub.heldUuids().includes(r.uuid) ? r : false;
    }, "observer-first creation dispatched and gated", { timeoutMs: 8000 });
    const uuid = row.ok ? row.value.uuid : null;
    if (uuid) expectedBinding.set(uuid, "gardener");
    const cid = `canvas:${uuid}`;
    const child = "session:synthetic-plant-child";
    // POST WHILE the stub holds the create (effect recorded, ack gated).
    const postStatus = row.ok
      ? await postIngest(server, producerToken,
          observerEvents(cid, uuid, "plg-obs", { child, tool: true }), { auth: true })
      : null;
    const staged = postStatus === 204
      ? await boundedWait(async () => {
          const evs = await pg.count(`SELECT count(*) FROM ingest_events WHERE forest_id = '${FOREST}' ` +
            `AND event_id LIKE 'plg-obs%'`);
          return evs === 4 ? true : false; // activity + link + child-activity + child-tool
        }, "observer-first events staged pre-confirm", { timeoutMs: 10000 })
      : { ok: false };
    const noEarlyPublic = row.ok ? (await publicRowCount(pg, cid)) === 0 : false;
    // Gate opens ONLY after the staged events are exact (R1): the accept
    // confirms now (whichever response arrives first confirms it once).
    stub.releaseHeld();
    const confirmed = await boundedWait(async () => {
      const r = await creationRowByUuid(pg, uuid ?? "0");
      return r && r.phase === "confirmed" ? r : false;
    }, "observer-first creation confirmed", { timeoutMs: 20000 });
    // History + linked child AFTER confirmation (bridge backfill + projection).
    const histOk = confirmed.ok
      ? await boundedWait(async () => {
          const rootRows = await nodeEventCount(pg, cid);
          const childRows = await nodeEventCount(pg, child);
          return rootRows >= 1 && childRows >= 1 ? { rootRows, childRows } : false;
        }, "observer-first history materialized", { timeoutMs: 15000 })
      : { ok: false };
    const childNode = confirmed.ok
      ? await boundedWait(async () => {
          const n = await childOfCount(pg, cid);
          return n >= 1 ? n : false;
        }, "linked child projected under root", { timeoutMs: 10000 })
      : { ok: false };
    const rawHist = confirmed.ok
      ? await freshHistoryRead(server, "ana", cid).catch(() => null)
      : null;
    const ledger = stub.entry(uuid);
    const conv = confirmed.ok ? await conversationOwnerRev(pg, cid) : null;
    // M5 decision-2: the observer-first (staged-events) confirmation lands the
    // SAME exclusive auto-claim for the ORIGINAL requester (ana) — owner =
    // creator rev 1 (the earlier "owner NULL rev 0" acceptance is superseded;
    // every other assertion of this id is preserved verbatim).
    const ok = postStatus === 204 && staged.ok && noEarlyPublic && confirmed.ok
      && histOk.ok && childNode.ok && rawHist && Array.isArray(rawHist.rows) && rawHist.rows.length >= 1
      && conv?.owner === "ana" && conv?.rev === "1"
      && ledger?.creates === 1 && ledger?.lookups === 0 && ledger?.effect === true;
    recorder.record("plant-observer-first-history-after-confirm", ok,
      `uuid=${uuid}; post=${postStatus}; staged=${staged.ok}; noEarlyPublic=${noEarlyPublic}; ` +
      `hist=${JSON.stringify(histOk.value ?? null)}; child=${JSON.stringify(childNode.value ?? null)}; ` +
      `rawRows=${rawHist?.rows?.length ?? "n/a"}; conv=${JSON.stringify(conv)}; stub=${JSON.stringify(ledger)}`);

    // =========================================================================
    // M5 decision-2 (NEW id): non-owner conflict/release/management denial with
    // ZERO effects on the auto-claimed conversation (owner ana rev 1): a
    // teammate's fresh claim -> alreadyClaimed (no change), a non-owner
    // release -> notOwner (no change — the release family IS the M1
    // management action; M4 management actions are the guarded case's surface
    // under DF_M4_MANAGE and are NOT fabricated here), and a read-only actor's
    // claim -> unavailable WITHOUT owner disclosure. Zero effects: owner/rev
    // unchanged, NO new journal row, NO ownership-change audit row
    // (`claimed`/`released` = 0 beyond the confirmation-time auto-claim),
    // stub ledger frozen (denied commands never reach Canvas).
    // =========================================================================
    {
      let deniedOk = false;
      let deniedDetail = "";
      let cBen1 = null;
      let cBen2 = null;
      let cRae = null;
      try {
        const journalBefore = await journalCountFor(pg, cid);
        const ownershipAuditsBefore = await auditKindCountForConversation(pg, cid, ["claimed", "released"]);
        const ledgerBefore = stub.ledger();
        const s1 = await m1Session(server, "ben", cookieFor);
        cBen1 = s1.client;
        const benClaim = await m1Command(cBen1, "plg-m5-den-claim-1", frameClaim(cid, "1"));
        const s2 = await m1Session(server, "ben", cookieFor);
        cBen2 = s2.client;
        const benRelease = await m1Command(cBen2, "plg-m5-den-release-1", frameRelease(cid, "1"));
        const s3 = await m1Session(server, "rae", cookieFor);
        cRae = s3.client;
        const raeClaim = await m1Command(cRae, "plg-m5-den-rae-1", frameClaim(cid, "1"));
        const after = await conversationOwnerRev(pg, cid);
        const journalAfter = await journalCountFor(pg, cid);
        const ownershipAuditsAfter = await auditKindCountForConversation(pg, cid, ["claimed", "released"]);
        const ledgerAfter = stub.ledger();
        // rae's denial NEVER identifies the owner (access-case discipline).
        const noOwnerLeak = raeClaim.outcome === "unavailable"
          && (raeClaim.observed?.owner ?? null) === null;
        deniedOk = benClaim.outcome === "alreadyClaimed"
          && benRelease.outcome === "notOwner"
          && noOwnerLeak
          && after?.owner === "ana" && after?.rev === "1"
          && journalAfter === journalBefore
          && ownershipAuditsAfter === ownershipAuditsBefore
          && ledgerAfter.creates === ledgerBefore.creates
          && ledgerAfter.lookups === ledgerBefore.lookups;
        deniedDetail = `benClaim=${benClaim.outcome}; benRelease=${benRelease.outcome}; ` +
          `rae=${raeClaim.outcome}/ownerLeak=${!(noOwnerLeak)}; ` +
          `ownerRev=${JSON.stringify(after)}; journal=${journalBefore}->${journalAfter}; ` +
          `ownershipAudits=${ownershipAuditsBefore}->${ownershipAuditsAfter}`;
      } catch (err) {
        deniedDetail = `non-owner denial phase failed: ${safeErrBrief(err)}`;
      } finally {
        try { cBen1?.close(); } catch { /* synchronous close */ }
        try { cBen2?.close(); } catch { /* synchronous close */ }
        try { cRae?.close(); } catch { /* synchronous close */ }
      }
      recorder.record("plant-autoclaim-nonowner-denied-zero-effects", deniedOk, deniedDetail);
    }

    // =========================================================================
    // M5-M draft2 (NEW id; coordinator directive): a REAL M4 non-owner
    // GUARDED action on the auto-claimed creation — ben (Manage grant) issues
    // a REAL m4.manage archive on ana's auto-claimed conversation through the
    // guarded case's ACTUAL protocol controls (connectM4 from
    // e2e/harness/guarded.mjs — the same m2:m3:m4: negotiation and m4.manage
    // frame shape; this case runs with DF_M4_MANAGE=synthetic via the
    // main.mjs in-memory overlay; the announcement is store-based, so no
    // other plant UI/protocol behavior changes): outcome notOwner at the
    // CURRENT revision, ZERO manage jobs, ZERO effects (owner/rev/journal/
    // stub ledger frozen; exactly ONE notOwner audit row), and ben's NORMAL
    // read access is intact (authorized history read). No skip: the denial is
    // exercised through the real management surface, never fabricated.
    // =========================================================================
    {
      let m4DeniedOk = false;
      let m4DeniedDetail = "";
      let m4Conn = null;
      try {
        const journalBefore = await journalCountFor(pg, cid);
        const auditsBefore = await auditKindCountForConversation(pg, cid, ["notOwner"]);
        const ledgerBefore = stub.ledger();
        m4Conn = await connectM4(server, "ben");
        const cmdId = "plg-m5-m4-den-1";
        m4Conn.client.sendText(JSON.stringify({
          v: 1, type: "m4.manage", commandId: cmdId, action: "archive",
          targets: [{ conversationId: cid, observedRev: "1" }],
        }));
        const replyText = await m4Conn.client.nextText(
          (o) => (o.type === "m4.manageResult" || o.type === "m4.refused") && o.commandId === cmdId,
          10000);
        const reply = JSON.parse(replyText);
        // guarded phase-2 precedent: notOwner at the CURRENT revision, and
        // the reply NEVER carries an owner identity.
        const notOwner = reply?.type === "m4.manageResult" && reply.action === "archive"
          && Array.isArray(reply.results) && reply.results.length === 1
          && reply.results[0].outcome === "notOwner" && reply.results[0].revision === "1"
          && !JSON.stringify(reply).match(/owner_id|actor/i);
        // Normal read access intact: ben still reads the authorized history.
        const benRead = await freshHistoryRead(server, "ben", cid);
        const after = await conversationOwnerRev(pg, cid);
        const jobs = await pg.count(
          `SELECT count(*) FROM manage_jobs WHERE forest_id = '${FOREST}' AND command_id = '${cmdId}'`);
        const auditsAfter = await auditKindCountForConversation(pg, cid, ["notOwner"]);
        const journalAfter = await journalCountFor(pg, cid);
        const ledgerAfter = stub.ledger();
        m4DeniedOk = notOwner && jobs === 0 && auditsAfter === auditsBefore + 1
          && after?.owner === "ana" && after?.rev === "1"
          && journalAfter === journalBefore
          && Array.isArray(benRead.rows) && benRead.rows.length >= 1
          && ledgerAfter.creates === ledgerBefore.creates
          && ledgerAfter.lookups === ledgerBefore.lookups;
        m4DeniedDetail = `manage=${reply?.type ?? "n/a"}/${reply?.results?.[0]?.outcome ?? "n/a"}` +
          `@${reply?.results?.[0]?.revision ?? "n/a"}; jobs=${jobs}; ` +
          `notOwnerAudits=${auditsBefore}->${auditsAfter}; ownerRev=${JSON.stringify(after)}; ` +
          `journal=${journalBefore}->${journalAfter}; benReadRows=${benRead.rows?.length ?? "n/a"}`;
      } catch (err) {
        m4DeniedDetail = `M4 non-owner manage phase failed: ${safeErrBrief(err)}`;
      } finally {
        try { m4Conn?.client.close(); } catch { /* synchronous close */ }
      }
      recorder.record("plant-autoclaim-nonowner-manage-denied-m4", m4DeniedOk, m4DeniedDetail);
    }

    // =========================================================================
    // M5 decision-2 (NEW id): authorized teammate visibility + history — the
    // auto-claim records OWNERSHIP ONLY and never grants or restricts beyond
    // the normal rules: ben (Read) and rae (Read-only) BOTH read the full
    // authorized history of the auto-claimed conversation (raw M2 history
    // over their own real sessions), and the reads change NOTHING
    // (owner/rev/journal invariant).
    // =========================================================================
    {
      let viewOk = false;
      let viewDetail = "";
      try {
        const before = await conversationOwnerRev(pg, cid);
        const benHist = await freshHistoryRead(server, "ben", cid);
        const raeHist = await freshHistoryRead(server, "rae", cid);
        const after = await conversationOwnerRev(pg, cid);
        viewOk = Array.isArray(benHist.rows) && benHist.rows.length >= 1
          && Array.isArray(raeHist.rows) && raeHist.rows.length >= 1
          && after?.owner === before?.owner && after?.rev === before?.rev;
        viewDetail = `benRows=${benHist.rows?.length ?? "n/a"}; raeRows=${raeHist.rows?.length ?? "n/a"}; ` +
          `ownerRevBefore=${JSON.stringify(before)}; ownerRevAfter=${JSON.stringify(after)}`;
      } catch (err) {
        viewDetail = `teammate view/history phase failed: ${safeErrBrief(err)}`;
      }
      recorder.record("plant-autoclaim-teammate-view-history", viewOk, viewDetail);
    }

    // Teammate live DOM: BOTH confirmed overlap roots (ana's + ben's) render
    // in BEN's mounted window (real browser rows, not the author panel), AFTER
    // confirmation (R1: captured post-confirm, both creation orders).
    // R2: the forest is VIRTUALIZED — only rows inside the viewport render as
    // DOM rows — and the two overlap roots are the OLDEST creation roots (the
    // last of the creation group), so a fresh TOP viewport (~5 rows) may show
    // only one. The production response is to PAN down a few rows (each step
    // << BandRows=40, so the window is NEVER refetched) until both roots are
    // in view. Bounded steps, no fixed sleeps; the author plant panel is never
    // the projection proof. Observed DOM state is recorded (diagnostics).
    let teammateFound = false;
    let teammateRows = -1;
    let teammateInd = null;
    for (let step = 0; step < 6 && !teammateFound; step++) {
      const probe = await boundedWait(async () => {
        const ids = await domRowIds(benPage);
        return ids.includes(anaCid) && ids.includes(benCid) ? ids.length : false;
      }, "teammate roots in view", { timeoutMs: 3000, pollMs: 150 });
      if (probe.ok) { teammateFound = true; teammateRows = probe.value; break; }
      const ind = await indicatorState(benPage);
      teammateInd = { present: ind.present, count: ind.count, scrolled: ind.scrolled };
      if (step < 5) {
        await dragPanRows(benPage, 2); // PAN down 2 rows (production scroll)
        await settleCamera(benPage);
      }
    }
    const finalIds = await domRowIds(benPage);
    const teammateDiag = {
      dom: finalIds.length,
      canvas: finalIds.filter((x) => typeof x === "string" && x.startsWith("canvas:")).length,
      sample: finalIds.slice(0, 3), // synthetic ids only (seed/conv/canvas)
    };
    recorder.record("plant-teammate-live-dom", teammateFound,
      `rows=${teammateFound ? teammateRows : "n/a"}; ana=${anaCid}; ben=${benCid}; ` +
      `dom=${teammateDiag.dom}; canvasRows=${teammateDiag.canvas}; sample=${JSON.stringify(teammateDiag.sample)}; ` +
      `ind=${JSON.stringify(teammateInd)}`);
    stub.clearDirectives();
  }

  // =========================================================================
  // S5 — third reader (rae): NO plant choices, denied fresh submit/status,
  // hidden form; unauthorized workspace/profile refused with a PRIVATE
  // refusal receipt (no disclosure, no job, no effect). Each id recorded
  // EXACTLY ONCE (R1: record-once flags).
  // =========================================================================
  {
    let raeClient = null;
    let readerRecorded = false;
    let unauthRecorded = false;
    try {
      const s = await m3Session(server, "rae", cookieFor);
      raeClient = s.client;
      const choicesEmpty = Array.isArray(s.choices) && s.choices.length === 0;
      // Fresh submit with an authorized-looking pair: refused, receipt reserved.
      const fresh = await m3Request(raeClient, m3PlantFrame("plant-reader-plant-1", "oak", "gardener"),
        "plant-reader-plant-1");
      // Status of ana's confirmed command: refused, NOTHING disclosed.
      const statusDenied = await m3Request(raeClient, m3StatusFrame(anaCmdId ?? "0"), anaCmdId ?? "0");
      const rejectedExact = (f) => f.type === "m3.rejected" && f.code === "unavailable"
        && JSON.stringify(Object.keys(f).sort()) === JSON.stringify(["code", "commandId", "type", "v"]);
      const refusalRow = await refusalCount(pg, "rae", "plant-reader-plant-1");
      const creationsForReader = await creationCount(pg, "rae");
      // R2: direct in-page DOM truth. The contract's PURPOSE is that the reader
      // does NOT SEE the plant form (hidden until authorized); the `hidden`
      // attribute is the specified MECHANISM, but an author-origin CSS display
      // can nullify it — so hiddenness is asserted on the VISUAL result
      // (absent region / computed display:none / visibility:hidden / zero box),
      // NOT on the attribute alone (attribute-set-but-CSS-visible is the defect
      // this must catch, never mask). The observed shape (attribute + computed
      // style) is recorded as evidence. FAIL CLOSED on an evaluation error.
      const formVis = await raePage.evaluate(() => {
        const el = document.querySelector('[data-region="plant"]');
        if (!el) return { present: false };
        const cs = window.getComputedStyle(el);
        const rect = el.getBoundingClientRect();
        return {
          present: true,
          hiddenAttr: el.hasAttribute("hidden"),
          display: cs.display,
          visibility: cs.visibility,
          box: `${Math.round(rect.width)}x${Math.round(rect.height)}`,
        };
      }).catch((err) => ({ present: false, evalError: safeErrBrief(err) }));
      const formHidden = formVis.evalError === undefined && (
        formVis.present === false
        || formVis.display === "none"
        || formVis.visibility === "hidden"
        || formVis.box === "0x0"
      );
      const noLeak = !JSON.stringify([fresh, statusDenied]).match(/oak|gardener|canvas:/);
      recorder.record("plant-reader-no-choices-denied",
        choicesEmpty && rejectedExact(fresh) && rejectedExact(statusDenied)
        && refusalRow === 1 && creationsForReader === 0 && formHidden && noLeak,
        `choices=${s.choices.length}; fresh=${JSON.stringify(fresh).slice(0, 120)}; ` +
        `status=${JSON.stringify(statusDenied).slice(0, 120)}; refusal=${refusalRow}; ` +
        `creates=${creationsForReader}; noLeak=${noLeak}; formHidden=${formHidden}; ` +
        `formVis=${JSON.stringify(formVis)}`);
      readerRecorded = true;

      // Unauthorized workspace/profile THROUGH ana's own cookie (raw): the
      // store refuses and reserves the key privately; no job, no effect.
      const anaS = await m3Session(server, "ana", cookieFor);
      try {
        // R2: NEUTRAL command ids — the old "plant-unauth-maple-1" self-matched the
        // leak regex (the id is a client-chosen correlation key echoed by design;
        // a neutral id makes the no-disclosure assertion unambiguous).
        const maple = await m3Request(anaS.client, m3PlantFrame("plant-unauth-ws-1", "maple", "gardener"),
          "plant-unauth-ws-1");
        const rogue = await m3Request(anaS.client, m3PlantFrame("plant-unauth-pr-1", "oak", "synthetic-rogue"),
          "plant-unauth-pr-1");
        const mapleRefusal = await refusalCount(pg, "ana", "plant-unauth-ws-1");
        const rogueRefusal = await refusalCount(pg, "ana", "plant-unauth-pr-1");
        const mapleRejected = maple.type === "m3.rejected" && maple.code === "unavailable";
        const rogueRejected = rogue.type === "m3.rejected" && rogue.code === "unavailable";
        const unauthNoLeak = !JSON.stringify([maple, rogue]).match(/maple|synthetic-rogue|canvas:/);
        recorder.record("plant-unauthorized-refusal-receipt",
          mapleRejected && rogueRejected && mapleRefusal === 1 && rogueRefusal === 1 && unauthNoLeak,
          `ws=${JSON.stringify(maple).slice(0, 100)}; pr=${JSON.stringify(rogue).slice(0, 100)}; ` +
          `refusals=${mapleRefusal}/${rogueRefusal}; noLeak=${unauthNoLeak}`);
        unauthRecorded = true;
      } finally {
        try { anaS.client.close(); } catch { /* synchronous close */ }
      }
    } catch (err) {
      const brief = safeErrBrief(err);
      if (!readerRecorded) {
        recorder.record("plant-reader-no-choices-denied", false, `reader phase failed: ${brief}`);
        readerRecorded = true;
      }
      if (!unauthRecorded) {
        recorder.record("plant-unauthorized-refusal-receipt", false, `reader phase failed: ${brief}`);
        unauthRecorded = true;
      }
    } finally {
      try { raeClient?.close(); } catch { /* synchronous close */ }
    }
  }

  // =========================================================================
  // S6 — duplicate delivery + cross-family command key space (all through the
  // ORIGINAL actor's cookie / raw sessions; no effect is ever replayed).
  // R1: duplicate replays after status must leave ONE audit confirmed and NO
  // additional job (attempts unchanged, ledger unchanged).
  // =========================================================================
  {
    let anaClient = null;
    let dupRecorded = false;
    let reuseRecorded = false;
    let xfamilyRecorded = false;
    try {
      const s = await m3Session(server, "ana", cookieFor);
      anaClient = s.client;
      const ledgerBefore = stub.ledger();
      // Identical input under the SAME command id: the recorded outcome
      // replays (replayed=true); NO new job, NO new effect.
      const replay = await m3Request(anaClient, m3PlantFrame(anaCmdId ?? "0", "oak", "gardener"), anaCmdId ?? "0");
      const replayOk = replay.type === "m3.result" && replay.replayed === true
        && replay.phase === "confirmed" && replay.canvasId === anaCid;
      // ONE audit confirmed for the command + NO additional job after replay:
      const auditConfirmedAfter = await auditCountForCommand(pg, anaCmdId ?? "0", ["confirmed"]);
      const rowAfterReplay = anaPending ? await creationRowByUuid(pg, anaPending.uuid) : null;
      const creationsAfterReplay = anaCmdId ? await creationCountForCommand(pg, "ana", anaCmdId) : -1;
      const ledgerAfterDup = stub.ledger();
      const dupNoEffect = ledgerAfterDup.creates === ledgerBefore.creates
        && ledgerAfterDup.lookups === ledgerBefore.lookups;
      const noExtraJob = rowAfterReplay?.attempts === 1 && creationsAfterReplay === 1
        && auditConfirmedAfter === 1;
      recorder.record("plant-duplicate-identical-replayed", replayOk && dupNoEffect && noExtraJob,
        `replay=${JSON.stringify(replay).slice(0, 200)}; dupNoEffect=${dupNoEffect}; noExtraJob=${noExtraJob}; ` +
        `attempts=${rowAfterReplay?.attempts ?? "n/a"}; auditConfirmed=${auditConfirmedAfter}`);
      dupRecorded = true;

      // Different input under the SAME command id: commandIdReuse, no
      // disclosure (exact keys), no new rows.
      const reuse = await m3Request(anaClient, m3PlantFrame(anaCmdId ?? "0", "oak", "scout"), anaCmdId ?? "0");
      const reuseOk = reuse.type === "m3.rejected" && reuse.code === "commandIdReuse"
        && JSON.stringify(Object.keys(reuse).sort()) === JSON.stringify(["code", "commandId", "type", "v"]);
      recorder.record("plant-duplicate-different-input-reuse", reuseOk && dupNoEffect,
        `reuse=${JSON.stringify(reuse).slice(0, 160)}; dupNoEffect=${dupNoEffect}`);
      reuseRecorded = true;
    } catch (err) {
      const brief = safeErrBrief(err);
      if (!dupRecorded) {
        recorder.record("plant-duplicate-identical-replayed", false, `duplicate phase failed: ${brief}`);
        dupRecorded = true;
      }
      if (!reuseRecorded) {
        recorder.record("plant-duplicate-different-input-reuse", false, `duplicate phase failed: ${brief}`);
        reuseRecorded = true;
      }
    } finally {
      try { anaClient?.close(); } catch { /* synchronous close */ }
    }
    // Cross-family: a command id already used by the CLAIM family can NEVER
    // become a creation (shared (forest, actor, commandId) receipt key space).
    // The claim target is the M1 target (Failed, free at rev 7 — the only
    // plain claimable conversation in the synthetic seed; M1 eligibility is
    // Failed-only, and a SUCCESSFUL claim is what reserves the receipt key).
    let client = null;
    let m3Client = null;
    try {
      const s = await m1Session(server, "ana", cookieFor);
      client = s.client;
      const claim = await m1Claim(client, "plant-xfamily-claim-1", "conv-oak-target", "7");
      const claimOk = claim.outcome === "claimed";
      const s3 = await m3Session(server, "ana", cookieFor);
      m3Client = s3.client;
      const reuse = await m3Request(m3Client, m3PlantFrame("plant-xfamily-claim-1", "oak", "gardener"),
        "plant-xfamily-claim-1");
      const reuseOk = reuse.type === "m3.rejected" && reuse.code === "commandIdReuse";
      const creationsForKey = await creationCountForCommand(pg, "ana", "plant-xfamily-claim-1");
      recorder.record("plant-cross-family-command-reuse",
        claimOk && reuseOk && creationsForKey === 0,
        `claim=${claim.outcome}; reuse=${JSON.stringify(reuse).slice(0, 120)}; creations=${creationsForKey}`);
      xfamilyRecorded = true;
    } catch (err) {
      if (!xfamilyRecorded) {
        recorder.record("plant-cross-family-command-reuse", false,
          `cross-family phase failed: ${safeErrBrief(err)}`);
        xfamilyRecorded = true;
      }
    } finally {
      try { client?.close(); } catch { /* synchronous close */ }
      try { m3Client?.close(); } catch { /* synchronous close */ }
    }
  }

  // =========================================================================
  // S7 — UNKNOWN timeout: the stub GATES the create ack (never released) AND
  // stays silent on the lookup; the outcome cannot be established -> terminal
  // Uncertain, visibly so, with a bounded reason; NO public visibility or
  // claimability even with a LATE observer POST.
  // =========================================================================
  {
    stub.armCreate({ times: 1, mode: "hold" });
    stub.setLookupSilent(true);
    await submitPlant(anaPage);
    const row = await boundedWait(async () => {
      const r = await pendingCreationRow(pg, "ana");
      return r && r.dispatchState === "dispatched" ? r : false;
    }, "unknown-timeout creation dispatched", { timeoutMs: 8000 });
    const uuid = row.ok ? row.value.uuid : null;
    if (uuid) expectedBinding.set(uuid, "gardener");
    const cid = `canvas:${uuid}`;
    const uncertain = await boundedWait(async () => {
      const r = await creationRowByUuid(pg, uuid ?? "0");
      return r && r.phase === "uncertain" ? r : false;
    }, "unknown-timeout creation uncertain", { timeoutMs: 30000 });
    const uiUncertain = await waitStateUi(anaPage, "uncertain", { timeoutMs: 20000 })
      .then(async () => {
        const reason = await m3Reason(anaPage);
        return reason.length > 0 && reason.length <= 200;
      }, () => false);
    const ledger = stub.entry(uuid);
    const ok = uncertain.ok && uiUncertain && ledger?.creates === 1 && ledger?.lookups === 1
      && ledger?.effect === true && uncertain.value?.reason === "lookupUnresolved";
    recorder.record("plant-unknown-timeout-uncertain", ok,
      `uuid=${uuid}; row=${JSON.stringify(uncertain.value ?? null)}; ` +
      `uiUncertain=${uiUncertain}; stub=${JSON.stringify(ledger)}`);

    // Late observer: real authenticated POST to the terminal uuid — staged
    // ingest is fine, but NOTHING becomes public and the conversation stays
    // unclaimable (V7 pre-reservation guard + terminal phase).
    const latePost = row.ok
      ? await postIngest(server, producerToken, observerEvents(cid, uuid, "plg-late"), { auth: true })
      : null;
    const noPublic = row.ok ? (await publicRowCount(pg, cid)) === 0 : false;
    let claimOk = false;
    let client = null;
    try {
      const s = await m1Session(server, "ana", cookieFor);
      client = s.client;
      const result = await m1Claim(client, "plant-late-claim-1", cid ?? "0", "0");
      claimOk = result.outcome === "unavailable";
    } catch { claimOk = false; }
    finally { try { client?.close(); } catch { /* synchronous close */ } }
    const terminalOk = latePost === 204 && noPublic && claimOk
      && (await journalCountFor(pg, cid ?? "0")) === 0;
    recorder.record("plant-terminal-no-public-visibility", terminalOk,
      `latePost=${latePost}; noPublic=${noPublic}; claim=${claimOk}; ` +
      `journal=${await journalCountFor(pg, cid ?? "0")}; uuid=${uuid}`);
    stub.clearDirectives();
  }

  // =========================================================================
  // S8 — DEFINITE refusal: the stub's refusal reply is GATED until the exact
  // row+uuid is captured (R1), then released -> terminal Failed with the
  // visible reason; no lookup (definite), no public row. The refusal records
  // effect=false, and a LATE observation after refusal must ALSO leave the
  // conversation private and unclaimable (R1).
  // =========================================================================
  {
    stub.armCreate({ times: 1, mode: "refuse", code: "uuidMismatch" });
    stub.setLookupSilent(false);
    await submitPlant(anaPage);
    const row = await boundedWait(async () => {
      const r = await pendingCreationRow(pg, "ana");
      return r && r.dispatchState === "dispatched" && stub.heldUuids().includes(r.uuid) ? r : false;
    }, "refusal creation dispatched and gated", { timeoutMs: 8000 });
    const uuid = row.ok ? row.value.uuid : null;
    if (uuid) expectedBinding.set(uuid, "gardener");
    const cid = `canvas:${uuid}`;
    // Gate opens ONLY after the exact row+uuid was captured: the refusal goes
    // out now (deterministic — the row cannot have settled while gated).
    stub.releaseHeld();
    const failed = await boundedWait(async () => {
      const r = await creationRowByUuid(pg, uuid ?? "0");
      return r && r.phase === "failed" ? r : false;
    }, "definite refusal creation failed", { timeoutMs: 20000 });
    const uiFailed = await waitStateUi(anaPage, "failed", { timeoutMs: 15000 })
      .then(async () => (await m3Reason(anaPage)) === "uuidMismatch", () => false);
    const ledger = stub.entry(uuid);
    const noPublic = row.ok ? (await publicRowCount(pg, cid)) === 0 : false;
    // LATE observation after a definite refusal: staged ingest is accepted but
    // the conversation stays PRIVATE and UNCLAIMABLE (R1).
    const latePost = row.ok
      ? await postIngest(server, producerToken, observerEvents(cid, uuid, "plg-ref-late"), { auth: true })
      : null;
    const latePrivate = row.ok ? (await publicRowCount(pg, cid)) === 0 : false;
    let lateClaimOk = false;
    let client = null;
    try {
      const s = await m1Session(server, "ana", cookieFor);
      client = s.client;
      const result = await m1Claim(client, "plant-ref-late-claim-1", cid ?? "0", "0");
      lateClaimOk = result.outcome === "unavailable";
    } catch { lateClaimOk = false; }
    finally { try { client?.close(); } catch { /* synchronous close */ } }
    const ok = failed.ok && uiFailed && failed.value?.reason === "uuidMismatch"
      && ledger?.creates === 1 && ledger?.lookups === 0
      && ledger?.effect === false && ledger?.refused === true
      && noPublic && latePost === 204 && latePrivate && lateClaimOk;
    recorder.record("plant-definite-refusal-failed", ok,
      `uuid=${uuid}; row=${JSON.stringify(failed.value ?? null)}; uiFailed=${uiFailed}; ` +
      `stub=${JSON.stringify(ledger)}; noPublic=${noPublic}; latePost=${latePost}; ` +
      `latePrivate=${latePrivate}; lateClaim=${lateClaimOk}`);
    stub.clearDirectives();
  }

  // =========================================================================
  // S9 — worker crash AFTER remote success (R1 hardening): the stub RECORDS
  // the create and GATES the ack; ALL crash preconditions are verified BEFORE
  // the owned child is signaled — dispatched row, author UI pending for the
  // EXACT uuid, stub effect recorded for the same uuid, creates=1, lookups=0,
  // no response (gated), still dispatched, zero public rows, first mutation
  // count=1 (probe armed before submit). Then ONLY the run-owned exact Java
  // child is SIGKILLed (never any other process; the in-process stub survives
  // untouched). Restart from the SAME classes, SAME origin/port, SAME DB and
  // stub: the startup recovery reconciles by UUID via the read-only lookup —
  // NO repeat create, NO blind resubmit (same commandId status after restart),
  // confirms exactly once (audit/journal uniqueness; head advances once), and
  // the UI settles on the terminal EXACT id.
  // =========================================================================
  {
    stub.armCreate({ times: 1, mode: "hold" });
    stub.setLookupSilent(false);
    await submitPlant(anaPage);
    const row = await boundedWait(async () => {
      const r = await pendingCreationRow(pg, "ana");
      return r && r.dispatchState === "dispatched" ? r : false;
    }, "crash-scenario creation dispatched", { timeoutMs: 8000 });
    const uuid = row.ok ? row.value.uuid : null;
    if (!row.ok || !uuid) {
      // Fail-closed: no dispatched row means the crash scenario cannot be
      // proven — record the ids failed ONCE and NEVER crash/restart on a guess.
      recorder.record("plant-crash-after-remote-success-recovery", false,
        `no dispatched creation row before the crash window: ${row.ok ? "no uuid" : row.error}`);
      recorder.record("plant-crash-sql-unique-effects", false,
        `no dispatched creation row before the crash window: ${row.ok ? "no uuid" : row.error}`);
      recorder.record("plant-crash-ui-settles-after-restart", false,
        "crash window never opened (no dispatched row)");
      stub.clearDirectives();
    } else {
      if (uuid) expectedBinding.set(uuid, "gardener");
      const cid = `canvas:${uuid}`;
      const cmdId = await commandIdForUuid(pg, uuid);
      const headBeforeCrash = await forestsHead(pg);
      const stubBeforeCrash = stub.entry(uuid);
      // ALL crash preconditions (R1) — checked BEFORE signaling anything.
      const uiPending = await waitStateUi(anaPage, "pending", { timeoutMs: 3000 })
        .then(async () => (await m3ConvId(anaPage)) === cid, () => false);
      const plantFrames = cmdId ? await m3FrameCount(anaPage, "out", "m3.plant", cmdId) : -1;
      const statusBefore = cmdId ? await m3FrameCount(anaPage, "out", "m3.status", cmdId) : -1;
      const rowNow = await creationRowByUuid(pg, uuid);
      const pubNow = await publicRowCount(pg, cid);
      const entryNow = stub.entry(uuid);
      const preOk = {
        dispatched: !!rowNow && rowNow.phase === "pending" && rowNow.dispatchState === "dispatched"
          && rowNow.attempts === 1,
        effect: !!entryNow && entryNow.creates === 1 && entryNow.lookups === 0 && entryNow.effect === true,
        gated: stub.heldUuids().includes(uuid),
        uiPending,
        noPublic: pubNow === 0,
        firstMutation: plantFrames === 1,
        cmdSafe: typeof cmdId === "string" && SAFE_ID_RE.test(cmdId),
      };
      const preFailed = Object.entries(preOk).filter(([, v]) => !v).map(([k]) => k);
      if (preFailed.length > 0) {
        // Fail-closed: NEVER crash on an unproven window.
        recorder.record("plant-crash-after-remote-success-recovery", false,
          `crash preconditions unmet before signaling: ${preFailed.join(",")}`);
        recorder.record("plant-crash-sql-unique-effects", false,
          `crash preconditions unmet before signaling: ${preFailed.join(",")}`);
        recorder.record("plant-crash-ui-settles-after-restart", false,
          `crash window never opened: ${preFailed.join(",")}`);
        stub.clearDirectives();
      } else {
        // Crash ONLY the owned exact Java child (ServerProcess.crash: SIGKILL
        // on the child pid; detached:false — no process-group signal anywhere;
        // bounded + exit-event verified).
        await server.crash();
        stub.assertAlive("after JVM crash");
        // Restart: same classes, same bound port, same DB, stub untouched.
        await server.restart();
        stub.assertAlive("after restart");
        // Startup recovery (deadline 0) -> abandoned dispatch -> lookup by the
        // SAME uuid (recorded effect) -> settle Confirmed. Bounded SQL wait.
        const recovered = await boundedWait(async () => {
          const r = await creationRowByUuid(pg, uuid);
          return r && r.phase === "confirmed" ? r : false;
        }, "crash recovery confirmed by UUID lookup", { timeoutMs: 30000 });
        const ledger = stub.entry(uuid);
        const noRecreate = ledger?.creates === 1 && stubBeforeCrash?.creates === 1
          && ledger?.effect === true && ledger?.lookups >= 1;
        const auditPlanted = await auditCountForCommand(pg, cmdId, ["planted"]);
        const auditConfirmed = await auditCountForCommand(pg, cmdId, ["confirmed"]);
        const auditTotal = await auditCountForCommand(pg, cmdId);
        const journalCreate = await journalCountFor(pg, cid, "create");
        const headAfter = await forestsHead(pg);
        // M5 decision-2: the crash/restart recovery reconciles by UUID and
        // confirms EXACTLY ONCE — landing the SAME exclusive auto-claim for
        // the ORIGINAL requester: owner=creator rev 1, audit 0->1, journal
        // create 0->1 owner_after creator, NO `claimed` audit. The original
        // requester is HELD across the restart; NO implicit takeover/lease.
        const convRecovered = await conversationOwnerRev(pg, cid);
        const journalRecovered = await journalCreateRow(pg, cid);
        const confirmedAuditRecovered = await auditRowForCommandKind(pg, cmdId, "confirmed");
        const heldByCreator = recovered.ok
          && convRecovered?.owner === "ana" && convRecovered?.rev === "1"
          && journalRecovered?.revBefore === "0" && journalRecovered?.revAfter === "1"
          && journalRecovered?.ownerAfter === "ana"
          && JSON.stringify(confirmedAuditRecovered) === JSON.stringify(["confirmed", "0", "1"]);
        recorder.record("plant-crash-after-remote-success-recovery",
          recovered.ok && noRecreate && heldByCreator,
          `uuid=${uuid}; stubBefore=${JSON.stringify(stubBeforeCrash)}; stubAfter=${JSON.stringify(ledger)}; ` +
          `recovered=${recovered.ok}; lookups=${ledger?.lookups ?? "n/a"}; heldByCreator=${heldByCreator}; ` +
          `ownerRev=${JSON.stringify(convRecovered)}`);
        recorder.record("plant-crash-sql-unique-effects",
          recovered.ok && noRecreate && heldByCreator && auditPlanted === 1 && auditConfirmed === 1
          && journalCreate === 1 && headAfter === headBeforeCrash + 1
          && (await conversationCount(pg, cid)) === 1 && auditTotal === 2,
          `cmd=${cmdId}; auditPlanted=${auditPlanted}; auditConfirmed=${auditConfirmed}; ` +
          `auditTotal=${auditTotal}; journalCreate=${journalCreate}; ` +
          `journal=${JSON.stringify(journalRecovered)}; ` +
          `head=${headBeforeCrash}->${headAfter}; conversations=${await conversationCount(pg, cid)}; ` +
          `heldByCreator=${heldByCreator}`);
        // R1: same commandId status AFTER restart (probe), terminal EXACT UI
        // id, NO blind resubmit — recorded ONCE under its own id.
        const uiSettle = await boundedWait(async () => {
          const conv = await m3ConvId(anaPage);
          const state = await anaPage.locator('[data-m3-state]')
            .getAttribute("data-m3-state").catch(() => null);
          return state === "confirmed" && conv === cid ? true : false;
        }, "crash UI settles on terminal exact id", { timeoutMs: 20000 });
        const statusAfter = await boundedWait(async () => {
          const n = await m3FrameCount(anaPage, "out", "m3.status", cmdId);
          return n > statusBefore ? n : false;
        }, "post-restart status poll for same commandId", { timeoutMs: 15000 });
        const plantFramesAfter = await m3FrameCount(anaPage, "out", "m3.plant", cmdId);
        const confirmedFrames = await m3FrameCount(anaPage, "in", "m3.result", cmdId, "confirmed");
        recorder.record("plant-crash-ui-settles-after-restart",
          uiSettle.ok && statusAfter.ok && plantFramesAfter === 1 && confirmedFrames >= 1,
          `uuid=${uuid}; uiSettle=${uiSettle.ok}; statusBefore=${statusBefore}; ` +
          `statusAfter=${statusAfter.ok ? statusAfter.value : "n/a"}; ` +
          `plantFramesAfter=${plantFramesAfter}; confirmedResultFrames=${confirmedFrames}`);
        stub.clearDirectives();
      }
    }
  }

  // =========================================================================
  // S10 — exact effect ledger: ONE create per logical creation uuid (never a
  // second create, even across crash/recovery/replay), lookups ONLY on the
  // ambiguous-recovery paths (timeout, unknown, crash), zero protocol
  // violations, effect=true on every ACCEPTED create, effect=false + refused
  // on the DEFINITE refusal, positive per-uuid binding (R1).
  // =========================================================================
  {
    const ledger = stub.ledger();
    const expectedCreates = 8; // overlap 2 + timeout 1 + response-first 1 +
                               // observer-first 1 + unknown 1 + refusal 1 + crash 1
    const expectedLookups = 3; // timeout (found) + unknown (silent attempt) + crash (found)
    const uuids = Object.keys(ledger.perUuid);
    const allOneCreate = uuids.every((u) => ledger.perUuid[u].creates === 1);
    const refusedEntries = uuids.filter((u) => ledger.perUuid[u].refused);
    const refusedOk = refusedEntries.length === 1 && ledger.perUuid[refusedEntries[0]].effect === false;
    const effectOk = uuids.every((u) => (ledger.perUuid[u].refused ? ledger.perUuid[u].effect === false
      : ledger.perUuid[u].effect === true));
    const bindingOk = uuids.every((u) => ledger.perUuid[u].binding === expectedBinding.get(u))
      && uuids.length === expectedBinding.size;
    const ok = ledger.creates === expectedCreates && ledger.lookups === expectedLookups
      && ledger.violations === 0 && uuids.length === 8 && allOneCreate && refusedOk
      && effectOk && bindingOk;
    recorder.record("plant-effect-ledger-exact", ok,
      `creates=${ledger.creates}/${expectedCreates}; lookups=${ledger.lookups}/${expectedLookups}; ` +
      `violations=${ledger.violations}; uuids=${uuids.length}/8; oneCreateEach=${allOneCreate}; ` +
      `refusedOk=${refusedOk}; effectOk=${effectOk}; bindingOk=${bindingOk}`);
  }
}
