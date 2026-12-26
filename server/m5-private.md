# DarkForest M5 — private runtime contract (`darkforest.server.PrivateMain`) — LANDED (D3) + D4 corrections

> **STATUS: LANDED AND TESTED — worker D (Pi-Base-Local Qwen4). The private runtime landed on
> the shared server paths in D3; slot `M5-D3-r5` ran CLEAN (37/37 checks, 0 errors/failures/
> skipped, 2026-12-24 UTC). D4 corrections (atomic gateway verification, cookie strictness,
> secrets hardening, loopback-only test port) landed with the suite extended to 43 checks.
> Static drafts are preserved UNMODIFIED at `target/verification/m5-D-draft1/` and
> `target/verification/m5-D-draft2/` (regular files, private mode, no symlinks). Synthetic-only:
> no PostgreSQL, no secrets, no credentials, no services were read, created or touched.
> `server/m3-private-contract.md` is a DIFFERENT surface (the M3 private CANVAS adapter
> protocol) — this file is the private SERVER runtime.**
>
> **D3 run facts (sanitized):** five fresh slots `M5-D3-r1..r5` (2026-12-24 UTC) via
> `bash tools/engine/m4-slot.sh <slug> --no-pg server/compile server/testOnly
> darkforest.server.PrivateRuntimeSpec`; r1–r4 preserved as failure evidence (compile/test
> defects, fixed within owned paths only); **r5 CLEAN: 37/37, errors 0, failures 0, skipped 0**.
> Evidence dirs `target/verification/m4-M5-D3-r1..r5` preserved.
>
> **D3 behavior corrections (now part of this contract):**
> 1. Private refusal responses DRAIN the request body first (the frozen `respondAfterDrain`
>    discipline) — an undrained POST body breaks strict HTTP clients mid-response (§5).
> 2. The auth gate runs BEFORE asset resolution: an unauthenticated unknown private asset
>    path answers **401, not 404** (no path disclosure); an authenticated unknown asset still
>    answers 404 (§5).
>
> **D4 corrections (fail-open condition, PRIVATE paths only; frozen M1–M4 untouched):**
> 1. The WS upgrade and the HTTP gates consume ONE ATOMIC gateway verification returning
>    `(actor, MANDATORY unexpired expiry)` — no authenticated branch without expiry, no
>    second lookup, no fallback store (§3).
> 2. Cookie strictness: a request must NOT combine multiple `Cookie` header fields; exactly
>    ONE `df_session` cookie (§3).
> 3. `PrivateSecrets`: regular-file NOFOLLOW gate BEFORE any open (symlink/FIFO/directory
>    refused), strict UTF-8, LF/CRLF-only stripping — a standalone CR is refused (§1.1).
> 4. The test port finder binds LOOPBACK only (never the wildcard), even momentarily (§8).
>
> **D2 corrections (historical; all applied and landed):** gateway-only sessions (synthetic
> table never trusted), top-level `PrivateOriginRejection`, NOFOLLOW secret reads, duplicate
> Host/Origin + forwarded-header strictness (§3–§5).
>
> **Remaining rollout limitations (unchanged):** the trusted individual IdP/gateway
> integration is STILL REQUIRED (J3 not yet launched; the gateway owns `private_auth.sessions`
> per §3.1 — nothing is provisioned here); E will rebuild the image with the correct base-href;
> real data arrives only via the authorized import path (§10).

## 0. Scope, ownership, standing

| Field | Value |
|---|---|
| Assignment | M5-D / D2 (drafts), M5-D3 (landing + first authorized test slot), M5-D4 (fail-open corrections); C owns the build afterwards; H4 owns the running migration gate |
| Owned landed paths | `server/src/main/scala/darkforest/server/PrivateMain.scala`, `ServerApp.scala`, `OriginGuard.scala`, `PgIntegration.scala`, `server/src/test/scala/darkforest/server/PrivateRuntimeSpec.scala`, this file |
| Reviewed, deliberately NOT edited | `server/src/main/scala/darkforest/server/Main.scala`, `ServerConfig.scala`, `WsSession.scala` (frozen M1–M4 behavior; see §9) |
| Scope authority | rewrite plan §7 (Data migration and Abacus deployment), `docs/dark-forest-e2e.md`, `docs/milestones/m4.md` FINAL handoff, `docs/milestones/m5.md` |
| Standing | NOTHING in this runtime authorizes operational activation. No live approval exists in M5. Rollout additionally requires the trusted individual IdP/gateway integration (§3) and separate deployment authorization. |

## 1. Entry point and the FIXED container API

