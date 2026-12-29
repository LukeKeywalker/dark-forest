/**
 * M9 live session bootstrap — trusted per-user owner-state session for the
 * isolated two-user test instance. Lane m9-native-ui (live/). NEW file.
 *
 * This module contains NO credentials, tokens, or user data. The isolated
 * harness injects a per-user token issuer at runtime; owner-actions.ts then
 * issues a short-lived individual-scope credential for EACH request over
 * HTTPS same-origin, with no fallback, cookies on API calls, or persistence.
 *
 * Wiring (done by owner-actions.setIndividualLogin):
 *  - authenticated GET provider for /api/df-m9/owner/{uuid}
 *  - store reset + `df-m9-auth-change` event (consumed by use-owner-state.ts)
 *
 * Release/reclaim remain DarkForest actions (see owner-mode.ts guidance);
 * this module deliberately offers no claim/fake-claim control.
 */
import { setIndividualLogin } from "./owner-actions";

/** Harness-supplied issuer: must resolve a short-lived per-user token. */
export type OwnerTokenIssuer = () => Promise<string>;

let started = false;

/**
 * Start the isolated-instance owner session. Fail closed on any invalid
 * issuer or empty token. Calling start again replaces the issuer and
 * resets the mirror (owner-actions bumps its generation guard).
 */
export function startOwnerSession(issue: OwnerTokenIssuer): void {
  if (typeof issue !== "function") {
    throw new Error("owner session requires a token issuer function");
  }
  setIndividualLogin(async () => {
    const token = await issue();
    if (typeof token !== "string" || token.length === 0) {
      throw new Error("owner session issuer returned an empty token");
    }
    return token;
  });
  started = true;
}

/**
 * Fail-closed teardown: clears the issuer, which resets the owner mirror
 * and removes the authenticated fetch provider. After this, every gate
 * denies and every command refuses until a new session starts.
 */
export function stopOwnerSession(): void {
  setIndividualLogin(null);
  started = false;
}

export function isOwnerSessionStarted(): boolean {
  return started;
}
