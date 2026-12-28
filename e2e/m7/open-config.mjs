// M7-REOPEN-OPEN-CONVERSATION — C config negative + demo "Open conversation" tests.
//
// ONE FILE: e2e/m7/open-config.mjs. Exports runOpenConfig({server, pg, browser,
// contexts, recorder, runDir, repoRoot, producerToken}) — invoked LAST, after the
// normal tests (which ingest the UUID root canvas:00000000-0000-4000-8000-
// 0000000000c3, conversation = the SAME bare UUID), in a SEPARATE GUARDED
// "m7-open-conversation" context: REAL non-demo M2 stock (the EXISTING stock
// root n-oak-a, conversation conv-oak-target — never mutated) plus the
// isolated DF_DEMO_MODE=synthetic demo shell (same DB across the restart) for
// the mapping cases.
//
//   EXACT evidence ids: m7-open-origin, m7-open-demo-map, m7-open-demo-unmapped.
//
// CONTRACT (task + browser/web/style.css + the IMPLEMENTED feature, verified by
// static read): M7CanvasLinks.scala reads data-canvas-origin / data-canvas-links
// on #dark-forest-root EXACTLY ONCE pre-mount (fail-closed origin validation;
// demo requires an explicit map; linkedDemoExample = demo && id != normalized);
// M6Inspector.scala renders the anchor `.m7-open-conversation`
// (data-action="open-conversation", target=_blank, rel="noopener noreferrer",
// "Open conversation ↗") plus the exact notes "Conversation link unavailable."
// (no target) and "Linked demo example" (demo remap); ForestApp wires
// m7CanvasLinks.target(row.conversation, DemoContract.isDemoShell()).
//
// MECHANICS:
//   * Bootstrap ONLY via #dark-forest-root attributes, injected IN THE LOADER
//     BEFORE MOUNT: context.route intercepts /dark-forest/main.js,
//     route.fetch({maxRedirects: 0})es the real wrapper, PREPENDS a script that
//     sets the attributes, then the REAL dist bundle loads/mounts unchanged.
//   * ROUTES: ONLY the EXACT server.origin (loopback-bound) is ever continued;
//     EVERY other origin is stubbed (fulfilled) — never live. ANY handler error
//     ABORTS the route (never continue-on-catch). The canvas origin is the
//     reserved-TLD stub https://canvas.stub.invalid and the anchor href is
//     READ, never navigated.
//   * SELECTION (every positive AND negative subcase): the REAL List control
//     (LIST_VIEW_SELECTOR from e2e/harness/browser.mjs) is clicked until
//     aria-pressed="true"; the progressive region must reach data-phase="live";
//     the EXACT row [data-m2-id="<node>"] locator is AWAITED visible then
//     clicked (no post-Live count race, no random first match) and
//     data-selected="true" is REQUIRED. Failures THROW (fail-closed). Demo
//     subcases each get a FRESH page (a reused tab keeps Ana in sessionStorage
//     and re-choosing 'ana' may not fire the change/reload).
//   * GATES: positives require the EXACT full URL plus the anchor contract;
//     negatives require NO anchor with ANY href AND the visible exact note
//     "Conversation link unavailable." (never a vacuous no-link).
//
// DEMO CASES (after restartWithExtraEnv DF_DEMO_MODE=synthetic, REAL Ana
// picker): stock distinct map; BOTH UUID map forms on the ingested
// canvas:<uuid> root — bare-UUID key -> distinct target (exact href + visible
// "Linked demo example"), canvas:<uuid> key -> the SAME BARE uuid identity
// (exact href + NO linked note); conflicting UUID aliases (same normalized id,
// different values) -> DISABLED (fail closed, unavailable note); plus the
// unmapped controls: empty map (stock) and MISSING map (UUID root) -> no link.
//
// ── HONEST STATUS / GAPS ────────────────────────────────────────────────────
//  1. runOpenConfig must be WIRED into the guarded runner by the coordinator
//     (this module only exports the function + id list). pg/repoRoot/
//     producerToken are accepted for signature compatibility, unused.
//  2. e2e/harness/demo.mjs's openDemoShellPage/chooseDemoAccount are NOT
//     exported, so the demo shell open + Ana picker barrier is re-implemented
//     here against the same observable contract.
//  3. Demo assumes the ingested UUID root and stock n-oak-a survive the demo
//     restart in the List (same DB); a miss fails closed with evidence.
//  4. Static authoring only — NOT executed/parsed; the first live run is the
//     coordinator's gate. No product/other-file edits.

