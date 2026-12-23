#!/usr/bin/env bash
# Fetch the pinned Stainless 0.11.6 dotty-standalone dist into tools/engine/stainless-dist.
# Owned by Worker A. User-space, public download only; the dist is gitignored.
# Idempotent: skips if already present. Usage: tools/engine/fetch-stainless.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST_DIR="$ROOT/tools/engine/stainless-dist"
VERSION="0.11.6"
URL="https://github.com/epfl-lara/stainless/releases/download/v${VERSION}/stainless-dotty-standalone-${VERSION}-linux.zip"

if [[ -f "$DIST_DIR/dist/lib/stainless-dotty-standalone-${VERSION}.jar" ]]; then
  echo "fetch-stainless: already present at $DIST_DIR"
  exit 0
fi

command -v curl >/dev/null 2>&1 || { echo "fetch-stainless: curl is required" >&2; exit 2; }
mkdir -p "$DIST_DIR"
echo "fetch-stainless: downloading Stainless $VERSION (linux) ..."
curl -fsSL --retry 3 -o "$DIST_DIR/stainless.zip" "$URL"
unzip -q -o "$DIST_DIR/stainless.zip" -d "$DIST_DIR"
rm -f "$DIST_DIR/stainless.zip"
[[ -f "$DIST_DIR/dist/lib/stainless-dotty-standalone-${VERSION}.jar" ]] || { echo "fetch-stainless: extraction failed" >&2; exit 1; }
echo "fetch-stainless: ready at $DIST_DIR/dist"