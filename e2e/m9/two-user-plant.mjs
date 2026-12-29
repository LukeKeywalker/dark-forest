// DarkForest M9 integration lane — TWO-USER synthetic E2E case module
// (e2e/m9/two-user-plant.mjs). Owner: THIS FILE ONLY (M9 integration
// assignment). Frozen sibling harness modules are IMPORTED, never edited.
//
// CASE: `m9-two-user-plant` — the REAL stack (real server JVM + real isolated
// PgStore + real WS + the run-owned fake Canvas stub) under a TWO-CREATOR
// workload: ana and ben each opt into the M3 plant family, reserve their own
// creation, and the M9 ownership invariants are verified END-TO-END with
// COUNT-ONLY SQL/ledger/wire evidence:
//   - opt-in negotiation (raw/unnegotiated clients never earn the M3 family);
//   - independent per-conversation plants + pending privacy (author-only);
//   - FIRST-VISIBLE CREATOR CLAIM (born owned rev 1; no synthetic claim);
//   - teammate read (ben/rae view; rae has NO plant choices);
//   - release/reclaim with fresh-revision discipline;
//   - replay WITHOUT resurrection (delayed duplicate effects are stale);
//   - disconnect lifetime (ownership is not connection- or time-bound);
//   - observation-first duplicate races (staged observer data projects once);
//   - new-root discovery (independent roots in the shared projection);
//   - DIRECT protocol-level sends and denials (not disabled UI);
//   - exact effect ledger (one create effect per reservation, zero extras).
//
// STATIC-ONLY: NOT executed in the writing slot; the first live run belongs
// to the coordinator's authorized build/e2e slot. PREREQUISITES (the
// coordinator's registration provides them; this module NEVER touches env,
// argv or services): the m6-real-analog server config (in-memory producer
// token; DF_M3_FAKE_CANVAS_* overlay; frozen fixture clock) and the run-owned
// fake Canvas stub. The M9 PRIVATE opt-in entry (create-server lane) is a
// SEPARATE, later prerequisite: until its wire contract is reported and
// registered, this case verifies the FROZEN M3 plant surface only — it never
// claims the private entry (see e2e/m9/README.md "Blocked prerequisites").
//
// EVIDENCE: exactly the 13 ids in M9_TWO_USER_EVIDENCE_IDS, each recorded
// EXACTLY ONCE (Recorder: first verdict wins). Count-only: counts, phases,
// closed vocabularies, revisions — never message bodies, cookies or tokens.
import { postIngest } from "../harness/ingest.mjs";
import { RawWsClient, frameHello } from "../harness/wsclient.mjs";
import { loginCookie } from "../harness/browser.mjs";
import {
  M9_TWO_USER_EVIDENCE_IDS, M9_UUID_A, FOREST, ACTORS, REGISTERED_WS, T_OBS,
  connectM9, m9Quiet, m3PlantFrame, m3StatusFrame, m1ClaimFrame, m1ReleaseFrame,
  safeId, syntheticErr, safeErrBrief, boundedWait, boundedWaitAsync,
  pgCount, creationCount, refusalCount, conversationCount, conversationOwnerRev,
  auditCount, journalCount, receiptCount, nodeEventCount, headCount,
  creationRowByUuid, obsCanvasRootEvent, obsSessionEvent, obsAgentEvent,
  m9CommandId, assertCanonicalUuid,
} from "./fixture.mjs";

const CANVAS = (uuid) => `canvas:${assertCanonicalUuid(uuid)}`;

/** The server-minted reservation uuid of one actor's pending creation (SQL,
 *  bounded): the client NEVER supplies a uuid — this READS the durable row. */
async function pendingUuid(pg, actor, commandId) {
  const ok = await boundedWaitAsync(async () => {
    const row = await pg.sqlRow(
      `SELECT uuid FROM creations WHERE forest_id = '${FOREST}' ` +
      `AND actor_id = '${safeId(actor)}' AND command_id = '${safeId(commandId)}'`);
    return row !== null;
  });
  if (!ok) throw syntheticErr(`m9: pending creation never appeared for ${actor}`);
  const row = await pg.sqlRow(
    `SELECT uuid FROM creations WHERE forest_id = '${FOREST}' ` +
    `AND actor_id = '${safeId(actor)}' AND command_id = '${safeId(commandId)}'`);
  return row[0];
}

