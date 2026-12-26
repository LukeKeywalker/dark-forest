// DarkForest M7 zoom-pixel oracle — REAL e2e module ([M7-ADAPTIVE-ZOOM-20261226]).
// Owner: THIS FILE ONLY (coordinator GO: compact first cut = verifyCaptionGap
// + its dependencies ONLY; the full verifyZoomPixels stays drafted at
// m7-drafts/zoom-oracle.mjs). Called with {page, runDir} during the desktop
// baseline at 100% + 65%; in the baseline flow the 65% call runs with the
// target SELECTED and the 100% call UNSELECTED; self-detects the live camera
// (settleCamera) and NEVER re-navigates/seeks. READ-ONLY probes
// (window.__dfHits) + REAL screenshots decoded with decodePngRaw — true ink
// and gap measured on the REAL forest palette, never simulated, never
// crop-created. No DOM writes/globals/forced state; NO execution in the
// authoring slot.
//
// 100% — caption/emoji gap, ONE local row-profile measurement over world
//   x~10..76, y70..98 around the tile (bg = typed fill mixed 0.27 toward
//   #000 per the guarded card shader): per-row ink sections; the bottom
//   section must start below the emoji zone (world y82 — caption ink
//   PRESENT, else FAIL: the user-Mac bug anchors the caption at relY=59
//   overlaying the emoji centre 60.5, span 40.5..80.5; the fix relY=91
//   lands the row ~86..97) and the clear consecutive rows BETWEEN the
//   caption section and the previous (emoji) section must be >= 2.
// 65% — clipped title: r1-a2 inherits the 75-char canvas assignment baked
//   with ASCII "..." truncation; at 65% the heading can overflow the
//   card-width clip window and hard-cut. Meaningful inset ink (>=4) plus
//   NO text-coloured (#e2ece7, dMax<=60) ink in edge strips — x strictly
//   INSIDE the card (the 65% baseline runs SELECTED: the white selection
//   ring lives OUTSIDE the card, so the x inset avoids it; frame #bd93d3
//   is 89 away in colour), y cropped to the title row band. Trailing dot
//   ink recorded as evidence when practical.
// Filenames: zero-padded call-order counter (sorted evidence).
import fs from "node:fs";
import path from "node:path";
import { decodePngRaw } from "../m6/pngcodec.mjs";
import { settleCamera } from "../harness/m2.mjs";

// M6GraphScene.themeOf(Palette.Forest) — the entries this module needs.
const TEXT = [226, 236, 231]; // #e2ece7 caption/title ink
const FILLS = Object.freeze([["agent:", [53, 41, 66]], ["session:", [28, 48, 69]], ["canvas:", [24, 54, 41]]]);
const fillOf = (id) => (FILLS.find(([p]) => String(id).startsWith(p)) ?? FILLS[2])[1];
const headerLight = (fill) => fill.map((c) => Math.round(c + (255 - c) * 0.09));
const dMax = (a, b) => Math.max(Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1]), Math.abs(a[2] - b[2]));
const isTextInk = (px) => dMax(px, TEXT) <= 60; // frame #bd93d3 is 89 away -> excluded
const TARGET_ID = "agent:r1-a2";
const smooth = (v, a, b) => { const t = Math.max(0, Math.min(1, (v - a) / (b - a))); return t * t * (3 - 2 * t); };

