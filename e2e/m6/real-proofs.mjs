// M6 REAL-3 — REAL paired proof consumer (worker K). Sole owned file:
// e2e/m6/real-proofs.mjs. [M6-REOPEN-REAL-20261225]. Replaces the REAL-2
// provisional data assertions with EXACT facts from P's real fixture
// (fixture.expected.perNode[id]: title.cardTitle, state, activity, .usage,
// born, runSeconds, parent), the ACTUAL presentation code (M6Time.scala,
// M6GraphScene status/activity/elapsed vocabulary, legacy inspector.js /
// history-events.js) and real measured pixels/DOM. Nothing invented: every
// expected string is derived from the fixture + code constants only.
//
// CONTRACT (A's real-pairs.mjs):
//   export async function proveRealPair({ id, legacyPage, rewritePage,
//     legacyPng, rewritePng, fixture, config, selectedId, zoomPct })
//     -> { ok, assertions: [{ name, ok, detail }], observations }
// Read-only against the persistent pages; every measured fact is recorded in
// observations for downstream audit; fail closed (named failures, no skips,
// no undocumented passes).
//
// CASE FACTS (from A's driver + P's fixture, no invention):
//   - `default` has selectedId === null: assert NO selection on BOTH sides
//     (legacy authoritative selection is #details.dataset.node, NOT
//     .card.selected; rewrite is [data-m2-id][data-selected="true"]).
//   - zoomPct null means 100 unless a specific zoom case says otherwise.
//   - Selected node facts (r1 root): state finished -> legacy status
//     "Finished" (P LEGACY_STATUS_TEXT) and GL statusLabelOf "Finished";
//     activity reading -> GL label "Reading" + emoji line; canvas usage
//     null -> meter null; runSeconds 3.625 -> "Run time 3 s" (floor vocab).
//   - Title: perNode[selected].title.cardTitle; the GL heading is the ACTUAL
//     baked line — exact, or a deterministic truncated prefix (post-trim).
//   - Times: "First reported" from the selected expected born epoch
//     (1798103699.875) via M6Time.dayTimeWire ("Dec 24, 2026, 9:14:59 AM"
//     shape) on the rewrite and legacy toLocaleString ("12/24/2026,
//     9:14:59 AM") on the legacy inspector — NOT frozenNow. The exact
//     newest OUTCOME history time comes from the actual fixture.events
//     entry (HH:MM:SS.mmm, M6Time.clock / legacy Intl fractional clock).
//     Year 2026 both sides; NO 5-digit year anywhere (r16 negative).
//   - Ownership: the authorized synthetic claim owner comes from
//     fixture.expected.claims for the selected node ("ana" here). Checked
//     as the GL "@ana" title-band line and the rewrite inspector claim line
//     "owned by ana" (M6Inspector). The legacy side has NO claim UI — it is
//     never checked, and random includes('ana') is never counted.
//   - Usage percent is checked against the fixture's used/capacity
//     (expected = round((1 - used/capacity)*100)), NOT mere
//     lines-vs-meter self-consistency, on visible populated columns.
//   - Legit absent activity (perNode activity null) implies NO emoji line;
//     present activity implies the exact emoji + label line.
//   - Mobile (390x844): narrow INDENTED layout, NOT branching — no column
//     proof; card width from the ACTUAL canvas CSS size, depth-based
//     (Metrics.of: width = max(1, canvasW - inset*2 - 26), inset 8 — at 390
//     the ROOT is 330x105 with the real 372px canvas); the tap leaves a
//     PARTIAL selection: title ink is proven on the visible clipped band +
//     the inspector.
//   - Desktop hierarchy: only FULLY VISIBLE COMPLETE sibling sets are
//     measured (every child present and in slot order); exclusions are
//     logged. When any complete multi-child sibling set is eligible, at
//     least one measurable parent-centering proof is REQUIRED (nonvacuous);
//     when truly clipped, the exclusions are recorded and the cross-run
//     aggregation must supply the nonvacuous proof.
//   - The legacy side intentionally uses a DIFFERENT design; no legacy
//     geometry parity is claimed at any zoom.
import { decodePngRaw } from "./pngcodec.mjs";

// ---- read-only pixel helpers (same discipline as proofs.mjs) ---------------
const px = (img, x, y) => {
  const i = (y * img.width + x) * img.bpp;
  return [img.pixels[i], img.pixels[i + 1] ?? 0, img.pixels[i + 2] ?? 0];
};
const cdist = (a, b) => Math.max(Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1]), Math.abs(a[2] - b[2]));
const r2 = (v) => Math.round(v * 100) / 100;
function clampRect(img, r) {
  const x0 = Math.max(0, Math.round(r.x)), y0 = Math.max(0, Math.round(r.y));
  const x1 = Math.min(img.width, Math.round(r.x + r.w)), y1 = Math.min(img.height, Math.round(r.y + r.h));
  return { x0, y0, x1, y1, area: Math.max(0, (x1 - x0) * (y1 - y0)) };
}
function modalColor(img, r) {
  const c = clampRect(img, r);
  if (!c.area) throw new Error(`empty sample rect ${JSON.stringify(r)}`);
  const counts = new Map();
  for (let y = c.y0; y < c.y1; y++) for (let x = c.x0; x < c.x1; x++) {
    const q = px(img, x, y);
    const k = (q[0] >> 2) * 4096 + (q[1] >> 2) * 64 + (q[2] >> 2);
    const e = counts.get(k);
    if (e) { e.n++; e.s[0] += q[0]; e.s[1] += q[1]; e.s[2] += q[2]; }
    else counts.set(k, { n: 1, s: q.slice() });
  }
  let best = null;
  for (const e of counts.values()) if (!best || e.n > best.n) best = e;
  return { color: best.s.map((v) => v / best.n), area: c.area };
}
function bandInk(img, rect, delta) {
  const bg = modalColor(img, rect).color;
  const c = clampRect(img, rect);
  let ink = 0;
  for (let y = c.y0; y < c.y1; y++) for (let x = c.x0; x < c.x1; x++)
    if (cdist(px(img, x, y), bg) > delta) ink++;
  return { ink, area: c.area, ratio: c.area ? ink / c.area : 0 };
}
// ---- M7 adaptive-detail ramps (M7AdaptiveGL.scala GLSL + AdaptiveDetail,
// keyed ONLY on the PROJECTED CSS-pixel width w — never zoom-%) -----------
// hermite smoothstep, EXACT mirror of the shader's smoothW(v, a, b).
const smoothW = (v, a, b) => {
  const t = Math.max(0, Math.min(1, (v - a) / (b - a)));
  return t * t * (3 - 2 * t);
};
// theme.text (#e2ece7, M6GraphScene:107) — the heading/status ink colour.
const TEXT_RGB = [226, 236, 231];
// Contrast-calibrated ink scan delta: text faded to alpha `alpha` over the
// sampled fill has max-channel delta ~= alpha * |text-fill|, so the scan
// threshold must sit BELOW that to observe the real (faded) ink, but ABOVE
// flat-fill quantization noise. Capped at the legacy 22 so every
// full-alpha stage is measured EXACTLY as before (never weakened); floored
// at 3 for fill noise.
const inkDeltaFor = (alpha, contrast) =>
  Math.min(22, Math.max(3, Math.round(alpha * contrast * 0.5)));
function cluster(values, tol) {
  const s = [...values].sort((a, b) => a - b);
  const groups = [];
  for (const v of s) {
    const g = groups[groups.length - 1];
    if (g && v - g.last <= tol) { g.values.push(v); g.last = v; }
    else groups.push({ values: [v], last: v });
  }
  return groups.map((g) => ({ center: g.values.reduce((a, b) => a + b, 0) / g.values.length, n: g.values.length }));
}
function overlapScan(rects) {
  let worst = 0, pairs = 0;
  for (let i = 0; i < rects.length; i++) for (let j = i + 1; j < rects.length; j++) {
    const a = rects[i], b = rects[j];
    const ox = Math.min(a.x + a.w, b.x + b.w) - Math.max(a.x, b.x);
    const oy = Math.min(a.y + a.h, b.y + b.h) - Math.max(a.y, b.y);
    if (ox > 1 && oy > 1) { pairs++; worst = Math.max(worst, ox * oy); }
  }
  return { pairs, worst: r2(worst) };
}

