// tools/reload/lifecycle-guard.mjs — fail-closed ONE-SHOT PostgreSQL lifecycle
// guard for the reload harness (a JS port of the tools/engine/pg-guard.sh
// caller-safety semantics; that shared helper is NEVER modified by this module).
//
// REPLACEMENT GUARD — LIFETIME-PINNED OPEN DESCRIPTORS (not timestamps):
//  The guard OPENS and HOLDS OPEN file descriptors: the copy directory itself
//  (O_DIRECTORY) is pinned at construction (its verified owned creation, before
//  any copy/start); each copy pointer (pg.run, pg.env) is pinned at arm.
//  The kernel CANNOT reuse an inode that is still held open, INDEPENDENT of
//  clock resolution. So a delete+recreate of a pointer — even one that lands
//  on the SAME inode number with byte-identical contents and identical
//  coarse-clock birthtime/ctime — resolves to a DIFFERENT inode at the path,
//  and the fstat(held fd)-vs-lstat(path) re-check catches it. This closes the
//  same-tick recreation hole that timestamp pins could not (a coarse clock can
//  reproduce identical timestamps within a single tick, which is exactly the
//  window an immediate replacement attacks).
//  - pg.run is read ONLY to parse its strict default-profile binding (values
//    are never logged/echoed). pg.env contents are NEVER read (held-open /
//    type-checked only). Identity values are NEVER echoed.
//  - Descriptors are closed EXPLICITLY and idempotently on every terminal
//    branch (refused arming, sticky stop failure, final teardown) — no double
//    close, no FD leak, no deletion on uncertainty.
//
// CONTRACT — what this guard GUARANTEES:
//  - It NEVER runs Docker, NEVER removes/deletes tracking, NEVER clears
//    pointers, NEVER forces/prunes and NEVER adopts or replaces state. The
//    lifecycle helper is invoked ONLY through the injected `lifecycle.stop`
//    (production: the COPY's own pg-lifecycle.sh via a bounded execFileSync).
//  - It NEVER echoes recorded run identity values, credentials, session
//    contents, private logs or error bodies. Reasons carry SAFE data only:
//    filesystem paths, state names and short fixed explanations.
//  - Stat semantics are FAIL-CLOSED: only ENOENT counts as ABSENT; ANY other
//    stat error (EACCES/EPERM/ENOTDIR/...) is treated as PRESENT — an
//    unverifiable path is never mistaken for a clean one.
//  - Teardown failure is STICKY: once `teardownFailed` is true it is never
//    reset, and no stop is ever retried.
//
// API — `createReloadPgGuard({ root, copyDir, lifecycle, log })` returns:
//   refuseOriginalTreeTracking()  preflight: refuse the ORIGINAL tree's pg.run/
//                                 pg.env (regular file, symlink OR DANGLING
//                                 symlink) — UNDER the original build lock and
//                                 BEFORE any reload work. Pre-existing state is
//                                 LEFT ALONE (never adopted, never cleaned).
//   refusePriorCopyTracking()     refuse PRE-EXISTING copy tracking BEFORE
//                                 start (fail-closed net; left alone).
//   recordOwnedRun()              verify the post-start state and capture the
//                                 run identity, then OPEN + HOLD the lifetime
//                                 pins. BOTH pointers must be regular NON-SYMLINK
//                                 files (opened O_NOFOLLOW|O_NONBLOCK, fstat
//                                 S_ISREG) and pg.run (default profile) must have
//                                 the EXACT shape `NAME=df-m1-pg-<RUN>\n
//                                 ID=<12|64-hex>\nRUN=<m1-...>\n` (three lines in
//                                 order, non-space values, no blank lines, no
//                                 leading/trailing whitespace, no scale fields
//                                 VOLUME/BACKING, no extras, no duplicates, one
//                                 final newline). pg.env is opened/held but its
//                                 contents are NEVER read. The copy-directory
//                                 descriptor was pinned at construction (owned
//                                 creation, before any copy/start) and is
//                                 re-verified here — never re-pinned. Pins are the
//                                 held descriptors + their fstat dev/ino. SUCCESS
//                                 arms a single pending stop. ANY failure is
//                                 sticky + NONZERO verdict, RELEASES any opened
//                                 descriptors, and the caller MUST halt (no blind
//                                 stop, no copy removal; invalid state PRESERVED).
//   stopOwnedRunOnce()            SINGLE bounded lifecycle stop for the verified
//                                 OWNED default copy fixture ONLY. Marks 'attempted'
//                                 BEFORE invoking the helper. Re-verifies IMMEDIATELY
//                                 before stopping via the HELD descriptors: copy
//                                 directory identity, both pointers regular
//                                 non-symlink AND fstat-vs-lstat identity (a pointer
//                                 REPLACED even with IDENTICAL contents / a reused
//                                 inode is REFUSED — no adoption), and the exact
//                                 recorded identity (pg.run re-read via the held
//                                 descriptor). Requires BOTH pointers absent after a
//                                 reported success. Fails sticky (releasing pins) on
//                                 any error. Never retried.
//   verifyRemovable()             re-check IMMEDIATELY before ANY copy removal: stop
//                                 must be cleanly 'done', no sticky failure, copy
//                                 directory identity unchanged (held descriptor vs
//                                 path — path-root substitution) and BOTH pointers
//                                 absent (late tracking). ANY uncertainty => ok:false
//                                 (PRESERVE).
//   ownedRunId()                  the recorded container id — exposed ONLY when the
//                                 CURRENT state fully re-verifies (pending + held
//                                 descriptors + exact identity + copy identity). The
//                                 guard NEVER logs it; callers must NEVER echo it.
//                                 ANY failure returns null.
//   state()                       { stopState, teardownFailed } — states only.
//   close()                       idempotent explicit release of every held
//                                 descriptor (no double close, no leak). Called by
//                                 the harness at final teardown; also invoked
//                                 internally on refused arming / sticky failure.
//   pinsOpen()                    TEST seam: booleans only { dir, run, env } —
//                                 whether a held descriptor is currently open.
//                                 NEVER exposes identity, fd numbers or contents.
//   copyRemovalAllowed(state)     PURE decision (module export): remove the OWN
//                                 created copy ONLY on an incontrovertibly clean
//                                 teardown (stopState === 'done' &&
//                                 !teardownFailed). ANY uncertainty PRESERVES.
//
// Stop states: none | pending | attempted | done | failed.
import { lstatSync, openSync, closeSync, fstatSync, readSync, constants } from "node:fs";
import path from "node:path";

