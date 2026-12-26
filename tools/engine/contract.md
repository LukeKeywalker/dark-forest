# DarkForest M1 — Worker A engine contract

> ## 🟢 BUILD RELEASED
> **Worker A has RELEASED the sbt build slot to executor B (wire) as of this edit.** No further
> `sbt` invocations by Worker A until the coordinator re-assigns the slot. Worker A retains
> `build.sbt` file ownership but makes **no edits to it** while B builds. All ten projects remain
> in the root aggregate. Worker A continues non-sbt source work (laws content, verification,
> scripts, `./verify`) and will send a final report for build follow-up when its source edits are
> complete. The gate-compatible laws entry point (`./verify laws`) runs the **unfiltered root test**
> (plus Stainless on the exact decision, scratch-mutation negative controls and a fresh-result name
> check), never partial targets. All script/source edits for this review are now written; see §9.

**Owner: Worker A (direct executor, build owner). Status: PUBLISHED — reconciles with
`browser/contract.md` (executor B).** Last updated: M1 phase 1 (published before
core/memory/postgres/laws/verification implementation so B's wire/browser/server can
integrate against stable names).

This is the coordination point for: the sbt build, the shared production core decision,
the memory + PostgreSQL stores, migrations/seed, the isolated PostgreSQL lifecycle,
Stainless proofs, conformance/lock/negative-control checks and the `./verify` dispatcher.

B owns: `wire/`, `browser/`, `characterization/`, and the screen DSL subdir
`core/src/main/scala/screen/` (package `darkforest.screen`). A owns: `build.sbt`,
`project/`, the rest of `core/` (package `darkforest.core`), `memory/`, `postgres/`,
`laws/`, `verification/`, `tools/engine/`, `./verify`, `.gitignore` (additive).

---

## 1. Build layout and pinned toolchain

- sbt **1.10.7** (`project/build.properties`), JDK **21** (`/usr/lib/jvm/java-21-openjdk-amd64`),
  Scala **3.3.6**, sbt-scalajs **1.17.0** (matches the Scala.js IR of munit_sjs1/upickle_sjs1),
  Node **v24.22.3** (`~/.nvm/versions/node/v24.22.3`).
- Cross-source convention (matches B): shared/cross sources live in `<module>/src/main/scala`,
  platform-only sources in `<module>/jvm|js/src/main/scala`; tests in `<module>/src/test/scala`.
- Projects (ids): `coreJVM`, `coreJS`, `wireJVM`, `wireJS`, `browser` (JS, Laminar, ES modules),
  `memory` (JVM), `postgres` (JVM), `laws` (JVM), `verification` (JVM), `server` (JVM, Ember 0.23).
- **Root `.aggregate` includes ALL ten projects** (coordinator directive + `state/rewrite-90057e75/M1-CHECKS.md`):
  `coreJVM coreJS wireJVM wireJS browser memory postgres laws verification server`. The full build is
  checked unfiltered; included projects are kept even while a dependency (B's `wire`/`browser`, the
  `server` follow-up) does not yet compile. Failures are reported to the coordinator/B, never hidden by
  exclusion, skipped tests, softened assertions or filtered runs.
- Pinned dependency versions (all verified resolvable on Maven Central at publish time):
  cats-effect 3.5.7, http4s 0.23.30 (core/dsl/ember-server), fs2 3.11.0, upickle 3.3.1,
  munit 1.0.4, scalacheck 1.18.1, discipline-core 1.4.0, postgresql 42.7.7,
  laminar (sjs1) 17.1.0, scala-parallel-collections 1.0.4.
- `wireJVM`/`wireJS` consume B's flat `wire/src` tree as the shared cross source.
  `browser` depends on `wireJS` (+ Laminar, `ModuleKind.ESModule`). `server` depends on
  `wireJVM` + `postgres` (+ http4s/cats-effect/fs2). A does not write `wire/`, `browser/`,
  `server/` sources; those are B/follow-up. If B's trees do not yet compile for JS, that is
  reported as a coordination item, not silently fixed by A.

## 2. Core decision API (`darkforest.core`, pure, JVM+JS, Stainless-consumed verbatim)

