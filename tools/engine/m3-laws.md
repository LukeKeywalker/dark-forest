# DarkForest M3 — shared conformance laws + coverage/ledger (executor J)

> **Status: WRITTEN + M3-J-R2/R3 corrections applied; M3-J-R4 grant `m3-J-laws-2158` EXECUTED
> (compile green after one owned fix; PG run TIMED OUT at the 570 s cap with failures PRESERVED;
> teardown clean — results: §6); M3-J-R5 STRICTLY STATIC corrections applied (see §7); M3-J-R6
> grant `m3-J-r6-2222` EXECUTED (first COMPLETE PG run — `NoClassDefFoundError: ujson/Str$`
> laws/test classpath gap on the PG ingest laws — §8); M3-J-R7 grant `m3-J-r7-2227` EXECUTED
> (laws upickle Test-scope fix + FIRST FULL-GREEN: memory 7/7/0 + postgres 7/7/0, seed 20250103,
> 0 discards — §8). NOT accepted.**
> Owner: M3 executor J (Pi-Base-Local High). Owned paths (this slot):
> `laws/src/test/scala/darkforest/laws/M3Conformance.scala`,
> `laws/src/test/scala/darkforest/laws/M3ConformanceSpec.scala`, this file, the ADDITIVE M3
> inventory block in `verify` (section `(g)` of `verify_names` + header comment ONLY — no
> timeouts, paths, enforcement logic or wrappers changed), and `docs/milestones/m3.md` (scribe).
> Consumed contracts (read-only): `tools/engine/m3-creation.md` (B), `tools/engine/m3-ingest.md`
> (A), `tools/engine/m3-store.md` (F), `docs/dark-forest-rewrite.md` §3, `docs/dark-forest-e2e.md`
> (`plant` case), `docs/milestones/m2.md` §§A.19–20, `docs/milestones/m3.md`. Synthetic-only; no
> live dashboard/Canvas/services/state/data touched.

---

## 1. What lands here

1. **`M3Conformance` — a real `discipline` `RuleSet`** (`laws/src/test/scala/darkforest/laws/
   M3Conformance.scala`): SEVEN named, generator-driven ScalaCheck laws over the M3 synthetic
   `CreationStore` + `IngestStore` surface (the store type is the compound
   `ForestReadStore with CreationStore with darkforest.core.ingest.IngestStore` — implemented
   identically by `darkforest.memory.MemoryStore` and `darkforest.postgres.PgStore`).
2. **`M3ConformanceSpec`** (`laws/.../M3ConformanceSpec.scala`): exercises the very same rule set
   against BOTH interpreters under the fixed recorded seed **20250103**, printing per-property and
   aggregate seed/succeeded/discarded counters in the exact format `./verify` greps; fails closed
   on any failure, any law below 30 GENERATED examples, or ANY discard. Includes one hand-authored
   cross-store pin (observer-first plant+stage+confirm pinned byte-for-byte on both stores).
3. **`./verify` M3 inventory (ADDITIVE)**: section `(g)` of `verify_names` — see §5.
4. **No production code, no build files, no M1/M2 suite or gate touched.** The `laws` project
   already depends on `coreJVM, memory, postgres` (build.sbt) — no dependency changes needed.

## 2. The seven named laws (rule set `m3-creation-ingest-invariants`)

Each law is parameterised by a store factory; props are boolean-computed via `Prop.propBoolean`
so violations surface as ordinary ScalaCheck counterexamples under the fixed seed (shrunk and
reproducible). Expected facts are asserted AND the backing rows re-read (audit/journal/head/
status/reconcile/window/resolve/history/managed/source-revision) — the laws never copy reducer
outputs as expectations; fixtures are constructed independently from the producer vocabulary.

