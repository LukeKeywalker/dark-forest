# M5 isolated demo mode — [M5-DEMO-CREATOR-20261224-0859] decision 1 (contract + implementation record)

> **Worker L1 (demo server + Scala/Laminar tab mode).** This file is the DEFINITIVE
> API/DOM/selector contract for the isolated Dark Forest demo account picker, landed
> together with the implementation. It is a contract for the later Playwright case
> worker (M) and for review — nothing here is operational authorization.
>
> **This is NOT authentication.** External IdP is DEFERRED. The picker is a
> dCFO-style *isolated mock demo identity* for the Dark Forest demo only; the private
> deployment stays fail-closed with NO picker fallback (decision 1, retained by
> [M5-CANVAS-OWNER-20261224-0901]). Canvas-side ownership enforcement
> ([M5-CANVAS-OWNER-20261224-0901]) is INDEPENDENT, REQUIRED and BLOCKED (N
> workstream); the demo picker has NO Canvas integration and performs NO Canvas
> action.

## 1. Mode gate — `DF_DEMO_MODE`

| surface | behavior |
| --- | --- |
| `Main` / `ServerConfig.fromEnv` | `DF_DEMO_MODE` ABSENT or blank ⇒ demo DISABLED (frozen default, byte-identical M1–M4 behavior). Exactly `synthetic` ⇒ demo ENABLED. ANY other value ⇒ startup configuration error, REFUSED (raw value never echoed). |
| `PrivateMain` | ANY `DF_*` key outside `{DF_PRIVATE_MODE, DF_PRIVATE_ORIGIN}` — including `DF_DEMO_MODE` — REFUSES startup via the existing inherited-control gate (`PrivateConfig.fromEnv`; closed refusal, names/values never echoed). The private route table additionally 404s EVERY `/dark-forest/demo*` path for EVERY method (`PrivateRemovedTails` includes `demo`, plus an explicit all-demo-tails 404 case; no picker fallback). The private runtime NEVER serves demo APIs. D4 fail-closed behavior preserved; `PrivateMain.scala` itself is NOT edited — the existing gate already covers it. |
| `ServerDeps.privateRuntime` present | demo routes are unreachable: `ServerApp.routeRequest` dispatches to the private table first; the demo cases live only in the frozen (non-private) table. Fail closed if `privateRuntime` is `Some`. |

Config field: `ServerConfig.demoModeEnabled: Boolean = false` (trailing default; every
existing construction site — `PrivateMain.toServerConfig`, test harnesses — keeps
compiling and stays disabled).

## 2. Predefined demo accounts (server-recognized allowlist ONLY)

| choice | display name | role label | server actor (SyntheticSeed) | real grants (normal server Membership/permissions — NOT derived from the picker) |
| --- | --- | --- | --- | --- |
| `ana` | Ana | worker | `ana` | Read, Claim, Plant, Manage in `oak` |
| `ben` | Ben | worker | `ben` | Read, Claim, Plant, Manage in `oak` |
| `rae` | Rae | read-only | `rae` | Read in `oak` |

The role label is a DISPLAY string only. The server session actor is derived from the
allowlisted account choice ONLY — never from a raw request actor, header, cookie, URL
field or client-provided role. Permissions come from the normal server
Membership/permissions path (the frozen store policy); the demo adds NO grant logic.

## 3. HTTP API (exists ONLY when `demoModeEnabled` AND no private runtime)

### 3.1 `GET /dark-forest/demo` and `GET /dark-forest/demo/` — demo shell

- 200 `text/html`, server-rendered self-contained shell (no external assets).
- **Server marker consumed at mount:** `<meta name="darkforest-demo-mode"
  content="synthetic">`. The browser module checks this marker in `Mounts.mount`;
  WITHOUT the marker (normal index, private index, Vite dev shell) there is NO picker,
  NO demo request and NO subprotocol — the normal/private/dev stack is untouched.
- Same-origin assets under `/dark-forest/`: `style.css` and `main.js` (which imports
  `./dist/main.js`). If `assetRoot` is unset ⇒ 503 `{"error":"assetsNotConfigured"}`
  (the frozen asset discipline).
