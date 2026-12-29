# M9 integration lane — `e2e/m9/` (STATIC DRAFT; NOT executed)

Owner: the M9 integration lane (assigned area: `tools/m9/audit/`, `e2e/m9/`,
`M9`-prefixed server suites). Every file here is NEW; the frozen sibling
harness modules under `e2e/harness/**` are IMPORTED, never edited. Nothing
here was executed by the writing lane; the first live run belongs to the
coordinator's authorized build/e2e slot. No pass/fail claim is made anywhere
in this directory — the cases are fail-closed by construction (a missing
observation FAILS its evidence id; an unrecorded id is never a pass).

## Contents

| File | Role |
| --- | --- |
| `fixture.mjs` | Shared synthetic fixtures: identities, frozen canonical UUIDs, frozen evidence-id inventories, bounded waits, strict-order `connectM9` handshake, M3/M1 frame builders, read-only PgHarness count helpers, observer-event builders. |
| `two-user-plant.mjs` | CASE `m9-two-user-plant` — 13 evidence ids; the real stack under a two-creator workload. |
| `denial-matrix.mjs` | CASE `m9-denial-matrix` — 12 evidence ids; the protocol-level denial matrix (direct sends, NOT disabled UI). |

Companion server suites (NEW, `M9`-prefixed, additive only — no existing
support/guard/coverage file edited):

| File | Role |
| --- | --- |
| `server/src/test/scala/darkforest/server/M9TestSupport.scala` | Shared fixtures: synthetic identities, frozen UUIDs/clock, real `MemoryStore` over `SyntheticSeed`, count-only helpers, bounded latches. |
| `server/src/test/scala/darkforest/server/M9OptInPlantSpec.scala` | 9 tests: opt-in negotiation, private refusal receipts, registered-vs-granted independence (invalid workspace/profile), cross-family command-key uniqueness, canonical uuid shape, pending-unclaimable; WS-level handshake order, plant→pending, status-as-reconnect-lookup. |
| `server/src/test/scala/darkforest/server/M9CreatorOwnershipSpec.scala` | 8 tests: born-exclusive-claimed rev 1, per-conversation independence, teammate read, release/reclaim chain, replay-without-resurrection, stale owner/revision, delayed M1 actions, disconnect lifetime. |
| `server/src/test/scala/darkforest/server/M9RecoveryRaceSpec.scala` | 8 tests: restart recovery (read-only `abandoned` + settle-once), uncertain dispatch terminal, store-boundary response loss/retry, observation-first duplicate race, new-root discovery, revocation before dispatch + on a live socket, dispatch ordering/bounds. |

## Evidence inventories (frozen; each id recorded EXACTLY ONCE, first verdict wins)

`m9-two-user-plant` (13): `optin-handshake`, `independent-plants`,
`pending-privacy`, `pending-unclaimable`, `first-visible-creator-claim`,
`teammate-read`, `release-reclaim`, `replay-no-resurrection`,
`disconnect-lifetime`, `observation-first`, `new-root-discovery`,
`direct-send-denial`, `effect-ledger-exact` (all prefixed
`m9-two-user-`).

`m9-denial-matrix` (12): `unauthenticated-ws`, `foreign-origin`,
`unnegotiated-m3`, `smuggled-actor-uuid`, `invalid-workspace`,
`invalid-profile`, `outsider-actor`, `reader-no-plant`, `stale-revision`,
`cross-family-reuse`, `duplicate-replay`, `terminal-no-visibility` (all
prefixed `m9-denial-`).

Every recorded detail is COUNT-ONLY (counts, phases, closed vocabularies,
revision numbers, HTTP/WS close codes) — never message bodies, raw payloads,
cookies, tokens or identifying examples.

## What is VERIFIED vs SYNTHETIC vs BLOCKED (honest separation)

- **VERIFIED NATIVE TWO-USER E2E — NOTHING YET.** No run has happened; the
  cases below are prepared, fail-closed tests over the REAL stack (real
  server JVM + real isolated PgStore + real WS + the run-owned fake Canvas
  stub), but a "verified native two-user E2E" claim requires the coordinator's
  executed run under `e2e/run` and will only exist after it. This README and
  the case modules NEVER claim an unexecuted pass.
- **SYNTHETIC FIXTURES.** All identities (ana/ben/rae + the unaffiliated
  outsider), UUIDs, command ids, observer events and clock values are frozen
  synthetic constants (`SyntheticSeed` parity). The run-owned fake Canvas stub
  (`e2e/harness/plant.mjs`) supplies deterministic remote effects; NO real
  conversation content, live service, database outside the run-owned
  disposable isolation, credential or environment data is touched.
- **BLOCKED PREREQUISITES** (recorded precisely; the lanes that own them are
  named):
  1. **M9 private opt-in entry (create-server lane).** The M9 private
     Plant/New-tree entry has NO reported wire contract yet. Until the
     create-server lane reports it, the cases verify the FROZEN M3 plant
     surface only (`m2:m3:` negotiation + `m3.plant`/`m3.status`) and never
     claim the private entry. When the contract lands, a follow-up case (or
     an extension of phase 1) must be added by THIS lane.
  2. **Native Canvas enforcement (native lanes).** Handoff item 4 (native
     direct sends, agent controls, API paths, delayed/retried actions
     enforced INSIDE Canvas AND Scala) is owned by the native/Canvas lanes;
     the reference guard under `integrations/agent-canvas` alone is NOT
     sufficient and is NOT claimed here. This lane's coverage of "direct
     sends and agent controls" is the SCALA-SIDE protocol surface: raw WS
     frames (unnegotiated/smuggled/stale/delayed commands), raw HTTP (auth,
     origin, test-session whitelist), the ingest boundary, and agent-node
     observations — never a disabled-UI assertion.
  3. **Case registration (coordinator-owned files).** `e2e/harness/main.mjs`,
     `e2e/run` and `e2e/coverage.json` are sibling-owned; this lane does NOT
     edit them. The exact registration proposal is below.
  4. **M8 read-only preview / running installations.** Untouched by design;
     the M9 cases run on fresh run-owned disposable isolation only.