| # | Law name | Pins (independent expectations) |
|---|---|---|
| 1 | `propPlantIdempotency` | Durable idempotency/reuse: fresh plants reserve receipts (audit `planted`; NO journal/head while pending); identical input replays the RECORDED outcome (`plantedAt` is the recorded clock, never the replay clock); k distinct command ids ⇒ k pairwise-distinct canonical `canvas:<uuid>` creations, UUID-only reconcile (unknown ⇒ None); status author-only + forest-scoped; cross-family command keys (claim-under-creation and plant-under-claim both `CommandIdReuse`, nothing mutated); different input under one id ⇒ reuse; reserved uuid never re-minted (`CreationUuidConflict`); **UUID validation PINNED at store entry (M3-J-R2)**: seven non-canonical shapes (`""`, `uuid-0001`, uppercase, `a/b`, 35 chars, 37 chars, non-hex `g`) ⇒ `CreationUuidInvalid` on BOTH interpreters with audit/head untouched (fail-closed BEFORE any receipt/reservation). |
| 2 | `propCreationAccessScope` | Forbidden access/current scope: unauthorized plants (unregistered profile/workspace, actor without Read+Plant, unknown actor) are RESERVED as private refusal receipts (`refused` audit, empty-conversation sentinel, no uuid/job/disclosure/journal/head); the refused key is bound to its exact input forever (identical replay re-refuses; different input or claim under it ⇒ reuse); corrected retry under a NEW id succeeds; pending stays unclaimable + invisible to every read; `plantChoices` deterministic (workspace, profile) ASC from CURRENT memberships + config (rae ⇒ Nil). |
| 3 | `propDispatchRecovery` | Delayed-worker ambiguity/recovery: `takeWork` bounded + ordered (plantedAt, uuid) with attempt-1 CAS tokens; invalid limits refuse (`ReadRequestError`); pending never claimable (no audit for the refusal); `abandoned` READ-ONLY (repeated lookups identical, already-assigned tokens, age-ordered, queued never returned, too-early threshold ⇒ Nil, nothing changes); `settle` commits EXACTLY once (duplicate/stale attempt ⇒ `Stale`, unknown uuid ⇒ `Unknown`); Confirmed ⇒ fresh-baseline conversation (rev 0, unowned, Growing) claimable once; Failed/Uncertain terminal + never claimable + reason only on the requester's status; settle audit trail exact; queued jobs stay dispatchable; unrelated seed state untouched. |
| 4 | `propConfirmProjection` | Observer-first AND response-first authorized same root incl children: the SAME staged batch (canonical create + children) delivered before confirmation (staged private; journal hint `ConversationId("")`) or after (normal materialization) yields the IDENTICAL outcome — one conversation (canonical id, rev 0, unowned, Growing), root + every child visible with backfilled history, journal exactly one `ingest` + one `create` row (never a second head/claim revision for staging), duplicate settle `Stale`, redelivered batch inert, late batch never claims. |
| 5 | `propIngestAtomicity` | Atomic invalid conflict + cycle: a label-on-create anywhere fails the WHOLE batch (`Invalid(idx, LabelKind)`, nothing persisted, no head move); parent cycle refused atomically at the closing event in EITHER order (`ParentCycle`); exact duplicate batch inert (no head/journal move, source revision unchanged); replay enrichment updates ONE row (source filled, transcript input filled, FIRST labels win, source revision bumps; differing source later ⇒ `SourceConflict`); clock precedence: later time wins in EITHER arrival order (born = min source time), exact tie decided by code-point event-id order, coordination replaces the clock set under its `z:` key (beats plain activity on a tie). |
| 6 | `propArchiveLifecycle` | Telemetry archive/reactivate: validated legacy canvas root materializes (rev 0, unowned) and is claimable; telemetry ARCHIVE hides root AND subtree from EVERY read (window/resolve/history) and refuses claims while hidden; later REACTIVATE restores visibility with owner + revision PRESERVED (hidden ⇒ lookup fails closed; preservation observable after restore); telemetry never touches claim state/receipts/command audit (the hidden claim refusal is the only extra audit row); journal = one row per changed batch, head == journal length; unrelated seed state untouched. |
| 7 | `propIngestScope` | Scoped fail-closed + V7 reservation collision: unserviceable forest scope ⇒ `UnavailableScope` with NOTHING persisted and read hooks None (main forest untouched); unmapped workspace stays stored-only (rows safe, no legacy conversation, never claimable); a reserved uuid is TAKEN by staged ingest state even HISTORY-ONLY (diagnostic event / node record / managed record) — plant rejected BEFORE any reservation (no refusal receipt, no audit side effects), grants/owner untouched, untouched uuid still plants; reserved uuid never re-minted. |

## 3. Determinism, fixtures and counters (controller limits)

- **Fixed recorded seed `20250103`** (`Test.Parameters.default.withInitialSeed`); M1 laws used
  20250101, M2 reads 20250102 — the M3 run is deterministic and auditable. ScalaCheck reports its
  RNG seed on any failure, so a counterexample stays reproducible.