- Visible notice: `demo only / not authentication`.
- **L3 — demo surface INACTIVE (mode absent OR registry absent — the gate is config AND
  registry):** `/dark-forest/demo` and ALL its children answer 404 for EVERY method
  (body-carrying POST included) through `respondAfterDrain` BEFORE the asset fallback —
  the drained body keeps strict HTTP clients from aborting mid-response (the documented
  RST family), and NO asset/picker fallback ever exists for the demo subtree. (With
  demo mode ON the contract paths own their shapes; wrong methods on known demo paths
  keep the 405 discipline; unknown demo children 404 drained.)

### 3.2 `POST /dark-forest/demo/session` — binding exchange

Origin-guarded (the frozen `OriginGuard.check` with `requiredOrigin = true`: missing or
mismatched `Origin` ⇒ 403 `forbiddenOrigin`; forwarded headers ⇒ 403), per-peer bounded
rate limit (429), `Content-Type: application/json` required (415 otherwise), body
bounded to 512 bytes (413 otherwise).

Request body — STRICT: a JSON object with EXACTLY ONE key `account`:

```json
{"account": "ana"}
```

- value must be one of `ana` / `ben` / `rae` (exact, case-sensitive); anything else
  ⇒ 400.
- ANY extra key — including `role`, `actor`, `binding`, `tab` — ⇒ 400 (role/actor
  injection is impossible by construction; there is no field that could carry it).
- **DUPLICATE JSON keys refuse (L2 hardening):** ujson COLLAPSES duplicate member
  names silently, so the RAW text is scanned string-aware for repeated object member
  names BEFORE the parsed shape check (`DemoBodyGuard.hasDuplicateObjectKeys`); a
  repeated `account` key (in any whitespace/escape form) ⇒ 400.
- non-object / malformed JSON ⇒ 400.
- NO `Set-Cookie` on ANY demo response shape (200/400/403/413/415) — the demo has no
  cookie path.

Success 200 (JSON, NO `Set-Cookie`, NO storage write server-side):

```json
{"binding":"dfdemo-<32 lowercase hex>","account":"ana","actor":"ana","role":"worker","expiresIn":1800}
```

- **L2 hardening — the BINDING response carries `Cache-Control: no-store` and
  `X-Content-Type-Options: nosniff`:** a ticket must never be cached or sniffed.
  **L3 fix — the headers are APPENDED with `putHeaders`:** `withHeaders` REPLACES the
  whole header set and would clobber the `application/json` Content-Type set by the
  `json()` helper; `putHeaders` preserves it (the success response is
  `application/json` + `no-store` + `nosniff`, asserted by DemoRoutesSpec).
- `binding` is a server-issued, in-memory-only, bounded, OPAQUE synthetic binding in a
  DISTINCT demo namespace (prefix `dfdemo-`). It is returned ONLY in this response
  body — NEVER in a URL, NEVER logged, NEVER in `Set-Cookie`, never in any browser
  storage (the client holds it in memory only, for the WS upgrade header).
- Mandatory expiry: `expiresIn` seconds (default 1800; the registry is bounded and
  purges expired entries).
- `actor`/`role` in the response are the SERVER-derived allowlist values (echo of the
  server decision, not a client input).

### 3.3 `GET /dark-forest/demo/stream` — dedicated demo WebSocket upgrade

- Frozen origin gate with `requiredOrigin = true` (403 on mismatch/missing).
- **Actor resolution is server-side ONLY**, from the ephemeral WS subprotocol channel:
  the browser opens `new WebSocket(url, ["dfdemo-<token>"])`; the server reads the
  request's `Sec-WebSocket-Protocol` header. Requirements:
  - the header must be PRESENT, EXACTLY ONE value, matching `dfdemo-` + 32 lowercase
    hex characters;
  - the token must resolve in the in-memory demo binding registry, UNEXPIRED;
  - the selected subprotocol is echoed in the 101 response
    (`Sec-WebSocket-Protocol` response header — http4s Ember emits `ctx.headers`, so
    the demo upgrade adds the raw header via `WebSocketBuilder2.withHeaders`; the real
    protocol/normal socket path never calls this and is untouched);
  - on success the session actor is the allowlist actor for the bound account and the
    socket expiry is the BINDING expiry (mandatory — an unbounded demo socket cannot
    exist).
