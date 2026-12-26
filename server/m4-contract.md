# DarkForest M4 server contract — WS session + synthetic worker

**Status: LIVE (promoted from the M4-H1 draft at M4-H2).** The H1 draft under
`target/verification/m4-H-draft/` is LEFT IN PLACE (frozen; promotion refused any overwrite
by construction). Source-level delivery at promotion time: NO build, sbt, test or check
script was run for the promotion itself (static slot) — the test inventory below is WRITTEN,
pending the next granted build slot. **Synthetic only**: no real data, no real external
actions, no network, no inference, no credentials anywhere.

Integration state (M4-H2; corrected at M4-H3 — see §9):

- `M4Session` / `M4Worker` promoted as NEW files under `server/src/{main,test}`;
- `WsSession`: `m4` negotiation slot, `processM4Text` routing (M4 BEFORE M3/M2/M1),
  `emitM4Frame` + reserved-tag purge routing, terminate-drop, combined M3/M4 scope hook;
- `M2Session.accessRevokedPurge`: the reserved `\u0000m4` tag drop added ALONGSIDE the
  frozen M3 drop (M2 pending-purge and M3 scope-termination semantics UNCHANGED);
- `ServerConfig`: `DF_M4_MANAGE` / `DF_M4_EXPLAIN` (§2); `ForestReads` EXACT-authorized-
  workspace-set + per-target probes (`manageWorkspacesFor` / `manageTargetsAuthorized`,
  fail-closed defaults + production same-workspace SQL, §5); `Main`: M4 worker resource +
  deterministic synthetic adapters (`M4Worker.SyntheticAdapters`) + banner line;
- `PgIntegration.bootstrap`: relays the explicit switch states through the 6-arg
  `PgStore.createForServer` (the H2 blocker — hard-wired `Disabled` — FIXED, §2/§9);
- M1 welcome grant vocabulary UNCHANGED (`GrantVocabulary` stays Read/Claim/Plant — Manage
  is never added to the old-client welcome surface).

Scope owned by this contract:

- `server/src/main/scala/darkforest/server/M4Session.scala` (per-connection controller)
- `server/src/main/scala/darkforest/server/M4Worker.scala` (app-scoped synthetic worker
  driver + injected adapter seams + numeric test evidence)
- `server/src/test/scala/darkforest/server/{M4TestSupport,M4SessionSpec,M4WorkerSpec,
  M4ServerConfigSpec,M4WsTestSupport,M4WsSessionSpec,PgM4IntegrationSpec}.scala`
- the §6 integration edits in `WsSession` / `M2Session` / `ServerConfig` / `ForestReads` /
  `Main` (owned by this line at M4-H2).

Sources of truth (REUSED, never copied or extended here): the LIVE M4 wire family
`wire/src/main/scala/darkforest/wire/{M4Protocol,M4Codec,M4ViewCodec}.scala` +
`wire/m4-contract.md`; the frozen core algebras `darkforest.core.{Management, ManagementStore}`
and `darkforest.core.management.{Explanation, ExplanationStore}` (M4-A1/A2); the M3Session /
CreationWorker / WsSession disciplines (`server/M3Session.scala`, `server/CreationWorker.scala`,
`server/WsSession.scala`, `server/m3-session.md`, `server/m3-outbox.md`). M1/M2/M3 semantics
are FROZEN and untouched (the M4 additions are strictly additive).

---

## 1. Negotiation and routing (single socket)

- The browser hello `clientId` prefix **`m2:m3:m4:`** (still starts `m2:` and `m2:m3:`) on a
  progressive stack whose store implements **BOTH** `ManagementStore` AND `ExplanationStore`
  earns `welcome` → `m2.supported` → `m3.choices` PLUS exactly ONE `m4.capabilities`
  announcement per connection (`M4Session.emitCapabilities`, once-only via the negotiation
  Ref; frame order: welcome, m2.supported, m3.choices, m4.capabilities).
