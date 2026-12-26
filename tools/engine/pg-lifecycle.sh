#!/usr/bin/env bash
# Reusable isolated PostgreSQL lifecycle for DarkForest M1/M2 (laws / e2e / reload /
# root gate / scale). Owned by Worker A; scale-profile support added by Worker E
# (ADDITIVE — the default profile and every existing caller are unchanged).
#
# SAFETY MODEL (coordinator review):
#   * A UNIQUE, LABELED container is created per run — never a fixed, reused name.
#   * Bounded resources: --memory / --cpus, loopback-only RANDOM host port, isolated data
#     dir (default: bounded tmpfs; scale: fresh anonymous Docker volume), --rm.
#   * Stop removes ONLY the run-owned container, resolved by id and verified by label first.
#     We never pre-delete or reuse a fixed name, and never touch untracked/foreign containers.
#   * No secret output: the synthetic password is never echoed to stdout (the `env` verb masks it).
#     Credentials are synthetic-only (contract.md §4) and the env file is gitignored.
#
# PROFILES (additive, opt-in via `start --profile <name>`; default = unchanged):
#   * default — the M1 bounds (512m / 1.0 cpu / 256m tmpfs), byte-for-byte the old behavior.
#   * scale   — the ./verify scale fixture bounds: --memory 1g --cpus 1.0 (no swap option is
#     ever added, so no swap enlargement), a SAFE EPHEMERAL ISOLATED FRESH DOCKER ANONYMOUS
#     VOLUME for PGDATA (no tmpfs, no bind path, no named volume, no pre-existing mount),
#     --rm REQUIRED (asserted post-start via HostConfig.AutoRemove + mount inspection), and
#     two measured guards BEFORE any creation: host memory headroom (>= 1.5x the limit) and
#     >= 16 GiB free on the Docker backing filesystem (headroom for the 1M-root phase:
#     indexes + events + WAL). Insufficient space aborts BEFORE creation (nothing to clean).
#     The anonymous volume name AND the backing directory are recorded in pg.run (from OUR
#     container's inspect / the same measured probe ONLY). STOP relies EXCLUSIVELY on
#     --rm auto-removal: exact run-ownership (all three labels, exact run id) and the
#     64-hex volume name are verified from the SAME LIVE container's mount BEFORE stopping;
#     afterwards BOUNDED checks confirm the container (and, for scale, the volume)
#     verifiably disappeared. A FAILED removal is never reported as success and never
#     clears tracking. There is NO standalone
#     volume deletion, ever — a lingering volume fails loudly and is never touched.
#     A scale label (darkforest.profile=scale) is added; the m1 label is kept so the
#     existing label-verified removal path is unchanged. postgres:16-alpine only,
#     never pulled. Startup failures are cleaned via the run-scoped label filter only.
#     Stale/mismatched tracked state is NEVER silently removed or overwritten: stop and
#     start both reject ambiguity (fail loudly, touch nothing).
#
# Usage: pg-lifecycle.sh {start|stop|status|psql|url|env}   (start: [--profile default|scale])
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
STATE_DIR="$ROOT/target/verification"
ENV_FILE="$STATE_DIR/pg.env"
RUN_FILE="$STATE_DIR/pg.run"
IMAGE="postgres:16-alpine"
# Synthetic-only credentials (contract.md §4). Never real secrets.
PGUSER="darkforest"
PGPASS="darkforest"
PGDB="darkforest"
# Bounded footprint so a disposable fixture can never dominate the host.
MEMORY_LIMIT="512m"
CPU_LIMIT="1.0"
TMPFS_SIZE="256m"
# Scale-profile bounds (opt-in; tools/scale/contract.md §3). The default profile
# never changes: these apply ONLY when `start --profile scale` is passed.
# Scale uses an ANONYMOUS Docker volume for PGDATA (ephemeral, auto-removed with
# the --rm container) — never tmpfs, never a bind path, never a named volume.
SCALE_MEMORY_LIMIT="1g"
SCALE_CPU_LIMIT="1.0"
SCALE_RAM_BUDGET_MB=3072      # bounded RAM guard: the scale memory limit <= 3 GiB
SCALE_MIN_FREE_DISK_MB=16384  # >= 16 GiB free on the Docker backing fs BEFORE start
SCALE_PGDATA_MOUNT="/var/lib/postgresql/data"
SCALE_BACKING_DIR=""          # set by apply_scale_profile (recorded in pg.run, scale only)
PROFILE="default"
# Grace period (seconds) for the bounded graceful `docker stop` used by cmd_stop
# (and the start-path teardowns). A graceful exit is what lets the --rm daemon
# auto-remove the container AND its anonymous PGDATA volume; `docker rm -f`
# bypasses that volume cleanup. (The volume-lingering failure mode this guard
# prevents was motivated by a SYNTHETIC lifecycle run — not a proven production
# causal claim; this script is exercised only against synthetic fixtures.)
DF_STOP_GRACE_SECS=10

die() { echo "pg-lifecycle: $*" >&2; exit 2; }

require_docker() {
  command -v docker >/dev/null 2>&1 || die "docker is not available"
  docker info >/dev/null 2>&1 || die "docker daemon is not reachable (no sudo available to fix)"
}

