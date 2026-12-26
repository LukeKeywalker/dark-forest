// tools/reload/lifecycle-guard.test.mjs — ISOLATED PURE tests for
// tools/reload/lifecycle-guard.mjs AND the harness REAL teardown helpers
// (tools/reload/harness.mjs test surface). Temp dirs + FAKE lifecycle /
// fake child implementations ONLY: NEVER real project tracking, NEVER
// PostgreSQL, NEVER Docker, NEVER the network. Importing harness.mjs here
// NEVER starts the harness (the direct-invocation guard keeps main() behind
// `node tools/reload/harness.mjs`); the tests exercise the REAL helpers —
// never reimplementations.
//
// Mock-only grant command:
//   "$HOME/.nvm/versions/node/v24.22.3/bin/node" tools/reload/lifecycle-guard.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, writeFileSync, rmSync, symlinkSync,
         readFileSync, lstatSync, existsSync, openSync, closeSync } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";
import { createReloadPgGuard, copyRemovalAllowed } from "./lifecycle-guard.mjs";
import { __teardownTestSurface as T } from "./harness.mjs";
import { startServerJVM } from "./lib/server-jvm.mjs";
import { delay } from "./lib/wait.mjs";

let passed = 0;
let failures = 0;
// Every guard a test creates is registered here and closed DETERMINISTICALLY
// in the per-test finally below — NEVER left to process exit, and closed even
// when the test body throws (refusal / failure cases). close() is idempotent,
// so draining an already-released guard is a safe no-op (no double-close).
const activeGuards = [];
function makeGuard(opts) {
  const g = createReloadPgGuard(opts);
  activeGuards.push(g);
  return g;
}
async function test(name, fn) {
  try { await fn(); passed += 1; console.log(`ok - ${name}`); }
  catch (e) { failures += 1; console.log(`NOT ok - ${name}: ${e?.message ?? e}`); }
  finally {
    // Explicit deterministic descriptor cleanup for THIS test: every guard it
    // created is closed HERE (including when the body threw), not at exit.
    while (activeGuards.length > 0) {
      const g = activeGuards.pop();
      try { g.close(); } catch { /* this test already failed; best-effort */ }
    }
  }
}

// --- fake lifecycle factory (NEVER real Docker/PG) --------------------------
function fakeLifecycle({ stopImpl } = {}) {
  const calls = [];
  return {
    calls,
    stop() {
      calls.push("stop");
      if (stopImpl) stopImpl();
    },
  };
}

// Valid default-profile tracking (pg-lifecycle.sh writes EXACTLY these three
// fields for the default profile; VOLUME/BACKING are scale-only).
const RUN = "m1-20261223-091500-4242";
const ID64 = "a".repeat(64);
const validRunText = `NAME=df-m1-pg-${RUN}\nID=${ID64}\nRUN=${RUN}\n`;
const FAKE_ENV = "DF_PG_PASSWORD=fake-not-a-secret\n"; // fake; NEVER printed

function setup() {
  const root = tmp("df-guard-root-");
  const copy = tmp("df-guard-copy-");
  mkdirSync(path.join(copy, "target/verification"), { recursive: true });
  return { root, copy };
}
function cleanupDirs(...dirs) {
  for (const d of dirs) { try { rmSync(d, { recursive: true, force: true }); } catch {} }
}
// ALL fake test dirs (guard roots/copies + fake JVM socket dirs) are created
// through tmp() — isolated run-owned temp dirs, swept at completion EVEN on
// failures (explicit sweep + an exit-hook net). rmSync never follows symlinks
// (it removes the link itself) and only ever removes these OWN dirs — real
// tracking is never changed or inspected, and nothing outside them is rm'd.
const tempDirs = [];
function tmp(prefix) {
  const d = mkdtempSync(path.join(tmpdir(), prefix));
  tempDirs.push(d);
  return d;
}
function sweepTempDirs() {
  for (const d of tempDirs) { try { rmSync(d, { recursive: true, force: true }); } catch {} }
}
process.on("exit", sweepTempDirs); // net: even if a test throws unexpectedly
function armValid(g) {
  writeFileSync(g.pointers.copyRunPtr, validRunText);
  writeFileSync(g.pointers.copyEnvPtr, FAKE_ENV);
  const r = g.recordOwnedRun();
  assert.equal(r.ok, true, "valid default tracking must arm");
}

// ---------------------------------------------------------------- guard tests

await test("original-tree tracking refused: regular / symlink / dangling symlink (left alone)", async () => {
  for (const kind of ["regular", "symlink", "dangling"]) {
    const { root, copy } = setup();
    const vdir = path.join(root, "target/verification");
    mkdirSync(vdir, { recursive: true });
    const runPtr = path.join(vdir, "pg.run");
    if (kind === "regular") writeFileSync(runPtr, "x\n");
    if (kind === "symlink") {
      writeFileSync(path.join(root, "other"), "x");
      symlinkSync(path.join(root, "other"), runPtr);
    }
    if (kind === "dangling") symlinkSync(path.join(root, "nonexistent-target"), runPtr);
    const fc = fakeLifecycle();
    const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
    const r = g.refuseOriginalTreeTracking();
    assert.equal(r.ok, false, `${kind} original tracking must be refused`);
    assert.equal(fc.calls.length, 0, "lifecycle never invoked during refusal");
    assert(existsSync(runPtr) || lstatSync(runPtr), "pointer LEFT ALONE");
    cleanupDirs(root, copy);
  }
});

await test("pre-start copy refusal; arming captures identity WITHOUT echoing", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle();
  const lines = [];
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: (l) => lines.push(l) });
  assert.equal(g.refusePriorCopyTracking().ok, true, "fresh copy passes pre-start");
  writeFileSync(g.pointers.copyRunPtr, validRunText);
  writeFileSync(g.pointers.copyEnvPtr, FAKE_ENV);
  assert.equal(g.recordOwnedRun().ok, true, "valid default tracking arms");
  assert.equal(g.state().stopState, "pending");
  for (const l of lines) {
    assert(!l.includes(ID64), "container id must never be echoed");
    assert(!l.includes(RUN), "run id must never be echoed");
  }
  // One-shot: a second arm is refused (sticky), never re-armed.
  assert.equal(g.recordOwnedRun().ok, false);
  assert.equal(g.state().teardownFailed, true);
  cleanupDirs(root, copy);
});

await test("invalid pg.run shapes refuse to arm and PRESERVE state (no blind stop)", async () => {
  const cases = {
    "missing NAME": `ID=${ID64}\nRUN=${RUN}\n`,
    "wrong NAME (scale profile)": `NAME=df-m2-scale-pg-${RUN}\nID=${ID64}\nRUN=${RUN}\n`,
    "NAME not df-m1-pg-<RUN>": `NAME=df-m1-pg-other\nID=${ID64}\nRUN=${RUN}\n`,
    "scale field VOLUME": `NAME=df-m1-pg-${RUN}\nID=${ID64}\nRUN=${RUN}\nVOLUME=abc\n`,
    "scale field BACKING": `NAME=df-m1-pg-${RUN}\nID=${ID64}\nRUN=${RUN}\nBACKING=/x\n`,
    "extra unknown field": `NAME=df-m1-pg-${RUN}\nID=${ID64}\nRUN=${RUN}\nEXTRA=1\n`,
    "duplicate ID": `NAME=df-m1-pg-${RUN}\nID=${ID64}\nID=${ID64}\nRUN=${RUN}\n`,
    "duplicate NAME": `NAME=df-m1-pg-${RUN}\nNAME=df-m1-pg-${RUN}\nID=${ID64}\nRUN=${RUN}\n`,
    "missing RUN": `NAME=df-m1-pg-${RUN}\nID=${ID64}\n`,
    "malformed ID (3 chars)": `NAME=df-m1-pg-${RUN}\nID=abc\nRUN=${RUN}\n`,
    "malformed ID (13 hex)": `NAME=df-m1-pg-${RUN}\nID=${"a".repeat(13)}\nRUN=${RUN}\n`,
    "non-default RUN shape": `NAME=df-m1-pg-m1-20261223-091500\nID=${ID64}\nRUN=m1-20261223-091500\n`,
    "garbage line": `NAME=df-m1-pg-${RUN}\nID=${ID64}\nRUN=${RUN}\nGARBAGE\n`,
    "leading whitespace line": ` NAME=df-m1-pg-${RUN}\nID=${ID64}\nRUN=${RUN}\n`,
    "whitespace in value": `NAME=df-m1-pg-${RUN}\nID=${ID64} \nRUN=${RUN}\n`,
    "missing final newline": `NAME=df-m1-pg-${RUN}\nID=${ID64}\nRUN=${RUN}`,
    "double final newline": `NAME=df-m1-pg-${RUN}\nID=${ID64}\nRUN=${RUN}\n\n`,
    "blank line between fields": `NAME=df-m1-pg-${RUN}\n\nID=${ID64}\nRUN=${RUN}\n`,
    "CRLF line endings": `NAME=df-m1-pg-${RUN}\r\nID=${ID64}\r\nRUN=${RUN}\r\n`,
    "empty file": "",
  };
  for (const [name, text] of Object.entries(cases)) {
    const { root, copy } = setup();
    const fc = fakeLifecycle();
    const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
    writeFileSync(g.pointers.copyRunPtr, text);
    writeFileSync(g.pointers.copyEnvPtr, FAKE_ENV);
    const r = g.recordOwnedRun();
    assert.equal(r.ok, false, `${name}: must refuse to arm`);
    assert.equal(g.state().stopState, "failed", `${name}: sticky failed state`);
    assert.equal(g.state().teardownFailed, true, `${name}: sticky teardown failure`);
    const s = g.stopOwnedRunOnce();
    assert.equal(s.ok, false, `${name}: never a blind stop`);
    assert.equal(fc.calls.length, 0, `${name}: lifecycle never invoked`);
    // Invalid state is PRESERVED (pointer still there, contents intact).
    assert(existsSync(g.pointers.copyRunPtr), `${name}: tracking preserved`);
    assert.equal(readFileSync(g.pointers.copyRunPtr, "utf8"), text, `${name}: contents preserved`);
    cleanupDirs(root, copy);
  }
});

await test("symlinked / dangling / incomplete pointers refuse to arm (fail closed)", async () => {
  // pg.run symlinked to a file carrying the SAME valid content:
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  const target = path.join(copy, "elsewhere");
  writeFileSync(target, validRunText);
  symlinkSync(target, g.pointers.copyRunPtr);
  writeFileSync(g.pointers.copyEnvPtr, FAKE_ENV);
  assert.equal(g.recordOwnedRun().ok, false, "symlinked pg.run must refuse");
  assert.equal(g.state().teardownFailed, true);
  cleanupDirs(root, copy);
  // dangling pg.env + regular pg.run:
  const s2 = setup();
  const g2 = makeGuard({ root: s2.root, copyDir: s2.copy, lifecycle: fakeLifecycle(), log: () => {} });
  writeFileSync(g2.pointers.copyRunPtr, validRunText);
  symlinkSync(path.join(s2.copy, "nowhere"), g2.pointers.copyEnvPtr);
  assert.equal(g2.recordOwnedRun().ok, false, "dangling pg.env must refuse");
  cleanupDirs(s2.root, s2.copy);
  // incomplete pair (pg.env missing entirely):
  const s3 = setup();
  const g3 = makeGuard({ root: s3.root, copyDir: s3.copy, lifecycle: fakeLifecycle(), log: () => {} });
  writeFileSync(g3.pointers.copyRunPtr, validRunText);
  assert.equal(g3.recordOwnedRun().ok, false, "incomplete pair must refuse");
  cleanupDirs(s3.root, s3.copy);
});

