// DarkForest M4 legacy-parity e2e case module (M4-L1 STATIC, Pi-Base-Local;
// PROMOTED from the isolated draft to e2e/harness/legacy.mjs in M4-U3; the
// M4-U4 ARIA tree-key revision promoted here in M4-U5).
// Owned file. Contract + evidence matrix: e2e/m4-legacy.md.
//
// M4-U1 REVISION (authored in the isolated draft target/verification/
// m4-U-draft/..., STATIC ONLY — promoted in M4-U3):
// fixes the six genuine failures of the first real optimized run
// (e2e-20261224T030846Z-seed21627-legacy, 18/24). NO evidence id, assertion
// strength or requirement is weakened; every fix is a harness/fixture
// correctness correction against the actual product sources:
//  1. legacy-search-offwindow-ancestors — the server snapshot ships THREE
//     bands (geometry / labels / overscan, M2Session.buildParts); the merged
//     `rows` include the OVERSCAN prefetch (extendedParams widens the 2/2
//     budget by MaxOverscanRows=32 per side), so the off-window control must
//     read the GEOMETRY band only (the true anchor±budget keyset window) +
//     a non-vacuity check that the hit rides the overscan band.
//  2. legacy-outcome-activity-filters — #filter-summary counts
//     renderRowsCache.length (ForestApp.filterSummaryNow) = the FULL filtered
//     window; the previous phase's clear-filters re-watch was still in
//     flight (transient failed-only count 4). Baseline + deltas now
//     synchronize on the exact membership of an independent raw full-window
//     read (generation-independent, content-verified).
//  3. legacy-keyboard-traversal-zoom — the same transient re-watch evicted
//     the focused row mid-phase (keydown no longer originated inside the
//     band list): the phase now waits for the settled full window first.
//     Home/End are checked via the app's OWN announcement ("Row i of N
//     focused") plus the eventual mounted-row focus; tree keys verify the
//     focused row is foldable BEFORE ArrowRight/Left (page.focus() does not
//     move the app roving Var); the '-' zoom step compares against the
//     PRIOR '+' scale (symmetric), '0' still resets to the baseline.
//  4. legacy-run-info-context-tokens — the fixture posted used+input in ONE
//     event: the ingest layer SKIPS `used` on any event carrying `input`
//     (RunIngest.clockEntries Python rule) and RunInfo rule 3 drops it on
//     identical clocks — `used` was UNREPRESENTABLE. The producer report is
//     split across two events (all four amounts stay exact). The pane read
//     also waited for data-selected only: model.selection lands on the
//     RESOLVE round trip (selectM2Node clears it until then) — the pane now
//     waits until populated before reading.
//  5. legacy-badge-ladder-same-head — the ladder row was re-clicked on
//     EVERY poll (each click resets the selection resolve) and the fixture
//     thresholds left oversized waits. The ladder row is now clicked ONCE,
//     the pane waits until populated, then ONLY the Badge row is polled;
//     fixture clocks give ~7s headroom inside shortened 15s bounded waits
//     (stale at post+8s, possibly-hung at post+8s, stale-wins takeover for
//     the hung row at post+50s); a raw-view cross-check diagnostic separates
//     server-transition gaps from browser-pane gaps. Head-unchanged stays.
//  6. legacy-frozen-clock-projection — production ViewFilter.Last pins the
//     upper bound birth <= frozenNow (ViewFilter.matchesTime), so the
//     future-born relative fixtures are EXCLUDED by design: the exact
//     authorized set is {ROOT_FROZEN, SESSION_FROZEN}; the phase now
//     asserts that exact set + explicit exclusions + the ACTUAL badge
//     strings ("stale" fresh-clock contrast / "" frozen — the wire always
//     carries the badge key, never optional-undefined).
// M4-U2 REVISION (same draft path, STATIC ONLY — three review items;
// promoted in M4-U3):
//  (i) legacy-search-offwindow-ancestors — the M4-U1 overscan-proximity check
//     never proved forest search reaches OUTSIDE the retained bands. The
//     phase now FIRST posts a deterministic beyond-all-bands filler batch
//     (50 owned synthetic oak roots, canvas:f00d0000-…, born T0+1001..T0+1050
//     — strictly between ROOT_FAIL T0+1300 and ROOT_A T0+1000), pushing the
//     ROOT_A subtree ~50 rows down the DFS order so SESSION_OFFWIN sits
//     strictly outside the tiny 2/2 window's ENTIRE bounded snapshot
//     (geometry AND overscan); the search must still return hit + real
//     ancestors (raw + mounted DOM). All 50 fillers must ride the default
//     window (fixture-side non-vacuity). The small geometry-band case stays.
//  (ii) legacy-badge-ladder-same-head — the simultaneous post+8s thresholds
//     let the SEQUENTIAL observations sample the hung row's FINAL state twice
//     (no transition), and neither fixture was guaranteed mounted. Each row
//     is now MOUNTED via its matching server search needle, clicked ONCE, and
//     gated on a MANDATORY resolved-pane baseline Badge='none' before the
//     LIVE change; thresholds are STAGGERED (stale post+9s via contact
//     post-51s, possibly-hung post+19s via progress post-281s, stale-wins
//     takeover post+50s); after each observation the search is cleared and
//     the SAME positive selection identity is waited for. Both rows born in
//     the batch second keep their subtrees inside the ~5-row mounted top
//     slice; born <= contact holds; the progress clock is the independent
//     stall marker (RunInfo rule 4 takes it verbatim).
//  (iii) legacy-keyboard-traversal-zoom — the boundaries are now REAL
//     traversal beyond the mounted slice, never notice-only passes: a
//     bounded ArrowDown loop presses past the initial slice and the focused
//     row must be EXACTLY the raw window row at that index AND mounted;
//     End/Home announcements must carry the EXACT raw window count and the
//     focused row must be EXACTLY the raw window's last/first row; every
//     traversal keydown is guarded to originate inside the band list; the
//     window must be strictly larger than the slice (non-vacuity). The
//     frozen-clock UPPER bound (birth <= frozenNow) is PRESERVED unchanged.
//     legacy-revoke-purge-focus — the post-purge leak scan is broader (ANY
//     canvas: id incl. the fillers, session ids, transcript receipt markers,
//     RunInfo label payload keys) and a POSITIVE post-purge broader-search
//     re-watch (fresh generation, window still empty) is required.
// M4-U3: this revision's FIRST real optimized E2E runs execute in the granted
// build/test slot via `bash tools/engine/m4-gate.sh U3-rN e2e --case legacy
// --seed 21627` (bounded runs, unique slugs, every failure preserved, no
// bypass). The U1/U2 revisions themselves were STATIC-ONLY (never executed in
// their writing slots). M4-U3 CONVERGED: U3-r5 PASSED (rc=0, junit 24/24,
// 0 failures — evidence target/verification/m4-gate-U3-r5).
// M4-U4 REVISION (authored STATIC-ONLY in the isolated draft
// target/verification/m4-U4-draft/..., PROMOTED to live in the M4-U5
// build/test slot; first executed via `bash tools/engine/m4-gate.sh U5-rN e2e
// --case legacy --seed 21627` — ≤4 runs, unique slugs, every failure
// preserved, no bypass):
//  legacy-keyboard-traversal-zoom — the PRODUCTION tree keys were INVERTED
//     relative to the ARIA treeview convention (and relative to the code's own
//     comment): Right FOLDED an expanded branch, Left UNFOLDED a collapsed
//     one. The authorized draft ForestApp.scala fix swaps them to ARIA:
//     Right OPENS a collapsed branch and descends to the FIRST child on an
//     open branch; Left COLLAPSES an expanded branch and returns to the
//     PARENT on a child; leaves / parentless roots no longer move
//     unexpectedly. This harness draft mirrors the new sequence on the ACTUAL
//     mount: wait-for-foldable (U3-r5 gain, PRESERVED), LEFT-collapse
//     (aria-expanded=false + fold control VISIBLE + child ABSENT + folds
//     INCREASED), RIGHT-reopen (aria-expanded=true + child BACK + folds
//     RESTORED), then the optional branch moves (RIGHT-descend-to-first-child,
//     LEFT-return-to-parent) — all gated. Up/Down/Page/Home/End traversal and
//     every other U3-r5 assertion are UNCHANGED.
//
// The `legacy` case: a REAL Playwright functional case against the OPTIMIZED
// app bundle served by the real Scala server, with BOTH M4 synthetic switches
// enabled (DF_M4_MANAGE=synthetic, DF_M4_EXPLAIN=synthetic — dispatcher relay,
// server.mjs EXTRA_ENV_ALLOWLIST addition; see e2e/m4-legacy.md §relay).
// Fixtures enter ONLY through the real producer path (postIngest on the
// mounted /dark-forest/ingest endpoint); PgHarness is used for READ-ONLY
// verification plus ONE scoped synthetic grant-revocation DML statement in
// the final phase (disposable fixture only). Same browser machinery as
// e2e/harness/ingest.mjs (isolated contexts, synthetic test-session cookies,
// SwiftShader software WebGL2, bounded observable waits).
//
// Coverage (docs/dark-forest-e2e.md `legacy` row, complementary — NOT
// duplicating the ingest case's cyclic/duplicate/conflict ids): GL-vs-DOM id
// parity + navigable tree, whole-forest search with an off-window hit +
// context ancestors + hidden non-leak, workspace/time (rolling + custom)/
// failed+unclaimed/outcome/activity filters, view-private folds, retained
// anchor + pinned multi selection (mouse + keyboard), mouse marquee, mobile
// touch indented mode, keyboard traversal across boundaries + keyboard zoom,
// six themes via real pixels + computed styles, badge ladder + rolling filter
// expiry with NO new ingest at the SAME head (default fresh system clock,
// relative timestamps, bounded waits), context usage/token counts + rich
// tool/error/failure/wait diagnostic history, no raw producer ids/evidence,
// NO automatic explanations, revoke purge + accessible focus, and the
// frozen-clock exact projection check (isolated config + separate restart —
// requires the documented server.mjs relay; fails closed without it).
//
// Safety envelope (coordinator directive):
//   - server.origin is validated to be EXACTLY the run-owned
//     http://127.0.0.1:<ephemeral port> origin; anything else refuses to run;
//   - redirects are never followed (postIngest: redirect "manual"); no
//     endpoint is ever read from the environment;
//   - producerToken is ephemeral synthetic and flows ONLY through postIngest
//     headers (never argv, files, reports or recorded details);
//   - every wait is deadline-bounded over OBSERVABLE state (SQL predicates,
//     DOM rows/attributes, GL hit metadata, HTTP statuses) — no sleeps, no
//     time-only positives; a condition that never converges records FAILED
//     (fail-closed, every evidence id always executed);
//   - synthetic fixtures only; no real data, state, logs, env files, keys or
//     credentials; no external service is contacted; no raw frame/trace/log
//     or secret capture (recorded details carry bounded ids/counts/statuses).
import { makeContext, loginCookie, waitUntil, webglCardCheck, TARGET,
  LIST_VIEW_SELECTOR, ensureListViewOpen } from "./browser.mjs";
import {
  openM2App, domRowIds, clickRowById,
  connectRawM2, collectWindowParts, ackFrame,
} from "./m2.mjs";
import { RawWsClient, frameHello, frameCommand, frameClaim } from "./wsclient.mjs";
import { decodePng } from "./png.mjs";
import { postIngest } from "./ingest.mjs";
import path from "node:path";

export const FOREST = "main";
export const T0 = 1700000000; // fixed synthetic epoch seconds (stable fixtures)
export const INGEST_MOUNT = "/dark-forest/ingest"; // mounted endpoint (assignment directive)

// The exact evidence-id inventory for the `legacy` case (integration list for
// e2e/coverage.json + the dispatcher; kept in EXECUTION order). Every id is
// recorded by a LITERAL Recorder.record call in this module (e2e/run
// attestation convention).
export const M4_LEGACY_EVIDENCE_IDS = Object.freeze([
  "legacy-fixture-posted",
  "legacy-gl-dom-tree-parity",
  "legacy-replay-late-outoforder-preserving",
  "legacy-search-offwindow-ancestors",
  "legacy-search-hidden-nonleak",
  "legacy-workspace-filter",
  "legacy-time-rolling",
  "legacy-time-custom",
  "legacy-failed-unclaimed",
  "legacy-outcome-activity-filters",
  "legacy-filter-summary-reset",
  "legacy-keyboard-traversal-zoom",
  "legacy-anchor-selection-pins",
  "legacy-marquee-mouse",
  "legacy-folds-view-private",
  "legacy-mobile-touch-indented",
  "legacy-themes-pixels",
  "legacy-run-info-context-tokens",
  "legacy-rich-history-diagnostics",
  "legacy-no-auto-explanation",
  "legacy-badge-ladder-same-head",
  "legacy-rolling-expiry-same-head",
  "legacy-frozen-clock-projection",
  "legacy-revoke-purge-focus",
]);

// ---------------------------------------------------------------------------
// Synthetic fixture constants (deterministic; canonical lowercase UUIDs).
// Node ids follow the frozen producer shapes (canvas:<uuid> roots, session:
// children). Event ids carry the `leg-` prefix and must NEVER appear in any
// wire frame, DOM text or history data (raw-producer-id non-disclosure).
// ---------------------------------------------------------------------------
const UUID_A = "9f2c6d8a-1e3b-4c5d-9a7f-0b1c2d3e4f5a";
const UUID_OLD = "8e1d5c4b-3a2f-4e6d-8c7b-9a0f1e2d3c4b";
const UUID_FAIL = "7d0c4b3a-2f1e-4d5c-9b8a-6f5e4d3c2b1a";
const UUID_ARCHIVE = "6c9b3a2f-1e0d-4c4b-8a7f-5e4d3c2b1a0f";
const UUID_ROLL = "5b8a2f1e-0d9c-4b3a-7f6e-4d3c2b1a0f9e";
const UUID_ROLL2 = "0c3b7a6f-5e4d-4c2b-9a8f-7e6d5c4b3a21";
const UUID_STALE = "4a7f1e0d-9c8b-4a2f-6f5d-3c2b1a0f9e8d";
const UUID_HUNG = "3f6e0d9c-8b7a-4f1e-5e4c-2b1a0f9e8d7c";
const UUID_STALE2 = "9e8d7c6b-5a4f-4e3d-8c7b-6a5f4e3d2c1b";
const UUID_HUNG2 = "8d7c6b5a-4f3e-4d2c-7b6a-5f4e3d2c1b0a";
const UUID_FROZEN = "2e5d9c8b-7a6f-4e0d-4f3b-1a0f9e8d7c6b";
const UUID_MAPLE2 = "1d4c8b7a-6f5e-4d9c-3e2a-0f9e8d7c6b5a";

const ROOT_A = `canvas:${UUID_A}`;        // oak, T0-era; parents the search/diag children
const ROOT_OLD = `canvas:${UUID_OLD}`;    // oak, T0-era (oldest fixture birth)
const ROOT_FAIL = `canvas:${UUID_FAIL}`;  // oak; failed child
const ROOT_ARCHIVE = `canvas:${UUID_ARCHIVE}`; // oak, archived (hidden) fixture
const ROOT_ROLL = `canvas:${UUID_ROLL}`;  // oak, born now-580s (frozen-set member)
const ROOT_ROLL2 = `canvas:${UUID_ROLL2}`; // oak, born at expiry-phase start-580s
const ROOT_STALE = `canvas:${UUID_STALE}`; // oak, born now-100s (stale badge ladder)
const ROOT_HUNG = `canvas:${UUID_HUNG}`;   // oak, born now-100s (possibly-hung ladder)
const ROOT_STALE2 = `canvas:${UUID_STALE2}`; // oak, born at badge-phase start (live ladder)
const ROOT_HUNG2 = `canvas:${UUID_HUNG2}`;   // oak, born at badge-phase start (live ladder)
const ROOT_FROZEN = `canvas:${UUID_FROZEN}`; // oak, born T_FROZEN-300 (frozen-clock set)
const ROOT_MAPLE = `canvas:${UUID_MAPLE2}`;  // maple — UNAUTHORIZED for ana

const SESSION_OFFWIN = "session:synthetic-legacy-offwin";  // search hit (off-window)
const SESSION_RUN = "session:synthetic-legacy-run";       // running/tool + usage tokens
const SESSION_WAIT = "session:synthetic-legacy-wait";     // waiting + wait timing
const SESSION_OK = "session:synthetic-legacy-ok";         // finished
const SESSION_DIAG = "session:synthetic-legacy-diag";     // rich diagnostic history
const SESSION_FAIL = "session:synthetic-legacy-fail";     // failed outcome
const SESSION_HIDDEN = "session:synthetic-legacy-hidden"; // under the ARCHIVED root
const SESSION_MAPLE = "session:synthetic-legacy-maple";   // under the maple root
const SESSION_ROLL = "session:synthetic-legacy-roll";     // under ROOT_ROLL
const SESSION_ROLL2 = "session:synthetic-legacy-roll2";   // under ROOT_ROLL2 (expiry phase)
const SESSION_STALE = "session:synthetic-legacy-stale";   // running/tool, contact now-45
const SESSION_HUNG = "session:synthetic-legacy-hung";     // running/writing, progress now-280
const SESSION_STALE2 = "session:synthetic-legacy-stale2"; // badge-phase live stale transition
const SESSION_HUNG2 = "session:synthetic-legacy-hung2";   // badge-phase live hung transition
const SESSION_FROZEN = "session:synthetic-legacy-frozen"; // running/tool, contact T_FROZEN-30

const OFFWIN_TOKEN = "SYNTHETIC-OFFWIN-TOKEN-7d3a";
const HIDDEN_TOKEN = "SYNTHETIC-HIDDEN-TOKEN-2b8c";
const MAPLE_TOKEN = "SYNTHETIC-MAPLE-TOKEN-5f6e";
const LEAK_IN_MARKER = "SYNTHETIC-LEGACY-TRANSCRIPT-INPUT-4e7f";
const LEAK_OUT_MARKER = "SYNTHETIC-LEGACY-TRANSCRIPT-OUTPUT-9c1d";
const LEAK_MARKERS = Object.freeze([LEAK_IN_MARKER, LEAK_OUT_MARKER]);

const DIG_A = "a".repeat(64);
const DIG_B = "b".repeat(64);
const DIG_C = "c".repeat(64);
const DIG_D = "d".repeat(64);
// Join-anchor digests: the projection keys the diagnostic joins by the LINKED
// event's own producer id, and Validate requires the linking fields
// (outcome_id / tool_event_id / related) to be 64-hex digests — so the linked
// events themselves carry canonical 64-hex ids and the joins FIRE:
//   DIG_E — the failed-outcome event id == the diagnostic outcome_id;
//   DIG_F — the tool-error event id == the tool-diagnostic tool_event_id;
//   DIG_G — the coordination event id == the wait-timing related.
// DIG_G uses a DIGIT: all six hex LETTERS (a-f) are already DIG_A..DIG_F, and
// a digest must be [a-f0-9]{64} (Validate.isDigest) — "g" is NOT hex.
const DIG_E = "e".repeat(64);
const DIG_F = "f".repeat(64);
const DIG_G = "0".repeat(64);

// Searchable needles: the SERVER haystack is CLOSED over the stable public
// labels (node id / owning conversation / workspace / type / status) — the
// assignment text is NEVER searchable, so every search uses a node-id
// substring, never a fixture token that lives only in a field value.
const SEARCH_OFFWIN = "synthetic-legacy-offwin";
const SEARCH_HIDDEN = "synthetic-legacy-hidden";
const SEARCH_MAPLE = "synthetic-legacy-maple";
const SEARCH_RUN = "synthetic-legacy-run";
const SEARCH_DIAG = "synthetic-legacy-diag";
const SEARCH_ROLL2 = "synthetic-legacy-roll2";
// M4-U2: ladder-mount needles — node-id substrings (the haystack is CLOSED
// over stable public labels; the assignment text is never searchable). Each
// needle matches EXACTLY its ladder fixture row (…-stale2 / …-hung2 are not
// substrings of the first-generation …-stale / …-hung ids).
const SEARCH_STALE2 = "synthetic-legacy-stale2";
const SEARCH_HUNG2 = "synthetic-legacy-hung2";
const SEARCH_REVOKE_PROBE = "synthetic-legacy";

// M4-U2 beyond-all-bands filler batch: 50 deterministic AUTHORIZED oak roots
// born T0+1001..T0+1050 — STRICTLY between ROOT_FAIL (T0+1300) and ROOT_A
// (T0+1000) in birth-DESC order. They push the whole ROOT_A subtree ~50 rows
// DOWN the DFS order, so the unique old child SESSION_OFFWIN ends up strictly
// outside the small initial window's ENTIRE bounded snapshot (the extended
// read for an anchor±budget request reaches only anchor ± (budget +
// MaxOverscanRows 32) per side). The canvas:f00d0000-… prefix is unique
// (no fixture UUID starts with it) so the batch is directly countable on a
// raw window read.
const FILLER_COUNT = 50;
const fillerUuid = (n) => `f00d0000-0000-4000-8000-${String(n).padStart(12, "0")}`;
const fillerRoot = (n) => `canvas:${fillerUuid(n)}`;

const T_FROZEN = T0 + 4000; // frozen-clock value for the isolated projection check
const FAILURE_REASON_CONTEXT = "The request exceeded the model\u2019s context window.";

const PALETTES = Object.freeze(["forest", "gruv-light", "gruv-dark", "paper", "ink", "crt"]);

const ORIGIN_RE = /^http:\/\/127\.0\.0\.1:(\d+)$/;
const SAFE_ID_RE = /^[A-Za-z0-9._:\-]{1,256}$/;
// The leg- convention for ordinary events PLUS the canonical 64-hex digest
// form for the join-anchor events (their ids ARE the link keys).
const EVENT_ID_RE = /^(leg-[a-z0-9\-]{1,64}|[a-f0-9]{64})$/;

/** Validate the run-owned origin: EXACTLY http://127.0.0.1:<ephemeral port>. */
function validatedRunOrigin(server) {
  const origin = server?.origin;
  if (typeof origin !== "string") {
    throw new Error("legacy: server.origin unavailable (server not started?) — refusing to run");
  }
  const m = ORIGIN_RE.exec(origin);
  if (!m) {
    throw new Error(`legacy: server.origin ${JSON.stringify(origin)} is not the run-owned ` +
      "http://127.0.0.1:<ephemeral port> origin — refusing (no env endpoints, no foreign hosts)");
  }
  const port = Number(m[1]);
  if (!(port >= 1024 && port <= 65535)) {
    throw new Error(`legacy: port ${port} is not an ephemeral run-owned port — refusing`);
  }
  if (typeof server.port === "number" && server.port !== port) {
    throw new Error(`legacy: server.port (${server.port}) disagrees with server.origin port (${port})`);
  }
  return origin;
}

function safeId(value) {
  if (!SAFE_ID_RE.test(value)) {
    throw new Error(`legacy: refusing to interpolate unsafe id: ${String(value).slice(0, 60)}`);
  }
  return value;
}

/** Bounded wait that RECORDS a failure instead of throwing (fail-closed, but
 *  every evidence id is always executed/recorded — suite convention). */
async function boundedWait(fn, description, { timeoutMs = 15000, pollMs = 150 } = {}) {
  try {
    const value = await waitUntil(fn, description, { timeoutMs, pollMs });
    return { ok: true, value };
  } catch (err) {
    return { ok: false, error: String(err?.message ?? err).slice(0, 200) };
  }
}

async function pgCount(pg, query) { return pg.count(query); }

// M6 navigation (REAL controls only; never forced, never bypassed): the
// collapsible filter row (#m6-filters) and the native settings dialog. The
// row is opened ONLY through the REAL "Filters" toggle while it reports
// aria-expanded="false"; surfaces without the toggle render the controls
// directly and are left untouched. The palette controls ride the native
// settings dialog behind the REAL gear button; Done (.m6-settings-done)
// closes it.
async function ensureFiltersOpen(page) {
  const btn = page.locator('button[data-action="filters"]');
  if ((await btn.count()) === 0) return;
  if ((await btn.getAttribute("aria-expanded")) === "false") await btn.click();
}

