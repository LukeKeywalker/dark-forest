# DarkForest M1 server contract (Ember server, sessions, WebSocket)

**Owner: executor C (Canvas af556237-76bb-5635-823a-096b1cd2f668). Status: PUBLISHED —
sources COMPILE; `server/test` measured GREEN at 37/37 (34 in-memory + 3 `JdbcSessionStoreSpec`
JDBC regressions against a real PostgreSQL) prior to the final receipt-owner change, and the full
unfiltered root `sbt test` was green with no skips. The receipt-owner change is compile-verified;
A's unfiltered root rerun (build slot now held by A) is the authoritative gate.**
Last updated: M1 server phase 3 (build + compile/test fixes + receipt integration).

Reconciles with: `tools/engine/contract.md` (A: build, core decision, stores, PG lifecycle,
seed), `browser/contract.md` (B: wire protocol, selectors, session cookie interface),
`docs/dark-forest-rewrite.md` §1/§3/§4 (M1 scope only).

---

## 1. What runs, where, and how to start it

**Main class:** `darkforest.server.Main` (a `cats.effect.IOApp`; clean SIGINT shutdown,
Resource finalizers run).

**Build wiring (A owns `build.sbt`):** the `server` project exists there
(`dependsOn(wireJVM, postgres)`, http4s-ember-server/http4s-dsl/cats-effect/fs2-io, munit,
`Test / fork := true`) and is included in the root aggregate, so the unfiltered build covers it.
No `mainClass` is set; run explicitly:

```
sbt "server/runMain darkforest.server.Main"
sbt server/test          # all server tests (HTTP/session/WS + M1 boundaries + JDBC regression)
sbt server/compile       # compile server + its deps
```