await test("non-ENOENT stat failure fails CLOSED (unverifiable is never absent)", async () => {
  // Make `target` a REGULAR FILE in both trees: lstat(pg.run) then yields
  // ENOTDIR — a NON-ENOENT stat error. The guard must fail CLOSED (refuse),
  // never treat the unverifiable path as absent.
  const root = tmp("df-guard-root-");
  const copy = tmp("df-guard-copy-");
  writeFileSync(path.join(copy, "target"), "not a dir\n");
  writeFileSync(path.join(root, "target"), "not a dir\n");
  const fc = fakeLifecycle();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  assert.equal(g.refusePriorCopyTracking().ok, false, "copy: fail closed on stat error");
  assert.equal(g.refuseOriginalTreeTracking().ok, false, "original: fail closed on stat error");
  assert.equal(g.recordOwnedRun().ok, false, "arming fails closed on stat error");
  assert.equal(fc.calls.length, 0);
  cleanupDirs(root, copy);
});

// --- identity-checked PINNED env read (withOwnedEnvDescriptor) --------------
// The harness arms the guard LONG before it actually uses pg.env (the classpath
// export / sbt / watcher run in between). These fake-only tests prove the env
// read re-verifies the held pins IMMEDIATELY and fails closed on a replacement:
// the held descriptor prevents inode reuse, so a substituted pg.env is caught
// by identity (held fstat vs path lstat) and NEVER adopted.
await test("pinned env read: immediate replacement before env use fails closed (no adoption)", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle() });
  armValid(g);
  assert.equal(g.pinsOpen().env, true, "env descriptor held after arm");
  // Replace pg.env IMMEDIATELY before the env use: drop the path entry and
  // recreate it (a NEW inode). The held fd still references the ORIGINAL inode
  // (the kernel refuses inode reuse while it is held), so the identity re-check
  // must mismatch and refuse — never adopt the substituted file, never run the
  // caller's callback, never surface contents.
  rmSync(g.pointers.copyEnvPtr);
  writeFileSync(g.pointers.copyEnvPtr, "DF_PG_PASSWORD=replaced-not-a-secret\n");
  let callbackCalled = false;
  const r = g.withOwnedEnvDescriptor(() => { callbackCalled = true; return { value: "leak" }; });
  assert.equal(r.ok, false, "replacement before env use must refuse");
  assert.equal(callbackCalled, false, "callback must NOT run on a refused read");
  assert.equal(r.result, undefined, "no result (and never contents) on refusal");
  cleanupDirs(root, copy);
});

await test("pinned env read: held pins succeed and the callback receives the held fd", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle() });
  armValid(g);
  let receivedFd = null;
  const r = g.withOwnedEnvDescriptor((fd) => { receivedFd = fd; return { value: "read" }; });
  assert.equal(r.ok, true, "held pins must permit the pinned read");
  assert.equal(typeof receivedFd, "number", "callback must receive the held fd number");
  assert.equal(r.result.value, "read", "the callback result passes through untouched");
  cleanupDirs(root, copy);
});

await test("pinned env read: an UNARMED guard refuses (no descriptors, no callback)", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle() });
  // NOT armed — recordOwnedRun was never called, so no run/env descriptor is
  // held and the stop state is 'none'. The pinned read must refuse.
  let callbackCalled = false;
  const r = g.withOwnedEnvDescriptor(() => { callbackCalled = true; return { value: "leak" }; });
  assert.equal(r.ok, false, "unarmed guard must refuse the pinned env read");
  assert.equal(callbackCalled, false, "callback must not run when un-armed");
  cleanupDirs(root, copy);
});

await test("pinned env read: callback failure fails closed with a FIXED reason (arbitrary text never echoed)", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  armValid(g);
  // Arbitrary error text is NOT safe even truncated (a future callback could
  // embed contents): the guard NEVER echoes callback error text — only a fixed
  // reason, or a strict-shape allowlisted safeCode.
  const r = g.withOwnedEnvDescriptor(() => { throw new Error("synthetic content-free reason"); });
  assert.equal(r.ok, false, "a callback failure must fail closed");
  assert.equal(r.reason, "pinned env read callback failed (fail closed)",
    "the fixed fail-closed reason is used verbatim");
  assert.ok(!r.reason.includes("synthetic content-free reason"),
    "arbitrary callback text is NEVER echoed");
  cleanupDirs(root, copy);
});

await test("pinned env read: MALICIOUS fake error marker never leaks (message AND safeCode)", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  armValid(g);
  const MARKER = "DF_FAKE_MARKER_TOKEN=zz9-not-a-real-secret";
  // (1) A malicious error MESSAGE embedding a fake secret token + fake contents.
  const r1 = g.withOwnedEnvDescriptor(() => {
    throw new Error(`callback exploded: ${MARKER} — contents follow: DF_PG_PASSWORD=zz9-not-a-real-secret`);
  });
  assert.equal(r1.ok, false);
  assert.ok(!r1.reason.includes("DF_FAKE_MARKER_TOKEN"), "marker token never leaked via message");
  assert.ok(!r1.reason.includes("zz9-not-a-real-secret"), "fake secret never leaked via message");
  assert.equal(r1.reason, "pinned env read callback failed (fail closed)", "fixed reason verbatim");
  // (2) A MALICIOUS safeCode (fails the strict allowlist shape) is IGNORED.
  const r2 = g.withOwnedEnvDescriptor(() => {
    throw Object.assign(new Error(MARKER), { safeCode: `boom ${MARKER}` });
  });
  assert.equal(r2.ok, false);
  assert.ok(!r2.reason.includes("DF_FAKE_MARKER_TOKEN"), "marker token never leaked via safeCode");
  assert.equal(r2.reason, "pinned env read callback failed (fail closed)",
    "malformed safeCode is ignored; fixed reason verbatim");
  // (3) An OVER-LONG safeCode (exceeds the allowlist bound) is ignored too.
  const r3 = g.withOwnedEnvDescriptor(() => {
    throw Object.assign(new Error(MARKER), { safeCode: `a${"b".repeat(80)}` });
  });
  assert.equal(r3.ok, false);
  assert.equal(r3.reason, "pinned env read callback failed (fail closed)", "over-long safeCode ignored");
  // (4) A VALID-SHAPE but UNLISTED token is NOT in the FIXED pgenv_* allowlist
  // — ignored; the fixed reason is used verbatim (an arbitrary lowercase token
  // is NEVER trusted, however safe-looking).
  const r4 = g.withOwnedEnvDescriptor(() => {
    throw Object.assign(new Error(MARKER), { safeCode: "secret_marker_not_allowed" });
  });
  assert.equal(r4.ok, false);
  assert.ok(!r4.reason.includes("secret_marker_not_allowed"), "unlisted token never echoed");
  assert.equal(r4.reason, "pinned env read callback failed (fail closed)", "fixed reason verbatim");
  // (5) A GETTER safeCode is NEVER invoked (no arbitrary code runs, nothing
  // leaks): the guard reads only an OWN DATA property via
  // getOwnPropertyDescriptor — an accessor is ignored even if it would return
  // an allowlisted-looking value.
  let getterInvoked = false;
  const r5 = g.withOwnedEnvDescriptor(() => {
    const e = new Error(MARKER);
    Object.defineProperty(e, "safeCode", {
      enumerable: true,
      get() { getterInvoked = true; return "pgenv_bad_port"; },
    });
    throw e;
  });
  assert.equal(r5.ok, false);
  assert.equal(getterInvoked, false, "the getter must NEVER be invoked");
  assert.equal(r5.reason, "pinned env read callback failed (fail closed)", "fixed reason verbatim");
  assert.ok(!r5.reason.includes("pgenv_bad_port"), "a getter-surfaced code is never trusted");
  cleanupDirs(root, copy);
});

await test("pinned env read: allowlisted safeCode IS surfaced (strict shape only)", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  armValid(g);
  const r = g.withOwnedEnvDescriptor(() => {
    throw Object.assign(new Error("internal detail never echoed"), { safeCode: "pgenv_malformed_line" });
  });
  assert.equal(r.ok, false);
  assert.equal(r.reason, "pinned env read callback failed (fail closed): code pgenv_malformed_line",
    "allowlisted safeCode surfaced with the fixed reason");
  assert.ok(!r.reason.includes("internal detail never echoed"), "callback message still never echoed");
  cleanupDirs(root, copy);
});

await test("pinned env read: callback failure is STICKY yet the verified PG still gets EXACTLY ONE safe stop", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle({ stopImpl: () => {
    // the fake helper clears tracking on success (as pg-lifecycle.sh does):
    rmSync(path.join(copy, "target/verification/pg.run"), { force: true });
    rmSync(path.join(copy, "target/verification/pg.env"), { force: true });
  } });
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  const r = g.withOwnedEnvDescriptor(() => { throw new Error("fake validation failure"); });
  assert.equal(r.ok, false);
  // STICKY verdict latch ...
  assert.equal(g.state().teardownFailed, true, "callback failure latches sticky teardown failure");
  // ... but the run is still 'pending': the verified PG still receives its stop.
  assert.equal(g.state().stopState, "pending", "stop state stays pending after a callback failure");
  const s1 = g.stopOwnedRunOnce();
  assert.equal(s1.ok, true, "the verified PG still receives exactly one safe stop");
  assert.equal(fc.calls.length, 1, "exactly ONE lifecycle stop");
  const s2 = g.stopOwnedRunOnce();
  assert.equal(s2.ok, true, "repeat stop is a no-op verdict");
  assert.equal(fc.calls.length, 1, "never repeated");
  // Sticky is NEVER reset by the successful stop; the copy is PRESERVED.
  assert.equal(g.state().teardownFailed, true, "sticky failure never reset");
  assert.equal(copyRemovalAllowed(g.state()), false, "sticky failure preserves the copy");
  assert.equal(g.verifyRemovable().ok, false, "removal refused under sticky failure");
  assert.ok(existsSync(copy), "the run-owned copy directory is preserved");
  cleanupDirs(root, copy);
});

await test("ambiguous same-tick replacement after a sticky env failure PRESERVES the copy (no stop, no removal)", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  // Sticky callback failure latches the verdict ...
  const r = g.withOwnedEnvDescriptor(() => { throw new Error("fake failure"); });
  assert.equal(r.ok, false);
  // ... then an AMBIGUOUS replacement of pg.env (byte-identical, new inode):
  // the held descriptor defeats it — no adoption, no stop of unverified state.
  const envText = readFileSync(g.pointers.copyEnvPtr, "utf8");
  rmSync(g.pointers.copyEnvPtr);
  writeFileSync(g.pointers.copyEnvPtr, envText);
  const s = g.stopOwnedRunOnce();
  assert.equal(s.ok, false, "replaced pointer: stop refused (no adoption)");
  assert.equal(g.state().stopState, "failed", "ambiguous replacement fails sticky");
  assert.equal(fc.calls.length, 0, "the lifecycle helper is NEVER invoked for unverified state");
  assert.ok(existsSync(g.pointers.copyEnvPtr), "pointer KEPT");
  assert.equal(copyRemovalAllowed(g.state()), false, "ambiguous state preserves the copy");
  assert.equal(g.verifyRemovable().ok, false, "removal refused");
  cleanupDirs(root, copy);
});

