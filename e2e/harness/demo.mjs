// DarkForest M5 `demo` e2e case module (M5-M; e2e/m5-demo.md is the contract +
// evidence matrix + decisions). REWORKED static draft (target/verification/
// m5-M-draft2/, superseding m5-M-draft1) after the coordinator review: the
// isolated demo account picker surfaces of [M5-DEMO-CREATOR-20261224-0859]
// decision 1 (retained by [M5-CANVAS-OWNER-20261224-0901]) — L1's server/
// browser implementation (server/m5-demo.md is the DEFINITIVE API/DOM/
// selector contract; every selector below is taken from it / from the actual
// L code: browser/Demo.scala DemoContract + DemoShell, browser/Main.scala
// mountDemo/mountPickerBar/demoSwitch, server/Demo.scala + ServerApp demo
// routes).
//
// STATIC-ONLY authoring: NOT executed in this slot (L2 is the exclusive
// build/test owner and is ACTIVE — no tests, no syntax executors, no app
// launches); the first live run belongs to the coordinator's authorized
// build/e2e slot.
//
// What is REAL in this case (no mocks stand in for the demo):
//   - the REAL darkforest.server.Main JVM started with the explicit
//     DF_DEMO_MODE=synthetic overlay (main.mjs in-memory allowlist; server.mjs)
//     against the run-owned disposable PostgreSQL;
//   - TWO REAL Playwright pages in ONE shared browser context (NOT separate
//     cookies — the demo has NO cookie path at all and NO shared login: the
//     context is created WITHOUT any cookie), each driving the REAL Laminar
//     picker (data-testid="demo-account"; the INITIAL card carries the
//     unselected placeholder option data-testid="demo-account-placeholder")
//     and a REAL same-origin reload;
//   - the REAL binding exchange, the REAL dedicated demo WS upgrade with the
//     ephemeral Sec-WebSocket-Protocol binding, the REAL server-resolved
//     actors (ana/ben/rae from the server allowlist ONLY);
//   - the REAL claim/permission path over the demo sockets (server Membership
//     grants — the picker adds NO grant logic).
//
// DRAFT2 REVIEW CORRECTIONS (coordinator directive; all verified against the
// ACTUAL L code in the checkout at draft time):
//   - the request listener is installed BEFORE the first goto (the
//     no-early-demo-request proof covers the document itself);
//   - the reload proof is a DETERMINISTIC fresh-navigation barrier (sentinel
//     armed before the choice, its disappearance in the FRESH window is the
//     barrier; no "mount meeting" waits, no fixed sleeps);
//   - the picker PERSISTS after the exchange as the independent top bar
//     (.df-demo-bar — L2 fix landed: browser/Main.scala mountPickerBar) and
//     reflects the CURRENT account (the option carries `selected`): the ACTUAL
//     selected value is verified after bind AND after the switch;
//   - the initial picker carries the UNSELECTED placeholder option (value "",
//     data-testid="demo-account-placeholder") so the FIRST real choice is an
//     ACTUAL change event (L2 fix landed: browser/Demo.scala renderPicker);
//   - the dispose-before-clear ORDER IS CONTRACT and LANDED (L2 fix:
//     browser/Main.scala demoSwitch = setStoredAccount -> dispose(root) ->
//     UiState.clear() -> reload; ForestApp.dispose() WRITES the persisted
//     state at the END of teardown) — the draft1 "suspected defect" flag is
//     RESOLVED and the switch id now ASSERTS the cleared state positively;
//   - the pending-command discard proof REUSES the proven
//     holdResultInitScript discipline (e2e/harness/main.mjs): a REAL claim
//     RESULT over the REAL demo socket is held in the page AFTER the server
//     committed (the app never sees it -> the command stays outstanding),
//     the tab is switched with the pending command outstanding, and the FRESH
//     window proves the prior command id is NEVER restored, NEVER replayed
//     and NEVER looked up (sessionStorage-persisted send counters survive the
//     reload; booleans/counts only — no frames, no tokens, no headers);
//   - real socket/subscription teardown is evidenced by a wrapped
//     WebSocket.close() CALL counter (synchronous, deterministic — the
//     close EVENT can race the navigation) plus the fresh-window counters;
//     the unaffected tab is proven by EXACT zero counter deltas;
//   - selection facts are scoped to NODE cards ([data-node][data-selected=
//     "true"]); the plant/other [data-selected] carriers are never counted;
//   - the M2 raw history surface is NODE-keyed: n-oak-a is the root node
//     mapped 1:1 to conv-oak-target (server/M2CoreBridge.scala); the M1
//     history family is conversation-keyed (e2e/harness/main.mjs precedent);
//   - the demo upgrade has NO cookie auth fallback: a synthetic garbage
//     df_session cookie WITHOUT a valid binding is refused 401 (probe below).
//
// R1/R2 LIVE-RUN CORRECTIONS (M5-P1-demo-r1/r2, 2026-12-24; first authorized
// live runs — r1: 9/17 passed, r2: 16/17 — every correction verified against
// the ACTUAL app/server sources, no assertion loosened, no behavior faked):
//   - id 4 (demo-binding-never-stored): the draft asserted localStorage
//     EMPTY, but the mounted app's PRE-EXISTING darkforest.theme persistence
//     (M4Palette — the ORIGINAL key, identical in non-demo mode) is product
//     state, NOT demo state. The assertion is now scoped to demo-namespace
//     ("darkforest.demo") localStorage keys + the boolean binding scan — the
//     demo contract (server/m5-demo.md §4.2) forbids the DEMO PATH from
//     writing global storage, not the app's own frozen behaviour.
//   - demoRawSession: welcome + m2.supported can arrive BACK-TO-BACK in one
//     frame batch — the sequential second nextText waiter missed the
//     already-delivered frame (the missed-message race connectRawM2
//     documents). Replaced with the PROVEN observeFrames handshake
//     (connectRawM2/connectM4 discipline): observer armed BEFORE hello,
//     bounded arrival wait, synthetic-safe failure messages.
//   - id 9 (demo-pending-claim-held-before-switch): the app's pinned
//     observed revision moves ONLY on an explicit refresh/re-selection
//     (Model.select/applyResolvedTarget — "patches never move it"); the
//     id-6-era pin was the FREE rev 7, so the release was sent at a STALE
//     pin and the server answered Conflict (Decision rule 3) — owner/rev
//     never moved, every downstream id (11-15) cascaded. id 9 now RE-PINS
//     (re-select → real re-resolve at the current rev 8, gate re-open wait)
//     before the release. No gate/assertion weakened.
//   - id 14 (demo-other-tab-unaffected, r2): the id checked pageB's sentinel
//     from its OWN selection flow — but that sentinel is CONSUMED by
//     pageB's own legitimate selection reload (the barrier REQUIRES it gone
//     in the fresh window). The "no reload by ana's switch" proof now arms a
//     FRESH sentinel on pageB BEFORE the switch (id-10 block); survival ==
//     pageB untouched. Counter deltas (EXACT zero) unchanged.
//
// EVIDENCE LIMIT (standing): this case NEVER counts as Canvas integration.
// The demo has NO Canvas integration and performs NO Canvas action; the M3
// fake-Canvas stub is NOT started for this case (no DF_M3_* env at all), and
// fake/mock evidence would never satisfy the BLOCKED [M5-CANVAS-OWNER-
// 20261224-0901] Canvas-side enforcement evidence (N workstream) in any case.
//
// Safety envelope (coordinator directive):
//   - loopback + synthetic only; every binding token is held IN MEMORY and is
//     NEVER recorded, logged, written to argv/files or compared across runs —
//     recorded evidence carries grammar/boolean/count facts ONLY;
//   - the storage scans below test storage CONTENTS against the binding
//     grammar and record a BOOLEAN only — never a value;
//   - the in-page probe records ONLY synthetic-safe metadata (command ids of
//     the case's own synthetic commands, counters, booleans) — NEVER event
//     bodies, secrets, tokens, headers, cookies or raw frames;
//   - no credential/cookie/event-body/env access; no private output/retention;
//   - every wait is deadline-bounded over observable state (DOM, SQL, HTTP);
//   - the mode-gate negative control at the END restarts the run-owned JVM
//     with DF_DEMO_MODE REMOVED (server.mjs restart overlay "") — the frozen
//     fail-closed default — and probes the demo paths; nothing else restarts.
import { waitUntil, ensureListViewOpen } from "./browser.mjs";
import { readHistoryRaw } from "./m2.mjs";
import {
  RawWsClient, frameHello, frameCommand, frameClaim, frameHistory,
} from "./wsclient.mjs";

export const FOREST = "main";
// The M1 seed target: free at rev 7 in the synthetic seed (claim-race precedent).
export const TARGET = "conv-oak-target";
// The M2 tree root mapped 1:1 to the target conversation (server/M2CoreBridge
// .scala): the M2 raw history surface is NODE-keyed — NEVER the conversation id.
export const TARGET_NODE = "n-oak-a";
// SyntheticSeed.history(targetConv) carries EXACTLY 3 events (planted/run/failed);
// claim/release are NOT history events, so the row count is stable across the
// case's claim cycle (claim-race/access precedent).
export const TARGET_HISTORY_ROWS = 3;

