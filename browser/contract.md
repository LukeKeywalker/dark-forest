# DarkForest M1 integration contract (protocol, selectors, module boundaries)

**Owner: executor B. Status: PUBLISHED — server/e2e/reload follow-ups integrate against this.**
Last updated: M1 phase 4 — §10.3 reload proof aligned with the final code; coordinator
acceptance run 20261223T011703--4048738 (9/9, 0 skipped).

This document is the single coordination point for:

- the **wire protocol** (`wire/`, uPickle, JSON over WebSocket),
- the **browser** (`browser/`, Scala.js ES modules + Laminar + one WebGL2 card),
- the **closed screen DSL** (`core/src/main/scala/screen/`, owned by B),
- the **server follow-up** (test-only synthetic sessions, cookies — owned by a later worker),
- **e2e/reload harnesses** that need stable selectors.

Worker A (8d6aa650-6d61-58d3-9fd6-8c6a1af6f4f4) owns `build.sbt`, the core domain, the DB and all
Scala builds. `tools/engine/contract.md` (A) had not emerged when this was written; anything below
that touches core domain types is marked **[A]** and must be reconciled with A's names.

---

## 1. Transport and mount

- Same-origin WebSocket: `wss://<origin>/dark-forest/stream` (loopback `ws://` in dev/test).
  The `/dark-forest/` mount path is preserved for HTTP assets (characterized by
  `tests/ui/test_mount_path.cjs`: assets resolve relatively).
- All frames are JSON text messages. Every frame carries `v` (integer protocol version) and
  `type` (string). Current protocol version: **1**. Incompatible `v` → server sends `refuse`
  and closes; client refuses to connect on unknown server `v`.
- Origin is validated by the server during upgrade. Message size cap (client→server): 64 KiB.
  Client-side inbound cap: 1 MiB queued application data (per rewrite plan §4).

## 2. 64-bit counters are lossless

All 64-bit counters — `claimRev`, `watermark`, `through`, `base`, `next`, `revision` — are encoded
as **canonical decimal strings** (`"0"`, no leading `+`, no leading zeros except `"0"` itself,
`0 .. 9223372036854775807`). Never JSON numbers: JS `Number` loses integers above 2^53.
Client watch generations use `Counter.next` (BigInt-based, range-checked). Wire tests pin this
(`WireSpec`).

## 2a. Identifier vocabulary (aligned with the A seed, tools/engine/contract.md §5)

Node and conversation ids are bounded `[A-Za-z0-9._:-]{1,180}` identifiers. Seed conversations
look like `conv-oak-target`; legacy dashboard ids like `canvas:<uuid>` also match.
**UUIDs are not required** (no UUID on oak). Semantic validation may be added later by core
constructors [A]; the wire shapes do not change.

## 3. Frames (protocol 1, M1 subset)

Client → server (order matters: `hello` first; the client sends `watch` only **after**
`welcome`, never before authentication):

| type | fields | notes |
|---|---|---|
| `hello` | `v`, `clientId` (opaque string ≤128) | Server authenticates via the session cookie (§6), replies `welcome` or `refuse`. On every (re)connect the client sends `hello` + `lookupReceipt` for outstanding command ids — **never** a mutation replay. |
| `watch` | `v`, `subId` (≤64), `generation` (positive Long as string), `anchor` (node id or `null`), `before`/`after` (non-negative ints, row budget), `layout` (`"workspace-v1"`) | M1 window is the authorized workspace forest, bounded. A newer `generation` cancels superseded work. |
| `unwatch` | `v`, `subId`, `generation` | |
| `command` | `v`, `commandId` (≤128), `subId` (nullable), `intent` | `intent` is one of the closed message keys from `core/screen` (§5), e.g. `{"key":"claimConversation","conversationId":"conv-oak-target","observedRev":"7"}`. Command ids are unique per click **and across remounts/tabs** (`cmd-<base36 time>-<counter>`). Correlated by `commandId` independent of camera generation. **Never blindly retried**: on reconnect the client issues `lookupReceipt`, not a replay. Outstanding command ids (with the minimal intent needed to settle receipts) are persisted in the versioned UI state across HMR remounts. |
| `lookupReceipt` | `v`, `commandId` | Sent once per pending commandId after reconnect. Server returns the recorded `receipt` for that commandId (NOT a fresh `result`) or `receiptMissing`. |
| `applied` | `v`, `subId`, `generation`, `through` (string counter) | Acknowledge consumed bytes/batches. |