await test("pinned env read: immediate byte-IDENTICAL same-tick replacement is still refused (same-pin negative)", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  armValid(g);
  // The harsher same-pin case: delete + recreate pg.env with BYTE-IDENTICAL
  // contents within the same tick. Content checks cannot catch this; only the
  // held-descriptor identity (fstat vs lstat) can — and it must refuse.
  const envText = readFileSync(g.pointers.copyEnvPtr, "utf8");
  rmSync(g.pointers.copyEnvPtr);
  writeFileSync(g.pointers.copyEnvPtr, envText);
  let callbackCalled = false;
  const r = g.withOwnedEnvDescriptor(() => { callbackCalled = true; return null; });
  assert.equal(r.ok, false, "byte-identical same-tick replacement must refuse");
  assert.equal(callbackCalled, false, "callback must NOT run");
  assert.ok(r.reason.includes("identity mismatch"), "safe identity-mismatch reason");
  cleanupDirs(root, copy);
});

// --- strict pg.env validation (readPgEnvPinned via the harness test surface) --
// Fake-only tests proving the pinned env reader REJECTS any deviation from the
// pg-lifecycle.sh write_env contract: malformed lines, duplicate keys, non-helper
// keys, missing/empty required keys, non-loopback host, invalid port, and
// URL/host/port/db mismatch. A fake guard hands the callback a REAL held fd; the
// harness callback parses + validates. Error messages name a KEY only — never a
// value — so nothing secret is ever surfaced.
const PG_ENV_NL = String.fromCharCode(10);
const VALID_PG_ENV = [
  "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest",
  "DF_PG_HOST=127.0.0.1",
  "DF_PG_PORT=5432",
  "DF_PG_USER=darkforest",
  "DF_PG_PASSWORD=synthetic-not-a-secret",
  "DF_PG_DB=darkforest",
];
function writePgEnvFile(lines) {
  const dir = mkdtempSync(path.join(tmpdir(), "df-pgenv-"));
  const envPath = path.join(dir, "pg.env");
  writeFileSync(envPath, lines.join(PG_ENV_NL) + PG_ENV_NL);
  return { envPath, cleanup: () => rmSync(dir, { recursive: true, force: true }) };
}
function fakeEnvGuard(envPath) {
  return {
    withOwnedEnvDescriptor(cb) {
      const fd = openSync(envPath, "r");
      try { return { ok: true, result: cb(fd) }; }
      catch (e) { return { ok: false, reason: e.message }; }
      finally { closeSync(fd); }
    },
  };
}

await test("strict pg.env: a fully valid write_env-shaped file is accepted", async () => {
  const { envPath, cleanup } = writePgEnvFile(VALID_PG_ENV);
  const props = T.readPgEnvPinned(fakeEnvGuard(envPath));
  assert.equal(props.DF_PG_HOST, "127.0.0.1");
  assert.equal(props.DF_PG_PORT, "5432");
  assert.equal(props.DF_PG_DB, "darkforest");
  cleanup();
});

await test("strict pg.env: malformed line (no '=') is rejected", async () => {
  const { envPath, cleanup } =
    writePgEnvFile([...VALID_PG_ENV.slice(0, 2), "GARBAGE LINE", ...VALID_PG_ENV.slice(2)]);
  assert.throws(() => T.readPgEnvPinned(fakeEnvGuard(envPath)), /malformed line/);
  cleanup();
});

await test("strict pg.env: duplicate key is rejected", async () => {
  const { envPath, cleanup } = writePgEnvFile([...VALID_PG_ENV, "DF_PG_HOST=10.0.0.1"]);
  assert.throws(() => T.readPgEnvPinned(fakeEnvGuard(envPath)), /duplicate key/);
  cleanup();
});

await test("strict pg.env: non-helper key is rejected", async () => {
  const { envPath, cleanup } = writePgEnvFile([...VALID_PG_ENV, "DF_EXTRA=oops"]);
  assert.throws(() => T.readPgEnvPinned(fakeEnvGuard(envPath)), /non-helper key/);
  cleanup();
});

await test("strict pg.env: missing required key is rejected", async () => {
  const { envPath, cleanup } =
    writePgEnvFile(VALID_PG_ENV.filter((l) => !l.startsWith("DF_PG_DB=")));
  assert.throws(() => T.readPgEnvPinned(fakeEnvGuard(envPath)), /missing or empty required helper key/);
  cleanup();
});

await test("strict pg.env: empty required key is rejected", async () => {
  const { envPath, cleanup } = writePgEnvFile(
    VALID_PG_ENV.map((l) => (l.startsWith("DF_PG_USER=") ? "DF_PG_USER=" : l)));
  assert.throws(() => T.readPgEnvPinned(fakeEnvGuard(envPath)), /missing or empty required helper key/);
  cleanup();
});

await test("strict pg.env: non-loopback host is rejected", async () => {
  const { envPath, cleanup } = writePgEnvFile(
    VALID_PG_ENV.map((l) => (l.startsWith("DF_PG_HOST=") ? "DF_PG_HOST=10.0.0.1" : l)));
  assert.throws(() => T.readPgEnvPinned(fakeEnvGuard(envPath)), /loopback 127\.0\.0\.1/);
  cleanup();
});

await test("strict pg.env: invalid port is rejected", async () => {
  const { envPath, cleanup } = writePgEnvFile(
    VALID_PG_ENV.map((l) => (l.startsWith("DF_PG_PORT=") ? "DF_PG_PORT=99999" : l)));
  assert.throws(() => T.readPgEnvPinned(fakeEnvGuard(envPath)), /valid port/);
  cleanup();
});

await test("strict pg.env: URL/host/port/db mismatch is rejected", async () => {
  const { envPath, cleanup } = writePgEnvFile(
    VALID_PG_ENV.map((l) => (l.startsWith("DF_PG_URL=")
      ? "DF_PG_URL=jdbc:postgresql://127.0.0.1:6543/darkforest" : l)));
  assert.throws(() => T.readPgEnvPinned(fakeEnvGuard(envPath)), /does not match the loopback/);
  cleanup();
});

await test("same-run one-shot success: stop verifies, never repeats, id exposed only pending", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle({ stopImpl: () => {
    // the fake helper clears tracking on success (as pg-lifecycle.sh does):
    rmSync(path.join(copy, "target/verification/pg.run"), { force: true });
    rmSync(path.join(copy, "target/verification/pg.env"), { force: true });
  } });
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  assert.equal(g.ownedRunId(), null, "no id before arming");
  armValid(g);
  assert.equal(g.ownedRunId(), ID64, "guard-verified id available while pending");
  const s1 = g.stopOwnedRunOnce();
  assert.equal(s1.ok, true);
  assert.equal(fc.calls.length, 1, "exactly ONE lifecycle stop");
  assert.equal(g.state().stopState, "done");
  const s2 = g.stopOwnedRunOnce();
  assert.equal(s2.ok, true, "repeat call is a no-op verdict, not a second stop");
  assert.equal(fc.calls.length, 1, "never repeated");
  assert.equal(g.ownedRunId(), null, "id not exposed outside pending");
  assert.equal(g.verifyRemovable().ok, true, "clean teardown => removable");
  cleanupDirs(root, copy);
});

await test("failed / timed-out lifecycle stop is STICKY (pointer kept, no retry)", async () => {
  for (const [name, code] of [["failure", "ESTOPFAIL"], ["timeout", "ETIMEDOUT"]]) {
    const { root, copy } = setup();
    const fc = fakeLifecycle({ stopImpl: () => {
      const e = new Error("docker-ish body MUST NOT BE ECHOED");
      e.code = code;
      throw e;
    } });
    const lines = [];
    const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: (l) => lines.push(l) });
    armValid(g);
    const s = g.stopOwnedRunOnce();
    assert.equal(s.ok, false, `${name}: stop fails`);
    assert.equal(g.state().stopState, "failed");
    assert.equal(g.state().teardownFailed, true, `${name}: sticky`);
    assert.equal(fc.calls.length, 1, `${name}: exactly one attempt`);
    const s2 = g.stopOwnedRunOnce();
    assert.equal(s2.ok, false, `${name}: never retried`);
    assert.equal(fc.calls.length, 1, `${name}: never retried (2)`);
    assert(existsSync(g.pointers.copyRunPtr), `${name}: pointer KEPT`);
    for (const l of lines) assert(!l.includes("MUST NOT BE ECHOED"), "error body never echoed");
    assert.equal(copyRemovalAllowed(g.state()), false, "uncertain teardown preserves copy");
    assert.equal(g.verifyRemovable().ok, false, "removal refused on sticky failure");
    cleanupDirs(root, copy);
  }
});

await test("remaining tracking (incl. dangling symlink) after 'success' fails closed", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle({ stopImpl: () => {
    rmSync(path.join(copy, "target/verification/pg.run"), { force: true });
    rmSync(path.join(copy, "target/verification/pg.env"), { force: true });
    symlinkSync(path.join(copy, "gone"), path.join(copy, "target/verification/pg.run"));
  } });
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  const s = g.stopOwnedRunOnce();
  assert.equal(s.ok, false, "dangling symlink remaining must fail closed");
  assert.equal(g.state().stopState, "failed");
  assert.equal(lstatSync(g.pointers.copyRunPtr).isSymbolicLink(), true, "pointer KEPT (symlink)");
  assert.equal(copyRemovalAllowed(g.state()), false, "uncertain teardown preserves copy");
  cleanupDirs(root, copy);
});

// ------------------------------------------------- replacement / identity tests

await test("pointer REPLACED with IDENTICAL contents is refused (lifetime-pinned open descriptor — inode reuse cannot defeat it)", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  // Replace pg.run with byte-identical content IMMEDIATELY (same tick). The
  // guard holds a lifetime-pinned OPEN descriptor on the pointer: the kernel
  // cannot reuse an inode that is still held open, so a delete+recreate — even
  // one landing on the same inode number with identical contents and identical
  // coarse-clock timestamps — yields a DIFFERENT inode at the path and is
  // caught by the fstat-vs-lstat re-check. No delay is needed or allowed.
  rmSync(g.pointers.copyRunPtr);
  writeFileSync(g.pointers.copyRunPtr, validRunText);
  const s = g.stopOwnedRunOnce();
  assert.equal(s.ok, false, "same-contents replacement must be refused");
  assert.equal(fc.calls.length, 0, "lifecycle never invoked on refusal");
  assert.equal(g.state().stopState, "failed");
  assert.equal(g.state().teardownFailed, true, "sticky");
  cleanupDirs(root, copy);
  // Same for pg.env (type-checked, contents never read, identity pinned):
  const s2 = setup();
  const g2 = makeGuard({ root: s2.root, copyDir: s2.copy, lifecycle: fakeLifecycle(), log: () => {} });
  armValid(g2);
  rmSync(g2.pointers.copyEnvPtr);
  writeFileSync(g2.pointers.copyEnvPtr, FAKE_ENV); // identical recreation
  assert.equal(g2.stopOwnedRunOnce().ok, false, "pg.env same-contents replacement must be refused");
  cleanupDirs(s2.root, s2.copy);
});

