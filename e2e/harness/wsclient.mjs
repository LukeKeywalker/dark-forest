// Minimal raw WebSocket client for the DarkForest e2e harness (protocol-level
// checks that need header control: foreign Origin, absent cookie, spoofed
// frames). Node's built-in WebSocket cannot set Origin/Cookie, so this speaks
// the RFC 6455 handshake + masked text frames over node:http directly.
// Synthetic loopback peers only; never used against anything but the run-owned
// disposable fixture.
import http from "node:http";
import crypto from "node:crypto";

const GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

export class RawWsClient {
  #socket = null;
  #buffer = Buffer.alloc(0);
  #messageWaiters = [];
  #closeWaiters = [];
  #observers = [];
  #closed = false;
  #closeInfo = null;
  // Diagnostic ring of recently received text frames (type + key ids only, never
  // payloads): included in nextText timeout errors so a starved predicate is
  // self-describing in the run evidence (observed 2026-12-23, first live runs).
  #recentFrames = [];

  /**
   * Connect to ws://127.0.0.1:<port><path>.
   * @param {object} o { port, path, cookie?, origin?, extraHeaders? }
   * Resolves on 'upgrade' (socket ready). Rejects with { status, body } when the
   * server answers with a plain HTTP response (e.g. 403 forbiddenOrigin).
   */
  static async connect({ port, path = "/dark-forest/stream", cookie, origin, extraHeaders = {} }) {
    const headers = {
      Upgrade: "websocket",
      Connection: "Upgrade",
      "Sec-WebSocket-Key": crypto.randomBytes(16).toString("base64"),
      "Sec-WebSocket-Version": "13",
      Host: `127.0.0.1:${port}`,
      ...extraHeaders,
    };
    if (cookie !== undefined) headers.Cookie = cookie;
    if (origin !== undefined) headers.Origin = origin;
    return new Promise((resolve, reject) => {
      const req = http.request({ host: "127.0.0.1", port, path, method: "GET", headers });
      let settled = false;
      req.on("response", (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () => {
          if (settled) return;
          settled = true;
          reject({ status: res.statusCode, body: Buffer.concat(chunks).toString("utf8") });
        });
      });
      req.on("error", (err) => { if (!settled) { settled = true; reject({ error: String(err) }); } });
      req.on("upgrade", (res, socket, head) => {
        if (settled) return;
        settled = true;
        const client = new RawWsClient();
        client.#socket = socket;
        socket.on("data", (chunk) => client.#onData(chunk));
        socket.on("close", () => client.#onClose({ code: null, reason: "socket closed" }));
        socket.on("error", () => client.#onClose({ code: null, reason: "socket error" }));
        if (head && head.length) client.#onData(head);
        resolve(client);
      });
      req.end();
    });
  }

  #onClose(info) {
    if (this.#closed) return;
    this.#closed = true;
    this.#closeInfo = info;
    const waiters = this.#closeWaiters.splice(0);
    for (const w of waiters) w(info);
  }

  #onData(chunk) {
    this.#buffer = Buffer.concat([this.#buffer, chunk]);
    for (;;) {
      const frame = this.#takeFrame();
      if (!frame) return;
      if (frame.opcode === 0x1) {
        const text = frame.payload.toString("utf8");
        const obj = safeJson(text);
        this.#recentFrames.push(obj === null
          ? `<unparseable ${text.length}B>`
          : `${String(obj.type ?? "?")}${obj.commandId !== undefined ? `/${String(obj.commandId).slice(0, 24)}` : ""}`);
        if (this.#recentFrames.length > 12) this.#recentFrames.shift();
        // Continuous observers (ADDITIVE): every text frame is delivered to
        // matching observers EXACTLY ONCE, immediately and in arrival order —
        // independently of the one-shot waiters below (no missed-message race).
        this.#dispatchObservers(obj, text);
        const remaining = [];
        for (const w of this.#messageWaiters) {
          if (w.settled) continue;
          if (w.matches(text)) {
            w.settled = true;
            w.resolve(text);
          } else remaining.push(w);
        }
        this.#messageWaiters = remaining;
      } else if (frame.opcode === 0x8) {
        let code = null;
        if (frame.payload.length >= 2) code = frame.payload.readUInt16BE(0);
        this.#onClose({ code });
        return;
      } else if (frame.opcode === 0x9) {
        // Answer pings with pongs (the server filters ping/pong, but be polite).
        this.#writeFrame(0xa, frame.payload);
      }
    }
  }

  #takeFrame() {
    const buf = this.#buffer;
    if (buf.length < 2) return null;
    const first = buf[0];
    const second = buf[1];
    const opcode = first & 0x0f;
    const masked = (second & 0x80) !== 0;
    let len = second & 0x7f;
    let offset = 2;
    if (len === 126) {
      if (buf.length < offset + 2) return null;
      len = buf.readUInt16BE(offset);
      offset += 2;
    } else if (len === 127) {
      if (buf.length < offset + 8) return null;
      const big = buf.readBigUInt64BE(offset);
      if (big > BigInt(2 ** 31)) throw new Error("frame too large for the harness");
      len = Number(big);
      offset += 8;
    }
    if (masked) offset += 4;
    if (buf.length < offset + len) return null;
    let payload = buf.subarray(offset, offset + len);
    if (masked) {
      const mask = buf.subarray(offset - 4, offset);
      payload = Buffer.from(payload);
      for (let i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
    } else {
      payload = Buffer.from(payload);
    }
    this.#buffer = buf.subarray(offset + len);
    return { opcode, payload };
  }

  #writeFrame(opcode, payload) {
    if (!this.#socket || this.#closed && opcode !== 0x8) return;
    const mask = crypto.randomBytes(4);
    const masked = Buffer.from(payload);
    for (let i = 0; i < masked.length; i++) masked[i] ^= mask[i % 4];
    let header;
    if (masked.length < 126) {
      header = Buffer.from([0x80 | opcode, 0x80 | masked.length]);
    } else if (masked.length < 65536) {
      header = Buffer.from([0x80 | opcode, 0x80 | 126,
        (masked.length >> 8) & 0xff, masked.length & 0xff]);
    } else {
      header = Buffer.alloc(10);
      header[0] = 0x80 | opcode;
      header[1] = 0x80 | 127;
      header.writeBigUInt64BE(BigInt(masked.length), 2);
    }
    this.#socket.write(Buffer.concat([header, mask, masked]));
  }

  sendText(text) {
    this.#writeFrame(0x1, Buffer.from(text, "utf8"));
  }

  /** Resolve with the next text frame whose parsed JSON satisfies `predicate`. */
  async nextText(predicate = () => true, timeoutMs = 10000) {
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        waiter.settled = true;
        reject(new Error(`nextText timed out after ${timeoutMs}ms; ` +
          `recent frames=[${this.#recentFrames.join(", ")}]` +
          (this.#closed ? `; socket closed: ${JSON.stringify(this.#closeInfo)}` : "")));
      }, timeoutMs);
      const waiter = {
        settled: false,
        matches: (text) => {
          const obj = safeJson(text);
          return obj !== null && predicate(obj);
        },
        resolve: (text) => {
          clearTimeout(timer);
          resolve(text);
        },
      };
      this.#messageWaiters.push(waiter);
      if (this.#closed) {
        clearTimeout(timer);
        reject(new Error(`socket closed before frame arrived: ${JSON.stringify(this.#closeInfo)}`));
      }
    });
  }