`darkforest.server.PrivateMain` is a NEW, separate, explicit `IOApp`. The container command
selects it; `darkforest.server.Main` (M1–M4 loopback/synthetic) is unchanged and remains the
only entry point for every dev/test stack. There are NO command-line arguments (any argument
refuses startup).

**Environment surface — EXACTLY two keys** (`PrivateConfig.fromEnv`):

| Key | Rule |
|---|---|
| `DF_PRIVATE_MODE` | ABSENT/blank = `shadow` (fail-closed default); exactly `shadow` or `serve`; anything else refuses startup. |
| `DF_PRIVATE_ORIGIN` | REQUIRED. The exact valid private HTTPS authority `https://host[:port]` — STRICT grammar, **no trimming** (any leading/trailing/embedded whitespace is refused; only a BLANK value counts as absent): no path/userinfo/query/fragment/whitespace/wildcard/trailing dot; DNS name, IPv4 or bracketed IPv6 host; port 1..65535 without leading zeros; absent port = 443. Rehearsal pin: `https://forest.invalid` (RFC6761 reserved). "Private" is enforced by topology (isolated compose network; host publishes 127.0.0.1 only), not by the grammar. |

**Any other `DF_*` key present in the environment REFUSES startup — CLOSED refusal (D2):** the
inherited key NAMES are user-controlled and are NEVER echoed, and NO value is ever echoed;
only the fixed permitted-surface constants (`DF_PRIVATE_MODE`, `DF_PRIVATE_ORIGIN`) may be
named in the refusal. Rejected inherited controls include `DF_BIND_HOST`, `DF_PG_URL`,
`DF_PG_USER`, `DF_PG_PASSWORD`, `DF_ASSET_ROOT`, `DF_PORT`, `DF_SESSION_TTL_SECONDS`,
`DF_DB_CONCURRENCY`, `DF_WINDOW_POLL_MS`, `DF_INGEST_TOKEN`, `DF_ALLOWED_HOSTS`, all
`DF_M2_*`, all `DF_M3_*`, all `DF_M4_*`, and any future `DF_*` control (allowlist).

**Fixed constants (NOT configurable — no user input for the database/asset/listener):**

| Constant | Value |
|---|---|
| JDBC URL | `jdbc:postgresql://db:5432/darkforest` (compose-private; fixed) |
| DB role | `darkforest_app` (non-superuser; fixed) |
| DB password | read from `/run/secrets/pg_app_password` (see §1.1; NEVER displayed or logged) |
| Ingest token | `/run/secrets/ingest_token` — read ONLY in `serve` mode (absent ⇒ `None` ⇒ ingest permanently 401; present-but-broken ⇒ startup failure). `shadow` NEVER reads it (strictly fewer secret accesses). |
| Assets | `/app/web` (fixed; the absolute path is NEVER disclosed in logs/banner) |
| Listener | `0.0.0.0:8080` INSIDE the isolated container only (the host publishes 127.0.0.1 only — compose topology, not this process) |
| Forest | `main` (fixed) |
| Resources | pool size 4, window poll 250 ms, all M2 bounds = frozen defaults; outbound queue 256; Ember defaults. No debug ports, no watchers. |

### 1.1 Secret-mount contract for J (D2)

The container build (J) MUST mount every secret as:
- a **regular file** at the fixed path (`/run/secrets/pg_app_password`, and
  `/run/secrets/ingest_token` when serve-mode ingest is wanted),
- **owned by the app role UID `10001`** (`PrivateSecrets.ContainerRoleUid`), mode `0400`
  (or `0440` with the role group), mounted **read-only**,
- the container process **runs as UID 10001**.

The runtime side (`PrivateSecrets`, D4-hardened) then:
- applies a **regular-file NOFOLLOW gate BEFORE any open**: the path itself must be a regular
  file (`Files.isRegularFile` with `NOFOLLOW_LINKS`) — a **symlink is present-but-broken and
  is NEVER followed**; a **FIFO/device/directory is refused too** (opening a FIFO read-only
  would block); the open itself is also `O_NOFOLLOW` + read-only (defense in depth),
- reads **bounded** (at most `MaxSecretBytes = 4096` + one chunk; oversized ⇒ failure),
- decodes **STRICT UTF-8** — invalid byte sequences fail closed (no U+FFFD substitution),
- strips **exactly one trailing LF or CRLF** (Docker-secret convention) and NEVER a standalone
  CR; content still containing a line break (including a standalone CR), or empty content, is
  refused,
- NEVER writes, chowns, chmods, caches or displays a secret; an unreadable mount (wrong UID /
  permissions) fails startup CLOSED,
- errors are closed categories naming ONLY the fixed mount path — never any content.

**Startup failures** print closed diagnostics only: the `PrivateSecretError` message (fixed
mount path only) or the exception CLASS name — never a message/stack carrying environment
detail.