- **≥ 30 successful GENERATED examples per law per interpreter** (`withMinSuccessfulTests(30)`;
  the spec additionally asserts `succeeded >= 30` per law) with **zero discards**: every generator
  is TOTAL (`Gen.const`/`choose`/`oneOf`/`listOfN` over finite sets — no `filter`, no `assume`),
  so a discard is impossible by construction; `withMaxDiscardRatio(10f)` is only a safety net.
- **Counters**: the spec prints, per property and in aggregate, for EACH interpreter:
  `M3Conformance[<kind>]: seed=20250103 property='<ruleset>.<law>' passed=<bool> succeeded=<n>
  discarded=<n>` and `M3Conformance[<kind>]: seed=20250103 properties=7 succeeded=7 discarded=0`.
  `./verify` matches these exact strings (§5).
- **Fresh store per example** (isolation; no cross-example key collisions) — the same pattern as
  `ReadConformanceSpec`. Memory: `MemoryStore()`; PostgreSQL: `PgStore.create` + `Seed.seed`
  (full reset to the deterministic baseline; PG REQUIRED — no skips, never silently skipped).
  **M3-J-R2: every example's store is CLOSED in a `finally` (`s.close()` in all seven laws and
  the spec pin; `PgStore.close` drains owned lane connections — a no-op for the default store —
  and `MemoryStore.close` is a no-op; both exist and are safe per example), including when a law
  body throws (ScalaCheck reports the exception; the store still closes).**
- **Unique UUID prefixes / command keys (M3-J-R2 fixed)**: canonical lowercase UUID fixtures are
  exactly 8-4-4-4-12 hex, 36 chars — `lawUuid(i, n, h)` = `<h:8hex>-0000-4000-8000-<i:4hex>
  <n:8digits>` (the earlier fixture carried a spurious fifth group, 37 chars, and would have
  failed canonical validation on every plant). `h <- Gen.choose(0, 4095)` is a shrink-safe
  first-group variation bound drawn by EVERY law generator; `i` (4 hex) and `n` (8 digits) fill
  the final 12 chars, so distinct (h, i, n) give distinct VALID uuids and no generator can
  produce an invalid UUID/node shape (zero discards preserved by construction). Command ids
  carry the example number; session nodes likewise. The spec hand fixture is
  `00000000-0000-4000-8000-000000020250` (36 chars) and the spec additionally pins
  `assertThrows[CreationUuidInvalid]` for a malformed shape on both interpreters.
- **Explicit clocks everywhere** (producer `T0 = 1700000000.0` s; worker millis arguments) — the
  stores never read a clock; every ordering (plantedAt/dispatchedAt/source time/tie-break) is a
  generated input, never wall-clock.
- **Bounded runtime**: 7 laws × ≥30 examples × 2 interpreters = ≥420 generated examples; per
  example: ≤ 4 creations, ≤ 3-event batches, ≤ ~25 store calls. PG re-seeds per example (bounded
  DELETE/INSERT baseline). `M3ConformanceSpec` raises only the munit timeout CEILING to 300 s
  (same rationale as `ReadConformanceSpec`: shared-machine PG workload; workload/seed/counts/
  assertions unchanged). Production query performance is measured separately by the dedicated
  scale specs, not here.

## 4. Style conformance (M2 precedent)

Follows `ConformanceLaws`/`ConformanceLawsSpec` (M1) and `ReadConformance`/`ReadConformanceSpec`
(M2): real `Laws`/`SimpleRuleSet`, factory-parameterised props, `propBoolean` computation, fixed
seed + printed counters, fail-closed asserts (no skips, no filtered runs), the existing laws test
harness pattern only (no direct fixture construction beyond `SyntheticSeed`/`SyntheticForest`
constants and the shared `Seed` reset).

## 5. `./verify` M3 inventory (ADDITIVE — section `(g)` of `verify_names`)

Inventory checks ONLY — no timeouts, paths, enforcement logic or wrappers changed; M1/M2 checks
untouched; no CI-wide changes. On the fresh unfiltered root-test log:

1. **Mandatory M3 suites, unambiguous full `package.Class`, `grep -qF`**:
   `darkforest.laws.M3ConformanceSpec`, `darkforest.server.M3WsSessionSpec`,
   `darkforest.server.IngestHttpSpec`, `darkforest.server.HttpRoutesSpec`,
   `darkforest.server.CreationWorkerSpec`, `darkforest.server.CanvasAdapterSpec`,
   `darkforest.memory.MemoryCreationSpec`, `darkforest.memory.MemoryIngestSpec`,
   `darkforest.postgres.PgCreationSpec`, `darkforest.postgres.PgIngestSpec`.
   A missing suite is a hard failure. (A FAILED suite also fails the gate earlier at the sbt rc
   level; the pre-existing global ignored/skipped check `(d)` covers skips; this block adds
   presence/counter coverage on the fresh results, never masking.)
