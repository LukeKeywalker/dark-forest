/**
 * M9 native UI (v2, corrected) — owner-gated command transport.
 *
 * Lane m9-native-ui, [DF-M9-LIVE-CREATE]. M9-only isolated build.
 * NEW file for the genuine Agent Canvas frontend source tree.
 *
 * Requirements implemented here:
 *  - Owner-gated commands go ONLY over the injected authenticated HTTP
 *    provider, carrying headers:
 *      X-DF-Claim-Rev:   revision from the FRESH owner fetch
 *      X-DF-Command-Id:  unique command id (server no-replay/dedup key)
 *  - Unsupported transports are REFUSED. Per source evidence the genuine
 *    Canvas transports are not individually authenticated/guarded yet:
 *      * the SDK session WebSocket /sockets/session/{id} via
 *        conversationContext.sendMessage (conversation-websocket-context.tsx)
 *      * SDK ConversationClient session-api-key calls
 *        (conversation-mutation-utils.ts, agent-server-conversation-service.api.ts)
 *    Neither may carry M9 owner-gated commands.
 *  - Single attempt. No delayed retry replay: on failure the caller must
 *    re-fetch owner state; the command is not resubmitted automatically.
 *  - No new pin on stale command: a command whose claimRev is stale is
 *    dropped and counted; the mirror revision is only ever updated by a
 *    fresh GET response.
 */
import {
  isStaleCommand,
  isBareUuid,
  stampCommand,
  type DfM9CommandStamp,
  type OwnerMirrorEntry,
} from "./owner-mode";

export const DF_CLAIM_REV_HEADER = "X-DF-Claim-Rev";
export const DF_COMMAND_ID_HEADER = "X-DF-Command-Id";

export interface DfM9CommandRequest {
  conversationId: string;
  /** Command path on the M9 protected command surface (server lane). */
  path: string;
  body: unknown;
}

export interface DfM9CommandOutcome {
  submitted: boolean;
  status?: number;
  /** True when refused before submission (fail closed / stale / transport). */
  refused?: boolean;
  reason?:
    | "owner-state-unavailable"
    | "stale-command"
    | "unsupported-transport"
    | "submit-failed";
}

/**
 * The one supported transport shape: an authenticated POST provider that
 * applies real user authentication per call. Any other shape (including
 * the SDK WebSocket/session-key clients) is refused by assertion.
 */
export interface AuthenticatedCommandTransport {
  post: (
    path: string,
    body: unknown,
    headers: Record<string, string>,
  ) => Promise<{ status: number }>;
}

export function assertSupportedTransport(
  transport: unknown,
): asserts transport is AuthenticatedCommandTransport {
  if (
    typeof transport !== "object" ||
    transport === null ||
    typeof (transport as AuthenticatedCommandTransport).post !== "function"
  ) {
    throw new Error(
      "M9 owner-gated commands require the authenticated command transport; " +
        "the SDK WebSocket/session-key transports are not supported.",
    );
  }
}

/**
 * Submits one owner-gated command. `getEntry` must read the CURRENT mirror
 * (fresh flag included). Fails closed when state is unavailable; drops
 * stale commands without retry; performs exactly one submission attempt.
 */
export async function submitOwnerGatedCommand(options: {
  transport: AuthenticatedCommandTransport;
  getEntry: () => OwnerMirrorEntry | undefined;
  request: DfM9CommandRequest;
}): Promise<DfM9CommandOutcome> {
  const { transport, getEntry, request } = options;
  assertSupportedTransport(transport);

  if (!isBareUuid(request.conversationId) || !["events", "pause", "interrupt", "run"].some(
    op => request.path === `/api/conversations/${request.conversationId}/${op}`,
  )) return { submitted: false, refused: true, reason: "unsupported-transport" };
  const entry = getEntry();
  if (!entry?.fresh || entry.state?.mode !== "owner" ||
      !Number.isSafeInteger(entry.state.revision) || entry.state.revision < 1 ||
      !entry.state.ownerId) {
    return { submitted: false, refused: true, reason: "owner-state-unavailable" };
  }

  const command: DfM9CommandStamp = stampCommand(
    request.conversationId,
    entry.state.revision,
  );
  if (isStaleCommand(command, getEntry())) {
    // Cannot normally happen immediately after a fresh fetch; if it does,
    // drop — never re-pin, never replay.
    return { submitted: false, refused: true, reason: "stale-command" };
  }

  try {
    const { status } = await transport.post(request.path, request.body, {
      [DF_CLAIM_REV_HEADER]: String(command.claimRev),
      [DF_COMMAND_ID_HEADER]: command.commandId,
    });
    return { submitted: true, status };
  } catch {
    // Single attempt only: no delayed retry replay. The caller refreshes
    // owner state via a fresh GET before any future command.
    return { submitted: false, refused: true, reason: "submit-failed" };
  }
}
