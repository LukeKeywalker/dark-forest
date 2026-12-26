// PostgreSQL harness helpers for the DarkForest e2e suite.
//
// Everything goes through Worker A's run-owned lifecycle script
// (tools/engine/pg-lifecycle.sh): one-shot queries via its `psql` verb, and a
// controlled long-lived psql stdin session for the test-only race barrier.
// The barrier is synthetic, test-only DDL (an AFTER UPDATE trigger on
// `conversations` that waits on pg_advisory_xact_lock(8641275) plus a holder
// session) installed only for the claim-race case and dropped at teardown.
// It never touches production objects and is keyed far from PgStore's own
// two-argument advisory command key (hashtext, hashtext).
import { spawn } from "node:child_process";
import path from "node:path";


export const BARRIER_KEY = 8641275; // test-only; distinct from PgStore's command keyspace

// R1 (M3-I-R1): errors flagged synthetic are own bounded messages that are
// evidence-safe (no queries/SQL payloads/credentials); every OTHER error must
// be reduced to its class name at record boundaries (plant.mjs safeErrBrief).
function markSynthetic(err) {
  if (err && typeof err === "object") err.synthetic = true;
  return err;
}
const holderSleep = (ms) => new Promise((r) => setTimeout(r, ms));

export class PgHarness {
  #repoRoot;
  #script;

  constructor(repoRoot) {
    this.#repoRoot = repoRoot;
    this.#script = path.join(repoRoot, "tools", "engine", "pg-lifecycle.sh");
  }

  /** One-shot query through the run-owned lifecycle script. Returns raw text rows.
   *  Bounded retries: the lifecycle's readiness can briefly lag behind real
   *  server availability (entrypoint init window), so transient connection
   *  failures are retried a bounded number of times. */
  async sql(query, { timeoutMs = 20000, retries = 3 } = {}) {
    let lastError = null;
    for (let attempt = 0; attempt <= retries; attempt++) {
      try {
        return await this.#sqlOnce(query, timeoutMs);
      } catch (err) {
        lastError = err;
        if (!/connection|socket|terminating/i.test(String(err?.message ?? err))) throw err;
        if (attempt < retries) await new Promise((r) => setTimeout(r, 500));
      }
    }
    throw lastError;
  }

