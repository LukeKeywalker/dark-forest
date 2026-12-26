# DarkForest rewrite plan

**Decision record and delivery plan · 22 December 2026 · Proposed**

Build the new dashboard alongside the Python dashboard in the DarkForest repository. Ship a single Scala application and a dedicated PostgreSQL database in containers on Abacus. Keep existing producers working throughout the transition.

**First demonstration.** Two people open the same forest in separate browsers. One scrolls back through a large history while the other plants a conversation. The new tree appears for viewers at the top. The reader farther down sees a new-items indicator and keeps the same card under the pointer. Both users try to claim one existing conversation. Exactly one succeeds. Both see who owns it, including after a server restart. The owner releases it and the other user can claim it.

**Confirmed collaboration rule.** A claim lasts until the owner explicitly releases it. Disconnect, inactivity, tab closure and deployment leave it intact. Teammates with read access can still inspect the conversation and its history.

[Delivery milestones](#6-delivery-order) · [Test runbook](dark-forest-e2e.md) · [Migration and rollback](#7-data-migration-and-abacus-deployment)

## 1. Architecture and server choice

**Use Scala 3, JDK 21, http4s Ember on the [stable 0.23 line](https://http4s.org/), Cats Effect 3 and FS2.** Serve the compiled frontend, WebSocket upgrade, observer ingest and health routes on one listener. Use a small JDBC pool with the PostgreSQL driver. Run blocking transactions on the blocking executor under a concurrency limit. Pin compatible patch versions in the first build.

| Candidate | Decision for DarkForest |
|---|---|
| [http4s Ember](https://http4s.org/v0.23/docs/integrations.html) | Recommended. Its [WebSocket application builder](https://raw.githubusercontent.com/http4s/http4s/series/0.23/ember-server/shared/src/main/scala/org/http4s/ember/server/EmberServerBuilder.scala) lets HTTP and sockets share the same authentication and lifecycle. Use FS2 streams and scoped resources for cancellation, heartbeats and bounded delivery. The cost is learning Cats Effect at the application boundary. |
| dCFO’s Java-WebSocket hub (`metazbot/server/src/main/scala/SocketHub.scala`) | Smallest departure from the demo. Its separate HTTP and socket listeners, executors and subscription cleanup leave more lifecycle and flow control code for us to maintain. |
| [ZIO HTTP](https://ziohttp.com/reference/socket/) | A viable channel-based alternative if the team standardizes on ZIO. Pick one effect runtime for the application. |

Validate efficiency with the [load and failure tests](dark-forest-e2e.md#performance-checks). The JVM serves the Scala.js assets, hosts an outbox worker and runs one change reader. PostgreSQL holds the durable state. WebGL runs on the browser’s GPU. No inference workload or broker is needed.

```text
Browser    Scala.js + Laminar controls ──┐
           WebGL2 forest + local camera ─┴─ WSS /dark-forest/stream ┐
Observers  Existing durable queues ──────── POST /ingest ───────────┤
                                                                    ▼
                                                      Scala / http4s application
                                                          │               │
                                                     PostgreSQL      Canvas adapter
                                                     state + jobs    private channel
```

### Build boundaries

Use sbt cross-projects. Keep the dCFO separation between a typed screen (`metazbot/dCFO/SCANYE-DRAFT.md`), read requests (`metazbot/core/src/main/scala/InvoiceQueries.scala`) and wire patches (`metazbot/wire/ReviewWire.scala`).

| Module | Responsibility |
|---|---|
| `core` JVM + JS | Domain IDs, screen declarations, queries, decisions, layout math, scene data and patch application. Allow only Scala runtime dependencies. |
| `wire` JVM + JS | Versioned frames and uPickle codecs. Validate untrusted values with core constructors. Encode 64-bit counters losslessly. |
| `browser` JS | Interpret the screen in Laminar, own the socket and camera, and draw the scene in WebGL2. |
| `memory` and `postgres` | Small, deterministic reference implementation and a production interpreter with migrations, scoped SQL, transactions and indexed projections. |
| `server` JVM | Authentication, WebSocket sessions, HTTP compatibility, subscriptions, timers and Canvas worker. |
| `laws`, `verification`, `e2e` | Shared conformance suites, Stainless obligations and Playwright scenarios. Keep proof and test libraries out of production. |

## 2. First screen and development workflow

Generate the screen from a closed Scala embedded DSL. The server selects a validated layout and sends it at subscription time. The browser has exhaustive interpreters for the allowed controls, layers and actions. This sketch illustrates three independently testable declarations.

```scala
val workspace = Screen(
  toolbar   = Toolbar(Search, WorkspaceFilter, FailedOnly, Plant, Zoom),
  viewport  = ForestView(Edges, Runs, Activity, ClaimBadges),
  inspector = Inspector(Summary, History, Claim, Release)
)

val needsOwner = ForestPlan.where(Failed && Unclaimed)

// Captured when the person selected a specific conversation
val target = ObservedClaim(conversationId, displayedClaimRevision)
val intent = ClaimConversation(target)
```

Changing the toolbar edits a layout. Adding “Failed and unclaimed” expands to existing predicates. Claiming a conversation invokes a separate decision. Layouts cannot supply SQL, Scala callbacks, HTML, an actor ID or extra permissions. Give controls and refusal codes typed message keys. Fail builds on missing enum cases and missing translations.

Laminar owns the search, filters, Plant form, action bar, history, connection status and keyboard navigation. Apply each accepted batch to one immutable projection and publish once to a `Var`. Key rows by ID. Keep the canvas mounted. Keep camera, focus, selection, drafts and pending command IDs separate from server data. A patch must never take focus or silently replace a selection’s expected revision.

### Hot reload in development

Provide one proposed `./dev` entry point for a disposable database, synthetic identities, fake Canvas, a coordinated sbt watch and Vite. Route HTTP and socket traffic through Vite’s same-origin proxy. Only restart affected modules after successful compilation.

- **Browser.** Use [Scala.js fast linking with Vite](https://www.scala-js.org/doc/tutorial/scalajs-vite.html) and an explicit [HMR boundary](https://vite.dev/guide/api-hmr) around exported `mount` and `dispose`. Save a small versioned UI state, dispose listeners, animation callbacks, Laminar owners and GPU resources, then remount. Restore the anchor and selection. Reconnect once if needed. Fall back to a page reload for incompatible module shapes.
- **Server.** Use development-only [JVM class redefinition](https://docs.oracle.com/en/java/javase/21/docs/api/java.instrument/java/lang/instrument/Instrumentation.html#redefineClasses(java.lang.instrument.ClassDefinition...)) for compatible method edits so sockets remain connected. Wire the successful compile hook to a local HotSwap agent. For structural or initialization changes use [sbt-revolver](https://github.com/spray/sbt-revolver) to restart the child JVM and exercise normal reconnect. Keep PostgreSQL running. A wire change rebuilds both sides and renegotiates the protocol.
- **Proof of reload.** Edit a label and a server decision while two browsers are connected. Observe the changes without manual refresh, with one active subscription per tab. Then force a structural restart. Verify the same owner, camera anchor and outstanding command result. Production images contain no watchers, agents or debug ports.

## 3. Algebra boundaries

Apply the *Identify invoice-api algebra boundaries* research, including its boundary study (`invoice-api-algebras.md`), extraction runbook (`dCFO-algebra-runbook/Runbook.md`), query cost experiment (`InboxRead-Fields/Design.md`) and shared read policy (`InvoiceRead-refactor/Readme.md`). These are optional references from the original design workspace. The rules below are self-contained. The implementation has no dependency on those projects.

Group operations that need the same authority, facts and atomicity. A read identifies the target and what the person saw. A write rechecks permission and freshness using those facts. The viewport, filter and pagination cursor never become write preconditions.

| Contract | Small public vocabulary | Consistency boundary |
|---|---|---|
| `ForestRead[A]` | `Window(anchor, before, after, detail)`, `Resolve(node)`, `History(node, cursor, limit)`, separate `Facets` | An authorized plan and snapshot. Resolve returns the canonical conversation and observed claim revision, or an unavailable result. History authorizes independently of the visible window. |
| `ConversationClaims` | `Claim(observed)`, `Release(observed)` | One conversation’s ownership. Sessions and child runs resolve to their nearest owning conversation. No implicit claim on another conversation nested below it. |
| `ConversationCreation` | `Plant(workspace, profile)`, `CreationStatus(commandId)` | Atomically reserve a stable ID and job. Confirm or reconcile the remote effect separately. |
| `RunIngest` | `Accept(batch)` | Authenticate the producer, validate and apply the batch atomically. Preserve event IDs, field clocks, replay enrichment and parent-cycle checks. Run telemetry never increments the claim revision. |
| `Management` | `Archive(targets)`, `Delete(targets)` | Preserve top-level eligibility and per-target results. The actor must own each target and supply its observed claim revision. Check the action grant before accepting a job. |

**Example workflow.** “Claim a failed conversation” expands to the `Failed && Unclaimed` plan, a window request, a selection and `Claim(observed)`. For a child run, resolve its owning conversation at selection time and show the actual target before confirmation. If the selection snapshot expired, ask the person to review it again. A new search or an updated status does not change the command’s target.

Share validation, predicate expansion, cursor checks, ordering rules and page limits across interpreters. Execute reads as collection operations in memory and parameterized, indexed queries in PostgreSQL. Cross-request bookmarks carry a stable sort key and ID, are scoped to the authorized plan and layout, and are revalidated on use. A database cursor never lives for the lifetime of a socket.

Write one review card per boundary using the research template (`dCFO-algebra-runbook/AlgebraCard.md`). Include a success, a refusal, a surprising sequence, all writers, the facts trusted from adapters and how each promise is checked.

Separate workspace grants for reading, claiming, planting and managing. A reader can inspect a claimed run. A worker can claim a confirmed conversation. Unattached telemetry stays read-only. Plant checks the caller’s allowed workspaces and profiles in addition to Canvas registration. Only the requester with current access can look up their command or creation status.

### Claim policy and PostgreSQL implementation

Use one pure `decide(before, actor, eligibility, intent): Transition` in both interpreters. Store `owner_id` (nullable) and `claim_rev` (nonnegative bigint) on the persistent conversation row. Keep the row and revision through release. There is always a row to lock, even on the first claim.

| First applicable condition for a new request | Reply and effect |
|---|---|
| Missing, hidden or unauthorized | `Unavailable` without identifying the owner |
| Ineligible lifecycle state or pending protected action | `Blocked` |
| Expected revision differs, even if the actor owns it again | `Conflict` with a fresh authorized observation |
| Claim by current owner | `Unchanged`, same revision |
| Claim by another person while held, or release by anyone except the owner | `AlreadyClaimed` or `NotOwner`, no change |
| A change would overflow the counter | `RevisionExhausted`, no change |
| Fresh claim on free conversation or owner release | Set or clear owner, advance once, return `Claimed` or `Released` |

1. Authenticate the session and bind each request to a unique `(forest, actor, commandId)`. Atomically reserve the receipt. For a repeat, check access again and return the recorded outcome for identical input. Reject different input under the same ID. A historical receipt can settle a pending command but never overwrite a newer owner badge.
2. Lock the target with `SELECT … FOR UPDATE`, check current grants and lifecycle under the same transaction, then run the shared decision. Persist changed state, audit entry, receipt and change record together. Serialize grant changes against protected writes. Release the database connection before network I/O. See [PostgreSQL row locks](https://www.postgresql.org/docs/current/explicit-locking.html#LOCKING-ROWS).
3. Check owner **and** claim revision for every protected action, including Release. Recheck grants, lifecycle and ownership immediately before dispatching queued actions. Cancel unauthorized queued work. Block transfers while dispatched work is unresolved. Reject cascades affecting another owner’s conversation. An archived record stays eligible for explicit Release through “My claims” without exposing its hidden history. Preserve the last ownership and revision on terminal tombstones.
4. On conflict, show the current owner and keep the draft. Require an explicit action on the refreshed view. Never retry with a silently refreshed revision.

**Race example.** Ana and Ben see a free conversation at revision 7. Ana wins and advances it to 8. Ben’s waiting command sees 8 and returns `Conflict`. A fresh attempt at 8 returns `AlreadyClaimed`. After Ana releases at 9 and reclaims at 10, her old tab’s Release at 8 still fails. A thousand new tool events have no bearing on any of these results.

No automatic takeover is proposed. Decide how to handle a departing owner before rollout. The safe default is an explicit handoff before deprovisioning. A privileged override would need its own agreed policy and audit trail.

### Adding conversations and the Canvas boundary

Preserve [Plant new tree](../darkforest/host/plant.py) with a workspace and agent profile. **Default (decided 2026-12-24; [M5-DEMO-CREATOR-20261224-0859] decision 2, retained by [M5-CANVAS-OWNER-20261224-0901]; targeted edit superseding the earlier “proposed default — confirmed creations enter the shared forest unclaimed”; the rest of the plan is preserved)** — the first visible **confirmed** new creation is automatically and exclusively claimed by the original requesting actor at revision 1, including retries, reconciliation and delayed completion, regardless of worker; no retroactive changes to preexisting/imported state or normal rules, and no claims on pending/failed. Show pending creation to its author immediately. Reserve one UUID and outbox job in PostgreSQL. The worker calls the private Canvas adapter outside the transaction. Merge early observer events into the pending `canvas:<uuid>` without making it claimable. Confirm it once, whichever response arrived first.

Expose pending, confirmed, failed and uncertain outcomes. Extend the adapter with a lookup by UUID. After a timeout or crash, reconcile by that ID before any retry. If Canvas cannot establish the result, keep it uncertain for explicit review. Never invent a second ID. The existing observer and adapter can stay as compatibility components while the application backend moves to Scala.

**Enforcement limit — DECIDED 2026-12-24 ([M5-CANVAS-OWNER-20261224-0901]; supersedes the earlier “until then” posture and the A6 [M5-DEMO-CREATOR-20261224-0859] scope that recorded direct Canvas edits as outside Dark Forest checks).** Ownership MUST ALSO be enforced INSIDE Agent Canvas itself, using the SAME authoritative claim as Dark Forest: server-side normal permissions AND the current individual owner for direct API/transport writes, message sends/edits, interrupt/resume, and queued jobs/retries. Non-owner Canvas UI is read-only; authorized teammate viewing is intact. An individual server-resolved actor is required — no shared service credential or client-provided label. Require race-safe fencing through execution; recheck grants/session and claim revision incl. release/reclaim; no stale sessions or replays. Explicit release only. No operational change. This decision is CLOSED: actual enforcement is REQUIRED, not optional. **BLOCKED (required, not waived):** the workspace has no actual Agent Canvas source/direct server/UI or submodule — only Dark Forest host clients and server adapters/test doubles — and no approved per-user Canvas identity binding; a dedicated **N** workstream must independently inspect and specify/test an isolated contract: isolated genuine Agent Canvas source + sanctioned user mapping + cross-product direct-path integration + two-user direct write/view/denial/revocation/session/race/retry evidence. Mock tests do NOT satisfy. (Historical supersession note: the earlier text required server-side enforcement or a claim-aware gateway “before advertising exclusive editing inside Canvas”, labelled the action “Claim in DarkForest” and kept external write paths out of the guarantee; targeted edit only, per the later explicit current-design request.) Read access always follows workspace grants.

## 4. Streaming the forest

The [current server](../darkforest/web/server.py) checks a full snapshot every two seconds per SSE reader. The [browser](../darkforest/web/static/app.js) rebuilds the node map and [redraws the SVG](../darkforest/web/static/js/forest.js). The rewrite should make network, drawing and cache cost depend primarily on the visible region.

### Window and camera

1. **Keep the tree recognizable.** Preserve newest Canvas conversations first, child ordering by branch severity then birth and ID, context ancestors for filtered hits, folds and the indented narrow-screen mode. Hide unauthorized nodes before computing counts, severity or edges. Keep search, workspace, time and failure filters meaningful across the authorized forest.
2. **Seek to a stable anchor.** Address a window by node ID, relative pixel offset, direction, row budget on either side, depth range, layout mode and detail level. Index roots by workspace, start time and ID. Maintain ordered child keys, visible subtree spans and branch severity for the default layout. Seek across roots and skip nonintersecting subtrees. Return ancestor positions and clipped edge endpoints when a parent lies outside the range. Break ties deterministically. Keep private folds and filters per view. Recompute affected spans for these views, with a bounded cache keyed by scope, query and revision.
3. **Paint in stages.** Send visible geometry and status first, then readable labels, then surrounding bands. Prefetch above and below within one screen of an edge, biasing toward motion. Reuse overlap by stable key. Evict distant bands under a byte budget. An evicted card remains selectable by ID. Load long history and tool details only for the selected run on an independent subscription.
4. **Zoom immediately.** Handle wheel, trackpad, pinch, drag and keyboard on the client. Interpolate the camera on `requestAnimationFrame`, maintaining the world point under the cursor or pinch midpoint. Change subscriptions only near band boundaries or when crossing detail thresholds. Use different thresholds for entering and leaving a level to avoid flicker. Reproject cached geometry until replacement detail arrives. Respect reduced motion.
5. **Bound extreme zoom.** At far zoom send aggregate bands with run counts and activity, then compact individual nodes, then full cards. Never fetch the whole forest to compute an overview in the browser. A cluster zooms to members. Only a resolved conversation can be claimed. When a new root, fold or reordering moves a retained anchor, compensate its screen offset. If it disappears, choose the nearest visible neighbor and announce the change.
6. **Keep WebGL local.** Use instanced cards and edges, a glyph atlas, dirty buffer ranges and a spatial index for picking and marquee selection. Size buffers for device pixel ratio. Rebuild them from retained data after context loss. Provide an accessible Laminar tree for the same bounded range, keyboard traversal across boundaries, focus indicators, touch targets and a usable fallback when WebGL2 is unavailable. Follow [WebGL rendering guidance](https://developer.mozilla.org/en-US/docs/Web/API/WebGL_API/WebGL_best_practices).

### Protocol and recovery

Use a versioned, same-origin WebSocket for all browser state and commands. Keep the existing authenticated producer `POST /ingest` with its 1–500 event, 1 MiB and HTTP 204 contract. Preserve the `/dark-forest/` mount path. The current [deployment guide](deployment.md) describes the separate observer and Canvas interfaces.

| Message family | Contract |
|---|---|
| `Hello / Welcome` | Negotiate protocol and layout versions, capabilities and authenticated workspace. Reject incompatible clients clearly. |
| `Watch / ReplaceWindow / Unwatch` | Identify subscription and generation. Send the plan, bounded viewport or history request. A newer generation cancels superseded work. |
| `Opened / Chunk / Ready` | Send a bounded snapshot in ordered parts for one generation and database watermark. Draw the visible part immediately. Queue live patches until this baseline is complete. |
| `Patch(base, next, through, operations)` | Update keyed entities, ordering, edges, removals and summaries. `base` and `next` refer to this projection. `through` is the latest covered commit. Coalescing may span multiple commits. |
| `Command / Result / LookupReceipt` | Correlate by command ID independently of camera generation. Support acknowledgement before or after a patch. An off-screen result must complete even if the card is absent. |
| `Applied / Reset` | Acknowledge consumed bytes or batches. On a gap or stale base, resnapshot the active window and inspector. |

Keep the camera generation, projection revision, database watermark and claim revision independent. Sequence frames per subscription and generation to detect missing chunks. Discard old generations before touching current state. Resolve a pending edit once its receipt arrives and the relevant projection covers the commit, or the target has left that view.

- **Close the snapshot race.** Commit changed rows and a journal batch under one transactional `forest_head` row increment per forest. Acquire the head in a consistent order for a short final commit section. A PostgreSQL sequence alone can allocate numbers in a different order from commits. Read head R and the bounded projection together in a short [repeatable-read transaction](https://www.postgresql.org/docs/current/transaction-iso.html). Close it before sending. Tail durable batches after R, even if a commit occurred while the snapshot was in flight. Use [NOTIFY](https://www.postgresql.org/docs/current/sql-notify.html) as a wake-up plus periodic polling. Monitor contention and journal lag.
- **Compute the right delta.** Invalidate by old and new membership, including displaced neighbors and ancestor summaries. Initially re-read and diff the bounded window on relevant changes. Use a fresh consistent watermark for the result. Unrelated commits can advance an internal cursor without generating a patch. Timer-driven stale badges, waits and rolling time filters can advance the projection without a database write. Test both. If the journal no longer covers the cursor, reset.
- **Bound work.** Coalesce rapid camera requests to the latest. Cap queued bytes, in-flight chunks and per-client work. Reserve capacity for command results. The [browser WebSocket API](https://developer.mozilla.org/en-US/docs/Web/API/WebSocket) lacks receive-side backpressure. When the client falls behind, drop superseded view work and resnapshot, or disconnect a stalled reader. Recover command outcomes from receipts. Reconnect with jittered backoff and fresh authorization. Never replay a mutation blindly.
- **Revoke access promptly.** Derive actor identity from a server-validated individual session. Validate Origin during upgrade, restrict message sizes and rates, reauthorize subscriptions and operations, and expire sessions. On scope loss cancel queued content, purge affected caches and reset or close. Keep producer credentials separate. Follow [OWASP WebSocket guidance](https://cheatsheetseries.owasp.org/cheatsheets/WebSocket_Security_Cheat_Sheet.html).

## 5. How a change earns confidence

**Write the decision once. Prove its consequences. Test every interpreter independently.** Use exhaustive matches and validated types first. Keep the Stainless-compatible policy in the production source tree. Put the proof harness in a separate build that consumes that exact source.

| Check | Evidence required before merging |
|---|---|
| [Stainless](https://epfl-lara.github.io/stainless/verification.html) | Prove fresh eligible acquisition succeeds when capacity remains, only an owner can release, a real change increments exactly once, stale requests preserve state, and two serialized claims at the same revision cannot both win. Fail on missing, unknown or invalid obligations. These proofs assume correct input facts and serialized steps. |
| [ScalaCheck](https://scalacheck.org/documentation.html) and [Discipline](https://typelevel.org/cats/typeclasses/lawtesting.html) | Run the same named rule sets against memory and real PostgreSQL. Generate fresh, stale, future, no-op, forbidden, exhausted and change-back cases explicitly. Compare replies **and** re-read persisted state, unrelated rows, receipts and effects. Record scenario counts, seeds, shrunk failures and discards. |
| Read and projection laws | Hand-authored expected IDs for small trees, named predicate equals expansion, no hidden ancestors leaked, adjacent windows agree on overlap, incremental patches yield the same result as a fresh authorized projection. Compare memory, SQL and any optimized path. Two implementations can share a bug. |
| Real infrastructure | In two PostgreSQL sessions hold the first claim open, observe the contender waiting, commit, and verify one winner. Repeat with rollback. Test a commit during subscription startup and a worker crash after remote success. Neither proof nor random scheduling establishes these properties. |
| Enforcement checks | Maintain an independent minimum inventory of interpreters, laws, proof names and coverage. Reject skipped or missing entries. Deliberately break a no-op label, remove a revision check and drop a write in scratch copies. Require the intended checks to fail. |

For a composed feature, review the declaration and its expansion. A new field needs visibility, null handling, storage and index review. A new primitive needs semantics, laws, both interpreters and query plans on dense and sparse data. Capture `EXPLAIN (ANALYZE, BUFFERS)` on synthetic fixtures. If arbitrary ranking or exact counts make scrolling too expensive, offer them as a separate read or maintain an indexed projection. Never silently narrow the result.

## 6. Delivery order

Each row ends in a runnable demonstration. Start with a real ownership race and a small render prototype in parallel. Keep the old dashboard usable until parity and cutover checks pass.

| Milestone | Work and exit condition |
|---|---|
| 0 · Characterize | Capture synthetic event replays, frozen-clock histories, ordering, interaction and mount-path fixtures from the existing suite. Agree on identity integration, Canvas enforcement scope and load profile. |
| 1 · One claim end to end | Build the shared core, two interpreters, first proofs and migration, individual test sessions, Ember socket, Laminar claim control and one WebGL card. Two browsers race, reload, release and reclaim. Both development reload paths work. |
| 2 · Progressive forest | Add bidirectional windows, semantic zoom, history and live projections. Demonstrate a large synthetic forest, a new root during scrolling, rapid zoom reversals, slow clients and gap recovery within the proposed budgets. |
| 3 · Real inputs and creation | Port the ingest reducer, test observer compatibility, wire Plant through a fake then authorized private adapter, and reconcile ambiguous results. Two simultaneous creators yield distinct conversations. Duplicate delivery yields one. |
| 4 · Parity and hardening | Restore search, filters, folds, multi-selection, six palettes, mobile layout, accessibility, context usage, tool and failure history, and configured management and explanation capabilities. Verify access revocation, guarded writes, backup restore and every required [end-to-end case](dark-forest-e2e.md). |
| 5 · Abacus cutover | Rehearse migration and rollback in isolation. After deployment authorization, shadow read-only, compare results, cut over once and run the restricted smoke checks. |
| 6 · UI parity (pre-cutover) | Recreate the original Python dashboard's visual and interaction parity in the new stack — full-height branching WebGL tree, shell/toolbar/filters/Plant/inspector/history, six palettes, mobile, keyboard/touch/selection/zoom, accessibility — against frozen synthetic reference fixtures, proven by fresh real paired screenshots under identical capture conditions (labeled comparisons, diffs and measures; reference screenshots must not be copied). Exit: the [evidence matrix](milestones/m6.md) recorded and reviewed; cutover readiness reassessed under §7. | 

**Milestone 6 — pre-cutover UI parity ([M6-PARITY-20261225], at USER request, 2026-12-25).** M5 closed with "the chain ends here; NO successor". That terminal decision **alone** is superseded: a UI parity milestone now precedes any future cutover decision. It reopens nothing else — M5 remains **BLOCKED / NOT ACCEPTED**, Agent Canvas enforcement remains **REQUIRED and BLOCKED** (genuine source + sanctioned identity + direct two-user evidence; mock/synthetic preflight does not count), identity remains **DEFERRED** (isolated mock demo only — not auth), and Abacus deployment remains **NO-GO** under §7 pending separate authorization. **No M7; no live approvals.** Requirements, matrix and evidence protocol: [milestones/m6.md](milestones/m6.md); gate commands and closed failure rule: [e2e runbook](dark-forest-e2e.md#m6-ui-parity-evidence-pre-cutover).

**Historical — synthetic verdict and REAL reopening (both superseded by the current final verdict below).** Coordinator decision 2026-12-25 12:30:10 UTC accepted M6 (limited) for the tested synthetic visual & interaction prerequisite, with recorded differences and limits; [M6-CONNECTION-GATE-20261225-1141] satisfied — not a pixel match, GPU SLA, live integration or deployment approval; M5 remained BLOCKED / NOT ACCEPTED (genuine native Agent Canvas enforcement + sanctioned identity still required; per-tab demo picker NOT auth; Abacus NO-GO; separate authorization; no M7). A new explicit USER directive then reopened M6 as REAL on 2026-12-25 ([M6-REOPEN-REAL-20261225]): the actual isolated r16 Scala preview on synthetic 63-node ingest + stock demo revealed coarse Not reported/Finished mismatch, UUID title despite assignment, year 58953, reversed horizontal trackpad, and unwanted level changes. The REAL round required real run-owned Scala+PgStore, synthetic real producer + WS with fake external Canvas only, reference Python, fresh pairs (desktop/mobile/selected/history/zoom), data/geometry/time/activity/claims/reconnect/negative assertions, and prior regression incl shared tests/laws as applicable; the M6-real slot was reopened (coordinator sole) with freeze on notification. That closure and its r16 evidence are SUPERSEDED — historical synthetic-only, no acceptance. Full ledger, evidence disposition and limits: [milestones/m6.md](milestones/m6.md).

**Current — FINAL VERDICT ([M6-REAL-FINAL-20261226], coordinator verdict 2026-12-26 03:25:22 UTC).** M6 ACCEPTED for the tested REAL isolated visual & interaction prerequisite [M6-REOPEN-REAL-20261225], including fail-closed [M6-CONNECTION-GATE-20261225-1141], with recorded differences and limits. REAL = original Python reducer/UI vs real Scala server PgStore/WS/browser, synthetic producer + stock + actual isolated claim; fake external Canvas only. NOT pixel perfection, NOT GPU or physical Mac hardware certification, NOT live integration or deployment authority. M5 BLOCKED / NOT ACCEPTED (genuine native Agent Canvas enforcement + sanctioned identity / direct two-user evidence required; per-tab mock demo NOT auth; NO-GO; no M7/release/cutover). Current verdict + five REAL issue dispositions + fresh guarded evidence (guarded `m4-gate.sh`/`m4-slot.sh` invocations): [milestones/m6.md](milestones/m6.md) § REAL FINAL verdict.

## 7. Data migration and Abacus deployment

**Production storage.** Use versioned migrations for forests, membership, conversations, run nodes, event history, per-field clocks, management state, evidence and explanation jobs, receipts, audit, outbox, projection indexes, change journal and head. Enforce unique source event IDs within a forest and unique canonical conversation IDs. Index histories by forest, node, source time and event ID. Keep claim revisions independent of producer metadata. Serialize tree topology changes so concurrent parent updates cannot introduce a cycle.

**Rehearsal.** Take a consistent SQLite backup including committed WAL data. Import to isolated PostgreSQL staging. Preserve event IDs, original ordering, node birth, winning field clocks, late evidence, archive precedence, terminal delete tombstones and nearest-Canvas visibility. Reconcile in-flight jobs before enabling workers. Start a new change watermark. At a fixed time compare counts, sampled histories, badges, tree order and hidden records against [the original reducer](../darkforest/web/ingestion.py) and [snapshot](../darkforest/web/snapshot.py). Require documented explanations for every difference.

**Abacus only.** Use a dedicated Docker Compose project with the app, private PostgreSQL volume and an optional private Canvas bridge. Build immutable images with the optimized Scala.js bundle. Pin image digests, mount secrets privately and set CPU, memory, log and disk limits. No GPU reservation, Docker socket, monitoring database reuse or public port. Use an approved private HTTPS/WSS entry point with individual sign-in and a loopback-bound origin. Leave the inference nginx routes and existing Compose projects alone. Confirm free space, port availability, backups and resource headroom before any deployment.

**Switch and recover.** Shadow a copy of the input with external actions disabled. Quiesce legacy writers, allow producers to queue, apply the final consistent import and verify parity. Switch ingest and browser routing together, resume queued events with deduplication and activate one worker. Check liveness, migration and database readiness, socket upgrade, journal lag, claim conflicts, request latency and outbox age. Exclude prompts, event bodies and credentials from logs.

Before new writes, rollback can restore the old route and drain queued input. After new writes, keep PostgreSQL authoritative. Roll back to a compatible Scala image or enter read-only recovery and reconcile the journal and remote effects. A stale SQLite restore would lose claims and could duplicate Canvas operations.

**Decisions before rollout — resolved 2026-12-24 (targeted edits per the later explicit current-design request; the plan otherwise preserved).** Which identity provider supplies individual users and workspace grants? → **DEFERRED** ([M5-DEMO-CREATOR-20261224-0859] decision 1, retained by [M5-CANVAS-OWNER-20261224-0901]): isolated mock demo only — dCFO-style tab-scoped picker, predefined names/roles, server-recognized identities/grants, no client role/actor trust; NOT real authentication; private deployment stays fail-closed with no picker fallback. Should a newly planted conversation be immediately claimed by its creator? → **YES** (decision 2, retained): the first visible confirmed new creation is automatically and exclusively claimed by the original requesting actor at revision 1 (incl. retries/reconciliation/delayed completion; no retroactive changes; no claims on pending/failed; explicit release only). Can Canvas enforce the same owner check on direct edits? → **YES, REQUIRED** ([M5-CANVAS-OWNER-20261224-0901], CLOSED): enforcement inside Agent Canvas itself using the same authoritative claim (individual server-resolved actor; no shared service credential or client-provided label; race-safe fencing; recheck grants/session/claim revision incl. release/reclaim) — **BLOCKED (required, not waived)** pending isolated genuine Agent Canvas source + sanctioned user mapping + cross-product direct-path integration and two-user direct write/view/denial/revocation/session/race/retry evidence (dedicated N workstream; mock tests do not satisfy). The initial implementation can proceed with synthetic identities and a fake Canvas adapter for the Dark Forest side only; no operational change. (Historical note: the prior text listed these three as open and defaulted to unclaimed new trees.)
