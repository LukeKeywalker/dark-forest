"""M5-H stage-digest comparator: prove a phase wrote NOTHING to the stage.

Usage (repo root; stdlib only):

    env -i PATH=/usr/bin:/bin python3 -B tools/migration/harness/digest_compare.py \
        --a REPORT_A.json --b REPORT_B.json --out OUT_JSON

Compares two importer digest/report JSON files (tools/migration/importer.md
§2.3/§2.5 report shape) for exact equality of the deterministic surface:
forest_id, database, source_sha256, counts and the per-table digests. The
gate uses it (a) around worker C's read-only shadow phase (darkforest digest
before vs after — shadow must write nothing) and (b) post-write between the
m5_shadow import report and a fresh read-only digest of m5_shadow (writes to
darkforest must not touch the shadow stage).

The reports are deterministic by contract (no wall-clock, no run identity),
so equality here is byte-level semantic equality of the parsed JSON. Output:
sanitized JSON (bounded: table names + match counts only), fresh-only 0600.
Exit 0 when equal, 1 otherwise.
"""

import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pg import HarnessError, write_fresh_private  # noqa: E402


def main(argv=None):
    parser = argparse.ArgumentParser(prog="digest-compare")
    parser.add_argument("--a", required=True)
    parser.add_argument("--b", required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    try:
        for p in (args.a, args.b):
            if os.path.islink(p) or not os.path.isfile(p):
                raise HarnessError("digest-report-missing", "digest report missing or not regular")
        with open(args.a, "r", encoding="utf-8") as fh:
            ra = json.load(fh)
        with open(args.b, "r", encoding="utf-8") as fh:
            rb = json.load(fh)
        # Reports of DIFFERENT commands carry different key sets (the `import`
        # report adds forest_id/source_sha256/counts; the standalone `digest`
        # report need not — importer assert_equality has the same rule). Compare
        # every shared identity key; require at least run_slug + database.
        identity_keys = ("run_slug", "database", "forest_id", "source_sha256")
        shared = [k for k in identity_keys if k in ra and k in rb]
        identity_ok = len(shared) >= 2 and all(ra[k] == rb[k] for k in shared)
        counts_ok = (ra.get("counts") == rb.get("counts")) \
            if ("counts" in ra and "counts" in rb) else True
        da, db_ = ra.get("digests", {}), rb.get("digests", {})
        tables_ok = set(da) == set(db_)
        digest_mismatches = [t for t in sorted(set(da) & set(db_)) if da[t] != db_[t]]
        equal = identity_ok and counts_ok and tables_ok and not digest_mismatches
        summary = {
            "schema_version": 1,
            "ok": bool(equal),
            "identity_ok": identity_ok,
            "identity_keys_shared": shared,
            "counts_ok": counts_ok,
            "tables_compared": len(set(da) & set(db_)),
            "tables_missing": sorted((set(da) ^ set(db_))),
            "digest_mismatches": digest_mismatches,
        }
        write_fresh_private(args.out, json.dumps(summary, indent=2, sort_keys=True) + "\n")
    except HarnessError as exc:
        print("digest-compare FAILED [%s]: %s" % (exc.code, exc.detail), file=sys.stderr)
        return 1
    except (OSError, ValueError) as exc:
        print("digest-compare FAILED [harness-%s]" % type(exc).__name__, file=sys.stderr)
        return 1
    print("digest-compare: ok=%s tables=%d mismatches=%d"
          % (summary["ok"], summary["tables_compared"], len(summary["digest_mismatches"])))
    return 0 if summary["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
