// DarkForest M7 first wave — REAL selection-claims e2e case
// (`e2e/m7/selection-claims.mjs`). Owner: THIS FILE ONLY (coordinator M7
// assignment; the sibling executor owns runner registration in
// e2e/harness/main.mjs / CASES_ALL / coverage ids — NOT here).
//
// CASE: `m7-impeccable`, same run-owned configuration as `m6-real` PLUS
// DF_M4_MANAGE=synthetic (registration executor sets the in-memory env
// overlay; this module NEVER touches env, argv or services). Runs FIRST on a
// FRESH CLEAN STOCK isolate — BEFORE any sibling M6 producer ingest:
//   REAL Scala server (ServerProcess) + REAL isolated PgStore + REAL
//   WebSocket + REAL optimized bundle; the run-owned fake external Canvas
//   stub only (`stub`); NO real Canvas actions, NO manage actions, NO
//   ingest. `producerToken`/`seed`/`repoRoot`/`assetRoot` are accepted for
//   signature parity and unused on the stock-only path (no HTTP body built).
//
// STOCK FACTS (statically verified — no fixture):
//   core/SyntheticSeed.scala, SyntheticForest.scala, e2e/harness/{m2,pg,
//   browser}.mjs, browser/M6Inspector.scala, ForestApp.scala, M4Controls:
//   * actors: ana (worker), ben (worker), rae (READER: readerGrants =
//     Set(StoreGrant.Read)); maple outside every seeded grant.
//   * 7 visible stock rows, DFS order (SEED_DFS_ORDER): n-oak-b, n-oak-b-1,
//     n-oak-a, n-oak-a-2, n-oak-a-1, n-oak-a-1-1, n-oak-old; n-oak-secret /
//     n-maple-1 must NEVER appear.
//   * n-oak-a  <-> conv-oak-target: Failed, FREE at claimRev 7.
//   * n-oak-old <-> conv-oak-old: Settled (Finished), ARCHIVED, rev 0.
//   * conv-oak-target seeded history: 3 authorized observer rows.
//   * REAL selectors: rows [data-m2-id="<id>"] (data-selected="true");
//     badge [data-claim-rev]/[data-claim-owner]; History jump button
//     button[data-action="history-jump"] (label "History", aria-label "Go to
//     event history"); history pane [data-m6-history="true"] with heading
//     .m6-history-heading (jumpToHistory scrolls + focuses it); toolbar
//     Failed-runs toggle button[data-action="failed-only"] (aria-pressed);
//     list toggle button[data-action="list-view"] (aria-pressed); actions
//     [data-action="claim"|"release"|"refresh-selection"]; notice
//     .notice:not(.m2-notice).
//   * pg.mjs: conversationRow -> [owner_id("" for NULL), claim_rev];
//     auditRows -> [actor_id, conversation_id, command_id, outcome_kind,
//     rev_before, rev_after]; journalRows -> [conversation_id, op, rev_before,
//     rev_after, owner_after]; receiptRows(actor) -> [command_id,
//     outcome_kind, observed_owner, observed_rev].
//   * Keyboard (ForestApp.onGlobalKeydown): "/" focuses the log search — the
//     ONE global shortcut. Escape may explicitly clear state (NOT asserted).
//     Row Enter/Space selection lives on the band list only.
//
// r7 RED BASELINE (honest): [data-testid="hidden-selection"] does not exist
// in browser/src today — F3 ids are expected RED on current sources. No
// early abort on a missing warning or invalid UI: every probe is measured,
// screenshots saved, and every id still records a fail-closed verdict. F4
// ids exercise the canonical Decision path and are expected to pass.
//
// RECORDER: exactly 8 literal recorder.record("m7-...", ...) calls in
// finalize() (e2e/run attests the literal calls). The accumulator keeps many
// strong observations per id; each id records ONCE (first verdict wins).
//
// SANDBOX: no secrets/cookies recorded; bounded waits; screenshots under
// runDir. NOT executed in the authoring slot — first live run belongs to the
// coordinator's M7-Impeccable slot.

import fs from "node:fs";
import path from "node:path";
import { makeContext, waitUntil, connectionState } from "../harness/browser.mjs";
import { openM2App, connectRawM2 } from "../harness/m2.mjs";
import { frameCommand, frameClaim } from "../harness/wsclient.mjs";

// Frozen contract: EXACTLY these 8 evidence ids (no others, no skips).
export const M7_SELECTION_CLAIMS_EVIDENCE_IDS = Object.freeze([
  "m7-hidden-history",
  "m7-hidden-guard",
  "m7-reveal-clear",
  "m7-free-claim",
  "m7-owner-release",
  "m7-teammate",
  "m7-reader",
  "m7-refresh-revision",
]);

const TARGET_NODE = "n-oak-a";
const TARGET_CONV = "conv-oak-target";
const OLD_NODE = "n-oak-old";
const OLD_CONV = "conv-oak-old";
const SECRET_IDS = Object.freeze(["n-oak-secret", "conv-oak-secret", "n-maple-1", "conv-maple-1"]);
const EXPECTED_DFS = Object.freeze([
  "n-oak-b", "n-oak-b-1", "n-oak-a", "n-oak-a-2", "n-oak-a-1", "n-oak-a-1-1",
  "n-oak-old",
]);
const SEED_TARGET_HISTORY_ROWS = 3;
const WARN_SELECTOR = '[data-testid="hidden-selection"]';
const FAILED_TOGGLE = 'button[data-action="failed-only"]';
const HISTORY_JUMP = 'button[data-action="history-jump"]';
const HISTORY_PANE = '[data-m6-history="true"]';

const m7Err = (msg) => new Error(`selection-claims: ${msg}`);
const clip = (s, n = 200) => String(s ?? "").slice(0, n);

// Restricted id charset before ANY SQL interpolation (harness convention).
function safeId(value) {
  const s = String(value ?? "");
  if (!/^[A-Za-z0-9:_-]{1,128}$/.test(s)) throw m7Err(`unsafe id rejected: ${clip(s, 40)}`);
  return s;
}

async function boundedWait(fn, description, { timeoutMs = 8000, pollMs = 150 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (err) {
    return { ok: false, error: clip(err?.message ?? err) };
  }
}

// ---------------------------------------------------------------------------
// Observation accumulator: many strong observations per id; finalize() makes
// the 8 EXACT literal recorder.record calls (first verdict wins downstream).
// ---------------------------------------------------------------------------
function makeLedger() {
  const ledger = new Map();
  const ensure = (id) => {
    if (!ledger.has(id)) ledger.set(id, { ok: true, details: [] });
    return ledger.get(id);
  };
  const entryFor = (id) => ledger.get(id) ?? {
    ok: false, details: ["phase did not run (prerequisite failure or early fault)"],
  };
  return {
    note(id, ok, detail) {
      const entry = ensure(id);
      entry.ok = entry.ok && !!ok;
      entry.details.push(`${ok ? "OK" : "FAIL"} ${detail}`);
    },
    detailFor(id) {
      return entryFor(id).details.join(" | ").slice(0, 1600);
    },
    finalize(recorder, runDir) {
      // EXACT LITERAL recorder.record calls for all eight ids (e2e/run
      // attests the literal call sites — no variable-id loop here).
      recorder.record("m7-hidden-history", entryFor("m7-hidden-history").ok,
        this.detailFor("m7-hidden-history"));
      recorder.record("m7-hidden-guard", entryFor("m7-hidden-guard").ok,
        this.detailFor("m7-hidden-guard"));
      recorder.record("m7-reveal-clear", entryFor("m7-reveal-clear").ok,
        this.detailFor("m7-reveal-clear"));
      recorder.record("m7-free-claim", entryFor("m7-free-claim").ok,
        this.detailFor("m7-free-claim"));
      recorder.record("m7-owner-release", entryFor("m7-owner-release").ok,
        this.detailFor("m7-owner-release"));
      recorder.record("m7-teammate", entryFor("m7-teammate").ok,
        this.detailFor("m7-teammate"));
      recorder.record("m7-reader", entryFor("m7-reader").ok,
        this.detailFor("m7-reader"));
      recorder.record("m7-refresh-revision", entryFor("m7-refresh-revision").ok,
        this.detailFor("m7-refresh-revision"));
      const summary = {
        case: "m7-impeccable",
        ids: Object.fromEntries(M7_SELECTION_CLAIMS_EVIDENCE_IDS.map((id) => {
          const e = entryFor(id);
          return [id, { ok: e.ok, details: e.details }];
        })),
      };
      const summaryPath = path.join(runDir, "selection-claims-summary.json");
      fs.writeFileSync(summaryPath, JSON.stringify(summary, null, 2));
      summary.summaryPath = summaryPath;
      return summary;
    },
  };
}

// ---------------------------------------------------------------------------
// DOM probes (read-only; no script state writes, no forced state).
// ---------------------------------------------------------------------------
async function controlProbe(page, selector) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return { present: false };
    const r = el.getBoundingClientRect();
    const style = getComputedStyle(el);
    const visible = r.width > 0 && r.height > 0
      && !el.hasAttribute("hidden")
      && style.display !== "none" && style.visibility !== "hidden";
    return {
      present: true, visible,
      enabled: !el.disabled,
      rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) },
      ariaPressed: el.getAttribute("aria-pressed"),
      text: (el.textContent ?? "").trim().slice(0, 120),
    };
  }, selector);
}

