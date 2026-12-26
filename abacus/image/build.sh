#!/usr/bin/env bash
# abacus/image/build.sh — DarkForest M5 private-image builder (LANDED, worker E, E3).
#
# OFFLINE, foreground-only, bounded. Builds the immutable private-server image for
# darkforest.server.PrivateMain (D2/D3 landed contract:
# target/verification/m5-D-draft2/server/m5-private.md §1) on the LOCAL Docker
# daemon (27.3.1, default context, unix socket, buildkit default). No
# compose/stack/rollback (J owns those; abacus/stack/compose.yaml consumes ONLY
# the immutable image id this builder records). No network actions: docker build
# runs with --builder default --network=none --pull=false; sbt runs with
# -Dsbt.offline=true against the pinned local toolchain and the already-coursier-
# cached, build.sbt-pinned dependency set.
#
# USAGE (from the repo root)
#   bash abacus/image/build.sh FRESH_SLUG
#
#   FRESH_SLUG  fresh evidence slug -> target/verification/m5-image-<slug>/
#               (refuses overwrite/symlinks/reuse). Allowed:
#               [a-z0-9][a-z0-9._-]{0,31}. The slug is the ONLY user input; the
#               sbt tasks, Dockerfile, allowlists, pinned-inputs manifest and JVM
#               bounds are FIXED — no build command ever comes from user input.
#               Pins are NEVER changed automatically by this script.
#
# SAFETY MODEL (mirrors tools/engine/m4-slot.sh; the helper owns every lock):
#   * Pin: project/build.properties must be inode 2936910, size 18, SHA256
#     5c151cfd124dfbc97684cabe1850778140273a2fdbd0a20072a1ab08d59c830e — checked
#     before AND after lock acquisition AND again in the postlude. Opened
#     READ-ONLY (fd 9; never '>' / never written; no manual flock anywhere else).
#   * Preflight: pg.run/pg.env/e2e.lock absent (incl. symlinks); pg-lifecycle
#     status "not running"; pinned manifest abacus/image/inputs-pinned.sha256
#     present; LOCAL daemon only — DOCKER_HOST, DOCKER_CONTEXT, BUILDX_BUILDER,
#     BUILDKIT_HOST all unset, DOCKER_BUILDKIT unset-or-1, `docker context show`
#     == "default" (unix socket); docker server version pinned 27.3.1. No remote
#     buildx/registry input; no pull; no network; no docker run/create; no
#     Docker-config or .Config.Env access.
#   * Pinned toolchain (verified, recorded in image.json; never auto-changed):
#       Java  /usr/lib/jvm/java-21-openjdk-amd64  (PUBLIC release metadata:
#             JAVA_VERSION="21.0.13.1")
#       Node  $HOME/.nvm/versions/node/v24.22.3   (node --check of the shim only)
#       sbt   sdkman launcher current == 1.13.0 (readlink-verified); BUILD locked
#             by project/build.properties sbt.version=1.10.7 (the pin file above)
#       JVM   -XX:ActiveProcessorCount=2, heap <= 1536m (ENTRYPOINT, fixed)
#       Scala classes dir scala-3.3.6 (matches build.sbt scalaVersion; the four
#             EXACT project root classes dirs must EQUAL the classpath dirs)
#   * Two FIXED bounded foreground sbt children under the lock (timeout, private
#     logs, never copied/echoed, no retries, rc never masked):
#       1) sbt -batch 'set browser / target :=
#          file("<fresh evidence dir>/browser-target")'
#          'set browser / Compile / fullLinkJS / scalaJSLinkerOutputDirectory
#          := file("<fresh evidence dir>/link-dist")'
#          'set browser / Compile / fullLinkJS / scalaJSLinkerConfig ~=
#          (_.withSourceMap(false))' browser/fullLinkJS
#          — session-only redirects: the FIRST set moves ALL browser-only
#          streams/caches/products into the fresh per-build evidence dir, so
#          the sbt task cache is private per build and identical-input reruns
#          ALWAYS relink fresh (e3-r1/e3-r3 proved a shared-output-dir-only set
#          is cache-replayed and writes nowhere; no shared cache was ever moved,
#          deleted or invalidated). The SECOND set redirects the optimized link
#          into the fresh dedicated output; the THIRD disables source maps
#          (hashed input; production never emits a map). The shared
#          browser/target and browser/web/dist are NOT read, written,
#          overwritten, cleaned or moved; the shared browser/task cache is
#          untouched (it simply is not consulted for this project anymore).
#       2) sbt -batch 'export server/Runtime/fullClasspath'
#     No other sbt/build command is ever run; nothing comes from arguments.
#   * Pinned INPUTS manifest (drift rejection BEFORE copying):
#     abacus/image/inputs-pinned.sha256 pins the SHA256 of every system
#     binary/library/config/license input, the public JCE policy grant texts,
#     the nine migration SOURCES (bytes pinned against the classes-dir copies),
#     and EVERY runtime dependency jar actually on the exported classpath. The
#     assembler verifies each pin (regular, nonsymlink, exact digest) before it
#     is touched; ANY drift fails closed. Only narrow, known, PUBLIC packaged
#     paths are ever stat/hashed — never credentials, keys, certs or trust
#     stores (none are on any list; none is ever copied).
#   * Context assembly is ONE python3 -B stdlib process (zipfile/hashlib/os —
#     no per-file shell forks): deterministic project jars (ZIP_STORED, sorted
#     names, fixed 1980-01-01 timestamps, mode 0644) rebuilt from the EXACT
#     Runtime classes roots (server, postgres, core/jvm, wire/jvm ONLY — the
#     set must EQUAL the classpath directories; symlink dirs rejected), so the
#     ENTRYPOINT classpath /app/jars/* sees PrivateMain + all project classes +
#     the exact nine migrations + every dependency jar. No broad directories.
#     Context files are host-private (0600; bin/java and ld-linux 0700) — the
#     Dockerfile re-owns everything to 10001:10001 via COPY --chown and keeps
#     modes (executable bit preserved; no world host permissions).
#   * docker build --builder default --network=none --pull=false --progress=plain
#     with --iidfile (fresh path inside the evidence dir) — the image id is READ
#     FROM THE IIDFILE, never parsed from the private log; the log is never
#     echoed. NO mutable tag. Bounded by timeout. No prune, no global docker
#     manipulation, no daemon/profile changes, no shared changes.
#   * image.json is written ONLY when EVERYTHING passed: sbt rc, assembly,
#     docker build, source-manifest drift check, postlude pin/tracking/pg
#     re-verification and lock-release confirmation. Any failure leaves meta.txt
#     (failure record) and NO image.json.
#
# EVIDENCE (target/verification/m5-image-<slug>/):
#   meta.txt, manifest-pre.sha256, manifest-post.sha256, sbt-link.log (private),
#   classpath.raw, build.log (private, never echoed/printed), inputs.sha256,
#   assembly.json, image.id, image.json (success only), link-dist/main.js
#   (dedicated optimized bundle), check/shim.mjs + check/shim-check.log, context/.