# --- run-state helpers --------------------------------------------------------
# pg.run holds NAME=<name> ID=<container-id> RUN=<run-id> [VOLUME=<anon-volume>] [BACKING=<dir>]
# (no secrets). VOLUME/BACKING are scale-only; the default profile keeps the
# original 3-field format byte-for-byte.
read_run_field() { # field -> value or empty
  [[ -f "$RUN_FILE" ]] || { echo ""; return; }
  sed -n "s/^$1=//p" "$RUN_FILE" | head -1
}
write_run_file() { # name id run [volume] [backing]
  mkdir -p "$STATE_DIR"; umask 077
  local vol="${4:-}" backing="${5:-}"
  if [[ -n "$vol" && -n "$backing" ]]; then
    printf 'NAME=%s\nID=%s\nRUN=%s\nVOLUME=%s\nBACKING=%s\n' "$1" "$2" "$3" "$vol" "$backing" > "$RUN_FILE"
  elif [[ -n "$vol" ]]; then
    printf 'NAME=%s\nID=%s\nRUN=%s\nVOLUME=%s\n' "$1" "$2" "$3" "$vol" > "$RUN_FILE"
  else
    printf 'NAME=%s\nID=%s\nRUN=%s\n' "$1" "$2" "$3" > "$RUN_FILE"
  fi
}
clear_run_file() { rm -f "$RUN_FILE" "$ENV_FILE"; }

# Validate the run-tracking record BEFORE any probe/action. This is the single
# gate cmd_stop uses to decide the tracking is safe to act on. It rejects:
#   * a symlinked pg.run / pg.env (state we must NEVER follow) or non-regular file
#   * an INCOMPLETE pair (exactly one of pg.run / pg.env present -> ambiguous;
#     start writes both, so one alone is inconsistent). The env file is NEVER read.
#   * malformed / duplicate / empty / whitespace-bearing fields or unknown keys
#   * a missing required field (NAME / ID / RUN) -> a partial pointer is KEPT
#   * a scale (m2-scale-*) record missing or malformed VOLUME/BACKING (partial
#     scale data is never accepted), or a default (m1-*) record carrying scale data
# On success it sets LT_CID / LT_RUN / LT_VOL for the caller. Every failure echoes
# a loud reason to stderr and returns 2 (the caller keeps the pointer).
load_run_record() {
  local rf="$RUN_FILE" ef="$ENV_FILE" line key val cnt
  # Never follow a symlinked pointer; require regular files.
  if [[ -L "$rf" || -L "$ef" ]]; then
    echo "pg-lifecycle: run tracking (pg.run and/or pg.env) is a symlink; refusing to follow it — resolve manually; pointer KEPT" >&2
    return 2
  fi
  if [[ ! -f "$rf" || ! -f "$ef" ]]; then
    echo "pg-lifecycle: incomplete run tracking (pg.run and pg.env must BOTH be present regular files; start writes both) — refusing; pointer KEPT" >&2
    return 2
  fi
  # Parse the record: reject unknown keys, duplicate keys, and whitespace in values.
  local name="" id="" run="" vol="" backing=""
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ "$line" == *=* ]] || { echo "pg-lifecycle: malformed run record (line without '='); refusing; pointer KEPT" >&2; return 2; }
    key="${line%%=*}"; val="${line#*=}"
    case "$key" in
      NAME|ID|RUN|VOLUME|BACKING) ;;
      *) echo "pg-lifecycle: run record has unknown key '$key'; refusing; pointer KEPT" >&2; return 2 ;;
    esac
    cnt="$(grep -c "^$key=" "$rf" 2>/dev/null || true)"
    if (( cnt > 1 )); then
      echo "pg-lifecycle: run record has duplicate '$key' field ($cnt); refusing; pointer KEPT" >&2
      return 2
    fi
    if [[ "$val" =~ [[:space:]] ]]; then
      echo "pg-lifecycle: run record field '$key' contains whitespace; refusing; pointer KEPT" >&2
      return 2
    fi
    case "$key" in
      NAME) name="$val" ;;
      ID) id="$val" ;;
      RUN) run="$val" ;;
      VOLUME) vol="$val" ;;
      BACKING) backing="$val" ;;
    esac
  done < "$rf"
  # Required fields must be present and well-formed.
  [[ -n "$name" ]] || { echo "pg-lifecycle: run record missing NAME; refusing to clear a partial pointer — resolve manually; pointer KEPT" >&2; return 2; }
  if [[ -z "$id" ]]; then
    echo "pg-lifecycle: run record missing container ID; refusing to clear a partial pointer — resolve manually; pointer KEPT" >&2
    return 2
  fi
  # The container id must be a real Docker id: EXACTLY 12 or 64 hex chars (an
  # arbitrary name is not a container id and must never be accepted as one).
  [[ "$id" =~ ^[0-9a-f]{12}$ || "$id" =~ ^[0-9a-f]{64}$ ]] || { echo "pg-lifecycle: run record ID is malformed (not a 12/64-hex Docker id); refusing; pointer KEPT" >&2; return 2; }
  [[ -n "$run" ]] || { echo "pg-lifecycle: run record missing RUN; refusing to clear a partial pointer — resolve manually; pointer KEPT" >&2; return 2; }
  # Profile is derived from the run-id prefix; the recorded fields must MATCH it.
  if [[ "$run" == m2-scale-* ]]; then
    [[ -n "$vol" ]] || { echo "pg-lifecycle: scale (m2-scale) run record is missing VOLUME; refusing partial scale data; pointer KEPT" >&2; return 2; }
    [[ "$vol" =~ ^[0-9a-f]{64}$ ]] || { echo "pg-lifecycle: scale run record VOLUME is malformed (not 64-hex); refusing; pointer KEPT" >&2; return 2; }
    [[ -n "$backing" ]] || { echo "pg-lifecycle: scale (m2-scale) run record is missing BACKING; refusing partial scale data; pointer KEPT" >&2; return 2; }
  elif [[ "$run" == m1-* ]]; then
    if [[ -n "$vol" || -n "$backing" ]]; then
      echo "pg-lifecycle: default (m1) run record carries scale data (profile/field mismatch); refusing; pointer KEPT" >&2
      return 2
    fi
  else
    echo "pg-lifecycle: run record RUN has an unrecognized profile prefix (expected m1-* or m2-scale-*); refusing; pointer KEPT" >&2
    return 2
  fi
  LT_CID="$id"; LT_RUN="$run"; LT_VOL="$vol"
  return 0
}

