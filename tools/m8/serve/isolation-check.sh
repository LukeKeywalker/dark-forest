#!/usr/bin/env bash
# tools/m8/serve/isolation-check.sh — M8 lane D STATIC deployment-isolation preflight.
#
# M8 [M8-LIVE-READ-ONLY-FOREST] lane D helper. READ-ONLY, STATIC, FAIL-CLOSED:
#   * verifies the M8 read-only live-mode contract against the LANDED sources and the
#     private compose TEMPLATE only — no service, container, network, PostgreSQL or
#     running system is touched; no secret file is read; no value from any checked
#     file is ever echoed (only fixed invariant labels may appear in output);
#   * ANY missing invariant FAILS the whole check (exit 1) — there are no warnings
#     and no partial pass;
#   * this script NEVER runs `docker`, `sbt`, `psql` or anything else; the coordinator
#     owns every build/verification gate.
#
# USAGE
#   bash tools/m8/serve/isolation-check.sh
#
# CHECKED INVARIANTS (fixed substrings; a missing one is a failure):
#   A. PrivateMain.scala (serving/runtime/config startup, lane-D owned):
#      A1  the explicit `readonly` mode exists (M8 true read-only live mode);
#      A2  the readonly fence keeps the EXACT shadow write semantics: submit refuses
#          under `Shadow | Readonly`;
#      A3  readonly mirror ingest delegates ONLY through the mounted hook: accept
#          covers `Serve | Readonly`;
#      A4  fixed container constants unchanged (JDBC URL, role, secret paths, bind
#          host, port, forest id);
#      A5  the private env surface is EXACTLY {DF_PRIVATE_MODE, DF_PRIVATE_ORIGIN,
#          DF_PRIVATE_WORKSPACE, DF_PRIVATE_CANVAS_ORIGIN} (the last two readonly-only);
#      A6  shadow/serve bootstrap through PgIntegration.bootstrapPrivate (real
#          migrations, NO seed) and the private entry point never references a seed step;
#      A7  the readonly mode wires the M8 MIRROR store (PgStore.createForMirror, C
#          contract — positional args; NO seed);
#      A8  allResources is the SINGLE `private[server]` wiring entry point (no test
#          bypass, no second wiring path);
#      A9  the readonly-only keys are refused outside readonly (closed refusal);
#      A10 the readonly ForestReads wrapper exists (NO M1 flat snapshot disclosure).
#   A*. ServerApp.scala (HTTP/routes, lane-D owned):
#      A11 the readonly index injection surface exists (plain escaped marker string +
#          data-readonly / data-canvas-origin attributes + absolute /dark-forest/ asset
#          paths — the D2 triple-quote literal-backslash bug class is gone);
#      A12 the revocation-guarded send composition exists (single sticky cut gate);
#      A13 the private READONLY WS upgrade wires the revocation revalidation callback;
#      A14 the readonly fence refuses the legacy flat lookup/history paths;
#      A15 the workspace path grammar uses the String.split(String, Int) overload;
#      A16 the readonly mirror gateway SQL variant exists (atomic EXISTS membership check);
#      A17 readonly wires the mirror-bound resolver (shadow/serve keep the frozen one);
#      A18 the incorrect "no token => 503" ingest comment is gone (missing bearer => 401;
#          hook unavailable AFTER authentication => 503).
#   B. abacus/stack/compose.yaml (private compose TEMPLATE):
#      B1  loopback-only host publishing (no wildcard/IPv6-any published port);
#      B2  both services: read_only root filesystem, cap_drop ALL,
#          no-new-privileges, pull_policy never;
#      B3  digest-pinned images (postgres@sha256:...; app image via the immutable
#          DF_APP_IMAGE_ID variable with a fail-closed refusal when unset);
#      B4  the app env surface carries ONLY the permitted PrivateConfig keys (the
#          two always-present keys required; the readonly-only pair allowed);
#      B5  secrets are FILE references only (no inline secret values).

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
PRIVATE_MAIN="$REPO_ROOT/server/src/main/scala/darkforest/server/PrivateMain.scala"
SERVER_APP="$REPO_ROOT/server/src/main/scala/darkforest/server/ServerApp.scala"
COMPOSE="$REPO_ROOT/abacus/stack/compose.yaml"

failures=0

fail() {
  echo "[m8-serve isolation-check] FAIL: $1"
  failures=$((failures + 1))
}

ok() {
  echo "[m8-serve isolation-check] ok: $1"
}

require_file() {
  if [ ! -f "$1" ]; then
    fail "required source file is missing (fixed path only: $1)"
    return 1
  fi
  # Regular file, never a symlink (the same NOFOLLOW discipline as the secret mounts).
  if [ -L "$1" ]; then
    fail "required source file is a symlink (never accepted): $1"
    return 1
  fi
  return 0
}

