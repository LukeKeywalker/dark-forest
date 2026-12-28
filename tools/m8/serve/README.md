# tools/m8/serve — M8 lane D serve-isolation helpers (STATIC)

M8 milestone **[M8-LIVE-READ-ONLY-FOREST]**, lane D (server HTTP/routes, serving/runtime/
config startup, non-Pg server tests, and these helpers). Everything here is **static,
read-only and fail-closed**: no service, container, network, PostgreSQL, queue or running
system is ever touched; no secret file is ever read; no value from any checked file is ever
echoed (only fixed invariant labels appear in output). The M8 coordinator exclusively owns
all execution and verification.

## The M8 read-only live mode (contract summary, D1 + D2)

The private runtime (`darkforest.server.PrivateMain`) gains a third explicit mode,
`DF_PRIVATE_MODE=readonly` (additive; `shadow` remains the fail-closed default and
`shadow`/`serve` semantics are byte-for-byte unchanged):

| Boundary | `readonly` behavior |
|---|---|
| Env surface | `DF_PRIVATE_MODE=readonly` additionally REQUIRES `DF_PRIVATE_WORKSPACE` (exact nonempty absolute path, no whitespace, no empty/`.`/`..` segments) and `DF_PRIVATE_CANVAS_ORIGIN` (strict `PrivateAuthority` grammar, **distinct** from `DF_PRIVATE_ORIGIN`). BOTH keys are REFUSED (closed, no echo) in `shadow`/`serve`. |
| Store | the M8 MIRROR store — `darkforest.postgres.PgStore.createForMirror(url, user, password, dbConcurrency, workspace)` (C contract, positional args; **NO seed**) instead of the migrations bootstrap. `shadow`/`serve` keep `PgIntegration.bootstrapPrivate` unchanged. |
| All reads (fenced store surface: window/coverage/rich-history/journal/routing) | delegate — the LIVE authorized read path |
| `ForestReads` (M1 legacy surface) | wrapped (`PrivateReadonlyReads`): `snapshot` NEVER discloses rows (ZERO nodes, watermark 0); `grantsFor` restricted to `Read` ONLY; `workspacesFor` + M4 authorization probes delegate (authorization preserved) |
| `submit` (claims/releases/any user mutation) | the EXACT shadow refusal: closed `Reply.Unavailable`, ZERO durable effect (no receipt, no audit, no journal, no state; commandId not consumed) — **no user writes/claims/control** |
| Legacy flat paths (D4) | the fence's old M1 direct-conversation methods `lookup(actor, conversation)` / `history(actor, conversation, limit)` return `None` in readonly ONLY (the flat surface can never leak orphan/descendant information); shadow/serve delegate exactly; the M2 read surface (`readHistory`/`resolve`/`window` and below) is UNCHANGED and still delegates |
| `accept` (mirror ingest) | delegates to the ingest hook ONLY if `/run/secrets/ingest_token` is privately mounted; the producer authenticates SEPARATELY through the frozen bounded constant-time Bearer gate (`ServerIngest`; cookies never an ingest credential); no token configured ⇒ 401; no hook ⇒ retryable 503 — existing fail-closed/shadow quarantine-retry semantics preserved |
| Served index (authenticated) | the `#dark-forest-root` mount marker gets `data-readonly="true"` and `data-canvas-origin="<trusted origin>"` injected EXACTLY ONCE (ServerApp `PrivateReadonlyIndex`), text/html + `Cache-Control: no-store` (+ nosniff/DENY). Covers `/dark-forest`, `/dark-forest/` and the explicit `/dark-forest/index.html` asset — NO alias route. D3: markers/attributes are PLAIN escaped strings (the D2 triple-quote literal-backslash bug class is gone; the spec tests the ACTUAL `browser/web/index.html` markup), and relative `href="./` / `src="./` asset references are rewritten to ABSOLUTE `/dark-forest/` paths so the bare `/dark-forest` index is fully usable. EVERY anomaly (missing canvas origin, missing/unreadable asset, malformed UTF-8, missing/duplicate marker) fails closed with `503 {"error":"readonlyIndexRefused"}`; the raw file is never served as-is. |
| Topology hooks / Plant/Manage/Explain | `PrivateWriteRefused` / algebras absent by construction (unchanged) |
| Sessions/identity | unchanged: ONE atomic external-gateway verification (`private_auth.sessions`, digests only, bounded individual actor, mandatory expiry, revocation filter); a MISSING identity (null actor row) now explicitly fails closed (anonymous); NO issuer, NO mock, NO picker |
| Mirror-bound gateway resolver (D5) | shadow/serve resolve through the IDENTICAL existing resolver (`fromPool(pool)`, default `mirrorChecks = false` — frozen SQL byte-for-byte). READONLY resolves through `PrivateGatewaySessions.SelectActiveMirrorSql`: the SAME active-digest SELECT (SAME two parameters incl. expiry) PLUS, ATOMICALLY within the SAME SELECT, EXISTS checks against the CURRENT mirror membership — a `membership_grants` Read row for the session actor on forest `'main'` / workspace `'mirror'` AND the `workspaces` registration. One SELECT = ONE consistent snapshot, so a grant revoke (or de-registration) cuts the session on the very next HTTP request AND every WS outbound revalidation. The injectable synthetic test route (lookup seam) is unchanged. |
| WS revocation guard (D3/D4) | the private **READONLY** WS upgrade wires an optional `revalidate: Option[IO[Boolean]]` callback (`IO.defer`, FRESH `privateSessionPair` gateway lookup) into `authenticatedUpgrade` (ENTIRELY within ServerApp — `WsSession` NOT edited); shadow/serve and every non-private stack keep the frozen `None` composition. The gate covers EVERY outbound frame **including the keepalive Ping** (`WsSession.keepAliveStream` enqueues it into the SAME takeOutbound buffer every keepalive cadence — periodic idle re-check with NO extra timer); ONLY Close bypasses (no payload — the RFC6455 close handshake completes). Valid ONLY for the STRICTLY SAME actor AND MANDATORY EXPIRY EQUALITY with the value attached at upgrade (rotation/revocation/missing breaks it); errors fail closed. On the FIRST failed check: ONE sequential cut — sticky `Ref[Boolean]`, once-only `WsSession.terminate` (close frame + end-of-stream sentinel + hub unregister + M2 shutdown) and the terminal `Refuse(Unauthenticated)` frame emitted via the gate stream itself; every later data frame drops (never leaks), the normal close passes, the sentinel ends the stream. `revalidate = None` reproduces the FROZEN composition BYTE-FOR-BYTE. |
| Workers/leases | none (no worker in ANY mode; no leases/auto-release) |
| Trusted origin | unchanged strict `OriginGuard.checkPrivate` gate on every app route; the mirror producer is trusted by the mounted token, never by origin |
| Loopback/no-seed | real data only via the mirror import path; host publishing 127.0.0.1-only is a compose/deployment invariant checked by `isolation-check.sh` |

