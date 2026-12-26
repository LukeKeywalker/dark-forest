# DarkForest M3 — server outbox worker + fake Canvas adapter (executor D)

> **STATUS: CONTRACT v2 (R1 corrections folded in; frozen for the e2e worker). Written
> BEFORE implementation. Synthetic-only. Static-only slot — nothing below has been compiled
> or executed yet (C owns the wire build).**
>
> Scope (coordinator assignment): the production-shaped, bounded creation worker + fake Canvas
> adapter integration in the ACTUAL app. NO socket/protocol changes, NO live actions, NO real
> Plant/integration. Owned paths: `server/src/{main,test}/scala/darkforest/server/
> {*Canvas*,*Outbox*,*CreationWorker*}.scala`, `Main.scala`, `ServerConfig.scala`, this file.
> Upstream algebra: `core/.../Creation.scala` + `tools/engine/m3-creation.md` (executor B).
> Downstream: the e2e `plant` case (dark-forest-e2e.md) and the Node loopback stub — §6 is
> the EXACT contract that stub must implement.

---

## 1. Worker contract (rewrite plan §1 "outbox worker", §3 "Adding conversations and the Canvas boundary")

ONE Resource-scoped cats-effect worker fiber in `Main` (production entry point ONLY), started
AFTER bootstrap and CANCELLED cleanly on scope close (SIGINT/SIGTERM or resource release),
BEFORE the store/pool are released. Test-only `ServerApp` fixtures (`ServerTestSupport`,
`M2TestSupport`) NEVER acquire a worker — the worker is wired in `Main`, not in `ServerDeps`.

Loop (single fiber, strictly sequential — NO parallel dispatch, NO second worker):

1. **Recovery tick** (bounded, deadline-gated): at startup immediately (deadline 0), then
   every `m3OutboxRecoverMs`, run `store.abandoned(forest, nowMillis, RecoveryBatch)` —
   READ-ONLY, bounded (`RecoveryBatch = 32` < `Creation.MaxTakeBatch = 128`), dispatch-age
   ordered. Each rediscovered job goes through the **lookup-only** path (§4.1) — NEVER a
   create. This reconciles a crash after `takeWork` and before `settle`, INCLUDING remote
   success before local ack (e2e "worker crash after remote success").
   **Scheduling (R1 — no recursion, no hammering):** recovery runs ONLY on the periodic
   deadline, checked BETWEEN jobs (the loop is sequential, so it never races an in-flight
   dispatch). A dispatch-path settle-store failure merely marks the deadline as due — the
   next step runs at most ONE bounded pass and RESETS the deadline to `now + recoverMs`.
   Settle failures INSIDE a recovery pass never re-schedule (the periodic deadline alone
   retries). Therefore: at most one bounded pass per interval, no cascade, no retry loop of
   any mutation.
2. **Poll**: `store.takeWork(forest, 1, nowMillis)` — **ONE-at-a-time** dispatch. Grant/
   registration recheck happens atomically INSIDE `takeWork` (spec §2.4): a job whose
   requester lost Read+Plant is cancelled there (`Failed`/`accessRevoked`) and never handed
   out. The worker then **attempts the remote effect at most once** per dispatched job.
3. **Idle backoff**: an empty `takeWork` (or a store-call failure) sleeps the current backoff
   and doubles it, capped at `m3OutboxBackoffMaxMs`; any successful dispatch resets it to
   `m3OutboxPollMs`. Steady-state PG load bound: at most one bounded `takeWork` per
   `m3OutboxPollMs` (default 250 ms) + one bounded `abandoned` per `m3OutboxRecoverMs`
   (default 15 s).

### 1.1 Exactly-once semantics (deliberately precise — R1)

The worker guarantees **ONE dispatch attempt per job** and **NEVER re-creates** (no second
UUID, no retry of a mutation). It does **NOT** claim remote exactly-once: a timed-out /
malformed / failed dispatch MAY have taken effect remotely. Such outcomes are reconciled by
the read-only SAME-uuid lookup; when the outcome cannot be established the row stays terminal
`Uncertain` (never claimable, visible for explicit review). The store's attempt CAS makes the
LOCAL state transition (and therefore any confirmed effect) happen exactly once.

### 1.2 Database discipline (SAME `deps.dbPermits`, network never inside)

Every store call runs as `dbPermits.permit.use(_ => IO.blocking(storeCall))` — the SAME bounded
blocking semaphore the rest of the server uses. The permit (and thus the database interaction)
is released the MOMENT the store call returns, **before** any adapter/network call. A hung
adapter can never hold a database permit.