await test("symlink tracking with the SAME id is refused (no adoption)", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  // Replace pg.run with a SYMLINK whose target carries the SAME id:
  const target = path.join(copy, "same-id-target");
  writeFileSync(target, validRunText);
  rmSync(g.pointers.copyRunPtr);
  symlinkSync(target, g.pointers.copyRunPtr);
  const s = g.stopOwnedRunOnce();
  assert.equal(s.ok, false, "symlinked same-id tracking must be refused");
  assert.equal(fc.calls.length, 0);
  assert.equal(g.state().teardownFailed, true);
  cleanupDirs(root, copy);
});

await test("copied-state replacement (copy dir swapped) refuses stop AND removal", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  // Swap the copy directory itself (same path; delete+recreate CAN reuse the
  // inode number) and recreate the tracking inside it — the guard pinned the
  // ORIGINAL identity via a lifetime-pinned open descriptor:
  rmSync(copy, { recursive: true, force: true });
  mkdirSync(path.join(copy, "target/verification"), { recursive: true });
  writeFileSync(g.pointers.copyRunPtr, validRunText);
  writeFileSync(g.pointers.copyEnvPtr, FAKE_ENV);
  const s = g.stopOwnedRunOnce();
  assert.equal(s.ok, false, "swapped copy dir must refuse stop");
  assert.equal(fc.calls.length, 0);
  assert.equal(g.verifyRemovable().ok, false, "swapped copy dir must refuse removal");
  cleanupDirs(root, copy);
});

await test("verifyRemovable re-checks copy identity immediately before rm", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle({ stopImpl: () => {
    rmSync(path.join(copy, "target/verification/pg.run"), { force: true });
    rmSync(path.join(copy, "target/verification/pg.env"), { force: true });
  } });
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  assert.equal(g.stopOwnedRunOnce().ok, true);
  assert.equal(g.verifyRemovable().ok, true, "clean + same identity => removable");
  // Swap the copy directory AFTER a clean stop (same path; delete+recreate
  // CAN reuse the inode number — the held directory descriptor catches it):
  rmSync(copy, { recursive: true, force: true });
  mkdirSync(copy, { recursive: true });
  assert.equal(g.verifyRemovable().ok, false, "path substitution must refuse removal");
  cleanupDirs(root, copy);
  // Same-contents recreation of the copy dir after a CLEAN stop: removal is
  // still refused (the held directory descriptor catches the recreation).
  const s2 = setup();
  const fc2 = fakeLifecycle({ stopImpl: () => {
    rmSync(path.join(s2.copy, "target/verification/pg.run"), { force: true });
    rmSync(path.join(s2.copy, "target/verification/pg.env"), { force: true });
  } });
  const g2 = makeGuard({ root: s2.root, copyDir: s2.copy, lifecycle: fc2, log: () => {} });
  armValid(g2);
  assert.equal(g2.stopOwnedRunOnce().ok, true);
  rmSync(s2.copy, { recursive: true, force: true });
  mkdirSync(s2.copy, { recursive: true }); // identical-path recreation
  assert.equal(g2.verifyRemovable().ok, false, "same-contents dir recreation must refuse removal");
  cleanupDirs(s2.root, s2.copy);
});

await test("verifyRemovable refuses LATE tracking appearing after a clean stop", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle({ stopImpl: () => {
    rmSync(path.join(copy, "target/verification/pg.run"), { force: true });
    rmSync(path.join(copy, "target/verification/pg.env"), { force: true });
  } });
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  assert.equal(g.stopOwnedRunOnce().ok, true);
  // Another process writes tracking into the copy AFTER the clean stop:
  writeFileSync(g.pointers.copyRunPtr, "late\n");
  assert.equal(g.verifyRemovable().ok, false, "late tracking must refuse removal");
  cleanupDirs(root, copy);
});

await test("concurrent stop callers: exactly ONE lifecycle attempt (one-shot)", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle({ stopImpl: () => {
    rmSync(path.join(copy, "target/verification/pg.run"), { force: true });
    rmSync(path.join(copy, "target/verification/pg.env"), { force: true });
  } });
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  // Fire two concurrent stop calls: the state machine marks 'attempted'
  // synchronously, so the second caller can NEVER repeat the stop.
  const p1 = Promise.resolve().then(() => g.stopOwnedRunOnce());
  const p2 = Promise.resolve().then(() => g.stopOwnedRunOnce());
  const [r1, r2] = await Promise.all([p1, p2]);
  assert.equal(fc.calls.length, 1, "exactly one lifecycle stop under concurrency");
  assert.equal(r1.ok || r2.ok, true, "one caller gets the stop verdict");
  assert.equal(g.state().stopState, "done");
  cleanupDirs(root, copy);
});

await test("ownedRunId: guard-verified only; null on ANY replacement/loss", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  assert.equal(g.ownedRunId(), null, "null before arming");
  armValid(g);
  assert.equal(g.ownedRunId(), ID64, "verified while pending");
  // Symlink carrying the SAME id:
  const target = path.join(copy, "same-id");
  writeFileSync(target, validRunText);
  rmSync(g.pointers.copyRunPtr);
  symlinkSync(target, g.pointers.copyRunPtr);
  assert.equal(g.ownedRunId(), null, "symlinked same-id => null (fail closed)");
  // Regular file, same contents, new inode (immediate — same tick):
  rmSync(g.pointers.copyRunPtr);
  writeFileSync(g.pointers.copyRunPtr, validRunText);
  assert.equal(g.ownedRunId(), null, "same-contents replacement => null (dev/ino pin)");
  cleanupDirs(root, copy);
});

await test("copyRemovalAllowed pure matrix (fail-closed for every non-done state)", async () => {
  assert.equal(copyRemovalAllowed({ stopState: "done", teardownFailed: false }), true);
  assert.equal(copyRemovalAllowed({ stopState: "done", teardownFailed: true }), false);
  for (const s of ["none", "pending", "attempted", "failed"]) {
    assert.equal(copyRemovalAllowed({ stopState: s, teardownFailed: false }), false,
      `${s} must preserve the copy`);
    assert.equal(copyRemovalAllowed({ stopState: s, teardownFailed: true }), false,
      `${s} + sticky must preserve`);
  }
});

await test("construction contract: absolute roots + lifecycle function required", async () => {
  assert.throws(() => makeGuard({ root: "rel", copyDir: "/abs", lifecycle: { stop() {} } }));
  assert.throws(() => makeGuard({ root: "/abs", copyDir: "rel", lifecycle: { stop() {} } }));
  assert.throws(() => makeGuard({ root: "/abs", copyDir: "/abs2", lifecycle: null }));
  assert.throws(() => makeGuard({ root: "/abs", copyDir: "/abs2", lifecycle: {} }));
});

// ------------------------- lifetime-pinned descriptor / close / failure tests

await test("lifetime pins held while armed; close() releases idempotently (no double-close)", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  // The copy-directory descriptor is pinned at CONSTRUCTION (owned creation,
  // before any copy/start); the pointer descriptors are pinned at arm.
  assert.deepEqual(g.pinsOpen(), { dir: true, run: false, env: false });
  armValid(g);
  // Arming adds the two pointer descriptors on top of the held directory one.
  assert.deepEqual(g.pinsOpen(), { dir: true, run: true, env: true });
  // Explicit release; idempotent — a second close never double-closes / throws.
  g.close();
  assert.deepEqual(g.pinsOpen(), { dir: false, run: false, env: false });
  g.close();
  assert.deepEqual(g.pinsOpen(), { dir: false, run: false, env: false });
  // After release the identity operations fail CLOSED (no pin to verify against).
  assert.equal(g.ownedRunId(), null);
  cleanupDirs(root, copy);
});

await test("re-arming is refused and releases the held descriptors (no fd leak)", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  armValid(g);
  assert.deepEqual(g.pinsOpen(), { dir: true, run: true, env: true });
  const second = g.recordOwnedRun(); // one-shot: a second arm is refused
  assert.equal(second.ok, false);
  assert.equal(g.state().stopState, "failed");
  assert.equal(g.state().teardownFailed, true);
  // The sticky refusal released every held descriptor.
  assert.deepEqual(g.pinsOpen(), { dir: false, run: false, env: false });
  cleanupDirs(root, copy);
});

await test("initial arming failure AFTER opening pins releases them (no fd leak)", async () => {
  const { root, copy } = setup();
  // Regular-file pointers that pass the pre-checks but fail the strict pg.run
  // parse — so the attempt OPENS the descriptors and then must release them.
  writeFileSync(path.join(copy, "target/verification/pg.run"), "NOT-A-VALID-TRACKING\n");
  writeFileSync(path.join(copy, "target/verification/pg.env"), FAKE_ENV);
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  const r = g.recordOwnedRun();
  assert.equal(r.ok, false);
  assert.equal(g.state().stopState, "failed");
  // Descriptors opened during the failed attempt were released.
  assert.deepEqual(g.pinsOpen(), { dir: false, run: false, env: false });
  cleanupDirs(root, copy);
});

await test("sticky stop failure releases the held descriptors", async () => {
  const { root, copy } = setup();
  const fc = fakeLifecycle({ stopImpl: () => { throw new Error("boom"); } });
  const g = makeGuard({ root, copyDir: copy, lifecycle: fc, log: () => {} });
  armValid(g);
  assert.deepEqual(g.pinsOpen(), { dir: true, run: true, env: true });
  const s = g.stopOwnedRunOnce();
  assert.equal(s.ok, false);
  assert.equal(g.state().stopState, "failed");
  assert.equal(g.state().teardownFailed, true);
  // The sticky stop failure released every held descriptor.
  assert.deepEqual(g.pinsOpen(), { dir: false, run: false, env: false });
  cleanupDirs(root, copy);
});

// ------------------------------------------- harness REAL-helper tests (B)

await test("immediate pre-start copy-dir replacement is refused by the pre-start checkpoint (no delay)", async () => {
  const { root, copy } = setup();
  const g = makeGuard({ root, copyDir: copy, lifecycle: fakeLifecycle(), log: () => {} });
  // IMMEDIATE (same tick, NO delay) replacement of the copy dir BEFORE any
  // start/arm. The held O_DIRECTORY descriptor makes the kernel refuse inode
  // reuse, so the fresh dir is a DIFFERENT inode => detected, clock-free.
  rmSync(copy, { recursive: true, force: true });
  mkdirSync(path.join(copy, "target/verification"), { recursive: true });
  writeFileSync(g.pointers.copyRunPtr, validRunText);
  writeFileSync(g.pointers.copyEnvPtr, FAKE_ENV);
  // The PRE-COPY / PRE-START checkpoint must refuse the replacement ...
  const chk = g.verifyOwnedCopyDir();
  assert.equal(chk.ok, false, "pre-start copy-dir replacement must be refused");
  // ... and arming must refuse too (the dir pin no longer holds; no adoption).
  const armed = g.recordOwnedRun();
  assert.equal(armed.ok, false, "recordOwnedRun must refuse after a pre-start dir replacement");
  assert.equal(g.state().stopState, "failed", "pre-start dir replacement must fail closed (sticky)");
});