The production decision is written **once** in `core/src/main/scala/darkforest/core/Decision.scala`
and consumed verbatim by both interpreters and by the Stainless harness
(`verification/stainless/`). It uses only Scala-runtime constructs Stainless's dotty frontend
verifies: top-level `enum`s with qualified case patterns, case classes, `Long` arithmetic and
string equality. **No `scala.Option` pattern matching** in the verified module (ownership is the
`Ownership` enum); no third-party dependencies.

```scala
// Ids (opaque-ish case classes over String)
final case class ForestId(value: String)
final case class ActorId(value: String)
final case class ConversationId(value: String)
final case class WorkspaceId(value: String)
final case class CommandId(value: String)

enum Ownership:            // never scala.Option in the verified module
  case Unowned
  case Owned(by: ActorId)

enum ConversationStatus:   // run/conversation lifecycle for claim eligibility
  case Growing
  case Failed
  case Settled

final case class ConversationState(
  id: ConversationId, workspaceId: WorkspaceId,
  status: ConversationStatus, archived: Boolean, hidden: Boolean,
  ownership: Ownership, claimRev: Long)

enum Eligibility:          // facts computed by the interpreter (grants/lifecycle/visibility)
  case Eligible            // proceed to revision + ownership checks
  case Unauthorized        // -> Unavailable (missing/hidden/no grant)
  case IneligibleLifecycle // -> Blocked
  case PendingProtectedAction // -> Blocked

enum Intent:
  case Claim(observedRev: Long)
  case Release(observedRev: Long)

enum Reply:                // mirrors wire Outcome vocabulary (browser/contract.md §5)
  case Unavailable
  case Blocked
  case Conflict(observed: Ownership, observedRev: Long)
  case Unchanged(rev: Long)
  case AlreadyClaimed(owner: ActorId, rev: Long)
  case NotOwner(rev: Long)
  case RevisionExhausted(rev: Long)
  case Claimed(rev: Long)
  case Released(rev: Long)

object Decision:
  val MaxClaimRev: Long = Long.MaxValue
  // The single pure decision, used by memory AND postgres AND the Stainless harness.
  def decide(before: ConversationState, actor: ActorId,
             eligibility: Eligibility, intent: Intent): Reply
  // Pure state effect of a Reply (None = no change). Shared by both interpreters.
  def apply(before: ConversationState, reply: Reply): Option[ConversationState]
```

Decision order (first applicable condition wins; plan §3 "Claim policy"):
1. `Unauthorized` -> `Unavailable` (never identifies owner).
2. `IneligibleLifecycle` / `PendingProtectedAction` -> `Blocked`.
3. `intent.observedRev != before.claimRev` -> `Conflict(fresh ownership, fresh rev)`
   (even if the actor owns it again).
4. Claim by current owner -> `Unchanged(same rev)`; claim by another while held ->
   `AlreadyClaimed(owner, rev)`; release by non-owner -> `NotOwner(rev)`.
5. A change that would overflow -> `RevisionExhausted(rev)`, no change.
6. Fresh claim on a free conversation / owner release -> `Claimed(rev+1)` / `Released(rev+1)`.

No leases, no time-based expiry anywhere (plan: a claim lasts until explicit release).

## 3. Store algebra (`darkforest.core.ForestStore`, synchronous; JVM interpreters)

Simple, blocking API for the server to wrap on its blocking executor. One atomic
`submit` = reserve receipt + `SELECT … FOR UPDATE` + recheck grants + shared `decide` +
persist state/audit/receipt/journal + increment `forest_head` under one transaction.

