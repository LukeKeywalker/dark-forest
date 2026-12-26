#!/usr/bin/env bash
# tools/engine/m4-restore.sh — M4-P isolated backup/restore evidence gate (STATIC DRAFT).
#
# Status: WRITTEN (static-only slot — NOTHING compiled, run or containerized; the first real
# execution awaits the coordinator's explicit followup grant). Owner: M4-P worker. Owned
# draft paths: `target/verification/m4-P-draft/{tools/engine/m4-restore.sh,
# tools/engine/m4-restore.md, postgres/src/test/scala/darkforest/postgres/M4RestoreSpec.scala}`.
# Read-only consumed contracts: `tools/engine/pg-lifecycle.sh`, `tools/engine/pg-guard.sh`,
# `tools/engine/m4-slot.sh` (patterns mirrored; NEVER modified), `tools/engine/contract.md` §4
# (synthetic-only credentials). Normative evidence contract: `tools/engine/m4-restore.md`.
#
# WHAT THIS GATE PROVES (rewrite plan §4 "backup restore"; e2e.md "Rehearsal")
#   A credible, mandatory, reproducible M4 isolated backup/restore check over the REAL
#   PostgreSQL fixture — NOT the M5 SQLite import:
#     SEED    phase: `M4RestoreSpec` (default fixture DB via PgTestEnv) builds a fresh
#             synthetic source state through the REAL PgStore (claims/audit/journal,
#             management + explanation jobs, archived + terminal tombstones, hidden
#             history/ingest, creation outbox awaiting reconciliation, grants, receipts,
#             max revision) and asserts the baseline invariants.
#     RESTORE phase: `pg_dump -Fc | pg_restore --exit-on-error` PIPED INSIDE THE SAME
#             RUN-OWNED CONTAINER (pipefail; NO raw dump file is ever stored or emitted)
#             into a NEW database created `TEMPLATE template0` in the SAME run-owned
#             tmpfs — never a second container, never a host path.
#     VERIFY  phase: `M4RestoreSpec` (verify mode) connects to BOTH databases — the probe
#             location is DERIVED BY THE SPEC from the strictly validated fixture URL (same
#             host:port, fixed different database); the driver NEVER passes any database
#             location — and asserts independent row counts + deterministic content equality
#             (SHA-256 digests; no content in any failure output) for ALL tables and identity
#             sequences, owner/revision, history authorization, receipts/replay, NO duplicate
#             effects / NO dispatch, source-unchanged under isolated restore validation
#             writes, and the recheck-after-explicit-Release (restoration only).
#
# USAGE
#   bash tools/engine/m4-restore.sh NEW-SLUG
#
#   NEW-SLUG  fresh evidence slug -> target/verification/m4-restore-<slug>/ (refuses
#             overwrite/symlinks). Allowed: [A-Za-z0-9][A-Za-z0-9._-]{0,63}.
#
# SAFETY MODEL (mirrors m4-slot.sh / pg-guard.sh conventions; nothing here is novel risk):
#   * The fixture is the EXISTING single guarded default lifecycle (`pg-lifecycle.sh start`,
#     default profile): a UNIQUE LABELED run-owned container, bounded memory/cpu, a bounded
#     run-owned tmpfs for PGDATA, loopback-only RANDOM host port, --rm. NO second container,
#     NO other containers are ever touched, NO image is pulled.
#   * Run ownership is verified EXACTLY (all three labels + exact run id + AutoRemove +
#     running + loopback port agreement with the dedicated fixture) BEFORE any dump/restore.
#   * Teardown is the guard's SINGLE verified stop through `pg-lifecycle.sh stop` ONLY —
#     never retried, never timeout-wrapped, never force-removed; the probe database dies
#     with the run-owned tmpfs (no standalone deletion, ever).
#   * Preflight fails closed on: pin drift, ANY pre-existing tracking (pg.run/pg.env/e2e.lock,
#     incl. symlinks), a non-idle fixture, missing tools, an existing evidence dir.
#   * The synthetic env file is sourced INTERNALLY (verify-style `set -a`) exactly like
#     m4-slot.sh; it is NEVER copied, read via tools, echoed or otherwise displayed.
#     Credentials are synthetic-only (contract.md §4). NO secret value is EVER placed on
#     process argv: every in-container PG client (psql -X -w, pg_dump -w, pg_restore -w)
#     authenticates over the container's LOCAL UNIX SOCKET under the image's local-trust
#     auth — no password, prompt or argv material at all.
#   * The build lock (flock -x on the pin file, fd 9) is held through verified teardown and
#     MUST be free after release or the run FAILS (m4-slot.sh convention).
#   * Evidence is sanitized: pre/post source hash manifests (allowlisted extensions only,
#     the m4-slot snapshot pattern), PER-PHASE prior-XML preservation, a FRESH-XML gate per
#     phase (exact suite class, positive tests, ZERO skips/errors/failures, the expected
#     phase token — a missing/stale/absent XML is NEVER a green), a sanitized meta.txt
#     (slug/rc/UTC/phase-ran facts ONLY — never container id, run id, port, password) and
#     private sbt logs (never displayed).
#
# BOUNDS: two bounded foreground sbt children (SEED_MAX_S / VERIFY_MAX_S) + one bounded
#         dump/restore pipe; lifecycle/guard calls are never timeout-wrapped.
set -euo pipefail
umask 077

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
die() { echo "m4-restore: $*" >&2; exit 1; }

