/**
 * M9 native UI v2 — synthetic tests for the owner-gated command transport.
 * Lane m9-native-ui, [DF-M9-LIVE-CREATE]. Synthetic data only.
 * PREPARED, NOT RUN.
 * Target placement after patch application:
 *   src/components/features/conversation-owner/owner-command-transport.test.ts
 */
import { describe, expect, it, vi } from "vitest";
import {
  DF_CLAIM_REV_HEADER,
  DF_COMMAND_ID_HEADER,
  assertSupportedTransport,
  submitOwnerGatedCommand,
} from "./owner-command-transport";
import type { OwnerMirrorEntry } from "./owner-mode";

const uuid = "11111111-2222-4333-8444-555555555555";

const freshEntry = (revision = 6): OwnerMirrorEntry => ({
  state: {
    conversationId: uuid,
    ownerId: "test-owner-a",
    revision,
    mode: "owner",
  },
  fresh: true,
  droppedStaleCommands: 0,
});

describe("assertSupportedTransport", () => {
  it("refuses the SDK WebSocket / session-key shapes", () => {
    expect(() => assertSupportedTransport(undefined)).toThrow();
    expect(() => assertSupportedTransport({ send: () => {} })).toThrow();
    expect(() =>
      assertSupportedTransport({
        // A session-scoped client that is NOT per-command authenticated.
        sendEvent: () => Promise.resolve(),
      }),
    ).toThrow();
  });

  it("accepts the authenticated post provider", () => {
    expect(() =>
      assertSupportedTransport({ post: () => Promise.resolve({ status: 200 }) }),
    ).not.toThrow();
  });
});

describe("submitOwnerGatedCommand", () => {
  const request = { conversationId: uuid, path: `/api/conversations/${uuid}/events`, body: {} };

  it("fails closed when owner state is unavailable", async () => {
    const post = vi.fn();
    const outcome = await submitOwnerGatedCommand({
      transport: { post },
      getEntry: () => undefined,
      request,
    });
    expect(outcome.submitted).toBe(false);
    expect(outcome.reason).toBe("owner-state-unavailable");
    expect(post).not.toHaveBeenCalled();
  });

  it("fails closed after reconnect invalidation", async () => {
    const post = vi.fn();
    const outcome = await submitOwnerGatedCommand({
      transport: { post },
      getEntry: () => ({ ...freshEntry(), fresh: false }),
      request,
    });
    expect(outcome.reason).toBe("owner-state-unavailable");
    expect(post).not.toHaveBeenCalled();
  });

  it("stamps X-DF-Claim-Rev and X-DF-Command-Id on the single attempt", async () => {
    const post = vi.fn().mockResolvedValue({ status: 202 });
    const outcome = await submitOwnerGatedCommand({
      transport: { post },
      getEntry: () => freshEntry(6),
      request,
    });
    expect(outcome).toEqual({ submitted: true, status: 202 });
    expect(post).toHaveBeenCalledTimes(1);
    const [, , headers] = post.mock.calls[0];
    expect(headers[DF_CLAIM_REV_HEADER]).toBe("6");
    expect(headers[DF_COMMAND_ID_HEADER]).toMatch(
      /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i,
    );
  });

  it("generates a unique command id per attempt (no reuse)", async () => {
    const post = vi.fn().mockResolvedValue({ status: 200 });
    await submitOwnerGatedCommand({
      transport: { post },
      getEntry: () => freshEntry(),
      request,
    });
    await submitOwnerGatedCommand({
      transport: { post },
      getEntry: () => freshEntry(),
      request,
    });
    const [h1, h2] = [post.mock.calls[0][2], post.mock.calls[1][2]];
    expect(h1[DF_COMMAND_ID_HEADER]).not.toBe(h2[DF_COMMAND_ID_HEADER]);
  });

  it("never retries a failed submission (no delayed replay)", async () => {
    const post = vi.fn().mockRejectedValue(new Error("boom"));
    const outcome = await submitOwnerGatedCommand({
      transport: { post },
      getEntry: () => freshEntry(),
      request,
    });
    expect(outcome).toEqual({
      submitted: false,
      refused: true,
      reason: "submit-failed",
    });
    expect(post).toHaveBeenCalledTimes(1);
  });

  it("drops a stale command without submitting or re-pinning", async () => {
    const post = vi.fn();
    // Entry claims revision 6 but the command was stamped under 2: the
    // transport rebuilds the stamp from the entry, so simulate staleness
    // via a mismatched conversation instead.
    const outcome = await submitOwnerGatedCommand({
      transport: { post },
      getEntry: () => freshEntry(),
      request: { ...request, conversationId: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee" },
    });
    expect(outcome.submitted).toBe(false);
    expect(["stale-command", "owner-state-unavailable"]).toContain(outcome.reason);
    expect(post).not.toHaveBeenCalled();
  });
});
