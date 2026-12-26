/**
 * CONNECTION GATE (A16/A17) — fail-closed, LATCHED connection health facts
 * for BOTH real frontends. Single source of truth for "is this pair
 * actually connected RIGHT NOW, and was it ever unhealthy since ready?".
 *
 * Root cause kept on record: the 095029Z pair showed
 * `Connection refused: badRequest` on the rewrite side while structural
 * assertions passed. Source-verified: `M2Codec.scala:360-376`
 * `decodeHistoryRow` requires `data` to be a JSON object; an undecodable
 * frame drives `ProtocolClient.scala:166-173`
 * `Model.ConnectionState.Refused("badRequest")`, and the rewrite exposes the
 * EXACT state text in the visible `[data-connection]` DIV
 * ("Connection refused: badRequest"), while `[data-notice]` carries unrelated
 * notices and must NOT be used as the refusal probe.
 *
 * Health facts (EXACT, never ambiguous):
 *  - legacy   `#connection` textContent EXACTLY "Live" → healthy.
 *             Initial "Connecting…" tolerated ONLY before first ready;
 *             missing / unknown / any other text → unhealthy (fail-closed).
 *  - rewrite  `[data-connection]` attribute EXACTLY "connected" AND its
 *             visible textContent EXACTLY "Live" → healthy. Legit initial
 *             state: attr "reconnecting"/"connecting", text "Connecting…",
 *             tolerated ONLY before first ready. Explicit refusal text
 *             (e.g. "Connection refused: badRequest") is NEVER ok, even
 *             pre-ready. Missing element / ambiguous state → unhealthy.
 *
 * LATCHING (irreversible, independent of bounded history):
 *  `watchHealth(page, side)` — call BEFORE page.goto — installs ONE
 *  self-contained watcher on the whole `document` at document-start:
 *  MutationObserver (subtree, characterData, childList, attributes with
 *  `attributeOldValue` so SYNCHRONOUS relevant transients are caught via the
 *  record oldValue vs current value) + bounded 250ms tick. Once ready, the
 *  FIRST later non-ready sample is stored irreversibly in `firstFailure`
 *  (never evicted — the bounded log is detail-only). `everReady` is stored
 *  as a flag, also never evicted. `connectingPending` NEVER counts as
 *  healthy at requireHealthy: only exact live/connected states pass.
 *
 * Transport backstop (node side, no app/network monkeypatches):
 *  page `requestfailed` / SSE `requestfinished` / page `close` events are
 *  recorded; a CLOSED transport with a stale-but-healthy DOM fails the gate
 *  ("no tolerance of closed transport while DOM stale").
 *
 * Public interface (coordinator/L):
 *   await watchHealth(page, "legacy" | "rewrite")          // before goto
 *   await requireHealthy(page, side, phase)                // throws unhealthy
 *   await requireHealthy(page, side, phase, { soft: true }) // returns facts
 *   readHealth(page, side) / readHealthLog(page)           // raw facts
 */

/** A17: page→side mark set by watchHealth; settleScreenshot gates around
 *  EACH screenshot using it (capture + matrix share the same pages). */
export const PAGE_SIDE = new WeakMap();

/** Page-context health read (self-contained; stringified by Playwright —
 *  NO outer-scope identifiers may be referenced). A18: single source of
 *  truth for one read; the watcher carries the same logic inline. */
