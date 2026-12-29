/**
 * M9 native UI (v2, corrected) — per-conversation owner core. PURE logic.
 *
 * Lane m9-native-ui, [DF-M9-LIVE-CREATE]. M9-only isolated build.
 * NEW file for the genuine Agent Canvas frontend source tree
 * (@openhands/agent-canvas v1.54.0 source-map reconstruction). Supersedes
 * the v1 draft of the same name, which is preserved under patch/ until the
 * coordinator retires duplicates.
 *
 * Contract (server authority, per coordinator correction):
 *   - Owner state is obtained ONLY from fresh authenticated
 *     GET /api/df-m9/owner/{bare UUID} responses of shape:
 *       { conversation_id: <bare UUID>,
 *         owner_id: string | null,
 *         revision: nonnegative integer,
 *         mode: "owner" | "reader" | "free" }
 *     There is NO durable socket event and no fictional claim channel.
 *   - Fail closed: missing, malformed, unavailable, or non-fresh state
 *     grants NO actions. There is no permissive unmirrored fallback.
 *   - Release/reclaim are NOT performed here. They are DarkForest actions;
 *     this client must never fabricate or mutate claims locally.
 */

/** Owner modes exactly as the df-m9 endpoint defines them. */
export type DfM9OwnerMode = "owner" | "reader" | "free";

/** Validated owner state for one conversation (bare UUID id). */
export interface DfM9OwnerState {
  conversationId: string;
  ownerId: string | null;
  revision: number;
  mode: DfM9OwnerMode;
}

/** A fresh-mirror entry as stored by the owner store. */
export interface OwnerMirrorEntry {
  state: DfM9OwnerState | null;
  /** True only while the last fetch is considered current (see store). */
  fresh: boolean;
  droppedStaleCommands: number;
}

const BARE_UUID =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

const MODES: readonly DfM9OwnerMode[] = ["owner", "reader", "free"];

export function isBareUuid(value: string): boolean {
  return BARE_UUID.test(value);
}

/**
 * Strictly validates a df-m9 owner response. Anything malformed — wrong
 * conversation id, negative/non-integer revision, unknown mode, missing or
 * non-string owner_id — yields null (fail closed; never fabricate state).
 */
export function parseDfM9OwnerResponse(
  raw: unknown,
  expectedConversationId: string,
): DfM9OwnerState | null {
  if (typeof raw !== "object" || raw === null) return null;
  const body = raw as Record<string, unknown>;
  if (!isBareUuid(expectedConversationId) || body.conversation_id !== expectedConversationId) return null;
  if (
    body.owner_id !== null &&
    (typeof body.owner_id !== "string" || body.owner_id.length === 0)
  ) {
    return null;
  }
  if (
    typeof body.revision !== "number" ||
    !Number.isSafeInteger(body.revision) ||
    body.revision < 0
  ) {
    return null;
  }
  if (!MODES.includes(body.mode as DfM9OwnerMode)) return null;
  if ((body.mode === "free") !== (body.owner_id === null)) return null;
  if (body.owner_id !== null && body.revision === 0) return null;
  return {
    conversationId: expectedConversationId,
    ownerId: body.owner_id as string | null,
    revision: body.revision,
    mode: body.mode as DfM9OwnerMode,
  };
}

/**
 * The only gating view of a mirror entry. Returns null — i.e. NO actions —
 * unless the entry is fresh and carries a parsed state. A stale or missing
 * entry (including right after a reconnect) is fail-closed.
 */
export function effectiveOwnerMode(
  entry: OwnerMirrorEntry | undefined,
): DfM9OwnerMode | null {
  if (!entry || !entry.fresh || entry.state === null) return null;
  return entry.state.mode;
}

/** Owner-only send. Fail closed on null/unavailable state. */
export function canSend(mode: DfM9OwnerMode | null): boolean {
  return mode === "owner";
}

/** Owner-only agent controls (pause/resume/stop). Fail closed on null. */
export function canControlAgent(mode: DfM9OwnerMode | null): boolean {
  return mode === "owner";
}

/** Command identity for protected HTTP commands. */
export interface DfM9CommandStamp {
  conversationId: string;
  /** Revision from the FRESH fetch this command was built under. */
  claimRev: number;
  /** Unique command id (X-DF-Command-Id); server dedup/no-replay key. */
  commandId: string;
}

export function newCommandId(): string {
  // Browser/Node crypto RNG; callers in restricted environments must inject
  // their own id generator rather than reuse ids (no-replay requirement).
  return globalThis.crypto.randomUUID();
}

export function stampCommand(
  conversationId: string,
  claimRev: number,
  commandId = newCommandId(),
): DfM9CommandStamp {
  return { conversationId, claimRev, commandId };
}

/**
 * A command is stale when built under a revision below the current fresh
 * revision, for another conversation, or when no fresh state exists.
 * Stale commands are DROPPED. They are never retried after the fact and
 * never "re-pin" anything: the local revision is only ever updated from a
 * fresh GET response, never from a command outcome.
 */
export function isStaleCommand(
  command: DfM9CommandStamp,
  entry: OwnerMirrorEntry | undefined,
): boolean {
  const mode = effectiveOwnerMode(entry);
  if (mode === null) return true; // fail closed
  if (command.conversationId !== entry!.state!.conversationId) return true;
  return mode !== "owner" || command.claimRev !== entry!.state!.revision;
}

/**
 * Explicit pointer for ownership changes. Release/reclaim happen in
 * DarkForest; the Canvas client shows this guidance instead of offering
 * any local claim/fake-claim control.
 */
export const DF_M9_RELEASE_RECLAIM_GUIDANCE =
  "Ownership release and reclaim are managed in DarkForest. " +
  "This view cannot create or change ownership claims.";

export function ownerActionGuidance(
  mode: DfM9OwnerMode | null,
): string | null {
  // Only non-owner viewers need the pointer; owners have nothing to release
  // here either (reclaim is still a DarkForest action).
  return mode === "owner" ? null : DF_M9_RELEASE_RECLAIM_GUIDANCE;
}
