// M8 lane K — [M8-LIVE-READ-ONLY-FOREST] synthetic-only private UI check.
//
// FOREGROUND node child of darkforest.server.M8Browser (never invoked directly).
// Drives the trusted Playwright browser against the loopback private runtime via
// an EPHEMERAL LOOPBACK PROXY (Host/Origin rewritten to the EXACT
// https://forest.invalid authority; the proxy dials nothing but
// 127.0.0.1:<serverPort>); the browser context aborts every request outside the
// proxy origin (canvas.invalid and any external site are never contacted).
//
// CONTRACT (fail closed):
//  - env: M8_AUDIT must be exactly "fixture".
//  - stdin: ONE bounded JSON {serverPort, cookieName:"df_session",
//    cookieValue:<synthetic opaque session token>,
//    ingestToken:<separate ephemeral strong synthetic ingest bearer>,
//    canvasOrigin:"https://canvas.invalid",
//    expected:[{id:<bare uuid>, parent:<bare uuid>|null}, ...]} (nonempty).
//    Neither token is EVER logged, printed, screenshotted, argv-passed, nor
//    injected into the page context (the ingest bearer stays in the Node
//    process and is used ONLY as the Authorization header value).
//  - stdout: EXACTLY ONE JSON line, nothing else (cleanup is awaited BEFORE the
//    emit on EVERY path):
//      success: {"checks":12}         (all twelve checks passed; zoom, parent-nav,
//                                      the deepest own-UUID link and the three
//                                      LIVE incremental-stream checks are
//                                      MANDATORY — no skips, no conditionals)
//      failure: {"stage":"..."}       (FIRST failed id in the fixed order, as a
//                                      base check id or its closed diagnostic
//                                      stage below; "internal" on any missing
//                                      check or infrastructure failure)
//    exit 0 / 1. No raw data, credentials or free text is ever written.
//
// CLOSED CHECK INVENTORY (fixed order; mirrored in M8Browser.scala):
//   m8-readonly-bootstrap  data-readonly="true" + exact data-canvas-origin
//   m8-connected           [data-connection] reads "connected"
//   m8-no-picker           no demo picker surface (.df-demo-picker)
//   m8-no-write-controls   no visible+enabled write/mutation control, before
//                          AND after selection (closed action list)
//   m8-list-nested         M2 fully loaded (bounded REAL keyboard traversal
//                          mounts every expected row), the row set is EXACTLY
//                          the expected ids (no other ids), every aria-level ==
//                          expected depth + 1, row count == expected.length
//   m8-deep-child-link     deepest conversation: REAL row activation lands the
//                          selection AND the anchor href becomes EXACTLY
//                          <canvasOrigin>/conversations/<deep id>; asserted,
//                          NEVER clicked
//   m8-parent-nav          clicking the deep child's parent row moves the
//                          selection to the parent and clears the deep pin
//   m8-live-add            MANDATORY (NODE process only — the ingest token NEVER
//                          enters the page context): a real authenticated
//                          producer batch (activity, parent canvas:<deepId>)
//                          POSTed to /dark-forest/ingest answers 204 and the
//                          new session:<deepDepth> row appears at aria-level
//                          deepDepth+2 while connected — NO PAGE RELOAD
//   m8-leaf-link           MANDATORY: REAL click on the session row; the
//                          selection lands and the nearest link href becomes
//                          EXACTLY <canvasOrigin>/conversations/<deep id>
//                          (NEVER the root, NEVER the session node itself)
//   m8-live-archive        MANDATORY: newer metadata {archived:true} on
//                          canvas:<deepId> (t now+5) => deep AND leaf rows both
//                          disappear with NO visible enabled link to deep;
//                          newer {archived:false} (t now+10) => both restored;
//                          204 on each POST, connected throughout
//   m8-zoom                MANDATORY: back from list to tree, the real slider
//                          is VISIBLE, real keyboard input changes its value
//                          and minimum zoom retains the deep child and live connection
//   m8-unauth-no-fallback  cookie-less: index 401 JSON (never the app, never a
//                          picker fallback) + WS upgrade refuses unauthenticated
//
// CLOSED DIAGNOSTIC STAGES (failure refinements; whitelist mirrored in
// M8Browser.scala — J owns run.py):
//   m8-list-toggle   the list-view toggle never reached aria-pressed=true
//   m8-list-empty    zero rows after the bounded traversal
//   m8-list-missing  at least one expected id never mounted
//   m8-list-level    a mounted row's aria-level != expected depth + 1
//   m8-list-extra    a row id outside the expected set is present
//   m8-link-click    the deep row click / selection never landed
//   m8-link-target   selection landed but the anchor href never became the
//                    EXACT expected own-conversation URL
//   m8-zoom-value    the slider value did not change under REAL keyboard input
//                    or the live connection did not survive
//   m8-add-http      the live-add ingest POST did not answer 204
//   m8-archive-http  an archive/restore ingest POST did not answer 204
//   m8-archive-hide  archived rows/links did not disappear (or a visible
//                    enabled link to the deep node remained)
//   m8-archive-restore unarchived rows did not both come back
//
// page.evaluate runs in a SEPARATE JS realm: every evaluate body is
// self-contained; ALL Node-side constants/selectors are passed as arguments.
// List interaction follows e2e/m7/open-conversation.mjs (ensureListOpen /
// keyboard traversal / REAL click / [data-m2-id][data-selected='true'] probe).
import net from "node:net";
import { randomBytes } from "node:crypto";
import { writeSync } from "node:fs";
import { chromium } from "playwright";