Coordination ask (additive, A's file): `Compile / mainClass := Some("darkforest.server.Main")`
in the `server` project so plain `sbt "server/run"` works. Not required — `runMain` works today.

**Startup environment (all read by `ServerConfig.fromEnv`; fail-fast with a non-secret message):**

| Env var | Default | Meaning |
|---|---|---|
| `DF_PG_URL` | **required** | JDBC URL of the disposable PG (A's `tools/engine/pg-lifecycle.sh` state file `target/verification/pg.env`, loopback only). |
| `DF_PG_USER`, `DF_PG_PASSWORD` | `""` | Synthetic PG credentials (same pg.env). Never logged. |
| `DF_BIND_HOST` | `127.0.0.1` | Loopback bind only; must be `127.0.0.1`/`localhost`/`::1` (M1). Non-loopback is a config error. |
| `DF_PORT` | `0` | `0` = OS-assigned random loopback port; the actual bound port is printed at startup. `./dev` sets `8765` to match `browser/vite.config.mjs` (`DARKFOREST_DEV_SERVER`). |
| `DF_ASSET_ROOT` | unset | Absolute path of the directory to serve under `/dark-forest/` (e.g. the dir containing `index.html`). Unset ⇒ asset routes 404 and `/dark-forest/` serves the login page only. |
| `DF_SESSION_TTL_SECONDS` | `3600` | Test-session cookie lifetime. |
| `DF_DB_CONCURRENCY` | `4` | JDBC pool size = bound on blocking DB IO (1..16). |
| `DF_WINDOW_POLL_MS` | `250` | Per-subscription change poll interval (≥50). A wake signal from every committed command short-circuits the wait. |
| `DF_INGEST_TOKEN` | unset | Optional synthetic producer token for the M1 `/ingest` boundary stub (see §5). |
| `DF_ALLOWED_HOSTS` | unset | Comma-separated extra `Host` values accepted besides loopback (default: loopback only). |

**Startup sequence (idempotent across restarts):**
1. Parse/validate env.
2. Open bounded JDBC pool (`DF_DB_CONCURRENCY` connections) to `DF_PG_URL`.
3. Migrate + seed via A's `postgres` module (adapter in `PgIntegration.scala`; §7 gap G1):
   A's `postgres.Migrations`/`postgres.Seed` are contractually idempotent
   (`tools/engine/contract.md` §4/§5), so restart on an existing DB is a no-op refresh.
4. Open the store: A's `darkforest.postgres.PgStore` (same adapter file).
5. Init `JdbcSessionStore` (`CREATE TABLE IF NOT EXISTS df_server_test_sessions` — server-owned,
   synthetic-only DDL; idempotent).
6. Bind Ember on the loopback listener, print the banner (bind, actual port, asset root, TTL,
   poll interval, forest id — **no secrets**), mark ready.

**Readiness/liveness:** `GET /dark-forest/live` → 200 `{"status":"live"}` always once bound.
`GET /dark-forest/ready` → 200 `{"status":"ready"}` after step 6, else 503
`{"status":"starting"}`. The e2e harness should poll `/dark-forest/ready` on the printed port
before driving.

**Shutdown:** process termination (SIGINT/SIGTERM via IOApp). Finalizers: hub closes all
sockets (Close frame + stream end), Ember shutdown timeout 5s, store/pool closed. PG itself is
A's lifecycle (`pg-lifecycle.sh stop` removes container+volume; never touched by the server).

## 2. HTTP surface (single listener, `/dark-forest/` mount preserved)

| Route | Method | Behaviour |
|---|---|---|
| `/dark-forest/live` | GET | 200 `{"status":"live"}`. |
| `/dark-forest/ready` | GET | 200/503 as above. |
| `/dark-forest/test-session` | POST | Synthetic individual login (§3). |
| `/dark-forest/login` | GET | Server-rendered synthetic login page (§3.3). |
| `/dark-forest/` | GET | Valid session ⇒ served `index.html` from `DF_ASSET_ROOT`; no/invalid session ⇒ login page (so a human landing on the mount gets an explicit login, never a silent identity). |
| `/dark-forest/**` | GET/HEAD | Strict asset server (§4). |
| `/dark-forest/stream` | GET | WebSocket upgrade (§6). |
| `/dark-forest/ingest`, `/ingest` | POST | M1 boundary stub (§5). |
| anything else | any | 404 (405 for known path, wrong method). **No env/source/arbitrary path is ever served.** |

Response headers on served assets: `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`,
`Cache-Control: no-store` (mirrors the characterized old dashboard).

## 3. Synthetic individual sessions (test-only; M0 assumption: no production IdP yet)

### 3.1 Endpoint
`POST /dark-forest/test-session`, `Content-Type: application/json`, body ≤ 4 KiB, exactly
`{"actor": "ana"|"ben"|"rae"}` (seed actors, `tools/engine/contract.md` §5). Any other actor,
missing/extra keys, wrong content type, oversized body, foreign Origin/Host or forwarded-proxy
headers ⇒ 4xx/403, **never a default identity**. Two distinct auth users (ana, ben) plus the
read-only teammate (rae) are all explicit.

Guards (all before issuing): same-origin check (§3.2), per-peer token bucket
(20 burst / 20 per 60s ⇒ 429), body bound, strict JSON shape. Early rejections
(401/403/415/429) drain the request body first so the connection closes cleanly — an unread body
left in the socket receive buffer would make the OS RST the connection mid-response.

### 3.2 Origin/Host policy (shared by HTTP POSTs and the WS upgrade)
- `Forwarded`, `X-Forwarded-For`, `X-Forwarded-Host`, `X-Forwarded-Proto` present ⇒ reject
  (mirrors the characterized old dashboard).
- `Host` must be present, port-only suffix allowed, host part in
  `{127.0.0.1, localhost, [::1], ::1} ∪ DF_ALLOWED_HOSTS` (case-insensitive).
- `Origin`: on the WS upgrade it is **required** and must equal `http://<Host>`; on
  test-session it is optional (synthetic harness/curl) but if present must equal `http://<Host>`.
  Foreign Origin/Host is rejected **even for WebSocket** (403 before any upgrade).
- Ember binds loopback only, so every peer is local by construction.

### 3.3 Cookie + login page
On success: `Set-Cookie: df_session=<opaque 43-char base64url token>; Path=/dark-forest/;
HttpOnly; SameSite=Strict; Max-Age=<ttl>` (+ `Secure` only under https). Token is 32 random
bytes from `SecureRandom`; the store keeps only its SHA-256 hash. 200 body
`{"actor":"ana","expiresIn":3600}`.

`GET /dark-forest/login` (and the unauthenticated `/dark-forest/`) renders a tiny server-side
page with three explicit buttons (ana/ben/rae). The browser tree has no login UI of its own, so
this is the human path for `./dev`: open the Vite origin, click a synthetic user, the cookie is
set for the proxied origin, the page reloads into the mounted screen. No identity ever appears
in client frames — the actor is derived solely from the validated cookie server-side.

### 3.4 Persistence across app restart
Sessions live in PG (`df_server_test_sessions`, server-owned table), so cookies survive an app
restart against the same disposable DB. A fresh/empty store means re-login: the e2e harness
re-logs-in through the same endpoint (synthetic-only). In-memory sessions exist for tests
(`InMemorySessionStore`); `ServerTestSupport` demonstrates both "restart keeps cookie" (shared
store) and "restart loses cookie ⇒ re-login" (fresh store). Expiry: TTL + lazy purge; the table
is bounded (purge-then-evict-oldest at 4096 rows).

**Timestamp binding (real PG):** pgjdbc 42.7.7's `PreparedStatement.setObject` has no
`java.time.Instant` branch ("Can't infer the SQL type"), so `JdbcSessionStore` wraps every
timestamp as `java.sql.Timestamp` at the JDBC boundary (`issue` purge/insert, `resolve`,
`liveCount`) — see `e2e/diagnosis-500.md`. `JdbcSessionStoreSpec` exercises
issue/authenticate/liveCount/expiry against a real PostgreSQL; the in-memory store is unaffected.

## 4. Asset server (never env/source/arbitrary paths)

Root: `DF_ASSET_ROOT` (must be absolute; resolved once). Rules, all enforced per request:
- URL segments must match `[A-Za-z0-9._-]{1,180}`, must not start with `.`, never `..`
  (segments are taken in **encoded** form, so `%2e%2e` etc. cannot sneak through).
- Resolved file must exist, be a regular file, and its real path (symlinks resolved) must stay
  inside the root.
- Extension allowlist: `html js mjs css map json png svg ico woff woff2`
  (content type via `MediaType.forExtension`, fallback `application/octet-stream`).
- Dotfiles, directories, everything else ⇒ 404. There is no route that maps to build files,
  env files, sources or the repo root.

## 5. M1 boundaries (honest stubs, tested)

- `POST /ingest` / `POST /dark-forest/ingest`: the 1–500-event/1 MiB/204 producer contract is
  **M3** (ingest reducer not ported yet). M1 behaviour: missing/invalid `Authorization: Bearer`
  ⇒ 401; valid token (when `DF_INGEST_TOKEN` set) ⇒ **501** `{"error":"ingestNotInM1"}`.
  No event is ever accepted or dropped silently.
- No Plant, no management, no explanation routes (M3/M4). No leases, no time-based claim
  expiry anywhere (claim lasts until explicit release — enforced by A's `Decision`).
- `CommandIdReuse` (same `commandId`, different input) from the store ⇒ the server sends
  `refuse badRequest` and closes the socket (client protocol violation; the client never
  replays mutations — `lookupReceipt` instead).

## 6. WebSocket `/dark-forest/stream` (protocol v1, B's `wire/` codec verbatim)

- Upgrade path: Origin/Host guard (§3.2) ⇒ 403 without upgrade on failure; then the socket is
  upgraded and the session cookie resolved. Unknown/absent/expired cookie ⇒ upgrade completes,
  server sends `refuse {"reason":"unauthenticated"}` and closes (browser/contract.md §6).
- Frame handling uses `darkforest.wire.WireCodec` **unchanged** (B owns it): strict keys,
  canonical decimal-string counters, bounded ids. Server frames are emitted with
  `WireCodec.encodeServer`; client frames decoded with `decodeClient`.
- Ordering: `hello` must be first (any frame before it, or a second `hello` ⇒
  `refuse badRequest` + close). `welcome` carries `actor` (from cookie), `workspaces`,
  `layoutVersion="workspace-v1"`, `grants` (subset of Read/Claim/Plant from the seed grants).
  Client sends `watch` only after `welcome` (B's client behaviour); server also enforces it.
- `watch`: `layout` must be `"workspace-v1"` (else refuse+close). `generation` is echoed; a
  generation ≤ the current one for that `subId` is ignored (superseded). M1 window = the whole
  authorized forest, bounded: `before+after+1` rows clamped to [1,500], ordered by `born, id`
  (characterization order); `anchor` is accepted and **ignored** in M1 (anchor positioning is
  M2 window work — recorded, not silently faked). Snapshot is sent in ordered parts:
  `opened` (seq 1) + `chunk`s (≤64 nodes each) + `ready`, with `watermark` = forest head.
- `command`: `claimConversation`/`releaseClaim` map to `core.Intent.Claim/Release` with the
  pinned `observedRev`; executed through A's `ForestStore.submit` (shared decision, grant
  recheck, idempotency receipt, audit+journal+head atomically). `historyRequested` reads
  `ForestStore.history` (authorized independently; `None` ⇒ empty `rows`, no data leaked).
- `result` observed-badge mapping (server-side, documented because `ReplyKind.observedOwner`
  does not cover every case): `Claimed` ⇒ owner = actor; `Released` ⇒ owner null;
  `Unchanged` ⇒ owner = actor; `Conflict(Owned)` ⇒ owner = that actor; `AlreadyClaimed` ⇒
  owner; `NotOwner`/`RevisionExhausted` ⇒ owner null; `Unavailable`/`Blocked` ⇒ owner null and
  revision placeholder `"0"` (the client ignores `observed` for these outcomes — B contract §3).
- `lookupReceipt`: recorded receipt ⇒ `receipt` frame (outcome, observed badge, inputHash);
  unknown ⇒ `receiptMissing`. Reconnect lookup works across app restarts (receipts are in PG).
  Receipt reads are actor-scoped (`store.receipt(actor, commandId)`), so the lookup actor is
  always the issuer. `Receipt.from`/`ReplyKind.observedOwner` persist an owner only for
  `AlreadyClaimed`/`Conflict(Owned)`; for `Claimed`/`Unchanged` the server derives the owner as
  the authenticated issuing actor, so a durable receipt matches the live `result` frame exactly.
  This matters because the browser applies a `Claimed` receipt's `observed` badge verbatim
  (`browser Model.observedBadge`): a null owner there would render a claim with no owner. A
  historical receipt still never regresses a newer badge — the client applies it only when its
  `claimRev` is the newest seen for that conversation (browser/contract.md §3).
- `unwatch`: drops the subscription (no ack frame in protocol v1). `applied`: accepted and
  ignored (M1 has no per-byte ack consumer; bounded log only).
- **Bounds:** client message ≤ 64 KiB (`Protocol.MaxClientMessageBytes`; fragments are
  reassembled manually with `withDefragment(false)` so the bound is real — oversized ⇒
  `refuse badRequest` + close 1009). Per-connection token bucket (60 burst / 20 per s ⇒
  `refuse rateLimited` + close 1008). Outbound: bounded queue (256 frames, ~1 MiB class);
  a stalled reader is disconnected (close), and unsettled commands recover via `lookupReceipt`
  on reconnect — never a blind mutation replay.
- **Polling/consistency:** every connection runs a poller (`DF_WINDOW_POLL_MS`, merged with a
  global wake signal set on every committed command). Each pass re-reads the authorized window
  in one atomic read transaction (head + nodes together), diffs against the last snapshot and
  emits at most one coalesced `patch` per subscription (`base`/`next` are that subscription's
  projection counters, `through` = watermark). Because each patch reflects a fresh consistent
  read and each connection's outbound queue is FIFO, both browsers converge to the newest
  revision without losing newer ones on a race; a reader that falls behind is disconnected and
  resnapshots on reconnect. No leases; no Plant/other scopes.
- Blocking DB IO is bounded by a `Semaphore` (permits = `DF_DB_CONCURRENCY`) around every
  store/read call on the CE blocking executor; `ForestStore.submit` is one self-contained
  transaction, so the DB connection is always released before any socket write.

## 7. Coordination gaps / integration asks (resolved at A's build phase)

- **G1 — RESOLVED (reconciled against A's actual `postgres` module).** `PgStore.create(url,
  user, password)` constructs the store AND applies migrations idempotently (`ensureSchema`);
  `Seed.seed(conn: Connection)` fully resets mutable state to the `SyntheticSeed` baseline.
  Because re-seeding on every start would wipe claims/receipts across restarts, `PgIntegration`
  seeds ONLY when the forest is empty (`SELECT count(*) FROM forests WHERE forest_id = ?`);
  restarts against an existing DB keep their data. e2e gets a fresh fixture from a fresh
  disposable PG (A's `pg-lifecycle.sh`), not by re-seeding. All `darkforest.postgres.*` usage
  remains isolated in the single file `PgIntegration.scala`.
- **G2 — RESOLVED (reconciled against A's actual `V1__initial.sql`).** The real schema is
  `forests(forest_id, head)`, `workspaces(forest_id, workspace_id)` (no name column),
  `membership_grants(forest_id, actor_id, workspace_id, permission)` — the grant column is
  **`permission`**, not `grant`/`grant_name` — and
  `conversations(conversation_id, forest_id, workspace_id, status, archived, hidden, owner_id,
  claim_rev)` with **no `born` column**. `ForestReads.scala` now uses exactly these names;
  window membership requires a `Read` permission (same rule as `PgStore`/`Policy.eligibility`);
  `born` is `0.0` on the wire and the window orders by `conversation_id` (matching the
  test-harness `TestForest`). `status`/`permission` are stored as enum names
  (`ConversationStatus.valueOf` / `StoreGrant.valueOf` in PgStore), so they map 1:1 to the
  wire vocabulary. **Ask (optional, A):** move the `ForestReads` seam into core later; it is
  server-side only because `ForestStore` has no list API.
- **G3 — Scala.js bundle path vs `browser/web/main.js`.** B's dev shell imports `./bundle.js`
  (i.e. `browser/web/bundle.js`), while A's build emits `fastLinkJS` into `browser/web/dist/`.
  One of the two must change (either `main.js` imports `./dist/bundle.js`, or the linker output
  dir/filename is adjusted). Server side is neutral: it serves whatever is under
  `DF_ASSET_ROOT`; for `./dev`/e2e set `DF_ASSET_ROOT` to the directory that actually contains
  `index.html` + the bundle. **Flagged to coordinator; not fixed by C (not C's trees).**
- **G4 — http4s/fs2/cats-effect API drift (reduced, not eliminated).** Since authoring, every
  API the server touches was re-verified against the pinned sources jars: http4s 0.23.30
  (`WebSocketFrame.Close(code)` returns `Either` — handled; `Headers`/`ResponseCookie`/`Ember
  ServerBuilder` confirmed), fs2 3.11 (`fs2.concurrent.Queue` no longer exists — the server uses
  `cats.effect.std.Queue` with `tryOffer`/`offer`/`take`; `Stream.race` does not exist — the send
  stream uses `Stream#concurrently`; `SignallingRef` has no `resource` — `Resource.eval(of(...))`
  is used; `Signal.changes` returns a Signal — `discrete` is the update stream), and
  cats-effect 3.5.7 (`timeoutTo` via `cats.effect.syntax.all.*`). Remaining drift risk is
  confined to `ServerApp.scala`/`WsSession.scala` wiring.
- **G5 — `Network[IO]`/ip4s.** `EmberServerBuilder.default[IO]` needs `Network[IO]` (fs2-io
  provides it) and `com.comcast.ip4s` `Host`/`Port` (transitive via http4s-core). No new
  dependency is required; if A prefers an explicit `ip4s-core` entry in `build.sbt`, that is
  additive and safe.
- **G6 — `build.sbt` one-liner for `server/run`.** The root aggregate already includes `server`
  (A's latest build.sbt). The server project still lacks `Compile / mainClass :=
  Some("darkforest.server.Main")`; without it `sbt server/run` cannot pick the IOApp entry.
  Additive, A's file — requested, not applied by C.

## 8. Test-harness seams (synthetic-only; nothing fault-injecting in production paths)

- `ServerDeps(store, reads, sessions, config, dbPermits, changeSignal, ready)` is the single
  injection point: tests/e2e build the app with any `ForestStore` + `ForestReads` +
  `SessionStore`. `ServerTestSupport` provides `TestForest` (in-memory, seed-aligned, implements
  both `ForestStore` and `ForestReads`) and starts the real Ember app on a loopback random port.
- **Deterministic commit/rollback race (no PG needed):** `TestForest` exposes
  `holdSubmit: Option[() => Unit]` (runs inside the submit lock before applying the effect) and
  `failNextSubmit: Option[Throwable]` (rollback). Pattern: hold Ana's submit in the hook, let
  Ben's command block on the lock, release ⇒ one winner (claim-race); make Ana's submit throw ⇒
  Ben wins on unchanged state (rollback case). Mirrors real `SELECT … FOR UPDATE` serialization.
- **Real PG lock overlap (for e2e/laws against A's PgStore — advise the e2e executor):**
  the server needs NO seam; A's store blocks on the row lock. Hold it from a second psql
  session against the disposable DB:
  ```sql
  -- barrier holder session (test-only; never production):
  BEGIN;
  SELECT id FROM conversations WHERE id = 'conv-oak-target' FOR UPDATE;  -- hold, uncommitted
  -- drive the browser command from Ana now; the server submit blocks on the row lock.
  COMMIT;    -- Ana wins: rev 7 -> 8, Ben's waiting command gets Conflict
  -- or ROLLBACK; -- state unchanged: Ben (or Ana retry) wins on rev 7
  ```
  Optional test-only variants (require A's schema consent, dropped after the run): an
  `AFTER UPDATE` trigger on `conversations` doing `PERFORM pg_advisory_xact_lock(<key>)`, or
  A's store optionally taking `pg_advisory_xact_lock(hashtext('df-m1:'||conversation_id))`
  before the row lock — a holder session then blocks submits deterministically without
  touching rows. These are harness barriers, not production faults.
- Tests use JDK built-ins only (`java.net.http.HttpClient`/`WebSocket`); no new test deps.

## 9. Server tests (measured)

```
sbt server/test            # 34 in-memory suites + 3 JDBC regressions
sbt server/Test/compile
```
The 34 in-memory suites need no database. `JdbcSessionStoreSpec` (3 tests) requires the isolated
PostgreSQL fixture (`tools/engine/pg-lifecycle.sh start`; settings via `DF_PG_*` env or
`target/verification/pg.env`, read by `darkforest.postgres.PgTestEnv` — fails loudly, never skips).

**Measured (build slot, this phase):** `server/test` **37/37 green** — 34 in-memory + 3 JDBC —
prior to the final receipt-owner change; the full unfiltered root `sbt test` was also green (no
skips). The receipt-owner change is compile-verified; A's unfiltered root rerun is the gate.

Suites (all munit, `Test / fork := true`, loopback + random ports):
- `HttpSessionSpec` — test-session guards (actor whitelist, no default, origin/host/forwarded,
  rate limit, content type, body bound), cookie attributes, login page, restart persistence and
  re-login.
- `HttpRoutesSpec` — live/ready, ingest 401/501 boundary, asset allowlist (traversal, dotfiles,
  extensions, symlink escape, env/source never served), 404/405 behaviour.
- `WsProtocolSpec` — upgrade auth (no cookie ⇒ refuse unauthenticated), foreign Origin ⇒ 403,
  hello ordering, welcome contents, watch/opened/ready, command/result, receipt lookup +
  missing, unwatch, size/rate bounds, identity-injection rejection (extra `actor` key in a
  frame ⇒ refuse), store-failure close.
- `ClaimFlowSpec` — M1 boundaries: ana/ben race (hold + commit, and rollback), stale observation
  ⇒ Conflict with fresh owner, rae read-only (claim ⇒ Unavailable, no owner leak; history works;
  hidden/foreign ids get no data), both browsers see the new revision via poll, reconnect
  `lookupReceipt`, no-lease semantics (claim survives disconnect/restart of the app process).
- `JdbcSessionStoreSpec` — real-PG regression for the session store: issue / authenticate /
  liveCount / expiry, guarding the `java.sql.Timestamp` binding (e2e/diagnosis-500.md).

## 10. Progress log

- Phase 1 (C): ledger ids corrected; this contract published; server sources + tests written
  (uncompiled by instruction — no build in this phase). http4s 0.23.30 / ip4s API surface
  verified against public sources jars (reference only, kept out of the repo). G1–G5 recorded
  for the build/integration phase.
- Phase 2 (C, reconciliation): reconciled against A's ACTUAL `core`/`postgres` sources and
  B's wire/screen vocabulary — `PgIntegration` uses the real `PgStore.create`/`Seed.seed(conn)`
  with seed-only-when-empty; `ForestReads` SQL rewritten to the real V1 (`membership_grants.
  permission`, `forests.forest_id`, `conversations.conversation_id`, no `born`, Read required);
  test harness completed (`TestForest` mirrors PgStore semantics off `SyntheticSeed`, real Ember
  on a loopback random port, JDK HTTP/WS clients, four specs: session/cookie policy, HTTP
  surface + asset allowlist, WS protocol, claim-flow race/rollback/durability + the stable
  `SyntheticClaimRequests` validation seam). fs2/cats-effect API corrections applied
  (`cats.effect.std.Queue`, `Stream#concurrently`, `SignallingRef.of`, `Close(code): Either`,
  `timeoutTo` syntax import). Zero builds/tests run this phase, per instruction.
- Phase 3 (C, build + fixes + receipt integration): the build slot ran `server/compile` +
  `server/test`. Cleared the full server compile and 9 test failures: the WS test client polled
  `timeout.length` with a MILLISECONDS unit (a 10 s wait became 10 ms — now `toMillis`); JDK
  `WebSocket.Listener` signatures (`request` returns void; callbacks return
  `CompletionStage[_]` / `Unit`); the known-path 405 now precedes the generic asset branch;
  early 4xx responses drain the request body so an unread body cannot RST the connection;
  `JdbcSessionStore` binds timestamps as `java.sql.Timestamp` (e2e/diagnosis-500.md). Added
  `JdbcSessionStoreSpec` (real-PG issue/authenticate/liveCount/expiry). Measured `server/test`
  37/37 and a green unfiltered root. Final integration: `WsSession.receiptFrame` derives the
  issuing actor as the owner for `Claimed`/`Unchanged` receipts (matching the live `result` frame
  and the browser's verbatim `observedBadge` application); the WsProtocolSpec receipt assertion
  was strengthened to `Some("ana")`.
