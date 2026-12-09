const assert = require("node:assert/strict");
const { test } = require("node:test");
const {chromium, indexUrl} = require("./browser.cjs");

const now = Date.parse("2026-01-02T12:00:00Z");
function run(id, ageSeconds, parent, state = "finished") {
  return { id, born: now / 1000 - ageSeconds, parent, state, activity: "idle" };
}
const snapshot = {
  time: now / 1000, version: 1, capabilities: {plant: true}, canvas_origin: "https://canvas.example.test",
  nodes: [
    run("canvas:older", 901, undefined, "failed"),
    run("session:recent-activity", 1, "canvas:older"),
    run("canvas:lower", 900, "session:recent-activity"),
    run("session:delegate", 1, "canvas:lower"),
    run("canvas:upper", 300),
    run("canvas:newest", 299),
  ],
};

for (const width of [1280, 390]) {
  test(`Canvas order and start-time filtering at ${width}px`, async t => {
    const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN });
    t.after(() => browser.close());
    const page = await browser.newPage({ viewport: { width, height: 800 }, timezoneId: "UTC" });
    await page.clock.setFixedTime(new Date(now));
    await page.addInitScript(() => {
      window.EventSource = class {
        constructor() { window.feed = this; }
      };
    });
    await page.goto(indexUrl);
    await page.evaluate(s => window.feed.onmessage({ data: JSON.stringify(s) }), snapshot);

    const roots = page.locator('#forest [data-depth="0"]');
    const rootOrder = () => roots.evaluateAll(cards => cards
      .sort((a, b) => a.getBoundingClientRect().top - b.getBoundingClientRect().top)
      .map(card => card.dataset.node));
    const filter = page.locator("#filters");
    const range = page.getByLabel("Canvas start time");
    const done = page.getByRole("button", { name: "Done" });
    const nodes = page.locator("#forest [data-node]");

    assert.deepEqual(await rootOrder(), ["canvas:newest", "canvas:upper", "canvas:older"]);
    const planner = page.locator("#planner-slot");
    const plannerBox = await planner.boundingBox();
    const before = await roots.evaluateAll(cards => cards.map(c => c.getBoundingClientRect().top));
    const first = await page.locator('[data-node="canvas:newest"] .shell').boundingBox();
    const second = await page.locator('[data-node="canvas:upper"] .shell').boundingBox();
    const plannerGap = first.y - (plannerBox.y + plannerBox.height);
    const canvas = await page.locator("#viewport").boundingBox();
    assert.ok(Math.abs(plannerBox.y - canvas.y - plannerGap / 2) < 1, "Top margin should be half the gap below the planner");
    const treeGap = second.y - (first.y + first.height);
    assert.ok(Math.abs(plannerGap - treeGap) < 1, `Planner gap ${plannerGap} should match tree gap ${treeGap}`);
    await page.evaluate(s => window.feed.onmessage({data: JSON.stringify(s)}), {
      ...snapshot, nodes: [...snapshot.nodes, run("canvas:planted", 0)],
    });
    assert.deepEqual(await planner.boundingBox(), plannerBox);
    assert.deepEqual(await rootOrder(), ["canvas:planted", "canvas:newest", "canvas:upper", "canvas:older"]);
    const planted = await page.locator('[data-node="canvas:planted"] .shell').boundingBox();
    assert.ok(Math.abs(planted.x - plannerBox.x) < 3);
    assert.ok(planted.y > plannerBox.y + plannerBox.height);
    const after = await roots.evaluateAll(cards => cards.slice(1).map(c => c.getBoundingClientRect().top));
    assert.ok(after.every((top, index) => top > before[index]));
    await page.evaluate(s => window.feed.onmessage({data: JSON.stringify(s)}), snapshot);
    await filter.click();
    await range.selectOption({ label: "Last 15 minutes" });
    await done.click();
    assert.deepEqual(await rootOrder(), ["canvas:newest", "canvas:upper", "canvas:lower"]);
    assert.equal(await nodes.count(), 4);
    const child = page.locator('[data-node="session:delegate"]');
    assert.equal(await child.getAttribute("data-parent"), "canvas:lower");

    await page.clock.setFixedTime(new Date(now + 1000));
    await child.waitFor({ state: "detached", timeout: 5000 });
    assert.deepEqual(await rootOrder(), ["canvas:newest", "canvas:upper"]);

    await filter.click();
    await range.selectOption({ label: "Custom range" });
    await page.getByLabel("From", { exact: true }).fill("2026-01-02T11:45");
    await page.getByLabel("To", { exact: true }).fill("2026-01-02T11:55");
    await done.click();
    assert.deepEqual(await rootOrder(), ["canvas:upper", "canvas:lower"]);
    assert.equal(await nodes.count(), 3);
    assert.equal(await child.getAttribute("data-parent"), "canvas:lower");
  });
}