const ID_PATTERN = /^([0-9a-f]{12}|[0-9a-f]{64})$/;
const DEFAULT_RUN_PATTERN = /^m1-[0-9]{8}-[0-9]{6}-[0-9]+$/;
const READ_CHUNK = 65536;           // per-read bound (pg.run is a tiny file)
const MAX_RUN_BYTES = 1024 * 1024;  // TOTAL size bound: refuse anything larger (fail closed)
// FIXED allowlist for a callback's OPTIONAL safeCode: EXACTLY the pgenv_*
// codes emitted by the harness's readPgEnvPinned. An arbitrary — however
// safe-looking — lowercase token is NEVER trusted: anything outside this
// fixed set is ignored and the fixed fail-closed reason is used. The value
// is read ONLY as an own DATA property (never through a getter).
const SAFE_SAFE_CODES = new Set([
  "pgenv_over_bound",
  "pgenv_malformed_line",
  "pgenv_non_helper_key",
  "pgenv_duplicate_key",
  "pgenv_missing_key",
  "pgenv_bad_host",
  "pgenv_bad_port",
  "pgenv_bad_db",
  "pgenv_url_mismatch",
]);

// FAIL-CLOSED stat: lstat with explicit ENOENT discrimination. Only ENOENT
// means absent; ANY other stat error is reported as a non-absent failure so
// callers refuse (never treat an unverifiable path as clean).
function statSafe(p) {
  try { return { ok: true, st: lstatSync(p) }; }
  catch (e) {
    if (e && e.code === "ENOENT") return { ok: false, absent: true };
    return { ok: false, absent: false, statError: (e && e.code) || "error" };
  }
}