// The exact evidence-id inventory for the `demo` case (coverage.json list;
// kept in execution order). Every id MUST be recorded EXACTLY ONCE.
export const M5_DEMO_EVIDENCE_IDS = Object.freeze([
  "demo-shell-marker-gated",
  "demo-picker-contract",
  "demo-exchange-strict",
  "demo-binding-never-stored",
  "demo-two-users-concurrent-mount",
  "demo-direct-owner-current-claim",
  "demo-teammate-view-ben",
  "demo-rae-read-only-server-perms",
  "demo-pending-claim-held-before-switch",
  "demo-switch-clears-rebinds",
  "demo-switch-discards-pending-commands",
  "demo-rebound-rae-denied-claim",
  "demo-switch-no-auto-release",
  "demo-other-tab-unaffected",
  "demo-reload-persistence",
  "demo-mode-off-fail-closed",
  "demo-synthetic-no-canvas",
]);

const BINDING_RE = /^dfdemo-[0-9a-f]{32}$/;
const ACCOUNTS = ["ana", "ben", "rae"];
// sessionStorage counter keys owned by THIS case's in-page probe (synthetic
// names; they survive the reload BY DESIGN so the old window's socket/
// subscription facts remain provable in the fresh window).
const WS_CREATED_KEY = "dftest.wsCreated";
const WS_CLOSE_CALLS_KEY = "dftest.wsCloseCalls";
const OUT_COUNTS_KEY = "dftest.outCounts";

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }
function syntheticErr(message) {
  const e = new Error(message);
  e.synthetic = true; // own bounded messages are evidence-safe
  return e;
}

// ---------------------------------------------------------------------------
// The in-page probe (installed BEFORE the first navigation of every demo page):
//   - counts WebSocket CONSTRUCTIONS and close() CALLS (the call counter is
//     synchronous with dispose's connection.disconnect(); the close EVENT can
//     race the reload navigation, so the CALL is the deterministic proof of
//     the old socket/subscription teardown) — persisted in sessionStorage so
//     the FRESH window after a switch reload can still prove it;
//   - counts OUTGOING command/lookupReceipt frames per commandId (synthetic
//     ids only; persisted in sessionStorage) — the pending-discard proof
//     reads these in the fresh window: the prior command id must show EXACTLY
//     one original send, ZERO replays and ZERO lookups;
//   - holds REAL `result` frames for the target conversation while
//     window.__dfHoldResults is true (the PROVEN holdResultInitScript
//     discipline, e2e/harness/main.mjs): the frame is captured as metadata
//     ONLY ({type, commandId, conversationId, outcome} — never a body) and
//     the app NEVER sees it, so the command stays outstanding exactly like a
//     real delayed delivery past a disconnect.
// ONLY booleans/counts/synthetic-safe metadata ever leave the page.
// ---------------------------------------------------------------------------
function demoProbeInitScript() {
  return {
    content:
      "window.__dfHoldResults = false;\n" +
      `window.__dfHoldConvId = ${JSON.stringify(TARGET)};\n` +
      "window.__dfDemoProbe = { held: [] };\n" +
      "(() => {\n" +
      "  const bump = (key) => {\n" +
      "    try {\n" +
      "      sessionStorage.setItem(key, String((Number(sessionStorage.getItem(key)) || 0) + 1));\n" +
      "    } catch (e) { /* storage broken: the counter is evidence, not product state */ }\n" +
      "  };\n" +
      "  const bumpOut = (kind, commandId) => {\n" +
      "    try {\n" +
      "      let m = {};\n" +
      "      try { m = JSON.parse(sessionStorage.getItem('" + OUT_COUNTS_KEY + "') || '{}'); } catch (e) { m = {}; }\n" +
      "      const bucket = m[kind] || (m[kind] = {});\n" +
      "      bucket[commandId] = (bucket[commandId] || 0) + 1;\n" +
      "      sessionStorage.setItem('" + OUT_COUNTS_KEY + "', JSON.stringify(m));\n" +
      "    } catch (e) { /* evidence-only counter */ }\n" +
      "  };\n" +
      "  const Real = window.WebSocket;\n" +
      "  window.WebSocket = new Proxy(Real, {\n" +
      "    construct(target, args) {\n" +
      "      const ws = new target(...args);\n" +
      "      bump('" + WS_CREATED_KEY + "');\n" +
      "      const origSend = ws.send.bind(ws);\n" +
      "      ws.send = (data) => {\n" +
      "        try {\n" +
      "          if (typeof data === 'string') {\n" +
      "            const obj = JSON.parse(data);\n" +
      "            if (obj && obj.type === 'command' && typeof obj.commandId === 'string') {\n" +
      "              bumpOut('command', obj.commandId);\n" +
      "            } else if (obj && obj.type === 'lookupReceipt' && typeof obj.commandId === 'string') {\n" +
      "              bumpOut('lookupReceipt', obj.commandId);\n" +
      "            }\n" +
      "          }\n" +
      "        } catch (e) { /* not JSON: not a command frame */ }\n" +
      "        return origSend(data);\n" +
      "      };\n" +
      "      const origClose = ws.close.bind(ws);\n" +
      "      ws.close = (...a) => { bump('" + WS_CLOSE_CALLS_KEY + "'); return origClose(...a); };\n" +
      "      let inner = null;\n" +
      "      let added = false;\n" +
      "      Object.defineProperty(ws, 'onmessage', {\n" +
      "        configurable: true,\n" +
      "        get() { return inner; },\n" +
      "        set(handler) {\n" +
      "          inner = handler;\n" +
      "          if (added) return;\n" +
      "          added = true;\n" +
      "          ws.addEventListener('message', (event) => {\n" +
      "            if (window.__dfHoldResults && typeof event.data === 'string') {\n" +
      "              try {\n" +
      "                const obj = JSON.parse(event.data);\n" +
      "                if (obj && obj.type === 'result' && obj.outcome === 'claimed' &&\n" +
      "                    (window.__dfHoldConvId == null || obj.conversationId === window.__dfHoldConvId) &&\n" +
      "                    window.__dfDemoProbe.held.length < 8) {\n" +
      "                  window.__dfDemoProbe.held.push({ type: obj.type, commandId: obj.commandId,\n" +
      "                    conversationId: obj.conversationId, outcome: obj.outcome });\n" +
      "                  return; // held: the app never sees this frame\n" +
      "                }\n" +
      "              } catch (e) { /* not JSON / not ours: deliver */ }\n" +
      "            }\n" +
      "            if (typeof inner === 'function') inner.call(ws, event);\n" +
      "          });\n" +
      "        },\n" +
      "      });\n" +
      "      return ws;\n" +
      "    },\n" +
      "  });\n" +
      "})();\n",
  };
}

// ---------------------------------------------------------------------------
// Raw HTTP probes (same-origin discipline; the Origin header is SET explicitly —
// a synthetic foreign value is a header string only, never a connection).
// Binding tokens from exchange responses are grammar-checked IN MEMORY and
// NEVER recorded (counts/booleans only).
// ---------------------------------------------------------------------------
async function demoExchange(server, {
  account = "ana", origin = server.origin, contentType = "application/json",
  body = JSON.stringify({ account }), method = "POST", path = "/dark-forest/demo/session",
} = {}) {
  const headers = {};
  if (origin !== null) headers.Origin = origin;
  if (contentType !== null) headers["Content-Type"] = contentType;
  const res = await fetch(`${server.origin}${path}`, {
    method, headers, body: method === "GET" ? undefined : body,
    signal: AbortSignal.timeout(10000),
  });
  const text = await res.text().catch(() => "");
  let json = null;
  try { json = JSON.parse(text); } catch { /* non-JSON body — status is the evidence */ }
  return {
    status: res.status,
    json,
    setCookie: res.headers.get("set-cookie"),
    text,
  };
}

/**
 * One REAL demo raw session: strict binding exchange (in memory), dedicated
 * demo WS upgrade carrying the binding as the subprotocol, M1/M2 hello, and
 * the welcome frame — whose `actor` is the SERVER-resolved allowlist actor
 * (the direct proof that the socket actor comes from the binding, never from
 * a client label). Returns the open client; the caller closes it.
 */
async function demoRawSession(server, account, { m2 = false, timeoutMs = 10000 } = {}) {
  if (!ACCOUNTS.includes(account)) throw syntheticErr("demo: refusing unknown account");
  const ex = await demoExchange(server, { account });
  if (ex.status !== 200 || !ex.json || !BINDING_RE.test(String(ex.json.binding ?? ""))
      || ex.json.account !== account) {
    throw syntheticErr(`demo: exchange for ${account} failed (status=${ex.status})`);
  }
  const client = await RawWsClient.connect({
    port: server.port,
    path: "/dark-forest/demo/stream",
    origin: server.origin,
    extraHeaders: { "Sec-WebSocket-Protocol": String(ex.json.binding) },
  });
  const clientId = m2
    ? `m2:demo-harness-${account}-${process.pid}-${Date.now()}`
    : `demo-harness-${account}-${process.pid}-${Date.now()}`;
  // PROVEN observer handshake (the connectRawM2/connectM4 discipline): welcome
  // and m2.supported can arrive BACK-TO-BACK in one frame batch — a sequential
  // second nextText waiter would MISS the already-delivered frame (the
  // missed-message race). The continuous observer captures both exactly once,
  // in arrival order, and is installed BEFORE hello.
  const setup = { welcome: null, supported: null };
  const obs = client.observeFrames({
    predicate: (o) => {
      const t = String(o.type ?? "");
      return t === "welcome" || t === "m2.supported";
    },
    onFrame: (o) => {
      if (o.type === "welcome" && o.actor === account && !setup.welcome) setup.welcome = o;
      else if (o.type === "m2.supported" && !setup.supported) setup.supported = o;
    },
    maxPending: 256,
  });
  client.sendText(frameHello(clientId));
  const deadline = Date.now() + timeoutMs;
  while ((!setup.welcome || (m2 && !setup.supported)) && Date.now() < deadline) {
    await sleep(20);
    if (client.closed) break;
  }
  obs.stop();
  if (!setup.welcome) throw syntheticErr(`demo: welcome frame not received for ${account}`);
  if (m2 && !setup.supported) throw syntheticErr(`demo: m2.supported not received for ${account}`);
  return { client, welcome: setup.welcome };
}

