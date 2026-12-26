# tools/engine/pg-guard.sh — shared SOURCE-ONLY caller-safety guard for the
# run-owned PostgreSQL fixture lifecycle wrappers (e2e/run, verify, dev; reusable
# by the scale runner via `record_owned_run scale`).
#
# CALLER CONTRACT — the sourcing wrapper MUST set, BEFORE sourcing:
#   ROOT       absolute path to the repository root, and
#   LIFECYCLE  absolute path to tools/engine/pg-lifecycle.sh.
# Sourcing is side-effect free beyond defining this API: NO traps are installed,
# NO commands run, and NO tracking file is created, read, modified or deleted
# until a guard function is explicitly called. The guard NEVER deletes tracking,
# NEVER runs Docker or any real command directly (the lifecycle helper is invoked
# only through "$LIFECYCLE"), and NEVER echoes recorded run identity values.
#
# API — shell variables (defined by sourcing; kept by the guard):
#   PG_RUN_FILE / PG_ENV_FILE   derived run-tracking pointers (under ROOT)
#   PG_OWNED_ID / PG_OWNED_RUN  the ACTUAL recorded (non-secret) run identity
#   PG_STOP_STATE               none | pending | attempted | done | failed
#   TEARDOWN_FAILED             1 once any teardown failed (STICKY; never reset)
#
# API — functions:
#   refuse_prior_pg_tracking            preflight: refuse pre-existing/symlinked tracking
#   record_owned_run [default|scale]    verify post-start state; NONZERO rc => STOP NOW
#   stop_owned_run_once                 single verified stop attempt (never retried)

