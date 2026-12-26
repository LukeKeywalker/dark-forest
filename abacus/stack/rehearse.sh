#!/usr/bin/env bash
# DarkForest M5 — isolated private-stack rehearsal (TEMPLATE) — J8 corrections LANDED; J10 MEASURED (E6 130/130)
#
# STATUS: LANDED at abacus/stack/rehearse.sh (J8 corrections; drafts preserved
# untouched at target/verification/m5-J{,7,8}-draft*/ — SHAs in their
# MANIFESTs). BUILD-AGNOSTIC
# CONTRACT: this executable NEVER hardcodes any build's result or the current
# state — it identifies the ACTUAL immutable image from the REQUESTED slug's
# target/verification/m5-image-<SLUG>/image.json (schema darkforest-m5-image/3,
# status SUCCESS, tagged:false, immutable sha256:<64-hex> image_id, pinned
# ENTRYPOINT vector byte-exact) and enforces every field against the local
# image. The final build is E6 after K2/L3 (K2 creator-claim 184/184
# m4-M5-K2-r1; L3 demo+private 77/77 m4-M5-L3-r1) — E6 is the TARGET and
# NOT YET EXERCISED; E5 (e5-r2) is HISTORICAL (J5 r3 measured 113/113 on it —
# historical only, NOT acceptance). The demo-surface negative checks below
# revalidate the full suite at the first authorized E6 run.
#
# MEASURED (J10 exclusive slot — COMMENTS ONLY; NO executable code/logic
# changed): `bash abacus/stack/rehearse.sh e6-r2` -> 130/130 checks PASS
# (113 + 17 demo-surface negatives; aggregation guard checks ==
# EXPECTED_CHECKS == 130 enforced), run e6-r2-20261224-092542-89299-eeb52ef4
# (2026-12-24T09:25:43Z -> 09:26:08Z), E6 image sha256:54c2b01f...25314
# (slug e6-r2, SUCCESS, untagged — coordinator-verified 73 exact context
# objects / stable 406 manifests), teardown verified + synthetic secrets
# disposed + postlude verified. Truthful limits: authenticated HTTPS/WSS
# live OUT OF SCOPE / NOT RUN; deployment-only paths unexercised (persistent
# quota bind + §4.1 preflight, ingest_token serve-only, gateway/IdP);
# rehearsal revalidation, NOT full-release acceptance. E5 history retained
# (J5 r3 113/113; r1/r2 measured failures preserved).
#
# J8 CORRECTIONS (LANDED; static review only in J9 — F7 owns the exclusive
# offline checks on disjoint tooling/release; J10 future slot rechecks shell
# syntax and runs the actual stack; NO code executed in J9):
#   1) CLOSED BODY COMPARISON: the three body-exact checks no longer pass raw
#      captured bodies to check() (which LOGS actual $3 on failure — a raw
#      body could echo data, and a wrong server could issue a binding into
#      the log). Bodies are compared to the closed expected literals IN
#      MEMORY ONLY (demo_body_exact -> BODY_EXACT 0/1); only 0/1 ever reaches
#      check/log. Raw body/header/cookie/token data NEVER appears in argv,
#      logs or echo — not even on failure (closed failure enums only).
#   2) CLOSED PROBE STATUS: probe_full() captures curl's REAL exit code (no
#      permissive `|| true`): ANY transport failure/timeout/oversized payload
#      yields a closed sentinel (curl-error / oversize-closed / parse-error)
#      that can never equal an expected HTTP status — a partial/plausible
#      status from a failed transfer is NEVER accepted. Capture capped
#      (--max-filesize 64 KiB + in-memory bound check); status extraction is
#      strict (exactly 3 digits; absent/duplicated/malformed => parse-error).
#      No redirects, no proxies (--noproxy '*', --proto '=http', no -L).
#   3) RELIABLE LEAK CHECKS: demo_scan_flag() prints ONLY a boolean (0 clean /
#      1 hit / closed scan-error); grep rc>=2 fails closed; patterns are
#      closed literals, never captured data; raw data never passes through
#      argv (globals read in-memory only).
#   4) AGGREGATION INTEGRITY: EXPECTED_CHECKS=130 — the verdict requires
#      CHECKS == EXPECTED_CHECKS: a MISSING check is never a pass (missing !=
#      pass, fixed-inventory philosophy). Expected full count 130 documented;
#      NO premature acceptance — 130 is measured ONLY by the first authorized
#      E6 run (E6 NOT YET exercised; F7 offline checks now, J10 future slot).
#   5) DOC SCOPE: E5 labeled HISTORICAL ONLY — no claim that a pre-demo E5
#      generic response proved demo behavior (no such evidence or route
#      exists: pre-demo code had no demo-prefix route, so /dark-forest/demo*
#      fell through to the asset branch => unauthenticated 401, a DIFFERENT
#      behavior; the demo-prefix 404-drain hardening landed with L1/L3). The
#      demo negatives validate the E6 contract. In-repo owner work referenced
#      only. No raw-body diagnostics anywhere.
#
# J7 TARGETED ADDITIONS (vs landed J5 state; historical):
#   1) DEMO-SURFACE NEGATIVES (server/m5-demo.md §1/§3.1; ServerApp private
#      table): the private runtime NEVER serves the demo surface — EVERY
#      /dark-forest/demo* path answers 404 {"error":"notFound"} (drained,
#      BEFORE any asset fallback) for EVERY method; the demo exchange POST
#      (synthetic allowlist body {"account":"ana"}) gets the same 404 — no
#      binding, NO Set-Cookie on ANY shape, no dfdemo-/df_session/Bearer
#      leak, no marker/label echo; the demo WS stream path 404s (no upgrade,
#      no Sec-WebSocket-Protocol echo) even with a grammar-valid synthetic
#      subprotocol header; the strict Host gate runs BEFORE routing, so a
#      wrong Host on a demo path is 403 forbiddenOrigin (closed kind), not
#      404; the private index stays 401 {"error":"unauthorized"} and carries
#      NO picker marker/label/testid; post-probe strict counts prove the
#      probes spawned nothing (app 1 / db 1 / network 1 / volumes 0). All
#      probes are synthetic loopback-only (127.0.0.1, no proxy, no redirects,
#      bounded, ONE request each); captured response content is NEVER echoed
#      or recorded — failure reasons are closed enums.
#   2) BUILD-AGNOSTIC STATUS: the executable identifies the actual immutable
#      image + requested slug (image.json per slug); no build result is
#      hardcoded or fabricated; E5 historical, E6 target (K2+L3).
#   3) ALL 113 landed checks, lifecycle bounds and protections are INTACT —
#      the demo negatives are ADDITIVE (17 new checks; expected full count
#      113+17=130, enforced by the J8 aggregation guard; measured ONLY by the
#      first authorized E6 run — NO premature acceptance).
#
# USAGE (foreground only, from anywhere — paths resolve via BASH_SOURCE):
#   bash abacus/stack/rehearse.sh IMAGE_SLUG
#
# STANDING: **shadow-only. No traffic. No live smoke. No approval exists.** This
# rehearsal creates an isolated, bounded, ephemeral stack on the DEFAULT LOCAL unix
# daemon (pinned: Docker server 27.3.1, compose v2.29.7, context `default`,
# endpoint unix:///var/run/docker.sock — all EXACT-enforced), proves closed-value
# properties, and tears it down. Authenticated HTTPS/WSS live traffic is
# EXPLICITLY OUT OF SCOPE / NOT RUN (not a counted PASS or SKIP). Deployment
# requires SEPARATE authorization (rollback §4/§9). NO sudo anywhere.
#
# J3 CORRECTIONS APPLIED (vs draft2):
#   1) OWNERSHIP CLEANUP (CRITICAL): `docker ps -aq` yields SHORT ids while
#      `compose ps -q` yields FULL ids — every docker listing uses --no-trunc and
#      every captured id is validated as an exact full 64-hex id; one container
#      per service expected (count <= 1 each, stopped containers included);
#      partial-up subsets are guardable (subset of owned set is still owned);
#      ownership verifies nonce+project+service+IMAGE; network count <= 1 with
#      verified labels + membership subset; foreign resources are NEVER touched.
#      NO full inspect/config/env/logs anywhere — not even redirected: only
#      precise allowlisted nonsecret --format fields (id, labels, user, caps,
#      limits, Tmpfs map, LogConfig.Config, Mounts dest/type/RW, NetworkSettings
#      .Ports, state fields). PG guard uses RepoDigests (NOT RepoTags). image.json
#      schema/3 + SUCCESS + tagged:false guards; the ENTRYPOINT vector is pinned
#      byte-exact. NO `timeout ... dcompose` (an external timeout cannot invoke a
#      shell function): ALL `docker compose` calls use the FIXED array
#      COMPOSE_CMD = env -i <PATH/HOME + exact DF_* allowlist> <absolute docker>
#      compose --env-file /dev/null -p <project> --project-directory <exact> -f
#      <template> -f <override> — sanitized, local unix, no config overrides, no
#      implicit .env, no profiles. NO timed `up` that could leave resources
#      behind: `up -d --wait --wait-timeout 300` (internal bound) + readiness
#      polls; lifecycle is FOREGROUND. Ownership + ALL resource bounds are proven
#      BEFORE any curl, psql or restart; any failed proof check is FATAL before
#      restart (closed diagnostics: state status/exitcode/restarts/health — NO
#      private logs). Summary carries a FIXED INDEPENDENT INVENTORY (missing !=
#      pass) and finalizes PASS only AFTER a verified scoped teardown.
#   2) HOSTCONFIG REALITY: empty additions/devices may be null OR []; no bindings
#      may be null OR {} — checks accept both forms. Observed port (host port 0)
#      comes from .NetworkSettings.Ports (127.0.0.1 + exact single observed
#      ephemeral), NOT .HostConfig.PortBindings (which shows 0). Runtime .Mounts
#      checked for destination/type/RO (bind secrets + bootstrap included);
#      .HostConfig.Tmpfs checked for ALL entries/sizes on BOTH services (not
#      .Mounts any-of); .HostConfig.LogConfig.Config (NOT .Options) checked on
#      BOTH; all caps/limits/security exact; no DB host exposure; dedicated
#      bridge network (internal:true can break loopback app publication); no
#      GPU/privileged.
#   3) SQL/BOOTSTRAP SECURITY: role-flags expectation corrected (PG boolean::text
#      yields "true"/"false" words, NOT "t"/"f"); the app role must NOT be the
#      database owner and must hold NO CREATE on the database (verified:
#      datdba == postgres, has_database_privilege(...,'CREATE') == false, no
#      private_auth/auth schema, exact flags) — scope is public-schema ownership
#      + CONNECT only. Bootstrap enforces the strict secret shape (exactly 65
#      bytes = 64 lowercase hex + ONE trailing LF; no embedded LF/CR ever);
#      \password stdio only; no retained values; psql stdout/stderr to /dev/null
#      (no files); server logging suppressed including failures; explicit
#      `psql -X -q -U postgres -d darkforest`; health TCP gate has no interval
#      race (init temp server is socket-only).
#
# J4 CORRECTIONS APPLIED (vs landed J3 — targeted STATIC edits only; no Docker,
# no launch; D4 holds the exclusive build/test slot):
#   1) typed jq: `.tagged | tostring` / `.entry_class_verified_in_server_jar |
#      tostring` (`// empty` yields EMPTY for boolean false);
#   2) NO unformatted `docker image inspect` anywhere (not even redirected):
#      presence + identity via the narrow `.Id` read alone;
#   3) `volume ls` NEVER gets --no-trunc (unsupported); ps/network keep it;
#   4) env guard runs FIRST — the script's OWN names can never be rejected;
#   5) pin hash (2936910/18/5c151cfd), tracking (incl. symlinks) and pg-lifecycle
#      idle checks PRE + fresh in the exit postlude (read-only; mirror E4);
#   6) checkout symlink-free incl. PARENT dirs; umask 077; each mkdir fresh
#      `|| die` (race-safe, never `&&`);
#   7) NO secret `cp` EVER — the override redirects the bootstrap secret at the
#      SAME single ephemeral file (two regular unshared files, both unlinked
#      after verified teardown; deployment keeps separate paths);
#   8) no raw docker/psql errors/stdout/logs/secret values anywhere: compose
#      up/down/restart output suppressed; every docker/psql call 2>/dev/null;
#      up failure -> nonce-guarded narrow diagnostics before teardown;
#   9) teardown authority: independent verified full-64-hex id list from
#      `docker ps -aq --no-trunc` (project-filtered; nonce+project+service +
#      immutable `.Image` id; count <= 1 per service) — captured vars are NEVER
#      authority (unset on up failure); network membership is a subset of the
#      JUST-verified ids; `network ls` failure FAILS CLOSED; network count <= 1;
#      project volume absent (pre AND post); single scoped owned teardown only;
#  10) CID capture via per-service `docker ps --no-trunc --all` (never
#      `compose ps -q` short ids; exactly one each; no head -n1);
#  11) verdict PASS requires rc==0 + exactly-once COMPLETED flag (set ONLY
#      after final restart assertions) + fixed inventory + postlude + verified
#      teardown + VERIFIED summary write; a fatal can never finalize PASS;
#  12) `.Mounts` RW=true means WRITABLE: every secret + bootstrap bind must be
#      RW=false; tmpfs in .Mounts OPTIONAL (HostConfig.Tmpfs is authoritative);
#      unexpected .Mounts entries forbidden;
#  13) db ports: {"5432/tcp": null} (PG16 EXPOSE, unpublished) allowed; real
#      bindings forbidden;
#  14) post-restart: re-derive the NEW observed port and re-validate
#      loopback-only BEFORE any post curl (no stale-port requests); same
#      image id/nonce/network/in-place app id required;
#  15) readiness: elapsed-time bound + response status only;
#  16) WS handshake key: disposable in-process nonce (openssl rand), never
#      echoed; no hardcoded bearer/key/cookie anywhere.
#
# J5 CORRECTIONS APPLIED (vs J4; first authorized run diagnosis):
#   1) compose v2.29.7 validator REJECTS long-syntax `create_host_path`
#      (root cause of run-1 up/down rc=15: services.db.volumes.0 "Additional
#      property create_host_path is not allowed") — removed from the template
#      binds; the daemon auto-creates missing bind sources (compose models
#      bind.create_host_path=true), so the §4.1 deployment preflight is the
#      fail-closed control for the persistent path (the rehearsal NEVER mounts
#      it — db.volumes is !override-replaced); `!override` itself was
#      config-verified working (replace semantics; additive mappings);
#   2) `docker compose version --short` may carry a literal leading "v" —
#      stripped (single literal prefix only); the pin stays exact 2.29.7;
#   3) runbook/template comments updated to the E5+D4 production contract;
#   4) run-2 diagnosis (narrow closed diag only — NO logs): the J3
#      /dev/null-streams edit had DROPPED the psql invocation from the
#      bootstrap (SQL+secrets were concatenated to /dev/null; the role was
#      never created => the db healthcheck role-gate failed for the full
#      60s+40x3s window => up rc=1; the app exited 1 racing the socket-only
#      init-phase server). Fixed: bootstrap psql pipe RESTORED
#      (ON_ERROR_STOP, PGHOST/PGHOSTADDR cleared, --no-password --no-psqlrc;
#      streams still /dev/null; \password stdio + the full J3 security model
#      unchanged — app NOT db owner, no PASSWORD in SQL text/argv/variables);
#      app starts only after the db two-gate healthcheck (depends_on:
#      service_healthy — no more init race).
#
# EXIT: 0 = rc 0 AND the exactly-once completion flag (set ONLY after the final
#       restart assertions ran clean) AND all fixed inventory counts AND the
#       fresh pin/tracking/pg-idle postlude AND verified teardown AND verified
#       summary write; 1 = any check failed, fatal stage error, or any unverified
#       final state (a fatal can NEVER finalize PASS, even with rc 0); 2 =
#       guard/usage failure (nothing created).
set -Eeuo pipefail
umask 077   # J4: default-closed file creation for every run-owned artifact