2. **Cross-platform M3 suites (core + wire) counted SEPARATELY per JVM+JS** (`grep -cF >= 2`
   each; M3-J-R2 adds the six core FQNs): `darkforest.core.CreationSpec`,
   `darkforest.core.ingest.IngestRunSpec`, `darkforest.core.ingest.IngestClockSpec`,
   `darkforest.core.ingest.IngestReplaySpec`, `darkforest.core.ingest.IngestValidateSpec`,
   `darkforest.core.ingest.IngestProjectionSpec`, `darkforest.wire.M3CodecSpec`,
   `darkforest.wire.NodeIdExceptionSpec`, `darkforest.wire.m3.M3SessionSpec`,
   `darkforest.wire.ingest.ProducerJsonSpec`.
3. **Named M3 laws per interpreter**: for each of `memory`/`postgres` — the seed line, the
   `properties=7 succeeded=7 discarded=0` aggregate, **EXACTLY 7 property lines (M3-J-R2:
   `-eq 7`, was `-ge 7`)**, no `passed=false` / `discarded=[1-9]` on any M3 line, and EACH of
   the seven law names EXACTLY ONE line (`property='m3-creation-ingest-invariants.<law>' ` with
   trailing space — no prefix collisions) matching `passed=true succeeded=<n> discarded=0$`
   with `n >= 30`. No duplicate-as-pass, no aggregate substitution, no bypass or weakening of
   any M1/M2 check.
4. **NEW (M3-J-R2; hardened M3-J-R3): fresh M3 suite XML inventory — `verify_m3_xml`, step 5 of
   `run_laws`** (after `verify_names`; ADDITIVE — inventory only, no XML deleted, no
   enforcement/lock/timing altered). A marker file is touched JUST BEFORE the unfiltered `sbt
   test`; then EVERY M3 suite XML in each platform report tree — `core/jvm`, `core/js`,
   `wire/jvm`, `wire/js`, `server`, `memory`, `postgres`, `laws` (the suites of items 1–2 above,
   per platform) — must (a) exist and be a NON-SYMLINK plain file (same for the marker), (b) be
   STRICTLY FRESHER than the marker (`[[ "$x" -nt "$marker" ]]` — a stale-or-equal named suite
   XML is refused, never accepted), (c) have the expected `<testsuite>` root with ALL FOUR
   attributes `tests`/`errors`/`failures`/`skipped` PRESENT (no defaults — an omission can never
   pass), and (d) report `tests >= 1` with `errors == failures == skipped == 0`, read with
   `python3 -B` (no bytecode) using ONLY the Python standard library (xml.etree — never the
   properties/env/output sections; no raw output; decimal-safe numeric guards). A missing file,
   zero tests, a wrong root, missing attributes, or any error/failure/skip fails closed. Server
   and store (memory/postgres) and laws XML are required too.

**M3-R3 note (laws surface):** `ingestSourceRevision` is NOT declared on the core `IngestStore`
trait. `M3Store` stays EXACTLY the three core traits (the real stores do not extend — and must
not be edited to extend or cast to — any laws-scope trait); the laws' ONE extra probe
pattern-matches the concrete registered interpreters (`darkforest.memory.MemoryStore` /
`darkforest.postgres.PgStore` → `.ingestSourceRevision(id)`) and fails explicitly as an
unregistered interpreter otherwise. The spec's malformed-UUID pin uses munit
`intercept[CreationUuidInvalid]`.

## 6. M3-J-R4 grant results (executed; NOT accepted)

Grant `target/verification/m3-J-laws-2158/` (rounds 1–3 + `DIAGNOSIS.txt`). Pin
(`project/build.properties` inode 2936910 / 18 bytes / sha256 `5c151cfd…`), lifecycle
(`not running`), tracking absence (`pg.run`/`pg.env`/`e2e.lock`), free flock and 100-file
SHA256 manifests (pre/post, drift NONE) held every round; prior XML saved per round (66
files, relative paths); no env/credentials echoed; only sbt bounded (570 s), never
lifecycle/guard/teardown.

- `bash -n verify` rc0. Round-1 compile rc=1: ONE owned E007 (`s.resolve(ana, root)` missing
  the forest arg) — FIXED. Round-2 compile rc=0 (13 s).