- Missing / duplicate / malformed / unknown / expired binding ⇒ HTTP 401
  `{"error":"demoBindingRequired"}` BEFORE any upgrade. There is NO cookie fallback,
  NO label fallback, NO `df_session` consultation, no query-parameter ticket: a valid
  `df_session` cookie on the demo path is IGNORED (the demo socket authenticates
  solely from the binding).
- **L3 — the REGISTRY KEY is the RAW subprotocol value:** `issue` stores
  `sha256(full raw token)` (`dfdemo-...`), so the upgrade's grammar gate
  (`parseSubprotocol`) and the registry lookup MUST both use the RAW header value —
  resolving the prefix-STRIPPED body could never match an issued entry (every upgrade
  would 401). Fixed in `demoWsUpgrade`; the grammar gate is unchanged.
- Wrong method on a demo path ⇒ 405 (known-path discipline).
- After upgrade the socket is the EXISTING authenticated upgrade machinery
  (`WsSession`, hub registration, keepalive, all frozen bounds) with the demo-derived
  actor/expiry — no protocol change, no new frames.

### 3.4 Binding registry semantics (`DemoBindingRegistry`)

- In-memory ONLY (no PG, no cookies, no storage); bounded (default 1024 entries;
  expired entries purged at issue; oldest evicted at capacity). **L2 hardening:
  purge + capacity eviction + insert run under ONE mutation lock — concurrent
  issuance can NEVER transiently exceed the bound** (the lock is never held across
  any effect beyond the in-memory map).
- Multi-use within the mandatory TTL: the same binding may ride reconnects of the SAME
  tab's socket until expiry (reconnect behavior preserved); a fresh exchange always
  issues a FRESH, distinct binding (server rebind on every page load/switch — there is
  no auto claim release and no binding reuse across exchanges).
- Tabs are independent: two tabs exchanging the same or different accounts get
  independent bindings and sockets; issuing one never invalidates another (same-account
  two-tab concurrency is required). "Switch invalidation" is therefore a CLIENT
  contract (§5): the switching tab tears its own socket/state down completely and
  rebinds fresh; the server neither auto-releases nor cross-tab-invalidates.
- Loopback-only: the demo surface rides the FROZEN M1 bind-host validation — a
  non-loopback `DF_BIND_HOST` refuses startup even WITH `DF_DEMO_MODE=synthetic`
  (verified in DemoConfigSpec).

## 4. Browser contract (DOM / selectors / restart semantics)

Marker gate: `document.querySelector('meta[name="darkforest-demo-mode"]')` with
`content == "synthetic"` AND the page path under `/dark-forest/demo/`. Absent marker ⇒
the frozen mount path runs byte-identically (no demo code executes, no extra requests).

### 4.1 Picker DOM (Laminar; only on the demo shell without a selected account)

```html
<label for="demo-account-select">Demo account</label>
<select id="demo-account-select" data-testid="demo-account">
  <option value="ana">Ana — worker</option>
  <option value="ben">Ben — worker</option>
  <option value="rae">Rae — read-only</option>
</select>
<p class="df-demo-note" data-testid="demo-account-note">demo only / not authentication</p>
<!-- optional, on failed exchange: -->
<p class="df-demo-error" data-testid="demo-account-error">…</p>
```

- The select is a REAL Laminar `select` (stable `data-testid="demo-account"`); every
  option carries the name AND the role; the note text is exactly
  `demo only / not authentication`.
- No account is pre-selected; a human must choose (same discipline as the login page).
- While a boot exchange is in flight the picker stays visible (re-choose allowed) and
  a `data-testid="demo-account-status"` element shows `binding…`.

### 4.2 Tab-scoped selection

- `sessionStorage["darkforest.demo.account"]` — TAB-SCOPED (two tabs of the same
  browser context are independent; the value is validated against the allowlist on
  every read; a corrupt/unknown stored value is treated as "no selection").
- **L2 — UI-state owner marker** `sessionStorage["darkforest.demo.uiOwner"]`:
  the demo account the persisted UI state (`darkforest.ui`) belongs to. A demo boot
  under a DIFFERENT or an ABSENT owner discards the persisted state FIRST, so a
  tampered/corrupt stored account or a prior non-demo session can never resurrect
  another identity's state. The write is best effort: a refused write makes the NEXT
  boot discard again (fail closed).
- NO `localStorage`, NO cookies, NO global storage anywhere in the demo path. The
  binding token is NEVER written to any storage (memory only).