  /**
   * Collect ALL frames matching `predicate` until `stopPredicate(frame)` holds
   * (inclusive); resolves with every collected frame. ONE waiter for the whole
   * sequence — a per-frame nextText loop has a missed-message race: a frame
   * delivered between one waiter resolving and the next registering is dropped
   * (observed 2026-12-23: window opened+ready arrived back-to-back and the
   * loop starved waiting for the already-delivered `ready`).
   */
  async nextFramesUntil(predicate, stopPredicate, timeoutMs = 15000) {
    return new Promise((resolve, reject) => {
      const collected = [];
      let waiter;
      const timer = setTimeout(() => {
        waiter.settled = true;
        reject(new Error(`nextFramesUntil timed out after ${timeoutMs}ms; collected=[${collected.map((f) => String(f.type ?? "?")).join(", ")}]; ` +
          `recent frames=[${this.#recentFrames.join(", ")}]` +
          (this.#closed ? `; socket closed: ${JSON.stringify(this.#closeInfo)}` : "")));
      }, timeoutMs);
      waiter = {
        settled: false,
        matches: (text) => {
          const obj = safeJson(text);
          if (obj === null || !predicate(obj)) return false;
          collected.push(obj);
          if (stopPredicate(obj)) {
            waiter.settled = true;
            clearTimeout(timer);
            resolve(collected);
            return true; // #onData then calls waiter.resolve — no-op below
          }
          return false; // keep collecting
        },
        resolve: () => {},
      };
      this.#messageWaiters.push(waiter);
      if (this.#closed) {
        clearTimeout(timer);
        reject(new Error(`socket closed before frames arrived: ${JSON.stringify(this.#closeInfo)}`));
      }
    });
  }

  async waitForClose(timeoutMs = 15000) {
    if (this.#closed) return this.#closeInfo;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error("waitForClose timed out")), timeoutMs);
      this.#closeWaiters.push((info) => { clearTimeout(timer); resolve(info); });
    });
  }

  get closed() { return this.#closed; }

  /**
   * OPT-IN continuous frame observer (ADDITIVE, executor E scale harness).
   * Registers a PERSISTENT receiver that sees every text frame from the
   * moment it is installed — INCLUDING frames that arrive back-to-back before
   * any one-shot nextText waiter can register (welcome/supported races) — and
   * delivers each matching frame to `onFrame(obj, text)` EXACTLY ONCE,
   * immediately, in arrival order. Observers coexist with the one-shot
   * waiters (both are notified; neither starves the other).
   *
   * Bounded: `onFrame` may be async; its in-flight count is tracked and the
   * record flips `overflow = true` when pending exceeds `maxPending` — the
   * harness must treat overflow as a hard measurement failure (never a
   * silently dropped frame). Errors in onFrame are counted, never thrown
   * into the socket read path.
   *
   * Returns a record: { delivered, pending, overflow, errors, stopped, stop() }.
   */
  observeFrames({ predicate = () => true, onFrame, maxPending = 4096 } = {}) {
    const record = {
      delivered: 0,
      pending: 0,
      overflow: false,
      errors: 0,
      stopped: false,
      predicate,
      onFrame,
      maxPending,
      stop() { record.stopped = true; },
    };
    this.#observers.push(record);
    return record;
  }

  /** Numeric summary of all live observers (harness verification). */
  observerStats() {
    return this.#observers.map((o) => ({
      delivered: o.delivered, pending: o.pending, overflow: o.overflow,
      errors: o.errors, stopped: o.stopped,
    }));
  }