await test("construction with an UNPINNABLE copy dir (symlink) holds NO descriptor (O_NOFOLLOW; no fd leak)", async () => {
  const { root } = setup();
  const realCopy = tmp("df-guard-realcopy-");
  const linkCopy = path.join(root, "copy-link");
  symlinkSync(realCopy, linkCopy);
  const g = makeGuard({ root, copyDir: linkCopy, lifecycle: fakeLifecycle(), log: () => {} });
  // openDirPin uses O_NOFOLLOW | O_DIRECTORY: a symlinked copy dir is NOT
  // pinned (no descriptor held) — the constructor leaks no fd on this fail.
  assert.deepEqual(g.pinsOpen(), { dir: false, run: false, env: false },
    "symlinked copy dir must NOT be pinned (O_NOFOLLOW)");
  // close() on a never-pinned guard is a safe, idempotent no-op.
  g.close();
  assert.deepEqual(g.pinsOpen(), { dir: false, run: false, env: false },
    "close() on an unpinned guard must be a safe no-op");
});

await test("HARNESS import is INERT: no temp copy, no real guard, no runtime handlers", async () => {
  // Importing harness.mjs (done at the top of this file) must NOT allocate a
  // run-owned temp copy, NOT create a real pg guard tied to the real tree,
  // and NOT install runtime signal/unhandled handlers — the direct-invocation
  // gate keeps ALL of that behind `node tools/reload/harness.mjs`.
  assert.equal(T.copyDir, null, "import must not allocate a temp copy");
  assert.equal(T.pgGuard, null, "import must not create a real pg guard");
  assert.equal(process.listenerCount("SIGINT"), 0, "no SIGINT handler on import");
  assert.equal(process.listenerCount("SIGTERM"), 0, "no SIGTERM handler on import");
  assert.equal(process.listenerCount("uncaughtException"), 0, "no uncaughtException handler on import");
  assert.equal(process.listenerCount("unhandledRejection"), 0, "no unhandledRejection handler on import");
  // log()/markTeardown on the imported path perform NO real-tree IO (evidence
  // writing is gated off): sticky bookkeeping still works, console-only.
  const before = T.teardownFailures;
  T.markTeardown("inert-import probe");
  assert.equal(T.teardownFailures, before + 1, "sticky bookkeeping works without real IO");
});

await test("HARNESS: sticky child failure via stopChildProc (bounded, fake child)", async () => {
  const before = T.teardownFailures;
  const beforeF = T.failures;
  // Fake child that NEVER exits: SIGTERM bound -> SIGKILL -> sticky orphan.
  const stubborn = {
    exitCode: null, signalCode: null, kills: [],
    once() {},
    kill(sig) { this.kills.push(sig); },
  };
  await T.stopChildProc("fake-stubborn", stubborn, 30, 30);
  assert.deepEqual(stubborn.kills, ["SIGTERM", "SIGKILL"], "bounded escalation");
  assert.equal(T.teardownFailures, before + 1, "sticky failure recorded");
  assert.equal(T.failures, beforeF + 1, "failures incremented (exit will be nonzero)");
  // Fake child exiting cleanly on SIGTERM: no sticky failure, no escalation.
  const before2 = T.teardownFailures;
  const cbs = [];
  const clean = {
    exitCode: null, signalCode: null, kills: [],
    once(_ev, cb) { cbs.push(cb); },
    kill(sig) {
      this.kills.push(sig);
      if (sig === "SIGTERM") {
        setImmediate(() => { this.exitCode = 0; for (const cb of cbs) cb(0, null); });
      }
    },
  };
  await T.stopChildProc("fake-clean", clean, 500, 100);
  assert.deepEqual(clean.kills, ["SIGTERM"], "clean exit observed; no escalation");
  assert.equal(T.teardownFailures, before2, "no sticky failure on clean exit");
});

await test("HARNESS: safeErrorSummary carries no raw stacks/bodies", async () => {
  const foreign = new Error("docker inspect failed:\nSECRET=fake-private-body\nstackline");
  foreign.code = "ECHILD";
  foreign.stack = "Error: SECRET=fake-private-body\n    at /secret/path";
  const s = T.safeErrorSummary(foreign);
  assert(!s.includes("SECRET"), "no error bodies");
  assert(!s.includes("fake-private-body"), "no private bodies");
  assert(!s.includes("/secret/path"), "no raw stacks/paths");
  assert(s.includes("ECHILD"), "bounded code kept");
  const auth = new Error("bounded harness-authored reason");
  auth.harnessAssert = true;
  assert.equal(T.safeErrorSummary(auth), "bounded harness-authored reason", "assertion reasons kept");
});

await test("HARNESS: shared cleanup promise (concurrent + idempotent + spawn barrier)", async () => {
  const p1 = T.cleanupOnce();
  const p2 = T.cleanupOnce();
  assert.equal(p1, p2, "concurrent callers share the SAME promise");
  await p1;
  assert.equal(T.teardownStarted, true, "teardown barrier set synchronously");
  // After settle: the SAME promise is returned (never re-run, never a second stop).
  assert.equal(T.cleanupOnce(), p1, "idempotent after settle");
  // Spawn barrier: an interrupted/unhandled flow cannot spawn after cleanup.
  assert.throws(() => T.assertNotTearingDown("spawn a child"), /teardown already started/);
});

await test("HARNESS: summary exit — 10/10 green STILL fails on sticky teardown", async () => {
  const mkChecks = () => {
    const out = [];
    for (let i = 1; i <= 10; i++) {
      out.push({ id: `c${i}`, name: `n${i}`, passed: true, evidence: { ok: true }, error: null });
    }
    return out;
  };
  const base = { runId: "test-run", generatedAt: "2026-12-23T00:00:00.000Z", copyDir: "/tmp/x" };
  // Clean run: exit 0.
  const s1 = T.buildSummary({ ...base, checks: mkChecks(), teardownFailures: 0,
    guardState: { stopState: "done", teardownFailed: false }, copyPreserved: false, failures: 0 });
  assert.equal(s1.teardownFailed, false);
  assert.equal(s1.exitCode, 0);
  assert.equal(s1.failed, 0);
  assert.equal(s1.skipped, 0);
  assert.equal(s1.inventory.complete, true);
  // Sticky CHILD failure with 10/10 green: exit MUST be nonzero.
  const s2 = T.buildSummary({ ...base, checks: mkChecks(), teardownFailures: 1,
    guardState: { stopState: "done", teardownFailed: false }, copyPreserved: true, failures: 1 });
  assert.equal(s2.teardownFailed, true, "10/10 green + sticky teardown => FAILED");
  assert.equal(s2.exitCode, 1);
  assert.equal(s2.teardown.copyDir, "/tmp/x", "safe path reported");
  // Guard-only failure propagates too.
  const s3 = T.buildSummary({ ...base, checks: mkChecks(), teardownFailures: 0,
    guardState: { stopState: "failed", teardownFailed: true }, copyPreserved: true, failures: 1 });
  assert.equal(s3.teardownFailed, true);
  assert.equal(s3.exitCode, 1);
  // Inventory: missing c10 detected.
  const s4 = T.buildSummary({ ...base, checks: mkChecks().slice(0, 9), teardownFailures: 0,
    guardState: { stopState: "done", teardownFailed: false }, copyPreserved: false, failures: 1 });
  assert.deepEqual(s4.inventory.missing, ["c10"]);
  assert.equal(s4.inventory.complete, false);
  // Skipped evidence never counts as a pass.
  const skippedChecks = mkChecks();
  skippedChecks[3].evidence = { skipped: true };
  const s5 = T.buildSummary({ ...base, checks: skippedChecks, teardownFailures: 0,
    guardState: { stopState: "done", teardownFailed: false }, copyPreserved: false, failures: 1 });
  assert.equal(s5.passed, 9, "skipped evidence never counts as a pass");
  assert.equal(s5.skipped, 1);
  // Exit decision helper.
  assert.equal(T.exitCodeForFailures(0), 0);
  assert.equal(T.exitCodeForFailures(1), 1);
  assert.equal(T.exitCodeForFailures(7), 1);
});

await test("HARNESS: evidence write failures are STICKY/nonzero (console-only, no recursion)", async () => {
  const beforeF = T.failures;
  const beforeE = T.evidenceWriteFailures;
  const fakeErr = new Error("fake ENOENT body that must not be logged raw");
  fakeErr.code = "ENOENT";
  T.noteEvidenceWriteFailure("session.log", fakeErr);
  assert.equal(T.failures, beforeF + 1, "sticky: failures incremented (exit will be nonzero)");
  assert.equal(T.evidenceWriteFailures, beforeE + 1, "sticky: evidence counter incremented");
  // The summary reflects it and the exit code is nonzero:
  const s = T.buildSummary({ runId: "t", generatedAt: "x", checks: [], teardownFailures: 0,
    evidenceWriteFailures: 1, guardState: { stopState: "done", teardownFailed: false },
    copyPreserved: false, copyDir: null, failures: 1 });
  assert.equal(s.evidenceWriteFailures, 1);
  assert.equal(s.exitCode, 1, "evidence write failure => exit 1 (never 0)");
});

// --------------------------------- server-jvm fake-child tests (B, pure)
// FAKE children via the injection seams ONLY (spawner/waitAgentReady/grace):
// never a real JVM, never the real tree. Defaults preserve dev behavior.

function fakeJvmRig({ exitsOn = "SIGTERM", signalDeath = false } = {}) {
  const children = [];
  const spawner = () => {
    const cbs = [];
    const c = {
      pid: 9100 + children.length,
      exitCode: null,
      signalCode: null,
      kills: [],
      once(ev, cb) { if (ev === "exit") cbs.push(cb); },
      on(ev, cb) { if (ev === "exit") cbs.push(cb); },
      kill(sig) {
        this.kills.push(sig);
        if (this.exitCode !== null || this.signalCode !== null) return; // already dead
        if (sig === "SIGTERM" && exitsOn === "SIGTERM") {
          setImmediate(() => {
            if (signalDeath) { this.exitCode = null; this.signalCode = "SIGTERM"; }
            else { this.exitCode = 0; this.signalCode = null; }
            for (const cb of cbs) cb(this.exitCode, this.signalCode);
          });
        } else if (sig === "SIGKILL" && exitsOn === "SIGKILL") {
          setImmediate(() => {
            this.exitCode = null; this.signalCode = "SIGKILL";
            for (const cb of cbs) cb(this.exitCode, this.signalCode);
          });
        }
        // exitsOn === null: stubborn — never exits.
      },
    };
    children.push(c);
    return c;
  };
  return { children, spawner };
}

