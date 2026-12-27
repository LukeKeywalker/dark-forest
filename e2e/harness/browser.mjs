// Playwright helpers for the DarkForest e2e harness: fixed-viewport contexts
// with synthetic test-session cookies, mounted-page waits, selector accessors
// (browser/contract.md §7) and the real WebGL2 nonblank-card pixel check
// (SwiftShader software rendering — verified working with the pinned
// Playwright Chromium; no GPU).
import { chromium } from "playwright";
import { decodePng } from "./png.mjs";

export const TARGET = "conv-oak-target";
export const OTHER_OAK = "conv-oak-other";
export const MAPLE_CONV = "conv-maple-1";

// Software WebGL2 only (coordinator directive: no GPU). Verified against the
// pinned Playwright Chromium build during harness development.
export const BROWSER_ARGS = [
  "--use-gl=angle",
  "--use-angle=swiftshader",
  "--enable-unsafe-swiftshader",
  "--disable-gpu",
  "--force-color-profile=srgb",
  "--disable-lcd-text",
];

export async function launchBrowser(extraArgs = []) {
  // M2 note (additive, default-preserving): the non-WebGL fallback subtest
  // launches a second browser with WebGL disabled; the default launch keeps
  // the exact M1 argument set (SwiftShader software WebGL2).
  let browser;
  try {
    browser = await chromium.launch({ headless: true, args: [...BROWSER_ARGS, ...extraArgs] });
  } catch (err) {
    throw new Error(`Playwright Chromium launch failed (install the matching browsers with ` +
      `"npx playwright install chromium chromium-headless-shell" for the locked 1.65.2): ${err}`);
  }
  return browser;
}

/** Synthetic login through the real POST /dark-forest/test-session endpoint. */
export async function loginCookie(server, actor) {
  const res = await fetch(`${server.origin}/dark-forest/test-session`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Origin: server.origin },
    body: JSON.stringify({ actor }),
  });
  if (res.status !== 200) {
    // Diagnostic improvement ([M1-D-500], bounded + sanitized — no test semantics
    // changed): include a short body excerpt so future endpoint failures are
    // self-describing in the run evidence.
    const excerpt = (await res.text().catch(() => "")).slice(0, 512)
      .replace(/df_session=[^\s;"']+/g, "df_session=<redacted>");
    throw new Error(`test-session for synthetic actor ${actor} failed: HTTP ${res.status}` +
      (excerpt ? ` body=${JSON.stringify(excerpt)}` : ""));
  }
  const setCookie = res.headers.getSetCookie?.() ?? [];
  const cookieHeader = setCookie.find((c) => c.startsWith("df_session="));
  if (!cookieHeader) throw new Error("test-session did not set df_session");
  const [pair] = cookieHeader.split(";");
  const eq = pair.indexOf("=");
  return { name: pair.slice(0, eq), value: pair.slice(eq + 1) };
}

/**
 * One person = one isolated browser context with its synthetic cookie, fixed
 * viewport/pixel ratio/motion (image-comparison determinism).
 */
export async function makeContext(browser, server, actor, { reducedMotion = "reduce" } = {}) {
  // M2 note (additive, default-preserving): the M2 zoom case exercises the
  // NORMAL-motion interpolation path in a second context; the default keeps
  // the exact M1 behavior (prefers-reduced-motion: reduce).
  const cookie = await loginCookie(server, actor);
  const context = await browser.newContext({
    viewport: { width: 1280, height: 900 },
    deviceScaleFactor: 1,
    reducedMotion,
  });
  await context.addCookies([{
    name: cookie.name,
    value: cookie.value,
    domain: "127.0.0.1",
    path: "/dark-forest/",
    httpOnly: true,
    sameSite: "Strict",
    expires: -1,
  }]);
  return context;
}

// M6 navigation: the default full-height WebGL graph renders WITHOUT the row
// list. The ONLY real UI that brings the accessible row list back is
// `button[data-action="list-view"]` (aria-pressed="true" while open; the state
// persists over reload). Drivers must run ensureListViewOpen() BEFORE waiting
// for visible rows. Real controls only: no script state writes, no forced
// clicks, no hidden test modes, no assertion changes.
export const LIST_VIEW_SELECTOR = 'button[data-action="list-view"]';

/**
 * Ensure the accessible row list is reachable through the REAL UI, then let
 * the caller's own row waits proceed unchanged.
 *
 * Semantics (fail-closed, explicit, no timing changes to existing waits):
 *  - the list-view control ALWAYS wins when present: early-await its
 *    VISIBLE state, click it only while aria-pressed !== "true" (persistence
 *    over reload means a re-open may already be open), then REQUIRE
 *    aria-pressed="true" — all BEFORE the caller's unmodified waits. A
 *    missing/disabled control or a pressed state that never lands THROWS
 *    (never falls through, never fakes the state).
 *  - fallback with NO control: require a VISIBLE row (non-empty bounding
 *    rect — count alone conflates mounted-with-hidden), polling within the
 *    caller's existing budget, and THROW explicitly on timeout.
 *  - button-only probe mode (`rowSelector: null`, e.g. fault-held opens where
 *    rows are intentionally absent): decided on the first tick — drive the
 *    control if present, else return "absent". NEVER times out.
 */
export async function ensureListViewOpen(page, { rowSelector = null, timeoutMs = 10000, pollMs = 100 } = {}) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    let probe;
    try {
      probe = await page.evaluate(([btnSel, rowSel]) => {
        const btn = document.querySelector(btnSel);
        let rowVisible = false;
        if (rowSel) {
          for (const el of document.querySelectorAll(rowSel)) {
            const r = el.getBoundingClientRect();
            if (r.width > 0 && r.height > 0) { rowVisible = true; break; }
          }
        }
        return { button: !!btn, rowVisible };
      }, [LIST_VIEW_SELECTOR, rowSelector]);
    } catch {
      probe = null; // execution context destroyed mid-navigation: keep polling
    }
    if (probe) {
      if (probe.button) {
        const btn = page.locator(LIST_VIEW_SELECTOR);
        await btn.waitFor({ state: "visible", timeout: timeoutMs });
        if ((await btn.getAttribute("aria-pressed")) !== "true") await btn.click();
        await page.waitForFunction(
          (sel) => document.querySelector(sel)?.getAttribute("aria-pressed") === "true",
          LIST_VIEW_SELECTOR, { timeout: timeoutMs });
        return "open";
      }
      if (rowSelector) {
        if (probe.rowVisible) return "rows-visible";
      } else {
        return "absent"; // fault-held / button-less surface: never time out
      }
    }
    if (Date.now() > deadline) {
      throw new Error(`ensureListViewOpen timed out after ${timeoutMs}ms: no list-view ` +
        `control (${LIST_VIEW_SELECTOR}) and no VISIBLE rows (${rowSelector})`);
    }
    await new Promise((r) => setTimeout(r, pollMs));
  }
}