## 2. Modes and the write fence (`PrivateStoreFence`)

The fence wraps the production store AT THE ACTUAL STORE BOUNDARY and implements
`ForestReadStore` + `IngestStore` ONLY — it deliberately does NOT implement `CreationStore`,
`ManagementStore` or `ExplanationStore` (verified: `darkforest.core.CreationStore`,
`darkforest.core.ManagementStore`, `darkforest.core.management.ExplanationStore`), so
Plant/Manage/Explain can never be negotiated, announced or dispatched (the frozen `WsSession`
router treats their frames as protocol violations — `Refuse(badRequest)` + close, the frame
never reaches any store), and NO worker (`CreationWorker`/`M4Worker`) or Canvas adapter is
ever acquired.

| Operation | `shadow` (default) | `serve` |
|---|---|---|
| All reads (`lookup`, `receipt`, `audit`, `journal`, `head`, `history`, window/coverage/**rich-history**/journal/routing surfaces) | delegate | delegate |
| `submit` (claim/release) | closed `Reply.Unavailable` outcome — ZERO durable effect: no receipt reserved, no audit, no journal, no state change; the wrapped store is never touched (a later `serve` run can still use the same commandId) | the ORIGINAL store policy decides (grants, lifecycle, `Decision.decide`, idempotency/`CommandIdReuse`) — unchanged |
| `accept` (ingest) | `Left(IngestError.UnavailableScope)` ⇒ retryable 503 — EVEN WITH A VALID BEARER (the HTTP auth gate runs first; `shadow` never configures a token, so 401 comes first; the fence refusal is defense in depth) | delegates to the ingest hook ONLY if one exists (token mounted); no hook ⇒ 503 |
| Ingest read hooks (`ingestEvent`/`ingestNode`/`ingestManaged`) | delegate (reads) | delegate |
| `addNode`/`removeNode`/`updateSeverity` (fixture topology hooks) | `PrivateWriteRefused` | `PrivateWriteRefused` |
| Plant / Manage / Explain | impossible (algebras absent; wire frames are protocol violations; no capability frames are ever announced) | impossible |
| `close()` | no-op — the fence never owns the wrapped store (the bootstrap `Resource` finalizer closes it exactly once) | — |

No leases or auto-release exist anywhere (claims persist until explicit release — rewrite §3).
No worker runs in EITHER mode. `serve` permits claims/release ONLY by an authorized user
through the original policy; authenticated ingest ONLY with the privately mounted token.
**Nothing in either mode authorizes operational activation.**

## 3. Authentication — EXTERNAL gateway table, read-only, NO issuer (D2)

- **The ONLY session source is the dedicated, externally provisioned private gateway session
  table** (§3.1). **The synthetic `df_server_test_sessions` table is NEVER consulted in a
  private deployment — not even incidentally**: no code path in the private runtime references
  it (the spec asserts the resolver SQL references it nowhere), and the frozen
  `PgIntegration.sessionStore`/`JdbcSessionStore` (an M1–M4 synthetic artifact used by `Main`
  only) is never wired by `PrivateMain`.
- `PrivateGatewaySessionResolver` verification rules:
  - **token digests only**: the raw cookie value is SHA-256-hashed (`SessionTokens.sha256Hex`,
    lowercase hex) BEFORE SQL; the raw token never reaches the database and the digest never
    leaves the module; oversize (> 256 chars) / empty tokens are refused before the seam;
  - **bounded individual actor**: non-empty, ≤ 128 chars, ASCII letters/digits/`. _ - @ +`
    only — anything else is anonymous;
  - **expiry/revocation**: SQL filters `expires_at > now()` and `revoked_at IS NULL`; the
    app RE-checks expiry against its own clock;
  - **missing/malformed ⇒ anonymous, no leaks**: missing table/columns, malformed rows
    (null/bad-typed), ANY SQL error ⇒ `None` (fail closed; nothing is logged; HTTP and WS
    answer identically — they share this resolver);
  - **NO issuer**: `issue` raises `UnsupportedOperationException` (defense in depth — no
    test-session/login/diagnostic route exists anyway); `liveCount` is always 0; no session
    is ever created or provisioned by this runtime, and no reliance on real provisioning.
- **Fail closed if no sessions**: until the external gateway provisions rows, every
  authenticated surface answers 401/`Refuse(unauthenticated)` — the runtime serves no private
  data. Readiness/liveness (§6) are the only unauthenticated app routes (network-internal,
  closed statuses only).