/** One M1 claim/release/history-family frame over an open session (wsclient:
 *  frameCommand ALREADY returns a JSON string — never double-encode). */
async function demoCommand(client, commandId, intent, expectType = "result", { timeoutMs = 10000 } = {}) {
  client.sendText(frameCommand(commandId, null, intent));
  const text = await client.nextText(
    (f) => f.type === expectType && f.commandId === commandId, timeoutMs);
  return JSON.parse(text);
}

// ---------------------------------------------------------------------------
// Demo page helpers (server/m5-demo.md §4 selectors; browser/Demo.scala).
// ---------------------------------------------------------------------------

/** Open the demo shell page (picker). NO cookie is ever added: the demo has
 *  no cookie path and this case performs NO shared login. The init script AND
 *  the request listener are installed BEFORE the first goto — the
 *  no-early-demo-request proof covers the document request itself. */
async function openDemoShellPage(context, server, {
  initScript = null, requestLog = null, timeoutMs = 20000,
} = {}) {
  const page = await context.newPage();
  if (initScript) await page.addInitScript(initScript);
  if (requestLog) {
    page.on("request", (req) => {
      const u = req.url();
      // Prefix match (NO trailing slash): the DOCUMENT request itself
      // (/dark-forest/demo) is covered by the listener, alongside every demo
      // child path (/dark-forest/demo/session, /dark-forest/demo/stream).
      if (u.includes("/dark-forest/demo")) requestLog.push(new URL(u).pathname);
    });
  }
  await page.goto(`${server.origin}/dark-forest/demo`, { waitUntil: "domcontentloaded", timeout: timeoutMs });
  await page.waitForSelector('[data-testid="demo-account"]', { timeout: timeoutMs });
  return page;
}

/**
 * Choose an account through the REAL Laminar select with a DETERMINISTIC
 * fresh-navigation barrier: the sentinel is armed BEFORE the choice (if not
 * already armed), the choice triggers the REAL dispose+clear+reload, and the
 * barrier waits until the FRESH window proves the reload (sentinel gone AND
 * the mount counter back at 1 — browser/Main.scala startApp). No "mount
 * meeting" waits, no fixed sleeps; the app-live waits then bound over real
 * observable state.
 */
async function chooseDemoAccount(page, account, { timeoutMs = 30000 } = {}) {
  if (!ACCOUNTS.includes(account)) throw syntheticErr("demo: refusing unknown account");
  await page.evaluate(() => {
    if (window.__dfDemoSentinel === undefined) window.__dfDemoSentinel = "pre-choose";
  });
  try {
    await page.selectOption('[data-testid="demo-account"]', account);
  } catch (err) {
    // The synchronous change handler may begin the reload under the select;
    // the fresh-window barrier below is the authority on whether it happened.
  }
  try {
    await waitUntil(async () => {
      try {
        return await page.evaluate(() =>
          window.__dfDemoSentinel === undefined && window.__dfMountCount === 1);
      } catch {
        return false; // execution context destroyed mid-navigation: retry
      }
    }, "fresh-window navigation barrier (sentinel gone, mount counter 1)", { timeoutMs });
  } catch {
    throw syntheticErr("demo: fresh-window navigation barrier failed");
  }
  await page.waitForSelector('[data-region="progressive"]', { timeout: timeoutMs });
  // M6 navigation: the demo route mounts the SAME ForestApp shell (Main.scala
  // startApp), so on the full-height graph surface the row list is hidden by
  // default — drive the REAL list-view control open before the row wait (a
  // no-op on surfaces that render rows directly). The demo account choose above
  // performed a REAL reload; the control's persisted state is re-established
  // here rather than assumed.
  await ensureListViewOpen(page, { rowSelector: "[data-m2-id]", timeoutMs });
  await page.waitForFunction(
    () => document.querySelectorAll("[data-m2-id]").length > 0,
    undefined, { timeout: timeoutMs });
  await page.waitForSelector('[data-connection="connected"]', { timeout: timeoutMs });
}

/** In-page storage facts ONLY (booleans/counts/allowlisted keys — never a
 *  value, and the binding grammar is tested as a boolean, never recorded). */
function demoStorageProbe() {
  const re = /dfdemo-[0-9a-f]{32}/;
  let bindingPatternFound = false;
  const keys = [];
  for (const store of [sessionStorage, localStorage]) {
    for (let i = 0; i < store.length; i += 1) {
      const k = store.key(i);
      keys.push(k);
      if (re.test(store.getItem(k) ?? "")) bindingPatternFound = true;
    }
  }
  if (re.test(document.cookie)) bindingPatternFound = true;
  // Demo-namespace localStorage keys ONLY (the "darkforest.demo" prefix):
  // the app's PRE-EXISTING product persistence (e.g. the ORIGINAL
  // darkforest.theme key — M4Palette/preferences.js, identical in NON-demo
  // mode) is product state, NOT demo state; the demo contract
  // (server/m5-demo.md §4.2) forbids the DEMO PATH from writing global
  // storage, not the mounted app's own frozen behaviour.
  let localStorageDemoKeyCount = 0;
  for (let i = 0; i < localStorage.length; i += 1) {
    if ((localStorage.key(i) ?? "").startsWith("darkforest.demo")) localStorageDemoKeyCount += 1;
  }
  return {
    storedAccount: sessionStorage.getItem("darkforest.demo.account"),
    uiOwner: sessionStorage.getItem("darkforest.demo.uiOwner"),
    uiStateKeyPresent: sessionStorage.getItem("darkforest.ui") !== null,
    localStorageKeyCount: localStorage.length,
    localStorageDemoKeyCount,
    cookieLength: document.cookie.length,
    sessionStorageKeyCount: sessionStorage.length,
    keys: keys.sort(),
    bindingPatternFound, // BOOLEAN ONLY — the token is never returned/recorded
  };
}

/** The probe's persisted socket/subscription counters (survive the reload). */
async function wsCounters(page) {
  return page.evaluate(([createdKey, closeKey]) => ({
    created: Number(sessionStorage.getItem(createdKey)) || 0,
    closeCalls: Number(sessionStorage.getItem(closeKey)) || 0,
  }), [WS_CREATED_KEY, WS_CLOSE_CALLS_KEY]);
}

/** The picker BAR state (L2 fix: the picker PERSISTS after the exchange as
 *  the independent top bar .df-demo-bar reflecting the CURRENT account). */
function demoBarProbe() {
  const barEl = document.querySelector(".df-demo-bar");
  if (!barEl) return { exists: false };
  const sel = barEl.querySelector('[data-testid="demo-account"]');
  const note = barEl.querySelector('[data-testid="demo-account-note"]');
  const options = sel ? [...sel.options].map((o) => o.value) : [];
  return {
    exists: true,
    value: sel?.value ?? null,
    placeholderAbsent: sel ? !options.includes("") : false,
    optionCount: options.length,
    note: note?.textContent ?? "",
    titleAbsent: barEl.querySelector(".df-demo-title") === null,
  };
}

/** The REAL reload marker: a sentinel set BEFORE the switch must be GONE after
 *  it (a fresh window), and the dev mount counter must be back at 1. */
async function armReloadSentinel(page) {
  await page.evaluate(() => { window.__dfDemoSentinel = "pre-switch"; });
}
async function reloadMarkerGone(page) {
  return page.evaluate(() =>
    window.__dfDemoSentinel === undefined && window.__dfMountCount === 1);
}

async function badgeWait(page, nodeId, expectedRev, expectedOwner, { timeoutMs = 20000 } = {}) {
  return waitUntil(async () => {
    const badge = await page.evaluate((id) => {
      const card = document.querySelector(`[data-node="${id}"]`);
      if (!card) return null;
      const revEl = card.querySelector("[data-claim-rev]");
      const ownerEl = card.querySelector("[data-claim-owner]");
      return {
        rev: revEl ? revEl.getAttribute("data-claim-rev")?.trim() ?? null : null,
        owner: ownerEl ? ownerEl.getAttribute("data-claim-owner") ?? "" : null,
      };
    }, nodeId);
    return !!badge && badge.rev === expectedRev && (badge.owner ?? "") === expectedOwner;
  }, `badge rev=${expectedRev} owner='${expectedOwner}'`, { timeoutMs });
}

async function selectDemoNode(page, nodeId) {
  await page.click(`[data-node="${nodeId}"]`);
  await page.waitForFunction(
    (id) => document.querySelector(`[data-node="${id}"]`)?.getAttribute("data-selected") === "true",
    nodeId, { timeout: 10000 });
}

/** Selection facts scoped to NODE cards ONLY ([data-node] carriers — the
 *  plant/other [data-selected] carriers are NEVER counted). */
async function selectedCardIds(page) {
  return page.evaluate(() =>
    [...document.querySelectorAll('[data-node][data-selected="true"]')]
      .map((el) => el.getAttribute("data-node")));
}

