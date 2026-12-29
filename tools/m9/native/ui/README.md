# M9 native UI lane — genuine Canvas frontend patch (isolated)

Lane: `m9-native-ui` under `[DF-M9-LIVE-CREATE]`.
Scope owned: `tools/m9/native/ui/` only. No installed, live, published, or
other-lane files were touched. Everything here is static source material,
synthetic tests, and documentation. Nothing was built, run, linked, or
deployed; no git commands were invoked.

---

## v2 CORRECTION (current; read this first)

Coordinator correction applied: this lane is now strictly static read/edit
only — no scripts, checks, diff/patch runs, copying, execution, or
verification of any kind. (The v1 pass did run an extraction and a patch
`--dry-run` before the correction; those outputs are preserved as drafts.)

**Active artifacts (v2, M9-only isolated build):**

- `patch-v2/m9-native-ui-v2.patch.md` — corrected anchored exact-source
  edits (hand-authored text; coordinator gates applicability).
- `patch-v2/src/components/features/conversation-owner/` — 5 new modules.
- `tests-v2/` — 3 synthetic vitest suites (prepared, NOT run).

**v2 design changes mandated by the correction:**

- NO permissive unmirrored fallback. Missing, malformed, unavailable, or
  non-fresh owner state grants zero actions (fail closed), including right
  after a reconnect (`markUnavailable` seam).
- Owner state comes ONLY from fresh authenticated
  `GET /api/df-m9/owner/{bare UUID}` returning
  `{conversation_id, owner_id: string|null, revision: nonneg int,
  mode: "owner"|"reader"|"free"}`. The v1 fictional durable socket frame
  (`conversation_owner`) and its adapter/subscription hooks are superseded.
- Commands carry `X-DF-Claim-Rev` and `X-DF-Command-Id` on the injected
  authenticated HTTP provider only. SDK WebSocket (`/sockets/session/{id}`)
  and session-key `ConversationClient` transports are explicitly refused —
  they are not individually authenticated/guarded yet (evidence:
  `conversation-websocket-context.tsx` sendMessage/sendEvent paths,
  `conversation-mutation-utils.ts` pause/resume/interrupt paths).
- Single attempt per command: no delayed retry replay; stale commands are
  dropped and counted, never re-pin a revision (revision updates only from
  fresh GET responses).
- Release/reclaim are DarkForest actions; the UI shows
  `DF_M9_RELEASE_RECLAIM_GUIDANCE` instead of any local/fake claim control.

**Superseded drafts (preserved until coordinator retires duplicates):**
`patch/m9-native-ui.patch`, `patch/base/`, `patch/modified/`,
`patch/src/...` (v1 modules incl. socket-frame adapter), `tests/` (v1),
`verified-src/` + `extract-verified-src.sh` (extraction outputs; retained
as the line-anchor reference for v2 edits — v2 did NOT re-run extraction).

---

## What was traced (evidence)

Genuine Agent Canvas frontend = npm package `@openhands/agent-canvas` v1.54.0.

- Installed (LIVE — read-only, never edited):
  `~/Projects/openhands/.local/runtime` is a symlink to
  `~/Projects/openhands/.local/releases/canvas-1.54.0-20261213/.local/runtime`,
  so the live package resolves to
  `.../canvas-1.54.0-20261213/.local/runtime/npm/node_modules/@openhands/agent-canvas`.
- Manifest evidence: package `package.json` (`@openhands/agent-canvas@1.54.0`,
  repo `github.com/OpenHands/OpenHands`); runtime manifest
  `~/Projects/openhands/requirements/package.json`
  (`abacus-openhands-runtime@1.54.0` depending on `@openhands/agent-canvas@1.54.0`).
- The package ships **no `src/` tree**; the genuine TS/TSX sources exist only
  inside `dist/**/*.js.map` (`sourcesContent`, e.g.
  `dist/routes/conversation.js.map` -> `../../src/routes/conversation.tsx`).
  1,223 genuine files were extracted statically into `verified-src/`
  (1,180 app `src/**` + 43 `@openhands/typescript-client` SDK files) by
  `extract-verified-src.sh` (jq reads only; installed copy untouched).
- `build/assets/*.js` chunks (including `abacus-client-*` chunks) have **no
  source maps** — packaged-only assets, not genuine source. They were used
  only to confirm route strings (e.g. `/shared/conversations`) exist in the
  shipped bundle.
- Separated from: DarkForest dashboard (`agent-dashboard/agent_forest`,
  Python — untouched), wrapper scripts (`~/Projects/openhands/scripts/*`),
  and `~/Projects/agent-forest` (dashboard repo — untouched).

Key UI facts traced (all from extracted genuine source):