// The F3 warning contract (guarded-run corrected): visible
// [data-testid="hidden-selection"] with role status|alert, a REAL accessible
// name that NAMES THE TARGET (n-oak-old), a finite in-viewport rect, and the
// two REAL buttons: visible text "Reveal"/"Clear" with the truthful
// accessible names "Reveal the hidden selection" / "Clear the hidden
// selection". The warning is PERSISTENTLY MOUNTED and dismissed via the
// `hidden` attribute — hidden/absent both count as dismissed; only a visible
// rect counts as up. Buttons are captured as {accName, text} (accessible name
// = aria-label > aria-labelledby text > visible text).
async function warningProbe(page) {
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return { present: false };
    const r = el.getBoundingClientRect();
    const style = getComputedStyle(el);
    const visible = r.width > 0 && r.height > 0
      && !el.hasAttribute("hidden")
      && style.display !== "none" && style.visibility !== "hidden";
    const labelledBy = el.getAttribute("aria-labelledby");
    const labelledByText = labelledBy
      ? labelledBy.split(/\s+/).map((id) => document.getElementById(id)?.textContent ?? "").join(" ").trim()
      : "";
    const buttons = [];
    for (const b of el.querySelectorAll("button")) {
      const lb = b.getAttribute("aria-labelledby");
      const lbText = lb
        ? lb.split(/\s+/).map((i) => document.getElementById(i)?.textContent ?? "").join(" ").trim()
        : "";
      const text = (b.textContent ?? "").trim();
      buttons.push({
        accName: (b.getAttribute("aria-label") ?? "").trim() || lbText || text,
        text,
      });
    }
    return {
      present: true, visible,
      role: el.getAttribute("role"),
      ariaLabel: (el.getAttribute("aria-label") ?? "").trim(),
      labelledByText,
      text: (el.textContent ?? "").trim(),
      rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) },
      viewport: { w: window.innerWidth, h: window.innerHeight },
      buttons,
    };
  }, WARN_SELECTOR);
}

function warningOk(w) {
  // Fail-closed on absence/malformed shape BEFORE any field access.
  if (!w?.present || !Array.isArray(w.buttons)) return false;
  const named = (w.ariaLabel || "").length > 0 || (w.labelledByText || "").length > 0;
  // The alert NAMES the hidden target conversation row.
  const namesTarget = `${w.ariaLabel ?? ""} ${w.labelledByText ?? ""} ${w.text ?? ""}`
    .includes(OLD_NODE);
  // Each button must carry BOTH the truthful accessible name AND the exact
  // visible label (AND, never OR — a nameless "Reveal" or an unlabeled
  // "Reveal the hidden selection" does not satisfy the contract).
  const revealOk = w.buttons.some((b) =>
    /^reveal the hidden selection$/i.test(b.accName ?? "") && /^Reveal$/.test(b.text ?? ""));
  const clearOk = w.buttons.some((b) =>
    /^clear the hidden selection$/i.test(b.accName ?? "") && /^Clear$/.test(b.text ?? ""));
  const rect = w.rect ?? {};
  const vp = w.viewport ?? {};
  const inViewport = Number.isFinite(rect.x) && Number.isFinite(rect.y)
    && Number.isFinite(rect.w) && Number.isFinite(rect.h)
    && rect.w > 0 && rect.h > 0
    && rect.x >= 0 && rect.y >= 0
    && rect.x + rect.w <= (vp.w ?? 0) && rect.y + rect.h <= (vp.h ?? 0);
  return !!w.present && w.visible === true
    && (w.role === "status" || w.role === "alert")
    && named && namesTarget && inViewport && revealOk && clearOk;
}

// Failed-only APPLIED barrier (live DOM + generation), exact per review:
//   * #filter-summary text is TRIMMED then matched /^\d+\s+runs?/ — the real
//     format is "$shown runs · Outcome: Failed · …" (ForestApp
//     filterSummaryNow: first part is always "N runs"), count must be 1;
//   * the mounted ids must be EXACTLY [TARGET_NODE] (one, the actual failed
//     id n-oak-a — not merely nonempty, OLD absent by construction);
//   * [data-region="progressive"] data-phase must be "live" (Phase.Live ->
//     lowercase wire) and data-generation a NON-EMPTY string;
//   * after a 250ms bounded settle the SAME live phase, SAME generation,
//     SAME count and SAME ids must hold (no pending projection, no
//     transitional mount). Never trusts the transitional state (stock rows
//     may STILL be mounted immediately after the toggle — captured separately
//     as the pre-ack negative).
async function waitForFailedOnlyApplied(page, { timeoutMs = 10000 } = {}) {
  const read = () => page.evaluate(() => {
    const summaryEl = document.querySelector("#filter-summary");
    const m = /^(\d+)\s+runs?/.exec((summaryEl?.textContent ?? "").trim());
    const ids = [...document.querySelectorAll("[data-m2-id]")]
      .map((el) => el.getAttribute("data-m2-id"));
    const region = document.querySelector('[data-region="progressive"]');
    return {
      count: m ? Number(m[1]) : null,
      ids,
      phase: region?.getAttribute("data-phase") ?? null,
      gen: region?.getAttribute("data-generation") ?? null,
    };
  });
  return boundedWait(async () => {
    const st = await read();
    if (!(st.count === 1
          && st.ids.length === 1 && st.ids[0] === TARGET_NODE
          && st.phase === "live"
          && typeof st.gen === "string" && st.gen.length > 0)) return false;
    // Live barrier after the bounded settle: same live phase, same NON-EMPTY
    // generation (st.gen), same count and same ids.
    await page.waitForTimeout(250);
    const st2 = await read();
    return st2.phase === "live" && st2.gen === st.gen && st2.count === st.count
      && JSON.stringify(st2.ids) === JSON.stringify(st.ids) ? st : false;
  }, "failed-only filter APPLIED (summary 1 runs, exactly n-oak-a, phase live, stable non-empty generation)",
  { timeoutMs });
}

async function mountedSelectedIds(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")]
      .filter((el) => el.getAttribute("data-selected") === "true")
      .map((el) => el.getAttribute("data-m2-id")));
}

