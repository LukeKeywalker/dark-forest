# DarkForest M4 — memory Management + Explanation interpreter (worker M4-D1 + M4-D2 correction + M4-D3 verification)

> **STATUS: M4-D4 slot EXECUTED — synthetic-only. NOT accepted (coordinator review pending).**
> M4-D4 (foreground `m4-slot.sh --pg`, evidence `target/verification/m4-D4-r1`): the shared
> command-key bug is FIXED (§2.2) and the full gate is GREEN — `MemoryCreationSpec` 20/20,
> `MemoryManageSpec` 33/33, `MemoryExplanationSpec` 16/16, `M3WsSessionSpec` 19/19,
> `M3ConformanceSpec` 3/3 (0 errors/failures/skips). M4-D3 (`--no-pg`, evidence
> `target/verification/m4-D3-r{1,2,3}`) had already run core `ManagementSpec`/`ExplanationSpec`
> green on JVM+JS. **M4-D2 revision** folds in the coordinator's five
> static corrections (cascade BFS, archive `hidden` + scoped MyClaims/Release exception + local
> managed-record emission, event-specific explanation failure signals + node visibility, the
> `FieldClock`/`FieldValue` diagnostic type fix); see §2.5/§2.6 and the §4 risk notes. **M4-D3**
> additionally fixes the `takeManageWork` dispatch-recheck to apply the same scoped archive
> exception as `submitManage` (so an owner delete-of-archived is no longer wrongly cancelled at
> dispatch) and aligns the cross-family command-key reuse tests to the per-actor+forest key
> (spec §3). **M4-D4** repairs the shared command-key occupancy check (§2.2): the stringly-typed
> family owner mis-bucketed the creation tables under "claim" — plant-receipt replays were
> rejected as reuse and claims could slip past an existing plant key. It is now a private closed
> enum (`CommandKeyFamily`) with per-family buckets, plus three BOTH-direction regression tests.
> Implements the M4-A2 algebras
> (`core/src/main/scala/darkforest/core/Management.scala`,
> `core/src/main/scala/darkforest/core/management/Explanation.scala`) in the deterministic
> reference interpreter `darkforest.memory.MemoryStore`, per the normative spec
> `tools/engine/m4-management.md`. The PostgreSQL interpreter (`PgStore`) is a PARALLEL
> assignment; this card is the integration reference for it and for the later server/worker
> driver. Core edits: the additive `StoreGrant.Manage` in `SyntheticSeed.workerGrants` (M1
> policy logic untouched) and — M4-D3 — an authorized one-line correctness fix in
> `management/Explanation.scala` (`ExplanationEventSeq.isValid` rejects a leading-zero `"0"`
> seq). `Policy.eligibility`, `Decision` and the Stainless surface are unchanged.

---

## 1. What was delivered

| Path | Change |
|---|---|
| `core/.../SyntheticSeed.scala` | ADDITIVE: `workerGrants` now `Set(Read, Claim, Plant, Manage)` — the ACTUAL Read+Manage membership fold (`ManageDecision.manageAuthorized`) needs `Manage` on the same `(actor, workspace)` row. ana/ben gain it; rae stays Read-only. No policy logic changes. |
| `memory/.../MemoryStore.scala` | Constructor ADDS trailing optional args `manageConfig: ManageConfig = ManageConfig.Disabled` and `explanationConfig: ExplanationConfig = ExplanationConfig.Disabled` (both fail-closed; the M4 suites inject `ManageConfig.Synthetic` / `ExplanationConfig.Synthetic` EXPLICITLY). The class now also extends `ManagementStore` and `darkforest.core.management.ExplanationStore`. New state: `manageStates`, `historyHidden`, `manageJobs`, `manageReceipts`, `explanationJobs`, `explanationRefusals`. Claim-family transfer blocking + cross-family command-key discipline + archive/tombstone ingest preservation (below). |
| `memory/src/test/.../MemoryManageSpec.scala` | NEW: 33 tests mirroring spec §6 rows 1–23 (+ memory integration rows + the M4-D2 cascade/exception rows + the M4-D4 command-key BOTH-direction rows). |
| `memory/src/test/.../MemoryExplanationSpec.scala` | NEW: 16 tests mirroring spec §6 rows 24–31 (+ the M4-D2 event-specificity / node-visibility / archived rows). |
| `tools/engine/m4-memory.md` | This card. |

