# DarkForest M3 — ConversationCreation algebra + atomic durable store (executor B)

> **STATUS: IN PROGRESS — synthetic-only. NOT accepted. No builds/tests executed in the
> writing slot (static-only). The API below is the normative contract this worker
> implements in `core/Creation.scala`, the memory interpreter (`MemoryStore`) and the
> PostgreSQL interpreter (`PgStore` + migration `V7__creation.sql`).**
>
> **TARGETED DEFAULT UPDATE (M5, K1): [M5-DEMO-CREATOR-20261224-0859] decision 2,
> retained by [M5-CANVAS-OWNER-20261224-0901] — the FIRST VISIBLE CONFIRMED creation is
> born EXCLUSIVELY claimed by its persisted ORIGINAL requester at revision 1 (the shared
> pure facts live in `core/Creation.scala` as `CreationAutoClaim`). §2.5/§2.8/§4/§7 and
> review-card rows 18–23 carry the updated defaults; everything else (pending/failed/
> uncertain, command-key discipline, lock order, V7 schema) is UNCHANGED. No DB migration
> was needed or added.**

Scope (coordinator assignment): `Plant(workspace, profile)` + `CreationStatus(commandId)`
(rewrite plan §3 "ConversationCreation" / "Adding conversations and the Canvas boundary"),
V7 migration ONLY. Out of scope here (contract only, not implemented): the ingest writer,
the Canvas adapter itself, the worker driver, JSON/HTTP producer compatibility, V8.

---

## 1. Public vocabulary (`darkforest.core.Creation`, pure, JVM+JS-safe)

All types are pure Scala-runtime constructs (no `java.*`, no third-party deps) so `core`
stays cross-built. This file is NOT part of the Stainless-verified surface (same standing
as `Policy.scala`); it uses `Option` where it aids clarity.

```scala
// The command. UUID and time are SERVER-SUPPLIED by the caller (store never invents them):
//   uuid — one stable reservation UUID per logical creation; MUST be a canonical lowercase
//          UUID string (8-4-4-4-12 hex, java.util.UUID.toString() shape), validated at the
//          production store entry. Non-canonical shapes ("uuid-0001", uppercase, '/') are
//          refused with CreationUuidInvalid — one exact shape keeps ids lossless everywhere.
//   now  — server clock value (millis) recorded as plantedAt. Deterministic in tests.
final case class Plant(
    forestId: ForestId, actor: ActorId, commandId: CommandId,
    workspaceId: WorkspaceId, profile: String)
// Plant.inputFingerprint is COLLISION-FREE (length-prefixed segments: a plain `|` separator
// would let workspace "w|a"+profile "b" collide with workspace "w"+profile "a|b"); replays
// compare the EXACT STORED FIELDS via Plant.matches — the fingerprint is the durable form.

enum CreationPhase:            // wire keys: pending / confirmed / failed / uncertain
                               // (audit outcome kinds use "planted"/"refused" for receipts)
  case Pending                 // reserved; NOT claimable; author-only via status
  case Confirmed               // durable conversation canvas:<uuid> exists, owned by the
                               // ORIGINAL requester at rev 1 (decision-2 auto-claim, §2.5)
  case Failed                  // terminal refusal/cancellation; never claimable
  case Uncertain               // remote outcome unknown; explicit review; never claimable

object CreationAudit:          // stable audit outcome kinds for the creation family
  val Planted = "planted"; val Refused = "refused"; val Confirmed = "confirmed"

final case class CreationView(...)
final case class PlantOutcome(view: Option[CreationView], replayed: Boolean)
// view = None means Unavailable (refusal / replay after access loss): no details leak.

final case class OutboxJob(...)
enum SettleOutcome: case Confirmed; case Failed(reason); case Uncertain(reason)
enum SettleReply:  case Settled(phase); case Stale; case Unknown

// INDEPENDENT registered facts and PER-ACTOR profile grants; each can restrict the others
// (an injected config may limit ben to scout although gardener is registered+granted, and an
// UNREGISTERED profile is refused even when granted). Synthetic baseline: oak registered;
// scout+gardener registered; ana & ben oak scout+gardener; rae and maple NO choices.
final case class CreationConfig(
    registeredWorkspaces: Set[WorkspaceId],
    registeredProfiles: Set[String],   // default synthetic: scout, gardener
    profileGrants: Map[ActorId, Map[WorkspaceId, Set[String]]])

trait CreationStore extends AutoCloseable:
  def plant(p: Plant, uuid: String, nowMillis: Long): PlantOutcome
  def status(actor: ActorId, forestId: ForestId, commandId: CommandId): Option[CreationView]
  def reconcile(forestId: ForestId, uuid: String): Option[CreationView]
  def takeWork(forestId: ForestId, limit: Int, nowMillis: Long): List[OutboxJob]
  // Bounded, indexed, READ-ONLY recovery of abandoned dispatches: dispatched-and-still-
  // PENDING jobs dispatched at/before the threshold, ordered by dispatch age then uuid;
  // returns the ALREADY-ASSIGNED attempt tokens. Duplicate lookups are safe: nothing
  // changes, and settle's attempt CAS admits exactly one effect per dispatch.
  def abandoned(forestId: ForestId, dispatchedThroughMillis: Long, limit: Int): List[OutboxJob]
  // Deterministic authorized plant choices (workspace, profile), ordered by (workspace, profile)
  // ASCENDING — "gardener" BEFORE "scout". PG rechecks registration through a SQL JOIN +
  // DISTINCT against the workspaces table (current schema registration wins over config).
  def plantChoices(actor: ActorId, forestId: ForestId): List[(WorkspaceId, String)]
  def settle(forestId: ForestId, uuid: String, expectedAttempt: Long,
             outcome: SettleOutcome, nowMillis: Long): SettleReply
  def close(): Unit
```

