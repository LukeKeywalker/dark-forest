#!/usr/bin/env bash
# tools/release/agent-canvas-preflight.sh — ADDITIONAL mandatory synthetic-only
# preflight for the M5 release gate (worker F; F6 revision — fixes the F5
# ACVERDICT field misalignment, switches to the REAL unittest discovery shape,
# and closes the reporting/write-error paths).
#
# WHAT IT IS
#   ONE bounded re-run of the 89 isolated stdlib tests in
#   integrations/agent-canvas/tests/ BEFORE the five release verbs. The
#   contract ([M5-CANVAS-OWNER-20261224-0901] §2b; N4 evidence shape):
#     * child environment: `env -i PATH=/usr/bin:/bin` — NO inherited env;
#     * interpreter: `/usr/bin/python3 -B` (system python, no bytecode writes);
#     * bounded: `timeout 120` around the CHILD only (never the release);
#     * cwd: integrations/agent-canvas; discover("tests") makes the tests
#       dir the top-level dir — the test module self-bootstraps the
#       hyphenated directory via its own `import bootstrap` (cwd on path) —
#       no symlinks, nothing installed;
#     * REAL `unittest.TestLoader().discover("tests")` (the proven N4 shape),
#       NOT per-id loading: the ACTUAL discovered AND ACTUALLY STARTED
#       canonical test ids are inspected (TestResult.startTest recording),
#       never the requested ids;
#     * NO network, NO services, NO PG/Docker/sbt, NO private/credential
#       access; stdlib + in-repository test sources ONLY (NOT external
#       installed code); fake DB-API doubles only.
#   Success means REPOSITORY SYNTHETIC SUITES ONLY — it is NOT deployment
#   evidence and NOT M5 acceptance. Real Agent Canvas ownership enforcement
#   remains REQUIRED and BLOCKED pending genuine source, sanctioned mapping,
#   real boundary/UI/transport and durable sink evidence. This preflight does
#   NOT design or perform real integration, and smoke is never called.
#
# GUARDS (fail closed, fixed messages; NO unsanitized field is ever echoed)
#   * EVID safety: must be a plain directory with NO symlink ancestors; its
#     log/ dir must exist; child.log/child.json must NOT pre-exist (no
#     overwrite of prior files, incl. dangling symlinks).
#   * Symlinks refused: the integrations/agent-canvas tree, its PARENT CHAIN
#     and the tests directory itself (a dangling symlink is still refused).
#   * WHOLE PACKAGE GUARD (tests AND package sources, before any execution):
#     no symlinks, no special files (fifo/socket/device) anywhere under
#     integrations/agent-canvas; EVERY regular file must be on the approved
#     allowlist (9 pinned .py sources + README.md); the ONLY accepted cache
#     artifacts are `__pycache__/<allowlisted-stem>.cpython-310.pyc` —
#     sourceless .pyc/.pyo and any unapproved module name are REFUSED
#     (no unapproved extra modules or imports via cache). Stale cache HEADERS
#     are tolerated by design: CPython ignores a cache whose header does not
#     match the source and recompiles from the hash-pinned source.
#   * Hash pin on all 9 allowlisted .py sources (altered/absent -> fail
#     closed; a reviewed update to THIS file is the only way forward).
#   * Independent exact 89-test id pin (frozen in the child): the ACTUAL
#     started canonical ids must equal the frozen set EXACTLY (no missing,
#     duplicates, extras, skips, failures, errors, expected failures,
#     unexpected successes), per-class groups must equal the frozen groups,
#     testsRun == 89, and the SHA-256 of the sorted canonical-name block of
#     the ACTUAL started ids must equal the frozen digest.
#   * The child writes a NARROW structured JSON (fixed key set; counts and
#     booleans ONLY — never messages/values/tracebacks). A child write error
#     is NOT swallowed: the child exits non-zero and the harness fails closed.
#   * Validation phase (also `env -i`, bounded): strict JSON shape/type/
#     count/flag check; ONE closed machine line `ACVALIDATE <status> ...`
#     with a CLOSED reason registry; the harness re-checks the shape before
#     echoing ANY field and never echoes raw child output.
#
# F7 HARDENING (this revision):
#   * `-B` alone suppresses pyc WRITING but still permits READING
#     valid-looking stale caches. The child now ALSO runs with
#     `-X pycache_prefix=<fresh nonexistent prefix under EVID>` so NO
#     existing __pycache__ is consulted; the prefix is refused if it
#     pre-exists (incl. symlink) and verified ABSENT after the child
#     (no creation). `-S` (skip site) is added when the pinned interpreter
#     supports it (bounded probe).
#   * The ACTUAL DISCOVERED id set must equal the frozen inventory
#     (not merely count/unique), and the ACTUAL `TestResult.addSuccess`
#     ids are recorded — the exact success names must equal the frozen set.
#   * Caller safety: the ROOT ancestor chain is protected too; `..`
#     traversal components in ROOT/EVID are refused; EVID must live INSIDE
#     the checkout's `target/verification`; the chain walk is BOUNDED
#     (depth cap) so any anomaly exits fail-closed BY ITSELF — the F6
#     preflight-real-1 runaway (unbounded `dirname .` CPU loop, stopped
#     externally by the coordinator) must never repeat.
#
# EXIT CODES: 0 green; 1 any refusal/failure; 2 usage.
set -uo pipefail   # NOT -e: every check propagates explicitly (fail closed).