/** Open the mounted production page (real server assets, real WebSocket). */
export async function openApp(context, server, { timeoutMs = 20000, initScript = null } = {}) {
  const page = await context.newPage();
  // initScript runs before ANY page script on every navigation: the place to
  // install page-level interception (e.g. the WebSocket result-frame holder)
  // that must wrap sockets the app creates later, including remount reconnects.
  if (initScript) await page.addInitScript(initScript);
  await page.goto(`${server.origin}/dark-forest/`, { waitUntil: "domcontentloaded" });
  await page.waitForSelector("#dark-forest-root .darkforest-screen", { timeout: timeoutMs });
  await page.waitForSelector('[data-connection="connected"]', { timeout: timeoutMs });
  // M6 navigation: on the full-height graph surface the row list is hidden by
  // default — open it through the REAL control BEFORE the row wait (a no-op on
  // surfaces that render rows directly). The row wait below is unchanged.
  await ensureListViewOpen(page, { rowSelector: `[data-node="${TARGET}"]`, timeoutMs });
  await page.waitForSelector(`[data-node="${TARGET}"]`, { timeout: timeoutMs });
  return page;
}

export async function selectNode(page, nodeId) {
  await page.click(`[data-node="${nodeId}"]`);
  await page.waitForFunction(
    (id) => document.querySelector(`[data-node="${id}"]`)?.getAttribute("data-selected") === "true",
    nodeId, { timeout: 10000 });
}

