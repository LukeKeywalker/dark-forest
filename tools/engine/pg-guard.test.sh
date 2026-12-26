#!/usr/bin/env bash
# tools/engine/pg-guard.test.sh — blackbox tests for tools/engine/pg-guard.sh.
# ISOLATED OFFLINE SLOT ONLY (separate grant): never run inside a real verification/dev slot.
# Everything happens under a private mktemp with SYNTHETIC tracking files and a FAKE
# lifecycle implemented as a bash FUNCTION behind a generated dispatcher that REFUSES any
# invocation other than `stop`. This test NEVER sources a wrapper (dev/verify/e2e/run),
# NEVER runs the real pg-lifecycle.sh, NEVER runs Docker, NEVER touches real tracking:
# ROOT and LIFECYCLE always point inside the private mktemp.
set -euo pipefail

GUARD_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
GUARD="$GUARD_DIR/pg-guard.sh"
[[ -f "$GUARD" && ! -L "$GUARD" ]] || { echo "pg-guard.test: refusing: $GUARD missing" >&2; exit 1; }

WORK="$(mktemp -d "${TMPDIR:-/tmp}/pg-guard-test.XXXXXXXX")"
WORK="$(cd "$WORK" && pwd)"   # absolutize (the guard requires an absolute ROOT)
trap 'rm -rf "$WORK"' EXIT
STATE_DIR="$WORK/target/verification"
mkdir -p "$STATE_DIR"
RUN_FILE="$STATE_DIR/pg.run"
ENV_FILE="$STATE_DIR/pg.env"
CALLS="$WORK/fake-calls.log"
export RUN_FILE ENV_FILE CALLS

ID64="0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
ID12="abcdef012345"
RUN_DEFAULT="m1-20260102-030405-4242"
RUN_SCALE="m2-scale-20260102-030405-4242"
ENV_MARKER="DF_PG_SECRET_MARKER=do-not-read-me"

# Fake lifecycle: a bash FUNCTION; the generated dispatcher REFUSES real commands.
fake_lifecycle() {
  local mode="${FAKE_MODE:-ok}"
  printf '%s\n' "$mode" >> "$CALLS"
  case "$mode" in
    ok)      rm -f "$RUN_FILE" "$ENV_FILE"; return 0 ;;
    fail)    return 1 ;;                        # failure: pointers retained
    partial) rm -f "$ENV_FILE"; return 0 ;;      # rc 0 but pg.run retained
    hold)    # kill ONLY the explicitly targeted scenario-subshell BASHPID — never
             # the suite shell or any other process; never signal without a target.
             [[ -n "${FAKE_SIGNAL_TARGET:-}" ]] || return 9
             kill -TERM "$FAKE_SIGNAL_TARGET"
             rm -f "$RUN_FILE" "$ENV_FILE"; return 0 ;;
    *)       echo "fake: unexpected mode" >&2; return 9 ;;
  esac
}
export -f fake_lifecycle
{
  echo '#!/usr/bin/env bash'
  echo '# Synthetic dispatcher — ONLY `stop` is legal; anything else is REFUSED.'
  echo '[[ $# -eq 1 && "$1" == "stop" ]] || { echo "fake dispatcher: refused real command: $*" >&2; exit 97; }'
  echo 'fake_lifecycle "$@"'
} > "$WORK/fake-lifecycle"
chmod +x "$WORK/fake-lifecycle"

PASS=0; FAIL=0
# Scenarios run inside run_case's subshell. A subshell used as an if/|| condition has
# errexit SUSPENDED for everything inside it, so assertions must TERMINATE the scenario
# subshell with `exit` — never a swallowable `return`.
fail_assert() { echo "assert: $*" >&2; exit 1; }
assert_eq() { [[ "$1" == "$2" ]] || { echo "assert: expected '$2' but got '$1'" >&2; exit 1; }; }
expect_fail() { local why="$1"; shift; if "$@"; then fail_assert "expected nonzero: $why"; fi; }
fake_calls() { local n; n="$(grep -c . "$CALLS" 2>/dev/null || true)"; printf '%s' "$n"; }
setup_valid() { printf 'NAME=synthetic\nID=%s\nRUN=%s\n' "${1:-$ID64}" "${2:-$RUN_DEFAULT}" > "$RUN_FILE"
                printf '%s\n' "$ENV_MARKER" > "$ENV_FILE"; }
