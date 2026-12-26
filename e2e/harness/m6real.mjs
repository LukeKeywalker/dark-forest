// M6 REAL case (executor F, [M6-REOPEN-REAL-20261225] REAL-1/REAL-2/REAL-3 —
// the "guarded real e2e harness" integrator). ONE explicit case — `m6-real` —
// with NARROW REAL obligations against the REAL stack via the existing
// run-owned lifecycle (e2e/run): fresh disposable run-owned PostgreSQL
// (never reused), the REAL Scala darkforest.server.Main from the exported
// classpath, the REAL WebSocket protocol, REAL authenticated synthetic
// producer ingest, ana+ben REAL browser sessions on the OPTIMIZED bundle,
// the run-owned fake external Canvas stub (fake Canvas ONLY — this case
// performs NO real Canvas actions and NO manage actions).
//
// REAL-2 scope (replaces the earlier speculative draft — UNRUN plant /
// settings / filters / wheel / proof phases were REMOVED: they are covered
// by the existing 221-observation regression, untouched here):
//   1. stock-seed baseline asserted SEPARATELY (read-only, BEFORE ingest);
//   2. genuine postIngest (ingest.mjs) in BOUNDED batch sizes + SQL parity
//      of PgStore rows/events (read-only; NO SQL mutation anywhere);
//   3. claim of the FIXTURE's selectedId through the REAL accessible list
//      (never the stock target), canonical canvas:uuid conversation verified,
//      visible owner badge on both sessions + exact SQL owner/revision;
//   4. AFTER the claim and BEFORE any mutation: A's exported paired driver
//      runRealPairs({server, browser, actor:'ana', fixture, outDir}) — A
//      handles Python, K proofs IN-PROCESS (no standalone proofs here) and
//      the W wheel; outDir is a NEW mkdirSync(mode 0700) EMPTY subdir
//      `${runDir}/real-pairs` (never a separate direct root); the 10
//      expected cases are asserted NONVACUOUSLY from the returned
//      {ok, cases:[{id,ok,assertions,...}], wheel, ...};
//   5. a real POST patch batch with an ACTUAL live update on the SAME
//      selected node (NO assumed generation change, no nonblank fallback):
//      REAL-3 — the assignment patch rides a REAL `link` event (NOT metadata:
//      the closed MetadataField vocabulary has no assignment; link carries
//      FieldsData.assignment -> WindowTitle canvas-title rule) and the SAME
//      batch patches the run state finished -> paused (valid RunState wire);
//      the EXACT title + Paused are asserted on the selected inspector;
//   6. a REAL run-owned WS loss via server.crash() (SIGKILL, abrupt) +
//      server.restart() (same bound port, base overlay preserved by
//      server.mjs; #kill() no-ops after crash()) observing live ->
//      disconnect -> reconnected with the test sessions SURVIVING, plus the
//      ACTUAL post-reconnect selected detailed state/title/claims from the
//      DOM (owner AND exact rev, patched title, paused state persist).
//
// REAL-3 corrections: pg.sqlRow RETURNS AN ARRAY (never split again);
// fixture.conversationId is the RAW uuid suffix while fixture.selectedId is
// "canvas:"+uuid — the CANONICAL SQL conversation id used for EVERY
// conversation/audit/journal/nodes lookup; exact raw ingest_events assertion
// for all input ids (restricted id charset before interpolation) + active
// node_events bridge presence; detailed storage: selected birth millis =
// Math.round(expected.perNode[selectedId].born*1000), outcome source_time
// millis, typed-record state vs SQL status mirror; postIngest success = 204;
// wheel.ok === true strict; owner AND rev required on BOTH sessions.
//
// REAL-4 corrections: EXACT SQL facts (typed recordState === expected.state
// === 'finished', selectedKind === 'Root', status mirror 'Settled', producer
// 63 node rows in ingest_nodes); preClaim free rev0 + revAfter EXACTLY 1;
// patch/reconnect read the EXACT .m6-run-heading text and
// .m6-status-line [data-state] 'paused' (M6Inspector selectors — never a
// .inspector string partial); ACTUAL selection + exact row aria (treeitem +
// aria-selected/aria-pressed) required; the fallback re-click is REMOVED (a
// re-click is never a reconnect pass); success markers are written ONLY when
// no observation recorded false. Contexts: main.mjs owns closeContexts +
// browser.close() in its finally — every context m6real opens is pushed into
// the shared array (no orphans).
//
// The fixture comes from P's module e2e/m6/real-fixture.mjs
// (buildRealFixture — DYNAMIC import so a pending module can NEVER gate
// startup of any other case). main.mjs sets DF_M4_NOW_SECONDS to the
// fixture's exact frozen clock (strict synthetic decimal) BEFORE server
// start for THIS case only. No secrets ever printed/recorded; sanitized
// synthetic phase markers and failure.json persist under runDir for
// troubleshooting (no private log access exists).
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";
import {
  makeContext, waitUntil, ensureListViewOpen, connectionState, TARGET,
} from "./browser.mjs";
import { openM2App, domRowIds } from "./m2.mjs";
import { postIngest } from "./ingest.mjs";

export const M6_REAL_EVIDENCE_IDS = Object.freeze([
  "m6real-stock-baseline",
  "m6real-ingest-bounded-batches",
  "m6real-sql-store-parity",
  "m6real-list-selected-claim",
  "m6real-list-authority",
  "m6real-filter-authority",
  "m6real-driver-pairs",
  "m6real-driver-cases-expected",
  "m6real-patch-live-title",
  "m6real-reconnect-persists-selected",
]);

// The 10 paired cases A's driver must return (REAL-2 expected inventory).
export const M6_REAL_EXPECTED_CASES = Object.freeze([
  "default", "selected", "history", "mobile-selected",
  "zoom-40", "zoom-55", "zoom-70", "zoom-85", "zoom-115", "zoom-130",
]);

// BOUNDED producer batch size: far below the server's 500-event ceiling
// (ingest.mjs proves 500/204 vs 501/400) — every batch is a genuine
// authenticated POST /ingest answered 204.
const INGEST_BATCH_LIMIT = 20;

const CANONICAL_CONVERSATION_RE = /^canvas:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

const m6Err = (msg) => new Error(`m6real: ${msg}`);

