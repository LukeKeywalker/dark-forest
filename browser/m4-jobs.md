# DarkForest M4 contract — jobs surface: management, my-claims, explanation

**Owner: M4-K1 worker. Status: STATIC delivery (no build/sbt/test run this
round; every claim is source-level). Built on the LIVE M4-B4 seam:
`M4CapabilitiesVar`, the reserved `onExplain` history seam, `m4Sel.pins`,
`ProtocolClient` M4 routing (`sendM4` + `m4FrameHandler`), the M1 claim path
and the M2/M3 purge paths. Synthetic only; no real data, no real external
actions, no credentials anywhere.**

Scope owned by this task:

- `browser/src/main/scala/darkforest/browser/M4Jobs.scala` (NEW: driver —
  socket sends, ONE bounded poll timer, scoped purge axes);
- `browser/src/main/scala/darkforest/browser/M4JobsPanel.scala` (NEW: the
  guarded Laminar surface + the closed review/target types);
- `browser/src/main/scala/darkforest/browser/{ForestApp,Model}.scala`
  (ADDITIVE wiring only — every prior path/selector/behavior preserved);
- `core/src/main/scala/screen/m4/M4JobsScreen.scala` (NEW: the CLOSED
  screen eDSL vocabulary + client display bounds) and
  `core/src/test/scala/screen/m4/M4JobsScreenSpec.scala` (NEW, written —
  NOT run in this static slot; both platforms);
- `browser/web/style.css` (M4 jobs section ONLY, appended);
- this document.

`Main.scala` and `UiState.scala` are UNCHANGED (no new persisted keys — see
§7). M1 `browser/contract.md` §7, M2 `browser/m2-contract.md` §10, M3
`browser/m3-contract.md` and M4-B4 `browser/m4-controls.md` are FROZEN;
everything here is ADDITIVE. The frozen M4-controls announcement kinds
(`filters`/`selection`/`selection-hidden`/`marquee`/`palette`/`focus`) keep
their own notice area; the jobs surface announces through a SEPARATE
role=status area (`.m4-jobs-notice [data-notice]`).

Sources of truth (REUSED, never copied): `wire/m4-contract.md` + the live
`darkforest.wire.{M4Protocol,M4Codec}` family; `server/m4-contract.md`
(M4Session guard stack, purge axes, synthetic worker); core
`darkforest.core.{Management, MyClaimState, ManageOutcome, ManageJobState}`
and `darkforest.core.management.{ExplanationState, ExplanationRefusal}`.

---

## 1. Transport and lifecycle (single socket, unchanged)

- Everything rides the ONE existing WebSocket: `ProtocolClient.sendM4`
  (same OPEN-only gate + 64 KiB cap) and the `m4FrameHandler` installed by
  `ForestApp` (B4). The handler now consumes the family: `m4.capabilities`
  refreshes the guard state and the driver; every other `m4.*` frame goes to
  `M4Jobs.handleFrame`. An undecodable `m4.*` frame stays a transport-level
  `Refused("badRequest")` (unchanged).
- **Capabilities** (`manageEnabled`/`manageGranted`/`explainEnabled`) are
  purely informational; the server re-checks every guard per command. The
  client uses them ONLY to hide/show surfaces (a false manage axis hides the
  manage sections; a false `explainEnabled` hides the explain section AND
  the history Explain button — unconfigured is HIDDEN, never a disabled
  placeholder).
- **Disconnect is LOOKUP ONLY.** On socket loss/refusal/reconnecting the
  poll timer stops and the loading flag folds; tracked command ids SURVIVE.
  On the next `m4.capabilities` announcement after a loss the driver issues
  bounded `m4.manageStatus` / `m4.explainStatus` lookups for every tracked
  unsettled command — never a mutation resend, no lease, no scheduler.
- **Polling**: ONE `setInterval` timer (2000 ms,
  `M4JobsScreen.StatusPollMillis`) exists ONLY while a tracked command is
  non-terminal AND below its per-command poll cap
  (`M4JobsScreen.MaxStatusPolls` = 45). Every tick sends bounded status
  lookups; after the cap the client stops polling and shows the last known
  state honestly. No auto mutation replay exists anywhere.

## 2. Management — guarded archive/delete of selected TOP-LEVEL pinned roots

