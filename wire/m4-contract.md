# DarkForest wire contract — M4 management, explanation & read family

**Status: M4-F1 promoted to `wire/` (M4-F2 grant); M4-F2 additive read
extensions delivered the same slot (§8). Draft provenance: the four F1 files
originated in `target/verification/m4-F-draft/` (left untouched as the draft
record). STATIC ONLY for F2: no build, sbt, test or check script was run;
every claim is source-level. Synthetic only: no real data, no real external
actions, no credentials anywhere.

Scope owned by this contract:

- `wire/src/main/scala/darkforest/wire/M4Protocol.scala` (NEW, ADT + bounds)
- `wire/src/main/scala/darkforest/wire/M4Codec.scala` (NEW, strict codec)
- `wire/src/test/scala/darkforest/wire/M4CodecSpec.scala` (NEW, hand-pinned tests)
- `wire/src/main/scala/darkforest/wire/M4ViewCodec.scala` (M4-F2 NEW: view/info shapes)
- `wire/src/main/scala/darkforest/wire/{M2Protocol,M2Codec}.scala` (M4-F2 ADDITIVE
  trailing fields: `Watch.view`, `History.rich`, `M2NodeRecord.info`)
- `wire/src/test/scala/darkforest/wire/M4ViewCodecSpec.scala` (M4-F2 NEW tests)
- this document.

M1 `browser/contract.md`, M2 `browser/m2-contract.md` and M3 `browser/m3-contract.md`
are FROZEN and UNTOUCHED; everything here is ADDITIVE. Core
`darkforest.core.{Management, ManagementStore}` and
`darkforest.core.management.{Explanation, ExplanationStore}` (M4-A1/A2, frozen) are
the single source of the closed vocabularies — the wire REUSES them, it never copies
or extends them, and the wire NEVER grants anything.

---

## 1. Negotiation and routing

- The browser hello `clientId` prefix **`m2:m3:m4:`** (still starts `m2:` and
  `m2:m3:`) earns the existing `welcome` → `m2.supported` → `m3.choices` sequence
  PLUS exactly ONE `m4.capabilities` announcement per connection.
- Routing is exclusive: a frame belongs to the M4 family exactly when its
  TOP-LEVEL `type` starts with `m4.` (`M4Codec.routesToM4`, string- and
  escape-aware scan). Every other family decoder rejects `m4.*` frames by design.
  Raw `m2:`, `m2:m3:` and M1 clients never receive any `m4.*` frame.
- **Single socket**: the whole M4 family shares the ONE existing WebSocket
  connection. No second socket, no side channel, no polling endpoint.
- Capability announcement (server → client, once per negotiated connection):

```json
{"v":1,"type":"m4.capabilities","manageEnabled":true,"manageGranted":true,"explainEnabled":true}
```

`manageEnabled` = injected feature-switch state (fail-closed default disabled);
`manageGranted` = the actor's ACTUAL Read+Manage membership grant; `explainEnabled`
= injected explanation config state. Purely informational — every guard is
re-checked server-side per command; the wire never grants.

## 2. Client frames (browser → server)

| type | keys (exact, closed) | bounds |
|---|---|---|
| `m4.manage` | `commandId`, `action`, `targets[{conversationId, observedRev}]` | commandId ≤128; action ∈ archive/delete; **1..32** unique pinned targets (core `Management.MaxWireBatchTargets`); conversationId strict node shape; observedRev canonical decimal STRING (exact 64-bit, ≥0) |
| `m4.manageStatus` | `commandId` | ≤128; requester-only receipt lookup / reconnect path |
| `m4.myClaims` | `limit`, `afterConversationId?`, `correlation?` | limit integer literal 1..100; cursor = last delivered conversation id (keyset, never an offset); correlation ≤128, opaque, echoed |
| `m4.explain` | `commandId`, `conversationId`, `nodeId`, `eventSeq` | commandId ≤128; ids strict node shape; eventSeq = opaque decimal `node_events.seq` string (digits, 1..18, no leading zeros) — NEVER a raw producer id |
| `m4.explainStatus` | `commandId` | ≤128; requester-only status (re-authorised per call) |