const MAX_STDIN_BYTES = 8 * 1024 * 1024;
const READY_TIMEOUT_MS = 30_000;
const PAGE_TIMEOUT_MS = 30_000;
const CONNECT_TIMEOUT_MS = 10_000;
const FOREST_ORIGIN = "https://forest.invalid";
const CANVAS_ORIGIN = "https://canvas.invalid";
const LIST_VIEW_SELECTOR = 'button[data-action="list-view"]';
const ZOOM_SLIDER_SELECTOR = 'input[data-action="zoom-slider"]';
const WRITE_ACTIONS = Object.freeze([
  "claim", "release", "refresh-selection", "claim-release", "plant-submit",
  "open-plant", "manage-confirm", "manage-review-archive", "manage-review-delete",
]);
const CHECK_IDS = Object.freeze([
  "m8-readonly-bootstrap", "m8-connected", "m8-no-picker", "m8-no-write-controls",
  "m8-list-nested", "m8-deep-child-link", "m8-parent-nav",
  "m8-live-add", "m8-leaf-link", "m8-live-archive",
  "m8-zoom", "m8-unauth-no-fallback",
]);
const DIAGNOSTIC_IDS = Object.freeze([
  "m8-list-toggle", "m8-list-empty", "m8-list-missing", "m8-list-level",
  "m8-list-extra", "m8-link-click", "m8-link-target", "m8-zoom-value",
  "m8-add-http", "m8-archive-http", "m8-archive-hide", "m8-archive-restore",
]);
// Full-height viewport: 80px rows, virtualized band list — 13 synthetic rows
// (1040px) plus toolbar/chrome must ALL fit without scroll clipping.
const VIEWPORT = Object.freeze({ width: 1440, height: 1800 });
const BROWSER_ARGS = [
  "--use-gl=angle", "--use-angle=swiftshader", "--enable-unsafe-swiftshader",
  "--disable-gpu", "--force-color-profile=srgb", "--disable-lcd-text",
];
const BARE_UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

// Module-level handles so EVERY exit path awaits the async cleanup first.
let browser = null;
let proxy = null;

function emit(payload, code) {
  // writeSync guarantees the ONE bounded line is flushed BEFORE exit.
  writeSync(1, `${JSON.stringify(payload)}\n`);
  process.exit(code);
}

function failInternal() {
  emit({ stage: "internal" }, 1);
}

async function cleanup() {
  // browser.close() is ASYNC and MUST complete before the emit on every path.
  if (browser !== null) {
    try {
      await browser.close();
    } catch {
      // best effort only
    }
  }
  if (proxy !== null) {
    try {
      proxy.close();
    } catch {
      // best effort only
    }
  }
}

function readStdin() {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    process.stdin.on("data", (chunk) => {
      total += chunk.length;
      if (total > MAX_STDIN_BYTES) {
        reject(new Error("oversized"));
        process.stdin.destroy();
        return;
      }
      chunks.push(chunk);
    });
    process.stdin.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    process.stdin.on("error", reject);
  });
}

function validatePayload(raw) {
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return null;
  }
  if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) return null;
  const keys = Object.keys(parsed).sort();
  if (keys.join(",") !==
      ["canvasOrigin", "cookieName", "cookieValue", "expected", "ingestToken", "serverPort"]
        .join(",")) {
    return null;
  }
  const { serverPort, cookieName, cookieValue, canvasOrigin, ingestToken, expected } = parsed;
  if (!Number.isInteger(serverPort) || serverPort < 1 || serverPort > 65535) return null;
  if (cookieName !== "df_session") return null;
  if (typeof cookieValue !== "string" || cookieValue.length === 0 ||
      cookieValue.length > 256 || /\s/.test(cookieValue)) return null;
  if (typeof ingestToken !== "string" || ingestToken.length === 0 ||
      ingestToken.length > 256 || /\s/.test(ingestToken)) return null;
  if (canvasOrigin !== CANVAS_ORIGIN) return null;
  if (!Array.isArray(expected) || expected.length === 0) return null;
  const byId = new Map();
  for (const item of expected) {
    if (item === null || typeof item !== "object" || Array.isArray(item)) return null;
    if (Object.keys(item).sort().join(",") !== "id,parent") return null;
    if (typeof item.id !== "string" || !BARE_UUID.test(item.id)) return null;
    if (item.parent !== null && (typeof item.parent !== "string" || !BARE_UUID.test(item.parent))) {
      return null;
    }
    if (byId.has(item.id)) return null;
    byId.set(item.id, item.parent);
  }
  const depths = new Map();
  for (const id of byId.keys()) {
    let current = byId.get(id);
    const seen = new Set();
    let steps = 0;
    while (current !== null) {
      if (!byId.has(current) || seen.has(current) || steps > 64) return null;
      seen.add(current);
      current = byId.get(current);
      steps += 1;
    }
    let depth = 0;
    current = byId.get(id);
    while (current !== null) {
      depth += 1;
      current = byId.get(current);
    }
    if (depth > 40) return null;
    depths.set(id, depth);
  }
  return { serverPort, cookieValue, ingestToken, expected, byId, depths };
}

