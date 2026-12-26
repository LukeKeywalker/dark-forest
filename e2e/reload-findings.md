# E2E ↔ reload comparison findings (static investigation for B)

**Author:** executor D (`cbe0a680-ad87-5570-b942-6e2f9d328599`). **Date:** 2026-12-23.
**Scope:** STATIC comparison of the working 39/39 Playwright e2e setup against B's
`./verify reload` hot-reload harness. No tests, builds, servers, browsers, scripts or
fixtures were run for this document; sources and the sanitized run summaries under
`target/verification/reload/*/summary.json` only. **No e2e/ file was changed; all
acceptance assertions stay intact.** B remains the sole build holder.

## 1. Side-by-side of the two setups

| Aspect | e2e (working, 39/39) | reload (B's harness) | Verdict |
|---|---|---|---|
| Page origin | `http://127.0.0.1:<serverPort>` — the REAL server serves page, JS, API and WS same-origin (`DF_ASSET_ROOT=browser/web`) | `http://127.0.0.1:<vitePort>` — Vite serves page/JS; only `/dark-forest/{test-session,login,stream,live,ready,ingest}` are proxied to `127.0.0.1:<serverPort>` | Different by design; both loopback-only |
| Base path | `/dark-forest/` (the real user path; server-served) | **root `/`** — `page.goto(viteUrl + "/")` (harness.mjs `newBrowser`); `/dark-forest/` HTML is served by the shell middleware but its relative assets 404 (finding F3) | Discrepancy (latent, F3) |
| App WS URL | `ws://127.0.0.1:<serverPort>/dark-forest/stream` (built from `location.host`, browser `Main.scala:25-27`) — direct to server | `ws://127.0.0.1:<vitePort>/dark-forest/stream` — through Vite's `ws:true` proxy | Same path; the proxy adds a SECOND same-origin socket (HMR) |
| Extra page sockets | none (no Vite in the e2e path) | Vite HMR socket `ws://127.0.0.1:<vitePort>/?token=<dev-token>` subprotocol `"vite-hmr"` (vite 6.3.5 client, `client.mjs:802-805`) + possible `vite-ping` socket (`client.mjs:1035`) | Counters must filter by URL (finding F2) |
| Upgrade headers | Host == Origin == `http://127.0.0.1:<serverPort>` | proxy `changeOrigin:false` keeps Host == Origin == `127.0.0.1:<vitePort>`; `OriginGuard` compares `Origin == http://<Host>` (port included; loopback checked on host part only) → passes | OK — but see F4 (do not flip `changeOrigin`) |
| Login/session | Node `fetch` POST `/dark-forest/test-session` to the SERVER origin; `df_session` extracted; `context.addCookies` BEFORE `goto` (browser.mjs:35-70) | `ctx.request.post` to the same route THROUGH the proxy; cookie lands in the context jar automatically; then `goto` | Equivalent: both authenticate before first navigation; both use C's real route |
| Init scripts | e2e uses one interceptor only on the stale-owner tab (result-frame hold; wires its OWN `addEventListener("message")` dispatch) | `WS_WRAPPER` on every page (counters + `delayResult` ack-loss) — **never wires message dispatch** (finding F1) | reload wrapper is broken (F1) |
| Readiness | server `/dark-forest/ready` polled (server.mjs:94-100); per page: `.darkforest-screen` + `[data-connection="connected"]` + `[data-node=<target>]` | server `/ready` direct (90s) → Vite `/` (60s) → per page `[data-node]` (45s) with rich diag dump | Reasonable; `[data-node]` requires real window frames, so it is a valid stream-liveness gate |
| Listener timing | selector-based waits | `console`/`pageerror`/`framenavigated` listeners and `addInitScript` are all attached BEFORE `goto` | Correct — no timing gap found |

## 2. B's WS instrumentation: HMR socket vs app socket

`WS_WRAPPER` replaces `window.WebSocket` before any page script, so it wraps EVERY
socket the page creates: the app's `/dark-forest/stream` socket AND Vite's own HMR
socket(s) (same origin+port, distinguished only by URL `?token=…` and subprotocol
`"vite-hmr"`). The wrapper does not filter by URL:

- `stats.opens` / `stats.upgrades` / `stats.closes` count HMR sockets too;
- `live = opens - closes` (harness.mjs:318, 453) is therefore ≥ 2 in steady state;
- `delayResult`/frame counters would also see HMR frames — harmless today only
  because Vite frame types never contain `"type":"opened|ready|result|receipt|refuse"`.

Evidence from the sanitized summaries:
- `20261223T002408`: `mountCount:0`, app never mounted, yet `ws.opens:1` — that one
  open is the HMR socket.
- `20261223T003341`: `mountCount:1`, `opens:2, upgrades:2, closes:0` — HMR + app.

## 3. Findings (ranked) with smallest corrections

### F1 — CRITICAL: the wrapper never delivers received frames to the app (frame starvation)
The `set` trap stores the wrapped handler as `target.__dfWrappedOnMessage` and
returns — it never assigns `target.onmessage` and never registers a
`message` listener on the real socket (`harness.mjs`, WS_WRAPPER `set` trap). The
`get` trap only exposes the wrapper for READS; nothing ever dispatches to it.
So every incoming frame hits a real socket with zero message listeners and is
silently dropped.

Causal chain, fully consistent with the last run (`20261223T003341` diag):
socket opens (`upgrades:2`) → app sends `hello` (the `send` trap works) → server
answers `welcome` → dropped → app never processes Welcome → `sendWatch()` is only
called from the Welcome handler (ForestApp.scala:350-354) → `watchSends:0` →
no opened/chunk/ready frames → no `[data-node]` rows → 45s timeout. The diag's
`connection:"reconnecting"` is just the initial `Connecting` render
(ForestApp.scala:119), consistent with `closes:0, errors:0` — no reconnect loop.

**Smallest correction (one line):** in the `set` trap, after building the handler:

```js
target.__dfWrappedOnMessage = (event) => { /* …unchanged counting/delay logic… */ };
target.onmessage = target.__dfWrappedOnMessage;   // ← ADD: real dispatch wiring
return true;
```

(Self-replacing on re-set; no listener accumulation. The e2e interceptor uses the
same explicit-wiring pattern — `ws.addEventListener('message', …)` calling the
inner handler — which is exactly what is missing here.)

### F2 — HIGH: HMR socket poisons the wire counters; `live === 1` can never hold
`c1` asserts `s.live === 1` (harness.mjs:473), `c2` asserts `s.live === 1` and
`opens > before` (528-529), and the shared `wsLive` helper (318-320) feeds other
checks — but `live = opens - closes` counts the always-open HMR socket, so with
one app stream `live` is 2 (evidence in §2). `c6`'s `opens/closes` equality
(615) is also exposed to any HMR socket churn (e.g. `vite-ping`/fallback sockets,
client.mjs:814-835, 1035).

**Smallest correction:** classify once in `WrappedWS` and gate every counter:

```js
let urlStr = ""; try { urlStr = String(url); } catch {}
const isStream = urlStr.includes("/dark-forest/stream");   // excludes vite-hmr (?token=) and vite-ping
if (isStream) stats.opens += 1;
// and inside the close listener: if (isStream) stats.closes += 1;
```

Optionally gate `delayResult` arming on `isStream` too (the app stream is the only
source of `result` frames; this just makes the invariant explicit).

### F3 — MEDIUM (latent): the `/dark-forest/` login landing serves HTML whose assets 404
The shell middleware rewrites exactly `/dark-forest`, `/dark-forest/`,
`/dark-forest/index.html` to `/index.html` (vite.config.mjs). From that document,
the relative `./main.js`, `./dist/main.js`, `./style.css` resolve to
`/dark-forest/main.js` etc., which Vite resolves under `browser/web/dark-forest/`
→ 404 (module-script requests do not get the HTML fallback). The harness sidesteps
this by navigating to root `/`, so it never bites today — but the config comment
"login always lands inside the HMR shell" is not true for assets: a user landing
on `/dark-forest/` after the server login redirect would get an empty page.

**Smallest correction:** in the middleware, for GET/HEAD paths under
`/dark-forest/` that are NOT one of the six proxied prefixes, strip the prefix:

```js
const PROXY_PREFIXES = ["/dark-forest/test-session", "/dark-forest/login",
  "/dark-forest/stream", "/dark-forest/live", "/dark-forest/ready", "/dark-forest/ingest"];
if (url.startsWith("/dark-forest/") && !PROXY_PREFIXES.some((p) => url.startsWith(p))) {
  req.url = url.slice("/dark-forest".length) || "/";
}
```

Optionally add one check that navigates to `/dark-forest/` (the login-redirect
target) and waits for `[data-node]`, pinning the landing path.

### F4 — KEEP AS-IS (do not "fix"): `changeOrigin:false` is load-bearing
`OriginGuard` (server OriginGuard.scala) rejects if `Origin != http://<Host header>`
(port INCLUDED in the comparison; the loopback allow-list checks the host part
only) and rejects any `Forwarded*` header. The proxy's `changeOrigin:false` is
what keeps Host == Origin == `127.0.0.1:<vitePort>` so the check passes. Flipping
it to `true` would send Host `127.0.0.1:<serverPort>` against Origin
`http://127.0.0.1:<vitePort>` → `OriginMismatch` → WS upgrade 403. The harness's
`DF_ALLOWED_HOSTS="127.0.0.1,localhost"` is redundant (loopback is built in) but
harmless.

### F5 — MINOR notes (no action required)
- `delayResult`'s held-frame delivery closure captures the handler `value` at
  set-time; if `onmessage` were re-set on the same socket before delivery, the
  held frame would go to the stale handler. The app sets `onmessage` once per
  socket, so this is theoretical; with F1's fix, delivering via
  `target.__dfWrappedOnMessage` at fire time would remove the edge entirely.
- Default `delayMs` is 60000; the timer can outlive the check — harmless.
- Early runs `20261222T232031` / `20261223T001846` failed in agent-rpc readiness
  (`ECONNRESET`/`EPIPE`) — unrelated to the WS wrapper and superseded by later
  runs. `20261223T002408` additionally showed a mount-time Scala.js
  `UndefinedBehaviorError`; later runs mount fine (`mountCount:1`), so the current
  blocker is F1, not that.

## 4. Recommendation for B (order of application)

1. Apply **F1** (one line) — restores frame delivery; the `[data-node]` timeouts
   in the last three runs should clear.
2. Apply **F2** (URL-scoped counters) — otherwise `c1`/`c2` `live === 1` still
   fails on the HMR socket even after F1.
3. Consider **F3** (middleware prefix strip + optional landing check) — latent
   today, real for the login-redirect flow the config comment promises.
4. Leave **F4** exactly as is; note **F5** for awareness.

D's e2e suite is untouched by this investigation and remains the working
reference: direct same-origin serving, cookie-before-navigation login, init
script with explicit dispatch wiring, and readiness gated on real stream frames
(`[data-connection="connected"]` + `[data-node]`). Nothing in the e2e setup needs
to change for reload to work.