async function isClaimActionDisabled(page) {
  const btn = page.locator('[data-action="claim"]');
  if ((await btn.count()) === 0) return true;
  return page.waitForFunction(
    () => { const el = document.querySelector('[data-action="claim"]'); return !!el && el.disabled; },
    undefined, { timeout: 10000 }).then(() => true, () => false);
}

/**
 * M7 F4 single-shot control probe (claims-test-fix.md §7 discipline): the
 * ownership-aware action group keeps every frozen button MOUNTED and toggles
 * hidden+disabled when the action is not the valid one. A probe NEVER waits
 * on a control the contract says must be hidden — one read, no polling, no
 * forced state, no click. `mounted:false` also satisfies absence (the group
 * keeps buttons mounted today; tolerated defensively, never waited for).
 */
async function controlProbe(page, action) {
  return page.evaluate((act) => {
    const el = document.querySelector(`[data-action="${act}"]`);
    if (!el) return { mounted: false };
    const r = el.getBoundingClientRect();
    return {
      mounted: true,
      hidden: el.hidden === true || el.hasAttribute("hidden"),
      disabled: el.disabled === true,
      laidOut: r.width > 0 && r.height > 0,
    };
  }, action);
}

/** hidden+disabled (or absent) is the contract fact; visible+enabled+laid-out
 *  is the positive fact. */
const controlHidden = (p) => !p.mounted || (p.hidden && p.disabled);
const controlUsable = (p) => p.mounted && !p.hidden && !p.disabled && p.laidOut;

/** M7 F4 refresh-hint probe: the hint is visible ONLY for a stale pin whose
 *  ownership would otherwise be actionable (honest next step — never a false
 *  cause, never on a view-only teammate row). One read, no wait. */
async function refreshHintProbe(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-m7-refresh-hint]");
    if (!el) return { mounted: false };
    return {
      mounted: true,
      hidden: el.hidden === true || el.hasAttribute("hidden"),
      text: (el.textContent ?? "").trim(),
    };
  });
}
const hintShown = (h) => h.mounted && !h.hidden && h.text.length > 0;
const hintHidden = (h) => !h.mounted || h.hidden || h.text.length === 0;

// ---------------------------------------------------------------------------
// SQL facts (read-only; fixed synthetic constants only).
// ---------------------------------------------------------------------------
const targetOwnerRev = async (pg) => {
  const row = await pg.sqlRow(
    `SELECT coalesce(owner_id, ''), claim_rev::text FROM conversations WHERE conversation_id = '${TARGET}'`);
  return row ? { owner: row[0], rev: row[1] } : null;
};
const auditCount = (pg, predicate) =>
  pg.count(`SELECT count(*) FROM audit WHERE forest_id = '${FOREST}' AND ${predicate}`);
const receiptCount = (pg) => pg.count(`SELECT count(*) FROM receipts WHERE forest_id = '${FOREST}'`);
const journalCreateCount = (pg) =>
  pg.count(`SELECT count(*) FROM journal WHERE forest_id = '${FOREST}' AND op = 'create'`);
