/**
 * M9 native UI v2 — synthetic tests for owner-mode pure logic.
 * Lane m9-native-ui, [DF-M9-LIVE-CREATE]. Synthetic data only
 * (owner ids are opaque test tokens). PREPARED, NOT RUN — no execution
 * in this lane; the coordinator runs tests in the shared build queue.
 * Target placement after patch application:
 *   src/components/features/conversation-owner/owner-mode.test.ts
 */
import { describe, expect, it } from "vitest";
import {
  DF_M9_RELEASE_RECLAIM_GUIDANCE,
  canControlAgent,
  canSend,
  effectiveOwnerMode,
  isBareUuid,
  isStaleCommand,
  ownerActionGuidance,
  parseDfM9OwnerResponse,
  stampCommand,
  type OwnerMirrorEntry,
} from "./owner-mode";

const uuid = "11111111-2222-4333-8444-555555555555";

const entry = (
  overrides: Partial<OwnerMirrorEntry> & { mode?: string },
): OwnerMirrorEntry => ({
  state: {
    conversationId: uuid,
    ownerId: "test-owner-a",
    revision: 3,
    mode: "owner",
  },
  fresh: true,
  droppedStaleCommands: 0,
  ...overrides,
});

describe("isBareUuid", () => {
  it("accepts bare UUIDs and rejects everything else", () => {
    expect(isBareUuid(uuid)).toBe(true);
    expect(isBareUuid("task-abc")).toBe(false);
    expect(isBareUuid("not-a-uuid")).toBe(false);
    expect(isBareUuid("")).toBe(false);
  });
});

describe("parseDfM9OwnerResponse (strict, fail closed)", () => {
  const valid = {
    conversation_id: uuid,
    owner_id: "test-owner-a",
    revision: 7,
    mode: "owner",
  };

  it("parses a valid response", () => {
    expect(parseDfM9OwnerResponse(valid, uuid)).toEqual({
      conversationId: uuid,
      ownerId: "test-owner-a",
      revision: 7,
      mode: "owner",
    });
  });

  it.each([
    ["conversation mismatch", { ...valid, conversation_id: "other" }],
    ["negative revision", { ...valid, revision: -1 }],
    ["fractional revision", { ...valid, revision: 1.5 }],
    ["string revision", { ...valid, revision: "7" }],
    ["unknown mode", { ...valid, mode: "admin" }],
    ["v1 mode naming", { ...valid, mode: "teammate-readonly" }],
    ["missing owner_id", { conversation_id: uuid, revision: 1, mode: "free" }],
    ["numeric owner_id", { ...valid, owner_id: 42 }],
    ["null body", null],
    ["array body", []],
  ])("rejects %s", (_name, body) => {
    expect(parseDfM9OwnerResponse(body, uuid)).toBeNull();
  });

  it("accepts owner_id null with free mode", () => {
    const parsed = parseDfM9OwnerResponse(
      { conversation_id: uuid, owner_id: null, revision: 0, mode: "free" },
      uuid,
    );
    expect(parsed?.mode).toBe("free");
    expect(parsed?.ownerId).toBeNull();
  });

  it("accepts reader mode", () => {
    const parsed = parseDfM9OwnerResponse(
      { ...valid, mode: "reader", owner_id: "test-owner-b" },
      uuid,
    );
    expect(parsed?.mode).toBe("reader");
  });
});

describe("fail-closed gating", () => {
  it("denies everything without an entry", () => {
    expect(effectiveOwnerMode(undefined)).toBeNull();
    expect(canSend(effectiveOwnerMode(undefined))).toBe(false);
    expect(canControlAgent(effectiveOwnerMode(undefined))).toBe(false);
  });

  it("denies everything when the entry is not fresh (reconnect)", () => {
    const stale = entry({ fresh: false });
    expect(effectiveOwnerMode(stale)).toBeNull();
    expect(canSend(effectiveOwnerMode(stale))).toBe(false);
  });

  it("denies everything when state failed validation (null state)", () => {
    const nullState = entry({ state: null, fresh: false });
    expect(canSend(effectiveOwnerMode(nullState))).toBe(false);
  });

  it("only mode owner grants send/control", () => {
    expect(canSend(effectiveOwnerMode(entry({}))) ).toBe(true);
    const reader = entry({
      state: { conversationId: uuid, ownerId: "test-owner-b", revision: 1, mode: "reader" },
    });
    expect(canSend(effectiveOwnerMode(reader))).toBe(false);
    expect(canControlAgent(effectiveOwnerMode(reader))).toBe(false);
    const free = entry({
      state: { conversationId: uuid, ownerId: null, revision: 0, mode: "free" },
    });
    expect(canSend(effectiveOwnerMode(free))).toBe(false);
  });
});

describe("stale commands: drop, never re-pin", () => {
  it("drops a command built under an older revision", () => {
    const current = entry({});
    const cmd = stampCommand(uuid, 2, "cmd-1");
    expect(isStaleCommand(cmd, current)).toBe(true);
  });

  it("accepts a command built under the current revision", () => {
    const current = entry({});
    const cmd = stampCommand(uuid, 3, "cmd-2");
    expect(isStaleCommand(cmd, current)).toBe(false);
  });

  it("drops everything when state is unavailable", () => {
    const cmd = stampCommand(uuid, 3, "cmd-3");
    expect(isStaleCommand(cmd, undefined)).toBe(true);
    expect(isStaleCommand(cmd, entry({ fresh: false }))).toBe(true);
  });

  it("does not mutate the mirror (no re-pin)", () => {
    const current = entry({});
    const snapshot = JSON.stringify(current);
    isStaleCommand(stampCommand(uuid, 1, "cmd-4"), current);
    expect(JSON.stringify(current)).toBe(snapshot);
  });
});

describe("DarkForest release/reclaim guidance", () => {
  it("points non-owner viewers to DarkForest", () => {
    expect(ownerActionGuidance("reader")).toBe(DF_M9_RELEASE_RECLAIM_GUIDANCE);
    expect(ownerActionGuidance("free")).toBe(DF_M9_RELEASE_RECLAIM_GUIDANCE);
    expect(ownerActionGuidance(null)).toBe(DF_M9_RELEASE_RECLAIM_GUIDANCE);
    expect(ownerActionGuidance("owner")).toBeNull();
    expect(DF_M9_RELEASE_RECLAIM_GUIDANCE).toContain("DarkForest");
  });
});
