#!/usr/bin/env bash
#
# PURPOSE
#   Tiny, safe FOREGROUND wrapper that runs EXACTLY ./verify with the pinned
#   toolchain and records private UTC evidence. ./verify OWNS its locks and
#   internal timeouts: this wrapper adds NO outer timeout, NO flock holding,
#   and NO lifecycle actions (start/stop are never invoked; only the read-only
#   `status` probe). The pin-file FD is used ONLY for read-only lock-free
#   PROBES, strictly closed BEFORE the verify run and re-probed after release.
#   (Context: an external writer once took a write-mode lock and truncated
#   project/build.properties — byte-exact since restored; the pin file is
#   therefore opened read-only here and NEVER written or truncated.)
#
# USAGE
#   bash tools/engine/m4-gate.sh NEW-SLUG e2e [--case NAME --seed 21627]
#   bash tools/engine/m4-gate.sh NEW-SLUG laws|reload|scale
#
#   e2e accepts ONLY the bare form or the exact pair `--case NAME --seed 21627`
#   (NAME: [A-Za-z0-9._-]+; seed MUST be 21627). laws/reload/scale take no
#   extra arguments. Evidence: target/verification/m4-gate-<SLUG>/ with a
#   private gate.log (never displayed), pre/post allowlist manifests, drift
#   check, and UTC rc meta incl. postlude_ok.
set -euo pipefail
umask 077

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
die() { echo "m4-gate: $*" >&2; exit 1; }

PIN_FILE="$ROOT/project/build.properties"
PIN_INODE=2936910; PIN_SIZE=18
PIN_SHA="5c151cfd124dfbc97684cabe1850778140273a2fdbd0a20072a1ab08d59c830e"
VERIF="$ROOT/target/verification"
LIFECYCLE="$ROOT/tools/engine/pg-lifecycle.sh"

# Explicit, bounded toolchain (identical pins to ./verify / m4-slot.sh).
export JAVA_HOME="/usr/lib/jvm/java-21-openjdk-amd64"
NODE_HOME="$HOME/.nvm/versions/node/v24.22.3"
export PATH="$JAVA_HOME/bin:$NODE_HOME/bin:$HOME/.sdkman/candidates/sbt/current/bin:$PATH"
export SBT_OPTS="-Xmx1536m -XX:ActiveProcessorCount=2"

