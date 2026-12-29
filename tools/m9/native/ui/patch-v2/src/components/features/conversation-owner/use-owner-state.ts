/**
 * M9 native UI (v2, corrected) — owner-state refresh hook (React glue).
 *
 * Lane m9-native-ui, [DF-M9-LIVE-CREATE]. M9-only isolated build.
 * NEW file for the genuine Agent Canvas frontend source tree. Supersedes
 * the v1 draft socket-subscription hook, preserved under patch/ until
 * retired.
 *
 * Freshness model (fail closed):
 *  - Fetch on mount and on conversation-id change.
 *  - Re-fetch on tab foreground (visibilitychange). Exact seam precedent in
 *    genuine source: usePageVisibilityReconnect, wired in
 *    conversation-websocket-context.tsx ("usePageVisibilityReconnect({...})"
 *    near the sendMessage definition); the same signal invalidates M9
 *    freshness here via markUnavailable, then re-fetches.
 *  - RECONNECT SEAM (named, external provider needed): the websocket
 *    context exposes connectionState/reconnect but no owner-invalidation
 *    callback exists in v1.54.0 source. Until the coordinator/server lane
 *    provides one, any consumer that observes a socket reconnect (or any
 *    transport error) MUST call markUnavailable(conversationId) so gates
 *    fail closed until the next fresh fetch. Exported helper below.
 *
 * The authenticated GET provider is injected (see owner-state-client.ts);
 * on cloud backends the evidence-backed provider is callCloudProxy from
 * src/api/cloud/proxy.ts with authMode "bearer". Local backends have no
 * user-authenticated client in the source evidence — provider required.
 */
import React from "react";
import { useOptionalConversationId } from "#/hooks/use-conversation-id";
import { useConversationOwnerStore } from "./conversation-owner-store";
import { fetchDfM9OwnerState, type AuthenticatedGet } from "./owner-state-client";
import { effectiveOwnerMode } from "./owner-mode";

let provider: AuthenticatedGet | null = null;

/**
 * Seam for the coordinator/server lane: register the authenticated GET
 * provider once at app bootstrap. Until registered, every fetch fails
 * closed (no state, no actions).
 */
export function setDfM9OwnerFetchProvider(next: AuthenticatedGet | null): void {
  provider = next;
}

// Read-only consumer for the genuine native input and action buttons. The
// route owns the single refresh loop; individual controls must not poll.
export function useOwnerWritable(): boolean {
  const { conversationId } = useOptionalConversationId();
  return useConversationOwnerStore((state) => !!conversationId &&
    effectiveOwnerMode(state.mirrorsByConversation[conversationId]) === 'owner');
}

export function useOwnerState() {
  const { conversationId } = useOptionalConversationId();
  const entry = useConversationOwnerStore((state) =>
    conversationId ? state.mirrorsByConversation[conversationId] : undefined,
  );
  const markFetched = useConversationOwnerStore((state) => state.markFetched);
  const markUnavailable = useConversationOwnerStore(
    (state) => state.markUnavailable,
  );

  const sequence = React.useRef(0);
  const refresh = React.useCallback(async () => {
    if (!conversationId) return;
    sequence.current += 1;
    const ticket = sequence.current;
    markUnavailable(conversationId);
    const get = provider;
    if (!get) {
      // No authenticated provider: fail closed, do not fabricate state.
      markUnavailable(conversationId);
      return;
    }
    const state = await fetchDfM9OwnerState(get, conversationId);
    if (ticket === sequence.current && get === provider && navigator.onLine && document.visibilityState === 'visible') {
      markFetched(conversationId, state);
    }
  }, [conversationId, markFetched, markUnavailable]);

  React.useEffect(() => {
    if (!conversationId) return undefined;
    const invalidate = () => { sequence.current += 1; markUnavailable(conversationId); };
    const sync = () => {
      invalidate();
      if (navigator.onLine && document.visibilityState === 'visible') void refresh();
    };
    const events = ['df-m9-auth-change','df-m9-refresh','online','offline','pageshow'];
    events.forEach(name => window.addEventListener(name,sync));
    document.addEventListener('visibilitychange',sync);
    const poll = window.setInterval(sync,15000);
    sync();
    return () => {
      invalidate();
      window.clearInterval(poll);
      events.forEach(name => window.removeEventListener(name,sync));
      document.removeEventListener('visibilitychange', sync);
    };
  }, [conversationId, markUnavailable, refresh]);

  const mode = effectiveOwnerMode(entry);

  return {
    conversationId,
    entry,
    mode,
    revision: entry?.fresh ? (entry.state?.revision ?? null) : null,
    canSend: mode === "owner",
    canControlAgent: mode === "owner",
    refresh,
    /** External seam: call on observed socket reconnect/transport errors. */
    invalidateOnReconnect: () => {
      sequence.current += 1;
      if (conversationId) markUnavailable(conversationId);
    },
  };
}