`PrivateMain.allResources` is `private[server]` (D2): the SINGLE wiring entry point with
the same logic as `run` — no test bypass, no second wiring path (a synthetic isolated E2E
may acquire these resources through it only).

## Files

- `isolation-check.sh` — static deployment-isolation preflight (usage:
  `bash tools/m8/serve/isolation-check.sh`). Verifies fixed-substring invariants in
  `PrivateMain.scala` (readonly mode + fence semantics + fixed container constants +
  four-key closed env surface + readonly-only refusal + NO-seed mirror/bootstrap wiring +
  `private[server] allResources` + reads wrapper), `ServerApp.scala` (the injection
  surface: mount marker + `data-readonly`/`data-canvas-origin`) and
  `abacus/stack/compose.yaml` (loopback-only publish, read-only root filesystems,
  `cap_drop: ALL`, `no-new-privileges`, `pull_policy: never`, digest-pinned images, app env
  surface limited to the permitted PrivateConfig keys, file-reference-only secrets). ANY
  missing invariant fails the whole check (exit 1); there are no warnings. The script
  executes nothing but `grep`/`sed`/`sort` against repository files.

## Cross-lane integration needs (report to coordinator)

1. **C (postgres store) — HARD COMPILE DEPENDENCY**: `darkforest.postgres.PgStore` must
   expose `createForMirror(url: String, user: String, password: String,
   dbConcurrency: Int, workspace: String): PgStore` (POSITIONAL args, per the D2 decision).
   The lane-D wiring assumes the return type is the SAME `PgStore` the fence already wraps
   (`ForestReadStore` + `IngestStore`); if C returns a different type, adjust
   `PrivateMain.mirrorBootstrap` only. NO seed of any kind; migrations bookkeeping stays
   EXACTLY V1–V9 (readiness probe unchanged).