### 1.3 Cancellation / crash semantics

- Fiber cancellation interrupts the loop at any `IO.sleep`/await point. A cancellation during
  `takeWork`…`settle` leaves the job `dispatched`+`Pending` — the abandoned-dispatch state the
  NEXT startup's recovery tick reconciles. No effect is ever duplicated: recovery is
  lookup-only and settle is CAS-guarded.
- No crash injection exists in production code paths.

### 1.4 Logging (R1 — counts/closed codes ONLY)

Bounded, payload-free, **identifier-free** stderr log: `[darkforest] outbox: <message>` with
dispatch COUNTS, phase names, closed reason codes and exception CLASS names only. NEVER uuids,
workspace/profile values, request bodies, adapter payloads, nonces, credentials or user data.

## 2. Closed bounded terminal reason codes (worker-settled)

`settle` accepts ONLY these reason strings. Failed = DEFINITE (no remote effect happened /
the adapter answered); Uncertain = the outcome could NOT be established (terminal; never
claimable; visible for explicit review — rewrite plan §3).

| Phase | Code | Meaning |
|---|---|---|
| Failed (definite) | `bindingInvalid` | DISPATCH-path local binding check failed before any effect: job forest ≠ worker forest, uuid not canonical, `conversationId != canvas:<uuid>`, or workspace/profile outside the injected `CreationConfig`. **Never produced by recovery** (see below). |
| Failed (definite) | `unreachable` | loopback TCP connect failed OR the request was refused locally BEFORE send (over the byte bound) — NOTHING was sent, so no effect is possible |
| Failed (definite) | `handshakeFailed` | the synthetic-only handshake (§6) failed or the peer misbehaved during it (including a hello-ok nonce that does not identify this run) — NO action was ever sent |
| Failed (definite) | `unknownWorkspace` / `unknownProfile` / `uuidMismatch` | adapter's DEFINITE refusal codes (passed through) |
| Failed (definite) | `refused` | generic fallback for any adapter refusal code outside the closed set (still definite — the adapter answered the create) |
| Uncertain | `lookupUnresolved` | the direct response was ambiguous AND the read-only UUID lookup could not establish the outcome (not-found / timeout / malformed / error / binding mismatch), OR a recovery job belongs to a foreign forest |

(`accessRevoked` is the STORE-side cancellation code from `takeWork` — not worker-settled.)

**Definite vs uncertain rule (normative).** A failure is DEFINITE only when it is provable that
no request reached the remote: pre-send phases (connect, pre-send bound, handshake) or an
explicit adapter answer to the create. EVERYTHING else — timeout, malformed reply, uuid/
workspace/profile-mismatched reply, post-send transport error — is AMBIGUOUS: the worker does
ONE read-only lookup by the SAME uuid (§4.1) and settles `Confirmed` only on a positive
`found` with matching binding; otherwise terminal `Uncertain(lookupUnresolved)`.

**Recovery never settles a binding verdict (R1).** A rediscovered job was dispatched EARLIER,
so a prior remote success is possible even if the LOCAL registration/binding drifted since.
Recovery is therefore lookup-only: `found` (+ matching binding) establishes Confirmed;
anything else — including a binding that no longer validates locally — stays
`Uncertain(lookupUnresolved)`. A definite `Failed` is NEVER produced from recovery.

## 3. Adapter typed seam (`CanvasAdapter`)

```scala
trait CanvasAdapter extends AutoCloseable:
  def create(request: CanvasCreateRequest): IO[CanvasCreateReply]
  def lookup(uuid: String, workspaceId: String, profile: String): IO[CanvasLookupReply]
```

- `CanvasCreateRequest(forestId, uuid, conversationId, workspaceId, profile)`;
  `CanvasCreateReply = Accepted | Refused(code)`; `CanvasLookupReply = Found | NotFound`.
- `lookup` receives the dispatched job's EXPECTED binding so implementations validate any
  "found" answer against it; a mismatch RAISES `CanvasIoError` (ambiguous ⇒ worker settles
  Uncertain) — never a silent Found.
- Transport failures RAISE typed errors: `CanvasConnectError` / `CanvasHandshakeError`
  (DEFINITE — no action sent) vs `CanvasIoError` (AMBIGUOUS — action phase). The worker maps
  them per §2. The trait is the seam for a FUTURE authorized private integration only — no
  credential handling, URL configuration or live path exists in this milestone.