function readHealthInPage(side) {
  if (side === "legacy") {
    const els = document.querySelectorAll("#connection");
    if (els.length !== 1) return { state: "ambiguous", detail: `#connection count=${els.length}` };
    const el = els[0];
    const st = getComputedStyle(el);
    const visible = st.display !== "none" && st.visibility !== "hidden" && el.getClientRects().length > 0;
    const text = el.textContent.trim();
    if (!visible) return { state: "unknown", detail: "#connection not rendered (display/visibility/rects)" };
    if (text === "Live") return { state: "live", detail: text };
    if (/^connecting/i.test(text)) return { state: "connecting", detail: text };
    if (/refused|badRequest/i.test(text)) return { state: "refused", detail: text };
    return { state: "unknown", detail: text };
  }
  const els = document.querySelectorAll("[data-connection]");
  if (els.length !== 1) return { state: "ambiguous", detail: `[data-connection] count=${els.length}` };
  const el = els[0];
  const st = getComputedStyle(el);
  const visible = st.display !== "none" && st.visibility !== "hidden" && el.getClientRects().length > 0;
  const attr = el.getAttribute("data-connection");
  const text = (el.textContent ?? "").trim();
  if (!visible) return { state: "unknown", detail: "[data-connection] not rendered (display/visibility/rects)" };
  if (/refused|badRequest/i.test(text)) return { state: "refused", detail: text };
  if (attr === "connected" && text === "Live") return { state: "connected", detail: `attr=${attr} text=${text}` };
  if (attr === "reconnecting" || attr === "connecting" || /^connecting/i.test(text)) {
    return { state: "connecting", detail: `attr=${attr} text=${text}` };
  }
  return { state: "unknown", detail: `attr=${attr} text=${text}` };
}

/** Read the CURRENT health fact of one side. A18: prefers the single
 *  watcher read (snapshot); falls back to the self-contained inline reader
 *  only when no watcher is installed. */
export async function readHealth(page, side) {
  if (side !== "legacy" && side !== "rewrite") throw new Error(`side must be legacy|rewrite: ${side}`);
  const snap = await page.evaluate(() => (window.__dfHealthWatch ? window.__dfHealthWatch.snapshot() : null))
    .catch(() => null);
  if (snap && snap.watched && snap.side === side) return snap.current;
  return page.evaluate(readHealthInPage, side);
}

/** Read the bounded watcher log (detail-only; latches live on the watcher). */
export async function readHealthLog(page) {
  return page.evaluate(() => (window.__dfHealthWatch?.log ?? []));
}

/**
 * Install the single self-contained health watcher BEFORE page.goto.
 * Observes the WHOLE document from document-start; never mutates app state.
 */