- **ONE ATOMIC verification (D4)**: the private HTTP gates (index/assets) and the WS upgrade
  consume `PrivateGatewaySessionResolver.verify` — a SINGLE bounded lookup returning
  `(actor, MANDATORY unexpired expiry)` or `None`. There is NO authenticated branch without an
  expiry and NO fallback session store: the old two-step sequence (actor lookup, then a
  separate expiry lookup) could fail or see a revoked row between the two, producing an
  unbounded WS via the session gate — that fail-open condition is fixed. The frozen
  `SessionStore` trait surface (`resolve`/`expiresAt`) rides the SAME single validated call.
- **Cookie strictness (D4)**: a request MUST NOT combine multiple `Cookie` header fields
  (duplicate Cookie headers are malformed — refused, never merged); EXACTLY ONE `df_session`
  cookie is accepted — missing/duplicate/empty/oversized/malformed ⇒ anonymous. SQL/null/
  malformed handling is closed: ANY error ⇒ anonymous, no leak. No authenticated frames are
  ever emitted on error (WS takes the frozen unauthenticated refusal flow).
- **Gateway revalidation on long-lived sockets (policy + residual operational requirement)**:
  every NEW HTTP request and every WS (re)connect re-runs the full atomic verification, so
  expiry/revocation is enforced at those boundaries. A long-lived WS is bounded by the expiry
  ATTACHED at upgrade: the frozen lazy `sessionLiveGate` terminates the socket (emitting NO
  result frame) at expiry or on the next command after expiry. WITHIN an open socket,
  gateway-side revocation of a still-unexpired session is NOT re-checked until the next
  request/connect or expiry — the RESIDUAL OPERATIONAL REQUIREMENT is that the gateway
  actively revokes/rotates sessions (`revoked_at`) and enforces its own timeouts. This runtime
  makes NO liveness or authorization claim beyond "an active row matched at verification
  time"; it is NOT an issuer and performs NO live authorization.
- **STILL REQUIRED before rollout: a trusted individual IdP/gateway integration** that owns
  real individual sessions and workspace grants (rewrite §7 open decision — unresolved). The
  table below is the INTERFACE CONTRACT for that future integration — it is NOT provisioned
  here, and this runtime makes no identity assumption beyond "a row in this table with a
  matching digest is an active individual session".

### 3.1 Exact private auth table interface (for the future gateway/IdP — contract only)

Provisioned and OWNED by the trusted individual gateway/IdP, schema-qualified OUTSIDE the
public schema. The app role (`darkforest_app`) holds **SELECT ONLY** on the schema/table.
The runtime ONLY ever executes the single read-only query below — it never creates the schema,
table, or any row:

```sql
-- Owned/provisioned by the EXTERNAL gateway/IdP (NOT by this runtime):
CREATE SCHEMA IF NOT EXISTS private_auth;
CREATE TABLE IF NOT EXISTS private_auth.sessions (
  token_digest  TEXT PRIMARY KEY,      -- SHA-256 lowercase hex of the raw session token;
                                        -- the raw token is NEVER stored here
  actor         TEXT NOT NULL,         -- bounded individual identity (app validates:
                                        -- <= 128 chars, ASCII letters/digits/. _ - @ +)
  expires_at    TIMESTAMPTZ NOT NULL,  -- strict expiry (app + SQL both filter)
  revoked_at    TIMESTAMPTZ            -- NULL = active; any value = revoked
);
-- App grant (gateway/IdP side): SELECT only.
-- GRANT SELECT ON private_auth.sessions TO darkforest_app;
```

The runtime's EXACT query (`PrivateGatewaySessions.SelectActiveSql`):

```sql
SELECT actor, expires_at FROM private_auth.sessions
WHERE token_digest = ? AND expires_at > ? AND revoked_at IS NULL
```

Semantics: one active row per presented digest ⇒ authenticated individual actor; no row /
error ⇒ anonymous. Digest encoding MUST match `SessionTokens.sha256Hex` (lowercase hex of the
UTF-8 raw token). Revocation is instantaneous via `revoked_at`. No other table, view, RPC or
header may feed identity into this runtime.

## 4. Strict Host/Origin gate (`OriginGuard.checkPrivate`)

Additive to the frozen `OriginGuard.check` (M1–M4 behavior byte-identical). `PrivateOriginRejection`
is a **top-level** enum in `OriginGuard.scala` (D2: references must match the declaration):
`ForwardedHeaders, MissingHost, DuplicateHost, HostMismatch, MissingOrigin, DuplicateOrigin,
OriginMismatch`.

- `Forwarded` / `X-Forwarded-For` / `X-Forwarded-Host` / `X-Forwarded-Proto` ⇒ rejected
  outright **by PRESENCE** (D2: even an EMPTY value is a forwarded header). No identity header
  is ever consulted.