  #dispatchObservers(obj, text) {
    if (this.#observers.length === 0) return;
    const target = obj ?? {};
    for (const record of this.#observers.slice()) {
      if (record.stopped) continue;
      let matched = false;
      try { matched = record.predicate(target) === true; } catch { record.errors += 1; }
      if (!matched) continue;
      record.delivered += 1;
      record.pending += 1;
      try {
        const result = record.onFrame(target, text);
        if (result && typeof result.then === "function") {
          result.then(
            () => { record.pending -= 1; },
            () => { record.pending -= 1; record.errors += 1; },
          );
        } else {
          record.pending -= 1;
        }
      } catch {
        record.pending -= 1;
        record.errors += 1;
      }
      if (record.pending > record.maxPending) record.overflow = true;
    }
  }

  close() {
    if (!this.#closed && this.#socket) {
      try { this.#writeFrame(0x8, Buffer.alloc(0)); } catch { /* ignore */ }
      try { this.#socket.end(); } catch { /* ignore */ }
    }
    this.#onClose({ code: null, reason: "client closed" });
  }
}

function safeJson(text) {
  try { return JSON.parse(text); } catch { return null; }
}

// --- protocol frame builders (browser/contract.md §3, wire vocabulary) ---

export const V = 1;

export function frameHello(clientId) {
  return JSON.stringify({ v: V, type: "hello", clientId });
}

export function frameWatch(subId, generation, { anchor = null, before = 50, after = 10, layout = "workspace-v1" } = {}) {
  return JSON.stringify({ v: V, type: "watch", subId, generation: String(generation), anchor, before, after, layout });
}

export function frameCommand(commandId, subId, intent) {
  return JSON.stringify({ v: V, type: "command", commandId, subId, intent });
}

export function frameClaim(conversationId, observedRev) {
  return { key: "claimConversation", conversationId, observedRev: String(observedRev) };
}

export function frameRelease(conversationId, observedRev) {
  return { key: "releaseClaim", conversationId, observedRev: String(observedRev) };
}

export function frameHistory(nodeId) {
  return { key: "historyRequested", nodeId };
}

export function frameLookupReceipt(commandId) {
  return JSON.stringify({ v: V, type: "lookupReceipt", commandId });
}