async function openSettingsIfPresent(page) {
  const btn = page.locator('button[data-action="settings"]');
  if ((await btn.count()) === 0) return false; // no dialog: chips render inline
  await btn.click();
  return true;
}

// M6: the filter controls live in a REAL dialog — close it through the REAL
// Done control (.m6-filter-done) before ANY interaction OUTSIDE it (real
// dialog focus/controls in both useful modes). No-op when the dialog is not
// visible or the surface has no dialog; never forced, no predicate changes.
async function ensureFiltersClosed(page) {
  const done = page.locator(".m6-filter-done");
  if ((await done.count()) === 0) return;
  if (await done.isVisible()) await done.click();
}

// F5/M7: the synchronized row view HIDES the graph canvas (style.css
// `.darkforest-screen.m6[data-list-view="true"] .progressive-canvas` ->
// visibility:hidden; the real laid-out rect is kept for geometry only), so
// while the List is open pointer events never reach the canvas (no marquee)
// and the composited screenshot waits forever. Both the GL pixel proof and
// the marquee gesture require the VISIBLE graph. Drive the REAL List control
// to close it and wait the REAL graph contribution (pressed flipped AND the
// screen root no longer list-view AND the canvas computed visible with a
// non-zero laid-out rect) — the same discipline browser.mjs's webglCardCheck
// uses. Real controls only; bounded, fail-closed; never faked, never forced.
// Returns true when the List control is present (the caller then restores the
// accessible List afterwards).
async function enterVisibleGraph(page, { timeoutMs = 15000 } = {}) {
  const btn = page.locator(LIST_VIEW_SELECTOR);
  if ((await btn.count()) === 0) return false; // M1 surface: already the graph
  const mode = await page.evaluate((btnSel) => {
    const b = document.querySelector(btnSel);
    const root = document.querySelector(".darkforest-screen.m6");
    return {
      pressed: b ? b.getAttribute("aria-pressed") : null,
      listViewAttr: root ? root.getAttribute("data-list-view") : null,
    };
  }, LIST_VIEW_SELECTOR);
  const listShown = mode.pressed === "true" || mode.listViewAttr === "true";
  if (listShown) await btn.click(); // REAL control: close the row view
  await page.waitForFunction(({ btnSel }) => {
    const b = document.querySelector(btnSel);
    if (b && b.getAttribute("aria-pressed") === "true") return false;
    const root = document.querySelector(".darkforest-screen.m6");
    if (root && root.getAttribute("data-list-view") === "true") return false;
    const c = document.querySelector("canvas.progressive-canvas");
    if (!c) return false;
    const cs = getComputedStyle(c);
    const r = c.getBoundingClientRect();
    return cs.visibility !== "hidden" && cs.display !== "none" && r.width > 0 && r.height > 0;
  }, { btnSel: LIST_VIEW_SELECTOR }, { timeout: timeoutMs });
  return true;
}

// M7: after a phase has restored the accessible row view, read back the REAL
// restored surface so the verdict can prove it (never assume it): the List
// control is PRESSED, the screen root is in list mode, an ACTUAL tree row is
// laid out and visible (non-zero rect, not visibility:hidden/display:none),
// and the graph canvas is HIDDEN by the row view (style.css
// `.darkforest-screen.m6[data-list-view="true"] .progressive-canvas` ->
// visibility:hidden). Read-only; returns the measured facts (nulls when a
// control is absent). Shared by the parity and marquee phases.
async function readRestoredSurface(page) {
  return page.evaluate(() => {
    const btn = document.querySelector('button[data-action="list-view"]');
    const root = document.querySelector(".darkforest-screen.m6");
    const canvas = document.querySelector("canvas.progressive-canvas");
    let visibleRow = false;
    const vw = window.innerWidth; const vh = window.innerHeight;
    for (const el of document.querySelectorAll("[data-m2-id]")) {
      const r = el.getBoundingClientRect();
      const cs = getComputedStyle(el);
      // M7: the restored visible treeitem must ACTUALLY intersect the viewport
      // (a non-zero rect laid out off-screen is NOT a visible row).
      if (r.width > 0 && r.height > 0 && cs.visibility !== "hidden" && cs.display !== "none"
          && r.bottom > 0 && r.top < vh && r.right > 0 && r.left < vw) {
        visibleRow = true;
        break;
      }
    }
    let canvasHidden = false;
    if (canvas) {
      const cs = getComputedStyle(canvas);
      canvasHidden = cs.visibility === "hidden" || cs.display === "none" || canvas.hidden === true;
    }
    return {
      listPressed: btn ? btn.getAttribute("aria-pressed") : null,
      rootListView: root ? root.getAttribute("data-list-view") : null,
      visibleRow,
      canvasHidden,
    };
  });
}

async function pgBool(pg, query) {
  const out = (await pg.sql(query)).trim();
  if (out !== "t" && out !== "f") {
    throw new Error(`legacy: pgBool expected t/f, got: ${out.slice(0, 80)}`);
  }
  return out === "t";
}

async function pgInt(pg, query) {
  const out = (await pg.sql(query)).trim();
  const n = Number(out);
  if (!Number.isFinite(n)) throw new Error(`legacy: pgInt expected a number, got: ${out.slice(0, 80)}`);
  return n;
}

async function forestsHead(pg) {
  return pgInt(pg, `SELECT head FROM forests WHERE forest_id = '${FOREST}'`);
}

// Node-record predicates over the canonical encodeNode JSON
// ({born, fields:{key:{clock,t,value}}}) — the M3 ingest storage surface.
// born/t are ujson NUMBERS: the exact text rendering of a whole double is an
// implementation detail, so compare NUMERICALLY (double cast), never by
// string equality.
const recordBornText = (born) => `(record::jsonb ->> 'born')::double precision = ${born}`;
const recordFieldClock = (field, tNum, clockKey) =>
  `(record::jsonb -> 'fields' -> '${field}' ->> 't')::double precision = ${tNum} ` +
  `AND record::jsonb -> 'fields' -> '${field}' ->> 'clock' = '${clockKey}'`;
const recordFieldValue = (field, valueKind, value) =>
  `record::jsonb -> 'fields' -> '${field}' -> 'value' ->> 'kind' = '${valueKind}' ` +
  `AND record::jsonb -> 'fields' -> '${field}' -> 'value' ->> 'value' = '${value}'`;

// ---------------------------------------------------------------------------
// Synthetic fixture builders. Every clock is integer-valued; stable roots use
// T0-era seconds, the timer fixtures use seconds RELATIVE to the fresh system
// clock captured at case start (the server runs WITHOUT DF_M4_NOW_SECONDS for
// the main run — default fresh system clock per the assignment).
// ---------------------------------------------------------------------------
function ev(id, node, t, kind, data, extra = {}) {
  if (!EVENT_ID_RE.test(id)) {
    throw new Error(`legacy: event id ${String(id).slice(0, 60)} violates the leg-/digest convention`);
  }
  return { id, node, t, kind, data, ...extra };
}

function stableFixtureBatch() {
  return [
    // ROOT_A (T0+1000) + the search/diagnostic children.
    ev("leg-a-create", ROOT_A, T0 + 1000, "create", { conversation: UUID_A, workspace: "oak" }),
    ev("leg-a-meta", ROOT_A, T0 + 1001, "metadata", { model: "synthetic-model", branch: "synthetic-branch" }),
    ev("leg-offwin-create", SESSION_OFFWIN, T0 + 1010, "create",
      { parent: ROOT_A, assignment: `Re-check ${OFFWIN_TOKEN} before the release` }),
    ev("leg-run-create", SESSION_RUN, T0 + 1200, "create", { parent: ROOT_A }),
    ev("leg-run-state", SESSION_RUN, T0 + 1201, "outcome", { state: "running" }),
    ev("leg-run-act", SESSION_RUN, T0 + 1201, "activity", { activity: "tool" }),
    // M4-U1: the producer report splits across TWO usage events — the
    // ingest layer SKIPS `used` on any event that also carries `input`
    // (RunIngest.clockEntries: "if k == \"used\" and \"input\" in d: continue")
    // and RunInfo rule 3 additionally drops `used` when the used/input
    // clocks are identical; ONE combined event makes `used` UNREPRESENTABLE
    // on the wire. Two events keep all four amounts exact (used clock
    // T0+1202/leg-run-usage, input clock T0+1203/leg-run-usage-io).
    ev("leg-run-usage", SESSION_RUN, T0 + 1202, "usage",
      { used: 12.5, capacity: 100 }),
    ev("leg-run-usage-io", SESSION_RUN, T0 + 1203, "usage",
      { input: 3, output: 7.5 }),
    ev("leg-wait-create", SESSION_WAIT, T0 + 1210, "create", { parent: ROOT_A }),
    ev("leg-wait-state", SESSION_WAIT, T0 + 1211, "outcome", { state: "waiting" }),
    ev("leg-wait-timing", SESSION_WAIT, T0 + 1212, "wait timing",
      { call: DIG_A, related: DIG_B, start: true, timeout_ms: 5000 }),
    ev("leg-ok-create", SESSION_OK, T0 + 1220, "create", { parent: ROOT_A }),
    ev("leg-ok-state", SESSION_OK, T0 + 1221, "outcome", { state: "finished" }),
    // ROOT_FAIL (T0+1300) + the failed child.
    ev("leg-f-create", ROOT_FAIL, T0 + 1300, "create", { conversation: UUID_FAIL, workspace: "oak" }),
    ev("leg-fail-create", SESSION_FAIL, T0 + 1310, "create", { parent: ROOT_FAIL }),
    ev("leg-fail-state", SESSION_FAIL, T0 + 1311, "outcome", { state: "failed" }),
    // Rich diagnostic history child under ROOT_FAIL. FIVE EMITTED rows
    // (create/step/tool error/coordination/outcome) + FOUR JOIN-ONLY events
    // (wait timing x2, tool diagnostic, diagnostic) that the projection
    // ABSORBS onto their linked anchors — Validate keys the joins by the
    // linked event's own id (digest), so the linked events carry canonical
    // 64-hex ids (DIG_E/DIG_F/DIG_G) and every join fires. The wait-timing
    // timeout rides the START event ONLY (WaitTimingShape: timeout requires
    // start=true).
    ev("leg-diag-create", SESSION_DIAG, T0 + 1320, "create", { parent: ROOT_FAIL }),
    ev("leg-diag-step", SESSION_DIAG, T0 + 1321, "step", { step: "tool action" },
      { source_ref: { scope: "tool", call_key: DIG_C } }),
    // Tool error: id = DIG_F — the tool diagnostic below links by tool_event_id
    // = DIG_F, so the tool join (tool_name/tool_reason/exit_code) fires. The
    // transcript stays non-disclosed (markers never surface).
    ev(DIG_F, SESSION_DIAG, T0 + 1322, "tool error", { progress: 1 },
      { transcript: {
        call_key: DIG_D, tool: "Bash", input: LEAK_IN_MARKER, output: LEAK_OUT_MARKER,
        findings: [["synthetic_legacy_finding", "output"]], is_command: true,
      } }),
    // Tool diagnostic (JOIN-ONLY — never emitted): joins onto the DIG_F row.
    ev("leg-diag-tooldiag", SESSION_DIAG, T0 + 1323, "tool diagnostic",
      { tool_event_id: DIG_F, tool_name: "Bash", tool_reason: "The command was not found.",
        exit_code: 1 }),
    // Wait timing pair (JOIN-ONLY): start carries the timeout; related = DIG_G
    // links both sides onto the coordination row below (timeout_ms join).
    ev("leg-diag-wait-start", SESSION_DIAG, T0 + 1324, "wait timing",
      { call: DIG_B, related: DIG_G, start: true, timeout_ms: 1500 }),
    ev("leg-diag-wait-end", SESSION_DIAG, T0 + 1325, "wait timing",
      { call: DIG_B, related: DIG_G, start: false }),
    // Coordination (EMITTED): id = DIG_G — the wait-timing related links the
    // timeout_ms join onto THIS row.
    ev(DIG_G, SESSION_DIAG, T0 + 1326, "coordination",
      { operation: "wait", phase: "in_progress", target: "synthetic coordination target" }),
    // Failed outcome: id = DIG_E — the diagnostic below links by outcome_id =
    // DIG_E, so the failure join (failure_code/failure_reason) fires.
    ev(DIG_E, SESSION_DIAG, T0 + 1327, "outcome", { state: "failed" }),
    // Diagnostic (JOIN-ONLY — never emitted): reason == code.text (Validate)
    // and outcome_id = DIG_E links the failure join onto the DIG_E row.
    ev("leg-diag-failure", SESSION_DIAG, T0 + 1328, "diagnostic",
      { failure_code: "context_limit", failure_reason: FAILURE_REASON_CONTEXT, outcome_id: DIG_E }),
    // ROOT_OLD (T0+10, oldest fixture birth) — off-window control.
    ev("leg-old-create", ROOT_OLD, T0 + 10, "create", { conversation: UUID_OLD, workspace: "oak" }),
    // ROOT_ARCHIVE (T0+1400) + hidden child, archived via metadata.
    ev("leg-arch-create", ROOT_ARCHIVE, T0 + 1400, "create",
      { conversation: UUID_ARCHIVE, workspace: "oak" }),
    ev("leg-hidden-create", SESSION_HIDDEN, T0 + 1410, "create",
      { parent: ROOT_ARCHIVE, assignment: HIDDEN_TOKEN }),
    ev("leg-arch-1", ROOT_ARCHIVE, T0 + 1420, "metadata", { archived: true }),
    // ROOT_MAPLE (maple — unauthorized for ana).
    ev("leg-maple-create", ROOT_MAPLE, T0 + 900, "create",
      { conversation: UUID_MAPLE2, workspace: "maple" }),
    ev("leg-maple-child", SESSION_MAPLE, T0 + 910, "create",
      { parent: ROOT_MAPLE, assignment: MAPLE_TOKEN }),
  ];
}

function timerFixtureBatch(nowSec) {
  return [
    // Frozen-set member: born now-580s (inside a 600s rolling window at case
    // start; it has EXPIRED by the later phases — the frozen-clock expected
    // set still includes it because its birth is in the future of the frozen
    // clock). The dedicated expiry fixture (ROOT_ROLL2) is posted INSIDE the
    // expiry phase with a fresh relative birth (no cross-phase race).
    ev("leg-roll-create", ROOT_ROLL, nowSec - 580, "create", { conversation: UUID_ROLL, workspace: "oak" }),
    ev("leg-roll-child", SESSION_ROLL, nowSec - 579, "create", { parent: ROOT_ROLL }),
    // Stale-badge ladder: running/tool with contact now-45s (core StaleSeconds
    // is 60 — RunInfo.scala); becomes "stale" ~15s later at an unchanged head.
    ev("leg-stale-create", ROOT_STALE, nowSec - 100, "create", { conversation: UUID_STALE, workspace: "oak" }),
    ev("leg-stale-child", SESSION_STALE, nowSec - 99, "create", { parent: ROOT_STALE }),
    ev("leg-stale-state", SESSION_STALE, nowSec - 99, "outcome", { state: "running" }),
    ev("leg-stale-act", SESSION_STALE, nowSec - 98, "activity", { activity: "tool" }),
    ev("leg-stale-contact", SESSION_STALE, nowSec - 45, "activity", { contact: nowSec - 45 }),
    // Possibly-hung ladder: running/writing (activity outside the stale-exempt
    // set) with contact now-10s (fresh) and progress now-280s (STALL 300 —
    // becomes "possibly hung" ~20s later, still inside the stale window).
    ev("leg-hung-create", ROOT_HUNG, nowSec - 100, "create", { conversation: UUID_HUNG, workspace: "oak" }),
    ev("leg-hung-child", SESSION_HUNG, nowSec - 99, "create", { parent: ROOT_HUNG }),
    ev("leg-hung-state", SESSION_HUNG, nowSec - 99, "outcome", { state: "running" }),
    ev("leg-hung-act", SESSION_HUNG, nowSec - 98, "activity", { activity: "writing" }),
    ev("leg-hung-contact", SESSION_HUNG, nowSec - 10, "activity", { contact: nowSec - 10 }),
    ev("leg-hung-progress", SESSION_HUNG, nowSec - 280, "activity", { progress: nowSec - 280 }),
  ];
}

function frozenFixtureBatch() {
  return [
    // Frozen-clock root: born T_FROZEN-300; child running/tool with contact
    // T_FROZEN-30 — FRESH at the frozen clock (30 < 60) and pinned there: the
    // badge must NEVER advance to stale while the clock is frozen.
    ev("leg-frz-create", ROOT_FROZEN, T_FROZEN - 300, "create",
      { conversation: UUID_FROZEN, workspace: "oak" }),
    ev("leg-frz-child", SESSION_FROZEN, T_FROZEN - 299, "create", { parent: ROOT_FROZEN }),
    ev("leg-frz-state", SESSION_FROZEN, T_FROZEN - 299, "outcome", { state: "running" }),
    ev("leg-frz-act", SESSION_FROZEN, T_FROZEN - 298, "activity", { activity: "tool" }),
    ev("leg-frz-contact", SESSION_FROZEN, T_FROZEN - 30, "activity", { contact: T_FROZEN - 30 }),
  ];
}

// ---------------------------------------------------------------------------
// Raw M4-prefixed protocol client (hello clientId `m2:m3:m4:` negotiates the
// read extensions: view-filtered watches, rich history, ONE capabilities
// announcement — wire/m4-contract.md §1/§8, server/m4-reads.md §1). Mirrors
// m2.mjs connectRawM2's handshake discipline (continuous observer installed
// BEFORE hello; no missed-message race) plus the capabilities wait.
// ---------------------------------------------------------------------------
let legacyRawSeq = 0;
export async function connectLegacyRaw(server, actor) {
  const cookie = await loginCookie(server, actor);
  const client = await RawWsClient.connect({
    port: server.port,
    origin: server.origin,
    cookie: `${cookie.name}=${cookie.value}`,
  });
  legacyRawSeq += 1;
  const clientId = `m2:m3:m4:legacy-${actor}-${process.pid}-${legacyRawSeq}-${Date.now() % 100000}`;
  const setup = { welcome: null, supported: null, capabilities: null };
  const obs = client.observeFrames({
    predicate: (o) => {
      const t = String(o.type ?? "");
      return t === "welcome" || t === "m2.supported" || t === "m4.capabilities";
    },
    onFrame: (o) => {
      if (o.type === "welcome" && o.actor === actor && !setup.welcome) setup.welcome = o;
      else if (o.type === "m2.supported" && !setup.supported) setup.supported = o;
      else if (o.type === "m4.capabilities" && !setup.capabilities) setup.capabilities = o;
    },
    maxPending: 256,
  });
  client.sendText(frameHello(clientId));
  const deadline = Date.now() + 10000;
  while ((!setup.welcome || !setup.supported || !setup.capabilities) && Date.now() < deadline) {
    await new Promise((r) => setTimeout(r, 20));
    if (client.closed) break;
  }
  obs.stop();
  if (!setup.welcome) throw new Error("connectLegacyRaw: welcome frame not received");
  if (!setup.supported) throw new Error("connectLegacyRaw: m2.supported frame not received");
  if (!setup.capabilities) {
    throw new Error("connectLegacyRaw: m4.capabilities never announced — the server was NOT " +
      "started with the M4 synthetic switches / m2:m3:m4: negotiation (relay gap)");
  }
  return { client, welcome: setup.welcome, supported: setup.supported, capabilities: setup.capabilities };
}

/** One view-filtered window read over an M4 client (the SERVER-SIDE full-scope
 *  filter path: the view rides the watch; ancestors come back as real rows).
 *  Exact FIFO credit ACK discipline (m2.mjs watchWindowRaw parity). */
export async function viewWindowRead(client, view, opts = {}) {
  const subId = opts.subId ?? `lwin-${process.pid}-${legacyRawSeq}-${Date.now() % 100000}`;
  const generation = String(opts.generation ?? "1");
  const frame = {
    v: 1, type: "m2.watch", subId, generation,
    anchor: opts.anchor ?? null,
    before: opts.before ?? 80,
    after: opts.after ?? 80,
    depth: opts.depth ?? 32,
    layout: opts.layout ?? "workspace-v1",
    stage: opts.stage ?? "full",
    folds: opts.folds ?? [],
    view, // ALL seven State fields required (wire/m4-contract.md §8.2)
  };
  const frameText = JSON.stringify(frame);
  client.sendText(frameText);
  const page = await collectWindowParts(client, subId, generation, opts.timeoutMs ?? 15000);
  for (let i = 0; i < page.frames.length; i++) {
    const f = page.frames[i];
    if (f.type === "m2.opened" || f.type === "m2.chunk") {
      await ackFrame(client, subId, generation, f.watermark, page.rawTexts[i]);
    }
  }
  return { subId, generation, frameText, ...page };
}

/** The default (all-fields-present) view state for raw reads. */
function defaultView(overrides = {}) {
  return {
    search: "",
    excludedWorkspaces: [],
    excludedOutcomes: [],
    excludedActions: [],
    failedOnly: false,
    unclaimedOnly: false,
    time: { kind: "all" },
    ...overrides,
  };
}

/** One RICH history read over an M4 client (rich=true — server-decided
 *  diagnostics; the eventSeq relay rides approved rows only). */
export async function richHistoryRead(client, nodeId, { limit = 50 } = {}) {
  const subId = `lhist-${process.pid}-${legacyRawSeq}-${Date.now() % 100000}`;
  const generation = "1";
  const frame = { v: 1, type: "m2.history", subId, generation, nodeId, cursor: null, limit, rich: true };
  client.sendText(JSON.stringify(frame));
  const rawText = await client.nextText(
    (o) => o.type === "m2.historyPage" && String(o.subId ?? "") === subId &&
      String(o.generation ?? "") === generation, 10000);
  const bytes = Buffer.byteLength(rawText, "utf8");
  client.sendText(JSON.stringify({ v: 1, type: "m2.applied", subId, generation, through: "0", bytes }));
  return { page: JSON.parse(rawText), rawText };
}

// ---------------------------------------------------------------------------
// Page-level capture (test-only init script, installed BEFORE any page script
// on every navigation): bounded RECEIVED frame texts (synthetic traffic only)
// + bounded OUTGOING m4.* frame PREFIXES (type tag only — never bodies) for
// the no-automatic-explanation proof. Never records secrets/cookies.
// ---------------------------------------------------------------------------
function legacyCaptureInitScript() {
  return `
(function () {
  window.__dfLegacyWire = [];
  window.__dfLegacySentM4 = [];
  const OrigWS = window.WebSocket;
  function WrappedWS(url, protocols) {
    const ws = protocols === undefined ? new OrigWS(url) : new OrigWS(url, protocols);
    ws.addEventListener("message", function (ev) {
      if (window.__dfLegacyWire.length < 800) window.__dfLegacyWire.push(String(ev.data ?? ""));
    });
    const origSend = ws.send.bind(ws);
    ws.send = function (data) {
      try {
        const text = String(data ?? "");
        // Type tag only (never the body): enough to prove NO automatic m4.*
        // command was ever sent, bounded, secret-free.
        if (window.__dfLegacySentM4.length < 200 && text.indexOf('{"v":1,"type":"m4.') === 0) {
          const cut = text.indexOf('"');
          window.__dfLegacySentM4.push(text.slice(0, Math.min(text.length, 64)));
        }
      } catch (e) { /* capture must never break the app */ }
      return origSend(data);
    };
    return ws;
  }
  WrappedWS.prototype = OrigWS.prototype;
  window.WebSocket = WrappedWS;
})();
`;
}

