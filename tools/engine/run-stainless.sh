#!/usr/bin/env bash
# Verify the DarkForest claim decision with Stainless against the EXACT core sources.
# Owned by Worker A. Pinned user-space Stainless 0.11.6 (dotty standalone, bundled z3/cvc5).
# Usage: tools/engine/run-stainless.sh [extra stainless args...]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DIST="$ROOT/tools/engine/stainless-dist/dist"
JAVA_BIN="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}/bin/java"
CORE_DIR="$ROOT/core/src/main/scala/darkforest/core"
PROOF_DIR="$ROOT/verification/stainless"
REPORT_DIR="$ROOT/target/verification"
REPORT="$REPORT_DIR/stainless-report.txt"

if [[ ! -x "$JAVA_BIN" ]]; then
  echo "run-stainless: missing JDK at $JAVA_BIN (set JAVA_HOME)" >&2
  exit 2
fi
if [[ ! -f "$DIST/lib/stainless-dotty-standalone-0.11.6.jar" ]]; then
  echo "run-stainless: missing pinned Stainless dist at $DIST" >&2
  exit 2
fi

# The exact production decision sources, consumed verbatim (contract.md §6).
SOURCES=(
  "$CORE_DIR/Ids.scala"
  "$CORE_DIR/Model.scala"
  "$CORE_DIR/Decision.scala"
)
# The separate proof harness that consumes them.
while IFS= read -r f; do SOURCES+=("$f"); done < <(find "$PROOF_DIR" -name '*.scala' | sort)

mkdir -p "$REPORT_DIR"
CP="$DIST/lib/stainless-dotty-standalone-0.11.6.jar:$DIST/lib/stainless-library.jar"

set +e
"$JAVA_BIN" -cp "$CP" stainless.Main --verification --cache-dir="$ROOT/target/stainless-cache" \
  "${SOURCES[@]}" "$@" 2>&1 | tee "$REPORT"
STATUS=${PIPESTATUS[0]}
set -e

# A Stainless run must prove every obligation: fail on any invalid/unknown VC or a crash.
if [[ $STATUS -ne 0 ]]; then
  echo "run-stainless: Stainless exited with status $STATUS (see $REPORT)" >&2
  exit "$STATUS"
fi
if grep -qE "invalid: [1-9]|unknown: [1-9]" "$REPORT"; then
  echo "run-stainless: invalid or unknown verification conditions — see $REPORT" >&2
  exit 1
fi
echo "run-stainless: all claim-decision obligations proved ($REPORT)"