- **DUPLICATE `Host` or DUPLICATE `Origin` headers ⇒ rejected outright (D2)** — there is NO
  ambiguity resolution: a request carrying two Host/Origin values is refused (`DuplicateHost`/
  `DuplicateOrigin`) even when both values are individually valid.
- `Host` must be present, well-formed and EXACTLY the configured authority: same host
  (case-insensitive; IPv6 brackets kept) and a port that either matches the authority's
  effective port explicitly, or is absent while the authority uses the implicit 443.
- WebSocket upgrade: `Origin` REQUIRED and exactly `https://<Host>` (the validated raw Host
  value) — the exact authoritative HTTPS origin. TLS terminates at the gateway; the app
  enforces the public HTTPS authority NAME.
- Non-upgrade app routes: `Origin` optional; when present it must satisfy the same exact
  equality (a cross-site fetch can never match).
- Rejections: 403 `{"error":"forbiddenOrigin","reason":"<closed kind>"}` — the closed enum
  name only; untrusted header content is NEVER echoed.
- **Health probes are the documented exception**: `GET /dark-forest/live` and
  `GET /dark-forest/ready` are PUBLIC INSIDE the isolated network (E probes them; closed
  statuses only). Every other route — index, assets, WS upgrade, ingest — is gated.

**Gateway contract for E**: the private HTTPS/WSS entry point must forward the original
`Host` (the configured authority) and the browser `Origin` unchanged, must NOT inject
forwarded headers (they would be rejected) and must NOT duplicate Host/Origin. Host
publishing stays 127.0.0.1-only.

## 5. Route table (private mode)

| Route | Behavior |
|---|---|
| `GET /dark-forest/live` | 200 `{"status":"live"}` — network-internal, ungated |
| `GET /dark-forest/ready` | injected bounded readiness probe: 200 `{"status":"ready"}` / 503 `{"status":"unavailable"}` — network-internal, ungated |
| `GET /dark-forest/stream` | strict gate (Origin REQUIRED) ⇒ ONE atomic gateway verify (actor + MANDATORY expiry attached; cookie strictness: no multiple `Cookie` headers, exactly one `df_session`) ⇒ upgrade; anonymous/invalid/ambiguous cookie ⇒ upgrade completes then `Refuse(unauthenticated)` + close (frozen flow) — NO authenticated frames on error |
| `POST /dark-forest/ingest`, `POST /ingest` | frozen `ServerIngest` boundary (auth-first, bounded, strict producer JSON) + fence mode gate (§2) |
| `GET /dark-forest` | authenticated ⇒ `index.html` asset (404 ⇒ honest 503); unauthenticated ⇒ 401 (no login HTML ever) |
| `GET /dark-forest/<asset>` | authenticated ⇒ strict `AssetServer` resolution; unauthenticated ⇒ 401 BEFORE any resolution (assets are private; no absolute path disclosed) |
| `/dark-forest/test-session`, `/dark-forest/login`, `/dark-forest/m2-metrics`, `/dark-forest/m2-routing-metrics` | REMOVED — 404 for every method (no oracle) |
| known paths, wrong method | 405 `{"error":"methodNotAllowed"}` |
| anything else | 404 `{"error":"notFound"}` |

**D3/D4 route notes (landed):** (1) private refusal responses DRAIN the request body first
(the frozen `respondAfterDrain` discipline — an undrained POST body breaks strict HTTP clients
mid-response); (2) the auth gate runs BEFORE asset resolution: an unauthenticated unknown asset
path answers **401, not 404** (no path disclosure); an authenticated unknown asset still
answers 404.

### 5.1 M4 gated reads are NOT disabled (D2 verification)

The M4-J1 read-extension gate (watch `view`, rich `History`, info-bearing records) is the
**HELLO PREFIX itself** (`m2:m3:m4:` — `WsSession.sendHello` passes `m4ReadsEnabled =
m4Requested` into `M2Session`); it is INDEPENDENT of the manage/explain algebras (verified
against `WsSession.scala`/`M2Session.scala` source). On the fenced stack a negotiated
`m2:m3:m4:` client therefore gets `welcome` + `m2.supported` and its `Watch.view` /
`History.rich` requests are served through the fence's DELEGATED read surface (the fence
overrides `readRichHistory` to delegate exactly). The `M4Session` (constructed only when the
store implements BOTH M4 algebras) handles the MANAGEMENT frames only — its absence means
`m4.*` frames are protocol violations, and likewise `m3.*` without a `CreationStore`. The
spec covers both directions: reads alive (HistoryPage answers), Plant/Manage/Explain refused
with ZERO durable effect, and the algebra-absence assertions on the fence itself.

## 6. Bootstrap, migrations, readiness