// COMBINED-r2 fix (narrow): the PRIMARY pin is read ONLY from an actual M2
// row — `[data-m2-id][data-selected='true']`. A bare [data-selected='true']
// also matches the hidden Plant workspace/profile option buttons
// (ForestApp plantWorkspaceOptions/plantProfileOptions: data-selected WITHOUT
// data-m2-id) and the M1 cardRow (data-selected WITHOUT data-m2-id), which
// shadowed the real row and yielded a false null.
async function selectedIdOf(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-m2-id][data-selected='true']");
    return el ? el.getAttribute("data-m2-id") : null;
  });
}

// M7-REBUILD-22 (PREVIEW): ATOMIC sanitized row-selection snapshot — ONE
// evaluate so every field describes the SAME frame: mounted row ids/count,
// narrowed selected ids, the OLD row's aria-selected, progressive
// data-phase + data-generation, #filter-summary count, and the shadowing
// diagnostic (does the FIRST document-wide [data-selected='true'] lack
// data-m2-id — Plant option / M1 cardRow shadow). No tokens, no hooks.
async function rowSelectionSnapshot(page, oldNodeId) {
  return page.evaluate((nid) => {
    const rows = [...document.querySelectorAll("[data-m2-id]")];
    const selected = rows.filter((el) => el.getAttribute("data-selected") === "true")
      .map((el) => el.getAttribute("data-m2-id"));
    const oldRow = document.querySelector(`[data-m2-id="${nid}"]`);
    const firstSel = document.querySelector("[data-selected='true']");
    const m = /^(\d+)\s+runs?/.exec(
      (document.querySelector("#filter-summary")?.textContent ?? "").trim());
    const region = document.querySelector('[data-region="progressive"]');
    return {
      mountedCount: rows.length,
      mountedIds: rows.map((el) => el.getAttribute("data-m2-id")),
      selectedIds: selected,
      oldAriaSelected: oldRow ? oldRow.getAttribute("aria-selected") : null,
      phase: region?.getAttribute("data-phase") ?? null,
      generation: region?.getAttribute("data-generation") ?? null,
      filterCount: m ? Number(m[1]) : null,
      firstSelectedLacksM2Id: !!firstSel && !firstSel.hasAttribute("data-m2-id"),
    };
  }, oldNodeId);
}

async function badgeRead(page, id) {
  return page.evaluate((nid) => {
    const row = document.querySelector(`[data-m2-id="${nid}"]`);
    if (!row) return null;
    return {
      owner: row.querySelector("[data-claim-owner]")?.getAttribute("data-claim-owner") ?? null,
      rev: row.querySelector("[data-claim-rev]")?.getAttribute("data-claim-rev") ?? null,
    };
  }, id);
}

async function selectRow(page, id) {
  await page.click(`[data-m2-id="${id}"]`);
  await page.waitForFunction(
    (nid) => document.querySelector(`[data-m2-id="${nid}"]`)?.getAttribute("data-selected") === "true",
    id, { timeout: 10000 });
}

// Mirror of m6real.mjs traverseList (~line 284): the VIRTUALIZED list mounts
// only ~5 rows at 320px — n-oak-old (DFS-last) is NOT mounted initially. REAL
// focus on the first row + REAL ArrowDown presses (BOUNDED 12 steps), reading
// the published DOM after every step; the union keeps FIRST-MOUNT order (DFS).
// Focus moves never change selection (roving focus; selection is click/Enter
// only). `until` stops early once the target mounts; 2 stable steps mean the
// list bottom was reached. Nothing forced, no unbounded loops.
async function traverseList(page, { maxSteps = 12, until = null, timeoutMs = 15000 } = {}) {
  const first = page.locator("[data-m2-id]").first();
  await first.waitFor({ state: "attached", timeout: timeoutMs });
  await first.focus();
  const seen = new Set();
  const union = [];
  const readStep = async () => {
    const ids = await page.evaluate(() =>
      [...document.querySelectorAll("[data-m2-id]")].map((el) => el.getAttribute("data-m2-id")));
    for (const id of ids) {
      if (!seen.has(id)) { seen.add(id); union.push(id); }
    }
  };
  await readStep();
  let stable = 0;
  for (let step = 0; step < maxSteps; step += 1) {
    if (until && seen.has(until)) break;
    if (stable >= 2) break; // list bottom reached: no new ids for 2 steps
    const before = union.length;
    await page.keyboard.press("ArrowDown");
    await readStep();
    stable = union.length === before ? stable + 1 : 0;
  }
  return { union, seen, reached: until ? seen.has(until) : true };
}

// Bounded traversal to MOUNT a row, then a real click selection. Never waits
// for the whole list to mount at once; never silently reselects elsewhere.
async function selectRowMounted(page, id) {
  const reach = await traverseList(page, { until: id });
  if (!reach.reached) {
    throw m7Err(`${id} not mounted after bounded traversal (union=${JSON.stringify(reach.union)})`);
  }
  await selectRow(page, id);
}

