"""M5-H classpath extractor: pull server/Test/fullClasspath out of the sbt log.

Usage (repo root; stdlib only):

    env -i PATH=/usr/bin:/bin python3 -B tools/migration/harness/extract_classpath.py \
        --raw EVID/log/sbt_classpath.log --out EVID/classpath.txt

The gate runs ONE bounded sbt child:

    sbt -batch 'server/Test/compile' 'export server/Test/fullClasspath'

`export` prints the resolved classpath as a single colon-joined line. sbt
interleaves its own logging, so this extractor takes the LONGEST line that
contains the test-classes output directory, validates the shape (absolute
entries only, non-empty), and writes it fresh-only 0600 to --out. No sbt
version negotiation, no testOnly, no sbt startup probes. Exit 0 on success,
1 on any missing/malformed classpath (fail closed — the java phases then
cannot run).
"""

import argparse
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from pg import HarnessError, write_fresh_private  # noqa: E402

MARKER = "test-classes"


def main(argv=None):
    parser = argparse.ArgumentParser(prog="extract-classpath")
    parser.add_argument("--raw", required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    try:
        if os.path.islink(args.raw) or not os.path.isfile(args.raw):
            raise HarnessError("classpath-missing", "sbt raw log missing or not regular")
        with open(args.raw, "r", encoding="utf-8", errors="replace") as fh:
            lines = fh.read().splitlines()
        candidates = [ln.strip() for ln in lines if MARKER in ln and ln.strip().startswith("/")]
        if not candidates:
            raise HarnessError("classpath-missing", "no classpath line in the sbt log")
        best = max(candidates, key=len)
        entries = [e for e in best.split(":") if e]
        if not entries or any(not e.startswith("/") for e in entries):
            raise HarnessError("classpath-malformed", "classpath entries are not absolute")
        if len(entries) < 2:
            raise HarnessError("classpath-malformed", "classpath has too few entries")
        write_fresh_private(args.out, best + "\n")
    except HarnessError as exc:
        print("extract-classpath FAILED [%s]: %s" % (exc.code, exc.detail), file=sys.stderr)
        return 1
    except OSError as exc:
        print("extract-classpath FAILED [harness-%s]" % type(exc).__name__, file=sys.stderr)
        return 1
    print("extract-classpath: entries=%d (written 0600)" % len(entries))
    return 0


if __name__ == "__main__":
    sys.exit(main())