Server → client:

| type | fields | notes |
|---|---|---|
| `welcome` | `v`, `actor`, `workspaces` (array), `layoutVersion`, `protocol` (1), `sessionPolicy` (`"test-cookie"`) | |
| `refuse` | `v`, `reason` (closed code, §5) | e.g. `protocolMismatch`, `unauthenticated`, `forbiddenWorkspace`. |
| `opened` | `v`, `subId`, `generation`, `seq`, `total`, `watermark` (string), `nodes` (array of node records) | Bounded snapshot in ordered parts. `nodes` are ordered by the characterization rules (`ORDER BY born`, hidden nodes never sent). |
| `chunk` | `v`, `subId`, `generation`, `seq`, `total`, `watermark`, `nodes` | Continuation parts; client queues live patches until `ready`. |
| `ready` | `v`, `subId`, `generation`, `watermark` | Baseline complete. |
| `patch` | `v`, `subId`, `generation`, `base` (string), `next` (string), `through` (string), `operations` (array) | Operations (M1 subset): `{"op":"upsert","node":{...}}`, `{"op":"remove","nodeId":"..."}`, `{"op":"claim","nodeId":"...","owner":"<actor|null>","claimRev":"<n>"}`. `base`/`next`/`through` are projection counters of *this* subscription. |
| `result` | `v`, `commandId`, `conversationId`, `outcome` (closed code §5), `observed` (`{"owner": actor|null, "claimRev": "n"}`) | Outcome delivered even if the card left the view. |
| `history` | `v`, `commandId`, `rows` (`[{"t": number, "kind": string, "data": object}]`) | Answer to a `historyRequested` command; authorized independently of the visible window (M0 assumption 5). |
| `receipt` | `v`, `commandId`, `outcome`, `observed`, `inputHash` | Recorded outcome for `lookupReceipt`. A **historical receipt settles a pending command but never overwrites a newer badge**: the client applies it only if the receipt's `claimRev` is greater than the currently displayed revision for that conversation, or the conversation is not currently displayed. |
| `receiptMissing` | `v`, `commandId` | No recorded receipt; client surfaces "command not recorded", never auto-retries. |
| `reset` | `v`, `subId`, `generation`, `reason` (`staleBase`, `journalGap`, `accessRevoked`) | Client resubscribes with an advanced generation (`watch`); no mutation replay. |

### Node record (M1 subset of the snapshot shape)

`{"id": "<identifier>", "born": <number>, "state": "...", "parent": "<id>"?,
"conversation": "<identifier>"?, "assignment": "...", "badge": "...", "topLevelCanvas": true?,
"claim": {"owner": "<actor>" | null, "claimRev": "<n>"}?}`

**Claim observation rule:** an authorized conversation row always carries `claim` with its
revision, **including when it is free** (`owner: null`). Unauthorized/hidden rows carry no
`claim` key at all, and `Unavailable`/`Blocked`/`RevisionExhausted` results never identify an
owner — the client ignores their `observed` payload entirely.

## 4. Claim semantics (decision table is core-owned **[A]**; wire names below)

Outcomes on the wire: `claimed`, `released`, `unchanged`, `conflict`, `alreadyClaimed`,
`notOwner`, `unavailable`, `blocked`, `revisionExhausted`.
Claim lasts until explicit release (M0 assumption: enforcement covers DarkForest mutations only;
UI label is **"Claim in DarkForest"**, no direct-Canvas guarantee).

Client rules (browser-owned, tested in e2e):