export async function watchHealth(page, side) {
  if (side !== "legacy" && side !== "rewrite") throw new Error(`side must be legacy|rewrite: ${side}`);
  PAGE_SIDE.set(page, side);
  // Node-side transport backstop (no monkeypatches; event listeners only).
  // A18: REAL page transport must be seen (SSE /legacy/events request +
  // WebSocket on the fake); ANY ws close/socketerror or SSE requestfailed on
  // /legacy/events rejects the pair EVEN IF the DOM still reads Live.
  // Unrelated resources are ignored; only bounded reasons are stored (never
  // full URLs); close events after final evaluation/teardown are irrelevant
  // because gates run before teardown.
  const backstop = [];
  const faults = [];
  page.__m6TransportBackstop = backstop;
  page.__m6TransportFaults = faults;
  let sseRequested = false;
  let wsSeen = false;
  page.on("request", (req) => {
    if (req.url().includes("/legacy/events")) sseRequested = true;
  });
  page.on("requestfailed", (req) => {
    if (!req.url().includes("/legacy/events")) return;
    const reason = req.failure()?.errorText ?? "failed";
    backstop.push({ type: "sse-requestfailed", reason: String(reason).slice(0, 120) });
    faults.push({ type: "sse-requestfailed", reason: String(reason).slice(0, 120) });
  });
  page.on("requestfinished", (req) => {
    if (req.url().includes("/legacy/events")) backstop.push({ type: "sse-finished", reason: "stream ended" });
  });
  // WebSocket events are PAGE-level in Playwright 1.65 (types.d.ts Page
  // 'websocket'); ws close or socketerror on the fake stream is a transport
  // fault even if the DOM reads Live.
  try {
    page.on("websocket", (ws) => {
      wsSeen = true;
      ws.on("close", () => {
        backstop.push({ type: "ws-close", reason: "websocket closed" });
        faults.push({ type: "ws-close", reason: "websocket closed" });
      });
      ws.on("socketerror", (err) => {
        const reason = String(err?.message ?? err ?? "socketerror").slice(0, 120);
        backstop.push({ type: "ws-socketerror", reason });
        faults.push({ type: "ws-socketerror", reason });
      });
    });
  } catch { /* emitter unsupported: DOM facts + SSE backstop still apply */ }
  page.on("close", () => backstop.push({ type: "page-closed", reason: "page closed" }));
  // Expose the seen-facts to the in-page snapshot consumer (node-side merge).
  page.__m6TransportSeen = () => ({ sseRequested, wsSeen });

  await page.addInitScript(({ sd }) => {
    const read = () => {
      const els = document.querySelectorAll(sd === "legacy" ? "#connection" : "[data-connection]");
      if (els.length !== 1) return { state: "ambiguous", detail: `status element count=${els.length}` };
      const el = els[0];
      const st = getComputedStyle(el);
      // Visible = laid out and not display/visibility hidden; a dialog
      // OVERLAY does not hide the background status element (computed
      // styles stay visible), so overlays never count as hidden here.
      const visible = st.display !== "none" && st.visibility !== "hidden" && el.getClientRects().length > 0;
      const text = (el.textContent ?? "").trim();
      if (!visible) return { state: "unknown", detail: "status element not rendered (display/visibility/rects)" };
      if (sd === "legacy") {
        if (text === "Live") return { state: "live", detail: text };
        if (/^connecting/i.test(text)) return { state: "connecting", detail: text };
        if (/refused|badRequest/i.test(text)) return { state: "refused", detail: text };
        return { state: "unknown", detail: text };
      }
      const attr = el.getAttribute("data-connection");
      if (/refused|badRequest/i.test(text)) return { state: "refused", detail: text };
      if (attr === "connected" && text === "Live") return { state: "connected", detail: `attr=${attr} text=${text}` };
      if (attr === "reconnecting" || attr === "connecting" || /^connecting/i.test(text)) {
        return { state: "connecting", detail: `attr=${attr} text=${text}` };
      }
      return { state: "unknown", detail: `attr=${attr} text=${text}` };
    };
    const watch = {
      side: sd,
      installedAt: Date.now(),
      ready: false,
      firstFailure: null, // IRREVERSIBLE latch — never evicted
      log: [],            // bounded, detail-only
    };
    window.__dfHealthWatch = watch;
    const statusEl = () => (sd === "legacy"
      ? document.querySelector("#connection")
      : document.querySelector("[data-connection]"));
    const sample = (why) => {
      let cur;
      try { cur = read(); } catch { cur = { state: "missing", detail: "evaluate failed" }; }
      if (cur.state === "live" || cur.state === "connected") watch.ready = true;
      // A18: latch a failure when (a) already ready and now non-ready, OR
      // (b) an EXPLICIT refusal at ANY time (pre-ready refusal is never ok).
      else if (!watch.firstFailure && (watch.ready || cur.state === "refused")) {
        watch.firstFailure = { t: Date.now(), why, state: cur.state, detail: cur.detail };
      }
      watch.log.push({ t: Date.now(), why, state: cur.state, detail: cur.detail });
      if (watch.log.length > 60) watch.log.splice(0, watch.log.length - 60);
      return cur;
    };
    // A18: synchronous post-ready blips are caught from the MUTATION RECORDS
    // themselves (oldValue / removedNodes), not by re-reading the final
    // repaired value. The legitimate FIRST Connecting → Live transition
    // happens pre-ready and is never latched (watch.ready false).
    const latchFromRecord = (r) => {
      if (!watch.ready || watch.firstFailure) return;
      const el = statusEl();
      if (r.type === "attributes" && r.attributeName === "data-connection" &&
          r.oldValue !== null && r.oldValue !== "connected" && el && el.getAttribute("data-connection") !== r.oldValue) {
        watch.firstFailure = { t: Date.now(), why: "attr-blip", state: "attr-blip", detail: `oldValue=${r.oldValue}` };
        return;
      }
      if (r.type === "characterData" && r.oldValue !== null && r.oldValue !== undefined &&
          r.target.nodeType === 3 && el && el.contains(r.target) && r.oldValue.trim() !== "Live" &&
          r.oldValue.trim() !== "") {
        watch.firstFailure = { t: Date.now(), why: "char-blip", state: "char-blip", detail: `oldValue=${r.oldValue.trim().slice(0, 80)}` };
        return;
      }
      if (r.removedNodes && r.removedNodes.length) {
        const inStatus = r.target && r.target.nodeType === 1 && el &&
          (r.target === el || el.contains(r.target));
        if (inStatus) {
          for (const n of r.removedNodes) {
            const txt = (n.textContent ?? "").trim();
            if (n.nodeType === 3 && txt && txt !== "Live") {
              watch.firstFailure = { t: Date.now(), why: "removed-text", state: "removed-text", detail: txt.slice(0, 80) };
              return;
            }
          }
        }
      }
    };
    watch.snapshot = () => ({
      watched: true,
      side: sd,
      current: sample("snapshot"),
      everReady: watch.ready,
      firstFailure: watch.firstFailure,
      log: watch.log.slice(-40),
    });
    sample("init"); // pre-mount: missing/connecting are NOT latched (not ready, not refused)
    // WHOLE-document observer from document-start; attributeOldValue +
    // characterDataOldValue catch synchronous relevant transients.
    const target = document.documentElement || document;
    const obs = new MutationObserver((records) => {
      for (const r of records) latchFromRecord(r);
      sample("mutation");
    });
    obs.observe(target, {
      subtree: true, childList: true, characterData: true,
      attributes: true, attributeFilter: ["data-connection", "data-notice"],
      attributeOldValue: true, characterDataOldValue: true,
    });
    setInterval(() => sample("tick"), 250); // bounded cadence, real readouts only
  }, { sd: side });
}