export async function clickAction(page, action, { enabledTimeoutMs = 10000 } = {}) {
  const button = page.locator(`[data-action="${action}"]`);
  await button.waitFor({ state: "visible", timeout: 10000 });
  // M2-surface adaptation (assertion-preserving): on the progressive surface
  // claim/release stay disabled until the selection resolve round-trip lands
  // (browser/m2-contract.md §9.3 — "Claim/release remain disabled until the
  // selection is resolved"). The M1 flow selects then clicks immediately; the
  // bounded wait synchronizes with the async resolve without weakening the
  // assertion: a genuinely disabled button still throws after the grace.
  const enabled = await page
    .waitForFunction(
      (sel) => { const el = document.querySelector(sel); return !!el && !el.disabled; },
      `[data-action="${action}"]`,
      { timeout: enabledTimeoutMs },
    )
    .then(() => true, () => false);
  if (!enabled) throw new Error(`[data-action="${action}"] is disabled when clicked`);
  await button.click();
}

export async function isActionDisabled(page, action) {
  return page.locator(`[data-action="${action}"]`).evaluate((el) => el.disabled);
}

export async function actionLabel(page, action) {
  return (await page.locator(`[data-action="${action}"]`).textContent())?.trim() ?? "";
}

/** { rev, owner } from the card badge; owner is "" for a free conversation.
 *  NOTE: the [data-claim-rev] element is the badge div, which ALSO contains the
 *  owner text as a child (textContent would be e.g. "7 — free"); the revision
 *  is read from the attribute value (ForestApp sets data-claim-rev := rev). */
export async function badgeOf(page, nodeId = TARGET) {
  return page.evaluate((id) => {
    const card = document.querySelector(`[data-node="${id}"]`);
    if (!card) return null;
    const revEl = card.querySelector("[data-claim-rev]");
    const rev = revEl ? revEl.getAttribute("data-claim-rev")?.trim() ?? null : null;
    const ownerEl = card.querySelector("[data-claim-owner]");
    const owner = ownerEl ? ownerEl.getAttribute("data-claim-owner") ?? "" : null;
    return { rev, owner };
  }, nodeId);
}

export async function noticeText(page) {
  // M2-surface adaptation (semantics-preserving): the progressive M2 notice
  // area ALSO carries class "notice" (class="notice m2-notice", driven by
  // m2NoticeVar kinds resnapshot/anchor-lost/resolve/revoked). M1 assertions
  // read the M1 notice (model.notice: claimed/released/...); the :not() scope
  // keeps exactly that element on the M2 surface (and survives a future M2
  // class rename). M2 notice assertions use m2NoticeOf() in m2.mjs instead.
  return (await page.locator(".notice:not(.m2-notice)").textContent())?.trim() ?? "";
}

export async function historyRowCount(page) {
  return page.locator("[data-history-row]").count();
}

export async function inspectorSummary(page) {
  return (await page.locator(".summary").textContent())?.trim() ?? "";
}

export async function connectionState(page) {
  return page.locator("[data-connection]").getAttribute("data-connection");
}

/**
 * Real WebGL2 nonblank rendered card: NOT context-only.
 *  1. the mounted canvas really holds a WebGL2 context (the app created it —
 *     a fresh getContext would also succeed, so the drawing-buffer size is the
 *     real proof the app initialized the scene: CardScene.resize only runs
 *     after a successful context + program init);
 *  2. the composited element screenshot decodes to >= 2 distinct colors
 *     (clear color + the drawn card quad) at a resized buffer width.
 * A selection must exist first: the card scene draws on demand.
 *
 * M7 List adaptation (assertion-preserving; real controls only): the M7
 * synchronized row view HIDES the canvas while open (style.css
 * `.darkforest-screen.m6[data-list-view="true"] .progressive-canvas` ->
 * visibility:hidden, real laid-out rect kept for geometry only), so the
 * composited screenshot would wait forever on an invisible element. When
 * the List is open on the live app, webglCardCheck now CLOSES it through
 * the REAL `button[data-action="list-view"]` control, waits for the REAL
 * graph contribution (pressed state flipped AND the canvas computed
 * visibility + non-zero rect), captures the UNCHANGED screenshot proof, and
 * RESTORES the user's mode in `finally` (the same real control back to
 * open; the toggle is roving-focus only, so the selection must be
 * IDENTICAL before/after — drift fails closed). With NO list control
 * (M1 surface) or the List already closed, the M1 behavior is untouched.
 * No script state writes, no forced clicks, no fake evidence: the pixels
 * are always the app's own composited frame.
 */