container_running() { # id -> true/false
  [[ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null || echo false)" == "true" ]]
}
container_exists() { [[ -n "$(docker inspect -f '{{.Id}}' "$1" 2>/dev/null || true)" ]]; }
has_our_label() { # id -> true if labeled as a DarkForest lifecycle container
  [[ "$(docker inspect -f '{{index .Config.Labels "darkforest.m1"}}' "$1" 2>/dev/null || echo '')" == "1" ]]
}
container_label() { # cid key -> value (empty when absent)
  # CONTRACT: $1 = container id, $2 = label key. (Argument order matters: this
  # function is the single source of label lookups for ownership verification.)
  docker inspect -f "{{index .Config.Labels \"$2\"}}" "$1" 2>/dev/null || true
}
# EXACT run-ownership verification: ALL THREE labels must match the tracked run
# (darkforest.m1=1, darkforest.lifecycle=pg, darkforest.run=<exact run id>).
# Anything else is stale/mismatched state: refuse to touch, reject ambiguity.
verify_run_ownership() { # cid expected_run -> 0 verified / 1 ambiguous-or-foreign
  local cid="$1" expected="$2"
  [[ -n "$cid" && -n "$expected" ]] || return 1
  container_exists "$cid" || return 1
  [[ "$(container_label "$cid" darkforest.m1)" == "1" ]] || return 1
  [[ "$(container_label "$cid" darkforest.lifecycle)" == "pg" ]] || return 1
  [[ "$(container_label "$cid" darkforest.run)" == "$expected" ]] || return 1
  return 0
}
# Existence probe that DISTINGUISHES the three outcomes. Callers must NEVER
# conflate them: a daemon-level error is NOT evidence of disappearance.
#   echoes 0 = PRESENT         (daemon answered; the target exists)
#   echoes 1 = VERIFIED ABSENT (daemon reachable; the target genuinely does not exist)
#   echoes 2 = UNVERIFIABLE    (daemon error / unknown failure -> caller MUST fail closed)
df_target_state() { # what(container|volume) id
  # FORMAT-ONLY inspect (.Id for containers, .Name for volumes) — NEVER the full
  # inspect document, which would capture the container's environment (Env) and
  # other sensitive fields into a shell variable. set -e safe: the probe's nonzero
  # is captured via `|| rc=$?` (a bare failing assignment would abort the whole
  # script under `set -e`, turning a handled error into a crash).
  local what="$1" id="$2" out rc low idl
  [[ -n "$id" ]] || { echo 2; return 0; }
  rc=0
  if [[ "$what" == "volume" ]]; then
    out="$(docker volume inspect -f '{{.Name}}' "$id" 2>&1)" || rc=$?
  else
    out="$(docker inspect -f '{{.Id}}' "$id" 2>&1)" || rc=$?
  fi
  if (( rc == 0 )); then echo 0; return 0; fi          # exists -> present
  docker info >/dev/null 2>&1 || { echo 2; return 0; }  # daemon unreachable -> unverifiable
  # VERIFIED ABSENT (1) ONLY on an EXACT daemon not-found for the REQUESTED
  # resource kind AND id. A broad *"no such"* match would also swallow unrelated
  # failures — a missing docker socket / "no such file or directory", a wrong
  # target, or a server-resource error — and misread them as disappearance.
  # Everything else is UNVERIFIABLE (2) -> the caller fails closed. Known
  # not-found variants (docker capitalisation differs across versions; matched
  # case-insensitively, and the id must appear in the message):
  #   container: "Error: No such object: <id>" / "... No such container: <id>"
  #   volume:    "Error: No such volume: <name>" /
  #              "Error response from daemon: get <name>: no such volume"
  low="${out,,}"
  idl="${id,,}"
  case "$what" in
    container)
      # NO trailing wildcard after the id: the id must END the message, so a
      # LONGER id that merely STARTS with $idl is never mis-read as THIS id's
      # absence. The daemon may prepend a blank line / an "Error:" prefix -- the
      # leading * absorbs that without weakening the id boundary.
      if [[ "$low" == *"no such object: $idl" || "$low" == *"no such container: $idl" ]]; then
        echo 1; return 0
      fi ;;
    volume)
      if [[ "$low" == *"no such volume: $idl" || "$low" == *"get $idl: no such volume" ]]; then
        echo 1; return 0
      fi ;;
  esac
  echo 2
}