import fs from "node:fs";
import path from "node:path";
import { waitUntil, makeContext, LIST_VIEW_SELECTOR } from "../harness/browser.mjs";

export const OPEN_CONFIG_EVIDENCE_IDS = Object.freeze([
  "m7-open-origin",
  "m7-open-demo-map",
  "m7-open-demo-unmapped",
]);

// ── constants (contract/fixture-derived; see header) ────────────────────────
const STOCK_NODE = "n-oak-a";                       // EXISTING stock root — never mutated.
const STOCK_CONV = "conv-oak-target";               // its own conversation (SyntheticSeed.targetConv).
const UUID_ROOT_CONV = "00000000-0000-4000-8000-0000000000c3"; // ingested by the normal test.
const UUID_ROOT_NODE = `canvas:${UUID_ROOT_CONV}`; // its List row id (data-m2-id).
const LABEL = "Open conversation ↗";
const DEMO_NOTE = "Linked demo example";
const UNAVAILABLE_NOTE = "Conversation link unavailable.";
const STUB_ORIGIN = "https://canvas.stub.invalid";  // reserved TLD: can never resolve.
const DEMO_LINKED_TARGET = "conv-oak-linked-demo";  // distinct mapped target.
const DEMO_CONFLICT_TARGET = "conv-oak-linked-else"; // second value => conflicting aliases.
const ANCHOR_SEL = '[data-action="open-conversation"]';
const WRAPPER_SEL = ".m7-conversation-action";
const NOTE_SEL = ".m7-conversation-note";
const APP_READY_SEL = '[data-region="progressive"]';
const APP_LIVE_SEL = '[data-region="progressive"][data-phase="live"]';
const PICKER_SEL = '[data-testid="demo-account"]';
const TIMEOUT_MS = 20000;
const EXACT_HREF_RE = /^https:\/\/canvas\.stub\.invalid\/conversations\/[A-Za-z0-9_-]+$/;

// The C config negative set: each value MUST yield no usable link. Matches
// M7CanvasLinks.validateOrigin exactly (`@`/`?`/`#` rejected, path suffix fails
// OriginPattern, non-http/unparseable rejected).
const BAD_ORIGINS = Object.freeze([
  { name: "non-http-ftp", value: "ftp://canvas.example" },
  { name: "non-http-javascript", value: "javascript:alert(1)" },
  { name: "non-http-data", value: "data:text/html,<b>x</b>" },
  { name: "userinfo-credentials", value: "https://ana:secret@canvas.example" },
  { name: "path-suffix", value: "https://canvas.example/app/path" },
  { name: "query-suffix", value: "https://canvas.example/?x=1" },
  { name: "fragment-suffix", value: "https://canvas.example/#frag" },
  { name: "unparseable", value: "not a url at all" },
  { name: "empty-string", value: "" },
]);