### 4.3 Boot with a selected account

1. **L2 — owner-sync FIRST:** `darkforest.demo.uiOwner` ≠ stored account (or absent)
   ⇒ `UiState.clear()` before anything restores; then record the stored account as
   the owner (best effort). A tampered/stale stored account or a prior non-demo
   session can never resurrect another identity's state.
2. `POST /dark-forest/demo/session` `{"account": <stored>}` (fetch/XHR, same origin).
3. Success ⇒ mount the FULL app (ForestApp) on `ws(s)://<host>/dark-forest/demo/stream`
   with subprotocol `dfdemo-<token>`, AND keep the picker as the INDEPENDENT operable
   top bar reflecting the CURRENT account (§4.1 BAR mode); normal UiState restore
   applies (HMR/session/Plant reconnect behavior kept — the switching path cleared
   it, see §4.4).
4. Failure (non-200, malformed body, bad grammar) ⇒ picker (CARD mode, placeholder)
   + error element; the app is NEVER mounted on the normal `/dark-forest/stream` as a
   fallback, and no cookie login is offered (fail closed; the demo has no cookie path
   at all).

### 4.4 Switch semantics (the reload contract)

On `change` of `data-testid="demo-account"` (value validated against the allowlist),
from the bar OR the card:

1. `sessionStorage.setItem("darkforest.demo.account", <chosen>)` (tab-scoped).
   A REFUSED store still leads to steps 2–4: with storage broken the boot page can
   restore NOTHING (allowlist-validated reads), so the demo fails closed to the
   picker — no prior account/state can resurrect.
2. **L2 ORDER FIX — FULL teardown FIRST:** Laminar roots (app + picker bar) unmounted,
   `ProtocolClient` socket closed, reconnect timers cleared, all subscriptions
   (M2/M3/M4, plant, jobs), animation frames and listeners released — via the
   existing `dispose` path. **ORDER IS CONTRACT:** `ForestApp.dispose()` WRITES the
   persisted view state at the END of teardown, so clearing before dispose would let
   the teardown RESURRECT the very state the switch discarded.
3. **THEN** `UiState.clear()` — the persisted view state (`darkforest.ui`: selection,
   pending commands incl. queued receipt reconnects, camera, view anchor, folds,
   generations, plant/palette/filter/multi state, HMR-saved state) is DISCARDED,
   never restored under the new account (after teardown, so nothing re-writes it).
4. `window.location.reload()` — a REAL same-origin browser reload. The fresh page
   rebinds: owner-sync + fresh exchange (§4.3), fresh server binding, no stale
   frames/restores, no shared cookie logout (there is no cookie), no auto claim
   release.

Two tabs: independent sessionStorage ⇒ independent selections; each tab runs its own
exchange/WS; switching in one tab never touches the other.

### 4.5 HMR

The demo mount goes through the same `Mounts.mount`/`dispose` boundary as the normal
stack (module version marker unchanged ⇒ reload fallback intact). A hot swap disposes
the demo instance (picker root or app+connection) exactly like a normal remount.

## 5. Test surfaces (isolated, loopback, synthetic only)

`server/src/test/scala/darkforest/server/DemoConfigSpec.scala`,
`DemoRoutesSpec.scala`, `DemoWsSpec.scala` (L1 wrote the sources; the coordinator's
test slot runs them):

- config: absent/synthetic/unknown `DF_DEMO_MODE`; `PrivateMain` inherited-control
  refusal of `DF_DEMO_MODE` (and any other `DF_*`); demo routes absent from the
  private route table; **L2: the private `toServerConfig` mapping never enables demo
  mode, and demo mode NEVER relaxes the loopback-only bind host**.
- routes: shell marker served ONLY in demo mode; 404 when disabled; strict exchange
  (extra fields/role injection/unknown account/wrong content type/oversized body/
  malformed JSON); origin gate (missing + foreign); no `Set-Cookie` on ANY response
  shape; 405 discipline; **L2: duplicate JSON keys refuse (ujson-collapse guard),
  the binding response is `no-store` + `nosniff`**.
