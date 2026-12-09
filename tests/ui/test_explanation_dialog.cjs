const assert = require("node:assert/strict");
const path = require("node:path");
const { test } = require("node:test");
const {chromium, indexUrl} = require("./browser.cjs");

for (const width of [1280, 390]) {
  test("Explanation dialog and persisted history warning at " + width + "px", async t => {
    const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN });
    t.after(() => browser.close());
    const page = await browser.newPage({ viewport: { width, height: 800 }, hasTouch: width === 390 });
    const errors = [];
    page.on("pageerror", e => errors.push(e.message));
    await page.addInitScript(() => {
      const node = "canvas:sample";
      window.EventSource = class { constructor() { window.feed = this; } };
      window.fetch = async (url, opts) => {
        if (url.startsWith("./history")) return Response.json([
          [10, "step", { step: "tool result" }, { id: "step", source_ref: { scope: "event" },
            status: window.finished ? "ready" : "available", command_risk: !!window.finished, warning_count: window.finished ? 2 : 0 }],
        ]);
        if (url === "./explanation" && opts.method === "POST") {
          const payload = JSON.parse(opts.body);
          if (payload.node !== node || payload.event !== "step") throw Error("wrong event");
          await new Promise(resolve => { window.acceptExplanation = resolve; });
          return Response.json({status: "pending"}, {status: 202});
        }
        if (url === "./explanation-command") {
          window.quoteRequests = (window.quoteRequests || 0) + 1;
          return Response.json({status:"ready", format:"shell", value:"  pwd  \n\tprintf '<b>literal</b>'\n"});
        }
        if (url.startsWith("./explanation?")) {
          window.polls = (window.polls || 0) + 1;
          if (window.polls <= 2) {
            return Response.json({status: "pending"}, {status: 202});
          }
          window.finished = true;
          return Response.json({status: "ready", report: {
            summary: "The import returned three matching records.", input: "A credential and an import request.",
            output: "Three records, including a redacted contact address.",
            command_review: { format:"shell", verdict:"potentially_malicious", reason:"The recorded operation may expose private records." },
            warnings: [{ kind: "api_key", location: "input" }, { kind: "email_address", location: "output" }],
          }});
        }
        throw Error("Unexpected request");
      };
    });
    await page.goto(indexUrl);
    await page.evaluate(() => window.feed.onmessage({ data: JSON.stringify({ version: 1, time: 20, capabilities: {explanations: true},
      nodes: [{ id: "canvas:sample", born: 10, state: "finished", activity: "idle" }] }) }));
    await page.locator('[data-node="canvas:sample"]').click();
    const explain = page.getByRole("button", {name: "Explain event"});
    await explain.locator('svg[aria-hidden="true"]').waitFor();
    assert.equal(await explain.textContent(), "");
    const entry = page.locator('[data-event-id="step"] .history-entry');
    const [time, action, button] = await entry.locator("time, strong, button").evaluateAll(els => els.map(el => {
      const {left, right, top, height} = el.getBoundingClientRect();
      return {left, right, mid: top + height / 2};
    }));
    assert(time.right <= action.left && action.right <= button.left);
    assert(Math.abs(time.mid - action.mid) < 1 && Math.abs(action.mid - button.mid) < 1);
    if (process.env.FOREST_SCREENSHOTS)
      await entry.screenshot({path: path.join(process.env.FOREST_SCREENSHOTS, "history-row-" + width + ".png")});
    await explain.click();
    const modal = page.getByRole("dialog", { name: "Event explanation" });
    const popupSpinner = modal.locator("#explanation-status.explanation-loading");
    const rowSpinner = entry.locator("button.explanation-loading");
    await popupSpinner.waitFor();
    await rowSpinner.waitFor();
    assert.equal(await rowSpinner.locator("svg").count(), 0);
    for (const indicator of [popupSpinner, rowSpinner])
      assert.equal(await indicator.evaluate(el => getComputedStyle(el, "::before").animationName), "explanation-spin");
    await page.emulateMedia({reducedMotion: "reduce"});
    assert.equal(await popupSpinner.evaluate(el => getComputedStyle(el, "::before").animationName), "none");
    await page.evaluate(() => window.acceptExplanation());
    await modal.getByText("The explainer is reviewing", { exact: false }).waitFor();
    if (process.env.FOREST_SCREENSHOTS)
      await modal.screenshot({path: path.join(process.env.FOREST_SCREENSHOTS, "explanation-loading-" + width + ".png")});
    await modal.getByRole("button", {name: "Close"}).click();
    assert(await rowSpinner.isVisible());
    await page.getByRole("button", {name: "View progress"}).click();
    await popupSpinner.filter({hasText: /The explainer is reviewing/}).waitFor();
    const reader = modal.getByRole("region", {name: "Explanation details"});
    assert(await reader.evaluate(el => el === document.activeElement));
    await page.evaluate(() => {
      window.pendingWrites = 0;
      const live = document.querySelector("#explanation-status");
      new MutationObserver(() => {
        if (live.textContent.startsWith("The explainer is reviewing")) window.pendingWrites++;
      }).observe(live, {childList: true, subtree: true});
    });
    await modal.getByText("API key detected in the input.").waitFor();
    assert.equal(await popupSpinner.count(), 0);
    assert.equal(await rowSpinner.count(), 0);
    assert(await entry.locator("button svg").isVisible());
    await modal.getByText("Email address detected in the output.").waitFor();
    for (const name of ["Step summary", "Input", "Output", "Leakage check"])
      assert(await modal.getByRole("heading", { name, exact: true }).isVisible());
    await modal.getByText("Potentially malicious command", {exact:true}).waitFor();
    assert.equal(await page.evaluate(() => window.pendingWrites), 0);
    assert.equal(await page.evaluate(() => window.quoteRequests || 0), 0);
    const leak = modal.getByText("Email address detected in the output.");
    assert(await leak.evaluate(el => el.getBoundingClientRect().bottom <=
      el.closest(".explanation-scroll").getBoundingClientRect().bottom));
    const reveal = modal.getByRole("button", {name:"Reveal original command"});
    assert(await leak.evaluate(el => Boolean(el.compareDocumentPosition(
      el.closest("dialog").querySelector('[aria-controls="command-quote"]')) & Node.DOCUMENT_POSITION_FOLLOWING)));
    await reveal.focus();
    await page.keyboard.press("Enter");
    const quote = modal.locator("blockquote pre code");
    await quote.waitFor();
    assert.equal(await quote.textContent(), "  pwd  \n\tprintf '<b>literal</b>'\n");
    assert.equal(await quote.locator("b").count(), 0);
    assert(await modal.evaluate(e => e.scrollWidth <= e.clientWidth));
    if (process.env.FOREST_SCREENSHOTS)
      await page.screenshot({path: path.join(process.env.FOREST_SCREENSHOTS, "explanation-" + width + ".png")});
    const hide = modal.getByRole("button", {name:"Hide original command"});
    assert(await hide.evaluate(el => el === document.activeElement));
    await hide.press("Enter");
    assert.equal(await quote.textContent(), "");
    assert(await reveal.evaluate(el => el === document.activeElement));
    assert.equal(await reveal.getAttribute("aria-expanded"), "false");
    await page.keyboard.press("Escape");
    await page.getByText("2 leakage warnings").waitFor();
    await page.locator("#run-history").getByText("Potentially malicious command").waitFor();
    const reopen = page.getByRole("button", { name: "View explanation" });
    await page.waitForFunction(() => document.activeElement.dataset.focus === "explain-step");
    await reopen.click();
    await modal.getByText("API key detected in the input.").waitFor();
    await modal.getByRole("button", {name: "Close"}).click();
    assert.deepEqual(errors, []);
  });
}
