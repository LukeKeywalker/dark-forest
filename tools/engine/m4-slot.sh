#!/usr/bin/env bash
# tools/engine/m4-slot.sh — M4 targeted foreground sbt slot helper.
#
# M4-E2 corrections (2026-12-24, STATIC review of M4-E1 delivery):
#   (1) testOnly suite names are combined into ONE sbt argument
#       ('coreJVM/testOnly pkg.Spec other.Spec'); suite tokens are restricted to
#       ^[A-Za-z0-9_.$]+$ (NO shell/sbt glob interpolation); the module token is
#       validated BEFORE any array use; testOnly REQUIRES explicit suite(s).
#   (2) the pre/post manifest is a positive ALLOWLIST of source/script/doc
#       extensions only, pruning ALL target/, node_modules/, .git/, dist/, cache/,
#       generated/, stainless-dist, fixtures, *.log, *.env, secret/credential
#       names — credentials/fixture files are never hashed.
#   (3) sbt rc + UTC evidence and the full postlude run even when the XML summary
#       or the drift check fails; rc is never masked (a nonzero sbt/timeout rc is
#       reported verbatim; auxiliary failures only ever ADD a failure).
#   Postlude additionally VERIFIES after every run (success OR failure): pin,
#   tracking absence, pg status, and that the lock is free after release — a
#   non-free lock FAILS (exit 1), never merely warns. Lifecycle/guard calls are
#   never timeout-wrapped; only the foreground sbt child is bounded.
#
# M6 opt-in (2026-12-25): fresh M6-ui-* slugs ONLY in --no-pg mode with the
#   SOLE task browser/fastLinkJS additionally pipe the SAME bounded sbt child's
#   combined stdout+stderr through tools/engine/m6-compiler-diagnostics.py —
#   a foreground in-process filter that writes the verbatim private sbt.log as
#   a straight pass-through (never read back) and publishes location-only
#   compiler-diagnostics.txt (allowlisted source/line/col/category headers;
#   no messages/values/snippets). PIPESTATUS is captured immediately: the sbt
#   rc is preserved verbatim; filter failure only ADDS a failure. ALL other
#   slugs/modes/tasks take the original path with NO change. REAL-2 (2026-12-25,
#   ADDITIVE): fresh M6-real-* slugs take the SAME filter path for ANY
#   already-allowed task set (incl. --pg combined testOnly tasks and compile);
#   the ONLY difference is the filter allowlist — the exact static roots
#   <repo>/{server,core,wire,postgres,memory,browser}/src/{main,test}/scala with
#   known canonical regular nonsymlink .scala sources. NO task/argument
#   expansion; no guard/lock/manifest/pin/lifecycle/timeout/redirection/
#   private-visibility/rc/failure change; M6-ui-* behavior UNCHANGED.
#
# USAGE
#   bash tools/engine/m4-slot.sh NEW-SLUG --pg|--no-pg 'module/task' ['suite' ...] ...
#
#   NEW-SLUG  fresh evidence slug -> target/verification/m4-<slug>/ (refuses
#             overwrite/symlinks). Allowed: [A-Za-z0-9][A-Za-z0-9._-]{0,63}.
#   --pg      run under a NEW run-owned PostgreSQL fixture (pg-guard + pg-lifecycle).
#   --no-pg   no fixture; the same preflight / tracking-free checks still apply.
#   Tasks     ONLY <module>/<task> with task in {compile test testOnly fastLinkJS
#             fullLinkJS}, module in the explicit allow list (coreJVM coreJS wireJVM
#             wireJS browser memory postgres laws verification server); fastLinkJS/
#             fullLinkJS only for coreJS/wireJS/browser. testOnly MUST be followed
#             by at least one explicit suite name; all suites of one testOnly are
#             passed to sbt as a SINGLE argument. No arbitrary code, no
#             clean/publish/actions, no sbt options, no shell metacharacters.
#
# SAFETY MODEL (mirrors ./verify; guard/lifecycle helpers preserved unchanged):
#   * Pin: project/build.properties must be inode 2936910, size 18, SHA256
#     5c151cfd124dfbc97684cabe1850778140273a2fdbd0a20072a1ab08d59c830e — checked
#     before AND after lock acquisition AND again in the postlude. Opened
#     read-only ONLY (never '>' / written).
#   * Preflight: pg-lifecycle status must say "not running"; target/verification/
#     {pg.run,pg.env,e2e.lock} absent incl. symlinks; a read-only flock probe shows
#     the build lock free before start. flock -x -w 600 on fd 9 is held through
#     verified teardown; after release the lock MUST be free again or the run FAILS.
#   * --pg: pg-guard refuse_prior_pg_tracking -> "$LIFECYCLE" start -> record_owned_run
#     -> single-verified teardown trap. Lifecycle/guard calls are NEVER timeout-wrapped,
#     never manually cleaned, never given credentials. The synthetic pg.env is sourced
#     INTERNALLY (verify-style, set -a) only after record_owned_run; never copied,
#     read via tools, or displayed.
#   * Foreground: timeout --signal=TERM --kill-after=20s 570s sbt -batch ... > private
#     log (never displayed); no retries; rc captured faithfully, never masked.
#   * Evidence dir: pre/post source hash manifests (allowlisted sources/scripts/docs),
#     prior exact module test-report XML preserved FLAT in prior/ (nothing deleted),
#     a fresh marker, and a sanitized XML name/tests/errors/failures/skipped summary.
#     ANY drift / skip / error / missing fresh XML fails closed.
set -euo pipefail
umask 077

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
die() { echo "m4-slot: $*" >&2; exit 1; }