# Bounded disappearance check for a scale volume that --rm should have removed
# with its container. Reports VERIFIED absence ONLY: a lingering OR daemon-erroring
# volume returns 1 (the caller fails closed). NEVER force-deletes: if it lingers,
# fail loudly (the owner path is unverifiable — touching it could remove someone
# else's data).
volume_gone_bounded() { # volume -> 0 VERIFIED gone / 1 still present or unverifiable after the bound
  local vol="$1" _i st
  [[ -n "$vol" ]] || return 0
  for _i in $(seq 1 10); do
    st="$(df_target_state volume "$vol")"
    [[ "$st" == "1" ]] && return 0   # verified absent
    [[ "$st" == "2" ]] && return 1   # unverifiable -> fail closed (NOT "gone")
    sleep 0.5                        # present -> keep polling within the bound
  done
  st="$(df_target_state volume "$vol")"
  [[ "$st" == "1" ]] && return 0 || return 1
}
# Bounded disappearance check for the REMOVED container: removal is only reported
# as successful once the exact container is VERIFIABLY gone. A still-present OR
# daemon-erroring container returns 1 (the caller fails closed; a nonzero daemon
# error is never read as disappearance).
container_gone_bounded() { # cid -> 0 VERIFIED gone / 1 still present or unverifiable after the bound
  local cid="$1" _i st
  [[ -n "$cid" ]] || return 0
  for _i in $(seq 1 10); do
    st="$(df_target_state container "$cid")"
    [[ "$st" == "1" ]] && return 0
    [[ "$st" == "2" ]] && return 1
    sleep 0.5
  done
  st="$(df_target_state container "$cid")"
  [[ "$st" == "1" ]] && return 0 || return 1
}
container_auto_remove() { # id -> true if --rm (HostConfig.AutoRemove) is set
  [[ "$(docker inspect -f '{{.HostConfig.AutoRemove}}' "$1" 2>/dev/null || echo false)" == "true" ]]
}

# Bounded RAM + DISK guards for the scale profile (measured, fail closed).
# The scale PGDATA is an anonymous Docker volume on the Docker backing filesystem,
# so free disk there must carry the whole 1M-root phase (indexes + events + WAL):
# >= 16 GiB measured free BEFORE any container/volume is created. On insufficient
# space we abort BEFORE creation — there is nothing to clean up.
apply_scale_profile() {
  MEMORY_LIMIT="$SCALE_MEMORY_LIMIT"
  CPU_LIMIT="$SCALE_CPU_LIMIT"
  # 1) Static bound: the scale memory limit stays within the RAM budget (no tmpfs
  #    pages: PGDATA lives on the anonymous volume, not in the memory cgroup).
  local mem_mb
  mem_mb="$(scale_to_mb "$MEMORY_LIMIT")"
  [[ -n "$mem_mb" ]] || die "scale profile: unparsable memory bound"
  if (( mem_mb > SCALE_RAM_BUDGET_MB )); then
    die "scale profile: memory limit (${mem_mb}m) exceeds the ${SCALE_RAM_BUDGET_MB}m budget"
  fi
  # 2) Measured host memory headroom: require >= 1.5x the memory limit available.
  local avail_kb need_kb
  avail_kb="$(awk '/^MemAvailable:/{print $2}' /proc/meminfo 2>/dev/null || echo 0)"
  need_kb=$(( mem_mb * 1024 * 3 / 2 ))
  if (( avail_kb < need_kb )); then
    die "scale profile: host memory headroom insufficient (available ${avail_kb}kB < required ${need_kb}kB)"
  fi
  # 3) Measured free disk on the Docker backing filesystem (single daemon field,
  #    no shared inventory): >= 16 GiB free, fail closed if it cannot be determined.
  #    The measured directory is also exported (SCALE_BACKING_DIR) so the run-owned
  #    state file can record it for the scale harness's bounded disk-usage monitor.
  local rootdir free_kb need_disk_kb
  rootdir="$(docker info --format '{{.DockerRootDir}}' 2>/dev/null || true)"
  [[ -n "$rootdir" ]] || die "scale profile: cannot determine the Docker backing directory (docker info failed) — refusing to start"
  free_kb="$(df -Pk "$rootdir" 2>/dev/null | awk 'NR==2 {print $4}')"
  [[ -n "$free_kb" ]] || die "scale profile: cannot measure free disk on the Docker backing fs ($rootdir) — refusing to start"
  need_disk_kb=$(( SCALE_MIN_FREE_DISK_MB * 1024 ))
  if (( free_kb < need_disk_kb )); then
    die "scale profile: free disk insufficient on the Docker backing fs (${free_kb}kB < required ${need_disk_kb}kB) — aborting before creation"
  fi
  SCALE_BACKING_DIR="$rootdir"
}