// ------------------------------------------------------------------ loopback proxy

// EPHEMERAL loopback proxy: raw TCP, request-head rewriting ONLY (first request
// per TCP connection). Host becomes forest.invalid (implicit 443 — port absent
// is the validated gate shape); Origin (when present, incl. WS upgrades) becomes
// EXACTLY https://forest.invalid; forwarded headers are dropped. WebSocket
// upgrades keep their Upgrade/Connection headers and pipe raw; NON-WS requests
// get EVERY Connection header stripped and FORCED "Connection: close" (never a
// WS upgrade). Both directions pipe with backpressure (upstream.pipe /
// client.pipe) after the initial head/rest is forwarded to upstream. No
// external address is ever dialed.
function startProxy(serverPort) {
  return new Promise((resolve, reject) => {
    const server = net.createServer((client) => {
      client.on("error", () => destroy(client));
      let head = Buffer.alloc(0);
      const onData = (chunk) => {
        head = Buffer.concat([head, chunk]);
        const boundary = head.indexOf("\r\n\r\n");
        if (boundary < 0) {
          if (head.length > 65536) {
            client.removeListener("data", onData);
            destroy(client);
          }
          return;
        }
        client.removeListener("data", onData);
        const headText = head.subarray(0, boundary).toString("latin1");
        const rest = head.subarray(boundary + 4);
        client.pause();
        forward(client, headText, rest, serverPort);
      };
      client.on("data", onData);
    });
    server.on("error", reject);
    server.listen(0, "127.0.0.1", () => resolve(server));
  });
}

function destroy(socket) {
  try {
    socket.destroy();
  } catch {
    // best effort only
  }
}

function headerValue(line) {
  const colon = line.indexOf(":");
  if (colon < 0) return null;
  return { name: line.slice(0, colon).toLowerCase(), value: line.slice(colon + 1).trim() };
}

function rewriteHead(headText, isUpgrade) {
  const lines = headText.split("\r\n");
  if (!/^(GET|POST|HEAD|OPTIONS) \/\S* HTTP\/1\.[01]$/.test(lines[0])) return null;
  const out = [lines[0]];
  for (let i = 1; i < lines.length; i += 1) {
    const line = lines[i];
    if (line === "") continue;
    const header = headerValue(line);
    if (header === null) return null;
    if (header.name === "forwarded" || header.name.startsWith("x-forwarded-")) continue;
    if (header.name === "connection") {
      // WS upgrades keep their Connection headers verbatim; non-WS requests
      // STRIP every Connection header and force close below.
      if (isUpgrade) out.push(line);
      continue;
    }
    if (header.name === "host") out.push("Host: forest.invalid");
    else if (header.name === "origin") out.push(`Origin: ${FOREST_ORIGIN}`);
    else out.push(line);
  }
  if (!isUpgrade) out.push("Connection: close");
  return `${out.join("\r\n")}\r\n\r\n`;
}

function forward(client, headText, rest, serverPort) {
  const lines = headText.split("\r\n");
  const isUpgrade = lines.some((line) => {
    const header = headerValue(line);
    return header !== null && header.name === "upgrade" &&
      header.value.toLowerCase() === "websocket";
  });
  const rewritten = rewriteHead(headText, isUpgrade);
  if (rewritten === null) {
    destroy(client);
    return;
  }
  const upstream = net.connect(serverPort, "127.0.0.1");
  let closed = false;
  const closeAll = () => {
    if (closed) return;
    closed = true;
    destroy(client);
    destroy(upstream);
  };
  upstream.on("error", closeAll);
  client.on("error", closeAll);
  upstream.on("close", closeAll);
  client.on("close", closeAll);
  upstream.once("connect", () => {
    upstream.write(Buffer.concat([Buffer.from(rewritten, "latin1"), rest]), () => {
      // Backpressured bidirectional pipes.
      upstream.pipe(client);
      client.pipe(upstream);
    });
  });
}

// ------------------------------------------------------------------ checks

async function waitForReady(proxyOrigin) {
  // /dark-forest/ready is the documented PUBLIC health exception (no origin
  // gate); it discloses only a closed status. Poll until 200 or fail closed.
  const deadline = Date.now() + READY_TIMEOUT_MS;
  for (;;) {
    try {
      const res = await fetch(`${proxyOrigin}/dark-forest/ready`);
      if (res.status === 200) return;
    } catch {
      // keep polling
    }
    if (Date.now() > deadline) throw new Error("ready timeout");
    await new Promise((r) => setTimeout(r, 500));
  }
}