# check_present FILE LABEL FIXED_SUBSTRING
check_present() {
  if grep -qF -- "$3" "$1"; then ok "$2"; else fail "$2"; fi
}

# check_absent FILE LABEL FIXED_SUBSTRING
check_absent() {
  if grep -qF -- "$3" "$1"; then fail "$2"; else ok "$2"; fi
}

# check_count FILE LABEL MIN_COUNT FIXED_SUBSTRING
check_count() {
  local n
  n="$(grep -cF -- "$4" "$1" || true)"
  if [ "$n" -ge "$3" ]; then ok "$2"; else fail "$2"; fi
}

require_file "$PRIVATE_MAIN" || exit 1
require_file "$SERVER_APP" || exit 1
require_file "$COMPOSE" || exit 1

# ---------------------------------------------------------------- A. PrivateMain.scala

check_present "$PRIVATE_MAIN" \
  "A1 readonly mode exists (M8 true read-only live mode)" \
  "case Readonly"

check_present "$PRIVATE_MAIN" \
  "A2 readonly keeps the shadow write semantics (submit refuses under Shadow | Readonly)" \
  "case PrivateMode.Shadow | PrivateMode.Readonly =>"

check_present "$PRIVATE_MAIN" \
  "A3 readonly mirror ingest delegates only through the mounted hook (Serve | Readonly)" \
  "case PrivateMode.Serve | PrivateMode.Readonly =>"

check_present "$PRIVATE_MAIN" \
  "A4a fixed JDBC URL constant" \
  'val PgUrl: String = "jdbc:postgresql://db:5432/darkforest"'
check_present "$PRIVATE_MAIN" \
  "A4b fixed non-superuser DB role constant" \
  'val PgUser: String = "darkforest_app"'
check_present "$PRIVATE_MAIN" \
  "A4c fixed app-password secret path constant" \
  'val PgPasswordPath: String = "/run/secrets/pg_app_password"'
check_present "$PRIVATE_MAIN" \
  "A4d fixed ingest-token secret path constant" \
  'val IngestTokenPath: String = "/run/secrets/ingest_token"'
check_present "$PRIVATE_MAIN" \
  "A4e fixed container-internal bind host constant" \
  'val BindHost: String = "0.0.0.0"'
check_present "$PRIVATE_MAIN" \
  "A4f fixed container-internal port constant" \
  'val Port: Int = 8080'
check_present "$PRIVATE_MAIN" \
  "A4g fixed forest id constant" \
  'val ForestIdValue: String = "main"'

check_present "$PRIVATE_MAIN" \
  "A5a the private env surface includes DF_PRIVATE_MODE + DF_PRIVATE_ORIGIN" \
  'Set("DF_PRIVATE_MODE", "DF_PRIVATE_ORIGIN",'
check_present "$PRIVATE_MAIN" \
  "A5b the private env surface includes the readonly-only pair" \
  '"DF_PRIVATE_WORKSPACE", "DF_PRIVATE_CANVAS_ORIGIN")'

check_present "$PRIVATE_MAIN" \
  "A6a bootstrap uses the real-migrations NO-seed factory" \
  "PgIntegration.bootstrapPrivate"
check_absent "$PRIVATE_MAIN" \
  "A6b the private entry point never calls a seed step" \
  ".seed("

check_present "$PRIVATE_MAIN" \
  "A7 the readonly mode wires the M8 MIRROR store (PgStore.createForMirror, NO seed)" \
  "PgStore.createForMirror"

check_present "$PRIVATE_MAIN" \
  "A8 allResources is the single private[server] wiring entry point (no test bypass)" \
  "private[server] def allResources"

check_present "$PRIVATE_MAIN" \
  "A9 the readonly-only keys are refused outside readonly (closed refusal)" \
  "DF_PRIVATE_WORKSPACE and DF_PRIVATE_CANVAS_ORIGIN are accepted ONLY in"

check_present "$PRIVATE_MAIN" \
  "A10 the readonly ForestReads wrapper exists (NO M1 flat snapshot disclosure)" \
  "class PrivateReadonlyReads"


# ---------------------------------------------------------------- A2. ServerApp.scala

check_present "$SERVER_APP" \
  "A11a the readonly index injection surface exists" \
  "object PrivateReadonlyIndex"
check_present "$SERVER_APP" \
  "A11b the mount marker is a PLAIN escaped string (the D2 triple-quote literal-backslash bug class)" \
  '<div id=\"dark-forest-root\"'
check_present "$SERVER_APP" \
  "A11c data-readonly + data-canvas-origin attributes are injected (plain escaped strings)" \
  'data-readonly=\"true\" data-canvas-origin=\"'
