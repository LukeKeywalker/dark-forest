// Small bounded waiting helpers for ./dev and ./verify reload (B-owned).
// Every wait is bounded: callers pass an explicit timeout and get a clear failure.

import { setTimeout as delay } from "node:timers/promises";
import { createConnection, createServer } from "node:net";
import { readFile, stat } from "node:fs/promises";

export async function waitFor(labelOrFn, fnOrOptions, maybeOptions) {
  // Safe overload: both waitFor(label, fn, options) and waitFor(fn, options) are
  // accepted. A function as the first argument means the label-less form; the
  // options argument (timeoutMs/intervalMs) is honoured in both shapes.
  let label, fn, options;
  if (typeof labelOrFn === "function") {
    fn = labelOrFn;
    options = fnOrOptions || {};
    label = "condition";
  } else {
    label = labelOrFn;
    fn = fnOrOptions;
    options = maybeOptions || {};
  }
  const { timeoutMs = 30000, intervalMs = 250 } = options;
  const deadline = Date.now() + timeoutMs;
  let lastError = null;
  while (Date.now() < deadline) {
    try {
      const value = await fn();
      if (value !== undefined && value !== null && value !== false) return value;
    } catch (e) {
      lastError = e;
    }
    await delay(intervalMs);
  }
  throw new Error(`timeout waiting for ${label}${lastError ? `: ${lastError.message}` : ""}`);
}

/** Poll an HTTP endpoint until it answers 2xx/4xx (any structured answer counts as up). */
export async function waitForHttp(url, { timeoutMs = 30000, intervalMs = 250, expect = null } = {}) {
  return waitFor(`HTTP ${url}`, async () => {
    const res = await fetch(url, { signal: AbortSignal.timeout(3000) });
    if (expect === null) return res.status < 500;
    return res.status === expect;
  }, { timeoutMs, intervalMs });
}

/** Poll a file's mtime until it is newer than `sinceMs` (or exists when sinceMs = 0). */
export async function waitForNewerFile(path, sinceMs, { timeoutMs = 60000, intervalMs = 200 } = {}) {
  return waitFor(`fresh ${path}`, async () => {
    const s = await stat(path);
    return s.mtimeMs > sinceMs ? s.mtimeMs : false;
  }, { timeoutMs, intervalMs });
}

/** Read a small file once it exists and is non-empty. */
export async function waitForFile(path, { timeoutMs = 15000, intervalMs = 100 } = {}) {
  return waitFor(`file ${path}`, async () => {
    const text = await readFile(path, "utf8");
    return text.trim() ? text.trim() : false;
  }, { timeoutMs, intervalMs });
}

/** True when something accepts TCP connections on 127.0.0.1:port. */
export async function portOpen(port, { timeoutMs = 1000 } = {}) {
  return new Promise((resolve) => {
    const socket = createConnection({ host: "127.0.0.1", port });
    const done = (ok) => { socket.destroy(); resolve(ok); };
    socket.setTimeout(timeoutMs);
    socket.once("connect", () => done(true));
    socket.once("timeout", () => done(false));
    socket.once("error", () => done(false));
  });
}

/** Find a free loopback port by binding :0 and releasing it. */
export async function freePort() {
  return new Promise((resolve, reject) => {
    const srv = createServer();
    srv.once("error", reject);
    srv.listen(0, "127.0.0.1", () => {
      const { port } = srv.address();
      srv.close(() => resolve(port));
    });
  });
}

export { delay };