// Pixel primitives (decodePngRaw fields audited: {width, height, bpp, pixels};
// rects canvas-local CSS px scaled by img.ratio = shotWidth / canvasCssWidth).
const pxAt = (img, x, y) => { const o = (y * img.width + x) * img.bpp; return [img.pixels[o], img.pixels[o + 1] ?? 0, img.pixels[o + 2] ?? 0]; };
function rectBounds(img, r) {
  return { X0: Math.max(0, Math.round(r.x0 * img.ratio)), X1: Math.min(img.width, Math.round(r.x1 * img.ratio)),
    Y0: Math.max(0, Math.round(r.y0 * img.ratio)), Y1: Math.min(img.height, Math.round(r.y1 * img.ratio)) };
}
// Scan: counts matching pixels (ink vs bg, or classify), returns {n, extents}.
function scanRect(img, r, { bg = null, threshold = 12, classify = null } = {}) {
  let n = 0, minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
  const { X0, X1, Y0, Y1 } = rectBounds(img, r);
  for (let y = Y0; y < Y1; y += 1) {
    for (let x = X0; x < X1; x += 1) {
      const px = pxAt(img, x, y);
      if (classify ? classify(px) : bg !== null && dMax(px, bg) > threshold) {
        n += 1;
        const cx = x / img.ratio, cy = y / img.ratio;
        if (cx < minX) minX = cx; if (cx > maxX) maxX = cx;
        if (cy < minY) minY = cy; if (cy > maxY) maxY = cy;
      }
    }
  }
  return n === 0 ? { n: 0, minX: null, maxX: null, minY: null, maxY: null } : { n, minX, maxX, minY, maxY };
}
// Per-row ink profile over a rect (device rows; y reported in CSS px).
function rowInkProfile(img, r, bg, { threshold = 12 } = {}) {
  const rows = [];
  const { X0, X1, Y0, Y1 } = rectBounds(img, r);
  for (let y = Y0; y < Y1; y += 1) {
    let ink = false;
    for (let x = X0; x < X1 && !ink; x += 1) {
      if (dMax(pxAt(img, x, y), bg) > threshold) { ink = true; break; }
    }
    rows.push({ i: rows.length, y: y / img.ratio, ink });
  }
  return rows;
}
// Consecutive ink-row sections {i0, i1, y0, y1, n} (sorted by y).
function inkSections(rows) {
  const out = [];
  let cur = null;
  for (const row of rows) {
    if (row.ink) {
      if (cur === null) cur = { i0: row.i, i1: row.i, y0: row.y, y1: row.y, n: 1 };
      else { cur.i1 = row.i; cur.y1 = row.y; cur.n += 1; }
    } else if (cur !== null) { out.push(cur); cur = null; }
  }
  if (cur !== null) out.push(cur);
  return out;
}