check_present "$SERVER_APP" \
  "A11d relative asset references are rewritten to absolute /dark-forest/ paths" \
  'val MountPrefix = "/dark-forest/"'
check_present "$SERVER_APP" \
  "A12 the revocation-guarded send composition exists (single sticky cut gate)" \
  "private def revocationGuardedSend"
check_present "$SERVER_APP" \
  "A13 the private READONLY WS upgrade wires the revocation revalidation callback" \
  "Some(revalidate))"

check_present "$PRIVATE_MAIN" \
  "A14 the readonly fence refuses the legacy flat lookup/history paths" \
  "case PrivateMode.Readonly => None"

check_present "$PRIVATE_MAIN" \
  "A15 the workspace path grammar uses split(String, Int)" \
  'split("/", -1)'

check_present "$PRIVATE_MAIN" \
  "A16 the readonly mirror gateway SQL variant exists (atomic EXISTS membership check)" \
  "SelectActiveMirrorSql"

check_present "$PRIVATE_MAIN" \
  "A17 readonly wires the mirror-bound resolver (shadow/serve keep the frozen one)" \
  "mirrorChecks = true"

check_absent "$PRIVATE_MAIN" \
  "A18 the incorrect no-token-503 ingest comment is gone" \
  "the hook is absent => retryable 503"

# ---------------------------------------------------------------- B. compose template

# B1 loopback-only host publishing: EVERY published port line in the template must
#    start with the 127.0.0.1 prefix; a wildcard/any/IPv6-any published port fails.
published="$(grep -E '^[[:space:]]+- "[^"]*:[0-9]' "$COMPOSE" || true)"
if [ -z "$published" ]; then
  fail "B1 no published port lines found in the compose template"
else
  while IFS= read -r line; do
    if printf '%s' "$line" | grep -qF '"127.0.0.1:'; then
      ok "B1 loopback-only published port (host side is 127.0.0.1)"
    else
      fail "B1 a published port is NOT loopback-only (host publishing must be 127.0.0.1 only)"
    fi
  done <<< "$published"
fi

check_count "$COMPOSE" "B2a read-only root filesystem (both services)" 2 "read_only: true"
check_count "$COMPOSE" "B2b capability drop ALL (both services)" 2 "cap_drop: [ALL]"
check_count "$COMPOSE" "B2c no-new-privileges (both services)" 2 "no-new-privileges:true"
check_count "$COMPOSE" "B2d pull_policy never (both services)" 2 "pull_policy: never"

check_present "$COMPOSE" \
  "B3a digest-pinned PostgreSQL image" \
  "image: postgres@sha256:"
check_present "$COMPOSE" \
  "B3b app image is the immutable DF_APP_IMAGE_ID with a fail-closed unset refusal" \
  'image: ${DF_APP_IMAGE_ID:?set DF_APP_IMAGE_ID'

check_present "$COMPOSE" \
  "B4a app env: DF_PRIVATE_MODE with the fail-closed shadow default" \
  'DF_PRIVATE_MODE: ${DF_PRIVATE_MODE:-shadow}'
check_present "$COMPOSE" \
  "B4b app env: DF_PRIVATE_ORIGIN (the exact private HTTPS authority)" \
  'DF_PRIVATE_ORIGIN:'
# The template's app environment block must carry ONLY the permitted PrivateConfig keys
# (the runtime refuses startup on any other inherited control — keep the template closed;
# the readonly-only pair is permitted for a readonly deployment).
df_env_keys="$(grep -E '^[[:space:]]+-? *DF_[A-Z_]+:' "$COMPOSE" | sed -E 's/^[[:space:]]*-? *([A-Z_]+):.*/\1/' | sort -u || true)"
env_ok=1
for key in DF_PRIVATE_MODE DF_PRIVATE_ORIGIN; do
  if ! printf '%s\n' "$df_env_keys" | grep -qxF "$key"; then
    env_ok=0
  fi
done
while IFS= read -r key; do
  case "$key" in
    DF_PRIVATE_MODE|DF_PRIVATE_ORIGIN|DF_PRIVATE_WORKSPACE|DF_PRIVATE_CANVAS_ORIGIN) ;;
    *) env_ok=0 ;;
  esac
done <<< "$df_env_keys"
if [ "$env_ok" -eq 1 ]; then
  ok "B4c the compose app env surface carries only the permitted PrivateConfig keys"
else
  fail "B4c the compose app env surface is missing a required key or carries an unpermitted key"
fi

check_present "$COMPOSE" \
  "B5a secrets are file references (app password)" \
  "pg_app_password:"
check_absent "$COMPOSE" \
  "B5b no inline secret value marker in the template" \
  "POSTGRES_PASSWORD:"

echo "[m8-serve isolation-check] summary: $failures failure(s)"
if [ "$failures" -gt 0 ]; then
  exit 1
fi
exit 0