- Routing is exclusive: an `m4.*` frame belongs to this family exactly when the top-level
  `type` starts with `m4.` (`M4Codec.routesToM4`, string- and escape-aware), checked BEFORE
  the M3/M2/M1 decoders at `WsSession.processText`. Raw `m2:`, `m2:m3:` and M1 clients never
  construct an `M4Session` — their `m4.*` frames are protocol violations at the router
  (no capability bypass, ever).
- **Single socket**: the whole M4 family shares the ONE existing WebSocket connection. No
  second socket, no side channel, no polling endpoint, ever.
- `m4.capabilities` carries `manageEnabled` (injected switch state, fail-closed default),
  `manageGranted` (the actor's ACTUAL Read+Manage grant — see §5) and `explainEnabled`
  (injected explanation config state). Purely informational: the wire NEVER grants anything;
  every guard is re-checked server-side per command.
- **No actor spoof**: the client NEVER supplies an actor/grant/enabled key (strict codec
  refusal at the frame boundary — a hand-crafted `actor` key is a protocol violation); the
  session actor comes from the authenticated upgrade only.

## 2. Configuration (EXACT names — LIVE since M4-H2)

| env var | absent (DEFAULT) | `synthetic` | any other value |
|---|---|---|---|
| `DF_M4_MANAGE` | management DISABLED for everyone (fail-closed) | `ManageConfig.Synthetic` (enabled) | refused at config parse (fail-fast, no echo) |
| `DF_M4_EXPLAIN` | explanation DISABLED for everyone (fail-closed) | `ExplanationConfig.Synthetic` (enabled) | refused at config parse (fail-fast, no echo) |

- These are SEPARATE synthetic switches: neither one enables the other; a switch is an
  INDEPENDENT feature gate, never a grant source (the grant is the actual membership, §5).
- `ServerConfig.syntheticSwitch` parses both names (absent/blank = disabled; trimmed
  `synthetic` = explicit injection); `WsSession.sendHello` injects the resulting
  `ManageConfig` / `ExplanationConfig` into every `M4Session.create`, and `Main` passes the
  same states into `M4Worker.WorkerContext`.
- `PgIntegration.bootstrap` relays the SAME explicit states BY NAME through the 6-arg
  `PgStore.createForServer` overload (m4-pg.md §3): the store-side switches are the config
  states (absent = the fail-closed `Disabled` default), so the store boundary and the
  session boundary can never disagree. The 4-arg legacy factory keeps its frozen
  `Disabled` default for non-M4 callers.
- The worker fails closed INDEPENDENTLY of the stores: a disabled family is never pulled
  (`takeManageOne` / `takeExplainOne` return empty without a store call), so a disabled
  config has ZERO worker effects.

## 3. Session controller (`M4Session`) — guard stack and disclosure discipline

Per commandId-bearing frame, in order:

1. **Scoped entry guard** — once scoped access was lost on this connection, a new command
   NEVER reaches the store (no mutation reserved to be silently suppressed, not even after a
   regrant on this socket): closed `m4.refused {unavailable}`. TWO AXES:
   - **Full scope** (`onScopeRevoked` / `onM2Purge`): blocks EVERY M4 command INCLUDING
     `m4.myClaims` (a Read/workspace loss silences every axis);
   - **Manage axis** (`onManageAccessLost`, set by `recheckManageAccess` or a post-store
     per-target manage probe): blocks the manage/explain commands ONLY — `m4.myClaims` rides
     the READ axis and stays available to an owner with Read (incl. archived rows) even
     after the Manage grant is lost. A RECHECK-detected manage-axis loss additionally
     TERMINATES the socket with the normal-close code (M3 R3 precedent): the browser must
     fold/reconnect and refresh its capabilities — a manage-axis loss must NOT leave a stale
     browser surface unnotified. The post-store rejection path does NOT terminate (the
     closed rejection IS the notification there).
   `m4.myClaims` carries NO commandId, so a blocked or unauthorized socket simply receives
   NOTHING (silent — no leak vector exists).
2. **Disabled switch** — closed `m4.refused {disabled}` BEFORE any store call (no
   reservation, no receipt).
3. **Session limit** — at most `M4Session.MaxInFlightCommands` (4) outstanding M4 commands
   per connection; overflow answers the closed `unavailable` rejection WITHOUT a store call.
   The slot is always released (`guarantee`).
4. **Lazy liveness gate** — `sessionLive` checked BEFORE the bounded `dbPermits` permit AND
   again after it is held: a closed/expired session never spends the author's database
   (`withLiveStore`, same discipline as M3Session §3).
5. **Post-store access re-read** — a disclosure-bearing reply passes the injected probes (or
   a second authorized store read for explanations) AFTER the blocking store call and BEFORE
   emission: still authorized ⇒ the ORIGINAL (store-re-authorised) result; access lost ⇒
   axis purge + closed rejection. Manage replies/receipts re-authorize the SAME TARGETS
   (`manageTargetsAuthorized`: every listed conversation must resolve to a workspace inside
   the actor's CURRENT exact authorized set — never a blanket any-workspace check, so a
   single-workspace loss mid-flight can never emit a stale scoped result); `myClaims` rows
   are re-authorized per row against the CURRENT Read workspace set (a row in a newly
   unauthorized workspace is never emitted; the loss purges the full scope). Probes are
   FAIL-CLOSED (a failing probe = no access / the empty set; sanitized exception-CLASS
   logging only).

**Revocation purge (no stale re-add):** every disclosure-bearing emission takes the ONE-permit
serialization gate and re-checks the (family-specific) blocked predicate INSIDE it;
`onScopeRevoked` / `onManageAccessLost` / `onM2Purge` take the SAME gate, set the flag(s) and
drop the queued scoped frames under it (reserved `M4Session.QueuedTag = "\u0000m4"`,
unforgeable by a client — NUL-prefixed subId). An in-flight emission is either queued before
the purge (then DROPPED) or suppressed after it. NO DB runs under the gate; once an axis is
revoked, its scoped M4 content is NEVER re-opened on the connection (the M1/M2/M3 surface is
untouched). `onM2Purge` takes M2 precedence (frozen Read-revocation reset semantics) and
marks the provenance flag.

**Closed rejections are never gated** (they carry no scoped data), so even a blocked
connection gets its closed refusal.

**No private refusal details:** inaccessible targets answer the store's closed per-target
vocabulary (`unavailable`, never an owner identity, job or revision); receipts and statuses
are requester-only (a store `None` answers the generic closed `unavailable` /
`ExplainOutcome.Unavailable` — never a state, report or revision); hidden targets, deleted
tombstones and other actors' jobs are never disclosed; NO actor identity ever rides a reply.

## 4. Synthetic worker (`M4Worker`) — protocol

App-scoped (one Resource fiber, `Main`-wired ONLY; test fixtures drive `loop` or the
`private[server]` dispatch phases directly), strictly sequential, mirroring `CreationWorker`:

```
recovery tick (bounded READ-ONLY manageAbandoned / explanationAbandoned, startup + every
  recoverMs, between jobs only, deadline reset per pass — no recursion)
→ takeManageWork / takeExplanationWork (limit 1; guards RECHECKED by the store in the
  dequeue transaction — cancelled work is NEVER returned, so a revoked job never reaches
  an adapter here)
→ SYNTHETIC adapter effect ATTEMPTED AT MOST ONCE, OUTSIDE every store transaction and
  every db permit (a hung adapter never holds a database permit)
→ CAS-guarded settleManage / settleExplanation (forest+actor+commandId+conversation+
  attempt, monotonic, absorbing terminal states)
```

- **Ambiguity**: a timed-out/malformed/ambiguous management dispatch is reconciled by the
  READ-ONLY same-conversation lookup (`lookup`), never by re-running the effect; an
  unresolvable lookup stays terminal `Uncertain(lookupUnresolved)` — never claimable, never
  a definite verdict, never auto-retried. A **stale/duplicate settle** (`Stale`) is logged
  and COUNTED, never retried. `Rejected` cancels: a corrected attempt is ALWAYS a new
  explicit command — there is NO retry channel and NO scheduler exists anywhere.
- **Recovery**: management recovery is LOOKUP-ONLY (a prior remote success may exist even if
  local guards drifted — never a re-dispatch, never a binding verdict). Explanation recovery
  re-runs the DETERMINISTIC adapter — safe by construction (an explanation has NO external
  side effect; the CAS admits exactly one settle per dispatch).
- **Explanation dispatch** is fed ONLY the safe closed `ExplanationDiagnostic` (the store's
  public projection — bounded fields, no raw producer data, no user data, no payloads) and
  settles `Ready(report)` / `Failed(reason)`; an adapter error settles a bounded terminal
  `Failed(adapterError)` (never a lost-effect ambiguity). Explanations are REQUEST-ONLY —
  nothing ever schedules or auto-retries one. Adapter-supplied reasons pass a CLOSED
  whitelist (`refused` / `lookupUnresolved` / `adapterError`); arbitrary text never rides a
  durable job row (the wire never forwards job reasons anyway).
- **Production adapters** (`M4Worker.SyntheticAdapters`, `Main`-wired): deterministic,
  side-effect-free, network-free — the durable effect (archive/delete) is applied by the
  STORE at settle, never by an adapter. No external calls exist anywhere in M4.
- **Test evidence without endpoints**: `M4WorkerEvidence` exposes bounded NUMERIC counters
  (dispatch/effect/settle/recovery per family, snapshot as `M4WorkerSnapshot` — no ids, no
  payloads). Job state and audit rows are exposed through the EXISTING store algebras
  (`ForestStore.audit`, requester-only receipt lookups); this worker adds NO endpoints.
- Logging is bounded and payload-free: family names, counts, closed vocabularies and
  exception CLASS names only — never conversation/actor/command ids or diagnostic contents.

## 5. Grant access — ACTUAL Read+Manage in the SAME workspace (never a global union)

The capability announcement and the manage probes read the actor's ACTUAL membership as an
EXACT WORKSPACE SET: `manageWorkspacesFor(actor)` returns every workspace in which the SAME
`(actor, workspaceId)` pair carries BOTH `Read` AND `Manage`. Production SQL
(`JdbcForestReads.manageWorkspacesFor`, against `membership_grants` with the `Manage`
permission CHECK widened by the V9 migration):

```sql
SELECT DISTINCT g.workspace_id
FROM membership_grants g
JOIN membership_grants m
  ON  m.forest_id    = g.forest_id
  AND m.actor_id     = g.actor_id
  AND m.workspace_id = g.workspace_id
WHERE g.forest_id = ? AND g.actor_id = ?
  AND g.permission = 'Read'
  AND m.permission = 'Manage'
```

The session TRACKS the announced set (`announcedManageWorkspaces`) and `recheckManageAccess`
compares EXACT sets: losing ANY announced workspace is a Manage-axis loss — EVEN WHILE OTHER
Read+Manage workspaces remain (a Boolean any-workspace probe could NOT see a
one-of-several loss ⇒ stale scoped results). The post-store guard is PER TARGET:
`manageTargetsAuthorized(actor, conversationIds)` counts the listed conversations whose
workspace is inside the actor's exact authorized set (parameterized `IN (...)`; an
unresolvable conversation is NEVER authorizable):