export async function verifyCaptionGap({ page, runDir } = {}) {
  const details = [];
  const shots = [];
  const samples = { mode: null, hit: null };
  let fails = 0;
  let shotSeq = 0;
  const ok = (c, d) => { details.push(`${c ? "OK" : "FAIL"} ${d}`); if (!c) fails += 1; return !!c; };
  // Sorted filenames: zero-padded call-order counter + safe label.
  const shot = async (label) => {
    const dir = path.join(runDir, "screenshots");
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    shotSeq += 1;
    const name = `zoo-${String(shotSeq).padStart(2, "0")}-${/^[A-Za-z0-9._-]{1,40}$/.test(label) ? label : "x"}.png`;
    try {
      const buf = await page.locator("canvas.progressive-canvas").screenshot();
      fs.writeFileSync(path.join(dir, name), buf);
      shots.push(name);
      return buf;
    } catch { return null; }
  };
  try {
    if (!page || typeof runDir !== "string" || !runDir.length) {
      return { ok: false, details: ["FAIL required parameter missing: page/runDir"], samples, shots };
    }
    let cam = null;
    try { cam = await settleCamera(page, { timeoutMs: 6000, pollMs: 100 }); } catch { cam = null; }
    const scale = cam?.scale ?? null;
    const pct = scale === null ? null : Math.round(scale * 100);
    const mode = pct !== null && Math.abs(pct - 100) <= 2 ? 100
      : pct !== null && Math.abs(pct - 65) <= 2 ? 65 : null;
    ok(mode !== null, `caller already at 100% or 65% (no re-navigation): scale=${scale} pct=${pct}`);
    samples.mode = mode;
    if (mode === null) return { ok: false, details, samples, shots };
    const buf = await shot(mode === 100 ? "caption-100" : "title-65");
    const box = await page.evaluate(() => {
      const el = document.querySelector("canvas.progressive-canvas")
        || document.querySelector("[data-region='progressive'] canvas");
      if (!el) return null;
      const r = el.getBoundingClientRect();
      return { width: r.width, height: r.height };
    });
    if (!buf || !box || !(box.width > 0)) {
      ok(false, `unmeasurable (shot=${!!buf} box=${!!box})`);
      return { ok: fails === 0, details, samples, shots };
    }
    const img = decodePngRaw(buf);
    img.ratio = img.width / box.width;
    const rawHits = await page.evaluate(() => window.__dfHits);
    let hits = [];
    if (rawHits != null) {
      if (Array.isArray(rawHits)) hits = rawHits;
      else { try { const p = JSON.parse(rawHits); hits = Array.isArray(p) ? p : []; } catch { hits = []; } }
    }
    const hit = hits.find((h) => h && h.id === TARGET_ID);
    ok(!!hit, `${TARGET_ID} (Waiting/measured) hit published — baseline top, before selection`);
    if (!hit) return { ok: false, details, samples, shots };
    samples.hit = { id: hit.id, x: hit.x, y: hit.y, w: hit.w, h: hit.h, meter: hit.meter ?? null };
    const s = hit.w / 300;
    const world = (x0, y0, x1, y1) => ({ x0: hit.x + x0 * s, y0: hit.y + y0 * s, x1: hit.x + x1 * s, y1: hit.y + y1 * s });
    if (mode === 100) {
      // ONE local window (x10..76, y70..98 world) — the gap is measured from
      // the row profile itself, never created by disjoint crops.
      const tileBg = fillOf(hit.id).map((c) => Math.round(c * 0.73)); // mix(fill, #000, 0.27)
      const rows = rowInkProfile(img, world(10, 70, 76, 98), tileBg);
      const sections = inkSections(rows);
      const last = sections.length > 0 ? sections[sections.length - 1] : null;
      const prev = sections.length >= 2 ? sections[sections.length - 2] : null;
      // y0/y1 are CANVAS-ABSOLUTE CSS px (row y / img.ratio — DPR-safe at
      // any device pixel ratio; hit.y is CSS from getBoundingClientRect);
      // i0/i1 are PROFILE-RELATIVE row indices — compare the ABSOLUTE y0.
      const captionPresent = sections.length >= 2 && last.y0 >= hit.y + 82 * s;
      ok(captionPresent,
        `100%: caption ink PRESENT below emoji zone — sections=${JSON.stringify(sections.map((x) => [Number(x.y0.toFixed(1)), Number(x.y1.toFixed(1))]))} lastStart=${last ? last.y0.toFixed(1) : "none"} (need >=2 sections, bottom section y0 >= world y82; NO caption ink -> FAIL)`);
      const emojiPresent = !!prev && prev.y1 <= hit.y + 84 * s;
      ok(emojiPresent, `100%: emoji ink PRESENT above the caption (prev section y1=${prev ? prev.y1.toFixed(1) : "none"} <= world y84)`);
      // Real gap: clear consecutive rows BETWEEN the caption section and the
      // previous (emoji) section — profile indices are consecutive rows.
      const captionGap = prev !== null && last !== null ? last.i0 - prev.i1 - 1 : 0;
      ok(captionGap >= 2, `100%: clear consecutive rows between emoji and caption sections = ${captionGap} (target >=2 — real measured gap)`);
      let bestClear = 0;
      for (let i = 1; i < sections.length; i += 1) {
        const clear = sections[i].i0 - sections[i - 1].i1 - 1;
        if (clear > bestClear) bestClear = clear;
      }
      samples.caption = {
        tileBg, sections: sections.map((x) => ({ y0: Number(x.y0.toFixed(2)), y1: Number(x.y1.toFixed(2)), rows: x.n })),
        bestClearRows: bestClear, captionGapRows: captionGap,
      };
    } else {
      const z = hit.w / 300;
      const head = 32 * z * smooth(hit.w, 121, 160);
      const hl = headerLight(fillOf(hit.id));
      const titleInk = scanRect(img, { x0: hit.x + 2, y0: hit.y, x1: hit.x + hit.w - 2, y1: hit.y + head }, { bg: hl, threshold: 14 }).n;
      ok(titleInk >= 4, `65%: meaningful inset title ink (head=${head.toFixed(1)}px): n=${titleInk}`);
      // Edge strips: x strictly INSIDE the card (the 65% baseline runs
      // SELECTED — the white ring lives outside), y cropped to the title
      // row band (avoids ring/corners).
      const yTop = hit.y + head * 0.2, yBot = hit.y + head * 0.8;
      const edgeR = scanRect(img, { x0: hit.x + hit.w - 2.5, y0: yTop, x1: hit.x + hit.w, y1: yBot }, { classify: isTextInk });
      const edgeL = scanRect(img, { x0: hit.x, y0: yTop, x1: hit.x + 2.5, y1: yBot }, { classify: isTextInk });
      ok(edgeR.n <= 1 && edgeL.n <= 1, `65%: title NOT hard-cut at card edges (text ink right=${edgeR.n} left=${edgeL.n}; <=1 each)`);
      const trail = scanRect(img, { x0: hit.x + hit.w - 16, y0: yTop, x1: hit.x + hit.w - 2.5, y1: yBot }, { classify: isTextInk });
      samples.title = { titleInk, edgeRight: edgeR.n, edgeLeft: edgeL.n, trailingInk: trail.n, rightmostInkX: trail.maxX };
      if (titleInk >= 4) {
        details.push(`OK 65%: dots evidence (truncated '...' heading): trailingInk=${trail.n} rightmostX=${trail.maxX?.toFixed(1) ?? "null"} (recorded; edge inset is the hard gate)`);
      }
    }
  } catch (err) {
    fails += 1;
    details.push(`FAIL caption-gap fault: ${String(err?.message ?? err).slice(0, 220)}`);
    try { await shot("caption-fault"); } catch { /* best effort */ }
  }
  return { ok: fails === 0, details, samples, shots };
}
export default { verifyCaptionGap };