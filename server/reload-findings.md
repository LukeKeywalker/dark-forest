# `server/reload-findings.md` — missing WebSocket Ready frames in hot reload

**Author:** executor C (server owner). **Scope:** static investigation only — no sbt, builds,
tests, watchers, fixtures, or source/input edits while B holds the sole build slot. Sources:
CURRENT `server/`, `browser/`, `tools/reload/` + sanitized `target/verification/reload/*/summary.json`
only. No private logs, credentials, headers, env files, or secrets.

## F1 — The wire instrumentation does NOT trace the app socket separately from Vite HMR (confirmed)

`WS_WRAPPER` in `tools/reload/harness.mjs` replaces `window.WebSocket` and increments
`stats.opens` in the **constructor for every socket regardless of URL**; `closes` and
`live = opens - closes` (computed in `wsSnapshot`) likewise. Vite's `@vite/client` opens a
**persistent HMR WebSocket**, so it is counted too. The app socket is never isolated.

**Evidence (sanitized summaries):**
- Run `20261223T002408`: `mountCount:0`, `hasScreen:false` (the app never mounted → **no app
  socket exists**), yet `opens:1`. That single counted open can only be **Vite's HMR socket**.
- Run `20261223T003001`: `mountCount:1` (app connected exactly once, `connection:"Connecting…"`,
  no reconnect) → `opens:2` = Vite HMR + app.

**Impact:** the `live === 1` assertions — c1 (`one active server stream + subscription per tab`),
c2 (`live` after HMR remount), c6 (`live` after hot swap) — observe **≥ 2** live sockets even when
the app has exactly one stream, so they fail/mislead and the "one active stream per tab" proof is
invalid as written. Delta-based checks (`opens >`, `watchSends >`, `opens ===`/`closes ===`) remain
usable. `readyFrames` counts `"type":"ready"` messages (Vite never emits that type), so it reflects
only the app — it reads 0 solely because the app never completed a connection (F3), not because of
the conflation.

## F2 — Server-side WS path: statically correct on every traced axis (no defect found)

- **Routing:** `GET /dark-forest/stream` → `wsUpgrade` (`ServerApp.routeRequest`); known-path 405
  precedes the asset branch. Correct.
- **Origin:** `OriginGuard.check(requiredOrigin = true)` rejects `Forwarded`/`X-Forwarded-*`,
  requires a loopback `Host` host-part, and requires `Origin == http://<Host>`. `vite.config.mjs`
  sets `changeOrigin:false` precisely to preserve the loopback Host (`127.0.0.1:<vitePort>`) so the
  browser Origin (`http://127.0.0.1:<vitePort>`) matches. **No origin/routing defect.**
- **Session:** cookie → `sessionActorFromCookie` → `authenticatedUpgrade`; invalid/missing → the
  upgrade completes then `Refuse(Unauthenticated)` + close. The captured runs show **neither** a
  Refuse nor a disconnected state, so the session path was not the blocker.
- **hello / watch / Ready:** `hello` sets `helloed` and emits `welcome`; `Watch` requires `helloed`
  and a **fresh** subId. On an HMR remount the client mints a fresh `sub-<uuid>` with generation 1
  (`Model.nextGeneration` on a fresh state), so the server's "superseded/stale generation" ignore
  branch cannot fire → `startSnapshot` runs → `Opened`/`Chunk`/**`Ready`**. `Ready` is emitted into
  the bounded outbound queue and drained by the send stream; `pollStream` (windowPollMs ∪
  changeSignal) drives patches. **No server-side mechanism drops `Ready` on a healthy connection.**

## F3 — Captured symptom, and why it is not localizable from the available evidence

- `002408`: `mountCount:0, hasScreen:false, opens:1` — bundle/mount not yet working (an earlier
  iteration).
- `003001`: `mountCount:1, hasScreen:true, connection:"Connecting…", opens:2, readyFrames:0,
  lastOpenedSubId:null` — the app **mounts but never reaches `Welcome`**, so it never sends `Watch`
  and no `Ready` can arrive. The state is `Connecting` (not `Reconnecting`/`disconnected`) with
  `closes:0`, i.e. the socket did not fail closed.
- The captured runs **predate the current harness** (which added `upgrades`/`errors`/`helloSends`/
  `lastUrl`), and the wrapper conflates the app socket with Vite HMR — so the app socket's handshake
  outcome (completed? errored? still pending? server silent?) is **not recoverable** from the
  sanitized evidence. Note: an OriginMismatch 403 on upgrade would have produced error+close+
  `Reconnecting`, which is absent — so the captured failure is **not** an origin rejection.

## Smallest correction (for B — `tools/reload`; measurement-only, keeps every criterion intact)

Isolate the app socket in `WS_WRAPPER`: in `WrappedWS(url, …)`, when `String(url)` is **not** the
app stream (e.g. `!String(url).includes("/dark-forest/stream")`), return the native socket
**unwrapped and uncounted** (or keep per-URL stats and report the app-stream subset). Then:
1. `opens`/`closes`/`live`/`readyFrames` reflect the app socket alone → the `live === 1` assertions
   become valid and the "one active stream per tab" proof is sound.
2. The already-collected `upgrades`/`errors`/`helloSends`/`lastUrl` isolate the app socket's
   handshake, making the `Connecting` stall diagnosable (upgrade pending vs. error vs. server
   silent after `hello`).

This changes no app/server behavior and no acceptance criterion.

## Server status

No server-side defect identified in the upgrade / origin / routing / hello / watch / Ready path;
**no server edit is warranted or made.** If isolating the instrumentation shows the app socket's
upgrade failing for a server-side reason (e.g. the proxy rewriting `Host` → `OriginMismatch` 403 on
upgrade, or the server not answering `hello`), I will describe the precise server-side correction
for the coordinator's authorization **before** editing — not while B runs.