PIN_FILE="$ROOT/project/build.properties"
PIN_INODE=2936910; PIN_SIZE=18
PIN_SHA="5c151cfd124dfbc97684cabe1850778140273a2fdbd0a20072a1ab08d59c830e"
VERIF="$ROOT/target/verification"
LIFECYCLE="$ROOT/tools/engine/pg-lifecycle.sh"
GUARD="$ROOT/tools/engine/pg-guard.sh"
SBT_MAX_S=570
LOCK_WAIT_S=600

# Explicit, bounded toolchain (coordinator directive; identical pins to ./verify).
export JAVA_HOME="/usr/lib/jvm/java-21-openjdk-amd64"
NODE_HOME="$HOME/.nvm/versions/node/v24.22.3"
export PATH="$JAVA_HOME/bin:$NODE_HOME/bin:$HOME/.sdkman/candidates/sbt/current/bin:$PATH"
export SBT_OPTS="-Xmx1536m -XX:ActiveProcessorCount=2"

# --- usage / argument parsing -------------------------------------------------
usage() {
  echo "usage: bash tools/engine/m4-slot.sh NEW-SLUG --pg|--no-pg 'module/task' ['suite' ...] ..." >&2
  exit 2
}
(( $# >= 3 )) || usage
SLUG="$1"; shift
PG_MODE=""
case "$1" in
  --pg)    PG_MODE=pg;  shift ;;
  --no-pg) PG_MODE=no;  shift ;;
  *) usage ;;
esac
(( $# >= 1 )) || usage   # at least one task
[[ "$SLUG" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ ]] || die "invalid slug '$SLUG'"

# Module -> test-reports base dir; task allow list; JS-only link tasks.
declare -A MOD_DIR=(
  [coreJVM]=core/jvm [coreJS]=core/js [wireJVM]=wire/jvm [wireJS]=wire/js
  [browser]=browser [memory]=memory [postgres]=postgres [laws]=laws
  [verification]=verification [server]=server )
is_js_mod() { case "$1" in coreJS|wireJS|browser) return 0 ;; *) return 1 ;; esac; }

