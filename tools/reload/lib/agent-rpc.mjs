// Client for the dev-only HotSwap agent control channel (B-owned).
//
// The agent listens on a RUN-OWNED Unix domain socket (mode 600, path from
// DF_AGENT_SOCKET) — never a TCP debug port. This client speaks the line protocol
// documented in DevReloadAgent.java and always bounds its own waits. Redefinition is
// restricted by the agent itself to the class directories declared for this run.

import { createConnection } from "node:net";
import { stat } from "node:fs/promises";
import { waitFor, delay } from "./wait.mjs";

/** Wait until the agent has bound its run-owned Unix socket (a socket file cannot be
 *  text-read; poll for its existence instead). */
export async function agentSocket(socketFile, { timeoutMs = 15000 } = {}) {
  await waitFor(`agent socket ${socketFile}`, async () => {
    const s = await stat(socketFile).catch(() => null);
    return s !== null;
  }, { timeoutMs, intervalMs: 200 });
  return socketFile;
}

async function sendCommand(socketFile, command, { timeoutMs = 10000 } = {}) {
  return new Promise((resolve, reject) => {
    const socket = createConnection({ path: socketFile });
    let buffer = "";
    const timer = setTimeout(() => { socket.destroy(); reject(new Error("agent command timeout")); }, timeoutMs);
    socket.once("error", (e) => { clearTimeout(timer); reject(e); });
    socket.on("data", (chunk) => {
      buffer += chunk.toString("utf8");
      const nl = buffer.indexOf("\n");
      if (nl >= 0) {
        clearTimeout(timer);
        const line = buffer.slice(0, nl).trim();
        socket.destroy();
        resolve(line);
      }
    });
    socket.once("connect", () => socket.write(`${command}\n`));
  });
}

/** Ping the agent; throws when the child JVM has no live agent. */
export async function ping(socketFile, { timeoutMs = 15000 } = {}) {
  await agentSocket(socketFile, { timeoutMs: Math.min(timeoutMs, 5000) });
  const reply = await sendCommand(socketFile, "PING");
  if (reply !== "PONG") throw new Error(`agent PING replied: ${reply}`);
  return true;
}

/**
 * Ask the agent to redefine one class from freshly compiled bytes. The agent searches
 * ONLY its run-declared class directories.
 * Returns { ok, kind, detail } where kind is one of:
 *   redefined | structural | not_loaded | error
 * `structural` means the edit changed the class shape; the caller must restart the
 * child JVM instead. Never throws for protocol-level outcomes; only connection
 * failures throw (caller decides restart vs. abort).
 */
export async function redefine(socketFile, fqcn, { timeoutMs = 10000 } = {}) {
  const reply = await sendCommand(socketFile, `REDEFINE ${fqcn}`, { timeoutMs });
  if (reply.startsWith("OK ")) {
    return { ok: true, kind: "redefined", detail: reply.slice(3) };
  }
  if (reply.startsWith("ERR STRUCTURAL ")) {
    return { ok: false, kind: "structural", detail: reply.slice("ERR STRUCTURAL ".length) };
  }
  if (reply.startsWith("ERR NOT_LOADED ")) {
    return { ok: false, kind: "not_loaded", detail: reply.slice("ERR NOT_LOADED ".length) };
  }
  return { ok: false, kind: "error", detail: reply.replace(/^ERR /, "") };
}

/** Wait until the agent answers PING (used after a restart). */
export async function waitUntilAgentReady(socketFile, { timeoutMs = 30000 } = {}) {
  const deadline = Date.now() + timeoutMs;
  let last = null;
  while (Date.now() < deadline) {
    try {
      await ping(socketFile, { timeoutMs: 3000 });
      return true;
    } catch (e) {
      last = e;
      await delay(300);
    }
  }
  throw new Error(`agent never became ready: ${last?.message ?? "unknown"}`);
}