# Failure teardown for a run whose container WAS created (its id was captured
# from `docker run` stdout). Verifies the container is verifiably the NEW run
# (exact run label + full three-label ownership) and ephemeral (--rm) -- and, for
# scale, the PGDATA mount -- BEFORE a SINGLE bounded graceful stop. On ANY
# ambiguity (not verifiably ours / not --rm / mount unverified / stop failed /
# not verifiably gone) it RETAINS the recovery tracking and fails loudly: never a
# second reclaim attempt, never an ignored failure, never a wide inventory,
# never a deletion.
abort_started_run() { # cid run_id [volume]
  local cid="$1" rid="$2" vol="${3:-}" live_vol
  if ! verify_run_ownership "$cid" "$rid"; then
    die "startup failed: container ${cid:0:12} is not verifiably the new run $rid — retaining recovery state, refusing to touch it"
  fi
  if ! container_auto_remove "$cid"; then
    die "startup failed: container ${cid:0:12} is not --rm — retaining recovery state, refusing to stop a non-ephemeral container"
  fi
  if [[ -n "$vol" ]]; then
    # SCALE: BEFORE the single stop, require the LIVE scale profile label AND the
    # exact live mount to equal the recorded volume AND the recorded volume to be
    # a valid 64-hex anonymous name. Any mismatch is ambiguity: RETAIN recovery
    # tracking + fail loud -- never stop a container we cannot fully account for.
    if [[ "$(container_label "$cid" darkforest.profile)" != "scale" ]]; then
      die "startup failed: scale container ${cid:0:12} lacks the live darkforest.profile=scale label — retaining recovery state, refusing to stop"
    fi
    if ! live_vol="$(verify_scale_mount "$cid")"; then
      die "startup failed: scale mount verification failed for ${cid:0:12} — retaining recovery state, refusing to stop an unverified-mount container"
    fi
    if [[ "$live_vol" != "$vol" ]] || ! [[ "$vol" =~ ^[0-9a-f]{64}$ ]]; then
      die "startup failed: scale volume ownership unconfirmable (live mount: ${live_vol:-none}, recorded: ${vol:0:12}) — retaining recovery state, refusing to stop"
    fi
  fi
  # SINGLE verified graceful stop (bounded). A failure is NEVER ignored, retried,
  # or escalated to a force-remove / deletion.
  if ! docker stop -t "$DF_STOP_GRACE_SECS" "$cid" >/dev/null 2>&1; then
    die "startup failed: bounded stop of ${cid:0:12} FAILED — retaining recovery state (no second reclaim attempt)"
  fi
  if ! container_gone_bounded "$cid"; then
    die "startup failed: container ${cid:0:12} not verifiably gone after the bounded stop — retaining recovery state"
  fi
  if [[ -n "$vol" ]]; then
    # SCALE: the anonymous PGDATA volume must ALSO be verifiably gone. --rm
    # auto-removal is the ONLY deletion path; if the volume lingers we KEEP the
    # recovery tracking (the only record needed to resolve it) and fail loud.
    if ! volume_gone_bounded "$vol"; then
      die "startup failed: scale volume ${vol:0:12} not verifiably gone after the bounded stop — retaining recovery state (NOT force-deleting)"
    fi
  fi
  # Verifiably reclaimed: drop the recovery tracking written at startup.
  clear_run_file
}

# Scale-profile post-start mount verification: EXACTLY one mount — a Docker
# VOLUME (anonymous: random name, never a bind, never a named/pre-existing volume)
# at the PGDATA destination. Anything else is a fail-closed startup failure.
verify_scale_mount() { # cid -> prints the anonymous volume name; non-zero on violation
  local cid="$1"
  local count mtype mdest mname
  count="$(docker inspect -f '{{len .Mounts}}' "$cid" 2>/dev/null || echo 0)"
  [[ "$count" == "1" ]] || { echo "scale profile: expected exactly 1 mount (the anonymous PGDATA volume), found $count" >&2; return 1; }
  mtype="$(docker inspect -f '{{(index .Mounts 0).Type}}' "$cid" 2>/dev/null || true)"
  mdest="$(docker inspect -f '{{(index .Mounts 0).Destination}}' "$cid" 2>/dev/null || true)"
  mname="$(docker inspect -f '{{(index .Mounts 0).Name}}' "$cid" 2>/dev/null || true)"
  [[ "$mtype" == "volume" ]] || { echo "scale profile: PGDATA mount is not a Docker volume (type: ${mtype:-unknown})" >&2; return 1; }
  [[ "$mdest" == "$SCALE_PGDATA_MOUNT" ]] || { echo "scale profile: PGDATA mount destination mismatch: ${mdest:-unknown}" >&2; return 1; }
  [[ -n "$mname" ]] || { echo "scale profile: anonymous PGDATA volume name missing" >&2; return 1; }
  echo "$mname"
}

scale_to_mb() { # 1g|512m|256m -> integer MB (bounded inputs only)
  local v="$1"
  case "$v" in
    *m) echo "${v%m}" ;;
    *g) echo $(( ${v%g} * 1024 )) ;;
    *) echo "" ;;
  esac
}

host_port() { docker port "$1" 5432/tcp 2>/dev/null | head -1 | sed 's/.*://'; }

write_env() { # port  (gitignored; synthetic creds only)
  local port="$1"
  mkdir -p "$STATE_DIR"; umask 077
  cat > "$ENV_FILE" <<EOF
DF_PG_URL=jdbc:postgresql://127.0.0.1:$port/$PGDB
DF_PG_HOST=127.0.0.1
DF_PG_PORT=$port
DF_PG_USER=$PGUSER
DF_PG_PASSWORD=$PGPASS
DF_PG_DB=$PGDB
EOF
}