export async function webglCardCheck(page, { minDistinct = 2, listToggleTimeoutMs = 8000 } = {}) {
  // M2-surface adaptation (assertion-preserving): on the progressive surface
  // canvas.forest-canvas is HIDDEN ([hidden] — the band list is the real
  // representation) and canvas.progressive-canvas draws the real WebGL2 scene
  // every frame. The M1 assertion — a real WebGL2 context, a real resized
  // drawing buffer and >= 2 distinct colors in the composited pixels — is
  // preserved by targeting whichever canvas actually renders on this surface.
  const progressive = await page.evaluate(() =>
    !!document.querySelector('[data-m2="active"] canvas.progressive-canvas'));
  const canvasSel = progressive ? "canvas.progressive-canvas" : "canvas.forest-canvas";
  const hasContext = await page.evaluate((sel) => {
    const c = document.querySelector(sel);
    return !!c && !!c.getContext("webgl2");
  }, canvasSel);
  if (!hasContext) throw new Error(`${canvasSel} has no active WebGL2 context`);
  const size = await page.evaluate((sel) => {
    const c = document.querySelector(sel);
    return { width: c.width, height: c.height, clientWidth: c.clientWidth };
  }, canvasSel);
  if (size.width <= 300) {
    throw new Error(`drawing buffer was never resized by the scene (width=${size.width}); ` +
      "WebGL2 scene did not initialize");
  }
  // M7 List: the canvas is hidden while the synchronized row view is open.
  // Probe the USER's mode first (real control + screen root) so it can be
  // restored exactly.
  // Selection identity (review defect 1): on the PROGRESSIVE surface the
  // selection is the FULL set of REAL rows `[data-m2-id][data-selected=true]`
  // — sorted ids compared as arrays (a Claim-selected baseline is captured
  // here and re-compared after restore). A GLOBAL [data-selected='true']
  // ALSO matches hidden Plant option buttons and legacy M1 cardRows —
  // unnamed shadows that are never the selection. On the M1/legacy fallback
  // the real row carries data-node (a shadow without it can never count)
  // and a GENUINE null stays null.
  const readSelection = () => page.evaluate((isProgressive) => {
    if (isProgressive) {
      return [...document.querySelectorAll("[data-m2-id][data-selected='true']")]
        .map((el) => el.getAttribute("data-m2-id"))
        .sort();
    }
    const sel = document.querySelector("[data-selected='true'][data-node]");
    return sel ? sel.getAttribute("data-node") : null;
  }, progressive);
  const selectedBefore = await readSelection();
  const modeBefore = await page.evaluate((btnSel) => {
    const btn = document.querySelector(btnSel);
    const root = document.querySelector(".darkforest-screen.m6");
    return {
      button: !!btn,
      pressed: btn ? btn.getAttribute("aria-pressed") : null,
      listViewAttr: root ? root.getAttribute("data-list-view") : null,
    };
  }, LIST_VIEW_SELECTOR);
  const listShown = modeBefore.button
    && (modeBefore.pressed === "true" || modeBefore.listViewAttr === "true");
  let closedForCapture = false;
  let result = null;
  // The try begins BEFORE the close-click: a failed post-click wait must
  // still run the finally restoration (a wait outside the try would strand
  // the user in graph mode). closedForCapture stays declared OUTSIDE.
  try {
    if (listShown) {
      const btn = page.locator(LIST_VIEW_SELECTOR);
      await btn.waitFor({ state: "visible", timeout: listToggleTimeoutMs });
      await btn.click();
      // The flag is raised IMMEDIATELY after the real click — a failing
      // post-click wait STILL runs the finally restoration. The wait itself
      // is UNCHANGED: the toggle landed (not pressed AND the screen root no
      // longer list-view) AND the canvas is actually visible with a
      // non-zero laid-out rect (the real frame the app composites next).
      // Bounded, fail-closed — never faked.
      closedForCapture = true;
      // Wait the REAL graph contribution:
      await page.waitForFunction(
        ({ btnSel, canvas }) => {
          const b = document.querySelector(btnSel);
          if (b && b.getAttribute("aria-pressed") === "true") return false;
          const root = document.querySelector(".darkforest-screen.m6");
          if (root && root.getAttribute("data-list-view") === "true") return false;
          const c = document.querySelector(canvas);
          if (!c) return false;
          const r = c.getBoundingClientRect();
          const vis = getComputedStyle(c).visibility;
          return r.width > 0 && r.height > 0 && vis !== "hidden" && vis !== "none";
        },
        { btnSel: LIST_VIEW_SELECTOR, canvas: canvasSel },
        { timeout: listToggleTimeoutMs });
    }
    await page.waitForTimeout(400); // one animation frame + compositing
    const shot = await page.locator(canvasSel).screenshot();
    const info = decodePng(shot);
    if (info.distinct < minDistinct) {
      throw new Error(`rendered canvas is blank: only ${info.distinct} distinct color(s) ` +
        `in ${info.width}x${info.height} (top: ${JSON.stringify(info.top)})`);
    }
    result = {
      ...info, contextActive: true, canvas: canvasSel,
      listMode: {
        wasShown: listShown, closedForCapture,
        selectedBefore,
        restore: closedForCapture ? "pending" : "untouched",
      },
    };
  } finally {
    // Restore the user's mode on EVERY outcome (pass or fail): the List
    // back open through the SAME real control, bounded. The toggle is
    // roving-focus only — the selection must be IDENTICAL before/after;
    // a drift is a real product failure and fails closed (never swallowed).
    if (closedForCapture) {
      try {
        // Review defect 2: do NOT blindly invert — probe the current state
        // and drive the SAME real control to the user's mode (open). A
        // failed close-wait may leave the List STILL OPEN; clicking blind
        // would close it instead of restoring.
        const pressedNow = await page.evaluate((btnSel) =>
          document.querySelector(btnSel)?.getAttribute("aria-pressed") ?? null,
          LIST_VIEW_SELECTOR);
        if (pressedNow !== "true") {
          await page.locator(LIST_VIEW_SELECTOR).click();
        }
        await page.waitForFunction(
          (sel) => document.querySelector(sel)?.getAttribute("aria-pressed") === "true",
          LIST_VIEW_SELECTOR, { timeout: listToggleTimeoutMs });
        const selectedAfter = await readSelection();
        if (result) {
          result.listMode.restore = "ok";
          result.listMode.selectedAfter = selectedAfter;
          // Selection identity re-compared with the SAME rules: progressive
          // = full sorted id arrays; legacy = the single data-node value.
          const sameSelection = progressive
            ? JSON.stringify(selectedAfter) === JSON.stringify(selectedBefore)
            : selectedAfter === selectedBefore;
          if (!sameSelection) {
            throw new Error(`list toggle changed the selection: ` +
              `${JSON.stringify(selectedBefore)} -> ${JSON.stringify(selectedAfter)}`);
          }
        }
      } catch (err) {
        const note = String(err?.message ?? err).slice(0, 160);
        if (result) {
          // Pixels passed but the user's mode could not be restored (or the
          // selection drifted): fail closed with the honest reason.
          result.listMode.restore = `FAILED: ${note}`;
          throw new Error(`webglCardCheck could not restore the user's List mode: ${note}`);
        }
        // The pixel check already failed (result never set): the restore
        // attempt still ran; the original error stands unmasked.
      }
    }
  }
  return result;
}

/**
 * Bounded polling wait for an async UI condition. `diagnostics` (optional async)
 * is sampled on timeout and appended to the error, so a hung condition carries
 * its own state snapshot into the run evidence (no weakening — diagnostics only).
 */
export async function waitUntil(fn, description, { timeoutMs = 15000, pollMs = 150, diagnostics = null } = {}) {
  const deadline = Date.now() + timeoutMs;
  let lastError = null;
  for (;;) {
    try {
      const value = await fn();
      if (value !== false && value !== null && value !== undefined) return value;
    } catch (err) {
      lastError = err;
    }
    if (Date.now() > deadline) {
      let diag = "";
      if (diagnostics) {
        try { diag = `; diagnostics: ${JSON.stringify(await diagnostics())}`; } catch (e) { diag = `; diagnostics failed: ${e}`; }
      }
      throw new Error(`waitUntil timed out: ${description}${lastError ? ` (last error: ${lastError})` : ""}${diag}`);
    }
    await new Promise((r) => setTimeout(r, pollMs));
  }
}

export async function closeContexts(contexts) {
  for (const context of contexts) {
    try { await context.close(); } catch { /* already gone */ }
  }
}
