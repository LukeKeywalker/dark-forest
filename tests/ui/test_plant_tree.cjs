const assert = require("node:assert/strict");
const path = require("node:path");
const { test } = require("node:test");
const {chromium, staticDir} = require("./browser.cjs");

test("plant a tree opens a fresh conversation in a saved or new workspace", async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN });
  try {
    for (const create of [false, true]) {
      const page = await browser.newPage({ viewport: { width: create ? 390 : 1280, height: 800 } });
      await page.addInitScript(() => {
        window.EventSource = class {constructor() { window.feed = this; }};
      });
      const calls = [];
      const dashboard = (create ? "http:" : "https:") + "//dashboard.example.test/dark-forest/";
      const canvas = "https://canvas.example.test";
      await page.route(dashboard + "**", async route => {
        const request = route.request();
        const file = request.url().slice(dashboard.length);
        if (file !== "plant") return route.fulfill({path: path.join(staticDir, file || "index.html")});
        assert.equal(request.method(), "POST");
        const payload = request.postDataJSON();
        calls.push(payload);
        const saved = [{name: "Saved", path: "/saved"}];
        if (payload.action === "choices") return route.fulfill({json: {
          workspaces: saved, profiles: [{id:"profile", name:"Chosen"}], active_agent_profile_id: "profile",
        }});
        if (payload.action === "create_workspace")
          return route.fulfill({json: {workspaces: [...saved, {name: "New", path: payload.path}]}});
        assert.equal(payload.action, "create_conversation");
        return route.fulfill({json: {id: "new-chat"}});
      });
      await page.goto(dashboard);
      assert.equal(await page.getByRole("button", {name: "Plant new tree"}).isVisible(), false);
      await page.evaluate(canvas => feed.onmessage({data: JSON.stringify({
        time: 10, version: 1, nodes: [], canvas_origin: canvas, capabilities: {plant: true},
      })}), canvas);
      const node = page.getByRole("button", {name: "Plant new tree"});
      assert.equal(await node.locator(".action-tile .action-label").textContent(), "New");
      assert.equal(await node.locator(".action-tile .action-glyph").textContent(), "🌲");
      const offset = await node.evaluate(button => {
        const range = document.createRange();
        range.selectNodeContents(button.querySelector("span"));
        const plus = range.getBoundingClientRect();
        const icon = button.querySelector(".action-glyph").getBoundingClientRect();
        return (plus.left + plus.right - icon.right - button.getBoundingClientRect().right) / 2;
      });
      assert.ok(Math.abs(offset) < 6, "Plus should center beside the artwork inside the emoji glyph box");
      await node.click();
      assert.equal(await page.locator("#run-title").innerText(), "Plant new tree");
      const spaces = page.getByRole("listbox", {name: "Workspace"});
      const plant = page.getByRole("button", {name: "🌲 Plant!"});
      assert.ok(await plant.isDisabled());
      if (create) {
        await page.getByText("New workspace", {exact:true}).click();
        await page.getByLabel("New workspace folder").fill("/new");
        await page.getByRole("button", {name: "Create workspace"}).click();
        await spaces.locator('option[value="/new"]').waitFor({state:"attached"});
        assert.equal(await spaces.inputValue(), "/new");
      } else {
        await spaces.selectOption("/saved");
      }
      await page.getByLabel("Agent profile").selectOption("profile");
      assert.ok(!calls.some(call => call.action === "create_conversation"));
      await plant.click();
      const launch = page.getByRole("link", {name: "Open conversation ↗"});
      await launch.waitFor();
      assert.equal(await launch.getAttribute("href"), canvas + "/conversations/new-chat");
      assert.equal(await launch.getAttribute("target"), "_blank");
      assert.equal(page.url(), dashboard);
      assert.deepEqual(calls.map(call => call.action),
        create ? ["choices", "create_workspace", "create_conversation"] : ["choices", "create_conversation"]);
      if (create) assert.equal(calls[1].path, "/new");
      const payload = calls.at(-1);
      assert.match(payload.conversation_id, /^[0-9a-f-]{36}$/);
      assert.equal(payload.workspace, create ? "/new" : "/saved");
      assert.equal(payload.profile, "profile");
      assert.equal(page.context().pages().length, 1);
      await page.close();
    }
  } finally { await browser.close(); }
});
