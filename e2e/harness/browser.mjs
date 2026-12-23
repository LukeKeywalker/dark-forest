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

export async function launchBrowser() {
  let browser;
  try {
    browser = await chromium.launch({ headless: true, args: BROWSER_ARGS });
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
export async function makeContext(browser, server, actor) {
  const cookie = await loginCookie(server, actor);
  const context = await browser.newContext({
    viewport: { width: 1280, height: 900 },
    deviceScaleFactor: 1,
    reducedMotion: "reduce",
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
  await page.waitForSelector(`[data-node="${TARGET}"]`, { timeout: timeoutMs });
  return page;
}

export async function selectNode(page, nodeId) {
  await page.click(`[data-node="${nodeId}"]`);
  await page.waitForFunction(
    (id) => document.querySelector(`[data-node="${id}"]`)?.getAttribute("data-selected") === "true",
    nodeId, { timeout: 10000 });
}

export async function clickAction(page, action) {
  const button = page.locator(`[data-action="${action}"]`);
  await button.waitFor({ state: "visible", timeout: 10000 });
  const disabled = await button.evaluate((el) => el.disabled);
  if (disabled) throw new Error(`[data-action="${action}"] is disabled when clicked`);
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
  return (await page.locator(".notice").textContent())?.trim() ?? "";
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
 */
export async function webglCardCheck(page, { minDistinct = 2 } = {}) {
  const hasContext = await page.evaluate(() => {
    const c = document.querySelector("canvas.forest-canvas");
    return !!c && !!c.getContext("webgl2");
  });
  if (!hasContext) throw new Error("canvas.forest-canvas has no active WebGL2 context");
  const size = await page.evaluate(() => {
    const c = document.querySelector("canvas.forest-canvas");
    return { width: c.width, height: c.height, clientWidth: c.clientWidth };
  });
  if (size.width <= 300) {
    throw new Error(`drawing buffer was never resized by the scene (width=${size.width}); ` +
      "WebGL2 card scene did not initialize");
  }
  await page.waitForTimeout(400); // one animation frame + compositing
  const shot = await page.locator("canvas.forest-canvas").screenshot();
  const info = decodePng(shot);
  if (info.distinct < minDistinct) {
    throw new Error(`rendered canvas is blank: only ${info.distinct} distinct color(s) ` +
      `in ${info.width}x${info.height} (top: ${JSON.stringify(info.top)})`);
  }
  return { ...info, contextActive: true };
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