```scala
final case class Command(forestId: ForestId, actor: ActorId, commandId: CommandId,
                         conversationId: ConversationId, intent: Intent)
final case class CommandOutcome(reply: Reply, commandId: CommandId,
                                replayed: Boolean, revision: Long)
final case class Receipt(commandId: CommandId, inputHash: String,
                         outcomeKind: String, observedOwner: Option[ActorId], observedRev: Long)
final case class AuditEntry(seq: Long, forestId: ForestId, actor: ActorId,
                            conversationId: ConversationId, commandId: CommandId,
                            outcomeKind: String, revBefore: Long, revAfter: Long)
final case class JournalEntry(seq: Long, forestId: ForestId, conversationId: ConversationId,
                              op: String, revBefore: Long, revAfter: Long,
                              ownerAfter: Option[ActorId])
final case class HistoryEvent(seq: Long, conversationId: ConversationId,
                              sourceTime: Long, kind: String, data: String)

trait ForestStore extends AutoCloseable:
  def lookup(actor: ActorId, conversationId: ConversationId): Option[ConversationState]
  def submit(command: Command): CommandOutcome
  def receipt(actor: ActorId, commandId: CommandId): Option[Receipt]
  def audit(forestId: ForestId): List[AuditEntry]
  def journal(forestId: ForestId): List[JournalEntry]
  def head(forestId: ForestId): Long
  def history(actor: ActorId, conversationId: ConversationId, limit: Int): Option[List[HistoryEvent]]
  def close(): Unit
```

Idempotency: receipt reserved atomically under `(forest, actor, commandId)`. Identical input
(same `inputHash`) replays the recorded outcome after re-checking access; different input under
the same id is rejected (`CommandOutcome` with `Reply.Unavailable` + `replayed=false` is **not**
used — rejection is signalled by a distinct `SubmitRejection`; see §3a). Atomic head+journal:
changed rows, audit, receipt, journal batch and the `forest_head` increment commit together.

### 3a. Submit rejection (idempotency violation)

`submit` returns `CommandOutcome` on success/replay. Reusing a `commandId` with **different**
input throws `darkforest.core.CommandIdReuse` (a checked domain exception), never mutating state.

## 4. Isolated PostgreSQL lifecycle (reused by laws / e2e / reload)

Script: `tools/engine/pg-lifecycle.sh {start|stop|status|psql|url|env}`. Each run creates a
**unique, labeled** disposable Docker container `df-m1-pg-<run-id>` (labels `darkforest.m1=1`,
`darkforest.lifecycle=pg`, `darkforest.run=<run-id>`) from the **local** image `postgres:16-alpine`
(no pull). Bounded footprint: `--memory 512m --cpus 1.0`, a **tmpfs** data dir (256m), `--rm`, and a
random **loopback-only** host port; synthetic-only credentials. Run state lives in
`target/verification/pg.run` (`NAME`/`ID`/`RUN`, no secrets) and the connection env in
`target/verification/pg.env` (gitignored; `DF_PG_URL/DF_PG_USER/DF_PG_PASSWORD/...`). `stop`
resolves the container **by id** and verifies its label before `docker rm -f` — it never pre-deletes
or reuses a fixed name and never touches foreign containers. Failure paths emit a plain message only
(**no `docker logs`**, no secret output; the `env` verb masks the password). Existing project
postgres containers are never used or modified. The JDBC store connects only via `DF_PG_URL`
(loopback). Migrations run on first connect (`postgres.Migrations`).

## 5. Migration + synthetic seed (M0/M1 fixtures)

`postgres/src/main/resources/migrations/V1__initial.sql` creates forests (with `head`),
workspaces, memberships (grants), conversations (`owner_id` nullable, `claim_rev` bigint),
events (history), receipts, audit, journal. `postgres.Seed` inserts the M1 synthetic fixture:

- Forest `main`; workspaces **`oak`** (main) and **`maple`** (unrelated).
- Actors: **`ana`**, **`ben`** (workers: Read+Claim+Plant in `oak`), **`rae`** (read-only: Read in `oak`).
  None have grants in `maple`.
- Target conversation **`conv-oak-target`** in `oak`: status `Failed`, **unowned**,
  **`claim_rev = 7`**, with readable synthetic history rows (visible to `rae`).
- A second `oak` conversation and a `maple` conversation exist for negative controls
  (unrelated rows must not change; foreign workspace is unauthorized).

Seed is deterministic and idempotent (re-running `Seed` on a migrated DB is a no-op/refresh).

## 6. sbt targets and expected outputs (M1)

