"""M5-H phase-report gate: one C-rehearsal PHASE.json must be a clean pass
against a FROZEN, independent minimum named check inventory.

Usage (repo root; stdlib only):

    env -i PATH=/usr/bin:/bin python3 -B tools/migration/harness/check_phase.py \
        --phase bootstrap --report RUN_DIR/bootstrap.json \
        [--out RUN_DIR/check-bootstrap.json]

The C rehearsal executable writes `<phase>.json` exclusively (CREATE_NEW, 0600)
into the run dir: {"schema_version", "phase", "ok", "started_utc",
"finished_utc", "checks": [{id, ok, note}], "counts": {name: n},
"differences": [...], "failures": [...], "error": string|null}.

This gate REQUIRES (fail closed on ANY violation):
  * regular nonsymlink file; JSON parses; schema_version present;
  * phase matches; ok == true; error is null; failures is an EMPTY list;
  * checks is a list of {id, ok, note} objects; EVERY check has ok == true
    (a non-ok, malformed or missing-shaped check is a failure);
  * the phase's FROZEN minimum named inventory (PHASE_CHECKS below, derived
    independently from tools/migration/runtime.md §4-§7 AND the actual
    M5Rehearsal*.scala check ids) is present — each required id EXACTLY ONCE
    (missing OR duplicated fails closed; C2 adds strict duplicate checks on its
    side, this is the gate-side enforcement of the same rule);
  * REQUIRED_COUNTS (frozen from runtime.md): e.g. bootstrap applies EXACTLY
    9 migrations to EACH database and verifies 2 databases.
Extra checks beyond the minimum are allowed (they must also be ok == true);
the inventory is a floor, not a ceiling.

A missing, stale, skipped, duplicated or malformed report/inventory is NEVER
a green. Output is a bounded sanitized line (phase, check count, inventory
status — numbers/flags only; notes and differences are NOT echoed).
Exit 0 on a clean pass, 1 otherwise.
"""

import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pg import HarnessError, write_fresh_private  # noqa: E402

PHASES = ("bootstrap", "shadow", "write", "recover")

# --- frozen minimum named inventories (independent derivation) -----------------
# Common input checks added by M5Rehearsal.executePhase/loadLegacyInputs for
# EVERY phase: the four legacy-input checks PLUS the x01-x10 expectations
# cross-checks (C2: A's hand-authored expectations vs the oracle — every
# discrepancy fails closed; expectations.json is a pinned fixture artifact).
COMMON_CHECKS = [
    "legacy-selfcheck-passed",
    "oracle-selfcheck-flag",
    "queued-present",
    "expectations-present",
    "x01-expectations-counts",
    "x02-expectations-version",
    "x03-expectations-hidden",
    "x04-expectations-orders",
    "x05-expectations-badges",
    "x06-expectations-born",
    "x07-expectations-run-seconds",
    "x08-expectations-managed",
    "x09-expectations-workspaces",
    "x10-expectations-queued",
]

# runtime.md §4 b01-b10 + M5RehearsalBootstrap.scala check ids (both databases).
_BOOTSTRAP_CHECKS = [
    "b01-env-gate",
    "b02-pg-major-16", "b03-migrations-exact", "b04-empty-tables-checked",
    "b04-core-tables-empty", "b05-rehearsal-schema-absent",
    "b06-shadow-db-exists",
    "b07-pg-major-16", "b08-migrations-exact", "b09-empty-tables-checked",
    "b09-core-tables-empty", "b10-rehearsal-schema-absent",
]

# runtime.md §5 s01-s18 (incl. s07b, C2's s10b) per database label + the C2
# per-node s11-node-history checks + s17 cross-db parity + M5RehearsalShadow.scala
# check ids (labels: "darkforest", "m5_shadow").
_SHADOW_PER_DB = [
    "s01-import-present", "s02-event-payload-roundtrip", "s03-node-record-roundtrip",
    "s04-clock-parity", "s05-canvas-parity", "s06-window-visible-set",
    "s07-window-birth-and-order", "s07b-ui-order-pin", "s08-window-badges",
    "s09-ownership-unclaimed", "s10-resolve-parity", "s10b-hidden-lookup-refusal",
    "s11-rich-history-parity", "s12-hidden-history-refusal", "s13-teammate-history",
    "s14-registered-order-counts", "s15-quarantine-audit", "s16-no-effects",
    "s18-public-data-authority",
]