async function boundedWait(fn, description, { timeoutMs = 15000, pollMs = 150 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (err) {
    return { ok: false, error: String(err?.message ?? err).slice(0, 200) };
  }
}

// ingest.mjs ev() grammar (frozen): { id, node, t, kind, data, ...extra }.
function ev(id, node, t, kind, data, extra = {}) {
  return { id, node, t, kind, data, ...extra };
}

// REAL-8 stock/fixture facts (known — no fallback): the fresh isolate carries
// 7 stock rows; after the 63-node fixture ingest the full list is 70 rows
// (7 stock + 63 fixture); the private/foreign ids must NEVER appear.
const STOCK_ROWS = 7;
const FULL_LIST_ROWS = 70;
// REAL-10: excluding finished leaves EXACTLY 32 rows (seed 21627 fixture
// facts confirmed repeatedly: 70 -> 32 -> 70; the fixture is seed-invariant,
// consistent with the 63-node/sample-id/70-row known facts above).
const HIDDEN_LIST_ROWS = 32;
const STOCK_PRIVATE_IDS = Object.freeze(["n-oak-secret", "n-maple-1"]);

// REAL-10: B's shared human filter labels — the closed LegacyOutcomes set
// (M4Filters) keyed by [data-filter][data-value], mapped through the shared
// outcomeLabel/activityLabel table (M6GraphScene). EXACT, no alternatives.
const OUTCOME_LABELS = Object.freeze({
  failed: "Failed", waiting: "Waiting for approval", running: "In progress",
  finished: "Finished", paused: "Paused", idle: "Idle", unknown: "Not reported",
});

/** REAL-8: #filter-summary carries the frozen "N runs ..." format (the
 *  legacy summaryCount parity) — read passively, never forced. */
async function summaryCount(page) {
  const text = await page.evaluate(
    () => document.querySelector("#filter-summary")?.textContent ?? "");
  const m = /^(\d+) runs/.exec(text.trim());
  return m !== null ? Number(m[1]) : null;
}

/** REAL-10: the full #filter-summary text (passive read — the frozen
 *  "N runs · …" line carries the active-criteria parts). */
async function summaryText(page) {
  return (await page.evaluate(
    () => document.querySelector("#filter-summary")?.textContent ?? "")).trim();
}

/** REAL-8: measured honest traversal of the VIRTUALIZED list (~5 rows
 *  mounted at 320px): REAL focus on the first row + REAL ArrowDown presses,
 *  reading the published DOM after every step (through the first maxSteps
 *  visible nodes). Records the FIRST read of every target id that mounts
 *  (undefined when never mounted) plus the set of all ids ever seen. Bounded
 *  by maxSteps — no unbounded loops, no forced state, real controls only. */
async function traverseList(page, targets, { maxSteps = 12, timeoutMs = 15000 } = {}) {
  const first = page.locator("[data-m2-id]").first();
  await first.waitFor({ state: "attached", timeout: timeoutMs });
  await first.focus();
  const reads = {};
  const seenIds = new Set();
  const readStep = async () => {
    const rows = await page.evaluate(() =>
      [...document.querySelectorAll("[data-m2-id]")].map((el) => ({
        id: el.getAttribute("data-m2-id"),
        heading: el.querySelector(".card-heading")?.textContent?.trim() ?? null,
        status: el.querySelector(".m6-list-status")?.textContent?.trim() ?? null,
      })));
    for (const r of rows) {
      seenIds.add(r.id);
      if (targets.includes(r.id) && reads[r.id] === undefined) reads[r.id] = r;
    }
  };
  await readStep();
  for (let step = 0; step < maxSteps; step += 1) {
    if (targets.every((t) => reads[t] !== undefined)) break;
    await page.keyboard.press("ArrowDown");
    await readStep();
  }
  return { reads, seenIds };
}

/** Sanitization for the runDir troubleshooting markers: Bearer tokens, long
 *  hex runs and absolute paths never leave the harness (the Recorder's own
 *  rules applied again defensively — no secrets, no private state). */
function redact(s) {
  return String(s)
    .replace(/Bearer\s+\S+/g, "Bearer <redacted>")
    .replace(/\b[0-9a-fA-F]{32,}\b/g, "<hex>")
    .replace(/\/[A-Za-z0-9_.\-/]+/g, "<path>")
    .slice(0, 400);
}

// ---------------------------------------------------------------------------
// runM6Real — dispatched from main.mjs with the run-owned lifecycle handles.
// ---------------------------------------------------------------------------
export async function runM6Real({ server, pg, browser, contexts, recorder, repoRoot, producerToken, seed, runDir }) {
  if (!producerToken) throw m6Err("m6-real requires the in-memory producer token (real producer ingest)");
  if (!server || !pg || !browser) throw m6Err("m6-real requires the run-owned server/pg/browser handles");

  // Sanitized synthetic phase markers + failure.json under runDir (no
  // private log access exists; these files carry synthetic facts ONLY).
  const phases = [];
  // Phase-marker tracking ONLY (sanitized synthetic facts for the runDir
  // troubleshooting files). The e2e/run coverage attestation requires a
  // LITERAL recorder.record("<id>" call per id in the mapped case module,
  // so every phase records twice: marker push + literal record (the
  // Recorder sanitizes again with the frozen rules).
  const phase = (id, ok, detail) => {
    phases.push({ id, ok, detail: redact(detail) });
  };
  const writeTroubleshooting = (failure) => {
    try {
      fs.mkdirSync(runDir, { recursive: true, mode: 0o700 });
      if (failure) {
        fs.writeFileSync(path.join(runDir, "m6real-failure.json"), JSON.stringify({
          case: "m6-real", seed, ok: false,
          error: redact(failure.message ?? failure),
          phases,
        }, null, 2) + "\n", { mode: 0o600 });
      } else {
        fs.writeFileSync(path.join(runDir, "m6real-markers.json"), JSON.stringify({
          case: "m6-real", seed, ok: true, phases,
        }, null, 2) + "\n", { mode: 0o600 });
      }
    } catch { /* troubleshooting artifacts are best-effort; verdicts live in the Recorder */ }
  };

  try {
    // --- P's fixture (dynamic import: a pending module never gates startup).
    const fixtureMod = await import("../m6/real-fixture.mjs");
    if (typeof fixtureMod.buildRealFixture !== "function") {
      throw m6Err("e2e/m6/real-fixture.mjs must export buildRealFixture({seed})");
    }
    const fixture = fixtureMod.buildRealFixture({ seed });
    for (const key of ["events", "selectedId", "conversationId", "frozenNowSeconds", "expected"]) {
      if (fixture[key] === undefined) throw m6Err(`fixture.${key} is missing (P contract)`);
    }
    const events = fixture.events;
    const nodeIds = [...new Set(events.map((e) => e.node))];

    // REAL-3: restricted id charset BEFORE any SQL interpolation (the same
    // charset the producer contract enforces — ingest.mjs SAFE_ID_RE). Any id
    // outside it fails closed; it NEVER reaches a query.
    const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;
    for (const id of [...nodeIds, ...events.map((e) => e.id)]) {
      if (!SAFE_ID_RE.test(id)) throw m6Err(`id outside the restricted charset: '${id}'`);
    }
    // P contract (REAL-3): conversationId is the RAW uuid suffix; selectedId is
    // "canvas:" + uuid — the CANONICAL SQL conversation id. selectedId is used
    // for EVERY conversation/audit/journal/nodes lookup.
    const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
    if (!UUID_RE.test(fixture.conversationId)) {
      throw m6Err(`fixture.conversationId must be a raw uuid (P contract), got '${fixture.conversationId}'`);
    }
    if (fixture.selectedId !== `canvas:${fixture.conversationId}`) {
      throw m6Err("fixture.selectedId must equal 'canvas:' + conversationId (P contract)");
    }
    if (!CANONICAL_CONVERSATION_RE.test(fixture.selectedId)) {
      throw m6Err("fixture.selectedId is not a canonical canvas:uuid id");
    }
    // Detailed-storage expectations (P contract): expected.perNode[selectedId].born
    // (Unix seconds) — fail-closed when absent; NO nonblank fallback for known
    // facts. The selected node's OUTCOME event feeds the source_time millis check.
    const perNode = fixture.expected?.perNode;
    const selectedExpect = perNode?.[fixture.selectedId];
    if (selectedExpect === undefined || typeof selectedExpect.born !== "number") {
      throw m6Err("fixture.expected.perNode[selectedId].born missing (P contract)");
    }
    const selectedOutcome = events.find((e) => e.node === fixture.selectedId && e.kind === "outcome");
    if (!selectedOutcome) throw m6Err("fixture has no outcome event for selectedId (P contract)");

    // --- Phase 1: stock-seed baseline, asserted SEPARATELY before ingest
    // (read-only; the run-owned isolate is fresh — never prior state).
    const baseline = await pg.conversationRow(TARGET);
    const auditBefore = await pg.auditRows();
    const stockSqlOk = baseline[0] === "" && baseline[1] === "7" && auditBefore.length === 0;
    // REAL-8: pre-ingest STOCK UI proof — a SEPARATE fresh openM2App list,
    // measured honest traversal (real focus + ArrowDown; the list
    // virtualizes ~5 rows at 320px), the three stock labels EXACT (n-oak-a
    // 'Failed', n-oak-b 'Not reported', n-oak-old 'Finished'), private
    // n-oak-secret / n-maple-1 ABSENT from the DOM, full #filter-summary 7.
    // The screenshot is BEST-EFFORT (health-watched optional — a skipped PNG
    // is NOT a proof failure; the DOM facts are the proof). The stock
    // context CLOSES before any ingest. No seed or data is altered.
    const stockCtx = await makeContext(browser, server, "ana");
    let stockUi = null;
    let stockShot = "not-attempted";
    try {
      const stockPage = await openM2App(stockCtx, server);
      await ensureListViewOpen(stockPage, { rowSelector: "[data-m2-id]", timeoutMs: 15000 });
      const { reads, seenIds } = await traverseList(stockPage,
        ["n-oak-a", "n-oak-b", "n-oak-old"], { maxSteps: 12 });
      const privateLeak = await stockPage.evaluate((ids) =>
        ids.some((id) => document.querySelector(`[data-m2-id="${id}"]`) !== null),
        STOCK_PRIVATE_IDS);
      const fullSummary = await boundedWait(async () => {
        const c = await summaryCount(stockPage);
        return c === STOCK_ROWS ? c : false;
      }, "stock #filter-summary reaches the full 7", { timeoutMs: 15000 });
      try {
        fs.writeFileSync(path.join(runDir, "m6real-stock-list.png"),
          await stockPage.screenshot({ fullPage: false }));
        stockShot = "saved";
      } catch { stockShot = "skipped(unwatchable)"; }
      stockUi = { reads, seenIds: [...seenIds], privateLeak, fullSummary };
    } finally {
      await stockCtx.close().catch(() => {}); // CLOSED before ingest
    }
    const stockLabelsOk = stockUi !== null
      && stockUi.reads["n-oak-a"]?.status === "Failed"
      && stockUi.reads["n-oak-b"]?.status === "Not reported"
      && stockUi.reads["n-oak-old"]?.status === "Finished"
      && stockUi.privateLeak === false
      && stockUi.fullSummary.ok === true;
    const stockOk = stockSqlOk && stockLabelsOk;
    const stockDetail = `stock isolate: conv '${TARGET}' owner='${baseline[0]}' rev=${baseline[1]}; audit rows before any mutation=${auditBefore.length}; ` +
      `UI labels a='${stockUi?.reads?.["n-oak-a"]?.status ?? "?"}' b='${stockUi?.reads?.["n-oak-b"]?.status ?? "?"}' old='${stockUi?.reads?.["n-oak-old"]?.status ?? "?"}'; ` +
      `privateLeak=${stockUi?.privateLeak ?? "n/a"}; summary7=${stockUi?.fullSummary?.ok ?? false}; shot=${stockShot}`;
    phase("m6real-stock-baseline", stockOk, stockDetail);
    recorder.record("m6real-stock-baseline", stockOk, stockDetail);

    // --- Phase 2: genuine authenticated producer ingest in BOUNDED batches.
    const batches = [];
    for (let i = 0; i < events.length; i += INGEST_BATCH_LIMIT) {
      batches.push(events.slice(i, i + INGEST_BATCH_LIMIT));
    }
    const statuses = [];
    for (const batch of batches) {
      statuses.push(await postIngest(server, producerToken, batch));
    }
    const batchesOk = statuses.length === batches.length
      && statuses.every((s) => s === 204)
      && batches.every((b) => b.length > 0 && b.length <= INGEST_BATCH_LIMIT);
    phase("m6real-ingest-bounded-batches", batchesOk,
      `events=${events.length} batches=${batches.length} (<=${INGEST_BATCH_LIMIT} each) statuses=${JSON.stringify(statuses)}`);
    recorder.record("m6real-ingest-bounded-batches", batchesOk,
      `events=${events.length} batches=${batches.length} (<=${INGEST_BATCH_LIMIT} each) statuses=${JSON.stringify(statuses)}`);

    // --- Phase 3: SQL parity of the PgStore rows/events (READ-ONLY, REAL-3).
    // pg.sqlRow RETURNS AN ARRAY (pg.mjs) — NEVER split again. The RAW
    // ingest_events log is asserted EXACTLY for every input id (no filtering
    // ever touches it); node_events seed rows MAY carry hidden/noise, so the
    // bridge assertion is the ACTIVE (ingest_event_id IS NOT NULL) presence for
    // the selected node — PgStore materialization bridges exactly one row per
    // inserted/enriched event of a projected node (bridgeHistoryRowPG).
    const uniqueEventIds = [...new Set(events.map((e) => e.id))];
    const evIdList = uniqueEventIds.map((id) => `'${id}'`).join(", ");
    const ingestEventCount = Number((await pg.sql(
      `SELECT count(*) FROM ingest_events WHERE forest_id = 'main' AND event_id IN (${evIdList})`)).trim());
    const bridgeCount = Number((await pg.sql(
      `SELECT count(*) FROM node_events WHERE node_id = '${fixture.selectedId}' AND ingest_event_id IS NOT NULL`)).trim());
    // REAL-4: the producer fixture materializes EXACTLY 63 node rows
    // (ingest_nodes — the producer's typed records; fresh isolate, nothing
    // else ever lands there). Known fact — exact, no fallback.
    const producerNodeRows = Number((await pg.sql(
      `SELECT count(*) FROM ingest_nodes WHERE forest_id = 'main'`)).trim());
    const producerRowsOk = producerNodeRows === 63 && nodeIds.length === 63;
    const selectedRow = await pg.sqlRow(
      `SELECT conversation_id, kind, birth, status FROM nodes WHERE node_id = '${fixture.selectedId}'`);
    const [selectedConv, selectedKind, selectedBirth, selectedStatus] = selectedRow ?? [null, null, null, null];
    const expectedBirthMs = Math.round(selectedExpect.born * 1000);
    const outcomeRow = await pg.sqlRow(
      `SELECT source_time FROM node_events WHERE node_id = '${fixture.selectedId}' AND ingest_event_id = '${selectedOutcome.id}'`);
    const outcomeSourceTime = outcomeRow ? Number(outcomeRow[0]) : null;
    const expectedOutcomeMs = Math.round(selectedOutcome.t * 1000);
    // REAL-4 EXACT facts: the typed record state AND the fixture expectation
    // are BOTH exactly 'finished'; the selected kind is EXACTLY 'Root'; the
    // SQL status mirror of 'finished' is EXACTLY 'Settled'
    // (IngestProjection.statusForState). The canonical conversation id on the
    // REAL ingest path (PgStore.ensureRoot: ConversationId(n.value) — NOT the
    // Creation path) is the full canvas:uuid id = selectedId.
    const recordText = await pg.sql(
      `SELECT record FROM ingest_nodes WHERE forest_id = 'main' AND node_id = '${fixture.selectedId}'`);
    let recordState = null;
    try {
      const rec = JSON.parse(recordText);
      const stateClock = rec?.fields?.state;
      recordState = stateClock?.value?.kind === "text" ? stateClock.value.value : null;
    } catch { recordState = null; }
    const parityOk = ingestEventCount === uniqueEventIds.length
      && bridgeCount >= 1
      && producerRowsOk
      && selectedConv === fixture.selectedId
      && selectedKind === "Root"
      && recordState === "finished"
      && selectedExpect.state === "finished"
      && selectedStatus === "Settled"
      && Number(selectedBirth) === expectedBirthMs
      && outcomeSourceTime === expectedOutcomeMs;
    const parityDetail = `ingest_events exact=${ingestEventCount}/${uniqueEventIds.length}; active bridge rows=${bridgeCount}; ` +
      `producer node rows=${producerNodeRows}/63 (nodeIds=${nodeIds.length}); ` +
      `selected conv='${selectedConv}' kind=${selectedKind}; recordState='${recordState}' expected.state='${selectedExpect.state}'; ` +
      `status='${selectedStatus}' (mirror of finished=Settled); birth=${selectedBirth} expected=${expectedBirthMs}; ` +
      `outcome source_time=${outcomeSourceTime} expected=${expectedOutcomeMs}`;
    phase("m6real-sql-store-parity", parityOk, parityDetail);
    recorder.record("m6real-sql-store-parity", parityOk, parityDetail);

    // --- Phase 4: ana+ben REAL sessions; claim the FIXTURE's selectedId
    // through the REAL accessible list (never the stock target).
    const anaCtx = await makeContext(browser, server, "ana");
    contexts.push(anaCtx);
    const benCtx = await makeContext(browser, server, "ben");
    contexts.push(benCtx);
    const anaPage = await openM2App(anaCtx, server);
    const benPage = await openM2App(benCtx, server);
    await ensureListViewOpen(anaPage, { rowSelector: "[data-m2-id]", timeoutMs: 15000 });
    await ensureListViewOpen(benPage, { rowSelector: "[data-m2-id]", timeoutMs: 15000 });

    const rowMounted = await boundedWait(async () =>
      (await domRowIds(anaPage)).includes(fixture.selectedId) ? true : false,
    `fixture row ${fixture.selectedId} mounts in the accessible list`, { timeoutMs: 15000 });
    // REAL row click (real accessible list), then REAL claim control.
    await anaPage.click(`[data-m2-id="${fixture.selectedId}"]`);
    await waitUntil(async () => await anaPage.getAttribute(
      `[data-m2-id="${fixture.selectedId}"]`, "data-selected") === "true",
      "fixture row selection resolves", { timeoutMs: 10000 });
    // REAL-4: EXACT row aria on the ACTUAL selected row (ForestApp: role
    // treeitem + aria-selected/aria-pressed + data-selected + aria-label).
    const rowAriaRead = (page) => page.evaluate((id) => {
      const row = document.querySelector(`[data-m2-id="${id}"]`);
      if (!row) return null;
      return {
        role: row.getAttribute("role"),
        selected: row.getAttribute("data-selected"),
        ariaSelected: row.getAttribute("aria-selected"),
        ariaPressed: row.getAttribute("aria-pressed"),
        ariaLabel: row.getAttribute("aria-label") ?? "",
      };
    }, fixture.selectedId);
    const rowAria = await boundedWait(async () => {
      const aria = await rowAriaRead(anaPage);
      return aria?.role === "treeitem" && aria?.selected === "true"
        && aria?.ariaSelected === "true" && aria?.ariaPressed === "true"
        && aria?.ariaLabel.includes(fixture.selectedId) ? aria : false;
    }, "selected row exact aria (treeitem + aria-selected/pressed + label)", { timeoutMs: 10000 });
    // REAL-3: the CANONICAL conversation id is selectedId ("canvas:"+uuid) for
    // EVERY conversation/audit/journal lookup — conversationId is only the raw
    // uuid suffix (validated above).
    // REAL-4: preClaim MUST be free at rev 0 (known fact — no fallback); the
    // post-claim revision is EXACTLY 1.
    const preClaim = await pg.conversationRow(fixture.selectedId);
    const preClaimFreeRev0 = preClaim[0] === "" && preClaim[1] === "0";
    const revAfter = Number(preClaim[1]) + 1;
    const revAfterExact = revAfter === 1;
    const claimBtn = anaPage.locator('[data-action="claim"]');
    await claimBtn.waitFor({ state: "visible", timeout: 10000 });
    await claimBtn.click();
    const badgeRead = (page) => page.evaluate((id) => {
      const row = document.querySelector(`[data-m2-id="${id}"]`);
      if (!row) return null;
      const owner = row.querySelector("[data-claim-owner]")?.getAttribute("data-claim-owner") ?? null;
      const rev = row.querySelector("[data-claim-rev]")?.getAttribute("data-claim-rev") ?? null;
      return { owner, rev };
    }, fixture.selectedId);
    // REAL-3: BOTH owner AND rev required on BOTH sessions.
    const badges = await boundedWait(async () => {
      const a = await badgeRead(anaPage);
      const b = await badgeRead(benPage);
      return a?.owner === "ana" && a?.rev === String(revAfter)
        && b?.owner === "ana" && b?.rev === String(revAfter)
        ? { a, b } : false;
    }, "owner ana + exact rev visible on BOTH sessions after the real claim", { timeoutMs: 15000 });
    const postClaim = await pg.conversationRow(fixture.selectedId);
    const audit = await pg.auditRows();
    const claimAudit = audit.filter((r) => r[1] === fixture.selectedId);
    const journal = await pg.journalRows();
    const claimJournal = journal.filter((r) => r[0] === fixture.selectedId && r[1] === "claim");
    const claimOk = rowMounted.ok === true && rowAria.ok === true
      && preClaimFreeRev0 && revAfterExact
      && postClaim[0] === "ana" && postClaim[1] === "1"
      && badges.ok === true && badges.value.a.rev === "1" && badges.value.b.rev === "1"
      && claimAudit.length === 1 && claimAudit[0][0] === "ana"
      && claimAudit[0][3] === "claimed" && claimAudit[0][4] === "0" && claimAudit[0][5] === "1"
      && claimJournal.length === 1 && claimJournal[0][2] === "0" && claimJournal[0][3] === "1";
    const claimDetail = `rowMounted=${rowMounted.ok}; aria=${JSON.stringify(rowAria.ok ? rowAria.value : rowAria.error)}; ` +
      `preClaim free/rev0=${preClaimFreeRev0} (owner='${preClaim[0]}' rev=${preClaim[1]}); revAfter exact 1=${revAfterExact}; ` +
      `SQL owner='${postClaim[0]}' rev=${postClaim[1]}; ` +
      `visible badges ana=${JSON.stringify(badges.ok ? badges.value.a : null)} ben=${JSON.stringify(badges.ok ? badges.value.b : null)}; ` +
      `audit=${JSON.stringify(claimAudit)} journal=${JSON.stringify(claimJournal)}`;
    phase("m6real-list-selected-claim", claimOk, claimDetail);
    recorder.record("m6real-list-selected-claim", claimOk, claimDetail);

    // --- Phase 4.5 (REAL-6): m6real-list-authority — BEFORE the real paired
    // driver. EXACT display authority on the REAL optimized UI: the selected
    // list row's .card-heading is EXACTLY the fixture's expected title; the
    // (B-added) .m6-list-status is visible with the exact human "Finished"
    // and an aria carrying canonical id + title + Finished; the inspector
    // chip is data-state "finished" + human "Finished"; the outcome history
    // row is EXACTLY "Run finished" with time evidence; the run-info State
    // row is "Finished"; the row aria is exact; the claim owner/rev are
    // PRESERVED. REAL-7: the sample list is a REQUIRED concrete array
    // (fixture.expected.listSamples does NOT exist — the old optional scan
    // was vacuous). All five ids exist in the fresh fixture's first subtree;
    // every mismatch is a DELIBERATE recorded false — never a skip, never a
    // boolean false green. REAL-7 (P contract): title is an OBJECT — use
    // .title.cardTitle EXACTLY.
    const selectedTitleObj = fixture.expected?.perNode?.[fixture.selectedId]?.title;
    if (typeof selectedTitleObj !== "object" || selectedTitleObj === null
        || typeof selectedTitleObj.cardTitle !== "string" || selectedTitleObj.cardTitle.length === 0) {
      throw m6Err("fixture.expected.perNode[selectedId].title.cardTitle missing (P contract)");
    }
    const expectedTitle = selectedTitleObj.cardTitle;
    const anaAuthority = await boundedWait(async () => {
      const a = await anaPage.evaluate((id) => {
        const row = document.querySelector(`[data-m2-id="${id}"]`);
        if (!row) return null;
        const heading = row.querySelector(".card-heading");
        const status = row.querySelector(".m6-list-status"); // SAME row ONLY (REAL-7: no global fallback)
        const chip = document.querySelector(".m6-status-line [data-state]");
        const finishedRow = [...document.querySelectorAll('[data-history-row="outcome"]')]
          .find((r) => r.querySelector(".history-row-title")?.textContent?.trim() === "Run finished");
        const timeEl = finishedRow?.querySelector(".history-row-time");
        const stateRow = [...document.querySelectorAll('[data-run-info="true"] .run-info-row')]
          .find((r) => r.querySelector(".run-info-label")?.textContent?.trim() === "State");
        const sr = status?.getBoundingClientRect();
        return {
          heading: heading?.textContent?.trim() ?? null,
          statusText: status?.textContent?.trim() ?? null,
          statusAria: status?.getAttribute("aria-label") ?? row.getAttribute("aria-label") ?? "",
          statusVisible: !!sr && sr.height > 0 && sr.width > 0,
          chipState: chip?.getAttribute("data-state") ?? null,
          chipText: chip?.textContent?.trim() ?? null,
          finishedHistory: !!finishedRow,
          historyTime: timeEl?.textContent?.trim() ?? "",
          runInfoState: stateRow?.querySelector(".run-info-value")?.textContent?.trim() ?? null,
        };
      }, fixture.selectedId);
      if (!a) return false;
      const ariaOk = a.statusAria.includes(fixture.selectedId)
        && a.statusAria.includes(expectedTitle) && a.statusAria.includes("Finished");
      return a.heading === expectedTitle && a.statusVisible && a.statusText === "Finished"
        && ariaOk && a.chipState === "finished" && a.chipText === "Finished"
        && a.finishedHistory && a.historyTime.length > 0 && a.runInfoState === "Finished"
        ? a : false;
    }, "list authority: exact heading/list-status/chip/history/run-info on ana", { timeoutMs: 15000 });
    const listAriaCheck = await boundedWait(async () => {
      const aria = await rowAriaRead(anaPage);
      return aria?.role === "treeitem" && aria?.selected === "true"
        && aria?.ariaSelected === "true" && aria?.ariaPressed === "true"
        && aria?.ariaLabel.includes(fixture.selectedId) ? true : false;
    }, "row aria exact on the ana selected row", { timeoutMs: 10000 });
    const preserved = await boundedWait(async () => {
      const a = await badgeRead(anaPage);
      const b = await badgeRead(benPage);
      return a?.owner === "ana" && a?.rev === "1" && b?.owner === "ana" && b?.rev === "1"
        ? { a, b } : false;
    }, "claim owner/rev preserved on both sessions", { timeoutMs: 10000 });
    // REAL-7: REQUIRED concrete sample ids — all five exist in the fresh
    // fixture's first subtree. Per id: expected title =
    // fixture.expected.perNode[id].title.cardTitle, expected status =
    // fixture.expected.perNode[id].legacyStatusText ('Finished' or
    // 'Waiting for approval'); the ACTUAL live mounted row's .card-heading
    // AND the SAME row's .m6-list-status must match EXACTLY. Contract fields
    // fail closed (throw); a missing row or a text mismatch is a DELIBERATE
    // recorded false. No `continue`, no global status fallback, no vacuous.
    const SAMPLE_IDS = Object.freeze([
      "agent:r1-a1", "agent:r1-a2", "session:r1-s3", "session:r1-s2", "agent:r1-s3-a1",
    ]);
    for (const sampleId of SAMPLE_IDS) {
      const per = fixture.expected?.perNode?.[sampleId];
      const cardTitle = per?.title?.cardTitle;
      const legacyStatusText = per?.legacyStatusText;
      if (typeof cardTitle !== "string" || cardTitle.length === 0
          || typeof legacyStatusText !== "string" || legacyStatusText.length === 0) {
        throw m6Err(`fixture.expected.perNode[${sampleId}].title.cardTitle/.legacyStatusText missing (P contract)`);
      }
    }
    // REAL-8: the list VIRTUALIZES (~5 rows mounted at 320px) — the two
    // previously-missing samples (agent:r1-a1, session:r1-s2) are measured
    // on BEN by REAL ArrowDown navigation (focus + keyboard, published DOM
    // each step, through the first 8 visible nodes) until all 5 are
    // measured; Home returns the list to the top. NO re-selection on ana.
    const { reads: sampleReads } = await traverseList(benPage, [...SAMPLE_IDS], { maxSteps: 8 });
    await benPage.keyboard.press("Home");
    const sampleResults = SAMPLE_IDS.map((sampleId) => {
      const per = fixture.expected.perNode[sampleId];
      const r = sampleReads[sampleId];
      if (r === undefined) return { id: sampleId, ok: false, problems: ["row-not-mounted"] };
      const problems = [];
      if (r.heading !== per.title.cardTitle) problems.push("heading");
      if (r.status !== per.legacyStatusText) problems.push("status");
      return { id: sampleId, ok: problems.length === 0, problems };
    });
    const samplesOk = sampleResults.length === SAMPLE_IDS.length
      && sampleResults.every((r) => r.ok === true);
    const listAuthorityOk = anaAuthority.ok === true && listAriaCheck.ok === true
      && preserved.ok === true && samplesOk;
    const listAuthorityDetail = `heading='${anaAuthority.ok ? anaAuthority.value.heading : anaAuthority.error}'; ` +
      `status='${anaAuthority.ok ? anaAuthority.value.statusText : ""}' ariaOk/vis=${anaAuthority.ok ? anaAuthority.value.statusAria.slice(0, 60) : ""}; ` +
      `chip='${anaAuthority.ok ? anaAuthority.value.chipState : ""}'/'${anaAuthority.ok ? anaAuthority.value.chipText : ""}'; ` +
      `history=${anaAuthority.ok ? anaAuthority.value.finishedHistory : ""} time='${anaAuthority.ok ? anaAuthority.value.historyTime : ""}'; ` +
      `runInfo='${anaAuthority.ok ? anaAuthority.value.runInfoState : ""}'; aria=${listAriaCheck.ok}; ` +
      `preserved=${preserved.ok ? JSON.stringify(preserved.value) : preserved.error}; samples=${JSON.stringify(sampleResults)}`;
    phase("m6real-list-authority", listAuthorityOk, listAuthorityDetail);
    recorder.record("m6real-list-authority", listAuthorityOk, listAuthorityDetail);

    // --- Phase 4.6 (REAL-6): m6real-filter-authority — ISOLATED ben page,
    // REAL interactive Filters ONLY (legacy.mjs:1250 pattern). Hiding
    // finished removes the known finished leaf agent:r1-a1 while the waiting
    // agent:r1-a2 stays; the checked filter restores both; the dialog is
    // CLOSED through the real Done control before leaving. Every failing
    // predicate is a DELIBERATE recorded false, never a skip.
    // REAL-8: the finished leaf is agent:r1-s3-a1 (CONFIRMED mounted at the
    // list top); agent:r1-a1 was NOT mounted under virtualization. The real
    // waiting sibling agent:r1-a2 is the stay row.
    const AGENT_FINISHED_LEAF = "agent:r1-s3-a1";
    const AGENT_WAITING = "agent:r1-a2";
    const filterBtn = benPage.locator('button[data-action="filters"]');
    await filterBtn.waitFor({ state: "visible", timeout: 10000 });
    if ((await filterBtn.getAttribute("aria-expanded")) === "false") await filterBtn.click();
    const bothMounted = await boundedWait(async () => {
      const ids = await domRowIds(benPage);
      return ids.includes(AGENT_FINISHED_LEAF) && ids.includes(AGENT_WAITING) ? true : false;
    }, "both filter probe rows mount in ben's live list (top)", { timeoutMs: 15000 });
    // REAL-8: pre/post #filter-summary arithmetic around the 70-row full
    // list (7 stock + 63 fixture).
    const summaryPre = await boundedWait(async () => {
      const c = await summaryCount(benPage);
      return c === FULL_LIST_ROWS ? c : false;
    }, `full #filter-summary reaches ${FULL_LIST_ROWS} (7 stock + 63 fixture)`, { timeoutMs: 15000 });
    // REAL-10: B's shared human filter labels — EXACT trimmed textContent
    // keyed by [data-filter][data-value] (all 7 closed outcome chips + the
    // tool activity chip). No alternatives, exact.
    const labelsWait = await boundedWait(async () => {
      const read = await benPage.evaluate(() => {
        const outcomes = {};
        for (const el of document.querySelectorAll('[data-filter="outcome-filter"]')) {
          outcomes[el.getAttribute("data-value")] = (el.textContent ?? "").trim();
        }
        const tool = document.querySelector('[data-filter="activity-filter"][data-value="tool"]');
        return { outcomes, tool: tool ? (tool.textContent ?? "").trim() : null };
      });
      const outcomesOk = Object.keys(OUTCOME_LABELS).every(
        (v) => read.outcomes[v] === OUTCOME_LABELS[v]);
      return outcomesOk && read.tool === "Using a tool" ? read : false;
    }, "exact human filter labels (7 outcome chips + tool activity chip)", { timeoutMs: 10000 });
    const labelsOk = labelsWait.ok === true;
    const outcomeChip = '[data-filter="outcome-filter"][data-value="finished"]';
    const chipChecked = () => benPage.evaluate((sel) =>
      document.querySelector(sel)?.getAttribute("aria-checked"), outcomeChip);
    const checkedBefore = await chipChecked(); // checked = shown (M4Controls)
    await benPage.click(outcomeChip); // exclude finished
    const hidden = await boundedWait(async () => {
      const ids = await domRowIds(benPage);
      const checked = await chipChecked();
      const c = await summaryCount(benPage);
      const text = await summaryText(benPage);
      return !ids.includes(AGENT_FINISHED_LEAF) && ids.includes(AGENT_WAITING) && checked === "false"
        && c === HIDDEN_LIST_ROWS && text.includes("Outcome: Finished hidden")
        ? { checked, count: c, text } : false;
    }, "hide-finished drops agent:r1-s3-a1 while agent:r1-a2 stays (#filter-summary exactly 32 + 'Outcome: Finished hidden')", { timeoutMs: 12000 });
    await benPage.click(outcomeChip); // restore via the checked filter
    const restored = await boundedWait(async () => {
      const ids = await domRowIds(benPage);
      const checked = await chipChecked();
      const c = await summaryCount(benPage);
      const text = await summaryText(benPage);
      return ids.includes(AGENT_FINISHED_LEAF) && ids.includes(AGENT_WAITING) && checked === "true"
        && c === FULL_LIST_ROWS && !text.includes("Outcome: Finished hidden")
        ? { checked, count: c } : false;
    }, "checked filter restores both rows, #filter-summary back to 70, 'Outcome: Finished hidden' gone", { timeoutMs: 12000 });
    // REAL Done control closes the dialog BEFORE leaving (legacy pattern);
    // inline chip mode has no dialog — then nothing may be left open.
    const doneBtn = benPage.locator(".m6-filter-done");
    if ((await doneBtn.count()) > 0 && (await doneBtn.isVisible())) await doneBtn.click();
    const dialogLeftOpen = (await doneBtn.count()) > 0 && (await doneBtn.isVisible());
    const filterOk = bothMounted.ok === true && checkedBefore === "true"
      && summaryPre.ok === true && labelsOk
      && hidden.ok === true && restored.ok === true && !dialogLeftOpen;
    const filterDetail = `bothMounted=${bothMounted.ok}; checkedBefore='${checkedBefore}'; ` +
      `summaryPre=${summaryPre.ok ? summaryPre.value : summaryPre.error}; ` +
      `labels=${labelsOk ? "exact-8" : labelsWait.error}; ` +
      `hidden=${hidden.ok ? JSON.stringify(hidden.value) : hidden.error}; ` +
      `restored=${restored.ok ? JSON.stringify(restored.value) : restored.error}; ` +
      `dialogLeftOpen=${dialogLeftOpen}`;
    phase("m6real-filter-authority", filterOk, filterDetail);
    recorder.record("m6real-filter-authority", filterOk, filterDetail);

    // --- Phase 5: A's paired driver AFTER the claim, BEFORE any mutation.
    // outDir: NEW mkdirSync(mode 0700) EMPTY subdir `${runDir}/real-pairs`
    // (never a separate direct root; never reused).
    const outDir = path.join(runDir, "real-pairs");
    if (fs.existsSync(outDir)) {
      throw m6Err(`outDir ${outDir} already exists — m6-real requires a NEW empty mode-0700 dir (never reused)`);
    }
    fs.mkdirSync(runDir, { recursive: true, mode: 0o700 });
    fs.mkdirSync(outDir, { mode: 0o700 });
    const driverPath = path.join(repoRoot, "e2e", "m6", "real-pairs.mjs");
    if (!fs.existsSync(driverPath)) {
      throw m6Err(`A's exported driver e2e/m6/real-pairs.mjs is ABSENT — HARD FAIL, no bypass`);
    }
    const driverMod = await import(pathToFileURL(driverPath).href);
    if (typeof driverMod.runRealPairs !== "function") {
      throw m6Err("e2e/m6/real-pairs.mjs must export runRealPairs({server,browser,actor,fixture,outDir})");
    }
    const result = await driverMod.runRealPairs({
      server, browser, actor: "ana", fixture, outDir,
    });
    const driverOk = result?.ok === true;
    const driverDetail = `runRealPairs ok=${result?.ok} cases=${result?.cases?.length ?? 0} wheel=${result?.wheel !== undefined} problems=${redact(JSON.stringify(result?.problems ?? []).slice(0, 300))}`;
    phase("m6real-driver-pairs", driverOk, driverDetail);
    recorder.record("m6real-driver-pairs", driverOk, driverDetail);

    // --- Phase 6: the 10 expected cases asserted NONVACUOUSLY (no
    // standalone proofs: K's proofs run IN-PROCESS inside A's driver).
    const cases = Array.isArray(result?.cases) ? result.cases : [];
    const byId = new Map(cases.map((c) => [c.id, c]));
    const missing = M6_REAL_EXPECTED_CASES.filter((id) => !byId.has(id));
    const notOk = M6_REAL_EXPECTED_CASES.filter((id) => byId.get(id)?.ok !== true);
    const vacuous = M6_REAL_EXPECTED_CASES.filter((id) => {
      const c = byId.get(id);
      return !Array.isArray(c?.assertions) || c.assertions.length === 0;
    });
    const wheelOk = result?.wheel?.ok === true;
    const casesOk = missing.length === 0 && notOk.length === 0 && vacuous.length === 0 && wheelOk;
    const casesDetail = `expected=${M6_REAL_EXPECTED_CASES.length} returned=${cases.length} missing=${JSON.stringify(missing)} notOk=${JSON.stringify(notOk)} vacuous=${JSON.stringify(vacuous)} wheel=${JSON.stringify(result?.wheel ?? null)?.slice(0, 120)}`;
    phase("m6real-driver-cases-expected", casesOk, casesDetail);
    recorder.record("m6real-driver-cases-expected", casesOk, casesDetail);

    // --- Phase 7: REAL POST patch batch (REAL-3). The assignment patch rides
    // a REAL `link` event — NOT metadata (the closed MetadataField vocabulary
    // has NO assignment field; `link` carries FieldsData.assignment, RunIngest
    // applies it to the record's Assignment clock, and WindowTitle rule 3
    // resolves a canvas node's OWN assignment as its title). The SAME batch
    // patches the run state from finished to paused — "paused" is a valid
    // RunState wire (Model.scala); statusForState(paused) -> Growing. The live
    // update must reach the SAME selected node over the REAL WS connection
    // (no reload, NO assumed generation change, no nonblank fallback).
    const titleMarker = `M6-REAL-TITLE-${seed}`;
    const patchT = fixture.frozenNowSeconds + 1; // latest clock wins the overlay
    const patchStatus = await postIngest(server, producerToken, [
      ev("m6real-patch-assignment", fixture.selectedId, patchT, "link",
        { assignment: titleMarker }),
      ev("m6real-patch-state-paused", fixture.selectedId, patchT, "outcome",
        { state: "paused" }),
    ]);
    const patchLive = await boundedWait(async () => {
      // REAL-4: EXACT reads — the .m6-run-heading text IS the assignment
      // (M6Inspector.headingText: single selection -> row.assignment when
      // non-empty, else the UUID fallback — so exact equality proves the
      // patched title landed), and the .m6-status-line [data-state] chip
      // carries the raw state wire ('paused') exactly.
      const read = await anaPage.evaluate(() => {
        const heading = document.querySelector(".m6-run-heading");
        const stateChip = document.querySelector(".m6-status-line [data-state]");
        return {
          heading: (heading?.textContent ?? "").trim(),
          state: stateChip?.getAttribute("data-state") ?? null,
        };
      });
      return read.heading === titleMarker && read.state === "paused" ? read : false;
    }, "exact .m6-run-heading title + .m6-status-line [data-state]=paused live", { timeoutMs: 15000 });
    // REAL-6 r2 + REAL-7: IMMEDIATE updated aria/list-status/heading on ANA
    // after the patch (before any reconnect): the row aria carries the EXACT
    // updated title + Paused + canonical id, .m6-list-status is exactly
    // "Paused", the chip is data-state paused + human Paused (the heading
    // title equality is patchLive above).
    const patchAria = await boundedWait(async () => {
      const r = await anaPage.evaluate((id) => {
        const row = document.querySelector(`[data-m2-id="${id}"]`);
        if (!row) return null;
        const status = row.querySelector(".m6-list-status");
        const chip = document.querySelector(".m6-status-line [data-state]");
        return {
          ariaLabel: row.getAttribute("aria-label") ?? "",
          statusText: status?.textContent?.trim() ?? null,
          chipState: chip?.getAttribute("data-state") ?? null,
          chipText: chip?.textContent?.trim() ?? null,
        };
      }, fixture.selectedId);
      return r && r.ariaLabel.includes("Paused") && r.ariaLabel.includes(fixture.selectedId)
        && r.ariaLabel.includes(titleMarker)
        && r.statusText === "Paused" && r.chipState === "paused" && r.chipText === "Paused"
        ? r : false;
    }, "immediate post-patch aria(title+Paused+id)/list-status/chip on ana", { timeoutMs: 15000 });
    const patchOk = patchStatus === 204 && patchLive.ok === true && patchAria.ok === true;
    const patchDetail = `patch HTTP=${patchStatus} (link assignment + outcome paused, one batch); ` +
      `marker='${titleMarker}' live=${patchLive.ok} read=${JSON.stringify(patchLive.ok ? patchLive.value : patchLive.error ?? null)}; ` +
      `aria=${patchAria.ok ? JSON.stringify(patchAria.value) : patchAria.error}`;
    phase("m6real-patch-live-title", patchOk, patchDetail);
    recorder.record("m6real-patch-live-title", patchOk, patchDetail);

    // --- Phase 8: REAL run-owned WS loss (REAL-3): server.crash() SIGKILLs
    // the run-owned child (abrupt — no graceful shutdown, WS sockets die hard)
    // and server.restart() re-spawns the SAME classes on the SAME bound port
    // with the BASE overlay preserved (DF_M4_NOW_SECONDS included; #kill()
    // no-ops after crash() — server.mjs). The browser TEST SESSIONS SURVIVE
    // (same documents; sockets reconnect to the same origin). Observe live ->
    // disconnect -> reconnected with a PASSIVE in-page observer (no state
    // writes), then the ACTUAL post-reconnect selected detailed
    // state/title/claims from the DOM.
    const connBefore = await connectionState(anaPage);
    await anaPage.evaluate(() => {
      window.__dfConnLog = window.__dfConnLog ?? [];
      const el = document.querySelector("[data-connection]");
      if (el && !el.__dfObserved) {
        el.__dfObserved = true;
        const obs = new MutationObserver(() => {
          window.__dfConnLog.push(el.getAttribute("data-connection"));
        });
        obs.observe(el, { attributes: true, attributeFilter: ["data-connection"] });
      }
    });
    await server.crash();
    await server.restart();
    const connSeq = await boundedWait(async () => {
      const log = await anaPage.evaluate(() => window.__dfConnLog ?? []);
      const sawDrop = log.some((v) => v !== "connected");
      const last = log[log.length - 1];
      return sawDrop && last === "connected" ? log : false;
    }, "live -> disconnect -> reconnected transition sequence", { timeoutMs: 30000 });
    // REAL-4: the selection must ACTUALLY be restored after the loss —
    // observation ONLY. A fallback re-click is NEVER a pass (removed): if the
    // app does not restore the exact selection + row aria, the phase fails.
    const selRestored = await boundedWait(async () => {
      const aria = await rowAriaRead(anaPage);
      return aria?.selected === "true" && aria?.ariaSelected === "true"
        && aria?.ariaPressed === "true" ? true : false;
    }, "actual selection restored after reconnect (exact row aria)", { timeoutMs: 10000 });
    const postDetails = await boundedWait(async () => {
      // REAL-4: EXACT heading + state chip + owner/rev claims after reconnect.
      const read = await anaPage.evaluate(() => {
        const heading = document.querySelector(".m6-run-heading");
        const stateChip = document.querySelector(".m6-status-line [data-state]");
        return {
          heading: (heading?.textContent ?? "").trim(),
          state: stateChip?.getAttribute("data-state") ?? null,
        };
      });
      const badge = await badgeRead(anaPage);
      return badge?.owner === "ana" && badge?.rev === "1"
        && read.heading === titleMarker && read.state === "paused"
        ? { heading: read.heading, state: read.state, badge } : false;
    }, "post-reconnect exact heading + paused chip + owner/rev claims", { timeoutMs: 15000 });
    // REAL-6 r2: after the real reconnect — the same immediate set on ANA
    // plus the REAL history "Run paused" row. The history contract is
    // verified FRESH: NO assumption that a live history subscription pushes
    // updates — a snapshot-only contract must still show the row on the
    // fresh read; if it does not, this is a DELIBERATE FAILURE, never a skip.
    const reconnectFacts = await boundedWait(async () => {
      const r = await anaPage.evaluate((id) => {
        const row = document.querySelector(`[data-m2-id="${id}"]`);
        if (!row) return null;
        const heading = row.querySelector(".card-heading");
        const status = row.querySelector(".m6-list-status");
        const chip = document.querySelector(".m6-status-line [data-state]");
        const pausedHistory = [...document.querySelectorAll('[data-history-row="outcome"]')]
          .some((h) => h.querySelector(".history-row-title")?.textContent?.trim() === "Run paused");
        return {
          heading: heading?.textContent?.trim() ?? null,
          statusText: status?.textContent?.trim() ?? null,
          chipState: chip?.getAttribute("data-state") ?? null,
          chipText: chip?.textContent?.trim() ?? null,
          ariaLabel: row.getAttribute("aria-label") ?? "",
          pausedHistory,
        };
      }, fixture.selectedId);
      return r && r.heading === titleMarker && r.statusText === "Paused"
        && r.chipState === "paused" && r.chipText === "Paused"
        && r.ariaLabel.includes("Paused") && r.pausedHistory
        ? r : false;
    }, "post-reconnect heading/list-status/chip/aria + real Run paused history on ana", { timeoutMs: 20000 });
    const reconnectOk = connBefore === "connected" && connSeq.ok === true
      && selRestored.ok === true && postDetails.ok === true && reconnectFacts.ok === true;
    const reconnectDetail = `connBefore=${connBefore}; seq=${JSON.stringify(connSeq.ok ? connSeq.value : connSeq.error)}; ` +
      `selected='${fixture.selectedId}' restored=${selRestored.ok} (${selRestored.ok ? "exact aria" : selRestored.error}); ` +
      `post=${JSON.stringify(postDetails.ok ? postDetails.value : postDetails.error)}; ` +
      `facts=${JSON.stringify(reconnectFacts.ok ? reconnectFacts.value : reconnectFacts.error)}`;
    phase("m6real-reconnect-persists-selected", reconnectOk, reconnectDetail);
    recorder.record("m6real-reconnect-persists-selected", reconnectOk, reconnectDetail);

    // REAL-4: success markers are written ONLY when NO observation recorded
    // false — any false verdict writes failure.json instead (never markers).
    const observations = recorder.observations ?? {};
    const anyFalse = Object.values(observations).some((o) => o?.status !== "pass");
    if (anyFalse) {
      writeTroubleshooting({ message: "an observation recorded false — success markers withheld" });
    } else {
      writeTroubleshooting(null);
    }
  } catch (err) {
    writeTroubleshooting(err);
    throw err;
  }
}