| Target | Purpose |
|---|---|
| `sbt coreJVM/test coreJS/test` | pure decision + domain laws on JVM and JS |
| `sbt memory/test` | deterministic reference interpreter |
| `sbt postgres/test` | JDBC store, migration, seed, real lock overlap (needs §4 PG up) |
| `sbt laws/test` | named ScalaCheck conformance vs memory + real postgres |
| `sbt verification/test` | negative controls + coverage inventory (needs evidence from laws/stainless) |
| `./verify laws` | orchestrate (explicit Java 21 / Node v24.22.3 / bounded sbt): PG lifecycle up under the shared build lock (fd 9 on `project/build.properties`, `flock -w 600`) → Stainless on the exact decision (fresh report; the 6 named proofs must be present+valid) → scratch-mutation negative controls (baseline-pass + per-mutant assertion evidence) → **unfiltered root aggregate test** (`sbt test`; gate-compatible, NOT a partial target) → fresh-result name check (suite/law names, fixed seed, example counts, zero discards/skips) → run-owned PG teardown. Extra args forwarded to sbt. |
| `./verify e2e …` | forwards to `./e2e/run` (B/follow-up); fails if absent |
| `./verify reload …` | forwards to `./tools/reload/run` (follow-up); fails if absent |

Stainless harness: `tools/engine/stainless-dist/dist` (pinned **0.11.6** dotty-standalone,
bundled z3/cvc5, user-space, already fetched). Runner `tools/engine/run-stainless.sh` verifies
`verification/stainless/*.scala` together with the **exact** `core/.../Decision.scala` +
`Ids.scala` sources and writes `target/verification/stainless-report.txt`.

## 7. Coverage inventory + negative controls (verification/), conformance laws (laws/)

The `verification` module (JVM) carries the M1 coverage inventory and a supplementary decision-level
negative-control spec; the authoritative negative controls are the scratch-source mutation harness
(`tools/engine/mutation-controls.sh`, a script) and the Stainless harness sits beside them. All checks
are aggregated and fail-closed (no skips).