// ---------------------------------------------------------------------------
// Phase 1: fixtures ONLY through the real producer path (postIngest on the
// mounted /dark-forest/ingest endpoint) + read-only SQL projection checks.
// ---------------------------------------------------------------------------
async function phaseFixture({ server, pg, recorder, producerToken }) {
  const batches = [stableFixtureBatch(), timerFixtureBatch(Math.floor(Date.now() / 1000)), frozenFixtureBatch()];
  const statuses = [];
  for (const batch of batches) {
    statuses.push(await postIngest(server, producerToken, batch, { path: INGEST_MOUNT }));
  }
  const posted = statuses.every((s) => s === 204);
  // Read-only SQL: canonical projection of the stable root + the run child;
  // the archived root is hidden; the maple root exists but is unauthorized.
  const rootProjected = await pgBool(pg,
    `SELECT count(*) = 1 FROM conversations WHERE forest_id = '${FOREST}'` +
    ` AND conversation_id = '${ROOT_A}' AND workspace_id = 'oak' AND owner_id IS NULL AND claim_rev = 0`);
  const childProjected = await pgBool(pg,
    `SELECT count(*) = 1 FROM node_flat WHERE forest_id = '${FOREST}' AND node_id = '${SESSION_RUN}'` +
    ` AND workspace_id = 'oak' AND NOT chain_hidden`);
  const archivedHidden = await pgBool(pg,
    `SELECT coalesce((SELECT hidden FROM conversations WHERE conversation_id = '${ROOT_ARCHIVE}'), false)` +
    ` OR coalesce((SELECT chain_hidden FROM node_flat WHERE forest_id = '${FOREST}'` +
    ` AND node_id = '${ROOT_ARCHIVE}'), false)`);
  const maplePresent = await pgCount(pg,
    `SELECT count(*) FROM node_flat WHERE forest_id = '${FOREST}' AND node_id = '${ROOT_MAPLE}'`);
  const head = await forestsHead(pg);
  recorder.record("legacy-fixture-posted",
    posted && rootProjected && childProjected && archivedHidden && maplePresent === 1,
    `3 fixture batches via ${INGEST_MOUNT} -> ${statuses.join("/")} (all 204 enforced); ` +
    `root ${ROOT_A} projected (oak, free, rev 0)=${rootProjected}; child ${SESSION_RUN} visible=${childProjected}; ` +
    `archived root hidden=${archivedHidden}; maple root present (unauthorized for ana)=${maplePresent === 1}; ` +
    `head=${head} (baseline for the same-head timer phases)`);
  if (!posted) {
    throw new Error(`legacy: fixture batch rejected (${statuses.join("/")}; expected 204/204/204) — ` +
      "the producer-boundary validation refused the synthetic fixture (fail closed, no weakening)");
  }
  return { head };
}

// ---------------------------------------------------------------------------
// Phase 2: GL-vs-DOM id parity + the navigable accessible tree (real pixels:
// a live WebGL2 context with a resized drawing buffer and nonblank output —
// webglCardCheck parity — plus the published GL hit rectangles).
// ---------------------------------------------------------------------------
async function phaseGlDomParity({ page, recorder, runDir }) {
  // F5/M7: the synchronized row view HIDES the canvas (visibility:hidden; the
  // laid-out rect is kept for geometry only) while the List is open, so the
  // composited pixel proof AND the published GL hit rects both require the
  // VISIBLE graph. Coordination with browser.mjs's webglCardCheck contract:
  // this phase drives the REAL List control into the graph FIRST, so
  // webglCardCheck finds the List already closed (its M1 path — a pure pixel
  // check, no internal toggle/restore) and the hit read below is genuinely
  // fresh. The accessible List is restored in `finally` (the band-list phases
  // that follow require it). Every parity assertion is preserved; the verdict
  // additionally fails closed on a phase fault so the evidence id is always
  // recorded.
  const hasList = (await page.locator(LIST_VIEW_SELECTOR).count()) > 0;
  // M7: the verdict is recorded ONCE in `finally` (core proof + the ACTUALLY
  // measured surface restoration). The recorder's first verdict wins, so the
  // restore facts must be part of that single record — never a second one.
  let coreOk = false;
  let coreEvidence = "parity phase did not complete";
  try {
    await enterVisibleGraph(page);
    const graphFacts = hasList
      ? "List row view closed via the REAL control; canvas computed visible + non-zero rect"
      : "no List control on this surface; canvas rendered";
    const gl = await webglCardCheck(page).then(
      (info) => ({ ok: true, info }),
      (err) => ({ ok: false, error: String(err?.message ?? err).slice(0, 200) }),
    );
    // M7: actual private synthetic visual proof — capture the successfully
    // rendered VISIBLE graph BEFORE the List is restored in `finally` (the graph
    // is still visible here). No UI mutation.
    if (gl.ok) {
      await page.screenshot({ path: path.join(runDir, "legacy-graph.png"), fullPage: false });
    }
    // Fresh published GL hit rects in the visible graph (bounded; the scene
    // repaints on the mode switch — never read a stale window).
    const hitsReady = await boundedWait(async () => {
      const raw = await page.evaluate(() => window.__dfHits ?? null);
      let h = [];
      try { h = raw ? JSON.parse(raw) : []; } catch { h = []; }
      // FRESH variant-3 publication: the visible graph scene republishes its
      // REAL M6 typed cards (variant 3); the list/minimal path carries no
      // variant field, so a variant-3 hit is the freshness signal (never stale).
      return h.length > 0 && h.some((x) => x && Number(x.variant) === 3) ? h : false;
    }, `fresh variant-3 GL hit rects published in the visible graph`, { timeoutMs: 10000 });
    const hits = hitsReady.ok === true ? hitsReady.value : [];
    const domIds = await domRowIds(page);
    const hitIds = hits.map((h) => String(h.id ?? ""));
    const hitsCovered = hitIds.length > 0 && hitIds.every((id) => domIds.includes(id));
    // M7 strengthening: the REAL variant-3 card ids must be NONEMPTY, DISTINCT
    // (no duplicate id), PLANNER-FREE (the variant>3.5 planner sentinel carries
    // an EMPTY id and hitRects never publishes it — the variant===3 + nonempty-id
    // filters are the explicit guard), and every one present in the accessible
    // DOM band list. The original all-hit coverage and tree checks are kept.
    const v3Ids = hits
      .filter((h) => h && Number(h.variant) === 3)
      .map((h) => String(h.id ?? ""))
      .filter((id) => id.length > 0);
    const v3Distinct = new Set(v3Ids).size === v3Ids.length;
    const v3Covered = v3Ids.length > 0 && v3Distinct && v3Ids.every((id) => domIds.includes(id));
    const tree = await page.evaluate(() => {
      const treeEl = document.querySelector('[role="tree"]');
      const items = [...document.querySelectorAll('[role="treeitem"]')];
      return {
        tree: !!treeEl,
        items: items.length,
        allLevel: items.every((el) => el.getAttribute("aria-level") !== null),
        allIds: items.every((el) => el.getAttribute("data-m2-id") !== null),
        // M7: EVERY treeitem exposes data-selected (not merely SOME) — the
        // selection attribute is bound to every row.
        selectedAttr: items.every((el) => el.hasAttribute("data-selected")),
      };
    });
    // M7: DOM ids must be UNIQUE and NON-EMPTY (a meaningful coverage target),
    // and EVERY published hit must be a real variant-3 card.
    const domIdsUniqueNonEmpty = domIds.length > 0 && domIds.every((id) => id.length > 0)
      && new Set(domIds).size === domIds.length;
    const allHitsVariant3 = v3Ids.length === hits.length;
    const parity = hitsCovered && v3Covered && allHitsVariant3 && domIdsUniqueNonEmpty
      && domIds.length >= hitIds.length
      && tree.tree && tree.items === domIds.length && tree.allLevel && tree.allIds && tree.selectedAttr;
    coreOk = gl.ok && parity;
    coreEvidence = gl.ok
      ? `WebGL2 active + nonblank composited pixels on the VISIBLE graph (${graphFacts}) ` +
        `(${gl.info.distinct} distinct colors, ${gl.info.canvas}); ` +
        `GL hit rects=${hitIds.length}, every hit id present in the DOM band list=${hitsCovered}; ` +
        `variant-3 real ids=${v3Ids.length} distinct=${v3Distinct} (planner-free: variant==3 + nonempty id) covered-by-DOM=${v3Covered}; ` +
        `accessible tree: role=tree=${tree.tree}, treeitems=${tree.items} == DOM rows=${domIds.length}, ` +
        `aria-level on every row=${tree.allLevel}, data-m2-id on every row=${tree.allIds}`
      : `WebGL2/pixel check failed: ${gl.error}`;
  } catch (err) {
    coreOk = false;
    coreEvidence = `parity phase fault (fail closed): ${String(err?.message ?? err).slice(0, 200)}`;
  } finally {
    // Restore the accessible List through the REAL control, verify the REAL
    // restored surface, and record the verdict ONCE (first verdict wins). A
    // restore fault is folded into the single recorded verdict — never silent.
    let listFault = null; let restored = null;
    try {
      if (hasList) await ensureListViewOpen(page, { rowSelector: "[data-m2-id]", timeoutMs: 15000 });
      restored = hasList ? await readRestoredSurface(page) : null;
    } catch (err) {
      listFault = `List restore fault: ${String(err?.message ?? err).slice(0, 200)}`;
    }
    // M7: a REAL List control is REQUIRED on this surface — no hasList=false
    // success.
    const restoreOk = listFault === null && hasList && restored !== null
      && restored.listPressed === "true" && restored.rootListView === "true"
      && restored.visibleRow === true && restored.canvasHidden === true;
    const restorePart = restoreOk
      ? `restored surface verified: List aria-pressed=${restored.listPressed}, root data-list-view=${restored.rootListView}, visible tree row=${restored.visibleRow}, canvas hidden=${restored.canvasHidden}`
      : `RESTORE FAULT (fail closed): ${!hasList ? "no real List control on this M7 surface" : listFault ?? `unexpected surface (pressed=${restored?.listPressed} listMode=${restored?.rootListView} visibleRow=${restored?.visibleRow} canvasHidden=${restored?.canvasHidden})`}`;
    recorder.record("legacy-gl-dom-tree-parity", coreOk && restoreOk,
      `${coreEvidence}; ${restorePart}`);
  }
}

// ---------------------------------------------------------------------------
// Phase 3: complementary replay — LATE older + OUT-OF-ORDER events against an
// existing legacy row (the ingest case owns exact duplicates/cycles/
// conflicts; this phase pins clock preservation on THIS fixture).
// ---------------------------------------------------------------------------
async function phaseReplayLate({ server, pg, recorder, producerToken }) {
  // Late older event: t below the current born (T0+1200) -> born = min, the
  // activity field clock (leg-run-act @ T0+1201) must NOT be displaced.
  const lateStatus = await postIngest(server, producerToken,
    [ev("leg-late-1", SESSION_RUN, T0 + 1190, "activity", { activity: "idle" })],
    { path: INGEST_MOUNT });
  const lateOk = await pgBool(pg,
    `SELECT (${recordBornText(T0 + 1190)}) AND (${recordFieldClock("activity", T0 + 1201, "leg-run-act")}) ` +
    `AND (${recordFieldValue("activity", "text", "tool")}) FROM ingest_nodes ` +
    `WHERE forest_id = '${FOREST}' AND node_id = '${SESSION_RUN}'`);
  // Out-of-order middle event: t between the new born and the winning clock ->
  // loses on t (1200 < 1201): no displacement of the winner or of born.
  const midStatus = await postIngest(server, producerToken,
    [ev("leg-mid-1", SESSION_RUN, T0 + 1200, "activity", { activity: "reading" })],
    { path: INGEST_MOUNT });
  const midOk = await pgBool(pg,
    `SELECT (${recordBornText(T0 + 1190)}) AND (${recordFieldClock("activity", T0 + 1201, "leg-run-act")}) ` +
    `FROM ingest_nodes WHERE forest_id = '${FOREST}' AND node_id = '${SESSION_RUN}'`);
  recorder.record("legacy-replay-late-outoforder-preserving",
    lateStatus === 204 && lateOk && midStatus === 204 && midOk,
    `late older t=${T0 + 1190} -> ${lateStatus}: born=min=${lateOk} (winner clock leg-run-act/tool preserved); ` +
    `out-of-order t=${T0 + 1200} (< winning t=${T0 + 1201}) -> ${midStatus}: no displacement=${midOk}`);
}

// ---------------------------------------------------------------------------
// Filter-phase helpers (M4 server-side view filters — browser/m4-controls.md).
// ---------------------------------------------------------------------------
async function currentGeneration(page) {
  const g = await page.getAttribute("[data-region='progressive']", "data-generation");
  const n = Number(g);
  return Number.isFinite(n) ? n : 0;
}

async function awaitNewGeneration(page, { timeoutMs = 12000 } = {}) {
  const before = await currentGeneration(page);
  return boundedWait(async () => (await currentGeneration(page)) > before ? true : false,
    "a fresh watch generation after the criteria change", { timeoutMs });
}

async function setSearch(page, text) {
  await page.fill("#run-search", text); // Laminar binds the input event
  return awaitNewGeneration(page);
}

async function clearSearch(page) {
  await page.click('[data-action="clear-search"]');
  return awaitNewGeneration(page);
}

async function setTimeRange(page, value) {
  // M6 navigation: the time-range control lives in the collapsible filter
  // row — open it through the REAL toggle first (no-op when already open or
  // when the surface has no toggle).
  await ensureFiltersOpen(page);
  await page.selectOption("#time-range", value);
  return awaitNewGeneration(page);
}

// The band list mounts ONLY the camera-visible slice (~5 rows at scale 1:
// 320px canvas / 80px row pitch), so deep fixture rows are NOT in the DOM at
// camera top. The live summary counts the FULL filtered window size
// (renderRowsCache.length — the server-side window, never a client-side
// "of M" total): it is the honest DOM observable for window membership.
async function summaryCount(page) {
  const summary = ((await page.locator("#filter-summary").textContent()) ?? "").trim();
  const m = /^(\d+) runs/.exec(summary);
  return m !== null ? Number(m[1]) : null;
}

// M4-U1: the pane-populated wait is REQUIRED — data-selected is set
// SYNCHRONOUSLY by the click (the primary pin, m2Selection), but the
// inspector run-info signal reads model.selection, which selectM2Node
// CLEARS until the resolve round trip lands (ForestApp.selectM2Node /
// applyResolvedTarget). Reading at data-selected alone samples the
// pre-resolve pane (rows=0). Throws on timeout — callers that record
// fail-closed outcomes wrap with boundedWait.
async function runInfoTexts(page, nodeId) {
  await clickRowById(page, nodeId);
  await waitUntil(async () => {
    const row = await page.$(`[data-m2-id="${nodeId}"][data-selected="true"]`);
    return row ? true : false;
  }, `row ${nodeId} selected`, { timeoutMs: 10000 });
  await waitUntil(async () => {
    const n = await page.evaluate(() =>
      document.querySelectorAll('[data-run-info="true"] .run-info-row').length);
    return n > 0 ? n : false;
  }, `run-info pane populated for ${nodeId} (selection resolve settled)`, { timeoutMs: 10000 });
  return page.evaluate(() => {
    const pane = document.querySelector('[data-run-info="true"]');
    if (!pane) return null;
    return [...pane.querySelectorAll(".run-info-row")].map((r) => ({
      label: (r.querySelector(".run-info-label")?.textContent ?? "").trim(),
      value: (r.querySelector(".run-info-value")?.textContent ?? "").trim(),
    }));
  });
}

// ---------------------------------------------------------------------------
// Phase 4: whole-forest search — off-window hit + context ancestors, hidden
// non-leak, unauthorized maple non-leak (DOM + independent raw view reads).
// ---------------------------------------------------------------------------
async function phaseSearch({ page, server, recorder, producerToken }) {
  // M4-U2 — BEYOND-ALL-BANDS control. The M4-U1 overscan-proximity check only
  // proved the hit sat INSIDE the retained snapshot's overscan band; it never
  // proved forest search reaches OUTSIDE the bands at all. This phase first
  // posts the deterministic filler batch (50 owned synthetic oak roots, see
  // the constants block) which pushes the ROOT_A subtree ~50 rows DOWN the
  // DFS order — the unique old child SESSION_OFFWIN then sits at DFS index
  // ~60+, strictly outside the ENTIRE bounded snapshot of the tiny 2/2 window
  // anchored at ROOT_ROLL (extended read reach = anchor ± (budget +
  // MaxOverscanRows 32) = rows [0..38] around the rank-4 anchor). The
  // server-side full-scope search must STILL return the hit WITH its real
  // context ancestors (server/m4-reads.md §2): search membership is computed
  // over the WHOLE authorized forest, never over the retained bands. The
  // geometry band remains the true anchor±budget keyset window (M2Session
  // .buildParts: geometry / labels / overscan); the hit must be in NEITHER
  // geometry NOR overscan.
  const fillerBatch = [];
  for (let n = 1; n <= FILLER_COUNT; n += 1) {
    fillerBatch.push(ev(`leg-fill-${n}-create`, fillerRoot(n), T0 + 1000 + n, "create",
      { conversation: fillerUuid(n), workspace: "oak" }));
  }
  const fillStatus = await postIngest(server, producerToken, fillerBatch, { path: INGEST_MOUNT });
  const fillersOk = fillStatus === 204;
  const { client } = await connectLegacyRaw(server, "ana");
  let offwinGeometry = [];
  let offwinOverscan = [];
  let searchRaw = null;
  let fillersRide = false;
  let readDiag = fillersOk ? "" : `filler batch rejected: ${fillStatus} (expected 204)`;
  try {
    if (fillersOk) {
      const tiny = await viewWindowRead(client, defaultView(),
        { before: 2, after: 2, anchor: ROOT_ROLL, generation: "901" });
      const filtered = await viewWindowRead(client,
        defaultView({ search: SEARCH_OFFWIN }), { generation: "902" });
      // Sanity: ALL 50 filler roots ride the default window (the push really
      // happened — the control is non-vacuous on the fixture side too).
      const full = await viewWindowRead(client, defaultView(), { generation: "905" });
      const bandIds = (band) => {
        const ids = [];
        for (const f of tiny.frames) {
          if ((f.type === "m2.opened" || f.type === "m2.chunk") && f.band === band) {
            for (const n of f.nodes ?? []) ids.push(String(n.id ?? ""));
          }
        }
        return ids;
      };
      offwinGeometry = bandIds("geometry");
      offwinOverscan = bandIds("overscan");
      searchRaw = filtered;
      fillersRide = full.rows.filter((r) => r.startsWith("canvas:f00d0000")).length === FILLER_COUNT;
    }
  } catch (err) {
    readDiag = `raw read failed: ${String(err?.message ?? err).slice(0, 120)}`;
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  // The true 2/2 keyset window (geometry band) excludes the T0-era hit and
  // its root; the anchor itself IS a window row; the budget holds the window
  // tiny (2 before + anchor + 2 after = 5 rows max).
  const hitOffWindow = fillersOk && offwinGeometry.length > 0
    && !offwinGeometry.includes(SESSION_OFFWIN) && !offwinGeometry.includes(ROOT_A);
  const anchorInWindow = offwinGeometry.includes(ROOT_ROLL);
  const windowTiny = offwinGeometry.length > 0 && offwinGeometry.length <= 5;
  // M4-U2: BEYOND ALL BANDS — the hit rides NEITHER the geometry NOR the
  // overscan band (it is outside the ENTIRE bounded snapshot, not merely
  // outside the 2/2 budget). Non-vacuity: the raw search read returns the hit
  // + its real ancestor, the mounted DOM shows them, and all fillers ride.
  const beyondAllBands = fillersOk && !offwinGeometry.includes(SESSION_OFFWIN)
    && !offwinOverscan.includes(SESSION_OFFWIN);
  const ancestorsReturned = searchRaw !== null
    && searchRaw.rows.includes(SESSION_OFFWIN) && searchRaw.rows.includes(ROOT_A);

  // DOM: type the token -> debounced fresh generation -> hit + ancestor rows.
  const genWait = await setSearch(page, SEARCH_OFFWIN);
  const domHit = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return (ids.includes(SESSION_OFFWIN) && ids.includes(ROOT_A)) ? true : false;
  }, `mounted window shows the search hit ${SESSION_OFFWIN} + context ancestor ${ROOT_A}`,
  { timeoutMs: 15000 });
  const cleared = await clearSearch(page);
  const hitBand = !fillersOk || readDiag !== ""
    ? "unavailable"
    : offwinGeometry.includes(SESSION_OFFWIN) ? "GEOMETRY"
    : offwinOverscan.includes(SESSION_OFFWIN) ? "OVERSCAN"
    : "NEITHER (beyond all bands)";
  recorder.record("legacy-search-offwindow-ancestors",
    fillersOk && genWait.ok === true && hitOffWindow && anchorInWindow && windowTiny
      && beyondAllBands && fillersRide && ancestorsReturned
      && domHit.ok === true && cleared.ok === true,
    `beyond-all-bands fillers: ${FILLER_COUNT} owned synthetic oak roots ` +
    `(canvas:f00d0000-…, born T0+1001..T0+${1000 + FILLER_COUNT}) posted=${fillersOk}, ` +
    `all ${FILLER_COUNT} ride the default window=${fillersRide}; ` +
    `tiny unfiltered window anchored at ${ROOT_ROLL} (budget 2/2): GEOMETRY-band rows=${offwinGeometry.length} ` +
    `exclude the T0-era hit=${hitOffWindow}, contain the anchor=${anchorInWindow}, bounded<=5=${windowTiny}; ` +
    `hit is STRICTLY OUTSIDE geometry AND overscan (beyond the entire bounded snapshot)=${beyondAllBands} ` +
    `(hit band=${hitBand}; overscan rows=${offwinOverscan.length})${readDiag ? `; ${readDiag}` : ""}; ` +
    `server-side search returns hit + context ancestors as real rows=${ancestorsReturned} ` +
    `(raw rows=${searchRaw?.rows.length ?? "?"}); ` +
    `mounted DOM shows hit + ancestor=${domHit.ok === true}${domHit.ok ? "" : ` (${domHit.error})`}`);

  // Hidden non-leak: the ARCHIVED root's child token must return NOTHING (the
  // server hides unauthorized/hidden rows BEFORE counting), and the maple
  // (unauthorized workspace) token must never appear for ana.
  const { client: c2 } = await connectLegacyRaw(server, "ana");
  let hiddenRaw;
  let mapleRaw;
  try {
    hiddenRaw = (await viewWindowRead(c2, defaultView({ search: SEARCH_HIDDEN }), { generation: "903" })).rows;
    mapleRaw = (await viewWindowRead(c2, defaultView({ search: SEARCH_MAPLE }), { generation: "904" })).rows;
  } finally {
    try { c2.close(); } catch { /* already closed */ }
  }
  const genWait2 = await setSearch(page, SEARCH_HIDDEN);
  const domHidden = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return (!ids.includes(SESSION_HIDDEN) && !ids.includes(ROOT_ARCHIVE)) ? true : false;
  }, `mounted window excludes the hidden archived subtree for search ${SEARCH_HIDDEN}`,
  { timeoutMs: 12000 });
  // Maple in the mounted DOM too (unauthorized workspace never renders).
  await setSearch(page, SEARCH_MAPLE);
  const domMaple = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return !ids.includes(SESSION_MAPLE) && !ids.includes(ROOT_MAPLE) ? true : false;
  }, `mounted window excludes the unauthorized maple subtree`, { timeoutMs: 8000 });
  await clearSearch(page);
  const hiddenClean = hiddenRaw.length === 0;
  const mapleClean = mapleRaw.length === 0;
  recorder.record("legacy-search-hidden-nonleak",
    genWait2.ok === true && domHidden.ok === true && domMaple.ok === true && hiddenClean && mapleClean,
    `archived-root token search: raw rows=${hiddenRaw.length} (expected 0 — hidden BEFORE counting), ` +
    `DOM excludes subtree=${domHidden.ok === true}; maple token search: raw rows=${mapleRaw.length} ` +
    `(expected 0 — unauthorized workspace), DOM excludes subtree=${domMaple.ok === true}`);
}

