/**
 * M9 isolated-instance API reads (lane m9-native-ui).
 *
 * NEW file. The ONLY client-side surface for the isolated instance's
 * conversation/event reads, per tools/m9/bridge/df_native.py:
 *
 *   GET /api/conversations/{uuid}
 *   GET /api/conversations/{uuid}/events/search
 *
 * Rules (matching df_native.py's boundary):
 *  - Every request carries the per-request individual bearer token issued
 *    by the trusted session (setTokenIssuer) in the Authorization header.
 *  - credentials: "omit" — the boundary rejects cookie-bearing requests
 *    (only /api/df-m9/login-token is cookie-authenticated, and that call
 *    lives in isolated-client.tsx, not here).
 *  - GET only, exact path allowlist, cache no-store, redirect error.
 *  - Fail closed: no issuer, disallowed path, or non-OK response throws;
 *    nothing is fabricated or cached across freshness boundaries.
 *
 * Writes (send/pause/interrupt/run) and owner-state reads are NOT here:
 * they go through owner-actions.ts / use-owner-state.ts (per-request
 * bearer + X-DF-Claim-Rev / X-DF-Command-Id headers).
 */

const UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
const READ_PATH = new RegExp(
  `^/api/conversations/${UUID}(?:/events/search)?$`,
  "i",
);

type TokenIssuer = () => Promise<string>;

let issuer: TokenIssuer | null = null;

/** Register the trusted per-user token issuer (called once at bootstrap). */
export function setTokenIssuer(next: TokenIssuer | null): void {
  issuer = next;
}

export async function dfNativeGet(path: string): Promise<unknown> {
  if (!issuer || !READ_PATH.test(path)) {
    throw new Error("df-m9 read authority unavailable");
  }
  const token = await issuer();
  if (typeof token !== "string" || token.length === 0) {
    throw new Error("df-m9 read authority unavailable");
  }
  const response = await fetch(path, {
    method: "GET",
    credentials: "omit",
    cache: "no-store",
    redirect: "error",
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: "application/json",
    },
  });
  if (!response.ok) {
    throw new Error(`df-m9 read failed: ${response.status}`);
  }
  return response.json();
}

/** Real conversation resource (df_native.py read admission). */
export async function fetchConversation(
  conversationId: string,
): Promise<unknown> {
  return dfNativeGet(`/api/conversations/${conversationId}`);
}

/**
 * Real event data. Accepts the agent-server search shape
 * ({items, next_page_id}) or a bare array; returns an array either way.
 */
export async function searchEvents(
  conversationId: string,
): Promise<unknown[]> {
  const body = await dfNativeGet(
    `/api/conversations/${conversationId}/events/search`,
  );
  if (Array.isArray(body)) return body;
  if (body && typeof body === "object" && Array.isArray((body as { items?: unknown }).items)) {
    return (body as { items: unknown[] }).items;
  }
  throw new Error("df-m9 events response malformed");
}
