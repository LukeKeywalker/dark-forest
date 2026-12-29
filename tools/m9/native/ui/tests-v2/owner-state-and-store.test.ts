/**
 * M9 native UI v2 — synthetic tests for the fresh authenticated fetcher
 * and the owner mirror store. Lane m9-native-ui, [DF-M9-LIVE-CREATE].
 * Synthetic data only. PREPARED, NOT RUN.
 * Target placements:
 *   src/components/features/conversation-owner/owner-state-client.test.ts
 *   src/components/features/conversation-owner/conversation-owner-store.test.ts
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  dfM9OwnerPath,
  fetchDfM9OwnerState,
} from "./owner-state-client";
import { useConversationOwnerStore } from "./conversation-owner-store";
import { effectiveOwnerMode } from "./owner-mode";

const uuid = "11111111-2222-4333-8444-555555555555";
const validBody = {
  conversation_id: uuid,
  owner_id: "test-owner-a",
  revision: 4,
  mode: "owner",
};

describe("dfM9OwnerPath", () => {
  it("builds the bare-UUID path", () => {
    expect(dfM9OwnerPath(uuid)).toBe(`/api/df-m9/owner/${uuid}`);
  });
});

describe("fetchDfM9OwnerState (fail closed)", () => {
  it("fetches exactly once per fresh request and validates", async () => {
    const get = vi.fn().mockResolvedValue(validBody);
    const state = await fetchDfM9OwnerState(get, uuid);
    expect(get).toHaveBeenCalledTimes(1);
    expect(get).toHaveBeenCalledWith(`/api/df-m9/owner/${uuid}`);
    expect(state?.revision).toBe(4);
  });

  it("returns null on transport error (no retry, no fabricate)", async () => {
    const get = vi.fn().mockRejectedValue(new Error("network"));
    const state = await fetchDfM9OwnerState(get, uuid);
    expect(state).toBeNull();
    expect(get).toHaveBeenCalledTimes(1); // no delayed retry replay
  });

  it("returns null on conversation-id mismatch", async () => {
    const get = vi.fn().mockResolvedValue({ ...validBody, conversation_id: "x" });
    expect(await fetchDfM9OwnerState(get, uuid)).toBeNull();
  });

  it("never calls the provider for non-UUID ids", async () => {
    const get = vi.fn();
    expect(await fetchDfM9OwnerState(get, "task-abc")).toBeNull();
    expect(get).not.toHaveBeenCalled();
  });
});

describe("owner mirror store", () => {
  beforeEach(() => {
    useConversationOwnerStore.getState().reset();
  });

  it("markFetched makes the mirror fresh and actionable", () => {
    useConversationOwnerStore
      .getState()
      .markFetched(uuid, {
        conversationId: uuid,
        ownerId: "test-owner-a",
        revision: 2,
        mode: "owner",
      });
    const entry =
      useConversationOwnerStore.getState().mirrorsByConversation[uuid];
    expect(effectiveOwnerMode(entry)).toBe("owner");
  });

  it("markFetched(null) fails closed (not fresh)", () => {
    useConversationOwnerStore.getState().markFetched(uuid, null);
    const entry =
      useConversationOwnerStore.getState().mirrorsByConversation[uuid];
    expect(entry.fresh).toBe(false);
    expect(effectiveOwnerMode(entry)).toBeNull();
  });

  it("markUnavailable (reconnect) fails closed even with a prior state", () => {
    const s = useConversationOwnerStore.getState();
    s.markFetched(uuid, {
      conversationId: uuid,
      ownerId: "test-owner-a",
      revision: 9,
      mode: "owner",
    });
    s.markUnavailable(uuid);
    const entry =
      useConversationOwnerStore.getState().mirrorsByConversation[uuid];
    expect(entry.fresh).toBe(false);
    // State retained for display only; gating denies.
    expect(entry.state?.revision).toBe(9);
    expect(effectiveOwnerMode(entry)).toBeNull();
  });

  it("recordDroppedStaleCommand only counts, never re-pins revision", () => {
    const s = useConversationOwnerStore.getState();
    s.markFetched(uuid, {
      conversationId: uuid,
      ownerId: "test-owner-a",
      revision: 5,
      mode: "owner",
    });
    s.recordDroppedStaleCommand(uuid);
    const entry =
      useConversationOwnerStore.getState().mirrorsByConversation[uuid];
    expect(entry.droppedStaleCommands).toBe(1);
    expect(entry.state?.revision).toBe(5);
  });

  it("isolates conversations", () => {
    const other = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    const s = useConversationOwnerStore.getState();
    s.markFetched(uuid, {
      conversationId: uuid,
      ownerId: "test-owner-a",
      revision: 1,
      mode: "owner",
    });
    s.markFetched(other, {
      conversationId: other,
      ownerId: null,
      revision: 0,
      mode: "free",
    });
    s.markUnavailable(uuid);
    const mirrors =
      useConversationOwnerStore.getState().mirrorsByConversation;
    expect(mirrors[uuid].fresh).toBe(false);
    expect(mirrors[other].fresh).toBe(true);
  });
});