use_guard() { ROOT="$WORK"; LIFECYCLE="$WORK/fake-lifecycle"; source "$GUARD"; }
run_case() {
  local name="$1" fn="$2" rc=0
  # Run each scenario as a STANDALONE command (NOT inside an if/|| context, which would
  # suspend errexit inside the subshell): the parent's errexit is temporarily off, the
  # subshell re-enables it, and the rc is captured explicitly.
  # Clean independent synthetic data per scenario: both tracking pointers are removed
  # whether they are regular files, symlinks, or dangling symlinks (rm -f removes the
  # LINK, never the target — we never write through a previous scenario's
  # fake-lifecycle symlink), and the fake-call log is truncated.
  set +e
  ( trap - EXIT; set -euo pipefail; rm -f "$RUN_FILE" "$ENV_FILE"; : > "$CALLS"; "$fn" ) >"$WORK/case.log" 2>&1
  rc=$?
  set -e
  if [[ $rc -eq 0 ]]; then
    PASS=$((PASS+1)); echo "ok   - $name"
  else
    FAIL=$((FAIL+1)); echo "FAIL - $name" >&2
    sed 's/^/       | /' "$WORK/case.log" >&2 || true
  fi
}

sc_source_contract() {
  if ( unset ROOT LIFECYCLE; source "$GUARD" >/dev/null 2>&1 ); then
    fail_assert "sourcing without ROOT/LIFECYCLE must fail"
  fi
  if ( ROOT="relative/path"; LIFECYCLE="/abs/path"; source "$GUARD" >/dev/null 2>&1 ); then
    fail_assert "sourcing with a relative ROOT must fail"
  fi
  use_guard
  declare -F refuse_prior_pg_tracking >/dev/null || fail_assert "refuse_prior_pg_tracking undefined"
  declare -F record_owned_run >/dev/null || fail_assert "record_owned_run undefined"
  declare -F stop_owned_run_once >/dev/null || fail_assert "stop_owned_run_once undefined"
  assert_eq "$PG_RUN_FILE" "$RUN_FILE"; assert_eq "$PG_ENV_FILE" "$ENV_FILE"
  assert_eq "$PG_STOP_STATE" "none"; assert_eq "$TEARDOWN_FAILED" "0"
  assert_eq "$PG_OWNED_ID" ""; assert_eq "$PG_OWNED_RUN" ""
}

sc_source_no_side_effects() {
  use_guard
  setup_valid
  local bt at br ar be ae
  bt="$(trap -p)"; br="$(cat "$RUN_FILE")"; be="$(cat "$ENV_FILE")"
  source "$GUARD"   # re-source with tracking present: must not touch files or traps
  at="$(trap -p)"; ar="$(cat "$RUN_FILE")"; ae="$(cat "$ENV_FILE")"
  assert_eq "$at" "$bt"; assert_eq "$ar" "$br"; assert_eq "$ae" "$be"
  rm -f "$RUN_FILE" "$ENV_FILE"
}

sc_refuse_preflight() {
  use_guard
  refuse_prior_pg_tracking || fail_assert "clean state must be accepted"
  setup_valid
  expect_fail "pg.run present" refuse_prior_pg_tracking
  rm -f "$RUN_FILE"
  expect_fail "pg.env present" refuse_prior_pg_tracking
  rm -f "$ENV_FILE"
  ln -s "$WORK/definitely-missing" "$RUN_FILE"
  expect_fail "dangling symlink pg.run" refuse_prior_pg_tracking
  rm -f "$RUN_FILE"
  ln -s "$WORK/fake-lifecycle" "$RUN_FILE"
  expect_fail "symlink-to-existing pg.run" refuse_prior_pg_tracking
  rm -f "$RUN_FILE"
  setup_valid
  expect_fail "both pointers present" refuse_prior_pg_tracking
  rm -f "$RUN_FILE" "$ENV_FILE"
}