ROOT="" EVID="" VJSON=""
while (( $# )); do
  case "$1" in
    --root) [[ $# -ge 2 ]] || { echo "agent-canvas-preflight: usage" >&2; exit 2; }; ROOT="$2"; shift 2 ;;
    --evid) [[ $# -ge 2 ]] || { echo "agent-canvas-preflight: usage" >&2; exit 2; }; EVID="$2"; shift 2 ;;
    --validate-json) [[ $# -ge 2 ]] || { echo "agent-canvas-preflight: usage" >&2; exit 2; }; VJSON="$2"; shift 2 ;;
    *) echo "agent-canvas-preflight: usage" >&2; exit 2 ;;
  esac
done

# ---------------------------------------------------------------------------
# Closed validation phase: strict shape/type/count/flag check of the narrow
# child JSON. Prints EXACTLY one line:
#   ACVALIDATE ok 89 <discovered> <started> <tests_run> <passed> <failed>
#                <errors> <skipped> <expected_failures> <unexpected_successes>
# or  ACVALIDATE bad <closed-reason-id>
# Never echoes anything from the file except these closed fields.
# ---------------------------------------------------------------------------
validate_json() { # $1 = json path
  env -i PATH=/usr/bin:/bin timeout 30 /usr/bin/python3 -B - "$1" <<'PY'
import json
import sys

try:
    with open(sys.argv[1], "r", encoding="utf-8") as fh:
        raw = fh.read()
except OSError:
    # file absent/unreadable -> missing; decode failure -> invalid
    print("ACVALIDATE bad json-missing")
    sys.exit(1)
except Exception:
    print("ACVALIDATE bad json-invalid")
    sys.exit(1)
try:
    obj = json.loads(raw)
except Exception:
    print("ACVALIDATE bad json-invalid")
    sys.exit(1)

KEYS = {"verdict", "discovered", "started", "tests_run", "passed", "failed",
        "errors", "skipped", "expected_failures", "unexpected_successes",
        "ids_digest_ok", "unique_ok", "groups_ok", "frozen_ok", "shape_ok",
        "disc_set_ok", "success_set_ok"}
if not isinstance(obj, dict) or set(obj.keys()) != KEYS:
    print("ACVALIDATE bad json-shape")
    sys.exit(1)
for k in KEYS - {"verdict"}:
    v = obj[k]
    if not isinstance(v, (bool, int)):
        print("ACVALIDATE bad json-types")
        sys.exit(1)
if obj["verdict"] != "ok":
    print("ACVALIDATE bad verdict-not-ok")
    sys.exit(1)
if not all(obj[k] is True for k in
           ("ids_digest_ok", "unique_ok", "groups_ok", "frozen_ok", "shape_ok",
            "disc_set_ok", "success_set_ok")):
    print("ACVALIDATE bad flags-not-true")
    sys.exit(1)
if not (obj["discovered"] == 89 and obj["started"] == 89
        and obj["tests_run"] == 89 and obj["passed"] == 89
        and obj["failed"] == 0 and obj["errors"] == 0 and obj["skipped"] == 0
        and obj["expected_failures"] == 0 and obj["unexpected_successes"] == 0):
    print("ACVALIDATE bad counts-mismatch")
    sys.exit(1)
print("ACVALIDATE ok %d %d %d %d %d %d %d %d %d %d" % (
    89, obj["discovered"], obj["started"], obj["tests_run"], obj["passed"],
    obj["failed"], obj["errors"], obj["skipped"], obj["expected_failures"],
    obj["unexpected_successes"]))
sys.exit(0)
PY
}

# Parse one closed ACVALIDATE line; on any anomaly fail closed WITHOUT
# echoing unsanitized content. $1 = line, $2 = expected rc.
check_validate_line() { # $1=line $2=rc
  local line="$1" vrc="$2" vtag vstat rest reason
  read -r vtag vstat rest <<<"${line:-}"
  if [[ "$vtag" != "ACVALIDATE" ]]; then
    echo "agent-canvas-preflight: validator produced no structured verdict — failing closed" >&2
    return 1
  fi
  case "$vstat" in
    ok)
      if (( vrc != 0 )); then
        echo "agent-canvas-preflight: validator protocol violation (rc) — failing closed" >&2
        return 1
      fi
      # re-check the EXACT closed shape before echoing any field (safe ints):
      # literal 89 + discovered + started + tests_run + passed, then five 0s
      if [[ ! "$rest" =~ ^89\ 89\ 89\ 89\ 89\ 0\ 0\ 0\ 0\ 0$ ]]; then
        echo "agent-canvas-preflight: validator shape anomaly — failing closed" >&2
        return 1
      fi
      echo "agent-canvas-preflight: 89/89 isolated synthetic suites green (repository synthetic evidence only; NOT deployment/M5 acceptance; real Canvas ownership enforcement remains BLOCKED)"
      return 0
      ;;
    bad)
      if (( vrc == 0 )); then
        echo "agent-canvas-preflight: validator protocol violation (rc) — failing closed" >&2
        return 1
      fi
      case "$rest" in
        json-missing|json-invalid|json-shape|json-types|verdict-not-ok|flags-not-true|counts-mismatch)
          reason="$rest" ;;
        *) reason="unknown" ;;
      esac
      echo "agent-canvas-preflight: FAILED closed (validation=$reason; no retry; details in the private 0700 log)" >&2
      return 1
      ;;
    *)
      echo "agent-canvas-preflight: validator status anomaly — failing closed" >&2
      return 1
      ;;
  esac
}

