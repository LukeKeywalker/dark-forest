#!/usr/bin/env bash
# M0 characterization runner.
#
# Modes:
#   run.sh            (default) capture fresh fixtures into a temporary directory and
#                     COMPARE them against the tracked expectations in fixtures/;
#                     fails on any drift. Also runs the Python and JS suites.
#   run.sh capture    refresh the tracked fixtures (explicit, deliberate).
#   run.sh suites     only run the Python/JS suites.
#
# Hard failures (no silent skips): missing node/python/playwright/Chrome or absent UI
# tests abort with a non-zero status. Generated logs never land in the repository:
# stdout only, plus an optional log outside the repo via DARKFOREST_CHAR_LOG.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
MODE="${1:-run}"
case "$MODE" in run|capture|suites) ;; *) echo "usage: run.sh [run|capture|suites]" >&2; exit 2;; esac

export PATH="$HOME/.nvm/versions/node/v24.22.3/bin:$PATH"
export CHROME_BIN="${CHROME_BIN:-$(command -v google-chrome || true)}"

# ---- prerequisites: fail loudly, never skip ----
command -v python3 >/dev/null || { echo "missing prerequisite: python3" >&2; exit 1; }
command -v node >/dev/null || { echo "missing prerequisite: node (expect $HOME/.nvm/versions/node/v24.22.3/bin)" >&2; exit 1; }
NODE_MAJOR="$(node --version | sed 's/^v//;s/\..*$//')"
if [ "$NODE_MAJOR" -lt 24 ]; then echo "node >= 24 required, found $(node --version)" >&2; exit 1; fi
node -e "require.resolve('playwright')" >/dev/null 2>&1 || {
  echo "missing prerequisite: playwright (run npm ci at the repository root)" >&2; exit 1; }
UI_TESTS=(tests/ui/test*.cjs)
[ -e "${UI_TESTS[0]}" ] || { echo "missing prerequisite: UI test files under tests/ui" >&2; exit 1; }
if [ -z "$CHROME_BIN" ]; then
  echo "missing prerequisite: set CHROME_BIN or install google-chrome (UI tests launch a real browser)" >&2
  exit 1
fi

STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
SUMMARY="darkforest M0 characterization $STAMP (mode=$MODE)"
echo "== $SUMMARY"
echo "node: $(node --version)  python: $(python3 --version 2>&1)  chrome: $CHROME_BIN"

log_output() {
  if [ -n "${DARKFOREST_CHAR_LOG:-}" ]; then
    mkdir -p "$(dirname "$DARKFOREST_CHAR_LOG")"
    "$@" >>"$DARKFOREST_CHAR_LOG" 2>&1
  else
    "$@"
  fi
}

run_suites() {
  echo; echo "== python suites (tests/web tests/events tests/observers tests/host)"
  PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tests -t . -p 'test_*.py' -v
  echo; echo "== js UI suites (tests/ui)"
  node --test --test-concurrency=2 tests/ui/test*.cjs
}

case "$MODE" in
  suites)
    run_suites
    ;;
  capture)
    echo; echo "== refreshing tracked fixtures (explicit capture mode)"
    PYTHONDONTWRITEBYTECODE=1 python3 characterization/capture_fixtures.py
    ;;
  run)
    echo; echo "== fresh deterministic capture vs tracked expectations"
    TMP="$(mktemp -d)"
    trap 'rm -rf "$TMP"' EXIT
    PYTHONDONTWRITEBYTECODE=1 python3 characterization/capture_fixtures.py --out "$TMP/fixtures"
    if diff -r characterization/fixtures "$TMP/fixtures" >/dev/null; then
      echo "fixtures match the tracked expectations"
    else
      echo "FIXTURE DRIFT: fresh capture differs from characterization/fixtures" >&2
      diff -r characterization/fixtures "$TMP/fixtures" || true
      exit 1
    fi
    run_suites
    ;;
esac

echo; echo "OK: $SUMMARY"