# C2: EVERY sampled node gets its own named check s11-node-history/<label>/<id>.
# The sampled set is a PINNED fixture constant (oracle.json sampled_histories is
# byte-identity-stable across runs; validate_fixture.py enforces the frozen key
# set at fixture time, so these ids cannot silently drift).
_SHADOW_SAMPLED_NODES = [
    "canvas:00000000-0000-0000-0000-000000000066",
    "session:alpha-work",
    "session:beta-work",
    "session:clock-tie",
    "session:enrich",
    "session:turn-then-failed",
]
_SHADOW_CHECKS = (["%s/%s" % (c, label)
                   for label in ("darkforest", "m5_shadow")
                   for c in _SHADOW_PER_DB]
                  + ["s11-node-history/%s/%s" % (label, node)
                     for label in ("darkforest", "m5_shadow")
                     for node in _SHADOW_SAMPLED_NODES]
                  + ["s17-cross-db-parity"])

# runtime.md §6 w01-w13 (incl. w01b/w01c + C2's w01d) + M5RehearsalWrite.scala ids.
_WRITE_CHECKS = [
    "w01-preconditions", "w01b-queued-recipe", "w01c-fresh-id-resolved",
    "w01d-fresh-id-pin",
    "w02-queued-dedup-first-accept", "w03-queued-dedup-second-accept",
    "w04-tombstones-preserved", "w05-claim-ana-rev0-to-1",
    "w06-teammate-read-and-unavailable", "w07-foreign-conflict-no-auto-release",
    "w08-claim-replay-idempotent", "w09-plant-pending-reserved",
    "w10-plant-dispatched-takework", "w11-ledger-exactly-one-create",
    "w12-abandoned-rediscovery-readonly", "w13-durable-summary",
]

# runtime.md §7 r01-r08 + M5RehearsalRecover.scala check ids.
_RECOVER_CHECKS = [
    "r01-ledger-exactly-one", "r02-restored-end-state", "r03-restore-digest-parity",
    "r04-worker-startup-recovery", "r05-confirm-once", "r06-authoritative-untouched",
    "r07-release-restored-only", "r08-authoritative-invariant",
]

PHASE_CHECKS = {
    "bootstrap": COMMON_CHECKS + _BOOTSTRAP_CHECKS,
    "shadow": COMMON_CHECKS + _SHADOW_CHECKS,
    "write": COMMON_CHECKS + _WRITE_CHECKS,
    "recover": COMMON_CHECKS + _RECOVER_CHECKS,
}

# Frozen count requirements (runtime.md): ("exact", n) pins the value; ("min", n)
# is a presence floor (value >= n; n>=1 means the key MUST exist).
REQUIRED_COUNTS = {
    "bootstrap": {
        "migrations_applied_darkforest": ("exact", 9),
        "migrations_applied_shadow": ("exact", 9),
        "databases_verified": ("exact", 2),
        "b04-empty-tables-checked": ("min", 1),  # exact value is C-internal
        "b09-empty-tables-checked": ("min", 1),
    },
    "shadow": {},     # dynamic s<label>.<k> keys: presence floor enforced below
    "write": {},      # dynamic write.<k> keys: presence floor enforced below
    "recover": {},
}
COUNT_FLOORS = {
    "shadow": 1,   # at least one count entry must exist
    "write": 1,
}


def phase_required_checks(phase: str):
    """The frozen minimum named inventory for a phase (used by summary.py too)."""
    return list(PHASE_CHECKS[phase])


def phase_required_counts(phase: str):
    return dict(REQUIRED_COUNTS[phase])