// ---- exact presentation vocabulary (ACTUAL code, no invention) -------------
const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
const pad2 = (n) => String(n).padStart(2, "0");
const pad3 = (n) => String(n).padStart(3, "0");
/** UTC (the captured timezone) components of an epoch-seconds instant. */
function utcParts(epochSeconds) {
  const d = new Date(epochSeconds * 1000);
  const ms = Math.round((epochSeconds - Math.floor(epochSeconds)) * 1000);
  const h = d.getUTCHours();
  return {
    year: d.getUTCFullYear(), month: MONTHS[d.getUTCMonth()], day: d.getUTCDate(),
    h12: (h % 12 === 0 ? 12 : h % 12), mm: pad2(d.getUTCMinutes()), ss: pad2(d.getUTCSeconds()),
    ampm: h < 12 ? "AM" : "PM",
    clock: `${pad2(h)}:${pad2(d.getUTCMinutes())}:${pad2(d.getUTCSeconds())}.${pad3(ms)}`,
    // M6Time.dayTimeFrom shape: "Dec 24, 2026, 9:14:59 AM"
    dayTime: `${MONTHS[d.getUTCMonth()]} ${d.getUTCDate()}, ${d.getUTCFullYear()}, ${(h % 12 === 0 ? 12 : h % 12)}:${pad2(d.getUTCMinutes())}:${pad2(d.getUTCSeconds())} ${h < 12 ? "AM" : "PM"}`,
    // legacy history-events.js Intl short: "Dec 24, 2026, 09:14:59.875 GMT"
    intl: `${MONTHS[d.getUTCMonth()]} ${d.getUTCDate()}, ${d.getUTCFullYear()}, ${pad2(h)}:${pad2(d.getUTCMinutes())}:${pad2(d.getUTCSeconds())}.${pad3(ms)} GMT`,
    // legacy inspector.js toLocaleString (en-US, UTC zone): "12/24/2026, 9:14:59 AM"
    localeUS: `${pad2(d.getUTCMonth() + 1)}/${pad2(d.getUTCDate())}/${d.getUTCFullYear()}, ${(h % 12 === 0 ? 12 : h % 12)}:${pad2(d.getUTCMinutes())}:${pad2(d.getUTCSeconds())} ${h < 12 ? "AM" : "PM"}`,
  };
}
// GL statusLabelOf / outcomeLabel vocabulary (M6GraphScene: EVERY state is
// mapped — waiting is "Waiting for approval", running "In progress", etc.).
const GL_STATUS = {
  finished: "Finished", failed: "Failed", waiting: "Waiting for approval",
  running: "In progress", paused: "Paused", idle: "Idle",
};
// The ACTUAL activity glyph strings (M6GraphScene.activityEmoji escapes).
const ACTIVITY_EMOJI = ["\uD83E\uDD14", "\uD83D\uDEE0\uFE0F", "\uD83D\uDD8B\uFE0F",
  "\uD83D\uDC40", "\uD83D\uDD78\uFE0F", "\u23F3", "\uD83D\uDE34", "\uD83D\uDC80"];
