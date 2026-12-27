// DarkForest M7 usability acceptance e2e module (`e2e/m7/usability.mjs`).
// Owner: THIS FILE ONLY (coordinator M7 independent-acceptance assignment;
// the sibling executor owns runner registration — e2e/harness/main.mjs
// dispatch, e2e/run CASES_ALL + CASE_MODULE literal-id attestation and the
// coverage.json ids for this module — NOT here).
//
// CASE ROLE: runs AFTER the sibling `runSelectionClaims` phase on the SAME
// run-owned isolate (stock seven rows, whose claims the sibling may have
// CHANGED — this module NEVER asserts stock claim state). Configuration is
// the EXACT m6-real analog (registration executor owns the in-memory env
// overlay; this module NEVER touches env, argv, files outside runDir, or
// services): REAL Scala darkforest.server.Main + REAL isolated PgStore +
// REAL WebSocket + REAL optimized browser bundle, in-memory producer token
// (genuine bounded REAL ingest), fixture frozen clock (DF_M4_NOW_SECONDS),
// run-owned fake external Canvas stub (accepted for parity; this case
// performs NO Canvas actions and NO manage actions), PLUS DF_M4_MANAGE=
// synthetic. Synthetic fixtures only; fake external Canvas only.
//
// FIXTURE: P's REAL module e2e/m6/real-fixture.mjs (DYNAMIC import — a
// pending module never gates startup of any other case) + bounded REAL
// producer ingest in batches of <= INGEST_BATCH_LIMIT (the m6real pattern:
// every batch a genuine authenticated POST answered 204).
//
// RECORDER: EXACTLY the 8 literal ids below — no other ids, no skips, no
// aborts on missing features. Every phase is measured, bounded and wrapped:
// an r7 gap records a strong FAIL-closed verdict with observations; only
// registration-contract faults (missing handles) and infrastructure faults
// (fixture contract, context/page death) propagate — and even those record
// every id fail-closed ("phase did not run") before rethrowing.
//
// CURRENT-SOURCE STATIC REVIEW (r16 Impeccable findings vs the ACTUAL
// checkout + REAL accepted r7 docs/milestones/m6.md — recorded honestly;
// RED is expected where the product has NOT yet landed; the driver never
// weakens a check to go green):
//   F5/F16 list (m7-list-height): style.css `[data-list-view="true"]
//     .progressive-canvas { height: 320px }` keeps the frozen 320px graph
//     VISIBLE above the band list -> "zero visible graph" + "rows directly
//     below the toolbar" are expected RED on current sources. The NAMED
//     accessible tree EXISTS (ForestApp bandList: role="tree" + aria-label
//     "Conversation forest"; rows role="treeitem"), the toolbar toggle
//     carries aria-pressed, roving treeitem keyboard traversal exists
//     (onBandListKeyDown), and selection lives in the model (m2Selection/
//     m4Sel) -> toggle/focus/keyboard/preservation expected GREEN.
//   F11 (folded into m7-list-content): row aria-label = title — status —
//     id (ForestApp REAL-6); human status chip vocabulary (M6GraphScene
//     statusLabelOf); owner identity text (M6Inspector identityText);
//     aria-expanded exists on EXACTLY four branch sources (filters toggle,
//     toggle-details, history-guide, treeitem rows) -> expected GREEN.
//   F6/7/8/14 (m7-inspector-sticky / m7-copy-id / m7-history-names):
//     producer title via the heading ladder (headingText: own assignment
//     wins — REAL issue 2 disposition); M6Time local day/clock (REAL issue
//     3 fix — year sanity); history rows carry .history-row-title (action)
//     + .history-row-time + .history-row-kind. RED expected: NO Copy/
//     clipboard control exists anywhere in browser/src (static search), and
//     NO sticky rule exists for .m6-history-heading (the inspector CSS has
//     none; .m6-inspector-col overflow-y:auto is the scroll container).
//   F9/10/12/15 (m7-toolbar): forest help is a native <details>
//     (M6Shell.forestHelp); "Failed runs" toggle + frozen "#filter-summary"
//     "N runs" format; search label "Find run" + #run-search + #clear-search;
//     filter groups (.m6-filter-group) + "Show all" clear -> expected GREEN,
//     measured.
//   F17/18 (m7-mobile): narrow screens (< 760px) stack; list mode KEEPS the
//     320px canvas (higher-specificity rule) -> "List top before y350" is
//     expected RED on current sources. The idle inspector starts COLLAPSED
//     (m6DetailsCollapsed = !m6ListViewSaved() on a fresh session) ->
//     "no idle inspector" expected GREEN; owner bounds are measured.
//
// AUTHORITATIVE FACTS (statically verified against the REAL sources):
//   * full list after ingest = 70 rows (7 stock + 63 fixture — the m6real
//     REAL-8 fact); excluding "finished" = 32 (m6real REAL-10 fact).
//   * scoped FAILED count = 2: the fixture carries EXACTLY ONE
//     `state: "failed"` spec (root r4, real-fixture.mjs — its 6 descendants
//     are finished/idle), and stock n-oak-a <-> conv-oak-target is
//     ConversationStatus.Failed (SyntheticForest.scala; the only visible
//     failed stock row). The failed-only rule is badge/state only
//     (browser/m4-controls.md: "badge == confirmed error => failed, else
//     row state") — no severity involvement.
//   * inspector width at 1280 viewport = round(1280 * 0.24) = 307 px
//     (ForestApp m6InitialInspectorWidth) — inside the 280..307 acceptance
//     band; the separator clamps to [260, 640] with 16px ArrowRight steps.
//   * fixture selected root r1 is FINISHED (HUMAN_ASSIGNMENT title; 10
//     distinct history rows incl. the exact "Run finished" outcome row —
//     the m6real confirmed history title).
//   * fresh fixture conversation: free at rev 0 (no producer claims — REAL-2);
//     this module's REAL claim asserts the DELTA (pre -> pre+1, owner ana),
//     never an absolute revision (stock claims may have changed).
//
// SANDBOX: no secrets/tokens/cookies ever recorded (sanitized details only:
// ids, revisions, labels, counts, geometry); screenshots under
// runDir/screenshots (fresh named baseline + after pairs per id); bounded
// waits + a soft budget everywhere; NO execution of this file happens in the
// authoring slot — the first live run belongs to the coordinator's
// M7-Impeccable slot.
//
// DEPENDENCY / INTEGRATION REQUESTS (sibling/coordinator-owned; NOT here):
//   1. main.mjs must dispatch this module AFTER runSelectionClaims on the
//      same server/pg/browser/context handles, with the m6-real env overlay
//      PLUS DF_M4_MANAGE=synthetic (in-memory; never argv/file/console).
//   2. e2e/run CASE_MODULE attestation must map this module's 8 literal
//      ids (coverage.json case entry) — the registration executor owns it.
//   3. Combined runtime (sibling + this module) may exceed the default
//      300s --case-timeout; the coordinator owns the budget decision.

import fs from "node:fs";
import path from "node:path";
import { makeContext, waitUntil, connectionState, ensureListViewOpen } from "../harness/browser.mjs";
import { domRowIds, errDetail } from "../harness/m2.mjs";
import { postIngest } from "../harness/ingest.mjs";

// ---------------------------------------------------------------------------
// Frozen contract: EXACTLY these 8 evidence ids (no others, no skips).
// ---------------------------------------------------------------------------
export const M7_USABILITY_EVIDENCE_IDS = Object.freeze([
  "m7-list-height",
  "m7-list-focus",
  "m7-list-content",
  "m7-inspector-sticky",
  "m7-copy-id",
  "m7-history-names",
  "m7-toolbar",
  "m7-mobile",
]);

// BOUNDED producer batch size: far below the server's 500-event ceiling —
// every batch is a genuine authenticated POST /ingest answered 204 (m6real).
const INGEST_BATCH_LIMIT = 20;

// Known facts (m6real REAL-8/REAL-10 + the static derivation above).
const FULL_LIST_ROWS = 70;
const FINISHED_HIDDEN_ROWS = 32;
const FAILED_SCOPED_ROWS = 2; // 1 fixture failed root (r4) + 1 stock (n-oak-a)
const SELECTED_HISTORY_MIN_ROWS = 3; // r1 carries 10 distinct rows; bounded floor
const HISTORY_DETAILS_ROWS = 8; // r1: exactly 8 of 10 rows carry safe scalar pairs (metadata/create carry none)
const MIN_FULLY_VISIBLE_ROWS = 5; // F5/F16: 5+ fully visible rows @1280x720
const ROWS_BELOW_TOOLBAR_GAP_MAX = 160; // toolbar bottom -> first row top (px)
const MOBILE_TOP_LIMIT = 350; // F17/18: graph + List top before y=350

// F9 help-truth phrases — exact substrings of the M6Shell.forestHelp source.
const HELP_PHRASES = Object.freeze([
  "Scroll, swipe, or drag", "two-finger pinch", "Ctrl + wheel", "5% to 800%",
  "+ and - zoom", "0 resets", "Shift-drag", "Marquee", "Multi-select",
]);
const MOBILE_VIEWPORT = Object.freeze({ width: 390, height: 844 });
const DESKTOP_VIEWPORT = Object.freeze({ width: 1280, height: 720 });
const INSPECTOR_WIDTH_BAND = Object.freeze({ min: 280, max: 307 });
const SOFT_BUDGET_MS = 210000; // bounded phases; over budget = recorded fail, never a skip

// Restricted id charset BEFORE any SQL interpolation (harness convention).
const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const CANONICAL_CONVERSATION_RE = /^canvas:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

// aria-expanded is legitimate ONLY on real disclosure branches (sources
// statically verified in browser/src): treeitem rows + the per-row fold
// button (visibility+agreement rules), <summary> elements, and these
// data-action buttons.
const BRANCH_DATA_ACTIONS = Object.freeze([
  "filters", "history-guide", "toggle-details", "toggle-details-narrow",
  "toggle-branches", "open-planner",
]);

const m7Err = (msg) => new Error(`usability: ${msg}`);
const clip = (s, n = 300) => String(s ?? "").slice(0, n);

function safeId(value) {
  const s = String(value ?? "");
  if (!SAFE_ID_RE.test(s)) throw m7Err(`id outside the restricted charset: '${clip(s, 40)}'`);
  return s;
}