// ---------------------------------------------------------------------------
// Phase 5: workspace / time (rolling + custom) / failed+unclaimed /
// outcome+activity / summary+reset filters (DOM controls + independent raw
// view reads; exact exclusion semantics per browser/m4-controls.md §2).
// ---------------------------------------------------------------------------
async function phaseWorkspaceFilter({ page, server, recorder }) {
  // Chips list ONLY the authorized workspaces (welcome, never invented);
  // maple must never appear as a chip for ana.
  // M6 navigation: the workspace chips ride the collapsible filter row.
  await ensureFiltersOpen(page);
  const chips = await page.evaluate(() =>
    [...document.querySelectorAll('[data-action="workspace-filter"] [data-workspace]')]
      .map((el) => el.getAttribute("data-workspace")));
  const chipOk = chips.includes("oak") && !chips.includes("maple");
  // Toggle the oak chip -> excludedWorkspaces=["oak"] -> the oak fixture rows
  // leave the window (server-side; the window re-anchors at top).
  const genBeforeToggle = await currentGeneration(page);
  await page.click('[data-action="workspace-filter"] [data-workspace="oak"]');
  const gen = await boundedWait(async () => (await currentGeneration(page)) > genBeforeToggle ? true : false,
    "a fresh generation after the workspace toggle", { timeoutMs: 10000 });
  const domOakGone = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return !ids.includes(ROOT_A) && !ids.includes(ROOT_FAIL) && !ids.includes(SESSION_RUN) ? true : false;
  }, `mounted window excludes the oak fixture rows after excluding workspace oak`, { timeoutMs: 12000 });
  // Raw parity: the server-side view with excludedWorkspaces=["oak"] excludes
  // the oak rows (and the unauthorized maple rows never ride along).
  const { client } = await connectLegacyRaw(server, "ana");
  let rawOakGone = false;
  try {
    const read = await viewWindowRead(client,
      defaultView({ excludedWorkspaces: ["oak"] }), { generation: "905" });
    rawOakGone = !read.rows.includes(ROOT_A) && !read.rows.includes(SESSION_RUN)
      && !read.rows.includes(ROOT_MAPLE);
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  // M6: clear-filters is OUTSIDE the filter dialog — close it first (real Done).
  await ensureFiltersClosed(page);
  await page.click('[data-action="clear-filters"]');
  await boundedWait(async () => {
    const c = await summaryCount(page);
    return c !== null && c > 0 ? true : false;
  }, `the filtered window is restored after clear-filters (summary count > 0)`, { timeoutMs: 12000 });
  recorder.record("legacy-workspace-filter",
    chipOk && gen.ok === true && domOakGone.ok === true && rawOakGone,
    `chips list authorized workspaces only (oak present, maple absent)=${chipOk}; ` +
    `excluding workspace oak: DOM drops the oak fixture rows=${domOakGone.ok === true}; ` +
    `raw view excludedWorkspaces=["oak"] parity=${rawOakGone}; clear-filters restores`);
}