// Read a held descriptor's FULL content from position 0 (explicit position so
// the fd's internal pointer is irrelevant and the read is repeatable). Used
// ONLY for the copy's own pg.run (strictly parsed; never echoed). Returns null
// on any read error (fail closed).
function readAllViaFd(fd) {
  const parts = [];
  // ABSOLUTE file position, passed explicitly to readSync: the fd's internal
  // pointer is irrelevant and every repeated read lands at an exact offset.
  let pos = 0;
  for (;;) {
    if (pos > MAX_RUN_BYTES) return null; // TOTAL size bound exceeded => fail closed
    const buf = Buffer.alloc(READ_CHUNK); // each individual read bounded by READ_CHUNK
    let n;
    try { n = readSync(fd, buf, 0, READ_CHUNK, pos); } catch { return null; }
    if (n === 0) break;
    parts.push(buf.subarray(0, n));
    pos += n;
  }
  return Buffer.concat(parts).toString("utf8");
}

// EXACT default-profile pg.run shape: three lines NAME/ID/RUN in order,
// non-space values, exactly one final newline — no blank lines, no leading/
// trailing whitespace, no scale fields (VOLUME/BACKING), no extras, no
// duplicates. NAME == df-m1-pg-<RUN>, 12/64-hex ID, default run format.
// Returns null on ANY deviation (fail closed). Values are never logged.
const EXACT_RUN_SHAPE = /^NAME=([^\s]+)\nID=([^\s]+)\nRUN=([^\s]+)\n$/;
function parseRunIdentityText(text) {
  if (text === null || text === undefined) return null;
  const m = EXACT_RUN_SHAPE.exec(text);
  if (m === null) return null;
  const name = m[1];
  const id = m[2];
  const run = m[3];
  if (!ID_PATTERN.test(id)) return null;
  if (!DEFAULT_RUN_PATTERN.test(run)) return null;
  if (name !== `df-m1-pg-${run}`) return null; // exact default-profile NAME
  return { id, run };
}