sc_record_default_ok() {
  use_guard; setup_valid
  record_owned_run || fail_assert "valid default state must record"
  assert_eq "$PG_STOP_STATE" "pending"; assert_eq "$PG_OWNED_ID" "$ID64"
  assert_eq "$PG_OWNED_RUN" "$RUN_DEFAULT"; assert_eq "$TEARDOWN_FAILED" "0"
}
sc_record_id12_ok() {
  use_guard; setup_valid "$ID12" "$RUN_DEFAULT"
  record_owned_run || fail_assert "12-hex id must record"
  assert_eq "$PG_OWNED_ID" "$ID12"
}
sc_record_scale_ok() {
  use_guard; setup_valid "$ID64" "$RUN_SCALE"
  record_owned_run scale || fail_assert "scale profile must record"
  assert_eq "$PG_OWNED_RUN" "$RUN_SCALE"
}
sc_record_profile_mismatch() {
  use_guard; setup_valid
  expect_fail "m1 run under scale profile" record_owned_run scale
  printf 'NAME=syn\nID=%s\nRUN=%s\n' "$ID64" "$RUN_SCALE" > "$RUN_FILE"
  expect_fail "m2 run under default profile" record_owned_run
}
sc_record_unknown_profile() {
  use_guard; setup_valid
  expect_fail "unknown profile" record_owned_run weird-profile
}
sc_record_missing_symlink_halts() {
  use_guard
  printf 'NAME=syn\nID=%s\nRUN=%s\n' "$ID64" "$RUN_DEFAULT" > "$RUN_FILE"   # no pg.env
  expect_fail "missing pg.env" record_owned_run
  assert_eq "$PG_STOP_STATE" "failed"; assert_eq "$TEARDOWN_FAILED" "1"
  printf '%s\n' "$ENV_MARKER" > "$ENV_FILE"; rm -f "$RUN_FILE"               # no pg.run
  expect_fail "missing pg.run" record_owned_run
  setup_valid; rm -f "$RUN_FILE"; ln -s "$WORK/fake-lifecycle" "$RUN_FILE"   # symlinked run
  expect_fail "symlinked pg.run" record_owned_run
  rm -f "$RUN_FILE"; setup_valid; rm -f "$ENV_FILE"                         # symlinked env
  ln -s "$WORK/fake-lifecycle" "$ENV_FILE"
  expect_fail "symlinked pg.env" record_owned_run
}
sc_record_duplicate_fields() {
  use_guard
  printf 'NAME=syn\nID=%s\nID=%s\nRUN=%s\n' "$ID64" "$ID12" "$RUN_DEFAULT" > "$RUN_FILE"
  printf '%s\n' "$ENV_MARKER" > "$ENV_FILE"
  expect_fail "duplicate ID=" record_owned_run
  printf 'NAME=syn\nID=%s\nRUN=%s\nRUN=%s\n' "$ID64" "$RUN_DEFAULT" "$RUN_SCALE" > "$RUN_FILE"
  expect_fail "duplicate RUN=" record_owned_run
  printf 'NAME=syn\n' > "$RUN_FILE"
  expect_fail "missing ID=/RUN=" record_owned_run
}
sc_record_malformed() {
  use_guard; printf '%s\n' "$ENV_MARKER" > "$ENV_FILE"
  local bad
  for bad in "XYZ789abcdef0123" "abcdef0123456" "abcdef01234" "ggggabcdef01"; do
    printf 'NAME=syn\nID=%s\nRUN=%s\n' "$bad" "$RUN_DEFAULT" > "$RUN_FILE"
    expect_fail "malformed ID '$bad'" record_owned_run
  done
  for bad in "m1-2026-01-01-1" "m1-20260102-030405" "M1-20260102-030405-1" "m2-scale-x"; do
    printf 'NAME=syn\nID=%s\nRUN=%s\n' "$ID64" "$bad" > "$RUN_FILE"
    expect_fail "malformed RUN '$bad'" record_owned_run
  done
}
sc_record_halts_never_echoes() {
  use_guard
  printf 'NAME=syn\nID=%s\nRUN=%s\nRUN=%s\n' "$ID64" "$RUN_DEFAULT" "$RUN_SCALE" > "$RUN_FILE"
  printf '%s\n' "$ENV_MARKER" > "$ENV_FILE"
  set +e; record_owned_run >"$WORK/cap.log" 2>&1; set -e
  assert_eq "$PG_STOP_STATE" "failed"; assert_eq "$TEARDOWN_FAILED" "1"
  if grep -qF "$ID64" "$WORK/cap.log"; then fail_assert "record echoed the container id"; fi
  if grep -qF "$RUN_DEFAULT" "$WORK/cap.log"; then fail_assert "record echoed the run id"; fi
  if grep -qF "$ENV_MARKER" "$WORK/cap.log"; then fail_assert "record read/echoed pg.env"; fi
}