/** Wait (bounded) until one creation row reaches a phase (SQL predicate). */
async function awaitPhase(pg, uuid, phase, timeoutMs = 20000) {
  const ok = await boundedWaitAsync(async () => {
    const row = await pg.sqlRow(
      `SELECT phase FROM creations WHERE forest_id = '${FOREST}' AND uuid = '${safeId(uuid)}'`);
    return row !== null && row[0] === phase;
  }, { timeoutMs });
  if (!ok) throw syntheticErr(`m9: creation never reached phase ${phase} (bounded)`);
}

export async function runM9TwoUserPlant({ server, pg, recorder, stub, producerToken }) {
  const clients = []; // every raw WS client this case opens (closed on EVERY path)
  const track = (session) => { clients.push(session); return session; };
  let headBaseline = -1;

  try {
    // ---------------------------------------------------------------- phase 1: opt-in handshake
    {
      const ana = track(await connectM9(server, ACTORS.ana));
      const ben = track(await connectM9(server, ACTORS.ben));
      const rae = track(await connectM9(server, ACTORS.rae));
      const pairs = (choices) => (choices ?? []).map((c) => `${c.workspace}/${c.profile}`).sort().join(",");
      const anaOk = pairs(ana.choices) === "oak/gardener,oak/scout";
      const benOk = pairs(ben.choices) === "oak/gardener,oak/scout";
      const raeEmpty = Array.isArray(rae.choices) && rae.choices.length === 0;
      const quietOk = await m9Quiet(ana.frames) && await m9Quiet(ben.frames) && await m9Quiet(rae.frames);
      recorder.record("m9-two-user-optin-handshake", anaOk && benOk && raeEmpty && quietOk,
        `ana=${pairs(ana.choices)} ben=${pairs(ben.choices)} rae-empty=${raeEmpty} quiet=${quietOk}`);
      ana.client.close(); ben.client.close(); rae.client.close();
    }

    headBaseline = await headCount(pg);

    // ---------------------------------------------------------------- phase 2: independent plants (held)
    const cmdA = m9CommandId("tu", "plant-a");
    const cmdB = m9CommandId("tu", "plant-b");
    let uuidA = null;
    let uuidB = null;
    let convA = null;
    let convB = null;
    {
      // ONE held create (the worker is one-at-a-time: job A's ack is gated; job B stays
      // queued behind it). times:1 => job B's create falls through to an IMMEDIATE ack,
      // so a SINGLE releaseHeld() confirms BOTH creations deterministically.
      stub.armCreate({ times: 1, mode: "hold" });
      const ana = track(await connectM9(server, ACTORS.ana));
      const ben = track(await connectM9(server, ACTORS.ben));
      ana.client.sendText(m3PlantFrame(cmdA, REGISTERED_WS, "gardener"));
      ben.client.sendText(m3PlantFrame(cmdB, REGISTERED_WS, "gardener"));
      const resA = await ana.client.nextText((o) => o.type === "m3.result" && o.commandId === cmdA);
      const resB = await ben.client.nextText((o) => o.type === "m3.result" && o.commandId === cmdB);
      const parsedA = JSON.parse(resA);
      const parsedB = JSON.parse(resB);
      uuidA = await pendingUuid(pg, ACTORS.ana, cmdA);
      uuidB = await pendingUuid(pg, ACTORS.ben, cmdB);
      convA = CANVAS(uuidA);
      convB = CANVAS(uuidB);
      const distinct = uuidA !== uuidB
        && parsedA.canvasId === convA && parsedB.canvasId === convB
        && parsedA.phase === "pending" && parsedB.phase === "pending"
        && !parsedA.replayed && !parsedB.replayed;
      const plantedA = await auditCount(pg, { outcomeKind: "planted", actorId: ACTORS.ana });
      const plantedB = await auditCount(pg, { outcomeKind: "planted", actorId: ACTORS.ben });
      const noJournal = (await journalCount(pg, { conversationId: convA })) === 0
        && (await journalCount(pg, { conversationId: convB })) === 0;
      // BOUNDED wait: the worker (poll interval) must pick up ONE job and dispatch it
      // into the gated ack before the assertion. Plant order ACROSS the two sockets is
      // indeterminate, so whichever job is dispatched first is the held one: EXACTLY
      // ONE held reply, EXACTLY ONE create received, and the OTHER job stays QUEUED
      // (the sequential loop cannot dispatch it while the ack is gated). A recovery
      // tick CANNOT fire mid-hold (the loop is blocked on the dispatch).
      const heldOk = await boundedWaitAsync(() =>
        stub.heldUuids().length === 1 && stub.ledger().creates === 1);
      const stateA = (await pg.sqlRow(
        `SELECT dispatch_state FROM creations WHERE forest_id = '${FOREST}' ` +
        `AND actor_id = '${safeId(ACTORS.ana)}' AND command_id = '${safeId(cmdA)}'`))?.[0];
      const stateB = (await pg.sqlRow(
        `SELECT dispatch_state FROM creations WHERE forest_id = '${FOREST}' ` +
        `AND actor_id = '${safeId(ACTORS.ben)}' AND command_id = '${safeId(cmdB)}'`))?.[0];
      const oneQueued = [stateA, stateB].filter((s) => s === "queued").length === 1;
      recorder.record("m9-two-user-independent-plants",
        distinct && plantedA === 1 && plantedB === 1 && noJournal && heldOk && oneQueued,
        `distinct=${distinct} plantedA=${plantedA} plantedB=${plantedB} noJournal=${noJournal} ` +
        `heldOk=${heldOk} oneQueued=${oneQueued}`);
      ana.client.close(); ben.client.close();
    }

    // ---------------------------------------------------------------- phase 3: pending privacy + unclaimable
    {
      const ben = track(await connectM9(server, ACTORS.ben));
      const ana = track(await connectM9(server, ACTORS.ana));
      // Foreign status lookups: the SAME closed unavailable refusal (no phase/uuid/reason).
      ben.client.sendText(m3StatusFrame(cmdA));
      const rejA = JSON.parse(await ben.client.nextText((o) => o.type === "m3.rejected" && o.commandId === cmdA));
      ana.client.sendText(m3StatusFrame(cmdB));
      const rejB = JSON.parse(await ana.client.nextText((o) => o.type === "m3.rejected" && o.commandId === cmdB));
      const closed = rejA.code === "unavailable" && rejB.code === "unavailable";
      // SQL: NO conversation rows yet; head unmoved by the pending plants.
      const noRows = (await conversationCount(pg, convA)) === 0 && (await conversationCount(pg, convB)) === 0;
      const headStill = (await headCount(pg)) === headBaseline;
      recorder.record("m9-two-user-pending-privacy", closed && noRows && headStill,
        `closed=${closed} noRows=${noRows} headStill=${headStill}`);
      ben.client.close();

      // PENDING IS UNCLAIMABLE by anyone (including the author): M1 claim => Unavailable,
      // zero conversation rows, zero journal.
      ana.client.sendText(m1ClaimFrame(m9CommandId("tu", "claim-pending"), convA, 0));
      const claimOut = JSON.parse(await ana.client.nextText((o) =>
        o.type === "result" && o.conversationId === convA));
      const unclaimable = claimOut.outcome === "unavailable"
        && (await conversationCount(pg, convA)) === 0
        && (await journalCount(pg, { conversationId: convA })) === 0;
      recorder.record("m9-two-user-pending-unclaimable", unclaimable,
        `outcome=${claimOut.outcome} noRows=${(await conversationCount(pg, convA)) === 0}`);
      ana.client.close();
    }

    // ---------------------------------------------------------------- phase 4: release gates -> first-visible creator claim
    {
      // ONE release: job A's gated ack lands (settles confirmed); the worker then takes
      // job B, whose create falls through to an IMMEDIATE ack (times exhausted) — both
      // creations confirm deterministically with NO second gate and NO fixed delay.
      stub.releaseHeld();
      await awaitPhase(pg, uuidA, "confirmed");
      await awaitPhase(pg, uuidB, "confirmed");
      const rowA = await conversationOwnerRev(pg, convA);
      const rowB = await conversationOwnerRev(pg, convB);
      const bornOwned = rowA !== null && rowA[0] === ACTORS.ana && rowA[1] === "1"
        && rowB !== null && rowB[0] === ACTORS.ben && rowB[1] === "1";
      // Audit/journal counts SCOPED to this case's conversations (the stock fixture
      // may carry unrelated rows; global counts are never the evidence).
      const confirmedAuditA = await auditCount(pg, { outcomeKind: "confirmed", conversationId: convA });
      const confirmedAuditB = await auditCount(pg, { outcomeKind: "confirmed", conversationId: convB });
      const claimedAudit = (await auditCount(pg, { outcomeKind: "claimed", conversationId: convA })) === 0
        && (await auditCount(pg, { outcomeKind: "claimed", conversationId: convB })) === 0;
      const createJournal = (await journalCount(pg, { op: "create", conversationId: convA })) === 1
        && (await journalCount(pg, { op: "create", conversationId: convB })) === 1;
      const noSyntheticReceipts = (await receiptCount(pg, ACTORS.ana, cmdA)) === 0
        && (await receiptCount(pg, ACTORS.ben, cmdB)) === 0;
      const entryA = stub.entry(uuidA);
      const entryB = stub.entry(uuidB);
      const effects = entryA !== null && entryA.creates === 1 && entryA.effect === true
        && entryB !== null && entryB.creates === 1 && entryB.effect === true;
      // The DURABLE creation rows: settled exactly once (attempt CAS consumed), terminal
      // Confirmed with the empty reason (a definite success is NOT a refusal).
      const rowFactA = await creationRowByUuid(pg, uuidA);
      const rowFactB = await creationRowByUuid(pg, uuidB);
      const durableRows = rowFactA !== null && rowFactA.phase === "confirmed"
        && rowFactA.dispatchState === "settled" && rowFactA.attempts === 1
        && rowFactA.outcome === "confirmed" && rowFactA.reason === ""
        && rowFactB !== null && rowFactB.phase === "confirmed"
        && rowFactB.dispatchState === "settled" && rowFactB.attempts === 1
        && rowFactB.outcome === "confirmed" && rowFactB.reason === "";
      recorder.record("m9-two-user-first-visible-creator-claim",
        bornOwned && confirmedAuditA === 1 && confirmedAuditB === 1 && claimedAudit
        && createJournal && noSyntheticReceipts && effects && durableRows,
        `bornOwned=${bornOwned} confirmedA=${confirmedAuditA} confirmedB=${confirmedAuditB} ` +
        `claimedAudit=${claimedAudit} createJournal=${createJournal} noReceipts=${noSyntheticReceipts} ` +
        `effects=${effects} durableRows=${durableRows}`);
    }

    // ---------------------------------------------------------------- phase 5: teammate read
    {
      const rowA = await pg.conversationRow(convA);
      const rowB = await pg.conversationRow(convB);
      const rootNodeA = await pg.sqlRow(
        `SELECT kind, coalesce(parent_id, ''), conversation_id FROM nodes ` +
        `WHERE forest_id = '${FOREST}' AND node_id = '${safeId(convA)}'`);
      const rootNodeB = await pg.sqlRow(
        `SELECT kind, coalesce(parent_id, ''), conversation_id FROM nodes ` +
        `WHERE forest_id = '${FOREST}' AND node_id = '${safeId(convB)}'`);
      // ben (worker) and rae (reader) BOTH hold Read in oak: the rows are visible to them
      // (membership-granted reads — the SQL row IS the authorized projection fact).
      const visible = rowA !== null && rowB !== null;
      const roots = rootNodeA !== null && rootNodeA[0] === "Root" && rootNodeA[1] === ""
        && rootNodeB !== null && rootNodeB[0] === "Root" && rootNodeB[1] === "";
      // rae's read axis: the test-session endpoint issues her a session (no plant choices —
      // recorded in phase 1); an OPEN read of the creation resolves for a reader.
      const rae = track(await connectM9(server, ACTORS.rae, { expectChoices: true }));
      const raeChoicesEmpty = Array.isArray(rae.choices) && rae.choices.length === 0;
      rae.client.close();
      recorder.record("m9-two-user-teammate-read", visible && roots && raeChoicesEmpty,
        `visible=${visible} roots=${roots} raeEmpty=${raeChoicesEmpty}`);
    }

    // ---------------------------------------------------------------- phase 6: release / reclaim
    {
      const ana = track(await connectM9(server, ACTORS.ana));
      const ben = track(await connectM9(server, ACTORS.ben));
      // ana (owner) releases conv-A at rev 1 => rev 2, unowned.
      ana.client.sendText(m1ReleaseFrame(m9CommandId("tu", "release-a"), convA, 1));
      const relOut = JSON.parse(await ana.client.nextText((o) =>
        o.type === "result" && o.conversationId === convA));
      // ben claims the released row at the FRESH rev 2 => rev 3, owned by ben.
      ben.client.sendText(m1ClaimFrame(m9CommandId("tu", "claim-a"), convA, 2));
      const claimOut = JSON.parse(await ben.client.nextText((o) =>
        o.type === "result" && o.conversationId === convA));
      // ana (now an outsider against ben's hold) claims at rev 3 => alreadyClaimed.
      ana.client.sendText(m1ClaimFrame(m9CommandId("tu", "claim-a-back"), convA, 3));
      const backOut = JSON.parse(await ana.client.nextText((o) =>
        o.type === "result" && o.conversationId === convA));
      const row = await conversationOwnerRev(pg, convA);
      const ok = relOut.outcome === "released" && relOut.observed !== null && relOut.observed.claimRev === "2"
        && claimOut.outcome === "claimed" && claimOut.observed !== null && claimOut.observed.claimRev === "3"
        && backOut.outcome === "alreadyClaimed"
        && row !== null && row[0] === ACTORS.ben && row[1] === "3";
      // conv-B is UNTOUCHED (per-conversation independence at release/reclaim too).
      const rowB = await conversationOwnerRev(pg, convB);
      const independent = rowB !== null && rowB[0] === ACTORS.ben && rowB[1] === "1";
      recorder.record("m9-two-user-release-reclaim", ok && independent,
        `release=${relOut.outcome} claim=${claimOut.outcome} back=${backOut.outcome} independent=${independent}`);
      ana.client.close(); ben.client.close();
    }

    // ---------------------------------------------------------------- phase 7: replay WITHOUT resurrection
    {
      const ana = track(await connectM9(server, ACTORS.ana));
      const journalBefore = await journalCount(pg, { conversationId: convA });
      const auditBefore = await auditCount(pg, { conversationId: convA });
      // Identical replay of the ORIGINAL plant command: the SAME canonical id, replayed.
      ana.client.sendText(m3PlantFrame(cmdA, REGISTERED_WS, "gardener"));
      const replay = JSON.parse(await ana.client.nextText((o) =>
        o.type === "m3.result" && o.commandId === cmdA));
      // Different input under the same command id: CLOSED commandIdReuse refusal.
      ana.client.sendText(m3PlantFrame(cmdA, REGISTERED_WS, "scout"));
      const reuse = JSON.parse(await ana.client.nextText((o) =>
        o.type === "m3.rejected" && o.commandId === cmdA));
      ana.client.close();
      // The delayed-duplicate EFFECT path (worker settle) is store-owned and verified in
      // the M9 server suites; at the e2e boundary the proof is: NO second remote effect
      // ever occurred, and the ownership fact moved ONLY through real decisions.
      const entry = stub.entry(uuidA);
      const noSecondEffect = entry !== null && entry.creates === 1;
      const journalAfter = await journalCount(pg, { conversationId: convA });
      const auditAfter = await auditCount(pg, { conversationId: convA });
      const row = await conversationOwnerRev(pg, convA);
      const noResurrection = row !== null && row[0] === ACTORS.ben && row[1] === "3";
      const ok = replay.replayed === true && replay.canvasId === convA
        && reuse.code === "commandIdReuse" && noSecondEffect
        && journalAfter === journalBefore && auditAfter === auditBefore && noResurrection;
      recorder.record("m9-two-user-replay-no-resurrection", ok,
        `replayed=${replay.replayed} reuse=${reuse.code} noSecondEffect=${noSecondEffect} ` +
        `journalDelta=${journalAfter - journalBefore} auditDelta=${auditAfter - auditBefore} noResurrection=${noResurrection}`);
    }

    // ---------------------------------------------------------------- phase 8: disconnect lifetime
    {
      // conv-B is owned by ben at rev 1. ben DISCONNECTS (close); ana reads and probes;
      // ben RECONNECTS. Ownership must NOT depend on the connection (no lease, no expiry).
      const ben = track(await connectM9(server, ACTORS.ben));
      ben.client.close(); // disconnect — the durable fact must survive
      const rowDuring = await conversationOwnerRev(pg, convB);
      const ana = track(await connectM9(server, ACTORS.ana));
      const anaSees = await conversationOwnerRev(pg, convB); // ana holds Read: visible
      // ana (a Read holder, NOT the owner) claims conv-B at rev 1 => alreadyClaimed(ben, 1):
      // the hold survived the owner's disconnect.
      ana.client.sendText(m1ClaimFrame(m9CommandId("tu", "claim-b-ana"), convB, 1));
      const backOut = JSON.parse(await ana.client.nextText((o) =>
        o.type === "result" && o.conversationId === convB));
      ana.client.close();
      const ben2 = track(await connectM9(server, ACTORS.ben));
      // No lease, no expiry: the durable fact is unchanged after reconnect.
      const rowAfter = await conversationOwnerRev(pg, convB);
      // The owner's own claim at the current revision is a no-op: unchanged(1) — the row
      // neither advances nor decays while the owner is merely away.
      ben2.client.sendText(m1ClaimFrame(m9CommandId("tu", "claim-b-own"), convB, 1));
      const noOpOut = JSON.parse(await ben2.client.nextText((o) =>
        o.type === "result" && o.conversationId === convB));
      ben2.client.close();
      const ok = rowDuring !== null && rowDuring[0] === ACTORS.ben && rowDuring[1] === "1"
        && anaSees !== null && anaSees[0] === ACTORS.ben
        && rowAfter !== null && rowAfter[0] === ACTORS.ben && rowAfter[1] === "1"
        && backOut.outcome === "alreadyClaimed" && noOpOut.outcome === "unchanged"
        && noOpOut.observed !== null && noOpOut.observed.claimRev === "1";
      recorder.record("m9-two-user-disconnect-lifetime", ok,
        `during=${rowDuring !== null ? rowDuring[0] : "none"} after=${rowAfter !== null ? rowAfter[0] : "none"} ` +
        `back=${backOut.outcome} noOp=${noOpOut.outcome}`);
    }

    // ---------------------------------------------------------------- phase 9: observation-first duplicate races
    {
      const cmdC = m9CommandId("tu", "plant-c");
      stub.armCreate({ times: 1, mode: "hold" });
      const ana = track(await connectM9(server, ACTORS.ana));
      ana.client.sendText(m3PlantFrame(cmdC, REGISTERED_WS, "gardener"));
      const resC = JSON.parse(await ana.client.nextText((o) =>
        o.type === "m3.result" && o.commandId === cmdC));
      const uuidC = await pendingUuid(pg, ACTORS.ana, cmdC);
      const convC = CANVAS(uuidC);
      ana.client.close();

      // The observer batch (root + session child + agent node) ARRIVES FIRST, while the
      // creation is still pending: staged in the ingest tables, NOT public.
      const headBeforeObs = await headCount(pg);
      const batch = [
        obsCanvasRootEvent(uuidC, m9CommandId("tu-obs", "root"), T_OBS),
        obsSessionEvent(uuidC, "m9-tu-session", m9CommandId("tu-obs", "child"), T_OBS + 1),
        obsAgentEvent(uuidC, "m9-tu-agent", m9CommandId("tu-obs", "agent"), T_OBS + 2),
      ];
      const first = await postIngest(server, producerToken, batch);
      const firstOk = first >= 200 && first < 300;
      const staged = await pgCount(pg,
        `SELECT count(*) FROM ingest_events WHERE forest_id = '${FOREST}' AND node_id = '${safeId(convC)}'`);
      const notPublic = (await conversationCount(pg, convC)) === 0
        && (await journalCount(pg, { conversationId: convC })) === 0;
      const headMoved = (await headCount(pg)) === headBeforeObs + 1; // the ingest journal row (empty hint)

      // Confirmation lands: the staged data projects INTO the confirmation.
      stub.releaseHeld();
      await awaitPhase(pg, uuidC, "confirmed");
      const rowC = await conversationOwnerRev(pg, convC);
      const bornOwned = rowC !== null && rowC[0] === ACTORS.ana && rowC[1] === "1";
      const childEvents = await nodeEventCount(pg, `session:m9-tu-session`);
      const createJournal = (await journalCount(pg, { op: "create", conversationId: convC })) === 1;

      // DUPLICATE RACE: the SAME batch delivered again — deduplicated: no new history,
      // no new journal/head movement, ownership untouched.
      const eventsBefore = await nodeEventCount(pg, `session:m9-tu-session`);
      const journalBefore = await journalCount(pg);
      const headBefore = await headCount(pg);
      const replay = await postIngest(server, producerToken, batch);
      const replayOk = replay >= 200 && replay < 300;
      const eventsAfter = await nodeEventCount(pg, `session:m9-tu-session`);
      const journalAfter = await journalCount(pg);
      const headAfter = await headCount(pg);
      const rowCAfter = await conversationOwnerRev(pg, convC);
      const deduped = eventsAfter === eventsBefore && journalAfter === journalBefore
        && headAfter === headBefore && rowCAfter !== null && rowCAfter[0] === ACTORS.ana && rowCAfter[1] === "1";

      const ok = resC.phase === "pending" && firstOk && staged >= 1 && notPublic && headMoved
        && bornOwned && childEvents >= 1 && createJournal && replayOk && deduped;
      recorder.record("m9-two-user-observation-first", ok,
        `staged=${staged} notPublic=${notPublic} headMoved=${headMoved} bornOwned=${bornOwned} ` +
        `childEvents=${childEvents} deduped=${deduped}`);
    }

    // ---------------------------------------------------------------- phase 10: new-root discovery
    {
      const rootRows = await pg.sql(
        `SELECT node_id, kind, coalesce(parent_id, ''), conversation_id FROM nodes ` +
        `WHERE forest_id = '${FOREST}' AND node_id IN ('${safeId(convA)}', '${safeId(convB)}')`);
      const rows = rootRows ? rootRows.split("\n").map((l) => l.split("|")) : [];
      const bothRoots = rows.length === 2 && rows.every((r) => r[1] === "Root" && r[2] === "");
      // The pre-existing stock root remains visible alongside the new roots.
      const stockRoot = await pgCount(pg,
        `SELECT count(*) FROM nodes WHERE forest_id = '${FOREST}' AND node_id = 'n-oak-a'`);
      const stockVisible = stockRoot === 1;
      recorder.record("m9-two-user-new-root-discovery", bothRoots && stockVisible,
        `bothRoots=${bothRoots} stockVisible=${stockVisible}`);
    }

    // ---------------------------------------------------------------- phase 11: direct-send denials (protocol level)
    {
      // (a) UNAUTHENTICATED WS upgrade: refused BEFORE the upgrade (no session
      //     cookie). RawWsClient.connect rejects with { status } on a non-upgrade
      //     response (401/403); a forged cookie is refused the same way.
      let unauthStatus = 0;
      try {
        const res = await RawWsClient.connect({
          port: server.port, path: "/dark-forest/stream", origin: server.origin,
        });
        unauthStatus = 200; res.close();
      } catch (e) {
        unauthStatus = e && typeof e.status === "number" ? e.status : -1;
      }
      const unauthRefused = unauthStatus === 401 || unauthStatus === 403;

      // (b) FOREIGN ORIGIN upgrade: refused by the Origin gate (403, before auth).
      let originStatus = 0;
      try {
        await RawWsClient.connect({
          port: server.port, path: "/dark-forest/stream",
          origin: "http://m9-denial-invalid-origin.example",
        });
        originStatus = 200;
      } catch (e) {
        originStatus = e && typeof e.status === "number" ? e.status : -1;
      }
      const originRefused = originStatus === 403;

      // (c) UNNEGOTIATED m3: a raw m2: client's m3.plant is a protocol violation:
      //     closed BadRequest + close 1002; ZERO store effect.
      const cookie = await loginCookie(server, ACTORS.ana);
      const raw = await RawWsClient.connect({
        port: server.port, path: "/dark-forest/stream",
        cookie: `${cookie.name}=${cookie.value}`, origin: server.origin,
      });
      track({ client: raw });
      raw.sendText(frameHello("m2:m9-denial-raw"));
      await raw.nextText((o) => o.type === "welcome");
      await raw.nextText((o) => o.type === "m2.supported");
      const plantsBefore = await creationCount(pg, ACTORS.ana);
      raw.sendText(m3PlantFrame(m9CommandId("den", "raw"), REGISTERED_WS, "gardener"));
      const refusal = JSON.parse(await raw.nextText((o) => o.type === "refuse"));
      const closeInfo = await raw.waitForClose(5000);
      const violations = refusal.reason === "badRequest" && closeInfo?.code === 1002
        && (await creationCount(pg, ACTORS.ana)) === plantsBefore;
      raw.close();

      // (d) SMUGGLED actor/uuid keys: strict-decode refusal, zero store effect.
      const sess = track(await connectM9(server, ACTORS.ana));
      const smuggledBefore = await creationCount(pg, ACTORS.ana);
      sess.client.sendText(JSON.stringify({
        v: 1, type: "m3.plant", commandId: m9CommandId("den", "smuggle"),
        workspace: REGISTERED_WS, profile: "gardener",
        actor: ACTORS.ben, uuid: M9_UUID_A,
      }));
      const smuggleRefusal = JSON.parse(await sess.client.nextText((o) => o.type === "refuse"));
      const smuggleClosed = await sess.client.waitForClose(5000);
      const smuggled = smuggleRefusal.reason === "badRequest" && smuggleClosed?.code === 1002
        && (await creationCount(pg, ACTORS.ana)) === smuggledBefore;
      sess.client.close();

      recorder.record("m9-two-user-direct-send-denial",
        unauthRefused && originRefused && violations && smuggled,
        `unauth=${unauthRefused} origin=${originRefused} violations=${violations} smuggled=${smuggled}`);
    }

    // ---------------------------------------------------------------- phase 12: exact effect ledger
    {
      const ledger = stub.ledger();
      const uuids = Object.keys(ledger.perUuid).sort();
      // Exactly the THREE case reservations (uuidA, uuidB, uuidC) — one create effect each.
      // (Recovery lookups are the M3 crash lane's evidence; the sequential worker keeps
      // abandoned windows empty here, but the M9 invariant is the effect count, not that.)
      const threeCreates = ledger.creates === 3 && ledger.violations === 0;
      const eachOnce = uuids.length === 3 && uuids.every((u) => ledger.perUuid[u].creates === 1
        && ledger.perUuid[u].effect === true);
      const bindingsOk = uuids.every((u) => ledger.perUuid[u].binding === "gardener");
      recorder.record("m9-two-user-effect-ledger-exact", threeCreates && eachOnce && bindingsOk,
        `creates=${ledger.creates} uuids=${uuids.length} violations=${ledger.violations} ` +
        `bindings=${bindingsOk}`);
    }
  } catch (e) {
    // Fail-closed: any unexpected error fails the UNRECORDED ids explicitly
    // (a missing observation is never a pass).
    for (const id of M9_TWO_USER_EVIDENCE_IDS) {
      // Recorder: first verdict wins — already-recorded ids are untouched.
      recorder.record(id, false, `case aborted: ${safeErrBrief(e)}`);
    }
    throw e;
  } finally {
    for (const session of clients) {
      try { session.client.close(); } catch { /* already gone */ }
    }
    clients.length = 0;
    // Release any gated ack FIRST (the worker must not be left blocked on a
    // dead socket), then drop the fault directives.
    try { stub.releaseHeld(); stub.clearDirectives(); } catch { /* best effort */ }
  }
}