function makeJvm(rig) {
  const dir = tmp("df-jvm-test-");
  return startServerJVM({
    javaBin: "fake-java", agentJar: "fake.jar",
    socketFile: path.join(dir, "agent.sock"),
    allowedClassDirs: [], classpath: "fake-cp",
    grace: { termMs: 30, killMs: 30 },
    spawner: rig.spawner,
    waitAgentReady: async () => {},
  });
}

await test("server-jvm: signal exit is recognized (alive=false — the old exitCode-only bug)", async () => {
  const rig = fakeJvmRig({ exitsOn: "SIGTERM", signalDeath: true });
  const jvm = makeJvm(rig);
  await jvm.start();
  assert.equal(jvm.alive, true, "fresh child is alive");
  // Child dies BY SIGNAL externally (exitCode stays null — the old bug):
  rig.children[0].signalCode = "SIGTERM";
  assert.equal(jvm.alive, false, "signal death must NOT read as alive");
  await jvm.stop(); // already exited by signal => confirms without killing
  assert.equal(rig.children[0].kills.length, 0, "no kill needed for an already-exited child");
});

await test("server-jvm: bounded TERM->KILL confirms exit; stubborn child REJECTS", async () => {
  // Survives SIGTERM, dies on SIGKILL: bounded escalation + confirmed exit.
  const rig = fakeJvmRig({ exitsOn: "SIGKILL" });
  const jvm = makeJvm(rig);
  await jvm.start();
  await jvm.stop();
  assert.deepEqual(rig.children[0].kills, ["SIGTERM", "SIGKILL"], "bounded escalation");
  assert.equal(jvm.alive, false, "signal death recognized after KILL");
  // Stubborn (never exits): stop REJECTS — fail closed, never a silent orphan.
  const rig2 = fakeJvmRig({ exitsOn: null });
  const jvm2 = makeJvm(rig2);
  await jvm2.start();
  await assert.rejects(() => jvm2.stop(), /did not exit/);
  assert.deepEqual(rig2.children[0].kills, ["SIGTERM", "SIGKILL"], "escalation attempted");
  assert.equal(jvm2.alive, true, "stubborn child still alive (reported honestly)");
});

await test("server-jvm: concurrent stop shares ONE in-flight promise", async () => {
  const rig = fakeJvmRig({ exitsOn: "SIGTERM" });
  const jvm = makeJvm(rig);
  await jvm.start();
  await Promise.all([jvm.stop(), jvm.stop()]);
  assert.equal(rig.children[0].kills.filter((k) => k === "SIGTERM").length, 1,
    "a single SIGTERM sequence is shared across concurrent stops");
});

await test("server-jvm: stop forbids later restart/spawn; normal restart preserved", async () => {
  const rig = fakeJvmRig({ exitsOn: "SIGTERM" });
  const jvm = makeJvm(rig);
  await jvm.start();
  await jvm.stop();
  await assert.rejects(() => jvm.restart("after-stop"), /forbidden/);
  assert.equal(rig.children.length, 1, "no spawn after stop");
  // Normal restart (dev behavior preserved): confirmed exit + replacement.
  const rig2 = fakeJvmRig({ exitsOn: "SIGTERM" });
  const jvm2 = makeJvm(rig2);
  await jvm2.start();
  const pid2 = await jvm2.restart("structural reload");
  assert.equal(rig2.children.length, 2, "restart spawned a replacement");
  assert.equal(typeof pid2, "number", "restart returns the replacement pid");
});

await test("server-jvm: pending restart + concurrent stop never overlap-spawn", async () => {
  // Stubborn child: the restart is pending on the bounded terminate; stop()
  // lands inside that window (sticky barrier set SYNCHRONOUSLY) => the
  // restart must NOT spawn an overlapping replacement; both fail closed.
  const rig = fakeJvmRig({ exitsOn: null });
  const jvm = makeJvm(rig);
  await jvm.start();
  const restartP = jvm.restart("pending structural reload");
  await delay(10); // restart is now awaiting the stubborn child's termination
  const stopP = jvm.stop(); // sticky barrier + shared terminate
  await assert.rejects(() => restartP, /did not exit|forbidden/);
  await assert.rejects(() => stopP, /did not exit/);
  assert.equal(rig.children.length, 1, "no overlapping replacement spawned");
});

await test("server-jvm: concurrent restarts are SERIALIZED (never two JVMs)", async () => {
  const rig = fakeJvmRig({ exitsOn: "SIGTERM" });
  const jvm = makeJvm(rig);
  await jvm.start();
  // Two concurrent restarts: WITHOUT transition serialization both could
  // pass terminateCapturedChild (same captured child) and spawn two JVMs.
  // FIFO serialization => start + two sequential replacements = 3 children.
  const [pidA, pidB] = await Promise.all([jvm.restart("concurrent A"), jvm.restart("concurrent B")]);
  assert.equal(rig.children.length, 3, "start + two serialized replacements (no overlap)");
  assert.equal(jvm.pid, rig.children[2].pid, "final captured child is the last serialized spawn");
  assert.notEqual(pidA, pidB, "each restart returned its own replacement pid");
});

await test("server-jvm: concurrent restart + stop — stop blocks the late spawn (deterministic)", async () => {
  const rig = fakeJvmRig({ exitsOn: "SIGTERM" });
  const jvm = makeJvm(rig);
  await jvm.start();
  const restartP = jvm.restart("raced restart");
  const stopP = jvm.stop(); // stopRequested set SYNCHRONOUSLY at call time
  await assert.rejects(() => restartP, /forbidden/);
  await stopP;
  assert.equal(rig.children.length, 1, "no second JVM spawned; stop confirmed the first");
  assert.equal(jvm.alive, false);
});

await test("server-jvm: restart budget preserved (original dev behavior)", async () => {
  const rig = fakeJvmRig({ exitsOn: "SIGTERM" });
  const jvm = makeJvm(rig);
  await jvm.start();
  for (let i = 0; i < 3; i++) await jvm.restart(`r${i}`);
  assert.equal(rig.children.length, 4, "3 restarts within the window");
  await assert.rejects(() => jvm.restart("budget"), /budget exhausted/);
  assert.equal(rig.children.length, 4, "no spawn beyond the budget");
});

// ---- c7 PURE socket-sequence proof: isolated behavioral mock controls ----
// These exercise the REAL pure helper (T.proveC7SocketSequence) with bounded
// synthetic records — NO DOM/WS/timers, fully isolated. connOrd is a
// CONSTRUCTOR attempt id (creation order), NOT a native upgrade: a skipped
// ordinal is excused ONLY by direct failed-pre-open evidence. Every negative
// fails closed with an exact reason; nothing is relaxed or masked.
// FIXTURES reflect the ACTUAL ProtocolClient.onOpen order (Hello THEN
// LookupReceipt synchronously, before the inbound Welcome; Watch driven by
// Welcome) and a realistic pre-command baseline (the unique live socket is the
// command socket). connOrd is a CONSTRUCTOR attempt id; ids are UNBROKEN
// 1..connCount === opens; upgrade indices are exact; the drop is correlated to
// the old close (dropCloseOrd > closeOrd).
const c7GoodRecords = () => ({
  // counts: 2 constructor attempts, both natively opened (upgrades 1 and 2).
  opens: 2, upgrades: 2, upgradeSeq: 2, connCount: 2, overflow: false,
  // baseline: the UNIQUE live socket before the command is the command socket.
  preLiveConnOrds: [1],
  attempts: [
    // OLD socket (connOrd 1) — create<open<Hello<Welcome(actor)<command<held
    // <close<correlated drop. EXACTLY ONE v1 Hello (m2: prefix) and ONE v1
    // Welcome (actor ben), each captured PER-ATTEMPT.
    { connOrd: 1, createdOrd: 1, openOrd: 2, upgradeIdx: 1,
      helloOrd: 3, welcomeOrd: 4, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0,
      closeOrd: 10, closeCode: 1006, dropCloseOrd: 11, dropCommandId: "cmd-1",
      inFrames: 5, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: false },
    // REPLACEMENT (connOrd 2) — create<open<Hello<lookup>Welcome(actor)
    // <receipt; the sole live, clean, opened socket. EXACTLY ONE v1 Hello
    // (m2: prefix) and ONE v1 Welcome (actor ben), each PER-ATTEMPT.
    { connOrd: 2, createdOrd: 12, openOrd: 13, upgradeIdx: 2,
      helloOrd: 14, welcomeOrd: 16, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0,
      closeOrd: null, closeCode: null, dropCloseOrd: null, dropCommandId: null,
      inFrames: 4, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: true },
  ],
  // OLD socket events: command (5) and held result (7) sit between Welcome (4)
  // and the close (10).
  command: { ord: 5, connOrd: 1, commandId: "cmd-1" },
  heldResult: { ord: 7, connOrd: 1, commandId: "cmd-1", delivered: false },
  // REPLACEMENT: onOpen sends Hello (14) THEN the lookup (15) synchronously,
  // before the inbound Welcome (16); the receipt (18) follows.
  lookup: { ord: 15, connOrd: 2, commandId: "cmd-1" },
  receipt: { ord: 18, connOrd: 2, commandId: "cmd-1" },
  dropDelta: 1,
  // REPLACEMENT window triple, DRIVEN by the Welcome (16 < 17 < 19 < 20).
  triple: { watchOrd: 17, openedOrd: 19, readyOrd: 20, connOrd: 2 },
  expectedActor: "ben",
});
// A legitimate refused handshake between old and replacement: attempt 2 is
// constructed AFTER the old close, errors, closes, NEVER opens, no frames, no
// Hello/Welcome; attempt 3 is the first next successful native open.
const c7RefusedRecords = () => {
  const r = c7GoodRecords();
  r.opens = 3; r.upgrades = 2; r.upgradeSeq = 2; r.connCount = 3;
  r.attempts = [
    { connOrd: 1, createdOrd: 1, openOrd: 2, upgradeIdx: 1,
      helloOrd: 3, welcomeOrd: 4, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0,
      closeOrd: 10, closeCode: 1006, dropCloseOrd: 11, dropCommandId: "cmd-1",
      inFrames: 5, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: false },
    { connOrd: 2, createdOrd: 12, openOrd: null, upgradeIdx: null,
      helloOrd: null, welcomeOrd: null, welcomeActor: null,
      helloVersion: null, welcomeVersion: null, helloM2Prefix: null,
      errorOrd: 14, errorCount: 1,
      closeOrd: 15, closeCode: 1006, dropCloseOrd: null, dropCommandId: null,
      inFrames: 0, outFrames: 0, helloCount: 0, welcomeCount: 0,
      helloSent: false, welcomeRecv: false, live: false },
    { connOrd: 3, createdOrd: 16, openOrd: 17, upgradeIdx: 2,
      helloOrd: 18, welcomeOrd: 20, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0,
      closeOrd: null, closeCode: null, dropCloseOrd: null, dropCommandId: null,
      inFrames: 4, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: true },
  ];
  r.command = { ord: 5, connOrd: 1, commandId: "cmd-1" };
  r.heldResult = { ord: 7, connOrd: 1, commandId: "cmd-1", delivered: false };
  r.lookup = { ord: 19, connOrd: 3, commandId: "cmd-1" };
  r.receipt = { ord: 22, connOrd: 3, commandId: "cmd-1" };
  r.triple = { watchOrd: 21, openedOrd: 23, readyOrd: 24, connOrd: 3 };
  return r;
};
// A PRIOR-socket scenario for the (7b) prior-attempt checks: attempt 1 is a
// PRIOR socket that connects and closes BEFORE the command socket (connOrd 2)
// opens; attempt 3 is the replacement. This base PASSES the proof (the prior
// socket is closed before the command and non-live), so the (7b) negatives can
// mutate ONE prior field in isolation.
const c7PriorRecords = () => {
  const r = c7GoodRecords();
  r.opens = 3; r.upgrades = 3; r.upgradeSeq = 3; r.connCount = 3;
  r.attempts = [
    // PRIOR socket (connOrd 1): connects and closes BEFORE the command socket.
    { connOrd: 1, createdOrd: 1, openOrd: 2, upgradeIdx: 1,
      helloOrd: 3, welcomeOrd: 4, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: 5, closeCode: 1006,
      dropCloseOrd: null, dropCommandId: null,
      inFrames: 1, outFrames: 1, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: false },
    // OLD / command socket (connOrd 2).
    { connOrd: 2, createdOrd: 6, openOrd: 7, upgradeIdx: 2,
      helloOrd: 8, welcomeOrd: 9, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: 15, closeCode: 1006,
      dropCloseOrd: 16, dropCommandId: "cmd-1",
      inFrames: 5, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: false },
    // REPLACEMENT (connOrd 3).
    { connOrd: 3, createdOrd: 17, openOrd: 20, upgradeIdx: 3,
      helloOrd: 21, welcomeOrd: 23, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: null, closeCode: null,
      dropCloseOrd: null, dropCommandId: null,
      inFrames: 4, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: true },
  ];
  r.preLiveConnOrds = [2]; // the unique live socket pre-command is the command socket (2)
  r.command = { ord: 12, connOrd: 2, commandId: "cmd-1" };
  r.heldResult = { ord: 13, connOrd: 2, commandId: "cmd-1", delivered: false };
  r.lookup = { ord: 22, connOrd: 3, commandId: "cmd-1" };
  r.receipt = { ord: 25, connOrd: 3, commandId: "cmd-1" };
  r.triple = { watchOrd: 24, openedOrd: 26, readyOrd: 27, connOrd: 3 };
  return r;
};

