/**
 * M9 native UI (v2, corrected) — owner-state mirror store (zustand).
 *
 * Lane m9-native-ui, [DF-M9-LIVE-CREATE]. M9-only isolated build.
 * NEW file for the genuine Agent Canvas frontend source tree. Supersedes
 * the v1 draft store, preserved under patch/ until retired.
 *
 * Rules:
 *  - The ONLY writer of state/revision is a successful fresh
 *    GET /api/df-m9/owner/{uuid} result (markFetched).
 *  - markUnavailable (called on reconnect/visibility-loss seams) clears
 *    freshness so every gate fails closed until the next fresh fetch.
 *  - There are no local claim mutations of any kind: release/reclaim are
 *    DarkForest actions (see owner-mode.ts guidance).
 *  - Stale commands are counted and dropped; they never re-pin a revision.
 */
import { create } from "zustand";
import type { DfM9OwnerState, OwnerMirrorEntry } from "./owner-mode";

interface ConversationOwnerStoreState {
  mirrorsByConversation: Record<string, OwnerMirrorEntry>;

  /** Record a fresh fetch result (state or null on validation failure). */
  markFetched: (conversationId: string, state: DfM9OwnerState | null) => void;
  /** Fail closed: drop freshness for this conversation (reconnect, etc.). */
  markUnavailable: (conversationId: string) => void;
  /** Count a dropped stale command (telemetry only; no state change). */
  recordDroppedStaleCommand: (conversationId: string) => void;
  reset: () => void;
}

const emptyEntry = (): OwnerMirrorEntry => ({
  state: null,
  fresh: false,
  droppedStaleCommands: 0,
});

export const useConversationOwnerStore =
  create<ConversationOwnerStoreState>((set) => ({
    mirrorsByConversation: {},

    markFetched: (conversationId, state) =>
      set((s) => {
        const previous = s.mirrorsByConversation[conversationId] ?? emptyEntry();
        return {
          mirrorsByConversation: {
            ...s.mirrorsByConversation,
            [conversationId]: {
              state,
              // A fetched result (even null-from-validation) is only "fresh"
              // when it parsed; a failed validation must fail closed too.
              fresh: state !== null,
              droppedStaleCommands: previous.droppedStaleCommands,
            },
          },
        };
      }),

    markUnavailable: (conversationId) =>
      set((s) => {
        const previous = s.mirrorsByConversation[conversationId] ?? emptyEntry();
        return {
          mirrorsByConversation: {
            ...s.mirrorsByConversation,
            [conversationId]: {
              ...previous,
              fresh: false,
            },
          },
        };
      }),

    recordDroppedStaleCommand: (conversationId) =>
      set((s) => {
        const previous = s.mirrorsByConversation[conversationId] ?? emptyEntry();
        return {
          mirrorsByConversation: {
            ...s.mirrorsByConversation,
            [conversationId]: {
              ...previous,
              droppedStaleCommands: previous.droppedStaleCommands + 1,
            },
          },
        };
      }),

    reset: () => set({ mirrorsByConversation: {} }),
  }));