/**
 * Fail-closed health check at a named phase.
 * UNWATCHED pages, side mismatch, missing/unknown/refused/ambiguous states,
 * any irreversible firstFailure latch, and closed-transport-with-stale-DOM
 * are ALL failures. `connectingPending` NEVER counts as healthy here.
 * Throws by default (hard gate, e.g. L's motion.mjs); soft returns facts.
 */
export async function requireHealthy(page, side, phase, { soft = false } = {}) {
  if (!phase || typeof phase !== "string") throw new Error("phase must be a non-empty string");
  if (side !== "legacy" && side !== "rewrite") throw new Error(`side must be legacy|rewrite: ${side}`);
  const snap = await page.evaluate(() => (window.__dfHealthWatch ? window.__dfHealthWatch.snapshot() : null))
    .catch(() => null);
  const backstop = page.__m6TransportBackstop ?? [];
  const faults = page.__m6TransportFaults ?? [];
  const seen = typeof page.__m6TransportSeen === "function" ? page.__m6TransportSeen() : { sseRequested: false, wsSeen: false };
  if (!snap || !snap.watched || snap.side !== side) {
    const err = new Error(`connection gate (${side}, ${phase}): unwatched or side mismatch`);
    const result = { ok: false, side, phase, state: "unwatched", detail: "watchHealth not installed or side mismatch", latched: null, everReady: false };
    err.health = result;
    if (!soft) throw err;
    return result;
  }
  const current = snap.current;
  const healthyState = current.state === "live" || current.state === "connected";
  // A18: real page transport must be SEEN (SSE request + WebSocket), and any
  // transport fault (ws close/socketerror, SSE requestfailed) rejects the
  // pair EVEN IF the DOM reads Live. sse-finished/page-closed also reject a
  // stale-but-healthy DOM. Pre-ready connecting is not a fault.
  const transportFault = faults.length > 0 ? faults[0] : null;
  const transportStale = healthyState && (transportFault !== null ||
    backstop.some((b) => b.type === "sse-finished" || b.type === "page-closed"));
  const transportMissing = side === "legacy" ? !seen.sseRequested : !seen.wsSeen;
  const ok = healthyState && !snap.firstFailure && !transportFault && !transportStale && !transportMissing;
  const result = {
    ok, side, phase, state: current.state, detail: current.detail,
    latched: snap.firstFailure, everReady: snap.everReady,
    connectingPending: current.state === "connecting" && !snap.everReady,
    transportFault, transportStale, transportMissing, seen,
  };
  if (!ok && !soft) {
    const err = new Error(`connection gate (${side}, ${phase}): ${JSON.stringify(result)}`);
    err.health = result;
    throw err;
  }
  return result;
}

export { readHealthInPage };