`MemoryStore` and `PgStore` each implement `CreationStore` (alongside `ForestReadStore`),
calling the same shared `Policy`/grant rules and the same `CommandIdReuse` exception.

## 2. Semantics (normative; mirrored byte-for-byte by both interpreters)

### 2.1 `plant(p, uuid, now)` — atomic reservation

One transaction / one lock hold (lock order §2.7: shared advisory command key, then the
forest TOPOLOGY lock, then row locks):

1. Serialize on the shared command key `(forest, actor, commandId)` — the SAME key space
   as claim commands. If a **claim receipt** exists for the key: `CommandIdReuse` (command
   IDs are globally unique per actor+forest, INCLUDING claims). If a **private refusal
   receipt** exists: identical input (exact stored fields) replays the refusal — a grant
   added later NEVER silently turns the refused command into a plant; different input is
   `CommandIdReuse`. If a **creation receipt** exists: identical input replays the recorded
   outcome after re-checking access (see 2.3); different input is `CommandIdReuse`.
   None of these branches mutates anything.
2. Validate the uuid shape: it MUST be a canonical lowercase UUID (36 chars, 8-4-4-4-12
   lowercase hex) — the shape check REUSES the canonical ingest validator
   (`darkforest.core.ingest.Validate.isCanonicalUuid`) so creation and ingest agree on ONE
   exact definition. (Mutation-script note: the script copies the `ingest/` subdir later;
   `Creation.scala` imports from it.) Violation: `CreationUuidInvalid`, thrown before
   anything is reserved.
3. Authorization (fail-closed): `workspaceId` must be a registered plant workspace AND
   `profile` a registered profile (independent registered facts) AND the actor must hold BOTH
   `Read` and `Plant` grants there (membership = "registration"; grant rows locked FOR UPDATE
   AND the workspaces registration row locked FOR SHARE, so neither a concurrent revoke nor a
   de-/re-registration can slip between check and commit) AND `profile` must be in the
   per-(actor, workspace) profile grants of the injected config.
   **On refusal the plant is STILL RESERVED**: a private refusal receipt (exact input fields,
   no uuid, no job) + a `refused` audit row (empty conversation-id sentinel) are committed,
   and the answer is `Unavailable` with no disclosure. A corrected retry uses a NEW command
   ID. **On success** — in the SAME transaction: insert the durable creation receipt
   (uuid, workspace, profile, collision-free fingerprint, `plantedAt = now`, phase `Pending`,
   dispatch state `queued`, attempts 0) and the `planted` audit row.
   **No journal row and no head advance**: pending is NOT public (plan §4/§3: pending is
   author-only; the public projection changes only at confirmation).