# Launch gate: `start` REFUSES to launch over ANY pre-existing tracking state.
# pg.run / pg.env — whether a regular file, symlink, dangling symlink, malformed,
# live, stale, or volume-only — can carry recovery state (most importantly the
# recorded scale VOLUME that --rm should have reclaimed). Overwriting it would
# destroy the only record needed to resolve a lingering volume, so ANY existing
# tracking fails closed and the pointer is KEPT. There is NO auto-adoption and NO
# implicit teardown here: reclamation is an explicit, fully verified `stop` (or
# manual resolution) only.
require_no_prior_tracking() { # 0 = clear to launch / nonzero = refuse (fail closed)
  if [[ -e "$RUN_FILE" || -L "$RUN_FILE" || -e "$ENV_FILE" || -L "$ENV_FILE" ]]; then
    echo "pg-lifecycle: pre-existing run tracking (pg.run and/or pg.env) detected; refusing to start over it -- run 'stop' (verified) or resolve it manually; pointer KEPT" >&2
    return 2
  fi
  return 0
}

cmd_start() {
  require_docker
  # Fail closed BEFORE any launch side effect if prior tracking exists (see above).
  require_no_prior_tracking || die "refusing to start over pre-existing run tracking (pointer KEPT)"
  if [[ "$PROFILE" == "scale" ]]; then apply_scale_profile; fi

  docker image inspect "$IMAGE" >/dev/null 2>&1 \
    || die "image $IMAGE not available locally (this run does not pull images)"

  local run_id name profile_prefix="m1"
  [[ "$PROFILE" == "scale" ]] && profile_prefix="m2-scale"
  run_id="${profile_prefix}-$(date +%Y%m%d-%H%M%S)-$$"
  name="df-${profile_prefix}-pg-$run_id"

  local extra_labels=()
  if [[ "$PROFILE" == "scale" ]]; then
    extra_labels=(--label darkforest.profile=scale)
  fi

  # Data mount: default keeps the bounded tmpfs byte-for-byte; scale uses a FRESH
  # ANONYMOUS Docker volume (no source name = anonymous; never a bind path, never a
  # named volume, never a pre-existing mount) — --rm auto-removes it with the container.
  local data_mount=()
  if [[ "$PROFILE" == "scale" ]]; then
    data_mount=(--volume "$SCALE_PGDATA_MOUNT")
  else
    data_mount=(--tmpfs "/var/lib/postgresql/data:rw,noexec,nosuid,size=$TMPFS_SIZE")
  fi

  # Launch. --pull=never: this run NEVER pulls an image. Capture the ACTUAL
  # container id from `docker run` STDOUT (a bare 64/12-hex id) — never a wide
  # inventory scan, never an inspect document (which would carry Env/secrets).
  local cid rc=0
  cid="$(docker run -d --pull=never \
    --name "$name" \
    --label darkforest.m1=1 \
    --label darkforest.lifecycle=pg \
    --label "darkforest.run=$run_id" \
    "${extra_labels[@]}" \
    --rm \
    --memory "$MEMORY_LIMIT" --cpus "$CPU_LIMIT" \
    "${data_mount[@]}" \
    -e POSTGRES_USER="$PGUSER" -e POSTGRES_PASSWORD="$PGPASS" -e POSTGRES_DB="$PGDB" \
    -p 127.0.0.1::5432 \
    "$IMAGE")" || rc=$?
  if (( rc != 0 )); then
    # No container id came back. With no wide-inventory scan we do NOT hunt for a
    # partially-created container; fail loudly. Tracking was not written yet, so a
    # later start is not blocked by this attempt.
    die "docker run failed (rc=$rc); no container id returned — nothing was launched"
  fi
  [[ "$cid" =~ ^[0-9a-f]{64}$ || "$cid" =~ ^[0-9a-f]{12}$ ]] \
    || die "docker run stdout is not a valid container id (expected 64/12-hex); retaining state for manual resolution"

  # Write recovery tracking AS EARLY AS SAFE (before readiness): from this point a
  # pointer exists, so a failed launch is reclaimable / diagnosable and never lost.
  write_run_file "$name" "$cid" "$run_id"

  # Verify the NEW container is verifiably ours BEFORE any stop decision. On
  # mismatch (ambiguity) RETAIN the tracking and fail loudly — never touch it.
  if ! verify_run_ownership "$cid" "$run_id"; then
    die "could not verify container ${cid:0:12} belongs to the new run $run_id — retaining recovery state, refusing to touch it"
  fi

  local scale_volume="" scale_backing=""
  if [[ "$PROFILE" == "scale" ]]; then
    # Ephemeral + mount gates. A violation is ambiguity: RETAIN tracking and fail
    # loudly — do NOT stop a non-ephemeral / unverified-mount container.
    if ! container_auto_remove "$cid"; then
      die "scale profile: container is not --rm (AutoRemove) — retaining recovery state, refusing a non-ephemeral fixture"
    fi
    # The LIVE scale profile label must be present (the daemon could have lost
    # it); checked BEFORE readiness so a mislabeled fixture never reaches it.
    if [[ "$(container_label "$cid" darkforest.profile)" != "scale" ]]; then
      die "scale profile: container lacks the live darkforest.profile=scale label — retaining recovery state, refusing to start"
    fi
    scale_volume="$(verify_scale_mount "$cid")" || {
      die "scale profile: PGDATA mount verification failed — retaining recovery state, refusing to start"
    }
    # The recorded PGDATA volume must be a valid 64-hex anonymous name BEFORE
    # readiness -- it is the scale ownership record; a malformed one is refused.
    [[ "$scale_volume" =~ ^[0-9a-f]{64}$ ]] || {
      die "scale profile: PGDATA volume name is not 64-hex (${scale_volume:-none}) — retaining recovery state, refusing to start"
    }
    scale_backing="$SCALE_BACKING_DIR"
    # Record the scale volume + backing dir in the recovery tracking.
    write_run_file "$name" "$cid" "$run_id" "$scale_volume" "$scale_backing"
  fi

  # Readiness wait (bounded). On failure reclaim via the SINGLE verified stop.
  local ready=0
  for _ in $(seq 1 90); do
    if docker exec "$cid" pg_isready -U "$PGUSER" -d "$PGDB" >/dev/null 2>&1; then ready=1; break; fi
    sleep 0.5
  done
  if [[ "$ready" != "1" ]]; then
    # No container logs on failure (coordinator directive): fail with a plain message only.
    abort_started_run "$cid" "$run_id" "$scale_volume"
    die "postgres did not become ready within the bounded wait"
  fi

  local port; port="$(host_port "$cid")"
  if [[ -z "$port" ]]; then
    abort_started_run "$cid" "$run_id" "$scale_volume"
    die "could not determine mapped loopback port"
  fi

  write_env "$port"
  echo "started $name (id ${cid:0:12}, run $run_id) on 127.0.0.1:$port"
}

