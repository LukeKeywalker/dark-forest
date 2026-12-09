const assert = require("node:assert/strict");
const {test} = require("node:test");
const {chromium, indexUrl} = require("./browser.cjs");

for (const width of [1280, 390]) {
  test(`Selecting runs reuses the forest cards at ${width}px`, async t => {
    const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
    t.after(() => browser.close());
    const page = await browser.newPage({viewport: {width, height: 800}, reducedMotion: "reduce"});
    await page.addInitScript(() => {
      window.EventSource = class {constructor() { window.feed = this; }};
      window.fetch = () => Promise.resolve(Response.json([]));
    });
    await page.goto(indexUrl);
    await page.evaluate(() => feed.onmessage({data: JSON.stringify({
      time: 100, version: 1, nodes: [
        {id: "canvas:review", born: 1, state: "finished", topLevelCanvas: true, conversation: "review",
          assignment: "Re-check the pending changes and reviewer feedback before the next release"},
        {id: "session:child", born: 2, state: "finished", parent: "canvas:review"},
        {id: "canvas:other", born: 3, state: "finished", topLevelCanvas: true, conversation: "other"},
      ],
    })}));
    const review = page.locator('#forest [data-node="canvas:review"]');
    const other = page.locator('#forest [data-node="canvas:other"]');
    const child = page.locator('#forest [data-node="session:child"]');
    const fold = page.locator('#forest [data-fold="canvas:review"]');
    const heading = review.locator(".card-heading");
    assert.match(await heading.locator("title").textContent(), /before the next release$/);
    assert(await heading.evaluate(el => el.firstChild.data.endsWith("…") &&
      el.getComputedTextLength() <= el.parentNode.querySelector(".shell").width.baseVal.value - 24));
    await fold.press("Enter");
    const originalCards = await page.locator("#forest [data-node]").elementHandles();
    assert.equal(originalCards.length, 2);
    await review.press("Enter");
    assert(await review.evaluate(card => card === document.activeElement && card.classList.contains("selected")));
    assert.equal(await review.getAttribute("aria-pressed"), "true");
    assert.equal(await page.locator("#details").getAttribute("data-node"), "canvas:review");
    await other.press("Control+Enter");
    assert.equal(await review.getAttribute("aria-pressed"), "true");
    assert.equal(await other.getAttribute("aria-pressed"), "true");
    assert.equal(await page.locator("#run-title").innerText(), "2 canvases selected");
    await other.press("Enter");
    assert.equal(await review.getAttribute("aria-pressed"), "false");
    assert.equal(await other.getAttribute("aria-pressed"), "true");
    assert.equal(await fold.getAttribute("aria-expanded"), "false");
    for (const card of originalCards) assert(await card.evaluate(el => el.isConnected));

    await fold.press("Enter");
    await page.locator("#run-search").fill("session:child");
    const summary = page.locator("#filter-summary");
    assert.match(await summary.textContent(), /selected run is hidden/);
    await review.press("Enter");
    assert.match(await summary.textContent(), /ancestor is outside/);
    await child.press("Enter");
    assert.doesNotMatch(await summary.textContent(), /selected run is hidden|ancestor is outside/);
    if (width === 390) {
      const expand = page.locator("#expand-inspector");
      await expand.click();
      await expand.click();
      assert.equal(await page.evaluate(() => document.activeElement.dataset.node), "session:child");
      assert.equal(await child.getAttribute("aria-pressed"), "true");
    }
  });
}

test("configured links and read-only actions follow the snapshot", async t => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.addInitScript(() => {
    window.EventSource = class {constructor() { window.feed = this; }};
    window.fetch = async url => {
      if (!url.startsWith("./history")) throw Error("Unexpected request");
      return Response.json([[2, "step", {step: "tool action"}, {
        id: "action", status: "available", source_ref: {scope: "event"},
      }]]);
    };
    window.snapshot = {
      time: 10, version: 1,
      nodes: [{id: "canvas:sample", born: 1, state: "finished", topLevelCanvas: true, conversation: "sample"}],
    };
  });
  await page.goto(indexUrl);
  await page.evaluate(() => feed.onmessage({data: JSON.stringify(snapshot)}));
  await page.locator('#forest [data-node="canvas:sample"]').press("Enter");
  const link = page.getByRole("link", {name: "Open conversation"});
  assert.equal(await link.count(), 0);
  assert.equal(await page.locator("#conversation-actions").isVisible(), false);
  assert.equal(await page.locator("#plant-node").isVisible(), false);
  await page.getByRole("button", {name: /View recorded details/}).click();
  await page.getByRole("heading", {name: "Recorded details"}).waitFor();
  await page.keyboard.press("Escape");
  await page.evaluate(() => feed.onmessage({data: JSON.stringify({
    ...snapshot, canvas_origin: "https://canvas.example.test:9444", capabilities: {management: true}
  })}));
  assert.equal(await link.getAttribute("href"), "https://canvas.example.test:9444/conversations/sample");
  assert.equal(await link.getAttribute("target"), "_blank");
  assert.equal(await page.locator("#conversation-actions").isVisible(), true);
  assert.equal(await page.locator("#plant-node").isVisible(), false);
});
