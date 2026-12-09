const assert = require("node:assert/strict");
const fs = require("node:fs/promises");
const path = require("node:path");
const {test} = require("node:test");
const {chromium, staticDir} = require("./browser.cjs");

test("relative dashboard assets resolve inside an arbitrary HTTP mount", async t => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  t.after(() => browser.close());
  const page = await browser.newPage();
  const index = await fs.readFile(path.join(staticDir, "index.html"), "utf8");
  await page.route("https://dashboard.test/**", route => {
    if (route.request().isNavigationRequest()) {
      return route.fulfill({contentType: "text/html", body: index});
    }
    return route.fulfill({status: 204});
  });

  const base = "https://dashboard.test/tools/live";
  const suffix = "?view=history#selected";
  await page.goto(base + suffix, {waitUntil: "commit"});
  await page.waitForURL(base + "/" + suffix);
  assert.equal(await page.locator('link[rel="stylesheet"]').evaluate(link => link.href),
    base + "/style.css");

  await page.goto(base + "/index.html" + suffix);
  assert.equal(page.url(), base + "/index.html" + suffix);
});
