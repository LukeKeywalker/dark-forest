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

// The r7 F3 warning contract: visible [data-testid="hidden-selection"] with
// role status|alert, a REAL accessible name (aria-label or aria-labelledby
// target text — never bare inner text alone), and buttons Reveal/Clear.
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
      buttons.push((b.getAttribute("aria-label") ?? b.textContent ?? "").trim());
    }
    return {
      present: true, visible,
      role: el.getAttribute("role"),
      ariaLabel: (el.getAttribute("aria-label") ?? "").trim(),
      labelledByText,
      rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) },
      buttons,
    };
  }, WARN_SELECTOR);
}

function warningOk(w) {
  const named = (w.ariaLabel || "").length > 0 || (w.labelledByText || "").length > 0;
  return !!w.present && w.visible === true
    && (w.role === "status" || w.role === "alert")
    && named
    && w.buttons.some((b) => /^reveal$/i.test(b))
    && w.buttons.some((b) => /^clear$/i.test(b));
}

async function selectedIdOf(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-selected='true']");
    return el ? el.getAttribute("data-m2-id") : null;
  });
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
      const pressed = await boundedWait(async () =>
        (await anaPage.getAttribute(FAILED_TOGGLE, "aria-pressed")) === "true",
        "Failed runs toggle pressed", { timeoutMs: 8000 });
      // The Finished row is filtered OUT; NO selected DOM row may exist and
      // no DIFFERENT selection may appear. Bounded traversal proves OLD is
      // absent from the FULL mounted union (virtualization-safe); never wait
      // long for the hidden row; never reselect after enabling the filter.
      const postFilter = await traverseList(anaPage, { until: OLD_NODE });
      const filteredOut = !postFilter.seen.has(OLD_NODE);
      const selAfterFilter = await selectedIdOf(anaPage);
      // Virtualization-hardened "no different selection": NO mounted row
      // anywhere in the window carries data-selected (not just the probe).
      const mountedSelected = await anaPage.evaluate(() =>
        [...document.querySelectorAll("[data-m2-id]")]
          .filter((el) => el.getAttribute("data-selected") === "true")
          .map((el) => el.getAttribute("data-m2-id")));
      // The warning: bounded wait (the row is gone; the warning is the fact).
      const warn = await boundedWait(async () => {
        const w = await warningProbe(anaPage);
        return w.present ? w : false;
      }, "hidden-selection warning mounted", { timeoutMs: 8000 });
      const w = warn.ok ? warn.value : { present: false };
      ledger.note("m7-hidden-history",
        jump.present && jump.visible && historySettled.ok && pressed.ok
          && filteredOut && selAfterFilter === null && mountedSelected.length === 0
          && warningOk(w),
        `historyJump=${JSON.stringify(jump)} historySettled=${historySettled.ok ? "ok" : historySettled.error} ` +
        `failedToggle=${pressed.ok} filteredOut=${filteredOut} postFilterUnion=${JSON.stringify(postFilter.union)} ` +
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

    // ---- m7-reveal-clear: the REAL named buttons act. Reveal must restore
    // the EXACT selection of OLD_NODE (mounted AND data-selected="true" —
    // not merely mounted). Clear dismisses the warning. NO reselection after
    // enabling the filter; the warning is restored for Clear by re-toggling
    // failed-only ONLY (selection persists in state without a DOM row).
    try {
      const warnPre = await warningProbe(anaPage);
      let reveal = { exercised: false };
      if (warnPre.present) {
        const revealBtn = anaPage.locator(WARN_SELECTOR)
          .getByRole("button", { name: /^Reveal$/i }).first();
        if (await revealBtn.count() > 0) {
          await revealBtn.click();
          // Bounded traversal mounts OLD again if needed (focus-only moves —
          // NO reselection); the EXACT selection must be restored on it.
          const reach = await traverseList(anaPage, { until: OLD_NODE });
          const sel = reach.reached ? await selectedIdOf(anaPage) : null;
          reveal = {
            exercised: true,
            restoredExact: reach.reached && sel === OLD_NODE,
            union: reach.union, selected: sel,
          };
        }
      }
      // Restore the warning state WITHOUT reselecting: if Reveal cleared the
      // filter/warning, re-enable failed-only (selection persists in state).
      let warnForClear = await warningProbe(anaPage);
      if (!warnForClear.present) {
        const pressed2 = await anaPage.getAttribute(FAILED_TOGGLE, "aria-pressed").catch(() => null);
        if (pressed2 !== "true") await anaPage.locator(FAILED_TOGGLE).click();
        const re = await boundedWait(async () => {
          const w = await warningProbe(anaPage);
          return w.present ? w : false;
        }, "warning restored via filter re-toggle (no reselect)", { timeoutMs: 5000 });
        warnForClear = re.ok ? re.value : { present: false };
      }
      let clear = { exercised: false };
      if (warnForClear.present) {
        const clearBtn = anaPage.locator(WARN_SELECTOR)
          .getByRole("button", { name: /^Clear$/i }).first();
        if (await clearBtn.count() > 0) {
          await clearBtn.click();
          const gone = await boundedWait(async () => {
            const w = await warningProbe(anaPage);
            return !w.present || !w.visible ? true : false;
          }, "Clear dismisses the warning", { timeoutMs: 5000 });
          clear = { exercised: true, dismissed: gone.ok, error: gone.error ?? null };
        }
      }
      // Clean state for F4: failed-only OFF.
      const failedPressed = await anaPage.getAttribute(FAILED_TOGGLE, "aria-pressed").catch(() => null);
      if (failedPressed === "true") await anaPage.locator(FAILED_TOGGLE).click();
      ledger.note("m7-reveal-clear",
        reveal.exercised && reveal.restoredExact === true
          && clear.exercised && clear.dismissed === true,
        `reveal=${JSON.stringify(reveal)} clear=${JSON.stringify(clear)} ` +
        `shot=${await shot(anaPage, "f3-reveal-clear")}`);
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