  #sqlOnce(query, timeoutMs) {
    return new Promise((resolve, reject) => {
      const child = spawn(this.#script, ["psql", "-At", "-c", query], {
        cwd: this.#repoRoot,
        stdio: ["ignore", "pipe", "pipe"],
      });
      let out = "";
      let err = "";
      const timer = setTimeout(() => {
        child.kill("SIGKILL");
        const e = new Error(`pg sql timed out: ${query.slice(0, 80)}`);
        e.safeDetail = "timeout"; // additive, enum-safe (R1)
        reject(e);
      }, timeoutMs);
      child.stdout.on("data", (d) => { out += d; });
      child.stderr.on("data", (d) => { err += d; });
      child.on("close", (code) => {
        clearTimeout(timer);
        if (code !== 0) {
          const e = new Error(`pg sql failed (rc=${code}): ${err.trim().slice(0, 300)}`);
          e.safeDetail = `rc=${code}`; // additive, numeric-only (R1)
          reject(e);
        } else resolve(out.trimEnd());
      });
    });
  }

  /** Query returning one row split on '|' (psql -A -F '|'). */
  async sqlRow(query) {
    const out = await this.sql(query);
    const line = out.split("\n").find((l) => l.length > 0);
    if (!line) return null;
    return line.split("|");
  }

  /**
   * Feed a MULTI-STATEMENT script through one psql stdin invocation (the script
   * controls its own BEGIN/COMMIT). Used by the M2 fixture helpers for the
   * commit-head + journal + notify transactions that mirror PgStore's topology
   * hooks on the disposable synthetic fixture (single atomic visibility).
   * Never touches production objects; same run-owned lifecycle as `sql`.
   */
  async sqlScript(script, { timeoutMs = 30000, retries = 3 } = {}) {
    let lastError = null;
    for (let attempt = 0; attempt <= retries; attempt++) {
      try {
        return await this.#sqlScriptOnce(script, timeoutMs);
      } catch (err) {
        lastError = err;
        if (!/connection|socket|terminating/i.test(String(err?.message ?? err))) throw err;
        if (attempt < retries) await new Promise((r) => setTimeout(r, 500));
      }
    }
    throw lastError;
  }

  #sqlScriptOnce(script, timeoutMs) {
    return new Promise((resolve, reject) => {
      const child = spawn(this.#script, ["psql", "-At", "-q"], {
        cwd: this.#repoRoot,
        stdio: ["pipe", "pipe", "pipe"],
      });
      let out = "";
      let err = "";
      const timer = setTimeout(() => {
        child.kill("SIGKILL");
        reject(new Error(`pg script timed out: ${script.slice(0, 80)}`));
      }, timeoutMs);
      child.stdout.on("data", (d) => { out += d; });
      child.stderr.on("data", (d) => { err += d; });
      child.on("close", (code) => {
        clearTimeout(timer);
        if (code !== 0) reject(new Error(`pg script failed (rc=${code}): ${err.trim().slice(0, 400)}`));
        else resolve(out.trimEnd());
      });
      child.stdin.end(script);
    });
  }

  async count(query) {
    const out = await this.sql(query);
    const n = parseInt(out.trim(), 10);
    if (Number.isNaN(n)) throw new Error(`non-numeric count: ${out.slice(0, 80)}`);
    return n;
  }

  // --- test-only barrier DDL (claim-race only) ---------------------------------

  async installBarrier() {
    await this.sql(`
      CREATE OR REPLACE FUNCTION df_e2e_barrier() RETURNS trigger AS $fn$
      BEGIN
        PERFORM pg_advisory_xact_lock(${BARRIER_KEY});
        RETURN NEW;
      END
      $fn$ LANGUAGE plpgsql`);
    await this.sql(`
      DROP TRIGGER IF EXISTS df_e2e_barrier_trg ON conversations`);
    await this.sql(`
      CREATE TRIGGER df_e2e_barrier_trg AFTER UPDATE OF owner_id, claim_rev ON conversations
      FOR EACH ROW EXECUTE FUNCTION df_e2e_barrier()`);
  }

  async dropBarrier() {
    await this.sql(`DROP TRIGGER IF EXISTS df_e2e_barrier_trg ON conversations`);
    await this.sql(`DROP FUNCTION IF EXISTS df_e2e_barrier()`);
  }

  // --- barrier holder session ---------------------------------------------------

  /**
   * Open a psql stdin session that takes the session-level barrier lock.
   * The lock is held until `holder.release()` (stdin close ends the session).
   */
  async openBarrierHolder() {
    const child = spawn(this.#script, ["psql", "-At", "-q"], {
      cwd: this.#repoRoot,
      stdio: ["pipe", "pipe", "pipe"],
    });
    let out = "";
    let err = "";
    child.stdout.on("data", (d) => { out += d; });
    child.stderr.on("data", (d) => { err += d; });
    const exited = new Promise((resolve) => child.on("close", resolve));
    child.stdin.write(`SELECT pg_advisory_lock(${BARRIER_KEY});\nSELECT 'held';\n`);
    // Wait until the session confirms it holds the lock (or fails).
    const deadline = Date.now() + 15000;
    while (!out.includes("held") && Date.now() < deadline) {
      await new Promise((r) => setTimeout(r, 50));
    }
    if (!out.includes("held")) {
      child.kill("SIGKILL");
      throw new Error(`barrier holder did not confirm: ${err.trim().slice(0, 200)}`);
    }
    const pid = await this.barrierHolderPid();
    return {
      pid,
      release: async () => {
        try { child.stdin.end(); } catch { /* ignore */ }
        await exited;
      },
      terminate: async () => {
        child.kill("SIGKILL");
        await exited;
      },
    };
  }

  async barrierHolderPid() {
    const row = await this.sqlRow(
      `SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND objid = ${BARRIER_KEY} AND granted = true LIMIT 1`);
    if (!row) throw new Error("barrier lock holder not found in pg_locks");
    return parseInt(row[0], 10);
  }

  // --- M3 plant topology-lock holder (additive; M3 executor I) -----------------
  //
  // PgStore.lockTopology serialises plant/settle/topology mutations with
  // pg_advisory_xact_lock(hashtext('darkforest-topology'), hashtext(forest)) — a
  // SEPARATE advisory namespace from the single-arg claim-race barrier key and
  // from the two-arg command keys. The M3 plant overlap case takes the SAME
  // session-level lock from an independent psql session so two simultaneous
  // plant transactions are OBSERVABLY blocked on it (pg_stat_activity +
  // pg_blocking_pids) BEFORE the release. Test-only; no DDL; the lock is
  // released by closing the session (stdin end) exactly like the barrier holder.

  static safeForestId(value) {
    if (!/^[A-Za-z0-9._:-]{1,64}$/.test(String(value ?? ""))) {
      throw new Error(`pg.mjs: refusing unsafe forest id: ${String(value).slice(0, 60)}`);
    }
    return value;
  }

  /**
   * Open a psql stdin session that takes the SESSION-level topology advisory
   * lock for `forestId` (held until release()/terminate()). Bounded readiness
   * wait, same discipline as openBarrierHolder.
   *
   * R1 (M3-I-R1) hardening:
   *  - the holder pid is captured from THIS exact child's stdout
   *    (SELECT pg_backend_pid()) — never guessed from pg_locks;
   *  - the lock row is asserted EXACT (locktype/granted/classid/objid/
   *    objsubid=2/pid) — the two-argument advisory form maps to objsubid=2;
   *  - EVERY throw path releases/awaits the holder (bounded, SIGKILL on the
   *    captured child ONLY — no process groups, no other pids);
   *  - release() verifies the exit status; terminate() is the fail-closed
   *    bounded path; stderr is drained but never recorded raw.
   */
  async openTopologyHolder(forestId = "main") {
    const forest = PgHarness.safeForestId(forestId);
    const child = spawn(this.#script, ["psql", "-At", "-q", "-v", "ON_ERROR_STOP=1"], {
      cwd: this.#repoRoot,
      stdio: ["pipe", "pipe", "pipe"],
    });
    let out = "";
    child.stdout.on("data", (d) => { out += d; });
    child.stderr.on("data", () => { /* drained; never recorded raw (R1) */ });
    // ONE close listener — the single source of truth for the exit (no races).
    const exited = new Promise((resolve) => child.on("close", (code, signal) => resolve({ code, signal })));
    child.stdin.write(
      `SELECT pg_backend_pid();\n` +
      `SELECT pg_advisory_lock(hashtext('darkforest-topology'), hashtext('${forest}'));\n` +
      `SELECT 'held';\n`);
    // Bounded, EXACT-child-only teardown (re-aping is safe: exit fields checked).
    const killChild = async () => {
      if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
      const outcome = await Promise.race([exited, holderSleep(5000).then(() => "timeout")]);
      if (outcome === "timeout") {
        throw markSynthetic(new Error("topology holder child did not exit after SIGKILL within 5s"));
      }
      return outcome;
    };
    try {
      const deadline = Date.now() + 15000;
      while (!out.includes("held") && Date.now() < deadline) {
        if (child.exitCode !== null || child.signalCode !== null) break;
        await holderSleep(50);
      }
      if (!out.includes("held")) {
        await killChild();
        throw markSynthetic(new Error(`topology holder did not confirm (rc=${child.exitCode ?? "killed"})`));
      }
      const pidLine = out.split("\n").map((l) => l.trim()).find((l) => /^\d+$/.test(l));
      const pid = pidLine ? parseInt(pidLine, 10) : null;
      if (!pid || pid <= 0) {
        await killChild();
        throw markSynthetic(new Error("topology holder: pg_backend_pid() not captured"));
      }
      // EXACT pg_locks assertion for the CAPTURED pid (two-argument advisory
      // form -> objsubid=2, classid/objid are the hashtext keys).
      const lockRow = await this.sqlRow(
        `SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND granted = true ` +
        `AND pid = ${pid} AND objsubid = 2 ` +
        `AND classid = hashtext('darkforest-topology')::oid ` +
        `AND objid = hashtext('${forest}')::oid`);
      if (!lockRow || lockRow[0] !== "1") {
        await killChild();
        throw markSynthetic(new Error(`topology holder pid=${pid}: exact pg_locks row not found`));
      }
      return {
        pid,
        release: async () => {
          // Graceful: EOF ends the psql session, which releases the lock.
          try { child.stdin.end(); } catch { /* ignore */ }
          const outcome = await Promise.race([exited, holderSleep(5000).then(() => "timeout")]);
          if (outcome === "timeout") {
            if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
            await Promise.race([exited, holderSleep(5000).then(() => "timeout")]);
            throw markSynthetic(new Error("topology holder did not exit on EOF within 5s; SIGKILLed exact child"));
          }
          if (outcome.code !== 0) {
            throw markSynthetic(new Error(`topology holder exited rc=${outcome.code} on release`));
          }
        },
        terminate: async () => { await killChild(); },
      };
    } catch (err) {
      // Fail-closed: NEVER leave a held topology lock behind on any throw path
      // (PID validation, polling, or pg_locks assertion failures included).
      try { await killChild(); } catch { /* already reaped */ }
      throw err;
    }
  }

  /** The pid holding the session-level topology lock for `forestId` (exact
   *  pg_locks row). R1 fix: the two-argument advisory form maps to
   *  objsubid=2 with classid/objid as the hashtext keys — the previous
   *  objid/suboid mapping was wrong. Test-only cross-check helper. */
  async topologyHolderPid(forestId = "main") {
    const forest = PgHarness.safeForestId(forestId);
    const row = await this.sqlRow(
      `SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND granted = true AND objsubid = 2 ` +
      `AND classid = hashtext('darkforest-topology')::oid ` +
      `AND objid = hashtext('${forest}')::oid LIMIT 1`);
    if (!row) throw markSynthetic(new Error("topology lock holder not found in pg_locks"));
    return parseInt(row[0], 10);
  }

  // --- blocking evidence ---------------------------------------------------------

  /**
   * Wait until `predicate` holds over the current pg_stat_activity snapshot.
   * Returns the matching rows. Bounded.
   */
  async waitForBackends(predicateName, predicate, timeoutMs = 15000, pollMs = 150) {
    const deadline = Date.now() + timeoutMs;
    let last = [];
    for (;;) {
      const rows = await this.backends();
      last = rows;
      const match = rows.filter(predicate);
      if (match.length > 0) return match;
      if (Date.now() > deadline) {
        throw new Error(`timed out waiting for backend(${predicateName}); ` +
          `last snapshot:\n${last.map((r) => r.join(" | ")).join("\n").slice(0, 1600)}`);
      }
      await new Promise((r) => setTimeout(r, pollMs));
    }
  }

  /** Rows of pg_stat_activity: [pid, state, wait_event_type, wait_event, query-first-600].
   *  NOTE: the query window must stay wide enough for predicate keywords that sit
   *  late in a statement (e.g. `FOR UPDATE` lands ~150 chars into PgStore's
   *  state-columns SELECT) — a narrow left() truncation silently starves the
   *  race-phase predicates (observed 2026-12-23, first live run). */
  async backends() {
    const out = await this.sql(
      `SELECT pid, state, coalesce(wait_event_type,''), coalesce(wait_event,''), left(regexp_replace(query, '\\s+', ' ', 'g'), 600)
       FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()`);
    if (!out.trim()) return [];
    return out.split("\n").map((line) => line.split("|"));
  }

  /** Pids blocking `pid`, per pg_blocking_pids. */
  async blockingPids(pid) {
    const out = await this.sql(`SELECT array_to_string(pg_blocking_pids(${pid}), ',')`);
    return out.trim() ? out.trim().split(",").map((s) => parseInt(s, 10)) : [];
  }

  async terminateBackend(pid) {
    const out = await this.sql(`SELECT pg_terminate_backend(${pid})`);
    return out.trim() === "t";
  }

  // --- SQL evidence (synthetic fixture data only) ---------------------------------

  async conversationRow(conversationId) {
    return this.sqlRow(
      `SELECT owner_id, claim_rev FROM conversations WHERE conversation_id = '${conversationId}'`);
  }

  async auditRows(forestId = "main") {
    const out = await this.sql(
      `SELECT actor_id, conversation_id, command_id, outcome_kind, rev_before, rev_after
       FROM audit WHERE forest_id = '${forestId}' ORDER BY seq`);
    return out ? out.split("\n").map((l) => l.split("|")) : [];
  }

  async journalRows(forestId = "main") {
    const out = await this.sql(
      `SELECT conversation_id, op, rev_before, rev_after, coalesce(owner_after,'')
       FROM journal WHERE forest_id = '${forestId}' ORDER BY seq`);
    return out ? out.split("\n").map((l) => l.split("|")) : [];
  }

  async receiptRows(actorId) {
    const out = await this.sql(
      `SELECT command_id, outcome_kind, coalesce(observed_owner,''), observed_rev
       FROM receipts WHERE actor_id = '${actorId}'`);
    return out ? out.split("\n").map((l) => l.split("|")) : [];
  }

  async head(forestId = "main") {
    const row = await this.sqlRow(`SELECT head FROM forests WHERE forest_id = '${forestId}'`);
    return row ? parseInt(row[0], 10) : -1;
  }

  /**
   * Synthetic observer/tool telemetry via the disposable PG harness: plain
   * event rows that never touch ownership, the claim revision, the journal or
   * the forest head. "Unrelated telemetry" in the M1 cases means THESE rows —
   * ownership churn is a claim operation, never telemetry.
   *
   * V1 schema: events(seq BIGSERIAL PK, conversation_id, source_time BIGINT,
   * kind, data) — seq is assigned by the sequence (never inserted here);
   * source_time is a plain BIGINT (Seed.scala binds it with setLong).
   */
  async insertSyntheticEvents(conversationId, count, { startSourceTime = 10000 } = {}) {
    const values = [];
    for (let i = 0; i < count; i++) {
      values.push(`('${conversationId}', ${startSourceTime + i}, 'tool', '{"event":"synthetic-telemetry"}')`);
    }
    await this.sql(`INSERT INTO events (conversation_id, source_time, kind, data) VALUES ${values.join(",")}`);
  }

  async eventCount(conversationId) {
    return this.count(`SELECT count(*) FROM events WHERE conversation_id = '${conversationId}'`);
  }
}
