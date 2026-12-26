# DarkForest M3 — private Canvas protocol contract (executor K)

> **STATUS: STATIC SLOT — authored, NOT compiled, NOT executed, NOT accepted.** Synthetic-only.
> **R1 static corrections folded in** (invalid-path fail-closed on BOTH create and lookup;
> sanitized capability invocation; attempts-vs-effects test wording; pure closed body renderer;
> operation-model wording). The REAL private transport / credential contract and any deployment
> remain **UNAUTHORIZED and unwired**. No real access is authorized; nothing in this milestone
> connects to any service.
>
> Owned paths (this slot): `server/src/main/scala/darkforest/server/PrivateCanvasAdapter.scala`
> (NEW), `server/src/test/scala/darkforest/server/PrivateCanvasFakeCapability.scala` (NEW, test
> scope), `server/src/test/scala/darkforest/server/PrivateCanvasAdapterSpec.scala` (NEW), this
> file. No other path touched; no Main/ServerConfig/profile/env/flag changes; no commits.

---

## 1. Purpose and standing

Rewrite milestone 3 requires: *"wire Plant through a fake then authorized private adapter, and
reconcile ambiguous results."* Two protocol surfaces now exist, and they are COMPLEMENTS:

1. **ACTIVE wired D paths** (`server/m3-outbox.md`, FROZEN v2): `FakeCanvasAdapter`
   (in-process deterministic default) and `LoopbackCanvasAdapter` (e2e isolated loopback fake,
   §6 wire contract), selected by `CanvasAdapter.resource(config)`. Unchanged by this slot.
2. **This injectable OFFLINE contract** (`PrivateCanvasAdapter`): the legacy AUTHORIZED adapter
   SHAPE (`darkforest/host/plant.py` + `darkforest/host/canvas.py`) expressed as a
   transport-injected `CanvasAdapter` implementation. It exists so the future authorized private
   integration has a proven, closed protocol surface to map onto 1:1. It is wired NOWHERE: no
   config, env var, flag or profile selects it; `Main`/`ServerConfig` are untouched.

The adapter takes an **already-authorized capability** by injection. The ONLY synthetic transport
is the test-scope in-process `PrivateCanvasFakeCapability`. The adapter itself performs no IO,
loads no credentials, configures no URLs/endpoints, and never connects to anything.

## 2. Hard guarantees (normative)

- **Offline only**: no credential loading, no URL/endpoint configuration, no networking, DNS, or
  any IO beyond the four injected capability methods. No code path in `PrivateCanvasAdapter.scala`
  can reach a service — the seam has no generic request surface.
- **No arbitrary request execution**: the capability models EXACT legacy operations (§3), never
  `request(method, path, payload)`. The typed ADTs + `PrivateConversationRequest.renderBody` are
  an **OPERATION MODEL, not yet a literal wire contract**: the pure renderer emits the closed
  legacy snake-case/nested key set (`conversation_id`, `workspace:{kind,working_dir}`,
  `agent_profile_id`); a future authorized transport maps it onto the real API. No
  authentication, wiring or live transport exists here.
- **No user-supplied paths**: the by-id path is built ONLY from a validated canonical uuid; the
  working dir comes ONLY from the injected trusted mapping.
- **No hidden extra actions**: exactly the legacy call sequence (§4) — a definite workspace
  refusal skips the profile read (legacy early refusal), nothing else is ever called.
- **No payload in exceptions/diagnostics**: fixed structural messages; exception CLASS names
  only; refusal codes are never echoed unless whitelisted.
- **Bounded/cancelable**: every capability call is wrapped in the injected per-call wall-clock
  timeout (constructor-bound 1..120000 ms); `IO.timeout` cancels cleanly.
- **Fail closed**: pre-validation invalid uuid/path/profile (INCLUDING untrimmed values and
  malformed mapped paths on BOTH create and lookup), missing registration, unknown/malformed/
  missing evidence, capability errors, timeouts and duplicate post-create conflicts produce
  either a DEFINITE pre-validation refusal (zero capability calls; on create) or an AMBIGUOUS
  `CanvasIoError` (everything else, incl. lookup-side invalid evidence). There is NO effect
  before validation and NO inference anywhere.
- **Sanitized capability invocation**: capability calls are taken BY NAME and suspended
  (`IO.defer` + capture), so a synchronous throw BEFORE any capability IO exists can never
  escape; every failure — sync throw, raised error (incl. definite-looking Connect/Handshake
  classes), timeout — is re-raised as a payload-free AMBIGUOUS `CanvasIoError` naming only the
  exception CLASS. Constructor and case diagnostics are fixed structural strings (payload-free).
- **At-most-once effects**: the adapter never retries and never re-creates; that discipline
  remains the worker's (§4 of `server/m3-outbox.md`) and the store's CAS. TESTS count ATTEMPTS
  (outbound call ledgers) vs recorded EFFECTS separately: a remote reply implies ONE attempted
  POST with ZERO effects on a definite refusal; a local denial has ZERO attempts.