// OPEN + HOLD a regular-file descriptor: O_NOFOLLOW (never follow a symlink),
// O_NONBLOCK (never block on a FIFO/special file), then fstat MUST be a regular
// file. Returns { fd, dev, ino } (bigint identity) or null (fail closed; any fd
// opened is closed before returning null).
function openFilePin(p) {
  let fd = null;
  try {
    fd = openSync(p, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    const st = fstatSync(fd, { bigint: true });
    if (!st.isFile()) { try { closeSync(fd); } catch {} return null; }
    return { fd, dev: st.dev, ino: st.ino };
  } catch {
    if (fd !== null) { try { closeSync(fd); } catch {} }
    return null;
  }
}

// OPEN + HOLD the copy-directory descriptor: O_DIRECTORY (must be a directory)
// + O_NOFOLLOW (never follow a symlink). Returns { fd, dev, ino } or null.
function openDirPin(p) {
  let fd = null;
  try {
    fd = openSync(p, constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW);
    const st = fstatSync(fd, { bigint: true });
    if (!st.isDirectory()) { try { closeSync(fd); } catch {} return null; }
    return { fd, dev: st.dev, ino: st.ino };
  } catch {
    if (fd !== null) { try { closeSync(fd); } catch {} }
    return null;
  }
}

/** PURE teardown-removal decision: remove the OWN created copy ONLY on an
 *  incontrovertibly clean teardown. ANY uncertainty preserves the run-owned
 *  copy and the recovery tracking (the caller reports the safe path + reason;
 *  never contents; NEVER rm of uncertain state). The harness combines this
 *  with its OWN sticky failures (child failure/timeout) before deciding. */
export function copyRemovalAllowed(guardState) {
  return !guardState.teardownFailed && guardState.stopState === "done";
}

export function createReloadPgGuard({ root, copyDir, lifecycle, log = () => {} }) {
  if (typeof root !== "string" || !path.isAbsolute(root)
      || typeof copyDir !== "string" || !path.isAbsolute(copyDir)) {
    throw new Error("lifecycle-guard: root and copyDir must be ABSOLUTE paths");
  }
  if (!lifecycle || typeof lifecycle.stop !== "function") {
    throw new Error("lifecycle-guard: lifecycle.stop must be a function (the COPY's own lifecycle helper)");
  }

  const originalRunPtr = path.join(root, "target/verification/pg.run");
  const originalEnvPtr = path.join(root, "target/verification/pg.env");
  const copyRunPtr = path.join(copyDir, "target/verification/pg.run");
  const copyEnvPtr = path.join(copyDir, "target/verification/pg.env");

  let ownedId = null;
  let ownedRun = null;
  let stopState = "none"; // none | pending | attempted | done | failed
  let teardownFailed = false; // STICKY: never reset
  // Lifetime-pinned OPEN descriptors + their captured fstat identity. The held
  // fd makes the kernel refuse to reuse the inode, so ANY replacement — even a
  // same-tick, same-inode, same-contents recreation — is detectable.
  const pins = { dir: null, run: null, env: null };
  // Pin the copy directory NOW — its verified owned creation, BEFORE any
  // copy/start. The held O_DIRECTORY descriptor makes the kernel refuse to
  // reuse the inode; a later replacement is detected (never adopted) and the
  // pin is NEVER re-established afterwards. A failure leaves pins.dir null and
  // recordOwnedRun fails closed.
  pins.dir = openDirPin(copyDir);

  // Idempotent explicit release of every held descriptor (no double close).
  function releasePins() {
    for (const k of ["dir", "run", "env"]) {
      const pin = pins[k];
      if (pin !== null) {
        try { closeSync(pin.fd); } catch { /* bounded; never mask */ }
        pins[k] = null;
      }
    }
  }

  // --- pure filesystem predicates (stat only; the copy's own pg.run identity
  //     fields are read but NEVER echoed; pg.env contents are NEVER read) ----
  // Present = ANY filesystem presence (regular file, directory, symlink OR
  // DANGLING symlink), with FAIL-CLOSED stat semantics: only ENOENT counts as
  // absent; ANY other stat error is treated as PRESENT.
  const present = (p) => {
    const s = statSafe(p);
    if (s.ok) return true;
    return !s.absent; // stat error => fail CLOSED (present)
  };
  const isRegularNonSymlink = (p) => {
    const s = statSafe(p);
    if (!s.ok) return false; // ENOENT or ANY stat error: not verifiable => refuse
    return s.st.isFile() && !s.st.isSymbolicLink();
  };
  // A pointer still resolves to the HELD inode: lstat(path) must be a regular
  // non-symlink whose dev/ino equal the captured fstat identity. A replacement
  // (a different inode at the path) — inode reuse included — mismatches and is
  // refused; no adoption.
  function filePinHolds(pin, p) {
    if (pin === null) return false;
    try {
      // FRESH fstat of the HELD descriptor: it must still be open and still the
      // captured inode (a closed or swapped fd fails closed).
      const held = fstatSync(pin.fd, { bigint: true });
      // The PATH must still resolve to that SAME inode. A replacement — inode
      // reuse included — mismatches and is refused; never adopted.
      const cur = lstatSync(p, { bigint: true });
      return held.isFile() && cur.isFile() && !cur.isSymbolicLink()
        && held.dev === pin.dev && held.ino === pin.ino
        && held.dev === cur.dev && held.ino === cur.ino;
    } catch { return false; }
  }
  // The copy directory still resolves to the HELD directory inode.
  function dirPinHolds() {
    const pin = pins.dir;
    if (pin === null) return false;
    try {
      // FRESH fstat of the HELD directory descriptor (still open, still the
      // captured inode); the path must still resolve to that SAME inode.
      const held = fstatSync(pin.fd, { bigint: true });
      const cur = lstatSync(copyDir, { bigint: true });
      return held.isDirectory() && cur.isDirectory() && !cur.isSymbolicLink()
        && held.dev === pin.dev && held.ino === pin.ino
        && held.dev === cur.dev && held.ino === cur.ino;
    } catch { return false; }
  }

  const refuseTrackingAt = (runPtr, envPtr, label) => {
    for (const p of [runPtr, envPtr]) {
      if (present(p)) {
        // Safe data only: the PATH and the fact — never contents, never
        // adopted, never cleaned.
        return { ok: false, reason:
          `${label} PG tracking present (regular file, symlink or dangling symlink): ${p} — ` +
          `refused; LEFT ALONE (never adopted, never cleaned)` };
      }
    }
    return { ok: true };
  };

  function refuseOriginalTreeTracking() {
    return refuseTrackingAt(originalRunPtr, originalEnvPtr, "original-tree");
  }

  function refusePriorCopyTracking() {
    return refuseTrackingAt(copyRunPtr, copyEnvPtr, "copy (pre-start)");
  }

  function failStop(why) {
    // Sticky failure: never reset, never retried, never masked. Release the
    // held descriptors so a terminal failure never leaks an fd.
    teardownFailed = true;
    stopState = "failed";
    releasePins();
    log(`lifecycle-guard: ${why}`);
    return { ok: false, reason: why };
  }

  // PRE-COPY / PRE-START dir-pin checkpoint. The copy directory descriptor is
  // pinned at its verified owned creation (BEFORE any copy/start). The harness
  // calls this BEFORE copying and BEFORE any start: the held directory inode
  // must STILL be what the path resolves to. A replacement is refused here
  // (fail closed) — never adopted, and the pin is never re-established.
  function verifyOwnedCopyDir() {
    if (pins.dir === null) {
      return { ok: false, reason:
        "copy directory descriptor is not held (never pinned at owned creation) — refusing" };
    }
    if (!dirPinHolds()) {
      return { ok: false, reason:
        "copy directory no longer matches the held descriptor (replaced?; no adoption) — refusing" };
    }
    return { ok: true };
  }

  function recordOwnedRun() {
    if (stopState !== "none") {
      return failStop("recordOwnedRun called twice — never re-armed; halting");
    }
    if (!isRegularNonSymlink(copyRunPtr) || !isRegularNonSymlink(copyEnvPtr)) {
      return failStop("post-start tracking missing, symlinked or unverifiable (pg.run/pg.env) — halting; " +
        "fixture MUST NOT be used; no blind stop, no copy removal");
    }
    // The copy directory was pinned at its verified owned creation (BEFORE any
    // copy/start). It must STILL resolve to that held inode — a replacement is
    // detected, NEVER adopted, and the pin is never re-established after start.
    if (pins.dir === null) {
      return failStop("copy directory was not pinned at owned creation — halting");
    }
    if (!dirPinHolds()) {
      return failStop("copy directory replaced since owned creation (held-descriptor identity " +
        "mismatch) — halting; no adoption");
    }
    // OPEN + HOLD the pointer descriptors. O_NOFOLLOW + O_NONBLOCK + fstat
    // S_ISREG. Each failure releases whatever is already held (failStop ->
    // releasePins) and fails closed.
    pins.run = openFilePin(copyRunPtr);
    if (pins.run === null) {
      return failStop("could not hold a regular-file descriptor on pg.run at arm time " +
        "(symlink/special/unreadable) — halting; invalid state PRESERVED");
    }
    pins.env = openFilePin(copyEnvPtr);
    if (pins.env === null) {
      return failStop("could not hold a regular-file descriptor on pg.env at arm time — halting");
    }
    // pg.run is read ONLY through the held descriptor and ONLY to parse the
    // strict default-profile binding (values never echoed). pg.env is NEVER read.
    const identity = parseRunIdentityText(readAllViaFd(pins.run.fd));
    if (identity === null) {
      return failStop("pg.run invalid (default profile requires EXACTLY one NAME=, one ID= and one RUN= " +
        "field — no scale fields, no extras, no duplicates; NAME=df-m1-pg-<RUN>; 12/64-hex id; default " +
        "run format) — halting; invalid state PRESERVED");
    }
    // BEFORE marking pending (and before the env is relied upon on): FRESHLY
    // re-verify BOTH pointer descriptors against their held fds AND the
    // directory descriptor. pg.env content is NEVER read or exposed (held fd
    // only). Any mismatch fails closed and releases the descriptors.
    if (!filePinHolds(pins.run, copyRunPtr)) {
      return failStop("pg.run held descriptor no longer matches its path at arm time — halting; state PRESERVED");
    }
    if (!filePinHolds(pins.env, copyEnvPtr)) {
      return failStop("pg.env held descriptor no longer matches its path at arm time — halting; state PRESERVED");
    }
    if (!dirPinHolds()) {
      return failStop("copy directory held descriptor no longer matches its path at arm time — halting; no adoption");
    }
    ownedId = identity.id;
    ownedRun = identity.run;
    stopState = "pending";
    // Identity values are NEVER echoed (safe data only).
    log("lifecycle-guard: owned default-profile run armed (identity captured, not echoed)");
    return { ok: true };
  }

  function stopOwnedRunOnce() {
    if (stopState === "done") return { ok: true, reason: "already stopped (one-shot; never repeated)" };
    if (stopState !== "pending") {
      // 'none' (never armed), 'attempted' (a stop is in flight) or 'failed'
      // (sticky): NEVER stop blindly, NEVER retry, NEVER clear pointers.
      return { ok: false, reason:
        `stop not permitted in state '${stopState}' — no blind stop; tracking preserved` };
    }
    // Mark ATTEMPTED before the helper call: a SIGINT/TERM arriving DURING the
    // stop can never repeat it via another handler path.
    stopState = "attempted";

    // Copy-directory identity via the HELD descriptor: a swapped or same-tick
    // recreated copy directory is NEVER stopped blindly.
    if (!dirPinHolds()) {
      return failStop("copy directory replaced since arm (held-descriptor identity mismatch) — " +
        "refusing to stop; tracking KEPT");
    }
    // Pointers: regular non-symlink AND still the HELD inode (fstat-vs-lstat). A
    // pointer REPLACED even with IDENTICAL contents / a reused inode is refused;
    // no adoption.
    const runStat = statSafe(copyRunPtr);
    const envStat = statSafe(copyEnvPtr);
    if (!runStat.ok || !envStat.ok
        || !runStat.st.isFile() || runStat.st.isSymbolicLink()
        || !envStat.st.isFile() || envStat.st.isSymbolicLink()) {
      return failStop("tracking missing, symlinked or unverifiable at stop — refusing to stop an " +
        "unverified run; pointer KEPT");
    }
    if (!filePinHolds(pins.run, copyRunPtr) || !filePinHolds(pins.env, copyEnvPtr)) {
      return failStop("pointer replaced since arm (held-inode identity mismatch — the held descriptor " +
        "defeats inode reuse) — refusing to stop; pointer KEPT; no adoption");
    }
    // Re-read pg.run VIA THE HELD descriptor and re-verify the exact identity.
    const identity = parseRunIdentityText(readAllViaFd(pins.run.fd));
    if (identity === null || identity.id !== ownedId || identity.run !== ownedRun) {
      return failStop("pg.run no longer matches the recorded run (replaced/changed) — refusing " +
        "to stop; pointer KEPT; no adoption");
    }
    try {
      lifecycle.stop(); // SINGLE bounded attempt through the helper ONLY.
    } catch (e) {
      // The error BODY is never echoed (it may carry credentials/private logs):
      // only a fixed code/name, if any.
      const code = (e && typeof e.code === "string") ? e.code : (e && e.name) || "error";
      return failStop(`single lifecycle stop attempt FAILED (${code}) — pointer KEPT, ` +
        `failing closed; no retry`);
    }
    if (present(copyRunPtr) || present(copyEnvPtr)) {
      return failStop("helper reported success but tracking remains (incl. symlinks) — " +
        "failing closed; pointer KEPT");
    }
    stopState = "done";
    log("lifecycle-guard: owned copy fixture stopped; tracking verified absent");
    return { ok: true };
  }

  function verifyRemovable() {
    // Re-check IMMEDIATELY before ANY removal: cleanly-done state, no sticky
    // failure, copy-directory identity (held descriptor vs path — path-root
    // substitution) and pointer absence (late tracking). ANY uncertainty refuses
    // removal — the state is PRESERVED, never rm'd.
    if (stopState !== "done") {
      return { ok: false, reason: `teardown not cleanly done (state '${stopState}') — removal REFUSED` };
    }
    if (teardownFailed) {
      return { ok: false, reason: "sticky teardown failure — removal REFUSED; state PRESERVED" };
    }
    if (pins.dir === null) {
      return { ok: false, reason: "copy directory descriptor not held — removal REFUSED" };
    }
    if (!dirPinHolds()) {
      return { ok: false, reason: "copy directory identity changed since arm (path substitution?) " +
        "— removal REFUSED; state PRESERVED" };
    }
    if (present(copyRunPtr) || present(copyEnvPtr)) {
      return { ok: false, reason: "copy tracking present at removal time (late tracking) — " +
        "removal REFUSED; state PRESERVED" };
    }
    return { ok: true };
  }

  function ownedRunId() {
    // The recorded container id — exposed to the caller ONLY when the CURRENT
    // state fully re-verifies (pending + held descriptors + pointers regular
    // non-symlink + exact identity + copy identity). The guard NEVER logs it;
    // callers must NEVER echo it. ANY failure returns null (fail closed).
    if (stopState !== "pending" || pins.run === null || pins.env === null) return null;
    if (!dirPinHolds()) return null;
    const runStat = statSafe(copyRunPtr);
    const envStat = statSafe(copyEnvPtr);
    if (!runStat.ok || !envStat.ok
        || !runStat.st.isFile() || runStat.st.isSymbolicLink()
        || !envStat.st.isFile() || envStat.st.isSymbolicLink()) return null;
    if (!filePinHolds(pins.run, copyRunPtr) || !filePinHolds(pins.env, copyEnvPtr)) return null;
    const identity = parseRunIdentityText(readAllViaFd(pins.run.fd));
    if (identity === null || identity.id !== ownedId || identity.run !== ownedRun) return null;
    return ownedId; // caller must never log/echo it
  }

  function state() {
    return { stopState, teardownFailed }; // states only; identity never exposed
  }

  // Idempotent explicit release of every held descriptor. Safe to call on every
  // terminal branch (final teardown, refused arming, sticky failure) and more
  // than once — never double-closes, never leaks, never deletes anything.
  function close() {
    releasePins();
  }

  // TEST seam: booleans ONLY — never fd numbers, identity values or contents.
  function pinsOpen() {
    return { dir: pins.dir !== null, run: pins.run !== null, env: pins.env !== null };
  }

  // Identity-checked PINNED env read. The arm (recordOwnedRun) can be LONG past
  // by the time the env is actually used (classpath export / sbt / watcher run
  // in between); pg.env could have been replaced in the meantime. This re-verifies
  // ALL held owned pins (dir + pg.run + pg.env) IMMEDIATELY, then hands the
  // caller's bounded SYNCHRONOUS callback the held env descriptor so the CALLER
  // reads the exact fd via position 0. The guard NEVER reads, returns, stores or
  // logs the env contents — it only verifies the pins and passes the held fd.
  // ANY failure is fail-closed (no adoption, no secret logging).
  function withOwnedEnvDescriptor(callback) {
    if (typeof callback !== "function") {
      return { ok: false, reason: "withOwnedEnvDescriptor: a synchronous callback is required" };
    }
    if (stopState !== "pending") {
      return { ok: false, reason: `pinned env read refused in stop state '${stopState}' (not armed)` };
    }
    if (pins.dir === null || pins.run === null || pins.env === null) {
      return { ok: false, reason: "held descriptors missing — pinned env read refused" };
    }
    if (!dirPinHolds() || !filePinHolds(pins.run, copyRunPtr) || !filePinHolds(pins.env, copyEnvPtr)) {
      return { ok: false, reason: "held descriptor identity mismatch (replaced?) — pinned env read refused; no adoption" };
    }
    // The callback receives the HELD env fd and reads it via position 0. The
    // guard does NOT touch the contents (pass-through only; never logged).
    try {
      return { ok: true, result: callback(pins.env.fd) };
    } catch (e) {
      // Fail CLOSED with a FIXED reason — the callback's error.message is NEVER
      // echoed (arbitrary text is not safe even truncated: a future callback
      // could embed contents). ONLY an own DATA "safeCode" property whose value
      // is EXACTLY one of the FIXED pgenv_* codes may be surfaced; a GETTER is
      // never invoked (no arbitrary code runs) and any unrecognized token —
      // well-shaped or not — is ignored. The failure is STICKY: teardownFailed
      // latches (the run verdict can never pass and the copy is preserved),
      // while stopState stays 'pending' so the verified PG still receives
      // exactly ONE safe stopOwnedRunOnce.
      teardownFailed = true;
      let code = null;
      try {
        const desc = Object.getOwnPropertyDescriptor(e, "safeCode");
        if (desc !== undefined && "value" in desc
            && typeof desc.value === "string" && SAFE_SAFE_CODES.has(desc.value)) {
          code = desc.value;
        }
      } catch { /* an unreadable/ accessor property is NEVER invoked; ignored */ }
      return {
        ok: false,
        reason: code
          ? `pinned env read callback failed (fail closed): code ${code}`
          : "pinned env read callback failed (fail closed)",
      };
    }
  }

  return {
    refuseOriginalTreeTracking,
    refusePriorCopyTracking,
    verifyOwnedCopyDir,
    recordOwnedRun,
    stopOwnedRunOnce,
    verifyRemovable,
    ownedRunId,
    state,
    close,
    pinsOpen,
    withOwnedEnvDescriptor,
    pointers: { originalRunPtr, originalEnvPtr, copyRunPtr, copyEnvPtr },
  };
}