```sql
SELECT count(*)
FROM conversations c
WHERE c.forest_id = ? AND c.conversation_id IN (?, ...)
  AND EXISTS (
    SELECT 1
    FROM membership_grants g
    JOIN membership_grants m
      ON  m.forest_id    = g.forest_id
      AND m.actor_id     = g.actor_id
      AND m.workspace_id = g.workspace_id
    WHERE g.forest_id = c.forest_id AND g.actor_id = ?
      AND g.workspace_id = c.workspace_id
      AND g.permission = 'Read'
      AND m.permission = 'Manage'
  )
```

Parameter order (live `JdbcForestReads.manageTargetCheckSql`): the forest id FIRST, then the
conversation id list, then the ACTOR as the LAST parameter — the `g.actor_id = ?` binding is
the requesting actor, never a conversation column. A union of grants across DIFFERENT
workspaces (`Read` here + `Manage` there) is NOT access — the join key includes
`workspace_id` by construction. The `ForestReads` trait defaults are
fail-closed (`manageWorkspacesFor` = the EMPTY set; `manageTargetsAuthorized` = `false`):
every existing M1/M2/M3 harness implementation keeps compiling untouched and stays
fail-closed. The store-side decision (`ManageDecision.manageAuthorized`) enforces the same
rule at submission/dispatch time; the probes are the connection-level re-reads (capability
announcement + announced-set tracking + post-store per-target re-authorization + periodic
re-check). `readWorkspacesFor` (myClaims gate) is the actor's CURRENT Read workspace set
(the existing `workspacesFor` rule as a set; non-empty gates pre-store, per-row membership
gates post-store emission). M1 welcome grants (`GrantVocabulary`: Read/Claim/Plant) are
UNCHANGED — Manage never rides the old-client welcome surface.

