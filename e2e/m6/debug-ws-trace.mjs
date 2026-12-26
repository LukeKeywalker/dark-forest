// M6 diagnostic: wrap the page WebSocket, log EVERY inbound frame type/keys
// and close/reject transitions, to identify frames the real bundle cannot
// decode. Diagnostic tool only — not part of the pass/fail contract.
// Usage: node e2e/m6/debug-ws-trace.mjs [--seed 20261224]
import { chromium } from "playwright";
import { buildFixture } from "./fixture.mjs";
import { startFakeServer } from "./fake-server.mjs";
import { BROWSER_ARGS } from "./capture.mjs";

const seed = Number(process.argv.includes("--seed") ? process.argv[process.argv.indexOf("--seed") + 1] : 20261224);
const fixture = buildFixture({ seed });
const server = await startFakeServer(fixture);
const browser = await chromium.launch({ headless: true, args: BROWSER_ARGS });
const context = await browser.newContext({
  viewport: { width: 1280, height: 800 }, deviceScaleFactor: 1,
  reducedMotion: "reduce", timezoneId: "UTC",
});
const page = await context.newPage();
const events = [];
page.on("console", (m) => events.push({ kind: "console", type: m.type(), text: m.text().slice(0, 300) }));
page.on("pageerror", (e) => events.push({ kind: "pageerror", text: String(e).slice(0, 300) }));
await page.addInitScript(() => {
  window.__wsTrace = [];
  const Native = window.WebSocket;
  window.WebSocket = class extends Native {
    constructor(url, protocols) {
      super(url, protocols);
      window.__wsTrace.push({ ev: "open-attempt", url: String(url) });
      this.addEventListener("message", (e) => {
        let type = "?", keys = [];
        try { const o = JSON.parse(e.data); type = o.type; keys = Object.keys(o); } catch { type = "<unparseable>"; }
        window.__wsTrace.push({ ev: "in", type, keys, bytes: e.data.length });
      });
      this.addEventListener("close", (e) => window.__wsTrace.push({ ev: "close", code: e.code, reason: e.reason }));
      this.addEventListener("error", () => window.__wsTrace.push({ ev: "error" }));
      const nativeSend = this.send.bind(this);
      this.send = (data) => {
        let type = "?";
        try { type = JSON.parse(data).type; } catch { /* ignore */ }
        window.__wsTrace.push({ ev: "out", type });
        return nativeSend(data);
      };
    }
  };
});
await page.clock.setFixedTime(new Date(fixture.frozenNowSeconds * 1000));
await page.goto(`${server.origin}/rewrite/`, { waitUntil: "domcontentloaded" });
await page.waitForSelector('[data-connection="connected"]', { timeout: 20000 }).catch(() => {});
await page.waitForTimeout(4000);
const trace = await page.evaluate(() => window.__wsTrace);
const conn = await page.evaluate(() => document.querySelector("[data-connection]")?.getAttribute("data-connection"));
const notice = await page.evaluate(() => {
  const n = document.querySelector(".notice, .m2-notice");
  return n ? n.textContent?.trim() : null;
});
console.log(JSON.stringify({ conn, notice, trace, events: events.slice(0, 20), serverStats: server.stats }, null, 1));
await browser.close();
await server.close();