Flow (all explicit; nothing is ever submitted by a hover, a patch or a
reconnect):

1. **Selection** provides the candidate set: `m4Sel.pins` (primary first,
   ≤32) — each pin carries the canonical conversation id and the ACTUAL
   DISPLAYED claim revision captured ONCE (never reinterpreted; the pure
   machine owns this).
2. **Eligibility** (`ForestApp.manageTargetsFrom`): a pin is a management
   target iff it has a canonical conversation + a parseable captured
   revision, its row is **TOP-LEVEL** (depth 0 — the same selectable-root
   rule as the marquee), and the CURRENT actor owns it (live row facts
   first; a bounded 64-entry side table of (depth, owner) captured at pin
   time covers rows that scrolled offscreen — the facts never carry a
   revision, so the pin's captured rev is never reinterpreted). Non-eligible
   pins produce honest exclusion notes (`[data-indicator="manage-excluded"]`),
   never silent drops.
3. **Review** (`[data-action="manage-review-archive"]` /
   `[data-action="manage-review-delete"]`): opens the EXPLICIT confirmation
   list — every target id + its EXACT displayed claim revision
   (`[data-manage-target][data-conversation-id][data-observed-rev]`).
   **Confirm** submits ONE explicit `m4.manage` command (fresh commandId,
   captured revisions ride exactly). **Cancel** closes it. The review
   closes on selection change, scope loss, manage-axis loss, submit and
   cancel.
4. **Results** (`[data-m4-job]` records, bounded to
   `M4JobsScreen.MaxJobsShown` = 8, at most
   `M4JobsScreen.MaxActiveJobs` = 3 simultaneously outstanding): per-target
   rows carry the CLOSED outcome vocabulary + the outcome's revision + the
   per-target re-authorised job state
   (`queued`/`dispatched`/`uncertain`/`applied`/`cancelled`), plus the
   `replayed` receipt marker. Closed `m4.refused` codes render as refusals
   (no extra data, ever).
5. **Conflict ⇒ explicit re-review** (`[data-action="manage-rereview"]`):
   a `conflict` outcome carries the FRESH revision — the client NEVER
   retries silently. The Re-review control re-captures the CURRENT
   displayed revision for the conflict targets that are still selected and
   owned (an explicit re-pin), opens a FRESH review, and confirming submits
   a NEW command (new commandId). A corrected attempt is ALWAYS a new
   explicit command; there is no retry channel.

Guards (client side, defense in depth — the server re-checks everything per
command): manage sections render ONLY while `manageEnabled &&
manageGranted` — the section carries `hidden` while denied AND the review
controls (review buttons, exclusion notes, review list) are ABSENT from the
DOM entirely (a denied actor never sees a hidden placeholder control; E2E
asserts `document.querySelector("[data-action='manage-review-archive']")
=== null`); submit refuses when the manage axis is unavailable, when
more than 3 batches are outstanding, or when targets are empty/duplicate/
unparseable (bounded to the wire batch bound 32).

## 3. My claims — self-only keyset pages on the READ axis

- `[data-action="my-claims"]` loads the first page (`m4.myClaims`, limit
  `M4JobsScreen.ClaimPageLimit` = 50, opaque echoed correlation);
  `[data-action="my-claims-more"]` pages forward with cursor = the LAST
  delivered conversation id (keyset, never an offset);
  `[data-action="my-claims-prev"]` steps back through the BOUNDED received
  page stack (`M4JobsScreen.MaxClaimsPages` = 8 — keyset pages are never
  re-requested backwards). Rows: `[data-m4-claim][data-conversation-id]
  [data-workspace][data-claim-rev][data-claim-state]` — active + archived
  ONLY (no deleted disclosures, no hidden live entries, no other actors, no
  history — the page is self-only by construction and the server enforces
  it).
- **Archived owner Release**: `[data-action="claim-release"]` (ARCHIVED
  rows ONLY) submits an explicit pinned Release through the EXISTING M1
  claim path (`ClientFrame.Command` + `WireIntent.ReleaseClaim`, via
  `Model.submitClaimForConversation` — additive, selection-free) with the
  SAME receipt tracking: `Model.pending`, `ServerFrame.Result`/`Receipt`
  settle, reconnect `lookupReceipt`, and the bounded pending map. The
  button folds while its receipt is out (`releasePending` signal). No
  hidden history fetch, no delete disclosure — the claim family owns all
  disclosure rules.
- The claims section rides the READ axis: it is independent of the manage
  switch/grant (a Manage-axis loss keeps my-claims; a full-scope loss
  clears it — §5).

## 4. Explanation — explicit, configured-only, bounded

- The B4 history seam is LIVE: the `button.history-explain[data-action=
  "explain"]` on an approved diagnostic row (wire kind `tool error`, or
  `outcome` whose data state is the closed `failed` label) with an opaque
  string `eventSeq` AND a resolved canonical conversation id NOW ALSO
  requires `explainEnabled` (unconfigured = the button is HIDDEN). One
  click = ONE explicit `m4.explain` for `(conversationId, nodeId, eventSeq)`
  — never an automatic external call; a new explicit request replaces the
  single tracked record (the abandoned command's late answer is dropped).
- The explanation section (`[data-region="explain"]`, hidden unless
  `explainEnabled`) shows the bounded SAFE status / refusal / report:
  `[data-m4-explain-status]` text, `[data-explain-report="summary"]`,
  capped warnings (`[data-explain-warning]`, ≤
  `M4JobsScreen.MaxWarningsShown` = 32) and evidence
  (`[data-explain-evidence][data-event-seq]`, ≤
  `M4JobsScreen.MaxEvidenceShown` = 16) — plain escaped text children only
  (Laminar escaping; never innerHTML, never a raw JSON dump, never raw
  producer ids), per-item display cap
  (`M4JobsScreen.MaxReportItemChars` = 2048). Closed `refused`/`unavailable`
  outcomes render as closed text; a generic `unavailable` carries NOTHING
  else, ever.
- While the job is `pending`/`dispatched` the bounded poll looks up
  `m4.explainStatus`; terminal states stop it.

## 5. Scoped purge matrix (no stale/late resurfacing, ever)

| trigger | axis purged | kept |
|---|---|---|
| M2 purge / access revoked (`onM2Purged`, M1-path `Reset(accessRevoked)`) | FULL scope: jobs, claims, explanation, review, captured facts | nothing M4 |
| Manage-axis loss (capabilities `manageGranted=false`; purged inside `setCapabilities` — no separate axis-purge frame exists) | manage + explain (jobs, review, explanation record) | my-claims (Read axis), caps |
| Actor change (`welcome` with a different actor) | FULL scope (no prior id/job/claim leaks across a re-auth) | caps (re-announced) |
| Selection change (plain select, toggle, marquee, collapse) | the selection-bound explanation record + open review | submitted jobs (command-bound), claims (owner-bound), pins |
| Socket loss / refusal / reconnecting | poll timer + loading flag ONLY; tracked ids survive for the reconnect LOOKUP | everything tracked |
| Stale/late frame (untracked commandId / correlation) | DROPPED at the driver (never applied, never re-added) | — |

Pins themselves (conversation + displayed revision) are NEVER purged by the
jobs surface — they live in the pure selection machine and survive patches,
eviction and offscreen rows exactly as B4 pinned; a stale pin surfaces as
the server's `conflict` decision and is re-reviewed EXPLICITLY (§2.5).

## 6. Bounded timers and bounds (all client-side; server bounds win)

- ONE poll timer (`StatusPollMillis` 2000 ms), only while non-terminal,
  capped at `MaxStatusPolls` (45) per command; stopped on settle/refusal/
  purge/connection loss/dispose. No other timers exist on this surface.
- Bounds: ≤3 outstanding batches, ≤8 shown job records, ≤8 received claim
  pages (50 rows each), ≤32 manage targets per batch (wire bound), ≤64
  captured fact ids, report rendering caps §4. All from the closed
  `M4JobsScreen`; the wire/core bounds (32 targets, 100 claims page, report
  ceilings) are never exceeded by the client.

## 7. Persistence

NONE beyond what already exists. Jobs, claim pages, explanation records and
the open review are IN-MEMORY ONLY (no private persistence, no new UiState
keys — `UiState`/`Main` untouched). The pins and the M1 pending-receipt ids
already persisted by B4/M1 keep their exact semantics; an HMR remount
restores pins (UiState v5 `multi`) and the M1 pending lookups as before —
the jobs surface simply starts empty on the new mount.

## 8. Selectors (E2E handoff API — additive; everything else is frozen)

Region: `[data-region="m4-jobs"]` (hidden off the progressive surface),
sections `[data-region="manage"|"jobs"|"claims"|"explain"]` (all four under
the `[data-region="m4-jobs"]` region). The MANAGE controls
(`manage-review-archive`/`manage-review-delete`, `manage-excluded`,
`m4-manage-review`, `manage-confirm`, `manage-cancel`) exist in the DOM ONLY
while the manage axis is available — a denied actor's DOM contains NONE of
them (absent, not merely hidden).

- manage: `[data-action="manage-review-archive"]`,
  `[data-action="manage-review-delete"]`, `[data-indicator="manage-excluded"]`,
  review `[data-region="m4-manage-review"]`, targets
  `[data-manage-target][data-conversation-id][data-observed-rev]`,
  `[data-action="manage-confirm"]`, `[data-action="manage-cancel"]`;
- jobs: `[data-m4-job][data-command-id][data-manage-action][data-replayed]`,
  `[data-indicator="m4-jobs-status"]`, targets
  `[data-m4-job-target][data-conversation-id][data-observed-rev]
  [data-outcome][data-revision][data-job-state]`,
  `[data-action="manage-rereview"]`;
- claims: `[data-action="my-claims"]`, `[data-action="my-claims-more"]`,
  `[data-action="my-claims-prev"]`, `[data-indicator="m4-claims-status"]`,
  rows `[data-m4-claim][data-conversation-id][data-workspace]
  [data-claim-rev][data-claim-state]`, release
  `[data-action="claim-release"]`;
- explain: `[data-indicator="m4-explain-status"]`,
  `[data-explain-report="summary"]`, `[data-explain-warning]`,
  `[data-explain-evidence][data-event-seq]` (+ the frozen B4
  `button.history-explain[data-action="explain"][data-event-seq]
  [data-conversation-id]`, now gated on `explainEnabled`);
- announcements: `.m4-jobs-notice [data-notice]` with the closed kinds
  `manage`/`jobs`/`claims`/`explain` (`M4JobsScreen.Notice`).

The `data-m4-capabilities` probe (`manage=<e>/<g> explain=<e>`) is unchanged
from B4. All M1/M2/M3 selectors are untouched.

## 9. Tests (written — NOT run in this static slot)

`core/src/test/scala/screen/m4/M4JobsScreenSpec.scala` (munit, coreJVM +
coreJS shared sources): closed section/notice vocabularies round-trip and
are distinct; job/claim-stack bounds positive and small; claim page limit
inside the wire 1..100 bound; poll and report-rendering bounds bounded. No
test name contains a gate word; no conditional/environment-dependent test.
Browser behaviour (driver transitions, purge matrix, polling bounds) is
covered by the later E2E task (later grant) — the driver is a thin side over
the frozen wire/core vocabularies and the closed `M4JobsScreen` bounds.

## 10. Relay items (NOT owned this round — coordinator to route)

1. **Build/test slot**: `coreJVM/test`, `coreJS/test`, `browser/compile` have
   NOT been run for the K1 STATIC delivery (source-level verification only).
   SUPERSEDED by M4-K3: the promoted browser sources, `M4JobsScreenSpec`
   (coreJVM + coreJS) and `server/compile` (next-worker diagnostic) run
   through the bounded slot helper (`tools/engine/m4-slot.sh K3-rN --no-pg`);
   evidence under `target/verification/m4-K3-*/`.
2. **E2E**: the §8 selector inventory is the handoff API; the managed
   archive/delete + archived-release + explain flows need the granted E2E
   harness (`docs/dark-forest-e2e.md` cases `legacy`/`claim-lifetime`
   intersect management).
3. **Server-side caps recheck**: the client's 3-outstanding-batch bound is a
   convenience guard; the server's `MaxInFlightCommands` (4) remains the
   enforcement (server/m4-contract.md §3).
4. **No changes** to `Main.scala`, `UiState.scala`, `ProtocolClient.scala`,
   the M4-controls closed vocabulary, the frozen M1–M3 selectors or any
   other worker's files were needed or made.