# ---------------- validate-only mode (offline negative controls) ------------
if [[ -n "$VJSON" ]]; then
  [[ -z "$ROOT" && -z "$EVID" ]] || {
    echo "agent-canvas-preflight: usage (validate-json is exclusive)" >&2; exit 2; }
  [[ -f "$VJSON" && ! -L "$VJSON" ]] || {
    echo "agent-canvas-preflight: validate-json missing-or-symlink" >&2; exit 2; }
  vline="$(validate_json "$VJSON")"
  vrc=$?
  check_validate_line "$vline" "$vrc"
  exit $?
fi

# ---------------- normal preflight mode -------------------------------------
[[ -n "$ROOT" && -n "$EVID" ]] || { echo "agent-canvas-preflight: usage" >&2; exit 2; }
# absolutize WITHOUT resolving symlinks (the chain checks need the literal path)
[[ "$ROOT" == /* ]] || ROOT="$PWD/$ROOT"
[[ "$EVID" == /* ]] || EVID="$PWD/$EVID"
# fold embedded "/./" components and a trailing "/." so the literal
# evidence-root prefix check below is component-accurate for relative args
ROOT="${ROOT//\/\.\//\/}"
EVID="${EVID//\/\.\//\/}"
[[ "$ROOT" == */. ]] && ROOT="${ROOT%/.}"
[[ "$EVID" == */. ]] && EVID="${EVID%/.}"

# F7 caller safety: refuse ".." traversal components in ROOT/EVID, require
# EVID INSIDE the checkout's target/verification (path policy BEFORE
# existence), and protect the ROOT ancestor chain too.
case "/$ROOT/" in
  *"/../"*) echo "agent-canvas-preflight: root path traversal component — refusing" >&2; exit 1 ;;
esac
case "/$EVID/" in
  *"/../"*) echo "agent-canvas-preflight: evid path traversal component — refusing" >&2; exit 1 ;;
esac
VERIF_ROOT="$ROOT/target/verification"
case "$EVID" in
  "$VERIF_ROOT"|"$VERIF_ROOT/"*) ;;
  *) echo "agent-canvas-preflight: evid outside the checkout evidence root — refusing" >&2; exit 1 ;;
esac

[[ -d "$ROOT" ]] || { echo "agent-canvas-preflight: root missing-or-not-dir" >&2; exit 2; }
[[ -d "$EVID" && ! -L "$EVID" ]] || {
  echo "agent-canvas-preflight: evid missing-or-symlink — refusing" >&2; exit 1; }