No files touched beyond the table above plus the authorized M4-D3 one-line core fix in
`management/Explanation.scala`. No staging/commits/branches. The D3 slot's evidence is confined
to fresh `target/verification/m4-D3-*` dirs (no build outputs modified).

## 2. Interpreter semantics (mirror points for PgStore)

Everything runs under the SINGLE store lock (the in-memory analogue of the PG transaction +
advisory command lock + topology lock). Method names are the family-prefixed M4-A2 names
(`submitManage`/`manageReceipt`/`myClaims`/`takeManageWork`/`manageAbandoned`/`settleManage`;
`requestExplanation`/`explanationStatus`/`takeExplanationWork`/`explanationAbandoned`/
`settleExplanation`).

### 2.1 Facts the interpreter computes (interpreter-owned, per spec §8)

- **top-level** (`topLevelManage`): the conversation's Root node (M1 synthetic root or canonical
  canvas root) has NO parent — seeded from the projected parent OR the **ingest-staged parent
  edge** (the legacy eligibility source is the staged node record's parent clock) — or EVERY
  ancestor resolves only through hidden nodes/conversations. Missing/cyclic chains fail closed
  (not top-level); an unprojected staged ancestor fails closed as blocking. A nested canvas
  under a visible ancestor is therefore INELIGIBLE (legacy parity), while a nested canvas under
  a HIDDEN ancestor stays top-level eligible.
- **cascadeClean** (`cascadeCleanManage`): depth-protected BFS over BOTH the projected child
  index AND the ingest-staged parent edges (a nested-canvas relationship exists ONLY in the
  staged edges). **M4-D2 fix:** the `visited` set starts EMPTY so the ROOT is always walked (the
  previous version pre-seeded it with the root, so the loop never descended). A descendant —
  a run OR a **nested canonical `canvas:` node** — resolving to ANOTHER owner's conversation ⇒
  unclean (fail closed); a nested canvas of the SAME owner / unowned does NOT break the cascade
  and is NOT descended into (an independent projection). Beyond `IngestProjection.MaxClosureDepth`
  the walk FAILS CLOSED (never silently truncates); a visited set prevents cycle re-processing.
- **inFlight**: a job for the conversation in `Dispatched`/`Uncertain` (queued never blocks).
  The dispatch guard excludes the job's OWN key from the fold.
- **manageState**: `manageStates` map, absent = `Live`. The pure `ManageDecision.decide` /
  `ManageDecision.effect` / `ManageDecision.myClaim` folds are reused UNCHANGED.

### 2.2 Command-key discipline (BOTH directions, incl. refusals)

`commandKeyTaken(forest, actor, commandId, own)` — one shared key space across claims
(`receipts`), creations (`creations` + private `creationRefusals`), management
(`manageReceipts` + `manageJobs`) and explanations (`explanationJobs` + private
`explanationRefusals`). `submit`, `plant`, `submitManage` and `requestExplanation` each call
it with their own family excluded; a key held by ANY other family is `CommandIdReuse` before
any state change. **M4-D4 fix**: `own` is the private CLOSED enum `CommandKeyFamily`
(`Claim`/`Create`/`Manage`/`Explain`) and each family owns EXACTLY its own tables — the former
stringly-typed version mis-bucketed `creations`/`creationRefusals` under "claim", so an
identical plant-receipt replay found its OWN creation row and was wrongly rejected as reuse,
while a claim skipped those tables and could succeed PAST an existing plant key. The enum makes
a family/bucket mismatch a compile error; Pg must mirror the same per-family bucketing. Private refusal receipts (creation, explanation) hold their key with the
EXACT input fields forever: the same input after a grant never silently becomes a command, and
different input under a refusal key is reuse.

### 2.3 Claim-family transfer blocking (spec §5.3 folding, done in the interpreter)

`submit` folds `Eligibility.PendingProtectedAction` when the target has a DISPATCHED/UNCERTAIN
manage job AND the base eligibility was `Eligible` — so claim AND release answer `Blocked`
while work is in flight. QUEUED work does not block (the owner's explicit Release is allowed;
the queued job is then CANCELLED at dispatch by the ownership guard recheck). `Decision.decide`
and the Stainless surface are untouched.

### 2.4 Worker protocol

- `takeManageWork`: bounded `1..128`, `ORDER BY queuedAt, conversationId`. EVERY guard is
  rechecked just before the effect is handed out by RE-RUNNING the pure decision on CURRENT
  facts (grants, ownership, pinned revision, lifecycle, top-level, cascade, hidden): anything
  but a fresh `Accepted` CANCELS the job in the same hold (terminal `Cancelled`, reason
  `accessRevoked`, audited) and is NOT returned. Cancelled work never reaches the adapter.
  **M4-D3:** the recheck applies the SAME scoped archive exception as `submitManage`
  (`manageArchiveException` → the owner sees an archived-hidden row as actionable), so an owner
  delete-of-archived accepted at submit is NOT wrongly cancelled here on the generic `hidden`
  refusal (which would make the later settle answer `Stale`). Dispatched jobs carry
  `attempt + 1` (the settle CAS token) + `dispatchedAt = now`.
- `manageAbandoned`: READ-ONLY, `Dispatched`/`Uncertain` at/before the threshold, ordered by
  dispatch age then conversation id, ALREADY-ASSIGNED attempt tokens.
- `settleManage` CAS: key `(forest, actor, commandId, conversationId, expectedAttempt)`;
  attempts monotonic, terminal states absorb (no ABA). **`Applied` persists the effect
  (archive: `archived=true, hidden=true` + history hidden, owner/rev preserved, a confirmed
  LOCAL managed Archive record emitted; delete: terminal tombstone `archived=true, hidden=true`,
  owner/rev preserved EXACTLY, a confirmed LOCAL managed Delete record emitted) + audit + journal (`op` =
  `archive`/`delete`, `revBefore = revAfter` = preserved rev, `ownerAfter` = preserved owner)
  + head + wake-up in one hold. `Rejected` ⇒ terminal `Cancelled` (no effect/journal).
  `Uncertain` ⇒ job `Uncertain` (transfers stay blocked; recoverable via `manageAbandoned` +
  adapter lookup + a guarded re-settle on the SAME attempt token).**
- **INTERPRETIVE DECISION (flagged for the Pg mirror + coordinator):** the closed
  `ManageSettleReply` enum has only `Applied(action)`/`Stale`/`Unknown`. A CAS-COMMITTED
  `Rejected`/`Uncertain` settle answers `Applied(row.action)` — the durable job state
  (`Cancelled`/`Uncertain`, visible via `manageReceipt` jobState and `manageAbandoned`) is the
  authoritative discriminator. `Stale` is reserved for CAS failures (wrong attempt, terminal
  job), `Unknown` for a missing key. A re-settle of an `Uncertain` job on the SAME attempt is
  ACCEPTED (the spec's "guarded re-settle"); a terminal job always answers `Stale`.
- `manageReceipt` + identical-input `submitManage` replay re-authorise PER TARGET: a target
  whose Read+Manage access was lost (or conversation hidden) answers `Unavailable` with
  `jobState = None`; accessible targets carry their RE-AUTHORISED current job state.
  `manageReceipt` returns `None` when the actor may see NONE of it (every target revoked).
- The disabled `ManageConfig` refuses every request with `Unavailable` BEFORE any reservation
  (nothing stored; the key stays free).

### 2.5 Archive/tombstone semantics + the M4-D2 scoped exception (memory-specific mechanics)

- **Archive HIDES the row (M4-D2):** a store-level Archive now sets `archived=true, hidden=true`
  (the M4-D1 version left `hidden=false`, so the row stayed visible to lookups/windows/resolve
  and could later become unreleasable when an M3 observer set `hidden`). The row leaves
  lookup/window/resolve/history (`historyHidden`); the owner keeps a SCOPED exception (below).
  Delete stays the terminal tombstone (`archived=true, hidden=true`, owner/rev preserved
  EXACTLY), kept forever.
- **Confirmed LOCAL managed record (M4-D2):** each applied Archive/Delete emits a LOCAL
  `ingest_managed` record for a canvas conversation — canonical uuid key, `changed` in seconds
  (`nowMillis/1000.0`), `eventId=None` (a confirmed LOCAL record wins exact time ties) — through
  the shared `ManagedPrecedence.recordAfter` (Delete is terminal; a strictly NEWER observer
  record can still supersede on the next ingest sync). A non-canvas conversation has no uuid key
  (the store-level manage state is its only record). This keeps the M3 ingest path observing the
  archive with the correct precedence.
- **Scoped MyClaims / Release / owner-manage exception (M4-D2, extended M4-D3):** `myClaims`, an
  explicit owner Release, and the owner's manage path — BOTH the submit decision
  (`decideManageTarget`) AND the `takeManageWork` dispatch-recheck (M4-D3) — treat an
  archived-hidden row as visible/actionable ONLY when backed by a TRUSTED Archive record — the
  store-level
  `Archived` manage state OR an observer ingest Archive managed record (`isArchivedHidden`). A
  GENERIC hidden row (secret conversation, workspace hide, foreign scope), a DELETED tombstone,
  Claim and every other intent NEVER get the exception; the owner must still hold Read. The
  claim-family replay recheck (`claimFamilyAuthorized`) applies the same scope; `manageReceipt`
  and receipt queries stay strict (hidden ⇒ `Unavailable`, no bypass).
- **Ingest preservation** (`ensureRoot` + `projectStagedIngest` copies): the sync copy checks the
  EXPLICIT store-level manage state, not generic hidden:
  `archived = archived || managePreservesFlag(cid)` (Archived/Deleted keep the flag true —
  a native Active record never resets a store-level archive) and
  `hidden = hidden || manageIsDeleted(cid)` (a tombstone is NEVER un-hidden by later ingest).
  A store-level archive of a canvas ALSO persists through the emitted LOCAL managed Archive
  record (`hidesManaged` ⇒ hidden on sync). Owner/rev were already never written by telemetry;
  the tombstone keeps them at the storage layer forever. `myClaims` never discloses deleted rows.

### 2.6 Explanation mechanics (memory equivalent)

- **Event identity**: `ExplanationRequest.eventSeq` wraps the OPAQUE DECIMAL
  `node_events.seq` (validated: digits, 1..18, no leading zeros — `ExplanationRequestError`
  otherwise); the interpreter PARSES it to match the per-node seq rows (`toLongOption`) —
  the core never parses it. `nodeId` disambiguates (memory seq is per-node).
- **Failure signals** (`failureSignalOf`, M4-D2 EVENT-SPECIFIC): stored wire kinds `"tool error"`
  → `ToolError`, `"tool diagnostic"` → `ToolDiagnostic`; `"outcome"` is refined by checking
  whether THAT VERY EVENT is a failed outcome — reverse-map `(node, bridged seq)` to the
  original ingest event (`ingestHistorySeqs`) and require `state=failed` on it — NOT the node's
  aggregate `FailedMarker` (any outcome on the node could have set that marker, so a healthy
  outcome sharing a node with a failed one is NOT a failure). Every other kind (incl. the
  seeded `"observer"`) carries NO signal ⇒ `NotAFailure`.
- **Guard fold**: `ExplanationGuards.decide` (disabled → unauthorized → conversation
  unavailable → event not found → event mismatch → not a failure) runs at request AND is
  RE-RUN in `takeExplanationWork` (dispatch); a revoked job is cancelled (`Failed`, reason
  `accessRevoked`, audited) and never dispatched. **M4-D2:** conversation visibility ALSO
  excludes ARCHIVED rows (an archive hides the whole conversation from explanation); the node
  CARRYING the event must be visible to the requester (same forest, not hidden, Read on its
  workspace) — folded into `eventExists`, so a hidden/unauthorized node answers `EventNotFound`.
  Membership when the conversation is missing: the actor's membership anywhere in the forest
  (fail-closed toward `Unauthorized`).
- **Requester-only**: `explanationStatus(actor, forest, commandId)` re-checks the Read grant
  + conversation visibility (not hidden, not archived, not deleted) per call; `None` never
  leaks a state, report or revision.
- **Safe closed diagnostic** (`buildDiagnostic`): kind + bounded `activity`/`state` from the
  node's winning record (closed producer vocabularies), `step`/`operation`/`phase` stay
  `None` in the reference. **M4-D2 type fix:** `NodeRecord.fields` maps `FieldKey => FieldClock`,
  so the reader unwraps with `.map(_.value)` BEFORE matching `FieldValue.Text` (the M4-D1 version
  matched `FieldValue.Text` patterns directly against a `FieldClock` — a type error). Fields are
  defensively bounded to `ExplanationDiagnostic.MaxFieldChars`; NO raw producer data, payloads
  or credentials anywhere.
- **Bounded reports**: `settleExplanation Ready` runs `ExplanationReport.check` against the
  INJECTED config; an over-bounded report (incl. the TOTAL cap) is recorded as a bounded
  `Failed` (reason `reportBoundsExceeded`) — never truncated, never stored whole.
- **Refusals are private receipts** (idempotent, replayed; different input is reuse); a grant
  added after a refusal never converts it into a job. The disabled config ALSO reserves the
  refusal receipt (disabled wins over every other guard).
- No journal/head for explanations (requester-only, not public projection); audit rows only.
  Take limits `1..Explanation.MaxTakeBatch` (128).

## 3. Test inventory (executed green; see the STATUS header for the slot evidence)

- `MemoryManageSpec` (33): acceptance/no-journal-yet; settle-applied archive (row hidden from
  lookups/history, owner/rev preserved via MyClaims + journal, single journal/head, duplicate
  settle stale); delete-of-archived real transition + terminal tombstone + archive-of-deleted
  refused (Unavailable — hidden precedes the terminal check); reader/stranger
  unavailable; disabled config refuses before reservation; non-owner notOwner (+ ownership
  before the in-flight block); stale pin conflict + new-command correction; queued-does-not-
  block / dispatched-blocks transfers; non-top-level nested canvas ineligible; cross-owner
  cascade through a projected run refused + corrected attempt re-decides; a nested canonical
  canvas owned by ANOTHER owner breaks the cascade (fail closed); a nested canvas that is NOT
  another owner's does not break it; batch shape violations;
  cross-family command-key reuse (both directions incl. refusals); replay + reorder reuse;
  receipt re-authorisation after revoke; revoke-queued cancellation; release-while-queued +
  dispatch cancellation; uncertain recovery + guarded re-settle; abandoned read-only +
  duplicate stale; wrong-attempt/unknown stale; rejected no-effect/no-journal; myClaims
  minimality/keyset/pagination/limits; archive survives later ingest + owner Release while
  archived; the archive exception is SCOPED (owner Release works, every Claim stays refused,
  a generic hidden row stays Unavailable); an OBSERVER (ingest) archive also backs the
  exception; tombstone survives later ingest + stays terminal; M4-D4: claim/plant BOTH-direction
collision incl. after a private creation refusal; identical plant/claim receipt replays for the
same owner vs. unrelated actors sharing ids; refusal keys hold against EVERY family with no
journal/head/claim effects.
- `MemoryExplanationSpec` (16): default disabled + private receipt + disabled-wins; refusal
  receipt survives a later grant; pending job requester-only; safe closed diagnostic + ready
  settle exactly once; failure-signal kinds (tool error / tool diagnostic / refined failed
  outcome vs healthy outcome + observer events); the failure signal follows the ACTUAL chosen
  event (a healthy outcome on a node carrying a failed marker is NotAFailure); the dispatch
  diagnostic extracts the bounded field out of its FieldClock; an archived conversation is not
  explainable; a hidden node's event is not explainable (EventNotFound); opaque seq comparison
  is exact across the 18-digit ceiling; guard refusals (unauthorized / hidden /
  missing event / wrong conversation, EventNotFound before EventMismatch); non-canonical seq
  shape refusals; dispatch-after-revoke cancellation; over-bounded report (incl. TOTAL cap)
  → bounded Failed + new-command correction; CAS discipline + read-only abandoned recovery;
  cross-family command-key reuse + take-limit bounds.
- Gate compliance: no test description contains a gate word (checked by grep: no
  ignored/skipped-style words in any test name); no test is conditional or
  environment-dependent; all fixtures synthetic (M1 seed identities + canonical lowercase
  UUIDs + frozen explicit `nowMillis`).

## 4. Integration points / notes for the parallel Pg assignment and later milestones

1. **PgStore mirror**: same method names, same CAS keys, same decision order, same
   `commandKeyTaken` key space (PG: explicit in-transaction checks under the advisory command
   lock), same `PendingProtectedAction` claim folding, same archive/tombstone preservation in
   the V8+ materialization sync. The §2.4 interpretive decision on committed
   `Rejected`/`Uncertain` settles MUST be mirrored (or the enum widened by agreement — the
   enum is core-owned by M4-A1/A2, NOT edited here).
2. **Migration** (postgres, owned elsewhere): `managed_state`, `manage_jobs`,
   `manage_receipts`, `explanation_jobs`, `explanation_refusals` per spec §5.4; widen the
   membership permission CHECK to include `Manage` (the synthetic seed now carries it).
3. **Server/worker driver** (later): disabled switches refuse at the boundary; wire bound
   `Management.MaxWireBatchTargets` (32) at the frame boundary (core bound 1000); the worker
   pulls `takeManageWork`/`takeExplanationWork`, performs the SYNTHETIC external effect
   OUTSIDE any transaction, settles; recovery via `manageAbandoned`/`explanationAbandoned`.
4. **Known reference limitations (deliberate)**: the memory cascade/top-level facts read the
   projected tree + staged edges only (bounded fixtures); `historyHidden` is memory-internal
   (PG expresses history hiding via the managed/hidden columns + existing read guards);
   explanation diagnostics derive from the staged winning record only.
5. **Blockers**: none for this assignment. M4-D4 RAN the granted foreground slot
   (`m4-slot.sh --pg`): memory + server + laws gates GREEN (`MemoryCreationSpec` 20/20,
   `MemoryManageSpec` 33/33, `MemoryExplanationSpec` 16/16, `M3WsSessionSpec` 19/19,
   `M3ConformanceSpec` 3/3). Evidence: `target/verification/m4-D4-r1` (and
   `m4-D3-r{1,2,3}` for the core JVM+JS run).
6. **M4-D2 correction notes + residual risks (flagged for the coordinator + Pg mirror):**
   - **Observer supersession reconciliation**: a store-level archive emits a LOCAL managed
     Archive record, so a strictly NEWER observer Active record supersedes it at the INGEST
     level (`ManagedPrecedence` in the reducer). The store-level `manageState` is NOT
     automatically reconciled when an observer supersedes (it stays `Archived` while the ingest
     record may become `Active`); the Pg mirror should decide the reconciliation policy.
   - **Tool diagnostic kept as a failure signal**: the M4-D2 note said "failed outcome itself
     or a tool error only"; the interpreter KEEPS `ToolDiagnostic` as a qualifying signal to stay
     consistent with the core `ExplanationGuards.diagnosticKind`/`failureSignalKind` (which map
     all three kinds) and the shared `ManagementSpec`/`ExplanationSpec`. The EVENT-SPECIFIC
     refinement (the ACTUAL chosen event, not the node aggregate marker) is the substantive fix.
     If the coordinator wants tool diagnostics excluded, it is a one-line change in
     `failureSignalOf`.
   - **Owner-manage exception**: to keep "delete of an archived row" reachable after the archive
     now hides the row (the core `ManageDecision.decide` refuses `hidden` BEFORE the terminal
     checks), the interpreter adds a SCOPED owner-manage exception (`manageArchiveException`):
     the OWNER holding Manage may act on their archived-hidden row via a trusted Archive record.
     This neutralises ONLY the generic `hidden` refusal for the owner; every other core guard
     still applies. Interpreted as consistent with "no other query/command bypass" (the
     exception is owner + grant + trusted-archive scoped, not a general bypass); `manageReceipt`
     and all read queries stay strict (hidden ⇒ `Unavailable`).
   - **`myClaims` divergence from the shared fold**: because the core `ManageDecision.myClaim`
     returns `None` for ANY hidden row (and core is not edited here), the memory `myClaims`
     implements the archive exception with memory-local logic mirroring the fold. The Pg
     interpreter MUST mirror the same scoped exception to stay conformant.

## 5. Verification performed in this slot (bounded, local)

- Static review only: a comment/string-aware bracket balance check over all changed Scala paths
  (`MemoryStore.scala`, `MemoryManageSpec.scala`, `MemoryExplanationSpec.scala` — all BALANCED);
  grep-based gate-word check over the test files (no forbidden words in any test name);
  confirmation the M4-D1 `manageFacts` literal-`\n` syntax defect is gone; cross-checked every
  reused core/vocabulary signature against
  `Management.scala`/`Explanation.scala`/`Policy.scala`/`Creation.scala`/`IngestProjection.scala`
  /`RunIngest.scala`/`Replay.scala` (`ManagedPrecedence`).
- M4-D2 type review: `NodeRecord.fields` is `Map[FieldKey, FieldClock]` (the diagnostic reader now
  unwraps `.value`); `childrenIndex` is `Map[NodeId, List[TreeNode]]`; event-seq comparisons use
  exact `Long` equality (`toLongOption` + `.equals`), never a lossy cast.
- NO sbt/compile/test/service/container runs (assignment constraint).