Pins: **no client-supplied `actor`, `grant` or `enabled` key** (server-supplied
facts — unexpected-key refusal); no uuid, no viewport/filter/pagination state as a
write precondition; a corrected attempt is ALWAYS a new explicit command (new
commandId) — there is no retry channel; command IDs share the global
`(forest, actor, commandId)` receipt key space of every family.

Example (SYNTHETIC):

```json
{"v":1,"type":"m4.manage","commandId":"cmd-m4-7f2b","action":"archive",
 "targets":[{"conversationId":"conv-oak-target","observedRev":"7"},
            {"conversationId":"conv-oak-second","observedRev":"0"}]}
```

```json
{"v":1,"type":"m4.explain","commandId":"cmd-m4-9a1c","conversationId":"conv-oak-target",
 "nodeId":"session:7c1f","eventSeq":"17"}
```

## 3. Server frames (server → browser)

| type | shape |
|---|---|
| `m4.capabilities` | `manageEnabled`, `manageGranted`, `explainEnabled` (all booleans) |
| `m4.manageResult` | `commandId`, `action`, `replayed`, `results[{conversationId, outcome, revision?, jobState?}]` — results ALWAYS in request order, ≤32; answers `m4.manage` AND `m4.manageStatus` |
| `m4.claims` | `correlation?`, `claims[{conversationId, workspace, claimRev, state}]` — ≤100 rows |
| `m4.explainResult` | `commandId`, `outcome` ∈ reserved/refused/unavailable, `replayed`, `state?`, `refusal?`, `report?` — answers `m4.explain` AND `m4.explainStatus` |
| `m4.refused` | EXACTLY `commandId` + `code` ∈ unavailable/commandIdReuse/disabled — no data leakage |

Closed per-target `outcome` vocabulary (core `ManageOutcome`, no wire copy):
`accepted(rev)` / `noop(rev)` / `unavailable` / `notOwner(rev)` / `conflict(rev)` /
`blocked` / `ineligible(rev)`. The `revision` key is REQUIRED exactly when the
outcome carries one and FORBIDDEN otherwise. `conflict` carries the FRESH observed
revision (explicit re-pin required; never auto-retried). `jobState` ∈
queued/dispatched/uncertain/applied/cancelled, re-authorised PER TARGET — `None`
when the target is inaccessible or holds no job (never a disclosure). **No owner
identity, no actor, ever in any client frame.**

`m4.claims` rows are the owner's OWN active/archived conversations only: no
deleted disclosures (a `deleted` state is a decode refusal by construction), no
hidden live entries, no history/evidence/other actors, no `owner` key (self-only
by construction). `claimRev` is a canonical decimal string.

`m4.explainResult` combination rules (closed):

- `reserved` ⇒ `state` ∈ pending/dispatched/ready/failed present; `report` present
  ONLY when `state == ready` (and required then);
- `refused` ⇒ `refusal` ∈ disabled/unauthorized/conversationUnavailable/
  eventNotFound/eventMismatch/notAFailure present, nothing else;