# SBTARGS: one entry per sbt argument. A testOnly task + its suites become a
# SINGLE combined argument ("mod/testOnly s1 s2"); every other task is one token.
declare -a SBTARGS=() NAMED_MODULES=() TEST_MODULES=()
pending=""        # nonempty while a testOnly task awaits its (mandatory) suite names
pending_suites=0  # suite count collected for the pending testOnly
for tok in "$@"; do
  if [[ "$tok" == */* ]]; then
    # A new module/task token CLOSES any pending testOnly: suites are mandatory,
    # and the task + all its suites become ONE combined sbt argument.
    if [[ -n "$pending" ]]; then
      (( pending_suites > 0 )) || die "testOnly '$pending' has no explicit suite name(s) — refusing"
      SBTARGS+=("$pending")
      pending=""; pending_suites=0
    fi
    mod="${tok%%/*}"; task="${tok#*/}"
    # Module token strictly validated (alphanumeric only) BEFORE associative-array use.
    [[ "$mod" =~ ^[A-Za-z0-9]+$ ]] || die "malformed module token '$mod' in '$tok'"
    # Module token validated BEFORE any array use.
    [[ -n "${MOD_DIR[$mod]:-}" ]] || die "unknown module in '$tok' (allowed: ${!MOD_DIR[*]})"
    case "$task" in
      compile|test|testOnly) ;;
      fastLinkJS|fullLinkJS) is_js_mod "$mod" || die "$task not applicable to module '$mod'" ;;
      *) die "task '$task' in '$tok' is not allowed (only compile/test/testOnly/fastLinkJS/fullLinkJS; no clean/publish/actions)" ;;
    esac
    [[ " ${NAMED_MODULES[*]-} " == *" $mod "* ]] || NAMED_MODULES+=("$mod")
    if [[ "$task" == test || "$task" == testOnly ]]; then
      [[ " ${TEST_MODULES[*]-} " == *" $mod "* ]] || TEST_MODULES+=("$mod")
    fi
    if [[ "$task" == testOnly ]]; then
      pending="$tok"          # suites mandatory; combined into ONE argument on close
    else
      SBTARGS+=("$tok")
    fi
  else
    # Bare token: only legal as a suite name of the pending testOnly.
    [[ -n "$pending" ]] || die "stray argument '$tok' (only testOnly may take suite names)"
    # Restrictive: letters/digits/_/. $ ONLY — no '*', no glob/metachar interpolation.
    [[ "$tok" =~ ^[A-Za-z0-9_.$]+$ ]] || die "suite name '$tok' contains disallowed characters"
    pending="$pending $tok"
    pending_suites=$(( pending_suites + 1 ))
  fi
done
# Close a trailing testOnly the same way (combined single sbt argument).
if [[ -n "$pending" ]]; then
  (( pending_suites > 0 )) || die "testOnly '$pending' has no explicit suite name(s) — refusing"
  SBTARGS+=("$pending")
fi

# --- preflight checks (return nonzero + message; callers decide die vs postlude) --
check_pin() {
  local f="$PIN_FILE" ino sz sha
  [[ -f "$f" && ! -L "$f" ]] || { echo "m4-slot: pin file $f missing or symlinked" >&2; return 1; }
  read -r ino sz <<<"$(stat -c '%i %s' "$f")"
  [[ "$ino" == "$PIN_INODE" && "$sz" == "$PIN_SIZE" ]] \
    || { echo "m4-slot: pin file changed (inode $ino size $sz; expected $PIN_INODE/$PIN_SIZE)" >&2; return 1; }
  sha="$(sha256sum "$f")"; sha="${sha%% *}"
  [[ "$sha" == "$PIN_SHA" ]] || { echo "m4-slot: pin file SHA256 mismatch" >&2; return 1; }
}
check_no_tracking() {
  local f
  for f in pg.run pg.env e2e.lock; do
    [[ ! -e "$VERIF/$f" && ! -L "$VERIF/$f" ]] || {
      echo "m4-slot: pre-existing $VERIF/$f (incl. symlink) — refusing; state left alone (no auto-clean)" >&2
      return 1; }
  done
}
check_pg_idle() {
  local out
  out="$("$LIFECYCLE" status 2>/dev/null)" || {
    echo "m4-slot: pg-lifecycle status failed (docker unavailable?) — cannot verify fixture is idle" >&2
    return 1; }
  [[ "$out" == "not running" ]] || { echo "m4-slot: pg fixture status is not 'not running' — refusing" >&2; return 1; }
}
command -v timeout >/dev/null 2>&1 || die "GNU timeout required but not found"
command -v python3 >/dev/null 2>&1 || die "python3 required (sanitized XML summary) but not found"
command -v sbt >/dev/null 2>&1 || die "sbt not on the pinned PATH"
[[ -x "$LIFECYCLE" ]] || die "pg-lifecycle.sh absent or not executable"
check_pin         || die "pin preflight failed"
check_no_tracking || die "tracking preflight failed"
check_pg_idle     || die "pg-idle preflight failed"

# --- fresh evidence directory (refuse overwrite / symlinks) ----------------------
mkdir -p "$VERIF"
EVID="$VERIF/m4-$SLUG"
[[ ! -e "$EVID" && ! -L "$EVID" ]] || die "$EVID already exists (or is a symlink) — refusing overwrite"
mkdir "$EVID" || die "could not create $EVID"