## 3. The seam — exact legacy operations

`PrivateCanvasCapability` (four typed methods; paths are the documented 1:1 mapping in
`PrivateCanvasOps`):

| Method | Legacy operation | Data shape |
|---|---|---|
| `fetchWorkspaces()` | `GET /api/workspaces` | legacy `{"workspaces":[{"path":…,"name":…}]}`; validation consumes `path` only → `PrivateWorkspaceRegistry(paths)` |
| `fetchAgentProfiles()` | `GET /api/agent-profiles` | legacy `{"profiles":[{"id":…,"name":…}]}`; validation consumes `id` only → `PrivateProfileRegistry(ids)` |
| `postConversation(req)` | `POST /api/conversations` | OPERATION-MODEL rendering of the EXACT legacy body via the pure `PrivateConversationRequest.renderBody` (ujson): `{"conversation_id": uuid, "workspace": {"kind": "LocalWorkspace", "working_dir": path}, "agent_profile_id": profile}`. NOT yet a literal wire contract — a future authorized transport maps it onto the real API. → `PrivateCreateOutcome` |
| `fetchConversation(uuid)` | `GET /api/conversations/{canonicalUUID}` | READ-ONLY recovery lookup ONLY; uuid validated canonical before the call → `PrivateConversationOutcome` |

**Assumed response shapes** (documented assumptions — a real capability implementation must map
onto these; unsupported binding proof yields UNCERTAINTY, §6):

- create ack / by-id info: `{"id": <uuid>, "workspace": {"kind": "LocalWorkspace",
  "working_dir": <path>}, "agent_profile_id": <profile>}`. The witness type makes EVERY field
  optional: an incomplete ack is ambiguous, never a verdict. NOTE: legacy `plant.py` checks only
  `result.get("id") == cid`; this contract is STRICTER on purpose (exact uuid AND matching
  workspace kind/path/profile witness required).
- HTTP 404 on the by-id lookup ⇒ `Missing` — the ONLY definite not-found.
- HTTP 409 on the create ⇒ `Conflict` — a duplicate post-create conflict is AMBIGUOUS (the
  remote may already hold the id): lookup only, never an automatic retry. The legacy transient
  set (`canvas.py`: 409/429/500/502/503/504) is uniformly ambiguous evidence.

## 4. Adapter semantics

**Definite pre-validation refusals (zero capability calls), in order** (mirroring `plant.py`;
values are rejected when untrimmed):
canonical lowercase uuid (`uuidMismatch`) → `conversationId == canvas:<uuid>` (`uuidMismatch`) →
trusted workspace mapping exists (`unknownWorkspace`) → mapped path is a valid absolute POSIX
folder, no `..`, ≤ 4096 chars, no control chars, trimmed (`unknownWorkspace`) → profile text shape
(1..256, no control chars, trimmed) and the LOCAL allowlist (`unknownProfile`). ON LOOKUP the
same evidence failures (incl. an INVALID mapped path) fail closed as AMBIGUOUS with zero calls.

**Then the legacy sequence**: workspace-registry read → (only if registered) profile-registry
read → `POST /api/conversations`. Unregistered ⇒ definite `Refused` with the closed code; a
workspace refusal skips the profile read.

**Definite vs ambiguous** (maps onto `server/m3-outbox.md` §2 via the shared typed errors):

| Outcome | Class |
|---|---|
| pre-validation refusal on CREATE (zero calls) | DEFINITE `Refused(unknownWorkspace/unknownProfile/uuidMismatch)` |
| invalid lookup evidence (uuid/mapping/PATH shape/allowlist; zero calls) | AMBIGUOUS `CanvasIoError` |
| unregistered remote workspace/profile | DEFINITE `Refused` (closed code), zero posts |
| whitelisted capability refusal code | DEFINITE `Refused` passthrough |
| incomplete/mismatched/untrimmed ack or found witness | AMBIGUOUS `CanvasIoError` |
| non-whitelisted refusal code (never echoed) | AMBIGUOUS `CanvasIoError` |
| `Conflict` (duplicate post-create) | AMBIGUOUS `CanvasIoError` |
| capability error / timeout / synchronous throw / malformed evidence (any phase) | AMBIGUOUS `CanvasIoError` (sanitized: CLASS name only) |

**Lookup** (`GET /api/conversations/{uuid}`): `Found` ONLY on an exact uuid AND full matching
witness; `Missing` is the only definite not-found; everything else is ambiguous — the adapter
never answers a mismatched witness with a silent Found.

**Authorization boundary**: local author authorization remains the STORE's responsibility before
dispatch (`plant` reserves/refuses; `takeWork` rechecks grants and cancels revoked jobs — the
adapter is NEVER called for them). The injected mapping/allowlist are LOCAL bounds on the trusted
capability, not grants; the adapter performs no actor authorization.