## 6. M2/WsSession integration (IMPLEMENTED at M4-H2)

1. `WsSessionState.m4: Option[M4Session]` + construction in `sendHello` for an
   `m2:m3:m4:` client on a stack implementing BOTH algebras (same registration transition as
   M3: once-only, gated on `!closed`).
2. `processText`: `M4Codec.routesToM4(text)` checked BEFORE `M3Codec.routesToM3` /
   `M2Codec.routesToM2`; decode failure / un-negotiated `m4.*` = M1-style protocol violation.
3. `emitM4Frame`: strict `M4Codec.encodeServer`, tagged with `M4Session.QueuedTag`, counted
   against the socket bound (same class as M3 frames: no M2 credit ledger entry).
4. `dropQueued` routing: the reserved `\u0000m4` tag routes to `purgeM4Scoped` (M4 session
   `onM2Purge`) instead of a plain drop; `terminate` drops queued M3 AND M4 frames BEFORE the
   close frame.
5. M2 scope hook: the combined `progressiveScopeHook` reaches `m3.onScopeVerified` (M3
   semantics UNCHANGED) AND `m4.recheckManageAccess` on EVERY verified check that did NOT
   purge — a Manage-grant-ONLY loss is invisible to M2's lostRead/lostWorkspace purge AND to
   M2's Read/Claim/Plant vocabulary (Manage is NOT in it), so the bounded same-workspace
   probe is the only detection point (inert when Manage was never announced granted: zero
   database work).