# --- serialization lock (fd 9 over the pin file; read-only, NEVER truncated) ------
exec 9<"$PIN_FILE"
exec 8<"$PIN_FILE"                    # read-only probe fd
flock -n 8 || die "build lock is BUSY before start — refusing"
exec 8>&-
flock -x -w "$LOCK_WAIT_S" 9 || die "could not acquire build lock within ${LOCK_WAIT_S}s"
check_pin || die "pin re-check after lock acquisition failed"

# --- PG fixture (guarded; NEVER timeout-wrapped) ----------------------------------
on_exit() {
  local rc=$?
  stop_owned_run_once || true
  (( rc != 0 )) && exit "$rc"
  (( TEARDOWN_FAILED == 1 )) && exit 1
  exit 0
}
trap_signal() { exit "$1"; }

if [[ "$PG_MODE" == pg ]]; then
  # shellcheck disable=SC1090
  source "$GUARD" || die "pg-guard contract violation"
  refuse_prior_pg_tracking || die "pre-existing PG run tracking — refusing to launch; state left alone"
  "$LIFECYCLE" start || die "pg-lifecycle start failed"
  record_owned_run || die "post-start fixture state invalid — halting; not using this fixture; pointer KEPT"
  trap on_exit EXIT
  trap 'trap_signal 130' INT
  trap 'trap_signal 143' TERM
  [[ -f "$PG_ENV_FILE" ]] || die "pg-lifecycle start did not produce $PG_ENV_FILE"
  # Synthetic env sourced INTERNALLY only (verify-style); never copied/read/displayed.
  set -a; # shellcheck disable=SC1090
  source "$PG_ENV_FILE"; set +a
fi