cmd_stop() {
  require_docker
  # Nothing tracked at all -> nothing to stop.
  if [[ ! -e "$RUN_FILE" && ! -L "$RUN_FILE" && ! -e "$ENV_FILE" && ! -L "$ENV_FILE" ]]; then
    echo "no run tracking to stop"
    return 0
  fi
  # Validate the tracking record BEFORE any probe/action: reject symlinked,
  # incomplete (exactly one of pg.run/pg.env), malformed, duplicate, or
  # profile-mismatched state. The env file is NEVER read. A partial pointer (e.g.
  # a scale VOLUME recovery record without a container id) is NEVER cleared.
  load_run_record || return 2
  local cid="$LT_CID" run="$LT_RUN" vol="$LT_VOL"
  # Presence probe DISTINGUISHES verified-absent from unverifiable: a daemon error
  # here is NOT "already gone" (that would clear tracking on a false negative).
  # Unverifiable -> fail closed, pointer KEPT.
  local state; state="$(df_target_state container "$cid")"
  if [[ "$state" == "2" ]]; then
    echo "pg-lifecycle: presence of tracked container ${cid:0:12} is UNVERIFIABLE (daemon error); pointer KEPT — failing closed" >&2
    return 2
  fi
  if [[ "$state" == "1" ]]; then
    echo "tracked container ${cid:0:12} already gone"
    # The scale volume (if any) should already be gone with it (--rm auto-removal
    # is the ONLY deletion path). Bounded VERIFICATION; never force-delete.
    if [[ -n "$vol" ]]; then
      local vstate; vstate="$(df_target_state volume "$vol")"
      if [[ "$vstate" != "1" ]]; then
        echo "pg-lifecycle: scale volume ${vol:0:12} not verifiably gone after container disappearance; NOT touching it (owner path unverifiable) — failing closed" >&2
        return 2
      fi
    fi
    clear_run_file
    return 0
  fi
  # state == 0: the container is PRESENT. EXACT ownership verification BEFORE any
  # action (reject ambiguity): all three labels must match the tracked run.
  # Stale/mismatched state is never cleaned up blindly.
  if ! verify_run_ownership "$cid" "$run"; then
    echo "pg-lifecycle: tracked container ${cid:0:12} failed exact run-ownership verification (label/run mismatch); refusing to touch it — failing closed" >&2
    return 2
  fi
  # Ephemeral contract: the container MUST be --rm (AutoRemove) so the DAEMON --
  # not we -- performs the removal. A non---rm container is unexpected state:
  # refuse it, keep the pointer, fail closed.
  if ! container_auto_remove "$cid"; then
    echo "pg-lifecycle: tracked container ${cid:0:12} is not --rm (AutoRemove); refusing to stop a non-ephemeral container — pointer KEPT, failing closed" >&2
    return 2
  fi
  if [[ -n "$vol" ]]; then
    # SCALE run: require the LIVE scale profile label AND verify the mount via
    # verify_scale_mount (exactly one Docker volume at the exact PGDATA
    # destination, with a non-empty anonymous name) BEFORE stopping (SAME live
    # container). The live mount name must then equal the RECORDED volume and be
    # a 64-hex anonymous name. --rm auto-removal is the only deletion path —
    # there is NO standalone volume removal, ever.
    if [[ "$(container_label "$cid" darkforest.profile)" != "scale" ]]; then
      echo "pg-lifecycle: tracked scale-run container ${cid:0:12} lacks the live darkforest.profile=scale label; pointer KEPT — failing closed" >&2
      return 2
    fi
    local live_vol
    if ! live_vol="$(verify_scale_mount "$cid")"; then
      echo "pg-lifecycle: scale-run container ${cid:0:12} failed scale-mount verification (a single Docker volume at the exact PGDATA destination); pointer KEPT — failing closed" >&2
      return 2
    fi
    if [[ "$live_vol" != "$vol" ]] || ! [[ "$vol" =~ ^[0-9a-f]{64}$ ]]; then
      echo "pg-lifecycle: scale volume ownership unconfirmable (live mount: ${live_vol:-none}, recorded: ${vol:0:12}); refusing to stop — failing closed" >&2
      return 2
    fi
  else
    # DEFAULT run: must NOT carry the scale profile label (pointer/label consistency).
    if [[ "$(container_label "$cid" darkforest.profile)" == "scale" ]]; then
      echo "pg-lifecycle: tracked default-run container ${cid:0:12} carries the scale profile label; pointer KEPT — failing closed" >&2
      return 2
    fi
  fi
  # Bounded GRACEFUL stop: a graceful exit is what lets the --rm daemon
  # auto-remove the container AND (for scale) its anonymous PGDATA volume. We NEVER
  # force-remove: `docker rm -f` bypasses the daemon's --rm volume cleanup (the
  # lingering-volume failure mode was motivated by a SYNTHETIC run, not a proven
  # production cause). A nonzero stop is a daemon error or a concurrent change —
  # NOT proof of disappearance: fail closed, pointer KEPT. No force-removal, ever.
  if ! docker stop -t "$DF_STOP_GRACE_SECS" "$cid" >/dev/null 2>&1; then
    echo "pg-lifecycle: bounded docker stop of ${cid:0:12} failed; disappearance NOT assumed -- pointer KEPT, failing closed" >&2
    return 2
  fi
  # Bounded VERIFICATION that BOTH are verifiably ABSENT (daemon errors reject: a
  # nonzero is never read as disappearance). Tracking is cleared ONLY on success.
  if ! container_gone_bounded "$cid"; then
    echo "pg-lifecycle: container ${cid:0:12} not verifiably gone after bounded stop; pointer KEPT — failing closed" >&2
    return 2
  fi
  if [[ -n "$vol" ]]; then
    echo "stopped run-owned container ${cid:0:12}"
    # Bounded check: --rm must have auto-removed the volume with the container.
    if ! volume_gone_bounded "$vol"; then
      echo "pg-lifecycle: scale volume ${vol:0:12} still present after --rm container removal; NOT force-deleting (owner path unverifiable) — failing closed" >&2
      # The run file is KEPT (tracking preserved for a retry / manual recovery).
      return 2
    fi
    echo "scale volume auto-removed with container (bounded check passed)"
  else
    echo "stopped run-owned container ${cid:0:12} (and any run-local tmpfs data removed)"
  fi
  clear_run_file
  return 0
}

