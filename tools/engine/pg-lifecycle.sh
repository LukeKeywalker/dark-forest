#!/usr/bin/env bash
# Reusable isolated PostgreSQL lifecycle for DarkForest M1 (laws / e2e / reload / root gate).
# Owned by Worker A.
#
# SAFETY MODEL (coordinator review):
#   * A UNIQUE, LABELED container is created per run — never a fixed, reused name.
#   * Bounded resources: --memory / --cpus, loopback-only RANDOM host port, tmpfs data dir, --rm.
#   * Stop removes ONLY the run-owned container, resolved by id and verified by label first.
#     We never pre-delete or reuse a fixed name, and never touch untracked/foreign containers.
#   * No secret output: the synthetic password is never echoed to stdout (the `env` verb masks it).
#     Credentials are synthetic-only (contract.md §4) and the env file is gitignored.
#
# Usage: pg-lifecycle.sh {start|stop|status|psql|url|env}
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

die() { echo "pg-lifecycle: $*" >&2; exit 2; }

require_docker() {
  command -v docker >/dev/null 2>&1 || die "docker is not available"
  docker info >/dev/null 2>&1 || die "docker daemon is not reachable (no sudo available to fix)"
}

# --- run-state helpers --------------------------------------------------------
# pg.run holds NAME=<name> ID=<container-id> RUN=<run-id>  (no secrets).
read_run_field() { # field -> value or empty
  [[ -f "$RUN_FILE" ]] || { echo ""; return; }
  sed -n "s/^$1=//p" "$RUN_FILE" | head -1
}
write_run_file() { # name id run
  mkdir -p "$STATE_DIR"; umask 077
  printf 'NAME=%s\nID=%s\nRUN=%s\n' "$1" "$2" "$3" > "$RUN_FILE"
}
clear_run_file() { rm -f "$RUN_FILE" "$ENV_FILE"; }

container_running() { # id -> true/false
  [[ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null || echo false)" == "true" ]]
}
container_exists() { [[ -n "$(docker inspect -f '{{.Id}}' "$1" 2>/dev/null || true)" ]]; }
has_our_label() { # id -> true if labeled as a DarkForest M1 lifecycle container
  [[ "$(docker inspect -f '{{index .Config.Labels "darkforest.m1"}}' "$1" 2>/dev/null || echo '')" == "1" ]]
}

# Remove ONLY a verified run-owned container, resolved by id. Never a fixed name.
remove_run_owned() { # id
  local id="$1"
  [[ -n "$id" ]] || return 0
  container_exists "$id" || return 0
  has_our_label "$id" || { echo "pg-lifecycle: refusing to remove untracked container $id" >&2; return 1; }
  docker rm -f "$id" >/dev/null 2>&1 || true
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

cmd_start() {
  require_docker
  # Tear down any PREVIOUS run-owned container we are tracking (by verified id) so each run is fresh.
  local prev_id; prev_id="$(read_run_field ID)"
  if [[ -n "$prev_id" ]]; then remove_run_owned "$prev_id" || true; fi
  clear_run_file

  docker image inspect "$IMAGE" >/dev/null 2>&1 \
    || die "image $IMAGE not available locally (this run does not pull images)"

  local run_id name
  run_id="m1-$(date +%Y%m%d-%H%M%S)-$$"
  name="df-m1-pg-$run_id"

  docker run -d \
    --name "$name" \
    --label darkforest.m1=1 \
    --label darkforest.lifecycle=pg \
    --label "darkforest.run=$run_id" \
    --rm \
    --memory "$MEMORY_LIMIT" --cpus "$CPU_LIMIT" \
    --tmpfs "/var/lib/postgresql/data:rw,noexec,nosuid,size=$TMPFS_SIZE" \
    -e POSTGRES_USER="$PGUSER" -e POSTGRES_PASSWORD="$PGPASS" -e POSTGRES_DB="$PGDB" \
    -p 127.0.0.1::5432 \
    "$IMAGE" >/dev/null
  local cid; cid="$(docker ps -q --filter "name=^${name}$")"
  # No container logs on failure (coordinator directive): fail with a plain message only.
  [[ -n "$cid" ]] || die "could not capture container id for $name"

  local ready=0
  for _ in $(seq 1 90); do
    if docker exec "$cid" pg_isready -U "$PGUSER" -d "$PGDB" >/dev/null 2>&1; then ready=1; break; fi
    sleep 0.5
  done
  if [[ "$ready" != "1" ]]; then
    # No container logs on failure (coordinator directive): fail with a plain message only.
    remove_run_owned "$cid" || true
    die "postgres did not become ready within the bounded wait"
  fi

  local port; port="$(host_port "$cid")"
  [[ -n "$port" ]] || { remove_run_owned "$cid" || true; die "could not determine mapped loopback port"; }

  write_run_file "$name" "$cid" "$run_id"
  write_env "$port"
  echo "started $name (id ${cid:0:12}, run $run_id) on 127.0.0.1:$port"
}

cmd_stop() {
  require_docker
  local cid; cid="$(read_run_field ID)"
  if [[ -n "$cid" ]] && container_exists "$cid"; then
    if has_our_label "$cid"; then
      docker rm -f "$cid" >/dev/null 2>&1 || true
      echo "stopped run-owned container ${cid:0:12} (and any run-local tmpfs data removed)"
    else
      echo "pg-lifecycle: tracked container ${cid:0:12} lost its label; not removing it" >&2
    fi
  else
    echo "no run-owned container to stop"
  fi
  clear_run_file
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
  start)  cmd_start ;;
  stop)   cmd_stop ;;
  status) cmd_status ;;
  psql)   shift; cmd_psql "$@" ;;
  url)    cmd_url ;;
  env)    cmd_env ;;
  *) echo "usage: pg-lifecycle.sh {start|stop|status|psql|url|env}" >&2; exit 2 ;;
esac