# Ancestor chains (ROOT, EVID, log dir): no symlinks anywhere, and the walk
# is BOUNDED (depth cap) so any anomaly exits fail-closed by itself.
chain_has_links() {
  local p="$1" stop="$2" depth=0
  while [[ -n "$p" && "$p" != "$stop" && "$p" != "/" && "$p" != "." ]]; do
    depth=$((depth + 1))
    (( depth > 128 )) && return 2
    [[ -L "$p" ]] && return 0
    p="$(dirname "$p")"
  done
  return 1
}
require_clean_chain() { # $1=path $2=stop $3=closed key
  local rc=0
  chain_has_links "$1" "$2" || rc=$?
  if (( rc == 0 )); then
    echo "agent-canvas-preflight: symlink in the $3 chain — refusing" >&2
    exit 1
  elif (( rc > 1 )); then
    echo "agent-canvas-preflight: chain-depth anomaly in $3 — refusing (bounded guard)" >&2
    exit 1
  fi
}
require_clean_chain "$ROOT" "/" "root"
require_clean_chain "$EVID" "/" "evid path"

LOGDIR="$EVID/log"
[[ -d "$LOGDIR" && ! -L "$LOGDIR" ]] || {
  echo "agent-canvas-preflight: evid log dir missing-or-symlink — refusing" >&2
  exit 1; }
require_clean_chain "$LOGDIR" "/" "log path"

CHILD_LOG="$LOGDIR/agent-canvas-child.log"
OUT_JSON="$LOGDIR/agent-canvas-child.json"
# no overwrite of prior files (incl. dangling symlinks); the F7 cache prefix
# must be FRESH NONEXISTENT (incl. symlink) — it is verified absent again
# after the child (no creation).
CACHE_PREFIX="$LOGDIR/agent-canvas-pycache-prefix"
for f in "$CHILD_LOG" "$OUT_JSON" "$CACHE_PREFIX"; do
  if [[ -e "$f" || -L "$f" ]]; then
    echo "agent-canvas-preflight: output path pre-exists — refusing to overwrite" >&2
    exit 1
  fi
done

AG="$ROOT/integrations/agent-canvas"
T="$AG/tests"
for p in "$ROOT/integrations" "$AG" "$T"; do
  require_clean_chain "$p" "$ROOT" "tree/parent"
done
[[ -d "$AG" && ! -L "$AG" && -d "$T" && ! -L "$T" ]] || {
  echo "agent-canvas-preflight: tests tree absent — refusing" >&2; exit 1; }

# --- WHOLE PACKAGE GUARD: symlinks/special files/unapproved files -----------
bad="$(find "$AG" \( -type l -o \( ! -type d -a ! -type f \) \) -print -quit 2>/dev/null)" \
  || { echo "agent-canvas-preflight: package tree unreadable — refusing" >&2; exit 1; }
[[ -z "$bad" ]] || {
  echo "agent-canvas-preflight: symlink/special file in the package tree — refusing" >&2
  exit 1; }

# Approved allowlist: the 9 pinned sources + README.md; the ONLY cache
# artifacts accepted are __pycache__/<allowlisted-stem>.cpython-310.pyc.
approved_file() { # $1 = path relative to AG
  case "$1" in
    README.md|__init__.py|bootstrap.py|canvas_contract.py|identity.py|mutation_boundary.py|ownership_guard.py|pg_store.py|tests/__init__.py|tests/test_canvas_ownership.py)
      return 0 ;;
    "__pycache__/__init__.cpython-310.pyc"|"__pycache__/bootstrap.cpython-310.pyc"|"__pycache__/canvas_contract.cpython-310.pyc"|"__pycache__/identity.cpython-310.pyc"|"__pycache__/mutation_boundary.cpython-310.pyc"|"__pycache__/ownership_guard.cpython-310.pyc"|"__pycache__/pg_store.cpython-310.pyc")
      return 0 ;;
    "tests/__pycache__/__init__.cpython-310.pyc"|"tests/__pycache__/test_canvas_ownership.cpython-310.pyc")
      return 0 ;;
    *) return 1 ;;
  esac
}
extra=0
while IFS= read -r f; do
  rel="${f#"$AG"/}"
  approved_file "$rel" || extra=$((extra + 1))
done < <(find "$AG" -type f 2>/dev/null)
if (( extra > 0 )); then
  echo "agent-canvas-preflight: unapproved file in the package tree (count=$extra) — refusing" >&2
  exit 1
fi