- `PgIntegration.bootstrapPrivate` (additive; `bootstrap` untouched): the SAME opt-in
  `PgStore.createForServer` factory — identical real migrations via `ensureSchema`, identical
  bounded live-window lanes — with `ManageConfig.Disabled`/`ExplanationConfig.Disabled` and
  **NO seed step of any kind** ("apply real migrations, no seed"). Forest data comes ONLY
  from the authorized rehearsal/production import. An empty (unimported) forest reads as
  watermark 0 / no nodes; ingest answers the retryable 503 (`UnavailableScope`) until the
  import lands — fail-closed, never a silent seed. No bootstrap log line on any branch.
- **Readiness probe (D2 contract)** — `GET /dark-forest/ready`:
  - SQL surface = EXACTLY `PrivateReadiness.SelectOne` (`SELECT 1`) +
    `PrivateReadiness.SelectVersions` (`SELECT version FROM schema_migrations`) — strictly
    read-only, no user input, no DDL;
  - **migration bookkeeping is EXACT V1–V9, no drift**: the recorded `schema_migrations`
    set must EQUAL `Migrations.Versions` (`V1__initial` … `V9__management`) — a MISSING
    version is not ready, and an EXTRA (drift) version is not ready either;
  - **connection semantics**: ONE pooled connection per probe via `pool.use` (acquired and
    released by the probe itself; no connection state is mutated), both result sets and the
    statement closed in `finally`, the whole probe bounded by `PrivateRuntime.ReadinessTimeout`
    (2 s);
  - ANY failure/timeout ⇒ `false` ⇒ 503 `{"status":"unavailable"}`; never surfaces SQL
    details. H4's running migration gate owns the live verification; this is the static
    contract + spec guard.
- Liveness: process up ⇒ 200 (frozen handler).

## 7. What is deliberately NOT in this runtime

Canvas adapters/workers; Plant/Manage/Explain jobs or algebras; leases/auto-release;
test-session/login/diagnostic routes; seed data or fake auth; **any trust in the synthetic
`df_server_test_sessions` table**; session issuance/provisioning; debug ports, watchers;
secret logging; absolute asset path disclosure; symlinked secret mounts; configurable
DB/asset/listener input; inherited dev/synthetic env controls; any operational-activation
authorization. The M1–M4 frozen stacks (`Main`, `ServerConfig.fromEnv`, loopback-only,
synthetic sessions) are untouched.

## 8. Test plan (`PrivateRuntimeSpec` — LANDED, 43 checks)

Synthetic-only: in-memory stores (`M2TestForest` + a recording `SyntheticIngest`), injected
env maps, injected readiness IOs, **injected digest-keyed gateway-session lookups (no
session creation, no fixture credential access)**, temp asset roots, pre-selected free
loopback ports, real in-process Ember. NO PostgreSQL, NO environment read/mutation, bounded
waits everywhere, NO ignored/skipped test names, no gate word in any test name.