- `unavailable` is GENERIC (no receipt, access lost, or another actor's command):
  carries NOTHING else — no state, no report, no revision. A `None` store lookup
  never leaks.

Ready report (SYNTHETIC content — the store never performs a real external
action): `{summary, warnings[], evidence[{eventSeq, excerpt}]}`, bounded piecewise
AND in total at the core hard ceilings (`ExplanationBounds`: summary ≤4096,
≤256 warnings ×4096, ≤64 evidence ×65536, TOTAL ≤65536 chars); the injected
`ExplanationConfig` caps tighter server-side at settle time. An over-bounded
report is refused at the frame boundary, never truncated, never stored whole.
Evidence carries the opaque decimal seq only — never raw producer ids, never
credentials.

Example (SYNTHETIC):

```json
{"v":1,"type":"m4.manageResult","commandId":"cmd-m4-7f2b","action":"archive","replayed":false,
 "results":[{"conversationId":"conv-oak-target","outcome":"accepted","revision":"7","jobState":"queued"},
            {"conversationId":"conv-oak-second","outcome":"conflict","revision":"8"}]}
```

```json
{"v":1,"type":"m4.explainResult","commandId":"cmd-m4-9a1c","outcome":"reserved","replayed":false,
 "state":"ready","report":{"summary":"synthetic note","warnings":["tool error at step 3"],
 "evidence":[{"eventSeq":"17","excerpt":"bounded synthetic excerpt"}]}}
```

## 4. Strictness standard (shared with M1/M2/M3)

- `darkforest.wire.ingest.StrictJson` preflight FIRST: duplicate object keys at
  ANY depth (escaped aliases like `"command\u0049d"` caught), lone/unpaired
  surrogates, embedded NUL, raw control characters, malformed number grammar,
  integers > 2^53-1, nesting > 32, trailing content — all refused before any
  value exists. Decode never throws; every failure is a closed `WireError`.
- Version: top-level `v` MUST be the integer literal `1` (`1.0`, `"1"`, `2`,
  missing all refused). Integer-form exactness is preserved (no ujson
  round-trip): a `5.0` limit is refused where `5` is accepted.
- Closed key sets per frame; unknown AND duplicate keys refused. Ids use the
  strict `Validate` node/conversation shapes; workspace ids the M3 identifier
  charset; ALL 64-bit revisions are canonical decimal strings (`Counter`) —
  never JSON numbers.
- Frame-size discipline: the structural bounds above keep every frame small;
  the transport bound `Protocol.MaxClientMessageBytes` (64 KiB) stays the
  server-enforced outer cap. No raw producer ids or contents ever cross the
  boundary in either direction.

## 5. Division of responsibilities

- **This draft (wire only)**: ADTs, bounds, strict codec, closed vocabularies
  (reused from core), hand-pinned round-trip + malformed tests.
- **Server/store (separate, later grant)**: maps `m4.*` frames to
  `ManagementStore.submitManage/manageReceipt/myClaims` and
  `ExplanationStore.requestExplanation/explanationStatus`; enforces grants, the
  feature switches and the tighter injected config caps; sends `m4.capabilities`
  once per negotiated connection; the worker driver pulls `takeManageWork` /
  `takeExplanationWork`, calls SYNTHETIC adapters outside transactions and
  settles. Nothing here performs or schedules any external action.
- No M2 view-field changes (another worker owns those next).

## 6. Test inventory (`M4CodecSpec`, written — NOT run in this static slot)

Hand-pinned, deterministic, shared tree (wireJVM + wireJS once a build slot is
granted); no test name uses a gate word, no conditional/environment-dependent
test:

1. `routesToM4` exclusive top-level routing (incl. payload-substring and family
   exclusivity against M1/M2/M3 decoders);
2. all five client frames round-trip (incl. the exact 64-bit revision ceiling);
3. `m4.manage` refuses actor/grant/enabled/extra keys;
4. batch bounds: empty, 33 refused, exactly 32 accepted, duplicates refused,
   non-object entries refused;
5. revisions are exact decimal strings (numbers, negatives, floats, leading
   zeros, >64-bit refused; `"0"` and `2^63-1` accepted);
6. strict id shapes incl. the three exceptional producer prefixes;
7. opaque decimal `eventSeq` only (raw producer ids, `0`, leading zeros, 19
   digits, numbers refused);
8. `myClaims` limit 1..100 integer-literal-form only; optional keys;
9. capabilities booleans-only round-trip;
10. `manageResult`: every outcome, revision presence/absence rules both ways,
    closed job-state vocabulary, order preserved, >32 results refused;
11. claims pages: active/archived only, `deleted` refused, `owner` key refused,
    >100 rows refused, numeric claimRev refused;
12. `explainResult` closed combinations (reserved/ready/refused/generic
    unavailable, every refusal key, half-typed combinations refused);
13. report bounds piecewise AND total (individually legal pieces overflowing the
    TOTAL refused, never truncated);
14. `m4.refused` exactly commandId + code, closed vocabulary;
15. StrictJson preflight: escaped-alias duplicates, surrogates, NUL, raw control
    chars, depth, trailing content, malformed numbers;
16. version literal `1` exactly; missing keys never throw;
17. vocabulary exhaustiveness vs the core shared enums (a new core case fails
    the match).

## 7. Promotion checklist

- F1 DONE: the four draft files were promoted to `wire/` under the F2 grant
  (overwrite refused; the `target/verification/m4-F-draft/` originals are kept
  as the draft record).
- A granted build slot must still run `wireJVM/test` + `wireJS/test`
  unfiltered (JDK 21 / Node v24.22.3) before acceptance — F1/F2 are static.
- No build.sbt change was needed (wire already dependsOn core; `StrictJson`
  is `private[wire]` and reused from the same package).

## 8. M4-F2 additive READ extensions (frozen-shape compatible)

Additive trailing fields on the M2 family; **the frozen M1–M3 JSON is
byte-identical whenever an additive value is at its default** (the encoder
omits the key entirely; the decoder accepts absent AND null as the default).

### 8.1 Fixed API (core types, Scala trailing defaults)

- `M2ClientFrame.Watch(..., folds, view: Option[darkforest.screen.m4.M4Filters.State] = None)`
  — the OPTIONAL pure client filter state routed over the SERVER-wide
  authorized window. View-private: NEVER a write or window precondition,
  NEVER a client clock source.
- `M2ClientFrame.History(..., limit, rich: Boolean = false)` — `true` ONLY
  for a negotiated browser query that uses
  `darkforest.core.Reads.readRichHistory`; the wire transports the flag, the
  server enforces the policy (plain pages stay the default).
- `M2NodeRecord(..., claim, info: Option[darkforest.core.RunInfo] = None)` —
  the OPTIONAL bounded public run summary (ten fields only; parent /
  conversation / born / profile / transcripts / raw producer ids are
  UNREPRESENTABLE in `RunInfo`).

### 8.2 Wire shapes and bounds (`M4ViewCodec`, explicit)

`"view"` (optional object inside `m2.watch`; ALL seven State fields required,
unknown keys refused — a client-supplied `now`/clock is an unknown key):

```json
"view": {"search": "err", "excludedWorkspaces": ["piny"],
         "excludedOutcomes": ["finished"], "excludedActions": ["idle"],
         "failedOnly": true, "unclaimedOnly": false,
         "time": {"kind": "last", "seconds": 3600}}
```

- `search`: string ≤180 (`M4Filters.MaxSearchLength`), no control characters;
- exclusion sets: arrays ≤64 entries, each non-empty ≤64 chars (duplicates
  collapse — the semantic carrier is a `Set`; the encoder emits SORTED for
  determinism);
- `time` closed seconds-only shape: `{"kind":"all"}` /
  `{"kind":"last","seconds":N}` with 1 ≤ N ≤ 31536000 (one year) /
  `{"kind":"custom","from":F,"to":T}` with finite, non-negative F ≤ T within
  the 2^53 exact bound. NO absolute client time source exists.

`"rich"` (optional boolean inside `m2.history`): absent/null = `false`;
non-boolean refused.

`"info"` (optional object inside an `m2.opened`/`m2.chunk`/`m2.patch` node;
ALL ten `RunInfo` fields required, unknown keys refused):

```json
"info": {"workspace": "oak", "state": "running", "activity": "tool",
         "badge": "", "used": 12.5, "capacity": 100.0, "input": 3.0,
         "output": 7.5, "runSeconds": 42.0, "waitUntil": null}
```

- text fields: `workspace`/`badge` bounded ≤64 (empty allowed — the closed
  default fallbacks), `state` ≤32, `activity` null or non-empty ≤64;
- numerics (`used`/`capacity`/`input`/`output`/`runSeconds`/`waitUntil`):
  null or FINITE, NON-NEGATIVE, ≤ 2^53 (the exact-integer bound).

Duplicate object keys at ANY depth (frame-level pre-scan), unknown keys,
wrong types and out-of-bound values are all refused; decode never throws.

### 8.3 Callsite relay (F2 relay note, for the owners)

All existing `Watch`/`History`/`M2NodeRecord` callsites OUTSIDE wire are
constructor-based (server `M2Session`/`WsSession`/`M2SessionState` + specs,
browser `M2Stream`) and stay source-compatible via the trailing defaults — no
server/browser change is REQUIRED by F2. Owners MAY now: browser `M2Stream`
pass `view`/`rich`; server `M2Session` decode `view` for server-wide
authorized filter reads and gate `rich` on `readRichHistory`; the F1 `m4.*`
WS shapes are UNCHANGED (the H session/worker draft keeps working as-is).