await test("c7 pure proof: ADJACENT SUCCESS (old close -> first next native open, no intermediate)", async () => {
  const p = T.proveC7SocketSequence(c7GoodRecords());
  assert.equal(p.ok, true, `expected ok: ${p.reason}`);
  assert.equal(p.evidence.intermediateCount, 0);
  assert.equal(p.evidence.oldConnOrd, 1);
  assert.equal(p.evidence.replacementConnOrd, 2);
  assert.equal(p.evidence.replacementUpgradeIdx, 2);
  assert.deepEqual(p.evidence.skippedOrdinals, []);
  // The bounded SAFE diagnostic is present on SUCCESS too (numeric/boolean).
  assert.equal(p.evidence.preLiveConnOrds[0], 1);
  assert.equal(p.evidence.attemptCount, 2);
  assert.equal(p.evidence.oldCloseCode, 1006);
});

await test("c7 pure proof: legitimate REFUSED HANDSHAKE before the first successful open is excused", async () => {
  const p = T.proveC7SocketSequence(c7RefusedRecords());
  assert.equal(p.ok, true, `expected ok: ${p.reason}`);
  assert.equal(p.evidence.intermediateCount, 1);
  assert.equal(p.evidence.replacementConnOrd, 3);
  assert.equal(p.evidence.replacementUpgradeIdx, 2);
  assert.equal(p.evidence.skippedOrdinals.length, 1);
  assert.equal(p.evidence.skippedOrdinals[0].connOrd, 2);
  assert.equal(p.evidence.skippedOrdinals[0].openOrd, null);
  // The skipped ordinal is evidenced by NUMERIC/BOOLEAN fields ONLY (a failed
  // pre-open attempt: one error, closed, no Hello/Welcome, no frames, not
  // live) — never a free-text string.
  assert.equal(p.evidence.skippedOrdinals[0].errorCount, 1);
  assert.equal(p.evidence.skippedOrdinals[0].helloSent, false);
  assert.equal(p.evidence.skippedOrdinals[0].welcomeRecv, false);
  assert.equal(p.evidence.skippedOrdinals[0].live, false);
});

await test("c7 pure proof: intermediate MISSING native close fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[1].closeOrd = null;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /error is not before close/);
  // A FAILURE also persists the bounded SAFE partial diagnostic (non-null).
  assert.ok(p.evidence !== null && typeof p.evidence === "object",
    "failure must persist a bounded SAFE diagnostic");
});

await test("c7 pure proof: intermediate MISSING native error fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[1].errorOrd = null;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /create is not before error/);
  assert.ok(p.evidence !== null);
});

await test("c7 pure proof: intermediate that NATIVELY OPENED (extra upgraded) fails closed", async () => {
  const r = c7RefusedRecords();
  // attempt 2 opens: keep the opened-count consistent (upgrades/upgradeSeq -> 3)
  // so the failure is specifically the intermediate's NON-NULL openOrd.
  r.attempts[1].openOrd = 25;
  r.attempts[1].upgradeIdx = 3;
  r.upgrades = 3;
  r.upgradeSeq = 3;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /must be exactly null/);
});

await test("c7 pure proof: intermediate that carried APP FRAMES fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[1].inFrames = 2;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /carried app frames/);
});

await test("c7 pure proof: lookup on the WRONG socket fails closed", async () => {
  const r = c7RefusedRecords();
  r.lookup.connOrd = 1; // the OLD socket, not the replacement
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /lookup was not on the replacement socket/);
});

await test("c7 pure proof: receipt on a DIFFERENT socket than the lookup fails closed", async () => {
  const r = c7RefusedRecords();
  r.receipt.connOrd = 9;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /receipt was not on the replacement socket/);
});

await test("c7 pure proof: loss NEGATIVE — close-guard drop count != 1 fails closed", async () => {
  const r = c7RefusedRecords();
  r.dropDelta = 2;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /loss is not exactly 1/);
});

await test("c7 pure proof: loss NEGATIVE — no pending drop recorded at the close fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[0].dropCloseOrd = null;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /no pending drop/);
});

await test("c7 pure proof: ordinal NEGATIVE — a lookup that precedes the replacement's Hello fails closed", async () => {
  const r = c7RefusedRecords();
  r.lookup.ord = 9; // before repl.helloOrd = 18 (and before the old close)
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /Hello is not before the lookup/);
});

await test("c7 pure proof: actor NEGATIVE — drop correlated to ANOTHER command fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[0].dropCommandId = "cmd-2";
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /actor mismatch/);
});

await test("c7 pure proof: duplicate NEGATIVE — a repeated conn attempt id fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[2].connOrd = 1; // duplicate of attempt 1 (ids must be unique)
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /duplicate conn attempt id/);
});

await test("c7 pure proof: overflow NEGATIVE — truncated constructor evidence fails closed", async () => {
  const r = c7RefusedRecords();
  r.overflow = true;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /connAttemptOverflow must be an explicit false/);
});

await test("c7 pure proof: NEGATIVE — the replacement never natively opened fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[2].openOrd = null; // the would-be replacement never upgraded
  r.upgrades = 1; r.upgradeSeq = 1; // keep the opened-count consistent so the
  // failure is specifically the replacement's missing native open.
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /never natively opened/);
});

await test("c7 pure proof: NEGATIVE — an intermediate created BEFORE the old close (overlap) fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[1].createdOrd = 5; // before old.closeOrd = 10 -> overlapping constructor
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /created before the old close/);
});

await test("c7 pure proof: NEGATIVE — a DELIVERED held result fails closed (loss must be the close guard)", async () => {
  const r = c7GoodRecords();
  r.heldResult.delivered = true;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /DELIVERED/);
});

// --- Round-34 behavioral mocks: holes / extra / reclosed / NaN / wrong actor /
// --- mismatch / missing evidence / auth order / baseline / overlap. Each is a
// --- DISTINCT fail-closed path of the REAL pure helper.

await test("c7 mock: HOLE — a missing attempt id (count gap) fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts.splice(1, 1); // drop the intermediate -> 2 attempts but connCount 3
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /differ \(unbroken ids required\)/);
});

await test("c7 mock: conn attempt id OUT OF RANGE fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[2].connOrd = 9; // > connCount (fabricated id)
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /out of range/);
});

await test("c7 mock: a RECLOSED replacement fails closed (must be the live socket)", async () => {
  const r = c7RefusedRecords();
  r.attempts[2].closeOrd = 20; // the replacement closed again
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /already closed/);
});

await test("c7 mock: a NON-LIVE replacement fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[2].live = false;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /not live at snapshot/);
});

await test("c7 mock: an EXTRA live socket (not the replacement) fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[1].live = true; // an intermediate still live -> not the sole live
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /is live but is not the replacement/);
});

await test("c7 mock: an INVALID (NaN) ordinal fails closed (never coerced)", async () => {
  const r = c7RefusedRecords();
  r.attempts[1].createdOrd = NaN;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  // The REQUIRED-positive createdOrd guard fires first (before the generic
  // ORD_FIELDS null-or-positive check).
  assert.match(p.reason, /createdOrd is not a positive safe integer/);
});

await test("c7 mock: an INVALID (NaN) count fails closed (never coerced)", async () => {
  const r = c7RefusedRecords();
  r.attempts[1].inFrames = NaN;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /count inFrames is not a safe non-negative integer/);
});

await test("c7 mock: an INVALID (NaN) top-level count fails closed", async () => {
  const r = c7RefusedRecords();
  r.opens = NaN;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /count opens is not a safe non-negative integer/);
});

await test("c7 mock: a WRONG Welcome actor on the replacement fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[2].welcomeActor = "ana"; // expected actor is "ben"
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /repl: Welcome actor is not the expected actor/);
});

await test("c7 mock: MISMATCHED command ids across the four records fail closed", async () => {
  const r = c7RefusedRecords();
  r.lookup.commandId = "cmd-9"; // differs from command/heldResult/receipt
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /command ids do not match/);
});

await test("c7 mock: MISSING evidence (a null receipt record) fails closed", async () => {
  const r = c7RefusedRecords();
  r.receipt = null;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /receipt event missing/);
  assert.ok(p.evidence !== null);
});

await test("c7 mock: AUTH ORDER — a Welcome that precedes the lookup fails closed", async () => {
  const r = c7RefusedRecords();
  r.attempts[2].welcomeOrd = 10; // before lookup.ord = 19 (onOpen sends lookup
  // BEFORE the inbound Welcome; the Welcome must NOT precede the lookup)
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /the lookup is not before Welcome/);
});

await test("c7 mock: BASELINE — two live sockets pre-command fail closed", async () => {
  const r = c7GoodRecords();
  r.preLiveConnOrds = [1, 2]; // the unique-live baseline is violated
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /EXACTLY ONE live native socket/);
});

await test("c7 mock: OVERLAP — a replacement created before the old close fails closed", async () => {
  const r = c7GoodRecords();
  r.attempts[1].createdOrd = 5; // before old.closeOrd = 10 -> overlap
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /replacement was created before the old close/);
});