**Negative controls — scratch source mutation** (`tools/engine/mutation-controls.sh`, the authoritative
mechanism per the coordinator review). A control that re-implements the decision inside a test proves
nothing about the production source, so this harness copies the REAL `Decision.scala` / `MemoryStore.scala`
into a scratch sbt tree under `target/` (gitignored; the repo sources are NEVER modified), plants exactly
one bug per control in the copied source, compiles that scratch copy, and runs the matching conformance
probe (memory interpreter, mirroring `ScenarioConformanceSpec`). Each probe FIRST runs against UNMODIFIED
sources in a baseline tree and MUST PASS (this validates the probe and establishes the comparison the
coordinator requires); the mutant copy MUST COMPILE — a *generic compiler failure* is rejected, never
counted — and its single focused probe MUST FAIL on the intended assertion. Because the baseline passes and
the mutant differs only by the planted bug, and each mutant tree carries one suite with one test, the
failing result is attributable to the mutation and is precisely the intended assertion (the fresh results
must show the probe suite and an assertion failure, with no ignored/skipped results). A mutant whose
assertion PASSES is "not caught" and fails the run. There are no filtered/skipped runs:
- `unchanged-label` — the owner no-op is mislabelled `Unchanged` → `Claimed` (Decision.scala).
- `stale-rev` — the stale-revision check is removed, so a stale claim never Conflicts (Decision.scala).
- `ownership-write` — `MemoryStore` drops the persisted ownership write (MemoryStore.scala).
Each perl mutation anchor is verified present-then-gone, so a silent no-op mutation cannot pass. A
supplementary decision-level `NegativeControlsSpec` remains in `verification/` (kept per the "existing
controls must stay" directive); the scratch harness above is the authoritative negative control.

**Coverage inventory** (`.../CoverageInventorySpec.scala`). Pins that the closed `Reply` vocabulary is
completely exercised: all nine kinds (`unavailable blocked conflict unchanged alreadyClaimed
notOwner revisionExhausted claimed released`) are each produced by a concrete probe and map to their
stable audit/wire `ReplyKind`; the pure `Decision.effect` split marks exactly `claimed`/`released` as
mutating. The store-level ineligible path (an explicitly **archived** conversation folded by `Policy`
into `IneligibleLifecycle` → `Blocked`) is exercised in `laws/ScenarioConformanceSpec`.

**Conformance laws** (`laws/`). `ConformanceLaws` is a real `org.typelevel.discipline.Laws` `RuleSet`
of named generator-driven properties, and `ConformanceLawsSpec` exercises the SAME rule set against
BOTH the memory reference and PostgreSQL with explicit ScalaCheck configuration: a FIXED initial seed
(reported), example count, collection size and discard ratio. The spec prints, per property and in
aggregate, the seed, the succeeded count and the discards (coordinator review). ScalaCheck also reports
its RNG seed on any failure, so a counterexample stays reproducible.
`ConformanceSpec` adds memory↔postgres parity plus **exact** audit-count properties; `ScenarioConformanceSpec`
runs the named fresh/stale/future/same-owner-no-op/refused/exhausted/change-back scenario matrix PLUS named
idempotent-replay/`commandId`-reuse, concurrent same-command race (one fresh win + one replay) and a
PostgreSQL revoked-grant case (replay re-authorises against current access: no recorded outcome, no claim,
no revision leak; the revoke is serialised in its own committed transaction) on both interpreters,
re-reading persisted replies, receipts, unrelated owner/revision and effects; `CoreLawsSpec`
and `LockOverlapSpec` (bounded `pg_blocking_pids`/`pg_locks` evidence for commit AND rollback) complete the suite.

**Stainless proofs** (`verification/stainless/ClaimProofs.scala`, run by `tools/engine/run-stainless.sh`
against the exact `Decision.scala`+`Ids.scala`): **six named proofs, 48/48 VCs valid (0 invalid/unknown)**.
The five original obligations plus `releaseEffectRequiresOwnership` — for ARBITRARY ownership/actor a
release effect can only arise when the actor is the current owner — and `realChangeIncrementsExactlyOnce`
generalised from "free claim with capacity" to ANY changed effect incrementing the revision exactly once.

## 7a. M1 claim-boundary review cards (coordinator directive)

Quick-reference cards for reviewing the M1 claim/release boundary. "NoChange" means the effect leaves
ownership, revision, journal and head untouched. Every row is exercised by the named check listed.

| # | Boundary condition (arbitrary actor/ownership unless noted) | Expected reply | Effect / side effects | Verified by |
|---|---|---|---|---|
| 1 | Fresh eligible claim on Unowned, capacity remains | `Claimed(rev+1)` | TakeOwnership: owner→actor, rev+1, journal+head | DecisionSpec; scenarios; Stainless `freshEligibleAcquisitionSucceeds` |
| 2 | Observed revision ≠ current (stale or future) | `Conflict(fresh ownership, fresh rev)` | NoChange | scenarios; Stainless `staleRequestsPreserveState` |
| 3 | Owner re-claim at the current revision (no-op) | `Unchanged(rev)` | NoChange | scenarios; mutation `unchanged-label` |
| 4 | Foreign claim while held | `AlreadyClaimed(owner, rev)` | NoChange | scenarios |
| 5 | Non-owner release | `NotOwner(rev)` | NoChange | scenarios; Stainless `onlyOwnerCanRelease` |
| 6 | Owner release | `Released(rev+1)` | ReleaseOwnership: owner→Unowned, rev+1, journal+head | scenarios; Stainless `onlyOwnerCanRelease` |
| 7 | Claim at `MaxClaimRev` (no capacity) | `RevisionExhausted(rev)` | NoChange (never wraps) | scenarios; Stainless overflow guards |
| 8 | Archived / ineligible lifecycle | `Blocked` | NoChange | scenarios (explicit archived fixture) |
| 9 | No access, or grant revoked (replay re-authorises) | `Unavailable`, `revision=-1` | NoChange; NO revision leaked | scenarios; revoked-grant test |
| 10 | Idempotent replay (same `(forest,actor,commandId,input)`) | recorded outcome, `replayed=true` | no re-audit / re-journal / head bump | replay scenario |
| 11 | `commandId` reused with DIFFERENT input | `CommandIdReuse` thrown | nothing changes | replay scenario |
| 12 | Concurrent same-command submissions | one fresh `Claimed`, one replay | effect exactly once | race scenario; `PgStore` advisory lock |
| 13 | ANY changed effect (arbitrary ownership, not just free claim) | — | revision increments exactly once | Stainless `realChangeIncrementsExactlyOnce` |
| 14 | A release effect (arbitrary ownership/actor) | — | implies `before.ownership` was that actor | Stainless `releaseEffectRequiresOwnership` |

Serialization / ordering cards (PostgreSQL):

| Boundary | Guarantee | Verified by |
|---|---|---|
| Same-command submissions | advisory xact lock taken BEFORE the receipt check; a concurrent retry blocks instead of double-executing | race scenario; `PgStore.lockCommandKey` |
| Grant revocation vs. an in-flight commit | grant rows locked `FOR UPDATE` so they cannot be revoked between decision and commit | revoked-grant test; `LockOverlapSpec` |
| Journal + head | journal rows and the `forest_head` increment commit together (atomic) | scenarios; `LockOverlapSpec` (commit AND rollback) |
| Receipt re-authorisation | a replay is re-scoped/re-authorised by actor/forest/target + CURRENT access | revoked-grant test |

## 8. Reconciliation with B (browser/contract.md)

- B's `darkforest.screen.{MessageKey, ObservedClaim, RefusalCode, ClaimIntent, Screen, Grant}`
  are **B-owned** and already present; A's `darkforest.core` does **not** depend on them. The
  server/follow-up maps `screen.ClaimIntent`/`ObservedClaim.observedRev` → `core.Intent` and
  `core.Reply` → `wire.Outcome` (vocabularies already match: Claimed, Released, Unchanged,
  Conflict, AlreadyClaimed, NotOwner, Unavailable, Blocked, RevisionExhausted).
- B's wire `Counter` (decimal-string 64-bit) ↔ core `claimRev: Long`: conversion via
  `Counter.toLong` (guarded to Long range) at the server boundary.
- A's `Reply.Conflict(observed: Ownership, observedRev)` maps to B's `Result`/`Receipt`
  `observed: ClaimBadge(owner, claimRev)`; `Ownership.Owned(a)` ↔ `ClaimOwner.Owned(a)`,
  `Unowned` ↔ `ClaimOwner.Unset`.

## 9. Progress log (measured evidence; appended as work lands)

- [phase 1] Toolchain verified: JDK 21.0.13, sbt launcher present, Node v24.22.3, docker usable
  (user in `docker` group), Maven Central reachable. `postgres:16-alpine` image available locally.
- [phase 1] Stainless 0.11.6 dotty-standalone fetched to `tools/engine/stainless-dist` and
  confirmed to verify pure Scala 3 (`require`/`assert`/`ensuring`, top-level enums, sealed
  traits, Long overflow, string equality). `scala.Option` **pattern matching** is unsupported by
  the frontend → decision module avoids it (uses `Ownership` enum). `import stainless.lang.*`
  shadows `scala.Option`; proof files must not rely on it for stdlib Option.
- [phase 1] Dependency versions pinned and verified resolvable (see §1). B's wire/browser/screen
  trees located and read; screen DSL confirmed pure + JS-compatible; A's core kept independent.
- [phase 2] Build green for M1 modules. `coreJVM` + `coreJS` compile and **13/13 decision tests pass on each**.
  Stainless 0.11.6 verifies the exact decision source: **44/44 VCs valid, 0 invalid/unknown** across the
  five named proofs (`freshEligibleAcquisitionSucceeds`, `onlyOwnerCanRelease`, `realChangeIncrementsExactlyOnce`,
  `staleRequestsPreserveState`, `twoSerializedClaimsCannotBothWin`) + internal overflow/exhaustiveness guards.
  Report: `target/verification/stainless-report.txt`. Runner: `tools/engine/run-stainless.sh`.
- [coordination] **B's `wire/` does not currently compile** (B is actively editing it — error lines shifted
  between runs). Observed error classes: `ujson.Obj(fields*)` varargs/Seq mismatch, unqualified `Null` in
  ujson patterns, and a `HistoryRow(t, kind, data)` type mismatch. A owns neither `wire/` nor its fix; B or a
  follow-up must stabilise it.