// Node-side row selectors (NEVER referenced inside an evaluate realm).
function rowSelectors(id) {
  return [
    `[data-m2-id="canvas:${id}"]`,
    `[data-node="${id}"]`,
    `[data-node="canvas:${id}"]`,
  ];
}

// SELF-CONTAINED evaluate body: every selector/constant is inlined or passed in.
// `raw` is the verbatim data-m2-id (canvas:<uuid> or session:<slug>); `uuid`
// is the extracted bare conversation uuid (or null).
async function collectAllRows(page) {
  return page.evaluate(() => {
    const bare = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
    const out = [];
    for (const element of document.querySelectorAll("[data-m2-id]")) {
      const raw = element.getAttribute("data-m2-id") ?? "";
      let uuid = null;
      if (raw.startsWith("canvas:")) {
        const candidate = raw.slice(7);
        if (bare.test(candidate)) uuid = candidate;
      } else if (bare.test(raw)) {
        uuid = raw;
      }
      out.push({ raw, uuid, level: element.getAttribute("aria-level") });
    }
    return out;
  });
}

// e2e/m7/open-conversation.mjs discipline: focus the first row, then bounded
// REAL ArrowDown traversal mounts further rows of the virtualized band list
// (focus moves never change selection). Matches VERBATIM data-m2-id values.
// Returns true once EVERY raw id is mounted.
async function traverseUntilMounted(page, rawIds, steps = 30) {
  const first = page.locator("[data-m2-id]").first();
  await first.waitFor({ state: "attached", timeout: 12000 });
  await first.focus();
  for (let step = 0; step <= steps; step += 1) {
    const mounted = new Set((await collectAllRows(page)).map((row) => row.raw));
    if (rawIds.every((id) => mounted.has(id))) return true;
    if (step === steps) return false;
    await page.keyboard.press("ArrowDown");
    await new Promise((r) => setTimeout(r, 120));
  }
  return false;
}

// Bounded wait: EVERY listed raw row id is present in the mounted list.
async function waitForRowsPresent(page, rawIds) {
  const deadline = Date.now() + PAGE_TIMEOUT_MS;
  for (;;) {
    const present = new Set((await collectAllRows(page)).map((row) => row.raw));
    if (rawIds.every((id) => present.has(id))) return true;
    if (Date.now() > deadline) return false;
    await new Promise((r) => setTimeout(r, 250));
  }
}

// Bounded wait: NONE of the listed raw row ids is mounted anymore, AND at
// least 12 OTHER expected rows are simultaneously present (an empty or
// clipped virtualized list is NEVER mistaken for "gone"), AND the live
// connection survives the archive window.
async function waitForRowsGone(page, goneRawIds, otherExpectedRawIds) {
  const deadline = Date.now() + PAGE_TIMEOUT_MS;
  for (;;) {
    const rows = await collectAllRows(page);
    const present = new Set(rows.map((row) => row.raw));
    const others = otherExpectedRawIds.filter((id) => present.has(id)).length;
    if (goneRawIds.every((id) => !present.has(id)) && others >= 12) {
      const connected = await page.evaluate(
        () => document.querySelector("[data-connection]")?.getAttribute("data-connection"));
      if (connected === "connected") return true;
    }
    if (Date.now() > deadline) return false;
    await new Promise((r) => setTimeout(r, 250));
  }
}

// NODE process ONLY (never the page): authenticated producer ingest through
// the loopback proxy. NO cookie (node fetch has no cookie jar), redirects NEVER
// followed, application/json + Authorization bearer. The token is passed as an
// argument and NEVER written into any page context, log or output.
async function ingestPost(proxyOrigin, token, events) {
  const res = await fetch(`${proxyOrigin}/dark-forest/ingest`, {
    method: "POST",
    redirect: "manual",
    headers: {
      "content-type": "application/json",
      authorization: `Bearer ${token}`,
    },
    body: JSON.stringify(events),
  });
  // Drain the (empty on 204) body so the forced-close connection ends cleanly.
  await res.arrayBuffer();
  return res.status;
}

// e2e/m7/open-conversation.mjs selectedRowId probe (raw data-m2-id of the
// single selected row, or null).
async function selectedRowNodeId(page) {
  return page.evaluate(() => {
    const el = document.querySelector("[data-m2-id][data-selected='true']");
    return el ? el.getAttribute("data-m2-id") : null;
  });
}

// REAL row activation: focus the row, REAL click, then the EXACT selection
// lands on [data-m2-id][data-selected='true'].
async function activateRow(page, id) {
  const selector = `[data-m2-id="canvas:${id}"]`;
  const row = page.locator(selector).first();
  if ((await row.count()) === 0) return false;
  await row.focus();
  await row.click({ timeout: CONNECT_TIMEOUT_MS });
  await page.waitForFunction(
    (target) => {
      const el = document.querySelector("[data-m2-id][data-selected='true']");
      return !!el && el.getAttribute("data-m2-id") === target;
    },
    `canvas:${id}`,
    { timeout: CONNECT_TIMEOUT_MS },
  );
  return true;
}