1. A selection pins the **immutable observed revision** (`observedRev` captured when the card was
   selected, including for free conversations at their current revision). The pin survives
   HMR remount and reconnect (versioned UI state). Patches with a newer `claimRev` update the
   badge and show a "stale selection" hint but do **not** silently refresh the command's
   `observedRev`; only an explicit **Refresh selection** action or an explicit reselection
   recaptures it.
2. On `conflict`, show the current owner, keep the draft, require an explicit user action.
   **No blind retries, ever.**
3. On reconnect: `hello` + fresh `watch` (the client subscribes only after `welcome`), then
   `lookupReceipt` for every outstanding commandId.
4. Read access: a read-only teammate (`rae`, grant `Read`) receives authorized `watch`/history
   and sees claim owners; claim/plant controls are absent or disabled per `welcome` grants
   (vocabulary: `Read`, `Claim`, `Plant` — seed-aligned, no invented grants).

## 5. Closed message keys and refusal codes (`core/src/main/scala/screen`, owned by B)

Message keys (exhaustive translation to wire strings, compile-fail on missing case):

| Scala | wire key |
|---|---|
| `SearchChanged` | `searchChanged` |
| `WorkspaceFilterChanged` | `workspaceFilterChanged` |
| `FailedOnlyToggled` | `failedOnlyToggled` |
| `PlantRequested` | `plantRequested` |
| `ZoomChanged` | `zoomChanged` |
| `SelectNode` | `selectNode` |
| `RefreshSelection` | `refreshSelection` |
| `ClaimConversation` | `claimConversation` |
| `ReleaseClaim` | `releaseClaim` |
| `HistoryRequested` | `historyRequested` |

Refusal codes: `protocolMismatch`, `unauthenticated`, `forbiddenWorkspace`, `rateLimited`,
`badRequest`.

Layout is a closed DSL (`Screen = Toolbar + ForestView + Inspector`); the M1 declaration
`workspace-v1` is the honest M1 slice: Toolbar(no controls yet) + ForestView(Runs,
ClaimBadges) + Inspector(Summary, History, Claim, Release). Search/filters/zoom/Plant are
future milestones: the closed enums still carry every case, so adding a control to a layout
forces the Laminar and wire translations to grow a case — no placeholders, ever.
The server selects the layout by name at `welcome`; the browser resolves it through
`darkforest.screen.Screen.resolve` and renders controls/panes by exhaustive match.

## 6. Server follow-up interface (test-only individual sessions) — for the server worker

M0 assumption: production IdP unresolved; M1 uses synthetic individual sessions.

- `POST /dark-forest/test-session` (loopback/dev only, refuses production origins): JSON body
  `{"actor": "ana"|"ben"|"rae"}`. Server sets an HttpOnly cookie `df_session` with an
  opaque server-issued token bound to the synthetic actor, SameSite=Strict, path `/dark-forest/`.
- Grants (synthetic seed, tools/engine/contract.md §5): `ana`, `ben` → workspace `oak`,
  grants Read+Claim+Plant; `rae` → workspace `oak`, grant Read only. Nobody has grants in
  `maple`. Target conversation `conv-oak-target` is Failed, unowned, `claim_rev = 7`.
- WS upgrade at `/dark-forest/stream` reads `df_session`; unknown/absent → `refuse
  unauthenticated`. Origin header must equal the request origin.
- The server worker owns issuing/validating these cookies; B's client only relies on the cookie
  being sent same-origin and on `welcome.actor` reflecting it. **Never** put actor identity in
  client-supplied frames.

## 7. DOM selectors (stable for e2e/reload; keep in sync with `browser/`)

