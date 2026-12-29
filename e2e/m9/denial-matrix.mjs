// DarkForest M9 integration lane — PROTOCOL-LEVEL DENIAL MATRIX case module
// (e2e/m9/denial-matrix.mjs). Owner: THIS FILE ONLY (M9 integration assignment).
// Frozen sibling harness modules are IMPORTED, never edited.
//
// CASE: `m9-denial-matrix` — the M9 denial invariants verified with DIRECT
// protocol sends (raw WS frames, raw HTTP, read-only SQL), NOT disabled-UI
// assertions: unauthenticated/foreign-origin access, unnegotiated M3 frames,
// smuggled actor/uuid keys, invalid workspace/profile, the test-session actor
// whitelist, reader-scope limits, stale revisions, cross-family command-key
// reuse, idempotent replay, and terminal-phase invisibility. Every denial is
// COUNT-ONLY evidence (closed vocabularies, counts, revisions) — never a
// payload, cookie or token.
//
// STATIC-ONLY: NOT executed in the writing slot; the first live run belongs
// to the coordinator's authorized build/e2e slot. PREREQUISITES (the
// coordinator's registration provides them): the m6-real-analog server config
// AND the run-owned fake Canvas stub (the terminal-phase id needs the gated
// refusal directive) on the fresh run-owned disposable isolation.
//
// LANE SPLIT (honest scope): store-level revocation/reclaim/CAS semantics are
// verified by the M9 SERVER suites (M9CreatorOwnershipSpec / M9RecoveryRaceSpec)
// against the real reference interpreter; this matrix covers the PROTOCOL-
// REACHABLE denial subset on the real stack. Registered-but-ungranted-profile
// denial needs an injected config (server-suite scope); the e2e boundary uses
// the UNREGISTERED profile variant (standard fixture config).
//
// EVIDENCE: exactly the 12 ids in M9_DENIAL_EVIDENCE_IDS, each recorded
// EXACTLY ONCE (Recorder: first verdict wins).
import { RawWsClient, frameHello } from "../harness/wsclient.mjs";
import { loginCookie } from "../harness/browser.mjs";
import {
  M9_DENIAL_EVIDENCE_IDS, M9_UUID_A, FOREST, ACTORS, REGISTERED_WS,
  connectM9, m3PlantFrame, m1ClaimFrame, safeId, safeErrBrief, boundedWaitAsync,
  creationCount, refusalCount, conversationCount, conversationOwnerRev,
  journalCount, receiptCount, headCount,
  m9CommandId,
} from "./fixture.mjs";

const STOCK_CONV = "conv-oak-target"; // seeded synthetic stock conversation (rev 7, free)
const STOCK_REV = 7;