4. A reserved uuid is never reused: an existing `creations` uuid or an existing
   `canvas:<uuid>` conversations row is `CreationUuidConflict` (never invent a second UUID;
   reconcile by UUID lookup only, 2.6).

### 2.2 Pending invariants

- Pending is **unclaimable by anyone, including the author**: no `conversations` row
  exists, so `ForestStore.lookup/submit` on `canvas:<uuid>` answer `Unavailable`/missing.
  A pre-reservation guard (PG: V7 trigger; memory: equivalent in-store check) rejects any
  OTHER writer inserting a `conversations` row for `canvas:<uuid>` while the creation is
  not `Confirmed` — this is the **pre-reservation collision rejection** the future ingest
  writer must honor (§5).
- Pending stays visible to the **requester only**, via `status` (2.3). It is never in a
  window, facet, count or public journal.
- Early observer events for `canvas:<uuid>` may arrive BEFORE confirmation. The future
  ingest writer must merge them into the pending creation WITHOUT making it claimable and
  WITHOUT overwriting early fields (§5). This interpreter does not implement the merge.

### 2.3 `status(actor, forestId, commandId)` — requester-only, access re-checked

Returns the recorded `CreationView` iff: a creation receipt exists for the exact
`(forest, actor, commandId)` AND the actor STILL has a `Read` grant in the creation's
workspace in that forest. Access lost (revoked membership / hidden workspace facts) ⇒
`None` — never a leak of phase, uuid or revision. Replay of `plant` re-checks access the
same way (a replay after revocation answers `Unavailable`, `replayed = true`).

### 2.4 `takeWork(forestId, limit, now)` — bounded ordered dequeue, grants rechecked

- Bounded: `limit` must be in `1..Creation.MaxTakeBatch (128)` (else `ReadRequestError`).
- Ordered: `ORDER BY plantedAt ASC, uuid ASC` (deterministic; oldest reservation first).
- Only jobs in dispatch state `queued` are eligible. PG uses
  `SELECT … FOR UPDATE SKIP LOCKED` so concurrent workers never double-hand a job; memory
  holds its single store lock for the whole dequeue.
- **Grants are rechecked just before the effect is handed out, SERIALIZED against membership
  revokes**: the membership grant rows are locked `FOR UPDATE` inside the dequeue AND the
  workspaces registration row is locked `FOR SHARE`, so a committed revoke (or workspace
  de-/re-registration) either happened BEFORE the dequeue (job cancelled) or cannot commit
  until after it. A job whose requester lost `Read`+`Plant` (or registration) is CANCELLED in
  this transaction (phase `Failed`, reason `accessRevoked`, dispatch state `settled`) and NOT
  returned — cancelled work is never dispatched and a cancelled creation is never claimable.
  The cancellation is AUDITED exactly like the PG `settleTerminal` path in both interpreters
  (a `failed` audit row; the `accessRevoked` reason lives on the creation record).
- Returned jobs are marked `dispatched`, `attempts + 1`, `dispatchedAt = now`. The
  `attempt` number is the CAS token for `settle`. Network I/O happens OUTSIDE the store
  transaction, between `takeWork` and `settle`.
- An abandoned dispatch (worker crash after take, before settle) is NOT re-queued by a
  later `takeWork` (no duplicate effect). Recovery is `abandoned` + `reconcile` + `settle`
  (2.6).

### 2.4a `abandoned(forestId, dispatchedThroughMillis, limit)` — read-only recovery