- [aggregate] Root `.aggregate` now includes **all ten** projects per the coordinator directive and
  `M1-CHECKS.md` (`sbt projects` + `show root/aggregate` confirm all ten). `browser`/`server` depend on
  `wireJS`/`wireJVM`, so until B's wire compiles the root `test`/`browser/fullLinkJS` gate will fail on those
  targets; that failure is B's/follow-up's to clear and is reported here, not excluded. A's M1 modules
  (`coreJVM/coreJS/memory/postgres/laws/verification`) compile and test green independently and are what
  `./verify laws` gates.
- [laws] Conformance suite rebuilt to the coordinator review: `ConformanceLaws` is a real discipline
  `RuleSet` exercised on BOTH stores with configured count/discards; `ScenarioConformanceSpec` covers the
  fresh/stale/future/same-owner-no-op/refused/exhausted/change-back matrix on both interpreters with an
  explicit ARCHIVED ineligible fixture; audit assertions are now EXACT (not `<=`); `LockOverlapSpec` uses
  bounded PostgreSQL `pg_blocking_pids`/`pg_locks` evidence for commit and rollback.
- [verification] `CoverageInventorySpec` pins full nine-kind reply coverage + the effect split. The
  authoritative negative controls are now the scratch-source mutation harness
  `tools/engine/mutation-controls.sh` (unchanged-label / stale-rev / ownership-write), which mutates
  copies of the REAL `Decision.scala` / `MemoryStore.scala` and requires the intended assertion to fail
  individually; a supplementary decision-level `NegativeControlsSpec` is kept in `verification/` per
  "existing controls must stay".