# Fail closed on a contract violation instead of deriving bogus paths.
if [[ -z "${ROOT:-}" || "${ROOT}" != /* || -z "${LIFECYCLE:-}" || "${LIFECYCLE}" != /* ]]; then
  echo "pg-guard: caller contract violated: ROOT and LIFECYCLE must be set to ABSOLUTE paths before sourcing" >&2
  return 1
fi

# --- derived pointers (pure assignments; no I/O) -----------------------------------------------
PG_RUN_FILE="$ROOT/target/verification/pg.run"
PG_ENV_FILE="$ROOT/target/verification/pg.env"

# --- ownership bookkeeping (values are NEVER echoed by this guard) ------------------------------
PG_OWNED_ID=""
PG_OWNED_RUN=""
PG_STOP_STATE="none"   # none | pending | attempted | done | failed
TEARDOWN_FAILED=0      # sticky: 1 once teardown failed; never reset here

# True only for a REGULAR file that is NOT a symlink (stat only; contents never read).
_pg_guard_is_regular_nonsymlink() {
  [[ -f "$1" && ! -L "$1" ]]
}

# Preflight — call AFTER the caller's lock and BEFORE any launch/status probe. Refuses ANY
# pre-existing run tracking on either pointer: regular file, symlink or dangling symlink.
# Pre-existing/partial state is LEFT ALONE: never adopted, never auto-cleaned, never deleted;
# reclamation is an explicit verified stop or manual resolution only.
refuse_prior_pg_tracking() {
  [[ ! -e "$PG_RUN_FILE" && ! -L "$PG_RUN_FILE" && ! -e "$PG_ENV_FILE" && ! -L "$PG_ENV_FILE" ]]
}

# Verify the post-start state and record the run identity for the replacement guard.
# Profile: default (no argument) expects run `m1-YYYYmmdd-HHMMSS-pid`;
#          scale expects `m2-scale-YYYYmmdd-HHMMSS-pid`.
# Requires: BOTH pointers present as regular nonsymlink files (pg.env is type-checked ONLY —
# its contents are NEVER read), exactly one ID= and one RUN= field, a valid 12/64-hex
# container id, and the profile-appropriate run format.
# On success: PG_OWNED_ID/PG_OWNED_RUN set, PG_STOP_STATE=pending, rc 0.
# On missing/duplicate/malformed/symlink state: PG_STOP_STATE=failed, TEARDOWN_FAILED=1,
# NONZERO rc — the caller MUST stop execution immediately and MUST NOT use this fixture.
# Recorded values are never echoed.
record_owned_run() {
  local profile="${1:-default}"
  local run_pattern
  case "$profile" in
    default) run_pattern='^m1-[0-9]{8}-[0-9]{6}-[0-9]+$' ;;
    scale)   run_pattern='^m2-scale-[0-9]{8}-[0-9]{6}-[0-9]+$' ;;
    *) echo "pg-guard: record_owned_run: unknown profile '${profile}'" >&2; return 2 ;;
  esac

  if ! _pg_guard_is_regular_nonsymlink "$PG_RUN_FILE" || ! _pg_guard_is_regular_nonsymlink "$PG_ENV_FILE"; then
    PG_STOP_STATE="failed"; TEARDOWN_FAILED=1
    echo "pg-guard: record_owned_run: post-start state missing or symlinked (pg.run/pg.env) — halting; do NOT use this fixture" >&2
    return 1
  fi

  local id_count run_count id run
  id_count="$(grep -c '^ID=' "$PG_RUN_FILE" 2>/dev/null || true)"
  run_count="$(grep -c '^RUN=' "$PG_RUN_FILE" 2>/dev/null || true)"
  if [[ "$id_count" != "1" || "$run_count" != "1" ]]; then
    PG_STOP_STATE="failed"; TEARDOWN_FAILED=1
    echo "pg-guard: record_owned_run: pg.run must contain exactly one ID= and one RUN= field — halting" >&2
    return 1
  fi

  id="$(sed -n 's/^ID=//p' "$PG_RUN_FILE")"
  run="$(sed -n 's/^RUN=//p' "$PG_RUN_FILE")"
  if [[ ! "$id" =~ ^[0-9a-f]{12}$ && ! "$id" =~ ^[0-9a-f]{64}$ ]]; then
    PG_STOP_STATE="failed"; TEARDOWN_FAILED=1
    echo "pg-guard: record_owned_run: pg.run ID is not a valid 12/64-hex container id — halting" >&2
    return 1
  fi
  if ! [[ "$run" =~ $run_pattern ]]; then
    PG_STOP_STATE="failed"; TEARDOWN_FAILED=1
    echo "pg-guard: record_owned_run: pg.run RUN does not match the expected $profile run format — halting" >&2
    return 1
  fi

  PG_OWNED_ID="$id"
  PG_OWNED_RUN="$run"
  PG_STOP_STATE="pending"
  return 0
}

# SINGLE-attempt, verified stop of OUR run through the lifecycle helper ONLY.
# Marks ATTEMPTED before invoking the helper, so an INT/TERM arriving DURING the stop
# cannot repeat it via the caller's EXIT trap. Verifies both pointers are regular
# nonsymlinks and still match the recorded run (replacement guard) BEFORE stopping.
# After a helper-reported success, requires BOTH tracking files to be absent. A failed
# state is never reset (no retries, no masking). Tracking is never deleted by this guard.
stop_owned_run_once() {
  [[ "$PG_STOP_STATE" == "pending" ]] || return 0
  PG_STOP_STATE="attempted"   # BEFORE the helper call: signals mid-stop can never re-arm it

  if ! _pg_guard_is_regular_nonsymlink "$PG_RUN_FILE" || ! _pg_guard_is_regular_nonsymlink "$PG_ENV_FILE"; then
    echo "pg-guard: tracking missing or symlinked at stop — refusing to stop an unverified run; pointer KEPT" >&2
    PG_STOP_STATE="failed"; TEARDOWN_FAILED=1; return 1
  fi

  local id_count run_count cur_id cur_run
  id_count="$(grep -c '^ID=' "$PG_RUN_FILE" 2>/dev/null || true)"
  run_count="$(grep -c '^RUN=' "$PG_RUN_FILE" 2>/dev/null || true)"
  cur_id="$(sed -n 's/^ID=//p' "$PG_RUN_FILE")"
  cur_run="$(sed -n 's/^RUN=//p' "$PG_RUN_FILE")"
  if [[ "$id_count" != "1" || "$run_count" != "1" || "$cur_id" != "$PG_OWNED_ID" || "$cur_run" != "$PG_OWNED_RUN" ]]; then
    echo "pg-guard: pg.run no longer matches our recorded run (changed) — refusing to stop; pointer KEPT" >&2
    PG_STOP_STATE="failed"; TEARDOWN_FAILED=1; return 1
  fi

  if "$LIFECYCLE" stop >/dev/null 2>&1; then
    if [[ -e "$PG_RUN_FILE" || -L "$PG_RUN_FILE" || -e "$PG_ENV_FILE" || -L "$PG_ENV_FILE" ]]; then
      echo "pg-guard: helper reported success but tracking files remain — failing closed; pointer KEPT" >&2
      PG_STOP_STATE="failed"; TEARDOWN_FAILED=1; return 1
    fi
    PG_STOP_STATE="done"
    return 0
  fi

  echo "pg-guard: single verified stop attempt FAILED — pointer KEPT, failing closed" >&2
  PG_STOP_STATE="failed"; TEARDOWN_FAILED=1; return 1
}