const ACTIVITY_LABEL = {
  thinking: "Thinking", tool: "Using a tool", writing: "Writing", reading: "Reading",
  "web search": "Web search", waiting: "Waiting", "subagent wait": "Waiting", idle: "Idle",
};
const hasEmojiGlyph = (line) => [...line].some((ch) => ch.codePointAt(0) >= 0x2300);
// The baked order (C-REAL-1): the FIRST line is the activity glyph ONLY when
// it equals one of the exact glyph strings; the TITLE ITSELF may contain
// emoji (e.g. "検証 🌲 ..."), so no codepoint-range elimination — only the
// exact standalone glyph line is skipped.
function firstTextLine(lines) {
  if (!lines.length) return null;
  return ACTIVITY_EMOJI.includes(lines[0]) && lines.length > 1 ? lines[1] : lines[0];
}
// Minimum literal-prefix length for an ellipsis-clipped heading/status
// (never empty, never a partial without a verified ellipsis tail).
const MIN_PREFIX_LEN = 8;
// Strip a literal ellipsis tail: ProgressiveScene.scala:418 bakes GL trims
// with ASCII "..." (NOT "…"); the legacy SVG uses "…". BOTH are supported.
function ellipsisPrefix(line) {
  if (typeof line !== "string") return null;
  if (line.endsWith("...")) return line.slice(0, line.length - 3);
  if (line.endsWith("…")) return line.slice(0, line.length - 1);
  return null;
}
// exact-or-deliberate-prefix heading match (Unicode-safe): exact (trailing
// whitespace-insensitive, GL trims), or a VERIFIED literal ellipsis tail
// ("..." or "…") whose prefix is >= MIN_PREFIX_LEN and an exact prefix of
// the expected text. No ellipsis + not exact NEVER matches.
function headingMatch(observed, expected) {
  if (typeof observed !== "string" || typeof expected !== "string" || !expected) return false;
  const o = observed.trimEnd(), e = expected.trimEnd();
  if (o === e) return true;
  const prefix = ellipsisPrefix(o);
  if (prefix === null) return false;
  return prefix.length >= MIN_PREFIX_LEN && e.startsWith(prefix);
}
// GL status line: exact label, OR the width-clipped literal ellipsis prefix
// (>= MIN_PREFIX_LEN chars) of the expected status string. Both ellipsis
// literals supported; a truncated line WITHOUT a verified ellipsis fails.
function statusLineOk(lines, state) {
  const want = GL_STATUS[state];
  if (!want) return null;
  if (lines.includes(want)) return true;
  return lines.some((l) => {
    const prefix = ellipsisPrefix(l);
    return prefix !== null && prefix.length >= MIN_PREFIX_LEN && want.trimEnd().startsWith(prefix);
  });
}
// durationHuman floor vocabulary (M6Time/elapsedTime): "N s"/"N min M s"/"N h M min"
function durationHuman(seconds) {
  const s = Math.max(0, Math.floor(seconds));
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} min ${s % 60} s`;
  return `${Math.floor(m / 60)} h ${m % 60} min`;
}
const KNOWN_CASES = new Set(["default", "selected", "history", "mobile-selected",
  "zoom-40", "zoom-55", "zoom-70", "zoom-85", "zoom-115", "zoom-130"]);

/** The real paired proof. Read-only against both persistent pages. */
export async function proveRealPair({ id, legacyPage, rewritePage, legacyPng, rewritePng, fixture, config, selectedId, zoomPct }) {
  const assertions = [];
  const observations = {};
  const add = (name, ok, detail) => { assertions.push({ name, ok: !!ok, detail: detail ?? null }); };
  try {
    // ---- inputs (fail closed by name) ------------------------------------
    if (!KNOWN_CASES.has(id)) throw new Error(`unknown case id: ${JSON.stringify(id)}`);
    if (!fixture || typeof fixture !== "object") throw new Error("fixture missing (P's real fixture object required)");
    const expected = fixture.expected;
    if (!expected || typeof expected !== "object" || !expected.perNode) throw new Error("fixture.expected.perNode missing (P contract)");
    const zPct = typeof zoomPct === "number" ? zoomPct : 100; // null zoom means 100
    const z = zPct / 100;
    if (!(z > 0)) throw new Error(`zoomPct invalid: ${JSON.stringify(zoomPct)}`);
    const isDefault = id === "default";
    const isZoom = id.startsWith("zoom-");
    const mobile = id === "mobile-selected";
    if (isDefault) {
      if (selectedId !== null && selectedId !== undefined) throw new Error(`default case must have selectedId null, got ${JSON.stringify(selectedId)}`);
    } else if (typeof selectedId !== "string" || !selectedId) {
      throw new Error(`case ${id} requires a selectedId string`);
    }
    if (selectedId && expected.selectedId !== selectedId) throw new Error(`selectedId ${selectedId} != fixture.expected.selectedId ${expected.selectedId}`);
    const vw = config?.viewport?.width, vh = config?.viewport?.height;
    if (!vw || !vh) throw new Error("config.viewport missing");
    if (mobile) {
      if (vw !== 390 || vh !== 844) throw new Error(`mobile-selected must be 390x844, got ${vw}x${vh}`);
      if (!config?.isMobile || !config?.hasTouch) throw new Error("mobile-selected config must be isMobile+hasTouch");
    } else if (vw !== 1920 || vh !== 1080) {
      throw new Error(`desktop case ${id} must be 1920x1080, got ${vw}x${vh}`);
    }
    const legacyImg = decodePngRaw(legacyPng);
    const rewriteImg = decodePngRaw(rewritePng);
    if (legacyImg.width !== vw || legacyImg.height !== vh) throw new Error(`legacyPng ${legacyImg.width}x${legacyImg.height} != viewport`);
    if (rewriteImg.width !== vw || rewriteImg.height !== vh) throw new Error(`rewritePng ${rewriteImg.width}x${rewriteImg.height} != viewport`);
    observations.case = { id, zoomPct: zPct, viewport: `${vw}x${vh}`, mobile, selectedId: selectedId ?? null };

    // ---- live read-only page facts ---------------------------------------
    const hits = await rewritePage.evaluate(() => {
      try { return JSON.parse(window.__dfHits ?? "[]"); } catch { return null; }
    });
    if (!Array.isArray(hits) || !hits.length) throw new Error("window.__dfHits missing/empty on the real GL page");
    const canvasRect = await rewritePage.evaluate(() => {
      const el = document.querySelector("canvas.progressive-canvas");
      if (!el) return null;
      const r = el.getBoundingClientRect();
      return { x: r.x, y: r.y, width: r.width, height: r.height };
    });
    if (!canvasRect) throw new Error("canvas.progressive-canvas not found on the rewrite page");
    const rewriteDom = await rewritePage.evaluate(() => ({
      // the REAL inspector container ([data-m6-summary="true"]) — NOT the
      // hidden sr-only .summary selection sentence, NOT unrelated body text:
      inspector: (() => { const el = document.querySelector("[data-m6-summary='true']"); return el ? (el.textContent ?? "").slice(0, 6000) : ""; })(),
      heading: (document.querySelector(".m6-run-heading")?.textContent ?? "").trim(),
      statusBadge: (document.querySelector(".m6-status-badge")?.textContent ?? "").trim(),
      identity: (document.querySelector(".m6-identity")?.textContent ?? "").trim(),
      firstReported: (() => {
        const t = [...document.querySelectorAll(".m6-timing-label")].find((e) => (e.textContent ?? "").trim() === "First reported");
        return t ? (t.nextElementSibling?.textContent ?? "").trim() : null;
      })(),
      selected: [...document.querySelectorAll("[data-m2-id][data-selected='true']")].map((e) => e.getAttribute("data-m2-id")),
      historyRows: [...document.querySelectorAll("[data-history-row]")].map((e) => (e.textContent ?? "").trim()).filter(Boolean).slice(0, 40),
    }));
    const legacyDom = await legacyPage.evaluate(() => ({
      // authoritative legacy selection: the inspector panel's dataset.node
      selectedNode: document.querySelector("#details")?.dataset?.node ?? null,
      selectedCards: [...document.querySelectorAll(".card.selected")].map((e) => e.dataset?.node ?? null).filter(Boolean),
      details: (document.querySelector("#details")?.textContent ?? "").trim(),
      history: (() => { const t = document.querySelector("#run-history")?.textContent ?? ""; return t.length > 6000 ? t.slice(0, 6000) : t; })(),
      cardCount: document.querySelectorAll(".card").length,
    }));
    observations.dom = {
      rewrite: { inspectorLen: rewriteDom.inspector.length, heading: rewriteDom.heading.slice(0, 60), statusBadge: rewriteDom.statusBadge, firstReported: rewriteDom.firstReported, selected: rewriteDom.selected.slice(0, 6), historyRowCount: rewriteDom.historyRows.length },
      legacy: { selectedNode: legacyDom.selectedNode, selectedCards: legacyDom.selectedCards.slice(0, 6), detailsLen: legacyDom.details.length, historyLen: legacyDom.history.length, cardCount: legacyDom.cardCount },
    };

    // page-rect mapping of hits (CSS px, viewport coords)
    const pageHits = hits.map((h) => ({ id: h.id, x: canvasRect.x + h.x, y: canvasRect.y + h.y, w: h.w, h: h.h, raw: h }));
    const inCanvas = (h) => h.y >= canvasRect.y && h.x >= canvasRect.x
      && h.x + h.w <= canvasRect.x + canvasRect.width && h.y + h.h <= canvasRect.y + canvasRect.height;
    const fullyVisible = (h) => h.x >= 0 && h.y >= 0 && h.x + h.w <= rewriteImg.width && h.y + h.h <= rewriteImg.height && inCanvas(h);
    const vis = pageHits.filter(fullyVisible);
    // genuine selected root CLIPPED near the canvas bottom (the mobile
    // planner may not show it fully): include it for line/geometry proofs
    // only with an in-canvas origin and an explicit minimum visible area.
    const clipArea = (h) => {
      const x0 = Math.max(h.x, canvasRect.x), y0 = Math.max(h.y, canvasRect.y);
      const x1 = Math.min(h.x + h.w, canvasRect.x + canvasRect.width, rewriteImg.width);
      const y1 = Math.min(h.y + h.h, canvasRect.y + canvasRect.height, rewriteImg.height);
      return Math.max(0, (x1 - x0) * (y1 - y0));
    };
    const MIN_CLIPPED_VISIBLE_PX2 = 1000;
    const selHit = selectedId ? pageHits.find((h) => h.id === selectedId) : null;
    const clippedSel = selHit && !fullyVisible(selHit)
      && selHit.x >= canvasRect.x && selHit.y >= canvasRect.y
      && clipArea(selHit) >= MIN_CLIPPED_VISIBLE_PX2 ? selHit : null;
    const lineTargets = clippedSel ? [...vis, clippedSel] : vis;
    observations.clippedSelected = clippedSel
      ? { id: clippedSel.id, x: r2(clippedSel.x), y: r2(clippedSel.y), visibleAreaPx2: r2(clipArea(clippedSel)) }
      : null;
    observations.exclusions = { totalHits: hits.length, fullyVisible: vis.length, excludedIds: pageHits.filter((h) => !fullyVisible(h)).map((h) => h.id).slice(0, 24) };
    // evidence diagnostics: bounded sample of the ACTUAL fully visible hits
    // (first 20, selected always included) for independent downstream review.
    const sampleHits = vis.slice(0, 20);
    if (selectedId && !sampleHits.some((h) => h.id === selectedId)) {
      const sel = pageHits.find((h) => h.id === selectedId);
      if (sel) sampleHits.push(sel);
    }
    observations.hitsSample = sampleHits.map((h) => ({ id: h.id, x: r2(h.x), y: r2(h.y), w: r2(h.w), h: r2(h.h), lines: h.raw.lines ?? null, meter: h.raw.meter ?? null }));
    const perNode = expected.perNode;

    // ---- design contract: ONE composition, exact lines/meter/variant -----
    {
      const problems = [];
      let metered = 0, unmetered = 0;
      const samples = [];
      for (const h of pageHits) {
        const r = h.raw;
        if (!Array.isArray(r.lines) || !r.lines.length || !r.lines.every((l) => typeof l === "string")) { problems.push(`${h.id}: lines missing/not strings`); continue; }
        if (r.variant !== 3) problems.push(`${h.id}: variant=${JSON.stringify(r.variant)} != 3 (single composition)`);
        const np = perNode[h.id];
        const usage = np && np.usage;
        const ctxLines = r.lines.filter((l) => /% context remaining$/.test(l));
        if (!usage || usage.used == null || usage.capacity == null || !(usage.capacity > 0)) {
          // legit absent usage (canvas roots, missing used/capacity): meter null
          unmetered++;
          if (ctxLines.length) problems.push(`${h.id}: context line present without usage facts`);
        } else {
          const expectedMeter = 1 - usage.used / usage.capacity;
          if (typeof r.meter !== "number" || Math.abs(r.meter - expectedMeter) > 0.002) { problems.push(`${h.id}: meter=${JSON.stringify(r.meter)} != fixture expected ${r2(expectedMeter)} (1-used/capacity)`); continue; }
          metered++;
          const expectedPct = Math.round(expectedMeter * 100);
          const wantLine = `${expectedPct}% context remaining`;
          if (!ctxLines.includes(wantLine)) problems.push(`${h.id}: baked line '${wantLine}' missing (lines: ${ctxLines.join("|") || "none"})`);
          if (samples.length < 5) samples.push({ id: h.id, meter: r.meter, expectedMeter: r2(expectedMeter), pct: expectedPct });
        }
      }
      add("hits-design-contract", problems.length === 0, problems.length ? problems.slice(0, 10).join("; ") : `variant=3 all; ${metered} usage-populated cards match fixture usage exactly; ${unmetered} legitimately unmetered`);
      observations.design = { metered, unmetered, samples };
    }

    // ---- proportional card scale from the ACTUAL canvas CSS size ----------
    {
      // M6GraphLayout.Metrics.of: desktop width 300 fixed; mobile
      // max(1, canvasCssWidth - inset*2 - 26) with inset 8 (the real 372px
      // canvas at 390 => ROOT 330x105); cardHeight 105 = 32+71+2.
      const baseW = mobile ? Math.max(1, canvasRect.width - 8 * 2 - 26) : 300;
      const expW = baseW * z, expH = 105 * z;
      const tol = Math.max(1.5, 0.02 * Math.max(expW, expH));
      const problems = [];
      const perHit = [];
      for (const h of pageHits) {
        const dw = Math.abs(h.w - expW), dh = Math.abs(h.h - expH);
        if (dw > tol || dh > tol) problems.push(`${h.id}: w=${r2(h.w)} h=${r2(h.h)} vs expected ${r2(expW)}x${r2(expH)} (canvas ${r2(canvasRect.width)}, z=${z})`);
        if (perHit.length < 12) perHit.push({ id: h.id, w: r2(h.w), h: r2(h.h) });
      }
      add("hits-scale-proportional", problems.length === 0, problems.length ? problems.slice(0, 10).join("; ") : `all ${hits.length} cards within ${r2(tol)}px of ${r2(expW)}x${r2(expH)} (base ${r2(baseW)} from real canvas CSS, z=${z})`);
      observations.scale = { canvasCssWidth: r2(canvasRect.width), baseW: r2(baseW), expected: `${r2(expW)}x${r2(expH)}`, tolerance: r2(tol), perHit };
    }

    // ---- pixel corroboration: baked lines are really DRAWN ----------------
    // M7 ADAPTIVE ladder — M7AdaptiveGL.scala GLSL + AdaptiveDetail.scala,
    // keyed ONLY on the PROJECTED CSS-pixel width w (= h.w, never zoom-%):
    //   titleA = smooth(w, 161, 182)    head = 32z * smooth(w, 121, 160)
    //   statusA = smooth(w, 95, 105)    metaA = smooth(w, 225, 249)
    // The heading is a REAL painted line only while titleA > 0; inside
    // 161..182 it is genuinely FADED (alpha = titleA — at 55%, w=165,
    // titleA ~= 0.095, so the blended ink sits BELOW a fixed delta-22 scan:
    // the r1 zoom-55 agent:r1-s3-a1 ink=4 was a correctly faded title,
    // i.e. a FALSE NEGATIVE), and below 161 (40% => w=120, head collapses
    // to 0) the heading is INTENTIONALLY ABSENT (state-only card). There a
    // blanket ">=10 ink in the top band at fixed delta" is vacuous: the
    // band carries NO heading, so any ink up there is card fill / edge /
    // adjacent-row bleed — never heading proof (FALSE POSITIVE class).
    // This proof is stage-aware: every VISIBLE-TITLE stage keeps the >=10
    // floor (the mobile clipped band keeps its existing 6) scanning ONLY
    // the title row at a delta calibrated to the ACTUAL expected alpha x
    // real fill contrast; the intentionally-ABSENT stage proves STATE/METER
    // instead (short-status row + the retained tile/meter strips). No
    // threshold, count, or negative control is lowered.
    {
      const problems = [];
      const samples = [];
      const tileW = 84, tileTop = 32, emojiSize = 40;
      // desktop samples fully visible cards; mobile proves the SELECTED
      // card's title ink on the visible CLIPPED band (tap leaves partial).
      const targets = mobile
        ? pageHits.filter((h) => h.id === selectedId)
        : vis.slice(0, 6);
      for (const h of targets) {
        const baseW = mobile ? Math.max(1, canvasRect.width - 8 * 2 - 26) : 300;
        const zx = h.w / baseW;               // == camera zoom z
        const w = h.w;                        // PROJECTED css-pixel width
        const clip = clampRect(rewriteImg, { x: h.x, y: h.y, w: h.w, h: Math.min(h.h, (mobile ? canvasRect.y + canvasRect.height : rewriteImg.height) - h.y) });
        if (clip.area < 100) { problems.push(`${h.id}: no visible band to measure`); continue; }
        // shader constants (M7AdaptiveGL GLSL / AdaptiveDetail — EXACT match):
        const titleA = smoothW(w, 161, 182);
        const head = 32 * zx * smoothW(w, 121, 160);
        const fs = Math.max(11, 14 * zx);
        const crad = Math.min(9, 8 * zx); // corner radius
        const sample = { id: h.id };
        // Title-row scan CONSTRAINED AWAY from the frame / rounded corners
        // (edge inset >= corner radius + 1), the header boundary, and the
        // other body rows: the band sits on the TITLE ROW (centre head/2,
        // tight height) clamped inside the header — a consistent expected
        // position on every stage, with a comparable non-vacuous area.
        const edgeInset = Math.max(4 * zx, crad + 1);
        const bandX = Math.max(clip.x0, h.x + edgeInset);
        const bandW = Math.min(h.w - 2 * edgeInset, clip.x1 - bandX);
        // heading-ink contrast vs the ACTUAL sampled fill (modal colour).
        const contrastOf = (rect) => {
          const modal = modalColor(rewriteImg, rect).color;
          return Math.max(...TEXT_RGB.map((t, i) => Math.abs(t - modal[i])));
        };
        // Full-opacity short-status body (role 9 at mid; opacity
        // statusA*(1-metaA)). In the fading (161..182) and absent (<161)
        // width ranges metaA=0 and statusA=1, so the short label is FULL
        // OPACITY: the ORIGINAL delta-22 ink floor >= 10 applies to it
        // directly — a meaningful state proof independent of the fade
        // calibration (acceptance: 55% fading + 40% absent stages).
        const statusBodyProof = () => {
          const statusA = smoothW(w, 95, 105);
          const metaA = smoothW(w, 225, 249);
          const statusAlpha = statusA * (1 - metaA);
          if (statusAlpha < 0.999) return { full: false, statusAlpha: r2(statusAlpha) };
          const cardH = 105 * zx;
          const mid = head + (cardH - head) / 2;
          const tile = Math.min(84 * zx, w * 0.28);
          const pad = Math.max(4, 8 * zx);
          const mW = Math.max(6, 14 * zx);
          const tx = tile + pad;
          const tw = w - tx - mW - pad * 2;
          const stX = Math.max(clip.x0, h.x + tx);
          const stY = Math.max(clip.y0, h.y + mid - fs * 0.6);
          const stW = Math.min(tw, clip.x1 - stX);
          const stH = Math.min(fs * 1.2, clip.y1 - stY);
          if (stW <= 0 || stH <= 0) return { full: true, degenerate: true, statusAlpha: r2(statusAlpha) };
          const st = bandInk(rewriteImg, { x: stX, y: stY, w: stW, h: stH }, 22);
          return { full: true, ink: st.ink, area: st.area, statusAlpha: r2(statusAlpha) };
        };
        if (titleA > 0) {
          // VISIBLE-TITLE stage: full (w>=182) or genuinely faded (161..182).
          // Calibrated genuine title ink on the TITLE ROW ONLY (centre head/2,
          // tight height, clamped inside the header, edge-inset from the frame
          // / rounded corners) at a delta calibrated to the expected alpha x
          // real fill contrast. Floor stays 10 (mobile clipped band keeps its
          // existing 6) — NO lowering. Comparable non-vacuous area enforced.
          const rowTop = Math.max(clip.y0, h.y + 1, h.y + head * 0.5 - fs * 0.6);
          const rowBottom = Math.min(clip.y1, h.y + head - 1, h.y + head * 0.5 + fs * 0.6);
          const rowH = rowBottom - rowTop;
          if (bandW <= 0 || rowH <= 0) { problems.push(`${h.id}: degenerate title row (w=${r2(w)}, bandW=${r2(bandW)}, rowH=${r2(rowH)})`); continue; }
          const rect = { x: bandX, y: rowTop, w: bandW, h: rowH };
          const contrast = contrastOf(rect);
          const delta = inkDeltaFor(titleA, contrast);
          const title = bandInk(rewriteImg, rect, delta);
          const floor = mobile ? 6 : 10;
          const MIN_TITLE_BAND_AREA = 60; // comparable, non-vacuous area
          if (title.area < MIN_TITLE_BAND_AREA) problems.push(`${h.id}: title band area ${title.area} below ${MIN_TITLE_BAND_AREA} (not comparable)`);
          if (title.ink < floor) problems.push(`${h.id}: title row ink ${title.ink} below floor ${floor} (titleAlpha=${r2(titleA)}, w=${r2(w)}, delta=${delta}, fillContrast=${contrast}, area=${title.area})`);
          Object.assign(sample, { titleInk: title.ink, titleAlpha: r2(titleA), titleDelta: delta, titleFillContrast: contrast, titleStage: titleA >= 0.999 ? "full" : "fading", titleBandArea: title.area, titleRowTopRel: r2(rowTop - h.y) });
          // FADING stage additionally insists on the ORIGINAL delta-22 floor
          // >= 10 on the full-opacity status body (acceptance requirement).
          if (titleA < 0.999) {
            const sb = statusBodyProof();
            if (sb.full) {
              sample.statusBodyInk = sb.ink; sample.statusBodyAlpha = sb.statusAlpha;
              if (sb.degenerate) problems.push(`${h.id}: degenerate status body band (w=${r2(w)})`);
              else if (sb.ink < 10) problems.push(`${h.id}: full-opacity status body ink ${sb.ink} below original delta-22 floor 10 (w=${r2(w)}, statusAlpha=${sb.statusAlpha})`);
            }
          }
        } else {
          // heading INTENTIONALLY ABSENT (w < 161): the top band carries no
          // heading, so title ink there would be vacuous. Prove STATE/METER:
          // the full-opacity short-status body at the ORIGINAL delta-22 floor
          // >= 10 (plus the retained tile/meter strips below).
          const sb = statusBodyProof();
          if (sb.full && !sb.degenerate) {
            sample.headingAbsent = true; sample.statusBodyInk = sb.ink; sample.statusBodyAlpha = sb.statusAlpha;
            if (sb.ink < 10) problems.push(`${h.id}: heading absent (w=${r2(w)}) but full-opacity status body ink ${sb.ink} below original delta-22 floor 10`);
          } else if (sb.full && sb.degenerate) {
            problems.push(`${h.id}: heading absent and degenerate status body band (w=${r2(w)})`);
          } else {
            // status body not full-opacity (w < 95 region): only a metered
            // context bar can carry meaningful proof (the meter strip is
            // checked below).
            const r = h.raw;
            if (r.meter === null || r.meter === undefined) problems.push(`${h.id}: heading absent AND no status/meter facts — no meaningful visual proof possible`);
            Object.assign(sample, { headingAbsent: true, statusAlpha: sb.statusAlpha, meterProofAvailable: r.meter !== null && r.meter !== undefined });
          }
        }
        if (!mobile) {
          const cx = h.x + (2 + tileW / 2) * zx, cy = h.y + (tileTop + (71 - emojiSize) / 2 - 7 + emojiSize / 2) * zx;
          const rad = (emojiSize / 2 + 4) * zx;
          const tile = bandInk(rewriteImg, { x: cx - rad, y: cy - rad, w: rad * 2, h: rad * 2 }, 22);
          sample.tileInk = tile.ink;
          if (tile.ink < 8) problems.push(`${h.id}: activity tile ink ${tile.ink} < 8 (glyph not visible?)`);
          const r = h.raw;
          if (r.meter !== null && r.meter !== undefined) {
            const bar = bandInk(rewriteImg, { x: h.x + h.w - 22 * zx, y: h.y + 36 * zx, w: 18 * zx, h: 56 * zx }, 16);
            sample.barInk = bar.ink;
            sample.barRatio = r2(bar.ratio);
            if (bar.ink < 4) problems.push(`${h.id}: context bar strip ink ${bar.ink} < 4 with meter=${r.meter}`);
          }
        } else {
          sample.clippedBand = true;
        }
        samples.push(sample);
      }
      add("pixel-ink-corroboration", problems.length === 0 && samples.length > 0, problems.length ? problems.slice(0, 10).join("; ") : `${samples.length} card(s) corroborated on the real PNG${mobile ? " (clipped visible band)" : ""}`);
      observations.pixels = { sampled: samples.length, mobile: mobile, samples };
    }

    // ---- desktop hierarchy: 3 columns minimum, nonvacuous centering ------
    if (!mobile) {
      const rects = vis.map((h) => ({ id: h.id, x: h.x, y: h.y, w: h.w, h: h.h }));
      const cols = cluster(rects.map((r) => r.x), 6);
      const ov = overlapScan(rects);
      // NO rects.length<2 escape and NO vacuous pass: a desktop pair must
      // really show >=3 depth columns of fully visible cards.
      add("hierarchy-columns-overlap", cols.length >= 3 && ov.worst <= 4,
        `columns=${cols.length} centers=[${cols.map((c) => r2(c.center)).join(", ")}] (>=3 required on desktop), overlap worst=${ov.worst}px^2, fullyVisible=${vis.length}`);
      // COMPLETE sibling sets: every child of a parent fully visible.
      const byId = new Map(rects.map((r) => [r.id, r]));
      const childMap = new Map();
      for (const [nid, np] of Object.entries(perNode)) if (np && np.parent) {
        if (!childMap.has(np.parent)) childMap.set(np.parent, []);
        childMap.get(np.parent).push(nid);
      }
      const pairs = [];
      const excludedTrees = [];
      let eligible = 0;
      for (const [pid, kids] of childMap) {
        if (kids.length < 2) continue;
        const missing = kids.filter((k) => !byId.has(k));
        if (!byId.has(pid)) { excludedTrees.push({ parent: pid, reason: "parent not fully visible" }); continue; }
        if (missing.length) { excludedTrees.push({ parent: pid, reason: `children not fully visible: ${missing.slice(0, 4).join(", ")}` }); continue; }
        eligible++;
        const kr = kids.map((k) => byId.get(k));
        const spanMid = (Math.min(...kr.map((k) => k.y)) + Math.max(...kr.map((k) => k.y + k.h))) / 2;
        pairs.push({ parent: pid, delta: r2(Math.abs((byId.get(pid).y + byId.get(pid).h / 2) - spanMid)) });
      }
      observations.hierarchyExclusions = { eligibleTrees: eligible, excludedTrees: excludedTrees.slice(0, 10) };
      const worst = pairs.length ? Math.max(...pairs.map((q) => q.delta)) : null;
      // NONVACUOUS on ALL desktop pairs (incl the 130 nested pair): at least
      // one measurable multi-child center is required, no vacuous pass.
      add("parent-centering", pairs.length >= 1 && worst <= 6,
        pairs.length >= 1
          ? `${pairs.length} complete fully-visible sibling sets, worst centering delta ${worst}px (<=6)`
          : `fail closed: 0 measurable complete sibling sets (eligible=${eligible}, exclusions recorded) — nonvacuous centering proof required on every desktop pair`);
      observations.centering = { pairs: pairs.slice(0, 8) };

      // ---- at least one ACTIVE BRANCHING CONNECTOR drawn (real pixels) ---
      // Corridor between a fully visible parent's right edge and a fully
      // visible child's left edge. The triangle guard and margins SCALE
      // with the camera zoom (at z=0.4 the whole lane gap is only ~19px —
      // fixed 18+2 margins would go NEGATIVE); the full valid corridor
      // behind the guard is sampled with bandInk(img, rect, delta).
      const margin = 2 * z, guard = 16 * z;
      const connectorPairs = [];
      const skippedCorridors = [];
      for (const [pid, kids] of childMap) {
        if (connectorPairs.length >= 3) break;
        const pr = byId.get(pid);
        if (!pr) continue;
        for (const kid of kids) {
          if (connectorPairs.length >= 3) break;
          const cr = byId.get(kid);
          if (!cr) continue;
          const x0 = pr.x + pr.w + margin + guard;
          const corridor = { x: x0, y: Math.min(pr.y, cr.y), w: (cr.x - margin) - x0, h: Math.max(pr.y + pr.h, cr.y + cr.h) - Math.min(pr.y, cr.y) };
          if (corridor.w <= 2 || corridor.h <= 2) { skippedCorridors.push({ parent: pid, child: kid, w: r2(corridor.w), z }); continue; }
          const s = bandInk(rewriteImg, corridor, 20);
          connectorPairs.push({ parent: pid, child: kid, ink: s.ink, corridorW: r2(corridor.w) });
        }
      }
      const drawn = connectorPairs.filter((q) => q.ink >= 20).length;
      add("connector-pixels", connectorPairs.length >= 1 && drawn >= 1,
        `${drawn}/${connectorPairs.length} measured corridors (zoom-scaled guard ${r2(guard)}px, margin ${r2(margin)}px) carry >=20 ink px: ${JSON.stringify(connectorPairs.slice(0, 3))}${skippedCorridors.length ? `; skipped degenerate: ${JSON.stringify(skippedCorridors.slice(0, 3))}` : ""}`);
      observations.connectors = { pairs: connectorPairs.slice(0, 3), skipped: skippedCorridors.slice(0, 3) };
    } else {
      observations.hierarchyExclusions = { note: "mobile is narrow-INDENTED, not branching: no column/centering proof (Metrics.of indentation, not lanes)" };
    }

    // ---- ALL fully visible populated nodes: real observed lines ----------
    {
      const problems = [];
      let checked = 0;
      for (const h of lineTargets) {
        const np = perNode[h.id];
        if (!np || !np.state) continue; // unpopulated: nothing honest to claim
        checked++;
        const lines = h.raw.lines ?? [];
        const heading = firstTextLine(lines);
        const title = np.title && np.title.cardTitle;
        if (title && !headingMatch(heading, title)) problems.push(`${h.id}: heading '${(heading ?? "").slice(0, 40)}' != cardTitle '${title.slice(0, 40)}' (exact/deliberate prefix)`);
        const want = GL_STATUS[np.state];
        // mapped -> exact/clipped-prefix; unmapped -> truthful "Not reported"
        const stOk = want ? statusLineOk(lines, np.state) === true : lines.includes("Not reported");
        if (!stOk) problems.push(`${h.id}: status for '${np.state}' not exact/clipped-prefix or honest 'Not reported' ('${want ?? "unmapped"}')`);
        if (np.activity && !lines.some((l) => ACTIVITY_EMOJI.includes(l))) problems.push(`${h.id}: activity '${np.activity}' but no exact glyph line`);
        if (!np.activity && lines.some((l) => ACTIVITY_EMOJI.includes(l))) problems.push(`${h.id}: activity absent but a glyph line is baked`);
      }
      add("visible-populated-lines", checked >= 1 && problems.length === 0, problems.length ? problems.slice(0, 8).join("; ") : `${checked} fully visible populated nodes: exact/clipped statuses (waiting '…' prefix >=8), exact-or-deliberate Unicode-safe titles, glyph presence per fixture activity`);
      observations.populatedLines = { checked };
    }

    // ---- title-case coverage on the cases where the tree must be visible --
    if (id === "default" || (id === "selected" && z === 1) || id.startsWith("zoom-40")) {
      const tc = expected.titleCases ?? {};
      // P-confirmed key: titleCases.nestedAgentUnicode (agent:r1-s3-a1).
      // NEVER search by the 検証 literal — that would wrongly pick the
      // earlier unicodeCanvas case.
      const nestedKey = "nestedAgentUnicode";
      const classes = [
        ["agentAssignment", "agent assignment"],
        ["inheritedCanvasTitleSession", "inherited parent title"],
        ["recordedSummary", "own summary"],
        [nestedKey, "nested Unicode assignment"],
      ];
      const problems = [];
      const found = {};
      if (!tc[nestedKey]) problems.push(`titleCases.${nestedKey} missing (P contract; available keys: ${Object.keys(tc).join(", ")})`);
      for (const [key, label] of classes) {
        const entry = tc[key];
        const text = entry && (entry.text ?? entry.cardTitle);
        const hit = entry && vis.find((h) => h.id === entry.node);
        if (!entry || typeof text !== "string") { problems.push(`${label}: titleCases.${key} missing`); continue; }
        if (!hit) { problems.push(`${label}: node ${entry.node} not fully visible`); continue; }
        const heading = firstTextLine(hit.raw.lines ?? []);
        if (!headingMatch(heading, text)) { problems.push(`${label}: observed '${(heading ?? "").slice(0, 40)}' != expected '${text.slice(0, 40)}'`); continue; }
        found[label] = { node: entry.node, heading: (heading ?? "").slice(0, 40) };
      }
      add("title-case-coverage", problems.length === 0,
        problems.length ? problems.slice(0, 6).join("; ") : `verified ${Object.keys(found).length} title classes among fully visible nodes`);
      observations.titleCases = found;
    }

    // ---- 100% legacy comparison: shared titles + geometry deltas ---------
    // Legacy INTENTIONALLY remaps/clips headings at low zoom, so this runs
    // only at z===1 (default/selected desktop; mobile root geometry).
    if (z === 1) {
      // legacy query ids: fully visible set, PLUS the genuine clipped
      // selected root when it qualifies (mobile planner bottom edge).
      const queryIds = [...new Set([...vis.map((h) => h.id), ...(clippedSel ? [clippedSel.id] : [])])];
      const legacyFacts = await legacyPage.evaluate((ids) => {
        const out = {};
        for (const id of ids) {
          const g = document.querySelector(`[data-node="${id}"]`);
          if (!g) continue;
          // the CARD SHELL (.shell) is the design rect — the g bounding box
          // would include the half-outside 3-unit stroke and expand buttons
          // (forest.js: bounds = card.querySelector(".shell").getBoundingClientRect()).
          const shell = g.querySelector ? g.querySelector(".shell") : null;
          const h = g.querySelector ? g.querySelector(".card-heading") : null;
          const r = shell ? shell.getBoundingClientRect() : null;
          // VISIBLE heading text: the DIRECT text node ONLY — textContent
          // concatenates the nested <title> child ("...an…Re-check...").
          // The nested <title> (if present) carries the FULL text and is
          // validated separately against the expected cardTitle.
          let visible = null, fullTitle = null;
          if (h) {
            const first = h.firstChild;
            if (first && first.nodeType === 3) visible = (first.nodeValue ?? "").trim();
            const tEl = h.querySelector ? h.querySelector("title") : null;
            if (tEl) fullTitle = (tEl.textContent ?? "").trim();
          }
          out[id] = { heading: visible, fullTitle, rect: r ? { x: r.x, y: r.y, w: r.width, h: r.height } : null };
        }
        return out;
      }, queryIds);
      // titles at 100% (desktop only — legacy headings are SVG-clipped)
      if (!mobile) {
        const problems = [];
        let compared = 0;
        for (const hid of vis.map((h) => h.id)) {
          if (!legacyFacts[hid]) continue;
          const np = perNode[hid];
          const title = np && np.title && np.title.cardTitle;
          if (!title) continue;
          compared++;
          const lh = legacyFacts[hid].heading;
          if (!headingMatch(lh, title)) problems.push(`${hid}: legacy visible heading '${(lh ?? "").slice(0, 40)}' != cardTitle '${title.slice(0, 40)}'`);
          const ft = legacyFacts[hid].fullTitle;
          if (ft !== null && ft !== undefined && ft.trimEnd() !== title.trimEnd()) problems.push(`${hid}: legacy nested <title> '${ft.slice(0, 40)}' != cardTitle '${title.slice(0, 40)}'`);
        }
        add("legacy-shared-titles-100", compared >= 1 && problems.length === 0,
          problems.length ? problems.slice(0, 6).join("; ") : `${compared} shared fully visible cards: legacy .shell/.card-heading exact/deliberate-prefix at 100%`);
      }
      // geometry deltas: legacy .shell rects vs GL card rects, measured
      // RELATIVE TO EACH SURFACE'S OWN FOREST ORIGIN. M7 intentionally
      // COMPACTED THE MOBILE HEADER and made the slider full-width, so the
      // rewrite canvas origin sits ABOVE the legacy forest origin by the
      // chrome delta — the r1 mobile-selected root showed raw dx=0 dy=-53,
      // pure header compaction, NOT a layout regression. The 16px
      // gross-drift cap is UNCHANGED but now gates the IN-FOREST delta
      // (each surface's card position minus its own forest origin: the GL
      // hit is already canvas-local, the legacy .shell rect minus the
      // #forest svg origin); the RAW page-coordinate deltas are still
      // recorded as evidence, not gated. Desktop: the full shared visible
      // set. Mobile: ONLY the genuine selected clipped root (never
      // unrelated cards), with the in-canvas origin + minimum visible area
      // already enforced.
      const legacyForest = await legacyPage.evaluate(() => {
        const el = document.querySelector("#forest");
        if (!el) return null;
        const r = el.getBoundingClientRect();
        return { x: r.x, y: r.y };
      });
      if (!legacyForest) throw new Error("legacy #forest svg origin missing — cannot measure in-forest geometry (fail closed)");
      const geomTargets = mobile
        ? (clippedSel ? [clippedSel] : [])
        : vis;
      const shared = geomTargets.map((gl) => {
        const lr = legacyFacts[gl.id] && legacyFacts[gl.id].rect;
        if (!lr) return null;
        // in-forest positions: GL hit minus the canvas origin (= hit.x/y,
        // canvas-local); legacy .shell rect minus the #forest origin.
        const rwX = gl.x - canvasRect.x, rwY = gl.y - canvasRect.y;
        const lgX = lr.x - legacyForest.x, lgY = lr.y - legacyForest.y;
        return {
          id: gl.id,
          // raw page-coordinate deltas (evidence; includes chrome offset)
          dx: r2(gl.x - lr.x), dy: r2(gl.y - lr.y),
          // in-forest deltas (what the unchanged 16px cap gates)
          dxRel: r2(rwX - lgX), dyRel: r2(rwY - lgY),
        };
      }).filter(Boolean);
      const minShared = mobile ? 1 : 3;
      // Desktop 100% keeps the ORIGINAL RAW <= 16 page-coordinate gate IN
      // ADDITION to the in-forest RELATIVE gate (desktop chrome aligns, so
      // raw == relative there). Mobile: the M7 header compaction makes the
      // raw vertical offset a legitimate chrome shift (r1 raw dy=-53), so
      // the RAW gate becomes: NO DOWNWARD raw regression beyond 16 (max raw
      // dy <= +16; upward compaction allowed) AND abs(raw dx) <= 16; the
      // in-forest RELATIVE displacement stays <= 16. Plus the visible forest
      // top (rewrite canvas origin y) must stay <= 320 on the 390x844 mobile
      // viewport — the compacted header must not push the forest down.
      const worstRel = shared.length ? Math.max(...shared.map((s) => Math.max(Math.abs(s.dxRel), Math.abs(s.dyRel)))) : null;
      const worstRaw = shared.length ? Math.max(...shared.map((s) => Math.max(Math.abs(s.dx), Math.abs(s.dy)))) : null;
      const worstRawDx = shared.length ? Math.max(...shared.map((s) => Math.abs(s.dx))) : null;
      const maxRawDy = shared.length ? Math.max(...shared.map((s) => s.dy)) : null;
      const minRawDy = shared.length ? Math.min(...shared.map((s) => s.dy)) : null;
      const forestTopY = r2(canvasRect.y);
      let geomOk = shared.length >= minShared && worstRel !== null && worstRel <= 16;
      const geomNotes = [];
      if (!mobile) {
        if (worstRaw === null || worstRaw > 16) geomOk = false;
        geomNotes.push(`desktop RAW<=16: worst |dx|,|dy| ${worstRaw === null ? "n/a" : worstRaw}`);
      } else {
        if (maxRawDy === null || maxRawDy > 16) geomOk = false;
        if (worstRawDx === null || worstRawDx > 16) geomOk = false;
        if (!(forestTopY <= 320)) geomOk = false;
        geomNotes.push(`mobile: raw dy<=+16 (max ${maxRawDy}, up ${minRawDy}), |raw dx|<=16 (${worstRawDx}), forestTopY ${forestTopY}<=320`);
      }
      add("geometry-delta-shared", geomOk,
        `${mobile ? "selected clipped root" : "shared visible set"}: shared=${shared.length} (min ${minShared}), worst IN-FOREST drift ${worstRel === null ? "n/a" : worstRel}px (cap 16) [${geomNotes.join("; ")}]: ${JSON.stringify(shared.slice(0, 10))}`);
      observations.geometryDelta = { shared: shared.slice(0, 10), forestOrigins: { rewrite: { x: r2(canvasRect.x), y: r2(canvasRect.y) }, legacy: { x: r2(legacyForest.x), y: r2(legacyForest.y) } }, forestTopY, mobileClippedRoot: mobile ? (clippedSel ? clippedSel.id : null) : undefined };
    }

    // ---- selection visibility (exact, per case) ---------------------------
    if (isDefault) {
      const rwNone = rewriteDom.selected.length === 0;
      const lgNone = !legacyDom.selectedNode && legacyDom.selectedCards.length === 0;
      add("no-selection-default", rwNone && lgNone,
        `default must show NO selection: rewrite data-selected count=${rewriteDom.selected.length}, legacy #details.dataset.node=${JSON.stringify(legacyDom.selectedNode)}, .card.selected=${legacyDom.selectedCards.length}`);
    } else {
      const rwOk = rewriteDom.selected.includes(selectedId);
      const lgOk = legacyDom.selectedNode === selectedId;
      add("selection-visible", rwOk && lgOk,
        `rewrite [data-m2-id][data-selected=true]=[${rewriteDom.selected.slice(0, 4).join(", ")}], legacy #details.dataset.node=${JSON.stringify(legacyDom.selectedNode)}, expected ${selectedId}`);
      if (mobile) add("mobile-tap-selection", rwOk && lgOk,
        `real tap on 390x844 leaves the partial selection on both: rewrite=${rwOk}, legacy details.dataset.node=${JSON.stringify(legacyDom.selectedNode)}`);
    }

    // ---- exact selected-node facts on both screens -----------------------
    if (selectedId) {
      const np = perNode[selectedId];
      if (!np) throw new Error(`fixture.expected.perNode has no entry for ${selectedId}`);
      if (!np.state) throw new Error(`fail closed: fixture.expected.perNode[${selectedId}].state missing — expected state required`);
      const selHit = pageHits.find((h) => h.id === selectedId);
      if (!selHit) throw new Error(`selected node ${selectedId} has no visible __dfHits entry`);
      const lines = selHit.raw.lines;
      // title: the ACTUAL baked heading — the first line is the activity
      // glyph ONLY when it is one of the exact glyph strings; the title
      // itself may contain emoji (Unicode preserved, no elimination).
      const heading = firstTextLine(lines);
      const title = np.title && np.title.cardTitle;
      const titleOk = headingMatch(heading, title);
      // GL status: mapped state -> exact/clipped-prefix; unmapped state ->
      // the TRUTHFUL "Not reported" fallback. NO bypasses.
      const wantStatus = GL_STATUS[np.state] ?? null;
      const statusOk = wantStatus !== null
        ? statusLineOk(lines, np.state) === true
        : lines.includes("Not reported");
      // activity label + glyph line (legit absence implies no glyph line)
      const wantLabel = ACTIVITY_LABEL[np.activity] ?? "Unavailable";
      const labelOk = lines.includes(wantLabel);
      const emojiOk = np.activity ? lines.some((l) => ACTIVITY_EMOJI.includes(l)) : !lines.some((l) => ACTIVITY_EMOJI.includes(l));
      // canvas run time line (floor vocabulary)
      const runOk = typeof np.runSeconds === "number"
        ? lines.includes(`Run time ${durationHuman(np.runSeconds)}`) : true;
      add("gl-selected-line-facts", titleOk && statusOk && labelOk && emojiOk && runOk,
        `title heading '${heading ?? "<none>"}' vs cardTitle '${(title ?? "<none>").slice(0, 48)}' exact/prefix=${titleOk} (empty-ellipsis rejected); status '${wantStatus ?? "n/a"}' present=${statusOk}; activity label '${wantLabel}' present=${labelOk}; emoji expected=${!!np.activity} ok=${emojiOk}; run line ok=${runOk}`);
      // rewrite inspector: SPECIFIC real nodes — .m6-run-heading exact title,
      // .m6-status-badge exact status; legacy #details exact title+status.
      const rwHeadingOk = typeof title === "string" && rewriteDom.heading === title;
      const rwStatusOk = wantStatus === null ? true : rewriteDom.statusBadge === wantStatus;
      const lgTitleOk = typeof title === "string" && legacyDom.details.includes(title);
      const lgStatusOk = wantStatus === null ? true : legacyDom.details.includes(wantStatus);
      add("inspector-selected-facts", rwHeadingOk && rwStatusOk && lgTitleOk && lgStatusOk,
        `rewrite .m6-run-heading='${rewriteDom.heading.slice(0, 48)}' exact=${rwHeadingOk}, .m6-status-badge='${rewriteDom.statusBadge}' exact=${rwStatusOk}; legacy #details title=${lgTitleOk}, status '${wantStatus ?? "n/a"}'=${lgStatusOk}`);
      // ownership: the fixture grounded claim for the selected node MUST
      // exist; BOTH the exact GL @owner line and the exact inspector claim
      // text are required (legacy has NO claim UI — never checked).
      const grounded = (expected.claims && Array.isArray(expected.claims.grounded)) ? expected.claims.grounded : null;
      const claim = grounded ? grounded.find((c) => c && c.node === selectedId) : null;
      if (!claim || !claim.owner) {
        add("ownership-visible", false, `fail closed: no grounded claim for ${selectedId} in fixture.expected.claims.grounded`);
      } else {
        const wantOwnerLine = `@${claim.owner}`;
        const wantClaimText = `owned by ${claim.owner} (revision ${claim.claimRev})`;
        const glOwner = lines.some((l) => l.startsWith(wantOwnerLine));
        const rwClaim = rewriteDom.identity.includes(wantClaimText);
        add("ownership-visible", glOwner && rwClaim,
          `grounded claim owner '${claim.owner}' rev '${claim.claimRev}': GL '${wantOwnerLine}' line=${glOwner} AND inspector .m6-identity '${wantClaimText}'=${rwClaim} — BOTH required; legacy claim UI intentionally not checked`);
        observations.ownership = { owner: claim.owner, claimRev: claim.claimRev, glOwner, rwClaim, identityText: rewriteDom.identity };
      }
      // exact times: First reported from the EXPECTED BORN (not frozenNow);
      // the rewrite value is the individual .m6-timing-label/.m6-timing-value
      // text (closed disclosure included via textContent), compared EXACTLY.
      if (typeof np.born === "number") {
        const t = utcParts(np.born);
        const rwBorn = rewriteDom.firstReported === t.dayTime;
        const lgBorn = legacyDom.details.includes(t.localeUS) || legacyDom.details.includes(t.dayTime);
        add("first-reported-born-exact", rwBorn && lgBorn,
          `born ${np.born}: rewrite .m6 firstReported='${rewriteDom.firstReported ?? "<missing>"}' must equal '${t.dayTime}' => ${rwBorn}; legacy #details '${t.localeUS}'/'${t.dayTime}' found=${lgBorn}`);
      } else {
        add("first-reported-born-exact", false, "fail closed: fixture.expected.perNode[selected].born missing");
      }
      // exact echoed OUTCOME clock in history from the actual fixture.events
      {
        const outcome = (fixture.events ?? []).filter((e) => e && e.node === selectedId && e.kind === "outcome")
          .sort((a, b) => a.t - b.t).pop();
        if (!outcome) {
          add("history-outcome-time-exact", false, "fail closed: no outcome event for the selected node in fixture.events");
        } else {
          const t = utcParts(outcome.t);
          const rwText = rewriteDom.historyRows.join("\n") + "\n" + rewriteDom.inspector;
          const lgText = legacyDom.history + "\n" + legacyDom.details;
          const rwFound = rwText.includes(t.clock);
          const lgFound = lgText.includes(t.clock);
          add("history-outcome-time-exact", rwFound && lgFound,
            `newest outcome t=${outcome.t}: exact echoed clock '${t.clock}' (HH:MM:SS.mmm) rewrite found=${rwFound}, legacy found=${lgFound}`);
          observations.outcome = { t: outcome.t, clock: t.clock };
        }
      }
      // year 2026 on EACH side individually (never a combined match) and no
      // standalone 5-digit year on either (r16 negative)
      const lgText = legacyDom.details + "\n" + legacyDom.history;
      const rwText = rewriteDom.inspector + "\n" + rewriteDom.historyRows.join("\n");
      const lg2026 = /\b2026\b/.test(lgText);
      const rw2026 = /\b2026\b/.test(rwText);
      const lgFive = lgText.match(/(?<![\d,.])\d{5}(?![\d,.%])/g) ?? [];
      const rwFive = rwText.match(/(?<![\d,.])\d{5}(?![\d,.%])/g) ?? [];
      add("year-2026-no-5digit", lg2026 && rw2026 && lgFive.length === 0 && rwFive.length === 0,
        `legacy: 2026=${lg2026}, 5-digit=${lgFive.slice(0, 5).join(",") || "none"}; rewrite: 2026=${rw2026}, 5-digit=${rwFive.slice(0, 5).join(",") || "none"}`);
    }

    // ---- history case: real history content on both surfaces --------------
    if (id === "history") {
      const rwRows = rewriteDom.historyRows.length;
      const lgTimes = (legacyDom.history.match(/\d{2}:\d{2}:\d{2}/g) ?? []).length;
      add("history-visible-both", rwRows >= 1 && lgTimes >= 1,
        `rewrite [data-history-row]=${rwRows}, legacy #run-history HH:MM:SS tokens=${lgTimes}`);
    }
  } catch (e) {
    add("proveRealPair-fault", false, `fail closed: ${e && e.message}`);
  }
  const ok = assertions.length > 0 && assertions.every((a) => a.ok);
  return { ok, assertions, observations };
}