6. `M2Session.accessRevokedPurge`: the reserved `\u0000m4` tag drop added ALONGSIDE the
   frozen M3 drop (M2 pending-purge and M3 scope-termination semantics UNCHANGED).
7. `Main`: parses `DF_M4_MANAGE` / `DF_M4_EXPLAIN` (§2) and wires `M4Worker.resource` with
   the deterministic synthetic adapters when the store implements BOTH algebras (registered
   after bootstrap, released with the M3 worker). Poll/backoff/recover bounds reuse the M3
   outbox bounds (same class of bounded work). Banner prints the switch state only.
8. `PgIntegration.bootstrap` relays the explicit switch states into the 6-arg
   `PgStore.createForServer` (§2): the store boundary and the session boundary share ONE
   config source — the M4 BLOCKER (4-arg factory hard-wiring `Disabled`) is FIXED.

### 6.1 Revocation/expiry survival matrix (no scoped M4 survivor)

- **M2 lostRead/lostWorkspace purge**: full-scope revoke — queued M4 frames dropped under
  the M4 gate; entry guard blocks every new command INCLUDING `m4.myClaims`.
- **Manage-ONLY loss** (scope hook or post-store per-target probe): manage-axis purge —
  queued scoped frames dropped, manage/explain commands blocked from now on (never re-opened,
  even after a regrant); a RECHECK-detected loss additionally TERMINATES the socket with the
  normal-close code (M3 R3 precedent) so the browser folds/reconnects and refreshes its
  capabilities — the browser is notified, never left with a stale manage surface.
  `m4.myClaims` rides the READ axis and stays available to an owner with Read (incl.
  archived rows) on the reconnected socket.