- WS (real HTTP/WS loopback): valid binding ⇒ 101 + server-side actor resolution
  (welcome carries the allowlist actor, expiry-bounded); concurrent distinct accounts
  (ana + rae) on one server; unknown/malformed/expired/duplicate-subprotocol binding
  refused; NO cookie fallback (valid cookie, no binding ⇒ refused); foreign Origin
  refused; stdout/stderr capture proves no binding token or actor value is printed.
- units (L2): the duplicate-key guard (string/escape-aware, value-vs-key disambiguation);
  **concurrent registry issuance never exceeds the capacity bound** (atomic
  purge+evict+insert under one mutation lock).

## 5b. L2 revisions (this round)

- **Picker persistence (defect 1):** the picker is no longer removed on a successful
  exchange — it becomes an INDEPENDENT, operable top bar (normal document flow, never
  an overlay; non-obstructive at small AND large widths) reflecting the CURRENT
  account, alongside the full app; unselected state renders a PLACEHOLDER option so
  the first real choice is an ACTUAL change event (§4.1).
- **Switch order (defect 2):** teardown BEFORE `UiState.clear()` (dispose WRITES the
  saved state — clearing first resurrected it), plus the `darkforest.demo.uiOwner`
  owner-sync guard against tampered/stale-account state resurrection (§4.2/§4.4).
- **Plant-confirmed copy (defect 3, decision 2):** the ForestApp plant-success notice
  no longer says "unclaimed" — a confirmed creation entered the shared forest
  **claimed by its creator until an explicit owner release** (never implied held
  after release; no other stale claim-status UI copy found — the remaining
  "unclaimed" strings are filter controls, not claim-status assertions).
- **Server hardening (defect 4):** atomic registry capacity; duplicate-JSON-key
  refusal; `no-store` + `nosniff` on the binding response; loopback-only verified
  under demo mode (§3.2/§3.4).

## 5c. L3 revisions (this round)

- **Demo WS resolve key (defect):** the upgrade resolved the registry with the
  prefix-STRIPPED subprotocol body while `issue` keys by `sha256(full raw token)` —
  every upgrade 401'd. The lookup now uses the RAW `Sec-WebSocket-Protocol` value
  (§3.3); the strict grammar gate is kept.
- **Inactive-surface drain discipline:** with demo mode absent OR the registry absent,
  `/dark-forest/demo` + all children 404 for EVERY method through `respondAfterDrain`
  before the asset fallback — strict clients (body-carrying POST included) read the
  404 cleanly; NO fallback exists (§3.1). DemoRoutesSpec asserts both empty and
  body-carrying POSTs STRICTLY (no tolerant catch) and covers the registry-absent
  case (`wireRegistry = false`).
- **Binding response Content-Type:** `putHeaders` APPENDS `no-store` + `nosniff`,
  preserving the `application/json` Content-Type (`withHeaders` replaced the whole
  header set — the L2 form clobbered it) (§3.2).
- **Sanitized test failure discipline:** demo test failure paths echo ONLY sanitized
  status codes, exception CLASS names, case indices and allowlist choice literals —
  NEVER raw response bodies, frames, header values, cookies, binding tokens,
  nonces or exception messages. Cookie assertions use `assert(...isEmpty, fixed clue)`
  (never `assertEquals`, whose failure message would echo cookie values). NO
diagnostic test ever captures raw headers/data.
- **Grants path verified against the REAL implementation (not assumed):** the welcome
  grants come from `ForestReads.grantsFor` — `TestForest.grantsFor` filters the
  actor's membership grants through `GrantVocabulary.Ordered = [Read, Claim, Plant]`:
  ana/ben (workerGrants incl. Manage) ⇒ `[Read, Claim, Plant]`; rae (readerGrants)
  ⇒ `[Read]`; workspaces `[oak]` (no `maple` membership). The DemoWsSpec assertions
  match this real path.

## 6. Standing constraints honored

- No credentials, no private logs/data, no real services, no Canvas integration.
- Demo mode is loopback-only (the frozen bind-host validation is unchanged) and
  synthetic-only; synthetic tickets exist in memory only.
- No edits outside the L1-owned paths; D4 private fail-closed behavior and K1
  core/stores/laws work untouched; `PrivateMain.scala` NOT edited (its existing
  inherited-control gate already rejects `DF_DEMO_MODE`).
- The e2e Playwright case for the demo surfaces is a SEPARATE later assignment (M);
  this file is its contract.