cmd_status() {
  require_docker
  local cid; cid="$(read_run_field ID)"
  if [[ -n "$cid" ]] && container_running "$cid" && has_our_label "$cid"; then
    echo "running on 127.0.0.1:$(host_port "$cid") (id ${cid:0:12})"
  else
    echo "not running"
  fi
}

cmd_psql() {
  require_docker
  local cid; cid="$(read_run_field ID)"
  [[ -n "$cid" ]] && container_running "$cid" && has_our_label "$cid" \
    || die "no running run-owned container; run: pg-lifecycle.sh start"
  # PGPASSWORD is passed to the container's env, never printed.
  docker exec -i -e PGPASSWORD="$PGPASS" "$cid" psql -U "$PGUSER" -d "$PGDB" -v ON_ERROR_STOP=1 "$@"
}

cmd_url() {
  require_docker
  local cid; cid="$(read_run_field ID)"
  [[ -n "$cid" ]] && container_running "$cid" || die "container not running"
  grep '^DF_PG_URL=' "$ENV_FILE" | cut -d= -f2-
}

cmd_env() {
  require_docker
  local cid; cid="$(read_run_field ID)"
  [[ -n "$cid" ]] && container_running "$cid" || die "container not running"
  # Mask the synthetic password: never emit secret material to stdout.
  sed 's/^\(DF_PG_PASSWORD=\).*/\1********/' "$ENV_FILE"
}

case "${1:-}" in
  start)  shift || true
          # Additive profile parsing (default behavior unchanged when absent).
          while [[ $# -gt 0 ]]; do
            case "$1" in
              --profile)
                [[ $# -ge 2 ]] || die "--profile needs a value"
                PROFILE="$2"; shift 2 ;;
              --profile=*) PROFILE="${1#--profile=}"; shift ;;
              *) die "unknown start argument: $1 (supported: --profile default|scale)" ;;
            esac
          done
          [[ "$PROFILE" == "default" || "$PROFILE" == "scale" ]] \
            || die "unknown profile '$PROFILE' (supported: default, scale)"
          cmd_start ;;
  stop)   cmd_stop ;;
  status) cmd_status ;;
  psql)   shift; cmd_psql "$@" ;;
  url)    cmd_url ;;
  env)    cmd_env ;;
  *) echo "usage: pg-lifecycle.sh {start|stop|status|psql|url|env}  (start: [--profile default|scale])" >&2; exit 2 ;;
esac