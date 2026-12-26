"""M5 legacy rehearsal importer — CLI entry point.

Invoked as (the importer directory is the script dir; no package install needed):

    python3 tools/migration/importer/__main__.py <command> [options]

Commands (normative interface: tools/migration/importer.md):
  preflight      read-only checks only (guard, container, backup, migrations, empty stage)
  import         full transactional import + quarantine + digest report
  digest         read-only stage digest report (no import)
  assert-equality  compare two digest reports (replay equality; exit 0 equal, 1 mismatch)

Pinned rehearsal defaults (integration decision, B2): forest `main`; registered
workspaces oak+maple; grants ana:Read ana:Claim ana:Plant ben:Read ben:Claim rae:Read
(permissions validated against core Policy.StoreGrant: Read|Claim|Plant|Manage).

Every command fails closed with a closed reason code (errors.CODES) and exit 1.
No command ever: writes the backup, reads oracle.json, starts/stops containers, runs
migrations, touches anything outside the run-dir outputs, or passes credentials anywhere.
"""

import argparse
import json
import os
import sys

# Script-dir imports (the importer is a self-contained stdlib tool, not an installed package).
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from errors import ImporterError  # noqa: E402
from guard import Guard  # noqa: E402
from stage import (  # noqa: E402
    assert_equality, digest_stage, import_snapshot, preflight, validate_run_dir,
    write_report,
)

EXIT_OK = 0
EXIT_FAIL = 1

DEFAULT_FOREST = "main"
DEFAULT_WORKSPACES = ["oak", "maple"]
# Pinned synthetic actors (legacy.md §3 identity set): permissions are the core
# Policy.StoreGrant vocabulary (Read/Claim/Plant/Manage; Plant gates creation config).
DEFAULT_GRANTS = ["ana:Read", "ana:Claim", "ana:Plant", "ben:Read", "ben:Claim", "rae:Read"]


def _add_common(p: argparse.ArgumentParser):
    p.add_argument("--run-dir", required=True,
                   help="dedicated m5-* run dir under target/verification (holds backup.sqlite only)")
    p.add_argument("--guard-token", required=True,
                   help="guard grant token file written by the running guard (worker C)")
    p.add_argument("--pg-container-id", required=True,
                   help="12/64-hex id of the run-owned pg-lifecycle container")
    p.add_argument("--database", choices=("darkforest", "m5_shadow"), default="darkforest",
                   help="target database in the ONE verified fixture (two independent fresh DBs)")
    p.add_argument("--timeout-seconds", type=int, default=300)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="darkforest-importer", description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("preflight", help="read-only checks only")
    _add_common(p)
    p.add_argument("--expect-source-sha256", default=None)

    p = sub.add_parser("import", help="transactional import + report")
    _add_common(p)
    p.add_argument("--forest-id", default=DEFAULT_FOREST)
    p.add_argument("--workspace", action="append", default=None,
                   help="registered workspace (repeatable; default oak + maple)")
    p.add_argument("--grant", action="append", default=None,
                   help="ACTOR:Permission grant (repeatable; default pins ana/ben/rae)")
    p.add_argument("--expect-source-sha256", required=True,
                   help="REQUIRED synthetic-only backup pin (sha256 of backup.sqlite)")
    p.add_argument("--report-out", default=None,
                   help="report path (default RUN_DIR/import-report.json)")

    p = sub.add_parser("digest", help="read-only stage digest report")
    _add_common(p)
    p.add_argument("--report-out", default=None)

    p = sub.add_parser("assert-equality", help="compare two digest reports")
    p.add_argument("report_a")
    p.add_argument("report_b")
    return parser


def _parse_grants(items):
    from vocab import STORE_GRANTS
    grants = []
    for item in items:
        if item.count(":") != 1:
            raise ImporterError("grant-invalid", "grant must be ACTOR:Permission")
        actor, permission = item.split(":", 1)
        if not actor or permission not in STORE_GRANTS:
            raise ImporterError("grant-invalid", "grant permission outside the closed vocabulary")
        if any(ord(c) < 0x20 or ord(c) == 0x7F for c in actor):
            raise ImporterError("grant-invalid", "actor contains a control character")
        grants.append((actor, permission))
    return grants


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    try:
        if args.command == "assert-equality":
            with open(args.report_a, "r", encoding="utf-8") as fh:
                report_a = json.load(fh)
            with open(args.report_b, "r", encoding="utf-8") as fh:
                report_b = json.load(fh)
            assert_equality(report_a, report_b)
            print("equality: OK")
            return EXIT_OK

        run_dir = validate_run_dir(os.path.abspath(args.run_dir))
        backup_path = os.path.join(run_dir, "backup.sqlite")
        guard = Guard(args.guard_token, args.pg_container_id, args.timeout_seconds,
                      database=args.database)

        if args.command == "preflight":
            result = preflight(guard, backup_path, run_dir, args.expect_source_sha256)
            guard.verify_end()
            print("preflight: OK run={} db={} source_sha256={}".format(
                result["run_slug"], args.database, result["source_sha256"]))
            return EXIT_OK

        if args.command == "import":
            preflight(guard, backup_path, run_dir, args.expect_source_sha256)
            workspaces = args.workspace if args.workspace else list(DEFAULT_WORKSPACES)
            grants = _parse_grants(args.grant if args.grant is not None else list(DEFAULT_GRANTS))
            report_out = args.report_out or os.path.join(run_dir, "import-report.json")
            report = import_snapshot(
                guard, backup_path, args.forest_id, workspaces, grants, run_dir,
                args.expect_source_sha256, report_out)
            guard.verify_end()
            print("import: OK run={} db={} report={}".format(
                report["run_slug"], args.database, report_out))
            return EXIT_OK

        if args.command == "digest":
            guard.inspect_container()
            guard.wait_ready()
            digests = digest_stage(guard)
            report = {"version": 2, "run_slug": guard.run_slug,
                      "database": args.database, "digests": digests}
            report_out = args.report_out or os.path.join(run_dir, "stage-digest.json")
            write_report(report, report_out)
            guard.verify_end()
            print("digest: OK run={} db={} report={}".format(
                report["run_slug"], args.database, report_out))
            return EXIT_OK

        raise ImporterError("transform-error", "unknown command")
    except (ImporterError, OSError, ValueError) as exc:
        # CLOSED diagnostics only: code + content-free detail; no row content, no paths
        # beyond the run dir, no credentials, no source text.
        if isinstance(exc, ImporterError):
            print("importer FAILED [{}]: {}".format(exc.code, exc.detail), file=sys.stderr)
        else:
            print("importer FAILED [io-error]: {}".format(type(exc).__name__), file=sys.stderr)
        return EXIT_FAIL


if __name__ == "__main__":
    sys.exit(main())