- Round-3 isolated PG `laws/testOnly darkforest.laws.M3ConformanceSpec` (single subshell, flock
  ONCE through teardown; guard/refuse/start/record OK; owned RUN `m1-20261223-230024-3201716`):
  **rc=124 at the 570 s cap — STOPPED per grant (timeout; no retries; nothing weakened).**
  Single verified stop rc=0 done; lifecycle `not running`; pointers absent; pin/lock/drift
  clean.
- **Preserved failures (seed 20250103; zero discards throughout)**: memory 5/7 laws passed
  (30 generated each); `propPlantIdempotency` failed at succeeded=6 (seed
  `mRKVUhkGBPNLIpfWocpDY-0bfGTSjxeP7Vf8pDbrmNK=`); `propDispatchRecovery` failed at
  succeeded=4 (seed `_vW3xzw7FvN2heND4UTJCE4SMvuKP_B-aIam1fJ22KF=`). PG `propArchiveLifecycle`
  + `propConfirmProjection` failed (shared seed `ozxsVpHf3FIF1P9FFh0bd5eGxbRn9JAHJydm3gZ0kHM=`)
  — memory-green with identical generators ⇒ PgStore product suspect (B/F/H lanes; stopped for
  handoff). PG aggregate + hand-authored pin + remaining PG laws UNKNOWN (killed mid-run); no
  suite XML written; counterexample bodies not captured (killed before flush).
- **Runtime vs unfiltered budgets**: the suite (7 laws × ≥30 × 2 interpreters; PG store
  create+re-seed per example) does NOT fit SBT_TEST_MAX_S=570 (measured: memory test completed,
  PG test still running at the kill) nor the 300 s per-test munit ceiling comfortably; the ≥30
  minimum and the caps are not this lane's to change — coordinator decision (cap/munit
  rebalance or suite split) required before the unfiltered aggregate can include it.

## 7. M3-J-R5 — static corrections (STRICTLY STATIC; NOT compiled, NOT executed, NOT accepted)

User-directed reactivation (context `M3-GH-PLANT-20261223-2312`; G/H/I/J four-way DISJOINT:
G browser, H server, I e2e, J laws; K `72ef8fd5-6628-5d5f-be5a-f97e5d58fe7d` OFFLINE protocol
only, awaiting builds). STRICTLY STATIC — no build, test, experiment, syntax check or other
execution until a SEPARATE explicit grant. Own paths only; NO `verify` / time-limit /
enforcement changes.

- **Law 1 bogus-fixture fix**: `uuids(0).toUpperCase` was IDENTICAL to the original whenever the
  first hex group carried no a-f (~¼ of `h` values) — a BOGUS "invalid" id that actually plants
  (the preserved memory law-1 failure). The uppercase fixture is now `lawUuid(10, n, h).toUpperCase`
  (i=10 ⇒ group `000a`, a guaranteed lowercase ALPHA char ⇒ genuinely differs AND invalid), PLUS an
  explicit valid ALL-DIGIT positive (`lawUuid(0, n, 0)` accepted by `Creation.validateUuid` — the
  exact predicate both stores run FIRST at plant entry), pinning that the invalidity is CASE, not
  digits.
