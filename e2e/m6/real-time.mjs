// REAL-time timezone acceptance (worker H REAL-4/5). Invoked by A ONLY after all
// ten real pairs pass: `checkRealTime({ browser, server, actor, fixture, outDir })`
// -> `{ ok, assertions:[{name,ok,detail}] }` (throws on a setup defect). ONE new
// context, REAL guarded server, actor 'ana', frozen Honolulu clock, health watched
// BEFORE goto, selection via a STABLE real GL hit. EXPECTED values computed from
// PRODUCER inputs (perNode.born/.runSeconds + latest `outcome` t), NEVER stock seed;
// Hawaii has no DST => fixed GMT-10. PNG only after health; json `wx`; ctx closed.
import fs from "node:fs";
import path from "node:path";
import { freezeClock, waitForStableHit, settleScreenshot } from "./capture.mjs";
import { watchHealth, requireHealthy } from "./connection-gate.mjs";
import { loginCookie } from "../harness/browser.mjs";

const LOOPBACK_ORIGIN = /^http:\/\/127\.0\.0\.1:\d+$/;
const TZ = "Pacific/Honolulu";
const OFFSET_MS = -10 * 3600 * 1000; // GMT-10 year-round (Hawaii observes no DST)
const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
const pad2 = (v) => (v < 10 ? `0${v}` : `${v}`);
const pad3 = (v) => (v < 10 ? `00${v}` : v < 100 ? `0${v}` : `${v}`);
// Honolulu-local fields via a fixed shift + getUTC* getters (mirrors M6Time's
// local-calendar grouping without trusting the page's own formatter).
const hst = (millis) => new Date(millis + OFFSET_MS);
const dayTimeWire = (m) => { const d = hst(m); const h = d.getUTCHours();
  return `${MONTHS[d.getUTCMonth()]} ${d.getUTCDate()}, ${d.getUTCFullYear()}, ${h % 12 === 0 ? 12 : h % 12}:${pad2(d.getUTCMinutes())}:${pad2(d.getUTCSeconds())} ${h < 12 ? "AM" : "PM"}`; };
const clock = (m) => { const d = hst(m);
  return `${pad2(d.getUTCHours())}:${pad2(d.getUTCMinutes())}:${pad2(d.getUTCSeconds())}.${pad3(d.getUTCMilliseconds())}`; };
const dayLabel = (m) => { const d = hst(m);
  return `${MONTHS[d.getUTCMonth()]} ${d.getUTCDate()}, ${d.getUTCFullYear()}, GMT-10`; };
const durationHuman = (sec) => { const s = Math.max(0, Math.floor(sec));
  return s < 60 ? `${s} s` : s < 3600 ? `${Math.floor(s / 60)} min ${s % 60} s` : `${Math.floor(s / 3600)} h ${Math.floor((s % 3600) / 60)} min`; };
const noFiveDigitRun = (s) => typeof s === "string" && !/\d{5,}/.test(s);