const creationsCount = (pg) => pg.count(`SELECT count(*) FROM creations WHERE forest_id = '${FOREST}'`);
// ---------------------------------------------------------------------------
// The case.
// ---------------------------------------------------------------------------
export async function runDemoCase({ server, pg, browser, contexts, recorder }) {
  if (typeof server.pid !== "number") {
    throw syntheticErr("demo: server.pid unavailable (server not started?)");
  }

  // ONE shared browser context, NO cookies (the demo has no cookie path and
  // this case performs NO shared login). Fixed viewport/pixel ratio/motion
  // (the M1/M2 determinism discipline) WITHOUT the login cookie injection.
  const context = await browser.newContext({
    viewport: { width: 1280, height: 900 },
    deviceScaleFactor: 1,
    reducedMotion: "reduce",
  });
  contexts.push(context);

  // The request log covers pageA ONLY (the exchange/boot counters below are
  // pageA's). BOTH pages carry the in-page probe (installed BEFORE the first
  // goto): pageA for the hold/pending-discard proof, pageB for the EXACT
  // unaffected-tab counter deltas.
  const demoRequests = [];
  const pageA = await openDemoShellPage(context, server, {
    initScript: demoProbeInitScript(), requestLog: demoRequests,
  });

  // =========================================================================
  // 1. demo-shell-marker-gated — the server-rendered shell carries the mount
  // marker; the NORMAL index never does (the frozen path stays byte-identical:
  // without the marker NO picker, NO demo request and NO subprotocol run).
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      const shell = await fetch(`${server.origin}/dark-forest/demo`, { signal: AbortSignal.timeout(10000) });
      const shellHtml = await shell.text();
      const index = await fetch(`${server.origin}/dark-forest/`, { signal: AbortSignal.timeout(10000) });
      const indexHtml = await index.text();
      const markerOk = shell.status === 200
        && shellHtml.includes('<meta name="darkforest-demo-mode" content="synthetic" />')
        && shellHtml.includes("demo only / not authentication")
        && shellHtml.includes("/dark-forest/main.js");
      const indexOk = index.status === 200 && !indexHtml.includes("darkforest-demo-mode");
      ok = markerOk && indexOk;
      detail = `shell=${shell.status}/marker=${markerOk}; index=${index.status}/noMarker=${indexOk}`;
    } catch (err) {
      detail = `shell probe failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-shell-marker-gated", ok, detail);
  }

  // =========================================================================
  // 2. demo-picker-contract — the REAL Laminar picker (server/m5-demo.md §4.1;
  // browser/Demo.scala renderPicker, L2 fix landed): the INITIAL card carries
  // an UNSELECTED placeholder option (value "", data-testid
  // "demo-account-placeholder", "Choose a demo account") so the FIRST real
  // choice is an ACTUAL change event, then one <option> per predefined account
  // carrying name AND role (data-role), the exact note text, the label — and
  // NO demo request before a choice (the listener was installed BEFORE the
  // goto: the document request itself is covered).
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      const picker = await pageA.evaluate(() => {
        const sel = document.querySelector('[data-testid="demo-account"]');
        if (!sel) return null;
        const options = [...sel.options].map((o) => ({
          value: o.value,
          text: (o.textContent ?? "").trim(),
          role: o.getAttribute("data-role") ?? "",
          testid: o.getAttribute("data-testid") ?? "",
          selected: o.selected === true,
        }));
        const note = document.querySelector('[data-testid="demo-account-note"]');
        const label = document.querySelector('label[for="demo-account-select"]');
        return {
          tag: sel.tagName,
          value: sel.value,
          options,
          note: note?.textContent ?? "",
          label: label?.textContent ?? "",
        };
      });
      const placeholder = picker?.options?.[0];
      const placeholderOk = !!placeholder
        && placeholder.value === "" && placeholder.selected === true
        && placeholder.testid === "demo-account-placeholder"
        && placeholder.text === "Choose a demo account"
        && placeholder.role === "";
      const accountOptionsOk = JSON.stringify(picker?.options?.slice(1) ?? []) === JSON.stringify([
        { value: "ana", text: "Ana — worker", role: "worker", testid: "", selected: false },
        { value: "ben", text: "Ben — worker", role: "worker", testid: "", selected: false },
        { value: "rae", text: "Rae — read-only", role: "read-only", testid: "", selected: false },
      ]);
      // NOTHING is pre-selected: the select's actual value is the empty
      // placeholder (the first real choice is a real change event).
      const noPreselectedAccount = picker?.value === "";
      const noteOk = picker?.note === "demo only / not authentication"
        && picker?.label === "Demo account";
      // NO demo API request before a human chooses (login-page discipline):
      // the listener covers the DOCUMENT request itself, so the pre-choice
      // log must contain EXACTLY the document navigation and NOTHING else.
      const noEarlyRequest = demoRequests.length === 1
        && demoRequests[0] === "/dark-forest/demo";
      ok = !!picker && picker.tag === "SELECT" && picker.options.length === 4
        && placeholderOk && accountOptionsOk && noPreselectedAccount && noteOk && noEarlyRequest;
      detail = `tag=${picker?.tag ?? "n/a"}; options=${picker?.options?.length ?? "n/a"}; ` +
        `placeholder=${placeholderOk}; accountOptions=${accountOptionsOk}; ` +
        `selectValue='${picker?.value ?? "n/a"}'; noteOk=${noteOk}; preEarlyRequests=${demoRequests.length}`;
    } catch (err) {
      detail = `picker probe failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-picker-contract", ok, detail);
  }

  // =========================================================================
  // 3. demo-exchange-strict — the strict same-origin exchange contract
  // (server/m5-demo.md §3.2): exact one-key body, allowlisted account ONLY
  // (role/actor injection is impossible by construction), origin gate,
  // content-type gate, NO Set-Cookie, 405 discipline, fresh distinct binding
  // per exchange. Tokens are grammar-checked IN MEMORY; never recorded.
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      const good = await demoExchange(server, { account: "ana" });
      const grammarOk = good.status === 200 && BINDING_RE.test(String(good.json?.binding ?? ""))
        && good.json?.account === "ana" && good.json?.actor === "ana"
        && good.json?.role === "worker" && Number(good.json?.expiresIn) > 0;
      const noCookie = good.setCookie === null;
      // Role/actor injection: ANY extra key is refused (400).
      const injection = await demoExchange(server, {
        body: JSON.stringify({ account: "ana", role: "admin" }),
      });
      const injectionOk = injection.status === 400;
      // Unknown / non-allowlisted / case-folded accounts: refused (400).
      const unknown = await demoExchange(server, { body: JSON.stringify({ account: "root" }) });
      const caseFold = await demoExchange(server, { body: JSON.stringify({ account: "ANA" }) });
      const unknownOk = unknown.status === 400 && caseFold.status === 400;
      // Origin gate (requiredOrigin=true): missing + foreign => 403.
      const noOrigin = await demoExchange(server, { origin: null });
      const foreignOrigin = await demoExchange(server, { origin: "http://synthetic-foreign.invalid" });
      const originOk = noOrigin.status === 403 && foreignOrigin.status === 403;
      // Content-type + malformed body gates.
      const wrongCt = await demoExchange(server, { contentType: "text/plain" });
      const malformed = await demoExchange(server, { body: "{not json" });
      const bodyOk = wrongCt.status === 415 && malformed.status === 400;
      // 405 discipline on a demo-known path with the wrong method.
      const wrongMethod = await demoExchange(server, { method: "GET", path: "/dark-forest/demo/session", contentType: null });
      const methodOk = wrongMethod.status === 405;
      // A fresh exchange ALWAYS issues a FRESH, distinct binding (grammar +
      // distinctness compared IN MEMORY; the tokens are never recorded).
      const second = await demoExchange(server, { account: "ana" });
      const distinctOk = second.status === 200 && BINDING_RE.test(String(second.json?.binding ?? ""))
        && String(second.json?.binding) !== String(good.json?.binding);
      ok = grammarOk && noCookie && injectionOk && unknownOk && originOk && bodyOk
        && methodOk && distinctOk;
      detail = `grammar=${grammarOk}; noSetCookie=${noCookie}; injection400=${injectionOk}; ` +
        `unknown400=${unknownOk}; origin403=${originOk}; body=${wrongCt.status}/${malformed.status}; ` +
        `method405=${methodOk}; freshBindingDistinct=${distinctOk}`;
    } catch (err) {
      detail = `exchange probe failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-exchange-strict", ok, detail);
  }

  // =========================================================================
  // 4. demo-binding-never-stored + boot: choose ANA through the REAL select
  // (tab-scoped sessionStorage; REAL reload; fresh exchange; the app mounts on
  // the dedicated demo WS). The binding token is held in the page's MEMORY
  // ONLY: no storage/cookie ever carries it (boolean scan, never a value).
  // The picker PERSISTS after the exchange as the independent top bar
  // (.df-demo-bar — L2 fix) reflecting the CURRENT account: the ACTUAL
  // selected value is verified ("ana"), the placeholder is gone in bar mode
  // and the title never rides the bar.
  // =========================================================================
  await chooseDemoAccount(pageA, "ana");
  {
    let ok = false;
    let detail = "";
    try {
      const storage = await pageA.evaluate(demoStorageProbe);
      const bar = await pageA.evaluate(demoBarProbe);
      const mounted = await pageA.locator('[data-region="progressive"]').count();
      const exchangeCount = demoRequests.filter((p) => p === "/dark-forest/demo/session").length;
      ok = storage.storedAccount === "ana"
        && storage.uiOwner === "ana" // DemoContract.syncUiStateOwner records the owner
        && storage.bindingPatternFound === false
        // NO demo-namespace localStorage key: the demo path writes NOTHING to
        // global storage. The app's pre-existing darkforest.theme persistence
        // is product state (identical in non-demo mode), NOT demo state.
        && storage.localStorageDemoKeyCount === 0
        && storage.cookieLength === 0
        && mounted === 1
        && exchangeCount === 1 // exactly ONE exchange for this boot
        && bar.exists && bar.value === "ana" && bar.placeholderAbsent
        && bar.optionCount === 3 && bar.titleAbsent
        && bar.note === "demo only / not authentication";
      detail = `stored=${storage.storedAccount}; uiOwner=${storage.uiOwner}; ` +
        `bindingInStorage=${storage.bindingPatternFound}; ` +
        `localStorageKeys=${storage.localStorageKeyCount}(demo=${storage.localStorageDemoKeyCount}); ` +
        `cookieLen=${storage.cookieLength}; ` +
        `mounted=${mounted}; exchanges=${exchangeCount}; ` +
        `bar=${JSON.stringify(bar)}; keys=${JSON.stringify(storage.keys)}`;
    } catch (err) {
      detail = `storage probe failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-binding-never-stored", ok, detail);
  }

  // =========================================================================
  // 5. demo-two-users-concurrent-mount — Ana/Ben DISTINCT concurrently:
  // second REAL page in the SAME context selects BEN (independent
  // sessionStorage, independent exchange/socket); both apps are live at once;
  // the SERVER-resolved actor of each raw demo socket is the allowlist actor
  // (welcome.actor); an unbound/malformed demo upgrade is refused 401 AND —
  // the NO-COOKIE-FALLBACK proof — a synthetic garbage df_session cookie
  // WITHOUT a valid binding is refused 401 too (the demo overlay never
  // consults cookie auth; server/Demo.scala: the actor comes from the binding
  // ONLY, never from a raw request actor, header, cookie or client role).
  // =========================================================================
  const pageB = await openDemoShellPage(context, server, { initScript: demoProbeInitScript() });
  await chooseDemoAccount(pageB, "ben");
  {
    let ok = false;
    let detail = "";
    let rawAna = null;
    let rawBen = null;
    try {
      rawAna = await demoRawSession(server, "ana");
      rawBen = await demoRawSession(server, "ben");
      const welcomeOk = rawAna.welcome?.actor === "ana" && rawBen.welcome?.actor === "ben";
      const tabsIndependent = (await pageA.evaluate(demoStorageProbe)).storedAccount === "ana"
        && (await pageB.evaluate(demoStorageProbe)).storedAccount === "ben";
      const bothLive = (await pageA.locator('[data-connection="connected"]').count()) === 1
        && (await pageB.locator('[data-connection="connected"]').count()) === 1;
      // Unbound demo upgrade: refused BEFORE any upgrade (401); malformed
      // binding likewise; COOKIE-ONLY (synthetic garbage df_session cookie,
      // no binding): 401 — there is NO cookie auth fallback to consult.
      let unbound = null;
      let malformed = null;
      let cookieOnly = null;
      try {
        await RawWsClient.connect({
          port: server.port, path: "/dark-forest/demo/stream", origin: server.origin,
        });
        unbound = "upgraded";
      } catch (err) { unbound = err?.status ?? "error"; }
      try {
        await RawWsClient.connect({
          port: server.port, path: "/dark-forest/demo/stream", origin: server.origin,
          extraHeaders: { "Sec-WebSocket-Protocol": "dfdemo-not-a-binding" },
        });
        malformed = "upgraded";
      } catch (err) { malformed = err?.status ?? "error"; }
      try {
        await RawWsClient.connect({
          port: server.port, path: "/dark-forest/demo/stream", origin: server.origin,
          cookie: "df_session=synthetic-cookie-not-a-binding",
        });
        cookieOnly = "upgraded";
      } catch (err) { cookieOnly = err?.status ?? "error"; }
      const refusedOk = unbound === 401 && malformed === 401 && cookieOnly === 401;
      ok = !!welcomeOk && tabsIndependent && bothLive && refusedOk;
      detail = `welcomeActors=${rawAna.welcome?.actor}/${rawBen.welcome?.actor}; ` +
        `tabsIndependent=${tabsIndependent}; bothLive=${bothLive}; ` +
        `unbound=${unbound}; malformed=${malformed}; cookieOnly=${cookieOnly}`;
    } catch (err) {
      detail = `concurrent-mount phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    } finally {
      try { rawAna?.client.close(); } catch { /* synchronous close */ }
      try { rawBen?.client.close(); } catch { /* synchronous close */ }
    }
    recorder.record("demo-two-users-concurrent-mount", ok, detail);
  }

  // =========================================================================
  // 6. demo-direct-owner-current-claim — the REAL claim path over the demo
  // sockets: BEN pins the free seed target at rev 7 FIRST; ANA then claims it
  // through her tab's app (server actor = ana from the binding): owner ana
  // rev 8 in BOTH tabs and in SQL. M7 F4: on the ana-OWNED node ben has NO
  // mutation buttons (hidden+disabled, probed single-shot — never clicked), so
  // BEN's claim at his pinned OLD rev 7 rides his REAL demo raw session (strict
  // binding exchange; the welcome actor is server-resolved — the picker is NOT
  // auth) and is a genuine server Conflict (owner shown, rev untouched, draft
  // kept — the pin is never silently re-captured); the UI conflict notice is
  // unreachable by contract, the refusal is proven at the server boundary.
  // =========================================================================
  const auditBeforeClaim = await auditCount(pg, `conversation_id = '${TARGET}'`);
  await selectDemoNode(pageB, TARGET); // pins rev 7 (free) — REAL demo selection
  {
    let ok = false;
    let detail = "";
    let rawBen = null;
    try {
      await selectDemoNode(pageA, TARGET);
      // M7 F4 Claim-free positive: the FREE row offers Claim as the ONE valid
      // mutation (visible+enabled) — the only mutation click this id keeps.
      // Never click a hidden invalid button.
      const claimBtn = pageA.locator('[data-action="claim"]');
      await claimBtn.waitFor({ state: "visible", timeout: 10000 });
      await pageA.waitForFunction(
        () => { const el = document.querySelector('[data-action="claim"]'); return !!el && !el.disabled; },
        undefined, { timeout: 10000 });
      // ben's tab sees the SAME free-row positive before ana acts (single-shot
      // probe — Claim-free for an authorized teammate on a FREE row).
      const benClaimFree = await controlProbe(pageB, "claim");
      await claimBtn.click();
      await badgeWait(pageA, TARGET, "8", "ana");
      await badgeWait(pageB, TARGET, "8", "ana"); // teammate view: owner ana rev 8
      const sql = await targetOwnerRev(pg);
      // M7 F4: ben (teammate) on the ana-OWNED node has NO mutation buttons —
      // single-shot probes, NEVER waits, NEVER clicks. His stale pin (7 vs
      // live 8) keeps the honest Refresh-only ladder (draft kept: the pin is
      // never re-captured silently); view-only ownership shows NO refresh
      // hint (no false cause).
      const benClaim = await controlProbe(pageB, "claim");
      const benRelease = await controlProbe(pageB, "release");
      const benRefresh = await controlProbe(pageB, "refresh-selection");
      const benHint = await refreshHintProbe(pageB);
      // ana's own stale ladder (her pin stays 7 — settle never re-pins):
      // Release hidden+disabled, Refresh valid, honest refresh hint shown.
      const anaRelease = await controlProbe(pageA, "release");
      const anaRefresh = await controlProbe(pageA, "refresh-selection");
      const anaHint = await refreshHintProbe(pageA);
      // Genuine M1 notice for the reachable self-claim (F13 frozen family:
      // /claimed/i — "Claim action: claimed.").
      const anaNoticeOk = await waitUntil(async () => /claimed/i.test(
        (await pageA.locator(".notice:not(.m2-notice)").textContent()) ?? "") ? true : false,
        "ana sees her genuine claim notice", { timeoutMs: 15000 })
        .then(() => true, () => false);
      // ben's conflicting claim at his pinned OLD revision 7 over ben's REAL
      // demo raw session: strict binding exchange + demo WS upgrade — the
      // welcome actor is SERVER-resolved from the binding (the demo picker is
      // NOT auth; identity never comes from a client label, header or cookie).
      // The stale observation against owner ana@8 is a genuine server
      // Conflict (owner shown, revision untouched). The UI conflict notice is
      // unreachable by contract (teammate Claim hidden+disabled) — the
      // refusal is proven at the server boundary.
      rawBen = await demoRawSession(server, "ben");
      const benResult = await demoCommand(
        rawBen.client, "harness-demo-ben-claim-7", frameClaim(TARGET, 7));
      const welcomeOk = rawBen.welcome?.actor === "ben";
      const sqlOk = sql?.owner === "ana" && sql?.rev === "8";
      const auditAfter = await auditCount(pg,
        `conversation_id = '${TARGET}' AND outcome_kind IN ('claimed', 'conflict')`);
      const auditRowsNow = await pg.auditRows();
      const benConflictRow = auditRowsNow.some((r) => r[0] === "ben" && r[1] === TARGET
        && r[3] === "conflict" && r[4] === "8" && r[5] === "8");
      const anaClaimRow = auditRowsNow.some((r) => r[0] === "ana" && r[1] === TARGET
        && r[3] === "claimed" && r[4] === "7" && r[5] === "8");
      // EXACTLY one claimed (ana) + one conflict (ben) — no other effect.
      ok = sqlOk && auditAfter === auditBeforeClaim + 2 && benConflictRow && anaClaimRow
        && welcomeOk
        && benResult.type === "result" && benResult.outcome === "conflict"
        && benResult.observed?.owner === "ana"
        && String(benResult.observed?.claimRev) === "8"
        && controlUsable(benClaimFree)
        && controlHidden(benClaim) && controlHidden(benRelease) && controlUsable(benRefresh)
        && hintHidden(benHint)
        && controlHidden(anaRelease) && controlUsable(anaRefresh) && hintShown(anaHint)
        && anaNoticeOk
        && (await badgeWait(pageA, TARGET, "8", "ana", { timeoutMs: 3000 }).then(() => true, () => false));
      detail = `sql=${JSON.stringify(sql)}; auditDelta=${auditAfter - auditBeforeClaim}; ` +
        `rawOutcome=${benResult.outcome}; rawObserved=${JSON.stringify(benResult.observed ?? null)}; ` +
        `welcomeActor=${rawBen.welcome?.actor ?? null} (binding-resolved; picker NOT auth); ` +
        `benControls free=${JSON.stringify(benClaimFree)} owned=${JSON.stringify(benClaim)} ` +
        `release=${JSON.stringify(benRelease)} refresh=${JSON.stringify(benRefresh)} hint=${JSON.stringify(benHint)}; ` +
        `anaControls release=${JSON.stringify(anaRelease)} refresh=${JSON.stringify(anaRefresh)} hint=${JSON.stringify(anaHint)}; ` +
        `badges=ana(8,ana)/ben-conflict(server-side); uiNotice=ben unreachable-by-contract`;
    } catch (err) {
      detail = `direct-claim phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    } finally {
      try { rawBen?.client.close(); } catch { /* synchronous close */ }
    }
    recorder.record("demo-direct-owner-current-claim", ok, detail);
  }

  // =========================================================================
  // 7. demo-teammate-view-ben — authorized teammate visibility intact: BEN
  // (worker, Read in oak) sees the owned conversation's full authorized
  // history through his own demo-mounted tab; reads change NOTHING.
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      const before = await targetOwnerRev(pg);
      await selectDemoNode(pageB, TARGET);
      await waitUntil(async () =>
        (await pageB.locator("[data-history-row]").count()) === TARGET_HISTORY_ROWS,
        "ben sees the authorized history rows", { timeoutMs: 15000 });
      const after = await targetOwnerRev(pg);
      ok = before?.owner === "ana" && before?.rev === "8"
        && after?.owner === before?.owner && after?.rev === before?.rev;
      detail = `rows=${TARGET_HISTORY_ROWS}; ownerRev=${JSON.stringify(before)}->${JSON.stringify(after)}`;
    } catch (err) {
      detail = `teammate-view phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-teammate-view-ben", ok, detail);
  }

  // =========================================================================
  // 8. demo-rae-read-only-server-perms — Rae (read-only) over her own REAL
  // demo socket: the server resolves her as rae (welcome), she can READ the
  // authorized history of the owned conversation on BOTH raw surfaces — the
  // M2 NODE-keyed history (n-oak-a is the root node mapped 1:1 to
  // conv-oak-target; server/M2CoreBridge.scala — NEVER the conversation id)
  // and the M1 conversation-keyed history family (e2e/harness/main.mjs
  // precedent) — and her claim is `unavailable` WITHOUT owner disclosure (the
  // normal Membership grants — the picker adds NO grant logic and NO client
  // role is ever trusted).
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    let rawRae = null;
    let rawRaeM1 = null;
    try {
      rawRae = await demoRawSession(server, "rae", { m2: true });
      const welcomeOk = rawRae.welcome?.actor === "rae";
      // M2 raw history: NODE-keyed (n-oak-a), exact seed row count.
      const hist = await readHistoryRaw(rawRae.client, { nodeId: TARGET_NODE });
      const m2HistOk = Array.isArray(hist.rows) && hist.rows.length === TARGET_HISTORY_ROWS;
      // M1 raw history: conversation-keyed command family, answer type
      // "history" (main.mjs rawSubmit precedent), exact seed row count.
      rawRaeM1 = await demoRawSession(server, "rae");
      const m1Hist = await demoCommand(rawRaeM1.client, "demo-rae-history-1",
        frameHistory(TARGET), "history");
      const m1HistOk = m1Hist.type === "history"
        && Array.isArray(m1Hist.rows) && m1Hist.rows.length === TARGET_HISTORY_ROWS;
      const claim = await demoCommand(rawRae.client, "demo-rae-claim-1", frameClaim(TARGET, "8"));
      const ownerLeaked = (claim.observed?.owner ?? null) !== null;
      const claimOk = claim.outcome === "unavailable" && !ownerLeaked;
      ok = welcomeOk && m2HistOk && m1HistOk && claimOk;
      detail = `welcome=${rawRae.welcome?.actor}; m2HistRows(${TARGET_NODE})=${hist.rows?.length ?? "n/a"}; ` +
        `m1HistRows(${TARGET})=${m1Hist.rows?.length ?? "n/a"}; ` +
        `claim=${claim.outcome}; ownerLeak=${ownerLeak}`;
    } catch (err) {
      detail = `rae phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    } finally {
      try { rawRae?.client.close(); } catch { /* synchronous close */ }
      try { rawRaeM1?.client.close(); } catch { /* synchronous close */ }
    }
    recorder.record("demo-rae-read-only-server-perms", ok, detail);
  }

  // =========================================================================
  // 9. demo-pending-claim-held-before-switch — the pending-command fixture
  // (coordinator directive: reuse the PROVEN holdResultInitScript discipline,
  // e2e/harness/main.mjs; synthetic M1 command over the REAL demo socket):
  // ANA explicitly releases her rev-8 claim (8->9 — the ONLY release of the
  // case, owner-initiated, never automatic), re-pins at 9, arms the hold and
  // claims: the server COMMITS (owner ana rev 10) while the REAL result frame
  // is held in the page (the app never sees it -> the command stays
  // outstanding, exactly like a real delayed delivery past a disconnect).
  // Evidence: booleans/counts + synthetic-safe metadata ONLY (the held
  // commandId); no frames, bodies, tokens or headers are recorded. The held
  // commandId is captured HERE (in the old window) for the fresh-window
  // discard proof (id 11).
  // =========================================================================
  let heldCommandId = null;
  {
    let ok = false;
    let detail = "";
    try {
      const claimedBefore = await auditCount(pg, `conversation_id = '${TARGET}' AND outcome_kind = 'claimed'`);
      const releasedBefore = await auditCount(pg, `conversation_id = '${TARGET}' AND outcome_kind = 'released'`);
      // RE-PIN FIRST (the app's pinned observed revision moves ONLY on an
      // explicit refresh/re-selection — Model.select/applyResolvedTarget:
      // "patches never move it"): the selection pin left from id 6 is the
      // FREE rev 7, and releasing at a STALE pin is a Conflict (Decision
      // rule 3), never a release. Re-select the row (a REAL re-resolve at
      // the CURRENT rev 8), wait for the release gate to RE-OPEN (the resolve
      // result commits the pin), then release at the current revision.
      await selectDemoNode(pageA, TARGET);
      const relBtn = pageA.locator('[data-action="release"]');
      await relBtn.waitFor({ state: "visible", timeout: 10000 });
      await pageA.waitForFunction(
        () => { const el = document.querySelector('[data-action="release"]'); return !!el && !el.disabled; },
        undefined, { timeout: 10000 });
      await relBtn.click();
      await badgeWait(pageA, TARGET, "9", "");
      // Re-pin at rev 9 (resolve), then arm the hold and claim (9 -> 10).
      await selectDemoNode(pageA, TARGET);
      await pageA.evaluate(() => { window.__dfHoldResults = true; });
      const claimBtn = pageA.locator('[data-action="claim"]');
      await claimBtn.waitFor({ state: "visible", timeout: 10000 });
      await pageA.waitForFunction(
        () => { const el = document.querySelector('[data-action="claim"]'); return !!el && !el.disabled; },
        undefined, { timeout: 10000 });
      await claimBtn.click();
      // The server COMMITTED the claim even though the result is held.
      const sqlCommitted = await waitUntil(async () => {
        const s = await targetOwnerRev(pg);
        return s?.owner === "ana" && s?.rev === "10";
      }, "held claim committed server-side (ana@10)", { timeoutMs: 15000 }).then(() => true, () => false);
      // The held frame metadata (synthetic-safe fields ONLY).
      const held = await pageA.evaluate(() => (window.__dfDemoProbe?.held ?? [])
        .map((h) => ({ commandId: h.commandId, conversationId: h.conversationId, outcome: h.outcome })));
      heldCommandId = held[0]?.commandId ?? null;
      const heldOk = held.length === 1
        && held[0].conversationId === TARGET && held[0].outcome === "claimed"
        && typeof heldCommandId === "string" && heldCommandId.length > 0;
      const claimedAfter = await auditCount(pg, `conversation_id = '${TARGET}' AND outcome_kind = 'claimed'`);
      const releasedAfter = await auditCount(pg, `conversation_id = '${TARGET}' AND outcome_kind = 'released'`);
      // EXACTLY one new claimed (the held commit) + one released (the explicit
      // owner release) — nothing else.
      ok = sqlCommitted && heldOk && claimedAfter === claimedBefore + 1
        && releasedAfter === releasedBefore + 1;
      detail = `committed=${sqlCommitted}; heldCount=${held.length}; heldOutcome=${held[0]?.outcome ?? "n/a"}; ` +
        `heldCommandIdCaptured=${typeof heldCommandId === "string"}; ` +
        `claimedDelta=${claimedAfter - claimedBefore}; releasedDelta=${releasedAfter - releasedBefore}`;
    } catch (err) {
      detail = `pending-hold phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-pending-claim-held-before-switch", ok, detail);
  }

  // =========================================================================
  // 10. demo-switch-clears-rebinds — the switch contract (server/m5-demo.md
  // §4.4; L2 dispose-before-clear ORDER IS CONTRACT, LANDED: demoSwitch =
  // setStoredAccount -> dispose(root) -> UiState.clear() -> reload): choosing
  // RAE on ANA's tab stores the tab-scoped choice, FULLY tears the mount down
  // (the REAL old socket close() is called synchronously by dispose — the
  // wrapped close-call counter proves the teardown; the close EVENT can race
  // the navigation, so the CALL is the deterministic evidence), discards the
  // persisted view state AFTER the teardown save, and performs a REAL
  // same-origin reload (deterministic fresh-navigation barrier). The fresh
  // page rebinds (fresh exchange, fresh binding, fresh connection), the
  // persisted picker bar reflects RAE, and NOTHING of the previous account's
  // view state is restored (no node selection; the persisted darkforest.ui
  // key is ABSENT — clear() ran after dispose's save).
  // =========================================================================
  const auditsBeforeSwitch = await auditCount(pg, `conversation_id = '${TARGET}'`);
  const receiptsBeforeSwitch = await receiptCount(pg);
  const pageBCountersBefore = await wsCounters(pageB); // EXACT unaffected-tab baseline
  const pageACountersBefore = await wsCounters(pageA);
  {
    let ok = false;
    let detail = "";
    try {
      await armReloadSentinel(pageA); // "pre-switch": gone == the REAL reload happened
      // ARM pageB's OWN sentinel BEFORE ana's switch: id 14 proves pageB was
      // NOT reloaded by the switch — its sentinel must SURVIVE. (pageB's own
      // selection reload already consumed its earlier sentinel: the barrier
      // REQUIRES it gone in pageB's fresh window, so the id-14 check must not
      // rely on that consumed one — R1 correction.)
      await armReloadSentinel(pageB);
      await chooseDemoAccount(pageA, "rae"); // REAL select change + REAL reload + rebind
      const storage = await pageA.evaluate(demoStorageProbe);
      const realReload = await reloadMarkerGone(pageA);
      const connected = (await pageA.locator('[data-connection="connected"]').count()) === 1;
      // View state cleared: NO NODE card is selected after the rebind (the
      // previous account's selection must NEVER be restored under rae; the
      // scan is scoped to [data-node] carriers — plant/other [data-selected]
      // carriers are never counted).
      const selected = await selectedCardIds(pageA);
      // The persisted picker bar reflects the CURRENT account (rae).
      const bar = await pageA.evaluate(demoBarProbe);
      // Real socket/subscription teardown + fresh connection (counters are
      // sessionStorage-persisted: they survive the reload).
      const counters = await wsCounters(pageA);
      const teardownOk = counters.closeCalls >= pageACountersBefore.closeCalls + 1
        && counters.created >= pageACountersBefore.created + 1;
      // A fresh exchange ran for the rebind (ana boot + rae rebind).
      const exchangeCount = demoRequests.filter((p) => p === "/dark-forest/demo/session").length;
      ok = storage.storedAccount === "rae"
        && storage.uiOwner === "rae"
        && storage.uiStateKeyPresent === false // dispose(saved) THEN clear() — L2 order
        && storage.bindingPatternFound === false
        && realReload && connected && teardownOk
        && selected.length === 0
        && bar.exists && bar.value === "rae" && bar.placeholderAbsent && bar.optionCount === 3
        && exchangeCount >= 2;
      detail = `stored=${storage.storedAccount}; uiOwner=${storage.uiOwner}; ` +
        `uiKeyPresent=${storage.uiStateKeyPresent}; realReload=${realReload}; connected=${connected}; ` +
        `selectedAfterSwitch=${JSON.stringify(selected)}; bar=${JSON.stringify(bar)}; ` +
        `wsCreated=${pageACountersBefore.created}->${counters.created}; ` +
        `wsCloseCalls=${pageACountersBefore.closeCalls}->${counters.closeCalls}; ` +
        `exchanges=${exchangeCount}`;
    } catch (err) {
      detail = `switch phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-switch-clears-rebinds", ok, detail);
  }

  // =========================================================================
  // 11. demo-switch-discards-pending-commands — the pending-command DISCARD
  // proof in the FRESH window (the hold from id 9 is still outstanding — the
  // app never saw the result): the prior command id must be NEVER restored,
  // NEVER replayed and NEVER looked up. The send counters are
  // sessionStorage-persisted (they survive the reload), so the fresh window
  // proves: EXACTLY one original send of the held command id (the pre-switch
  // claim), ZERO lookupReceipt frames for it (a restored pending command
  // would be looked up on connect — ProtocolClient's reconnect discipline),
  // ZERO replays, and NO residual old commands from the previous account
  // (EXACTLY the three synthetic commands this case ever issued from these
  // tabs: ana's claim, the explicit release, the held claim). The OLD owner
  // STILL HOLDS (ana@10) and the fresh identity is the granted one (rae,
  // connected). Bounded settle re-check: no late restore/lookup appears.
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      const readOut = async () => pageA.evaluate((key) => {
        try { return JSON.parse(sessionStorage.getItem(key) || "{}"); } catch { return {}; }
      }, OUT_COUNTS_KEY);
      const out = await readOut();
      const priorClaimSends = out?.command?.[heldCommandId ?? "__none__"] ?? 0;
      const priorLookups = out?.lookupReceipt?.[heldCommandId ?? "__none__"] ?? 0;
      const totalCommandKeys = Object.keys(out?.command ?? {}).length;
      // Bounded settle: a restored pending command would be looked up on
      // connect; no late frame may appear.
      await sleep(2000);
      const out2 = await readOut();
      const priorClaimSends2 = out2?.command?.[heldCommandId ?? "__none__"] ?? 0;
      const priorLookups2 = out2?.lookupReceipt?.[heldCommandId ?? "__none__"] ?? 0;
      const sql = await targetOwnerRev(pg); // the OLD owner STILL HOLDS
      const connected = (await pageA.locator('[data-connection="connected"]').count()) === 1;
      ok = typeof heldCommandId === "string"
        && priorClaimSends === 1 && priorLookups === 0 && totalCommandKeys === 3
        && priorClaimSends2 === 1 && priorLookups2 === 0
        && sql?.owner === "ana" && sql?.rev === "10"
        && connected;
      detail = `priorSends=${priorClaimSends}->${priorClaimSends2}; ` +
        `priorLookups=${priorLookups}->${priorLookups2}; totalCommandKeys=${totalCommandKeys}; ` +
        `oldOwnerHolds=${JSON.stringify(sql)}; connected=${connected}`;
    } catch (err) {
      detail = `pending-discard phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-switch-discards-pending-commands", ok, detail);
  }

  // =========================================================================
  // 12. demo-rebound-rae-denied-claim — correct GRANT rebinding on the fresh
  // connection: the switched tab is now server-resolved RAE — she can see the
  // owned conversation (read intact) but the claim control is DISABLED and no
  // claim can be issued from her tab (server permissions, not client labels).
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      await selectDemoNode(pageA, TARGET); // rae reads the owned conversation
      await badgeWait(pageA, TARGET, "10", "ana", { timeoutMs: 15000 });
      const disabled = await isClaimActionDisabled(pageA);
      const sql = await targetOwnerRev(pg);
      ok = disabled && sql?.owner === "ana" && sql?.rev === "10";
      detail = `claimDisabled=${disabled}; sql=${JSON.stringify(sql)}`;
    } catch (err) {
      detail = `rae-rebind phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-rebound-rae-denied-claim", ok, detail);
  }

  // =========================================================================
  // 13. demo-switch-no-auto-release — NO automatic release: switching (and
  // the full teardown/reload/rebind) NEVER releases the previous owner's
  // claim — owner ana rev 10, audit and receipts UNCHANGED across the switch.
  // The case's ONLY released audit row is the EXPLICIT owner release of id 9
  // (pre-switch): exactly one, never more.
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      const sql = await targetOwnerRev(pg);
      const auditsAfter = await auditCount(pg, `conversation_id = '${TARGET}'`);
      const receiptsAfter = await receiptCount(pg);
      const releasedTotal = await auditCount(pg, `conversation_id = '${TARGET}' AND outcome_kind = 'released'`);
      ok = sql?.owner === "ana" && sql?.rev === "10"
        && auditsAfter === auditsBeforeSwitch
        && receiptsAfter === receiptsBeforeSwitch
        && releasedTotal === 1; // the explicit owner release only — never automatic
      detail = `sql=${JSON.stringify(sql)}; audits=${auditsBeforeSwitch}->${auditsAfter}; ` +
        `receipts=${receiptsBeforeSwitch}->${receiptsAfter}; releasedTotal=${releasedTotal}`;
    } catch (err) {
      detail = `no-auto-release phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-switch-no-auto-release", ok, detail);
  }

  // =========================================================================
  // 14. demo-other-tab-unaffected — BEN's tab is untouched by ANA's switch:
  // still connected on its OWN socket (EXACT zero socket-counter deltas —
  // no reconnect, no teardown), its own tab-scoped account, NO reload
  // (sentinel intact, mount counter still 1), the persisted bar reflects BEN,
  // and the same visible owner state.
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      const storage = await pageB.evaluate(demoStorageProbe);
      const bar = await pageB.evaluate(demoBarProbe);
      const sentinel = await pageB.evaluate(() => typeof window.__dfDemoSentinel === "string");
      // (the sentinel armed on pageB BEFORE ana's switch must SURVIVE: pageB
      // was NOT reloaded by the switch; a reload would have erased it)
      const mountCount = await pageB.evaluate(() => window.__dfMountCount ?? null);
      const connected = (await pageB.locator('[data-connection="connected"]').count()) === 1;
      const counters = await wsCounters(pageB);
      const untouched = counters.created === pageBCountersBefore.created
        && counters.closeCalls === pageBCountersBefore.closeCalls;
      await badgeWait(pageB, TARGET, "10", "ana", { timeoutMs: 10000 });
      ok = storage.storedAccount === "ben" && sentinel && mountCount === 1 && connected
        && untouched && bar.exists && bar.value === "ben";
      detail = `stored=${storage.storedAccount}; sentinelIntact=${sentinel}; ` +
        `mountCount=${mountCount}; connected=${connected}; untouched=${untouched}; ` +
        `wsCreated=${counters.created}/${pageBCountersBefore.created}; ` +
        `wsCloseCalls=${counters.closeCalls}/${pageBCountersBefore.closeCalls}; bar=${JSON.stringify(bar)}`;
    } catch (err) {
      detail = `other-tab phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-other-tab-unaffected", ok, detail);
  }

  // =========================================================================
  // 15. demo-reload-persistence — RELOAD persistence: BEN's REAL page reload
  // rebinds from the tab-scoped selection (no picker re-choose, no cookie),
  // reconnects on a FRESH exchange, and the claim state is UNCHANGED (no
  // duplicate claim, no release, owner ana rev 10 — the claim survives the
  // reload exactly like across a restart: explicit release only; the case's
  // released-audit total stays at the single explicit owner release).
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      await pageB.reload({ waitUntil: "domcontentloaded" });
      await pageB.waitForSelector('[data-region="progressive"]', { timeout: 30000 });
      // M6 navigation: REAL page reload — the list-view control's persisted
      // state must survive it; re-establish through the REAL UI (no-op when
      // rows render directly) BEFORE the row wait.
      await ensureListViewOpen(pageB, { rowSelector: "[data-m2-id]", timeoutMs: 30000 });
      await pageB.waitForFunction(
        () => document.querySelectorAll("[data-m2-id]").length > 0,
        undefined, { timeout: 30000 });
      await pageB.waitForSelector('[data-connection="connected"]', { timeout: 30000 });
      const storage = await pageB.evaluate(demoStorageProbe);
      await badgeWait(pageB, TARGET, "10", "ana", { timeoutMs: 15000 });
      const sql = await targetOwnerRev(pg);
      const releasedTotal = await auditCount(pg, `conversation_id = '${TARGET}' AND outcome_kind = 'released'`);
      ok = storage.storedAccount === "ben"
        && sql?.owner === "ana" && sql?.rev === "10"
        && releasedTotal === 1;
      detail = `stored=${storage.storedAccount}; sql=${JSON.stringify(sql)}; ` +
        `releasedTotal=${releasedTotal}; rebound=true`;
    } catch (err) {
      detail = `reload-persistence phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-reload-persistence", ok, detail);
  }

  // =========================================================================
  // 16. demo-mode-off-fail-closed — the mode gate (server/m5-demo.md §1):
  // restart the run-owned JVM with DF_DEMO_MODE REMOVED (the frozen
  // fail-closed default; server.mjs restart overlay "") and EVERY demo path
  // 404s (the shell is server-rendered, never a file — no picker fallback);
  // the normal surface is unaffected. LAST interactive id: the pages/sockets
  // are already done with the server.
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      await server.restartWithExtraEnv({ DF_DEMO_MODE: "" });
      const shell = await fetch(`${server.origin}/dark-forest/demo`, { signal: AbortSignal.timeout(10000) });
      const stream = await fetch(`${server.origin}/dark-forest/demo/stream`, { signal: AbortSignal.timeout(10000) });
      const session = await demoExchange(server, { account: "ana" });
      const index = await fetch(`${server.origin}/dark-forest/`, { signal: AbortSignal.timeout(10000) });
      const ready = await fetch(`${server.origin}/dark-forest/ready`, { signal: AbortSignal.timeout(10000) });
      ok = shell.status === 404 && stream.status === 404 && session.status === 404
        && index.status === 200 && ready.status === 200;
      detail = `shell=${shell.status}; stream=${stream.status}; session=${session.status}; ` +
        `index=${index.status}; ready=${ready.status}`;
    } catch (err) {
      detail = `mode-off phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-mode-off-fail-closed", ok, detail);
  }

  // =========================================================================
  // 17. demo-synthetic-no-canvas — EVIDENCE LIMIT, recorded positively: this
  // case performed NO creation and NO Canvas action of ANY kind (the fake-
  // Canvas stub was NEVER started for it; no DF_M3_* env exists): zero
  // creation rows, zero `create` journal rows. A passing mock demo NEVER
  // counts as Canvas integration — the Canvas-side ownership enforcement
  // evidence remains BLOCKED for the N workstream
  // ([M5-CANVAS-OWNER-20261224-0901]).
  // =========================================================================
  {
    let ok = false;
    let detail = "";
    try {
      const creations = await creationsCount(pg);
      const journalCreates = await journalCreateCount(pg);
      ok = creations === 0 && journalCreates === 0;
      detail = `creations=${creations}; journalCreates=${journalCreates}; ` +
        `note=mock demo is NOT Canvas integration (N workstream; evidence limit)`;
    } catch (err) {
      detail = `no-canvas phase failed: ${err?.synthetic ? err.message : (err?.constructor?.name ?? "Error")}`;
    }
    recorder.record("demo-synthetic-no-canvas", ok, detail);
  }
}