async function phaseTimeFilters({ page, server, recorder, nowSec }) {
  // Rolling preset 600s: only roots born within the last 600s remain. The
  // T0-era roots (A/OLD/FAIL) and the frozen-era root are all older; the
  // now-era STALE/HUNG roots are inside (born now-100s). ROOT_ROLL (born
  // now-580s) is deliberately NOT asserted either way here — it expires ~20s
  // after the fixture and the phase's runtime is not bounded relative to it
  // (the dedicated expiry phase posts its own fresh-relative fixture).
  await setTimeRange(page, "600");
  const domRoll = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return ids.includes(ROOT_STALE) && ids.includes(ROOT_HUNG)
      && !ids.includes(ROOT_A) && !ids.includes(ROOT_FROZEN) && !ids.includes(ROOT_OLD) ? true : false;
  }, `rolling 600s window keeps the now-era roots and drops the older ones`, { timeoutMs: 15000 });
  const { client } = await connectLegacyRaw(server, "ana");
  let rawRollOk = false;
  let rawCustomOk = false;
  let timeErrorSeen = false;
  try {
    const rolling = await viewWindowRead(client,
      defaultView({ time: { kind: "last", seconds: 600 } }), { generation: "906" });
    rawRollOk = rolling.rows.includes(ROOT_STALE) && rolling.rows.includes(SESSION_STALE)
      && rolling.rows.includes(ROOT_HUNG)
      && !rolling.rows.includes(ROOT_A) && !rolling.rows.includes(ROOT_FROZEN)
      && !rolling.rows.includes(ROOT_OLD);
    // Custom range capturing the now-era births: from now-700 to now-50 ->
    // the STALE/HUNG roots + children (T0-era and frozen-era births fall
    // outside; ROOT_ROLL's now-580 birth is inside ONLY if not yet expired —
    // not asserted here, the expiry phase owns that fixture).
    const custom = await viewWindowRead(client,
      defaultView({ time: { kind: "custom", from: nowSec - 700, to: nowSec - 50 } }),
      { generation: "907" });
    rawCustomOk = custom.rows.includes(ROOT_STALE) && custom.rows.includes(SESSION_STALE)
      && custom.rows.includes(ROOT_HUNG) && !custom.rows.includes(ROOT_A)
      && !custom.rows.includes(ROOT_FROZEN);
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  // Custom range through the DOM controls + the validation rule (start > end
  // -> [data-indicator="time-error"] role=alert, filter NEVER touched).
  await setTimeRange(page, "custom");
  // The custom region is ALWAYS in the DOM (hidden attribute toggled) — check
  // the visibility, not mere presence.
  const customVisible = await boundedWait(async () => {
    const el = await page.$("[data-region='time-custom']");
    if (!el) return false;
    return (await el.getAttribute("hidden")) === null ? true : false;
  }, "custom datetime fields are revealed (region un-hidden)", { timeoutMs: 10000 });
  const fmt = (epochSec) => {
    const d = new Date(epochSec * 1000);
    const p = (n) => String(n).padStart(2, "0");
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}:${p(d.getMinutes())}`;
  };
  await page.fill("#time-custom-from", fmt(nowSec - 700));
  await page.fill("#time-custom-to", fmt(nowSec - 5)); // minute granularity: nowSec-5 truncates safely
  await page.click('[data-action="apply-custom-time"]');
  const domCustom = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return ids.includes(ROOT_STALE) && !ids.includes(ROOT_A) && !ids.includes(ROOT_FROZEN) ? true : false;
  }, `custom range shows only the now-era subtrees`, { timeoutMs: 15000 });
  // Invalid range: start AFTER end -> the alert indicator carries the error
  // text (the indicator element is always present; its TEXT is the error),
  // and the applied filter stays untouched.
  const idsBeforeInvalid = await domRowIds(page);
  await page.fill("#time-custom-from", fmt(nowSec - 100));
  await page.fill("#time-custom-to", fmt(nowSec - 700));
  await page.click('[data-action="apply-custom-time"]');
  const errorWait = await boundedWait(async () => {
    const el = await page.$('[data-indicator="time-error"]');
    if (!el) return false;
    const text = ((await el.textContent()) ?? "").trim();
    const role = await el.getAttribute("role");
    return text.length > 0 && role === "alert" ? true : false;
  }, `time-error alert with message text for start > end`, { timeoutMs: 10000 });
  const idsAfterInvalid = await domRowIds(page);
  timeErrorSeen = errorWait.ok === true
    && JSON.stringify(idsBeforeInvalid) === JSON.stringify(idsAfterInvalid);
  await setTimeRange(page, "all");
  await boundedWait(async () => {
    const c = await summaryCount(page);
    return c !== null && c > 0 ? true : false;
  }, `all-time restores the full fixture (summary count > 0)`, { timeoutMs: 12000 });
  recorder.record("legacy-time-rolling",
    domRoll.ok === true && rawRollOk,
    `rolling preset 600s: DOM keeps the now-era roots and drops T0/frozen-era=${domRoll.ok === true}; ` +
    `raw view time last-600 parity=${rawRollOk}`);
  recorder.record("legacy-time-custom",
    customVisible.ok === true && domCustom.ok === true && rawCustomOk && timeErrorSeen,
    `custom from=${nowSec - 700} to=${nowSec - 500}: raw exact membership=${rawCustomOk}, ` +
    `DOM exact membership=${domCustom.ok === true}; invalid start>end -> ` +
    `[data-indicator="time-error"] role=alert with the filter UNTOUCHED=${timeErrorSeen}`);
}

async function phaseFailedUnclaimed({ page, server, pg, recorder }) {
  // Fixture setup via the REAL M1 claim path (complementary, not a race test):
  // ben claims the seeded free conversation TARGET at rev 7 -> rev 8 owned.
  const { client: benClient } = await connectRawM2(server, "ben");
  let claimOk = false;
  try {
    // frameCommand ALREADY returns a JSON string (wsclient.mjs) and sendText
    // writes its argument verbatim — wrapping it in another JSON.stringify
    // would double-encode the frame (a quoted JSON string literal), which the
    // server's M1 baseline decoder rejects as BadRequest -> Refuse + close 1002.
    benClient.sendText(frameCommand("leg-claim-target", null, frameClaim(TARGET, 7)));
    // nextText resolves with the RAW wire text: parse it and check the CLAIM
    // OUTCOME (a result frame carries outcome/observed — `refuse` is never
    // present on a result; a failed claim would still deliver a result frame).
    const raw = await benClient.nextText((f) => f.type === "result" && f.commandId === "leg-claim-target", 15000);
    const result = JSON.parse(raw);
    claimOk = result.outcome === "claimed";
  } finally {
    try { benClient.close(); } catch { /* already closed */ }
  }
  const claimedRev = await pg.sql(
    `SELECT coalesce(claim_rev::text, 'absent') || ':' || coalesce(owner_id, 'none') ` +
    `FROM conversations WHERE conversation_id = '${TARGET}'`);
  const claimSetup = claimOk && claimedRev.trim() === "8:ben";

  // failed-only: the failed child (+ its ancestor) stays; the finished child
  // leaves. unclaimed-only: the ben-owned TARGET leaves the UNCLAIMED set.
  // M6: failed-only is OUTSIDE the filter dialog — close it first (real Done).
  await ensureFiltersClosed(page);
  await page.click('button[data-action="failed-only"]');
  const domFailed = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return ids.includes(SESSION_FAIL) && ids.includes(ROOT_FAIL) && !ids.includes(SESSION_OK) ? true : false;
  }, `failed-only keeps the failed subtree and drops finished rows`, { timeoutMs: 12000 });
  const failedPressed = await page.evaluate(() =>
    document.querySelector('button[data-action="failed-only"]')?.getAttribute("aria-pressed"));
  await page.click('[data-action="clear-filters"]');
  await boundedWait(async () => {
    const c = await summaryCount(page);
    return c !== null && c > 0 ? true : false;
  }, `the window is restored after clear-filters (summary count > 0)`, { timeoutMs: 12000 });

  const { client } = await connectLegacyRaw(server, "ana");
  let unclaimedRawOk = false;
  try {
    // The claimed conversation's WINDOW row is its seed ROOT node id
    // (n-oak-a): the window carries NODE ids, never conversation ids —
    // TARGET is the claim-command / conversations-table key only.
    const TARGET_ROW = "n-oak-a";
    // Positive control first: an UNFILTERED generous window contains it.
    const wide = await viewWindowRead(client, defaultView(),
      { before: 200, after: 200, generation: "908" });
    const targetInWide = wide.rows.includes(TARGET_ROW);
    const unclaimed = await viewWindowRead(client,
      defaultView({ unclaimedOnly: true }), { before: 200, after: 200, generation: "909" });
    unclaimedRawOk = targetInWide && !unclaimed.rows.includes(TARGET_ROW)
      && unclaimed.rows.includes(SESSION_RUN);
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  recorder.record("legacy-failed-unclaimed",
    claimSetup && failedPressed === "true" && domFailed.ok === true && unclaimedRawOk,
    `ben claimed ${TARGET} at rev 7 -> ${claimedRev.trim()} (expected 8:ben)=${claimSetup}; ` +
    `failed-only: aria-pressed=${failedPressed}, DOM keeps failed subtree/drops finished=${domFailed.ok === true}; ` +
    `unclaimed-only: raw window excludes the owned seed root (n-oak-a) and keeps unclaimed rows=${unclaimedRawOk}`);
}

async function phaseOutcomeActivity({ page, server, recorder }) {
  // checked = shown; clicking a checkbox makes it an EXCLUSION entry.
  // M4-U1: #filter-summary counts renderRowsCache.length — the FULL filtered
  // window (ForestApp.filterSummaryNow; the rendered list IS the window, the
  // band list mounts only its visible slice). The previous phase's
  // clear-filters re-watch may still be IN FLIGHT: its transient summary
  // (the failed-only window) is never a valid baseline. The baseline and
  // every delta now synchronize on the EXACT membership of an independent
  // raw full-window read: the summary must reach the settled full-window
  // count before any exclusion is applied, and each exclusion must land on
  // the exact arithmetic (finishedCount/toolCount derived from the raw read's
  // enriched labels — the same closed outcome/activity vocabulary the
  // server-side filter matches over).
  // M6 navigation: the outcome/activity filters ride the collapsible row.
  await ensureFiltersOpen(page);
  const outcomeSel = '[data-filter="outcome-filter"][data-value="finished"]';
  const activitySel = '[data-filter="activity-filter"][data-value="tool"]';
  const before = await page.evaluate((sel) =>
    document.querySelector(sel)?.getAttribute("aria-checked"), outcomeSel);
  // Independent raw full-window read: exact row set + label-derived counts.
  const { client } = await connectLegacyRaw(server, "ana");
  let fullRows = null;
  let finishedCount = 0;
  let toolCount = 0;
  try {
    const full = await viewWindowRead(client, defaultView(), { generation: "912" });
    fullRows = full.rows;
    finishedCount = full.nodes.filter((n) => n.info?.state === "finished").length;
    toolCount = full.nodes.filter((n) => n.info?.activity === "tool").length;
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  // Honest preconditions: the fixture carries at least one finished and one
  // tool row (the exclusions below are non-vacuous).
  const countsHonest = fullRows !== null && finishedCount >= 1 && toolCount >= 1;
  const countBefore = fullRows === null ? null : fullRows.length;
  // Synchronize on the SETTLED full window: the search input is empty AND the
  // summary equals the raw read's exact count — a transient count from a
  // superseded in-flight window can never satisfy both.
  const settled = await boundedWait(async () => {
    const c = await summaryCount(page);
    const search = await page.inputValue("#run-search");
    return c === countBefore && search === "" ? c : false;
  }, `summary reaches the settled full-window count (${countBefore})`, { timeoutMs: 15000 });
  await page.click(outcomeSel); // exclude finished
  const finishedGone = await boundedWait(async () => {
    const c = await summaryCount(page);
    // EXACT: excluding finished removes exactly the finished rows.
    return c === countBefore - finishedCount ? c : false;
  }, `excluding outcome finished removes exactly the ${finishedCount} finished row(s) ` +
    `(summary count ${countBefore} -> ${countBefore - finishedCount})`, { timeoutMs: 12000 });
  await page.click(activitySel); // exclude tool (conjunctive)
  const toolGone = await boundedWait(async () => {
    const c = await summaryCount(page);
    // EXACT: the tool rows leave too (conjunctive exclusion arithmetic).
    return c === countBefore - finishedCount - toolCount ? c : false;
  }, `excluding activity tool removes exactly the ${toolCount} tool row(s) too ` +
    `(summary count -> ${countBefore - finishedCount - toolCount})`, { timeoutMs: 12000 });
  // Raw parity: the server-side view with the finished exclusion drops the
  // finished row and keeps the running one (exact membership).
  const { client: c2 } = await connectLegacyRaw(server, "ana");
  let rawFinishedOk = false;
  try {
    const read = await viewWindowRead(c2,
      defaultView({ excludedOutcomes: ["finished"] }), { generation: "911" });
    rawFinishedOk = !read.rows.includes(SESSION_OK) && read.rows.includes(SESSION_RUN);
  } finally {
    try { c2.close(); } catch { /* already closed */ }
  }
  // Conjunctive composition (documented rule): failedOnly + excluding the
  // "failed" outcome empties the result EXACTLY (every failed row is excluded
  // and no subtree of a surviving row matches failedOnly).
  await page.click(outcomeSel); // restore finished (checked = shown again)
  await page.click(activitySel); // restore tool
  // M6: failed-only is OUTSIDE the dialog — close it first (real Done)...
  await ensureFiltersClosed(page);
  await page.click('button[data-action="failed-only"]');
  const failedSel = '[data-filter="outcome-filter"][data-value="failed"]';
  // ...then RE-OPEN through the real toggle for the INSIDE outcome filter,
  // and close again before the next OUTSIDE click below.
  await ensureFiltersOpen(page);
  await page.click(failedSel);
  const composed = await boundedWait(async () => {
    const c = await summaryCount(page);
    return c === 0 ? true : false;
  }, `failedOnly + excluding failed empties the result (summary count 0)`, { timeoutMs: 12000 });
  // M6: clear-filters is OUTSIDE the dialog — close it first (real Done).
  await ensureFiltersClosed(page);
  await page.click('[data-action="clear-filters"]');
  await boundedWait(async () => {
    const c = await summaryCount(page);
    return c !== null && c > 0 ? true : false;
  }, `the window is restored after clear-filters (summary count > 0)`, { timeoutMs: 12000 });
  recorder.record("legacy-outcome-activity-filters",
    before === "true" && countsHonest && settled.ok === true
      && finishedGone.ok === true && toolGone.ok === true
      && rawFinishedOk && composed.ok === true,
    `outcome finished starts checked(shown)=${before}; settled full-window sync ` +
    `(summary == raw exact count, search empty)=${settled.ok === true} ` +
    `(baseline=${countBefore}, finished rows=${finishedCount}, tool rows=${toolCount})` +
    `${countsHonest ? "" : " (COUNTS-HONEST PRECONDITION FAILED)"}; ` +
    `excluding finished removes EXACTLY the finished rows (count ${countBefore} -> ` +
    `${countBefore !== null ? countBefore - finishedCount : "?"})=${finishedGone.ok === true}` +
    `${finishedGone.ok ? "" : ` (${finishedGone.error})`}; ` +
    `excluding tool removes EXACTLY the tool rows too (count -> ` +
    `${countBefore !== null ? countBefore - finishedCount - toolCount : "?"})=${toolGone.ok === true}` +
    `${toolGone.ok ? "" : ` (${toolGone.error})`}; ` +
    `raw view parity (finished excluded, running kept)=${rawFinishedOk}; ` +
    `conjunctive failedOnly + excluded-failed empties the result (count 0)=${composed.ok === true}`);
}

async function phaseSummaryReset({ page, recorder }) {
  await page.fill("#run-search", "synthetic");
  // The band list mounts only the camera-visible slice: wait for a MOUNTED
  // fixture row (ROOT_A rides the filtered window as a context ancestor near
  // the top) — the summary is the feedback for the full filtered window.
  await boundedWait(async () => {
    const ids = await domRowIds(page);
    return ids.includes(ROOT_A) ? true : false;
  }, `search 'synthetic' matches the fixture rows (mounted context ancestor)`, { timeoutMs: 12000 });
  const summary = (await page.locator("#filter-summary").textContent())?.trim() ?? "";
  // SERVER-SIDE filtering: the summary counts the FILTERED window ("N runs ·
  // Search: …") — there is no client-side "of M" total.
  const summaryOk = /Search:/.test(summary) && /^\d+ runs/.test(summary);
  await page.click('[data-action="clear-filters"]');
  const cleared = await boundedWait(async () => {
    const value = await page.inputValue("#run-search");
    const text = ((await page.locator("#filter-summary").textContent()) ?? "").trim();
    return value === "" && !/Search:/.test(text) ? true : false;
  }, `clear-filters empties the search and clears the summary`, { timeoutMs: 10000 });
  recorder.record("legacy-filter-summary-reset",
    summaryOk && cleared.ok === true,
    `summary while filtering: "${summary.slice(0, 120)}" ("N runs" + Search fragment=${summaryOk}); ` +
    `clear-filters resets search + summary=${cleared.ok === true}`);
}

// ---------------------------------------------------------------------------
// Phase 6: keyboard traversal across row/fold boundaries + keyboard zoom
// (ForestCameraInput: +/-/0 external zoom on the region element — keydown
// bubbles from the focused row; roving treeitem focus with announcements;
// tree keys ArrowRight/Left fold/unfold the focused root). The band list
// mounts ONLY the camera-visible slice, so the traversal works on the TOP
// rows; tree keys act on the APP roving focus (focusedRowId — NOT the click
// selection and NOT a bare page.focus(): that only moves DOM focus, never
// the app Var), so this phase never clicks a row (the anchor phase owns
// selection).
// M4-U1: the phase first synchronizes on the SETTLED full window via an
// independent raw read (the previous phase's clear-filters re-watch may
// still be in flight — a mid-phase window replacement would evict the
// focused row and reseed the roving focus). Home/End are checked via the
// app's OWN announcement ("Row i of N focused": i===N / i===1) PLUS the
// eventual mounted-row focus; the tree keys verify the focused row is a
// FOLDABLE root (fold control + mounted child one level below) BEFORE the
// fold assertion — a non-foldable focused row makes ArrowRight a traversal
// move, never a silent false; the '-' zoom step compares against the PRIOR
// '+' scale (symmetric decrease), '0' still resets to the baseline.
// M4-U2: the boundaries are REAL traversal beyond the mounted slice, never
// notice-only passes: (a) a bounded ArrowDown loop presses until the
// announcement passes the INITIAL mounted slice, then the focused row must
// be EXACTLY the raw window row at that index AND mounted (the band list
// re-sliced by the reveal pan); (b) End/Home announcements must carry the
// EXACT raw window count N and the focused row must be EXACTLY the raw
// window's last/first row (membership, not "last mounted"); (c) every
// traversal keydown is guarded to originate inside the band list (a
// keydown on <body> while a reveal pan is in flight never reaches
// onBandListKeyDown); (d) non-vacuity: the raw window must be strictly
// larger than the mounted slice.
// ---------------------------------------------------------------------------
async function phaseKeyboardZoom({ page, server, recorder }) {
  // Content-exact settle: the summary must equal the independent raw
  // full-window count with the search cleared (a transient count from the
  // superseded in-flight window can never satisfy the exact count).
  const { client } = await connectLegacyRaw(server, "ana");
  let fullRows = null;
  try {
    const full = await viewWindowRead(client, defaultView(), { generation: "913" });
    fullRows = full.rows;
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  const fullCount = fullRows === null ? null : fullRows.length;
  const settled = await boundedWait(async () => {
    const search = await page.inputValue("#run-search");
    const summary = ((await page.locator("#filter-summary").textContent()) ?? "").trim();
    const c = await summaryCount(page);
    return search === "" && !/Search:/.test(summary) && c === fullCount ? c : false;
  }, `summary reaches the settled full-window count (${fullCount})`, { timeoutMs: 15000, pollMs: 250 });
  const ids0 = await domRowIds(page);
  if (ids0.length < 2) {
    recorder.record("legacy-keyboard-traversal-zoom", false,
      `need >= 2 mounted rows for the traversal (got ${ids0.length}; settled=${settled.ok === true})`);
    return;
  }
  // M4-U2 non-vacuity precondition: the retained window must be STRICTLY
  // larger than the mounted slice — otherwise "beyond the mounted slice"
  // traversal is vacuous (the whole window already fits the DOM).
  const traversalNonVacuous = fullRows !== null && fullRows.length >= ids0.length + 2;
  // The roving focus seeds at the first row; the keydown must originate from
  // a focused row element — focus the seeded top row.
  await page.focus(`[data-m2-id="${ids0[0]}"]`);
  const firstId = ids0[0];
  const focusNotice = () => page.evaluate(() => {
    const el = document.querySelector(".m4-notice");
    return {
      kind: el?.getAttribute("data-notice") ?? "",
      text: (el?.textContent ?? "").trim(),
    };
  });
  // M4-U3: seed the APP roving focus deterministically — page.focus() moves
  // ONLY the DOM focus, never the app Var (focusedRowId can hold a stale
  // reseed from an earlier phase: the first U3 run showed base=8 at traversal
  // start — ArrowUp/fold then operated on the WRONG row). Home ->
  // revealRow(0) sets the app focus to the FIRST retained row and announces
  // it, regardless of prior state; the DOM focus already rests on ids0[0],
  // so the keydown originates inside the band list.
  await page.keyboard.press("Home");
  const seeded = await boundedWait(async () => {
    const notice = await focusNotice();
    const m = notice.kind === "focus" ? /Row (\d+) of (\d+) focused/.exec(notice.text) : null;
    return m !== null && m[1] === "1" ? notice.text : false;
  }, `Home seeds the app roving focus on the FIRST retained row`, { timeoutMs: 10000 });
  // M4-U2: every traversal keydown must ORIGINATE inside the band list — a
  // keydown landing on <body> (focus lost while a reveal pan is in flight)
  // never reaches onBandListKeyDown. Guard: the focused element is a row.
  const rowFocusGuard = (label) => boundedWait(async () => {
    const f = await page.evaluate(() => document.activeElement?.getAttribute("data-m2-id") ?? null);
    return f !== null ? f : false;
  }, `focus rests on a row element before the ${label} press`, { timeoutMs: 3000 });
  await rowFocusGuard("ArrowDown");
  await page.keyboard.press("ArrowDown");
  const moved = await boundedWait(async () => {
    const focused = await page.evaluate(() => document.activeElement?.getAttribute("data-m2-id") ?? null);
    if (!focused || focused === firstId) return false;
    const notice = await focusNotice();
    return notice.kind === "focus" && /Row \d+ of \d+ focused/.test(notice.text) ? focused : false;
  }, `ArrowDown moves focus with the 'Row i of N focused' announcement`, { timeoutMs: 10000 });
  await rowFocusGuard("ArrowUp");
  await page.keyboard.press("ArrowUp");
  const movedBack = await boundedWait(async () => {
    const focused = await page.evaluate(() => document.activeElement?.getAttribute("data-m2-id") ?? null);
    return focused === firstId ? true : false;
  }, `ArrowUp returns focus to the previous row`, { timeoutMs: 10000 });
  // M4-U2: REAL traversal beyond the mounted slice — press ArrowDown until
  // the announcement passes the INITIAL mounted slice, then the focused row
  // must be EXACTLY the raw window row at that index (exact membership,
  // never a notice-only pass) AND mounted (the band list re-sliced by the
  // reveal pan). Bounded: at most ids0.length + 2 presses.
  let boundaryPresses = 0;
  let boundaryIndex = -1;
  let boundaryAnnounced = false;
  while (boundaryPresses < ids0.length + 2) {
    await rowFocusGuard("ArrowDown boundary");
    await page.keyboard.press("ArrowDown");
    boundaryPresses += 1;
    const notice = await focusNotice();
    const m = notice.kind === "focus" ? /Row (\d+) of (\d+) focused/.exec(notice.text) : null;
    if (m !== null && Number(m[1]) > ids0.length) {
      boundaryAnnounced = true;
      boundaryIndex = Number(m[1]) - 1;
      break;
    }
  }
  const boundaryInWindow = boundaryIndex >= ids0.length && boundaryIndex < (fullRows === null ? 0 : fullRows.length);
  const boundaryExact = boundaryInWindow
    ? await boundedWait(async () => {
        const focused = await page.evaluate(() => document.activeElement?.getAttribute("data-m2-id") ?? null);
        const ids = await domRowIds(page);
        return focused === fullRows[boundaryIndex] && ids.includes(fullRows[boundaryIndex]) ? true : false;
      }, `boundary traversal focuses the EXACT raw window row ${boundaryIndex} (beyond the initial ${ids0.length}-row slice, mounted by the reveal pan)`,
      { timeoutMs: 10000 })
    : { ok: false, error: `announcement never passed the initial slice (presses=${boundaryPresses}, index=${boundaryIndex})` };
  // Home/End bounds: the app's OWN announcement (Row N of N / Row 1 of N —
  // N == the EXACT raw window count) PLUS the focused row being EXACTLY the
  // raw window's last/first row, mounted after the reveal pan — real
  // traversal across the slice, never a notice-only pass.
  await rowFocusGuard("End");
  await page.keyboard.press("End");
  const atEndAnnounced = await boundedWait(async () => {
    const notice = await focusNotice();
    const m = notice.kind === "focus" ? /Row (\d+) of (\d+) focused/.exec(notice.text) : null;
    return m !== null && m[1] === m[2] && Number(m[2]) === fullCount ? notice.text : false;
  }, `End announces the LAST retained row (Row ${fullCount} of ${fullCount} focused)`, { timeoutMs: 10000 });
  const lastRowId = fullRows === null ? null : fullRows[fullRows.length - 1];
  const atEnd = lastRowId === null
    ? { ok: false, error: "raw window read failed" }
    : await boundedWait(async () => {
        const focused = await page.evaluate(() => document.activeElement?.getAttribute("data-m2-id") ?? null);
        const ids = await domRowIds(page);
        return focused === lastRowId && ids.includes(lastRowId) ? true : false;
      }, `End focuses the EXACT last raw window row (${lastRowId}) after the reveal pan`, { timeoutMs: 10000 });
  await rowFocusGuard("Home");
  await page.keyboard.press("Home");
  const atHomeAnnounced = await boundedWait(async () => {
    const notice = await focusNotice();
    const m = notice.kind === "focus" ? /Row (\d+) of (\d+) focused/.exec(notice.text) : null;
    return m !== null && m[1] === "1" && Number(m[2]) === fullCount ? notice.text : false;
  }, `Home announces the FIRST retained row (Row 1 of ${fullCount} focused)`, { timeoutMs: 10000 });
  const firstRowId = fullRows === null ? null : fullRows[0];
  const atHome = firstRowId === null
    ? { ok: false, error: "raw window read failed" }
    : await boundedWait(async () => {
        const focused = await page.evaluate(() => document.activeElement?.getAttribute("data-m2-id") ?? null);
        const ids = await domRowIds(page);
        return focused === firstRowId && ids.includes(firstRowId) ? true : false;
      }, `Home focuses the EXACT first raw window row (${firstRowId}) after the reveal pan`, { timeoutMs: 10000 });
  // Tree keys on the focused (top) root — traversal across the fold boundary:
  // M4-U4: ARIA TREEVIEW tree keys — the production mapping was INVERTED
  // (Right folded, Left unfolded; the draft ForestApp fix swaps them). The
  // sequence on the focused root: LEFT COLLAPSES the expanded branch, RIGHT
  // OPENS it again, then the branch moves — RIGHT on the open branch descends
  // to the FIRST child, LEFT on the child returns to the PARENT. (Home left
  // the app roving focus on the first row; toggling the fold forces a re-watch
  // re-anchored at the top — the camera holds.) The foldability precondition
  // is verified FIRST (U3-r5 gain, PRESERVED): a non-foldable focused row
  // turns the tree keys into no-ops — the precondition fails closed with its
  // own diagnostic.
  await page.focus(`[data-m2-id="${ids0[0]}"]`);
  const childId = ids0[1];
  const childMounted = (await domRowIds(page)).includes(childId);
  // M4-U3: the fold target must ACTUALLY BE foldable at press time. The first
  // U3 runs pressed ArrowRight while the projection had not yet materialized
  // the root's parent link (canFold=false: aria-expanded=false, fold-control
  // hidden, data-folds stuck at 0), so ArrowRight degraded to a traversal
  // move (DOM focus walked to the child). phaseAnchorPins — the NEXT phase —
  // clicks the SAME root's fold-control successfully moments later, so the
  // foldability is TRANSIENT (the traversal's refetch/resync had not settled).
  // Wait (bounded) for the focused root to report foldable BEFORE pressing;
  // fail-closed with the diagnostic if it never materializes.
  const foldable = await boundedWait(async () => {
    const r = await page.evaluate((id) => {
      const row = document.querySelector(`[data-m2-id="${id}"]`);
      return row === null ? null : row.getAttribute("aria-expanded");
    }, ids0[0]);
    return r === "true" ? true : false;
  }, `the focused root reports foldable (aria-expanded=true) before the fold press`,
  { timeoutMs: 10000 });
  // M4-U3: the fold-control BUTTON element exists for EVERY row (the hidden
  // binding hides its DIV, not the element), so its mere presence is a
  // VACUOUS precondition. The decisive foldability reads are the row's
  // aria-expanded (the app computes the SAME canFold predicate: stage !=
  // Aggregate AND some projection row's parent is this node) and the roving
  // tabindex (focusedRowId row = the ONLY tabindex=0 row; focusedRowId empty
  // = ALL rows tabindex=0 AND focusedRowCanFold is FALSE because None.exists
  // is false -> ArrowRight degrades to a traversal move, never a fold).
  const foldProbe = await page.evaluate(([rootId, childRowId]) => {
    const row = document.querySelector(`[data-m2-id="${rootId}"]`);
    const child = document.querySelector(`[data-m2-id="${childRowId}"]`);
    if (!row || !child) return null;
    const foldDiv = row.querySelector(".fold-control");
    return {
      hasFoldControl: !!row.querySelector('[data-action="fold"]'),
      foldControlHidden: foldDiv === null ? null : foldDiv.hasAttribute("hidden"),
      expanded: row.getAttribute("aria-expanded"),
      level: Number(row.getAttribute("aria-level")),
      childLevel: Number(child.getAttribute("aria-level")),
    };
  }, [ids0[0], ids0[1]]);
  // M4-U3: the precondition now REQUIRES the app to agree the root is
  // foldable (aria-expanded=true) — not merely the (vacuous) fold-control
  // element's presence — and that the bounded foldability wait materialized.
  const foldPrecondition = foldable.ok === true
    && foldProbe !== null && foldProbe.hasFoldControl === true
    && Number.isFinite(foldProbe.level) && Number.isFinite(foldProbe.childLevel)
    && foldProbe.childLevel === foldProbe.level + 1
    && foldProbe.expanded === "true";
  // M4-U4: per-step fold state on the ACTUAL mount — aria-expanded, fold
  // control visibility, the fold-set size (data-folds) and the DOM focus.
  const foldState = (rowId) => page.evaluate((id) => {
    const row = document.querySelector(`[data-m2-id="${id}"]`);
    if (row === null) return null;
    const foldDiv = row.querySelector(".fold-control");
    return {
      expanded: row.getAttribute("aria-expanded"),
      foldControlVisible: foldDiv !== null && !foldDiv.hasAttribute("hidden"),
      folds: document.querySelector("[data-folds]")?.getAttribute("data-folds") ?? null,
      focused: document.activeElement?.getAttribute("data-m2-id") ?? null,
    };
  }, rowId);
  const stPre = await foldState(ids0[0]);
  const foldsBefore = Number(stPre?.folds ?? -1);
  // LEFT COLLAPSES the expanded branch: aria-expanded=false, the fold control
  // STAYS visible (a folded node keeps its unfold control), the child LEAVES
  // the window and the fold-set INCREASES.
  await page.keyboard.press("ArrowLeft");
  const collapsed = await boundedWait(async () => {
    const st = await foldState(ids0[0]);
    const ids = await domRowIds(page);
    return st !== null && st.expanded === "false" && st.foldControlVisible === true
      && !ids.includes(childId) && Number(st.folds) > foldsBefore ? true : false;
  }, `Left COLLAPSES the expanded branch (aria-expanded=false + fold control visible + child absent + folds increased)`, { timeoutMs: 10000 });
  const stLeft = await foldState(ids0[0]);
  const topAfterCollapse = (await domRowIds(page)).slice(0, 6);
  // RIGHT OPENS the collapsed branch again: aria-expanded=true, the child is
  // BACK and the fold-set is RESTORED.
  await page.keyboard.press("ArrowRight");
  const expanded = await boundedWait(async () => {
    const st = await foldState(ids0[0]);
    const ids = await domRowIds(page);
    return st !== null && st.expanded === "true" && ids.includes(childId)
      && Number(st.folds) === foldsBefore ? true : false;
  }, `Right OPENS the collapsed branch again (aria-expanded=true + child back + folds restored)`, { timeoutMs: 10000 });
  const stRight = await foldState(ids0[0]);
  // Branch moves (ARIA): RIGHT on the OPEN branch descends to the FIRST child
  // (mounted); LEFT on the child returns focus to the PARENT.
  await page.keyboard.press("ArrowRight");
  const descended = await boundedWait(async () => {
    const st = await foldState(ids0[0]);
    const ids = await domRowIds(page);
    return st !== null && st.focused === childId && ids.includes(childId) ? true : false;
  }, `Right on the OPEN branch moves focus to the FIRST child (mounted)`, { timeoutMs: 10000 });
  const stDescend = await foldState(ids0[0]);
  await page.keyboard.press("ArrowLeft");
  const returned = await boundedWait(async () => {
    const st = await foldState(ids0[0]);
    return st !== null && st.focused === ids0[0] ? true : false;
  }, `Left on the child returns focus to the PARENT`, { timeoutMs: 10000 });
  const stReturn = await foldState(ids0[0]);
  // Keyboard zoom: '+'/'-' drive the camera scale; '0' resets. The drawing
  // surface keeps its rows (no resnapshot storm) and reduced motion is set.
  // M4-U1: '-' is compared against the PRIOR '+' scale (symmetric decrease),
  // not the baseline — the baseline comparison belongs to the '0' reset.
  const scaleBefore = Number(await page.getAttribute("[data-region='progressive']", "data-camera-scale"));
  await page.keyboard.press("+");
  const zoomedIn = await boundedWait(async () => {
    const s = Number(await page.getAttribute("[data-region='progressive']", "data-camera-scale"));
    return s > scaleBefore ? s : false;
  }, `'+' increases the camera scale above the baseline`, { timeoutMs: 10000 });
  const scalePlus = zoomedIn.ok === true ? zoomedIn.value : NaN;
  await page.keyboard.press("-");
  const zoomedOut = await boundedWait(async () => {
    const s = Number(await page.getAttribute("[data-region='progressive']", "data-camera-scale"));
    return s < scalePlus ? s : false;
  }, `'-' decreases the scale below the PRIOR '+' scale (${scalePlus})`, { timeoutMs: 10000 });
  await page.keyboard.press("0");
  const reset = await boundedWait(async () => {
    const s = Number(await page.getAttribute("[data-region='progressive']", "data-camera-scale"));
    return Math.abs(s - scaleBefore) < 0.001 ? true : false;
  }, `'0' resets the camera scale to the baseline`, { timeoutMs: 10000 });
  const motion = await page.getAttribute("[data-region='progressive']", "data-motion");
  recorder.record("legacy-keyboard-traversal-zoom",
    settled.ok === true && traversalNonVacuous === true && seeded.ok === true
      && moved.ok === true && movedBack.ok === true
      && boundaryExact.ok === true
      && atEndAnnounced.ok === true && atEnd.ok === true
      && atHomeAnnounced.ok === true && atHome.ok === true
      && foldPrecondition === true && childMounted === true
      && collapsed.ok === true && expanded.ok === true
      && descended.ok === true && returned.ok === true
      && zoomedIn.ok === true && zoomedOut.ok === true && reset.ok === true && motion === "reduced",
    `settled-window sync=${settled.ok === true} (mounted slice=${ids0.length}, raw window rows=${fullCount}); ` +
    `app-focus seeded via Home=${seeded.ok === true}${seeded.ok ? "" : ` (${seeded.error})`}; ` +
    `traversal beyond slice non-vacuous=${traversalNonVacuous === true}; ` +
    `traversal: down-with-announcement=${moved.ok === true}, up=${movedBack.ok === true}; ` +
    `boundary ArrowDown past the initial slice: announced=${boundaryAnnounced} ` +
    `(index=${boundaryIndex}, presses=${boundaryPresses}), exact raw-row focus+mounted=${boundaryExact.ok === true}` +
    `${boundaryExact.ok ? "" : ` (${boundaryExact.error})`}; ` +
    `End announced(Row ${fullCount} of ${fullCount})=${atEndAnnounced.ok === true} + exact last raw-row focus=${atEnd.ok === true}` +
    `${atEnd.ok ? "" : ` (${atEnd.error})`}; ` +
    `Home announced(Row 1 of ${fullCount})=${atHomeAnnounced.ok === true} + exact first raw-row focus=${atHome.ok === true}` +
    `${atHome.ok ? "" : ` (${atHome.error})`}; ` +
    `foldable focused root=${foldPrecondition === true} (foldability materialized=${foldable.ok === true})${foldProbe === null ? " (probe unavailable)" : ` (fold control=${foldProbe.hasFoldControl}, expanded=${foldProbe.expanded}, levels ${foldProbe.level}/${foldProbe.childLevel})`}, ` +
    `child mounted=${childMounted}; M4-U4 ARIA tree keys: ` +
    `LEFT-collapse ok=${collapsed.ok === true} (aria-expanded ${stPre === null ? "?" : stPre.expanded} -> ${stLeft === null ? "?" : stLeft.expanded}, ` +
    `folds ${stPre === null ? "?" : stPre.folds} -> ${stLeft === null ? "?" : stLeft.folds}, control visible + child absent inside the wait), ` +
    `RIGHT-reopen ok=${expanded.ok === true} (aria-expanded ${stLeft === null ? "?" : stLeft.expanded} -> ${stRight === null ? "?" : stRight.expanded}, ` +
    `folds ${stLeft === null ? "?" : stLeft.folds} -> ${stRight === null ? "?" : stRight.folds}, child back), ` +
    `RIGHT-descend-to-first-child=${descended.ok === true} (focus -> ${stDescend === null ? "?" : stDescend.focused}), ` +
    `LEFT-return-to-parent=${returned.ok === true} (focus -> ${stReturn === null ? "?" : stReturn.focused}); ` +
    `top after collapse=[${topAfterCollapse.join(", ")}]; ` +
    `keyboard zoom: + -> ${zoomedIn.ok === true ? zoomedIn.value : "?"}, - below prior + (${scalePlus})=${zoomedOut.ok === true}, ` +
    `0 reset to baseline (${scaleBefore})=${reset.ok === true}; ` +
    `data-motion=${motion} (reduced-motion context)`);
}

// ---------------------------------------------------------------------------
// Phase 7: retained anchor + pinned multi-selection (mouse + keyboard), pins
// surviving a live patch at a stable window generation.
// ---------------------------------------------------------------------------
async function phaseAnchorPins({ page, server, recorder, producerToken }) {
  // The keyboard phase leaves the camera at the TOP and the band list mounts
  // the top slice, so the pin gesture uses the TOP rows (DFS order: the two
  // timer roots and their children). The roving focus is the top row.
  const ids0 = await domRowIds(page);
  const [hungRoot, hungChild, staleRoot] = ids0;
  // Primary pin: plain click resolves + captures (conversation + displayed rev).
  await clickRowById(page, hungRoot);
  // The retained anchor is committed by the FORCED re-watch a fold toggle
  // rides (newAnchor = the top visible row); a plain selection never sets it
  // (the initial top window anchors at None). Toggle the fold, observe the
  // committed anchor, then unfold again.
  await page.click(`[data-m2-id="${hungRoot}"] [data-action="fold"]`);
  const anchorAfterSelect = await boundedWait(async () => {
    const a = await page.getAttribute("[data-region='progressive']", "data-anchor");
    return a ? true : false;
  }, `the retained anchor is committed (fold-toggle forced re-watch)`, { timeoutMs: 10000 });
  await page.click(`[data-m2-id="${hungRoot}"] [data-action="fold"]`); // unfold
  await boundedWait(async () => (await domRowIds(page)).includes(hungChild) ? true : false,
    `the top root is unfolded before the pin gestures`, { timeoutMs: 10000 });
  // Ctrl-click adds a second pin (membership, no primary).
  await page.click(`[data-m2-id="${staleRoot}"]`, { modifiers: ["Control"] });
  const twoPins = await boundedWait(async () => {
    const sel = await page.evaluate(() =>
      [...document.querySelectorAll('[data-m2-id][data-selected="true"]')].map((el) => el.getAttribute("data-m2-id")));
    return sel.length === 2 && sel.includes(hungRoot) && sel.includes(staleRoot) ? true : false;
  }, `ctrl-click pins the second root (two selected rows, no primary)`, { timeoutMs: 10000 });
  // Keyboard: Space toggles membership on the focused row (the top root's
  // child — mounted and unfolded).
  await page.focus(`[data-m2-id="${hungChild}"]`).catch(() => {});
  await page.keyboard.press(" ");
  const threePins = await boundedWait(async () => {
    const sel = await page.evaluate(() =>
      [...document.querySelectorAll('[data-m2-id][data-selected="true"]')].length);
    return sel === 3 ? true : false;
  }, `Space toggles a third membership pin`, { timeoutMs: 10000 });
  // Collapse back to one: ctrl-click removes, the survivor promotes to primary.
  await page.click(`[data-m2-id="${staleRoot}"]`, { modifiers: ["Control"] });
  await page.click(`[data-m2-id="${hungChild}"]`, { modifiers: ["Control"] });
  const onePin = await boundedWait(async () => {
    const sel = await page.evaluate(() =>
      [...document.querySelectorAll('[data-m2-id][data-selected="true"]')].map((el) => el.getAttribute("data-m2-id")));
    return sel.length === 1 && sel[0] === hungRoot ? true : false;
  }, `collapsing to one pin promotes it to primary`, { timeoutMs: 10000 });
  // Retained anchor across a LIVE patch: post an unrelated activity event
  // (head advances; the window subscription/generation stays) — the anchor and
  // the selection must survive the upsert.
  const anchorBefore = await page.getAttribute("[data-region='progressive']", "data-anchor");
  const genBefore = await currentGeneration(page);
  await postIngest(server, producerToken,
    [ev("leg-anchor-probe", SESSION_RUN, Math.floor(Date.now() / 1000), "activity",
      { activity: "tool", activity_summary: "SYNTHETIC-ANCHOR-PROBE" })],
    { path: INGEST_MOUNT });
  const anchorHeld = await boundedWait(async () => {
    const a = await page.getAttribute("[data-region='progressive']", "data-anchor");
    const gen = await currentGeneration(page);
    const sel = await page.evaluate(() =>
      [...document.querySelectorAll('[data-m2-id][data-selected="true"]')].map((el) => el.getAttribute("data-m2-id")));
    return a === anchorBefore && gen === genBefore && sel.length === 1 && sel[0] === hungRoot ? true : false;
  }, `anchor + selection survive a live patch at the same generation`, { timeoutMs: 15000 });
  recorder.record("legacy-anchor-selection-pins",
    anchorAfterSelect.ok === true && twoPins.ok === true && threePins.ok === true
      && onePin.ok === true && anchorHeld.ok === true,
    `anchor committed by the fold-toggle re-watch=${anchorAfterSelect.ok === true}; ctrl-click pin 2=${twoPins.ok === true}; ` +
    `Space toggle pin 3=${threePins.ok === true}; collapse-to-one promotes primary=${onePin.ok === true}; ` +
    `anchor+selection survive a live upsert patch at the same generation=${anchorHeld.ok === true}`);
}

// ---------------------------------------------------------------------------
// Phase 8: mouse marquee (marquee MODE button + drag over the GL hit rects —
// M4Selection: picked SELECTABLE ROOTS only, bounded 32, ctrl adds).
// ---------------------------------------------------------------------------
async function phaseMarquee({ page, recorder, runDir }) {
  // F5/M7 + review: the marquee gesture rides the VISIBLE graph canvas — the
  // List view HIDES it (visibility:hidden), so pointer events never reach the
  // canvas there (no live rectangle, no selection). ORDER (per review): the
  // REAL marquee MODE toggle + filter-dialog close happen FIRST (settling the
  // layout and the pressed mode), THEN we enter the visible graph and measure
  // — the click geometry is NEVER acquired before the dialog/mode operations.
  // We require a FRESH variant-3 __dfHits publication (the real M6 typed
  // cards; the list/minimal path carries no variant field), >= 2 canvas: root
  // hit slots fully ON-SCREEN, and — if that needs it — an actual zoom-out
  // through the real zoom-out control toward ~65% (the discrete ladder
  // 100/85/70/55/40 keeps the single real card design at every zoom). The
  // start point is confirmed over the canvas via elementFromPoint and the
  // rectangle is genuine/nondegenerate. EXACTLY the two intended selectable
  // roots must end up selected (pinned per M4-K1); no phantom. Zoom is
  // restored to 100% via the REAL reset control BEFORE the accessible List is
  // restored; restore failures surface (no silent catch).
  const hasList = (await page.locator(LIST_VIEW_SELECTOR).count()) > 0;
  const readScale = async () => {
    const s = await page.evaluate(() => {
      const el = document.querySelector("[data-region='progressive']");
      return el ? el.getAttribute("data-camera-scale") : null;
    });
    const n = s === null ? NaN : Number(s);
    return Number.isFinite(n) ? n : NaN;
  };
  const readHits = async () => {
    const raw = await page.evaluate(() => window.__dfHits ?? null);
    let h = [];
    try { h = raw ? JSON.parse(raw) : []; } catch { h = []; }
    return h;
  };
  const variant3Roots = (hits) => hits.filter((h) => h && String(h.id ?? "").startsWith("canvas:")
    && Number(h.variant) === 3 && Number.isFinite(h.x) && Number.isFinite(h.y)
    && Number.isFinite(h.w) && Number.isFinite(h.h));
  // M7: the verdict is recorded ONCE in `finally` (core proof + the ACTUALLY
  // measured surface restoration). Early fail-closed exits route through
  // `failClosed` so there is exactly ONE record per id (first verdict wins).
  let coreOk = false;
  let coreEvidence = "marquee phase did not complete";
  const failClosed = (msg) => { coreOk = false; coreEvidence = msg; };
  try {
    // 1) REAL mode toggle + filter-dialog close FIRST (settles layout/mode).
    await ensureFiltersOpen(page);
    await page.click('button[data-action="marquee"]');
    const modePressed = await page.evaluate(() =>
      document.querySelector('button[data-action="marquee"]')?.getAttribute("aria-pressed"));
    // M6: the canvas gesture is OUTSIDE the dialog — close it via the real
    // Done AFTER the mode toggle (the pressed MODE state persists across the
    // renderer switch: setM6ListView never touches marqueeModeVar).
    await ensureFiltersClosed(page);
    // 2) THEN enter the VISIBLE graph and measure (geometry acquired AFTER
    //    the dialog/mode operations — never before).
    await enterVisibleGraph(page);
    const hitsReady = await boundedWait(async () => {
      const h = await readHits();
      // FRESH variant-3 publication (real M6 typed cards; the minimal/list
      // path carries no variant field, so this is the freshness signal).
      return h.length > 0 && h.some((x) => x && Number(x.variant) === 3) ? h : false;
    }, `fresh variant-3 GL hit rects published in the visible graph`, { timeoutMs: 10000 });
    if (hitsReady.ok !== true) {
      failClosed(`initial fresh variant-3 __dfHits publication (ANY genuine card) did not succeed on the ` +
        `visible graph — fail closed`);
      return;
    }
    // Graph publication is VISIBLE ONLY: one root at 100% can be correct even
    // though 2 are available after zoom-out — NO premature >= 2 return here.
    // The strict >= 2 fully-onscreen threshold is enforced AFTER the bounded
    // real zoom-out steps (and re-measurement), never before.
    let rootHits = variant3Roots(hitsReady.value);
    let canvasBox = await page.locator("canvas.progressive-canvas").boundingBox();
    if (!canvasBox) {
      failClosed("progressive canvas bounding box unavailable on the visible graph");
      return;
    }
    const onScreen = (list) => list.filter((h) =>
      h.x >= 0 && h.y >= 0 && h.x + h.w <= canvasBox.width && h.y + h.h <= canvasBox.height);
    let screenRoots = onScreen(rootHits);
    // 3) If necessary, an ACTUAL zoom-out through the real control toward
    //    ~65% (discrete ladder 100/85/70/55). Bounded; the single real card
    //    design is kept at every zoom (no icon-only/compact variants).
    let zoomClicks = 0;
    while (screenRoots.length < 2 && zoomClicks < 6) {
      const scale = await readScale();
      if (!Number.isFinite(scale) || scale <= 0.55 + 1e-6) break; // at/below the ~55% rung
      await page.click('button[data-action="zoom-out"]'); // REAL user control
      zoomClicks += 1;
      const scaleLanded = await boundedWait(async () => {
        const s = await readScale();
        return Number.isFinite(s) && s < scale - 1e-6 ? true : false;
      }, `the zoom-out landed (camera scale decreased)`, { timeoutMs: 5000 });
      if (scaleLanded.ok !== true) {
        failClosed(`zoom-out step ${zoomClicks} did not land (camera scale did not decrease from ${scale}) — ` +
          `fail closed`);
        return;
      }
      const fresh = await boundedWait(async () => {
        const h = await readHits();
        return h.length > 0 && h.some((x) => x && Number(x.variant) === 3) ? h : false;
      }, `fresh variant-3 GL hit rects after the zoom-out`, { timeoutMs: 8000 });
      rootHits = variant3Roots(fresh.ok === true ? fresh.value : []);
      screenRoots = onScreen(rootHits);
    }
    // Re-read the canvas box AFTER the geometry changed (zoom settled) so the
    // acquisition uses a fresh measure, then re-derive the on-screen roots.
    const boxAfterZoom = await page.locator("canvas.progressive-canvas").boundingBox();
    if (!boxAfterZoom) {
      failClosed("progressive canvas bounding box unavailable after the zoom-out steps");
      return;
    }
    canvasBox = boxAfterZoom;
    screenRoots = onScreen(rootHits);
    // STRICT final threshold (never loosened): >= 2 fully-onscreen, measurable
    // variant-3 root slots.
    if (screenRoots.length < 2) {
      failClosed(`could not get >= 2 on-screen variant-3 root slots even after ${zoomClicks} real zoom-out step(s) ` +
        `(on-screen=${screenRoots.length}, scale=${await readScale()}) — fail closed`);
      return;
    }
    // Geometry freshness at the CURRENT scale BEFORE acquisition: the desktop
    // card world width is 300 (M6GraphLayout Metrics.width; cardWidth is
    // depth-independent on desktop) and the published hit width is
    // card.width * camera.scale, so every on-screen root's h.w must agree with
    // 300 * scale. A mismatch means a STALE publication (a different frame's
    // camera) — never acquire (drag) with it.
    const scaleForGeom = await readScale();
    if (!Number.isFinite(scaleForGeom) || scaleForGeom <= 0) {
      failClosed(`camera scale unreadable before acquisition (scale=${scaleForGeom}) — fail closed`);
      return;
    }
    const expectedW = 300 * scaleForGeom;
    const widthTol = Math.max(2, expectedW * 0.02);
    const widthBad = screenRoots.filter((h) => Math.abs(h.w - expectedW) > widthTol);
    if (widthBad.length > 0) {
      failClosed(`published card widths disagree with 300*scale=${expectedW.toFixed(1)}±${widthTol.toFixed(1)} ` +
        `(stale geometry: ${widthBad.length}/${screenRoots.length} off, e.g. w=${widthBad[0].w}) — fail closed`);
      return;
    }
    // 4) EXACTLY two intended roots: the first y-consecutive pair of ON-SCREEN
    //    variant-3 root cards whose tight rectangle (canvas-relative CSS
    //    pixels, +4px, clamped inside the canvas) isolates EXACTLY those two
    //    among ALL measured root hits (no phantom, incl. partially offscreen).
    //    Every drawn canvas: root is a depth-0 conversation root, hence a valid
    //    M4-K1 pin (conversation + displayed claim revision). Deterministic.
    const sorted = [...screenRoots].sort((p, q) => p.y - q.y);
    let chosen = null;
    let x1 = 0; let y1 = 0; let x2 = 0; let y2 = 0;
    let intended = [];
    for (let i = 0; i + 1 < sorted.length; i += 1) {
      const a = sorted[i];
      const b = sorted[i + 1];
      const px1 = Math.max(1, Math.min(a.x, b.x) - 4);
      const py1 = Math.max(1, Math.min(a.y, b.y) - 4);
      const px2 = Math.min(canvasBox.width - 1, Math.max(a.x + a.w, b.x + b.w) + 4);
      const py2 = Math.min(canvasBox.height - 1, Math.max(a.y + a.h, b.y + b.h) + 4);
      const inter = rootHits
        .filter((h) => h.x < px2 && h.x + h.w > px1 && h.y < py2 && h.y + h.h > py1)
        .map((h) => String(h.id));
      if (inter.length === 2 && String(a.id) !== String(b.id)
        && inter.includes(String(a.id)) && inter.includes(String(b.id))) {
        chosen = [a, b];
        x1 = px1; y1 = py1; x2 = px2; y2 = py2;
        intended = [String(a.id), String(b.id)];
        break;
      }
    }
    if (!chosen) {
      failClosed(`no consecutive pair of ${screenRoots.length} on-screen roots isolates EXACTLY two among the ` +
        `${rootHits.length} measured root hits (fail closed, no phantom tolerance)`);
      return;
    }
    // Genuine NONDEGENERATE gesture rectangle (positive area).
    if (!(x2 > x1 && y2 > y1)) {
      failClosed(`marquee rectangle is degenerate (x:[${x1},${x2}] y:[${y1},${y2}]) — fail closed`);
      return;
    }
    const start = { x: canvasBox.x + x1, y: canvasBox.y + y1 };
    const end = { x: canvasBox.x + x2, y: canvasBox.y + y2 };
    // 5) Confirm the start point is genuinely OVER the canvas (elementFromPoint).
    const startOverCanvas = await page.evaluate(({ px, py }) => {
      const el = document.elementFromPoint(px, py);
      const canvas = document.querySelector("canvas.progressive-canvas");
      return !!el && !!canvas && el === canvas;
    }, { px: start.x, py: start.y });
    if (!startOverCanvas) {
      failClosed(`marquee start (${Math.round(start.x)},${Math.round(start.y)}) is NOT over the canvas per elementFromPoint — fail closed`);
      return;
    }
    // 6) Capture the PRE-DRAG selected set (the anchor-pins phase leaves one
    //    pin). The marquee must NOT begin with the target pair already
    //    selected — that would make the selection proof vacuous.
    const preSel = await page.evaluate(() =>
      [...document.querySelectorAll('[data-m2-id][data-selected="true"]')].map((el) => el.getAttribute("data-m2-id")));
    const preDiffers = !(preSel.length === intended.length
      && intended.every((id) => preSel.includes(id)) && preSel.every((id) => intended.includes(id)));
    if (!preDiffers) {
      failClosed(`the target pair is ALREADY selected before the drag (pre-selected=${JSON.stringify(preSel)}) — the selection proof would be vacuous — fail closed`);
      return;
    }
    // The live rectangle must be INACTIVE before the gesture (gesture-scoped).
    const inactiveBefore = await page.evaluate(() =>
      !document.querySelector(".marquee-box[data-marquee='true']"));
    if (!inactiveBefore) {
      failClosed("a marquee rectangle is already ACTIVE before the drag starts — fail closed");
      return;
    }
    // 6b) REAL drag with a LIVE genuine nondegenerate rectangle. The mouse is
    //     ALWAYS released (finally) even if a step throws.
    await page.mouse.move(start.x, start.y);
    await page.mouse.down();
    let liveRect;
    try {
      await page.mouse.move(end.x, end.y, { steps: 6 });
      liveRect = await boundedWait(async () => {
        const box = await page.evaluate(() => {
          const el = document.querySelector(".marquee-box[data-marquee='true']");
          if (!el) return null;
          const r = el.getBoundingClientRect();
          return { w: r.width, h: r.height };
        });
        return box && box.w > 0 && box.h > 0 ? box : false;
      }, `a genuine nondegenerate live marquee rectangle renders during the gesture`, { timeoutMs: 5000 });
      // M7: actual private synthetic visual proof — capture WHILE the mouse is
      // STILL HELD (live rectangle displayed). No UI mutation, no waits; the
      // release happens in the `finally` below.
      await page.screenshot({ path: path.join(runDir, "legacy-marquee-held.png"), fullPage: false });
    } finally {
      await page.mouse.up(); // ensure the mouse is released on EVERY path
    }
    // 7) The rectangle must be INACTIVE after release, and EXACTLY the two
    //    intended DISTINCT roots selected (pinned per M4-K1) — no extras, no
    //    duplicate id, not merely "includes". Folded into ONE bounded wait (the
    //    existing 10s selection budget; no new budget) so the post-release DOM
    //    update is race-safe.
    const postDrag = await boundedWait(async () => {
      const active = await page.evaluate(() =>
        !!document.querySelector(".marquee-box[data-marquee='true']"));
      if (active) return false; // still active — keep waiting (race-safe)
      const sel = await page.evaluate(() =>
        [...document.querySelectorAll('[data-m2-id][data-selected="true"]')].map((el) => el.getAttribute("data-m2-id")));
      const exact = sel.length === 2 && new Set(sel).size === 2
        && intended.every((id) => sel.includes(id)) && sel.every((id) => intended.includes(id));
      return exact ? sel : false;
    }, `marquee inactive after release AND EXACTLY the two intended distinct roots selected (no extras)`, { timeoutMs: 10000 });
    const selIds = postDrag.ok === true ? postDrag.value : [];
    const selectionExact = postDrag.ok === true;
    // M7: measure the live rectangle is INACTIVE after release (gesture-scoped)
    // — a real measurement, single evaluate, no wait.
    const inactiveAfter = await page.evaluate(() =>
      !document.querySelector(".marquee-box[data-marquee='true']"));
    // 8) Numeric drag facts + measured live rectangle for the record. Zoom is
    //    restored to 100% and the List surface verified in `finally` BEFORE the
    //    single verdict is recorded. Detail is kept under 2000 chars.
    const rootWidthRatio = screenRoots.length > 0 && expectedW > 0
      ? screenRoots[0].w / expectedW : NaN;
    coreOk = modePressed === "true" && liveRect.ok === true && selectionExact && preDiffers
      && inactiveBefore && inactiveAfter && intended.length === 2 && new Set(intended).size === 2;
    coreEvidence =
      `marquee on VISIBLE graph after real mode toggle + dialog close (List via REAL control): pressed=${modePressed}; ` +
      `drag scale=${scaleForGeom}; rootW/(300*scale)=${Number.isFinite(rootWidthRatio) ? rootWidthRatio.toFixed(3) : "n/a"}; ` +
      `drag (${Math.round(start.x)},${Math.round(start.y)})->(${Math.round(end.x)},${Math.round(end.y)}) canvas x:[${x1},${x2}] y:[${y1},${y2}]; ` +
      `LIVE rect held=${liveRect.ok === true ? `${liveRect.value.w.toFixed(1)}x${liveRect.value.h.toFixed(1)}px @data-marquee=true` : "NOT rendered"}; ` +
      `inactive before=${inactiveBefore} after=${inactiveAfter}; elementFromPoint=canvas:${startOverCanvas}; zoom-out steps=${zoomClicks}; ` +
      `pre-selected=${preSel.length} ${JSON.stringify(preSel)} differs=${preDiffers}; ` +
      `intended=${JSON.stringify(intended)}; selected(actual)=${JSON.stringify(selIds)} exact=${selectionExact}`;
  } catch (err) {
    coreOk = false;
    coreEvidence = `marquee phase fault (fail closed): ${String(err?.message ?? err).slice(0, 200)}`;
  } finally {
    // Restore the REAL surface, verify it, and record the verdict ONCE (the
    // recorder's first verdict wins, so the restore facts ride in this record).
    // Zoom is restored BEFORE the List and the landing is checked at 1±0.01 EVEN
    // when the phase never zoomed. A zoom-restore fault must NOT skip the List
    // restore (separate guarded steps). NO silent restore faults: any failure is
    // folded into the single recorded verdict.
    let zoomFault = null; let zoomLandedOk = false; let finalScale = NaN;
    try {
      const s0 = await readScale();
      finalScale = s0;
      if (!Number.isFinite(s0) || Math.abs(s0 - 1.0) > 0.01) {
        await page.click('button[data-action="zoom-reset"]'); // REAL control
        const landed = await boundedWait(async () => {
          const s = await readScale();
          return Number.isFinite(s) && Math.abs(s - 1.0) <= 0.01 ? true : false;
        }, `zoom restored to 100% via the real reset control`, { timeoutMs: 8000 });
        zoomLandedOk = landed.ok === true;
        finalScale = await readScale();
      } else {
        zoomLandedOk = true; // already at 100% — no zoom was needed
      }
    } catch (err) {
      zoomFault = `zoom restore fault: ${String(err?.message ?? err).slice(0, 200)}`;
    }
    let listFault = null; let restored = null;
    try {
      if (hasList) await ensureListViewOpen(page, { rowSelector: "[data-m2-id]", timeoutMs: 15000 });
      restored = hasList ? await readRestoredSurface(page) : null;
    } catch (err) {
      listFault = `List restore fault: ${String(err?.message ?? err).slice(0, 200)}`;
    }
    // M7: finalScale must ALSO be finite within 1±0.01 (not just the landing
    // wait), and a REAL List control is REQUIRED (no hasList=false success).
    const zoomLandedFinal = Number.isFinite(finalScale) && Math.abs(finalScale - 1.0) <= 0.01;
    const restoreOk = zoomFault === null && listFault === null && zoomLandedOk === true
      && zoomLandedFinal && hasList && restored !== null
      && restored.listPressed === "true" && restored.rootListView === "true"
      && restored.visibleRow === true && restored.canvasHidden === true;
    const restorePart = restoreOk
      ? `restored surface verified: camera landed at 100% (scale=${finalScale.toFixed(3)}), List aria-pressed=${restored.listPressed}, root data-list-view=${restored.rootListView}, visible tree row=${restored.visibleRow}, canvas hidden=${restored.canvasHidden}`
      : `RESTORE FAULT (fail closed): ${!hasList ? "no real List control on this M7 surface" : zoomFault ?? listFault ?? `unexpected surface (pressed=${restored?.listPressed} listMode=${restored?.rootListView} visibleRow=${restored?.visibleRow} canvasHidden=${restored?.canvasHidden} zoomLanded=${zoomLandedOk} finalScale=${finalScale})`}`;
    recorder.record("legacy-marquee-mouse", coreOk && restoreOk,
      `${coreEvidence}; ${restorePart}`);
  }
}

// ---------------------------------------------------------------------------
// Phase 9: folds are VIEW-PRIVATE (ana's fold never touches ben's view) and
// survive a live same-window patch.
// ---------------------------------------------------------------------------
async function phaseFoldsViewPrivate({ page, browser, server, contexts, recorder, producerToken }) {
  // The camera sits at the TOP (the band list mounts the top slice): fold the
  // top root and use its mounted child + the next root's child as probes.
  const ids0 = await domRowIds(page);
  const [hungRoot, hungChild, , staleChild] = ids0;
  await page.click(`[data-m2-id="${hungRoot}"] [data-action="fold"]`);
  const folded = await boundedWait(async () => {
    const folds = await page.getAttribute("[data-region='progressive']", "data-folds");
    const ids = await domRowIds(page);
    const expandedAttr = await page.evaluate((id) =>
      document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("aria-expanded"), hungRoot);
    return Number(folds ?? "0") >= 1 && !ids.includes(hungChild) && expandedAttr === "false" ? true : false;
  }, `folding the top root hides its child (aria-expanded=false, data-folds >= 1)`, { timeoutMs: 10000 });
  // A SECOND person (separate context = separate view) sees the unfolded tree.
  const ctxBen = await makeContext(browser, server, "ben");
  contexts.push(ctxBen);
  const pageBen = await openM2App(ctxBen, server);
  const benSeesChildren = await boundedWait(async () => {
    const ids = await domRowIds(pageBen);
    return ids.includes(hungChild) ? true : false;
  }, `ben's independent view shows the unfolded children`, { timeoutMs: 15000 });
  // ana's fold survives a live upsert patch (same window generation) — the
  // probe rides a VISIBLE, unfolded row (a patch on an unmounted row is not a
  // substantive same-generation observation).
  const genBefore = await currentGeneration(page);
  await postIngest(server, producerToken,
    [ev("leg-fold-probe", staleChild, Math.floor(Date.now() / 1000), "activity",
      { activity: "tool", activity_summary: "SYNTHETIC-FOLD-PROBE" })],
    { path: INGEST_MOUNT });
  const foldHeld = await boundedWait(async () => {
    const ids = await domRowIds(page);
    const gen = await currentGeneration(page);
    return !ids.includes(hungChild) && gen === genBefore ? true : false;
  }, `ana's fold survives a live patch at the same generation`, { timeoutMs: 12000 });
  // Unfold for the later phases.
  await page.click(`[data-m2-id="${hungRoot}"] [data-action="fold"]`);
  await boundedWait(async () => (await domRowIds(page)).includes(hungChild) ? true : false,
    `refolding toggles the child back`, { timeoutMs: 10000 }).catch(() => {});
  recorder.record("legacy-folds-view-private",
    folded.ok === true && benSeesChildren.ok === true && foldHeld.ok === true,
    `ana folds the top root: child hidden + aria-expanded=false + data-folds>=1=${folded.ok === true}; ` +
    `ben's separate view is UNAFFECTED (child visible)=${benSeesChildren.ok === true}; ` +
    `fold survives a live patch at the same generation=${foldHeld.ok === true}`);
}