The worker that crashed lost ALL job ids, so recovery starts here: a bounded, indexed,
READ-ONLY lookup of the jobs that were **dispatched** at or before the threshold and are
still **pending** (never queued ones), ordered by dispatch age (`dispatchedAt`), then uuid;
served by `idx_creations_forest_dispatched`. It returns the ALREADY-ASSIGNED attempt tokens.
The worker then looks each uuid up on the Canvas adapter (one at a time, on startup or after
a watchdog) and settles the real outcome. **Duplicate lookup is safe**: `abandoned` changes
no state, and `settle` is CAS-guarded on the exact attempt token, so only one settle of a
given dispatch can ever commit an effect; every other concurrent/duplicate settle answers
`Stale`. It NEVER creates anything again.

### 2.4b `plantChoices(actor, forestId)` — authorized choices

Every `(workspace, profile)` pair the actor may plant right now: memberships with `Read`+`Plant`
intersected with the registered-workspace AND registered-profile config and the per-
(actor, workspace) profile grants, deterministically ordered by (workspace id, profile)
ASCENDING ("gardener" BEFORE "scout"). PG rechecks workspace registration through a SQL
JOIN + DISTINCT against the `workspaces` table — a membership row WITHOUT a registered
workspaces row is excluded even if the injected config registers it (current schema
registration wins). Derived from CURRENT state — safe to call before any plant; used by the
UI worker and by the fake-Canvas worker driver.

### 2.8 `confirmedCanvas` — the explicit claim-eligibility fact (Policy)

