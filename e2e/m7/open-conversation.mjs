#!/usr/bin/env node
// M7 "Open conversation" (C additive) — REAL browser E2E, revised per the
// M7-REOPEN review BEFORE the guarded run. Wired by the coordinator commit
// (7c665965) as the separate guarded case m7-open-conversation.
//
// FIXTURE (review-corrected): STOCK synthetic forest + ONE exact SQL update
// in the disposable run-owned PG BEFORE any tab opens:
//   * root n-oak-a keeps its own conversation conv-oak-target INTACT
//     (open-config leaves n-oak-a untouched);
//   * n-oak-a-1 (normal child) resolves conv-oak-target (inherit path);
//   * n-oak-a-2 gets a DISTINCT OWN conversation: authorized SQL
//     UPDATE nodes AND matching node_flat SET conversation_id='conv-oak-other'
//     for n-oak-a-2 (the REAL stock otherOakConv id from
//     core/SyntheticSeed.scala — same oak workspace; exact before/after rows,
//     never a null-null vacuous comparison).
// Validate.scala REJECTS conversation on agent/session nodes, so the earlier
// ingest-based session/agent fixture is GONE. A REAL UUID SOURCE is proven
// additionally (if the ingest is valid) under m7-open-child-inherit: a normal
// synthetic canvas:<uuid> root (create carries conversation+workspace, the
// m2/real-fixture pattern) with a session child that has JUST a parent link
// (workspace rides a metadata event — the real-fixture discipline).
// M7CanvasLinks normalizes an authorized canvas:<canonical-uuid> source to
// the BARE UUID (the wiring f615bf98 owns that selection; the id pattern
// rejects ':'-bearing ids), so the expected href is /conversations/<uuid>.
//
// CONTRACT: real native anchor [data-action="open-conversation"], visible
// text "Open conversation ↗", target="_blank", rel noopener noreferrer,
// href `<origin>/conversations/<resolved>` where resolved is the selected
// node's own authorized conversation or the nearest ancestor's. Opening is
// a READ: no claim; the forest is preserved.
//
// ISOLATION: the trusted stub origin is fulfilled ONLY by context routes;
// a context-level route BLOCKS (aborts) any other http(s) request — outbound
// is blocked, not merely observed. The /dark-forest/main.js wrapper (real
// dist bundle via route.fetch + prepended operator bootstrap JS) is awaited
// through route fulfillment before the page proceeds.
//
// EVIDENCE IDS (EXACTLY these five; literal recorder.record calls in
// finalize): m7-open-root, m7-open-child-inherit, m7-open-child-own,
// m7-open-keyboard-mobile, m7-open-stale.

import fs from "node:fs";
import path from "node:path";
import { makeContext, waitUntil, LIST_VIEW_SELECTOR } from "../harness/browser.mjs";
import { hitRectFor, visibleHitCenter } from "../harness/m2.mjs";
import { postIngest } from "../harness/ingest.mjs";

// ---------------------------------------------------------------------------
// Frozen contract: EXACTLY these 5 evidence ids (no others, no skips).
// ---------------------------------------------------------------------------
export const M7_OPEN_CONVERSATION_IDS = Object.freeze([
  "m7-open-root",
  "m7-open-child-inherit",
  "m7-open-child-own",
  "m7-open-keyboard-mobile",
  "m7-open-stale",
]);

// ISOLATED trusted stub origin (M7CanvasLinks origin validation: http(s),
// no credentials/path/query/fragment). EVERY request to it is fulfilled by
// the Playwright context route — never resolved or contacted live.
const CANVAS_STUB_ORIGIN = "https://m7-open-canvas.example";
const STUB_MARKER = "m7-open-conversation synthetic stub canvas";

// Stock synthetic facts (core/SyntheticSeed.scala, SyntheticForest.scala,
// postgres V1/V2/V3 schema — all statically verified).
const FOREST = "main";
const ROOT_NODE = "n-oak-a";
const ROOT_CONV = "conv-oak-target"; // root's own conversation — INTACT
const CHILD_INHERIT = "n-oak-a-1"; // normal child -> conv-oak-target
const CHILD_OWN = "n-oak-a-2"; // distinct OWN conversation after the UPDATE
const OWN_CONV = "conv-oak-other"; // the REAL stock otherOakConv (oak workspace)
const STOCK_NODE_B = "n-oak-b";
const STOCK_B_CONV = "conv-oak-other";
const STOCK_NODE_OLD = "n-oak-old";
const STOCK_OLD_CONV = "conv-oak-old";

// Real UUID source fixture (ingest; Validate.scala: conversation is legal on
// CANVAS create only — session children carry JUST the parent link, the
// workspace rides a metadata event per e2e/m6/real-fixture.mjs discipline).
const UUID_SRC = "00000000-0000-4000-8000-0000000000c3";
const UUID_SRC_NODE = `canvas:${UUID_SRC}`;
const UUID_SESSION_NODE = "session:m7-open-uuid-1";
const FROZEN_T = 1766000100;

const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;
const ANCHOR_TEXT = "Open conversation ↗";
const MOBILE_VIEWPORT = Object.freeze({ width: 390, height: 844 });
const FAILED_TOGGLE = 'button[data-action="failed-only"]'; // selection-claims discipline

