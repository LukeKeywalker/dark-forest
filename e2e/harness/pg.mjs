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
        reject(new Error(`pg sql timed out: ${query.slice(0, 80)}`));
      }, timeoutMs);
      child.stdout.on("data", (d) => { out += d; });
      child.stderr.on("data", (d) => { err += d; });
      child.on("close", (code) => {
        clearTimeout(timer);
        if (code !== 0) reject(new Error(`pg sql failed (rc=${code}): ${err.trim().slice(0, 300)}`));
        else resolve(out.trimEnd());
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