| Selector | Meaning |
|---|---|
| `#dark-forest-root` | mount point created by the HMR shim |
| `#forest` | forest region (matches legacy `tests/ui` convention) |
| `[data-node="<id>"]` | one card row, keyed by node id |
| `[data-selected="true"]` | the selected card |
| `[data-claim-rev]` | claim badge element; text content is the revision as decimal string |
| `[data-claim-owner]` | owner name element |
| `[data-action="claim"]` / `[data-action="release"]` | the explicit claim/release buttons ("Claim in DarkForest" label) |
| `[data-action="refresh-selection"]` | explicit observed-revision recapture |
| `[data-history-row]` | inspector history rows |
| `[data-connection="connected"\|"reconnecting"\|"disconnected"]` | connection status element |

## 8. Module boundaries and build integration **[A]**

Pinned by A's build contract (`tools/engine/contract.md`): sbt 1.10.7, JDK 21, Scala **3.3.6**,
sbt-scalajs 1.16.0, upickle **3.3.1**, munit **1.0.4**, laminar **17.1.0** (sjs1).
Shared cross sources live in `<module>/src/main/scala` (A's contract §1) — B's trees
(`core/src/main/scala/screen/`, `wire/src/`, `wire/src/test/scala/`) already follow it; no
`shared/` move is needed.

- `core` (JVM+JS): B owns `core/src/main/scala/screen/**` only (package `darkforest.screen`).
  A owns the domain (`darkforest.core`, `Decision`, `Ids`).
- `wire` (JVM+JS): B owns `wire/**` sources + tests; depends on `core` (screen keys) and uPickle.
- `browser` (JS): B owns `browser/**`. Depends on `wireJS` + Laminar, `ModuleKind.ESModule`.
  Vite HMR boundary: `browser/web/main.js` imports the bundled module and calls exported
  `mount`/`dispose` (plus the `version` shape marker; bumping it forces the reload fallback).
- Suggested sbt wiring for A (not created by B): crossProjects `core`, `wire`, `browser`,
  `server`; `wire/test` runs `WireSpec` (MUnit).

Known integration risks (report honestly, do not claim unrun tests):
1. Laminar container mount: the browser assumes `render(container, node)` returns a
   `() => Unit` cleanup used by `ForestApp.dispose`. Pin against laminar 17.1.0 at build time.
2. `ObservedClaim.observedRev` is a `Long`; values above 2^53 are lossless on the wire (string
   `Counter`) but the browser must compare `Counter` strings/BigInt, not the `Long` field.
3. Core domain IDs (A) may add constructor validation; wire's structural validators are the
   fallback until integration.

## 9. Progress log

- Phase 1: contract published. M0 characterization complete
  (`characterization/`, `docs/milestones/m0.md`).
- Phase 2: `core/src/main/scala/screen/` + `wire/` + `WireSpec` written.
- Phase 3: `browser/` written (Model, ProtocolClient, CardScene, ForestApp, UiState, Mounts,
  web HMR shim + stylesheet + dev shell). Selector table §7 frozen for e2e.
- Phase 4 (review corrections): fixed per coordinator review — seed-aligned ids/grants
  (ana/ben/rae, Read/Claim/Plant, `conv-oak-target`, no UUID requirement); hello-then-watch
  ordering; subscribe recorded at watch() so the first Opened is never rejected; resubscribe
  on Reset; unique command ids across clicks/remounts/tabs; pending ids + pinned observed
  revision persisted in versioned UI state; nullable-owner claim badge with revision always
  present on authorized rows (free included); Unauthorized observations never applied;
  no Laminar `split()` usage; explicit unmount on dispose; typed-array WebGL buffers with
  attrib pointer + divisor; on-demand (not permanent) animation frames; canvas sizing;
  layout-driven Laminar controls via exhaustive DSL match; M1-honest layout (no Plant/search
  placeholders); characterization runner fails on missing prerequisites, compares fresh
  captures against tracked fixtures by default, and keeps generated output out of the repo.
  All Scala sources remain uncompiled until A's build lands.
- Phase 5 (build slot, B): first real compile of every B-owned target on JDK 21 / Scala 3.3.6 /
  sbt 1.10.7. Fixed the reported wire errors (`Counter.toLong` is now an instance method used by
  `Protocol.fromMessageKey` and the codec; `ujson.Obj.from(fields)` replaces the nonexistent
  varargs `Obj(fields*)`; `HistoryRow` decode rewritten with explicit types) plus everything the
  first build exposed: `ujson.Value.render` needs explicit `()`; Scala 3 enums cannot mix
  parameterless and parameterized cases on one comma line; `dom.html.Div`/`dom.html.Canvas`
  (not `htmlDivElement`); Laminar 17.1.0 has no `id`/`hidden`/`aria-*` direct bindings —
  `idAttr`, `aria.hidden`, `aria.ariaAttr(name, StringAsIsCodec)` for data/aria attrs, no
  children-keying API (rows keyed by model id, `Seq[ChildNode.Base]` ascriptions for
  `children <--`); `js.timers.SetTimeoutHandle`; JS callbacks declared as `js.Function1` vals.
  Codec fixes from the first test run: `Counter.compare` normalized to -1/0/1 via BigInt;
  raw-text duplicate-key scanner before `ujson.read` (ujson silently keeps the last duplicate);
  empty `badge` accepted (free authorized rows carry revision, no badge text).
  HMR boundary corrected per coordinator review: `web/main.js` keeps a mutable `activeModule`,
  disposes every live mount with the OLD module, then assigns the NEW one before mounting —
  `mountAll()` never remounts the original module. Shim imports the real `./dist/main.js`
  emitted by `browser/fullLinkJS` (no Vite dependency in the serving path); `web/dist/` is
  gitignored via `browser/.gitignore`. Module shape check: bundle exports `mount`/`dispose`/
  `version`, `moduleVersion = 2` matches `MODULE_VERSION = 2` — no reload loop on first load.
  Command ids use `crypto.randomUUID()` (unique across same-time multi-tab clicks); saved
  pending commands and the exact pinned observed revision are restored on mount.
  Results (unfiltered, PG up via tools/engine/pg-lifecycle.sh, no skips/ignores anywhere):
  wireJVM 41/41, wireJS 41/41, coreJVM 13/13, coreJS 11/11, memory 13/13, postgres 12/12
  (PgStoreSpec against the isolated container); `browser/fullLinkJS` emits `web/dist/main.js`
  (version 2). browser has no test sources in M1.
  NOT B's, reported for their owners (sources untouched):
  - server (C) `Compile` fails, 48 errors, located: ServerApp.scala ×22 (91, 109, 111, 125,
    127, 151, 161, 184, 196, 209, 223, 233, 238, 241, 275, 311, 314, 317, 320, 323, 326,
    329), WsSession.scala ×6 (100, 177, 291, 355, 358, 361), SessionStore.scala ×5 (57, 58,
    73×2), ForestReads.scala ×4 (100, 109, 140, 161), PgIntegration.scala ×3 (32, 34, 53),
    AssetServer.scala ×2 (47, 65), JdbcPool.scala ×2 (29, 38), Main.scala ×2 (22, 43).
    Recurring causes seen: `ujson.Obj(...).render` without `()` (default-arg method), `console`
    not found (use `Console`), `purgeExpired`/`evictOldest` not defined in SessionStore,
    `timeoutTo` missing its `fallback` argument, Long/Int mismatches, `;` inside `IO(...)`
    application (SessionStore.scala:73 syntax).
  - laws (A) `Test/compile` fails, 5 errors: ConformanceLaws.scala:48 (List[(String, Prop)]
    vs (String, Prop)) and :62/:73/:85/:95 (no given `Prop` for `forAll`).
  - verification (A) `Test/compile` fails, 1 error: CoverageInventorySpec.scala:77
    (`assertEquals` overload resolves to String/String; Set argument rejected).

## 10. Dev & reload integration (B-owned: ./dev, tools/reload/) — added this cycle

### 10.1 Build coordination (request to A; nothing here requires a build.sbt change yet)
- **Serialization guard.** `./dev` and `tools/reload/run` both `exec 9<"$ROOT/project/build.properties"`
  and `flock -x -w 600 9` before any PG/build startup, held for the entire run (coordinator
  directive; `-x` chosen over the literal shared form so two holders actually serialize).
  The disposable reload copy has its own inode, so a nested reload can never deadlock against
  the checkout's lock. Any direct sbt by B after an explicit handoff uses
  `flock -w 600 "$PWD/project/build.properties" sbt ...`.
- **Single sbt session, no alias dependency.** `./dev`/the harness start ONE bounded
  `sbt export server/runtime:fullClasspath` (finishes first), then ONE long-lived sbt session
  whose stdin the coordinated watcher (tools/reload/lib/auto-reload.mjs) drives:
  `browser/fastLinkJS; server/compile` as ONE serialized command line, completion detected via
  the session's own `Total time:` log marker. No `~devWatch`, no sbt-revolver, no overlapping
  sbt processes — including the initial build.
- **Optional precise hook (request, not requirement).** If A wants a native watch instead:
  add to the root project `watchSources ++= (wire/src/** + core/src/** + server/src/** +
  browser/src/**).get` and `addCommandAlias("devWatch", ";browser/fastLinkJS;server/compile")`;
  the watcher would then simply not need to drive compiles itself. The current design works
  without it; sbt-revolver remains optional for restart convenience (the supervisor's scoped
  restart is already implemented).

### 10.2 Dev interface (./dev)
- Loopback only: server binds 127.0.0.1 (DF_PORT free-probed), Vite binds 127.0.0.1
  (strictPort). No public ports anywhere.
- **Vite boundary (coordinator review):** page + all JS are served BY Vite (root
  browser/web) for HMR; ONLY `/dark-forest/test-session`, `/dark-forest/login`,
  `/dark-forest/stream` (ws:true), `/dark-forest/live`, `/dark-forest/ready`,
  `/dark-forest/ingest` are proxied. A shell middleware serves the Vite index.html at
  `/dark-forest` and `/dark-forest/`, so the server-rendered login page's post-login
  redirect (`window.location.replace("/dark-forest/")`, LoginHtml.scala) lands INSIDE the
  HMR shell — no Vite bypass.
- **Hot-swap agent privacy (coordinator review):** the agent listens on a RUN-OWNED Unix
  domain socket (DF_AGENT_SOCKET, mode 600), never a TCP debug port; redefinition is
  restricted to the class directories declared for this run (DF_AGENT_ALLOWED_CLASSES —
  the runtime classpath's directory entries). REDEFINE takes only an FQCN; the agent
  searches its declared dirs and rejects anything outside them.
- **Automatic reload (not manual RPC):** on a real compile success the watcher diffs the
  class dirs and drives the agent itself — compatible body edits redefineClasses (sockets
  stay connected), STRUCTURAL/NOT_LOADED triggers a bounded child-JVM restart, failed
  compiles reload nothing (healthy app keeps running). Browser HMR mounts the new module
  through the web/main.js boundary; anchors, pinned observed revision and pending command
  ids are restored; reconnect re-authenticates (hello) and looks up outstanding receipts.
- Dev-visible attributes/counter (additive; D's frozen selectors §7 untouched):
  `[data-subscription]` on the connection element, `window.__dfMountCount` cumulative mount
  counter. The WebGL card now reflects observed lifecycle state + ownership (interleaved
  instance attributes), and Laminar rows/controls are cached by key so updates never
  re-create DOM or drop focus.

### 10.3 ./verify reload (tools/reload/run -> harness.mjs)
- Runs ONLY on a disposable /tmp copy: tar of the sources + build definitions the build
  actually needs (`build.sbt project browser wire core server memory postgres laws
  verification tools package.json`); node_modules + locked Vite symlinked from the
  checkout (read-only). EXCLUDED: `.git`, all `target/`, `dist/`, `node_modules`,
  `state/`, `.env`, `*.pem/key/sock`, `tools/engine/stainless-dist`,
  `verification/stainless`, `darkforest/`, `tests/`, `e2e/`, `characterization/`,
  `docs/` — plus a fail-closed post-copy assertion that state/.env/darkforest/tests are
  absent. Checkout sources are never edited for verification.
- **Wire-level truth, never server logs.** An init-script WebSocket wrapper (installed
  before the app's module scripts) counts opens/closes, Watch/command/lookupReceipt
  sends, and received Opened/Ready/Result/Receipt/Refuse frames (Receipt frames are
  recorded with their commandId), and can hold ONE incoming result frame in flight
  (delivered only if the socket is still open). It instruments ONLY the app's
  `/dark-forest/stream` socket — Vite's own HMR websocket is a different path and is
  returned native/untouched — so a tab's `opens − closes === 1` measures the app stream
  alone (c1/c7), never the HMR socket. The harness reads NO server logs and prints none.
  The page under test is the real user entry point: the Vite shell served at
  `/dark-forest/` — the post-login redirect target (§10.2), not a bare module URL.
- Checks c1–c9 (independent review corrections applied):
  - c1: one ACTIVE server stream + subscription per tab — each tab's live socket
    (opens−closes == 1) received the server's OWN Opened frame whose subId matches the
    client's `[data-subscription]`, plus ≥1 Watch sent and ≥1 Ready received; C's actual
    routes/statuses verified (test-session/login/ready/live/shell all 200).
  - c2: the QUOTED BUTTON LABEL (`"Claim in DarkForest",` — unique; the doc comment
    carries the same phrase followed by a colon) is replaced; the new label appears in
    BOTH tabs with zero navigations and mount-counter deltas; WS opens/closes/Watch
    tracked through the remount.
  - c3: selection anchor + EXACT pinned observed revision 7 survive the remount (both
    tabs; ben also selected before anyone won).
  - c4: ana's claim yields EXACT scoped revision `8` (`[data-node='conv-oak-target']
    [data-claim-rev]`) + owner ana (seen by ben too).
  - c5: ben (pinned at 7 BEFORE ana won) claims stale: conflict notice, his pin stays
    exactly 7, badge stays ana/8 (no regression).
  - c6: decision-method BODY edit hot-swapped automatically with sockets active — SAME
    WebSocket connections (opens/closes unchanged, no remount, subscriptions unchanged,
    pid unchanged); the new body is observable IN THE BROWSER: ben's >8-char command id
    draws a Refuse(badRequest) frame on the wire + socket close + bounded reconnect;
    ana's stream untouched. Healthy body then restored decisively (forced recompile +
    bounded restart) so c7's pre-restart command meets a healthy server.
  - c7: structural Scala 3 edit. `SyntheticClaimRequests` is an INDENTED object (its last
    `}` closes a `flatMap`, not the object), so the probe member is APPENDED at EOF with
    member-level (2-space) indentation — an indentation-based append, NOT an insert before
    the final brace (which would nest it inside the flatMap). Ben's claim is ISSUED BEFORE
    the restart with its result frame held in flight (ack loss via the wrapper's readyState
    guard); the child JVM restarts automatically. BOTH tabs are then wire-verified
    reconnected — a fresh `ready` frame (readyFrames delta), `live === 1`, and the DOM
    `[data-subscription]` equal to the last `opened` subId — before ANY assertion, so a
    stale pre-restart DOM node can never pass as a fresh stream and c8 starts from a
    settled subscription. The client sends EXACTLY ONE lookupReceipt for the outstanding
    id (one command send, zero replays); the settle is a `receipt` whose commandId IS the
    outstanding id, plus an outcome notice. Each tab's EXACT pinned revision is captured
    before the edit and re-asserted equal after (ana 7→7, ben 7→7 — not merely "some
    revision"); ana still owns at EXACT revision 8.
  - c8: failed compile — ready stays EXACTLY 200, the active subscription survives, ana
    stays connected/reconnecting, pid unchanged; recovery proven by behavior (ready 200,
    connected, claim enabled, 1 live stream) + a trivial recompile proving the watcher
    recovered (fail closed).
  - c9: REAL live WebGL resource counts from the renderer (`window.__dfGl`). The counters
    are WINDOW-SCOPED (`window.__dfGlCounters`) so they survive every HMR-loaded ES module —
    a per-module counter would reset on each remount and hide leaks. CardScene counts ACTUAL
    createBuffer/createProgram/createShader vs deleteBuffer/deleteProgram/deleteShader; linked
    shaders are disposed right after the link. Asserted on BOTH tabs: live exactly 2 buffers
    + 1 program, 0 live shaders, freed > 0 across the HMR generations (the prior scenes were
    really freed), and allocated−freed == 3 (net live). Plus PG container memory
    ≤512m (docker inspect), JVM `-Xmx512m` (/proc cmdline), exactly 2 browser contexts,
    software-GL args.
- Evidence: target/verification/reload/<run-id>/{evidence.jsonl,reload-events.jsonl,
  session.log,summary.json} (gitignored). Cleanup touches only run-owned resources via
  the validated pg lifecycle; SIGINT/SIGTERM handlers run the same cleanup. Coordinator
  acceptance run 20261223T011703--4048738: 9/9, 0 skipped; per tab 15 allocated / 12 freed,
  2 buffers + 1 program, 0 shaders; the c6 hot swap kept the same PID and a SEPARATE bounded
  restart then restored the healthy body; the c7 structural restart came after that restoration;
  one command send / one lookupReceipt / one matching receipt; owner ana/8 maintained.

### 10.4 Protocol-mismatch / fresh-cookie-login inspection (read-only server review)
- WS auth: upgrade completes first; a missing/invalid `df_session` cookie yields
  `Refuse(Unauthenticated)` then close. Sessions are PG-backed, so they survive a server
  JVM restart — reconnect after a structural restart re-authenticates with the same cookie
  (verified path in harness c7).
- B's client now FAILS CLOSED on fatal refusals (`ProtocolMismatch`, `Unauthenticated`,
  `ForbiddenWorkspace`): no blind reconnect loop; the notice points at /dark-forest/login
  (fresh cookie) or a bundle-consistent reload. `RateLimited`/`BadRequest` keep the bounded
  jittered-backoff reconnect. `Refuse` frames now also carry a user-visible notice.
- `SyntheticClaimRequests.validate` rejection surfaces as `Refuse(BadRequest)` + protocol-error
  close (WsSession.scala:218-222). The harness observes this AT THE WIRE (a Refuse frame on
  the instrumented socket + close + bounded reconnect) — it never reads or prints server logs.

### 10.5 Independent-review correction cycle (this turn; source-only, no builds run)
- `tools/reload/run`: harness.mjs existence check (`-f`) — it is invoked via `node`, the
  executable bit is not required.
- Copy include list corrected: memory/ + postgres/ ADDED (build aggregates them; server
  depends on postgres); docs/, e2e/, characterization/, darkforest/, tests/, stainless
  artifacts, .env/private files EXCLUDED (fail-closed post-copy assertion).
- c2 label anchor: the doc comment carries the same phrase (`"Claim in DarkForest":`), so
  the edit anchors on the comma-terminated string literal and asserts uniqueness.
- c6: server-log observable REMOVED (banned); replaced with wire-level refuse/close +
  reconnect evidence; healthy-body restore made decisive (forced recompile + bounded
  restart) instead of relying on zinc rewriting identical class files.
- c7: outstanding command is issued BEFORE the restart with the ack held in flight by the
  page-side wrapper (readyState-guarded delivery => deterministic ack loss); settling is
  proven by exactly one lookupReceipt + one receipt frame + zero command replays.
- c8: recovery assertions are behavior-based (no event-kind race) + watcher-recovery probe.
- c9: CardScene now publishes `window.__dfGl` real allocation/free counters (browser/).
- ESM hygiene: all require() calls go through createRequire (node builtins + CJS
  playwright); every .mjs passes `node --check`; `./dev` + `tools/reload/run` pass
  `bash -n`. No sbt/PG/dev-run executed this turn (slot held by C).