- Routing: `src/routes/conversation.tsx` mounts `ConversationView` ->
  `EventHandler` + `WebSocketProviderWrapper`; on cloud, an owner-lookup miss
  probes shared conversations and redirects to the read-only view at
  `/shared/conversations/:id` (that view lives outside this public package —
  see blockers).
- Reconnect/stale: `src/contexts/conversation-websocket-context.tsx` +
  `src/utils/session-seq-cursor.ts` already implement durable seq-ordered
  replay, gap handling, stale-snapshot dropping, page-visibility reconnect,
  and held messages while a cloud sandbox has no runtime URL.
- Send chokepoint: `src/hooks/use-send-message.ts` (used by chat-interface
  and by agent-state change events via `generateAgentStateChangeEvent`).
- Agent controls: `conversation-name-with-status.tsx` pause/resume via
  `useUnifiedPauseConversation` / `useUnifiedResumeConversation`; stop buttons
  threaded through `agent-status.tsx` / `chat-stop-button.tsx`.
- Existing sharing model: cloud `public` flag + `/api/shared-conversations`
  (`src/api/cloud/shared-conversation-service.api.ts`, SDK `shared-client.js`).

## Deliverables

- `verified-src/` — extracted genuine source (read-only reference).
- `extract-verified-src.sh` — reproducible static extraction.
- `patch/m9-native-ui.patch` — reviewable unified patch:
  - New: `src/components/features/conversation-owner/{owner-mode.ts,
    conversation-owner-store.ts, owner-event-adapter.ts,
    use-owner-frame-subscription.ts, owner-gated-send.ts}`
  - Modified: `src/wrapper/event-handler.tsx` (mount owner-frame
    subscription), `src/hooks/use-send-message.ts` (owner-only sends,
    `blockedByOwner` result), `src/components/features/conversation/
    conversation-name-with-status.tsx` (owner-only pause/resume).
  - Behavior: per-conversation owner/revision mirror; server frames are the
    only mutation path; stale/delayed frames and commands are dropped and
    counted; teammate view is read-only; release/reclaim are explicit local
    intents confirmed only by a newer server revision. When no claim is
    mirrored (local backends today), behavior is unchanged.
- `tests/` — synthetic vitest tests (prepared, NOT run): owner-mode pure
  logic, store release/reclaim + stale dropping, frame-adapter validation.
  Synthetic owner ids only (`test-owner-a/b`); no real data.

## Proposed checks for the coordinator

1. Apply `patch/m9-native-ui.patch` to an upstream OpenHands monorepo
   checkout containing `agent-canvas/src` (NOT the installed release), run
   typecheck + `npm run test` in the shared build queue.
2. Run `tools/m9/native/ui/tests/*.test.ts` after placement per the file
   headers.
3. Confirm the server frame contract below with the server lane before
   integration; the client is inert until such frames arrive.

## Interface contract (SUPERSEDED by v2 — kept for history)

> v1 proposed a durable `conversation_owner` socket frame. Per the
correction this is withdrawn. The live contract is the fresh authenticated
`GET /api/df-m9/owner/{bare UUID}` + header-stamped protected HTTP commands
described in `patch-v2/m9-native-ui-v2.patch.md`.

## Blockers / limitations

1. **No genuine upstream source checkout exists locally.** The patch targets
   source reconstructed from shipped source maps of v1.54.0. It is
   reviewable and line-accurate against that reconstruction, but upstream
   drift cannot be ruled out until the coordinator confirms a verified
   non-live source tree.
2. **Server contract does not exist yet** (`conversation_owner` frames,
   revision enforcement). Client ships inert: no mirrored claim => existing
   behavior.
3. The `/shared/conversations/:id` read-only view is not part of this public
   package (only navigation to it is); teammate read-only rendering beyond
   gating send/controls would need the enterprise/cloud app source, which is
   not available here.
4. Keyboard/direct actions: the patch gates the shared send chokepoint
   (covers Enter/Cmd+Enter composer paths) and the pause/resume controls;
   other stop-button call sites (conversation panel rows, cards) were not
   patched in this pass — listed for the coordinator as follow-up surface.
5. Tests are prepared but deliberately unexecuted (no build/run in this
   lane).

## Risks

- Source-map reconstruction may differ from upstream formatting; the patch
  applies with fuzz if needed but should be re-verified against the
  coordinator's confirmed tree.
- `owner-gated-send.ts` hold-queue is intentionally minimal (single held
  message per flush); production hardening should integrate with the
  existing `heldMessagesRef` path in the websocket context instead.
- Nothing here is deployed; M8 behaviors (camera centering, distinct nodes
  at minimum zoom, `0a4c499` on `scala-rewrite`) are untouched — this lane
  made zero changes outside `tools/m9/native/ui/`.