die() { printf 'rehearse: %s\n' "$*" >&2; exit 2; }

# ---------------------------------------------------------------- sanitized environment guard
# J4: runs FIRST — before ANY script-owned variable exists — so this script's
# OWN names (COMPOSE_FILE etc.) can never be rejected by the guard.
# Reject ANY inherited DOCKER_*/COMPOSE_*/BUILDKIT_*/BUILDX_*/DF_* variable NAME
# (names only — values are never read, echoed or compared).
for _n in $(compgen -v); do
  case "$_n" in
    DOCKER_*|COMPOSE_*|BUILDKIT_*|BUILDX_*|DF_*)
      die "inherited environment variable name '$_n' (family $_n) is forbidden — run from a clean shell" ;;
  esac
done

# ---------------------------------------------------------------- arguments
[ "$#" -eq 1 ] || die "usage: bash abacus/stack/rehearse.sh IMAGE_SLUG"
SLUG=$1
[[ "$SLUG" =~ ^[a-z0-9][a-z0-9._-]{0,31}$ ]] || die "bad IMAGE_SLUG (expected [a-z0-9][a-z0-9._-]{0,31})"

# ---------------------------------------------------------------- paths
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
STACK_DIR="$ROOT/abacus/stack"
COMPOSE_FILE="$STACK_DIR/compose.yaml"
BOOTSTRAP_SRC="$STACK_DIR/pg/055-darkforest-bootstrap.sh"
VERIFY_DIR="$ROOT/target/verification"
IMAGE_JSON="$VERIFY_DIR/m5-image-$SLUG/image.json"

[ -f "$COMPOSE_FILE" ] && [ ! -L "$COMPOSE_FILE" ] || die "missing/symlinked $COMPOSE_FILE"
[ -f "$BOOTSTRAP_SRC" ] && [ ! -L "$BOOTSTRAP_SRC" ] || die "missing/symlinked $BOOTSTRAP_SRC"
[ -d "$VERIFY_DIR" ] && [ ! -L "$VERIFY_DIR" ] || die "missing/symlinked $VERIFY_DIR"
[ -f "$IMAGE_JSON" ] && [ ! -L "$IMAGE_JSON" ] \
  || die "missing $IMAGE_JSON — run abacus/image/build.sh FRESH_SLUG first (E4 contract)"

# ---------------------------------------------------------------- tools
for c in docker curl openssl jq timeout install awk sed grep wc head cut seq date tr cat df dirname rmdir unlink stat sha256sum od; do
  command -v "$c" >/dev/null 2>&1 || die "required tool not found: $c"
done

