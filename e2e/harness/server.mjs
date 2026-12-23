// JVM server process manager for the DarkForest e2e harness.
//
// Launches the REAL darkforest.server.Main (IOApp) from the sbt-exported
// server/Runtime/fullClasspath, against the run-owned disposable PostgreSQL,
// on a random loopback port with the optimized browser bundle served from
// DF_ASSET_ROOT. Supports independent restarts from the same classes and the
// same bound port (the browsers reconnect to the same origin after a restart).
// Synthetic-only environment: PG credentials come from the lifecycle env file
// and are never logged; server stdout/stderr contain no secrets (banner +
// synthetic close reasons only) and are kept under the run directory.
import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";

const JAVA_HOME = process.env.JAVA_HOME ?? "/usr/lib/jvm/java-21-openjdk-amd64";
const JAVA = path.join(JAVA_HOME, "bin", "java");

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

export class ServerProcess {
  #child = null;
  #attempt = 0;
  #port = 0;
  #logDir;
  #classpath;
  #baseEnv;
  #tail = [];

  constructor({ classpathFile, pgEnvFile, assetRoot, logDir }) {
    this.#classpath = validateClasspathFile(classpathFile);
    this.#logDir = logDir;
    fs.mkdirSync(logDir, { recursive: true });
    this.#baseEnv = { ...parseEnvFile(pgEnvFile) };
    // Synthetic-only, loopback-only, bounded JVM (coordinator directive).
    this.#baseEnv.DF_BIND_HOST = "127.0.0.1";
    this.#baseEnv.DF_ASSET_ROOT = assetRoot;
    this.#baseEnv.DF_WINDOW_POLL_MS = "250";
    this.#baseEnv.DF_DB_CONCURRENCY = "4";
    this.#baseEnv.DF_SESSION_TTL_SECONDS = "3600";
  }

  get port() { return this.#port; }
  get origin() { return `http://127.0.0.1:${this.#port}`; }
  get attempt() { return this.#attempt; }
  get logTail() { return this.#tail.join(""); }

  /** Start (or restart) the server; resolves once /dark-forest/ready answers 200. */
  async start({ port } = {}) {
    this.#attempt += 1;
    const usePort = port ?? this.#port ?? 0;
    const env = { ...this.#baseEnv, DF_PORT: String(usePort) };
    const logPath = path.join(this.#logDir, `server-attempt-${this.#attempt}.log`);
    const logStream = fs.createWriteStream(logPath, { flags: "a" });
    this.#child = spawn(JAVA, [
      "-Xmx512m",
      "-XX:ActiveProcessorCount=2",
      "-XX:+ExitOnOutOfMemoryError",
      "-cp", this.#classpath,
      "darkforest.server.Main",
    ], { env, stdio: ["ignore", "pipe", "pipe"], detached: false });

    let earlyExit = null;
    this.#child.on("close", (code) => { earlyExit = code; });
    const capture = (d) => {
      const text = d.toString();
      this.#tail.push(text);
      if (this.#tail.length > 500) this.#tail.splice(0, this.#tail.length - 250);
      logStream.write(text);
    };
    this.#child.stdout.on("data", capture);
    this.#child.stderr.on("data", capture);

    let boundPort = usePort;
    const deadline = Date.now() + 45000;
    while (Date.now() < deadline) {
      if (boundPort === 0) {
        const m = this.#tail.join("").match(/listening on http:\/\/127\.0\.0\.1:(\d+)/);
        if (m) boundPort = parseInt(m[1], 10);
      }
      if (boundPort !== 0 && await this.#probeReady(boundPort)) {
        this.#port = boundPort;
        logStream.end();
        return boundPort;
      }
      if (earlyExit !== null) {
        logStream.end();
        throw new Error(`server process exited early (code=${earlyExit}) on attempt ${this.#attempt}; ` +
          `tail:\n${this.#tail.slice(-12).join("")}`);
      }
      await sleep(150);
    }
    logStream.end();
    await this.#kill();
    throw new Error(`server did not become ready within the bounded wait (attempt ${this.#attempt}); ` +
      `tail:\n${this.#tail.slice(-12).join("")}`);
  }

  async #probeReady(port) {
    try {
      const res = await fetch(`http://127.0.0.1:${port}/dark-forest/ready`,
        { signal: AbortSignal.timeout(1500) });
      return res.status === 200;
    } catch {
      return false;
    }
  }

  async #kill() {
    const child = this.#child;
    if (!child) return;
    this.#child = null;
    child.kill("SIGTERM");
    const code = await Promise.race([
      new Promise((resolve) => child.on("close", resolve)),
      sleep(10000).then(() => "timeout"),
    ]);
    if (code === "timeout") {
      child.kill("SIGKILL");
      await new Promise((resolve) => child.on("close", resolve));
    }
  }

  /** Graceful stop (IOApp shuts down on SIGTERM/SIGINT; finalizers release the pool). */
  async stop() {
    await this.#kill();
  }

  /**
   * Independent restart from the SAME classes and the SAME bound port, so browser
   * sockets die and reconnect to the same origin (claim-lifetime / stale-owner).
   */
  async restart() {
    const port = this.#port;
    if (port === 0) throw new Error("cannot restart: server was never bound");
    await this.#kill();
    await sleep(300); // let the OS release the loopback port
    this.#port = port;
    return this.start({ port });
  }
}

/** Parse a KEY=VALUE env file (the lifecycle pg.env). Never logged in full. */
function parseEnvFile(file) {
  const env = {};
  for (const line of fs.readFileSync(file, "utf8").split("\n")) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const idx = trimmed.indexOf("=");
    if (idx <= 0) continue;
    env[trimmed.slice(0, idx)] = trimmed.slice(idx + 1);
  }
  return env;
}

/**
 * Validate and normalize the sbt-exported classpath file: take the last
 * non-empty line that looks like a JVM classpath and rewrite the file to it,
 * so the spawn is exact. Called once per run by e2e/run's harness startup.
 */
export function validateClasspathFile(file) {
  const text = fs.readFileSync(file, "utf8");
  const candidates = text.split("\n").map((l) => l.trim())
    .filter((l) => l.includes(":") && (l.includes(".jar") || l.includes("/classes")));
  if (candidates.length === 0) {
    throw new Error(`server classpath file does not look like a JVM classpath: ${file}`);
  }
  const line = candidates[candidates.length - 1];
  fs.writeFileSync(file, line + "\n");
  return line;
}