sc_stop_success_cycle() {
  use_guard; : > "$CALLS"
  refuse_prior_pg_tracking || fail_assert "clean pre-state must be accepted"
  setup_valid                       # simulate a successful start
  record_owned_run || fail_assert "record after start"
  export FAKE_MODE=ok
  stop_owned_run_once || fail_assert "verified stop must succeed"
  assert_eq "$PG_STOP_STATE" "done"; assert_eq "$TEARDOWN_FAILED" "0"
  [[ ! -e "$RUN_FILE" && ! -e "$ENV_FILE" ]] || fail_assert "both pointers must be absent after stop"
  refuse_prior_pg_tracking || fail_assert "clean post-state must be accepted"
  assert_eq "$(fake_calls)" "1"
}
sc_stop_helper_fail_no_retry() {
  use_guard; setup_valid; record_owned_run; : > "$CALLS"
  export FAKE_MODE=fail
  set +e; stop_owned_run_once >"$WORK/cap.log" 2>&1; local src=$?; set -e
  [[ $src -ne 0 ]] || fail_assert "stop must fail when the helper fails"
  assert_eq "$PG_STOP_STATE" "failed"; assert_eq "$TEARDOWN_FAILED" "1"
  [[ -e "$RUN_FILE" && -e "$ENV_FILE" ]] || fail_assert "pointers must be KEPT after a failed stop"
  if grep -qF "$ID64" "$WORK/cap.log"; then fail_assert "stop echoed the container id"; fi
  if grep -qF "$RUN_DEFAULT" "$WORK/cap.log"; then fail_assert "stop echoed the run id"; fi
  if grep -qF "$ENV_MARKER" "$WORK/cap.log"; then fail_assert "stop read/echoed pg.env"; fi
  stop_owned_run_once || fail_assert "second stop must be a no-op (no retry)"   # failed state never reset
  assert_eq "$PG_STOP_STATE" "failed"; assert_eq "$TEARDOWN_FAILED" "1"
  assert_eq "$(fake_calls)" "1"
}
sc_stop_partial_success_fails_closed() {
  use_guard; setup_valid; record_owned_run; : > "$CALLS"
  export FAKE_MODE=partial
  expect_fail "helper success but pg.run retained" stop_owned_run_once
  assert_eq "$PG_STOP_STATE" "failed"; assert_eq "$TEARDOWN_FAILED" "1"
  [[ -e "$RUN_FILE" ]] || fail_assert "pg.run must remain (pointer KEPT)"
}
sc_stop_replacement_guard() {
  use_guard; setup_valid; record_owned_run; : > "$CALLS"
  printf 'NAME=intruder\nID=%s\nRUN=%s\n' "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210" "m1-20260102-030405-9999" > "$RUN_FILE"
  expect_fail "replaced run must be refused" stop_owned_run_once
  [[ ! -s "$CALLS" ]] || fail_assert "helper must NEVER be invoked for a replaced run"
  assert_eq "$TEARDOWN_FAILED" "1"
}
sc_stop_missing_run() {
  use_guard; setup_valid; record_owned_run; : > "$CALLS"
  rm -f "$RUN_FILE"
  expect_fail "missing pg.run at stop" stop_owned_run_once
  [[ ! -s "$CALLS" ]] || fail_assert "helper must not be invoked with missing tracking"
}
sc_stop_symlinked_pointers() {
  use_guard; setup_valid; record_owned_run; : > "$CALLS"
  rm -f "$ENV_FILE"; ln -s "$WORK/fake-lifecycle" "$ENV_FILE"
  expect_fail "symlinked pg.env at stop" stop_owned_run_once
  [[ ! -s "$CALLS" ]] || fail_assert "helper must not be invoked with symlinked tracking"
}
sc_stop_not_pending_noop() {
  use_guard; : > "$CALLS"
  stop_owned_run_once || fail_assert "stop with nothing pending must be a no-op success"
  PG_STOP_STATE="done"
  stop_owned_run_once || fail_assert "stop after done must be a no-op"
  PG_STOP_STATE="failed"
  stop_owned_run_once || fail_assert "stop after failed must be a no-op (never retried)"
  [[ ! -s "$CALLS" ]] || fail_assert "helper must never be invoked when not pending"
}
sc_stop_signal_never_repeats() {
  use_guard; setup_valid; record_owned_run
  # The hold signal explicitly targets ONLY this scenario subshell's BASHPID — never the
  # suite shell, never any other process. Temporary files only (all under $WORK).
  local sig_target="$BASHPID"
  [[ -n "$sig_target" ]] || fail_assert "BASHPID unavailable for the signal target"
  export FAKE_MODE=hold FAKE_SIGNAL_TARGET="$sig_target"
  trap 'stop_owned_run_once || true' TERM   # wrapper-style: TERM mid-stop must NOT repeat it
  stop_owned_run_once || fail_assert "hold stop must complete successfully"
  assert_eq "$(fake_calls)" "1"
  assert_eq "$PG_STOP_STATE" "done"
}
sc_dispatcher_refuses_real_commands() {
  : > "$CALLS"
  if "$WORK/fake-lifecycle" start >/dev/null 2>&1; then fail_assert "dispatcher must refuse 'start'"; fi
  if "$WORK/fake-lifecycle" status >/dev/null 2>&1; then fail_assert "dispatcher must refuse 'status'"; fi
  if "$WORK/fake-lifecycle" >/dev/null 2>&1; then fail_assert "dispatcher must refuse zero args"; fi
  if "$WORK/fake-lifecycle" stop extra >/dev/null 2>&1; then fail_assert "dispatcher must refuse extra args"; fi
  [[ ! -s "$CALLS" ]] || fail_assert "refused invocations must never reach the fake body"
}