export async function checkRealTime({ browser, server, actor, fixture, outDir }) {
  if (!server?.origin || !browser || !actor || !fixture || !outDir)
    throw new Error("real-time: requires { browser, server, actor, fixture, outDir }");
  if (!Number.isFinite(fixture.frozenNowSeconds))
    throw new Error("real-time: fixture.frozenNowSeconds must be finite");
  if (!LOOPBACK_ORIGIN.test(server.origin))
    throw new Error(`real-time: server.origin must be exactly http://127.0.0.1:<port> (refusing: ${String(server.origin).slice(0, 80)})`);
  const selectedId = fixture.selectedId;
  if (typeof selectedId !== "string" || !selectedId)
    throw new Error("real-time: fixture.selectedId must be a non-empty string");
  // Strict evidence-dir validation (mirrors real-pairs validateOutDir): EXISTING
  // private 0700 dir under <repoRoot>/target/verification, NO symlink (realpath===dir).
  const dir = path.resolve(outDir);
  const repoRoot = path.resolve(import.meta.dirname, "..", "..");
  const verificationRoot = path.join(repoRoot, "target", "verification");
  if (!dir.startsWith(verificationRoot + path.sep))
    throw new Error(`real-time: outDir must live under target/verification: ${dir}`);
  const st = fs.lstatSync(dir); // throws if the A-created dir is absent; never follows symlinks
  if (st.isSymbolicLink()) throw new Error(`real-time: outDir is a symlink — refusing: ${dir}`);
  if (!st.isDirectory()) throw new Error(`real-time: outDir is not a directory: ${dir}`);
  if ((st.mode & 0o777) !== 0o700)
    throw new Error(`real-time: outDir must be private 0700 (got ${(st.mode & 0o777).toString(8)}): ${dir}`);
  if (fs.realpathSync(dir) !== dir)
    throw new Error(`real-time: outDir path resolves through a symlink — refusing: ${dir}`);
  const per = fixture.expected?.perNode?.[selectedId];
  if (!per || !Number.isFinite(per.born) || !Number.isFinite(per.runSeconds))
    throw new Error(`real-time: fixture.expected.perNode[${selectedId}] missing born/runSeconds`);
  const outcomeEvents = (fixture.events ?? []).filter((e) => e?.node === selectedId && e?.kind === "outcome");
  if (outcomeEvents.length === 0) throw new Error(`real-time: no producer outcome event for ${selectedId}`);
  const latestOutcome = outcomeEvents.reduce((a, b) => (b.t > a.t ? b : a));
  if (!Number.isFinite(latestOutcome.t)) throw new Error("real-time: latest outcome event t is not finite");

  // EXPECTED values — computed from the PRODUCER inputs, never stock seed.
  const bornMillis = per.born * 1000;
  const outcomeMillis = latestOutcome.t * 1000;
  const expFirst = dayTimeWire(bornMillis);
  const expClock = clock(outcomeMillis);
  const expFull = `${dayLabel(outcomeMillis)} ${expClock}`;
  const expDay = dayLabel(outcomeMillis);
  const expRun = durationHuman(per.runSeconds);
  const expYear = String(hst(bornMillis).getUTCFullYear());

  const assertions = [];
  const record = (name, ok, detail) => assertions.push({ name, ok: !!ok, detail: String(detail ?? "") });
  let context = null;
  let result;
  try {
    context = await browser.newContext({
      viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1,
      timezoneId: TZ, locale: "en-US",
    });
    const blocked = [];
    await context.route("**/*", (route) => {
      let origin = null; try { origin = new URL(route.request().url()).origin; } catch { /* malformed */ }
      if (origin === server.origin) { route.continue(); return; }
      if (blocked.length < 200) blocked.push(route.request().url().slice(0, 160));
      route.abort();
    });
    const cookie = await loginCookie(server, actor); // { name, value } — measured
    await context.addCookies([{ name: cookie.name, value: cookie.value, domain: "127.0.0.1",
      path: "/dark-forest/", httpOnly: true, sameSite: "Strict", expires: -1 }]);
    const page = await context.newPage();
    await freezeClock(page, fixture);
    await watchHealth(page, "rewrite"); // BEFORE goto (fail-closed transport backstop)
    await page.goto(`${server.origin}/dark-forest/`, { waitUntil: "domcontentloaded" });
    await page.waitForSelector("#dark-forest-root .darkforest-screen", { timeout: 20000 });
    await Promise.race([
      page.waitForSelector('[data-connection="connected"]', { timeout: 20000 }),
      page.waitForFunction(() => /refused|badRequest/i.test(
        document.querySelector("[data-connection]")?.textContent ?? ""), null, { timeout: 20000 }),
    ]);
    await requireHealthy(page, "rewrite", "readiness"); // THROWS on an unhealthy connection
    await page.waitForSelector('[data-m2="active"]', { timeout: 20000 });
    await page.waitForFunction(() => document.querySelectorAll("[data-m2-id]").length > 0, null, { timeout: 20000 });
    // Selection via a STABLE real GL hit — the hidden accessible band is never used.
    const stable = await waitForStableHit(page, selectedId, { timeoutMs: 20000 });
    await page.mouse.click(stable.box.x + stable.hit.x + stable.hit.w / 2,
      stable.box.y + stable.hit.y + stable.hit.h / 2);
    await page.waitForFunction((id) => document.querySelector(`[data-m2-id="${id}"]`)?.getAttribute("data-selected") === "true",
      selectedId, { timeout: 10000 });
    await page.waitForFunction(() => document.querySelectorAll("[data-history-row]").length > 0, null, { timeout: 10000 });
    await requireHealthy(page, "rewrite", "post-select"); // RE-CHECK before any screenshot
    const dom = await page.evaluate(() => {
      const timing = {};
      document.querySelectorAll(".m6-run-timing .m6-timing-label").forEach((dt) => {
        const v = dt.nextElementSibling; if (v) timing[dt.textContent.trim()] = v.textContent.trim();
      });
      const outRows = [...document.querySelectorAll('[data-history-row="outcome"]')];
      const first = outRows[0] ?? null; // newest-first DOM order; only 1 outcome here
      const timeEl = first?.querySelector(".history-row-time") ?? null;
      // Governing day separator = nearest PRECEDING .m6-history-day sibling.
      let outcomeDay = null;
      if (first) {
        let n = first.previousElementSibling;
        while (n) {
          if (n.classList?.contains("m6-history-day")) { outcomeDay = n.textContent.trim(); break; }
          n = n.previousElementSibling;
        }
      }
      return { timing, tz: Intl.DateTimeFormat().resolvedOptions().timeZone,
        innerWidth: window.innerWidth, innerHeight: window.innerHeight, dpr: window.devicePixelRatio,
        outcomeCount: outRows.length, outcomeText: timeEl?.textContent?.trim() ?? null,
        outcomeTitle: timeEl?.getAttribute("title") ?? null, outcomeDay };
    });
    record("real-time-honolulu-env", dom.tz === TZ && dom.innerWidth === 1920 && dom.innerHeight === 1080 && dom.dpr === 1,
      `tz=${dom.tz} ${dom.innerWidth}x${dom.innerHeight} dpr=${dom.dpr} locale=en-US — expected ${TZ} 1920x1080 DPR1`);
    record("real-time-first-reported-exact", dom.timing["First reported"] === expFirst,
      `DOM="${dom.timing["First reported"] ?? "(absent)"}" expected="${expFirst}" — producer born=${per.born}s (${bornMillis}ms), ${TZ} day-grouped (UTC ${new Date(bornMillis).toISOString()})`);
    record("real-time-run-seconds", dom.timing["Run time"] === expRun,
      `DOM="${dom.timing["Run time"] ?? "(absent)"}" expected="${expRun}" — producer runSeconds=${per.runSeconds} floored (graph vocabulary)`);
    record("real-time-outcome-clock-exact-ms", dom.outcomeText === expClock,
      `DOM="${dom.outcomeText ?? "(absent)"}" expected="${expClock}" — latest producer outcome t=${latestOutcome.t}s (${outcomeMillis}ms), exact ms, ${TZ}; outcome rows=${dom.outcomeCount}`);
    record("real-time-outcome-day-grouping", dom.outcomeTitle === expFull,
      `DOM title="${dom.outcomeTitle ?? "(absent)"}" expected="${expFull}" — day grouping + GMT-10 + exact ms (UTC ${new Date(outcomeMillis).toISOString()})`);
    record("real-time-outcome-day-separator", dom.outcomeDay === expDay,
      `DOM .m6-history-day="${dom.outcomeDay ?? "(absent)"}" expected="${expDay}" — ACTUAL day-grouping separator governing the latest outcome (GMT-10 local day)`);
    record("real-time-no-external-requests", blocked.length === 0,
      `blocked external requests=${blocked.length} (expected 0 — every request stayed on the exact ${server.origin} loopback origin)`);
    record("real-time-no-five-digit-year",
      noFiveDigitRun(dom.timing["First reported"]) && noFiveDigitRun(dom.outcomeTitle) && noFiveDigitRun(dom.outcomeText)
      && (dom.timing["First reported"] ?? "").includes(expYear),
      `expected 4-digit year=${expYear}; first="${dom.timing["First reported"] ?? "(absent)"}" outcome="${dom.outcomeTitle ?? "(absent)"}" — no 5+ digit run (guards the 58953-style unit bug)`);
    // Diagnostic PNG via settleScreenshot (gates EACH shot; refuses un-gated pages),
    // `wx` write, then EXPLICIT requireHealthy AFTER — an unhealthy conn can never pass.
    const shot = await settleScreenshot(page);
    fs.writeFileSync(path.join(dir, "real-time-diagnostic.png"), shot.buffer, { flag: "wx" });
    await requireHealthy(page, "rewrite", "post-screenshot"); // explicit AFTER-screenshot gate
    const ok = assertions.length > 0 && assertions.every((a) => a.ok);
    result = { ok, assertions };
  } catch (err) {
    result = { ok: false, assertions, error: String(err?.message ?? err) };
  } finally {
    await context?.close().catch(() => {});
    // Exclusive `wx` write — never overwrites prior evidence; a write failure
    // MUST throw (evidence integrity), never be suppressed.
    fs.writeFileSync(path.join(dir, "real-time.json"),
      JSON.stringify(result, null, 2), { flag: "wx" });
  }
  return result;
}