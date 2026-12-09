const assert = require("node:assert/strict");
const {test} = require("node:test");
const {chromium, indexUrl} = require("./browser.cjs");

function historyFixture() {
  const node = {id: "canvas:sample", born: 1, activity: "idle", state: "finished", assignment: "Check import"};
  const linked = (id, status, scope = "event") => ({id, status, source_ref: {scope}});
  const rows = [
    [80, "activity", {activity: "tool", tool_label: "Terminal", activity_summary: "Run the import checks"}],
    [77, "step", {step: "tool result"}, {...linked("checked", "ready", "helper"), warning_count: 1}],
    [76, "usage", {input: 0, output: 280, read_seconds: 1.5}],
    [75, "step", {step: "tool action"}, linked("missing", "ready")],
    [73, "tool error", {tool_name: "Terminal", tool_reason: "Permission denied.", exit_code: 126}],
    [71, "step", {step: "agent response"}, linked("failed", "failed")],
    ...Array.from({length: 35}, (_, i) => [70-i, "activity", {activity: "reading"}]),
  ];
  let feed, version = 0, offline = false, missing = true;
  window.EventSource = class {constructor() { feed = this; }};
  const update = () => feed.onmessage({data: JSON.stringify({nodes: [node], capabilities: {explanations: true}, version: ++version, time: 1000})});
  window.scenario = {
    update,
    prepend(number) {
      for (let i = 0; i < number; i++) rows.unshift([rows[0][0]+1, "activity", {activity: "tool"}]);
      update();
    },
    setOffline(value) { offline = value; update(); },
    restoreEvidence() { missing = false; },
  };
  window.fetch = async (url, opts = {}) => {
    if (url.startsWith("./history")) return offline ? new Response("", {status: 503}) : Response.json(rows);
    const post = opts.method === "POST";
    const payload = post ? JSON.parse(opts.body) : {};
    const id = post ? payload.event : new URL(url, location.href).searchParams.get("event");
    if (id === "missing" && missing) return new Response("", {status: 404});
    const meta = rows.find(row => row[3]?.id === id)?.[3];
    if (!meta) throw Error("Unexpected event");
    if (id === "failed" && meta.status === "failed") {
      if (!post || payload.retry !== true) throw Error("Expected an explicit retry");
      meta.status = "ready";
    }
    const warnings = id === "checked" ? [{kind: "api_key", location: "input"}] : [];
    return Response.json({status: "ready", report: {summary: "Matched the sample.", input: "Sample input.",
      output: "Sample output.", warnings}});
  };
}

for (const width of [1280, 390]) {
  test("Chronology, filtering, recovery and live return at " + width + "px", async t => {
    const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
    t.after(() => browser.close());
    const page = await browser.newPage({viewport: {width, height: 844}});
    const errors = [];
    page.on("pageerror", error => errors.push(error.message));
    await page.addInitScript(historyFixture);
    await page.goto(indexUrl);
    await page.evaluate(() => scenario.update());
    await page.locator('#forest [data-node="canvas:sample"]').press("Enter");
    await page.getByRole("button", {name: "Go to event history"}).click();
    const log = page.locator("#run-history");
    const modal = page.getByRole("dialog", {name: "Event explanation"});
    const search = log.getByRole("searchbox");
    const filter = log.getByRole("combobox");
    const rows = log.locator("ol > li");
    assert.equal(await log.locator("ol").count(), 1);
    assert.equal(await rows.count(), 25);
    assert.equal(await log.getByText("0 input tokens total", {exact: false}).count(), 0);
    assert.equal(await rows.getByRole("button").count(), 25);
    assert.match(await rows.first().locator("time").innerText(), /^\d{2}:\d{2}:\d{2}/);
    await rows.first().getByRole("button").click();
    await modal.getByText("Run the import checks", {exact: true}).waitFor();
    assert.match(await rows.first().innerText(), /Using Terminal · Run the import checks/);
    await page.keyboard.press("Escape");
    await log.getByRole("button", {name: "Show 15 older events"}).click();
    const readKey = await page.evaluate(() => document.activeElement.dataset.historyKey);
    assert(readKey);
    await page.evaluate(() => scenario.prepend(8));
    await log.getByText("48 events · Newest first", {exact: true}).waitFor();
    assert.equal(await page.evaluate(() => document.activeElement.dataset.historyKey), readKey);
    const times = await rows.locator("time").evaluateAll(els => els.map(el => Date.parse(el.dateTime)));
    assert.deepEqual(times, [...times].sort((a,b) => b-a));
    await page.keyboard.press("/");
    assert(await search.evaluate(el => el === document.activeElement));
    await search.fill("reading");
    await search.press("Escape");
    assert.equal(await search.inputValue(), "");
    await filter.selectOption("issues");
    assert.equal(await rows.count(), 3);
    await log.getByRole("button", {name: /Retry explanation/}).click();
    await modal.getByText("Matched the sample.").waitFor();
    await page.keyboard.press("Escape");
    await filter.selectOption("all");
    await search.fill("no matching entry");
    await log.getByText("No events match this view.").waitFor();
    await log.getByRole("button", {name: "Show all events"}).click();
    assert(await search.evaluate(el => el === document.activeElement));
    await search.fill("Permission denied");
    assert.equal(await rows.count(), 1);
    await page.evaluate(() => scenario.prepend(1));
    await page.waitForTimeout(100);
    assert(await search.evaluate(el => el === document.activeElement));
    await search.fill("");
    await page.evaluate(() => scenario.setOffline(true));
    await log.getByText("Could not refresh event history.", {exact: false}).waitFor();
    assert((await rows.count()) > 0);
    const retry = log.getByRole("button", {name: "Retry history"});
    await retry.press("Enter");
    await page.waitForFunction(() => document.activeElement?.dataset.focus === "history-retry" &&
      document.activeElement.getAttribute("aria-disabled") === "false");
    await page.evaluate(() => scenario.setOffline(false));
    await log.getByText("Could not refresh event history.", {exact: false}).waitFor({state: "detached"});
    await log.locator('[data-focus="explain-missing"]').click();
    await modal.getByText("The linked Canvas event is no longer available.").waitFor();
    await page.keyboard.press("Escape");
    await log.getByRole("button", {name: /Check availability/}).waitFor();
    await page.evaluate(() => scenario.restoreEvidence());
    await log.getByRole("button", {name: /Check availability/}).click();
    await modal.getByText("Matched the sample.").waitFor();
    await page.keyboard.press("Escape");
    await log.locator('[data-focus="explain-checked"]').click();
    await modal.getByText("API key detected in the input.").waitFor();
    assert(await modal.getByText("The explainer reviews the enclosing helper call", {exact: false}).isVisible());
    await page.evaluate(() => scenario.prepend(32));
    await log.locator(".history-count").getByText(/81 events/).waitFor({state: "attached"});
    await page.keyboard.press("Escape");
    await page.waitForFunction(() => document.activeElement?.dataset.focus === "explain-checked");
    assert(await page.evaluate(() => {
      const r = document.activeElement.getBoundingClientRect();
      return r.top >= document.querySelector(".run-header").getBoundingClientRect().bottom && r.bottom <= innerHeight;
    }));
    assert.deepEqual(errors, []);
  });
}