## 5. Relationship to the active D synthetic path

`FakeCanvasAdapter` (default) and `LoopbackCanvasAdapter` (e2e §6 v2) remain the ACTIVE wired
paths, selected exactly as before; `PrivateCanvasAdapter` joins NEITHER selection. Both surfaces
share the worker's definite/ambiguous mapping: this adapter raises the SAME typed errors
(`CanvasIoError` = ambiguous) and returns the SAME closed `CanvasCreateReply`/`CanvasLookupReply`
vocabulary, so the worker code is unchanged whichever adapter it holds.

## 6. Uncertainty and recovery

Unsupported binding proof (missing fields, wrong kind/path/profile/id, partial acks) yields
UNCERTAINTY by construction: ambiguous ⇒ the worker's read-only SAME-uuid lookup ⇒ `Confirmed`
only on a positive full-witness match; otherwise terminal `Uncertain(lookupUnresolved)` (never
claimable, visible for explicit review). Never inference, never a second uuid, never an automatic
retry. Recovery of abandoned dispatches remains lookup-only per the worker contract.

## 7. Tests (STATIC — authored, NOT run until the coordinator's explicit grant)

`PrivateCanvasAdapterSpec` (munit, bounded waits, no test may hang) against the purely
in-process fake capability:

- connector level (13): exact closed sequence + body + path constants; PURE body renderer pinned
  by independent re-parse (exact snake-case/nested keys + rendered literal); stable-id
  confirmation (full witness → Accepted; mismatched lookup → ambiguous); allowlist + registration
  gates with zero posts; definite pre-action failures with ZERO capability calls (invalid uuid/
  conversation id/relative/`..`/control-char/empty profile); timeout-after-recorded-success then
  same-id lookup with no retry; eleven mismatched/partial/UNTRIMMED ack variants all ambiguous;
  unknown evidence fail-closed (generic error, non-whitelisted code never echoed, whitelisted
  passthrough, Conflict→lookup resolves); capability SYNCHRONOUS throws (registry/POST/lookup)
  captured + sanitized (CLASS name only, no payload); hung lookup times out to ambiguous (never
  Found); payload-free diagnostics (cause message/class-only rules); bounded hung-capability
  timeout; lookup fails closed with zero calls incl. INVALID/untrimmed mapped paths.
- worker level (7) via the REAL `CreationWorker.dispatchJob` over the REAL `darkforest.memory.
  MemoryStore` (test scope via build.sbt `memory % "test->compile"`; NO store harness duplicated):
  exact body + stable id + Confirmed exactly once + conversation row; timeout-after-recorded
  success → same-id lookup → Confirmed, never re-created; definite remote refusal via the POST
  reply → ONE attempted POST, ZERO recorded effects, Failed with the whitelisted code, no lookup;
  unregistered remote profile → registry refusal with ZERO POST attempts; local denial → ZERO
  capability attempts at all; ambiguous ack + unresolved lookup → terminal Uncertain, no
  conversation row, effect at most once; Conflict → ambiguous → recorded binding → Confirmed.

The fake's scripted seams (`postScript`/`lookupScript`/registry overrides/`postDelayMs`/
`recordPosts`) are TEST-ONLY; no production code path uses them. Its record store is CAPPED
(1024, oldest evicted — synthetic bound only).

## 8. Risks / handoff

1. **Static slot**: nothing compiled or executed; the grant to run `server/testOnly
   darkforest.server.PrivateCanvasAdapterSpec` belongs to the coordinator.
2. **Real private transport**: a future authorized implementation supplies an already-authorized
   capability mapping 1:1 onto the seam (its own credentials/origin policy stay OUTSIDE this
   contract). The injector owns the capability lifecycle; `close()` is a no-op by design.
3. **Strictness delta vs legacy**: the full-witness requirement is stricter than `plant.py`'s
   id-only check. If a real Canvas cannot prove kind/path/profile in its ack/found evidence,
   results stay visibly uncertain — intended fail-closed behavior, recorded here.
4. **No runtime widening**: no env/flag/profile/config surface, no Main/ServerConfig change, no
   network/paths exposed. Deployment and real-service wiring remain separate, later authorizations.
5. The fake is a SANDBOX, not a model of real Canvas semantics (no auth, no partial-failure
   realism beyond the scripted seams); conformance against a real adapter is a later gate.

## 9. Files (this slot)

- `server/src/main/scala/darkforest/server/PrivateCanvasAdapter.scala` — seam + adapter (NEW).
- `server/src/test/scala/darkforest/server/PrivateCanvasFakeCapability.scala` — synthetic
  in-process capability (NEW; test scope only).
- `server/src/test/scala/darkforest/server/PrivateCanvasAdapterSpec.scala` — tests (NEW).
- `server/m3-private-contract.md` — this file.