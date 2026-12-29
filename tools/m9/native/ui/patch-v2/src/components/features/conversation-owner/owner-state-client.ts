/**
 * M9 native UI (v2, corrected) — fresh authenticated owner-state fetcher.
 *
 * Lane m9-native-ui, [DF-M9-LIVE-CREATE]. M9-only isolated build.
 * NEW file for the genuine Agent Canvas frontend source tree. Supersedes
 * the v1 draft socket-frame adapter, preserved under patch/ until retired.
 *
 * Contract: GET /api/df-m9/owner/{bare UUID} on a FRESH authenticated
 * request. The caller injects the authenticated transport (see seams in
 * README): on cloud backends the evidence-backed seam is callCloudProxy
 * (src/api/cloud/proxy.ts, bearer authMode); for local backends no
 * user-authenticated client exists in the v1.54.0 source evidence, so the
 * provider must be supplied by the server/coordinator lane. This module
 * never invents an auth channel and never caches a response as "fresh"
 * across a reconnect (the store marks freshness; see use-owner-state.ts).
 */
import {
  isBareUuid,
  parseDfM9OwnerResponse,
  type DfM9OwnerState,
} from "./owner-mode";

/** Path builder for the df-m9 owner endpoint (bare UUID, no prefix). */
export function dfM9OwnerPath(conversationId: string): string {
  return `/api/df-m9/owner/${conversationId}`;
}

/**
 * Minimal shape of the authenticated GET this module needs. Implementations
 * must perform real authentication on every call (bearer/session per the
 * injected provider); anonymous or session-key-only transports are not
 * acceptable and must not be wired here.
 */
export type AuthenticatedGet = (path: string) => Promise<unknown>;

/**
 * Fetches and validates owner state. Returns null on ANY problem — bad id,
 * transport error, malformed body, conversation-id mismatch — so callers
 * fail closed. Never throws, never fabricates a state.
 */
export async function fetchDfM9OwnerState(
  get: AuthenticatedGet,
  conversationId: string,
): Promise<DfM9OwnerState | null> {
  if (!isBareUuid(conversationId)) {
    // Task ids, launch ids, and anything else non-UUID are out of scope.
    return null;
  }
  try {
    const raw = await get(dfM9OwnerPath(conversationId));
    return parseDfM9OwnerResponse(raw, conversationId);
  } catch {
    return null;
  }
}