- **One workspace amongst multiple**: the session tracks the EXACT announced workspace set
  (§5) — losing ANY announced Read+Manage workspace purges the axis even while OTHER
  Read+Manage workspaces remain (a Boolean any-workspace probe could NOT see it); keeping
  every announced workspace keeps the axis (correct: access still exists). The post-store
  guard re-authorizes the SAME TARGETS per conversation, never a blanket any-workspace
  check, so a receipt/job for a newly unauthorized target is never disclosed.
- **Session expiry / termination**: the lazy liveness gate skips every store call (pre +
  post permit); `terminate` drops the reserved `\u0000m3` AND `\u0000m4` tags BEFORE the
  close frame; queued capabilities/results/reports cannot ride a dying socket.
- **Caps announcement**: tagged `\u0000m4` — a purged/terminating socket drops it; the
  once-only negotiation Ref makes a re-announcement impossible.
- **Defense in depth on command results**: every disclosed manage reply passes the
  post-store PER-TARGET re-authorization; `myClaims` rows pass per-row Read-set re-
  authorization; explain replies pass the second authorized status read; all are
  FAIL-CLOSED. Raw M1 sessions need NO new workspace-loss handling: M1 window reads are
  timer-polled through the authorized snapshot (every poll re-reads grants in the store), so
  a lost workspace converges on the next bounded poll tick and never re-discloses; M1
  commands re-check grants IN the store transaction. M4 routing touches no M1 path; no
  M1/M2 semantics were broadened or narrowed (the frozen M2/M3 revocation tests are
  untouched — the M4 purge rides ALONGSIDE them via the reserved tag).

## 7. Preserved semantics

M1/M2/M3 behavior is untouched: no new M1/M2/M3 enum cases, no view-field changes, no
command-key-space changes (M4 shares the existing global `(forest, actor, commandId)` receipt
key space — violations are `CommandIdReuse`), no change to the claim/creation families, M1
welcome grant vocabulary unchanged. The M4 additions are strictly additive at the wire,
session and worker layers. Filter/view/history queries (M4ViewCodec family) are NOT
integrated by this line (separate later task).

## 8. Test inventory (written — NOT run in this static slot)

`M4ServerConfigSpec`: absent = disabled (fail-closed); per-family `synthetic` independence;
non-synthetic values refused (no raw-value echo); blank = absent; trim discipline.

`M4SessionSpec` (session-controller, scripted fakes): capabilities once + actual grant +
fail-closed SET probe; disabled manage/explain refuse with the closed code and ZERO store
calls; revocation purge (queued drop, entry guard blocks new store effects, idempotent, no
re-add); post-store PER-TARGET loss ⇒ purge + closed rejection; M2 purge precedence;
request-order result mapping with per-target job state; replay re-authorisation mapping;
unknown/foreign receipt ⇒ closed unavailable; `CommandIdReuse` mapping; myClaims silence
without Read / after full revocation + bounded own-page mapping; **myClaims stays available
to an owner with Read after the Manage grant is lost (incl. archived rows)**; **losing ONE
of several announced workspaces purges the manage axis AND notifies (normal-close counter)**;
**myClaims never discloses a row in a newly unauthorized workspace (silent + full-scope
purge, no second store call)**; **`recheckManageAccess` purges the manage axis on a
Manage-ONLY loss and notifies (claims axis untouched)**; **`recheckManageAccess` inert when
Manage was never announced granted (zero DB work, zero notifications)**; explanation
explicit-only reservation; generic unavailable status (carries NOTHING); ready report +
closed refusal mapping; the in-flight session cap refuses overflow WITHOUT a store call.