PIN_FILE="$ROOT/project/build.properties"
PIN_INODE=2936910; PIN_SIZE=18
PIN_SHA="5c151cfd124dfbc97684cabe1850778140273a2fdbd0a20072a1ab08d59c830e"
VERIF="$ROOT/target/verification"
LIFECYCLE="$ROOT/tools/engine/pg-lifecycle.sh"
GUARD="$ROOT/tools/engine/pg-guard.sh"

# Bounded foreground phases (m4-slot-style; lifecycle/guard are NEVER wrapped).
SEED_MAX_S=570
RESTORE_MAX_S=300
VERIFY_MAX_S=570
LOCK_WAIT_S=600

# The restoration target: a NEW database in the SAME run-owned container/tmpfs, created
# from template0 (a pristine template — no template1 session additions). Fixed name is
# safe: the container is unique and run-owned, so the name can never collide or pre-exist.
# This name MUST equal M4RestoreSpec's fixed `ProbeDb`: the spec derives the probe URL
# itself from the strictly validated fixture URL — the driver NEVER passes a database
# location (DF_M4_RESTORE_URL is not set by this gate; the spec rejects it if present).
PROBE_DB="df_m4_restore_probe"
# The M4 restore spec (single owned suite; combined into ONE sbt argument, m4-slot style).
SPEC="darkforest.postgres.M4RestoreSpec"

# Explicit, bounded toolchain (identical pins to m4-slot.sh / ./verify).
export JAVA_HOME="/usr/lib/jvm/java-21-openjdk-amd64"
NODE_HOME="$HOME/.nvm/versions/node/v24.22.3"
export PATH="$JAVA_HOME/bin:$NODE_HOME/bin:$HOME/.sdkman/candidates/sbt/current/bin:$PATH"
export SBT_OPTS="-Xmx1536m -XX:ActiveProcessorCount=2"