async function clickActionControl(page, action, { timeoutMs = 12000 } = {}) {
  // Probe-based bounded wait (m7-drafts/claims-test-fix.md §7): poll the REAL
  // control state — never block on a control that is legitimately ABSENT on a
  // future hidden-actions surface. Click ONLY when present+visible+enabled;
  // on timeout the error carries the measured probe state (fail-closed).
  const deadline = Date.now() + timeoutMs;
  let last = { present: false };
  for (;;) {
    last = await controlProbe(page, `[data-action="${action}"]`);
    if (last.present && last.visible && last.enabled) break;
    if (Date.now() > deadline) {
      throw m7Err(`[data-action="${action}"] never actionable: ${JSON.stringify(last)}`);
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  await page.locator(`[data-action="${action}"]`).click();
}

async function sqlClaim(pg, convId) {
  const row = await pg.conversationRow(safeId(convId)); // [owner("" for NULL), rev]
  return row ?? null;
}

async function noticeOf(page) {
  return (await page.locator(".notice:not(.m2-notice)").textContent().catch(() => "")) ?? "";
}

// The named owner readout `.m7-claim-owner` (M7 contract): attribute or text.
// Absent in current browser sources — measured honestly (RED baseline).
async function claimOwnerProbe(page) {
  return page.evaluate(() => {
    const el = document.querySelector(".m7-claim-owner");
    if (!el) return { present: false };
    const r = el.getBoundingClientRect();
    return {
      present: true,
      visible: r.width > 0 && r.height > 0,
      text: (el.getAttribute("data-claim-owner") ?? el.textContent ?? "").trim(),
    };
  });
}

// ---------------------------------------------------------------------------
// Screenshots (bounded safe names, runDir only).
// ---------------------------------------------------------------------------
function makeShots(runDir) {
  const dir = path.join(runDir, "screenshots");
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  let n = 0;
  return async function shot(page, label) {
    n += 1;
    const name = `m7-${String(n).padStart(2, "0")}-${safeId(label)}.png`;
    try {
      const buf = await page.screenshot({ fullPage: false });
      fs.writeFileSync(path.join(dir, name), buf);
      return name;
    } catch (err) {
      return `screenshot ${name} unavailable: ${clip(err?.message ?? err, 80)}`;
    }
  };
}

// ---------------------------------------------------------------------------
// Main entry — frozen registration contract:
//   runSelectionClaims({server, pg, browser, contexts, recorder, runDir,
//                       stub, producerToken, seed, repoRoot, assetRoot})
// -> { ok, ids, summaryPath }; ALWAYS writes selection-claims-summary.json.
// Phase faults never early-abort (fail-closed verdicts); infrastructure
// faults record verdicts, write the summary, then rethrow.
// ---------------------------------------------------------------------------
export async function runSelectionClaims({
  server, pg, browser, contexts, recorder, runDir,
  stub, producerToken, seed, repoRoot, assetRoot,
} = {}) {
  for (const [name, value] of Object.entries({ server, pg, browser, contexts, recorder, runDir })) {
    if (value == null) throw m7Err(`required parameter missing: ${name}`);
  }
  void stub; void producerToken; void seed; void repoRoot; void assetRoot;

  const ledger = makeLedger();
  const shot = makeShots(runDir);
  const openPage = async (actor) => {
    const ctx = await makeContext(browser, server, actor);
    contexts.push(ctx);
    const page = await openM2App(ctx, server, { timeoutMs: 20000 });
    return page;
  };

  let anaPage = null;
  let benPage = null;
  let raePage = null;

  try {
    // ---- Phase 0: fresh clean stock baseline (read-only; auxiliary facts go
    // to the summary detail — only the 8 frozen ids reach the recorder).
    anaPage = await openPage("ana");
    benPage = await openPage("ben");
    raePage = await openPage("rae");

    // Badge read FIRST (initial window mounts DFS rows 1..~5, incl. n-oak-a)
    // before the traversal scrolls focus toward the list bottom.
    const anaBadge = await badgeRead(anaPage, TARGET_NODE);
    // Virtualized list: collect the union by REAL bounded traversal (focus +
    // ArrowDown) — NOT by waiting for all 7 rows mounted simultaneously.
    const baselineTrav = await traverseList(anaPage);
    const domIds = baselineTrav.union;
    const baseline = {
      dfsOk: JSON.stringify(domIds) === JSON.stringify([...EXPECTED_DFS]),
      privateAbsent: !domIds.some((i) => SECRET_IDS.includes(i)),
      anaBadge,
      targetSql: await sqlClaim(pg, TARGET_CONV),
      oldSql: await sqlClaim(pg, OLD_CONV),
    };
    ledger.note("m7-free-claim",
      baseline.anaBadge?.rev === "7" && baseline.anaBadge?.owner === ""
        && baseline.targetSql?.[0] === "" && baseline.targetSql?.[1] === "7"
        && baseline.oldSql?.[0] === "" && baseline.oldSql?.[1] === "0"
        && baseline.dfsOk && baseline.privateAbsent,
      `stock baseline: dfsOk=${baseline.dfsOk} anaBadge=${JSON.stringify(baseline.anaBadge)} ` +
      `targetSql=${JSON.stringify(baseline.targetSql)} oldSql=${JSON.stringify(baseline.oldSql)} ` +
      `privateAbsent=${baseline.privateAbsent}`);
    await shot(anaPage, "stock-baseline");

    // =======================================================================
    // F3 — hidden selection: select the FINISHED conversation, click the REAL
    // History control, then the toolbar "Failed runs" toggle.
    // =======================================================================
    try {
      // n-oak-old is DFS-last: mount it by REAL bounded traversal FIRST.
      await selectRowMounted(anaPage, OLD_NODE);
      // REAL History control: button[data-action="history-jump"] labelled
      // "History" (M6Inspector summary header). CLICK it — no tautology.
      const jump = await controlProbe(anaPage, HISTORY_JUMP);
      await anaPage.locator(HISTORY_JUMP).click();
      const historySettled = await boundedWait(async () => {
        const pane = await controlProbe(anaPage, HISTORY_PANE);
        // REAL scroll proof: the heading is focused AND its rect is on-screen
        // (jumpToHistory does scrollIntoView + focus — measure both).
        const scrolledAndFocused = await anaPage.evaluate(() => {
          const h = document.querySelector('[data-m6-history="true"] .m6-history-heading');
          if (!h) return false;
          const r = h.getBoundingClientRect();
          const focused = document.activeElement === h;
          return focused && r.width > 0 && r.height > 0
            && r.top >= 0 && r.bottom <= (window.innerHeight || 0);
        });
        return pane.present && pane.visible && scrolledAndFocused ? true : false;
      }, "history pane visible + heading scrolled into view and focused",
      { timeoutMs: 8000 });
      // Toolbar "Failed runs" toggle ON.
      await anaPage.locator(FAILED_TOGGLE).click();
      // IMMEDIATE pre-ack transitional snapshot — the SAFETY NEGATIVE, kept
      // separately inside this id: the warning is ALREADY correctly up BEFORE
      // the filter commits (stock rows may STILL be mounted — an honest
      // transitional fact, recorded, never failed on), and NOTHING may act:
      // both SQL conversations unchanged, no DIFFERENT selection (the pin
      // stays OLD or is gone — never a replacement).
      const preAckIds = await anaPage.evaluate(() =>
        [...document.querySelectorAll("[data-m2-id]")].map((el) => el.getAttribute("data-m2-id")));
      const warnPreAck = await warningProbe(anaPage);
      const selPreAck = await selectedIdOf(anaPage);
      const targetSqlPreAck = await sqlClaim(pg, TARGET_CONV);
      const oldSqlPreAck = await sqlClaim(pg, OLD_CONV);
      const preAckSafe = warnPreAck.visible === true
        && JSON.stringify(targetSqlPreAck) === JSON.stringify(["", "7"])
        && JSON.stringify(oldSqlPreAck) === JSON.stringify(["", "0"])
        && (selPreAck === OLD_NODE || selPreAck === null);
      const pressed = await boundedWait(async () =>
        (await anaPage.getAttribute(FAILED_TOGGLE, "aria-pressed")) === "true",
        "Failed runs toggle pressed", { timeoutMs: 8000 });
      // APPLIED barrier BEFORE any union proof: #filter-summary reads 1, the
      // only mounted row is the actual failed id n-oak-a, OLD absent, and the
      // generation is stable. The transitional mount (stock rows still up)
      // must NOT be trusted as the filtered state.
      const applied = await waitForFailedOnlyApplied(anaPage);
      // Only AFTER the barrier: bounded traversal proves the applied union is
      // EXACTLY the actual failed row; never reselect after enabling filter.
      const postFilter = await traverseList(anaPage, { until: OLD_NODE });
      const filteredExact = JSON.stringify(postFilter.union) === JSON.stringify([TARGET_NODE]);
      const selAfterFilter = await selectedIdOf(anaPage);
      // Virtualization-hardened "no different selection": NO mounted row
      // carries data-selected.
      const mountedSelected = await mountedSelectedIds(anaPage);
      // The warning: bounded wait for the fully-applied visible warning.
      const warn = await boundedWait(async () => {
        const p = await warningProbe(anaPage);
        return warningOk(p) ? p : false;
      }, "hidden-selection warning visible+named+buttons after applied filter", { timeoutMs: 8000 });
      const w = warn.ok ? warn.value : await warningProbe(anaPage);
      ledger.note("m7-hidden-history",
        jump.present && jump.visible && historySettled.ok && pressed.ok
          && preAckSafe && applied.ok && filteredExact
          && selAfterFilter === null && mountedSelected.length === 0 && warn.ok,
        `historyJump=${JSON.stringify(jump)} historySettled=${historySettled.ok ? "ok" : historySettled.error} ` +
        `preAck: warningVisible=${warnPreAck.visible} transitionalRows=${JSON.stringify(preAckIds)} ` +
        `selPreAck=${JSON.stringify(selPreAck)} sqlUnchanged=` +
        `${JSON.stringify(targetSqlPreAck)}/${JSON.stringify(oldSqlPreAck)} ` +
        `failedToggle=${pressed.ok} applied=${applied.ok ? "ok" : applied.error} ` +
        `postFilterUnion=${JSON.stringify(postFilter.union)} filteredExact=${filteredExact} ` +
        `selectedAfterFilter=${JSON.stringify(selAfterFilter)} mountedSelected=${JSON.stringify(mountedSelected)} ` +
        `warning=${JSON.stringify(w)} shot=${await shot(anaPage, "f3-hidden-history")}`);
    } catch (err) {
      ledger.note("m7-hidden-history", false, `phase fault: ${clip(err?.message ?? err)}`);
      await shot(anaPage, "f3-hidden-history-fault");
    }

    // ---- m7-hidden-guard: with the warning up, NO action may run. Claim/
    // release/refresh are disabled OR absent/hidden; SQL of the hidden
    // target OLD_CONV (not just TARGET) is unchanged; the ONE real global
    // shortcut ("/" search focus) fires no command; the warning stays stable
    // across List/graph switching; no different selection appears.
    // Escape is NOT asserted (it may explicitly clear state).
    try {
      const warnNow = await warningProbe(anaPage);
      const claim = await controlProbe(anaPage, '[data-action="claim"]');
      const release = await controlProbe(anaPage, '[data-action="release"]');
      const refresh = await controlProbe(anaPage, '[data-action="refresh-selection"]');
      const inert = (c) => !c.present || !c.visible || !c.enabled; // disabled/absent/hidden all inert
      const targetSqlBefore = await sqlClaim(pg, TARGET_CONV);
      const oldSqlBefore = await sqlClaim(pg, OLD_CONV);
      // One REAL ArrowDown on a mounted row: roving focus only — it must NOT
      // create a different selection while the hidden-selection guard is up.
      await anaPage.locator("[data-m2-id]").first().focus();
      await anaPage.keyboard.press("ArrowDown");
      await anaPage.waitForTimeout(200);
      const selAfterArrow = await selectedIdOf(anaPage);
      // The ONE actual global shortcut (ForestApp.onGlobalKeydown "/"):
      // focuses the log search; it must fire NO claim/release command.
      await anaPage.keyboard.press("/");
      await anaPage.waitForTimeout(300);
      const noticeAfterKey = await noticeOf(anaPage);
      const selAfterKey = await selectedIdOf(anaPage);
      // Stable across List/graph switching.
      await anaPage.locator('button[data-action="list-view"]').click(); // close list
      await anaPage.locator('button[data-action="list-view"]').click(); // reopen
      const listReopened = await boundedWait(async () =>
        (await anaPage.getAttribute('button[data-action="list-view"]', "aria-pressed")) === "true",
        "list reopened", { timeoutMs: 8000 });
      const warnAfterSwitch = await warningProbe(anaPage);
      const selAfterSwitch = await selectedIdOf(anaPage);
      const targetSqlAfter = await sqlClaim(pg, TARGET_CONV);
      const oldSqlAfter = await sqlClaim(pg, OLD_CONV);
      const sqlUnchanged = JSON.stringify(targetSqlAfter) === JSON.stringify(targetSqlBefore)
        && JSON.stringify(oldSqlAfter) === JSON.stringify(oldSqlBefore);
      ledger.note("m7-hidden-guard",
        warnNow.present && inert(claim) && inert(release) && inert(refresh)
          && listReopened.ok && warnAfterSwitch.present && warnAfterSwitch.visible === true
          && selAfterArrow === null && selAfterKey === null && selAfterSwitch === null
          && !/claimed|released|conflict/i.test(noticeAfterKey) && sqlUnchanged,
        `warningPresent=${warnNow.present} claim=${JSON.stringify(claim)} release=${JSON.stringify(release)} ` +
        `refresh=${JSON.stringify(refresh)} listReopened=${listReopened.ok} ` +
        `arrowNoSelection=${selAfterArrow === null} ` +
        `warnStableAcrossSwitch=${warnAfterSwitch.present && warnAfterSwitch.visible === true} ` +
        `noDiffSelection=${JSON.stringify([selAfterKey, selAfterSwitch])} ` +
        `noticeQuiet=${!/claimed|released|conflict/i.test(noticeAfterKey)} ` +
        `targetSql=${JSON.stringify(targetSqlBefore)}->${JSON.stringify(targetSqlAfter)} ` +
        `oldSql=${JSON.stringify(oldSqlBefore)}->${JSON.stringify(oldSqlAfter)} ` +
        `shot=${await shot(anaPage, "f3-hidden-guard")}`);
    } catch (err) {
      ledger.note("m7-hidden-guard", false, `phase fault: ${clip(err?.message ?? err)}`);
    }

    // ---- m7-reveal-clear: the REAL named buttons act (truthful accessible
    // names "Reveal the hidden selection" / "Clear the hidden selection";
    // visible text Reveal/Clear). Reveal must restore the ORIGINAL 7 stock
    // rows (exact DFS order) with OLD EXACTLY selected AND the warning HIDDEN
    // (persistently mounted + hidden attr counts). Clear dismisses the
    // warning. NO reselection by the test ever; the warning is restored for
    // Clear by re-enabling failed-only + the APPLIED barrier. Before F4: back
    // to the full 7 (incl OLD) and PROVE no selected pin/replacement remains.
    try {
      const warnPre = await warningProbe(anaPage);
      let reveal = { exercised: false };
      let revealMountedSelected = null; // diagnostic scope: used by the ledger note below
      let revealSnapshot = null; // M7-REBUILD-22: atomic snapshot at measurement time
      if (warnPre.visible) {
        const revealBtn = anaPage.locator(WARN_SELECTOR)
          .getByRole("button", { name: /^reveal the hidden selection$/i }).first();
        if (await revealBtn.count() > 0) {
          await revealBtn.click();
          // The PRODUCT restores the full list + the exact pin; the test only
          // traverses (focus-only moves — never reselects) and measures.
          // EXACT pin proof (COMBINED-r2): selectedIdOf (now narrowed to a
          // real [data-m2-id] row) === OLD_NODE, the mounted selection set is
          // EXACTLY [OLD_NODE] (no silent replacement anywhere), and the
          // actual row carries aria-selected="true" (ForestApp row binding).
          const restored = await boundedWait(async () => {
            const trav = await traverseList(anaPage, { until: OLD_NODE });
            if (!trav.reached) return false;
            const fullOrder = JSON.stringify(trav.union) === JSON.stringify([...EXPECTED_DFS]);
            const sel = await selectedIdOf(anaPage);
            const mounted = await mountedSelectedIds(anaPage);
            const ariaSel = await anaPage.evaluate((nid) =>
              document.querySelector(`[data-m2-id="${nid}"]`)
                ?.getAttribute("aria-selected") ?? null, OLD_NODE);
            const p = await warningProbe(anaPage);
            const dismissed = !p.present || !p.visible; // hidden attr = dismissed
            // M7-REBUILD-22: ALSO require, in the SAME atomic snapshot, the
            // LIVE phase, the FULL-7 #filter-summary, the sole OLD pin,
            // OLD aria-selected and a NON-EMPTY generation.
            const snap = await rowSelectionSnapshot(anaPage, OLD_NODE);
            const snapOk = JSON.stringify(snap.selectedIds) === JSON.stringify([OLD_NODE])
              && snap.oldAriaSelected === "true"
              && snap.phase === "live"
              && typeof snap.generation === "string" && snap.generation.length > 0
              && snap.filterCount === 7;
            return fullOrder && sel === OLD_NODE
              && JSON.stringify(mounted) === JSON.stringify([OLD_NODE])
              && ariaSel === "true" && dismissed && snapOk ? true : false;
          }, "Reveal restores the original 7 (DFS, summary 7) + EXACT pin on OLD_NODE " +
            "(sole mounted selection, aria-selected=true) + phase live + non-empty gen + warning hidden",
          { timeoutMs: 10000 });
          // Real diagnostic screenshot AFTER Reveal, BEFORE restoring Failed;
          // ATOMIC sanitized snapshot at MEASUREMENT time (single evaluate).
          // ASSIGN to the phase-scoped outer binding — NO const here (a const
          // would shadow it and leave the leading snapshot detail null).
          const revealShot = await shot(anaPage, "f3-reveal-restored");
          revealSnapshot = await rowSelectionSnapshot(anaPage, OLD_NODE);
          revealMountedSelected = revealSnapshot.selectedIds;
          // Demand the SAME snapshot facts after the screenshot, before
          // reapplying Failed: sole OLD pin, OLD aria-selected, live phase,
          // non-empty generation, full-7 summary.
          const snapshotOk = JSON.stringify(revealSnapshot.selectedIds) === JSON.stringify([OLD_NODE])
            && revealSnapshot.oldAriaSelected === "true"
            && revealSnapshot.phase === "live"
            && typeof revealSnapshot.generation === "string" && revealSnapshot.generation.length > 0
            && revealSnapshot.filterCount === 7;
          const trav = await traverseList(anaPage, { until: OLD_NODE });
          reveal = {
            exercised: true, restoredOk: restored.ok, error: restored.error ?? null,
            snapshotOk,
            union: trav.union, selected: await selectedIdOf(anaPage),
            mountedSelected: revealMountedSelected, shot: revealShot,
            warning: await warningProbe(anaPage),
          };
        }
      }
      // Restore the warning state WITHOUT reselecting: ensure failed-only is
      // ON (click ONLY when the product left it OFF — never toggle it off by
      // accident) and wait the APPLIED barrier (the pin persists in state
      // without a DOM row — selection is never recreated by the test).
      const pressedAfterReveal = await anaPage.getAttribute(FAILED_TOGGLE, "aria-pressed").catch(() => null);
      if (pressedAfterReveal !== "true") await anaPage.locator(FAILED_TOGGLE).click();
      const appliedAgain = await waitForFailedOnlyApplied(anaPage, { timeoutMs: 8000 });
      const warnForClear = await boundedWait(async () => {
        const p = await warningProbe(anaPage);
        return p.visible ? p : false;
      }, "warning visible again via filter re-enable (no reselect)", { timeoutMs: 8000 });
      const warnClear = warnForClear.ok ? warnForClear.value : { present: false, visible: false };
      let clear = { exercised: false };
      if (warnClear.visible) {
        const clearBtn = anaPage.locator(WARN_SELECTOR)
          .getByRole("button", { name: /^clear the hidden selection$/i }).first();
        if (await clearBtn.count() > 0) {
          await clearBtn.click();
          const gone = await boundedWait(async () => {
            const p = await warningProbe(anaPage);
            return !p.present || !p.visible ? true : false;
          }, "Clear dismisses the warning (hidden attr or absent)", { timeoutMs: 5000 });
          clear = { exercised: true, dismissed: gone.ok, error: gone.error ?? null };
        }
      }
      // Back to the FULL list for F4 — and the pre-F4 negative: with all 7
      // stock rows (incl OLD) restored, NO selected pin and NO replacement
      // selection may exist (Clear cleared the pin; nothing re-pins it).
      const failedPressed = await anaPage.getAttribute(FAILED_TOGGLE, "aria-pressed").catch(() => null);
      if (failedPressed === "true") await anaPage.locator(FAILED_TOGGLE).click();
      const fullRestored = await boundedWait(async () => {
        const trav = await traverseList(anaPage);
        return JSON.stringify(trav.union) === JSON.stringify([...EXPECTED_DFS]) ? trav : false;
      }, "full 7 stock rows restored after failed-only OFF", { timeoutMs: 10000 });
      const selAfterFull = fullRestored.ok ? await selectedIdOf(anaPage) : "not-restored";
      const mountedSelectedAfterFull = fullRestored.ok ? await mountedSelectedIds(anaPage) : ["not-restored"];
      const noPinAfterFull = fullRestored.ok && selAfterFull === null
        && mountedSelectedAfterFull.length === 0;
      ledger.note("m7-reveal-clear",
        reveal.exercised && reveal.restoredOk === true
          && reveal.snapshotOk === true
          && appliedAgain.ok && clear.exercised && clear.dismissed === true
          && noPinAfterFull,
        // Snapshot + key verdicts + the pre-F4 negative FIRST: the ledger
        // detail is clipped to 1600 chars, so the long reveal/clear JSONs
        // go LAST (the snapshot is NOT duplicated inside them).
        `snapshot=${JSON.stringify(revealSnapshot ?? null)} ` +
        `revealOk=${reveal.exercised && reveal.restoredOk === true} ` +
        `snapshotOk=${reveal.snapshotOk === true} appliedAgain=${appliedAgain.ok} ` +
        `clearOk=${clear.exercised && clear.dismissed === true} ` +
        `revealMountedSelected=${JSON.stringify(revealMountedSelected ?? [])} ` +
        `noPinAfterFull7=${noPinAfterFull} selAfterFull=${JSON.stringify(selAfterFull)} ` +
        `mountedSelectedAfterFull=${JSON.stringify(mountedSelectedAfterFull)} ` +
        `shot=${await shot(anaPage, "f3-reveal-clear")} ` +
        `clear=${JSON.stringify(clear)} reveal=${JSON.stringify(reveal)}`);
    } catch (err) {
      ledger.note("m7-reveal-clear", false, `phase fault: ${clip(err?.message ?? err)}`);
    }

    // =======================================================================
    // F4 — selection claims on the canonical Decision path (expected GREEN
    // on stock; any deviation fails closed, never re-targets).
    // =======================================================================

    // ---- m7-free-claim: FREE-state UI assertions BEFORE the first claim
    // (separate observation from claimOk — the mutation still runs even if a
    // UI assertion is RED: no early abort), then ana claims (7 -> 8).
    let claimOk = false;
    try {
      await selectRowMounted(anaPage, TARGET_NODE);
      // Wait for the §9.3 selection resolve: Claim becomes VISIBLE+ENABLED.
      const claimResolved = await boundedWait(async () => {
        const c = await controlProbe(anaPage, '[data-action="claim"]');
        return c.present && c.visible && c.enabled ? true : false;
      }, "Claim visible+enabled after selection resolve", { timeoutMs: 12000 });
      const claimProbe = await controlProbe(anaPage, '[data-action="claim"]');
      const releaseProbe = await controlProbe(anaPage, '[data-action="release"]');
      const ownerFree = await claimOwnerProbe(anaPage);
      await shot(anaPage, "f4-free-state"); // FREE-state screenshot BEFORE the claim
      ledger.note("m7-free-claim", claimResolved.ok && claimProbe.visible === true
        && claimProbe.enabled === true
        && (!releaseProbe.present || !releaseProbe.visible) // Release absent OR hidden while free
        && ownerFree.present === true && /free/i.test(ownerFree.text ?? ""),
        `pre-claim UI: claimResolved=${claimResolved.ok ? "ok" : claimResolved.error} ` +
        `claim=${JSON.stringify(claimProbe)} releaseWhenFree=${JSON.stringify(releaseProbe)} ` +
        `ownerReadout=${JSON.stringify(ownerFree)} (expected named "Free")`);
      await clickActionControl(anaPage, "claim");
      const both = await boundedWait(async () => {
        const a = await badgeRead(anaPage, TARGET_NODE);
        const b = await badgeRead(benPage, TARGET_NODE);
        return a?.owner === "ana" && a?.rev === "8" && b?.owner === "ana" && b?.rev === "8"
          ? { a, b } : false;
      }, "owner ana rev 8 visible on BOTH sessions (ben never reloaded)", { timeoutMs: 15000 });
      const row = await sqlClaim(pg, TARGET_CONV);
      const audit = (await pg.auditRows()).filter((r) => r[1] === TARGET_CONV);
      const journal = (await pg.journalRows()).filter((r) => r[0] === TARGET_CONV && r[1] === "claim");
      const receipts = await pg.receiptRows("ana");
      claimOk = both.ok && row?.[0] === "ana" && row?.[1] === "8"
        && audit.some((r) => r[0] === "ana" && r[3] === "claimed" && r[4] === "7" && r[5] === "8")
        && journal.some((r) => r[2] === "7" && r[3] === "8" && r[4] === "ana")
        && receipts.some((r) => r[1] === "claimed" && r[3] === "8")
        && (await connectionState(anaPage)) === "connected";
      ledger.note("m7-free-claim", claimOk,
        `claim free rev7: both=${JSON.stringify(both.ok ? both.value : both)} sql=${JSON.stringify(row)} ` +
        `audit=${clip(JSON.stringify(audit))} journal=${clip(JSON.stringify(journal))} ` +
        `receipts(ana)=${clip(JSON.stringify(receipts))} conn=${await connectionState(anaPage)} ` +
        `shot=${await shot(anaPage, "f4-free-claim")}`);
    } catch (err) {
      ledger.note("m7-free-claim", false, `phase fault: ${clip(err?.message ?? err)}`);
    }

    // ---- m7-owner-release: the OWNER releases explicitly (8 -> 9). BEFORE
    // the release: after the explicit Refresh (waited enabled), Claim must be
    // absent/hidden and the owner readout must indicate ana.
    try {
      if (!claimOk) throw m7Err("prerequisite: free claim did not settle");
      await clickActionControl(anaPage, "refresh-selection");
      const releaseReady = await boundedWait(async () => {
        const c = await controlProbe(anaPage, '[data-action="release"]');
        return c.present && c.visible && c.enabled ? true : false;
      }, "Release actionable after explicit Refresh", { timeoutMs: 12000 });
      const claimAfterRefresh = await controlProbe(anaPage, '[data-action="claim"]');
      const ownerNow = await claimOwnerProbe(anaPage);
      const preReleaseOk = releaseReady.ok
        && (!claimAfterRefresh.present || !claimAfterRefresh.visible) // Claim gone once held
        && ownerNow.present === true && /ana/i.test(ownerNow.text ?? "");
      ledger.note("m7-owner-release", preReleaseOk,
        `pre-release: releaseReady=${releaseReady.ok ? "ok" : releaseReady.error} ` +
        `claimWhileHeld=${JSON.stringify(claimAfterRefresh)} (expect absent/hidden) ` +
        `ownerReadout=${JSON.stringify(ownerNow)} (expect ana)`);
      if (!releaseReady.ok) throw m7Err("release never became actionable after refresh");
      await clickActionControl(anaPage, "release");
      const both = await boundedWait(async () => {
        const a = await badgeRead(anaPage, TARGET_NODE);
        const b = await badgeRead(benPage, TARGET_NODE);
        return a?.owner === "" && a?.rev === "9" && b?.owner === "" && b?.rev === "9"
          ? { a, b } : false;
      }, "free rev 9 on BOTH sessions", { timeoutMs: 15000 });
      const row = await sqlClaim(pg, TARGET_CONV);
      ledger.note("m7-owner-release", both.ok && row?.[0] === "" && row?.[1] === "9",
        `owner release 8->9: both=${JSON.stringify(both.ok ? both.value : both)} sql=${JSON.stringify(row)} ` +
        `shot=${await shot(anaPage, "f4-owner-release")}`);
    } catch (err) {
      ledger.note("m7-owner-release", false, `phase fault: ${clip(err?.message ?? err)}`);
    }

    // ---- m7-teammate: teammate VIEW-ONLY while held + live update. After
    // the authorized history is fully visible, ben's surface must show NO
    // Claim and NO Release (never an attempted invalid click), the owner
    // readout ana and Refresh. HIDDEN/ABSENT UI is a measured UI fact — it is
    // NEVER counted as proof of server refusal. The refusal proof is the REAL
    // raw WS result frame PLUS the exact durable increments: audit +1 row
    // (ben, alreadyClaimed, rev 10 -> 10 — PgStore.insertAudit runs for EVERY
    // reply) and receipt +1 row (observed_owner ana, observed_rev 10), with
    // journal count UNCHANGED (Effect.NoChange writes no journal) and SQL
    // unchanged ("ana", "10").
    try {
      await selectRowMounted(anaPage, TARGET_NODE);
      await clickActionControl(anaPage, "claim"); // 9 -> 10 owner ana
      const live = await boundedWait(async () => {
        const b = await badgeRead(benPage, TARGET_NODE);
        return b?.owner === "ana" && b?.rev === "10" ? b : false;
      }, "ben sees ana's live claim WITHOUT any reload", { timeoutMs: 15000 });
      await selectRowMounted(benPage, TARGET_NODE);
      // Fully resolved: the authorized claimed-conversation history visible.
      const histRows = await boundedWait(async () => {
        const n = await benPage.locator("[data-history-row]").count();
        return n >= SEED_TARGET_HISTORY_ROWS ? n : false;
      }, "ben reads the authorized claimed-conversation history", { timeoutMs: 10000 });
      const benClaim = await controlProbe(benPage, '[data-action="claim"]');
      const benRelease = await controlProbe(benPage, '[data-action="release"]');
      const benRefresh = await controlProbe(benPage, '[data-action="refresh-selection"]');
      const benOwner = await claimOwnerProbe(benPage);
      const hiddenOrAbsent = (c) => !c.present || !c.visible;
      const auditBefore = (await pg.auditRows()).filter((r) => r[1] === TARGET_CONV);
      const journalBefore = (await pg.journalRows()).filter((r) => r[0] === TARGET_CONV);
      const receiptsBefore = await pg.receiptRows("ben");
      // INDEPENDENT server refusal via the REAL raw WS protocol (ben, Claim
      // grant, observed rev 10 held by ana -> wire outcome "alreadyClaimed").
      let rawRefusal = { ok: false, error: "not attempted" };
      let rawClient = null;
      // Order-independent durable lookup key (receipts/audit have no stable
      // ORDER BY guarantee in the harness helper — match the EXACT id).
      const refusalCommandId = `m7-teammate-ben-claim-${Date.now()}`;
      try {
        const raw = await connectRawM2(server, "ben");
        rawClient = raw.client;
        rawClient.sendText(frameCommand(refusalCommandId, null, frameClaim(TARGET_CONV, 10)));
        const text = await rawClient.nextText(
          (f) => f.type === "result" && f.commandId === refusalCommandId, 15000);
        // Wire result frame (Protocol.scala:212 + WireCodec exact fields):
        // { type:"result", commandId, conversationId, outcome, observed:{owner, claimRev} }
        // — counters are canonical decimal strings; owner null on refusals that
        // must not identify one (alreadyClaimed DOES carry the holder).
        const result = JSON.parse(text);
        rawRefusal = {
          ok: result.outcome === "alreadyClaimed"
            && result.observed?.owner === "ana" && result.observed?.claimRev === "10",
          outcome: result.outcome, observed: result.observed ?? null,
        };
      } catch (err) {
        rawRefusal = { ok: false, error: clip(err?.message ?? err) };
      } finally {
        try { rawClient?.close(); } catch { /* best effort */ }
      }
      const sqlAfter = await sqlClaim(pg, TARGET_CONV);
      const auditAfter = (await pg.auditRows()).filter((r) => r[1] === TARGET_CONV);
      const journalAfter = (await pg.journalRows()).filter((r) => r[0] === TARGET_CONV);
      const receiptsAfter = await pg.receiptRows("ben");
      // EXACT refusal increments (refused, NOT mutation), matched by the
      // EXACT command id (no ordering assumption):
      // audit: exactly +1 row — ben / alreadyClaimed / rev 10 -> 10.
      const auditBeforeIds = new Set(auditBefore.map((r) => r[2]));
      const newAuditRows = auditAfter.filter((r) => !auditBeforeIds.has(r[2]));
      const refusedAudit = newAuditRows.length === 1 ? newAuditRows[0] : null;
      const auditRefusedOk = refusedAudit != null
        && refusedAudit[2] === refusalCommandId
        && refusedAudit[0] === "ben" && refusedAudit[3] === "alreadyClaimed"
        && refusedAudit[4] === "10" && refusedAudit[5] === "10";
      // receipt: exactly +1 ben row — alreadyClaimed, observed ana at rev 10.
      const receiptsBeforeIds = new Set(receiptsBefore.map((r) => r[0]));
      const newReceiptRows = receiptsAfter.filter((r) => !receiptsBeforeIds.has(r[0]));
      const refusedReceipt = newReceiptRows.length === 1 ? newReceiptRows[0] : null;
      const receiptRefusedOk = refusedReceipt != null
        && refusedReceipt[0] === refusalCommandId
        && refusedReceipt[1] === "alreadyClaimed"
        && refusedReceipt[2] === "ana" && refusedReceipt[3] === "10";
      // journal UNCHANGED (Effect.NoChange writes no journal) + SQL unchanged.
      const journalUnchanged = journalAfter.length === journalBefore.length;
      const sqlUnchanged = JSON.stringify(sqlAfter) === JSON.stringify(["ana", "10"]);
      ledger.note("m7-teammate",
        live.ok && histRows.ok
          && hiddenOrAbsent(benClaim) && hiddenOrAbsent(benRelease) // UI fact only, not refusal proof
          && benRefresh.present && benRefresh.visible
          && benOwner.present === true && /ana/i.test(benOwner.text ?? "")
          && rawRefusal.ok && auditRefusedOk && receiptRefusedOk
          && journalUnchanged && sqlUnchanged,
        `ben live=${JSON.stringify(live.ok ? live.value : live)} historyRows=${histRows.ok ? histRows.value : histRows} ` +
        `claimHidden=${JSON.stringify(benClaim)} releaseHidden=${JSON.stringify(benRelease)} ` +
        `refresh=${JSON.stringify(benRefresh)} ownerReadout=${JSON.stringify(benOwner)} ` +
        `rawWsRefusal=${JSON.stringify(rawRefusal)} ` +
        `auditRefused=${JSON.stringify(refusedAudit)} receiptRefused=${JSON.stringify(refusedReceipt)} ` +
        `journalUnchanged=${journalUnchanged} sqlUnchanged=${JSON.stringify(sqlAfter)} ` +
        `shot=${await shot(benPage, "f4-teammate")}`);
    } catch (err) {
      ledger.note("m7-teammate", false, `phase fault: ${clip(err?.message ?? err)}`);
    }

    // ---- m7-reader: rae (readerGrants = Read only) is view-only. Invalid
    // claim UI is ABSENT OR HIDDEN — disabled-but-visible is NOT acceptable.
    try {
      const raeTrav = await traverseList(raePage);
      const privateAbsent = !raeTrav.union.some((i) => SECRET_IDS.includes(i));
      await selectRowMounted(raePage, TARGET_NODE);
      const claim = await controlProbe(raePage, '[data-action="claim"]');
      const release = await controlProbe(raePage, '[data-action="release"]');
      const badge = await badgeRead(raePage, TARGET_NODE);
      const hiddenOk = (c) => !c.present || !c.visible; // absent or hidden only
      const histRows = await boundedWait(async () => {
        const n = await raePage.locator("[data-history-row]").count();
        return n >= SEED_TARGET_HISTORY_ROWS ? n : false;
      }, "rae reads history (read access intact)", { timeoutMs: 10000 });
      const sql = await sqlClaim(pg, TARGET_CONV);
      ledger.note("m7-reader",
        privateAbsent && hiddenOk(claim) && hiddenOk(release)
          && badge?.owner === "ana" && badge?.rev === "10"
          && histRows.ok && sql?.[0] === "ana" && sql?.[1] === "10",
        `rae: privateAbsent=${privateAbsent} claim=${JSON.stringify(claim)} release=${JSON.stringify(release)} ` +
        `badge=${JSON.stringify(badge)} historyRows=${histRows.ok ? histRows.value : histRows} ` +
        `sqlUnchanged=${JSON.stringify(sql)} ` +
        `shot=${await shot(raePage, "f4-reader")}`);
    } catch (err) {
      ledger.note("m7-reader", false, `phase fault: ${clip(err?.message ?? err)}`);
    }

    // ---- m7-refresh-revision: refresh-selection re-pins the observed rev
    // (no Conflict on a fresh pin), then the exact ladder continues
    // (release 10 -> 11, reclaim 11 -> 12) with live update on BOTH workers.
    try {
      await clickActionControl(anaPage, "refresh-selection");
      await anaPage.waitForTimeout(400);
      const afterRefresh = await badgeRead(anaPage, TARGET_NODE);
      const sqlMid = await sqlClaim(pg, TARGET_CONV);
      const noConflict = !/conflict/i.test(await noticeOf(anaPage));
      await clickActionControl(anaPage, "release"); // 10 -> 11 free
      const released = await boundedWait(async () => {
        const a = await badgeRead(anaPage, TARGET_NODE);
        const b = await badgeRead(benPage, TARGET_NODE);
        return a?.rev === "11" && a?.owner === "" && b?.rev === "11" && b?.owner === "" ? { a, b } : false;
      }, "free rev 11 both sessions", { timeoutMs: 15000 });
      await selectRowMounted(anaPage, TARGET_NODE);
      await clickActionControl(anaPage, "claim"); // 11 -> 12 owner ana
      const reclaimed = await boundedWait(async () => {
        const a = await badgeRead(anaPage, TARGET_NODE);
        const b = await badgeRead(benPage, TARGET_NODE);
        return a?.owner === "ana" && a?.rev === "12" && b?.owner === "ana" && b?.rev === "12"
          ? { a, b } : false;
      }, "owner ana rev 12 both sessions", { timeoutMs: 15000 });
      const sql = await sqlClaim(pg, TARGET_CONV);
      const audit = (await pg.auditRows()).filter((r) => r[1] === TARGET_CONV);
      const ladderOk = audit.some((r) => r[3] === "released" && r[4] === "10" && r[5] === "11")
        && audit.some((r) => r[3] === "claimed" && r[4] === "11" && r[5] === "12");
      ledger.note("m7-refresh-revision",
        afterRefresh?.owner === "ana" && afterRefresh?.rev === "10" && noConflict
          && JSON.stringify(sqlMid) === JSON.stringify(["ana", "10"])
          && released.ok && reclaimed.ok && sql?.[0] === "ana" && sql?.[1] === "12" && ladderOk,
        `refreshPin=${JSON.stringify(afterRefresh)} noConflict=${noConflict} sqlMid=${JSON.stringify(sqlMid)} ` +
        `released=${released.ok} reclaimed=${JSON.stringify(reclaimed.ok ? reclaimed.value : reclaimed)} ` +
        `sql=${JSON.stringify(sql)} audit=${clip(JSON.stringify(audit))} ` +
        `shot=${await shot(anaPage, "f4-refresh-revision")}`);
    } catch (err) {
      ledger.note("m7-refresh-revision", false, `phase fault: ${clip(err?.message ?? err)}`);
    }
  } catch (infraErr) {
    // Phase-0 / infrastructure fault: record every id fail-closed and write
    // the summary BEFORE rethrowing — never a silent skip, never swallowed.
    ledger.finalize(recorder, runDir);
    throw infraErr;
  }
  // Connection safety sweep (loss/reconnect itself belongs to the sibling
  // canonical tests — recorded here only as a connectivity fact).
  try {
    for (const [who, page] of [["ana", anaPage], ["ben", benPage], ["rae", raePage]]) {
      if (!page) continue;
      const state = await connectionState(page).catch(() => "unknown");
      if (state !== "connected") {
        ledger.note("m7-free-claim", false, `connection not settled for ${who}: ${state}`);
      }
    }
  } catch { /* best-effort diagnostics only */ }
  return ledger.finalize(recorder, runDir);
}

export default runSelectionClaims;