## EXACT coordinator registration proposal (NOT applied — sibling files are NOT owned by this lane)

Mirror the M7-style dynamic-import pattern in `e2e/harness/main.mjs` (the
sibling-owned modules must NEVER gate startup of any other case) and the
frozen plant-case overlay in the same file:

```js
      case "m9-two-user-plant": {
        // M9 integration lane: DYNAMIC import — the case module must never
        // gate startup of any other case (same discipline as m7-*/m6-real).
        const extraEnvM9 = {
          DF_INGEST_TOKEN: producerToken,        // in-memory synthetic producer token
          DF_M3_FAKE_CANVAS_PORT: String(stub.port),
          DF_M3_CANVAS_MODE: "synthetic",
          DF_M3_FAKE_CANVAS_NONCE: stub.nonce,
          DF_M3_CANVAS_TIMEOUT_MS: "10000",      // same bound as the frozen plant case
        };
        // (server restart with extraEnvM9 exactly like the plant/m6-real cases)
        const { runM9TwoUserPlant } = await import("../m9/two-user-plant.mjs");
        await runM9TwoUserPlant({ server, pg, recorder, stub, producerToken });
        break;
      }
      case "m9-denial-matrix": {
        // SAME overlay (the terminal-phase id needs the gated refusal directive).
        const { runM9DenialMatrix } = await import("../m9/denial-matrix.mjs");
        await runM9DenialMatrix({ server, pg, recorder, stub });
        break;
      }
```

with:

- `e2e/run`: the two case names added to the allowed-case list (the CASE_MODULE
  map style used by m7-*), mapping each case to ALL THREE of
  `e2e/m9/fixture.mjs` + the case module (+ `e2e/m9/two-user-plant.mjs` /
  `e2e/m9/denial-matrix.mjs` respectively);
- `e2e/coverage.json`: the 25 evidence ids inventoried above, each mapped to
  its case module and recorded EXACTLY ONCE;
- the `stub` lifecycle unchanged (harness-owned `startPlantStub()`; the cases
  clear directives and release gated replies in their `finally` blocks).

## Running the server suites (coordinator's build slot only)

The four M9 specs are plain munit suites on the existing `server` test axis
(`memory % "test->compile"` already reaches `MemoryStore` — no build change):

```sh
sbt "server/testOnly darkforest.server.M9OptInPlantSpec darkforest.server.M9CreatorOwnershipSpec darkforest.server.M9RecoveryRaceSpec"
```

Gate discipline (same as every frozen suite): NO `munit.ignore`, NO `assume`,
no filtered runs, no reserved gate marker word in any test title; sanitized
XML with zero skips/errors/failures; the suites never hang (bounded latches,
`LatchBoundMs` = 10 s).

## Determinism notes (why the pending window is deterministic)

- The creation worker is ONE-AT-A-TIME (`DispatchTakeLimit 1`) and its loop
  is sequential: while a create ack is gated by the stub, NO second job can
  dispatch and NO recovery tick can fire — the pending window is a
  deterministic gate, never a sleep.
- `armCreate({times: 1, mode: "hold"})` gates exactly ONE ack; the next
  create falls through to an immediate ack, so ONE `releaseHeld()` confirms
  a held creation plus its queued sibling deterministically.
- Plant order across two sockets is indeterminate, so the cases assert
  "exactly one held reply + exactly one create received + exactly one job
  still queued" WITHOUT assuming WHICH job was dispatched first.
- Every wait is deadline-bounded over observable state (SQL predicate, WS
  frame, stub ledger); fixed sleeps are NEVER evidence.

## Limitations / risks (honest)

- STATIC DRAFT: none of these files was executed by the writing lane; the
  first live run belongs to the coordinator's slot. Wire-level expectations
  (frame keys, close codes, outcome vocabularies, refusal shapes) were
  verified against the real sources (`WireCodec`, `M3Codec`, `WsSession`,
  `M3Session`, `SyntheticClaimRequests`, `Validate`, the V1/V7 migrations),
  but a compile/run mismatch is possible until the first authorized run.
- The two-user case relies on the frozen stub contract (`heldUuids`,
  `releaseHeld`, `armCreate`, `ledger`, `entry`); a stub contract change by
  its owner would require a coordinated update.
- `denial-matrix` phase 7 (outsider) exercises the test-session ACTOR
  whitelist (400 + no session): `maple` is deliberately NOT an authenticable
  e2e identity (the whitelist is ana/ben/rae); the unaffiliated-actor
  semantics (zero visibility) are covered at the store level by
  `M9CreatorOwnershipSpec`/`M9OptInPlantSpec`.
- Registered-but-ungranted-profile denial needs an injected `CreationConfig`
  (server-suite scope — covered by `M9OptInPlantSpec`); the e2e boundary uses
  the UNREGISTERED-profile variant under the standard fixture config.
- The M9 private opt-in entry, native Canvas enforcement and case registration
  remain BLOCKED prerequisites (see above); until then these cases claim
  NOTHING beyond the frozen M3/M1 surfaces they actually exercise.