async function countVisibleWriteControls(page) {
  return page.evaluate((actions) => {
    let violations = 0;
    for (const action of actions) {
      for (const element of document.querySelectorAll(`[data-action="${action}"]`)) {
        const rect = element.getBoundingClientRect();
        const visible = rect.width > 0 && rect.height > 0 &&
          element.getAttribute("hidden") === null;
        if (visible && !element.disabled) violations += 1;
      }
    }
    return violations;
  }, WRITE_ACTIONS);
}

async function unauthChecks(proxyOrigin) {
  // (a) cookie-less index: 401 JSON, never the app, never a picker fallback.
  let indexOk = false;
  try {
    const res = await fetch(`${proxyOrigin}/dark-forest/`, { redirect: "manual" });
    if (res.status === 401) {
      const body = await res.text();
      const contentType = res.headers.get("content-type") ?? "";
      indexOk = contentType.includes("json") || !body.trimStart().startsWith("<");
    }
  } catch {
    indexOk = false;
  }
  // (b) cookie-less WS upgrade: 101 + unauthenticated refusal, no welcome.
  let wsOk = false;
  try {
    wsOk = await unauthWebSocket(proxyOrigin);
  } catch {
    wsOk = false;
  }
  return indexOk && wsOk;
}

function unauthWebSocket(proxyOrigin) {
  return new Promise((resolve) => {
    const url = new URL(proxyOrigin);
    const key = randomBytes(16).toString("base64");
    const request = [
      "GET /dark-forest/stream HTTP/1.1",
      `Host: 127.0.0.1:${url.port}`,
      "Upgrade: websocket",
      "Connection: Upgrade",
      `Sec-WebSocket-Key: ${key}`,
      "Sec-WebSocket-Version: 13",
      `Origin: ${proxyOrigin}`,
      "\r\n",
    ].join("\r\n");
    const socket = net.connect(Number(url.port), "127.0.0.1");
    let buffer = Buffer.alloc(0);
    let settled = false;
    const finish = (value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      destroy(socket);
      resolve(value);
    };
    const timer = setTimeout(() => finish(false), CONNECT_TIMEOUT_MS);
    socket.on("error", () => finish(false));
    socket.on("close", () => finish(false));
    socket.on("data", (chunk) => {
      buffer = Buffer.concat([buffer, chunk]);
      const boundary = buffer.indexOf("\r\n\r\n");
      if (boundary < 0) {
        if (buffer.length > 65536) finish(false);
        return;
      }
      const head = buffer.subarray(0, boundary).toString("latin1");
      if (!head.split("\r\n")[0].startsWith("HTTP/1.1 101")) {
        finish(false);
        return;
      }
      const frame = parseFrame(buffer.subarray(boundary + 4));
      if (frame === null) return; // wait for more bytes
      finish(frame.opcode === 1 && frame.payload.includes("unauthenticated") &&
        !frame.payload.includes("welcome"));
    });
    socket.once("connect", () => socket.write(request));
  });
}

function parseFrame(buf) {
  if (buf.length < 2) return null;
  const opcode = buf[0] & 0x0f;
  if ((buf[1] & 0x80) !== 0) return null; // server frames are never masked
  let length = buf[1] & 0x7f;
  let offset = 2;
  if (length === 126) {
    if (buf.length < 4) return null;
    length = buf.readUInt16BE(2);
    offset = 4;
  } else if (length === 127) {
    if (buf.length < 10) return null;
    if (buf.readUInt32BE(2) !== 0) return null;
    length = Number(buf.readBigUInt64BE(2));
    offset = 10;
  }
  if (length > 4096) return null;
  if (buf.length < offset + length) return null;
  return { opcode, payload: buf.subarray(offset, offset + length).toString("utf8") };
}

// ------------------------------------------------------------------ main