def validate_report(doc, phase):
    """Pure validation of a parsed PHASE.json. Returns (clean, info dict).
    info contains bounded numbers/flags only."""
    info = {
        "phase": phase,
        "ok": False,
        "checks_total": 0,
        "failures": -1,
        "error_present": False,
        "missing_required": [],
        "duplicate_required": [],
        "bad_checks": 0,
        "counts_ok": False,
    }
    if not isinstance(doc, dict):
        return False, info
    info["checks_total"] = len(doc.get("checks") or []) if isinstance(doc.get("checks"), list) else -1
    failures = doc.get("failures")
    error = doc.get("error")
    checks = doc.get("checks")
    counts = doc.get("counts") if isinstance(doc.get("counts"), dict) else {}

    # 1. shape + phase + ok + error + failures
    shape_ok = (doc.get("phase") == phase
                and doc.get("ok") is True
                and error is None
                and isinstance(failures, list) and len(failures) == 0)
    info["failures"] = len(failures) if isinstance(failures, list) else -1
    info["error_present"] = error is not None

    # 2. every check well-formed and ok == true
    bad_checks = 0
    seen = {}
    if isinstance(checks, list):
        for c in checks:
            if not isinstance(c, dict) or not isinstance(c.get("id"), str) \
                    or c.get("ok") is not True:
                bad_checks += 1
                continue
            seen[c["id"]] = seen.get(c["id"], 0) + 1
    else:
        bad_checks = 1
    info["bad_checks"] = bad_checks

    # 3. frozen minimum inventory: each required id present EXACTLY once
    required = PHASE_CHECKS[phase]
    missing = sorted(i for i in required if seen.get(i, 0) == 0)
    duplicates = sorted(i for i in required if seen.get(i, 0) > 1)
    info["missing_required"] = missing
    info["duplicate_required"] = duplicates

    # 4. counts: exact pins + presence floors
    counts_ok = True
    for key, (mode, n) in REQUIRED_COUNTS[phase].items():
        actual = counts.get(key)
        if not isinstance(actual, int) or isinstance(actual, bool):
            counts_ok = False
        elif mode == "exact":
            counts_ok = counts_ok and actual == n
        else:
            counts_ok = counts_ok and actual >= n
    floor = COUNT_FLOORS.get(phase, 0)
    if floor:
        counts_ok = counts_ok and len(counts) >= floor

    clean = bool(shape_ok and bad_checks == 0 and not missing and not duplicates
                 and counts_ok)
    info["ok"] = clean
    info["counts_ok"] = counts_ok
    return clean, info


def main(argv=None):
    parser = argparse.ArgumentParser(prog="check-phase")
    parser.add_argument("--phase", required=True, choices=PHASES)
    parser.add_argument("--report", required=True)
    parser.add_argument("--out", default=None,
                        help="optional fresh sanitized summary path (0600)")
    args = parser.parse_args(argv)
    try:
        path = args.report
        if os.path.islink(path) or not os.path.isfile(path):
            raise HarnessError("phase-report-missing", "phase report missing or not regular")
        with open(path, "r", encoding="utf-8") as fh:
            doc = json.load(fh)
        clean, info = validate_report(doc, args.phase)
        summary = {"schema_version": 1, **info}
        if args.out:
            write_fresh_private(args.out, json.dumps(summary, indent=2, sort_keys=True) + "\n")
    except HarnessError as exc:
        print("check-phase FAILED [%s]: %s" % (exc.code, exc.detail), file=sys.stderr)
        return 1
    except (OSError, ValueError) as exc:
        print("check-phase FAILED [harness-%s]" % type(exc).__name__, file=sys.stderr)
        return 1
    # Bounded sanitized line only (no notes, no differences, no content).
    print("check-phase: phase=%s ok=%s checks=%d failures=%d missing=%d dup=%d bad=%d counts_ok=%s"
          % (args.phase, info["ok"], info["checks_total"], info["failures"],
             len(info["missing_required"]), len(info["duplicate_required"]),
             info["bad_checks"], info["counts_ok"]))
    return 0 if info["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())