`M4WorkerSpec` (real worker loop + dispatch phases): one take / one effect at most / one CAS
settle (evidence counts); stale settle absorbed (counted, never retried); ambiguous effect ⇒
read-only lookup, never a second effect; unresolvable lookup ⇒ terminal Uncertain; definite
refusal ⇒ whitelisted reason, no lookup; guard-revoked work cancelled at TAKE time (adapter
NEVER reached); disabled switches never pulled; explanation dispatch fed ONLY the safe closed
diagnostic + one settle; adapter failure ⇒ bounded terminal Failed; stale explanation settle
absorbed; management recovery LOOKUP-ONLY (never re-dispatches).

`M4WsSessionSpec` (REAL Ember app + REAL MemoryStore with explicit synthetic injections —
`server` already has `memory % "test->compile"`): `m2:m3:m4:` negotiation order + exactly-once
capabilities; raw `m2:`/`m2:m3:` clients get NO m4 frame and their m4 frames are protocol
violations; client-supplied `actor` key refused at the frame boundary (no spoof); claim →
manage accepted+queued → REAL worker dispatch against the REAL store → numeric evidence
(exactly one fake effect, one applied settle) → receipt shows `applied` job state → myClaims
shows the archived row; **Manage-ONLY loss over a live socket: REAL `revokeGrant` + probe-set
flip ⇒ the rate-limited scope hook purges AND closes the socket (normal close), then the
RECONNECTED socket announces `manageGranted=false`, myClaims still flows (Read axis,
archived kept) and a manage command answers closed — never a hang**; disabled-config wiring
(closed `disabled` refusals, zero take, zero effects).

`PgM4IntegrationSpec` (REAL-PG, `PgTestEnv` disposable loopback — fails LOUDLY, never
silently skips; FRESH isolated schema PER TEST like `PgLiveWindowIntegrationSpec`):
DISABLED bootstrap refuses every manage request BEFORE any reservation (command key stays
free — identical resubmit is NOT a replay); ENABLED bootstrap reserves for real against the
ACTUAL seeded Read+Manage membership (identical resubmit REPLAYS with EXACT ordered
outcomes); the §5 same-workspace SQL answers the EXACT authorized set (ana/ben = {oak},
rae Read-only = ∅), per-target re-authorization true for the owner-with-Manage and false for
Read-only, no cross-workspace union exists.

No test name uses a gate word; no conditional/environment-dependent test; every wait is
bounded (bounded polls / released latches / explicit cancel+join).

## 9. Promotion state

- DONE (M4-H2): `server/src/main/scala/darkforest/server/{M4Session,M4Worker}.scala`,
  `server/src/test/scala/darkforest/server/{M4TestSupport,M4SessionSpec,M4WorkerSpec}.scala`
  and this file promoted (overwrite refused; drafts left in place under
  `target/verification/m4-H-draft/`); §6 integration landed in `WsSession` / `M2Session` /
  `ServerConfig` / `ForestReads` / `Main`.
- DONE (M4-H3): the PgIntegration BLOCKER fixed (explicit configs relayed through the 6-arg
  `PgStore.createForServer`); Boolean any-workspace probe REPLACED by the EXACT authorized
  workspace SET + per-target re-authorization (§5); manage-axis loss now notifies the
  browser (normal-close terminate on the recheck path, §3/§6.1); `PgM4IntegrationSpec`
  added (enabled/disabled via the real bootstrap path).