async function main() {
  if (process.env.M8_AUDIT !== "fixture") {
    process.stderr.write("m8-browser: env\n");
    process.exit(1);
  }
  const raw = await readStdin();
  const payload = validatePayload(raw);
  if (payload === null) failInternal();
  const { serverPort, cookieValue, ingestToken, expected, depths } = payload;

  proxy = await startProxy(serverPort);
  const proxyOrigin = `http://127.0.0.1:${proxy.address().port}`;

  let writeViolationsBefore = 0;
  let writeViolationsAfter = 0;
  const checks = new Map(); // check id -> ok
  const diagnostics = new Map(); // check id -> closed diagnostic stage
  const record = (id, ok, diagnostic) => {
    checks.set(id, ok);
    if (!ok) diagnostics.set(id, diagnostic ?? id);
  };

  try {
    await waitForReady(proxyOrigin);
    browser = await chromium.launch({ headless: true, args: BROWSER_ARGS });
    const context = await browser.newContext({
      viewport: VIEWPORT,
      deviceScaleFactor: 1,
      reducedMotion: "reduce",
    });
    // ISOLATION: every request outside the proxy origin is aborted.
    await context.route("**/*", (route) => {
      const url = route.request().url();
      if (url.startsWith(`${proxyOrigin}/`)) route.continue();
      else route.abort();
    });
    await context.addCookies([{
      name: "df_session",
      value: cookieValue,
      domain: "127.0.0.1",
      path: "/dark-forest/",
      httpOnly: false,
      sameSite: "Strict",
      secure: false,
      expires: -1,
    }]);

    const page = await context.newPage();
    await page.goto(`${proxyOrigin}/dark-forest/`, {
      waitUntil: "domcontentloaded",
      timeout: PAGE_TIMEOUT_MS,
    });

    // m8-connected
    try {
      await page.waitForSelector("#dark-forest-root .darkforest-screen", { timeout: PAGE_TIMEOUT_MS });
      await page.waitForSelector('[data-connection="connected"]', { timeout: PAGE_TIMEOUT_MS });
      record("m8-connected", true);
    } catch {
      record("m8-connected", false);
    }

    // m8-readonly-bootstrap
    try {
      const bootstrap = await page.evaluate(() => {
        const root = document.getElementById("dark-forest-root");
        if (!root) return { readonly: false, origin: false };
        return {
          readonly: root.getAttribute("data-readonly") === "true",
          origin: root.getAttribute("data-canvas-origin") === "https://canvas.invalid",
        };
      });
      record("m8-readonly-bootstrap", bootstrap.readonly && bootstrap.origin);
    } catch {
      record("m8-readonly-bootstrap", false);
    }

    // m8-no-picker
    try {
      const pickerCount = await page.evaluate(
        () => document.querySelectorAll(".df-demo-picker").length);
      record("m8-no-picker", pickerCount === 0);
    } catch {
      record("m8-no-picker", false);
    }

    // write-control violations BEFORE any selection
    try {
      writeViolationsBefore = await countVisibleWriteControls(page);
    } catch {
      writeViolationsBefore = 1;
    }

    // m8-list-nested (e2e/m7/open-conversation.mjs REAL toolbar discipline:
    // list OPEN via the toggle, bounded REAL keyboard traversal mounts every
    // expected row of the virtualized band list, then the EXACT full set is
    // verified — no other ids allowed, levels exact, count == expected.length)
    let listOpen = false;
    try {
      const button = page.locator(LIST_VIEW_SELECTOR);
      await button.waitFor({ state: "visible", timeout: CONNECT_TIMEOUT_MS });
      if ((await button.getAttribute("aria-pressed")) !== "true") {
        await button.click({ timeout: CONNECT_TIMEOUT_MS });
      }
      await page.waitForFunction(
        (sel) => document.querySelector(sel)?.getAttribute("aria-pressed") === "true",
        LIST_VIEW_SELECTOR,
        { timeout: CONNECT_TIMEOUT_MS },
      );
      listOpen = true;
      const allRawIds = expected.map((item) => `canvas:${item.id}`);
      const mounted = await traverseUntilMounted(page, allRawIds);
      const rows = await collectAllRows(page);
      if (!mounted || rows.length === 0) {
        record("m8-list-nested", false, rows.length === 0 ? "m8-list-empty" : "m8-list-missing");
      } else {
        const expectedRaw = new Set(allRawIds);
        const found = new Set(rows.map((row) => row.uuid).filter((uuid) => uuid !== null));
        const missing = expected.filter((item) => !found.has(item.id));
        const extra = rows.some((row) => row.uuid === null || !expectedRaw.has(row.raw));
        const levelMismatch = rows.some((row) =>
          row.uuid !== null && row.level !== String(depths.get(row.uuid) + 1));
        if (missing.length > 0) record("m8-list-nested", false, "m8-list-missing");
        else if (levelMismatch) record("m8-list-nested", false, "m8-list-level");
        else if (extra) record("m8-list-nested", false, "m8-list-extra");
        else record("m8-list-nested", rows.length === expected.length);
      }
    } catch {
      record("m8-list-nested", false, listOpen ? "m8-list-missing" : "m8-list-toggle");
    }

    // m8-deep-child-link (deepest conversation's OWN link: REAL row activation
    // must reach the inspector AND the anchor href must become EXACTLY
    // <canvasOrigin>/conversations/<deep id>; asserted, NEVER clicked)
    let deepId = null;
    try {
      let best = null;
      for (const item of expected) {
        const depth = depths.get(item.id);
        if (best === null || depth > depths.get(best.id) ||
            (depth === depths.get(best.id) && item.id < best.id)) {
          best = item;
        }
      }
      if (best !== null && best.parent !== null) {
        deepId = best.id;
        const activated = await activateRow(page, deepId);
        if (!activated) {
          record("m8-deep-child-link", false, "m8-link-click");
        } else {
          // Selection landed — now the inspector anchor must expose the EXACT
          // own-conversation href (selectors/href are ARGUMENTS: evaluate realm).
          const target = `${CANVAS_ORIGIN}/conversations/${deepId}`;
          try {
            await page.waitForFunction(
              (href) => {
                const anchor = document.querySelector('a[data-action="open-conversation"]');
                return !!anchor && anchor.getAttribute("href") === href;
              },
              target,
              { timeout: CONNECT_TIMEOUT_MS },
            );
            record("m8-deep-child-link", true);
          } catch {
            record("m8-deep-child-link", false, "m8-link-target");
          }
        }
      } else {
        record("m8-deep-child-link", false, "m8-link-click");
      }
    } catch {
      record("m8-deep-child-link", false, "m8-link-click");
    }

    // m8-parent-nav (MANDATORY: REAL activation moves the selection to the
    // parent and clears the deep pin)
    try {
      if (deepId === null) throw new Error("no deep child");
      const parent = payload.byId.get(deepId);
      if (parent === null) throw new Error("no parent");
      const activated = await activateRow(page, parent);
      let ok = false;
      if (activated) {
        ok = await page.evaluate(
          (sel) => {
            const el = document.querySelector(sel);
            return !el || el.getAttribute("data-selected") !== "true";
          },
          `[data-m2-id="canvas:${deepId}"]`,
        );
      }
      record("m8-parent-nav", ok);
    } catch {
      record("m8-parent-nav", false);
    }

    // write-control violations AFTER selection
    try {
      writeViolationsAfter = await countVisibleWriteControls(page);
    } catch {
      writeViolationsAfter = 1;
    }
    record("m8-no-write-controls", writeViolationsBefore + writeViolationsAfter === 0);

    // LIVE incremental stream (AFTER parent-nav, BEFORE zoom, list still
    // OPEN). NODE process ONLY: the ingest token is an argument to ingestPost
    // and NEVER enters the page context. A prior failure avoids cascading:
    // the live checks fail with their own closed ids, nothing throws past.
    if (deepId !== null && checks.get("m8-parent-nav") === true) {
      const sessionRaw = "session:m8-leaf";
      const deepRaw = `canvas:${deepId}`;
      const targetHref = `${CANVAS_ORIGIN}/conversations/${deepId}`;
      // (1) m8-live-add: real producer batch => 204 => the session row appears
      // live at aria-level deepDepth+2, connected, NO PAGE RELOAD.
      try {
        let status = 0;
        try {
          status = await ingestPost(proxyOrigin, ingestToken, [{
            id: randomBytes(32).toString("hex"),
            node: sessionRaw,
            kind: "activity",
            t: Date.now() / 1000,
            data: { parent: deepRaw, state: "running", activity: "thinking" },
          }]);
        } catch {
          status = 0;
        }
        if (status !== 204) {
          record("m8-live-add", false, "m8-add-http");
        } else {
          const sessionRow = await waitForRowsPresent(page, [sessionRaw]);
          const rows = await collectAllRows(page);
          const row = rows.find((candidate) => candidate.raw === sessionRaw) ?? null;
          const connected = await page.evaluate(
            () => document.querySelector("[data-connection]")?.getAttribute("data-connection"));
          record("m8-live-add",
            sessionRow && row !== null &&
            row.level === String(depths.get(deepId) + 2) && connected === "connected");
        }
      } catch {
        record("m8-live-add", false);
      }

      // (2) m8-leaf-link: REAL click the session row; selection lands and the
      // NEAREST link is EXACTLY the deep conversation (never root/session).
      if (checks.get("m8-live-add") === true) {
        try {
          const mounted = await traverseUntilMounted(page, [sessionRaw]);
          if (!mounted) throw new Error("session row never mounted");
          const row = page.locator(`[data-m2-id="${sessionRaw}"]`).first();
          await row.focus();
          await row.click({ timeout: CONNECT_TIMEOUT_MS });
          await page.waitForFunction(
            (target) => {
              const el = document.querySelector("[data-m2-id][data-selected='true']");
              return !!el && el.getAttribute("data-m2-id") === target;
            },
            sessionRaw,
            { timeout: CONNECT_TIMEOUT_MS },
          );
          await page.waitForFunction(
            (href) => {
              const anchor = document.querySelector('a[data-action="open-conversation"]');
              return !!anchor && anchor.getAttribute("href") === href;
            },
            targetHref,
            { timeout: CONNECT_TIMEOUT_MS },
          );
          record("m8-leaf-link", true);
        } catch {
          record("m8-leaf-link", false);
        }
      } else {
        record("m8-leaf-link", false);
      }

      // (3) m8-live-archive: newer {archived:true} (t now+5) => deep AND leaf
      // disappear, no visible enabled link to deep; newer {archived:false}
      // (t now+10) => both restored; 204 each; connected throughout.
      try {
        const now = Date.now() / 1000;
        let status = 0;
        try {
          status = await ingestPost(proxyOrigin, ingestToken, [{
            id: randomBytes(32).toString("hex"),
            node: deepRaw,
            kind: "metadata",
            t: now + 5,
            data: { archived: true },
          }]);
        } catch {
          status = 0;
        }
        if (status !== 204) {
          record("m8-live-archive", false, "m8-archive-http");
        } else {
          // The archived-away set plus the EXACT remaining expected rows: at
          // least 12 others must be simultaneously present (virtualization
          // guard) while the connection stays live.
          const otherExpected = expected
            .filter((item) => item.id !== deepId)
            .map((item) => `canvas:${item.id}`);
          const hidden = await waitForRowsGone(page, [deepRaw, sessionRaw], otherExpected);
          const linkVisible = await page.evaluate((href) => {
            for (const anchor of
                document.querySelectorAll('a[data-action="open-conversation"]')) {
              if (anchor.getAttribute("href") !== href) continue;
              const rect = anchor.getBoundingClientRect();
              if (rect.width > 0 && rect.height > 0 &&
                  anchor.getAttribute("hidden") === null) return true;
            }
            return false;
          }, targetHref);
          if (!hidden || linkVisible) {
            record("m8-live-archive", false, "m8-archive-hide");
          } else {
            status = 0;
            try {
              status = await ingestPost(proxyOrigin, ingestToken, [{
                id: randomBytes(32).toString("hex"),
                node: deepRaw,
                kind: "metadata",
                t: now + 10,
                data: { archived: false },
              }]);
            } catch {
              status = 0;
            }
            if (status !== 204) {
              record("m8-live-archive", false, "m8-archive-http");
            } else {
              const restored = await waitForRowsPresent(page, [deepRaw, sessionRaw]);
              const connected = await page.evaluate(
                () => document.querySelector("[data-connection]")?.getAttribute("data-connection"));
              record("m8-live-archive", restored && connected === "connected",
                "m8-archive-restore");
            }
          }
        }
      } catch {
        record("m8-live-archive", false);
      }
    } else {
      // Prior failure: fail the live checks with their own closed ids.
      record("m8-live-add", false);
      record("m8-leaf-link", false);
      record("m8-live-archive", false);
    }

    // m8-zoom (MANDATORY: back from list to tree, slider VISIBLE, real keyboard
    // input CHANGES the value and minimum zoom retains the deep child and live connection)
    try {
      const button = page.locator(LIST_VIEW_SELECTOR);
      if (listOpen && (await button.getAttribute("aria-pressed")) === "true") {
        await button.click({ timeout: CONNECT_TIMEOUT_MS });
        await page.waitForFunction(
          (sel) => document.querySelector(sel)?.getAttribute("aria-pressed") !== "true",
          LIST_VIEW_SELECTOR,
          { timeout: CONNECT_TIMEOUT_MS },
        );
        listOpen = false;
      }
      const slider = page.locator(ZOOM_SLIDER_SELECTOR);
      await slider.waitFor({ state: "visible", timeout: CONNECT_TIMEOUT_MS });
      const before = await slider.inputValue();
      await slider.focus();
      for (let i = 0; i < 5; i += 1) {
        await page.keyboard.press("ArrowRight");
      }
      await new Promise((r) => setTimeout(r, 800));
      const after = await slider.inputValue();
      // The minimum zoom used to fetch only roots. Verify a real nested card
      // is still drawn after the watch settles, not just a changed slider.
      const region = page.locator('[data-region="progressive"]');
      const folds = await region.getAttribute("data-folds");
      await slider.press("Home");
      await page.waitForFunction(({ child, folds }) => {
        const d = document.querySelector('[data-region="progressive"]')?.dataset;
        return d?.phase === "live" && d.stage === "compact" &&
          Math.abs(Number(d.cameraScale) - 0.05) < 0.0001 && d.folds === folds &&
          JSON.parse(window.__dfHits || "[]").some(hit => hit.id === child);
      }, { child: `canvas:${deepId}`, folds }, { timeout: CONNECT_TIMEOUT_MS });
      const connected = await page.evaluate(
        () => document.querySelector("[data-connection]")?.getAttribute("data-connection"));
      record("m8-zoom", before !== after && connected === "connected", "m8-zoom-value");
    } catch {
      record("m8-zoom", false);
    }

    // m8-unauth-no-fallback
    try {
      record("m8-unauth-no-fallback", await unauthChecks(proxyOrigin));
    } catch {
      record("m8-unauth-no-fallback", false);
    }
  } catch {
    await cleanup();
    failInternal();
    return;
  }

  await cleanup();

  // FIRST failed id in the FIXED order (base id or its closed diagnostic);
  // a missing check is an internal failure.
  for (const id of CHECK_IDS) {
    if (checks.get(id) !== true) {
      if (!checks.has(id)) failInternal();
      emit({ stage: diagnostics.get(id) ?? id }, 1);
      return;
    }
  }
  emit({ checks: 12 }, 0);
}

main().catch(async () => {
  await cleanup();
  failInternal();
});