# --- usage / argument parsing -------------------------------------------------
(( $# == 1 )) || { echo "usage: bash tools/engine/m4-restore.sh NEW-SLUG" >&2; exit 2; }
SLUG="$1"
[[ "$SLUG" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ ]] || die "invalid slug '$SLUG'"

# --- tool availability (fail closed BEFORE any side effect) ---------------------
command -v timeout >/dev/null 2>&1 || die "GNU timeout required but not found"
command -v sbt >/dev/null 2>&1 || die "sbt not on the pinned PATH"
command -v python3 >/dev/null 2>&1 || die "python3 required (sanitized XML gate) but not found"
command -v docker >/dev/null 2>&1 || die "docker is not available"
docker info >/dev/null 2>&1 || die "docker daemon is not reachable (no sudo available to fix)"
[[ -x "$LIFECYCLE" ]] || die "pg-lifecycle.sh absent or not executable"
[[ -f "$GUARD" ]] || die "pg-guard.sh absent"

# --- preflight checks (m4-slot.sh pattern; return nonzero; callers decide) -------
check_pin() {
  local f="$PIN_FILE" ino sz sha
  [[ -f "$f" && ! -L "$f" ]] || { echo "m4-restore: pin file $f missing or symlinked" >&2; return 1; }
  read -r ino sz <<<"$(stat -c '%i %s' "$f")"
  [[ "$ino" == "$PIN_INODE" && "$sz" == "$PIN_SIZE" ]] \
    || { echo "m4-restore: pin file changed (inode $ino size $sz; expected $PIN_INODE/$PIN_SIZE)" >&2; return 1; }
  sha="$(sha256sum "$f")"; sha="${sha%% *}"
  [[ "$sha" == "$PIN_SHA" ]] || { echo "m4-restore: pin file SHA256 mismatch" >&2; return 1; }
}
check_no_tracking() {
  local f
  for f in pg.run pg.env e2e.lock; do
    [[ ! -e "$VERIF/$f" && ! -L "$VERIF/$f" ]] || {
      echo "m4-restore: pre-existing $VERIF/$f (incl. symlink) — refusing; state left alone (no auto-clean)" >&2
      return 1; }
  done
}
check_pg_idle() {
  local out
  out="$("$LIFECYCLE" status 2>/dev/null)" || {
    echo "m4-restore: pg-lifecycle status failed — cannot verify fixture is idle" >&2
    return 1; }
  [[ "$out" == "not running" ]] || { echo "m4-restore: pg fixture status is not 'not running' — refusing" >&2; return 1; }
}
check_pin         || die "pin preflight failed"
check_no_tracking || die "tracking preflight failed"
check_pg_idle     || die "pg-idle preflight failed"

# --- pre/post source hash manifests (m4-slot.sh snapshot pattern: POSITIVE allowlist of
# source/script/doc extensions only; prunes target/, node_modules/, .git/, dist/, cache/,
# generated/, stainless-dist, fixtures, *.log, *.env, secret/credential names; symlinks are
# not regular files and are skipped). Evidence only; drift is a loud auxiliary failure.
snapshot() {
  local out="$1" f r; local -a roots=()
  for r in core wire browser memory postgres server laws verification e2e \
           characterization tools project docs; do
    [[ -d "$r" ]] && roots+=("$r")
  done
  {
    for f in build.sbt verify dev package.json package-lock.json; do
      [[ -f "$f" && ! -L "$f" ]] && sha256sum "$f"
    done
    find "${roots[@]}" -type f \
      \( -name '*.scala' -o -name '*.sbt' -o -name '*.sh' -o -name '*.md' \
         -o -name '*.py'  -o -name '*.mjs' -o -name '*.cjs' -o -name '*.js' \
         -o -name '*.ts'  -o -name '*.json' -o -name '*.properties' \
         -o -name '*.html' -o -name '*.css' -o -name '*.conf' \
         -o -name '*.yml' -o -name '*.yaml' -o -name '*.sql' -o -name 'run' \) \
      -not -path '*/target/*'      -not -path '*/node_modules/*' \
      -not -path '*/.git/*'        -not -path '*/dist/*' \
      -not -path '*/cache/*'       -not -path '*/generated/*' \
      -not -path 'tools/engine/stainless-dist/*' \
      -not -path 'characterization/fixtures/*' -not -path '*/fixtures/*' \
      -not -path 'docs/milestones/*' \
      -not -name '*.log' -not -name '*.env' \
      -not -name '*secret*' -not -name '*credential*' \
      -print0 | sort -z | xargs -0 -r sha256sum
  } > "$out"
}

# --- fresh evidence directory (refuse overwrite / symlinks) ----------------------
mkdir -p "$VERIF"
EVID="$VERIF/m4-restore-$SLUG"
[[ ! -e "$EVID" && ! -L "$EVID" ]] || die "$EVID already exists (or is a symlink) — refusing overwrite"
mkdir "$EVID" || die "could not create $EVID"

# --- serialization lock (fd 9 over the pin file; read-only, NEVER truncated) ------
exec 9<"$PIN_FILE"
exec 8<"$PIN_FILE"                    # read-only probe fd
flock -n 8 || die "build lock is BUSY before start — refusing"
exec 8>&-
flock -x -w "$LOCK_WAIT_S" 9 || die "could not acquire build lock within ${LOCK_WAIT_S}s"
check_pin || die "pin re-check after lock acquisition failed"

# --- PG fixture (guarded; NEVER timeout-wrapped; guard/lifecycle contract) ---------
# shellcheck disable=SC1090
source "$GUARD" || die "pg-guard contract violation"
refuse_prior_pg_tracking || die "pre-existing PG run tracking — refusing to launch; state left alone"
"$LIFECYCLE" start || die "pg-lifecycle start failed"
record_owned_run || die "post-start fixture state invalid — halting; not using this fixture; pointer KEPT"

on_exit() {
  local rc=$?
  stop_owned_run_once || true
  (( rc != 0 )) && exit "$rc"
  (( TEARDOWN_FAILED == 1 )) && exit 1
  exit 0
}
trap_signal() { exit "$1"; }
trap on_exit EXIT
trap 'trap_signal 130' INT
trap 'trap_signal 143' TERM

[[ -f "$PG_ENV_FILE" ]] || die "pg-lifecycle start did not produce $PG_ENV_FILE"
# Synthetic env sourced INTERNALLY only (m4-slot/verify pattern); never copied/read/displayed.
set -a; # shellcheck disable=SC1090
source "$PG_ENV_FILE"; set +a

# --- EXACT container-identity verification BEFORE any dump/restore ---------------
# The verified container ID + all three labels + AutoRemove + running + the EXACT single
# loopback port mapping + the run-owned bounded tmpfs must agree with the dedicated fixture
# this gate started — scoped to the RUN-OWNED container ONLY (never another container).
# Recorded identity values are compared, NEVER echoed (pg-guard contract). A mismatch is
# ambiguity: fail closed, keep the pointer, teardown via the single verified stop.
CID="$PG_OWNED_ID"
[[ -n "$CID" ]] || die "guard recorded no container id — halting; pointer KEPT"
container_running() { [[ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null || echo false)" == "true" ]]; }
container_label() { docker inspect -f "{{index .Config.Labels \"$2\"}}" "$1" 2>/dev/null || true; }
container_running "$CID" || die "tracked container is not running — halting; pointer KEPT"
[[ "$(container_label "$CID" darkforest.m1)" == "1" ]] \
  || die "container lacks the darkforest.m1 label — halting; pointer KEPT"
[[ "$(container_label "$CID" darkforest.lifecycle)" == "pg" ]] \
  || die "container lacks the darkforest.lifecycle=pg label — halting; pointer KEPT"
[[ "$(container_label "$CID" darkforest.run)" == "$PG_OWNED_RUN" ]] \
  || die "container run label does not match the recorded run — halting; pointer KEPT"
[[ "$(docker inspect -f '{{.HostConfig.AutoRemove}}' "$CID" 2>/dev/null || echo false)" == "true" ]] \
  || die "container is not --rm (AutoRemove) — halting; pointer KEPT"
# EXACTLY ONE port mapping for 5432/tcp (never head -1: an extra mapping is ambiguity),
# loopback-only, and in agreement with the dedicated fixture's env record.
MAP_COUNT="$(docker port "$CID" 5432/tcp 2>/dev/null | grep -c . || true)"
[[ "$MAP_COUNT" == "1" ]] \
  || die "expected EXACTLY one 5432/tcp port mapping (found ${MAP_COUNT:-0}) — ambiguous; halting; pointer KEPT"
PORT_LINE="$(docker port "$CID" 5432/tcp 2>/dev/null)" || PORT_LINE=""
[[ "$PORT_LINE" == 127.0.0.1:* ]] \
  || die "mapped port is not loopback-only (refusing a non-loopback fixture) — halting; pointer KEPT"
[[ "${PORT_LINE##*:}" == "${DF_PG_PORT:-}" && -n "${DF_PG_PORT:-}" ]] \
  || die "mapped loopback port does not agree with the dedicated fixture record — halting; pointer KEPT"
PORT="${PORT_LINE##*:}"
# Run-owned bounded tmpfs at the PGDATA destination (default-profile bounds) and NO other
# mounts: the fixture data lives ONLY in the run-owned tmpfs of THIS container.
TMPFS_SPEC="$(docker inspect -f '{{index .HostConfig.Tmpfs "/var/lib/postgresql/data"}}' "$CID" 2>/dev/null || true)"
[[ -n "$TMPFS_SPEC" ]] \
  || die "no run-owned tmpfs at /var/lib/postgresql/data — halting; pointer KEPT"
[[ "$TMPFS_SPEC" == *noexec* && "$TMPFS_SPEC" == *nosuid* && "$TMPFS_SPEC" == *size=256m* ]] \
  || die "tmpfs bounds/flags unexpected for the default profile — halting; pointer KEPT"
MOUNT_COUNT="$(docker inspect -f '{{len .Mounts}}' "$CID" 2>/dev/null || echo -1)"
[[ "$MOUNT_COUNT" == "0" ]] \
  || die "unexpected mount(s) beyond the run-owned tmpfs on the tracked container — halting; pointer KEPT"

echo "m4-restore: fixture verified (labels + single loopback mapping + run-owned tmpfs agree; identity values not echoed)"

# --- phase runners (bounded foreground children; private logs; rc never masked) ---
AUX_FAILED=0
XML_ROOT="$ROOT/postgres/target/test-reports"

# PRESERVE prior exact-module test-report XML flat in prior/ before EVERY phase
# (m4-slot.sh pattern; nothing deleted; symlinks refused; per-phase prefix so a prior
# phase's preserved XML is never clobbered).
preserve_prior_xml() { # phase
  local phase="$1" x base
  [[ -d "$XML_ROOT" ]] || return 0
  mkdir -p "$EVID/prior"
  for x in "$XML_ROOT"/*.xml; do
    [[ -e "$x" ]] || continue
    [[ -f "$x" && ! -L "$x" ]] || die "prior test-report '$x' is not a regular nonsymlink file"
    base="$(basename "$x")"
    cp -- "$x" "$EVID/prior/postgres__${phase}__${base}"
  done
}

# FRESH-XML gate (a missing/stale/absent XML is NEVER a green): require a FRESH report for
# the EXACT suite class, positive tests, ZERO skips/errors/failures, and a testcase carrying
# the expected phase token. Sanitized summary (names/counts only) lands in the evidence dir.
verify_phase_xml() { # phase phase-token marker
  local phase="$1" token="$2" marker="$3"
  local out="$EVID/${phase}-xml-summary.txt" rc=0
  set +e
  python3 -B - "$marker" "$out" "$XML_ROOT" "$SPEC" "$token" <<'PY'
import sys, os, glob, xml.etree.ElementTree as ET
marker, summary, xmlroot, suite, token = sys.argv[1:6]
mt = os.path.getmtime(marker)
lines, bad = [], []
fresh = 0
for x in sorted(glob.glob(os.path.join(xmlroot, "*.xml"))):
    if os.path.islink(x):
        bad.append("symlink test-report: %s" % x); continue
    if os.path.getmtime(x) <= mt:
        continue  # stale; not from this phase
    try:
        r = ET.parse(x).getroot()
    except Exception:
        bad.append("unparseable test-report: %s" % x); continue
    if r.tag != "testsuite":
        bad.append("root not <testsuite>: %s" % x); continue
    if (r.get("name") or "") != suite:
        continue  # a different suite's report; not this phase's evidence
    vals = [r.get(k) for k in ("tests", "errors", "failures", "skipped")]
    if any(v is None for v in vals):
        bad.append("missing tests/errors/failures/skipped attr: %s" % x); continue
    t, e, f, sk = (int(v) for v in vals)
    cases = [c.get("name") or "" for c in r.findall("testcase")]
    if t < 1:
        bad.append("zero tests: %s" % x)
    if e or f or sk:
        bad.append("errors=%d failures=%d skipped=%d: %s" % (e, f, sk, x))
    if not any(token in c for c in cases):
        bad.append("no testcase carrying phase token '%s': %s" % (token, x))
    fresh += 1
    lines.append("%s tests=%d errors=%d failures=%d skipped=%d" % (suite, t, e, f, sk))
if fresh == 0:
    bad.append("NO fresh test-report XML for exact suite %s" % suite)
with open(summary, "w") as fh:
    fh.write("# sanitized fresh XML gate for %s (phase token '%s'); names/counts only\n" % (suite, token))
    fh.write("# marker: %s\n" % marker)
    fh.write("\n".join(lines) + "\n" if lines else "(no fresh XML)\n")
if bad:
    for b in bad:
        print("m4-restore: " + b, file=sys.stderr)
    sys.exit(1)
print("m4-restore: fresh XML gate OK — %s" % "; ".join(lines))
PY
  rc=$?
  set -e
  return "$rc"
}

run_phase() { # phase-name max-secs phase-token env-assignments... -- sbt-args...
  local phase="$1" max="$2" token="$3"; shift 3
  local -a envs=()
  while [[ "$1" != "--" ]]; do envs+=("$1"); shift; done
  shift
  local log="$EVID/${phase}.log" marker="$EVID/${phase}.xml-fresh.marker" rc=0
  # (a) preserve prior XML evidence BEFORE the phase (nothing deleted).
  preserve_prior_xml "$phase"
  # (b) mark time, then run the bounded foreground sbt child.
  touch "$marker" || { echo "m4-restore: could not touch the fresh XML marker" >&2; return 1; }
  echo "m4-restore: phase $phase (bounded sbt; private log kept)"
  set +e
  env "${envs[@]}" timeout --signal=TERM --kill-after=20s "$max" \
    sbt -batch "$@" >"$log" 2>&1
  rc=$?
  set -e
  echo "m4-restore: phase $phase finished rc=$rc (raw log private: $log)"
  (( rc == 0 )) || return "$rc"
  # (c) FRESH-XML gate: no false green on a missing/stale/absent or non-conforming report.
  if ! verify_phase_xml "$phase" "$token" "$marker"; then
    echo "m4-restore: phase $phase FRESH-XML gate FAILED" >&2
    return 1
  fi
  return 0
}

START_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
snapshot "$EVID/manifest-pre.sha256"
# Phase ATTEMPT bookkeeping: a phase that does not run (upstream failure) is recorded as
# NOT run in meta.txt — phases are never silently absent.
SEED_RAN=0; RESTORE_RAN=0; VERIFY_RAN=0
SEED_RC=1; RESTORE_RC=1; VERIFY_RC=1

# --- PHASE 1: SEED (real PgStore builds the source state on the default fixture) --
SEED_RAN=1
if run_phase seed "$SEED_MAX_S" "phase=seed" "DF_M4_RESTORE_PHASE=seed" -- "postgres/testOnly $SPEC"; then
  SEED_RC=0
else
  SEED_RC=$?
fi

# --- PHASE 2: RESTORE (piped INSIDE the same run-owned container; NO raw dump) ----
# pipefail: a nonzero pg_dump OR pg_restore (--exit-on-error) fails the pipe. The custom-format
# stream stays in memory between the two `docker exec` children — never a file, never a
# terminal. NO secret value ever appears on argv: the in-container clients authenticate over
# the container's LOCAL UNIX SOCKET under local trust (psql -X -w / pg_dump -w / pg_restore
# -w never prompt, never carry password material).
if (( SEED_RC == 0 )); then
  RESTORE_RAN=1
  echo "m4-restore: phase restore (piped pg_dump | pg_restore inside the run-owned container)"
  set +e
  # 1) NEW database from template0 in the SAME container/tmpfs. The probe name can never
  #    pre-exist (unique run-owned container); ON_ERROR_STOP makes any failure loud.
  timeout "$RESTORE_MAX_S" docker exec -i "$CID" \
    psql -X -w -U "$DF_PG_USER" -d "$DF_PG_DB" -v ON_ERROR_STOP=1 \
    -c "CREATE DATABASE $PROBE_DB TEMPLATE template0" >>"$EVID/restore.log" 2>&1
  create_rc=$?
  if (( create_rc == 0 )); then
    # 2) The dump/restore PIPE (both children in the SAME verified container). The stream
    #    stays in memory between the two children — never a file, never emitted.
    set -o pipefail
    {
      timeout "$RESTORE_MAX_S" docker exec -i "$CID" \
        pg_dump -w -Fc -U "$DF_PG_USER" -d "$DF_PG_DB" \
        | timeout "$RESTORE_MAX_S" docker exec -i "$CID" \
            pg_restore -w -U "$DF_PG_USER" -d "$PROBE_DB" --exit-on-error
    } >>"$EVID/restore.log" 2>&1
    RESTORE_RC=$?
    set +o pipefail
  else
    RESTORE_RC=$create_rc
    echo "m4-restore: probe database creation FAILED (rc=$create_rc)" >&2
  fi
  set -e
  echo "m4-restore: phase restore finished rc=$RESTORE_RC (raw log private: $EVID/restore.log)"
fi

# --- PHASE 3: VERIFY (both DBs; independent counts/content/sequences/invariants) --
# NO database location is passed to the JVM: the spec derives the probe URL itself from the
# strictly validated PgTestEnv fixture URL (same host:port, fixed different database).
if (( SEED_RC == 0 && RESTORE_RC == 0 )); then
  VERIFY_RAN=1
  if run_phase verify "$VERIFY_MAX_S" "phase=verify" \
      "DF_M4_RESTORE_PHASE=verify" \
      -- "postgres/testOnly $SPEC"; then
    VERIFY_RC=0
  else
    VERIFY_RC=$?
  fi
fi

# --- postlude — ALWAYS runs (success OR failure); nothing masks rc ----------------
POSTLUDE_OK=1
# Single verified stop BEFORE any success report (never retried; guard contract).
stop_owned_run_once || { echo "m4-restore: fixture teardown FAILED — pointer KEPT" >&2; AUX_FAILED=1; }
# Post-verification: pin / tracking absence / pg status — even after failure.
check_pin         || { echo "m4-restore: POST pin check FAILED" >&2; POSTLUDE_OK=0; }
check_no_tracking || { echo "m4-restore: POST tracking check FAILED" >&2; POSTLUDE_OK=0; }
check_pg_idle     || { echo "m4-restore: POST pg-status check FAILED" >&2; POSTLUDE_OK=0; }
# Release the lock; a NON-FREE lock afterwards is a hard failure, never a warn.
flock -u 9 2>/dev/null || { echo "m4-restore: lock release failed" >&2; POSTLUDE_OK=0; }
exec 8<"$PIN_FILE"
if flock -n 8; then
  echo "m4-restore: build lock confirmed FREE after release"
else
  echo "m4-restore: build lock NOT free after release — FAILING closed" >&2
  POSTLUDE_OK=0
fi
exec 8>&-

END_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# Source drift between pre/post manifests is a loud auxiliary failure (evidence only).
snapshot "$EVID/manifest-post.sha256"
if ! cmp -s "$EVID/manifest-pre.sha256" "$EVID/manifest-post.sha256"; then
  echo "m4-restore: SOURCE DRIFT DETECTED between pre/post manifests (bounded diff):" >&2
  { diff "$EVID/manifest-pre.sha256" "$EVID/manifest-post.sha256" | head -20 >&2; } || true
  AUX_FAILED=1
fi

# Sanitized meta (slug/rc/UTC/phase-attempt facts ONLY; never container id, run id, port,
# password). Phase ATTEMPTS are explicit: a phase not attempted after an upstream failure is
# recorded as such — no silently absent phase.
{
  echo "slug=$SLUG"
  echo "start=$START_UTC end=$END_UTC"
  echo "seed_ran=$SEED_RAN seed_rc=$SEED_RC"
  echo "restore_ran=$RESTORE_RAN restore_rc=$RESTORE_RC"
  echo "verify_ran=$VERIFY_RAN verify_rc=$VERIFY_RC"
  echo "aux_failed=$AUX_FAILED postlude_ok=$POSTLUDE_OK"
  echo "evidence=$EVID"
} > "$EVID/meta.txt"

# Faithful exit: a nonzero phase rc is reported VERBATIM; auxiliary failures only ADD one.
final_rc=0
(( SEED_RC == 0 && RESTORE_RC == 0 && VERIFY_RC == 0 )) || final_rc=1
(( final_rc == 0 && (AUX_FAILED == 1 || POSTLUDE_OK == 0) )) && final_rc=1
echo "m4-restore: gate complete (slug=$SLUG seed=$SEED_RC restore=$RESTORE_RC verify=$VERIFY_RC final=$final_rc); evidence: $EVID"
exit "$final_rc"