function safeId(value) {
  const s = String(value ?? "");
  if (!SAFE_ID_RE.test(s)) throw new Error(`unsafe id: ${s.slice(0, 80)}`);
  return s;
}
function clip(value, limit = 160) {
  const s = String(value ?? "");
  return s.length <= limit ? s : `${s.slice(0, limit - 1)}…`;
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
// Observation accumulator: the 5 EXACT literal recorder.record calls run ONCE
// at finalize (zero observations = recorded FAIL; never a vacuous pass).
// ---------------------------------------------------------------------------
function makeLedger() {
  const ledger = new Map(M7_OPEN_CONVERSATION_IDS.map((id) => [id, { ok: true, details: [] }]));
  const note = (id, ok, detail) => {
    const entry = ledger.get(id);
    entry.ok = entry.ok && !!ok;
    entry.details.push(`${ok ? "OK" : "FAIL"} ${detail}`);
  };
  const finalize = (recorder, runDir) => {
    for (const id of M7_OPEN_CONVERSATION_IDS) {
      const entry = ledger.get(id);
      if (entry.details.length === 0) {
        entry.ok = false;
        entry.details.push("FAIL phase did not run — no observations recorded (fail-closed, never a skip)");
      }
    }
    recorder.record("m7-open-root", ledger.get("m7-open-root").ok,
      ledger.get("m7-open-root").details.join(" | ").slice(0, 1600));
    recorder.record("m7-open-child-inherit", ledger.get("m7-open-child-inherit").ok,
      ledger.get("m7-open-child-inherit").details.join(" | ").slice(0, 1600));
    recorder.record("m7-open-child-own", ledger.get("m7-open-child-own").ok,
      ledger.get("m7-open-child-own").details.join(" | ").slice(0, 1600));
    recorder.record("m7-open-keyboard-mobile", ledger.get("m7-open-keyboard-mobile").ok,
      ledger.get("m7-open-keyboard-mobile").details.join(" | ").slice(0, 1600));
    recorder.record("m7-open-stale", ledger.get("m7-open-stale").ok,
      ledger.get("m7-open-stale").details.join(" | ").slice(0, 1600));
    const ids = {};
    for (const id of M7_OPEN_CONVERSATION_IDS) ids[id] = { ok: ledger.get(id).ok, details: ledger.get(id).details };
    return { case: "m7-open-conversation", ids };
  };
  return { note, finalize };
}

// ---------------------------------------------------------------------------
// Operator bootstrap + isolated stub + OUTBOUND BLOCK (per context).
// ---------------------------------------------------------------------------
const OPERATOR_BOOTSTRAP_JS = `/* m7-open-conversation operator bootstrap (test-owned; runs BEFORE the real
   dist bundle): data-canvas-origin on #dark-forest-root. NON-DEMO: NO
   data-canvas-links — the target defaults to the SOURCE id. */
(function () {
  var root = document.getElementById("dark-forest-root");
  if (root) {
    root.setAttribute("data-canvas-origin", ${JSON.stringify(CANVAS_STUB_ORIGIN)});
  }
})();
`;

// ONE awaited catch-all route per context (Playwright runs LAST-installed
// FIRST — multiple routes could shadow each other; a single handler decides
// EVERY request by EXACT new URL(url).origin):
//   * the isolated stub origin  -> fulfilled inline (recorded; never live);
//   * the loopback server's /dark-forest/main.js -> the REAL-bundle wrapper
//     (route.fetch + prepended operator bootstrap, awaited);
//   * any OTHER same-origin request -> continue;
//   * everything else http(s) -> recorded and ABORTED (outbound BLOCK).
async function installContextIsolation(context, serverOrigin, stubRequests, wrapperLog, outboundBlocked) {
  const serverUrl = new URL(serverOrigin);
  await context.route("**/*", async (route) => {
    const req = route.request();
    const raw = req.url();
    let origin = null;
    try { origin = new URL(raw).origin; } catch { origin = null; }
    if (origin === null) { // about:, data:, blob: are not outbound
      await route.continue();
      return;
    }
    if (origin === new URL(CANVAS_STUB_ORIGIN).origin) {
      stubRequests.push(raw);
      await route.fulfill({
        status: 200,
        headers: { "content-type": "text/html; charset=utf-8" },
        body: `<!doctype html><html><head><title>${STUB_MARKER}</title></head><body>${STUB_MARKER}</body></html>`,
      });
      return;
    }
    if (origin === serverUrl.origin) {
      if (new URL(raw).pathname === "/dark-forest/main.js") {
        // maxRedirects: 0 — the producer/bundle contract has NO redirect.
        const response = await route.fetch({ maxRedirects: 0 });
        const body = await response.text();
        wrapperLog.push(raw);
        // STRIP stale transfer headers: route.fetch already decoded any
        // content-encoding and the prepended body changes the length, so a
        // forwarded content-length/content-encoding would be a LIE.
        const headers = {};
        for (const [k, v] of Object.entries(response.headers())) {
          if (/^(content-length|content-encoding)$/i.test(k)) continue;
          headers[k] = v;
        }
        await route.fulfill({
          status: response.status(),
          headers: { ...headers, "content-type": "application/javascript; charset=utf-8" },
          body: `${OPERATOR_BOOTSTRAP_JS}\n${body}`,
        });
        return;
      }
      await route.continue(); // other same-origin requests
      return;
    }
    outboundBlocked.push(clip(raw, 140));
    await route.abort(); // OUTBOUND BLOCK, not observe
  });
}

// ---------------------------------------------------------------------------
// Probes (read-only; REAL controls only; no product hooks).
// ---------------------------------------------------------------------------
async function openAnchorProbe(page) {
  return page.evaluate(() => {
    const el = document.querySelector('[data-action="open-conversation"]');
    if (!el) return { present: false };
    const r = el.getBoundingClientRect();
    return {
      present: true,
      tag: el.tagName,
      visible: r.width > 0 && r.height > 0 && !el.hasAttribute("hidden")
        && getComputedStyle(el).display !== "none" && getComputedStyle(el).visibility !== "hidden",
      text: (el.textContent ?? "").trim(),
      href: el.getAttribute("href"),
      target: el.getAttribute("target"),
      rel: el.getAttribute("rel"),
    };
  });
}

// The full anchor contract for a target conversation id (exact href — never
// a stale/previous link).
function anchorContractOk(anchor, convId) {
  return !!anchor && anchor.present === true && anchor.visible === true
    && anchor.tag === "A"
    && anchor.text === ANCHOR_TEXT
    && anchor.href === `${CANVAS_STUB_ORIGIN}/conversations/${convId}`
    && anchor.target === "_blank"
    && typeof anchor.rel === "string"
    && /noopener/.test(anchor.rel) && /noreferrer/.test(anchor.rel);
}

// Bounded wait for the EXACT expected href contract (a wrong/previous link
// never satisfies it; the timeout detail carries the measured probe).
async function waitForAnchor(page, convId, timeoutMs = 8000) {
  const w = await boundedWait(async () => {
    const p = await openAnchorProbe(page);
    return anchorContractOk(p, convId) ? p : false;
  }, `open-conversation anchor for ${convId}`, { timeoutMs });
  return { wait: w, probe: w.ok ? w.value : await openAnchorProbe(page) };
}

async function selectedRowId(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-m2-id][data-selected='true']");
    return el ? el.getAttribute("data-m2-id") : null;
  });
}