# --- hash pins: all 9 allowlisted sources ----------------------------------
pin_file() { # $1=path $2=expected-sha $3=key
  local h
  [[ -f "$1" && ! -L "$1" ]] || {
    echo "agent-canvas-preflight: missing-or-symlink:$3" >&2; return 1; }
  h="$(sha256sum -- "$1")" || { echo "agent-canvas-preflight: hash-failed:$3" >&2; return 1; }
  h="${h%% *}"
  [[ "$h" == "$2" ]] || {
    echo "agent-canvas-preflight: altered-since-pin:$3 (reviewed update required)" >&2
    return 1; }
  return 0
}
pin_file "$AG/__init__.py" \
    "c3dc1a81f48283944d89fccd274309dc08492620f7c22835d8297f2efd0aef09" package-init || exit 1
pin_file "$AG/bootstrap.py" \
    "6fa5c5f201801f5fc46e65b7fe81e22772b01a9578f77e21fe21ac8448e4ffbb" bootstrap || exit 1
pin_file "$AG/canvas_contract.py" \
    "084ad336b4cb2668de5f1522c0cbc4a6703d3c4994366dcc10568a9165e3178d" canvas-contract || exit 1
pin_file "$AG/identity.py" \
    "339fec3aa1d1cace355f52eead7a35d7b2d7f98206cbf335bfa532b882dcd9ba" identity || exit 1
pin_file "$AG/mutation_boundary.py" \
    "e38369dbd6e85f8557ee65d61ceeb92afb32f069b5fcfc9e33438afecc6ff79c" mutation-boundary || exit 1
pin_file "$AG/ownership_guard.py" \
    "354dfbaa26d19873fe6bf393a99a42794d38364d5cacd62e4b77616c8ca3b610" ownership-guard || exit 1
pin_file "$AG/pg_store.py" \
    "3ab8630fbb82443f84fdb9ff7581396388551f23720e67a6d93a5430cab7634d" pg-store || exit 1
pin_file "$T/__init__.py" \
    "03f5df08edfa59cc7980ce1547ccf77f924d0eb109e0085238e3e0f8e5d435d8" tests-init || exit 1
pin_file "$T/test_canvas_ownership.py" \
    "af7c2943c0846a8d3a6ed376862dda772787b2bf6f9c118a73b959520bb8e76c" tests-module || exit 1

# --- the bounded, isolated child (the ONLY code executed by this preflight) --
# REAL discovery (N4 shape) from the package dir; the ACTUAL discovered AND
# ACTUALLY STARTED canonical ids are inspected. stdout+stderr -> PRIVATE log
# (0700); the child writes the narrow structured JSON and NEVER prints
# messages/values/tracebacks. A child write error exits non-zero (not
# swallowed); the harness fails closed on ANY anomaly.
# F7: -B alone suppresses pyc WRITING but still permits READING valid-looking
# stale caches. -X pycache_prefix points the interpreter at a FRESH
# (verified nonexistent) prefix under EVID so NO existing __pycache__ is
# consulted; -B still suppresses writes; the prefix is verified ABSENT after
# the run (no creation). -S (skip site) is added when the pinned interpreter
# supports it (bounded probe below). Env stays clean; the timeout bounds the
# CHILD only.
SITE_FLAG=""
if timeout 10 env -i PATH=/usr/bin:/bin /usr/bin/python3 -S -c "pass" >/dev/null 2>&1; then
  SITE_FLAG="-S"
fi