- [mutation] `tools/engine/mutation-controls.sh` written: per-mutant isolated scratch sbt build under
  `target/verification/mutation/`, literal perl mutations with present-then-gone anchor guards, and a
  compile-then-assert-fail verdict (generic compiler failures rejected, not counted). The three perl
  mutation anchors were verified against the real sources and the substitutions validated on throwaway
  copies; the harness itself is not run here (build slot held by B).
- [scripts] `./verify` dispatcher: `laws` now runs the full M1 gate — Stainless on the exact decision
  (fresh report; the 6 named proofs must be present+valid), the scratch-mutation controls, the UNFILTERED
  root aggregate test, and a fresh-result name check (memory+postgres interpreters, discipline and
  scenario suites must appear) — under the isolated PG lifecycle with explicit Java 21 / Node v24.22.3 /
  bounded sbt; `e2e`/`reload` forward to `./e2e/run` and `./tools/reload/run`, failing clearly when those
  prerequisites are absent. Syntax-checked; safe dispatch paths and the Stainless report-parsing logic
  exercised; `laws` itself not run here (build slot held by B).
- [pending build-slot] The new `laws` discipline wiring (`ConformanceLaws`/`ConformanceLawsSpec` with the
  fixed-seed reporting), `ScenarioConformanceSpec`, `CoverageInventorySpec` and `NegativeControlsSpec` are
  written but NOT yet compiled (build slot released to B). They use only javap-confirmed
  discipline/scalacheck APIs; the build follow-up must run `sbt laws/test`, `sbt verification/test`,
  `./verify laws` and `tools/engine/mutation-controls.sh` to confirm. Until then, treat their green
  status as unverified.
- [proofs] Stainless proof set strengthened per coordinator review: `realChangeIncrementsExactlyOnce`
  generalised from "free claim with capacity" to ANY changed effect incrementing exactly once over
  ARBITRARY ownership/actor, and a new `releaseEffectRequiresOwnership` proves a release effect can only
  arise when the actor is the current owner. Fresh Stainless run: **48/48 VCs valid, 0 invalid/unknown**
  (the new/generalised VCs proved by Princess, the rest from cache); `./verify` now gates all six names.
- [mutation] `tools/engine/mutation-controls.sh` reworked to the coordinator's evidence model: a BASELINE
  tree runs all three probes on UNMODIFIED sources and must pass; each mutant tree must compile (generic
  compiler failures rejected) and its single focused probe must fail on an assertion (not a crash), with no
  ignored/skipped results. Mutations re-validated on throwaway copies (anchors 1/2/1, gone after planting);
  evidence-grep patterns validated against representative munit output. Not run here (build slot held by C).