async function listRowIds(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll("[data-m2-id]")].map((el) => el.getAttribute("data-m2-id")));
}

// REAL toolbar discipline: the List is OPEN (aria-pressed=true) before any
// List row interaction.
async function ensureListOpen(page, timeoutMs = 8000) {
  const toggle = page.locator(LIST_VIEW_SELECTOR);
  await toggle.waitFor({ state: "visible", timeout: timeoutMs });
  if ((await toggle.getAttribute("aria-pressed")) !== "true") await toggle.click();
  await page.waitForFunction(
    (sel) => document.querySelector(sel)?.getAttribute("aria-pressed") === "true",
    LIST_VIEW_SELECTOR, { timeout: timeoutMs });
}

async function closeListForGraph(page, timeoutMs = 8000) {
  const toggle = page.locator(LIST_VIEW_SELECTOR);
  await toggle.waitFor({ state: "visible", timeout: timeoutMs });
  if ((await toggle.getAttribute("aria-pressed")) === "true") await toggle.click();
  await page.waitForFunction(
    (sel) => document.querySelector(sel)?.getAttribute("aria-pressed") !== "true",
    LIST_VIEW_SELECTOR, { timeout: timeoutMs });
}

// REAL Graph pick: the target's published canvas hit must be variant 3 and
// intersect the visible canvas viewport; the click is REAL at the derived
// visible centre (never a fabricated coordinate).
async function graphPickRow(page, rowId, timeoutMs = 10000) {
  const hit = await boundedWait(async () => {
    const r = await hitRectFor(page, rowId);
    return r && Number(r.variant) === 3 ? r : false;
  }, `variant-3 hit rect for ${rowId}`, { timeoutMs });
  if (!hit.ok) return { ok: false, error: hit.error };
  const box = await page.locator("canvas.progressive-canvas").boundingBox();
  const centre = box ? visibleHitCenter(hit.value, box.width, box.height) : null;
  if (!centre || !box) return { ok: false, error: "hit rect does not intersect the visible canvas" };
  await page.mouse.click(box.x + centre.x, box.y + centre.y);
  const sel = await boundedWait(async () => {
    const id = await selectedRowId(page);
    return id === rowId ? id : false;
  }, `Graph pick selects ${rowId}`, { timeoutMs: 8000 });
  return sel.ok ? { ok: true, hit: { x: hit.value.x, y: hit.value.y, w: hit.value.w, h: hit.value.h, variant: hit.value.variant } }
    : { ok: false, error: sel.error };
}

// REAL List selection: reopen the List via the toolbar, bounded keyboard
// traversal (focus moves never change selection), REAL click, then the
// EXACT row selection lands.
async function selectRowViaList(page, rowId) {
  await ensureListOpen(page);
  const first = page.locator("[data-m2-id]").first();
  await first.waitFor({ state: "attached", timeout: 12000 });
  await first.focus();
  for (let step = 0; step <= 20; step += 1) {
    const ids = await listRowIds(page);
    if (ids.includes(rowId)) break;
    if (step === 20) return { ok: false, error: `${rowId} never mounted within 20 steps` };
    await page.keyboard.press("ArrowDown");
    await page.waitForTimeout(120); // bounded poll interval between REAL key presses
  }
  await page.click(`[data-m2-id="${safeId(rowId)}"]`);
  const sel = await boundedWait(async () => {
    const id = await selectedRowId(page);
    return id === rowId ? id : false;
  }, `List click selects ${rowId}`, { timeoutMs: 10000 });
  return sel.ok ? { ok: true } : { ok: false, error: sel.error };
}

// The REAL open: activate the anchor (REAL click, or REAL keyboard Enter
// when `keyboard` — the caller must have focused it), await the NEW page,
// assert the EXACT URL, a NEW stub request for THIS activation, the marker
// body, no opener/referrer and forest preservation. Returns the measured
// facts (attempted is ALWAYS true once activation ran).
async function measureOpen(context, page, expectedUrl, stubRequests, shots, { keyboard = false } = {}) {
  const stubBefore = stubRequests.length;
  const forestBefore = { rows: await listRowIds(page), selected: await selectedRowId(page) };
  if (keyboard) {
    // Verify the anchor is REALLY focused before the Enter activation.
    const focused = await page.evaluate(() =>
      document.activeElement?.matches?.('[data-action="open-conversation"]') === true);
    if (!focused) throw new Error("anchor is not focused before the keyboard activation");
  }
  const [newPage] = await Promise.all([
    context.waitForEvent("page", { timeout: 10000 }),
    keyboard ? page.keyboard.press("Enter") : page.locator('[data-action="open-conversation"]').click(),
  ]);
  await newPage.waitForLoadState("domcontentloaded").catch(() => {});
  const url = newPage.url();
  const body = await newPage.evaluate(() => document.body?.textContent ?? "").catch(() => "");
  const opener = await newPage.evaluate(() => window.opener === null).catch(() => null);
  const referrer = await newPage.evaluate(() => document.referrer).catch(() => null);
  const stubNew = stubRequests.slice(stubBefore);
  const forestAfter = { rows: await listRowIds(page), selected: await selectedRowId(page) };
  const facts = {
    attempted: true,
    exactUrl: url === expectedUrl, url: clip(url, 140),
    markerBody: body.includes(STUB_MARKER),
    openerNull: opener === true, referrerEmpty: referrer === "",
    newStubRequest: stubNew.length === 1 && stubNew[0] === expectedUrl,
    forestPreserved: JSON.stringify(forestBefore.rows) === JSON.stringify(forestAfter.rows)
      && forestBefore.selected === forestAfter.selected,
    shots: await shots(page, newPage),
  };
  await newPage.close().catch(() => {});
  return facts;
}