# ---------------------------------------------------------------- absolute docker + daemon pins
DOCKER_BIN="$(command -v docker)"
case "$DOCKER_BIN" in /*) ;; *) die "docker binary path is not absolute";; esac
ctx="$(docker context show 2>/dev/null)" || die "cannot read docker context"
[ "$ctx" = "default" ] || die "non-default docker context ($ctx) — remote contexts are rejected"
ctx_host="$(docker context inspect --format '{{.Endpoints.docker.Host}}' default 2>/dev/null)" \
  || die "cannot inspect default docker context"
[ "$ctx_host" = "unix:///var/run/docker.sock" ] \
  || die "default context endpoint is not the local unix socket — refusing"
DAEMON_VERSION="$(docker version --format '{{.Server.Version}}' 2>/dev/null)" \
  || die "docker daemon unreachable on the default unix socket"
[ "$DAEMON_VERSION" = "27.3.1" ] || die "docker server version pin mismatch (want 27.3.1, got $DAEMON_VERSION)"
COMPOSE_VERSION="$(docker compose version --short 2>/dev/null)" || die "docker compose v2 unavailable"
# J5: some builds print a literal leading "v" (e.g. v2.29.7) — strip ONLY that
# single literal prefix; the pin itself is unchanged and exact:
COMPOSE_VERSION="${COMPOSE_VERSION#v}"
[ "$COMPOSE_VERSION" = "2.29.7" ] || die "compose version pin mismatch (want 2.29.7, got $COMPOSE_VERSION)"

# ---------------------------------------------------------------- run identity (fresh, unpredictable)
SAN="${SLUG//[^a-z0-9]/-}"
RUN_ID="${SAN}-$(date -u +%Y%m%d-%H%M%S)-$$-$(od -An -tx1 -N4 /dev/urandom | tr -d ' \n')"
PROJECT="dfstack-$RUN_ID"          # unique compose project name (lowercase-safe)
NONCE="$RUN_ID"                    # per-run nonce label value (unpredictable)
EVID="$VERIFY_DIR/m5-stack-$RUN_ID"
RUN_DIR="$EVID/run"                # preserved run artifacts (override, bootstrap copy)
SECRETS_DIR="$EVID/secrets"        # private ephemeral secret dir (disposed after verified teardown)
SUMMARY="$EVID/summary.txt"

if [ -e "$EVID" ] || [ -L "$EVID" ]; then die "evidence path already exists: $EVID (never overwrite evidence)"; fi

# ---------------------------------------------------------------- image.json guards (E4 schema /3)
SCHEMA="$(jq -r '.schema // empty' "$IMAGE_JSON")"
[ "$SCHEMA" = "darkforest-m5-image/3" ] || die "image.json schema mismatch (want darkforest-m5-image/3, got $SCHEMA)"
STATUS="$(jq -r '.status // empty' "$IMAGE_JSON")"
case "$STATUS" in SUCCESS*) ;; *) die "image.json status is not SUCCESS (immutable-image contract)" ;; esac
# J4: TYPED jq — `.tagged // empty` yields EMPTY for the boolean false (the
# alternative fires for null AND false); `tostring` yields "false" exactly:
TAGGED="$(jq -r '.tagged | tostring' "$IMAGE_JSON")"
[ "$TAGGED" = "false" ] || die "image.json tagged must be false (immutable id only)"
APP_IMAGE_ID="$(jq -r '.image_id // empty' "$IMAGE_JSON")"
[[ "$APP_IMAGE_ID" =~ ^sha256:[0-9a-f]{64}$ ]] || die "image_id malformed (not sha256:<64 hex>)"
ENTRY_FIELD="$(jq -r '.entry // empty' "$IMAGE_JSON")"
[ "$ENTRY_FIELD" = "darkforest.server.PrivateMain" ] || die "image.json entry mismatch"
ENTRY_CLASS_OK="$(jq -r '.entry_class_verified_in_server_jar | tostring' "$IMAGE_JSON")"
[ "$ENTRY_CLASS_OK" = "true" ] || die "image.json entry_class_verified_in_server_jar must be true"
ASSET_ROOT="$(jq -r '.asset_root_in_image // empty' "$IMAGE_JSON")"
[ "$ASSET_ROOT" = "/app/web" ] || die "image.json asset_root mismatch"
LISTEN_IN_IMAGE="$(jq -r '.listen_in_image // empty' "$IMAGE_JSON")"
[ "$LISTEN_IN_IMAGE" = "0.0.0.0:8080" ] || die "image.json listen mismatch"
IMG_USER_FIELD="$(jq -r '.user // empty' "$IMAGE_JSON")"
[ "$IMG_USER_FIELD" = "10001:10001" ] || die "image.json user mismatch"
# compose bounds expected by J (E4 contract) — template alignment guard:
B_CPUS="$(jq -r '.compose_bounds_expected_by_j.cpus // empty' "$IMAGE_JSON")"
[ "$B_CPUS" = "2.0" ] || die "E4 compose bounds cpus mismatch (want 2.0)"
B_MEM="$(jq -r '.compose_bounds_expected_by_j.memory // empty' "$IMAGE_JSON")"
[ "$B_MEM" = "2048m" ] || die "E4 compose bounds memory mismatch (want 2048m)"
B_PIDS="$(jq -r '.compose_bounds_expected_by_j.pids // empty' "$IMAGE_JSON")"
[ "$B_PIDS" = "512" ] || die "E4 compose bounds pids mismatch (want 512)"
B_TMPFS="$(jq -r '.compose_bounds_expected_by_j.tmpfs // empty' "$IMAGE_JSON")"
[ "$B_TMPFS" = "/tmp 64m" ] || die "E4 compose bounds tmpfs mismatch (want '/tmp 64m')"

# ---------------------------------------------------------------- image guards (allowlisted --format ONLY; J4: NO unformatted
# `docker image inspect` exists anywhere — not even redirected: presence +
# identity are proven by the narrow .Id read ALONE; an absent image yields
# inspect-error => die; raw docker errors are suppressed, never displayed):
img_id_actual="$(docker image inspect --format '{{.Id}}' "$APP_IMAGE_ID" 2>/dev/null || echo inspect-error)"
[ "$img_id_actual" = "$APP_IMAGE_ID" ] \
  || die "app image absent locally or id inspect mismatch (drift)"
# PINNED exact ENTRYPOINT vector (E4 Dockerfile; byte-exact JSON):
ENTRY_VEC='["/opt/java/bin/java","-XX:ActiveProcessorCount=2","-Xmx1536m","-XX:-UsePerfData","-cp","/app/jars/*","darkforest.server.PrivateMain"]'
entrypoint_json="$(docker image inspect --format '{{json .Config.Entrypoint}}' "$APP_IMAGE_ID" 2>/dev/null || echo inspect-error)"
[ "$entrypoint_json" = "$ENTRY_VEC" ] || die "app image ENTRYPOINT vector mismatch (pinned E4 vector)"
img_user="$(docker image inspect --format '{{.Config.User}}' "$APP_IMAGE_ID" 2>/dev/null || echo inspect-error)"
[ "$img_user" = "10001:10001" ] || die "app image user is not 10001:10001 (E4 contract)"
img_tags="$(docker image inspect --format '{{json .RepoTags}}' "$APP_IMAGE_ID" 2>/dev/null || echo inspect-error)"
case "$img_tags" in
  null|'[]') ;;
  *) die "app image carries mutable tags — E4 contract forbids tags" ;;
esac

PG_REF="postgres@sha256:e7642ac3e515e24afb33f63eb6a21f3326e4c0ae6110129f5ef206ee48502c93"
PG_ID_WANT="sha256:f67ed0fd71923a18e1e67a6a1a3592056b3b85616fdff9c8dc17ef2ea0ebc729"
pg_id="$(docker image inspect --format '{{.Id}}' "$PG_REF" 2>/dev/null || echo inspect-error)"
[ "$pg_id" = "$PG_ID_WANT" ] || die "pinned postgres image absent locally or id mismatch (drift)"
# J3: digest presence via RepoDigests (NOT RepoTags — digest-pinned refs carry no tag):
pg_digests="$(docker image inspect --format '{{json .RepoDigests}}' "$PG_REF" 2>/dev/null || echo inspect-error)"
case "$pg_digests" in
  *sha256:e7642ac3e515e24afb33f63eb6a21f3326e4c0ae6110129f5ef206ee48502c93*) ;;
  *) die "pinned PG digest not among the image's RepoDigests (drift)" ;;
esac

# ---------------------------------------------------------------- collision guards (OWNED metadata only, --no-trunc, rc-aware)
full_id_valid() { # exact full 64-hex container id (never short ids)
  case "$1" in ''|*[!0-9a-f]*) return 1;; esac
  [ "${#1}" -eq 64 ]
}
coll_count() { # docker list args -> count, or -1 on docker error. J4: NO --no-trunc
               # inside (`volume ls` does NOT support it); ps/network callers pass
               # --no-trunc explicitly. `|| rc=$?` keeps the rc branch reachable
               # under set -e (a bare assignment would exit before rc capture).
  local out rc=0
  out="$(docker "$@" -q 2>/dev/null)" || rc=$?
  if [ "$rc" != "0" ]; then printf -- '-1'; else printf '%s' "$out" | grep -c . || true; fi
}
n="$(coll_count ps --all --no-trunc --filter "label=com.docker.compose.project=$PROJECT")"
[ "$n" = 0 ] || die "project collision: containers exist for $PROJECT (count=$n; -1=docker error) — refusing"
n="$(coll_count network ls --no-trunc --filter "label=com.docker.compose.project=$PROJECT")"
[ "$n" = 0 ] || die "project collision: network exists for $PROJECT (count=$n) — refusing"
n="$(coll_count volume ls --filter "label=com.docker.compose.project=$PROJECT")"
[ "$n" = 0 ] || die "project collision: volume exists for $PROJECT (count=$n; volumes: NO --no-trunc) — refusing"

# ---------------------------------------------------------------- checkout pin / tracking / pg-idle (read-only; mirrors the E4
# build preflight exactly; PRE now, fresh again in the exit postlude; state is
# NEVER touched — verification only)
PIN_FILE="$ROOT/project/build.properties"
PIN_INODE=2936910; PIN_SIZE=18
PIN_SHA="5c151cfd124dfbc97684cabe1850778140273a2fdbd0a20072a1ab08d59c830e"
LIFECYCLE="$ROOT/tools/engine/pg-lifecycle.sh"

no_symlink_path() { # path AND every parent directory must not be a symlink
  local p="$1"
  while [ -n "$p" ] && [ "$p" != "/" ]; do
    [ -L "$p" ] && return 1
    p="$(dirname "$p")"
  done
  return 0
}
check_checkout_symlinks() {
  no_symlink_path "$ROOT" || return 1
  no_symlink_path "$VERIFY_DIR" || return 1
  no_symlink_path "$STACK_DIR" || return 1
  no_symlink_path "$PIN_FILE" || return 1
  no_symlink_path "$LIFECYCLE" || return 1
  return 0
}
check_pin() { # inode + size + sha256 of project/build.properties (E4 pin)
  local f="$PIN_FILE" ino sz sha
  [ -f "$f" ] && [ ! -L "$f" ] || return 1
  read -r ino sz <<<"$(stat -c '%i %s' "$f")"
  [ "$ino" = "$PIN_INODE" ] && [ "$sz" = "$PIN_SIZE" ] || return 1
  sha="$(sha256sum "$f")"; sha="${sha%% *}"
  [ "$sha" = "$PIN_SHA" ] || return 1
}
check_no_tracking() { # pg.run / pg.env / e2e.lock absent (INCLUDING symlinks)
  local f
  for f in pg.run pg.env e2e.lock; do
    [ ! -e "$VERIFY_DIR/$f" ] && [ ! -L "$VERIFY_DIR/$f" ] || return 1
  done
}
check_pg_idle() { # pg-lifecycle fixture status must be exactly "not running"
  [ -x "$LIFECYCLE" ] || return 1
  local out
  out="$("$LIFECYCLE" status 2>/dev/null)" || return 1
  [ "$out" = "not running" ] || return 1
}
check_checkout_symlinks || die "checkout path contains a symlink (incl. parent dirs) — refusing"
check_pin || die "pin preflight failed (project/build.properties inode/size/sha256 drift)"
check_no_tracking || die "tracking preflight failed (pg.run/pg.env/e2e.lock present, incl. symlinks) — state left alone"
check_pg_idle || die "pg-idle preflight failed (pg-lifecycle status not 'not running') — refusing"

# ---------------------------------------------------------------- disk headroom (fail closed)
free_kb="$(df -Pk "$VERIFY_DIR" | awk 'NR==2 {print $4}')"
[ "$free_kb" -ge 1048576 ] || die "insufficient free space under target/verification (need >= 1 GiB)"

# ---------------------------------------------------------------- evidence dirs + summary header
# J4: each mkdir is FRESH with `|| die` (race-safe; never `&&`-chained silent
# skip); umask 077 already yields 700/600 — chmod is explicit belt-and-braces.
mkdir "$EVID" || die "cannot create $EVID (race or permissions) — refusing"
chmod 700 "$EVID"
mkdir "$RUN_DIR" || die "cannot create $RUN_DIR (race or permissions) — refusing"
chmod 700 "$RUN_DIR"
mkdir "$SECRETS_DIR" || die "cannot create $SECRETS_DIR (race or permissions) — refusing"
chmod 700 "$SECRETS_DIR"
: > "$SUMMARY" || die "cannot create $SUMMARY — refusing"
chmod 600 "$SUMMARY"
note() { printf '%s\n' "$*" >> "$SUMMARY"; }

{
  note "darkforest M5 private-stack rehearsal J4 — synthetic only, shadow-only, no traffic, no live smoke"
  note "run_id=$RUN_ID project=$PROJECT nonce=$NONCE slug=$SLUG"
  note "start_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  note "daemon=$DAEMON_VERSION (pin 27.3.1) compose=$COMPOSE_VERSION (pin 2.29.7) context=default(unix:///var/run/docker.sock)"
  note "app_image_id=$APP_IMAGE_ID (schema darkforest-m5-image/3, status SUCCESS, tagged=false)"
  note "pg_image_ref=$PG_REF pg_image_id=$PG_ID_WANT (RepoDigests-guarded)"
  note "evidence=$EVID (private; closed values only — no raw logs, no inspect/config/env blobs, not even redirected)"
  note "policy: --pull never --no-build; pull_policy never; PG unexposed; app 127.0.0.1-only; shadow mode"
  note "standing: no approval exists; deployment requires separate authorization (rollback.md §4/§9)"
  note "state: build-agnostic — image identified from the requested slug's image.json (app_image_id above); final build E6 after K2/L3; E5 historical (J5 r3 113/113, not acceptance); J7 demo-surface negatives additive"
  note "preflight: checkout symlink-free (incl. parent dirs); pin 2936910/18/5c151cfd verified; tracking absent; pg-idle verified"
  note "authenticated HTTPS/WSS live: OUT OF SCOPE / NOT RUN (not a counted PASS or SKIP)"
} >> "$SUMMARY"

# ---------------------------------------------------------------- check helpers
CHECKS=0
FAILURES=0
# J8 aggregation integrity: the suite total MUST equal this expected count —
# a MISSING check is never a pass (fixed-inventory philosophy: missing != pass).
# Expected full count: 113 landed + 17 J7 demo-surface negatives = 130.
# Measured ONLY by the first authorized E6 run — NO premature acceptance.
EXPECTED_CHECKS=130
check() { # name expected actual — CLOSED values only; missing/empty actual is NEVER a pass
  CHECKS=$((CHECKS + 1))
  if [ "$2" = "$3" ]; then
    note "PASS $1 (expected=$2)"
  else
    FAILURES=$((FAILURES + 1))
    note "FAIL $1 (expected=$2 actual=$3)"
  fi
}
note_result() { note "$1"; }

# closed diagnostics from OWNED state only (narrow fields; NO private logs)
diagnostics() { # cid tag
  local cid="$1" tag="$2" st ex rcs h
  st="$(docker inspect --format '{{.State.Status}}' "$cid" 2>/dev/null || echo unreadable)"
  ex="$(docker inspect --format '{{.State.ExitCode}}' "$cid" 2>/dev/null || echo unreadable)"
  rcs="$(docker inspect --format '{{.RestartCount}}' "$cid" 2>/dev/null || echo unreadable)"
  h="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}no-healthcheck{{end}}' "$cid" 2>/dev/null || echo unreadable)"
  note "diag_${tag}_status=$st"
  note "diag_${tag}_exitcode=$ex"
  note "diag_${tag}_restarts=$rcs"
  note "diag_${tag}_health=$h"
}

# J4: on launch failure, diagnose ONLY nonce-owned containers (independent
# project-filtered listing; full-id validated; NO captured-var authority):
capture_owned_diagnostics() {
  local cid n ids
  ids="$(docker ps -aq --no-trunc --filter "label=com.docker.compose.project=$PROJECT" 2>/dev/null || true)"
  for cid in $ids; do
    full_id_valid "$cid" || continue
    n="$(docker inspect --format '{{index .Config.Labels "darkforest.m5j.nonce"}}' "$cid" 2>/dev/null || echo unreadable)"
    [ "$n" = "$NONCE" ] || continue
    diagnostics "$cid" upfail
  done
}

fatal() {
  note "FATAL $1"
  if [ -n "${APP_CID:-}" ]; then diagnostics "$APP_CID" app; fi
  if [ -n "${DB_CID:-}" ]; then diagnostics "$DB_CID" db; fi
  note "remaining-stages: not reached (fatal abort)"
  printf 'rehearse FATAL: %s\n' "$1" >&2
  exit 1
}

# ---------------------------------------------------------------- fixed independent inventory (missing != pass)
INV_APP="missing"
INV_DB="missing"
INV_NET="missing"
INV_VOL="unverified"
INV_SECRETS="not-created"
INV_EVID="preserved"
TEARDOWN_OK=0
LAUNCHED=0
COMPLETED=0   # J4: set EXACTLY ONCE, only after the final restart assertions ran clean

# ---------------------------------------------------------------- teardown (FAIL CLOSED, single attempt, owned-only)
dispose_secrets() { # unlink ONLY the TWO specifically-known ephemeral run-owned
                   # secret files (J4: NO cp EVER — the bootstrap secret is the
                   # SAME single file via the override's secrets redirect)
  local f ok=1
  for f in pg_app_password pg_admin_password; do
    if [ -e "$SECRETS_DIR/$f" ] || [ -L "$SECRETS_DIR/$f" ]; then
      unlink "$SECRETS_DIR/$f" || ok=0
    fi
  done
  for f in pg_app_password pg_admin_password; do
    [ ! -e "$SECRETS_DIR/$f" ] && [ ! -L "$SECRETS_DIR/$f" ] || ok=0
  done
  if [ -d "$SECRETS_DIR" ]; then
    if [ -z "$(ls -A "$SECRETS_DIR")" ]; then
      rmdir "$SECRETS_DIR" || ok=0
    else
      ok=0
    fi
  fi
  [ "$ok" = 1 ]
}

teardown() {
  local ok=1 cid n svc net attached img owned_rc=0 listed nets owned_ids=""
  if [ "$LAUNCHED" != 1 ]; then
    # nothing was launched: no docker resources can exist; still dispose secrets
    if dispose_secrets; then
      TEARDOWN_OK=1; INV_SECRETS="disposed"
      note "teardown=verified (nothing launched; secrets disposed)"
    else
      TEARDOWN_OK=0; INV_SECRETS="disposal-failed"
      note "teardown=failed (secret disposal)"
    fi
    return
  fi
  # --- OWNERSHIP PRECHECK (J4 CRITICAL): an INDEPENDENT list of verified full
  # 64-hex ids from `docker ps -aq --no-trunc` (project-filtered) is the ONLY
  # teardown authority — the captured APP_CID/DB_CID vars are UNSET on up
  # failure and are NEVER authority. A captured id is cross-checked ONLY if it
  # was validly captured for THAT service. Image identity uses the IMMUTABLE
  # `.Image` id (NEVER `.Config.Image` — compose may canonicalize the ref
  # string; the exact immutable id check is never weakened). ---
  listed="$(docker ps -aq --no-trunc --filter "label=com.docker.compose.project=$PROJECT" 2>/dev/null)" || owned_rc=1
  if [ "$owned_rc" != 0 ]; then ok=0; fi
  for cid in $listed; do
    full_id_valid "$cid" || { ok=0; break; }
    n="$(docker inspect --format '{{index .Config.Labels "darkforest.m5j.nonce"}}' "$cid" 2>/dev/null || echo unreadable)"
    [ "$n" = "$NONCE" ] || { ok=0; break; }
    n="$(docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}}' "$cid" 2>/dev/null || echo unreadable)"
    [ "$n" = "$PROJECT" ] || { ok=0; break; }
    svc="$(docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}}' "$cid" 2>/dev/null || echo unreadable)"
    case "$svc" in
      app) img="$(docker inspect --format '{{.Image}}' "$cid" 2>/dev/null || echo unreadable)"
           [ "$img" = "$APP_IMAGE_ID" ] || { ok=0; break; } ;;
      db)  img="$(docker inspect --format '{{.Image}}' "$cid" 2>/dev/null || echo unreadable)"
           [ "$img" = "$PG_ID_WANT" ] || { ok=0; break; } ;;
      *) ok=0; break ;;
    esac
    owned_ids="$owned_ids $cid"
  done
  # expected count <= 1 per service (project+nonce+service), stopped included
  for svc in app db; do
    n="$(coll_count ps --all --no-trunc --filter "label=com.docker.compose.project=$PROJECT" \
          --filter "label=darkforest.m5j.nonce=$NONCE" --filter "label=com.docker.compose.service=$svc")"
    [ "$n" != "-1" ] && [ "$n" -le 1 ] || ok=0
  done
  # captured ids match the verified owned list ONLY if validly captured
  if [ -n "${APP_CID:-}" ]; then
    case " $owned_ids " in *" $APP_CID "*) ;; *) ok=0;; esac
  fi
  if [ -n "${DB_CID:-}" ]; then
    case " $owned_ids " in *" $DB_CID "*) ;; *) ok=0;; esac
  fi
  # project network (J4): `network ls` FAILURE FAILS CLOSED (no `|| nets=""`);
  # count <= 1; nonce+project labels; membership is a subset of the JUST-verified
  # owned ids — even on partial failure or stopped containers.
  nets="$(docker network ls -q --no-trunc --filter "label=com.docker.compose.project=$PROJECT" 2>/dev/null)" || nets="<docker-error>"
  if [ "$nets" = "<docker-error>" ]; then
    ok=0
  else
    local net_count
    net_count="$(printf '%s' "$nets" | grep -c . || true)"
    [ "$net_count" -le 1 ] || ok=0
    for net in $nets; do
      n="$(docker network inspect --format '{{index .Labels "darkforest.m5j.nonce"}}' "$net" 2>/dev/null || echo unreadable)"
      [ "$n" = "$NONCE" ] || ok=0
      n="$(docker network inspect --format '{{index .Labels "com.docker.compose.project"}}' "$net" 2>/dev/null || echo unreadable)"
      [ "$n" = "$PROJECT" ] || ok=0
      attached="$(docker network inspect --format '{{range $id, $c := .Containers}}{{$id}} {{end}}' "$net" 2>/dev/null || echo unreadable)"
      for cid in $attached; do
        case " $owned_ids " in *" $cid "*) ;; *) ok=0;; esac
      done
    done
  fi
  # rehearsal creates NO volumes: any project-labelled volume is unexpected => refuse
  # (volumes: NO --no-trunc — `volume ls` does not support it)
  n="$(coll_count volume ls --filter "label=com.docker.compose.project=$PROJECT")"
  [ "$n" = 0 ] || ok=0
  if [ "$ok" != 1 ]; then
    TEARDOWN_OK=0
    note "teardown=failed (foreign or unverified resource present; nothing touched)"
    return
  fi
  # --- single scoped teardown: NO --volumes, NO --remove-orphans, NO external
  # timeout; compose output SUPPRESSED (no raw docker stdout/stderr ever shown) ---
  "${COMPOSE_CMD[@]}" down --timeout 30 >/dev/null 2>&1 || { TEARDOWN_OK=0; note "teardown=failed (down rc)"; return; }
  # --- verify absence by project filter, WITH rc (J4: --no-trunc for ps/network
  # ONLY — `volume ls` does NOT support it) ---
  local q
  for q in "ps --all --no-trunc" "network ls --no-trunc" "volume ls"; do
    # shellcheck disable=SC2086
    n="$(coll_count $q --filter "label=com.docker.compose.project=$PROJECT")"
    [ "$n" != "-1" ] || { TEARDOWN_OK=0; note "teardown=failed (absence probe rc)"; return; }
    [ "$n" = 0 ] || { TEARDOWN_OK=0; note "teardown=failed (resource remains after down)"; return; }
  done
  # --- dispose secrets ONLY after verified docker teardown ---
  if ! dispose_secrets; then TEARDOWN_OK=0; note "teardown=failed (secret disposal)"; return; fi
  TEARDOWN_OK=1
  INV_SECRETS="disposed"
  note "teardown=verified"
}

on_exit() {
  local rc=$? verdict lines_before lines_after
  trap - EXIT INT TERM
  if [ "$TEARDOWN_OK" != 1 ]; then teardown; fi
  # J4: FRESH postlude — pin/tracking/pg-idle (and symlink-free checkout) are
  # re-verified read-only at exit (mirrors the E4 build postlude; state is
  # NEVER touched — verification only).
  POSTLUKE_OK=0
  if check_checkout_symlinks && check_pin && check_no_tracking && check_pg_idle; then
    POSTLUKE_OK=1
  fi
  # finalize AFTER teardown: PASS requires rc==0 + the exactly-once completion
  # flag (set ONLY after the final restart assertions ran clean) + all fixed
  # inventory counts/names + postlude + verified teardown + secret disposal.
  # NO `!success` PASS — even a fatal with rc==0 cannot PASS (rc forced below).
  verdict="FAIL"
  if [ "$rc" = 0 ] && [ "$COMPLETED" = 1 ] && [ "$FAILURES" = 0 ] \
     && [ "$CHECKS" -eq "$EXPECTED_CHECKS" ] \
     && [ "$INV_APP" = verified ] && [ "$INV_DB" = verified ] \
     && [ "$INV_NET" = verified ] && [ "$INV_VOL" = "0-found" ] \
     && [ "$INV_SECRETS" = disposed ] && [ "$TEARDOWN_OK" = 1 ] && [ "$POSTLUKE_OK" = 1 ]; then
    verdict="PASS"
  fi
  if [ "$verdict" != PASS ] && [ "$rc" = 0 ]; then rc=1; fi
  lines_before="$(wc -l < "$SUMMARY" 2>/dev/null || echo 0)"
  {
    note "--- inventory (fixed, independent; missing != pass) ---"
    note "app_container: $INV_APP"
    note "db_container: $INV_DB"
    note "project_network: $INV_NET"
    note "project_volumes: expected 0; $INV_VOL"
    note "secret_files: $INV_SECRETS"
    note "evidence: $INV_EVID (summary + run artifacts preserved; nothing printed)"
    note "postlude_pin_tracking_pg_idle: $([ "$POSTLUKE_OK" = 1 ] && echo verified || echo failed)"
    note "completion_flag: $COMPLETED (set exactly once, only after final restart assertions)"
    note "--- result ---"
    note "checks_run=$CHECKS expected=$EXPECTED_CHECKS checks_pass=$((CHECKS - FAILURES)) checks_fail=$FAILURES"
    note "verdict=$verdict (finalized after teardown)"
    note "exit_code=$rc"
    note "finish_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  } >> "$SUMMARY" || true
  # J4: summary final write VERIFIED (unverified write => failure; missing != pass)
  lines_after="$(wc -l < "$SUMMARY" 2>/dev/null || echo 0)"
  if [ "$lines_after" -le "$lines_before" ] || ! grep -q '^exit_code=' "$SUMMARY" 2>/dev/null; then
    rc=1
    printf 'rehearse FATAL: summary final write unverified (lines %s -> %s)\n' "$lines_before" "$lines_after" >&2
  fi
  exit "$rc"
}
on_signal() {
  trap - EXIT INT TERM
  if [ "$TEARDOWN_OK" != 1 ]; then teardown; fi
  {
    note "interrupted_by_signal=yes"
    note "verdict=FAIL (signal; not finalized as PASS)"
    note "exit_code=1"
    note "finish_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  } >> "$SUMMARY" || true
  exit 1
}
# arm the trap as soon as the first run-owned files exist (secret generation):
# NO docker cleanup ever runs before the run-owned launch (LAUNCHED guard); a
# partial secret-generation failure is still disposed. Untimed lifecycle: no
# external timeout wraps any compose call; internal bounds only.
trap on_exit EXIT
trap on_signal INT TERM

# ---------------------------------------------------------------- ephemeral synthetic secrets (in-process only)
# Freshly created under the private evidence dir — NEVER /tmp outside the repo,
# never read from or copied from any real source. Values are NEVER held in shell
# variables: openssl writes directly. J4: NO `cp` of a secret EVER — not even
# for a freshly generated value: the rehearsal override redirects
# secrets.pg_app_password_bootstrap.file at THIS SAME single private ephemeral
# file (one file, one value, zero copies; exactly TWO regular unshared files
# exist, both unlinked after verified teardown). The deployment template keeps
# SEPARATE paths for authorized provisioning (rollback §4.4). REHEARSAL
# DEVIATION (documented, non-root): mode 0444 inside the 0700 dir (the
# unprivileged rehearsal user cannot chown to uid 10001/70; the 0700 dir is the
# host-peer guard; values are synthetic and ephemeral). Deployment uses strict
# 0400 with proper owners (rollback §4.4; D3 §1.1).
( umask 022; openssl rand -hex 32 > "$SECRETS_DIR/pg_app_password" ) \
  || fatal "secret generation failed (pg_app_password)"
( umask 022; openssl rand -hex 32 > "$SECRETS_DIR/pg_admin_password" ) \
  || fatal "secret generation failed (pg_admin_password)"
chmod 444 "$SECRETS_DIR/pg_app_password" "$SECRETS_DIR/pg_admin_password"
INV_SECRETS="created=2"

# run-owned artifact (PRESERVED, never printed): the exact bootstrap script mounted
# into the db container. No secret value is contained in it. 0644 so uid 70 can
# read it through the mount.
( umask 022; install -m 644 "$BOOTSTRAP_SRC" "$RUN_DIR/055-darkforest-bootstrap.sh" ) \
  || fatal "bootstrap copy failed"

# ---------------------------------------------------------------- rehearsal override (preserved artifact)
# Compose v2.29.7 merge behavior (exact, allowlisted): `!override` REPLACES the
# merged value for that key entirely; mappings (labels) merge additively.
#   * db.volumes  -> bootstrap script ONLY (the persistent quota-backed bind is
#                    REPLACED; rehearsal data is the bounded tmpfs below).
#   * db.tmpfs    -> /tmp + /run/postgresql + PGDATA as bounded uid-70 tmpfs
#                    (512m data cap). NO external volume is created or removed.
#   * labels      -> per-run NONCE on app, db AND the project network (ownership).
#   * secrets     -> pg_app_password_bootstrap.file is redirected at the SAME
#                    single private ephemeral pg_app_password file (J4: NO
#                    second copy, NO cp; the db bootstrap reads the app's file
#                    directly). The deployment template keeps separate paths.
# DF_PG_DATA_PATH is a placeholder ONLY: compose interpolates the template's
# fail-closed ${DF_PG_DATA_PATH:?...} at parse time; because db.volumes is
# !override-replaced, that path is NEVER mounted or created.
cat > "$RUN_DIR/rehearsal-override.yaml" <<EOF
# Rehearsal-only override — ephemeral run artifact (private; preserved, never printed).
services:
  app:
    labels:
      darkforest.m5j.nonce: "$NONCE"
  db:
    labels:
      darkforest.m5j.nonce: "$NONCE"
    volumes: !override
      - "$RUN_DIR/055-darkforest-bootstrap.sh:/docker-entrypoint-initdb.d/055-darkforest-bootstrap.sh:ro"
    tmpfs: !override
      - /tmp:size=64m,mode=1777
      - /run/postgresql:size=16m,mode=0775,uid=70,gid=70
      - /var/lib/postgresql/data:size=512m,mode=0700,uid=70,gid=70
networks:
  private:
    labels:
      darkforest.m5j.nonce: "$NONCE"
secrets:
  pg_app_password_bootstrap:
    file: "$SECRETS_DIR/pg_app_password"
EOF
chmod 600 "$RUN_DIR/rehearsal-override.yaml"

# ---------------------------------------------------------------- FIXED compose invocation array (J3)
# ALL `docker compose` calls use this array: env -i (sanitized) + exact allowlist
# (PATH, HOME, the six DF_* interpolation vars) + ABSOLUTE docker binary +
# --env-file /dev/null (no implicit .env) + explicit project + exact project
# directory + explicit files only. No config overrides, no profiles, no COMPOSE_*
# or DOCKER_* leakage (env -i), no external timeout (an external timeout cannot
# invoke a shell function — and none is needed: internal bounds only).
COMPOSE_CMD=(env -i
  PATH="$PATH" HOME="$HOME"
  DF_APP_IMAGE_ID="$APP_IMAGE_ID"
  DF_APP_PORT=0
  DF_SECRET_DIR="$SECRETS_DIR"
  DF_PRIVATE_ORIGIN="https://forest.invalid"
  DF_PRIVATE_MODE="shadow"
  DF_PG_DATA_PATH="$RUN_DIR/unused-pg-data-path"
  "$DOCKER_BIN" compose
  --env-file /dev/null
  -p "$PROJECT"
  --project-directory "$STACK_DIR"
  -f "$COMPOSE_FILE"
  -f "$RUN_DIR/rehearsal-override.yaml")

# ---------------------------------------------------------------- launch (single up; FOREGROUND; internal bound only)
LAUNCHED=1
up_rc=0
# J4: compose up output is SUPPRESSED (no raw docker stdout/stderr ever shown);
# on failure, narrow closed diagnostics are captured for OWNED containers only
# (nonce-guarded) BEFORE the fatal abort — status/exit/restarts/health only.
"${COMPOSE_CMD[@]}" up -d --wait --wait-timeout 300 --pull never --no-build >/dev/null 2>&1 || up_rc=$?
if [ "$up_rc" != 0 ]; then
  capture_owned_diagnostics
  fatal "compose up failed rc=$up_rc (partial owned resources handled by teardown)"
fi
note "compose-up=ok rc=0 (--wait --wait-timeout 300; foreground; output suppressed)"

# ---------------------------------------------------------------- container ids (J4: `compose ps -q` can yield SHORT ids —
# use per-service `docker ps --no-trunc --all` filtered by project+service;
# require EXACTLY ONE each (no head -n1); full-64-hex validation follows)
app_ids="$(docker ps -aq --no-trunc --filter "label=com.docker.compose.project=$PROJECT" --filter "label=com.docker.compose.service=app" 2>/dev/null || true)"
app_id_count="$(printf '%s' "$app_ids" | grep -c . || true)"
[ "$app_id_count" = 1 ] || fatal "expected exactly one app container (project+service labels), got $app_id_count"
APP_CID="$app_ids"
db_ids="$(docker ps -aq --no-trunc --filter "label=com.docker.compose.project=$PROJECT" --filter "label=com.docker.compose.service=db" 2>/dev/null || true)"
db_id_count="$(printf '%s' "$db_ids" | grep -c . || true)"
[ "$db_id_count" = 1 ] || fatal "expected exactly one db container (project+service labels), got $db_id_count"
DB_CID="$db_ids"
full_id_valid "$APP_CID" || fatal "app container id is not an exact full 64-hex id"
full_id_valid "$DB_CID" || fatal "db container id is not an exact full 64-hex id"
note "app_container=$APP_CID db_container=$DB_CID"

# ---------------------------------------------------------------- port discovery (observed via .NetworkSettings.Ports)
PORT=""
for _ in $(seq 1 20); do
  line="$("${COMPOSE_CMD[@]}" port app 8080 2>/dev/null | head -n 1 || true)"
  if [ -n "$line" ]; then PORT="${line##*:}"; break; fi
  sleep 1
done
if [ -z "$PORT" ]; then
  # J3: host port was 0 (docker-assigned) — .HostConfig.PortBindings shows 0;
  # the OBSERVED binding lives in .NetworkSettings.Ports:
  PORT="$(docker inspect --format '{{(index (index .NetworkSettings.Ports "8080/tcp") 0).HostPort}}' "$APP_CID" 2>/dev/null || true)"
fi
case "$PORT" in ''|*[!0-9]*) fatal "port discovery failed (no numeric observed port)";; esac
[ "$PORT" -ge 1024 ] && [ "$PORT" -le 65535 ] || fatal "discovered port out of range"
note "app_port=$PORT (127.0.0.1 only; docker-assigned ephemeral; observed via .NetworkSettings.Ports)"
BASE="http://127.0.0.1:$PORT"
HOST_HDR="Host: forest.invalid"

# ---------------------------------------------------------------- narrow-field helpers (NO blob, NO env, NO logs)
insp() { docker inspect --format "$2" "$1" 2>/dev/null || echo "inspect-error"; }
jfield() { jq -r "$2" <<< "$1" 2>/dev/null || echo "jq-error"; }
has_token() { case " $1 " in *" $2 "*) printf 1;; *) printf 0;; esac; }

# ---------------------------------------------------------------- OWNERSHIP + BOUNDS PROOF (BEFORE any curl/psql/restart)
PF_BEFORE=$FAILURES
# expected count <= 1 per service (project+nonce+service labels; stopped included)
check "app-service-count-1" "1" "$(coll_count ps --all --no-trunc --filter "label=com.docker.compose.project=$PROJECT" --filter "label=darkforest.m5j.nonce=$NONCE" --filter "label=com.docker.compose.service=app")"
check "db-service-count-1" "1" "$(coll_count ps --all --no-trunc --filter "label=com.docker.compose.project=$PROJECT" --filter "label=darkforest.m5j.nonce=$NONCE" --filter "label=com.docker.compose.service=db")"
# image identity (J4: the IMMUTABLE `.Image` id is the ONLY identity authority —
# `.Config.Image` ref strings may be canonicalized/changed by compose and are
# NEVER used as authority, here or in teardown; the exact id check is unchanged):
check "app-image-id" "$APP_IMAGE_ID" "$(insp "$APP_CID" '{{.Image}}')"
check "db-image-id" "$PG_ID_WANT" "$(insp "$DB_CID" '{{.Image}}')"
# labels: project/service/nonce/milestone/scope
for pair in "app $APP_CID app" "db $DB_CID db"; do
  set -- $pair; tag=$1; cid=$2; svc=$3
  check "$tag-labels-project" "$PROJECT" "$(insp "$cid" '{{index .Config.Labels "com.docker.compose.project"}}')"
  check "$tag-labels-service" "$svc" "$(insp "$cid" '{{index .Config.Labels "com.docker.compose.service"}}')"
  check "$tag-labels-nonce" "$NONCE" "$(insp "$cid" '{{index .Config.Labels "darkforest.m5j.nonce"}}')"
  check "$tag-labels-milestone" "m5" "$(insp "$cid" '{{index .Config.Labels "darkforest.milestone"}}')"
  check "$tag-labels-scope" "private" "$(insp "$cid" '{{index .Config.Labels "darkforest.scope"}}')"
done
# users (non-root; E4 image user / db uid 70)
check "app-user" "10001:10001" "$(insp "$APP_CID" '{{.Config.User}}')"
check "db-user" "70:70" "$(insp "$DB_CID" '{{.Config.User}}')"
# caps: drop ALL, add NONE (null OR [] both accepted)
check "app-capdrop-all" '["ALL"]' "$(insp "$APP_CID" '{{json .HostConfig.CapDrop}}')"
check "db-capdrop-all" '["ALL"]' "$(insp "$DB_CID" '{{json .HostConfig.CapDrop}}')"
capadd="$(insp "$APP_CID" '{{json .HostConfig.CapAdd}}')"
case "$capadd" in null|'[]') app_capadd=none;; *) app_capadd=unexpected;; esac
check "app-capadd-none" "none" "$app_capadd"
capadd="$(insp "$DB_CID" '{{json .HostConfig.CapAdd}}')"
case "$capadd" in null|'[]') db_capadd=none;; *) db_capadd=unexpected;; esac
check "db-capadd-none" "none" "$db_capadd"
# limits (E4 compose_bounds_expected_by_j alignment; db template bounds)
check "app-memory-bytes" "2147483648" "$(insp "$APP_CID" '{{.HostConfig.Memory}}')"
check "app-cpus-nanos" "2000000000" "$(insp "$APP_CID" '{{.HostConfig.NanoCpus}}')"
check "app-pids-limit" "512" "$(insp "$APP_CID" '{{.HostConfig.PidsLimit}}')"
check "db-memory-bytes" "1073741824" "$(insp "$DB_CID" '{{.HostConfig.Memory}}')"
check "db-cpus-nanos" "1000000000" "$(insp "$DB_CID" '{{.HostConfig.NanoCpus}}')"
check "db-pids-limit" "256" "$(insp "$DB_CID" '{{.HostConfig.PidsLimit}}')"
# security: read-only rootfs, no-new-privs, not privileged, no devices (null OR [] both)
check "app-readonly-rootfs" "true" "$(insp "$APP_CID" '{{.HostConfig.ReadonlyRootfs}}')"
check "db-readonly-rootfs" "true" "$(insp "$DB_CID" '{{.HostConfig.ReadonlyRootfs}}')"
check "app-no-new-privs" '["no-new-privileges:true"]' "$(insp "$APP_CID" '{{json .HostConfig.SecurityOpt}}')"
check "db-no-new-privs" '["no-new-privileges:true"]' "$(insp "$DB_CID" '{{json .HostConfig.SecurityOpt}}')"
check "app-not-privileged" "false" "$(insp "$APP_CID" '{{.HostConfig.Privileged}}')"
check "db-not-privileged" "false" "$(insp "$DB_CID" '{{.HostConfig.Privileged}}')"
devreq="$(insp "$APP_CID" '{{json .HostConfig.DeviceRequests}}')"
case "$devreq" in null|'[]') app_devreq=none;; *) app_devreq=unexpected;; esac
check "app-no-devreq" "none" "$app_devreq"
devreq="$(insp "$DB_CID" '{{json .HostConfig.DeviceRequests}}')"
case "$devreq" in null|'[]') db_devreq=none;; *) db_devreq=unexpected;; esac
check "db-no-devreq" "none" "$db_devreq"
# .HostConfig.Tmpfs — ALL entries + sizes, BOTH services (not .Mounts any-of)
t_app="$(insp "$APP_CID" '{{json .HostConfig.Tmpfs}}')"
check "app-tmpfs-keys" "/tmp" "$(jfield "$t_app" 'keys_unsorted|join(",")')"
check "app-tmpfs-tmp-size" "true" "$(jfield "$t_app" '.["/tmp"]|contains("size=64m")')"
t_db="$(insp "$DB_CID" '{{json .HostConfig.Tmpfs}}')"
check "db-tmpfs-keys" "/run/postgresql,/tmp,/var/lib/postgresql/data" "$(jfield "$t_db" 'keys_unsorted|sort|join(",")')"
check "db-tmpfs-tmp-size" "true" "$(jfield "$t_db" '.["/tmp"]|contains("size=64m")')"
check "db-tmpfs-runpg" "true" "$(jfield "$t_db" '.["/run/postgresql"]|contains("size=16m") and contains("uid=70") and contains("gid=70")')"
check "db-tmpfs-data" "true" "$(jfield "$t_db" '.["/var/lib/postgresql/data"]|contains("size=512m") and contains("uid=70") and contains("gid=70")')"
# LogConfig: Type + .Config (NOT .Options), BOTH services
check "app-log-driver" "json-file" "$(insp "$APP_CID" '{{.HostConfig.LogConfig.Type}}')"
check "app-log-maxsize" "10m" "$(jfield "$(insp "$APP_CID" '{{json .HostConfig.LogConfig}}')" '.Config["max-size"] // "none"')"
check "app-log-maxfile" "2" "$(jfield "$(insp "$APP_CID" '{{json .HostConfig.LogConfig}}')" '.Config["max-file"] // "none"')"
check "db-log-driver" "json-file" "$(insp "$DB_CID" '{{.HostConfig.LogConfig.Type}}')"
check "db-log-maxsize" "10m" "$(jfield "$(insp "$DB_CID" '{{json .HostConfig.LogConfig}}')" '.Config["max-size"] // "none"')"
check "db-log-maxfile" "2" "$(jfield "$(insp "$DB_CID" '{{json .HostConfig.LogConfig}}')" '.Config["max-file"] // "none"')"
# runtime .Mounts (J4): RW=true means WRITABLE — EVERY secret + bootstrap bind
# must be RW=false (read-only). Writable bounded tmpfs is verified SEPARATELY
# via exact .HostConfig.Tmpfs (above): Docker often does NOT list tmpfs under
# .Mounts, so tmpfs entries there are OPTIONAL (accepted while all
# HostConfig.Tmpfs caps are present); UNEXPECTED entries are FORBIDDEN.
m_app="$(insp "$APP_CID" '{{range .Mounts}}{{.Type}}|{{.Destination}}|{{.RW}} {{end}}')"
check "app-mount-secret-ro" "1" "$(has_token "$m_app" 'bind|/run/secrets/pg_app_password|false')"
app_mount_extra=0
for tok in $m_app; do
  case "$tok" in
    "bind|/run/secrets/pg_app_password|false"|"tmpfs|/tmp|true") ;;
    *) app_mount_extra=1;;
  esac
done
check "app-mount-no-extras" "0" "$app_mount_extra"
check "app-mount-count-cap" "1" "$([ "$(printf '%s' "$m_app" | wc -w)" -le 2 ] && echo 1 || echo 0)"
m_db="$(insp "$DB_CID" '{{range .Mounts}}{{.Type}}|{{.Destination}}|{{.RW}} {{end}}')"
check "db-mount-secret-app-ro" "1" "$(has_token "$m_db" 'bind|/run/secrets/pg_app_password|false')"
check "db-mount-secret-admin-ro" "1" "$(has_token "$m_db" 'bind|/run/secrets/pg_admin_password|false')"
check "db-mount-bootstrap-ro" "1" "$(has_token "$m_db" 'bind|/docker-entrypoint-initdb.d/055-darkforest-bootstrap.sh|false')"
db_mount_extra=0
for tok in $m_db; do
  case "$tok" in
    "bind|/run/secrets/pg_app_password|false"|"bind|/run/secrets/pg_admin_password|false"|"bind|/docker-entrypoint-initdb.d/055-darkforest-bootstrap.sh|false"|"tmpfs|/tmp|true"|"tmpfs|/run/postgresql|true"|"tmpfs|/var/lib/postgresql/data|true") ;;
    *) db_mount_extra=1;;
  esac
done
check "db-mount-no-extras" "0" "$db_mount_extra"
check "db-mount-count-cap" "1" "$([ "$(printf '%s' "$m_db" | wc -w)" -le 6 ] && echo 1 || echo 0)"
# no docker-socket bind anywhere (narrow binds field only)
b_app="$(insp "$APP_CID" '{{json .HostConfig.Binds}}')"
b_db="$(insp "$DB_CID" '{{json .HostConfig.Binds}}')"
case "$b_app$b_db" in *docker.sock*) bind_sock=1;; *) bind_sock=0;; esac
check "no-docker-socket-bind" "0" "$bind_sock"
# observed ports: app 127.0.0.1 + exact single observed ephemeral (.NetworkSettings.Ports); db exposes NOTHING
pb_app="$(insp "$APP_CID" '{{json .NetworkSettings.Ports}}')"
check "app-ports-keys" "8080/tcp" "$(jfield "$pb_app" 'keys_unsorted|join(",")')"
check "app-ports-binding-count" "1" "$(jfield "$pb_app" '."8080/tcp"|length')"
check "app-port-hostip" "127.0.0.1" "$(jfield "$pb_app" '."8080/tcp"[0].HostIp')"
check "app-port-hostport-observed" "$PORT" "$(jfield "$pb_app" '."8080/tcp"[0].HostPort')"
pb_db="$(insp "$DB_CID" '{{json .NetworkSettings.Ports}}')"
# J4: PG16 EXPOSES 5432/tcp in the image — with NO published binding docker
# reports {"5432/tcp": null} (or null/{}). That exact shape is ALLOWED; a real
# binding (array entries / HostIp / HostPort) is FORBIDDEN — no weakening.
db_shape="$(jfield "$pb_db" 'if . == null then "null" elif (length == 0) then "empty" elif ((keys_unsorted | length) == 1) and (keys_unsorted[0] == "5432/tcp") and (.["5432/tcp"] == null) then "exposed-unpublished" else "real" end')"
case "$db_shape" in
  null|empty|exposed-unpublished) db_ports=none;;
  *) db_ports=real;;
esac
check "db-no-host-exposure" "none" "$db_ports"
# project-only network: exactly one, nonce+project labels, membership subset, exactly two attached
check "one-project-network" "1" "$(coll_count network ls --no-trunc --filter "label=com.docker.compose.project=$PROJECT")"
NET_NAME="$(docker network ls --no-trunc --filter "label=com.docker.compose.project=$PROJECT" --format '{{.Name}}' 2>/dev/null | head -n 1)"
check "network-nonce-label" "$NONCE" "$(docker network inspect --format '{{index .Labels "darkforest.m5j.nonce"}}' "$NET_NAME" 2>/dev/null || echo unreadable)"
check "network-project-label" "$PROJECT" "$(docker network inspect --format '{{index .Labels "com.docker.compose.project"}}' "$NET_NAME" 2>/dev/null || echo unreadable)"
net_ids="$(docker network inspect --format '{{range $id, $c := .Containers}}{{$id}} {{end}}' "$NET_NAME" 2>/dev/null || echo unreadable)"
check "network-two-containers" "2" "$(printf '%s' "$net_ids" | wc -w)"
mem_ok=1
for cid in $net_ids; do
  if [ "$cid" != "$APP_CID" ] && [ "$cid" != "$DB_CID" ]; then mem_ok=0; fi
done
check "network-membership-subset" "1" "$mem_ok"
check "app-network-scope" "$NET_NAME" "$(insp "$APP_CID" '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}')"
check "db-network-scope" "$NET_NAME" "$(insp "$DB_CID" '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}')"
check "project-volume-count-0" "0" "$(coll_count volume ls --filter "label=com.docker.compose.project=$PROJECT")"
note_result "note: app env exactness is NOT measured here (J3: no inspect/env blobs); it is guaranteed by the template (exactly DF_PRIVATE_MODE + DF_PRIVATE_ORIGIN) and enforced by the D3 startup refusal of any other DF_* key"
# PROOF GATE: any failed ownership/bounds check is FATAL before any curl/psql/restart
[ "$FAILURES" = "$PF_BEFORE" ] || fatal "ownership/bounds proof failed ($((FAILURES - PF_BEFORE)) checks) — aborting before any curl/psql/restart"
INV_APP="verified"
INV_DB="verified"
INV_NET="verified"
INV_VOL="0-found"

# ---------------------------------------------------------------- loopback HTTP helpers (no proxy, no redirects, no -L)
hcode() { curl -q --noproxy '*' --proto '=http' --proto-redir '=http' -s -o /dev/null -w '%{http_code}' --max-time 5 "$@" || true; }

NOTE=""
wait_ready() { # budget seconds — ELAPSED-time bound (wall clock, J4); response STATUS only
  local budget=$1 t0 code st ex
  t0="$(date +%s)"
  while :; do
    code="$(hcode "$BASE/dark-forest/ready")"
    [ "$code" = "200" ] && return 0
    st="$(docker inspect --format '{{.State.Status}}' "$APP_CID" 2>/dev/null || echo missing)"
    if [ "$st" != "running" ]; then
      ex="$(docker inspect --format '{{.State.ExitCode}}' "$APP_CID" 2>/dev/null || echo unknown)"
      NOTE="app container state=$st exitcode=$ex before ready"
      return 1
    fi
    if [ "$(( $(date +%s) - t0 ))" -ge "$budget" ]; then
      NOTE="readiness not achieved within ${budget}s (elapsed)"
      return 1
    fi
    sleep 2
  done
}
if ! wait_ready 120; then fatal "$NOTE (no logs recorded)"; fi
note "readiness=200"

# ---------------------------------------------------------------- HTTP refusal checks (closed statuses only)
check "live-200" "200" "$(hcode "$BASE/dark-forest/live")"
check "ready-200" "200" "$(hcode "$BASE/dark-forest/ready")"
check "live-valid-origin-200" "200" "$(hcode -H "$HOST_HDR" -H 'Origin: https://forest.invalid' "$BASE/dark-forest/live")"
check "unauth-index-401" "401" "$(hcode -H "$HOST_HDR" "$BASE/dark-forest")"
check "unauth-asset-401" "401" "$(hcode -H "$HOST_HDR" "$BASE/dark-forest/main.js")"
check "host-mismatch-index-403" "403" "$(hcode -H 'Host: evil.invalid' "$BASE/dark-forest")"
check "test-session-get-404" "404" "$(hcode -H "$HOST_HDR" "$BASE/dark-forest/test-session")"
check "test-session-post-404" "404" "$(hcode -X POST -H "$HOST_HDR" "$BASE/dark-forest/test-session")"
check "login-get-404" "404" "$(hcode -H "$HOST_HDR" "$BASE/dark-forest/login")"
check "m2-metrics-get-404" "404" "$(hcode -H "$HOST_HDR" "$BASE/dark-forest/m2-metrics")"
check "m2-routing-metrics-get-404" "404" "$(hcode -H "$HOST_HDR" "$BASE/dark-forest/m2-routing-metrics")"
check "ingest-nobearer-401" "401" "$(hcode -X POST -H "$HOST_HDR" -H 'Content-Type: application/json' -d '[]' "$BASE/dark-forest/ingest")"
check "ingest-root-nobearer-401" "401" "$(hcode -X POST -H "$HOST_HDR" -H 'Content-Type: application/json' -d '[]' "$BASE/ingest")"
check "origin-spoof-403" "403" "$(hcode -H "$HOST_HDR" -H 'Origin: https://evil.invalid' "$BASE/dark-forest")"
# forwarded headers rejected BY PRESENCE (D3 §4 — value-independent)
check "xff-403" "403" "$(hcode -H "$HOST_HDR" -H 'X-Forwarded-For: 192.0.2.1' "$BASE/dark-forest")"
check "forwarded-403" "403" "$(hcode -H "$HOST_HDR" -H 'Forwarded: for=192.0.2.1' "$BASE/dark-forest")"
check "xfh-403" "403" "$(hcode -H "$HOST_HDR" -H 'X-Forwarded-Host: evil.invalid' "$BASE/dark-forest")"
check "xfp-403" "403" "$(hcode -H "$HOST_HDR" -H 'X-Forwarded-Proto: http' "$BASE/dark-forest")"
# J4: disposable in-process protocol nonce for the WS handshake — NO hardcoded
# value, NEVER echoed or recorded (transient shell variable only):
WS_KEY="$(openssl rand -base64 16)"
WS_ARGS=(--http1.1 -H "$HOST_HDR" -H 'Upgrade: websocket' -H 'Connection: Upgrade'
         -H "Sec-WebSocket-Key: $WS_KEY" -H 'Sec-WebSocket-Version: 13')
check "ws-unauth-upgrade-101" "101" "$(hcode "${WS_ARGS[@]}" -H 'Origin: https://forest.invalid' "$BASE/dark-forest/stream")"
check "ws-origin-spoof-403" "403" "$(hcode "${WS_ARGS[@]}" -H 'Origin: https://evil.invalid' "$BASE/dark-forest/stream")"
check "ws-xff-403" "403" "$(hcode "${WS_ARGS[@]}" -H 'Origin: https://forest.invalid' -H 'X-Forwarded-For: 192.0.2.1' "$BASE/dark-forest/stream")"
note_result "note: ws-unauth-upgrade-101 is a LOCAL UNAUTHENTICATED handshake probe (refusal matrix); frame-level Refuse(unauthenticated) is D3-contract territory (not curl-observable)"

# ---------------------------------------------------------------- J7 demo-surface NEGATIVES (private gateway; server/m5-demo.md §1/§3.1)
# The private runtime NEVER serves the demo surface: EVERY /dark-forest/demo*
# path answers 404 {"error":"notFound"} through respondAfterDrain BEFORE any
# asset fallback, for EVERY method (no shell, no exchange, no stream, no
# picker fallback — DF_DEMO_MODE is refused at private startup; the demo API
# does not exist here). The strict Host gate runs BEFORE routing
# (ServerApp.privateRouteRequest), so a wrong Host on a demo path is 403
# closed-kind, not 404. Synthetic loopback-only; ONE request per probe;
# captured response content is NEVER echoed or recorded (closed enums only).
probe_full() { # METHOD URL [extra curl args] -> PROBE_STATUS / PROBE_BODY / PROBE_HDRS (in-memory only)
  # J8 CLOSED contract: PROBE_STATUS is EITHER an exact 3-digit HTTP code from
  # a REAL successful curl transfer, OR a closed sentinel (curl-error /
  # oversize-closed / parse-error) that can never equal an expected status.
  # curl's REAL exit code decides: transport failure / timeout / oversized
  # payload are NEVER accepted even if partial output looks plausible (no
  # permissive `|| true`). Capture capped (--max-filesize + in-memory bound).
  # Raw response data NEVER leaves these variables (no argv/logs/echo, ever).
  local m=$1 u=$2 raw rc=0 status
  shift 2
  PROBE_STATUS="curl-error"; PROBE_BODY=""; PROBE_HDRS=""
  raw="$(curl -q --noproxy '*' --proto '=http' --proto-redir '=http' -s -D - -X "$m" \
          -w '\n@DFSTATUS@%{http_code}' --max-time 5 --max-filesize 65536 "$@" "$u" 2>/dev/null)" || rc=$?
  if [ "$rc" -ne 0 ]; then PROBE_STATUS="curl-error"; return 0; fi
  if [ "${#raw}" -gt 65536 ]; then PROBE_STATUS="oversize-closed"; return 0; fi
  raw="$(printf '%s' "$raw" | tr -d '\r')"
  # strict status extraction: exactly ONE marker line; value exactly 3 digits.
  # Absent / duplicated (multi-line) / non-digit / wrong-length => parse-error.
  status="$(printf '%s\n' "$raw" | sed -n 's/^@DFSTATUS@//p')"
  case "$status" in ''|*[!0-9]*) PROBE_STATUS="parse-error"; return 0;; esac
  if [ "${#status}" -ne 3 ]; then PROBE_STATUS="parse-error"; return 0; fi
  PROBE_STATUS="$status"
  PROBE_HDRS="$(printf '%s\n' "$raw" | awk 'BEGIN{h=1} /^$/{exit} h')"
  PROBE_BODY="$(printf '%s\n' "$raw" | awk 'BEGIN{seen=0} /^$/{seen=1; next} seen && !/^@DFSTATUS@/')"
}
# J8 CLOSED scan/compare helpers — print ONLY booleans (0/1); raw captured
# data NEVER passes through argv (globals read in-memory); grep rc>=2 fails
# closed (never 0). Forbidden patterns are closed literals, never captured data.
demo_scan_flag() { # CLOSED pattern literals -> SCAN_FLAG: 0 clean / 1 hit / scan-error
  local grc=0
  printf '%s\n%s' "$PROBE_BODY" "$PROBE_HDRS" | grep -q -i "$@" || grc=$?
  case "$grc" in
    0) SCAN_FLAG=1;;            # a forbidden pattern WAS found
    1) SCAN_FLAG=0;;            # clean — no forbidden pattern
    *) SCAN_FLAG="scan-error";; # grep failure => fail closed (never 0)
  esac
}
demo_body_exact() { # closed expected literal -> BODY_EXACT 0/1 (IN MEMORY ONLY)
  BODY_EXACT=1
  if [ "$PROBE_BODY" != "$1" ]; then BODY_EXACT=0; fi
}
DEMO_ORIG=(-H 'Origin: https://forest.invalid')
probe_full GET "$BASE/dark-forest/demo" -H "$HOST_HDR"
check "demo-get-shell-404" "404" "$PROBE_STATUS"
demo_body_exact '{"error":"notFound"}'
check "demo-get-shell-body-exact" "1" "$BODY_EXACT"
demo_scan_flag -e 'darkforest-demo-mode' -e 'demo account' -e 'demo-account' -e 'dfdemo-' -e 'df_session' -e 'set-cookie' -e 'bearer'
check "demo-get-shell-no-leak" "0" "$SCAN_FLAG"
probe_full GET "$BASE/dark-forest/demo/" -H "$HOST_HDR"
check "demo-get-shell-trailing-404" "404" "$PROBE_STATUS"
probe_full GET "$BASE/dark-forest/demo/nonexistent-tail" -H "$HOST_HDR"
check "demo-unknown-child-404" "404" "$PROBE_STATUS"
probe_full DELETE "$BASE/dark-forest/demo" -H "$HOST_HDR"
check "demo-wrong-method-404" "404" "$PROBE_STATUS" # every-method 404, NOT 405
# exchange POST: small synthetic allowlist body; the private stack must 404 it
# (drained — strict clients read the 404 cleanly); NO binding, NO cookie, NO token.
probe_full POST "$BASE/dark-forest/demo/session" -H "$HOST_HDR" "${DEMO_ORIG[@]}" -H 'Content-Type: application/json' -d '{"account":"ana"}'
check "demo-post-session-404" "404" "$PROBE_STATUS"
demo_body_exact '{"error":"notFound"}'
check "demo-post-session-body-exact" "1" "$BODY_EXACT"
demo_scan_flag -e 'darkforest-demo-mode' -e 'demo account' -e 'demo-account' -e 'dfdemo-' -e 'df_session' -e 'set-cookie' -e 'bearer'
check "demo-post-session-no-leak" "0" "$SCAN_FLAG"
# demo WS stream: 404 before any upgrade; grammar-valid SYNTHETIC subprotocol
# (all-zeros, never issued) must NOT be echoed on any response shape.
probe_full GET "$BASE/dark-forest/demo/stream" -H "$HOST_HDR" "${DEMO_ORIG[@]}" \
  -H 'Upgrade: websocket' -H 'Connection: Upgrade' -H "Sec-WebSocket-Key: $WS_KEY" \
  -H 'Sec-WebSocket-Version: 13' -H 'Sec-WebSocket-Protocol: dfdemo-00000000000000000000000000000000'
check "demo-stream-404-no-upgrade" "404" "$PROBE_STATUS"
demo_scan_flag -e 'dfdemo-' -e 'sec-websocket-protocol' -e 'set-cookie'
check "demo-stream-no-protocol-echo" "0" "$SCAN_FLAG"
# same host guard on demo paths: the gate runs BEFORE routing -> 403 closed kind
probe_full GET "$BASE/dark-forest/demo" -H 'Host: evil.invalid'
check "demo-host-guard-403" "403" "$PROBE_STATUS"
demo_guard_kind=0
if printf '%s' "$PROBE_BODY" | grep -q '"error":"forbiddenOrigin"'; then demo_guard_kind=1; fi
check "demo-host-guard-closed-kind" "1" "$demo_guard_kind"
# private index: still 401 unauthorized, exact closed body, NO picker marker/label
probe_full GET "$BASE/dark-forest" -H "$HOST_HDR"
check "demo-index-still-401" "401" "$PROBE_STATUS"
demo_body_exact '{"error":"unauthorized"}'
check "demo-index-body-exact" "1" "$BODY_EXACT"
demo_scan_flag -e 'darkforest-demo-mode' -e 'demo account' -e 'demo-account' -e 'dfdemo-' -e 'df_session' -e 'set-cookie' -e 'bearer'
check "demo-index-no-picker-marker" "0" "$SCAN_FLAG"
# strict counts AFTER the demo probes: they spawned NOTHING (own-label guards)
demo_counts="$(coll_count ps --all --no-trunc --filter "label=com.docker.compose.project=$PROJECT" --filter "label=darkforest.m5j.nonce=$NONCE" --filter "label=com.docker.compose.service=app")/$(coll_count ps --all --no-trunc --filter "label=com.docker.compose.project=$PROJECT" --filter "label=darkforest.m5j.nonce=$NONCE" --filter "label=com.docker.compose.service=db")/$(coll_count network ls --no-trunc --filter "label=com.docker.compose.project=$PROJECT")/$(coll_count volume ls --filter "label=com.docker.compose.project=$PROJECT")"
check "demo-probes-strict-counts" "1/1/1/0" "$demo_counts"
note_result "note: demo-surface negatives are synthetic loopback-only private-gateway probes (demo mode is NEVER enabled on the private stack; no external calls; captured content never echoed)"

# ---------------------------------------------------------------- SQL checks (explicit -U postgres -d darkforest; unix socket; internal statement_timeout)
sqlq() { "${COMPOSE_CMD[@]}" exec -T db psql -X -q -U postgres -d darkforest -tAc "SET statement_timeout = '15s'; $1" 2>/dev/null || echo "sql-error"; }
MIG_LIST='V1__initial|V2__reads|V3__projection_and_commit_head|V4__grave_trust|V5__conversation_visibility_trust|V6__routing_stamp|V7__creation|V8__ingest|V9__management'
check "sql-migrations-count-9" "9" "$(sqlq 'SELECT count(*) FROM schema_migrations')"
check "sql-migrations-versions" "$MIG_LIST" "$(sqlq "SELECT string_agg(version, '|' ORDER BY version) FROM schema_migrations")"
# J3 SECURITY: the app role is NOT the db owner, holds NO CREATE on the database
# (no private_auth self-provisioning), and is scoped to public-schema ownership + CONNECT:
check "sql-db-owner-postgres" "postgres" "$(sqlq "SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = 'darkforest'")"
check "sql-app-role-flags" "truefalsefalsefalsefalsefalse" "$(sqlq "SELECT rolcanlogin::text || rolsuper::text || rolcreatedb::text || rolcreaterole::text || rolreplication::text || rolbypassrls::text FROM pg_roles WHERE rolname = 'darkforest_app'")"
check "sql-app-no-db-create" "false" "$(sqlq "SELECT has_database_privilege('darkforest_app', 'darkforest', 'CREATE')::text")"
check "sql-no-auth-schema" "0" "$(sqlq "SELECT count(*) FROM pg_namespace WHERE nspname IN ('private_auth','auth')")"
check "sql-public-schema-owner" "darkforest_app" "$(sqlq "SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = 'public'")"
check "sql-empty-forest" "00000" "$(sqlq "SELECT (SELECT count(*) FROM conversations)::text || (SELECT count(*) FROM nodes)::text || (SELECT count(*) FROM events)::text || (SELECT count(*) FROM receipts)::text || (SELECT count(*) FROM audit)::text")"
check "sql-no-jobs" "000" "$(sqlq "SELECT (SELECT count(*) FROM creations)::text || (SELECT count(*) FROM manage_jobs)::text || (SELECT count(*) FROM explanation_jobs)::text")"
check "sql-no-claims" "0" "$(sqlq 'SELECT count(*) FROM conversations WHERE owner_id IS NOT NULL')"
check "sql-no-test-session-table" "0" "$(sqlq "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name = 'df_server_test_sessions'")"
# PRE-RESTART GATE: any failed check above is FATAL — no restart on failed checks
[ "$FAILURES" = 0 ] || fatal "pre-restart checks failed ($FAILURES) — aborting before restart"

# ---------------------------------------------------------------- bounded restart of OWN app ONLY (ownership re-proven)
restart_nonce="$(insp "$APP_CID" '{{index .Config.Labels "darkforest.m5j.nonce"}}')"
[ "$restart_nonce" = "$NONCE" ] || fatal "restart ownership re-proof failed (nonce label mismatch)"
db_started_before="$(insp "$DB_CID" '{{.State.StartedAt}}')"
app_started_before="$(insp "$APP_CID" '{{.State.StartedAt}}')"
restart_rc=0
"${COMPOSE_CMD[@]}" restart app >/dev/null 2>&1 || restart_rc=$?
check "restart-app-rc" "0" "$restart_rc"
# J4: the docker-assigned port CAN change on restart — re-derive the NEW
# observed port and re-validate loopback-only BEFORE any post-restart curl (no
# stale-port requests); require the same identity: exact image id, nonce,
# network, in-place app id, and no other published service.
new_port=""
for _ in $(seq 1 20); do
  st="$(docker inspect --format '{{.State.Status}}' "$APP_CID" 2>/dev/null || echo missing)"
  if [ "$st" = "running" ]; then
    pb="$(docker inspect --format '{{json .NetworkSettings.Ports}}' "$APP_CID" 2>/dev/null || echo '{}')"
    p="$(jfield "$pb" '."8080/tcp"[0].HostPort')"
    case "$p" in ''|*[!0-9]*) sleep 1; continue;; esac
    [ "$p" -ge 1024 ] && [ "$p" -le 65535 ] || { sleep 1; continue; }
    new_port="$p"; break
  fi
  sleep 1
done
[ -n "$new_port" ] || fatal "post-restart port re-derivation failed (no observed loopback port)"
pb_new="$(docker inspect --format '{{json .NetworkSettings.Ports}}' "$APP_CID" 2>/dev/null || echo inspect-error)"
check "post-restart-ports-keys" "8080/tcp" "$(jfield "$pb_new" 'keys_unsorted|join(",")')"
check "post-restart-port-hostip" "127.0.0.1" "$(jfield "$pb_new" '."8080/tcp"[0].HostIp')"
check "post-restart-port-observed" "$new_port" "$(jfield "$pb_new" '."8080/tcp"[0].HostPort')"
check "post-restart-image-id" "$APP_IMAGE_ID" "$(insp "$APP_CID" '{{.Image}}')"
check "post-restart-nonce" "$NONCE" "$(insp "$APP_CID" '{{index .Config.Labels "darkforest.m5j.nonce"}}')"
check "post-restart-network" "$NET_NAME" "$(insp "$APP_CID" '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}')"
PORT="$new_port"
BASE="http://127.0.0.1:$PORT"
note "app_port_post_restart=$PORT (re-derived; loopback-only re-validated before any curl)"
if ! wait_ready 60; then fatal "post-restart: $NOTE (no logs recorded)"; fi
db_started_after="$(insp "$DB_CID" '{{.State.StartedAt}}')"
app_started_after="$(insp "$APP_CID" '{{.State.StartedAt}}')"
app_cid_after="$(docker ps -aq --no-trunc --filter "label=com.docker.compose.project=$PROJECT" --filter "label=com.docker.compose.service=app" 2>/dev/null || true)"
check "restart-db-untouched" "$db_started_before" "$db_started_after"
check "restart-app-in-place" "$APP_CID" "$app_cid_after"
if [ "$app_started_after" != "$app_started_before" ]; then restart_new=1; else restart_new=0; fi
check "restart-app-new-start" "1" "$restart_new"
check "post-restart-live-200" "200" "$(hcode "$BASE/dark-forest/live")"
check "post-restart-ready-200" "200" "$(hcode "$BASE/dark-forest/ready")"
check "post-restart-migrations-9" "9" "$(sqlq 'SELECT count(*) FROM schema_migrations')"
# J4 completion flag: set EXACTLY ONCE, only after the final restart assertions
# ran clean (any failure keeps it 0 => verdict can never finalize PASS).
if [ "$FAILURES" = 0 ]; then
  COMPLETED=1
fi

# ---------------------------------------------------------------- authenticated window (EXPLICITLY OUT OF SCOPE / NOT RUN)
note_result "authenticated HTTPS/WSS live: OUT OF SCOPE / NOT RUN — NOT counted as PASS or SKIP. The private runtime has NO session issuer; sessions resolve ONLY from the externally provisioned gateway-owned private_auth.sessions table (D3 §3.1), which does not exist yet; every authenticated surface is 401-closed by design. Fabricating a session is NOT safe. The IdP/session bridge remains an OPEN rollout blocker."

# ---------------------------------------------------------------- checks result (verdict is finalized AFTER teardown in on_exit)
if [ "$FAILURES" -eq 0 ]; then
  note "checks-result=PASS checks=$CHECKS expected=$EXPECTED_CHECKS failures=0 (verdict pending teardown)"
  exit 0
else
  note "checks-result=FAIL checks=$CHECKS expected=$EXPECTED_CHECKS failures=$FAILURES"
  exit 1
fi