| Area | Cases |
|---|---|
| Config | absent/blank/valid/invalid mode; required + strict origin grammar (21 invalid forms incl. whitespace-padded — no trim — and no-raw-echo); **inherited-control refusal with CLOSED message (24 names: neither the refused NAME nor any VALUE is echoed)**; fixed constants; frozen `ServerConfig.fromEnv` unchanged |
| Authority | exact valid forms (host/port/case/IPv4/IPv6/origin rendering); 26 invalid forms refused |
| Strict gate | Host exactness (case, explicit/implicit port, IPv6 brackets, malformed, empty); **duplicate Host (differing AND identical) ⇒ `DuplicateHost`; duplicate Origin ⇒ `DuplicateOrigin`**; forwarded headers rejected by PRESENCE (4 names, empty values included); missing Host; upgrade Origin required + exact same-origin https equality (scheme/path/host/explicit-port pair); non-upgrade optional-but-checked Origin |
| Fence | shadow claim ⇒ `Unavailable` with ZERO durable effect; serve claim/release follow the original policy (Claimed/NotOwner/Released revisions, receipt replay, `CommandIdReuse`); reads delegate **incl. `readRichHistory` exact delegation**; topology hooks refused in both modes; **algebra-absence assertions (no Creation/Management/ExplanationStore in either mode)**; ingest shadow refusal / serve delegation / no-hook 503 mapping; `close()` no-op |
| **Gateway resolver (D2)** | **tokens digested before the seam (raw token never leaves the module); bounded individual actor (128-char bound, charset, empty/malformed ⇒ anonymous); expiry re-check; ANY lookup error ⇒ anonymous; oversize/empty tokens never reach the seam; `issue` impossible; `liveCount` 0; SQL contract: SELECT-only, `private_auth.sessions`, `token_digest`/`expires_at`/`revoked_at IS NULL`, NEVER references `df_server_test_sessions`, no write DDL keywords** |
| **Readiness (D2)** | **`Migrations.Versions` EXACTLY V1–V9 (drift guard); SQL constants exact; probe bound ≤ 5 s; behavioral 200/503 from the injected probe** |
| Routes | liveness 200; readiness 200/503; removed routes 404 for every method incl. test-session issuance impossibility (no cookie); 405/404 discipline; index + assets 401 unauthenticated / **401 for a cookie that is NOT a gateway row (no leak, no Set-Cookie)** / 200 authenticated (gateway lookup) / 404 unknown; strict gate on app routes (foreign Origin 403, forwarded 403, same-origin passes gate ⇒ 401, health probes ungated 200) |
| Ingest boundary | shadow + valid bearer ⇒ 503 with hook untouched; serve wrong token 401 / correct token 204 + batch delivered once; serve without token ⇒ 401 |
| WS upgrade | foreign-origin + wrong-scheme + forwarded-header handshakes refused; **clean anonymous denial without issuer (no cookie, AND unknown-token cookie ⇒ `Refuse(unauthenticated)`, nothing issued)**; gateway-verified session ⇒ `Welcome` (actor/workspace from the verified row + real grants) |
| WS claims | shadow ⇒ `Result(Unavailable)` with owner null + store untouched (no receipt); serve ⇒ `Result(Claimed)` owner badge + durable state |
| **WS mode fences (D2)** | **negotiated `m2:m3:m4:` hello ⇒ welcome + `m2.supported` ONLY (no `m3.choices`/`m4.capabilities`); M3 Plant frame ⇒ `Refuse(badRequest)` + ZERO durable effect (no receipt, no audit growth); M4 ManageStatus frame ⇒ `Refuse(badRequest)` + no receipt** |
| **M4 reads alive (D2)** | **negotiated `History(rich = true)` on the fenced stack ⇒ `HistoryPage` answers (the hello-prefix read gate stays open; the fence delegates the rich read)** |
| Frozen regression | `privateRuntime = None` boot (with the M1–M4 in-memory session store): test-session issuance 200 + cookie, login 200, m2-metrics 200, ready 200 — the edited `ServerApp` frozen branch is unchanged |
| **D4 fail-open corrections** | **port finder binds LOOPBACK only (never wildcard); `verify` = ONE atomic call with MANDATORY expiry (trait surface rides the same single call; expired/failed ⇒ `None`); WS expiry ATTACHED end-to-end (the session-bounded socket closes at expiry on the next command, no result frame); failed/expired lookup ⇒ HTTP 401 + WS `Refuse(unauthenticated)` (no auth frames); duplicate/ambiguous `df_session` cookies refused (two `Cookie` header fields; one header carrying two pairs) on HTTP AND WS; `PrivateSecrets` synthetic suite: valid LF/CRLF stripped, standalone CR refused, invalid UTF-8/empty/oversize refused, symlink + directory refused (NOFOLLOW regular-file gate), missing optional ⇒ `None`, failure messages never carry content** |

**Execution (landed):** D3 ran five fresh slots `M5-D3-r1..r5` (2026-12-24 UTC) via
`bash tools/engine/m4-slot.sh <slug> --no-pg server/compile server/testOnly
darkforest.server.PrivateRuntimeSpec`; r1–r4 preserved as failure evidence (compile/test
defects, fixed within owned paths only); **r5 CLEAN: 37/37, errors 0, failures 0, skipped 0**.
D4 extends the suite to 43 checks (the six D4 regressions above) — **coordinator: tell F to
update the pin/manifest counts**. Evidence dirs `target/verification/m4-M5-D3-r*` preserved.

## 9. Files reviewed but deliberately NOT edited (frozen M1–M4)

- `Main.scala` — the M1–M4 entry point; unchanged. `ServerDeps` gained a trailing-default
  field, so `Main`'s 9-positional-argument construction compiles untouched.
- `ServerConfig.scala` — `fromEnv` loopback/synthetic parsing untouched; `PrivateMain`
  constructs the case class DIRECTLY with fixed values (the case class itself has no
  validation; validation lives in `fromEnv`, which the private runtime never calls).
- `WsSession.scala` — every mutation path already flows through `store.submit` /
  `IngestStore.accept` / the M3/M4 algebras, so the fence + absent algebras cover all write
  boundaries with ZERO router changes; negotiation/capability logic is unchanged (verified
  against source for the D2 M4-read guarantee, §5.1).

## 10. Integration points (for E/C/J)