export async function runM9DenialMatrix({ server, pg, recorder, stub }) {
  const clients = []; // every raw WS client this case opens (closed on EVERY path)
  const track = (client) => { clients.push(client); return client; };

  try {
    // ---------------------------------------------------------------- 1. unauthenticated upgrade
    {
      // NO session cookie: the upgrade is refused BEFORE any WebSocket opens (401).
      let status = 0;
      try {
        const res = await RawWsClient.connect({
          port: server.port, path: "/dark-forest/stream", origin: server.origin,
        });
        status = 200; res.close();
      } catch (e) {
        status = e && typeof e.status === "number" ? e.status : -1;
      }
      // A FORGED/expired cookie is refused the same way (no session is ever trusted).
      let forged = 0;
      try {
        const res = await RawWsClient.connect({
          port: server.port, path: "/dark-forest/stream",
          cookie: "df_session=m9-forged-not-a-real-session-token",
          origin: server.origin,
        });
        forged = 200; res.close();
      } catch (e) {
        forged = e && typeof e.status === "number" ? e.status : -1;
      }
      recorder.record("m9-denial-unauthenticated-ws",
        (status === 401 || status === 403) && (forged === 401 || forged === 403),
        `anon=${status} forged=${forged}`);
    }

    // ---------------------------------------------------------------- 2. foreign origin
    {
      let status = 0;
      try {
        const res = await RawWsClient.connect({
          port: server.port, path: "/dark-forest/stream",
          origin: "http://m9-denial-invalid-origin.example",
        });
        status = 200; res.close();
      } catch (e) {
        status = e && typeof e.status === "number" ? e.status : -1;
      }
      recorder.record("m9-denial-foreign-origin", status === 403, `origin=${status}`);
    }

    // ---------------------------------------------------------------- 3. unnegotiated M3 frame
    {
      const cookie = await loginCookie(server, ACTORS.ana);
      const raw = track(await RawWsClient.connect({
        port: server.port, path: "/dark-forest/stream",
        cookie: `${cookie.name}=${cookie.value}`, origin: server.origin,
      }));
      raw.sendText(frameHello("m2:m9-denial-raw"));
      await raw.nextText((o) => o.type === "welcome");
      await raw.nextText((o) => o.type === "m2.supported");
      // ZERO M3 frames may arrive on a raw m2: connection (opt-in, never silent).
      const creationsBefore = await creationCount(pg, ACTORS.ana);
      const refusalCmd = m9CommandId("den", "raw-plant");
      const refusalsBefore = await refusalCount(pg, ACTORS.ana, refusalCmd);
      raw.sendText(m3PlantFrame(refusalCmd, REGISTERED_WS, "gardener"));
      const refusal = JSON.parse(await raw.nextText((o) => o.type === "refuse"));
      const closeInfo = await raw.waitForClose(5000);
      const creationsAfter = await creationCount(pg, ACTORS.ana);
      const refusalsAfter = await refusalCount(pg, ACTORS.ana, refusalCmd);
      raw.close();
      recorder.record("m9-denial-unnegotiated-m3",
        refusal.reason === "badRequest" && closeInfo?.code === 1002
        && creationsAfter === creationsBefore && refusalsAfter === refusalsBefore,
        `refuse=${refusal.reason} close=${closeInfo?.code} storeUnmoved=${creationsAfter === creationsBefore}`);
    }

    // ---------------------------------------------------------------- 4. smuggled actor/uuid keys
    {
      const sess = track(await connectM9(server, ACTORS.ana));
      const before = await creationCount(pg, ACTORS.ana);
      sess.client.sendText(JSON.stringify({
        v: 1, type: "m3.plant", commandId: m9CommandId("den", "smuggle"),
        workspace: REGISTERED_WS, profile: "gardener",
        actor: ACTORS.ben, uuid: M9_UUID_A,
      }));
      const refusal = JSON.parse(await sess.client.nextText((o) => o.type === "refuse"));
      const closeInfo = await sess.client.waitForClose(5000);
      const after = await creationCount(pg, ACTORS.ana);
      sess.client.close();
      recorder.record("m9-denial-smuggled-actor-uuid",
        refusal.reason === "badRequest" && closeInfo?.code === 1002 && after === before,
        `refuse=${refusal.reason} close=${closeInfo?.code} storeUnmoved=${after === before}`);
    }

    // ---------------------------------------------------------------- 5. invalid workspace
    {
      const cmd = m9CommandId("den", "bad-ws");
      const sess = track(await connectM9(server, ACTORS.ana));
      const headBefore = await headCount(pg);
      sess.client.sendText(m3PlantFrame(cmd, "m9-unregistered-workspace", "gardener"));
      const rejection = JSON.parse(await sess.client.nextText((o) =>
        o.type === "m3.rejected" && o.commandId === cmd));
      sess.client.close();
      // CLOSED refusal (no uuid/phase/reason) + a PRIVATE refusal receipt; NO creation row.
      const receipt = await refusalCount(pg, ACTORS.ana, cmd);
      const creations = await creationCount(pg, ACTORS.ana);
      const headStill = (await headCount(pg)) === headBefore;
      recorder.record("m9-denial-invalid-workspace",
        rejection.code === "unavailable" && receipt === 1 && headStill,
        `code=${rejection.code} receipt=${receipt} headStill=${headStill} creations=${creations}`);
    }

    // ---------------------------------------------------------------- 6. invalid profile
    {
      const cmd = m9CommandId("den", "bad-profile");
      const sess = track(await connectM9(server, ACTORS.ana));
      sess.client.sendText(m3PlantFrame(cmd, REGISTERED_WS, "m9-unregistered-profile"));
      const rejection = JSON.parse(await sess.client.nextText((o) =>
        o.type === "m3.rejected" && o.commandId === cmd));
      sess.client.close();
      const receipt = await refusalCount(pg, ACTORS.ana, cmd);
      // The refusal binds the command key: a REPLAY never silently plants — at this
      // boundary the replay is the SAME closed refusal.
      const sess2 = track(await connectM9(server, ACTORS.ana));
      sess2.client.sendText(m3PlantFrame(cmd, REGISTERED_WS, "m9-unregistered-profile"));
      const replay = JSON.parse(await sess2.client.nextText((o) =>
        (o.type === "m3.rejected" || o.type === "m3.result") && o.commandId === cmd));
      sess2.client.close();
      recorder.record("m9-denial-invalid-profile",
        rejection.code === "unavailable" && receipt === 1 && replay.type === "m3.rejected"
        && replay.code === "unavailable",
        `code=${rejection.code} receipt=${receipt} replay=${replay.type}/${replay.code ?? "-"}`);
    }

    // ---------------------------------------------------------------- 7. outsider actor (session whitelist)
    {
      // The synthetic test-session endpoint issues sessions ONLY for the seeded
      // whitelist (ana/ben/rae): an unwhitelisted actor gets a bounded 400 and NO
      // session — the outsider can never reach an authenticated surface.
      const res = await fetch(`${server.origin}/dark-forest/test-session`, {
        method: "POST",
        headers: { "Content-Type": "application/json", Origin: server.origin },
        body: JSON.stringify({ actor: "m9-outsider-not-whitelisted" }),
      });
      const noCookie = !(res.headers.getSetCookie?.() ?? []).some((c) => c.startsWith("df_session="));
      await res.body?.cancel?.().catch?.(() => {});
      recorder.record("m9-denial-outsider-actor", res.status === 400 && noCookie,
        `status=${res.status} noSession=${noCookie}`);
    }

    // ---------------------------------------------------------------- 8. reader scope limits
    {
      const sess = track(await connectM9(server, ACTORS.rae));
      const raeNoChoices = Array.isArray(sess.choices) && sess.choices.length === 0;
      // rae's plant: closed authorization refusal (no Plant membership) + private receipt.
      const cmd = m9CommandId("den", "rae-plant");
      sess.client.sendText(m3PlantFrame(cmd, REGISTERED_WS, "gardener"));
      const rejection = JSON.parse(await sess.client.nextText((o) =>
        o.type === "m3.rejected" && o.commandId === cmd));
      const receipt = await refusalCount(pg, ACTORS.rae, cmd);
      // rae's CLAIM on the stock conversation: no Claim grant => Unavailable (no leak).
      sess.client.sendText(m1ClaimFrame(m9CommandId("den", "rae-claim"), STOCK_CONV, STOCK_REV));
      const claimOut = JSON.parse(await sess.client.nextText((o) =>
        o.type === "result" && o.conversationId === STOCK_CONV));
      sess.client.close();
      const stockRow = await conversationOwnerRev(pg, STOCK_CONV);
      recorder.record("m9-denial-reader-no-plant",
        raeNoChoices && rejection.code === "unavailable" && receipt === 1
        && claimOut.outcome === "unavailable"
        && stockRow !== null && stockRow[0] === "" && stockRow[1] === String(STOCK_REV),
        `noChoices=${raeNoChoices} plant=${rejection.code} receipt=${receipt} claim=${claimOut.outcome}`);
    }

    // ---------------------------------------------------------------- 9. stale revision
    {
      const cmd = m9CommandId("den", "stale-claim");
      const sess = track(await connectM9(server, ACTORS.ana));
      // ana observes rev 0 (stale — the stock row sits at rev 7): the refusal carries
      // the FRESH authorized view; ZERO mutation (rev unmoved, no journal, unowned).
      const journalBefore = await journalCount(pg, { conversationId: STOCK_CONV });
      sess.client.sendText(m1ClaimFrame(cmd, STOCK_CONV, 0));
      const out = JSON.parse(await sess.client.nextText((o) =>
        o.type === "result" && o.conversationId === STOCK_CONV));
      sess.client.close();
      const stockRow = await conversationOwnerRev(pg, STOCK_CONV);
      const journalAfter = await journalCount(pg, { conversationId: STOCK_CONV });
      recorder.record("m9-denial-stale-revision",
        out.outcome === "conflict" && out.observed !== null && out.observed.claimRev === String(STOCK_REV)
        && stockRow !== null && stockRow[0] === "" && stockRow[1] === String(STOCK_REV)
        && journalAfter === journalBefore,
        `outcome=${out.outcome} freshRev=${out.observed?.claimRev ?? "-"} unmoved=${stockRow?.[1] === String(STOCK_REV)} ` +
        `journalDelta=${journalAfter - journalBefore}`);
    }

    // ---------------------------------------------------------------- 10. cross-family command-key reuse
    {
      const cmd = m9CommandId("den", "cross-family");
      const sess = track(await connectM9(server, ACTORS.ana));
      // 1. A CREATION under the command id (pending).
      sess.client.sendText(m3PlantFrame(cmd, REGISTERED_WS, "gardener"));
      const plantOut = JSON.parse(await sess.client.nextText((o) =>
        o.type === "m3.result" && o.commandId === cmd));
      sess.client.close();
      // 2. An M1 CLAIM under the SAME command id: the shared key space refuses it —
      //    closed BadRequest + protocol close; ZERO claim effect.
      const cookie = await loginCookie(server, ACTORS.ana);
      const raw = track(await RawWsClient.connect({
        port: server.port, path: "/dark-forest/stream",
        cookie: `${cookie.name}=${cookie.value}`, origin: server.origin,
      }));
      raw.sendText(frameHello("m2:m9-denial-cross"));
      await raw.nextText((o) => o.type === "welcome");
      await raw.nextText((o) => o.type === "m2.supported");
      raw.sendText(m1ClaimFrame(cmd, STOCK_CONV, STOCK_REV));
      const refusal = JSON.parse(await raw.nextText((o) => o.type === "refuse"));
      const closeInfo = await raw.waitForClose(5000);
      raw.close();
      const claimReceipts = await receiptCount(pg, ACTORS.ana, cmd);
      const stockRow = await conversationOwnerRev(pg, STOCK_CONV);
      recorder.record("m9-denial-cross-family-reuse",
        plantOut.phase === "pending" && refusal.reason === "badRequest" && closeInfo?.code === 1002
        && claimReceipts === 0 && stockRow !== null && stockRow[0] === ""
        && stockRow[1] === String(STOCK_REV),
        `plant=${plantOut.phase} refuse=${refusal.reason} close=${closeInfo?.code} receipts=${claimReceipts}`);
    }

    // ---------------------------------------------------------------- 11. idempotent replay (duplicate command)
    {
      const cmd = m9CommandId("den", "replay-claim");
      const sess = track(await connectM9(server, ACTORS.ana));
      const journalBefore = await journalCount(pg, { conversationId: STOCK_CONV });
      // 1. Claim the stock conversation at its seeded revision.
      sess.client.sendText(m1ClaimFrame(cmd, STOCK_CONV, STOCK_REV));
      const first = JSON.parse(await sess.client.nextText((o) =>
        o.type === "result" && o.conversationId === STOCK_CONV));
      // 2. The IDENTICAL command replays the recorded outcome WITHOUT re-applying.
      sess.client.sendText(m1ClaimFrame(cmd, STOCK_CONV, STOCK_REV));
      const replay = JSON.parse(await sess.client.nextText((o) =>
        o.type === "result" && o.conversationId === STOCK_CONV));
      sess.client.close();
      const stockRow = await conversationOwnerRev(pg, STOCK_CONV);
      const journalAfter = await journalCount(pg, { conversationId: STOCK_CONV });
      const receipts = await receiptCount(pg, ACTORS.ana, cmd);
      // ONE application: exactly ONE new journal row, ONE receipt, rev advanced once.
      recorder.record("m9-denial-duplicate-replay",
        first.outcome === "claimed" && replay.outcome === "claimed"
        && stockRow !== null && stockRow[0] === ACTORS.ana
        && stockRow[1] === String(STOCK_REV + 1)
        && journalAfter === journalBefore + 1 && receipts === 1,
        `first=${first.outcome} replay=${replay.outcome} rev=${stockRow?.[1] ?? "-"} ` +
        `journalDelta=${journalAfter - journalBefore} receipts=${receipts}`);
    }

    // ---------------------------------------------------------------- 12. terminal phase invisibility
    {
      const cmd = m9CommandId("den", "terminal");
      // Every earlier reservation of THIS case must be settled first: the refuse
      // directive must never be consumed by an earlier phase's pending job.
      const priorSettled = await boundedWaitAsync(async () => {
        const row = await pg.sqlRow(
          `SELECT count(*) FROM creations WHERE forest_id = '${FOREST}' AND dispatch_state <> 'settled'`);
        return row !== null && row[0] === "0";
      });
      // Arm the DEFINITE refusal BEFORE the plant: the worker dispatches into the
      // gated refusal; one release settles the creation Failed (terminal).
      stub.armCreate({ times: 1, mode: "refuse", code: "refused" });
      const sess = track(await connectM9(server, ACTORS.ana));
      sess.client.sendText(m3PlantFrame(cmd, REGISTERED_WS, "gardener"));
      const plantOut = JSON.parse(await sess.client.nextText((o) =>
        o.type === "m3.result" && o.commandId === cmd));
      const held = await boundedWaitAsync(() => stub.heldUuids().length === 1);
      stub.releaseHeld(); // open the gated refusal ack
      // Wait (bounded) for the terminal phase in SQL.
      const settled = await boundedWaitAsync(async () => {
        const row = await pg.sqlRow(
          `SELECT phase FROM creations WHERE forest_id = '${FOREST}' AND command_id = '${safeId(cmd)}'`);
        return row !== null && row[0] === "failed";
      });
      sess.client.close();
      const row = await pg.sqlRow(
        `SELECT coalesce(settle_outcome, ''), coalesce(settle_reason, '') ` +
        `FROM creations WHERE forest_id = '${FOREST}' AND command_id = '${safeId(cmd)}'`);
      const canvasId = plantOut.canvasId;
      // The stub ledger keys by the BARE reservation uuid (canvasId is `canvas:<uuid>`).
      const terminalUuid = canvasId.startsWith("canvas:") ? canvasId.slice("canvas:".length) : canvasId;
      // The refusal was consumed by THIS creation (not an earlier job): the stub
      // ledger records the definite refusal under the server-minted uuid.
      const refusedHere = priorSettled && held && settled
        && stub.entry(terminalUuid) !== null && stub.entry(terminalUuid).refused === true
        && stub.entry(terminalUuid).effect === false;
      // Terminal Failed: NO conversation row, NO claimability, NO public visibility.
      const convRows = await conversationCount(pg, canvasId);
      const sess2 = track(await connectM9(server, ACTORS.ana));
      sess2.client.sendText(m1ClaimFrame(m9CommandId("den", "terminal-claim"), canvasId, 0));
      const claimOut = JSON.parse(await sess2.client.nextText((o) =>
        o.type === "result" && o.conversationId === canvasId));
      sess2.client.close();
      const journalForCanvas = await journalCount(pg, { conversationId: canvasId });
      stub.clearDirectives();
      recorder.record("m9-denial-terminal-no-visibility",
        plantOut.phase === "pending" && refusedHere
        && row !== null && row[0] === "failed" && row[1] === "refused"
        && convRows === 0 && claimOut.outcome === "unavailable" && journalForCanvas === 0,
        `pending=${plantOut.phase} refusedHere=${refusedHere} outcome=${row?.[0] ?? "-"} ` +
        `convRows=${convRows} claim=${claimOut.outcome} journal=${journalForCanvas}`);
    }
  } catch (e) {
    // Fail-closed: any unexpected error fails the UNRECORDED ids explicitly.
    for (const id of M9_DENIAL_EVIDENCE_IDS) {
      recorder.record(id, false, `case aborted: ${safeErrBrief(e)}`);
    }
    throw e;
  } finally {
    for (const client of clients) {
      try { client.close(); } catch { /* already gone */ }
    }
    clients.length = 0;
    // Release any gated ack FIRST (the worker must not be left blocked on a
    // dead socket), then drop the fault directives.
    try { stub.releaseHeld(); stub.clearDirectives(); } catch { /* best effort */ }
  }
}