async function boundedWait(fn, description, { timeoutMs = 15000, pollMs = 150 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (err) {
    return { ok: false, error: clip(errDetail(err)) };
  }
}

// ---------------------------------------------------------------------------
// Screenshots: fresh named baseline + after pairs under runDir/screenshots
// (bounded names, mode 0700, sanitized — synthetic UI only). A skipped PNG
// is noted in the observation detail; it never aborts a phase (the DOM facts
// are the proof — the m6real convention).
// ---------------------------------------------------------------------------
function makeShots(runDir) {
  const dir = path.join(runDir, "screenshots");
  // Best-effort: a directory fault degrades to recorded "unavailable" shot
  // notes — it must NEVER abort the case (verdicts live in the Recorder).
  try { fs.mkdirSync(dir, { recursive: true, mode: 0o700 }); } catch { /* shot() records */ }
  return async function shot(page, label) {
    const name = `m7-usability-${clip(label, 48)}.png`;
    try {
      fs.writeFileSync(path.join(dir, name), await page.screenshot({ fullPage: false }));
      return name;
    } catch (err) {
      return `unavailable: ${clip(errDetail(err), 80)}`;
    }
  };
}

// ---------------------------------------------------------------------------
// DOM probes (read-only measurements + REAL interactions only; no script
// state writes, no forced state, no hidden test modes).
// ---------------------------------------------------------------------------
async function focusedRowId(page) {
  return page.evaluate(() => {
    const el = document.activeElement;
    return el && el.hasAttribute("data-m2-id") ? el.getAttribute("data-m2-id") : null;
  });
}

async function selectedIdOf(page) {
  return page.evaluate(() => {
    // Scoped like F3: ONLY real rows carry BOTH attributes — the bare
    // [data-selected='true'] also matches Plant/M1 surfaces.
    const el = document.querySelector("[data-m2-id][data-selected='true']");
    return el ? el.getAttribute("data-m2-id") : null;
  });
}

async function rowAttr(page, id, attr) {
  return page.evaluate(([nid, name]) => {
    const el = document.querySelector(`[data-m2-id="${nid}"]`);
    return el ? el.getAttribute(name) : null;
  }, [id, attr]);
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

/** Bounded REAL traversal (m6real traverseList discipline): focus the first
 *  row, ArrowDown until the target id mounts; reads the published DOM every
 *  step. Bounded by maxSteps — never an unbounded loop. */
async function traverseToRow(page, targetId, { maxSteps = 14, timeoutMs = 12000 } = {}) {
  try {
    const first = page.locator("[data-m2-id]").first();
    await first.waitFor({ state: "attached", timeout: timeoutMs });
    await first.focus();
    for (let step = 0; step <= maxSteps; step += 1) {
      const ids = await domRowIds(page);
      if (ids.includes(targetId)) return { ok: true, steps: step };
      if (step === maxSteps) break;
      await page.keyboard.press("ArrowDown");
      await page.waitForTimeout(150);
    }
    return { ok: false, steps: maxSteps, error: "target never mounted within maxSteps" };
  } catch (err) {
    return { ok: false, error: clip(errDetail(err)) };
  }
}

/** Frozen "#filter-summary" 'N runs ...' count (m6real REAL-8 reader). */
async function summaryCount(page) {
  const text = await page.evaluate(
    () => document.querySelector("#filter-summary")?.textContent ?? "");
  const m = /^(\d+) runs/.exec(text.trim());
  return m !== null ? Number(m[1]) : null;
}

async function waitForSummary(page, count, timeoutMs = 20000) {
  return boundedWait(async () => {
    const c = await summaryCount(page);
    return c === count ? c : false;
  }, `#filter-summary reaches ${count}`, { timeoutMs });
}

/** Normalize filters through the REAL controls ONLY (the sibling phase may
 *  have left a filter active): open the dialog, "Show all", Done, close. */
async function normalizeFilters(page) {
  try {
    const toggle = page.locator('button[data-action="filters"]');
    await toggle.waitFor({ state: "visible", timeout: 8000 });
    // Open ONLY while closed (showModal on an open dialog is a no-op error).
    if ((await toggle.getAttribute("aria-expanded")) !== "true") await toggle.click();
    const showAll = page.locator('[data-action="show-all-filters"]');
    await showAll.waitFor({ state: "visible", timeout: 8000 });
    await showAll.click();
    const done = page.locator(".m6-filter-done");
    if ((await done.count()) > 0 && (await done.isVisible())) await done.click();
    return true;
  } catch {
    return false;
  }
}

/** REAL wheel scroll inside an element (real pointer interaction; no state
 *  writes). Returns the post-scroll {scrollTop, scrollHeight, clientHeight}. */
async function wheelScroll(page, selector, delta = 1200) {
  const box = await page.locator(selector).boundingBox();
  if (!box) return null;
  await page.mouse.move(box.x + box.width / 2, box.y + Math.min(box.height / 2, 200));
  await page.mouse.wheel(0, delta);
  await page.waitForTimeout(250);
  return page.evaluate((sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    return { scrollTop: el.scrollTop, scrollHeight: el.scrollHeight, clientHeight: el.clientHeight };
  }, selector);
}

/** F5/F16 list geometry at the current viewport (single read-only probe). */
async function listGeometry(page) {
  return page.evaluate(() => {
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const visible = (r) => r.width > 0 && r.height > 0 && r.bottom > 0 && r.top < vh
      && r.right > 0 && r.left < vw;
    const canvases = [...document.querySelectorAll("canvas")].map((c) => {
      const r = c.getBoundingClientRect();
      const st = getComputedStyle(c);
      const onScreen = st.display !== "none" && st.visibility !== "hidden"
        && parseFloat(st.opacity || "1") > 0.01 && visible(r);
      return { cls: String(c.className), top: Math.round(r.top), height: Math.round(r.height), onScreen };
    });
    const toolbar = document.querySelector('[data-region="toolbar"]');
    const tr = toolbar ? toolbar.getBoundingClientRect() : null;
    const rows = [...document.querySelectorAll("[data-m2-id]")].map((el) => {
      const r = el.getBoundingClientRect();
      return {
        id: el.getAttribute("data-m2-id"),
        top: Math.round(r.top), bottom: Math.round(r.bottom),
        width: Math.round(r.width), height: Math.round(r.height),
        fullyVisible: r.top >= 0 && r.bottom <= vh && r.width > 0 && r.height > 0,
      };
    });
    const trees = [...document.querySelectorAll('[role="tree"]')].map((t) => {
      const r = t.getBoundingClientRect();
      const st = getComputedStyle(t);
      return {
        label: t.getAttribute("aria-label") ?? "",
        rows: t.querySelectorAll('[role="treeitem"]').length,
        onScreen: visible(r) && st.display !== "none" && !t.hasAttribute("hidden"),
      };
    });
    return { vw, vh, canvases, toolbar: tr ? { top: Math.round(tr.top), bottom: Math.round(tr.bottom) } : null, rows, trees };
  });
}

/** aria-expanded discipline (F11): every element carrying aria-expanded must
 *  be a REAL disclosure branch — a treeitem with a genuinely foldable, visible
 *  fold toggle (leaves must NOT carry it, even "false"), a <summary>, or an
 *  allowlisted data-action button (open-planner additionally iff its
 *  aria-controls target is a real mounted panel). Unexpected carriers are
 *  recorded (fail-closed). */
async function ariaExpandedCarriers(page) {
  return page.evaluate((allowed) => {
    const visible = (el) =>
      !!el && !!(el.offsetWidth || el.offsetHeight || el.getClientRects().length);
    return [...document.querySelectorAll("[aria-expanded]")].map((el) => {
      const action = el.getAttribute("data-action") ?? "";
      const role = el.getAttribute("role") ?? "";
      const tag = el.tagName;
      const expanded = el.getAttribute("aria-expanded");
      const rowId = el.hasAttribute("data-m2-id") ? el.getAttribute("data-m2-id") : null;
      // treeitem: the visible fold button must exist AND its aria-expanded
      // must AGREE with the row's (real agreement, never a hidden pair).
      let foldVisible = null;
      let foldMatch = null;
      if (role === "treeitem") {
        const fold = el.querySelector("button.fold");
        foldVisible = visible(fold);
        foldMatch = foldVisible && (fold.getAttribute("aria-expanded") === expanded);
      }
      // action=fold: legitimate ONLY as an actual visible fold button that
      // AGREES with its treeitem row — never hidden, never mismatched.
      let foldCarrierOk = null;
      if (action === "fold") {
        const row = el.closest("[data-m2-id]");
        const wrap = el.closest(".fold-control");
        foldCarrierOk = tag === "BUTTON" && visible(el) && visible(wrap)
          && !!row && row.getAttribute("role") === "treeitem"
          && row.getAttribute("aria-expanded") === expanded;
      }
      const ctl = el.getAttribute("aria-controls");
      const ctlMounted = typeof ctl === "string" && ctl.length > 0
        && document.getElementById(ctl) !== null;
      // open-planner: NEVER null-accepted — a nonempty, really mounted
      // aria-controls target AND a real button element.
      const ctlOk = action === "open-planner" ? ctlMounted : (ctl === null || ctlMounted);
      const legitimate = tag === "SUMMARY"
        || (role === "treeitem" && foldVisible === true && foldMatch === true)
        || (action === "fold"
            ? foldCarrierOk === true
            : allowed.includes(action) && (action !== "open-planner" || (tag === "BUTTON" && ctlOk)));
      return { tag, role, action, expanded, rowId, foldVisible, foldMatch, foldCarrierOk, ctlOk,
        text: (el.textContent ?? "").trim().slice(0, 40), legitimate };
    });
  }, BRANCH_DATA_ACTIONS);
}

/** ID-copy control probe (F6/7/8/14): accessible name includes Copy AND ID.
 *  NO such control exists in browser/src today (static search) — expected
 *  RED on current sources; the probe never assumes. */
async function copyButtonProbe(page) {
  return page.evaluate(() => {
    const buttons = [...document.querySelectorAll("button")];
    const names = buttons.map((b) => (b.getAttribute("aria-label") ?? b.textContent ?? "").trim());
    const idx = names.findIndex((n) => /copy/i.test(n) && /id/i.test(n));
    return {
      found: idx >= 0,
      name: idx >= 0 ? names[idx] : null,
      nearMatches: names.filter((n) => /copy|id/i.test(n)).slice(0, 8),
      index: idx,
    };
  });
}

async function clickClaimControl(page, action, { timeoutMs = 12000 } = {}) {
  // browser.mjs clickAction discipline: bounded enabled-wait synchronizing
  // with the §9.3 selection resolve, then a REAL click (never weakened).
  const button = page.locator(`[data-action="${action}"]`);
  await button.waitFor({ state: "visible", timeout: timeoutMs });
  await page.waitForFunction(
    (sel) => { const el = document.querySelector(sel); return !!el && !el.disabled; },
    `[data-action="${action}"]`, { timeout: timeoutMs });
  await button.click();
}

/** Open the real app in a page created DIRECTLY so the viewport is set
 *  BEFORE navigation (BrowserContext has NO setViewportSize — the page-level
 *  viewport must precede goto). Navigation mirrors m2.mjs openM2App exactly:
 *  progressive-region wait + the REAL list-view control (ensureListViewOpen)
 *  + published rows. */
async function openPageAt(context, server, viewport, { timeoutMs = 20000 } = {}) {
  const page = await context.newPage();
  await page.setViewportSize(viewport);
  await page.goto(`${server.origin}/dark-forest/`, { waitUntil: "domcontentloaded", timeout: timeoutMs });
  await page.waitForSelector("[data-region='progressive']", { timeout: timeoutMs });
  await ensureListViewOpen(page, { rowSelector: "[data-m2-id]", timeoutMs });
  await page.waitForFunction(
    () => document.querySelectorAll("[data-m2-id]").length > 0,
    undefined, { timeout: timeoutMs });
  return page;
}

// ---------------------------------------------------------------------------
// Main entry. Signature is the frozen registration contract (sibling
// parity):
//   runUsability({server, pg, browser, contexts, recorder, runDir, stub,
//                 producerToken, seed, repoRoot, assetRoot})
// -> { ok, ids, summary }; ALWAYS writes usability-summary.json under runDir.
// NEVER throws for case-level findings (fail-closed via recorded verdicts);
// only registration-contract faults and infrastructure faults propagate —
// after every id has been recorded fail-closed.
// ---------------------------------------------------------------------------
export async function runUsability({
  server, pg, browser, contexts, recorder, runDir,
  stub, producerToken, seed, repoRoot, assetRoot,
} = {}) {
  for (const [name, value] of Object.entries({ server, pg, browser, contexts, recorder, runDir })) {
    if (value == null) throw m7Err(`required parameter missing: ${name}`);
  }
  if (typeof runDir !== "string" || !runDir.length) throw m7Err("runDir must be a non-empty path");
  // producerToken/seed are NOT throws: a registration misconfiguration is a
  // recorded fail-closed verdict once the accumulator exists (see below) —
  // no abort ever escapes this module (the adaptive sibling tests must never
  // be blocked).
  // stub/repoRoot/assetRoot: accepted per the same-config-as-m6-real contract;
  // NO Canvas action happens in this case (fake external Canvas lifecycle is
  // owned by the registration executor).
  void stub; void repoRoot; void assetRoot;

  const startedAt = Date.now();
  const deadline = startedAt + SOFT_BUDGET_MS;
  const budgetLeft = () => Date.now() < deadline;

  // Per-id observation accumulator: many strong observations per id; the 8
  // LITERAL recorder.record calls below run ONCE at finalize (first verdict
  // wins in report.mjs Recorder).
  const facts = new Map(M7_USABILITY_EVIDENCE_IDS.map((id) => [id, { ok: true, details: [] }]));
  const note = (id, ok, detail, detailLimit = 300) => {
    const entry = facts.get(id);
    entry.ok = entry.ok && !!ok;
    entry.details.push(`${ok ? "OK" : "FAIL"} ${clip(detail, detailLimit)}`);
  };
  const noteAll = (ok, detail) => {
    for (const id of M7_USABILITY_EVIDENCE_IDS) note(id, ok, detail);
  };
  const shot = makeShots(runDir);
  const contextFacts = { seed, viewportDesktop: DESKTOP_VIEWPORT, viewportMobile: MOBILE_VIEWPORT };

  let anaPage = null;
  let benPage = null;
  // Shared phase state (declared at function scope: every phase consumes
  // these; a phase fault must never cascade into a TDZ/ReferenceError).
  let listToggle = null;
  let baselineShot = "not-attempted";
  let reopenOk = false;
  let claimOk = false;
  let claimFacts = {};
  // F18 (additive): the display-only long-owner seed facts (run-owned PG
  // only). Shape: { ok, targetNode, owner, sqlBefore, sqlAfter, returning }
  // on success, { fault } otherwise, null when never attempted.
  let f18Seed = null;

  const finalize = () => {
    // Fail-closed guard BEFORE any recorder call: an id that never gathered
    // a single observation (phase did not run / unreachable fact) is a
    // recorded FAIL — never a vacuous pass, never a skip.
    for (const id of M7_USABILITY_EVIDENCE_IDS) {
      const entry = facts.get(id);
      if (entry.details.length === 0) {
        entry.ok = false;
        entry.details.push("FAIL phase did not run — no observations recorded (fail-closed, never a skip)");
      }
    }
    const ids = {};
    let allOk = true;
    // EXACTLY 8 literal recorder.record calls — the frozen evidence ids.
    recorder.record("m7-list-height", facts.get("m7-list-height").ok,
      facts.get("m7-list-height").details.join(" | ").slice(0, 1600));
    recorder.record("m7-list-focus", facts.get("m7-list-focus").ok,
      facts.get("m7-list-focus").details.join(" | ").slice(0, 1600));
    recorder.record("m7-list-content", facts.get("m7-list-content").ok,
      facts.get("m7-list-content").details.join(" | ").slice(0, 1600));
    recorder.record("m7-inspector-sticky", facts.get("m7-inspector-sticky").ok,
      facts.get("m7-inspector-sticky").details.join(" | ").slice(0, 1600));
    recorder.record("m7-copy-id", facts.get("m7-copy-id").ok,
      facts.get("m7-copy-id").details.join(" | ").slice(0, 1600));
    recorder.record("m7-history-names", facts.get("m7-history-names").ok,
      facts.get("m7-history-names").details.join(" | ").slice(0, 1600));
    recorder.record("m7-toolbar", facts.get("m7-toolbar").ok,
      facts.get("m7-toolbar").details.join(" | ").slice(0, 1600));
    recorder.record("m7-mobile", facts.get("m7-mobile").ok,
      facts.get("m7-mobile").details.join(" | ").slice(0, 1600));
    for (const id of M7_USABILITY_EVIDENCE_IDS) {
      const entry = facts.get(id);
      ids[id] = { ok: entry.ok, details: entry.details };
      allOk = allOk && entry.ok;
    }
    const summary = {
      case: "m7-usability",
      ids,
      context: contextFacts,
      durationMs: Date.now() - startedAt,
    };
    // Best-effort artifact (verdicts live in the Recorder; a runDir fault
    // must never abort the case).
    try {
      fs.writeFileSync(path.join(runDir, "usability-summary.json"),
        JSON.stringify(summary, null, 2) + "\n");
    } catch { /* summary artifact is best-effort */ }
    return { ok: allOk, ids, summary };
  };

  // Registration-contract check AFTER the accumulator exists: a missing
  // producer token / invalid seed records EVERY id fail-closed and RETURNS
  // normally — never a throw, never an abort before the sibling tests.
  if (typeof producerToken !== "string" || producerToken.length === 0
      || !Number.isInteger(seed) || seed < 0) {
    noteAll(false, "registration-contract fault: bounded REAL ingest requires the in-memory " +
      "producer token (m6-real config) and a non-negative integer seed — no phase measured");
    return finalize();
  }

  // Fixture facts hoisted to function scope: every phase below consumes
  // them (the dynamic-import guard must never gate a phase on TDZ).
  let fixture = null;
  let selectedTitle = null;

  try {
    // --- P's REAL fixture (dynamic import: a pending module never gates
    // startup of any other case) + contract validation (m6real discipline).
    const fixtureMod = await import("../m6/real-fixture.mjs");
    if (typeof fixtureMod.buildRealFixture !== "function") {
      throw m7Err("e2e/m6/real-fixture.mjs must export buildRealFixture({seed})");
    }
    fixture = fixtureMod.buildRealFixture({ seed });
    for (const key of ["events", "selectedId", "conversationId", "frozenNowSeconds", "expected"]) {
      if (fixture[key] === undefined) throw m7Err(`fixture.${key} is missing (P contract)`);
    }
    const events = fixture.events;
    const nodeIds = [...new Set(events.map((e) => e.node))];
    for (const id of [...nodeIds, ...events.map((e) => e.id)]) safeId(id);
    if (!UUID_RE.test(fixture.conversationId)) {
      throw m7Err(`fixture.conversationId must be a raw uuid (P contract), got '${clip(fixture.conversationId, 40)}'`);
    }
    if (fixture.selectedId !== `canvas:${fixture.conversationId}`
        || !CANONICAL_CONVERSATION_RE.test(fixture.selectedId)) {
      throw m7Err("fixture.selectedId must equal 'canvas:' + conversationId (canonical)");
    }
    safeId(fixture.selectedId);
    const selectedExpect = fixture.expected?.perNode?.[fixture.selectedId];
    if (selectedExpect === undefined || typeof selectedExpect.born !== "number") {
      throw m7Err("fixture.expected.perNode[selectedId].born missing (P contract)");
    }
    selectedTitle = selectedExpect.title?.cardTitle;
    if (typeof selectedTitle !== "string" || selectedTitle.length === 0) {
      throw m7Err("fixture.expected.perNode[selectedId].title.cardTitle missing (P contract)");
    }

    // --- Bounded REAL producer ingest (m6real pattern): batches of <= 20,
    // every batch a genuine authenticated POST answered 204. A non-204 is a
    // prerequisite fault: EVERY id records fail-closed with the ingest
    // detail — never an abort, never a skip-as-pass.
    const batches = [];
    for (let i = 0; i < events.length; i += INGEST_BATCH_LIMIT) {
      batches.push(events.slice(i, i + INGEST_BATCH_LIMIT));
    }
    const statuses = [];
    for (const batch of batches) statuses.push(await postIngest(server, producerToken, batch));
    const ingestOk = statuses.length === batches.length
      && statuses.every((s) => s === 204)
      && batches.every((b) => b.length > 0 && b.length <= INGEST_BATCH_LIMIT);
    if (!ingestOk) {
      noteAll(false, `bounded ingest failed: events=${events.length} batches=${batches.length} ` +
        `statuses=${JSON.stringify(statuses.slice(0, 25))} — downstream phases not measured`);
      return finalize();
    }
    contextFacts.ingest = { events: events.length, batches: batches.length, allStatuses204: true };

    // --- F18 (additive): seed ONE synthetic DISPLAY-ONLY claim in the
    // run-owned PG for the fixture's previewEllipsisCanvas root — the
    // VALIDATED FULL canonical `canvas:<uuid>` node id (NEVER the selectedId
    // and never a stock/otherwise-tested target). Display-only: a plain SQL
    // UPDATE on conversations — no producer ownership, no fake browser
    // state, NO real auth change, no grant. Ana's REAL claim below targets
    // a DIFFERENT conversation, so this seed cannot touch it. BEFORE the
    // first usability browser opens. Exact SQL delta proof via
    // pg.conversationRow before/after + RETURNING.
    try {
      const previewNode = fixture.expected?.titleCases?.previewEllipsisCanvas?.node;
      const faults = [];
      if (typeof previewNode !== "string" || !CANONICAL_CONVERSATION_RE.test(previewNode)) {
        faults.push(`previewEllipsisCanvas.node is not a full canvas:<uuid> ('${clip(String(previewNode), 60)}')`);
      } else if (previewNode === fixture.selectedId) {
        faults.push("previewEllipsisCanvas.node must NOT be the selectedId target");
      }
      // EXACTLY 64 unbroken ASCII LETTERS/DIGITS — the MAXIMUM valid wire
      // length (M2Codec.scala:387/411, WireCodec.scala:393/444 and the
      // SessionStore actor cap all limit owner at 64; a 72-char value is
      // rejected before rows render). NO hyphens: a hyphen is a legitimate
      // line-break opportunity (UAs break after "-"), so a hyphenated token
      // would NOT truly exercise overflow-wrap:anywhere.
      const owner = ("m7f18longownersyntheticonlyactor0123456789abcdefghij"
        + "0123456789klmnopqrstuvwxyz0123456789").slice(0, 64);
      if (!/^[A-Za-z0-9]{64}$/.test(owner)) {
        faults.push("F18 owner literal is not 64 unbroken ASCII letters/digits");
      }
      if (faults.length === 0) {
        const conversationId = safeId(previewNode); // canvas:<uuid> — the SQL node id
        const before = await pg.conversationRow(conversationId);
        const returning = await pg.sqlRow(
          `UPDATE conversations SET owner_id='${owner}', claim_rev=1 ` +
          `WHERE conversation_id='${conversationId}' AND owner_id IS NULL AND claim_rev=0 ` +
          `RETURNING owner_id, claim_rev`);
        const after = await pg.conversationRow(conversationId);
        f18Seed = {
          ok: JSON.stringify(before) === JSON.stringify(["", "0"])
            && Array.isArray(returning) && returning[0] === owner && returning[1] === "1"
            && JSON.stringify(after) === JSON.stringify([owner, "1"]),
          targetNode: previewNode, owner, before, returning, after,
        };
        if (!f18Seed.ok) {
          f18Seed.fault = `seed delta not exact: before=${JSON.stringify(before)} ` +
            `returning=${JSON.stringify(returning)} after=${JSON.stringify(after)}`;
        }
      } else {
        f18Seed = { fault: faults.join("; ") };
      }
      contextFacts.f18Seed = {
        ok: f18Seed.ok === true, target: f18Seed.targetNode ?? null,
        fault: f18Seed.fault ?? null,
      };
    } catch (seedErr) {
      f18Seed = { fault: clip(errDetail(seedErr)) };
      contextFacts.f18Seed = { ok: false, fault: f18Seed.fault };
    }
  } catch (infraErr) {
    // NO abort ever escapes this module (the adaptive sibling tests must
    // never be blocked): every id records fail-closed and the run RETURNS
    // normally with the sanitized fault preserved in the summary.
    noteAll(false, `prerequisite/infrastructure fault: ${clip(infraErr?.message ?? infraErr)}`);
    return finalize();
  }

  try {
    // =======================================================================
    // Desktop session (ana) at 1280x720 — the REAL UI, REAL WebSocket.
    // =======================================================================
    const anaCtx = await makeContext(browser, server, "ana");
    contexts.push(anaCtx);
    // Clipboard permission for the ID-copy probe (REAL browser permission
    // grant on the synthetic run origin; fail-soft — a refused grant is
    // recorded, never assumed).
    try {
      await anaCtx.grantPermissions(["clipboard-read", "clipboard-write"], { origin: server.origin });
    } catch { /* recorded at the copy probe if the read fails */ }

    // Viewport BEFORE navigation: the page is created directly and set to
    // 1280x720 before goto (BrowserContext has NO setViewportSize).
    anaPage = await openPageAt(anaCtx, server, DESKTOP_VIEWPORT, { timeoutMs: 20000 });
    listToggle = anaPage.locator('button[data-action="list-view"]');

    // Full 70-row window after ingest (normalize through REAL controls if
    // the sibling phase left a filter active — never assume).
    let sum70 = await waitForSummary(anaPage, FULL_LIST_ROWS, 20000);
    if (!sum70.ok) {
      await normalizeFilters(anaPage);
      sum70 = await waitForSummary(anaPage, FULL_LIST_ROWS, 15000);
    }
    contextFacts.fullListRows = sum70.ok;
    if (!sum70.ok) {
      noteAll(false, `#filter-summary never reached ${FULL_LIST_ROWS} ` +
        `(observed ${await summaryCount(anaPage)} after normalization) — counts not authoritative`);
      return finalize();
    }

    // --- Baseline graph-view capture (REAL toggle: close the list, capture,
    // reopen) — the matched "baseline" half of the list pairs.
    try {
      if ((await listToggle.getAttribute("aria-pressed")) === "true") {
        await listToggle.click();
        await anaPage.waitForFunction(
          () => document.querySelector('button[data-action="list-view"]')?.getAttribute("aria-pressed") !== "true",
          undefined, { timeout: 8000 });
      }
      baselineShot = await shot(anaPage, "list-baseline-graph");
      await listToggle.click();
      await anaPage.waitForFunction(
        () => document.querySelector('button[data-action="list-view"]')?.getAttribute("aria-pressed") === "true",
        undefined, { timeout: 8000 });
      reopenOk = true;
    } catch (err) {
      contextFacts.listToggleFault = clip(errDetail(err));
    }

    // --- Prerequisite: REAL claim of the fixture's selectedId through the
    // REAL accessible list + REAL claim control (owner facts for the
    // inspector/mobile phases). The DELTA is authoritative (fresh fixture
    // conversation: free rev 0, no producer claims); absolute revs are
    // recorded but never required beyond pre+1 (stock claims may have
    // changed — this module never asserts stock state).
    const mounted = await traverseToRow(anaPage, fixture.selectedId);
    try {
      await anaPage.click(`[data-m2-id="${fixture.selectedId}"]`);
      await anaPage.waitForFunction(
        (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
        fixture.selectedId, { timeout: 10000 });
      const pre = await pg.conversationRow(fixture.selectedId);
      await clickClaimControl(anaPage, "claim");
      const expectedRev = String(Number(pre[1]) + 1);
      const badge = await boundedWait(async () => {
        const b = await badgeRead(anaPage, fixture.selectedId);
        return b?.owner === "ana" && b?.rev === expectedRev ? b : false;
      }, "owner ana + pre+1 rev visible on the row after the real claim", { timeoutMs: 15000 });
      const post = await pg.conversationRow(fixture.selectedId);
      claimOk = mounted.ok === true && pre[0] === ""
        && badge.ok === true && post[0] === "ana" && Number(post[1]) === Number(pre[1]) + 1;
      claimFacts = { pre, post, badge: badge.ok ? badge.value : badge, mounted };
    } catch (err) {
      claimFacts = { fault: clip(errDetail(err)) };
    }
    if (!claimOk) {
      note("m7-list-content", false, `claim prerequisite failed (${clip(JSON.stringify(claimFacts))}) — owner facts not measurable`);
      note("m7-inspector-sticky", false, `claim prerequisite failed (${clip(JSON.stringify(claimFacts))}) — owner identity not measurable`);
      note("m7-mobile", false, `claim prerequisite failed (${clip(JSON.stringify(claimFacts))}) — owner bounds not measurable`);
    }
    contextFacts.claim = { ok: claimOk, ...claimFacts };
  } catch (infraErr) {
    // NO abort ever escapes this module (the adaptive sibling tests must
    // never be blocked): every id records fail-closed and the run RETURNS
    // normally with the sanitized fault preserved in the summary.
    noteAll(false, `desktop/infrastructure fault: ${clip(infraErr?.message ?? infraErr)}`);
    return finalize();
  }

  // =======================================================================
  // Phase: m7-list-content (F5/F16 named tree + F11 title/outcome/owner/
  // aria-expanded discipline) — selectedId is selected after the claim.
  // =======================================================================
  try {
    if (!budgetLeft()) {
      note("m7-list-content", false, "soft budget exhausted — not measured (fail-closed, never a skip)");
    } else {
      const geom = await listGeometry(anaPage);
      const trees = geom.trees.filter((t) => t.onScreen);
      const namedTree = trees.some((t) => t.label.trim().length > 0 && t.rows > 0);
      const rowFacts = await boundedWait(async () => {
        const r = await anaPage.evaluate((id) => {
          const row = document.querySelector(`[data-m2-id="${id}"]`);
          if (!row) return null;
          return {
            role: row.getAttribute("role"),
            heading: row.querySelector(".card-heading")?.textContent?.trim() ?? null,
            status: row.querySelector(".m6-list-status")?.textContent?.trim() ?? null,
            ariaLabel: row.getAttribute("aria-label") ?? "",
            owner: row.querySelector("[data-claim-owner]")?.getAttribute("data-claim-owner") ?? null,
          };
        }, fixture.selectedId);
        return r && r.heading ? r : false;
      }, "selected row facts (heading/status/aria/owner)", { timeoutMs: 10000 });
      const rf = rowFacts.ok ? rowFacts.value : null;
      const headingOk = rf?.heading === selectedTitle;
      const statusOk = rf?.status === "Finished"; // r1 is finished — known fact
      const ariaOk = !!rf && rf.ariaLabel.includes(selectedTitle)
        && rf.ariaLabel.includes("Finished") && rf.ariaLabel.includes(fixture.selectedId);
      const roleOk = rf?.role === "treeitem";
      const ownerOk = claimOk && rf?.owner === "ana";
      const carriers = await ariaExpandedCarriers(anaPage);
      const unexpected = carriers.filter((c) => !c.legitimate);
      // F11: the initial root row AND its fold control must both report
      // aria-expanded="true" BEFORE any fold interaction.
      const rootInit = await anaPage.evaluate((id) => {
        const r = document.querySelector(`[data-m2-id="${id}"]`);
        const f = r ? r.querySelector("button.fold") : null;
        return {
          rowExp: r ? r.getAttribute("aria-expanded") : null,
          foldExp: f ? f.getAttribute("aria-expanded") : null,
        };
      }, fixture.selectedId);
      const rootInitOk = rootInit.rowExp === "true" && rootInit.foldExp === "true";
      // F11: EVERY mounted true branch verified with the REAL visible fold
      // toggle (flip closed + restore open) — r2 mounted root + session:r1-s3.
      const foldChecks = [];
      const trueBranches = carriers.filter((c) => c.role === "treeitem"
        && c.expanded === "true" && c.foldVisible === true && c.rowId !== null);
      for (const c of trueBranches) {
        const row = anaPage.locator(`[data-m2-id="${c.rowId}"]`);
        const fold = row.locator("button.fold");
        try {
          // Positive checks: treeitem + visible fold button must AGREE at
          // click time (never a hidden or mismatched carrier).
          const agree = await anaPage.evaluate((id) => {
            const r = document.querySelector(`[data-m2-id="${id}"]`);
            const f = r ? r.querySelector("button.fold") : null;
            return !!r && r.getAttribute("role") === "treeitem" && !!f
              && !!(f.offsetWidth || f.offsetHeight || f.getClientRects().length)
              && f.getAttribute("aria-expanded") === r.getAttribute("aria-expanded");
          }, c.rowId);
          if (!agree) {
            foldChecks.push({ rowId: c.rowId, flipped: false, restored: false,
              fault: "treeitem+fold disagree" });
            continue;
          }
          await fold.click();
          const flipped = await boundedWait(async () => {
            const v = await row.getAttribute("aria-expanded");
            return v === "false" ? v : false;
          }, `fold toggle closes branch ${c.rowId}`, { timeoutMs: 6000 });
          await fold.click();
          const restored = await boundedWait(async () => {
            const v = await row.getAttribute("aria-expanded");
            return v === "true" ? v : false;
          }, `fold toggle restores branch ${c.rowId}`, { timeoutMs: 6000 });
          foldChecks.push({ rowId: c.rowId, flipped: flipped.ok, restored: restored.ok });
        } catch (err) {
          foldChecks.push({ rowId: c.rowId, flipped: false, restored: false,
            fault: clip(errDetail(err), 80) });
        }
      }
      // BOTH mounted true branches tested (>= 2, every one covered).
      const foldOk = trueBranches.length >= 2
        && foldChecks.length === trueBranches.length
        && foldChecks.every((f) => f.flipped && f.restored);
      // F11 root confirmation: the ORIGINAL fixture root closes/reopens with
      // a live WS generation advance AND known direct children
      // disappearing/reappearing — never an optimistic toggle alone.
      // The root triple runs at a TALL viewport (1280x1000): at the 1280x720
      // F5 floor the ~7-row virtual window can NEVER mount r1's last direct
      // child simultaneously (first subtree = 8 rows incl. the nested pair).
      // The EXACT desktop viewport is restored in finally with the list
      // re-mounted before any later phase runs.
      // Automatic reflow baseline: geom was sampled at the EXACT desktop
      // 1280x720 before any interaction. Common scope: the finally gate
      // compares the restored mounted count against it.
      const initialMounted = geom.rows.length;
      const rootFold = { rowId: fixture.selectedId, diag: { initial720: rootInit } };
      try {
        // The product-side List viewport invalidation re-slices
        // automatically on resize — no nudges.
        rootFold.initialMounted = initialMounted;
        await anaPage.setViewportSize({ width: 1280, height: 1000 });
        const row = anaPage.locator(`[data-m2-id="${fixture.selectedId}"]`);
        const fold = row.locator("button.fold");
        // generation + phase live ONLY on [data-region="progressive"]
        // (ForestApp progressiveRegion) — never on .band-list.
        const stateOf = () => anaPage.evaluate((id) => {
          const r = document.querySelector(`[data-m2-id="${id}"]`);
          const f = r ? r.querySelector("button.fold") : null;
          const region = document.querySelector('[data-region="progressive"]');
          return {
            rowExpanded: r ? r.getAttribute("aria-expanded") : null,
            foldExpanded: f ? f.getAttribute("aria-expanded") : null,
            gen: region ? (region.getAttribute("data-generation") ?? "") : null,
            phase: region ? (region.getAttribute("data-phase") ?? "") : null,
            ids: [...document.querySelectorAll("[data-m2-id]")].map((e) => e.getAttribute("data-m2-id")),
          };
        }, fixture.selectedId);
        // The quick branch flip-pairs above can leave a PENDING generation:
        // settle on live phase + nonempty gen + the original fixture root
        // fully restored (known direct children mounted, row expanded "true")
        // — never accept a previous in-flight read.
        const knownChildren = (fixture.nodes ?? [])
          .filter((n) => n.parent === fixture.selectedId)
          .map((n) => n.id);
        rootFold.knownChildren = knownChildren.length;
        // Brief sanitized diagnostics: viewport, gen/phase, branch states,
        // mounted count + known-5 presence — recorded at every stage
        // INCLUDING failure.
        const snapshot = (known) => anaPage.evaluate(([id, k]) => {
          const r = document.querySelector(`[data-m2-id="${id}"]`);
          const f = r ? r.querySelector("button.fold") : null;
          const region = document.querySelector('[data-region="progressive"]');
          const ids = [...document.querySelectorAll("[data-m2-id]")].map((e) => e.getAttribute("data-m2-id"));
          return {
            vw: window.innerWidth, vh: window.innerHeight,
            gen: region ? (region.getAttribute("data-generation") ?? "") : null,
            phase: region ? (region.getAttribute("data-phase") ?? "") : null,
            rowExp: r ? r.getAttribute("aria-expanded") : null,
            foldExp: f ? f.getAttribute("aria-expanded") : null,
            mounted: ids.length,
            known: k.filter((cid) => ids.includes(cid)).length,
          };
        }, [fixture.selectedId, known]);
        // The quick branch flip-pairs above can leave a PENDING generation:
        // settle on live phase + nonempty gen + root row AND fold control
        // expanded + all known direct children mounted — never accept a
        // previous in-flight read.
        const settled0 = await boundedWait(async () => {
          const s = await stateOf();
          return s.phase === "live" && s.gen !== null && s.gen.length > 0
            && s.rowExpanded === "true" && s.foldExpanded === "true"
            && s.ids.length > initialMounted
            && knownChildren.length > 0
            && knownChildren.every((cid) => s.ids.includes(cid)) ? s.gen : false;
        }, "automatic 1280x1000 reflow: live gen + root restored + more mounted + five children", { timeoutMs: 10000 });
        rootFold.diag.settle = await snapshot(knownChildren);
        const gen0 = settled0.ok ? settled0.value : null;
        rootFold.gen0 = gen0;
        if (gen0 === null) {
          rootFold.fault = "root not restored / region not live before root fold";
        } else {
          await fold.click();
          const closed = await boundedWait(async () => {
            const s = await stateOf();
            return s.rowExpanded === "false" && s.foldExpanded === "false"
              && s.phase === "live" && s.gen !== null && s.gen.length > 0 && s.gen !== gen0
              && knownChildren.length > 0
              && knownChildren.every((cid) => !s.ids.includes(cid)) ? s.gen : false;
          }, "root fold closed: row+fold false, children gone, live gen advanced", { timeoutMs: 8000 });
          rootFold.diag.closed = await snapshot(knownChildren);
          rootFold.closedShot = closed.ok === true ? await shot(anaPage, "root-fold-closed") : null;
          const gen1 = closed.ok ? closed.value : null;
          await fold.click();
          const reopened = await boundedWait(async () => {
            const s = await stateOf();
            return s.rowExpanded === "true" && s.foldExpanded === "true"
              && s.phase === "live" && s.gen !== null && s.gen.length > 0 && s.gen !== gen1
              && knownChildren.length > 0
              && knownChildren.every((cid) => s.ids.includes(cid)) ? s.gen : false;
          }, "root fold reopened: row+fold true, children back, live gen advanced", { timeoutMs: 8000 });
          rootFold.diag.reopened = await snapshot(knownChildren);
          rootFold.reopenedShot = reopened.ok === true ? await shot(anaPage, "root-fold-reopened") : null;
          rootFold.closed = closed.ok === true;
          rootFold.reopened = reopened.ok === true;
          rootFold.gen = `${gen0}->${closed.ok ? closed.value : "?"}->${reopened.ok ? reopened.value : "?"}`;
        }
        rootFold.diag.last = await snapshot(knownChildren);
      } catch (err) {
        rootFold.fault = clip(errDetail(err), 80);
      } finally {
        // Restore the EXACT desktop viewport; the product-side invalidation
        // must re-slice automatically back to the initial mounted count.
        // DEMAND the bounded wait's real .ok — a false verdict is a fault.
        try {
          await anaPage.setViewportSize({
            width: DESKTOP_VIEWPORT.width, height: DESKTOP_VIEWPORT.height });
          const restoredWait = await boundedWait(async () => {
            const r = await anaPage.evaluate(([w, h]) => ({
              ok: window.innerWidth === w && window.innerHeight === h,
              ids: [...document.querySelectorAll("[data-m2-id]")].map((e) => e.getAttribute("data-m2-id")),
            }), [DESKTOP_VIEWPORT.width, DESKTOP_VIEWPORT.height]);
            return r.ok && r.ids.length === initialMounted ? r.ids.length : false;
          }, "exact 1280x720 restored + automatic re-slice to initial mounted count", { timeoutMs: 10000 });
          rootFold.restoredCount = restoredWait.ok === true ? restoredWait.value : null;
          if (restoredWait.ok !== true) {
            rootFold.restoreFault = clip(JSON.stringify(restoredWait.error ?? "restore wait not ok"), 80);
          }
        } catch (err) {
          rootFold.restoreFault = clip(errDetail(err), 80);
        }
      }
      // Fixture structural plan: R1 carries EXACTLY 5 direct children.
      const rootFoldOk = rootInitOk && foldOk && rootFold.closed === true
        && rootFold.reopened === true && rootFold.knownChildren === 5
        && rootFold.diag.settle?.vw === 1280 && rootFold.diag.settle?.vh === 1000
        && rootFold.restoreFault === undefined;
      note("m7-list-content",
        namedTree && headingOk && statusOk && ariaOk && roleOk && ownerOk
        && unexpected.length === 0 && foldOk && rootFoldOk,
        `rootFold=${JSON.stringify(rootFold)} ` +
        `namedTree=${namedTree} trees=${JSON.stringify(geom.trees)} row=${JSON.stringify(rf)} ` +
        `carriers=${carriers.length} unexpected=${JSON.stringify(unexpected)} ` +
        `foldChecks=${JSON.stringify(foldChecks)} ` +
        `shot=${await shot(anaPage, "list-content-after")}`, 2300);
    }
  } catch (err) {
    note("m7-list-content", false, `phase fault: ${clip(errDetail(err))}`);
  }

  // =======================================================================
  // Phase: m7-copy-id (F6/7/8/14 — ID copy button: name includes Copy AND
  // ID; the FULL canonical id lands on the clipboard). NO such control exists
  // in browser/src today (static search) — expected RED on current sources;
  // recorded fail-closed, never assumed.
  // =======================================================================
  try {
    if (!budgetLeft()) {
      note("m7-copy-id", false, "soft budget exhausted — not measured (fail-closed, never a skip)");
    } else {
      const probe = await copyButtonProbe(anaPage);
      if (!probe.found) {
        note("m7-copy-id", false,
          `no ID-copy control found (accessible name incl. Copy+ID) — r7 gap (no Copy/clipboard ` +
          `button anywhere in browser/src); nearMatches=${JSON.stringify(probe.nearMatches)} ` +
          `shot=${await shot(anaPage, "copy-id-after")}`);
      } else {
        await anaPage.locator("button").nth(probe.index).click();
        // F7 feedback: the polite live region must report the copy outcome.
        const copyStatus = await boundedWait(async () => {
          const t = (await anaPage.locator(".m6-copy-status").textContent().catch(() => "")).trim();
          return t.length > 0 ? t : false;
        }, "copy feedback live region appears", { timeoutMs: 4000 });
        const clipWait = await boundedWait(async () => {
          const text = await anaPage.evaluate(async () => {
            try { return await navigator.clipboard.readText(); }
            catch (e) { return `READ-ERR: ${clip(e?.message ?? e, 60)}`; }
          });
          return text === fixture.selectedId ? "MATCH" : false;
        }, "clipboard carries the FULL canonical id", { timeoutMs: 5000 });
        const rawClip = await anaPage.evaluate(async () => {
          try { return await navigator.clipboard.readText(); }
          catch (e) { return `READ-ERR: ${clip(e?.message ?? e, 60)}`; }
        }).catch(() => "unavailable");
        note("m7-copy-id", clipWait.ok === true && copyStatus.ok === true,
          `button='${clip(probe.name, 60)}' clipboard='${clip(String(rawClip), 80)}' ` +
          `copyStatus='${clip(copyStatus.ok ? copyStatus.value : copyStatus.error ?? "", 60)}' ` +
          `expected='${fixture.selectedId}' match=${clipWait.ok} shot=${await shot(anaPage, "copy-id-after")}`);
      }
    }
  } catch (err) {
    note("m7-copy-id", false, `phase fault: ${clip(errDetail(err))}`);
  }

  // =======================================================================
  // Phase: m7-history-names (F6/7/8/14 — detail names include action + time;
  // the exact "Run finished" outcome row for the finished selected run).
  // =======================================================================
  try {
    if (!budgetLeft()) {
      note("m7-history-names", false, "soft budget exhausted — not measured (fail-closed, never a skip)");
    } else {
      const rowsWait = await boundedWait(async () => {
        const n = await anaPage.locator("[data-history-row]").count();
        return n >= SELECTED_HISTORY_MIN_ROWS ? n : false;
      }, "history rows mount for the selected run", { timeoutMs: 15000 });
      const names = await anaPage.evaluate(() => {
        const rows = [...document.querySelectorAll("[data-history-row]")].map((r) => ({
          kind: r.getAttribute("data-history-row"),
          kindText: (r.querySelector(".history-row-kind")?.textContent ?? "").trim(),
          title: (r.querySelector(".history-row-title")?.textContent ?? "").trim(),
          time: (r.querySelector(".history-row-time")?.textContent ?? "").trim(),
          summary: (r.querySelector(".history-details-summary")?.getAttribute("aria-label") ?? "").trim(),
          hasDetails: !!r.querySelector(".history-details-summary"),
        }));
        const withDetails = rows.filter((r) => r.hasDetails);
        const actions = withDetails.map((r) => {
          const m = /Recorded details for (.+) at \d{1,2}:\d{2}/.exec(r.summary);
          return m ? m[1] : null;
        });
        return {
          count: rows.length,
          bad: rows.filter((r) => !r.title || !/\d{1,2}:\d{2}/.test(r.time) || !r.kindText).slice(0, 5),
          // F14: the 8 genuine disclosures (safe scalar pairs exist) must each
          // carry a distinct accessible action + own-row clock; rows without
          // pairs legitimately render NO details control (never invented).
          detailsCount: withDetails.length,
          badSummary: withDetails.filter((r, i) => !/Recorded details for .+ at \d{1,2}:\d{2}/.test(r.summary)
            || !r.summary.includes(r.title) || !r.summary.includes(r.time) || actions[i] === null).slice(0, 5),
          distinctActions: new Set(actions).size === withDetails.length,
          noDetailsKinds: rows.filter((r) => !r.hasDetails).map((r) => r.kind).slice(0, 5),
          hasRunFinished: rows.some((r) => r.title === "Run finished"),
        };
      });
      note("m7-history-names",
        rowsWait.ok === true && names.count >= SELECTED_HISTORY_MIN_ROWS
        && names.bad.length === 0 && names.detailsCount === HISTORY_DETAILS_ROWS
        && names.badSummary.length === 0 && names.distinctActions && names.hasRunFinished
        && JSON.stringify([...names.noDetailsKinds].sort()) === JSON.stringify(["create", "metadata"]),
        `rows=${names.count} bad=${JSON.stringify(names.bad)} details=${names.detailsCount}/${HISTORY_DETAILS_ROWS} ` +
        `badSummary=${JSON.stringify(names.badSummary)} distinctActions=${names.distinctActions} ` +
        `noDetailsKinds=${JSON.stringify(names.noDetailsKinds)} runFinished=${names.hasRunFinished} ` +
        `shot=${await shot(anaPage, "history-names-after")}`);
    }
  } catch (err) {
    note("m7-history-names", false, `phase fault: ${clip(errDetail(err))}`);
  }

  // =======================================================================
  // Phase: m7-list-height (F5/F16 geometry at 1280x720 — ZERO visible graph,
  // rows directly below the toolbar, 5+ fully visible). The frozen 320px
  // list-mode canvas keeps this RED on current sources (static review above).
  // =======================================================================
  try {
    if (!budgetLeft()) {
      note("m7-list-height", false, "soft budget exhausted — not measured (fail-closed, never a skip)");
    } else {
      const geom = await listGeometry(anaPage);
      const visibleCanvases = geom.canvases.filter((c) => c.onScreen);
      const zeroGraph = visibleCanvases.length === 0;
      const firstRow = geom.rows.length > 0
        ? geom.rows.reduce((a, b) => (a.top <= b.top ? a : b)) : null;
      const toolbarBottom = geom.toolbar ? geom.toolbar.bottom : null;
      const gap = firstRow && toolbarBottom !== null ? firstRow.top - toolbarBottom : null;
      const rowsBelow = gap !== null && gap >= -2 && gap <= ROWS_BELOW_TOOLBAR_GAP_MAX;
      const fullyVisible = geom.rows.filter((r) => r.fullyVisible).length;
      const enoughRows = fullyVisible >= MIN_FULLY_VISIBLE_ROWS;
      const viewportOk = geom.vw === DESKTOP_VIEWPORT.width && geom.vh === DESKTOP_VIEWPORT.height;
      note("m7-list-height", zeroGraph && rowsBelow && enoughRows && viewportOk && reopenOk,
        `viewport=${geom.vw}x${geom.vh} visibleCanvases=${JSON.stringify(visibleCanvases)} ` +
        `toolbarBottom=${toolbarBottom} firstRowTop=${firstRow ? firstRow.top : null} gap=${gap} ` +
        `fullyVisible=${fullyVisible}/${geom.rows.length} reopen=${reopenOk} ` +
        `baselineShot=${baselineShot} shot=${await shot(anaPage, "list-height-after")}`);
    }
  } catch (err) {
    note("m7-list-height", false, `phase fault: ${clip(errDetail(err))}`);
  }

  // =======================================================================
  // Phase: m7-list-focus (F5/F16 — toggle pressed, REAL focus/keyboard,
  // selection preserved across graph/List).
  // =======================================================================
  try {
    if (!budgetLeft()) {
      note("m7-list-focus", false, "soft budget exhausted — not measured (fail-closed, never a skip)");
    } else {
      const pressed0 = await listToggle.getAttribute("aria-pressed");
      // F15: REAL keyboard transfer — Tab from the list toggle reaches a row,
      // and the keyboard-focused row shows :focus-visible feedback.
      await listToggle.focus();
      let tabReach = null;
      for (let i = 0; i < 40 && tabReach === null; i += 1) {
        await anaPage.keyboard.press("Tab");
        tabReach = await focusedRowId(anaPage);
      }
      const tabFv = tabReach !== null ? await anaPage.evaluate(() => {
        const el = document.activeElement;
        const st = getComputedStyle(el);
        return { fv: el.matches(":focus-visible"), outlined: st.outlineStyle !== "none" };
      }) : null;
      // Actual keyboard-focus evidence when Tab reaches the row.
      const tabShot = tabReach !== null ? await shot(anaPage, "list-focus-tab") : null;
      const focusTransferOk = tabReach !== null && tabFv !== null
        && tabFv.fv === true && tabFv.outlined === true;
      const first = anaPage.locator("[data-m2-id]").first();
      await first.waitFor({ state: "attached", timeout: 10000 });
      await first.focus();
      const f0 = await focusedRowId(anaPage);
      const focusSeeded = f0 !== null;
      await anaPage.keyboard.press("ArrowDown");
      const moved = await boundedWait(async () => {
        const f = await focusedRowId(anaPage);
        return f && f !== f0 ? f : false;
      }, "ArrowDown moves focus to the next row", { timeoutMs: 5000 });
      await anaPage.keyboard.press("Home");
      const home = await boundedWait(async () => {
        const f = await focusedRowId(anaPage);
        return f === f0 ? f : false;
      }, "Home returns focus to the first row", { timeoutMs: 5000 });
      await anaPage.keyboard.press("Enter");
      const enterSel = await boundedWait(async () => {
        const f = await focusedRowId(anaPage);
        if (!f) return false;
        const sel = await rowAttr(anaPage, f, "data-selected");
        return sel === "true" ? f : false;
      }, "Enter selects the focused card", { timeoutMs: 5000 });
      // Selection preserved across graph/List: select selectedId, close the
      // list (graph mode), verify the selection + heading persist, reopen.
      const traverse = await traverseToRow(anaPage, fixture.selectedId);
      let keptInGraph = null;
      let keptAfterReopen = null;
      let headingKept = false;
      if (traverse.ok) {
        await anaPage.click(`[data-m2-id="${fixture.selectedId}"]`);
        await anaPage.waitForFunction(
          (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
          fixture.selectedId, { timeout: 10000 });
        await listToggle.click(); // close -> graph mode
        await anaPage.waitForFunction(
          () => document.querySelector('button[data-action="list-view"]')?.getAttribute("aria-pressed") !== "true",
          undefined, { timeout: 8000 });
        keptInGraph = await anaPage.evaluate((id) => {
          const row = document.querySelector(`[data-m2-id="${id}"]`);
          return {
            sel: row ? row.getAttribute("data-selected") : null,
            heading: (document.querySelector(".m6-run-heading")?.textContent ?? "").trim(),
          };
        }, fixture.selectedId);
        headingKept = keptInGraph.heading === selectedTitle;
        await listToggle.click(); // reopen
        await anaPage.waitForFunction(
          () => document.querySelector('button[data-action="list-view"]')?.getAttribute("aria-pressed") === "true",
          undefined, { timeout: 8000 });
        keptAfterReopen = await anaPage.evaluate((id) => {
          const row = document.querySelector(`[data-m2-id="${id}"]`);
          return {
            sel: row ? row.getAttribute("data-selected") === "true" : false,
            ariaSel: row ? row.getAttribute("aria-selected") === "true" : false,
          };
        }, fixture.selectedId);
      }
      const persistOk = traverse.ok && keptInGraph?.sel === "true" && headingKept
        && keptAfterReopen?.sel === true && keptAfterReopen?.ariaSel === true;
      note("m7-list-focus",
        pressed0 === "true" && focusTransferOk && focusSeeded && moved.ok === true && home.ok === true
        && enterSel.ok === true && persistOk,
        `pressed=${pressed0} tabReach=${tabReach} tabShot=${tabShot} focusVisible=${JSON.stringify(tabFv)} focus=${f0} arrowDown=${JSON.stringify(moved.ok ? moved.value : moved.error)} ` +
        `home=${JSON.stringify(home.ok ? home.value : home.error)} enter=${JSON.stringify(enterSel.ok ? enterSel.value : enterSel.error)} ` +
        `persist=${persistOk} keptInGraph=${JSON.stringify(keptInGraph)} headingKept=${headingKept} ` +
        `keptAfterReopen=${JSON.stringify(keptAfterReopen)} shot=${await shot(anaPage, "list-focus-after")}`);
    }
  } catch (err) {
    note("m7-list-focus", false, `phase fault: ${clip(errDetail(err))}`);
  }

  // =======================================================================
  // Phase: m7-inspector-sticky (F6/7/8/14 — producer title, human outcome +
  // owner identity, History sticky visible identity, summary scroll reset on
  // a different selection, sensible date at a 280-307px inspector width).
  // No sticky rule exists for .m6-history-heading today (static review) —
  // expected RED on the sticky clause; every clause is measured, none
  // assumed.
  // =======================================================================
  try {
    if (!budgetLeft()) {
      note("m7-inspector-sticky", false, "soft budget exhausted — not measured (fail-closed, never a skip)");
    } else {
      // Ensure selectedId is selected (the focus phase may have moved it).
      const selNow = await selectedIdOf(anaPage);
      if (selNow !== fixture.selectedId) {
        const tr = await traverseToRow(anaPage, fixture.selectedId);
        if (!tr.ok) throw m7Err(`selectedId never mounted: ${tr.error}`);
        await anaPage.click(`[data-m2-id="${fixture.selectedId}"]`);
        await anaPage.waitForFunction(
          (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
          fixture.selectedId, { timeout: 10000 });
      }
      const stickyBaselineShot = await shot(anaPage, "inspector-sticky-baseline");
      const head = await boundedWait(async () => {
        const r = await anaPage.evaluate(() => {
          const chip = document.querySelector(".m6-status-line [data-state]");
          return {
            heading: (document.querySelector(".m6-run-heading")?.textContent ?? "").trim(),
            chipState: chip ? chip.getAttribute("data-state") : null,
            chipText: (chip?.textContent ?? "").trim(),
            identity: (document.querySelector(".m6-identity")?.textContent ?? "").trim(),
          };
        });
        return r && r.heading ? r : false;
      }, "inspector heading/chip/identity", { timeoutMs: 10000 });
      const hf = head.ok ? head.value : null;
      const titleOk = hf?.heading === selectedTitle;
      const chipOk = hf?.chipState === "finished" && hf?.chipText === "Finished";
      const ownerOk = claimOk && (hf?.identity ?? "").includes("owned by ana");
      // History sticky visible identity: the PINNED identity bar is the
      // sticky surface ([data-m6-history-identity]); it must REMAIN visible
      // inside the column viewport after a wheel scroll.
      await wheelScroll(anaPage, ".m6-inspector-col", 1500);
      const sticky = await anaPage.evaluate(() => {
        const h = document.querySelector('[data-m6-history-identity="true"]');
        const col = document.querySelector(".m6-inspector-col");
        if (!h || !col) return null;
        const hr = h.getBoundingClientRect();
        const cr = col.getBoundingClientRect();
        return {
          visibleInCol: hr.height > 0 && hr.bottom > cr.top + 1 && hr.top < cr.bottom - 1,
          scrolled: col.scrollTop > 0 || col.scrollHeight > col.clientHeight + 1,
          scrollTop: Math.round(col.scrollTop),
        };
      });
      // This fixture's inspector OVERFLOWS: require an ACTUAL nonzero
      // scrolled sample AND the sticky identity visible in the column.
      const historyStickyOk = sticky !== null && sticky.scrollTop > 0
        && sticky.visibleInCol;
      // Deep sticky evidence BEFORE leaving the scrolled state.
      const stickyDeepShot = await shot(anaPage, "inspector-sticky-deep");
      // F6 same-target preservation: REAL refresh with the button already in
      // view (never Playwright autoscroll) — wheel back up to a NONZERO scroll
      // where it stays visible; capture-phase sampling records the column
      // scroll AT the click; exact comparison after the response settles.
      const refreshSel = anaPage.locator('button[data-action="refresh-selection"]');
      const refreshState = () => anaPage.evaluate(() => {
        const b = document.querySelector('button[data-action="refresh-selection"]');
        const col = document.querySelector(".m6-inspector-col");
        if (!b || !col) return null;
        const br = b.getBoundingClientRect(), cr = col.getBoundingClientRect();
        return {
          enabled: !b.disabled,
          inView: br.top >= cr.top - 1 && br.bottom <= cr.bottom + 1 && br.height > 0,
          scrollTop: Math.round(col.scrollTop),
        };
      });
      let rs = await refreshState();
      for (let i = 0; i < 12 && rs !== null && (!rs.inView || rs.scrollTop <= 0); i += 1) {
        await wheelScroll(anaPage, ".m6-inspector-col",
          rs.inView && rs.scrollTop <= 0 ? 200 : -300);
        rs = await refreshState();
      }
      let sameTargetOk = true;
      let sameTargetDetail = "not exercised";
      if (rs === null || !rs.enabled || !rs.inView || rs.scrollTop <= 0) {
        sameTargetOk = false;
        sameTargetDetail = `refresh unusable: ${JSON.stringify(rs)}`;
      } else {
        const clickSamples = [];
        const onConsole = (msg) => {
          const t = msg.text();
          if (t.startsWith("M7SCROLL@CLICK:")) {
            clickSamples.push(Number(t.slice("M7SCROLL@CLICK:".length)));
          }
        };
        anaPage.on("console", onConsole);
        // Observation-only capture listener: reads the column scroll at the
        // click instant; never writes state.
        await anaPage.evaluate(() => {
          const col = document.querySelector(".m6-inspector-col");
          document.addEventListener("click", () => {
            console.log(`M7SCROLL@CLICK:${Math.round(col ? col.scrollTop : -1)}`);
          }, { capture: true, once: true });
        });
        await refreshSel.click();
        const settled = await boundedWait(async () => {
          await anaPage.waitForTimeout(400);
          const a = await anaPage.evaluate(
            () => Math.round(document.querySelector(".m6-inspector-col")?.scrollTop ?? -1));
          await anaPage.waitForTimeout(250);
          const b = await anaPage.evaluate(
            () => Math.round(document.querySelector(".m6-inspector-col")?.scrollTop ?? -1));
          return a === b && a >= 0 ? a : false;
        }, "scroll stable after same-target refresh response", { timeoutMs: 6000 });
        anaPage.off("console", onConsole);
        const atClick = clickSamples.length > 0 ? clickSamples[clickSamples.length - 1] : null;
        // atClick must equal the wheel scroll AND be > 0; afterResponse identical.
        sameTargetOk = settled.ok === true && atClick !== null && atClick > 0
          && atClick === rs.scrollTop && settled.value === atClick;
        sameTargetDetail = `wheelScroll=${rs.scrollTop} atClick=${atClick} ` +
          `afterResponse=${settled.ok ? settled.value : JSON.stringify(settled.error)} match=${sameTargetOk}`;
      }
      // Summary scroll resets on a DIFFERENT selection: a real row whose id
      // differs from the current selection, reset near top (>= 0 and <= 2px).
      // Never accepted: missing column (-1) or nothing exercised.
      const preReset = await wheelScroll(anaPage, ".m6-inspector-col", 1500);
      let resetOk = true;
      let resetDetail = "not exercised";
      if (!preReset || preReset.scrollTop <= 0) {
        resetOk = false;
        resetDetail = "column never scrolled — nothing exercised";
      } else {
        // The scoped helper must see the REAL selected row, and it must BE
        // the fixture selection; the switch target must be a DIFFERENT row
        // that actually becomes the selected row — before any reset proof.
        const currentSel = await selectedIdOf(anaPage);
        if (currentSel === null || currentSel !== fixture.selectedId) {
          resetOk = false;
          resetDetail = `current selection is not the fixture root (scoped read: ${currentSel})`;
        } else {
          const rows = anaPage.locator("[data-m2-id]");
          const n = await rows.count();
          let otherId = null;
          for (let i = 0; i < n && otherId === null; i += 1) {
            const id = await rows.nth(i).getAttribute("data-m2-id");
            if (id !== null && id !== fixture.selectedId) otherId = id;
          }
          if (otherId === null) {
            resetOk = false;
            resetDetail = "no mounted row with a different id";
          } else {
            await anaPage.locator(`[data-m2-id="${otherId}"]`).click();
            const selWait = await boundedWait(async () => {
              const sel = await selectedIdOf(anaPage);
              return sel === otherId ? sel : false;
            }, "the different row is the selected row", { timeoutMs: 8000 });
            if (selWait.ok !== true) {
              resetOk = false;
              resetDetail = `selection never moved to ${otherId}: ${JSON.stringify(selWait.error)}`;
            } else {
              const postReset = await boundedWait(async () => {
                const st = await anaPage.evaluate(
                  () => document.querySelector(".m6-inspector-col")?.scrollTop ?? -1);
                return st >= 0 && st <= 2 ? st : false;
              }, "inspector scroll resets near top on a different selection", { timeoutMs: 5000 });
              resetOk = postReset.ok === true;
              resetDetail = `other=${otherId} ${JSON.stringify(postReset.ok ? postReset.value : postReset.error)}`;
            }
          }
        }
      }
      // Sensible date at a 280-307px inspector width (REAL issue 3 year fix:
      // no 58953-class years; local day/clock present).
      let width = Number(await anaPage.getAttribute("#m6-resize-details", "aria-valuenow"));
      let presses = 0;
      while (Number.isFinite(width) && width > INSPECTOR_WIDTH_BAND.max && presses < 8 && budgetLeft()) {
        await anaPage.locator("#m6-resize-details").focus();
        await anaPage.keyboard.press("ArrowRight");
        presses += 1;
        await anaPage.waitForTimeout(100);
        width = Number(await anaPage.getAttribute("#m6-resize-details", "aria-valuenow"));
      }
      const widthOk = Number.isFinite(width)
        && width >= INSPECTOR_WIDTH_BAND.min && width <= INSPECTOR_WIDTH_BAND.max;
      const timingPairs = await anaPage.evaluate(() =>
        [...document.querySelectorAll(".m6-run-timing dt")].map((dt) => ({
          label: (dt.textContent ?? "").trim(),
          value: (dt.nextElementSibling?.textContent ?? "").trim(),
        })));
      const firstReported = timingPairs.find((p) => p.label === "First reported");
      const allTiming = timingPairs.map((p) => p.value).join(" ");
      const years = (allTiming.match(/\d{4}/g) ?? []).map(Number);
      const dateOk = widthOk
        && firstReported !== undefined && firstReported.value !== "Unavailable"
        && firstReported.value.length > 5
        && years.length > 0 && years.every((y) => y >= 2000 && y <= 2100)
        && /\d{1,2}:\d{2}:\d{2}/.test(allTiming);
      note("m7-inspector-sticky",
        titleOk && chipOk && ownerOk && historyStickyOk && sameTargetOk && resetOk && dateOk,
        `title=${titleOk}('${clip(hf ? hf.heading : null, 60)}') chip=${chipOk} owner=${ownerOk}('${clip(hf ? hf.identity : null, 80)}') ` +
        `sticky=${JSON.stringify(sticky)} sameTarget=${sameTargetDetail} reset=${resetDetail} width=${width} presses=${presses} ` +
        `years=${JSON.stringify(years)} firstReported='${clip(firstReported ? firstReported.value : null, 60)}' ` +
        `shots=${stickyBaselineShot}/${stickyDeepShot}/${await shot(anaPage, "inspector-sticky-after")}`, 1600);
    }
  } catch (err) {
    note("m7-inspector-sticky", false, `phase fault: ${clip(errDetail(err))}`);
  }

  // =======================================================================
  // Phase: m7-toolbar (F9/10/12/15 — help disclosure, scoped Failed count
  // (authoritative: 2), search label unclipped at 1280, filter grouping +
  // Clear). Ends with state restored (failed-only OFF, dialog closed,
  // search empty, full 70-row window).
  // =======================================================================
  try {
    if (!budgetLeft()) {
      note("m7-toolbar", false, "soft budget exhausted — not measured (fail-closed, never a skip)");
    } else {
      const baseShot = await shot(anaPage, "toolbar-baseline");
      // Help disclosure (native <details>; REAL click open + close).
      const helpSummary = anaPage.locator(".m6-forest-help-summary");
      await helpSummary.click();
      const helpOpen = await boundedWait(async () => {
        const r = await anaPage.evaluate(() => {
          const d = document.querySelector(".m6-forest-help");
          const content = document.querySelector(".m6-help-content");
          if (!d || !content) return null;
          const cr = content.getBoundingClientRect();
          return {
            open: d.hasAttribute("open"),
            visible: cr.width > 0 && cr.height > 0,
            text: (content.textContent ?? "").trim().length,
            full: content.textContent ?? "",
          };
        });
        return r && r.open && r.visible && r.text >= 100 ? r : false;
      }, "forest help opens with visible guidance", { timeoutMs: 5000 });
      // F9 truth: the guidance must name every real interaction.
      const helpFull = helpOpen.ok ? (helpOpen.value.full ?? "") : "";
      const helpMissing = HELP_PHRASES.filter((p) => !helpFull.includes(p));
      await helpSummary.click();
      const helpClosed = await boundedWait(async () => {
        const open = await anaPage.evaluate(
          () => document.querySelector(".m6-forest-help")?.hasAttribute("open") ?? null);
        return open === false ? true : false;
      }, "forest help closes", { timeoutMs: 5000 });
      // Scoped Failed count (authoritative derivation in the header: 1
      // fixture failed root + 1 stock failed row = 2).
      // F10: the loaded-window failed count BEFORE any filter — badge = 2.
      const failedBadgePre = await boundedWait(async () => {
        const t = (await anaPage
          .locator('button[data-action="failed-only"] .m4-failed-count').textContent()).trim();
        return t === String(FAILED_SCOPED_ROWS) ? t : false;
      }, "failed badge shows the loaded count before filtering", { timeoutMs: 10000 });
      const failedToggle = anaPage.locator('button[data-action="failed-only"]');
      await failedToggle.click();
      const failedPressed = await boundedWait(async () =>
        (await failedToggle.getAttribute("aria-pressed")) === "true",
        "failed-only toggle pressed", { timeoutMs: 5000 });
      const scoped = await waitForSummary(anaPage, FAILED_SCOPED_ROWS, 12000);
      const mountedAllFailed = await boundedWait(async () => {
        const statuses = await anaPage.evaluate(() =>
          [...document.querySelectorAll("[data-m2-id] .m6-list-status")].map((el) => (el.textContent ?? "").trim()));
        return statuses.length > 0 && statuses.every((s) => s === "Failed") ? statuses.length : false;
      }, "every mounted row shows the human Failed outcome", { timeoutMs: 8000 });
      // Badge verified while the filter is active (loaded window = the 2 failed).
      const badgeScoped = await boundedWait(async () => {
        const t = (await anaPage
          .locator('button[data-action="failed-only"] .m4-failed-count').textContent()).trim();
        return t === String(FAILED_SCOPED_ROWS) ? t : false;
      }, "failed badge verified with the filter active", { timeoutMs: 5000 });
      await failedToggle.click(); // restore
      const restored = await waitForSummary(anaPage, FULL_LIST_ROWS, 12000);
      // Badge verified after restore (loaded window back to the full 70).
      const badgeRestored = await boundedWait(async () => {
        const t = (await anaPage
          .locator('button[data-action="failed-only"] .m4-failed-count').textContent()).trim();
        return t === String(FAILED_SCOPED_ROWS) ? t : false;
      }, "failed badge verified after restore", { timeoutMs: 5000 });
      // Search label unclipped at 1280 + Clear empties the search.
      const search = await anaPage.evaluate(() => {
        const label = document.querySelector(".m4-search-label");
        const input = document.querySelector("#run-search");
        if (!label || !input) return null;
        const lr = label.getBoundingClientRect();
        const ir = input.getBoundingClientRect();
        const st = getComputedStyle(label);
        return {
          labelText: (label.textContent ?? "").trim(),
          labelRight: Math.round(lr.right),
          labelClipped: label.scrollWidth > label.clientWidth + 1,
          withinViewport: lr.right <= window.innerWidth + 1 && lr.left >= -1
            && st.visibility !== "hidden" && st.display !== "none",
          inputWidth: Math.round(ir.width),
          inputVisible: ir.width > 0 && ir.height > 0,
        };
      });
      // F12/F15: the global "/" shortcut really focuses the search field.
      await anaPage.evaluate(() => document.activeElement?.blur?.());
      await anaPage.keyboard.press("/");
      const slashFocus = await boundedWait(async () => {
        const id = await anaPage.evaluate(() => document.activeElement?.id ?? null);
        return id === "run-search" ? id : false;
      }, '"/" focuses the search field', { timeoutMs: 3000 });
      await anaPage.fill("#run-search", "oak");
      const clearBtn = anaPage.locator("#clear-search");
      const clearVisible = await boundedWait(async () =>
        (await clearBtn.isVisible()) ? true : false, "Clear appears with a query", { timeoutMs: 5000 });
      await clearBtn.click();
      const cleared = await boundedWait(async () => {
        const v = await anaPage.inputValue("#run-search");
        const stillVisible = await clearBtn.isVisible().catch(() => false);
        return v === "" && !stillVisible ? true : false;
      }, "Clear empties the search and hides itself", { timeoutMs: 5000 });
      // F15: Clear must return REAL keyboard focus to the search field.
      const clearFocus = await boundedWait(async () => {
        const id = await anaPage.evaluate(() => document.activeElement?.id ?? null);
        return id === "run-search" ? id : false;
      }, "Clear returns real focus to #run-search", { timeoutMs: 3000 });
      // Grouping + Show all clear (filter dialog; REAL controls).
      const filtersToggle = anaPage.locator('button[data-action="filters"]');
      if ((await filtersToggle.getAttribute("aria-expanded")) !== "true") await filtersToggle.click();
      const dialogOpen = await boundedWait(async () => {
        const r = await anaPage.evaluate(() => {
          const d = document.querySelector("#m6-filter-dialog");
          const btn = document.querySelector('button[data-action="filters"]');
          return {
            open: !!d && (d.open || d.hasAttribute("open")),
            expanded: btn ? btn.getAttribute("aria-expanded") : null,
          };
        });
        return r.open && r.expanded === "true" ? r : false;
      }, "filter dialog opens (aria-expanded true)", { timeoutMs: 8000 });
      const groups = await anaPage.evaluate(() => {
        const gs = [...document.querySelectorAll("#m6-filters .m6-filter-group")].map((g) => ({
          title: (g.querySelector(".m6-filter-group-title")?.textContent ?? "").trim(),
          controls: g.querySelectorAll("[data-filter], input, select, button").length,
        }));
        return {
          count: gs.length,
          titled: gs.filter((g) => g.title.length > 0).length,
          emptyTitles: gs.filter((g) => g.title.length === 0).length,
        };
      });
      const groupedOk = groups.count >= 3 && groups.titled >= 3 && groups.emptyTitles === 0;
      const finishedChip = '[data-filter="outcome-filter"][data-value="finished"]';
      await anaPage.click(finishedChip);
      const hiddenCount = await waitForSummary(anaPage, FINISHED_HIDDEN_ROWS, 12000);
      await anaPage.click('[data-action="show-all-filters"]');
      const afterShowAll = await waitForSummary(anaPage, FULL_LIST_ROWS, 12000);
      const chipRestored = await boundedWait(async () =>
        (await anaPage.getAttribute(finishedChip, "aria-checked")) === "true",
        "finished chip re-checked by Show all", { timeoutMs: 5000 });
      await anaPage.click(".m6-filter-done");
      const dialogClosed = await boundedWait(async () => {
        const r = await anaPage.evaluate(() => {
          const d = document.querySelector("#m6-filter-dialog");
          const btn = document.querySelector('button[data-action="filters"]');
          return {
            open: !!d && (d.open || d.hasAttribute("open")),
            expanded: btn ? btn.getAttribute("aria-expanded") : null,
          };
        });
        return !r.open && r.expanded === "false" ? true : false;
      }, "Done closes the dialog (aria-expanded false)", { timeoutMs: 8000 });
      const afterShot = await shot(anaPage, "toolbar-after");
      const ok = helpOpen.ok === true && helpClosed.ok === true && helpMissing.length === 0
        && failedBadgePre.ok === true && badgeScoped.ok === true
        && failedPressed.ok === true && scoped.ok === true && mountedAllFailed.ok === true
        && restored.ok === true && badgeRestored.ok === true
        && search !== null && search.labelText.length > 0 && search.labelClipped === false
        && search.withinViewport === true && search.inputVisible === true && search.inputWidth > 100
        && slashFocus.ok === true
        && clearVisible.ok === true && cleared.ok === true && clearFocus.ok === true
        && dialogOpen.ok === true && groupedOk
        && hiddenCount.ok === true && afterShowAll.ok === true && chipRestored.ok === true
        && dialogClosed.ok === true;
      note("m7-toolbar", ok,
        `help=${helpOpen.ok}/${helpClosed.ok} helpMissing=${JSON.stringify(helpMissing)} ` +
        `badge=${failedBadgePre.ok ? failedBadgePre.value : JSON.stringify(failedBadgePre.error ?? null)}` +
        `/${badgeScoped.ok ? badgeScoped.value : JSON.stringify(badgeScoped.error ?? null)}` +
        `/${badgeRestored.ok ? badgeRestored.value : JSON.stringify(badgeRestored.error ?? null)} ` +
        `failedScoped=${scoped.ok ? scoped.value : scoped.error} ` +
        `mountedFailed=${mountedAllFailed.ok ? mountedAllFailed.value : mountedAllFailed.error} ` +
        `restored=${restored.ok} search=${JSON.stringify(search)} slash=${slashFocus.ok} clear=${clearVisible.ok}/${cleared.ok}/${clearFocus.ok} ` +
        `groups=${JSON.stringify(groups)} hidden32=${hiddenCount.ok} showAll=${afterShowAll.ok} ` +
        `chip=${chipRestored.ok} dialog=${dialogOpen.ok}/${dialogClosed.ok} shots=${baseShot}/${afterShot}`, 1600);
    }
  } catch (err) {
    note("m7-toolbar", false, `phase fault: ${clip(errDetail(err))}`);
  }

  // =======================================================================
  // Phase: m7-mobile (F17/18 at 390x844 — graph + List top before y350, no
  // idle inspector, owner bounds). The 320px list-mode canvas keeps the
  // List-top clause RED on current sources; measured, never assumed.
  // =======================================================================
  try {
    if (!budgetLeft()) {
      note("m7-mobile", false, "soft budget exhausted — not measured (fail-closed, never a skip)");
    } else {
      const benCtx = await makeContext(browser, server, "ben");
      contexts.push(benCtx);
      // Viewport BEFORE navigation: 390x844 page created directly (desktop
      // context viewport must never leak into the mobile phase).
      benPage = await openPageAt(benCtx, server, MOBILE_VIEWPORT, { timeoutMs: 20000 });
      // No idle inspector: BEFORE any selection the inspector column must
      // carry no visible layout space.
      const idle = await benPage.evaluate(() => {
        const el = document.querySelector(".m6-inspector-col");
        if (!el) return { present: false };
        const r = el.getBoundingClientRect();
        const st = getComputedStyle(el);
        return {
          present: true,
          visible: r.width > 0 && r.height > 0 && st.display !== "none" && st.visibility !== "hidden",
          height: Math.round(r.height),
          top: Math.round(r.top),
        };
      });
      const idleOk = !idle.present || !idle.visible || idle.height === 0;
      // Graph + List top before y350 — the canvas is measured in GRAPH mode
      // (list mode hides it by accepted F5 design) via the REAL toggle.
      const mobileListToggle = benPage.locator('button[data-action="list-view"]');
      const mobileListOpen = async () =>
        (await mobileListToggle.getAttribute("aria-pressed")) === "true";
      if (await mobileListOpen()) {
        await mobileListToggle.click();
        await boundedWait(async () => (await mobileListOpen()) === false ? true : false,
          "list closed for graph-mode canvas measurement", { timeoutMs: 8000 });
      }
      const graphGeo = await listGeometry(benPage);
      const canvas = graphGeo.canvases.find((c) => c.onScreen) ?? null;
      const canvasTopOk = canvas !== null && canvas.top < MOBILE_TOP_LIMIT;
      if (!(await mobileListOpen())) {
        await mobileListToggle.click();
        await boundedWait(async () => (await mobileListOpen()) === true ? true : false,
          "list reopened for row measurement", { timeoutMs: 8000 });
      }
      const geo = await listGeometry(benPage);
      const firstRow = geo.rows.length > 0
        ? geo.rows.reduce((a, b) => (a.top <= b.top ? a : b)) : null;
      const listTopOk = firstRow !== null && firstRow.top < MOBILE_TOP_LIMIT;
      const mobileBaselineShot = await shot(benPage, "mobile-baseline");
      // Owner bounds: REAL traversal + click on the fixture row, then the
      // owner badge/identity must stay inside the 390px horizontal bounds.
      let boundsOk = false;
      let boundsDetail = "not-measured";
      const tr = await traverseToRow(benPage, fixture.selectedId);
      if (tr.ok && claimOk) {
        await benPage.click(`[data-m2-id="${fixture.selectedId}"]`);
        await benPage.waitForFunction(
          (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
          fixture.selectedId, { timeout: 10000 });
        const bounds = await boundedWait(async () => {
          const b = await benPage.evaluate((id) => {
            const row = document.querySelector(`[data-m2-id="${id}"]`);
            const owner = row ? row.querySelector("[data-claim-owner]") : null;
            const identity = document.querySelector(".m6-identity");
            const rect = (el) => {
              if (!el) return null;
              const r = el.getBoundingClientRect();
              return { left: Math.round(r.left), right: Math.round(r.right), top: Math.round(r.top) };
            };
            return {
              vw: window.innerWidth,
              scrollWidth: document.documentElement.scrollWidth,
              ownerText: owner ? owner.getAttribute("data-claim-owner") : null,
              ownerRect: rect(owner),
              identityText: (identity?.textContent ?? "").trim(),
              identityRect: rect(identity),
            };
          }, fixture.selectedId);
          return b && b.ownerText ? b : false;
        }, "owner facts on the mobile row", { timeoutMs: 10000 });
        const bv = bounds.ok ? bounds.value : null;
        const inBounds = (r) => !!r && r.left >= -1 && r.right <= (bv ? bv.vw : MOBILE_VIEWPORT.width) + 1;
        boundsOk = !!bv && bv.ownerText === "ana" && inBounds(bv.ownerRect)
          && bv.identityText.includes("owned by ana") && inBounds(bv.identityRect)
          && bv.scrollWidth <= bv.vw + 2;
        boundsDetail = JSON.stringify(bounds.ok ? bounds.value : bounds.error);
      } else {
        boundsDetail = `traverse=${tr.ok ? "ok" : tr.error} claimOk=${claimOk}`;
      }
      const afterShot = await shot(benPage, "mobile-after");
      // --- F18 (additive): authentic long-owner WRAP proof on the SEEDED
      // display-only claim — the REAL 390x844 Ben List keyboard traversal to
      // the OTHER fixture root (70-row list), REAL click, then: the frozen
      // inspector shape with the EXACT COMPLETE owner, the text-node Range
      // wrap measurement (>= 2 actual client-rect lines, in-pane, no
      // horizontal clip), the compact row badge (exact data-claim-owner +
      // contained container with the CSS deliberate ellipsis), document
      // bounds, connection and teammate-action facts, plus REAL viewport
      // screenshots (inspector scrolled into view, then the List).
      let f18Ok = false;
      let f18Detail = "not-measured";
      if (f18Seed && f18Seed.ok === true) {
        try {
          const target = f18Seed.targetNode; // canvas:<uuid> — validated above
          const sqlBeforeClick = await pg.conversationRow(target);
          let trF18 = await traverseToRow(benPage, target, { maxSteps: 20 });
          let traversal = { steps: trF18.steps ?? null, extended: false };
          if (!trF18.ok) {
            // Not mounted within the first 20 focus steps: continue within
            // the <=70 FULL-list traversal bound (FULL_LIST_ROWS = 70).
            trF18 = await traverseToRow(benPage, target, { maxSteps: FULL_LIST_ROWS });
            traversal = { steps: trF18.steps ?? null, extended: true };
          }
          if (!trF18.ok) {
            throw new Error(`traverse to ${clip(target, 60)} failed: ${trF18.error}`);
          }
          await benPage.click(`[data-m2-id="${target}"]`);
          await benPage.waitForFunction(
            (id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
            target, { timeout: 10000 });
          const sqlAfterClick = await pg.conversationRow(target);
          const probe = { owner: f18Seed.owner, target };
          const factsF18 = await boundedWait(async () => {
            const f = await benPage.evaluate(({ owner, target: tid }) => {
              const identity = document.querySelector(".m6-identity");
              // Owner-token wrap: a Range over the EXACT owner substring of
              // the text node inside .m6-identity — REAL client rects, no
              // forced layout state.
              let wrap = null;
              if (identity) {
                const walker = document.createTreeWalker(identity, NodeFilter.SHOW_TEXT);
                let tn = null;
                while (walker.nextNode()) {
                  if ((walker.currentNode.nodeValue ?? "").includes(owner)) { tn = walker.currentNode; break; }
                }
                if (tn) {
                  const idx = tn.nodeValue.indexOf(owner);
                  const range = document.createRange();
                  range.setStart(tn, idx);
                  range.setEnd(tn, idx + owner.length);
                  const rects = [...range.getClientRects()]
                    .filter((r) => r.width > 0 && r.height > 0)
                    .map((r) => ({ left: Math.round(r.left), right: Math.round(r.right), top: Math.round(r.top) }));
                  const pr = identity.getBoundingClientRect();
                  wrap = {
                    rects: rects.length,
                    lines: new Set(rects.map((r) => r.top)).size,
                    noHClip: rects.every((r) => r.left >= pr.left - 1 && r.right <= pr.right + 1),
                    pane: { left: Math.round(pr.left), right: Math.round(pr.right) },
                    css: {
                      overflowWrap: getComputedStyle(identity).overflowWrap,
                      whiteSpace: getComputedStyle(identity).whiteSpace,
                    },
                  };
                }
              }
              // Compact List badge + row geometry (R3 strengthening): the
              // REAL DOM row carries .card-heading, .m6-list-status,
              // .aggregate-info, .fold-control and .claim-badge
              // (ForestApp bandList). Record ROUNDED rects + sizes of
              // row/badge/status/fold, the owner span containment, the
              // GENUINE horizontal overflow ellipsis on the badge
              // (scrollWidth > clientWidth + CSS) with text present, the
              // readable non-zero Finished status, and pairwise overlap
              // facts (1px touch tolerance) — no overlap with fold.
              const row = document.querySelector(`[data-m2-id="${tid}"]`);
              const ownerEl = row ? row.querySelector("[data-claim-owner]") : null;
              const badge = row ? row.querySelector(".claim-badge") : null;
              const status = row ? row.querySelector(".m6-list-status") : null;
              const fold = row ? row.querySelector(".fold-control") : null;
              const rectOf = (el) => {
                if (!el) return null;
                const r = el.getBoundingClientRect();
                return {
                  left: Math.round(r.left), top: Math.round(r.top),
                  right: Math.round(r.right), bottom: Math.round(r.bottom),
                  width: Math.round(r.width), height: Math.round(r.height),
                };
              };
              const rr = rectOf(row);
              const br = rectOf(badge);
              const sr = rectOf(status);
              const fr = rectOf(fold);
              const or_ = rectOf(ownerEl);
              // Overlap with 1px touch tolerance.
              const overlaps = (a, b) => !!a && !!b
                && a.left + 1 < b.right && b.left + 1 < a.right
                && a.top + 1 < b.bottom && b.top + 1 < a.bottom;
              // The m2ClaimBadge owner is an INLINE span ' — owned by
              // <owner>': during the deliberate ellipsis its right edge
              // NATURALLY extends past the clipping parent, so full-span
              // containment is INCOMPATIBLE with the intended design (kept
              // only as a diagnostic). The POSITIVE proof is the INITIAL
              // VISIBLE PREFIX: a DOM Range over the first 3 actual
              // characters of the OWNER TOKEN (not 'owned by') — its rects
              // must sit inside the badge's inner client width, leaving
              // room for the ellipsis at the tail.
              let ownerPrefix = null;
              if (ownerEl) {
                const pw = document.createTreeWalker(ownerEl, NodeFilter.SHOW_TEXT);
                let ptn = null;
                while (pw.nextNode()) {
                  if ((pw.currentNode.nodeValue ?? "").includes(owner)) { ptn = pw.currentNode; break; }
                }
                if (ptn) {
                  const pidx = ptn.nodeValue.indexOf(owner);
                  const prange = document.createRange();
                  prange.setStart(ptn, pidx);
                  prange.setEnd(ptn, Math.min(pidx + 3, ptn.nodeValue.length));
                  ownerPrefix = {
                    chars: 3,
                    // width/height are MEASURED values (R4 fix: the record
                    // previously omitted them, so the r.width > 0 verify
                    // could never pass on the serialized rect).
                    rects: [...prange.getClientRects()]
                      .filter((r) => r.width > 0 && r.height > 0)
                      .map((r) => ({
                        left: Math.round(r.left), right: Math.round(r.right),
                        top: Math.round(r.top),
                        width: Math.round(r.width), height: Math.round(r.height),
                      })),
                  };
                }
              }
              const rowFacts = {
                ownerAttr: ownerEl ? ownerEl.getAttribute("data-claim-owner") : null,
                badgeContained: !!br && !!rr
                  && br.left >= rr.left - 1 && br.right <= rr.right + 1,
                ownerRectDiagnostic: or_, // diagnostic only — NOT a gate
                ownerPrefix,
                ownerText: (ownerEl?.textContent ?? "").trim(),
                badgeCss: badge ? {
                  whiteSpace: getComputedStyle(badge).whiteSpace,
                  textOverflow: getComputedStyle(badge).textOverflow,
                  overflow: getComputedStyle(badge).overflow,
                } : null,
                badge: {
                  rect: br,
                  scrollWidth: badge ? badge.scrollWidth : null,
                  clientWidth: badge ? badge.clientWidth : null,
                  overflowReal: !!badge && badge.scrollWidth > badge.clientWidth,
                },
                status: {
                  rect: sr,
                  text: (status?.textContent ?? "").trim(),
                  // Fully readable = NO clipping of the status itself.
                  clipped: status ? status.scrollWidth > status.clientWidth : null,
                },
                fold: {
                  rect: fr,
                  hidden: fold ? fold.hasAttribute("hidden") : null,
                },
                rowRect: rr,
                overlaps: {
                  badgeStatus: overlaps(br, sr),
                  badgeFold: overlaps(br, fr),
                  statusFold: overlaps(sr, fr),
                },
              };
              // Teammate actions: ben is NOT the owner — claim/release/
              // refresh must be unavailable (absent, hidden or disabled).
              const actions = ["claim", "release", "refresh-selection"].map((a) => {
                const el = document.querySelector(`[data-action="${a}"]`);
                if (!el) return { action: a, present: false };
                const r = el.getBoundingClientRect();
                return {
                  action: a, present: true,
                  visible: r.width > 0 && r.height > 0,
                  enabled: !el.disabled,
                };
              });
              return {
                identity: { present: !!identity, text: (identity?.textContent ?? "").trim() },
                wrap, rowFacts, actions,
                doc: {
                  scrollWidth: document.documentElement.scrollWidth,
                  vw: window.innerWidth,
                },
              };
            }, probe);
            return f && f.identity.present
              && f.identity.text.includes(`owned by ${probe.owner}`) ? f : false;
          }, "F18 inspector identity carries the exact complete owner", { timeoutMs: 10000 });
          const fv = factsF18.ok ? factsF18.value : null;
          const conn = await connectionState(benPage).catch(() => "unknown");
          const wrapOk = !!fv?.wrap && fv.wrap.lines >= 2 && fv.wrap.noHClip;
          const ownerExact = !!fv && fv.identity.text.includes(`owned by ${f18Seed.owner}`)
            && fv.rowFacts.ownerAttr === f18Seed.owner;
          // Null-guarded rf diagnostics: a missing rowFacts fails every
          // geometry gate honestly (never a TypeError fault).
          const rf = fv?.rowFacts ?? null;
          const badgeOk = !!rf && !!rf.badgeContained
            && rf.badgeCss?.whiteSpace === "nowrap"
            && rf.badgeCss?.textOverflow === "ellipsis"
            && rf.badgeCss?.overflow === "hidden";
          // R3 additions: the INITIAL VISIBLE owner PREFIX (Range over the
          // first 3 owner-token characters) contained POSITIVELY inside the
          // badge's inner client width (room for the tail ellipsis); the
          // GENUINE horizontal overflow ellipsis (scrollWidth > clientWidth
          // + the CSS trio) with text present; a FULLY READABLE (unclipped)
          // non-zero Finished status alongside; NO collisions with the fold
          // control (or status/badge pairwise).
          // Each prefix rect must carry a MEASURED positive width/height AND
          // sit inside the badge's inner client width (actual room for the
          // tail ellipsis: the boundary is left + clientWidth, +1 tolerance).
          const ownerPrefixOk = !!rf && !!rf.badge && !!rf.badge.rect
            && Array.isArray(rf.ownerPrefix?.rects) && rf.ownerPrefix.rects.length > 0
            && rf.ownerPrefix.rects.every((r) => r.width > 0 && r.height > 0
              && r.left >= rf.badge.rect.left - 1
              && r.right <= rf.badge.rect.left + rf.badge.clientWidth + 1);
          const badgeOverflowOk = !!rf && !!rf.badge && rf.badge.overflowReal === true
            && rf.ownerText?.length > 0;
          const statusOk = !!rf && !!rf.status && rf.status.text.length > 0
            && /finished/i.test(rf.status.text)
            && rf.status.rect !== null && rf.status.rect.width > 0
            && rf.status.rect.height > 0
            && rf.status.clipped !== true;
          const noCollisions = !!rf && !!rf.overlaps && !rf.overlaps.badgeStatus
            && !rf.overlaps.badgeFold && !rf.overlaps.statusFold;
          const docOk = !!fv && fv.doc.scrollWidth <= fv.doc.vw + 2;
          // FROZEN policy (M7ClaimPolicy.scala:199): refreshEnabled =
          // hasSelection && !hiddenPrimary — Refresh is a VALID READ action
          // and MUST be present/visible/enabled here. Claim (free-only) and
          // Release (owner-self-only) are INVALID actions for a ben
          // teammate on an other-owned row: EACH must be absent OR hidden
          // AND disabled — measured separately, never one blanket check.
          const act = (name) => (fv?.actions ?? []).find((c) => c.action === name) ?? null;
          const refreshCtl = act("refresh-selection");
          const refreshUsable = !!refreshCtl && refreshCtl.present === true
            && refreshCtl.visible === true && refreshCtl.enabled === true;
          const mutationInert = (name) => {
            const c = act(name);
            return !c || c.present !== true || (c.visible !== true && c.enabled !== true);
          };
          const claimInert = mutationInert("claim");
          const releaseInert = mutationInert("release");
          const sqlOk = JSON.stringify(sqlBeforeClick) === JSON.stringify([f18Seed.owner, "1"])
            && JSON.stringify(sqlAfterClick) === JSON.stringify([f18Seed.owner, "1"]);
          // REAL viewport screenshots at TWO INDEPENDENT scroll positions
          // (a shared scroll position captured the SAME view twice): center
          // .m6-identity, await real layout, capture the inspector; then
          // center the SELECTED List row, await layout again, capture the
          // List. Both captures must EXIST on disk (a missing/unavailable
          // shot is a gate failure, never a vacuous pass).
          const shotExists = (name) => typeof name === "string"
            && !name.startsWith("unavailable")
            && fs.existsSync(path.join(runDir, "screenshots", name));
          await benPage.evaluate(() => {
            document.querySelector(".m6-identity")?.scrollIntoView({ block: "center" });
          });
          await benPage.waitForTimeout(300); // real layout settle before the shot
          const f18InspectorShot = await shot(benPage, "f18-long-owner-inspector");
          await benPage.evaluate((tid) => {
            document.querySelector(`[data-m2-id="${tid}"]`)?.scrollIntoView({ block: "center" });
          }, target);
          await benPage.waitForTimeout(300); // real layout settle before the shot
          const f18ListShot = await shot(benPage, "f18-long-owner-list");
          const shotsOk = shotExists(f18InspectorShot) && shotExists(f18ListShot);
          f18Ok = wrapOk && ownerExact && badgeOk && docOk && shotsOk
            && ownerPrefixOk && badgeOverflowOk && statusOk && noCollisions
            && refreshUsable && claimInert && releaseInert
            && sqlOk && conn === "connected";
          // FULL F18 diagnostics to contextFacts (the note stays truncated;
          // SQL, geometry and action facts are preserved in their entirety).
          contextFacts.f18 = {
            ok: f18Ok, owner: f18Seed.owner, target, traversal,
            sql: {
              seedBefore: f18Seed.before, seedReturning: f18Seed.returning,
              seedAfter: f18Seed.after, beforeClick: sqlBeforeClick, afterClick: sqlAfterClick,
            },
            conn, wrap: fv?.wrap ?? null, rowFacts: fv?.rowFacts ?? null,
            actions: fv?.actions ?? null, identityText: fv?.identity?.text ?? null,
            gates: { wrapOk, ownerExact, badgeOk, docOk, shotsOk,
              ownerPrefixOk, badgeOverflowOk, statusOk, noCollisions,
              refreshUsable, claimInert, releaseInert, sqlOk },
            shots: { inspector: f18InspectorShot, list: f18ListShot },
          };
          f18Detail = JSON.stringify({
            conn, traversal,
            wrapOk, ownerExact, badgeOk, docOk, shotsOk,
            ownerPrefixOk, badgeOverflowOk, statusOk, noCollisions,
            refreshUsable, claimInert, releaseInert, sqlOk,
            shots: [f18InspectorShot, f18ListShot],
            detail: "full SQL/geometry/actions in contextFacts.f18",
          });
        } catch (err) {
          f18Detail = `fault: ${clip(errDetail(err))}`;
          contextFacts.f18 = { ok: false, fault: clip(errDetail(err)) };
        }
      } else {
        f18Detail = `seed not ok: ${clip(f18Seed?.fault ?? "seed never attempted", 140)}`;
      }
      note("m7-mobile", idleOk && canvasTopOk && listTopOk && boundsOk,
        `idle=${JSON.stringify(idle)} canvas=${JSON.stringify(canvas)} firstRowTop=${firstRow ? firstRow.top : null} ` +
        `canvasTopOk=${canvasTopOk} listTopOk=${listTopOk} bounds=${boundsDetail} ` +
        `shots=${mobileBaselineShot}/${afterShot}`);
      // Additive F18 gate under the SAME id (no existing assertion changed).
      note("m7-mobile", f18Ok, `f18=${f18Detail}`, 900);
    }
  } catch (err) {
    note("m7-mobile", false, `phase fault: ${clip(errDetail(err))}`);
  }

  // Connection safety sweep (reconnect/loss itself belongs to the sibling
  // canonical tests — recorded here only as a connectivity fact; a
  // disconnected page flips its ids fail-closed).
  try {
    if (anaPage) {
      const state = await connectionState(anaPage).catch(() => "unknown");
      if (state !== "connected") {
        for (const id of ["m7-list-height", "m7-list-focus", "m7-list-content",
            "m7-inspector-sticky", "m7-copy-id", "m7-history-names", "m7-toolbar"]) {
          note(id, false, `ana connection not settled at sweep: ${state}`);
        }
      }
    }
    if (benPage) {
      const state = await connectionState(benPage).catch(() => "unknown");
      if (state !== "connected") note("m7-mobile", false, `ben connection not settled at sweep: ${state}`);
    }
  } catch { /* best-effort diagnostics only */ }

  return finalize();
}

export default runUsability;