run_case "source contract (absolute ROOT/LIFECYCLE, API shape)" sc_source_contract
run_case "source has no side effects (no traps, no tracking I/O)" sc_source_no_side_effects
run_case "refuse_prior_pg_tracking preflight (files + symlinks)" sc_refuse_preflight
run_case "record_owned_run valid default (64-hex id)" sc_record_default_ok
run_case "record_owned_run valid 12-hex id" sc_record_id12_ok
run_case "record_owned_run scale profile" sc_record_scale_ok
run_case "record_owned_run profile mismatch refused" sc_record_profile_mismatch
run_case "record_owned_run unknown profile refused" sc_record_unknown_profile
run_case "record halts on missing/symlink state" sc_record_missing_symlink_halts
run_case "record halts on duplicate/missing fields" sc_record_duplicate_fields
run_case "record halts on malformed id/run" sc_record_malformed
run_case "record halts + never echoes values/env" sc_record_halts_never_echoes
run_case "successful full cycle (refuse/start/record/stop/refuse)" sc_stop_success_cycle
run_case "helper failure: no retry, pointers kept, no echo" sc_stop_helper_fail_no_retry
run_case "partial helper success fails closed" sc_stop_partial_success_fails_closed
run_case "replacement guard refuses changed run" sc_stop_replacement_guard
run_case "stop refuses missing pg.run" sc_stop_missing_run
run_case "stop refuses symlinked pointers" sc_stop_symlinked_pointers
run_case "stop is a no-op unless pending" sc_stop_not_pending_noop
run_case "TERM during stop never repeats it" sc_stop_signal_never_repeats
run_case "fake dispatcher refuses real commands" sc_dispatcher_refuses_real_commands

echo "pg-guard.test: $PASS passed, $FAIL failed"
[[ "$FAIL" -eq 0 ]] || exit 1