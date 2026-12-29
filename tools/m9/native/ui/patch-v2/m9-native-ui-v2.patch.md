# M9 native UI v2 patch — corrected, M9-only isolated build

Lane m9-native-ui, [DF-M9-LIVE-CREATE]. Static text artifact only.
No patch/diff/build/verification commands were run to produce this file
(per coordinator correction); the v1 drafts under `patch/` and
`verified-src/` are preserved untouched until the coordinator retires
them. Applicability gating is the coordinator's.

Format: anchored exact-source edits against the genuine Agent Canvas
v1.54.0 source (source-map reconstruction in `verified-src/`). Each edit
quotes the EXACT original block (with line anchors) and its replacement,
so it can be applied mechanically or converted to a unified diff by the
coordinator's tooling. New files are listed with their full contents in
`patch-v2/src/...` on disk.

## New files (full contents in patch-v2/src/components/features/conversation-owner/)

- `owner-mode.ts` — modes `owner|reader|free`, strict response parsing,
  fail-closed gating, command stamping (`claimRev` + `commandId`),
  stale-drop (no re-pin), DarkForest release/reclaim guidance.
- `owner-state-client.ts` — fresh authenticated `GET /api/df-m9/owner/{bare UUID}`
  fetcher; fail closed on any error/mismatch; injected provider only.
- `conversation-owner-store.ts` — zustand mirror; only fresh fetch results
  write state/revision; `markUnavailable` fails closed on reconnect.
- `owner-command-transport.ts` — `X-DF-Claim-Rev` / `X-DF-Command-Id`
  headers on the authenticated command provider; refuses SDK
  WebSocket/session-key transports; single attempt, no retry replay.
- `use-owner-state.ts` — React glue: fetch on mount/id change and on tab
  foreground; named reconnect seam; provider registration seam.

## Edit 1 — src/wrapper/event-handler.tsx (whole file, 12 lines)

ORIGINAL (lines 1-12):

```tsx
import React from "react";
import { useHandleWSEvents } from "../hooks/use-handle-ws-events";
import { useHandleRuntimeActive } from "../hooks/use-handle-runtime-active";

export function EventHandler({ children }: React.PropsWithChildren) {
  useHandleWSEvents();
  useHandleRuntimeActive();

  return children;
}
```

REPLACEMENT:

```tsx
import React from "react";
import { useHandleWSEvents } from "../hooks/use-handle-ws-events";
import { useHandleRuntimeActive } from "../hooks/use-handle-runtime-active";
// M9 native UI (v2): keep the df-m9 owner mirror fresh for this route.
import { useOwnerState } from "#/components/features/conversation-owner/use-owner-state";

export function EventHandler({ children }: React.PropsWithChildren) {
  useHandleWSEvents();
  useHandleRuntimeActive();
  // Fetches owner state on mount/id change and on tab foreground. Gates
  // fail closed until a fresh authenticated fetch succeeds.
  useOwnerState();

  return children;
}
```

## Edit 2 — src/hooks/use-send-message.ts

### 2a. Lines 1-8

ORIGINAL:

```ts
import { useCallback } from "react";
import { useConversationWebSocket } from "#/contexts/conversation-websocket-context";
import { useOptionalConversationId } from "#/hooks/use-conversation-id";
import { MessageContent } from "#/api/conversation-service/agent-server-conversation-service.types";

interface SendResult {
  queued: boolean; // true if message was queued for later delivery
}
```

REPLACEMENT:

```ts
import { useCallback } from "react";
import { useConversationWebSocket } from "#/contexts/conversation-websocket-context";
import { useOptionalConversationId } from "#/hooks/use-conversation-id";
import { MessageContent } from "#/api/conversation-service/agent-server-conversation-service.types";
// M9 native UI (v2): fail-closed owner gating. No permissive unmirrored
// fallback; owner-gated sends must use the authenticated command provider
// (owner-command-transport.ts), never the SDK WebSocket transport.
import { useConversationOwnerStore } from "#/components/features/conversation-owner/conversation-owner-store";
import { effectiveOwnerMode } from "#/components/features/conversation-owner/owner-mode";

interface SendResult {
  queued: boolean; // true if message was queued for later delivery
  // M9 native UI (v2): refusal reasons, all fail-closed.
  blockedByOwner?: boolean;
  refusedTransport?: boolean;
  ownerStateUnavailable?: boolean;
}
```

### 2b. Insert after line 20 (`const conversationContext = useConversationWebSocket();`)

```ts

  // M9 native UI (v2): current owner mirror for the route's conversation.
  // undefined / not-fresh / null-state all mean NO actions (fail closed).
  const ownerEntry = useConversationOwnerStore((state) =>
    conversationId ? state.mirrorsByConversation[conversationId] : undefined,
  );
  const ownerMode = effectiveOwnerMode(ownerEntry);
```

### 2c. Lines 22-24

ORIGINAL:

```ts
  const send = useCallback(
    async (event: Record<string, unknown>): Promise<SendResult> => {
      if (conversationContext) {
```

REPLACEMENT:

```ts
  const send = useCallback(
    async (event: Record<string, unknown>): Promise<SendResult> => {
      // M9 native UI (v2): fail closed when owner state is missing, stale,
      // or not fresh (including right after a reconnect).
      if (ownerMode === null) {
        return {
          queued: false,
          blockedByOwner: true,
          ownerStateUnavailable: true,
        };
      }
      // M9 native UI (v2): the SDK session WebSocket (/sockets/session/{id})
      // and session-key ConversationClient paths are not individually
      // authenticated/guarded yet — refuse them for owner-gated sends.
      // Wiring the authenticated command provider is the named seam
      // (owner-command-transport.ts + setDfM9OwnerFetchProvider).
      void conversationContext;
      return { queued: false, refusedTransport: true };
      // eslint-disable-next-line no-unreachable
      if (conversationContext) {
```

NOTE: the remainder of the original function body (lines 25-62) is kept
verbatim but becomes unreachable under M9 gating; the coordinator may
prefer deleting it or routing it behind a future authenticated provider.
The unreachable tail is intentionally preserved so the original transport
code stays reviewable in place.

### 2d. Line 64

ORIGINAL:

```ts
    [conversationContext, conversationId],
```

REPLACEMENT:

```ts
    [conversationContext, conversationId, ownerMode, ownerEntry],
```

## Edit 3 — src/components/features/conversation/conversation-name-with-status.tsx

### 3a. Insert after line 26 (`import { I18nKey } from "#/i18n/declaration";`)

```ts
// M9 native UI (v2): fail-closed owner gating for direct agent controls.
import { useConversationOwnerStore } from "#/components/features/conversation-owner/conversation-owner-store";
```

### 3b. Insert after line 39 (`const { providers } = useUserProviders();`)

```ts
  // M9 native UI (v2): agent controls (pause/resume) only while a FRESH
  // authenticated owner fetch says mode === "owner". Missing/stale state
  // fails closed. Pause/resume transports (conversation-mutation-utils.ts:
  // session-key ConversationClient / cloud sandbox APIs) are not yet
  // header-guarded; see seams in README before enabling M9 commands.
  const ownerEntry = useConversationOwnerStore((state) =>
    conversationId ? state.mirrorsByConversation[conversationId] : undefined,
  );
  const agentControlAllowed =
    ownerEntry !== undefined &&
    ownerEntry.fresh &&
    ownerEntry.state?.mode === "owner";
```

### 3c. Lines 73-89

ORIGINAL:

```tsx
  const handleStopServer = (event: React.MouseEvent<HTMLButtonElement>) => {
    event.preventDefault();
    event.stopPropagation();
    if (conversationId) {
      pauseConversation({ conversationId });
    }
    closeMenu();
  };

  const handleStartServer = (event: React.MouseEvent<HTMLButtonElement>) => {
    event.preventDefault();
    event.stopPropagation();
    if (conversationId) {
      resumeConversation({ conversationId, providers });
    }
    closeMenu();
  };
```

REPLACEMENT:

```tsx
  const handleStopServer = (event: React.MouseEvent<HTMLButtonElement>) => {
    event.preventDefault();
    event.stopPropagation();
    // M9 native UI (v2): fail closed — no fresh owner state, no control.
    if (conversationId && agentControlAllowed) {
      pauseConversation({ conversationId });
    }
    closeMenu();
  };

  const handleStartServer = (event: React.MouseEvent<HTMLButtonElement>) => {
    event.preventDefault();
    event.stopPropagation();
    // M9 native UI (v2): fail closed — no fresh owner state, no control.
    if (conversationId && agentControlAllowed) {
      resumeConversation({ conversationId, providers });
    }
    closeMenu();
  };
```

## Explicit release/reclaim pointer (product rule)

This UI never creates, mutates, or fakes ownership claims. Release and
reclaim are DarkForest actions; `owner-mode.ts` exports
`DF_M9_RELEASE_RECLAIM_GUIDANCE` for the UI to surface to non-owner
viewers instead of any local claim control.

## Named seams requiring external providers (blockers)

1. Authenticated GET provider for `/api/df-m9/owner/{uuid}`:
   `setDfM9OwnerFetchProvider` in `use-owner-state.ts`. Cloud evidence-backed
   implementation: `callCloudProxy` (`src/api/cloud/proxy.ts`, bearer).
   Local backend: no user-authenticated client exists in v1.54.0 source —
   provider must come from the server/coordinator lane.
2. Authenticated command POST provider (sends, agent controls) with
   `X-DF-Claim-Rev` / `X-DF-Command-Id`: `AuthenticatedCommandTransport`
   in `owner-command-transport.ts`. Existing genuine transports
   (session WebSocket, session-key `ConversationClient`, cloud sandbox
   pause/resume) are refused until they carry per-command auth.
3. Reconnect invalidation: no owner-invalidation callback exists in the
   websocket context; consumers must call `markUnavailable(conversationId)`
   (or `useOwnerState().invalidateOnReconnect`) on observed reconnects.
   Seam precedent: `usePageVisibilityReconnect` wiring in
   `src/contexts/conversation-websocket-context.tsx`.