set -euo pipefail
umask 077

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
die() { echo "image-build: $*" >&2; exit 1; }

# ------------------------------------------------------------------ arguments
(( $# == 1 )) || { echo "usage: bash abacus/image/build.sh FRESH_SLUG" >&2; exit 2; }
SLUG="$1"
[[ "$SLUG" =~ ^[a-z0-9][a-z0-9._-]{0,31}$ ]] || die "invalid slug '$SLUG'"

PIN_FILE="$ROOT/project/build.properties"
PIN_INODE=2936910; PIN_SIZE=18
PIN_SHA="5c151cfd124dfbc97684cabe1850778140273a2fdbd0a20072a1ab08d59c830e"
VERIF="$ROOT/target/verification"
LIFECYCLE="$ROOT/tools/engine/pg-lifecycle.sh"
SBT_MAX_S=570
DOCKER_MAX_S=900
LOCK_WAIT_S=600

JAVA_HOME_DIR="/usr/lib/jvm/java-21-openjdk-amd64"
JAVA_WANT_VERSION="21.0.13.1"
NODE_HOME="$HOME/.nvm/versions/node/v24.22.3"
NODE_WANT_VERSION="v24.22.3"
DOCKER_WANT_VERSION="27.3.1"
SBT_LAUNCHER_WANT="1.13.0"
SCALA_V="3.3.6"                      # == build.sbt scalaVersion; NEVER auto-changed
PINNED_MANIFEST="$ROOT/abacus/image/inputs-pinned.sha256"
IMAGE_PREFIX="$ROOT/target/verification/m5-image-$SLUG"
CTX="$IMAGE_PREFIX/context"
LINK_DIST="$IMAGE_PREFIX/link-dist"  # dedicated fresh optimized-link output

# Toolchain on the bounded PATH (identical pins to tools/engine/m4-slot.sh).
# sbt.offline=true: NO dependency resolution/retrieval of any kind.
export JAVA_HOME="$JAVA_HOME_DIR"
export PATH="$JAVA_HOME_DIR/bin:$NODE_HOME/bin:$HOME/.sdkman/candidates/sbt/current/bin:$PATH"
export SBT_OPTS="-Xmx1536m -XX:ActiveProcessorCount=2 -Dsbt.offline=true"

# ------------------------------------------------------------------ preflight
for c in timeout sha256sum stat flock find grep sed python3 docker sbt node readlink; do
  command -v "$c" >/dev/null 2>&1 || die "required command '$c' not found on the pinned PATH"
done
[[ -x "$LIFECYCLE" ]] || die "pg-lifecycle.sh absent or not executable"
[[ -f "$PINNED_MANIFEST" && ! -L "$PINNED_MANIFEST" ]] \
  || die "pinned inputs manifest $PINNED_MANIFEST missing — refusing"

check_pin() {
  local f="$PIN_FILE" ino sz sha
  [[ -f "$f" && ! -L "$f" ]] || { echo "image-build: pin file missing or symlinked" >&2; return 1; }
  read -r ino sz <<<"$(stat -c '%i %s' "$f")"
  [[ "$ino" == "$PIN_INODE" && "$sz" == "$PIN_SIZE" ]] \
    || { echo "image-build: pin file changed (inode $ino size $sz)" >&2; return 1; }
  sha="$(sha256sum "$f")"; sha="${sha%% *}"
  [[ "$sha" == "$PIN_SHA" ]] || { echo "image-build: pin file SHA256 mismatch" >&2; return 1; }
}
check_no_tracking() {
  local f
  for f in pg.run pg.env e2e.lock; do
    [[ ! -e "$VERIF/$f" && ! -L "$VERIF/$f" ]] || {
      echo "image-build: pre-existing $VERIF/$f (incl. symlink) — refusing; state left alone" >&2
      return 1; }
  done
}
check_pg_idle() {
  local out
  out="$("$LIFECYCLE" status 2>/dev/null)" || {
    echo "image-build: pg-lifecycle status failed — cannot verify fixture is idle" >&2
    return 1; }
  [[ "$out" == "not running" ]] || {
    echo "image-build: pg fixture status is not 'not running' — refusing" >&2; return 1; }
}
check_pin         || die "pin preflight failed"
check_no_tracking || die "tracking preflight failed"
check_pg_idle     || die "pg-idle preflight failed"

# Toolchain + LOCAL-daemon pins (facts verified; mismatch refuses; never auto-fixed).
[[ -f "$JAVA_HOME_DIR/release" && ! -L "$JAVA_HOME_DIR/release" ]] || die "pinned JRE release file missing"
grep -q "^JAVA_VERSION=\"$JAVA_WANT_VERSION\"\$" "$JAVA_HOME_DIR/release" \
  || die "pinned JRE public release metadata is not JAVA_VERSION=$JAVA_WANT_VERSION"
[[ -x "$NODE_HOME/bin/node" ]] || die "pinned node $NODE_WANT_VERSION missing"
[[ "$("$NODE_HOME/bin/node" --version)" == "$NODE_WANT_VERSION" ]] \
  || die "pinned node version mismatch"
[[ "$(readlink "$HOME/.sdkman/candidates/sbt/current")" == "$SBT_LAUNCHER_WANT" ]] \
  || die "sdkman sbt current is not the pinned launcher $SBT_LAUNCHER_WANT"
[[ -z "${DOCKER_HOST:-}"     ]] || die "DOCKER_HOST is set — refusing (local unix daemon only)"
[[ -z "${DOCKER_CONTEXT:-}"  ]] || die "DOCKER_CONTEXT is set — refusing (default context only)"
[[ -z "${BUILDX_BUILDER:-}"  ]] || die "BUILDX_BUILDER is set — refusing (no remote buildx input)"
[[ -z "${BUILDKIT_HOST:-}"   ]] || die "BUILDKIT_HOST is set — refusing (no remote buildkit input)"
[[ "${DOCKER_BUILDKIT:-1}" == "1" ]] || die "DOCKER_BUILDKIT=$DOCKER_BUILDKIT — refusing (buildkit default only)"
[[ "$(docker context show 2>/dev/null)" == "default" ]] \
  || die "active docker context is not 'default' — refusing"
DOCKER_SERVER_VERSION="$(docker version --format '{{.Server.Version}}' 2>/dev/null)" \
  || die "docker daemon version unreadable — refusing"
[[ "$DOCKER_SERVER_VERSION" == "$DOCKER_WANT_VERSION" ]] \
  || die "docker server version $DOCKER_SERVER_VERSION != pinned $DOCKER_WANT_VERSION"
# Packaged jvm.cfg fallback content (public default; the symlinked jvm.cfg is
# never followed — the regular fallback file below is the minimal safe equivalent).
[[ -f "$JAVA_HOME_DIR/lib/jvm.cfg-default" && ! -L "$JAVA_HOME_DIR/lib/jvm.cfg-default" ]] \
  || die "lib/jvm.cfg-default missing"
grep -qx -- '-server KNOWN' "$JAVA_HOME_DIR/lib/jvm.cfg-default" \
  || die "lib/jvm.cfg-default content is not the packaged default '-server KNOWN'"
# Public JCE policy grant texts (package defaults; NO certs/keys/trust stores).
for p in default_US_export.policy default_local.policy; do
  [[ -f "/etc/java-21-openjdk/security/policy/unlimited/$p" \
     && ! -L "/etc/java-21-openjdk/security/policy/unlimited/$p" ]] \
    || die "public JCE policy file missing: /etc/java-21-openjdk/security/policy/unlimited/$p"
done

# ------------------------------------------------------------------ fresh evidence dirs
[[ ! -e "$IMAGE_PREFIX" && ! -L "$IMAGE_PREFIX" ]] || die "$IMAGE_PREFIX already exists — refusing overwrite"
mkdir -p "$VERIF"
mkdir "$IMAGE_PREFIX" || die "could not create $IMAGE_PREFIX"
mkdir "$CTX" || die "could not create $CTX"

# ------------------------------------------------------------------ build lock (helper-owned; fd 9 READ-ONLY over the pin file)
exec 9<"$PIN_FILE"
exec 8<"$PIN_FILE"                    # read-only probe fd
flock -n 8 || die "build lock is BUSY before start — refusing"
exec 8>&-
flock -x -w "$LOCK_WAIT_S" 9 || die "could not acquire build lock within ${LOCK_WAIT_S}s"
check_pin || die "pin re-check after lock acquisition failed"

AUX_FAILED=0
mark_aux() { echo "image-build: $*" >&2; AUX_FAILED=1; }

# ------------------------------------------------------------------ pre source manifest (m4-slot allowlist + abacus root)
snapshot() {
  local out="$1" f r; local -a roots=()
  for r in core wire browser memory postgres server laws verification e2e \
           characterization tools project docs abacus; do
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
         -o -name '*.yml' -o -name '*.yaml' -o -name '*.sql' -o -name 'run' \
         -o -name 'Dockerfile' -o -name '.dockerignore' -o -name '*.sha256' \) \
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
snapshot "$IMAGE_PREFIX/manifest-pre.sha256"

START_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# ------------------------------------------------------------------ fixed bounded sbt children (private logs; never copied/echoed)
echo "image-build: sbt child 1/2 — browser/fullLinkJS (private per-build target + dedicated fresh link-dist; slug=$SLUG)"
rc=0
# Three session-scoped sets (NEVER persisted, no build-file edits, no shared
# resource moved/deleted/invalidated):
#  1. move ALL browser-only streams/caches/products into the fresh per-build
#     evidence dir so the task cache is private and identical-input reruns
#     always relink (repeatability fix; shared browser/target untouched);
#  2. redirect the optimized link into the fresh dedicated evidence output;
#  3. disable source maps — a hashed linker input; production never emits a map.
SET_CMD_TARGET="set browser / target := file(\"$IMAGE_PREFIX/browser-target\")"
SET_CMD_OUT="set browser / Compile / fullLinkJS / scalaJSLinkerOutputDirectory := file(\"$LINK_DIST\")"
SET_CMD_NOMAP="set browser / Compile / fullLinkJS / scalaJSLinkerConfig ~= (_.withSourceMap(false))"
set +e
timeout --signal=TERM --kill-after=20s "$SBT_MAX_S" sbt -batch \
  "$SET_CMD_TARGET" "$SET_CMD_OUT" "$SET_CMD_NOMAP" browser/fullLinkJS \
  >"$IMAGE_PREFIX/sbt-link.log" 2>&1
rc_link=$?
set -e
(( rc_link == 0 )) || { mark_aux "browser/fullLinkJS rc=$rc_link"; rc=1; }

if (( rc == 0 )); then
  # Dedicated fresh optimized bundle: exists, non-empty, regular nonsymlink.
  # No source map may exist (withSourceMap(false)); the shared browser/web/dist
  # is never read, written or overwritten; no clean.
  if [[ -s "$LINK_DIST/main.js" && ! -L "$LINK_DIST/main.js" ]]; then
    :
  else
    mark_aux "dedicated link output $LINK_DIST/main.js missing/empty after fullLinkJS"; rc=1
  fi
  if [[ -e "$LINK_DIST/main.js.map" ]]; then
    mark_aux "unexpected source map in the dedicated link output"; rc=1
  fi
fi

if (( rc == 0 )); then
  echo "image-build: sbt child 2/2 — export server/Runtime/fullClasspath"
  set +e
  timeout --signal=TERM --kill-after=20s "$SBT_MAX_S" sbt -batch \
    'export server/Runtime/fullClasspath' \
    >"$IMAGE_PREFIX/classpath.raw" 2>&1
  rc_cp=$?
  set -e
  (( rc_cp == 0 )) || { mark_aux "export fullClasspath rc=$rc_cp"; rc=1; }
fi

# Strict classpath extraction: exactly ONE line of absolute-path entries; every
# token must be an existing regular file or directory. Anything else fails closed.
parse_classpath() {
  local line n=0 tok ok t
  local -a toks=()
  CP_LINE=""
  while IFS= read -r line; do
    [[ "$line" == /* ]] || continue
    IFS=':' read -ra toks <<<"$line"
    ok=1
    for t in "${toks[@]}"; do [[ -e "$t" ]] || { ok=0; break; }; done
    if (( ok == 1 )); then
      (( n += 1 )); CP_LINE="$line"
    fi
  done < "$IMAGE_PREFIX/classpath.raw"
  (( n == 1 )) || return 1
}
if (( rc == 0 )) && ! parse_classpath; then
  mark_aux "cannot extract exactly one valid fullClasspath line from classpath.raw"; rc=1
fi

# ------------------------------------------------------------------ context assembly (ONE python3 -B stdlib process)
if (( rc == 0 )); then
  echo "image-build: assembling positive-only context (pinned inputs + deterministic project jars)"
  set +e
  DF_E_CTX="$CTX" DF_E_EVID="$IMAGE_PREFIX" DF_E_ROOT="$ROOT" \
  DF_E_CP="$CP_LINE" DF_E_SCALA_V="$SCALA_V" DF_E_HOME="$HOME" \
  python3 -B - <<'PY'
import hashlib, json, os, re, shutil, sys, zipfile

ctx    = os.environ["DF_E_CTX"]
evid   = os.environ["DF_E_EVID"]
root   = os.environ["DF_E_ROOT"]
home   = os.environ["DF_E_HOME"]
cp     = os.environ["DF_E_CP"]
scalav = os.environ["DF_E_SCALA_V"]

errors = []
inputs = {}   # dest-relpath -> (sha256, note)

def fail(msg):
    errors.append(msg)

def sha_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

def reg_regular(path):
    """True iff path is an existing REGULAR nonsymlink file."""
    return os.path.isfile(path) and not os.path.islink(path)

def put(src, dest_rel, mode=0o600, note=None):
    """Copy src (verified regular nonsymlink) into ctx at dest_rel with an
    explicit host-private mode; record its digest. Never chmod shared files."""
    if not reg_regular(src):
        fail("not a regular nonsymlink file: %s" % src); return
    dest = os.path.join(ctx, dest_rel)
    os.makedirs(os.path.dirname(dest), exist_ok=True, mode=0o700)
    shutil.copyfile(src, dest)
    os.chmod(dest, mode)
    inputs[dest_rel] = (sha_file(src), note or src)

# ---- 1. pinned inputs manifest: verify EVERY pin BEFORE anything is used ----
pins = {}
with open(os.path.join(root, "abacus/image/inputs-pinned.sha256")) as fh:
    for line in fh:
        line = line.rstrip("\n")
        if not line.strip():
            continue
        sha, _, path = line.partition("  ")
        pins[path] = sha
if not pins:
    fail("pinned inputs manifest is empty")
for path, sha in sorted(pins.items()):
    if not reg_regular(path):
        fail("pinned input missing or not regular/nonsymlink: %s" % path); continue
    got = sha_file(path)
    if got != sha:
        fail("PINNED INPUT DRIFT: %s (expected %s got %s)" % (path, sha, got))
if errors:
    print("assembly errors (pinned inputs):", file=sys.stderr)
    for e in errors:
        print("  " + e, file=sys.stderr)
    sys.exit(1)

J   = "/usr/lib/jvm/java-21-openjdk-amd64"
G   = "/lib/x86_64-linux-gnu"
MIG_SRC = root + "/postgres/src/main/resources/migrations"

# ---- 2. JRE narrow allowlist (bin/java executable; everything else private) --
put(J + "/bin/java",                 "opt/java/bin/java", 0o700)
put(J + "/lib/server/libjvm.so",     "opt/java/lib/server/libjvm.so")
for l in ("libjli.so", "libjimage.so", "libzip.so", "libverify.so",
          "libjava.so", "libnet.so", "libnio.so", "libextnet.so",
          "libmanagement.so", "libmanagement_agent.so", "libmanagement_ext.so"):
    put(J + "/lib/" + l, "opt/java/lib/" + l)
put(J + "/lib/modules",              "opt/java/lib/modules")
put(J + "/lib/tzdb.dat",             "opt/java/lib/tzdb.dat")
# lib/jvm.cfg: the symlinked package default is NEVER followed; the packaged
# REGULAR fallback (verified content '-server KNOWN' by the shell preflight) is
# the minimal safe equivalent.
put(J + "/lib/jvm.cfg-default",      "opt/java/lib/jvm.cfg")
# conf/security/java.security + the PUBLIC JCE policy grant texts: pinned
# package defaults (resolved /etc paths). NO policy jars exist to copy; NO
# certs/keys/trust stores anywhere on any list.
put("/etc/java-21-openjdk/security/java.security",
    "opt/java/conf/security/java.security")
for p in ("default_US_export.policy", "default_local.policy"):
    put("/etc/java-21-openjdk/security/policy/unlimited/" + p,
        "opt/java/conf/security/policy/unlimited/" + p)

# ---- 3. glibc/libstdc++/zlib runtime (ldd closure; ld-linux resolved once) ---
for name in ("libc.so.6", "libm.so.6", "libgcc_s.so.1",
             "libstdc++.so.6.0.30", "libz.so.1.2.11"):
    put(G + "/" + name, "lib/x86_64-linux-gnu/" +
        (name.replace(".so.6.0.30", ".so.6").replace(".so.1.2.11", ".so.1")))
# The /lib64 symlink is NEVER followed here: the pinned resolved regular file
# is copied to the interpreter path directly (executable bit 0700).
put(G + "/ld-linux-x86-64.so.2", "lib64/ld-linux-x86-64.so.2", mode=0o700)

# ---- 4. license notices (public packaged copyright files; regular) ----------
for pkg in ("openjdk-21-jre-headless", "libc6", "libstdc++6", "zlib1g"):
    put("/usr/share/doc/%s/copyright" % pkg, "legal/%s.copyright" % pkg)

# ---- 5. web bundle: minimal index/style + optimized module + prod shim ------
# index.html is the IMAGE-ONLY production entry (explicit private same-origin
# /dark-forest/* URLs — the Vite dev shell's relative ./ URLs break on the
# authenticated bare /dark-forest route); browser/web/index.html is NEVER read.
put(root + "/abacus/image/web/index.html", "app/web/index.html")
put(root + "/browser/web/style.css",    "app/web/style.css")
put(root + "/abacus/image/web/main.js", "app/web/main.js")
# Optimized bundle: the DEDICATED fresh link-dist output; strip the trailing
# sourceMappingURL comment (no source maps in the image; the map is never
# copied). The shared browser/web/dist is never read or written.
src_bundle = os.path.join(evid, "link-dist/main.js")
if not reg_regular(src_bundle):
    fail("dedicated link output missing: %s" % src_bundle)
else:
    pre = sha_file(src_bundle)
    with open(src_bundle, "r", encoding="utf-8") as fh:
        lines = fh.readlines()
    kept = [l for l in lines if not l.startswith("//# sourceMappingURL=")]
    body = "".join(kept)
    if "sourceMappingURL" in body or "import.meta" in body:
        fail("link-dist/main.js still contains sourceMappingURL/import.meta after strip")
    dest = os.path.join(ctx, "app/web/dist/main.js")
    os.makedirs(os.path.dirname(dest), exist_ok=True, mode=0o700)
    with open(dest, "w", encoding="utf-8") as fh:
        fh.write(body)
    os.chmod(dest, 0o600)
    inputs["app/web/dist/main.js"] = (sha_file(dest), src_bundle + " (stripped)")
    inputs["link-dist/main.js.pre-strip"] = (pre, src_bundle + " (original)")

# ---- 6. deterministic project jars from the EXACT Runtime classes roots -----
MIGRATIONS = [
    "migrations/V1__initial.sql",
    "migrations/V2__reads.sql",
    "migrations/V3__projection_and_commit_head.sql",
    "migrations/V4__grave_trust.sql",
    "migrations/V5__conversation_visibility_trust.sql",
    "migrations/V6__routing_stamp.sql",
    "migrations/V7__creation.sql",
    "migrations/V8__ingest.sql",
    "migrations/V9__management.sql",
]
PROJECT_JARS = [
    ("server",   root + "/server/target/scala-%s/classes"    % scalav, "df-server.jar"),
    ("postgres", root + "/postgres/target/scala-%s/classes"  % scalav, "df-postgres.jar"),
    ("core",     root + "/core/jvm/target/scala-%s/classes"  % scalav, "df-core.jar"),
    ("wire",     root + "/wire/jvm/target/scala-%s/classes"  % scalav, "df-wire.jar"),
]
project_roots = {p: (mod, jar) for mod, p, jar in PROJECT_JARS}

# The classpath's directory entries must EQUAL the four exact project roots —
# no more, no less; every classes dir must be a real (nonsymlink) directory.
cp_dirs = sorted(t for t in cp.split(":") if os.path.isdir(t))
if cp_dirs != sorted(project_roots):
    fail("classpath directory set %r != exact project roots %r"
         % (cp_dirs, sorted(project_roots)))
for p in sorted(project_roots):
    if os.path.islink(p):
        fail("symlinked classes dir rejected: %s" % p)

tasty_skipped = 0
jar_reports = []
for mod, classes_dir, jar_name in PROJECT_JARS:
    if not os.path.isdir(classes_dir):
        fail("missing project classes dir: %s" % classes_dir); continue
    members = []          # (arcname, abspath)
    for dirpath, dirnames, filenames in os.walk(classes_dir, followlinks=False):
        dirnames.sort()
        for name in sorted(filenames):
            full = os.path.join(dirpath, name)
            if os.path.islink(full):
                fail("symlink in classes dir: %s" % full); continue
            rel = os.path.relpath(full, classes_dir)
            if name.endswith(".tasty"):
                tasty_skipped += 1        # expected compiler metadata: EXCLUDED, not a failure
                continue
            if name.endswith(".class"):
                members.append((rel, full)); continue
            if mod == "postgres" and rel in MIGRATIONS:
                # Migration bytes pinned against the SOURCE files: the classes-dir
                # copy must digest-match the pinned source (manifest section 1).
                src = MIG_SRC + "/" + os.path.basename(rel)
                if pins.get(src) != sha_file(full):
                    fail("migration bytes differ from pinned source: %s" % full)
                members.append((rel, full)); continue
            fail("disallowed file in classes dir: %s" % full)
    if not members:
        fail("empty project jar input: %s" % classes_dir); continue
    seen = set()
    for rel, _ in members:
        if rel in seen:
            fail("duplicate arcname in %s: %s" % (jar_name, rel))
        seen.add(rel)
    # postgres must carry EXACTLY the nine known migrations.
    if mod == "postgres":
        got = sorted(r for r, _ in members if r.startswith("migrations/"))
        if got != sorted(MIGRATIONS):
            fail("postgres migrations set mismatch: %r" % got)
    # server must carry the fixed private entry point (D3 landed).
    if mod == "server" and "darkforest/server/PrivateMain.class" not in seen:
        fail("server classes lack darkforest/server/PrivateMain.class — "
             "private runtime not landed; refusing to build an image whose "
             "ENTRYPOINT could not start")
    # Deterministic zip: sorted names, fixed 1980-01-01 timestamp, mode 0644,
    # ZIP_STORED (no compressor-version variance). Rebuilt fresh every run.
    dest = os.path.join(ctx, "app/jars", jar_name)
    os.makedirs(os.path.dirname(dest), exist_ok=True, mode=0o700)
    with zipfile.ZipFile(dest, "w", compression=zipfile.ZIP_STORED) as zf:
        for rel, full in sorted(members):
            zi = zipfile.ZipInfo(rel, date_time=(1980, 1, 1, 0, 0, 0))
            zi.external_attr = 0o100644 << 16
            zi.compress_type = zipfile.ZIP_STORED
            with open(full, "rb") as fh:
                zf.writestr(zi, fh.read())
    os.chmod(dest, 0o600)
    jar_reports.append({"name": jar_name, "module": mod,
                        "sha256": sha_file(dest), "entries": len(members)})
    inputs["app/jars/" + jar_name] = (sha_file(dest), classes_dir + " (rebuilt)")

# ---- 7. dependency jars: strict cache-path allowlist; EVERY jar pinned -------
COURSIER_PREFIX = home + "/.cache/coursier/v1/https/repo1.maven.org/maven2/"
IVY_PREFIXES = (home + "/.ivy2/cache/", home + "/.ivy2/local/")
if not os.path.isdir(COURSIER_PREFIX):
    fail("coursier public cache prefix missing: %s" % COURSIER_PREFIX)
dep_count = 0
dep_unpinned = 0
seen_base = {r["name"] for r in jar_reports}
for entry in cp.split(":"):
    if os.path.isdir(entry):
        continue   # directory entries were validated (exact set) in section 6
    if not reg_regular(entry):
        fail("unknown classpath entry (missing or symlink): %s" % entry); continue
    ok_path = (entry.startswith(COURSIER_PREFIX) or entry.startswith(IVY_PREFIXES)) \
              and entry.endswith(".jar")
    if not ok_path:
        fail("classpath jar outside the allowlisted caches: %s" % entry); continue
    if entry not in pins:
        dep_unpinned += 1
        fail("runtime dependency jar NOT pinned in inputs-pinned.sha256: %s" % entry)
        continue
    base = os.path.basename(entry)
    short = sha_file(entry)[:12]
    dest_name = short + "_" + base
    if dest_name in seen_base:
        fail("jar basename collision in /app/jars: %s" % dest_name); continue
    seen_base.add(dest_name)
    put(entry, "app/jars/" + dest_name, note=entry)
    dep_count += 1
if dep_count == 0:
    fail("no dependency jars collected from the classpath")

# ---- 8. manifests -----------------------------------------------------------
if errors:
    print("assembly errors:", file=sys.stderr)
    for e in errors:
        print("  " + e, file=sys.stderr)
    sys.exit(1)

with open(os.path.join(evid, "inputs.sha256"), "w") as fh:
    fh.write("# darkforest m5 image context inputs — dest-relative digest + source\n")
    for rel in sorted(inputs):
        sha, note = inputs[rel]
        fh.write("%s  %s\n#   source: %s\n" % (sha, rel, note))

assembly = {
    "project_jars": jar_reports,
    "dependency_jar_count": dep_count,
    "dependency_jars_all_pinned": dep_unpinned == 0,
    "tasty_files_excluded": tasty_skipped,
    "context_file_count": len(inputs),
    "link_output": "link-dist (dedicated fresh fullLinkJS output; shared browser/web/dist untouched)",
    "host_modes": "0600 (bin/java, ld-linux 0700); image ownership 10001:10001 via COPY --chown",
}
with open(os.path.join(evid, "assembly.json"), "w") as fh:
    json.dump(assembly, fh, indent=2)
    fh.write("\n")
print("assembly OK: %d project jars, %d dependency jars (all pinned), "
      "%d context files, %d .tasty excluded"
      % (len(jar_reports), dep_count, len(inputs), tasty_skipped))
PY
rc_asm=$?
  set -e
  (( rc_asm == 0 )) || { mark_aux "context assembly failed (rc=$rc_asm)"; rc=1; }

  # Production shim static syntax check with the PINNED node (never executed).
  if [[ -f "$CTX/app/web/main.js" ]]; then
    mkdir -p "$IMAGE_PREFIX/check"
    cp -- "$CTX/app/web/main.js" "$IMAGE_PREFIX/check/shim.mjs"
    if ! "$NODE_HOME/bin/node" --check "$IMAGE_PREFIX/check/shim.mjs" \
         >"$IMAGE_PREFIX/check/shim-check.log" 2>&1; then
      mark_aux "node --check failed for the production shim"; rc=1
    fi
  fi
fi

# ------------------------------------------------------------------ build scripts + deny-all dockerignore into the context
if (( rc == 0 )); then
  for pair in "$ROOT/abacus/image/Dockerfile:$CTX/Dockerfile" \
              "$ROOT/abacus/image/dockerignore:$CTX/.dockerignore"; do
    src="${pair%%:*}"; dest="${pair#*:}"
    if [[ -f "$src" && ! -L "$src" ]]; then
      cp -- "$src" "$dest"; chmod 600 "$dest"
    else
      mark_aux "missing builder file: $src"; rc=1
    fi
  done
fi

# ------------------------------------------------------------------ docker build (offline, bounded, default builder, --iidfile, NO mutable tag)
BUILD_RC=""
IMAGE_ID=""
if (( rc == 0 )); then
  echo "image-build: docker build --builder default --network=none --pull=false --iidfile (slug=$SLUG)"
  set +e
  timeout --signal=TERM --kill-after=20s "$DOCKER_MAX_S" docker build \
    --builder default --network=none --pull=false --progress=plain \
    --iidfile "$IMAGE_PREFIX/image.id" \
    --file "$CTX/Dockerfile" "$CTX" \
    >"$IMAGE_PREFIX/build.log" 2>&1
  BUILD_RC=$?
  set -e
  if (( BUILD_RC != 0 )); then
    mark_aux "docker build rc=$BUILD_RC (private log kept at build.log; never echoed)"; rc=1
  else
    # The image id comes from the IIDFILE — NEVER from parsing the private log.
    IMAGE_ID="$(head -c 128 "$IMAGE_PREFIX/image.id" 2>/dev/null | tr -d '[:space:]' || true)"
    if [[ ! "$IMAGE_ID" =~ ^sha256:[0-9a-f]{64}$ ]]; then
      mark_aux "iidfile does not contain a single sha256:<64hex> image id"; rc=1; IMAGE_ID=""
    else
      INSPECTED_ID="$(docker image inspect --format '{{.Id}}' "$IMAGE_ID" 2>/dev/null)" || INSPECTED_ID=""
      [[ "$INSPECTED_ID" == "$IMAGE_ID" ]] \
        || { mark_aux "docker image inspect did not confirm $IMAGE_ID"; rc=1; }
    fi
  fi
fi

# ------------------------------------------------------------------ postlude (ALWAYS runs)
snapshot "$IMAGE_PREFIX/manifest-post.sha256"
if ! cmp -s "$IMAGE_PREFIX/manifest-pre.sha256" "$IMAGE_PREFIX/manifest-post.sha256"; then
  echo "image-build: SOURCE DRIFT DETECTED between pre/post manifests (bounded diff):" >&2
  { diff "$IMAGE_PREFIX/manifest-pre.sha256" "$IMAGE_PREFIX/manifest-post.sha256" | head -20 >&2; } || true
  AUX_FAILED=1
fi

POSTLUDE_OK=1
check_pin         || { echo "image-build: POST pin check FAILED" >&2; POSTLUDE_OK=0; }
check_no_tracking || { echo "image-build: POST tracking check FAILED" >&2; POSTLUDE_OK=0; }
check_pg_idle     || { echo "image-build: POST pg-status check FAILED" >&2; POSTLUDE_OK=0; }
flock -u 9 2>/dev/null || { echo "image-build: lock release failed" >&2; POSTLUDE_OK=0; }
exec 8<"$PIN_FILE"
if flock -n 8; then
  echo "image-build: build lock confirmed FREE after release"
else
  echo "image-build: build lock NOT free after release — FAILING closed" >&2
  POSTLUDE_OK=0
fi
exec 8>&-

END_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# ------------------------------------------------------------------ meta.txt (always) + image.json (ONLY on full success)
{
  echo "slug=$SLUG start=$START_UTC end=$END_UTC"
  echo "build_rc=${BUILD_RC:-not-run} aux_failed=$AUX_FAILED postlude_ok=$POSTLUDE_OK"
  echo "image_id=${IMAGE_ID:-none}"
  echo "evidence=$IMAGE_PREFIX"
} > "$IMAGE_PREFIX/meta.txt"

ALL_OK=1
(( rc == 0 && AUX_FAILED == 0 && POSTLUDE_OK == 1 )) || ALL_OK=0
if (( ALL_OK == 1 )) && [[ -f "$IMAGE_PREFIX/assembly.json" ]]; then
  DF_E_IMAGE_ID="$IMAGE_ID" DF_E_SLUG="$SLUG" DF_E_START="$START_UTC" DF_E_END="$END_UTC" \
  DF_E_DOCKER_VER="$DOCKER_SERVER_VERSION" DF_E_PREFIX="$IMAGE_PREFIX" \
  python3 -B - <<'PY'
import json, os
evid = os.environ["DF_E_PREFIX"]
with open(os.path.join(evid, "assembly.json")) as fh:
    assembly = json.load(fh)
doc = {
  "schema": "darkforest-m5-image/3",
  "status": "SUCCESS — produced by abacus/image/build.sh (landed, worker E)",
  "slug": os.environ["DF_E_SLUG"],
  "image_id": os.environ["DF_E_IMAGE_ID"],
  "iidfile": "image.id",
  "tagged": False,
  "built_utc_start": os.environ["DF_E_START"],
  "built_utc_end": os.environ["DF_E_END"],
  "entry": "darkforest.server.PrivateMain",
  "entry_class_verified_in_server_jar": True,
  "asset_root_in_image": "/app/web",
  "listen_in_image": "0.0.0.0:8080",
  "user": "10001:10001",
  "file_ownership": "every image file owned 10001:10001 (COPY --chown); host context modes 0600 (bin/java, ld-linux 0700)",
  "jvm_bounds": {"xmx": "1536m", "active_processor_count": 2, "use_perf_data": False},
  "compose_bounds_expected_by_j": {"cpus": "2.0", "memory": "2048m", "pids": 512, "tmpfs": "/tmp 64m"},
  "toolchain": {
    "java_home": "/usr/lib/jvm/java-21-openjdk-amd64",
    "java_version": "21.0.13.1",
    "node_home": "~/.nvm/versions/node/v24.22.3",
    "node_version": "v24.22.3",
    "sbt_launcher": "sdkman current (1.13.0, readlink-verified)",
    "sbt_project_pin": "project/build.properties sbt.version=1.10.7 (inode 2936910 sha256 5c151cfd...)",
    "sbt_offline": True,
    "scala_classes_dir": "scala-3.3.6",
    "docker_server_version": os.environ["DF_E_DOCKER_VER"],
    "docker_context": "default (unix socket; DOCKER_HOST/DOCKER_CONTEXT/BUILDX_BUILDER/BUILDKIT_HOST unset; DOCKER_BUILDKIT default; --builder default)"
  },
  "project_jars": assembly.get("project_jars", []),
  "dependency_jar_count": assembly.get("dependency_jar_count"),
  "dependency_jars_all_pinned": assembly.get("dependency_jars_all_pinned"),
  "tasty_files_excluded": assembly.get("tasty_files_excluded"),
  "link_output": assembly.get("link_output"),
  "inputs_manifest": "inputs.sha256",
  "pinned_inputs_manifest": "abacus/image/inputs-pinned.sha256 (verified BEFORE copying; drift fails closed; includes every runtime dep jar + migration source bytes)",
  "notes": [
    "image_id is the ONLY image identity (immutable sha256); NO mutable tag exists.",
    "compose/runtime limits, tmpfs /tmp, read-only rootfs, health probes and secrets mounts are J's assignment.",
    "no shell/curl/HEALTHCHECK in image; probes are external (GET /dark-forest/live, /dark-forest/ready).",
    "public JCE policy grant texts included (package defaults); NO certs/keys/trust stores/cacerts ever; pgjdbc SCRAM-SHA-256 uses built-in SunJCE.",
    "project jars are deterministic (ZIP_STORED, sorted, 1980-01-01 timestamps) and rebuilt fresh from the exact Runtime classes roots every run.",
    "image.json is issued ONLY when sbt rc, assembly, docker build, source-manifest drift and the full postlude all passed."
  ]
}
out = os.path.join(evid, "image.json")
with open(out, "w") as fh:
    json.dump(doc, fh, indent=2)
    fh.write("\n")
PY
  img_rc=$?
  (( img_rc == 0 )) || { echo "image-build: image.json write failed" >&2; AUX_FAILED=1; }
fi
# NOTE: on ANY failure there is deliberately NO image.json — meta.txt carries
# the failure record; failures are preserved, never replaced.

final_rc=$rc
if (( final_rc == 0 )) && (( AUX_FAILED == 1 || POSTLUDE_OK == 0 )); then
  final_rc=1
fi
echo "image-build: complete (slug=$SLUG image_id=${IMAGE_ID:-none} final rc=$final_rc); evidence: $IMAGE_PREFIX"
exit "$final_rc"