// ---------------------------------------------------------------------------
// The case.
// ---------------------------------------------------------------------------
export async function runOpenConversation({ server, pg, browser, contexts, recorder, runDir, repoRoot, producerToken }) {
  void repoRoot;
  const ledger = makeLedger();
  const contextFacts = { stubOrigin: CANVAS_STUB_ORIGIN, fixture: "stock + exact SQL update (n-oak-a-2 -> conv-oak-other)" };
  const shot = (() => {
    const dir = path.join(runDir, "screenshots");
    try { fs.mkdirSync(dir, { recursive: true, mode: 0o700 }); } catch { /* shot() records */ }
    return async (page, label) => {
      const name = `m7-open-${clip(label, 44)}.png`;
      try {
        fs.writeFileSync(path.join(dir, name), await page.screenshot({ fullPage: false }));
        return name;
      } catch (err) {
        return `unavailable: ${clip(err?.message ?? err, 80)}`;
      }
    };
  })();
  const stubRequests = [];
  const wrapperLog = [];
  const outboundBlocked = [];
  let page = null;

  try {
    // =======================================================================
    // PREREQUISITE 1: the exact authorized SQL update (BEFORE any tab).
    // nodes AND node_flat, n-oak-a-2 -> conv-oak-other (the real stock
    // otherOakConv; same oak workspace). Exact before/after rows — a
    // null/missing row is a hard fault, never a vacuous comparison.
    // =======================================================================
    const nodeBefore = await pg.sqlRow(
      `SELECT conversation_id FROM nodes WHERE forest_id = '${FOREST}' AND node_id = '${CHILD_OWN}'`);
    const flatBefore = await pg.sqlRow(
      `SELECT count(*) FROM node_flat WHERE forest_id = '${FOREST}' AND node_id = '${CHILD_OWN}'`);
    if (!Array.isArray(nodeBefore) || nodeBefore[0] !== ROOT_CONV) {
      throw new Error(`n-oak-a-2 pre-state is not exactly ${ROOT_CONV}: ${JSON.stringify(nodeBefore)}`);
    }
    if (!Array.isArray(flatBefore) || flatBefore[0] === "0") {
      throw new Error(`n-oak-a-2 has no node_flat row: ${JSON.stringify(flatBefore)}`);
    }
    const updNodes = await pg.sqlRow(
      `UPDATE nodes SET conversation_id = '${OWN_CONV}' ` +
      `WHERE forest_id = '${FOREST}' AND node_id = '${CHILD_OWN}' RETURNING conversation_id`);
    const updFlat = await pg.sqlRow(
      `UPDATE node_flat SET conversation_id = '${OWN_CONV}' ` +
      `WHERE forest_id = '${FOREST}' AND node_id = '${CHILD_OWN}' RETURNING node_id`);
    const nodeAfter = await pg.sqlRow(
      `SELECT conversation_id FROM nodes WHERE forest_id = '${FOREST}' AND node_id = '${CHILD_OWN}'`);
    const flatAfter = await pg.sqlRow(
      `SELECT conversation_id, count(*) FROM node_flat ` +
      `WHERE forest_id = '${FOREST}' AND node_id = '${CHILD_OWN}' GROUP BY conversation_id`);
    const rootIntact = await pg.sqlRow(
      `SELECT conversation_id FROM nodes WHERE forest_id = '${FOREST}' AND node_id = '${ROOT_NODE}'`);
    contextFacts.sqlFixture = {
      nodeBefore, flatBefore, updNodes, updFlat, nodeAfter, flatAfter, rootIntact,
    };
    const sqlFixtureOk = Array.isArray(updNodes) && updNodes[0] === OWN_CONV
      && Array.isArray(updFlat) && updFlat[0] === CHILD_OWN
      && Array.isArray(nodeAfter) && nodeAfter[0] === OWN_CONV
      && Array.isArray(flatAfter) && flatAfter[0] === OWN_CONV
      && Array.isArray(rootIntact) && rootIntact[0] === ROOT_CONV; // n-oak-a INTACT
    if (!sqlFixtureOk) {
      throw new Error(`SQL fixture delta not exact: ${JSON.stringify(contextFacts.sqlFixture)}`);
    }

    // =======================================================================
    // PREREQUISITE 2 (REQUIRED real UUID source): a normal valid synthetic
    // canvas:<uuid> root + a session child with JUST a parent link (the
    // workspace rides a metadata event — real-fixture discipline; root
    // create carries conversation+workspace per real-fixture.mjs:466). HTTP
    // 204 is REQUIRED and the anchor proof is REQUIRED (uuidOk === true —
    // never optional, never a null pass). Validate rejects conversation on
    // session/agent, so the session carries none.
    // =======================================================================
    safeId(UUID_SRC_NODE); safeId(UUID_SESSION_NODE);
    const uuidStatus = await postIngest(server, producerToken, [
      { id: "m7-open-uuid-create-root", node: UUID_SRC_NODE, t: FROZEN_T, kind: "create", data: { conversation: UUID_SRC, workspace: "oak" } },
      { id: "m7-open-uuid-link-session", node: UUID_SESSION_NODE, t: FROZEN_T + 1, kind: "link", data: { parent: UUID_SRC_NODE } },
      { id: "m7-open-uuid-session-ws", node: UUID_SESSION_NODE, t: FROZEN_T + 2, kind: "metadata", data: { workspace: "oak" } },
    ]);
    if (uuidStatus !== 204) {
      throw new Error(`uuid-source ingest must be HTTP 204, got ${uuidStatus}`);
    }
    // SQL NOT-NULL existence proof for both ingested rows (ingest_nodes).
    const uuidSql = await pg.sqlRow(
      `SELECT count(*) FROM ingest_nodes WHERE forest_id = '${FOREST}' ` +
      `AND node_id IN ('${UUID_SRC_NODE}', '${UUID_SESSION_NODE}')`);
    const uuidSource = { status: uuidStatus, ingestNodesCount: uuidSql?.[0] ?? null };
    if (!Array.isArray(uuidSql) || uuidSql[0] !== "2") {
      throw new Error(`uuid-source rows not durably ingested: ${JSON.stringify(uuidSql)}`);
    }
    contextFacts.uuidSource = uuidSource;

    // =======================================================================
    // Desktop session (ana): isolation installed BEFORE first navigation.
    // =======================================================================
    const anaCtx = await makeContext(browser, server, "ana");
    contexts.push(anaCtx);
    await installContextIsolation(anaCtx, server.origin, stubRequests, wrapperLog, outboundBlocked);
    page = await anaCtx.newPage();
    await page.goto(`${server.origin}/dark-forest/`, { waitUntil: "domcontentloaded" });
    await page.waitForSelector("#dark-forest-root .darkforest-screen", { timeout: 20000 });
    await page.waitForSelector('[data-connection="connected"]', { timeout: 20000 });
    // The JS wrapper's ACTUAL handling: awaited through route fulfillment —
    // the bootstrap must have run and the operator attributes must be live.
    const boot = await boundedWait(async () => {
      const b = await page.evaluate(() => {
        const root = document.getElementById("dark-forest-root");
        return {
          origin: root?.getAttribute("data-canvas-origin") ?? null,
          links: root?.getAttribute("data-canvas-links"),
          wrappers: null,
        };
      });
      return b.origin === CANVAS_STUB_ORIGIN && b.links === null && wrapperLog.length >= 1
        ? { ...b, wrappers: wrapperLog.length } : false;
    }, "operator bootstrap live + main.js wrapper handled", { timeoutMs: 10000 });
    contextFacts.bootstrapFacts = boot.ok ? boot.value : boot.error;
    if (!boot.ok) {
      for (const id of M7_OPEN_CONVERSATION_IDS) {
        ledger.note(id, false, `operator bootstrap/wrapper fault: ${clip(boot.error ?? "unknown")}`);
      }
      return finalizeSafe();
    }
    await ensureListOpen(page, 20000);
    // The updated child + the ingested uuid rows must be MOUNTED-reachable.
    const rowsReach = await boundedWait(async () => {
      const ids = await listRowIds(page);
      return ids.includes(CHILD_OWN) && ids.includes(UUID_SRC_NODE) ? ids.length : false;
    }, "updated child + uuid root mounted", { timeoutMs: 15000 });

    // =====================================================================
    // m7-open-root: REAL GRAPH PICK of the intact root + the anchor contract
    // + one REAL open (exact URL, new stub request, marker, no opener/
    // referrer, forest preserved, read-only SQL).
    // =====================================================================
    try {
      await closeListForGraph(page);
      const pick = await graphPickRow(page, ROOT_NODE);
      const { wait, probe } = await waitForAnchor(page, ROOT_CONV);
      const contractOk = wait.ok;
      const sqlBefore = await pg.conversationRow(ROOT_CONV);
      const sqlBeforeOwn = await pg.conversationRow(OWN_CONV);
      let openFacts = { attempted: false };
      if (contractOk) {
        openFacts = await measureOpen(anaCtx, page,
          `${CANVAS_STUB_ORIGIN}/conversations/${ROOT_CONV}`, stubRequests,
          async (p, np) => ({ forest: await shot(p, "root-forest"), newTab: await shot(np, "root-new-tab") }));
      }
      const sqlAfter = await pg.conversationRow(ROOT_CONV);
      const sqlAfterOwn = await pg.conversationRow(OWN_CONV);
      ledger.note("m7-open-root",
        pick.ok && contractOk && openFacts.attempted && openFacts.exactUrl
        && openFacts.markerBody && openFacts.openerNull && openFacts.referrerEmpty
        && openFacts.newStubRequest && openFacts.forestPreserved
        && JSON.stringify(sqlBefore) === JSON.stringify(sqlAfter)
        && JSON.stringify(sqlBeforeOwn) === JSON.stringify(sqlAfterOwn)
        && outboundBlocked.length === 0,
        `pick=${JSON.stringify(pick)} anchor=${JSON.stringify(probe)} contractOk=${contractOk} ` +
        `open=${JSON.stringify(openFacts)} sqlUnchanged=${JSON.stringify(sqlBefore) === JSON.stringify(sqlAfter)} ` +
        `blocked=${JSON.stringify(outboundBlocked.slice(0, 3))}`);
    } catch (err) {
      ledger.note("m7-open-root", false, `phase fault: ${clip(err?.message ?? err)}`);
      await shot(page, "root-fault");
    }

    // =====================================================================
    // Additive proof (independent; while the Graph still holds n-oak-a):
    // the inspector child-runs disclosure jumps the selection to a child
    // row — REAL summary click (only when closed; never toggled shut) +
    // REAL .m6-child-run button click, then the EXACT own-conversation
    // anchor (conv-oak-other) and the child selection land.
    // =====================================================================
    try {
      const disclosure = page.locator('details[data-disclosure="child-runs"]');
      await disclosure.waitFor({ state: "attached", timeout: 8000 });
      const summary = disclosure.locator("summary").first();
      const alreadyOpen = await disclosure.evaluate((el) => el.open === true);
      if (!alreadyOpen) await summary.click(); // REAL click; never toggle shut
      const childBtn = page.locator('.m6-child-run[data-focus="child:n-oak-a-2"]').first();
      await childBtn.waitFor({ state: "visible", timeout: 8000 });
      await childBtn.click();
      const selOk = await boundedWait(async () => {
        const id = await selectedRowId(page);
        return id === CHILD_OWN ? id : false;
      }, "inspector child-row click selects n-oak-a-2", { timeoutMs: 8000 });
      const { wait, probe } = await waitForAnchor(page, OWN_CONV);
      const shotName = await shot(page, "inspector-child-jump");
      ledger.note("m7-open-child-own",
        selOk.ok && wait.ok,
        `inspectorJump: alreadyOpen=${alreadyOpen} selection=${JSON.stringify(selOk.ok ? selOk.value : selOk.error)} ` +
        `anchor=${JSON.stringify(probe)} contractOk=${wait.ok} shot=${shotName}`);
    } catch (err) {
      ledger.note("m7-open-child-own", false, `inspector-jump fault: ${clip(err?.message ?? err)}`);
    }

    // =====================================================================
    // m7-open-child-inherit: n-oak-a-1 (normal child) resolves the ancestor
    // conversation conv-oak-target via the REAL List; PLUS the real UUID
    // source proof (ingested canvas:<uuid> root + link-only session child —
    // M7CanvasLinks normalizes canvas:<canonical-uuid> to the BARE uuid).
    // =====================================================================
    try {
      const sel = await selectRowViaList(page, CHILD_INHERIT);
      const { wait, probe } = await waitForAnchor(page, ROOT_CONV);
      const stockOk = sel.ok && wait.ok;
      // REQUIRED (never optional/null): rows mounted, the session child
      // selectable and the BARE-uuid anchor exact (M7CanvasLinks
      // normalization of canvas:<canonical-uuid>).
      const sSel = rowsReach.ok
        ? await selectRowViaList(page, UUID_SESSION_NODE)
        : { ok: false, error: "ingested rows never mounted" };
      const u = await waitForAnchor(page, UUID_SRC);
      const uuidOk = sSel.ok === true && u.wait.ok === true;
      contextFacts.uuidAnchor = { selected: sSel, anchor: u.probe, ok: uuidOk };
      const sqlBefore = await pg.conversationRow(ROOT_CONV);
      const sqlAfter = await pg.conversationRow(ROOT_CONV);
      ledger.note("m7-open-child-inherit",
        stockOk && uuidOk
        && JSON.stringify(sqlBefore) === JSON.stringify(sqlAfter)
        && outboundBlocked.length === 0,
        `selection=${JSON.stringify(sel)} anchor=${JSON.stringify(probe)} stockOk=${stockOk} ` +
        `uuidSource=${JSON.stringify(uuidSource)} uuidOk=${JSON.stringify(uuidOk)} ` +
        `shot=${await shot(page, "child-inherit")}`);
    } catch (err) {
      ledger.note("m7-open-child-inherit", false, `phase fault: ${clip(err?.message ?? err)}`);
    }

    // =====================================================================
    // m7-open-child-own: n-oak-a-2 — REAL GRAPH PICK on the child too; the
    // DISTINCT OWN conversation (conv-oak-other after the exact SQL update)
    // OVERRIDES the ancestor; the read claims nothing on either conversation.
    // =====================================================================
    try {
      await closeListForGraph(page);
      const pick = await graphPickRow(page, CHILD_OWN);
      const { wait, probe } = await waitForAnchor(page, OWN_CONV);
      const sqlBeforeA = await pg.conversationRow(ROOT_CONV);
      const sqlBeforeO = await pg.conversationRow(OWN_CONV);
      ledger.note("m7-open-child-own",
        pick.ok && wait.ok
        && JSON.stringify(sqlBeforeA) === JSON.stringify(await pg.conversationRow(ROOT_CONV))
        && JSON.stringify(sqlBeforeO) === JSON.stringify(await pg.conversationRow(OWN_CONV))
        && outboundBlocked.length === 0,
        `pick=${JSON.stringify(pick)} anchor=${JSON.stringify(probe)} contractOk=${wait.ok} ` +
        `shot=${await shot(page, "child-own")}`);
    } catch (err) {
      ledger.note("m7-open-child-own", false, `phase fault: ${clip(err?.message ?? err)}`);
    }

    // =====================================================================
    // m7-open-keyboard-mobile: 390x844, REAL keyboard Enter on the focused
    // anchor; anchor centered by a REAL scroll before the screenshot; the
    // same exact-URL/new-stub/marker/opener/referrer/forest facts.
    // =====================================================================
    let mobCtx = null;
    try {
      mobCtx = await makeContext(browser, server, "rae"); // read-only reader; no claim required
      contexts.push(mobCtx);
      await installContextIsolation(mobCtx, server.origin, stubRequests, wrapperLog, outboundBlocked);
      const mob = await mobCtx.newPage();
      await mob.setViewportSize(MOBILE_VIEWPORT); // BEFORE navigation
      await mob.goto(`${server.origin}/dark-forest/`, { waitUntil: "domcontentloaded" });
      await mob.waitForSelector("#dark-forest-root .darkforest-screen", { timeout: 20000 });
      await mob.waitForSelector('[data-connection="connected"]', { timeout: 20000 });
      const mobBoot = await boundedWait(async () => {
        const b = await mob.evaluate(() =>
          document.getElementById("dark-forest-root")?.getAttribute("data-canvas-origin") ?? null);
        return b === CANVAS_STUB_ORIGIN ? b : false;
      }, "mobile operator bootstrap live", { timeoutMs: 10000 });
      await ensureListOpen(mob, 20000);
      const sel = await selectRowViaList(mob, ROOT_NODE);
      const { wait, probe } = await waitForAnchor(mob, ROOT_CONV);
      let mobOpen = { attempted: false };
      if (wait.ok) {
        const anchorBtn = mob.locator('[data-action="open-conversation"]').first();
        await anchorBtn.scrollIntoViewIfNeeded(); // REAL scroll before the shot
        await anchorBtn.focus();
        mobOpen = await measureOpen(mobCtx, mob,
          `${CANVAS_STUB_ORIGIN}/conversations/${ROOT_CONV}`, stubRequests,
          async (p, np) => ({ mobile: await shot(p, "keyboard-mobile"), newTab: await shot(np, "keyboard-mobile-new-tab") }),
          { keyboard: true }); // REAL Enter on the verified-focused anchor
      }
      // READ-REVOCATION proof (guarded.mjs discipline): the ISOLATED
      // run-owned disposable synthetic ONLY — the scoped DELETE removes the
      // test reader's grants (rae is the ONLY such user; no other user, no
      // services), requiring the grant BEFORE and zero AFTER; then on the
      // SAME reader page the live projection must drop every row, selection
      // and anchor within 10s. The reader context closes right after (the
      // phase finally).
      const grantBefore = await pg.sqlRow(
        `SELECT count(*) FROM membership_grants WHERE forest_id = '${FOREST}' AND actor_id = 'rae'`);
      if (!Array.isArray(grantBefore) || grantBefore[0] !== "1") {
        throw new Error(`rae grants before revocation must be exactly 1: ${JSON.stringify(grantBefore)}`);
      }
      await pg.sql(
        `DELETE FROM membership_grants WHERE forest_id = '${FOREST}' AND actor_id = 'rae'`);
      const grantAfter = await pg.sqlRow(
        `SELECT count(*) FROM membership_grants WHERE forest_id = '${FOREST}' AND actor_id = 'rae'`);
      const revoked = Array.isArray(grantAfter) && grantAfter[0] === "0";
      const emptySurface = await boundedWait(async () => {
        const st = await mob.evaluate(() => ({
          rows: document.querySelectorAll("[data-m2-id]").length,
          selected: document.querySelectorAll("[data-m2-id][data-selected='true']").length,
          anchor: document.querySelectorAll('[data-action="open-conversation"]').length,
        }));
        return st.rows === 0 && st.selected === 0 && st.anchor === 0 ? st : false;
      }, "revoked reader surface empties (no rows/selection/anchor)", { timeoutMs: 10000 });
      ledger.note("m7-open-keyboard-mobile",
        mobBoot.ok && sel.ok && wait.ok && mobOpen.attempted && mobOpen.exactUrl
        && mobOpen.markerBody && mobOpen.openerNull && mobOpen.referrerEmpty
        && mobOpen.newStubRequest && mobOpen.forestPreserved
        && revoked && emptySurface.ok
        && outboundBlocked.length === 0,
        `boot=${JSON.stringify(mobBoot.ok)} selection=${JSON.stringify(sel)} anchor=${JSON.stringify(probe)} ` +
        `open=${JSON.stringify(mobOpen)} ` +
        `revocation: grants=${JSON.stringify(grantBefore)}->${JSON.stringify(grantAfter)} revoked=${revoked} ` +
        `emptySurface=${JSON.stringify(emptySurface.ok ? emptySurface.value : emptySurface.error)} ` +
        `blocked=${JSON.stringify(outboundBlocked.slice(0, 3))}`);
    } catch (err) {
      ledger.note("m7-open-keyboard-mobile", false, `phase fault: ${clip(err?.message ?? err)}`);
    } finally {
      if (mobCtx) await mobCtx.close().catch(() => {});
    }

    // =====================================================================
    // m7-open-stale: switch, genuine multi + clear guard, filter-hidden
    // (n-oak-b is Growing — failed-only HIDES it; n-oak-a is itself Failed
    // and stays), archived honesty, read-only SQL throughout.
    // =====================================================================
    try {
      // (a) REAL switch to n-oak-b -> the anchor targets conv-oak-other.
      const selB = await selectRowViaList(page, STOCK_NODE_B);
      const anchorB = await waitForAnchor(page, STOCK_B_CONV);
      const switchOk = selB.ok && anchorB.wait.ok;

      // (b) GENUINE multi: ctrl+click a SECOND ROOT (n-oak-a) on top of the
      // n-oak-b pin — EXACTLY two selected; the CLEAR guard is a plain REAL
      // re-click back to the single pin. While multi, the anchor MUST BE
      // ABSENT — a named href in multi state is never allowed.
      await page.click(`[data-m2-id="${ROOT_NODE}"]`, { modifiers: ["Control"] });
      const multi = await boundedWait(async () => {
        const ids = await page.evaluate(() =>
          [...document.querySelectorAll("[data-m2-id][data-selected='true']")].map((el) => el.getAttribute("data-m2-id")));
        return ids.length === 2 && ids.includes(STOCK_NODE_B) && ids.includes(ROOT_NODE) ? ids : false;
      }, "genuine multi-selection (ctrl+click second root, EXACTLY two)", { timeoutMs: 8000 });
      const multiAnchor = await openAnchorProbe(page);
      const multiGuard = !multiAnchor.present; // absent — NO named href in multi
      await page.click(`[data-m2-id="${STOCK_NODE_B}"]`); // REAL plain click: single pin again
      const cleared = await boundedWait(async () => {
        const n = await page.evaluate(() =>
          [...document.querySelectorAll("[data-m2-id][data-selected='true']")].length);
        const id = await selectedRowId(page);
        return n === 1 && id === STOCK_NODE_B ? true : false;
      }, "plain click restores the single pin (clear guard)", { timeoutMs: 8000 });

      // (c) Filter-hidden: failed-only APPLIED (n-oak-b Growing is filtered
      // OUT — n-oak-a itself is Failed and stays): committed state via the
      // real summary + absent row; while filter-hidden NO anchor may name
      // the filtered target (absent OR no href); un-filtering restores the
      // SAME exact target.
      const toggle = page.locator(FAILED_TOGGLE);
      await toggle.waitFor({ state: "visible", timeout: 8000 });
      if ((await toggle.getAttribute("aria-pressed")) !== "true") await toggle.click();
      const applied = await boundedWait(async () => {
        const st = await page.evaluate(() => {
          const m = /^(\d+)\s+runs?/.exec((document.querySelector("#filter-summary")?.textContent ?? "").trim());
          const ids = [...document.querySelectorAll("[data-m2-id]")].map((el) => el.getAttribute("data-m2-id"));
          const warn = document.querySelector('[data-testid="hidden-selection"]');
          const wr = warn ? warn.getBoundingClientRect() : null;
          return {
            count: m ? Number(m[1]) : null, ids,
            warningVisible: !!warn && wr.width > 0 && wr.height > 0 && !warn.hasAttribute("hidden"),
          };
        });
        return st.count !== null && st.count < 7 && !st.ids.includes(STOCK_NODE_B) ? st : false;
      }, "failed-only APPLIED (n-oak-b filtered out)", { timeoutMs: 10000 });
      const appliedState = applied.ok ? applied.value : null;
      const hiddenAnchor = await openAnchorProbe(page);
      // While filter-hidden: the warning IS visible AND there is NO anchor
      // or NO retained href whatsoever.
      const hiddenOk = appliedState !== null && appliedState.warningVisible === true
        && (!hiddenAnchor.present || hiddenAnchor.href === null);
      // Clear via the ACTUAL "Clear the hidden selection" button (selection-
      // claims truthful accessible name), then verify ZERO selected rows and
      // no link; reapply afterwards (unfilter + reselect) to prove the exact
      // target restores.
      const clearBtn = page.locator('[data-testid="hidden-selection"]')
        .getByRole("button", { name: /^clear the hidden selection$/i }).first();
      const clearClicked = (await clearBtn.count()) > 0;
      if (clearClicked) await clearBtn.click();
      const afterClear = await boundedWait(async () => {
        const n = await page.evaluate(() =>
          [...document.querySelectorAll("[data-m2-id][data-selected='true']")].length);
        const a = await openAnchorProbe(page);
        return n === 0 && !a.present ? true : false;
      }, "Clear the hidden selection -> zero selected, no link", { timeoutMs: 8000 });
      if ((await toggle.getAttribute("aria-pressed")) === "true") await toggle.click();
      await selectRowViaList(page, STOCK_NODE_B); // reapply the selection
      const restored = await waitForAnchor(page, STOCK_B_CONV);

      // (d) Archived stock conversation: honest measurement — IF an anchor
      // exists for n-oak-old it must name EXACTLY conv-oak-old; the read
      // claims nothing.
      const selOld = await selectRowViaList(page, STOCK_NODE_OLD);
      const anchorOld = await openAnchorProbe(page);
      const oldHonest = !anchorOld.present || anchorOld.visible !== true
        || anchorOld.href === `${CANVAS_STUB_ORIGIN}/conversations/${STOCK_OLD_CONV}`;
      const sqlOldBefore = await pg.conversationRow(STOCK_OLD_CONV);
      const sqlOldAfter = await pg.conversationRow(STOCK_OLD_CONV);
      const sqlUnchanged = Array.isArray(sqlOldBefore) && Array.isArray(sqlOldAfter)
        && JSON.stringify(sqlOldBefore) === JSON.stringify(sqlOldAfter);

      // (e) REAL zoom-slider Home at a POSITIVE n-oak-a selection: require
      // the proper link FIRST, capture the generation, then the native Home
      // key on the REAL slider; wait data-stage=aggregate with a FRESH
      // generation and live rows; NO anchor (or a stale href naming the
      // pre-zoom target) may remain anywhere.
      await selectRowViaList(page, ROOT_NODE);
      const preZoom = await waitForAnchor(page, ROOT_CONV);
      await closeListForGraph(page); // the slider is a GRAPH-mode control
      const genBefore = await page.evaluate(() =>
        document.querySelector('[data-region="progressive"]')?.getAttribute("data-generation") ?? null);
      const slider = page.locator('input[data-action="zoom-slider"]');
      await slider.waitFor({ state: "visible", timeout: 8000 });
      await slider.focus();
      await page.keyboard.press("Home"); // native slider Home = minimum zoom
      const aggregated = await boundedWait(async () => {
        const st = await page.evaluate(() => ({
          stage: document.querySelector('[data-region="progressive"]')?.getAttribute("data-stage") ?? null,
          phase: document.querySelector('[data-region="progressive"]')?.getAttribute("data-phase") ?? null,
          gen: document.querySelector('[data-region="progressive"]')?.getAttribute("data-generation") ?? null,
          rows: document.querySelectorAll("[data-m2-id]").length,
        }));
        return st.stage === "aggregate" && st.phase === "live" && st.rows > 0
          && st.gen !== null && st.gen !== "" && st.gen !== genBefore ? st : false;
      }, "zoom Home -> data-stage=aggregate, phase live, fresh generation, live rows", { timeoutMs: 10000 });
      const zoomAnchor = await openAnchorProbe(page);
      // HARDENED: NO anchor at all after the aggregate zoom — an invisible
      // anchor or a wrong href is NOT permitted.
      const zoomOk = aggregated.ok && preZoom.wait.ok && !zoomAnchor.present;

      ledger.note("m7-open-stale",
        switchOk && multi.ok && multiGuard && cleared.ok
        && applied.ok && hiddenOk && clearClicked && afterClear.ok && restored.wait.ok
        && selOld.ok && oldHonest && sqlUnchanged && zoomOk
        && outboundBlocked.length === 0,
        `switch=${switchOk} multi=${JSON.stringify(multi.ok ? multi.value : multi.error)} multiGuard=${multiGuard} ` +
        `cleared=${cleared.ok} applied=${JSON.stringify(appliedState)} hiddenOk=${hiddenOk} hidden=${JSON.stringify(hiddenAnchor)} ` +
        `clearClicked=${clearClicked} afterClear=${JSON.stringify(afterClear.ok ? "ok" : afterClear.error)} ` +
        `restored=${restored.wait.ok} archived=${JSON.stringify(anchorOld)} oldHonest=${oldHonest} ` +
        `zoom: pre=${preZoom.wait.ok} aggregated=${JSON.stringify(aggregated.ok ? aggregated.value : aggregated.error)} ` +
        `anchor=${JSON.stringify(zoomAnchor)} zoomOk=${zoomOk} ` +
        `sqlUnchanged=${sqlUnchanged} shot=${await shot(page, "stale")}`);
    } catch (err) {
      ledger.note("m7-open-stale", false, `phase fault: ${clip(err?.message ?? err)}`);
    }
  } catch (infraErr) {
    // NO abort escapes: every id records fail-closed with the sanitized
    // fault; the run RETURNS normally.
    for (const id of M7_OPEN_CONVERSATION_IDS) {
      ledger.note(id, false, `prerequisite/infrastructure fault: ${clip(infraErr?.message ?? infraErr)}`);
    }
    return finalizeSafe();
  }

  // Connection safety fact (best-effort).
  try {
    const state = await page?.evaluate(() =>
      document.querySelector("[data-connection]")?.getAttribute("data-connection") ?? "unknown");
    if (state !== "connected") {
      for (const id of M7_OPEN_CONVERSATION_IDS) ledger.note(id, false, `ana connection not settled at sweep: ${state}`);
    }
  } catch { /* best-effort diagnostics only */ }

  contextFacts.stubRequests = stubRequests.map((u) => clip(u, 140));
  contextFacts.wrapperCount = wrapperLog.length;
  contextFacts.outboundBlocked = outboundBlocked;
  return finalizeSafe();

  function finalizeSafe() {
    const summary = ledger.finalize(recorder, runDir);
    summary.contextFacts = contextFacts;
    const summaryPath = path.join(runDir, "open-conversation-summary.json");
    try {
      fs.writeFileSync(summaryPath, JSON.stringify(summary, null, 2));
      summary.summaryPath = summaryPath;
    } catch { /* the recorder verdicts already stand */ }
    return summary;
  }
}

export default runOpenConversation;