- **Law 3 create-count fix**: `confirmedOk` asserted `journal.count(_.op == "create") == 1` INSIDE
  the per-uuid forall — wrong whenever ≥2 creations confirmed (the global create count is then >1;
  the preserved memory law-3 failure). Now PER-ID (`count(j => j.op == "create" &&
  j.conversationId == cid) == 1`, matching `confirmCreation`'s `appendJournal(forestId,
  canonicalId(uuid), "create", …)`) PLUS the correct GLOBAL count (`== confirmedUuids.length`) and
  head. Dispatch/audit semantics re-verified against both stores (settle DOES audit
  `wireKey(phase)`; law-1 audit model k planted + 1 decided claim; reuse/conflict/invalid rejections
  silent).
- **Bounded failure handling**: ALL SEVEN laws switched `Prop.forAll` → `Prop.forAllNoShrink`
  (ScalaCheck 1.18.1) — no expensive PG re-shrink per failure step (the R3 timeout driver), the
  deterministic ORIGINAL counterexample is reported, and ≥30 generated scenarios / seed 20250103 /
  zero discards / every assertion are UNCHANGED. Added bounded per-example `diagProgress`
  (interpreter/law/example/elapsed) and `stages` structural failure labels; the new lines carry no
  `property=`/`passed=false`/`discarded=` tokens, so the ./verify M3 counters are unaffected.
- **PG cost fix**: the PG factory now REUSES ONE migrated real PgStore with a FULL `Seed.seed`
  reset per example (default `close()` is a verified no-op; `afterAll` closes it once) instead of
  re-running `PgStore.create` (ensureSchema + migrations) per example — isolation preserved (full
  reset), real store/SQL, no mocks/shortcuts. Memory keeps a fresh store per example.
- **PG-vs-memory bounded inspection**: confirm "owns the ONLY journal/head" + the single `create`
  row + live `status/archived/hidden` mirroring are PARALLEL on both interpreters — no structural
  divergence found. The law 4/6 PG failures are NOT attributed to product yet (consistent with the
  shrinking-artifact hypothesis); clean `forAllNoShrink` counterexamples are awaited before any
  PgStore-lane handoff.

## 8. M3-J-R6/R7 — the laws/test classpath fix + the first full-green run

**R6 (grant `m3-J-r6-2222`; executed; NOT accepted).** The first COMPLETE PG laws run — the R5
shared-store + `forAllNoShrink` changes removed the R4 570 s timeout driver (the run finished in
51 s). Memory PASSED 7/7/0 (705 ms). Postgres reached 3/7: laws 1/2/3 passed (30 each); the
`accept`/ingest laws 4/5/6/7 and the pin test died at example 0/1 with
`java.lang.NoClassDefFoundError: ujson/Str$`. Root cause (independently confirmed): the laws/test
exported classpath carried the wire classes but NOT upickle/ujson, while the postgres and server
test classpaths both carry `upickle/ujson_3.3.1` — the PG ingest path (`postgres dependsOn
wireJVM`, which carries upickle) pulls `ujson.Str$` at runtime. A laws build/classpath gap — NOT a
law defect and NOT a PgStore product bug (it also explains the R4 "PG product suspect", killed
before the error surfaced). The R5 timeout diagnosis stays TENTATIVE; the R6 classpath evidence is
clear; no new claim about the original R4 timeout causality.

**R7 (grant `m3-J-r7-2227`; executed; NOT accepted).** ONE fresh guarded round (`bash -n verify`
rc0; `sbt -batch 'laws/testOnly darkforest.laws.M3ConformanceSpec'` rc=0, 86 s,
22:28:58–22:30:24Z, isolated owned PG fixture, FD9 flock through verified teardown). Authorized
edits: (1) `build.sbt` laws gains the pinned `libraryDependencies += ("com.lihaoyi" %% "upickle" %
upickleV % Test)` (upickleV=3.3.1; the forked test JVM needs it at runtime for ProducerJson) —
laws-settings only; (2) `verify` gains `darkforest.server.PrivateCanvasAdapterSpec` (K) in BOTH M3
lists (the `m3suites` root-names array + the `verify_m3_xml` server fresh-XML list). **FIRST
FULL-GREEN:** memory 7/7/0 (run-end 758 ms) AND postgres 7/7/0 (run-end 70 150 ms); all 7 laws
`passed=true succeeded=30 discarded=0` on BOTH interpreters, seed 20250103; pin passed; XML
`tests=3 errors=0 failures=0 skipped=0`; munit `Total 3, Failed 0`. Pinned `ujson_3-3.3.1.jar` +
`upickle_3-3.3.1.jar` in the coursier cache. Release explicit + verified (teardown `done`/0; lock
FREE; pg `not running`; pointers absent; pin intact; drift NONE). Timings far under the 300 s munit
and 570 s sbt bounds. STILL NOT accepted — all overall gates PENDING.

## 9. Known limits / non-goals

- Concurrency races (advisory-lock same-command races, SKIP LOCKED disjointness, concurrent
  two-session cycles) stay with the concrete interpreter specs (`PgCreationSpec`, `PgIngestSpec`):
  they need real multi-connection interleavings, which single-store generated laws cannot express
  identically on both interpreters.
- Grant REVOCATION during dispatch (the `revokeGrant` test seam) is memory-only and PG-specific
  via raw SQL — kept out of the identical laws; covered by both concrete specs.
- The laws do NOT replace the e2e `plant` scenario (two creators, duplicate delivery, observer/
  response-first, timeout, worker crash after remote success) — that remains a separate assignment
  (`e2e` harness); the laws pin the STORE-level invariants those scenarios depend on.
- Nothing here is accepted until the coordinator runs the gates under the pinned sbt; the
  M3-J-R4 grant executed the compile + one isolated PG conformance run (results: §6); no
  staging/commit was performed and `./verify laws` has NOT been run.