2. **Compose lane (J/E)**: `abacus/stack/compose.yaml` still carries the M5 label
   `darkforest.rollout: shadow-only` and two-key env comments; a readonly deployment needs
   `DF_PRIVATE_MODE=readonly` + `DF_PRIVATE_WORKSPACE` + `DF_PRIVATE_CANVAS_ORIGIN` (+ the
   `ingest_token` secret when mirror ingest is wanted). Lane D did NOT edit the template;
   `isolation-check.sh` B4c now permits the readonly-only pair in the template env surface.
3. **Doc lane**: `server/m5-private.md` §1/§2 still document the two-mode M5 contract; the
   readonly addition needs a doc update by whoever owns that file.
4. **Browser lane**: the served-index injection is server-side only; the browser reads
   `data-canvas-origin` from `#dark-forest-root` exactly once (M7CanvasLinks contract). No
   browser file was touched. `data-readonly="true"` is additive for the browser lane's use.
5. **Gateway/IdP lane**: unchanged — `private_auth.sessions` remains the ONLY identity
   source. Mirror ingest identity is the privately mounted token, NOT a session.

## Risks / limitations (honest, static)

- `PgStore.createForMirror` does not exist yet in this checkout (C contract, per D2) —
  the lane-D code will not compile until C lands it; the exact expected signature is
  reported above.
- `isolation-check.sh` checks fixed substrings, not YAML/Scala semantics: it is a
  preflight aid, never a substitute for the coordinator's gates (D4 adds A14 legacy-flat
  refusal + A15 `split(String, Int)` grammar checks).
- D4 legacy-flat refusal: `lookup`/`history` return `None` in readonly — any future M1
  surface consumer must treat `None` as "no data" (the frozen WsSession `handleHistory`
  already answers `Right(None)` with no frame; no other server production path calls
  these methods).
- D5 mirror-bound resolver: EVERY readonly session verification (HTTP gate + each WS
  outbound revalidation) now joins `membership_grants`/`workspaces` inside the same
  SELECT — one extra consistent-snapshot read per verification, no second round-trip.
  The forest/workspace literals (`'main'`/`'mirror'`) are the fixed private constants;
  a future workspace rename must update the SQL AND `PrivateConfig` together.
  Ingest comment fix (D5): missing bearer => 401 (no token configured OR no
  `Authorization` header — auth gate runs BEFORE the hook); hook unavailable AFTER
  authentication (shadow `UnavailableScope`, operational fault) => 503.
- D3/D4 revocation guard: EVERY gated outbound dequeue (payload frame AND keepalive Ping)
  runs a FRESH external gateway lookup — a busy socket pays one SELECT per frame, an idle
  one per keepalive interval; no throttling was added (the decision mandates "fresh each
  time"). The terminal refusal rides the gate stream BEFORE the once-only cut, so it is
  emitted before the close frame in every ordering.
- The revocation gate applies to the PRIVATE READONLY WS upgrade ONLY — shadow/serve
  private upgrades and every non-private/demo stack pass `None` and are byte-identical
  (guarded by the D4 shadow frozen-composition test).
- The `readonly` mode reuses the single shared ingest bearer token (frozen M3 contract);
  per-producer identity would require a new secret structure (out of lane-D scope).
- `DF_PRIVATE_WORKSPACE="/"` is refused (no empty segments) — a workspace AT the root is
  meaningless and fail-closed; document if a deployment ever needs otherwise.
- Canvas-origin DISTINCTNESS is interpreted as "not equal to the runtime authority"
  (same host AND effective port ⇒ refused). If the coordinator meant only "a separately
  configured origin", relax the equality check in `parseCanvasOrigin`.
- Nothing here authorizes operational activation; deployment requires separate
  authorization (abacus/rollback.md §4/§9).