M1 eligibility is Failed-only, so a confirmed creation canvas (Growing at birth) would never
be claimable. `Policy.eligibility` therefore carries an EXPLICIT default-false
`confirmedCanvas: Boolean` fact, and BOTH interpreters pass it on `submit` ONLY after an
AUTHORITATIVE durable-phase lookup for `canvas:<uuid>` ids (PG: `creations.phase` by
`substring(id, 8)` scoped to the command's forest; memory: the in-store creation row).

**Decision-2 note (M5 K1):** a confirmed canvas is BORN owned by its original requester at
rev 1, so at confirmation the fact is not yet needed for the creator (the owner's own re-claim
at the current revision is `Unchanged`; a teammate's is `AlreadyClaimed`). It keeps the canvas
eligible for the NORMAL claim rules AFTER an explicit owner release (rev 2): any authorized
worker (incl. a teammate) claiming at the fresh revision succeeds by the ordinary `Decision`
table — no special privilege, no automatic release, no takeover.

Rules:

- No client-supplied or prefix-only trust: the prefix alone proves nothing; the phase must
  come from the store. NO extra SQL/lookup runs for non-canvas ids (exact M1 cost path).
- A nonarchived + visible + Claim-granted confirmed creation canvas is ELIGIBLE regardless
  of telemetry/status; archived stays ineligible; readers stay Unauthorized.
- Everything else keeps exact M1 semantics: non-canvas ids (including the Growing synthetic
  conversation) stay Blocked; the Failed synthetic target is claimable as before.
- Release is NEVER automatic: the owner releases explicitly (decide's NotOwner keeps
  non-owners out); there is no time-based or telemetry-based auto-release anywhere.
- No Stainless surface changes; no old expectation changes (the fact defaults to false).

### 2.7 Lock order and the topology lock (PG)

`lockTopology(conn, forestId)` is a transaction-scoped advisory lock in a **separate
namespace** from the command lock (`hashtext('darkforest-topology')` vs the
`(forest|actor, commandId)` pair). It is taken BEFORE any membership/conversation/creation
row lock in: `plant` (after the command key), `settle` (before the creation row lock) and
the topology mutations `addNode` / `removeNode` / `updateSeverity`. The M3 ingest writer will
take the SAME lock. It is deliberately **NOT** taken on the claim fast path (`submit`):
claims serialize on the command lock + the target conversation row exactly as in M1/M2,
with no new lock. Full order for creators: **command key → topology → row locks → forest
head** (head last, as in M1/M2). Memory: everything runs under the single store lock.

### 2.5 `settle(forestId, uuid, expectedAttempt, outcome, now)` — guarded CAS, once

One transaction:

- `Unknown` when no creation row exists in this forest.
- `Stale` (no state change) when the row is not in dispatch state `dispatched`, or
  `attempts != expectedAttempt`, or it was already settled. A delayed/duplicate settle —
  e.g. a receipt that arrives after the job was recovered — can never overwrite a newer
  outcome (same discipline as the M1 stale-receipt rule).
- `Failed`/`Uncertain`: CAS the phase `Pending → Failed|Uncertain` exactly once, record
  `settleOutcome`/`settleReason`/`settledAt = now`, mark dispatch `settled`, audit the
  row. **No conversation row is ever created for failed/uncertain** — they are never
  claimable, and the creation stays visibly uncertain for explicit review (plan: "If
  Canvas cannot establish the result, keep it uncertain").
- `Confirmed`: CAS `phase: Pending → Confirmed` (a second confirmation is impossible —
  "Confirm it once, whichever response arrived first"), then in the SAME transaction:
  1. insert the durable conversation `canvas:<uuid>` — `status Growing`, `archived/hidden
     false`, **`owner_id = the persisted ORIGINAL requester (`creations.actor_id` — never
     the worker, never a client-supplied label), `claim_rev 1`** — decision 2
     [M5-DEMO-CREATOR-20261224-0859] exclusive auto-claim (`CreationAutoClaim` in
     `core/Creation.scala`), atomically initialized in this SAME transaction/CAS as
     creation+Root+node_flat+projection: **no intermediate unclaimed row ever exists and
     there is NO synthetic claim submission** (no receipt, no `claimed` audit row, no claim
     journal row). The V7 pre-reservation trigger passes because the phase is already
     `Confirmed` in this transaction.
  2. insert the Root tree node `canvas:<uuid>` (birth = `now`) and insert EXACTLY ONE new
     `node_flat` root row with the correct M2 structural fields (root_sort_key = -birth,
     depth 0, sibling_rank 1, empty path, path_ids = own id, visible, vdc/latest_activity 0)
     — never `refreshAfterTopology(None)`, which would reload the whole forest and rewrite
     every unrelated root. Confirmed creations become visible in the shared forest exactly
     like seeded roots.
  3. audit `confirmed` — **the ONE existing confirmed audit row reflects the 0→1 auto-claim
     (rev 0→1); every OTHER audit row (planted/refused/failed/uncertain) stays 0→0,
     unchanged**.
  4. advance the transactional `forest_head` FIRST, then insert the journal row
     (**`op = "create"`, rev 0→1, `owner_after = the creator`**, `commit_head = newHead`)
     and `pg_notify` (`darkforest_journal`) — the SAME single head bump/notify as any
     other create: the M1/M2 atomic head+journal+wake-up contract, same lock
     order as claims. The V6 routing-stamp triggers stage the view epoch automatically
     inside the same transaction.
- **No re-claim on replay** (decision 2): after an EXPLICIT owner release (rev 2) or a
  teammate's later claim (rev 3), every replay path — a delayed/duplicate `settle` with
  the original attempt token, a `plant` replay, a lookup-only `abandoned`/`reconcile`
  recovery — answers `Stale`/the recorded view and NEVER re-claims for the creator or
  touches the conversation. There is no takeover, no unconfirmed claim, no worker-as-owner.
- Reply `Settled(phase)` carries the phase that was committed.

### 2.6 `reconcile(forestId, uuid)` — UUID-only recovery lookup

Server/worker-side (no actor scoping — it is the recovery path for abandoned dispatches,
which `abandoned` (2.4a) redisCOVERS): returns the current `CreationView` for the reserved
uuid, or `None`. The reconciler calls the Canvas adapter's lookup-by-uuid OUTSIDE any
transaction and settles the result with `settle` (guarded by the attempt CAS). It NEVER
creates a second creation or a second UUID: if the row is missing, the reservation never
happened and the caller must not retry the plant silently.

## 3. Shared command-key discipline

`creations`, `creation_refusals` (V7) and `receipts` (V1) share the
`(forest_id, actor_id, command_id)` key space: `PgStore.submit` and `MemoryStore.submit`
now reject any claim command whose `(forest, actor, commandId)` holds a creation OR refusal
receipt with `CommandIdReuse` (no state change), and `plant` rejects a plant command whose
key holds a claim receipt. Uniqueness is therefore GLOBAL per actor+forest across ALL
command families, enforced by the database (PG: three tables + explicit in-transaction
checks under the advisory command lock; memory: the single store lock).

## 4. Boundary review card (research template; rewrite plan §3)

Success path: `plant` → `Pending` (author-only) → worker `takeWork` → adapter call
(outside tx) → `settle Confirmed` → `canvas:<uuid>` exists EXCLUSIVELY owned by its
persisted ORIGINAL requester at rev 1 (decision 2), in the window, journalled
(`create` rev 0→1, owner_after = creator), head advanced, wake-up sent — all atomically.

| # | Boundary condition (arbitrary actor/workspace unless noted) | Expected reply / effect | Verified by |
|---|---|---|---|
| 1 | Plant with Read+Plant grants, allowed workspace+profile, free canonical uuid | `Pending` view; durable receipt + `planted` audit; NO journal/head | MemoryCreationSpec; PgCreationSpec |
| 2 | Plant without Plant grant (e.g. reader) / unregistered workspace / profile not granted to THIS actor | `Unavailable` + PRIVATE refusal receipt + `refused` audit; no uuid/job/disclosure | both specs; refusal-after-grant test |
| 2a | Refused command ID replayed with the SAME input after a grant | still `Unavailable` — never silently becomes a plant | both specs |
| 2b | Refused command ID reused with DIFFERENT input (or by a Claim) | `CommandIdReuse`; nothing changes | both specs |
| 3 | Plant replay: same `(forest,actor,commandId,workspace,profile)` | recorded view, `replayed = true`; no second row, no new audit | both specs |
| 4 | Plant replay with DIFFERENT workspace or profile under the same ID | `CommandIdReuse`; nothing changes | both specs |
| 5 | Plant with a commandId already used by a CLAIM (and vice versa) | `CommandIdReuse` both directions; nothing changes | both specs |
| 6 | Plant with a uuid already reserved or already a conversation id | `CreationUuidConflict`; nothing changes | both specs |
| 7 | Malformed uuid (not a canonical lowercase UUID: empty / uppercase / `uuid-0001` / `:` / `/` / whitespace / wrong length) | `CreationUuidInvalid`; nothing changes | both specs + core CreationSpec |
| 8 | Pending creation claimed by the author or anyone | `Unavailable` (no conversations row); unclaimable even after early observer events (ingest contract §5) | both specs (claim-on-pending) |
| 9 | `status` by the requester with access | recorded view (any phase) | both specs |
| 10 | `status`/plant replay after Read or Plant grant revoked, or membership gone | `None` / `Unavailable` — no phase, uuid or revision leak | both specs (revoke) |
| 11 | `status` for another actor's commandId, or foreign forest | `None` (author-only) | both specs |
| 12 | `takeWork` bounded/ordered | ≤ `MaxTakeBatch` jobs, `ORDER BY plantedAt, uuid`; limit out of range ⇒ `ReadRequestError` | both specs |
| 13 | `takeWork` after the requester lost Read or Plant (serialized against committed revokes via locked grant reads) | job CANCELLED (`Failed`, `accessRevoked`, never claimable), not returned | both specs; PG revoke-race test |
| 13a | `takeWork` grant check races a committed revoke | job ends up EXACTLY one way: dispatched or cancelled — never both | PgCreationSpec revoke-race test |
| 13b | `abandoned` after an abandoned dispatch (worker lost all ids) | read-only bounded age-ordered rediscovery with the ALREADY-assigned attempts; queued jobs never returned; repeated lookups change nothing; duplicate settle `Stale` (CAS) | both specs |
| 13c | `plantChoices` | deterministic (workspace, profile) ASCENDING order ("gardener" BEFORE "scout"); actor-scoped; injectable restriction shrinks them; unregistered profile refused even when granted; PG JOIN+DISTINCT excludes a membership without a workspaces row; plant enforces the same set | both specs + core CreationSpec |
| 13d | Confirmation projection side effects | EXACTLY ONE new node_flat row; unrelated rows (seeded roots' structural fields) byte-identical | both specs |
| 22 | Claim a CONFIRMED creation canvas (authorized worker/teammate) | at birth the creator owns it at rev 1: teammate `Claim(1)` ⇒ `AlreadyClaimed(creator, 1)`; AFTER an explicit owner release (rev 2) a `Claim(2)` by any authorized worker ⇒ `Claimed(3)` — the explicit `confirmedCanvas` fact; eligible regardless of Growing telemetry | both specs |
| 23 | Reader claims / NON-owner releases a confirmed creation | `Unauthorized` / `NotOwner` — release never automatic; owner releases explicitly (`Released`); non-owner management is `NotOwner`, a stale pin `Conflict` (M4 rules unchanged) | both specs |
| 24 | NON-canvas ids keep exact M1 semantics | the Growing synthetic conversation stays `Blocked`; the Failed target claims as in M1; no extra lookup for non-canvas ids | both specs |
| 14 | Two workers `takeWork` concurrently | each job handed out exactly once (PG `FOR UPDATE SKIP LOCKED`; memory single lock) | PgCreationSpec race |
| 15 | Abandoned dispatch (take, no settle), then another take | job NOT re-dispatched (no duplicate effect); recovery via `reconcile`+`settle` only | both specs (crash/timeout) |
| 16 | `settle` with wrong attempt / already settled / never dispatched / unknown uuid | `Stale` / `Stale` / `Stale` / `Unknown`; no state change | both specs |
| 17 | `settle Failed` / `Uncertain` | phase terminal, audited, NO conversation row, never claimable; duplicate settle `Stale` | both specs |
| 18 | `settle Confirmed` twice (duplicate delivery / response-first vs observer-first); or a replay AFTER an explicit owner release (rev 2) / a teammate's later claim (rev 3) | first commits the conversation (born owned by the creator at rev 1) + node + journal + head + notify; every later settle is `Stale` — confirm exactly once, NO re-claim on replay | both specs |
| 19 | Confirmed creation | `canvas:<uuid>` Growing, OWNED by the persisted ORIGINAL requester at rev 1 (decision-2 auto-claim), Root node visible in the window, ONE `confirmed` audit 0→1, journal `create` rev 0→1 owner_after = creator + head +1 atomically; no intermediate unclaimed row, no synthetic claim submission; owner release ⇒ `Released(2)`, teammate re-claim ⇒ `Claimed(3)` | both specs |
| 20 | Two simultaneous creators, distinct command IDs | two distinct conversations, two distinct UUIDs, EACH owned by its own creator at rev 1 | both specs |
| 21 | Same-command concurrent plant race (PG advisory lock; memory lock) | one fresh `Pending` + one replay; effect exactly once | PgCreationSpec race |

## 5. Contract for the later ingest writer (NOT implemented here)

The M3 ingest writer (executor A's reducer landing + the store writer) MUST:

1. **Lock protocol**: take locks in the M1/M2 order — advisory command lock
   `(forest, actor, commandId)` → the forest TOPOLOGY lock (`lockTopology`, §2.7 — the
   ingest writer takes the SAME lock) → `conversations` row `FOR UPDATE` →
   `membership_grants` `FOR UPDATE` → `forest_head` (via `updateHead`) — and treat the V7
   `creations` table as locked state read inside the same transaction. Memory: everything
   under the single store lock.
2. **Pre-reservation collision rejection**: an event batch may NEVER insert or overwrite
   a `conversations` row whose id is `canvas:<uuid>` for a creation that is not
   `Confirmed` (PG enforces this with the V7 trigger — an INSERT raises; memory enforces
   the equivalent check). Merging early observer events into a pending creation means
   staging their effects against the reservation (e.g. per-creation event staging keyed
   by the canonical id), NOT creating the claimable row early.
3. **Canonical lookup**: the canonical id of a creation is exactly `canvas:<uuid>`
   (`Creation.canonicalId`); look it up in `creations` (V7), never by guessing a second
   id. Merge rules: preserve `plantedAt`, uuid, actor, workspace, profile and the phase;
   never expose `Pending` publicly; never overwrite fields set at confirmation; a batch
   arriving AFTER confirmation merges normally into the existing conversation (dedup by
   event id as M0 established).
4. **Run telemetry never touches claim_rev** (M1 rule) and creation confirmation is the
   ONLY writer of the `conversations`/Root-node rows for a `canvas:<uuid>` id.

## 6. Invariants (SQL-level, V7)

- `creations.uuid` PRIMARY KEY — one row per reserved uuid; the canonical id is a
  deterministic function of it. `UNIQUE (forest_id, actor_id, command_id)` — the durable
  receipt key, shared with the claim/refusal receipt spaces by the §3 checks.
- `creation_refusals` — the private refusal receipts (same key space, exact input fields,
  no uuid/job columns).
- Indexes: `idx_creations_forest_queue (forest_id, dispatch_state, planted_at)` for the
  bounded ordered dequeue; `idx_creations_forest_dispatched (forest_id, dispatch_state,
  dispatched_at)` for the read-only `abandoned` recovery lookup.
- `phase ∈ {pending, confirmed, failed, uncertain}` and
  `dispatch_state ∈ {queued, dispatched, settled}` CHECK constraints;
  `attempts >= 0`; `settled_at`/`settle_reason` nullable, set only with a terminal phase.
- Trigger `darkforest_creation_pre_reserved_conv_ins`: on INSERT into `conversations`,
  if the id is `canvas:<uuid>` reserved by a creation whose phase is not `confirmed`,
  RAISE — pre-reservation collision rejection at the storage boundary (backstop for any
  writer, present and future). The guard extracts the uuid with
  `substring(NEW.conversation_id, 8)` ('canvas:' is 7 chars) so the lookup hits the
  creations uuid PRIMARY KEY instead of scanning with a concatenated column expression.
- Everything additive: no V1–V6 object is altered; `Migrations.Versions` appends
  `V7__creation` (V8 explicitly NOT); `Seed`'s reset list clears `creations` and
  `creation_refusals` first (test baseline); the PgReadsSpec exact migration list carries
  the appended V7 expectation.

## 7. Risks / open items (recorded, not blockers)

- `settle Confirmed` re-checks nothing grant-wise by design: the grant recheck point is
  `takeWork` (just before the effect is handed out, with locked grant reads); a dispatch
  that is already in-flight when a revoke lands is recovered via `abandoned`/`reconcile`
  and settled per its real remote outcome (a cancelled-but-executed creation would
  otherwise desync Canvas). Recorded here for coordinator review.
- **Decision-2 auto-claim edge cases (M5 K1):** (a) grant revoked BEFORE dispatch ⇒ the job
  is CANCELLED (`Failed`/`accessRevoked`) — no conversation, no claim (UNCHANGED); (b) grant
  revoked AFTER dispatch but BEFORE settle ⇒ confirmation PROCEEDS (desync protection — the
  remote effect already happened) and the conversation is still born owned by the PERSISTED
  requester (`creations.actor_id`) at rev 1; the claim is held until EXPLICIT release, and
  the auto-claim grants no permissions beyond the normal rules (a fresh plant by the revoked
  requester is still refused; the plant replay re-authorises to `Unavailable`). (c) If the
  owner loses `Read` before releasing, the claim stays held (release requires Read) — there
  is NO automatic takeover or release anywhere.
- The registered-workspace/registered-profile/per-actor-grant configuration is
  constructor-injected (`CreationConfig`: registeredWorkspaces + registeredProfiles +
  per-(actor, workspace) profileGrants, default `CreationConfig.Synthetic`; the three facts
  stay independent); real identity-provider integration is a later milestone decision
  (plan §7 open decisions).
- The claim fast path is UNCHANGED (no topology lock added to `submit`); the only new
  lock participants are plant/settle/topology-mutation transactions (§2.7).
- Build status: the R1 slot was static-only; build grant `m3-B-create-2029` (R2) makes B
  the sole build/fixture owner for unfiltered `coreJVM/test coreJS/test memory/test
  postgres/test` (PG lifecycle only for postgres/test). Results are recorded in
  `docs/milestones/m3.md`; the full gates must still pass unfiltered.