- OPEN before the next build slot: run `server/test` unfiltered (JDK 21) under a granted
  slot; the E2E §10 plan needs its own harness grant.

## 10. E2E synthetic test synchronization plan (held-queue cancellation via ACTUAL permission revocation)

Goal: prove end-to-end that a revocation landing MID-FLIGHT cancels the held scoped reply
and the queued job WITHOUT any sleep-based race and WITHOUT a public probe. Synthetic-only,
disposable loopback PG (`tools/engine/pg-lifecycle.sh` fixture), owned by the E2E harness
(a LATER grant — this contract ships the PLAN + the in-process numeric evidence only):

1. **Fixture**: seed ana/ben + oak with Read+Manage (V9 widened CHECK); ana owns a target
   conversation at a known revision.
2. **Hold the queue with the EXISTING SQL locks — NO special seam or endpoint**: open an
   `m2:m3:m4:` socket; the harness FIRST opens a COMPETING psql transaction that takes
   `SELECT ... FOR UPDATE` on the target conversation row (the SAME row lock the store's
   `submitManage` takes inside its deterministic lock order — conversation rows ASCENDING
   id, grants ASCENDING workspace), then the socket sends `m4.manage`. The server's
   `submitManage` BLOCKS on the conversation-row lock: the command is held IN FLIGHT by the
   database's own lock manager — no test-only latch, no production seam, no endpoint. The
   held state is observable deterministically (the command fiber is parked on the row lock;
   a second bounded poll confirms no receipt exists yet).
3. **Revoke for real**: while the reply is held, revoke the Manage grant with a DIRECT
   parameterized `DELETE FROM membership_grants WHERE ... permission='Manage'` against the
   disposable DB (test-owned; NEVER via any server endpoint — no public probe exists), then
   COMMIT. A second variant deletes the whole membership row (full-scope purge path).
4. **Release + observe** (bounded waits only): COMMIT the competing lock-holding
   transaction so the held `submitManage` PROCEEDS — inside its transaction the store
   RE-CHECKS the (now revoked) grants and decides per target (`Unavailable` for the revoked
   target; the reservation is never made for it):
   - the held reply carries NO stale accepted result: the target is refused/replayed
     `Unavailable` by the store, and the session's post-store PER-TARGET probe (now failing
     closed for the revoked workspace) answers the closed `m4.refused {unavailable}`;
   - the M2 scope hook / revalidation tick purges the manage axis (Manage-only variant:
     queued scoped frames dropped AND the socket closes with the NORMAL code — the harness
     RECONNECTS and asserts `manageGranted=false` caps + `m4.myClaims` still flows with the
     archived rows) or the full scope (membership variant: entry guard silences EVERY
     axis — `m4.myClaims` answers silence);
   - worker evidence: any job reserved BEFORE the revocation is CANCELLED at
     `takeManageWork` (the store's dequeue guard recheck — the SAME existing lock/SQL
     discipline, cancelled work is NEVER returned) — asserted via the SANITIZED PRIVATE
     numeric counters (`M4WorkerEvidence.snapshot`: dispatch/effect counts consistent with
     zero or exactly one effects) AND the durable store transitions (`manage_jobs.state`,
     audit rows) read by the test through the store algebra / parameterized SQL.
5. **Synchronization rules**: every wait is a bounded latch/poll (no fixed sleeps); the
   revocation COMMITs BEFORE the competing lock transaction releases (deterministic
   ordering: revoke → release → the held store call decides against the NEW facts); the
   fake effect count is the ONLY effect evidence (no endpoint exposes jobs/audit/counters —
   they live in the store algebras and the private test fixtures; the ONLY synchronization
   primitives are the database's own row locks and bounded client-side waits).
6. **Negative controls**: a disabled-config run (`DF_M4_MANAGE` absent) must produce ZERO
   reservations and ZERO worker effects for the same sequence (closed `disabled` refusals).