- [verify] `verify_names` strengthened to check the real suite AND discipline-law names actually executed in
  the fresh results, the fixed seed (20250101), the 4/4 discipline aggregate for BOTH interpreters, >=30
  examples per law, zero discards and no ignored/skipped markers (parsing validated on synthetic logs).
  `./verify run_laws` and `mutation-controls.sh` now take the shared build lock (fd 9 on
  `project/build.properties`, `flock -w 600`); mutation-controls reuses the inherited fd 9 under run_laws
  (no nested deadlock) and locks only when launched directly.
- [laws] Named conformance tests added to `ScenarioConformanceSpec`: idempotent replay + `commandId` reuse
  (`intercept[CommandIdReuse]`), a concurrent same-command race (advisory/row lock admits one fresh win +
  one replay), and a PostgreSQL revoked-grant case (replay re-authorises against current access: Unavailable,
  `revision=-1`, no claim/leak; revoke serialised in its own committed transaction; only the targeted
  membership_grants rows are deleted). Written but NOT compiled (build slot held by C).
- [gate — `./verify laws` PASSED] Ran the full unfiltered M1 gate on the current code (Java 21.0.13.1,
  Node v24.22.3, sbt 1.10.7) under the single shared build lock. Verdict: `verify: laws gate complete`.
  - **Lock:** `./verify run_laws` took fd 9 over `project/build.properties` exactly once (`flock -w 600`);
    `mutation-controls.sh` reused the inherited fd 9 (no nesting). Isolated PG run container
    `df-m1-pg-m1-20261223-004735-3638028` (id `620dfc12bca8`), loopback `127.0.0.1:32789`, bounded
    (512m / 1.0 cpu / tmpfs / `--rm`); stopped by the run trap on completion — `pg-lifecycle.sh status`
    reports "not running" and zero `df-m1` containers remain.
  - **Proof summary (Stainless, exact production decision source, fresh report): 48/48 VCs valid,
    0 invalid, 0 unknown**; all six named proofs present+valid (`freshEligibleAcquisitionSucceeds`,
    `onlyOwnerCanRelease`, `realChangeIncrementsExactlyOnce`, `releaseEffectRequiresOwnership`,
    `staleRequestsPreserveState`, `twoSerializedClaimsCannotBothWin`).
  - **Mutations:** BASELINE passes on unmodified sources; all three scratch mutants caught on their
    intended assertion (`unchanged-label`, `stale-rev`, `ownership-write`); repo sources untouched.
  - **Discipline (real RuleSet `forest-claim-invariants`, BOTH interpreters): fixed seed `20250101`;**
    laws `propHead`/`propJournal`/`propOwnership`/`propAudit` each `passed=true succeeded=30
    discarded=0`; aggregate `properties=4 succeeded=4 discarded=0` on memory AND postgres.
  - **Counts:** scenario matrix (fresh/stale/future/no-op/refused/readonly/exhausted/archived/
    change-back/replay+`commandIdReuse`/same-command race) × BOTH stores plus the postgres revoked-grant
    case all green; the UNFILTERED root `sbt test` over all ten aggregated projects reported every suite
    `Failed 0, Errors 0` with no ignored/skipped and no filtered/partial target. `verify_names` confirmed
    the interpreter/discipline/scenario/control suites executed with the fixed seed, 4/4 laws (>=30
    examples) and zero discards/skips.
- [fixes] Coordinator blocking review applied before the passing rerun: (1) the independent receipt lookup
  now re-authorises against CURRENT access in BOTH stores — the target conversation is stored with the
  receipt (V1 `receipts.conversation_id`, written in the same transaction; memory mirrors
  `(Receipt, ConversationId)`), and `receipt(actor, commandId)` yields `None` when the target is
  hidden/revoked/foreign-forest, so a recorded owner/revision is never surfaced after access is lost
  (public signatures retained; asserted via `receipt(ben,…).isEmpty` post-revocation + per-actor scope).
  (2) PgStore changed transactions now advance the transactional `forest_head` BEFORE inserting the journal
  row, so the forests-row lock serialises changers and the journal BIGSERIAL seq order follows head order
  (reverse-commit hazard removed; the deterministic lock/hold tests are unaffected). (3) `verify_names`
  matches discipline's qualified law names (`property='forest-claim-invariants.<law>'`) with a
  quote-delimited count regex.
- (more below as phases land)