**Default (absent `DF_M3_FAKE_CANVAS_PORT`): `FakeCanvasAdapter`** — deterministic in-process
synthetic fake. Registration checks against the injected `CreationConfig` (synthetic default:
`oak` registered; `gardener`/`scout` profiles): unregistered workspace/profile or a broken
uuid/canonical-id binding ⇒ definite `Refused` with the §2 codes. Accepted creates are recorded
by uuid WITH their (workspace, profile) binding in a **CAPPED** insertion-ordered history
(`DefaultHistoryCap = 1024`, oldest evicted — synthetic bound only, never unbounded; an
evicted uuid simply answers NotFound afterwards). `lookup` validates the expected binding
against the record (mismatch ⇒ `CanvasIoError`). No faults, no clock, no randomness.

## 4. Worker state machine per dispatched job

1. **Binding check** (§2 `bindingInvalid`, dispatch path ONLY — forest + uuid + canonical id +
   config) → else settle `Failed(bindingInvalid)`; no adapter call.
2. **Create** — effect ATTEMPTED AT MOST ONCE — with the adapter's per-phase wall-clock bound
   plus a worker-level backstop (`4 × m3CanvasTimeoutMs`; note the blocking socket phase is
   not cancellable, so the adapter's own deadline is the real bound).
3. Reply mapping:
   - `Accepted` (reply uuid + workspaceId + profile all matched) → `settle Confirmed`.
   - `Refused(code)` → `settle Failed(code mapped to the closed set)`; NO lookup.
   - `CanvasConnectError` → `settle Failed(unreachable)`; NO lookup.
   - `CanvasHandshakeError` → `settle Failed(handshakeFailed)`; NO lookup.
   - ANY other error/timeout (ambiguous) → §4.1 lookup.
4. **§4.1 ambiguous recovery lookup** — read-only, SAME uuid, expected binding supplied;
   never a second create: `found` + matching binding → `settle Confirmed`; `not-found` /
   timeout / malformed / error / binding mismatch → `settle Uncertain(lookupUnresolved)`.
5. **§4.2 settle** — `store.settle(forest, uuid, attempt, outcome, now)` under `dbPermits`.
   `Settled`/`Stale`/`Unknown` all log (counts/codes only) and continue. `Stale` is the CAS
   guard answering a duplicate/delayed settle — never an error, never a retry.
6. **§4.3 settle-store failure** — the store call itself raised: log the class name; on the
   DISPATCH path mark the recovery deadline as due (ONE bounded pass next step — §1); on the
   RECOVERY path do nothing (the periodic deadline alone retries). No mutation is ever retried
   in a loop. (Consequence, recorded: a definite refusal whose local settle fails degrades to
   `Uncertain` via recovery — terminal, never claimable, safe.)

Recovery-tick jobs (§1) go through §4.1 ONLY — never create, never a binding verdict (§2).

## 5. Configuration (ServerConfig additions; all additive with defaults)

| Env | Field | Default | Range | Meaning |
|---|---|---|---|---|
| `DF_M3_OUTBOX_POLL_MS` | `m3OutboxPollMs` | 250 | 50..60000 | idle poll interval (backoff floor) |
| `DF_M3_OUTBOX_BACKOFF_MAX_MS` | `m3OutboxBackoffMaxMs` | 5000 | 100..600000 | idle backoff cap |
| `DF_M3_OUTBOX_RECOVER_MS` | `m3OutboxRecoverMs` | 15000 | 1000..3600000 | periodic `abandoned` recovery deadline |
| `DF_M3_CANVAS_TIMEOUT_MS` | `m3CanvasTimeoutMs` | 2000 | 100..120000 | per network PHASE wall-clock bound (connect / handshake / action) |
| `DF_M3_FAKE_CANVAS_PORT` | `m3FakeCanvasPort` | ABSENT = in-process fake | 1024..65535 | selects the isolated loopback fake (§6) |
| `DF_M3_CANVAS_MODE` | (validated, not stored) | — | must equal `synthetic` | EXPLICIT synthetic-only activation; REQUIRED with the port |
| `DF_M3_FAKE_CANVAS_NONCE` | `m3FakeCanvasNonce` | — | 32..256 lowercase hex chars (even) | per-run handshake nonce; REQUIRED with the port; NEVER printed/logged/echoed in errors |

Fail-fast validation (never echoes secrets — the nonce is named by CATEGORY only): port set
without `DF_M3_CANVAS_MODE=synthetic` or without a valid nonce ⇒ startup configuration error;
mode/nonce set WITHOUT the port ⇒ error. The loopback adapter pins `127.0.0.1` in code AND
validates the port range at construction; there is NO host configuration, NO proxy support
(explicit `Proxy.NO_PROXY` socket), NO redirect handling, NO URL input, NO credentials.

## 6. E2E isolated loopback fake adapter — FROZEN wire contract v2 for the Node stub

**Selection.** `DF_M3_FAKE_CANVAS_PORT` set (numeric 1024..65535) ⇒ the JVM uses
`LoopbackCanvasAdapter`; absent ⇒ in-process `FakeCanvasAdapter`. The host is pinned to
`127.0.0.1` in code. The adapter is explicitly SYNTHETIC-ONLY and performs no action before a
successful handshake — a `create` is NEVER sent to an unrelated loopback port.

**Transport.** TCP to `127.0.0.1:<port>`, explicit `Proxy.NO_PROXY`. ONE connection per action:
connect → handshake → exactly ONE action → close (socket scoped: always closed). UTF-8, one
JSON object per line terminated by `\n`, no raw newlines inside (JSON escaping). Byte bounds:
request line ≤ 4096 bytes incl. newline (an over-bound request is refused locally BEFORE send
— definite `unreachable`); reply line ≤ 4096 bytes. Wall-clock bounds (R1): EACH phase has a
`DF_M3_CANVAS_TIMEOUT_MS` budget enforced BETWEEN reads — a trickle stream (bytes arriving
under the per-read socket timeout) cannot extend it. Concurrency: 1 (sequential worker).

**Handshake (per-run stub identification — R1 direction change).** The per-run nonce is
generated by the e2e harness IN MEMORY, passed to BOTH processes via environment variables
(`DF_M3_FAKE_CANVAS_NONCE`) — never printed, never logged, never on a command line. No real
credentials exist or are read.

1. Client → server: `{"kind":"hello","protocol":1,"synthetic":true}`
   — **the client NEVER sends the nonce** (it must not expose the nonce to a possibly-
   unexpected listener).
2. Server MUST answer (within the phase budget):
   `{"kind":"hello-ok","protocol":1,"synthetic":true,"nonce":"<the stub's per-run nonce>"}`
   - The hello-ok nonce proves to the client that the peer is THIS run's stub. The client
     requires: exact key set `{kind, protocol, synthetic, nonce}`, `protocol == 1`,
     `synthetic == true`, and `nonce ==` the client's configured nonce. ANY deviation
     (missing/extra/foreign nonce, wrong protocol, malformed JSON, duplicate keys, invalid
     UTF-8, silence) ⇒ the client fails the action DEFINITE (`handshakeFailed`) — no action
     was sent. The stub SHOULD also refuse (close) peers whose hello is malformed.
3. Only after a valid hello-ok may an action be sent.

**Actions (strict JSON; exact key sets; unknown kinds/keys ⇒ protocol violation).** Every
reply MUST carry `protocol: 1` and MUST NOT contain duplicate top-level keys.

- create — client → `{"kind":"create","protocol":1,"uuid":"<canonical>","conversationId":"canvas:<uuid>","workspaceId":"<ws>","profile":"<profile>"}`
  - accepted → `{"kind":"create-result","protocol":1,"uuid":"<SAME>","result":"accepted","workspaceId":"<SAME>","profile":"<SAME>"}`
    (EXACT keys; the echoed workspaceId/profile MUST match the request — the client validates)
  - refused → `{"kind":"create-result","protocol":1,"uuid":"<SAME>","result":"refused","code":"<bounded>"}`
    (EXACT keys; `code` appears ONLY here)
  - bounded refusal codes: `unknownWorkspace`, `unknownProfile`, `uuidMismatch`. The stub MUST
    perform the same registration checks as the fake (§3): registered workspace `oak`,
    registered profiles `gardener`/`scout`, canonical uuid, `conversationId == canvas:<uuid>`.
- lookup — client → `{"kind":"lookup","protocol":1,"uuid":"<canonical>"}`
  - found → `{"kind":"lookup-result","protocol":1,"uuid":"<SAME>","result":"found","workspaceId":"<recorded ws>","profile":"<recorded profile>"}`
    (EXACT keys; the recorded binding MUST be echoed — the client validates it against the
    dispatched job; a mismatch is AMBIGUOUS ⇒ Uncertain)
  - not-found → `{"kind":"lookup-result","protocol":1,"uuid":"<SAME>","result":"not-found"}`
    (EXACT keys — no binding fields)

A reply whose uuid / workspaceId / profile differs from the request/job, malformed JSON,
duplicate keys, wrong protocol, invalid UTF-8, unknown kind or an unexpected key set ⇒ the
client treats it per §2 (handshake phase: definite; action phase: ambiguous ⇒ lookup path ⇒
`Uncertain` unless a later lookup positively establishes it).

**Stub requirements for the e2e `plant` case** (the executor owns the Node implementation):

- independent call records (counting creates/lookups per uuid) + recorded create bindings;
- response-first vs observer-first: answer `accepted` normally, or RECORD the create and
  WITHHOLD the reply (the JVM then times out ⇒ ambiguous ⇒ lookup ⇒ `found` ⇒ Confirmed);
- worker-crash-after-remote-success: the stub survives a JVM kill (separate process) so the
  restart recovery tick finds the recorded create via lookup (echoing the recorded binding)
  and confirms without re-creating;
- timeout / failure / uncertainty injection per the case table;
- synthetic-only, loopback-only, no real credentials, no network paths beyond the one port;
- refuse (close) any action arriving before a valid `hello`.

## 7. Tests (static in this slot; NOT run)

- `CreationWorkerSpec` (fixture store `WorkerTestCreationStore` — a faithful minimal
  `CreationStore`, since `server` does NOT depend on `memory`; §9): real worker loop —
  definite accepted/refused/unknown-code/unreachable/handshake; ambiguous→lookup resolves
  (`found` ⇒ Confirmed; `not-found`/error ⇒ Uncertain); no second create (call counts);
  backstop timeout ⇒ ambiguous; cancellation/crash/restart-take recovery (zero re-creates);
  revocation (`accessRevoked`, adapter never called); CAS stale/duplicate settle; foreign-
  forest job ⇒ `bindingInvalid`; **recovery never settles a binding verdict** (drifted
  registration ⇒ Uncertain; drifted-but-found ⇒ Confirmed); settle-store failure ⇒ deadline-
  gated single pass; **repeated settle failures stay bounded (no recursion/hammering, no
  re-create)**; permits NOT held during the network phase; idle backoff keeps permits free.
- `CanvasAdapterSpec`: fake registration/determinism/binding-mismatch/CAPPED history
  (eviction); loopback adapter vs the in-test §6-v2 stub (nonce-free hello assertion,
  hello-ok missing/foreign nonce ⇒ DEFINITE with zero actions, garbage/oversized/silent
  hello, mismatched uuid/workspace/profile on accepted AND found, protocol != 1, duplicate
  keys, malformed UTF-8, unknown kind, oversized reply, refusal passthrough/collapse,
  **trickle-stream wall-clock cut**, constructor port-range guard — tests NEVER probe
  unowned ports); `ServerConfig` §5 validation incl. nonce-never-echoed.

## 8. Integration points

- `Main.allResources`: acquires `CanvasAdapter.resource(config)` + the worker (only when the
  bootstrapped store is a `CreationStore`) AFTER `ServerApp.start`; release order on shutdown:
  worker fiber cancelled → adapter closed → Ember stopped → … → store/pool closed.
- `ServerConfig`: additive defaulted fields + env validation (§5); the nonce is never rendered
  in the banner (the banner prints the worker/canvas status and the loopback PORT only).
- Upstream: `CreationStore` (B) is called exactly as specified in `tools/engine/m3-creation.md`;
  no store-side changes are needed or made by this worker.
- Downstream: the e2e harness starts the Node stub (§6 v2) and sets `DF_M3_FAKE_CANVAS_PORT` +
  activation + nonce; the worker's startup recovery tick then reconciles any dispatch left by
  a previous process.

## 9. Risks / open items (recorded, not blockers)

1. **Static-only slot**: nothing here is compiled/run yet. The worker spec uses a test-fixture
   store because `server` does not depend on `memory`; a coordinator-approved build wiring
   (`memory % Test` on the server module, B's grant) would allow re-running the SAME worker
   scenarios against the real interpreters. Flagged, not done here.
2. `settle Confirmed` grant-recheck design point (m3-creation.md §7) is unchanged: an
   in-flight dispatch is recovered per its REAL remote outcome.
3. A definite refusal whose LOCAL settle fails degrades to `Uncertain` via recovery (terminal,
   never claimable, safe) — recorded consequence of "no mutation retry loops".
4. The loopback fake trusts the harness-provided nonce; a real private Canvas adapter is a
   LATER decision with its own credential design — out of scope, no hooks for it exist.
5. Recovery batch (32) bounds one pass; a larger backlog drains over successive periodic
   ticks (age-ordered, oldest dispatches first).
6. The fake's capped lookup history (1024) evicts oldest entries — a synthetic bound only;
   production interpreters hold the durable record.