# --- pre/post source hash manifests (POSITIVE allowlist: sources/scripts/docs) ----
# Only source/script/doc extensions are hashed. Pruned: every target/, node_modules/,
# .git/, dist/, cache/, generated/ tree, tools/engine/stainless-dist, fixtures,
# *.log, *.env, secret/credential names. docs/milestones/ excluded per assignment.
# Symlinks are not regular files (-type f) and are skipped.
snapshot() {
  local out="$1" f r; local -a roots=()
  for r in core wire browser memory postgres server laws verification e2e \
           characterization tools project docs; do
    [[ -d "$r" ]] && roots+=("$r")
  done
  {
    for f in build.sbt verify dev package.json package-lock.json; do
      [[ -f "$f" && ! -L "$f" ]] && sha256sum "$f"
    done
    find "${roots[@]}" -type f \
      \( -name '*.scala' -o -name '*.sbt' -o -name '*.sh' -o -name '*.md' \
         -o -name '*.py'  -o -name '*.mjs' -o -name '*.cjs' -o -name '*.js' \
         -o -name '*.ts'  -o -name '*.json' -o -name '*.properties' \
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

# Preserve EXISTING exact module test-report XML flat in prior/ (nothing deleted;
# no recursive backup trees; symlinks refused). Same-named XMLs across platform
# trees (e.g. core/jvm + core/js) are preserved side-by-side under a module prefix.
preserve_prior_xml() {
  local mod xmlroot x
  mkdir "$EVID/prior"
  for mod in "${NAMED_MODULES[@]}"; do
    xmlroot="$ROOT/${MOD_DIR[$mod]}/target/test-reports"
    [[ -d "$xmlroot" ]] || continue
    for x in "$xmlroot"/*.xml; do
      [[ -e "$x" ]] || continue
      [[ -f "$x" && ! -L "$x" ]] || die "prior test-report '$x' is not a regular nonsymlink file"
      cp -- "$x" "$EVID/prior/${mod}__$(basename "$x")"
    done
  done
}

snapshot "$EVID/manifest-pre.sha256"
preserve_prior_xml
MARKER="$EVID/xml-fresh.marker"
touch "$MARKER" || die "could not touch the fresh XML marker"

START_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# M6 opt-in (location-only compiler diagnostics):
#   * M6-ui-* (UNCHANGED): ONLY fresh M6-ui-* slugs in --no-pg mode whose SOLE
#     task is browser/fastLinkJS route the combined sbt output through an
#     in-process foreground filter that (a) writes the verbatim private log as
#     a straight pass-through (never read back; no tee, no process
#     substitution, no background work) and (b) publishes location-only
#     compiler-diagnostics.txt beside it.
#   * M6-real-* (REAL-2, ADDITIVE): fresh M6-real-* slugs take the SAME
#     filter/pipeline/rc contract for ANY already-allowed task set (incl. --pg
#     combined testOnly tasks and compile); the filter allowlist becomes the
#     exact static roots <repo>/{server,core,wire,postgres,memory,browser}/
#     src/{main,test}/scala (known canonical regular nonsymlink .scala
#     sources). NO task/argument expansion; no guard/lock/manifest/pin/
#     lifecycle/timeout/redirection/private-visibility/rc/failure change.
# EVERY other slug/mode/task set uses the original direct-redirect invocation
# unchanged. AUX_FAILED must exist BEFORE the run so the filter can only ADD a
# failure (never mask the sbt rc).
COMPILER_DIAG=0
DIAG_ROOT_ARGS=()
if [[ "$PG_MODE" == no && "$SLUG" == M6-ui-* \
      && ${#SBTARGS[@]} -eq 1 && "${SBTARGS[0]}" == "browser/fastLinkJS" ]]; then
  COMPILER_DIAG=1
  DIAG_ROOT_ARGS=( "$ROOT/browser/src/main/scala/darkforest/browser" )
elif [[ "$SLUG" == M6-real-* ]]; then
  COMPILER_DIAG=1
  DIAG_ROOT_ARGS=( static-roots
    "$ROOT/server/src/main/scala"   "$ROOT/server/src/test/scala"
    "$ROOT/core/src/main/scala"     "$ROOT/core/src/test/scala"
    "$ROOT/wire/src/main/scala"     "$ROOT/wire/src/test/scala"
    "$ROOT/postgres/src/main/scala" "$ROOT/postgres/src/test/scala"
    "$ROOT/memory/src/main/scala"   "$ROOT/memory/src/test/scala"
    "$ROOT/browser/src/main/scala"  "$ROOT/browser/src/test/scala" )
fi

# --- bounded foreground sbt (private log; never displayed; no retries) ------------
echo "m4-slot: running bounded sbt slot (slug=$SLUG mode=$PG_MODE sbt-args=${#SBTARGS[@]})"
rc=0
AUX_FAILED=0   # sticky: filter/drift/XML/teardown/post-verification failures (never masks rc)
set +e
if (( COMPILER_DIAG == 1 )); then
  # SAME timeout-bounded sbt child; identical task arguments. PIPESTATUS is
  # captured IMMEDIATELY: PIPESTATUS[0] is the original sbt/timeout rc and is
  # preserved verbatim; a nonzero filter rc is only ever an ADDITIVE failure.
  timeout --signal=TERM --kill-after=20s "$SBT_MAX_S" sbt -batch "${SBTARGS[@]}" 2>&1 \
    | python3 -B "$ROOT/tools/engine/m6-compiler-diagnostics.py" \
        "$EVID/sbt.log" "$EVID/compiler-diagnostics.txt" "${DIAG_ROOT_ARGS[@]}"
  PIPE=(${PIPESTATUS[@]})
  rc="${PIPE[0]}"
  if (( ${PIPE[1]} != 0 )); then
    echo "m4-slot: compiler-diagnostics filter failed rc=${PIPE[1]} — additive failure only (rc not masked)" >&2
    AUX_FAILED=1
  fi
else
  timeout --signal=TERM --kill-after=20s "$SBT_MAX_S" sbt -batch "${SBTARGS[@]}" \
    >"$EVID/sbt.log" 2>&1
  rc=$?
fi
set -e
echo "m4-slot: sbt finished rc=$rc (raw log kept private at $EVID/sbt.log)"

# 1. Drift check (evidence only; bounded sanitized diff).
snapshot "$EVID/manifest-post.sha256"
if ! cmp -s "$EVID/manifest-pre.sha256" "$EVID/manifest-post.sha256"; then
  echo "m4-slot: SOURCE DRIFT DETECTED between pre/post manifests (bounded diff):" >&2
  { diff "$EVID/manifest-pre.sha256" "$EVID/manifest-post.sha256" | head -20 >&2; } || true
  AUX_FAILED=1
fi

# 2. Sanitized fresh XML summary (fail on stale/symlink/zero/skip/error/missing).
#    Only modules that actually ran test/testOnly must produce fresh XML.
declare -a xml_dirs=()
for mod in "${TEST_MODULES[@]-}"; do
  [[ -n "$mod" ]] && xml_dirs+=("$ROOT/${MOD_DIR[$mod]}/target/test-reports")
done
if ((${#xml_dirs[@]} > 0)); then
  set +e
  python3 -B - "$MARKER" "$EVID/xml-summary.txt" "${xml_dirs[@]}" <<'PY'
import sys, os, glob, xml.etree.ElementTree as ET
marker, summary, dirs = sys.argv[1], sys.argv[2], sys.argv[3:]
mt = os.path.getmtime(marker)
lines, bad, fresh_total = [], [], 0
for d in dirs:
    mod_fresh = 0
    for x in sorted(glob.glob(os.path.join(d, "*.xml"))):
        if os.path.islink(x):
            bad.append("symlink test-report: %s" % x); continue
        if os.path.getmtime(x) <= mt:
            continue  # stale; not from this run
        try:
            r = ET.parse(x).getroot()
        except Exception:
            bad.append("unparseable test-report: %s" % x); continue
        if r.tag != "testsuite":
            bad.append("root not <testsuite>: %s" % x); continue
        vals = [r.get(k) for k in ("tests", "errors", "failures", "skipped")]
        if any(v is None for v in vals):
            bad.append("missing tests/errors/failures/skipped attr: %s" % x); continue
        t, e, f, sk = (int(v) for v in vals)
        name = r.get("name") or os.path.basename(x)
        if t < 1: bad.append("zero tests: %s" % x)
        if e or f or sk: bad.append("errors=%d failures=%d skipped=%d: %s" % (e, f, sk, x))
        lines.append("%s tests=%d errors=%d failures=%d skipped=%d" % (name, t, e, f, sk))
        mod_fresh += 1; fresh_total += 1
    if mod_fresh == 0:
        bad.append("no fresh test-report XML under %s" % d)
with open(summary, "w") as fh:
    fh.write("# sanitized fresh XML summary (names/counts only; raw logs never displayed)\n")
    fh.write("# marker: %s\n" % marker)
    fh.write("\n".join(lines) + "\n" if lines else "(no fresh XML)\n")
if bad:
    for b in bad:
        print("m4-slot: " + b, file=sys.stderr)
    sys.exit(1)
print("m4-slot: fresh XML summary OK — %d report(s); details in %s" % (fresh_total, summary))
PY
  xml_rc=$?
  set -e
  (( xml_rc == 0 )) || AUX_FAILED=1
fi

END_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# 3. Postlude — ALWAYS runs (success OR failure), lock still held until release.
POSTLUDE_OK=1
# 3a. Single verified stop BEFORE any success report (pg mode; never retried).
if [[ "$PG_MODE" == pg ]]; then
  stop_owned_run_once || { echo "m4-slot: fixture teardown FAILED — pointer KEPT" >&2; AUX_FAILED=1; }
fi
# 3b. Post-verification: pin / tracking absence / pg status — even after failure.
check_pin         || { echo "m4-slot: POST pin check FAILED" >&2; POSTLUDE_OK=0; }
check_no_tracking || { echo "m4-slot: POST tracking check FAILED" >&2; POSTLUDE_OK=0; }
check_pg_idle     || { echo "m4-slot: POST pg-status check FAILED" >&2; POSTLUDE_OK=0; }
# 3c. Release the lock; a NON-FREE lock afterwards is a hard failure, never a warn.
flock -u 9 2>/dev/null || { echo "m4-slot: lock release failed" >&2; POSTLUDE_OK=0; }
exec 8<"$PIN_FILE"
if flock -n 8; then
  echo "m4-slot: build lock confirmed FREE after release"
else
  echo "m4-slot: build lock NOT free after release — FAILING closed" >&2
  POSTLUDE_OK=0
fi
exec 8>&-

# 3d. UTC + rc evidence (always written; sanitized facts only).
{
  echo "slug=$SLUG mode=$PG_MODE start=$START_UTC end=$END_UTC sbt_rc=$rc"
  echo "aux_failed=$AUX_FAILED postlude_ok=$POSTLUDE_OK"
  if [[ "$PG_MODE" == pg ]]; then
    echo "pg_stop_state=${PG_STOP_STATE:-unset} teardown_failed=${TEARDOWN_FAILED:-unset}"
  fi
  echo "evidence=$EVID"
} > "$EVID/meta.txt"

# 3e. Faithful exit: a nonzero sbt/timeout rc is reported VERBATIM; auxiliary
#     failures (drift/XML/teardown/post-verification/lock) only ADD a failure.
final_rc=$rc
if (( final_rc == 0 )) && (( AUX_FAILED == 1 || POSTLUDE_OK == 0 )); then
  final_rc=1
fi
echo "m4-slot: slot complete (slug=$SLUG, sbt rc=$rc, final rc=$final_rc); evidence: $EVID"
exit "$final_rc"