// ---------------------------------------------------------------------------
// Phase 10: mobile narrow viewport (390px < the original 640px breakpoint):
// indented rows + TOUCH taps toggling membership in multi-select mode.
// ---------------------------------------------------------------------------
async function phaseMobileTouch({ browser, server, contexts, recorder }) {
  const cookie = await loginCookie(server, "ana");
  const ctx = await browser.newContext({
    viewport: { width: 390, height: 800 },
    deviceScaleFactor: 1,
    hasTouch: true,
    reducedMotion: "reduce",
  });
  contexts.push(ctx);
  await ctx.addCookies([{
    name: cookie.name, value: cookie.value, domain: "127.0.0.1", path: "/dark-forest/",
    httpOnly: true, sameSite: "Strict", expires: -1,
  }]);
  const page = await openM2App(ctx, server);
  // Indented mode: the child row's margin-left exceeds its parent's (depth
  // indent; narrow breakpoint is the original dashboard's 640px rule). The
  // camera sits at the TOP, so use the mounted top parent/child pair.
  const ids0 = await domRowIds(page);
  const [topRoot, topChild] = ids0;
  const indents = await page.evaluate(([parent, child]) => {
    const p = document.querySelector(`[data-m2-id="${parent}"]`);
    const c = document.querySelector(`[data-m2-id="${child}"]`);
    if (!p || !c) return null;
    return {
      parent: parseFloat(getComputedStyle(p).marginLeft) || 0,
      child: parseFloat(getComputedStyle(c).marginLeft) || 0,
    };
  }, [topRoot, topChild]);
  const indented = indents !== null && indents.child > indents.parent;
  // Multi-select MODE: plain taps toggle membership (touch/keyboard mode).
  // M6 navigation: the multi-select toggle rides the collapsible filter row.
  await ensureFiltersOpen(page);
  await page.click('button[data-action="multi-select"]');
  const modePressed = await page.evaluate(() =>
    document.querySelector('button[data-action="multi-select"]')?.getAttribute("aria-pressed"));
  // M6: the taps are OUTSIDE the dialog — close it via the real Done AFTER
  // the mode toggle (the pressed MODE state persists).
  await ensureFiltersClosed(page);
  await page.locator(`[data-m2-id="${topRoot}"]`).tap();
  await page.locator(`[data-m2-id="${ids0[2]}"]`).tap();
  const taps = await boundedWait(async () => {
    const sel = await page.evaluate(() =>
      [...document.querySelectorAll('[data-m2-id][data-selected="true"]')].map((el) => el.getAttribute("data-m2-id")));
    return sel.length === 2 && sel.includes(topRoot) && sel.includes(ids0[2]) ? true : false;
  }, `two plain taps pin two roots in multi-select mode`, { timeoutMs: 12000 });
  recorder.record("legacy-mobile-touch-indented",
    indented && modePressed === "true" && taps.ok === true,
    `390px viewport: child margin-left ${indents?.child}px > parent ${indents?.parent}px (indented mode)=${indented}; ` +
    `multi-select aria-pressed=${modePressed}; plain taps toggle membership=${taps.ok === true}`);
}