child_rc=0
(
  cd "$AG" || exit 2
  # SITE_FLAG is either empty or exactly "-S" (word-splitting intended).
  env -i PATH=/usr/bin:/bin timeout 120 /usr/bin/python3 -X pycache_prefix="$CACHE_PREFIX" $SITE_FLAG -B - "$OUT_JSON" <<'PY'
import collections
import hashlib
import json
import re
import sys
import unittest

OUT_PATH = sys.argv[1]

# Frozen canonical id pin: "<Class>.<method>" (89 unique).
IDS = [
    # TestIdentity
    "TestIdentity.test_missing_ref_denied",
    "TestIdentity.test_unknown_ref_denied_as_revoked",
    "TestIdentity.test_anonymous_denied",
    "TestIdentity.test_shared_bearer_denied",
    "TestIdentity.test_service_account_denied",
    "TestIdentity.test_unknown_kind_denied",
    "TestIdentity.test_no_subject_denied",
    "TestIdentity.test_no_finite_expiry_denied",
    "TestIdentity.test_expired_denied",
    "TestIdentity.test_bad_generation_denied",
    "TestIdentity.test_unknown_binding_denied",
    "TestIdentity.test_user_constructed_principal_is_not_proof",
    "TestIdentity.test_resolver_error_fails_closed",
    "TestIdentity.test_no_resolver_wired_construction_fails",
    # TestReads
    "TestReads.test_owner_read_allowed",
    "TestReads.test_teammate_read_readonly_with_disclosure",
    "TestReads.test_read_without_grant_denied_without_owner_disclosure",
    "TestReads.test_hidden_row_denied_without_disclosure",
    "TestReads.test_read_op_refused_by_mutation_boundary",
    "TestReads.test_protected_op_refused_by_read_advisor",
    # TestOwnership
    "TestOwnership.test_owner_write_and_dispatch",
    "TestOwnership.test_nonowner_denied_all_direct_control_paths",
    "TestOwnership.test_previously_released_row_denies_without_fresh_claim",
    "TestOwnership.test_never_claimed_row_requires_explicit_claim",
    "TestOwnership.test_stale_pin_after_release_denied",
    "TestOwnership.test_aba_release_reclaim",
    "TestOwnership.test_queued_item_cancelled_on_release",
    "TestOwnership.test_generation_rotation_cancels_stale_queue",
    "TestOwnership.test_identity_switch_between_accept_and_dispatch_cancels",
    "TestOwnership.test_revocation_before_dispatch_cancels",
    "TestOwnership.test_revocation_winning_before_accept_check_denies",
    "TestOwnership.test_grant_revoke_blocked_through_whole_effect_then_applies",
    "TestOwnership.test_release_blocked_through_whole_effect",
    # TestQueueReplay
    "TestQueueReplay.test_duplicate_command_id_denied",
    "TestQueueReplay.test_same_command_different_payload_denied",
    "TestQueueReplay.test_payload_aliasing_mutation_frozen",
    "TestQueueReplay.test_replay_of_settled_command_denied",
    "TestQueueReplay.test_queue_capacity_bounded",
    "TestQueueReplay.test_cancel_all",
    "TestQueueReplay.test_no_participant_denies_item_stays_queued",
    "TestQueueReplay.test_participant_decline_cancels_and_tombstones",
    "TestQueueReplay.test_unknown_outcome_quarantined_never_resend",
    "TestQueueReplay.test_participant_error_rolls_back_and_releases_lock",
    "TestQueueReplay.test_concurrent_same_command_dispatch_one_winner",
    # TestConcurrency
    "TestConcurrency.test_serialized_row_lock_blocks_until_commit",
    "TestConcurrency.test_two_users_race_same_revision",
    # TestMalformedAndClosed
    "TestMalformedAndClosed.test_bad_pins_denied",
    "TestMalformedAndClosed.test_bad_command_ids_denied",
    "TestMalformedAndClosed.test_unknown_operation_denied",
    "TestMalformedAndClosed.test_unknown_target_denied",
    "TestMalformedAndClosed.test_ambiguous_scope_hints_denied",
    "TestMalformedAndClosed.test_authority_outage_fails_closed",
    "TestMalformedAndClosed.test_payload_cannot_override_identity_or_scope",
    "TestMalformedAndClosed.test_all_direct_control_paths_classified_protected",
    # TestSqlShapeFakeDbApi
    "TestSqlShapeFakeDbApi.test_transactional_shape_and_release",
    "TestSqlShapeFakeDbApi.test_error_path_rolls_back_and_closes",
    "TestSqlShapeFakeDbApi.test_timeouts_clamped_bounded",
    "TestSqlShapeFakeDbApi.test_guard_end_to_end_over_fake_pg",
    # TestCanvasOperationAuthorizer
    "TestCanvasOperationAuthorizer.test_absent_authorizer_denies_protected_mutation",
    "TestCanvasOperationAuthorizer.test_failing_authorizer_denies",
    "TestCanvasOperationAuthorizer.test_raising_authorizer_denies_fail_closed",
    "TestCanvasOperationAuthorizer.test_authorizer_checked_at_final_too",
    "TestCanvasOperationAuthorizer.test_authorizer_receives_canonical_facts",
    "TestCanvasOperationAuthorizer.test_reads_do_not_require_canvas_authorizer",
    "TestCanvasOperationAuthorizer.test_authorized_view_cannot_substitute_for_canvas_permission",
    "TestCanvasOperationAuthorizer.test_ambiguous_authorizer_return_denied",
    # TestReauthentication
    "TestReauthentication.test_session_rotated_while_awaiting_membership_lock_denied",
    "TestReauthentication.test_revoked_binding_denied_at_final",
    # TestStrictExpiryAndMalformed
    "TestStrictExpiryAndMalformed.test_nan_expiry_denied",
    "TestStrictExpiryAndMalformed.test_infinite_expiry_denied",
    "TestStrictExpiryAndMalformed.test_whitespace_subject_denied",
    "TestStrictExpiryAndMalformed.test_whitespace_session_denied",
    "TestStrictExpiryAndMalformed.test_whitespace_actor_binding_denied",
    "TestStrictExpiryAndMalformed.test_malformed_resolver_output_denied",
    # TestMalformedRows
    "TestMalformedRows.test_owner_id_type_denied",
    "TestMalformedRows.test_claim_rev_bool_denied",
    "TestMalformedRows.test_hidden_non_bool_denied",
    # TestBoundaryStateMachine
    "TestBoundaryStateMachine.test_dispatch_during_accepting_is_denied_not_cancelled",
    "TestBoundaryStateMachine.test_settled_item_removed_from_queue",
    "TestBoundaryStateMachine.test_full_capacity_settled_and_unknown_replay_denied",
    "TestBoundaryStateMachine.test_replay_fence_exhausted_fails_closed",
    "TestBoundaryStateMachine.test_cancelled_id_not_replayable_after_cancel_all",
    "TestBoundaryStateMachine.test_rotation_then_replay_still_denied",
    # TestPgFailClosed
    "TestPgFailClosed.test_autocommit_setup_failure_closes_and_raises",
    "TestPgFailClosed.test_unverified_transaction_mode_fails_closed",
    "TestPgFailClosed.test_begin_failure_closes_and_raises",
    "TestPgFailClosed.test_commit_failure_after_effect_quarantines_not_raises",
    "TestPgFailClosed.test_rollback_failure_does_not_mask_denial",
    "TestPgFailClosed.test_malformed_row_shape_denied",
]
GROUPS = {
    "TestIdentity": 14, "TestReads": 6, "TestOwnership": 13,
    "TestQueueReplay": 11, "TestConcurrency": 2, "TestMalformedAndClosed": 8,
    "TestSqlShapeFakeDbApi": 4, "TestCanvasOperationAuthorizer": 8,
    "TestReauthentication": 2, "TestStrictExpiryAndMalformed": 6,
    "TestMalformedRows": 3, "TestBoundaryStateMachine": 6,
    "TestPgFailClosed": 6,
}
# SHA-256 of "\n".join(sorted("test_canvas_ownership." + id for id in IDS)).
EXPECT_DIGEST = "907c2d60739ea2ad191f8be0b32fa18cdc08d841dc1aac350e703afe8d563116"
# Canonical started-id shape as produced by discover("tests"): the tests
# dir IS the top-level dir, so the module imports top-level as
# test_canvas_ownership (ids carry NO "tests." prefix).
CANON = re.compile(r"^test_canvas_ownership\.(Test\w+)\.(test_\w+)$")

# Narrow structured summary ONLY — fixed key set; counts/booleans. Never a
# message, value or traceback. Default verdict: fail.
summary = {
    "verdict": "fail", "discovered": 0, "started": 0, "tests_run": 0,
    "passed": 0, "failed": 0, "errors": 0, "skipped": 0,
    "expected_failures": 0, "unexpected_successes": 0,
    "ids_digest_ok": False, "unique_ok": False, "groups_ok": False,
    "frozen_ok": False, "shape_ok": False,
    "disc_set_ok": False, "success_set_ok": False,
}


def canon(tid):
    if not isinstance(tid, str):
        return None
    m = CANON.match(tid)
    if not m:
        return None
    return "%s.%s" % (m.group(1), m.group(2))


def flatten(suite):
    out = []
    for t in suite:
        if isinstance(t, unittest.TestSuite):
            out.extend(flatten(t))
        else:
            out.append(t)
    return out


class RecResult(unittest.TestResult):
    """Records ids of tests that ACTUALLY START and ACTUALLY SUCCEED
    (never the requested ids)."""

    def __init__(self):
        unittest.TestResult.__init__(self)
        self.started_raw = []
        self.success_raw = []

    def startTest(self, test):
        unittest.TestResult.startTest(self, test)
        self.started_raw.append(test.id())

    def addSuccess(self, test):
        unittest.TestResult.addSuccess(self, test)
        self.success_raw.append(test.id())


def digest_of(ids):
    block = "\n".join(sorted("test_canvas_ownership." + i for i in ids))
    return hashlib.sha256(block.encode("utf-8")).hexdigest()


def main():
    # frozen-inventory self-check (independent of the run)
    frozen_unique = len(set(IDS)) == len(IDS) == 89
    frozen_digest_ok = digest_of(IDS) == EXPECT_DIGEST

    # REAL discovery — the proven N4 shape, from the package dir (cwd).
    loader = unittest.TestLoader()
    suite = loader.discover("tests")
    tests = flatten(suite)
    disc_raw = [t.id() for t in tests]
    disc = [canon(t) for t in disc_raw]
    shape_ok = all(c is not None for c in disc)
    disc_ids = [c for c in disc if c is not None]
    discovered = len(disc_ids)
    unique_disc = shape_ok and len(set(disc_ids)) == discovered
    # F7: the ACTUAL discovered set must equal the frozen inventory.
    disc_set_eq = shape_ok and sorted(disc_ids) == sorted(IDS)

    # run + inspect what ACTUALLY started/succeeded
    res = RecResult()
    suite.run(res)
    started = [canon(s) for s in res.started_raw]
    started_shape = all(c is not None for c in started)
    started_ids = [c for c in started if c is not None]
    started_unique = (started_shape
                      and len(set(started_ids)) == len(started_ids))
    set_eq = started_shape and sorted(started_ids) == sorted(IDS)
    # F7: record the ACTUAL addSuccess ids — the exact success names must
    # equal the frozen inventory (not merely counts).
    success = [canon(s) for s in res.success_raw]
    success_shape = all(c is not None for c in success)
    success_ids = [c for c in success if c is not None]
    success_unique = (success_shape
                      and len(set(success_ids)) == len(success_ids))
    success_set_eq = success_shape and sorted(success_ids) == sorted(IDS)
    started_digest_ok = (started_shape
                         and digest_of(started_ids) == EXPECT_DIGEST)

    groups_actual = (collections.Counter(c.split(".", 1)[0] for c in started_ids)
                     if started_shape else {})
    groups_ok = dict(groups_actual) == GROUPS

    n_fail = len(res.failures)
    n_err = len(res.errors)
    n_skip = len(res.skipped)
    n_xf = len(res.expectedFailures)
    n_us = len(res.unexpectedSuccesses)
    passed = res.testsRun - (n_fail + n_err + n_skip + n_xf + n_us)

    summary.update({
        "discovered": discovered, "started": len(started),
        "tests_run": res.testsRun, "passed": passed, "failed": n_fail,
        "errors": n_err, "skipped": n_skip, "expected_failures": n_xf,
        "unexpected_successes": n_us,
        "ids_digest_ok": started_digest_ok and frozen_digest_ok,
        "unique_ok": unique_disc and started_unique,
        "groups_ok": groups_ok,
        "frozen_ok": frozen_unique and frozen_digest_ok,
        "shape_ok": shape_ok and started_shape,
        "disc_set_ok": disc_set_eq,
        "success_set_ok": success_set_eq and success_unique,
    })
    ok = (summary["shape_ok"] and summary["frozen_ok"]
          and summary["unique_ok"] and summary["groups_ok"]
          and summary["ids_digest_ok"] and set_eq
          and summary["disc_set_ok"] and summary["success_set_ok"]
          and discovered == 89 and len(started) == 89
          and res.testsRun == 89 and passed == 89
          and len(success_ids) == 89
          and n_fail == 0 and n_err == 0 and n_skip == 0
          and n_xf == 0 and n_us == 0)
    summary["verdict"] = "ok" if ok else "fail"
    try:
        with open(OUT_PATH, "w", encoding="utf-8") as fh:
            json.dump(summary, fh, sort_keys=True)
    except OSError:
        # write error NOT swallowed: non-zero exit; the harness fails closed
        # on the missing/invalid JSON regardless.
        return 1
    return 0 if ok else 1


try:
    sys.exit(main())
except SystemExit:
    raise
except BaseException:
    # Narrow structured failure ONLY — never messages/values/tracebacks.
    try:
        with open(OUT_PATH, "w", encoding="utf-8") as fh:
            json.dump(summary, fh, sort_keys=True)
    except OSError:
        pass
    sys.exit(1)
PY
) >"$CHILD_LOG" 2>&1
child_rc=$?

# F7: the fresh cache prefix must NOT have been created (with -B nothing is
# written; a created prefix is an anomaly -> fail closed).
if [[ -e "$CACHE_PREFIX" || -L "$CACHE_PREFIX" ]]; then
  echo "agent-canvas-preflight: cache prefix was created — refusing (unexpected)" >&2
  exit 1
fi

if (( child_rc != 0 )); then
  echo "agent-canvas-preflight: FAILED closed (child rc=$child_rc; no retry; details in the private 0700 log)" >&2
  exit 1
fi

vline="$(validate_json "$OUT_JSON")"
vrc=$?
check_validate_line "$vline" "$vrc"
exit $?