// --- Round-35 behavioral mocks: exactly-one Hello/Welcome, upgrade adjacency,
// --- drop-before-first-subsequent-creation, strict expectedActor, bounded cap,
// --- null createdOrd, NaN helloCount. Each is a DISTINCT fail-closed path.

await test("c7 mock: the OLD socket's Hello/Welcome marker unset fails closed", async () => {
  const r = c7GoodRecords();
  r.attempts[0].helloSent = false; // the command socket never completed Hello
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /Hello\/Welcome marker is not set/);
});

await test("c7 mock: a REPLAYED Hello on the old socket (count != 1) fails closed", async () => {
  const r = c7GoodRecords();
  r.attempts[0].helloCount = 2; // EXACTLY ONE valid Hello required
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /EXACTLY ONE Hello and ONE Welcome/);
});

await test("c7 mock: a REPLAYED Hello on the replacement (count != 1) fails closed", async () => {
  const r = c7GoodRecords();
  r.attempts[1].helloCount = 2;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /repl: expected EXACTLY ONE Hello and ONE Welcome/);
});

await test("c7 mock: replacement upgrade index not the command socket's + 1 fails closed", async () => {
  // A PRIOR socket (connOrd 1) is constructed before the command socket
  // (connOrd 2) but opens LATE (HMR overlap) — between the command socket's
  // open (5) and close (15) — and closes (11) BEFORE the command (12), as
  // (7b) requires. So in OPEN order the replacement (connOrd 3, upgradeIdx 3)
  // is NOT the immediate next upgrade after the command socket (upgradeIdx 1).
  // check (4) (sequential upgrade indices) still passes; the adjacency
  // invariant (repl.upgradeIdx === old.upgradeIdx + 1) must catch it.
  const r = c7GoodRecords();
  r.opens = 3; r.upgrades = 3; r.upgradeSeq = 3; r.connCount = 3;
  r.attempts = [
    { connOrd: 1, createdOrd: 1, openOrd: 8, upgradeIdx: 2,
      helloOrd: 9, welcomeOrd: 10, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: 11, closeCode: 1006,
      dropCloseOrd: null, dropCommandId: null,
      inFrames: 1, outFrames: 1, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: false },
    { connOrd: 2, createdOrd: 4, openOrd: 5, upgradeIdx: 1,
      helloOrd: 6, welcomeOrd: 7, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: 15, closeCode: 1006,
      dropCloseOrd: 16, dropCommandId: "cmd-1",
      inFrames: 5, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: false },
    { connOrd: 3, createdOrd: 17, openOrd: 20, upgradeIdx: 3,
      helloOrd: 21, welcomeOrd: 23, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: null, closeCode: null,
      dropCloseOrd: null, dropCommandId: null,
      inFrames: 4, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: true },
  ];
  r.preLiveConnOrds = [2]; // the unique live socket pre-command is the command socket (2)
  r.command = { ord: 12, connOrd: 2, commandId: "cmd-1" };
  r.heldResult = { ord: 13, connOrd: 2, commandId: "cmd-1", delivered: false };
  r.lookup = { ord: 22, connOrd: 3, commandId: "cmd-1" };
  r.receipt = { ord: 25, connOrd: 3, commandId: "cmd-1" };
  r.triple = { watchOrd: 24, openedOrd: 26, readyOrd: 27, connOrd: 3 };
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /is not the command socket's/);
});

await test("c7 mock: the pending drop is not before the first subsequent creation fails closed", async () => {
  const r = c7GoodRecords();
  // repl.createdOrd = 11 === old.dropCloseOrd: the replacement is created at the
  // SAME ordinal the drop is recorded at — the drop must STRICTLY precede the
  // next creation. check (8) overlap (old.close=10 < 11) passes; (9b) catches it.
  r.attempts[1].createdOrd = 11;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /pending drop ordinal is not before the first subsequent/);
});

await test("c7 mock: expectedActor undefined fails closed (never a vacuous actor pass)", async () => {
  const r = c7GoodRecords();
  r.expectedActor = undefined; // must be a STRICT non-empty string
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /expectedActor is not a non-empty string/);
});

await test("c7 mock: more than 64 conn-attempt records fail closed (bounded cap)", async () => {
  const r = c7GoodRecords();
  for (let i = 0; i < 63; i++) r.attempts.push({ connOrd: 100 + i }); // 2 + 63 = 65
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /exceed the bounded cap/);
});

await test("c7 mock: a null createdOrd fails closed (every attempt IS created)", async () => {
  const r = c7GoodRecords();
  r.attempts[0].createdOrd = null;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /createdOrd is not a positive safe integer/);
});

await test("c7 mock: an INVALID (NaN) helloCount fails closed (never coerced)", async () => {
  const r = c7GoodRecords();
  r.attempts[0].helloCount = NaN;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /count helloCount is not a safe non-negative integer/);
});

// --- Round-36 behavioral mocks: strict expectedActor 'ben', per-socket wire
// --- version (v1) + m2: prefix on old AND replacement, closeCode rules, the
// --- (7b) prior-attempt invariants, intermediate no-wire-evidence, and the
// --- overflow pass-through (a missing flag fails closed, never coerced).

await test("c7 mock: expectedActor other than 'ben' fails closed (strict scenario actor)", async () => {
  const r = c7GoodRecords();
  r.expectedActor = "ana"; // non-empty, but NOT the strict scenario actor
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /expectedActor is not the strict scenario actor 'ben'/);
});

await test("c7 mock: OLD socket Hello version != 1 fails closed (per-socket, not global)", async () => {
  const r = c7GoodRecords();
  r.attempts[0].helloVersion = 2;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /old: wire version is not Protocol.Version 1/);
});

await test("c7 mock: OLD socket Welcome version missing (null) fails closed", async () => {
  const r = c7GoodRecords();
  r.attempts[0].welcomeVersion = null;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /old: wire version is not Protocol.Version 1/);
});

await test("c7 mock: OLD socket Hello without the m2: clientId prefix fails closed", async () => {
  const r = c7GoodRecords();
  r.attempts[0].helloM2Prefix = false;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /old: Hello clientId does not carry the m2: prefix/);
});

await test("c7 mock: REPLACEMENT Hello version != 1 fails closed (per-socket)", async () => {
  const r = c7GoodRecords();
  r.attempts[1].helloVersion = 2;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /repl: wire version is not Protocol.Version 1/);
});

await test("c7 mock: REPLACEMENT Hello without the m2: clientId prefix fails closed", async () => {
  const r = c7GoodRecords();
  r.attempts[1].helloM2Prefix = false;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /repl: Hello clientId does not carry the m2: prefix/);
});

await test("c7 mock: OLD socket close code not positive (null) fails closed", async () => {
  const r = c7GoodRecords();
  r.attempts[0].closeCode = null;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /old: close code is not a positive numeric code/);
});

await test("c7 mock: REPLACEMENT close code not null (it never closed) fails closed", async () => {
  const r = c7GoodRecords();
  r.attempts[1].closeCode = 1006;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /must be null — it never closed/);
});

await test("c7 mock: prior attempt closed AFTER the old command fails closed (7b)", async () => {
  const r = c7PriorRecords();
  r.attempts[0].closeOrd = 14; // >= command.ord (12) — must close BEFORE it
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /prior attempt 1: not closed before the old command/);
});

await test("c7 mock: prior attempt still live at snapshot fails closed (7b)", async () => {
  const r = c7PriorRecords();
  r.attempts[0].live = true;
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /prior attempt 1: still live at snapshot/);
});

await test("c7 mock: prior attempts not created in ascending id order fail closed (7b)", async () => {
  // TWO prior attempts: connOrd 2 created (ord 3) BEFORE connOrd 1 (ord 5) —
  // createdOrd is NOT ascending with the attempt id.
  const r = c7GoodRecords();
  r.opens = 4; r.upgrades = 4; r.upgradeSeq = 4; r.connCount = 4;
  r.attempts = [
    { connOrd: 1, createdOrd: 5, openOrd: 6, upgradeIdx: 1,
      helloOrd: 7, welcomeOrd: 8, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: 9, closeCode: 1006,
      dropCloseOrd: null, dropCommandId: null,
      inFrames: 1, outFrames: 1, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: false },
    { connOrd: 2, createdOrd: 3, openOrd: 10, upgradeIdx: 2,
      helloOrd: 11, welcomeOrd: 12, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: 13, closeCode: 1006,
      dropCloseOrd: null, dropCommandId: null,
      inFrames: 1, outFrames: 1, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: false },
    { connOrd: 3, createdOrd: 14, openOrd: 15, upgradeIdx: 3,
      helloOrd: 16, welcomeOrd: 17, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: 22, closeCode: 1006,
      dropCloseOrd: 23, dropCommandId: "cmd-1",
      inFrames: 5, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: false },
    { connOrd: 4, createdOrd: 24, openOrd: 27, upgradeIdx: 4,
      helloOrd: 28, welcomeOrd: 30, welcomeActor: "ben",
      helloVersion: 1, welcomeVersion: 1, helloM2Prefix: true,
      errorOrd: null, errorCount: 0, closeOrd: null, closeCode: null,
      dropCloseOrd: null, dropCommandId: null,
      inFrames: 4, outFrames: 3, helloCount: 1, welcomeCount: 1,
      helloSent: true, welcomeRecv: true, live: true },
  ];
  r.preLiveConnOrds = [3];
  r.command = { ord: 18, connOrd: 3, commandId: "cmd-1" };
  r.heldResult = { ord: 19, connOrd: 3, commandId: "cmd-1", delivered: false };
  r.lookup = { ord: 29, connOrd: 4, commandId: "cmd-1" };
  r.receipt = { ord: 32, connOrd: 4, commandId: "cmd-1" };
  r.triple = { watchOrd: 31, openedOrd: 33, readyOrd: 34, connOrd: 4 };
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /created out of ascending id order/);
});

await test("c7 mock: intermediate with a wire version recorded fails closed (9)", async () => {
  const r = c7RefusedRecords();
  r.attempts[1].helloVersion = 1; // a failed pre-open attempt must have NO version
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /intermediate 2: recorded wire version\/prefix \(must be null\)/);
});

await test("c7 mock: intermediate with a Hello count recorded fails closed (9)", async () => {
  const r = c7RefusedRecords();
  r.attempts[1].helloCount = 1; // a failed pre-open attempt must have NO counts
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /intermediate 2: recorded Hello\/Welcome counts \(must be 0\)/);
});

await test("c7 mock: missing overflow flag (undefined) fails closed — never coerced to false", async () => {
  const r = c7GoodRecords();
  r.overflow = undefined; // wsSnapshot now passes the flag through as-is
  const p = T.proveC7SocketSequence(r);
  assert.equal(p.ok, false);
  assert.match(p.reason, /connAttemptOverflow must be an explicit false/);
});

console.log(failures === 0
  ? `ALL ${passed} guard/harness/server-jvm tests passed`
  : `${failures} of ${passed + failures} test(s) FAILED`);
sweepTempDirs(); // remove ALL run-owned fake temp dirs (explicit; exit-hook nets failures)
process.exit(failures === 0 ? 0 : 1);