// ---------------------------------------------------------------------------
// Phase 11: six complete themes via REAL pixels + computed styles + the
// ORIGINAL persistence key (darkforest.theme localStorage).
// ---------------------------------------------------------------------------
async function phaseThemes({ page, recorder }) {
  const seenBg = new Set();
  const seenPixels = new Set();
  const mismatches = [];
  // M6 navigation: the palette chips ride the native settings dialog — open
  // it through the REAL gear (no-op when the surface has no dialog).
  const dialogOpened = await openSettingsIfPresent(page);
  for (const key of PALETTES) {
    await page.click(`[data-action="palette"] [data-palette="${key}"]`);
    const state = await page.evaluate((k) => {
      const attr = document.documentElement.getAttribute("data-theme");
      const bg = getComputedStyle(document.documentElement).getPropertyValue("--forest-bg").trim();
      const stored = window.localStorage.getItem("darkforest.theme");
      const pressed = document.querySelector(`[data-palette="${k}"]`)?.getAttribute("aria-pressed");
      return { attr, bg, stored, pressed };
    }, key);
    if (state.attr !== key) mismatches.push(`${key}:data-theme=${state.attr}`);
    if (state.stored !== key) mismatches.push(`${key}:localStorage=${state.stored}`);
    if (state.pressed !== "true") mismatches.push(`${key}:aria-pressed=${state.pressed}`);
    seenBg.add(state.bg);
    const shot = await page.screenshot({ clip: { x: 0, y: 0, width: 320, height: 240 } });
    const info = decodePng(shot);
    if (info.distinct < 2) mismatches.push(`${key}:blank-pixels(${info.distinct})`);
    seenPixels.add(info.top.map((t) => t.color).join(";"));
  }
  if (dialogOpened) await page.locator(".m6-settings-done").click(); // close via the REAL Done
  const distinctTokens = seenBg.size === PALETTES.length;
  const distinctPixels = seenPixels.size >= PALETTES.length - 1; // >=5 distinct pixel signatures
  recorder.record("legacy-themes-pixels",
    mismatches.length === 0 && distinctTokens && distinctPixels,
    `six themes cycled: data-theme/localStorage(darkforest.theme)/aria-pressed all match, ` +
    `--forest-bg tokens distinct=${seenBg.size}/6, pixel signatures distinct=${seenPixels.size}/6 ` +
    `(real composited screenshots, >=2 colors each)${mismatches.length ? `; mismatches: ${mismatches.slice(0, 4).join("; ")}` : ""}`);
}

// ---------------------------------------------------------------------------
// Phase 12: context usage / token counts — the server-supplied RunInfo
// (bounded public summary; ten fields, never transcripts/raw ids) rendered in
// the inspector AND exact on the wire (view-enriched window read).
// ---------------------------------------------------------------------------
async function phaseRunInfo({ page, server, recorder }) {
  // SESSION_RUN sits deep in the window (ROOT_A is a T0-era root — near the
  // bottom of the birth-DESC order); the band list mounts only the top slice.
  // Narrow the window with the run needle so the row mounts, read the pane
  // (resolve-settled — M4-U1), then restore the full window for the later
  // phases. The fixture's usage report splits across TWO events (M4-U1):
  // the ingest layer skips `used` on any event carrying `input`, and RunInfo
  // rule 3 drops it on identical clocks — one combined event made `used`
  // unrepresentable on the wire.
  await setSearch(page, SEARCH_RUN);
  await boundedWait(async () => (await domRowIds(page)).includes(SESSION_RUN) ? true : false,
    `the run row mounts under the search needle`, { timeoutMs: 12000 });
  const runInfoWait = await boundedWait(() => runInfoTexts(page, SESSION_RUN),
    `the run-info pane renders the ${SESSION_RUN} summary (resolve settled)`, { timeoutMs: 12000 });
  const rows = runInfoWait.ok === true ? runInfoWait.value : null;
  const byLabel = new Map((rows ?? []).map((r) => [r.label, r.value]));
  // REAL-9: the DOM State value is the AUTHORITATIVE HUMAN label —
  // outcomeLabel("running") = "In progress" (runInfoTexts reads it verbatim,
  // no lowercasing); the WIRE still carries the lowercase "running". EXACT
  // check only — no alternatives, no includes. The selected chip
  // (.m6-status-line [data-state]) must be EXACTLY attribute "running" with
  // human text "In progress".
  const chipWait = await boundedWait(async () => {
    const chip = await page.evaluate(() => {
      const el = document.querySelector(".m6-status-line [data-state]");
      return el ? { state: el.getAttribute("data-state"), text: (el.textContent ?? "").trim() } : null;
    });
    return chip !== null && chip.state === "running" && chip.text === "In progress" ? chip : false;
  }, "selected chip .m6-status-line [data-state]=running with human text In progress", { timeoutMs: 10000 });
  const chip = chipWait.ok === true ? chipWait.value : null;
  const domOk = runInfoWait.ok === true && rows !== null && rows.length >= 5
    && (byLabel.get("Workspace") ?? "").includes("oak")
    && byLabel.get("State") === "In progress"
    && (byLabel.get("Activity") ?? "").includes("tool")
    && /12\.5/.test(byLabel.get("Context") ?? "") && /100/.test(byLabel.get("Context") ?? "")
    && /3/.test(byLabel.get("Direct") ?? "") && /7\.5/.test(byLabel.get("Direct") ?? "")
    && chip !== null;
  // Wire exactness: a view-enriched window read carries info on the row.
  const { client } = await connectLegacyRaw(server, "ana");
  let wireOk = false;
  let wireDiag = "read failed";
  try {
    const read = await viewWindowRead(client, defaultView(), { generation: "910" });
    const node = read.nodes.find((n) => n.id === SESSION_RUN);
    const info = node?.info;
    wireOk = !!info && info.workspace === "oak" && info.state === "running"
      && info.activity === "tool" && info.used === 12.5 && info.capacity === 100
      && info.input === 3 && info.output === 7.5;
    wireDiag = info === undefined || info === null ? "info ABSENT on the row"
      : `present: workspace=${info.workspace === "oak"}, state=${info.state === "running"}, ` +
        `activity=${info.activity === "tool"}, used=${info.used === 12.5} (${info.used}), ` +
        `capacity=${info.capacity === 100}, input=${info.input === 3}, output=${info.output === 7.5}`;
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  recorder.record("legacy-run-info-context-tokens",
    domOk === true && wireOk,
    `inspector run-info rows=${rows?.length ?? 0} (pane-settled=${runInfoWait.ok === true}` +
    `${runInfoWait.ok ? "" : ` (${runInfoWait.error})`}); ` +
    `measured State='${byLabel.get("State") ?? ""}' chip state='${chip?.state ?? ""}'/'${chip?.text ?? ""}' ` +
    `(exact human 'In progress' + wire 'running'); ` +
    `Workspace/State/Activity/Context 12.5/100/Direct 3/7.5=${domOk}; ` +
    `wire info on the enriched row (used=12.5 capacity=100 input=3 output=7.5)=${wireOk} [${wireDiag}]; ` +
    `no transcript/raw-producer content representable in RunInfo (ten bounded fields)`);
  await page.click('[data-action="clear-filters"]');
  await boundedWait(async () => {
    const c = await summaryCount(page);
    return c !== null && c > 0 ? true : false;
  }, `the full window is restored after clear-filters`, { timeoutMs: 12000 });
}

// ---------------------------------------------------------------------------
// Phase 13: rich diagnostic history — tool error / failed outcome / wait /
// step / diagnostic rows; the eventSeq relay on APPROVED rows ONLY; no raw
// producer ids, no transcript markers (bounded public data only).
// ---------------------------------------------------------------------------
async function phaseRichHistory({ page, server, recorder }) {
  // SESSION_DIAG is deep in the window (under the T0-era ROOT_FAIL): narrow
  // the window with the diag needle so the row mounts (the context ancestor
  // ROOT_FAIL rides along), select it, read the pane, then restore.
  await setSearch(page, SEARCH_DIAG);
  await boundedWait(async () => (await domRowIds(page)).includes(SESSION_DIAG) ? true : false,
    `the diagnostic row mounts under the search needle`, { timeoutMs: 12000 });
  await clickRowById(page, SESSION_DIAG);
  const paneRows = await boundedWait(async () => {
    const n = await page.evaluate(() => document.querySelectorAll("[data-history-row]").length);
    return n >= 5 ? n : false;
  }, `mounted history pane shows the diagnostic rows`, { timeoutMs: 12000 });
  const kinds = await page.evaluate(() =>
    [...document.querySelectorAll("[data-history-row]")].map((el) =>
      (el.querySelector(".history-row-kind")?.textContent ?? "").trim()));
  // RICH history (the browser is the negotiated M4 client: EVERY selected
  // history request is rich) filters the JOIN-ONLY kinds as noise (heartbeat/
  // usage/diagnostic/tool diagnostic/wait timing never consume a page slot):
  // the pane shows the EMITTED kinds — create/step/tool error/coordination/
  // outcome. The join material is asserted EXACTLY below via the merged
  // closed keys it produces on the anchor rows (failure_code/reason on the
  // failed outcome, tool_name/reason/exit_code on the tool error, timeout_ms
  // on the coordination row).
  const expectedKinds = ["create", "step", "tool error", "coordination", "outcome"];
  const kindsOk = expectedKinds.every((k) => kinds.some((x) => x.includes(k)));
  // Explain seam: present on APPROVED rows (tool error, failed outcome) with
  // an opaque decimal eventSeq + conversation id; ABSENT on the others. The
  // conversation id is the CANONICAL (canvas-prefixed) root conversation id
  // that resolve() returns for an ingested canvas root (conversations.conversation_id
  // == the Root node id), NOT the bare producer `conversation` clock uuid.
  const seam = await page.evaluate(() => {
    const rows = [...document.querySelectorAll("[data-history-row]")];
    const withBtn = rows.filter((r) => r.querySelector('button.history-explain[data-action="explain"]'));
    return withBtn.map((r) => {
      const btn = r.querySelector("button.history-explain");
      const kind = (r.querySelector(".history-row-kind")?.textContent ?? "").trim();
      return { kind, seq: btn.getAttribute("data-event-seq") ?? "", conv: btn.getAttribute("data-conversation-id") ?? "" };
    });
  });
  const seamOk = seam.length >= 2
    && seam.every((s) => /^[0-9]{1,18}$/.test(s.seq) && s.conv === ROOT_FAIL)
    && seam.every((s) => s.kind.includes("tool error") || s.kind.includes("outcome"));
  // Raw rich read over a REAL M4 socket: approved rows carry the relayed
  // eventSeq; other kinds unchanged; NO raw producer event ids (leg-*) and no
  // transcript markers anywhere in the raw frame text.
  const { client } = await connectLegacyRaw(server, "ana");
  let rawOk = false;
  let rawDetail = "";
  try {
    const { page: histPage, rawText } = await richHistoryRead(client, SESSION_DIAG);
    const rows = Array.isArray(histPage.rows) ? histPage.rows : [];
    const dataOf = (r) => (typeof r.data === "string" ? JSON.parse(r.data) : (r.data ?? {}));
    const toolErr = rows.find((r) => r.kind === "tool error");
    const failedOutcome = rows.find((r) => r.kind === "outcome"
      && String(dataOf(r).state ?? "") === "failed");
    const coordination = rows.find((r) => r.kind === "coordination");
    const others = rows.filter((r) => r.kind !== "tool error" && !(r.kind === "outcome"
      && String(dataOf(r).state ?? "") === "failed"));
    // eventSeq relay on the APPROVED rows (tool error AND failed outcome) ONLY.
    const relayOk = toolErr !== null && /^[0-9]{1,18}$/.test(String(dataOf(toolErr).eventSeq ?? ""))
      && failedOutcome !== null && /^[0-9]{1,18}$/.test(String(dataOf(failedOutcome).eventSeq ?? ""));
    const cleanOthers = others.every((r) => dataOf(r).eventSeq === undefined);
    // The JOIN effects: the join-only diagnostic material lands as merged
    // closed keys on its anchor row (the pane/raw proof that the wait timing,
    // tool diagnostic and diagnostic events were processed onto their links).
    const toolJoinOk = toolErr !== null
      && String(dataOf(toolErr).tool_name ?? "") === "Bash"
      && String(dataOf(toolErr).tool_reason ?? "").length > 0
      && dataOf(toolErr).exit_code !== undefined;
    const failureJoinOk = failedOutcome !== null
      && String(dataOf(failedOutcome).failure_code ?? "") === "context_limit"
      && String(dataOf(failedOutcome).failure_reason ?? "").length > 0;
    const waitJoinOk = coordination !== null
      && String(dataOf(coordination).timeout_ms ?? "") === "1500";
    // NO raw producer event ids (leg-* nor the 64-hex join anchors) and no
    // transcript markers anywhere in the raw frame text.
    const noRawIds = !rawText.includes("leg-") && !rawText.includes(DIG_E)
      && !rawText.includes(DIG_F) && !rawText.includes(DIG_G);
    const noLeak = !LEAK_MARKERS.some((m) => rawText.includes(m));
    rawOk = rows.length >= 5 && relayOk && cleanOthers && toolJoinOk && failureJoinOk
      && waitJoinOk && noRawIds && noLeak;
    rawDetail = `rows=${rows.length} relay=${relayOk} cleanOthers=${cleanOthers} ` +
      `toolJoin=${toolJoinOk} failureJoin=${failureJoinOk} waitJoin=${waitJoinOk} ` +
      `noRawIds=${noRawIds} noLeak=${noLeak}`;
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  const domText = await page.evaluate(() => document.body?.innerText ?? "");
  const domClean = !LEAK_MARKERS.some((m) => domText.includes(m)) && !domText.includes("leg-run-act");
  recorder.record("legacy-rich-history-diagnostics",
    paneRows.ok === true && kindsOk && seamOk && rawOk && domClean,
    `pane rows=${paneRows.ok ? paneRows.value : 0} (>=5); kinds present=${kindsOk}; ` +
    `explain seam on approved rows only with decimal eventSeq + canonical conversation=${seamOk} ` +
    `(${seam.map((s) => s.kind).join(", ").slice(0, 80)}); raw rich read: ${rawDetail}; ` +
    `no transcript markers / raw event ids in the rendered DOM=${domClean}`);
  // Leave the search needle active: phase 14 observes the open pane inside its
  // bounded window, then restores the full window for the badge phase.
}

// ---------------------------------------------------------------------------
// Phase 14: NO automatic explanations — after selecting the diagnostic row and
// a bounded observation window, ZERO m4.* command frames were SENT by the
// page, and the explain section stays hidden until an explicit request.
// ---------------------------------------------------------------------------
async function phaseNoAutoExplain({ page, recorder }) {
  // Bounded observation: the page has already loaded the rich history (phase
  // 13); require the capture to be non-vacuous (received traffic present) and
  // then require zero sent m4.* frames.
  await boundedWait(async () => {
    const wire = await page.evaluate(() => (window.__dfLegacyWire ?? []).length);
    return wire > 0 ? true : false;
  }, `the page capture is non-vacuous (received frames present)`, { timeoutMs: 8000 });
  const sentM4 = await page.evaluate(() => (window.__dfLegacySentM4 ?? []).slice(0, 20));
  // Under DF_M4_EXPLAIN=synthetic the explain section is CAPABILITY-visible
  // (hidden only while explain is unconfigured) — the honest no-auto-explain
  // observable is its NO-REQUEST status ("No explanation requested…"), i.e.
  // no explanation ever ran automatically, plus zero sent m4.* frames.
  const explainState = await page.evaluate(() => {
    const el = document.querySelector('[data-region="explain"]');
    if (!el) return { present: false, status: "" };
    const status = document.querySelector('[data-indicator="m4-explain-status"]');
    return { present: true, status: (status?.textContent ?? "").trim() };
  });
  const noRequest = explainState.present
    ? /No explanation requested/.test(explainState.status)
    : true; // unconfigured: the section is absent (hidden) — also no auto request
  recorder.record("legacy-no-auto-explanation",
    sentM4.length === 0 && noRequest,
    `sent m4.* frame prefixes captured by the page=${sentM4.length} (expected 0 — one explicit ` +
    `request per explanation, never automatic; the capture records TYPE TAGS ONLY); ` +
    `explain section shows the NO-REQUEST status=${noRequest} (present=${explainState.present})`);
  // Restore the FULL window for the badge phase (phase 13 left the diag
  // search needle active to keep the pane mounted for this observation).
  await page.click('[data-action="clear-filters"]');
  await boundedWait(async () => {
    const c = await summaryCount(page);
    return c !== null && c > 0 ? true : false;
  }, `the full window is restored after clear-filters`, { timeoutMs: 12000 });
}

// ---------------------------------------------------------------------------
// Phase 15: badge ladder at an UNCHANGED head (default fresh system clock,
// relative fixture timestamps, bounded observable waits — NO new ingest):
// running/tool + old contact -> "stale" (StaleSeconds 60); running/writing +
// recent contact + old progress -> "possibly hung" (STALL 300, stale wins).
// M4-U1: the ladder row is clicked ONCE and the pane waits until populated
// (resolve settled), then ONLY the Badge row is polled — no sleep-only
// proof, every wait is a genuine same-head observable transition.
// M4-U2: (a) MOUNT via the matching server search needle per fixture (the
// ladder row is NOT guaranteed to be inside the full window's mounted top
// slice otherwise); (b) MANDATORY resolved-pane baseline Badge='none' for
// EACH fixture, then the LIVE changed value — the old simultaneous post+8s
// thresholds let the sequential observations sample the FINAL state twice
// (no transition observed); (c) STAGGERED thresholds: stale at ~post+9s,
// hung at ~post+19s, with headroom before the hung row's post+50s
// stale-wins takeover; (d) after each observation the search is cleared and
// the SAME positive selection identity is waited for (row mounted in the
// full window, still selected).
// ---------------------------------------------------------------------------
// M4-U2: read the Badge row of the RESOLVED inspector pane (NO click — the
// pane must stay on the ONE clicked selection; re-clicking resets the
// selection resolve). Returns null when the pane/row is absent.
async function paneBadgeValue(page) {
  return page.evaluate(() => {
    const pane = document.querySelector('[data-run-info="true"]');
    if (!pane) return null;
    for (const r of pane.querySelectorAll(".run-info-row")) {
      const label = (r.querySelector(".run-info-label")?.textContent ?? "").trim();
      if (label === "Badge") return (r.querySelector(".run-info-value")?.textContent ?? "").trim();
    }
    return null;
  });
}

// M4-U2 ladder observation (ONE fixture row), stage-tagged, never throws:
//  1. MOUNT via the matching SERVER SEARCH needle (the ladder row is not
//     guaranteed to be inside the full window's mounted top slice);
//  2. ONE click (runInfoTexts: selected + pane populated/resolve settled) —
//     re-clicking resets the selection resolve (selectM2Node clears
//     model.selection until the resolve lands);
//  3. MANDATORY baseline: the resolved pane's Badge must be 'none' (ForestApp
//     renders the empty wire badge "" as "none") — sampled ONCE;
//  4. LIVE transition: poll ONLY the Badge row until the expected value
//     (never re-click; the pane re-renders live on info-only upserts);
//  5. clear the search and wait for the SAME positive selection identity
//     (the row is mounted in the full window's top slice, still selected).
async function ladderObserve(page, nodeId, needle, expected,
    { transitionTimeoutMs = 15000 } = {}) {
  // M4-U3: the search needle MUST be set BEFORE the mount wait (the first U3
  // run forgot it: the row happened to mount in the top slice without the
  // search, so the post-observation clearSearch hit a HIDDEN clear button —
  // empty search — and the 30s click timeout crashed the case before the
  // last four ids recorded).
  const genWait = await setSearch(page, needle);
  if (genWait.ok !== true) {
    return { ok: false, stage: "search", error: genWait.error, baseline: null, final: null };
  }
  const mounted = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return ids.includes(nodeId) ? true : false;
  }, `the ladder row ${nodeId} mounts under its search needle '${needle}'`, { timeoutMs: 12000 });
  if (mounted.ok !== true) {
    return { ok: false, stage: "mount", error: mounted.error, baseline: null, final: null };
  }
  let baseline = null;
  try {
    const rows = await runInfoTexts(page, nodeId); // ONE click + selected + pane settled
    const byLabel = new Map((rows ?? []).map((r) => [r.label, r.value]));
    baseline = (byLabel.get("Badge") ?? "").trim();
  } catch (err) {
    return {
      ok: false, stage: "baseline-resolve",
      error: `pane never settled (${String(err?.message ?? err).slice(0, 120)})`,
      baseline: null, final: null,
    };
  }
  if (baseline !== "none") {
    return {
      ok: false, stage: "baseline",
      error: `mandatory baseline Badge is '${baseline}', expected 'none'`,
      baseline, final: baseline,
    };
  }
  let final = null;
  try {
    final = await waitUntil(async () => {
      const b = await paneBadgeValue(page);
      return b === expected ? b : false;
    }, `the ${nodeId} badge transitions LIVE to '${expected}' at an unchanged head`,
    { timeoutMs: transitionTimeoutMs, pollMs: 250 });
  } catch (err) {
    final = await paneBadgeValue(page).catch(() => null);
    return {
      ok: false, stage: "transition",
      error: String(err?.message ?? err).slice(0, 160), baseline, final,
    };
  }
  const cleared = await clearSearch(page);
  if (cleared.ok !== true) {
    return { ok: false, stage: "clear", error: cleared.error, baseline, final };
  }
  const identity = await boundedWait(async () => {
    const row = await page.$(`[data-m2-id="${nodeId}"][data-selected="true"]`);
    return row ? true : false;
  }, `the SAME positive selection identity survives the search clear ` +
    `(row ${nodeId} mounted in the full window, still selected)`, { timeoutMs: 12000 });
  if (identity.ok !== true) {
    return { ok: false, stage: "identity", error: identity.error, baseline, final };
  }
  return { ok: true, stage: "done", error: "", baseline, final };
}