1. **E compose**: image command `darkforest.server.PrivateMain`; env exactly
   {`DF_PRIVATE_MODE` (omit ⇒ shadow), `DF_PRIVATE_ORIGIN=https://forest.invalid` in
   rehearsal}; mounts `/run/secrets/pg_app_password` (+ optionally `/run/secrets/ingest_token`
   for serve) per §1.1 (regular file, UID 10001, read-only, NO symlinks) and the optimized
   bundle at `/app/web`; network-internal `db:5432` with role `darkforest_app`
   (non-superuser); host publishes 127.0.0.1 only; bounded CPU/mem/log/disk per rewrite §7.
2. **Gateway/IdP (STILL REQUIRED before rollout)**: terminate private HTTPS/WSS, forward
   original Host + Origin, inject no forwarded headers (and no duplicate Cookie headers — the
   private gates refuse requests that combine multiple `Cookie` fields, §3), and OWN the
   `private_auth.sessions` table (§3.1) with individual session issuance + revocation. Until
   then NOBODY can authenticate and the runtime fails closed. Workspace grants remain the
   ACTUAL current PG `membership_grants` rows. RESIDUAL OPERATIONAL REQUIREMENT (§3): actively
   revoke/rotate sessions (`revoked_at`) and enforce gateway-side timeouts — long-lived sockets
   are bounded by the expiry attached at upgrade, but mid-socket revocation is only enforced
   at the next request/connect or expiry.
3. **Data**: real migrations run at startup (no seed); forest data arrives via the authorized
   B/H import path only.
4. **E probes**: `GET /dark-forest/ready` (503 until PG reachable AND migrations EXACTLY
   V1–V9 recorded) and `GET /dark-forest/live` — both network-internal.
5. **J (image build)**: container runs as UID 10001; secret mounts per §1.1 (D4-hardened:
   regular files, NO symlinks/FIFOs); no debug ports. **J3 (parallel abacus) is NOT yet
   launched** — the image build is pending; **E will rebuild the image with the correct
   base-href**. These are the current rollout limitations; nothing here authorizes activation.

## 11. Risk assessment (static; for coordinator review)

| Risk | Assessment |
|---|---|
| M1–M4 regression | LOW by construction: `ServerDeps` trailing-default field; `routeRequest` dispatches on `privateRuntime` (None ⇒ the frozen body verbatim); `wsUpgrade` origin call replaced by an additive `originGate` whose None branch reproduces the exact frozen check; `OriginGuard`/`PgIntegration` purely additive. The frozen-regression spec case + the existing M1–4 suites cover this. |
| Compile/test risk | RESOLVED for D3: slot `M5-D3-r5` compiled green and ran 37/37 (0 errors/failures/skips); r1–r4 preserved as failure evidence with owned-path fixes. D4 corrections are verified in the D4 slot runs (same helper, fresh slugs). |
| Fail-open WS condition (D4) | FIXED: the private WS upgrade and HTTP gates consume ONE atomic verification with MANDATORY expiry — no second lookup, no fallback store, cookie strictness (no multiple `Cookie` headers; exactly one `df_session`). Regressions cover HTTP + WS (attached expiry, expired/failed lookup, duplicates). The frozen `wsUpgrade` (M1–M4) is UNCHANGED. |
| Long-lived socket revalidation | Residual operational requirement (§3/§10.2): the gateway must actively revoke/rotate; sockets are bounded by the attached expiry; mid-socket revocation is enforced at the next request/connect or expiry. No liveness/authorization claim is made. |
| Gateway table not yet provisioned | By design: every authentication is anonymous (fail closed) until §3.1 lands; the resolver SQL is the single contract point. No reliance on real provisioning. |
| Digest encoding drift | The gateway MUST use SHA-256 lowercase hex of the UTF-8 raw token (`SessionTokens.sha256Hex`). Documented in §3.1; a mismatch fails closed (no row match), never open. |
| Strict-gate vs gateway mismatch | If the gateway rewrites/duplicates Host or Origin, gated routes 403 (fail-closed, documented §4 gateway contract). |
| Health probes ungated | Documented exception (network-internal, closed statuses only) per the coordinator's "public inside network" requirement. |
| No IdP yet | By design fail-closed; rollout blocker documented (§3/§10.2), NOT silently papered over. |

## 12. Hash inventory

Landed shared-path files carry the D3/D4 corrected hashes recorded in the slot manifests
(`target/verification/m4-M5-D3-r*/manifest*` and the D4 slot manifests). The D2 mirror hashes
in `target/verification/m5-D-draft2/MANIFEST.md` are SUPERSEDED by the owned-path corrections
(D3 landing fixes + D4 fail-open corrections); draft1/draft2 trees are preserved UNMODIFIED.
Frozen M1–M4 files (`Main.scala`, `ServerConfig.scala`, `WsSession.scala`) are unchanged from
the D1/D2 recorded hashes.