# --- usage / strict argument validation -----------------------------------------
(( $# >= 2 )) || { echo "usage: bash tools/engine/m4-gate.sh NEW-SLUG e2e [--case NAME --seed 21627] | laws|reload|scale" >&2; exit 2; }
SLUG="$1"; shift
[[ "$SLUG" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ ]] || die "invalid slug '$SLUG'"
VERB="$1"; shift
GATE_ARGS=()
case "$VERB" in
  e2e)
    if (( $# > 0 )); then
      (( $# == 4 )) || die "e2e accepts ONLY '--case NAME --seed 21627' or no extra args"
      [[ "$1" == --case ]] || die "expected --case (got '$1')"
      [[ "$2" =~ ^[A-Za-z0-9._-]+$ ]] || die "invalid case name '$2'"
      [[ "$3" == --seed ]] || die "expected --seed (got '$3')"
      [[ "$4" == 21627 ]] || die "e2e seed must be 21627 (got '$4')"
      GATE_ARGS=(--case "$2" --seed 21627)
    fi ;;
  laws|reload|scale)
    (( $# == 0 )) || die "$VERB takes no extra arguments" ;;
  *) die "unknown verb '$VERB' (allowed: e2e laws reload scale)" ;;
esac

# --- checks (return nonzero + message; callers decide) ---------------------------
check_pin() {
  local f="$PIN_FILE" ino sz sha
  [[ -f "$f" && ! -L "$f" ]] || { echo "m4-gate: pin file missing or symlinked" >&2; return 1; }
  read -r ino sz <<<"$(stat -c '%i %s' "$f")"
  [[ "$ino" == "$PIN_INODE" && "$sz" == "$PIN_SIZE" ]] || { echo "m4-gate: pin changed (inode $ino size $sz)" >&2; return 1; }
  sha="$(sha256sum "$f")"; sha="${sha%% *}"
  [[ "$sha" == "$PIN_SHA" ]] || { echo "m4-gate: pin SHA256 mismatch" >&2; return 1; }
}
check_no_tracking() {
  local f
  for f in pg.run pg.env e2e.lock; do
    [[ ! -e "$VERIF/$f" && ! -L "$VERIF/$f" ]] || {
      echo "m4-gate: pre-existing $VERIF/$f (incl. symlink) — refusing; state left alone" >&2
      return 1; }
  done
}
check_pg_idle() {
  local out
  out="$("$LIFECYCLE" status 2>/dev/null)" || {
    echo "m4-gate: pg-lifecycle status probe failed (read-only; docker unavailable?)" >&2; return 1; }
  [[ "$out" == "not running" ]] || { echo "m4-gate: pg fixture not idle ('not running' expected)" >&2; return 1; }
}
# READ-ONLY lock-free probe: open fd 8 on the pin file, non-blocking flock, CLOSE
# STRICTLY. The fd never survives past the probe — ./verify must acquire the lock
# itself; a helper-held fd would deadlock it. NEVER write-mode, NEVER held.
probe_lock_free() {
  exec 8<"$PIN_FILE"
  local ok=0
  flock -n 8 || ok=1
  exec 8>&-
  (( ok == 0 ))
}

[[ -x "$ROOT/verify" ]] || die "./verify absent or not executable"
[[ -x "$LIFECYCLE" ]] || die "pg-lifecycle.sh absent or not executable"
check_pin         || die "pin preflight failed"
check_no_tracking || die "tracking preflight failed"
check_pg_idle     || die "pg-idle preflight failed"
probe_lock_free   || die "build lock is BUSY before start — refusing (read-only probe; not held)"

# --- fresh private evidence dir (umask 077; refuse overwrite/symlinks) ------------
mkdir -p "$VERIF"
EVID="$VERIF/m4-gate-$SLUG"
[[ ! -e "$EVID" && ! -L "$EVID" ]] || die "$EVID exists (or is a symlink) — refusing overwrite"
mkdir "$EVID" || die "could not create $EVID"
[[ ! -v M9_GUARDED_WEB ]] || die 'refusing external M9 output override'
if [[ "$SLUG" == M9-* && "$VERB" == e2e ]]; then
  source "$ROOT/tools/engine/m9-assets.sh"
fi

# --- pre/post allowlist manifests (same as m4-slot.sh; includes e2e, excludes
# docs/milestones; only documented generated outputs pruned: all target/ trees,
# node_modules, .git, dist (e.g. browser/web/dist), cache, generated,
# stainless-dist, fixtures, *.log, *.env, secret/credential names).
snapshot() {
  local out="$1" f r; local -a roots=()
  for r in core wire browser memory postgres server laws verification e2e \
           characterization tools project docs; do
    [[ -d "$r" ]] && roots+=("$r")
  done
  local -a native=()
  if [[ "$SLUG" == M9-* ]]; then
    roots+=(integrations/agent-canvas)
    native=(-o -name '*.tsx' -o -name '*.patch' -o -name '*.diff' -o -name '*.editpatch.txt')
  fi
  {
    for f in build.sbt verify dev package.json package-lock.json; do
      [[ -f "$f" && ! -L "$f" ]] && sha256sum "$f"
    done
    find "${roots[@]}" -type f \
      \( -name '*.scala' -o -name '*.sbt' -o -name '*.sh' -o -name '*.md' \
         -o -name '*.py'  -o -name '*.mjs' -o -name '*.cjs' -o -name '*.js' \
         -o -name '*.ts'  -o -name '*.json' -o -name '*.properties' \
         "${native[@]}" \
         -o -name '*.html' -o -name '*.css' -o -name '*.conf' \
         -o -name '*.yml' -o -name '*.yaml' -o -name '*.sql' -o -name 'run' \) \
      -not -path '*/target/*'      -not -path '*/node_modules/*' \
      -not -path '*/.git/*'        -not -path '*/dist/*' \
      -not -path '*/cache/*'       -not -path '*/generated/*' \
      -not -path 'tools/engine/stainless-dist/*' \
      -not -path 'characterization/fixtures/*' -not -path '*/fixtures/*' \
      -not -path 'docs/milestones/*' \
      -not -name '*.log' -not -name '*.env' \
      -not -name '*secret*' -not -name '*credential*' \
      -print0 | sort -z | xargs -0 -r sha256sum
  } > "$out"
}
snapshot "$EVID/manifest-pre.sha256"
START_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# --- foreground run: EXACTLY ./verify args; NO outer timeout/flock/lifecycle ------
echo "m4-gate: running ./verify $VERB ${GATE_ARGS[*]-} (log private: $EVID/gate.log)"
rc=0
set +e
"$ROOT/verify" "$VERB" "${GATE_ARGS[@]}" >"$EVID/gate.log" 2>&1
rc=$?
set -e

# --- postlude: ALWAYS runs; rc preserved; failures only ADD -----------------------
AUX_FAILED=0; POSTLUDE_OK=1
snapshot "$EVID/manifest-post.sha256"
if ! cmp -s "$EVID/manifest-pre.sha256" "$EVID/manifest-post.sha256"; then
  echo "m4-gate: SOURCE DRIFT during the gate (bounded diff):" >&2
  { diff "$EVID/manifest-pre.sha256" "$EVID/manifest-post.sha256" | head -20 >&2; } || true
  AUX_FAILED=1
fi
check_pin         || { echo "m4-gate: POST pin check FAILED" >&2; POSTLUDE_OK=0; }
check_no_tracking || { echo "m4-gate: POST tracking check FAILED" >&2; POSTLUDE_OK=0; }
check_pg_idle     || { echo "m4-gate: POST pg-status check FAILED" >&2; POSTLUDE_OK=0; }
probe_lock_free   || { echo "m4-gate: build lock NOT free after run — failing closed" >&2; POSTLUDE_OK=0; }
END_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
{
  echo "slug=$SLUG verb=$VERB args=${GATE_ARGS[*]-} start=$START_UTC end=$END_UTC rc=$rc"
  echo "aux_failed=$AUX_FAILED postlude_ok=$POSTLUDE_OK"
  echo "evidence=$EVID"
} > "$EVID/meta.txt"
final_rc=$rc
if (( final_rc == 0 )) && (( AUX_FAILED == 1 || POSTLUDE_OK == 0 )); then final_rc=1; fi
echo "m4-gate: gate wrapper complete (rc=$rc final=$final_rc); evidence: $EVID"
exit "$final_rc"