async function phaseBadgeLadder({ page, pg, recorder, server, producerToken }) {
  // DEDICATED live-ladder fixture posted HERE (fresh relative clocks): the
  // transitions must be OBSERVED live at an unchanged head, and the phase's
  // runtime is not bounded relative to case start — so the ladder clocks ride
  // the phase's own post time. M4-U2 STAGGERED thresholds (~6-8s headroom
  // inside 15s bounded waits; RunInfo rule 4: last = max(born, contact,
  // stateT); STALE WINS over possibly hung — the elif order):
  //   stale2: running/tool, contact post-51s -> 'stale' at post+9s
  //           (last = post-51; stale at now - last >= StaleSeconds 60);
  //   hung2:  running/writing, contact post-10s (fresh), progress post-281s
  //           -> 'possibly hung' at post+19s (STALL 300). The stagger is
  //           REQUIRED: with simultaneous post+8s thresholds the sequential
  //           observations sample hung2's FINAL state twice (no transition).
  //           This row's stale-wins takeover would only hit at post+50s
  //           (contact post-10 + StaleSeconds 60) — the hung observation
  //           must land inside [post+19, post+50).
  // Timestamps are consistent with born/progress: both rows born post-99
  // (the batch second — keeps BOTH subtrees inside the ~5-row mounted top
  // slice so the post-clear selection-identity wait is non-vacuous);
  // born <= contact holds for both; the progress clock is the independent
  // last-progress marker (RunInfo rule 4 takes it verbatim — a progress
  // clock older than born IS the stall semantic, the same shape as the
  // first-generation hung fixture); no event is dated past post.
  const postSec = Math.floor(Date.now() / 1000);
  const fixtureStatus = await postIngest(server, producerToken, [
    ev("leg-stale2-create", ROOT_STALE2, postSec - 100, "create",
      { conversation: UUID_STALE2, workspace: "oak" }),
    ev("leg-stale2-child", SESSION_STALE2, postSec - 99, "create", { parent: ROOT_STALE2 }),
    ev("leg-stale2-state", SESSION_STALE2, postSec - 99, "outcome", { state: "running" }),
    ev("leg-stale2-act", SESSION_STALE2, postSec - 98, "activity", { activity: "tool" }),
    ev("leg-stale2-contact", SESSION_STALE2, postSec - 51, "activity", { contact: postSec - 51 }),
    ev("leg-hung2-create", ROOT_HUNG2, postSec - 100, "create",
      { conversation: UUID_HUNG2, workspace: "oak" }),
    ev("leg-hung2-child", SESSION_HUNG2, postSec - 99, "create", { parent: ROOT_HUNG2 }),
    ev("leg-hung2-state", SESSION_HUNG2, postSec - 99, "outcome", { state: "running" }),
    ev("leg-hung2-act", SESSION_HUNG2, postSec - 98, "activity", { activity: "writing" }),
    ev("leg-hung2-contact", SESSION_HUNG2, postSec - 10, "activity", { contact: postSec - 10 }),
    ev("leg-hung2-progress", SESSION_HUNG2, postSec - 281, "activity", { progress: postSec - 281 }),
  ], { path: INGEST_MOUNT });
  if (fixtureStatus !== 204) {
    recorder.record("legacy-badge-ladder-same-head", false,
      `badge-ladder fixture batch rejected: ${fixtureStatus} (expected 204)`);
    return;
  }
  // Baseline captured INSIDE the phase: no new ingest between the baseline
  // and the badge observations (the ladder transitions themselves are the
  // timer-driven patches under test). STAGGERED order: stale2 first
  // (transition post+9s), then hung2 (baseline 'none' at ~post+13s,
  // transition post+19s, stale-wins takeover post+50s).
  const headBaseline = await forestsHead(pg);
  const staleWait = await ladderObserve(page, SESSION_STALE2, SEARCH_STALE2, "stale",
    { transitionTimeoutMs: 15000 });
  const hungWait = await ladderObserve(page, SESSION_HUNG2, SEARCH_HUNG2, "possibly hung",
    { transitionTimeoutMs: 15000 });
  // M4-U1 DIAGNOSTIC (bounded, no bodies): the RAW view read of the same two
  // rows — the raw enriched info.badge is the server-side truth of the timer
  // transition; comparing it with the DOM pane separates a server-transition
  // gap from a browser-pane gap. NOT a gate: the requirement stays the
  // mounted inspector badge at an unchanged head.
  let rawCross = "unavailable";
  {
    const { client } = await connectLegacyRaw(server, "ana");
    try {
      const read = await viewWindowRead(client, defaultView(), { generation: "914" });
      const b1 = read.nodes.find((n) => n.id === SESSION_STALE2)?.info?.badge ?? "?";
      const b2 = read.nodes.find((n) => n.id === SESSION_HUNG2)?.info?.badge ?? "?";
      rawCross = `stale2=${b1}, hung2=${b2}`;
    } catch { /* diagnostic only */ } finally {
      try { client.close(); } catch { /* already closed */ }
    }
  }
  const headAfter = await forestsHead(pg);
  const fmtWait = (w) => `${w.ok === true} (baseline '${w.baseline ?? "?"}' -> '${w.final ?? "?"}'` +
    `${w.ok ? "" : `; stage=${w.stage}: ${w.error}`})`;
  recorder.record("legacy-badge-ladder-same-head",
    headAfter === headBaseline && staleWait.ok === true && hungWait.ok === true,
    `no new ingest during the ladder: head ${headBaseline} -> ${headAfter} (unchanged=${headAfter === headBaseline}); ` +
    `LIVE stale transition (contact post-51s, StaleSeconds 60, post+9s)=${fmtWait(staleWait)}; ` +
    `LIVE possibly-hung transition (progress post-281s, STALL 300, contact fresh, post+19s; ` +
    `stale-wins takeover post+50s)=${fmtWait(hungWait)}; ` +
    `MANDATORY resolved-pane baseline Badge='none' for EACH fixture, then the live change ` +
    `at the SAME unchanged head (search-mounted rows, same selection identity after clear); ` +
    `raw cross-check info.badge: ${rawCross}; ` +
    `server timer ticks PATCH at an unchanged head (server/m4-reads.md §4)`);
}

// ---------------------------------------------------------------------------
// Phase 16: rolling time-filter membership EXPIRES via an ordinary Remove
// patch at an UNCHANGED head (the roll root is born now-580s; a 600s rolling
// window drops it after ~20s of real time — no ingest, no reset).
// ---------------------------------------------------------------------------
async function phaseRollingExpiry({ page, pg, recorder, server, producerToken }) {
  // Dedicated expiry fixture posted HERE with a FRESH relative birth (born
  // now-580s): inside a 600s rolling window at post time; it expires ~20s of
  // real time later via an ordinary Remove patch — with NO further ingest.
  const roll2Status = await postIngest(server, producerToken, [
    ev("leg-roll2-create", ROOT_ROLL2, Math.floor(Date.now() / 1000) - 580, "create",
      { conversation: UUID_ROLL2, workspace: "oak" }),
    ev("leg-roll2-child", SESSION_ROLL2, Math.floor(Date.now() / 1000) - 579, "create",
      { parent: ROOT_ROLL2 }),
  ], { path: INGEST_MOUNT });
  if (roll2Status !== 204) {
    recorder.record("legacy-rolling-expiry-same-head", false,
      `expiry fixture batch rejected: ${roll2Status} (expected 204)`);
    return;
  }
  const headBaseline = await forestsHead(pg);
  // ROOT_ROLL2's subtree sits deep in the birth-DESC order (the fixture timer
  // roots are above it) and the band list mounts only the top slice: narrow
  // the window with the roll2 needle so exactly [ROOT_ROLL2, SESSION_ROLL2]
  // mount INSIDE the 600s rolling window.
  await setSearch(page, SEARCH_ROLL2);
  await setTimeRange(page, "600");
  const visible = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return ids.includes(ROOT_ROLL2) && ids.includes(SESSION_ROLL2) ? true : false;
  }, `the roll2 subtree is inside the 600s rolling window before expiry`, { timeoutMs: 12000 });
  const headBefore = await forestsHead(pg);
  const expired = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return !ids.includes(ROOT_ROLL2) && !ids.includes(SESSION_ROLL2) ? true : false;
  }, `the roll2 subtree EXPIRES out of the rolling window at an unchanged head`, { timeoutMs: 40000, pollMs: 500 });
  const headAfter = await forestsHead(pg);
  // clear-filters resets the FULL filter set — including time (M4Filters.State
  // defaults to TimeRange.All) — so the explicit "all" select is redundant.
  // M6: the "600" select above left the filter dialog OPEN and its
  // .m6-filter-guidance intercepts pointer events OUTSIDE — close via the
  // real Done first (same helper as the composed-filter phase).
  await ensureFiltersClosed(page);
  await page.click('[data-action="clear-filters"]');
  await boundedWait(async () => {
    const c = await summaryCount(page);
    return c !== null && c > 0 ? true : false;
  }, `the full window is restored after clear-filters`, { timeoutMs: 12000 });
  recorder.record("legacy-rolling-expiry-same-head",
    visible.ok === true && expired.ok === true && headBefore === headBaseline && headAfter === headBefore,
    `rolling 600s: roll root (born now-580s) visible before expiry=${visible.ok === true}; ` +
    `expires via an ordinary Remove patch=${expired.ok === true}; head ${headBefore} -> ${headAfter} ` +
    `(unchanged=${headAfter === headBefore}, baseline=${headBaseline}); NO new ingest, NO window reset`);
}

// ---------------------------------------------------------------------------
// Phase 17: frozen-clock EXACT projection check (isolated config + separate
// restart). Requires the documented server.mjs relay (e2e/m4-legacy.md §relay):
//   - EXTRA_ENV_ALLOWLIST gains DF_M4_NOW_SECONDS (strict decimal, server/
//     m4-reads.md §4) plus DF_M4_MANAGE / DF_M4_EXPLAIN;
//   - ServerProcess gains restartWithExtraEnv(overlayOrNull): merge the
//     overlay into the spawn env, restart on the SAME classes/port/DB; null
//     restores the base overlay.
// Without that relay the phase FAILS CLOSED with the exact gap (never a skip).
// ---------------------------------------------------------------------------
const FROZEN_RELAY_GAP =
  "legacy: frozen-clock phase needs the server.mjs relay (e2e/m4-legacy.md §relay): " +
  "EXTRA_ENV_ALLOWLIST += DF_M4_NOW_SECONDS (strict decimal) + DF_M4_MANAGE + DF_M4_EXPLAIN, " +
  "and ServerProcess.restartWithExtraEnv(overlayOrNull) (merge overlay -> restart same classes/port/DB; " +
  "null restores the base). The current server.mjs freezes #extraEnv at construction, so a frozen-clock " +
  "restart is impossible without it.";

async function phaseFrozenClock({ server, pg, recorder }) {
  if (typeof server.restartWithExtraEnv !== "function") {
    recorder.record("legacy-frozen-clock-projection", false, FROZEN_RELAY_GAP);
    throw new Error(FROZEN_RELAY_GAP);
  }
  if (!/^\d{1,16}$/.test(String(T_FROZEN))) {
    throw new Error("legacy: T_FROZEN must be an integer-form decimal");
  }
  const frozenValue = String(T_FROZEN);

  // Contrast BEFORE the freeze (fresh clock): the frozen fixture's running/tool
  // child (contact T_FROZEN-30, ~years in the past) is ALREADY stale at the
  // fresh clock — proving the frozen check below is a real pin, not a vacuity.
  let preFreezeStale = false;
  {
    const { client } = await connectLegacyRaw(server, "ana");
    try {
      const read = await viewWindowRead(client, defaultView(), { generation: "920" });
      const node = read.nodes.find((n) => n.id === SESSION_FROZEN);
      preFreezeStale = node?.info?.badge === "stale";
    } finally {
      try { client.close(); } catch { /* already closed */ }
    }
  }

  const headBefore = await forestsHead(pg);
  await server.restartWithExtraEnv({ DF_M4_NOW_SECONDS: frozenValue });

  // M4-U1 — the frozen membership EXACTLY: ViewFilter.matchesTime pins BOTH
  // bounds of TimeRange.Last INCLUSIVELY — `birth >= now - d && birth <= now`
  // (the production server bounds the upper end at the sweep clock; the pure
  // client model has no clock to bound against). The now-era RELATIVE
  // fixtures (ROLL/ROLL2/STALE/HUNG/STALE2/HUNG2 + children) were born in
  // the FUTURE of the frozen clock (real epoch >> T_FROZEN) and are therefore
  // EXCLUDED BY DESIGN — not a gap, the documented production semantics. The
  // T0-era roots (A/FAIL/OLD + seed-era births 50..300) fall below the
  // T_FROZEN-600 lower bound; the hidden/archived and unauthorized maple
  // roots never ride. The exact authorized set is therefore
  // {ROOT_FROZEN, SESSION_FROZEN} — born T_FROZEN-300/-299, inside the
  // window. Server DFS order irrelevant; the exclusions are asserted
  // explicitly (bounded probe list) so a future semantic drift fails closed.
  // M4-U2: the beyond-all-bands filler roots (born T0+1001..T0+1050) fall
  // BELOW the T_FROZEN-600 lower bound like the other T0-era rows — the
  // exact authorized set is UNCHANGED by the filler batch (the UPPER bound
  // birth <= frozenNow pin is preserved as-is).
  const expected = new Set([ROOT_FROZEN, SESSION_FROZEN]);
  const excludedProbe = [
    // future-born relative fixtures (upper-bound exclusions):
    ROOT_ROLL, SESSION_ROLL, ROOT_ROLL2, SESSION_ROLL2,
    ROOT_STALE, SESSION_STALE, ROOT_HUNG, SESSION_HUNG,
    ROOT_STALE2, SESSION_STALE2, ROOT_HUNG2, SESSION_HUNG2,
    // T0-era / seed-era rows (lower-bound exclusions):
    ROOT_A, SESSION_RUN, ROOT_FAIL, SESSION_DIAG, ROOT_OLD, "n-oak-a",
  ];
  const { client } = await connectLegacyRaw(server, "ana");
  let exactOk = false;
  let badgePinnedOk = false;
  let violationIds = [];
  let frozenBadgeText = "?";
  let detail = "";
  try {
    const first = await viewWindowRead(client, defaultView({ time: { kind: "last", seconds: 600 } }),
      { generation: "921" });
    const firstSet = new Set(first.rows);
    // Bounded second read (poll-based; the assertion is the SECOND read's
    // exact content, never elapsed time): the frozen clock does not advance,
    // so membership must NOT drift (no rolling expiry patch).
    const second = await boundedWait(async () => {
      const again = await viewWindowRead(client, defaultView({ time: { kind: "last", seconds: 600 } }),
        { generation: "922" });
      const againSet = new Set(again.rows);
      const same = firstSet.size === againSet.size && [...firstSet].every((id) => againSet.has(id));
      return same ? again : false;
    }, "a second identical frozen-clock read (membership pinned, no drift)",
    { timeoutMs: 12000, pollMs: 2500 });
    const rows = second.ok ? second.value.rows : [];
    violationIds = excludedProbe.filter((id) => rows.includes(id));
    exactOk = second.ok === true && rows.length === expected.size
      && rows.every((id) => expected.has(id)) && violationIds.length === 0;
    const frozenNode = (second.ok ? second.value.nodes : []).find((n) => n.id === SESSION_FROZEN);
    // The frozen clock pins the badge: contact T_FROZEN-30 is FRESH at the
    // frozen now (30 < 60) — the badge is the ACTUAL empty string even though
    // the fresh clock had already marked it stale (preFreezeStale above).
    // M4ViewCodec.encodeInfo ALWAYS emits the badge key (never optional):
    // the assertion is the exact "" value, never optional-undefined.
    frozenBadgeText = frozenNode === undefined ? "<row absent>"
      : frozenNode.info === undefined ? "<info absent>"
      : JSON.stringify(frozenNode.info.badge);
    badgePinnedOk = frozenNode !== undefined && frozenNode.info !== undefined
      && frozenNode.info.badge === "";
    detail = `rows=${rows.length}/${expected.size} exact=${exactOk} (exclusion violations=${violationIds.length}` +
      `${violationIds.length === 0 ? "" : `: ${violationIds.join(", ").slice(0, 160)}`}); ` +
      `second read pinned=${second.ok === true}; ` +
      `frozen badge pinned (actual "")=${badgePinnedOk} (frozen badge=${frozenBadgeText}; ` +
      `fresh-clock contrast stale=${preFreezeStale})`;
  } finally {
    try { client.close(); } catch { /* already closed */ }
  }
  const headAfter = await forestsHead(pg);
  // Restore the base overlay (fresh clock) on the same classes/port/DB.
  await server.restartWithExtraEnv(null);
  recorder.record("legacy-frozen-clock-projection",
    preFreezeStale && exactOk && badgePinnedOk && headAfter === headBefore,
    `${detail}; head ${headBefore} -> ${headAfter} (unchanged=${headAfter === headBefore}); ` +
    `frozen now=${frozenValue} via DF_M4_NOW_SECONDS (isolated config, separate restart); ` +
    `base overlay restored afterwards`);
}

// ---------------------------------------------------------------------------
// Phase 18: access revocation purge (scoped synthetic DML on the disposable
// fixture ONLY) + accessible focus: the FULL scope purges (rows, selection,
// pins, marquee state) while the FILTER SET survives view-private; focus must
// never end up on a detached row; no post-purge data frames leak.
// ---------------------------------------------------------------------------
async function phaseRevokePurgeFocus({ page, server, pg, recorder }) {
  // Filter set before the revoke (must survive); focus a row before it
  // purges. SESSION_RUN sits deep in the window — narrow with the run needle
  // so the row mounts (the context ancestor ROOT_A rides along).
  await setSearch(page, SEARCH_RUN);
  await boundedWait(async () => {
    const ids = await domRowIds(page);
    return ids.includes(SESSION_RUN) ? true : false;
  }, `search '${SEARCH_RUN}' active before the revoke (row mounted)`, { timeoutMs: 12000 });
  await clickRowById(page, SESSION_RUN);
  await boundedWait(async () => page.evaluate((id) =>
    document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
    SESSION_RUN), `the run row is selected before the revoke`, { timeoutMs: 10000 });
  await page.focus(`[data-m2-id="${SESSION_RUN}"]`).catch(() => {});
  // Settle the selection resolve round trip (its response carries the fixture
  // node/conversation ids) BEFORE marking the capture, so the post-revoke
  // slice never samples a pre-revoke resolve frame.
  await page.waitForTimeout(600);

  // Scoped revocation: drop ana's grants on the disposable fixture (this is
  // the ONLY DML in the case; run-owned lifecycle, synthetic actors only).
  await pg.sql(
    `DELETE FROM membership_grants WHERE forest_id = '${FOREST}' AND actor_id = 'ana'`);
  // Mark the capture AFTER the revocation and the selection resolve round
  // trip have landed: the slice below must carry ONLY post-revoke traffic.
  const wireMark = await page.evaluate(() => (window.__dfLegacyWire ?? []).length);
  // M4-U3: best-effort wake-up — type the broader probe to wake the head
  // poller (a pure grant delete may not wake it). RACE NOTE: the purge may
  // land FIRST and hide the M4 strip (see the raw re-probe note below); a
  // timeout here means the purge already landed and the wake-up is moot —
  // the purged wait is the real gate. Short bounded timeout: never a 30s
  // actionability crash.
  await page.fill("#run-search", SEARCH_REVOKE_PROBE, { timeout: 4000 }).catch(() => {});

  const purged = await boundedWait(async () => {
    const ids = await domRowIds(page);
    return ids.length === 0 ? true : false;
  }, `every authorized row is purged after the scope loss`, { timeoutMs: 15000 });
  // M4-U3: the post-purge broader-search proof moves to the RAW protocol
  // client. The product HIDES the whole M4 strip once the purge lands
  // (onM2Purged -> progressive=false -> m4Strip hidden: no rendered window,
  // nothing to filter — the ForestApp m4Strip binding), so the DOM search
  // input is NOT actionable post-purge (U3-r2 proved it: the M4-U2 DOM
  // re-probe fill timed out on the hidden input and crashed the case before
  // this id recorded). The honest non-vacuous proof is server-side: a fresh
  // read under the BROADER probe (which would match many fixture rows if ana
  // were still authorized) must come back EMPTY. Together with the purge
  // transition above (rows -> 0) and stillEmpty below, silence is ruled out.
  let reprobe = { ok: false, detail: "not-run" };
  {
    let client = null;
    try {
      const conn = await connectLegacyRaw(server, "ana");
      client = conn.client;
      const read = await viewWindowRead(client, defaultView({ search: SEARCH_REVOKE_PROBE }),
        { generation: "923" });
      reprobe = { ok: read.rows.length === 0, detail: `fresh broader read rows=${read.rows.length}` };
    } catch (e) {
      reprobe = { ok: false,
        detail: `fresh broader read failed: ${String((e && e.message) || e).slice(0, 120)}` };
    } finally {
      try { if (client !== null) client.close(); } catch { /* already closed */ }
    }
  }
  const stillEmpty = await page.evaluate(() =>
    document.querySelectorAll("[data-m2-id]").length === 0);
  const focusOk = await page.evaluate(() => {
    const el = document.activeElement;
    if (!el || el === document.body) return true; // focus fell back to the document
    // Never a detached/purged row; a live control (e.g. the search input) is fine.
    return !el.hasAttribute("data-m2-id") && document.contains(el);
  });
  const filterSurvived = await page.evaluate(() => ({
    search: document.querySelector("#run-search")?.value ?? "",
    selected: [...document.querySelectorAll('[data-m2-id][data-selected="true"]')].length,
  }));
  // M4-U2: the post-purge leak scan is BROADER than M4-U1's two fixture ids:
  // ANY canvas: root id (including the 50 beyond-all-bands fillers), any
  // session:synthetic-legacy id, the transcript RECEIPT markers (they never
  // surface — non-disclosure), and RunInfo LABEL payload keys (workspace/
  // badge). The capture slice is AFTER the revoke marker, so it carries ONLY
  // post-revoke traffic — all of it under the broader probe.
  const leakAfter = await page.evaluate(({ mark, markers }) => {
    const wire = (window.__dfLegacyWire ?? []).slice(mark).join("\n");
    const has = (s) => wire.includes(s);
    return {
      canvas: has("canvas:"),
      session: has("session:synthetic-legacy"),
      transcript: markers.some(has),
      labels: has('"workspace":') || has('"badge":'),
    };
  }, { mark: wireMark, markers: [...LEAK_MARKERS] });
  const leakClean = !leakAfter.canvas && !leakAfter.session
    && !leakAfter.transcript && !leakAfter.labels;
  recorder.record("legacy-revoke-purge-focus",
    purged.ok === true && reprobe.ok === true && stillEmpty && focusOk
      && filterSurvived.search.startsWith("synthetic")
      && filterSurvived.selected === 0 && leakClean,
    `grant revocation purges the FULL scope: rows empty=${purged.ok === true}, ` +
    `selection/pins purged=${filterSurvived.selected === 0}; the FILTER SET survives view-private ` +
    `(search input still '${filterSurvived.search.slice(0, 30)}'); the BROADER post-purge proof is ` +
    `server-side (the product hides the M4 strip post-purge — no rendered window to filter): ` +
    `${reprobe.detail} (empty=${reprobe.ok === true}); the DOM window stayed empty=${stillEmpty}; ` +
    `accessible focus is never a detached row=${focusOk}; ` +
    `no post-purge frame leaks under the broader search: canvas ids=${!leakAfter.canvas}, ` +
    `session ids=${!leakAfter.session}, transcript receipt markers=${!leakAfter.transcript}, ` +
    `RunInfo label payloads=${!leakAfter.labels}`);
}

// ---------------------------------------------------------------------------
// runLegacyCase — the case entry point the dispatcher invokes.
//   { server, pg, browser, contexts, recorder, repoRoot, producerToken }
// producerToken: ephemeral SYNTHETIC value generated IN MEMORY by the Node
// harness for this run only; the dispatcher must pass the SAME value to the
// server process env as DF_INGEST_TOKEN (and DF_M4_MANAGE=synthetic /
// DF_M4_EXPLAIN=synthetic — server.mjs relay, e2e/m4-legacy.md §2). It flows
// ONLY through postIngest headers — never argv, files, reports or details.
// repoRoot is accepted for dispatcher-signature parity (this case spawns no
// child process; the Python reporter belongs to the ingest case).
// ---------------------------------------------------------------------------
export async function runLegacyCase({ server, pg, browser, contexts, recorder, repoRoot, producerToken, runDir }) {
  validatedRunOrigin(server);
  if (typeof producerToken !== "string" || producerToken.length === 0
      || producerToken.length > 512 || /[\r\n]/.test(producerToken)) {
    throw new Error("runLegacyCase: producerToken must be a non-empty synthetic in-memory string (no newlines)");
  }
  // Fresh system clock (default): the main run must NOT carry DF_M4_NOW_SECONDS;
  // the frozen-clock phase restarts with an isolated config (phase 17).
  const nowSec = Math.floor(Date.now() / 1000);

  await phaseFixture({ server, pg, recorder, producerToken });

  // One person = one isolated context (suite convention); the page carries the
  // bounded capture init script (received frames + sent m4.* type tags only).
  const ctx = await makeContext(browser, server, "ana");
  contexts.push(ctx);
  const page = await openM2App(ctx, server, { initScript: legacyCaptureInitScript() });

  await phaseGlDomParity({ page, recorder, runDir });
  await phaseReplayLate({ server, pg, recorder, producerToken });
  await phaseSearch({ page, server, recorder, producerToken });
  await phaseWorkspaceFilter({ page, server, recorder });
  await phaseTimeFilters({ page, server, recorder, nowSec });
  await phaseFailedUnclaimed({ page, server, pg, recorder });
  await phaseOutcomeActivity({ page, server, recorder });
  await phaseSummaryReset({ page, recorder });
  await phaseKeyboardZoom({ page, server, recorder });
  await phaseAnchorPins({ page, server, recorder, producerToken });
  await phaseMarquee({ page, recorder, runDir });
  await phaseFoldsViewPrivate({ page, browser, server, contexts, recorder, producerToken });
  await phaseMobileTouch({ browser, server, contexts, recorder });
  await phaseThemes({ page, recorder });
  await phaseRunInfo({ page, server, recorder });
  await phaseRichHistory({ page, server, recorder });
  await phaseNoAutoExplain({ page, recorder });
  await phaseBadgeLadder({ page, pg, recorder, server, producerToken });
  await phaseRollingExpiry({ page, pg, recorder, server, producerToken });
  await phaseFrozenClock({ server, pg, recorder });
  await phaseRevokePurgeFocus({ page, server, pg, recorder });
  // Contexts are closed by the dispatcher (suite convention); the run-owned
  // server restarts inside phase 17 reuse the SAME classes/port/DB.
}