// ── small helpers ───────────────────────────────────────────────────────────
function shotDir(runDir) {
  const dir = path.join(runDir, "screenshots");
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

async function shot(page, runDir, name) {
  try {
    fs.writeFileSync(path.join(shotDir(runDir), name), await page.screenshot({ fullPage: false }));
  } catch { /* a screenshot is evidence, never the gate */ }
}

function cleanHeaders(headers) {
  const out = {};
  for (const [k, v] of Object.entries(headers || {})) {
    const lk = k.toLowerCase();
    if (lk === "content-length" || lk === "content-encoding") continue; // body rewritten/decoded.
    out[k] = v;
  }
  return out;
}

async function safeAbort(route) {
  try { await route.abort(); } catch { /* request already gone */ }
}

// The PREPEND script: sets the bootstrap attributes on #dark-forest-root BEFORE
// the wrapper's mountAll() runs (module body order: prepended code first).
// `origin === undefined` => attribute ABSENT (missing-config case); same for links.
function bootstrapScript({ origin, links }) {
  const sets = [];
  if (origin !== undefined) sets.push(`r.setAttribute("data-canvas-origin", ${JSON.stringify(String(origin))});`);
  if (links !== undefined) {
    const v = typeof links === "string" ? links : JSON.stringify(links);
    sets.push(`r.setAttribute("data-canvas-links", ${JSON.stringify(v)});`);
  }
  return `(function(){var r=document.getElementById("dark-forest-root");`
    + `if(r){${sets.join("")}}})();\n`;
}

// ONE handler: ONLY the EXACT server.origin (loopback-bound) continues; every
// other origin is stubbed (NEVER live) — nothing else is allowed; /dark-forest/
// main.js is re-served with the prepended bootstrap after
// route.fetch({maxRedirects: 0}); ANY error ABORTS (never continue-on-catch).
async function installRoutes(context, server, cfg) {
  const serverOrigin = server.origin;
  await context.route("**/*", async (route) => {
    try {
      const url = new URL(route.request().url());
      if (url.origin !== serverOrigin) {
        await route.fulfill({
          status: 200,
          contentType: "text/html; charset=utf-8",
          body: "<!doctype html><meta charset=utf-8><title>blocked</title>non-loopback origin stubbed by e2e (no live access)",
        });
        return;
      }
      if (url.pathname === "/dark-forest/main.js") {
        const resp = await route.fetch({ maxRedirects: 0 });
        const body = await resp.text();
        await route.fulfill({
          status: resp.status(),
          headers: cleanHeaders(resp.headers()),
          body: bootstrapScript(cfg) + body,
        });
        return;
      }
      await route.continue();
    } catch {
      await safeAbort(route);
    }
  });
}

// Read the open-conversation anchor facts (whole-document; robust to the exact
// inspector DOM). Returns {present:false} when nothing renders.
async function readAnchor(page) {
  return page.evaluate(({ aSel, wSel, nSel }) => {
    const a = document.querySelector(aSel);
    const w = document.querySelector(wSel);
    const note = document.querySelector(nSel);
    if (!a && !w) return { present: false };
    const visible = (el) => !!(el && (el.offsetParent !== null || el.getClientRects().length > 0));
    return {
      present: true,
      anchorExists: !!a,
      tag: a ? a.tagName.toLowerCase() : null,
      label: a ? (a.textContent || "").trim() : null,
      href: a ? a.getAttribute("href") : null,
      target: a ? a.getAttribute("target") : null,
      rel: a ? (a.getAttribute("rel") || "") : null,
      dataAction: a ? a.getAttribute("data-action") : null,
      ariaDisabled: a ? a.getAttribute("aria-disabled") : null,
      wrapperDataAvailable: w ? w.getAttribute("data-available") : null,
      noteText: note ? (note.textContent || "").trim() : null,
      noteVisible: visible(note),
    };
  }, { aSel: ANCHOR_SEL, wSel: WRAPPER_SEL, nSel: NOTE_SEL });
}

// A link is USABLE only when it is a real, enabled, http(s) href.
function usableLink(f) {
  if (!f || !f.present || !f.anchorExists) return false;
  if (f.ariaDisabled === "true") return false;
  if (f.wrapperDataAvailable === "false") return false;
  return typeof f.href === "string" && /^https?:\/\//i.test(f.href);
}

// The full anchor contract shared by every POSITIVE gate.
function anchorContract(f) {
  if (!usableLink(f) || f.tag !== "a") return false;
  if (f.label !== LABEL || f.dataAction !== "open-conversation") return false;
  if (f.target !== "_blank") return false;
  const rel = (f.rel || "").split(/\s+/);
  return rel.includes("noopener") && rel.includes("noreferrer");
}

// NEGATIVE gate (every no-link case): NO anchor with ANY href, AND the exact
// honest note visible. Never vacuous: the note proves the selection resolved
// and the product chose the truthful unavailable state.
function negativeExpect(f) {
  if (f && f.anchorExists && f.href) return false; // ANY existing href leaks.
  return Boolean(f) && f.noteVisible === true && f.noteText === UNAVAILABLE_NOTE;
}

// REAL selection driver (every positive AND negative subcase): REAL List
// control until aria-pressed="true", progressive data-phase="live", AWAIT the
// real row locator visible (a post-Live count races the render), click it,
// REQUIRE data-selected="true". Throws.
async function selectRootInList(page, nodeId) {
  const btn = page.locator(LIST_VIEW_SELECTOR).first();
  await btn.waitFor({ state: "visible", timeout: TIMEOUT_MS });
  if ((await btn.getAttribute("aria-pressed")) !== "true") await btn.click();
  await page.waitForFunction(
    (sel) => document.querySelector(sel)?.getAttribute("aria-pressed") === "true",
    LIST_VIEW_SELECTOR, { timeout: TIMEOUT_MS });
  await page.waitForSelector(APP_LIVE_SEL, { timeout: TIMEOUT_MS });
  const row = page.locator(`[data-m2-id="${nodeId}"]:visible`).first();
  await row.waitFor({ state: "visible", timeout: TIMEOUT_MS });
  await row.click();
  await page.waitForSelector(`[data-m2-id="${nodeId}"][data-selected="true"]`, { timeout: TIMEOUT_MS });
}

async function waitApp(page, timeoutMs = TIMEOUT_MS) {
  await page.waitForSelector(APP_READY_SEL, { timeout: timeoutMs });
}

// Run one subcase with real selection + per-subcase evidence/shot; NEVER
// throws out (a thrown gate is a recorded FAIL with the reason).
async function runSubcase(context, server, page, runDir, name, cfg, expectFn, { demo = false, nodeId = STOCK_NODE } = {}) {
  const entry = { name, ok: false, note: "" };
  try {
    await context.unroute("**/*");
    await installRoutes(context, server, cfg);
    const url = demo ? `${server.origin}/dark-forest/demo` : `${server.origin}/dark-forest/`;
    await page.goto(url, { waitUntil: "domcontentloaded", timeout: TIMEOUT_MS });
    if (demo) {
      await page.waitForSelector(PICKER_SEL, { timeout: TIMEOUT_MS });
      await chooseAna(page);
    } else {
      await waitApp(page);
    }
    await selectRootInList(page, nodeId);
    const facts = await readAnchor(page);
    await shot(page, runDir, `open-${demo ? "demo" : "origin"}-${name}.png`);
    entry.ok = expectFn(facts) === true;
    entry.note = entry.ok ? "pass" : `gate-failed:${JSON.stringify(facts).slice(0, 240)}`;
  } catch (err) {
    entry.note = `threw:${String((err && err.message) || err).slice(0, 240)}`;
    await shot(page, runDir, `open-${demo ? "demo" : "origin"}-${name}.png`);
  }
  return entry;
}

function summarize(results) {
  const failed = results.filter((r) => !r.ok).map((r) => r.name);
  const parts = results.map((r) => `${r.name}=${r.ok ? "pass" : `FAIL(${r.note})`}`);
  return `n=${results.length} ${parts.join(" ")}${failed.length ? ` FAILED:[${failed.join(",")}]` : ""}`;
}

// ── non-demo: the C config negative + trusted-origin control ────────────────
async function runOriginPhase({ server, browser, contexts, recorder, runDir }) {
  const results = [];
  let context = null;
  try {
    context = await makeContext(browser, server, "ana"); // REAL auth (ana session cookie).
    contexts.push(context);
    const page = await context.newPage();

    // POSITIVE CONTROL FIRST (proves the mechanism; otherwise every negative
    // below would be vacuous): EXACT full URL for n-oak-a's known conversation
    // + the full anchor contract; then a REPEAT load must reproduce the EXACT
    // same href byte-for-byte (deterministic resolution).
    const exactStockHref = `${STUB_ORIGIN}/conversations/${STOCK_CONV}`;
    const positiveExpect = (f) => anchorContract(f) && f.href === exactStockHref;
    results.push(await runSubcase(context, server, page, runDir, "trusted-origin",
      { origin: STUB_ORIGIN }, positiveExpect));
    const firstHref = results[0].ok ? exactStockHref : null;
    results.push(await runSubcase(context, server, page, runDir, "trusted-origin-repeat",
      { origin: STUB_ORIGIN }, (f) => anchorContract(f) && f.href === firstHref
        && EXACT_HREF_RE.test(f.href || "")));

    // NEGATIVES: missing + each bad origin + malformed links => NO anchor with
    // ANY href AND the visible exact "Conversation link unavailable." note.
    results.push(await runSubcase(context, server, page, runDir, "missing-origin",
      { origin: undefined }, negativeExpect));
    for (const bad of BAD_ORIGINS) {
      results.push(await runSubcase(context, server, page, runDir, bad.name,
        { origin: bad.value }, negativeExpect));
    }
    results.push(await runSubcase(context, server, page, runDir, "malformed-links",
      { origin: STUB_ORIGIN, links: "{not valid json" }, negativeExpect));

    const ok = results.length > 0 && results.every((r) => r.ok);
    recorder.record("m7-open-origin", ok, summarize(results).slice(0, 1900));
    return ok;
  } catch (err) {
    recorder.record("m7-open-origin", false,
      `origin phase threw: ${String((err && err.message) || err)}`.slice(0, 1900));
    return false;
  } finally {
    try { if (context) await context.close(); } catch { /* already closed */ }
  }
}

// ── demo shell helpers (demo.mjs's are NOT exported; same observable contract) ─
// The REAL Ana picker choice + fresh-window barrier (the choice triggers the
// real dispose+clear+reload; the sentinel proves the FRESH window, then the app
// must come live). No fixed sleeps.
async function chooseAna(page, timeoutMs = 30000) {
  await page.evaluate(() => { window.__dfOpenCfgSentinel = "pre-choose"; });
  try { await page.selectOption(PICKER_SEL, "ana"); } catch { /* handler may reload under the select */ }
  await waitUntil(async () => {
    try {
      const fresh = await page.evaluate(() => window.__dfOpenCfgSentinel === undefined);
      const live = await page.evaluate(() => !!document.querySelector('[data-region="progressive"]'));
      return fresh && live;
    } catch { return false; }
  }, "open-config: demo ana chosen + app live", { timeoutMs, pollMs: 200 });
}

// Mapped positive: EXACT href + visible exact "Linked demo example" note.
function mappedExpect(exactHref) {
  return (f) => anchorContract(f) && f.href === exactHref
    && f.noteVisible === true && f.noteText === DEMO_NOTE;
}
// Identity positive: EXACT href and NO linked note (M6Inspector renders the
// bare anchor only when the resolved id equals the normalized source).
function identityExpect(exactHref) {
  return (f) => anchorContract(f) && f.href === exactHref
    && !(f.noteVisible === true && (f.noteText || "").includes(DEMO_NOTE));
}

async function runDemoPhase({ server, browser, contexts, recorder, runDir, id, subcases }) {
  const results = [];
  let context = null;
  try {
    // Demo has NO cookie path; identity comes from the REAL picker exchange.
    context = await browser.newContext({ viewport: { width: 1280, height: 900 }, deviceScaleFactor: 1 });
    contexts.push(context);
    // FRESH page PER SUBCASE: a reused tab keeps Ana in sessionStorage, so
    // re-choosing 'ana' may NOT fire the change/reload barrier — every fresh
    // tab MUST go through the picker itself.
    for (const sc of subcases) {
      const page = await context.newPage();
      try {
        results.push(await runSubcase(context, server, page, runDir, sc.name,
          { origin: STUB_ORIGIN, links: sc.links }, sc.expect, { demo: true, nodeId: sc.nodeId }));
      } finally {
        try { await page.close(); } catch { /* already closed */ }
      }
    }
    const ok = results.length > 0 && results.every((r) => r.ok);
    recorder.record(id, ok, summarize(results).slice(0, 1900));
    return ok;
  } catch (err) {
    recorder.record(id, false, `demo phase threw: ${String((err && err.message) || err)}`.slice(0, 1900));
    return false;
  } finally {
    try { if (context) await context.close(); } catch { /* already closed */ }
  }
}

// ── entry point ─────────────────────────────────────────────────────────────
export async function runOpenConfig({ server, pg, browser, contexts, recorder, runDir, repoRoot, producerToken }) {
  const started = Date.now();
  const summary = { startedAt: new Date().toISOString(), phases: {} };

  // Phase 1 — non-demo C config negative + trusted-origin control (stock root).
  summary.phases.origin = await runOriginPhase({ server, browser, contexts, recorder, runDir });

  // Phase 2 — isolated demo mode via the REAL server restart API (same bound
  // port => server.origin stable; same DB => the ingested UUID root persists).
  let demoOn = false;
  try {
    await server.restartWithExtraEnv({ DF_DEMO_MODE: "synthetic" });
    demoOn = true;
    summary.phases.demoRestart = "synthetic-enabled";
  } catch (err) {
    summary.phases.demoRestart = `restart-FAILED: ${String((err && err.message) || err)}`;
    recorder.record("m7-open-demo-map", false, `demo restart failed: ${String((err && err.message) || err)}`.slice(0, 1900));
    recorder.record("m7-open-demo-unmapped", false, `demo restart failed: ${String((err && err.message) || err)}`.slice(0, 1900));
    // demoOn stays false => the restore below is skipped (nothing was enabled).
  }

  if (demoOn) {
    // MAPPED cases: stock distinct map; BOTH UUID map forms on the ingested
    // canvas:<uuid> root (bare key -> distinct target + note; canvas: key ->
    // SAME BARE uuid identity, exact href, NO linked note); conflicting UUID
    // aliases (same normalized id, different values) -> DISABLED (fail closed).
    summary.phases.demoMap = await runDemoPhase({
      server, browser, contexts, recorder, runDir, id: "m7-open-demo-map",
      subcases: [
        {
          name: "stock-distinct", nodeId: STOCK_NODE,
          links: { [STOCK_CONV]: DEMO_LINKED_TARGET },
          expect: mappedExpect(`${STUB_ORIGIN}/conversations/${DEMO_LINKED_TARGET}`),
        },
        {
          name: "uuid-bare-distinct", nodeId: UUID_ROOT_NODE,
          links: { [UUID_ROOT_CONV]: DEMO_LINKED_TARGET },
          expect: mappedExpect(`${STUB_ORIGIN}/conversations/${DEMO_LINKED_TARGET}`),
        },
        {
          name: "uuid-canvas-identity", nodeId: UUID_ROOT_NODE,
          links: { [`canvas:${UUID_ROOT_CONV}`]: UUID_ROOT_CONV },
          expect: identityExpect(`${STUB_ORIGIN}/conversations/${UUID_ROOT_CONV}`),
        },
        {
          name: "conflicting-aliases", nodeId: UUID_ROOT_NODE,
          links: {
            [UUID_ROOT_CONV]: DEMO_LINKED_TARGET,
            [`canvas:${UUID_ROOT_CONV}`]: DEMO_CONFLICT_TARGET,
          },
          expect: negativeExpect, // Malformed => every target None => unavailable note.
        },
      ],
    });
    // UNMAPPED controls: empty own map (stock) and MISSING map (UUID root) =>
    // demo requires an explicit entry => NO href/link + unavailable note.
    summary.phases.demoUnmapped = await runDemoPhase({
      server, browser, contexts, recorder, runDir, id: "m7-open-demo-unmapped",
      subcases: [
        { name: "stock-empty-map", nodeId: STOCK_NODE, links: {}, expect: negativeExpect },
        { name: "uuid-missing-map", nodeId: UUID_ROOT_NODE, links: undefined, expect: negativeExpect },
      ],
    });
  }

  // Restore: REMOVE the demo switch (RESTART_OVERLAY_REMOVABLE accepts ""), but
  // ONLY if demo was actually enabled. A restore fault must SURFACE (never
  // swallowed) — red on failure, and reflected in the returned verdict.
  let restoreOk = true; // "not-required" (demo never enabled) counts as ok.
  if (demoOn) {
    try {
      await server.restartWithExtraEnv({ DF_DEMO_MODE: "" });
      summary.phases.restore = "demo-removed";
    } catch (err) {
      restoreOk = false;
      summary.phases.restore = `restore-FAILED: ${String((err && err.message) || err)}`;
      if (recorder && typeof recorder.record === "function") {
        recorder.record("m7-open-demo-map", false, `server demo-mode restore FAILED: ${String((err && err.message) || err)}`.slice(0, 1900));
      }
    }
  } else {
    summary.phases.restore = "not-required(demo-never-enabled)";
  }

  summary.elapsedMs = Date.now() - started;
  try { fs.writeFileSync(path.join(runDir, "open-config-summary.json"), JSON.stringify(summary, null, 2)); } catch { /* evidence only */ }
  return {
    ok: Boolean(summary.phases.origin) && Boolean(summary.phases.demoMap) && Boolean(summary.phases.demoUnmapped) && restoreOk,
    detail: `origin=${summary.phases.origin} demoMap=${summary.phases.demoMap} demoUnmapped=${summary.phases.demoUnmapped} restore=${summary.phases.restore} elapsedMs=${summary.elapsedMs}`,
  };
}
